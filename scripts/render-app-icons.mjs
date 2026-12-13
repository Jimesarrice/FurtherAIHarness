#!/usr/bin/env node
/**
 * 把 core/ui 的 AppIcons.kt 渲染成 SVG 对照表，用于**视觉**验证自有图标几何。
 *
 * 为什么需要它：AppIconsTest 只能断言「路径非空 / 节点数 >= 3 / 端点落在视口内」，
 * 验不出「画出来是不是那个东西」——PathParser 对错误路径会静默返回空节点或畸形图形。
 *
 * 关键：路径**直接从 Kotlin 源码抽取**，不手抄。手抄一份就变成「验另一份资产」，
 * 源码改了而对照表没改时会产生假绿。
 *
 * 用法：node scripts/render-app-icons.mjs <输出.html>
 * 截图：chrome --headless=new --screenshot=<out.png> --window-size=1240,1500 file:///<out.html>
 */
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '..');
const src = resolve(repoRoot, 'core/ui/src/main/kotlin/dev/aiharness/core/ui/icons/AppIcons.kt');
const outPath = process.argv[2] ? resolve(process.argv[2]) : resolve(repoRoot, 'build/icon-sheet.html');

const text = readFileSync(src, 'utf8');

// 每个图标形如：val Name: ImageVector = build( "Name", "..." + "..." to eo, )
const entryRe = /val (\w+): ImageVector = build\(([\s\S]*?)\n {4}\)/g;
const icons = [];
let m;
while ((m = entryRe.exec(text)) !== null) {
  const [, kotlinName, body] = m;
  const nameMatch = body.match(/^\s*"([^"]+)"\s*,/);
  if (!nameMatch) throw new Error(`${kotlinName}: 找不到 build() 的 name 实参`);
  const declaredName = nameMatch[1];
  if (declaredName !== kotlinName) {
    throw new Error(`${kotlinName}: build() 里的 name "${declaredName}" 与属性名不一致`);
  }
  const rest = body.slice(nameMatch[0].length);
  // split 带捕获组 → [chunk, fillType, chunk, fillType, ...]
  const parts = rest.split(/\s+to\s+(nz|eo)\s*,?/);
  const paths = [];
  for (let i = 0; i < parts.length; i += 2) {
    const chunk = parts[i];
    const fillType = parts[i + 1];
    if (!fillType) continue; // 尾部空串
    const literals = [...chunk.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((x) => x[1]);
    if (literals.length === 0) throw new Error(`${kotlinName}: 第 ${paths.length + 1} 条路径没有字符串字面量`);
    const d = literals.join('').replace(/\s+/g, ' ').trim();
    if (!d) throw new Error(`${kotlinName}: 第 ${paths.length + 1} 条路径为空`);
    paths.push({ d, fillRule: fillType === 'eo' ? 'evenodd' : 'nonzero' });
  }
  if (paths.length === 0) throw new Error(`${kotlinName}: 没解析出任何路径`);
  icons.push({ name: kotlinName, paths });
}

if (icons.length === 0) throw new Error('一个图标都没抽到——正则与源码结构不匹配，请修脚本而不是当成通过');

// 与 AppIcons.kt 的 all 列表核对，防止漏抽（例如新增图标改了缩进）
const allMatch = text.match(/val all: List<ImageVector> = listOf\(([^)]*)\)/);
if (!allMatch) throw new Error('找不到 all 列表，无法核对抽取完整性');
const declaredAll = allMatch[1].split(',').map((s) => s.trim()).filter(Boolean);
const extracted = icons.map((i) => i.name);
if (declaredAll.join(',') !== extracted.join(',')) {
  throw new Error(`抽取结果与 all 列表不一致\nall: ${declaredAll.join(',')}\n抽到: ${extracted.join(',')}`);
}

function svg(icon, px, color, grid) {
  const gridLines = grid
    ? `<g stroke="${color}" stroke-opacity="0.18" stroke-width="0.25">` +
      [4, 8, 12, 16, 20].map((v) => `<line x1="${v}" y1="0" x2="${v}" y2="24"/><line x1="0" y1="${v}" x2="24" y2="${v}"/>`).join('') +
      `<rect x="0.125" y="0.125" width="23.75" height="23.75" fill="none" stroke-opacity="0.35"/></g>`
    : '';
  const paths = icon.paths
    .map((p) => `<path d="${p.d}" fill="${color}" fill-rule="${p.fillRule}"/>`)
    .join('');
  return `<svg width="${px}" height="${px}" viewBox="0 0 24 24" xmlns="http://www.w3.org/2000/svg">${gridLines}${paths}</svg>`;
}

// Android 颜色是 #AARRGGBB，CSS 是 #RRGGBBAA —— 直接塞会把 alpha 当蓝色分量，
// 深色底 #FF121417 会变成 9% 不透明度的粉红。这里显式转换，杜绝这类假象。
function css(argb) {
  const h = argb.replace('#', '');
  if (h.length !== 8) throw new Error(`颜色必须是 8 位 ARGB：${argb}`);
  return `#${h.slice(2)}`;
}

function panel(title, bg, fg, sub) {
  bg = css(bg);
  fg = css(fg);
  const cells = icons
    .map(
      (i) => `<div class="cell">
        <div class="big">${svg(i, 112, fg, true)}</div>
        <div class="row">${svg(i, 48, fg, false)}${svg(i, 24, fg, false)}${svg(i, 16, fg, false)}</div>
        <div class="name">${i.name}</div>
        <div class="meta">${i.paths.length} path · ${i.paths.map((p) => p.fillRule).join(' + ')}</div>
      </div>`,
    )
    .join('');
  return `<section style="background:${bg};color:${fg}">
    <h2>${title}<span>${sub}</span></h2>
    <div class="grid">${cells}</div>
  </section>`;
}

const html = `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<title>AppIcons contact sheet</title>
<style>
  * { box-sizing: border-box; }
  body { margin:0; font-family: "Segoe UI", "Microsoft YaHei", sans-serif; }
  section { padding: 20px 24px 28px; }
  h2 { margin:0 0 16px; font-size:18px; font-weight:600; }
  h2 span { margin-left:12px; font-size:12px; font-weight:400; opacity:.65; }
  .grid { display:grid; grid-template-columns: repeat(4, 1fr); gap:14px; }
  .cell { border:1px solid color-mix(in srgb, currentColor 25%, transparent); border-radius:10px; padding:12px; text-align:center; }
  .big { display:flex; justify-content:center; }
  .row { display:flex; align-items:center; justify-content:center; gap:14px; margin-top:10px; min-height:48px; }
  .name { margin-top:8px; font-size:14px; font-weight:600; }
  .meta { font-size:11px; opacity:.6; margin-top:2px; }
</style></head><body>
${panel('浅色 · Paper #FFFBFCFE', '#FFFBFCFE', '#FF1A1C1E', '网格 = 24×24 视口，每格 4 单位；大图标带网格，下方 48/24/16px 为实际使用尺寸')}
${panel('深色 · Dark #FF121417', '#FF121417', '#FFE2E2E5', '同一批路径，仅换 tint —— 验证没有依赖底色的硬编码几何')}
</body></html>`;

mkdirSync(dirname(outPath), { recursive: true });
writeFileSync(outPath, html, 'utf8');
console.log(`icons extracted: ${icons.length} (${extracted.join(', ')})`);
console.log(`paths total: ${icons.reduce((n, i) => n + i.paths.length, 0)}`);
console.log(`written: ${outPath}`);