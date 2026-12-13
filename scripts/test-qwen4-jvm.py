#!/usr/bin/env python3
"""Offline, scoped type check and JUnit run using an existing Android SDK and Gradle cache.

The isolated build contributes only dependency JARs, not the BMoE code under test.
Run with Python 3.11+ and fresh output under this checkout's build directory.
"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'dev.aiharness.engine.bmoe'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', required=True, type=Path)
    parser.add_argument('--sdk', required=True, type=Path)
    parser.add_argument('--isolated', required=True, type=Path)
    parser.add_argument('--cache', type=Path, default=Path.home() / '.gradle/caches')
    parser.add_argument('--p1-only', action='store_true', help='Run only Qwen4IntegrationTest')
    parser.add_argument('--other-gguf', action='append', type=Path, default=[])
    parser.add_argument('--legacy-gguf', action='append', type=Path, default=[])
    args = parser.parse_args()
    cache = args.cache / 'modules-2/files-2.1'

    def jar(group, name, version):
        (result,) = (cache / group / name / version).glob(f'*/{name}-{version}.jar')
        return result

    def kotlin(name, version='2.2.21'):
        return jar('org.jetbrains.kotlin', 'kotlin-' + name, version)

    def kotlinx(name, version):
        return jar('org.jetbrains.kotlinx', 'kotlinx-' + name + '-jvm', version)

    stdlib = kotlin('stdlib')
    coroutines = kotlinx('coroutines-core', '1.10.2')
    annotations = jar('org.jetbrains', 'annotations', '23.0.0')
    compiler = [kotlin('compiler-embeddable'), stdlib, kotlin('reflect', '2.2.0'),
                kotlin('script-runtime'), kotlin('daemon-embeddable'), coroutines, annotations]
    hilt = sorted(args.cache.glob('8.14.3/transforms/*/transformed/hilt-android-2.58/jars/classes.jar'))[0]
    dependencies = [stdlib, coroutines, annotations, kotlin('test'),
                    hilt, args.sdk / 'platforms/android-36/android.jar',
                    jar('javax.inject', 'javax.inject', '1'),
                    jar('junit', 'junit', '4.13.2'), jar('org.hamcrest', 'hamcrest-core', '1.3'),
                    jar('com.squareup.okhttp3', 'okhttp', '4.12.0'), jar('com.squareup.okio', 'okio-jvm', '3.6.0'),
                    kotlinx('serialization-core', '1.8.1'), kotlinx('serialization-json', '1.8.1'),
                    args.isolated / 'core/engine-api/build/libs/engine-api.jar',
                    args.isolated / 'engine/cloud/build/libs/cloud.jar']
    bmoe = ROOT / 'engine/bmoe/src'
    tests = ['Qwen4IntegrationTest', 'BmoePlannerTest', 'BmoeLibraryNameTest', 'BmoeProcessOwnershipTest']
    if args.p1_only:
        tests = tests[:1]
    sources = [p for p in (bmoe / 'main').rglob('*.kt') if p.name != 'BmoeServerService.kt']
    sources += [next((bmoe / 'test').rglob(name + '.kt')) for name in tests]
    sources += [ROOT / 'core/engine-api/src/main/kotlin/dev/aiharness/core/engine/BoundedTextBudget.kt']
    for path in [args.java, *compiler, *dependencies, *sources, *args.other_gguf, *args.legacy_gguf]:
        if not path.is_file():
            raise FileNotFoundError(path)

    def cp(items):
        return os.pathsep.join(map(str, items))

    work = Path(tempfile.mkdtemp(prefix='qwen4-jvm-', dir=ROOT / 'build'))
    print(f'Output: {work}', flush=True)
    classes = work / 'classes'
    argfile = work / 'compile.args'
    opts = ['-no-stdlib', '-no-reflect', '-jvm-target', '17', '-classpath', cp(dependencies), '-d', classes, *sources]
    argfile.write_text(''.join('"' + str(item).replace('\\', '/') + '"\n' for item in opts), encoding='utf-8')
    subprocess.run([args.java, '-cp', cp(compiler), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '@' + str(argfile)],
                   cwd=ROOT, check=True, timeout=150)
    subprocess.run([args.java, '-cp', cp([classes, *dependencies]), 'org.junit.runner.JUnitCore',
                    *(PACKAGE + '.' + test for test in tests)], cwd=ROOT, check=True, timeout=75)
    for kind, files in [('other', args.other_gguf), ('legacy', args.legacy_gguf)]:
        for model in files:
            subprocess.run([args.java, '-cp', cp([classes, *dependencies]), PACKAGE + '.Qwen4GgufHeaderCheck',
                            kind, model.resolve()], cwd=ROOT, check=True, timeout=30)


if __name__ == '__main__':
    main()
