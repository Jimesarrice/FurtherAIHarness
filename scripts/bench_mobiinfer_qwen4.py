"""Run the APK's MobiInfer benchmark in a dedicated Android shell process."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import zipfile


LIBRARIES = (
    "libc++_shared.so", "libggml-base.so", "libggml-cpu.so", "libggml-hexagon.so",
    "libggml-htp-v81.so", "libggml.so", "libllama-common.so", "libllama.so",
    "libmobiinfer.so", "libmtmd.so", "libomni.so", "libomp.so",
)
DENSE = "qwen4-les-hexagon.gguf"
DRAFT = "Qwen4-35B-A3B-Dflash2-Q4_0.gguf"
DRAFT_SHA256 = "d3996833a50296515e98b41d0172da75cb0aeb71ad769df7f14fb0a4d09e5073"
EXPERT_MANIFEST_SHA256 = "e41abfb3c50fdf45eb394b52417fcfcd7144756aed28b46634fc9f25aed06bea"
BENCH_CLASS = "dev.aiharness.debug.MobiInferQwen4Benchmark"
PROMPTS = (
    (84, "Write a complete C++ program for binary search on a sorted vector of integers. Include the headers, "
         "the search function, and a main function that demonstrates a successful and an unsuccessful search. "
         "Use standard C++ and explain the running time after the code."),
    (77, "Explain how a compiler turns a simple loop into machine code, including parsing, optimization and "
         "register allocation. Use one example and show the steps in order so that a new student can follow "
         "the whole process with ease."),
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb", help="Path to adb, or adb on PATH")
    parser.add_argument("--serial", required=True, help="Device serial from adb devices")
    parser.add_argument("--apk", required=True, type=Path, help="Opt-in sideload debug APK")
    parser.add_argument("--models", required=True, help="Device directory with models/ and experts-htp-tiled/")
    parser.add_argument("--out", required=True, type=Path, help="New local output directory")
    args = parser.parse_args()
    if not re.fullmatch(r"/data/local/tmp(?:/[A-Za-z0-9_.-]+)+", args.models) or any(
        part in (".", "..") for part in args.models.split("/")
    ):
        parser.error("--models must be an absolute device path below /data/local/tmp")

    adb = [args.adb, "-s", args.serial]

    def shell(command):
        return subprocess.check_output([*adb, "shell", command], timeout=45, encoding="utf-8").strip()

    def push(source, destination):
        subprocess.run([*adb, "push", str(source), destination], check=True, timeout=120)

    with args.apk.open("rb") as apk_file:
        apk_sha256 = hashlib.file_digest(apk_file, "sha256").hexdigest()
    with tempfile.TemporaryDirectory() as extraction, zipfile.ZipFile(args.apk) as apk:
        libraries = Path(extraction)
        library_hashes = {}
        for name in LIBRARIES:
            try:
                data = apk.read(f"assets/mobiinfer/lib/arm64-v8a/{name}")
            except KeyError:
                parser.error("APK has no complete MobiInfer asset bundle. Build with -Paih.mobiinfer.labApk.")
            (libraries / name).write_bytes(data)
            library_hashes[name] = hashlib.sha256(data).hexdigest()

        settings = shell("getprop | toybox grep -F '[debug.mobiinfer.' || true")
        if any(not line.endswith(": []") for line in settings.splitlines()):
            raise RuntimeError(f"Device-wide debug properties override the benchmark profile:\n{settings}")
        models = args.models
        for relative, expected in (
            (f"models/{DRAFT}", DRAFT_SHA256),
            ("experts-htp-tiled/manifest.json", EXPERT_MANIFEST_SHA256),
        ):
            actual = shell(f"sha256sum {shlex.quote(f'{models}/{relative}')}").split()[0]
            if actual != expected:
                raise RuntimeError(f"Unexpected hash for {relative}: {actual}")
        layout = shell(
            f"stat -Lc %s {models}/models/{DENSE} && "
            f"ls {models}/experts-htp-tiled/layer_*.bin | wc -l"
        ).split()
        if layout != ["13089000096", "40"]:
            raise RuntimeError(f"Expected the Q2_K LES GGUF and 40 tiled expert layers, got {layout}")

        args.out.mkdir(parents=True, exist_ok=False)
        manifest = {
            "apk_sha256": apk_sha256,
            "library_sha256": library_hashes,
            "device": shell("getprop ro.product.device"),
            "soc": shell("getprop ro.soc.model"),
            "battery_before": shell("dumpsys battery"),
            "models": models,
            "draft_sha256": DRAFT_SHA256,
            "expert_manifest_sha256": EXPERT_MANIFEST_SHA256,
        }
        (args.out / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")

        root = shell("mktemp -d /data/local/tmp/aih-mobiinfer-XXXXXX")
        if not re.fullmatch(r"/data/local/tmp/aih-mobiinfer-[A-Za-z0-9]+", root):
            raise RuntimeError(f"Unexpected temporary device directory: {root}")
        try:
            shell(f"mkdir -p {root}/native {root}/qwen4/models && "
                  f"ln -s {models}/experts-htp-tiled {root}/qwen4/experts-htp-tiled && "
                  f"ln -s {models}/models/{DENSE} {models}/models/{DRAFT} {root}/qwen4/models/")
            push(args.apk, f"{root}/harness.apk")
            push(f"{libraries}/.", f"{root}/native/")
            shell(f"chmod 444 {root}/harness.apk")
            for tokens, prompt in PROMPTS:
                launch = (f"echo bench_pid=$$; exec app_process -Djava.library.path={root}/native "
                          f"/system/bin {BENCH_CLASS} {root} {shlex.quote(prompt)} 2")
                command = (f"LD_LIBRARY_PATH={root}/native CLASSPATH={root}/harness.apk "
                           f"timeout -k 5 180 sh -c {shlex.quote(launch)}")
                log = args.out / f"prompt-{tokens}.log"
                with log.open("wb") as output:
                    result = subprocess.run([*adb, "shell", command], stdout=output,
                                            stderr=subprocess.STDOUT, timeout=200)
                data = log.read_text(encoding="utf-8", errors="replace")
                pid = re.search(r"^bench_pid=(\d+)$", data, re.M)
                device_log = shell(f"logcat -d --pid={pid[1]} -s minicpm-v:I") if pid else ""
                (args.out / f"prompt-{tokens}.device.log").write_text(device_log, encoding="utf-8")
                runs = re.findall(fr"^run=[12] prompt_tokens={tokens} .*decode_tokens=128 .*$", data, re.M)
                markers = (
                    "OpenMP wait: KMP_BLOCKTIME=200", "HTP sessions: 1",
                    "expert configuration: cache=144 prefetch=0",
                )
                if (result.returncode or len(runs) != 2 or "backend=NPU_HEXAGON" not in data
                        or "pack_layers=40/40" not in data + device_log
                        or "n_max=5," not in data + device_log
                        or any(mark not in device_log for mark in markers)):
                    raise RuntimeError(f"Unexpected benchmark result, see {log} and the device log")
                print(*runs, sep="\n", flush=True)
            subprocess.run([*adb, "pull", f"{root}/qwen4/models/benchmark.jsonl", str(args.out / "engine.jsonl")],
                           check=True, timeout=45)
            manifest["battery_after"] = shell("dumpsys battery")
            (args.out / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        finally:
            shell(f"rm -rf {root}")


if __name__ == "__main__":
    main()
