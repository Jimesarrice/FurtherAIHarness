#!/usr/bin/env node
/**
 * 离线供给 Robolectric 的 android-all SDK jar。
 *
 * 为什么需要：Robolectric 4.16 在线拉 SDK 时会校验 POM 的 SHA-512，但它内置的期望值
 * （7cdc0b13…）与 central / aliyun / repo.maven.apache.org **三源实际发布的 POM**
 * （同哈希 fb97a302…）不一致 —— 在线校验在任何网络下都必失败（2026-11-12 实测）。
 * 因此改为 offline 模式：jar 由本脚本下载并独立校验完整性，测试 JVM 通过
 * -Drobolectric.offline=true -Drobolectric.dependency.dir=<repo>/.robolectric-deps 取用。
 *
 * 完整性不依赖 Robolectric 的坏校验链：用 Maven Central 随制品发布的 .sha1 做核对，
 * 并交叉核对镜像的 .sha1 与 central 一致。
 *
 * 用法：node scripts/fetch-robolectric-sdk.mjs
 * 幂等：已存在且 SHA-1 正确则跳过下载。
 */
import { createHash } from 'node:crypto';
import { createWriteStream, existsSync, mkdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '..');
const outDir = resolve(repoRoot, '.robolectric-deps');

// Keep these versions aligned with the SDK levels used by the unit tests.
const VERSIONS = [
  '8.0.0_r4-robolectric-r1-i7',
  '11-robolectric-6757853-i7',
  '12.1-robolectric-8229987-i7',
  '14-robolectric-10818077-i7',
];
const MIRRORS = [
  'https://maven.aliyun.com/repository/public/',
  'https://repo1.maven.org/maven2/',
  'https://repo.maven.apache.org/maven2/',
];
const AUTHORITATIVE = 'https://repo1.maven.org/maven2/';

async function text(url) {
  const r = await fetch(url, { signal: AbortSignal.timeout(60_000) });
  if (!r.ok) throw new Error(`${r.status} ${url}`);
  return (await r.text()).trim();
}

mkdirSync(outDir, { recursive: true });
const { renameSync } = await import('node:fs');

for (const VERSION of VERSIONS) {
  const PATH = `org/robolectric/android-all-instrumented/${VERSION}/android-all-instrumented-${VERSION}.jar`;
  const expectedSha1 = (await text(AUTHORITATIVE + PATH + '.sha1')).split(/\s+/)[0];
  console.log(`[${VERSION}] central published sha1: ${expectedSha1}`);
  const outFile = resolve(outDir, `android-all-instrumented-${VERSION}.jar`);

  if (existsSync(outFile)) {
    const h = createHash('sha1');
    h.update(readFileSync(outFile));
    if (h.digest('hex') === expectedSha1) {
      console.log(`already present and verified: ${outFile} (${statSync(outFile).size} bytes)`);
      continue;
    }
    console.log('existing file failed sha1 check; re-downloading');
  }

  let lastErr = null;
  let done = false;
  for (const base of MIRRORS) {
    try {
      const mirrorSha1 = (await text(base + PATH + '.sha1')).split(/\s+/)[0];
      if (mirrorSha1 !== expectedSha1) {
        console.log(`skip ${base}: mirror .sha1 ${mirrorSha1} != central ${expectedSha1}`);
        continue;
      }
      console.log(`downloading from ${base} ...`);
      const r = await fetch(base + PATH, { signal: AbortSignal.timeout(600_000) });
      if (!r.ok) throw new Error(`${r.status}`);
      const h = createHash('sha1');
      const tmp = outFile + '.part';
      await pipeline(
        Readable.fromWeb(r.body),
        async function* (src) {
          for await (const chunk of src) {
            h.update(chunk);
            yield chunk;
          }
        },
        createWriteStream(tmp),
      );
      const got = h.digest('hex');
      if (got !== expectedSha1) throw new Error(`sha1 mismatch: got ${got}`);
      renameSync(tmp, outFile);
      console.log(`verified sha1 ${got}`);
      console.log(`written: ${outFile} (${statSync(outFile).size} bytes)`);
      done = true;
      break;
    } catch (e) {
      lastErr = e;
      console.log(`mirror failed: ${base} -> ${e.message}`);
    }
  }
  if (!done) {
    console.error(`all mirrors failed for ${VERSION}: ${lastErr && lastErr.message}`);
    process.exit(1);
  }
}
console.log('all SDK jars present and verified');