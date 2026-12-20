package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.skydive.CustomAgentProtocol.AgentAction
import inc.`fun`.joyride.skydive.CustomAgentProtocol.TurnRecord
import inc.`fun`.joyride.skydive.CustomVoiceBridge.ListenResult
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** Runs a voice-first (or typed) OpenAI-compatible / OpenRouter thinking UI control loop with interrupt support. */
internal class CustomAgentSession(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val initialTask: String,
    private val permission: Intent,
    private val screen: Rect,
    private var captureSize: Pair<Int, Int>,
    private val config: CustomApiConfig,
    private val watchMode: Boolean = false,
) : AutoCloseable {
    companion object {
        private const val MAX_STEPS = 25
        private const val WATCH_INTERVAL_MS = 2_500L
        private const val WATCH_TRANSIENT_BACKOFF_MS = 5_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var grabber: CustomScreenGrabber? = null
    private val voice = CustomVoiceBridge(owner, speakReplies = config.ttsEnabled)
    private val activeConnection = AtomicReference<HttpURLConnection?>()
    @Volatile private var activeTaskJob: Job? = null
    @Volatile private var taskInterrupted = false
    @Volatile private var forceWatchRefresh = false
    @Volatile private var closed = false
    @Volatile private var visionSupported = config.visionEnabled

    fun start() {
        scope.launch {
            try {
                if (config.visionEnabled) {
                    grabber = CustomScreenGrabber(
                        context = owner,
                        permissionIntent = permission,
                        width = captureSize.first,
                        height = captureSize.second,
                        onStopped = { finish("Screen sharing ended") },
                    ).also { it.start() }
                }
                val isVoice = !watchMode && initialTask.isBlank()
                withContext(Dispatchers.Main) {
                    if (!closed) owner.connected(voice = isVoice)
                }
                if (watchMode) {
                    val prompt = initialTask.ifBlank {
                        "Give brief live updates whenever the screen meaningfully changes."
                    }
                    withContext(Dispatchers.Main) {
                        if (!closed) {
                            MainActivity.update("Watching")
                            owner.announce("Watching screen…")
                        }
                    }
                    runWatchLoop(prompt)
                } else if (isVoice) {
                    runVoiceConversation()
                } else {
                    withContext(Dispatchers.Main) {
                        if (!closed) owner.announce("Thinking...")
                    }
                    val summary = runInterruptibleTask(initialTask, mutableListOf())
                    if (taskInterrupted && !closed) {
                        finish(reason = null, pillMessage = "Interrupted")
                    } else if (summary != null && !closed) {
                        withContext(Dispatchers.Main) { if (!closed) owner.announce(summary) }
                        voice.speakAndAwait(summary)
                        finish(reason = null, pillMessage = summary)
                    }
                }
            } catch (_: CancellationException) {
                // Stopped normally.
            } catch (e: CustomApiClient.ApiStatus) {
                val hint = when (e.code) {
                    401, 403 -> "API key rejected (HTTP ${e.code})"
                    404 -> "Endpoint or model not found (HTTP 404)"
                    429 -> "Rate limited (HTTP 429)"
                    else -> "API HTTP ${e.code}"
                }
                finish(if (e.detail.isNotBlank()) "$hint: ${e.detail}" else hint)
            } catch (e: Exception) {
                Log.w("Joyride", "Custom agent failed: ${e.javaClass.simpleName}: ${e.message}")
                finish(e.message?.take(120) ?: "Custom agent failed")
            }
        }
    }

    /** Cancel current step/speech without closing the voice or watch session. */
    fun interrupt() {
        if (closed) return
        if (watchMode) {
            forceWatchRefresh = true
            voice.stopSpeaking()
            val conn = activeConnection.getAndSet(null)
            if (conn != null) {
                scope.launch { runCatching { conn.disconnect() } }
            }
            main.post {
                if (!closed) owner.announce("Refreshing…")
            }
            return
        }
        taskInterrupted = true
        voice.stopSpeaking()
        activeTaskJob?.cancel()
        val conn = activeConnection.getAndSet(null)
        if (conn != null) {
            scope.launch { runCatching { conn.disconnect() } }
        }
        main.post {
            if (!closed) owner.announce("Interrupted")
        }
    }

    private suspend fun runWatchLoop(instruction: String) {
        val recentNotes = mutableListOf<String>()
        var lastFingerprint: String? = null
        var lastSpoken = ""
        delay(500)

        while (!closed) {
            val snapshot = captureUiOnMain()
            if (closed) return
            if (snapshot.packageName.isBlank() || snapshot.packageName == owner.packageName) {
                delay(WATCH_INTERVAL_MS)
                continue
            }
            val screenshot = if (visionSupported) grabber?.captureJpegBase64() else null
            val fp = CustomAgentProtocol.computeFingerprint(snapshot.packageName, snapshot.formatted, screenshot)
            val forced = forceWatchRefresh
            if (!forced && fp == lastFingerprint) {
                delay(WATCH_INTERVAL_MS)
                continue
            }
            forceWatchRefresh = false
            lastFingerprint = fp

            val responseJson = try {
                requestWatchWithVisionFallback(instruction, snapshot, screenshot, recentNotes)
            } catch (e: CustomApiClient.ApiStatus) {
                if (e.code == 401 || e.code == 403 || e.code == 404) throw e
                if (!forceWatchRefresh) {
                    main.post { if (!closed) owner.announce("Retrying (${e.code})…") }
                    lastFingerprint = null
                    delay(WATCH_TRANSIENT_BACKOFF_MS)
                }
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!forceWatchRefresh) {
                    Log.w("Joyride", "Watch poll skipped: ${e.javaClass.simpleName}: ${e.message}")
                    lastFingerprint = null
                    delay(WATCH_TRANSIENT_BACKOFF_MS)
                }
                continue
            }
            if (closed) return
            if (forceWatchRefresh) continue

            val obs = runCatching { CustomAgentProtocol.parseWatchResponse(responseJson) }.getOrNull()
            if (obs != null && obs.changed && obs.say.isNotBlank() && obs.say != lastSpoken) {
                lastSpoken = obs.say
                recentNotes.add(obs.say)
                if (recentNotes.size > 4) recentNotes.removeAt(0)
                withContext(Dispatchers.Main) {
                    if (!closed) owner.announce(obs.say)
                }
                voice.speakQueued(obs.say)
            }
            delay(WATCH_INTERVAL_MS)
        }
    }

    private suspend fun requestWatchWithVisionFallback(
        instruction: String,
        snapshot: CustomUiTree.Snapshot,
        screenshot: String?,
        recentNotes: List<String>,
    ): String {
        val body = CustomAgentProtocol.buildWatchRequest(
            config = config,
            instruction = instruction,
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            foregroundApp = snapshot.appLabel,
            foregroundPackage = snapshot.packageName,
            compactUiTree = snapshot.formatted,
            recentNotes = recentNotes,
            screenshotJpegBase64 = screenshot,
        )
        return try {
            CustomApiClient.complete(config, body, activeConnection = activeConnection)
        } catch (e: CustomApiClient.ApiStatus) {
            if (screenshot != null && !forceWatchRefresh && CustomAgentProtocol.shouldRetryWithoutVision(e.code, e.detail)) {
                visionSupported = false
                main.post { if (!closed) owner.announce("Text UI watch mode") }
                val textOnly = CustomAgentProtocol.buildWatchRequest(
                    config = config,
                    instruction = instruction,
                    screenWidth = screen.width(),
                    screenHeight = screen.height(),
                    foregroundApp = snapshot.appLabel,
                    foregroundPackage = snapshot.packageName,
                    compactUiTree = snapshot.formatted,
                    recentNotes = recentNotes,
                    screenshotJpegBase64 = null,
                )
                CustomApiClient.complete(config, textOnly, activeConnection = activeConnection)
            } else {
                throw e
            }
        }
    }

    private suspend fun runInterruptibleTask(task: String, history: MutableList<TurnRecord>): String? {
        taskInterrupted = false
        var summary: String? = null
        var failure: Throwable? = null
        val job = scope.launch {
            try {
                summary = runTaskLoop(task, history)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                failure = t
            }
        }
        activeTaskJob = job
        job.join()
        activeTaskJob = null
        failure?.let { throw it }
        return summary
    }

    private suspend fun runVoiceConversation() {
        val history = mutableListOf<TurnRecord>()
        var lastAnswer: String? = null
        var firstTurn = true
        delay(350)

        while (!closed) {
            val prompt = if (firstTurn) owner.getString(R.string.listening) else owner.getString(R.string.listening_followup)
            withContext(Dispatchers.Main) {
                if (!closed) {
                    owner.announce(prompt)
                    MainActivity.update(owner.getString(R.string.listening))
                }
            }

            val spoken = listenWithRetry(retries = if (firstTurn) 2 else 1)
            when (spoken) {
                is ListenResult.Transcript -> {
                    val userSpeech = spoken.text
                    if (CustomAgentProtocol.isStopPhrase(userSpeech)) {
                        finish(reason = null, pillMessage = lastAnswer ?: "Done")
                        return
                    }
                    firstTurn = false
                    history.add(TurnRecord("""{"action":"user_voice","transcript":${JSONObject.quote(userSpeech)}}""", "Voice instruction received"))
                    withContext(Dispatchers.Main) {
                        if (!closed) {
                            MainActivity.update(owner.getString(R.string.working))
                            owner.announce("\"$userSpeech\" · Thinking...")
                        }
                    }
                    val doneMessage = runInterruptibleTask(userSpeech, history)
                    if (taskInterrupted && !closed) {
                        history.add(TurnRecord("""{"action":"interrupted"}""", "User interrupted this step"))
                        delay(150)
                        continue
                    }
                    if (doneMessage == null) return
                    lastAnswer = doneMessage
                    withContext(Dispatchers.Main) {
                        if (!closed) owner.announce(doneMessage)
                    }
                    voice.speakAndAwait(doneMessage)
                    delay(200)
                }
                ListenResult.RetryableSilence -> {
                    finish(
                        reason = if (firstTurn) owner.getString(R.string.voice_no_speech) else null,
                        pillMessage = if (firstTurn) null else lastAnswer,
                    )
                    return
                }
                is ListenResult.Failed -> {
                    val msg = if (spoken.unavailable) {
                        owner.getString(R.string.voice_unavailable)
                    } else spoken.reason
                    finish(reason = msg)
                    return
                }
            }
        }
    }

    private suspend fun listenWithRetry(retries: Int): ListenResult {
        var attempt = 0
        while (!closed) {
            val res = voice.listenOnce { partial ->
                main.post { if (!closed) owner.announce("\"$partial\"") }
            }
            if (res !is ListenResult.RetryableSilence || attempt >= retries || closed) return res
            attempt++
            main.post { if (!closed) owner.announce(owner.getString(R.string.listening_again)) }
            delay(250)
        }
        return ListenResult.RetryableSilence
    }

    private suspend fun runTaskLoop(task: String, history: MutableList<TurnRecord>): String? {
        delay(250)
        for (step in 1..MAX_STEPS) {
            if (closed || taskInterrupted) return null
            val snapshot = captureUiOnMain()
            val screenshot = if (visionSupported) grabber?.captureJpegBase64() else null
            val responseJson = requestWithVisionFallback(task, snapshot, screenshot, history, step)
            val parsed = CustomAgentProtocol.parseAgentResponse(responseJson)
            if (closed || taskInterrupted) return null

            parsed.action.say?.let { msg ->
                withContext(Dispatchers.Main) { if (!closed && !taskInterrupted) owner.announce(msg) }
                if (parsed.action !is AgentAction.Done) voice.speakQueued(msg)
            }

            if (parsed.action is AgentAction.Done) {
                history.add(TurnRecord(parsed.rawJson, "Done: ${parsed.action.message}"))
                return parsed.action.message
            }

            val outcome = executeAction(parsed.action, snapshot)
            history.add(TurnRecord(parsed.rawJson, outcome))
            delay(500)
        }
        return "Reached $MAX_STEPS step limit"
    }

    private suspend fun requestWithVisionFallback(
        task: String,
        snapshot: CustomUiTree.Snapshot,
        screenshot: String?,
        history: List<TurnRecord>,
        step: Int,
    ): String {
        val body = CustomAgentProtocol.buildChatRequest(
            config = config,
            task = task,
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            foregroundApp = snapshot.appLabel,
            foregroundPackage = snapshot.packageName,
            compactUiTree = snapshot.formatted,
            history = history,
            screenshotJpegBase64 = screenshot,
            stepIndex = step,
            maxSteps = MAX_STEPS,
        )
        return try {
            CustomApiClient.complete(config, body, activeConnection = activeConnection)
        } catch (e: CustomApiClient.ApiStatus) {
            if (screenshot != null && !taskInterrupted && CustomAgentProtocol.shouldRetryWithoutVision(e.code, e.detail)) {
                visionSupported = false
                main.post { if (!closed) owner.announce("Text UI mode") }
                val textOnly = CustomAgentProtocol.buildChatRequest(
                    config = config,
                    task = task,
                    screenWidth = screen.width(),
                    screenHeight = screen.height(),
                    foregroundApp = snapshot.appLabel,
                    foregroundPackage = snapshot.packageName,
                    compactUiTree = snapshot.formatted,
                    history = history,
                    screenshotJpegBase64 = null,
                    stepIndex = step,
                    maxSteps = MAX_STEPS,
                )
                CustomApiClient.complete(config, textOnly, activeConnection = activeConnection)
            } else {
                throw e
            }
        }
    }

    private suspend fun captureUiOnMain(): CustomUiTree.Snapshot = suspendCancellableCoroutine { cont ->
        main.post {
            val snap = runCatching { CustomUiTree.capture(ax, screen) }
                .getOrElse { CustomUiTree.Snapshot("", "", "(UI unavailable)", emptyList()) }
            if (cont.isActive) cont.resume(snap)
        }
    }

    private suspend fun executeAction(action: AgentAction, snapshot: CustomUiTree.Snapshot): String = when (action) {
        is AgentAction.Tap -> tapTarget(action.node, action.x, action.y, snapshot, longClick = false)
        is AgentAction.LongPress -> tapTarget(action.node, action.x, action.y, snapshot, longClick = true)
        is AgentAction.Swipe -> {
            val (x1, y1, x2, y2) = resolveSwipe(action)
            val ok = dispatchGesture(
                "drag",
                JSONObject().put("from_x", x1).put("from_y", y1).put("to_x", x2).put("to_y", y2),
            )
            if (ok) "Swiped ($x1,$y1)->($x2,$y2)" else "Swipe rejected"
        }
        is AgentAction.TypeText -> {
            if (action.node != null) {
                val targetNode = snapshot.nodes.firstOrNull { it.index == action.node }
                    ?: return "Error: node ${action.node} not found"
                val focusedByA11y = onMain {
                    owner.pointCursor(targetNode.cx.toFloat(), targetNode.cy.toFloat(), press = true)
                    CustomUiTree.performNodeClick(ax, screen, targetNode, longClick = false)
                }
                if (!focusedByA11y) {
                    dispatchGesture("click", JSONObject().put("x", targetNode.cx).put("y", targetNode.cy))
                }
                delay(280)
            }
            val ok = onMain {
                owner.observe()
                val target = ax.target() ?: return@onMain false
                if (action.clear) {
                    SkydiveEditor.apply(ax, target, JSONObject().put("key", "ctrl+a"), null)
                    SkydiveEditor.apply(ax, target, JSONObject().put("key", "BackSpace"), null)
                }
                val typed = SkydiveEditor.apply(ax, target, JSONObject(), action.text)
                if (typed && action.submit) {
                    SkydiveEditor.apply(ax, target, JSONObject().put("key", "enter"), null)
                }
                typed
            }
            if (ok) "Typed text" else "Could not type into focused field (tap editable field first)"
        }
        is AgentAction.PressKey -> {
            val ok = onMain {
                when (action.key) {
                    "back", "esc", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                    "notifications" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    "enter", "return" -> {
                        val target = ax.target() ?: return@onMain false
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "enter"), null)
                    }
                    else -> false
                }
            }
            if (ok) "Pressed ${action.key}" else "Key ${action.key} failed"
        }
        is AgentAction.LaunchApp -> {
            val pkg = onMain { CustomUiTree.resolveLaunchPackage(owner.packageManager, action.packageOrLabel) }
                ?: return "Error: no installed app matching '${action.packageOrLabel}'"
            val launched = onMain {
                val launchIntent = owner.packageManager.getLaunchIntentForPackage(pkg)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    ?: return@onMain false
                runCatching { ax.startActivity(launchIntent); true }.getOrDefault(false)
            }
            if (launched) {
                delay(700)
                "Launched $pkg"
            } else {
                "Error: could not launch $pkg"
            }
        }
        is AgentAction.Wait -> {
            delay(action.ms.toLong())
            "Waited ${action.ms}ms"
        }
        is AgentAction.Done -> "Done"
    }

    private suspend fun tapTarget(
        nodeIdx: Int?,
        x: Int?,
        y: Int?,
        snapshot: CustomUiTree.Snapshot,
        longClick: Boolean,
    ): String {
        val node = if (nodeIdx != null) snapshot.nodes.firstOrNull { it.index == nodeIdx }
            ?: return "Error: node $nodeIdx not found on current screen" else null

        if (node != null) {
            // Trigger View.performClick() via Accessibility so wide containers with off-center icons (e.g. Telegram Send) still activate.
            val acted = onMain {
                owner.pointCursor(node.cx.toFloat(), node.cy.toFloat(), press = true)
                CustomUiTree.performNodeClick(ax, screen, node, longClick = longClick)
            }
            if (acted) return if (longClick) "Long-clicked node ${node.index}" else "Clicked node ${node.index}"
        }

        val (px, py) = resolvePoint(nodeIdx, x, y, snapshot)
            ?: return "Error: target missing coordinates"
        val payload = JSONObject().put("x", px).put("y", py)
        if (longClick) payload.put("mouse_button", "right")
        val ok = dispatchGesture("click", payload)
        return if (ok) {
            if (longClick) "Long-pressed ($px,$py)" else "Tapped ($px,$py)"
        } else {
            if (longClick) "Long-press at ($px,$py) rejected" else "Tap at ($px,$py) rejected"
        }
    }

    private fun resolvePoint(nodeIdx: Int?, x: Int?, y: Int?, snapshot: CustomUiTree.Snapshot): Pair<Int, Int>? {
        if (nodeIdx != null) {
            val found = snapshot.nodes.firstOrNull { it.index == nodeIdx } ?: return null
            return found.cx.coerceIn(0, maxOf(0, screen.width() - 1)) to
                found.cy.coerceIn(0, maxOf(0, screen.height() - 1))
        }
        val px = x ?: return null
        val py = y ?: return null
        return px.coerceIn(0, maxOf(0, screen.width() - 1)) to py.coerceIn(0, maxOf(0, screen.height() - 1))
    }

    private fun resolveSwipe(action: AgentAction.Swipe): List<Int> {
        val w = screen.width().coerceAtLeast(100)
        val h = screen.height().coerceAtLeast(100)
        val cx = w / 2
        val cy = h / 2
        return when (action.direction) {
            "up" -> listOf(cx, (h * 0.72f).toInt(), cx, (h * 0.25f).toInt())
            "down" -> listOf(cx, (h * 0.28f).toInt(), cx, (h * 0.75f).toInt())
            "left" -> listOf((w * 0.82f).toInt(), cy, (w * 0.18f).toInt(), cy)
            "right" -> listOf((w * 0.18f).toInt(), cy, (w * 0.82f).toInt(), cy)
            else -> listOf(
                (action.x1 ?: cx).coerceIn(0, w - 1),
                (action.y1 ?: (h * 0.7f).toInt()).coerceIn(0, h - 1),
                (action.x2 ?: cx).coerceIn(0, w - 1),
                (action.y2 ?: (h * 0.3f).toInt()).coerceIn(0, h - 1),
            )
        }
    }

    private suspend fun dispatchGesture(method: String, params: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                if (closed) {
                    if (cont.isActive) cont.resume(false)
                    return@post
                }
                owner.dispatchScreenGesture(method, params) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }
        }

    private suspend fun <T> onMain(block: () -> T): T = suspendCancellableCoroutine { cont ->
        main.post {
            if (cont.isActive) cont.resume(block())
        }
    }

    private fun finish(reason: String?, pillMessage: String? = null) {
        if (closed) return
        main.post {
            if (!closed) owner.end(reason = reason, pillMessage = pillMessage)
        }
    }

    fun resize(next: Pair<Int, Int>) {
        captureSize = next
        grabber?.resize(next.first, next.second)
    }

    override fun close() {
        closed = true
        activeTaskJob?.cancel()
        scope.cancel()
        activeConnection.getAndSet(null)?.let { conn ->
            Thread { runCatching { conn.disconnect() } }.start()
        }
        voice.close()
        grabber?.close()
        grabber = null
    }
}
