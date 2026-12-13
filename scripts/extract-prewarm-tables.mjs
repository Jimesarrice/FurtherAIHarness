#!/usr/bin/env node
/**
 * 从一手 MBPrewarmTable.h 机械提取专家缓存预热表 → Android assets。
 *
 * 为什么需要这一步：引擎的 LLAMA_MOE_PREWARM 收的是**表文件路径**（不是档位数字），
 * 而官方把 19 张表烘焙成 C 字符串数组放在 iOS 桥的头文件里。本脚本把同一批表
 * 原样转成 assets/prewarm/<tag>.txt，运行期由 PrewarmTables 选表 + 按窗口 c 截断。
 *
 * 输入（默认，可用 --header 覆盖）：
 *   references/_moe/MiniCPM-V-Apps-main/MiniCPM-V-demo/MTMDWrapper/Bridge/MBPrewarmTable.h
 * 输出（默认，可用 --out 覆盖）：
 *   engine/local/src/main/assets/prewarm/<tag>.txt
 *
 * 用法：
 *   node scripts/extract-prewarm-tables.mjs            # 提取 + 校验 + 写盘
 *   node scripts/extract-prewarm-tables.mjs --check     # 只校验，不写盘（CI 用）
 *   node scripts/extract-prewarm-tables.mjs --header X --out Y
 *
 * 校验口径（不通过即非零退出，绝不静默产出半套表）：
 *   - 表数量 = 19，tag 集合 = w{8,16,32,48,64,96} ∪ u{8,16,32,48,64} ∪ k4t1..4 ∪ k4b1..4
 *     （一手核实：头文件与 MBMtmd.mm 的 mb_prewarm_table_for_tag 都**没有 u96**，
 *      均匀表只到 64；u* 仅供 A/B，设置页路径选不到它们）
 *   - 每张表数据行数 = 40（= MoE 层数，行号即模型层号）
 *   - w<u> 表每行 id 数 = 档位；u 表同；k4* 表每行 96
 *   - 所有 id ∈ [0, 255]（expert_count = 256）
 *   - 同一张表内每行 id 无重复
 *   - 头文件里除这 20 个数组外没有别的 k_mb_prewarm_* 定义（防漏提）
 */

import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = resolve(SCRIPT_DIR, '..');

const DEFAULT_HEADER = join(
  PROJECT_ROOT,
  'references/_moe/MiniCPM-V-Apps-main/MiniCPM-V-demo/MTMDWrapper/Bridge/MBPrewarmTable.h',
);
const DEFAULT_OUT = join(PROJECT_ROOT, 'engine/local/src/main/assets/prewarm');

const LEVELS = [8, 16, 32, 48, 64, 96];
/** 均匀表只有 8..64（无 u96），与头文件实物一致。 */
const UNIFORM_LEVELS = [8, 16, 32, 48, 64];
const MOE_LAYERS = 40;
const EXPERT_COUNT = 256;
const CLUSTER_ROWS = 96;

const EXPECTED_TAGS = [
  ...LEVELS.map((l) => `w${l}`),
  ...UNIFORM_LEVELS.map((l) => `u${l}`),
  ...[1, 2, 3, 4].map((i) => `k4t${i}`),
  ...[1, 2, 3, 4].map((i) => `k4b${i}`),
];

function parseArgs(argv) {
  const opts = { header: DEFAULT_HEADER, out: DEFAULT_OUT, check: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--check') opts.check = true;
    else if (a === '--header') opts.header = resolve(argv[++i]);
    else if (a === '--out') opts.out = resolve(argv[++i]);
    else if (a === '--help' || a === '-h') {
      process.stdout.write('usage: extract-prewarm-tables.mjs [--check] [--header PATH] [--out DIR]\n');
      process.exit(0);
    } else {
      fail(`未知参数：${a}`);
    }
  }
  return opts;
}

function fail(msg) {
  process.stderr.write(`[extract-prewarm-tables] 失败：${msg}\n`);
  process.exit(1);
}

/**
 * 解码一个 C 字符串字面量的内容（不含外层引号）。
 * 只处理头文件里实际出现的转义 + 常见 C 转义；未知转义原样保留并记录，
 * 宁可显式报错也不要静默改变表内容。
 */
function decodeCStringBody(body, where, unknownEscapes) {
  let out = '';
  for (let i = 0; i < body.length; i++) {
    const ch = body[i];
    if (ch !== '\\') {
      out += ch;
      continue;
    }
    const next = body[++i];
    switch (next) {
      case 'n': out += '\n'; break;
      case 't': out += '\t'; break;
      case 'r': out += '\r'; break;
      case 'a': out += '\x07'; break;
      case 'b': out += '\b'; break;
      case 'f': out += '\f'; break;
      case 'v': out += '\v'; break;
      case '\\': out += '\\'; break;
      case '"': out += '"'; break;
      case "'": out += "'"; break;
      case '?': out += '?'; break;
      case '\n': break; // 续行
      case 'x': {
        let hex = '';
        while (i + 1 < body.length && /[0-9a-fA-F]/.test(body[i + 1])) hex += body[++i];
        if (!hex) fail(`${where}: \\x 后没有十六进制数字`);
        out += String.fromCharCode(parseInt(hex, 16));
        break;
      }
      default: {
        if (next >= '0' && next <= '7') {
          let oct = next;
          while (i + 1 < body.length && /[0-7]/.test(body[i + 1]) && oct.length < 3) oct += body[++i];
          out += String.fromCharCode(parseInt(oct, 8));
        } else {
          unknownEscapes.add(`\\${next}`);
          out += next;
        }
      }
    }
  }
  return out;
}

/** 提取全部 k_mb_prewarm_<tag>[] 定义。 */
function extractTables(headerText) {
  const unknownEscapes = new Set();
  const tables = new Map();
  // 数组定义：static const char k_mb_prewarm_<tag>[] = <字面量串> ;
  const declRe = /static\s+const\s+char\s+k_mb_prewarm_([A-Za-z0-9_]+)\s*\[\s*\]\s*=\s*([\s\S]*?);/g;
  const litRe = /"((?:[^"\\]|\\[\s\S])*)"/g;
  let m;
  while ((m = declRe.exec(headerText)) !== null) {
    const tag = m[1];
    if (tables.has(tag)) fail(`重复定义 tag=${tag}`);
    const body = m[2];
    let decoded = '';
    let lit;
    litRe.lastIndex = 0;
    let count = 0;
    while ((lit = litRe.exec(body)) !== null) {
      decoded += decodeCStringBody(lit[1], tag, unknownEscapes);
      count++;
    }
    if (count === 0) fail(`tag=${tag} 没有字符串字面量`);
    // 字面量之外只允许空白（否则说明有我们没解析的语法）
    const residue = body.replace(litRe, '').trim();
    if (residue.length > 0) fail(`tag=${tag} 字面量之外有残留内容：${JSON.stringify(residue.slice(0, 80))}`);
    tables.set(tag, { text: decoded, literals: count });
  }
  // 防漏提：头文件里出现的每个 k_mb_prewarm_ 名字都必须被上面抓到
  const nameRe = /k_mb_prewarm_([A-Za-z0-9_]+)/g;
  const seen = new Set();
  while ((m = nameRe.exec(headerText)) !== null) seen.add(m[1]);
  for (const name of seen) {
    if (!tables.has(name)) fail(`头文件里有 k_mb_prewarm_${name} 但未被解析（语法不匹配）`);
  }
  return { tables, unknownEscapes };
}

/** 把表全文拆成 { comments, rows: number[][] }。 */
function parseTable(text) {
  const comments = [];
  const rows = [];
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    if (line.length === 0) continue;
    if (line.startsWith('#')) {
      comments.push(line);
      continue;
    }
    const ids = line.split(/[,\s]+/).filter((s) => s.length > 0);
    if (ids.some((s) => !/^\d+$/.test(s))) fail(`表里有非数字 id：${JSON.stringify(line.slice(0, 80))}`);
    rows.push(ids.map(Number));
  }
  return { comments, rows };
}

function expectedIdsPerRow(tag) {
  if (/^[wu](\d+)$/.test(tag)) return Number(/^[wu](\d+)$/.exec(tag)[1]);
  if (/^k4[tb][1-4]$/.test(tag)) return CLUSTER_ROWS;
  fail(`未知 tag=${tag}`);
}

function validate(tag, text) {
  const { rows } = parseTable(text);
  const problems = [];
  if (rows.length !== MOE_LAYERS) problems.push(`数据行数 ${rows.length} ≠ ${MOE_LAYERS}`);
  const want = expectedIdsPerRow(tag);
  rows.forEach((ids, i) => {
    if (ids.length !== want) problems.push(`第 ${i} 行 id 数 ${ids.length} ≠ ${want}`);
    const bad = ids.filter((v) => v < 0 || v >= EXPERT_COUNT);
    if (bad.length > 0) problems.push(`第 ${i} 行 id 越界：${bad.slice(0, 5).join(',')}`);
    if (new Set(ids).size !== ids.length) problems.push(`第 ${i} 行有重复 id`);
  });
  return { problems, rowCount: rows.length, idsPerRow: want };
}

function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (!existsSync(opts.header)) fail(`头文件不存在：${opts.header}`);
  const headerText = readFileSync(opts.header, 'utf8');
  const { tables, unknownEscapes } = extractTables(headerText);
  if (unknownEscapes.size > 0) {
    fail(`出现未识别的 C 转义：${[...unknownEscapes].join(' ')}（请人工确认后再提取）`);
  }

  const got = [...tables.keys()].sort();
  const want = [...EXPECTED_TAGS].sort();
  if (got.length !== want.length || got.some((t, i) => t !== want[i])) {
    fail(`tag 集合不符。\n  期望(${want.length})：${want.join(',')}\n  实际(${got.length})：${got.join(',')}`);
  }

  let allProblems = [];
  const report = [];
  for (const tag of EXPECTED_TAGS) {
    const { text } = tables.get(tag);
    const { problems, rowCount, idsPerRow } = validate(tag, text);
    allProblems.push(...problems.map((p) => `${tag}: ${p}`));
    report.push({ tag, rowCount, idsPerRow, bytes: Buffer.byteLength(text, 'utf8'), problems: problems.length });
  }
  if (allProblems.length > 0) {
    process.stderr.write(allProblems.map((p) => `  - ${p}`).join('\n') + '\n');
    fail(`校验未通过（${allProblems.length} 项）`);
  }

  // 写盘：UTF-8、LF、保留原注释行（运行期 truncate 会丢掉注释）。
  if (!opts.check) {
    mkdirSync(opts.out, { recursive: true });
    for (const tag of EXPECTED_TAGS) {
      const text = tables.get(tag).text;
      const normalized = text.endsWith('\n') ? text : text + '\n';
      writeFileSync(join(opts.out, `${tag}.txt`), normalized, 'utf8');
    }
  }

  const totalBytes = report.reduce((s, r) => s + r.bytes, 0);
  process.stdout.write(
    `[extract-prewarm-tables] ${opts.check ? '校验' : '提取'} ${report.length} 张表，` +
      `每表 ${MOE_LAYERS} 行，合计 ${totalBytes} B\n`,
  );
  for (const r of report) {
    process.stdout.write(
      `  ${r.tag.padEnd(6)} rows=${String(r.rowCount).padStart(2)} ids/row=${String(r.idsPerRow).padStart(2)} bytes=${r.bytes}\n`,
    );
  }
  process.stdout.write(`  源：${opts.header}\n`);
  process.stdout.write(`  ${opts.check ? '（--check：未写盘）' : `输出：${opts.out}`}\n`);
}

main();