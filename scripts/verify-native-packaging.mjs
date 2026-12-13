#!/usr/bin/env node
// 原生库打包完整性门禁：APK 内每个 .so 的 DT_NEEDED 必须能在
// 「APK 自带 .so」或「Android 系统库白名单」里找到，否则运行期 dlopen 必失败。
//
// 为什么需要它（批次四真机教训）：libggml-cpu.so / libggml-base.so 依赖 NDK 的
// libomp.so（OpenMP 运行时），它不是 Android 系统库、也不会在 CMake 构建产物里——
// 必须显式放进 src/main/jniLibs/arm64-v8a/。此前只核对了「NEEDED 链完整」，
// 没核对「NEEDED 是否都打了包」，产物级全绿但真机 dlopen 即崩。本脚本堵住这个盲区。
//
// 用法：node scripts/verify-native-packaging.mjs [apk路径]
//   默认 APK：engine/local/build/outputs/apk/androidTest/debug/local-debug-androidTest.apk
// 依赖：unzip（Git Bash 自带）+ NDK llvm-readelf（从 local.properties 的 sdk.dir 推导，
//   可用环境变量 LLVM_READELF 覆盖）。
// 退出码：0 = 无缺失；1 = 有缺失或工具不可用。
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const apk = path.resolve(process.argv[2] ??
  path.join(ROOT, 'engine/local/build/outputs/apk/androidTest/debug/local-debug-androidTest.apk'));

// Android 公开系统库（linker 默认命名空间可解析；NDK 稳定 API 面）。
// 注意：libc++_shared.so **不是**系统库，必须随包——不在此白名单。
const SYSTEM_LIBS = new Set([
  'libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libandroid.so',
  'libz.so', 'libjnigraphics.so', 'libnativewindow.so', 'libmediandk.so',
  'libcamera2ndk.so', 'libaaudio.so', 'libEGL.so', 'libGLESv1_CM.so',
  'libGLESv2.so', 'libGLESv3.so', 'libvulkan.so', 'libOpenSLES.so',
  'libOpenMAXAL.so', 'libstdc++.so', 'libneuralnetworks.so',
]);

// 批次 5：NPU 路径额外白名单（opt-in，CPU 门禁不受影响）。
// Hexagon 后端经 FastRPC 调 DSP，依赖设备 /vendor/lib64 上的 Qualcomm RPC 库，
// 它们不是 NDK 系统库也不随包，但 app 进程可经 vendor 命名空间加载。
// 用 AIH_PACKAGING_EXTRA_LIBS（逗号分隔）注入，NPU runner 设为 FastRPC 库。
for (const x of (process.env.AIH_PACKAGING_EXTRA_LIBS ?? '').split(',')) {
  const t = x.trim();
  if (t) SYSTEM_LIBS.add(t);
}
// DSP skel（libggml-htp-vXX.so）是 QURT 代码，由 FastRPC 在 DSP 侧加载，
// 其 DT_NEEDED 指向 Hexagon 库而非 Android 库——不作为 Android 依赖检查对象，
// 但仍计入「已打包」集合，使 libggml-hexagon.so 对它的 NEEDED 可解析。
const isDspSkel = (f) => /^libggml-htp-v\d+\.so$/.test(f);

function findReadelf() {
  if (process.env.LLVM_READELF && fs.existsSync(process.env.LLVM_READELF)) return process.env.LLVM_READELF;
  let sdkDir = 'D:/Program Files/Android/Sdk';
  const lp = path.join(ROOT, 'local.properties');
  if (fs.existsSync(lp)) {
    const m = fs.readFileSync(lp, 'utf8').match(/^sdk\.dir=(.+)$/m);
    // properties 转义还原（sdk.dir=D\:\\Program Files\\Android\\Sdk）再去反斜杠
    if (m) sdkDir = m[1].trim().replace(/\\(.)/g, '$1').replace(/\\/g, '/');
  }
  const ndkRoot = path.join(sdkDir, 'ndk');
  if (!fs.existsSync(ndkRoot)) throw new Error(`找不到 NDK 目录：${ndkRoot}（可设 LLVM_READELF）`);
  const versions = fs.readdirSync(ndkRoot).sort();
  const preferred = versions.includes('27.0.12077973') ? '27.0.12077973' : versions[versions.length - 1];
  const host = process.platform === 'win32' ? 'windows-x86_64' : process.platform === 'darwin' ? 'darwin-x86_64' : 'linux-x86_64';
  const exe = process.platform === 'win32' ? 'llvm-readelf.exe' : 'llvm-readelf';
  const p = path.join(ndkRoot, preferred, 'toolchains/llvm/prebuilt', host, 'bin', exe);
  if (!fs.existsSync(p)) throw new Error(`找不到 llvm-readelf：${p}`);
  return p;
}

if (!fs.existsSync(apk)) { console.error(`APK 不存在：${apk}`); process.exit(1); }
const readelf = findReadelf();
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'aih-pack-'));
try {
  execFileSync('unzip', ['-o', '-j', apk, 'lib/arm64-v8a/*.so', '-d', tmp], { stdio: 'pipe' });
  const libs = fs.readdirSync(tmp).filter(f => f.endsWith('.so'));
  if (!libs.length) { console.error('APK 内没有 arm64-v8a .so'); process.exit(1); }
  const packaged = new Set(libs);
  const missing = new Map(); // lib -> [dependents]
  for (const lib of libs) {
    if (isDspSkel(lib)) continue; // DSP skel 不作 Android 依赖检查（见上注）
    const out = execFileSync(readelf, ['-d', path.join(tmp, lib)], { encoding: 'utf8' });
    for (const line of out.split('\n')) {
      const m = line.match(/\(NEEDED\)\s+Shared library: \[(.+)\]/);
      if (!m) continue;
      const need = m[1];
      if (!packaged.has(need) && !SYSTEM_LIBS.has(need)) {
        if (!missing.has(need)) missing.set(need, []);
        missing.get(need).push(lib);
      }
    }
  }
  console.log(`[packaging] APK：${path.basename(apk)}`);
  console.log(`[packaging] 自带 .so ${libs.length} 个；系统库白名单 ${SYSTEM_LIBS.size} 项`);
  if (missing.size) {
    console.error('[packaging] 缺失的运行时依赖：');
    for (const [lib, deps] of missing) console.error(`  ${lib}  ← 被依赖于：${deps.join(', ')}`);
    console.error('[packaging] 修复：把对应库放进 engine/local/src/main/jniLibs/arm64-v8a/ 后重打包');
    process.exit(1);
  }
  console.log('[packaging] 通过：全部 DT_NEEDED 均已打包或属系统库');
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}