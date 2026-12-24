#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

extension DulcetPresentationStore {
    /// The button for the people of a playlist: for its maker, who may add some. Others reach them from the line of names.
    func offersPeople(of item: DulcetReaderItem?) -> Bool {
        guard let item, item.standing.isOwn, !item.isLocalPlaylist else { return false }
        return librarySession?.playlistPeople?.pages[item.id.rawID]?.others != nil
    }
}

extension View {
    /// On a playlist's page: who is in it, and that a new one has now been opened.
    func dulcetReadsPeople(of item: DulcetReaderItem?, in store: DulcetPresentationStore) -> some View {
        modifier(DulcetReadsPeople(item: item, store: store))
    }
}

private struct DulcetReadsPeople: ViewModifier {
    private struct Look: Hashable {
        let id: String
        let generation: Int?
    }

    let item: DulcetReaderItem?
    let store: DulcetPresentationStore

    /// One's own or a shared one, once it is on a server that has My Library's playlists and its own.
    private var look: Look? {
        guard let item, store.hasServerPlaylists, !item.isLocalPlaylist, item.standing.isOwn || item.standing.people > 1 else { return nil }
        return Look(id: item.id.rawID, generation: store.librarySession?.readerGeneration)
    }

    func body(content: Content) -> some View {
        content
            .onChange(of: look, initial: true) { _, look in
                if let look { store.librarySession?.playlistPeople?.look(at: look.id) }
            }
            .onChange(of: item?.standing.isNew == true, initial: true) { _, isNew in
                if isNew, let item { store.librarySession?.playlistPeople?.opened(item.id.rawID) }
            }
    }
}

/// Who is in a playlist, under its length: their discs and their names. Nothing for one that nobody shares.
struct DulcetPlaylistPeopleLine: View {
    @ScaledMetric(relativeTo: .subheadline) private var discSize = DulcetMetrics.personLineSize
    let standing: DulcetPlaylistStanding
    /// Nil on Apple TV, where the line only says it.
    var open: (() -> Void)?

    var body: some View {
        if let short = DulcetPeopleLine.short(in: standing) {
            let everyone = DulcetPeopleLine.everyone(in: standing)
            if let open {
                Button(action: open) {
                    line(everyone, short)
                        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                        .contentShape(.rect)
                }
                .buttonStyle(.plain)
                // The button's own element: one of our own in its place can't be pressed on the Mac.
                .accessibilityLabel((everyone ?? short).text)
                .accessibilityIdentifier("dulcet.playlist.people")
            } else {
                line(everyone, short)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel((everyone ?? short).text)
                    .accessibilityIdentifier("dulcet.playlist.people")
            }
        }
    }

    private func line(_ everyone: DulcetPeopleLine?, _ short: DulcetPeopleLine) -> some View {
        ViewThatFits(in: .horizontal) {
            if let everyone { row(everyone).lineLimit(1) }
            row(short).lineLimit(1)
            // With large text the names need the whole width.
            row(short, in: AnyLayout(VStackLayout(spacing: DulcetSpacing.xs))).multilineTextAlignment(.center)
        }
    }

    private func row(_ line: DulcetPeopleLine, in layout: AnyLayout = AnyLayout(HStackLayout(spacing: DulcetSpacing.xs))) -> some View {
        layout {
            HStack(spacing: -DulcetMetrics.personLineOverlap) {
                ForEach(line.people) { person in
                    DulcetPersonDisc(person: person, size: discSize)
                        .padding(DulcetMetrics.personLineRing)
                        .background(Color.dulcetWindow, in: .circle)
                        .padding(-DulcetMetrics.personLineRing)
                }
            }
            HStack(spacing: DulcetSpacing.xs) {
                Text(line.text)
                    .font(.subheadline)
                    .dulcetForeground(.primaryTextOnWindow)
                if open != nil {
                    Image(systemName: "chevron.forward")
                        .font(.caption.weight(.semibold))
                        .dulcetForeground(.secondaryTextOnWindow)
                }
            }
        }
    }
}

/// On a playlist somebody shared, until the person opens it.
struct DulcetNewMark: View {
    var body: some View {
        Text(DulcetStrings.playlistIsNew)
            .font(.caption.weight(.semibold))
            .dulcetForeground(.labelOnAccentFill)
            .padding(.horizontal, DulcetSpacing.xs)
            .padding(.vertical, DulcetSpacing.xxs)
            .background(.tint, in: .capsule)
            .fixedSize()
    }
}

#if !os(tvOS)
/// Who is in a playlist. Its maker adds and removes people there; everyone else can leave.
struct DulcetPlaylistPeopleSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    @ScaledMetric(relativeTo: .body) private var discSize = DulcetMetrics.personRowSize
    let people: DulcetPlaylistPeople
    let item: DulcetReaderItem
    /// The person left a playlist they can't open any more.
    let left: () -> Void
    @State private var asksToStop = false
    @State private var asksToLeave = false
    /// As much as the page needs, once it is known; the screen's own at most.
    @State private var height: CGFloat?
#if os(macOS)
    /// Space belongs to Done, not to the first person's Remove.
    @FocusState private var doneHasFocus: Bool
#endif

#if os(macOS)
    private static let removeSize = DulcetMetrics.macRowMoreButtonSize
    private static let removeAlignment = Alignment.center
#else
    private static let removeSize = DulcetMetrics.minimumTouchTarget
    private static let removeAlignment = Alignment.trailing
#endif
    private var id: String { item.id.rawID }
    private var page: DulcetPlaylistPeoplePage { people.pages[id] ?? .init(naming: item.standing) }
    private var isOnline: Bool { store.librarySession?.isOnline == true }

    var body: some View {
        let page = page
        NavigationStack {
            Form {
                Group {
                    if !isOnline {
                        let status = store.librarySession?.connectionIndicator()
                        DulcetDestinationStatus(title: status?.title ?? DulcetStrings.readerPageOffline, symbol: status?.symbol ?? "wifi.slash",
                                                identifier: "dulcet.playlist.people.offline")
                    } else if let problem = people.problems[id] {
                        DulcetDestinationStatus(title: problem, symbol: "exclamationmark.circle", identifier: "dulcet.playlist.people.problem")
                    }
                    members(page)
                    if item.standing.isOwn {
                        if let others = page.others, !others.isEmpty { candidates(others) }
                        if page.people.count > 1 {
                            Section {
                                Button(DulcetStrings.peopleStop, role: .destructive) { asksToStop = true }
                                    .modifier(DulcetPeopleDestructiveButton())
                                    .disabled(!isOnline)
                                    .accessibilityIdentifier("dulcet.playlist.people.stop")
                            }
                        }
                    } else if page.people.contains(where: \.person.isMe) {
                        Section {
                            Button(DulcetStrings.peopleLeave, role: .destructive) { asksToLeave = true }
                                .modifier(DulcetPeopleDestructiveButton())
                                .disabled(!isOnline || people.leaving.contains(id))
                                .accessibilityIdentifier("dulcet.playlist.people.leave")
                        }
                    }
                }
#if os(iOS)
                .listRowBackground(Color(uiColor: .secondarySystemGroupedBackground))
#endif
            }
            .formStyle(.grouped)
            .modifier(DulcetPeopleSheetHeight(height: $height))
#if os(iOS)
            .scrollContentBackground(.hidden)
#endif
            .animation(.snappy, value: page)
            .navigationTitle(item.displayTitle)
#if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
#endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(DulcetStrings.playlistDone) { dismiss() }
#if os(macOS)
                        .focused($doneHasFocus)
#endif
                        .accessibilityIdentifier("dulcet.playlist.people.done")
                }
            }
            .alert(DulcetStrings.peopleStopQuestion(item.displayTitle), isPresented: $asksToStop) {
                Button(DulcetStrings.peopleStop, role: .destructive) {
                    people.make(.stop(page.people.filter { !$0.isMaker }.map(\.person)), in: id)
                }
                Button(DulcetStrings.playlistCancel, role: .cancel) {}
            } message: {
                Text(DulcetStrings.peopleStopMessage)
            }
            .alert(DulcetStrings.peopleLeaveQuestion(item.displayTitle), isPresented: $asksToLeave) {
                Button(DulcetStrings.peopleLeave, role: .destructive) { leave(page) }
                Button(DulcetStrings.playlistCancel, role: .cancel) {}
            } message: {
                Text(item.standing.inServerLibrary ? DulcetStrings.peopleLeaveServerMessage : DulcetStrings.peopleLeaveMessage)
            }
        }
        .onAppear { people.look(at: id) }
        .onDisappear { people.forgetProblem(of: id) }
        .onChange(of: people.problems[id]) { _, problem in
            if let problem { AccessibilityNotification.Announcement(problem).post() }
        }
#if os(iOS)
        .presentationDetents(height.map { [.height($0)] } ?? [.fraction(DulcetMetrics.peopleSheetShare), .large])
        .modifier(DulcetPeopleSheetRoom(height: height))
        .presentationDragIndicator(.visible)
        // Glass would let the page's cover and buttons through behind the names.
        .presentationBackground(Color(uiColor: .systemGroupedBackground))
#else
        .frame(width: DulcetMetrics.macPickerSheetSize.width,
               height: min(height ?? DulcetMetrics.macPickerSheetSize.height, DulcetMetrics.macPeopleSheetMaxHeight))
        .task {
            // The sheet gives the focus to its first button once it is up, whatever defaultFocus says.
            try? await Task.sleep(for: .milliseconds(100))
            doneHasFocus = true
        }
#endif
    }

    private func members(_ page: DulcetPlaylistPeoplePage) -> some View {
        Section {
            ForEach(page.people) { member in
                row(member.person, detail: member.isMaker ? DulcetStrings.peopleStarted
                    : member.songs.flatMap { $0 > 0 ? DulcetStrings.peopleAddedSongs($0) : nil }) {
                    if item.standing.isOwn, !member.isMaker {
                        Button { people.make(.remove(member.person), in: id) } label: {
                            Image(systemName: "minus.circle.fill")
                                .font(.title3)
                                .dulcetForeground(isOnline ? .dangerIconOnWindow : .secondaryTextOnWindow)
                                .dulcetDimsWhenDisabled()
                                .frame(minWidth: Self.removeSize, minHeight: Self.removeSize, alignment: Self.removeAlignment)
                                .contentShape(.rect)
                        }
                        .buttonStyle(.borderless)
                        .disabled(!isOnline)
                        .accessibilityLabel(DulcetStrings.peopleRemoveNamed(member.person.name))
                        .accessibilityIdentifier("dulcet.playlist.people.remove")
                    }
                }
            }
        } header: {
            Text(DulcetStrings.peopleInPlaylist).dulcetForeground(.secondaryTextOnWindow)
        } footer: {
            // Under the people who can be added, where there are any.
            if item.standing.isOwn, page.others?.isEmpty != false {
                Group {
                    if page.people.count > 1 { Text(whatTheyCan) } else if page.others != nil { Text(DulcetStrings.peopleNobodyElse) }
                }
                .dulcetForeground(.secondaryTextOnWindow)
            }
        }
    }

    private func candidates(_ others: [DulcetPerson]) -> some View {
        Section {
            ForEach(others) { person in
                row(person, detail: nil) {
                    Button(DulcetStrings.peopleAdd) { people.make(.add(person), in: id) }
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .fontWeight(.semibold)
                        .disabled(!isOnline)
                        .accessibilityLabel(DulcetStrings.peopleAddNamed(person.name))
                        .accessibilityIdentifier("dulcet.playlist.people.add")
                }
            }
        } header: {
            Text(DulcetStrings.peopleAddSomeone).dulcetForeground(.secondaryTextOnWindow)
        } footer: {
            Text(whatTheyCan).dulcetForeground(.secondaryTextOnWindow)
        }
    }

    private var whatTheyCan: String {
        item.standing.inServerLibrary ? DulcetStrings.peopleInServerLibrary : DulcetStrings.peopleCanChange
    }

    private func row(_ person: DulcetPerson, detail: String?, @ViewBuilder action: () -> some View) -> some View {
        // Beside a large disc large names would break in the middle.
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs)) : AnyLayout(HStackLayout(spacing: DulcetSpacing.sm))
        return HStack(spacing: DulcetSpacing.sm) {
            layout {
                DulcetPersonDisc(person: person, size: discSize)
                VStack(alignment: .leading, spacing: 0) {
                    Text(person.isMe ? DulcetStrings.you : person.name)
                        .dulcetForeground(.primaryTextOnWindow)
                    if let detail {
                        Text(detail)
                            .font(.footnote)
                            .dulcetForeground(.secondaryTextOnWindow)
                    }
                }
                .accessibilityElement(children: .combine)
                .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
            }
            Spacer(minLength: DulcetSpacing.xs)
            action()
        }
    }

    private func leave(_ page: DulcetPlaylistPeoplePage) {
        guard let me = page.people.first(where: \.person.isMe)?.person else { return }
        let stays = item.standing.inServerLibrary
        people.make(.leave(me), in: id) { hasLeft in
            guard hasLeft else { return }
            dismiss()
            if !stays { left() }
        }
    }
}

/// Red on the Mac too, where a button's role only colors it in menus and alerts.
private struct DulcetPeopleDestructiveButton: ViewModifier {
    func body(content: Content) -> some View {
#if os(macOS)
        content.tint(Color.dulcetDanger)
#else
        content
#endif
    }
}

#if os(iOS)
/// An iPad's sheet stops at a form's own height, whatever its detent asks for, and hid the last button.
private struct DulcetPeopleSheetRoom: ViewModifier {
    @Environment(\.horizontalSizeClass) private var width
    let height: CGFloat?

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *), width == .regular {
            content.presentationSizing(Sizing(height: height))
        } else {
            content
        }
    }

    @available(iOS 18.0, *)
    private struct Sizing: PresentationSizing {
        let height: CGFloat?

        func proposedSize(for root: PresentationSizingRoot, context: PresentationSizingContext) -> ProposedViewSize {
            let form = FormPresentationSizing.form.proposedSize(for: root, context: context)
            return .init(width: form.width, height: height ?? form.height)
        }
    }
}
#endif

/// Everything on the page of people at once, where the screen has room for it.
private struct DulcetPeopleSheetHeight: ViewModifier {
    @Binding var height: CGFloat?

    func body(content: Content) -> some View {
        if #available(iOS 18.0, macOS 15.0, *) {
            content.onScrollGeometryChange(for: CGFloat.self) { Self.needed($0) } action: { _, needed in
                if needed > 0 { height = needed }
            }
        } else {
            // Nothing says the height there; the sheet can be pulled up or scrolled.
            content
        }
    }

    @available(iOS 18.0, macOS 15.0, *)
    private static func needed(_ page: ScrollGeometry) -> CGFloat {
#if os(macOS)
        (page.contentSize.height + page.contentInsets.top + page.contentInsets.bottom).rounded(.up)
#else
        (page.contentSize.height + page.contentInsets.top).rounded(.up)
#endif
    }
}
#endif
#endif
