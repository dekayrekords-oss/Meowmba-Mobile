import AVFoundation
import MediaPlayer
import MapKit
import Network
import Security
import CryptoKit
import CoreLocation
import EventKit
import Foundation
import PDFKit
import PhotosUI
import SharedKit
import Speech
import UIKit
import UniformTypeIdentifiers
import Vision
import VisionKit
#if canImport(FoundationModels)
import FoundationModels
#endif

/// Registers the native capabilities the shared Kotlin code asks for through `PlatformDrivers`.
enum NativeDrivers {
    static func install() {
        let drivers = PlatformDrivers.shared
        drivers.speechIn = SpeechInput()
        drivers.speechOut = SpeechOutput()
        drivers.face = FaceTracking()
        drivers.share = ShareSheet()
        drivers.photos = PhotoPicker()
        drivers.location = Location()
        drivers.attach = AttachmentPicker()
        drivers.apps = AppLauncher()
        drivers.calendar = CalendarAccess()
        drivers.status = DeviceStatus()
        drivers.scanner = CodeScanner()
        drivers.music = AppleMusic()
        drivers.places = NearbyStores()
        drivers.clipboard = Clipboard()
        Cozmo.shared.udp = { UdpLink() }
        DesktopBridge.shared.http = PinnedHttp()
        DesktopBridge.shared.secrets = KeychainStore()
        DesktopBridge.shared.refresh()
        Terminal.shared.driver = SshTerminal()
#if DEBUG
        // Tooling only: a seeded test key moves into the Keychain and the file is deleted.
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("meowmba")
        let seed = docs.appendingPathComponent("debug_ssh_seed")
        if let text = try? String(contentsOf: seed, encoding: .utf8), let split = text.firstIndex(of: "\n") {
            KeychainStore().writeSecret(key: "ssh_" + String(text[..<split]), value: String(text[text.index(after: split)...]))
            try? FileManager.default.removeItem(at: seed)
        }
        DemoHooks.shared.enabled = true
#endif
        Needle.shared.driver = NeedleRuntime()
    }

    /// Kotlin callbacks update shared state; delivering them on the main queue keeps ordering simple.
    static func main(_ work: @escaping () -> Void) {
        if Thread.isMainThread { work() } else { DispatchQueue.main.async(execute: work) }
    }

    static func topController() -> UIViewController? {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive } ?? UIApplication.shared.connectedScenes.first as? UIWindowScene
        var top = scene?.windows.first { $0.isKeyWindow }?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}

// MARK: - Speech to text

/// Tap-to-talk dictation: Apple's recognizer, on-device when the locale supports it. Capture ends by
/// itself after a short silence (or when `stop()` is called), then one final transcript is delivered.
final class SpeechInput: NSObject, SpeechInputDriver {
    private let engine = AVAudioEngine()
    private var recognizer: SFSpeechRecognizer? = SFSpeechRecognizer(locale: Locale.current) ?? SFSpeechRecognizer(locale: Locale(identifier: "en-US"))
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private var silence: Timer?
    private var latest = ""
    private var finished = true
    private var onFinal: ((String) -> Void)?

    func requestPermission(onResult: @escaping (KotlinBoolean, String?) -> Void) {
        SFSpeechRecognizer.requestAuthorization { status in
            guard status == .authorized else {
                NativeDrivers.main { onResult(KotlinBoolean(value: false),
                    "Speech recognition is off for Meowmba. Turn it on in Settings › Privacy & Security › Speech Recognition.") }
                return
            }
            let reply: (Bool) -> Void = { granted in
                NativeDrivers.main {
                    onResult(KotlinBoolean(value: granted), granted ? nil :
                        "Microphone access is off for Meowmba. Turn it on in Settings › Privacy & Security › Microphone.")
                }
            }
            if #available(iOS 17.0, *) { AVAudioApplication.requestRecordPermission(completionHandler: reply) }
            else { AVAudioSession.sharedInstance().requestRecordPermission(reply) }
        }
    }

    func start(onPartial: @escaping (String) -> Void, onFinal: @escaping (String) -> Void, onError: @escaping (String) -> Void) {
        NativeDrivers.main { [self] in
            teardown()
            guard let recognizer, recognizer.isAvailable else {
                onError("Speech recognition isn't available right now. Check your connection or language settings."); return
            }
            do {
                let session = AVAudioSession.sharedInstance()
                try session.setCategory(.playAndRecord, mode: .measurement, options: [.duckOthers, .defaultToSpeaker, .allowBluetoothHFP])
                try session.setActive(true, options: .notifyOthersOnDeactivation)
                let request = SFSpeechAudioBufferRecognitionRequest()
                request.shouldReportPartialResults = true
                if recognizer.supportsOnDeviceRecognition { request.requiresOnDeviceRecognition = true }
                request.addsPunctuation = true
                self.request = request
                let input = engine.inputNode
                let format = input.outputFormat(forBus: 0)
                guard format.sampleRate > 0, format.channelCount > 0 else {
                    onError("No microphone is available."); return
                }
                input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in request.append(buffer) }
                engine.prepare()
                try engine.start()
                latest = ""; finished = false; self.onFinal = onFinal
                task = recognizer.recognitionTask(with: request) { [weak self] result, error in
                    NativeDrivers.main {
                        guard let self, !self.finished else { return }
                        if let result {
                            self.latest = result.bestTranscription.formattedString
                            onPartial(self.latest)
                            self.armSilenceTimer()
                            if result.isFinal { self.finish() }
                        } else if error != nil {
                            // "No speech detected" and cancellations end quietly with whatever was heard.
                            self.finish()
                        }
                    }
                }
                armSilenceTimer(initial: true)
            } catch {
                teardown()
                onError("The microphone couldn't start: \(error.localizedDescription)")
            }
        }
    }

    func stop() { NativeDrivers.main { [self] in request?.endAudio(); finish() } }

    private func armSilenceTimer(initial: Bool = false) {
        silence?.invalidate()
        let words = latest.lowercased().split { !$0.isLetter && !$0.isNumber }.map(String.init)
        let openers = ["why", "what", "who", "how", "when", "where", "does", "is", "are", "can"]
        let unfinished = ["a", "an", "the", "to", "and", "or", "because", "if", "about", "of", "with", "you", "me"]
        let complete = words.count >= 4 && openers.contains(words.first ?? "") && !unfinished.contains(words.last ?? "")
        silence = Timer.scheduledTimer(withTimeInterval: initial ? 6 : (complete ? 0.55 : 1.4), repeats: false) { [weak self] _ in
            self?.request?.endAudio(); self?.finish()
        }
    }

    private func finish() {
        guard !finished else { return }
        finished = true
        let heard = latest
        let deliver = onFinal
        onFinal = nil
        teardown()
        deliver?(heard)
    }

    private func teardown() {
        silence?.invalidate(); silence = nil
        if engine.isRunning { engine.stop() }
        engine.inputNode.removeTap(onBus: 0)
        task?.cancel(); task = nil
        request = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}

// MARK: - Spoken replies

final class SpeechOutput: NSObject, SpeechOutputDriver, AVSpeechSynthesizerDelegate {
    private let synth = AVSpeechSynthesizer()
    private var done: (() -> Void)?
    private var current: AVSpeechUtterance?
    private var started = false
    private var afterStart: (() -> Void)?

    func onceSpeaking(_ work: @escaping () -> Void) {
        guard current != nil else { return }
        if started { work() } else { afterStart = work }
    }

    override init() {
        super.init()
        synth.delegate = self
    }

    /// The best installed voice for the user's language: premium, then enhanced, then default.
    private lazy var voice: AVSpeechSynthesisVoice? = {
        let language = AVSpeechSynthesisVoice.currentLanguageCode()
        let voices = AVSpeechSynthesisVoice.speechVoices().filter { $0.language == language }
        return voices.first { $0.quality == .premium } ?? voices.first { $0.quality == .enhanced }
            ?? AVSpeechSynthesisVoice(language: language)
    }()

    func speak(text: String, onDone: @escaping () -> Void) {
        NativeDrivers.main { [self] in
            if synth.isSpeaking { synth.stopSpeaking(at: .immediate) }
            let previous = done; done = nil; previous?()
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
            try? AVAudioSession.sharedInstance().setActive(true)
            let utterance = AVSpeechUtterance(string: text)
            utterance.voice = voice
            utterance.rate = AVSpeechUtteranceDefaultSpeechRate
            started = false
            afterStart = nil
            current = utterance
            done = onDone
            synth.speak(utterance)
        }
    }

    func stop() {
        NativeDrivers.main { [self] in
            if synth.isSpeaking { synth.stopSpeaking(at: .immediate) }
        }
    }

    private func complete(_ utterance: AVSpeechUtterance) {
        guard current === utterance else { return }
        current = nil
        afterStart = nil
        let callback = done; done = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        callback?()
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didStart utterance: AVSpeechUtterance) {
        NativeDrivers.main { [self] in
            guard current === utterance else { return }
            started = true
            let work = afterStart
            afterStart = nil
            work?()
        }
    }
    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) { NativeDrivers.main { self.complete(utterance) } }
    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) { NativeDrivers.main { self.complete(utterance) } }
}

// MARK: - Face tracking (avatar attention)

/// Front camera → Vision face rectangles, a few times a second. Only the face's center is used;
/// frames are never stored, shown or sent anywhere.
final class FaceTracking: NSObject, FaceTrackingDriver, AVCaptureVideoDataOutputSampleBufferDelegate {
    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "meow.face.tracking", qos: .userInitiated)
    private var sink: FaceSink?
    private var configured = false
    private var frame = 0
    private var lastSeen = Date.distantPast

    func requestPermission(onResult: @escaping (KotlinBoolean, String?) -> Void) {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: onResult(KotlinBoolean(value: true), nil)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                NativeDrivers.main { onResult(KotlinBoolean(value: granted), granted ? nil : "Camera not allowed") }
            }
        default: onResult(KotlinBoolean(value: false), "Camera not allowed")
        }
    }

    func start(sink: FaceSink) {
        self.sink = sink
        queue.async { [self] in
            if !configured {
                guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front),
                      let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
                    NativeDrivers.main { sink.onStatus(label: "Tracking unavailable") }; return
                }
                session.beginConfiguration()
                session.sessionPreset = .low
                session.addInput(input)
                let output = AVCaptureVideoDataOutput()
                output.alwaysDiscardsLateVideoFrames = true
                output.setSampleBufferDelegate(self, queue: queue)
                if session.canAddOutput(output) { session.addOutput(output) }
                session.commitConfiguration()
                configured = true
            }
            if !session.isRunning { session.startRunning() }
            NativeDrivers.main { sink.onStatus(label: "Looking for you") }
        }
    }

    func stop() {
        sink = nil
        queue.async { [self] in if session.isRunning { session.stopRunning() } }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        frame += 1
        guard frame % 3 == 0, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer), let sink else { return }
        let request = VNDetectFaceRectanglesRequest()
        // Portrait phone, front camera: the sensor image is rotated; .leftMirrored maps it upright and mirrored.
        try? VNImageRequestHandler(cvPixelBuffer: pixels, orientation: .leftMirrored).perform([request])
        if let face = (request.results ?? []).max(by: { $0.boundingBox.width < $1.boundingBox.width }) {
            lastSeen = Date()
            // Vision's origin is bottom-left; the shared code expects top-left.
            let x = Float(face.boundingBox.midX), y = Float(1 - face.boundingBox.midY)
            NativeDrivers.main { sink.onFace(x: x, y: y) }
        } else if Date().timeIntervalSince(lastSeen) > 1.2 {
            NativeDrivers.main { sink.onNoFace() }
        }
    }
}

// MARK: - Share sheet

final class ShareSheet: NSObject, ShareDriver {
    func shareText(text: String, subject: String) {
        NativeDrivers.main {
            guard let top = NativeDrivers.topController() else { return }
            let sheet = UIActivityViewController(activityItems: [text], applicationActivities: nil)
            sheet.setValue(subject, forKey: "subject")
            sheet.popoverPresentationController?.sourceView = top.view
            sheet.popoverPresentationController?.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.midY, width: 1, height: 1)
            top.present(sheet, animated: true)
        }
    }
}

// MARK: - Photo picker (backgrounds)

/// PHPicker needs no photo-library permission: only the picture the person chooses is shared.
final class PhotoPicker: NSObject, PhotoPickerDriver, PHPickerViewControllerDelegate {
    private var onPicked: ((String?) -> Void)?

    func pickImage(onPicked: @escaping (String?) -> Void) {
        NativeDrivers.main { [self] in
            guard let top = NativeDrivers.topController() else { onPicked(nil); return }
            self.onPicked = onPicked
            var config = PHPickerConfiguration()
            config.filter = .images
            config.selectionLimit = 1
            let picker = PHPickerViewController(configuration: config)
            picker.delegate = self
            top.present(picker, animated: true)
        }
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        let callback = onPicked; onPicked = nil
        guard let provider = results.first?.itemProvider, provider.canLoadObject(ofClass: UIImage.self) else {
            callback?(nil); return
        }
        provider.loadObject(ofClass: UIImage.self) { object, _ in
            let path = (object as? UIImage).flatMap(Self.store)
            NativeDrivers.main { callback?(path) }
        }
    }

    /// Saved beside the other app data as a bounded JPEG, so the background survives restarts.
    private static func store(_ image: UIImage) -> String? {
        let limit: CGFloat = 2048
        let scale = min(1, limit / max(image.size.width, image.size.height))
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let resized = UIGraphicsImageRenderer(size: size).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        guard let data = resized.jpegData(compressionQuality: 0.88) else { return nil }
        let folder = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("meowmba/backgrounds", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        // Remove earlier picks so replaced backgrounds do not accumulate.
        (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil))?.forEach { try? FileManager.default.removeItem(at: $0) }
        let url = folder.appendingPathComponent("picked-\(Int(Date().timeIntervalSince1970)).jpg")
        return (try? data.write(to: url, options: .atomic)) != nil ? url.path : nil
    }
}

// MARK: - Location (weather)

/// One city-level fix for the weather, asking for when-in-use permission the first time.
final class Location: NSObject, LocationDriver, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private var pending: [(Double, Double) -> Void] = []
    private var failures: [(String) -> Void] = []

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyKilometer
    }

    func requestFix(onFix: @escaping (KotlinDouble, KotlinDouble) -> Void, onError: @escaping (String) -> Void) {
        NativeDrivers.main { [self] in
            if let recent = manager.location, recent.timestamp.timeIntervalSinceNow > -15 * 60 {
                onFix(KotlinDouble(value: recent.coordinate.latitude), KotlinDouble(value: recent.coordinate.longitude)); return
            }
            pending.append { onFix(KotlinDouble(value: $0), KotlinDouble(value: $1)) }
            failures.append(onError)
            switch manager.authorizationStatus {
            case .notDetermined: manager.requestWhenInUseAuthorization()
            case .authorizedWhenInUse, .authorizedAlways: manager.requestLocation()
            default: fail("I need location access to check the weather where you are. You can also type a city on the Weather page.")
            }
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard !pending.isEmpty else { return }
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways: manager.requestLocation()
        case .denied, .restricted: fail("I need location access to check the weather where you are. You can also type a city on the Weather page.")
        default: break
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let fix = locations.last else { return }
        let callbacks = pending; pending = []; failures = []
        callbacks.forEach { $0(fix.coordinate.latitude, fix.coordinate.longitude) }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        fail("I don't have a location fix yet, so I can't check the weather here.")
    }

    private func fail(_ message: String) {
        let callbacks = failures; pending = []; failures = []
        callbacks.forEach { $0(message) }
    }
}

// MARK: - Attachments (chat / Flow "+")

/// Camera, photo library or Files. Text is read on the phone — Vision OCR for pictures and scanned
/// PDFs, PDFKit's text layer, plain text files directly — and nothing is uploaded here.
final class AttachmentPicker: NSObject, AttachmentDriver, PHPickerViewControllerDelegate,
    UIImagePickerControllerDelegate, UINavigationControllerDelegate, UIDocumentPickerDelegate {
    private var onRead: ((String, String, String) -> Void)?
    private var onCancel: (() -> Void)?
    private var onError: ((String) -> Void)?
    private let work = DispatchQueue(label: "meow.attach.read", qos: .userInitiated)

    func pick(kind: String, onRead: @escaping (String, String, String) -> Void, onCancel: @escaping () -> Void, onError: @escaping (String) -> Void) {
        NativeDrivers.main { [self] in
            guard let top = NativeDrivers.topController() else { onCancel(); return }
            self.onRead = onRead; self.onCancel = onCancel; self.onError = onError
            switch kind {
            case "PHOTO":
                guard UIImagePickerController.isSourceTypeAvailable(.camera) else { finishError("This device has no camera."); return }
                let camera = UIImagePickerController()
                camera.sourceType = .camera
                camera.delegate = self
                top.present(camera, animated: true)
            case "IMAGE":
                var config = PHPickerConfiguration()
                config.filter = .images
                config.selectionLimit = 1
                let picker = PHPickerViewController(configuration: config)
                picker.delegate = self
                top.present(picker, animated: true)
            default:
                let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
                picker.delegate = self
                top.present(picker, animated: true)
            }
        }
    }

    // Camera
    func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        guard let image = info[.originalImage] as? UIImage else { finishCancel(); return }
        readImage(image, name: "Photo")
    }
    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { picker.dismiss(animated: true); finishCancel() }

    // Photo library
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider, provider.canLoadObject(ofClass: UIImage.self) else { finishCancel(); return }
        let name = provider.suggestedName ?? "Picture"
        provider.loadObject(ofClass: UIImage.self) { [weak self] object, _ in
            guard let image = object as? UIImage else { self?.finishError("That picture couldn't be opened."); return }
            self?.readImage(image, name: name)
        }
    }

    // Files
    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { finishCancel(); return }
        work.async { [self] in
            let type = UTType(filenameExtension: url.pathExtension) ?? .data
            let name = url.lastPathComponent
            if type.conforms(to: .image), let image = UIImage(contentsOfFile: url.path) {
                readImage(image, name: name); return
            }
            var text = ""
            if type.conforms(to: .pdf), let pdf = PDFDocument(url: url) {
                text = pdf.string ?? ""
                if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { text = Self.ocrPages(pdf) }
            } else if type.conforms(to: .text) || type.conforms(to: .json) || type.conforms(to: .commaSeparatedText) || type.conforms(to: .xml) {
                text = (try? String(contentsOf: url, encoding: .utf8)) ?? ""
            }
            finishRead(name, type.preferredMIMEType ?? "application/octet-stream", text)
        }
    }
    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finishCancel() }

    private func readImage(_ image: UIImage, name: String) {
        work.async { [self] in finishRead(name, "image/jpeg", Self.ocr(image.cgImage)) }
    }

    static func ocr(_ image: CGImage?) -> String {
        guard let image else { return "" }
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = true
        try? VNImageRequestHandler(cgImage: image, options: [:]).perform([request])
        return (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }.joined(separator: "\n")
    }

    /// Scanned PDFs have no text layer: render the first pages and read them like photos.
    private static func ocrPages(_ pdf: PDFDocument) -> String {
        (0..<min(pdf.pageCount, 5)).compactMap { index -> String? in
            guard let page = pdf.page(at: index) else { return nil }
            let bounds = page.bounds(for: .mediaBox)
            let scale = 1600 / max(bounds.width, bounds.height)
            let image = page.thumbnail(of: CGSize(width: bounds.width * scale, height: bounds.height * scale), for: .mediaBox)
            return ocr(image.cgImage)
        }.joined(separator: "\n")
    }

    private func finishRead(_ name: String, _ mime: String, _ text: String) {
        NativeDrivers.main { [self] in let cb = onRead; clear(); cb?(name, mime, String(text.prefix(8000))) }
    }
    private func finishCancel() { NativeDrivers.main { [self] in let cb = onCancel; clear(); cb?() } }
    private func finishError(_ message: String) { NativeDrivers.main { [self] in let cb = onError; clear(); cb?(message) } }
    private func clear() { onRead = nil; onCancel = nil; onError = nil }
}

// MARK: - Other apps

/// Opens other iPhone apps by URL scheme and asks iOS which declared schemes have an app installed.
final class AppLauncher: NSObject, AppLauncherDriver {
    func installedSchemes(schemes: [String]) -> [String] {
        schemes.filter { scheme in
            guard let url = URL(string: scheme + "://") else { return false }
            return Thread.isMainThread ? UIApplication.shared.canOpenURL(url)
                : DispatchQueue.main.sync { UIApplication.shared.canOpenURL(url) }
        }
    }
    func open(url: String, onResult: @escaping (KotlinBoolean) -> Void) {
        NativeDrivers.main {
            let target = url == "app-settings:" ? URL(string: UIApplication.openSettingsURLString) : URL(string: url)
            guard let target else { onResult(KotlinBoolean(value: false)); return }
            UIApplication.shared.open(target, options: [:]) { ok in
                NativeDrivers.main { onResult(KotlinBoolean(value: ok)) }
            }
        }
    }
    func openApp(app: IosApp, onResult: @escaping (AppOpenResult) -> Void) {
        Task { @MainActor in onResult(await OpenApps.shared.open(app)) }
    }
}

// MARK: - Calendar & Reminders

final class CalendarAccess: NSObject, CalendarDriver {
    private let store = EKEventStore()

    func hasAccess() -> Bool {
        let e = EKEventStore.authorizationStatus(for: .event)
        if #available(iOS 17.0, *) { return e == .fullAccess }
        return e == .authorized
    }

    func requestAccess(onResult: @escaping (KotlinBoolean, String?) -> Void) {
        let denied = "Calendar or Reminders access is off for Meowmba. Turn it on in Settings › Privacy & Security."
        let finish: (Bool) -> Void = { ok in NativeDrivers.main { onResult(KotlinBoolean(value: ok), ok ? nil : denied) } }
        if #available(iOS 17.0, *) {
            store.requestFullAccessToEvents { events, _ in
                self.store.requestFullAccessToReminders { reminders, _ in finish(events && reminders) }
            }
        } else {
            store.requestAccess(to: .event) { events, _ in
                self.store.requestAccess(to: .reminder) { reminders, _ in finish(events && reminders) }
            }
        }
    }

    func addReminder(title: String, dueMs: Int64, onDone: @escaping (KotlinBoolean, String) -> Void) {
        let reminder = EKReminder(eventStore: store)
        reminder.title = title
        reminder.calendar = store.defaultCalendarForNewReminders()
        if dueMs > 0 {
            let date = Date(timeIntervalSince1970: TimeInterval(dueMs) / 1000)
            reminder.dueDateComponents = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute], from: date)
            reminder.addAlarm(EKAlarm(absoluteDate: date))
        }
        do { try store.save(reminder, commit: true); NativeDrivers.main { onDone(KotlinBoolean(value: true), "") } }
        catch { NativeDrivers.main { onDone(KotlinBoolean(value: false), "I couldn't save that reminder: \(error.localizedDescription)") } }
    }

    func addEvent(title: String, startMs: Int64, minutes: Int32, onDone: @escaping (KotlinBoolean, String) -> Void) {
        let event = EKEvent(eventStore: store)
        event.title = title
        event.startDate = Date(timeIntervalSince1970: TimeInterval(startMs) / 1000)
        event.endDate = event.startDate.addingTimeInterval(TimeInterval(minutes) * 60)
        event.calendar = store.defaultCalendarForNewEvents
        do { try store.save(event, span: .thisEvent, commit: true); NativeDrivers.main { onDone(KotlinBoolean(value: true), "") } }
        catch { NativeDrivers.main { onDone(KotlinBoolean(value: false), "I couldn't add that to your calendar: \(error.localizedDescription)") } }
    }

    func events(fromMs: Int64, toMs: Int64, onResult: @escaping ([String]) -> Void) {
        let from = Date(timeIntervalSince1970: TimeInterval(fromMs) / 1000)
        let to = Date(timeIntervalSince1970: TimeInterval(toMs) / 1000)
        let found = store.events(matching: store.predicateForEvents(withStart: from, end: to, calendars: nil))
            .filter { !$0.isAllDay }
            .sorted { $0.startDate < $1.startDate }
            .map { "\(Int64($0.startDate.timeIntervalSince1970 * 1000))|\($0.title ?? "Event")" }
        NativeDrivers.main { onResult(found) }
    }

    func reminders(untilMs: Int64, onResult: @escaping ([String]) -> Void) {
        let until = Date(timeIntervalSince1970: TimeInterval(untilMs) / 1000)
        let predicate = store.predicateForIncompleteReminders(withDueDateStarting: nil, ending: until, calendars: nil)
        store.fetchReminders(matching: predicate) { found in
            let lines = (found ?? []).compactMap { r -> (Date, String)? in
                guard let due = r.dueDateComponents?.date ?? r.dueDateComponents.flatMap({ Calendar.current.date(from: $0) }) else { return nil }
                return (due, "\(Int64(due.timeIntervalSince1970 * 1000))|\(r.calendarItemIdentifier)|\(r.title ?? "Reminder")")
            }.sorted { $0.0 < $1.0 }.map { $0.1 }
            NativeDrivers.main { onResult(lines) }
        }
    }

    func cancelEvent(startMs: Int64, title: String, onDone: @escaping (KotlinBoolean, String) -> Void) {
        let start = Date(timeIntervalSince1970: TimeInterval(startMs) / 1000)
        let window = store.predicateForEvents(withStart: start.addingTimeInterval(-60), end: start.addingTimeInterval(60), calendars: nil)
        let matches = store.events(matching: window).filter { $0.title == title && abs($0.startDate.timeIntervalSince(start)) < 1 }
        guard let event = matches.first, matches.count == 1 else {
            return NativeDrivers.main { onDone(KotlinBoolean(value: false), matches.isEmpty
                ? "I couldn't find “\(title)” at that time any more, so nothing was canceled."
                : "More than one “\(title)” starts then, so nothing was canceled.") }
        }
        guard event.calendar.allowsContentModifications else {
            return NativeDrivers.main { onDone(KotlinBoolean(value: false), "“\(title)” is in a read-only calendar (\(event.calendar.title)), so it can't be canceled here.") }
        }
        do {
            try store.remove(event, span: .thisEvent, commit: true)
            // Verify: the occurrence must be gone before we say so.
            let gone = store.events(matching: window).allSatisfy { !($0.title == title && abs($0.startDate.timeIntervalSince(start)) < 1) }
            NativeDrivers.main { onDone(KotlinBoolean(value: gone), gone ? "Canceled “\(title)” for this occurrence only. The rest of the series is unchanged."
                                                                    : "iOS accepted the change but the event is still there. Check your calendar.") }
        } catch {
            NativeDrivers.main { onDone(KotlinBoolean(value: false), "I couldn't cancel it: \(error.localizedDescription)") }
        }
    }

    func completeReminder(id: String, onDone: @escaping (KotlinBoolean) -> Void) {
        guard let r = store.calendarItem(withIdentifier: id) as? EKReminder else { return NativeDrivers.main { onDone(KotlinBoolean(value: false)) } }
        r.isCompleted = true
        let ok = (try? store.save(r, commit: true)) != nil
        NativeDrivers.main { onDone(KotlinBoolean(value: ok)) }
    }
}

final class DeviceStatus: NSObject, DeviceStatusDriver {
    override init() { super.init(); DispatchQueue.main.async { UIDevice.current.isBatteryMonitoringEnabled = true } }
    func batteryPercent() -> Int32 {
        let level = UIDevice.current.batteryLevel
        return level < 0 ? -1 : Int32((level * 100).rounded())
    }
    func charging() -> Bool { [.charging, .full].contains(UIDevice.current.batteryState) }
    private var observer: NSObjectProtocol?
    func observeCharging(onChange: @escaping (KotlinBoolean) -> Void) {
        NativeDrivers.main { [self] in
            UIDevice.current.isBatteryMonitoringEnabled = true
            if let observer { NotificationCenter.default.removeObserver(observer) }
            observer = NotificationCenter.default.addObserver(forName: UIDevice.batteryStateDidChangeNotification, object: nil, queue: .main) { [weak self] _ in
                // Let a MagSafe puck settle before deciding (Android waits 750 ms too).
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.75) { onChange(KotlinBoolean(value: self?.charging() ?? false)) }
            }
        }
    }
}


// MARK: - QR / barcode scanner (Android QrScannerActivity)

final class CodeScanner: NSObject, CodeScannerDriver {
    private var session: ScanSession?

    func scan(onResult: @escaping (String?) -> Void, onError: @escaping (String) -> Void) {
        DispatchQueue.main.async { [self] in
            MainActor.assumeIsolated {
                guard DataScannerViewController.isSupported else { return onError("This iPhone can't scan codes live. Take a photo of the code with + instead.") }
                guard DataScannerViewController.isAvailable else { return onError("Camera access is off for Meowmba. Turn it on in Settings › Meowmba › Camera.") }
                let s = ScanSession { [weak self] value in self?.session = nil; onResult(value) }
                session = s
                s.present()
            }
        }
    }
}

@MainActor
private final class ScanSession: NSObject, DataScannerViewControllerDelegate, UIAdaptivePresentationControllerDelegate {
    private var done: ((String?) -> Void)?
    private var nav: UINavigationController?
    init(done: @escaping (String?) -> Void) { self.done = done }

    func present() {
        let vc = DataScannerViewController(recognizedDataTypes: [.barcode()], qualityLevel: .balanced,
                                           recognizesMultipleItems: false, isHighFrameRateTrackingEnabled: false, isHighlightingEnabled: true)
        vc.delegate = self
        vc.navigationItem.title = "Scan a code"
        vc.navigationItem.leftBarButtonItem = UIBarButtonItem(systemItem: .cancel, primaryAction: UIAction { [weak self] _ in self?.finish(nil) })
        let nav = UINavigationController(rootViewController: vc)
        nav.presentationController?.delegate = self
        self.nav = nav
        NativeDrivers.topController()?.present(nav, animated: true) { try? vc.startScanning() }
    }

    func dataScanner(_ dataScanner: DataScannerViewController, didAdd addedItems: [RecognizedItem], allItems: [RecognizedItem]) {
        for item in addedItems { if case .barcode(let code) = item, let value = code.payloadStringValue { return finish(value) } }
    }

    func dataScanner(_ dataScanner: DataScannerViewController, didTapOn item: RecognizedItem) {
        if case .barcode(let code) = item { finish(code.payloadStringValue) }
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        let cb = done; done = nil; cb?(nil)
    }

    private func finish(_ value: String?) {
        guard let cb = done else { return }
        done = nil
        UINotificationFeedbackGenerator().notificationOccurred(value == nil ? .warning : .success)
        nav?.dismiss(animated: true) { cb(value) }
    }
}


// MARK: - Apple Music now playing (Android RoomMediaWatcher, iOS scope)

final class AppleMusic: NSObject, MusicDriver {
    private var player: MPMusicPlayerController { MPMusicPlayerController.systemMusicPlayer }

    func hasAccess() -> Bool { MPMediaLibrary.authorizationStatus() == .authorized }

    func requestMusicAccess(onResult: @escaping (KotlinBoolean) -> Void) {
        MPMediaLibrary.requestAuthorization { status in
            NativeDrivers.main { onResult(KotlinBoolean(value: status == .authorized)) }
        }
    }

    func nowPlaying() -> String? {
        guard hasAccess() else { return nil }
        var result: String?
        let read = { [self] in
            guard let item = player.nowPlayingItem else { return }
            let playing = player.playbackState == .playing ? "1" : "0"
            result = [item.title ?? "Untitled", item.artist ?? "", playing].map { $0.replacingOccurrences(of: "|", with: "/") }.joined(separator: "|")
        }
        if Thread.isMainThread { read() } else { DispatchQueue.main.sync(execute: read) }
        return result
    }

    func togglePlay() { NativeDrivers.main { [self] in player.playbackState == .playing ? player.pause() : player.play() } }
    func next() { NativeDrivers.main { [self] in player.skipToNextItem() } }
}


// MARK: - Nearby stores (Android StoreShoppingTool's place lookup, via Apple Maps)

final class NearbyStores: NSObject, PlacesDriver, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private var done: ((String?, [String], String?) -> Void)?

    func nearbyStores(onResult: @escaping (String?, [String], String?) -> Void) {
        NativeDrivers.main { [self] in
            done = onResult
            manager.delegate = self
            manager.desiredAccuracy = kCLLocationAccuracyBest
            switch manager.authorizationStatus {
            case .notDetermined: manager.requestWhenInUseAuthorization()
            case .denied, .restricted: finish(nil, [], "Location access is off for Meowmba.")
            default: manager.requestLocation()
            }
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard done != nil else { return }
        switch manager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways: manager.requestLocation()
        case .denied, .restricted: finish(nil, [], "Location access is off for Meowmba.")
        default: break
        }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) { finish(nil, [], error.localizedDescription) }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last, done != nil else { return }
        let fix = "\(loc.coordinate.latitude)|\(loc.coordinate.longitude)|\(loc.horizontalAccuracy)|\(Int64(loc.timestamp.timeIntervalSince1970 * 1000))|\(loc.speed)"
        let request = MKLocalPointsOfInterestRequest(center: loc.coordinate, radius: 250)
        request.pointOfInterestFilter = MKPointOfInterestFilter(including: [.store, .foodMarket, .pharmacy, .bakery, .cafe, .gasStation])
        MKLocalSearch(request: request).start { [weak self] response, _ in
            let places = (response?.mapItems ?? []).compactMap { item -> String? in
                guard let name = item.name else { return nil }
                let c = item.placemark.coordinate
                return "\(name.replacingOccurrences(of: "|", with: " "))|\(c.latitude)|\(c.longitude)"
            }
            self?.finish(fix, places, nil)
        }
    }

    private func finish(_ fix: String?, _ places: [String], _ error: String?) {
        NativeDrivers.main { [self] in let cb = done; done = nil; cb?(fix, places, error) }
    }
}


// MARK: - UDP link for Cozmo (Android binds a DatagramSocket to Cozmo's Wi-Fi)

final class UdpLink: NSObject, UdpDriver {
    private var connection: NWConnection?
    private let queue = DispatchQueue(label: "meowmba.cozmo.udp")

    func open(host: String, port: Int32, onReceive: @escaping (KotlinByteArray) -> Void, onFailed: @escaping (String) -> Void) {
        let params = NWParameters.udp
        // Keep robot traffic on Wi-Fi; chat can stay on cellular while joined to Cozmo's network.
        params.requiredInterfaceType = .wifi
        let c = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: UInt16(port))!, using: params)
        c.stateUpdateHandler = { state in
            switch state {
            case .failed(let error): onFailed("Cozmo link failed: \(error.localizedDescription)")
            case .waiting(let error): onFailed("Join Cozmo's Wi-Fi in Settings, then tap Connect. (\(error.localizedDescription))")
            default: break
            }
        }
        func receive() {
            c.receiveMessage { data, _, _, error in
                if let data, !data.isEmpty { onReceive(UdpLink.kotlin(data)) }
                if error == nil { receive() }
            }
        }
        connection = c
        c.start(queue: queue)
        receive()
    }

    func send(bytes: KotlinByteArray) {
        let count = Int(bytes.size)
        var data = Data(count: count)
        data.withUnsafeMutableBytes { raw in
            let p = raw.bindMemory(to: Int8.self)
            for i in 0..<count { p[i] = bytes.get(index: Int32(i)) }
        }
        connection?.send(content: data, completion: .idempotent)
    }

    func close() { connection?.cancel(); connection = nil }

    static func data(_ bytes: KotlinByteArray) -> Data {
        let count = Int(bytes.size)
        var data = Data(count: count)
        data.withUnsafeMutableBytes { raw in
            let p = raw.bindMemory(to: Int8.self)
            for i in 0..<count { p[i] = bytes.get(index: Int32(i)) }
        }
        return data
    }

    static func kotlin(_ data: Data) -> KotlinByteArray {
        let out = KotlinByteArray(size: Int32(data.count))
        data.withUnsafeBytes { raw in
            let p = raw.bindMemory(to: Int8.self)
            for i in 0..<data.count { out.set(index: Int32(i), value: p[i]) }
        }
        return out
    }
}


// MARK: - Desktop bridge transport (Android DesktopBridgeManager: pinned self-signed TLS)

final class PinnedHttp: NSObject, PinnedHttpDriver {
    private final class Pin: NSObject, URLSessionDelegate {
        let expected: String
        init(_ expected: String) { self.expected = expected.lowercased() }
        func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
            guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
                  let trust = challenge.protectionSpace.serverTrust,
                  let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate], let leaf = chain.first else {
                return completionHandler(.cancelAuthenticationChallenge, nil)
            }
            let der = SecCertificateCopyData(leaf) as Data
            let fingerprint = SHA256.hash(data: der).map { String(format: "%02x", $0) }.joined()
            // Only the certificate shown at pairing is accepted; hostname checks add nothing to a pin.
            if fingerprint == expected { completionHandler(.useCredential, URLCredential(trust: trust)) }
            else { completionHandler(.cancelAuthenticationChallenge, nil) }
        }
    }

    func post(host: String, port: Int32, path: String, body: KotlinByteArray, certSha256: String,
              headers: [String: String], timeoutMs: Int32, onResult: @escaping (KotlinInt, KotlinByteArray?, String?) -> Void) {
        let hostPart = host.contains(":") && !host.hasPrefix("[") ? "[\(host)]" : host
        guard let url = URL(string: "https://\(hostPart):\(port)\(path)") else {
            return onResult(KotlinInt(value: 0), nil, "invalid desktop address")
        }
        var request = URLRequest(url: url, timeoutInterval: TimeInterval(timeoutMs) / 1000)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        headers.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        request.httpBody = UdpLink.data(body)
        let session = URLSession(configuration: .ephemeral, delegate: Pin(certSha256), delegateQueue: nil)
        session.dataTask(with: request) { data, response, error in
            session.finishTasksAndInvalidate()
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            NativeDrivers.main {
                if let error { onResult(KotlinInt(value: 0), nil, (error as NSError).code == NSURLErrorCancelled
                    ? "certificate did not match the paired desktop — refusing to connect" : error.localizedDescription) }
                else { onResult(KotlinInt(value: Int32(code)), data.map(UdpLink.kotlin), nil) }
            }
        }.resume()
    }

    func randomBytes(count: Int32) -> KotlinByteArray {
        var bytes = [UInt8](repeating: 0, count: Int(count))
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return UdpLink.kotlin(Data(bytes))
    }
}

final class KeychainStore: NSObject, SecretStoreDriver {
    private func query(_ key: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "com.meowmba.multi", kSecAttrAccount as String: key]
    }
    func readSecret(key: String) -> String? {
        var q = query(key); q[kSecReturnData as String] = true; q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }
    func writeSecret(key: String, value: String) {
        SecItemDelete(query(key) as CFDictionary)
        var q = query(key)
        q[kSecValueData as String] = Data(value.utf8)
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }
    func deleteSecret(key: String) { SecItemDelete(query(key) as CFDictionary) }
}


final class Clipboard: NSObject, ClipboardDriver {
    func readText() -> String? { UIPasteboard.general.string }
    func writeText(text: String) { UIPasteboard.general.string = text }
}

/// Apple selects the compute units. Keep one fresh, prewarmed session per turn.
/// The normal on-device provider remains the fallback on unsupported devices.
final class AppleCallReplies: NSObject, LocalCallDriver {
    private let qwen: QwenFlowLlama
    private var ready: AnyObject?
    private var pending: Task<Void, Never>?
    private var active: UUID?
    private var detail: UUID?
    private var deliver: ((String?) -> Void)?

    init(qwen: QwenFlowLlama) {
        self.qwen = qwen
        super.init()
        NotificationCenter.default.addObserver(self, selector: #selector(releaseForBackground),
            name: UIApplication.didEnterBackgroundNotification, object: nil)
    }

    func prepare() {
#if canImport(FoundationModels)
        if #available(iOS 26.0, *), ready == nil, SystemLanguageModel.default.isAvailable {
            let session = LanguageModelSession(instructions: """
                Answer the spoken question directly in one brief, accurate sentence.                 Use conversation history only for context. Never claim to have performed an action.
                """)
            session.prewarm()
            ready = session
        }
#endif
    }

    func answer(question: String, recent: String, onResult: @escaping (String?) -> Void) {
#if canImport(FoundationModels)
        if #available(iOS 26.0, *), let session = ready as? LanguageModelSession,
           SystemLanguageModel.default.isAvailable, question.count <= 600 {
            ready = nil
            let id = UUID()
            active = id
            deliver = onResult
            pending = Task { @MainActor [weak self] in
                let prompt = recent.isEmpty ? question : "Recent conversation\n\(recent)\nQuestion\n\(question)"
#if compiler(>=6.4)
                let options = GenerationOptions(samplingMode: .greedy, maximumResponseTokens: 48)
#else
                let options = GenerationOptions(sampling: .greedy, maximumResponseTokens: 48)
#endif
                let answer = try? await session.respond(to: prompt, options: options).content
                guard let self, self.active == id, !Task.isCancelled else { return }
                self.active = nil
                self.pending = nil
                self.deliver = nil
                onResult(answer)
            }
            return
        }
#endif
        onResult(nil)
    }

    func elaborate(question: String, first: String, onResult: @escaping (String) -> Void) {
        guard let speech = PlatformDrivers.shared.speechOut as? SpeechOutput else { return }
        let id = UUID()
        detail = id
        speech.onceSpeaking { [weak self] in
            guard let self, self.detail == id, self.qwen.isInstalled(),
                  ProcessInfo.processInfo.thermalState == .nominal,
                  UIApplication.shared.applicationState == .active else { return }
            self.beginDetail(id: id, question: question, first: first, onResult: onResult)
        }
    }

    private func beginDetail(id: UUID, question: String, first: String, onResult: @escaping (String) -> Void) {
        let prompt = "<|im_start|>user\nAdd one concise explanatory detail to this spoken answer. " +
            "Do not repeat it or perform actions.\nQuestion: \(question)\nAnswer: \(first.prefix(400))" +
            "<|im_end|>\n<|im_start|>assistant\n<think></think>"
        qwen.generateDraft(prompt: prompt, id: id, timeout: 55, voice: true, onComplete: { [weak self] raw in
            guard let self, self.detail == id else { return }
            self.detail = nil
            let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let last = text.last, ".!?。！？".contains(last), text.count <= 600, !text.contains("<|"),
                  !text.lowercased().contains("think>"), UIApplication.shared.applicationState == .active else { return }
            onResult(text)
        }, onError: { [weak self] _ in
            if self?.detail == id { self?.detail = nil }
        })
    }

    @objc private func releaseForBackground() {
        ready = nil
        cancel()
    }

    func cancel() {
        NativeDrivers.main { [self] in
            active = nil
            pending?.cancel()
            pending = nil
            let callback = deliver
            deliver = nil
            if let id = detail { qwen.cancelVoice(id: id); detail = nil }
            callback?(nil)
        }
    }
}
