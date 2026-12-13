#!/usr/bin/env bash
# 纯 Kotlin 子集的编译 + 单测（不需要 Android SDK/NDK/Gradle）。
#
# 覆盖范围：
#   core/engine-api 全部 + engine/local 的纯 JVM 部分 + engine/cloud 全部
#   （OpenAI 兼容适配器：MockWebServer 行为矩阵 + Ollama 真实端到端<可达时>）+ 全部单测。
#   **排除 DeviceProfile.kt**（它 import android.app.ActivityManager / android.os.Debug，
#   只能在 Android 上编译；其阈值逻辑由 DeviceTierTest 覆盖）。
#   C++（aiharness_jni.cpp）不在本脚本范围内 —— 需要 NDK，见交付报告的验证缺口。
#   engine/cloud 依赖 jars/ 下的 okhttp/okio/mockwebserver/coroutines-test/turbine
#   （fetch-jvm-toolchain.sh 或手动补齐；坐标见 gradle/libs.versions.toml）。
#
# 前置：bash scripts/fetch-jvm-toolchain.sh
# 用法：bash scripts/verify-jvm.sh [tools目录]
#   也可用环境变量 AIH_TOOLS_DIR 指定。
#
# 做两遍测试：
#   1) 默认 locale
#   2) -Duser.language=ar -Duser.country=EG（阿拉伯语 locale）
#      —— 专门抓「%03d 输出本地化数字」这类只在特定 locale 下暴露的缺陷。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
TOOLS_DIR="${1:-${AIH_TOOLS_DIR:-$(cd "$PROJECT_ROOT/.." && pwd)/tools}}"
KOTLIN_HOME="$TOOLS_DIR/kotlinc"
JARS_DIR="$TOOLS_DIR/jars"
OUT="$PROJECT_ROOT/build/jvm-verify"
CLASSES="$OUT/classes"

for f in "$KOTLIN_HOME/lib/kotlin-compiler.jar" \
         "$KOTLIN_HOME/lib/kotlin-stdlib.jar" \
         "$KOTLIN_HOME/lib/kotlinx-serialization-compiler-plugin.jar"; do
  [[ -f "$f" ]] || { echo "缺少 $f —— 先跑 scripts/fetch-jvm-toolchain.sh" >&2; exit 1; }
done
[[ -d "$JARS_DIR" ]] || { echo "缺少 $JARS_DIR —— 先跑 scripts/fetch-jvm-toolchain.sh" >&2; exit 1; }

# ── 平台路径处理（Git Bash 下 java 是 Windows 可执行文件）─────────────────────
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) SEP=';' ;;
  *) SEP=':' ;;
esac
p() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

CP="$(p "$KOTLIN_HOME/lib/kotlin-stdlib.jar")"
for j in kotlin-stdlib-jdk7 kotlin-stdlib-jdk8 kotlin-reflect kotlin-test kotlin-test-junit; do
  [[ -f "$KOTLIN_HOME/lib/$j.jar" ]] && CP="$CP$SEP$(p "$KOTLIN_HOME/lib/$j.jar")"
done
for j in "$JARS_DIR"/*.jar; do
  CP="$CP$SEP$(p "$j")"
done

# ── 收集源码 ────────────────────────────────────────────────────────────────
rm -rf "$OUT"
mkdir -p "$CLASSES"
SRC_LIST="$OUT/sources.txt"
{
  find "$PROJECT_ROOT/core/engine-api/src/main/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/core/engine-api/src/test/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/core/context/src/main/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/core/context/src/test/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/core/session/src/main/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/core/session/src/test/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/agent/src/main/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/agent/src/test/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/engine/local/src/main/kotlin" -name '*.kt' ! -name 'DeviceProfile.kt'
  find "$PROJECT_ROOT/engine/local/src/test/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/engine/cloud/src/main/kotlin" -name '*.kt'
  find "$PROJECT_ROOT/engine/cloud/src/test/kotlin" -name '*.kt'
} | sort > "$SRC_LIST"

N_SRC=$(wc -l < "$SRC_LIST" | tr -d ' ')
echo "[verify-jvm] 源文件 $N_SRC 个（已排除 DeviceProfile.kt）"
echo "[verify-jvm] 工具链：$KOTLIN_HOME"
echo "[verify-jvm] classpath 分隔符：'$SEP'"

# ── 编译 ────────────────────────────────────────────────────────────────────
COMPILER_CP="$(p "$KOTLIN_HOME/lib/kotlin-compiler.jar")"
PLUGIN="$(p "$KOTLIN_HOME/lib/kotlinx-serialization-compiler-plugin.jar")"
mapfile -t SOURCES < "$SRC_LIST"

echo "[verify-jvm] 编译…"
java -Xmx1500m -Dfile.encoding=UTF-8 --add-opens java.base/java.util=ALL-UNNAMED \
  -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -jvm-target 17 \
  -classpath "$CP" \
  -Xplugin="$PLUGIN" \
  -d "$(p "$CLASSES")" \
  "${SOURCES[@]}" 2>&1 | tee "$OUT/compile.log"

# kotlinc 的退出码在管道里会丢，用 class 产物判定
if [[ ! -d "$CLASSES/dev/aiharness" ]]; then
  echo "[verify-jvm] 编译失败（无 class 产物），详见 $OUT/compile.log" >&2
  exit 1
fi
if grep -qE '^.*: error: ' "$OUT/compile.log"; then
  echo "[verify-jvm] 编译报错，详见 $OUT/compile.log" >&2
  exit 1
fi
echo "[verify-jvm] 编译通过：$(find "$CLASSES" -name '*.class' | wc -l | tr -d ' ') 个 class"

# ── 发现测试类 ──────────────────────────────────────────────────────────────
mapfile -t TESTS < <(
  cd "$CLASSES"
  find . -name '*Test.class' ! -name '*$*' | sed 's|^\./||; s|\.class$||; s|/|.|g' | sort
)
if [[ ${#TESTS[@]} -eq 0 ]]; then
  echo "[verify-jvm] 没找到测试类" >&2
  exit 1
fi
echo "[verify-jvm] 测试类 ${#TESTS[@]} 个："
printf '  %s\n' "${TESTS[@]}"

RUN_CP="$(p "$CLASSES")$SEP$CP"

run_tests() { # run_tests <标签> [额外 java 参数…]
  local label="$1"; shift
  echo ""
  echo "================ 测试运行：$label ================"
  java -Dfile.encoding=UTF-8 "$@" -cp "$RUN_CP" org.junit.runner.JUnitCore "${TESTS[@]}" \
    2>&1 | tee "$OUT/test-$label.log"
  local rc=${PIPESTATUS[0]}
  if [[ $rc -ne 0 ]]; then
    echo "[verify-jvm] $label 失败（rc=$rc）" >&2
    return 1
  fi
  return 0
}

FAILED=0
run_tests default || FAILED=1
run_tests locale-ar-EG -Duser.language=ar -Duser.country=EG || FAILED=1

echo ""
if [[ $FAILED -ne 0 ]]; then
  echo "[verify-jvm] 有测试未通过。日志：$OUT/" >&2
  exit 1
fi
echo "[verify-jvm] 全部通过（默认 locale + ar-EG locale）。日志：$OUT/"