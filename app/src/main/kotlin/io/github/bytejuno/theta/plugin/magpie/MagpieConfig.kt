package io.github.bytejuno.theta.plugin.magpie

import io.github.bytejuno.thetacore.sdk.PluginPrefs
import io.github.bytejuno.thetacore.sdk.PluginSecrets
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom

enum class MagpieRunMode(val wireName: String) {
    ROOT("root"),
    LINUX("linux"),
    REMOTE("remote");

    companion object {
        fun parse(raw: String?): MagpieRunMode =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: ROOT
    }
}

data class MagpieConfig(
    val mode: MagpieRunMode = MagpieRunMode.ROOT,
    val gatewayPort: Int = DEFAULT_GATEWAY_PORT,
    val webPort: Int = DEFAULT_WEB_PORT,
    val remoteGatewayUrl: String = "",
    val remoteWebUrl: String = "",
    val githubMirrorPrefix: String = "",
    val autoStart: Boolean = false,
    val installedVersion: String = "",
    val installedAsset: String = "",
) {
    val isLocal: Boolean get() = mode != MagpieRunMode.REMOTE

    fun effectiveGatewayBaseUrl(): String =
        if (isLocal) "http://127.0.0.1:$gatewayPort"
        else normalizeGatewayBaseUrl(remoteGatewayUrl)

    fun effectiveOpenAiBaseUrl(): String {
        val base = effectiveGatewayBaseUrl()
        return if (base.isEmpty()) "" else "$base/v1"
    }

    fun effectiveWebUrl(webKey: String): String =
        if (isLocal) buildLocalWebUrl(webPort, webKey)
        else normalizeWebUrl(remoteWebUrl)

    companion object {
        const val DEFAULT_GATEWAY_PORT = 3425
        const val DEFAULT_WEB_PORT = 3430
        const val DEFAULT_LOOPBACK_API_KEY = "magpie"

        private const val PREF_MODE = "magpie.mode"
        private const val PREF_GATEWAY_PORT = "magpie.gateway_port"
        private const val PREF_WEB_PORT = "magpie.web_port"
        private const val PREF_REMOTE_GATEWAY_URL = "magpie.remote_gateway_url"
        private const val PREF_REMOTE_WEB_URL = "magpie.remote_web_url"
        private const val PREF_GITHUB_MIRROR = "magpie.github_mirror"
        private const val PREF_AUTO_START = "magpie.auto_start"
        private const val PREF_INSTALLED_VERSION = "magpie.installed_version"
        private const val PREF_INSTALLED_ASSET = "magpie.installed_asset"

        private const val SECRET_WEB_KEY = "magpie.web_key"
        private const val SECRET_API_KEY = "magpie.api_key"

        private val WEB_KEY_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~".toCharArray()
        private val random = SecureRandom()

        fun validatePort(port: Int, fallback: Int): Int =
            if (port in 1024..65535) port else fallback

        fun normalizeGatewayBaseUrl(raw: String): String {
            var trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            if (!trimmed.contains("://")) {
                trimmed = "http://$trimmed"
            }
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return ""
            val scheme = parsed.scheme?.lowercase() ?: return ""
            if (scheme != "http" && scheme != "https") return ""
            if (parsed.host.isNullOrBlank()) return ""
            var path = parsed.rawPath.orEmpty().trimEnd('/')
            if (path.endsWith("/v1")) {
                path = path.removeSuffix("/v1").trimEnd('/')
            }
            val authority = parsed.rawAuthority ?: return ""
            return "$scheme://$authority$path"
        }

        fun normalizeWebUrl(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (!trimmed.contains("://")) {
                trimmed = "http://$trimmed"
            }
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return ""
            val scheme = parsed.scheme?.lowercase() ?: return ""
            if (scheme != "http" && scheme != "https") return ""
            if (parsed.host.isNullOrBlank()) return ""
            return trimmed
        }

        fun buildLocalWebUrl(webPort: Int, webKey: String): String {
            val encoded = URLEncoder.encode(webKey, Charsets.UTF_8.name())
            return "http://127.0.0.1:$webPort/?k=$encoded"
        }

        fun applyMirrorPrefix(url: String, mirrorPrefix: String): String {
            val clean = mirrorPrefix.trim()
            if (clean.isEmpty()) return url
            val normalized = if (clean.endsWith('/')) clean else "$clean/"
            return if (url.startsWith(normalized)) url else "$normalized$url"
        }

        fun effectiveApiKey(storedApiKey: String?): String =
            storedApiKey?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LOOPBACK_API_KEY

        fun generateWebKey(length: Int = 32): String {
            val chars = CharArray(length.coerceAtLeast(16)) {
                WEB_KEY_ALPHABET[random.nextInt(WEB_KEY_ALPHABET.size)]
            }
            return String(chars)
        }

        fun load(prefs: PluginPrefs): MagpieConfig {
            val gwPort = validatePort(prefs.get(PREF_GATEWAY_PORT)?.toIntOrNull() ?: DEFAULT_GATEWAY_PORT, DEFAULT_GATEWAY_PORT)
            val rawWebPort = validatePort(prefs.get(PREF_WEB_PORT)?.toIntOrNull() ?: DEFAULT_WEB_PORT, DEFAULT_WEB_PORT)
            val webPort = if (rawWebPort == gwPort) (if (gwPort == 65535) 65534 else gwPort + 1) else rawWebPort
            return MagpieConfig(
                mode = MagpieRunMode.parse(prefs.get(PREF_MODE)),
                gatewayPort = gwPort,
                webPort = webPort,
                remoteGatewayUrl = prefs.get(PREF_REMOTE_GATEWAY_URL).orEmpty(),
                remoteWebUrl = prefs.get(PREF_REMOTE_WEB_URL).orEmpty(),
                githubMirrorPrefix = prefs.get(PREF_GITHUB_MIRROR).orEmpty(),
                autoStart = prefs.get(PREF_AUTO_START) == "true",
                installedVersion = prefs.get(PREF_INSTALLED_VERSION).orEmpty(),
                installedAsset = prefs.get(PREF_INSTALLED_ASSET).orEmpty(),
            )
        }

        fun save(prefs: PluginPrefs, config: MagpieConfig) {
            prefs.put(PREF_MODE, config.mode.wireName)
            prefs.put(PREF_GATEWAY_PORT, config.gatewayPort.toString())
            prefs.put(PREF_WEB_PORT, config.webPort.toString())
            prefs.put(PREF_REMOTE_GATEWAY_URL, config.remoteGatewayUrl.trim())
            prefs.put(PREF_REMOTE_WEB_URL, config.remoteWebUrl.trim())
            prefs.put(PREF_GITHUB_MIRROR, config.githubMirrorPrefix.trim())
            prefs.put(PREF_AUTO_START, if (config.autoStart) "true" else "false")
            prefs.put(PREF_INSTALLED_VERSION, config.installedVersion.trim())
            prefs.put(PREF_INSTALLED_ASSET, config.installedAsset.trim())
        }

        fun ensureWebKey(secrets: PluginSecrets): String {
            val existing = runCatching { secrets.get(SECRET_WEB_KEY) }.getOrNull()?.trim()
            if (!existing.isNullOrEmpty() && existing.length >= 16) return existing
            val created = generateWebKey()
            runCatching { secrets.put(SECRET_WEB_KEY, created) }
            return created
        }

        fun loadApiKey(secrets: PluginSecrets): String =
            runCatching { secrets.get(SECRET_API_KEY) }.getOrNull().orEmpty()

        fun saveApiKey(secrets: PluginSecrets, value: String) {
            val clean = value.trim()
            if (clean.isEmpty()) secrets.remove(SECRET_API_KEY)
            else secrets.put(SECRET_API_KEY, clean)
        }
    }
}
