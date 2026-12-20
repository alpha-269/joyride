package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/** Pure protocol helpers for OpenAI-compatible and OpenRouter thinking requests. */
internal object CustomAgentProtocol {
    data class TurnRecord(
        val assistantJson: String,
        val feedback: String,
    )

    sealed class AgentAction {
        abstract val say: String?

        data class Tap(val x: Int?, val y: Int?, val node: Int?, override val say: String? = null) : AgentAction()
        data class LongPress(val x: Int?, val y: Int?, val node: Int?, override val say: String? = null) : AgentAction()
        data class Swipe(
            val x1: Int?,
            val y1: Int?,
            val x2: Int?,
            val y2: Int?,
            val direction: String?,
            val durationMs: Int = 320,
            override val say: String? = null,
        ) : AgentAction()
        data class TypeText(
            val text: String,
            val node: Int? = null,
            val clear: Boolean = false,
            val submit: Boolean = false,
            override val say: String? = null,
        ) : AgentAction()
        data class PressKey(val key: String, override val say: String? = null) : AgentAction()
        data class LaunchApp(val packageOrLabel: String, override val say: String? = null) : AgentAction()
        data class Wait(val ms: Int, override val say: String? = null) : AgentAction()
        data class Done(val message: String, override val say: String? = null) : AgentAction()
    }

    data class ParsedResponse(
        val action: AgentAction,
        val rawJson: String,
        val reasoningPreview: String? = null,
    )

    data class WatchObservation(
        val say: String,
        val changed: Boolean,
    )

    fun computeFingerprint(pkg: String, compactUiTree: String, screenshotJpegBase64: String?): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(pkg.toByteArray(StandardCharsets.UTF_8))
        md.update(0.toByte())
        md.update(compactUiTree.toByteArray(StandardCharsets.UTF_8))
        md.update(0.toByte())
        if (!screenshotJpegBase64.isNullOrEmpty()) {
            val len = screenshotJpegBase64.length
            // Hash length + evenly spaced slices for fast change detection on base64 JPEGs.
            md.update(len.toString().toByteArray(StandardCharsets.UTF_8))
            val step = maxOf(1, len / 64)
            var idx = 0
            while (idx < len) {
                val end = minOf(len, idx + 32)
                md.update(screenshotJpegBase64.substring(idx, end).toByteArray(StandardCharsets.UTF_8))
                idx += maxOf(32, step)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun buildWatchRequest(
        config: CustomApiConfig,
        instruction: String,
        screenWidth: Int,
        screenHeight: Int,
        foregroundApp: String,
        foregroundPackage: String,
        compactUiTree: String,
        recentNotes: List<String>,
        screenshotJpegBase64: String? = null,
    ): JSONObject {
        val clean = config.normalized()
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", WATCH_SYSTEM_PROMPT))

        val recent = if (recentNotes.size > 4) recentNotes.takeLast(4) else recentNotes
        if (recent.isNotEmpty()) {
            val priorText = recent.joinToString("\n") { "- $it" }
            messages.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", "Your recent updates (avoid repeating them):\n$priorText"),
            )
            messages.put(JSONObject().put("role", "assistant").put("content", """{"changed":false,"say":""}"""))
        }

        val stateText = buildString {
            appendLine("Watch instruction: $instruction")
            appendLine("Screen: ${screenWidth}x${screenHeight}px")
            appendLine("Foreground: ${foregroundApp.ifBlank { foregroundPackage }} ($foregroundPackage)")
            appendLine("Visible UI nodes:")
            append(compactUiTree.ifBlank { "(none)" })
        }

        val userMsg = JSONObject().put("role", "user")
        if (!screenshotJpegBase64.isNullOrBlank()) {
            val parts = JSONArray()
                .put(JSONObject().put("type", "text").put("text", stateText))
                .put(
                    JSONObject().put("type", "image_url").put(
                        "image_url",
                        JSONObject()
                            .put("url", "data:image/jpeg;base64,$screenshotJpegBase64")
                            .put("detail", "auto"),
                    ),
                )
            userMsg.put("content", parts)
        } else {
            userMsg.put("content", stateText)
        }
        messages.put(userMsg)

        val body = JSONObject()
            .put("model", clean.modelSlug)
            .put("messages", messages)

        if (clean.thinkingEnabled) {
            body.put(
                "reasoning",
                JSONObject()
                    .put("enabled", true)
                    .put("effort", CustomApiConfig.normalizeEffort(clean.thinkingEffort)),
            )
        } else if (clean.isOpenRouter()) {
            body.put("reasoning", JSONObject().put("enabled", false))
        }
        return body
    }

    fun parseWatchResponse(responseJson: String): WatchObservation {
        val root = JSONObject(responseJson)
        val choices = root.optJSONArray("choices")
            ?: throw IllegalStateException("Response missing choices")
        if (choices.length() == 0) throw IllegalStateException("Response had empty choices")
        val msg = choices.getJSONObject(0).optJSONObject("message")
            ?: throw IllegalStateException("Choice missing message")

        val cleaned = stripThinkBlocks(extractContentText(msg.opt("content")))
        val jsonText = extractFirstJsonObject(cleaned)
        if (jsonText != null) {
            val obj = runCatching { JSONObject(jsonText) }.getOrNull()
            if (obj != null) {
                val say = obj.optString("say", obj.optString("message", obj.optString("text", ""))).trim()
                val changed = if (obj.has("changed")) obj.optBoolean("changed", say.isNotEmpty()) else say.isNotEmpty()
                return WatchObservation(say = say, changed = changed && say.isNotEmpty())
            }
        }
        val plain = cleaned.replace("```", "").trim().take(240)
        return WatchObservation(say = plain, changed = plain.isNotEmpty())
    }

    private fun normalizedBasePath(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        require(CustomApiConfig.isValidBaseUrl(clean)) { "Invalid base URL" }
        val uri = URI(clean)
        val path = uri.path.orEmpty().trimEnd('/')
        if (CustomApiConfig.isOpenRouterUrl(clean) && (path.isEmpty() || path == "/api")) {
            val port = if (uri.port > 0) ":${uri.port}" else ""
            return "${uri.scheme}://${uri.host}$port/api/v1"
        }
        return clean
    }

    fun resolveCompletionsUrl(baseUrl: String): String {
        val base = normalizedBasePath(baseUrl)
        return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
    }

    fun resolveModelsUrl(baseUrl: String): String {
        val base = normalizedBasePath(baseUrl)
        return when {
            base.endsWith("/chat/completions") -> base.removeSuffix("/chat/completions") + "/models"
            base.endsWith("/models") -> base
            else -> "$base/models"
        }
    }

    fun resolveOpenRouterKeyUrl(baseUrl: String): String {
        val base = normalizedBasePath(baseUrl)
        val prefix = base.removeSuffix("/chat/completions")
        return "$prefix/key"
    }

    fun buildChatRequest(
        config: CustomApiConfig,
        task: String,
        screenWidth: Int,
        screenHeight: Int,
        foregroundApp: String,
        foregroundPackage: String,
        compactUiTree: String,
        history: List<TurnRecord>,
        screenshotJpegBase64: String? = null,
        stepIndex: Int = 1,
        maxSteps: Int = 25,
    ): JSONObject {
        val clean = config.normalized()
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))

        // Keep only recent text turns so context stays small and works across thinking providers.
        val recent = if (history.size > 6) history.takeLast(6) else history
        for (turn in recent) {
            messages.put(JSONObject().put("role", "assistant").put("content", turn.assistantJson))
            messages.put(JSONObject().put("role", "user").put("content", turn.feedback))
        }

        val stateText = buildString {
            appendLine("Task: $task")
            appendLine("Step: $stepIndex / $maxSteps")
            appendLine("Screen: ${screenWidth}x${screenHeight}px (all coordinates and bounds use this pixel scale; screenshot may be scaled)")
            appendLine("Foreground: ${foregroundApp.ifBlank { foregroundPackage }} ($foregroundPackage)")
            appendLine("Visible UI nodes:")
            append(compactUiTree.ifBlank { "(none)" })
        }

        val userMsg = JSONObject().put("role", "user")
        if (!screenshotJpegBase64.isNullOrBlank()) {
            val parts = JSONArray()
                .put(JSONObject().put("type", "text").put("text", stateText))
                .put(
                    JSONObject().put("type", "image_url").put(
                        "image_url",
                        JSONObject()
                            .put("url", "data:image/jpeg;base64,$screenshotJpegBase64")
                            .put("detail", "auto"),
                    ),
                )
            userMsg.put("content", parts)
        } else {
            userMsg.put("content", stateText)
        }
        messages.put(userMsg)

        val body = JSONObject()
            .put("model", clean.modelSlug)
            .put("messages", messages)

        if (clean.thinkingEnabled) {
            body.put(
                "reasoning",
                JSONObject()
                    .put("enabled", true)
                    .put("effort", CustomApiConfig.normalizeEffort(clean.thinkingEffort)),
            )
        } else if (clean.isOpenRouter()) {
            body.put("reasoning", JSONObject().put("enabled", false))
        }
        return body
    }

    fun isStopPhrase(transcript: String): Boolean {
        val clean = transcript.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9' ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return false
        return clean in STOP_PHRASES
    }

    private val STOP_PHRASES = setOf(
        "stop", "cancel", "done", "exit", "quit", "bye", "goodbye",
        "no", "nope", "nothing", "none", "never mind", "nevermind",
        "that's it", "thats it", "that is it", "that's all", "thats all", "that is all",
        "all good", "i'm good", "im good", "thanks", "thank you", "no thanks", "no thank you",
    )

    fun isTransientStatus(statusCode: Int): Boolean =
        statusCode == 429 || statusCode == 502 || statusCode == 503 || statusCode == 504

    fun isUnsupportedVisionError(statusCode: Int, errorBody: String): Boolean {
        if (statusCode != 400 && statusCode != 422) return false
        val low = errorBody.lowercase(Locale.ROOT)
        val mentionsImage = "image" in low || "vision" in low || "multimodal" in low || "image_url" in low
        val mentionsUnsupported = "support" in low || "invalid" in low || "unknown" in low || "cannot" in low || "only text" in low
        return mentionsImage && mentionsUnsupported
    }

    fun shouldRetryWithoutVision(statusCode: Int, errorBody: String): Boolean {
        if (isUnsupportedVisionError(statusCode, errorBody)) return true
        if (statusCode == 503) {
            val low = errorBody.lowercase(Locale.ROOT)
            return "safety" in low || "screening" in low || "image" in low
        }
        return false
    }

    fun parseAgentResponse(responseJson: String): ParsedResponse {
        val root = JSONObject(responseJson)
        val choices = root.optJSONArray("choices")
            ?: throw IllegalStateException("Response missing choices")
        if (choices.length() == 0) throw IllegalStateException("Response had empty choices")
        val msg = choices.getJSONObject(0).optJSONObject("message")
            ?: throw IllegalStateException("Choice missing message")

        val reasoning = extractReasoning(msg)
        val rawContent = extractContentText(msg.opt("content"))
        val jsonText = extractFirstJsonObject(stripThinkBlocks(rawContent))
            ?: throw IllegalStateException("Model reply did not contain a valid JSON action object")
        val obj = JSONObject(jsonText)
        val action = parseActionObject(obj)
        return ParsedResponse(action = action, rawJson = obj.toString(), reasoningPreview = reasoning)
    }

    private fun extractReasoning(msg: JSONObject): String? {
        val direct = msg.optString("reasoning", "").ifBlank { msg.optString("reasoning_content", "") }.trim()
        if (direct.isNotEmpty()) return direct.take(240)
        val details = msg.optJSONArray("reasoning_details") ?: return null
        val sb = StringBuilder()
        for (i in 0 until details.length()) {
            val item = details.optJSONObject(i) ?: continue
            val text = item.optString("summary", "").ifBlank { item.optString("text", "") }.trim()
            if (text.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(text)
            }
            if (sb.length >= 240) break
        }
        return sb.toString().trim().take(240).ifEmpty { null }
    }

    private fun extractContentText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val part = content.opt(i)
                when (part) {
                    is String -> append(part)
                    is JSONObject -> {
                        val text = part.optString("text", "")
                        if (text.isNotEmpty()) append(text)
                    }
                }
            }
        }
        else -> ""
    }

    internal fun stripThinkBlocks(raw: String): String {
        var text = raw
        while (true) {
            val start = text.indexOf("<think>", ignoreCase = true)
            if (start < 0) break
            val end = text.indexOf("</think>", startIndex = start + 7, ignoreCase = true)
            text = if (end >= 0) {
                text.removeRange(start, end + 8)
            } else {
                text.substring(0, start)
            }
        }
        return text.trim()
    }

    internal fun extractFirstJsonObject(raw: String): String? {
        val text = raw.trim()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && start >= 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun optNullableInt(obj: JSONObject, vararg keys: String): Int? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k)
            if (v is Number) return v.toInt()
            if (v is String) v.trim().toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun parseActionObject(obj: JSONObject): AgentAction {
        val kind = obj.optString("action", obj.optString("type", "")).trim().lowercase(Locale.ROOT)
        val say = obj.optString("say", "").trim().ifBlank { null }
        return when (kind) {
            "tap", "click" -> {
                val x = optNullableInt(obj, "x")
                val y = optNullableInt(obj, "y")
                val node = optNullableInt(obj, "node", "index")
                require(node != null || (x != null && y != null)) { "tap requires node or x,y" }
                AgentAction.Tap(x = x, y = y, node = node, say = say)
            }
            "long_press", "longpress", "right_click" -> {
                val x = optNullableInt(obj, "x")
                val y = optNullableInt(obj, "y")
                val node = optNullableInt(obj, "node", "index")
                require(node != null || (x != null && y != null)) { "long_press requires node or x,y" }
                AgentAction.LongPress(x = x, y = y, node = node, say = say)
            }
            "swipe", "scroll" -> AgentAction.Swipe(
                x1 = optNullableInt(obj, "x1", "start_x", "from_x"),
                y1 = optNullableInt(obj, "y1", "start_y", "from_y"),
                x2 = optNullableInt(obj, "x2", "end_x", "to_x"),
                y2 = optNullableInt(obj, "y2", "end_y", "to_y"),
                direction = obj.optString("direction", "").trim().lowercase(Locale.ROOT).ifBlank { null },
                durationMs = (optNullableInt(obj, "duration_ms", "duration") ?: 320).coerceIn(100, 1500),
                say = say,
            )
            "type", "input", "type_text" -> {
                val text = obj.optString("text", obj.optString("value", ""))
                require(text.isNotEmpty() && text.length <= 8192) { "type requires non-empty text" }
                AgentAction.TypeText(
                    text = text,
                    node = optNullableInt(obj, "node", "index"),
                    clear = obj.optBoolean("clear", false),
                    submit = obj.optBoolean("submit", false),
                    say = say,
                )
            }
            "key", "press_key", "global" -> {
                val key = obj.optString("key", obj.optString("name", "")).trim().lowercase(Locale.ROOT)
                require(key.isNotEmpty()) { "key requires key name" }
                AgentAction.PressKey(key = key, say = say)
            }
            "launch_app", "open_app", "app" -> {
                val target = obj.optString("package", obj.optString("app", obj.optString("name", ""))).trim()
                require(target.isNotEmpty()) { "launch_app requires package or label" }
                AgentAction.LaunchApp(packageOrLabel = target, say = say)
            }
            "wait", "sleep" -> {
                val ms = (optNullableInt(obj, "ms", "duration_ms") ?: 1000).coerceIn(100, 5000)
                AgentAction.Wait(ms = ms, say = say)
            }
            "done", "finish", "complete", "fail" -> {
                val message = obj.optString("message", obj.optString("summary", say ?: "Finished")).trim()
                AgentAction.Done(message = message.ifBlank { "Finished" }, say = say)
            }
            else -> throw IllegalArgumentException("Unknown action: '$kind'")
        }
    }

    private val SYSTEM_PROMPT = """
You are Joy, an Android UI assistant acting one step at a time on the user's phone.
Always reply with ONE valid JSON object only (no markdown fences or extra text).

Available actions:
1. {"action":"launch_app","package":"<package or app name>","say":"Opening app"}
2. {"action":"tap","node":<index>,"say":"Tapping ..."} or {"action":"tap","x":<px>,"y":<px>,"say":"..."}
3. {"action":"long_press","node":<index>,"say":"..."} or {"action":"long_press","x":<px>,"y":<px>}
4. {"action":"swipe","direction":"up|down|left|right","say":"Scrolling"} or {"action":"swipe","x1":<px>,"y1":<px>,"x2":<px>,"y2":<px>}
5. {"action":"type","text":"...","node":<optional index>,"clear":false,"submit":true,"say":"Typing"}
6. {"action":"key","key":"back|home|recents|notifications|enter","say":"..."}
7. {"action":"wait","ms":1000,"say":"Waiting"}
8. {"action":"done","message":"Short final answer for the user"}

Rules:
- Prefer "launch_app" with an app name (e.g. "Settings") instead of guessing package IDs.
- ALWAYS prefer "node": <index> over raw x,y when the element appears in Visible UI nodes (especially buttons like Send whose icon is off-center inside a wide box).
- Swipe "up" scrolls down through lists/feeds; swipe "down" scrolls toward the top.
- Keep "say" short (under 50 characters).
- Never enter passwords or bypass confirmation prompts; if user confirmation/input is needed or task is complete, return "done".
    """.trimIndent()

    private val WATCH_SYSTEM_PROMPT = """
You are Joy in Continuous Watch mode: a read-only live screen observer on Android.
You CANNOT tap, swipe, type, or end the session. Keep watching until the user stops you.
Always reply with ONE valid JSON object only (no markdown fences or extra text):
{"changed":true,"say":"Short helpful update (1 concise sentence, under 120 chars)"}
or when nothing meaningful changed since your recent updates:
{"changed":false,"say":""}

Rules:
- Be concise, accurate, and easy to read on a floating banner or speak aloud.
- Avoid repeating what you already said in recent updates.
- Never claim you performed an action or tapped anything; only observe and inform.
    """.trimIndent()
}
