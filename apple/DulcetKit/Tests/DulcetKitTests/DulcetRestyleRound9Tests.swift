#if !os(tvOS)
import CoreGraphics
import Foundation
import Testing
@testable import DulcetKit

// MARK: - The sidebar lights one row for every page

@Test
func sidebarKeepsBrowseLitOnEveryBrowseSection() {
    // Albums and Artists have no sidebar rows, and Recently Added's page is an album list: all three
    // sit under Browse and must light it, as the iPad's sidebar does.
    for route in [DulcetReaderRoute.section(.albums), .section(.artists), .albumList(.newest)] {
        #expect(DulcetSidebarSelection.current(destination: .browse, firstRoute: route) == .destination(.browse))
    }
    #expect(DulcetSidebarSelection.current(destination: .browse, firstRoute: nil) == .destination(.browse))
}

@Test
func sidebarKeepsTheRowsThatHaveTheirOwnPage() {
    #expect(DulcetSidebarSelection.current(destination: .library, firstRoute: .wishlist) == .wishlist)
    #expect(DulcetSidebarSelection.current(destination: .library, firstRoute: nil) == .destination(.library))
}

// MARK: - A server's stock "no photo" picture

/// A square image, drawn by `fill` for each pixel's grid cell in `side` x `side`.
private func square(_ pixels: Int, side: Int, _ value: (_ column: Int, _ row: Int) -> (UInt8, UInt8, UInt8)) -> CGImage {
    let context = CGContext(
        data: nil, width: pixels, height: pixels, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
    )!
    let cell = CGFloat(pixels) / CGFloat(side)
    for row in 0..<side {
        for column in 0..<side {
            let (red, green, blue) = value(column, row)
            context.setFillColor(red: CGFloat(red) / 255, green: CGFloat(green) / 255, blue: CGFloat(blue) / 255, alpha: 1)
            // The context's origin is bottom left; the grid's first row is the picture's top.
            context.fill(CGRect(x: CGFloat(column) * cell, y: CGFloat(side - 1 - row) * cell, width: cell, height: cell))
        }
    }
    return context.makeImage()!
}

private func stockLike(_ pixels: Int) -> CGImage {
    square(pixels, side: 8) { column, row in
        let value = DulcetStockArtistImage.brightness[row * 8 + column]
        return (value, value, value)
    }
}

@Test
func recognizesTheStockPictureAtEverySizeItIsDecodedTo() {
    for pixels in [64, 128, 256, 300, 512] {
        #expect(DulcetStockArtistImage.measure(stockLike(pixels)), "at \(pixels)")
    }
}

@Test
func recognizesTheServerStockAlbumAtEveryArtworkSize() {
    for pixels in [96, 256, 512, 1024] {
        #expect(DulcetStockAlbumImage.measure(serverStockAlbumLike(pixels, integerLayout: true)), "native \(pixels)-pixel rendering")
    }
    for pixels in [64, 128, 256, 300, 512, 600] {
        #expect(DulcetStockAlbumImage.measure(serverStockAlbumLike(pixels)), "at \(pixels)")
    }
}

@Test
func stockAlbumDetectionLeavesRealAndDifferentImagesAlone() {
    let real = square(256, side: 8) { column, row in
        (column + row) % 2 == 0 ? (130, 90, 200) : (90, 140, 110)
    }
    #expect(!DulcetStockAlbumImage.measure(real), "real colour art")
    #expect(!DulcetStockAlbumImage.measure(stockLike(256)), "the artist stock picture is not an album placeholder")
    let flat = square(256, side: 8) { _, _ in (0x2B, 0x2D, 0x33) }
    #expect(!DulcetStockAlbumImage.measure(flat), "a flat dark cover has no note")
    let samePalette = square(600, side: 20) { column, row in
        (column / 3 + row / 4) % 2 == 0 ? (0x2B, 0x2D, 0x33) : (0x6C, 0x70, 0x7A)
    }
    #expect(!DulcetStockAlbumImage.measure(samePalette), "same-palette art is not the server's note")
}

@Test
func leavesRealPicturesAlone() {
    let stripes = square(256, side: 8) { column, row in (column + row) % 2 == 0 ? (130, 90, 200) : (90, 140, 110) }
    #expect(!DulcetStockArtistImage.measure(stripes), "colour")
    let paleGrey = square(256, side: 8) { _, _ in (235, 235, 235) }
    #expect(!DulcetStockArtistImage.measure(paleGrey), "flat grey has no star")
    let serverPlaceholder = square(256, side: 8) { _, _ in (0x2B, 0x2D, 0x33) }
    #expect(!DulcetStockArtistImage.measure(serverPlaceholder), "another server's dark placeholder")
    let portrait = square(256, side: 8) { column, row in
        let value = UInt8(30 + (column * 20 + row * 7) % 200)
        return (value, value, value)
    }
    #expect(!DulcetStockArtistImage.measure(portrait), "a black and white photograph")
    let tinted = square(256, side: 8) { column, row in
        let value = DulcetStockArtistImage.brightness[row * 8 + column]
        return (value, value, value &- 40)
    }
    #expect(!DulcetStockArtistImage.measure(tinted), "same shape, with colour")
    let wide = CGContext(data: nil, width: 300, height: 200, bitsPerComponent: 8, bytesPerRow: 0,
                         space: CGColorSpace(name: CGColorSpace.sRGB)!,
                         bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!.makeImage()!
    #expect(!DulcetStockArtistImage.measure(wide), "the stock picture is square")
}

// MARK: - Copy

@Test
func storageSizesAreDigitsAtZero() {
    #expect(DulcetOfflineLibrarySection.sizeText(0).contains("0"))
    #expect(!DulcetOfflineLibrarySection.sizeText(0).contains("Zero"))
}

@Test
func deleteConfirmationNamesThePlaylistAndDoesNotRepeatItself() {
    #expect(DulcetStrings.playlistDeleteQuestion("Road Trip") == "Delete \u{201C}Road Trip\u{201D}?")
    #expect(DulcetStrings.playlistDeleteQuestion(nil) == DulcetStrings.playlistDelete)
    #expect(DulcetStrings.playlistDeleteConfirm == "This also deletes it from your server.")
}
#endif

import CoreGraphics

// Shared with the artwork lookup tests, which also run on tvOS.
func serverStockAlbumLike(_ pixels: Int, integerLayout: Bool = false) -> CGImage {
    let context = CGContext(
        data: nil, width: pixels, height: pixels, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
    )!
    context.setFillColor(red: 0x2B / 255, green: 0x2D / 255, blue: 0x33 / 255, alpha: 1)
    context.fill(CGRect(x: 0, y: 0, width: pixels, height: pixels))
    context.setFillColor(red: 0x6C / 255, green: 0x70 / 255, blue: 0x7A / 255, alpha: 1)
    let unit = integerLayout ? CGFloat(pixels / 10) : CGFloat(pixels) / 10
    context.translateBy(x: 0, y: CGFloat(pixels) - 10 * unit)
    // Core Graphics starts at the bottom left; the server's note starts at the top.
    context.fillEllipse(in: CGRect(x: 3 * unit, y: 2 * unit, width: 3 * unit, height: 2 * unit))
    context.fill(CGRect(x: 5.5 * unit, y: 3 * unit, width: 0.5 * unit, height: 5 * unit))
    context.fill(CGRect(x: 5.5 * unit, y: 7.5 * unit, width: 2 * unit, height: 0.5 * unit))
    return context.makeImage()!
}
