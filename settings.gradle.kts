// AndroidAIHarness — 根工程
//
// 模块布局沿用批次二已落地的嵌套约定（core/xxx、engine/xxx），
// 与计划书 §3.2 的扁平命名一一对应，映射见 docs/决策台账.md。
//
// 仓库顺序：阿里云镜像优先，官方源兜底。
// 理由是实测（2026-11-12，本机）：
//   kotlin-stdlib 2.2.21 jar —— repo.maven.apache.org 104KB/s，maven.aliyun.com 9.1MB/s
//   compose-bom pom        —— dl.google.com 6.6KB/s，maven.aliyun.com 206KB/s
// 镜像只是同一批字节的加速通道；官方源保留在后面，镜像缺件时自动回退，
// 不影响可复现性（坐标与版本全部钉死在 gradle/libs.versions.toml）。
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

rootProject.name = "AndroidAIHarness"

// ── 契约层（批次二已落地，纯 Kotlin/JVM）────────────────────────────────────
// StreamChunk / CompletionEngine / GenerateRequest；对应计划书 §3.2 的 core-model。
include(":core:engine-api")

// ── 批次八新增：上下文管理（R7，纯 Kotlin/JVM）──────────────────────────────
// 对应计划书 §3.2 core-context「计量、预算、压缩」；依赖 core/engine-api 领域类型。
// 纯决策逻辑（启发式计量+usage校准、预算分配、免费剪枝+摘要选段 tool 对不拆）；
// LLM 摘要调用/spill 落盘/Room 持久化属 agent 层（M2）。scripts/verify-jvm.sh 覆盖。
include(":core:context")

// ── 批次十三新增：会话事件日志（M2 core-session，纯 Kotlin/JVM）─────────────
// 对应计划书 §3.2 core-session「事件日志、投影、恢复」、§3.4 DSH 模式；
// append-only 事件 + deriveMessages 投影冻结 + 未闭合 turn 恢复。依赖 core/engine-api。
// Room events 表持久化属 core-data 后续；本模块 EventStore 接口 + 内存实现 + 投影/恢复纯逻辑。
include(":core:session")

// ── 批次十新增：Agent 工具循环（R9，纯 Kotlin/JVM）──────────────────────────
// 对应计划书 §3.2 agent「循环、工具注册表、内置工具、审批、预算守卫」；
// 消费 core/engine-api 的 CompletionEngine 契约，不依赖具体适配器。
// 纯 Flow 循环零 UI 可单测；真实工具循环 e2e 在 engine/cloud 测试期依赖（无环）。
include(":agent")

// ── 端侧推理引擎（批次二已落地，Android library + JNI）──────────────────────
// M0 的 app 暂不依赖它：原生构建属 M4，且 externalNativeBuild 耗时很长，
// 不应拖住基座 APK。实编走 :engine:local:externalNativeBuildDebug 单独验证。
include(":engine:local")

// B18c-8：BigMoeOnEdge 专家流式引擎（Apache-2.0），作为独立模块随 APK 分发。
// 由 scripts/build-bmoe-android.ps1 从源码构建（私有库前缀 + 只加载自家 CPU 分层模块）。
include(":engine:bmoe")

// ── 批次四新增：OpenAI 兼容云端适配器（M1 实质起点）─────────────────────────
// 对应计划书 §3.2 engine-api 的「双协议适配器、模型发现、思考映射」部分；
// core-network 的 SSE/错误分类本批一并落在此模块，Anthropic 适配器加入时再拆分。
// 纯 Kotlin/JVM：桌面可单测 + 对本地 Ollama 真实端到端（scripts/verify-jvm.sh 覆盖）。
include(":engine:cloud")
include(":engine:mail")
include(":engine:image-local") // S11: AAR-independent model import and image job lifecycle.

// ── 批次十五新增：M1 产品化 UI（路线图 v2 的 B15）──────────────────────────
// 计划书 §3.2 的 feature-providers / feature-chat；纯 UI + ViewModel，
// 只依赖领域契约、DAO/Vault 与适配器，不反向依赖 :app。
include(":feature:providers")
include(":feature:chat")
include(":feature:interpret") // S9: interpretation domain and session lifecycle (no UI).
// B16a：工作区文档（列表/编辑器；对应计划书 feature-workspace 的文档 Tab）。
include(":feature:workspace")
include(":feature:todo")
// B16b：助手管理（R10；对应计划书 feature-settings 的助手编辑器/预设）。
include(":feature:assistants")

// ── M0 基座新增 ────────────────────────────────────────────────────────────
include(":core:ui")        // 主题令牌（浅/深/系统）、通用组件、i18n
include(":core:data")      // Room v1、DataStore 设置、Keystore 密钥引用
include(":app")            // 组装、导航、DI、设置页
include(":toolchain")      // Legacy companion retained only for optional signing-key migration.
include(":toolchain-core") // Integrated branch: all runtime/code ships inside the main APK.