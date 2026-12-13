#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <limits>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr int k = 4096;
constexpr int rows = 12288;
constexpr int shard_rows = rows / 3;
constexpr int split_alignment = 128;
static_assert(rows == 3 * shard_rows && shard_rows % split_alignment == 0);
constexpr int block = 32;
constexpr int warmups = 5;
constexpr int input_count = 2;
constexpr ggml_type weight_type = GGML_TYPE_Q4_0;
constexpr double absolute_tolerance = 0.05;
constexpr double relative_tolerance = 0.02;

using Backend = std::unique_ptr<ggml_backend, decltype(&ggml_backend_free)>;
using Buffer = std::unique_ptr<ggml_backend_buffer, decltype(&ggml_backend_buffer_free)>;
using Context = std::unique_ptr<ggml_context, decltype(&ggml_free)>;
using Input = std::array<float, k>;
using Clock = std::chrono::steady_clock;

struct Fixture {
    const size_t row_bytes = ggml_row_size(weight_type, k);
    std::vector<uint8_t> weights = std::vector<uint8_t>(rows * row_bytes);
    std::array<Input, input_count> inputs{};
    std::array<std::array<double, rows>, input_count> expected{};

    Fixture() {
        // Binary fractions make the source weights exactly representable as Q4_0.
        // Each activation block also has an exact scale for max-abs Q8_0 conversion.
        uint32_t state = 0x59abc814;
        auto next = [&] {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            return state;
        };
        for (auto & input : inputs) {
            for (int i = 0; i < k; ++i) {
                input[i] = static_cast<float>(static_cast<int>(next() % 255) - 127) / 128.0f;
            }
            for (int i = 0; i < k; i += block) {
                input[i + next() % block] = (next() & 1) ? 127.0f / 128 : -127.0f / 128;
            }
        }
        std::array<float, k> row{};
        for (int out = 0; out < rows; ++out) {
            for (int offset = 0; offset < k; offset += block) {
                const float scale = 1.0f / (64u << (next() & 3));
                for (int i = 0; i < block; ++i) {
                    row[offset + i] = (static_cast<int>(next() & 15) - 8) * scale;
                }
                row[offset] = -8 * scale;
            }
            if (ggml_quantize_chunk(weight_type, row.data(), weights.data() + out * row_bytes,
                                    0, 1, k, nullptr) != row_bytes) {
                throw std::runtime_error("Q4_0 quantization returned an unexpected row size");
            }
            for (int v = 0; v < input_count; ++v) {
                double dot = 0;
                for (int i = 0; i < k; ++i) {
                    dot += static_cast<double>(row[i]) * inputs[v][i];
                }
                expected[v][out] = dot;
            }
        }
    }
};

Context context(size_t bytes) {
    Context ctx(ggml_init({bytes, nullptr, true}), ggml_free);
    if (!ctx) {
        throw std::runtime_error("ggml metadata allocation failed");
    }
    return ctx;
}

struct Shard {
    ggml_backend_t backend;
    int first_row;
    int count;
};

struct Job {
    const Shard shard;
    Context weight_ctx = context(ggml_tensor_overhead());
    Context graph_ctx = context(2 * ggml_tensor_overhead() + ggml_graph_overhead_custom(8, false));
    Buffer weights{nullptr, ggml_backend_buffer_free};
    Buffer activations{nullptr, ggml_backend_buffer_free};
    ggml_tensor * weight = ggml_new_tensor_2d(weight_ctx.get(), weight_type, k, shard.count);
    ggml_tensor * input = ggml_new_tensor_2d(graph_ctx.get(), GGML_TYPE_F32, k, 1);
    ggml_tensor * output = ggml_mul_mat(graph_ctx.get(), weight, input);
    ggml_cgraph * graph = ggml_new_graph_custom(graph_ctx.get(), 8, false);
    ggml_status status = GGML_STATUS_SUCCESS;

    explicit Job(Shard slice) : shard(slice) {
        ggml_set_name(weight, "weight");
        ggml_set_name(input, "activation");
        ggml_set_name(output, "output");
        ggml_set_input(input);
        ggml_set_output(output);
        ggml_build_forward_expand(graph, output);
    }

    void upload(const Fixture & fixture) {
        weights.reset(ggml_backend_alloc_ctx_tensors(weight_ctx.get(), shard.backend));
        activations.reset(ggml_backend_alloc_ctx_tensors(graph_ctx.get(), shard.backend));
        if (!weights || !activations) {
            throw std::runtime_error(std::string(ggml_backend_name(shard.backend)) + " buffer allocation failed");
        }
        ggml_backend_buffer_set_usage(weights.get(), GGML_BACKEND_BUFFER_USAGE_WEIGHTS);
        ggml_backend_tensor_set(weight, fixture.weights.data() + shard.first_row * fixture.row_bytes,
                                0, ggml_nbytes(weight));
        ggml_backend_synchronize(shard.backend);
    }

    void run(const float * src, float * dst) {
        ggml_backend_tensor_set(input, src, 0, ggml_nbytes(input));
        status = ggml_backend_graph_compute_async(shard.backend, graph);
        ggml_backend_synchronize(shard.backend);
        if (status == GGML_STATUS_SUCCESS) {
            ggml_backend_tensor_get(output, dst + shard.first_row, 0, ggml_nbytes(output));
        }
    }
};

// The same start/completion protocol is used with one worker or three workers.
class Workers {
public:
    explicit Workers(const std::vector<std::unique_ptr<Job>> & jobs) : count(jobs.size()) {
        threads.reserve(count);
        try {
            for (const auto & job : jobs) {
                threads.emplace_back(&Workers::work, this, job.get());
            }
        } catch (...) {
            stop();
            throw;
        }
    }

    ~Workers() { stop(); }

    double run(const Input & input, float * output) {
        const auto start = Clock::now();
        std::unique_lock lock(mutex);
        src = input.data();
        dst = output;
        remaining = count;
        ++generation;
        ready.notify_all();
        done.wait(lock, [&] { return remaining == 0; });
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    }

private:
    void work(Job * job) {
        std::unique_lock lock(mutex);
        unsigned seen = 0;
        while (true) {
            ready.wait(lock, [&] { return stopping || generation != seen; });
            if (stopping) {
                return;
            }
            seen = generation;
            const float * input = src;
            float * output = dst;
            lock.unlock();
            job->run(input, output);
            lock.lock();
            if (--remaining == 0) {
                done.notify_one();
            }
        }
    }

    void stop() {
        {
            std::lock_guard lock(mutex);
            stopping = true;
        }
        ready.notify_all();
        for (auto & thread : threads) {
            thread.join();
        }
    }

    const size_t count;
    std::vector<std::thread> threads;
    std::mutex mutex;
    std::condition_variable ready;
    std::condition_variable done;
    const float * src = nullptr;
    float * dst = nullptr;
    size_t remaining = 0;
    unsigned generation = 0;
    bool stopping = false;
};

struct Result {
    double median_ms = std::numeric_limits<double>::infinity();
    bool failed = false;
};

Result benchmark(const char * label, const Fixture & fixture, int repetitions,
                 std::initializer_list<Shard> shards) {
    std::vector<std::unique_ptr<Job>> jobs;
    bool supported = true;
    for (Shard slice : shards) {
        auto job = std::make_unique<Job>(slice);
        const bool ok = ggml_backend_supports_op(slice.backend, job->output);
        std::printf("%s %s rows=[%d,%d) supports_op=%s\n", label, ggml_backend_name(slice.backend),
                    slice.first_row, slice.first_row + slice.count, ok ? "yes" : "no");
        supported &= ok;
        jobs.push_back(std::move(job));
    }
    if (!supported) {
        return {};
    }
    for (const auto & job : jobs) {
        job->upload(fixture);
    }
    Workers workers(jobs);
    std::vector<float> output(rows);
    std::vector<double> times;
    times.reserve(repetitions);
    double max_abs_error = 0;
    for (int i = 0; i < warmups + repetitions; ++i) {
        const int v = i % input_count;
        std::fill(output.begin(), output.end(), std::numeric_limits<float>::quiet_NaN());
        const double ms = workers.run(fixture.inputs[v], output.data());
        for (const auto & job : jobs) {
            if (job->status != GGML_STATUS_SUCCESS) {
                std::fprintf(stderr, "%s %s compute failed: %s\n", label,
                             ggml_backend_name(job->shard.backend), ggml_status_to_string(job->status));
                return {std::numeric_limits<double>::infinity(), true};
            }
        }
        for (int row = 0; row < rows; ++row) {
            const double expected = fixture.expected[v][row];
            const double abs_error = std::abs(output[row] - expected);
            if (!std::isfinite(output[row]) || abs_error > absolute_tolerance + relative_tolerance * std::abs(expected)) {
                std::fprintf(stderr, "%s verification failed at iteration=%d row=%d actual=%.7g expected=%.7g\n",
                             label, i, row, output[row], expected);
                return {std::numeric_limits<double>::infinity(), true};
            }
            max_abs_error = std::max(max_abs_error, abs_error);
        }
        if (i >= warmups) {
            times.push_back(ms);
        }
    }
    std::sort(times.begin(), times.end());
    const double median = (times[(times.size() - 1) / 2] + times[times.size() / 2]) / 2;
    const double p90 = times[(times.size() * 9 + 9) / 10 - 1];
    std::printf("%s verified median_ms=%.3f p90_ms=%.3f max_abs_error=%.6g\n",
                label, median, p90, max_abs_error);
    return {median, false};
}

Backend open_device(ggml_backend_dev_t device, const char * name) {
    Backend backend(device ? ggml_backend_dev_init(device, nullptr) : nullptr, ggml_backend_free);
    if (!backend) {
        throw std::runtime_error(std::string("backend unavailable: ") + name);
    }
    return backend;
}

int parse_count(const char * text, int min, int max) {
    char * end = nullptr;
    const long value = std::strtol(text, &end, 10);
    if (end == text || *end || value < min || value > max) {
        throw std::runtime_error(std::string("invalid count: ") + text);
    }
    return static_cast<int>(value);
}

} // namespace

int main(int argc, char ** argv) {
    const bool help = argc == 2 && std::string(argv[1]) == "--help";
    if (help || (argc > 3 && argc != 6)) {
        std::printf("Usage: %s [repetitions=30 [CPU_threads=4 [CPU_rows GPU_rows HTP_rows]]]\n", argv[0]);
        std::printf("Split rows must be positive multiples of %d and sum to %d. Default: %d %d %d.\n",
                    split_alignment, rows, shard_rows, shard_rows, shard_rows);
        std::printf("Weighted example: %s 30 4 2176 5504 4608\n", argv[0]);
        return help ? 0 : 2;
    }
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
    try {
        const int repetitions = argc >= 2 ? parse_count(argv[1], 10, 10000) : 30;
        const int cpu_threads = argc >= 3 ? parse_count(argv[2], 1, 128) : 4;
        std::array<int, 3> split_rows{shard_rows, shard_rows, shard_rows};
        if (argc == 6) {
            for (size_t i = 0; i < split_rows.size(); ++i) {
                split_rows[i] = parse_count(argv[3 + i], 1, rows);
                if (split_rows[i] % split_alignment != 0) {
                    throw std::runtime_error("split row count must be a multiple of " + std::to_string(split_alignment));
                }
            }
            if (split_rows[0] + split_rows[1] + split_rows[2] != rows) {
                throw std::runtime_error("split row counts must sum to " + std::to_string(rows));
            }
        }
        ggml_backend_load_all();
        for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
            const auto device = ggml_backend_dev_get(i);
            std::printf("device %s (%s)\n", ggml_backend_dev_name(device), ggml_backend_dev_description(device));
        }
        const auto cpu_dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
        auto cpu = open_device(cpu_dev, "CPU");
        auto gpu = open_device(ggml_backend_dev_by_name("GPUOpenCL"), "GPUOpenCL");
        auto htp = open_device(ggml_backend_dev_by_name("HTP0"), "HTP0");
        const auto set_threads = reinterpret_cast<ggml_backend_set_n_threads_t>(
            ggml_backend_reg_get_proc_address(ggml_backend_dev_backend_reg(cpu_dev), "ggml_backend_set_n_threads"));
        if (!set_threads) {
            throw std::runtime_error("CPU backend does not expose its thread-count setting");
        }
        set_threads(cpu.get(), cpu_threads);

        std::printf("MUL_MAT Q4_0[%d,%d] x F32[%d,1], warmups=%d reps=%d cpu_threads=%d\n",
                    k, rows, k, warmups, repetitions, cpu_threads);
        std::printf("Latency includes worker dispatch, activation upload, compute, sync and output readback. "
                    "Weights are resident. Validation uses an analytic CPU dot product (atol=%.3g rtol=%.3g).\n",
                    absolute_tolerance, relative_tolerance);
        const auto fixture = std::make_unique<Fixture>();
        const std::array<const char *, 3> labels{"CPU", "GPUOpenCL", "HTP0"};
        const std::array<ggml_backend_t, 3> backends{cpu.get(), gpu.get(), htp.get()};
        const char * fastest = nullptr;
        double fastest_ms = std::numeric_limits<double>::infinity();
        int valid_singles = 0;
        bool failed = false;
        for (size_t i = 0; i < backends.size(); ++i) {
            const Result single = benchmark(labels[i], *fixture, repetitions, {{backends[i], 0, rows}});
            failed |= single.failed;
            if (std::isfinite(single.median_ms)) {
                ++valid_singles;
                if (single.median_ms < fastest_ms) {
                    fastest = labels[i];
                    fastest_ms = single.median_ms;
                }
            }
        }
        const Result split = benchmark("TP3", *fixture, repetitions,
            {{cpu.get(), 0, split_rows[0]},
             {gpu.get(), split_rows[0], split_rows[1]},
             {htp.get(), split_rows[0] + split_rows[1], split_rows[2]}});
        if (failed || !std::isfinite(split.median_ms) || !fastest) {
            std::fprintf(stderr, "MUL_MAT comparison unavailable\n");
            return 1;
        }
        std::printf("TP3 speedup_vs_fastest_single=%.3fx fastest=%s verified_singles=%d/3 (one MUL_MAT latency)\n",
                    fastest_ms / split.median_ms, fastest, valid_singles);
        return 0;
    } catch (const std::exception & error) {
        std::fprintf(stderr, "%s\n", error.what());
        return 1;
    }
}
