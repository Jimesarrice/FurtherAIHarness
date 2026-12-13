# Further AI Harness

Un assistant IA Android pour utiliser des modèles en ligne ou sur l’appareil, travailler dans un espace privé et créer des APK ou des vidéos directement depuis son téléphone.

**Version des sources :** 2.3.4 (versionCode 87) · **Android :** API 26+ · **Architecture :** arm64-v8a
**Langues :** [简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md) · [Русский](README.ru.md)

## Fonctionnalités

- **IA en ligne et locale :** connectez des API compatibles OpenAI Chat Completions ou Responses, Anthropic Messages et Google Gemini. Les modèles pris en charge pour l’exécution locale peuvent être téléchargés ou importés. L’inférence dense llama.cpp sélectionne un accélérateur NPU, GPU ou CPU disponible. Qwen4-35B-A3B MobiInfer est proposé dans certaines versions sideload.
- **Outils dans les conversations :** selon le modèle et le mode d’outils activé, l’assistant peut rechercher sur le Web, gérer les fichiers de l’espace de travail, traiter des documents, aider pour les réunions et exécuter d’autres actions autorisées. Les opérations en ligne, locales et sensibles sont soumises à des contrôles de capacité et de confirmation distincts.
- **Espace de travail et médias :** organisez conversations et fichiers générés ; utilisez des fonctions pour les documents, PDF, OCR, transcription, audio, images et vidéos. Les modèles ne sont pas inclus dans Git et sont vérifiés à partir du manifeste de téléchargement de l’application.
- **Création d’APK sur l’appareil :** créez des projets Java 17/XML ou WebView pris en charge, lancez les tests logiques Java, compilez et signez avec une clé de développement propre au projet, puis demandez l’installation via l’interface système Android.
- **Création de vidéos assistée :** examinez et confirmez un script, synthétisez ou enregistrez/importez la narration, construisez une chronologie audio à partir des échantillons réels, créez une scène Canvas 2D/WebGL, exportez un MP4 H.264/AAC et examinez des images décodées depuis la vidéo finale.

Les fonctions disponibles dépendent du modèle, de la variante de l’application, de l’appareil, des autorisations, des outils activés et des ressources préparées. Consultez « Paramètres → À propos » dans l’application pour le contrat d’utilisation et les licences tierces.

## Développer un APK sur l’appareil

La chaîne de développement intégrée est facultative ; une application compagnon distincte n’est pas nécessaire pour effectuer les compilations normales.

1. Demandez à l’assistant de créer un projet Java/XML ou WebView pris en charge dans l’espace de travail des projets.
2. Examinez et modifiez le code et les tests. `apk_test` exécute les tests logiques Java. Une compilation sans tests ne signifie pas que les tests ont réussi.
3. Activez la chaîne de développement dans les paramètres et exécutez son autodiagnostic réel. La compilation et l’exécution du code généré exigent une confirmation de niveau de risque élevé.
4. Compilez l’APK. La chaîne compile Java 17 et les ressources Android, exécute les tests logiques configurés, applique D8, aligne et signe l’APK avec une clé de développement propre au projet, puis indique le chemin et l’empreinte de l’artefact.
5. Demandez l’installation ou le lancement. L’installateur Android exige toujours votre confirmation. Vérifiez l’état réel de l’installation : l’envoi d’une demande ne garantit pas sa réussite.

Ce flux prend en charge le format Java/XML et WebView de l’application ; il ne résout pas les dépendances arbitraires Gradle, Kotlin, Compose ou NDK. Le code généré s’exécute avec l’UID de l’application hôte et **n’est pas isolé dans un bac à sable**. Ne placez pas de clé de signature de production, d’identifiants de compte ou d’autres secrets dans un projet généré. Examinez le code et confirmez chaque étape sensible de compilation, de test, d’installation et d’exécution.

## Créer une vidéo

Créez le projet dans la conversation ou sur l’écran vidéo de l’espace de travail. Les outils de l’assistant orchestrent des tâches d’arrière-plan limitées ; l’acceptation d’une tâche ne signifie pas qu’elle est terminée.

1. Décrivez la vidéo et examinez le script complet, phrase par phrase. Confirmez vous-même la version affichée. Toute modification du script invalide sa confirmation précédente.
2. Choisissez une voix Qwen3-TTS locale prise en charge, un fournisseur TTS cloud déjà configuré, ou enregistrez/importez l’audio phrase par phrase. Le microphone ne démarre qu’après votre action sur le contrôle d’enregistrement. La synthèse cloud peut entraîner des frais et reste soumise aux confirmations du fournisseur.
3. Assemblez la narration en audio mono 48 kHz et construisez la chronologie à partir du nombre réel d’échantillons. Créez la scène Canvas 2D/WebGL en fonction de cette chronologie mesurée, puis examinez les images clés.
4. Exportez un MP4 avec vidéo H.264 et audio AAC. La cible par défaut est 1920×1080, 16:9, 60 images/s. Si l’encodeur ne prend pas en charge les paramètres demandés, l’application le signale au lieu de réduire discrètement la qualité. La vérification examine les pistes, les images, les horodatages et les images décodées du MP4 exporté, et non uniquement l’aperçu.
5. Après l’export, examinez l’aperçu de nettoyage et choisissez explicitement si les fichiers intermédiaires doivent être supprimés. Les sources du projet, les enregistrements originaux, la piste audio complète et la vidéo finale sont conservés.

Les fichiers sont conservés dans votre espace Project configuré. Le flux nécessite un WebView et des encodeurs compatibles sur l’appareil. Les essais sur un seul appareil ne garantissent pas les performances sur tous les appareils, ni pour les vidéos longues ou complexes.

Pour en savoir plus : [flux de travail vidéo](docs/视频制作-对话全流程-v1.9.0-alpha.2.md) · [notes de rendu et de validation](docs/视频制作-技术路径与实现-v1.9.0.md).

## Compiler depuis les sources

| Prérequis | Version ou remarque |
| --- | --- |
| JDK | 21 ; utiliser le Gradle Wrapper fourni |
| Android SDK | API 36, Build Tools 36 |
| Android NDK | `27.0.12077973` |
| CMake | `3.22.1` |
| Outils hôte | Bash, Python 3.11+, Node.js pour préparer le SDK Robolectric |
| ABI cible | `arm64-v8a` |

Ouvrez la racine du dépôt dans Android Studio ou configurez localement le SDK Android. Les versions des dépendances sont fixées dans le [catalogue de versions Gradle](gradle/libs.versions.toml). Les commandes ci-dessous utilisent PowerShell sous Windows ; sous Linux/macOS, remplacez `./gradlew.bat` par `./gradlew`.

Les grands arbres de sources amont llama.cpp et Qwen3-TTS ne sont pas versionnés dans Git. Récupérez l’instantané officiel fixé de llama.cpp et restaurez les sources Qwen3-TTS :

```powershell
bash scripts/fetch-llama-sources.sh --backend official
```

```powershell
python scripts/restore-qwen3-tts.py
```

La compilation compare l’environnement préparé de la chaîne APK intégrée aux inventaires SHA-256 versionnés. L’APK d’exécution 1.0.1 est un artefact distribué séparément, absent de Git. Téléchargez l’APK et son archive de sources correspondante depuis la [publication v2.3.4](https://github.com/Jimesarrice/FurtherAIHarness/releases/tag/v2.3.4), puis exécutez :

```powershell
python scripts/restore-apk-toolchain-release.py .\Harness-APK-Toolchain-1.0.1-arm64-v8a.apk
```

Ne redistribuez pas un binaire qui contient cette chaîne sans l’archive de sources amont correspondante et les avis de licence. Le script de restauration rejette un APK dont l’empreinte fixe ou l’inventaire natif ne correspond pas.

### APK de débogage sideload

```powershell
.\gradlew.bat :app:assembleSideloadDebug
```

L’APK est produit dans `app/build/outputs/apk/sideload/debug/`.

### Variantes de publication

| Variante | Application ID | Sortie |
| --- | --- | --- |
| `sideloadRelease` | `com.ruijiewl.furtherharness` | APK |
| `playRelease` | `com.ruijiewl.furtherharness.play` | AAB |

Configurez localement la signature de publication dans `keystore.properties` ; n’ajoutez jamais d’identifiants de signature ou de clés privées à Git. `sideloadRelease` exige également des répertoires de bibliothèques natives NPU et MobiInfer standard vérifiés séparément :

```powershell
.\gradlew.bat '-Paih.npu.prebuilt=<répertoire NPU jniLibs>' '-Paih.mobiinfer.nativeDir=<répertoire natif MobiInfer>' :app:lintSideloadRelease :app:assembleSideloadRelease
```

```powershell
.\gradlew.bat :app:lintPlayRelease :app:bundlePlayRelease
```

Vérifiez les entrées à l’aide des [sommes de contrôle des runtimes natifs](engine/local/release-native). Avant la distribution, vérifiez la signature, les dépendances natives et l’alignement sur des pages de 16 Ko. La licence amont de MobiInfer exige un accord écrit distinct pour tout usage commercial : [licence et conditions](engine/local/release-native/licenses/mobiinfer/LICENSE).

## Tests

Préparez les SDK Robolectric hors ligne pour les API 26, 30, 32 et 34 :

```powershell
node scripts/fetch-robolectric-sdk.mjs
```

Tests unitaires Android :

```powershell
.\gradlew.bat :app:testSideloadDebugUnitTest
```

Lint Android :

```powershell
.\gradlew.bat :app:lintSideloadDebug
```

Les tests instrumentés nécessitent un appareil Android connecté par ADB :

```powershell
.\gradlew.bat :app:connectedSideloadDebugAndroidTest
```

Pour les modules JVM purs, préparez les dépendances avec `bash scripts/fetch-jvm-toolchain.sh`, puis lancez `bash scripts/verify-jvm.sh`.

## Structure du projet

| Chemin | Rôle |
| --- | --- |
| [`app`](app) | Application Android, navigation, paramètres, téléchargement de modèles et services de l’appareil |
| [`agent`](agent) | Boucle de l’agent, outils, approbations, MCP, recherche et fichiers |
| [`core`](core) | Contrats des moteurs, persistance, sessions, composants UI et gestion du contexte |
| [`engine/cloud`](engine/cloud) | Adaptateurs des protocoles OpenAI compatibles, Anthropic et Gemini |
| [`engine/local`](engine/local), [`engine/bmoe`](engine/bmoe) | Inférence llama.cpp et intégration séparée du runtime BMoE |
| [`feature`](feature) | Chat, fournisseurs, espace de travail, assistants et autres flux |
| [`toolchain-core`](toolchain-core), [`toolchain`](toolchain) | Chaîne APK intégrée et migration facultative des anciennes clés de signature |

Consultez l’[historique des versions](CHANGELOG.md) pour les versions 2.3.4 et antérieures.

## Licence et attribution

Le contenu original du projet est couvert par l’[Apache License 2.0](LICENSE) **et par les [conditions supplémentaires](ADDITIONAL-TERMS.md)**. En redistribuant une version compilée ou en citant du code ou des solutions du projet, indiquez clairement la provenance du projet et son titulaire initial des droits. L’usage commercial est autorisé si le titulaire initial des droits est clairement mentionné dans le produit. Titulaire initial : **Jimes (GitHub @Jimesarrice)**. Source : [Jimesarrice/FurtherAIHarness](https://github.com/Jimesarrice/FurtherAIHarness).

Les dépôts, bibliothèques, modèles et autres éléments tiers restent soumis à leurs licences et conditions amont respectives. Conservez leurs avis ; consultez [NOTICE](NOTICE) et les fichiers de licence et de provenance de chaque composant. Les conditions du projet ne lèvent pas les restrictions commerciales des tiers.
