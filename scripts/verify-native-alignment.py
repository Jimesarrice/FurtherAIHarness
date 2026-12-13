"""Verify PT_LOAD alignment of Android AArch64 libraries in an APK or AAB.

Usage: python scripts/verify-native-alignment.py path/to/app.apk
Hexagon DSP ELF32 libraries are reported separately; Android does not load them.
"""
import argparse
import struct
import zipfile


def inspect_elf(data):
    if data[:4] != b"\x7fELF":
        raise ValueError("not an ELF file")
    endian = "<" if data[5] == 1 else ">"
    machine = struct.unpack_from(endian + "H", data, 18)[0]
    if data[4] == 2:
        phoff = struct.unpack_from(endian + "Q", data, 32)[0]
        size, count = struct.unpack_from(endian + "HH", data, 54)
        align_offset, fmt = 48, "Q"
    else:
        phoff = struct.unpack_from(endian + "I", data, 28)[0]
        size, count = struct.unpack_from(endian + "HH", data, 42)
        align_offset, fmt = 28, "I"
    loads = []
    for index in range(count):
        offset = phoff + index * size
        if struct.unpack_from(endian + "I", data, offset)[0] == 1:
            loads.append(struct.unpack_from(endian + fmt, data, offset + align_offset)[0])
    return machine, loads


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive")
    args = parser.parse_args()
    checked = dsp = 0
    failures = []
    with zipfile.ZipFile(args.archive) as archive:
        for name in archive.namelist():
            if "/arm64-v8a/" not in name or not name.endswith(".so"):
                continue
            machine, loads = inspect_elf(archive.read(name))
            if machine == 164:
                dsp += 1
                print(f"DSP {name}")
                continue
            if machine != 183:
                failures.append(f"{name}: unexpected machine {machine}")
                continue
            checked += 1
            ok = bool(loads) and all(value >= 16384 for value in loads)
            print(f"{'PASS' if ok else 'FAIL'} {name}: {','.join(hex(value) for value in loads)}")
            if not ok:
                failures.append(name)
    if checked == 0:
        failures.append("No AArch64 libraries found")
    print(f"AArch64={checked}; Hexagon DSP={dsp}; failures={len(failures)}")
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
