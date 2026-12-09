#if os(macOS) || os(iOS) || os(tvOS)
import CoreGraphics
import Foundation

/// The dark music-note PNG Dulcet Server generates when no real album or track image exists.
enum DulcetStockAlbumImage {
    private static let side = 20
    private static let background = (red: 43.0, green: 45.0, blue: 51.0)
    private static let foreground = (red: 108.0, green: 112.0, blue: 122.0)

    // The single note the server draws, sampled on the same 20 x 20 grid as the image.
    // Integer drawing coordinates at smaller native sizes shift its thin stem by up to a cell.
    private static let note: [(column: Int, row: Int)] = {
        var cells: [(Int, Int)] = []
        for row in 0..<side {
            for column in 0..<side {
                let x = (Double(column) + 0.5 - 9) / 3
                let y = (Double(row) + 0.5 - 14) / 2
                let head = x * x + y * y <= 1
                let stem = column == 11 && (4..<14).contains(row)
                let flag = row == 4 && (11..<15).contains(column)
                if head || stem || flag { cells.append((column, row)) }
            }
        }
        return cells
    }()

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

        var ink = [Double]()
        ink.reserveCapacity(side * side)
        var total = 0.0
        for row in 0..<side {
            for column in 0..<side {
                guard let amount = mix(column, row) else { return false }
                ink.append(amount)
                total += amount
            }
        }
        // Compare the whole silhouette, including ink outside the expected note. Antialiased
        // stem pixels from the smaller images contribute their coverage instead of needing a
        // nearly solid foreground pixel at a fixed coordinate.
        for verticalOffset in -1...1 {
            for horizontalOffset in -1...1 {
                let overlap = note.reduce(0.0) { sum, cell in
                    sum + ink[(cell.row + verticalOffset) * side + cell.column + horizontalOffset]
                }
                let similarity = 2 * overlap / (Double(note.count) + total)
                if similarity >= 0.75 { return true }
            }
        }
        return false
    }
}
#endif
