package io.github.bytejuno.theta.plugin.magpie

import io.github.bytejuno.thetacore.sdk.protocol.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64

data class MagpieHealth(
    val healthy: Boolean,
    val version: String = "",
    val detail: String = "",
)

data class MagpieModelDescriptor(
    val id: String,
    val displayName: String,
    val owner: String = "",
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val reasoningLevels: List<String>? = null,
    val supportsImageInput: Boolean = true,
) {
    fun toSdkModelInfo(): ModelInfo = modelInfo(id) {
        displayName = this@MagpieModelDescriptor.displayName.ifBlank { id }
        contextWindow = this@MagpieModelDescriptor.contextWindow
        maxOutputTokens = this@MagpieModelDescriptor.maxOutputTokens
        reasoningLevels = this@MagpieModelDescriptor.reasoningLevels
        inputKinds = if (supportsImageInput) setOf(MediaKind.IMAGE) else emptySet()
        tools = toolSupport(supported = true) {
            parallel = true
            forcedChoice = true
        }
        promptCache = true
    }
}

/**
 * Pure JDK-HTTP client talking to Magpie's standard OpenAI-compatible gateway API:
 * - `GET /` healthcheck
 * - `GET /v1/models` live model catalog
 * - `GET /v1/magpie/quotas` subscription quota summary
 * - `POST /v1/chat/completions` SSE streaming with text, reasoning, tool calls, images, and usage
 */
object MagpieGatewayClient {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkHealth(baseUrl: String, timeoutMs: Int = 2_500): MagpieHealth = withContext(Dispatchers.IO) {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return@withContext MagpieHealth(false, detail = "Gateway URL not configured")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$clean/").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(8_192) }.orEmpty()
            if (code == 200 && body.contains("\"magpie\"", ignoreCase = true)) {
                val version = runCatching {
                    json.parseToJsonElement(body).jsonObject["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }.getOrDefault("")
                MagpieHealth(healthy = true, version = version, detail = "OK")
            } else {
                MagpieHealth(healthy = false, detail = "HTTP $code")
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            MagpieHealth(healthy = false, detail = e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun fetchModels(baseUrl: String, apiKey: String, timeoutMs: Int = 5_000): List<MagpieModelDescriptor> =
        withContext(Dispatchers.IO) {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.isEmpty()) return@withContext emptyList()
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$clean/v1/models").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    setRequestProperty("Authorization", "Bearer ${MagpieConfig.effectiveApiKey(apiKey)}")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("GET /v1/models failed with HTTP $code: ${body.take(200)}")
                }
                parseModelsJson(body)
            } finally {
                conn?.disconnect()
            }
        }

    fun parseModelsJson(body: String): List<MagpieModelDescriptor> {
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"] as? JsonArray ?: return emptyList()
        return data.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val label = obj["magpie_label"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: id
            val owner = obj["magpie_by"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: obj["owned_by"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val ctxWindow = obj["context_window"]?.jsonPrimitive?.intOrNull
                ?: obj["context_length"]?.jsonPrimitive?.intOrNull
            val maxOut = obj["max_output_tokens"]?.jsonPrimitive?.intOrNull
                ?: obj["max_completion_tokens"]?.jsonPrimitive?.intOrNull
            val efforts = ((obj["reasoning_efforts"] ?: obj["supported_effort_levels"]) as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.takeIf { it.isNotEmpty() }
            val modalities = (obj["input_modalities"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                ?.toSet()
            val supportsImage = modalities == null || "image" in modalities
            MagpieModelDescriptor(
                id = id,
                displayName = label,
                owner = owner,
                contextWindow = ctxWindow,
                maxOutputTokens = maxOut,
                reasoningLevels = efforts,
                supportsImageInput = supportsImage,
            )
        }
    }

    suspend fun fetchQuotas(baseUrl: String, apiKey: String, timeoutMs: Int = 8_000): String =
        withContext(Dispatchers.IO) {
            val clean = baseUrl.trim().trimEnd('/')
            require(clean.isNotEmpty()) { "Gateway URL not configured" }
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$clean/v1/magpie/quotas").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    setRequestProperty("Authorization", "Bearer ${MagpieConfig.effectiveApiKey(apiKey)}")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(32_768) }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("GET /v1/magpie/quotas failed with HTTP $code: ${body.take(200)}")
                }
                body
            } finally {
                conn?.disconnect()
            }
        }

    fun streamChat(
        baseUrl: String,
        apiKey: String,
        request: ChatRequest,
        blobs: BlobStore,
    ): Flow<ModelEvent> = modelEventFlow {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) {
            failed(modelError(ModelErrorCode.NETWORK, "Magpie gateway is not configured or not running."))
            return@modelEventFlow
        }
        val payload = buildChatRequestBody(request, blobs)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$clean/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Authorization", "Bearer ${MagpieConfig.effectiveApiKey(apiKey)}")
            }
            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(2_048) }.orEmpty()
                val msg = extractErrorMessage(errBody).ifBlank { "Magpie gateway returned HTTP $status" }
                failed(modelError(mapHttpErrorCode(status, msg), msg, httpStatus = status))
                return@modelEventFlow
            }

            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            var startedEmitted = false
            var nextPartIndex = 0
            var reasoningIndex: Int? = null
            var textIndex: Int? = null
            val toolPartByWireIndex = linkedMapOf<Int, Int>()
            val endedParts = mutableSetOf<Int>()
            var lastFinishRaw: String? = null
            var latestUsage: TokenUsage? = null

            suspend fun endPart(idx: Int?) {
                if (idx != null && endedParts.add(idx)) partEnd(idx)
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                val rawLine = reader.readLine() ?: break
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith(":")) continue
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") break
                val chunk = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue

                // Surface inline gateway error objects inside SSE stream.
                chunk["error"]?.let { errElem ->
                    val errMsg = extractErrorMessage(errElem.toString()).ifBlank { "Gateway stream error" }
                    failed(modelError(ModelErrorCode.SERVER, errMsg))
                    return@modelEventFlow
                }

                if (!startedEmitted) {
                    started(
                        responseId = chunk["id"]?.jsonPrimitive?.contentOrNull,
                        model = chunk["model"]?.jsonPrimitive?.contentOrNull ?: request.model,
                    )
                    startedEmitted = true
                }

                chunk["usage"]?.let { usageElem ->
                    (usageElem as? JsonObject)?.let { u ->
                        latestUsage = parseUsage(u)
                    }
                }

                val choices = chunk["choices"] as? JsonArray ?: continue
                val choice = choices.firstOrNull() as? JsonObject ?: continue
                choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    lastFinishRaw = it
                }
                val delta = choice["delta"] as? JsonObject ?: continue

                val reasoningChunk = delta["reasoning_content"]?.jsonPrimitive?.contentOrNull
                    ?: delta["reasoning"]?.jsonPrimitive?.contentOrNull
                if (!reasoningChunk.isNullOrEmpty()) {
                    val idx = reasoningIndex ?: (nextPartIndex++).also { reasoningIndex = it }
                    reasoningDelta(idx, reasoningChunk)
                }

                val textChunk = delta["content"]?.jsonPrimitive?.contentOrNull
                if (!textChunk.isNullOrEmpty()) {
                    endPart(reasoningIndex)
                    val idx = textIndex ?: (nextPartIndex++).also { textIndex = it }
                    textDelta(idx, textChunk)
                }

                val toolCalls = delta["tool_calls"] as? JsonArray
                if (toolCalls != null) {
                    endPart(reasoningIndex)
                    endPart(textIndex)
                    for (item in toolCalls) {
                        val tc = item as? JsonObject ?: continue
                        val wireIdx = tc["index"]?.jsonPrimitive?.intOrNull ?: 0
                        val fn = tc["function"] as? JsonObject
                        val existingPart = toolPartByWireIndex[wireIdx]
                        val partIdx = if (existingPart == null) {
                            val allocated = nextPartIndex++
                            toolPartByWireIndex[wireIdx] = allocated
                            val wireId = tc["id"]?.jsonPrimitive?.contentOrNull
                            val name = fn?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                            toolCallStart(allocated, wireId, name)
                            allocated
                        } else existingPart
                        val argsDelta = fn?.get("arguments")?.jsonPrimitive?.contentOrNull
                        if (!argsDelta.isNullOrEmpty()) {
                            toolCallDelta(partIdx, argsDelta)
                        }
                    }
                }
            }

            if (!startedEmitted) {
                started(responseId = null, model = request.model)
            }
            endPart(reasoningIndex)
            endPart(textIndex)
            toolPartByWireIndex.values.forEach { endPart(it) }
            latestUsage?.let { usage(it) }
            val finish = mapFinishReason(lastFinishRaw, hasToolCalls = toolPartByWireIndex.isNotEmpty())
            finished(finish, lastFinishRaw)
        } catch (c: CancellationException) {
            throw c
        } catch (timeout: SocketTimeoutException) {
            failed(modelError(ModelErrorCode.TIMEOUT, timeout.message ?: "Request timed out"))
        } catch (e: Exception) {
            failed(modelError(ModelErrorCode.NETWORK, e.message ?: e.javaClass.simpleName))
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    internal suspend fun buildChatRequestBody(request: ChatRequest, blobs: BlobStore): JsonObject = buildJsonObject {
        put("model", request.model)
        put("stream", true)
        putJsonObject("stream_options") { put("include_usage", true) }
        putJsonArray("messages") {
            request.system?.takeIf { it.isNotBlank() }?.let { sys ->
                addJsonObject {
                    put("role", "system")
                    put("content", sys)
                }
            }
            for (msg in request.messages) {
                when (msg.role) {
                    Role.TOOL -> {
                        for (part in msg.parts.filterIsInstance<ContentPart.ToolResult>()) {
                            val combined = part.content.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }
                            addJsonObject {
                                put("role", "tool")
                                put("tool_call_id", part.binding?.wireId ?: part.callId)
                                put("content", combined)
                            }
                        }
                    }
                    Role.ASSISTANT -> {
                        val text = msg.parts.filterIsInstance<ContentPart.Text>().joinToString("") { it.text }
                        val calls = msg.parts.filterIsInstance<ContentPart.ToolCall>()
                        addJsonObject {
                            put("role", "assistant")
                            if (text.isNotEmpty() || calls.isEmpty()) put("content", text)
                            else put("content", JsonNull)
                            if (calls.isNotEmpty()) {
                                putJsonArray("tool_calls") {
                                    for (tc in calls) {
                                        addJsonObject {
                                            put("id", tc.binding?.wireId ?: tc.callId)
                                            put("type", "function")
                                            putJsonObject("function") {
                                                put("name", tc.name)
                                                put("arguments", tc.argsJson)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Role.USER -> {
                        val mediaParts = msg.parts.filterIsInstance<ContentPart.Media>().filter { it.kind == MediaKind.IMAGE }
                        if (mediaParts.isEmpty()) {
                            val text = msg.parts.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }
                            addJsonObject {
                                put("role", "user")
                                put("content", text)
                            }
                        } else {
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("content") {
                                    for (part in msg.parts) {
                                        when (part) {
                                            is ContentPart.Text -> if (part.text.isNotEmpty()) {
                                                addJsonObject {
                                                    put("type", "text")
                                                    put("text", part.text)
                                                }
                                            }
                                            is ContentPart.Media -> if (part.kind == MediaKind.IMAGE) {
                                                val bytes = runCatching { blobs.readBytes(part.blob) }.getOrNull()
                                                if (bytes != null && bytes.isNotEmpty()) {
                                                    val b64 = Base64.getEncoder().encodeToString(bytes)
                                                    val mime = part.blob.mimeType.ifBlank { "image/jpeg" }
                                                    addJsonObject {
                                                        put("type", "image_url")
                                                        putJsonObject("image_url") {
                                                            put("url", "data:$mime;base64,$b64")
                                                        }
                                                    }
                                                }
                                            }
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in request.tools) {
                    addJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", tool.inputSchema)
                        }
                    }
                }
            }
            when (val choice = request.toolChoice) {
                ToolChoice.Auto -> put("tool_choice", "auto")
                ToolChoice.None -> put("tool_choice", "none")
                ToolChoice.Required -> put("tool_choice", "required")
                is ToolChoice.Named -> putJsonObject("tool_choice") {
                    put("type", "function")
                    putJsonObject("function") { put("name", choice.name) }
                }
            }
            request.parallelToolCalls?.let { put("parallel_tool_calls", it) }
        }
        request.maxOutputTokens?.let { put("max_tokens", it) }
        request.temperature?.let { put("temperature", it) }
        request.topP?.let { put("top_p", it) }
        request.reasoningLevel?.takeIf { it.isNotBlank() }?.let { put("reasoning_effort", it) }
        if (request.stopSequences.isNotEmpty()) {
            putJsonArray("stop") { request.stopSequences.forEach { add(it) } }
        }
        request.responseSchema?.let { schema ->
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "response")
                    put("schema", schema)
                }
            }
        }
        for ((k, v) in request.extraBody) {
            if (k !in RESERVED_BODY_KEYS) put(k, v)
        }
    }

    private fun parseUsage(obj: JsonObject): TokenUsage {
        val promptDetails = obj["prompt_tokens_details"] as? JsonObject
        val completionDetails = obj["completion_tokens_details"] as? JsonObject
        return tokenUsage(
            inputTokens = obj["prompt_tokens"]?.jsonPrimitive?.longOrNull
                ?: obj["input_tokens"]?.jsonPrimitive?.longOrNull,
            cacheReadTokens = promptDetails?.get("cached_tokens")?.jsonPrimitive?.longOrNull,
            cacheWriteTokens = obj["cache_creation_input_tokens"]?.jsonPrimitive?.longOrNull,
            outputTokens = obj["completion_tokens"]?.jsonPrimitive?.longOrNull
                ?: obj["output_tokens"]?.jsonPrimitive?.longOrNull,
            reasoningTokens = completionDetails?.get("reasoning_tokens")?.jsonPrimitive?.longOrNull,
        )
    }

    private fun mapFinishReason(raw: String?, hasToolCalls: Boolean): FinishReason = when (raw?.lowercase()) {
        "tool_calls", "function_call" -> FinishReason.TOOL_CALLS
        "length", "max_tokens" -> FinishReason.LENGTH
        "content_filter" -> FinishReason.CONTENT_FILTER
        "stop" -> if (hasToolCalls) FinishReason.TOOL_CALLS else FinishReason.STOP
        null -> if (hasToolCalls) FinishReason.TOOL_CALLS else FinishReason.STOP
        else -> FinishReason.OTHER
    }

    private fun mapHttpErrorCode(status: Int, message: String): ModelErrorCode = when {
        status == 401 || status == 403 -> ModelErrorCode.AUTH
        status == 404 -> ModelErrorCode.MODEL_NOT_FOUND
        status == 429 -> if (message.contains("quota", ignoreCase = true)) ModelErrorCode.QUOTA else ModelErrorCode.RATE_LIMIT
        status == 408 || status == 504 -> ModelErrorCode.TIMEOUT
        status == 529 || status == 503 -> ModelErrorCode.OVERLOADED
        status in 500..599 -> ModelErrorCode.SERVER
        status == 400 -> if (message.contains("context", ignoreCase = true)) ModelErrorCode.CONTEXT_TOO_LONG else ModelErrorCode.INVALID_REQUEST
        else -> ModelErrorCode.UNKNOWN
    }

    private fun extractErrorMessage(raw: String): String {
        val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return raw.trim().take(300)
        val nested = (parsed["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
        return (nested ?: parsed["message"]?.jsonPrimitive?.contentOrNull ?: raw).trim().take(300)
    }

    private val RESERVED_BODY_KEYS = setOf("model", "messages", "stream", "stream_options")
}
