// Link with the official host llama, ggml, and ggml-base libraries.
#include "turn_checkpoint.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>

namespace {

void require(bool ok, const char * message) {
    if (!ok) {
        std::fprintf(stderr, "FAIL: %s\n", message);
        std::exit(1);
    }
}

std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text) {
    const int need = llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, true, true);
    require(need < 0, "token count");
    std::vector<llama_token> tokens(-need);
    require(llama_tokenize(vocab, text.data(), text.size(), tokens.data(), tokens.size(), true, true) == -need,
            "tokenize");
    return tokens;
}

void decode(llama_context * ctx, std::vector<llama_token> & tokens, size_t start = 0) {
    require(start < tokens.size(), "decode suffix is nonempty");
    require(llama_decode(ctx, llama_batch_get_one(tokens.data() + start, tokens.size() - start)) == 0, "decode");
    llama_synchronize(ctx);
}

void check_logits(llama_context * warm, llama_context * cold, size_t n_vocab, const char * label) {
    const float * actual = llama_get_logits_ith(warm, -1);
    const float * expected = llama_get_logits_ith(cold, -1);
    require(actual && expected, "logits available");
    float max_delta = 0;
    for (size_t i = 0; i < n_vocab; ++i) {
        require(std::isfinite(actual[i]) && std::isfinite(expected[i]), "finite logits");
        max_delta = std::max(max_delta, std::abs(actual[i] - expected[i]));
    }
    const auto actual_top = std::max_element(actual, actual + n_vocab) - actual;
    const auto expected_top = std::max_element(expected, expected + n_vocab) - expected;
    std::printf("%s: max_logit_delta=%g greedy=%td cold_greedy=%td\n", label, max_delta, actual_top, expected_top);
    require(max_delta < 0.02f && actual_top == expected_top, "warm and cold logits agree");
}

} // namespace

int main(int argc, char ** argv) {
    require(argc == 2, "pass a dense Qwen3.5 GGUF file");
    llama_backend_init();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    const std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
            llama_model_load_from_file(argv[1], mp), llama_model_free);
    require(model != nullptr && llama_model_is_hybrid(model.get()), "load hybrid model");
    char arch[32]{};
    require(llama_model_meta_val_str(model.get(), "general.architecture", arch, sizeof(arch)) > 0 &&
            std::string(arch) == "qwen35", "expected dense qwen35 architecture");
    auto cp = llama_context_default_params();
    cp.n_ctx = 1024;
    cp.n_batch = cp.n_ubatch = 512;
    cp.n_threads = cp.n_threads_batch = 4;
    cp.n_seq_max = 2;
    cp.kv_unified = true;
    cp.offload_kqv = cp.op_offload = false;
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    cp.type_k = cp.type_v = GGML_TYPE_Q8_0;
    const std::unique_ptr<llama_context, decltype(&llama_free)> warm(llama_init_from_model(model.get(), cp), llama_free);
    cp.n_seq_max = 1;
    const std::unique_ptr<llama_context, decltype(&llama_free)> cold(llama_init_from_model(model.get(), cp), llama_free);
    require(warm && cold, "initialize Q8_0 contexts");
    require(llama_n_ctx_seq(warm.get()) == llama_n_ctx_seq(cold.get()), "checkpoint preserves context capacity");
    const auto * vocab = llama_model_get_vocab(model.get());
    const size_t n_vocab = llama_vocab_n_tokens(vocab);

    const std::string first = "<|im_start|>system\nAnswer in one word.<|im_end|>\n"
                              "<|im_start|>user\nWhat color is a clear sky?<|im_end|>\n";
    const std::string suffix = "<|im_start|>assistant\n<think>\n\n</think>\n\n";
    const std::string second = first + "<|im_start|>assistant\nBlue<|im_end|>\n"
                              "<|im_start|>user\nAnd fresh grass?<|im_end|>\n";
    auto first_prompt = tokenize(vocab, first + suffix);
    auto first_prefix = tokenize(vocab, first);
    auto second_prompt = tokenize(vocab, second + suffix);
    auto second_prefix = tokenize(vocab, second);
    auto generated = tokenize(vocab, first + suffix + "  Blue  ");
    auto edited_early = tokenize(vocab, "<|im_start|>user\nWhat is two plus two?<|im_end|>\n" + suffix);
    require(aih::is_strict_prefix(first_prefix, generated), "initial boundary is exact");
    require(!aih::is_strict_prefix(generated, second_prompt), "normalized history defeats live extension");

    aih::TurnCheckpoint checkpoint;
    decode(warm.get(), first_prefix);
    require(checkpoint.capture(warm.get(), first_prefix), "capture first checkpoint");
    decode(warm.get(), generated, first_prefix.size());

    auto restore = [&](const std::vector<llama_token> & full, size_t expected_size) {
        std::vector<llama_token> active;
        require(checkpoint.matches(full) && checkpoint.restore(warm.get(), active), "restore exact checkpoint");
        require(active.size() == expected_size && aih::is_strict_prefix(active, full), "restored boundary");
        return active.size();
    };
    auto compare = [&](std::vector<llama_token> & full, const char * name) {
        llama_memory_clear(llama_get_memory(cold.get()), true);
        decode(cold.get(), first_prefix);
        if (full == second_prompt) decode(cold.get(), second_prefix, first_prefix.size());
        decode(cold.get(), full, full == first_prompt ? first_prefix.size() : second_prefix.size());
        check_logits(warm.get(), cold.get(), n_vocab, name);
    };
    require(!checkpoint.matches(edited_early), "reject divergence before checkpoint");
    decode(warm.get(), first_prompt, restore(first_prompt, first_prefix.size()));
    compare(first_prompt, "regenerate");
    const size_t start = restore(second_prompt, first_prefix.size());
    require(aih::is_strict_prefix(second_prefix, second_prompt), "second boundary is exact");
    decode(warm.get(), second_prefix, start);
    require(checkpoint.capture(warm.get(), second_prefix), "replace checkpoint");
    decode(warm.get(), second_prompt, second_prefix.size());
    compare(second_prompt, "normalized-follow-up");
    require(!checkpoint.matches(first_prompt), "reject shorter history after replacement");
    decode(warm.get(), second_prompt, restore(second_prompt, second_prefix.size()));
    compare(second_prompt, "regenerate-after-replacement");
    checkpoint.reset();
    require(!checkpoint.matches(second_prompt), "reset invalidates token metadata");
    std::puts("PASS: paired Q8_0 hybrid checkpoint");
}
