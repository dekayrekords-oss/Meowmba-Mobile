#ifndef MEOW_QWEN_RUNTIME_H
#define MEOW_QWEN_RUNTIME_H

#ifdef __cplusplus
extern "C" {
#endif

typedef struct meow_qwen_job meow_qwen_job;
typedef void (*meow_qwen_text)(void *context, const char *text);

meow_qwen_job *meow_qwen_job_create(void);
void meow_qwen_job_cancel(meow_qwen_job *job);
void meow_qwen_job_destroy(meow_qwen_job *job);

// Runs on the caller's worker queue. Text is valid only during the callback.
// Cancellation may be requested on another thread. Destroy only after this call returns.
void meow_qwen_generate(meow_qwen_job *job, const char *model_path, const char *prompt,
                        int threads, void *context, meow_qwen_text on_answer,
                        meow_qwen_text on_error);

#ifdef __cplusplus
}
#endif
#endif
