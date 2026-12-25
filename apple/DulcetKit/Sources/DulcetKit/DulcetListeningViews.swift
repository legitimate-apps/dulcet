#if os(iOS) || os(macOS)
import SwiftUI

/// Opens the system's page for inviting people (the share sheet on iPhone and iPad), or leaves the session.
struct DulcetListenTogetherMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack

    var body: some View {
        if let listening = store.listenTogether {
            if listening.isOn {
                Button(DulcetStrings.stopListening, systemImage: "shareplay.slash") { listening.leave() }
                    .accessibilityIdentifier("dulcet.listen.leave")
            } else if track.streamed == nil {
#if os(macOS)
                Button(DulcetStrings.listenTogether, systemImage: "shareplay") { listening.invite(for: track) }
                    .accessibilityIdentifier("dulcet.listen.start")
#else
                if let activity = listening.activity(for: track) {
                    ShareLink(item: activity, preview: SharePreview(track.title)) {
                        Label(DulcetStrings.listenTogether, systemImage: "shareplay")
                    }
                    .accessibilityIdentifier("dulcet.listen.start")
                }
#endif
            }
        }
    }
}

/// Above the title while a session is on: how many listen, or why nothing sounds here.
struct DulcetListeningLine: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        if let listening = store.listenTogether, listening.isOn {
            Group {
                if let title = listening.missingTitle {
                    VStack(alignment: .leading, spacing: 0) {
                        Text(DulcetStrings.listenMissing(title))
                        // At the largest text it would push Play off a small screen.
                        if listening.rejoinsWithNext, !dynamicTypeSize.isAccessibilitySize { Text(DulcetStrings.listenRejoins) }
                    }
                } else {
                    Menu {
                        Button(DulcetStrings.stopListening, systemImage: "shareplay.slash") { listening.leave() }
                    } label: {
                        Label(listening.listeners > 1 ? DulcetStrings.listening(withOthers: listening.listeners - 1) : DulcetStrings.listenAlone,
                              systemImage: "shareplay")
                    }
                    .menuStyle(.button)
                    .menuIndicator(.hidden)
                    .buttonStyle(.plain)
                    .dulcetHoverEffect()
                }
            }
            .font(.footnote.weight(.medium))
            .lineLimit(3)
            .multilineTextAlignment(.leading)
            .fixedSize(horizontal: false, vertical: true)
            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
            .dulcetForeground(.secondaryTextOnWindow)
            .accessibilityIdentifier("dulcet.listen.line")
        }
    }
}
#endif
