#if os(tvOS)
import SwiftUI
import UIKit

/// A button that is the whole screen: nothing shows that it has the focus.
struct DulcetCalmRemoteStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { configuration.label }
}

/// Apple TV's one action control, for every button a page offers beside its content: a quiet glass
/// shape at rest, white with dark words under focus, lifted a little. A single treatment, so a
/// page's Play, Shuffle, heart and More read as one row.
struct DulcetTVActionButtonStyle: ButtonStyle {
    enum Shape { case capsule, circle }
    static let height: CGFloat = 66
    var shape: Shape = .capsule
    /// The height of a capsule, the diameter of a circle.
    var side: CGFloat = DulcetTVActionButtonStyle.height
    /// A transport keeps its glyphs bare at rest, as the system's player does.
    var hasRestingPlate = true

    func makeBody(configuration: Configuration) -> some View {
        ActionBody(configuration: configuration, shape: shape, side: side, hasRestingPlate: hasRestingPlate)
    }

    private struct ActionBody: View {
        let configuration: Configuration
        let shape: Shape
        let side: CGFloat
        let hasRestingPlate: Bool
        @Environment(\.isFocused) private var isFocused
        @Environment(\.isEnabled) private var isEnabled
        @Environment(\.colorScheme) private var pageScheme

        var body: some View {
            sized
                .font(.callout.weight(.semibold))
                .lineLimit(1)
                // Dark words on the white capsule when focused; the page's own at rest.
                .environment(\.colorScheme, isFocused ? .light : pageScheme)
                .background(isFocused ? Color.white : Color.primary.opacity(hasRestingPlate ? 0.14 : 0), in: Capsule())
                .contentShape(Capsule())
                .scaleEffect(isFocused ? 1.06 : 1)
                .shadow(color: .black.opacity(isFocused ? 0.45 : 0), radius: isFocused ? 14 : 0, y: isFocused ? 8 : 0)
                .opacity(isEnabled ? 1 : 0.45)
                .modifier(DulcetTVPressLook(isPressed: configuration.isPressed))
                .animation(.easeOut(duration: 0.16), value: isFocused)
        }

        @ViewBuilder private var sized: some View {
            switch shape {
            case .capsule:
                configuration.label
                    .padding(.horizontal, DulcetSpacing.md)
                    .frame(height: side)
            case .circle:
                configuration.label
                    .frame(width: side, height: side)
            }
        }
    }
}

enum DulcetTVDetailMetrics {
    /// As large as leaves room under it for a title of three lines, its credit and the buttons.
    static let artworkSize: CGFloat = 480
    static let leadingColumnWidth: CGFloat = 560
    static let columnGap: CGFloat = DulcetSpacing.xl
    /// An artist's page: down to the buttons, over the songs. Without a photo the songs come sooner.
    static let heroHeight: CGFloat = 480
    static let plainHeroHeight: CGFloat = 240
    static let heroPhotoWidth: CGFloat = 1240
    static let heroPhotoHeight: CGFloat = 820
    static let heroPhotoCutFromTop: CGFloat = 0.25
    /// From the page's first line up to the screen's edge, and from its margin out to the side.
    static let heroPhotoRise: CGFloat = 160
    static let heroPhotoOverhang: CGFloat = 116
    /// Room inside the scrolling column for a lifted row's plate and a lifted tile.
    static let liftRoom: CGFloat = 36
}

/// Album, artist, playlist and genre on Apple TV: who or what it is and its actions held still on
/// the left, the content scrolling on the right. One scroll view on the page, so the section bar
/// follows only it.
struct DulcetTVDetailColumns<Header: View, Content: View>: View {
    @Environment(\.colorScheme) private var colorScheme
    let title: String
    /// The cover whose colours the page stands on.
    var ground: DulcetArtwork? = nil
    var leadingColumnWidth: CGFloat = DulcetTVDetailMetrics.leadingColumnWidth
    @ViewBuilder let header: () -> Header
    /// Handed the width its content shares.
    @ViewBuilder let content: (CGFloat) -> Content

    var body: some View {
        GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let contentWidth = max(0, geometry.size.width - inset * 2
                - leadingColumnWidth - DulcetTVDetailMetrics.columnGap)
            HStack(alignment: .top, spacing: DulcetTVDetailMetrics.columnGap - DulcetTVDetailMetrics.liftRoom) {
                header()
                    .frame(width: leadingColumnWidth, alignment: .topLeading)
                    .padding(.top, DulcetSpacing.md)
                    .focusSection()
                ScrollView {
                    VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                        content(contentWidth)
                    }
                    .padding(.horizontal, DulcetTVDetailMetrics.liftRoom)
                    .padding(.vertical, DulcetSpacing.md)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                // So the remote can move between the header's actions and the content at all.
                .focusSection()
            }
            .padding(.leading, inset)
            .padding(.trailing, inset - DulcetTVDetailMetrics.liftRoom)
        }
        .background { DulcetTVArtworkGround(artwork: ground) }
        .dulcetForeground(.primaryTextOnWindow)
        .environment(\.colorScheme, ground == nil ? colorScheme : .dark)
        .dulcetNavigationTitle(title, keepsTVNavigationBar: false)
    }
}

/// A cover's own colours behind its page, as the player has them, and darker: these pages have lists
/// with quiet second lines. The window's colour where there is no cover.
struct DulcetTVArtworkGround: View {
    let artwork: DulcetArtwork?

    var body: some View {
        Group {
            if let artwork {
                DulcetPlayerBackdrop(artwork: artwork).overlay(.black.opacity(0.35))
            } else {
                Color.dulcetWindow
            }
        }
        .ignoresSafeArea()
    }
}

/// The left column's contents: artwork, name, the lines under it, one row of actions.
struct DulcetTVDetailHeader<Artwork: View, Detail: View, Actions: View>: View {
    let title: String
    let titleIdentifier: String
    @ViewBuilder let artwork: () -> Artwork
    @ViewBuilder let detail: () -> Detail
    @ViewBuilder let actions: () -> Actions

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            artwork()
                .shadow(color: .black.opacity(0.35), radius: 30, y: 14)
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(title)
                    .font(.title3.weight(.bold))
                    .lineLimit(3)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier(titleIdentifier)
                detail()
            }
            HStack(spacing: DulcetSpacing.sm) {
                actions()
            }
            .buttonStyle(DulcetTVActionButtonStyle())
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// The row's More: the item's actions, in the row's circular control.
struct DulcetTVDetailMoreMenu<Items: View>: View {
    let identifier: String
    @ViewBuilder let items: () -> Items

    var body: some View {
        Menu { items() } label: { Image(systemName: "ellipsis") }
            .menuStyle(.button)
            .buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
            .accessibilityLabel(DulcetStrings.more)
            .accessibilityIdentifier(identifier)
    }
}

/// Apple TV's one form: a centred column on the window, with room around its rows for focus to lift
/// them, and every heading, row and footnote on one leading edge.
struct DulcetTVFormPage<Content: View>: View {
    static var columnWidth: CGFloat { 1120 }
    @ViewBuilder let content: () -> Content

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                content()
            }
            .frame(width: Self.columnWidth, alignment: .leading)
            .padding(.vertical, DulcetSpacing.md)
            .frame(maxWidth: .infinity)
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
    }
}

/// A heading, its rows and a footnote. Heading and footnote sit on the rows' words.
struct DulcetTVFormSection<Rows: View>: View {
    var title: String?
    var footnote: String?
    @ViewBuilder let rows: () -> Rows

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xs) {
            if let title {
                // Quieter than the rows it heads, and the footnote quieter still.
                Text(title)
                    .font(.subheadline.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .padding(.horizontal, DulcetTVFocusedRowButtonStyle.plateInset)
                    .accessibilityAddTraits(.isHeader)
            }
            rows()
                .buttonStyle(DulcetTVFocusedRowButtonStyle(placement: .form))
            if let footnote {
                Text(footnote)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(nil)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, DulcetTVFocusedRowButtonStyle.plateInset)
            }
        }
    }
}

/// A form row's label: its name, what is chosen, and where pressing it goes.
struct DulcetTVFormRowLabel: View {
    enum Trailing { case none, disclosure, checkmark }
    let title: String
    var systemImage: String?
    var value: String?
    var trailing: Trailing = .none

    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            if let systemImage {
                Image(systemName: systemImage)
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityHidden(true)
            }
            Text(title)
                .dulcetForeground(.primaryTextOnWindow)
                .lineLimit(2)
            Spacer(minLength: DulcetSpacing.sm)
            if let value {
                Text(value)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(1)
            }
            switch trailing {
            case .none: EmptyView()
            case .disclosure:
                Image(systemName: "chevron.forward")
                    .font(.caption.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityHidden(true)
            case .checkmark:
                Image(systemName: "checkmark")
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityHidden(true)
            }
        }
        .font(.callout)
        .frame(minHeight: 72)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
    }
}

extension View {
    /// A resting plate for a text field, which the system draws nearly invisible until it is
    /// focused. Under focus the system's own bright capsule takes over.
    func dulcetTVFieldPlate() -> some View {
        modifier(DulcetTVFieldPlate())
    }

    /// The same plate for fields that already track focus to style their prompt.
    func dulcetTVFieldPlate(isFocused: Bool) -> some View {
        background(Color.white.opacity(isFocused ? 0 : 0.14), in: Capsule())
    }
}

private struct DulcetTVFieldPlate: ViewModifier {
    @FocusState private var focused: Bool

    func body(content: Content) -> some View {
        content
            .focused($focused)
            .dulcetTVFieldPlate(isFocused: focused)
    }
}

/// A form's text field, under a label of its own: one size for typed words, and one height empty
/// or filled. The system draws a field's title as a placeholder half the size of typed text, so the
/// label says what the field is and the empty field stays empty.
struct DulcetTVTextField: View {
    let label: String
    @Binding var text: String

    var body: some View {
        TextField(String(), text: $text)
            .font(.callout)
            .frame(height: 72)
            .dulcetTVFieldPlate()
            .accessibilityLabel(label)
    }
}

/// Reports whether a page's scroll view has left its top.
struct DulcetTVScrolledAwayReader: ViewModifier {
    @Binding var scrolled: Bool

    func body(content: Content) -> some View {
        if #available(tvOS 18.0, *) {
            content.onScrollGeometryChange(for: Bool.self) { geometry in
                geometry.contentOffset.y + geometry.contentInsets.top > 12
            } action: { _, isScrolled in
                scrolled = isScrolled
            }
        } else {
            content
        }
    }
}

/// A page's status stands above it, under the bar. Further down the page it stands aside: over the covers it cut a
/// band out of them.
struct DulcetTVPageStatus<Status: View>: ViewModifier {
    let status: Status
    @State private var scrolled = false

    func body(content: Content) -> some View {
        content
            .modifier(DulcetTVScrolledAwayReader(scrolled: $scrolled))
            .safeAreaInset(edge: .top, spacing: 0) {
                status
                    .opacity(scrolled ? 0 : 1)
                    .disabled(scrolled)
                    .animation(.easeOut(duration: 0.16), value: scrolled)
            }
    }
}

/// Register a stationary, mounted scroll view at the page's real controller ancestry.
/// A TabView background can sit outside its selected controller; registering only on
/// its navigation controller also leaves a pushed Form's own scroll view authoritative.
/// UIKit keeps the native tab bar and remote navigation, without following that Form.
struct DulcetTVStationaryTabBar: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> Controller { Controller() }
    func updateUIViewController(_ controller: Controller, context: Context) {
        controller.installTracking()
    }

    final class Controller: UIViewController {
        private let stationary = UIScrollView()
        private struct Tracking {
            weak var controller: UIViewController?
            var original: UIScrollView?
        }
        private var originals: [Tracking] = []
        private var tracedAncestry: String?

        override func loadView() {
            stationary.isUserInteractionEnabled = false
            stationary.contentInsetAdjustmentBehavior = .never
            view = stationary
        }
        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            installTracking()
        }
        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            installTracking()
        }
        override func viewDidDisappear(_ animated: Bool) {
            super.viewDidDisappear(animated)
            restoreTracking()
        }
        override func didMove(toParent parent: UIViewController?) {
            super.didMove(toParent: parent)
            if parent == nil { restoreTracking() }
        }

        func installTracking() {
            guard isViewLoaded, view.window != nil else { return }
            var owner = parent
            var ancestry: [String] = []
            while let controller = owner, !(controller is UITabBarController) {
                ancestry.append(String(describing: type(of: controller)))
                if !originals.contains(where: { $0.controller === controller }) {
                    originals.append(Tracking(controller: controller, original: controller.contentScrollView(for: .top)))
                }
                if controller.contentScrollView(for: .top) !== stationary {
                    controller.setContentScrollView(stationary, for: .top)
                }
                owner = controller.parent
            }
#if DEBUG
            let signature = ancestry.joined(separator: "/")
            if !signature.isEmpty, signature != tracedAncestry {
                tracedAncestry = signature
                DulcetNativeTrace.arrival("stationaryTabBar mounted=\(view.window != nil) ancestry=\(signature) tabOwner=\(owner != nil)")
            }
#endif
        }

        private func restoreTracking() {
            for tracked in originals.reversed() {
                if let controller = tracked.controller,
                   controller.contentScrollView(for: .top) === stationary {
                    controller.setContentScrollView(tracked.original, for: .top)
                }
            }
            originals.removeAll()
            tracedAncestry = nil
        }
    }
}

#endif
