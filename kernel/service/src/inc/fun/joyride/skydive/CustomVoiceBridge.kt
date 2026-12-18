package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Hands-free SpeechRecognizer input and optional TextToSpeech replies for custom API mode. */
internal class CustomVoiceBridge(
    private val context: Context,
    private val speakReplies: Boolean,
) : AutoCloseable {
    sealed class ListenResult {
        data class Transcript(val text: String) : ListenResult()
        data object RetryableSilence : ListenResult()
        data class Failed(val reason: String, val unavailable: Boolean = false) : ListenResult()
    }

    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private val ttsReady = CompletableDeferred<Boolean>()
    @Volatile private var ttsOk = false
    private val utterances = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    init {
        if (speakReplies) {
            runOnMain {
                if (closed.get()) {
                    ttsReady.complete(false)
                    return@runOnMain
                }
                val engine = TextToSpeech(context) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                utteranceId?.let { utterances.remove(it)?.complete(Unit) }
                            }
                            @Suppress("DEPRECATION")
                            override fun onError(utteranceId: String?) {
                                utteranceId?.let { utterances.remove(it)?.complete(Unit) }
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                utteranceId?.let { utterances.remove(it)?.complete(Unit) }
                            }
                        })
                        ttsOk = true
                        ttsReady.complete(true)
                    } else {
                        ttsOk = false
                        ttsReady.complete(false)
                    }
                }
                tts = engine
            }
        } else {
            ttsOk = false
            ttsReady.complete(false)
        }
    }

    fun stopSpeaking() {
        utterances.values.forEach { it.complete(Unit) }
        utterances.clear()
        runOnMain { runCatching { tts?.stop() } }
    }

    fun speakQueued(text: String) {
        if (!speakReplies || !ttsOk || closed.get() || text.isBlank()) return
        runOnMain {
            if (!closed.get()) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        }
    }

    suspend fun speakAndAwait(text: String) {
        if (!speakReplies || closed.get() || text.isBlank()) return
        val ready = withTimeoutOrNull(2500L) { ttsReady.await() } == true
        if (!ready || closed.get()) return
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Unit>()
        utterances[id] = done
        runOnMain {
            if (closed.get()) {
                utterances.remove(id)?.complete(Unit)
            } else {
                val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
                if (res != TextToSpeech.SUCCESS) utterances.remove(id)?.complete(Unit)
            }
        }
        withTimeoutOrNull(12_000L) { done.await() }
        utterances.remove(id)
    }

    suspend fun listenOnce(onPartial: (String) -> Unit): ListenResult =
        withTimeoutOrNull(25_000L) {
            suspendCancellableCoroutine { cont ->
                val settled = AtomicBoolean(false)

                fun finish(result: ListenResult) {
                    if (!settled.compareAndSet(false, true)) return
                    destroyRecognizer()
                    if (cont.isActive) cont.resume(result)
                }

                cont.invokeOnCancellation {
                    if (settled.compareAndSet(false, true)) destroyRecognizer()
                }

                runOnMain {
                    if (closed.get() || settled.get()) {
                        finish(ListenResult.Failed("Stopped"))
                        return@runOnMain
                    }
                    if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                        finish(ListenResult.Failed("Speech recognition service unavailable", unavailable = true))
                        return@runOnMain
                    }

                    destroyRecognizerNow()
                    val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                    if (sr == null) {
                        finish(ListenResult.Failed("Could not start speech recognizer", unavailable = true))
                        return@runOnMain
                    }
                    recognizer = sr

                    sr.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}

                        override fun onPartialResults(partialResults: Bundle?) {
                            if (settled.get()) return
                            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            if (partial.isNotEmpty()) onPartial(partial)
                        }

                        override fun onResults(results: Bundle?) {
                            val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            if (best.isNotEmpty()) {
                                finish(ListenResult.Transcript(best))
                            } else {
                                finish(ListenResult.RetryableSilence)
                            }
                        }

                        override fun onError(error: Int) {
                            when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH,
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> finish(ListenResult.RetryableSilence)
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                                    finish(ListenResult.Failed("Microphone permission required"))
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                                    finish(ListenResult.Failed("Speech recognition network error"))
                                else ->
                                    finish(ListenResult.RetryableSilence)
                            }
                        }
                    })

                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    }
                    runCatching { sr.startListening(intent) }.onFailure {
                        finish(ListenResult.Failed("Could not start listening", unavailable = true))
                    }
                }
            }
        } ?: ListenResult.RetryableSilence

    private fun destroyRecognizer() {
        runOnMain { destroyRecognizerNow() }
    }

    private fun destroyRecognizerNow() {
        recognizer?.let {
            runCatching { it.cancel() }
            runCatching { it.destroy() }
        }
        recognizer = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        utterances.values.forEach { it.complete(Unit) }
        utterances.clear()
        runOnMain {
            destroyRecognizerNow()
            tts?.let {
                runCatching { it.stop() }
                runCatching { it.shutdown() }
            }
            tts = null
        }
    }
}
