#if os(iOS) || os(macOS)
import SwiftUI

enum DulcetEQ {
    static let key = "dulcet.equalizer"
    static let changed = Notification.Name("dulcet.equalizer.changed")

    // dB at 32, 64, 125, 250, 500 Hz and 1, 2, 4, 8, 16 kHz.
    static let presets: [(name: String, bands: [Double])] = [
        ("Acoustic", [5.0, 4.9, 3.95, 1.05, 2.15, 1.75, 3.5, 4.1, 3.55, 2.15]),
        ("Classical", [4.75, 3.75, 3.0, 2.5, -1.5, -1.5, 0.0, 2.25, 3.25, 3.75]),
        ("Dance", [3.57, 6.55, 4.99, 0.0, 1.92, 3.65, 5.15, 4.54, 3.59, 0.0]),
        ("Deep", [4.95, 3.55, 1.75, 1.0, 2.85, 2.5, 1.45, -2.15, -3.55, -4.6]),
        ("Electronic", [4.25, 3.8, 1.2, 0.0, -2.15, 2.25, 0.85, 1.25, 3.95, 4.8]),
        ("Flat", [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]),
        ("Hip Hop", [5.0, 4.25, 1.5, 3.0, -1.0, -1.0, 1.5, -0.5, 2.0, 3.0]),
        ("Increase Bass", [5.5, 4.25, 3.5, 2.5, 1.25, 0.0, 0.0, 0.0, 0.0, 0.0]),
        ("Jazz", [4.0, 3.0, 1.5, 2.25, -1.5, -1.5, 0.0, 1.5, 3.0, 3.75]),
        ("Latin", [4.5, 3.0, 0.0, 0.0, -1.5, -1.5, -1.5, 0.0, 3.0, 4.5]),
        ("Loudness", [6.0, 4.0, 0.0, 0.0, -2.0, 0.0, -1.0, -5.0, 5.0, 1.0]),
        ("Lounge", [-3.0, -1.5, -0.5, 1.5, 4.0, 2.5, 0.0, -1.5, 2.0, 1.0]),
        ("Piano", [3.0, 2.0, 0.0, 2.5, 3.0, 1.5, 3.5, 4.5, 3.0, 3.5]),
        ("Pop", [-1.5, -1.0, 0.0, 2.0, 4.0, 4.0, 2.0, 0.0, -1.0, -1.5]),
        ("R&B", [2.62, 6.92, 5.65, 1.33, -2.19, -1.5, 2.32, 2.65, 3.0, 3.75]),
        ("Reduce Bass", [-5.5, -4.25, -3.5, -2.5, -1.25, 0.0, 0.0, 0.0, 0.0, 0.0]),
        ("Rock", [5.0, 4.0, 3.0, 1.5, -0.5, -1.0, 0.5, 2.5, 3.5, 4.5]),
        ("Small Speakers", [5.5, 4.25, 3.5, 2.5, 1.25, 0.0, -1.25, -2.5, -3.5, -4.25]),
        ("Spoken Word", [-3.46, -0.47, 0.0, 0.69, 3.46, 4.61, 4.84, 4.28, 2.54, 0.0]),
        ("Treble Booster", [0.0, 0.0, 0.0, 0.0, 0.0, 1.25, 2.5, 3.5, 4.25, 5.5]),
        ("Treble Reducer", [0.0, 0.0, 0.0, 0.0, 0.0, -1.25, -2.5, -3.5, -4.25, -5.5]),
        ("Vocal Booster", [-1.5, -3.0, -3.0, 1.5, 3.75, 3.75, 3.0, 1.5, 0.0, -1.5]),
    ]

    // Each DSP row ends with the additional trim measured on music (§12.15).
    static let values = presets.flatMap { preset -> [Double] in
        let trim: Double = switch preset.name {
        case "Dance": 0.35
        case "R&B": 0.25
        default: 0
        }
        return preset.bands + [trim]
    }

    private static let previousNames = [
        "Hip-Hop": "Hip Hop",
        "Increase Treble": "Treble Booster",
        "Reduce Treble": "Treble Reducer",
        "Increase Vocals": "Vocal Booster",
    ]

    static func index(_ name: String) -> Int {
        presets.firstIndex { $0.name == (previousNames[name] ?? name) }.map { $0 + 1 } ?? 0
    }

    static func saved(in defaults: UserDefaults = .standard) -> Int {
        index(defaults.string(forKey: key) ?? "")
    }

    static func label(_ name: String) -> String {
        let selected = index(name)
        return selected == 0 ? DulcetStrings.controlOff : presets[selected - 1].name
    }
}

struct DulcetEQRow: View {
    @AppStorage(DulcetEQ.key) private var selection = ""
    #if os(macOS)
    @State private var showingEQ = false
    #endif

    var body: some View {
        #if os(macOS)
        Button { showingEQ = true } label: {
            HStack {
                LabeledContent(DulcetStrings.equalizer, value: DulcetEQ.label(selection))
                Image(systemName: "chevron.right").dulcetForeground(.secondaryTextOnWindow)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .sheet(isPresented: $showingEQ) {
            VStack {
                Text(DulcetStrings.equalizer).font(.headline)
                DulcetEQPage()
                Button(DulcetStrings.close) { showingEQ = false }.keyboardShortcut(.defaultAction)
            }
            .padding(DulcetSpacing.md)
            .frame(width: DulcetMetrics.macFormMaxWidth, height: DulcetSettingsView.accountPaneHeight(on: NSScreen.main))
        }
        #else
        NavigationLink { DulcetEQPage() } label: {
            LabeledContent(DulcetStrings.equalizer, value: DulcetEQ.label(selection))
        }
        #endif
    }
}

struct DulcetEQPage: View {
    @AppStorage(DulcetEQ.key) private var selection = ""

    var body: some View {
        Form {
            Section {
                ForEach([""] + DulcetEQ.presets.map(\.name), id: \.self) { name in
                    let selected = DulcetEQ.index(selection) == DulcetEQ.index(name)
                    Button {
                        selection = name
                        NotificationCenter.default.post(name: DulcetEQ.changed, object: name)
                    } label: {
                        HStack {
                            Text(verbatim: DulcetEQ.label(name)).dulcetForeground(.primaryTextOnWindow)
                            Spacer()
                            if selected { Image(systemName: "checkmark").dulcetForeground(.accentIconOnWindow) }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            } footer: {
                DulcetSettingNote(DulcetStrings.equalizerFootnote)
            }
        }
        #if os(macOS)
        .formStyle(.grouped)
        #else
        .dulcetNavigationTitle(DulcetStrings.equalizer)
        .modifier(DulcetAccountSheetClose(pushed: true))
        #endif
    }
}
#endif
