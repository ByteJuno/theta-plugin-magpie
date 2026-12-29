package io.github.bytejuno.theta.plugin.magpie

import io.github.bytejuno.thetacore.sdk.KeepAliveLease
import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.TerminalMode
import io.github.bytejuno.thetacore.sdk.terminalExecRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

data class MagpieRuntimeState(
    val config: MagpieConfig = MagpieConfig(),
    val apiKey: String = "",
    val webKey: String = "",
    val binaryInstalled: Boolean = false,
    val binaryPath: String = "",
    val linuxEnvInstalled: Boolean = false,
    val running: Boolean = false,
    val healthy: Boolean = false,
    val liveVersion: String = "",
    val starting: Boolean = false,
    val stopping: Boolean = false,
    val downloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadLabel: String = "",
    val refreshingModels: Boolean = false,
    val models: List<MagpieModelDescriptor> = emptyList(),
    val lastError: String? = null,
    val logs: List<String> = emptyList(),
) {
    val gatewayBaseUrl: String get() = config.effectiveGatewayBaseUrl()
    val openAiBaseUrl: String get() = config.effectiveOpenAiBaseUrl()
    val webUrl: String get() = config.effectiveWebUrl(webKey)
    val effectiveApiKey: String get() = MagpieConfig.effectiveApiKey(apiKey)
}

/**
 * Thin-wrapper lifecycle controller for Magpie:
 * - ROOT mode: runs `magpie-cli-android-arm64` natively under `su` process-group supervision (no Linux rootfs needed).
 * - LINUX mode: runs `magpie-cli-linux-arm64` inside Theta's on-demand Linux container (works without Root).
 * - REMOTE mode: connects directly to an existing external Magpie gateway with zero local process.
 */
class MagpieRuntimeController(
    private val ctx: PluginContext,
    private val onModelsRepublish: () -> Unit,
) {
    private val opMutex = Mutex()
    private val logLock = Any()
    private val logRing = ArrayDeque<String>(MAX_LOG_LINES)

    private var keepAliveLease: KeepAliveLease? = null
    private var rootProcess: Process? = null
    private var rootPidFile: File? = null
    private var linuxSessionId: String? = null
    private var logJob: Job? = null

    private val mutableState = MutableStateFlow(buildInitialState())
    val state: StateFlow<MagpieRuntimeState> = mutableState.asStateFlow()

    private fun buildInitialState(): MagpieRuntimeState {
        val config = MagpieConfig.load(ctx.prefs)
        val webKey = MagpieConfig.ensureWebKey(ctx.secrets)
        val apiKey = MagpieConfig.loadApiKey(ctx.secrets)
        val binary = binaryFileFor(config.mode)
        return MagpieRuntimeState(
            config = config,
            apiKey = apiKey,
            webKey = webKey,
            binaryInstalled = binary?.isFile == true && binary.length() > 1024L * 1024L,
            binaryPath = binary?.absolutePath.orEmpty(),
        )
    }

    fun binaryFileFor(mode: MagpieRunMode): File? = when (mode) {
        MagpieRunMode.ROOT -> File(File(ctx.dataDir, "magpie-android"), "magpie")
        MagpieRunMode.LINUX -> runCatching {
            File(File(ctx.workspace.rootDir, ".theta-magpie"), "magpie")
        }.getOrNull()
        MagpieRunMode.REMOTE -> null
    }

    fun initializeAsync() {
        ctx.scope.launch(Dispatchers.IO) {
            refreshStatusAndModels(republish = true)
            val current = mutableState.value
            if (current.config.autoStart && current.config.isLocal && current.binaryInstalled && !current.healthy) {
                start()
            }
        }
    }

    suspend fun updateConfig(
        mode: MagpieRunMode = mutableState.value.config.mode,
        gatewayPort: Int = mutableState.value.config.gatewayPort,
        webPort: Int = mutableState.value.config.webPort,
        remoteGatewayUrl: String = mutableState.value.config.remoteGatewayUrl,
        remoteWebUrl: String = mutableState.value.config.remoteWebUrl,
        githubMirrorPrefix: String = mutableState.value.config.githubMirrorPrefix,
        autoStart: Boolean = mutableState.value.config.autoStart,
        apiKey: String = mutableState.value.apiKey,
    ) = opMutex.withLock {
        val safeGw = MagpieConfig.validatePort(gatewayPort, MagpieConfig.DEFAULT_GATEWAY_PORT)
        val rawWeb = MagpieConfig.validatePort(webPort, MagpieConfig.DEFAULT_WEB_PORT)
        val safeWeb = if (rawWeb == safeGw) (if (safeGw == 65535) 65534 else safeGw + 1) else rawWeb
        val prev = mutableState.value.config
        val modeChanged = prev.mode != mode
        if (modeChanged && mutableState.value.running) {
            stopLocked()
        }
        val next = prev.copy(
            mode = mode,
            gatewayPort = safeGw,
            webPort = safeWeb,
            remoteGatewayUrl = remoteGatewayUrl.trim(),
            remoteWebUrl = remoteWebUrl.trim(),
            githubMirrorPrefix = githubMirrorPrefix.trim(),
            autoStart = autoStart,
        )
        withContext(Dispatchers.IO) {
            MagpieConfig.save(ctx.prefs, next)
            MagpieConfig.saveApiKey(ctx.secrets, apiKey)
        }
        val binary = binaryFileFor(next.mode)
        mutableState.update {
            it.copy(
                config = next,
                apiKey = apiKey.trim(),
                binaryInstalled = binary?.isFile == true && binary.length() > 1024L * 1024L,
                binaryPath = binary?.absolutePath.orEmpty(),
                lastError = null,
            )
        }
        if (next.mode == MagpieRunMode.REMOTE) {
            refreshStatusAndModelsLocked(republish = true)
        }
    }

    suspend fun downloadOrUpdateBinary(): Result<MagpieReleaseInfo> = opMutex.withLock {
        val config = mutableState.value.config
        if (!config.isLocal) {
            return@withLock Result.failure(
                IllegalStateException(MagpieL10n.tr("远程模式无需下载本地内核", "Remote mode does not require a local binary", ctx.appContext)),
            )
        }
        val target = binaryFileFor(config.mode)
            ?: return@withLock Result.failure(
                IOException(MagpieL10n.tr("无法解析目标安装目录", "Cannot resolve target install directory", ctx.appContext)),
            )
        val wasRunning = mutableState.value.running
        if (wasRunning) stopLocked()

        mutableState.update {
            it.copy(
                downloading = true,
                downloadProgress = 0f,
                downloadLabel = MagpieL10n.tr("正在获取最新版本…", "Checking latest release…", ctx.appContext),
                lastError = null,
            )
        }
        return@withLock try {
            val release = MagpieReleaseClient.fetchLatestRelease(config.mode, config.githubMirrorPrefix)
            appendLog(MagpieL10n.tr("发现最新版本 ${release.tag} (${release.assetName})", "Found latest release ${release.tag} (${release.assetName})", ctx.appContext))
            mutableState.update {
                it.copy(downloadLabel = MagpieL10n.tr("正在下载 ${release.tag}…", "Downloading ${release.tag}…", ctx.appContext))
            }
            MagpieReleaseClient.downloadBinary(
                release = release,
                targetBinary = target,
                mirrorPrefix = config.githubMirrorPrefix,
            ) { done, total ->
                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                val mbDone = done / (1024.0 * 1024.0)
                val mbTotal = if (total > 0L) total / (1024.0 * 1024.0) else 0.0
                val label = if (total > 0L) {
                    MagpieL10n.tr(
                        "下载 ${release.tag}: ${"%.1f".format(mbDone)} / ${"%.1f".format(mbTotal)} MB",
                        "Downloading ${release.tag}: ${"%.1f".format(mbDone)} / ${"%.1f".format(mbTotal)} MB",
                        ctx.appContext,
                    )
                } else {
                    MagpieL10n.tr(
                        "下载 ${release.tag}: ${"%.1f".format(mbDone)} MB",
                        "Downloading ${release.tag}: ${"%.1f".format(mbDone)} MB",
                        ctx.appContext,
                    )
                }
                mutableState.update { it.copy(downloadProgress = frac, downloadLabel = label) }
            }
            val updated = config.copy(installedVersion = release.tag, installedAsset = release.assetName)
            withContext(Dispatchers.IO) { MagpieConfig.save(ctx.prefs, updated) }
            appendLog(MagpieL10n.tr("内核安装完成：${release.tag} -> ${target.absolutePath}", "Installed binary: ${release.tag} -> ${target.absolutePath}", ctx.appContext))
            mutableState.update {
                it.copy(
                    config = updated,
                    binaryInstalled = true,
                    binaryPath = target.absolutePath,
                    downloading = false,
                    downloadProgress = 1f,
                    downloadLabel = "",
                    lastError = null,
                )
            }
            if (wasRunning) startLocked()
            Result.success(release)
        } catch (c: CancellationException) {
            mutableState.update { it.copy(downloading = false, downloadLabel = "") }
            throw c
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            appendLog(MagpieL10n.tr("下载失败: $msg", "Download failed: $msg", ctx.appContext))
            mutableState.update { it.copy(downloading = false, downloadLabel = "", lastError = msg) }
            Result.failure(e)
        }
    }

    suspend fun start(): Result<Unit> = opMutex.withLock { startLocked() }

    suspend fun stop(): Result<Unit> = opMutex.withLock {
        stopLocked()
        Result.success(Unit)
    }

    suspend fun restart(): Result<Unit> = opMutex.withLock {
        stopLocked()
        delay(300)
        startLocked()
    }

    suspend fun refreshStatusAndModels(republish: Boolean = true): List<MagpieModelDescriptor> =
        opMutex.withLock { refreshStatusAndModelsLocked(republish) }

    fun clearLogs() {
        synchronized(logLock) { logRing.clear() }
        mutableState.update { it.copy(logs = emptyList()) }
    }

    suspend fun shutdownForDisable() {
        opMutex.withLock { stopLocked() }
    }

    private suspend fun startLocked(): Result<Unit> {
        val current = mutableState.value
        val config = current.config
        if (!config.isLocal) {
            refreshStatusAndModelsLocked(republish = true)
            return if (mutableState.value.healthy) Result.success(Unit)
            else Result.failure(IOException(mutableState.value.lastError ?: MagpieL10n.tr("无法连接远程 Magpie 网关", "Cannot reach remote Magpie gateway", ctx.appContext)))
        }
        if (current.running && current.healthy) return Result.success(Unit)
        val binary = binaryFileFor(config.mode)
        if (binary == null || !binary.isFile || binary.length() <= 1024L * 1024L) {
            val err = MagpieL10n.tr(
                "尚未下载 Magpie 内核，请先点击「下载最新内核」",
                "Magpie binary is not downloaded yet. Tap \"Download latest binary\" first",
                ctx.appContext,
            )
            mutableState.update { it.copy(lastError = err) }
            return Result.failure(IllegalStateException(err))
        }
        MagpieReleaseClient.ensurePortableLayout(binary.parentFile!!)

        // If another Magpie instance is already serving this exact port, adopt its health cleanly.
        val existingHealth = MagpieGatewayClient.checkHealth(config.effectiveGatewayBaseUrl(), timeoutMs = 1_200)
        if (existingHealth.healthy) {
            appendLog(
                MagpieL10n.tr(
                    "检测到 ${config.effectiveGatewayBaseUrl()} 已有运行中的 Magpie (${existingHealth.version})",
                    "Detected running Magpie at ${config.effectiveGatewayBaseUrl()} (${existingHealth.version})",
                    ctx.appContext,
                ),
            )
            mutableState.update {
                it.copy(running = true, healthy = true, liveVersion = existingHealth.version, lastError = null)
            }
            refreshStatusAndModelsLocked(republish = true)
            return Result.success(Unit)
        }

        mutableState.update { it.copy(starting = true, lastError = null) }
        return try {
            when (config.mode) {
                MagpieRunMode.ROOT -> launchRootLocked(binary, config, current.webKey)
                MagpieRunMode.LINUX -> launchLinuxLocked(binary, config, current.webKey)
                MagpieRunMode.REMOTE -> Unit
            }
            acquireKeepAliveLocked(config)
            val becameHealthy = waitForGatewayHealthy(config.effectiveGatewayBaseUrl(), timeoutMs = 15_000L)
            if (becameHealthy.healthy) {
                appendLog(
                    MagpieL10n.tr(
                        "Magpie 网关已就绪 (${becameHealthy.version.ifBlank { config.installedVersion }})",
                        "Magpie gateway ready (${becameHealthy.version.ifBlank { config.installedVersion }})",
                        ctx.appContext,
                    ),
                )
                mutableState.update {
                    it.copy(
                        running = true,
                        starting = false,
                        healthy = true,
                        liveVersion = becameHealthy.version,
                        lastError = null,
                    )
                }
                refreshStatusAndModelsLocked(republish = true)
                Result.success(Unit)
            } else {
                val err = MagpieL10n.tr(
                    "Magpie 启动超时或已退出（${becameHealthy.detail}），请展开运行日志查看详情",
                    "Magpie startup timed out or exited (${becameHealthy.detail}). Check Logs for details",
                    ctx.appContext,
                )
                appendLog(err)
                stopLocked()
                mutableState.update { it.copy(starting = false, lastError = err) }
                Result.failure(IOException(err))
            }
        } catch (c: CancellationException) {
            withContext(NonCancellable) { stopLocked() }
            mutableState.update { it.copy(starting = false) }
            throw c
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            appendLog(MagpieL10n.tr("启动失败: $msg", "Start failed: $msg", ctx.appContext))
            stopLocked()
            mutableState.update { it.copy(starting = false, lastError = msg) }
            Result.failure(e)
        }
    }

    private suspend fun launchRootLocked(binary: File, config: MagpieConfig, webKey: String) = withContext(Dispatchers.IO) {
        val dir = binary.parentFile!!
        val pidFile = File(dir, "magpie.pid")
        pidFile.delete()
        val cmd = buildString {
            append("chmod 755 ").append(shellQuote(binary.absolutePath)).append(" && ")
            append("cd ").append(shellQuote(dir.absolutePath)).append(" && ")
            append("printf '%s' \"\$\$\" > ").append(shellQuote(pidFile.absolutePath)).append(" && ")
            append("exec env ")
            append("HOME=").append(shellQuote(dir.absolutePath)).append(' ')
            append("MAGPIE_ADDR=").append(shellQuote("127.0.0.1:${config.gatewayPort}")).append(' ')
            append("MAGPIE_WEB_KEY=").append(shellQuote(webKey)).append(' ')
            append("MAGPIE_NO_KEYCHAIN=1 ")
            append(shellQuote(binary.absolutePath))
            append(" web --addr ").append(shellQuote("127.0.0.1:${config.webPort}"))
            append(" --no-open --gateway 2>&1")
        }
        val wrapped = "if command -v setsid >/dev/null 2>&1; then exec setsid sh -c ${shellQuote(cmd)}; else exec sh -c ${shellQuote(cmd)}; fi"
        appendLog(
            MagpieL10n.tr(
                "以 Root 模式启动 Magpie (网关 :${config.gatewayPort} / WebUI :${config.webPort})",
                "Starting Magpie in Root mode (gateway :${config.gatewayPort} / WebUI :${config.webPort})",
                ctx.appContext,
            ),
        )
        val process = ProcessBuilder("su", "-c", wrapped)
            .redirectErrorStream(true)
            .start()
        rootProcess = process
        rootPidFile = pidFile
        thread(name = "theta-magpie-root-log", isDaemon = true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        appendLog(line)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                val code = runCatching { process.waitFor() }.getOrNull()
                if (rootProcess === process) {
                    appendLog(MagpieL10n.tr("Magpie 进程已退出 (exit=$code)", "Magpie process exited (exit=$code)", ctx.appContext))
                    mutableState.update { it.copy(running = false, healthy = false) }
                    releaseKeepAlive()
                }
            }
        }
    }

    private suspend fun launchLinuxLocked(binary: File, config: MagpieConfig, webKey: String) {
        val linux = ctx.terminal.linuxEnvironment()
        if (!linux.installed) {
            throw IllegalStateException(
                MagpieL10n.tr(
                    "未安装 Theta Linux 环境，请先到「设置 → 宿主能力」安装 Linux 环境，或切换 Root/远程模式",
                    "Theta Linux environment is not installed. Install it in Settings → Host capabilities, or switch to Root/Remote mode",
                    ctx.appContext,
                ),
            )
        }
        val containerBinary = "/workspace/.theta-magpie/magpie"
        val containerDir = "/workspace/.theta-magpie"
        val command = buildString {
            append("chmod 755 ").append(shellQuote(containerBinary)).append(" && ")
            append("cd ").append(shellQuote(containerDir)).append(" && ")
            append("exec ").append(shellQuote(containerBinary))
            append(" web --addr ").append(shellQuote("127.0.0.1:${config.webPort}"))
            append(" --no-open --gateway")
        }
        appendLog(
            MagpieL10n.tr(
                "以 Linux 环境模式启动 Magpie (网关 :${config.gatewayPort} / WebUI :${config.webPort})",
                "Starting Magpie in Linux mode (gateway :${config.gatewayPort} / WebUI :${config.webPort})",
                ctx.appContext,
            ),
        )
        val session = ctx.terminal.startSession(
            terminalExecRequest(command) {
                mode = TerminalMode.LINUX
                workingDirectory = binary.parentFile?.absolutePath
                environment = mapOf(
                    "HOME" to containerDir,
                    "MAGPIE_ADDR" to "127.0.0.1:${config.gatewayPort}",
                    "MAGPIE_WEB_KEY" to webKey,
                    "MAGPIE_NO_KEYCHAIN" to "1",
                )
            },
            label = "Magpie Gateway",
        )
        linuxSessionId = session.sessionId
        logJob?.cancel()
        logJob = ctx.scope.launch(Dispatchers.IO) {
            var offset = 0L
            while (isActive && linuxSessionId == session.sessionId) {
                val chunk = runCatching { ctx.terminal.readSessionOutput(session.sessionId, offset) }.getOrNull()
                    ?: break
                offset = chunk.nextOffset
                if (chunk.output.isNotEmpty()) {
                    chunk.output.lineSequence().filter { it.isNotBlank() }.forEach(::appendLog)
                }
                if (!chunk.running) {
                    if (linuxSessionId == session.sessionId) {
                        appendLog(MagpieL10n.tr("Linux Magpie 会话已退出 (exit=${chunk.exitCode})", "Linux Magpie session exited (exit=${chunk.exitCode})", ctx.appContext))
                        linuxSessionId = null
                        mutableState.update { it.copy(running = false, healthy = false) }
                        releaseKeepAlive()
                    }
                    break
                }
                delay(1_000)
            }
        }
    }

    private suspend fun stopLocked() {
        mutableState.update { it.copy(stopping = true) }
        logJob?.cancel()
        logJob = null

        val sessionId = linuxSessionId
        linuxSessionId = null
        if (sessionId != null) {
            runCatching { ctx.terminal.stopSession(sessionId) }
        }

        val proc = rootProcess
        val pidFile = rootPidFile
        rootProcess = null
        rootPidFile = null
        if (proc != null || pidFile?.isFile == true) {
            withContext(Dispatchers.IO) {
                val pid = runCatching { pidFile?.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
                if (pid != null && pid > 1) {
                    runCatching {
                        ProcessBuilder(
                            "su", "-c",
                            "kill -TERM -- -$pid 2>/dev/null || kill -TERM $pid 2>/dev/null; sleep 0.2; kill -KILL -- -$pid 2>/dev/null || kill -KILL $pid 2>/dev/null",
                        ).start().waitFor()
                    }
                }
                runCatching { pidFile?.delete() }
                runCatching { proc?.destroyForcibly() }
            }
        }
        releaseKeepAlive()
        mutableState.update {
            it.copy(running = false, healthy = false, stopping = false, liveVersion = "")
        }
    }

    private suspend fun waitForGatewayHealthy(baseUrl: String, timeoutMs: Long): MagpieHealth {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = MagpieHealth(false, detail = "waiting")
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val proc = rootProcess
            if (proc != null && !proc.isAlive) {
                return MagpieHealth(false, detail = "process exited (${runCatching { proc.exitValue() }.getOrNull()})")
            }
            last = MagpieGatewayClient.checkHealth(baseUrl, timeoutMs = 1_500)
            if (last.healthy) return last
            delay(350)
        }
        return last
    }

    private suspend fun refreshStatusAndModelsLocked(republish: Boolean): List<MagpieModelDescriptor> {
        val current = mutableState.value
        val config = current.config
        val linuxInstalled = runCatching { ctx.terminal.linuxEnvironment().installed }.getOrDefault(false)
        val binary = binaryFileFor(config.mode)
        val installed = binary?.isFile == true && binary.length() > 1024L * 1024L
        mutableState.update {
            it.copy(
                refreshingModels = true,
                linuxEnvInstalled = linuxInstalled,
                binaryInstalled = installed,
                binaryPath = binary?.absolutePath.orEmpty(),
            )
        }
        val baseUrl = config.effectiveGatewayBaseUrl()
        val health = if (baseUrl.isNotEmpty()) MagpieGatewayClient.checkHealth(baseUrl, timeoutMs = 2_000)
        else MagpieHealth(false, detail = MagpieL10n.tr("未配置网关地址", "Gateway URL not configured", ctx.appContext))
        val models = if (health.healthy) {
            runCatching { MagpieGatewayClient.fetchModels(baseUrl, current.apiKey, timeoutMs = 4_000) }
                .onFailure { e -> appendLog(MagpieL10n.tr("拉取模型列表失败: ${e.message}", "Failed to fetch models: ${e.message}", ctx.appContext)) }
                .getOrDefault(emptyList())
        } else emptyList()

        val processAlive = rootProcess?.isAlive == true || linuxSessionId != null
        mutableState.update {
            it.copy(
                running = if (config.isLocal) (processAlive || health.healthy) else health.healthy,
                healthy = health.healthy,
                liveVersion = health.version,
                models = models,
                refreshingModels = false,
                lastError = if (!config.isLocal && baseUrl.isNotEmpty() && !health.healthy) {
                    MagpieL10n.tr("无法连接远程 Magpie (${health.detail})", "Cannot reach remote Magpie (${health.detail})", ctx.appContext)
                } else it.lastError,
            )
        }
        if (republish) {
            runCatching { onModelsRepublish() }
        }
        return models
    }

    private fun acquireKeepAliveLocked(config: MagpieConfig) {
        if (!ctx.keepAlive.supported) return
        keepAliveLease?.release()
        keepAliveLease = ctx.keepAlive.acquire(
            id = KEEP_ALIVE_ID,
            title = MagpieL10n.tr("Magpie 网关运行中", "Magpie Gateway running", ctx.appContext),
            detail = "127.0.0.1:${config.gatewayPort} · Web :${config.webPort}",
        )
    }

    private fun releaseKeepAlive() {
        keepAliveLease?.release()
        keepAliveLease = null
    }

    private fun appendLog(line: String) {
        val clean = line.trimEnd()
        if (clean.isEmpty()) return
        val snapshot = synchronized(logLock) {
            if (logRing.size >= MAX_LOG_LINES) logRing.removeFirst()
            logRing.addLast(clean)
            logRing.toList()
        }
        mutableState.update { it.copy(logs = snapshot) }
    }

    companion object {
        private const val KEEP_ALIVE_ID = "magpie_gateway"
        private const val MAX_LOG_LINES = 120

        internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}
