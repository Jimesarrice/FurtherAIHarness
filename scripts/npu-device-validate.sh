#!/usr/bin/env bash
# 真机 NPU 验证（批次 5，交付报告-05 §2.4）。
# 把 Docker 构建产物（pkg-android/llama.cpp：bin/ + lib/）推到设备，
# 用官方 llama-bench / llama-cli / test-backend-ops 验 Hexagon HTP 端到端。
# 用法：bash scripts/npu-device-validate.sh <pkg-dir> [serial]
#   pkg-dir = 含 bin/ lib/ 的安装目录（Docker cmake --install 产物）。
# 先验 NPU 链路（官方工具），再谈 App 集成；分级 A 需真机实证。
set -euo pipefail
PKG="${1:?用法: $0 <pkg-dir> [serial]}"
ADB="${ADB:-D:/Program Files/Android/Sdk/platform-tools/adb.exe}"
SERIAL="${2:-}"
A() { if [[ -n "$SERIAL" ]]; then MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" "$@"; else MSYS_NO_PATHCONV=1 "$ADB" "$@"; fi; }

DEV_DIR="/data/local/tmp/llama-npu"
MODEL="/data/local/tmp/aih/qwen3-5-4b-q4_k_m.gguf"

# 兼容两种产物布局：npu-out/jniLibs/arm64-v8a（Docker 脚本默认）或 pkg/lib（cmake --install）。
if [[ -d "$PKG/jniLibs/arm64-v8a" ]]; then LIB_SRC="$PKG/jniLibs/arm64-v8a";
elif [[ -d "$PKG/lib" ]]; then LIB_SRC="$PKG/lib";
else echo "pkg 缺 jniLibs/arm64-v8a 或 lib/：$PKG"; exit 1; fi
echo "=== lib 源=$LIB_SRC ==="
echo "=== 设备 ==="; A devices
echo "=== 模型在位？ ==="; A shell "ls -la $MODEL"

echo "=== 推送 lib/ 与 bin/ 到 $DEV_DIR ==="
A shell "mkdir -p $DEV_DIR"
A push "$LIB_SRC/." "$DEV_DIR/lib/"
if [[ -d "$PKG/bin" ]]; then A push "$PKG/bin/." "$DEV_DIR/bin/"; fi
A shell "chmod -R 755 $DEV_DIR/bin 2>/dev/null || true"

# Hexagon skel 须能被 FastRPC 找到：与 libggml-hexagon.so 同目录（lib/）。
echo "=== 设备 lib 清单（确认 libggml-hexagon.so + libggml-htp-v81.so）==="
A shell "ls -la $DEV_DIR/lib/ | grep -iE 'hexagon|htp|ggml|llama'"

export LD_LIBRARY_PATH="$DEV_DIR/lib"
export ADSP_LIBRARY_PATH="$DEV_DIR/lib"   # FastRPC skel 搜索路径
# official 快照主 CLI 名为 llama-completion（旧名 llama-cli）；取实际存在者。
CLI="llama-completion"
A shell "test -x $DEV_DIR/bin/llama-completion" || CLI="llama-cli"
echo "=== 使用 CLI=$CLI ==="
echo "=== 设备探测（--list-devices 应见 HTP0 Hexagon）==="
A shell "cd $DEV_DIR && LD_LIBRARY_PATH=$DEV_DIR/lib ADSP_LIBRARY_PATH=$DEV_DIR/lib ./bin/$CLI --list-devices 2>&1 | head -30"

echo "=== NPU 基准（HTP0，全 offload）==="
A shell "cd $DEV_DIR && LD_LIBRARY_PATH=$DEV_DIR/lib ADSP_LIBRARY_PATH=$DEV_DIR/lib GGML_HEXAGON_DEVICES=HTP0 ./bin/llama-bench -m $MODEL --device HTP0 -ngl 99 -p 128 -n 64 2>&1 | tail -30"

echo "=== NPU 生成（贪心，验正确性）==="
A shell "cd $DEV_DIR && LD_LIBRARY_PATH=$DEV_DIR/lib ADSP_LIBRARY_PATH=$DEV_DIR/lib GGML_HEXAGON_DEVICES=HTP0 ./bin/$CLI -m $MODEL --device HTP0 -ngl 99 -no-cnv --temp 0 -p '中国的首都是' -n 16 2>&1 | tail -40"