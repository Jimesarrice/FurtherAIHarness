#!/usr/bin/env node
// 对 third_party/ 下的真实 llama.cpp 头文件核对 aiharness_jni.cpp 引用的每个符号。
//
// 为什么需要它：本机没有 Android NDK，C++ 无法编译。编译期最容易出的错是
// 「符号名/字段名/签名对不上」——这类错误可以在头文件层面机械查出来。
// 本脚本只做**声明存在性 + 字段存在性 + 签名打印**，不声称等价于编译通过。
//
// 用法：
//   node scripts/verify-native-symbols.mjs            # 两个后端都核
//   node scripts/verify-native-symbols.mjs --backend omni
//   node scripts/verify-native-symbols.mjs --signatures  # 额外打印声明原文
//   node scripts/verify-native-symbols.mjs --diff        # 跨后端比对签名/结构体字段
//
// 退出码：0 = 全部命中；1 = 有缺失。
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const JNI = path.join(ROOT, 'engine/local/src/main/cpp/aiharness_jni.cpp');

const args = process.argv.slice(2);
const backendArg = (() => {
    const i = args.indexOf('--backend');
    return i >= 0 ? args[i + 1] : 'both';
})();
const showSignatures = args.includes('--signatures');
const diffSignatures = args.includes('--diff');

// omni 专属符号：official 后端缺失是**预期**（JNI 用 AIH_BACKEND_OMNI 守卫）。
const OMNI_ONLY = new Set([
    'moe_experts_path', 'moe_slot_bank',
    'llama_set_moe_lookahead_prefetch_depth', 'llama_get_moe_lookahead_prefetch_depth',
    'llama_moe_park_expert_memory', 'llama_moe_prewarm_experts',
    'llama_set_n_expert_used', 'llama_n_expert_used',
    'use_mmap', 'use_mlock', 'image_max_slice_nums',
]);

// official 专属符号：omni（基于较早的 llama.cpp）缺失是**预期**，
// JNI 用 #ifndef AIH_BACKEND_OMNI 守卫。2026-11-12 对真实快照核出。
const OFFICIAL_ONLY = new Set([
    'load_mode', 'text_len',
    'LLAMA_LOAD_MODE_AUTO', 'LLAMA_LOAD_MODE_NONE', 'LLAMA_LOAD_MODE_MMAP',
    'LLAMA_LOAD_MODE_MLOCK', 'LLAMA_LOAD_MODE_MMAP_MLOCK', 'LLAMA_LOAD_MODE_DIRECT_IO',
    'mtmd_helper_bitmap_wrapper', 'mtmd_helper_init_opt',
    'mtmd_helper_init_opt_default', 'mtmd_helper_video_free',
]);

// 结构体字段：JNI 里以 mp./cp./text. 访问，必须存在于对应结构体定义中。
// only 标注该字段属于哪个后端（缺省 = 两边都要有）。
const STRUCT_FIELDS = [
    {
        struct: 'llama_model_params',
        fields: [
            { name: 'n_gpu_layers' },
            { name: 'use_mmap', only: 'omni' },
            { name: 'use_mlock', only: 'omni' },
            { name: 'load_mode', only: 'official' },
            { name: 'moe_experts_path', only: 'omni' },
            { name: 'moe_slot_bank', only: 'omni' },
        ],
    },
    {
        struct: 'llama_context_params',
        fields: [
            { name: 'n_ctx' }, { name: 'n_batch' }, { name: 'n_ubatch' },
            { name: 'n_threads' }, { name: 'n_threads_batch' },
        ],
    },
    {
        struct: 'mtmd_context_params',
        fields: [
            { name: 'use_gpu' }, { name: 'print_timings' }, { name: 'n_threads' },
            { name: 'image_max_slice_nums', only: 'omni' },
        ],
    },
    {
        struct: 'mtmd_input_text',
        fields: [
            { name: 'text' }, { name: 'add_special' }, { name: 'parse_special' },
            { name: 'text_len', only: 'official' },
        ],
    },
];

const HEADERS = {
    llama: 'include/llama.h',
    ggml: 'ggml/include/ggml.h',
    'ggml-backend': 'ggml/include/ggml-backend.h',
    mtmd: 'tools/mtmd/mtmd.h',
    'mtmd-helper': 'tools/mtmd/mtmd-helper.h',
};

function readHeaders(dir) {
    const out = {};
    for (const [name, rel] of Object.entries(HEADERS)) {
        const p = path.join(dir, rel);
        if (!fs.existsSync(p)) {
            out[name] = null;
            continue;
        }
        out[name] = fs.readFileSync(p, 'utf8');
    }
    return out;
}

/** 抽出结构体定义体（到第一个顶层 `};`）。 */
function structBody(headerText, structName) {
    if (!headerText) return null;
    const re = new RegExp(`struct\\s+${structName}\\s*\\{`);
    const m = re.exec(headerText);
    if (!m) return null;
    const start = m.index + m[0].length;
    const end = headerText.indexOf('};', start);
    return end < 0 ? null : headerText.slice(start, end);
}

/** 打印某符号的声明原文（去注释；可能多行）。 */
function declarations(headerText, sym) {
    if (!headerText) return [];
    // 先去注释：跨后端比对时注释差异是噪声，不是签名差异。
    const stripped = headerText
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/\/\/[^\n]*/g, '');
    const lines = stripped.split('\n');
    const hits = [];
    const word = new RegExp(`\\b${sym}\\b`);
    for (let i = 0; i < lines.length; i++) {
        if (!word.test(lines[i])) continue;
        // 往上收返回类型/API 宏，但遇到已完整的声明（以 ; 结尾）就停，
        // 否则会把相邻的一整片单行声明吞进来，制造假差异。
        let a = i;
        while (a > 0
                && /^\s*(LLAMA_API|MTMD_API|DEPRECATED|\*|struct\s+\w+\s*\*?\s*$)/.test(lines[a - 1])
                && !/;\s*$/.test(lines[a - 1])) a--;
        let b = i;
        while (b < lines.length && !/[;{]\s*$/.test(lines[b]) && b - i < 8) b++;
        const text = lines.slice(a, b + 1).map((l) => l.trim()).filter(Boolean).join(' ');
        if (text) hits.push(text);
    }
    return hits;
}

const src = fs.readFileSync(JNI, 'utf8');
// 去掉注释与字符串字面量，避免把文档里提到的符号当成真实引用。
const code = src
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/\/\/[^\n]*/g, ' ')
    .replace(/"(?:\\.|[^"\\])*"/g, '""');

const symRe = /\b(?:llama_[a-z0-9_]+|mtmd_[a-z0-9_]+|ggml_[a-z0-9_]+|LLAMA_[A-Z0-9_]+|GGML_[A-Z0-9_]+)\b/g;
const used = [...new Set(code.match(symRe) ?? [])].sort();
// 结构体字段名（不是函数），单独归类：它们要在 struct 定义体里查，而不是全文。
const fieldSyms = new Set(STRUCT_FIELDS.flatMap((s) => s.fields.map((f) => f.name)));
const fnSyms = used.filter((s) => !fieldSyms.has(s));
// 字段名不带 llama_/mtmd_ 前缀，符号正则抓不到；按 .field / ->field 访问形态单独抓。
const usedFields = new Set(
    [...fieldSyms].filter((n) => new RegExp(`(?:\\.|->)\\s*${n}\\b`).test(code)),
);

const backends = backendArg === 'both' ? ['official', 'omni'] : [backendArg];
let failures = 0;
const report = [];
const declsByBackend = {};
const norm = (s) => s.replace(/\s+/g, ' ').trim();

for (const backend of backends) {
    const dir = path.join(ROOT, 'third_party', backend === 'omni' ? 'llama.cpp-omni' : 'llama.cpp');
    if (!fs.existsSync(path.join(dir, 'CMakeLists.txt'))) {
        report.push(`[${backend}] 源码缺失：${dir}（先跑 scripts/fetch-llama-sources.sh）`);
        failures++;
        continue;
    }
    const H = readHeaders(dir);
    const missingHeaders = Object.entries(H).filter(([, v]) => v === null).map(([k]) => k);
    if (missingHeaders.length) {
        report.push(`[${backend}] 缺头文件：${missingHeaders.join(', ')}`);
        failures++;
    }
    const all = Object.values(H).filter(Boolean).join('\n');
    const guarded = backend === 'official' ? OMNI_ONLY : OFFICIAL_ONLY;

    // 收集声明原文，供 --diff 跨后端比对签名。
    const decls = {};
    for (const sym of used) {
        for (const text of Object.values(H)) {
            const ds = declarations(text, sym);
            if (ds.length) {
                // 只取第一处声明：像 llama_model 这种类型名在头文件里出现几十次，
                // 全量拼接会把日志撑爆且没有比对价值。
                decls[sym] = norm(ds[0]);
                break;
            }
        }
    }
    for (const { struct } of STRUCT_FIELDS) {
        const owner = struct.startsWith('mtmd') ? H.mtmd : H.llama;
        const body = structBody(owner, struct);
        // 存**原文**（保留换行）：norm() 会把换行压成空格，之后再去 // 注释
        // 就会从第一个注释一路吃到结构体末尾，字段集合被截断、差异被漏报。
        if (body) decls[`struct ${struct}`] = body;
    }
    declsByBackend[backend] = decls;

    // 函数/常量/类型：全文查存在性。
    const missing = [];
    const guardedMissing = [];
    for (const sym of fnSyms) {
        if (new RegExp(`\\b${sym}\\b`).test(all)) continue;
        if (guarded.has(sym)) guardedMissing.push(sym);
        else missing.push(sym);
    }

    // 结构体字段：在对应 struct 定义体里查，并尊重 only 标注。
    const structProblems = [];
    const unusedFields = [];
    for (const { struct, fields } of STRUCT_FIELDS) {
        const owner = struct.startsWith('mtmd') ? H.mtmd : H.llama;
        const body = structBody(owner, struct);
        if (!body) {
            if (struct.startsWith('mtmd') && H.mtmd === null) continue;
            structProblems.push(`找不到 struct ${struct}`);
            continue;
        }
        for (const { name, only } of fields) {
            if (only && only !== backend) continue;   // 属于另一后端，宏守卫内
            if (!new RegExp(`\\b${name}\\b`).test(body)) {
                structProblems.push(`${struct}.${name}`);
            } else if (!usedFields.has(name)) {
                unusedFields.push(`${struct}.${name}`);
            }
        }
    }

    const srcInfo = fs.existsSync(path.join(dir, 'AIH_SOURCE.txt'))
        ? fs.readFileSync(path.join(dir, 'AIH_SOURCE.txt'), 'utf8').trim().split('\n')
            .filter((l) => /^(repo|branch|tarball_sha256):/.test(l)).join('  ')
        : '(无 AIH_SOURCE.txt)';

    report.push(`\n=== ${backend} === ${dir}`);
    report.push(`  ${srcInfo}`);
    report.push(`  引用符号 ${used.length} 个（函数/常量/类型 ${fnSyms.length}）+ 结构体字段 ${usedFields.size} 个`);
    report.push(`  缺失：${missing.length === 0 ? '无' : missing.join(', ')}`);
    if (guardedMissing.length) {
        report.push(`  预期缺失（${backend === 'official' ? 'omni' : 'official'} 专属，已被宏守卫）：${guardedMissing.join(', ')}`);
    }
    report.push(`  结构体字段问题：${structProblems.length === 0 ? '无' : structProblems.join(', ')}`);
    if (unusedFields.length) report.push(`  提示：头文件有但 JNI 未设置的字段：${unusedFields.join(', ')}`);
    if (missing.length + structProblems.length > 0) failures++;

    if (showSignatures) {
        report.push(`\n  --- 声明原文（${backend}）---`);
        for (const sym of fnSyms) {
            for (const [name, text] of Object.entries(H)) {
                const ds = declarations(text, sym);
                if (ds.length) {
                    report.push(`  [${name}] ${sym}`);
                    for (const d of ds.slice(0, 2)) report.push('    ' + d.split('\n').join('\n    '));
                    break;
                }
            }
        }
    }
}

if (diffSignatures && declsByBackend.official && declsByBackend.omni) {
    const O = declsByBackend.official;
    const M = declsByBackend.omni;
    report.push('\n=== 跨后端签名比对（official master vs omni ios-omni）===');
    let diffs = 0;
    for (const sym of used) {
        if (!O[sym] || !M[sym]) continue;
        if (O[sym] === M[sym]) continue;
        diffs++;
        report.push(`\n  [DIFF] ${sym}`);
        report.push(`    official: ${O[sym]}`);
        report.push(`    omni    : ${M[sym]}`);
    }
    // 结构体只比字段集合（整段正文差异太大，噪声无意义）。
    const fieldsOf = (body) => {
        const clean = body.replace(/\/\*[\s\S]*?\*\//g, ' ').replace(/\/\/[^\n]*/g, ' ');
        return new Set([...clean.matchAll(/\b([a-z_][a-z0-9_]*)\s*(?:\[[^\]]*\])?\s*;/g)].map((m) => m[1]));
    };
    for (const { struct } of STRUCT_FIELDS) {
        const key = `struct ${struct}`;
        if (!O[key] || !M[key]) continue;
        const fo = fieldsOf(O[key]);
        const fm = fieldsOf(M[key]);
        const onlyO = [...fo].filter((x) => !fm.has(x));
        const onlyM = [...fm].filter((x) => !fo.has(x));
        if (onlyO.length === 0 && onlyM.length === 0) continue;
        diffs++;
        report.push(`\n  [STRUCT DIFF] ${struct}`);
        report.push(`    仅 official 有：${onlyO.join(', ') || '无'}`);
        report.push(`    仅 omni 有    ：${onlyM.join(', ') || '无'}`);
    }
    report.push(`\n  签名/字段差异合计：${diffs} 处`);
}

report.push(`\n引用符号清单：\n  ${used.join('\n  ')}`);
const out = report.join('\n');
const logDir = path.join(ROOT, 'build/native-verify');
fs.mkdirSync(logDir, { recursive: true });
fs.writeFileSync(path.join(logDir, `symbols-${backendArg}.txt`), out + '\n', 'utf8');
process.stdout.write(out + '\n');
process.stdout.write(`\n[verify-native-symbols] ${failures === 0 ? 'PASS' : 'FAIL'}（日志：build/native-verify/symbols-${backendArg}.txt）\n`);
process.exit(failures === 0 ? 0 : 1);