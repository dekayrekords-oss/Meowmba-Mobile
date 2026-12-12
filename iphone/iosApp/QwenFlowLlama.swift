import CryptoKit
import Foundation
import MeowQwenRuntime
import SharedKit
import UIKit
import os

/// Verified offline Qwen 4. A queued voice detail never preempts a Flow operation.
final class QwenFlowLlama: NSObject, OfflineFlowDraftDriver {
    private struct Shard {
        let part: String
        let bytes: Int64
        let sha256: String
        var name: String { "Qwen4-35B-A3B-Q4_K_M-\(part)-of-00003.gguf" }
        var url: URL {
            URL(string: "https://huggingface.co/ggml-org/Qwen4-35B-A3B-GGUF/resolve/" +
                "d41263c4956a3c8eaec6b6f3b7139b0f82fb7f2e/" + name)!
        }
    }

    private static let shards = [
        Shard(part: "00001", bytes: 10_948_032, sha256: "3541f3a49fa532033534566924d059f408365636fb0bb7e43743e3a1868e972c"),
        Shard(part: "00002", bytes: 27_989_660_224, sha256: "5adee87dac6970b651dae0221d822f8ffbe99f3dbd49b9f654c750ae091a0634"),
        Shard(part: "00003", bytes: 4_897_230_240, sha256: "70d8ede707bb6c36bdd91c3d728b76378e61a991177cdcc7b65bee70dde5f5e7"),
    ]
    private static let totalBytes = shards.reduce(Int64(0)) { $0 + $1.bytes }
    private let fileManager = FileManager.default
    private let folder = URL.applicationSupportDirectory.appending(path: "FlowQwen4-Q4-K-M-v1", directoryHint: .isDirectory)
    private let worker = DispatchQueue(label: "meow.flow.qwen4", qos: .userInitiated)
    private let lock = NSLock()
    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        config.timeoutIntervalForResource = 12 * 60 * 60
        return URLSession(configuration: config)
    }()

    private enum Activity { case download, draft, remove }
    private var activity: Activity?
    private var stopReason: String?
    private var task: URLSessionDownloadTask?
    private var progressWatch: NSKeyValueObservation?
    private var nativeJob: OpaquePointer?
    private var draftID: UUID?
    private var voiceID: UUID?

    override init() {
        super.init()
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(pauseDraft), name: UIApplication.didEnterBackgroundNotification, object: nil)
        center.addObserver(self, selector: #selector(lowMemory), name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        center.addObserver(self, selector: #selector(temperatureChanged), name: ProcessInfo.thermalStateDidChangeNotification, object: nil)
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        session.invalidateAndCancel()
    }

    private func path(for shard: Shard) -> URL { folder.appending(path: shard.name) }
    private func receipt(for shard: Shard) -> URL { path(for: shard).appendingPathExtension("verified") }

    private func verified(_ shard: Shard) -> Bool {
        let values = try? path(for: shard).resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        return values?.isRegularFile == true && values?.fileSize.map(Int64.init) == shard.bytes &&
            (try? String(contentsOf: receipt(for: shard), encoding: .utf8)) == shard.sha256
    }

    func isInstalled() -> Bool { Self.shards.allSatisfy(verified) }
    func hasDownloadedFiles() -> Bool { Self.shards.contains { fileManager.fileExists(atPath: path(for: $0).path) } }

    private func begin(_ type: Activity, onError: @escaping (String) -> Void) -> Bool {
        let reserved = lock.withLock {
            guard activity == nil else { return false }
            activity = type
            stopReason = nil
            return true
        }
        if !reserved { DispatchQueue.main.async { onError("A Qwen 4 operation is already open.") } }
        return reserved
    }

    private func finish(error: String? = nil, onComplete: @escaping () -> Void, onError: @escaping (String) -> Void) {
        let finalError = lock.withLock {
            let result = stopReason ?? error
            task = nil
            progressWatch = nil
            draftID = nil
            voiceID = nil
            activity = nil
            stopReason = nil
            return result
        }
        DispatchQueue.main.async {
            if let finalError { onError(finalError) } else { onComplete() }
        }
    }

    private func checkCancelled() throws {
        if let reason = lock.withLock({ stopReason }) { throw Failure(message: reason) }
    }

    func cancel() {
        let pending = lock.withLock {
            guard activity == .download || activity == .draft else { return nil as URLSessionDownloadTask? }
            stopReason = "Stopped."
            if let nativeJob { meow_qwen_job_cancel(nativeJob) }
            return task
        }
        pending?.cancel()
    }

    private func stopDraft(_ reason: String, id: UUID? = nil) {
        lock.withLock {
            guard activity == .draft, id == nil || id == draftID, stopReason == nil else { return }
            stopReason = reason
            if let nativeJob { meow_qwen_job_cancel(nativeJob) }
        }
    }

    @objc private func pauseDraft() { stopDraft("Draft stopped when Meow went into the background.") }
    @objc private func lowMemory() { stopDraft("The iPhone is low on memory. Close other apps and try again.") }
    @objc private func temperatureChanged() {
        if Self.isWarm { stopDraft("The iPhone is warm. Let it cool before drafting again.") }
    }
    private static var isWarm: Bool {
        let state = ProcessInfo.processInfo.thermalState
        return state == .serious || state == .critical
    }

    func install(onProgress: @escaping (KotlinFloat) -> Void,
                 onComplete: @escaping () -> Void, onError: @escaping (String) -> Void) {
        guard begin(.download, onError: onError) else { return }
        worker.async { [self] in
            do {
                try fileManager.createDirectory(at: folder, withIntermediateDirectories: true)
                var directory = folder
                var values = URLResourceValues()
                values.isExcludedFromBackup = true
                try directory.setResourceValues(values)
                let needed = Self.shards.filter { !verified($0) }.reduce(Int64(0)) { $0 + $1.bytes }
                let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
                    .volumeAvailableCapacityForImportantUsage
                if let free, needed > 0, free < needed + 256 * 1024 * 1024 {
                    throw Failure(message: "Free more iPhone storage before downloading Qwen 4.")
                }
                downloadNext(onProgress: onProgress, onComplete: onComplete, onError: onError)
            } catch { finish(error: error.localizedDescription, onComplete: onComplete, onError: onError) }
        }
    }

    private func downloadNext(onProgress: @escaping (KotlinFloat) -> Void,
                              onComplete: @escaping () -> Void, onError: @escaping (String) -> Void) {
        let missing = Self.shards.filter { !verified($0) }
        guard let shard = missing.first else { finish(onComplete: onComplete, onError: onError); return }
        let completeBytes = Self.totalBytes - missing.reduce(Int64(0)) { $0 + $1.bytes }
        let transfer = session.downloadTask(with: shard.url) { [self] temporary, response, error in
            do {
                try checkCancelled()
                if let error { throw error }
                guard let temporary, (response as? HTTPURLResponse)?.statusCode == 200 else {
                    throw Failure(message: "Qwen 4 download failed. Try again on Wi-Fi.")
                }
                try verifyAndStore(shard, temporary: temporary)
                worker.async {
                    self.downloadNext(onProgress: onProgress, onComplete: onComplete, onError: onError)
                }
            } catch { finish(error: error.localizedDescription, onComplete: onComplete, onError: onError) }
        }
        lock.withLock {
            task = transfer
            progressWatch = transfer.progress.observe(\.fractionCompleted) { progress, _ in
                let fraction = (Double(completeBytes) + progress.fractionCompleted * Double(shard.bytes)) /
                    Double(Self.totalBytes)
                DispatchQueue.main.async { onProgress(KotlinFloat(float: Float(fraction))) }
            }
            if stopReason != nil { transfer.cancel() }
            else { transfer.resume() }
        }
    }

    private func verifyAndStore(_ shard: Shard, temporary: URL) throws {
        let size = try temporary.resourceValues(forKeys: [.fileSizeKey]).fileSize
        guard size.map(Int64.init) == shard.bytes else { throw Failure(message: "A Qwen 4 download was incomplete.") }
        let file = try FileHandle(forReadingFrom: temporary)
        defer { try? file.close() }
        var hash = SHA256()
        while let bytes = try file.read(upToCount: 1_048_576), !bytes.isEmpty {
            try checkCancelled()
            hash.update(data: bytes)
        }
        let digest = hash.finalize().map { String(format: "%02x", $0) }.joined()
        guard digest == shard.sha256 else { throw Failure(message: "A Qwen 4 download failed its integrity check.") }
        try checkCancelled()
        let target = path(for: shard)
        if fileManager.fileExists(atPath: target.path) {
            _ = try fileManager.replaceItemAt(target, withItemAt: temporary)
        } else {
            try fileManager.moveItem(at: temporary, to: target)
        }
        try digest.write(to: receipt(for: shard), atomically: true, encoding: .utf8)
    }

    func remove(onComplete: @escaping () -> Void, onError: @escaping (String) -> Void) {
        guard begin(.remove, onError: onError) else { return }
        worker.async { [self] in
            do {
                if fileManager.fileExists(atPath: folder.path) { try fileManager.removeItem(at: folder) }
                finish(onComplete: onComplete, onError: onError)
            } catch { finish(error: error.localizedDescription, onComplete: onComplete, onError: onError) }
        }
    }

    func generate(prompt: String, onComplete: @escaping (String) -> Void, onError: @escaping (String) -> Void) {
        // A user-initiated Flow draft has priority over expendable call detail.
        if let voice = lock.withLock({ voiceID }) {
            stopDraft("Yielding to Flow.", id: voice)
            worker.async { [self] in
                // The serial worker has now released the old native job.
                DispatchQueue.main.async { [self] in
                    generateDraft(prompt: prompt, id: UUID(), timeout: 180,
                                  onComplete: onComplete, onError: onError)
                }
            }
            return
        }
        generateDraft(prompt: prompt, id: UUID(), timeout: 180, onComplete: onComplete, onError: onError)
    }

    func cancelVoice(id: UUID) { stopDraft("Call ended.", id: id) }

    func generateDraft(prompt: String, id: UUID, timeout: Double, voice: Bool = false, onComplete: @escaping (String) -> Void,
                       onError: @escaping (String) -> Void) {
        guard begin(.draft, onError: onError) else { return }
        lock.withLock { draftID = id; voiceID = voice ? id : nil }
        let deadline = DispatchWorkItem { [weak self] in self?.stopDraft("The Qwen 4 draft timed out.", id: id) }
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + timeout, execute: deadline)
        worker.async { [self] in
            defer { deadline.cancel() }
            let result = NativeAnswer()
            do { try run(prompt: prompt, result: result) }
            catch { result.error = error.localizedDescription }
            let error = result.error?.replacingOccurrences(of: folder.path, with: "the model folder")
            finish(error: error, onComplete: { onComplete(result.text) }, onError: onError)
        }
    }

    private func run(prompt: String, result: NativeAnswer) throws {
        try checkCancelled()
        guard isInstalled() else { throw Failure(message: "Download Qwen 4 before drafting.") }
        guard !Self.isWarm else { throw Failure(message: "The iPhone is warm. Let it cool before drafting.") }
#if !targetEnvironment(simulator)
        guard os_proc_available_memory() >= 768 * 1024 * 1024 else {
            throw Failure(message: "Qwen 4 needs more app memory right now. Close other apps and try again.")
        }
#endif
        guard let job = meow_qwen_job_create() else { throw Failure(message: "Unable to start an offline draft.") }
        lock.withLock {
            nativeJob = job
            if stopReason != nil { meow_qwen_job_cancel(job) }
        }
        defer {
            lock.withLock { nativeJob = nil }
            meow_qwen_job_destroy(job)
        }
        let context = Unmanaged.passUnretained(result).toOpaque()
        meow_qwen_generate(job, path(for: Self.shards[0]).path, prompt,
                           Int32(min(ProcessInfo.processInfo.activeProcessorCount, 4)), context, { context, text in
            guard let context, let text else { return }
            Unmanaged<NativeAnswer>.fromOpaque(context).takeUnretainedValue().text = String(cString: text)
        }, { context, text in
            guard let context, let text else { return }
            Unmanaged<NativeAnswer>.fromOpaque(context).takeUnretainedValue().error = String(cString: text)
        })
    }

    private final class NativeAnswer {
        var text = ""
        var error: String?
    }

    private struct Failure: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }
}
