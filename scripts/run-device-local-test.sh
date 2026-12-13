#!/usr/bin/env bash
# 批次四：真机本地部署运行测试（Qwen3.5-4B Q4_K_M）。
#
# 全链：设备检查 → push 模型（尺寸一致则跳过）→ 构建 androidTest APK →
#       打包完整性门禁（DT_NEEDED 全解析）→ 安装（adb 受限自动降级文件管理器）→
#       防冻结（屏幕常亮+doze 白名单）→ am instrument 跑 LocalEngineOnDeviceTest →
#       收 logcat + 拉报告 → 恢复屏幕超时。
#
# 用法：bash scripts/run-device-local-test.sh [模型源路径]
# 产物：build/device-local-test/{instrument.log,logcat.txt,local-engine-report.json}
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ADB="${ADB:-D:/Program Files/Android/Sdk/platform-tools/adb.exe}"
MODEL_SRC="${1:-E:/qwen3-5-4B-Q4_K_M.gguf}"
MODEL_DST="/data/local/tmp/aih/qwen3-5-4b-q4_k_m.gguf"
PKG="dev.aiharness.engine.local.test"
export MSYS_NO_PATHCONV=1
export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Java/jdk-21}"

last_update() { "$ADB" shell dumpsys package "$PKG" 2>/dev/null | grep -m1 lastUpdateTime | tr -d '\r' || true; }

echo "[device-test] 1/8 设备检查"
"$ADB" devices -l | grep -w "device" || { echo "无已授权设备" >&2; exit 1; }

echo "[device-test] 2/8 模型 push（尺寸一致则跳过）"
[[ -f "$MODEL_SRC" ]] || { echo "模型源不存在：$MODEL_SRC" >&2; exit 1; }
SIZE=$(stat -c%s "$MODEL_SRC")
REMOTE_SIZE=$("$ADB" shell stat -c%s "$MODEL_DST" 2>/dev/null | tr -d '\r' || echo 0)
if [[ "$SIZE" != "$REMOTE_SIZE" ]]; then
  "$ADB" shell mkdir -p /data/local/tmp/aih
  "$ADB" push "$MODEL_SRC" "$MODEL_DST"
else
  echo "[device-test] 已在设备上：$MODEL_DST ($SIZE bytes)"
fi

echo "[device-test] 3/8 构建 androidTest APK"
cd "$PROJECT_ROOT"
./gradlew :engine:local:assembleDebugAndroidTest --console=plain

APK=$(find engine/local/build/outputs/apk/androidTest -name '*-androidTest.apk' | head -1)
[[ -n "$APK" ]] || { echo "找不到 androidTest APK" >&2; exit 1; }

echo "[device-test] 4/8 打包完整性门禁（NEEDED vs 已打包/系统库）"
node "$PROJECT_ROOT/scripts/verify-native-packaging.mjs" "$APK"

echo "[device-test] 5/8 安装 $APK"
BEFORE=$(last_update)
if "$ADB" install -r -t "$APK"; then
  echo "[device-test] adb 安装成功"
else
  # HyperOS「USB 安装」确认框约 12s 自动取消，adb 通道不可靠 → 降级文件管理器（台账 §6.9）
  echo "[device-test] adb 安装被系统限制拒绝 → 降级：文件管理器本地安装"
  "$ADB" push "$APK" /sdcard/Download/aih-test.apk
  echo "────────────────────────────────────────────────────────────"
  echo " 请在手机上：文件管理 → 下载/Download → 点 aih-test.apk → 安装"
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
  echo "[device-test] 检测到安装更新：$NOW"
fi

echo "[device-test] 6/8 防冻结（HyperOS 息屏会把高 CPU 后台进程 cgroup.freeze，台账 §6.10）"
"$ADB" shell svc power stayon true
"$ADB" shell dumpsys deviceidle whitelist +"$PKG" || true

echo "[device-test] 7/8 运行 instrumented 测试"
OUT="$PROJECT_ROOT/build/device-local-test"
mkdir -p "$OUT"
"$ADB" logcat -c
"$ADB" shell am instrument -w -r \
  -e modelPath "$MODEL_DST" \
  -e class dev.aiharness.engine.local.LocalEngineOnDeviceTest \
  "$PKG/androidx.test.runner.AndroidJUnitRunner" \
  | tee "$OUT/instrument.log"

echo "[device-test] 8/8 收集证据"
"$ADB" logcat -d -s AIH-LOCAL-TEST > "$OUT/logcat.txt" || true
"$ADB" shell run-as "$PKG" cat files/local-engine-report.json \
  > "$OUT/local-engine-report.json" || echo "[device-test] 报告拉取失败（测试可能未跑完）" >&2
"$ADB" shell svc power stayon false || true

echo "[device-test] 完成：$OUT"
grep -E "OK \(|FAILURES|Tests run" "$OUT/instrument.log" || true