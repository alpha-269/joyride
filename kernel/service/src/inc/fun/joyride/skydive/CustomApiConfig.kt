package inc.`fun`.joyride.skydive

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Configuration for an OpenAI-compatible or OpenRouter chat completions provider. */
data class CustomApiConfig(
    val baseUrl: String,
    val apiKey: String,
    val modelSlug: String,
    val thinkingEnabled: Boolean = true,
    val thinkingEffort: String = "medium",
    val visionEnabled: Boolean = true,
    val ttsEnabled: Boolean = true,
) {
    fun normalized(): CustomApiConfig = copy(
        baseUrl = baseUrl.trim().trimEnd('/'),
        apiKey = apiKey.trim(),
        modelSlug = modelSlug.trim(),
        thinkingEffort = normalizeEffort(thinkingEffort),
    )

    fun isComplete(): Boolean {
        val clean = normalized()
        return isValidBaseUrl(clean.baseUrl) && clean.apiKey.isNotBlank() && clean.modelSlug.isNotBlank()
    }

    fun isOpenRouter(): Boolean = isOpenRouterUrl(baseUrl)

    fun hostLabel(): String = runCatching {
        URI(normalized().baseUrl).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: normalized().baseUrl

    fun summaryLabel(): String {
        val clean = normalized()
        val thinking = if (clean.thinkingEnabled) "thinking:${clean.thinkingEffort}" else "thinking:off"
        return "${clean.hostLabel()} · ${clean.modelSlug} · $thinking"
    }

    fun toJson(): JSONObject = normalized().let { clean ->
        JSONObject()
            .put("base_url", clean.baseUrl)
            .put("api_key", clean.apiKey)
            .put("model_slug", clean.modelSlug)
            .put("thinking_enabled", clean.thinkingEnabled)
            .put("thinking_effort", clean.thinkingEffort)
            .put("vision_enabled", clean.visionEnabled)
            .put("tts_enabled", clean.ttsEnabled)
    }

    companion object {
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        const val OPENAI_BASE_URL = "https://api.openai.com/v1"
        val EFFORT_LEVELS = listOf("low", "medium", "high", "max")

        fun normalizeEffort(raw: String?): String {
            val lower = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return if (lower in EFFORT_LEVELS) lower else "medium"
        }

        fun isValidBaseUrl(raw: String): Boolean {
            val clean = raw.trim()
            if (clean.isEmpty()) return false
            val uri = runCatching { URI(clean) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            return (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
        }

        fun isOpenRouterUrl(baseUrl: String): Boolean {
            val host = runCatching { URI(baseUrl.trim()).host?.lowercase(Locale.ROOT) }.getOrNull()
            return host == "openrouter.ai" || host?.endsWith(".openrouter.ai") == true
        }

        fun fromJson(obj: JSONObject): CustomApiConfig = CustomApiConfig(
            baseUrl = obj.optString("base_url", ""),
            apiKey = obj.optString("api_key", ""),
            modelSlug = obj.optString("model_slug", ""),
            thinkingEnabled = obj.optBoolean("thinking_enabled", true),
            thinkingEffort = normalizeEffort(obj.optString("thinking_effort", "medium")),
            visionEnabled = obj.optBoolean("vision_enabled", true),
            ttsEnabled = obj.optBoolean("tts_enabled", true),
        ).normalized()
    }
}
