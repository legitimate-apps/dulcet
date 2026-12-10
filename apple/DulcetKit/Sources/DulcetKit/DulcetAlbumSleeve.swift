import CoreGraphics
import CoreText
import Foundation
import ImageIO
import UniformTypeIdentifiers
#if canImport(UIKit)
import UIKit
#else
import AppKit
#endif

/// The cover Dulcet makes for an album that has none: the artist's photo in two inks, or a printed
/// shape when there is no photo, with the album's title set on it.
///
/// It is drawn once into a square bitmap and handed round as ordinary picture data, so every
/// surface, the Lock Screen included, shows the same pixels and pays nothing to draw them.
/// Everything that varies is decided by the album's own title and artist, so the same album comes
/// out the same on every device and after a relaunch.
struct DulcetAlbumSleeve: Sendable, Equatable {
    /// Bump when the drawing changes, so saved sleeves are made again.
    static let version = 3
    static let side = 1024

    let title: String
    let edition: String?
    let artist: String?

    init(title: String, artist: String?) {
        let parts = Self.split(title)
        self.title = parts.title
        self.edition = parts.edition
        let name = artist?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        self.artist = name.isEmpty ? nil : name
    }

    /// A closing "(20th Anniversary Deluxe Edition)" is set small under the title, as it would be
    /// on a sleeve. Anything else in the name is the title.
    static func split(_ raw: String) -> (title: String, edition: String?) {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        for (open, close) in [("(", ")"), ("[", "]"), ("（", "）")] where name.hasSuffix(close) {
            guard let start = name.range(of: open, options: .backwards) else { continue }
            let title = name[..<start.lowerBound].trimmingCharacters(in: .whitespacesAndNewlines)
            let edition = name[start.upperBound...].dropLast().trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty, !edition.isEmpty { return (title, edition) }
        }
        return (name, nil)
    }

    /// The name a made cover is kept under. It never goes to a server. Another title, another photo
    /// or another drawing is another cover.
    func cacheKey(album: String, photo: String?) -> String {
        "dulcet-sleeve/\(Self.version)/\(String(seed, radix: 36))/\(photo ?? "")/\(album)"
    }

    // MARK: What varies

    struct Ink: Sendable {
        let red, green, blue: Double
        init(_ hex: UInt32) {
            red = Double(hex >> 16 & 255) / 255; green = Double(hex >> 8 & 255) / 255; blue = Double(hex & 255) / 255
        }
        var color: CGColor { CGColor(srgbRed: red, green: green, blue: blue, alpha: 1) }
        func alpha(_ value: Double) -> CGColor { CGColor(srgbRed: red, green: green, blue: blue, alpha: value) }
    }

    /// Two inks print the picture, a third picks out the artist's name or a shape.
    struct Inks: Sendable {
        let dark, light, accent: Ink
        init(_ dark: UInt32, _ light: UInt32, _ accent: UInt32) {
            self.dark = Ink(dark); self.light = Ink(light); self.accent = Ink(accent)
        }
    }

    static let inks: [Inks] = [
        .init(0x14213D, 0xF3E7CB, 0xF0643C), // navy, cream, vermilion
        .init(0x3A0B14, 0xF5B8A0, 0xFFD9A0), // oxblood, shell
        .init(0x0D2F2A, 0xE6DDB4, 0xF2B544), // bottle green, straw
        .init(0x2A1140, 0xF2B5C4, 0xFFD166), // aubergine, rose
        .init(0x1F1510, 0xF0B02E, 0xFFF1D0), // umber, mustard
        .init(0x06323C, 0x9FD8CB, 0xFFCB57), // petrol, sea glass
        .init(0x121B63, 0xFF9C80, 0xFFE3C2), // ultramarine, coral
        .init(0x191C20, 0xA8CBE6, 0xFF8360), // graphite, sky
        .init(0x4A1505, 0xFF8A3C, 0xFFE6BD), // rust, tangerine
        .init(0x22301A, 0xC9D66B, 0xFFF3C4), // moss, lime
        .init(0x5A0F2E, 0xF7D3CB, 0xFFA877), // raspberry, blush
        .init(0x0A3B2C, 0x86D9A5, 0xFFE08A), // emerald, mint
        .init(0x262523, 0xE9E3D7, 0xEE5A3E), // black, bone, red
        .init(0x0B3766, 0xF5D35A, 0xFFF6DC), // royal blue, yellow
    ]

    enum Setting: Int, CaseIterable { case condensed, wide, serif }
    enum PhotoLayout: Int, CaseIterable { case bleed, band, inset }
    enum Motif: Int, CaseIterable { case disc, arcs, quarters, halves }

    /// FNV-1a over the words on the sleeve; `Hasher` is seeded per launch.
    var seed: UInt64 {
        var value: UInt64 = 0xcbf29ce484222325
        for byte in [title, edition ?? "", artist ?? ""].joined(separator: "\u{1F}").precomposedStringWithCanonicalMapping.utf8 {
            value = (value ^ UInt64(byte)) &* 0x100000001b3
        }
        value ^= value >> 33; value = value &* 0xff51afd7ed558ccd; value ^= value >> 33
        return value
    }
    private func pick(_ shift: UInt64, _ count: Int) -> Int { Int((seed >> shift) % UInt64(count)) }
    var ink: Inks { Self.inks[pick(0, Self.inks.count)] }
    var setting: Setting { Setting(rawValue: pick(16, 3))! }
    var photoLayout: PhotoLayout { PhotoLayout(rawValue: pick(28, 3))! }
    var motif: Motif { Motif(rawValue: pick(40, 4))! }

    // MARK: Drawing

    /// The finished sleeve as JPEG data, or nil when a context can't be made. Safe off the main thread.
    func render(photo: CGImage?) -> Data? {
        guard let image = draw(photo: photo) else { return nil }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, [kCGImageDestinationLossyCompressionQuality: 0.88] as CFDictionary)
        return CGImageDestinationFinalize(destination) ? data as Data : nil
    }

    func draw(photo: CGImage?) -> CGImage? {
        let side = CGFloat(Self.side)
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: Self.side, height: Self.side, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        context.interpolationQuality = .high
        let inks = ink
        let margin: CGFloat = 72 // design-token: allow drawn on the 1024-pixel sleeve
        let full = CGRect(x: 0, y: 0, width: side, height: side)
        let column = side - margin * 2
        if let photo {
            // The words are at the top on every sleeve: cards and players print their own caption over
            // the foot of a cover.
            switch photoLayout {
            case .bleed:
                let words = layOut(width: column, height: side * 0.38, title: inks.light, name: inks.accent)
                let foot = side - margin - words.height
                let height = min(side, foot + side * 0.06).rounded()
                guard let toned = Self.duotone(photo, width: Self.side, height: Int(height), inks: inks) else { return nil }
                context.setFillColor(inks.dark.color)
                context.fill(full)
                context.draw(toned, in: CGRect(x: 0, y: 0, width: side, height: height))
                // The photo comes up out of the ink below the words.
                let shade = CGGradient(colorsSpace: space, colors: [inks.dark.alpha(1), inks.dark.alpha(0.55), inks.dark.alpha(0)] as CFArray,
                                       locations: [0, 0.4, 1])!
                context.drawLinearGradient(shade, start: CGPoint(x: 0, y: height), end: CGPoint(x: 0, y: height - side * 0.24),
                                           options: .drawsBeforeStartLocation)
                draw(words, x: margin, top: side - margin + 14, width: column, context: context)
            case .band:
                let words = layOut(width: column, height: side * 0.36 - 44, title: inks.dark, name: inks.dark)
                let band = max(side * 0.3, words.height + margin + 30)
                guard let toned = Self.duotone(photo, width: Self.side, height: Int(side - band), inks: inks) else { return nil }
                context.setFillColor(inks.light.color)
                context.fill(full)
                context.draw(toned, in: CGRect(x: 0, y: 0, width: side, height: side - band))
                draw(words, x: margin, top: side - (band - words.height) / 2, width: column, context: context)
            case .inset:
                let words = layOut(width: column, height: side * 0.34, title: inks.light, name: inks.accent)
                let height = side - max(side * 0.26, words.height + margin + 40)
                guard let toned = Self.duotone(photo, width: Int(side - margin), height: Int(height), inks: inks) else { return nil }
                context.setFillColor(inks.dark.color)
                context.fill(full)
                context.draw(toned, in: CGRect(x: margin, y: 0, width: side - margin, height: height))
                draw(words, x: margin, top: side - (side - height - words.height) / 2, width: column, context: context)
            }
        } else {
            let onLight = pick(52, 2) == 0
            let field = onLight ? inks.light : inks.dark
            let shape = onLight ? inks.dark : inks.light
            context.setFillColor(field.color)
            context.fill(full)
            drawMotif(shape, accent: inks.accent, context: context)
            let words = layOut(width: column, height: side * 0.42 - margin, title: shape, name: shape)
            draw(words, x: margin, top: side - margin + 14, width: column, context: context)
        }
        return context.makeImage()
    }

    /// The printed shape of a sleeve with no photo. It fills the lower part of the square and is
    /// what tells one such album from another at row size.
    private func drawMotif(_ ink: Ink, accent: Ink, context: CGContext) {
        let side = CGFloat(Self.side)
        let floor: CGFloat = motif == .quarters || motif == .halves ? 72 : 0 // design-token: allow drawn on the 1024-pixel sleeve
        context.saveGState()
        defer { context.restoreGState() }
        context.clip(to: CGRect(x: 0, y: floor, width: side, height: side * 0.53))
        context.setFillColor(ink.color)
        switch motif {
        case .disc:
            let radius = side * 0.36
            context.fillEllipse(in: CGRect(x: side * 0.60 - radius, y: side * 0.15 - radius, width: radius * 2, height: radius * 2))
            context.setFillColor(accent.color)
            context.fillEllipse(in: CGRect(x: side * 0.60 - 62, y: side * 0.15 - 62, width: 124, height: 124))
        case .arcs:
            context.setLineWidth(46)
            for ring in 0..<5 {
                context.setStrokeColor(ring == 2 ? accent.color : ink.color)
                let radius = side * 0.12 + CGFloat(ring) * 92
                context.strokeEllipse(in: CGRect(x: side - 72 - radius, y: floor - radius, width: radius * 2, height: radius * 2))
            }
        case .quarters:
            // Quarter circles in a four by two grid, each turned its own way.
            let cell: CGFloat = 220 // design-token: allow drawn on the 1024-pixel sleeve
            for tile in 0..<8 {
                let x = 72 + CGFloat(tile % 4) * cell, y = floor + CGFloat(tile / 4) * cell
                let turn = pick(3 + UInt64(tile) * 7, 4)
                context.saveGState()
                context.clip(to: CGRect(x: x, y: y, width: cell, height: cell))
                context.setFillColor(tile == pick(11, 8) ? accent.color : ink.color)
                let center = CGPoint(x: turn & 1 == 0 ? x : x + cell, y: turn & 2 == 0 ? y : y + cell)
                context.fillEllipse(in: CGRect(x: center.x - cell, y: center.y - cell, width: cell * 2, height: cell * 2))
                context.restoreGState()
            }
        case .halves:
            let radius = side * 0.215
            for column in 0..<2 {
                context.saveGState()
                let x = 72 + CGFloat(column) * radius * 2
                context.clip(to: CGRect(x: x, y: floor, width: radius * 2, height: side))
                context.setFillColor(column == 0 ? ink.color : accent.color)
                let y = column == 0 ? floor : floor + radius
                context.fillEllipse(in: CGRect(x: x, y: y - radius, width: radius * 2, height: radius * 2))
                context.restoreGState()
            }
        }
    }

    /// The photo, cropped from the top where faces are, printed from the dark ink to the light one.
    static func duotone(_ photo: CGImage, width: Int, height: Int, inks: Inks) -> CGImage? {
        guard let gray = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width,
                                   space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue),
              let target = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4,
                                     space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return nil }
        gray.interpolationQuality = .high
        let scale = max(CGFloat(width) / CGFloat(photo.width), CGFloat(height) / CGFloat(photo.height))
        let size = CGSize(width: CGFloat(photo.width) * scale, height: CGFloat(photo.height) * scale)
        let spare = size.height - CGFloat(height)
        gray.draw(photo, in: CGRect(x: (CGFloat(width) - size.width) / 2, y: -spare * 0.82, width: size.width, height: size.height))
        guard let source = gray.data?.assumingMemoryBound(to: UInt8.self),
              let output = target.data?.assumingMemoryBound(to: UInt8.self) else { return nil }
        let count = width * height
        var histogram = [Int](repeating: 0, count: 256)
        for index in 0..<count { histogram[Int(source[index])] += 1 }
        func level(_ share: Double) -> Double {
            var left = Int(Double(count) * share)
            for value in 0..<256 { left -= histogram[value]; if left < 0 { return Double(value) } }
            return 255
        }
        let black = level(0.02), white = max(level(0.98), black + 48)
        var table = [UInt8](repeating: 0, count: 256 * 3)
        for value in 0..<256 {
            let linear = min(1, max(0, (Double(value) - black) / (white - black)))
            let tone = linear * linear * (3 - 2 * linear) * 0.5 + linear * 0.5
            table[value * 3] = UInt8(255 * (inks.dark.red + (inks.light.red - inks.dark.red) * tone))
            table[value * 3 + 1] = UInt8(255 * (inks.dark.green + (inks.light.green - inks.dark.green) * tone))
            table[value * 3 + 2] = UInt8(255 * (inks.dark.blue + (inks.light.blue - inks.dark.blue) * tone))
        }
        for index in 0..<count {
            let entry = Int(source[index]) * 3
            output[index * 4] = table[entry]
            output[index * 4 + 1] = table[entry + 1]
            output[index * 4 + 2] = table[entry + 2]
            output[index * 4 + 3] = 255
        }
        return target.makeImage()
    }

    // MARK: Type

    private func font(_ size: CGFloat) -> CTFont {
        #if canImport(UIKit)
        switch setting {
        case .condensed: return UIFont.systemFont(ofSize: size, weight: .heavy, width: .condensed)
        case .wide: return UIFont.systemFont(ofSize: size, weight: .bold, width: .expanded)
        case .serif:
            let base = UIFont.systemFont(ofSize: size, weight: .bold).fontDescriptor
            return UIFont(descriptor: base.withDesign(.serif) ?? base, size: size)
        }
        #else
        switch setting {
        case .condensed: return NSFont.systemFont(ofSize: size, weight: .heavy, width: .condensed)
        case .wide: return NSFont.systemFont(ofSize: size, weight: .bold, width: .expanded)
        case .serif:
            let base = NSFont.systemFont(ofSize: size, weight: .bold).fontDescriptor
            return NSFont(descriptor: base.withDesign(.serif) ?? base, size: size) ?? .systemFont(ofSize: size, weight: .bold)
        }
        #endif
    }

    private static func smallFont(_ size: CGFloat) -> CTFont {
        #if canImport(UIKit)
        UIFont.systemFont(ofSize: size, weight: .semibold)
        #else
        NSFont.systemFont(ofSize: size, weight: .semibold)
        #endif
    }

    private static func text(_ string: String, font: CTFont, color: CGColor, leading: CGFloat) -> CFAttributedString {
        // Natural alignment and direction set a Hebrew or Arabic title from the right.
        var alignment = CTTextAlignment.natural, direction = CTWritingDirection.natural
        var multiple = leading, mode = CTLineBreakMode.byWordWrapping
        let style = withUnsafePointer(to: &alignment) { alignment in
            withUnsafePointer(to: &direction) { direction in
                withUnsafePointer(to: &multiple) { multiple in
                    withUnsafePointer(to: &mode) { mode in
                        CTParagraphStyleCreate([
                            .init(spec: .alignment, valueSize: MemoryLayout<CTTextAlignment>.size, value: alignment),
                            .init(spec: .baseWritingDirection, valueSize: MemoryLayout<CTWritingDirection>.size, value: direction),
                            .init(spec: .lineHeightMultiple, valueSize: MemoryLayout<CGFloat>.size, value: multiple),
                            .init(spec: .lineBreakMode, valueSize: MemoryLayout<CTLineBreakMode>.size, value: mode),
                        ], 4)
                    }
                }
            }
        }
        return CFAttributedStringCreate(nil, string as CFString, [
            kCTFontAttributeName: font, kCTForegroundColorAttributeName: color, kCTParagraphStyleAttributeName: style,
        ] as CFDictionary)
    }

    private static func height(_ text: CFAttributedString, width: CGFloat) -> CGFloat {
        ceil(CTFramesetterSuggestFrameSizeWithConstraints(CTFramesetterCreateWithAttributedString(text), CFRange(), nil,
            CGSize(width: width, height: .greatestFiniteMagnitude), nil).height)
    }

    /// The widest piece a line can't break inside: a word in English, a character in Japanese.
    private static func widestPiece(_ string: String, font: CTFont) -> CGFloat {
        let whole = string as CFString
        let tokenizer = CFStringTokenizerCreate(nil, whole, CFRange(location: 0, length: CFStringGetLength(whole)),
                                                kCFStringTokenizerUnitLineBreak, nil)
        // A short Japanese title stays on one line, so it never leaves one character on the next.
        if string.count <= 12, !string.contains(where: \.isWhitespace) {
            let line = CTLineCreateWithAttributedString(text(string, font: font, color: CGColor(gray: 0, alpha: 1), leading: 1))
            return CTLineGetTypographicBounds(line, nil, nil, nil)
        }
        var widest: CGFloat = 0
        while !CFStringTokenizerAdvanceToNextToken(tokenizer).isEmpty {
            let range = CFStringTokenizerGetCurrentTokenRange(tokenizer)
            let piece = ((string as NSString).substring(with: NSRange(location: range.location, length: range.length)))
                .trimmingCharacters(in: .whitespaces)
            let line = CTLineCreateWithAttributedString(text(piece, font: font, color: CGColor(gray: 0, alpha: 1), leading: 1))
            widest = max(widest, CTLineGetTypographicBounds(line, nil, nil, nil))
        }
        return widest
    }

    private struct Words {
        var blocks: [(text: CFAttributedString, height: CGFloat)]
        var height: CGFloat { blocks.reduce(0) { $0 + $1.height } }
    }

    /// The artist's name, the title as large as the space allows, and the edition, top to bottom.
    private func layOut(width: CGFloat, height: CGFloat, title titleInk: Ink, name nameInk: Ink) -> Words {
        // Arabic, Hebrew, Thai and the like carry marks above the line that Latin capitals don't.
        let isTall = title.unicodeScalars.contains { (0x0590...0x0FFF).contains($0.value) }
        let nameText = artist.map { Self.text($0, font: Self.smallFont(40), color: nameInk.color, leading: 1) }
        let editionText = edition.map { Self.text($0, font: Self.smallFont(38), color: titleInk.color, leading: 1) }
        let nameHeight: CGFloat = nameText == nil ? 0 : isTall ? 84 : 62 // design-token: allow drawn on the 1024-pixel sleeve
        let editionHeight = editionText.map { min(Self.height($0, width: width), 96) + 16 } ?? 0
        let room = height - nameHeight - editionHeight
        let leading: CGFloat = isTall ? 1 : 0.9 // design-token: allow drawn on the 1024-pixel sleeve
        var size: CGFloat = 230 // design-token: allow drawn on the 1024-pixel sleeve
        var text = Self.text(title, font: font(size), color: titleInk.color, leading: leading)
        while size > 50, Self.widestPiece(title, font: font(size)) > width || Self.height(text, width: width) > room {
            size -= 6
            text = Self.text(title, font: font(size), color: titleInk.color, leading: leading)
        }
        var words = Words(blocks: [])
        if let nameText { words.blocks.append((nameText, nameHeight)) }
        words.blocks.append((text, min(Self.height(text, width: width), room)))
        if let editionText { words.blocks.append((editionText, editionHeight)) }
        return words
    }

    private func draw(_ words: Words, x: CGFloat, top: CGFloat, width: CGFloat, context: CGContext) {
        var top = top
        for (index, block) in words.blocks.enumerated() {
            let isEdition = edition != nil && index == words.blocks.count - 1
            let start = isEdition ? top - 16 : top
            // Room below for descenders; a line that still doesn't fit is left off whole.
            let path = CGPath(rect: CGRect(x: x, y: start - block.height - 20, width: width, height: block.height + 20), transform: nil)
            let frame = CTFramesetterCreateFrame(CTFramesetterCreateWithAttributedString(block.text), CFRange(), path, nil)
            CTFrameDraw(frame, context)
            top -= block.height
        }
    }
}
