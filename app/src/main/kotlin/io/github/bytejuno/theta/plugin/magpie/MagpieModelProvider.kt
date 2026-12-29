package io.github.bytejuno.theta.plugin.magpie

import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.protocol.*
import kotlinx.coroutines.flow.Flow

/**
 * Exposes all models currently served by the connected Magpie gateway directly inside
 * Theta's model picker, streaming via Magpie's OpenAI-compatible `/v1/chat/completions`.
 */
class MagpieModelProvider(
    private val ctx: PluginContext,
    private val controller: MagpieRuntimeController,
) : ModelProvider {
    override val id: String = EXTENSION_ID
    override val displayName: String get() = MagpieL10n.settingsTitle(ctx.appContext)
    override val authMethods: List<AuthMethod> = listOf(AuthMethod.None)

    override suspend fun listModels(auth: Credentials): List<ModelInfo> {
        val state = controller.state.value
        val cached = state.models
        if (cached.isNotEmpty() && state.healthy) {
            return cached.map { it.toSdkModelInfo() }
        }
        val baseUrl = state.gatewayBaseUrl
        if (baseUrl.isEmpty()) return emptyList()
        val fetched = runCatching {
            MagpieGatewayClient.fetchModels(baseUrl, state.apiKey, timeoutMs = 2_500)
        }.getOrDefault(emptyList())
        return fetched.map { it.toSdkModelInfo() }
    }

    override fun executionMode(request: ChatRequest): ModelExecutionMode =
        ModelExecutionMode.GENERATION_ONLY

    override fun chat(request: ChatRequest, auth: Credentials): Flow<ModelEvent> {
        val state = controller.state.value
        return MagpieGatewayClient.streamChat(
            baseUrl = state.gatewayBaseUrl,
            apiKey = state.apiKey,
            request = request,
            blobs = ctx.blobs,
        )
    }

    companion object {
        const val EXTENSION_ID = "magpie_gateway"
    }
}
