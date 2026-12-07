#if os(macOS) || os(iOS) || os(tvOS)
import CoreGraphics
import Foundation

/// The dark music-note PNG Dulcet Server generates when no real album or track image exists.
enum DulcetStockAlbumImage {
    private static let side = 20
    private static let background = (red: 43.0, green: 45.0, blue: 51.0)
    private static let foreground = (red: 108.0, green: 112.0, blue: 122.0)

    nonisolated(unsafe) private static let verdicts: NSCache<AnyObject, NSNumber> = {
        let cache = NSCache<AnyObject, NSNumber>()
        cache.countLimit = 512
        return cache
    }()

    static func isStock(_ image: CGImage) -> Bool {
        if let known = verdicts.object(forKey: image) { return known.boolValue }
        let verdict = measure(image)
        verdicts.setObject(NSNumber(value: verdict), forKey: image)
        return verdict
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

        func mix(_ column: Int, _ row: Int) -> Double? {
            let offset = (row * side + column) * 4
            let red = Double(pixels[offset])
            let green = Double(pixels[offset + 1])
            let blue = Double(pixels[offset + 2])
            let amount = (red - background.red) / (foreground.red - background.red)
            guard (-0.12...1.12).contains(amount),
                  abs(green - (background.green + amount * (foreground.green - background.green))) <= 10,
                  abs(blue - (background.blue + amount * (foreground.blue - background.blue))) <= 10 else { return nil }
            return min(1, max(0, amount))
        }

        var backgroundCells = 0
        var foregroundCells = 0
        for row in 0..<side {
            for column in 0..<side {
                guard let amount = mix(column, row) else { return false }
                if amount < 0.15 { backgroundCells += 1 }
                if amount > 0.85 { foregroundCells += 1 }
            }
        }
        guard backgroundCells > side * side / 2, foregroundCells > side * side / 20 else { return false }
        for (column, row) in [(11, 6), (9, 14), (13, 4)] {
            guard let amount = mix(column, row), amount > 0.55 else { return false }
        }
        for (column, row) in [(1, 1), (18, 18), (2, 10), (18, 10), (10, 2)] {
            guard let amount = mix(column, row), amount < 0.25 else { return false }
        }
        return true
    }
}
#endif
