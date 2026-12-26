#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

// Playlists in the library (spec §18.6): the list with New Playlist, a playlist's page you can play
// and -- for a playlist the person may edit -- rename, delete, reorder and remove from, and "Add to
// Playlist" from a track's or album's context menu. Every edit is in the next publication of every
// screen showing the playlist before any request (the core's overlay); what is still to reach the
// server, and what could not, is said on the playlist itself. Another user's playlist is drawn
// read-only with its owner, with no edit affordance at all. tvOS lists and plays playlists, and adds
// to one or creates one from a track's or album's menu; its playlist page edits nothing.

extension DulcetPresentationStore {
    var playlistEditor: DulcetPlaylistEditor? { librarySession?.playlists }

    /// Whether this item belongs to the account the session reads as (ids are per server).
    func isSessionItem(_ id: DulcetProviderItemID) -> Bool {
        librarySession?.account?.providerInstanceID == id.providerInstanceID
    }
}

/// A row's or a tile's picture. A playlist wears the covers its page shows, so two that begin with the
/// same album can be told apart.
struct DulcetReaderItemArtwork: View {
    let item: DulcetReaderItem
    let size: CGFloat

    var body: some View {
        if item.kind == .playlistFolder {
            DulcetPlaylistFolderArtwork(covers: item.covers, size: size)
        } else if item.kind == .playlist, !item.covers.isEmpty {
            DulcetCollectionArtwork(covers: item.covers, fallback: item.artwork, size: size)
        } else {
            DulcetArtworkView(artwork: item.artwork, size: size, role: item.kind == .artist ? .artist : .cover)
        }
    }
}

/// Play and Shuffle for a library track collection that has a name but no server playlist ID.
struct DulcetTrackCollectionActions: View {
    @Environment(DulcetPresentationStore.self) private var store
    let tracks: [DulcetTrack]
    let sourceName: String
    let identifier: String
    /// Over a plain list on iPhone and iPad, as over Songs, not under a cover.
    var isOverList = false

    private var isPlaying: Bool {
        guard let now = store.snapshot.nowPlaying, now.isPlaying,
              now.source?.kind == .library, now.source?.id == nil,
              now.sourceDisplayName == sourceName else { return false }
        return tracks.contains { $0.id == now.current.id }
    }

    var body: some View {
#if os(tvOS)
        Button(action: playOrPause) { DulcetPlayLabel(isPlaying: isPlaying) }
            .disabled(tracks.isEmpty)
            .dulcetTakesFocusOnArrival(isEnabled: !tracks.isEmpty)
            .accessibilityIdentifier("\(identifier).play")
        Button { play(shuffle: true) } label: { Label(DulcetStrings.shuffle, systemImage: "shuffle") }
            .disabled(tracks.isEmpty)
            .accessibilityIdentifier("\(identifier).shuffle")
#elseif os(iOS)
        if isOverList {
            DulcetListPlayActions(identifier: identifier, shuffleName: "shuffle", isEnabled: !tracks.isEmpty, isPlaying: isPlaying,
                                  play: playOrPause) { play(shuffle: true) }
        } else {
            underCover
        }
#else
        underCover
#endif
    }

#if !os(tvOS)
    private var underCover: some View {
        DulcetCollectionActions {
            DulcetHeaderPlayAction(isEnabled: !tracks.isEmpty, isCollectionAction: true, isPlaying: isPlaying, action: playOrPause)
            .accessibilityIdentifier("\(identifier).play")
        } secondary: {
            DulcetHeaderShuffleAction(isEnabled: !tracks.isEmpty) { play(shuffle: true) }
            .accessibilityIdentifier("\(identifier).shuffle")
        }
    }
#endif

    private func playOrPause() {
        if isPlaying { store.sendPlaybackControl(.pause) } else { play(shuffle: false) }
    }

    private func play(shuffle: Bool) {
        store.playReaderTracks(tracks, shuffle: shuffle, sourceKind: .library, sourceID: nil, sourceName: sourceName)
    }
}

// MARK: - The Playlists section

/// The playlists in one library, or in one of the person's folders. Where the server has one list, My Library's page holds all of it.
struct DulcetPlaylistsView: View {
    var library: DulcetLibraryPlace = .myLibrary
    var folder: DulcetProviderItemID? = nil
    var body: some View {
#if os(macOS)
        DulcetMacPlaylistsPage(library: library, folder: folder)
#else
        DulcetPlaylistsListPage(library: library, folder: folder)
#endif
    }
}

extension DulcetLibraryPlace {
    /// Each library's page of playlists keeps its own order.
    var playlistsCategory: String { self == .server ? "server.playlists" : "playlists" }
    /// The sidebar's button for a new playlist here.
    var newPlaylistIdentifier: String { self == .server ? "dulcet.sidebar.server.newPlaylist" : "dulcet.sidebar.newPlaylist" }
}

extension DulcetPresentationStore {
    /// Whether New Playlist is on a library's page: in the Server Library only for those who may add there.
    func offersNewPlaylist(in library: DulcetLibraryPlace) -> Bool {
        playlistEditor != nil && (library == .myLibrary || publishesPlaylists)
    }
}

#if !os(macOS)
private struct DulcetPlaylistsListPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let library: DulcetLibraryPlace
    /// Whose page this is; nil for the page of all of them.
    let folder: DulcetProviderItemID?
    @State private var naming = false
#if os(iOS)
    @State private var typed = ""
#endif

    // What is typed on the page of all of them filters that page alone.
    private var query: DulcetLibraryQuery { .playlistsIn(library, isPage: folder == nil) }

    /// Something is typed, and the page lists what matches out of every folder.
    private var isSearching: Bool {
#if os(iOS)
        !typed.isEmpty
#else
        false
#endif
    }

    var body: some View {
        DulcetReaderScreen(query: query, showsDestinationStatus: true) { model in
            // Its filter is what is typed, which must not take the field away.
            DulcetReaderPage(title: folder.map { model.window?.playlistFolders?.folder($0.rawID)?.name ?? "" } ?? DulcetStrings.readerPlaylists,
                             order: store.librarySession?.libraryDepth.sorts[library.playlistsCategory] ?? "title",
                             tvControls: tvControls(model)) { width in
#if os(iOS)
                if folder == nil, library == .myLibrary, typed.isEmpty { DulcetPlaylistIdeasShelf(width: width) }
#endif
                DulcetReaderListBody(model: model, emptyState: playlistsEmptyState) { window in
                    let rows = DulcetPlaylistsPageItem.all(in: window, folder: folder, found: folder == nil && isSearching ? window.items : nil, store: store)
                    if rows.isEmpty, folder != nil { DulcetEmptyPlaylistFolder(newPlaylist: store.offersNewPlaylist(in: library) ? { naming = true } : nil) }
#if os(tvOS)
                    DulcetArtworkGrid(items: rows, width: width) { row, index, size in
                        DulcetReaderTile(item: row.item, width: size, subtitle: row.coverLine(in: library), takesFocusOnArrival: index == 0)
                            .dulcetReaderRow(row.place, in: model)
                    }
#else
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(rows) { row in
                            DulcetReaderListRow(item: row.item, library: library, isSeparated: true, takesFocusOnArrival: row.id == rows.first?.id)
                                .dulcetReaderRow(row.place, in: model)
                        }
                    }
#endif
                }
            }
            .dulcetLeavesDeletedFolder(folder, in: model.window, store: store)
#if os(iOS)
            .dulcetPageBarItem(.more, isShown: folder != nil) { if let folder { DulcetPlaylistFolderMenu(folder: folder, window: model.window) } }
#endif
        }
#if os(iOS)
        .dulcetPageBarItem(.action, isShown: store.offersNewPlaylist(in: library)) {
            DulcetNewPlaylistControl(library: library, folder: folder) { naming = true }
                .dulcetToolbarMenuTint()
                .accessibilityIdentifier("dulcet.playlists.new")
        }
        .dulcetPageBarItem(.sort, isShown: folder == nil) {
            Menu {
                DulcetLibraryCategoryControls(category: library.playlistsCategory, offersArtist: false, menuPresentation: true, offersFilter: false)
            } label: { Label(DulcetStrings.readerSortBy, systemImage: "arrow.up.arrow.down") }
            .dulcetToolbarMenuTint()
            .accessibilityIdentifier("dulcet.library.\(library.playlistsCategory).sort")
        }
        .modifier(DulcetFindInPlaylists(typed: $typed, library: library, isShown: folder == nil))
        .dulcetReadsPlaylistIdeas(store, in: library)
#else
        // What was typed while this page still had a field would go on hiding playlists.
        .onAppear { store.showAllPlaylists(in: library) }
#endif
        .dulcetPlaylistNamePrompt(isPresented: $naming, title: DulcetStrings.playlistNew, initial: "", confirm: DulcetStrings.playlistCreate) { name in
            store.playlistEditor?.createPlaylist(named: name, with: nil, inServerLibrary: library == .server, folder: folder?.rawID)
        }
    }

    private func tvControls(_ model: DulcetLibraryWindowModel) -> AnyView? {
#if os(tvOS)
        guard folder == nil, model.window?.items.isEmpty == false else { return nil }
        return AnyView(DulcetLibraryCategoryControls(category: library.playlistsCategory, offersArtist: false, offersFilter: false))
#else
        nil
#endif
    }

    private var playlistsEmptyState: DulcetReaderEmptyState? {
#if os(tvOS)
        return DulcetReaderEmptyState(title: DulcetStrings.readerNoPlaylists, hint: nil,
                                      systemImage: "music.note.list")
#else
        guard typed.isEmpty else { return nil }
        return DulcetReaderEmptyState(title: DulcetStrings.readerNoPlaylists, hint: nil, systemImage: "music.note.list",
            action: store.offersNewPlaylist(in: library) ? DulcetStateAction(DulcetStrings.playlistNew) { naming = true } : nil)
#endif
    }
}

#if os(iOS)
/// The field above a library's playlists.
private struct DulcetFindInPlaylists: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Binding var typed: String
    let library: DulcetLibraryPlace
    let isShown: Bool

    func body(content: Content) -> some View {
        if isShown {
            content
                .searchable(text: $typed, placement: .navigationBarDrawer(displayMode: .automatic), prompt: Text(DulcetStrings.findInPlaylists))
                .onChange(of: typed, initial: true) { _, typed in
                    // Marked as text, so that a name typed here -- "all", "favorites" -- is never a choice.
                    store.librarySession?.setLibraryCategory(library.playlistsCategory, filter: typed.isEmpty ? "all" : "text:" + typed)
                }
        } else {
            // The iPad's sidebar opens a folder over the page of all of them, with what was typed there still set.
            content.onAppear { store.showAllPlaylists(in: library) }
        }
    }
}
#endif

private extension DulcetPresentationStore {
    /// Takes back what a field once filtered a library's playlists by.
    func showAllPlaylists(in library: DulcetLibraryPlace) {
        guard let session = librarySession, session.libraryDepth.filters[library.playlistsCategory] ?? "all" != "all" else { return }
        session.setLibraryCategory(library.playlistsCategory, filter: "all")
    }
}
#endif

// MARK: - A playlist's page

struct DulcetPlaylistPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID

    var body: some View {
        // A playlist made here and since created on the server reopens under the server's id.
        let rawID = store.playlistEditor?.resolvedID(id.rawID) ?? id.rawID
        DulcetPlaylistPageContent(id: DulcetProviderItemID(providerInstanceID: id.providerInstanceID, rawID: rawID))
            .id(rawID)
    }
}

private struct DulcetPlaylistPageContent: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID
    @State private var editing = false
    @State private var renaming = false
    @State private var confirmingDelete = false
    @State private var addingSongs = false
    @State private var showsPeople = false
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @State private var editTitleUnderBar = false
    @State private var editTitleRowShown = true
    @State private var editListTop: CGFloat = 0
#endif

    var body: some View {
        DulcetReaderScreen(query: .playlist(rawID: id.rawID), showsDestinationStatus: true) { model in
            Group {
                if editing, let window = model.window, let edit = DulcetPlaylistEditContext(window: window, id: id) {
                    editList(window, context: edit)
                } else {
                    page(model)
                }
            }
            .dulcetPlaylistNamePrompt(
                isPresented: $renaming,
                title: DulcetStrings.playlistRename,
                initial: model.window?.header?.displayTitle ?? "",
                confirm: DulcetStrings.playlistRename
            ) { name in
                DulcetUIProofMarkers.detail("playlist.rename.submit", context: "id=\(id.rawID)")
                store.playlistEditor?.perform(.rename(playlistID: id.rawID, name: name))
            }
            .dulcetPlaylistDeleteConfirmation(name: model.window?.header?.displayTitle, isPresented: $confirmingDelete) {
                store.playlistEditor?.perform(.delete(playlistID: id.rawID)) { result in
                    guard result.record == .pending || result.record == .compactedAway else { return }
                    store.popReader(to: Array(store.readerPath.dropLast()))
                }
            }
#if !os(tvOS)
            .sheet(isPresented: $addingSongs) {
                DulcetPlaylistSongPicker(playlistID: id)
                    .environment(store)
            }
            .sheet(isPresented: $showsPeople) {
                if let item = model.window?.header, let people = store.librarySession?.playlistPeople {
                    DulcetPlaylistPeopleSheet(people: people, item: item) {
                        showsPeople = false
                        store.popReader(to: Array(store.readerPath.dropLast()))
                    }
                    .environment(store)
                }
            }
#endif
            .dulcetReadsPeople(of: model.window?.header, in: store)
        }
    }

    @ViewBuilder
    private func page(_ model: DulcetLibraryWindowModel) -> some View {
#if os(tvOS)
        if !dynamicTypeSize.isAccessibilitySize, let window = model.window,
           window.header != nil || !window.items.isEmpty || !Self.isUnavailable(window) {
            DulcetTVDetailColumns(title: window.header?.displayTitle ?? "", ground: window.header?.artwork) {
                tvHeader(window)
            } content: { _ in
                awaitingChoiceBanner
                problemBanner
                DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks) { window in
                    tracks(window, model: model)
                }
            }
        } else {
            stackedPage(model)
        }
#else
        stackedPage(model)
#endif
    }

#if os(tvOS)
    private func tvHeader(_ window: DulcetLibraryWindow) -> some View {
        let item = window.header
        let playable = window.playableTracks
        return DulcetTVDetailHeader(title: item?.displayTitle ?? DulcetStrings.playlistUntitledName,
                                    titleIdentifier: "dulcet.playlist.title") {
            if let item {
                DulcetArtworkView(artwork: item.artwork, size: DulcetTVDetailMetrics.artworkSize)
            }
        } detail: {
            if let detail = detailLine(item, window: window) {
                Text(detail)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(nil)
            }
            if let item { DulcetPlaylistPeopleLine(standing: item.standing) }
            if let item, let status = DulcetPlaylistPresentation.status(of: item) {
                Label(status, systemImage: item.hasPendingChanges || item.isLocalPlaylist ? "arrow.triangle.2.circlepath" : "person")
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.playlist.status")
            }
        } actions: {
            Button {
                store.pressPlay(playTarget(window)) {
                    store.playReaderTracks(playable, sourceKind: playlistSourceKind(window), sourceID: playlistSourceID(window), sourceName: item?.displayTitle ?? "")
                }
            } label: { DulcetPlayLabel(isPlaying: store.playsTarget(playTarget(window))) }
                .disabled(playable.isEmpty)
                .dulcetTakesFocusOnArrival(isEnabled: !playable.isEmpty)
                .accessibilityIdentifier("dulcet.playlist.play")
            Button {
                store.playReaderTracks(playable, shuffle: true, sourceKind: playlistSourceKind(window), sourceID: playlistSourceID(window), sourceName: item?.displayTitle ?? "")
            } label: { Label(DulcetStrings.shuffle, systemImage: "shuffle") }
                .disabled(playable.isEmpty)
                .accessibilityIdentifier("dulcet.playlist.shuffle")
            if let item {
                DulcetTVDetailMoreMenu(identifier: "dulcet.playlist.more") {
                    DulcetReaderItemMenuItems(item: item)
                }
                // An empty playlist has nothing to play; its menu is what the page can still do.
                .dulcetTakesFocusOnArrival(isEnabled: playable.isEmpty)
            }
        }
    }
#endif

    private func stackedPage(_ model: DulcetLibraryWindowModel) -> some View {
        listing(model)
#if os(macOS)
            .dulcetPageBarItem(.people, isShown: store.offersPeople(of: model.window?.header)) { peopleButton }
            .dulcetPageBarItem(.action, isShown: showsEdit(model.window)) { if let window = model.window { editButton(window) } }
            .dulcetPageBarItem(.more, isShown: model.window?.header != nil) { if let window = model.window, let item = window.header { moreMenu(item, in: window) } }
#elseif os(iOS)
            .toolbar {
                if let window = model.window { pageToolbar(window) }
            }
#endif
    }

    @ViewBuilder
    private func listing(_ model: DulcetLibraryWindowModel) -> some View {
#if os(macOS)
        if let window = model.window, !window.items.isEmpty {
            DulcetMacPlaylistSongs(
                model: model, window: window, playlistID: id,
                sourceKind: playlistSourceKind(window), sourceID: playlistSourceID(window)
            ) { width in
                header(window, width: width)
                awaitingChoiceBanner
                problemBanner
            }
        } else {
            scrollingPage(model)
        }
#else
        scrollingPage(model)
#endif
    }

    private func scrollingPage(_ model: DulcetLibraryWindowModel) -> some View {
        DulcetReaderListPage(
            title: model.window?.header?.displayTitle ?? "",
            keepsTVNavigationBar: false,
            titleInHeader: true,
            freshness: model.window?.freshness,
            songOrder: model.window?.items.map(\.id) ?? []
        ) { width in
            if let window = model.window {
                // Gone from the server, or never read and offline, with nothing kept: the core has
                // no playlist to name, so there is no title to show and nothing to play -- an empty header and
                // two disabled buttons would only push the statement down. What the page says
                // about a failed edit comes first, then the statement in place of the tracks.
                if window.header != nil || !window.items.isEmpty || !Self.isUnavailable(window) {
                    header(window, width: width)
#if os(iOS)
                        .padding(.bottom, DulcetSpacing.md)
#endif
                }
                awaitingChoiceBanner
                problemBanner
#if os(iOS)
                DulcetReaderListRows(model: model, subject: window.header == nil ? .list : .albumTracks,
                    emptyState: playlistEmptyState(window)) { window in
                    trackRows(window, model: model)
                }
#else
                DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks,
                    emptyState: playlistEmptyState(window)) { window in
                    tracks(window, model: model)
                }
#endif
            } else {
                ProgressView().frame(maxWidth: .infinity, minHeight: 120)
            }
        }
    }

    private static func isUnavailable(_ window: DulcetLibraryWindow) -> Bool {
        if case .unavailable = window.freshness { return true }
        return false
    }

    // MARK: Header

    /// The shared detail header: artwork, name, the count and comment, the sync status, then Play
    /// and Shuffle when songs exist. Edit is a toolbar button that Done replaces in the same place; Rename, Delete
    /// and the rest of the playlist's actions are in the toolbar's More.
    @ViewBuilder
    private func header(_ window: DulcetLibraryWindow, width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        let item = window.header
        let playable = window.playableTracks
        let download = store.playlistDownload(for: id)
        DulcetDetailHeader(
            title: item?.displayTitle ?? DulcetStrings.playlistUntitledName,
            titleIdentifier: "dulcet.playlist.title",
            metadata: detailLine(item, window: window),
            arrangement: arrangement,
            artworkSize: arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
        ) { size in
            if let item {
#if os(tvOS)
                DulcetArtworkView(artwork: item.artwork, size: size)
#else
                DulcetCollectionArtwork(covers: DulcetPlaylistPresentation.mosaicCandidates(in: window.items),
                                        fallback: item.artwork, size: size)
#endif
            }
        } credit: {
            EmptyView()
        } accessory: {
#if os(tvOS)
            if let item { DulcetPlaylistPeopleLine(standing: item.standing) }
#else
            if let item { DulcetPlaylistPeopleLine(standing: item.standing) { showsPeople = true } }
#endif
            if let item, let status = DulcetPlaylistPresentation.status(of: item) {
                Label(status, systemImage: item.hasPendingChanges || item.isLocalPlaylist ? "arrow.triangle.2.circlepath" : "person")
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.playlist.status")
            }
            DulcetPlaylistDownloadStatus(download: download)
#if !os(tvOS)
            if let item { DulcetPlaylistUpdateStatus(item: item) }
#endif
        } actions: {
            if !window.items.isEmpty {
#if os(iOS)
                DulcetSongListActions {
                    shuffleButton(window, playable: playable)
                } play: {
                    playButton(window, playable: playable, fillsWidth: true)
                } download: {
                    if store.offersPlaylistDownloads {
                        DulcetCollectionDownloadAction(state: .init(playlist: download),
                                                       identifier: "dulcet.playlist.downloadAction") { now in
                            if now { store.downloadPlaylistNow(id) } else { store.setPlaylistDownload(id, wanted: true) }
                        } remove: {
                            store.setPlaylistDownload(id, wanted: false)
                        }
                    }
                }
#else
                DulcetCollectionActions {
                    playButton(window, playable: playable)
                } secondary: {
                    shuffleButton(window, playable: playable)
                }
#endif
            }
        }
    }

    private func playButton(_ window: DulcetLibraryWindow, playable: [DulcetTrack], fillsWidth: Bool = false) -> some View {
        DulcetHeaderPlayAction(isEnabled: !playable.isEmpty, fillsWidth: fillsWidth, isCollectionAction: true,
                               isPlaying: store.playsTarget(playTarget(window))) {
            store.pressPlay(playTarget(window)) {
                store.playReaderTracks(playable, sourceKind: playlistSourceKind(window), sourceID: playlistSourceID(window), sourceName: window.header?.displayTitle ?? "")
            }
        }
        .accessibilityIdentifier("dulcet.playlist.play")
    }

    private func shuffleButton(_ window: DulcetLibraryWindow, playable: [DulcetTrack]) -> some View {
        DulcetHeaderShuffleAction(isEnabled: !playable.isEmpty) {
            store.playReaderTracks(playable, shuffle: true, sourceKind: playlistSourceKind(window), sourceID: playlistSourceID(window), sourceName: window.header?.displayTitle ?? "")
        }
        .accessibilityIdentifier("dulcet.playlist.shuffle")
    }

#if !os(tvOS)
    /// Edit and More. The header is a `List` cell, and a cell scrolled out of the list takes its
    /// toolbar items with it, so the page carries them instead of the header.
    @ToolbarContentBuilder
    private func pageToolbar(_ window: DulcetLibraryWindow) -> some ToolbarContent {
        if let item = window.header {
            if store.offersPeople(of: item) { ToolbarItem(placement: .primaryAction) { peopleButton } }
            if showsEdit(window) { ToolbarItem(placement: .primaryAction) { editButton(window) } }
            if item.keepTarget != nil {
                ToolbarItem(placement: .primaryAction) { DulcetPlaylistKeepButton(item: item, style: .glyph) }
            }
            ToolbarItem(placement: .primaryAction) { moreMenu(item, in: window) }
        }
    }

    private func showsEdit(_ window: DulcetLibraryWindow?) -> Bool {
        window?.header?.isEditable == true && store.playlistEditor != nil || window?.header?.standing.mayEditRules == true
    }

    private var peopleButton: some View {
        Button(DulcetStrings.playlistPeople, systemImage: "person.2.fill") { showsPeople = true }
            .dulcetToolbarMenuTint()
            .accessibilityIdentifier("dulcet.playlist.people.button")
#if os(macOS)
            .help(DulcetStrings.playlistPeople)
#endif
    }

    private func editButton(_ window: DulcetLibraryWindow) -> some View {
        // What can be edited is its songs, or the rules it has them by.
        let smart = window.header.flatMap { $0.standing.mayEditRules ? $0 : nil }
        let name = smart == nil ? DulcetStrings.playlistEdit : DulcetStrings.smartEdit
#if os(iOS)
        // Beside the tab bar of an upright iPad the longer name has no room: iOS 27 puts it and More into a menu of its own.
        let title = UIDevice.current.userInterfaceIdiom == .pad ? DulcetStrings.playlistEdit : name
#else
        let title = name
#endif
        // With a symbol that isn't shown: a Mac toolbar button of text alone kept, for VoiceOver, the name of the menu opened on the page before.
        return Button(title, systemImage: smart == nil ? "pencil" : "gearshape") {
            if let smart { store.playlistDialogs.smart = .init(playlist: smart) } else { editing = true }
        }
            .labelStyle(.titleOnly)
            .disabled(smart == nil ? DulcetPlaylistEditContext(window: window, id: id) == nil : !store.canChangeSmartPlaylists)
            .accessibilityLabel(name)
            .accessibilityIdentifier("dulcet.playlist.edit")
#if os(iOS)
            // In the label colour the header's content gave it when it carried the toolbar.
            .dulcetForeground(.primaryTextOnWindow)
#endif
    }

    private func moreMenu(_ item: DulcetReaderItem, in window: DulcetLibraryWindow) -> some View {
        DulcetPageMoreMenu(identifier: "dulcet.playlist.more") {
            playlistMenuItems(item, hasSongs: !window.items.isEmpty)
        }
        .dulcetToolbarMenuTint()
    }
#endif

#if !os(tvOS)
    /// The page's More. Delete here is the page's own, which closes the page once confirmed.
    private func playlistMenuItems(_ item: DulcetReaderItem, hasSongs: Bool) -> some View {
        DulcetPlaylistMenuItems(item: item, hasSongs: hasSongs, addSongs: { addingSongs = true }, rename: { renaming = true },
                                delete: { confirmingDelete = true })
    }
#endif

    private func playlistEmptyState(_ window: DulcetLibraryWindow) -> DulcetReaderEmptyState {
#if os(tvOS)
        let canAdd = false
#else
        let canAdd = window.header?.isEditable == true && store.playlistEditor != nil
        if let item = window.header, item.standing.mayEditRules, store.canChangeSmartPlaylists {
            return DulcetReaderEmptyState(title: DulcetStrings.readerEmptyList, hint: nil, systemImage: "gearshape",
                                          action: DulcetStateAction(DulcetStrings.smartEdit) { store.playlistDialogs.smart = .init(playlist: item) })
        }
#endif
        return DulcetReaderEmptyState(
            title: DulcetStrings.readerEmptyList,
            hint: nil,
            systemImage: "music.note.list",
            action: canAdd ? DulcetStateAction(
                DulcetStrings.playlistAddSongs,
                systemImage: "plus",
                accessibilityIdentifier: "dulcet.playlist.addSongs"
            ) { addingSongs = true } : nil
        )
    }

    private func detailLine(_ item: DulcetReaderItem?, window: DulcetLibraryWindow) -> String? {
        var parts: [String] = []
        if let count = item?.songCount ?? window.total {
            let songs = DulcetStrings.readerCount(.tracks, count)
#if os(tvOS)
            parts.append(songs)
#else
            let runtime = DulcetPlaylistPresentation.runtime(DulcetPlaylistPresentation.duration(of: window))
            parts.append(runtime.map { DulcetStrings.playlistLength(songs: songs, runtime: $0) } ?? songs)
#endif
        }
        if let comment = item?.comment, !comment.isEmpty { parts.append(comment) }
        return parts.isEmpty ? nil : parts.joined(separator: " \u{00B7} ")
    }

    /// A create in doubt the person said to decide later: its question, asked again from here.
    @ViewBuilder
    private var awaitingChoiceBanner: some View {
        if let editor = store.playlistEditor, editor.awaitingChoice[id.rawID] != nil {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                Text(DulcetStrings.playlistAwaitingChoice)
                    .font(.callout)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(nil)
                Button(DulcetStrings.playlistChoose) { editor.reask(id.rawID) }
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("dulcet.playlist.choose")
            }
            .padding(DulcetSpacing.sm)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.playlist.awaitingChoice")
        }
    }

    @ViewBuilder
    private var problemBanner: some View {
        if let editor = store.playlistEditor, let problem = editor.problems[id.rawID] {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                Text(problem.message)
                    .font(.callout)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(nil)
                HStack(spacing: DulcetSpacing.xs) {
                    if let change = problem.withdrawable {
                        Button(DulcetStrings.playlistWithdraw) {
                            editor.perform(.withdraw(playlistID: id.rawID, change: change))
                        }
                        .buttonStyle(.bordered)
                        .accessibilityIdentifier("dulcet.playlist.withdraw")
                    }
                    Button(DulcetStrings.playlistDismiss) { editor.dismissProblem(id.rawID) }
                        .buttonStyle(.bordered)
                }
            }
            .padding(DulcetSpacing.sm)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.playlist.problem")
        }
    }

    private func playlistSourceKind(_ window: DulcetLibraryWindow) -> DulcetPlaybackQueueSourceKind {
        window.header?.isLocalPlaylist == true ? .library : .playlist
    }

    /// A server playlist's Play shows Pause while it plays. A local playlist is played as the library
    /// (it has no source id of its own), so it cannot tell its music from other library plays.
    private func playTarget(_ window: DulcetLibraryWindow) -> DulcetPlayTarget? {
        window.header?.isLocalPlaylist == true ? nil : .collection(.playlist, id)
    }

    private func playlistSourceID(_ window: DulcetLibraryWindow) -> DulcetProviderItemID? {
        window.header?.isLocalPlaylist == true ? nil : id
    }

    // MARK: Tracks

    @ViewBuilder
    private func tracks(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        LazyVStack(alignment: .leading, spacing: 0) {
            trackRows(window, model: model)
        }
    }

    @ViewBuilder
    private func trackRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
#if os(iOS)
        let showsDuration = false
#else
        let showsDuration = true
#endif
        // By position: a playlist may hold one song twice (§18.6).
        ForEach(Array(window.items.enumerated()), id: \.offset) { index, item in
            DulcetReaderTrackRow(
                item: item, index: window.leadingOffset + index + 1,
                showsIndex: false,
                showsDuration: showsDuration,
                showsAdder: (window.header?.standing.people ?? 0) > 1,
                queueAddition: item.playableTrack.map {
                    DulcetQueueAddition(tracks: [$0], sourceKind: playlistSourceKind(window),
                                        sourceID: playlistSourceID(window), sourceDisplayName: window.header?.displayTitle ?? "")
                },
                isPlayingOne: { isPlayingOne(index, of: window) }
            ) { track in
                let picked = window.items.playableStarting(at: index)
                store.playReaderTracks(
                    picked.tracks,
                    startingAt: track,
                    startIndex: picked.startIndex,
                    sourceKind: playlistSourceKind(window),
                    sourceID: playlistSourceID(window),
                    sourceName: window.header?.displayTitle ?? ""
                )
            }
            .dulcetReaderRow(index, in: model)
            .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
        }
    }

    /// Whether this row of a song that is in the playlist more than once is the one that plays. Nil for any other song.
    private func isPlayingOne(_ index: Int, of window: DulcetLibraryWindow) -> Bool? {
        guard let track = window.items[index].playableTrack, store.isNowPlaying(track), window.leadingOffset == 0 else { return nil }
        let places = window.items.indices.filter { window.items[$0].id == window.items[index].id }
        guard places.count > 1, let id = playlistSourceID(window),
              let playing = store.playingOccurrence(of: track, in: .collection(playlistSourceKind(window), id)),
              places.indices.contains(playing) else { return nil }
        return places[playing] == index
    }

    // MARK: Editing

#if os(tvOS)
    private func editList(_ window: DulcetLibraryWindow, context: DulcetPlaylistEditContext) -> some View {
        EmptyView()
    }
#else
    private func editList(_ window: DulcetLibraryWindow, context: DulcetPlaylistEditContext) -> some View {
        let title = window.header?.displayTitle ?? DulcetStrings.playlistUntitledName
#if os(iOS)
        let barTitle = editTitleUnderBar || !editTitleRowShown ? title : ""
#endif
        return List {
#if os(iOS)
            // The bar's own large title keeps to one line, which cut a long name short.
            Section {
                Text(title)
                    .font(.largeTitle.bold())
                    .dulcetForeground(.primaryTextOnWindow)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                    .onGeometryChange(for: Bool.self) { [editListTop] proxy in
                        proxy.frame(in: .global).maxY <= editListTop
                    } action: { editTitleUnderBar = $0 }
                    // A quick flick takes the row away before it reports its last place.
                    .onAppear { editTitleRowShown = true }
                    .onDisappear { editTitleRowShown = false }
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
            }
#endif
            ForEach(Array(window.items.enumerated()), id: \.offset) { index, item in
                HStack(spacing: DulcetSpacing.xs) {
#if os(macOS)
                    Button {
                        store.playlistEditor?.perform(context.remove(index))
                    } label: {
                        Image(systemName: "minus.circle.fill").symbolRenderingMode(.multicolor)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(DulcetStrings.playlistRemove)
                    .accessibilityIdentifier("dulcet.playlist.entry.remove")
#endif
                    DulcetPlaylistEditIdentity(item: item)
                    Spacer(minLength: 0)
                }
                .accessibilityIdentifier("dulcet.playlist.entry")
                .accessibilityActions {
                    if index > 0 {
                        Button(DulcetStrings.playlistMoveUp) { store.playlistEditor?.perform(context.move(index, to: index - 1)) }
                    }
                    if index < window.items.count - 1 {
                        Button(DulcetStrings.playlistMoveDown) { store.playlistEditor?.perform(context.move(index, to: index + 1)) }
                    }
                    Button(DulcetStrings.playlistRemove) { store.playlistEditor?.perform(context.remove(index)) }
                }
            }
            .onMove { source, destination in
                guard let edit = context.move(source, toOffset: destination) else { return }
                store.playlistEditor?.perform(edit)
            }
            .onDelete { offsets in
                store.playlistEditor?.perform(context.remove(offsets))
            }
        }
#if os(iOS)
        .environment(\.editMode, .constant(.active))
        // Rows across the page, as on the playlist's own page. The system draws a held row square and
        // as wide as the list, which stuck out past the rounded corners of a grouped list.
        .listStyle(.plain)
        .contentMargins(.top, 0, for: .scrollContent)
        // A list that touches the sidebar runs on beneath it, and a held row covered the sidebar.
        .padding(.leading, horizontalSizeClass == .regular ? DulcetMetrics.listSidebarGap : 0)
        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).minY } action: { editListTop = $0 }
        .navigationTitle(barTitle)
        .toolbarTitleDisplayMode(.inline)
#else
        .navigationTitle(title)
#endif
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button(DulcetStrings.playlistAddSongs, systemImage: "plus") { addingSongs = true }
                    .accessibilityIdentifier("dulcet.playlist.addSongs")
            }
            ToolbarItem(placement: .confirmationAction) {
                Button(DulcetStrings.playlistDone) { editing = false }
                    .accessibilityIdentifier("dulcet.playlist.done")
            }
        }
    }
#endif
}

#if !os(tvOS)
/// A song while its playlist is edited: the cover, title and artist its row has on the playlist's
/// page, so Edit changes what can be done to the row and not which song it looks like.
private struct DulcetPlaylistEditIdentity: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private var metrics = DulcetSongRowMetrics()
    let item: DulcetReaderItem

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        layout {
            DulcetArtworkView(artwork: item.artwork, size: metrics.artworkSize)
            VStack(alignment: .leading, spacing: 0) {
                Text(item.displayTitle)
                    .font(DulcetSongRowMetrics.coverRowTitleFont)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                    .fixedSize(horizontal: false, vertical: true)
                if let artist = item.artistName, !artist.isEmpty {
                    Text(artist)
                        .font(DulcetSongRowMetrics.coverRowDetailFont)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                }
            }
        }
    }
}
#endif

/// The view a positional edit is made against: the entry ids of the publication on screen, whole
/// and in order (§18.6). Nil when the list on screen cannot be edited by position: not the
/// person's playlist, its entries not all present, or not a list that starts at the top.
struct DulcetPlaylistEditContext: Equatable {
    let playlistID: String
    let expected: [String]

    init?(window: DulcetLibraryWindow, id: DulcetProviderItemID) {
        guard let header = window.header, header.isEditable,
              window.itemsState == .present, window.leadingOffset == 0,
              window.coverage != .open else { return nil }
        switch window.freshness {
        case .live, .cached: break
        case .loading, .unavailable: return nil
        }
        playlistID = id.rawID
        expected = window.items.map(\.id.rawID)
    }

    func remove(_ index: Int) -> DulcetPlaylistEdit {
        .remove(playlistID: playlistID, indices: [index], expected: expected)
    }

    func remove(_ offsets: IndexSet) -> DulcetPlaylistEdit {
        .remove(playlistID: playlistID, indices: Array(offsets), expected: expected)
    }

    func move(_ from: Int, to: Int) -> DulcetPlaylistEdit {
        .move(playlistID: playlistID, from: from, to: to, expected: expected)
    }

    /// Rows dragged together, as moves of one row each, every one made against the list the ones before
    /// it leave.
    func moves(_ source: IndexSet, toOffset destination: Int) -> [DulcetPlaylistEdit] {
        var view = expected
        return DulcetRowMoves.steps(count: expected.count, from: source, to: destination).map { step in
            defer { view.insert(view.remove(at: step.from), at: step.to) }
            return .move(playlistID: playlistID, from: step.from, to: step.to, expected: view)
        }
    }

    /// Puts removed rows back where they were: added at the end, then moved up one by one.
    func undoing(removalOf offsets: IndexSet) -> [DulcetPlaylistEdit] {
        let removed = offsets.map { expected[$0] }
        var view = expected.enumerated().filter { !offsets.contains($0.offset) }.map(\.element)
        let end = view.count
        view += removed
        return [.append(playlistID: playlistID, songs: removed)]
            + offsets.enumerated().filter { end + $0.offset != $0.element }.map { place, offset in
                defer { view.insert(view.remove(at: end + place), at: offset) }
                return .move(playlistID: playlistID, from: end + place, to: offset, expected: view)
            }
    }

    /// `List.onMove` names the gap to drop into, counted before the row is taken out; the core
    /// names the row's final position. One row moves at a time.
    func move(_ source: IndexSet, toOffset destination: Int) -> DulcetPlaylistEdit? {
        guard source.count == 1, let from = source.first else { return nil }
        let to = destination > from ? destination - 1 : destination
        guard to != from else { return nil }
        return move(from, to: to)
    }
}

// MARK: - Context menus

#if !os(tvOS)
/// A playlist's own menu, on its page and in the Mac's sidebar: Add Songs, Rename and Delete for the
/// person's own playlist, around the actions every playlist's menu offers.
struct DulcetPlaylistMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// False where it is known to have none.
    var hasSongs = true
    let addSongs: () -> Void
    let rename: () -> Void
    let delete: () -> Void

    var body: some View {
        let edits = store.playlistEditor != nil
        if edits, item.isEditable || item.standing.mayRename {
            Section {
                if item.isEditable {
                    Button(DulcetStrings.playlistAddSongs, systemImage: "plus", action: addSongs)
                        .accessibilityIdentifier("dulcet.playlist.addSongs")
                }
                DulcetEditSmartRulesButton(item: item)
                if item.standing.mayRename {
                    Button(DulcetStrings.playlistRenameEllipsis, systemImage: "character.cursor.ibeam", action: rename)
                        .accessibilityIdentifier("dulcet.playlist.rename")
                }
            }
        }
        DulcetPlaylistMadeMenuItems(item: item, hasSongs: hasSongs)
        DulcetMoveToFolderMenu(item: item)
        DulcetReaderItemMenuItems(item: item, offersPlaylistChanges: false)
        if edits, item.standing.mayDelete {
            Section {
                Button(DulcetStrings.playlistDelete, systemImage: "trash", role: .destructive, action: delete)
                    .accessibilityIdentifier("dulcet.playlist.delete")
            }
        }
    }
}
#endif

/// Rename and Delete for the person's own playlist -- Delete confirmed first, by the same dialog as its
/// page -- and Add to Playlist for an album. Nothing for another user's playlist, which has no edit
/// affordance at all (§18.6).
struct DulcetPlaylistItemMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    var offersChanges = true

    var body: some View {
        if let editor = store.playlistEditor, store.isSessionItem(item.id) {
            switch item.kind {
            case .album:
                Button(DulcetStrings.playlistAddToEllipsis, systemImage: "text.badge.plus") {
                    editor.addition = .album(item.id.rawID, title: item.displayTitle)
                }
            case .playlist where offersChanges:
#if !os(tvOS)
                DulcetPlaylistMadeMenuItems(item: item)
                DulcetEditSmartRulesButton(item: item)
                if item.standing.mayRename {
                    Button(DulcetStrings.playlistRenameEllipsis, systemImage: "character.cursor.ibeam") {
                        store.playlistDialogs.renames = item
                    }
                    .accessibilityIdentifier("dulcet.playlist.rename")
                }
                DulcetMoveToFolderMenu(item: item)
#endif
                if item.standing.mayDelete {
                    Button(DulcetStrings.playlistDelete, systemImage: "trash", role: .destructive) {
                        // Recorded only once the person confirms (dulcetPlaylistSheets).
                        editor.requestDeletion(of: item.id.rawID, named: item.displayTitle)
                    }
                    .accessibilityIdentifier("dulcet.playlist.delete")
                }
            default:
                EmptyView()
            }
        }
    }
}

/// Which library a playlist is in (spec §29.9): somebody else's is kept in My Library or let go, one's own is
/// put in the Server Library or taken out, by those who may. It is one playlist wherever it is listed.
struct DulcetPlaylistLibraryMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        if item.kind == .playlist {
            DulcetPlaylistKeepButton(item: item)
            if item.standing.mayPublish, let editor = store.playlistEditor, store.isSessionItem(item.id) {
                let isIn = item.standing.inServerLibrary
                Button(isIn ? DulcetStrings.playlistUnpublish : DulcetStrings.playlistPublish,
                       systemImage: isIn ? "minus.circle" : "server.rack") {
                    editor.perform(.publish(playlistID: item.id.rawID, inServerLibrary: !isIn))
                }
                .accessibilityIdentifier("dulcet.playlist.publish")
            }
        }
    }
}

/// Download or Remove Download for a playlist (spec §14.5.2): its songs stay on this device and
/// follow its later edits. Removing keeps any song downloaded on its own.
struct DulcetPlaylistDownloadMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        if item.kind == .playlist, store.offersPlaylistDownloads {
            if let download = store.playlistDownload(for: item.id), download.wanted {
                if download.isWaitingForWiFi {
                    Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle") {
                        store.downloadPlaylistNow(item.id)
                    }
                    .accessibilityIdentifier("dulcet.playlist.downloadNow")
                } else if download.isWaitingForSpace && download.automatic || download.hasGivenUp {
                    Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                        store.setPlaylistDownload(item.id, wanted: true)
                    }
                    .accessibilityIdentifier("dulcet.playlist.download")
                }
                Button(DulcetStrings.removeDownload, systemImage: "minus.circle") {
                    store.setPlaylistDownload(item.id, wanted: false)
                }
                .accessibilityIdentifier("dulcet.playlist.removeDownload")
            } else {
                Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                    store.setPlaylistDownload(item.id, wanted: true)
                }
                .accessibilityIdentifier("dulcet.playlist.download")
            }
        }
    }
}

/// A downloaded playlist's state under its header: how far its download has come, or that it is
/// all here. Nothing while the playlist is not downloaded.
struct DulcetPlaylistDownloadStatus: View {
    let download: DulcetPlaylistDownload?

    var body: some View {
        if let download, download.wanted, download.songCount > 0 || !download.songsKnown {
            Group {
#if os(iOS)
                // The circle after Play says the rest.
                if download.isWaitingForSpace {
                    Label(DulcetStrings.downloadNotEnoughSpace, systemImage: "arrow.down.circle.dotted")
                } else if download.isWaitingForWiFi {
                    Label(DulcetStrings.downloadWaitingForWiFi, systemImage: "arrow.down.circle.dotted")
                } else if !download.isComplete, !download.isDownloading, !download.hasGivenUp {
                    Label(DulcetStrings.playlistDownloadWaiting, systemImage: "arrow.down.circle.dotted")
                }
#else
                if download.isComplete {
                    Label(DulcetStrings.downloaded, systemImage: "arrow.down.circle.fill")
                } else if download.hasGivenUp {
                    Label(DulcetStrings.downloadFailed, systemImage: "exclamationmark.circle.fill")
                } else if download.isWaitingForSpace {
                    Label(DulcetStrings.downloadNotEnoughSpace, systemImage: "arrow.down.circle.dotted")
                } else if download.isWaitingForWiFi {
                    Label(DulcetStrings.downloadWaitingForWiFi, systemImage: "arrow.down.circle.dotted")
                } else if download.pendingCount > 0 || !download.songsKnown {
                    Label {
                        Text(download.songsKnown
                             ? DulcetStrings.playlistDownloading(download.downloadedCount, of: download.songCount)
                             : DulcetStrings.downloading)
                    } icon: {
                        DulcetPlaylistDownloadRing(fraction: download.songCount == 0 ? 0
                            : Double(download.downloadedCount) / Double(download.songCount))
                    }
                } else {
                    // Wanted, not all here, nothing moving: waiting for a connection.
                    Label(DulcetStrings.playlistDownloadWaiting, systemImage: "arrow.down.circle.dotted")
                }
#endif
            }
            .font(.caption)
            .dulcetForeground(.secondaryTextOnWindow)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("dulcet.playlist.downloadStatus")
        }
    }
}

struct DulcetPlaylistDownloadRing: View {
    let fraction: Double
    /// The same glyph size as a song row's download badge, unless the ring stands on its own.
    var size = DulcetMetrics.songRowStatusGlyphSize
    var body: some View {
        ZStack {
            Circle().stroke(.tertiary, lineWidth: 2)
            Circle().trim(from: 0, to: max(0.04, min(1, fraction)))
                .stroke(.tint, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                .rotationEffect(.degrees(-90))
        }
        .frame(width: size, height: size)
        .animation(.easeInOut(duration: 0.3), value: fraction)
    }
}

/// "Add to Playlist…" for one track.
struct DulcetAddTrackToPlaylistMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack

    var body: some View {
        if let editor = store.playlistEditor, store.isSessionItem(track.id) {
            Button(DulcetStrings.playlistAddToEllipsis, systemImage: "text.badge.plus") {
                editor.addition = .songs([track.id.rawID], title: track.title)
            }
            .accessibilityIdentifier("dulcet.track.addToPlaylist")
        }
    }
}

// MARK: - The chooser and the questions

extension View {
    /// The Add to Playlist chooser and a create-in-doubt's question, wherever they are asked from.
    func dulcetPlaylistSheets(store: DulcetPresentationStore, isActive: Bool = true) -> some View {
        modifier(DulcetPlaylistSheets(store: store, editor: isActive ? store.librarySession?.playlists : nil))
#if !os(tvOS)
            .modifier(DulcetPlaylistRequestPresentation(store: store, maker: isActive ? store.librarySession?.playlistMaker : nil))
#endif
    }

    /// The one confirmation every playlist deletion goes through: its page's and its context menu's.
    /// An alert, not a confirmation dialog: the context menu's is asked from the root, where a
    /// confirmation dialog on macOS traps on the store's environment (the window-title test).
    func dulcetPlaylistDeleteConfirmation(name: String?, isPresented: Binding<Bool>, onConfirm: @escaping () -> Void) -> some View {
        alert(DulcetStrings.playlistDeleteQuestion(name), isPresented: isPresented) {
            Button(DulcetStrings.playlistDelete, role: .destructive, action: onConfirm)
                .accessibilityIdentifier("dulcet.playlist.delete.confirm")
            Button(DulcetStrings.playlistCancel, role: .cancel) {}
        } message: {
            Text(DulcetStrings.playlistDeleteConfirm)
        }
    }

    /// A name prompt: New Playlist, Rename.
    func dulcetPlaylistNamePrompt(
        isPresented: Binding<Bool>,
        title: String,
        field: String = DulcetStrings.playlistName,
        initial: String,
        confirm: String,
        onSubmit: @escaping (String) -> Void
    ) -> some View {
        modifier(DulcetPlaylistNamePrompt(isPresented: isPresented, title: title, field: field, initial: initial, confirm: confirm, onSubmit: onSubmit))
    }
}

private struct DulcetPlaylistNamePrompt: ViewModifier {
    @Binding var isPresented: Bool
    let title: String
    let field: String
    let initial: String
    let confirm: String
    let onSubmit: (String) -> Void
    @State private var name = ""

    func body(content: Content) -> some View {
        content
            .alert(title, isPresented: $isPresented) {
                TextField(field, text: $name)
                    .accessibilityIdentifier("dulcet.playlist.name")
                Button(confirm) {
                    let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !trimmed.isEmpty else { return }
                    onSubmit(trimmed)
                }
                .accessibilityIdentifier("dulcet.playlist.name.confirm")
                Button(DulcetStrings.playlistCancel, role: .cancel) {}
            }
            .onChange(of: isPresented) { _, presented in
                if presented { name = initial }
            }
            .dulcetAlertTakesTyping(isPresented)
    }
}

private struct DulcetPlaylistSheets: ViewModifier {
    let store: DulcetPresentationStore
    let editor: DulcetPlaylistEditor?

    func body(content: Content) -> some View {
        content
            .dulcetPlaylistAdditionPresentation(item: Binding(
                get: { editor?.addition },
                set: { editor?.addition = $0 }
            )) { addition in
                DulcetAddToPlaylistSheet(addition: addition)
                    .environment(store)
            }
            .dulcetPlaylistDeleteConfirmation(name: editor?.deletionNameToConfirm, isPresented: Binding(
                get: { editor?.deletionToConfirm != nil },
                set: { if !$0 { editor?.cancelDeletion() } }
            )) {
                editor?.confirmDeletion()
            }
            .alert(
                questionTitle,
                isPresented: Binding(
                    get: { editor?.question != nil },
                    // Every button answers or dismisses its own question; dismissing here too
                    // would drop the next queued one, which is already current by then.
                    set: { _ in }
                ),
                presenting: editor?.question
            ) { question in
                ForEach(DulcetPlaylistPresentation.choices(for: question), id: \.self) { choice in
                    button(for: choice, of: question)
                }
            } message: { question in
                Text(DulcetPlaylistPresentation.message(for: question))
            }
    }

    @ViewBuilder
    private func button(for choice: DulcetPlaylistQuestionChoice, of question: DulcetPlaylistQuestion) -> some View {
        switch choice {
        case let .adopt(candidate):
            Button(DulcetStrings.playlistItIsMine) { editor?.answer(question, choosing: candidate) }
        case let .delete(candidate):
            Button(DulcetStrings.playlistDeleteFromServer, role: .destructive) { editor?.answer(question, choosing: candidate) }
        case .createAgain:
            Button(DulcetStrings.playlistNoneOfThese) { editor?.answer(question, choosing: nil) }
        case .decideLater:
            Button(DulcetStrings.playlistDecideLater, role: .cancel) { editor?.dismissQuestion(question) }
        case .keep:
            Button(DulcetStrings.playlistKeepIt, role: .cancel) { editor?.dismissQuestion(question) }
        }
    }

    private var questionTitle: String {
        switch editor?.question?.kind {
        case .deleteMaybeCreated: DulcetStrings.playlistMaybeCreatedTitle
        default: DulcetStrings.playlistWhichIsYoursTitle
        }
    }
}

private extension View {
    /// A sheet, except on Apple TV: the system's sheet there is a small card that clips a focused
    /// row against its own edges and leaves the page it covers legible behind it. Menu closes it.
    @ViewBuilder
    func dulcetPlaylistAdditionPresentation<Item: Identifiable, Sheet: View>(
        item: Binding<Item?>, @ViewBuilder content: @escaping (Item) -> Sheet
    ) -> some View {
#if os(tvOS)
        fullScreenCover(item: item, content: content)
#else
        sheet(item: item, content: content)
#endif
    }
}

/// The playlists the person can add to, and New Playlist, for one addition.
private struct DulcetAddToPlaylistSheet: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var naming = false
    let addition: DulcetPlaylistAddition

    var body: some View {
#if os(tvOS)
        NavigationStack {
            DulcetReaderScreen(query: .playlists, showsDestinationStatus: true) { model in
                let editable = (model.window?.items ?? []).filter(\.isEditable)
                DulcetTVFormPage {
                    DulcetTVFormSection {
                        // A page of its own rather than the name alert: the TV's keyboard is a
                        // screen of its own, entered from a field the remote can reach.
                        NavigationLink {
                            DulcetNewPlaylistPage(addition: addition)
                        } label: {
                            DulcetTVFormRowLabel(title: DulcetStrings.playlistNew, systemImage: "plus", trailing: .disclosure)
                        }
                        .accessibilityIdentifier("dulcet.addToPlaylist.new")
                        ForEach(editable) { item in
                            Button {
                                store.playlistEditor?.add(addition, to: item.id.rawID)
                            } label: {
                                HStack(spacing: DulcetSpacing.sm) {
                                    DulcetArtworkView(artwork: item.artwork, size: 72)
                                    VStack(alignment: .leading, spacing: 0) {
                                        Text(item.displayTitle)
                                            .font(.callout)
                                            .dulcetForeground(.primaryTextOnWindow)
                                            .lineLimit(2)
                                        if let count = item.songCount {
                                            Text(DulcetStrings.readerCount(.tracks, count))
                                                .font(.caption)
                                                .dulcetForeground(.secondaryTextOnWindow)
                                        }
                                    }
                                }
                                .padding(.vertical, DulcetSpacing.xxs)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .contentShape(Rectangle())
                            }
                            .accessibilityIdentifier("dulcet.addToPlaylist.playlist")
                        }
                    }
                }
                .dulcetNavigationTitle(DulcetStrings.playlistAddTo, keepsTVNavigationBar: true)
            }
        }
#else
        NavigationStack {
            DulcetReaderScreen(query: .playlists, showsDestinationStatus: true) { model in
                List {
                    Button(DulcetStrings.playlistNewEllipsis, systemImage: "plus") { naming = true }
                        .accessibilityIdentifier("dulcet.addToPlaylist.new")
                    ForEach((model.window?.items ?? []).filter(\.isEditable)) { item in
                        Button {
                            store.playlistEditor?.add(addition, to: item.id.rawID)
                        } label: {
                            HStack(spacing: DulcetSpacing.sm) {
                                DulcetReaderItemArtwork(item: item, size: DulcetMetrics.denseRowArtworkSize)
                                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                                    Text(item.displayTitle)
                                        .dulcetForeground(.primaryTextOnWindow)
                                        .lineLimit(nil)
                                    if let count = item.songCount {
                                        Text(DulcetStrings.readerCount(.tracks, count)).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                                    }
                                }
                            }
                            .padding(.vertical, DulcetSpacing.xxs)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(Rectangle())
                        }
#if os(macOS)
                        .buttonStyle(.plain)
#endif
                        .accessibilityIdentifier("dulcet.addToPlaylist.playlist")
                    }
                }
            }
            .navigationTitle(DulcetStrings.playlistAddTo)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(DulcetStrings.playlistCancel) {
                        store.playlistEditor?.addition = nil
                    }
                }
            }
        }
#if os(macOS)
        .frame(minWidth: 360, minHeight: 420)
#endif
        .dulcetPlaylistNamePrompt(isPresented: $naming, title: DulcetStrings.playlistNew, initial: "", confirm: DulcetStrings.playlistCreate) { name in
            store.playlistEditor?.createPlaylist(named: name, with: addition)
        }
#endif
    }
}

#if os(tvOS)
/// New Playlist on the TV: a name, then Create, which makes the playlist holding the addition and
/// closes the chooser.
private struct DulcetNewPlaylistPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let addition: DulcetPlaylistAddition
    @State private var name = ""

    var body: some View {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        DulcetTVFormPage {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                Text(DulcetStrings.playlistName)
                    .font(.headline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .padding(.horizontal, DulcetTVFocusedRowButtonStyle.plateInset)
                DulcetTVTextField(label: DulcetStrings.playlistName, text: $name)
                    .accessibilityIdentifier("dulcet.playlist.name")
            }
            Button {
                store.playlistEditor?.createPlaylist(named: trimmed, with: addition)
            } label: {
                Text(DulcetStrings.playlistCreate)
                    .frame(minWidth: 240)
            }
                .buttonStyle(DulcetTVActionButtonStyle())
                .disabled(trimmed.isEmpty)
                .accessibilityIdentifier("dulcet.playlist.name.confirm")
                .frame(maxWidth: .infinity)
        }
        .dulcetNavigationTitle(DulcetStrings.playlistNew, keepsTVNavigationBar: true)
    }
}
#endif
#endif
