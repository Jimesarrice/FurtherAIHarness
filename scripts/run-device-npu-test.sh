#!/usr/bin/env bash
# 批次 5：真机 NPU（Hexagon HTP）端到端测试运行器（交付报告-05 §2.4）。
#
# 前提：先 bash scripts/build-npu-docker.sh build 产出 npu-out/jniLibs/arm64-v8a/*.so
#       （含 libggml-hexagon.so + libggml-htp-v81.so DSP skel）。
# 全链：设备检查 → push 模型 → 用 NPU 预编译库构建 androidTest APK（跳过本机 cmake）→
#       打包完整性门禁（FastRPC vendor 库白名单 + 跳过 DSP skel）→ 安装 →
#       防冻结 → am instrument 跑 NpuOnDeviceTest → 收 logcat + 拉报告。
#
# 用法：bash scripts/run-device-npu-test.sh [模型源路径]
# 产物：build/device-npu-test/{instrument.log,logcat.txt,npu-engine-report.json}
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# node 是 Windows 可执行文件：MSYS_NO_PATHCONV=1（adb 需要）下 /g/... 不会被转换，
# 直接传会被 node 当成 G:\g\...（盘根下的 g 目录）。故 node 调用一律用 cygpath -m 转 Windows 形。
PROJECT_ROOT_W="$(cygpath -m "$PROJECT_ROOT")"
ADB="${ADB:-D:/Program Files/Android/Sdk/platform-tools/adb.exe}"
MODEL_SRC="${1:-E:/qwen3-5-4B-Q4_K_M.gguf}"
MODEL_DST="/data/local/tmp/aih/qwen3-5-4b-q4_k_m.gguf"
PKG="dev.aiharness.engine.local.test"
NPU_JNILIBS="$PROJECT_ROOT/npu-out/jniLibs"
export MSYS_NO_PATHCONV=1
export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Java/jdk-21}"
# Hexagon FastRPC vendor 库（设备 /vendor/lib64 在位，app 可经 vendor 命名空间加载）。
export AIH_PACKAGING_EXTRA_LIBS="libcdsprpc.so,libadsprpc.so,libmdsprpc.so,libsdsprpc.so,libQnnHtp.so,libQnnHtpPrepare.so,libQnnSystem.so"

last_update() { "$ADB" shell dumpsys package "$PKG" 2>/dev/null | grep -m1 lastUpdateTime | tr -d '\r' || true; }

echo "[npu-test] 0/8 NPU 预编译库检查"
[[ -d "$NPU_JNILIBS/arm64-v8a" ]] || { echo "缺 $NPU_JNILIBS/arm64-v8a —— 先跑 scripts/build-npu-docker.sh build" >&2; exit 1; }
ls "$NPU_JNILIBS/arm64-v8a/" | grep -q "libggml-htp-v81.so" || { echo "缺 libggml-htp-v81.so（v81 skel）" >&2; exit 1; }
ls "$NPU_JNILIBS/arm64-v8a/" | grep -q "libggml-hexagon.so" || { echo "缺 libggml-hexagon.so" >&2; exit 1; }

echo "[npu-test] 1/8 设备检查"
"$ADB" devices -l | grep -w "device" || { echo "无已授权设备" >&2; exit 1; }

echo "[npu-test] 2/8 模型 push（尺寸一致则跳过）"
[[ -f "$MODEL_SRC" ]] || { echo "模型源不存在：$MODEL_SRC" >&2; exit 1; }
SIZE=$(stat -c%s "$MODEL_SRC")
REMOTE_SIZE=$("$ADB" shell stat -c%s "$MODEL_DST" 2>/dev/null | tr -d '\r' || echo 0)
if [[ "$SIZE" != "$REMOTE_SIZE" ]]; then
  "$ADB" shell mkdir -p /data/local/tmp/aih
  "$ADB" push "$MODEL_SRC" "$MODEL_DST"
else
  echo "[npu-test] 已在设备上：$MODEL_DST ($SIZE bytes)"
fi

echo "[npu-test] 3/8 构建 androidTest APK（NPU 预编译注入，跳过本机 cmake）"
cd "$PROJECT_ROOT"
# 属性值也须 Windows 形：MSYS_NO_PATHCONV=1 下 /g/... 传给 Gradle file() 会解析成 G:\g\...（不存在）。
NPU_JNILIBS_W="$(cygpath -m "$NPU_JNILIBS")"
./gradlew :engine:local:assembleDebugAndroidTest --console=plain "-Paih.npu.prebuilt=$NPU_JNILIBS_W"

APK=$(find engine/local/build/outputs/apk/androidTest -name '*-androidTest.apk' | head -1)
[[ -n "$APK" ]] || { echo "找不到 androidTest APK" >&2; exit 1; }

echo "[npu-test] 4/8 打包完整性门禁"
node "$PROJECT_ROOT_W/scripts/verify-native-packaging.mjs" "$(cygpath -m "$APK")"

echo "[npu-test] 5/8 安装 $APK"
BEFORE=$(last_update)
if "$ADB" install -r -t "$APK"; then
  echo "[npu-test] adb 安装成功"
else
  echo "[npu-test] adb 安装被系统限制拒绝 → 降级：文件管理器本地安装"
  "$ADB" push "$APK" /sdcard/Download/aih-npu-test.apk
  echo "────────────────────────────────────────────────────────────"
  echo " 请在手机上：文件管理 → 下载/Download → 点 aih-npu-test.apk → 安装"
  echo " （脚本自动等待安装完成，最长 10 分钟）"
  echo "────────────────────────────────────────────────────────────"
  DEADLINE=$((SECONDS + 600))
  while [[ $SECONDS -lt $DEADLINE ]]; do
    NOW=$(last_update)
    if [[ -n "$NOW" && "$NOW" != "$BEFORE" ]]; then break; fi
    sleep 5
  done
  NOW=$(last_update)
  [[ -n "$NOW" && "$NOW" != "$BEFORE" ]] || { echo "等待文件管理器安装超时（10 分钟）" >&2; exit 1; }
  echo "[npu-test] 检测到安装更新：$NOW"
fi

echo "[npu-test] 6/8 防冻结"
"$ADB" shell svc power stayon true
"$ADB" shell dumpsys deviceidle whitelist +"$PKG" || true

echo "[npu-test] 7/8 运行 NpuOnDeviceTest"
OUT="$PROJECT_ROOT/build/device-npu-test"
mkdir -p "$OUT"
"$ADB" logcat -c
# 有界超时（900s）：已知 CPU 基线可能极慢（前批 0.26 tok/s）或偶发挂起，
# 同步 nativeGenerate 无超时保护——用 timeout 兜底，挂起时干净失败而非永久阻塞。
# 超时杀掉 adb 客户端后设备侧 instrumentation 可能仍在跑，必要时 am force-stop 收尾。
set +e
timeout 900 "$ADB" shell am instrument -w -r \
  -e modelPath "$MODEL_DST" \
  -e class dev.aiharness.engine.local.NpuOnDeviceTest \
  "$PKG/androidx.test.runner.AndroidJUnitRunner" \
  | tee "$OUT/instrument.log"
IRC=${PIPESTATUS[0]}
set -e
echo "[npu-test] instrument rc=$IRC（124=超时）"
if [[ $IRC -eq 124 ]]; then
  "$ADB" shell am force-stop "$PKG" || true
fi

echo "[npu-test] 8/8 收集证据"
"$ADB" logcat -d -s AIH-NPU-TEST > "$OUT/logcat.txt" || true
"$ADB" shell run-as "$PKG" cat files/npu-engine-report.json \
  > "$OUT/npu-engine-report.json" || echo "[npu-test] 报告拉取失败（测试可能未跑完）" >&2
"$ADB" shell svc power stayon false || true

echo "[npu-test] 完成：$OUT"
grep -E "OK \(|FAILURES|Tests run" "$OUT/instrument.log" || true
# 汇总判定：instrument 非 0（含超时）或出现 FAILURES 即失败。
if [[ $IRC -ne 0 ]] || grep -q "FAILURES" "$OUT/instrument.log"; then
  echo "[npu-test] 门禁未通过（rc=$IRC）。详见 $OUT/" >&2
  exit 1
fi
echo "[npu-test] 门禁通过。"