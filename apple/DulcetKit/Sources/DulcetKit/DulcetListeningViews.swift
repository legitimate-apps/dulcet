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

    var body: some View {
        if let listening = store.listenTogether, listening.isOn {
            Menu {
                Button(DulcetStrings.stopListening, systemImage: "shareplay.slash") { listening.leave() }
            } label: {
                Label(listening.missingTitle.map(DulcetStrings.listenMissing) ?? listening.company, systemImage: "shareplay")
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .buttonStyle(.plain)
            .dulcetHoverEffect()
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

extension DulcetListening {
    var company: String { listeners > 1 ? DulcetStrings.listening(withOthers: listeners - 1) : DulcetStrings.listenAlone }
}

/// What the player's places say while a group listens and no song of it is here to show.
struct DulcetGroupWait {
    let title: String
    let line: String?
    let isWorking: Bool
}

extension DulcetPresentationStore {
    /// Nil while there is a song to show, or no group.
    var groupWait: DulcetGroupWait? {
        guard !showsOwnPlayer, let listening = listenTogether, listening.isOn else { return nil }
        return switch listening.waiting {
        case let .lookingForSong(title): .init(title: title, line: listening.company, isWorking: true)
        case let .server(title): .init(title: title, line: connectionTrouble ?? DulcetStrings.listenNoAnswer, isWorking: true)
        case let .missing(title): .init(title: title, line: DulcetStrings.listenNotHere, isWorking: false)
        case .queue, nil: .init(title: DulcetPlaybackStrings.listeningTogether, line: listening.company, isWorking: listening.listeners > 1)
        }
    }
}

/// In the cover's place.
struct DulcetGroupWaitCover: View {
    let wait: DulcetGroupWait
    let size: CGFloat

    var body: some View {
        RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: size), style: .continuous)
            .fill(Color.dulcetControl)
            .frame(width: size, height: size)
            .overlay {
                if wait.isWorking {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "shareplay").dulcetForeground(.secondaryTextOnControl)
                }
            }
            .accessibilityHidden(true)
    }
}

struct DulcetLeaveGroupButton: View {
    @Environment(DulcetPresentationStore.self) private var environmentStore: DulcetPresentationStore?
    var store: DulcetPresentationStore?

    var body: some View {
        Button(DulcetStrings.leaveListening) { (store ?? environmentStore)?.listenTogether?.leave() }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
            .fixedSize()
            .accessibilityLabel(DulcetStrings.stopListening)
            .accessibilityIdentifier("dulcet.listen.wait.leave")
    }
}

/// The open player, while a group listens and no song of it is here to show.
struct DulcetGroupWaitPage: View {
    let wait: DulcetGroupWait

    var body: some View {
        DulcetStateMessage(symbol: "shareplay", title: wait.title, message: wait.line, accessibilityIdentifier: "dulcet.listen.wait") {
            DulcetLeaveGroupButton().controlSize(.large)
        }
        .dulcetNavigationTitle(DulcetStrings.nowPlaying)
    }
}
#endif
