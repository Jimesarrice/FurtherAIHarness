#!/usr/bin/env bash
exec bash "$(dirname -- "${BASH_SOURCE[0]}")/../engine/mobiinfer/native/build-local.sh" "$@" # Windows checkouts may use CRLF.
