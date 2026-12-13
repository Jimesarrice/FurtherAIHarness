#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C.UTF-8

archive=$1
jobs=$2
revision=50485b2845b19a5317c88fd65a39500beb52fd57
upstream=(git -c safe.directory=/upstream -C /upstream)
if ! "${upstream[@]}" cat-file -e "$revision^{commit}"; then
    printf 'Fetch the pinned MobiInfer source revision %s into the upstream checkout\n' "$revision" >&2
    exit 1
fi
printf '%s  %s\n' 9348b969e042d8890a54b01a463dbe71f5a4c074b5329e9c26a85ef3b68aa19b "$archive" | sha256sum --check
mkdir /mobiinfer-src /kleidiai-src
"${upstream[@]}" archive "$revision" | tar -x -C /mobiinfer-src
tar -xf "$archive" --strip-components=1 -C /kleidiai-src
cd /mobiinfer-src
git apply /inputs/qwen4-wait-profile.patch /inputs/aih-chat.patch
git apply /inputs/qwen4-chat-tools.patch
if [[ ${MOBIINFER_APP_CONTEXT_64K_EXPERIMENT:-0} == 1 ]]; then
    git apply /inputs/qwen4-app-context-64k.patch
fi
if [[ ${MOBIINFER_KV_KEY_ONLY_EXPERIMENT:-0} == 1 ]]; then
    git apply /inputs/qwen4-kv-key-only.patch
fi
if [[ ${MOBIINFER_KV_QUANT_EXPERIMENT:-0} == 1 ]]; then
    git apply /inputs/qwen4-main-kv-quant.patch
    if [[ ${MOBIINFER_KV_Q4_HTP_EXPERIMENT:-0} == 1 ]]; then
        git apply /inputs/qwen4-kv-q4-htp.patch
    fi
fi
if [[ ${MOBIINFER_KV_TRACE_EXPERIMENT:-0} == 1 ]]; then
    git apply /inputs/qwen4-kv-sparse-trace.patch /inputs/qwen4-kv-token-trace.patch
fi
if [[ ${MOBIINFER_KV_COMPACT_EXPERIMENT:-0} == 1 ]]; then
    git apply /inputs/qwen4-kv-compact-decode.patch
fi

cmake -S /mobiinfer-src/Android-App/MobiInfer-Android/app/src/main/cpp -B /mobiinfer-build -G Ninja \
    "-DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_NATIVE=OFF -DGGML_HEXAGON=ON \
    "-DHEXAGON_SDK_ROOT=$HEXAGON_SDK_ROOT" "-DHEXAGON_TOOLS_ROOT=$HEXAGON_TOOLS_ROOT" \
    -DPREBUILT_LIB_DIR=toolv19_v81 -DLLAMA_BUILD_COMMON=ON -DLLAMA_BUILD_TOOLS=ON \
    -DLLAMA_OPENSSL=OFF -DLLAMA_CURL=OFF -DGGML_CPU_ARM_ARCH=armv8.6-a+dotprod+i8mm+fp16+bf16 \
    -DFETCHCONTENT_SOURCE_DIR_KLEIDIAI_DOWNLOAD=/kleidiai-src \
    -DLLAMA_BUILD_NUMBER=1 "-DLLAMA_BUILD_COMMIT=${revision:0:7}"
cmake --build /mobiinfer-build --target mobiinfer htp-v81 --parallel "$jobs"

toolchain="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64"
for name in libggml-base.so libggml-cpu.so libggml-hexagon.so libggml.so libllama-common.so libllama.so libmtmd.so libomni.so; do
    "$toolchain/bin/llvm-strip" --strip-unneeded -o "/output/$name" "/mobiinfer-build/bin/$name"
done
"$toolchain/bin/llvm-strip" --strip-unneeded -o /output/libmobiinfer.so /mobiinfer-build/libmobiinfer.so
cp /mobiinfer-build/build-llama/ggml/src/ggml-hexagon/libggml-htp-v81.so /output/
cp "$toolchain/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" /output/
cp "$toolchain"/lib/clang/*/lib/linux/aarch64/libomp.so /output/

bash /inputs/verify-elf.sh "$toolchain/bin" /output
cd /output
sha256sum -- *.so > SHA256SUMS
