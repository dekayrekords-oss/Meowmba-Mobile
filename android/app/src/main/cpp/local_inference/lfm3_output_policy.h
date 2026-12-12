#pragma once

#include <cstdint>
#include <string_view>

namespace meow_lfm3 {

// b11960 resolves zero to n_batch. The reviewed text and vision caption paths request only
// the last prompt token's logits and then decode one token at a time. Reserving
// one output avoids the unused worst-case n_batch-by-vocabulary logits graph.
// Audio/Omni retain their default because their embedding/codec paths have a
// different output contract. Match the reviewed bundle ID, not capability flags
// or an ID prefix, so future bundles do not inherit this profile accidentally.
constexpr std::uint32_t output_rows_for_bundle(std::string_view id) noexcept {
    return id == "lfm3-text-1_7b" || id == "qwen2_5-0_5b-text" || id == "lfm3-vision-2b" || id == "smolvlm-256m-vision" ? 1u : 0u;
}

// Kept independent of llama headers so the exact native policy can be checked
// with a constexpr sentinel context. It deliberately changes only this field;
// context, batch/ubatch, embeddings, threads and safety settings remain owned by
// their existing initialization paths.
template <typename ContextParams>
constexpr void apply_output_policy(ContextParams & params, std::string_view id) noexcept {
    params.n_outputs_max = output_rows_for_bundle(id);
}

} // namespace meow_lfm3
