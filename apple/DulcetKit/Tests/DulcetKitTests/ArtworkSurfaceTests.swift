#if os(macOS)
import AppKit
#endif
import CoreGraphics
import SwiftUI
import Testing
@testable import DulcetKit

#if os(macOS)
/// A server cover with transparent parts -- Navidrome's own record-without-a-sleeve placeholder
/// has clear corners -- was drawn over Dulcet's coloured placeholder, which showed through and
/// read as a broken load. A loaded cover's transparent parts now show the destination surface,
/// without a backing card or the placeholder palette.
@Test @MainActor
func aLoadedCoverWithTransparentCornersDoesNotShowThePlaceholderThrough() throws {
    let artwork = DulcetArtwork(seed: "clear-corners", palette: .indigoCoral)
    let clearCover = try transparentImage(side: 32)

    let placeholder = try surfaceCorner(artwork: artwork, image: nil)
    let loaded = try surfaceCorner(artwork: artwork, image: clearCover)
    let backing = try backingCorner()

    // Control: the placeholder's corner is the palette's saturated colour.
    #expect(placeholder.saturation > 0.3, "control: placeholder corner \(placeholder)")
    #expect(loaded.isClose(to: backing), "loaded corner \(loaded) is not the backing \(backing)")
    #expect(!loaded.isClose(to: placeholder), "the placeholder shows through the loaded cover")
}

private struct Pixel: CustomStringConvertible {
    var r: Double, g: Double, b: Double
    var saturation: Double {
        let high = max(r, g, b), low = min(r, g, b)
        return high == 0 ? 0 : (high - low) / high
    }
    func isClose(to other: Pixel) -> Bool {
        abs(r - other.r) < 0.03 && abs(g - other.g) < 0.03 && abs(b - other.b) < 0.03
    }
    var description: String { String(format: "(%.2f, %.2f, %.2f)", r, g, b) }
}

@MainActor
private func surfaceCorner(artwork: DulcetArtwork, image: Image?) throws -> Pixel {
    try cornerPixel(of: DulcetArtworkSurface(artwork: artwork, size: 64, image: image).background(Color.white))
}

@MainActor
private func backingCorner() throws -> Pixel {
    try cornerPixel(of: Rectangle().fill(Color.white).frame(width: 64, height: 64))
}

@MainActor
private func cornerPixel(of view: some View) throws -> Pixel {
    let renderer = ImageRenderer(content: view.environment(\.colorScheme, .light))
    renderer.scale = 1
    let image = try #require(renderer.cgImage)
    let width = image.width, height = image.height
    var bytes = [UInt8](repeating: 0, count: width * height * 4)
    let context = try #require(CGContext(
        data: &bytes, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
        space: CGColorSpace(name: CGColorSpace.sRGB)!,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ))
    context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
    // Top-leading corner, inside by a few points (the placeholder's own corner is rounded).
    let offset = (6 * width + 6) * 4
    return Pixel(r: Double(bytes[offset]) / 255, g: Double(bytes[offset + 1]) / 255,
                 b: Double(bytes[offset + 2]) / 255)
}

private func transparentImage(side: Int) throws -> Image {
    let context = try #require(CGContext(
        data: nil, width: side, height: side, bitsPerComponent: 8, bytesPerRow: side * 4,
        space: CGColorSpace(name: CGColorSpace.sRGB)!,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ))
    context.clear(CGRect(x: 0, y: 0, width: side, height: side))
    // A small opaque disc in the middle, as a record without a sleeve.
    context.setFillColor(CGColor(gray: 0.1, alpha: 1))
    context.fillEllipse(in: CGRect(x: side / 4, y: side / 4, width: side / 2, height: side / 2))
    let cgImage = try #require(context.makeImage())
    return Image(decorative: cgImage, scale: 1)
}
#endif

#if os(macOS) || os(iOS)
/// A cover gives its picture back when its row leaves the screen and draws it again when the row
/// returns. While that change was part of the row's layout, a lazy stack with a row at the edge of the
/// screen dropped the row, laid itself out for the change, took the row back in, and never stopped.
@Test @MainActor
func aPictureThatComesOrGoesLaysOutNothingAroundIt() async throws {
    let picture = PictureUnderTest()
    let cover = LayoutCount(), control = LayoutCount()
    // One window each: a stack holding both would ask the cover again whenever the control changed.
    let windows = [show(CountedLayout(count: cover) { CoverUnderTest(picture: picture) }),
                   show(CountedLayout(count: control) { PictureInTheLayout(picture: picture) })]
    defer { windows.forEach { $0.close() } }
    try await settle(windows, cover, control)
    #expect(cover.passes > 0)
    // The first update of a new window lays it out once more, whatever the update was.
    picture.turns += 1
    try await settle(windows, cover, control)

    for image in [Image(systemName: "circle"), nil, Image(systemName: "square"), nil] {
        let (coverBefore, controlBefore, drawnBefore) = (cover.passes, control.passes, picture.coverDrawn)
        picture.image = image
        try await settle(windows, cover, control)
        #expect(picture.coverDrawn > drawnBefore, "the cover did not take up the change")
        #expect(control.passes > controlBefore, "control: a picture in the layout is laid out again")
        #expect(cover.passes == coverBefore, "a picture that \(image == nil ? "went" : "came") laid out what holds the cover")
    }
}

@MainActor @Observable
private final class PictureUnderTest {
    var image: Image?
    var turns = 0
    @ObservationIgnored var coverDrawn = 0
}

private struct CoverUnderTest: View {
    let picture: PictureUnderTest
    var body: some View {
        let _ = (picture.turns, picture.coverDrawn += 1)
        DulcetArtworkSurface(artwork: DulcetArtwork(seed: "edge", palette: .indigoCoral), size: 48, image: picture.image)
    }
}

private struct PictureInTheLayout: View {
    let picture: PictureUnderTest
    var body: some View {
        ZStack {
            if let image = picture.image { image.resizable() } else { Circle(); Text("none") }
        }
        .frame(width: 48, height: 48)
    }
}

private final class LayoutCount: @unchecked Sendable { var passes = 0 }

private struct CountedLayout: Layout {
    let count: LayoutCount

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        count.passes += 1
        return subviews.first?.sizeThatFits(proposal) ?? .zero
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: proposal)
    }
}

/// Lays the windows out until neither count has moved for ten turns.
@MainActor
private func settle(_ windows: [some HostWindow], _ counts: LayoutCount...) async throws {
    var (still, last) = (0, [Int]())
    for _ in 0..<500 where still < 10 {
        windows.forEach { $0.layOut() }
        try await Task.sleep(for: .milliseconds(10))
        let now = counts.map(\.passes)
        still = now == last ? still + 1 : 0
        last = now
    }
}

@MainActor
private protocol HostWindow {
    func layOut()
}

#if os(macOS)
extension NSWindow: HostWindow {
    fileprivate func layOut() { contentView?.layoutSubtreeIfNeeded() }
}

@MainActor
private func show(_ view: some View) -> NSWindow {
    let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 200, height: 200), styleMask: [.borderless],
                          backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = NSHostingView(rootView: view)
    return window
}
#else
extension UIWindow: HostWindow {
    fileprivate func layOut() { rootViewController?.view.layoutIfNeeded() }
    fileprivate func close() { isHidden = true }
}

@MainActor
private func show(_ view: some View) -> UIWindow {
    let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 200, height: 200))
    window.rootViewController = UIHostingController(rootView: view)
    window.isHidden = false
    return window
}
#endif
#endif
