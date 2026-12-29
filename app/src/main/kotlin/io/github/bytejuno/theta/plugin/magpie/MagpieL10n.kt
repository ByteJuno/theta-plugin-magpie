package io.github.bytejuno.theta.plugin.magpie

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

internal object MagpieL10n {
    fun resolveLocale(context: Context? = null): Locale {
        if (context != null) {
            val appLocales = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.getSystemService(LocaleManager::class.java)?.applicationLocales
                } else {
                    null
                }
            }.getOrNull()
            if (appLocales != null && !appLocales.isEmpty) {
                appLocales[0]?.let { return it }
            }
            val cfgLocales = runCatching { context.resources?.configuration?.locales }.getOrNull()
            if (cfgLocales != null && !cfgLocales.isEmpty) {
                cfgLocales[0]?.let { return it }
            }
        }
        return Locale.getDefault()
    }

    fun isChinese(locale: Locale = Locale.getDefault()): Boolean =
        locale.language.equals("zh", ignoreCase = true)

    fun isChinese(context: Context?): Boolean = isChinese(resolveLocale(context))

    fun tr(zh: String, en: String, context: Context? = null): String =
        if (isChinese(context)) zh else en

    @Composable
    fun isChineseUi(): Boolean {
        val config = LocalConfiguration.current
        val context = LocalContext.current
        val appLocales = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales
            } else {
                null
            }
        }.getOrNull()
        val locale = when {
            appLocales != null && !appLocales.isEmpty -> appLocales[0] ?: Locale.getDefault()
            !config.locales.isEmpty -> config.locales[0] ?: Locale.getDefault()
            else -> Locale.getDefault()
        }
        return isChinese(locale)
    }

    fun settingsTitle(context: Context? = null): String =
        tr("Magpie 网关", "Magpie Gateway", context)

    fun settingsSummary(context: Context? = null): String = tr(
        "一键下载/启停 Magpie 本地网关、打开 Web 管理页并同步模型",
        "Download & control Magpie local gateway, open WebUI, and sync models",
        context,
    )
}

@Composable
internal fun magpieUiTr(zh: String, en: String): String =
    if (MagpieL10n.isChineseUi()) zh else en
