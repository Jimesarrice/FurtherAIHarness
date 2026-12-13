# Original toolchain preparation recipes

These files are preserved from the exact 1.0.1 corresponding-source release. They originally run from `build/` and use the root `build/toolchain-d` work area. For the original workflow, copy the recipes into the ignored root `build/` directory and run them from the repository root; inspect the configured SDK/NDK paths first. `selected-packages.json` and upstream source archives are in the private corresponding-source ZIP.

For a checkout matching released binaries, use `../restore-apk-toolchain-release.py` with the pinned APK instead. For the Android11 fix only, use `../build-apk-toolchain-compat.py`. Full upstream/runtime regeneration must be followed by that compatibility rebuild to retain the 1.0.1 manifest inventory.
