import SwiftUI
import WebKit

/// Characters implemented by the bundled living-face page. The page is the
/// offline source of truth shared with Android.
enum LivingFaceCharacter: String, CaseIterable, Identifiable {
    case meow, toto, pip, clover, hoot, cinder, zib
    case volta, relay, wisp, emberSpirit = "ember_spirit"
    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .meow: return "Meowmba"
        case .toto: return "Toto"
        case .pip: return "Pip"
        case .clover: return "Clover"
        case .hoot: return "Hoot"
        case .cinder: return "Cinder"
        case .zib: return "Zib"
        case .volta: return "Volta"
        case .relay: return "Relay"
        case .wisp: return "Wisp"
        case .emberSpirit: return "Ember Spirit"
        }
    }
}

enum LivingFaceMood: String { case curious, love, angry, excited, scared, tired, happy, sad, zoomies }

/// Displays only the bundled character canvas and accepts presentation state from the host.
struct LivingFaceView: UIViewRepresentable {
    var character: LivingFaceCharacter = .meow
    var mood: LivingFaceMood?
    var speaking = false
    var cycleSeconds = 0
    var preview = false
    var allowedCharacters: Set<LivingFaceCharacter> = [.meow]

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = context.coordinator
        webView.isOpaque = false
        webView.backgroundColor = UIColor(red: 0.008, green: 0.027, blue: 0.039, alpha: 1)
        webView.scrollView.isScrollEnabled = false
        webView.isUserInteractionEnabled = !preview
        webView.allowsLinkPreview = false
        context.coordinator.load(in: webView)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        let allowed = LivingFaceCharacter.allCases.filter { allowedCharacters.contains($0) }
        let selected = allowed.contains(character) ? character : allowed.first ?? .meow
        context.coordinator.desired = .init(character: selected.rawValue, mood: mood?.rawValue ?? "auto",
                                            speaking: speaking, cycleSeconds: cycleSeconds,
                                            allowed: allowed.isEmpty ? [selected.rawValue] : allowed.map(\.rawValue))
        webView.isUserInteractionEnabled = !preview
        context.coordinator.apply(to: webView)
    }

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        webView.navigationDelegate = nil
        webView.stopLoading()
        coordinator.ready = false
    }

    final class Coordinator: NSObject, WKNavigationDelegate {
        struct State: Encodable, Equatable {
            let character: String
            let mood: String
            let speaking: Bool
            let cycleSeconds: Int
            let allowed: [String]
        }

        private let page = Bundle.main.url(forResource: "living-face", withExtension: "html", subdirectory: "living_face")
        var desired: State?
        var ready = false
        private var applied: State?

        func load(in webView: WKWebView) {
            ready = false
            applied = nil
            if let page { webView.loadFileURL(page, allowingReadAccessTo: page) }
        }

        func apply(to webView: WKWebView) {
            guard ready, let desired, desired != applied,
                  let data = try? JSONEncoder().encode(desired),
                  let input = String(data: data, encoding: .utf8) else { return }
            applied = desired
            webView.evaluateJavaScript("LivingFace.hostState(\(input));", completionHandler: nil)
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            ready = true
            apply(to: webView)
        }

        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { load(in: webView) }

        func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            let target = navigationAction.request.url?.standardizedFileURL
            let allowed = navigationAction.targetFrame?.isMainFrame == true && target != nil && target == page?.standardizedFileURL
            decisionHandler(allowed ? .allow : .cancel)
        }
    }
}
