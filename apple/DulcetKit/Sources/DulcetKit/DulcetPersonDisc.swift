import SwiftUI

/// Someone in a playlist that several people share.
public struct DulcetPerson: Sendable, Hashable, Identifiable, Codable {
    public let id: String
    public let name: String
    /// The person looking at it.
    public let isMe: Bool

    public init(id: String, name: String, isMe: Bool) {
        self.id = id
        self.name = name
        self.isMe = isMe
    }
}

/// A person as a disc with an initial: a blue Y for the one looking, everybody else in a color of their own,
/// the same on every device. It says nothing to VoiceOver; the row or button around it names the person.
struct DulcetPersonDisc: View {
    let person: DulcetPerson
    let size: CGFloat

    var body: some View {
        let hue = DulcetPersonHue(of: person)
        Text(initial)
            .font(.system(size: size * DulcetMetrics.personInitialShare, weight: .bold))
            .dulcetForeground(hue.pair)
            .frame(width: size, height: size)
            .background(hue.disc, in: .circle)
            .accessibilityHidden(true)
    }

    private var initial: String {
        String((person.isMe ? DulcetStrings.you : person.name).trimmingCharacters(in: .whitespaces).prefix(1)).uppercased()
    }
}

/// The colors of the discs. Blue is only ever the person looking.
enum DulcetPersonHue: Int, CaseIterable {
    case blue, green, orange, purple, pink, teal

    init(of person: DulcetPerson) {
        // Swift's own hash changes with every launch, and two people of the same name have different ids.
        let key = person.id.isEmpty ? person.name : person.id
        let hash = key.utf8.reduce(UInt32(2_166_136_261)) { ($0 ^ UInt32($1)) &* 16_777_619 }
        self = person.isMe ? .blue : Self(rawValue: 1 + Int(hash % UInt32(Self.allCases.count - 1))) ?? .green
    }

    var pair: DulcetRegisteredContrastPair {
        switch self {
        case .blue: .initialOnBlueDisc
        case .green: .initialOnGreenDisc
        case .orange: .initialOnOrangeDisc
        case .purple: .initialOnPurpleDisc
        case .pink: .initialOnPinkDisc
        case .teal: .initialOnTealDisc
        }
    }

    var disc: Color {
        switch self {
        case .blue: DulcetContrastColor.person("Blue", light: 0xD5DCF3, dark: 0x24325C)
        case .green: DulcetContrastColor.person("Green", light: 0xCFE3D6, dark: 0x234A35)
        case .orange: DulcetContrastColor.person("Orange", light: 0xF3D9C6, dark: 0x5A3418)
        case .purple: DulcetContrastColor.person("Purple", light: 0xE2D6F3, dark: 0x3E2A5C)
        case .pink: DulcetContrastColor.person("Pink", light: 0xF5D4E0, dark: 0x5C243C)
        case .teal: DulcetContrastColor.person("Teal", light: 0xCBE5E9, dark: 0x184650)
        }
    }

    var letter: Color {
        switch self {
        case .blue: DulcetContrastColor.person("BlueLetter", light: 0x26409A, dark: 0xC3D4FF)
        case .green: DulcetContrastColor.person("GreenLetter", light: 0x1D4A30, dark: 0xC4ECD3)
        case .orange: DulcetContrastColor.person("OrangeLetter", light: 0x6A3410, dark: 0xFFD9BD)
        case .purple: DulcetContrastColor.person("PurpleLetter", light: 0x4E2A82, dark: 0xDFCCFF)
        case .pink: DulcetContrastColor.person("PinkLetter", light: 0x801C48, dark: 0xFFCDDF)
        case .teal: DulcetContrastColor.person("TealLetter", light: 0x104C58, dark: 0xBAEBF3)
        }
    }
}
