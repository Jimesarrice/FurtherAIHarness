#!/usr/bin/env python3
"""Verify the integrated APK without installing it. Standard-library Python only."""
import argparse
import hashlib
import json
import struct
import zipfile
from pathlib import Path


def verify(apk: Path, baseline: Path | None = None) -> dict:
    with zipfile.ZipFile(apk) as archive:
        assert archive.testzip() is None, "APK ZIP corruption"
        manifest = json.loads(archive.read("assets/embedded-toolchain/toolchain-manifest.json"))
        assert manifest["deployment"] == "embedded" and manifest["version"] == "1.0.1-integrated.1"
        records = manifest["native"]
        assert len(records) == 151 and len({row["file"] for row in records}) == 151
        private_cxx = archive.read("lib/arm64-v8a/libaih_tcxx.so")
        host_cxx = archive.read("lib/arm64-v8a/libc++_shared.so")
        assert private_cxx != host_cxx, "Distinct host/toolchain C++ builds must be retained"
        for row in records:
            content = archive.read("lib/arm64-v8a/" + row["file"])
            assert len(content) == row["bytes"] and hashlib.sha256(content).hexdigest() == row["sha256"], row["file"]
            assert content[:4] == b"\x7fELF" and content[4] == 2 and struct.unpack_from("<H", content, 18)[0] == 183
            assert b"libc++_shared.so\0" not in content, row["file"] + " references host C++"
            offset = struct.unpack_from("<Q", content, 32)[0]
            size, count = struct.unpack_from("<HH", content, 54)
            alignments = [struct.unpack_from("<Q", content, offset + i * size + 48)[0] for i in range(count) if struct.unpack_from("<I", content, offset + i * size)[0] == 1]
            assert alignments and min(alignments) >= 16384, row["file"]
        assert len(archive.read("assets/embedded-toolchain/runtime/lib/modules")) == 130167368
        for name in ["android.jar", "d8.jar", "apksigner.jar", "aih-build-support.jar"]:
            assert archive.getinfo("assets/embedded-toolchain/tools/" + name).file_size > 0
        native = [name for name in archive.namelist() if name.startswith("lib/arm64-v8a/") and name.endswith(".so")]
        tts_name = "lib/arm64-v8a/libaih_qwen3_tts.so"
        qwen_tts = tts_name in native
        assert len(native) == 192 + int(qwen_tts), len(native)
        assert not any(name.endswith(".gguf") for name in archive.namelist()), "Model weights must stay on demand"
        if qwen_tts:
            content = archive.read(tts_name)
            assert content[:4] == b"\x7fELF" and struct.unpack_from("<H", content, 18)[0] == 183
            offset = struct.unpack_from("<Q", content, 32)[0]
            size, count = struct.unpack_from("<HH", content, 54)
            alignments = [struct.unpack_from("<Q", content, offset + i * size + 48)[0] for i in range(count) if struct.unpack_from("<I", content, offset + i * size)[0] == 1]
            assert alignments and min(alignments) >= 16384, "Qwen3-TTS must be 16KiB aligned"
        preserved = None
        if baseline:
            with zipfile.ZipFile(baseline) as original:
                names = [name for name in original.namelist() if name.startswith("lib/arm64-v8a/") and name.endswith(".so")]
                assert len(names) in (41, 192)
                for name in names:
                    assert archive.read(name) == original.read(name), "Host file changed: " + name
                preserved = len(names)
    return {"ok": True, "apk": str(apk), "sha256": hashlib.sha256(apk.read_bytes()).hexdigest(), "embedded_native": 151, "total_native": len(native), "qwen3_tts_native": qwen_tts, "model_weights_bundled": False, "preserved_baseline_native": preserved, "jdk_and_tools_bundled": True, "private_cxx": True, "arm64_load_alignment_at_least_16k": True}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--baseline", type=Path, help="Optional original v1.7.6 main APK")
    args = parser.parse_args()
    print(json.dumps(verify(args.apk, args.baseline), indent=2))
