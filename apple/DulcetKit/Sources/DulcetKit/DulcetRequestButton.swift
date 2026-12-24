#if os(iOS) || os(macOS)
import SwiftUI

/// Asks for music the server doesn't have, and then shows what became of it. Its arrow goes down to a line,
/// where the round arrow means a download to this device; the line turns into dots while the music is on its way.
struct DulcetRequestButton: View {
    let item: DulcetDiscoverItem
    let model: DulcetDiscoverModel
    /// Where it was asked for; Search when nothing else is named.
    var source: DulcetWishSource? = nil
    var identifiers: (ask: String, asked: String)? = nil
    /// Tapped here just now, so the arrow drops. A row that comes on screen already asked for stands still.
    @State private var isNew = false

    var body: some View {
        if let row = model.row(for: item) {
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
                Group {
                    switch row.wish?.state {
                    case "unavailable": Image(systemName: "xmark").dulcetForeground(.secondaryTextOnWindow)
                    case "fulfilled": Image(systemName: "checkmark").dulcetForeground(.accentIconOnWindow)
                    default: DulcetRequestCapsule(isAsked: true, drops: isNew)
                    }
                }
                .dulcetRequestTarget()
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .buttonStyle(.plain)
            .fixedSize()
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(state, item.title))
            .accessibilityIdentifier(identifiers?.asked ?? "dulcet.request.\(item.id)")
        } else if DulcetDiscoverItemPresentation(item: item).canWish, model.publication?.access.canAddWish == true {
            Button {
                DulcetHaptic.library.play()
                isNew = true
                model.add(item, source: source ?? .init(type: "search", id: item.id))
            } label: {
                DulcetRequestCapsule(isAsked: false, drops: false).dulcetRequestTarget()
            }
            .buttonStyle(.plain)
            .fixedSize()
#if os(macOS)
            .help(DulcetStrings.discoverAddWish)
#endif
            .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.discoverAddWish, item.title))
            .accessibilityIdentifier(identifiers?.ask ?? "dulcet.request.\(item.id)")
        }
    }
}

private extension View {
    func dulcetRequestTarget() -> some View {
        frame(minWidth: DulcetRequestCapsule.width, minHeight: DulcetMetrics.minimumTouchTarget).contentShape(Rectangle())
    }
}

private struct DulcetRequestCapsule: View {
#if os(macOS)
    static let width: CGFloat = 36 // design-token: allow the mark's own drawing
#else
    static let width: CGFloat = 48 // design-token: allow the mark's own drawing
#endif
    let isAsked: Bool
    let drops: Bool
    @ScaledMetric(relativeTo: .subheadline) private var scaledWidth = Self.width

    var body: some View {
        let height = scaledWidth * 2 / 3
        DulcetRequestMark(isAsked: isAsked, drops: drops)
            .frame(width: height * 0.58 * DulcetRequestMark.box.width / DulcetRequestMark.box.height, height: height * 0.58)
            .dulcetForeground(isAsked ? .requestedIconOnFill : .requestIconOnFill)
            .frame(width: scaledWidth, height: height)
            .background(isAsked ? Color.dulcetRequestedFill : Color.dulcetRequest, in: .capsule)
            .background(Color.dulcetWindow, in: .capsule) // It also stands on covers.
    }
}

/// The arrow and what is under it: a line to ask, three dots once asked.
private struct DulcetRequestMark: View {
    static let box = CGSize(width: 22, height: 24)
    let isAsked: Bool
    let drops: Bool
    @State private var hasLanded = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var isWaiting: Bool { drops && !reduceMotion && !hasLanded }

    var body: some View {
        GeometryReader { area in
            let scale = area.size.height / Self.box.height
            let stroke = StrokeStyle(lineWidth: 2.6 * scale, lineCap: .round, lineJoin: .round)
            ZStack(alignment: .topLeading) {
                Path { path in
                    path.move(to: .init(x: 11, y: 2.6)); path.addLine(to: .init(x: 11, y: 15))
                    path.move(to: .init(x: 5.5, y: 9.7)); path.addLine(to: .init(x: 11, y: 15.2)); path.addLine(to: .init(x: 16.5, y: 9.7))
                }
                .applying(.init(scaleX: scale, y: scale))
                .stroke(style: stroke)
                .offset(y: isWaiting ? -7 * scale : 0)
                .animation(.spring(duration: 0.42, bounce: 0.5), value: hasLanded)
                if isAsked {
                    ForEach(0..<3, id: \.self) { dot in
                        Path(ellipseIn: .init(x: 2.7 + 6.6 * CGFloat(dot), y: 19.3, width: 3.4, height: 3.4))
                            .applying(.init(scaleX: scale, y: scale))
                            .opacity(isWaiting ? 0 : 1)
                            .animation(.easeOut(duration: 0.3).delay(0.12 * Double(dot + 1)), value: hasLanded)
                    }
                } else {
                    Path { path in path.move(to: .init(x: 4, y: 21)); path.addLine(to: .init(x: 18, y: 21)) }
                        .applying(.init(scaleX: scale, y: scale))
                        .stroke(style: stroke)
                }
            }
        }
        .accessibilityHidden(true)
        .onAppear { hasLanded = true }
    }
}
#endif
