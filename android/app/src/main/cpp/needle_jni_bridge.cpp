#include <jni.h>
#include <string>
#include <vector>
#include <mutex>
#include <cstring>
#include "needle/needle.h"

extern "C" {
int needle_load(const unsigned char* cact, unsigned long long n);
int needle_init(const char* system_prompt, const char* tools_json, const char* tool_index_path);
int needle_models(void);
}

static std::mutex g_needle_mutex;
// needle_load retains the input pointer. One immutable, verified blob per kind
// survives the process lifetime, including a failed load that might retain it.
static std::vector<unsigned char> g_text_model_bytes;
static std::vector<unsigned char> g_speech_model_bytes;
static bool g_poisoned = false;
static constexpr int kOutputCapacity = 1024 * 1024;
static jint load_model(JNIEnv* env, jbyteArray bytes, bool speech);

extern "C" JNIEXPORT jint JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_loadChecked(
    JNIEnv* env, jobject, jbyteArray bytes) {
    return load_model(env, bytes, false);
}

static jint load_model(JNIEnv* env, jbyteArray bytes, bool speech) {
    if (bytes == nullptr) return -1;
    const jsize size = env->GetArrayLength(bytes);
    if (size <= 0) return -1;
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (g_poisoned) return -3;
    std::vector<unsigned char> retained(static_cast<size_t>(size));
    jbyte* data = env->GetByteArrayElements(bytes, nullptr);
    if (!data) return -1;
    std::memcpy(retained.data(), data, static_cast<size_t>(size));
    env->ReleaseByteArrayElements(bytes, data, JNI_ABORT);
    auto& slot = speech ? g_speech_model_bytes : g_text_model_bytes;
    if (!slot.empty()) {
        if (slot == retained) return 0;
        return -2;
    }
    slot = std::move(retained);
    const int result = needle_load(slot.data(), static_cast<unsigned long long>(size));
    if (result < 0 || !(needle_models() & (speech ? 2 : 1))) {
        g_poisoned = true;
        return result < 0 ? result : -1;
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_loadSpeechChecked(
    JNIEnv* env, jobject, jbyteArray bytes) {
    return load_model(env, bytes, true);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_initialize(
    JNIEnv* env, jobject, jstring system, jstring tools) {
    if (!system || !tools) return -1;
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (g_poisoned) return -3;
    const char* system_chars = env->GetStringUTFChars(system, nullptr);
    const char* tools_chars = env->GetStringUTFChars(tools, nullptr);
    if (!system_chars || !tools_chars) {
        if (system_chars) env->ReleaseStringUTFChars(system, system_chars);
        if (tools_chars) env->ReleaseStringUTFChars(tools, tools_chars);
        return -1;
    }
    const int result = needle_init(system_chars, tools_chars, nullptr);
    env->ReleaseStringUTFChars(system, system_chars);
    env->ReleaseStringUTFChars(tools, tools_chars);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_complete(
    JNIEnv* env, jobject, jstring input, jint max_tokens) {
    if (!input || max_tokens <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (g_poisoned) return nullptr;
    const char* input_chars = env->GetStringUTFChars(input, nullptr);
    if (!input_chars) return nullptr;
    std::vector<char> output(kOutputCapacity, '\0');
    const int result = needle_complete(input_chars, nullptr, 0, max_tokens, output.data(), output.size());
    env->ReleaseStringUTFChars(input, input_chars);
    if (result < 0 || output.back() != '\0') return nullptr;
    return env->NewStringUTF(output.data());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_transcribe(
    JNIEnv* env, jobject, jfloatArray pcm, jstring language, jstring keywords) {
    if (!pcm) return nullptr;
    const jsize samples = env->GetArrayLength(pcm);
    if (samples <= 0 || samples > 480000) return nullptr;
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (g_poisoned) return nullptr;
    jfloat* data = env->GetFloatArrayElements(pcm, nullptr);
    if (!data) return nullptr;
    const char* lang = language ? env->GetStringUTFChars(language, nullptr) : nullptr;
    const char* keys = keywords ? env->GetStringUTFChars(keywords, nullptr) : nullptr;
    std::vector<char> output(kOutputCapacity, '\0');
    const int result = needle_transcribe(data, samples, lang, keys, 0, output.data(), output.size());
    if (language && lang) env->ReleaseStringUTFChars(language, lang);
    if (keywords && keys) env->ReleaseStringUTFChars(keywords, keys);
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
    if (result < 0 || output.back() != '\0') return nullptr;
    return env->NewStringUTF(output.data());
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_meowmba_core_agent_runtime_NeedleJniNative_reset(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (g_poisoned) return;
    needle_reset();
}
