#if os(macOS) || os(iOS)
import SwiftUI

struct DulcetPlaylistSongPickerSelection {
    private(set) var tracks: [DulcetTrack] = []
    var songIDs: [String] { tracks.map { $0.id.rawID } }

    func contains(_ track: DulcetTrack) -> Bool {
        tracks.contains { $0.id == track.id }
    }

    mutating func toggle(_ track: DulcetTrack) {
        if let index = tracks.firstIndex(where: { $0.id == track.id }) {
            tracks.remove(at: index)
        } else {
            tracks.append(track)
        }
    }

    func canCommit(to playlist: DulcetProviderItemID, accountProviderID: String) -> Bool {
        playlist.providerInstanceID == accountProviderID
            && tracks.allSatisfy { $0.id.providerInstanceID == accountProviderID }
    }

    @MainActor
    func commit(using editor: DulcetPlaylistEditor, playlistID: String) {
        editor.appendSongs(songIDs, to: editor.resolvedID(playlistID))
    }
}

struct DulcetPlaylistSongPicker: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    let playlistID: DulcetProviderItemID

    @State private var source = Source.search
    @State private var query = ""
    @State private var searchModel = DulcetReaderSearchModel()
    @State private var selection = DulcetPlaylistSongPickerSelection()
    @State private var committed = false
    @FocusState private var searchFocused: Bool

    private enum Source: Hashable {
        case search
        case library
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: DulcetSpacing.sm) {
                Picker(DulcetStrings.playlistAddSongs, selection: $source) {
                    Text(DulcetStrings.search).tag(Source.search)
                    Text(DulcetStrings.library).tag(Source.library)
                }
                .pickerStyle(.segmented)
                .dulcetContentMarginPadding()
                if !selection.tracks.isEmpty {
                    Text(DulcetStrings.playlistPickedCount(selection.tracks.count))
                        .font(.subheadline)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .dulcetContentMarginPadding()
                        .accessibilityIdentifier("dulcet.playlist.addSongs.selection")
                }
                Group {
                    if source == .search {
                        searchField
                        searchContent
                    } else {
                        libraryContent
                    }
                }
                .id(source)
            }
            .padding(.top, DulcetSpacing.sm)
            .background(Color.dulcetWindow)
            .navigationTitle(DulcetStrings.playlistAddSongs)
#if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
#endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(DulcetStrings.playlistDone, action: commit)
                        .disabled(committed)
                        .accessibilityIdentifier("dulcet.playlist.addSongs.done")
                }
            }
            .onAppear(perform: openSearch)
            .onDisappear { searchModel.close() }
            .onChange(of: query) { _, value in searchModel.updateQuery(value) }
            .onChange(of: source) { _, value in
                if value == .library { searchFocused = false }
            }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in openSearch() }
        }
#if os(macOS)
        // A Mac sheet is as tall as its content asks, and a list asks for nothing: no song showed.
        .frame(minWidth: DulcetMetrics.macPickerSheetSize.width, minHeight: DulcetMetrics.macPickerSheetSize.height)
#endif
    }

    private func openSearch() {
        guard let session = store.librarySession else { return }
        searchModel.open(in: session, query: query)
    }

    private var searchField: some View {
        HStack(spacing: DulcetSpacing.xs) {
            Image(systemName: "magnifyingglass")
                .dulcetForeground(.secondaryTextOnControl)
                .accessibilityHidden(true)
            TextField(DulcetStrings.playlistAddSongsSearch, text: $query)
                .textFieldStyle(.plain)
                .focused($searchFocused)
                .accessibilityIdentifier("dulcet.playlist.addSongs.search")
            if !query.isEmpty {
                Button { query = "" } label: {
                    Image(systemName: "xmark.circle.fill")
                        .dulcetForeground(.secondaryTextOnControl)
                        .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(DulcetStrings.searchClearQuery)
                .accessibilityShowsLargeContentViewer()
                .accessibilityIdentifier("dulcet.playlist.addSongs.clear")
            }
        }
        .padding(.horizontal, DulcetSpacing.sm)
        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
        .background(Color.dulcetControl, in: Capsule())
        .dulcetContentMarginPadding()
    }

    @ViewBuilder
    private var searchContent: some View {
        // Only the songs of an answer count here: an album that is known says nothing about them.
        // A song that can't play without a connection can still be put into the playlist.
        let songs = searchModel.current.map { found in
            DulcetReaderSearchPublication(query: found.query, sequence: found.sequence, scope: found.scope, rows: found.rows.filter {
                $0.result.kind == .track && $0.id.providerInstanceID == store.librarySession?.account?.providerInstanceID
            }, serverPending: found.serverPending)
        }
        let rows = songs?.rows ?? []
        let content = DulcetReaderSearchContent(query: query, publication: songs,
                                                isDeviceOnly: store.librarySession?.mode == .deviceOnly || store.librarySession?.isDeviceOffline == true) { _ in }
        if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            DulcetStateMessage(symbol: "magnifyingglass", title: DulcetStrings.playlistAddSongsSearch)
        } else if !rows.isEmpty {
            List(Array(rows.enumerated()), id: \.element.id) { index, row in
                if let track = row.result.playableTrack {
                    songRow(track, rating: row.rating)
                        .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                }
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
        } else {
            switch content.presentation {
            case .idle, .waiting, .checkingDevice:
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            case .failed, .offlineNoMatches:
                DulcetStateMessage(symbol: "magnifyingglass", title: DulcetStrings.readerSearchOfflineEmptyTitle)
            case .rows, .noMatches:
                DulcetStateMessage(
                    symbol: "magnifyingglass",
                    title: DulcetStrings.readerSearchEmptyTitle,
                    message: DulcetStrings.searchEmptyBody
                )
            }
        }
    }

    private var libraryContent: some View {
        DulcetReaderScreen(query: .songs) { model in
#if os(iOS)
            List {
                DulcetReaderListRows(model: model) { window in
                    ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                        if let track = item.playableTrack {
                            songRow(track, rating: item.rating)
                                .dulcetReaderRow(index, in: model)
                                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                        }
                    }
                }
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
#else
            ScrollView {
                DulcetReaderListBody(model: model) { window in
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                            if let track = item.playableTrack {
                                songRow(track, rating: item.rating)
                                    .dulcetReaderRow(index, in: model)
                                    .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                            }
                        }
                    }
                }
            }
#endif
        }
    }

    private func songRow(_ track: DulcetTrack, rating: Int?) -> some View {
        let selected = selection.contains(track)
        return DulcetTrackRow(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            showAlbum: true,
            index: 0,
            showsIndex: false,
            onActivate: { selection.toggle(track) },
            publishedRating: rating,
            activationIdentifier: "dulcet.playlist.addSongs.song",
            selection: DulcetTrackRowSelection(
                isSelected: selected,
                identifier: "dulcet.playlist.addSongs.toggle",
                accessibilityLabel: DulcetStrings.playlistSongAction(add: !selected, title: track.title),
                accessibilityHint: DulcetStrings.playlistSongAction(add: !selected, title: track.title),
                accessibilityValue: selected ? DulcetStrings.playlistSongAdded : nil
            )
        ) {
            EmptyView()
        }
        .showingDuration(false)
    }

    private func commit() {
        guard !committed else { return }
        guard let accountProviderID = store.librarySession?.account?.providerInstanceID,
              selection.canCommit(to: playlistID, accountProviderID: accountProviderID) else { return }
        committed = true
        guard let editor = store.librarySession?.playlists else {
            dismiss()
            return
        }
        selection.commit(using: editor, playlistID: playlistID.rawID)
        dismiss()
    }
}
#endif
