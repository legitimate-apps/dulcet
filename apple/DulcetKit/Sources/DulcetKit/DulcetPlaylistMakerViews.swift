#if !os(tvOS)
import SwiftUI

// A playlist before it is there (spec §30.6): the covers it starts from, and a small sign that it is an idea. While
// it is being made, the songs the maker looks at come into those places and dots walk around them. Made, it is a playlist.

extension DulcetPresentationStore {
    /// Playlists made on request, where somebody makes them for this server.
    var playlistMaker: DulcetPlaylistMaker? { librarySession?.playlistMaker.flatMap { $0.isOffered ? $0 : nil } }

    /// A made one opens its playlist, any other its request.
    func openPlaylistRecipe(_ recipe: DulcetPlaylistRecipe) {
        if let playlist = recipe.playlistID, !recipe.isActive {
            pushReaderPage(.playlist(playlist))
        } else {
            librarySession?.playlistMaker?.opened = recipe
        }
    }
}

// The pages ask, not the rows they show: a row with nothing in it yet never appears, so it could not ask.
extension View {
    /// On a list of playlists: who makes them here, and their ideas.
    func dulcetReadsPlaylistIdeas(_ store: DulcetPresentationStore, in library: DulcetLibraryPlace) -> some View {
        task(id: store.librarySession?.readerGeneration) {
            if library == .myLibrary { store.librarySession?.playlistMaker?.refresh() }
        }
    }

    /// On an artist's page: the artist's "… Essentials".
    func dulcetReadsPlaylist(_ store: DulcetPresentationStore, ofArtist id: DulcetProviderItemID) -> some View {
        task(id: DulcetArtistPlaylistLook(artist: id, generation: store.librarySession?.readerGeneration, isOffered: store.playlistMaker != nil)) {
            store.librarySession?.playlistMaker?.look(atArtist: id.rawID)
        }
    }
}

private extension View {
    /// While this is on screen and `recipe` is being made, how it is going is asked for, and at once when the server is back.
    func dulcetFollows(_ recipe: DulcetPlaylistRecipe, in store: DulcetPresentationStore) -> some View {
        task(id: [recipe.isActive, store.connectionTrouble == nil]) { if recipe.isActive { await store.playlistMaker?.follow(recipe.id) } }
    }
}

private struct DulcetArtistPlaylistLook: Hashable {
    let artist: DulcetProviderItemID
    let generation: Int?
    let isOffered: Bool
}

struct DulcetPlaylistRecipeArtwork: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let recipe: DulcetPlaylistRecipe
    let size: CGFloat

    var body: some View {
        Group {
            if let first = recipe.covers.first {
                DulcetCollectionArtwork(covers: recipe.covers, fallback: first, size: size)
                    .animation(.easeInOut(duration: 0.35), value: recipe.covers)
            } else {
                Image(systemName: "music.note.list")
                    .font(.system(size: size * 0.3))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .frame(width: size, height: size)
            }
        }
        .overlay(alignment: .bottomTrailing) { if recipe.isOutline, !recipe.isActive { sign } }
        .overlay { if recipe.isActive { edge } }
        .accessibilityHidden(true)
        .dulcetFollows(recipe, in: store)
    }

    /// In the corner and on the disc where an album has its +.
    private var sign: some View {
        let side = min(DulcetMetrics.coverButtonSize, size * DulcetMetrics.ideaSignShare)
        return Image(systemName: "sparkles")
            .font(.system(size: side * 0.5, weight: .semibold))
            .dulcetForeground(.primaryTextOnRegularMaterial)
            .frame(width: side, height: side)
            .background(.regularMaterial, in: Circle())
            .overlay { Circle().strokeBorder(.primary.opacity(0.12), lineWidth: 0.5) }
            .padding(size < DulcetMetrics.shelfTileWidth ? DulcetSpacing.xxs : DulcetSpacing.xs)
    }

    @ViewBuilder private var edge: some View {
        if !reduceMotion {
            TimelineView(.animation(minimumInterval: 1 / 30)) { time in
                dots(from: -(time.date.timeIntervalSinceReferenceDate * 16).truncatingRemainder(dividingBy: DulcetMetrics.outlineDotSpacing))
            }
        } else {
            dots(from: 0)
        }
    }

    private func dots(from phase: CGFloat) -> some View {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
            .inset(by: DulcetMetrics.outlineDotSize / 2)
            .stroke(.tint,
                    style: StrokeStyle(lineWidth: DulcetMetrics.outlineDotSize, lineCap: .round, dash: [0.01, DulcetMetrics.outlineDotSpacing], dashPhase: phase))
    }
}

/// "… Essentials" on an artist's page, made or not. Nothing for an artist with too few songs.
struct DulcetArtistPlaylistRow: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID

    var body: some View {
        if let recipe = store.playlistMaker?.recipe(ofArtist: id.rawID) {
            Button { store.openPlaylistRecipe(recipe) } label: {
                HStack(spacing: DulcetSpacing.sm) {
                    DulcetPlaylistRecipeArtwork(recipe: recipe, size: DulcetMetrics.playlistRowArtworkSize)
                    Text(recipe.displayTitle)
                        .font(.headline)
                        .dulcetForeground(.primaryTextOnWindow)
                        .multilineTextAlignment(.leading)
                    Spacer(minLength: 0)
                    if !recipe.isOutline {
                        Image(systemName: "chevron.forward")
                            .font(.subheadline.weight(.semibold))
                            .dulcetForeground(.secondaryTextOnWindow)
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(recipe.isOutline ? DulcetStrings.playlistMakeNamed(recipe.displayTitle) : recipe.displayTitle)
            .accessibilityIdentifier("dulcet.artist.essentials")
        }
    }
}

/// What they want to hear, in their own words. Everything else about a request is on its sheet.
private struct DulcetPlaylistWordsField: View {
    let maker: DulcetPlaylistMaker
    @State private var words = ""

    private var said: String { words.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            HStack(spacing: DulcetSpacing.xs) {
                TextField(DulcetStrings.playlistWords, text: $words)
                    .textFieldStyle(.plain)
                    .submitLabel(.go)
                    .onSubmit(send)
                    .accessibilityIdentifier("dulcet.playlists.words")
                if maker.isAsking {
                    ProgressView().controlSize(.small)
                } else if !said.isEmpty {
                    Button(DulcetStrings.playlistMake, systemImage: "arrow.up.circle.fill", action: send)
                        .labelStyle(.iconOnly)
                        .font(.title2)
                        .buttonStyle(.plain)
                        .dulcetForeground(.accentIconOnWindow)
                        .accessibilityIdentifier("dulcet.playlists.words.make")
                }
            }
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .padding(.horizontal, DulcetSpacing.md)
            .background(.quaternary, in: Capsule())
            if let problem = maker.askProblem {
                Text(problem)
                    .font(.callout)
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.playlists.words.failed")
            }
        }
        .padding(.bottom, DulcetSpacing.md)
    }

    private func send() {
        guard !said.isEmpty else { return }
        maker.make(words: said) { words = "" }
    }
}

/// Over a person's playlists, where somebody makes them: the words for a new one, and what a maker thinks they
/// would like. One that is being made stays until it is a playlist.
struct DulcetPlaylistIdeasShelf: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var textSize
    let width: CGFloat

    var body: some View {
        if let maker = store.playlistMaker { DulcetPlaylistWordsField(maker: maker) }
        if let ideas = store.playlistMaker?.ideas, !ideas.isEmpty {
            let side = DulcetListenNowShelfMetrics.tileWidth(pageWidth: width, accessibilityText: textSize.isAccessibilitySize)
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                Text(DulcetStrings.playlistIdeas)
                    .font(.title2.bold())
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityAddTraits(.isHeader)
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(alignment: .top, spacing: DulcetLibraryMetrics.shelfTileSpacing) {
                        ForEach(ideas) { tile($0, side: side) }
                    }
                    .padding(.vertical, DulcetSpacing.xs)
                }
                .modifier(DulcetEdgeToEdgeShelf(pageWidth: width))
            }
            .padding(.bottom, DulcetSpacing.md)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.playlists.ideas")
        }
    }

    private func tile(_ recipe: DulcetPlaylistRecipe, side: CGFloat) -> some View {
        Button { store.openPlaylistRecipe(recipe) } label: {
            VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
                DulcetPlaylistRecipeArtwork(recipe: recipe, size: side)
                Text(recipe.displayTitle)
                    .font(.subheadline.weight(.medium))
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(textSize.isAccessibilitySize ? nil : 2)
                    .multilineTextAlignment(.leading)
            }
            .frame(width: side, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button(DulcetStrings.playlistIdeaRemove, systemImage: "xmark") { store.playlistMaker?.remove(recipe) }
                .accessibilityIdentifier("dulcet.playlist.idea.remove")
        }
        .accessibilityLabel(DulcetStrings.playlistMakeNamed(recipe.displayTitle))
        .accessibilityIdentifier("dulcet.playlist.idea.\(recipe.id)")
    }
}

/// A request: Make as it stands, add a few words, or open it to read and change what is asked and see what goes in.
struct DulcetPlaylistRequestSheet: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    let maker: DulcetPlaylistMaker
    let recipe: DulcetPlaylistRecipe
    @State private var words = ""
    @State private var request = ""
    @State private var makerID = ""
    @State private var isOpen = false
    @State private var ingredients: [DulcetPlaylistIngredient] = []
#if os(iOS)
    /// How tall its bar, what it shows and the button at its foot are: the sheet is as tall as the three together.
    @State private var barHeight: CGFloat = 0
    @State private var contentHeight: CGFloat = 0
    @State private var footHeight: CGFloat = 0
    private var height: CGFloat { barHeight + contentHeight + (recipe.isActive ? 0 : footHeight) }
#else
    @FocusState private var isTyping: Bool
#endif

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                    if recipe.isActive {
                        making
                    } else {
                        head
                        if isOpen { inside }
                        TextField(DulcetStrings.playlistAnythingElse, text: $words, axis: .vertical)
                            .textFieldStyle(.plain)
#if os(macOS)
                            .focused($isTyping)
#endif
                            .padding(DulcetSpacing.sm)
                            .background(.quaternary, in: RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
                            .accessibilityIdentifier("dulcet.playlist.request.words")
                        if let problem = maker.problem(of: recipe) {
                            Text(problem)
                                .font(.callout)
                                .dulcetForeground(.primaryTextOnWindow)
                                .accessibilityIdentifier("dulcet.playlist.request.failed")
                        }
                    }
                }
                .padding(DulcetSpacing.lg)
#if os(iOS)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { contentHeight = $0 }
#endif
            }
#if os(iOS)
            .scrollBounceBehavior(.basedOnSize)
            .onGeometryChange(for: CGFloat.self) { $0.safeAreaInsets.top } action: { barHeight = $0 }
            .modifier(DulcetSheetFoot { foot })
#endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(recipe.isActive ? DulcetStrings.playlistDone : DulcetStrings.playlistCancel) { dismiss() }
                        .accessibilityIdentifier("dulcet.playlist.request.done")
                }
#if os(macOS)
                if !recipe.isActive {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(makeTitle, action: make)
                            .disabled(maker.sending.contains(recipe.id))
                            .accessibilityIdentifier("dulcet.playlist.request.make")
                    }
                }
#endif
            }
        }
        .onAppear {
            request = recipe.request
            makerID = suggestedMakerID
        }
#if os(iOS)
        .modifier(DulcetFittedSheet(height: height))
#else
        .task { isTyping = true }
        .frame(width: 460, height: recipe.isActive ? 340 : isOpen ? 520 : 236) // design-token: allow the request's own window size on the Mac
#endif
    }

#if os(iOS)
    /// Make stays in sight however long the request is, above the keyboard too.
    @ViewBuilder private var foot: some View {
        if !recipe.isActive {
            DulcetProminentAction(makeTitle, isEnabled: !maker.sending.contains(recipe.id), isDefaultAction: true, fillsWidth: true,
                                  controlSize: .large, accessibilityIdentifier: "dulcet.playlist.request.make", action: make)
                .padding(.horizontal, DulcetSpacing.lg)
                .padding(.bottom, DulcetSpacing.lg)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { footHeight = $0 }
        }
    }
#endif

    private var head: some View {
        Button { withAnimation(.snappy) { isOpen.toggle() } } label: {
            HStack(spacing: DulcetSpacing.md) {
                DulcetPlaylistRecipeArtwork(recipe: recipe, size: DulcetMetrics.rowArtworkMaxSize)
                Text(recipe.displayTitle)
                    .font(.title3.weight(.semibold))
                    .dulcetForeground(.primaryTextOnWindow)
                    .multilineTextAlignment(.leading)
                Spacer(minLength: 0)
                Image(systemName: "chevron.down")
                    .rotationEffect(.degrees(isOpen ? 180 : 0))
                    .dulcetForeground(.secondaryTextOnWindow)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint(DulcetStrings.playlistRequest)
        .accessibilityIdentifier("dulcet.playlist.request.open")
    }

    @ViewBuilder private var inside: some View {
        TextField(DulcetStrings.playlistRequest, text: $request, axis: .vertical)
            .textFieldStyle(.plain)
            .accessibilityIdentifier("dulcet.playlist.request.text")
        VStack(alignment: .leading, spacing: 0) {
            if maker.makers.count > 1 {
                HStack {
                    Text(DulcetStrings.playlistMadeBy).dulcetForeground(.primaryTextOnWindow)
                    Spacer(minLength: DulcetSpacing.xs)
                    Picker(DulcetStrings.playlistMadeBy, selection: $makerID) {
                        ForEach(maker.makers) { Text($0.name).tag($0.id) }
                    }
                    .labelsHidden()
                    .fixedSize()
#if os(iOS)
                    .padding(.trailing, -DulcetSpacing.sm) // The menu's own margin; its name ends where the rows' numbers do.
#endif
                    .accessibilityIdentifier("dulcet.playlist.request.maker")
                }
                .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                Divider()
            }
            ForEach(Array(ingredients.filter { $0.count != 0 }.enumerated()), id: \.offset) { _, item in
                NavigationLink {
                    ScrollView {
                        Text(verbatim: item.text)
                            .font(.callout)
                            .dulcetForeground(.primaryTextOnWindow)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(DulcetSpacing.lg)
                    }
                    .navigationTitle(DulcetStrings.playlistIngredient(item))
                } label: {
                    HStack {
                        Text(DulcetStrings.playlistIngredient(item)).dulcetForeground(.primaryTextOnWindow)
                        Spacer(minLength: DulcetSpacing.xs)
                        if let count = item.count {
                            Text(count.formatted()).monospacedDigit().dulcetForeground(.secondaryTextOnWindow)
                        }
                        Image(systemName: "chevron.forward").font(.subheadline.weight(.semibold)).dulcetForeground(.secondaryTextOnWindow)
                    }
                    .padding(.vertical, DulcetSpacing.sm)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                Divider()
            }
        }
        .task(id: request) {
            // What goes in follows the words, once they rest.
            try? await Task.sleep(for: .milliseconds(ingredients.isEmpty ? 0 : 600))
            guard !Task.isCancelled else { return }
            maker.ingredients(of: recipe, asked: asked) { if let items = $0 { ingredients = items } }
        }
    }

    private var making: some View {
        VStack(spacing: DulcetSpacing.md) {
            DulcetPlaylistRecipeArtwork(recipe: recipe, size: DulcetMetrics.shelfTileWidth)
            Text(recipe.displayTitle)
                .font(.title3.weight(.semibold))
                .dulcetForeground(.primaryTextOnWindow)
                .multilineTextAlignment(.center)
            Text(progress)
                .font(.callout.monospacedDigit())
                .dulcetForeground(.secondaryTextOnWindow)
                .contentTransition(.numericText())
                .animation(.default, value: recipe.considered)
                .accessibilityIdentifier("dulcet.playlist.request.progress")
            if store.connectionTrouble == nil, let problem = maker.problem(of: recipe) {
                Text(problem)
                    .font(.callout)
                    .dulcetForeground(.primaryTextOnWindow)
                    .multilineTextAlignment(.center)
                    .accessibilityIdentifier("dulcet.playlist.request.failed")
            }
            Button(DulcetStrings.playlistCancel) { maker.cancel(recipe) }
                .disabled(maker.sending.contains(recipe.id))
                .accessibilityIdentifier("dulcet.playlist.request.cancel")
        }
        .frame(maxWidth: .infinity)
    }

    private var makeTitle: String { recipe.isOutline ? DulcetStrings.playlistMake : DulcetStrings.playlistUpdate }

    private func make() { maker.make(recipe, asked: asked) }

    private var progress: String {
        if let trouble = store.connectionTrouble { return trouble }
        guard recipe.state == .working else {
            return maker.absentMaker(of: recipe).map(DulcetStrings.playlistMakerAway) ?? DulcetStrings.playlistWaiting
        }
        return recipe.considered == 0 ? DulcetStrings.playlistThinking : DulcetStrings.playlistConsidered(recipe.considered)
    }

    /// The one chosen for it before, while it is there, else the one the server names first.
    private var suggestedMakerID: String {
        let chosen = maker.makers.first { $0.id == recipe.makerID && $0.isHere }
        return (chosen ?? maker.makers.first)?.id ?? ""
    }

    private var asked: DulcetPlaylistRequest {
        let parts = [request, words].map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let whole = parts.joined(separator: " ")
        return DulcetPlaylistRequest(request: whole.isEmpty || whole == recipe.request ? nil : whole,
                                     makerID: makerID.isEmpty || makerID == (recipe.makerID ?? suggestedMakerID) ? nil : makerID)
    }
}

/// On a made playlist's page: that it is being updated, the songs that came since, or the way back from the last update.
struct DulcetPlaylistUpdateStatus: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        if let maker = store.playlistMaker, let recipe = maker.recipe(ofPlaylist: item.id) {
            Group {
                if recipe.isActive {
                    Button { maker.opened = recipe } label: {
                        Label { Text(DulcetStrings.playlistUpdating) } icon: { ProgressView().controlSize(.small) }
                    }
                    .buttonStyle(.plain)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .dulcetFollows(recipe, in: store)
                } else if item.isEditable, recipe.newSongs > 0 {
                    Button(DulcetStrings.playlistUpdateWith(recipe.newSongs), systemImage: "sparkles") { maker.make(recipe) }
                        .buttonStyle(.bordered)
                        .disabled(maker.sending.contains(recipe.id))
                } else if item.isEditable, recipe.canUndo, maker.finished?.id == recipe.id {
                    Button(DulcetStrings.playlistUndoUpdate, systemImage: "arrow.uturn.backward") { maker.undo(recipe) }
                        .buttonStyle(.bordered)
                        .disabled(maker.sending.contains(recipe.id))
                }
            }
            .accessibilityIdentifier("dulcet.playlist.update")
        }
    }
}

/// To update a made playlist, and a copy of any that stays as it is.
struct DulcetPlaylistMadeMenuItems: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// False where it is known to have no songs.
    var hasSongs = true

    var body: some View {
        if item.isEditable, let maker = store.playlistMaker, let recipe = maker.recipe(ofPlaylist: item.id) {
            Section {
                Button(DulcetStrings.playlistUpdateEllipsis, systemImage: "sparkles") { maker.opened = recipe }
                    .accessibilityIdentifier("dulcet.playlist.update.menu")
                if recipe.canUndo, !recipe.isActive {
                    Button(DulcetStrings.playlistUndoUpdate, systemImage: "arrow.uturn.backward") { maker.undo(recipe) }
                        .accessibilityIdentifier("dulcet.playlist.undo.menu")
                }
            }
        }
        if store.playlistEditor != nil, hasSongs, item.songCount != 0, let query = item.trackListQuery {
            // Always of the whole list as it is now, whatever part of it a page has on screen.
            Button(DulcetStrings.playlistCopy, systemImage: "plus.square.on.square") {
                store.librarySession?.resolveTracks(of: query, waitForFresh: true) { _, window in copy(window) }
            }
            .accessibilityIdentifier("dulcet.playlist.copy")
        }
    }

    private func copy(_ window: DulcetLibraryWindow) {
        let songs = window.items.map(\.id.rawID)
        guard !songs.isEmpty, window.leadingOffset == 0, songs.count >= window.total ?? 0 else {
            store.librarySession?.post(DulcetStrings.playlistCopyFailed)
            return
        }
        let day = Date.now.formatted(.dateTime.month(.abbreviated).day())
        store.playlistEditor?.perform(.create(name: DulcetStrings.playlistCopyName(item.displayTitle, day: day), songs: songs, inServerLibrary: false)) { result in
            guard let copy = result.localID else { return }
            store.pushReaderPage(.playlist(.init(providerInstanceID: item.id.providerInstanceID, rawID: copy)))
        }
    }
}

#if os(iOS)
/// A button that stays at the foot of a sheet's scrolling page.
private struct DulcetSheetFoot<Foot: View>: ViewModifier {
    @ViewBuilder let foot: Foot

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.safeAreaBar(edge: .bottom, spacing: 0) { foot }
        } else {
            content.safeAreaInset(edge: .bottom, spacing: 0) { foot }
        }
    }
}

/// A sheet as tall as what it shows, on the iPad too, where detents don't count; no taller than the screen has room for.
private struct DulcetFittedSheet: ViewModifier {
    /// Zero until it has been laid out once.
    let height: CGFloat

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content
                .frame(idealHeight: height > 0 ? height : nil)
                .presentationSizing(.form.fitted(horizontal: false, vertical: true))
                .presentationDetents([height > 0 ? .height(height) : .medium])
        } else {
            content.presentationDetents([height > 0 ? .height(height) : .medium])
        }
    }
}
#endif

/// The request's sheet, from wherever it was opened. A playlist that is finished while its sheet is up opens.
struct DulcetPlaylistRequestPresentation: ViewModifier {
    let store: DulcetPresentationStore
    let maker: DulcetPlaylistMaker?

    func body(content: Content) -> some View {
        content
            .sheet(item: Binding(get: { maker?.opened }, set: { maker?.opened = $0 })) { recipe in
                if let maker {
                    DulcetPlaylistRequestSheet(maker: maker, recipe: maker.recipes[recipe.id] ?? recipe)
                        .environment(store)
                }
            }
            .onChange(of: maker?.finished) { _, finished in
                guard let maker, let finished, let playlist = finished.playlistID, maker.opened?.id == finished.id else { return }
                maker.opened = nil
                DulcetHaptic.playlistMade.play()
                if store.readerPath.last != .playlist(playlist) { store.pushReaderPage(.playlist(playlist)) }
            }
    }
}

extension DulcetPlaylistRecipe {
    /// Its name, or until it has one the words it was asked for in.
    var displayTitle: String { title.flatMap { $0.isEmpty ? nil : $0 } ?? request }
}

extension DulcetStrings {
    static let playlistWords = dynamicText("playlist.words", fallback: "What do you want to hear?")
    static let playlistIdeas = dynamicText("playlist.ideas", fallback: "Ideas")
    static let playlistIdeaRemove = dynamicText("playlist.idea.remove", fallback: "Not for Me")
    static let playlistMake = dynamicText("playlist.make", fallback: "Make")
    static let playlistAnythingElse = dynamicText("playlist.request.words", fallback: "Anything else?")
    static let playlistRequest = dynamicText("playlist.request", fallback: "Request")
    static let playlistMadeBy = dynamicText("playlist.request.maker", fallback: "Made by")
    static let playlistWaiting = dynamicText("playlist.request.waiting", fallback: "Waiting")
    static let playlistThinking = dynamicText("playlist.request.thinking", fallback: "Thinking")
    static let playlistUpdate = dynamicText("playlist.update", fallback: "Update")
    static let playlistUpdateEllipsis = dynamicText("playlist.update.ellipsis", fallback: "Update\u{2026}")
    static let playlistUpdating = dynamicText("playlist.updating", fallback: "Updating")
    static let playlistUndoUpdate = dynamicText("playlist.update.undo", fallback: "Undo Update")
    static let playlistCopy = dynamicText("playlist.copy", fallback: "Copy to New Playlist")
    static let playlistCopyFailed = dynamicText("playlist.copy.failed", fallback: "It couldn\u{2019}t be copied.")

    static func playlistMakeNamed(_ name: String) -> String {
        dynamicFormatted("playlist.make.named", fallback: "Make %@", name)
    }

    static func playlistCopyName(_ name: String, day: String) -> String {
        dynamicFormatted("playlist.copy.name", fallback: "%1$@, %2$@", name, day)
    }

    static func playlistConsidered(_ songs: Int) -> String {
        songs == 1 ? dynamicText("playlist.request.considered.one", fallback: "1 song looked at")
            : dynamicFormatted("playlist.request.considered", fallback: "%@ songs looked at", songs.formatted())
    }

    static func playlistUpdateWith(_ songs: Int) -> String {
        songs == 1 ? dynamicText("playlist.update.one", fallback: "Update \u{00B7} 1 New Song")
            : dynamicFormatted("playlist.update.many", fallback: "Update \u{00B7} %@ New Songs", songs.formatted())
    }

    /// What goes in, by its name on the page. A kind a later server adds goes by its own word.
    static func playlistIngredient(_ item: DulcetPlaylistIngredient) -> String {
        if let name = item.name, !name.isEmpty { return name }
        return switch item.kind {
        case "about": dynamicText("playlist.ingredient.about", fallback: "About You")
        case "listening": dynamicText("playlist.ingredient.listening", fallback: "What You Play")
        case "library": dynamicText("playlist.ingredient.library", fallback: "Artists on the Server")
        case "songs": dynamicText("playlist.ingredient.songs", fallback: "Songs to Start From")
        case "christmas": dynamicText("playlist.ingredient.christmas", fallback: "Christmas Songs")
        case "now": dynamicText("playlist.ingredient.now", fallback: "The List Now")
        case "new": dynamicText("playlist.ingredient.new", fallback: "New Songs")
        case "instructions": dynamicText("playlist.ingredient.instructions", fallback: "Instructions")
        default: item.kind.capitalized
        }
    }
}
#endif
