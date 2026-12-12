#pragma once
#include <string_view>

namespace meow_local_text {
constexpr std::string_view LFM = "lfm3-text-1_7b";
constexpr std::string_view LFM_DIRECT = "lfm3-text-1_7b-direct";
constexpr std::string_view QWEN_SMALL = "qwen2_5-0_5b-text";
constexpr bool known(std::string_view id) noexcept { return id == LFM || id == LFM_DIRECT || id == QWEN_SMALL; }
constexpr bool private_reasoning(std::string_view id) noexcept { return id == LFM; }
constexpr bool trusted_prefix(std::string_view id, bool supports_thinking, std::string_view prefix) noexcept {
    const auto open = prefix.rfind("<think>");
    const auto closed = prefix.rfind("</think>");
    const bool unclosed = open != std::string_view::npos && (closed == std::string_view::npos || open > closed);
    if (id == LFM) return supports_thinking && unclosed;
    if (id == LFM_DIRECT) {
        constexpr std::string_view empty_thinking = "<think></think>";
        return prefix.size() >= empty_thinking.size() &&
               prefix.substr(prefix.size() - empty_thinking.size()) == empty_thinking;
    }
    if (id != QWEN_SMALL || supports_thinking || unclosed) return false;
    constexpr std::string_view assistant = "<|im_start|>assistant\n";
    return prefix.size() >= assistant.size() && prefix.substr(prefix.size() - assistant.size()) == assistant;
}
} // namespace meow_local_text
