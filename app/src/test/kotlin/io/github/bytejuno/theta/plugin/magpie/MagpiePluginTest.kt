package io.github.bytejuno.theta.plugin.magpie

import com.sun.net.httpserver.HttpServer
import io.github.bytejuno.thetacore.sdk.protocol.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress

class MagpiePluginTest {

    @Test
    fun configNormalizesUrlsMirrorsAndPorts() {
        assertEquals("http://192.168.1.20:3425", MagpieConfig.normalizeGatewayBaseUrl("192.168.1.20:3425/v1/"))
        assertEquals("https://gw.example.com/magpie", MagpieConfig.normalizeGatewayBaseUrl("https://gw.example.com/magpie/v1"))
        assertEquals("", MagpieConfig.normalizeGatewayBaseUrl("ftp://bad.example.com"))
        assertEquals("http://192.168.1.20:3430/?k=abc", MagpieConfig.normalizeWebUrl("192.168.1.20:3430/?k=abc"))
        assertEquals("https://magpie.example.com/?k=abc", MagpieConfig.normalizeWebUrl("https://magpie.example.com/?k=abc"))
        assertEquals("", MagpieConfig.normalizeWebUrl("javascript:alert(1)"))

        assertEquals(
            "https://gh-proxy.com/https://github.com/yetone/magpie-releases/releases/download/v1/magpie-cli-android-arm64",
            MagpieConfig.applyMirrorPrefix(
                "https://github.com/yetone/magpie-releases/releases/download/v1/magpie-cli-android-arm64",
                "https://gh-proxy.com",
            ),
        )
        assertEquals(3425, MagpieConfig.validatePort(80, 3425))
        assertEquals(8425, MagpieConfig.validatePort(8425, 3425))

        val webKey = MagpieConfig.generateWebKey()
        assertEquals(32, webKey.length)
        assertTrue(MagpieConfig.buildLocalWebUrl(3430, webKey).startsWith("http://127.0.0.1:3430/?k="))
    }

    @Test
    fun releaseParserSelectsAndroidAndLinuxArm64AssetsAndChecksElfHeader() {
        val sampleJson = """
            {
              "tag_name": "v0.1.7848",
              "assets": [
                {
                  "name": "magpie-cli-android-arm64",
                  "size": 126091560,
                  "browser_download_url": "https://github.com/yetone/magpie-releases/releases/download/v0.1.7848/magpie-cli-android-arm64"
                },
                {
                  "name": "magpie-cli-linux-arm64",
                  "size": 119865506,
                  "browser_download_url": "https://github.com/yetone/magpie-releases/releases/download/v0.1.7848/magpie-cli-linux-arm64"
                }
              ]
            }
        """.trimIndent()

        val androidRelease = MagpieReleaseClient.parseReleaseJson(sampleJson, MagpieReleaseClient.assetNameFor(MagpieRunMode.ROOT))
        assertEquals("v0.1.7848", androidRelease.tag)
        assertEquals("magpie-cli-android-arm64", androidRelease.assetName)
        assertEquals(126091560L, androidRelease.sizeBytes)

        val linuxRelease = MagpieReleaseClient.parseReleaseJson(sampleJson, MagpieReleaseClient.assetNameFor(MagpieRunMode.LINUX))
        assertEquals("magpie-cli-linux-arm64", linuxRelease.assetName)

        assertThrows(IOException::class.java) {
            MagpieReleaseClient.parseReleaseJson(sampleJson, "missing-asset")
        }

        assertTrue(MagpieReleaseClient.isElfMagic(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2), 5))
        assertFalse(MagpieReleaseClient.isElfMagic("<html>404</html>".toByteArray(), 16))
    }

    @Test
    fun gatewayClientHandlesHealthModelsStreamingAndErrors() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var capturedAuth = ""
        var failRateLimit = false
        server.createContext("/") { ex ->
            val body = """{"service":"magpie","version":"v0.1.7848","apis":["/v1/chat/completions"]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/models") { ex ->
            capturedAuth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val body = """
                {
                  "object": "list",
                  "data": [
                    {
                      "id": "claude/claude-sonnet-4-6",
                      "magpie_label": "Claude Sonnet 4.6 (Claude)",
                      "magpie_by": "claude",
                      "context_window": 200000,
                      "max_output_tokens": 16384,
                      "reasoning_efforts": ["low", "medium", "high"]
                    },
                    {
                      "id": "group/fast-pool",
                      "magpie_label": "Fast Pool",
                      "input_modalities": ["text"]
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/chat/completions") { ex ->
            if (failRateLimit) {
                val err = """{"error":{"message":"Quota exceeded"}}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(429, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            val sse = buildString {
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Let me check.\"}}]}\n\n")
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello \"}}]}\n\n")
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Theta\"}}]}\n\n")
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"clock\",\"arguments\":\"{\\\"tz\\\":\\\"\"}}]}}]}\n\n")
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"UTC\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n")
                append("data: {\"id\":\"chatcmpl-1\",\"model\":\"claude/claude-sonnet-4-6\",\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":25,\"prompt_tokens_details\":{\"cached_tokens\":40},\"completion_tokens_details\":{\"reasoning_tokens\":10}}}\n\n")
                append("data: [DONE]\n\n")
            }.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"

            // 1. Healthcheck
            val health = MagpieGatewayClient.checkHealth(baseUrl)
            assertTrue(health.healthy)
            assertEquals("v0.1.7848", health.version)

            // 2. Models list
            val models = MagpieGatewayClient.fetchModels(baseUrl, "secret-key")
            assertEquals("Bearer secret-key", capturedAuth)
            assertEquals(2, models.size)
            assertEquals("Claude Sonnet 4.6 (Claude)", models[0].displayName)
            assertEquals(200000, models[0].contextWindow)
            assertEquals(listOf("low", "medium", "high"), models[0].reasoningLevels)
            assertTrue(models[0].supportsImageInput)
            assertFalse(models[1].supportsImageInput)

            // 3. Streaming chat completions (reasoning + text + tool call + usage)
            val fakeBlobs = object : BlobStore {
                override suspend fun put(mimeType: String, data: InputStream): BlobRef = error("unused")
                override suspend fun open(ref: BlobRef): InputStream = ByteArrayInputStream(byteArrayOf(1, 2, 3))
            }
            val request = chatRequest("claude/claude-sonnet-4-6") {
                system = "Be concise"
                messages = listOf(message(Role.USER, textPart("What time is it?")))
                tools = listOf(
                    modelTool(
                        "clock",
                        "Get time",
                        buildJsonObject {
                            put("type", "object")
                            putJsonObject("properties") {}
                        },
                    ),
                )
            }
            val events = MagpieGatewayClient.streamChat(baseUrl, "secret-key", request, fakeBlobs).toList()
            assertTrue(events.any { it is ModelEvent.Started && it.responseId == "chatcmpl-1" })
            assertEquals("Let me check.", events.filterIsInstance<ModelEvent.ReasoningDelta>().joinToString("") { it.text })
            assertEquals("Hello Theta", events.filterIsInstance<ModelEvent.TextDelta>().joinToString("") { it.text })
            val tcStart = events.filterIsInstance<ModelEvent.ToolCallStart>().single()
            assertEquals("call_1", tcStart.wireId)
            assertEquals("clock", tcStart.name)
            assertEquals("{\"tz\":\"UTC\"}", events.filterIsInstance<ModelEvent.ToolCallDelta>().joinToString("") { it.argsFragment })
            val usage = events.filterIsInstance<ModelEvent.Usage>().single().usage
            assertEquals(100L, usage.inputTokens)
            assertEquals(40L, usage.cacheReadTokens)
            assertEquals(25L, usage.outputTokens)
            assertEquals(10L, usage.reasoningTokens)
            val finished = events.filterIsInstance<ModelEvent.Finished>().single()
            assertEquals(FinishReason.TOOL_CALLS, finished.reason)

            // 4. Error mapping (HTTP 429 Quota)
            failRateLimit = true
            val errEvents = MagpieGatewayClient.streamChat(baseUrl, "secret-key", request, fakeBlobs).toList()
            val failed = errEvents.filterIsInstance<ModelEvent.Failed>().single()
            assertEquals(ModelErrorCode.QUOTA, failed.error.code)
            assertEquals(429, failed.error.httpStatus)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun settingsMetadataSwitchesDynamicallyByLocale() {
        val prev = java.util.Locale.getDefault()
        val page = MagpieSettingsPage(ctx = null, controller = null)
        try {
            java.util.Locale.setDefault(java.util.Locale.SIMPLIFIED_CHINESE)
            assertEquals("Magpie 网关", page.title)
            assertEquals("一键下载/启停 Magpie 本地网关、打开 Web 管理页并同步模型", page.summary)

            java.util.Locale.setDefault(java.util.Locale.ENGLISH)
            assertEquals("Magpie Gateway", page.title)
            assertEquals("Download & control Magpie local gateway, open WebUI, and sync models", page.summary)
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }
}
