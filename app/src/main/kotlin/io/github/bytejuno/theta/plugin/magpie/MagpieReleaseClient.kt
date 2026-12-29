package io.github.bytejuno.theta.plugin.magpie

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class MagpieReleaseInfo(
    val tag: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

/**
 * Ultra-thin downloader for upstream `yetone/magpie-releases` static Go binaries.
 * Never pins or hardcodes provider logic; users update the upstream binary directly.
 */
object MagpieReleaseClient {
    const val LATEST_RELEASE_API = "https://api.github.com/repos/yetone/magpie-releases/releases/latest"
    private const val USER_AGENT = "Theta-Magpie-Plugin/0.1"
    private const val MAX_BINARY_BYTES = 256L * 1024L * 1024L

    fun assetNameFor(mode: MagpieRunMode): String = when (mode) {
        MagpieRunMode.ROOT -> "magpie-cli-android-arm64"
        MagpieRunMode.LINUX -> "magpie-cli-linux-arm64"
        MagpieRunMode.REMOTE -> error("Remote mode does not require a local binary")
    }

    fun parseReleaseJson(jsonText: String, assetName: String): MagpieReleaseInfo {
        val root = Json.parseToJsonElement(jsonText).jsonObject
        val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(tag.isNotEmpty()) { "Missing tag_name in release metadata" }
        val assets = root["assets"]?.jsonArray ?: error("Missing assets array in release metadata")
        val match = assets.firstOrNull { elem ->
            elem.jsonObject["name"]?.jsonPrimitive?.contentOrNull == assetName
        }?.jsonObject ?: throw IOException("Release $tag does not contain asset '$assetName'")
        val url = match["browser_download_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val size = match["size"]?.jsonPrimitive?.longOrNull ?: -1L
        require(url.startsWith("https://") || url.startsWith("http://")) { "Invalid download URL for $assetName" }
        return MagpieReleaseInfo(tag = tag, assetName = assetName, downloadUrl = url, sizeBytes = size)
    }

    fun isElfMagic(header: ByteArray, length: Int): Boolean =
        length >= 4 &&
            header[0] == 0x7F.toByte() &&
            header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() &&
            header[3] == 'F'.code.toByte()

    suspend fun fetchLatestRelease(
        mode: MagpieRunMode,
        mirrorPrefix: String = "",
        apiUrl: String = LATEST_RELEASE_API,
    ): MagpieReleaseInfo = withContext(Dispatchers.IO) {
        val assetName = assetNameFor(mode)
        val effectiveApi = if (mirrorPrefix.isNotBlank() && apiUrl == LATEST_RELEASE_API) {
            // Try direct GitHub API first; fall back to mirror if blocked.
            runCatching { httpGetText(apiUrl) }.getOrElse {
                httpGetText(MagpieConfig.applyMirrorPrefix(apiUrl, mirrorPrefix))
            }
        } else {
            httpGetText(apiUrl)
        }
        parseReleaseJson(effectiveApi, assetName)
    }

    suspend fun downloadBinary(
        release: MagpieReleaseInfo,
        targetBinary: File,
        mirrorPrefix: String = "",
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val dir = requireNotNull(targetBinary.parentFile) { "Invalid target binary path" }
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Cannot create Magpie directory: ${dir.absolutePath}")
        }
        val url = MagpieConfig.applyMirrorPrefix(release.downloadUrl, mirrorPrefix)
        val tempFile = File(dir, "${targetBinary.name}.download.tmp")
        tempFile.delete()
        val conn = openConnection(url, connectTimeoutMs = 15_000, readTimeoutMs = 60_000)
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                throw IOException("Download failed with HTTP $status from $url")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.sizeBytes
            if (total > MAX_BINARY_BYTES) {
                throw IOException("Binary exceeds safety size limit ($total bytes)")
            }
            var downloaded = 0L
            var checkedHeader = false
            val buffer = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (!checkedHeader) {
                            if (!isElfMagic(buffer, read)) {
                                throw IOException("Downloaded payload is not a valid ARM64 ELF binary (mirror or network error)")
                            }
                            checkedHeader = true
                        }
                        downloaded += read
                        if (downloaded > MAX_BINARY_BYTES) {
                            throw IOException("Downloaded binary exceeded safety size limit")
                        }
                        output.write(buffer, 0, read)
                        onProgress(downloaded, total)
                    }
                    output.fd.sync()
                }
            }
            if (!checkedHeader || downloaded < 1024L * 1024L) {
                throw IOException("Downloaded binary appears incomplete ($downloaded bytes)")
            }
            tempFile.setExecutable(true, false)
            if (targetBinary.exists() && !targetBinary.delete()) {
                // Best-effort overwrite fallback if delete fails before rename.
                tempFile.copyTo(targetBinary, overwrite = true)
                tempFile.delete()
            } else if (!tempFile.renameTo(targetBinary)) {
                tempFile.copyTo(targetBinary, overwrite = true)
                tempFile.delete()
            }
            targetBinary.setExecutable(true, false)
            ensurePortableLayout(dir)
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    /** Creates `.portable` and `data/` beside the binary so Magpie keeps all state inside plugin storage. */
    fun ensurePortableLayout(binaryDir: File) {
        if (!binaryDir.exists()) binaryDir.mkdirs()
        val marker = File(binaryDir, ".portable")
        if (!marker.exists()) marker.createNewFile()
        val dataDir = File(binaryDir, "data")
        if (!dataDir.exists()) dataDir.mkdirs()
    }

    internal fun httpGetText(url: String): String {
        val conn = openConnection(url, connectTimeoutMs = 10_000, readTimeoutMs = 20_000, accept = "application/vnd.github+json")
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException(
                    MagpieL10n.tr(
                        "GitHub 版本查询失败，HTTP $code: ${body.take(200)}",
                        "GitHub release check failed, HTTP $code: ${body.take(200)}",
                    ),
                )
            }
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, connectTimeoutMs: Int, readTimeoutMs: Int, accept: String? = null): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                if (accept != null) setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || ++redirects > 6) {
                    throw IOException(
                        MagpieL10n.tr(
                            "下载重定向地址缺失或跳转次数过多",
                            "Download redirect location missing or too many redirects",
                        ),
                    )
                }
                current = URL(URL(current), location).toString()
                continue
            }
            return conn
        }
    }
}
