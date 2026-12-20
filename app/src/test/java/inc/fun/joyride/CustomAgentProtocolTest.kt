package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CustomAgentProtocolTest {
    @Test fun configValidationAndJsonRoundTrip() {
        val cfg = CustomApiConfig(
            baseUrl = " https://openrouter.ai/api/v1/ ",
            apiKey = " sk-test-123 ",
            modelSlug = " anthropic/claude-sonnet-4 ",
            thinkingEnabled = true,
            thinkingEffort = "HIGH",
            visionEnabled = false,
            ttsEnabled = false,
        )
        assertTrue(cfg.isComplete())
        assertTrue(cfg.isOpenRouter())
        val roundTrip = CustomApiConfig.fromJson(cfg.toJson())
        assertEquals("https://openrouter.ai/api/v1", roundTrip.baseUrl)
        assertEquals("sk-test-123", roundTrip.apiKey)
        assertEquals("anthropic/claude-sonnet-4", roundTrip.modelSlug)
        assertTrue(roundTrip.thinkingEnabled)
        assertEquals("high", roundTrip.thinkingEffort)
        assertFalse(roundTrip.visionEnabled)
        assertFalse(roundTrip.ttsEnabled)
        assertEquals("openrouter.ai", roundTrip.hostLabel())
        assertFalse(cfg.copy(apiKey = " ").isComplete())
        assertFalse(cfg.copy(modelSlug = "").isComplete())
        assertFalse(cfg.copy(baseUrl = "ftp://openrouter.ai").isComplete())
    }

    @Test fun urlResolutionNormalizesOpenRouterAndCustomEndpoints() {
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            CustomAgentProtocol.resolveCompletionsUrl("https://openrouter.ai"),
        )
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            CustomAgentProtocol.resolveCompletionsUrl("https://openrouter.ai/api/"),
        )
        assertEquals(
            "https://openrouter.ai/api/v1/key",
            CustomAgentProtocol.resolveOpenRouterKeyUrl("https://openrouter.ai/api/v1"),
        )
        assertEquals(
            "https://agentrouter.org/v1/chat/completions",
            CustomAgentProtocol.resolveCompletionsUrl("https://agentrouter.org/v1/"),
        )
        assertEquals(
            "https://agentrouter.org/v1/models",
            CustomAgentProtocol.resolveModelsUrl("https://agentrouter.org/v1/chat/completions"),
        )
        assertEquals(
            "http://127.0.0.1:4182/v1/chat/completions",
            CustomAgentProtocol.resolveCompletionsUrl("http://127.0.0.1:4182/v1"),
        )
    }

    @Test fun buildChatRequestWiresOpenRouterThinkingAndTypedModelSlug() {
        val openRouterOn = CustomApiConfig(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "sk-or-test",
            modelSlug = "deepseek/deepseek-r1",
            thinkingEnabled = true,
            thinkingEffort = "max",
        )
        val req1 = CustomAgentProtocol.buildChatRequest(
            config = openRouterOn,
            task = "Open Settings",
            screenWidth = 1080,
            screenHeight = 2400,
            foregroundApp = "Launcher",
            foregroundPackage = "com.android.launcher",
            compactUiTree = "[1] click text=\"Settings\" center=(540,800)",
            history = listOf(CustomAgentProtocol.TurnRecord("""{"action":"wait","ms":500}""", "Waited 500ms")),
            screenshotJpegBase64 = "ZmFrZQ==",
        )
        assertEquals("deepseek/deepseek-r1", req1.getString("model"))
        val reasoning1 = req1.getJSONObject("reasoning")
        assertTrue(reasoning1.getBoolean("enabled"))
        assertEquals("max", reasoning1.getString("effort"))
        val messages = req1.getJSONArray("messages")
        assertEquals(4, messages.length()) // system + 1 history pair + user
        val userContent = messages.getJSONObject(3).getJSONArray("content")
        assertEquals("image_url", userContent.getJSONObject(1).getString("type"))

        val openRouterOff = openRouterOn.copy(thinkingEnabled = false)
        val req2 = CustomAgentProtocol.buildChatRequest(
            config = openRouterOff,
            task = "Open Settings",
            screenWidth = 1080,
            screenHeight = 2400,
            foregroundApp = "Launcher",
            foregroundPackage = "com.android.launcher",
            compactUiTree = "[1] text=\"Settings\"",
            history = emptyList(),
            screenshotJpegBase64 = null,
        )
        assertFalse(req2.getJSONObject("reasoning").getBoolean("enabled"))

        val genericOff = openRouterOff.copy(baseUrl = "https://api.example.com/v1")
        val req3 = CustomAgentProtocol.buildChatRequest(
            config = genericOff,
            task = "Open Settings",
            screenWidth = 1080,
            screenHeight = 2400,
            foregroundApp = "Launcher",
            foregroundPackage = "com.android.launcher",
            compactUiTree = "[1] text=\"Settings\"",
            history = emptyList(),
        )
        assertFalse(req3.has("reasoning"))
    }

    @Test fun parseAgentResponseHandlesThinkBlocksFencesAndReasoning() {
        val raw = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject()
                        .put("reasoning", "The Settings icon is at node 1.")
                        .put(
                            "content",
                            "<think>inspecting node 1 carefully</think>\n```json\n" +
                                """{"action":"tap","node":1,"say":"Opening Settings {now}"}""" +
                                "\n```",
                        ),
                ),
            ),
        ).toString()

        val parsed = CustomAgentProtocol.parseAgentResponse(raw)
        val tap = parsed.action as CustomAgentProtocol.AgentAction.Tap
        assertEquals(1, tap.node)
        assertEquals("Opening Settings {now}", tap.say)
        assertEquals("The Settings icon is at node 1.", parsed.reasoningPreview)
    }

    @Test fun detectsUnsupportedVisionErrorsForFallback() {
        assertTrue(CustomAgentProtocol.isUnsupportedVisionError(400, "Model does not support image_url input"))
        assertTrue(CustomAgentProtocol.isUnsupportedVisionError(422, "Invalid parameter: vision is not supported"))
        assertFalse(CustomAgentProtocol.isUnsupportedVisionError(401, "Invalid API key"))
        assertTrue(CustomAgentProtocol.shouldRetryWithoutVision(503, "content safety screening is temporarily unavailable"))
        assertTrue(CustomAgentProtocol.isTransientStatus(503))
        assertTrue(CustomAgentProtocol.isTransientStatus(429))
        assertFalse(CustomAgentProtocol.isTransientStatus(401))
    }

    @Test fun stopPhrasesDetectHandsFreeEndingsOnly() {
        assertTrue(CustomAgentProtocol.isStopPhrase("Stop!"))
        assertTrue(CustomAgentProtocol.isStopPhrase("no thanks"))
        assertTrue(CustomAgentProtocol.isStopPhrase("That's all"))
        assertFalse(CustomAgentProtocol.isStopPhrase("Open Spotify and play music"))
        assertFalse(CustomAgentProtocol.isStopPhrase(""))
    }

    @Test fun watchModeRequestFingerprintAndResponseParsing() {
        val cfg = CustomApiConfig(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "sk-or-test",
            modelSlug = "google/gemini-2.5-flash",
            thinkingEnabled = false,
            visionEnabled = true,
        )
        val req = CustomAgentProtocol.buildWatchRequest(
            config = cfg,
            instruction = "Narrate important changes",
            screenWidth = 1080,
            screenHeight = 2400,
            foregroundApp = "Timer",
            foregroundPackage = "com.android.deskclock",
            compactUiTree = "[1] text=\"00:10\"",
            recentNotes = listOf("Timer started at 00:15"),
            screenshotJpegBase64 = "ZmFrZQ==",
        )
        assertEquals("google/gemini-2.5-flash", req.getString("model"))
        assertEquals(4, req.getJSONArray("messages").length()) // system + recent pair + current user
        assertFalse(req.getJSONObject("reasoning").getBoolean("enabled"))

        val fp1 = CustomAgentProtocol.computeFingerprint("pkg", "[1] text=\"A\"", "img1")
        val fp2 = CustomAgentProtocol.computeFingerprint("pkg", "[1] text=\"A\"", "img1")
        val fp3 = CustomAgentProtocol.computeFingerprint("pkg", "[1] text=\"B\"", "img1")
        val fp4 = CustomAgentProtocol.computeFingerprint("pkg", "[1] text=\"A\"", "img2")
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fp3)
        assertNotEquals(fp1, fp4)

        val changedJson = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put("content", "<think>check</think>{\"changed\":true,\"say\":\"Download completed\"}"),
                ),
            ),
        ).toString()
        val obs1 = CustomAgentProtocol.parseWatchResponse(changedJson)
        assertTrue(obs1.changed)
        assertEquals("Download completed", obs1.say)

        val unchangedJson = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put("content", "{\"changed\":false,\"say\":\"\"}"),
                ),
            ),
        ).toString()
        val obs2 = CustomAgentProtocol.parseWatchResponse(unchangedJson)
        assertFalse(obs2.changed)
        assertEquals("", obs2.say)

        val plainText = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put("content", "Battery reached 20 percent."),
                ),
            ),
        ).toString()
        val obs3 = CustomAgentProtocol.parseWatchResponse(plainText)
        assertTrue(obs3.changed)
        assertEquals("Battery reached 20 percent.", obs3.say)
    }
}
