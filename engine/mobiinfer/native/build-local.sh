#!/usr/bin/env bash
set -euo pipefail

# Usage: bash scripts/build-mobiinfer-qwen4-native.sh [Mobiinfer-Android checkout]
# Set MOBIINFER_KLEIDIAI_ARCHIVE to use a local v1.24.0 release tarball.
inputs=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
repo=$(cd -- "$inputs/../../.." && pwd -P)
source_dir=$(cd -- "${1:-$repo/../Mobiinfer-Android}" && pwd -P)
output="$repo/build/mobiinfer-qwen4-native"
if [[ ${MOBIINFER_APP_CONTEXT_64K_EXPERIMENT:-0} == 1 ]]; then
    if [[ ${MOBIINFER_KV_QUANT_EXPERIMENT:-0} == 1 || ${MOBIINFER_KV_Q4_HTP_EXPERIMENT:-0} == 1 ||
          ${MOBIINFER_KV_COMPACT_EXPERIMENT:-0} == 1 || ${MOBIINFER_KV_TRACE_EXPERIMENT:-0} == 1 ]]; then
        printf 'The Qwen4 app 64K experiment uses F16 main KV and K-only index without other KV experiments.\n' >&2
        exit 1
    fi
    output="$repo/build/mobiinfer-qwen4-native-app-64k"
    export MOBIINFER_KV_KEY_ONLY_EXPERIMENT=1
elif [[ ${MOBIINFER_KV_QUANT_EXPERIMENT:-0} == 1 ]]; then
    output="$repo/build/mobiinfer-qwen4-native-kv-quant"
    export MOBIINFER_KV_KEY_ONLY_EXPERIMENT=1
    if [[ ${MOBIINFER_KV_Q4_HTP_EXPERIMENT:-0} == 1 ]]; then
        output="$repo/build/mobiinfer-qwen4-native-kv-quant-q4"
    fi
elif [[ ${MOBIINFER_KV_COMPACT_EXPERIMENT:-0} == 1 ]]; then
    output="$repo/build/mobiinfer-qwen4-native-kv-compact"
    export MOBIINFER_KV_TRACE_EXPERIMENT=1 MOBIINFER_KV_KEY_ONLY_EXPERIMENT=1
elif [[ ${MOBIINFER_KV_TRACE_EXPERIMENT:-0} == 1 ]]; then
    output="$repo/build/mobiinfer-qwen4-native-kv-trace"
    export MOBIINFER_KV_KEY_ONLY_EXPERIMENT=1
elif [[ ${MOBIINFER_KV_KEY_ONLY_EXPERIMENT:-0} == 1 ]]; then
    output="$repo/build/mobiinfer-qwen4-native-kv-experiment"
fi
image=sha256:e39e5e9c0957550a92c0de756b7556d81196c7c7f7328ed80de252bfb4878adf

# Docker Desktop needs Windows host paths and unchanged Linux container paths.
docker_path() {
    if [[ ${OSTYPE:-} == msys* ]]; then
        (cd -- "$1" && pwd -W)
    else
        (cd -- "$1" && pwd -P)
    fi
}
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

if [[ -n ${MOBIINFER_KLEIDIAI_ARCHIVE:-} ]]; then
    archive_dir=$(docker_path "$(dirname -- "$MOBIINFER_KLEIDIAI_ARCHIVE")")
    archive_name=$(basename -- "$MOBIINFER_KLEIDIAI_ARCHIVE")
    dependency=(--mount "type=bind,src=$archive_dir/$archive_name,dst=/kleidiai.tar.gz,readonly")
    archive=/kleidiai.tar.gz
else
    if ! docker volume inspect mobi-qwen4-jni >/dev/null; then
        printf 'Set MOBIINFER_KLEIDIAI_ARCHIVE to the KleidiAI v1.24.0 release tarball.\n' >&2
        exit 1
    fi
    dependency=(--mount type=volume,src=mobi-qwen4-jni,dst=/lab-cache,readonly)
    archive=/lab-cache/_deps/kleidiai_download-subbuild/kleidiai_download-populate-prefix/src/kleidiai-v1.24.0-src.tar.gz
fi

mkdir -p -- "$repo/build"
staging=$(mktemp -d "$repo/build/.mobiinfer-qwen4-native.XXXXXXXX")
trap 'rm -rf -- "$staging"' EXIT
mkdir -- "$staging/libs"
docker run --pull never --rm --network none \
    --env "MOBIINFER_APP_CONTEXT_64K_EXPERIMENT=${MOBIINFER_APP_CONTEXT_64K_EXPERIMENT:-0}" \
    --env "MOBIINFER_KV_KEY_ONLY_EXPERIMENT=${MOBIINFER_KV_KEY_ONLY_EXPERIMENT:-0}" \
    --env "MOBIINFER_KV_TRACE_EXPERIMENT=${MOBIINFER_KV_TRACE_EXPERIMENT:-0}" \
    --env "MOBIINFER_KV_COMPACT_EXPERIMENT=${MOBIINFER_KV_COMPACT_EXPERIMENT:-0}" \
    --env "MOBIINFER_KV_QUANT_EXPERIMENT=${MOBIINFER_KV_QUANT_EXPERIMENT:-0}" \
    --env "MOBIINFER_KV_Q4_HTP_EXPERIMENT=${MOBIINFER_KV_Q4_HTP_EXPERIMENT:-0}" \
    --mount "type=bind,src=$(docker_path "$source_dir"),dst=/upstream,readonly" \
    --mount "type=bind,src=$(docker_path "$inputs"),dst=/inputs,readonly" \
    --mount "type=bind,src=$(docker_path "$staging/libs"),dst=/output" \
    "${dependency[@]}" "$image" bash /inputs/build-in-container.sh "$archive" "${MOBIINFER_BUILD_JOBS:-8}"

if [[ -e $output ]]; then
    mv -T -- "$output" "$staging/previous"
fi
if ! mv -T -- "$staging/libs" "$output"; then
    if [[ -e $staging/previous ]]; then
        mv -T -- "$staging/previous" "$output" || trap - EXIT
    fi
    exit 1
fi
printf 'MobiInfer Qwen4 libraries staged at %s\n' "$(docker_path "$output")"
