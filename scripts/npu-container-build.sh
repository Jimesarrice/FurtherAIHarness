#!/usr/bin/env bash
# 容器内（Linux x86_64，Snapdragon 工具链镜像）执行。
# 由 scripts/build-npu-docker.sh 经 docker run 调用。模式：inspect | build。
#   inspect —— 只自检 NDK / Hexagon SDK / v81 工具链，不构建（快）。
#   build   —— 配置 + 构建 engine/local NPU native 栈（含 ggml-hexagon + v81 skel + aiharness_jni）。
# 依据：docs/交付报告-05-NPU集成.md §2.2；third_party/llama.cpp/scripts/snapdragon/build.py 编排。
set -euo pipefail
MODE="${1:-inspect}"
cd /workspace

# NDK 路径探测（镜像 env 名以实际为准，多候选 + /opt 回退）。
NDK="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}}"
if [[ -z "$NDK" ]]; then
  for d in /opt/android-ndk-* /opt/android-ndk; do
    if [[ -d "$d" ]]; then NDK="$d"; break; fi
  done
fi
echo "=== NDK=${NDK:-<unset>}"
echo "=== HEXAGON_SDK_ROOT=${HEXAGON_SDK_ROOT:-<unset>}"
echo "=== HEXAGON_TOOLS_ROOT=${HEXAGON_TOOLS_ROOT:-<unset>}"
echo "=== cmake=$(command -v cmake || echo none) $(cmake --version 2>/dev/null | head -1)"
echo "=== python=$(command -v python3 || command -v python || echo none)"

if [[ "$MODE" == "inspect" ]]; then
  # HEXAGON_TOOLS_ROOT 可能未设；CMake 会从 hexagon_sdk.json 推导，这里同样回退。
  TOOLS="${HEXAGON_TOOLS_ROOT:-}"
  if [[ -z "$TOOLS" && -f "${HEXAGON_SDK_ROOT}/hexagon_sdk.json" ]]; then
    TOOLS="${HEXAGON_SDK_ROOT}/$(python3 -c "import json,sys;print(json.load(open('${HEXAGON_SDK_ROOT}/hexagon_sdk.json'))['root']['tools']['info'][0]['path'])" 2>/dev/null)"
  fi
  echo "=== resolved TOOLS=${TOOLS:-<unset>}"
  echo "--- SDK markers ---"
  ls -la "${HEXAGON_SDK_ROOT}/build/cmake/hexagon_fun.cmake" \
         "${HEXAGON_SDK_ROOT}/build/cmake/hexagon_arch.cmake" \
         "${HEXAGON_SDK_ROOT}/hexagon_sdk.json" 2>&1 || true
  echo "--- hexagon-clang ---"
  ls -la "${TOOLS}/Tools/bin/hexagon-clang" "${TOOLS}/Tools/bin/hexagon-clang++" 2>&1 || true
  echo "--- 各 arch 的 G0 链接库（CMake 无条件编 v73/v75/v79/v81/v85）---"
  for V in v73 v75 v79 v81 v85; do
    D="${TOOLS}/Tools/target/hexagon/lib/${V}/G0"
    printf "  [%s] " "$V"
    if [[ -d "$D" ]]; then
      miss=""
      for f in init.o fini.o libc.a libqcc.a libhexagon.a; do
        [[ -f "$D/$f" ]] || miss="$miss $f"
      done
      [[ -z "$miss" ]] && echo "OK ($D)" || echo "缺:$miss"
    else
      echo "目录不存在 $D"
    fi
  done
  echo "--- 各 arch 的 QURT rtos 目录 ---"
  ls -d "${HEXAGON_SDK_ROOT}/rtos/qurt/"compute* 2>&1 | head -40 || true
  echo "--- hexagon_arch.cmake 全文（看 v81/v85 映射与 HEXAGON_ARCH 推导）---"
  cat "${HEXAGON_SDK_ROOT}/build/cmake/hexagon_arch.cmake" 2>&1 | head -120 || true
  echo "--- NDK toolchain ---"
  ls "${NDK}/build/cmake/android.toolchain.cmake" 2>&1 || true
  echo "--- 网络（KleidiAI FetchContent 需要）---"
  (curl -sI --max-time 15 https://github.com 2>&1 | head -1) || echo "curl 不可用/不通"
  exit 0
fi

# ── build 模式 ───────────────────────────────────────────────────────────────
: "${NDK:?NDK not found}"
if [[ "${AIH_WITH_HEXAGON:-1}" != "0" ]]; then
  : "${HEXAGON_SDK_ROOT:?HEXAGON_SDK_ROOT unset}"
fi
# 在容器本地文件系统构建（drvfs 挂载卷上 ExternalProject/符号链接易失败且慢），
# 完成后把 .so 产物拷回 /workspace/npu-out 供宿主收集。
BUILD_DIR="${AIH_NPU_BUILD_DIR:-/tmp/aih-npu-build}"
OUT_DIR="${AIH_NPU_OUT:-/workspace/npu-out}"
JOBS="${AIH_NPU_JOBS:-$(nproc)}"
HEXAGON_FLAG="-DAIH_WITH_HEXAGON=ON"
if [[ "${AIH_WITH_HEXAGON:-1}" == "0" ]]; then
  HEXAGON_FLAG="-DAIH_WITH_HEXAGON=OFF"
  HEXAGON_SDK_ROOT="${HEXAGON_SDK_ROOT:-/opt/hexagon/6.7.0.0}"
  echo "=== Hexagon backend OFF (GPU-only validation build) ==="
fi
OPENCL_ARGS=(-DAIH_WITH_OPENCL=OFF)
if [[ "${AIH_WITH_OPENCL:-0}" == "1" ]]; then
  SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
  OPENCL_ARGS=(
    -DAIH_WITH_OPENCL=ON
    -DOpenCL_INCLUDE_DIR="$SYSROOT/usr/include"
    -DOpenCL_LIBRARY="$SYSROOT/usr/lib/aarch64-linux-android/libOpenCL.so"
  )
fi
VULKAN_ARGS=(-DAIH_WITH_VULKAN=OFF)
if [[ "${AIH_WITH_VULKAN:-0}" == "1" ]]; then
  # 着色器在构建期生成：装 glslc 与 SPIRV-Headers CMake 配置（Debian 包）。
  DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq -o Acquire::Retries=3 glslc spirv-headers >/dev/null
  SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
  [[ -f "$SYSROOT/usr/include/vulkan/vulkan_core.h" ]] || { echo "NDK 缺少 Vulkan 头文件" >&2; exit 1; }
  # ggml-vulkan 用 Vulkan-Hpp（vulkan.hpp），NDK sysroot 只有 C 头。
  # 优先用仓库内已解压的 Khronos Vulkan-Headers（build/npu-vulkan/vulkan-headers），
  # 避免 apt 拉取 libvulkan-dev 时依赖 libllvm 下载失败；缺失时回退 Debian 头。
  VULKAN_INC=/workspace/build/npu-vulkan/vulkan-headers/include
  if [[ ! -f "$VULKAN_INC/vulkan/vulkan.hpp" ]]; then
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq -o Acquire::Retries=3 libvulkan-dev >/dev/null
    VULKAN_INC=/usr/include
  elif [[ ! -d "$VULKAN_INC/spirv" ]]; then
    # SPIRV-Headers 由 Debian 包提供；并入同一 include 根，供 Vulkan-Hpp 与 ggml 编译。
    cp -r /usr/include/spirv "$VULKAN_INC/"
  fi
  VULKAN_ARGS=(
    -DAIH_WITH_VULKAN=ON
    -DVulkan_GLSLC_EXECUTABLE=/usr/bin/glslc
    -DVulkan_INCLUDE_DIR="$VULKAN_INC"
    # 链接用 API 29 存根（Vulkan 1.1 起才有 vkGetPhysicalDeviceFeatures2）；运行期由系统提供，
    # 低版本设备 dlopen 失败时后端注册表跳过 Vulkan，仍回退 CPU。
    -DVulkan_LIBRARY="$SYSROOT/usr/lib/aarch64-linux-android/29/libvulkan.so"
    -DSPIRV-Headers_DIR=/usr/share/cmake/SPIRV-Headers
  )
  echo "=== Vulkan backend ON (glslc=$(/usr/bin/glslc --version | head -1)) ==="
fi
echo "=== configure (build_dir=$BUILD_DIR jobs=$JOBS) ==="
# 镜像只带 ninja（无 make），用 Ninja 生成器；ExternalProject skel 继承同一生成器。
# HEXAGON_SDK_ROOT/TOOLS_ROOT 在镜像里是 env，但 ggml-hexagon CMake 读的是 CMake 变量
# （不自动导入 env），故须显式 -D 传入（与官方 snapdragon preset 同口径）。
cmake -G Ninja -S engine/local/src/main/cpp -B "$BUILD_DIR" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release \
  -DHEXAGON_SDK_ROOT="${HEXAGON_SDK_ROOT}" \
  -DHEXAGON_TOOLS_ROOT="${HEXAGON_TOOLS_ROOT:-}" \
  -DPREBUILT_LIB_DIR=android_aarch64 \
  -DAIH_LLAMA_BACKEND=official "$HEXAGON_FLAG" -DAIH_WITH_MTMD=ON "${OPENCL_ARGS[@]}" "${VULKAN_ARGS[@]}"
echo "=== build ==="
cmake --build "$BUILD_DIR" -j "$JOBS"
echo "=== 收集产物 → $OUT_DIR ==="
JNI_DIR="$OUT_DIR/jniLibs/arm64-v8a"
mkdir -p "$JNI_DIR" "$OUT_DIR/bin"
mapfile -t runtime_files < "$BUILD_DIR/android-runtime-files.txt"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
runtime_files+=("$SYSROOT/usr/lib/aarch64-linux-android/libc++_shared.so")
if [[ "${AIH_WITH_HEXAGON:-1}" != "0" ]]; then
  runtime_files+=("$BUILD_DIR"/build-llama/ggml/src/ggml-hexagon/libggml-htp-v*.so)
elif [[ "${AIH_WITH_VULKAN:-0}" != "1" && -f "$BUILD_DIR/bin/libomp.so" ]]; then
  runtime_files+=("$BUILD_DIR/bin/libomp.so")
fi
# Validate all inputs before refreshing generated libraries in an existing output.
for f in "${runtime_files[@]}"; do
  [[ -f "$f" ]] || { echo "Missing Android runtime library: $f" >&2; exit 1; }
done
for f in "$JNI_DIR"/libggml-*.so "$JNI_DIR"/libaih-ggml-cpu-*.so "$JNI_DIR"/libomp.so; do
  [[ -f "$f" ]] || continue
  keep=false
  for src in "${runtime_files[@]}"; do
    if [[ "${f##*/}" == "${src##*/}" ]]; then keep=true; break; fi
  done
  if [[ "$keep" == false ]]; then rm -- "$f"; fi
done
cp -v "${runtime_files[@]}" "$JNI_DIR/"
# 官方验证工具（若编出）。注：official 快照主 CLI 名为 llama-completion（非 llama-cli）。
for t in llama-completion llama-cli llama-bench llama-server llama-mtmd-cli; do
  f="$(find "$BUILD_DIR" -name "$t" -type f | head -1)"
  [[ -n "$f" ]] && cp -v "$f" "$OUT_DIR/bin/"
done
echo "=== 产物清单 ==="
find "$OUT_DIR" -type f | sort