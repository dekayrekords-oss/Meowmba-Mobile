#include <jni.h>
#include <sys/stat.h>
#include <sys/auxv.h>
#include <asm/hwcap.h>

#include "llama.h"
#include "chat.h"
#include "reasoning-budget.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "lfm3_output_policy.h"
#include "local_text_profile.h"
#include <nlohmann/json.hpp>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cmath>
#include <cstring>
#include <deque>
#include <limits>
#include <map>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#ifndef MEOW_LFM3_RUNTIME_COMMIT
#error "The build must declare its verified llama.cpp commit"
#endif
#ifndef MEOW_LFM3_CPU_ARCH
#error "The build must declare its explicit GGML CPU architecture profile"
#endif
#ifndef MEOW_LFM3_REQUIRE_ARM_DOTPROD_I8MM
#error "The build must declare whether tuned CPU admission is required"
#endif

namespace {
using json = nlohmann::json;
using Clock = std::chrono::steady_clock;
constexpr int MIN_CONTEXT = 256;
constexpr int MAX_CONTEXT = 2048;
constexpr int MAX_OUTPUT_TOKENS = 512;
constexpr size_t MAX_JSON_BYTES = 128 * 1024;
constexpr size_t MAX_MESSAGES = 64;
constexpr size_t MAX_MESSAGE_BYTES = 32 * 1024;
constexpr size_t MAX_RENDERED_BYTES = 256 * 1024;
constexpr size_t MAX_TOKEN_BYTES = 16 * 1024;
constexpr size_t MAX_OUTPUT_BYTES = 128 * 1024;
constexpr size_t MAX_STOP_BYTES = 4096;
constexpr int PREFILL_BATCH = 64;
// Pinned publisher text/README.md: general chat uses temperature 0.1, top-k
// 50 and repeat penalty 1.1. Retain b11960's other active CLI defaults and
// order (common/common.h, common/sampling.cpp). The fixed QA seed deliberately
// differs from the CLI's random default; this is not an exact CLI parity claim.
constexpr int SAMPLER_TOP_K = 50;
constexpr float SAMPLER_TOP_P = 0.95f;
constexpr float SAMPLER_MIN_P = 0.05f;
constexpr float SAMPLER_TEMPERATURE = 0.1f;
constexpr int SAMPLER_REPEAT_LAST_N = 64;
constexpr float SAMPLER_REPEAT_PENALTY = 1.1f;
constexpr uint32_t SAMPLER_QA_SEED = 1;
constexpr bool MODEL_THINKING_ENABLED = true;
// Per private block only; the existing total output cap still bounds the turn.
constexpr int REASONING_BLOCK_TOKENS = 64;
constexpr const char * SAMPLER_PROFILE = "publisher_general_chat_thinking_qa_seed1";
constexpr int MEDIA_BATCH = 1024;
constexpr int MAX_IMAGE_SIDE = 384;
constexpr int MAX_SAMPLE_RATE = 96000;
constexpr int MAX_AUDIO_SECONDS = 10;
constexpr int MEDIA_TAIL_POSITIONS = 4;
constexpr size_t MAX_SPEECH_TEXT_BYTES = 4096;
constexpr size_t MAX_WAV_BYTES = 44u + 2u * MAX_SAMPLE_RATE * MAX_AUDIO_SECONDS;
constexpr uint8_t EVENT_TEXT = 1;
constexpr uint8_t EVENT_WAV = 2;

enum class RequestKind { TEXT, IMAGE_TEXT, AUDIO_TEXT, SPEECH };


// Only these fixed messages cross JNI. Third-party template/JSON exceptions
// must never echo a prompt or generated private reasoning into an error/log.
enum class ErrorKind { ARGUMENT, STATE, CANCELLED };
class Error final : public std::exception {
public:
    Error(ErrorKind kind, const char * message) : kind(kind), message(message) {}
    const char * what() const noexcept override { return message; }
    ErrorKind kind;
private:
    const char * message;
};

void require(bool condition, const char * message) {
    if (!condition) throw Error(ErrorKind::ARGUMENT, message);
}
void check(bool condition, const char * message) {
    if (!condition) throw Error(ErrorKind::STATE, message);
}

// These entry points compile at ARMv8-A even when only ggml-cpu uses the
// tuned -march profile. No llama/ggml API may run before this admission check.
// v8.1 CRC/LSE/RDM and v8.2 DCPoP are checked conservatively alongside explicit
// FP16/DOTPROD/I8MM. Privileged architectural facilities are not used here.
struct CpuFeatures {
    unsigned long hwcap;
    unsigned long hwcap2;
};
constexpr unsigned long REQUIRED_HWCAP = HWCAP_FP | HWCAP_ASIMD | HWCAP_CRC32 |
    HWCAP_ATOMICS | HWCAP_FPHP | HWCAP_ASIMDHP | HWCAP_ASIMDRDM |
    HWCAP_DCPOP | HWCAP_ASIMDDP;
constexpr unsigned long REQUIRED_HWCAP2 = HWCAP2_I8MM;

CpuFeatures cpu_features() noexcept {
    return {getauxval(AT_HWCAP), getauxval(AT_HWCAP2)};
}
bool supports_tuned_cpu(CpuFeatures features) noexcept {
    return (features.hwcap & REQUIRED_HWCAP) == REQUIRED_HWCAP &&
           (features.hwcap2 & REQUIRED_HWCAP2) == REQUIRED_HWCAP2;
}
void require_cpu_features() {
#if MEOW_LFM3_REQUIRE_ARM_DOTPROD_I8MM
    check(supports_tuned_cpu(cpu_features()),
          "This QA CPU build requires ARMv8.2, dot-product, FP16 and I8MM support. Use the portable QA runtime on this phone.");
#endif
}
json cpu_feature_report(CpuFeatures features) {
    return {{"fp", bool(features.hwcap & HWCAP_FP)},
            {"asimd", bool(features.hwcap & HWCAP_ASIMD)},
            {"crc32", bool(features.hwcap & HWCAP_CRC32)},
            {"atomics", bool(features.hwcap & HWCAP_ATOMICS)},
            {"asimdrdm", bool(features.hwcap & HWCAP_ASIMDRDM)},
            {"dcpop", bool(features.hwcap & HWCAP_DCPOP)},
            {"scalar_fp16", bool(features.hwcap & HWCAP_FPHP)},
            {"vector_fp16", bool(features.hwcap & HWCAP_ASIMDHP)},
            {"dotprod", bool(features.hwcap & HWCAP_ASIMDDP)},
            {"i8mm", bool(features.hwcap2 & HWCAP2_I8MM)}};
}

void throw_java(JNIEnv * env, const char * type, const char * message) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(type);
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
    }
}

template<class T, class F> T jni_call(JNIEnv * env, T failure, F body) {
    try { return body(); }
    catch (const Error & error) {
        const char * type = error.kind == ErrorKind::ARGUMENT ? "java/lang/IllegalArgumentException"
            : error.kind == ErrorKind::CANCELLED ? "java/util/concurrent/CancellationException"
            : "java/lang/IllegalStateException";
        throw_java(env, type, error.what());
    } catch (const std::bad_alloc &) {
        throw_java(env, "java/lang/OutOfMemoryError", "LFM3 native allocation failed");
    } catch (...) {
        throw_java(env, "java/lang/IllegalStateException", "LFM3 native operation failed");
    }
    return failure;
}

// GetStringUTFChars returns modified UTF-8/CESU-8, which corrupts supplementary
// code points. Convert Java UTF-16 explicitly and reject isolated surrogates.
std::string java_utf8(JNIEnv * env, jstring value, size_t maximum) {
    require(value != nullptr, "Missing LFM3 string argument");
    const jsize length = env->GetStringLength(value);
    require(static_cast<size_t>(length) <= maximum, "LFM3 string argument exceeds its byte limit");
    const jchar * chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) throw std::bad_alloc();
    struct Release {
        JNIEnv * env; jstring value; const jchar * chars;
        ~Release() { env->ReleaseStringChars(value, chars); }
    } release{env, value, chars};
    std::string result;
    result.reserve(static_cast<size_t>(length));
    for (jsize index = 0; index < length; ++index) {
        uint32_t cp = chars[index];
        if (cp >= 0xd800 && cp <= 0xdbff) {
            require(index + 1 < length && chars[index + 1] >= 0xdc00 && chars[index + 1] <= 0xdfff,
                    "LFM3 input contains an isolated UTF-16 surrogate");
            cp = 0x10000 + ((cp - 0xd800) << 10) + (chars[++index] - 0xdc00);
        } else {
            require(cp < 0xdc00 || cp > 0xdfff, "LFM3 input contains an isolated UTF-16 surrogate");
        }
        if (cp <= 0x7f) result.push_back(static_cast<char>(cp));
        else if (cp <= 0x7ff) {
            result.push_back(static_cast<char>(0xc0 | (cp >> 6)));
            result.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else if (cp <= 0xffff) {
            result.push_back(static_cast<char>(0xe0 | (cp >> 12)));
            result.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            result.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else {
            result.push_back(static_cast<char>(0xf0 | (cp >> 18)));
            result.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3f)));
            result.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            result.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        }
        require(result.size() <= maximum, "LFM3 string argument exceeds its byte limit");
    }
    return result;
}

double milliseconds(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

struct Engine {
    std::mutex call_mutex;
    std::atomic<bool> closing{false};
    // Positive = published generation; its negative = exact-ID cancellation.
    // The watermark remembers cancellation racing before begin publication.
    // It only fences unpublished generations: active callbacks consult signed
    // generation_state, so a future cancellation cannot abort a lower active ID.
    std::atomic<int64_t> generation_state{0};
    std::atomic<int64_t> cancelled_through{0};
    int64_t last_generation = 0;
    bool disposed = false;
    bool finished = true;
    llama_model * model = nullptr;
    llama_context * context = nullptr;
    llama_sampler * sampler = nullptr;
    // Borrowed child of sampler; valid only under call_mutex while sampler lives.
    llama_sampler * reasoning_budget = nullptr;
    int reasoning_block_limit = 0;
    int reasoning_forced_token_steps = 0;
    int reasoning_natural_closes = 0;
    int reasoning_forced_closes = 0;
    int reasoning_blocks = 0;
    common_chat_templates_ptr templates;
    std::string bundle_id = "lfm3-text-1_7b";
    mtmd_context * projector = nullptr;
    mtmd_helper_gen_audio * audio_helper = nullptr;
    bool image_capability = false;
    bool audio_capability = false;
    bool speech_capability = false;
    // A model's reasoning contract is explicit, never inferred from absence of audio.
    bool private_reasoning = true;
    bool small_vision = false;
    RequestKind request_kind = RequestKind::TEXT;
    std::vector<llama_token> media_sampler_prompt;
    std::vector<float> hidden;
    std::vector<int16_t> generated_pcm;
    bool wav_sent = false;
    int audio_sample_rate = 0;
    int media_steps = 0;
    size_t audio_samples_total = 0;

    void clear_media_request() {
        if (audio_helper != nullptr) { mtmd_helper_gen_audio_free(audio_helper); audio_helper = nullptr; }
        media_sampler_prompt.clear();
        hidden.clear();
        generated_pcm.clear();
        wav_sent = false;
        audio_sample_rate = 0;
        media_steps = 0;
        audio_samples_total = 0;
        request_kind = RequestKind::TEXT;
    }

    int requested_context = 0;
    int threads = 0;
    int output_limit = 0;
    int prompt_tokens = 0;
    int sampler_prompt_tokens_accepted = 0;
    int generated_tokens = 0;
    size_t generated_bytes = 0;
    std::string pending;
    std::vector<std::string> stops;
    std::string finish_reason = "not_started";
    bool supports_thinking = false;
    bool prefix_has_open_think = false;
    double open_ms = 0;
    double prefill_ms = 0;
    double decode_ms = 0;

    void dispose() {
        if (disposed) return;
        reasoning_budget = nullptr;
        clear_media_request();
        std::vector<float>().swap(hidden);
        std::vector<int16_t>().swap(generated_pcm);
        if (projector != nullptr) { mtmd_free(projector); projector = nullptr; }
        if (sampler != nullptr) { llama_sampler_free(sampler); sampler = nullptr; }
        if (context != nullptr) { llama_free(context); context = nullptr; }
        templates.reset();
        if (model != nullptr) { llama_model_free(model); model = nullptr; }
        pending.clear();
        finished = true;
        disposed = true;
    }
    ~Engine() { dispose(); }
};

std::mutex registry_mutex;
std::map<int64_t, std::shared_ptr<Engine>> registry;
bool opening = false;
int64_t next_handle = 1;
std::once_flag backend_once;
std::atomic<uint64_t> opened_count{0}, closed_count{0}, cancelled_count{0};

struct OpenReservation {
    bool committed = false;
    OpenReservation() {
        std::lock_guard<std::mutex> lock(registry_mutex);
        check(!opening && registry.empty(), "Unload the resident LFM3 bundle before opening another");
        opening = true;
    }
    ~OpenReservation() {
        if (!committed) {
            std::lock_guard<std::mutex> lock(registry_mutex);
            opening = false;
        }
    }
    int64_t commit(const std::shared_ptr<Engine> & engine) {
        std::lock_guard<std::mutex> lock(registry_mutex);
        check(next_handle > 0 && next_handle < std::numeric_limits<int64_t>::max(), "LFM3 handle capacity exhausted");
        const int64_t handle = next_handle++;
        registry.emplace(handle, engine);
        opening = false;
        committed = true;
        opened_count.fetch_add(1);
        return handle;
    }
};

std::shared_ptr<Engine> find_engine(int64_t handle, bool required = true) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    const auto found = registry.find(handle);
    if (found != registry.end()) return found->second;
    check(!required, "LFM3 native handle is closed or invalid");
    return nullptr;
}

// BEGIN GENERATION_FENCE_KERNEL -- also exercised by the pure host test.
bool advance_cancellation_fence(std::atomic<int64_t> & through, int64_t generation) {
    int64_t previous = through.load();
    while (previous < generation) {
        if (through.compare_exchange_weak(previous, generation)) return true;
    }
    return false;
}

bool generation_is_fenced(const std::atomic<int64_t> & through, int64_t generation) {
    return through.load() >= generation;
}

bool cancel_exact_generation(std::atomic<int64_t> & state, int64_t generation) {
    int64_t expected = generation;
    if (state.compare_exchange_strong(expected, -generation)) return true;
    return expected == -generation;
}
// END GENERATION_FENCE_KERNEL

// Caller holds call_mutex and has validated a strictly increasing positive ID.
// The JNI cancel path stores the watermark BEFORE its exact-ID CAS. With the
// default seq_cst atomics, every race is covered: cancel before this store is
// caught by a fence check; cancel after the second check sees the positive ID
// and marks it negative. Never consult the watermark in an active callback:
// cancelling a future ID must not abort an already-published lower generation.
void publish_generation(Engine & engine, int64_t generation) {
    if (generation_is_fenced(engine.cancelled_through, generation)) {
        throw Error(ErrorKind::CANCELLED, "LFM3 generation was cancelled before begin");
    }
    engine.last_generation = generation;
    engine.generation_state.store(generation);
    if (generation_is_fenced(engine.cancelled_through, generation)) {
        cancel_exact_generation(engine.generation_state, generation);
        engine.finished = true;
        engine.finish_reason = "cancelled";
        throw Error(ErrorKind::CANCELLED, "LFM3 generation was cancelled during begin");
    }
}

bool abort_decode(void * opaque) {
    const auto * engine = static_cast<Engine *>(opaque);
    return engine->closing.load() || engine->generation_state.load() < 0;
}

void check_generation(Engine & engine, int64_t generation) {
    require(generation > 0, "LFM3 generation ID must be positive");
    check(!engine.closing.load() && !engine.disposed, "LFM3 native handle is closing");
    const int64_t state = engine.generation_state.load();
    if (state == -generation && generation > 0) {
        throw Error(ErrorKind::CANCELLED, "LFM3 generation was cancelled");
    }
    check(generation > 0 && state == generation, "Stale LFM3 generation");
}

std::vector<common_chat_msg> parse_messages(const std::string & text) {
    json value;
    try { value = json::parse(text); }
    catch (...) { throw Error(ErrorKind::ARGUMENT, "Invalid LFM3 messages JSON"); }
    require(value.is_array() && !value.empty() && value.size() <= MAX_MESSAGES,
            "LFM3 requires a bounded nonempty messages array");
    std::vector<common_chat_msg> messages;
    messages.reserve(value.size());
    bool seen_non_system = false;
    std::string previous_role;
    for (const auto & item : value) {
        require(item.is_object() && item.size() == 2 && item.contains("role") && item.contains("content") &&
                item["role"].is_string() && item["content"].is_string(), "LFM3 messages require only role and text content");
        const std::string role = item["role"].get<std::string>();
        const std::string content = item["content"].get<std::string>();
        require(role == "system" || role == "user" || role == "assistant", "Unsupported LFM3 message role");
        require(!content.empty() && content.size() <= MAX_MESSAGE_BYTES, "LFM3 message text is empty or too large");
        if (role == "system") {
            require(messages.empty() && !seen_non_system, "LFM3 allows one initial system message");
        } else {
            require((!seen_non_system && role == "user") ||
                    (seen_non_system && role != previous_role), "LFM3 requires alternating user and assistant turns");
            seen_non_system = true;
        }
        common_chat_msg message;
        message.role = role;
        message.content = content;
        messages.push_back(std::move(message));
        previous_role = role;
    }
    require(messages.back().role == "user", "LFM3 generation must end with a user message");
    return messages;
}

// Parse special tokens only in template-owned parts. A user's literal control
// marker must remain ordinary text instead of injecting a new chat role.
std::vector<llama_token> tokenize_prompt(const llama_vocab * vocab, const common_chat_prompt & prompt) {
    std::vector<llama_token> tokens;
    size_t rendered_bytes = 0;
    bool first = true;
    for (const auto & part : prompt.parts) {
        rendered_bytes += part.text.size();
        require(rendered_bytes <= MAX_RENDERED_BYTES, "LFM3 rendered prompt is too large");
        if (part.text.empty()) continue;
        int32_t count = llama_tokenize(vocab, part.text.data(), static_cast<int32_t>(part.text.size()),
                                       nullptr, 0, first, !part.is_input);
        check(count != std::numeric_limits<int32_t>::min(), "LFM3 tokenization failed");
        if (count < 0) count = -count;
        require(count <= MAX_CONTEXT && tokens.size() + static_cast<size_t>(count) <= MAX_CONTEXT,
                "LFM3 conversation exceeds the bounded context; shorten it and retry");
        std::vector<llama_token> chunk(static_cast<size_t>(count));
        const int32_t actual = llama_tokenize(vocab, part.text.data(), static_cast<int32_t>(part.text.size()),
                                              chunk.data(), count, first, !part.is_input);
        check(actual >= 0 && actual <= count, "LFM3 tokenization failed");
        chunk.resize(static_cast<size_t>(actual));
        tokens.insert(tokens.end(), chunk.begin(), chunk.end());
        first = false;
    }
    require(!tokens.empty(), "LFM3 rendered an empty prompt");
    return tokens;
}

using SamplerOwner = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;

SamplerOwner make_general_chat_sampler(const llama_vocab * vocab, const std::vector<llama_token> & prompt,
                                      const llama_logit_bias * codec_bias = nullptr, size_t codec_bias_count = 0,
                                      bool greedy = false) {
    SamplerOwner sampler(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
    check(sampler != nullptr, "LFM3 sampler allocation failed");
    const auto add = [&](llama_sampler * value) {
        SamplerOwner node(value, llama_sampler_free);
        check(node != nullptr, "LFM3 sampler allocation failed");
        // b11960 chain_add only transfers ownership after vector insertion;
        // retain RAII ownership if that insertion throws an allocation error.
        llama_sampler_chain_add(sampler.get(), node.get());
        node.release();
    };
    // Upstream common_sampler_init applies model suppression before sampling.
    int32_t suppressed_count = 0;
    const llama_token * suppressed = llama_vocab_get_suppress_tokens(vocab, &suppressed_count);
    if (suppressed_count > 0) {
        std::vector<llama_logit_bias> biases;
        biases.reserve(static_cast<size_t>(suppressed_count));
        for (int32_t i = 0; i < suppressed_count; ++i) {
            biases.push_back({suppressed[i], -std::numeric_limits<float>::infinity()});
        }
        add(llama_sampler_init_logit_bias(llama_vocab_n_tokens(vocab), biases.size(), biases.data()));
    }
    if (codec_bias_count) {
        check(codec_bias != nullptr && codec_bias_count <= 128, "LFM3 speech bias is invalid");
        add(llama_sampler_init_logit_bias(llama_vocab_n_tokens(vocab), codec_bias_count, codec_bias));
    }
    if (greedy) {
        // AUDIO/OMNI publisher GGUF metadata: top_k=1, temp=0, repeat=1.
        // Suppression and explicit text-only codec biases remain applied.
        add(llama_sampler_init_greedy());
        for (const auto token : prompt) llama_sampler_accept(sampler.get(), token);
        return sampler;
    }
    add(llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), SAMPLER_REPEAT_LAST_N,
                                     SAMPLER_REPEAT_PENALTY, 0.0f, 0.0f));
    // Disabled CLI stages (DRY, top-n-sigma, typical-p and XTC) are no-ops.
    add(llama_sampler_init_top_k(SAMPLER_TOP_K));
    add(llama_sampler_init_top_p(SAMPLER_TOP_P, 0));
    add(llama_sampler_init_min_p(SAMPLER_MIN_P, 0));
    add(llama_sampler_init_temp(SAMPLER_TEMPERATURE));
    add(llama_sampler_init_dist(SAMPLER_QA_SEED));
    // server_slot::init_sampler primes the chain with the complete prompt,
    // including prior assistant turns. Generated tokens are accepted once by
    // llama_sampler_sample itself; accepting them again would double-count.
    for (const auto token : prompt) llama_sampler_accept(sampler.get(), token);
    return sampler;
}

struct BudgetedSampler {
    SamplerOwner chain;
    llama_sampler * budget; // Borrowed by Engine after chain ownership transfers.
    int block_limit;
};

std::vector<llama_token> reasoning_marker(const llama_vocab * vocab, const std::string & literal) {
    auto tokens = common_tokenize(vocab, literal, false, true);
    check(!tokens.empty() && tokens.size() <= 16 && common_detokenize(vocab, tokens, true) == literal,
          "LFM3 trusted reasoning marker did not round-trip");
    for (const auto token : tokens) {
        check(!llama_vocab_is_eog(vocab, token), "LFM3 reasoning marker contains an end token");
    }
    return tokens;
}

BudgetedSampler make_budgeted_chat_sampler(const llama_vocab * vocab,
                                          const std::vector<llama_token> & prompt,
                                          int max_tokens, const llama_logit_bias * codec_bias = nullptr,
                                          size_t codec_bias_count = 0) {
    // Prime only the inner general sampler. Historical prompt reasoning must
    // not spend the current generation's private budget or change its state.
    auto inner = make_general_chat_sampler(vocab, prompt, codec_bias, codec_bias_count);
    const auto start = reasoning_marker(vocab, "<think>");
    const auto end = reasoning_marker(vocab, "</think>");
    int32_t suppressed_count = 0;
    const auto * suppressed = llama_vocab_get_suppress_tokens(vocab, &suppressed_count);
    for (const auto token : end) {
        for (int32_t i = 0; i < suppressed_count; ++i) {
            check(token != suppressed[i], "LFM3 closing marker is suppressed by this model");
        }
    }
    const int limit = std::min(REASONING_BLOCK_TOKENS, max_tokens / 2);
    SamplerOwner budget(common_reasoning_budget_init(vocab, {start}, {end}, end,
                        limit, REASONING_BUDGET_COUNTING), llama_sampler_free);
    check(budget != nullptr, "LFM3 reasoning sampler allocation failed");
    SamplerOwner outer(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
    check(outer != nullptr, "LFM3 sampler allocation failed");
    auto * borrowed = budget.get();
    // Force the trusted closing tag before the existing top-k/p/min-p stages
    // prune candidates. No answer text or budget message is injected. Each
    // generated token is accepted once by both children via the outer chain.
    llama_sampler_chain_add(outer.get(), budget.get());
    budget.release();
    llama_sampler_chain_add(outer.get(), inner.get());
    inner.release();
    return {std::move(outer), borrowed, limit};
}

void begin(Engine & engine, const std::string & messages, int max_tokens, int64_t generation) {
    check(!engine.closing.load() && !engine.disposed, "LFM3 native handle is closing");
    require(generation > 0 && generation > engine.last_generation, "LFM3 generation IDs must increase");
    require(max_tokens > 0 && max_tokens <= MAX_OUTPUT_TOKENS, "LFM3 output limit is out of bounds");
    check(engine.finished || engine.generation_state.load() < 0,
          "Cancel and acknowledge the current LFM3 generation before starting another");
    // The call mutex is held. A cancelled prior decode has returned before this
    // state changes, and old generation IDs can never operate on the new turn.
    engine.clear_media_request();
    publish_generation(engine, generation);
    engine.finished = false;
    engine.finish_reason = "prefill";
    engine.generated_tokens = 0;
    engine.reasoning_budget = nullptr;
    engine.reasoning_block_limit = 0;
    engine.reasoning_forced_token_steps = 0;
    engine.reasoning_natural_closes = 0;
    engine.reasoning_forced_closes = 0;
    engine.reasoning_blocks = 0;
    engine.generated_bytes = 0;
    engine.prompt_tokens = 0;
    engine.sampler_prompt_tokens_accepted = 0;
    engine.output_limit = 0;
    engine.prefill_ms = 0;
    engine.supports_thinking = false;
    engine.prefix_has_open_think = false;
    engine.pending.clear();
    engine.stops.clear();
    engine.decode_ms = 0;
    try {
        common_chat_templates_inputs inputs;
        inputs.messages = parse_messages(messages);
        inputs.add_generation_prompt = true;
        inputs.use_jinja = true;
        inputs.enable_thinking = engine.private_reasoning;
        inputs.chat_template_kwargs["enable_thinking"] = engine.private_reasoning ? "true" : "false";
        inputs.parallel_tool_calls = false;
        common_chat_params formatted;
        try { formatted = common_chat_templates_apply(engine.templates.get(), inputs); }
        catch (...) { throw Error(ErrorKind::STATE, "LFM3 model chat-template formatting failed"); }
        engine.supports_thinking = formatted.supports_thinking;
        // Some otherwise valid templates are content-only to the common
        // parser and leave generation_prompt empty. Inspect only the trailing
        // template-owned parts, never a user's literal <think> text.
        std::string prefix;
        for (auto part = formatted.prompt.parts.rbegin(); part != formatted.prompt.parts.rend() && !part->is_input; ++part) {
            require(prefix.size() + part->text.size() <= MAX_RENDERED_BYTES, "LFM3 generation prefix is too large");
            prefix.insert(0, part->text);
        }
        if (prefix.empty()) prefix = formatted.generation_prompt;
        const auto open = prefix.rfind("<think>");
        const auto closed = prefix.rfind("</think>");
        engine.prefix_has_open_think = open != std::string::npos && (closed == std::string::npos || open > closed);
        // Verify the publisher template's selected reasoning state before
        // letting the managed text filter publish any generation.
        check(meow_local_text::trusted_prefix(engine.bundle_id, engine.supports_thinking, prefix),
              "The registered local text generation prefix was not verified; no output allowed");
        for (const auto & stop : formatted.additional_stops) {
            require(!stop.empty() && stop.size() <= MAX_STOP_BYTES, "LFM3 template stop sequence is invalid");
            check(!engine.private_reasoning || std::string("</think>").find(stop) == std::string::npos,
                  "LFM3 template stop interrupts the trusted reasoning marker");
            engine.stops.push_back(stop);
        }
        auto tokens = tokenize_prompt(llama_model_get_vocab(engine.model), formatted.prompt);
        require(tokens.size() + static_cast<size_t>(max_tokens) <= llama_n_ctx(engine.context),
                "LFM3 conversation plus output exceeds context; shorten it and retry");
        engine.prompt_tokens = static_cast<int>(tokens.size());
        engine.output_limit = max_tokens;
        check_generation(engine, generation);
        llama_memory_clear(llama_get_memory(engine.context), true);
        // The non-thinking Qwen fallback never inherits LFM's private prefix
        // or forced closing-token budget. Its registered profile is greedy.
        if (engine.private_reasoning) {
            auto sampler = make_budgeted_chat_sampler(llama_model_get_vocab(engine.model), tokens, max_tokens);
            if (engine.sampler != nullptr) llama_sampler_free(engine.sampler);
            engine.sampler = sampler.chain.release();
            engine.reasoning_budget = sampler.budget;
            engine.reasoning_block_limit = sampler.block_limit;
            engine.reasoning_blocks = 1;
        } else {
            auto sampler = make_general_chat_sampler(llama_model_get_vocab(engine.model), tokens, nullptr, 0, true);
            if (engine.sampler != nullptr) llama_sampler_free(engine.sampler);
            engine.sampler = sampler.release();
        }
        engine.sampler_prompt_tokens_accepted = engine.prompt_tokens;
        const auto start = Clock::now();
        for (size_t offset = 0; offset < tokens.size(); offset += PREFILL_BATCH) {
            check_generation(engine, generation);
            const auto count = static_cast<int32_t>(std::min(static_cast<size_t>(PREFILL_BATCH), tokens.size() - offset));
            const int result = llama_decode(engine.context, llama_batch_get_one(tokens.data() + offset, count));
            check_generation(engine, generation);
            check(result == 0, "LFM3 prompt evaluation failed");
        }
        engine.prefill_ms = milliseconds(start);
        engine.finish_reason = "generating";
    } catch (...) {
        engine.finished = true;
        engine.pending.clear();
        engine.finish_reason = engine.generation_state.load() == -generation ? "cancelled" : "error";
        throw;
    }
}

std::string token_piece(Engine & engine, llama_token token) {
    const auto * vocab = llama_model_get_vocab(engine.model);
    char initial[256];
    int32_t count = llama_token_to_piece(vocab, token, initial, sizeof(initial), 0, true);
    check(count != std::numeric_limits<int32_t>::min(), "LFM3 output token conversion failed");
    if (count >= 0) return std::string(initial, static_cast<size_t>(count));
    if (count < 0) count = -count;
    check(count >= 0 && static_cast<size_t>(count) <= MAX_TOKEN_BYTES, "LFM3 output token is too large");
    std::string piece(static_cast<size_t>(count), '\0');
    if (count != 0) {
        const int32_t actual = llama_token_to_piece(vocab, token, piece.data(), count, 0, true);
        check(actual >= 0 && actual <= count, "LFM3 output token conversion failed");
        piece.resize(static_cast<size_t>(actual));
    }
    return piece;
}

// Withhold only a possible stop-prefix; raw UTF-8 bytes otherwise stay intact.
// A stop split across token boundaries must not leak to the visible stream.
std::string take_visible(Engine & engine) {
    size_t stop_at = std::string::npos;
    for (const auto & stop : engine.stops) stop_at = std::min(stop_at, engine.pending.find(stop));
    if (stop_at != std::string::npos) {
        std::string ready = engine.pending.substr(0, stop_at);
        engine.pending.clear();
        engine.finished = true;
        engine.finish_reason = "template_stop";
        return ready;
    }
    if (engine.finished) {
        std::string ready = std::move(engine.pending);
        engine.pending.clear();
        return ready;
    }
    size_t keep = 0;
    for (const auto & stop : engine.stops) {
        const size_t limit = std::min(engine.pending.size(), stop.size() - 1);
        for (size_t length = 1; length <= limit; ++length) {
            if (engine.pending.compare(engine.pending.size() - length, length, stop, 0, length) == 0) keep = std::max(keep, length);
        }
    }
    std::string ready = engine.pending.substr(0, engine.pending.size() - keep);
    engine.pending.erase(0, engine.pending.size() - keep);
    return ready;
}

std::string next_piece(Engine & engine, int64_t generation) {
    check_generation(engine, generation);
    while (!engine.finished) {
        check_generation(engine, generation);
        if (engine.generated_tokens >= engine.output_limit) {
            engine.finished = true;
            engine.finish_reason = "max_tokens";
            break;
        }
        const auto start = Clock::now();
        const auto reasoning_before = common_reasoning_budget_get_state(engine.reasoning_budget);
        const llama_token token = llama_sampler_sample(engine.sampler, engine.context, -1);
        const auto reasoning_after = common_reasoning_budget_get_state(engine.reasoning_budget);
        if (llama_vocab_is_eog(llama_model_get_vocab(engine.model), token)) {
            engine.finished = true;
            engine.finish_reason = "eog";
            break;
        }
        std::string piece = token_piece(engine, token);
        check(engine.generated_bytes + piece.size() <= MAX_OUTPUT_BYTES, "LFM3 output byte limit exceeded");
        llama_token value = token;
        const int result = llama_decode(engine.context, llama_batch_get_one(&value, 1));
        check_generation(engine, generation);
        check(result == 0, "LFM3 token evaluation failed");
        // Count only successfully decoded non-EOG tokens. Sampler acceptance
        // occurs inside sample() first; a cancelled/failed decode must not be
        // reported as a committed forced marker or completed private block.
        if (reasoning_before == REASONING_BUDGET_FORCING) ++engine.reasoning_forced_token_steps;
        if (reasoning_after == REASONING_BUDGET_DONE && reasoning_before != REASONING_BUDGET_DONE) {
            if (reasoning_before == REASONING_BUDGET_FORCING) ++engine.reasoning_forced_closes;
            else ++engine.reasoning_natural_closes;
        }
        if (reasoning_before == REASONING_BUDGET_DONE &&
            (reasoning_after == REASONING_BUDGET_COUNTING || reasoning_after == REASONING_BUDGET_FORCING)) {
            ++engine.reasoning_blocks;
        }
        engine.decode_ms += milliseconds(start);
        ++engine.generated_tokens;
        engine.generated_bytes += piece.size();
        engine.pending += piece;
        std::string ready = take_visible(engine);
        if (!ready.empty()) return ready;
    }
    // Flush an incomplete stop-prefix at normal EOS/output cap; it is not a
    // matched stop. The caller still owns incremental UTF-8/private filtering.
    std::string final = std::move(engine.pending);
    engine.pending.clear();
    return final;
}

// Media extensions deliberately reuse Engine, registry and OpenReservation.
// There is no second native pool in which another bundle could allocate.
struct BundleSpec {
    const char * id;
    const char * model;
    const char * projector;
    bool image;
    bool audio;
    const char * architecture;
    bool private_reasoning;
    int image_side;
};

const BundleSpec & bundle_spec(const std::string & id) {
    static const BundleSpec known[] = {
        {"lfm3-text-1_7b", "LFM3-1.7B-Q4_K_M.gguf", "", false, false, "lfm3", true, MAX_IMAGE_SIDE},
        {"lfm3-text-1_7b-direct", "LFM3-1.7B-Q4_K_M.gguf", "", false, false, "lfm3", false, MAX_IMAGE_SIDE},
        {"qwen2_5-0_5b-text", "qwen2.5-0.5b-instruct-q4_k_m.gguf", "", false, false, "qwen2", false, MAX_IMAGE_SIDE},
        {"lfm3-vision-2b", "LFM3-VL-2B-Q4_K_M.gguf", "mmproj-LFM3-VL-2B-Q8_0.gguf", true, false, "lfm3", true, MAX_IMAGE_SIDE},
        {"lfm3-audio-2b", "LFM3-Audio-2B-Q4_K_M.gguf", "mmproj-LFM3-Audio-2B-Q8_0.gguf", false, true, "lfm3", false, MAX_IMAGE_SIDE},
        {"lfm3-omni-2b", "LFM3-Omni-2B-Q4_K_M.gguf", "mmproj-LFM3-Omni-2B-Q8_0.gguf", true, true, "lfm3", false, MAX_IMAGE_SIDE},
        {"smolvlm-256m-vision", "SmolVLM-256M-Instruct-Q8_0.gguf", "mmproj-SmolVLM-256M-Instruct-Q8_0.gguf",
            true, false, "llama", false, 256},
    };
    for (const auto & item : known) if (id == item.id) return item;
    throw Error(ErrorKind::ARGUMENT, "Unknown LFM3 bundle identifier");
}

// Original HF template at7e3e67ed.../chat_template.json, verified against
// the official GGUF. This is a formatting identity check, not remote code.
constexpr const char * SMOL_VISION_TEMPLATE = R"SMOL(<|im_start|>{% for message in messages %}{{message['role'] | capitalize}}{% if message['content'][0]['type'] == 'image' %}{{':'}}{% else %}{{': '}}{% endif %}{% for line in message['content'] %}{% if line['type'] == 'text' %}{{line['text']}}{% elif line['type'] == 'image' %}{{ '<image>' }}{% endif %}{% endfor %}<end_of_utterance>
{% endfor %}{% if add_generation_prompt %}{{ 'Assistant:' }}{% endif %})SMOL";

void require_bundle_file(const std::string & path, const char * basename) {
    const std::string name(basename);
    require(!name.empty() && !path.empty() && path[0] == '/' &&
            path.find('\0') == std::string::npos && path.size() > name.size() &&
            path[path.size() - name.size() - 1] == '/' &&
            path.compare(path.size() - name.size(), name.size(), name) == 0,
            "LFM3 bundle requires its registered local filename");
    struct stat status{};
    require(lstat(path.c_str(), &status) == 0 && S_ISREG(status.st_mode) && status.st_size > 0,
            "LFM3 bundle file must be a regular file, not a symlink");
}

bool continue_load(float, void * opaque) { return !abort_decode(opaque); }
bool media_eval(ggml_tensor *, bool ask, void * opaque) {
    // Observing nodes gives the following ask=false callback a cancellation
    // point. Its synchronization overhead must be measured in acceptance.
    return ask || !abort_decode(opaque);
}

int64_t open_bundle(const std::string & model_path, const std::string & projector_path,
                    const std::string & id, int context, int threads) {
    require(context >= MIN_CONTEXT && context <= MAX_CONTEXT, "LFM3 context must be between 256 and 2048 tokens");
    require(threads >= 1 && threads <= 4, "LFM3 CPU thread count must be between 1 and 4");
    require_cpu_features();
    const auto & spec = bundle_spec(id);
    const bool small_vision = id == "smolvlm-256m-vision";
    require(!small_vision || (context == 1024 && threads == 2), "SmolVLM requires its bounded1024-context/CPU2 QA profile");
    require_bundle_file(model_path, spec.model);
    if (spec.image || spec.audio) require_bundle_file(projector_path, spec.projector);
    else require(projector_path.empty(), "Text-only LFM3 cannot load a projector");
    OpenReservation reservation;
    std::call_once(backend_once, [] { llama_backend_init(); });
    const auto start = Clock::now();
    auto engine = std::make_shared<Engine>();
    engine->bundle_id = id;
    engine->small_vision = small_vision;
    engine->private_reasoning = spec.private_reasoning;
    engine->requested_context = context;
    engine->threads = threads;
    auto model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
    model_params.use_extra_bufts = false;
    model_params.progress_callback = continue_load;
    model_params.progress_callback_user_data = engine.get();
    engine->model = llama_model_load_from_file(model_path.c_str(), model_params);
    check(engine->model != nullptr, "LFM3 GGUF model loading failed");
    char architecture[32]{};
    check(llama_model_meta_val_str(engine->model, "general.architecture", architecture, sizeof(architecture)) ==
            static_cast<int>(std::strlen(spec.architecture)) && std::string(architecture) == spec.architecture,
            "The GGUF is not the registered local model architecture");
    const char * source = llama_model_chat_template(engine->model, nullptr);
    check(source != nullptr && source[0] != '\0', "LFM3 GGUF has no model chat template");
    if (small_vision) {
        check(std::string(source) == SMOL_VISION_TEMPLATE, "SmolVLM's embedded template differs from its pinned publisher template");
        const auto * vocab = llama_model_get_vocab(engine->model);
        const auto eos = llama_vocab_eos(vocab), bos = llama_vocab_bos(vocab);
        check(eos != LLAMA_TOKEN_NULL && bos != LLAMA_TOKEN_NULL &&
                std::string(llama_vocab_get_text(vocab, eos)) == "<end_of_utterance>" &&
                std::string(llama_vocab_get_text(vocab, bos)) == "<|im_start|>", "SmolVLM's BOS/EOS identity is invalid");
    }
    try { engine->templates = common_chat_templates_init(engine->model, ""); }
    catch (...) { throw Error(ErrorKind::STATE, "LFM3 model chat-template initialization failed"); }
    check(engine->templates != nullptr, "LFM3 model chat template is unavailable");
    auto params = llama_context_default_params();
    params.n_ctx = static_cast<uint32_t>(context);
    params.n_batch = small_vision ? 128 : (spec.image || spec.audio ? std::min(context, MEDIA_BATCH) : PREFILL_BATCH);
    params.n_ubatch = params.n_batch;
    params.n_seq_max = 1;
    meow_lfm3::apply_output_policy(params, id);
    params.n_threads = threads;
    params.n_threads_batch = threads;
    params.offload_kqv = false;
    params.op_offload = false;
    params.pooling_type = LLAMA_POOLING_TYPE_NONE;
    params.embeddings = spec.audio;
    params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
    params.abort_callback = abort_decode;
    params.abort_callback_data = engine.get();
    engine->context = llama_init_from_model(engine->model, params);
    check(engine->context != nullptr, "LFM3 CPU context initialization failed");
    check(llama_n_ctx(engine->context) <= MAX_CONTEXT && llama_n_batch(engine->context) <= MEDIA_BATCH &&
            llama_n_ubatch(engine->context) <= MEDIA_BATCH, "LFM3 runtime exceeded its native limits");
    if (spec.image || spec.audio) {
        auto media = mtmd_context_params_default();
        media.use_gpu = false;
        media.warmup = false;
        media.print_timings = false;
        media.n_threads = threads;
        media.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
        media.image_max_tokens = small_vision ? 64 : std::min(context, MEDIA_BATCH);
        if (small_vision) media.image_min_tokens = 64;
        media.progress_callback = continue_load;
        media.progress_callback_user_data = engine.get();
        media.cb_eval = media_eval;
        media.cb_eval_user_data = engine.get();
        engine->projector = mtmd_init_from_file(projector_path.c_str(), engine->model, media);
        check(engine->projector != nullptr, "LFM3 projector initialization failed");
        const auto cap = mtmd_helper_get_capabilities(engine->model, engine->projector);
        engine->image_capability = mtmd_support_vision(engine->projector);
        engine->audio_capability = mtmd_support_audio(engine->projector);
        engine->speech_capability = cap.audio_gen &&
                mtmd_gen_audio_get_info(engine->projector).type == MTMD_GEN_AUDIO_TYPE_LFM3A;
        check(cap.chat && cap.text_gen && engine->image_capability == spec.image &&
                engine->audio_capability == spec.audio && engine->speech_capability == spec.audio,
                "Loaded LFM3 projector capabilities do not match its registered bundle");
        if (spec.audio) {
            check(llama_model_chat_template(engine->model, "tts") != nullptr,
                    "LFM3 speech bundle has no named TTS template");
        }
    }
    engine->open_ms = milliseconds(start);
    return reservation.commit(engine);
}

void claim_media_generation(Engine & engine, int max_tokens, int64_t generation, RequestKind kind) {
    check(!engine.closing.load() && !engine.disposed, "LFM3 native handle is closing");
    require(generation > 0 && generation > engine.last_generation, "LFM3 generation IDs must increase");
    require(max_tokens > 0 && max_tokens <= MAX_OUTPUT_TOKENS, "LFM3 output limit is out of bounds");
    check(engine.finished || engine.generation_state.load() < 0,
            "Cancel and acknowledge the current LFM3 generation before starting another");
    engine.clear_media_request();
    publish_generation(engine, generation);
    engine.request_kind = kind;
    engine.reasoning_budget = nullptr;
    engine.reasoning_block_limit = 0;
    engine.reasoning_forced_token_steps = 0;
    engine.reasoning_natural_closes = 0;
    engine.reasoning_forced_closes = 0;
    engine.reasoning_blocks = 0;
    engine.sampler_prompt_tokens_accepted = 0;
    engine.finished = false;
    engine.finish_reason = "prefill";
    engine.output_limit = max_tokens;
    engine.prompt_tokens = 0;
    engine.generated_tokens = 0;
    engine.generated_bytes = 0;
    engine.pending.clear();
    engine.stops.clear();
    engine.supports_thinking = false;
    engine.prefix_has_open_think = false;
    engine.prefill_ms = 0;
    engine.decode_ms = 0;
}

void fail_media_generation(Engine & engine, int64_t generation) {
    engine.finished = true;
    engine.pending.clear();
    if (engine.audio_helper != nullptr) {
        mtmd_helper_gen_audio_free(engine.audio_helper);
        engine.audio_helper = nullptr;
    }
    engine.hidden.clear();
    engine.generated_pcm.clear();
    engine.finish_reason = engine.generation_state.load() == -generation ? "cancelled" : "error";
}

// VL reuses current bounded private text policy. Audio/Omni use the pinned
// publisher greedy/no-reasoning policy. Codec bias disables output-mode tokens
// before either sampler can prune them; speech frames use the codec defaults.
void media_sampler(Engine & engine, const llama_logit_bias * bias = nullptr, size_t count = 0) {
    if (engine.request_kind == RequestKind::SPEECH) return; // Audio helper samples codec frames, not text.
    const auto * vocab = llama_model_get_vocab(engine.model);
    if (!engine.private_reasoning) {
        // Smol is an explicitly experimental deterministic evaluation profile;
        // do not apply LFM reasoning controls or claim publisher sampler parity.
        auto sampler = make_general_chat_sampler(vocab, engine.media_sampler_prompt, bias, count, true);
        engine.reasoning_budget = nullptr;
        if (engine.sampler != nullptr) llama_sampler_free(engine.sampler);
        engine.sampler = sampler.release();
        engine.sampler_prompt_tokens_accepted = static_cast<int>(engine.media_sampler_prompt.size());
        return;
    }
    auto sampler = make_budgeted_chat_sampler(vocab, engine.media_sampler_prompt, engine.output_limit, bias, count);
    engine.reasoning_budget = nullptr;
    if (engine.sampler != nullptr) llama_sampler_free(engine.sampler);
    engine.sampler = sampler.chain.release();
    engine.reasoning_budget = sampler.budget;
    engine.reasoning_block_limit = sampler.block_limit;
    engine.reasoning_blocks = 1;
    engine.sampler_prompt_tokens_accepted = static_cast<int>(engine.media_sampler_prompt.size());
}

struct MediaFormat {
    common_chat_params full;
    common_chat_params user_prefix;
    std::string suffix;
    std::string marker;
};

MediaFormat format_media(Engine & engine, const std::string & messages_json, int64_t generation,
                         bool transcription) {
    common_chat_templates_inputs inputs;
    inputs.messages = parse_messages(messages_json);
    inputs.use_jinja = true;
    // Audio has no thinking channel and Omni is not trained to reason (pinned
    // server README). VL retains the existing bounded private-thinking policy.
    const bool thinking = engine.private_reasoning && MODEL_THINKING_ENABLED;
    inputs.enable_thinking = thinking;
    inputs.chat_template_kwargs["enable_thinking"] = thinking ? "true" : "false";
    inputs.parallel_tool_calls = false;
    if (transcription) {
        // The named "asr" template is the vendor's LIVE-ASR protocol, not the
        // offline-file task used here. Preserve policy and add the public task
        // preset to the normal template instead of pretending to support live ASR.
        const auto task = common_chat_get_asr_prompt(engine.templates.get(), "en");
        check(!task.system.empty(), "LFM3 offline ASR task template is unavailable");
        if (inputs.messages.front().role == "system") {
            require(inputs.messages.front().content.size() + task.system.size() + 2 <= MAX_MESSAGE_BYTES,
                    "LFM3 task system prompt exceeds its limit");
            inputs.messages.front().content += "\n\n" + task.system;
        } else {
            common_chat_msg system; system.role = "system"; system.content = task.system;
            inputs.messages.insert(inputs.messages.begin(), std::move(system));
        }
    }
    MediaFormat result;
    auto & user = inputs.messages.back();
    if (engine.small_vision) {
        // The publisher template renders a typed image first as User:<image>,
        // without a text-only substitute. Exactly one collision-checked slot
        // is later replaced by the actual bitmap in media_chunks.
        result.marker = "<image>";
        for (const auto & msg : inputs.messages) require(msg.content.find(result.marker) == std::string::npos,
                "The SmolVLM request contains the reserved image marker");
        user.content_parts = {{"image", "", ""}, {"text", user.content, ""}};
        user.content.clear();
    } else {
        // Collision checking, not secrecy, makes this an app-owned slot.
        for (int attempt = 0; attempt < 1024; ++attempt) {
            const std::string candidate = "__MEOW_MEDIA_" + std::to_string(generation) + "_" + std::to_string(attempt) + "__";
            bool found = false;
            for (const auto & msg : inputs.messages) if (msg.content.find(candidate) != std::string::npos) found = true;
            if (!found) { result.marker = candidate; break; }
        }
        check(!result.marker.empty(), "LFM3 media placeholder capacity exhausted");
        require(user.content.size() + result.marker.size() + 1 <= MAX_MESSAGE_BYTES,
                "LFM3 media message exceeds its limit");
        user.content = result.marker + "\n" + user.content;
    }
    try {
        inputs.add_generation_prompt = false;
        result.user_prefix = common_chat_templates_apply(engine.templates.get(), inputs);
        inputs.add_generation_prompt = true;
        result.full = common_chat_templates_apply(engine.templates.get(), inputs);
    } catch (...) { throw Error(ErrorKind::STATE, "LFM3 media chat-template formatting failed"); }
    const auto prefix = result.user_prefix.prompt.str();
    const auto full = result.full.prompt.str();
    require(!prefix.empty() && prefix.size() <= MAX_RENDERED_BYTES && full.size() <= MAX_RENDERED_BYTES &&
            full.size() > prefix.size() && full.compare(0, prefix.size(), prefix) == 0,
            "LFM3 media template has no compatible assistant continuation");
    size_t offset = 0;
    for (const auto & part : result.full.prompt.parts) {
        const size_t end = offset + part.text.size();
        if (end > prefix.size()) check(!part.is_input, "LFM3 assistant continuation contains user input");
        offset = end;
    }
    result.suffix = full.substr(prefix.size());
    engine.supports_thinking = result.full.supports_thinking;
    const auto opening = result.suffix.rfind("<think>");
    const auto closing = result.suffix.rfind("</think>");
    engine.prefix_has_open_think = opening != std::string::npos && (closing == std::string::npos || opening > closing);
    if (engine.private_reasoning) {
        check(meow_local_text::trusted_prefix(engine.bundle_id, engine.supports_thinking, prefix),
              "The registered local text generation prefix was not verified; no output allowed");
    } else {
        check(!engine.prefix_has_open_think,
              "LFM3 disabled reasoning prefix unexpectedly opened a private channel");
    }
    for (const auto & stop : result.full.additional_stops) {
        require(!stop.empty() && stop.size() <= MAX_STOP_BYTES, "LFM3 template stop sequence is invalid");
        check(std::string("</think>").find(stop) == std::string::npos,
              "LFM3 template stop interrupts the trusted reasoning marker");
        engine.stops.push_back(stop);
    }
    return result;
}

using MediaChunks = std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)>;
using MediaBitmap = std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)>;

MediaChunks media_chunks(Engine & engine, const common_chat_prompt & prompt, const std::string & marker,
                          const mtmd_bitmap * bitmap, int64_t generation) {
    std::deque<std::string> storage;
    std::deque<mtmd_input_text> texts;
    std::deque<mtmd_input_part> parts;
    size_t bytes_count = 0;
    int marker_count = 0;
    auto append = [&](std::string text, bool parse_special) {
        if (text.empty()) return;
        require(bytes_count + text.size() <= MAX_RENDERED_BYTES, "LFM3 rendered media prompt is too large");
        bytes_count += text.size();
        storage.push_back(std::move(text));
        texts.push_back({storage.back().data(), storage.back().size(), false, parse_special});
        parts.push_back({&texts.back(), nullptr});
    };
    for (const auto & item : prompt.parts) {
        check_generation(engine, generation);
        size_t offset = 0;
        for (;;) {
            const auto pos = item.text.find(marker, offset);
            if (pos == std::string::npos) { append(item.text.substr(offset), !item.is_input); break; }
            append(item.text.substr(offset, pos - offset), !item.is_input);
            check(++marker_count == 1, "LFM3 media template duplicated its placeholder");
            parts.push_back({nullptr, bitmap});
            offset = pos + marker.size();
        }
    }
    check(marker_count == 1 && parts.size() <= 512, "LFM3 media prompt parts are invalid");
    std::vector<const mtmd_input_part *> pointers;
    for (const auto & part : parts) pointers.push_back(&part);
    MediaChunks chunks(mtmd_input_chunks_init(), mtmd_input_chunks_free);
    check(chunks != nullptr, "LFM3 media chunk allocation failed");
    const int result = mtmd_tokenize_from_parts(engine.projector, chunks.get(), pointers.data(), pointers.size(), true);
    check_generation(engine, generation);
    check(result == 0, "LFM3 media tokenization failed");
    return chunks;
}

int continuation_tokens(Engine & engine, const std::string & suffix) {
    common_chat_prompt trusted(suffix);
    return static_cast<int>(tokenize_prompt(llama_model_get_vocab(engine.model), trusted).size());
}

llama_pos eval_media(Engine & engine, const mtmd_input_chunks * chunks, int suffix_tokens, int64_t generation) {
    const size_t count = mtmd_input_chunks_size(chunks);
    require(count > 0 && count <= 512, "LFM3 media chunk count is out of bounds");
    int64_t positions = 0;
    size_t image_tokens = 0, image_chunks = 0;
    for (size_t i = 0; i < count; ++i) {
        const auto * chunk = mtmd_input_chunks_get(chunks, i);
        const auto amount = mtmd_input_chunk_get_n_pos(chunk);
        require(amount >= 0, "LFM3 media position count is invalid");
        positions += amount;
        if (engine.small_vision && mtmd_input_chunk_get_type(chunk) == MTMD_INPUT_CHUNK_TYPE_IMAGE) {
            image_tokens += mtmd_input_chunk_get_n_tokens(chunk);
            ++image_chunks;
            require(image_tokens <= 128 && image_chunks <= 2, "SmolVLM image exceeds its single-tile plus overview QA bound");
        }
        require(positions <= MAX_CONTEXT, "LFM3 media exceeds the bounded context");
        if (mtmd_input_chunk_get_type(chunk) != MTMD_INPUT_CHUNK_TYPE_TEXT &&
                mtmd_decode_use_non_causal(engine.projector, chunk)) {
            require(mtmd_input_chunk_get_n_tokens(chunk) <= llama_n_ubatch(engine.context),
                    "LFM3 image exceeds its non-causal microbatch budget");
        }
    }
    require(positions > 0 && positions + suffix_tokens + engine.output_limit + MEDIA_TAIL_POSITIONS <
            llama_n_ctx(engine.context), "LFM3 media plus output exceeds context; shorten it and retry");
    llama_memory_clear(llama_get_memory(engine.context), true);
    llama_pos past = 0;
    for (size_t i = 0; i < count; ++i) {
        check_generation(engine, generation);
        llama_pos next = past;
        const int result = mtmd_helper_eval_chunk_single(engine.projector, engine.context,
                mtmd_input_chunks_get(chunks, i), past, 0,
                static_cast<int32_t>(llama_n_batch(engine.context)), i + 1 == count,
                &next);
        check_generation(engine, generation);
        check(result == 0 && next >= past && next < static_cast<int64_t>(llama_n_ctx(engine.context)),
                "LFM3 media evaluation failed");
        past = next;
    }
    engine.media_sampler_prompt.clear();
    for (size_t i = 0; i < count; ++i) {
        const auto * chunk = mtmd_input_chunks_get(chunks, i);
        if (mtmd_input_chunk_get_type(chunk) != MTMD_INPUT_CHUNK_TYPE_TEXT) continue;
        size_t text_count = 0;
        const auto * text_tokens = mtmd_input_chunk_get_tokens_text(chunk, &text_count);
        check(text_tokens != nullptr || text_count == 0, "LFM3 media text token state is invalid");
        require(text_count <= MAX_CONTEXT && engine.media_sampler_prompt.size() + text_count <= MAX_CONTEXT,
                "LFM3 media sampler prompt exceeds context");
        if (text_count) engine.media_sampler_prompt.insert(engine.media_sampler_prompt.end(), text_tokens, text_tokens + text_count);
    }
    engine.prompt_tokens = past;
    return past;
}

void prepare_audio_helper(Engine & engine, const std::string & prompt, llama_pos past,
                           mtmd_helper_gen_audio_out_mode mode, int64_t generation, bool transcription) {
    (void) transcription;
    check(engine.speech_capability && engine.projector != nullptr, "LFM3 bundle has no speech codec");
    require(llama_pooling_type(engine.context) == LLAMA_POOLING_TYPE_NONE, "LFM3 speech needs unpooled hidden states");
    llama_set_embeddings(engine.context, true);
    engine.audio_helper = mtmd_helper_gen_audio_init(engine.context, engine.projector);
    check(engine.audio_helper != nullptr, "LFM3 speech helper allocation failed");
    auto input = mtmd_helper_gen_audio_inp_default();
    input.seq_id = 0;
    input.n_past = past;
    input.prompt = prompt.data(); input.prompt_len = prompt.size();
    input.out_mode = mode;
    input.stream = true;
    input.out_type = MTMD_HELPER_GEN_AUDIO_OUTTYPE_PCM;
    input.seed = 1;
    const int initialized = mtmd_helper_gen_audio_set_input(engine.audio_helper, &input);
    check_generation(engine, generation);
    check(initialized == 0, "LFM3 speech helper rejected the task prompt");
    size_t count = 0;
    const auto * bias = mtmd_helper_gen_audio_get_logit_bias(engine.audio_helper, &count);
    // Audio helper tokenizes its trusted continuation without an implicit BOS.
    if (engine.request_kind != RequestKind::SPEECH) {
        auto continuation = common_tokenize(llama_model_get_vocab(engine.model), prompt, false, true);
        require(engine.media_sampler_prompt.size() + continuation.size() <= MAX_CONTEXT,
                "LFM3 media sampler prompt exceeds context");
        engine.media_sampler_prompt.insert(engine.media_sampler_prompt.end(), continuation.begin(), continuation.end());
    }
    media_sampler(engine, bias, count);
    for (int iterations = 0;; ++iterations) {
        check_generation(engine, generation);
        check(iterations <= MAX_CONTEXT, "LFM3 speech prompt made no progress");
        const int remaining = mtmd_helper_gen_audio_step_prompt(engine.audio_helper,
                static_cast<int32_t>(llama_n_batch(engine.context)));
        check_generation(engine, generation);
        check(remaining >= 0, "LFM3 speech prompt evaluation failed");
        if (remaining == 0) break;
    }
    const auto * hidden = llama_get_embeddings_ith(engine.context, -1);
    const auto dim = llama_model_n_embd(engine.model);
    check(hidden != nullptr && dim > 0, "LFM3 speech hidden state is unavailable");
    engine.hidden.assign(hidden, hidden + dim);
    engine.audio_sample_rate = mtmd_gen_audio_get_info(engine.projector).sample_rate;
    check(engine.audio_sample_rate > 0 && engine.audio_sample_rate <= MAX_SAMPLE_RATE,
            "LFM3 speech sample rate is unsupported");
}

void begin_media(Engine & engine, const std::string & messages, const mtmd_bitmap * bitmap,
                 int max_tokens, int64_t generation, RequestKind kind) {
    check_generation(engine, generation);
    check(engine.request_kind == kind && engine.output_limit == max_tokens,
            "LFM3 media generation was not reserved");
    try {
        const auto start = Clock::now();
        auto formatted = format_media(engine, messages, generation, kind == RequestKind::AUDIO_TEXT);
        const bool codec = engine.speech_capability;
        auto chunks = media_chunks(engine, codec ? formatted.user_prefix.prompt : formatted.full.prompt,
                formatted.marker, bitmap, generation);
        const int suffix_count = codec ? continuation_tokens(engine, formatted.suffix) : 0;
        const llama_pos past = eval_media(engine, chunks.get(), suffix_count, generation);
        if (codec) {
            prepare_audio_helper(engine, formatted.suffix, past, MTMD_HELPER_GEN_AUDIO_OUT_TEXT,
                    generation, kind == RequestKind::AUDIO_TEXT);
            engine.prompt_tokens += suffix_count;
        } else {
            media_sampler(engine);
        }
        engine.prefill_ms = milliseconds(start);
        engine.finish_reason = "generating";
    } catch (...) { fail_media_generation(engine, generation); throw; }
}

void begin_speech(Engine & engine, const std::string & text, int max_tokens, int64_t generation) {
    check(engine.speech_capability && engine.audio_capability && engine.projector != nullptr,
            "This LFM3 bundle does not support speech output");
    require(!text.empty() && text.size() <= MAX_SPEECH_TEXT_BYTES,
            "LFM3 speech text is empty or exceeds its limit");
    claim_media_generation(engine, max_tokens, generation, RequestKind::SPEECH);
    try {
        const auto start = Clock::now();
        // The helper tokenizes the complete named TTS prompt with special
        // parsing enabled. Match the pinned tokenizer's full special-token
        // cache: CONTROL alone excludes USER_DEFINED tags such as <think>
        // and <tool_call>, and UNKNOWN is also recognized by that parser.
        // Supplied speech text must never become template/protocol structure.
        const auto * vocab = llama_model_get_vocab(engine.model);
        constexpr int reserved = LLAMA_TOKEN_ATTR_CONTROL | LLAMA_TOKEN_ATTR_USER_DEFINED |
                                 LLAMA_TOKEN_ATTR_UNKNOWN;
        for (llama_token token = 0; token < llama_vocab_n_tokens(vocab); ++token) {
            if ((token & 255) == 0) check_generation(engine, generation);
            if (!(static_cast<int>(llama_vocab_get_attr(vocab, token)) & reserved)) continue;
            const auto * control = llama_vocab_get_text(vocab, token);
            require(control == nullptr || control[0] == '\0' || text.find(control) == std::string::npos,
                    "LFM3 speech text contains a reserved special token");
        }
        std::string prompt;
        try { prompt = common_chat_get_tts_prompt(engine.templates.get(), text, "en", "female"); }
        catch (...) { throw Error(ErrorKind::STATE, "LFM3 named TTS template formatting failed"); }
        check(!prompt.empty(), "LFM3 named TTS template is unavailable");
        require(prompt.size() <= MAX_RENDERED_BYTES, "LFM3 speech prompt exceeds its byte limit");
        const int count = continuation_tokens(engine, prompt);
        require(count + max_tokens + MEDIA_TAIL_POSITIONS < static_cast<int64_t>(llama_n_ctx(engine.context)),
                "LFM3 speech plus output exceeds context; shorten it and retry");
        check_generation(engine, generation);
        llama_memory_clear(llama_get_memory(engine.context), true);
        prepare_audio_helper(engine, prompt, 0, MTMD_HELPER_GEN_AUDIO_OUT_AUDIO, generation, false);
        engine.prompt_tokens = count;
        engine.prefill_ms = milliseconds(start);
        engine.finish_reason = "generating";
    } catch (...) { fail_media_generation(engine, generation); throw; }
}

void drain_pcm(Engine & engine, int64_t generation) {
    int32_t rate = 0;
    const char * data = nullptr;
    size_t length = 0;
    int64_t samples = 0;
    const int result = mtmd_helper_gen_audio_get_output(engine.audio_helper, &rate, &data, &length, &samples);
    check_generation(engine, generation);
    check(result == 0 && rate == engine.audio_sample_rate && samples >= 0 &&
            length % sizeof(float) == 0 && length / sizeof(float) == static_cast<size_t>(samples),
            "LFM3 speech codec returned invalid PCM");
    if (engine.request_kind != RequestKind::SPEECH) {
        check(samples == 0, "LFM3 text-only response unexpectedly generated audio");
        return;
    }
    const size_t maximum = static_cast<size_t>(rate) * MAX_AUDIO_SECONDS;
    require(engine.generated_pcm.size() <= maximum && static_cast<size_t>(samples) <= maximum - engine.generated_pcm.size(),
            "LFM3 speech exceeded its ten-second output limit");
    if (samples == 0) return;
    check(data != nullptr, "LFM3 speech codec returned no PCM data");
    const auto * pcm = reinterpret_cast<const float *>(data);
    for (size_t i = 0; i < static_cast<size_t>(samples); ++i) {
        check(std::isfinite(pcm[i]), "LFM3 speech codec returned non-finite samples");
        const float bounded = std::clamp(pcm[i], -1.0f, 1.0f);
        engine.generated_pcm.push_back(static_cast<int16_t>(std::lround(bounded * 32767.0f)));
    }
    engine.audio_samples_total = engine.generated_pcm.size();
}

void finish_codec(Engine & engine, int64_t generation) {
    if (engine.audio_helper == nullptr) return;
    check_generation(engine, generation);
    const int result = mtmd_helper_gen_audio_flush(engine.audio_helper);
    check_generation(engine, generation);
    check(result == 0, "LFM3 speech codec tail flush failed");
    drain_pcm(engine, generation);
    mtmd_helper_gen_audio_free(engine.audio_helper);
    engine.audio_helper = nullptr;
    std::vector<float>().swap(engine.hidden);
}

std::string wav_event(Engine & engine, int64_t generation) {
    check_generation(engine, generation);
    if (engine.wav_sent) return {};
    check(engine.finished && engine.finish_reason == "eog" && engine.audio_helper == nullptr && !engine.generated_pcm.empty(),
            "LFM3 generated no usable speech audio");
    const size_t samples = engine.generated_pcm.size();
    const uint32_t rate = static_cast<uint32_t>(engine.audio_sample_rate);
    check(rate > 0 && rate <= MAX_SAMPLE_RATE && samples <= static_cast<size_t>(rate) * MAX_AUDIO_SECONDS &&
            samples <= (MAX_WAV_BYTES - 44) / 2 && samples <= (UINT32_MAX - 36u) / 2,
            "LFM3 generated WAV exceeds its limits");
    const auto payload = static_cast<uint32_t>(samples * 2);
    std::string event;
    event.reserve(static_cast<size_t>(payload) + 45);
    event.push_back(static_cast<char>(EVENT_WAV));
    auto literal = [&](const char * value) { event.append(value, 4); };
    auto put16 = [&](uint16_t value) {
        event.push_back(static_cast<char>(value & 255));
        event.push_back(static_cast<char>((value >> 8) & 255));
    };
    auto put32 = [&](uint32_t value) {
        for (int i = 0; i < 4; ++i) event.push_back(static_cast<char>((value >> (8 * i)) & 255));
    };
    literal("RIFF"); put32(payload + 36); literal("WAVE");
    literal("fmt "); put32(16); put16(1); put16(1);
    put32(rate); put32(rate * 2); put16(2); put16(16);
    literal("data"); put32(payload);
    for (const auto sample : engine.generated_pcm) put16(static_cast<uint16_t>(sample));
    check(event.size() == static_cast<size_t>(payload) + 45 && event.size() <= MAX_WAV_BYTES + 1,
            "LFM3 generated WAV layout is invalid");
    check_generation(engine, generation);
    engine.wav_sent = true;
    std::vector<int16_t>().swap(engine.generated_pcm);
    return event;
}

std::string text_event(const std::string & text) {
    if (text.empty()) return {};
    return std::string(1, static_cast<char>(EVENT_TEXT)) + text;
}

std::string next_event(Engine & engine, int64_t generation) {
    check_generation(engine, generation);
    if (engine.request_kind == RequestKind::TEXT ||
            (engine.request_kind == RequestKind::IMAGE_TEXT && !engine.speech_capability)) {
        return text_event(next_piece(engine, generation));
    }
    while (!engine.finished) {
        check_generation(engine, generation);
        if (engine.media_steps >= engine.output_limit) {
            engine.finished = true; engine.finish_reason = "max_tokens";
            break;
        }
        if (static_cast<int64_t>(llama_memory_seq_pos_max(llama_get_memory(engine.context), 0)) +
                MEDIA_TAIL_POSITIONS >= llama_n_ctx(engine.context)) {
            engine.finished = true; engine.finish_reason = "context_limit";
            break;
        }
        check(engine.audio_helper != nullptr && !engine.hidden.empty(), "LFM3 media generation state is missing");
        const auto start = Clock::now();
        const bool is_text = mtmd_helper_gen_audio_next_is_text(engine.audio_helper);
        check(engine.request_kind != RequestKind::SPEECH || !is_text,
                "LFM3 standalone speech unexpectedly entered text mode");
        const auto reasoning_before = common_reasoning_budget_get_state(engine.reasoning_budget);
        llama_token sampled = LLAMA_TOKEN_NULL;
        if (is_text) sampled = llama_sampler_sample(engine.sampler, engine.context, -1);
        const float * next = nullptr;
        bool natural_stop = false;
        const int result = mtmd_helper_gen_audio_step_gen(engine.audio_helper, sampled,
                engine.hidden.data(), &next, &natural_stop);
        check_generation(engine, generation);
        check(result == 0, "LFM3 media generation failed");
        engine.decode_ms += milliseconds(start);
        ++engine.media_steps;
        std::string ready;
        if (is_text && !natural_stop) {
            const auto reasoning_after = common_reasoning_budget_get_state(engine.reasoning_budget);
            if (reasoning_before == REASONING_BUDGET_FORCING) ++engine.reasoning_forced_token_steps;
            if (reasoning_after == REASONING_BUDGET_DONE && reasoning_before != REASONING_BUDGET_DONE) {
                if (reasoning_before == REASONING_BUDGET_FORCING) ++engine.reasoning_forced_closes;
                else ++engine.reasoning_natural_closes;
            }
            if (reasoning_before == REASONING_BUDGET_DONE &&
                    (reasoning_after == REASONING_BUDGET_COUNTING || reasoning_after == REASONING_BUDGET_FORCING)) {
                ++engine.reasoning_blocks;
            }
            ++engine.generated_tokens;
            const std::string piece = token_piece(engine, sampled);
            check(engine.generated_bytes + piece.size() <= MAX_OUTPUT_BYTES, "LFM3 output byte limit exceeded");
            engine.generated_bytes += piece.size();
            engine.pending += piece;
            ready = take_visible(engine);
        }
        // The helper advanced the backbone itself. Decoding sampled again here
        // would corrupt positions and the codec's hidden-state feedback.
        if (next != nullptr) engine.hidden.assign(next, next + llama_model_n_embd(engine.model));
        drain_pcm(engine, generation);
        if (natural_stop) { engine.finished = true; engine.finish_reason = "eog"; }
        if (engine.finished) finish_codec(engine, generation);
        if (!ready.empty()) return text_event(ready);
        check(engine.finished || next != nullptr, "LFM3 media helper returned no continuing hidden state");
    }
    finish_codec(engine, generation);
    if (engine.request_kind == RequestKind::SPEECH) return wav_event(engine, generation);
    return text_event(take_visible(engine));
}

jbyteArray bytes(JNIEnv * env, const std::string & value) {
    if (value.empty()) return nullptr;
    auto result = env->NewByteArray(static_cast<jsize>(value.size()));
    if (result == nullptr) throw std::bad_alloc();
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte *>(value.data()));
    return result;
}
int64_t open_registered_text(const std::string & path, const std::string & profile_id, int context, int threads) {
        require(meow_local_text::known(profile_id), "Unknown registered local text profile");
        const auto & spec = bundle_spec(profile_id);
        require(context >= MIN_CONTEXT && context <= MAX_CONTEXT, "LFM3 context must be between 256 and 2048 tokens");
        require(threads >= 1 && threads <= 4, "LFM3 CPU thread count must be between 1 and 4");
        require_bundle_file(path, spec.model);
        require(!path.empty() && path[0] == '/' && path.find('\0') == std::string::npos &&
                path.size() >= 5 && path.compare(path.size() - 5, 5, ".gguf") == 0, "LFM3 requires an absolute GGUF path");
        struct stat status{};
        require(lstat(path.c_str(), &status) == 0 && S_ISREG(status.st_mode) && status.st_size > 0,
                "LFM3 requires an existing regular GGUF file, not a symlink");
        require_cpu_features();
        OpenReservation reservation;
        std::call_once(backend_once, [] { llama_backend_init(); });
        const auto start = Clock::now();
        auto engine = std::make_shared<Engine>();
        engine->bundle_id = profile_id;
        engine->private_reasoning = spec.private_reasoning;
        engine->requested_context = context;
        engine->threads = threads;
        auto model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0;
        model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
        engine->model = llama_model_load_from_file(path.c_str(), model_params);
        check(engine->model != nullptr, "LFM3 GGUF model loading failed");
        char architecture[32]{};
        check(llama_model_meta_val_str(engine->model, "general.architecture", architecture, sizeof(architecture)) ==
                static_cast<int>(std::strlen(spec.architecture)) && std::string(architecture) == spec.architecture,
                "The GGUF is not the registered local text architecture");
        if (!engine->private_reasoning) {
            const auto * vocab = llama_model_get_vocab(engine->model);
            const auto end = common_tokenize(vocab, "<|im_end|>", false, true);
            check(end.size() == 1 && llama_vocab_is_eog(vocab, end.front()) &&
                common_detokenize(vocab, end, true) == "<|im_end|>", "Qwen ChatML EOG token was not verified");
        }
        const char * model_template = llama_model_chat_template(engine->model, nullptr);
        check(model_template != nullptr && model_template[0] != '\0', "LFM3 GGUF has no model chat template");
        try { engine->templates = common_chat_templates_init(engine->model, ""); }
        catch (...) { throw Error(ErrorKind::STATE, "LFM3 model chat-template initialization failed"); }
        check(engine->templates != nullptr, "LFM3 model chat template is unavailable");
        auto context_params = llama_context_default_params();
        context_params.n_ctx = static_cast<uint32_t>(context);
        context_params.n_batch = PREFILL_BATCH;
        context_params.n_ubatch = PREFILL_BATCH;
        context_params.n_seq_max = 1;
        meow_lfm3::apply_output_policy(context_params, profile_id);
        context_params.n_threads = threads;
        context_params.n_threads_batch = threads;
        context_params.offload_kqv = false;
        context_params.op_offload = false;
        context_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
        context_params.abort_callback = abort_decode;
        context_params.abort_callback_data = engine.get();
        engine->context = llama_init_from_model(engine->model, context_params);
        check(engine->context != nullptr, "LFM3 CPU context initialization failed");
        check(llama_n_ctx(engine->context) <= MAX_CONTEXT, "LFM3 runtime exceeded the native context cap");
        engine->open_ms = milliseconds(start);
        return reservation.commit(engine);

}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeOpen(JNIEnv * env, jclass, jstring path_value, jint context, jint threads) {
    return jni_call<jlong>(env, 0, [&]() -> jlong {
        return open_registered_text(java_utf8(env, path_value, 4096), "lfm3-text-1_7b", context, threads);
    });
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeOpenTextProfile(JNIEnv * env, jclass,
        jstring path_value, jstring profile_value, jint context, jint threads) {
    return jni_call<jlong>(env, 0, [&]() -> jlong {
        return open_registered_text(java_utf8(env, path_value, 4096), java_utf8(env, profile_value, 64), context, threads);
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeBegin(JNIEnv * env, jclass, jlong handle, jstring messages, jint max_tokens, jlong generation) {
    jni_call<int>(env, 0, [&] {
        const std::string text = java_utf8(env, messages, MAX_JSON_BYTES);
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        check(engine->projector == nullptr, "Use a bounded media begin call for this LFM3 bundle");
        begin(*engine, text, max_tokens, generation);
        return 0;
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeNext(JNIEnv * env, jclass, jlong handle, jlong generation) {
    return jni_call<jbyteArray>(env, nullptr, [&] {
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        check_generation(*engine, generation);
        check(engine->request_kind == RequestKind::TEXT, "Use LFM3 event polling for media responses");
        try {
            const std::string piece = next_piece(*engine, generation);
            check_generation(*engine, generation);
            return bytes(env, piece);
        } catch (...) {
            engine->finished = true;
            engine->pending.clear();
            engine->finish_reason = engine->generation_state.load() == -generation ? "cancelled" : "error";
            throw;
        }
    });
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeOpenBundle(JNIEnv * env, jclass,
        jstring model, jstring projector, jstring bundle, jint context, jint threads) {
    return jni_call<jlong>(env, 0, [&]() -> jlong {
        const auto model_path = java_utf8(env, model, 4096);
        const auto projector_path = java_utf8(env, projector, 4096);
        const auto id = java_utf8(env, bundle, 80);
        return open_bundle(model_path, projector_path, id, context, threads);
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeBeginImage(JNIEnv * env, jclass,
        jlong handle, jbyteArray pixels, jint width, jint height, jstring prompt,
        jint max_tokens, jlong generation) {
    jni_call<int>(env, 0, [&] {
        require(pixels != nullptr && width >= 1 && width <= MAX_IMAGE_SIDE &&
                height >= 1 && height <= MAX_IMAGE_SIDE, "LFM3 image dimensions are out of bounds");
        const size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 3;
        require(static_cast<size_t>(env->GetArrayLength(pixels)) == expected,
                "LFM3 image requires exactly width times height times three RGB bytes");
        const auto messages = java_utf8(env, prompt, MAX_JSON_BYTES);
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        check(engine->image_capability && engine->projector != nullptr &&
                bundle_spec(engine->bundle_id).image, "This LFM3 bundle cannot accept images");
        const auto & spec = bundle_spec(engine->bundle_id);
        require(width <= spec.image_side && height <= spec.image_side &&
                (!engine->small_vision || (width == 256 && height == 256 && max_tokens <= 128)),
                "Image/output exceeds this model's bounded square QA profile");
        claim_media_generation(*engine, max_tokens, generation, RequestKind::IMAGE_TEXT);
        try {
            std::vector<uint8_t> rgb(expected);
            env->GetByteArrayRegion(pixels, 0, static_cast<jsize>(expected), reinterpret_cast<jbyte *>(rgb.data()));
            check(!env->ExceptionCheck(), "LFM3 RGB input copy failed");
            check_generation(*engine, generation);
            MediaBitmap bitmap(mtmd_bitmap_init(static_cast<uint32_t>(width), static_cast<uint32_t>(height),
                    rgb.data()), mtmd_bitmap_free);
            check(bitmap != nullptr, "LFM3 image bitmap allocation failed");
            check_generation(*engine, generation);
            begin_media(*engine, messages, bitmap.get(), max_tokens, generation, RequestKind::IMAGE_TEXT);
        } catch (...) { fail_media_generation(*engine, generation); throw; }
        return 0;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeBeginAudio(JNIEnv * env, jclass,
        jlong handle, jfloatArray samples, jint sample_rate, jstring prompt,
        jint max_tokens, jlong generation) {
    jni_call<int>(env, 0, [&] {
        require(samples != nullptr && sample_rate >= 1 && sample_rate <= MAX_SAMPLE_RATE,
                "LFM3 PCM input rate is out of bounds");
        const auto count = env->GetArrayLength(samples);
        require(count > 0 && static_cast<int64_t>(count) <= static_cast<int64_t>(sample_rate) * MAX_AUDIO_SECONDS,
                "LFM3 PCM input exceeds its ten-second limit");
        const auto messages = java_utf8(env, prompt, MAX_JSON_BYTES);
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        check(engine->audio_capability && engine->projector != nullptr &&
                bundle_spec(engine->bundle_id).audio, "This LFM3 bundle cannot accept audio");
        require(mtmd_get_audio_sample_rate(engine->projector) == sample_rate,
                "LFM3 PCM input rate must match the loaded bundle");
        claim_media_generation(*engine, max_tokens, generation, RequestKind::AUDIO_TEXT);
        try {
            std::vector<float> pcm(static_cast<size_t>(count));
            env->GetFloatArrayRegion(samples, 0, count, pcm.data());
            check(!env->ExceptionCheck(), "LFM3 PCM input copy failed");
            for (size_t i = 0; i < pcm.size(); ++i) {
                if ((i & 4095) == 0) check_generation(*engine, generation);
                require(std::isfinite(pcm[i]) && pcm[i] >= -1.0f && pcm[i] <= 1.0f,
                        "LFM3 PCM samples must be finite and between minus one and one");
            }
            MediaBitmap bitmap(mtmd_bitmap_init_from_audio(pcm.size(), pcm.data()), mtmd_bitmap_free);
            check(bitmap != nullptr, "LFM3 audio bitmap allocation failed");
            check_generation(*engine, generation);
            begin_media(*engine, messages, bitmap.get(), max_tokens, generation, RequestKind::AUDIO_TEXT);
        } catch (...) { fail_media_generation(*engine, generation); throw; }
        return 0;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeBeginSpeech(JNIEnv * env, jclass,
        jlong handle, jstring text, jint max_tokens, jlong generation) {
    jni_call<int>(env, 0, [&] {
        const auto spoken = java_utf8(env, text, MAX_SPEECH_TEXT_BYTES);
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        begin_speech(*engine, spoken, max_tokens, generation);
        return 0;
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeNextEvent(JNIEnv * env, jclass,
        jlong handle, jlong generation) {
    return jni_call<jbyteArray>(env, nullptr, [&]() -> jbyteArray {
        const auto engine = find_engine(handle);
        std::lock_guard<std::mutex> lock(engine->call_mutex);
        check_generation(*engine, generation);
        try {
            const auto event = next_event(*engine, generation);
            check_generation(*engine, generation);
            return bytes(env, event);
        } catch (...) { fail_media_generation(*engine, generation); throw; }
    });
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeCancel(JNIEnv * env, jclass, jlong handle, jlong generation) {
    return jni_call<jboolean>(env, JNI_FALSE, [&]() -> jboolean {
        if (generation <= 0) return JNI_FALSE;
        const auto engine = find_engine(handle, false);
        if (engine == nullptr || engine->closing.load()) return JNI_FALSE;
        // Record first, even when begin has not published this ID yet.
        // This is cancellation acceptance, not a close/release acknowledgement.
        const bool advanced = advance_cancellation_fence(engine->cancelled_through, generation);
        cancel_exact_generation(engine->generation_state, generation);
        if (advanced) cancelled_count.fetch_add(1);
        return JNI_TRUE;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeClose(JNIEnv * env, jclass, jlong handle) {
    jni_call<int>(env, 0, [&] {
        const auto engine = find_engine(handle, false);
        if (engine == nullptr) return 0; // A completed close is idempotent.
        engine->closing.store(true); // Abort an in-flight decode before waiting.
        {
            std::lock_guard<std::mutex> lock(engine->call_mutex);
            if (!engine->disposed) {
                engine->dispose();
                engine->finish_reason = "closed";
                closed_count.fetch_add(1);
            }
        }
        // Keep a closing handle discoverable until disposal completes so a
        // concurrent second close also waits, rather than falsely acknowledging.
        std::lock_guard<std::mutex> lock(registry_mutex);
        const auto found = registry.find(handle);
        if (found != registry.end() && found->second == engine) registry.erase(found);
        return 0;
    });
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_meowmba_core_agent_Lfm3Native_nativeDiagnostics(JNIEnv * env, jclass, jlong handle) {
    return jni_call<jstring>(env, nullptr, [&]() -> jstring {
        json report;
        {
            std::lock_guard<std::mutex> lock(registry_mutex);
            report = {{"runtime_commit", MEOW_LFM3_RUNTIME_COMMIT}, {"runtime_tag", "b11960"},
                      {"backend", "cpu"}, {"live_handles", registry.size()}, {"opening", opening},
                      {"opened", opened_count.load()}, {"closed", closed_count.load()},
                      {"cancel_requests", cancelled_count.load()}, {"bridge_worker_threads", 0},
                      {"maximum_context_tokens", MAX_CONTEXT}, {"maximum_output_tokens", MAX_OUTPUT_TOKENS}};
            report["media_api_version"] = 1;
            report["maximum_image_side"] = MAX_IMAGE_SIDE;
            report["maximum_audio_input_seconds"] = MAX_AUDIO_SECONDS;
            report["maximum_audio_output_seconds"] = MAX_AUDIO_SECONDS;
            report["video_supported"] = false;
            report["live_asr_supported"] = false;
        }
        const auto features = cpu_features();
        report["cpu_arch"] = MEOW_LFM3_CPU_ARCH;
        report["cpu_feature_guard_enabled"] = bool(MEOW_LFM3_REQUIRE_ARM_DOTPROD_I8MM);
        report["cpu_requirements_met"] = !MEOW_LFM3_REQUIRE_ARM_DOTPROD_I8MM || supports_tuned_cpu(features);
        report["cpu_features"] = cpu_feature_report(features);
        report["sampling_profile"] = SAMPLER_PROFILE;
        report["thinking_enabled"] = MODEL_THINKING_ENABLED;
        report["sampling_temperature"] = SAMPLER_TEMPERATURE;
        report["sampling_top_k"] = SAMPLER_TOP_K;
        report["sampling_top_p"] = SAMPLER_TOP_P;
        report["sampling_min_p"] = SAMPLER_MIN_P;
        report["sampling_min_keep"] = 0;
        report["sampling_repeat_penalty"] = SAMPLER_REPEAT_PENALTY;
        report["sampling_repeat_last_n"] = SAMPLER_REPEAT_LAST_N;
        report["sampling_frequency_penalty"] = 0.0;
        report["sampling_presence_penalty"] = 0.0;
        report["sampling_seed"] = SAMPLER_QA_SEED;
        report["sampling_fixed_qa_seed"] = true;
        if (handle != 0) {
            const auto engine = find_engine(handle);
            std::lock_guard<std::mutex> lock(engine->call_mutex);
            check(!engine->closing.load() && !engine->disposed, "LFM3 native handle is closing");
            report["context_tokens"] = llama_n_ctx(engine->context);
            report["cpu_threads"] = engine->threads;
            report["generation_state"] = engine->generation_state.load();
            report["cancelled_through"] = engine->cancelled_through.load();
            report["generation_id"] = engine->last_generation;
            report["finished"] = engine->finished;
            report["finish_reason"] = engine->finish_reason;
            report["prompt_tokens"] = engine->prompt_tokens;
            report["sampling_prompt_tokens_accepted"] = engine->sampler_prompt_tokens_accepted;
            int32_t suppressed_count = 0;
            llama_vocab_get_suppress_tokens(llama_model_get_vocab(engine->model), &suppressed_count);
            report["sampling_model_suppressed_tokens"] = suppressed_count;
            report["output_limit_tokens"] = engine->output_limit;
            report["reasoning_budget_per_block_tokens"] = engine->reasoning_block_limit;
            if (engine->reasoning_budget != nullptr) {
                report["reasoning_budget_state"] = static_cast<int>(common_reasoning_budget_get_state(engine->reasoning_budget));
            } else {
                report["reasoning_budget_state"] = nullptr; // Fresh open / formatting failure before sampler publication.
            }
            report["reasoning_forced_token_steps"] = engine->reasoning_forced_token_steps;
            report["reasoning_natural_closes"] = engine->reasoning_natural_closes;
            report["reasoning_forced_closes"] = engine->reasoning_forced_closes;
            report["reasoning_blocks"] = engine->reasoning_blocks;
            report["generated_tokens"] = engine->generated_tokens;
            report["generated_bytes"] = engine->generated_bytes;
            report["template_supports_thinking"] = engine->supports_thinking;
            report["reasoning_prefix_open"] = engine->prefix_has_open_think;
            report["thinking_prefix_verified_open"] = engine->supports_thinking && engine->prefix_has_open_think;
            report["open_ms"] = engine->open_ms;
            report["prefill_ms"] = engine->prefill_ms;
            report["decode_ms"] = engine->decode_ms;
            report["bundle_id"] = engine->bundle_id;
            report["thinking_policy"] = engine->private_reasoning ? "private_bounded" : "disabled";
            report["model_architecture"] = bundle_spec(engine->bundle_id).architecture;
            report["maximum_image_side"] = bundle_spec(engine->bundle_id).image_side;
            if (engine->small_vision) report["candidate_tested_status"] = "untested";
            if (!engine->private_reasoning) {
                report["sampling_profile"] = engine->bundle_id == "qwen2_5-0_5b-text" ? "qwen25_small_text_greedy" :
                    engine->small_vision ? "experimental_smol_vision_greedy" : "publisher_audio_omni_greedy";
                report["thinking_enabled"] = false;
                report["sampling_temperature"] = 0.0;
                report["sampling_top_k"] = 1;
                report["sampling_top_p"] = nullptr;
                report["sampling_min_p"] = nullptr;
                report["sampling_min_keep"] = nullptr;
                report["sampling_repeat_penalty"] = 1.0;
                report["sampling_repeat_last_n"] = 0;
                report["sampling_seed"] = nullptr;
                report["sampling_fixed_qa_seed"] = false;
                if (engine->audio_capability) report["speech_codec_sampling"] = "pinned_mtmd_model_defaults_seed1";
            }
            report["image_input"] = engine->image_capability;
            report["audio_input"] = engine->audio_capability;
            report["speech_output"] = engine->speech_capability;
            report["audio_input_sample_rate"] = engine->audio_capability ? mtmd_get_audio_sample_rate(engine->projector) : 0;
            report["audio_output_sample_rate"] = engine->audio_sample_rate;
            report["generated_audio_samples"] = engine->audio_samples_total;
            report["media_steps"] = engine->media_steps;
            report["request_kind"] = engine->request_kind == RequestKind::TEXT ? "text" :
                    engine->request_kind == RequestKind::IMAGE_TEXT ? "image_text" :
                    engine->request_kind == RequestKind::AUDIO_TEXT ? "audio_asr_text" : "speech";
        }
        const std::string ascii = report.dump(-1, ' ', true);
        return env->NewStringUTF(ascii.c_str());
    });
}
