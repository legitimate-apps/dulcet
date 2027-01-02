#if os(macOS) || os(iOS)
import SwiftUI

/// What the rules sheet is open for: a playlist there is, or a new one and the folder it goes into.
struct DulcetSmartPlaylistSubject: Identifiable {
    let id = UUID()
    var playlist: DulcetReaderItem?
    var folder: String?
}

extension DulcetPresentationStore {
    func offersSmartPlaylists(in library: DulcetLibraryPlace) -> Bool {
        library == .myLibrary && librarySession?.smartPlaylists?.isOffered == true
    }

    /// The rules are the server's, so making and changing them takes a connection.
    var canChangeSmartPlaylists: Bool { librarySession?.isOnline == true && librarySession?.smartPlaylists != nil }
}

/// New Smart Playlist, wherever a new playlist is offered.
struct DulcetNewSmartPlaylistButton: View {
    let store: DulcetPresentationStore
    let library: DulcetLibraryPlace
    var folder: String?

    var body: some View {
        if store.offersSmartPlaylists(in: library) {
            Button(DulcetStrings.smartNewEllipsis, systemImage: "gearshape") { store.playlistDialogs.smart = .init(folder: folder) }
                .disabled(!store.canChangeSmartPlaylists)
                .accessibilityIdentifier("dulcet.playlists.menu.smart")
        }
    }
}

/// Edit Rules, in the menus of a playlist that has some.
struct DulcetEditSmartRulesButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    var body: some View {
        if item.standing.mayEditRules {
            Button(DulcetStrings.smartEditEllipsis, systemImage: "gearshape") { store.playlistDialogs.smart = .init(playlist: item) }
                .disabled(!store.canChangeSmartPlaylists)
                .accessibilityIdentifier("dulcet.playlist.rules")
        }
    }
}

/// The rules of a playlist, with the songs they choose now in sight above them.
struct DulcetSmartPlaylistSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(DulcetPresentationStore.self) private var store
    let smart: DulcetSmartPlaylists
    let subject: DulcetSmartPlaylistSubject
    /// Nil until the server has said what they are.
    @State private var rules: DulcetSmartRules?
    @State private var opened: String?
    @State private var name = ""
    @State private var start: DulcetSmartStart.ID?
    @State private var preview: DulcetSmartPreview?
    @State private var problem: String?
    @State private var isSaving = false
    /// One sheet makes one playlist, also when the answer is lost and Create is pressed again.
    @State private var key = UUID().uuidString
    @FocusState private var typing: UUID?
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private static let limitRow = "limit"

    private struct Look: Hashable { let rules: String?; let isOnline: Bool }

    private var isOnline: Bool { store.librarySession?.isOnline == true }
    private var playlist: DulcetReaderItem? { subject.playlist }
    private var suggestedName: String {
        playlist?.displayTitle ?? (offersStarts ? start : nil) ?? rules?.suggestedName ?? DulcetStrings.smartPlaylist
    }
    private var typedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var hasChanged: Bool { !typedName.isEmpty && typedName != playlist?.displayTitle || rules?.text != opened }

    var body: some View {
        NavigationStack {
            Group {
                if let rules = Binding($rules) { form(rules) } else {
                    ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .modifier(DulcetSmartSheetHead { head })
            .navigationTitle(playlist == nil ? DulcetStrings.smartNew : DulcetStrings.smartEdit)
#if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
#endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(DulcetStrings.playlistCancel) { dismiss() }
                        .disabled(isSaving)
                        .accessibilityIdentifier("dulcet.smart.cancel")
                }
                ToolbarItem(placement: .confirmationAction) {
                    if isSaving {
                        ProgressView().controlSize(.small)
                    } else {
                        Button(playlist == nil ? DulcetStrings.playlistCreate : DulcetStrings.playlistDone, action: save)
                            .disabled(rules?.text == nil || !isOnline)
                            .accessibilityIdentifier("dulcet.smart.done")
                    }
                }
            }
        }
        .task { await open() }
        .task(id: Look(rules: rules?.text, isOnline: isOnline)) { await look() }
        .interactiveDismissDisabled(isSaving || hasChanged)
#if os(iOS)
        .presentationBackground(Color(uiColor: .systemGroupedBackground))
#else
        .frame(width: DulcetMetrics.macRulesSheetSize.width, height: DulcetMetrics.macRulesSheetSize.height)
#endif
    }

    // MARK: What it makes

    private var head: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            HStack(spacing: DulcetSpacing.md) {
                picture
                VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                    TextField(suggestedName, text: $name)
                        .textFieldStyle(.plain)
                        .font(.title3.weight(.semibold))
                        .submitLabel(.done)
                        .disabled(playlist?.standing.mayRename == false)
                        .accessibilityLabel(DulcetStrings.playlistName)
                        .accessibilityIdentifier("dulcet.smart.name")
                    Text(length)
                        .font(.subheadline.monospacedDigit())
                        .dulcetForeground(.secondaryTextOnWindow)
                        .contentTransition(.numericText())
                        .accessibilityIdentifier("dulcet.smart.length")
                }
            }
            .padding(.horizontal, DulcetSpacing.lg)
            if offersStarts { starts }
        }
        .padding(.vertical, DulcetSpacing.sm)
        .frame(maxWidth: .infinity, alignment: .leading)
        .disabled(isSaving)
    }

    @ViewBuilder private var picture: some View {
        let size = DulcetMetrics.rowArtworkMaxSize
        let covers = preview?.covers ?? playlist.map { $0.covers.isEmpty ? [$0.artwork] : $0.covers } ?? []
        if let first = covers.first {
            DulcetCollectionArtwork(covers: covers, fallback: first, size: size)
        } else {
            RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
                .fill(.quaternary)
                .overlay {
                    Image(systemName: "gearshape")
                        .font(.system(size: size * DulcetMetrics.folderSymbolShare))
                        .dulcetForeground(.secondaryTextOnWindow)
                }
                .frame(width: size, height: size)
                .accessibilityHidden(true)
        }
    }

    /// How many songs the rules choose, and how long they play. A line that is always there, so nothing jumps.
    private var length: String {
        guard let count = preview?.songs ?? playlist?.songCount else { return " " }
        guard count > 0 else { return DulcetStrings.smartNoSongs }
        let songs = DulcetStrings.readerCount(.tracks, count)
        return DulcetPlaylistPresentation.runtime(preview?.duration).map { DulcetStrings.playlistLength(songs: songs, runtime: $0) } ?? songs
    }

    /// Until the first rule of one's own.
    private var offersStarts: Bool {
        guard playlist == nil, let rules else { return false }
        return start.flatMap { start in DulcetSmartStart.all.first { $0.id == start } }.map { $0.rules.text == rules.text }
            ?? (rules.rules.isEmpty && !rules.isLimited)
    }

    private var starts: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: DulcetSpacing.xs) {
                ForEach(DulcetSmartStart.all) { choice in
                    Toggle(choice.name, isOn: Binding(get: { start == choice.id }, set: { isOn in
                        withAnimation(.snappy) {
                            start = isOn ? choice.id : nil
                            rules = isOn ? choice.rules : DulcetSmartRules()
                        }
                    }))
                    .toggleStyle(.button)
#if os(iOS)
                    .buttonStyle(.bordered)
#endif
                    .buttonBorderShape(.capsule)
                    .accessibilityIdentifier("dulcet.smart.start")
                }
            }
            .padding(.horizontal, DulcetSpacing.lg)
        }
        .scrollClipDisabled()
    }

    // MARK: The rules

    private func form(_ rules: Binding<DulcetSmartRules>) -> some View {
        ScrollViewReader { page in form(rules, page: page) }
    }

    private func form(_ rules: Binding<DulcetSmartRules>, page: ScrollViewProxy) -> some View {
        Form {
            if !isOnline {
                let status = store.librarySession?.connectionIndicator()
                DulcetDestinationStatus(title: status?.title ?? DulcetStrings.readerPageOffline, symbol: status?.symbol ?? "wifi.slash",
                                        identifier: "dulcet.smart.offline")
            } else if let problem {
                DulcetDestinationStatus(title: problem, symbol: "exclamationmark.circle", identifier: "dulcet.smart.problem")
            }
            let isSeveral = rules.wrappedValue.rules.count > 1
            if store.libraryIsPicked || isSeveral {
                Section {
                    if store.libraryIsPicked {
                        Picker(DulcetStrings.smartFrom, selection: rules.isFromServer) {
                            Text(DulcetLibraryPlace.myLibrary.title).tag(false)
                            Text(DulcetLibraryPlace.server.title).tag(true)
                        }
                        .accessibilityIdentifier("dulcet.smart.from")
                    }
                    if isSeveral {
                        Picker(DulcetStrings.smartMatch, selection: rules.matchesAny) {
                            Text(DulcetStrings.smartMatchAll).tag(false)
                            Text(DulcetStrings.smartMatchAny).tag(true)
                        }
                        .accessibilityIdentifier("dulcet.smart.match")
                    }
                }
            }
            Section {
                ForEach(rules.rules) { rule in
                    let id = rule.wrappedValue.id
                    DulcetSmartRuleRow(rule: rule, playlist: playlist?.id.rawID, typing: $typing, isTyping: typing == id) { anchor in
                        // The row is as tall as its names only after this.
                        Task { withAnimation(.snappy) { page.scrollTo(id, anchor: anchor) } }
                    } remove: {
                        withAnimation(.snappy) { rules.wrappedValue.rules.removeAll { $0.id == id } }
                    }
                }
                .onDelete { rules.wrappedValue.rules.remove(atOffsets: $0) }
                add(to: rules)
            }
            Section {
                Toggle(DulcetStrings.smartLimit, isOn: rules.isLimited.animation(.snappy))
                    .accessibilityIdentifier("dulcet.smart.limit")
                if rules.wrappedValue.isLimited {
                    DulcetSmartLine {
                        Text(DulcetStrings.smartLimitTo)
                        if !dynamicTypeSize.isAccessibilitySize { Spacer(minLength: DulcetSpacing.xs) }
                        DulcetSmartNumberField(label: DulcetStrings.smartLimitTo, value: rules.limit) {
                            withAnimation(.snappy) { page.scrollTo(Self.limitRow, anchor: .center) }
                        }
                        DulcetSmartMenu(title: rules.wrappedValue.amount.title) {
                            Picker(DulcetStrings.smartLimitTo, selection: rules.amount) {
                                ForEach(DulcetSmartAmount.allCases, id: \.self) { Text($0.title) }
                            }
                        }
                    }
                    .id(Self.limitRow)
                    Picker(DulcetStrings.smartSelectedBy, selection: rules.order) {
                        ForEach(DulcetSmartOrder.allCases, id: \.self) { Text($0.title) }
                    }
                    .accessibilityIdentifier("dulcet.smart.order")
                }
                Toggle(DulcetStrings.smartLive, isOn: rules.isLive)
                    .accessibilityIdentifier("dulcet.smart.live")
            }
        }
        .formStyle(.grouped)
#if os(iOS)
        .scrollContentBackground(.hidden)
        .scrollDismissesKeyboard(.interactively)
#endif
        .disabled(isSaving)
    }

    private func add(to rules: Binding<DulcetSmartRules>) -> some View {
        let menu = DulcetSmartFieldMenu(chosen: nil) { field in
            let rule = DulcetSmartRule(field)
            withAnimation(.snappy) { rules.wrappedValue.rules.append(rule) }
            // Its field is there to type in only after this.
            if field.value == .text { Task { typing = rule.id } }
        }
        return Menu { menu } label: {
            Label(DulcetStrings.smartAdd, systemImage: "plus.circle.fill")
#if os(iOS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(.rect)
#endif
        }
#if os(macOS)
            .menuStyle(.button)
            .buttonStyle(.borderless)
            .menuIndicator(.hidden)
            .fixedSize()
#endif
            .accessibilityIdentifier("dulcet.smart.add")
    }

    // MARK: What it asks the server

    private func open() async {
        guard rules == nil else { return }
        guard let playlist else { return rules = DulcetSmartRules() }
        name = playlist.displayTitle
        let answer = await smart.keeping.smartRules(of: playlist.id.rawID)
        guard store.librarySession?.smartPlaylists === smart else { return }
        switch answer {
        case let .success(text):
            rules = DulcetSmartRules(text: text) ?? DulcetSmartRules()
            opened = rules?.text
        case let .failure(failure):
            store.librarySession?.post(DulcetStrings.readerErrorPhrase(failure.kind))
            dismiss()
        }
    }

    /// What the rules choose, once they rest. What was found last stays in sight until then.
    private func look() async {
        guard isOnline, let text = rules?.text else { return preview = nil }
        if preview != nil { try? await Task.sleep(for: .milliseconds(400)) }
        guard !Task.isCancelled else { return }
        let answer = await smart.keeping.previewSmartPlaylist(text, of: playlist?.id.rawID)
        guard !Task.isCancelled else { return }
        withAnimation(.snappy) { preview = try? answer.get() }
    }

    private func save() {
        guard store.librarySession?.smartPlaylists === smart, let text = rules?.text else { return }
        let title = typedName.isEmpty ? suggestedName : typedName
        isSaving = true
        problem = nil
        Task {
            let answer: Result<String, DulcetSmartFailure> = if let playlist, text == opened {
                .success(playlist.id.rawID)
            } else if let playlist {
                await smart.keeping.changeSmartPlaylist(playlist.id.rawID, rules: text)
            } else {
                await smart.keeping.createSmartPlaylist(key, named: title, rules: text)
            }
            guard store.librarySession?.smartPlaylists === smart else { return }
            isSaving = false
            switch answer {
            case let .success(id): finish(id, title: title)
            case let .failure(failure): problem = DulcetStrings.playlistNotSaved(DulcetStrings.readerErrorPhrase(failure.kind))
            }
        }
    }

    private func finish(_ id: String, title: String) {
        dismiss()
        if let playlist {
            if title != playlist.displayTitle { store.librarySession?.playlists?.perform(.rename(playlistID: id, name: title)) }
            return
        }
        if let folder = subject.folder { store.librarySession?.playlistFolders?.put(newPlaylist: id, into: folder) }
        guard let server = store.librarySession?.account?.providerInstanceID else { return }
        store.openNewPlaylist(.init(providerInstanceID: server, rawID: id))
    }
}

/// Over the rules, which scroll beneath it.
private struct DulcetSmartSheetHead<Head: View>: ViewModifier {
    @ViewBuilder let head: Head

    func body(content: Content) -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            content.safeAreaBar(edge: .top, spacing: 0) { head }
        } else {
            content.safeAreaInset(edge: .top, spacing: 0) { head.background(.bar) }
        }
    }
}

// MARK: - A rule

/// Every field a rule can look at. What most lists go by comes first.
private struct DulcetSmartFieldMenu: View {
    let chosen: DulcetSmartField?
    let choose: (DulcetSmartField) -> Void

    var body: some View {
        ForEach(DulcetSmartField.menu, id: \.self) { group in Section { items(group) } }
        Menu(DulcetStrings.smartMore) { items(DulcetSmartField.more) }
    }

    private func items(_ fields: [DulcetSmartField]) -> some View {
        ForEach(fields, id: \.self) { field in
            Toggle(field.title, isOn: Binding(get: { field == chosen }, set: { _ in choose(field) }))
        }
    }
}

/// One word of a rule that opens a menu.
private struct DulcetSmartMenu<Content: View>: View {
    let title: String
    var isField = false
    /// On the Mac it takes the rest of the line, as a text does.
    var fills = false
    @ViewBuilder let content: Content

    var body: some View {
#if os(macOS)
        Menu(title) { content.pickerStyle(.inline).labelsHidden() }
            .fixedSize(horizontal: !fills, vertical: true)
#else
        Menu { content.pickerStyle(.inline) } label: {
            HStack(spacing: DulcetSpacing.xxs) {
                Text(title).fontWeight(isField ? .semibold : .regular).multilineTextAlignment(.leading)
                Image(systemName: "chevron.up.chevron.down").font(.caption2.weight(.semibold)).accessibilityHidden(true)
            }
            .dulcetForeground(isField ? .primaryTextOnWindow : .secondaryTextOnWindow)
            .frame(minHeight: DulcetMetrics.minimumTouchTarget)
            .contentShape(.rect)
        }
#endif
    }
}

private struct DulcetSmartRuleRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Binding var rule: DulcetSmartRule
    /// The playlist these are the rules of, which can't be one of its own rules.
    let playlist: String?
    let typing: FocusState<UUID?>.Binding
    let isTyping: Bool
    /// It may reach behind the keyboard now. The anchor says where it goes, and without one it moves no more than it has to.
    let reveal: (UnitPoint?) -> Void
    let remove: () -> Void

    var body: some View {
#if os(macOS)
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            HStack(spacing: DulcetSpacing.xs) {
                if rule.kept == nil { subject; value } else { Text(rule.keptTitle) }
                Spacer(minLength: 0)
                removeButton
            }
            suggestions
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.smart.rule")
#else
        HStack(alignment: .top, spacing: DulcetSpacing.sm) {
            removeButton
            VStack(alignment: .leading, spacing: 0) {
                if rule.kept == nil {
                    let line = dynamicTypeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 0))
                        : AnyLayout(HStackLayout(spacing: DulcetSpacing.md))
                    line { subject }
                    if rule.field.value != .flag { value.padding(.bottom, DulcetSpacing.xs) }
                    suggestions
                } else {
                    Text(rule.keptTitle).frame(minHeight: DulcetMetrics.minimumTouchTarget)
                }
            }
        }
        // Its lines are as tall as a row by themselves.
        .padding(.vertical, -DulcetSpacing.xs)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.smart.rule")
#endif
    }

    private var removeButton: some View {
        Button(role: .destructive, action: remove) {
            Image(systemName: "minus.circle.fill")
#if os(iOS)
                .font(.title3)
                .frame(minHeight: DulcetMetrics.minimumTouchTarget)
#endif
                .dulcetForeground(.dangerIconOnWindow)
                .contentShape(.rect)
        }
        .buttonStyle(.borderless)
        .accessibilityLabel(DulcetStrings.smartRemove)
        .accessibilityIdentifier("dulcet.smart.rule.remove")
    }

    @ViewBuilder private var subject: some View {
        DulcetSmartMenu(title: rule.field.title, isField: true) {
            DulcetSmartFieldMenu(chosen: rule.field) { field in withAnimation(.snappy) { rule.change(to: field) } }
        }
        DulcetSmartMenu(title: rule.field.title(of: rule.test)) {
            Picker(rule.field.title, selection: $rule.test.animation(.snappy)) {
                ForEach(rule.field.tests, id: \.self) { Text(rule.field.title(of: $0)) }
            }
        }
    }

    @ViewBuilder private var value: some View {
        let isRange = rule.test == .between
        switch rule.field.value {
        case .flag:
            EmptyView()
        case .text:
            TextField(rule.field.title, text: $rule.text)
                .labelsHidden()
                .autocorrectionDisabled()
                .submitLabel(.done)
                .focused(typing, equals: rule.id)
                .modifier(DulcetSmartFieldLook())
                .accessibilityLabel(rule.field.title)
                .accessibilityIdentifier("dulcet.smart.rule.text")
        case .playlist:
            DulcetSmartPlaylistMenu(id: $rule.text, own: playlist)
        case .number, .time:
            DulcetSmartLine {
                DulcetSmartNumberField(label: rule.field.title, isTime: rule.field.value == .time, value: $rule.low) { reveal(.center) }
                if isRange {
                    Text(DulcetStrings.smartTo)
                    DulcetSmartNumberField(label: rule.field.title, isTime: rule.field.value == .time, value: $rule.high) { reveal(.center) }
                }
                if let unit = rule.field.unit { Text(unit).dulcetForeground(.secondaryTextOnWindow) }
            }
        case .stars:
            DulcetSmartLine {
                stars($rule.low)
                if isRange {
                    Text(DulcetStrings.smartTo)
                    stars($rule.high)
                }
            }
        case .day where rule.test == .inLast || rule.test == .notInLast:
            DulcetSmartLine {
                DulcetSmartNumberField(label: rule.field.title, value: $rule.low) { reveal(.center) }
                DulcetSmartMenu(title: rule.days.title) {
                    Picker(rule.field.title, selection: $rule.days) { ForEach(DulcetSmartDays.allCases, id: \.self) { Text($0.title) } }
                }
            }
        case .day:
            // Two dates are too wide for one line on a phone.
            ViewThatFits(in: .horizontal) {
                HStack(spacing: DulcetSpacing.xs) { dates(isRange: isRange) }
                VStack(alignment: .leading, spacing: DulcetSpacing.xs) { dates(isRange: isRange) }
            }
        }
    }

    @ViewBuilder private func dates(isRange: Bool) -> some View {
        DatePicker(rule.field.title, selection: $rule.from, displayedComponents: .date).labelsHidden()
        if isRange {
            Text(DulcetStrings.smartTo)
            DatePicker(rule.field.title, selection: $rule.to, displayedComponents: .date).labelsHidden()
        }
    }

    private func stars(_ value: Binding<Int>) -> some View {
        func drawn(_ count: Int) -> String { String(repeating: "\u{2605}", count: count) + String(repeating: "\u{2606}", count: 5 - count) }
        return DulcetSmartMenu(title: drawn(min(max(value.wrappedValue, 0), 5))) {
            Picker(rule.field.title, selection: value) { ForEach(0 ... 5, id: \.self) { Text(drawn($0)) } }
        }
    }

    /// Names to tap instead of typing them, while the field is the one typed in.
    @ViewBuilder private var suggestions: some View {
        if isTyping, let list = DulcetSmartSuggestions.list(for: rule.field) {
            DulcetSmartSuggestions(query: list, typed: rule.text, shown: { reveal(nil) }) { name in
                rule.text = name
                typing.wrappedValue = nil
            }
            .id(list)
        }
    }
}

/// What is typed into, in a rule.
private struct DulcetSmartFieldLook: ViewModifier {
    func body(content: Content) -> some View {
#if os(macOS)
        content.textFieldStyle(.roundedBorder)
#else
        content
            .textFieldStyle(.plain)
            .padding(.horizontal, DulcetSpacing.sm)
            .frame(minHeight: DulcetMetrics.smartFieldHeight)
            .background(.quaternary, in: RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: DulcetMetrics.minimumTouchTarget), style: .continuous))
#endif
    }
}

/// Side by side. At the accessibility sizes, where a line has no room for them, beneath one another.
private struct DulcetSmartLine<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ViewBuilder let content: Content

    var body: some View {
        let line = dynamicTypeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
            : AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))
        line { content }
    }
}

/// A number, which counts from the first key on. Time is typed as "4:30". On a phone what is typed replaces the number that was there.
private struct DulcetSmartNumberField: View {
    @ScaledMetric(relativeTo: .body) private var width = DulcetMetrics.smartNumberWidth
    let label: String
    var isTime = false
    @Binding var value: Int
    /// The number pad is up. On iPhone a form leaves the field behind it, seen on iOS 27.
    let reveal: () -> Void
    @State private var typed = ""
    @FocusState private var isTyping: Bool

    var body: some View {
        TextField(label, text: $typed, prompt: Text(shown))
            .labelsHidden()
            .multilineTextAlignment(.center)
            .monospacedDigit()
            .focused($isTyping)
#if os(iOS)
            .keyboardType(isTime ? .numbersAndPunctuation : .numberPad)
            .submitLabel(.done)
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    // Digits alone have no key for it.
                    if isTyping, !isTime, isOnPhone {
                        Spacer()
                        Button(DulcetStrings.playlistDone) { isTyping = false }
                    }
                }
            }
#endif
            .modifier(DulcetSmartFieldLook())
            .accessibilityLabel(label)
            .frame(width: width)
#if os(iOS)
            .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardDidShowNotification)) { _ in
                if isTyping, isOnPhone { reveal() }
            }
#endif
            .onAppear { typed = shown }
            .onChange(of: typed) { _, typed in
                if let number = number(typed), number != value { value = number }
            }
            .onChange(of: value) { _, value in
                if number(typed) != value { typed = shown }
            }
            .onChange(of: isTyping) { _, isTyping in
#if os(iOS)
                typed = isTyping ? "" : shown
#else
                if !isTyping { typed = shown }
#endif
            }
    }

#if os(iOS)
    /// On iPad the digits are in a bubble at the field, which a tap beside it closes.
    private var isOnPhone: Bool { UIDevice.current.userInterfaceIdiom == .phone }
#endif

    private var shown: String {
        isTime ? Duration.seconds(value).formatted(.time(pattern: value < 3600 ? .minuteSecond : .hourMinuteSecond)) : String(value)
    }

    private func number(_ typed: String) -> Int? {
        let parts = typed.split(separator: isTime ? ":" : " ", omittingEmptySubsequences: false).map { $0.filter(\.isWholeNumber) }
        guard parts.count <= 3, parts.contains(where: { !$0.isEmpty }) else { return nil }
        let numbers = parts.map { Int($0.prefix(7)) ?? 0 }
        guard isTime else { return numbers.first }
        // "4" is four minutes.
        return min((numbers.count == 1 ? numbers + [0] : numbers).reduce(0) { $0 * 60 + $1 }, 359_999)
    }
}

private struct DulcetSmartPlaylistMenu: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var list = DulcetLibraryWindowModel(query: .playlists)
    @Binding var id: String
    let own: String?

    var body: some View {
        let playlists = (list.window?.items ?? []).filter { !$0.isLocalPlaylist && $0.id.rawID != own }
        DulcetSmartMenu(title: playlists.first { $0.id.rawID == id }?.displayTitle ?? DulcetStrings.smartChoosePlaylist, fills: true) {
            Picker(DulcetSmartField.playlist.title, selection: $id) {
                ForEach(playlists) { Text($0.displayTitle).tag($0.id.rawID) }
            }
        }
        .onAppear { if let session = store.librarySession { list.open(in: session) } }
        .onDisappear { list.close() }
        .accessibilityIdentifier("dulcet.smart.rule.playlist")
    }
}

/// The artists or genres there are that fit what is typed, as buttons under it.
private struct DulcetSmartSuggestions: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var list: DulcetLibraryWindowModel
    let typed: String
    let shown: () -> Void
    let choose: (String) -> Void

    init(query: DulcetLibraryQuery, typed: String, shown: @escaping () -> Void, choose: @escaping (String) -> Void) {
        _list = State(initialValue: DulcetLibraryWindowModel(query: query))
        self.typed = typed
        self.shown = shown
        self.choose = choose
    }

    static func list(for field: DulcetSmartField) -> DulcetLibraryQuery? {
        switch field {
        case .artist, .albumArtist: .artists
        case .genre: .genres
        default: nil
        }
    }

    var body: some View {
        let names = names
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: DulcetSpacing.xs) {
                ForEach(names, id: \.self) { name in
                    Button(name) { choose(name) }
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
#if os(iOS)
                        .controlSize(.small)
#endif
                }
            }
        }
        .padding(.bottom, names.isEmpty ? 0 : DulcetSpacing.xs)
        .onChange(of: names.isEmpty) { _, isEmpty in if !isEmpty { shown() } }
        .onAppear { if let session = store.librarySession { list.open(in: session) } }
        .onDisappear { list.close() }
    }

    /// Those that begin with it before those that only have it in them. The largest genres where nothing is typed yet.
    private var names: [String] {
        let items = list.window?.items ?? []
        let typed = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !typed.isEmpty else {
            return list.query == .genres ? items.sorted { ($0.songCount ?? 0) > ($1.songCount ?? 0) }.prefix(12).map(\.displayTitle) : []
        }
        let found = items.map(\.displayTitle).filter { $0 != typed && $0.localizedStandardContains(typed) }
        let first = found.filter { $0.range(of: typed, options: [.anchored, .caseInsensitive, .diacriticInsensitive]) != nil }
        return Array((first + found.filter { !first.contains($0) }).prefix(12))
    }
}
#endif
