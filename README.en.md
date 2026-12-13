# Further AI Harness

An Android AI assistant for online and on-device models, private workspaces, practical AI tools, and creating apps and videos directly on your phone.

**Source version:** 2.3.4 (versionCode 87) · **Android:** API 26+ · **Architecture:** arm64-v8a
**Languages:** [简体中文](README.md) · [日本語](README.ja.md) · [Русский](README.ru.md) · [Français](README.fr.md)

## Highlights

- **Online and on-device AI:** connect OpenAI-compatible Chat Completions or Responses, Anthropic Messages, and Google Gemini. Download or import supported on-device models. Dense llama.cpp inference selects an available NPU, GPU, or CPU backend. Qwen4-35B-A3B MobiInfer is available in supported sideload builds.
- **Conversation tools:** depending on model and enabled tool mode, use web search, workspace file operations, document extraction, meeting workflows, and other approved actions. Capability and approval rules distinguish online, local, and sensitive operations.
- **Workspace and media:** organize conversations and generated files; work with documents, PDFs, OCR, transcription, speech, images, and videos. Models are downloaded separately and checked against the app's manifest.
- **On-device APK authoring:** create supported Java 17/XML or WebView projects, run Java logic tests, build and sign with a project-specific development key, then request installation through Android's system UI.
- **Assisted video production:** review and confirm a script, synthesize or record/import narration, build an audio timeline from actual samples, create a Canvas 2D/WebGL scene, export H.264/AAC MP4, and review frames decoded from the exported video.

Availability depends on the model, app variant, device, enabled tools, permissions, and prepared resources. The app's Settings → About screen contains the usage agreement and third-party license information.

## Build an APK on the device

The embedded development toolchain is opt-in; a separate companion app is not required for normal builds.

1. Ask the assistant to create a supported Java/XML or WebView project in the project workspace.
2. Inspect and edit source and tests. Run `apk_test` for Java logic tests. A build with no tests is not reported as a test pass.
3. Enable the toolchain in Settings and complete its actual self-check. Building and executing generated code require high-risk approval.
4. Build the APK. The toolchain compiles Java 17 and Android resources, runs configured logic tests, converts bytecode with D8, aligns and signs the APK using a project-specific development key, and reports its hash and path.
5. Request installation or launch. Android's installer still requires your confirmation. Verify the resulting installed state; a submitted request is not proof of success.

This workflow supports the app's Java/XML and WebView project format; it does not resolve arbitrary Gradle, Kotlin, Compose, or NDK dependencies. Generated code runs under the host app's UID and is **not sandboxed**. Do not store production signing keys, account credentials, or other secrets in generated projects. Review the source and approve high-risk build, test, installation, and execution steps.

## Produce a video

Create a project in chat or in the workspace video screen. Assistant tools orchestrate bounded background jobs; job acceptance is not job completion.

1. Describe the video and review the complete script, sentence by sentence. Confirm the displayed version yourself. Editing the script invalidates its earlier confirmation.
2. Choose a supported local Qwen3-TTS voice or an already configured cloud TTS provider, or record/import audio sentence by sentence. The microphone starts only after you use the recording control. Cloud synthesis may incur charges and remains subject to provider approval controls.
3. Combine narration into 48 kHz mono audio and create the timeline from actual sample counts. Write the Canvas 2D/WebGL scene against that measured timeline and inspect key frames.
4. Export an H.264 video with AAC audio in MP4. The default target is 1920×1080, 16:9, 60 fps. Unsupported encoder settings are reported instead of silently reduced. Review examines the exported MP4's tracks, frame/timing information, and decoded frames—not only a preview.
5. After export, inspect the cleanup preview and explicitly choose whether to delete intermediate files. Project source, original narration, the complete audio track, and the final video are retained.

Project files are stored in your configured Project workspace. This workflow requires compatible WebView and device encoders. One-device validation is not a performance guarantee for every device or for long or complex videos.

Details: [video workflow](docs/视频制作-对话全流程-v1.9.0-alpha.2.md) · [rendering and validation notes](docs/视频制作-技术路径与实现-v1.9.0.md).

## Build from source

| Requirement | Version or note |
| --- | --- |
| JDK | 21; checked-in Gradle Wrapper |
| Android SDK | API 36, Build Tools 36 |
| Android NDK | `27.0.12077973` |
| CMake | `3.22.1` |
| Host tools | Bash, Python 3.11+, and Node.js for Robolectric SDK preparation |
| Target ABI | `arm64-v8a` |

Open the repository root in Android Studio or configure Android SDK locally. Dependency versions are pinned in the [Gradle version catalog](gradle/libs.versions.toml). The commands below use Windows PowerShell; on Linux/macOS, replace `./gradlew.bat` with `./gradlew`.

The large upstream llama.cpp and Qwen3-TTS source trees are not checked in. Fetch the pinned official llama.cpp snapshot and restore the Qwen3-TTS sources:

```powershell
bash scripts/fetch-llama-sources.sh --backend official
```

```powershell
python scripts/restore-qwen3-tts.py
```

The build verifies the embedded APK toolchain runtime against checked-in SHA-256 inventories. The 1.0.1 runtime APK is a separate distribution artifact, not part of Git. Download the APK and its corresponding source archive from the [v2.3.4 release](https://github.com/Jimesarrice/FurtherAIHarness/releases/tag/v2.3.4), then run:

```powershell
python scripts/restore-apk-toolchain-release.py .\Harness-APK-Toolchain-1.0.1-arm64-v8a.apk
```

Do not redistribute a binary containing this toolchain without its matching upstream corresponding-source archive and notices. The restore script rejects an APK whose pinned digest or native inventory does not match.

### Build a sideload debug APK

```powershell
.\gradlew.bat :app:assembleSideloadDebug
```

Output: `app/build/outputs/apk/sideload/debug/`.

### Release variants

| Variant | Application ID | Output |
| --- | --- | --- |
| `sideloadRelease` | `com.ruijiewl.furtherharness` | APK |
| `playRelease` | `com.ruijiewl.furtherharness.play` | AAB |

Release signing is configured locally in `keystore.properties`; never commit signing credentials or private keys. `sideloadRelease` additionally requires separately verified NPU and standard MobiInfer native library directories:

```powershell
.\gradlew.bat '-Paih.npu.prebuilt=<NPU jniLibs directory>' '-Paih.mobiinfer.nativeDir=<MobiInfer native directory>' :app:lintSideloadRelease :app:assembleSideloadRelease
```

```powershell
.\gradlew.bat :app:lintPlayRelease :app:bundlePlayRelease
```

Check release inputs against the [native runtime checksum lists](engine/local/release-native). Verify signing, native dependencies, and 16 KB page alignment before distribution. MobiInfer's upstream license imposes a separate written-agreement requirement for commercial use; see [its license and terms](engine/local/release-native/licenses/mobiinfer/LICENSE).

## Tests

Prepare offline Robolectric SDKs for API 26, 30, 32, and 34:

```powershell
node scripts/fetch-robolectric-sdk.mjs
```

Run Android unit tests:

```powershell
.\gradlew.bat :app:testSideloadDebugUnitTest
```

Run lint:

```powershell
.\gradlew.bat :app:lintSideloadDebug
```

Instrumented tests require a device connected through ADB:

```powershell
.\gradlew.bat :app:connectedSideloadDebugAndroidTest
```

For pure JVM modules, prepare dependencies with `bash scripts/fetch-jvm-toolchain.sh`, then run `bash scripts/verify-jvm.sh`.

## Project structure

| Path | Purpose |
| --- | --- |
| [`app`](app) | Android application, navigation, settings, model downloads, device services |
| [`agent`](agent) | Agent loop, tools, approval gates, MCP, search, file operations |
| [`core`](core) | Engine contracts, persistence, session state, UI components, context management |
| [`engine/cloud`](engine/cloud) | OpenAI-compatible, Anthropic, and Gemini protocol adapters |
| [`engine/local`](engine/local), [`engine/bmoe`](engine/bmoe) | llama.cpp inference and separate BMoE runtime integration |
| [`feature`](feature) | Chat, providers, workspace, assistants, and related workflows |
| [`toolchain-core`](toolchain-core), [`toolchain`](toolchain) | Embedded APK toolchain and optional legacy signing-key migration |

See the [version history](CHANGELOG.md) for version 2.3.4 and earlier.

## License and attribution

Original project content is licensed under the [Apache License 2.0](LICENSE) **together with the [Additional Terms](ADDITIONAL-TERMS.md)**. When redistributing a self-built version or referring to project code or solutions, clearly credit the project source and original rights holder. Commercial use is permitted when the original rights holder is clearly credited in the product. Original rights holder: **Jimes (GitHub @Jimesarrice)**. Source: [Jimesarrice/FurtherAIHarness](https://github.com/Jimesarrice/FurtherAIHarness).

Third-party repositories, libraries, models, and assets remain under their respective upstream licenses and terms. Preserve their notices; see [NOTICE](NOTICE) and component-specific license and provenance files. Third-party commercial restrictions are not waived by this project's terms.
