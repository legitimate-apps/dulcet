#if os(macOS) || os(iOS)
import SwiftUI

struct DulcetPlaylistSongPicker: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    let playlistID: DulcetProviderItemID

    @State private var source = Source.search
    @State private var query = ""
    @State private var searchModel = DulcetReaderSearchModel()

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
                if source == .search {
                    searchField
                    searchContent
                } else {
                    libraryContent
                }
            }
            .padding(.top, DulcetSpacing.sm)
            .background(Color.dulcetWindow)
            .navigationTitle(DulcetStrings.playlistAddSongs)
#if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
#endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(DulcetStrings.playlistDone) { dismiss() }
                        .accessibilityIdentifier("dulcet.playlist.addSongs.done")
                }
            }
            .onAppear(perform: openSearch)
            .onDisappear { searchModel.close() }
            .onChange(of: query) { _, value in searchModel.updateQuery(value) }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in openSearch() }
        }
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
                .accessibilityIdentifier("dulcet.playlist.addSongs.search")
        }
        .padding(.horizontal, DulcetSpacing.sm)
        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
        .background(Color.dulcetControl, in: Capsule())
        .dulcetContentMarginPadding()
    }

    @ViewBuilder
    private var searchContent: some View {
        let rows = searchModel.current?.rows.filter {
            $0.result.kind == .track && !$0.isUnavailableOffline
                && $0.id.providerInstanceID == store.librarySession?.account?.providerInstanceID
        } ?? []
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
        } else if searchModel.current == nil {
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            DulcetStateMessage(
                symbol: "magnifyingglass",
                title: DulcetStrings.readerSearchEmptyTitle,
                message: DulcetStrings.searchEmptyBody
            )
        }
    }

    private var libraryContent: some View {
        DulcetReaderScreen(query: .songs) { model in
            DulcetReaderListBody(model: model) { window in
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                        if !item.isUnavailableOffline, let track = item.playableTrack {
                            songRow(track, rating: item.rating)
                                .dulcetReaderRow(index, in: model)
                                .dulcetSongRowSeparator(above: index > 0, songRowShowingIndex: false, artwork: true)
                        }
                    }
                }
            }
        }
    }

    private func songRow(_ track: DulcetTrack, rating: Int?) -> some View {
        DulcetTrackRow(
            track: track.replacingDownloadState(store.downloadState(for: track)),
            showAlbum: true,
            index: 0,
            showsIndex: false,
            onActivate: { add(track) },
            publishedRating: rating,
            activationIdentifier: "dulcet.playlist.addSongs.song"
        ) {
            EmptyView()
        }
        .showingDuration(false)
    }

    private func add(_ track: DulcetTrack) {
        guard let editor = store.librarySession?.playlists,
              store.librarySession?.account?.providerInstanceID == track.id.providerInstanceID else { return }
        editor.appendSongs([track.id.rawID], to: editor.resolvedID(playlistID.rawID))
        dismiss()
    }
}
#endif
