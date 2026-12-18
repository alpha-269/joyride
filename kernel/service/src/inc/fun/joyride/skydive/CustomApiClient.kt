package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/** HTTP client for OpenAI-compatible and OpenRouter chat completions. Never logs API keys. */
internal object CustomApiClient {
    data class ConnectionCheck(
        val ok: Boolean,
        val summary: String,
    )

    class ApiStatus(val code: Int, val detail: String) : IOException("HTTP $code: $detail")

    private fun openConnection(url: String, config: CustomApiConfig, timeoutMs: Int): HttpURLConnection {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "Joyride-Android/1")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${config.normalized().apiKey}")
            if (config.isOpenRouter()) {
                setRequestProperty("HTTP-Referer", "https://github.com/alpha-269/joyride")
                setRequestProperty("X-Title", "Joyride")
            }
        }
        return conn
    }

    private fun readBody(conn: HttpURLConnection, error: Boolean, limit: Int = 262_144): String {
        val stream = (if (error) conn.errorStream else conn.inputStream) ?: return ""
        return stream.use { input ->
            val raw = input.readNBytes(limit)
            String(raw, StandardCharsets.UTF_8)
        }
    }

    fun testConnection(config: CustomApiConfig, timeoutMs: Int = 12_000): ConnectionCheck {
        val clean = config.normalized()
        if (!clean.isComplete()) return ConnectionCheck(false, "Fill in Base URL, API key, and Model slug first.")

        if (clean.isOpenRouter()) {
            val keyConn = openConnection(CustomAgentProtocol.resolveOpenRouterKeyUrl(clean.baseUrl), clean, timeoutMs)
            try {
                val code = keyConn.responseCode
                if (code == 401 || code == 403) {
                    return ConnectionCheck(false, "OpenRouter rejected API key (HTTP $code).")
                }
                if (code / 100 != 2) {
                    val msg = extractErrorMessage(readBody(keyConn, error = true, limit = 8192))
                    return ConnectionCheck(false, "OpenRouter key check HTTP $code${if (msg.isNotBlank()) ": $msg" else ""}")
                }
            } finally {
                keyConn.disconnect()
            }
        }

        val modelsConn = openConnection(CustomAgentProtocol.resolveModelsUrl(clean.baseUrl), clean, timeoutMs)
        try {
            val code = modelsConn.responseCode
            if (code / 100 == 2) {
                val body = readBody(modelsConn, error = false)
                val data = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull()
                val count = data?.length() ?: 0
                val found = (0 until count).any { i ->
                    data?.optJSONObject(i)?.optString("id") == clean.modelSlug
                }
                val modelNote = when {
                    count == 0 -> "endpoint reachable"
                    found -> "$count models · slug found"
                    else -> "$count models · custom slug not listed"
                }
                return ConnectionCheck(true, "Connected ($modelNote)")
            }
            if (code == 401 || code == 403) {
                return ConnectionCheck(false, "Authentication failed (HTTP $code). Check API key.")
            }
            if (code != 404 && code != 405 && code != 501) {
                val msg = extractErrorMessage(readBody(modelsConn, error = true, limit = 8192))
                return ConnectionCheck(false, "HTTP $code${if (msg.isNotBlank()) ": $msg" else ""}")
            }
        } finally {
            modelsConn.disconnect()
        }

        // Some custom proxies only implement POST /chat/completions.
        val probe = JSONObject()
            .put("model", clean.modelSlug)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK")))
            .put("max_tokens", 4)
        val chatConn = openConnection(CustomAgentProtocol.resolveCompletionsUrl(clean.baseUrl), clean, timeoutMs)
        try {
            val bytes = probe.toString().toByteArray(StandardCharsets.UTF_8)
            chatConn.requestMethod = "POST"
            chatConn.doOutput = true
            chatConn.setFixedLengthStreamingMode(bytes.size)
            chatConn.setRequestProperty("Content-Type", "application/json")
            chatConn.outputStream.use { it.write(bytes) }
            val code = chatConn.responseCode
            if (code / 100 == 2) return ConnectionCheck(true, "Connected (/chat/completions OK)")
            val msg = extractErrorMessage(readBody(chatConn, error = true, limit = 8192))
            return ConnectionCheck(false, "HTTP $code${if (msg.isNotBlank()) ": $msg" else ""}")
        } finally {
            chatConn.disconnect()
        }
    }

    fun complete(
        config: CustomApiConfig,
        requestBody: JSONObject,
        timeoutMs: Int = 60_000,
        activeConnection: AtomicReference<HttpURLConnection?>? = null,
    ): String {
        val clean = config.normalized()
        val bytes = requestBody.toString().toByteArray(StandardCharsets.UTF_8)
        val url = CustomAgentProtocol.resolveCompletionsUrl(clean.baseUrl)
        val backoffMs = longArrayOf(1200L, 2500L)
        for (attempt in 0..backoffMs.size) {
            val conn = openConnection(url, clean, timeoutMs)
            activeConnection?.set(conn)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                if (code / 100 == 2) {
                    return readBody(conn, error = false, limit = 1_048_576)
                }
                val errBody = readBody(conn, error = true, limit = 16384)
                val detail = extractErrorMessage(errBody).ifBlank { errBody.take(180) }
                if (CustomAgentProtocol.isTransientStatus(code) && attempt < backoffMs.size) {
                    try {
                        Thread.sleep(backoffMs[attempt])
                    } catch (_: InterruptedException) {
                        throw ApiStatus(code, detail)
                    }
                    continue
                }
                throw ApiStatus(code, detail)
            } catch (e: SocketTimeoutException) {
                if (attempt < backoffMs.size) {
                    try {
                        Thread.sleep(backoffMs[attempt])
                    } catch (_: InterruptedException) {
                        throw e
                    }
                    continue
                }
                throw e
            } finally {
                activeConnection?.compareAndSet(conn, null)
                conn.disconnect()
            }
        }
        throw IOException("Request retries exhausted")
    }

    private fun extractErrorMessage(raw: String): String = runCatching {
        val obj = JSONObject(raw)
        val err = obj.opt("error")
        when (err) {
            is JSONObject -> err.optString("message", "").ifBlank { err.optString("code", "") }
            is String -> err
            else -> obj.optString("message", "")
        }.trim().take(160)
    }.getOrDefault("")
}
