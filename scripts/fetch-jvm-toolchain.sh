#!/usr/bin/env bash
# 拉取「纯 Kotlin 子集」验证所需的工具链到项目外的 tools 目录（不污染仓库）。
#
# 为什么需要：本机没有 Android SDK/NDK/Gradle，C++ 与 Android 层无法在此编译；
# 但 MoE 预算/env/清单/目录/流事件组装这些**纯 Kotlin 逻辑**可以用 kotlinc + JUnit
# 直接在 JVM 上编译并跑测，把「算法是否忠实移植」这件事验到可执行的程度。
#
# 用法：bash scripts/fetch-jvm-toolchain.sh [目标目录]
#   默认目标：../tools（项目外的兄弟 tools 目录）
# 产物：
#   <tools>/kotlinc/                         编译器（含 kotlin-stdlib 与 serialization 插件）
#   <tools>/jars/*.jar                       coroutines / serialization / junit / hamcrest
#
# 网络口径（本机实测）：GitHub releases 与 Maven Central 可达；
# 若 GitHub 慢/断，可手动把 kotlin-compiler-2.0.21.zip 放到 <tools>/ 后重跑（脚本会跳过下载）。
set -euo pipefail

KOTLIN_VERSION="2.0.21"
COROUTINES_VERSION="1.9.0"
SERIALIZATION_VERSION="1.7.3"
JUNIT_VERSION="4.13.2"
HAMCREST_VERSION="1.3"
# 批次四：engine/cloud（OpenAI 兼容适配器）独立 JVM 验证所需。
# 与 gradle/libs.versions.toml 的 okhttp 4.12.0 对齐；okio 3.6.0 是 okhttp 4.12.0 的传递依赖。
OKHTTP_VERSION="4.12.0"
OKIO_VERSION="3.6.0"
TURBINE_VERSION="1.2.1"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
TOOLS_DIR="${1:-$(cd "$PROJECT_ROOT/.." && pwd)/tools}"
JARS_DIR="$TOOLS_DIR/jars"
mkdir -p "$JARS_DIR"

KOTLIN_ZIP="$TOOLS_DIR/kotlin-compiler-$KOTLIN_VERSION.zip"
KOTLIN_URL="https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip"
MAVEN="https://repo1.maven.org/maven2"

fetch() { # fetch <url> <dest>
  local url="$1" dest="$2"
  if [[ -s "$dest" ]]; then
    echo "  已存在，跳过：$(basename "$dest") ($(stat -c%s "$dest") B)"
    return 0
  fi
  echo "  下载：$url"
  curl -fL --retry 3 --retry-delay 2 --connect-timeout 30 -o "$dest.part" "$url"
  mv "$dest.part" "$dest"
  echo "  完成：$(basename "$dest") ($(stat -c%s "$dest") B)"
}

echo "[fetch-jvm-toolchain] 目标目录：$TOOLS_DIR"

echo "[1/2] Kotlin 编译器 $KOTLIN_VERSION"
fetch "$KOTLIN_URL" "$KOTLIN_ZIP"
if [[ ! -x "$TOOLS_DIR/kotlinc/bin/kotlinc" && ! -f "$TOOLS_DIR/kotlinc/bin/kotlinc.bat" ]]; then
  echo "  解压…"
  unzip -q -o "$KOTLIN_ZIP" -d "$TOOLS_DIR"
fi
if [[ ! -f "$TOOLS_DIR/kotlinc/lib/kotlin-stdlib.jar" ]]; then
  echo "错误：解压后找不到 kotlinc/lib/kotlin-stdlib.jar" >&2
  exit 1
fi
if [[ ! -f "$TOOLS_DIR/kotlinc/lib/kotlinx-serialization-compiler-plugin.jar" ]]; then
  echo "错误：找不到 kotlinx-serialization-compiler-plugin.jar（@Serializable 需要它）" >&2
  exit 1
fi

echo "[2/2] 依赖 jar"
fetch "$MAVEN/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/$COROUTINES_VERSION/kotlinx-coroutines-core-jvm-$COROUTINES_VERSION.jar" \
      "$JARS_DIR/kotlinx-coroutines-core-jvm-$COROUTINES_VERSION.jar"
fetch "$MAVEN/org/jetbrains/kotlinx/kotlinx-serialization-core-jvm/$SERIALIZATION_VERSION/kotlinx-serialization-core-jvm-$SERIALIZATION_VERSION.jar" \
      "$JARS_DIR/kotlinx-serialization-core-jvm-$SERIALIZATION_VERSION.jar"
fetch "$MAVEN/org/jetbrains/kotlinx/kotlinx-serialization-json-jvm/$SERIALIZATION_VERSION/kotlinx-serialization-json-jvm-$SERIALIZATION_VERSION.jar" \
      "$JARS_DIR/kotlinx-serialization-json-jvm-$SERIALIZATION_VERSION.jar"
fetch "$MAVEN/junit/junit/$JUNIT_VERSION/junit-$JUNIT_VERSION.jar" \
      "$JARS_DIR/junit-$JUNIT_VERSION.jar"
fetch "$MAVEN/org/hamcrest/hamcrest-core/$HAMCREST_VERSION/hamcrest-core-$HAMCREST_VERSION.jar" \
      "$JARS_DIR/hamcrest-core-$HAMCREST_VERSION.jar"
fetch "$MAVEN/com/squareup/okhttp3/okhttp/$OKHTTP_VERSION/okhttp-$OKHTTP_VERSION.jar" \
      "$JARS_DIR/okhttp-$OKHTTP_VERSION.jar"
fetch "$MAVEN/com/squareup/okio/okio-jvm/$OKIO_VERSION/okio-jvm-$OKIO_VERSION.jar" \
      "$JARS_DIR/okio-jvm-$OKIO_VERSION.jar"
fetch "$MAVEN/com/squareup/okhttp3/mockwebserver/$OKHTTP_VERSION/mockwebserver-$OKHTTP_VERSION.jar" \
      "$JARS_DIR/mockwebserver-$OKHTTP_VERSION.jar"
fetch "$MAVEN/org/jetbrains/kotlinx/kotlinx-coroutines-test-jvm/$COROUTINES_VERSION/kotlinx-coroutines-test-jvm-$COROUTINES_VERSION.jar" \
      "$JARS_DIR/kotlinx-coroutines-test-jvm-$COROUTINES_VERSION.jar"
fetch "$MAVEN/app/cash/turbine/turbine-jvm/$TURBINE_VERSION/turbine-jvm-$TURBINE_VERSION.jar" \
      "$JARS_DIR/turbine-jvm-$TURBINE_VERSION.jar"

echo "[fetch-jvm-toolchain] 完成。下一步：bash scripts/verify-jvm.sh"