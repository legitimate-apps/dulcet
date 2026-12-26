#if os(macOS) || os(iOS) || os(tvOS)
import CoreGraphics
import SwiftUI

/// The numbers behind the iPhone artist page's hero, kept apart from the views so each can be
/// tested without drawing anything.
enum DulcetArtistHeroLayout {
    /// The scroll view's coordinate space. The same name as every other detail page, so the
    /// title's `dulcetDetailTitleMarker` reports in it.
    static let scrollSpace = "dulcet.detail.scroll"

    /// The hero's height, status bar included: as tall as the screen is wide, the shape most
    /// artist photos and every cover has, but never more than 55% of the screen, so a phone in
    /// landscape still shows the page beneath it.
    static func heroHeight(width: CGFloat, screenHeight: CGFloat) -> CGFloat {
        max(260, min(width, screenHeight * 0.55))
    }

#if os(macOS) || os(iOS)
    /// The Mac's and the iPad's picture runs across a wide page: nearly half as tall as that is wide, never so
    /// tall that the page beneath it is out of sight.
    static func wideHeight(width: CGFloat, pageHeight: CGFloat) -> CGFloat {
        max(DulcetMetrics.macArtistBandHeight, min(width * 0.45, pageHeight * 0.6))
    }
#endif

    /// The navigation bar takes the artist's name only once the name on the hero has scrolled
    /// up under the bar. Both edges are measured from the top of the screen, which is where the
    /// hero's scroll view starts.
    static func titleBelongsInBar(nameBottom: CGFloat, barBottom: CGFloat) -> Bool {
        nameBottom < barBottom
    }

    /// The hero's name and buttons are fully drawn until their top comes within `fadeDistance`
    /// of the bar's bottom edge, then fade out linearly, gone as they reach it.
    static let fadeDistance: CGFloat = 56 // design-token: allow scroll threshold, not layout
    static func resolvedHeight(heroHeight: CGFloat, identityHeight: CGFloat, barBottom: CGFloat) -> CGFloat {
        max(heroHeight, identityHeight + barBottom + fadeDistance)
    }
    static func prominentGlyphPair(isEnabled: Bool) -> DulcetRegisteredContrastPair? {
        isEnabled ? .labelOnAccentFill : nil
    }
    static func identityOpacity(identityTop: CGFloat, barBottom: CGFloat) -> Double {
        Double(min(1, max(0, (identityTop - barBottom) / fadeDistance)))
    }

#if os(iOS)
    /// On iPhone and iPad they are gone when the bar takes the name (`titleBelongsInBar`), not before: a page
    /// scrolled in between says whose it is as well.
    static func identityOpacity(nameBottom: CGFloat, barBottom: CGFloat) -> Double {
        Double(min(1, max(0, (nameBottom - barBottom) / DulcetSpacing.xl)))
    }
#endif

    /// How far out of focus the picture is behind the name.
    static let nameGroundBlur: CGFloat = 18 // design-token: allow focus of a picture, not layout

    /// How dark the scrim behind white text has to be over a picture whose brightest part
    /// under the text has relative luminance `luminance` (0-1).
    ///
    /// White text needs 4.5:1, so what is under it may be at most luminance 0.18
    /// ((1 + 0.05) / (0.18 + 0.05) = 4.57). Black at opacity `a` over the picture leaves at
    /// most `(1 - a) * L` in linear light (less once composited in sRGB), so `a = 1 - 0.18 / L`.
    /// A floor keeps a little depth under the name on a dark picture. On a white picture this
    /// comes to 0.82, which still lets the picture show through above the name.
    static func scrimOpacity(luminance: Double) -> Double {
        let required = luminance <= 0.18 ? 0 : 1 - 0.18 / min(1, luminance)
        return max(0.25, required)
    }

    /// Relative luminance of the brightest cell in each band of an 8 x 8 sample of `image`:
    /// `top` over the top two rows (behind the status bar and back button), `bottom` over the
    /// bottom three (behind the name). Nil when the image cannot be drawn.
    static func bandLuminance(_ image: CGImage) -> (top: Double, bottom: Double)? {
        let side = 8
        var pixels = [UInt8](repeating: 0, count: side * side * 4)
        let drawn = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let context = CGContext(
                data: buffer.baseAddress, width: side, height: side,
                bitsPerComponent: 8, bytesPerRow: side * 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            context.interpolationQuality = .medium
            context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
            return true
        }
        guard drawn else { return nil }
        func linear(_ value: Double) -> Double {
            value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        // A bitmap context's first row in memory is the image's top row.
        func brightest(rows: Range<Int>) -> Double {
            var result = 0.0
            for row in rows {
                for column in 0..<side {
                    let offset = (row * side + column) * 4
                    let rgb = (0..<3).map { linear(Double(pixels[offset + $0]) / 255) }
                    result = max(result, 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2])
                }
            }
            return result
        }
        return (top: brightest(rows: 0..<2), bottom: brightest(rows: (side - 3)..<side))
    }

    /// The album whose cover stands in for an artist with no photo: the newest release, by
    /// original release date and then year, the first listed when none is dated.
    static func newestAlbum(_ albums: [DulcetReaderItem]) -> DulcetReaderItem? {
        let covered = albums.filter { $0.artworkKey != nil }
        guard let first = covered.first else { return nil }
        return covered.reduce(first) { newest, album in
            let lhs = newest.displayReleaseDate ?? ""
            let rhs = album.displayReleaseDate ?? ""
            return rhs > lhs ? album : newest
        }
    }
}
#endif

#if os(iOS)
/// The artist page on a compact iPhone width: a hero of the artist's picture edge to edge,
/// under the status bar, with the name and Play over its bottom; it stretches when pulled down
/// and scrolls away under the content, and the navigation bar takes the name once it has.
struct DulcetArtistHeroPage<Hero: View, Content: View>: View {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    let title: String
    /// Given the page width, the hero's height and the bar's bottom edge (status bar plus
    /// navigation bar, measured from the top of the screen).
    @ViewBuilder let hero: (_ width: CGFloat, _ height: CGFloat, _ barBottom: CGFloat) -> Hero
    @ViewBuilder let content: (CGFloat) -> Content
    @State private var titleInBar = false
    /// The picture's bottom edge has not passed the bar yet.
    @State private var heroUnderBar = true
    @State private var hasNoPhoto = false

    var body: some View {
        GeometryReader { geometry in
            let barBottom = geometry.safeAreaInsets.top
            let screenHeight = geometry.size.height + barBottom
            let height = horizontalSizeClass == .regular && UIDevice.current.userInterfaceIdiom == .pad
                ? DulcetArtistHeroLayout.wideHeight(width: geometry.size.width, pageHeight: screenHeight)
                : DulcetArtistHeroLayout.heroHeight(width: geometry.size.width, screenHeight: screenHeight)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    hero(geometry.size.width, height, barBottom)
                        .onGeometryChange(for: Bool.self) {
                            $0.frame(in: .named(DulcetArtistHeroLayout.scrollSpace)).maxY > barBottom
                        } action: { heroUnderBar = $0 }
                    VStack(alignment: .leading, spacing: DulcetSpacing.md) {
                        content(geometry.size.width)
                    }
                    .padding(.horizontal, DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width))
                    .padding(.vertical, DulcetSpacing.md)
                    // At least a screen of page under the hero, so the hero can always scroll
                    // away and hand the name to the bar, even for an artist with one album.
                    .frame(maxWidth: .infinity, minHeight: geometry.size.height, alignment: .topLeading)
                    .dulcetForeground(.primaryTextOnWindow)
                }
            }
            .modifier(DulcetSystemScrollChrome())
            .modifier(DulcetTakesLateParts(topIsShown: !titleInBar))
            .coordinateSpace(name: DulcetArtistHeroLayout.scrollSpace)
            // The hero runs under the status bar and the navigation bar, as Music's does.
            .ignoresSafeArea(.container, edges: .top)
            .onPreferenceChange(DulcetDetailTitleBottom.self) { bottom in
                let inBar = DulcetArtistHeroLayout.titleBelongsInBar(nameBottom: bottom, barBottom: barBottom)
                if inBar != titleInBar { titleInBar = inBar }
            }
            .onPreferenceChange(DulcetArtistHasNoPhoto.self) { hasNoPhoto = $0 }
        }
        .background(Color.dulcetWindow)
        .modifier(DulcetArtistHeroBar(title: title, titleInBar: titleInBar, standsOnPhoto: heroUnderBar && !hasNoPhoto))
    }
}

/// The navigation bar over the hero: clear, its controls drawn for a dark picture, while the
/// hero is under it; the page's own opaque bar with the name once the hero has scrolled away.
private struct DulcetArtistHeroBar: ViewModifier {
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let title: String
    let titleInBar: Bool
    let standsOnPhoto: Bool

    /// The system's own soft edge veils what passes under the name, without a filled bar's hard line.
    private var hasSoftEdge: Bool {
        if #available(iOS 26.0, *) { true } else { false }
    }

    func body(content: Content) -> some View {
        let bar = content
            .navigationTitle(titleInBar ? title : String())
            .toolbarTitleDisplayMode(.inline)
            .toolbarBackground(titleInBar && !standsOnPhoto ? Color.dulcetWindow : .clear, for: .navigationBar)
            .toolbarBackground(titleInBar && !standsOnPhoto && !hasSoftEdge ? .visible : .hidden, for: .navigationBar)
            // White status bar and bar glyphs over the picture; the window's own once it is gone.
            .toolbarColorScheme(standsOnPhoto ? .dark : colorScheme, for: .navigationBar)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: titleInBar)
        if #available(iOS 26.0, *) {
            // The bar's soft edge blurred the top of the picture while the hero was under it.
            bar.scrollEdgeEffectHidden(!titleInBar || standsOnPhoto, for: .top)
        } else {
            bar
        }
    }
}

#endif

#if os(iOS) || os(macOS)
/// The hero itself: the picture, its scrims, the name and the actions.
struct DulcetArtistHero<Actions: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let title: String
    let metadata: String?
    /// The artist's own picture.
    let artwork: DulcetArtwork
    /// The newest album's cover, drawn blurred when the artist has no picture.
    let fallback: DulcetArtwork?
    let height: CGFloat
    let barBottom: CGFloat
    /// The top of the page when the artist has no photo; without one, the newest cover stands in, blurred.
    var withoutPhoto: AnyView? = nil
    @ViewBuilder let actions: () -> Actions
    @State private var picture = DulcetArtistHeroPicture()
    @State private var identityHeight: CGFloat = 120 // design-token: allow first-frame guess, replaced by the measured height
    /// The hero's top edge in the scroll view: 0 at rest, positive pulled, negative scrolled.
    @State private var heroMinY: CGFloat = 0
    /// The name's bottom edge in the scroll view, the same edge the bar goes by.
    @State private var nameBottom: CGFloat = .infinity

    /// How far past the column's edges the picture may show: on the Mac it goes on under the sidebar.
    private var underSidebar: CGFloat {
#if os(macOS)
        600
#else
        0
#endif
    }

    private var resolvedHeight: CGFloat {
#if os(macOS)
        // Across a window, a blurred cover standing in for the artist is only a field of colour: a band is enough.
        let height = picture.isFallback || artwork.remoteReference == nil
            ? min(height, DulcetMetrics.macArtistBandHeight) : height
#endif
        return DulcetArtistHeroLayout.resolvedHeight(heroHeight: height, identityHeight: identityHeight, barBottom: barBottom)
    }

    var body: some View {
        Group {
            if picture.hasNoPhoto, let withoutPhoto {
                withoutPhoto.preference(key: DulcetArtistHasNoPhoto.self, value: true)
            } else {
                photo
            }
        }
        .onAppear { picture.load(artwork: artwork, fallback: fallback, pixelHeight: height * 3, store: store) }
        .onChange(of: artwork) { _, _ in picture.load(artwork: artwork, fallback: fallback, pixelHeight: height * 3, store: store) }
        .onChange(of: fallback) { _, _ in picture.load(artwork: artwork, fallback: fallback, pixelHeight: height * 3, store: store) }
        .onChange(of: store.coversArrive) { _, arrive in
            // Missed while the server was away, the photo comes when the covers do.
            if arrive, picture.image == nil || picture.isFallback {
                picture.load(artwork: artwork, fallback: fallback, pixelHeight: height * 3, store: store)
            }
        }
        .onDisappear { picture.cancel() }
    }

    private var photo: some View {
        GeometryReader { proxy in
            let minY = proxy.frame(in: .named(DulcetArtistHeroLayout.scrollSpace)).minY
            // Pulled down past the top: the picture grows to fill the gap, anchored to its bottom.
            let pull = max(0, minY)
            // Scrolled up: the picture drifts at a third of the scroll, so the page slides over it.
            let drift = reduceMotion ? 0 : max(0, -minY) / 3
            backdrop
                .frame(width: proxy.size.width, height: resolvedHeight + pull)
                .clipped()
#if os(macOS)
                .modifier(DulcetMacPhotoUnderSidebar())
#endif
                .offset(y: -pull + drift)
        }
        .frame(height: resolvedHeight)
        // Clip the drifting picture at the hero's bottom edge only; above, the stretch shows.
        .mask(alignment: .bottom) {
            Rectangle().frame(height: resolvedHeight + 2000) // design-token: allow headroom for the pull, not layout
                .padding(.horizontal, -underSidebar)
        }
        .overlay(alignment: .bottom) { bottomScrim.padding(.horizontal, -underSidebar) }
        .overlay(alignment: .bottomLeading) {
            // The name and buttons fade as they reach the bar, rather than passing under the
            // back button; the bar takes the name as they go.
            identity.opacity(identityOpacity)
        }
        .onGeometryChange(for: CGFloat.self) { proxy in
            proxy.frame(in: .named(DulcetArtistHeroLayout.scrollSpace)).minY
        } action: { heroMinY = $0 }
    }

    private var identityOpacity: Double {
#if os(iOS)
        DulcetArtistHeroLayout.identityOpacity(nameBottom: nameBottom, barBottom: barBottom)
#else
        DulcetArtistHeroLayout.identityOpacity(identityTop: heroMinY + resolvedHeight - identityHeight, barBottom: barBottom)
#endif
    }

    private var backdrop: some View {
        ZStack(alignment: .top) {
            // The Now Playing tint of the same picture: what shows while it loads, and all
            // that shows when neither the artist nor any album has a picture.
            DulcetPlayerBackdrop(artwork: fallback ?? artwork)
            if let image = picture.image {
                filling(Image(decorative: image, scale: 1, orientation: .up))
                    // A cover standing in for the artist is not their photo: blurred to a field
                    // of its colours, it reads as the page's colour rather than as an album.
                    .blur(radius: picture.isFallback ? 36 : 0, opaque: true)
                    .saturation(picture.isFallback ? 1.15 : 1)
                    .transition(.opacity)
                if !picture.isFallback {
                    // Words printed on the picture ran through the name. Out of focus they are only colour.
                    filling(Image(decorative: image, scale: 1, orientation: .up))
                        .blur(radius: DulcetArtistHeroLayout.nameGroundBlur, opaque: true)
                        .mask(alignment: .bottom) { nameGround(of: .black).frame(height: nameGroundHeight) }
                        .transition(.opacity)
                }
            }
            // Behind the status bar, in full, and thinning out past the back button.
            let shade = Color.black.opacity(DulcetArtistHeroLayout.scrimOpacity(luminance: picture.topLuminance) * 0.8)
            LinearGradient(
                stops: [.init(color: shade, location: 0), .init(color: shade, location: 0.4), .init(color: .clear, location: 1)],
                startPoint: .top, endPoint: .bottom
            )
            .frame(height: barBottom + DulcetSpacing.lg)
        }
        .animation(reduceMotion ? nil : .easeOut(duration: 0.35), value: picture.image != nil)
        .accessibilityHidden(true)
    }

    /// The picture over the whole hero. A wide page is much wider than the picture is tall, and a face is above a
    /// photo's middle, so more is cut from the photo's bottom than from its top. On a phone nothing is cut there.
    private func filling(_ image: Image) -> some View {
        let shown = resolvedHeight
        return Color.clear.overlay(alignment: .top) {
            image.resizable().scaledToFill()
                .alignmentGuide(.top) { max(0, $0.height - shown) * DulcetMetrics.macArtistPhotoCutFromTop }
        }
    }

    /// Sized from the text block it sits under, and as dark as the picture under it needs.
    private var bottomScrim: some View {
        nameGround(of: .black.opacity(DulcetArtistHeroLayout.scrimOpacity(luminance: picture.bottomLuminance)))
            .frame(height: nameGroundHeight)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }

    private var nameGroundHeight: CGFloat { min(resolvedHeight, identityHeight + DulcetSpacing.xl * 2) }

    /// `color` in full from the name's first line down, and fading out above it.
    private func nameGround(of color: Color) -> LinearGradient {
        LinearGradient(
            stops: [
                .init(color: color.opacity(0), location: 0),
                .init(color: color, location: 1 - max(0, min(1, identityHeight / nameGroundHeight))),
                .init(color: color, location: 1),
            ],
            startPoint: .top, endPoint: .bottom
        )
    }

    private var identity: some View {
#if os(macOS)
        // Play stands before the name, as in Music: one line, so little of the photo is covered.
        HStack(spacing: DulcetSpacing.md) {
            actions()
                .accessibilityElement(children: .contain)
                .accessibilitySortPriority(1)
            nameLines
        }
        .padding(.horizontal, DulcetMetrics.contentMargin(forWidth: 0))
        .padding(.bottom, DulcetSpacing.lg)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { identityHeight = $0 }
        .accessibilityElement(children: .contain)
#else
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.sm))
            : AnyLayout(HStackLayout(alignment: .bottom, spacing: DulcetSpacing.sm))
        return layout {
            nameLines
            actions()
                .accessibilityElement(children: .contain)
                .accessibilitySortPriority(1)
        }
        .padding(.horizontal, DulcetSpacing.md)
        .padding(.bottom, DulcetSpacing.md)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { identityHeight = $0 }
        .accessibilityElement(children: .contain)
#endif
    }

    private var nameLines: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            Text(title)
                .font(.largeTitle.weight(.bold))
                .foregroundStyle(.white) // dulcet-contrast-waiver: decorative-artwork-overlay
                .lineLimit(3)
                .minimumScaleFactor(0.75)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("dulcet.artist.title")
                .dulcetDetailTitleMarker()
                .onGeometryChange(for: CGFloat.self) { $0.frame(in: .named(DulcetArtistHeroLayout.scrollSpace)).maxY } action: { nameBottom = $0 }
            if let metadata, !metadata.isEmpty {
                Text(metadata)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.white.opacity(0.85)) // dulcet-contrast-waiver: decorative-artwork-overlay
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilitySortPriority(2)
    }
}

#endif

#if os(iOS)
/// Play and Shuffle on the hero, at the bottom right of the picture where a thumb rests: Play
/// the larger and prominent, Shuffle beside it on glass.
struct DulcetArtistHeroActions: View {
    let isEnabled: Bool
    /// Music played from this artist is sounding: Play reads Pause and pauses.
    var isPlaying = false
    let play: () -> Void
    let shuffle: () -> Void

    var body: some View {
        HStack(spacing: DulcetSpacing.sm) {
            Button(action: shuffle) {
                DulcetHeroGlyph("shuffle", style: .title3, frame: DulcetMetrics.heroSecondaryGlyphFrame,
                    pair: .primaryTextOnArtworkTint)
            }
            .modifier(DulcetHeroButtonStyle(prominent: false))
            .accessibilityLabel(DulcetStrings.shuffle)
            .accessibilityIdentifier("dulcet.artist.shuffle")
            .accessibilitySortPriority(0)
            Button(action: play) {
                DulcetHeroGlyph(isPlaying ? "pause.fill" : "play.fill", style: .title2,
                    frame: DulcetMetrics.heroPlayGlyphFrame,
                    pair: DulcetArtistHeroLayout.prominentGlyphPair(isEnabled: isEnabled))
            }
            .modifier(DulcetHeroButtonStyle(prominent: true))
            .accessibilityLabel(isPlaying ? DulcetStrings.pause : DulcetStrings.play)
            .accessibilityIdentifier("dulcet.artist.play")
            // VoiceOver reaches Play before Shuffle, as it reads every other page's pair.
            .accessibilitySortPriority(1)
        }
        // Past this size the circles would stand out more than the name. Here Play is about as tall as an
        // album page's Play at the largest text.
        .dynamicTypeSize(...DynamicTypeSize.accessibility3)
        .disabled(!isEnabled)
    }
}

/// A symbol in a frame that grows with the text as the symbol does, so its circle keeps its shape.
private struct DulcetHeroGlyph: View {
    let symbol: String
    let style: Font.TextStyle
    @ScaledMetric private var frame: CGFloat
    let pair: DulcetRegisteredContrastPair?

    init(_ symbol: String, style: Font.TextStyle, frame: CGFloat, pair: DulcetRegisteredContrastPair?) {
        self.symbol = symbol
        self.style = style
        _frame = ScaledMetric(wrappedValue: frame, relativeTo: style)
        self.pair = pair
    }

    var body: some View {
        let glyph = Image(systemName: symbol).font(.system(style).weight(.semibold))
        Group {
            if let pair { glyph.dulcetForeground(pair) } else { glyph }
        }
        .frame(width: frame, height: frame)
    }
}

#endif

#if os(iOS) || os(macOS)
struct DulcetHeroButtonStyle: ViewModifier {
    let prominent: Bool
    var shape = ButtonBorderShape.circle

    func body(content: Content) -> some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            if prominent {
                content.buttonStyle(.dulcetProminentGlass).buttonBorderShape(shape)
            } else {
                content.buttonStyle(.glass).buttonBorderShape(shape).environment(\.colorScheme, .dark)
            }
        } else if prominent {
            content.buttonStyle(.dulcetProminentGlass).buttonBorderShape(shape)
        } else {
            content.buttonStyle(.bordered).buttonBorderShape(shape).tint(.white).environment(\.colorScheme, .dark)
        }
    }
}

/// An artist without a photo: the bar then stands on the page's own colour.
struct DulcetArtistHasNoPhoto: PreferenceKey {
    static let defaultValue = false
    static func reduce(value: inout Bool, nextValue: () -> Bool) { value = value || nextValue() }
}

#endif

#if os(iOS) || os(macOS) || os(tvOS)
/// Loads the hero's picture: the artist's own, or, when the server has none (no reference, no
/// answer, or its stock "no photo" picture), the newest album's cover.
@MainActor
@Observable
final class DulcetArtistHeroPicture {
    private(set) var image: CGImage?
    private(set) var isFallback = false
    /// The server has no photo of the artist.
    private(set) var hasNoPhoto = false
    /// The brightest luminance behind the status bar and behind the name; until a picture
    /// arrives, the tint behind them, which the backdrop holds at 0.14 or below.
    private(set) var topLuminance = 0.14
    private(set) var bottomLuminance = 0.14
    @ObservationIgnored private var operation: (any DulcetArtworkFetchOperation)?
    @ObservationIgnored private var generation = 0
    @ObservationIgnored weak var store: DulcetPresentationStore?

    func load(artwork: DulcetArtwork, fallback: DulcetArtwork?, pixelHeight: CGFloat, store: DulcetPresentationStore) {
        self.store = store
        cancel()
        let bucket = DulcetArtworkSizeBucket.containing(pixelSize: pixelHeight)
        fetch(artwork.remoteReference, bucket: bucket, isFallback: false) { [weak self] in
            self?.hasNoPhoto = true
            self?.fetch(fallback?.remoteReference, bucket: .pixels512, isFallback: true, otherwise: {})
        }
    }

    func cancel() {
        generation += 1
        operation?.cancel()
        operation = nil
    }

    private func fetch(
        _ reference: DulcetArtworkReference?, bucket: DulcetArtworkSizeBucket, isFallback: Bool,
        otherwise: @escaping @MainActor () -> Void
    ) {
        guard let reference, let store else { return otherwise() }
        let requested = generation
        let accept: (CGImage) -> Void = { [weak self] image in
            guard let self else { return }
            if !isFallback, DulcetStockArtistImage.isStock(image) { return otherwise() }
            self.image = image
            self.isFallback = isFallback
            self.hasNoPhoto = isFallback
            let bands = DulcetArtistHeroLayout.bandLuminance(image) ?? (top: 0.5, bottom: 0.5)
            self.topLuminance = bands.top
            self.bottomLuminance = bands.bottom
        }
        if let cached = store.cachedArtwork(reference, sizeBucket: bucket, allowingOtherSizes: false) {
            return accept(cached)
        }
        operation = store.loadArtwork(reference, sizeBucket: bucket) { [weak self] outcome in
            guard let self, requested == self.generation else { return }
            self.operation = nil
            if let image = self.store?.cachedArtwork(reference, loadedAs: outcome, requested: bucket) {
                accept(image)
            } else if let data = outcome.imageData {
                Task { @MainActor [weak self] in
                    let image = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: bucket.rawValue)
                    guard let self, requested == self.generation else { return }
                    if let image { accept(image) } else { otherwise() }
                }
            } else if case .cancelled = outcome {
                return
            } else {
                otherwise()
            }
        }
    }
}
#endif

#if os(tvOS)
/// The top of an artist's page on Apple TV: the photo at the right of the screen, running out into the
/// page's own colours to the left and downwards, with the name and Play beside it.
struct DulcetTVArtistHero<Actions: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let title: String
    let metadata: String?
    let artwork: DulcetArtwork
    @ViewBuilder let actions: () -> Actions
    @State private var picture = DulcetArtistHeroPicture()

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.md) {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(title)
                    .font(.title.bold())
                    .lineLimit(2)
                    .minimumScaleFactor(0.7)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("dulcet.artist.title")
                if let metadata {
                    Text(metadata).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                }
            }
            .frame(maxWidth: DulcetTVDetailMetrics.heroNameWidth, alignment: .leading)
            HStack(spacing: DulcetSpacing.sm, content: actions)
                .buttonStyle(DulcetTVActionButtonStyle())
        }
        .frame(maxWidth: .infinity, minHeight: picture.hasNoPhoto ? DulcetTVDetailMetrics.plainHeroHeight : DulcetTVDetailMetrics.heroHeight,
               alignment: .bottomLeading)
        .padding(.bottom, DulcetSpacing.sm)
        .background(alignment: .topTrailing) { photo }
        .onAppear(perform: load)
        .onChange(of: artwork) { _, _ in load() }
        .onDisappear { picture.cancel() }
    }

    private func load() {
        picture.load(artwork: artwork, fallback: nil, pixelHeight: DulcetTVDetailMetrics.heroPhotoWidth, store: store)
    }

    @ViewBuilder private var photo: some View {
        let width = DulcetTVDetailMetrics.heroPhotoWidth, height = DulcetTVDetailMetrics.heroPhotoHeight
        if let image = picture.image {
            Color.clear
                .frame(width: width, height: height)
                .overlay(alignment: .top) {
                    Image(decorative: image, scale: 1, orientation: .up)
                        .resizable()
                        .scaledToFill()
                        // A face is above a photo's middle, so less is cut from its top than from its foot.
                        .alignmentGuide(.top) { max(0, $0.height - height) * DulcetTVDetailMetrics.heroPhotoCutFromTop }
                }
                .clipped()
                .mask {
                    LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.5)],
                                   startPoint: .leading, endPoint: .trailing)
                }
                .mask {
                    LinearGradient(stops: [.init(color: .black, location: 0.5), .init(color: .clear, location: 1)],
                                   startPoint: .top, endPoint: .bottom)
                }
                .padding(.top, -DulcetTVDetailMetrics.heroPhotoRise)
                .padding(.trailing, -DulcetTVDetailMetrics.heroPhotoOverhang)
                .transition(reduceMotion ? .identity : .opacity)
                .accessibilityHidden(true)
        }
    }
}
#endif
