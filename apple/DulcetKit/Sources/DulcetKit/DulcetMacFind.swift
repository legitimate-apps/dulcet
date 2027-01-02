import SwiftUI

/// What was typed into a page's find field: a row is found by every word, anywhere in the names it shows.
struct DulcetMacTypedWords: Equatable {
    let text: String
    private let words: [Substring]

    init(_ typed: String) {
        text = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        words = Self.folded(text).split(whereSeparator: \.isWhitespace)
    }

    var isEmpty: Bool { words.isEmpty }
    /// One Latin letter finds nothing on some servers and nearly everything on the others.
    var isEnoughForServer: Bool { text.count > 1 || text.unicodeScalars.contains { $0.value > 0x24F } }

    func find(in items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        isEmpty ? items : items.filter { matches(Self.names(of: $0)) }
    }

    /// Those with a word that begins as typed, for each typed word: "r" is "Road Trips" and not "Charli".
    func findBeginnings(in items: [DulcetReaderItem]) -> [DulcetReaderItem] {
        isEmpty ? [] : items.filter { item in
            let there = Self.folded(item.displayTitle).split { !$0.isLetter && !$0.isNumber }
            return words.allSatisfy { typed in there.contains { $0.hasPrefix(typed) } }
        }
    }

    /// Whether the item is called exactly what was typed.
    func isName(of item: DulcetReaderItem) -> Bool {
        !isEmpty && Self.folded(item.displayTitle).split(whereSeparator: \.isWhitespace) == words
    }

    func matches(_ item: DulcetReaderItem) -> Bool { matches(Self.names(of: item)) }

    fileprivate func matches(_ names: String) -> Bool { words.allSatisfy { names.contains($0) } }

    fileprivate static func names(of item: DulcetReaderItem) -> String {
        folded([item.displayTitle, item.artistName, item.albumTitle].compactMap { $0 }.joined(separator: "\n"))
    }

    private static func folded(_ value: String) -> String {
        value.folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
    }
}

#if os(macOS)
/// The names of a long list, made ready once and not again for every letter typed.
@MainActor
final class DulcetMacFoundSongs {
    private var sequence: Int?
    private var names: [String] = []

    func find(_ typed: DulcetMacTypedWords, in window: DulcetLibraryWindow) -> [DulcetReaderItem] {
        if sequence != window.sequence || names.count != window.items.count {
            names = window.items.map(DulcetMacTypedWords.names(of:))
            sequence = window.sequence
        }
        return zip(window.items, names).filter { typed.matches($0.1) }.map(\.0)
    }
}

/// The find field of the page on screen, for Command-F.
struct DulcetMacFindInPage {
    let id: UUID
    let title: String
    let focus: () -> Void
}

extension View {
    /// "Find in Songs", at the end of the toolbar, as in Music.
    func dulcetMacFind(_ text: Binding<String>, title: String, isShown: Bool = true) -> some View {
        modifier(DulcetMacFindField(text: text, title: title, isShown: isShown))
    }
}

private struct DulcetMacFindField: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Binding var text: String
    let title: String
    let isShown: Bool
    @State private var requests = 0
    @State private var answered = DulcetMacAnsweredFocus()
    @State private var id = UUID()

    func body(content: Content) -> some View {
        content
            .transformPreference(DulcetMacPageBar.self) { if isShown { $0.find = .init(text: $text, title: title) } }
            .background { DulcetMacToolbarFieldFocus(prompt: title, requests: requests, answered: answered) }
            .onAppear(perform: takeCommandF)
            .onChange(of: isShown) { _, _ in takeCommandF() }
            .onDisappear { if store.findInPage?.id == id { store.findInPage = nil } }
    }

    private func takeCommandF() {
        if isShown {
            store.findInPage = DulcetMacFindInPage(id: id, title: title) { requests += 1 }
        } else if store.findInPage?.id == id {
            store.findInPage = nil
        }
    }
}

/// What the server finds for the typed words, in a list too long to be all here. The last answer stays
/// until the next one arrives.
struct DulcetMacServerFind<Content: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    let typed: DulcetMacTypedWords
    let query: (String) -> DulcetLibraryQuery
    @ViewBuilder let content: (DulcetLibraryWindowModel, DulcetLibraryWindow) -> Content
    @State private var asked: DulcetLibraryWindowModel?
    @State private var answered: DulcetLibraryWindowModel?

    var body: some View {
        Group {
            if let answered, let window = answered.window {
                if case let .unavailable(reason) = window.freshness, window.items.isEmpty {
                    DulcetReaderUnavailableView(reason: reason, subject: .list)
                } else if window.items.isEmpty {
                    DulcetMacNothingFound()
                } else {
                    content(answered, window).id(ObjectIdentifier(answered))
                }
            } else {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .task(id: typed) {
            // Asked once the typing pauses, not for every letter.
            try? await Task.sleep(for: .milliseconds(asked == nil ? 150 : 300))
            guard !Task.isCancelled, let session = store.librarySession else { return }
            if asked !== answered { asked?.close() }
            let model = DulcetLibraryWindowModel(query: query(typed.text))
            model.open(in: session)
            asked = model
            takeAnswer()
        }
        .onChange(of: asked?.window) { _, _ in takeAnswer() }
        .onDisappear {
            asked?.close()
            answered?.close()
        }
        .onAppear {
            guard let session = store.librarySession else { return }
            answered?.open(in: session)
        }
    }

    private func takeAnswer() {
        guard let asked, asked !== answered, let window = asked.window,
              !window.items.isEmpty || (window.freshness != .loading && window.itemsState != .loading) else { return }
        answered?.close()
        answered = asked
    }
}

struct DulcetMacNothingFound: View {
    /// In the rows' place under an album's or a playlist's header, where it needs a height of its own.
    var underHeader = false

    var body: some View {
        let message = DulcetStateMessage(symbol: "magnifyingglass", title: DulcetStrings.searchEmptyTitle)
        (underHeader ? message.embeddedInScrollingPage(followsHeader: true) : message)
            .accessibilityIdentifier("dulcet.find.empty")
    }
}

// MARK: - Songs

/// Songs on the Mac: the table, and in the toolbar the field that finds in it.
struct DulcetMacSongsPage: View {
    let model: DulcetLibraryWindowModel
    let window: DulcetLibraryWindow?
    let title: String
    @State private var text = ""
    @State private var found = DulcetMacFoundSongs()

    /// Whether this is the page for `window`. Rows still on their way belong here too: the general list would
    /// build its own toolbar and rows first, only for the table to replace them.
    static func shows(_ window: DulcetLibraryWindow?) -> Bool {
        guard let window else { return true }
        return window.hasContent || window.freshness == .loading || window.itemsState == .loading
    }

    var body: some View {
        Group {
            if let window, window.hasContent { songs(window) } else { DulcetMacRowsOnTheirWay() }
        }
        .dulcetMacTypingGoesToList()
        .dulcetMacFind($text, title: DulcetStrings.findInSongs)
    }

    private func songs(_ window: DulcetLibraryWindow) -> some View {
        let holdsEverySong = window.leadingOffset == 0 && !window.growsAtEnd
        let typed = DulcetMacTypedWords(text)
        return Group {
            if typed.isEmpty || (!holdsEverySong && !typed.isEnoughForServer) {
                DulcetMacSongTable(model: model, window: window, sourceName: title, showsWholeList: true)
            } else if holdsEverySong {
                let songs = found.find(typed, in: window)
                if songs.isEmpty {
                    DulcetMacNothingFound()
                } else {
                    DulcetMacSongTable(model: model, window: window, sourceName: title, found: songs, typed: typed.text)
                }
            } else {
                DulcetMacServerFind(typed: typed, query: { .songsFound($0) }) { model, window in
                    DulcetMacSongTable(model: model, window: window, sourceName: title)
                }
            }
        }
    }
}

/// The songs of the person's own library: the same table, with all of its songs here.
struct DulcetMacMyLibrarySongsPage: View {
    @Environment(DulcetPresentationStore.self) private var store
    let songs: [DulcetReaderItem]
    let title: String
    @State private var text = ""
    static let category = "myLibrary.songs"

    var body: some View {
        let typed = DulcetMacTypedWords(text)
        let found = typed.find(in: songs)
        Group {
            if found.isEmpty {
                DulcetMacNothingFound()
            } else {
                DulcetMacSongTable(songs: found, sort: store.librarySession?.libraryDepth.sorts[Self.category] ?? "title",
                                   category: Self.category, sourceName: title, typed: typed.text)
            }
        }
        .dulcetMacTypingGoesToList()
        .dulcetMacFind($text, title: DulcetStrings.findInSongs)
    }
}

/// Turns only when the rows take longer than a page change does, so an ordinary one shows no spinner.
private struct DulcetMacRowsOnTheirWay: View {
    @State private var takesLong = false

    var body: some View {
        Group {
            if takesLong { ProgressView() } else { Color.clear }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task {
            try? await Task.sleep(for: .milliseconds(400))
            takesLong = !Task.isCancelled
        }
    }
}

// MARK: - Albums

/// Albums on the Mac: the grid, and in the toolbar the field that finds in it.
struct DulcetMacAlbumsPage: View {
    var query = DulcetLibraryQuery.allAlbums
    let title: String
    /// The list the Sort menu orders; nil for one with an order of its own.
    var category: String? = "albums"
    @State private var text = ""

    var body: some View {
        let typed = DulcetMacTypedWords(text)
        let finds = !typed.isEmpty && typed.isEnoughForServer
        // The albums stay under what is found: a page opened on another lost the keyboard from its field when they
        // went (OBSERVED on macOS 27), and they are where they were once the field is empty again.
        ZStack {
            DulcetReaderAlbumGridView(query: query, title: title, category: category)
                .opacity(finds ? 0 : 1)
                .allowsHitTesting(!finds)
                .accessibilityHidden(finds)
            if finds {
                DulcetMacServerFind(typed: typed, query: { .albumsFound($0) }) { model, _ in
                    DulcetReaderPage(title: title, windowModel: model) { width in
                        DulcetReaderListBody(model: model) { _ in
                            DulcetReaderGrid(model: model, width: width, showsLibraryQuickActions: true)
                        }
                    }
                }
            }
        }
        .dulcetNavigationTitle(title)
        .dulcetMacFind($text, title: DulcetStrings.findInAlbums)
    }
}

/// The albums of the person's own library, all of them here: the grid, with the same find field.
struct DulcetMacMyLibraryAlbumsPage: View {
    let albums: [DulcetReaderItem]
    /// When each was added, for the page that goes by it.
    var added: [String: Date] = [:]
    var find = DulcetStrings.findInAlbums
    @State private var text = ""

    var body: some View {
        let found = DulcetMacTypedWords(text).find(in: albums)
        return GeometryReader { geometry in
            if found.isEmpty {
                DulcetMacNothingFound()
            } else {
                let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
                ScrollView {
                    DulcetMacRecentlyAddedGrid(albums: found, added: added, width: geometry.size.width)
                        .padding(.horizontal, inset)
                        .padding(.vertical, DulcetSpacing.lg)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .modifier(DulcetSystemScrollChrome())
            }
        }
        .dulcetMacFind($text, title: find)
    }
}
#endif
