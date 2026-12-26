import Foundation
import Testing
@testable import DulcetKit

/// A device that was let in with a key of its own, and whose key the server no longer takes.
@MainActor
struct RemovedDeviceTests {
    private let saved = DulcetAccountConnectRequest(serverURL: "https://music.example.invalid", username: "sam", password: "dulcet_dk_1.key@home", allowLocalHTTP: false)
    private let connector = ControlledAccountConnector(), downloads = ControlledDownloadController(onRemove: {})

    /// Launched with its saved account, whose reconnect has just begun.
    private func launched(_ request: DulcetAccountConnectRequest) throws -> (store: DulcetPresentationStore, credentials: SavedServerMemoryCredentials) {
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(request, providerInstanceID: "here", serverIdentity: "")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads))
        if connector.requests.isEmpty { store.submitAccountConnection() }
        #expect(connector.requests == [request])
        return (store, credentials)
    }
    private func fail(_ kind: DulcetAccountFailureKind) {
        connector.complete(.failed(DulcetAccountErrorPresenter.presentation(for: .init(kind: kind, serverName: "Music"))))
    }

    /// A new server at home has no certificate yet: one yes, and nobody types http:// or a port or looks for the switch.
    @Test func aHomeServerWithoutEncryptionIsAskedAboutOnceAndThenSignedInAt() throws {
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: connector, credentialStore: SavedServerMemoryCredentials(), downloadController: downloads))
        store.accountServerURL = "nas"; store.accountUsername = "sam"; store.accountPassword = "a password"
        func found() {
            let words = DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "nas"))
            connector.complete(.failed(.init(kind: words.kind, serverName: words.serverName, title: words.title, message: words.message,
                                             recovery: words.recovery, plainHTTPAddress: "http://nas:4533")))
        }
        store.submitAccountConnection()
        found()
        #expect(store.plainHTTPOffer == "http://nas:4533" && store.snapshot.accountConnection == .idle)
        store.answerPlainHTTPOffer(connect: false)
        #expect(store.plainHTTPOffer == nil && store.accountServerURL == "nas" && store.accountPassword == "a password" && connector.requests.count == 1)
        store.submitAccountConnection()
        found()
        store.answerPlainHTTPOffer(connect: true)
        #expect(connector.requests.last == .init(serverURL: "http://nas:4533", username: "sam", password: "a password", allowLocalHTTP: true))
        #expect(connector.requests.count == 3 && store.plainHTTPOffer == nil && store.snapshot.accountConnection == .connecting)
    }

    /// Whoever adds a second server and says no is back at that form, not at "Not Connected" and Reconnect.
    @Test func noToASecondServerWithoutEncryptionGoesBackToItsForm() throws {
        let saved = DulcetAccountConnectRequest(serverURL: "https://one.example.invalid", username: "sam", password: "one", allowLocalHTTP: false)
        let (store, _) = try launched(saved)
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: "sam", serverIdentity: "one")))
        store.addServer()
        store.accountServerURL = "nas"; store.accountUsername = "sam"; store.accountPassword = "a password"
        store.submitAccountConnection()
        let words = DulcetAccountErrorPresenter.presentation(for: .init(kind: .transportUnreachable, serverName: "nas"))
        connector.complete(.failed(.init(kind: words.kind, serverName: words.serverName, title: words.title, message: words.message,
                                         recovery: words.recovery, plainHTTPAddress: "http://nas:4533")))
        store.answerPlainHTTPOffer(connect: false)
        #expect(store.snapshot.accountConnection == .idle && store.accountServerURL == "nas")
        store.submitAccountConnection()
        store.cancelAccountConnection()
        #expect(store.snapshot.accountConnection == .idle && store.accountServerURL == "nas")
    }

    /// What is saved goes to its own server or nowhere; the same password typed again is the person's word for the new one.
    @Test func aSavedPasswordLooksForItsServerAndATypedOneGoesWhereThePersonSays() throws {
        let saved = DulcetAccountConnectRequest(serverURL: "http://192.0.2.7:4533", username: "sam", password: "a password", allowLocalHTTP: true)
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "home")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads))
        if connector.requests.isEmpty { store.submitAccountConnection() }
        #expect(connector.requests == [saved] && connector.savedIdentities == ["home"])
        fail(.transportUnreachable)
        store.accountServerURL = "http://192.0.2.8:4533"
        store.submitAccountConnection()
        #expect(connector.savedIdentities == ["home", "home"], "Another address is no word for another server")
        fail(.serverIdentityChanged)
        store.accountServerURL = saved.serverURL
        store.submitAccountConnection()
        fail(.serverIdentityChanged)
        #expect(store.accountPassword.isEmpty && store.canTrySavedSignIn && !store.offersSignOutWhileRefused)
        store.accountPassword = "typed and"
        store.accountPassword = ""
        store.submitAccountConnection()
        #expect(connector.requests.last == saved && connector.savedIdentities == ["home", "home", "home", "home"], "Nor is Try Again")
        fail(.serverIdentityChanged)
        store.accountPassword = saved.password
        store.submitAccountConnection()
        #expect(connector.requests.last == saved && connector.savedIdentities == ["home", "home", "home", "home", ""])
    }

    @Test func changingTheNameClearsOnlyTheSavedPassword() throws {
        let request = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: saved.username, password: "one", allowLocalHTTP: false)
        let (store, _) = try launched(request)
        fail(.transportUnreachable)
        store.accountServerURL = "https://other.example.invalid"
        #expect(store.accountPassword == request.password)
        store.accountUsername = "other"
        #expect(store.accountPassword.isEmpty)
        store.accountPassword = "typed"
        store.accountUsername = "corrected"
        #expect(store.accountPassword == "typed")
    }

    /// Whoever read a key on an open network could remove the others with it. Signing out gives up what is kept here, as always.
    @Test func aRemovedDeviceSaysSoAndKeepsItsMusicUntilItSignsOut() async throws {
        let (store, credentials) = try launched(saved)
        fail(.deviceRemoved)
        for _ in 0..<50 { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 0)
        #expect(try credentials.load() == saved)
        guard case .failed(let words) = store.snapshot.accountConnection else { Issue.record("It doesn't say why"); return }
        #expect(words.kind == .deviceRemoved)
        #expect(store.accountServerURL == saved.serverURL && store.accountUsername == "sam" && store.accountPassword.isEmpty)
        #expect(store.offersSignOutWhileRefused)
        store.removeAccount()
        for _ in 0..<500 where (try? credentials.load()) != nil || store.snapshot.accountRemoval == .removing { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 1)
        #expect((try? credentials.load()) == nil)
    }

    @Test func signingOutForgetsTheServerThatWasTriedAgain() async throws {
        let request = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: "sam", password: "old", allowLocalHTTP: false)
        let (store, credentials) = try launched(request)
        store.selectSavedServer("here")
        fail(.invalidCredentials)
        store.removeAccount()
        for _ in 0..<500 where store.snapshot.accountRemoval == .removing { await Task.yield() }
        store.accountServerURL = saved.serverURL
        store.accountUsername = saved.username
        store.accountPassword = "new"
        store.submitAccountConnection()
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: saved.username)))
        #expect(credentials.providerInstanceID != nil && credentials.providerInstanceID != "here")
    }

    /// Removed while the app is open: a page or the connection hears it first, and one look at the server says why.
    @Test(arguments: [DulcetAccountFailureKind.deviceRemoved, .invalidCredentials])
    func aRefusedPageTellsWhatHasToBeDone(_ answer: DulcetAccountFailureKind) throws {
        let credentials = SavedServerMemoryCredentials()
        let saved = answer == .deviceRemoved ? self.saved : DulcetAccountConnectRequest(serverURL: self.saved.serverURL, username: "sam", password: "old", allowLocalHTTP: false)
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "")
        let session = DulcetLibrarySession(factory: nil)
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: connector, credentialStore: credentials, downloadController: downloads, librarySession: session))
        if connector.requests.isEmpty { store.submitAccountConnection() }
        fail(.transportUnreachable)
        let before = connector.requests.count
        session.onSignInRefused?()
        session.onSignInRefused?()
        #expect(connector.requests.count == before + 1 && connector.requests.last == saved)
        fail(answer)
        session.onSignInRefused?()
        #expect(connector.requests.count == before + 1)
        let cause: DulcetConnectionIndicator.Cause = answer == .deviceRemoved ? .deviceRemoved : .signInRefused
        #expect(store.readerConnectionIndicator()?.cause == cause)
        // The field waits for the new password. Typing it doesn't make the refusal go away: the server hasn't been asked again.
        #expect(store.accountPassword.isEmpty && store.canTrySavedSignIn)
        store.accountPassword = "new"
        #expect(store.readerConnectionIndicator()?.cause == cause && !store.canTrySavedSignIn)
        // With nothing typed, Sign In Again tries what is saved once more.
        store.accountPassword = ""
        store.submitAccountConnection()
        #expect(connector.requests.count == before + 2 && connector.requests.last == saved)
    }

    /// Refused on the way to another server, whoever signs out would lose the one in use.
    @Test func aRefusalElsewhereOffersNoSignOutHere() async throws {
        let credentials = SavedServerMemoryCredentials()
        let other = DulcetAccountConnectRequest(serverURL: "https://other.example.invalid", username: "sam", password: "dulcet_dk_9.key@there", allowLocalHTTP: false)
        try credentials.save(other, providerInstanceID: "there", serverIdentity: "")
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads))
        store.selectSavedServer("there")
        #expect(connector.requests.last == other)
        fail(.deviceRemoved)
        #expect(!store.offersSignOutWhileRefused)
        store.removeAccount()
        for _ in 0..<50 { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 0)
        #expect(credentials.savedProviderInstanceIDs.count == 2)
    }

    /// On an open network anybody can make a server seem to say so. Over HTTPS nobody can, and it counts.
    @Test(arguments: ["http://192.0.2.5:4533", "https://music.example.invalid"])
    func aRemovalThatMayBeForgedIsAskedAboutAgain(_ address: String) async throws {
        let credentials = SavedServerMemoryCredentials(), session = DulcetLibrarySession(factory: nil)
        let saved = DulcetAccountConnectRequest(serverURL: address, username: "sam", password: self.saved.password, allowLocalHTTP: true)
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: connector, credentialStore: credentials, downloadController: downloads, librarySession: session))
        if connector.requests.isEmpty { store.submitAccountConnection() }
        fail(.deviceRemoved)
        let before = connector.requests.count, again = address.hasPrefix("http:") ? 1 : 0
        func comeBack() async {
            session.onConnectionEnvironmentChanged?(false, true); session.onConnectionEnvironmentChanged?(true, true)
            for _ in 0..<50 { await Task.yield() }
        }
        await comeBack()
        #expect(connector.requests.count == before + again && store.accountPassword.isEmpty)
        // Asked unseen: away from home nothing answers, and the way out is still there.
        #expect(store.offersSignOutWhileRefused)
        if again == 1 { #expect(connector.requests.last == saved); fail(.transportUnreachable) }
        for _ in 0..<50 { await Task.yield() }
        #expect(store.readerConnectionIndicator()?.cause == .deviceRemoved && store.offersSignOutWhileRefused)
        store.accountPassword = "typed"
        await comeBack()
        #expect(connector.requests.count == before + again && store.accountPassword == "typed")
        store.accountPassword = ""
        await comeBack()
        guard again == 1 else { return }
        // It was no removal after all.
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: "sam")))
        for _ in 0..<50 { await Task.yield() }
        #expect(connector.requests.suffix(2) == [saved, saved] && !store.offersSignOutWhileRefused)
    }

    @Test func cancellingASwitchReconnectsOnlyTheOpenAccount() throws {
        let credentials = SavedServerMemoryCredentials(), session = DulcetLibrarySession(factory: nil)
        let other = DulcetAccountConnectRequest(serverURL: "https://other.example.invalid", username: "other", password: "two", allowLocalHTTP: false)
        try credentials.save(other, providerInstanceID: "there", serverIdentity: "away")
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "home")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(
            connector: connector, credentialStore: credentials, librarySession: session))
        fail(.transportUnreachable)
        store.selectSavedServer("there")
        #expect(connector.requests.last == other)
        store.cancelAccountConnection()
        #expect(store.canSignOut && store.accountFormRequest == saved)
        session.onSavedReconnectRequested?()
        #expect(connector.requests.last == saved && connector.savedIdentities.last == "home")
    }

    @Test func typingTheOpenAccountAfterARefusedSwitchKeepsBothAccounts() throws {
        let credentials = SavedServerMemoryCredentials()
        let other = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: "other", password: "two", allowLocalHTTP: false)
        try credentials.save(other, providerInstanceID: "there")
        try credentials.save(saved, providerInstanceID: "here")
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials))
        store.selectSavedServer("there")
        fail(.invalidCredentials)
        store.accountUsername = saved.username
        store.accountPassword = "new"
        store.submitAccountConnection()
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: saved.username)))
        #expect(store.snapshot.accountConnection.isConnected && store.pendingDownloadRemovalCount == nil)
        #expect(credentials.providerInstanceID == "here")
        #expect(try credentials.load()?.password == "new")
        #expect(try credentials.load(providerInstanceID: "there") == other)
    }

    @Test func aHandoffAfterARefusedSwitchGoesToItsOwnAccount() async throws {
        let credentials = SavedServerMemoryCredentials()
        let other = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: "other", password: "two", allowLocalHTTP: false)
        try credentials.save(other, providerInstanceID: "there")
        try credentials.save(saved, providerInstanceID: "here")
        let policy = DulcetAccountIdentityPolicy(samePrincipal: { $0 == $2 && $1 == $3 }, isReplacement: { _, _ in false },
            joinedAddress: { old, _, new in old.username == new.username ? .same : .another })
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector, credentialStore: credentials, identityPolicy: policy))
        store.selectSavedServer("there")
        fail(.invalidCredentials)
        let joined = await store.besideSaved(saved)
        #expect(joined.savedID == "here")
        store.signIn(joined)
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: saved.username)))
        #expect(store.snapshot.accountConnection.isConnected && store.pendingDownloadRemovalCount == nil)
        #expect(try credentials.load(providerInstanceID: "there") == other)
    }

    /// The other device may know the same server by another address: the music here must neither go nor seem gone.
    @Test(arguments: [(DulcetJoinedAddress.saved, "works"), (.saved, "is busy"), (.saved, "is gone"), (.savedIsPlain, "works"), (.another, "works")])
    func signingInAgainThroughAnotherDeviceKeepsTheMusic(_ address: DulcetJoinedAddress, savedAddress: String) async throws {
        let isBack = address == .saved && savedAddress != "is gone"
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "home")
        let policy = DulcetAccountIdentityPolicy(samePrincipal: { $0 == $2 && $1 == $3 }, isReplacement: { _, _ in false }, joinedAddress: { _, identity, _ in
            #expect(identity == "home")
            return address
        })
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads, identityPolicy: policy)
        var ended: [String] = []
        source.onKeyDropped = { ended.append($0.serverURL) }
        let store = DulcetPresentationStore(source: source)
        if connector.requests.isEmpty { store.submitAccountConnection() }
        fail(.deviceRemoved)
        let new = DulcetAccountConnectRequest(serverURL: "https://music.home.example", username: "sam", password: "dulcet_dk_2.key@home", allowLocalHTTP: false)
        let looking = Task { await store.besideSaved(new) }
        if address == .saved {
            while connector.requests.last?.password != new.password { await Task.yield() }
            #expect(connector.requests.last?.serverURL == saved.serverURL)
            if savedAddress == "works" { connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: "sam"))) }
            else if savedAddress == "is busy" { connector.complete(.failed(.init(kind: .knownServerError, serverName: "Music", title: "", message: "", recovery: "", automaticRetryFloor: .seconds(3)))) }
            else { fail(.transportUnreachable) }
        }
        let place = await looking.value
        #expect(place.request.serverURL == (isBack ? saved.serverURL : new.serverURL) && place.request.password == new.password)
        #expect(place.isAnother == !isBack && place.staysAt == (isBack || address == .another ? nil : saved.serverURL))
        // Something else answers at the saved address by now.
        store.signIn(place)
        fail(.serverIdentityChanged)
        #expect(ended == [new.serverURL], "It ends where it was given")
        store.signIn(place)
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: place.request.serverURL, canonicalUsername: "sam")))
        #expect(store.pendingDownloadRemovalCount == nil && downloads.removeAccountDataCount == 0, "Nobody is asked to give up music")
        #expect(credentials.savedProviderInstanceIDs.count == (isBack ? 1 : 2))
        #expect(try credentials.load()?.password == new.password)
    }

    /// Error 44 can come from anything in front of the server too. Only the password is asked for.
    @Test func anEndedKeyDeletesNothing() async throws {
        let (store, credentials) = try launched(saved)
        fail(.invalidCredentials)
        for _ in 0..<50 { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 0)
        #expect(try credentials.load() == saved)
        guard case .failed(let words) = store.snapshot.accountConnection else { Issue.record("It doesn't say why"); return }
        #expect(words.kind == .invalidCredentials && !words.title.contains("Password"), "Nobody typed one")
        #expect(store.accountServerURL == saved.serverURL && store.accountUsername == "sam" && store.accountPassword.isEmpty, "The key isn't left in the field")
    }

    /// An account with a password never loses anything to that answer.
    @Test func aPasswordAccountIsNeverForgotten() async throws {
        let request = DulcetAccountConnectRequest(serverURL: saved.serverURL, username: "sam", password: "a password", allowLocalHTTP: false)
        let (_, credentials) = try launched(request)
        fail(.deviceRemoved)
        for _ in 0..<50 { await Task.yield() }
        #expect(downloads.removeAccountDataCount == 0)
        #expect(try credentials.load() == request)
    }

    /// The Keychain can fail for one account, or have lost it. What the others hold stays good.
    @Test(arguments: [DulcetCredentialStoreError.unexpectedStatus(-25308), .credentialMissing])
    func anAccountThatCannotBeReadEndsNoOtherKey(_ failure: DulcetCredentialStoreError) throws {
        let credentials = SavedServerMemoryCredentials()
        let other = DulcetAccountConnectRequest(serverURL: "https://other.example.invalid", username: "sam", password: "dulcet_dk_9.key@there", allowLocalHTTP: false)
        try credentials.save(other, providerInstanceID: "there", serverIdentity: "")
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "")
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads)
        var ended: [String] = []
        source.onKeyDropped = { ended.append($0.password) }
        let store = DulcetPresentationStore(source: source)
        if connector.requests.isEmpty { store.submitAccountConnection() }
        credentials.failures["here"] = failure
        store.signIn(.init(.init(serverURL: saved.serverURL, username: "sam", password: "dulcet_dk_2.key@home", allowLocalHTTP: false)))
        fail(.invalidCredentials)
        #expect(!ended.contains(other.password))
        #expect(failure == .credentialMissing || ended.isEmpty)
    }

    /// A key nobody holds would stand in the list of devices, and work.
    @Test func aKeyThatIsNotKeptOrWasReplacedEnds() async throws {
        let credentials = SavedServerMemoryCredentials()
        try credentials.save(saved, providerInstanceID: "here", serverIdentity: "")
        let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials, downloadController: downloads)
        var ended: [String] = []
        source.onKeyDropped = { ended.append($0.password) }
        let store = DulcetPresentationStore(source: source)
        func letIn(_ key: String) {
            store.signIn(.init(.init(serverURL: saved.serverURL, username: "sam", password: key, allowLocalHTTP: false)))
        }
        store.cancelAccountConnection()
        #expect(ended.isEmpty, "The saved one stays, whatever is cancelled")
        letIn("dulcet_dk_2.key@home")
        fail(.transportTimeout)
        #expect(ended.isEmpty, "The server is only out of reach: the same key is tried again")
        store.submitAccountConnection()
        store.cancelAccountConnection()
        #expect(ended == ["dulcet_dk_2.key@home"] && store.accountPassword.isEmpty)
        letIn("dulcet_dk_3.key@home")
        fail(.invalidCredentials)
        #expect(ended.last == "dulcet_dk_3.key@home" && ended.count == 2)
        letIn("dulcet_dk_4.key@home")
        connector.complete(.connected(.init(serverName: "Music", normalizedServerURL: saved.serverURL, canonicalUsername: "sam")))
        #expect(try credentials.load()?.password == "dulcet_dk_4.key@home")
        #expect(ended.last == saved.password && ended.count == 3, "The new one took its place")
    }
}
