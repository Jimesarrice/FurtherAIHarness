#!/usr/bin/env python3
"""Verify the pinned CPU release offline and optionally replace the 13 tracked libraries.

Provenance: Qwen4-Android-Stream/dist/arm64-v8a, configured by build.ps1 and
qwen4.cmake for Release, NDK 27.0.12077973, arm64-v8a, Android 29, 16 KiB
segments, backend modules/CPU variants enabled, Hexagon/OpenMP disabled.
BigMoeOnEdge d4d5c79a0bfe52eca15c2b382c4e27787178b79c had local changes in
CMakeLists.txt, core/CMakeLists.txt and core/src/plan/hardware_probe.cpp;
llama.cpp ac3098770cde1d495befaa7d1066076652190aa2 was clean when inspected.
These commits and input hashes identify the observed source, not a reproducible
binary build. The overlay also contains optional HTP code; nothing from that
backend, no standalone launcher, and no weights are in this import.

Existing engine/bmoe/src/main/assets/bmoe notices are retained byte for byte
(Apache-2.0 for BigMoeOnEdge, MIT for llama.cpp; see THIRD_PARTY_LICENSES.txt).
The supplied notices are checked after newline normalization. The C++ runtime
is checked against the pinned installed APK, not copied into the BMoE module.
Run offline with --bundle <dist/arm64-v8a> --ndk <NDK root> --installed-apk
<pinned prior QA APK>. Verify first; pass --promote only for the full set.
"""
import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REL = Path('engine/bmoe/src/main/jniLibs/arm64-v8a')
SERVER = 'libbmoe-server.so'
CXX = 'libc++_shared.so'
CXX_SHA = '92ee8da641b969254cc8723f64aa115d36c8ffa87115e38bc9cb89e3eefee839'
INSTALLED_APK = '8c966ba4ccfe1499641d7cee5540b28cfb21eea955c2a153aecf3687e1c44339'
INSTALLED_SERVER = '6b9bf8c7bdf31c3a5d31df531bc7d5d44db31cb9877714565af6ae2209d6cf19'
PROVENANCE = {
    'build.ps1': 'cc18a0f1c97986d10f990838cfc1a8d725cfa648df2ce48682387c406d8cd165',
    'qwen4.cmake': '34ebb23d1e127e3302a824407bfa57e2a75be6e569d912a9b9d06cf89df8745c',
    'engine.cpp': '6679cb3c75475622e2261d22e3df5e337387eed7796ba9a214083308f04b312e',
    'model.json': '7e4aeaa2d6cf129fbaf97cd05d4dc9942431b8e187b9a001a0f1aebf55831e54',
    'htp-output.inc': 'a9218e4864c43fd001ea69be3a68a35035ffedccf972568ee4c8f6ab0426ff0b',
    'build-native/CMakeCache.txt': 'fd70f9bea261a7e82f17378410e46084998a30a213636158dad57afd416c3f22',
}
PINS = {
    'libbmoe-ggml-base.so': 'ee7032d927e83cadaeaeef7b92ee5301aa43054e81c0641304aa17579d43f019',
    'libbmoe-ggml.so': 'c0dca5c734d6021b58e1d1f9d22ed404914587dd4bae642a4b203b15070b1ba3',
    'libbmoe-llama-common.so': '587f3f7dd97083919747518a155030ac57cfbad82e80bb16b706b7d9ec464db6',
    'libbmoe-llama.so': '8247578dad4fb6bfa68003e068b3f6ee7c10b90dd53c2b21786fb60ffb877239',
    'libbmoe-mtmd.so': '476379e9f16add067a8c197f0ac201992900571786454473f3d212667e841c43',
    SERVER: '2922437067dce739211aaaeec22a093979488a2991ceaf0390e5852948cfbf30',
    'libggml-cpu-android_armv8.0_1.so': '30d8b5087cac75eefc3c32403c7e9c072b519fce91bdc4eb0975a4de139f8109',
    'libggml-cpu-android_armv8.2_1.so': '1ba07194a0ecf967d6b36bc2fa2bdb973f42a7b35b415b11ad7e761ab318a8cd',
    'libggml-cpu-android_armv8.2_2.so': '7395e45c0a1856e54d397061d159afea3ad24cea10904d999784371be638736d',
    'libggml-cpu-android_armv8.6_1.so': '25bc53abd52314e7bbe60e9b1afec299ce835c805040b4047daa71ca7c215f2e',
    'libggml-cpu-android_armv9.0_1.so': '18619c311e50343f5336edb7a8566caad315708eec8bed548187274e83a60dc6',
    'libggml-cpu-android_armv9.2_1.so': '624aafe110b4726f9cdc34fefbcb31a5a5b1064d848ed51047bc285003c7ce86',
    'libggml-cpu-android_armv9.2_2.so': 'a0b0931fa14273adc92bb4f8fa0f2118c8f2e168322aa11f59c1d93d48f881d9',
}
SYSTEM = {'libc.so', 'libm.so', 'libdl.so', 'libandroid.so'}
LEGACY_FLAGS = ('-m', '--moe-stream', '--no-auto', '--cache-mb', '--dense-weights', '--dense-mapped', '--overlap',
                '--no-think', '--ctx-size', '-ctk', '-ctv', '-t', '--host', '--port', '--data-dir',
                '--models-dir', '--chat-only', '--api-key-file', '--parent-pid')
Q4_FLAGS = ('--io-threads', '--threads', '--ubatch', '--row-stream', '--row-stream-mb')


def require(ok, text):
    if not ok:
        raise RuntimeError(text)


def digest(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def verify(source, ndk, apk, work):
    bin_dir = ndk / 'toolchains/llvm/prebuilt/windows-x86_64/bin'
    sysroot = bin_dir.parent / 'sysroot/usr/lib/aarch64-linux-android/29'

    def llvm(tool, *args):
        return subprocess.check_output([bin_dir / f'llvm-{tool}.exe', *args], text=True, encoding='utf-8', errors='replace')

    require(digest(apk) == INSTALLED_APK, 'Unknown installed APK baseline')
    with zipfile.ZipFile(apk) as z:
        for name in (SERVER, CXX):
            arc = f'lib/arm64-v8a/{name}'
            require(z.namelist().count(arc) == 1, f'Missing or duplicate baseline payload: {arc}')
            (work / name).write_bytes(z.read(arc))
    require(digest(work / SERVER) == INSTALLED_SERVER, 'Wrong legacy server evidence')
    require(digest(work / CXX) == digest(source / CXX) == CXX_SHA, 'Installed/vendor C++ payload differs')
    print(f'Installed server SHA-256: {digest(work / SERVER)}; installed C++ SHA-256: {CXX_SHA}')
    for name, sha in PINS.items():
        require(digest(source / name) == sha, f'Candidate hash mismatch: {name}')
    for name in ('LICENSE-BigMoeOnEdge.txt', 'LICENSE-llama.cpp.txt', 'THIRD_PARTY_LICENSES.txt'):
        path = ROOT / 'engine/bmoe/src/main/assets/bmoe' / name
        require(path.read_text(encoding='utf-8') == (source.parent / name).read_text(encoding='utf-8'),
                f'Supplied license differs: {name}')

    # Match dynamic symbol versions when a consumer names one. Plain imports accept a default export.
    def symbols(path, flag):
        return [line.split()[:2] for line in llvm('nm', '-D', '--format=posix', flag, path).splitlines() if line.strip()]

    def exports(path):
        got = set()
        for name, _ in symbols(path, '--defined-only'):
            if '@@' in name:
                got.add(name.split('@@', 1)[0])
                name = name.replace('@@', '@')
            got.add(name)
        return got

    origin = {**{name: sysroot / name for name in SYSTEM}, CXX: work / CXX,
              **{name: source / name for name in PINS}}
    defined = {name: exports(path) for name, path in origin.items()}
    dependencies = {}
    for name in PINS:
        elf = llvm('readelf', '-h', '-l', '-d', source / name)
        require('AArch64' in elf and re.search(r'Type:\s+DYN ', elf), f'Unexpected ELF ABI: {name}')
        loads = re.findall(r'^\s*LOAD\s+(0x\w+)\s+(0x\w+).*?(0x\w+)\s*$', elf, re.M)
        require(loads and all(int(a, 16) >= 0x4000 and (int(v, 16) - int(o, 16)) % 0x4000 == 0
                              for o, v, a in loads), f'Invalid 16 KiB segments: {name}')
        require(not re.search(r'\((?:RPATH|RUNPATH)\)', elf), f'Unexpected runtime path: {name}')
        require(('/system/bin/linker64' in elf) == (name == SERVER), f'Wrong interpreter: {name}')
        deps = set(re.findall(r'\(NEEDED\).*?\[([^\]]+)\]', elf))
        require(CXX in deps and deps <= (set(origin) - {name, SERVER}), f'Unexpected dependencies: {name}: {deps}')
        dependencies[name] = deps
        if name.startswith('libbmoe-') and name != SERVER:
            require(re.findall(r'\(SONAME\).*?\[([^\]]+)\]', elf) == [name], f'Unexpected SONAME: {name}')
        if name.startswith('libggml-cpu-'):
            require('libbmoe-ggml-base.so' in deps and {'ggml_backend_init', 'ggml_backend_score'} <= defined[name],
                    f'Incorrect private CPU module: {name}')

    cxx_needed = set()
    for name in PINS:
        linked = {name, *dependencies[name]}
        while (expanded := linked.union(*(dependencies.get(lib, set()) for lib in linked))) != linked:
            linked = expanded
        available = set().union(*(defined[lib] for lib in linked))
        undefined = symbols(origin[name], '--undefined-only')
        strong = {symbol for symbol, kind in undefined if kind == 'U'}
        require(strong <= available, f'Unresolved imports in {name}: {sorted(strong - available)}')
        cxx_needed |= {symbol for symbol, _ in undefined} & defined[CXX]

    def has_option(text, flag):
        # Some options are passed to the app's generic parser with the -- stripped.
        return (flag in text or (flag.startswith('--') and flag[2:] in text)
                or any(line.lstrip().startswith(flag + ' ') for line in text))

    legacy = set(llvm('strings', '-n', '2', work / SERVER).splitlines())
    candidate = set(llvm('strings', '-n', '2', source / SERVER).splitlines())
    for flag in LEGACY_FLAGS:
        require(all(has_option(text, flag) for text in (legacy, candidate)), f'Legacy option not found: {flag}')
    for flag in Q4_FLAGS:
        require(has_option(candidate, flag), f'Qwen4 option not found: {flag}')
    require('pinned' in candidate and 'q8_0' in candidate and '/api/info' in candidate,
            'Legacy pinned/KV/READY contract not found')
    require({'qwen35moe', 'qwen4exp'} <= set(llvm('strings', source / 'libbmoe-llama.so').splitlines()),
            'Missing legacy or Qwen4 GGUF architecture')
    require({'AHardwareBuffer_allocate', 'AHardwareBuffer_lock'} <=
            {symbol for symbol, _ in symbols(source / SERVER, '--undefined-only')}, 'Missing Android pinned allocator')
    print(f'PASS: {len(PINS)} ELF files, 7 CPU modules, {len(cxx_needed)} C++ imports, Android 29 private/system closure and launch flags')


def promote(source, work):
    target = ROOT / REL
    expected = {str((REL / name).as_posix()) for name in PINS}
    tracked = set(subprocess.check_output(['git', '-C', ROOT, 'ls-files', '--', REL], text=True).splitlines())
    require(tracked == expected and {p.name for p in target.iterdir()} == PINS.keys(), 'Destination inventory differs')
    for name, sha in PINS.items():
        require(not (target / name).is_symlink(), f'Unexpected link: {name}')
        if digest(target / name) != sha:
            old = subprocess.check_output(['git', '-C', ROOT, 'show', f'HEAD:{(REL / name).as_posix()}'])
            require(digest(target / name) == hashlib.sha256(old).hexdigest(), f'Local changes in {name}')
    current = [name for name, sha in PINS.items() if digest(target / name) == sha]
    require(not current or len(current) == len(PINS), 'Mixed baseline: restore the old set before rerunning')
    if current:
        return
    backup = work / 'backup'
    backup.mkdir()
    for name, sha in PINS.items():
        shutil.copyfile(target / name, backup / name)
        shutil.copyfile(source / name, work / f'new-{name}')
        require(digest(work / f'new-{name}') == sha, f'Input changed: {name}')
    replaced = []
    try:
        for name in PINS:
            (work / f'new-{name}').replace(target / name)
            replaced.append(name)
        require(all(digest(target / name) == sha for name, sha in PINS.items()), 'Installed files differ')
    except BaseException:
        for name in reversed(replaced):
            (backup / name).replace(target / name)
        raise
    print(f'PASS: replaced all {len(replaced)} tracked files; no additional native payload')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--bundle', required=True, type=Path, help='Supplied dist/arm64-v8a directory')
    p.add_argument('--ndk', required=True, type=Path, help='Installed Android NDK 27.0.12077973')
    p.add_argument('--installed-apk', required=True, type=Path, help='Pinned previous installed QA APK')
    p.add_argument('--source-root', type=Path, help='Also check the observed upstream input fingerprints')
    p.add_argument('--promote', action='store_true', help='Replace the entire tracked set after successful validation')
    args = p.parse_args()
    if args.source_root is not None:
        for name, sha in PROVENANCE.items():
            require(digest(args.source_root / name) == sha, f'Provenance hash mismatch: {name}')
    with tempfile.TemporaryDirectory(prefix='qwen4-native-', dir=ROOT / 'build') as tmp:
        work = Path(tmp)
        verify(args.bundle, args.ndk, args.installed_apk, work)
        if args.promote:
            promote(args.bundle, work)


if __name__ == '__main__':
    main()
