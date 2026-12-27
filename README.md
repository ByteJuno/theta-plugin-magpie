# Theta Magpie 网关插件 (`theta-plugin-magpie`)

面向 **Theta**（SDK API Level 2）的薄壳 **Magpie AI Gateway** 管理插件，不打包第三方二进制，按需从上游 `yetone/magpie-releases` 下载与更新内核。

## 核心能力

- **三种运行模式**：
  - **Root 直跑**：下载 `magpie-cli-android-arm64` 静态 Go 二进制（内置 Android DNS 与完整 WebUI），通过 Root 后台保活运行，无需安装 Linux 环境，数据通过 `.portable` 隔离在插件目录内。
  - **Linux 环境（免 Root）**：下载 `magpie-cli-linux-arm64` 并在 Theta 按需 Linux 容器中运行。
  - **远程网关**：直连电脑 / NAS / VPS 上的 Magpie 网关，手机端零后台占用。
- **一键管理页**：支持外部浏览器或 Theta 内置浏览器打开 Magpie WebUI（自动携带持久化 `MAGPIE_WEB_KEY`）。
- **原生模型接入**：实现 Theta SDK `ModelProvider`，自动拉取 `/v1/models` 并实时刷新到聊天页模型选择器（支持流式文本、思考过程、多模态图片与工具调用），也提供 `/v1` 地址与 API Key 一键复制供手动添加 Anthropic / Responses 原生连接。
- **Agent 工具**：提供 `magpie_status`（查询状态与模型）与 `magpie_control`（启停重启、刷新模型、查看订阅额度）。

## 构建与测试

需要先在 `theta-core` 发布本地 SDK 到 `mavenLocal`（`./gradlew :sdk:publishToMavenLocal`），再运行：

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 许可证

MIT + NO CLAUDE License (MITNC-1.0)
