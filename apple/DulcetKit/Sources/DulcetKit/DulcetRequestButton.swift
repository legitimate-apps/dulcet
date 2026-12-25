import SwiftUI

/// Asks for music the server doesn't have, and then shows what became of it. Its arrow goes down to a line,
/// where the round arrow means a download to this device; the line turns into dots while the music is on its way.
struct DulcetRequestButton: View {
    let item: DulcetDiscoverItem
    let model: DulcetDiscoverModel
    /// Where it was asked for; Search when nothing else is named.
    var source: DulcetWishSource? = nil
    var identifiers: (ask: String, asked: String)? = nil
    var size = DulcetRequestSize.row
    /// Tapped here just now, so the arrow drops. A row that comes on screen already asked for stands still.
    @State private var isNew = false

#if os(tvOS)
    @State private var isAskedAbout = false

    /// One button before and after: a menu in its place would lose the remote's focus.
    var body: some View {
        let row = model.row(for: item).flatMap { $0.isRefused ? nil : $0 }
        if row != nil || (DulcetDiscoverItemPresentation(item: item).canWish && model.publication?.access.canAddWish == true) {
            let state = row.map { DulcetWishlistRowPresentation(row: $0).stateTitle } ?? DulcetStrings.discoverAddWish
            Button {
                if row != nil { isAskedAbout = true } else {
                    isNew = true
                    model.add(item, source: source ?? .init(type: "search", id: item.id))
                }
            } label: {
                Group {
                    if let row { mark(row) } else { DulcetRequestCapsule(isAsked: false, drops: false, size: size) }
                }
                .dulcetRequestTarget(size)
            }
            .dulcetRequestButtonStyle()
            .fixedSize()
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(state, item.title))
            .accessibilityIdentifier((row == nil ? identifiers?.ask : identifiers?.asked) ?? "dulcet.request.\(item.id)")
            .confirmationDialog(state, isPresented: $isAskedAbout, titleVisibility: .visible) {
                if let row, model.publication?.access.canRemoveWish == true {
                    Button(DulcetStrings.discoverRemoveWish, role: .destructive) {
                        isNew = false
                        model.remove(row.key)
                    }
                }
                Button(DulcetStrings.close, role: .cancel) {}
            }
            .tint(nil) // The player's white would leave the focused answer without its words.
        }
    }
#else
    var body: some View {
        if let row = model.row(for: item), !row.isRefused {
            let state = DulcetWishlistRowPresentation(row: row).stateTitle
            Menu {
                Section(state) {
                    Button(DulcetStrings.discoverRemoveWish, systemImage: "xmark", role: .destructive) {
                        isNew = false
                        model.remove(row.key)
                    }
                    .disabled(model.publication?.access.canRemoveWish != true)
                }
            } label: {
                mark(row).dulcetRequestTarget(size)
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .dulcetRequestButtonStyle()
            .fixedSize()
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(state, item.title))
            .accessibilityIdentifier(identifiers?.asked ?? "dulcet.request.\(item.id)")
        } else if DulcetDiscoverItemPresentation(item: item).canWish, model.publication?.access.canAddWish == true {
            Button {
                DulcetHaptic.library.play()
                isNew = true
                model.add(item, source: source ?? .init(type: "search", id: item.id))
            } label: {
                DulcetRequestCapsule(isAsked: false, drops: false, size: size).dulcetRequestTarget(size)
            }
            .dulcetRequestButtonStyle()
            .fixedSize()
#if os(macOS)
            .help(DulcetStrings.discoverAddWish)
#endif
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.discoverAddWish, item.title))
            .accessibilityIdentifier(identifiers?.ask ?? "dulcet.request.\(item.id)")
        }
    }
#endif

    @ViewBuilder private func mark(_ row: DulcetWishRow) -> some View {
        switch row.wish?.state {
        case "unavailable": Image(systemName: "xmark").dulcetForeground(.secondaryTextOnWindow).dulcetRequestPlate(size)
        case "fulfilled": Image(systemName: "checkmark").dulcetForeground(.accentIconOnWindow).dulcetRequestPlate(size)
        default: DulcetRequestCapsule(isAsked: true, drops: isNew, size: size)
        }
    }
}

/// Beside a title in a list, or alone in an album page's header, where Play would be.
enum DulcetRequestSize {
    case row, page
    var width: CGFloat {
#if os(macOS)
        self == .page ? 48 : 36
#elseif os(tvOS)
        96 // As high as the round buttons beside it.
#else
        self == .page ? 75 : 48 // As high as Play beside it.
#endif
    }
}

private extension View {
    /// On a television a mark without a capsule of its own needs something for the focus to stand on.
    @ViewBuilder func dulcetRequestPlate(_ size: DulcetRequestSize) -> some View {
#if os(tvOS)
        modifier(DulcetTVRequestPlate(size: size))
#else
        self
#endif
    }

    @ViewBuilder func dulcetRequestButtonStyle() -> some View {
#if os(tvOS)
        buttonStyle(DulcetTVRequestButtonStyle())
#else
        buttonStyle(.plain)
#endif
    }

    func dulcetRequestTarget(_ size: DulcetRequestSize) -> some View {
        frame(minWidth: size.width, minHeight: DulcetMetrics.minimumTouchTarget).contentShape(Rectangle())
    }
}

#if os(tvOS)
/// Lifts as little as the round buttons beside it, so that it touches none of them; what stands in it
/// turns white, as they do (``DulcetTVActionButtonStyle``).
private struct DulcetTVRequestButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { Lifted(configuration: configuration) }

    private struct Lifted: View {
        let configuration: Configuration
        @Environment(\.isFocused) private var isFocused
        @Environment(\.colorScheme) private var pageScheme

        var body: some View {
            configuration.label
                .environment(\.colorScheme, isFocused ? .light : pageScheme)
                .scaleEffect(isFocused ? 1.06 : 1)
                .shadow(color: .black.opacity(isFocused ? 0.45 : 0), radius: isFocused ? 14 : 0, y: isFocused ? 8 : 0)
                .opacity(configuration.isPressed ? 0.7 : 1)
                .animation(.easeOut(duration: 0.16), value: isFocused)
        }
    }
}

private struct DulcetTVRequestPlate: ViewModifier {
    let size: DulcetRequestSize
    @Environment(\.isFocused) private var isFocused

    func body(content: Content) -> some View {
        content.frame(width: size.width, height: size.width * 2 / 3)
            .background(isFocused ? Color.white : Color.primary.opacity(0.14), in: .capsule)
    }
}
#endif

struct DulcetRequestCapsule: View {
#if os(tvOS)
    @Environment(\.isFocused) private var isFocused
#else
    private let isFocused = false
#endif
    let isAsked: Bool
    let drops: Bool
    private let size: DulcetRequestSize
    @ScaledMetric private var scaledWidth: CGFloat

    init(isAsked: Bool, drops: Bool, size: DulcetRequestSize) {
        self.isAsked = isAsked; self.drops = drops; self.size = size
        _scaledWidth = ScaledMetric(wrappedValue: size.width, relativeTo: .subheadline)
    }

    var body: some View {
        // It grows with the text only so far: at the largest sizes the words beside it need the room.
        let width = min(scaledWidth, size.width * 1.25)
        let height = width * 2 / 3
        DulcetRequestMark(isAsked: isAsked, drops: drops)
            .frame(width: height * 0.58 * DulcetRequestMark.box.width / DulcetRequestMark.box.height, height: height * 0.58)
            .dulcetForeground(isAsked || isFocused ? .requestedIconOnFill : .requestIconOnFill)
            .frame(width: width, height: height)
            .background(isFocused ? .white : isAsked ? Color.dulcetRequestedFill : Color.dulcetRequest, in: .capsule)
            .background(Color.dulcetWindow, in: .capsule) // It also stands on covers.
    }
}

/// The arrow and what is under it: a line to ask, three dots once asked.
struct DulcetRequestMark: View {
    static let box = CGSize(width: 22, height: 24)
    static let lineWidth: CGFloat = 2.6 // design-token: allow stroke inside the drawn mark, scaled with its box
    static let arrow = Path { path in
        path.move(to: .init(x: 11, y: 2.6)); path.addLine(to: .init(x: 11, y: 15))
        path.move(to: .init(x: 5.5, y: 9.7)); path.addLine(to: .init(x: 11, y: 15.2)); path.addLine(to: .init(x: 16.5, y: 9.7))
    }
    static let line = Path { path in path.move(to: .init(x: 4, y: 21)); path.addLine(to: .init(x: 18, y: 21)) }
    static let dots = (0..<3).map { Path(ellipseIn: .init(x: 2.7 + 6.6 * CGFloat($0), y: 19.3, width: 3.4, height: 3.4)) }
    let isAsked: Bool
    let drops: Bool
    @State private var hasLanded = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var isWaiting: Bool { drops && !reduceMotion && !hasLanded }

    var body: some View {
        GeometryReader { area in
            let scale = area.size.height / Self.box.height
            let stroke = StrokeStyle(lineWidth: Self.lineWidth * scale, lineCap: .round, lineJoin: .round)
            ZStack(alignment: .topLeading) {
                Self.arrow
                .applying(.init(scaleX: scale, y: scale))
                .stroke(style: stroke)
                .offset(y: isWaiting ? -7 * scale : 0)
                .animation(.spring(duration: 0.42, bounce: 0.5), value: hasLanded)
                if isAsked {
                    ForEach(0..<3, id: \.self) { dot in
                        Self.dots[dot]
                            .applying(.init(scaleX: scale, y: scale))
                            .opacity(isWaiting ? 0 : 1)
                            .animation(.easeOut(duration: 0.3).delay(0.12 * Double(dot + 1)), value: hasLanded)
                    }
                } else {
                    Self.line
                        .applying(.init(scaleX: scale, y: scale))
                        .stroke(style: stroke)
                }
            }
        }
        .accessibilityHidden(true)
        .onAppear { hasLanded = true }
    }
}
