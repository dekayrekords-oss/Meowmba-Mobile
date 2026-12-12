# Apple acceleration for Meow calls

On-device calls prewarm an Apple Foundation Models session during listening on supported iPhones running iOS 26 or newer. The first answer has a two-second generation deadline. If Apple Intelligence is unavailable or generation fails, the selected local model handles the turn. Typed chats and configured remote providers keep their existing routes. The system chooses the hardware for the Apple model. Neither this API nor a simulator result establishes Neural Engine utilization.

The small GGUF fallback requests Metal offload on the iPhone. The simulator sets GPU layers to zero. The device copy of llama.cpp links Metal and Accelerate.

The Qwen 4 runtime now builds Metal into the iPhone slice, including embedded kernels. The bridge requests three placement slots, covering the output and two upper blocks, with the existing CPU configuration as fallback. The conservative split limits device allocations for the large expert model. It is a starting point pending measurements. Qwen 4 GGUF does not go through Core ML.

If the existing Qwen 4 shards are installed, the app can start an additional offline explanation when the speech synthesizer signals that playback has started. This job uses the same reservation and memory and temperature checks as Flow. A new turn can cancel only its own voice job. Ask “tell me more” within a minute to use a finished explanation. No call installs weights or interrupts a Flow operation in progress. A new Flow draft cancels an active voice detail and waits for the worker to release that job.

## Verification

The unsigned arm64 iPhone app built successfully. [Inspection of the app](../validation/apple-call/device-product.txt) confirms it includes both Metal-enabled runtimes and links Foundation Models weakly for older operating systems. [Device framework checks](../validation/apple-call/backends.txt) include the platform, hash, linked frameworks, build flags and linked Metal backend functions. The separate simulator slice retains CPU fallback. A hardware measurement still needs a compatible iPhone, the model files and a physical audio test. Confirm actual CPU, GPU and Neural Engine utilization with Instruments before quoting any accelerator-specific speedup.

Apple references for the [on-device model](https://developer.apple.com/documentation/FoundationModels/generating-content-and-performing-tasks-with-foundation-models) and [prewarming a session](https://developer.apple.com/documentation/foundationmodels/languagemodelsession/prewarm%28promptprefix%3A%29).
