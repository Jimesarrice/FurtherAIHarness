#!/usr/bin/env bash
set -euo pipefail

llvm=$1
libs=$2
host_libraries=(libc++_shared.so libggml-base.so libggml-cpu.so libggml-hexagon.so libggml.so
                libllama-common.so libllama.so libmobiinfer.so libmtmd.so libomni.so libomp.so)
for name in "${host_libraries[@]}"; do
    elf=$("$llvm/llvm-readelf" -h -d "$libs/$name")
    grep -Eq 'Machine:[[:space:]]+AArch64' <<< "$elf"
    grep -F '(SONAME)' <<< "$elf" | grep -F "[$name]" >/dev/null
    while IFS= read -r needed; do
        case $needed in
            libandroid.so|libc.so|libdl.so|liblog.so|libm.so) ;;
            *) if [[ ! -f $libs/$needed ]]; then
                   printf '%s is missing dependency %s\n' "$name" "$needed" >&2
                   exit 1
               fi ;;
        esac
    done < <(sed -n 's/.*(NEEDED).*\[\([^]]*\)\].*/\1/p' <<< "$elf")
done
hexagon=$("$llvm/llvm-readelf" -h "$libs/libggml-htp-v81.so")
grep -Eq 'Machine:[[:space:]]+Qualcomm Hexagon' <<< "$hexagon"
grep -Eq 'Flags:[[:space:]]+0x81$' <<< "$hexagon"

symbols=$("$llvm/llvm-nm" -D --defined-only "$libs/libmobiinfer.so")
for method in init load prepare processUserPrompt generateNextToken restoreHistory setEnableThinkingNative \
              wasContextTruncatedNative processUserPromptUtf8 generateNextTokenUtf8 \
              processChatRequestUtf8 generateNextChatEventUtf8 \
              resetPerformanceStatsNative readPerformanceStatsNative; do
    grep -Eq " [TW] Java_com_mobiinfer_demo_LlamaEngine_${method}$" <<< "$symbols"
done
printf 'Verified Android and Hexagon ELF files, Android dependencies, and JNI exports.\n'
