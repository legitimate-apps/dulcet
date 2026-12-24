#if os(macOS) || os(iOS) || os(tvOS)
import CoreGraphics
import Foundation

/// Recognizes the picture a server sends for an artist it has no photo of.
///
/// OpenSubsonic gives every artist a `coverArt` id, and a Navidrome answers it for an artist with no
/// image with one stock file: a pale grey square with a white star, at every requested size
/// (`resources/artist-placeholder.webp`, OBSERVED in 0.63.2, 300 x 300). Nothing in the response says
/// so, and ids are opaque, so the only evidence is the picture. Dulcet Server draws one of its own: a
/// grey note on near-black (`Artwork.placeholder`). Each is compared by its brightness on a coarse
/// grid, and only a picture with next to no colour can match.
enum DulcetStockArtistImage {
    /// Navidrome's picture as brightness (0-255) on an 8 x 8 grid, read from the file above.
    static let brightness: [UInt8] = [
        235, 235, 235, 235, 235, 235, 235, 235,
        235, 235, 235, 237, 237, 235, 235, 235,
        235, 235, 235, 244, 244, 235, 235, 235,
        235, 239, 251, 254, 254, 251, 239, 235,
        235, 235, 241, 255, 255, 241, 235, 235,
        235, 235, 244, 248, 248, 243, 235, 235,
        235, 235, 237, 235, 235, 237, 235, 235,
        235, 235, 235, 235, 235, 235, 235, 235,
    ]
    /// Dulcet Server's at 600 x 600. The note's cells move a little with the size, the ground never does.
    static let noteBrightness: [UInt8] = [
        45, 45, 45, 45, 45, 45, 45, 45,
        45, 45, 45, 45, 61, 72, 45, 45,
        45, 45, 45, 45, 72, 45, 45, 45,
        45, 45, 45, 45, 72, 45, 45, 45,
        45, 45, 46, 57, 74, 45, 45, 45,
        45, 45, 79, 112, 97, 45, 45, 45,
        45, 45, 50, 70, 54, 45, 45, 45,
        45, 45, 45, 45, 45, 45, 45, 45,
    ]
    private static let side = 8
    /// Per cell, in 0-255: room for a resize and a re-encode, not for a different picture.
    private static let brightnessTolerance = 4
    private static let colourTolerance = 6
    /// Its greys lean to blue by up to 14.
    private static let noteColourTolerance = 18
    private static let noteGround: UInt8 = 45
    private static let noteBrightnessTolerance = 32

    nonisolated(unsafe) private static var verdictKey: UInt8 = 0

    /// Asked each time an avatar draws, so a decoded image is measured once.
    static func isStock(_ image: CGImage) -> Bool {
        DulcetImageVerdict.remembered(on: image, key: &verdictKey) { measure(image) }
    }

    static func measure(_ image: CGImage) -> Bool {
        guard image.width == image.height else { return false }
        var pixels = [UInt8](repeating: 0, count: side * side * 4)
        let drawn = pixels.withUnsafeMutableBytes { bytes -> Bool in
            guard let context = CGContext(
                data: bytes.baseAddress, width: side, height: side, bitsPerComponent: 8, bytesPerRow: side * 4,
                space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            context.interpolationQuality = .medium
            context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
            return true
        }
        guard drawn else { return false }
        return matches(pixels, brightness, colour: colourTolerance) || matches(pixels, noteBrightness, colour: noteColourTolerance)
    }

    private static func matches(_ pixels: [UInt8], _ brightness: [UInt8], colour: Int) -> Bool {
        for cell in 0..<(side * side) {
            let red = Int(pixels[cell * 4]), green = Int(pixels[cell * 4 + 1]), blue = Int(pixels[cell * 4 + 2])
            if max(red, green, blue) - min(red, green, blue) > colour { return false }
            let onNote = brightness == noteBrightness && brightness[cell] != noteGround
            if abs(green - Int(brightness[cell])) > (onNote ? noteBrightnessTolerance : brightnessTolerance) { return false }
        }
        return true
    }
}
#endif
