// AndroidAIHarness — 端侧推理 JNI（llama.cpp / llama.cpp-omni 双后端）
//
// 构建宏（见 CMakeLists.txt）：
//   AIH_BACKEND_OMNI  — 源为 llama.cpp-omni：启用 MoE-SSD/LES 专属 API；
//                       未定义 = official llama.cpp（稠密/全驻留路径）。
//   AIH_WITH_MTMD     — 链接 mtmd（视觉塔）。
//
// 设计约定（与 LlamaBridge.kt 对齐）：
//   * 句柄 = Session*；注册表校验防 use-after-free。
//   * env 在 llama_model_load_from_file 之前应用（模型侧按 env 建张量布局）；
//     value 空串 = unsetenv。
//   * 生成阻塞调用线程，token 经 TokenCallback 同步回调；取消 = 原子标志，
//     每个 token 边界检查。
//   * 上下文满 → DONE_LENGTH 收尾，不做 context-shift（V4.7 有 30 层
//     recurrent GDN/SSM，seq_rm/seq_add 平移对其状态不安全）。
//   * 每轮生成结束 park 专家窗口（omni；LLAMA_MOE_PARK_WINDOW=0 时引擎侧禁用）。
//
// 符号核对：scripts/verify-native-symbols.mjs 对 third_party/ 下的**真实快照**
// 逐条查存在性 + 结构体字段 + 跨后端签名差异（2026-11-12：official master
// a243bcfb…、omni ios-omni 7863a412…）。两后端 API 已漂移，差异处一律用
// AIH_BACKEND_OMNI 宏分支，不靠「两边都能编」的假设：
//   * llama_model_params：omni 用 use_mmap/use_mlock，official 改 load_mode 枚举；
//   * llama_sampler_init_penalties：official 首参多 n_vocab；
//   * mtmd_helper_bitmap_init_from_buf：official 返回 wrapper 且多 placeholder/opt；
//   * mtmd_input_text：official 多 text_len（不设会得到空 prompt）；
//   * mtmd_context_params：image_max_slice_nums 是 omni 为 MiniCPM-V 加的扩展。
// 注意：符号核对**不等于编译通过**，本机无 NDK，C++ 仍未实编。

#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <jni.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <set>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"
#include "gguf.h"
#include "turn_checkpoint.h"

#ifdef AIH_WITH_MTMD
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#define LOG_TAG "aiharness-jni"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGw(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// ── 与 LlamaBridge.kt 对齐的常量 ─────────────────────────────────────────────
constexpr int DONE_STOP      = 0;
constexpr int DONE_LENGTH    = 1;
constexpr int DONE_CANCELLED = 2;

constexpr int GEN_OK                   = 0;
constexpr int GEN_BAD_HANDLE           = 1;
constexpr int GEN_BUSY                 = 2;
constexpr int GEN_TOKENIZE_FAILED      = 3;
constexpr int GEN_CTX_OVERFLOW         = 4;
constexpr int GEN_DECODE_FAILED        = 5;
constexpr int GEN_CALLBACK_EXCEPTION   = 6;
constexpr int GEN_VISION_UNAVAILABLE   = 7;
constexpr int GEN_INVALID_IMAGE        = 8;

constexpr int OVERFLOW_HEADROOM = 4;   // 与官方 demo 一致
constexpr int PENALTY_LAST_N    = 64;  // llama.cpp common 默认
constexpr size_t MAX_PREFIX_SNAPSHOT_BYTES = 64 * 1024 * 1024;
using aih::ACTIVE_SEQ;
using aih::is_strict_prefix;

// WP-S3-F1a 实测：CPU 后端上 FA=AUTO（等价于启用）在深 prefill 时比 FA=DISABLED 慢
// 约 3.7 倍（depth 5832），decode 基本不受影响。关闭 FA 后 KQ 中间矩阵退化为
// n_ctx * n_ubatch * n_head * 4B 的显式缓冲区，长上下文时占用内存明显增大，
// 所以只在 n_ctx 不超过阈值时关闭。实测（Qwen3.5-2B，FA 关）CPU compute buffer：
// n_ctx=16384 为 497.00 MiB，n_ctx=32768 为 602.02 MiB（超过 600 MiB 的上限），
// 因此阈值取 16384。
// （docs/evidence/v2.0/S3/F1a/fa-memory-table.txt，不在仓库内）。
constexpr int FLASH_ATTN_DISABLE_MAX_N_CTX = 16384;

struct Session {
    llama_model   * model = nullptr;
    llama_context * ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
#ifdef AIH_WITH_MTMD
    mtmd_context * vision = nullptr;
#endif
    std::atomic<bool> cancel{false};
    std::mutex gen_mutex;
    int n_ctx     = 0;
    int n_batch   = 0;
    int n_ubatch  = 0;
    int n_threads = 0;
    llama_pos n_past = 0;
    bool moe_ssd = false;

    // WP-S3-F1b 前缀快照 / 多轮复用。
    ggml_type type_k = GGML_TYPE_F16;
    ggml_type type_v = GGML_TYPE_F16;
    std::string model_path;   // 快照键的一部分（模型文件）
    // 当前 KV 中已解码的 token 序列（n_past == ctx_tokens.size()）。用于「严格延长」复用判定。
    std::vector<llama_token> ctx_tokens;
    bool turn_checkpoint_enabled = false;
    std::string cache_session_id;
    aih::TurnCheckpoint turn_checkpoint;
    // 固定前缀（system+工具）快照：key=哈希(模型文件,n_ctx,KV类型,前缀token)；只放内存。
    uint64_t prefix_snap_key = 0;
    std::vector<llama_token> prefix_snap_tokens;
    std::vector<uint8_t> prefix_snap_state;
};

bool clear_session_memory(Session & s) {
    auto * mem = llama_get_memory(s.ctx);
    if (!mem) return false;
    llama_synchronize(s.ctx);
    llama_memory_clear(mem, true);
    s.n_past = 0;
    s.ctx_tokens.clear();
    s.cache_session_id.clear();
    s.turn_checkpoint.reset();
    return true;
}

// WP-S3-F1b：FNV-1a over 前缀 token + KV 配置，作为前缀快照键。
static uint64_t prefix_key(const std::string & model_path, const std::vector<llama_token> & toks,
                           int n_ctx, ggml_type tk, ggml_type tv) {
    uint64_t h = 14695981039346656037ULL;
    auto mix = [&](uint64_t v) {
        for (int i = 0; i < 8; i++) { h ^= (v & 0xffULL); h *= 1099511628211ULL; v >>= 8; }
    };
    for (unsigned char c : model_path) { h ^= c; h *= 1099511628211ULL; }
    mix((uint64_t) model_path.size());
    mix((uint64_t) n_ctx); mix((uint64_t) tk); mix((uint64_t) tv);
    mix((uint64_t) toks.size());
    for (llama_token t : toks) mix((uint64_t)(uint32_t) t);
    return h;
}

class DecodeAbortScope {
public:
    explicit DecodeAbortScope(Session & s) : ctx(s.ctx) {
        llama_set_abort_callback(ctx, [](void * data) {
            return static_cast<Session *>(data)->cancel.load(std::memory_order_relaxed);
        }, &s);
    }
    ~DecodeAbortScope() { llama_set_abort_callback(ctx, nullptr, nullptr); }
    DecodeAbortScope(const DecodeAbortScope &) = delete;
    DecodeAbortScope & operator=(const DecodeAbortScope &) = delete;
private:
    llama_context * ctx;
};

std::mutex g_registry_mutex;
std::set<Session *> g_sessions;

Session * session_from_handle(jlong h) {
    auto * s = reinterpret_cast<Session *>(h);
    if (!s) return nullptr;
    std::lock_guard<std::mutex> lk(g_registry_mutex);
    return g_sessions.count(s) ? s : nullptr;
}

void log_callback(enum ggml_log_level level, const char * text, void * /*user*/) {
    const int prio = level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
                   : level == GGML_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN
                   : ANDROID_LOG_INFO;
    __android_log_print(prio, "llama.cpp", "%s", text);
}

void load_local_backends(const std::string & dir) {
    // Never scan ggml's default prefix: BMoE ships CPU modules for its own ABI.
    constexpr char prefix[] = "libaih-ggml-cpu-";
    std::vector<std::string> candidates;
    if (auto * entries = opendir(dir.c_str())) {
        while (auto * entry = readdir(entries)) {
            const std::string name = entry->d_name;
            if (name.compare(0, sizeof(prefix) - 1, prefix) == 0 &&
                    name.size() > sizeof(prefix) + 2 &&
                    name.compare(name.size() - 3, 3, ".so") == 0) {
                candidates.push_back(name);
            }
        }
        closedir(entries);
    }
    std::sort(candidates.begin(), candidates.end());
    std::string best;
    int best_score = 0;
    for (const auto & name : candidates) {
        const auto path = dir + "/" + name;
        void * module = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!module) {
            LOGw("CPU candidate %s: dlopen failed: %s", name.c_str(), dlerror());
            continue;
        }
        const auto score_fn = reinterpret_cast<int (*)()>(dlsym(module, "ggml_backend_score"));
        const int score = score_fn ? score_fn() : 0;
        LOGi("CPU candidate %s: score=%d", name.c_str(), score);
        dlclose(module);
        if (score > best_score) {
            best_score = score;
            best = name;
        }
    }
    if (!best.empty()) {
        const auto path = dir + "/" + best;
        if (!ggml_backend_load(path.c_str())) {
            LOGe("failed to register CPU candidate %s", best.c_str());
        }
    } else {
        // Prebuilt (Docker) stacks ship one generic CPU module instead of scored variants.
        const auto generic_cpu = dir + "/libggml-cpu.so";
        if (access(generic_cpu.c_str(), F_OK) == 0 && !ggml_backend_reg_by_name("CPU")) {
            if (!ggml_backend_load(generic_cpu.c_str())) LOGe("failed to register libggml-cpu.so");
        }
    }

    const auto hexagon = dir + "/libggml-hexagon.so";
    if (access(hexagon.c_str(), F_OK) == 0 &&
            !ggml_backend_reg_by_name("HTP") && !ggml_backend_reg_by_name("Hexagon")) {
        if (!ggml_backend_load(hexagon.c_str())) LOGw("could not register libggml-hexagon.so");
    }

    const auto opencl = dir + "/libggml-opencl.so";
    if (access(opencl.c_str(), F_OK) == 0 && !ggml_backend_reg_by_name("OpenCL")) {
        if (!ggml_backend_load(opencl.c_str())) LOGw("could not register libggml-opencl.so");
    }

    const auto vulkan = dir + "/libggml-vulkan.so";
    if (access(vulkan.c_str(), F_OK) == 0 && !ggml_backend_reg_by_name("Vulkan")) {
        if (!ggml_backend_load(vulkan.c_str())) LOGw("could not register libggml-vulkan.so");
    }
}

// ── UTF-8 半字符缓冲（官方 demo is_valid_utf8 思路的独立实现）─────────────────
// 返回 s 的最长合法 UTF-8 前缀长度；尾部不完整序列留给下一次拼接。
size_t utf8_complete_prefix(const std::string & s) {
    const size_t n = s.size();
    if (n == 0) return 0;
    // 从尾部回扫至多 3 字节，找最后一个 leading byte。
    size_t i = n;
    while (i > 0 && n - i < 4) {
        const unsigned char c = static_cast<unsigned char>(s[i - 1]);
        if ((c & 0x80) == 0) {        // ASCII：完整
            return n;
        }
        if ((c & 0xC0) == 0xC0) {     // leading byte
            const int need = (c & 0xE0) == 0xC0 ? 2
                           : (c & 0xF0) == 0xE0 ? 3
                           : (c & 0xF8) == 0xF0 ? 4 : 1;
            const size_t have = n - (i - 1);
            return have >= static_cast<size_t>(need) ? n : i - 1;
        }
        --i;                          // continuation byte，继续回扫
    }
    return n; // 全是 continuation 的异常输入：原样放行，避免死锁
}

std::string jstring_to_utf8(JNIEnv * env, jstring js) {
    if (!js) return {};
    const char * p = env->GetStringUTFChars(js, nullptr);
    std::string out(p ? p : "");
    if (p) env->ReleaseStringUTFChars(js, p);
    return out;
}

// 极简 JSON 字符串转义（模型元信息用）。
std::string json_escape(const std::string & in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += c;
                }
        }
    }
    return out;
}

#ifndef AIH_BACKEND_OMNI
bool sm8850_htp_v81 = false;

bool is_sm8850() {
    char soc[PROP_VALUE_MAX]{};
    return __system_property_get("ro.soc.model", soc) > 0 && std::strcmp(soc, "SM8850") == 0;
}

bool detect_sm8850_htp_v81(const std::string & lib_dir) {
    if (!is_sm8850() || !ggml_backend_dev_by_name("HTP0")) return false;
    // The backend reads this override at registration, so check it at nativeInit.
    if (const char * override_arch = getenv("GGML_HEXAGON_ARCH")) {
        if (*override_arch == 'v' || *override_arch == 'V') ++override_arch;
        char * end = nullptr;
        if (std::strtoul(override_arch, &end, 0) != 81 || *end != '\0') return false;
    }
    using QueryArch = int (*)(int, int *);
    auto query = reinterpret_cast<QueryArch>(dlsym(RTLD_DEFAULT, "htpdrv_get_arch"));
    void * module = nullptr;
    if (!query) {
        const std::string name = lib_dir.empty() ? "libggml-hexagon.so" : lib_dir + "/libggml-hexagon.so";
        module = dlopen(name.c_str(), RTLD_NOW | RTLD_NOLOAD);
        if (module) query = reinterpret_cast<QueryArch>(dlsym(module, "htpdrv_get_arch"));
    }
    constexpr int cdsp_domain = 3;
    int arch = 0;
    const bool supported = query && query(cdsp_domain, &arch) == 0 && arch == 81;
    if (module) dlclose(module);
    return supported;
}

bool use_sm8850_qwen35_profile(const std::string & path, int n_ctx, int n_batch, int n_ubatch) {
    if (n_ctx > 8192 || n_batch != 512 || n_ubatch != 512 || !is_sm8850()) return false;
    // Inspect metadata only. Do not identify imported models by their filenames.
    const std::unique_ptr<gguf_context, decltype(&gguf_free)> header(
            gguf_init_from_file(path.c_str(), {true, nullptr}), gguf_free);
    if (!header) return false;
    const auto arch = gguf_find_key(header.get(), "general.architecture");
    if (arch < 0 || gguf_get_kv_type(header.get(), arch) != GGUF_TYPE_STRING ||
            std::strcmp(gguf_get_val_str(header.get(), arch), "qwen35") != 0) {
        return false;
    }
    const auto matches = [&](const char * key, uint32_t expected) {
        const auto idx = gguf_find_key(header.get(), key);
        return idx >= 0 && gguf_get_kv_type(header.get(), idx) == GGUF_TYPE_UINT32 &&
                gguf_get_val_u32(header.get(), idx) == expected;
    };
    return matches("general.file_type", LLAMA_FTYPE_MOSTLY_Q4_K_M) &&
            matches("qwen35.block_count", 32) && matches("qwen35.embedding_length", 2560);
}
#endif

std::string meta_str(const llama_model * model, const char * key) {
    char buf[256];
    if (llama_model_meta_val_str(model, key, buf, sizeof(buf)) < 0) return "";
    return std::string(buf);
}

} // namespace

// ── 生命周期 ─────────────────────────────────────────────────────────────────

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeInit(JNIEnv * env, jobject, jstring jlib_dir) {
    llama_log_set(log_callback, nullptr);
    const std::string dir = jstring_to_utf8(env, jlib_dir);
    if (!dir.empty()) {
        // FastRPC resolves the DSP skel by path, including for a linked Hexagon backend.
        const char * prev = getenv("ADSP_LIBRARY_PATH");
        std::string adsp = dir;
        if (prev && *prev) adsp += ";" + std::string(prev);
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);
        load_local_backends(dir);
    }
    llama_backend_init();
    // Release ggml suppresses its loader log. Resolve an entry point from
    // the registered CPU backend to identify the module actually in use.
    auto * cpu_reg = ggml_backend_reg_by_name("CPU");
    if (cpu_reg) {
        auto * proc = ggml_backend_reg_get_proc_address(cpu_reg, "ggml_backend_set_n_threads");
        Dl_info info{};
        if (proc && dladdr(proc, &info) && info.dli_fname) {
            const char * slash = std::strrchr(info.dli_fname, '/');
            LOGi("CPU backend: %s", slash ? slash + 1 : info.dli_fname);
        }
    } else {
        LOGw("no CPU backend registered");
    }
#ifndef AIH_BACKEND_OMNI
    sm8850_htp_v81 = detect_sm8850_htp_v81(dir);
#endif
    LOGi("backend init done; regs=%zu; backend=%s", ggml_backend_reg_count(),
#ifdef AIH_BACKEND_OMNI
         "omni"
#else
         "official"
#endif
    );
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeCapabilities(JNIEnv * env, jobject) {
    const char * json =
        "{"
        "\"backend\":\""
#ifdef AIH_BACKEND_OMNI
        "omni"
#else
        "official"
#endif
        "\",\"moeSsd\":"
#ifdef AIH_BACKEND_OMNI
        "true"
#else
        "false"
#endif
        ",\"mtmd\":"
#ifdef AIH_WITH_MTMD
        "true"
#else
        "false"
#endif
        ",\"hexagon\":"
#ifdef AIH_WITH_HEXAGON
        "true"
#else
        "false"
#endif
        ",\"prefixCache\":true,\"chatCache\":true}";
    return env->NewStringUTF(json);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeDevices(JNIEnv * env, jobject) {
    // 枚举所有 ggml 后端设备（跨注册表），供上层做 NPU 优先 / CPU 降级选择。
    // 用全局设备枚举 API（official 与 omni 快照都有，已核 ggml-backend.h）：
    //   ggml_backend_dev_count / ggml_backend_dev_get / _name / _description / _memory / _type。
    // Hexagon 设备：name=HTP0[:N]、description="Hexagon"、type=GPU（ggml-hexagon.cpp:2996-3016）。
    // 设备名/描述均为后端受控 ASCII，无需 JSON 转义。
    std::string json = "[";
    const size_t n = ggml_backend_dev_count();
    for (size_t i = 0; i < n; i++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!dev) continue;
        const char * name = ggml_backend_dev_name(dev);
        const char * desc = ggml_backend_dev_description(dev);
        size_t free_b = 0, total_b = 0;
        ggml_backend_dev_memory(dev, &free_b, &total_b);
        const char * type = "unknown";
        switch (ggml_backend_dev_type(dev)) {
            case GGML_BACKEND_DEVICE_TYPE_CPU:   type = "cpu";   break;
            case GGML_BACKEND_DEVICE_TYPE_GPU:   type = "gpu";   break;
            case GGML_BACKEND_DEVICE_TYPE_IGPU:  type = "igpu";  break;
            case GGML_BACKEND_DEVICE_TYPE_ACCEL: type = "accel"; break;
            case GGML_BACKEND_DEVICE_TYPE_META:  type = "meta";  break;
        }
        if (json.size() > 1) json += ",";
        json += "{\"name\":\"";        json += name ? name : "";
        json += "\",\"description\":\""; json += desc ? desc : "";
        json += "\",\"type\":\"";      json += type;
        json += "\",\"freeMb\":";      json += std::to_string(free_b / (1024 * 1024));
        json += ",\"totalMb\":";       json += std::to_string(total_b / (1024 * 1024));
        json += "}";
    }
    json += "]";
    LOGi("nativeDevices: %zu device(s)", n);
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeShutdown(JNIEnv *, jobject) {
    llama_backend_free();
}

// ── 模型加载 ─────────────────────────────────────────────────────────────────

// Preserve the handle-or-zero ABI. The Kotlin bridge reads this immediately on
// the same thread after a failed call; separate loads cannot overwrite it.
enum class ModelLoadFailure : jint { None = 0, CpuBackend = 1, ModelFile = 2, Context = 3, Device = 4 };
static thread_local ModelLoadFailure last_model_load_failure = ModelLoadFailure::None;

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeLastModelLoadFailure(JNIEnv *, jobject) {
    return static_cast<jint>(last_model_load_failure);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadModelOnDevice(
        JNIEnv * env, jobject,
        jstring jmodel_path, jstring jexperts_dir,
        jint slot_bank, jint n_ctx, jint n_threads, jint n_threads_batch, jint n_batch, jint n_ubatch,
        jboolean use_mmap, jboolean use_mlock, jint n_gpu_layers, jstring jdevice_name,
        jobjectArray jenv_keys, jobjectArray jenv_values) {

    last_model_load_failure = ModelLoadFailure::None;
    const bool cpu_policy = n_gpu_layers == 0;
    const std::string device_name = jstring_to_utf8(env, jdevice_name);
    const char * route = cpu_policy ? "CPU" : device_name.empty() ? "offload" : device_name.c_str();
    LOGi("model load attempt: route=%s n_gpu_layers=%d", route, n_gpu_layers);
    if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) {
        last_model_load_failure = ModelLoadFailure::CpuBackend;
        LOGe("model load failed: route=%s stage=cpu_backend", route);
        return 0;
    }
    const std::string model_path = jstring_to_utf8(env, jmodel_path);
    const std::string experts_dir = jstring_to_utf8(env, jexperts_dir);

    // env 必须先于模型加载：模型侧按 LLAMA_MOE_DECODE_WINDOW / WINDOW_MAX_ROWS
    // 建张量布局（llama-model.cpp moe_decode_window()）。
    const jsize n_env = jenv_keys ? env->GetArrayLength(jenv_keys) : 0;
    for (jsize i = 0; i < n_env; i++) {
        auto * jk = (jstring) env->GetObjectArrayElement(jenv_keys, i);
        auto * jv = (jstring) env->GetObjectArrayElement(jenv_values, i);
        const std::string k = jstring_to_utf8(env, jk);
        const std::string v = jstring_to_utf8(env, jv);
        if (v.empty()) {
            unsetenv(k.c_str());
        } else {
            setenv(k.c_str(), v.c_str(), 1);
        }
        env->DeleteLocalRef(jk);
        env->DeleteLocalRef(jv);
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers;
    // A null list retains upstream enumeration for callers of the old JNI ABI.
    ggml_backend_dev_t selected_devices[] = { nullptr, nullptr };
    if (cpu_policy) {
        mp.devices = selected_devices;
    } else if (jdevice_name) {
        selected_devices[0] = ggml_backend_dev_by_name(device_name.c_str());
        if (!selected_devices[0]) {
            last_model_load_failure = ModelLoadFailure::Device;
            LOGe("model load failed: route=%s stage=device", route);
            return 0;
        }
        mp.devices = selected_devices;
        mp.split_mode = LLAMA_SPLIT_MODE_NONE;
        mp.main_gpu = 0;
    }
    bool tuned = false;
#ifdef AIH_BACKEND_OMNI
    mp.use_mmap     = use_mmap;
    mp.use_mlock    = use_mlock;
#else
    const bool opencl = device_name == "GPUOpenCL";
    const bool hexagon = device_name.rfind("HTP", 0) == 0;
    // Use the measured profile for the routed dense path with its tested batch and context.
    tuned = jdevice_name && (cpu_policy || opencl || hexagon) && !use_mlock && experts_dir.empty() &&
            use_sm8850_qwen35_profile(model_path, n_ctx, n_batch, n_ubatch);
    const bool mmap_weights = use_mmap && !(tuned && (cpu_policy || opencl));
    mp.load_mode = mmap_weights
            ? (use_mlock ? LLAMA_LOAD_MODE_MMAP_MLOCK : LLAMA_LOAD_MODE_MMAP)
            : (use_mlock ? LLAMA_LOAD_MODE_MLOCK : LLAMA_LOAD_MODE_NONE);
    LOGi("model load policy: route=%s tuned=%d mmap=%d n_batch=%d n_ubatch=%d",
         route, tuned, mmap_weights, n_batch, n_ubatch);
#endif

    bool moe_ssd = false;
#ifdef AIH_BACKEND_OMNI
    if (!experts_dir.empty()) {
        // fork 独有：两字段必须同时设置（llama.h:318-321）。
        mp.moe_experts_path = experts_dir.c_str();
        mp.moe_slot_bank    = slot_bank;
        moe_ssd = true;
        LOGi("MoE-SSD: slot_bank=%d", slot_bank);
    }
#else
    if (!experts_dir.empty()) {
        LOGw("official backend ignores expertsDir (no MoE-SSD support)");
    }
#endif

    llama_model * model = llama_model_load_from_file(model_path.c_str(), mp);
    if (!model) {
        last_model_load_failure = ModelLoadFailure::ModelFile;
        LOGe("model load failed: route=%s stage=model", route);
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx           = static_cast<uint32_t>(n_ctx);
    cp.n_batch         = static_cast<uint32_t>(n_batch);
    cp.n_ubatch        = static_cast<uint32_t>(n_ubatch > 0 ? n_ubatch : n_batch);
    cp.n_threads       = n_threads;
    cp.n_threads_batch = n_threads_batch;
    const auto defaults = llama_context_default_params();
    // WP-S3-F1a/F1b 策略只用于 CPU；NPU offload 下非 FA / q8_0-K attention 会回退到 CPU，
    // splits 2 -> 14，因此 offload 必须保留 llama.cpp 默认值（FA=AUTO、K/V=f16）。
    // CPU 上的分档量化（决定记录 2026-11-21）：
    //   n_ctx <= 16384：K=q8_0、V=f16、FA 关（f16 的 V 不要求 FA）；
    //   n_ctx >  16384：K=q8_0、V=q8_0、FA 开（量化 V 要求 FA，不允许 AUTO 将其关掉）。
    if (cpu_policy) {
        cp.offload_kqv = false;
        cp.op_offload = false;
        cp.flash_attn_type = (n_ctx <= FLASH_ATTN_DISABLE_MAX_N_CTX)
            ? LLAMA_FLASH_ATTN_TYPE_DISABLED
            : LLAMA_FLASH_ATTN_TYPE_ENABLED;
        cp.type_k = GGML_TYPE_Q8_0;
        cp.type_v = (n_ctx <= FLASH_ATTN_DISABLE_MAX_N_CTX) ? GGML_TYPE_F16 : GGML_TYPE_Q8_0;
    } else {
        cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        cp.type_k = defaults.type_k;
        cp.type_v = defaults.type_v;
    }
    auto baseline = cp;
    bool q8_pair = false;
    bool turn_checkpoint = false;
#ifndef AIH_BACKEND_OMNI
    const bool dense_qwen35 = meta_str(model, "general.architecture") == "qwen35" && llama_model_is_hybrid(model);
    // Enable paired Q8 on the measured 256-wide dense family. llama.cpp also
    // validates each layer's head dimensions against the quantization block size.
    const bool supported_heads = dense_qwen35 &&
            meta_str(model, "qwen35.attention.key_length") == "256" &&
            meta_str(model, "qwen35.attention.value_length") == "256";
    const char * device_desc = opencl && selected_devices[0] ? ggml_backend_dev_description(selected_devices[0]) : nullptr;
    const bool adreno840 = is_sm8850() && device_desc && std::strcmp(device_desc, "QUALCOMM Adreno(TM) 840") == 0;
    const bool q8_route = cpu_policy ||
            (device_name == "HTP0" && sm8850_htp_v81 && n_ctx <= 200000) ||
            (adreno840 && n_ctx <= 8192);
    q8_pair = supported_heads && n_ctx > 0 && n_ctx <= llama_model_n_ctx_train(model) && q8_route;
    turn_checkpoint = dense_qwen35;
    // A dense Qwen3.5 route outside the paired-Q8 policy uses F16 for both caches.
    if (dense_qwen35) {
        baseline.type_k = defaults.type_k;
        baseline.type_v = defaults.type_v;
        if (baseline.flash_attn_type == LLAMA_FLASH_ATTN_TYPE_ENABLED) {
            baseline.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        }
    }
#endif
    if (tuned) baseline.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    cp = baseline;
    if (q8_pair) {
        cp.type_k = cp.type_v = GGML_TYPE_Q8_0;
        cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    }
    if (turn_checkpoint) {
        cp.n_seq_max = 2;
        cp.kv_unified = true;
    }
    llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx && turn_checkpoint) {
        LOGw("context init failed: route=%s n_ctx=%d; retrying without turn checkpoint", route, n_ctx);
        turn_checkpoint = false;
        cp.n_seq_max = defaults.n_seq_max;
        cp.kv_unified = defaults.kv_unified;
        ctx = llama_init_from_model(model, cp);
    }
    if (!ctx) {
        LOGw("context init failed: route=%s n_ctx=%d; retrying with default KV types", route, n_ctx);
        cp = baseline;
        cp.type_k = defaults.type_k;
        cp.type_v = defaults.type_v;
        if (cp.flash_attn_type == LLAMA_FLASH_ATTN_TYPE_ENABLED) cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        ctx = llama_init_from_model(model, cp);
    }
    if (!ctx) {
        last_model_load_failure = ModelLoadFailure::Context;
        LOGe("model load failed: route=%s stage=context n_ctx=%d", route, n_ctx);
        llama_model_free(model);
        return 0;
    }

    LOGi("flash_attn: n_ctx=%d threshold=%d policy=%s mode=%s", n_ctx, FLASH_ATTN_DISABLE_MAX_N_CTX,
         cpu_policy ? "cpu" : "offload", llama_flash_attn_type_name(cp.flash_attn_type));
    LOGi("kv-cache: n_ctx=%d policy=%s type_k=%s type_v=%s route=%s fa=%s turn_checkpoint=%d n_ctx_seq=%u",
         n_ctx, cpu_policy ? "cpu" : "offload", ggml_type_name(cp.type_k), ggml_type_name(cp.type_v),
         route, llama_flash_attn_type_name(cp.flash_attn_type), turn_checkpoint, llama_n_ctx_seq(ctx));

    auto * s = new Session();
    s->model     = model;
    s->ctx       = ctx;
    s->vocab     = llama_model_get_vocab(model);
    s->n_ctx     = n_ctx;
    s->n_batch   = n_batch;
    s->n_ubatch  = n_ubatch > 0 ? n_ubatch : n_batch;
    s->n_threads = n_threads;
    s->moe_ssd   = moe_ssd;
    s->type_k    = cp.type_k;
    s->type_v    = cp.type_v;
    s->turn_checkpoint_enabled = turn_checkpoint;
    s->model_path = model_path;
    {
        std::lock_guard<std::mutex> lk(g_registry_mutex);
        g_sessions.insert(s);
    }
    LOGi("model loaded: handle=%p n_ctx_train=%d threads=%d batch_threads=%d",
         (void *) s, llama_model_n_ctx_train(model), n_threads, n_threads_batch);
    return reinterpret_cast<jlong>(s);
}

// Preserve both existing JNI descriptors for instrumentation and prebuilt callers.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadModelWithBatchThreads(
        JNIEnv * env, jobject self, jstring jmodel_path, jstring jexperts_dir,
        jint slot_bank, jint n_ctx, jint n_threads, jint n_threads_batch, jint n_batch, jint n_ubatch,
        jboolean use_mmap, jboolean use_mlock, jint n_gpu_layers,
        jobjectArray jenv_keys, jobjectArray jenv_values) {
    return Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadModelOnDevice(
            env, self, jmodel_path, jexperts_dir, slot_bank, n_ctx, n_threads, n_threads_batch,
            n_batch, n_ubatch, use_mmap, use_mlock, n_gpu_layers, nullptr, jenv_keys, jenv_values);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadModel(
        JNIEnv * env, jobject self, jstring jmodel_path, jstring jexperts_dir,
        jint slot_bank, jint n_ctx, jint n_threads, jint n_batch, jint n_ubatch,
        jboolean use_mmap, jboolean use_mlock, jint n_gpu_layers,
        jobjectArray jenv_keys, jobjectArray jenv_values) {
    return Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadModelWithBatchThreads(
            env, self, jmodel_path, jexperts_dir, slot_bank, n_ctx, n_threads, n_threads,
            n_batch, n_ubatch, use_mmap, use_mlock, n_gpu_layers, jenv_keys, jenv_values);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeLoadMmproj(
        JNIEnv * env, jobject, jlong handle, jstring jpath, jint max_slice_nums, jint n_threads) {
#ifdef AIH_WITH_MTMD
    Session * s = session_from_handle(handle);
    if (!s || !s->model) return 1;
    const std::string path = jstring_to_utf8(env, jpath);

    mtmd_context_params mp = mtmd_context_params_default();
    mp.use_gpu             = false;   // 与官方 demo 一致：视觉塔走 CPU
    mp.print_timings       = false;
    mp.n_threads           = n_threads;
#ifdef AIH_BACKEND_OMNI
    mp.image_max_slice_nums = max_slice_nums;
#else
    // 切片上限是 fork 为 MiniCPM-V 加的扩展，官方 mtmd 没有这个字段。
    // 不静默吞掉：记日志，让上层知道这个旋钮在本后端无效。
    LOGw("official mtmd has no image_max_slice_nums; requested %d ignored", max_slice_nums);
#endif

    if (s->vision) {
        mtmd_free(s->vision);
        s->vision = nullptr;
    }
    s->vision = mtmd_init_from_file(path.c_str(), s->model, mp);
    if (!s->vision) {
        LOGe("mtmd_init_from_file failed: %s", path.c_str());
        return 2;
    }
    LOGi("mmproj loaded: vision=%s slices<=%d",
         mtmd_support_vision(s->vision) ? "yes" : "no", max_slice_nums);
    return 0;
#else
    (void) env; (void) handle; (void) jpath; (void) max_slice_nums; (void) n_threads;
    LOGw("mtmd not built (AIH_WITH_MTMD off)");
    return 2;
#endif
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeModelInfo(JNIEnv * env, jobject, jlong handle) {
    Session * s = session_from_handle(handle);
    if (!s || !s->model) return env->NewStringUTF("{}");

    const llama_model * m = s->model;
    const std::string arch = meta_str(m, "general.architecture");
    char desc[256];
    llama_model_desc(m, desc, sizeof(desc));

    // fork 公开头没有 llama_model_n_expert()：走通用元数据 API（09 分册 §5.3）。
    const std::string expert_count = arch.empty() ? "" : meta_str(m, (arch + ".expert_count").c_str());
    const std::string expert_used  = arch.empty() ? "" : meta_str(m, (arch + ".expert_used_count").c_str());
    const std::string ctx_train    = arch.empty() ? "" : meta_str(m, (arch + ".context_length").c_str());

    std::string json = "{";
    json += "\"arch\":\"" + json_escape(arch) + "\"";
    json += ",\"desc\":\"" + json_escape(desc) + "\"";
    json += ",\"nParams\":" + std::to_string(llama_model_n_params(m));
    json += ",\"modelBytes\":" + std::to_string(llama_model_size(m));
    json += ",\"nCtxTrain\":" + std::to_string(llama_model_n_ctx_train(m));
    json += ",\"nCtx\":" + std::to_string(s->n_ctx);
    json += ",\"nPast\":" + std::to_string(s->n_past);
    json += ",\"moeSsd\":" + std::string(s->moe_ssd ? "true" : "false");
    if (!expert_count.empty()) json += ",\"expertCount\":" + expert_count;
    if (!expert_used.empty())  json += ",\"expertUsedCount\":" + expert_used;
    if (!ctx_train.empty())    json += ",\"contextLength\":" + ctx_train;
    json += "}";
    return env->NewStringUTF(json.c_str());
}

// ── 图像 prefill ─────────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativePrefillImage(
        JNIEnv * env, jobject, jlong handle, jbyteArray jdata) {
#ifdef AIH_WITH_MTMD
    Session * s = session_from_handle(handle);
    if (!s || !s->vision) return 1;

    const jsize len = env->GetArrayLength(jdata);
    std::vector<unsigned char> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(jdata, 0, len, reinterpret_cast<jbyte *>(buf.data()));

#ifdef AIH_BACKEND_OMNI
    mtmd_bitmap * bitmap = mtmd_helper_bitmap_init_from_buf(s->vision, buf.data(), buf.size());
#else
    // 官方 master 返回 wrapper{bitmap, video_ctx}，并多了 placeholder/opt 两参。
    // placeholder=false → 正常解码并算 SHA-256 作缓存 id。
    const mtmd_helper_bitmap_wrapper wrapped = mtmd_helper_bitmap_init_from_buf(
            s->vision, buf.data(), buf.size(), false, mtmd_helper_init_opt_default());
    mtmd_bitmap * bitmap = wrapped.bitmap;
    // 图片路径不会产出 video_ctx；真出现说明输入被当成视频，v0 不支持，直接释放。
    if (wrapped.video_ctx) {
        LOGw("unexpected video_ctx from image buffer; releasing");
        mtmd_helper_video_free(wrapped.video_ctx);
    }
#endif
    if (!bitmap) {
        LOGe("bitmap decode failed (%d bytes)", (int) len);
        return 2;
    }

    // 文本只有媒体占位符；视觉 token 由 mtmd_helper_eval_chunks 打进 KV。
    mtmd_input_text text{};
    // Image embeddings make the active sequence ineligible for text history reuse.
    if (s->turn_checkpoint_enabled && !s->turn_checkpoint.discard(s->ctx)) {
        mtmd_bitmap_free(bitmap);
        clear_session_memory(*s);
        return 4;
    }
    s->ctx_tokens.clear();
    s->cache_session_id.clear();
    text.text        = mtmd_default_marker();
    text.add_special = s->n_past == 0;
    text.parse_special = true;
#ifndef AIH_BACKEND_OMNI
    // 官方 master 用 (text, text_len) 构造 std::string（mtmd.cpp:1446），
    // 留 0 会得到空 prompt，占位符丢失 → 视觉 token 不进 KV。
    text.text_len = strlen(text.text);
#endif

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    // 声明成 const mtmd_bitmap *[]：omni 收 mtmd_bitmap**，official 收
    // const mtmd_bitmap * const*，前者到后者是合法的限定转换，两边都能编。
    const mtmd_bitmap * bitmaps[] = { bitmap };
    const int32_t tok_res = mtmd_tokenize(s->vision, chunks, &text, bitmaps, 1);
    if (tok_res != 0) {
        LOGe("mtmd_tokenize failed: %d", tok_res);
        mtmd_input_chunks_free(chunks);
        mtmd_bitmap_free(bitmap);
        return 3;
    }

    llama_pos new_past = 0;
    const int32_t eval_res = mtmd_helper_eval_chunks(
            s->vision, s->ctx, chunks, s->n_past, 0, s->n_batch, true, &new_past);
    mtmd_input_chunks_free(chunks);
    mtmd_bitmap_free(bitmap);
    if (eval_res != 0) {
        LOGe("mtmd_helper_eval_chunks failed: %d", eval_res);
        return 4;
    }
    s->n_past = new_past;
    LOGi("image prefilled: n_past=%d", (int) s->n_past);
    return 0;
#else
    (void) env; (void) handle; (void) jdata;
    return 1;
#endif
}

// ── 流式生成 ─────────────────────────────────────────────────────────────────

namespace {

// JNI's *StringUTF* functions use modified UTF-8; llama.cpp uses standard UTF-8.
class GenerationStrings {
public:
    explicit GenerationStrings(JNIEnv * env) : env(env), cls(env->FindClass("java/lang/String")) {
        if (!cls) return;
        charset = env->NewStringUTF("UTF-8");
        if (!charset) return;
        get_bytes = env->GetMethodID(cls, "getBytes", "(Ljava/lang/String;)[B");
        if (get_bytes) ctor = env->GetMethodID(cls, "<init>", "([BLjava/lang/String;)V");
    }

    bool ready() const { return ctor != nullptr; }

    std::string encode(jstring text) const {
        if (!text) return {};
        auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(text, get_bytes, charset));
        if (!bytes || env->ExceptionCheck()) return {};
        const jsize len = env->GetArrayLength(bytes);
        std::string out(static_cast<size_t>(len), '\0');
        if (len > 0) env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(out.data()));
        env->DeleteLocalRef(bytes);
        return out;
    }

    jstring decode(const char * data, jsize len) const {
        jbyteArray bytes = env->NewByteArray(len);
        if (!bytes) return nullptr;
        env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(data));
        auto text = static_cast<jstring>(env->NewObject(cls, ctor, bytes, charset));
        env->DeleteLocalRef(bytes);
        return text;
    }

private:
    JNIEnv * env;
    jclass cls;
    jstring charset = nullptr;
    jmethodID get_bytes = nullptr;
    jmethodID ctor = nullptr;
};

void save_prefix_snapshot(Session & s, const std::vector<llama_token> & pfx, uint64_t key) {
    const size_t sz = llama_state_seq_get_size(s.ctx, 0);
    if (sz == 0 || sz > MAX_PREFIX_SNAPSHOT_BYTES) {
        LOGw("snapshot skipped: bytes=%zu limit=%zu", sz, MAX_PREFIX_SNAPSHOT_BYTES);
        return;
    }
    try {
        // Avoid holding two full snapshots when replacing a smaller snapshot.
        if (sz > s.prefix_snap_state.capacity()) std::vector<uint8_t>().swap(s.prefix_snap_state);
        s.prefix_snap_state.resize(sz);
        const size_t got = llama_state_seq_get_data(s.ctx, s.prefix_snap_state.data(), sz, 0);
        if (got == sz) {
            s.prefix_snap_tokens = pfx;
            s.prefix_snap_key = key;
            LOGi("snapshot saved: pfx=%zu bytes=%zu key=%016llx", pfx.size(), got,
                 (unsigned long long) key);
            return;
        }
        LOGw("snapshot capture failed: expected=%zu got=%zu", sz, got);
    } catch (const std::bad_alloc &) {
        LOGw("snapshot allocation failed; continuing without snapshot");
    }
    std::vector<uint8_t>().swap(s.prefix_snap_state);
}

#ifdef AIH_WITH_MTMD
using VisionChunks = std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)>;
using VisionBitmap = std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)>;

int tokenize_vision(Session & s, JNIEnv * env, const GenerationStrings & strings, const std::string & prompt,
                    jobjectArray paths, mtmd_input_chunks * chunks) {
    std::vector<VisionBitmap> images;
    std::vector<const mtmd_bitmap *> bitmaps;
    const jsize count = env->GetArrayLength(paths);
    if (count == 0) return GEN_INVALID_IMAGE;
    images.reserve(count);
    bitmaps.reserve(count);
    for (jsize i = 0; i < count && !s.cancel.load(); ++i) {
        auto jpath = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;
        const std::string path = strings.encode(jpath);
        env->DeleteLocalRef(jpath);
        if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;
        if (path.empty() || path.find('\0') != std::string::npos) return GEN_INVALID_IMAGE;
#ifdef AIH_BACKEND_OMNI
        auto * bitmap = mtmd_helper_bitmap_init_from_file(s.vision, path.c_str());
        images.emplace_back(bitmap, mtmd_bitmap_free);
#else
        const auto media = mtmd_helper_bitmap_init_from_file(s.vision, path.c_str(), false, mtmd_helper_init_opt_default());
        auto * bitmap = media.bitmap;
        images.emplace_back(bitmap, mtmd_bitmap_free);
        if (media.video_ctx) {
            mtmd_helper_video_free(media.video_ctx);
            return GEN_INVALID_IMAGE;
        }
#endif
        if (!bitmap || mtmd_bitmap_is_audio(bitmap)) return GEN_INVALID_IMAGE;
        bitmaps.push_back(bitmap);
    }
    if (s.cancel.load()) return GEN_OK;

    mtmd_input_text text{};
    text.text = prompt.c_str();
    text.add_special = true;
    text.parse_special = true;
#ifndef AIH_BACKEND_OMNI
    text.text_len = prompt.size();
#endif
    const int rc = mtmd_tokenize(s.vision, chunks, &text, bitmaps.data(), bitmaps.size());
    if (rc != 0) return GEN_TOKENIZE_FAILED;

    const size_t n_chunks = mtmd_input_chunks_size(chunks);
    bool has_image = false;
    for (size_t i = 0; i < n_chunks; ++i) {
        has_image |= mtmd_input_chunk_get_type(mtmd_input_chunks_get(chunks, i)) == MTMD_INPUT_CHUNK_TYPE_IMAGE;
    }
    if (!has_image || mtmd_input_chunk_get_type(mtmd_input_chunks_get(chunks, n_chunks - 1)) != MTMD_INPUT_CHUNK_TYPE_TEXT) {
        return GEN_TOKENIZE_FAILED;
    }
    return GEN_OK;
}
#endif

// A non-null image array selects full-prompt MTMD prefill. A non-null prefix selects text cache reuse.
int generate(JNIEnv * env, jlong handle, jstring jprefix, jstring jprompt, jint n_predict,
             jfloat temp, jint top_k, jfloat top_p, jfloat repeat_penalty, jint seed, jobject jcallback,
             jstring jsession_id = nullptr, jstring jgeneration_suffix = nullptr, jobjectArray jimages = nullptr) {
    Session * s = session_from_handle(handle);
    if (!s || !s->ctx) return GEN_BAD_HANDLE;

    std::unique_lock<std::mutex> lock(s->gen_mutex, std::try_to_lock);
    if (!lock.owns_lock()) return GEN_BUSY;

    s->cancel.store(false);
    const GenerationStrings strings(env);
    if (!strings.ready()) return GEN_CALLBACK_EXCEPTION;
    const std::string prompt = strings.encode(jprompt);
    if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;
    const std::string prefix = strings.encode(jprefix);
    if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;
    const std::string session_id = strings.encode(jsession_id);
    if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;
    const std::string generation_suffix = strings.encode(jgeneration_suffix);
    if (env->ExceptionCheck()) return GEN_CALLBACK_EXCEPTION;

    jclass cb_cls = env->GetObjectClass(jcallback);
    jmethodID m_token = env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)V");
    jmethodID m_done  = env->GetMethodID(cb_cls, "onDone", "(III)V");
    jmethodID m_error = env->GetMethodID(cb_cls, "onError", "(Ljava/lang/String;)V");
    if (!m_token || !m_done || !m_error) {
        env->DeleteLocalRef(cb_cls);
        return GEN_CALLBACK_EXCEPTION;
    }

    auto emit_error = [&](const char * msg) {
        LOGe("generate: %s", msg);
        jstring jm = env->NewStringUTF(msg);
        env->CallVoidMethod(jcallback, m_error, jm);
        env->DeleteLocalRef(jm);
    };

    auto emit_token = [&](const char * data, size_t len) {
        jstring jt = strings.decode(data, static_cast<jsize>(len));
        if (jt) {
            env->CallVoidMethod(jcallback, m_token, jt);
            env->DeleteLocalRef(jt);
        }
        if (!env->ExceptionCheck()) return true;
        env->ExceptionClear();
        return false;
    };

    // ── tokenize ──
    auto tokenize = [&](const std::string & text, bool add_special, std::vector<llama_token> & out) -> bool {
        int32_t need = llama_tokenize(s->vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, add_special, true);
        if (need < 0) need = -need;
        if (need <= 0) { out.clear(); return text.empty(); }
        out.resize(static_cast<size_t>(need));
        int32_t n = llama_tokenize(s->vocab, text.c_str(), (int32_t) text.size(), out.data(), need, add_special, true);
        if (n < 0) return false;
        out.resize(static_cast<size_t>(n));
        return true;
    };

    const bool vision = jimages != nullptr;
    const bool cached = jprefix != nullptr;
    const bool scoped = cached && jsession_id != nullptr;
    const auto ctx_limit = static_cast<size_t>(s->n_ctx);
    size_t n_tokens = 0;
    size_t vision_token_limit = 0;
    std::vector<llama_token> full;
#ifdef AIH_WITH_MTMD
    VisionChunks chunks(nullptr, mtmd_input_chunks_free);
#endif
    if (vision) {
#ifdef AIH_WITH_MTMD
        if (!s->vision || !mtmd_support_vision(s->vision)) return GEN_VISION_UNAVAILABLE;
        if (!clear_session_memory(*s)) {
            emit_error("cannot reset context memory for vision");
            return GEN_DECODE_FAILED;
        }
        chunks.reset(mtmd_input_chunks_init());
        const int rc = tokenize_vision(*s, env, strings, prompt, jimages, chunks.get());
        if (rc != GEN_OK) {
            if (!env->ExceptionCheck()) {
                emit_error(rc == GEN_INVALID_IMAGE ? "cannot load image for vision" : "cannot tokenize mixed prompt");
            }
            return rc;
        }
        n_tokens = mtmd_helper_get_n_tokens(chunks.get());
        const auto n_pos = mtmd_helper_get_n_pos(chunks.get());
        // M-RoPE may use fewer positions than there are KV entries.
        const auto cap = std::min(ctx_limit, static_cast<size_t>(llama_n_ctx_seq(s->ctx)));
        if (!s->cancel.load() && (n_pos <= 0 || std::max(n_tokens, static_cast<size_t>(n_pos)) + OVERFLOW_HEADROOM >= cap)) {
            emit_error("mixed prompt does not fit context");
            return GEN_CTX_OVERFLOW;
        }
        vision_token_limit = cap;
#else
        return GEN_VISION_UNAVAILABLE;
#endif
    } else {
        if (!cached) {
            if (s->turn_checkpoint_enabled && !s->turn_checkpoint.discard(s->ctx)) {
                clear_session_memory(*s);
                emit_error("cannot discard turn checkpoint");
                return GEN_DECODE_FAILED;
            }
            s->ctx_tokens.clear();
            s->cache_session_id.clear();
        }
        if (!tokenize(prompt, cached || s->n_past == 0, full) || full.empty()) {
            emit_error("tokenize failed");
            return GEN_TOKENIZE_FAILED;
        }
        n_tokens = full.size();
        if ((cached ? 0 : s->n_past) + n_tokens + OVERFLOW_HEADROOM >= ctx_limit) {
            emit_error("prompt does not fit context (prompt >= n_ctx); start a new session");
            return GEN_CTX_OVERFLOW;
        }
    }
    std::vector<llama_token> pfx;
    // prefix 必须是 prompt 的字符串前缀；否则不缓存（不会拿错误快照拼接）。
    const bool str_prefix = !prefix.empty() && prefix.size() < prompt.size() &&
                            prompt.compare(0, prefix.size(), prefix) == 0;
    if (!prefix.empty() && !str_prefix) LOGw("gen-cache: prefix is not a string prefix of prompt; cache skipped");
    if (str_prefix && !tokenize(prefix, true, pfx)) pfx.clear();
    // 前缀必须是 full 的严格前缀，否则不缓存（回退完全重建）。
    const int pfx_len = is_strict_prefix(pfx, full) ? (int) pfx.size() : 0;

#ifdef AIH_WITH_MTMD
    // Keep the active sequence empty even after partial prefill, cancellation or callback failure.
    auto clear_vision = [vision](Session * session) { if (vision) clear_session_memory(*session); };
    const std::unique_ptr<Session, decltype(clear_vision)> vision_cleanup(s, clear_vision);
#endif

    auto finish = [&](int reason, int n_generated) {
#ifdef AIH_BACKEND_OMNI
        if (s->moe_ssd) llama_moe_park_expert_memory(s->ctx);
#endif
        env->CallVoidMethod(jcallback, m_done, reason, static_cast<jint>(n_tokens), n_generated);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cb_cls);
        return GEN_OK;
    };

    // Tokenize the canonical message boundary independently. A text prefix can
    // end inside a token once the generation suffix is appended.
    size_t turn_boundary = 0;
    if (scoped && !session_id.empty() && s->turn_checkpoint_enabled &&
            !generation_suffix.empty() && generation_suffix.size() < prompt.size()) {
        const size_t end = prompt.size() - generation_suffix.size();
        std::vector<llama_token> canonical;
        if (prompt.compare(end, generation_suffix.size(), generation_suffix) == 0 &&
                tokenize(prompt.substr(0, end), true, canonical) && is_strict_prefix(canonical, full)) {
            turn_boundary = canonical.size();
        }
    }

    // ── 复用判定 ──
    const int64_t t_gen_start = llama_time_us();   // 含快照恢复 + 预填充 + 首 token，不含模型加载
    const char * mode = "legacy";
    size_t start = 0;
    bool need_snapshot = false;
    const uint64_t cur_key = pfx_len > 0 ? prefix_key(s->model_path, pfx, s->n_ctx, s->type_k, s->type_v) : 0;

    if (cached) {
        const bool same_session = s->cache_session_id == session_id && (!scoped || !session_id.empty());
        if (same_session && is_strict_prefix(s->ctx_tokens, full) &&
                static_cast<size_t>(s->n_past) == s->ctx_tokens.size()) {
            mode = "extend";
            start = s->ctx_tokens.size();
        } else if (same_session && scoped && s->turn_checkpoint.matches(full)) {
            if (s->turn_checkpoint.restore(s->ctx, s->ctx_tokens)) {
                mode = "checkpoint";
                start = s->ctx_tokens.size();
                s->n_past = static_cast<llama_pos>(start);
            } else {
                LOGw("gen-cache: turn checkpoint restore failed; rebuilding");
            }
        }
        if (start == 0) {
            if (!clear_session_memory(*s)) {
                emit_error("cannot reset context memory");
                return GEN_DECODE_FAILED;
            }
            mode = "rebuild";
            need_snapshot = pfx_len > 0;
            if (need_snapshot && s->prefix_snap_key == cur_key && s->prefix_snap_tokens == pfx &&
                    !s->prefix_snap_state.empty()) {
                const size_t set = llama_state_seq_set_data(s->ctx, s->prefix_snap_state.data(),
                                                            s->prefix_snap_state.size(), ACTIVE_SEQ);
                if (set == s->prefix_snap_state.size()) {
                    mode = "snapshot";
                    s->n_past = pfx_len;
                    s->ctx_tokens = pfx;
                    start = pfx_len;
                    need_snapshot = false;
                } else {
                    LOGw("snapshot restore failed; rebuilding");
                    clear_session_memory(*s);
                }
            }
        }
        s->cache_session_id = session_id;
        LOGi("gen-cache: mode=%s full=%zu pfx=%d start=%zu n_past=%d turn=%zu scoped=%d",
             mode, n_tokens, pfx_len, start, (int) s->n_past, turn_boundary, scoped);
    }

    // ── 预填充 [start, n_tokens) ──
    DecodeAbortScope abort_scope(*s);
    auto cancel_prefill = [&]() {
        if (!vision) clear_session_memory(*s);
        return finish(DONE_CANCELLED, 0);
    };
#ifdef AIH_WITH_MTMD
    if (vision && !s->cancel.load()) {
        // A non-causal image needs its entire embedding chunk in one microbatch.
        const auto batch = std::min(llama_n_batch(s->ctx), llama_n_ubatch(s->ctx));
        const size_t count = mtmd_input_chunks_size(chunks.get());
        for (size_t i = 0; i < count; ++i) {
            const auto * chunk = mtmd_input_chunks_get(chunks.get(), i);
            if (s->cancel.load()) return cancel_prefill();
            if (mtmd_input_chunk_get_type(chunk) == MTMD_INPUT_CHUNK_TYPE_IMAGE &&
                mtmd_decode_use_non_causal(s->vision, chunk) && mtmd_input_chunk_get_n_tokens(chunk) > batch) {
                emit_error("image does not fit the model's non-causal vision batch");
                return GEN_INVALID_IMAGE;
            }
        }
        for (size_t i = 0; i < count; ++i) {
            if (s->cancel.load()) return cancel_prefill();
            const auto * chunk = mtmd_input_chunks_get(chunks.get(), i);
            llama_pos new_past = s->n_past;
            const int rc = mtmd_helper_eval_chunk_single(
                    s->vision, s->ctx, chunk, s->n_past, ACTIVE_SEQ, batch, i + 1 == count, &new_past);
            if (s->cancel.load()) return cancel_prefill();
            if (rc != 0 || new_past <= s->n_past) {
                LOGe("vision prefill failed: chunk=%zu rc=%d", i, rc);
                emit_error("mixed prompt prefill failed");
                return GEN_DECODE_FAILED;
            }
            s->n_past = new_past;
        }
        chunks.reset();
    }
#endif
    for (size_t i = start; i < full.size() && !s->cancel.load(); ) {
        if (i == turn_boundary && turn_boundary != 0) {
            if (s->turn_checkpoint.capture(s->ctx, s->ctx_tokens)) {
                LOGi("gen-cache: turn checkpoint ready tokens=%zu", turn_boundary);
            } else {
                LOGw("gen-cache: turn checkpoint capture failed");
                if (!s->turn_checkpoint.discard(s->ctx)) {
                    clear_session_memory(*s);
                    emit_error("cannot discard turn checkpoint");
                    return GEN_DECODE_FAILED;
                }
            }
        }
        size_t end = std::min(i + s->n_ubatch, full.size());
        // Stop at each exact boundary before writing the next batch.
        if (need_snapshot && i < static_cast<size_t>(pfx_len)) end = std::min(end, static_cast<size_t>(pfx_len));
        if (i < turn_boundary) end = std::min(end, turn_boundary);
        const int32_t cur = static_cast<int32_t>(end - i);
        llama_batch batch = llama_batch_get_one(full.data() + i, cur);
        const int rc = llama_decode(s->ctx, batch);
        if (rc == 2) return cancel_prefill();
        if (rc != 0) {
            clear_session_memory(*s);
            emit_error("llama_decode failed during prefill");
            env->DeleteLocalRef(cb_cls);
            return GEN_DECODE_FAILED;
        }
        s->n_past += cur;
        if (cached) s->ctx_tokens.insert(s->ctx_tokens.end(), full.begin() + i, full.begin() + end);
        i = end;
        if (need_snapshot && s->n_past == pfx_len && !s->cancel.load()) {
            save_prefix_snapshot(*s, pfx, cur_key);
            need_snapshot = false;
        }
    }
    if (s->cancel.load()) return cancel_prefill();
    const int64_t t_prefill_done = llama_time_us();
    const size_t prefilled = n_tokens - start;

    // ── sampler chain（同 nativeGenerate）──
    llama_sampler * chain = llama_sampler_chain_init(llama_sampler_chain_default_params());
#ifdef AIH_BACKEND_OMNI
    llama_sampler_chain_add(chain, llama_sampler_init_penalties(PENALTY_LAST_N, repeat_penalty, 0.0f, 0.0f));
#else
    llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(s->vocab), PENALTY_LAST_N, repeat_penalty, 0.0f, 0.0f));
#endif
    llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(chain, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(chain, llama_sampler_init_dist(seed < 0 ? LLAMA_DEFAULT_SEED : (uint32_t) seed));

    int reason = DONE_STOP;
    int n_generated = 0;
    int decode_error = 0;
    std::string pending;
    char piece_buf[256];
    int64_t t_first_token = 0;

    for (int i = 0; n_predict <= 0 || i < n_predict; i++) {
        if (s->cancel.load()) { reason = DONE_CANCELLED; break; }
        if (s->n_past + OVERFLOW_HEADROOM >= s->n_ctx ||
            (vision && std::max(n_tokens + n_generated, static_cast<size_t>(s->n_past)) + OVERFLOW_HEADROOM >= vision_token_limit)) {
            reason = DONE_LENGTH;
            break;
        }

        const llama_token id = llama_sampler_sample(chain, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, id)) { reason = DONE_STOP; break; }

        const int32_t n_piece = llama_token_to_piece(s->vocab, id, piece_buf, sizeof(piece_buf), 0, false);
        if (n_piece > 0) {
            pending.append(piece_buf, static_cast<size_t>(n_piece));
            const size_t ok = utf8_complete_prefix(pending);
            if (ok > 0) {
                const bool delivered = emit_token(pending.data(), ok);
                pending.erase(0, ok);
                if (t_first_token == 0) t_first_token = llama_time_us();
                if (!delivered || s->cancel.load()) { reason = DONE_CANCELLED; break; }
            }
        }
        n_generated++;

        llama_token next_token = id;
        llama_batch next = llama_batch_get_one(&next_token, 1);
        const int rc = llama_decode(s->ctx, next);
        if (rc != 0) {
            if (rc == 2) reason = DONE_CANCELLED; else decode_error = rc;
            break;
        }
        s->n_past++;
        if (cached) s->ctx_tokens.push_back(id);
    }
    llama_sampler_free(chain);
    if (decode_error != 0) {
        if (!vision) clear_session_memory(*s);
        emit_error("llama_decode failed during generation");
        return GEN_DECODE_FAILED;
    }
    if (n_predict > 0 && n_generated >= n_predict && reason == DONE_STOP) reason = DONE_LENGTH;

    if (s->cancel.load()) reason = DONE_CANCELLED;
    if (reason != DONE_CANCELLED && !pending.empty() && !emit_token(pending.data(), pending.size())) {
        reason = DONE_CANCELLED;
    }

    // 停止 / 回调异常：不复用这一轮的上下文，下一轮回退到快照恢复或完全重建。
    if (!vision && reason == DONE_CANCELLED) clear_session_memory(*s);

    const int64_t t_end = llama_time_us();
    const double decode_s = t_first_token ? (t_end - t_first_token) / 1e6 : 0.0;
    if (cached) LOGi("gen-timing: mode=%s prefilled=%zu prefill_ms=%.1f first_token_ms=%.1f gen=%d decode_tps=%.2f",
         mode, prefilled, (t_prefill_done - t_gen_start) / 1000.0,
         t_first_token ? (t_first_token - t_gen_start) / 1000.0 : -1.0,
         n_generated, (decode_s > 0 && n_generated > 1) ? (n_generated - 1) / decode_s : 0.0);

    return finish(reason, n_generated);
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeGenerate(
        JNIEnv * env, jobject, jlong handle, jstring jprompt, jint n_predict,
        jfloat temp, jint top_k, jfloat top_p, jfloat repeat_penalty, jint seed,
        jobject jcallback) {
    return generate(env, handle, nullptr, jprompt, n_predict, temp, top_k, top_p, repeat_penalty, seed, jcallback);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeGenerateVision(
        JNIEnv * env, jobject, jlong handle, jstring jprompt, jobjectArray jimages, jint n_predict,
        jfloat temp, jint top_k, jfloat top_p, jfloat repeat_penalty, jint seed, jobject jcallback) {
    if (!jimages) return GEN_INVALID_IMAGE;
    try {
        return generate(env, handle, nullptr, jprompt, n_predict, temp, top_k, top_p, repeat_penalty, seed,
                        jcallback, nullptr, nullptr, jimages);
    } catch (const std::exception & e) {
        LOGe("vision generation exception: %s", e.what());
        return GEN_DECODE_FAILED;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeGenerateCached(
        JNIEnv * env, jobject, jlong handle, jstring jprefix, jstring jprompt, jint n_predict,
        jfloat temp, jint top_k, jfloat top_p, jfloat repeat_penalty, jint seed,
        jobject jcallback) {
    return generate(env, handle, jprefix, jprompt, n_predict, temp, top_k, top_p, repeat_penalty, seed, jcallback);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeGenerateChatCached(
        JNIEnv * env, jobject, jlong handle, jstring jsession_id, jstring jprefix, jstring jprompt,
        jstring jgeneration_suffix, jint n_predict, jfloat temp, jint top_k, jfloat top_p,
        jfloat repeat_penalty, jint seed, jobject jcallback) {
    return generate(env, handle, jprefix, jprompt, n_predict, temp, top_k, top_p, repeat_penalty, seed,
                    jcallback, jsession_id, jgeneration_suffix);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeCancel(JNIEnv *, jobject, jlong handle) {
    Session * s = session_from_handle(handle);
    if (s) s->cancel.store(true);
}

// 清空上下文（attention KV + hybrid recurrent/GDN 状态），模型保持加载。
// 生成在飞时返回 2（不阻塞等待）；上层先 nativeCancel 再重试。
extern "C" JNIEXPORT jint JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeReset(JNIEnv *, jobject, jlong handle) {
    Session * s = session_from_handle(handle);
    if (!s || !s->ctx) return 1;
    std::unique_lock<std::mutex> lock(s->gen_mutex, std::try_to_lock);
    if (!lock.owns_lock()) return 2;
    if (!clear_session_memory(*s)) return 3;
    LOGi("reset: memory cleared, n_past=0");
    return 0;
}

// ── MoE 旋钮 ─────────────────────────────────────────────────────────────────

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeSetMoeLookaheadDepth(
        JNIEnv *, jobject, jlong handle, jint depth) {
#ifdef AIH_BACKEND_OMNI
    Session * s = session_from_handle(handle);
    if (s && s->ctx) llama_set_moe_lookahead_prefetch_depth(s->ctx, depth);
#else
    (void) handle; (void) depth;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeMoePrewarm(JNIEnv *, jobject, jlong handle) {
#ifdef AIH_BACKEND_OMNI
    Session * s = session_from_handle(handle);
    // 必须在没有 decode 在飞时调用（加载后 / 视觉卸载后、prefill 前）。
    if (s && s->ctx) llama_moe_prewarm_experts(s->ctx);
#else
    (void) handle;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeMoePark(JNIEnv *, jobject, jlong handle) {
#ifdef AIH_BACKEND_OMNI
    Session * s = session_from_handle(handle);
    if (s && s->ctx) llama_moe_park_expert_memory(s->ctx);
#else
    (void) handle;
#endif
}

// ── 卸载 ─────────────────────────────────────────────────────────────────────

extern "C" JNIEXPORT void JNICALL
Java_dev_aiharness_engine_local_LlamaBridge_nativeUnload(JNIEnv *, jobject, jlong handle) {
    auto * s = reinterpret_cast<Session *>(handle);
    {
        std::lock_guard<std::mutex> lk(g_registry_mutex);
        if (g_sessions.erase(s) == 0) return;
    }
    // 等待在飞生成退出（cancel 已可由上层先行设置）。
    {
        std::lock_guard<std::mutex> gen_lock(s->gen_mutex);
#ifdef AIH_WITH_MTMD
        if (s->vision) mtmd_free(s->vision);
#endif
        if (s->ctx)   llama_free(s->ctx);
        if (s->model) llama_model_free(s->model);
    }
    delete s;
    LOGi("model unloaded: handle=%p", reinterpret_cast<void *>(handle));
}