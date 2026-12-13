# Further AI Harness

[English](README.en.md) · [日本語](README.ja.md) · [Русский](README.ru.md) · [Français](README.fr.md)

Further AI Harness 是一款 Android AI 助手。可以在同一个对话界面连接在线模型或运行端侧模型，也可以在手机上把 Java/XML 或 WebView 工程编译成可安装的 APK，或者从逐句文案开始制作带配音的 MP4。对话生成的文件、源码和视频工程都可以在工作区中继续查看和编辑。

**源码版本 2.3.4（versionCode 87）** · **Android 8.0（API 26）及以上** · **arm64-v8a**

## 端侧 APK 开发

侧载版内置开发工具链，支持直接在手机上创建、测试、编译、签名和安装 Java 17/XML 或 WebView 工程。初始化后，编译、测试和签名可以离线完成。

1. 在「设置 → 开发与手机控制」中启用内置工具链，准备运行时并通过自检。自检会实际运行 `javac`、D8、AAPT2 和 `apksigner`。
2. 在对话中描述要做的应用，例如「做一个离线计时器，用 Java/XML，先写好计时逻辑和测试」。助手可以在「工作区 → 工程」创建项目并编辑 Java 源码、Android 资源和测试，或者为 WebView 项目编辑 HTML、CSS 和 JavaScript。
3. 用 `apk_test` 在 JVM 中运行项目的 Java 逻辑测试。用 `apk_build` 编译源码和资源，执行已配置的逻辑测试，通过 D8 生成 DEX，完成 APK 对齐和签名。工具链为每个工程创建并复用专用开发密钥，返回构建日志、APK 路径和 SHA-256。
4. 用 `apk_install` 打开 Android 系统安装界面并确认安装。助手可以随后查询实际安装状态，再请求启动应用。界面和交互仍需在设备上检查。

工具链支持本项目的 Java/XML 和 WebView 工程格式。通用 Gradle 项目的 Kotlin、Compose 和 NDK 依赖解析超出该流程的范围。构建和测试会运行生成代码，子进程与宿主应用共用 UID 和权限。请检查源码后再批准执行，并将生产签名和账户凭据留在工程之外。

## 视频制作

从聊天或「工作区 → 视频」创建工程。文案、画面代码、音频、关键帧和成片保存在同一个工程中，可以调整后重新导出。

1. **撰写与确认文案。** 描述主题、时长和画面要求。助手可以生成逐句文案，用户确认所见版本后再开始配音。改稿会使旧确认失效。
2. **逐句配音。** 可混用端侧 Qwen3-TTS、已配置的云端 TTS、麦克风录音和导入的音频。录音由用户操作录音控件开始。云端合成遵循供应商配置及审批，可能产生费用。
3. **建立时间线并设计画面。** 将配音合并为 48 kHz 单声道音轨，根据真实采样数计算逐句起止时间。助手可按时间线编写 Canvas 2D/WebGL 场景，渲染关键帧检查构图和字幕。也可将 SVG 渲染成 PNG，或将逐帧 SVG 序列转成 GIF。
4. **导出与核验。** 默认输出为 1920×1080、16:9、60 fps 的 H.264/AAC MP4。设备编码器不支持目标规格时，应用会报告失败。导出后可从实际 MP4 解码抽帧，并检查轨道、帧数和时间戳。
5. **整理工程。** 成片完成后预览可清理的中间文件，由用户决定是否删除。源码、原始配音、完整音轨和成片会保留。

视频渲染需要兼容的 Android System WebView 和设备编码器。复杂场景的渲染时间取决于设备与画面。操作步骤、工具接口与历史真机验证范围见[对话制作流程](docs/视频制作-对话全流程-v1.9.0-alpha.2.md)和[渲染技术记录](docs/视频制作-技术路径与实现-v1.9.0.md)。

## 对话、模型和工作区

- **在线与端侧模型。** 在「供应商」中配置 OpenAI 兼容的 Chat Completions 或 Responses、Anthropic Messages、Google Gemini，也可使用「设置 → 模型下载」或「设置 → 本地模型」下载和导入端侧模型。稠密模型的 llama.cpp 路线按设备可用性选择 NPU、GPU 或 CPU。支持的侧载构建还可使用 Qwen4-35B-A3B MobiInfer。 [模型下载清单](app/src/main/assets/download-manifest.json)
- **对话工具。** 支持流式输出、图片和文件附件、网络检索、MCP 和文件操作。实际工具取决于对话模式与模型，涉及敏感数据、网络发送或系统操作时适用相应审批。 [对话工具清单](docs/chat-tool-catalog.csv)
- **工作区与媒体。** 在「工作区 → 文件」查看、编辑和分享生成文件。应用还提供文档及 PDF 处理、OCR、会议转写、同声传译、听写、播报和端侧图像生成。首次使用请阅读《使用协议》，第三方许可见「设置 → 关于」。

## 从源码构建

| 项目 | 要求 |
| --- | --- |
| Gradle | JDK 21，使用仓库的 Gradle Wrapper |
| Android SDK | API 36、Build Tools 36 |
| 原生工具链 | NDK `27.0.12077973`、CMake `3.22.1` |
| 准备依赖 | Bash、Python 3.11+。准备 Robolectric SDK 需 Node.js |
| 目标架构 | `arm64-v8a` |

在 Android Studio 中打开仓库根目录，或在本机配置 Android SDK。依赖版本见 [Gradle 版本目录](gradle/libs.versions.toml)。下例使用 Windows PowerShell。Linux 或 macOS 上使用 `./gradlew`。

首次构建先下载固定版本的 llama.cpp 和 Qwen3-TTS。llama.cpp 构建会获取 KleidiAI，也可通过 `-Paih.kleidiai.src=<源码目录>` 使用本地源码。

```powershell
bash scripts/fetch-llama-sources.sh --backend official
```

```powershell
python scripts/restore-qwen3-tts.py
```

从 [v2.3.4 发布页](https://github.com/Jimesarrice/FurtherAIHarness/releases/tag/v2.3.4) 获取内置工具链的 `Harness-APK-Toolchain-1.0.1-arm64-v8a.apk` 和对应源码包 `Harness-APK-Toolchain-1.0.1-sources.zip`。恢复脚本会核对 APK 与原生库的 SHA-256。再分发包含该工具链的二进制时，按其上游许可证随附对应源码和许可声明。

```powershell
python scripts/restore-apk-toolchain-release.py .\Harness-APK-Toolchain-1.0.1-arm64-v8a.apk
```

```powershell
.\gradlew.bat :app:assembleSideloadDebug
```

调试 APK 位于 `app/build/outputs/apk/sideload/debug/`。

### 发布变体

| 变体 | 应用 ID | 产物 |
| --- | --- | --- |
| `sideloadRelease` | `com.ruijiewl.furtherharness` | APK |
| `playRelease` | `com.ruijiewl.furtherharness.play` | AAB |

通过本机 `keystore.properties` 配置发布签名。侧载正式包还需提供符合 [SHA-256 清单](engine/local/release-native)的 NPU `jniLibs` 目录和标准 MobiInfer 原生库目录。分发前请验证签名、原生库依赖及 16 KB 页对齐。

```powershell
.\gradlew.bat '-Paih.npu.prebuilt=<NPU jniLibs 目录>' '-Paih.mobiinfer.nativeDir=<MobiInfer 原生库目录>' :app:lintSideloadRelease :app:assembleSideloadRelease
```

```powershell
.\gradlew.bat :app:lintPlayRelease :app:bundlePlayRelease
```

## 测试

首次运行 Android 单测时准备 Robolectric API 26、30、32、34 的离线 SDK。

```powershell
node scripts/fetch-robolectric-sdk.mjs
```

```powershell
.\gradlew.bat :app:testSideloadDebugUnitTest
```

```powershell
.\gradlew.bat :app:lintSideloadDebug
```

真机仪器测试需要通过 ADB 连接 Android 设备。

```powershell
.\gradlew.bat :app:connectedSideloadDebugAndroidTest
```

纯 JVM 模块也可通过 `bash scripts/fetch-jvm-toolchain.sh` 准备依赖，再运行 `bash scripts/verify-jvm.sh`。

## 源码结构

| 路径 | 职责 |
| --- | --- |
| [`app`](app) | Android 应用入口、设置、模型下载和设备服务 |
| [`agent`](agent) | Agent 循环、工具、审批、MCP、搜索和文件操作 |
| [`core`](core) | 推理契约、数据持久化、会话、共享界面和上下文管理 |
| [`engine/cloud`](engine/cloud) | 在线模型的协议适配、模型发现和流式解析 |
| [`engine/local`](engine/local)、[`engine/bmoe`](engine/bmoe) | llama.cpp 推理与 BMoE 运行时集成 |
| [`feature`](feature) | 聊天、供应商、工作区、助手及相关功能 |
| [`toolchain-core`](toolchain-core)、[`toolchain`](toolchain) | 内置 APK 工具链与可选的旧版开发签名迁移 |

版本改动见[版本历史](CHANGELOG.md)。

## 许可证与署名

项目原创内容按 [Apache License 2.0](LICENSE) 与[项目附加条款](ADDITIONAL-TERMS.md)共同授权。自行编译后再分发，或引用本项目代码或解决方案时，须明确注明项目出处与原权利人。商业使用须在产品内明确标注原权利人。原权利人为 **Jimes（GitHub @Jimesarrice）**。 [项目出处](https://github.com/Jimesarrice/FurtherAIHarness)

第三方仓库、库、模型和其他素材均适用各自上游许可证和条款。MobiInfer 的上游商用条款要求另行签署书面协议。 [第三方声明](NOTICE) · [MobiInfer 上游许可证](engine/local/release-native/licenses/mobiinfer/LICENSE)
