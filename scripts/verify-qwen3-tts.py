#!/usr/bin/env python3
"""Audit the private Qwen3-TTS JNI library in a built arm64 APK."""
import argparse
import hashlib
import json
import struct
import zipfile
from pathlib import Path


def verify(apk: Path) -> dict:
    with zipfile.ZipFile(apk) as archive:
        assert not any(name.endswith('.gguf') for name in archive.namelist()), 'Model weights must stay on demand'
        data = archive.read('lib/arm64-v8a/libaih_qwen3_tts.so')
        assert data[:6] == b'\x7fELF\x02\x01', 'Expected little-endian ELF64'
        assert struct.unpack_from('<H', data, 18)[0] == 183, 'Expected arm64'
        program_offset = struct.unpack_from('<Q', data, 32)[0]
        program_size, program_count = struct.unpack_from('<HH', data, 54)
        alignments = [struct.unpack_from('<Q', data, program_offset + i * program_size + 48)[0]
                      for i in range(program_count)
                      if struct.unpack_from('<I', data, program_offset + i * program_size)[0] == 1]
        assert alignments and min(alignments) >= 16384, 'TTS ELF must support 16 KiB pages'
        section_offset = struct.unpack_from('<Q', data, 40)[0]
        section_size, section_count = struct.unpack_from('<HH', data, 58)
        sections = [struct.unpack_from('<IIQQQQIIQQ', data, section_offset + i * section_size)
                    for i in range(section_count)]
        exports, needed = [], []
        for section in sections:
            if section[1] not in (6, 11):
                continue
            strings = sections[section[6]]
            names = data[strings[4]:strings[4] + strings[5]]
            for position in range(section[4], section[4] + section[5], section[9]):
                if section[1] == 11:
                    name, info, visibility, index, _, _ = struct.unpack_from('<IBBHQQ', data, position)
                    if name and index and info >> 4 in (1, 2) and visibility & 3 in (0, 3):
                        exports.append(names[name:].split(b'\0')[0].decode())
                else:
                    tag, value = struct.unpack_from('<qQ', data, position)
                    if tag == 1:
                        needed.append(names[value:].split(b'\0')[0].decode())
        expected = {'Java_dev_aiharness_device_Qwen3TtsNative_' + name
                    for name in ('cancel', 'reset', 'synthesize')}
        assert set(exports) == expected, exports
        assert 'libc++_shared.so' not in needed and not any('ggml' in name for name in needed), needed
        for license_name in ('predict-woo', 'ggml'):
            assert archive.getinfo(f'assets/qwen3-tts/LICENSE-{license_name}.txt').file_size > 0
    return {'ok': True, 'arm64': True, 'loadAlignmentAtLeast16KiB': True,
            'exports': sorted(exports), 'needed': sorted(needed), 'weightsBundled': False,
            'nativeSha256': hashlib.sha256(data).hexdigest()}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    print(json.dumps(verify(parser.parse_args().apk), indent=2))
