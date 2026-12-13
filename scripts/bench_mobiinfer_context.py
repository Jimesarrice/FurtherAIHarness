#!/usr/bin/env python3
"""Measure Qwen4 context on Android using the same model, runtime settings and prompts across variants."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
LIB_PREFIX = 'assets/mobiinfer/lib/arm64-v8a/'
DENSE = 'qwen4-les-hexagon.gguf'
DRAFT = 'Qwen4-35B-A3B-Dflash2-Q4_0.gguf'
MAIN = 'dev.aiharness.bench.ContextBench'
QUESTION = 'What are the current release phrases for Alder Lock, Finch Pier, and Otter Gate, in that order? Use the release notes in the archive. Reply with only the three exact phrases, separated by |.'
LOCATIONS = ('Alder Lock', 'Finch Pier', 'Otter Gate')
PHRASES = (
    ('copper kite', 'marble fern', 'velvet lantern'),
    ('silver bell', 'amber spoon', 'paper crane'),
    ('bronze leaf', 'granite wheel', 'linen rope'),
    ('pearl drum', 'maple crown', 'glass bird'),
    ('tin bridge', 'cedar bench', 'wool sail'),
)
FILLER = ' The crew checked the water level and left the daily report in the office.'
SHORT = {
    'short-a': 'Write a complete C++ program for binary search on a sorted vector of integers. Include the headers, the search function, and a main function that demonstrates a successful and an unsuccessful search. Use standard C++ and explain the running time after the code.',
    'short-b': 'Explain how a compiler turns a simple loop into machine code, including parsing, optimization and register allocation. Use one example and show the steps in order so that a new student can follow the whole process with ease.',
}


def sha(path):
    with path.open('rb') as handle:
        return hashlib.file_digest(handle, 'sha256').hexdigest()


def fixture(case, seed, distractors=False):
    if case in SHORT:
        return SHORT[case], 128, None
    phrases = PHRASES[seed]
    repeats = (int(case) - 256 - 164) // 15
    if repeats < 12:
        raise ValueError('Long fixtures require at least 1K input tokens')
    if distractors:
        repeats -= 6
    parts = ['Archive of the harbor maintenance office.\n']
    previous = 0
    for percent, location, phrase in zip((4, 47, 87), LOCATIONS, phrases):
        cut = repeats * percent // 100
        needle = f'Release note for {location}: the current release phrase is {phrase}.'
        parts.extend((FILLER * (cut - previous), '\n', needle, '\n'))
        previous = cut
    if distractors:
        old_phrases = PHRASES[(seed + 1) % len(PHRASES)]
        for location, phrase in zip(LOCATIONS, old_phrases):
            parts.append(f'Expired note for {location}: the old release phrase was {phrase}. It is no longer valid.\n')
    parts.extend((FILLER * (repeats - previous), '\nEnd of archive.\n---ARCHIVE-END---\n', QUESTION))
    return ''.join(parts), 24, '|'.join(phrases)


def compile_dex(sdk, work):
    android = sdk / 'platforms/android-36/android.jar'
    classes = work / 'classes'
    classes.mkdir()
    subprocess.run(['javac', '--release', '8', '-classpath', str(android), '-d', str(classes),
                    str(ROOT / 'engine/mobiinfer/bench/ContextBench.java'),
                    str(ROOT / 'app/src/main/java/com/mobiinfer/demo/LlamaEngine.java')], check=True)
    d8 = sdk / ('build-tools/36.0.0/d8.bat' if os.name == 'nt' else 'build-tools/36.0.0/d8')
    subprocess.run([str(d8), '--lib', str(android), '--min-api', '29', '--output', str(work),
                    *map(str, classes.rglob('*.class'))], check=True)
    return work / 'classes.dex'


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--adb', default='adb')
    p.add_argument('--serial', required=True)
    p.add_argument('--sdk', type=Path, required=True)
    source = p.add_mutually_exclusive_group(required=True)
    source.add_argument('--apk', type=Path)
    source.add_argument('--native', type=Path)
    p.add_argument('--models', required=True)
    p.add_argument('--out', required=True, type=Path)
    p.add_argument('--source-revision', help='Upstream commit for the supplied native libraries, recorded in the manifest')
    p.add_argument('--budget', type=int, default=8000)
    p.add_argument('--slots', type=int, default=96)
    p.add_argument('--prefetch', type=int, default=8)
    p.add_argument('--ubatch', type=int, default=256)
    p.add_argument('--batch', type=int, default=512)
    p.add_argument('--draft', action='store_true')
    p.add_argument('--no-draft-diagnostics', action='store_true',
                   help='Use DFlash2 without per-verification diagnostic output')
    p.add_argument('--main-kv', choices=('f16', 'q8_0', 'q4_0'),
                   help='Use this storage type for both main K and V, preserving the F16 index')
    p.add_argument('--kv-backends', action='store_true',
                   help='Record accelerator placement for the current graph after allocation')
    p.add_argument('--trace', action='store_true',
                   help='Capture bounded sparse diagnostics and token IDs with the trace build')
    p.add_argument('--htp-map-profile', action='store_true',
                   help='Enable diagnostic Hexagon buffer mapping counters')
    p.add_argument('--compact-decode', action='store_true',
                   help='Test the experimental compact attention path for one query')
    p.add_argument('--replay', type=Path,
                   help='Replay generated token IDs from a one-request trace.log and capture raw logits')
    p.add_argument('--processes', type=int, default=1, choices=range(1, 4))
    p.add_argument('--seed', type=int, default=0, choices=range(len(PHRASES)),
                   help='Fixed retrieval fixture variant used for the entire sweep')
    p.add_argument('--distractors', action='store_true',
                   help='Include expired release notes with alternative answers')
    p.add_argument('--timeout', type=int, default=1800)
    p.add_argument('--requests', type=int, default=2, choices=(1, 2),
                   help='Requests per process, including one after fullReset when set to 2')
    p.add_argument('--max-start-temp', type=float, metavar='CELSIUS',
                   help='Wait up to ten minutes for the battery to cool before each process')
    p.add_argument('--kv', choices=('f16', 'k-only', 'paired'), default='f16',
                   help='Paired runs both cache layouts in alternating order using one experimental build')
    p.add_argument('--padded-short', choices=tuple(SHORT),
                   help='Ask the same short question after a synthetic long history, with 128 output tokens')
    p.add_argument('--input-file', type=Path,
                   help='Replace the generated UTF-8 prompt for a single non-initialization case')
    p.add_argument('--output-tokens', type=int,
                   help='Set a generation limit for the supplied input file')
    p.add_argument('--case', nargs=2, action='append', metavar=('WINDOW', 'INPUT'), required=True,
                   help='Input is short-a, short-b, init, or nominal context size such as 32768')
    cfg = p.parse_args()
    if (cfg.kv != 'f16' or cfg.trace or cfg.compact_decode or cfg.main_kv or cfg.kv_backends) and not cfg.native:
        p.error('Cache experiments require an experimental native build')
    if cfg.trace and any(window != '4096' or not case.isdecimal() for window, case in cfg.case):
        p.error('Sparse trace requires a long-input fixture with WINDOW=4096')
    replay_ids = []
    if cfg.replay:
        if not cfg.trace or cfg.draft or cfg.requests != 1:
            p.error('Replay requires --trace --requests 1 and no draft')
        replay_trace = cfg.replay.read_text(encoding='utf-8')
        replay_ids = re.findall(r'^Q4KV_TOKEN task=\d+ step=(\d+) id=(\d+)$', replay_trace, re.M)
        if not 1 <= len(replay_ids) <= 128 or [int(step) for step, _ in replay_ids] != list(range(1, len(replay_ids) + 1)):
            p.error('Expected token IDs from exactly one complete request')
    if cfg.input_file and (len(cfg.case) != 1 or cfg.case[0][1] == 'init'):
        p.error('Use an input file with exactly one generation case')
    if cfg.padded_short and (cfg.input_file or any(not case.isdecimal() for _, case in cfg.case)):
        p.error('Padded short prompts require numeric input sizes generated by the runner')
    if cfg.output_tokens is not None and (not cfg.input_file or cfg.output_tokens < 1):
        p.error('Set a positive output limit only with an input file')
    for window, case in cfg.case:
        if not re.fullmatch(r'[1-9][0-9]*', window):
            p.error('WINDOW must be a positive integer')
        if case not in (*SHORT, 'init') and (not re.fullmatch(r'[1-9][0-9]*', case) or not 1024 <= int(case) <= int(window)):
            p.error('INPUT must be a named fixture or a size from 1024 through WINDOW')
    if not re.fullmatch(r'/data/local/tmp(?:/[A-Za-z0-9_-]+)+', cfg.models):
        p.error('Use an absolute model fixture directory below /data/local/tmp')
    adb = [cfg.adb, '-s', cfg.serial]

    def shell(command, timeout=30):
        return subprocess.check_output([*adb, 'shell', command], encoding='utf-8', errors='replace', timeout=timeout).strip()

    def push(source, path):
        subprocess.run([*adb, 'push', str(source), path], check=True, timeout=120, stdout=subprocess.DEVNULL)

    def observe():
        return shell("awk '/MemAvailable:|^Cached:|SwapFree:/{print}' /proc/meminfo; dumpsys battery | toybox grep temperature; dumpsys thermalservice | toybox grep 'Thermal Status' || true")

    def ready_to_start():
        observed = observe()
        if cfg.max_start_temp is None:
            return observed
        deadline = time.monotonic() + 600
        while True:
            temperature = re.search(r'temperature: (-?\d+)', observed)
            if not temperature:
                raise RuntimeError('Battery temperature is unavailable')
            if int(temperature[1]) / 10 <= cfg.max_start_temp:
                return observed
            if time.monotonic() >= deadline:
                raise RuntimeError(f'Battery remained above {cfg.max_start_temp} C after waiting ten minutes')
            time.sleep(15)
            observed = observe()

    def stage(work, remote):
        libs = work / 'native'
        libs.mkdir()
        if cfg.apk:
            with zipfile.ZipFile(cfg.apk) as apk:
                for name in apk.namelist():
                    if name.startswith(LIB_PREFIX) and name.endswith('.so'):
                        (libs / Path(name).name).write_bytes(apk.read(name))
        else:
            for lib in cfg.native.glob('*.so'):
                (libs / lib.name).write_bytes(lib.read_bytes())
        files = sorted(libs.glob('*.so'))
        if len(files) != 12:
            raise RuntimeError(f'Expected 12 native libraries, found {len(files)}')
        settings = {'batch': cfg.batch, 'ubatch': cfg.ubatch, 'cache_slots': cfg.slots,
                    'prefetch': cfg.prefetch, 'prefill_banks': 1, 'layer_windows': '',
                    'draft_n_max': 5, 'eager_mmproj': False}
        if cfg.draft:
            settings.update(draft=DRAFT, speculative_type='dflash')
        config = work / 'runtime.json'
        config.write_text(json.dumps(settings), encoding='utf-8')
        device = shell('getprop ro.product.device; getprop ro.soc.model')
        if device != 'myron\nSM8850':
            raise RuntimeError(f'Unexpected device: {device!r}')
        props = shell("getprop | toybox grep -F '[debug.mobiinfer.' || true")
        if any(not line.endswith(': []') for line in props.splitlines()):
            raise RuntimeError('Device properties override the supplied benchmark profile')
        manifest = {'native_sha256': {path.name: sha(path) for path in files},
                    'apk_sha256': sha(cfg.apk) if cfg.apk else None,
                    'model_manifest': shell(f'sha256sum {cfg.models}/experts-htp-tiled/manifest.json'),
                    'dense_bytes': shell(f'stat -Lc %s {cfg.models}/models/{DENSE}'),
                    'draft_manifest': shell(f'sha256sum {cfg.models}/models/{DRAFT}') if cfg.draft else None,
                    'device': device.splitlines(), 'android': shell('getprop ro.build.version.release'),
                    'model_directory': cfg.models,
                    'memory': shell("awk '/^MemTotal:/{print}' /proc/meminfo"),
                    'storage': shell(f'df -k {cfg.models}'),
                    'settings': settings, 'budget_mb': cfg.budget, 'kv': cfg.kv, 'start': observe(),
                    'main_kv': cfg.main_kv, 'kv_backends': cfg.kv_backends,
                    'draft_diagnostics': cfg.draft and not cfg.no_draft_diagnostics,
                    'requests': cfg.requests, 'processes': cfg.processes, 'cases': cfg.case, 'fixture_seed': cfg.seed,
                    'fixture_distractors': cfg.distractors,
                    'max_start_temp_c': cfg.max_start_temp, 'trace': cfg.trace,
                    'htp_map_profile': cfg.htp_map_profile, 'compact_decode': cfg.compact_decode,
                    'replay_trace_sha256': sha(cfg.replay) if cfg.replay else None,
                    'input_file': str(cfg.input_file) if cfg.input_file else None,
                    'padded_short': cfg.padded_short,
                    'output_limit': cfg.output_tokens,
                    'source_revision': cfg.source_revision}
        (cfg.out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
        shell(f'mkdir {remote}/native {remote}/models && ln -s {cfg.models}/models/{DENSE} {remote}/models/{DENSE}')
        if cfg.draft:
            shell(f'ln -s {cfg.models}/models/{DRAFT} {remote}/models/{DRAFT}')
        push(compile_dex(cfg.sdk, work), f'{remote}/bench.dex')
        for path in files:
            push(path, f'{remote}/native/{path.name}')
        push(config, f'{remote}/models/runtime.json')
        if replay_ids:
            replay_path = work / 'replay.txt'
            replay_path.write_text('\n'.join(token for _, token in replay_ids) + '\n', encoding='ascii')
            push(replay_path, f'{remote}/replay.txt')
        shell(f'chmod 444 {remote}/bench.dex')

    def measure(remote, context, case, repetition, mode):
        group = cfg.out / mode if cfg.kv == 'paired' else cfg.out
        out = group / f'ctx{context}-{case}-p{repetition}'
        out.mkdir(parents=True)
        text, limit, expected = ('', 0, None) if case == 'init' else fixture(case, cfg.seed, cfg.distractors)
        if cfg.padded_short:
            history, _, _ = text.partition('\n---ARCHIVE-END---\n')
            text = history + '\n---ARCHIVE-END---\n' + SHORT[cfg.padded_short]
            limit, expected = 128, None
        if cfg.input_file:
            text = cfg.input_file.read_text(encoding='utf-8')
            limit = cfg.output_tokens or limit
            expected = None
        input_path = out / 'input.txt'
        input_path.write_bytes(text.encode())
        push(input_path, f'{remote}/input.txt')
        shell(f'rm -f {remote}/models/runtime.log {remote}/models/benchmark.jsonl {remote}/logits.bin')
        launch = f'echo bench_pid=$$; exec app_process -Djava.library.path={remote}/native /system/bin {MAIN} {remote}/native {remote}/models/{DENSE} {cfg.models}/experts-htp-tiled {context} {cfg.budget} {limit} {remote}/input.txt {cfg.requests}'
        if cfg.padded_short:
            launch += ' padded-short'
        draft_trace = ' LLAMA_SPEC_PROBE=1 LLAMA_Q4_RS_ROWS=1' if cfg.draft and not cfg.no_draft_diagnostics else ''
        main_kv = f' MOBIINFER_QWEN4_MAIN_KV={cfg.main_kv}' if cfg.main_kv else ''
        kv_backends = ' MOBIINFER_QWEN4_KV_BACKENDS=1' if cfg.kv_backends else ''
        sparse_trace = ' LLAMA_Q4_KV_SPARSE_TRACE=1 MOBIINFER_QWEN4_KV_TOKEN_TRACE=1' if cfg.trace else ''
        htp_profile = ' LLAMA_MOE_RESIZE_PROFILE=1' if cfg.htp_map_profile else ''
        compact = ' MOBIINFER_QWEN4_COMPACT_DECODE=1' if cfg.compact_decode else ''
        replay = f' MOBIINFER_QWEN4_KV_REPLAY_IDS={remote}/replay.txt MOBIINFER_QWEN4_KV_LOGITS={remote}/logits.bin' if replay_ids else ''
        command = (f'LD_LIBRARY_PATH={remote}/native CLASSPATH={remote}/bench.dex MOBIINFER_QWEN4_KV={mode}'
                   f'{draft_trace}{main_kv}{kv_backends}{sparse_trace}{htp_profile}{compact}{replay}'
                   f' timeout -k 5 {cfg.timeout} sh -c {shlex.quote(launch)}')
        print(f'prepare mode={mode} ctx={context} input={case} process={repetition}', flush=True)
        before = ready_to_start()
        start = time.monotonic()
        print(f'start mode={mode} ctx={context} input={case} process={repetition}', flush=True)
        log_filter = '-s minicpm-v:I libc:F DEBUG:F'
        startup_log = None
        with (out / 'stdout.log').open('wb') as log, (out / 'memory.log').open('w', encoding='utf-8') as mem:
            with subprocess.Popen([*adb, 'shell', command], stdout=log, stderr=subprocess.STDOUT) as process:
                while process.poll() is None:
                    age = time.monotonic() - start
                    if age > cfg.timeout + 20:
                        process.kill()
                        break
                    with (out / 'stdout.log').open('rb') as captured:
                        console = captured.read(512).decode(errors='replace')
                    pid = re.search(r'^bench_pid=(\d+)\r?$', console, re.M)
                    if pid:
                        try:
                            memory = shell(
                                f"awk '/^VmRSS:|^VmHWM:|^VmSwap:/{{print}}' /proc/{pid[1]}/status 2>/dev/null; "
                                f"awk '/^Pss:/{{print}}' /proc/{pid[1]}/smaps_rollup 2>/dev/null; "
                                f"awk '/^rchar:|^read_bytes:|^write_bytes:/{{print}}' /proc/{pid[1]}/io 2>/dev/null; "
                                "awk '/MemAvailable:|^Cached:|SwapFree:/{print}' /proc/meminfo",
                                timeout=5,
                            )
                            mem.write(f'{age:.1f} ' + memory.replace('\n', '; ') + '\n')
                            mem.flush()
                            if startup_log is None and age >= 10:
                                startup_log = shell(f'logcat -d --pid={pid[1]} {log_filter}', timeout=5)
                                (out / 'startup.log').write_text(startup_log, encoding='utf-8')
                        except (subprocess.SubprocessError, OSError):
                            pass
                    try:
                        process.wait(timeout=5 if pid else 0.5)
                    except subprocess.TimeoutExpired:
                        pass
                rc = process.wait()
        console = (out / 'stdout.log').read_text(encoding='utf-8', errors='replace')
        pid = re.search(r'^bench_pid=(\d+)$', console, re.M)
        capture_errors = []
        device_log = ''
        if pid:
            try:
                device_log = shell(f'logcat -d --pid={pid[1]} {log_filter}')
            except (subprocess.SubprocessError, OSError) as error:
                capture_errors.append(f'logcat: {error}')
        if device_log:
            (out / 'device.log').write_text(device_log, encoding='utf-8')
        slot = re.search(r'new slot, n_ctx = (\d+)', console)
        actual_context = int(slot[1]) if slot else None
        index = re.search(r'creating indexer KV cache[^\n]*?(?:key_only = ([01]))?\s*\n[^\n]*KV buffer size[^\n]*\n[^\n]*V \([^)]*\):\s*([\d.]+) MiB',
                          (startup_log or '') + '\n' + device_log)
        layout_verified = bool(index and (index[1] == '1') == (mode == 'k-only'))
        index_value_mib = float(index[2]) if index else None
        mode_verified = layout_verified and (index_value_mib == 0) == (mode == 'k-only')
        main_cache = re.search(r'KV buffer size[^\n]*\n[^\n]* K \((\w+)\):\s*([\d.]+) MiB, V \((\w+)\):\s*([\d.]+) MiB',
                               startup_log or device_log)
        main_cache_summary = (dict(k_type=main_cache[1], k_mib=float(main_cache[2]),
                                   v_type=main_cache[3], v_mib=float(main_cache[4])) if main_cache else None)
        main_verified = (None if not cfg.main_kv else bool(main_cache and main_cache[1] == cfg.main_kv
                         and main_cache[3] == cfg.main_kv and float(main_cache[2]) > 0 and float(main_cache[4]) > 0))
        backend_rows = sorted(set(re.findall(r'Q4KVBACKEND [^\n]+', device_log or startup_log or '')))
        backends_verified = None
        if cfg.kv_backends and case != 'init':
            placement = [dict(re.findall(r'(\w+)=(\w+)', row)) for row in backend_rows]
            backends_verified = bool(placement) and all(
                row['fa_htp'] == '10' and row['fa_other'] == '0' and row['set_other'] == '0'
                and (not cfg.main_kv or row['type'] == cfg.main_kv)
                and (row['type'] == 'f16' or row['set_htp'] == '20')
                for row in placement
            )
        for name in ('runtime.log', 'benchmark.jsonl'):
            try:
                pull = subprocess.run([*adb, 'pull', f'{remote}/models/{name}', str(out / name)], timeout=60, capture_output=True)
                if pull.returncode and (case != 'init' or name != 'benchmark.jsonl'):
                    capture_errors.append(pull.stderr.decode('utf-8', errors='replace').strip())
            except (subprocess.SubprocessError, OSError) as error:
                capture_errors.append(f'{name}: {error}')
        lines = re.findall(r'^result=.+$', console, re.M)
        answers = re.findall(r'^response=(.*)$', console, re.M)
        prompt_counts = [int(n) for n in re.findall(r'^result=\d+ prompt_n=(\d+)', console, re.M)]
        near_target = None
        if case.isdecimal():
            near_target = all(int(case) - 512 <= n < context for n in prompt_counts) and len(prompt_counts) == cfg.requests
        native_records = out / 'benchmark.jsonl'
        cached_counts = [json.loads(row)['timings']['cache_n'] for row in native_records.read_text(encoding='utf-8').splitlines()] if native_records.exists() else []
        timings = [json.loads(line) for line in re.findall(r'^decode_call_ms=(.*)$', console, re.M)]
        drafts = [(int(total), int(accepted)) for total, accepted in re.findall(r'^\[spec\] draft=(\d+) acc=(\d+)$', console, re.M)]
        sparse_rows = re.findall(r'Q4KVSPARSE phase=[^\n]+', device_log or startup_log or '')
        replay_rows = re.findall(r'^Q4KV_REPLAY step=(\d+) sample=(\d+) forced=(\d+) vocab=(\d+)$', console, re.M)
        replay_verified = None
        if replay_ids:
            logits = out / 'logits.bin'
            captured = subprocess.run([*adb, 'pull', f'{remote}/logits.bin', str(logits)], timeout=60, capture_output=True)
            replay_verified = ([(step, forced) for step, _, forced, _ in replay_rows] == replay_ids
                               and captured.returncode == 0 and logits.stat().st_size == 4 * sum(int(row[3]) for row in replay_rows))
        if cfg.trace:
            attention_rows = re.findall(r'Q4KVATTN phase=[^\n]+', device_log or startup_log or '')
            trace_records = sparse_rows + attention_rows + re.findall(r'^Q4KV_(?:PROMPT|TOKEN|REPLAY) .+$', console, re.M)
            (out / 'trace.log').write_text('\n'.join(trace_records) + '\n', encoding='utf-8')
        score = [all(word in answer.lower() for word in expected.split('|')) for answer in answers] if expected else None
        exact = [re.sub(r'\s*\|\s*', '|', answer.strip().casefold()) == expected for answer in answers] if expected else None
        after = None
        try:
            after = observe()
        except (subprocess.SubprocessError, OSError) as error:
            capture_errors.append(f'post-run device observations: {error}')
        summary = {'returncode': rc, 'wall_s': round(time.monotonic() - start, 2), 'init': 'load_prepare_ms=' in console,
                   'actual_context': actual_context, 'mode_verified': mode_verified, 'index_value_mib': index_value_mib,
                   'main_cache': main_cache_summary, 'main_cache_verified': main_verified, 'kv_backends': backend_rows,
                   'kv_backends_verified': backends_verified,
                   'cached_prompt_tokens': cached_counts, 'near_target': near_target, 'replay_verified': replay_verified,
                   'draft_batches': len(drafts), 'partial_draft_batches': sum(0 < accepted < total for total, accepted in drafts),
                   'input_sha256': sha(input_path), 'results': lines, 'answers': answers, 'decode_call_ms': timings,
                   'retrieved_all': score, 'exact_answer': exact, 'expected': expected,
                   'before': before, 'after': after, 'capture_errors': capture_errors}
        (out / 'result.json').write_text(json.dumps(summary, indent=2) + '\n', encoding='utf-8')
        print(json.dumps({'mode': mode, 'context': context, 'input': case, 'process': repetition,
                          **{key: value for key, value in summary.items() if key != 'decode_call_ms'}}), flush=True)
        return (rc == 0 and summary['init'] and actual_context == context and mode_verified and main_verified is not False
                and backends_verified is not False and replay_verified is not False
                and (case == 'init' or (len(lines) == cfg.requests and near_target is not False)))

    cfg.out.mkdir(parents=True, exist_ok=False)
    remote = shell('mktemp -d /data/local/tmp/aih-qwen4-kv-XXXXXXXX')
    if not re.fullmatch(r'/data/local/tmp/aih-qwen4-kv-[A-Za-z0-9]+', remote):
        raise RuntimeError('Invalid device work directory')
    successful = True
    try:
        with tempfile.TemporaryDirectory() as folder:
            stage(Path(folder), remote)
            for context, case in cfg.case:
                for repetition in range(1, cfg.processes + 1):
                    modes = ('f16', 'k-only') if cfg.kv == 'paired' else (cfg.kv,)
                    if repetition % 2 == 0:
                        modes = modes[::-1]
                    for mode in modes:
                        if not measure(remote, int(context), case, repetition, mode):
                            successful = False
                    if not successful:
                        break
                if not successful:
                    break
    finally:
        shell(f'rm -rf -- {remote}')
    if not successful:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
