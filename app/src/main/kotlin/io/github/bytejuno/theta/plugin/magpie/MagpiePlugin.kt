package io.github.bytejuno.theta.plugin.magpie

import androidx.compose.runtime.Composable
import io.github.bytejuno.theta.plugin.magpie.ui.MagpieSettingsScreen
import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.Registration
import io.github.bytejuno.thetacore.sdk.SettingsPage
import io.github.bytejuno.thetacore.sdk.ThetaPlugin

/**
 * Thin-wrapper Magpie AI Gateway plugin for Theta (API Level 2).
 * Downloads upstream static binaries on demand, manages process & keep-alive,
 * opens Magpie's built-in WebUI, and bridges `/v1/models` + `/v1/chat/completions` into Theta.
 */
class MagpiePlugin : ThetaPlugin {
    private val lock = Any()
    private var ctx: PluginContext? = null
    private var controller: MagpieRuntimeController? = null
    private var modelProvider: MagpieModelProvider? = null
    private var providerRegistration: Registration? = null

    override suspend fun onEnable(ctx: PluginContext) {
        this.ctx = ctx
        val ctrl = MagpieRuntimeController(ctx, onModelsRepublish = ::republishModelProvider)
        val provider = MagpieModelProvider(ctx, ctrl)
        controller = ctrl
        modelProvider = provider

        ctx.register(MagpieSettingsPage(ctx, ctrl))
        ctx.register(MagpieStatusTool(ctrl))
        ctx.register(MagpieControlTool(ctrl))
        synchronized(lock) {
            providerRegistration = ctx.register(provider)
        }
        ctrl.initializeAsync()
    }

    override suspend fun onDisable() {
        controller?.shutdownForDisable()
        synchronized(lock) {
            providerRegistration?.revoke()
            providerRegistration = null
            modelProvider = null
            controller = null
            ctx = null
        }
    }

    private fun republishModelProvider() {
        synchronized(lock) {
            val hostCtx = ctx ?: return
            val provider = modelProvider ?: return
            runCatching { providerRegistration?.revoke() }
            providerRegistration = runCatching { hostCtx.register(provider) }.getOrNull()
        }
    }
}

internal class MagpieSettingsPage(
    private val ctx: PluginContext?,
    private val controller: MagpieRuntimeController?,
) : SettingsPage {
    override val id: String = "magpie_gateway_settings"
    override val title: String get() = MagpieL10n.settingsTitle(ctx?.appContext)
    override val summary: String get() = MagpieL10n.settingsSummary(ctx?.appContext)
    override val showInHostSettings: Boolean = true

    @Composable
    override fun Content() {
        MagpieSettingsScreen(ctx = requireNotNull(ctx), controller = requireNotNull(controller))
    }
}
