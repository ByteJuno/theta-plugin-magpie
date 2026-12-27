package io.github.bytejuno.theta.plugin.magpie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.bytejuno.theta.plugin.magpie.MagpieConfig
import io.github.bytejuno.theta.plugin.magpie.MagpieRunMode
import io.github.bytejuno.theta.plugin.magpie.MagpieRuntimeController
import io.github.bytejuno.theta.plugin.magpie.MagpieRuntimeState
import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class MagpieRoute {
    HOME,
    MODELS,
    ENDPOINTS,
    CONFIG,
    LOGS,
}

@Composable
fun MagpieSettingsScreen(
    ctx: PluginContext,
    controller: MagpieRuntimeController,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val busy = state.starting || state.stopping || state.downloading
    var route by rememberSaveable { mutableStateOf(MagpieRoute.HOME) }
    var feedback by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        controller.refreshStatusAndModels(republish = true)
    }

    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(2_400L)
            feedback = null
        }
    }

    fun copyText(label: String, value: String) {
        if (value.isBlank()) return
        val cm = ctx.appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Magpie", value))
        feedback = "已复制 $label"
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

    Crossfade(targetState = route, label = "magpie_route") { current ->
        when (current) {
            MagpieRoute.HOME -> MagpieHomePage(
                state = state,
                busy = busy,
                feedback = feedback,
                onSelectMode = { mode -> scope.launch { controller.updateConfig(mode = mode) } },
                onStart = { scope.launch { controller.start() } },
                onStop = { scope.launch { controller.stop() } },
                onRestart = { scope.launch { controller.restart() } },
                onDownload = { scope.launch { controller.downloadOrUpdateBinary() } },
                onRefresh = { scope.launch { controller.refreshStatusAndModels(republish = true) } },
                onToggleAutoStart = { checked -> scope.launch { controller.updateConfig(autoStart = checked) } },
                onOpenExternalWeb = { openExternalBrowser(state.webUrl) },
                onOpenInternalWeb = { openInThetaBrowser(state.webUrl) },
                onNavigate = { route = it },
            )

            MagpieRoute.MODELS -> MagpieModelsPage(
                state = state,
                busy = busy,
                onBack = { route = MagpieRoute.HOME },
                onRefresh = { scope.launch { controller.refreshStatusAndModels(republish = true) } },
                onCopyModelId = { id -> copyText("模型 ID", id) },
                feedback = feedback,
            )

            MagpieRoute.ENDPOINTS -> MagpieEndpointsPage(
                state = state,
                feedback = feedback,
                onBack = { route = MagpieRoute.HOME },
                onCopy = ::copyText,
                onOpenExternalWeb = { openExternalBrowser(state.webUrl) },
                onOpenInternalWeb = { openInThetaBrowser(state.webUrl) },
            )

            MagpieRoute.CONFIG -> MagpieConfigPage(
                state = state,
                busy = busy,
                feedback = feedback,
                onBack = { route = MagpieRoute.HOME },
                onDownload = { mirror ->
                    scope.launch {
                        controller.updateConfig(githubMirrorPrefix = mirror)
                        controller.downloadOrUpdateBinary()
                    }
                },
                onSaveLocalPorts = { gw, web, mirror ->
                    scope.launch {
                        controller.updateConfig(
                            gatewayPort = gw,
                            webPort = web,
                            githubMirrorPrefix = mirror,
                        )
                        feedback = "已保存本地端口与镜像配置"
                    }
                },
                onSaveRemote = { gwUrl, webUrl, apiKey ->
                    scope.launch {
                        controller.updateConfig(
                            remoteGatewayUrl = gwUrl,
                            remoteWebUrl = webUrl,
                            apiKey = apiKey,
                        )
                        feedback = "已保存远程网关配置"
                    }
                },
                onRestart = { scope.launch { controller.restart() } },
            )

            MagpieRoute.LOGS -> MagpieLogsPage(
                state = state,
                feedback = feedback,
                onBack = { route = MagpieRoute.HOME },
                onCopyLogs = { copyText("运行日志", state.logs.joinToString("\n")) },
                onClearLogs = { controller.clearLogs(); feedback = "已清空运行日志" },
            )
        }
    }
}

@Composable
private fun MagpieHomePage(
    state: MagpieRuntimeState,
    busy: Boolean,
    feedback: String?,
    onSelectMode: (MagpieRunMode) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onDownload: () -> Unit,
    onRefresh: () -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onOpenExternalWeb: () -> Unit,
    onOpenInternalWeb: () -> Unit,
    onNavigate: (MagpieRoute) -> Unit,
) {
    val tokens = ThetaUi.tokens
    val modes = remember { listOf(MagpieRunMode.ROOT, MagpieRunMode.LINUX, MagpieRunMode.REMOTE) }

    ThetaSettingsPage(
        title = "Magpie 网关",
        canGoBack = !state.downloading,
    ) {
        // Mode switcher outside cards, matching Theta's native segmented tabs style.
        ThetaSegmentedTabs(
            labels = listOf("Root 直跑", "Linux 环境", "远程网关"),
            selectedIndex = modes.indexOf(state.config.mode).coerceAtLeast(0),
            enabled = !busy,
            onSelect = { idx -> onSelectMode(modes[idx]) },
        )

        feedback?.let { FeedbackStrip(it, isError = false) }
        state.lastError?.takeIf { it.isNotBlank() }?.let { FeedbackStrip(it, isError = true) }

        // Hero status card
        ThetaCard {
            Column(
                Modifier.fillMaxWidth().padding(tokens.pageInset),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        ThetaText(
                            text = when {
                                state.healthy -> "网关运行中"
                                state.starting -> "正在启动网关…"
                                state.stopping -> "正在停止网关…"
                                state.downloading -> "正在下载内核…"
                                !state.config.isLocal && state.gatewayBaseUrl.isBlank() -> "尚未配置远程地址"
                                !state.config.isLocal -> "远程网关未连接"
                                !state.binaryInstalled -> "尚未下载内核"
                                else -> "网关已停止"
                            },
                            role = ThetaTextRole.TITLE_LARGE,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val versionText = state.liveVersion.ifBlank { state.config.installedVersion }
                        ThetaText(
                            text = buildString {
                                append(modeLabel(state.config.mode))
                                if (versionText.isNotBlank()) append(" · $versionText")
                                append(" · ${state.models.size} 个模型")
                            },
                            role = ThetaTextRole.BODY_SMALL,
                            color = tokens.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    ThetaStatusBadge(
                        label = if (state.healthy) "在线" else "离线",
                        positive = state.healthy,
                    )
                }

                if (state.downloading || state.starting || state.stopping || state.refreshingModels) {
                    if (state.downloading && state.downloadProgress > 0f) {
                        ThetaLinearProgress(Modifier.fillMaxWidth(), progress = { state.downloadProgress })
                    } else {
                        ThetaLinearProgress(Modifier.fillMaxWidth())
                    }
                    if (state.downloadLabel.isNotBlank()) {
                        ThetaText(state.downloadLabel, role = ThetaTextRole.LABEL_MEDIUM, color = tokens.primary)
                    }
                }

                // Clean equal-width primary action bar (no ragged FlowRow wrapping)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        state.config.isLocal && !state.binaryInstalled -> {
                            ThetaPrimaryButton(
                                enabled = !busy,
                                onClick = onDownload,
                                modifier = Modifier.weight(1f),
                            ) {
                                ThetaText("下载最新内核", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        state.config.isLocal && !state.healthy -> {
                            ThetaPrimaryButton(
                                enabled = !busy,
                                onClick = onStart,
                                modifier = Modifier.weight(1f),
                            ) {
                                ThetaText("启动网关", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            ThetaSecondaryButton(
                                enabled = !busy,
                                onClick = { onNavigate(MagpieRoute.CONFIG) },
                                modifier = Modifier.weight(1f),
                            ) {
                                ThetaText("内核与端口", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        state.config.isLocal && state.healthy -> {
                            ThetaPrimaryButton(
                                enabled = !busy && state.webUrl.isNotBlank(),
                                onClick = onOpenExternalWeb,
                                modifier = Modifier.weight(1f),
                            ) {
                                ThetaText("打开管理页", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            ThetaSecondaryButton(
                                enabled = !busy,
                                onClick = onStop,
                                modifier = Modifier.weight(1f),
                            ) {
                                ThetaText("停止网关", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        else -> {
                            if (state.gatewayBaseUrl.isBlank()) {
                                ThetaPrimaryButton(
                                    enabled = !busy,
                                    onClick = { onNavigate(MagpieRoute.CONFIG) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    ThetaText("配置远程网关", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                ThetaPrimaryButton(
                                    enabled = !busy && !state.refreshingModels,
                                    onClick = onRefresh,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    ThetaText("检测并同步", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (state.webUrl.isNotBlank()) {
                                    ThetaSecondaryButton(
                                        enabled = !busy,
                                        onClick = onOpenExternalWeb,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        ThetaText("管理页", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Mode explanation hint (concise)
        ThetaHintText(
            when (state.config.mode) {
                MagpieRunMode.ROOT -> "Root 直跑：按需从 yetone/magpie-releases 拉取 arm64 静态二进制并后台保活，无需 Linux 环境。"
                MagpieRunMode.LINUX -> if (state.linuxEnvInstalled) {
                    "Linux 环境：在 Theta 内置 Linux 中运行 Magpie（免 Root 可用）。"
                } else {
                    "尚未安装 Theta Linux 环境：请先前往「设置 → 宿主能力」安装，或切换至 Root 直跑 / 远程网关。"
                }
                MagpieRunMode.REMOTE -> "远程网关：直连电脑、NAS 或服务器上的 Magpie，手机端零后台进程。"
            },
        )

        // Structured navigation group matching Theta Settings Hub
        ThetaSectionTitle("管理与同步")
        ThetaCard {
            ThetaLinkRow(
                title = "已同步模型",
                summary = if (state.models.isEmpty()) "启动后在管理页添加提供商，即可自动出现在 Theta 模型选择器"
                else "已同步到聊天页「Magpie 网关」分组",
                trailingContent = { ValueTrailing("${state.models.size} 个", if (state.models.isNotEmpty()) tokens.primary else tokens.onSurfaceVariant) },
                onClick = { onNavigate(MagpieRoute.MODELS) },
            )
            if (state.webUrl.isNotBlank() && (state.healthy || !state.config.isLocal)) {
                ThetaDivider()
                ThetaLinkRow(
                    title = "内置浏览器打开管理页",
                    summary = "无需跳出 Theta，直接配置账号池与模型分组",
                    enabled = !busy,
                    onClick = onOpenInternalWeb,
                )
            }
            if (state.gatewayBaseUrl.isNotBlank()) {
                ThetaDivider()
                ThetaLinkRow(
                    title = "接入地址与 API Key",
                    summary = "复制 OpenAI / Anthropic / Gemini 兼容地址",
                    onClick = { onNavigate(MagpieRoute.ENDPOINTS) },
                )
            }
            ThetaDivider()
            ThetaLinkRow(
                title = if (state.config.isLocal) "内核更新与端口设置" else "远程连接配置",
                summary = if (state.config.isLocal) {
                    "网关 :${state.config.gatewayPort} · 管理页 :${state.config.webPort}"
                } else {
                    state.gatewayBaseUrl.ifBlank { "点击填写远程网关地址与密钥" }
                },
                enabled = !busy,
                onClick = { onNavigate(MagpieRoute.CONFIG) },
            )
            if (state.config.isLocal) {
                ThetaDivider()
                ThetaLinkRow(
                    title = "运行日志",
                    summary = if (state.logs.isEmpty()) "暂无日志输出" else state.logs.last(),
                    trailingContent = { ValueTrailing("${state.logs.size} 条", tokens.onSurfaceVariant) },
                    onClick = { onNavigate(MagpieRoute.LOGS) },
                )
            }
        }

        if (state.config.isLocal) {
            ThetaSectionTitle("运行选项")
            ThetaCard {
                ThetaSwitchRow(
                    title = "启用插件时自动启动",
                    subtitle = "Theta 启动后自动在后台拉起本地网关并同步模型",
                    checked = state.config.autoStart,
                    enabled = !busy,
                    onCheckedChange = onToggleAutoStart,
                )
                if (state.healthy) {
                    ThetaDivider()
                    ThetaLinkRow(
                        title = "重启网关并刷新模型",
                        summary = "修改端口或更新内核后重新拉起进程",
                        enabled = !busy,
                        onClick = onRestart,
                    )
                }
            }
        }
    }
}

@Composable
private fun MagpieModelsPage(
    state: MagpieRuntimeState,
    busy: Boolean,
    feedback: String?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onCopyModelId: (String) -> Unit,
) {
    val tokens = ThetaUi.tokens
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(state.models, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) state.models
        else state.models.filter {
            it.displayName.lowercase().contains(q) || it.id.lowercase().contains(q) || it.owner.lowercase().contains(q)
        }
    }

    ThetaSettingsPage(
        title = "已同步模型",
        onBack = onBack,
    ) {
        if (state.refreshingModels) ThetaLinearProgress(Modifier.fillMaxWidth())
        feedback?.let { FeedbackStrip(it, isError = false) }

        if (state.models.size > 6 || query.isNotEmpty()) {
            ThetaTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { ThetaText("搜索模型名称、ID 或提供商") },
            )
        }

        ThetaSecondaryButton(
            enabled = !busy && !state.refreshingModels,
            onClick = onRefresh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            ThetaText(if (state.refreshingModels) "正在刷新…" else "刷新模型列表")
        }

        if (filtered.isEmpty()) {
            ThetaEmptyStateCard(
                title = if (state.models.isEmpty()) "暂无可用模型" else "没有匹配的模型",
                message = if (state.models.isEmpty()) {
                    "请先启动 Magpie，在管理页添加提供商或订阅账号后点击刷新。"
                } else {
                    "尝试调整搜索关键词。"
                },
            )
        } else {
            ThetaSectionTitle("共 ${filtered.size} 个模型（轻点可复制 ID）")
            ThetaCard {
                filtered.forEachIndexed { idx, model ->
                    if (idx > 0) ThetaDivider()
                    val meta = buildString {
                        append(model.id)
                        model.contextWindow?.let { append(" · ${it / 1000}k") }
                        if (model.owner.isNotBlank()) append(" · ${model.owner}")
                        if (!model.reasoningLevels.isNullOrEmpty()) append(" · 思考")
                    }
                    ThetaLinkRow(
                        title = model.displayName,
                        summary = meta,
                        trailingContent = {
                            if (model.supportsImageInput) {
                                ThetaStatusBadge(label = "视觉", positive = false)
                            }
                        },
                        onClick = { onCopyModelId(model.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MagpieEndpointsPage(
    state: MagpieRuntimeState,
    feedback: String?,
    onBack: () -> Unit,
    onCopy: (String, String) -> Unit,
    onOpenExternalWeb: () -> Unit,
    onOpenInternalWeb: () -> Unit,
) {
    ThetaSettingsPage(
        title = "接入地址与密钥",
        onBack = onBack,
    ) {
        feedback?.let { FeedbackStrip(it, isError = false) }
        ThetaHintText("插件已自动把模型同步进聊天页「Magpie 网关」分组；如需在自带模型连接里手动使用 Anthropic / Responses 等协议，可轻点下方条目复制。")

        ThetaSectionTitle("协议端点（点击复制）")
        ThetaCard {
            ThetaLinkRow(
                title = "OpenAI 兼容 Base URL",
                summary = state.openAiBaseUrl,
                trailingContent = { CopyPill() },
                onClick = { onCopy("OpenAI Base URL", state.openAiBaseUrl) },
            )
            ThetaDivider()
            ThetaLinkRow(
                title = "Anthropic / Gemini 根地址",
                summary = state.gatewayBaseUrl,
                trailingContent = { CopyPill() },
                onClick = { onCopy("网关根地址", state.gatewayBaseUrl) },
            )
            ThetaDivider()
            ThetaLinkRow(
                title = "Gateway API Key",
                summary = state.effectiveApiKey,
                trailingContent = { CopyPill() },
                onClick = { onCopy("API Key", state.effectiveApiKey) },
            )
        }

        if (state.webUrl.isNotBlank()) {
            ThetaSectionTitle("Web 管理控制台")
            ThetaCard {
                ThetaLinkRow(
                    title = "复制管理页链接",
                    summary = state.webUrl,
                    trailingContent = { CopyPill() },
                    onClick = { onCopy("管理页链接", state.webUrl) },
                )
                ThetaDivider()
                ThetaLinkRow(
                    title = "使用系统浏览器打开",
                    onClick = onOpenExternalWeb,
                )
                ThetaDivider()
                ThetaLinkRow(
                    title = "使用 Theta 内置浏览器打开",
                    onClick = onOpenInternalWeb,
                )
            }
        }
    }
}

@Composable
private fun MagpieConfigPage(
    state: MagpieRuntimeState,
    busy: Boolean,
    feedback: String?,
    onBack: () -> Unit,
    onDownload: (String) -> Unit,
    onSaveLocalPorts: (Int, Int, String) -> Unit,
    onSaveRemote: (String, String, String) -> Unit,
    onRestart: () -> Unit,
) {
    val tokens = ThetaUi.tokens
    var gwPortDraft by remember(state.config.gatewayPort) { mutableStateOf(state.config.gatewayPort.toString()) }
    var webPortDraft by remember(state.config.webPort) { mutableStateOf(state.config.webPort.toString()) }
    var mirrorDraft by remember(state.config.githubMirrorPrefix) { mutableStateOf(state.config.githubMirrorPrefix) }
    var remoteGwDraft by remember(state.config.remoteGatewayUrl) { mutableStateOf(state.config.remoteGatewayUrl) }
    var remoteWebDraft by remember(state.config.remoteWebUrl) { mutableStateOf(state.config.remoteWebUrl) }
    var apiKeyDraft by remember(state.apiKey) { mutableStateOf(state.apiKey) }
    var showApiKey by remember { mutableStateOf(false) }

    ThetaSettingsPage(
        title = if (state.config.isLocal) "内核与端口设置" else "远程连接配置",
        onBack = onBack,
        canGoBack = !state.downloading,
    ) {
        if (state.downloading || state.starting || state.stopping) {
            if (state.downloading && state.downloadProgress > 0f) {
                ThetaLinearProgress(Modifier.fillMaxWidth(), progress = { state.downloadProgress })
            } else {
                ThetaLinearProgress(Modifier.fillMaxWidth())
            }
            if (state.downloadLabel.isNotBlank()) {
                ThetaText(state.downloadLabel, role = ThetaTextRole.LABEL_MEDIUM, color = tokens.primary)
            }
        }
        feedback?.let { FeedbackStrip(it, isError = false) }
        state.lastError?.takeIf { it.isNotBlank() }?.let { FeedbackStrip(it, isError = true) }

        if (state.config.isLocal) {
            ThetaSectionTitle("Magpie 内核")
            ThetaCard {
                Column(
                    Modifier.fillMaxWidth().padding(tokens.pageInset),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            ThetaText(
                                text = if (state.binaryInstalled) "已安装内核" else "未安装内核",
                                role = ThetaTextRole.TITLE_SMALL,
                                fontWeight = FontWeight.Medium,
                            )
                            ThetaText(
                                text = state.config.installedVersion.ifBlank { "来自 yetone/magpie-releases" },
                                role = ThetaTextRole.BODY_SMALL,
                                color = tokens.onSurfaceVariant,
                            )
                        }
                        ThetaStatusBadge(
                            label = if (state.binaryInstalled) "就绪" else "待下载",
                            positive = state.binaryInstalled,
                        )
                    }
                    ThetaTextField(
                        value = mirrorDraft,
                        onValueChange = { mirrorDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("GitHub 下载加速前缀（可选）") },
                        placeholder = { ThetaText("留空直连，例如 https://gh-proxy.com/") },
                    )
                    ThetaPrimaryButton(
                        enabled = !busy,
                        onClick = { onDownload(mirrorDraft) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ThetaText(if (state.binaryInstalled) "检查并更新 Magpie 内核" else "下载最新 Magpie 内核")
                    }
                }
            }

            ThetaSectionTitle("本地端口")
            ThetaCard {
                Column(
                    Modifier.fillMaxWidth().padding(tokens.pageInset),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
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
                            label = { ThetaText("管理页端口") },
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ThetaSecondaryButton(
                            enabled = !busy,
                            onClick = {
                                val gw = gwPortDraft.toIntOrNull() ?: MagpieConfig.DEFAULT_GATEWAY_PORT
                                val web = webPortDraft.toIntOrNull() ?: MagpieConfig.DEFAULT_WEB_PORT
                                onSaveLocalPorts(gw, web, mirrorDraft)
                            },
                            modifier = Modifier.weight(1f),
                        ) { ThetaText("保存端口") }
                        if (state.healthy) {
                            ThetaTonalButton(
                                enabled = !busy,
                                onClick = onRestart,
                                modifier = Modifier.weight(1f),
                            ) { ThetaText("重启生效") }
                        }
                    }
                }
            }
        } else {
            ThetaSectionTitle("远程服务器")
            ThetaCard {
                Column(
                    Modifier.fillMaxWidth().padding(tokens.pageInset),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ThetaTextField(
                        value = remoteGwDraft,
                        onValueChange = { remoteGwDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("远程 Magpie 网关地址") },
                        placeholder = { ThetaText("例如 192.168.1.10:3425") },
                    )
                    ThetaTextField(
                        value = remoteWebDraft,
                        onValueChange = { remoteWebDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { ThetaText("远程 Web 管理页地址（可选）") },
                        placeholder = { ThetaText("例如 192.168.1.10:3430/?k=...") },
                    )
                    ThetaTextField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                        label = { ThetaText("Gateway API Key（可选）") },
                        placeholder = { ThetaText("留空使用本机默认密钥 magpie") },
                    )
                    ThetaSwitchRow(
                        title = "明文显示 API Key",
                        checked = showApiKey,
                        enabled = !busy,
                        onCheckedChange = { showApiKey = it },
                    )
                    ThetaPrimaryButton(
                        enabled = !busy && remoteGwDraft.isNotBlank(),
                        onClick = { onSaveRemote(remoteGwDraft, remoteWebDraft, apiKeyDraft) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { ThetaText("保存并同步模型") }
                }
            }
        }
    }
}

@Composable
private fun MagpieLogsPage(
    state: MagpieRuntimeState,
    feedback: String?,
    onBack: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit,
) {
    val tokens = ThetaUi.tokens
    ThetaSettingsPage(
        title = "运行日志",
        onBack = onBack,
    ) {
        feedback?.let { FeedbackStrip(it, isError = false) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ThetaSecondaryButton(
                enabled = state.logs.isNotEmpty(),
                onClick = onCopyLogs,
                modifier = Modifier.weight(1f),
            ) { ThetaText("复制全部") }
            ThetaSecondaryButton(
                enabled = state.logs.isNotEmpty(),
                onClick = onClearLogs,
                modifier = Modifier.weight(1f),
            ) { ThetaText("清空日志") }
        }
        if (state.logs.isEmpty()) {
            ThetaEmptyStateCard(
                title = "暂无运行日志",
                message = "启动 Magpie 网关后，最近 120 行标准输出会显示在这里。",
            )
        } else {
            ThetaCard {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(tokens.surfaceContainer)
                        .padding(12.dp),
                ) {
                    androidx.compose.material3.Text(
                        text = state.logs.takeLast(80).joinToString("\n"),
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = tokens.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedbackStrip(message: String, isError: Boolean) {
    val tokens = ThetaUi.tokens
    val bg = if (isError) tokens.errorContainer else tokens.primaryContainer
    val fg = if (isError) tokens.onErrorContainer else tokens.onPrimaryContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(tokens.cardShape)
            .background(bg)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(7.dp).background(if (isError) tokens.error else tokens.primary, CircleShape))
        ThetaText(
            text = message,
            role = ThetaTextRole.BODY_SMALL,
            color = fg,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ValueTrailing(text: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ThetaText(
            text = text,
            role = ThetaTextRole.LABEL_MEDIUM,
            color = color,
            maxLines = 1,
        )
        ThetaText(
            text = "›",
            role = ThetaTextRole.TITLE_MEDIUM,
            color = ThetaUi.tokens.onSurfaceVariant.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun CopyPill() {
    val tokens = ThetaUi.tokens
    Box(
        modifier = Modifier
            .clip(tokens.statusShape)
            .background(tokens.primary.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        ThetaText(
            text = "复制",
            role = ThetaTextRole.LABEL_SMALL,
            fontWeight = FontWeight.Medium,
            color = tokens.primary,
        )
    }
}

private fun modeLabel(mode: MagpieRunMode): String = when (mode) {
    MagpieRunMode.ROOT -> "Root 直跑"
    MagpieRunMode.LINUX -> "Linux 环境"
    MagpieRunMode.REMOTE -> "远程网关"
}
