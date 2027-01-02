import Accessibility
import SwiftUI

enum DulcetQueueStrings {
    static let upNext = text("queue.upNext", "Up Next")
    static let nothingUpNext = text("queue.nothingUpNext", "Nothing Up Next")
    static let clear = text("queue.clear", "Clear")
    static let remove = text("queue.remove", "Remove")
    static let removeFromQueue = text("queue.removeFromQueue", "Remove from Queue")
    static let reorder = text("queue.reorder", "Reorder")
    static let playNext = text("queue.playNext", "Play Next")
    static let playLater = text("queue.playLater", "Play Last")
    static let moveUp = text("queue.moveUp", "Move Up")
    static let moveDown = text("queue.moveDown", "Move Down")
    static let continuePlaying = text("queue.continuePlaying", "Continue Playing")
    static let autoPlayingSimilar = text("queue.autoPlayingSimilar", "AutoPlaying similar music")
    static let previouslyPlayed = text("queue.history", "Previously Played")
    static let playAgain = text("queue.playAgain", "Play Again")
    static let airPlay = text("queue.airPlay", "AirPlay")
    static let volume = text("queue.volume", "Volume")

    static func playingFrom(_ source: String) -> String {
        String(
            localized: "queue.playingFrom",
            defaultValue: "Playing from \(source)",
            bundle: .module
        )
    }

    private static func text(
        _ key: StaticString,
        _ fallback: String.LocalizationValue
    ) -> String {
        String(localized: key, defaultValue: fallback, bundle: .module)
    }
}

/// The Up Next section: the entries after the current one. On iPhone and iPad a touch marks a
/// row and the play button it then has plays it, so the song never changes by accident. Drag to
/// reorder and swipe to remove where the platform has those gestures; a context menu carries the
/// same actions everywhere, including tvOS, which has neither.
///
/// It renders rows only. The owner of the Now Playing screen decides where it sits and wraps it
/// in its own container; it is a `List` section so it composes into an existing `List`.
public struct DulcetUpNextSection: View {
    private let model: DulcetUpNextModel
    private let onEdit: (DulcetQueueEditIntent) -> Void
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private let autoplay: DulcetAutoplayToggle?
    var showsEmptyState = true
    /// False where the list has this header standing above its rows.
    var showsHeader = true
#if os(macOS)
    /// The rows chosen in the list that holds this section, and what a chosen row stands on.
    var chosen = DulcetMacQueueChoice()
#endif
#if os(iOS)
    @Environment(\.editMode) private var editMode
    /// The drag a row's handle is making, and every row's frame for it to measure against.
    @State private var handleDrag: DulcetQueueHandleDrag?
    @State private var displayedModel: DulcetUpNextModel?
    /// The player can publish a new queue before SwiftUI refreshes the section.
    var currentNowPlaying: (() -> DulcetNowPlaying?)?
    /// The rows the list has laid out now: a lazy list drops a row's view when it scrolls away.
    @State private var rowFrames: [DulcetQueueEntryID: CGRect] = [:]
    /// The lifted row as the list draws it, above every row: set by the list that holds this
    /// section. Without one the row is drawn in its own place, moved by the drag.
    var lift: DulcetQueueLift?
#endif

    /// DJ mode: the rows that are mixed into, and for how long.
    private let joints: [DulcetQueueEntryID: TimeInterval]

    public init(nowPlaying: DulcetNowPlaying?, onEdit: @escaping (DulcetQueueEditIntent) -> Void, autoplay: DulcetAutoplayToggle? = nil) {
        self.autoplay = autoplay
        joints = nowPlaying?.dj?.mixed ?? [:]
        model = DulcetUpNextModel(nowPlaying: nowPlaying)
        self.onEdit = onEdit
    }

    public var body: some View {
        Section {
            if model.upcoming.isEmpty && showsEmptyState {
                ContentUnavailableView {
                    Label(DulcetQueueStrings.nothingUpNext, systemImage: "list.bullet")
                        .accessibilityIdentifier("dulcet.upNext.empty")
                }
                // Not louder than the page, as on the empty queue's own screen.
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(maxWidth: .infinity)
                // The row's own inset and rule would pull it off the pane's centre and leave a
                // rule beginning under the text.
                .listRowInsets(EdgeInsets())
#if !os(tvOS)
                .listRowSeparator(.hidden)
#endif
                .listRowBackground(Color.clear)
            } else {
                rows
            }
        } header: {
            if showsHeader { header.dulcetQueueRowInsets(vertical: 0, isHeader: true) }
        }
#if os(iOS)
        .onChange(of: model, initial: true) { _, model in
            displayedModel = model
            if let drag = handleDrag, model.upcoming.map(\.id) != drag.entryIDs {
                endHandleDrag(.cancelled)
            }
        }
#endif
    }

    var header: some View {
        DulcetQueueHeader(model: model, autoplay: autoplay, onEdit: onEdit)
    }

    @ViewBuilder
    private var rows: some View {
        #if os(tvOS)
        ForEach(Array(model.upcoming.enumerated()), id: \.element.id) { offset, entry in
            row(entry, offset: offset)
        }
        #else
        ForEach(Array(model.upcoming.enumerated()), id: \.element.id) { offset, entry in
            row(entry, offset: offset)
        }
        .onMove { source, destination in
            guard let move = model.moveIntent(fromOffsets: source, toOffset: destination) else { return }
            DulcetHaptic.reorder.play()
            onEdit(move)
        }
#if os(macOS)
        .onDelete { offsets in
            guard let removal = model.removeIntent(atOffsets: offsets) else { return }
            DulcetHaptic.remove.play()
            onEdit(removal)
        }
        .deleteDisabled(dynamicTypeSize.isAccessibilitySize)
#endif
        .moveDisabled(dynamicTypeSize.isAccessibilitySize)
        #endif
    }

    @ViewBuilder
    private func row(_ entry: DulcetQueueEntry, offset: Int) -> some View {
#if os(iOS)
        let lifted = handleDrag?.sourceID == entry.id
        // With a list drawing the lifted row above the rows, its own place stays empty: the list
        // may take this row's view away as it scrolls under the finger, and the drag goes on.
        let floats = lift != nil
        baseRow(entry, offset: offset)
            .onDisappear { rowFrames[entry.id] = nil }
            // Until the lifted one has come to rest over it.
            .opacity(lift?.entry?.id == entry.id ? 0 : 1)
            .background {
                if lifted && !floats {
                    RoundedRectangle(cornerRadius: DulcetMetrics.liftedRowCornerRadius, style: .continuous)
                        .fill(.regularMaterial)
                        .shadow(color: .black.opacity(0.25), radius: 12, y: 4)
                        .padding(.horizontal, -DulcetUpNextList.rowInset / 2)
                }
            }
            .scaleEffect(lifted && !floats ? 1.03 : 1)
            .offset(y: lifted ? (floats ? 0 : handleDrag?.liftedOffset ?? 0) : handleDrag?.displacement(of: offset) ?? 0)
            // Read outside the offset: a frame read inside it moves with the drag, the drag reads
            // the scroll from the frames, and the two chase each other without settling (the app
            // never went idle after a drag in hosted CI, run 46094370027).
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { frame in
                rowFrames[entry.id] = frame
                observeRowFrames()
            }
            .zIndex(lifted ? 1 : 0)
            .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                if !isEditing && handleDrag == nil {
                    Button(role: .destructive) { remove(entry.id) } label: {
                        Label(DulcetQueueStrings.remove, systemImage: "trash")
                    }
                    // Now Playing's white tint would also color the native swipe action.
                    .tint(.red)
                }
            }
#else
        baseRow(entry, offset: offset)
#endif
    }

#if os(iOS)
    /// The trailing gesture slot is active outside Edit mode and accessibility sizes: two or more
    /// queued rows show the reorder grabber, while a lone queued row gets the flick-only removal
    /// area (no grabber, since there is nothing to reorder it against), keeping More in one column
    /// across queued and AutoPlay rows.
    private var showsTrailingGestureArea: Bool {
        !isEditing && !dynamicTypeSize.isAccessibilitySize
    }

    private var showsReorderHandle: Bool {
        showsTrailingGestureArea && model.upcoming.count > 1
    }

    private func reorderHandle(entryID: DulcetQueueEntryID) -> AnyView? {
#if DEBUG
        DulcetUIProofMarkers.input("handle", touch: model.upcoming.count, point: CGPoint(x: isEditing ? 1 : 0, y: dynamicTypeSize.isAccessibilitySize ? 1 : 0))
#endif
        guard showsTrailingGestureArea else { return nil }
        guard showsReorderHandle else {
            return AnyView(DulcetQueueFlickArea(remove: { remove(entryID) }))
        }
        return AnyView(DulcetQueueReorderHandle(callbacks: DulcetQueueHandleCallbacks(
            began: { beginHandleDrag(entryID: entryID) },
            changed: { translation in
                guard handleDrag != nil else { return }
                lift?.translation = translation
                withAnimation(.interactiveSpring(response: 0.22, dampingFraction: 0.86)) {
                    handleDrag?.translation = translation
                }
            },
            isActive: { handleDrag != nil },
            remove: { remove(entryID) },
            finished: { endHandleDrag($0) }
        )))
    }

    private var liveModel: DulcetUpNextModel {
        if let currentNowPlaying { return DulcetUpNextModel(nowPlaying: currentNowPlaying()) }
        return displayedModel ?? model
    }

    private func beginHandleDrag(entryID: DulcetQueueEntryID) -> Bool {
        guard handleDrag == nil else { return false }
        let entryIDs = model.upcoming.map(\.id)
        guard entryIDs == liveModel.upcoming.map(\.id),
              let offset = entryIDs.firstIndex(of: entryID),
              let origin = rowFrames[entryID] else { return false }
        let frames = entryIDs.map { rowFrames[$0] }
        guard let drag = DulcetQueueHandleDrag(source: offset, entryIDs: entryIDs, frames: frames) else { return false }
        let entry = model.upcoming[offset]
        DulcetHaptic.reorderLift.play()
        lift?.begin(entry: entry, origin: origin)
        withAnimation(.spring(response: 0.25, dampingFraction: 0.8)) { handleDrag = drag }
        return true
    }

    /// The upcoming position of every row laid out now, for the drag to read the scroll from.
    private func observeRowFrames() {
        guard let drag = handleDrag else { return }
        var current: [Int: CGRect] = [:]
        for (id, frame) in rowFrames {
            if let index = drag.indicesByID[id] { current[index] = frame }
        }
        handleDrag?.observe(currentFrames: current)
    }

    private func endHandleDrag(_ completion: DulcetQueueCarryCompletion) {
        guard let drag = handleDrag else { return }
        if let intent = drag.moveIntent(completion: completion, in: liveModel) {
            DulcetHaptic.reorder.play()
            // The queue reorders in this same update, so the rows take their new places without
            // first springing back to the old ones.
            var transaction = Transaction()
            transaction.disablesAnimations = true
            withTransaction(transaction) {
                handleDrag = nil
                onEdit(intent)
            }
            // One update later: in the same one, the list would animate its new order as well.
            DispatchQueue.main.async { if handleDrag == nil { land(drag) } }
        } else {
            if completion == .dropped { land(drag) } else { lift?.end() }
            withAnimation(.spring(response: 0.3, dampingFraction: 0.8)) { handleDrag = nil }
        }
    }
#endif

#if os(iOS)
    /// The lifted row glides from the finger to its place; the list already has the new order.
    private func land(_ drag: DulcetQueueHandleDrag) {
        guard let lift else { return }
        withAnimation(UIAccessibility.isReduceMotionEnabled ? nil : .spring(response: 0.25, dampingFraction: 0.9)) {
            lift.translation = drag.landing
            lift.settles = true
        } completion: {
            // Lifted again on the way, it belongs to the finger.
            if handleDrag == nil, lift.entry?.id == drag.sourceID { lift.end() }
        }
    }
#endif

    private func baseRow(_ entry: DulcetQueueEntry, offset: Int) -> some View {
        DulcetPlayerQueueRow(
            track: entry.track,
            sourceDisplayName: model.sourceDisplayName,
            accessibilityLayout: dynamicTypeSize.isAccessibilitySize,
            isEditing: isEditing,
            activationIdentifier: "dulcet.upNext.row.\(offset)",
            moreIdentifier: "dulcet.upNext.more.\(offset)",
            onActivate: { onEdit(model.jumpIntent(to: entry)) },
            entryID: entry.id,
            together: joints[entry.id],
            menuActions: {
#if os(macOS)
                DulcetMacQueueMenu(entries: chosen.menuEntries(for: entry, in: model), removes: true, onEdit: onEdit)
#else
                rowActions(entry, offset: offset)
#endif
            },
            editingActions: {
                HStack(spacing: DulcetSpacing.sm) {
                    Button(role: .destructive) { remove(entry.id) } label: {
                        Label(DulcetQueueStrings.remove, systemImage: "minus.circle.fill")
                            .dulcetForeground(.dangerIconOnTint)
                    }
                    .accessibilityIdentifier("dulcet.upNext.remove.\(offset)")
                    Spacer(minLength: 0)
                    Button {
                        move(entry, offset: offset, upward: true)
                    } label: { Image(systemName: "arrow.up") }
                    .accessibilityLabel(DulcetQueueStrings.moveUp)
                    .disabled(offset == 0)
                    .opacity(offset == 0 ? 0.35 : 1)
                    .accessibilityIdentifier("dulcet.upNext.move-up.\(offset)")
                    Button {
                        move(entry, offset: offset, upward: false)
                    } label: { Image(systemName: "arrow.down") }
                    .accessibilityLabel(DulcetQueueStrings.moveDown)
                    .disabled(offset + 1 == model.upcoming.count)
                    .opacity(offset + 1 == model.upcoming.count ? 0.35 : 1)
                    .accessibilityIdentifier("dulcet.upNext.move-down.\(offset)")
                }
                .font(.subheadline)
                .buttonStyle(.borderless)
                .frame(minHeight: 44)
            },
            reorderHandle: platformReorderHandle(entryID: entry.id)
        )
#if os(macOS)
        .standing(on: chosen.surface(of: entry.id))
#endif
        // Keep named moves available when a listener uses the row without its handle.
        // On iOS the swipe action exposes Remove, and Edit has its own removal button.
        .accessibilityActions {
            if offset > 0,
               let intent = model.moveIntent(
                   fromOffsets: IndexSet(integer: offset),
                   toOffset: offset - 1
               ) {
                Button(DulcetQueueStrings.moveUp) { onEdit(intent) }
            }
            if offset + 1 < model.upcoming.count,
               let intent = model.moveIntent(
                   fromOffsets: IndexSet(integer: offset),
                   toOffset: offset + 2
               ) {
                Button(DulcetQueueStrings.moveDown) { onEdit(intent) }
            }
            #if !os(iOS)
            Button(DulcetQueueStrings.remove) { remove(entry.id) }
            #endif
        }
#if os(iOS)
        .background {
            if showsTrailingGestureArea {
                DulcetQueueRowFlickMarker(remove: { remove(entry.id) })
            }
        }
#endif
    }

    private func platformReorderHandle(entryID: DulcetQueueEntryID) -> AnyView? {
#if os(iOS)
        reorderHandle(entryID: entryID)
#else
        nil
#endif
    }

    private var isEditing: Bool {
#if os(iOS)
        editMode?.wrappedValue.isEditing == true
#else
        false
#endif
    }

    private func move(_ entry: DulcetQueueEntry, offset: Int, upward: Bool) {
        if let intent = model.moveIntent(fromOffsets: IndexSet(integer: offset),
            toOffset: upward ? offset - 1 : offset + 2) {
            onEdit(intent)
        }
    }

#if !os(macOS)
    @ViewBuilder
    private func rowActions(_ entry: DulcetQueueEntry, offset: Int) -> some View {
        Section {
            Button(DulcetQueueStrings.remove, systemImage: "minus.circle", role: .destructive) { remove(entry.id) }
#if os(tvOS)
            // Elsewhere a row is dragged by its handle.
            if offset > 0,
               let intent = model.moveIntent(
                   fromOffsets: IndexSet(integer: offset),
                   toOffset: offset - 1
               ) {
                Button(DulcetQueueStrings.moveUp, systemImage: "arrow.up") { onEdit(intent) }
            }
            if offset + 1 < model.upcoming.count,
               let intent = model.moveIntent(
                   fromOffsets: IndexSet(integer: offset),
                   toOffset: offset + 2
               ) {
                Button(DulcetQueueStrings.moveDown, systemImage: "arrow.down") { onEdit(intent) }
            }
#endif
        }
    }
#endif

    private func remove(_ id: DulcetQueueEntryID) {
        DulcetHaptic.remove.play()
        withAnimation(.snappy) { onEdit(.remove(id)) }
    }
}

/// The same installed header is used above populated lists and the empty overlay.
private struct DulcetQueueHeader: View {
    let model: DulcetUpNextModel
    let autoplay: DulcetAutoplayToggle?
    let onEdit: (DulcetQueueEditIntent) -> Void
    @State private var confirmingClear = false
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Where the finger has the dial.
    @State private var dialAmount: Int?
    /// The dial and the songs below it move as one, so the header's height changes in an animation of its own.
    @State private var showsDial: Bool?

    /// Nil where nobody mixes for this server. A station goes its own way.
    private var dj: DulcetDJ? {
        store.snapshot.nowPlaying?.dj == nil || model.isStation ? nil : store.listening?.dj
    }

    private var mixes: Bool { dj != nil && showsDial ?? (dj?.isOn == true) }

    var body: some View {
            VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                if dynamicTypeSize.isAccessibilitySize {
                    headerTitle
                    headerActions
                } else {
                    HStack(alignment: .center) {
                        headerTitle
                        Spacer(minLength: DulcetSpacing.sm)
                        // In a narrow column the title gives way, never the buttons' words.
                        headerActions.fixedSize()
                    }
                }
#if !os(tvOS)
                if let dj, mixes {
                    DulcetDJDial(dj: dj, shown: $dialAmount, set: store.setDJ)
                        // Gone before the first song arrives in its place, and there only once the songs have left it.
                        .transition(.asymmetric(insertion: .opacity.animation(.easeOut(duration: 0.2).delay(0.12)), removal: .opacity.animation(.easeOut(duration: 0.1))))
                }
#endif
            }
            .onChange(of: dj?.isOn == true, initial: true) { _, isOn in
                if showsDial == nil { showsDial = isOn } else {
                    withAnimation(reduceMotion ? nil : .snappy) { showsDial = isOn }
                }
            }
            .textCase(nil)
            .padding(.vertical, DulcetSpacing.xs)
    }

    /// Only AutoPlay's songs come next, so this header stands for them.
    private var goesOnByItself: Bool { autoplay?.isOn == true && model.onlyAutoplayFollows }

    private var headerTitle: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(goesOnByItself ? DulcetQueueStrings.continuePlaying : DulcetQueueStrings.upNext)
#if os(tvOS)
                .font(.title3.weight(.semibold))
#else
                .font(.headline)
#endif
            if let line = mixes ? DulcetDJStrings.says(dialAmount ?? dj?.amount ?? 0)
                : goesOnByItself ? DulcetQueueStrings.autoPlayingSimilar : model.sourceDisplayName.map(DulcetQueueStrings.playingFrom) {
                Text(line)
                    .font(.caption)
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }

    private var headerActions: some View {
        HStack(spacing: DulcetSpacing.md) {
            if !model.upcoming.isEmpty {
                Button(DulcetQueueStrings.clear) { confirmingClear = true }
#if os(tvOS)
                    .buttonStyle(DulcetTVActionButtonStyle())
#endif
                    .accessibilityIdentifier("dulcet.upNext.clear")
                    .confirmationDialog(DulcetQueueStrings.clear, isPresented: $confirmingClear) {
                        Button(DulcetQueueStrings.clear, role: .destructive) { onEdit(.clearUpcoming) }
                    }
#if os(tvOS)
                    .tint(nil) // The player's white would leave the focused answer without its words.
#endif
#if os(iOS)
                EditButton().accessibilityIdentifier("dulcet.upNext.edit")
#endif
            }
            if let dj { DulcetDJButton(dj: dj, set: store.setDJ) }
            // A station never runs out, so AutoPlay has nothing to do while one plays.
            if let autoplay, !model.isStation {
                Button { autoplay.set(!autoplay.isOn) } label: {
                    Image(systemName: "infinity").dulcetQueueSwitch(isOn: autoplay.isOn)
                }
#if os(tvOS)
                // Off rests bare and on holds the plate, in Apple TV's one focus treatment.
                .buttonStyle(DulcetTVActionButtonStyle(shape: .circle, hasRestingPlate: autoplay.isOn))
#else
                .dulcetMediaButtonStyle()
#endif
                .accessibilityAddTraits(autoplay.isOn ? .isSelected : [])
#if os(iOS)
                // Keep the native Switch semantics and 0/1 value used by VoiceOver and the
                // existing AutoPlay proofs while drawing the compact infinity control.
                .accessibilityRepresentation {
                    Toggle(DulcetStrings.autoplay, isOn: Binding(get: { autoplay.isOn }, set: autoplay.set))
                        .toggleStyle(.switch)
                        .accessibilityIdentifier("dulcet.upNext.autoplay.toggle")
                }
#endif
                .accessibilityLabel(DulcetStrings.autoplay)
                .accessibilityHint(autoplay.isActive ? DulcetStrings.autoplayFootnote : DulcetStrings.autoplayPaused)
                .accessibilityIdentifier("dulcet.upNext.autoplay.toggle")
            }
        }
        .font(.subheadline)
        .buttonStyle(.borderless)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }

}

extension View {
    /// The queue's one horizontal edge, on a row or a section header. Apple TV's focus platters
    /// keep the list's own insets.
    @ViewBuilder
    func dulcetQueueRowInsets(vertical: CGFloat = DulcetUpNextList.rowVerticalInset, isHeader: Bool = false) -> some View {
#if os(tvOS)
        self
#elseif os(macOS)
        // A Mac list adds its own margin to a row and none to a section header, which put the
        // rows' covers to the right of the header above them (OBSERVED in Mac captures).
        listRowInsets(EdgeInsets(
            top: vertical,
            leading: isHeader ? DulcetUpNextList.rowInset : 0,
            bottom: vertical,
            trailing: isHeader ? DulcetUpNextList.rowInset : 0
        ))
#else
        listRowInsets(EdgeInsets(
            top: vertical,
            leading: DulcetUpNextList.rowInset,
            bottom: vertical,
            trailing: DulcetUpNextList.rowInset
        ))
#endif
    }
}

/// The AutoPlay switch as Up Next shows it (spec §14.8).
public struct DulcetAutoplayToggle {
    public let isOn: Bool
    /// False while Shuffle or Repeat is on: AutoPlay then adds nothing, and says why.
    public let isActive: Bool
    public let set: (Bool) -> Void

    public init(isOn: Bool, isActive: Bool, set: @escaping (Bool) -> Void) {
        self.isOn = isOn
        self.isActive = isActive
        self.set = set
    }
}

/// AutoPlay, after everything the person queued: the switch, and the tracks it has queued. A row
/// plays that track now; a swipe or Remove takes it out.
struct DulcetAutoplaySection: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#if os(iOS)
    @Environment(\.editMode) private var editMode
#endif
    private let model: DulcetUpNextModel
    private let toggle: DulcetAutoplayToggle
    private let onEdit: (DulcetQueueEditIntent) -> Void
#if os(macOS)
    var chosen = DulcetMacQueueChoice()
#endif

    init(nowPlaying: DulcetNowPlaying?, toggle: DulcetAutoplayToggle, onEdit: @escaping (DulcetQueueEditIntent) -> Void) {
        model = DulcetUpNextModel(nowPlaying: nowPlaying)
        self.toggle = toggle
        self.onEdit = onEdit
    }

    private var heading: some View {
        Text(toggle.isActive ? DulcetStrings.autoplay : DulcetStrings.autoplayPaused)
            // A section's heading at the rank of Up Next's above it.
            .font(.headline)
#if os(tvOS)
            .padding(.top, DulcetSpacing.sm)
#endif
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            .dulcetForeground(.primaryTextOnWindow)
            .lineLimit(nil)
    }

    var body: some View {
        if toggle.isOn && !model.autoplay.isEmpty && !model.isStation {
            section
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.upNext.autoplay")
        }
    }

    @ViewBuilder private var section: some View {
#if os(iOS)
        // A row, so it scrolls away: as a pinned header it stood in a box over the songs under it.
        Section {
            if !model.onlyAutoplayFollows {
                heading
                    .padding(.top, DulcetSpacing.sm)
                    .listRowSeparator(.hidden)
                    .accessibilityAddTraits(.isHeader)
            }
            autoplayRows
        }
#else
        Section { autoplayRows } header: {
            if !model.onlyAutoplayFollows { heading.dulcetQueueRowInsets(vertical: 0, isHeader: true) }
        }
#endif
    }

    @ViewBuilder
    private var autoplayRows: some View {
        #if os(macOS)
        ForEach(Array(model.autoplay.enumerated()), id: \.element.id) { offset, entry in
            row(entry, offset: offset)
        }
        .onDelete { offsets in
            guard let removal = model.removeIntent(atOffsets: offsets, autoplay: true) else { return }
            DulcetHaptic.remove.play()
            onEdit(removal)
        }
        #else
        ForEach(Array(model.autoplay.enumerated()), id: \.element.id) { offset, entry in
            row(entry, offset: offset)
        }
        #endif
    }

    /// The queue's own row, so the two sections read as one list at every size and on every
    /// platform; two row designs drifted apart in size, order and actions.
    private func row(_ entry: DulcetQueueEntry, offset: Int) -> some View {
        DulcetPlayerQueueRow(
            track: entry.track,
            sourceDisplayName: model.sourceDisplayName,
            accessibilityLayout: dynamicTypeSize.isAccessibilitySize,
            isEditing: false,
            activationIdentifier: "dulcet.upNext.autoplay.row.\(offset)",
            moreIdentifier: "dulcet.upNext.autoplay.more.\(offset)",
            onActivate: { onEdit(model.jumpIntent(to: entry)) },
            entryID: entry.id,
            menuActions: {
#if os(macOS)
                DulcetMacQueueMenu(entries: chosen.menuEntries(for: entry, in: model), removes: true, onEdit: onEdit)
#else
                Section {
                    Button(DulcetQueueStrings.remove, systemImage: "minus.circle", role: .destructive) { removeAutoplay(offset: offset) }
                }
#endif
            },
            editingActions: { EmptyView() },
            reorderHandle: platformFlickArea(offset: offset)
        )
#if os(macOS)
        .standing(on: chosen.surface(of: entry.id))
#endif
#if os(iOS)
        .background {
            if !isEditing && !dynamicTypeSize.isAccessibilitySize {
                DulcetQueueRowFlickMarker(remove: { removeAutoplay(offset: offset) })
            }
        }
        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
            if !isEditing {
                Button(role: .destructive) { removeAutoplay(offset: offset) } label: {
                    Label(DulcetQueueStrings.remove, systemImage: "trash")
                }
                // Now Playing's white tint would also color the native swipe action.
                .tint(.red)
            }
        }
#endif
        .accessibilityActions {
            #if !os(iOS)
            Button(DulcetQueueStrings.remove) { removeAutoplay(offset: offset) }
            #endif
        }
    }

    private func platformFlickArea(offset: Int) -> AnyView? {
#if os(iOS)
        guard !isEditing && !dynamicTypeSize.isAccessibilitySize else { return nil }
        return AnyView(DulcetQueueFlickArea(remove: { removeAutoplay(offset: offset) }))
#else
        nil
#endif
    }

    private var isEditing: Bool {
#if os(iOS)
        editMode?.wrappedValue.isEditing == true
#else
        false
#endif
    }

    private func removeAutoplay(offset: Int) {
        guard let removal = model.removeIntent(atOffsets: [offset], autoplay: true) else { return }
        DulcetHaptic.remove.play()
        withAnimation(.snappy) { onEdit(removal) }
    }
}

#if os(iOS)
/// The Up Next row a grabber drag holds, shared by the section that runs the drag and the list
/// that draws the row above its rows.
@MainActor @Observable
final class DulcetQueueLift {
    private(set) var entry: DulcetQueueEntry?
    /// The row's frame in the global space when it was lifted.
    private(set) var origin: CGRect = .zero
    /// How far the finger has moved since.
    var translation: CGFloat = 0
    /// Let go: on the way to its place it becomes an ordinary row again.
    var settles = false

    func begin(entry: DulcetQueueEntry, origin: CGRect) {
        self.entry = entry
        self.origin = origin
        translation = 0
        settles = false
    }

    func end() {
        entry = nil
        translation = 0
    }
}
#endif

/// A standalone Up Next list, for a sheet or a column. Rows can still be touched: on iOS the handle
/// drags a row and a swipe removes it without entering edit mode, which would disable the tap.
public struct DulcetUpNextList: View {
    private let nowPlaying: DulcetNowPlaying?
    private let onEdit: (DulcetQueueEditIntent) -> Void
    private let autoplay: DulcetAutoplayToggle?
    private let showsCurrentTrack: Bool
    private let currentNowPlaying: (() -> DulcetNowPlaying?)?
#if os(iOS)
    @State private var editMode: EditMode = .inactive
    /// The row a grabber drag holds, drawn above the list so it stays under the finger while the
    /// list scrolls its own place away.
    @State private var lift = DulcetQueueLift()
    @State private var mark = DulcetQueueMark()
    @State private var listFrame: CGRect = .zero
#endif
#if os(macOS)
    /// The rows chosen, as in Music's Playing Next: a click chooses one, Shift and Command several.
    @State private var selection: Set<DulcetQueueEntryID> = []
    @FocusState private var hasKeyboard: Bool
    @State private var listID = UUID()
    @Environment(\.controlActiveState) private var controlActiveState
    @Environment(\.dulcetShowsLibrary) private var showsLibrary
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
#endif

    public init(
        nowPlaying: DulcetNowPlaying?,
        onEdit: @escaping (DulcetQueueEditIntent) -> Void,
        autoplay: DulcetAutoplayToggle? = nil,
        showsCurrentTrack: Bool = true
    ) {
        self.init(
            nowPlaying: nowPlaying,
            onEdit: onEdit,
            autoplay: autoplay,
            showsCurrentTrack: showsCurrentTrack,
            currentNowPlaying: nil
        )
    }

    init(
        nowPlaying: DulcetNowPlaying?,
        onEdit: @escaping (DulcetQueueEditIntent) -> Void,
        autoplay: DulcetAutoplayToggle?,
        showsCurrentTrack: Bool,
        currentNowPlaying: (() -> DulcetNowPlaying?)?
    ) {
        self.nowPlaying = nowPlaying
        self.onEdit = onEdit
        self.autoplay = autoplay
        self.showsCurrentTrack = showsCurrentTrack
        self.currentNowPlaying = currentNowPlaying
    }

    /// The queue's rows and headers from the list's edge, set rather than inherited: the plain
    /// list's own inset changed with the text size and with its content margins (OBSERVED in
    /// iPhone captures: 8 and 16 points). The empty queue's header matches it, so the header stays
    /// put as the queue empties, and a column aligning content with the rows subtracts it.
    static var rowInset: CGFloat {
#if os(tvOS)
        DulcetSpacing.md
#else
        8
#endif
    }

    /// The space above and below each row inside the list. A phone's rows sit closer, with no
    /// padding of their own (``DulcetPlayerQueueRow``), so the queue reads as a long list.
    static var rowVerticalInset: CGFloat {
#if os(iOS)
        6
#else
        DulcetSpacing.xs
#endif
    }

    /// The room over the first row, which the fade under a phone's header takes at rest.
    static var topMargin: CGFloat {
#if os(iOS)
        rowVerticalInset
#else
        0
#endif
    }

    public var body: some View {
        let model = DulcetUpNextModel(nowPlaying: nowPlaying)
        let hasAutoplay = autoplay?.isOn == true && !model.autoplay.isEmpty
        if model.upcoming.isEmpty && !hasAutoplay && model.recentHistory.isEmpty
            && (!showsCurrentTrack || nowPlaying == nil) {
            VStack(spacing: 0) {
                upcomingSection.header
                    .padding(.horizontal, Self.rowInset)
#if os(macOS)
                    // Where the list puts this header once a track arrives, so it does not move.
                    .padding(.top, 4)
#endif
                ContentUnavailableView {
                    Label(DulcetQueueStrings.nothingUpNext, systemImage: "list.bullet")
                        .accessibilityIdentifier("dulcet.upNext.empty")
                }
                // Not louder than the page: it stops at the size the header above it stops.
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            // A container, or this identifier replaces every child's: the AutoPlay switch and the
            // empty label both read as "dulcet.upNext" (OBSERVED in the iPhone accessibility tree).
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.upNext")
        } else {
        list
        }
    }

#if os(macOS)
    private var list: some View {
        let model = DulcetUpNextModel(nowPlaying: nowPlaying)
        let entries = model.upcoming + model.autoplay + model.recentHistory
        let picked = chosen.hasKeyboard ? entries.filter { selection.contains($0.id) } : []
        return List(selection: $selection) { sections }
            .listStyle(.plain)
            .background { DulcetMacListKeepsOwnFill() }
            .focused($hasKeyboard)
            .onChange(of: picked.map(\.id), initial: true) { tellSongMenu(picked, removes: !picked.contains(where: model.history.contains)) }
            .onDisappear { store?.songSelection.leaveQueue(listID) }
            .contextMenu(forSelectionType: DulcetQueueEntryID.self) { ids in
                let chosen = entries.filter { ids.contains($0.id) }
                if !chosen.isEmpty {
                    DulcetMacQueueMenu(entries: chosen, removes: !chosen.contains(where: model.history.contains), onEdit: onEdit)
                }
            } primaryAction: { ids in
                if let entry = entries.first(where: { ids.contains($0.id) }) { onEdit(model.jumpIntent(to: entry)) }
            }
            .dulcetSongShareHost(pointsAtMouse: true)
            .onDeleteCommand {
                let removed = (model.upcoming + model.autoplay).filter { selection.contains($0.id) }
                guard !removed.isEmpty else { return }
                DulcetHaptic.remove.play()
                onEdit(.removeEntries(removed.map(\.id)))
            }
            .onChange(of: entries.map(\.id)) { _, ids in selection.formIntersection(ids) }
            .accessibilityIdentifier("dulcet.upNext")
    }

    private func tellSongMenu(_ picked: [DulcetQueueEntry], removes: Bool) {
        guard let store else { return }
        guard let first = picked.first else { return store.songSelection.leaveQueue(listID) }
        store.songSelection.choose(inQueue: .init(list: listID, rows: picked.map(\.id), song: first.track.id) { [onEdit, showsLibrary] in
            AnyView(DulcetMacQueueMenu(entries: picked, removes: removes, onEdit: onEdit).environment(\.dulcetShowsLibrary, showsLibrary))
        })
    }

    private var chosen: DulcetMacQueueChoice {
        DulcetMacQueueChoice(rows: selection, hasKeyboard: hasKeyboard && controlActiveState == .key)
    }
#else
    private var list: some View {
#if os(iOS)
        VStack(spacing: 0) {
            if !showsCurrentTrack { upcomingSection.header.padding(.horizontal, Self.rowInset) }
            List { sections }
                // Rows on the player's own background, as the system player's queue: the default style
                // drew an inset card in the dark appearance and bare rows in the light one.
                .listStyle(.plain)
                // They leave through a fade under the header, which stands on nothing.
                .mask {
                    VStack(spacing: 0) {
                        LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom)
                            .frame(height: Self.rowVerticalInset * 2)
                        Color.black
                    }
                }
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { listFrame = $0 }
                .overlay(alignment: .topLeading) { liftedRow }
                .accessibilityIdentifier("dulcet.upNext")
        }
        .environment(\.editMode, $editMode)
        .environment(mark)
        .onChange(of: editMode.isEditing) { mark.clear() }
#else
        List { sections }
            .accessibilityIdentifier("dulcet.upNext")
#endif
    }
#endif

    @ViewBuilder private var sections: some View {
        if showsCurrentTrack, let current = nowPlaying {
            Section(DulcetStrings.nowPlaying) {
                HStack(spacing: DulcetSpacing.sm) {
                    DulcetArtworkView(artwork: current.current.artwork, size: 48)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(current.current.title).font(.headline).lineLimit(2)
                        Text(DulcetStrings.artistNames(current.current.artistNames))
                            .font(.subheadline)
                            .dulcetForeground(.primaryTextOnWindow)
                            .lineLimit(2)
                    }
                    Spacer(minLength: 0)
                    Image(systemName: current.isPlaying ? "waveform" : "play.fill")
                        .accessibilityHidden(true)
                }
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.isSelected)
                .accessibilityIdentifier("dulcet.upNext.current")
                .listRowBackground(Color.clear)
                .dulcetQueueRowInsets()
            }
        }
        upcomingSection
            .listRowBackground(Color.clear)
            .dulcetQueueRowInsets()
        if let autoplay, autoplay.isOn {
            autoplaySection(autoplay)
                .listRowBackground(Color.clear)
                .dulcetQueueRowInsets()
        }
#if !os(tvOS)
        historySection
            .listRowBackground(Color.clear)
            .dulcetQueueRowInsets()
#endif
    }

    private func autoplaySection(_ toggle: DulcetAutoplayToggle) -> DulcetAutoplaySection {
        var section = DulcetAutoplaySection(nowPlaying: nowPlaying, toggle: toggle, onEdit: onEdit)
#if os(macOS)
        section.chosen = chosen
#endif
        return section
    }

#if !os(tvOS)
    private var historySection: DulcetQueueHistorySection {
        var section = DulcetQueueHistorySection(nowPlaying: nowPlaying, onEdit: onEdit)
#if os(macOS)
        section.chosen = chosen
#endif
        return section
    }
#endif

#if os(iOS)
    /// The held row, where the finger holds it: its place when lifted, moved by the finger's
    /// travel. It draws only; the drag belongs to the list (``DulcetQueueCarryRecognizer``).
    @ViewBuilder
    private var liftedRow: some View {
        if let entry = lift.entry {
            DulcetPlayerQueueRow(
                track: entry.track,
                sourceDisplayName: nowPlaying?.sourceDisplayName,
                accessibilityLayout: false,
                isEditing: false,
                activationIdentifier: "dulcet.upNext.lifted",
                moreIdentifier: "dulcet.upNext.lifted.more",
                onActivate: {},
                menuActions: { EmptyView() },
                editingActions: { EmptyView() },
                reorderHandle: AnyView(
                    Image(systemName: "line.3.horizontal")
                        .font(.body.weight(.medium))
                        .dulcetForeground(.primaryTextOnWindow)
                        .frame(minWidth: DulcetMetrics.minimumTouchTarget, minHeight: DulcetMetrics.minimumTouchTarget)
                )
            )
            .frame(width: lift.origin.width, height: lift.origin.height)
            .background {
                RoundedRectangle(cornerRadius: DulcetMetrics.liftedRowCornerRadius, style: .continuous)
                    .fill(.regularMaterial)
                    .shadow(color: .black.opacity(0.25), radius: 12, y: 4)
                    .padding(.horizontal, -Self.rowInset / 2)
                    .opacity(lift.settles ? 0 : 1)
            }
            .scaleEffect(lift.settles ? 1 : 1.03)
            .offset(x: lift.origin.minX - listFrame.minX,
                    y: lift.origin.minY - listFrame.minY + lift.translation)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
#endif

    private var upcomingSection: DulcetUpNextSection {
        var section = DulcetUpNextSection(nowPlaying: nowPlaying, onEdit: onEdit, autoplay: autoplay)
#if os(iOS)
        section.showsHeader = showsCurrentTrack
        section.lift = lift
        section.currentNowPlaying = currentNowPlaying
#endif
#if os(macOS)
        section.chosen = chosen
#endif
        // AutoPlay's rows answer an empty queue; with none, a list holding only Previously Played
        // or the current track still says so (OBSERVED on iPhone and iPad: a bare header).
        section.showsEmptyState = autoplay?.isOn != true || DulcetUpNextModel(nowPlaying: nowPlaying).autoplay.isEmpty
        return section
    }
}

#if !os(tvOS)
/// Previously Played, under Up Next: the queue's entries BEFORE the current one, nearest first.
/// It is positional, not a listening log -- an entry the queue passed without playing it (a jump
/// over it, or an automatic skip past a track that could not play, spec §12.12) is listed like
/// any other, unmarked, and repeat-all wrapping to the first entry empties it. Collapsed until
/// asked for, so a long album played to its middle does not push Up Next off the screen; a row
/// plays that entry again. Nothing when the current entry is the first.
struct DulcetQueueHistorySection: View {
    private let model: DulcetUpNextModel
    private let onEdit: (DulcetQueueEditIntent) -> Void
#if os(macOS)
    var chosen = DulcetMacQueueChoice()
#endif
    @State private var expanded = false
#if os(macOS)
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#else
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(DulcetQueueMark.self) private var mark: DulcetQueueMark?
#endif

    init(nowPlaying: DulcetNowPlaying?, onEdit: @escaping (DulcetQueueEditIntent) -> Void) {
        model = DulcetUpNextModel(nowPlaying: nowPlaying)
        self.onEdit = onEdit
    }

#if os(iOS)
    private func playAgain(_ entry: DulcetQueueEntry, offset: Int) {
        DulcetUIProofMarkers.record("history-jump:\(offset)")
        onEdit(model.jumpIntent(to: entry))
    }
#endif

    var body: some View {
        if !model.recentHistory.isEmpty {
            Section {
                // A disclosure group, so VoiceOver reads it as expanded or collapsed.
                DisclosureGroup(isExpanded: $expanded) {
                    ForEach(Array(model.recentHistory.enumerated()), id: \.element.id) { offset, entry in
#if os(macOS)
                        DulcetPlayerQueueRow(
                            track: entry.track,
                            sourceDisplayName: model.sourceDisplayName,
                            accessibilityLayout: dynamicTypeSize.isAccessibilitySize,
                            isEditing: false,
                            activationIdentifier: "dulcet.history.row.\(offset)",
                            moreIdentifier: "dulcet.history.more.\(offset)",
                            onActivate: { onEdit(model.jumpIntent(to: entry)) },
                            menuActions: { DulcetMacQueueMenu(entries: [entry], removes: false, onEdit: onEdit) },
                            editingActions: { EmptyView() }
                        )
                        .standing(on: chosen.surface(of: entry.id))
#else
                        HStack(spacing: DulcetSpacing.sm) {
                            Button { mark?.tap(entry.id) } label: {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(entry.track.title)
                                        .lineLimit(1)
                                    Text(DulcetStrings.artistNames(entry.track.artistNames))
                                        .font(.caption)
                                        .dulcetForeground(.primaryTextOnWindow)
                                        .lineLimit(1)
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityHint(DulcetQueueStrings.playAgain)
                            .accessibilityAction { playAgain(entry, offset: offset) }
                            .accessibilityIdentifier("dulcet.history.row.\(offset)")
                            if mark?.isOn(entry.id) == true {
                                DulcetQueuePlayButton(title: entry.track.title, identifier: "dulcet.history.row.\(offset).play") {
                                    mark?.clear()
                                    playAgain(entry, offset: offset)
                                }
                            }
                        }
                        // As high with its play button as without.
                        .frame(minHeight: DulcetMetrics.minimumTouchTarget)
                        .dulcetQueueMarkSurface(mark?.isOn(entry.id) == true)
                        .dulcetHoverEffect()
                        .contextMenu {
                            DulcetTrackMenuItems(
                                track: entry.track.replacingDownloadState(store.downloadState(for: entry.track)),
                                onPlay: { onEdit(model.jumpIntent(to: entry)) }, queueAddition: nil, offersAlbum: true,
                                publishedRating: nil, onDownload: store.downloadAction(for: entry.track), onNavigate: {}
                            )
                        }
                        .dulcetSongShareHost()
#endif
                    }
                } label: {
                    Text(DulcetQueueStrings.previouslyPlayed)
                        .font(.headline)
                        .accessibilityIdentifier("dulcet.history.toggle")
                }
            }
        }
    }
}
#endif

extension View {
    /// Says so, briefly and to VoiceOver, when the playback controller refuses a queue edit, and
    /// when the queue skips past a track it could not play (spec §12.12): a row that would not
    /// move, a track that would not queue, or music that jumped a track otherwise looks like
    /// something that silently happened -- or silently did not.
    ///
    /// `isActive` false leaves it to another surface on top -- the shell under a presented player
    /// -- so one notice is shown and announced once, where the person is looking.
    ///
    /// Where the notice is drawn is not decided here. It goes at the bottom of the page the
    /// person is looking at, centred, above the now-playing bar and the tab bar, never over a
    /// navigation control: so it is handed down to the page, whose now-playing bar placement
    /// draws it (``DulcetNowPlayingBarPlacement``). A surface with no such page under it -- the
    /// player, and tvOS -- passes `drawsNotices` and draws them along its own bottom edge.
    func dulcetPlaybackFeedback(
        store: DulcetPresentationStore,
        isActive: Bool = true,
        drawsNotices: Bool = false
    ) -> some View {
        modifier(DulcetPlaybackFeedback(store: store, isActive: isActive, drawsNotices: drawsNotices))
    }
}

/// The playback feedback's notices on screen now, handed down to the page that draws them.
struct DulcetPlaybackNotices: Equatable {
    var refusal: String?
    var skipMessage: String?
    /// Play Next or Add to Queue took (the brief confirmation).
    var confirmation: DulcetQueueEditConfirmation?
}

private struct DulcetPlaybackNoticesKey: EnvironmentKey {
    static let defaultValue = DulcetPlaybackNotices()
}

extension EnvironmentValues {
    var dulcetPlaybackNotices: DulcetPlaybackNotices {
        get { self[DulcetPlaybackNoticesKey.self] }
        set { self[DulcetPlaybackNoticesKey.self] = newValue }
    }
}

private struct DulcetPlaybackFeedback: ViewModifier {
    let store: DulcetPresentationStore
    let isActive: Bool
    let drawsNotices: Bool
    @State private var refusal: String?
    @State private var refusalHideTask: Task<Void, Never>?
    @State private var skipMessage: String?
    @State private var skipHideTask: Task<Void, Never>?
    @State private var confirmation: DulcetQueueEditConfirmation?
    @State private var confirmationHideTask: Task<Void, Never>?

    func body(content: Content) -> some View {
        let notices = DulcetPlaybackNotices(
            refusal: refusal,
            skipMessage: skipMessage,
            confirmation: confirmation
        )
        content
            // Drawn here, nothing beneath draws them again.
            .environment(\.dulcetPlaybackNotices, drawsNotices ? DulcetPlaybackNotices() : notices)
            .overlay(alignment: .bottom) {
                if drawsNotices {
                    DulcetPlaybackNoticeRegion {
                        DulcetPlaybackNoticeStack(notices: notices)
                    }
                }
            }
            .onChange(of: store.snapshot.refusedQueueEdits) { previous, current in
                guard isActive, current > previous else { return }
                let words = store.refusedEditWords
                AccessibilityNotification.Announcement(words).post()
                withAnimation(.easeInOut(duration: 0.2)) { refusal = words }
                refusalHideTask?.cancel()
                refusalHideTask = Task { @MainActor in
                    try? await Task.sleep(for: .seconds(3))
                    guard !Task.isCancelled else { return }
                    withAnimation(.easeInOut(duration: 0.2)) { refusal = nil }
                }
            }
            .onChange(of: store.snapshot.queueEditConfirmation) { previous, current in
                guard isActive, let current, current.sequence != previous?.sequence else { return }
                DulcetUIProofMarkers.record("queue-confirmed:\(current.sequence)")
                AccessibilityNotification.Announcement(current.message).post()
                withAnimation(.easeInOut(duration: 0.2)) { confirmation = current }
                confirmationHideTask?.cancel()
                confirmationHideTask = Task { @MainActor in
                    try? await Task.sleep(for: .seconds(2))
                    guard !Task.isCancelled else { return }
                    withAnimation(.easeInOut(duration: 0.2)) { confirmation = nil }
                }
            }
            .onChange(of: store.snapshot.playbackSkipNotice) { previous, current in
                guard let current else {
                    // Withdrawn -- the account disconnected, or signed out: the track it named
                    // belongs to a queue that is gone.
                    skipHideTask?.cancel()
                    withAnimation(.easeInOut(duration: 0.2)) { skipMessage = nil }
                    return
                }
                guard isActive, current.sequence != previous?.sequence else { return }
                DulcetUIProofMarkers.record("skip-notice:\(current.sequence)")
                AccessibilityNotification.Announcement(current.message).post()
                withAnimation(.easeInOut(duration: 0.2)) { skipMessage = current.message }
                skipHideTask?.cancel()
                skipHideTask = Task { @MainActor in
                    try? await Task.sleep(for: .seconds(4))
                    guard !Task.isCancelled else { return }
                    withAnimation(.easeInOut(duration: 0.2)) { skipMessage = nil }
                }
            }
    }
}

/// Where the notices go: along the bottom of the space it is given -- the page's own frame,
/// between its navigation bar and the now-playing bar -- centred, offered at most
/// ``maximumShare`` of that height (spec §12.12 rule 5).
///
/// The offer is what lets a notice choose its shorter sentence rather than grow over the
/// navigation bar: a notice is transient status, and a card covering most of the page for four
/// seconds hides the page it is about. It takes the whole space it is given, draws nothing of its
/// own, and passes taps through.
struct DulcetPlaybackNoticeRegion: Layout {
    /// The most of the page's height a notice is offered.
    static let maximumShare: CGFloat = 1.0 / 3.0

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        proposal.replacingUnspecifiedDimensions()
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let offered = ProposedViewSize(width: bounds.width, height: bounds.height * Self.maximumShare)
        for subview in subviews {
            subview.place(at: CGPoint(x: bounds.midX, y: bounds.maxY), anchor: .bottom, proposal: offered)
        }
    }
}

/// The notices, stacked at the bottom of the surface drawing them, centred, clear of its edges.
/// Taps pass through them to whatever is under.
///
/// The skip notice names the track when that sentence fits the height it is offered, and
/// otherwise says the same without the title (``DulcetStrings/playbackSkippedAfterFailureUntitled``):
/// never truncated, and never grown over navigation. VoiceOver is told the whole sentence
/// either way, in the announcement the notice makes as it appears. The text is capped at
/// ``DynamicTypeSize/accessibility2``, as a transient status line, so the shorter sentence fits
/// on any phone.
struct DulcetPlaybackNoticeStack: View {
    static let largestTextSize = DynamicTypeSize.accessibility2
    static let skipIdentifier = "dulcet.playback.skipped-notice"
    static let confirmationIdentifier = "dulcet.queue.edit-confirmed"
    let notices: DulcetPlaybackNotices

    var body: some View {
        VStack(spacing: DulcetSpacing.xs) {
            if let refusal = notices.refusal {
                DulcetPlaybackNotice(text: refusal, systemImage: "exclamationmark.circle")
                    .accessibilityIdentifier("dulcet.queue.edit-refused")
            }
            if let confirmation = notices.confirmation {
                DulcetPlaybackNotice(
                    text: confirmation.message,
                    systemImage: confirmation.placement == .playNext ? "text.line.first.and.arrowtriangle.forward" : "text.append"
                )
                .accessibilityIdentifier(Self.confirmationIdentifier)
            }
            if let skipMessage = notices.skipMessage {
                ViewThatFits(in: .vertical) {
                    DulcetPlaybackNotice(text: skipMessage, systemImage: "forward.end")
                        .accessibilityIdentifier(Self.skipIdentifier)
                    DulcetPlaybackNotice(
                        text: DulcetStrings.playbackSkippedAfterFailureUntitled,
                        systemImage: "forward.end"
                    )
                    .accessibilityIdentifier(Self.skipIdentifier)
                }
            }
        }
        .dynamicTypeSize(...Self.largestTextSize)
        // Never edge to edge: a notice that wraps stays a card, clear of the screen's sides.
        .padding(.horizontal, DulcetSpacing.lg)
        .padding(.bottom, DulcetSpacing.sm)
        .frame(maxWidth: .infinity, alignment: .bottom)
        .allowsHitTesting(false)
    }
}

/// One notice: its sentence on the regular material, the pair its colour was measured against
/// (`primaryTextOnRegularMaterial`).
///
/// The material always contains the text, at every Dynamic Type size and however many lines a
/// long title wraps to. The background is a rounded rectangle, not a capsule, whose corner
/// radius would grow with a wrapped notice's height; and its continuous corners bend away from
/// the straight edge over ``cornerExtent`` × the radius along each side, so a horizontal padding
/// at least that wide keeps every line clear of every corner. The text is never truncated.
struct DulcetPlaybackNotice: View {
    static let cornerRadius: CGFloat = 10
    /// How far along each edge a continuous corner curves, per point of radius.
    static let cornerExtent: CGFloat = 1.528665
    static let horizontalPadding: CGFloat = DulcetSpacing.md
    let text: String
    let systemImage: String

    var body: some View {
        Label(text, systemImage: systemImage)
            .font(.callout.weight(.semibold))
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, Self.horizontalPadding)
            .padding(.vertical, DulcetSpacing.xs)
            .background(
                .regularMaterial,
                in: RoundedRectangle(cornerRadius: Self.cornerRadius, style: .continuous)
            )
            .dulcetForeground(.primaryTextOnRegularMaterial)
            // One element that reads as the sentence. The symbol is decoration, and its own
            // label ("Go To End" for the skip) would otherwise be read first.
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(text)
            .transition(.opacity)
    }
}
