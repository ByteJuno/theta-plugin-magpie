package io.github.bytejuno.theta.plugin.magpie

import io.github.bytejuno.thetacore.sdk.*
import kotlinx.serialization.json.*

class MagpieStatusTool(
    private val controller: MagpieRuntimeController,
) : Tool {
    override val id: String = "magpie_status"
    override val spec: ToolSpec = ToolSpec(
        name = "magpie_status",
        description = "Check Magpie AI gateway runtime status, mode (root/linux/remote), installed version, WebUI link, and currently served models.",
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("refresh") {
                    put("type", "boolean")
                    put("description", "Refresh live gateway health and model catalog before returning.")
                }
            }
            put("additionalProperties", false)
        },
        risk = ToolRisk.READ,
        idempotent = true,
        parallelSafe = true,
        timeoutMs = 15_000L,
    )

    override suspend fun call(args: JsonObject, env: ToolEnv): ToolResult {
        val refresh = args["refresh"]?.jsonPrimitive?.booleanOrNull ?: true
        if (refresh) controller.refreshStatusAndModels(republish = true)
        val s = controller.state.value
        val structured = buildJsonObject {
            put("mode", s.config.mode.wireName)
            put("binaryInstalled", s.binaryInstalled)
            put("installedVersion", s.config.installedVersion)
            put("running", s.running)
            put("healthy", s.healthy)
            put("liveVersion", s.liveVersion)
            put("gatewayBaseUrl", s.gatewayBaseUrl)
            put("openAiBaseUrl", s.openAiBaseUrl)
            put("webUiConfigured", s.webUrl.isNotEmpty())
            put("modelCount", s.models.size)
            putJsonArray("models") {
                s.models.take(50).forEach { m ->
                    addJsonObject {
                        put("id", m.id)
                        put("displayName", m.displayName)
                        if (m.owner.isNotEmpty()) put("owner", m.owner)
                    }
                }
            }
            s.lastError?.let { put("lastError", it) }
        }
        val summary = buildString {
            append("Magpie (").append(s.config.mode.wireName).append("): ")
            append(if (s.healthy) "running (${s.liveVersion.ifBlank { s.config.installedVersion }})" else "stopped/unreachable")
            append(", models=").append(s.models.size)
            if (s.openAiBaseUrl.isNotEmpty()) append(", baseUrl=").append(s.openAiBaseUrl)
        }
        return ToolResult(text = summary, structured = structured, effect = ToolEffect.NONE)
    }
}

class MagpieControlTool(
    private val controller: MagpieRuntimeController,
) : Tool {
    override val id: String = "magpie_control"
    override val spec: ToolSpec = ToolSpec(
        name = "magpie_control",
        description = "Control the local Magpie AI gateway (start, stop, restart), refresh available models, or inspect subscription quotas.",
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("action") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add("start"); add("stop"); add("restart"); add("models"); add("quotas")
                    }
                }
            }
            putJsonArray("required") { add("action") }
            put("additionalProperties", false)
        },
        risk = ToolRisk.DEVICE_CONTROL,
        timeoutMs = 30_000L,
    )

    override suspend fun call(args: JsonObject, env: ToolEnv): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult("Missing action parameter.", isError = true, effect = ToolEffect.NONE)
        return when (action) {
            "start" -> {
                val res = controller.start()
                if (res.isSuccess) {
                    val s = controller.state.value
                    ToolResult("Magpie started (${s.models.size} models available).", effect = ToolEffect.APPLIED)
                } else {
                    ToolResult(res.exceptionOrNull()?.message ?: "Failed to start Magpie.", isError = true, effect = ToolEffect.NONE)
                }
            }
            "stop" -> {
                controller.stop()
                ToolResult("Magpie stopped.", effect = ToolEffect.APPLIED)
            }
            "restart" -> {
                val res = controller.restart()
                if (res.isSuccess) ToolResult("Magpie restarted.", effect = ToolEffect.APPLIED)
                else ToolResult(res.exceptionOrNull()?.message ?: "Failed to restart Magpie.", isError = true, effect = ToolEffect.UNKNOWN)
            }
            "models" -> {
                val models = controller.refreshStatusAndModels(republish = true)
                val structured = buildJsonObject {
                    put("count", models.size)
                    putJsonArray("models") {
                        models.forEach { m ->
                            addJsonObject {
                                put("id", m.id)
                                put("displayName", m.displayName)
                            }
                        }
                    }
                }
                ToolResult("Refreshed ${models.size} Magpie model(s).", structured = structured, effect = ToolEffect.NONE)
            }
            "quotas" -> {
                val s = controller.state.value
                if (!s.healthy) {
                    return ToolResult("Magpie gateway is not reachable.", isError = true, effect = ToolEffect.NONE)
                }
                val raw = runCatching { MagpieGatewayClient.fetchQuotas(s.gatewayBaseUrl, s.apiKey) }
                raw.fold(
                    onSuccess = { body ->
                        val parsed = runCatching { Json.parseToJsonElement(body) }.getOrNull()
                        ToolResult(text = body.take(4_000), structured = parsed, effect = ToolEffect.NONE)
                    },
                    onFailure = { e ->
                        ToolResult(e.message ?: "Failed to query Magpie quotas.", isError = true, effect = ToolEffect.NONE)
                    },
                )
            }
            else -> ToolResult("Unsupported action: $action", isError = true, effect = ToolEffect.NONE)
        }
    }
}
