#if os(iOS)
import CarPlay
import DulcetKit
import Observation
import OSLog
import UIKit

/// CarPlay connects to the same production store as the phone scene. No second player or account.
@MainActor
final class DulcetCarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate,
    CPInterfaceControllerDelegate, CPTabBarTemplateDelegate, CPNowPlayingTemplateObserver {
    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "dulcet", category: "CarPlay")
    fileprivate var controller: CPInterfaceController?
    private var isInFront = false
    /// One per list template, for as long as the template is on the screen's stack.
    private var lists: [ObjectIdentifier: any DulcetCarPlayPage] = [:]
    /// The first tab, and whether it shows both libraries.
    private var library: CPListTemplate?
    private var showsBoth: Bool?
    private var queue: CPListTemplate?
    private var shownQueue: [String] = []
    fileprivate var actions: DulcetSystemActions { .shared }

    func templateApplicationScene(_ templateApplicationScene: CPTemplateApplicationScene, didConnect interfaceController: CPInterfaceController) {
        controller = interfaceController
        interfaceController.delegate = self
        let library = CPListTemplate(title: "Library", sections: [])
        self.library = library
        observeLibrary()
        let radio = DulcetCarPlayRadio(owner: self)
        lists[ObjectIdentifier(radio.template)] = radio
        let playlists = list("Playlists", query: .playlists, isTab: true)
        let recent = list("Recently Played", query: .albums(.recent), isTab: true)
        tab(library, "Library", symbol: "music.note.list")
        tab(playlists, "Playlists", symbol: "music.note.square.stack")
        tab(radio.template, "Radio", symbol: "dot.radiowaves.left.and.right")
        tab(recent, "Recently Played", symbol: "clock")
        let tabs = [library, playlists, radio.template, recent]
        let root = CPTabBarTemplate(templates: tabs)
        root.delegate = self
        interfaceController.setRootTemplate(root, animated: false) { [weak self] succeeded, _ in
            if !succeeded { self?.controller = nil }
        }
        let playing = CPNowPlayingTemplate.shared
        playing.add(self)
        playing.isUpNextButtonEnabled = true
        playing.isAlbumArtistButtonEnabled = true
        observePlayer()
        // A car can connect with another app on its screen.
        let state = templateApplicationScene.activationState
        Self.log.notice("car connected state=\(state.rawValue, privacy: .public) front=\(self.isInFront, privacy: .public)")
        if isInFront || state == .foregroundActive || state == .foregroundInactive { cameToFront() }
    }

    func sceneWillEnterForeground(_ scene: UIScene) { cameToFront() }
    func sceneDidBecomeActive(_ scene: UIScene) { cameToFront() }
    func sceneDidEnterBackground(_ scene: UIScene) {
        isInFront = false
        actions.store?.librarySession?.setInFrontInCar(false)
    }

    /// With the phone locked nothing else says that somebody looks at the app, and the server wouldn't be asked.
    private func cameToFront() {
        isInFront = true
        tellInFront()
        if let store = actions.store { tellFailure(store.playbackFailureWords) }
    }

    private func tellInFront() {
        guard isInFront, controller != nil else { return }
        guard let session = actions.store?.librarySession else {
            // The car can open the app before the phone's own scene has made the store.
            Task { [weak self] in try? await Task.sleep(for: .milliseconds(100)); self?.tellInFront() }
            return
        }
        session.setInFrontInCar(true)
    }

    /// Named in full: `didDisconnect` compiles, matches nothing in the protocol and is never called.
    func templateApplicationScene(_ templateApplicationScene: CPTemplateApplicationScene, didDisconnectInterfaceController interfaceController: CPInterfaceController) {
        isInFront = false
        actions.store?.librarySession?.setInFrontInCar(false)
        CPNowPlayingTemplate.shared.remove(self)
        lists.values.forEach { $0.close() }
        lists = [:]
        queue = nil
        library = nil
        showsBoth = nil
        controller = nil
    }

    // MARK: Lists

    /// My Library and Server Library under their names, as on the phone. Only the server's music where
    /// the person keeps nothing of their own.
    private func observeLibrary() {
        guard let library else { return }
        let both = withObservationTracking {
            guard let mine = actions.store?.librarySession?.myLibrary, mine.availability != .unknown else { return showsBoth ?? true }
            return mine.availability == .available && !mine.unfilteredSongs.isEmpty
        } onChange: { [weak self] in
            Task { @MainActor in self?.observeLibrary() }
        }
        // The car can open the app before the phone's own scene has made the store.
        if actions.store == nil { Task { [weak self] in try? await Task.sleep(for: .milliseconds(100)); self?.observeLibrary() } }
        guard both != showsBoth else { return }
        showsBoth = both
        let kept = [
            folder("Downloaded", symbol: "arrow.down.circle", query: .downloadedAlbums),
            folder("Favorites", symbol: "heart", query: .favourites)
        ]
        let server = [
            action("Shuffle", symbol: "shuffle") { [weak self] in try await self?.startPlaying { try await $0.shuffleServerLibrary() } },
            folder("Artists", symbol: "music.mic", query: .artists),
            folder("Albums", symbol: "square.stack", query: .allAlbums),
            folder("Songs", symbol: "music.note", query: .songs),
            folder("Genres", symbol: "guitars", query: .genres),
            folder("Recently Added", symbol: "sparkles", query: .albums(.newest))
        ]
        guard both else { return library.updateSections([CPListSection(items: server + kept)]) }
        library.updateSections([
            CPListSection(items: [
                action("Shuffle", symbol: "shuffle") { [weak self] in try await self?.startPlaying { try await $0.shuffleLibrary() } },
                folder("Artists", symbol: "music.mic", query: .artists, local: \.unfilteredArtists),
                folder("Albums", symbol: "square.stack", query: .allAlbums, local: \.unfilteredAlbums),
                folder("Songs", symbol: "music.note", query: .songs, local: \.unfilteredSongs)
            ] + kept, header: "My Library", sectionIndexTitle: nil),
            CPListSection(items: server, header: "Server Library", sectionIndexTitle: nil)
        ])
    }

    private func tab(_ template: CPListTemplate, _ title: String, symbol: String) {
        template.tabTitle = title
        template.tabImage = UIImage(systemName: symbol) ?? UIImage(systemName: "music.note.list")
    }

    private func list(_ title: String, query: DulcetLibraryQuery,
                      local: KeyPath<DulcetMyLibrarySnapshot, [DulcetReaderItem]>? = nil, inFolder folder: String? = nil,
                      cover: DulcetArtwork? = nil, isTab: Bool = false) -> CPListTemplate {
        let list = DulcetCarPlayList(title: title, query: query, local: local, folder: folder, cover: cover, isTab: isTab, owner: self)
        lists[ObjectIdentifier(list.template)] = list
        return list.template
    }

    private func folder(_ title: String, symbol: String, query: DulcetLibraryQuery,
                        local: KeyPath<DulcetMyLibrarySnapshot, [DulcetReaderItem]>? = nil) -> CPListItem {
        let item = action(title, symbol: symbol) { [weak self] in
            guard let self else { return }
            self.push(self.list(title, query: query, local: local))
        }
        item.accessoryType = .disclosureIndicator
        return item
    }

    /// The row shows CarPlay's own spinner until the work is done.
    fileprivate func action(_ title: String, symbol: String, perform: @escaping @MainActor () async throws -> Void) -> CPListItem {
        let item = CPListItem(text: title, detailText: nil, image: UIImage(systemName: symbol))
        item.handler = { [weak self] _, completion in
            Task {
                do { try await perform() } catch { self?.show(error) }
                completion()
            }
        }
        return item
    }

    /// From Downloaded, an album opens with only its songs on this phone, as it does there.
    fileprivate func open(_ item: DulcetReaderItem, downloaded: Bool) {
        if item.kind == .playlistFolder { return push(list(item.displayTitle, query: .playlists, inFolder: item.id.rawID)) }
        let query: DulcetLibraryQuery? = switch item.kind {
        case .album: downloaded ? .downloadedAlbum(rawID: item.id.rawID) : .album(rawID: item.id.rawID)
        case .artist: .artist(rawID: item.id.rawID)
        case .playlist: .playlist(rawID: item.id.rawID)
        case .genre: .albumsByGenre(item.id.rawID)
        case .track, .playlistFolder: nil
        }
        if let query { push(list(item.displayTitle, query: query, cover: item.artwork)) }
    }

    func tabBarTemplate(_ tabBarTemplate: CPTabBarTemplate, didSelect selectedTemplate: CPTemplate) {
        for tab in tabBarTemplate.templates where tab !== selectedTemplate { lists[ObjectIdentifier(tab)]?.disappeared() }
        lists[ObjectIdentifier(selectedTemplate)]?.appeared()
    }

    func templateWillAppear(_ template: CPTemplate, animated: Bool) {
        let shown = (template as? CPTabBarTemplate)?.selectedTemplate ?? template
        for (id, list) in lists where id != ObjectIdentifier(shown) { list.disappeared() }
        lists[ObjectIdentifier(shown)]?.appeared()
    }

    func templateDidDisappear(_ template: CPTemplate, animated: Bool) {
        // Up Next was left with Back: every song change would go on drawing it.
        if template === queue, controller?.templates.contains(where: { $0 === template }) != true { queue = nil; covers.cancel() }
        guard let list = lists[ObjectIdentifier(template)] else { return }
        list.disappeared()
        // A page that was left with Back is gone for good; one under another page stays open.
        guard let controller, let root = controller.rootTemplate as? CPTabBarTemplate,
              !root.templates.contains(where: { $0 === template }), !controller.templates.contains(where: { $0 === template }) else { return }
        list.close()
        lists[ObjectIdentifier(template)] = nil
    }

    // MARK: Playing

    /// Starts music, and shows Now Playing if the person is still where they asked for it. What was asked for before and is
    /// still being read gives way: an artist's albums take a while, and would replace what was chosen since.
    fileprivate func startPlaying(_ start: @escaping @MainActor (DulcetSystemActions) async throws -> Void) async throws {
        let asked = controller?.topTemplate
        starting?.cancel()
        let task = Task { try await start(actions) }
        starting = task
        try await task.value
        if controller?.topTemplate === asked { showNowPlaying() }
    }

    private var starting: Task<Void, any Error>?

    private func showNowPlaying() {
        guard let controller, controller.topTemplate !== CPNowPlayingTemplate.shared else { return }
        let playing = CPNowPlayingTemplate.shared
        // The system's own button puts this same template on the stack; it cannot be there twice.
        // The music plays either way, so a refused transition is no news for the driver.
        let done: (Bool, (any Error)?) -> Void = { succeeded, error in
            if !succeeded { Self.log.error("now playing not shown: \(String(describing: error), privacy: .public)") }
        }
        if controller.templates.contains(where: { $0 === playing }) { controller.pop(to: playing, animated: true, completion: done) }
        else { push(playing, done: done) }
    }

    nonisolated func nowPlayingTemplateUpNextButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        MainActor.assumeIsolated {
            let template = CPListTemplate(title: "Up Next", sections: [])
            template.emptyViewTitleVariants = ["Nothing is up next"]
            queue = template
            shownQueue = []
            refreshQueue()
            push(template)
        }
    }

    nonisolated func nowPlayingTemplateAlbumArtistButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        MainActor.assumeIsolated {
            guard let track = actions.store?.snapshot.nowPlaying?.current, let album = track.albumID else { return }
            push(list(track.albumTitle ?? "Album", query: .album(rawID: album.rawID)))
        }
    }

    private func observePlayer() {
        guard controller != nil else { return }
        guard let store = actions.store else {
            // The car can open the app before the phone's own scene has made the store.
            Task { [weak self] in try? await Task.sleep(for: .milliseconds(100)); self?.observePlayer() }
            return
        }
        store.librarySession?.onCarAccountChange = { [weak self] in
            guard let self, self.controller != nil else { return }
            self.starting?.cancel()
            self.covers.cancel()
            self.shownQueue = []
            self.queue?.updateSections([])
            self.lists.values.forEach { $0.accountChanged() }
        }
        withObservationTracking {
            refreshButtons(store)
            refreshQueue()
            let playing = store.snapshot.nowPlaying
            lists.values.forEach { $0.mark(playing: playing) }
            tellFailure(store.playbackFailureWords)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observePlayer() }
        }
    }

    private var toldFailure: String?

    /// The car's own page goes empty and says nothing. What fails behind the map is said when the app is back.
    private func tellFailure(_ failure: String?) {
        guard let failure else { return toldFailure = nil }
        guard failure != toldFailure, isInFront, controller != nil else { return }
        toldFailure = failure
        tell(failure)
    }

    private func refreshButtons(_ store: DulcetPresentationStore) {
        guard let playing = store.snapshot.nowPlaying else { return CPNowPlayingTemplate.shared.updateNowPlayingButtons([]) }
        func button(_ symbol: String, on: Bool, _ tap: @escaping @MainActor () -> Void) -> CPNowPlayingButton? {
            guard let image = UIImage(systemName: symbol) else { return nil }
            let button = CPNowPlayingImageButton(image: image) { _ in MainActor.assumeIsolated { tap() } }
            button.isSelected = on
            return button
        }
        // A station has no order to shuffle or repeat.
        let order = playing.stationID != nil ? [] : [
            button("shuffle", on: playing.shuffleEnabled) { [weak store] in store?.sendPlaybackControl(.setShuffle(!playing.shuffleEnabled)) },
            button(playing.repeatMode == .one ? "repeat.1" : "repeat", on: playing.repeatMode != .off) { [weak store] in store?.sendPlaybackControl(.cycleRepeat) }
        ]
        let heart = store.playingTrackFavourite.map { favourite in
            button(favourite.isFavourite ? "heart.fill" : "heart", on: false) { [weak store] in store?.togglePlayingTrackFavourite() }
        }
        CPNowPlayingTemplate.shared.updateNowPlayingButtons((order + [heart ?? nil]).compactMap { $0 })
    }

    /// What plays now and what follows it, as the phone's Up Next shows it.
    private func refreshQueue() {
        let playing = actions.store?.snapshot.nowPlaying
        guard let queue else { return }
        if let playing, playing.current.id.providerInstanceID != actions.store?.librarySession?.account?.providerInstanceID { return }
        let entries = Array((playing?.queueEntries ?? []).dropFirst(playing?.currentEntryIndex ?? 0).prefix(CPListTemplate.maximumItemCount))
        guard entries.map(\.id.rawValue) != shownQueue else { return }
        shownQueue = entries.map(\.id.rawValue)
        queue.updateSections([CPListSection(items: entries.enumerated().map { index, entry in
            let item = CPListItem(text: entry.track.title, detailText: entry.track.credits.map(\.name).joined(separator: ", "),
                                  image: DulcetCarPlayCovers.placeholder)
            item.isPlaying = index == 0
            item.playingIndicatorLocation = .trailing
            item.handler = { [weak self] _, completion in
                completion()
                guard let self, let store = self.actions.store else { return }
                let refused = store.snapshot.refusedQueueEdits
                if index > 0 { store.editQueue(.jump(entry.id)) }
                // A song that isn't here and can't be reached leaves the queue as it was.
                if store.snapshot.refusedQueueEdits == refused { self.showNowPlaying() } else { self.tell(store.refusedEditWords) }
            }
            return item
        })])
        covers.load(zip(entries, queue.sections.first?.items ?? []).compactMap { entry, item in
            (item as? CPListItem).map { ($0, entry.track.artwork, false) }
        }, scale: controller?.carTraitCollection.displayScale)
    }
    private let covers = DulcetCarPlayCovers()

    private func push(_ template: CPTemplate) {
        push(template) { [weak self] succeeded, error in
            guard !succeeded, let self else { return }
            // Tapped twice: the page that never came on screen would go on reading.
            self.lists.removeValue(forKey: ObjectIdentifier(template))?.close()
            self.show(error ?? DulcetSystemActions.Failure.unavailable)
        }
    }

    /// CarPlay ends an app that puts a sixth page on the stack. A list keeps one free, since the system's own
    /// button can open Now Playing over it. Where there is no room, the new page takes the place of the last.
    private static let deepest = 5

    fileprivate func push(_ template: CPTemplate, done: @escaping (Bool, (any Error)?) -> Void) {
        guard let controller else { return }
        let playing = CPNowPlayingTemplate.shared
        let room = template === playing || controller.topTemplate === playing ? Self.deepest : Self.deepest - 1
        guard controller.templates.count >= room else { return controller.pushTemplate(template, animated: true, completion: done) }
        controller.popTemplate(animated: false) { [weak self] succeeded, error in
            guard let self, succeeded, let controller = self.controller else { return done(false, error) }
            self.closeLists(keeping: template)
            controller.pushTemplate(template, animated: true, completion: done)
        }
    }

    /// Lists taken off the stack from under another page never hear that they are gone.
    private func closeLists(keeping incoming: CPTemplate) {
        guard let controller, let root = controller.rootTemplate as? CPTabBarTemplate else { return }
        let kept = Set((root.templates + controller.templates + [incoming]).map(ObjectIdentifier.init))
        for (id, list) in lists where !kept.contains(id) { list.close(); lists[id] = nil }
    }

    fileprivate func show(_ error: any Error) {
        Self.log.error("car action failed: \(String(describing: error), privacy: .public)")
        guard !(error is CancellationError) else { return }
        // CarPlay's own errors name its parts, and "Open Dulcet" is no help to somebody who has it open.
        let text = switch error as? DulcetSystemActions.Failure {
        case nil, .unavailable: DulcetSystemActions.shared.store?.librarySession?.isOnline == false ? "Can't reach your server" : "That didn't work. Try again."
        case let failure?: failure.errorDescription ?? "That didn't work. Try again."
        }
        tell(text)
    }

    private func tell(_ text: String) {
        let alert = CPAlertTemplate(titleVariants: [text], actions: [CPAlertAction(title: "OK", style: .default) { [weak self] _ in
            self?.controller?.dismissTemplate(animated: true) { _, _ in }
        }])
        controller?.presentTemplate(alert, animated: true) { _, _ in }
        // Nobody has to tap it away while driving.
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            if self?.controller?.presentedTemplate === alert { self?.controller?.dismissTemplate(animated: true) { _, _ in } }
        }
    }
}

/// What stands behind a list template of ours.
@MainActor
private protocol DulcetCarPlayPage: AnyObject {
    func accountChanged()
    func appeared()
    func disappeared()
    func close()
    func mark(playing: DulcetNowPlaying?)
}

private extension CPListTemplate {
    func clearList() {
        if #available(iOS 26.4, *) { listHeader = nil }
        if !sections.isEmpty { updateSections([]) }
    }

    func wait() {
        emptyViewTitleVariants = ["Loading…"]
        emptyViewSubtitleVariants = []
        if #available(iOS 18.4, *) { showsSpinnerWhileEmpty = true }
    }

    func say(_ title: String, _ detail: String? = nil) {
        if #available(iOS 18.4, *) { showsSpinnerWhileEmpty = false }
        emptyViewTitleVariants = [title]
        emptyViewSubtitleVariants = detail.map { [$0] } ?? []
        if !sections.isEmpty { updateSections([]) }
    }

    func askToConnect() { say("Connect your music server", "Open Dulcet on iPhone to sign in.") }
    func sayUnreachable() { say("Can't reach your server") }
}

/// A page's wait for its rows. A driver isn't left with a spinner: after five seconds the page says the
/// server can't be reached, and it still fills when the rows come. Every new try would start the wait again, so
/// the page doesn't go back to "Loading…" for one.
@MainActor
private final class DulcetCarPlayPatience {
    private var task: Task<Void, Never>?
    private var gaveUp = false

    func waitForAccount(_ template: CPListTemplate, store: DulcetPresentationStore) {
        if store.librarySession?.waitingForFirstUnlock == true {
            end()
            template.say("Unlock your iPhone to see your music.")
        } else if store.snapshot.accountConnection == .connecting {
            wait(template, online: true)
        } else {
            end()
            template.askToConnect()
        }
    }

    func wait(_ template: CPListTemplate, online: Bool) {
        guard online else { return template.sections.isEmpty ? giveUp(template) : end() }
        guard task == nil, !gaveUp else { return }
        template.wait()
        task = Task { [weak self, weak template] in
            guard (try? await Task.sleep(for: .seconds(5))) != nil, let template, template.sections.isEmpty else { return }
            self?.giveUp(template)
        }
    }

    func giveUp(_ template: CPListTemplate) { end(); gaveUp = true; template.sayUnreachable() }
    func end() { task?.cancel(); task = nil; gaveUp = false }
}

/// A page can appear again before its one-shot observation has fired.
@MainActor
private final class DulcetCarPlayObservation {
    private var pending = false

    func track<Value>(_ read: () -> Value, onChange: @escaping @MainActor () -> Void) -> Value {
        guard !pending else { return read() }
        pending = true
        return withObservationTracking(read) { [weak self] in
            Task { @MainActor in
                self?.pending = false
                onChange()
            }
        }
    }
}

/// The Radio page in the car: the phone's stations under the same headings, and a tap plays one.
@MainActor
private final class DulcetCarPlayRadio: DulcetCarPlayPage {
    let template = CPListTemplate(title: "Radio", sections: [])
    private var model = DulcetRadioPageModel()
    private weak var owner: DulcetCarPlaySceneDelegate?
    private let covers = DulcetCarPlayCovers()
    private var pictures: [(CPListItem, DulcetArtwork, Bool)] = []
    private var rows: [DulcetStationKey: CPListItem] = [:]
    private var shown: [DulcetRadioSection]?
    private let patience = DulcetCarPlayPatience()
    private var closed = false
    private var visible = false
    /// The reader, the connection and the reconnection the list was last read with.
    private var read: (reader: Int, online: Bool, answers: Int)?

    init(owner: DulcetCarPlaySceneDelegate) {
        self.owner = owner
        template.wait()
    }

    private var session: DulcetLibrarySession? { DulcetSystemActions.shared.store?.librarySession }

    func accountChanged() {
        model.close(in: nil)
        model = DulcetRadioPageModel()
        read = nil
        shown = nil
        rows = [:]
        pictures = []
        covers.cancel()
        patience.end()
        template.clearList()
    }

    func appeared() {
        guard !visible else { return }
        visible = true
        read = nil
        observe()
        loadPictures()
    }
    func disappeared() { visible = false; covers.cancel(); patience.end() }
    func close() { closed = true; covers.cancel(); patience.end(); model.close(in: session) }
    func mark(playing: DulcetNowPlaying?) { for (key, item) in rows where item.isPlaying != (key == playing?.stationID) { item.isPlaying = key == playing?.stationID } }

    private func loadPictures() { if visible { covers.load(pictures, scale: owner?.controller?.carTraitCollection.displayScale) } }

    private let observation = DulcetCarPlayObservation()

    private func observe() {
        guard !closed, visible else { return }
        guard let store = DulcetSystemActions.shared.store else {
            patience.wait(template, online: true)
            Task { [weak self] in try? await Task.sleep(for: .milliseconds(100)); self?.observe() }
            return
        }
        let now = observation.track {
            render(store)
            return store.librarySession.flatMap { $0.account == nil ? nil : (reader: $0.readerGeneration, online: $0.isOnline, answers: $0.answeredReconnects) }
        } onChange: { [weak self] in
            self?.observe()
        }
        guard let now else { return store.prepareForExternalPlayback() }
        guard read.map({ $0 != now }) ?? true else { return }
        let another = read?.reader != now.reader
        read = now
        if another { model.read(in: store.librarySession) } else { model.readAgain(in: store.librarySession) }
    }

    private func render(_ store: DulcetPresentationStore) {
        guard let session = store.librarySession, let account = session.account else {
            shown = nil
            return patience.waitForAccount(template, store: store)
        }
        let sections = model.sections, failed = model.hasFailed
        // Stations are made on the server as they play. A list that is open stays through a gap in the connection.
        guard session.isOnline && !failed || shown != nil else { return patience.giveUp(template) }
        guard let sections else { return patience.wait(template, online: true) }
        patience.end()
        guard sections.contains(where: { !$0.stations.isEmpty }) else { shown = nil; return template.say("No Stations Yet") }
        guard sections != shown else { return }
        shown = sections
        rows = [:]
        pictures = []
        var room = CPListTemplate.maximumItemCount
        template.updateSections(sections.prefix(CPListTemplate.maximumSectionCount).compactMap { section in
            let stations = section.stations.prefix(room)
            room -= stations.count
            guard !stations.isEmpty else { return nil }
            return CPListSection(items: stations.map { row($0, server: account.providerInstanceID) }, header: section.title, sectionIndexTitle: nil)
        })
        mark(playing: store.snapshot.nowPlaying)
        loadPictures()
    }

    private func row(_ station: DulcetRadioStation, server: String) -> CPListItem {
        let item = CPListItem(text: station.title, detailText: nil, image: Self.picture(of: station))
        if let artwork = station.artwork(on: server) { pictures.append((item, artwork, true)) }
        item.playingIndicatorLocation = .trailing
        rows[station.key] = item
        item.handler = { [weak self, weak model] _, completion in
            Task {
                defer { completion() }
                guard let self, self.model === model else { return }
                do {
                    try await self.owner?.startPlaying {
                        guard self.model === model else { throw CancellationError() }
                        try await $0.play(station)
                    }
                } catch { self.owner?.show(error) }
            }
        }
        return item
    }

    /// The phone's drawn station: its colour, with the mark of its kind.
    private static func picture(of station: DulcetRadioStation) -> UIImage {
        let size = CPListItem.maximumImageSize
        return UIGraphicsImageRenderer(size: size).image { context in
            UIColor(hue: station.hue, saturation: 0.68, brightness: 0.72, alpha: 1).setFill()
            context.fill(CGRect(origin: .zero, size: size))
            let mark = UIImage(systemName: station.symbolName, withConfiguration: UIImage.SymbolConfiguration(pointSize: size.height * 0.4, weight: .semibold))?
                .withTintColor(.white, renderingMode: .alwaysOriginal)
            guard let mark else { return }
            mark.draw(at: CGPoint(x: (size.width - mark.size.width) / 2, y: (size.height - mark.size.height) / 2))
        }
    }
}

/// One list in the car: the app's own window on the library, a page of rows at a time, since a car
/// takes only so many. A long list in name order can start at a letter.
@MainActor
private final class DulcetCarPlayList: DulcetCarPlayPage {
    let template: CPListTemplate
    private let title: String
    private let local: KeyPath<DulcetMyLibrarySnapshot, [DulcetReaderItem]>?
    /// Of the playlists, those in this folder.
    private let folder: String?
    private var model: DulcetLibraryWindowModel
    private weak var owner: DulcetCarPlaySceneDelegate?
    private let covers = DulcetCarPlayCovers()
    private var pictures: [(CPListItem, DulcetArtwork, Bool)] = []
    private var closed = false
    /// A page is on screen from the moment it is pushed; a tab only once it is chosen.
    private var visible: Bool
    /// The row the page starts with, and where a page still being read will start.
    private var anchor: DulcetListPosition?
    private var wantedFirst: Int?
    private var answeredLetter = 0
    private var letter: String?
    private var shown: Shown?
    private var latest: (items: [DulcetReaderItem], window: DulcetLibraryWindow?)?
    private let patience = DulcetCarPlayPatience()
    /// The picture of the row that opened this list, for the time its own can't be had.
    private var cover: DulcetArtwork?
    private var tracks: [DulcetProviderItemID: CPListItem] = [:]
    /// Rows for Play, Shuffle, the order, letters, Previous and More share the car's limit.
    private var capacity: Int { max(1, min(100, CPListTemplate.maximumItemCount - 6)) }

    private struct Shown: Equatable { var items: [DulcetReaderItem], header: DulcetReaderItem?, first: Int, more: Bool, order: String?, awaitsOrder: Bool }

    init(title: String, query: DulcetLibraryQuery, local: KeyPath<DulcetMyLibrarySnapshot, [DulcetReaderItem]>?, folder: String?,
         cover: DulcetArtwork?, isTab: Bool, owner: DulcetCarPlaySceneDelegate) {
        self.title = title
        self.cover = cover
        self.local = local
        self.folder = folder
        self.visible = !isTab
        self.owner = owner
        model = DulcetLibraryWindowModel(query: query, forCar: true)
        template = CPListTemplate(title: title, sections: [])
        template.wait()
        // Recently Added on the phone's Library has the person's own lists by date for as long as it is open.
        if local != nil { (DulcetSystemActions.shared.store?.librarySession?.reader as? any DulcetMyLibraryReading)?.setMyLibrarySort(.alphabetical) }
        if visible { observe() }
    }

    func accountChanged() {
        model.close()
        model = DulcetLibraryWindowModel(query: model.query, forCar: true)
        cover = nil
        latest = nil
        shown = nil
        anchor = nil
        wantedFirst = nil
        answeredLetter = 0
        letter = nil
        tracks = [:]
        pictures = []
        covers.cancel()
        patience.end()
        template.clearList()
    }

    func close() { closed = true; covers.cancel(); patience.end(); model.close() }
    func appeared() {
        guard !visible else { return }
        visible = true
        observe()
        loadPictures()
    }
    func disappeared() {
        guard visible else { return }
        visible = false
        covers.cancel()
        patience.end()
        model.coverInCar()
    }
    func mark(playing: DulcetNowPlaying?) { for (id, item) in tracks where item.isPlaying != (id == playing?.current.id) { item.isPlaying = id == playing?.current.id } }

    private func loadPictures() { if visible { covers.load(pictures, scale: owner?.controller?.carTraitCollection.displayScale) } }

    private let observation = DulcetCarPlayObservation()

    private func observe() {
        guard !closed, visible else { return }
        guard let store = DulcetSystemActions.shared.store else {
            patience.wait(template, online: true)
            Task { [weak self] in try? await Task.sleep(for: .milliseconds(100)); self?.observe() }
            return
        }
        let session = observation.track {
            render(store)
            return store.librarySession
        } onChange: { [weak self] in
            self?.observe()
        }
        guard let session, session.account != nil else { return store.prepareForExternalPlayback() }
        guard isServerList(in: session) else { return }
        model.open(in: session)
        if let letter {
            self.letter = nil
            model.jumpToLetter(letter)
        }
    }

    /// Also the person's own list, opened before it was known that this server keeps none.
    private func isServerList(in session: DulcetLibrarySession) -> Bool { local == nil || session.myLibrary.availability == .unavailable }

    private func localItems(_ session: DulcetLibrarySession) -> [DulcetReaderItem]? {
        guard let local, session.myLibrary.availability == .available else { return nil }
        let items = session.myLibrary[keyPath: local]
        return items.isEmpty ? nil : items
    }

    /// Whose order this list takes: the one the phone's own page of it has.
    private func category(isOwn: Bool) -> String? {
        switch model.query {
        case .allAlbums: isOwn ? "myLibrary.albums" : "albums"
        case .artists: isOwn ? "myLibrary.artists" : "artists"
        case .songs: isOwn ? "myLibrary.songs" : "songs"
        case let .playlistsIn(library, _): library.playlistsCategory
        default: nil
        }
    }

    private static func byName(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        items.sorted { $0.displayTitle.localizedStandardCompare($1.displayTitle) == .orderedAscending }
    }

    private func render(_ store: DulcetPresentationStore) {
        guard let session = store.librarySession, session.account != nil else {
            shown = nil
            return patience.waitForAccount(template, store: store)
        }
        let own = localItems(session)
        let window = isServerList(in: session) ? model.window : nil
        guard var items = own ?? window?.playlists(in: folder, on: session.account?.providerInstanceID), own != nil || window?.freshness != .loading,
              !(window?.items.isEmpty == true && window?.itemsState == .loading) else { return patience.wait(template, online: session.isOnline) }
        patience.end()
        guard !items.isEmpty else {
            if shown != nil, let reason = window?.itemsUnavailable, reason != .gone { return }
            latest = nil
            shown = nil
            if let reason = window?.itemsUnavailable {
                if reason == .gone {
                    covers.cancel()
                    pictures = []
                    tracks = [:]
                    template.clearList()
                    return template.say(reason.listMessage)
                }
                return patience.giveUp(template)
            }
            return template.say("Nothing here yet")
        }
        // Genres come all at once, so a letter is found among them here, as in the person's own lists.
        let whole = own != nil || model.query == .genres
        if model.query == .genres { items = Self.byName(items) }
        latest = (items, window)
        if let request = model.anchorRequest, request.isChosen, request.sequence != answeredLetter, own == nil {
            answeredLetter = request.sequence
            wantedFirst = items.firstIndex { $0.id == request.id } ?? 0
        }
        if let wanted = wantedFirst, items.indices.contains(wanted) {
            anchor = DulcetListPosition(at: wanted, in: items)
            wantedFirst = nil
        }
        let first = anchor?.index(in: items) ?? 0
        let page = Array(items.dropFirst(first).prefix(capacity))
        let more = items.count > first + page.count || window?.growsAtEnd == true
        category = window?.songsOrder?.choosable == false ? nil : category(isOwn: own != nil)
        offered = window?.orders ?? Self.orders(category, in: session.myLibrary)
        let chosen = category.flatMap { DulcetListOrders(category: $0, offered: offered).chosen(session.libraryDepth.sorts[$0])?.name }
        named = model.query == .genres || (chosen != nil && (own == nil ? window?.listOrder ?? "title" : chosen) == "title")
        // The rows are still in the order before the one just chosen.
        let awaitsOrder = own == nil && session.isOnline && window?.freshness.isConnectionFailure != true
            && chosen != nil && window?.listOrder.map { $0 != chosen } == true
        let next = Shown(items: page, header: window?.header, first: first, more: more, order: chosen, awaitsOrder: awaitsOrder)
        guard next != shown else { return }
        shown = next
        show(next, of: items, whole: whole, playing: store.snapshot.nowPlaying?.current.id)
        // The reader reads no further than a page behind what is on screen.
        if !whole, folder == nil { model.showsRows(first ..< first + page.count) }
    }

    private func show(_ page: Shown, of items: [DulcetReaderItem], whole: Bool, playing: DulcetProviderItemID?) {
        guard let owner else { return }
        tracks = [:]
        pictures = []
        let inAlbum = page.header?.kind == .album
        let rows = page.items.enumerated().map { offset, row -> CPListItem in
            // An album's songs share its cover, and its artist unless they name another.
            let detail = inAlbum && row.artistName == page.header?.artistName ? nil : row.artistName
            let isFolder = row.kind == .playlistFolder, hasPicture = !inAlbum && !isFolder && row.kind != .genre
            let item = CPListItem(text: row.displayTitle, detailText: detail,
                                  image: isFolder ? UIImage(systemName: "folder") : hasPicture ? DulcetCarPlayCovers.placeholder : nil)
            if hasPicture { pictures.append((item, row.artwork, row.kind == .artist)) }
            item.isEnabled = !row.isUnavailableOffline && !page.awaitsOrder
            if row.kind == .track {
                item.playingIndicatorLocation = .trailing
                item.isPlaying = row.id == playing
                tracks[row.id] = item
            } else { item.accessoryType = .disclosureIndicator }
            item.handler = { [weak self, weak model] _, completion in
                Task {
                    defer { completion() }
                    guard let self, self.model === model, let owner = self.owner else { return }
                    guard row.kind == .track else { return owner.open(row, downloaded: self.model.query.isDownloaded) }
                    do {
                        let position = DulcetListPosition(at: page.first + offset, in: items)
                        try await owner.startPlaying { actions in
                            guard self.model === model, !self.closed, let store = actions.store else { throw CancellationError() }
                            // A publication can arrive before its observation runs.
                            self.render(store)
                            guard let latest = self.latest, let index = position.index(in: latest.items) else {
                                self.shown = nil
                                self.observe()
                                throw CancellationError()
                            }
                            try actions.play(latest.items[index], at: index, among: latest.items, of: latest.window?.header, named: self.title,
                                             inSongs: self.model.query == .songs, in: latest.window, query: self.model.query)
                        }
                    }
                    catch { owner.show(error) }
                }
            }
            return item
        }
        var top: [CPListItem] = []
        if page.first == 0 {
            top = playRows(page, items: items, owner: owner)
            if let order = page.order.flatMap(DulcetListOrder.init(name:)) {
                top.append(owner.action(order.title, symbol: "arrow.up.arrow.down") { [weak self] in self?.chooseOrder() })
            }
        }
        if named, page.more || page.first > 0 {
            top.append(owner.action("Go to a Letter", symbol: "textformat.abc") { [weak self] in self?.chooseLetter(among: whole ? items : nil) })
        }
        if page.first > 0 {
            top.append(owner.action("Previous", symbol: "chevron.up") { [weak self] in
                guard let self else { return }
                self.wantedFirst = max(0, page.first - self.capacity)
                self.observe()
            })
        }
        var sections = top.isEmpty ? [] : [CPListSection(items: top)]
        // The strip of letters is right only when every row is here, and a car takes only so many sections.
        let letters = named && !page.more && page.first == 0 ? Dictionary(grouping: zip(page.items, rows), by: { Self.letter(of: $0.0.displayTitle) }) : [:]
        if !letters.isEmpty, letters.count < CPListTemplate.maximumSectionCount {
            sections += letters.sorted { Self.order($0.key) < Self.order($1.key) }
                .map { CPListSection(items: $0.value.map(\.1), header: $0.key, sectionIndexTitle: $0.key) }
        } else { sections.append(CPListSection(items: rows)) }
        if page.more {
            sections.append(CPListSection(items: [owner.action("More…", symbol: "chevron.down") { [weak self] in try await self?.turnPage(from: page) }]))
        }
        template.updateSections(sections)
        loadPictures()
    }

    /// Play and Shuffle for an album, artist or playlist, and Shuffle for a list of songs.
    private func playRows(_ page: Shown, items: [DulcetReaderItem], owner: DulcetCarPlaySceneDelegate) -> [CPListItem] {
        guard let header = page.header, [.album, .artist, .playlist].contains(header.kind) else { return [] }
        let downloaded = model.query.isDownloaded
        let start: (Bool) -> @MainActor () async throws -> Void = { [weak owner, weak self, weak model] shuffle in
            {
                try await owner?.startPlaying {
                    guard let self, self.model === model, self.shown?.header?.id == header.id else { throw CancellationError() }
                    try await $0.play(header, shuffle: shuffle, downloaded: downloaded)
                }
            }
        }
        guard #available(iOS 26.4, *) else {
            return [owner.action("Play", symbol: "play.fill", perform: start(false)), owner.action("Shuffle", symbol: "shuffle", perform: start(true))]
        }
        let buttons = [("Play", "play.fill", false), ("Shuffle", "shuffle", true)].compactMap { title, symbol, shuffle -> CPButton? in
            guard let image = UIImage(systemName: symbol) else { return nil }
            let button = CPButton(image: image) { [weak owner] _ in
                Task { do { try await start(shuffle)() } catch { owner?.show(error) } }
            }
            button.title = title
            return button
        }
        let details = [header.kind == .album ? header.artistName : nil, header.year.map(String.init)].compactMap { $0 }.joined(separator: " · ")
        let shownHeader = CPListTemplateDetailsHeader(thumbnail: CPThumbnailImage(image: DulcetCarPlayCovers.placeholder),
                                                      title: header.displayTitle, subtitle: details.isEmpty ? nil : details, actionButtons: buttons)
        shownHeader.wantsAdaptiveBackgroundStyle = true
        template.listHeader = shownHeader
        let show: @MainActor (UIImage) -> Void = { shownHeader.thumbnail = CPThumbnailImage(image: $0) }
        var isLarge = false
        DulcetCarPlayCovers.picture(header.artwork, round: false, size: .pixels512) { isLarge = true; show($0) }
        if !isLarge, let cover { DulcetCarPlayCovers.picture(cover, round: false, size: covers.rowSize(scale: owner.controller?.carTraitCollection.displayScale)) { if !isLarge { show($0) } } }
        return []
    }

    private func turnPage(from page: Shown) async throws {
        guard page == shown, let items = latest?.items else { return }
        let next = page.first + page.items.count
        wantedFirst = next
        if items.count > next { return observe() }
        model.loadMore()
        // The row keeps its spinner while the page is read; a server that does not answer ends it.
        for _ in 0 ..< 200 where wantedFirst == next && !closed { try? await Task.sleep(for: .milliseconds(50)) }
        guard wantedFirst == next, !closed else { return }
        wantedFirst = nil
        throw DulcetSystemActions.Failure.unavailable
    }

    // MARK: Letters

    /// Whether the rows are in name order, so a letter means a place in them.
    private var named = false

    private static func letter(of name: String) -> String {
        guard let first = name.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: .current).uppercased().first,
              first.isASCII, first.isLetter else { return "#" }
        return String(first)
    }

    private static func order(_ letter: String) -> String { letter == "#" ? "~" : letter }
    private static func isLetter(_ letter: String, from first: String) -> Bool { letter != "#" && letter >= first }

    private var category: String?
    private var offered: [String]?

    private static func orders(_ category: String?, in library: DulcetMyLibrarySnapshot) -> [String]? {
        switch category {
        case "myLibrary.albums": library.albumOrders
        case "myLibrary.artists": library.artistOrders
        case "myLibrary.songs": library.songOrders
        default: nil
        }
    }

    private func chooseOrder() {
        guard let owner, let category, let session = DulcetSystemActions.shared.store?.librarySession else { return }
        let orders = DulcetListOrders(category: category, offered: offered)
        let chosen = orders.chosen(session.libraryDepth.sorts[category])
        let choices = orders.kinds.map { DulcetListOrder($0) }.flatMap { orders.turns($0) ? [$0, $0.turned] : [$0] }
        let template = CPListTemplate(title: "Sort By", sections: [CPListSection(items: choices.prefix(CPListTemplate.maximumItemCount).map { order in
            let item = CPListItem(text: order.title, detailText: nil, image: nil,
                                  accessoryImage: order == chosen ? UIImage(systemName: "checkmark") : nil, accessoryType: .none)
            item.handler = { [weak self, weak owner] _, completion in
                completion()
                self?.anchor = nil
                session.setLibraryCategory(category, sort: order.name)
                owner?.controller?.popTemplate(animated: true) { _, _ in }
            }
            return item
        })])
        owner.push(template) { _, _ in }
    }

    /// `items` where every row is here; otherwise the server knows where the letter starts.
    private func chooseLetter(among items: [DulcetReaderItem]?) {
        guard let owner else { return }
        // A car that takes only twelve rows while it moves gets every third letter, and the last.
        let all = DulcetCatalogIndex.letters, room = max(2, CPListTemplate.maximumItemCount)
        let step = all.count <= room ? 1 : (all.count + room - 2) / (room - 1)
        let letters = all.enumerated().filter { $0.offset % step == 0 || $0.offset == all.count - 1 }.map(\.element)
        let template = CPListTemplate(title: "Go to a Letter", sections: [CPListSection(items: letters.map { letter in
            let item = CPListItem(text: letter, detailText: nil)
            item.handler = { [weak self, weak owner, weak model] _, completion in
                completion()
                guard let self, !self.closed, self.model === model else { return }
                if let items {
                    // Names that start with a number or a sign can stand before A as well as after Z.
                    let index = items.firstIndex { letter == "#" ? Self.letter(of: $0.displayTitle) == "#" : Self.isLetter(Self.letter(of: $0.displayTitle), from: letter) }
                    self.wantedFirst = index ?? items.indices.last
                    self.observe()
                }
                else { self.letter = letter }
                owner?.controller?.popTemplate(animated: true) { _, _ in }
            }
            return item
        })])
        owner.push(template) { _, _ in }
    }
}

/// Covers for rows, a few at a time in the order shown, and none for a list that is not on screen.
@MainActor
private final class DulcetCarPlayCovers {
    private var task: Task<Void, Never>?
    /// Rows that have theirs. Held weakly: a new row can stand where one that is gone stood in memory.
    private let done = NSHashTable<CPListItem>.weakObjects()

    static let placeholder: UIImage = {
        let size = CPListItem.maximumImageSize
        return UIGraphicsImageRenderer(size: size).image { context in
            UIColor.tertiarySystemFill.setFill()
            context.fill(CGRect(origin: .zero, size: size))
            let note = UIImage(systemName: "music.note")?.withTintColor(.secondaryLabel)
            let side = size.height * 0.45
            note?.draw(in: CGRect(x: (size.width - side) / 2, y: (size.height - side) / 2, width: side, height: side))
        }
    }()

    func cancel() { task?.cancel(); task = nil }

    func rowSize(scale: CGFloat?) -> DulcetArtworkSizeBucket { .containing(pixelSize: CPListItem.maximumImageSize.width * (scale ?? 2)) }

    func load(_ pictures: [(CPListItem, DulcetArtwork, Bool)], scale: CGFloat?) {
        cancel()
        let missing = pictures.filter { !done.contains($0.0) }
        guard !missing.isEmpty else { return }
        let size = rowSize(scale: scale)
        task = Task { [weak self] in
            for start in stride(from: 0, to: missing.count, by: 4) {
                let few = missing[start ..< min(start + 4, missing.count)]
                await withCheckedContinuation { answered in
                    let left = Left(few.count, then: answered)
                    for (item, artwork, round) in few {
                        Self.picture(artwork, round: round, size: size, finished: { left.oneLess() }) { image in
                            item.setImage(image)
                            self?.done.add(item)
                        }
                    }
                }
                guard !Task.isCancelled else { return }
            }
        }
    }

    @MainActor
    private final class Left {
        private var count: Int
        private let answered: CheckedContinuation<Void, Never>
        init(_ count: Int, then answered: CheckedContinuation<Void, Never>) { self.count = count; self.answered = answered }
        func oneLess() { count -= 1; if count == 0 { answered.resume() } }
    }

    /// Hands over the picture when there is one; `finished` is called once either way.
    static func picture(_ artwork: DulcetArtwork, round: Bool, size: DulcetArtworkSizeBucket,
                        finished: @escaping @MainActor () -> Void = {}, show: @escaping @MainActor (UIImage) -> Void) {
        guard let store = DulcetSystemActions.shared.store, let reference = artwork.remoteReference else { return finished() }
        if let image = store.cachedArtwork(reference, sizeBucket: size) { show(shaped(UIImage(cgImage: image), round: round)); return finished() }
        let account = store.librarySession?.account
        store.loadArtwork(reference, sizeBucket: size) { [weak store] outcome in
            guard store?.librarySession?.account == account else { return finished() }
            switch outcome {
            case let .loaded(data), let .loadedFromOtherSize(data, _):
                if let image = UIImage(data: data) { show(shaped(image, round: round)) }
            case .unavailable, .failed, .cancelled: break
            }
            finished()
        }
    }

    private static func shaped(_ image: UIImage, round: Bool) -> UIImage {
        guard round else { return image }
        let side = min(image.size.width, image.size.height)
        return UIGraphicsImageRenderer(size: CGSize(width: side, height: side)).image { _ in
            UIBezierPath(ovalIn: CGRect(x: 0, y: 0, width: side, height: side)).addClip()
            image.draw(at: CGPoint(x: (side - image.size.width) / 2, y: (side - image.size.height) / 2))
        }
    }
}
#endif
