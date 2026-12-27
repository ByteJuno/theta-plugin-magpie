package io.github.bytejuno.theta.plugin.magpie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.bytejuno.theta.plugin.magpie.MagpieConfig
import io.github.bytejuno.theta.plugin.magpie.MagpieRunMode
import io.github.bytejuno.theta.plugin.magpie.MagpieRuntimeController
import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MagpieSettingsScreen(
    ctx: PluginContext,
    controller: MagpieRuntimeController,
) {
    val state by controller.state.collectAsState()
    val tokens = ThetaUi.tokens
    val scope = rememberCoroutineScope()
    val busy = state.starting || state.stopping || state.downloading

    var gwPortDraft by remember(state.config.gatewayPort) { mutableStateOf(state.config.gatewayPort.toString()) }
    var webPortDraft by remember(state.config.webPort) { mutableStateOf(state.config.webPort.toString()) }
    var remoteGwDraft by remember(state.config.remoteGatewayUrl) { mutableStateOf(state.config.remoteGatewayUrl) }
    var remoteWebDraft by remember(state.config.remoteWebUrl) { mutableStateOf(state.config.remoteWebUrl) }
    var mirrorDraft by remember(state.config.githubMirrorPrefix) { mutableStateOf(state.config.githubMirrorPrefix) }
    var apiKeyDraft by remember(state.apiKey) { mutableStateOf(state.apiKey) }
    var showLogs by remember { mutableStateOf(false) }
    var copyFeedback by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        controller.refreshStatusAndModels(republish = true)
    }

    fun copyText(label: String, value: String) {
        if (value.isBlank()) return
        val cm = ctx.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Magpie", value))
        copyFeedback = "已复制 $label"
    }

    fun openExternalBrowser(url: String) {
        if (url.isBlank()) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.appContext.startActivity(intent)
        }
    }

    fun openInThetaBrowser(url: String) {
        if (url.isBlank()) return
        scope.launch {
            try {
                ctx.browser.open(url)
                ctx.browser.requestManualTakeover("管理 Magpie 提供商与账号池")
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                openExternalBrowser(url)
            }
        }
    }

    ThetaSettingsPage(
        title = "Magpie 网关",
        subtitle = "薄壳管理 · 上游内核直下 · 模型自动同步",
        canGoBack = !state.downloading,
    ) {
        // 1. Live Status & Quick Controls
        ThetaSectionTitle("运行状态")
        ThetaCard {
            Column(
                Modifier.fillMaxWidth().padding(tokens.pageInset),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        ThetaText(
                            text = when {
                                state.healthy -> "网关运行中"
                                state.starting -> "正在启动…"
                                state.stopping -> "正在停止…"
                                state.downloading -> "正在下载内核…"
                                !state.config.isLocal -> "远程网关未连接"
                                !state.binaryInstalled -> "尚未下载内核"
                                else -> "已停止"
                            },
                            role = ThetaTextRole.TITLE_MEDIUM,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val versionText = state.liveVersion.ifBlank { state.config.installedVersion }
                        ThetaText(
                            text = buildString {
                                append("模式：")
                                append(modeLabel(state.config.mode))
                                if (versionText.isNotBlank()) append(" · 内核 $versionText")
                                append(" · 已发现 ${state.models.size} 个模型")
                            },
                            role = ThetaTextRole.BODY_SMALL,
                            color = tokens.onSurfaceVariant,
                        )
                    }
                    ThetaStatusBadge(
                        label = if (state.healthy) "在线" else "离线",
                        positive = state.healthy,
                    )
                }

                if (state.downloading || state.starting || state.stopping || state.refreshingModels) {
                    if (state.downloading && state.downloadProgress > 0f) {
                        ThetaLinearProgress(progress = { state.downloadProgress })
                    } else {
                        ThetaLinearProgress()
                    }
                    if (state.downloadLabel.isNotBlank()) {
                        ThetaText(state.downloadLabel, role = ThetaTextRole.BODY_SMALL, color = tokens.primary)
                    }
                }

                state.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    ThetaText(err, role = ThetaTextRole.BODY_SMALL, color = tokens.error)
                }
                copyFeedback?.let { msg ->
                    ThetaText(msg, role = ThetaTextRole.BODY_SMALL, color = tokens.primary)
                }

                ThetaDivider(insetStart = 0.dp)

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.config.isLocal) {
                        if (!state.healthy) {
                            ThetaPrimaryButton(
                                enabled = !busy && state.binaryInstalled,
                                onClick = { scope.launch { controller.start() } },
                            ) { ThetaText("启动网关") }
                        } else {
                            ThetaTonalButton(
                                enabled = !busy,
                                onClick = { scope.launch { controller.stop() } },
                            ) { ThetaText("停止网关") }
                            ThetaSecondaryButton(
                                enabled = !busy,
                                onClick = { scope.launch { controller.restart() } },
                            ) { ThetaText("重启") }
                        }
                    } else {
                        ThetaPrimaryButton(
                            enabled = !busy && state.gatewayBaseUrl.isNotBlank(),
                            onClick = { scope.launch { controller.refreshStatusAndModels(republish = true) } },
                        ) { ThetaText("检测连接并同步模型") }
                    }

                    if (state.webUrl.isNotBlank() && (state.healthy || !state.config.isLocal)) {
                        ThetaTonalButton(
                            enabled = !busy,
                            onClick = { openExternalBrowser(state.webUrl) },
                        ) { ThetaText("浏览器打开管理页") }
                        ThetaSecondaryButton(
                            enabled = !busy,
                            onClick = { openInThetaBrowser(state.webUrl) },
                        ) { ThetaText("内置浏览器打开") }
                    }
                }
            }
        }

        // 2. Runtime Mode & Binary Management
        ThetaSectionTitle("运行模式与内核")
        ThetaCard {
            Column(
                Modifier.fillMaxWidth().padding(tokens.pageInset),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val modes = listOf(MagpieRunMode.ROOT, MagpieRunMode.LINUX, MagpieRunMode.REMOTE)
                ThetaSegmentedTabs(
                    labels = listOf("Root 直跑", "Linux 环境", "远程网关"),
                    selectedIndex = modes.indexOf(state.config.mode).coerceAtLeast(0),
                    enabled = !busy,
                    onSelect = { idx ->
                        val picked = modes[idx]
                        scope.launch { controller.updateConfig(mode = picked) }
                    },
                )

                ThetaText(
                    text = when (state.config.mode) {
                        MagpieRunMode.ROOT -> "直接从 yetone/magpie-releases 下载 magpie-cli-android-arm64 静态二进制，通过 Root 后台保活运行，无需 Linux 环境，数据保存在插件私有目录。"
                        MagpieRunMode.LINUX -> if (state.linuxEnvInstalled) {
                            "使用 Theta 内置 Linux 环境运行 magpie-cli-linux-arm64（免 Root 可用），数据保存在工作区 .theta-magpie 目录。"
                        } else {
                            "当前尚未安装 Theta Linux 环境：请先到「设置 → 宿主能力」安装 Linux 环境，或改用 Root 直跑 / 远程网关。"
                        }
                        MagpieRunMode.REMOTE -> "连接运行在电脑、NAS 或 VPS 上的 Magpie 网关，手机端零后台进程、零耗电。"
                    },
                    role = ThetaTextRole.BODY_SMALL,
                    color = tokens.onSurfaceVariant,
                )

                if (state.config.isLocal) {
                    ThetaTextField(
                        value = mirrorDraft,
                        onValueChange = { mirrorDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("GitHub 下载加速前缀（可选）") },
                        placeholder = { ThetaText("留空直连，例如 https://gh-proxy.com/") },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThetaPrimaryButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    controller.updateConfig(githubMirrorPrefix = mirrorDraft)
                                    controller.downloadOrUpdateBinary()
                                }
                            },
                        ) {
                            ThetaText(if (state.binaryInstalled) "检查并更新 Magpie 内核" else "下载最新 Magpie 内核")
                        }
                    }
                    ThetaDivider(insetStart = 0.dp)
                    ThetaSwitchRow(
                        title = "启用插件时自动启动 Magpie",
                        subtitle = "Theta 启动后自动在后台拉起本地网关并同步模型",
                        checked = state.config.autoStart,
                        enabled = !busy,
                        onCheckedChange = { checked ->
                            scope.launch { controller.updateConfig(autoStart = checked) }
                        },
                    )
                } else {
                    ThetaTextField(
                        value = remoteGwDraft,
                        onValueChange = { remoteGwDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("远程 Magpie 网关地址") },
                        placeholder = { ThetaText("例如 http://192.168.1.10:3425") },
                    )
                    ThetaTextField(
                        value = remoteWebDraft,
                        onValueChange = { remoteWebDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("远程 Web 管理页地址（可选）") },
                        placeholder = { ThetaText("例如 http://192.168.1.10:3430/?k=...") },
                    )
                    ThetaTextField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { ThetaText("Gateway API Key（可选，本机默认 magpie）") },
                        placeholder = { ThetaText("远程共享时填写 Magpie 生成的网关密钥") },
                    )
                    ThetaPrimaryButton(
                        enabled = !busy && remoteGwDraft.isNotBlank(),
                        onClick = {
                            scope.launch {
                                controller.updateConfig(
                                    remoteGatewayUrl = remoteGwDraft,
                                    remoteWebUrl = remoteWebDraft,
                                    apiKey = apiKeyDraft,
                                )
                            }
                        },
                    ) { ThetaText("保存远程配置并同步") }
                }
            }
        }

        // 3. Discovered Models (synced into Theta Model Picker)
        ThetaSectionTitle("模型同步（直接出现在 Theta 模型选择器）")
        ThetaCard {
            Column(
                Modifier.fillMaxWidth().padding(tokens.pageInset),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ThetaText(
                        text = if (state.models.isEmpty()) "暂无可用模型" else "已同步 ${state.models.size} 个模型",
                        role = ThetaTextRole.TITLE_SMALL,
                    )
                    ThetaSecondaryButton(
                        enabled = !busy && !state.refreshingModels,
                        onClick = { scope.launch { controller.refreshStatusAndModels(republish = true) } },
                    ) { ThetaText("刷新模型") }
                }
                if (state.models.isEmpty()) {
                    ThetaText(
                        text = "请先启动 Magpie，打开上方 Web 管理页添加你的模型或订阅账号，然后点「刷新模型」，模型会自动出现在聊天页「Magpie 网关」分组下。",
                        role = ThetaTextRole.BODY_SMALL,
                        color = tokens.onSurfaceVariant,
                    )
                } else {
                    state.models.take(20).forEachIndexed { idx, model ->
                        if (idx > 0) ThetaDivider(insetStart = 0.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            ThetaText(
                                text = model.displayName,
                                role = ThetaTextRole.BODY_MEDIUM,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            ThetaText(
                                text = buildString {
                                    append(model.id)
                                    model.contextWindow?.let { append(" · ${it / 1000}k") }
                                    if (model.owner.isNotBlank()) append(" · ${model.owner}")
                                },
                                role = ThetaTextRole.LABEL_SMALL,
                                color = tokens.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (state.models.size > 20) {
                        ThetaText(
                            text = "其余 ${state.models.size - 20} 个模型可在聊天页模型选择器中查看。",
                            role = ThetaTextRole.BODY_SMALL,
                            color = tokens.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // 4. Connection Details (for manual Provider / Anthropic / Responses protocol use)
        if (state.gatewayBaseUrl.isNotBlank()) {
            ThetaSectionTitle("接入地址（也可手动添加到自带模型连接）")
            ThetaCard {
                Column(
                    Modifier.fillMaxWidth().padding(tokens.pageInset),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ThetaText(
                        text = "插件会自动以 OpenAI 兼容协议暴露全部模型；如果你需要 Anthropic / Responses 原生协议，也可以直接复制下方地址到 Theta「模型与提供商」：",
                        role = ThetaTextRole.BODY_SMALL,
                        color = tokens.onSurfaceVariant,
                    )
                    ThetaText("OpenAI Base URL: ${state.openAiBaseUrl}", role = ThetaTextRole.BODY_SMALL)
                    ThetaText("Anthropic / Gemini Base URL: ${state.gatewayBaseUrl}", role = ThetaTextRole.BODY_SMALL)
                    ThetaText("API Key: ${state.effectiveApiKey}", role = ThetaTextRole.BODY_SMALL)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThetaSecondaryButton(onClick = { copyText("OpenAI URL", state.openAiBaseUrl) }) {
                            ThetaText("复制 /v1 地址")
                        }
                        ThetaSecondaryButton(onClick = { copyText("API Key", state.effectiveApiKey) }) {
                            ThetaText("复制 API Key")
                        }
                        if (state.webUrl.isNotBlank()) {
                            ThetaSecondaryButton(onClick = { copyText("Web 管理页链接", state.webUrl) }) {
                                ThetaText("复制管理页链接")
                            }
                        }
                    }
                }
            }
        }

        // 5. Local Ports & Runtime Logs
        if (state.config.isLocal) {
            ThetaSectionTitle("本地端口与日志")
            ThetaCard {
                Column(
                    Modifier.fillMaxWidth().padding(tokens.pageInset),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ThetaTextField(
                            value = gwPortDraft,
                            onValueChange = { if (it.all(Char::isDigit) && it.length <= 5) gwPortDraft = it },
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { ThetaText("网关端口") },
                        )
                        ThetaTextField(
                            value = webPortDraft,
                            onValueChange = { if (it.all(Char::isDigit) && it.length <= 5) webPortDraft = it },
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { ThetaText("WebUI 端口") },
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThetaSecondaryButton(
                            enabled = !busy,
                            onClick = {
                                val gw = gwPortDraft.toIntOrNull() ?: MagpieConfig.DEFAULT_GATEWAY_PORT
                                val web = webPortDraft.toIntOrNull() ?: MagpieConfig.DEFAULT_WEB_PORT
                                scope.launch {
                                    controller.updateConfig(
                                        gatewayPort = gw,
                                        webPort = web,
                                        githubMirrorPrefix = mirrorDraft,
                                    )
                                }
                            },
                        ) { ThetaText("保存端口设置") }
                        ThetaSecondaryButton(onClick = { showLogs = !showLogs }) {
                            ThetaText(if (showLogs) "收起日志" else "查看运行日志 (${state.logs.size})")
                        }
                        if (showLogs && state.logs.isNotEmpty()) {
                            ThetaSecondaryButton(onClick = { controller.clearLogs() }) {
                                ThetaText("清空日志")
                            }
                        }
                    }
                    if (showLogs) {
                        ThetaDivider(insetStart = 0.dp)
                        if (state.logs.isEmpty()) {
                            ThetaText("暂无运行日志。", role = ThetaTextRole.BODY_SMALL, color = tokens.onSurfaceVariant)
                        } else {
                            ThetaText(
                                text = state.logs.takeLast(40).joinToString("\n"),
                                role = ThetaTextRole.LABEL_SMALL,
                                color = tokens.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        ThetaHintText("本插件为薄壳管理工具，不包含任何第三方网关二进制；所有内核均从 yetone/magpie-releases 按需下载。")
    }
}

private fun modeLabel(mode: MagpieRunMode): String = when (mode) {
    MagpieRunMode.ROOT -> "Root 直跑"
    MagpieRunMode.LINUX -> "Linux 环境"
    MagpieRunMode.REMOTE -> "远程网关"
}
