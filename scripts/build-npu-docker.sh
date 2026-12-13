#!/usr/bin/env bash
# 宿主侧（Windows Git Bash / Linux）：拉镜像 + docker run 调容器内构建脚本。
# 用法：bash scripts/build-npu-docker.sh [inspect|build]
#   inspect —— 容器内自检 NDK/Hexagon SDK/v81（快，先跑这个）。
#   build   —— 配置 + 构建 NPU native 栈（长）。
# 镜像公开无需账号（ghcr.io 匿名拉取，本机实测 200）。详见 docs/交付报告-05-NPU集成.md。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="${AIH_NPU_IMAGE:-ghcr.io/snapdragon-toolchain/arm64-android:v0.8}"
MODE="${1:-inspect}"

command -v docker >/dev/null 2>&1 || { echo "需要 Docker"; exit 1; }
docker info >/dev/null 2>&1 || { echo "Docker daemon 未运行——先启动 Docker Desktop"; exit 1; }

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "+ docker pull $IMAGE"
  docker pull "$IMAGE"
fi

# Docker Desktop 卷挂载用 Windows 路径（G:\…）；Git Bash 下 cygpath -w 转换。
if command -v cygpath >/dev/null 2>&1; then
  ROOT_W="$(cygpath -w "$ROOT")"
else
  ROOT_W="$ROOT"
fi
echo "+ docker run ($MODE) image=$IMAGE root=$ROOT_W"
# 命名卷缓存容器本地 build dir → 重跑增量编译（ninja 复用对象），避免每次全量重编。
MSYS_NO_PATHCONV=1 docker run --rm \
  --volume "$ROOT_W:/workspace" --workdir /workspace --platform linux/amd64 \
  --volume aih-npu-build-cache:/tmp/aih-npu-build \
  -e AIH_WITH_VULKAN="${AIH_WITH_VULKAN:-0}" \
  -e AIH_WITH_HEXAGON="${AIH_WITH_HEXAGON:-1}" \
  -e AIH_WITH_OPENCL="${AIH_WITH_OPENCL:-0}" \
  -e AIH_NPU_JOBS="${AIH_NPU_JOBS:-}" \
  -e AIH_NPU_OUT="${AIH_NPU_OUT:-/workspace/npu-out}" \
  -e AIH_NPU_BUILD_DIR="${AIH_NPU_BUILD_DIR:-/tmp/aih-npu-build}" \
  "$IMAGE" bash "/workspace/scripts/npu-container-build.sh" "$MODE"