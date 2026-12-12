import SharedKit
import SwiftUI

@MainActor
final class OpenApps: ObservableObject {
    static let shared = OpenApps()
    private let defaults = UserDefaults.standard
    @Published var guidePresented = false
    @Published var failure: String?
    @Published private(set) var tested = UserDefaults.standard.bool(forKey: "meow.openShortcutTested")
    @Published private(set) var awaitingSettingsConfirmation = false
    @Published private(set) var testStatus: String?
    private(set) var suggestedApp: String?
    private var callbacks: [String: String] = [:]

    func showGuide() { guidePresented = true }

    func open(_ app: IosApp) async -> AppOpenResult {
        let system = UIApplication.shared
        let mapped = app.url == "app-settings:" ? UIApplication.openSettingsURLString : app.url
        if !mapped.isEmpty, let url = URL(string: mapped),
           system.canOpenURL(url), await system.open(url) {
            return .opened
        }
        if app.name == "Maps", let url = URL(string: "https://maps.apple.com/"),
           await system.open(url, options: [.universalLinksOnly: true]) {
            return .opened
        }
        suggestedApp = app.name
        guard tested else {
            if !defaults.bool(forKey: "meow.openShortcutGuideOffered") {
                defaults.set(true, forKey: "meow.openShortcutGuideOffered")
                showGuide()
            }
            return .unavailable
        }
        return await runShortcut(for: app.name) ? .shortcutRequested : .unavailable
    }

    func openShortcuts() {
        Task {
            guard let url = URL(string: "shortcuts://"), await UIApplication.shared.open(url) else {
                testStatus = "Shortcuts couldn’t be opened."
                return
            }
        }
    }

    func testShortcut() async {
        testStatus = nil
        awaitingSettingsConfirmation = false
        if await runShortcut(for: "Settings", testing: true) {
            if testStatus == nil { awaitingSettingsConfirmation = true }
        } else {
            testStatus = "Shortcuts couldn’t be opened."
        }
    }

    func confirmSettingsOpened() {
        guard awaitingSettingsConfirmation else { return }
        tested = true
        defaults.set(true, forKey: "meow.openShortcutTested")
        awaitingSettingsConfirmation = false
        testStatus = nil
    }

    /// A success callback would switch back to Meowmba immediately after opening the target app.
    private func runShortcut(for name: String, testing: Bool = false) async -> Bool {
        let system = UIApplication.shared
        guard let shortcuts = URL(string: "shortcuts://"), system.canOpenURL(shortcuts) else { return false }
        let token = UUID().uuidString
        if callbacks.count >= 24 { callbacks.removeAll() }
        callbacks[token] = testing ? "" : name
        let callback = "meowmba://open-shortcut-error?token=\(token)"
        var request = URLComponents()
        request.scheme = "shortcuts"
        request.host = "x-callback-url"
        request.path = "/run-shortcut"
        request.queryItems = [
            URLQueryItem(name: "name", value: "Meow Open"),
            URLQueryItem(name: "input", value: "text"),
            URLQueryItem(name: "text", value: name),
            URLQueryItem(name: "x-error", value: callback),
            URLQueryItem(name: "x-cancel", value: callback),
        ]
        // Shortcuts also accepts inputs from form-style URL parsers.
        request.percentEncodedQuery = request.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        if let url = request.url, await system.open(url) { return true }
        callbacks.removeValue(forKey: token)
        return false
    }

    func handleCallback(_ url: URL) -> Bool {
        guard url.scheme == "meowmba", url.host == "open-shortcut-error" else { return false }
        guard let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
              let token = query.first(where: { $0.name == "token" })?.value,
              let target = callbacks.removeValue(forKey: token) else { return true }
        if target.isEmpty {
            awaitingSettingsConfirmation = false
            testStatus = "The test didn’t finish. Check the shortcut name and its Settings action."
        } else {
            failure = "I couldn’t open \(target) through Meow Open."
        }
        return true
    }
}

struct ShortcutGuideView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var apps = OpenApps.shared
    @State private var testing = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text("Open more apps with Meow").font(.title2.bold())
                    Text("Set up one shortcut for apps Meow can’t open directly.").foregroundStyle(.secondary)
                    step("plus.app", "Create Meow Open", "In Shortcuts, tap + and name your new shortcut Meow Open.")
                    step("arrow.up.forward.app", "Match the word Settings", "Add Get Text from Input and select Shortcut Input. Add If and set it to Text is Settings. Inside the If block, add Open App and pick Settings.")
                    step("play.circle", "Try it from Meow", "Return here and tap Test it. If Settings opens, come back and confirm it worked.")
                    step("list.bullet.rectangle", "Add the apps you want", "Add another If for each app name. Compare the same input text to that name, then add an Open App action for it inside the block.")
                    if let name = apps.suggestedApp {
                        Text("Use “\(name)” as the matching name for this request.").font(.subheadline)
                    }
                    Button(action: apps.openShortcuts) {
                        Label("Open Shortcuts", systemImage: "arrow.up.forward.app").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    Button {
                        testing = true
                        Task { await apps.testShortcut(); testing = false }
                    } label: {
                        Label("Test it with Settings", systemImage: "play.circle").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(testing)
                    if apps.awaitingSettingsConfirmation {
                        Button("Yes, Settings opened", action: apps.confirmSettingsOpened).buttonStyle(.borderedProminent)
                    }
                    if apps.tested {
                        Label("Meow Open is set up", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                    }
                    if let status = apps.testStatus { Text(status).font(.footnote).foregroundStyle(.secondary) }
                }
                .padding(20)
            }
            .navigationTitle("Meow Open")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Done") { dismiss() } } }
        }
    }

    private func step(_ icon: String, _ title: String, _ detail: String) -> some View {
        HStack(alignment: .top, spacing: 14) {
            Image(systemName: icon).font(.title2.weight(.medium)).foregroundStyle(.tint)
                .frame(width: 48, height: 48).background(.tint.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.headline)
                Text(detail).font(.subheadline).foregroundStyle(.secondary)
            }
        }
    }
}
