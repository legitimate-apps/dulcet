#if !os(tvOS)
import CoreGraphics
import SwiftUI

/// The covers of up to four albums in one square, which is how a playlist is pictured. They become one picture away
/// from the main thread: as four views, each loading and measuring for itself, they made a long list of playlists
/// stop for half a second at a time while it scrolled, where a list of albums did not.
struct DulcetCollectionArtwork: View {
    /// Candidates in order; the square shows the first four that have a picture.
    let candidates: [DulcetArtwork]
    let fallback: DulcetArtwork
    let size: CGFloat
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.displayScale) private var displayScale
#if os(iOS)
    @Environment(\.dulcetKeepsCovers) private var keepsCovers
#endif
    @State private var picture: CGImage?
    /// None of them has a picture: the square shows the collection's own.
    @State private var hasNone = false

    init(covers: [DulcetArtwork], fallback: DulcetArtwork, size: CGFloat) {
        candidates = covers
        self.fallback = fallback
        self.size = size
    }

    var body: some View {
        let collage = DulcetCollage(
            covers: candidates.compactMap(\.remoteReference), side: Int((size * displayScale).rounded(.up)),
            connected: store.coversArrive, revision: store.artworkRevision)
        DulcetPictureSquare(size: size) {
            if hasNone || collage.covers.isEmpty {
                DulcetArtworkView(artwork: fallback, size: size)
            } else if isWanted, let picture = DulcetCollage.shown.image(for: collage.key, allowingOtherSizes: false) ?? picture {
                Image(decorative: picture, scale: displayScale).resizable().frame(width: size, height: size)
            } else {
                LinearGradient(colors: fallback.palette.colors, startPoint: .topLeading, endPoint: .bottomTrailing)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous))
        .accessibilityHidden(true)
        .task(id: isWanted ? collage : nil) {
            guard isWanted else { return picture = nil }
            hasNone = await !collage.make(of: candidates, from: store) { picture = $0 }
        }
        .onDisappear { picture = nil }
    }

    /// False inside a shelf far from the visible part of its page, which keeps no pixels.
    private var isWanted: Bool {
#if os(iOS)
        keepsCovers
#else
        true
#endif
    }
}

/// Several covers as one picture of `side` by `side` pixels.
struct DulcetCollage: Hashable {
    let covers: [DulcetArtworkReference]
    let side: Int
    let connected: Bool
    let revision: Int

    /// The ones shown last, for the way back to them. Bounded, and given back when memory is short.
    @MainActor static let shown = DulcetArtworkMemoryCache(maximumByteCount: DulcetArtworkMemoryCache.defaultByteCount / 3)

    var key: DulcetArtworkCacheKey {
        let names = covers.map { ($0.albumID ?? "") + "\u{1F}" + ($0.artworkKey ?? "") }
        return .init(serverID: covers.first?.serverID ?? "", artworkKey: ([String(side), String(connected), String(revision)] + names).joined(separator: "\u{1E}"),
                     sizeBucket: .pixels1024, isMade: true)
    }

    /// Where each of `count` covers stands, in pixels from the top left. Two stand side by side, a third goes under them.
    static func places(_ count: Int, side: Int) -> [CGRect] {
        let half = side / 2, rest = side - half
        return switch count {
        case ...0: []
        case 1: [CGRect(x: 0, y: 0, width: side, height: side)]
        case 2: [CGRect(x: 0, y: 0, width: half, height: side), CGRect(x: half, y: 0, width: rest, height: side)]
        case 3: [CGRect(x: 0, y: 0, width: half, height: half), CGRect(x: half, y: 0, width: rest, height: half),
                 CGRect(x: 0, y: half, width: side, height: rest)]
        default: [CGRect(x: 0, y: 0, width: half, height: half), CGRect(x: half, y: 0, width: rest, height: half),
                  CGRect(x: 0, y: half, width: half, height: rest), CGRect(x: half, y: half, width: rest, height: rest)]
        }
    }

    /// Loads what is needed and hands over the picture, again when a cover that failed at first arrives after all.
    /// False when none of the covers has a picture.
    @MainActor
    func make(of candidates: [DulcetArtwork], from store: DulcetPresentationStore, show: (CGImage) -> Void) async -> Bool {
        if let kept = Self.shown.image(for: key, allowingOtherSizes: false) { show(kept); return true }
        var loaded: [DulcetArtworkReference: (picture: CGImage, bucket: DulcetArtworkSizeBucket)] = [:]
        /// Passed over for the next candidate: those without a picture, and those with a cover the app made.
        var passed = Set<DulcetArtworkReference>(), bare = Set<DulcetArtworkReference>()
        for delay in [nil] + DulcetArtworkView.transientRetryDelays.map(Optional.some) {
            if let delay { try? await Task.sleep(for: delay) }
            var failed = Set<DulcetArtworkReference>()
            while !Task.isCancelled {
                let wanted = DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: passed).compactMap(\.remoteReference).filter { !bare.contains($0) }
                let missing = zip(wanted, Self.places(wanted.count, side: side)).compactMap { cover, place in
                    let bucket = DulcetArtworkSizeBucket.containing(pixelSize: max(place.width, place.height))
                    return failed.contains(cover) || (loaded[cover]?.bucket.rawValue ?? 0) >= bucket.rawValue ? nil : (cover, bucket)
                }
                if missing.isEmpty {
                    let pictures = wanted.compactMap { loaded[$0]?.picture }
                    if !pictures.isEmpty, let picture = await Self.draw(pictures, side: side), !Task.isCancelled {
                        if failed.isEmpty { Self.shown.insert(Data(), image: picture, for: key) }
                        wanted.forEach { DulcetUIProofMarkers.record("artwork-image:\($0.artworkKey ?? "local")") }
                        show(picture)
                    }
                    break
                }
                await withTaskGroup(of: (DulcetArtworkReference, DulcetArtworkSizeBucket, DulcetCollageAnswer).self) { group in
                    for (cover, bucket) in missing { group.addTask { (cover, bucket, await DulcetCollageAnswer.of(cover, bucket: bucket, from: store)) } }
                    for await (cover, bucket, answer) in group {
                        switch answer {
                        case let .picture(picture, isMade):
                            loaded[cover] = (picture, bucket)
                            if isMade { passed.insert(cover) }
                        case .none:
                            passed.insert(cover)
                            bare.insert(cover)
                        case .failed where connected: failed.insert(cover)
                        // Without a connection the next album's cover may be on the device.
                        case .failed:
                            passed.insert(cover)
                            bare.insert(cover)
                        }
                    }
                }
            }
            if Task.isCancelled || failed.isEmpty { break }
        }
        return Task.isCancelled || !loaded.isEmpty
    }

    nonisolated static func draw(_ pictures: [CGImage], side: Int) async -> CGImage? {
        await Task.detached(priority: .userInitiated) {
            guard side > 0, let colors = CGColorSpace(name: CGColorSpace.displayP3),
                  let context = CGContext(data: nil, width: side, height: side, bitsPerComponent: 8, bytesPerRow: 0, space: colors,
                                          bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue) else { return nil }
            context.interpolationQuality = .high
            for (picture, place) in zip(pictures, places(pictures.count, side: side)) where picture.width > 0 && picture.height > 0 {
                let frame = CGRect(x: place.minX, y: CGFloat(side) - place.maxY, width: place.width, height: place.height)
                let scale = max(frame.width / CGFloat(picture.width), frame.height / CGFloat(picture.height))
                let size = CGSize(width: CGFloat(picture.width) * scale, height: CGFloat(picture.height) * scale)
                context.saveGState()
                context.clip(to: frame)
                context.draw(picture, in: CGRect(x: frame.midX - size.width / 2, y: frame.midY - size.height / 2, width: size.width, height: size.height))
                context.restoreGState()
            }
            return context.makeImage()
        }.value
    }
}

private enum DulcetCollageAnswer: Sendable {
    case picture(CGImage, isMade: Bool)
    case none
    case failed

    @MainActor
    static func of(_ cover: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket, from store: DulcetPresentationStore) async -> Self {
        let outcome = await DulcetCollageRequest().outcome(of: cover, bucket: bucket, from: store)
        var picture = store.cachedArtwork(cover, loadedAs: outcome, requested: bucket)
        switch outcome {
        case .failed, .cancelled: return .failed
        case .unavailable: return .none
        case let .loaded(data), let .loadedFromOtherSize(data, _):
            // A source without a memory cache hands over bytes only.
            if picture == nil { picture = await DulcetArtworkMemoryCache.decodeOffMain(data, maximumPixelSize: bucket.rawValue) }
        }
        // A server's stock "no cover" picture is no picture of this album.
        guard let picture, !DulcetStockAlbumImage.isStock(picture) else { return .none }
        return .picture(picture, isMade: store.isMadeCover(cover))
    }
}

/// One cover, asked for and awaited.
@MainActor
private final class DulcetCollageRequest {
    private var waiting: CheckedContinuation<DulcetArtworkFetchOutcome, Never>?
    private var operation: (any DulcetArtworkFetchOperation)?

    func outcome(of cover: DulcetArtworkReference, bucket: DulcetArtworkSizeBucket, from store: DulcetPresentationStore) async -> DulcetArtworkFetchOutcome {
        await withTaskCancellationHandler {
            await withCheckedContinuation { waiting in
                self.waiting = waiting
                guard !Task.isCancelled else { return answer(.cancelled) }
                operation = store.loadArtwork(cover, sizeBucket: bucket) { self.answer($0) }
            }
        } onCancel: {
            Task { @MainActor in
                self.operation?.cancel()
                self.answer(.cancelled)
            }
        }
    }

    private func answer(_ outcome: DulcetArtworkFetchOutcome) {
        waiting?.resume(returning: outcome)
        waiting = nil
    }
}
#endif
