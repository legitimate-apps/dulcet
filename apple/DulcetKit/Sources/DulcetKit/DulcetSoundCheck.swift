import Foundation

/// Device-wide, independent of the signed-in library. Missing defaults read as false.
public enum DulcetSoundCheckSetting {
    public static let key = "dulcet.soundCheck"
    public static let didChange = Notification.Name("dulcet.soundCheck.didChange")
    public static var isEnabled: Bool { UserDefaults.standard.bool(forKey: key) }
}

#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

struct DulcetSoundCheckSection: View {
    @AppStorage(DulcetSoundCheckSetting.key) private var enabled = false

    private func update(_ value: Bool) {
        enabled = value
        NotificationCenter.default.post(name: DulcetSoundCheckSetting.didChange, object: nil)
    }

    var body: some View {
#if os(tvOS)
        DulcetTVFormSection(footnote: DulcetStrings.soundCheckFootnote) {
            Button { update(!enabled) } label: {
                DulcetTVFormRowLabel(
                    title: DulcetStrings.soundCheck,
                    value: enabled ? DulcetStrings.controlOn : DulcetStrings.controlOff
                )
            }
            .accessibilityIdentifier("dulcet.sound-check")
        }
#else
        Section {
            Toggle(DulcetStrings.soundCheck, isOn: Binding(get: { enabled }, set: update))
                .accessibilityIdentifier("dulcet.sound-check")
        } footer: {
            DulcetSettingNote(DulcetStrings.soundCheckFootnote)
        }
        Section { DulcetEQRow() }
#endif
    }
}
#endif
