#if os(iOS) || os(macOS)
import Observation
import SwiftUI

public enum DulcetServerAdminProblem: String, Error, Sendable {
    /// The server didn't take the password the app has.
    case passwordNeeded
    /// The connection isn't encrypted, so the password goes only when the person types it.
    case unencrypted
    case notAllowed
    /// Set where the server is started.
    case setAtStart
    case busy
    case unreachable
    case refused
}

public struct DulcetServerPerson: Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let isAdmin: Bool
    /// Nil from a server that doesn't have the permission yet.
    public var publishesPlaylists: Bool?

    public init(id: String, name: String, isAdmin: Bool, publishesPlaylists: Bool?) {
        self.id = id; self.name = name; self.isAdmin = isAdmin; self.publishesPlaylists = publishesPlaylists
    }
}

public struct DulcetServerLidarr: Hashable, Sendable {
    public var url: String?
    public var hasKey: Bool
    public var rootFolder: String?
    public var qualityProfile: Int?
    public var metadataProfile: Int?
    public var setAtStart: Bool
    /// The server can hand requests over with what it has.
    var isComplete: Bool { url != nil && hasKey && rootFolder != nil && qualityProfile != nil && metadataProfile != nil }

    public init(url: String?, hasKey: Bool, rootFolder: String?, qualityProfile: Int?, metadataProfile: Int?, setAtStart: Bool) {
        self.url = url; self.hasKey = hasKey; self.rootFolder = rootFolder; self.qualityProfile = qualityProfile
        self.metadataProfile = metadataProfile; self.setAtStart = setAtStart
    }
}

/// A requested album the server can't tell for certain.
public struct DulcetServerUnmatchedAlbum: Identifiable, Hashable, Sendable {
    public let id: String
    public let title: String
    public let artist: String?
    public init(id: String, title: String, artist: String?) { self.id = id; self.title = title; self.artist = artist }

    /// MusicBrainz's search for it, by title and artist.
    var search: URL? {
        var parts = URLComponents(string: "https://musicbrainz.org/search")
        parts?.queryItems = [.init(name: "query", value: [title, artist].compactMap { $0 }.joined(separator: " ")), .init(name: "type", value: "release_group")]
        return parts?.url
    }

    /// The album's id in a pasted MusicBrainz link, or on its own. A link to something else has none.
    static func releaseGroup(in typed: String) -> String? {
        let typed = typed.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let id = typed.contains("/") ? typed.components(separatedBy: "/release-group/").dropFirst().first.map { String($0.prefix(36)) } : typed
        return id.flatMap { UUID(uuidString: $0) == nil ? nil : $0 }
    }
}

public struct DulcetServerAdminState: Hashable, Sendable {
    /// `off`, `lidarr`, `worker`, or one a later server adds; nil where the server takes no requests.
    public var deliversTo: String?
    /// An administrator lets each request go; kept as it is.
    public var approval: Bool
    public var deliverySetAtStart: Bool
    public var lidarr: DulcetServerLidarr?
    public var people: [DulcetServerPerson]
    public var unmatched: [DulcetServerUnmatchedAlbum]

    public init(deliversTo: String?, approval: Bool, deliverySetAtStart: Bool, lidarr: DulcetServerLidarr?, people: [DulcetServerPerson],
                unmatched: [DulcetServerUnmatchedAlbum] = []) {
        self.deliversTo = deliversTo; self.approval = approval; self.deliverySetAtStart = deliverySetAtStart
        self.lidarr = lidarr; self.people = people; self.unmatched = unmatched
    }
}

public struct DulcetServerProfile: Identifiable, Hashable, Sendable {
    public let id: Int
    public let name: String
    public init(id: Int, name: String) { self.id = id; self.name = name }
}

public struct DulcetServerLidarrTest: Hashable, Sendable {
    /// Nil when it works; otherwise the server's own word for what doesn't.
    public let problem: String?
    public let folders: [String]
    public let qualities: [DulcetServerProfile]
    public let metadata: [DulcetServerProfile]
    public init(problem: String?, folders: [String], qualities: [DulcetServerProfile], metadata: [DulcetServerProfile]) {
        self.problem = problem; self.folders = folders; self.qualities = qualities; self.metadata = metadata
    }
}

/// What is nil keeps its stored value on the server.
public struct DulcetServerLidarrChange: Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var url: String?
    public var key: String?
    public var folder: String?
    public var quality: Int?
    public var metadata: Int?
    public var description: String { "DulcetServerLidarrChange(<redacted>)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// Dulcet API's administrator calls for one account. Each throws a ``DulcetServerAdminProblem``.
@MainActor
public protocol DulcetServerAdministering: AnyObject {
    func available() async -> Bool
    func signIn(password: String) async throws
    func load() async throws -> DulcetServerAdminState
    func setDelivery(to: String, approval: Bool) async throws -> DulcetServerAdminState
    func testLidarr(_ change: DulcetServerLidarrChange) async throws -> DulcetServerLidarrTest
    func connectLidarr(_ change: DulcetServerLidarrChange, approval: Bool) async throws -> DulcetServerAdminState
    func setPublishesPlaylists(_ on: Bool, userID: String) async throws -> DulcetServerPerson
    func setAlbum(_ releaseGroup: String, wishID: String) async throws -> DulcetServerAdminState
    func close()
    /// Instead of `close`, for an account being removed: ends its session on the server too, without anyone waiting.
    func end()
}

@MainActor @Observable
public final class DulcetServerAdminModel {
    /// The account now signed in, by a name that changes with its credentials, and how to reach it.
    public struct Account {
        let id: String
        let open: @MainActor () -> any DulcetServerAdministering
        public init(id: String, open: @escaping @MainActor () -> any DulcetServerAdministering) { self.id = id; self.open = open }
    }

    public private(set) var isAvailable = false
    private(set) var state: DulcetServerAdminState?
    private(set) var problem: DulcetServerAdminProblem?
    private(set) var isWorking = false
    var asksPassword = false
    /// The password isn't sent by itself, because this connection could be read along the way.
    private(set) var isUnencrypted = false

    // What the Lidarr rows hold while they are typed.
    var picked = "off"
    var address = ""
    var key = ""
    private(set) var lidarrTest: DulcetServerLidarrTest?
    var folder: String?
    var quality: Int?
    var metadata: Int?

    @ObservationIgnored private let account: @MainActor () -> Account?
    @ObservationIgnored private var openedID: String?
    @ObservationIgnored private var server: (any DulcetServerAdministering)?

    public init(account: @escaping @MainActor () -> Account?) { self.account = account }

    /// Settings opened, or the account changed: is there anything to administer?
    func look() async {
        let now = account()
        if now?.id != openedID {
            server?.close()
            server = now?.open()
            openedID = now?.id
            isAvailable = false; state = nil; problem = nil; asksPassword = false; isUnencrypted = false; lidarrTest = nil; key = ""
        }
        guard let server, !isAvailable else { return }
        let available = await server.available()
        if self.server === server { isAvailable = available }
    }

    /// The account is being removed.
    public func end() {
        let now = account()
        if now?.id != openedID { server?.close(); server = now?.open() }
        server?.end()
        server = nil; openedID = nil; isAvailable = false; state = nil
    }

    func load() async {
        await run { try await $0.load() }
    }

    func signIn(_ password: String) async {
        guard let server, !password.isEmpty else { return }
        isWorking = true
        defer { isWorking = false }
        do {
            try await server.signIn(password: password)
            guard self.server === server else { return }
            isWorking = false
            await load()
        } catch { fail(error, from: server) }
    }

    /// Lidarr is on once it is connected; the others at once.
    func pick(_ choice: String) async {
        picked = choice; problem = nil; lidarrTest = nil
        guard let state, choice != state.deliversTo, choice != "lidarr" || state.lidarr?.isComplete == true else { return }
        await run { try await $0.setDelivery(to: choice, approval: state.approval) }
        if problem != nil, let to = self.state?.deliversTo { picked = to }
    }

    /// Tries what is typed. When it works and nothing is left to choose, it is kept and switched on.
    func connect() async {
        guard let server, !isWorking else { return }
        isWorking = true; problem = nil
        do {
            var change = change
            let test = try await server.testLidarr(change)
            guard self.server === server else { return }
            lidarrTest = test
            if test.problem == nil, let state {
                folder = [folder, state.lidarr?.rootFolder].compactMap { $0 }.first(where: test.folders.contains) ?? test.folders.first
                quality = Self.choice(quality ?? state.lidarr?.qualityProfile, test.qualities)
                metadata = Self.choice(metadata ?? state.lidarr?.metadataProfile, test.metadata)
                change.folder = folder; change.quality = quality; change.metadata = metadata
                isWorking = false
                if state.lidarr?.setAtStart == true { change = DulcetServerLidarrChange() }
                await run { try await $0.connectLidarr(change, approval: state.approval) }
                return
            }
        } catch { fail(error, from: server) }
        isWorking = false
    }

    /// A folder or profile chosen after connecting.
    func keepChoices() async {
        guard let state, state.lidarr?.isComplete == true else { return }
        let change = DulcetServerLidarrChange(folder: folder, quality: quality, metadata: metadata)
        await run { try await $0.connectLidarr(change, approval: state.approval) }
    }

    func setPublishes(_ on: Bool, person: DulcetServerPerson) async {
        guard let server, let index = state?.people.firstIndex(where: { $0.id == person.id }) else { return }
        problem = nil
        state?.people[index].publishesPlaylists = on
        do {
            let answer = try await server.setPublishesPlaylists(on, userID: person.id)
            replace(answer, in: server)
        } catch {
            replace(person, in: server)
            fail(error, from: server)
        }
    }

    func setAlbum(_ releaseGroup: String, for album: DulcetServerUnmatchedAlbum) async {
        await run { try await $0.setAlbum(releaseGroup, wishID: album.id) }
    }

    private func replace(_ person: DulcetServerPerson, in server: any DulcetServerAdministering) {
        guard self.server === server, let index = state?.people.firstIndex(where: { $0.id == person.id }) else { return }
        state?.people[index] = person
    }

    private var change: DulcetServerLidarrChange {
        let typed = address.trimmingCharacters(in: .whitespaces)
        let typedKey = key.trimmingCharacters(in: .whitespacesAndNewlines)
        return DulcetServerLidarrChange(url: typed.isEmpty || typed == state?.lidarr?.url ? nil : typed, key: typedKey.isEmpty ? nil : typedKey)
    }

    private static func choice(_ wanted: Int?, _ among: [DulcetServerProfile]) -> Int? {
        among.first { $0.id == wanted }?.id ?? among.first?.id
    }

    private func run(_ work: @MainActor (any DulcetServerAdministering) async throws -> DulcetServerAdminState) async {
        guard let server, !isWorking else { return }
        isWorking = true; problem = nil
        defer { isWorking = false }
        do {
            let answer = try await work(server)
            guard self.server === server else { return }
            state = answer
            picked = answer.deliversTo ?? "off"
            address = answer.lidarr?.url ?? address
            key = ""
            folder = answer.lidarr?.rootFolder; quality = answer.lidarr?.qualityProfile; metadata = answer.lidarr?.metadataProfile
        } catch { fail(error, from: server) }
    }

    private func fail(_ error: any Error, from server: any DulcetServerAdministering) {
        guard self.server === server else { return }
        let problem = error as? DulcetServerAdminProblem ?? .refused
        self.problem = problem
        if problem == .unencrypted { isUnencrypted = true }
        if problem.needsPassword { asksPassword = true }
    }
}

extension DulcetServerAdminProblem {
    var needsPassword: Bool { self == .passwordNeeded || self == .unencrypted }
    var text: String {
        switch self {
        case .passwordNeeded, .unencrypted: DulcetStrings.serverProblemPassword
        case .notAllowed: DulcetStrings.serverProblemNotAllowed
        case .setAtStart: DulcetStrings.serverProblemSetAtStart
        case .busy: DulcetStrings.serverProblemBusy
        case .unreachable: DulcetStrings.serverProblemUnreachable
        case .refused: DulcetStrings.serverProblemRefused
        }
    }
}

extension DulcetServerLidarrTest {
    /// One line, whatever word a later server uses.
    var line: String {
        switch problem {
        case nil: DulcetStrings.lidarrConnected
        case "refused-key": DulcetStrings.lidarrWrongKey
        case "not-lidarr": DulcetStrings.lidarrNotLidarr
        case "too-old": DulcetStrings.lidarrTooOld
        case "no-recycle-bin": DulcetStrings.lidarrNoRecycleBin
        case "unreachable": DulcetStrings.lidarrNoAnswer
        default: DulcetStrings.serverProblemRefused
        }
    }
}

/// Asks once per account whether there is a server to administer, while Settings is open.
struct DulcetServerAdminLook: ViewModifier {
    let store: DulcetPresentationStore
    private var account: String? {
        if case let .connected(account) = store.snapshot.accountConnection { account.normalizedServerURL + "\n" + (account.canonicalUsername ?? "") } else { nil }
    }
    func body(content: Content) -> some View {
        content.task(id: account) { await store.serverAdmin?.look() }
            .task(id: store.librarySession?.readerGeneration) { await store.librarySession?.streamingServices?.refresh() }
    }
}

/// Settings > Server, for an administrator of a Dulcet Server.
struct DulcetServerAdminPage: View {
    @Bindable var model: DulcetServerAdminModel
    @State private var password = ""
    @State private var unmatched: DulcetServerUnmatchedAlbum?
    @State private var link = ""
    @FocusState private var isTyping: Bool
    @Environment(\.openURL) private var openURL

    var body: some View {
        Form {
            if let state = model.state {
                if state.deliversTo != nil { requests(state) }
                if model.picked == "lidarr" { lidarr(state) }
                if !state.unmatched.isEmpty {
                    Section(DulcetStrings.serverUnmatched) { ForEach(state.unmatched) { needsAlbum($0) } }
                }
                let people = state.people.filter { $0.publishesPlaylists != nil }
                if !people.isEmpty {
                    Section(DulcetStrings.serverPeople) { ForEach(people) { person($0) } }
                }
            }
        }
        .formStyle(.grouped)
        .overlay {
            if model.state == nil {
                if let problem = model.problem, !model.isWorking {
                    ContentUnavailableView {
                        Label(problem.text, systemImage: "server.rack")
                    } actions: {
                        Button(problem.needsPassword ? DulcetStrings.signIn : DulcetStrings.tryAgain) {
                            if problem.needsPassword { model.asksPassword = true } else { Task { await model.load() } }
                        }
                    }
                } else {
                    ProgressView()
                }
            }
        }
        .dulcetNavigationTitle(DulcetStrings.serverSettings)
        .accessibilityIdentifier("dulcet.settings.server")
        .modifier(DulcetAccountSheetClose(pushed: true))
        .task { await model.load() }
        .alert(DulcetStrings.serverPasswordTitle, isPresented: $model.asksPassword) {
            SecureField(DulcetStrings.password, text: $password)
            Button(DulcetStrings.signIn) { let typed = password; password = ""; Task { await model.signIn(typed) } }
            Button(DulcetStrings.cancel, role: .cancel) { password = "" }
        } message: {
            if model.isUnencrypted { Text(DulcetStrings.serverUnencrypted) }
        }
        .dulcetAlertTakesTyping(model.asksPassword)
        .alert(unmatched?.title ?? DulcetStrings.serverAlbumLink, isPresented: Binding(get: { unmatched != nil }, set: { if !$0 { unmatched = nil } }), presenting: unmatched) { album in
            TextField(DulcetStrings.serverAlbumLink, text: $link).autocorrectionDisabled()
            Button(DulcetStrings.serverAlbumUse) {
                if let id = DulcetServerUnmatchedAlbum.releaseGroup(in: link) { Task { await model.setAlbum(id, for: album) } }
            }
            .disabled(DulcetServerUnmatchedAlbum.releaseGroup(in: link) == nil)
            if let search = album.search { Button(DulcetStrings.serverAlbumSearch) { openURL(search) } }
            Button(DulcetStrings.cancel, role: .cancel) {}
        } message: { album in
            if let artist = album.artist { Text(artist) }
        }
        .dulcetAlertTakesTyping(unmatched != nil)
    }

    private func needsAlbum(_ album: DulcetServerUnmatchedAlbum) -> some View {
        Button { link = ""; unmatched = album } label: {
            VStack(alignment: .leading, spacing: 0) {
                Text(album.title).dulcetForeground(.primaryTextOnWindow)
                if let artist = album.artist { Text(artist).font(.subheadline).dulcetForeground(.secondaryTextOnWindow) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .disabled(model.isWorking)
        .accessibilityIdentifier("dulcet.server.unmatched.\(album.id)")
    }

    private func requests(_ state: DulcetServerAdminState) -> some View {
        Section(DulcetStrings.serverRequests) {
            Picker(DulcetStrings.serverSendTo, selection: Binding(get: { model.picked }, set: { choice in Task { await model.pick(choice) } })) {
                Text(DulcetStrings.serverSendOff).tag("off")
                Text(DulcetStrings.lidarr).tag("lidarr")
                Text(DulcetStrings.serverSendProgram).tag("worker")
                if !["off", "lidarr", "worker"].contains(model.picked) { Text(model.picked).tag(model.picked) }
            }
            .disabled(state.deliverySetAtStart || model.isWorking)
            .accessibilityIdentifier("dulcet.server.requests")
            if state.deliverySetAtStart {
                Text(DulcetStrings.serverProblemSetAtStart).dulcetForeground(.secondaryTextOnWindow)
            } else if let problem = model.problem, model.picked != "lidarr" || model.lidarrTest == nil {
                line(problem.text, good: false)
            }
        }
    }

    @ViewBuilder private func lidarr(_ state: DulcetServerAdminState) -> some View {
        let fixed = state.lidarr?.setAtStart == true
        Section(DulcetStrings.lidarr) {
            LabeledContent(DulcetStrings.lidarrAddress) {
                TextField(DulcetStrings.lidarrAddress, text: $model.address, prompt: Text(verbatim: "http://"))
                    .autocorrectionDisabled()
#if os(iOS)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
#endif
                    .modifier(DulcetServerField(typing: $isTyping, isFixed: fixed))
                    .accessibilityIdentifier("dulcet.server.lidarr.address")
            }
            LabeledContent(DulcetStrings.lidarrKey) {
                SecureField(DulcetStrings.lidarrKey, text: $model.key, prompt: Text(verbatim: state.lidarr?.hasKey == true ? "••••••••" : ""))
                    .modifier(DulcetServerField(typing: $isTyping, isFixed: fixed))
                    .accessibilityIdentifier("dulcet.server.lidarr.key")
            }
            if let test = model.lidarrTest, test.problem == nil {
                if test.folders.count > 1 {
                    Picker(DulcetStrings.lidarrFolder, selection: choice(\.folder)) {
                        ForEach(test.folders, id: \.self) { Text($0).tag(String?.some($0)) }
                    }
                }
                if test.qualities.count > 1 { profiles(DulcetStrings.lidarrQuality, test.qualities, choice(\.quality)) }
                if test.metadata.count > 1 { profiles(DulcetStrings.lidarrMetadata, test.metadata, choice(\.metadata)) }
            }
            HStack {
                Button(state.lidarr?.isComplete == true ? DulcetStrings.lidarrTest : DulcetStrings.lidarrConnect) { isTyping = false; Task { await model.connect() } }
                    .disabled(model.isWorking || model.address.trimmingCharacters(in: .whitespaces).isEmpty)
                    .accessibilityIdentifier("dulcet.server.lidarr.connect")
                Spacer()
                if model.isWorking {
                    ProgressView().controlSize(.small)
                } else if let test = model.lidarrTest {
                    line(test.line, good: test.problem == nil)
                }
            }
        }
    }

    private func choice<Value>(_ path: ReferenceWritableKeyPath<DulcetServerAdminModel, Value>) -> Binding<Value> {
        Binding(get: { model[keyPath: path] }, set: { model[keyPath: path] = $0; Task { await model.keepChoices() } })
    }

    private func profiles(_ title: String, _ all: [DulcetServerProfile], _ selection: Binding<Int?>) -> some View {
        Picker(title, selection: selection) { ForEach(all) { Text($0.name).tag(Int?.some($0.id)) } }
    }

    private func line(_ text: String, good: Bool) -> some View {
        Label(text, systemImage: good ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
            .font(.subheadline)
            .dulcetForeground(good ? .onlineIconOnWindow : .secondaryTextOnWindow)
            .accessibilityIdentifier("dulcet.server.result")
    }

    private func person(_ person: DulcetServerPerson) -> some View {
        Toggle(person.name, isOn: Binding(get: { person.publishesPlaylists == true }, set: { on in Task { await model.setPublishes(on, person: person) } }))
            .disabled(person.isAdmin)
            .accessibilityIdentifier("dulcet.server.person.\(person.id)")
    }
}

/// What is typed stands at the end of its row, like the choices below it; the row says what it is.
private struct DulcetServerField: ViewModifier {
    let typing: FocusState<Bool>.Binding
    let isFixed: Bool
    func body(content: Content) -> some View {
        content.labelsHidden().multilineTextAlignment(.trailing).focused(typing).disabled(isFixed)
    }
}
#endif
