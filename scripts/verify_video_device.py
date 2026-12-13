"""Run the video acceptance suite on one explicitly selected Android device.

Build :app:assembleSideloadDebug and :app:assembleSideloadDebugAndroidTest first.
The phone must have user-granted Project access and prepared Qwen3 CustomVoice
models. This script never grants permissions, downloads models, or calls cloud TTS.
"""
from pathlib import Path
import argparse
import datetime
import json
import os
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.ruijiewl.furtherharness.debug"
CLASSES = ",".join((
    "dev.aiharness.device.video.VideoPipelineDeviceTest",
    "dev.aiharness.device.video.VideoWorkflowDeviceTest",
    "dev.aiharness.device.video.VideoStudioUiDeviceTest",
    "dev.aiharness.device.video.VideoChatWorkflowDeviceTest",
    "dev.aiharness.device.video.VideoChatControlsDeviceTest",
    "dev.aiharness.feature.chat.ChatMediaPreviewDeviceTest",
))
EXPECTED_PASSES = 8


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Serial from adb devices")
    parser.add_argument("--adb", help="Path to adb; otherwise PATH or Android SDK environment")
    args = parser.parse_args()
    binary = args.adb or shutil.which("adb")
    if not binary:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if sdk:
            binary = str(Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
    if not binary:
        parser.error("Pass --adb or configure Android SDK / PATH")
    adb = [binary, "-s", args.serial]
    for path in (
        "app/build/outputs/apk/sideload/debug/app-sideload-debug.apk",
        "app/build/outputs/apk/androidTest/sideload/debug/app-sideload-debug-androidTest.apk",
    ):
        apk = ROOT / path
        if not apk.is_file():
            parser.error(f"Build the test APKs first: {apk}")
        subprocess.run(adb + ["install", "-r", "-t", str(apk)], check=True, timeout=120)
    subprocess.run(adb + ["shell", "am", "force-stop", PACKAGE], check=True, timeout=15)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    output = ROOT / "build" / f"video-device-{stamp}"
    output.mkdir(parents=True)
    log = output / "instrumentation.log"
    timed_out = False
    try:
        with log.open("wb") as stream:
            result = subprocess.run(adb + [
                "shell", "am", "instrument", "-w", "-r", "-e", "class", CLASSES,
                f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
            ], stdout=stream, stderr=subprocess.STDOUT, timeout=900)
    except subprocess.TimeoutExpired:
        timed_out = True
        result = None
    text = log.read_text(encoding="utf-8", errors="replace")
    pull = subprocess.run(adb + [
        "pull", f"/sdcard/Android/data/{PACKAGE}/files/v190-acceptance",
        str(output / "artifacts"),
    ], check=False, timeout=90)
    codes = [int(n) for n in re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", text, re.M)]
    passed = bool(result and result.returncode == 0 and pull.returncode == 0
                  and codes.count(0) == EXPECTED_PASSES and all(n >= 0 for n in codes)
                  and f"OK ({EXPECTED_PASSES} tests)" in text and not timed_out)
    summary = {"passed": passed, "testsPassed": codes.count(0),
               "failedOrSkipped": sum(n < 0 for n in codes), "timedOut": timed_out,
               "log": str(log), "artifacts": str(output / "artifacts")}
    (output / "result.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    if not passed:
        print(text[-12000:])
        raise SystemExit(1)


if __name__ == "__main__":
    main()
