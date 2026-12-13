#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd -- "$script_dir/../.." && pwd)
ndk=${ANDROID_NDK_ROOT:-'D:/Program Files/Android/Sdk/ndk/27.0.12077973'}
llama_src=${LLAMA_SRC:-"$root/third_party/llama.cpp"}
libs=${GGML_LIB_DIR:-"$root/npu-out/jniLibs/arm64-v8a"}
output="$root/build/dense-tp-matmul/dense-tp-matmul"
clang="$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe"

mkdir -p -- "$(dirname -- "$output")"
"$clang" --target=aarch64-linux-android26 -std=c++17 -O3 -Wall -Wextra -Werror \
    -I "$llama_src/ggml/include" "$script_dir/main.cpp" \
    -Wl,-z,max-page-size=16384 "$libs/libggml.so" "$libs/libggml-base.so" \
    -o "$output"
printf '%s\n' "$output"
