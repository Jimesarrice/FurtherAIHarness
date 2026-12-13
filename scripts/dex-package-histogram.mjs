// 解析 dex 的 class_defs，按包前缀统计类数 —— 用于定位 APK 体积主因（不靠猜）。
// 用法: node scripts/dex-package-histogram.mjs <classes.dex> [前缀深度=4]
import { readFileSync } from 'node:fs';

const file = process.argv[2];
const depth = Number(process.argv[3] || 4);
const b = readFileSync(file);
const u32 = (o) => b.readUInt32LE(o);

const stringIdsSize = u32(0x38), stringIdsOff = u32(0x3c);
const typeIdsSize = u32(0x40), typeIdsOff = u32(0x44);
const classDefsSize = u32(0x60), classDefsOff = u32(0x64);

function uleb(o) {
  let r = 0, s = 0;
  for (;;) {
    const x = b[o++];
    r |= (x & 0x7f) << s;
    if ((x & 0x80) === 0) return [r, o];
    s += 7;
  }
}
const strings = new Array(stringIdsSize);
for (let i = 0; i < stringIdsSize; i++) {
  let o = u32(stringIdsOff + i * 4);
  const [, next] = uleb(o);
  o = next;
  let end = o;
  while (b[end] !== 0) end++;
  strings[i] = b.toString('utf8', o, end);
}
const types = new Array(typeIdsSize);
for (let i = 0; i < typeIdsSize; i++) types[i] = strings[u32(typeIdsOff + i * 4)];

const hist = new Map();
for (let i = 0; i < classDefsSize; i++) {
  const desc = types[u32(classDefsOff + i * 32)];
  if (!desc || !desc.startsWith('L')) continue;
  const parts = desc.slice(1, -1).split('/');
  const key = parts.slice(0, depth).join('/');
  hist.set(key, (hist.get(key) || 0) + 1);
}
const rows = [...hist.entries()].sort((a, b2) => b2[1] - a[1]);
console.log(`file=${file} classDefs=${classDefsSize}`);
for (const [k, v] of rows.slice(0, 30)) console.log(String(v).padStart(6), k);
const total = rows.reduce((n, r) => n + r[1], 0);
console.log('top30 share =', ((rows.slice(0, 30).reduce((n, r) => n + r[1], 0) / total) * 100).toFixed(1) + '%');