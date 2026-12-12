#include "MeowQwenRuntime.h"
#include "bmoe/session.h"

#include <algorithm>
#include <atomic>
#include <exception>
#include <new>

struct meow_qwen_job {
    std::atomic<bool> stopped{false};
};

meow_qwen_job *meow_qwen_job_create() {
    return new (std::nothrow) meow_qwen_job();
}

void meow_qwen_job_cancel(meow_qwen_job *job) {
    job->stopped.store(true);
}

void meow_qwen_job_destroy(meow_qwen_job *job) {
    delete job;
}

void meow_qwen_generate(meow_qwen_job *job, const char *model_path, const char *prompt,
                        int threads, void *context, meow_qwen_text on_answer,
                        meow_qwen_text on_error) {
    const auto cancelled = [&] { return job->stopped.load(); };
    try {
        if (cancelled()) {
            on_error(context, "Draft stopped.");
            return;
        }

        bmoe::SessionConfig config;
        config.model_path = model_path;
        config.n_threads = std::clamp(threads, 1, 4);
        config.n_ctx = 1536;
        config.n_batch = 256;
        config.n_ubatch = 128;
        config.ctx_checkpoints = 0;
        config.moe.enabled = true;
        config.moe.cache_mb = 0;
        config.moe.dense_weights = bmoe::DenseWeightsMode::Mmap;

        config.device_use = bmoe::DeviceUse::CpuOnly;
#if MEOW_QWEN_METAL
        // Keep routed experts file-backed. Only the output and two upper
        // blocks go to Metal. The engine retries on CPU if placement fails.
        config.fallback = std::make_shared<const bmoe::SessionConfig>(config);
        config.device_use = bmoe::DeviceUse::Auto;
        config.n_gpu_layers = 3;
#endif
        std::string error;
        const auto session = bmoe::Session::open(config, error);
        if (cancelled()) {
            on_error(context, "Draft stopped.");
            return;
        }
        if (!session) {
            on_error(context, error.empty() ? "Qwen 4 could not open the verified model." : error.c_str());
            return;
        }

        bmoe::GenerateRequest request;
        request.prompt = prompt;
        request.n_predict = 160;
        request.render_text = false;
        request.stop = &job->stopped;
        const auto result = session->generate(request);
        if (cancelled() || result.cancelled) {
            on_error(context, "Draft stopped.");
        } else if (!result.ok) {
            on_error(context, result.error.c_str());
        } else {
            on_answer(context, result.generated_text.c_str());
        }
    } catch (const std::exception &error) {
        on_error(context, error.what());
    } catch (...) {
        on_error(context, "The offline model could not finish the draft.");
    }
}
