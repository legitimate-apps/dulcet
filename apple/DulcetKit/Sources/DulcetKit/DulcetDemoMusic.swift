#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

/// Our demo server, for people who have none yet. Its address is used only when somebody taps "Try with Demo Music":
/// the address field stays empty, and no build connects anywhere by itself (spec §22.3).
enum DulcetDemoMusic {
    static let host = "dulcet-demo.legitimateapps.com"
    static var serverURL: String { "https://" + host }

    enum Refusal: Error { case full, unreachable }
    struct Guest: Decodable, Sendable { let username: String; let password: String }

    /// The reviewers' account on the same server is an ordinary one.
    static func isGuest(serverURL: String, username: String?) -> Bool {
        username?.hasPrefix("guest-") == true && URL(string: serverURL)?.host() == host
    }

    /// An account of one's own on it. The answer holds a password, so nothing of it is kept or logged here.
    static func newGuest() async throws -> Guest {
        var request = URLRequest(url: URL(string: serverURL + "/guest")!, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.httpMethod = "POST"
        let session = URLSession(configuration: .ephemeral)
        defer { session.finishTasksAndInvalidate() }
        guard let (data, response) = try? await session.data(for: request), let status = (response as? HTTPURLResponse)?.statusCode else { throw Refusal.unreachable }
        guard status == 200, let guest = try? JSONDecoder().decode(Guest.self, from: data) else { throw status == 503 || status == 429 ? Refusal.full : .unreachable }
        return guest
    }
}

extension DulcetPresentationStore {
    /// Whoever is signed in here, on the way in, or saved and not reached just now, is a guest of the demo.
    var isDemoGuest: Bool {
        switch snapshot.accountConnection {
        case let .connected(account): DulcetDemoMusic.isGuest(serverURL: account.normalizedServerURL, username: account.canonicalUsername)
        case .connecting: formIsGuest || savedIsGuest
        case .idle, .saved, .failed: savedIsGuest
        }
    }

    private var savedIsGuest: Bool {
        savedServers.contains { $0.isActive && DulcetDemoMusic.isGuest(serverURL: $0.serverURL, username: $0.username) }
    }

    private var formIsGuest: Bool { DulcetDemoMusic.isGuest(serverURL: accountServerURL, username: accountUsername) }

    /// The guest's name and our address were never typed here, so an attempt that came to nothing leaves the fields empty.
    func emptyDemoFields() {
        guard formIsGuest, !savedIsGuest else { return }
        fillIn(DulcetAccountConnectRequest.empty)
    }

    /// Nobody is signed in and nothing is on its way.
    private var canStartDemo: Bool {
        switch snapshot.accountConnection { case .idle, .failed: snapshot.accountRemoval == .idle; case .saved, .connecting, .connected: false }
    }

    func startDemo() async throws {
        let form = accountFormRequest, pages = accountPagesClosed
        let guest = try await DulcetDemoMusic.newGuest()
        // Somebody may have signed in to their own server in the meantime, or gone back to the account they have here.
        guard !Task.isCancelled, canStartDemo, accountFormRequest == form,
              savedServers.isEmpty || accountPagesClosed == pages else { return }
        submitDemo(.init(serverURL: DulcetDemoMusic.serverURL, username: guest.username, password: guest.password, allowLocalHTTP: false))
        while true {
            try? await Task.sleep(for: .milliseconds(100))
            switch snapshot.accountConnection {
            case .connecting: continue
            // Straight to the music, not to the account page the sign-in runs on.
            case .connected: if isDemoGuest { selectDestination(.listenNow); demosBegun += 1 }; return
            // The account page says why.
            case .idle, .saved, .failed: emptyDemoFields(); return
            }
        }
    }
}

/// "Try with Demo Music", with what went wrong under it.
struct DulcetDemoButton: View {
    let store: DulcetPresentationStore
    var fillsRow = false
    var note: String?
    @State private var asking = false
    @State private var refusal: DulcetDemoMusic.Refusal?

    private var line: String? {
        switch refusal { case .full: DulcetStrings.demoFull; case .unreachable: DulcetStrings.demoUnreachable; case nil: note }
    }

    var body: some View {
        VStack(alignment: fillsRow ? .leading : .center, spacing: DulcetSpacing.xs) {
            Button {
                asking = true; refusal = nil
                Task {
                    defer { asking = false }
                    do { try await store.startDemo() } catch { refusal = error as? DulcetDemoMusic.Refusal ?? .unreachable }
                }
            } label: {
                HStack(spacing: DulcetSpacing.xs) {
                    Text(DulcetStrings.demoTry)
                    if asking { ProgressView().controlSize(.small) }
                }
                .frame(maxWidth: fillsRow ? .infinity : nil, alignment: .leading)
                .contentShape(Rectangle())
            }
            .disabled(asking)
            .accessibilityIdentifier("dulcet.demo.try")
            if let line {
                Text(line).font(.footnote).dulcetForeground(.secondaryTextOnWindow).multilineTextAlignment(fillsRow ? .leading : .center)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("dulcet.demo.note")
            }
        }
    }
}

/// Ends the demo, with everything it left here, and shows the sign-in page.
struct DulcetDemoEndButton: View {
    let store: DulcetPresentationStore
    var body: some View {
        Button(DulcetStrings.demoEnd) { store.navigate(to: .settings); store.leaveDemo() }
            .accessibilityIdentifier("dulcet.demo.end")
    }
}
#endif
