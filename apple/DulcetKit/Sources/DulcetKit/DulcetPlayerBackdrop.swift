import SwiftUI
import CoreGraphics

/// An opaque field of distinct cover colours, shared by artwork, queue and lyrics modes.
/// White controls keep their contrast in both appearances without a grey or pastel scrim.
struct DulcetPlayerBackdrop: View {
    /// The brightest relative luminance a sampled colour may keep, so white text on it holds 4.5:1.
    static let maximumLuminance = 0.14
    /// The neutral grey at that ceiling: the brightest field the backdrop can draw, the worst case
    /// the registered artwork-tint contrast pairs are measured against.
    static let brightestField = Color(.sRGB, white: 0.41, opacity: 1)

    enum Style {
        case player
        case album
    }

    let artwork: DulcetArtwork
    var style: Style = .player
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.scenePhase) private var scenePhase
    @Environment(DulcetPresentationStore.self) private var store
    @State private var colours: [Color] = []
    @State private var operation: (any DulcetArtworkFetchOperation)?
    @State private var deferTask: Task<Void, Never>?
    @State private var generation = 0

    var body: some View {
        Group {
            switch style {
            case .player:
                ZStack {
                    playerGradient
                        .id(colours)
                        .transition(.opacity)
                }
                .background(Self.fallbackColours[0])
#if os(iOS)
                .animation(reduceMotion ? nil : DulcetPlayerTrackArtwork.dissolve, value: colours)
#endif
            case .album:
                // Keep the backdrop mounted while the sample is loading so onAppear can start it.
                let tint = contrast == .standard ? colours.first : nil
                LinearGradient(
                    colors: [tint?.opacity(colorScheme == .dark ? 0.25 : 0.14) ?? .clear, .clear],
                    startPoint: .top, endPoint: .bottom
                )
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .onAppear(perform: load)
        .onChange(of: artwork) { _, _ in load() }
        .onChange(of: store.artworkRevision) { _, _ in load() }
        .onChange(of: defersRemoteLoad) { _, deferred in if !deferred { load() } }
        .onDisappear {
            generation += 1
            deferTask?.cancel()
            deferTask = nil
            operation?.cancel()
            operation = nil
        }
    }

    /// Before a cover's colours are known, and where there is no cover: no colour that isn't its own.
    private static let fallbackColours = [Color(.sRGB, white: 0.24, opacity: 1), Color(.sRGB, white: 0.14, opacity: 1)]

    private var playerGradient: some View {
        let palette = colours.isEmpty ? Self.fallbackColours : colours
        return LinearGradient(colors: palette, startPoint: .topLeading, endPoint: .bottomTrailing)
            .overlay {
                RadialGradient(colors: [palette[0], .clear], center: .topTrailing,
                    startRadius: 0, endRadius: 700)
            }
    }

    private var defersRemoteLoad: Bool {
        scenePhase == .background && store.librarySession?.isMeteredNetwork == true
    }

    private func load() {
        generation += 1
        let requestedGeneration = generation
        deferTask?.cancel()
        deferTask = nil
        operation?.cancel()
        operation = nil
        // Keep drawing the player's opaque field until the next palette is available.
        if style == .album { colours = [] }
        guard let reference = artwork.remoteReference else {
            colours = []
            return
        }
        let bucket = DulcetArtworkSizeBucket.containing(pixelSize: 64)
        if let image = store.cachedArtwork(reference, sizeBucket: bucket) {
            // A player opening on a cover already in memory starts in its colours rather than
            // dissolving from the fallback field as it grows out of the mini player.
            var transaction = Transaction()
            transaction.disablesAnimations = colours.isEmpty
            withTransaction(transaction) { colours = Self.sample(image) }
            return
        }
        guard !defersRemoteLoad else { return }
        // Yield one turn so a sibling view's larger cover request registers in the coalescer first.
        deferTask = Task { @MainActor in
            await Task.yield()
            guard !Task.isCancelled, requestedGeneration == generation else { return }
            deferTask = nil
            if let image = store.cachedArtwork(reference, sizeBucket: bucket) {
                colours = Self.sample(image)
                return
            }
            operation = store.loadArtwork(reference, sizeBucket: bucket) { result in
                guard requestedGeneration == generation else { return }
                operation = nil
                if let data = result.imageData,
                   let image = DulcetArtworkMemoryCache.decode(data, maximumPixelSize: 64) {
                    colours = Self.sample(image)
                } else {
                    colours = []
                }
            }
        }
    }

    private static func sample(_ image: CGImage) -> [Color] {
        var pixels = [UInt8](repeating: 0, count: 256)
        let drawn = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let context = CGContext(
                data: buffer.baseAddress, width: 8, height: 8,
                bitsPerComponent: 8, bytesPerRow: 32,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            context.interpolationQuality = .high
            context.draw(image, in: CGRect(x: 0, y: 0, width: 8, height: 8))
            return true
        }
        guard drawn else { return [] }
        // Start with a colourful pixel, then choose the most distant colour rather than
        // several neighbouring pixels from the same hue. Ignore transparent pixels, and
        // neutral ones unless the cover has nothing else: a black and beige cover keeps its own tones.
        let opaque = stride(from: 0, to: 256, by: 4).compactMap { offset -> [Double]? in
            let alpha = Double(pixels[offset + 3])
            guard alpha > 127 else { return nil }
            return (0..<3).map { min(1, Double(pixels[offset + $0]) / alpha) }
        }
        let colourful = opaque.filter { $0.max()! - $0.min()! > 0.08 }
        let candidates = colourful.isEmpty ? opaque : colourful
        guard let first = candidates.max(by: { $0.max()! - $0.min()! < $1.max()! - $1.min()! }) else { return [] }
        let second = candidates.max { lhs, rhs in
            zip(lhs, first).reduce(0) { $0 + pow($1.0 - $1.1, 2) }
                < zip(rhs, first).reduce(0) { $0 + pow($1.0 - $1.1, 2) }
        } ?? first
        return [first, second].map { rgb in
            // Preserve chroma and hue while limiting relative luminance for white text.
            // The colours are opaque, including under Reduce Transparency.
            var values = rgb
            func linear(_ value: Double) -> Double {
                value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
            }
            while 0.2126 * linear(values[0]) + 0.7152 * linear(values[1]) + 0.0722 * linear(values[2])
                > maximumLuminance {
                values = values.map { $0 * 0.97 }
            }
            return Color(.sRGB, red: values[0], green: values[1], blue: values[2], opacity: 1)
        }
    }
}
