#include "../local_text_profile.h"
#include "../lfm3_output_policy.h"
#include <cassert>

int main() {
    using namespace meow_local_text;
    static_assert(known(LFM) && known(LFM_DIRECT) && known(QWEN_SMALL));
    static_assert(!known("qwen3") && !known(""));
    static_assert(private_reasoning(LFM) && !private_reasoning(QWEN_SMALL));
    static_assert(trusted_prefix(LFM, true, "assistant<think>"));
    static_assert(!trusted_prefix(LFM, false, "assistant<think>"));
    static_assert(!trusted_prefix(LFM, true, "assistant<think></think>"));
    static_assert(!private_reasoning(LFM_DIRECT));
    static_assert(trusted_prefix(LFM_DIRECT, true, "<|im_start|>assistant\n<think></think>"));
    static_assert(!trusted_prefix(LFM_DIRECT, true, "<|im_start|>assistant\n<think>"));
    static_assert(!trusted_prefix(LFM_DIRECT, false, "<|im_start|>assistant\n"));
    static_assert(trusted_prefix(QWEN_SMALL, false, "<|im_end|>\n<|im_start|>assistant\n"));
    static_assert(!trusted_prefix(QWEN_SMALL, true, "<|im_start|>assistant\n"));
    static_assert(!trusted_prefix(QWEN_SMALL, false, "<|im_start|>assistant\n<think>"));
    static_assert(!trusted_prefix(QWEN_SMALL, false, "assistant\n"));
    static_assert(!trusted_prefix(QWEN_SMALL, false, "<|im_start|>user\n"));
    static_assert(!trusted_prefix("unknown", false, "<|im_start|>assistant\n"));
    static_assert(meow_lfm3::output_rows_for_bundle(QWEN_SMALL) == 1);
    static_assert(meow_lfm3::output_rows_for_bundle("unknown") == 0);
    return 0;
}
