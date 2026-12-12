import SharedKit
import StoreKit
import SwiftUI

private enum FacePack: String, CaseIterable, Identifiable {
    case robot = "meow_robot_faces"
    case spirit = "meow_spirit_faces"

    var id: String { rawValue }
    var title: String { self == .robot ? "Robot Faces" : "Spirit Faces" }
    var characters: [LivingFaceCharacter] { self == .robot ? [.volta, .relay] : [.wisp, .emberSpirit] }
    static var productIDs: [String] { allCases.map(\.id) }
}

private extension LivingFaceCharacter {
    var pack: FacePack? { FacePack.allCases.first { $0.characters.contains(self) } }
    static var free: [Self] { allCases.filter { $0.pack == nil } }
}

@MainActor
final class FacePacks: ObservableObject {
    static let shared = FacePacks()

    @Published private(set) var selection: LivingFaceCharacter
    @Published private(set) var takesTurns: Bool
    @Published private(set) var products: [String: Product] = [:]
    @Published private(set) var owned = Set<String>()
    @Published private(set) var loadingProducts = false
    @Published private(set) var purchasing = false
    @Published private(set) var notice: String?
    private var revision = 0
    private var observer: Task<Void, Never>?

    private init() {
        let defaults = UserDefaults.standard
        selection = defaults.string(forKey: "livingFaceSelection").flatMap(LivingFaceCharacter.init(rawValue:)) ?? .meow
        takesTurns = defaults.bool(forKey: "livingFaceTakesTurns")
        observer = Task { [weak self] in
            for await result in Transaction.updates {
                guard let self, case .verified(let transaction) = result,
                      FacePack.productIDs.contains(transaction.productID) else { continue }
                await self.refreshEntitlements()
                await transaction.finish()
            }
        }
        Task { await refreshEntitlements() }
    }

    var availableFaces: Set<LivingFaceCharacter> { Set(LivingFaceCharacter.allCases.filter(canUse)) }
    var activeFace: LivingFaceCharacter { canUse(selection) ? selection : .meow }

    func canUse(_ character: LivingFaceCharacter) -> Bool {
        character.pack.map { owned.contains($0.id) } ?? true
    }

    func choose(_ character: LivingFaceCharacter, turns: Bool) {
        guard canUse(character) else { return }
        selection = character
        takesTurns = turns
        UserDefaults.standard.set(character.rawValue, forKey: "livingFaceSelection")
        UserDefaults.standard.set(turns, forKey: "livingFaceTakesTurns")
    }

    func refreshEntitlements() async {
        revision += 1
        let request = revision
        var entitlements = Set<String>()
        for await result in Transaction.currentEntitlements {
            if case .verified(let transaction) = result, transaction.revocationDate == nil,
               FacePack.productIDs.contains(transaction.productID) {
                entitlements.insert(transaction.productID)
            }
        }
        if revision == request { owned = entitlements }
    }

    func loadProducts() async {
        guard !loadingProducts else { return }
        loadingProducts = true
        defer { loadingProducts = false }
        do {
            let found = try await Product.products(for: FacePack.productIDs)
            products = Dictionary(uniqueKeysWithValues: found.filter { $0.type == .nonConsumable }.map { ($0.id, $0) })
        } catch {
            products = [:]
        }
    }

    func buy(_ product: Product) async {
        guard !purchasing else { return }
        purchasing = true
        notice = nil
        defer { purchasing = false }
        do {
            switch try await product.purchase() {
            case .success(.verified(let transaction)):
                await refreshEntitlements()
                await transaction.finish()
                if !owned.contains(product.id) { notice = "Your purchase is still being verified." }
            case .success(.unverified): notice = "Meowmba couldn’t verify that purchase. Try Restore Purchases."
            case .pending: notice = "This purchase is waiting for approval."
            case .userCancelled: break
            @unknown default: notice = "Meowmba couldn’t finish that purchase."
            }
        } catch {
            notice = "The purchase couldn’t be completed. Please try again."
        }
    }

    func restore() async {
        guard !purchasing else { return }
        purchasing = true
        notice = nil
        defer { purchasing = false }
        do {
            try await AppStore.sync()
            await refreshEntitlements()
            notice = owned.isEmpty ? "No face pack purchases found." : "Your face pack purchases are restored."
        } catch {
            notice = "Purchases couldn’t be restored. Please try again."
        }
    }

    func clearNotice() { notice = nil }
}

@MainActor
final class LivingFaceUI: ObservableObject, @preconcurrency LivingFaceDriver {
    static let shared = LivingFaceUI()
    @Published var pickerPresented = false
    private var onSelect: (() -> Void)?

    func showPicker(onSelect: @escaping () -> Void) {
        self.onSelect = onSelect
        pickerPresented = true
    }

    func finishPicker() {
        onSelect?()
        pickerPresented = false
    }

    func didDismissPicker() { onSelect = nil }

    func makeFaceController() -> UIViewController {
        let controller = UIHostingController(rootView: ActiveLivingFace())
        controller.view.backgroundColor = .clear
        controller.view.isUserInteractionEnabled = false
        return controller
    }

    func updateFaceController(controller: UIViewController, mood: String, speaking: Bool, scale: Float) {
        guard let controller = controller as? UIHostingController<ActiveLivingFace> else { return }
        controller.rootView.mood = LivingFaceMood(rawValue: mood)
        controller.rootView.speaking = speaking
        controller.rootView.scale = scale
    }
}

private struct ActiveLivingFace: View {
    @ObservedObject private var store = FacePacks.shared
    var mood: LivingFaceMood?
    var speaking = false
    var scale: Float = 2

    var body: some View {
        LivingFaceView(character: store.activeFace, mood: mood, speaking: speaking,
                       cycleSeconds: store.takesTurns ? 40 : 0,
                       allowedCharacters: store.availableFaces)
            .scaleEffect(CGFloat(scale / 2))
            .clipped()
            .accessibilityLabel(store.activeFace.displayName)
    }
}

struct LivingFacePicker: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = FacePacks.shared
    @State private var preview: LivingFaceCharacter
    @State private var takesTurns: Bool
    @State private var unlock: FacePack?
    let onSelect: () -> Void

    init(onSelect: @escaping () -> Void) {
        self.onSelect = onSelect
        _preview = State(initialValue: FacePacks.shared.activeFace)
        _takesTurns = State(initialValue: FacePacks.shared.takesTurns)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    LivingFaceView(character: preview, preview: true, allowedCharacters: [preview])
                        .frame(height: 190)
                        .clipShape(RoundedRectangle(cornerRadius: 20))
                        .accessibilityLabel("Animated preview of \(preview.displayName)")
                    HStack {
                        Text(preview.displayName).font(.title2.bold())
                        Spacer()
                        if store.canUse(preview) {
                            Button("Use \(preview.displayName)", action: useFace).buttonStyle(.borderedProminent)
                        } else if let pack = preview.pack {
                            Button { store.clearNotice(); unlock = pack } label: {
                                Label("Unlock", systemImage: "lock")
                            }.buttonStyle(.borderedProminent)
                        }
                    }
                    faceGroup("Free faces", LivingFaceCharacter.free)
                    ForEach(FacePack.allCases) { faceGroup($0.title, $0.characters) }
                    Toggle("Let faces take turns", isOn: $takesTurns)
                    Button("Restore Purchases") { Task { await store.restore() } }.disabled(store.purchasing)
                    if let notice = store.notice { Text(notice).font(.footnote).foregroundStyle(.secondary) }
                }
                .padding()
            }
            .navigationTitle("Living Faces")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
            .sheet(item: $unlock, onDismiss: store.clearNotice) { pack in
                FaceUnlockSheet(pack: pack, character: preview, onUse: useFace)
            }
        }
        .task { await store.refreshEntitlements() }
    }

    private func useFace() {
        store.choose(preview, turns: takesTurns)
        unlock = nil
        onSelect()
    }

    private func faceGroup(_ title: String, _ faces: [LivingFaceCharacter]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.headline)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 138), spacing: 8)], spacing: 8) {
                ForEach(faces) { character in
                    let locked = !store.canUse(character)
                    Button {
                        preview = character
                    } label: {
                        HStack {
                            Text(character.displayName)
                            Spacer(minLength: 4)
                            if locked { Image(systemName: "lock.fill") }
                            else if character == preview { Image(systemName: "checkmark") }
                        }
                        .frame(maxWidth: .infinity, minHeight: 28)
                    }
                    .buttonStyle(.bordered)
                    .accessibilityValue(locked ? "Locked, preview available" : "Available")
                    .accessibilityAddTraits(character == preview ? .isSelected : [])
                }
            }
        }
    }
}

private struct FaceUnlockSheet: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = FacePacks.shared
    let pack: FacePack
    let character: LivingFaceCharacter
    let onUse: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    LivingFaceView(character: character, preview: true, allowedCharacters: [character])
                        .frame(height: 220)
                        .clipShape(RoundedRectangle(cornerRadius: 20))
                        .accessibilityLabel("Animated preview of \(character.displayName)")
                    Text(pack.title).font(.title.bold())
                    Text("Get \(pack.characters.map(\.displayName).joined(separator: " and ")) with one purchase.")
                        .foregroundStyle(.secondary)
                    if store.owned.contains(pack.id) {
                        Button("Use \(character.displayName)", action: onUse).buttonStyle(.borderedProminent)
                    } else if let product = store.products[pack.id] {
                        Button("Unlock for \(product.displayPrice)") { Task { await store.buy(product) } }
                            .buttonStyle(.borderedProminent)
                            .disabled(store.purchasing)
                    } else if store.loadingProducts {
                        ProgressView("Checking availability…")
                    } else {
                        Text("This pack isn’t available to buy right now.").foregroundStyle(.secondary)
                        Button("Check again") { Task { await store.loadProducts() } }
                    }
                    Button("Restore Purchases") { Task { await store.restore() } }.disabled(store.purchasing)
                    if let notice = store.notice { Text(notice).font(.footnote).foregroundStyle(.secondary) }
                }
                .padding()
            }
            .navigationTitle("Unlock Face Pack")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
        }
        .task { await store.loadProducts() }
    }
}
