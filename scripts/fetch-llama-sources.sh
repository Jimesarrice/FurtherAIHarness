#!/usr/bin/env bash
# 拉取 llama.cpp 双后端源码快照到 third_party/（源码不随仓库分发）。
#
# 后端与来源（09 分册 §7 核实）：
#   official : ggml-org/llama.cpp @ d3178706c44cca43ac5f4c37b60715f9aa254938
#   omni     : tc-mb/llama.cpp-omni @ ios-omni    —— 35B MoE-SSD + LES + DSpark
#              （备用源 OpenBMB/llama.cpp-omni @ main；两分支 include/llama.h 经 diff 一致）
#
# 为什么用 codeload tarball 而不是 git clone：本机 git-over-https 不通，
# 且 fork 全量历史 ~350 MB；tarball 只取一个提交（~42 MB）。
#
# 用法：
#   bash scripts/fetch-llama-sources.sh                 # 两个后端都拉
#   bash scripts/fetch-llama-sources.sh --backend omni  # 只拉 omni
#   bash scripts/fetch-llama-sources.sh --dest /path/to/third_party
#   bash scripts/fetch-llama-sources.sh --force         # 已存在也重拉
#
# 产物：
#   third_party/llama.cpp/          third_party/llama.cpp-omni/
#   third_party/_archives/*.tar.gz  （保留，便于离线重解压与校验）
#   third_party/<name>/AIH_SOURCE.txt（URL / 拉取时间 / tarball SHA256）
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DEST="$PROJECT_ROOT/third_party"
BACKEND="both"
FORCE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --backend) BACKEND="${2:?--backend 需要 official|omni|both}"; shift 2 ;;
    --dest)    DEST="$(cd "$(dirname "${2:?}")" && pwd)/$(basename "${2:?}")"; shift 2 ;;
    --force)   FORCE=1; shift ;;
    -h|--help) grep '^#' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done
case "$BACKEND" in official|omni|both) ;; *) echo "--backend 只能是 official|omni|both" >&2; exit 2 ;; esac

ARCHIVES="$DEST/_archives"
OFFICIAL_REVISION="d3178706c44cca43ac5f4c37b60715f9aa254938"
OFFICIAL_SHA256="71aacc605742967d4c5049b789db69b80fe8dff49ac4d7dc448b58ddcc7cf636"
mkdir -p "$ARCHIVES"

fetch_one() { # fetch_one <目录名> <owner/repo> <ref> [备用 owner/repo] [备用 ref] [SHA-256]
  local name="$1" repo="$2" ref="$3" alt_repo="${4:-}" alt_ref="${5:-}" expected_sha="${6:-}"
  local target="$DEST/$name"
  local tarball="$ARCHIVES/$name.tar.gz"

  if [[ -f "$target/CMakeLists.txt" && $FORCE -eq 0 ]]; then
    echo "[$name] 已存在，跳过（--force 可重拉）：$target"
    return 0
  fi

  local url="https://codeload.github.com/$repo/tar.gz/$ref"
  echo "[$name] 下载 $url"
  if ! curl -fL --retry 3 --retry-delay 3 --connect-timeout 30 -o "$tarball.part" "$url"; then
    rm -f "$tarball.part"
    if [[ -n "$alt_repo" ]]; then
      url="https://codeload.github.com/$alt_repo/tar.gz/$alt_ref"
      echo "[$name] 主源失败，改用备用源 $url"
      curl -fL --retry 3 --retry-delay 3 --connect-timeout 30 -o "$tarball.part" "$url"
    else
      echo "[$name] 下载失败" >&2
      return 1
    fi
  fi
  local sha
  sha="$(sha256sum "$tarball.part" | cut -d' ' -f1)"
  if [[ -n "$expected_sha" && "$sha" != "$expected_sha" ]]; then
    rm -f "$tarball.part"
    echo "[$name] SHA-256 校验失败：$sha" >&2
    return 1
  fi
  mv "$tarball.part" "$tarball"
  echo "[$name] tarball $(stat -c%s "$tarball") B  sha256=$sha"

  rm -rf "$target.tmp"
  mkdir -p "$target.tmp"
  tar -xzf "$tarball" -C "$target.tmp" --strip-components=1
  rm -rf "$target"
  mv "$target.tmp" "$target"

  {
    echo "repo: $repo"
    echo "ref: $ref"
    echo "url: $url"
    echo "fetched_at: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "tarball_sha256: $sha"
    echo "tarball_bytes: $(stat -c%s "$tarball")"
  } > "$target/AIH_SOURCE.txt"

  # 关键文件必须齐（缺任一说明拉错了分支/仓库）
  local required=(CMakeLists.txt include/llama.h ggml/include/ggml.h ggml/include/ggml-backend.h)
  for f in "${required[@]}"; do
    if [[ ! -f "$target/$f" ]]; then
      echo "[$name] 缺少关键文件 $f —— 分支可能不对" >&2
      return 1
    fi
  done
  echo "[$name] 就绪：$target"
}

check_omni_api() {
  local h="$DEST/llama.cpp-omni/include/llama.h"
  [[ -f "$h" ]] || return 0
  local missing=0
  for sym in moe_experts_path moe_slot_bank \
             llama_set_moe_lookahead_prefetch_depth llama_get_moe_lookahead_prefetch_depth \
             llama_moe_park_expert_memory llama_moe_prewarm_experts llama_set_n_expert_used; do
    if ! grep -q "$sym" "$h"; then
      echo "[omni] include/llama.h 缺少符号：$sym" >&2
      missing=1
    fi
  done
  if [[ ! -f "$DEST/llama.cpp-omni/tools/mtmd/mtmd.h" ]]; then
    echo "[omni] 缺少 tools/mtmd/mtmd.h（视觉必需）" >&2
    missing=1
  fi
  if [[ $missing -ne 0 ]]; then
    echo "[omni] API 核对未通过：这份快照不是预期的 LES fork" >&2
    return 1
  fi
  echo "[omni] MoE/LES API 符号核对通过"
}

case "$BACKEND" in
  official) fetch_one llama.cpp ggml-org/llama.cpp "$OFFICIAL_REVISION" '' '' "$OFFICIAL_SHA256" ;;
  omni)     fetch_one llama.cpp-omni tc-mb/llama.cpp-omni refs/heads/ios-omni OpenBMB/llama.cpp-omni refs/heads/main
            check_omni_api ;;
  both)     fetch_one llama.cpp ggml-org/llama.cpp "$OFFICIAL_REVISION" '' '' "$OFFICIAL_SHA256"
            fetch_one llama.cpp-omni tc-mb/llama.cpp-omni refs/heads/ios-omni OpenBMB/llama.cpp-omni refs/heads/main
            check_omni_api ;;
esac

echo "[fetch-llama-sources] 完成。构建：./gradlew :engine:local:externalNativeBuildDebug"
echo "  或手工 cmake -DAIH_LLAMA_BACKEND=omni -DAIH_LLAMA_SRC=$DEST/llama.cpp-omni"