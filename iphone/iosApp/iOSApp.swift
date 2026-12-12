import SwiftUI
import AppIntents
import SharedKit

@main
struct iOSApp: App {
    private let local = OnDeviceLlama()
    private let flowQwen = QwenFlowLlama()
    init() {
        OnDeviceModel.shared.driver = local
        OfflineFlowDrafts.shared.driver = flowQwen
        NativeDrivers.install()
        PlatformDrivers.shared.localCall = AppleCallReplies(qwen: flowQwen)
        NativeLivingFaces.shared.install(driver: LivingFaceUI.shared)
        OpenAppsSetup.shared.showGuide = { OpenApps.shared.showGuide() }
#if DEBUG
        if ProcessInfo.processInfo.arguments.contains("--local-smoke") {
            LocalModelSmoke.shared.run { output in
                let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("local-smoke.txt")
                try? output.write(to: url, atomically: true, encoding: .utf8)
            }
        }
#endif
#if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.arguments.contains("--qwen-flow-smoke") {
            runQwenFlowSmoke()
        }
#endif
    }
    var body: some Scene {
        WindowGroup {
            LauncherHost()
        }
    }

#if DEBUG && targetEnvironment(simulator)
    private func runQwenFlowSmoke() {
        let output = URL.documentsDirectory.appending(path: "qwen-flow-smoke.json")
        let drafts = OfflineFlowDrafts.shared
        let source = "A duplicate charge of $27.50 posted on June 4. I want to request a refund."
        let start = ProcessInfo.processInfo.systemUptime
        let report: (String, String) -> Void = { key, value in
            let receipt: [String: Any] = [
                "source": source, key: value, "seconds": ProcessInfo.processInfo.systemUptime - start,
            ]
            if let json = try? JSONSerialization.data(withJSONObject: receipt, options: [.sortedKeys]) {
                try? json.write(to: output, options: .atomic)
            }
        }
        flowQwen.generate(prompt: drafts.prompt(source: source), onComplete: { answer in
            if let draft = drafts.validate(source: source, output: answer) { report("draft", draft) }
            else { report("rejected", answer) }
        }, onError: { report("error", $0) })
    }
#endif
}

/** Launcher mode: keeps the screen awake, hides the status bar, asks for Guided Access. */
final class DisplayState: ObservableObject, DisplayDriver {
    static let shared = DisplayState()
    @Published var statusBarHidden = false
    func keepAwake(on: Bool) { DispatchQueue.main.async { UIApplication.shared.isIdleTimerDisabled = on } }
    func hideStatusBar(hidden: Bool) { DispatchQueue.main.async { self.statusBarHidden = hidden } }
    func requestGuidedAccess(on: Bool, onResult: @escaping (KotlinBoolean) -> Void) {
        DispatchQueue.main.async {
            // Only succeeds on supervised iPhones; otherwise the person starts Guided Access themselves.
            UIAccessibility.requestGuidedAccessSession(enabled: on) { ok in
                DispatchQueue.main.async { onResult(KotlinBoolean(bool: ok && on)) }
            }
        }
    }
}

struct LauncherHost: View {
    @ObservedObject private var display = DisplayState.shared
    @ObservedObject private var apps = OpenApps.shared
    @ObservedObject private var livingFaces = LivingFaceUI.shared
    var body: some View {
        ContentView()
            .statusBarHidden(display.statusBarHidden)
            .persistentSystemOverlays(display.statusBarHidden ? .hidden : .automatic)
            .onOpenURL { url in
                if !apps.handleCallback(url) { IncomingLinks.shared.open(url: url.absoluteString) }
            }
            .onAppear { LauncherMode.shared.display = DisplayState.shared }
            .sheet(isPresented: $apps.guidePresented) { ShortcutGuideView() }
            .sheet(isPresented: $livingFaces.pickerPresented, onDismiss: livingFaces.didDismissPicker) {
                LivingFacePicker(onSelect: livingFaces.finishPicker)
            }
            .alert("Meow Open", isPresented: Binding(get: { apps.failure != nil }, set: { if !$0 { apps.failure = nil } })) {
                Button("Open Guide") { apps.failure = nil; apps.showGuide() }
                Button("OK", role: .cancel) { apps.failure = nil }
            } message: { Text(apps.failure ?? "") }
    }
}

// Siri, Shortcuts, Spotlight and the Action Button.
struct AskMeowIntent: AppIntent {
    static var title: LocalizedStringResource = "Ask Meow"
    static var description = IntentDescription("Opens Meowmba and asks Meow a question.")
    static var openAppWhenRun = true
    @Parameter(title: "Question", requestValueDialog: "What should I ask Meow?") var question: String
    @MainActor func perform() async throws -> some IntentResult {
        let q = question.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? ""
        IncomingLinks.shared.open(url: "meowmba://ask?q=" + q)
        return .result()
    }
}

/// Android's one-shot screen capture tile, iOS style: a Shortcut hands over a screenshot.
struct AskAboutScreenIntent: AppIntent {
    static var title: LocalizedStringResource = "Ask Meow about this screen"
    static var description = IntentDescription("Reads a screenshot on the phone and opens Meow to help with it. Pair it with Take Screenshot on Back Tap or the Action Button.")
    static var openAppWhenRun = true
    @Parameter(title: "Screenshot") var screenshot: IntentFile
    @MainActor func perform() async throws -> some IntentResult {
        let observed = Int64(Date().timeIntervalSince1970 * 1000)
        let data = screenshot.data
        guard data.count <= 12 * 1024 * 1024, let image = UIImage(data: data)?.cgImage else {
            IncomingShares.shared.screen(text: "", observedAt: observed, error: "That picture couldn't be read. Share a smaller screenshot.")
            return .result()
        }
        let text = await Task.detached { AttachmentPicker.ocr(image) }.value
        IncomingShares.shared.screen(text: String(text.prefix(6000)), observedAt: observed, error: nil)
        return .result()
    }
}

enum MeowPlace: String, AppEnum {
    case chat, talk, flow, desk, home
    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Meowmba screen"
    static var caseDisplayRepresentations: [MeowPlace: DisplayRepresentation] = [
        .chat: "Chat", .talk: "Talk", .flow: "Flow", .desk: "Desk", .home: "Home"]
}

struct OpenMeowIntent: AppIntent {
    static var title: LocalizedStringResource = "Open Meowmba"
    static var openAppWhenRun = true
    @Parameter(title: "Screen", default: .talk) var place: MeowPlace
    @MainActor func perform() async throws -> some IntentResult {
        IncomingLinks.shared.open(url: "meowmba://" + place.rawValue)
        return .result()
    }
}

struct MeowShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: AskMeowIntent(), phrases: ["Ask \(.applicationName)", "Ask Meow in \(.applicationName)"],
                    shortTitle: "Ask Meow", systemImageName: "bubble.left.and.text.bubble.right")
        AppShortcut(intent: AskAboutScreenIntent(), phrases: ["Ask \(.applicationName) about this screen"],
                    shortTitle: "Ask about screen", systemImageName: "text.viewfinder")
        AppShortcut(intent: OpenMeowIntent(), phrases: ["Talk to \(.applicationName)", "Open \(.applicationName) \(\.$place)"],
                    shortTitle: "Open Meowmba", systemImageName: "pawprint")
    }
}
