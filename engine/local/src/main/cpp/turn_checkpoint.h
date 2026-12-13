#pragma once

#include <algorithm>
#include <vector>

#include "llama.h"

namespace aih {

constexpr llama_seq_id ACTIVE_SEQ = 0;
constexpr llama_seq_id TURN_CHECKPOINT_SEQ = 1;

inline bool is_strict_prefix(const std::vector<llama_token> & prefix, const std::vector<llama_token> & full) {
    return !prefix.empty() && prefix.size() < full.size() && std::equal(prefix.begin(), prefix.end(), full.begin());
}

// With unified KV, the sequences share attention cells. The recurrent cache keeps
// the checkpoint's GDN state when subsequent decoding writes to the active sequence.
class TurnCheckpoint {
public:
    void reset() { tokens.clear(); }

    bool discard(llama_context * ctx) {
        tokens.clear();
        llama_synchronize(ctx);
        return llama_memory_seq_rm(llama_get_memory(ctx), TURN_CHECKPOINT_SEQ, -1, -1);
    }

    bool capture(llama_context * ctx, const std::vector<llama_token> & active) {
        auto * mem = llama_get_memory(ctx);
        if (active.empty() || !mem) return false;
        const auto last = static_cast<llama_pos>(active.size() - 1);
        if (llama_memory_seq_pos_max(mem, ACTIVE_SEQ) != last) return false;
        if (tokens == active && llama_memory_seq_pos_max(mem, TURN_CHECKPOINT_SEQ) == last) return true;
        tokens.clear();
        llama_synchronize(ctx);
        if (!llama_memory_seq_rm(mem, TURN_CHECKPOINT_SEQ, -1, -1)) return false;
        llama_memory_seq_cp(mem, ACTIVE_SEQ, TURN_CHECKPOINT_SEQ, -1, -1);
        if (llama_memory_seq_pos_max(mem, TURN_CHECKPOINT_SEQ) != last) return false;
        tokens = active;
        return true;
    }

    bool matches(const std::vector<llama_token> & full) const { return is_strict_prefix(tokens, full); }

    bool restore(llama_context * ctx, std::vector<llama_token> & active) const {
        auto * mem = llama_get_memory(ctx);
        if (tokens.empty() || !mem) return false;
        const auto last = static_cast<llama_pos>(tokens.size() - 1);
        if (llama_memory_seq_pos_max(mem, TURN_CHECKPOINT_SEQ) != last) return false;
        llama_synchronize(ctx);
        if (!llama_memory_seq_rm(mem, ACTIVE_SEQ, -1, -1)) return false;
        llama_memory_seq_cp(mem, TURN_CHECKPOINT_SEQ, ACTIVE_SEQ, -1, -1);
        if (llama_memory_seq_pos_max(mem, ACTIVE_SEQ) != last) return false;
        active = tokens;
        return true;
    }

private:
    std::vector<llama_token> tokens;
};

} // namespace aih
