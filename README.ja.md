# Further AI Harness

オンライン／オンデバイス AI、ワークスペース、承認制の各種ツール、スマートフォン上での APK 作成と動画制作を利用できる Android AI アシスタントです。

**ソース版:** 2.3.4（versionCode 87） · **Android:** API 26 以上 · **ABI:** arm64-v8a
**Languages:** [简体中文](README.md) · [English](README.en.md) · [Русский](README.ru.md) · [Français](README.fr.md)

## 主な機能

- **オンライン AI とオンデバイス AI:** OpenAI 互換の Chat Completions／Responses、Anthropic Messages、Google Gemini に接続できます。対応モデルをダウンロードまたはインポートできます。llama.cpp の高密度モデルでは利用可能な NPU、GPU、CPU バックエンドを選択します。Qwen4-35B-A3B MobiInfer は対応するサイドロード版で利用できます。
- **会話からツールを利用:** モデルとツールモードに応じて、Web 検索、ワークスペースのファイル操作、文書処理、会議関連の機能などを実行できます。オンライン、ローカル、機微な操作にはそれぞれ権限と承認の制御があります。
- **ワークスペースとメディア:** 会話や生成ファイルを整理し、文書、PDF、OCR、音声文字起こし、音声、画像、動画の機能を利用できます。モデルは Git リポジトリには含まれず、アプリのダウンロードマニフェストに従って扱われます。
- **端末内で APK を作成:** 対応する Java 17/XML または WebView プロジェクトを作成し、Java ロジックテスト、ビルド、プロジェクト専用の開発署名、Android システム UI を介したインストールを行えます。
- **動画制作をアシスト:** 台本を確認・承認し、音声を合成または録音／インポートして実測のタイムラインを作成します。Canvas 2D/WebGL のシーンを描画し、H.264/AAC の MP4 を出力後、完成ファイルからデコードしたフレームを確認できます。

利用できる機能は、モデル、アプリの配布版、端末、権限、ツール設定、準備済みリソースによって異なります。利用規約と第三者ライセンスはアプリの「設定 → About」で確認できます。

## 端末内 APK 開発

APK 開発ツールチェーンは設定で有効化するオプトイン機能です。通常のビルドに独立したコンパニオンアプリは不要です。

1. 会話で Java/XML または WebView 形式のプロジェクト作成を依頼します。ファイルは選択した Project ワークスペースに保存されます。
2. ソースとテストを確認・編集します。`apk_test` で Java ロジックテストを実行します。テストがない場合、ビルド成功をテスト合格とは扱いません。
3. 設定でツールチェーンを有効にし、実際のセルフチェックを完了します。ビルドと生成コードの実行には高リスク操作の承認が必要です。
4. APK をビルドします。Java 17 と Android リソースをコンパイルし、設定されたロジックテストを実行してから D8、アライメント、署名を行います。プロジェクト専用の開発キーを使い、成果物のハッシュとパスを報告します。
5. インストールまたは起動を依頼します。Android のシステムインストーラーでユーザー確認が必要です。要求を送っただけで成功と判断せず、インストール状態を確認してください。

対応対象は本アプリの Java/XML・WebView プロジェクト形式です。任意の Gradle、Kotlin、Compose、NDK 依存関係を解決する機能ではありません。生成コードはホストアプリと同じ UID で動作し、**サンドボックスで隔離されていません**。本番署名鍵、アカウント情報、その他の秘密情報を生成プロジェクトに保存しないでください。ソースを確認し、ビルド、テスト、インストール、実行の高リスク操作を個別に承認してください。

## 動画制作

チャットまたはワークスペースの動画画面からプロジェクトを作成します。アシスタントのツールは上限付きのバックグラウンド処理を調整します。処理の受付は完了を意味しません。

1. 動画の要望を伝え、一文ずつの完全な台本を確認します。画面に表示された版をユーザー自身が承認します。台本を編集すると以前の承認は無効になります。
2. 対応するローカル Qwen3-TTS 音声、設定済みクラウド TTS、または一文ごとの録音／音声インポートを選びます。マイクは録音 UI をユーザーが操作した場合にのみ開始します。クラウド音声合成は課金される可能性があり、プロバイダーの承認制御が適用されます。
3. ナレーションを 48 kHz モノラル音声にまとめ、実際のサンプル数からタイムラインを作成します。計測済みの時間に基づいて Canvas 2D/WebGL シーンを作成し、キーフレームを確認します。
4. H.264 動画と AAC 音声を MP4 に出力します。標準目標は 1920×1080、16:9、60 fps です。エンコーダーが設定をサポートしない場合は、無断で品質を下げずにエラーを明示します。レビューではプレビューだけでなく、実際に書き出した MP4 のトラック、フレーム／時刻情報、デコード済み画像を確認します。
5. 出力後に削除候補を表示します。中間ファイルの削除はユーザーが明示的に選択した場合のみ行います。プロジェクトのソース、元のナレーション、全体音声トラック、完成動画は保持します。

ファイルは設定済み Project ワークスペースに保存されます。WebView と端末エンコーダーが必要です。1 台での検証は、全端末や長尺・複雑な動画の性能を保証するものではありません。

詳しくは[動画制作の操作手順](docs/视频制作-对话全流程-v1.9.0-alpha.2.md)と[描画・検証の技術記録](docs/视频制作-技术路径与实现-v1.9.0.md)を参照してください。

## ソースからビルド

| 要件 | バージョン／備考 |
| --- | --- |
| JDK | 21、同梱 Gradle Wrapper を使用 |
| Android SDK | API 36、Build Tools 36 |
| Android NDK | `27.0.12077973` |
| CMake | `3.22.1` |
| ホストツール | Bash、Python 3.11 以上、Robolectric SDK 準備用 Node.js |
| 対象 ABI | `arm64-v8a` |

Android Studio でリポジトリのルートを開くか、Android SDK を設定してください。依存関係のバージョンは[Gradle バージョンカタログ](gradle/libs.versions.toml)に固定されています。以下は Windows PowerShell 用です。Linux／macOS では `./gradlew.bat` を `./gradlew` に置き換えます。

サイズの大きい上流 llama.cpp と Qwen3-TTS のソースは Git に含まれません。固定版の公式 llama.cpp ソースを取得し、Qwen3-TTS ソースを復元します。

```powershell
bash scripts/fetch-llama-sources.sh --backend official
```

```powershell
python scripts/restore-qwen3-tts.py
```

ビルド時に、内蔵 APK ツールチェーンの実行環境を SHA-256 マニフェストと照合します。1.0.1 実行環境 APK は Git 外の配布物です。[v2.3.4 リリース](https://github.com/Jimesarrice/FurtherAIHarness/releases/tag/v2.3.4)から APK と対応するソースアーカイブを入手し、次を実行してください。

```powershell
python scripts/restore-apk-toolchain-release.py .\Harness-APK-Toolchain-1.0.1-arm64-v8a.apk
```

このツールチェーンを含むバイナリを再配布する場合、対応する上流ソースアーカイブと告知を必ず添付してください。復元スクリプトは固定 SHA-256 またはネイティブ資産の照合に失敗した APK を拒否します。

### サイドロード版デバッグ APK

```powershell
.\gradlew.bat :app:assembleSideloadDebug
```

出力先: `app/build/outputs/apk/sideload/debug/`

### リリース版

| バリアント | Application ID | 成果物 |
| --- | --- | --- |
| `sideloadRelease` | `com.ruijiewl.furtherharness` | APK |
| `playRelease` | `com.ruijiewl.furtherharness.play` | AAB |

リリース署名は各自の `keystore.properties` で設定してください。署名資格情報や秘密鍵を Git に追加しないでください。`sideloadRelease` には別途検証済みの NPU と標準 MobiInfer ネイティブライブラリが必要です。

```powershell
.\gradlew.bat '-Paih.npu.prebuilt=<NPU jniLibs directory>' '-Paih.mobiinfer.nativeDir=<MobiInfer native directory>' :app:lintSideloadRelease :app:assembleSideloadRelease
```

```powershell
.\gradlew.bat :app:lintPlayRelease :app:bundlePlayRelease
```

[ネイティブ実行環境のチェックサム一覧](engine/local/release-native)を使って入力を検証してください。配布前に署名、依存ライブラリ、16 KB ページアライメントを確認してください。MobiInfer の上流ライセンスは商用利用に別途書面合意を求めています。[ライセンスと条件](engine/local/release-native/licenses/mobiinfer/LICENSE)を確認してください。

## テスト

API 26、30、32、34 用の Robolectric SDK を準備します。

```powershell
node scripts/fetch-robolectric-sdk.mjs
```

Android の単体テスト:

```powershell
.\gradlew.bat :app:testSideloadDebugUnitTest
```

Lint:

```powershell
.\gradlew.bat :app:lintSideloadDebug
```

計装テストには ADB 接続済みの Android 端末が必要です。

```powershell
.\gradlew.bat :app:connectedSideloadDebugAndroidTest
```

純 JVM モジュールは `bash scripts/fetch-jvm-toolchain.sh` で依存関係を準備した後、`bash scripts/verify-jvm.sh` を実行します。

## ディレクトリ構成

| パス | 内容 |
| --- | --- |
| [`app`](app) | Android アプリ、画面遷移、設定、モデルダウンロード、端末サービス |
| [`agent`](agent) | エージェントループ、ツール、承認、MCP、検索、ファイル操作 |
| [`core`](core) | エンジン契約、永続化、セッション、UI コンポーネント、コンテキスト管理 |
| [`engine/cloud`](engine/cloud) | OpenAI 互換、Anthropic、Gemini のプロトコル実装 |
| [`engine/local`](engine/local)、[`engine/bmoe`](engine/bmoe) | llama.cpp 推論、BMoE ランタイム連携 |
| [`feature`](feature) | チャット、プロバイダー、ワークスペース、アシスタント等 |
| [`toolchain-core`](toolchain-core)、[`toolchain`](toolchain) | 内蔵 APK ツールチェーン、旧署名鍵の任意移行 |

2.3.4 以前の変更は[バージョン履歴](CHANGELOG.md)を参照してください。

## ライセンスと表示

プロジェクト独自の内容には[Apache License 2.0](LICENSE)と[追加条項](ADDITIONAL-TERMS.md)が併せて適用されます。自分でビルドした版を再配布する場合や、本プロジェクトのコードまたは解決策を引用する場合は、プロジェクトの出典と原権利者を明記してください。製品内に原権利者を明示することを条件に商用利用できます。原権利者: **Jimes（GitHub @Jimesarrice）**。出典: [Jimesarrice/FurtherAIHarness](https://github.com/Jimesarrice/FurtherAIHarness)。

第三者のリポジトリ、ライブラリ、モデル、素材には各上流のライセンスと条件が適用されます。告知を維持し、[NOTICE](NOTICE) と各コンポーネントのライセンス／出典情報を確認してください。本プロジェクトの追加条項で第三者の商用制限が免除されることはありません。
