#if os(tvOS)
import SwiftUI

/// Where a television connects a streaming service: the person's phone does it, as it has the keyboard and the service's own page.
/// The square leads there, and the television goes on by itself.
struct DulcetTVConnectService: View {
    @Environment(DulcetPresentationStore.self) private var store
    private var hint: DulcetServiceHint { store.serviceHint }

    var body: some View {
        HStack(spacing: DulcetSpacing.xxl) {
            VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                DulcetServiceHintCovers(songs: Array(hint.songs.prefix(3)), size: 160, overlap: 44)
                Text(DulcetStrings.serviceHintStations)
                    .font(.title2.weight(.bold))
                    .accessibilityAddTraits(.isHeader)
                if let line = DulcetStrings.serviceNames(hint.offered, most: 3) {
                    Text(line).font(.headline).dulcetForeground(.secondaryTextOnWindow)
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            VStack(spacing: DulcetSpacing.sm) {
                DulcetJoinQR(text: DulcetServicesLink.text(for: store), side: DulcetMetrics.servicesSquareSize, label: DulcetStrings.streamingSquare)
                    .padding(.bottom, DulcetSpacing.sm)
                Text(DulcetStrings.streamingWithPhone).font(.headline)
                Text(DulcetStrings.streamingOnPhone).font(.caption).dulcetForeground(.secondaryTextOnWindow)
            }
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity)
        }
        .dulcetForeground(.primaryTextOnWindow)
        .padding(.horizontal, DulcetSpacing.xxl)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // The remote has to rest somewhere, or Back would leave the app.
        .focusable()
        .focusEffectDisabled()
        .background(Color.dulcetWindow, ignoresSafeAreaEdges: .all)
        .onExitCommand { hint.isConnecting = false }
        .staysOn()
        // Connected on the phone: the page goes, and what plays goes on with a new song.
        .task {
            while !Task.isCancelled {
                await store.librarySession?.streamingServices?.refresh()
                try? await Task.sleep(for: .seconds(4))
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.services.square")
    }
}

/// The hint on the cover of a television's player. It has no way to close it: it goes with the next song, and rests for the day.
struct DulcetTVServiceHint: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var hint: DulcetServiceHint { store.serviceHint }

    var body: some View {
        ZStack {
            if hint.isShown {
                VStack(spacing: DulcetSpacing.md) {
                    HStack(spacing: DulcetSpacing.md) {
                        DulcetServiceHintCovers(songs: Array(hint.songs.prefix(3)), size: 92, overlap: 28)
                        Text(DulcetStrings.serviceHintStation)
                            .font(.callout.weight(.semibold))
                            .dulcetForeground(.primaryTextOnArtworkTint)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    Button { hint.connect() } label: {
                        Text(DulcetStrings.serviceHintConnect).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(DulcetTVActionButtonStyle())
                    .accessibilityIdentifier("dulcet.service-hint.connect")
                }
                .padding(DulcetSpacing.md)
                .background {
                    let shape = RoundedRectangle(cornerRadius: DulcetMetrics.serviceHintCornerRadius, style: .continuous)
                    shape.fill(.ultraThinMaterial).overlay { shape.fill(Color.black.opacity(0.6)) }
                }
                .padding(DulcetSpacing.sm)
                .environment(\.colorScheme, .dark)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("dulcet.service-hint")
            }
        }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : .snappy, value: hint.isShown)
    }
}
#endif
