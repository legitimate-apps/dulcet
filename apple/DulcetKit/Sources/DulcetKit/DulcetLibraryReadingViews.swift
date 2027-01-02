#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

// The library the reader draws (spec §16.18, the Apple paragraph), on every Apple destination.
//
// Each screen opens one window while it is visible and closes it when it is not. What a screen
// says about its content -- how old it is, whether the list is whole, what cannot play offline --
// comes from `DulcetReaderCopy`, so no two screens word the same state differently. "Try Again"
// is always the reconnect, never a screen's own re-read (§16.14).

private struct DulcetAccountMessageShownKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    var dulcetAccountMessageShown: Bool {
        get { self[DulcetAccountMessageShownKey.self] }
        set { self[DulcetAccountMessageShownKey.self] = newValue }
    }
}

// MARK: - A screen's window

/// Opens a window for `query` while on screen and hands it to `content`.
struct DulcetReaderScreen<Content: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    private let query: DulcetLibraryQuery
    private let content: (DulcetLibraryWindowModel) -> Content
    private let showsDestinationStatus: Bool

    init(query: DulcetLibraryQuery, showsDestinationStatus: Bool = false, @ViewBuilder content: @escaping (DulcetLibraryWindowModel) -> Content) {
        self.query = query
        self.content = content
        self.showsDestinationStatus = showsDestinationStatus
    }

    var body: some View {
        DulcetReaderScreenBody(query: query, session: store.librarySession, showsDestinationStatus: showsDestinationStatus, content: content)
    }
}

/// Apart from the screen, so its reader can start with the rows the page last showed: given to it only as
/// the page appears, they had the page laid out twice, first empty.
private struct DulcetReaderScreenBody<Content: View>: View {
    @Environment(DulcetPresentationStore.self) private var store
    @State private var model: DulcetLibraryWindowModel
    @Environment(\.dulcetAccountMessageShown) private var accountMessageShown
    private let content: (DulcetLibraryWindowModel) -> Content
    private let showsDestinationStatus: Bool

    init(query: DulcetLibraryQuery, session: DulcetLibrarySession?, showsDestinationStatus: Bool, content: @escaping (DulcetLibraryWindowModel) -> Content) {
        let model = DulcetLibraryWindowModel(query: query)
#if !os(tvOS)
        if let session { model.startWhereLeft(in: session) }
#endif
        _model = State(initialValue: model)
        self.content = content
        self.showsDestinationStatus = showsDestinationStatus
    }

    var body: some View {
        dulcetFocusReachable(content(model))
            .environment(\.dulcetAccountMessageShown, accountMessageShown ||
                (showsDestinationStatus && !model.query.isDownloaded &&
                    store.readerConnectionIndicator(serverReadFailed: model.window?.freshness.isConnectionFailure == true) != nil))
            .dulcetPageStatus(keepsRoom: showsDestinationStatus) {
                if showsDestinationStatus {
                    DulcetReaderStatusView(window: model.window, localCollection: model.query.isDownloaded)
#if os(tvOS)
                        .focusSection()
#endif
                }
            }
            .onAppear(perform: open)
            .onDisappear { model.close() }
            .dulcetMacRefresh { store.librarySession?.reconnect() }
            // A different account's reader: the rows go, and the screen reads again.
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in open() }
    }

    private func open() {
        guard let session = store.librarySession else { return }
        model.open(in: session)
    }

    /// The status's Try Again sits above and left of a narrow page such as Add to Playlist's rows.
    /// The focus engine moves only to what lies in the pressed direction, so neither Down nor Right
    /// left that button (OBSERVED in the offline chooser). As a section, the page answers from there.
    @ViewBuilder private func dulcetFocusReachable(_ page: Content) -> some View {
#if os(tvOS)
        if showsDestinationStatus { page.focusSection() } else { page }
#else
        page
#endif
    }
}

extension View {
    /// Reports a row's visibility, which is how a window learns its viewport and extends.
    func dulcetReaderRow(_ index: Int, in model: DulcetLibraryWindowModel) -> some View {
        modifier(DulcetReaderRowReport(
            index: index,
            id: model.rowID(at: index),
            measures: (model.window?.leadingOffset ?? 0) > 0,
            model: model
        ))
    }
}

private struct DulcetReaderRowReport: ViewModifier {
    let index: Int
    let id: DulcetProviderItemID?
    /// Only while rows can arrive above this one, which the list must then hold in place.
    let measures: Bool
    let model: DulcetLibraryWindowModel

    func body(content: Content) -> some View {
        content
            .onAppear { model.rowAppeared(index, id: id) }
            .onDisappear { model.rowDisappeared(id: id) }
            .onGeometryChange(for: CGRect?.self) { [measures] in
                measures ? $0.frame(in: .global) : nil
            } action: {
                model.rowMoved(id: id, to: $0)
            }
    }
}

/// Scrolls a page's list where its window asks: to a letter, or to hold its place.
private struct DulcetListAnchoring: ViewModifier {
    let model: DulcetLibraryWindowModel?
    let proxy: ScrollViewProxy
#if os(iOS)
    @Environment(\.dulcetPadChoice) private var choice
#endif

    func body(content: Content) -> some View {
        content
#if os(iOS)
            .onChange(of: choice?.returnsTo, initial: true) { _, artist in
                guard let choice, let artist else { return }
                Task { @MainActor in
                    // The rows can still be on their way in; a second look finds them laid out.
                    for delay in [0, 100] {
                        if delay == 0 { await Task.yield() } else { try? await Task.sleep(for: .milliseconds(delay)) }
                        proxy.scrollTo(artist, anchor: .center)
                    }
                    if choice.returnsTo == artist { choice.returnsTo = nil }
                }
            }
#endif
            // Screen coordinates: a named space on a `List` ignores the bar above it.
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { model?.listFrame = $0 }
            .onChange(of: model?.anchorRequest) { _, request in
                guard let model, let request else { return }
                scroll(to: request)
                // The rows around the anchor can arrive with the request. A list that has not laid
                // them out yet stops somewhere else, so look again once it has.
                Task { @MainActor in
                    for delay in [0, 60, 60] {
                        if delay == 0 { await Task.yield() } else { try? await Task.sleep(for: .milliseconds(delay)) }
                        guard model.anchorRequest == request else { return }
                        // Holding a place never pulls back a list the person is scrolling.
                        let landed = model.distance(from: request)
                        if let landed, landed.points <= (request.isChosen ? 1 : landed.rowHeight) { continue }
                        scroll(to: request)
                    }
                }
            }
    }

    private func scroll(to request: DulcetListAnchorRequest) {
        let anchor: UnitPoint = switch request.alignment {
        case .top: .top
        case .middle: .center
        case .bottom: .bottom
        }
        proxy.scrollTo(request.id, anchor: anchor)
#if os(iOS)
        // A chosen letter shows its heading; where the row has none this finds nothing and stays.
        if request.isChosen, request.alignment == .top {
            proxy.scrollTo(DulcetLetteredRow.HeadingID(item: request.id), anchor: .top)
        }
#endif
    }
}

// MARK: - What a screen says about itself

/// Retry for any reader screen: the reconnect for a connected account; for one not connected in
/// this launch, the account's Reconnect.
@MainActor
func dulcetReaderRetry(_ store: DulcetPresentationStore) {
    guard let session = store.librarySession else { return }
    if session.mode == .deviceOnly {
        store.reconnectAccount()
    } else {
        session.reconnect()
    }
}

/// The lines above a list: its age and why, whether it is whole, and whether it is sorted on
/// this device. Nothing at all for live, complete content.
struct DulcetReaderStatusView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetAccountMessageShown) private var accountMessageShown
    let window: DulcetLibraryWindow?
    var localCollection = false

    var body: some View {
        let plan = DulcetReaderCopy.statusPlan(
            window: window,
            indicator: store.readerConnectionIndicator(serverReadFailed: window?.freshness.isConnectionFailure == true),
            accountMessageShown: accountMessageShown,
            localCollection: localCollection,
            reconnectAvailable: reconnectAvailable)
        if let indicator = plan.indicator {
            DulcetConnectionStatus(indicator: indicator, identifier: "dulcet.reader.status.connection",
                retry: { dulcetReaderRetry(store) }, accountBannerStyle: .page)
        } else if !plan.isEmpty {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                ForEach(plan.lines, id: \.self) { line in
                    Text(line)
                        .font(.footnote)
                        .dulcetForeground(DulcetAccountBannerStyle.page == .floating ? .primaryTextOnRegularMaterial : .secondaryTextOnWindow)
                        .lineLimit(nil)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if plan.offersRetry { DulcetReaderRetryButton() }
            }
            .frame(maxWidth: DulcetAccountBannerStyle.page == .floating ? nil : .infinity, alignment: .leading)
            .accessibilityElement(children: .contain)
            .modifier(DulcetAccountBannerFrame(style: .page))
            .accessibilityIdentifier("dulcet.reader.status")
        }
    }

    /// Whether a reconnect is worth offering for a stale or partial page: with the network down
    /// there is nothing to retry until it returns.
    private var reconnectAvailable: Bool {
        store.librarySession?.isDeviceOffline != true
    }
}

struct DulcetReaderRetryButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    private let openAccount = DulcetAccountOpener()

    var body: some View {
        let isRefused = store.offersSignOutWhileRefused
        Button(
            !isRefused ? DulcetStrings.readerTryAgain : store.isDemoGuest ? DulcetStrings.demoEnd : DulcetStrings.signInAgain,
            systemImage: isRefused ? "person.crop.circle" : "arrow.clockwise"
        ) {
            if isRefused { openAccount(store) } else { dulcetReaderRetry(store) }
        }
#if os(tvOS)
        .buttonStyle(.bordered)
#else
        .buttonStyle(.bordered)
        .controlSize(.small)
#endif
        .disabled(store.accountIsConnecting)
        .accessibilityIdentifier("dulcet.reader.retry")
    }
}

/// What a screen shows instead of content it does not have -- never a spinner (§16.14).
struct DulcetReaderUnavailableView: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetAccountMessageShown) private var accountMessageShown
    let reason: DulcetReaderUnavailableReason
    let subject: DulcetReaderCopy.Subject

    /// The connection itself, on iPhone and iPad: a page with nothing to show says it with Try
    /// Again, and no notice floats over it.
    private var connection: DulcetConnectionIndicator? {
#if os(iOS)
        let indicator = store.readerConnectionIndicator(serverReadFailed: reason.isConnectionFailure)
        return reason.isConnectionFailure || indicator?.opensAccount == true ? indicator : nil
#else
        nil
#endif
    }

    var body: some View {
        let connection = connection
        VStack(spacing: DulcetSpacing.sm) {
            Image(systemName: connection?.symbol ?? (reason == .gone ? "questionmark.folder" : "icloud.slash"))
                .font(.system(size: 32, weight: .medium))
                .dulcetForeground(.secondaryTextOnWindow)
                .accessibilityHidden(true)
            Text(connection?.title ?? DulcetReaderCopy.unavailableLine(reason, subject: subject))
                .font(.body)
                .multilineTextAlignment(.center)
                .lineLimit(nil)
                .fixedSize(horizontal: false, vertical: true)
                .dulcetForeground(.primaryTextOnWindow)
            if let connection {
                if connection.offersRetry, connection.cause != .demoEnded { DulcetReaderRetryButton() }
                if store.isDemoGuest { DulcetDemoEndButton(store: store) }
            } else if offersRetry {
                DulcetReaderRetryButton()
                    .dulcetTakesFocusOnArrival()
            }
        }
        .padding(DulcetSpacing.lg)
        .frame(maxWidth: 480)
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dulcet.reader.unavailable")
#if os(iOS)
        .onAppear { store.connectionNotice.emptyPages += 1 }
        .onDisappear { store.connectionNotice.emptyPages -= 1 }
#endif
    }

    private var offersRetry: Bool {
        guard reason != .gone, !accountMessageShown else { return false }
#if os(tvOS)
        return store.librarySession?.isDeviceOffline != true
#else
        return !reason.isConnectionFailure && store.readerConnectionIndicator() == nil
#endif
    }
}

extension DulcetPresentationStore {
    func readerConnectionIndicator(serverReadFailed: Bool = false) -> DulcetConnectionIndicator? {
        // The snapshot is read only while the account has failed: read always, a change of songs would draw every page again.
        if accountFailed, offersSignOutWhileRefused, case let .failed(failure) = snapshot.accountConnection { return .init(cause: isDemoGuest ? .demoEnded : failure.kind == .deviceRemoved ? .deviceRemoved : .signInRefused) }
        // §16.14: a try nobody asked for says nothing new. At a server that never answers it lasts as long as the wait before it.
        return librarySession?.connectionIndicator(connecting: accountIsConnecting && quietReconnectServerName == nil,
            serverReadFailed: serverReadFailed)
    }
}

extension DulcetPresentationStore {
    /// Why nothing comes from the server, while nothing does. A sign-in still on its way is no trouble yet.
    var connectionTrouble: String? {
        let indicator = readerConnectionIndicator(serverReadFailed: librarySession?.serverIsAway == true)
        return indicator?.cause == .connecting ? nil : indicator?.title
    }
    /// Why a song didn't play, when it wasn't the song.
    var playbackFailureReason: String? { snapshot.playbackFailed ? connectionTrouble : nil }

    /// Whether a cover that isn't on the device can come now. Covers that failed are asked for again once it can.
    var coversArrive: Bool {
        accountConnected && librarySession?.isOnline != false && librarySession?.serverIsAway != true
    }
}

/// The common connection message. A different or withdrawn cause cancels the pending
/// presentation, and a confirmed loss of the device's path has already waited in the session.
/// A line already on screen changes its words at once.
struct DulcetConnectionStatus: View {
    let indicator: DulcetConnectionIndicator?
    var identifier = "dulcet.destination.status"
    var retryIdentifier = "dulcet.reader.retry"
    let retry: () -> Void
    var accountBannerStyle: DulcetAccountBannerStyle? = nil
    var freshness: String? = nil
    var offlineTitle: String? = nil
    /// Something was just asked of the server, as a search is: a server that is away is said again.
    var asksServer = false
    @State private var isShown = false
    @Environment(DulcetPresentationStore.self) private var store: DulcetPresentationStore?
    private let openAccount = DulcetAccountOpener()

    private func shows(_ indicator: DulcetConnectionIndicator) -> Bool {
#if os(iOS)
        if accountBannerStyle == .floating, let notice = store?.connectionNotice { return notice.isVisible }
#endif
        return indicator.presentationDelay == .zero || isShown
    }

    var body: some View {
        ZStack(alignment: .leading) {
            if let indicator, shows(indicator) {
                let title = indicator.cause == .deviceOffline ? offlineTitle ?? indicator.title : indicator.title
                let status = DulcetDestinationStatus(title: title, symbol: indicator.symbol, identifier: identifier,
                    retryIdentifier: retryIdentifier, retryTitle: indicator.actionTitle,
                    floats: accountBannerStyle == .floating,
                    retry: indicator.opensAccount ? { if let store { openAccount(store) } } : indicator.offersRetry ? retry : nil)
                if let accountBannerStyle {
                    status.modifier(DulcetAccountBannerFrame(style: accountBannerStyle)).transition(.opacity)
                } else { status }
            } else if indicator == nil, let freshness {
                Text(freshness)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .accessibilityIdentifier(identifier)
            }
        }
        .animation(.easeInOut(duration: 0.25), value: indicator.map(shows))
        .task(id: indicator) {
#if os(iOS)
            if accountBannerStyle == .floating, let notice = store?.connectionNotice {
                if let delay = indicator?.presentationDelay, delay != .zero, (try? await Task.sleep(for: delay)) == nil { return }
                notice.report(indicator)
                if asksServer { notice.say() }
                return
            }
#endif
            guard let indicator else { isShown = false; return }
            guard !isShown else { return }
            do {
                if indicator.presentationDelay != .zero { try await Task.sleep(for: indicator.presentationDelay) }
                if !Task.isCancelled { isShown = true }
            } catch {
                // The cause cleared or the screen went away.
            }
        }
    }
}

/// Connection state at the top of a landing page, including a failed read by a shelf.
struct DulcetReaderAccountBanner: View {
    @Environment(DulcetPresentationStore.self) private var store
    var style = DulcetAccountBannerStyle.opaque
    var serverReadFailed = false

    var body: some View {
        let deviceOnly = store.librarySession?.mode == .deviceOnly
        DulcetConnectionStatus(indicator: store.readerConnectionIndicator(serverReadFailed: serverReadFailed),
            identifier: deviceOnly ? "dulcet.reader.deviceOnly" : "dulcet.destination.status",
            retryIdentifier: deviceOnly ? "dulcet.reader.reconnect" : "dulcet.reader.retry",
            retry: { dulcetReaderRetry(store) }, accountBannerStyle: style)
    }
}

/// Multiple shelves can encounter the same failed read. Their landing page owns its one status.
struct DulcetReaderServerFailure: PreferenceKey {
    static let defaultValue = false
    static func reduce(value: inout Bool, nextValue: () -> Bool) { value = value || nextValue() }
}

enum DulcetAccountBannerStyle {
    case opaque, clear, floating
#if os(tvOS)
    static let page = Self.opaque
#else
    /// Where a page states what comes and goes by itself (`dulcetPageStatus`).
    static let page = Self.floating
#endif
}

/// The account banner's place over the page: on the content margin, `DulcetSpacing.xs` above and
/// below, so the page's own top inset brings the first row `DulcetSpacing.lg` under the status.
struct DulcetAccountBannerFrame: ViewModifier {
    let style: DulcetAccountBannerStyle
    @ViewBuilder func body(content: Content) -> some View {
        if style == .floating {
            content
                .padding(.vertical, DulcetSpacing.xs)
                .padding(.horizontal, DulcetSpacing.md)
                // The material of the playback notices: clear glass let the titles under it read through.
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: DulcetSpacing.lg, style: .continuous))
                .padding(.bottom, DulcetSpacing.xs)
                .padding(.horizontal, DulcetSpacing.md)
        } else {
            across(content)
        }
    }

    private func across(_ content: Content) -> some View {
        content
            .padding(.vertical, DulcetSpacing.xs)
            .dulcetContentMarginPadding()
#if os(tvOS)
            // The line goes aside on a page scrolled away; before tvOS 18 nothing tells it that.
            .background { if #available(tvOS 18.0, *) {} else { Color.dulcetWindow } }
#else
            .background(style == .opaque ? AnyShapeStyle(.background) : AnyShapeStyle(.clear), ignoresSafeAreaEdges: [])
#endif
    }
}

// MARK: - Favourites

private extension View {
    @ViewBuilder
    func dulcetFavouriteChrome(tvAction: Bool) -> some View {
#if os(tvOS)
        if tvAction {
            buttonStyle(DulcetTVActionButtonStyle(shape: .circle))
        } else {
            buttonStyle(.borderless)
        }
#else
        buttonStyle(.borderless)
#endif
    }
}

/// The heart on a row, a header or the player (§16.20): what the person tapped while it is
/// being sent, and a mark while a change is kept unsent.
struct DulcetFavouriteButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetFavouriteTarget
    let published: Bool?
    var title: String = ""
    var size: Font = .body
    var identifier = "dulcet.reader.favorite"
    /// The smallest side of the control's hit area.
    var minimumSide: CGFloat = 32
    /// Apple TV: in a detail page's action row, the row's circular control rather than a bare glyph.
    var usesTVActionChrome = false

    var body: some View {
        if let session = store.librarySession {
            let on = session.isFavourite(target, published: published)
            let state = session.favouriteState(target)
            Button {
                let accepted = session.toggleFavourite(target, published: published)
                DulcetUIProofMarkers.record("favorite:\(identifier):accepted=\(accepted)")
            } label: {
                ZStack(alignment: .bottomTrailing) {
                    Image(systemName: on ? "heart.fill" : "heart")
                        .font(size)
                        .dulcetForeground(usesTVActionChrome ? .primaryTextOnWindow : .accentIconOnWindow)
                    // Always present, hidden while settled: inserting it into the label on a
                    // press took accessibility focus off the focused heart on Apple TV while the
                    // focus effect stayed drawn on it (OBSERVED on a tvOS 26.5 simulator), so an
                    // assistive reader lost the control the person had just pressed.
                    Image(systemName: state == .settled || state == .pending ? "clock" : "exclamationmark.circle.fill")
                        .font(.caption2.weight(.bold))
                        .dulcetForeground(.secondaryTextOnWindow)
                        .offset(x: 6, y: 4)
                        .opacity(state == .settled ? 0 : 1)
                        .accessibilityHidden(true)
                }
                .frame(minWidth: minimumSide, minHeight: minimumSide)
                .contentShape(Rectangle())
            }
            .dulcetFavouriteChrome(tvAction: usesTVActionChrome)
#if os(macOS)
            .help(on ? DulcetStrings.unfavorite : DulcetStrings.favorite)
#endif
            .accessibilityLabel(on ? DulcetStrings.unfavorite : DulcetStrings.favorite)
            .accessibilityValue(stateDescription(state, title: title, on: on))
            .accessibilityIdentifier(identifier)
        }
    }

    private func stateDescription(_ state: DulcetFavouriteChangeState, title: String, on: Bool) -> String {
        switch state {
        case .settled: on && !title.isEmpty ? DulcetStrings.readerFavoriteAccessibility(title) : ""
        case .pending: DulcetStrings.readerFavoritePending
        case .held: DulcetStrings.readerFavoriteHeld
        }
    }
}

/// The playing track's heart (§16.20): the macOS toolbar's, and the one in the player's own
/// controls on iPhone, iPad and Apple TV. It is the rows' heart, through the same session, so a
/// pending, held or saved change reads the same here as on the track's row. Nothing is drawn while
/// the reader does not hold the account the track came from.
struct DulcetNowPlayingFavouriteButton: View {
    @Environment(DulcetPresentationStore.self) private var store
    let track: DulcetTrack
    var size: Font = .body
    var minimumSide: CGFloat = 32

    static let identifier = "dulcet.now-playing.favorite"

    var body: some View {
        if let favourite = store.nowPlayingFavourite(for: track) {
            DulcetFavouriteButton(
                target: favourite.target,
                published: favourite.published,
                title: track.title,
                size: size,
                identifier: Self.identifier,
                minimumSide: minimumSide,
                usesTVActionChrome: Self.usesTVActionChrome
            )
        }
    }

#if os(tvOS)
    private static let usesTVActionChrome = true
#else
    private static let usesTVActionChrome = false
#endif
}

/// A read-only heart for a row whose own button would crowd it: shown only when it is a favourite.
struct DulcetFavouriteIndicator: View {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetFavouriteTarget
    let published: Bool?

    var body: some View {
        if store.librarySession?.isFavourite(target, published: published) == true {
            Image(systemName: "heart.fill")
                .font(.caption)
                .dulcetForeground(.accentIconOnWindow)
                .accessibilityLabel(DulcetStrings.readerFavoriteOn)
        }
    }
}

/// Favorite / Remove Favorite in a context menu.
struct DulcetFavouriteMenuItem: View {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetFavouriteTarget
    let published: Bool?
    /// The one word under an icon.
    var short = false

    var body: some View {
        if let session = store.librarySession {
            let on = session.isFavourite(target, published: published)
            let title = on ? (short ? DulcetStrings.unfavoriteShort : DulcetStrings.unfavorite)
                : (short ? DulcetStrings.favoriteShort : DulcetStrings.favorite)
            Button(title, systemImage: on ? "heart.slash" : "heart") {
                session.setFavourite(target, favourite: !on)
            }
            .accessibilityIdentifier("dulcet.\(target.kind.rawValue).favorite")
        }
    }
}

// MARK: - Playing what a screen shows

extension DulcetPresentationStore {
    /// Plays `tracks` from `start`, attributed to where they came from. Whoever gives a start has a song somebody tapped,
    /// unless they say otherwise.
    func playReaderTracks(
        _ tracks: [DulcetTrack],
        startingAt start: DulcetTrack? = nil,
        startIndex: Int? = nil,
        isSongChosen: Bool = true,
        shuffle: Bool = false,
        sourceKind: DulcetPlaybackQueueSourceKind,
        sourceID: DulcetProviderItemID?,
        sourceName: String
    ) {
        guard !tracks.isEmpty else {
            librarySession?.post(connectionTrouble ?? DulcetStrings.readerNothingPlayable)
            return
        }
        let resolvedStart: Int? = if shuffle {
            nil
        } else if let startIndex, tracks.indices.contains(startIndex) {
            startIndex
        } else {
            start.flatMap { track in tracks.firstIndex { $0.id == track.id } } ?? 0
        }
        playTracks(DulcetPlaybackQueueIntent(
            tracks: tracks,
            sourceKind: sourceKind,
            sourceID: sourceID,
            sourceDisplayName: sourceName,
            startIndex: resolvedStart,
            isSongChosen: isSongChosen && !shuffle && (start != nil || startIndex != nil),
            shuffle: shuffle
        ))
    }

    /// A song tapped in Songs, of the server or of a picked library: it plays with those around it,
    /// never the whole list (spec §14.1).
    /// The songs after those follow as the queue runs low.
    func playSong(_ track: DulcetTrack, in window: DulcetLibraryWindow, of list: DulcetLibraryQuery,
                  sourceName: String, at index: Int? = nil, limit: Int = .max) {
        let rows = window.items.map(\.id.rawID)
        let picked = index.map { window.items.playableStarting(at: $0) }
        let songs = picked?.tracks ?? window.playableTracks
        let start = picked?.startIndex ?? songs.firstIndex { $0.id == track.id }
        playSong(track, inSongs: songs, startIndex: start, from: .songs(list), sourceName: sourceName, limit: limit) { last in
            let end = rows.lastIndex(of: last.id.rawID).map { $0 + 1 } ?? rows.count
            return (Array(rows[..<end]), window.leadingOffset + end)
        }
    }

    /// The same in My Library, whose songs are all here. Its Play begins with the first one, which nobody chose.
    func playSong(_ track: DulcetTrack, inMyLibrary songs: [DulcetTrack], sourceName: String, at index: Int? = nil, isChosen: Bool = true) {
        let start = index.flatMap { songs.indices.contains($0) ? $0 : nil } ?? songs.firstIndex { $0.id == track.id }
        playSong(track, inSongs: songs, startIndex: start, isChosen: isChosen, from: .myLibrary, sourceName: sourceName) { last in
            (songs.map(\.id.rawID).prefix { $0 != last.id.rawID } + [last.id.rawID], 0)
        }
    }

    private func playSong(_ track: DulcetTrack, inSongs songs: [DulcetTrack], startIndex: Int? = nil, isChosen: Bool = true,
                          from source: DulcetQueueFeeder.Source, sourceName: String, limit: Int = .max,
                          endingAt place: (DulcetTrack) -> (passed: [String], offset: Int)) {
        let picked: (tracks: [DulcetTrack], startIndex: Int?) = startIndex.map {
            let run = songs.songsRun(aroundIndex: $0)
            return (run.tracks, run.startIndex)
        } ?? (songs.songsRun(around: track), nil)
        let run = Array(picked.tracks.prefix(limit))
        playReaderTracks(run, startingAt: track, startIndex: picked.startIndex, isSongChosen: isChosen,
                         sourceKind: .library, sourceID: nil, sourceName: sourceName)
        guard let session = librarySession, let last = run.last else { return }
        let (passed, offset) = place(last)
        let list: DulcetLibraryQuery? = if case let .songs(query) = source { query } else { nil }
        queueFeeder.begin(source, named: sourceName, queued: run,
                          endingAt: .init(passed: passed, offset: offset, of: list, in: session),
                          inOrder: source == .myLibrary ? songs.map(\.id.rawID) : [], in: session)
    }

    /// An album's or a playlist's tracks, read from the reader, then played or queued.
    /// `songs` is the list on a page that leaves some of the item's songs out.
    func resolveAndPlay(_ item: DulcetReaderItem, shuffle: Bool, songs: DulcetLibraryQuery? = nil) {
        guard let query = songs ?? item.trackListQuery else { return }
        let stillWanted = beginReaderPlay()
        librarySession?.resolveTracks(of: query) { [weak self] tracks, window in
            guard stillWanted() else { return }
            self?.playReaderTracks(
                tracks,
                shuffle: shuffle,
                sourceKind: item.playbackSourceKind,
                sourceID: item.playbackSourceID,
                sourceName: window.header?.displayTitle ?? item.displayTitle
            )
        }
    }

    /// An artist's Play: Top Songs when the server knows them, and otherwise the artist's albums,
    /// so an artist with music always has a Play that works.
    func playArtist(
        id: DulcetProviderItemID, name: String, topSongs: [DulcetTrack], albums: [DulcetReaderItem], shuffle: Bool
    ) {
        if topSongs.isEmpty {
            resolveAndPlayAlbums(albums, shuffle: shuffle, sourceID: id, sourceName: name)
        } else {
            DulcetUIProofMarkers.record("artist-play:" + topSongs.map { $0.id.rawID }.joined(separator: ","))
            playReaderTracks(topSongs, shuffle: shuffle, sourceKind: .artist, sourceID: id, sourceName: name)
        }
    }

    func resolveStation(
        seed: DulcetProviderItemID,
        completion: @escaping @MainActor ([DulcetTrack], Bool) -> Void
    ) {
        guard let session = librarySession, session.account?.providerInstanceID == seed.providerInstanceID else {
            completion([], false)
            return
        }
        session.resolveTracks(of: .listenNowStation(seed), waitForFresh: true) { [weak self, weak session] tracks, window in
            guard let self, let session, self.librarySession === session,
                  session.account?.providerInstanceID == seed.providerInstanceID else {
                completion([], false)
                return
            }
            completion(tracks, window.freshness.isLive)
        }
    }

    /// The artist a station is made from: the one chosen, or the song's. Nil where the reader makes no stations or the
    /// song names no artist; similar songs are played then.
    func stationArtist(seed: DulcetProviderItemID, kind: DulcetReaderItemKind, song: DulcetTrack?) -> DulcetProviderItemID? {
        guard librarySession?.radio != nil else { return nil }
        let artist = kind == .artist ? seed : song?.credits.lazy.compactMap { self.libraryArtistID(for: $0) }.first
        return artist?.providerInstanceID == librarySession?.account?.providerInstanceID ? artist : nil
    }

    func playStation(seed: DulcetProviderItemID, title: String, kind: DulcetReaderItemKind, song: DulcetTrack? = nil) {
        guard kind == .track || kind == .artist else { return }
        if let artist = stationArtist(seed: seed, kind: kind, song: song) {
            DulcetStationStarter.shared.play(
                DulcetRadioStation(id: artist.rawID, title: title, kind: "artist", source: "artist", artworkKey: nil,
                                   artistID: artist.rawID, queueTitle: DulcetStrings.stationName(title)),
                first: song, store: self)
            return
        }
        let stillWanted = beginReaderPlay()
        resolveStation(seed: seed) { [weak self] tracks, _ in
            guard stillWanted() else { return }
            guard let self, self.librarySession?.account?.providerInstanceID == seed.providerInstanceID else { return }
            DulcetUIProofMarkers.record("station-play:" + tracks.map { $0.id.rawID }.joined(separator: ","))
            self.playReaderTracks(
                tracks,
                sourceKind: DulcetPlaybackSource.station.kind,
                sourceID: DulcetPlaybackSource.station.id,
                sourceName: DulcetStrings.stationName(title)
            )
        }
    }

    /// Every track of `albums`, in their order, handed to the player once the last has answered.
    /// What an artist's Play means when the server knows no top songs for them.
    func resolveAndPlayAlbums(
        _ albums: [DulcetReaderItem],
        shuffle: Bool,
        sourceID: DulcetProviderItemID,
        sourceName: String
    ) {
        let stillWanted = beginReaderPlay()
        func read(_ remaining: ArraySlice<DulcetLibraryQuery>, into collected: [DulcetTrack]) {
            guard stillWanted() else { return }
            guard let query = remaining.first else {
                return playReaderTracks(collected, shuffle: shuffle, sourceKind: .artist, sourceID: sourceID, sourceName: sourceName)
            }
            librarySession?.resolveTracks(of: query) { tracks, _ in
                read(remaining.dropFirst(), into: collected + tracks)
            }
        }
        read(albums.compactMap(\.trackListQuery)[...], into: [])
    }

    /// The most albums Play on Albums queues. They are read together, so that it starts in one read's time.
    static let playedAlbumsLimit = 10

    /// The albums of a list one after another, from its first, wherever the list has been moved to.
    func playAlbums(from model: DulcetLibraryWindowModel, sourceName: String) {
        guard let window = model.window else { return }
        let stillWanted = beginReaderPlay()
        readTop(of: model.query, shown: window, count: Self.playedAlbumsLimit) { [weak self] top in
            guard stillWanted() else { return }
            self?.playAlbums(top, of: model.query, sourceName: sourceName, stillWanted: stillWanted)
        }
    }

    /// Shuffle over a list of songs or albums: the whole server, or what its filter leaves.
    func shuffleList(_ model: DulcetLibraryWindowModel, sourceName: String) {
        guard let session = librarySession, let window = model.window else { return }
        guard session.filter(ofCategory: model.query.category) != nil else { return session.shuffleLibrarySongs(using: self) }
        let list = model.query
        let stillWanted = beginReaderPlay()
        readTop(of: list, shown: window, count: 500) { [weak self] top in
            guard let self, stillWanted() else { return }
            let albums = top.items.shuffled().prefix(Self.playedAlbumsLimit).compactMap(\.trackListQuery)
            if albums.isEmpty {
                let tracks = top.items.compactMap(\.playableTrack).filter { $0.availability == .playable }
                self.playReaderTracks(tracks, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: sourceName)
                guard !tracks.isEmpty else { return }
                self.queueFeeder.begin(.songs(list), named: sourceName, queued: tracks,
                                       endingAt: .init(passed: top.passed, offset: top.nextOffset, of: list, in: session),
                                       shuffled: true, in: session)
                return
            }
            var read: [Int: [DulcetTrack]] = [:]
            for (position, album) in albums.enumerated() {
                session.resolveTracks(of: album) { [weak self] tracks, _ in
                    read[position] = tracks
                    guard read.count == albums.count, stillWanted() else { return }
                    self?.playReaderTracks(read.values.flatMap { $0 }, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: sourceName)
                }
            }
        }
    }

    /// The first rows of a list whose page may show another stretch of it, which stays as it is.
    /// Offline that stretch may be all there is.
    func readTop(of list: DulcetLibraryQuery, shown window: DulcetLibraryWindow, count: Int,
                 completion: @escaping @MainActor (DulcetListRun) -> Void) {
        let shown = window.items.prefix(count)
        let here = DulcetListRun(items: Array(shown), passed: shown.map(\.id.rawID), nextOffset: window.leadingOffset + shown.count, ends: false)
        guard window.leadingOffset > 0, let session = librarySession, let reader = session.reader else { return completion(here) }
        let place = DulcetQueueFeeder.Place(of: list, in: session)
        reader.readOn(list, after: [], offset: 0, count: count, sort: place.sort, filter: place.filter) { completion($0 ?? here) }
    }

    private func playAlbums(_ top: DulcetListRun, of list: DulcetLibraryQuery, sourceName: String,
                            stillWanted: @escaping @MainActor () -> Bool) {
        let queries = top.items.compactMap(\.trackListQuery)
        var read: [Int: [DulcetTrack]] = [:]
        for (position, query) in queries.enumerated() {
            librarySession?.resolveTracks(of: query) { [weak self] tracks, _ in
                read[position] = tracks
                guard read.count == queries.count, stillWanted(), let self else { return }
                let queued = queries.indices.flatMap { read[$0] ?? [] }
                self.playReaderTracks(queued, sourceKind: .library, sourceID: nil, sourceName: sourceName)
                guard let session = self.librarySession else { return }
                self.queueFeeder.begin(.albums(list), named: sourceName, queued: queued,
                                       endingAt: .init(passed: top.passed, offset: top.nextOffset, of: list, in: session), in: session)
            }
        }
    }

    /// Songs from its first, wherever the list has been moved to.
    func playSongs(from model: DulcetLibraryWindowModel, sourceName: String) {
        guard let window = model.window else { return }
        playSongs(of: model.query, shown: window, sourceName: sourceName)
    }

    func playSongs(of list: DulcetLibraryQuery, shown window: DulcetLibraryWindow, sourceName: String) {
        let stillWanted = beginReaderPlay()
        readTop(of: list, shown: window, count: 500) { [weak self] top in
            guard stillWanted() else { return }
            let tracks = top.items.compactMap(\.playableTrack).filter { $0.availability == .playable }
            guard let first = tracks.first else {
                // Without the server, what is here may stand anywhere in the list.
                self?.librarySession?.resolveTracks(of: .downloaded) { [weak self] tracks, _ in
                    guard stillWanted() else { return }
                    self?.playReaderTracks(tracks, sourceKind: .library, sourceID: nil, sourceName: DulcetStrings.libraryDownloaded)
                }
                return
            }
            self?.playSong(first, inSongs: tracks, isChosen: false, from: .songs(list), sourceName: sourceName) { _ in (top.passed, top.nextOffset) }
        }
    }

    /// Songs from all over a list the page may have read only the beginning of. The rest of it follows, shuffled too.
    func shuffleSongs(of list: DulcetLibraryQuery, shown window: DulcetLibraryWindow, sourceName: String) {
        guard let session = librarySession else { return }
        let stillWanted = beginReaderPlay()
        let place = DulcetQueueFeeder.Place(of: list, in: session)
        func start(_ items: [DulcetReaderItem]) {
            guard stillWanted() else { return }
            var seen = Set<String>()
            let tracks = items.filter { seen.insert($0.id.rawID).inserted }.compactMap(\.playableTrack).filter { $0.availability == .playable }
            playReaderTracks(tracks, shuffle: true, sourceKind: .library, sourceID: nil, sourceName: sourceName)
            queueFeeder.begin(.songs(list), named: sourceName, queued: tracks, endingAt: place, shuffled: true, in: session)
        }
        let total = window.header?.songCount ?? window.total ?? 0
        guard let reader = session.reader, session.serverAnswers, total > window.items.count else { return start(window.items) }
        let stretch = 100, stretches = min(5, (total + stretch - 1) / stretch)
        var read: [[DulcetReaderItem]] = []
        for number in 0..<stretches {
            // One from each part of the list, so that a small one is read whole.
            let part = total / stretches * number, room = max(0, total / stretches - stretch)
            reader.readOn(list, after: [], offset: part + Int.random(in: 0...room), count: stretch, sort: place.sort, filter: place.filter) { run in
                read.append(run?.items ?? [])
                guard read.count == stretches else { return }
                let songs = read.flatMap { $0 }
                start(songs.isEmpty ? window.items : songs)
            }
        }
    }

    /// The same per-track download eligibility in every song menu. Known songs can queue
    /// a request offline, and downloaded songs can still be removed.
    func downloadAction(for track: DulcetTrack) -> (() -> Void)? {
        guard downloadsEnabled, track.streamed == nil, track.availability == .playable else { return nil }
        let state = downloadState(for: track)
        switch state {
        case .downloaded, .stale:
            return { self.removeDownload(track.id) }
        case .queued, .downloading:
            return nil
        case .notDownloaded, .cached, .waitingForWiFi, .waitingForSpace, .interrupted, .failed, .missingFile:
            guard canDownload else { return nil }
            return { self.requestDownload(track, downloadNow: state == .waitingForWiFi) }
        }
    }

    /// An album's tracks, read from the reader (or already loaded on the page), each requested for
    /// download. Those already here or on their way too: they may have come by themselves, and from
    /// now on they are the listener's own and stay when Automatic Downloads is turned off. The same
    /// request a track row's Download makes, once per track, so the controller's own rules
    /// (connection, storage, duplicates) still decide.
    func resolveAndDownload(_ item: DulcetReaderItem, knownTracks: [DulcetTrack]? = nil, downloadNow: Bool = false) {
        guard canDownload else { return }
        let enqueue: @MainActor ([DulcetTrack]) -> Void = { [weak self] tracks in
            guard let self else { return }
            let playable = tracks.filter { $0.availability == .playable }
            guard !playable.isEmpty else {
                self.librarySession?.post(
                    self.librarySession?.isDeviceOffline == true
                        ? DulcetStrings.downloadUnavailableOffline
                        : DulcetStrings.readerNothingPlayable
                )
                return
            }
            let candidates = downloadNow
                ? playable.filter { self.downloadState(for: $0) == .waitingForWiFi }
                : playable
            for track in candidates {
                self.requestDownload(track, downloadNow: downloadNow)
            }
            if knownTracks == nil, candidates.contains(where: { self.downloadState(for: $0) == .waitingForWiFi }) {
                self.librarySession?.post(DulcetStrings.downloadWaitingForWiFi)
            }
        }
        if let knownTracks, !knownTracks.isEmpty {
            enqueue(knownTracks)
            return
        }
        guard let query = item.trackListQuery else { return }
        librarySession?.resolveTracks(of: query) { _, window in
            enqueue(window.items.compactMap(\.downloadableTrack))
        }
    }

    /// Removes explicit downloads for all tracks of an album through the core ownership path.
    func resolveAndRemoveDownload(_ item: DulcetReaderItem, knownTracks: [DulcetTrack]? = nil) {
        guard downloadsEnabled else { return }
        if let knownTracks, !knownTracks.isEmpty {
            removeDownloads(knownTracks.map(\.id))
            return
        }
        guard let query = item.trackListQuery else { return }
        librarySession?.resolveTracks(of: query) { [weak self] tracks, _ in
            guard let self, !tracks.isEmpty else { return }
            self.removeDownloads(tracks.map(\.id))
        }
    }

    /// The tracks of a list that are why Download is offered: those neither on the device nor
    /// already queued or downloading. A failed, interrupted or missing download can be asked for again.
    nonisolated static func tracksToDownload(
        _ tracks: [DulcetTrack],
        state: (DulcetTrack) -> DulcetDownloadState
    ) -> [DulcetTrack] {
        tracks.filter { track in
            switch state(track) {
            case .notDownloaded, .cached, .waitingForWiFi, .waitingForSpace, .failed, .interrupted, .missingFile: true
            case .queued, .downloading, .downloaded, .stale: false
            }
        }
    }

    /// An album's or a playlist's tracks, read from the reader and wrapped as an addition to the
    /// queue, in the order the reader lists them. A list with nothing playable says so and
    /// completes with nil.
    func resolveReaderAddition(
        of item: DulcetReaderItem,
        songs: DulcetLibraryQuery? = nil,
        completion: @escaping @MainActor (DulcetQueueAddition?) -> Void
    ) {
        guard let query = songs ?? item.trackListQuery else { return }
        resolveReaderAddition(
            query: query,
            kind: item.playbackSourceKind,
            id: item.playbackSourceID,
            title: item.displayTitle,
            completion: completion
        )
    }

    func resolveReaderAddition(
        query: DulcetLibraryQuery,
        kind: DulcetPlaybackQueueSourceKind,
        id: DulcetProviderItemID?,
        title: String,
        completion: @escaping @MainActor (DulcetQueueAddition?) -> Void
    ) {
        let sameQueue = currentQueueCheck()
        librarySession?.resolveTracks(of: query) { [weak self] tracks, window in
            guard let self, sameQueue() else { return completion(nil) }
            guard !tracks.isEmpty else {
                self.librarySession?.post(self.connectionTrouble ?? DulcetStrings.readerNothingPlayable)
                completion(nil)
                return
            }
            completion(DulcetQueueAddition(
                tracks: tracks,
                sourceKind: kind,
                sourceID: id,
                sourceDisplayName: window.header?.displayTitle ?? title
            ))
        }
    }

    func resolveAndQueue(_ item: DulcetReaderItem, next: Bool, songs: DulcetLibraryQuery? = nil) {
        resolveReaderAddition(of: item, songs: songs) { [weak self] addition in
            guard let addition else { return }
            self?.editQueue(next ? .playNext(addition) : .playLater(addition))
        }
    }

    /// A search row: a song plays, an album or an artist opens its page.
    func activateReaderSearchRow(_ row: DulcetReaderSearchRow) {
        // Using a result ends the typing: the keyboard would sit over the mini player that shows
        // the song has started, or over the page an album or artist opens.
        dismissSearchKeyboard()
        switch row.result.kind {
        case .track:
            guard !row.isUnavailableOffline, let track = row.result.playableTrack else {
                librarySession?.post(DulcetStrings.readerPlaysOnReconnect)
                return
            }
            playSearchedSong(track)
        case .album:
            showReaderPage(.album(row.id))
        case .artist:
            showReaderPage(.artist(row.id))
        }
    }

    /// A song from Search plays alone, and AutoPlay goes on from it (§14.8): the other hits share its words, not its music.
    private func playSearchedSong(_ track: DulcetTrack) {
        playReaderTracks([track], startingAt: track, sourceKind: .search, sourceID: nil, sourceName: DulcetStrings.search)
    }

    /// What was opened from Search before, opened again: a page, or a song that plays.
    func openSearchedAgain(_ item: DulcetReaderItem) {
        dismissSearchKeyboard()
        librarySession?.rememberSearched(item.kind, rawID: item.id.rawID)
        if let route = item.route {
            showReaderPage(route)
        } else if !item.isUnavailableOffline, let track = item.playableTrack {
            playSearchedSong(track)
        } else {
            librarySession?.post(DulcetStrings.readerPlaysOnReconnect)
        }
    }

    /// The Top Result card's Play: a song plays as a tap on its row does, and an album plays from
    /// its first track. An artist has no Play on the card; its tap opens the page.
    func playSearchTopResult(_ row: DulcetReaderSearchRow) {
        switch row.result.kind {
        case .track, .artist:
            if playsTopResult(row) {
                sendPlaybackControl(.pause)
            } else {
                activateReaderSearchRow(row)
            }
        case .album:
            if playsTopResult(row) {
                sendPlaybackControl(.pause)
                return
            }
            dismissSearchKeyboard()
            if row.isUnavailableOffline {
                librarySession?.post(DulcetStrings.readerPlaysOnReconnect)
                return
            }
            resolveAndPlayAlbumRow(row)
        }
    }

    /// What a Top Result's Play stands for: the song itself, or the album played from its first track.
    /// An artist has no Play on the card.
    func topResultTarget(_ row: DulcetReaderSearchRow) -> DulcetPlayTarget? {
        switch row.result.kind {
        case .track: .song(row.id)
        case .album: .collection(.album, row.id)
        case .artist: nil
        }
    }

    /// Its own music is sounding, so the card's Play reads Pause and a press pauses.
    func playsTopResult(_ row: DulcetReaderSearchRow) -> Bool {
        playsTarget(topResultTarget(row))
    }

    private func resolveAndPlayAlbumRow(_ row: DulcetReaderSearchRow) {
        let stillWanted = beginReaderPlay()
        librarySession?.resolveTracks(of: .album(rawID: row.id.rawID)) { [weak self] tracks, window in
            guard stillWanted() else { return }
            self?.playReaderTracks(
                tracks, sourceKind: .album, sourceID: row.id,
                sourceName: window.header?.displayTitle ?? row.result.displayTitle
            )
        }
    }
}

extension DulcetReaderItem {
    /// The window holding this item's tracks, for an album or a playlist.
    var trackListQuery: DulcetLibraryQuery? {
        switch kind {
        case .album: .album(rawID: id.rawID)
        case .playlist: .playlist(rawID: id.rawID)
        case .artist, .track, .genre, .playlistFolder: nil
        }
    }

    /// The page this item opens.
    var route: DulcetReaderRoute? {
        switch kind {
        case .album: .album(id)
        case .artist: .artist(id)
        case .playlist: .playlist(id)
        case .playlistFolder: .playlistFolder(id)
        case .genre: .genre(displayTitle)
        case .track: nil
        }
    }

    /// The line under an album's title.
    var albumSubtitle: String {
        [artistName, displayReleaseYear.map(String.init)].compactMap { $0 }.filter { !$0.isEmpty }
            .joined(separator: " \u{00B7} ")
    }
}

// MARK: - Rows and tiles

private struct DulcetReaderPageKey: EnvironmentKey {
    static let defaultValue: DulcetReaderRoute? = nil
}

extension EnvironmentValues {
    /// The Library page a view is drawn on: the route that pushed it, or nil for the section at
    /// the stack's root.
    var dulcetReaderPage: DulcetReaderRoute? {
        get { self[DulcetReaderPageKey.self] }
        set { self[DulcetReaderPageKey.self] = newValue }
    }
}

#if os(tvOS)
/// The remote's Play on this control plays its music. Of nested `onPlayPauseCommand`s tvOS calls only the
/// outermost (OBSERVED on tvOS 27.0), so the control says what it stands for while the remote rests on it,
/// and the app's one handler asks for that (``DulcetPresentationStore/remotePlayPressed()``).
struct DulcetTVPlayKey: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let target: DulcetPlayTarget?
    let play: () -> Void
    @State private var control = UUID()
    @FocusState private var focused: Bool

    func body(content: Content) -> some View {
        content
            .focused($focused)
            .onChange(of: focused) { _, isFocused in
                if isFocused { store.musicUnderRemote = .init(control: control, target: target, play: play) } else { leave() }
            }
            .onDisappear(perform: leave)
    }

    private func leave() {
        if store.musicUnderRemote?.control == control { store.musicUnderRemote = nil }
    }
}

private struct DulcetTVItemPlayKey: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem

    func body(content: Content) -> some View {
        content.modifier(DulcetTVPlayKey(target: item.playbackSourceID.map { .collection(item.playbackSourceKind, $0) }) {
            store.resolveAndPlay(item, shuffle: false)
        })
    }
}
#endif

extension View {
    /// The remote's Play on this control plays the album or playlist it stands for. Nothing elsewhere.
    @ViewBuilder func dulcetTVPlaysOnPlayPause(_ item: DulcetReaderItem) -> some View {
#if os(tvOS)
        if item.trackListQuery != nil { modifier(DulcetTVItemPlayKey(item: item)) } else { self }
#else
        self
#endif
    }

    /// On a remote, this control takes focus when Back returns to its page from the page it
    /// opened (``DulcetPresentationStore/readerReturn``). Elsewhere it does nothing.
    func dulcetTakesFocusOnReturn(to route: DulcetReaderRoute?, tile: UUID? = nil) -> some View {
#if os(tvOS)
        modifier(DulcetReturnFocus(route: route, tile: tile))
#else
        self
#endif
    }
}

extension View {
    /// On a remote, this control takes focus when its page has just been opened and nothing on
    /// it holds focus yet (``DulcetPresentationStore/readerArrival``), once `isEnabled` -- a
    /// disabled control cannot hold focus. Elsewhere it does nothing.
    func dulcetTakesFocusOnArrival(isEnabled: Bool = true) -> some View {
#if os(tvOS)
        modifier(DulcetArrivalFocusClaim(isEnabled: isEnabled))
#else
        self
#endif
    }
}

#if os(tvOS)
/// A page opened on a remote puts focus on its first control, as the platform's own Music app
/// does. A page publishes its content after it is pushed; when the focus engine settles first it
/// finds nothing on the page and leaves focus on the app's section bar -- where Back does not go
/// back -- and nothing moves it again when the content arrives. Whether it settles first depends
/// on the host's speed (OBSERVED on a loaded simulator, not on an idle one).
private struct DulcetArrivalFocusClaim: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetReaderPage) private var page
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    let isEnabled: Bool
    @FocusState private var focused: Bool

    func body(content: Content) -> some View {
        content
            .focused($focused)
            // A page beside Library's column is there before its row is pressed.
            .task(id: isEnabled && isArrivalTarget) {
                guard isEnabled, isArrivalTarget else { return }
                await dulcetHoldFocus($focused, unlessMoved: arrivalFocus) { isArrivalTarget }
                if !Task.isCancelled, isArrivalTarget { store.readerArrivalFocused() }
            }
    }

    private var isArrivalTarget: Bool {
        guard let page else { return false }
        return store.readerArrival == page && store.readerPath.last == page
    }
}

/// Back on a remote puts focus on the item that opened the page left, as in the platform's own
/// Music app. Without this the focus engine places it on the first control of the page that
/// returns -- the Library's section bar -- and the person has lost their place in the grid.
/// The page is matched as well as the route, because the pages under it in the stack stay drawn
/// and may hold an item for the same route.
private struct DulcetReturnFocus: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.dulcetReaderPage) private var page
    @Environment(DulcetArrivalFocus.self) private var arrivalFocus: DulcetArrivalFocus?
    let route: DulcetReaderRoute?
    let tile: UUID?
    @FocusState private var focused: Bool

    func body(content: Content) -> some View {
        content
            .focused($focused)
            .task(id: isReturnTarget) {
                guard isReturnTarget else { return }
                // An album in Top Picks can stand on a shelf below as well. The tile that was pressed goes first,
                // and another only asks when that one is no longer there.
                let pressed = store.readerReturn?.tile
                await dulcetHoldFocus($focused, after: pressed == nil || pressed == tile ? .zero : .seconds(1.2),
                                      unlessMoved: arrivalFocus) { isReturnTarget }
                if !Task.isCancelled, isReturnTarget { store.readerReturnFocused() }
            }
    }

    private var isReturnTarget: Bool {
        guard let route, let landed = store.readerReturn else { return false }
        return landed.opened == route && landed.page == page && store.readerPath.last == page
    }
}
#endif

/// An album, artist or playlist on a grid or a shelf. Opens its page.
struct DulcetReaderTile: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    let width: CGFloat
    /// The line under the title, when the grid's own would repeat where these are: on an
    /// artist's page the artist's name is the page's, so the year alone carries it. Nil draws
    /// the item's own line.
    var subtitle: String? = nil
    var rank: Int? = nil
    /// A page with room beside its tiles lets a long title take a second line.
    var titleLineLimit = 1
    /// The first tile of a page whose sort control comes before it: a remote arrives on the content.
    var takesFocusOnArrival = false
    var showsTVActionsMenu = false
    var showsLibraryQuickAction = false
    /// The + that adds an album to the Library, drawn in the cover's corner and a check once it is there.
    var showsLibraryButtonOnCover = false
    /// A second line of its own under the subtitle: how much of the album is already saved.
    var detail: String? = nil
    /// The page this tile opens when it is not the item's own (Downloaded opens its album view).
    var opens: DulcetReaderRoute? = nil
    /// What a press does instead of opening a page.
    var action: (() -> Void)? = nil
#if os(tvOS)
    @State private var presentsTVActions = false
#endif

    private var destination: DulcetReaderRoute? { opens ?? item.route }

    /// Downloaded's albums play and queue what is on the device, as the page they open does.
    private var songs: DulcetLibraryQuery? {
        if case let .downloadedAlbum(id) = opens { .downloadedAlbum(rawID: id.rawID) } else { nil }
    }

    @State private var menuOpen = false
    /// Which tile this is, for the page that grows out of it: the same album can stand in several places.
    @State private var zoomID = UUID()
    @Environment(\.dulcetZoom) private var zoom

    private var compactAccessibilityAlbum: Bool {
#if os(iOS)
        dynamicTypeSize.isAccessibilitySize && UIDevice.current.userInterfaceIdiom == .phone
            && item.kind == .album && width > 320
#else
        false
#endif
    }

    var body: some View {
#if os(tvOS)
        if showsTVActionsMenu {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                styledAction.dulcetReaderItemContextMenu(item, songs: songs)
                // Full-grid holds are unreliable on tvOS. Keep a normal focusable
                // launcher while Select on the artwork continues to open its detail.
                Button { presentsTVActions = true } label: {
                    Text(DulcetStrings.more).lineLimit(1)
                }
                .confirmationDialog(item.displayTitle, isPresented: $presentsTVActions) {
                    DulcetReaderItemMenuItems(item: item, songs: songs)
                }
                .accessibilityLabel(DulcetStrings.readerRowAccessibility(DulcetStrings.more, item.displayTitle))
                .accessibilityIdentifier("dulcet.library.item.more.\(item.id.rawID)")
            }
            .frame(width: width, alignment: .leading)
        } else {
            styledAction.dulcetReaderItemContextMenu(item, songs: songs)
        }
#else
        styledAction
            .dulcetReaderItemContextMenu(item, songs: songs) { menuOpen = $0 }
            .dulcetReaderQueueDragSource(item, songs: songs)
            .overlay(alignment: .topLeading) {
                if drawsLibraryButtonOnCover, let target = item.favouriteTarget {
                    DulcetMyLibraryButton(target: target, style: .cover, itemTitle: item.displayTitle)
                        .frame(width: width, height: width, alignment: .bottomTrailing)
                }
                if showsLibraryButtonOnCover, item.keepTarget != nil {
                    DulcetPlaylistKeepButton(item: item, style: .cover)
                        .frame(width: width, height: width, alignment: .bottomTrailing)
                }
            }
#if os(iOS)
            .overlay(alignment: .bottomTrailing) {
                if offersLibraryQuickAction, let target = item.favouriteTarget {
                    DulcetMyLibraryButton(target: target, style: .glyph, itemTitle: item.displayTitle)
                }
            }
            .dulcetZoomSource(zoomID, in: zoom)
#endif
#endif
    }

    /// An album's + stands in the corner of its cover.
    private var drawsLibraryButtonOnCover: Bool {
        (showsLibraryButtonOnCover || showsLibraryQuickAction) && item.kind == .album
    }

    private var offersLibraryQuickAction: Bool {
#if os(iOS)
        showsLibraryQuickAction && item.kind != .album && store.libraryIsPicked
#else
        false
#endif
    }

    private var styledAction: some View {
        tileButton
            .dulcetMediaButtonStyle(hover: .lift, circular: item.kind == .artist)
            .dulcetTVPlaysOnPlayPause(item)
            .dulcetTakesFocusOnReturn(to: destination, tile: zoomID)
            .dulcetTakesFocusOnArrival(isEnabled: takesFocusOnArrival)
            .accessibilityElement(children: .combine)
            .accessibilityLabel(accessibilityLabel)
            .accessibilityIdentifier("dulcet.library.\(item.kind.rawValue)")
    }

    private var tileButton: some View {
        Button {
            if let action { action() } else if let destination { store.pushReaderPage(destination, from: zoomID) }
        } label: { tileContent }
    }

    @ViewBuilder private var tileContent: some View {
#if os(iOS)
        if compactAccessibilityAlbum {
            // A full-width cover plus accessibility captions leaves no room for the
            // native drag preview's menu. Use the library's thumbnail-and-text row
            // arrangement; the real source remains the system preview and drag source.
            HStack(alignment: .top, spacing: DulcetSpacing.sm) {
                DulcetArtworkView(artwork: item.artwork, size: 88, role: .cover)
                tileIdentity
                    // The system can propose a short height while lifting a drag
                    // preview. Keep the complete accessibility caption in the row's
                    // measured height rather than drawing it over the next album.
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(DulcetSpacing.xxs)
            .fixedSize(horizontal: false, vertical: true)
            .frame(width: width, alignment: .leading)
            // The system lifts this exact view for both its menu and queue drag. An
            // opaque, composited platter keeps the lifted captions separate from the
            // neighbouring tile; a custom context-menu preview would break queue drag.
            .background(
                menuOpen ? AnyShapeStyle(Color(uiColor: .secondarySystemGroupedBackground)) : AnyShapeStyle(.background),
                in: RoundedRectangle(cornerRadius: 12, style: .continuous)
            )
            .compositingGroup()
            .contentShape(Rectangle())
        } else {
            standardTileContent
        }
#else
        standardTileContent
#endif
    }

    private var standardTileContent: some View {
        let artist = item.kind == .artist
        let artwork = DulcetReaderItemArtwork(item: item, size: width)
        return VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            Group {
                // Album and playlist art already has its final corners in DulcetArtworkView.
                if artist { artwork.clipShape(Circle()) } else { artwork }
            }
            .dulcetTVArtworkFocusEffect(circular: artist)
            tileIdentity
            .dulcetTVClearsLiftedArtwork(width: width)
        }
        .frame(width: width, alignment: .leading)
        .contentShape(Rectangle())
    }

    private var tileIdentity: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
            HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.xxs) {
#if !os(tvOS)
                if let rank {
                    Text(rank.formatted())
                        .font(.headline.monospacedDigit())
                        .dulcetForeground(.primaryTextOnWindow)
                        .fixedSize()
                        .accessibilityIdentifier("dulcet.reader.rank.\(rank)")
                }
#endif
                Text(item.displayTitle)
                    .font(.subheadline.weight(compactAccessibilityAlbum ? .regular : .medium))
                    .dulcetForeground(.primaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : (offersLibraryQuickAction ? 2 : titleLineLimit))
                Spacer(minLength: 0)
            }
#if os(tvOS)
            // A rank leads the second line here: beside the title of a narrow television tile
            // it cost the title its last words.
            if let rank {
                Text(rank.formatted())
                    .font(.caption.weight(.semibold).monospacedDigit())
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.reader.rank.\(rank)")
            }
#endif
            if !resolvedSubtitle.isEmpty {
                DulcetPlaylistLine(text: resolvedSubtitle, isSmart: item.standing.isSmart)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let detail {
                Text(detail)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.trailing, offersLibraryQuickAction ? DulcetMetrics.minimumTouchTarget : 0)
        .frame(minHeight: offersLibraryQuickAction ? DulcetMetrics.minimumTouchTarget : nil, alignment: .center)
    }

    private var resolvedSubtitle: String {
        subtitle ?? defaultSubtitle
    }

    private var defaultSubtitle: String {
        switch item.kind {
        case .album:
#if os(macOS)
            // The artist alone, as in Music; the album's page has the year.
            item.artistName ?? String()
#else
            item.albumSubtitle
#endif
        case .artist: item.albumCount.map(DulcetStrings.artistReleaseCount) ?? ""
        case .playlist: item.songCount.map { DulcetStrings.readerCount(.tracks, $0) } ?? ""
        case .playlistFolder: item.playlistCount.map { DulcetStrings.readerCount(.playlists, $0) } ?? ""
        case .genre: DulcetStrings.readerGenreSummary(albums: item.albumCount, songs: item.songCount)
        case .track: DulcetStrings.artistNames(item.artistName.map { [$0] } ?? [])
        }
    }

    private var accessibilityLabel: String {
        let title = rank.map { DulcetStrings.readerRowAccessibility($0.formatted(), item.displayTitle) } ?? item.displayTitle
        let spoken = [item.standing.isSmart ? DulcetStrings.smartPlaylist : String(), resolvedSubtitle, detail ?? String()].filter { !$0.isEmpty }.joined(separator: ", ")
        let base = spoken.isEmpty ? title : DulcetStrings.readerRowAccessibility(title, spoken)
        guard let target = item.favouriteTarget,
              store.librarySession?.isFavourite(target, published: item.isFavourite) == true else { return base }
        return DulcetStrings.readerFavoriteAccessibility(base)
    }
}

/// The line under a name, after a gear for a playlist that the server keeps to rules.
struct DulcetPlaylistLine: View {
    let text: String
    let isSmart: Bool

    var body: some View {
        if isSmart {
            HStack(alignment: .firstTextBaseline, spacing: DulcetSpacing.xxs) {
                Image(systemName: "gearshape")
                Text(text)
            }
        } else {
            Text(text)
        }
    }
}

/// A row in a list of artists, playlists or genres. Opens its page.
struct DulcetReaderListRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    var rank: Int? = nil
    /// How much an artist or a playlist holds, under its name.
    var showsCounts = true
    /// A playlist in one library's list. Server Library's has + or a check at its end for keeping it.
    var library: DulcetLibraryPlace? = nil
    /// A line under the row that starts at the name, as Music's lists have it. Apple TV's rows have the whole line.
    var isSeparated = false
    /// The page to open, where it isn't the item's own.
    var opens: DulcetReaderRoute? = nil
#if os(iOS)
    @State private var menuOpen = false
    @Environment(\.dulcetPadChoice) private var choice
    private var choosesOnly: Bool { item.kind == .artist && choice?.isBeside == true }
    private var isChosen: Bool { choosesOnly && choice?.chosen == item.id }
#else
    private let choosesOnly = false
#endif
    /// The first row of a page whose sort control comes before it: a remote arrives on the content.
    var takesFocusOnArrival = false
    /// The thumbnail grows with the text, as Music's rows do, so an accessibility-size row is
    /// not a wall of text beside a dot; the cap keeps a row's art from filling a phone.
    @ScaledMetric(relativeTo: .body) private var textScale: CGFloat = 1
#if os(tvOS)
    private var artworkSize: CGFloat { 72 }
    private let minimumRowHeight: CGFloat = 88
#else
    private var artworkSize: CGFloat { min(unscaledArtworkSize * textScale, DulcetMetrics.rowArtworkMaxSize) }
    private let minimumRowHeight = DulcetMetrics.rowMinHeight(artwork: false)
#endif

#if os(iOS)
    private var unscaledArtworkSize: CGFloat {
        item.kind == .playlist || item.kind == .playlistFolder ? DulcetMetrics.playlistRowArtworkSize : DulcetMetrics.rowArtworkSize
    }
#elseif os(macOS)
    private let unscaledArtworkSize = DulcetMetrics.macArtistRowArtworkSize
#endif

    /// Art to words: from across a room Apple TV needs more air between them than a phone does.
    private var labelSpacing: CGFloat {
#if os(tvOS)
        DulcetSpacing.sm
#else
        DulcetSpacing.xs
#endif
    }

    var body: some View {
        HStack(spacing: DulcetSpacing.xs) {
            Button {
#if os(iOS)
                if choosesOnly {
                    choice?.chosen = item.id
                    return
                }
#endif
                if let route = opens ?? item.route { store.pushReaderPage(route) }
            } label: {
                HStack(spacing: labelSpacing) {
                    if let rank {
                        DulcetNumberColumn(font: .headline.monospacedDigit()) {
                            Text(rank.formatted()).font(.headline.monospacedDigit()).dulcetForeground(.secondaryTextOnWindow)
                        }
                    }
                    // At accessibility sizes the art takes a line above a full-width title, as a
                    // song row's does: beside it the title fell to a word a line.
                    let identityLayout = dynamicTypeSize.isAccessibilitySize
                        ? AnyLayout(VStackLayout(alignment: .leading, spacing: DulcetSpacing.xs))
                        : AnyLayout(HStackLayout(spacing: labelSpacing))
                    identityLayout {
                    if item.kind != .genre {
                        DulcetReaderItemArtwork(item: item, size: artworkSize)
                            .clipShape(item.kind == .artist
                                ? AnyShape(Circle())
                                : AnyShape(RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius(forSize: artworkSize), style: .continuous)))
                    }
                    VStack(alignment: .leading, spacing: 0) {
                        Text(item.displayTitle)
#if os(tvOS)
                            .font(.callout)
#else
                            .font(.body)
#endif
                            .dulcetForeground(.primaryTextOnWindow)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                        if !subtitle.isEmpty {
                            DulcetPlaylistLine(text: subtitle, isSmart: item.standing.isSmart)
                                .font(.caption)
                                .dulcetForeground(.secondaryTextOnWindow)
                                .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                        }
                    }
                    }
                    Spacer(minLength: DulcetSpacing.xs)
                    if item.standing.isNew { DulcetNewMark() }
                    if !offersKeeping, !choosesOnly {
                        Image(systemName: "chevron.forward")
                            .font(.caption.weight(.semibold))
                            .dulcetForeground(.secondaryTextOnWindow)
                            .modifier(DulcetRowArrow())
                            .accessibilityHidden(true)
                    }
                }
                .padding(.vertical, DulcetSpacing.xxs)
#if os(tvOS)
                // Words and art start where Library's rows start, one plate inset in.
                .padding(.leading, DulcetTVFocusedRowButtonStyle.plateInset)
#endif
                .frame(minHeight: minimumRowHeight)
                .contentShape(Rectangle())
            }
            .dulcetRowButtonStyle()
            .dulcetTakesFocusOnArrival(isEnabled: takesFocusOnArrival)
            .dulcetTakesFocusOnReturn(to: item.route)
            .accessibilityElement(children: .combine)
            .accessibilityLabel(accessibilityLabel)
            .accessibilityIdentifier("dulcet.library.\(item.kind.rawValue)")
#if os(iOS)
            .accessibilityAddTraits(isChosen ? .isSelected : [])
#endif
            if offersKeeping { DulcetPlaylistKeepButton(item: item, style: .row) }
        }
#if os(iOS)
        .overlay(alignment: .bottom) {
            if isSeparated, !menuOpen, !isChosen {
                Divider().padding(.leading, dynamicTypeSize.isAccessibilitySize ? 0 : artworkSize + labelSpacing)
            }
        }
        // The lifted preview is the row itself (a drag source keeps the system preview), and a
        // row with no background lifted as a bare shadow behind its words. The platter reaches
        // past the words so art and chevron sit inside it, and at rest it is the page's own
        // background, invisible. Lifted, it takes the elevated grouped fill: the page's black
        // under the dimmed dark page read as no platter at all (round 12).
        .padding(.horizontal, Self.platterInset)
        .background(
            menuOpen ? AnyShapeStyle(Color(uiColor: .secondarySystemGroupedBackground))
                : isChosen ? AnyShapeStyle(Color.dulcetControl) : AnyShapeStyle(.background),
            in: RoundedRectangle(cornerRadius: 12, style: .continuous)
        )
        .dulcetReaderItemContextMenu(item) { menuOpen = $0 }
        .dulcetReaderQueueDragSource(item)
        .padding(.horizontal, -Self.platterInset)
#else
        .dulcetReaderItemContextMenu(item)
        .dulcetReaderQueueDragSource(item)
#endif
    }

#if os(iOS)
    private static let platterInset: CGFloat = 10
#endif

    private var offersKeeping: Bool {
#if os(tvOS)
        false
#else
        library == .server && item.keepTarget != nil
#endif
    }

    private var subtitle: String {
        if let library, item.kind == .playlist { return DulcetPlaylistPresentation.line(for: item, in: library) }
        return switch item.kind {
        case .artist: showsCounts ? item.albumCount.map(DulcetStrings.artistReleaseCount) ?? "" : ""
        case .playlist:
            // Whose it is when not the person's, and what has yet to reach the server (§18.6).
            [showsCounts ? item.songCount.map { DulcetStrings.readerCount(.tracks, $0) } : nil, DulcetPeopleLine.inList(item.standing)?.text,
             DulcetPlaylistPresentation.status(of: item)]
                .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " \u{00B7} ")
        case .playlistFolder: item.playlistCount.map { DulcetStrings.readerCount(.playlists, $0) } ?? ""
        case .genre: DulcetStrings.readerGenreSummary(albums: item.albumCount, songs: item.songCount)
        case .album: item.albumSubtitle
        case .track: ""
        }
    }

    private var accessibilityLabel: String {
        let name = rank.map { DulcetStrings.readerRowAccessibility($0.formatted(), item.displayTitle) } ?? item.displayTitle
        let title = item.standing.isSmart ? DulcetStrings.readerRowAccessibility(name, DulcetStrings.smartPlaylist) : name
        let said = subtitle.isEmpty ? title : DulcetStrings.readerRowAccessibility(title, subtitle)
        return item.standing.isNew ? DulcetStrings.readerRowAccessibility(said, DulcetStrings.playlistIsNew) : said
    }
}

/// A track in an album, a playlist, a genre or the favourites. A track that cannot play offline
/// is dimmed, its accessibility label says why, and so does tapping it (§16.14). The page's one
/// connection line says it for the whole list, so no row repeats it.
struct DulcetReaderTrackRow: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    let index: Int
    var showsIndex = true
    var showsAlbum = true
    /// Go to Album in the song's menu: everywhere but on the album's own page, whose rows have neither its name nor its cover.
    var offersAlbum: Bool? = nil
    var showsArtist = true
    var showsArtwork = true
#if os(iOS)
    var showsDuration = UIDevice.current.userInterfaceIdiom != .phone
#else
    var showsDuration = true
#endif
    var albumArtists: [String] = []
    var showsLibraryQuickAction = false
    var libraryQuickActionOnlyAdds = false
    /// In a playlist several people share: room for who put the song in, known or not.
    var showsAdder = false
    /// The row's collection origin, captured in both menu and drag queue actions.
    var queueAddition: DulcetQueueAddition? = nil
    /// Set where the list knows better than by the song alone, which it may hold twice. Asked by the row, so
    /// that a change of songs draws the rows and not their page.
    var isPlayingOne: (() -> Bool?)? = nil
#if os(macOS)
    /// Set in a list that chooses its rows itself, and has their clicks, keys and menu.
    var macList: DulcetMacListRow? = nil
#endif
    let onPlay: (DulcetTrack) -> Void
    private var metrics = DulcetSongRowMetrics()
    private var menuOffersAlbum: Bool { offersAlbum ?? (showsAlbum || showsArtwork) }

    var body: some View {
#if os(macOS)
        if macList == nil {
            listing
        } else if let track = item.playableTrack {
            row(track)
        } else {
            unplayableRow
        }
#else
        listing
#endif
    }

    @ViewBuilder private var listing: some View {
        if let track = item.playableTrack {
            if item.isUnavailableOffline {
                row(track).onUnavailableTap {
#if os(iOS)
                    if store.downloadState(for: track) != .missingFile, store.connectionNotice.say(toSong: true) { return }
#endif
                    let message = store.downloadState(for: track) == .missingFile
                        ? DulcetStrings.downloadMissingOfflineHint
                        : DulcetStrings.readerPlaysOnReconnect
                    store.librarySession?.post(message)
                }
#if os(tvOS)
                .dulcetTrackContextMenu(track: withDownloadState(track), queueAddition: queueAddition,
                    offersAlbum: menuOffersAlbum, publishedRating: item.rating)
#elseif os(macOS)
                .contextMenu {
                    DulcetTrackMenuItems(track: withDownloadState(track), onPlay: nil, queueAddition: queueAddition, offersAlbum: menuOffersAlbum,
                                         publishedRating: item.rating, onDownload: downloadAction(track), onNavigate: {}, unavailableOffline: true)
                }
#else
                .contextMenu {
                    Section { DulcetSongPlacesMenuItems(track: track, offersAlbum: menuOffersAlbum) }
                    DulcetTrackDownloadMenuItem(state: store.downloadState(for: track), onDownload: downloadAction(track))
                    if let target = item.favouriteTarget {
                        DulcetMyLibraryButton(target: target, albumRawID: item.albumID?.rawID, menu: true)
                    }
                }
#endif
            } else {
                row(track)
#if os(macOS)
                    .dulcetTrackContextMenu(
                        track: withDownloadState(track),
                        onPlay: { onPlay(track) },
                        queueAddition: queueAddition,
                        offersAlbum: menuOffersAlbum,
                        publishedRating: item.rating,
                        onDownload: downloadAction(track)
                    )
#endif
            }
        } else {
            // The server never gave this track's length: listed with the list's chrome, and
            // never handed to the player, so no play action and no bright title.
            unplayableRow
                .contextMenu {
                    if let target = item.favouriteTarget {
                        DulcetMyLibraryButton(target: target, albumRawID: item.albumID?.rawID, menu: true)
                    }
                }
        }
    }

    /// The heart sits beside the row, except at the accessibility text sizes, where it joins the
    /// row's own meta line under the full-width title. Never inside on a television: a control
    /// nested in a focused row's label cannot take focus of its own there.
    private var showsTrailingHeart: Bool {
#if os(tvOS)
        true
#else
        !dynamicTypeSize.isAccessibilitySize
#endif
    }

    @ViewBuilder
    private var rowHeart: some View {
        if !showsTrailingHeart, let target = item.favouriteTarget {
            DulcetFavouriteButton(target: target, published: item.isFavourite, title: item.displayTitle)
        }
    }

    private var unplayableRow: some View {
        HStack(alignment: .center, spacing: DulcetSpacing.xs) {
            // The same columns as `DulcetTrackRow`, so this row's title lines up with its neighbours.
            if DulcetSongRowMetrics.hasNumberColumn(showsIndex: showsIndex, showsArtwork: showsArtwork) {
                let font: Font = showsArtwork ? .caption.monospacedDigit() : .callout.monospacedDigit()
                ZStack(alignment: .trailing) {
                    if showsIndex {
                        Text(String(index))
                            .font(font)
                            .dulcetForeground(.secondaryTextOnWindow)
                    }
                }
                .frame(minWidth: metrics.indexColumnWidth, alignment: .trailing)
                .accessibilityHidden(true)
            }
            if showsArtwork {
                DulcetArtworkView(artwork: item.artwork, size: metrics.artworkSize, muted: true)
            }
            VStack(alignment: .leading, spacing: 0) {
                Text(item.displayTitle)
                    .font(showsArtwork ? DulcetSongRowMetrics.coverRowTitleFont : .body)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                if !unplayableSubtitle.isEmpty {
                    Text(unplayableSubtitle)
                        .font(DulcetSongRowMetrics.coverRowDetailFont)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                }
            }
            Spacer(minLength: DulcetSpacing.xs)
            Text(DulcetStrings.readerTrackDurationUnknown)
                .font(.subheadline.monospacedDigit())
                .dulcetForeground(.secondaryTextOnWindow)
        }
        .padding(.vertical, DulcetMetrics.denseRowVerticalPadding)
        .frame(minHeight: DulcetMetrics.rowMinHeight(artwork: showsArtwork))
        .accessibilityElement(children: .combine)
    }

    /// What the row can still say about the track: its artists, and its album where the list
    /// names albums. Either side may be missing; an empty pair is no line at all.
    private var unplayableSubtitle: String {
        let artistList = item.artistName.map { [$0] } ?? []
        let artists = showsArtist ? DulcetStrings.artistNames(artistList) : ""
        if showsAlbum, let album = item.albumTitle, !album.isEmpty {
            return artists.isEmpty ? album : dulcetTrackSubtitle(artists: artistList, album: album, showsArtist: showsArtist)
        }
        return artists
    }

    private func row(_ track: DulcetTrack) -> DulcetTrackRow<EmptyView> {
        let row = DulcetTrackRow(
            track: withDownloadState(track),
            showAlbum: showsAlbum,
            index: index,
            offline: item.isUnavailableOffline,
            // The number column marks the current song in a numbered listing, the artwork in
            // any other, as Music's do.
            isCurrent: isPlayingOne?() ?? store.isNowPlaying(track),
            showsArtwork: showsArtwork,
            showsIndex: showsIndex,
            albumArtists: albumArtists,
            queueAddition: queueAddition,
            onActivate: item.isUnavailableOffline ? nil : { onPlay(track) },
            onDownload: downloadAction(track),
            publishedRating: item.rating,
            // Identify the play control, not the parent shared with its More menu.
            activationIdentifier: item.isUnavailableOffline ? "dulcet.reader.track.unavailable" : "dulcet.reader.track"
        )
        .offeringAlbum(menuOffersAlbum)
        .showingArtist(showsArtist)
        .showingDuration(showsDuration)
        .libraryQuickAction(showsLibraryQuickAction ? item.favouriteTarget : nil, onlyAdds: libraryQuickActionOnlyAdds)
        .showingAdder(showsAdder, item.addedBy)
#if os(macOS)
        return row.inMacList(macList)
#else
        return row
#endif
    }

    /// The track as its download stands now: the reader's rows carry none of their own.
    private func withDownloadState(_ track: DulcetTrack) -> DulcetTrack {
        track.replacingDownloadState(store.downloadState(for: track))
    }

    /// Download is offered wherever a track the device can ask the server for is listed, and
    /// only where this device keeps downloads (spec §14.5).
    private func downloadAction(_ track: DulcetTrack) -> (() -> Void)? {
        store.downloadAction(for: item.downloadableTrack ?? track)
    }
}

extension View {
    /// Play, Shuffle, Play Next, Add to Queue, Favorite and Go to Artist for an album, a
    /// playlist or an artist. On tvOS the menu opens on a press and hold of the remote's clickpad.
    func dulcetReaderItemContextMenu(
        _ item: DulcetReaderItem,
        songs: DulcetLibraryQuery? = nil,
        onMenuOpenChange: ((Bool) -> Void)? = nil
    ) -> some View {
        modifier(DulcetReaderItemContextMenu(item: item, songs: songs, onMenuOpenChange: onMenuOpenChange))
#if !os(tvOS)
            .dulcetSongShareHost()
#endif
    }
}

extension DulcetReaderItem {
    /// Whether dragging this item can add tracks to the queue: an album or a playlist, whose
    /// tracks the reader reads on the drop. An artist or a genre has no track list of its own.
    var isQueueDraggable: Bool { trackListQuery != nil }
}

extension View {
    /// Lets an album or a playlist be dragged onto the queue (§3.1), whole and in the order the
    /// reader lists it, and on the Mac an album onto a playlist in the sidebar. Any other kind of
    /// item is left as it is.
    func dulcetReaderQueueDragSource(_ item: DulcetReaderItem, songs: DulcetLibraryQuery? = nil) -> some View {
        modifier(DulcetReaderQueueDragSource(item: item, songs: songs))
    }
}

private struct DulcetReaderQueueDragSource: ViewModifier {
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    var songs: DulcetLibraryQuery?

    @ViewBuilder
    func body(content: Content) -> some View {
        // Chosen by kind, which an item never changes, so no tile changes identity under a read.
#if os(macOS)
        if item.kind == .album {
            content.dulcetMacPlaylistDragSource(store: store, id: item.id, artwork: item.artwork,
                                                addition: .album(item.id.rawID, title: item.displayTitle))
        } else if item.kind == .playlist || item.kind == .playlistFolder {
            content.dulcetMacPlaylistMoveSource(store: store, item: item)
        } else {
            content
        }
#else
        if item.isQueueDraggable {
            content.dulcetDeferredQueueDragSource(
                store: store,
                artwork: item.artwork,
                title: item.displayTitle
            ) { completion in
                store.resolveReaderAddition(of: item, songs: songs, completion: completion)
            }
        } else {
            content
        }
#endif
    }
}

private struct DulcetReaderItemContextMenu: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// The page's list where it leaves songs out: what Play and the queue take.
    var songs: DulcetLibraryQuery?
    /// Told when the menu opens and closes, so a row can dress its own lifted preview.
    var onMenuOpenChange: ((Bool) -> Void)?

    func body(content: Content) -> some View {
#if os(tvOS)
        content.contextMenu { menuItems }
#elseif os(iOS)
        if item.isQueueDraggable || item.kind == .playlistFolder {
            // The system preview: an album or a playlist is also a drag source onto the queue,
            // which a custom preview stops from lifting out of the open menu (TRAPS 48). The shape
            // keeps that preview the row itself, lifted in place on a rounded platter: without it
            // a playlist row lifted bare and its artwork slid under the iPad sidebar (round 11).
            content
                .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: DulcetMetrics.artworkCornerRadius, style: .continuous))
                .contextMenu {
                    menuItems
                        .onAppear { onMenuOpenChange?(true) }
                        .onDisappear { onMenuOpenChange?(false) }
                }
        } else {
            content.contextMenu {
                menuItems
            } preview: {
                DulcetContextMenuPreview(
                    store: store,
                    artwork: item.artwork,
                    title: item.displayTitle,
                    subtitle: item.kind == .artist ? "" : item.artistName ?? "",
                    role: item.kind == .artist ? .artist : .cover
                )
            }
        }
#else
        content.contextMenu { menuItems }
#endif
    }

    private var menuItems: some View { DulcetReaderItemMenuItems(item: item, songs: songs).dulcetMenuGlyphs() }
}

struct DulcetReaderItemMenuItems: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let item: DulcetReaderItem
    /// False on a playlist's own page and in the sidebar, whose menus carry their own Rename and Delete.
    var offersPlaylistChanges = true
#if !os(tvOS)
    var complete: DulcetDiscoverDestination?
    var count: Int?
#endif
    /// Known tracks when shown on an album's own detail page, for exact Download / Remove Download state.
    var albumTracks: [DulcetTrack]? = nil
    /// The page's list where it leaves songs out, as Downloaded's does: what Play and the queue take.
    var songs: DulcetLibraryQuery? = nil

    private var albumHasWaitingForWiFi: Bool {
        guard item.kind == .album, store.canDownload else { return false }
        guard let albumTracks, !albumTracks.isEmpty else {
            return store.albumHasDownloadsWaitingForWiFi(item.id)
        }
        return albumTracks.contains { store.downloadState(for: $0) == .waitingForWiFi }
    }

    private var albumOffersDownload: Bool {
        guard item.kind == .album, store.canDownload else { return false }
        guard let albumTracks, !albumTracks.isEmpty else { return true }
        return !DulcetPresentationStore.tracksToDownload(albumTracks, state: { store.downloadState(for: $0) }).isEmpty
    }

    private var albumOffersRemoveDownload: Bool {
        guard item.kind == .album, store.downloadsEnabled else { return false }
        if let albumTracks, !albumTracks.isEmpty {
            return albumTracks.contains { track in
                let state = store.downloadState(for: track)
                return state == .downloaded || state == .stale || state == .queued || state == .downloading
                    || state == .waitingForWiFi || state == .waitingForSpace
            }
        }
        return item.playability == .downloaded
    }

    /// A native menu draws at the system's text size, and a toolbar menu's content does not read
    /// it through the environment, so the system's own setting decides here as well.
#if os(iOS)
    private var collapsesPlayActions: Bool {
        dynamicTypeSize.isAccessibilitySize || UIApplication.shared.preferredContentSizeCategory.isAccessibilityCategory
    }
#endif

    @ViewBuilder
    var body: some View {
        if item.kind == .playlistFolder {
#if !os(tvOS)
            DulcetPlaylistFolderMenuItems(item: item)
#endif
        } else {
            musicItems
        }
    }

    @ViewBuilder private var musicItems: some View {
#if os(iOS)
        if collapsesPlayActions && item.trackListQuery != nil {
            if let target = item.favouriteTarget { DulcetMyLibraryButton(target: target, menu: true) }
            if offersPlayActions {
                Button(DulcetStrings.play, systemImage: "play") { store.resolveAndPlay(item, shuffle: false, songs: songs) }
                Button(DulcetStrings.shuffle, systemImage: "shuffle") { store.resolveAndPlay(item, shuffle: true, songs: songs) }
            }
            Menu { secondaryMenuItems } label: { Label(DulcetStrings.more, systemImage: "ellipsis.circle") }
        } else if item.kind == .album { albumMenuItems } else { fullMenuItems }
#elseif os(macOS)
        if item.kind == .artist {
            Section(item.displayTitle) { fullMenuItems }
        } else {
            fullMenuItems
        }
#else
        fullMenuItems
#endif
    }

    /// Offline, an album or playlist with nothing on this device cannot play: its menu hides play
    /// and queue actions instead of dimming them (§16.14).
    private var offersPlayActions: Bool { item.trackListQuery != nil && !item.isUnavailableOffline }

    @ViewBuilder private var share: some View {
#if !os(tvOS)
        DulcetShareCollectionMenuItem(item: item, complete: complete, count: count)
#endif
    }

    @ViewBuilder private var secondaryMenuItems: some View {
        if store.queueEditingEnabled, offersPlayActions {
            Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") { store.resolveAndQueue(item, next: true, songs: songs) }
            Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") { store.resolveAndQueue(item, next: false, songs: songs) }
        }
        if item.kind == .artist {
            DulcetCreateStationMenuItem(seed: item.id, title: item.displayTitle, kind: .artist)
        }
        DulcetLibraryPinControl(item: item, menu: true)
        if let target = item.favouriteTarget { DulcetFavouriteMenuItem(target: target, published: item.isFavourite) }
        if albumHasWaitingForWiFi {
            Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle") {
                store.resolveAndDownload(item, knownTracks: albumTracks, downloadNow: true)
            }
            .accessibilityIdentifier("dulcet.album.downloadNow")
        } else if albumOffersDownload {
            Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                store.resolveAndDownload(item, knownTracks: albumTracks)
            }
            .accessibilityIdentifier("dulcet.album.download")
        }
        if albumOffersRemoveDownload {
            Button(DulcetStrings.removeDownload, systemImage: "minus.circle", role: .destructive) {
                store.resolveAndRemoveDownload(item, knownTracks: albumTracks)
            }
            .accessibilityIdentifier("dulcet.album.remove-download")
        }
        DulcetPlaylistLibraryMenuItems(item: item)
        DulcetPlaylistDownloadMenuItem(item: item)
        share
        if item.kind == .album, let artistID = item.artistID {
            Button(DulcetStrings.goToArtist, systemImage: "music.mic") { store.showReaderPage(.artist(artistID)) }
        }
        DulcetPlaylistItemMenuItems(item: item, offersChanges: offersPlaylistChanges)
    }

#if os(iOS)
    /// As a song's menu and Music's album menu: three icons in one row, then what plays, where it leads and where it is kept.
    @ViewBuilder private var albumMenuItems: some View {
        ControlGroup {
            if albumHasWaitingForWiFi || albumOffersDownload {
                Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                    store.resolveAndDownload(item, knownTracks: albumTracks, downloadNow: albumHasWaitingForWiFi)
                }
                .accessibilityIdentifier("dulcet.album.download")
            } else if albumOffersRemoveDownload {
                removeDownload(DulcetStrings.remove)
            }
            if let target = item.favouriteTarget { DulcetFavouriteMenuItem(target: target, published: item.isFavourite, short: true) }
            DulcetShareCollectionMenuItem(item: item, complete: complete, count: count, short: true)
        }
        if offersPlayActions {
            Section {
                Button(DulcetStrings.play, systemImage: "play") { store.resolveAndPlay(item, shuffle: false, songs: songs) }
                Button(DulcetStrings.shuffle, systemImage: "shuffle") { store.resolveAndPlay(item, shuffle: true, songs: songs) }
                if store.queueEditingEnabled {
                    Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") { store.resolveAndQueue(item, next: true, songs: songs) }
                    Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") { store.resolveAndQueue(item, next: false, songs: songs) }
                }
            }
        }
        if let artistID = item.artistID {
            Section {
                Button { store.showReaderPage(.artist(artistID)) } label: {
                    DulcetPlaceLabel(title: DulcetStrings.goToArtist, name: item.artistName, symbol: "music.mic")
                }
            }
        }
        Section {
            DulcetPlaylistItemMenuItems(item: item, offersChanges: offersPlaylistChanges)
            if let target = item.favouriteTarget { DulcetMyLibraryButton(target: target, menu: true) }
            DulcetLibraryPinControl(item: item, menu: true)
            // Part of it is here: the icon offers the rest.
            if albumOffersRemoveDownload, albumHasWaitingForWiFi || albumOffersDownload { removeDownload(DulcetStrings.removeDownload) }
        }
    }

    private func removeDownload(_ title: String) -> some View {
        Button(title, systemImage: "minus.circle", role: .destructive) { store.resolveAndRemoveDownload(item, knownTracks: albumTracks) }
            .accessibilityLabel(DulcetStrings.removeDownload)
            .accessibilityIdentifier("dulcet.album.remove-download")
    }
#endif

    /// Grouped as Music's album menu is, a divider between each: play, queue, keep and mark
    /// (pin, library, favorite, download), then go elsewhere (artist, playlists).
    @ViewBuilder
    private var fullMenuItems: some View {
        if offersPlayActions {
            Section {
                Button(DulcetStrings.play, systemImage: "play") { store.resolveAndPlay(item, shuffle: false, songs: songs) }
                Button(DulcetStrings.shuffle, systemImage: "shuffle") { store.resolveAndPlay(item, shuffle: true, songs: songs) }
            }
            if store.queueEditingEnabled {
                Section {
                    Button(DulcetStrings.playNext, systemImage: "text.line.first.and.arrowtriangle.forward") {
                        store.resolveAndQueue(item, next: true, songs: songs)
                    }
                    Button(DulcetStrings.addToQueue, systemImage: "text.line.last.and.arrowtriangle.forward") {
                        store.resolveAndQueue(item, next: false, songs: songs)
                    }
                }
            }
        }
        Section {
            if item.kind == .artist {
                DulcetCreateStationMenuItem(seed: item.id, title: item.displayTitle, kind: .artist)
            }
            DulcetLibraryPinControl(item: item, menu: true)
            if let target = item.favouriteTarget {
                DulcetMyLibraryButton(target: target, menu: true)
                DulcetFavouriteMenuItem(target: target, published: item.isFavourite)
            }
            if albumHasWaitingForWiFi {
                Button(DulcetStrings.downloadNow, systemImage: "arrow.down.circle") {
                    store.resolveAndDownload(item, knownTracks: albumTracks, downloadNow: true)
                }
                .accessibilityIdentifier("dulcet.album.downloadNow")
            } else if albumOffersDownload {
                // Music's album menu offers Download; the same per-track requests a row makes.
                Button(DulcetStrings.download, systemImage: "arrow.down.circle") {
                    store.resolveAndDownload(item, knownTracks: albumTracks)
                }
                .accessibilityIdentifier("dulcet.album.download")
            }
            if albumOffersRemoveDownload {
                Button(DulcetStrings.removeDownload, systemImage: "minus.circle", role: .destructive) {
                    store.resolveAndRemoveDownload(item, knownTracks: albumTracks)
                }
                .accessibilityIdentifier("dulcet.album.remove-download")
            }
            DulcetPlaylistLibraryMenuItems(item: item)
            DulcetPlaylistDownloadMenuItem(item: item)
        }
        Section {
            share
            if item.kind == .album, let artistID = item.artistID {
                Button(DulcetStrings.goToArtist, systemImage: "music.mic") {
                    store.showReaderPage(.artist(artistID))
                }
            }
            DulcetPlaylistItemMenuItems(item: item, offersChanges: offersPlaylistChanges)
        }
    }
}

#if os(macOS)
/// The words over an album's buttons stand on them, so a status that came and went would move its name.
private struct DulcetKeepsStatusRoom: ViewModifier {
    func body(content: Content) -> some View {
        ZStack(alignment: .leading) {
            Text(verbatim: "\u{00A0}").font(.caption).accessibilityHidden(true)
            content
        }
    }
}
#endif

/// An album's download status under its detail header: mirrors playlist download status so a
/// person sees when tracks are waiting for Wi-Fi, downloading, or all on this device.
struct DulcetAlbumDownloadStatus: View {
    @Environment(DulcetPresentationStore.self) private var store
    let tracks: [DulcetTrack]

    var body: some View {
        if !tracks.isEmpty {
            let states = tracks.map { store.downloadState(for: $0) }
            let waitingCount = states.filter { $0 == .waitingForWiFi }.count
            let lacksSpace = states.contains(.waitingForSpace)
            let activeCount = states.filter { $0 == .queued || $0 == .downloading }.count
#if os(iOS)
            // The circle after Play says the rest.
            if waitingCount > 0 && activeCount == 0 {
                statusLabel(DulcetStrings.downloadWaitingForWiFi, systemImage: "arrow.down.circle.dotted")
            } else if lacksSpace {
                statusLabel(DulcetStrings.downloadNotEnoughSpace, systemImage: "arrow.down.circle.dotted")
            }
#else
            let downloadedCount = states.filter { $0 == .downloaded || $0 == .stale }.count
            if downloadedCount == tracks.count {
                statusLabel(DulcetStrings.downloaded, systemImage: "arrow.down.circle.fill")
            } else if waitingCount > 0 && activeCount == 0 {
                statusLabel(DulcetStrings.downloadWaitingForWiFi, systemImage: "arrow.down.circle.dotted")
            } else if lacksSpace {
                statusLabel(DulcetStrings.downloadNotEnoughSpace, systemImage: "arrow.down.circle.dotted")
            } else if activeCount > 0 {
                statusLabel(
                    DulcetStrings.playlistDownloading(downloadedCount, of: tracks.count),
                    systemImage: "arrow.down.circle"
                )
            }
#endif
        }
    }

    private func statusLabel(_ title: String, systemImage: String) -> some View {
        Label(title, systemImage: systemImage)
            .font(.caption)
            .dulcetForeground(.secondaryTextOnWindow)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("dulcet.album.downloadStatus")
    }
}

// MARK: - Grids and lists

/// A window's items as a grid of tiles, extending as it scrolls.
struct DulcetReaderGrid: View {
    let model: DulcetLibraryWindowModel
    let width: CGFloat
    /// The tiles' line under the title, when the item's own would repeat the page's; nil leaves
    /// each item's own line.
    var tileSubtitle: ((DulcetReaderItem) -> String?)? = nil
    var showsLibraryQuickActions = false
    /// The page a tile opens when it is not the item's own; nil opens the item's own page.
    var opens: ((DulcetReaderItem) -> DulcetReaderRoute?)? = nil
    /// Leading items that describe the list rather than belong to it, such as the artist a shelf is drawn from.
    var leadingItemsToSkip = 0

    var body: some View {
        DulcetArtworkGrid(items: Array((model.window?.items ?? []).dropFirst(leadingItemsToSkip)), width: width) { item, index, size in
            DulcetReaderTile(item: item, width: size, subtitle: tileSubtitle.flatMap { $0(item) },
                rank: model.query == .albums(.frequent) ? index + 1 : nil,
                takesFocusOnArrival: index == 0, showsLibraryQuickAction: showsLibraryQuickActions,
                opens: opens?(item))
                .id(item.id)
                .dulcetReaderRow(index + leadingItemsToSkip, in: model)
        }
    }

}

struct DulcetReaderEmptyState {
    let title: String
    let hint: String?
    let systemImage: String
    var action: DulcetStateAction? = nil
}

/// A page that is there within a moment shows no spinner first.
struct DulcetLateProgress: ViewModifier {
#if !os(tvOS)
    @State private var late = false

    func body(content: Content) -> some View {
        content
            .opacity(late ? 1 : 0)
            .task {
                guard (try? await Task.sleep(for: .milliseconds(400))) != nil else { return }
                late = true
            }
    }
#else
    func body(content: Content) -> some View { content }
#endif
}

/// The body of a list screen: its status, then its rows, or the statement in their place.
struct DulcetReaderListBody<Rows: View>: View {
    let model: DulcetLibraryWindowModel
    var subject: DulcetReaderCopy.Subject = .list
    /// A list that only ever shows its first so many rows -- an artist's Top Songs -- never offers
    /// Load More: more rows would not be drawn, and the device fallback behind Top Songs reports
    /// an open end it never reads past.
    var displayLimit: Int? = nil
    /// What an empty list says in place of the plain statement.
    var emptyState: DulcetReaderEmptyState? = nil
    @ViewBuilder let rows: (DulcetLibraryWindow) -> Rows

    /// Whether the screen offers Load More under its rows.
    static func offersLoadMore(_ window: DulcetLibraryWindow, displayLimit: Int?) -> Bool {
        displayLimit == nil && window.hasContent && window.growsAtEnd
            && !window.freshness.isConnectionFailure && window.freshness != .loading
    }

    var body: some View {
        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
            if let window = model.window {
                if let reason = window.itemsUnavailable, window.listsNothing {
                    DulcetReaderUnavailableView(reason: reason, subject: subject)
                } else if window.listsNothing, window.freshness != .loading, window.itemsState != .loading {
                    Group {
                        if let emptyState {
                            DulcetStateMessage(symbol: emptyState.systemImage, title: emptyState.title,
                                               message: emptyState.hint, action: emptyState.action)
                                .embeddedInScrollingPage(followsHeader: window.header != nil)
                        } else {
                            DulcetStateMessage(symbol: "music.note", title: DulcetStrings.readerEmptyList)
                                .embeddedInScrollingPage(followsHeader: window.header != nil)
                        }
                    }
#if os(tvOS)
                    .focusable()
#endif
                } else {
#if os(iOS)
                    if window.lacksRows(.above), displayLimit == nil { DulcetMissingRowsLine() }
#endif
                    rows(window)
#if os(iOS)
                    if window.lacksRows(.below), displayLimit == nil { DulcetMissingRowsLine() }
#endif
                    if window.freshness == .loading || window.itemsState == .loading {
                        ProgressView()
                            .modifier(DulcetLateProgress())
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, DulcetSpacing.sm)
                            .accessibilityLabel(DulcetStrings.loadingMore)
                    }
                }
                if Self.offersLoadMore(window, displayLimit: displayLimit) {
                    Button(DulcetStrings.libraryLoadMore) { model.loadMore() }
                        .accessibilityIdentifier("dulcet.library.loadMore")
                }
            } else {
                ProgressView()
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, DulcetSpacing.lg)
            }
        }
        .dulcetReaderFreshness(model.window?.freshness)
    }
}

#if os(iOS)
extension DulcetLibraryWindow {
    enum Edge { case above, below }

    /// Whether the server has rows before or after these that this device cannot show while it is away.
    func lacksRows(_ edge: Edge) -> Bool {
        guard freshness.isConnectionFailure, hasContent else { return false }
        // In an order of this device's own, no row stands before the first.
        return edge == .above ? order == .server && leadingOffset > 0 : growsAtEnd
    }
}

/// Stands where a list goes on that is only partly on this device.
private struct DulcetMissingRowsLine: View {
    var body: some View {
        Text(DulcetStrings.readerUnavailableList)
            .font(.footnote)
            .dulcetForeground(.secondaryTextOnWindow)
            .frame(maxWidth: .infinity)
            .padding(.vertical, DulcetSpacing.md)
    }
}

/// `DulcetReaderListBody` without a wrapping `VStack`, so each row emitted by `rows` stays its
/// own `List` cell and receives native `swipeActions`.
struct DulcetReaderListRows<Rows: View>: View {
    let model: DulcetLibraryWindowModel
    var subject: DulcetReaderCopy.Subject = .list
    var displayLimit: Int? = nil
    var emptyState: DulcetReaderEmptyState? = nil
    @ViewBuilder let rows: (DulcetLibraryWindow) -> Rows

    var body: some View {
        if let window = model.window {
            if let reason = window.itemsUnavailable, window.items.isEmpty {
                DulcetReaderUnavailableView(reason: reason, subject: subject)
            } else if window.items.isEmpty, window.freshness != .loading, window.itemsState != .loading {
                if let emptyState {
                    DulcetStateMessage(symbol: emptyState.systemImage, title: emptyState.title,
                                       message: emptyState.hint, action: emptyState.action)
                        .embeddedInList(followsHeader: window.header != nil)
                } else {
                    DulcetStateMessage(symbol: "music.note", title: DulcetStrings.readerEmptyList)
                        .embeddedInList(followsHeader: window.header != nil)
                }
            } else {
                if window.lacksRows(.above), displayLimit == nil { DulcetMissingRowsLine() }
                rows(window)
                if window.lacksRows(.below), displayLimit == nil { DulcetMissingRowsLine() }
                if window.freshness == .loading || window.itemsState == .loading {
                    ProgressView()
                        .modifier(DulcetLateProgress())
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, DulcetSpacing.sm)
                        .accessibilityLabel(DulcetStrings.loadingMore)
                }
            }
            if DulcetReaderListBody<EmptyView>.offersLoadMore(window, displayLimit: displayLimit) {
                Button(DulcetStrings.libraryLoadMore) { model.loadMore() }
                    .buttonStyle(.borderless)
                    .padding(.top, DulcetSpacing.xs)
                    .accessibilityIdentifier("dulcet.library.loadMore")
            }
        } else {
            ProgressView()
                .frame(maxWidth: .infinity)
                .padding(.vertical, DulcetSpacing.lg)
        }
    }
}
#endif

/// The controls above a `DulcetReaderListPage`'s rows. A `List` spaces none of its cells, so on
/// iOS they share one cell stacked with the page's section gap; elsewhere they join the page's
/// own stack unchanged.
struct DulcetReaderListHeader<Content: View>: View {
    @ViewBuilder let content: Content

    var body: some View {
#if os(iOS)
        VStack(alignment: .leading, spacing: DulcetSpacing.md) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.bottom, DulcetSpacing.md)
#else
        content
#endif
    }
}

/// A page of the library starts with its name large at the left, as Music's do. Left to itself it takes
/// the small centred name of the root it was opened from.
struct DulcetLargePageTitle: ViewModifier {
    @Environment(\.dulcetReaderPage) private var page
    let title: String
    var keepsTVNavigationBar = false
    /// The name standing in the page has left the screen, so the bar takes it.
    let scrolledAway: Bool
    /// The page inside names itself.
    var isNamedInside = false

#if os(iOS)
    /// An iPad's bar shows an opened page's name small and centred whatever is asked of it, so the
    /// page draws the name itself (``DulcetLibraryLineRow``). So does an iPhone's page whose name is too long for
    /// the bar, which would cut it off: "Because You Play Cha…".
    @MainActor static func standsInPage(_ title: String) -> Bool {
        guard UIDevice.current.userInterfaceIdiom != .pad else { return true }
        let font = UIFont.systemFont(ofSize: UIFont.preferredFont(forTextStyle: .largeTitle).pointSize, weight: .bold)
        return (title as NSString).size(withAttributes: [.font: font]).width > UIScreen.main.bounds.width - 2 * DulcetSpacing.md
    }
#endif

    @ViewBuilder func body(content: Content) -> some View {
#if os(iOS)
        if page == nil {
            content.dulcetNavigationTitle(title)
        } else if !Self.standsInPage(title) {
            content.dulcetNavigationTitle(title).toolbarTitleDisplayMode(.large)
        } else if isNamedInside {
            content
        } else if UIDevice.current.userInterfaceIdiom == .phone {
            // An iPhone's bar shows a name it was asked to remove until the page is first scrolled.
            content.dulcetDetailNavigationTitle(title, visible: scrolledAway)
        } else if #available(iOS 18.0, *) {
            // Hidden, not empty: the back button and VoiceOver still read the name.
            content.dulcetNavigationTitle(title)
                .toolbarTitleDisplayMode(.inline)
                .toolbar(removing: scrolledAway ? nil : .title)
        } else {
            content.dulcetDetailNavigationTitle(title, visible: scrolledAway)
        }
#else
        content.dulcetNavigationTitle(title, keepsTVNavigationBar: keepsTVNavigationBar)
#endif
    }
}

#if os(iOS)
/// Whether a page's own title has left the screen under the bar. Both edges are read on the screen itself: an iPad's
/// bar grows by a line when it takes the name, and against an inset that grew with it a title at rest counted as gone.
/// Judged once a layout is through, because a list opened anew for another order reports before it has its inset.
struct DulcetTitlePlaceReader: ViewModifier {
    @MainActor private final class Place {
        var bottom = CGFloat.infinity
        var barBottom: CGFloat = 0
        var wasRead = false
        var isAsked = false
    }
    @State private var place = Place()
    /// Where the page's safe area begins on the screen.
    let barBottom: CGFloat
    @Binding var isAbove: Bool

    func body(content: Content) -> some View {
        content
            .onPreferenceChange(DulcetTitleBottomOnScreen.self) { bottom in
                MainActor.assumeIsolated {
                    place.bottom = bottom
                    judge()
                }
            }
            .onChange(of: barBottom, initial: true) { _, edge in
                place.barBottom = edge
                judge()
            }
    }

    private func judge() {
        guard !place.isAsked else { return }
        place.isAsked = true
        Task { @MainActor in
            place.isAsked = false
            // A quick flick takes the title's row away before it reports its last place.
            let above = place.bottom.isFinite ? place.bottom < place.barBottom : place.wasRead
            if place.bottom.isFinite { place.wasRead = true }
            if above != isAbove { isAbove = above }
        }
    }
}
#endif

/// A song-row page hosted in a plain `List` on iOS so row `swipeActions` reach each song, and
/// forwarding to `DulcetReaderPage` on macOS and tvOS.
struct DulcetReaderListPage<Content: View>: View {
    let title: String
    var keepsTVNavigationBar = true
    var titleInHeader = false
    var sectionSpacing: CGFloat = DulcetSpacing.md
    var freshness: DulcetReaderFreshness? = nil
    /// The window this page scrolls, when it can be asked to move.
    var windowModel: DulcetLibraryWindowModel? = nil
    /// The order and filter the rows are in. On iPhone and iPad a new one opens at the top.
    var order: String? = nil
    var catalogIndexModel: DulcetLibraryWindowModel? = nil
    var albumArtwork: DulcetArtwork? = nil
    /// The songs in order, on a page whose rows are identified by position.
    var songOrder: [DulcetProviderItemID] = []
    /// What orders the page on Apple TV, where it stands on the first line.
    var tvControls: AnyView? = nil
    @State private var titleAboveViewport = false
    @ViewBuilder let content: (CGFloat) -> Content

    var body: some View {
#if os(iOS)
        let showsIndexBar = catalogIndexModel != nil
        let page = GeometryReader { geometry in
            let inset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let trailingInset = inset + (showsIndexBar ? DulcetCatalogIndexMetrics.trailingContentReserve : 0)
            ScrollViewReader { proxy in
                List {
                    Group {
                        if !titleInHeader { DulcetLibraryLineRow(title: title) }
                        content(geometry.size.width)
                    }
                    .listRowInsets(EdgeInsets(top: 0, leading: inset, bottom: 0, trailing: trailingInset))
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .environment(\.defaultMinListRowHeight, 0)
                .modifier(DulcetListMargins())
                .modifier(DulcetSystemScrollChrome())
                .coordinateSpace(name: "dulcet.detail.scroll")
                .modifier(DulcetTitlePlaceReader(barBottom: geometry.frame(in: .global).minY, isAbove: $titleAboveViewport))
                .modifier(DulcetListAnchoring(model: windowModel, proxy: proxy))
                .id(order)
                .dulcetReaderFreshness(freshness)
            }
            .overlay(alignment: .trailing) {
                if let catalogIndexModel {
                    DulcetCatalogIndexBar(model: catalogIndexModel)
                }
            }
        }
        .background {
            if let albumArtwork {
                DulcetPlayerBackdrop(artwork: albumArtwork, style: .album)
                    .ignoresSafeArea(.container, edges: .top)
            }
        }
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
        if titleInHeader {
            page.dulcetDetailNavigationTitle(title, visible: titleAboveViewport, showsArtworkUnderBar: albumArtwork != nil)
        } else {
            page.modifier(DulcetLargePageTitle(title: title, keepsTVNavigationBar: keepsTVNavigationBar,
                                               scrolledAway: titleAboveViewport))
        }
#else
        DulcetReaderPage(
            title: title,
            keepsTVNavigationBar: keepsTVNavigationBar,
            titleInHeader: titleInHeader,
            sectionSpacing: sectionSpacing,
            windowModel: windowModel,
            catalogIndexModel: catalogIndexModel,
            songOrder: songOrder,
            tvControls: tvControls,
            content: content
        )
#endif
    }
}

/// A scrolling page with the library's insets.
struct DulcetReaderPage<Content: View>: View {
    let title: String
    /// Apple TV's navigation bar floats its copy of the title over the content, dimmed, under
    /// the app's own section bar. A pushed page -- an album, a playlist -- already names itself in
    /// its own header, and hides it.
    var keepsTVNavigationBar = true
    var titleInHeader = false
    /// Whether the navigation bar takes this page's name.
    var namesBar = true
    /// The gap the page puts between its sections. A page whose sections can be empty (Listen
    /// Now hides a shelf with nothing in it) passes zero and spaces its visible sections itself,
    /// since a stack spaces an empty child like any other.
    var sectionSpacing: CGFloat = DulcetSpacing.md
    /// The window this page scrolls, when it can be asked to move.
    var windowModel: DulcetLibraryWindowModel? = nil
    /// The order and filter the rows are in. On iPhone and iPad a new one opens at the top.
    var order: String? = nil
    var catalogIndexModel: DulcetLibraryWindowModel? = nil
    var songOrder: [DulcetProviderItemID] = []
    /// On the Mac the title stands large in the page and leaves with it, as in Music's Home; the toolbar has none.
    var titleHeadsPage = false
    /// What orders the page on Apple TV, where it stands on the first line.
    var tvControls: AnyView? = nil
#if os(tvOS)
    @Environment(\.dulcetStandsBesideColumn) private var standsBesideColumn
#endif
    @State private var titleAboveViewport = false
#if os(tvOS)
    @State private var tvContentScrolled = false
#endif
#if os(macOS)
    @Environment(\.dulcetKeptPage) private var kept
#endif
    @ViewBuilder let content: (CGFloat) -> Content

    var body: some View {
#if os(iOS)
        let showsIndexBar = catalogIndexModel != nil
#else
        // On the Mac a typed letter goes to its place, as in Music.
        let showsIndexBar = false
#endif
        let page = GeometryReader { geometry in
            let horizontalInset = DulcetLibraryMetrics.horizontalInset(forWidth: geometry.size.width)
            let indexReserve = showsIndexBar ? DulcetCatalogIndexMetrics.trailingContentReserve : 0
            let trailingInset = horizontalInset + indexReserve
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: sectionSpacing) {
#if os(macOS)
                        if titleHeadsPage { DulcetMacPageHeading(title: title) }
#elseif os(iOS)
                        if !titleInHeader { DulcetLibraryLineRow(title: title).padding(.bottom, -sectionSpacing) }
#else
                        if standsBesideColumn || tvControls != nil { DulcetTVPageHeading(title: title) { tvControls } }
#endif
                        content(max(0, geometry.size.width - indexReserve))
                    }
                    .padding(.leading, horizontalInset)
                    .padding(.trailing, trailingInset)
#if os(iOS)
                    .modifier(DulcetListMargins(insidePage: true))
#else
                    .padding(.vertical, DulcetSpacing.md)
#endif
                    .frame(maxWidth: .infinity, alignment: .leading)
#if os(tvOS)
                    // Down from a control in the navigation bar (Albums' Sort) found nothing in this
                    // scroll view, even directly beneath it: the focus engine made no move at all, every
                    // time (run 42395056269, 0 of 80 presses, both Apple TV simulators). As a focus
                    // section the content is a target the bar can move into (42399996061, 20 of 20).
                    .focusSection()
#endif
                }
                .modifier(DulcetScrollTouchReader())
                .modifier(DulcetSystemScrollChrome())
#if os(tvOS)
                .modifier(DulcetTVScrolledAwayReader(scrolled: $tvContentScrolled))
#else
                .modifier(DulcetTakesLateParts(topIsShown: !titleAboveViewport))
#endif
                .coordinateSpace(name: "dulcet.detail.scroll")
#if os(iOS)
                .modifier(DulcetTitlePlaceReader(barBottom: geometry.frame(in: .global).minY, isAbove: $titleAboveViewport))
#else
                .onPreferenceChange(DulcetDetailTitleBottom.self) { titleAboveViewport = $0 < 0 }
#endif
                .modifier(DulcetListAnchoring(model: windowModel, proxy: proxy))
#if os(iOS)
                .id(order)
#endif
#if os(macOS)
                .modifier(DulcetMacSongReveal(proxy: proxy, songOrder: songOrder))
#endif
            }
            .frame(width: geometry.size.width, height: geometry.size.height)
        }
#if os(iOS)
        .overlay(alignment: .trailing) {
            if let catalogIndexModel {
                DulcetCatalogIndexBar(model: catalogIndexModel)
            }
        }
#endif
        .background(Color.dulcetWindow)
        .dulcetForeground(.primaryTextOnWindow)
#if os(tvOS)
        page.dulcetNavigationTitle(title, keepsTVNavigationBar: keepsTVNavigationBar, tvTitleScrolledAway: tvContentScrolled)
#else
        if titleInHeader {
            page.dulcetDetailNavigationTitle(title, visible: titleAboveViewport, enabled: namesBar)
        } else if titleHeadsPage {
#if os(macOS)
            // The window's title is that of the page showing, and a kept page may stand behind it.
            if kept != nil { page } else { page.dulcetNavigationTitle(title).dulcetMacTitleHeadsPage() }
#else
            page.dulcetNavigationTitle(title).dulcetMacTitleHeadsPage()
#endif
        } else {
            page.modifier(DulcetLargePageTitle(title: title, keepsTVNavigationBar: keepsTVNavigationBar,
                                               scrolledAway: titleAboveViewport))
        }
#endif
    }
}

// MARK: - Sections

extension DulcetLibrarySection {
    var title: String {
        switch self {
        case .home: DulcetStrings.readerHome
        case .albums: DulcetStrings.readerAlbums
        case .artists: DulcetStrings.readerArtists
        case .genres: DulcetStrings.readerGenres
        case .playlists: DulcetStrings.readerPlaylists
        case .favourites: DulcetStrings.readerFavorites
        }
    }

    var symbolName: String {
        switch self {
        case .home: "house"
        case .albums: "square.stack"
        case .artists: "music.mic"
        case .genres: "guitars"
        case .playlists: "music.note.list"
        case .favourites: "heart"
        }
    }
}

extension DulcetAlbumListType {
    var title: String {
        switch self {
        case .alphabeticalByName: DulcetStrings.readerSortTitle
        case .alphabeticalByArtist: DulcetStrings.readerSortArtist
        case .newest: DulcetStrings.readerSortRecentlyAdded
        case .recent: DulcetStrings.readerSortRecentlyPlayed
        case .frequent: DulcetStrings.readerSortMostPlayed
        case .highest: DulcetStrings.readerSortTopRated
        case .starred: DulcetStrings.readerSortFavorites
        case .random: DulcetStrings.readerSortRandom
        case .byYear: DulcetStrings.libraryReleaseDate
        }
    }
}

/// The screen for one section, at the root of the Library stack.
struct DulcetReaderSectionView: View {
    @Environment(DulcetPresentationStore.self) private var store
    let section: DulcetLibrarySection

    var body: some View {
        switch section {
        case .home: DulcetStorefrontView()
        case .albums: DulcetReaderAlbumsView()
        case .artists:
#if os(tvOS)
            DulcetReaderSimpleListView(query: .artists, title: section.title)
#else
            DulcetReaderSimpleListView(query: .artists, title: section.title)
#endif
        case .genres: DulcetReaderSimpleListView(query: .genres, title: section.title)
        case .playlists: DulcetPlaylistsView()
        case .favourites: DulcetReaderFavouritesView()
        }
    }
}

/// One row of a phone's Library list.
struct DulcetReaderHomeLink: View {
    let title: String
    let symbolName: String
    let identifier: String
    let action: () -> Void
    /// The icon's column grows with the label's text style, so a scaled symbol never reaches
    /// into the title at the accessibility sizes.
    @ScaledMetric(relativeTo: .title3) private var iconColumnWidth = 28

    var body: some View {
        Button(action: action) {
            HStack(spacing: DulcetSpacing.xs) {
                Image(systemName: symbolName)
                    .font(.title3)
                    .frame(width: iconColumnWidth)
                    .dulcetForeground(.accentIconOnWindow)
                    .accessibilityHidden(true)
                Text(title)
                    .font(.title3)
                    // A one-word label ("Downloaded") breaks mid-word at the accessibility
                    // sizes; keep it whole and let it shrink a little instead. Labels with
                    // spaces still wrap at word boundaries.
                    .lineLimit(Self.keepsWhole(title) ? 1 : nil)
                    .minimumScaleFactor(Self.keepsWhole(title) ? 0.7 : 1)
                    .dulcetForeground(.primaryTextOnWindow)
                Spacer()
                Image(systemName: "chevron.forward")
                    .font(.caption.weight(.semibold))
                    .dulcetForeground(.secondaryTextOnWindow)
                    .modifier(DulcetRowArrow())
                    .accessibilityHidden(true)
            }
            .frame(minHeight: 48)
            .contentShape(Rectangle())
        }
        .dulcetMediaButtonStyle()
        .accessibilityIdentifier(identifier)
        Divider()
    }

    /// A label with no word boundary is kept on one line rather than hyphenated.
    nonisolated static func keepsWhole(_ title: String) -> Bool {
        !title.contains(where: \.isWhitespace)
    }
}

/// Albums, in the order the person chose.
struct DulcetReaderAlbumsView: View {
    var body: some View {
#if os(macOS)
        DulcetMacAlbumsPage(title: DulcetStrings.readerAlbums)
#else
        DulcetReaderAlbumGridView(query: .allAlbums, title: DulcetStrings.readerAlbums, category: "albums")
#endif
    }
}

/// One album list as a grid, with its orders where it has a `category`.
struct DulcetReaderAlbumGridView: View {
    @Environment(DulcetPresentationStore.self) private var store
    let query: DulcetLibraryQuery
    let title: String
    var category: String?
    /// The Albums section's root keeps Apple TV's navigation bar; a pushed "See All" hides it.
    var keepsTVNavigationBar = true

    var body: some View {
        DulcetReaderScreen(query: query, showsDestinationStatus: true) { model in
            DulcetReaderPage(
                title: title,
                keepsTVNavigationBar: keepsTVNavigationBar,
                windowModel: model,
                order: category.map { store.listOrder($0, shown: model.window?.listOrder) },
                catalogIndexModel: DulcetCatalogIndex.isAvailable(for: query, albumsSort: model.window?.listOrder ?? "title") ? model : nil,
                tvControls: tvControls(model)
            ) { width in
                if let window = model.window, window.freshness == .loading,
                   window.order == .localView, window.hasContent {
                    Text(DulcetStrings.loadingAllAlbums)
                        .font(.footnote)
                        .dulcetForeground(.secondaryTextOnWindow)
                        .accessibilityIdentifier("dulcet.reader.albums.preview")
                }
#if os(iOS)
                if let category, model.window?.hasContent == true {
                    DulcetListPlayActions(identifier: "dulcet.albums") {
                        store.playAlbums(from: model, sourceName: store.serverSourceName(orList: title))
                    } shuffle: {
                        store.shuffleList(model, sourceName: store.serverSourceName(orList: title))
                    }
                    DulcetListOrderBar(category: category, offered: model.window?.orders)
                }
#endif
                DulcetReaderListBody(model: model) { _ in
                    DulcetReaderGrid(model: model, width: width, tileSubtitle: DulcetListOrder.albumLine(model.window?.listOrder), showsLibraryQuickActions: true)
                        .dulcetAwaitingOrder(store.awaitsOrder(category, model))
                }
            }
#if os(macOS)
            .modifier(DulcetMacAlbumTyping(model: model))
#endif
#if !os(tvOS)
            .dulcetPageBarItem(.sort, isShown: category != nil) {
                if let category {
#if os(macOS)
                    DulcetMacListOrderMenu(category: category, offered: model.window?.orders)
#else
                    DulcetListFilterMenu(category: category)
#endif
                }
            }
#endif
        }
    }

    /// A menu in Apple TV's navigation bar takes focus and never opens (the tour pressed it three times on
    /// a tvOS 27 simulator); the same control in the page does.
    private func tvControls(_ model: DulcetLibraryWindowModel) -> AnyView? {
#if os(tvOS)
        category.map { AnyView(DulcetLibraryCategoryControls(category: $0, offered: model.window?.orders)) }
#else
        nil
#endif
    }
}

/// Artists, genres or playlists: a list of rows opening their pages.
struct DulcetReaderSimpleListView: View {
    @Environment(DulcetPresentationStore.self) private var store
    let query: DulcetLibraryQuery
    let title: String

    private var artistsSort: String {
        store.librarySession?.libraryDepth.sorts["artists"] ?? "title"
    }

    /// Music's Artists has the names alone.
    private var showsCounts: Bool {
#if os(tvOS)
        true
#else
        query != .artists
#endif
    }

    var body: some View {
        DulcetReaderScreen(query: query, showsDestinationStatus: true) { model in
            page(model)
#if !os(tvOS)
            .dulcetPageBarItem(.sort, isShown: query == .artists) {
#if os(macOS)
                DulcetMacListOrderMenu(category: "artists", offered: model.window?.orders)
#else
                DulcetListFilterMenu(category: "artists")
#endif
            }
#endif
        }
    }

    @ViewBuilder private func page(_ model: DulcetLibraryWindowModel) -> some View {
#if os(macOS)
        if query == .artists, let artists = model.window?.items, !artists.isEmpty {
            DulcetMacArtistColumns(artists: artists, title: title)
        } else if query == .genres, let genres = model.window?.items, !genres.isEmpty {
            DulcetMacGenreColumns(genres: genres, title: title)
        } else {
            list(model)
        }
#elseif os(iOS)
        DulcetPadArtistColumns(isArtists: query == .artists, list: "server", artists: model.window?.items ?? [], title: title) { list(model) }
#else
        list(model)
#endif
    }

    private func list(_ model: DulcetLibraryWindowModel) -> some View {
        let showsIndex = DulcetCatalogIndex.isAvailable(for: query, artistsSort: artistsSort)
        return DulcetReaderPage(
            title: title,
            windowModel: model,
            order: query == .artists ? store.listOrder("artists") : nil,
            catalogIndexModel: showsIndex ? model : nil,
            tvControls: tvControls(model)
        ) { width in
#if os(iOS)
            if query == .artists, model.window?.hasContent == true { DulcetListOrderBar(category: "artists", offered: model.window?.orders) }
#endif
            DulcetReaderListBody(model: model) { window in
#if os(tvOS)
                if query == .artists { DulcetReaderGrid(model: model, width: width) } else { rows(window, of: model, lettered: false) }
#else
                rows(window, of: model, lettered: showsIndex)
#endif
            }
        }
    }

    private func tvControls(_ model: DulcetLibraryWindowModel) -> AnyView? {
#if os(tvOS)
        query == .artists ? AnyView(DulcetLibraryCategoryControls(category: "artists", offered: model.window?.orders)) : nil
#else
        nil
#endif
    }

    private func rows(_ window: DulcetLibraryWindow, of model: DulcetLibraryWindowModel, lettered showsIndex: Bool) -> some View {
        LazyVStack(alignment: .leading, spacing: 0) {
#if os(iOS)
            ForEach(DulcetLetteredRow.rows(window.items, lettered: showsIndex)) { row in
                switch row {
                case let .heading(letter, over: item):
                    DulcetLetterHeading(letter: letter).id(DulcetLetteredRow.HeadingID(item: item))
                case let .item(index, item, _):
                    DulcetReaderListRow(item: item, showsCounts: showsCounts, isSeparated: true)
                        .id(item.id)
                        .dulcetReaderRow(index, in: model)
                }
            }
#else
            ForEach(Array(window.items.enumerated()), id: \.element.id) { index, item in
                DulcetReaderListRow(item: item, showsCounts: showsCounts, isSeparated: true, takesFocusOnArrival: index == 0)
                    .id(item.id)
                    .dulcetReaderRow(index, in: model)
                DulcetTrackListSeparator()
            }
#endif
        }
    }
}

/// Favourites: artists, albums and tracks the person marked, grouped by kind.
struct DulcetReaderFavouritesView: View {
    @Environment(DulcetPresentationStore.self) private var store

    var body: some View {
        DulcetReaderScreen(query: .favourites, showsDestinationStatus: true) { model in
            if let window = model.window, window.items.isEmpty,
               window.freshness != .loading, window.itemsState != .loading,
               !isUnavailable(window.freshness) {
                DulcetStateMessage(symbol: "heart", title: DulcetStrings.readerNoFavorites)
#if os(tvOS)
                    // With nothing focusable, focus falls to the section bar, where Menu leaves
                    // the app and this pushed page can never be left.
                    .focusable()
#endif
                    .background(Color.dulcetWindow)
                    .dulcetForeground(.primaryTextOnWindow)
                    .dulcetNavigationTitle(DulcetStrings.readerFavorites, keepsTVNavigationBar: true)
                    .dulcetReaderFreshness(window.freshness)
            } else {
                favourites(model)
            }
        }
    }

    @ViewBuilder private func favourites(_ model: DulcetLibraryWindowModel) -> some View {
#if os(macOS)
        if let window = model.window, !window.items.isEmpty {
            DulcetMacFavoritesPage(model: model, window: window)
        } else {
            list(model)
        }
#else
        list(model)
#endif
    }

    private func list(_ model: DulcetLibraryWindowModel) -> some View {
        DulcetReaderListPage(title: DulcetStrings.readerFavorites, freshness: model.window?.freshness) { width in
#if os(iOS)
            DulcetReaderListRows(model: model) { window in
                favouritesRows(window, model: model)
            }
#else
            DulcetReaderListBody(model: model) { window in
                favouritesRows(window, model: model)
            }
#endif
        }
    }

    @ViewBuilder
    private func favouritesRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        let items = Array(window.items.enumerated())
        let artists = items.filter { $0.element.kind == .artist }
        let albums = items.filter { $0.element.kind == .album }
        let tracks = items.filter { $0.element.kind == .track }
        let playable = window.playableTracks
#if !os(tvOS)
        if !playable.isEmpty {
            DulcetTrackCollectionActions(tracks: playable, sourceName: DulcetStrings.readerFavorites,
                                         identifier: "dulcet.favourites", isOverList: true)
                .padding(.bottom, DulcetSpacing.md)
        }
#endif
        if !artists.isEmpty {
            header(DulcetStrings.readerArtists)
            ForEach(artists, id: \.element.id) { index, item in
                DulcetReaderListRow(item: item, takesFocusOnArrival: item.id == artists[0].element.id).dulcetReaderRow(index, in: model)
            }
        }
        if !albums.isEmpty {
            header(DulcetStrings.readerAlbums)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: favouriteTileSpacing) {
                    ForEach(albums, id: \.element.id) { index, item in
                        DulcetReaderTile(item: item, width: favouriteTileWidth,
                                         takesFocusOnArrival: artists.isEmpty && item.id == albums[0].element.id)
                            .dulcetReaderRow(index, in: model)
                    }
                }
#if os(tvOS)
                // Room for the lift and the caption it moves.
                .padding(.vertical, DulcetSpacing.md)
#endif
            }
            .scrollClipDisabled()
        }
        if !tracks.isEmpty {
            header(DulcetStrings.readerSongs)
            ForEach(Array(tracks.enumerated()), id: \.element.element.id) { position, entry in
                DulcetReaderTrackRow(item: entry.element, index: position + 1, showsIndex: false, showsLibraryQuickAction: true) { track in
                    store.playReaderTracks(
                        playable,
                        startingAt: track,
                        sourceKind: .library,
                        sourceID: nil,
                        sourceName: DulcetStrings.readerFavorites
                    )
                }
                .dulcetTakesFocusOnArrival(isEnabled: artists.isEmpty && albums.isEmpty && position == 0)
                .dulcetReaderRow(entry.offset, in: model)
                .dulcetSongRowSeparator(above: position > 0, songRowShowingIndex: false, artwork: true)
            }
        }
    }

    private func isUnavailable(_ freshness: DulcetReaderFreshness) -> Bool {
        if case .unavailable = freshness { return true }
        return false
    }

#if os(tvOS)
    /// The size of every other shelf tile on Apple TV.
    private let favouriteTileWidth: CGFloat = 300
    private let favouriteTileSpacing = DulcetSpacing.lg
#else
    private let favouriteTileWidth: CGFloat = 150
    private let favouriteTileSpacing = DulcetSpacing.sm
#endif

    private func header(_ title: String) -> some View {
        Text(title)
#if os(tvOS)
            // The size of every other shelf's heading, under the page's own title.
            .font(.title3.weight(.semibold))
#else
            .font(.title2.weight(.semibold))
#endif
            .accessibilityAddTraits(.isHeader)
            .padding(.top, DulcetSpacing.xs)
    }
}

// MARK: - Pages

/// A reader page on the Library stack.
struct DulcetReaderRouteView: View {
    let route: DulcetReaderRoute

    var body: some View { page.modifier(DulcetLibraryLine(route: route)) }

    @ViewBuilder private var page: some View {
        switch route {
#if !os(tvOS)
        case .wishlist: DulcetWishlistDestinationView()
        case let .discover(destination): DulcetDiscoverReaderDestinationView(destination: destination)
        case let .discoverPage(route): DulcetDiscoverHomeDestination(route: route)
#endif
        case .songs: DulcetLibrarySongsPage(downloaded: false)
#if os(iOS)
        case .downloaded: DulcetDownloadedRoot()
        case let .downloadedSection(section): DulcetDownloadedSectionPage(section: section)
#elseif os(macOS)
        case .downloaded, .downloadedSection: DulcetMacDownloadedPage()
#else
        case .downloaded, .downloadedSection: DulcetDownloadedPage()
#endif
        case let .listenNowShelf(shelf): DulcetListenNowShelfPage(shelf: shelf)
        case let .mix(shelf): DulcetListenNowShelfPage(shelf: shelf, isMix: true)
        case let .section(section): DulcetReaderSectionView(section: section)
        case let .album(id): DulcetReaderTrackListPage(query: .album(rawID: id.rawID), kind: .album, id: id)
        case let .downloadedAlbum(id): DulcetDownloadedAlbumPage(id: id)
        case let .playlist(id): DulcetPlaylistPage(id: id)
        case let .playlistFolder(id): DulcetPlaylistsView(folder: id)
        case let .artist(id): DulcetReaderArtistPage(id: id)
        case let .artistTopSongs(id): DulcetArtistTopSongsPage(id: id)
#if os(macOS)
        case let .artistReleases(id, group): DulcetMacArtistReleasesPage(id: id, group: group)
#endif
#if os(macOS)
        case let .genre(name): DulcetMacGenrePage(name: name)
#else
        case let .genre(name): DulcetReaderTrackListPage(query: .songsByGenre(name), kind: .genre, id: nil, genreName: name)
#endif
        case let .albumList(type): DulcetReaderAlbumGridView(query: .albums(type), title: type.title)
        case let .myLibrarySection(section): DulcetMyLibrarySectionPage(section: section)
        case let .serverSection(section): DulcetServerSectionPage(section: section)
#if os(iOS)
        case let .libraryArtist(id): DulcetLibraryArtistPage(id: id)
#endif
        }
    }
}

/// An album opened from Downloaded: its songs downloaded on this device, in album order with their
/// own numbers, the header counting them; Show Complete Album lists the whole album in place, as
/// Music's Downloaded does (spec §14.5.2).
struct DulcetDownloadedAlbumPage: View {
    let id: DulcetProviderItemID
    @State private var showsComplete = false

    var body: some View {
        DulcetReaderTrackListPage(
            query: showsComplete ? .album(rawID: id.rawID) : .downloadedAlbum(rawID: id.rawID),
            kind: .album,
            id: id,
            openedFromDownloaded: true,
            showCompleteAlbum: showsComplete ? nil : { showsComplete = true }
        )
        .id(showsComplete)
    }
}

/// An album, a playlist or a genre: a header, then its tracks.
struct DulcetReaderTrackListPage: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let query: DulcetLibraryQuery
    let kind: DulcetReaderItemKind
    let id: DulcetProviderItemID?
    var genreName: String?
    var openedFromDownloaded = false
    /// Set on Downloaded's view of an album: the row under its songs that lists the whole album.
    var showCompleteAlbum: (() -> Void)? = nil
#if os(iOS) || os(macOS)
    /// The complete album, when the server knows that songs of it are missing.
    @State private var complete: DulcetDiscoverDestination?
#endif
#if os(macOS)
    /// What was typed into Find in Album.
    @State private var typed = ""
    @State private var songList = DulcetMacSongList()
#endif

    var body: some View {
        DulcetReaderScreen(query: query, showsDestinationStatus: true) { model in
#if os(tvOS)
            // A television detail page uses the screen's width: art and actions on the left, the
            // tracks scrolling on the right. The accessibility text sizes keep the stacked page,
            // where the columns could not breathe.
            if !dynamicTypeSize.isAccessibilitySize {
                wideAlbumPage(model)
            } else {
                standardPage(model)
            }
#else
            standardPage(model)
                .modifier(DulcetCompleteAlbumLookup(
                    album: kind == .album && showCompleteAlbum == nil && model.window?.itemsState == .present ? id : nil,
                    songs: model.window?.items.count ?? 0, found: $complete))
#endif
        }
    }

    /// What the row under an album's songs opens: all songs of it here, or else the album with those the server lacks.
    private var opensCompleteAlbum: (() -> Void)? {
#if os(iOS) || os(macOS)
        if showCompleteAlbum == nil, let complete { return { store.pushReaderPage(.discover(complete)) } }
#endif
        return showCompleteAlbum
    }

    private func standardPage(_ model: DulcetLibraryWindowModel) -> some View {
        DulcetReaderListPage(
            title: title(model.window),
            keepsTVNavigationBar: !(kind == .album && model.window?.header != nil),
            titleInHeader: kind == .album ? model.window?.header != nil : kind == .genre && !Self.namesGenreInBar,
            freshness: model.window?.freshness,
            albumArtwork: kind == .album ? model.window?.header?.artwork : nil
        ) { width in
            if let window = model.window {
#if os(iOS)
                Group {
                    if kind == .genre { listActions(window) } else { header(window, width: width) }
                }
                .padding(.bottom, DulcetSpacing.md)
#else
                header(window, width: width)
#endif
                let subject: DulcetReaderCopy.Subject = window.header == nil ? (kind == .album ? .album : .list) : .albumTracks
#if os(iOS)
                DulcetReaderListRows(model: model, subject: subject) { window in
                    trackRows(window, model: model)
                }
#else
                DulcetReaderListBody(model: model, subject: subject) { window in
                    tracks(window, model: model)
                }
#endif
#if os(macOS)
                if kind == .album, showCompleteAlbum == nil, typed.isEmpty, window.itemsState == .present, let album = window.header {
                    DulcetMacMoreByArtist(album: album, width: width)
                }
#endif
            } else {
                ProgressView().modifier(DulcetLateProgress()).frame(maxWidth: .infinity, minHeight: 120)
            }
        }
#if os(iOS)
        .toolbar { pageToolbar(model.window) }
#elseif os(macOS)
        .dulcetPageBarItem(.action, isShown: libraryTarget(model.window) != nil) {
            if let item = model.window?.header, let target = libraryTarget(model.window) {
                DulcetMyLibraryButton(target: target, style: .toolbar, itemTitle: item.displayTitle)
                    .dulcetToolbarMenuTint()
            }
        }
        .dulcetPageBarItem(.more, isShown: model.window?.header != nil) {
            if let item = model.window?.header { moreMenu(item, model.window).dulcetToolbarMenuTint() }
        }
        .modifier(DulcetMacFindInAlbum(typed: $typed, isAlbum: kind == .album))
        .onChange(of: typed) { store.songSelection.reconcile(in: songList) }
        .onChange(of: model.window?.items) { _, items in
            if items?.isEmpty == true {
                songList.clear(in: store)
            } else if items != nil {
                store.songSelection.reconcile(in: songList)
            }
        }
#endif
    }

    /// A genre's name is the navigation bar's large title. The Mac has none, and its page names itself.
    private static var namesGenreInBar: Bool {
#if os(macOS)
        false
#else
        true
#endif
    }

#if os(tvOS)
    private func wideAlbumPage(_ model: DulcetLibraryWindowModel) -> some View {
        DulcetTVDetailColumns(title: title(model.window), ground: tvCover(model.window)) {
            if let window = model.window {
                wideAlbumHeader(window)
            } else {
                ProgressView().frame(maxWidth: .infinity, minHeight: 120)
            }
        } content: { _ in
            if let window = model.window {
                let subject: DulcetReaderCopy.Subject = window.header == nil ? (kind == .album ? .album : .list) : .albumTracks
                DulcetReaderListBody(model: model, subject: subject) { window in
                    tracks(window, model: model)
                }
            }
        }
    }

    /// An album's cover, or the first one a genre has.
    private func tvCover(_ window: DulcetLibraryWindow?) -> DulcetArtwork? {
        guard let window else { return nil }
        return kind == .genre ? DulcetPlaylistPresentation.mosaicCandidates(in: window.items).first : window.header?.artwork
    }

    /// The left column: artwork, the page's name and artists, the metadata line and the actions.
    private func wideAlbumHeader(_ window: DulcetLibraryWindow) -> some View {
        let item = window.header
        let playable = window.playableTracks
        return DulcetTVDetailHeader(title: title(window), titleIdentifier: "dulcet.\(kind.rawValue).title") {
            if kind == .genre {
                if let fallback = tvCover(window) {
                    DulcetCollectionArtwork(covers: DulcetPlaylistPresentation.mosaicCandidates(in: window.items),
                                            fallback: fallback, size: DulcetTVDetailMetrics.artworkSize)
                }
            } else if let item {
                DulcetArtworkView(artwork: item.artwork, size: DulcetTVDetailMetrics.artworkSize)
            }
        } detail: {
            if let item, !item.credits.isEmpty {
                DulcetArtistLink(credits: item.credits, font: .headline)
            }
            if let detail = detailLine(item, window: window), !detail.isEmpty {
                Text(detail)
                    .font(.caption)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .lineLimit(nil)
            }
        } actions: {
            Button {
                store.pressPlay(playTarget) {
                    store.playReaderTracks(playable, sourceKind: sourceKind, sourceID: id, sourceName: title(window))
                }
            } label: { DulcetPlayLabel(isPlaying: store.playsTarget(playTarget)) }
                .fixedSize()
                .disabled(playable.isEmpty)
                .dulcetTakesFocusOnArrival(isEnabled: !playable.isEmpty)
                .accessibilityIdentifier("dulcet.\(kind.rawValue).play")
            Button {
                store.playReaderTracks(playable, shuffle: true, sourceKind: sourceKind, sourceID: id, sourceName: title(window))
            } label: { Label(DulcetStrings.shuffle, systemImage: "shuffle") }
                .fixedSize()
                .disabled(playable.isEmpty)
                .accessibilityIdentifier("dulcet.\(kind.rawValue).shuffle")
            if let item {
                DulcetTVDetailMoreMenu(identifier: "dulcet.\(kind.rawValue).more") {
                    DulcetReaderItemMenuItems(
                        item: item,
                        albumTracks: kind == .album ? window.items.compactMap(\.downloadableTrack) : nil,
                        songs: showCompleteAlbum == nil ? nil : query
                    )
                }
            }
        }
    }

    /// More as a page control: a television reader page hides its navigation bar, so a toolbar
    /// item would leave its actions out of reach.
    private func pageMoreMenu(_ item: DulcetReaderItem, window: DulcetLibraryWindow) -> some View {
        Menu {
            DulcetReaderItemMenuItems(
                item: item,
                albumTracks: kind == .album ? window.items.compactMap(\.downloadableTrack) : nil,
                songs: showCompleteAlbum == nil ? nil : query
            )
        }
        label: { Image(systemName: "ellipsis") }
            .menuStyle(.button)
            .buttonBorderShape(.circle)
            .accessibilityLabel(DulcetStrings.more)
            .accessibilityIdentifier("dulcet.\(kind.rawValue).more")
    }
#endif

    private func title(_ window: DulcetLibraryWindow?) -> String {
        genreName ?? window?.header?.displayTitle ?? ""
    }

    /// An album's numbers are its running order. A genre on a television lists tracks as a playlist
    /// does, with art and no numbers.
    private static func numbersTracks(_ kind: DulcetReaderItemKind) -> Bool {
#if os(tvOS)
        kind != .genre
#else
        true
#endif
    }

    static func showsTrackDuration(_ kind: DulcetReaderItemKind) -> Bool {
#if os(iOS)
        // No song list on iPhone has room for it.
        kind != .album && UIDevice.current.userInterfaceIdiom != .phone
#else
        true
#endif
    }

    static func showsLibraryQuickAction(_ kind: DulcetReaderItemKind) -> Bool {
#if os(macOS)
        kind == .album || kind == .genre || kind == .playlist
#else
        kind == .album || kind == .genre
#endif
    }

    private var sourceKind: DulcetPlaybackQueueSourceKind {
        switch kind {
        case .album: .album
        case .playlist: .playlist
        default: .library
        }
    }

    /// What this page's Play stands for, so it shows Pause while the page's own music plays.
    private var playTarget: DulcetPlayTarget? {
        guard sourceKind != .library, let id else { return nil }
        return .collection(sourceKind, id)
    }

    @ViewBuilder
    private func header(_ window: DulcetLibraryWindow, width: CGFloat) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        let item = window.header
        DulcetDetailHeader(
            title: kind == .genre && Self.namesGenreInBar ? nil : (genreName ?? item?.displayTitle ?? String()),
            titleIdentifier: "dulcet.\(kind.rawValue).title",
            metadata: headerLine(item, window: window),
            arrangement: arrangement,
            artworkSize: kind == .genre ? 0 : arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
        ) { size in
            if let item, kind != .genre {
                DulcetArtworkView(artwork: item.artwork, size: size)
            }
        } credit: {
            if let item, !item.credits.isEmpty {
                DulcetArtistLink(credits: item.credits, font: .title3)
            }
        } accessory: {
            if kind == .album, showCompleteAlbum == nil, store.downloadsEnabled {
                DulcetAlbumDownloadStatus(tracks: window.items.compactMap(\.playableTrack))
#if os(macOS)
                    .modifier(DulcetKeepsStatusRoom())
#endif
            }
        } actions: {
#if os(tvOS)
            // Apple TV hides a pushed page's navigation bar, so More is a page control here.
            VStack(spacing: DulcetSpacing.xs) {
                playbackActions(window)
                if let item { pageMoreMenu(item, window: window).buttonStyle(.bordered) }
            }
#else
            playbackActions(window)
#endif
        }
    }

#if os(macOS)
    private func libraryTarget(_ window: DulcetLibraryWindow?) -> DulcetFavouriteTarget? {
        kind == .album && store.libraryIsPicked ? window?.header?.favouriteTarget : nil
    }
#endif

#if !os(tvOS)
    private func moreMenu(_ item: DulcetReaderItem, _ window: DulcetLibraryWindow?) -> some View {
        DulcetPageMoreMenu(identifier: "dulcet.\(kind.rawValue).more") {
            DulcetReaderItemMenuItems(
                item: item, complete: complete, count: showCompleteAlbum == nil ? window?.total : nil,
                albumTracks: kind == .album ? window?.items.compactMap(\.downloadableTrack) : nil,
                songs: showCompleteAlbum == nil ? nil : query
            )
        }
        .dulcetSongShareHost()
    }
#endif

#if os(iOS)
    /// The page's More. On iOS the header is a `List` cell, and a cell scrolled out of the list
    /// takes its toolbar items with it, so the page carries them instead of the header.
    @ToolbarContentBuilder
    private func pageToolbar(_ window: DulcetLibraryWindow?) -> some ToolbarContent {
        if let item = window?.header {
            if kind == .album, !openedFromDownloaded, store.libraryIsPicked, let target = item.favouriteTarget {
                ToolbarItem(placement: .primaryAction) {
                    DulcetMyLibraryButton(target: target, style: .glyph, itemTitle: item.displayTitle)
                }
            }
            ToolbarItem(placement: .primaryAction) { moreMenu(item, window).dulcetToolbarMenuTint() }
        }
    }
#endif

    @ViewBuilder
    private func playbackActions(_ window: DulcetLibraryWindow) -> some View {
#if os(iOS)
        if kind == .album {
            DulcetSongListActions {
                shuffleButton(window)
            } play: {
                playButton(window)
            } download: {
                if store.downloadsEnabled, let item = window.header { albumDownload(item, window: window) }
            }
        } else {
            pairedActions(window)
        }
#else
        pairedActions(window)
#endif
    }

    private func pairedActions(_ window: DulcetLibraryWindow) -> some View {
        DulcetCollectionActions {
            playButton(window)
        } secondary: {
            shuffleButton(window)
        }
    }

#if os(iOS)
    /// A genre is a list like Songs, and starts as it does.
    private func listActions(_ window: DulcetLibraryWindow) -> some View {
        let playable = window.playableTracks
        return DulcetListPlayActions(identifier: "dulcet.genre", shuffleName: "shuffle", isEnabled: !playable.isEmpty) {
            store.playSongs(of: query, shown: window, sourceName: title(window))
        } shuffle: {
            store.shuffleSongs(of: query, shown: window, sourceName: title(window))
        }
    }

    @ViewBuilder
    private func albumDownload(_ item: DulcetReaderItem, window: DulcetLibraryWindow) -> some View {
        let tracks = window.items.compactMap(\.downloadableTrack)
        let isAdded = item.favouriteTarget.map { store.librarySession?.myLibraryMembership($0) == .added } ?? false
        let comesByItself = isAdded && store.downloadsLibraryAdditions
        if let state = DulcetCollectionDownloadState(albumTracks: tracks, comesByItself: comesByItself, state: { store.downloadState(for: $0) }),
           store.canDownload || state == .here {
            DulcetCollectionDownloadAction(state: state, identifier: "dulcet.album.downloadAction") { now in
                store.resolveAndDownload(item, knownTracks: tracks, downloadNow: now)
            } remove: {
                store.resolveAndRemoveDownload(item, knownTracks: tracks)
            }
        }
    }
#endif

    /// Between two circles Play is as wide as Music's.
    private var fillsPlay: Bool {
#if os(iOS)
        kind == .album
#else
        false
#endif
    }

    private func playButton(_ window: DulcetLibraryWindow) -> some View {
        let playable = window.playableTracks
        return DulcetHeaderPlayAction(isEnabled: !playable.isEmpty, fillsWidth: fillsPlay, isCollectionAction: true,
                                      isPlaying: store.playsTarget(playTarget)) {
            store.pressPlay(playTarget) {
                store.playReaderTracks(playable, sourceKind: sourceKind, sourceID: id, sourceName: title(window))
            }
        }
        .dulcetTakesFocusOnArrival(isEnabled: !playable.isEmpty)
        .accessibilityIdentifier("dulcet.\(kind.rawValue).play")
    }

    private func shuffleButton(_ window: DulcetLibraryWindow) -> some View {
        let playable = window.playableTracks
        return DulcetHeaderShuffleAction(isEnabled: !playable.isEmpty) {
            store.playReaderTracks(playable, shuffle: true, sourceKind: sourceKind, sourceID: id, sourceName: title(window))
        }
        .accessibilityIdentifier("dulcet.\(kind.rawValue).shuffle")
    }

    /// The line under the name. On the Mac it keeps its room while the page is read, so the name above it stays put.
    private func headerLine(_ item: DulcetReaderItem?, window: DulcetLibraryWindow) -> String? {
        let line = detailLine(item, window: window)
#if os(macOS)
        if window.itemsState == .loading, (line ?? "").isEmpty { return "\u{00A0}" }
#endif
        return line
    }

    private func detailLine(_ item: DulcetReaderItem?, window: DulcetLibraryWindow) -> String? {
        if kind == .album {
            return DulcetStrings.albumMetadata(
                genre: item?.genre,
                year: item?.year,
                originalReleaseDate: item?.originalReleaseDate,
                trackCount: showCompleteAlbum == nil ? (item?.songCount ?? window.total) : item?.songCount,
                downloadedCount: showCompleteAlbum == nil ? nil : window.total,
                dolbyAtmos: window.items.contains(where: \.hasAtmosMix)
            )
        }
        var parts: [String] = []
        if let genre = item?.genre, !genre.isEmpty { parts.append(genre) }
        if let year = item?.displayReleaseYear { parts.append(String(year)) }
        if let count = item?.songCount ?? window.total {
            parts.append(DulcetStrings.readerCount(.tracks, count))
        }
        if let owner = item?.owner, !owner.isEmpty, kind == .playlist { parts.append(owner) }
        return parts.joined(separator: " \u{00B7} ")
    }

    @ViewBuilder
    private func tracks(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        LazyVStack(alignment: .leading, spacing: 0) {
            trackRows(window, model: model)
        }
    }

    private struct SongRow {
        let index: Int
        let item: DulcetReaderItem
        /// The disc of the song shown above, nil for the first.
        let previousDisc: Int?
    }

    /// The page's songs, on the Mac those that Find in Album finds, each at its own place.
    private func rows(of window: DulcetLibraryWindow) -> [SongRow] {
        var shown = Array(window.items.enumerated())
#if os(macOS)
        let words = DulcetMacTypedWords(typed)
        if !words.isEmpty { shown = shown.filter { words.matches($0.element) } }
#endif
        return shown.enumerated().map { place, song in
            SongRow(index: song.offset, item: song.element,
                    previousDisc: place == 0 ? nil : shown[place - 1].element.discNumber)
        }
    }

    @ViewBuilder
    private func trackRows(_ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel) -> some View {
        let playable = window.playableTracks
        let discs = Set(window.items.compactMap(\.discNumber))
        let albumArtists = window.header?.artistName.map { [$0] } ?? []
        let rows = rows(of: window)
        // Downloaded's view leaves songs out, so each keeps its own number on the album.
        let number = { (row: SongRow) in
            showCompleteAlbum != nil ? (row.item.trackNumber ?? row.index + 1) : window.leadingOffset + row.index + 1
        }
        let play = { (track: DulcetTrack) in
            if kind == .genre { return store.playSong(track, in: window, of: query, sourceName: title(window)) }
            store.playReaderTracks(playable, startingAt: track, sourceKind: sourceKind, sourceID: id, sourceName: title(window))
        }
#if os(macOS)
        let _ = songList.show(rows.map { (number($0), $0.item) }, in: store, sourceName: title(window),
                              sourceKind: sourceKind, sourceID: id, play: play)
#endif
        ForEach(rows, id: \.item.id) { row in
            let (index, item) = (row.index, row.item)
            let startsDisc = kind == .album && discs.count > 1
                && item.discNumber != nil
                && row.previousDisc != item.discNumber
            if startsDisc, let disc = item.discNumber {
                Text(DulcetStrings.discTitle(disc))
                    .font(.headline)
                    .dulcetForeground(.secondaryTextOnWindow)
                    .padding(.top, DulcetSpacing.sm)
                    .accessibilityAddTraits(.isHeader)
            }
            DulcetReaderTrackRow(
                item: item,
                index: number(row),
                showsIndex: Self.numbersTracks(kind),
                showsAlbum: kind != .album,
                showsArtwork: kind != .album,
                showsDuration: Self.showsTrackDuration(kind),
                albumArtists: albumArtists,
                showsLibraryQuickAction: Self.showsLibraryQuickAction(kind),
                libraryQuickActionOnlyAdds: kind == .album,
                onPlay: play
            )
            .dulcetReaderRow(index, in: model)
            // Between rows only: none above the first row, and none right below a disc's title.
            .dulcetSongRowSeparator(
                above: index != rows.first?.index && !startsDisc,
                songRowShowingIndex: Self.numbersTracks(kind),
                artwork: kind != .album
            )
#if os(macOS)
            .environment(\.dulcetMacSongList, songList)
#endif
        }
#if os(macOS)
        if rows.isEmpty, !window.items.isEmpty {
            DulcetMacNothingFound(underHeader: true).frame(maxWidth: .infinity)
        } else if kind == .album, rows.count == window.items.count {
            DulcetMacAlbumLastLine(window: window, countsWholeAlbum: showCompleteAlbum == nil)
        }
#endif
        if let opensCompleteAlbum {
            Button(DulcetStrings.showCompleteAlbum, action: opensCompleteAlbum)
                .buttonStyle(.borderless)
                .dulcetForeground(.accentTextOnWindow)
                .frame(maxWidth: .infinity, minHeight: DulcetMetrics.minimumTouchTarget)
                .contentShape(Rectangle())
                .padding(.top, DulcetSpacing.sm)
                .accessibilityIdentifier("dulcet.album.showComplete")
        }
    }
}

/// An artist: a header, then the artist's albums.
struct DulcetReaderArtistPage: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID
    /// The title of the list this page stands beside, which names the window and says what is offline.
    var listTitle: String? = nil

    /// On iPad the list beside this page has its own title, and this page says no second one.
#if os(iOS)
    private static let listNamesBar = true
#else
    private static let listNamesBar = false
#endif

    /// The artist's Play shows Pause while music played from this artist is sounding.
    private var artistTarget: DulcetPlayTarget { .collection(.artist, id) }

    var body: some View {
#if os(tvOS)
        if dynamicTypeSize.isAccessibilitySize {
            stackedPage
        } else {
            DulcetTVArtistDetail(id: id)
        }
#else
        stackedPage
#endif
    }

    private var stackedPage: some View {
        DulcetReaderScreen(query: .artist(rawID: id.rawID), showsDestinationStatus: listTitle == nil) { model in
          DulcetReaderScreen(query: .artistTopSongs(rawID: id.rawID)) { topSongs in
#if os(iOS)
            // An artist's page opens on the artist's picture, edge to edge, as Music's does. Beside the list
            // of names on iPad there is no room for one, and the list has the bar.
            if listTitle == nil {
                heroPage(model: model, topSongs: topSongs)
            } else {
                readerPage(model: model, topSongs: topSongs)
            }
#elseif os(macOS)
            if listTitle == nil, !dynamicTypeSize.isAccessibilitySize {
                photoPage(model: model, topSongs: topSongs)
            } else {
                readerPage(model: model, topSongs: topSongs)
            }
#else
            readerPage(model: model, topSongs: topSongs)
#endif
          }
        }
#if !os(tvOS)
        .dulcetReadsPlaylist(store, ofArtist: id)
#endif
    }

#if !os(tvOS)
    private func isAnswered(_ topSongs: DulcetLibraryWindowModel) -> Bool {
        topSongs.window.map { $0.freshness != .loading && $0.itemsState != .loading } ?? false
    }

    private func songsOverAlbums(
        _ window: DulcetLibraryWindow, model: DulcetLibraryWindowModel, topSongs: DulcetLibraryWindowModel, width: CGFloat
    ) -> some View {
        DulcetArrivesTogether(isReady: isAnswered(topSongs)) {
            DulcetJoinsLate(hasCome: DulcetArtistTopSongs.showsSection(topSongs.window)) {
                DulcetArtistTopSongsSection(id: id, model: topSongs)
                    .accessibilityIdentifier("dulcet.artist.topSongs")
            } rest: {
                DulcetArtistPlaylistRow(id: id).padding(.bottom, DulcetSpacing.md)
                DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks) { _ in
                    DulcetArtistDiscography(items: window.items, width: width)
                }
            }
        }
    }
#endif

#if os(macOS)
    private func photoPage(model: DulcetLibraryWindowModel, topSongs: DulcetLibraryWindowModel) -> some View {
        DulcetMacArtistPhotoPage(title: model.window?.header?.displayTitle ?? "") { height, barBottom in
            if let header = model.window?.header {
                let albums = model.window?.items.filter { $0.kind == .album } ?? []
                let playable = topSongs.window?.playableTracks ?? []
                DulcetArtistHero(
                    title: header.displayTitle,
                    metadata: nil,
                    artwork: header.artwork,
                    fallback: DulcetArtistHeroLayout.newestAlbum(albums)?.artwork,
                    height: height,
                    barBottom: barBottom
                ) {
                    DulcetMacArtistPhotoActions(isEnabled: !playable.isEmpty || !albums.isEmpty,
                                                isPlaying: store.playsTarget(artistTarget)) {
                        store.pressPlay(artistTarget) {
                            store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: false)
                        }
                    } shuffle: {
                        store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: true)
                    }
                }
            } else {
                // The toolbar's own space while the artist loads, so nothing starts under it.
                Color.clear.frame(height: barBottom)
            }
        } menu: {
            if let header = model.window?.header { DulcetReaderItemMenuItems(item: header) }
        } content: { width in
            if let window = model.window {
                DulcetArrivesTogether(isReady: isAnswered(topSongs)) {
                    DulcetMacArtistTop(id: id, model: topSongs, width: width)
                    DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks) { _ in
                        DulcetMacArtistShelves(id: id, items: window.items, width: width)
                    }
                    DulcetMacSimilarArtists(id: id, width: width)
                }
            } else {
                ProgressView().frame(maxWidth: .infinity, minHeight: 120) // design-token: allow the shared artist page's loading placeholder
            }
        }
    }
#endif

#if os(iOS)
    private func heroPage(model: DulcetLibraryWindowModel, topSongs: DulcetLibraryWindowModel) -> some View {
        DulcetArtistHeroPage(title: model.window?.header?.displayTitle ?? "") { width, height, barBottom in
            if let header = model.window?.header {
                let albums = model.window?.items.filter { $0.kind == .album } ?? []
                let playable = topSongs.window?.playableTracks ?? []
                let hasMusic = !playable.isEmpty || !albums.isEmpty
                let isPlaying = store.playsTarget(artistTarget)
                let releases = model.window?.releaseCountLabel
                let play = {
                    store.pressPlay(artistTarget) {
                        store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: false)
                    }
                }
                let shuffle = {
                    store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: true)
                }
                DulcetArtistHero(
                    title: header.displayTitle,
                    metadata: releases,
                    artwork: header.artwork,
                    fallback: DulcetArtistHeroLayout.newestAlbum(albums)?.artwork,
                    height: height,
                    barBottom: barBottom,
                    withoutPhoto: AnyView(DulcetArtistPlainHeader(
                        title: header.displayTitle, metadata: releases, artwork: header.artwork, barBottom: barBottom,
                        actions: DulcetListPlayActions(identifier: "dulcet.artist", shuffleName: "shuffle", isEnabled: hasMusic,
                                                       isPlaying: isPlaying, play: play, shuffle: shuffle)
                    ))
                ) {
                    DulcetArtistHeroActions(isEnabled: hasMusic, isPlaying: isPlaying, play: play, shuffle: shuffle)
                }
                .toolbar {
                    ToolbarItem(placement: .primaryAction) {
                        Menu(DulcetStrings.more, systemImage: "ellipsis") { DulcetReaderItemMenuItems(item: header) }
                            .accessibilityLabel(DulcetStrings.more)
                            .accessibilityIdentifier("dulcet.artist.more")
                    }
                }
            } else {
                // The bar's own space while the artist loads, so the spinner is not under it.
                Color.clear.frame(height: barBottom)
            }
        } content: { width in
            if let window = model.window {
                songsOverAlbums(window, model: model, topSongs: topSongs, width: width)
            } else {
                ProgressView().frame(maxWidth: .infinity, minHeight: 120) // design-token: allow the shared artist page's loading placeholder
            }
        }
    }
#endif

    private func readerPage(model: DulcetLibraryWindowModel, topSongs: DulcetLibraryWindowModel) -> some View {
            DulcetReaderPage(title: listTitle ?? model.window?.header?.displayTitle ?? "", keepsTVNavigationBar: false,
                             titleInHeader: listTitle == nil || Self.listNamesBar, namesBar: listTitle == nil || !Self.listNamesBar) { width in
                if let window = model.window {
                    if let header = window.header {
                        artistHeader(
                            header,
                            width: width,
                            releases: window.releaseCountLabel,
                            playable: topSongs.window?.playableTracks ?? [],
                            albums: window.items.filter { $0.kind == .album }
                        )
#if os(tvOS)
                        // The actions sit past the last album tile, so Up from the grid finds them
                        // only when the whole header is a section.
                        .focusSection()
#endif
                    }
#if os(tvOS)
                    DulcetArtistTopSongsSection(id: id, model: topSongs)
                        .accessibilityIdentifier("dulcet.artist.topSongs")
                    DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks) { _ in
                        DulcetArtistDiscography(items: window.items, width: width)
                    }
#else
                    songsOverAlbums(window, model: model, topSongs: topSongs, width: width)
#endif
                } else {
                    ProgressView().frame(maxWidth: .infinity, minHeight: 120)
                }
            }
    }

    /// The shared detail header: the artist's circle, name and album count, then Play and Shuffle.
    /// Pin, Add to My Library and Favorite are in the toolbar's More, as an album's are.
    private func artistHeader(
        _ header: DulcetReaderItem, width: CGFloat, releases: String?, playable: [DulcetTrack], albums: [DulcetReaderItem]
    ) -> some View {
        let accessibilitySize = dynamicTypeSize.isAccessibilitySize
        let arrangement = DulcetDetailHeaderArrangement.forWidth(width, accessibilitySize: accessibilitySize)
        let hasMusic = !playable.isEmpty || !albums.isEmpty
        var artworkSize = arrangement.artworkSize(width: width, accessibilitySize: accessibilitySize)
#if os(iOS)
        if listTitle != nil { artworkSize = min(artworkSize, DulcetMetrics.padArtistBesideArtworkSize) }
#endif
        return DulcetDetailHeader(
            title: header.displayTitle,
            titleIdentifier: "dulcet.artist.title",
            metadata: releases,
            arrangement: arrangement,
            artworkSize: artworkSize
        ) { size in
            DulcetArtworkView(artwork: header.artwork, size: size, role: .artist)
                .clipShape(Circle())
        } actions: {
#if os(tvOS)
            // Apple TV hides a pushed page's navigation bar, so the membership controls stay on
            // the page at the accessibility sizes this stacked page is drawn for.
            VStack(spacing: DulcetSpacing.xs) {
                playbackActions(header, playable: playable, albums: albums, hasMusic: hasMusic)
                membership(header, hasMusic: hasMusic).frame(maxWidth: .infinity)
            }
#else
            playbackActions(header, playable: playable, albums: albums, hasMusic: hasMusic)
#endif
        }
#if !os(tvOS)
        .dulcetPageBarItem(.more) {
            DulcetPageMoreMenu(identifier: "dulcet.artist.more") { DulcetReaderItemMenuItems(item: header) }
                .dulcetToolbarMenuTint()
        }
#endif
    }

    private func playbackActions(
        _ header: DulcetReaderItem, playable: [DulcetTrack], albums: [DulcetReaderItem], hasMusic: Bool
    ) -> some View {
        DulcetCollectionActions {
            DulcetHeaderPlayAction(isEnabled: hasMusic, isCollectionAction: true, isPlaying: store.playsTarget(artistTarget)) {
                store.pressPlay(artistTarget) {
                    store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: false)
                }
            }
            .dulcetTakesFocusOnArrival(isEnabled: hasMusic)
            .accessibilityIdentifier("dulcet.artist.play")
        } secondary: {
            DulcetHeaderShuffleAction(isEnabled: hasMusic) {
                store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: true)
            }
            .accessibilityIdentifier("dulcet.artist.shuffle")
        }
    }

#if os(tvOS)
    private func membership(_ header: DulcetReaderItem, hasMusic: Bool) -> some View {
        HStack(spacing: DulcetSpacing.md) {
            DulcetLibraryPinControl(item: header, size: .title3)
            if let target = header.favouriteTarget {
                DulcetMyLibraryButton(target: target)
                DulcetFavouriteButton(
                    target: target,
                    published: header.isFavourite,
                    title: header.displayTitle,
                    size: .title3,
                    identifier: "dulcet.artist.favorite"
                )
                .dulcetTakesFocusOnArrival(isEnabled: !hasMusic)
            }
        }
    }
#endif
}

#if os(tvOS)
/// An artist on Apple TV: the photo behind the name and Play, then the songs in columns and the albums
/// on shelves. Play and Shuffle start the artist's Top Songs, the one list of the artist's tracks the page holds.
private struct DulcetTVArtistDetail: View {
    @Environment(DulcetPresentationStore.self) private var store
    let id: DulcetProviderItemID

    private var artistTarget: DulcetPlayTarget { .collection(.artist, id) }

    var body: some View {
        DulcetReaderScreen(query: .artist(rawID: id.rawID), showsDestinationStatus: true) { model in
            DulcetReaderScreen(query: .artistTopSongs(rawID: id.rawID)) { topSongs in
                let header = model.window?.header
                let albums = model.window?.items.filter { $0.kind == .album } ?? []
                GeometryReader { geometry in
                    let width = geometry.size.width
                    let inset = DulcetLibraryMetrics.horizontalInset(forWidth: width)
                    ScrollView {
                        VStack(alignment: .leading, spacing: DulcetSpacing.sm) {
                            if let header {
                                DulcetTVArtistHero(
                                    title: header.displayTitle,
                                    metadata: model.window?.releaseCountLabel,
                                    artwork: header.artwork
                                ) {
                                    actions(header, playable: topSongs.window?.playableTracks ?? [], albums: albums,
                                            isSettled: isSettled(model) && isSettled(topSongs))
                                }
                                .focusSection()
                            } else {
                                ProgressView().frame(maxWidth: .infinity, minHeight: 120)
                            }
                            DulcetArtistTopSongsSection(id: id, model: topSongs, pageWidth: width)
                                .accessibilityIdentifier("dulcet.artist.topSongs")
                            if let window = model.window {
                                DulcetReaderListBody(model: model, subject: window.header == nil ? .list : .albumTracks) { _ in
                                    DulcetArtistDiscography(items: window.items, width: width)
                                }
                            }
                        }
                        .padding(.horizontal, inset)
                        .padding(.bottom, DulcetSpacing.lg)
                    }
                    .scrollClipDisabled()
                }
                .background { DulcetTVArtworkGround(artwork: header?.artwork) }
                .dulcetForeground(.primaryTextOnWindow)
                .environment(\.colorScheme, .dark)
                .dulcetNavigationTitle(header?.displayTitle ?? "", keepsTVNavigationBar: false)
            }
        }
    }

    private func play(
        _ header: DulcetReaderItem, playable: [DulcetTrack], albums: [DulcetReaderItem], shuffle: Bool
    ) {
        store.playArtist(id: id, name: header.displayTitle, topSongs: playable, albums: albums, shuffle: shuffle)
    }

    private func isSettled(_ model: DulcetLibraryWindowModel) -> Bool {
        guard let window = model.window else { return false }
        return window.freshness != .loading && window.itemsState != .loading
    }

    @ViewBuilder private func actions(_ header: DulcetReaderItem, playable: [DulcetTrack], albums: [DulcetReaderItem],
                                      isSettled: Bool) -> some View {
        let hasMusic = !playable.isEmpty || !albums.isEmpty
        Button {
            store.pressPlay(artistTarget) {
                play(header, playable: playable, albums: albums, shuffle: false)
            }
        } label: { DulcetPlayLabel(isPlaying: store.playsTarget(artistTarget)) }
            .disabled(!hasMusic)
            .dulcetTakesFocusOnArrival(isEnabled: hasMusic)
            .accessibilityIdentifier("dulcet.artist.play")
        Button {
            play(header, playable: playable, albums: albums, shuffle: true)
        } label: { Label(DulcetStrings.shuffle, systemImage: "shuffle") }
            .disabled(!hasMusic)
            .accessibilityIdentifier("dulcet.artist.shuffle")
        // Favorite lives in More, as it does on an album and a playlist.
        DulcetTVDetailMoreMenu(identifier: "dulcet.artist.more") {
            DulcetReaderItemMenuItems(item: header)
        }
        // An artist with nothing to play still opens on a control that works. Only once both
        // reads have answered: the header comes first, and claiming here then would leave focus
        // on More when the albums arrive and Play can take it.
        .dulcetTakesFocusOnArrival(isEnabled: !hasMusic && isSettled)
    }
}
#endif

// MARK: - Search

/// Search while the reader draws it: its own subscription, fed the field's text from the first
/// character (§16.15). Where the server keeps My Library, two tabs: the server's music and the person's own.
struct DulcetReaderSearchScreen: View {
    @Bindable var store: DulcetPresentationStore
    @State private var server = DulcetReaderSearchModel()
    @State private var mine = DulcetReaderSearchModel(inMyLibrary: true)
    /// My Library has nothing for these words, so what the server has stands there instead.
    @State private var showsServerInstead = false
    /// The words it does that for. While they stand it stays, so adding the first song doesn't take the others away.
    @State private var serverInsteadFor: String?
    @State private var visible = false

#if os(iOS) || os(macOS)
    private var offersScopes: Bool { store.myLibraryAvailable }
#else
    private var offersScopes: Bool { false }
#endif
    private var scope: DulcetLibraryPlace { offersScopes ? store.searchScope : .server }
    private var chosen: DulcetReaderSearchModel { scope == .myLibrary ? mine : server }
    private var model: DulcetReaderSearchModel { showsServerInstead ? server : chosen }
    private struct Found: Equatable { let words: String?; let any: Bool }
    /// Whether My Library has anything; nil while that is still being found out.
    private var mineFound: Found? {
        guard scope == .myLibrary else { return nil }
        return switch answer(of: mine).presentation {
        case .rows, .idle: Found(words: mine.current?.query, any: true)
        case .noMatches: Found(words: mine.current?.query, any: false)
        default: nil
        }
    }

    var body: some View {
        page
            .onAppear { visible = true; open() }
            .onDisappear { visible = false; server.close(); mine.close() }
            .onChange(of: store.searchQuery) { _, query in
                chosen.updateQuery(query)
                if showsServerInstead { server.updateQuery(query) }
            }
            .onChange(of: mineFound) { _, found in
                guard let found, scope == .myLibrary else { return }
                if !found.any {
                    serverInsteadFor = found.words
                    guard !showsServerInstead, let session = store.librarySession else { return }
                    showsServerInstead = true
                    server.open(in: session, query: store.searchQuery)
                } else if showsServerInstead, found.words != serverInsteadFor {
                    showsServerInstead = false
                    server.close()
                }
            }
            .onChange(of: scope) { _, scope in
                showsServerInstead = false
                serverInsteadFor = nil
                (scope == .myLibrary ? server : mine).close()
                if visible { open() }
            }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in
                showsServerInstead = false
                serverInsteadFor = nil
                server.close()
                mine.close()
                if visible { open() }
            }
    }

    @ViewBuilder private var page: some View {
#if os(iOS)
        VStack(spacing: 0) {
            if offersScopes {
                scopePicker.padding(.top, DulcetSpacing.xs).dulcetContentMarginPadding()
            }
            results
        }
#elseif os(macOS)
        results
            // One field in the toolbar for both tabs, with the tabs beside it.
            .environment(\.dulcetShellSearchField, true)
            .modifier(DulcetMacSearchField(text: $store.searchQuery) { store.finishTypingSearch() })
            .toolbar {
                if offersScopes { ToolbarItem(placement: .primaryAction) { scopePicker.fixedSize() } }
            }
#else
        results
            // The system's own search page: its keyboard on top, what was found right below it.
            .searchable(text: $store.searchQuery, prompt: Text(DulcetStrings.searchPrompt))
            .onSubmit(of: .search) { store.finishTypingSearch() }
#endif
    }

#if os(iOS) || os(macOS)
    private var scopePicker: some View {
        Picker(DulcetStrings.search, selection: $store.searchScope) {
            ForEach(DulcetLibraryPlace.allCases, id: \.self) { Text($0.title).tag($0) }
        }
        .pickerStyle(.segmented)
        .labelsHidden()
        .accessibilityIdentifier("dulcet.search.tabs")
    }

    /// Music the server doesn't have, under what it does have.
    private var missing: DulcetSearchMissingSource? {
        guard scope == .server, let session = store.librarySession, let reader = session.discover,
              session.discoverPublication?.access.requestsAvailable == true else { return nil }
        return DulcetSearchMissingSource(reader: reader) { store.pushReaderPage(.discover($0)) }
    }
#endif

    private var results: some View {
        var view = DulcetSearchView(
            recentSearches: store.librarySession?.libraryDepth.recentSearches ?? [],
            onRememberSearch: { store.librarySession?.rememberSearch($0) },
            onClearRecentSearches: { store.librarySession?.clearRecentSearches() },
            onOpened: { store.librarySession?.rememberSearched($0, rawID: $1) },
            onOpenAgain: store.openSearchedAgain,
            snapshot: store.snapshot,
            searchQuery: $store.searchQuery,
            onLoadMore: { _ in },
            onRetry: { model.retry { dulcetReaderRetry(store) } },
            onActivateResult: { _ in },
            focusRequested: store.searchFocusRequested,
            onFocusRequestHandled: store.searchFocusRequestHandled,
            reader: content(of: model)
        )
#if os(iOS) || os(macOS)
        view.missing = missing
        view.offersAdd = offersScopes
        view.offersGenres = scope == .server
        view.heading = showsServerInstead ? DulcetLibraryPlace.server.title : nil
#endif
        return view
        .dulcetPageStatus {
            // The keyboard opens before there is anything to say, so its place is kept from the start.
            ZStack {
                if !store.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    let deviceOnly = store.librarySession?.mode == .deviceOnly
                    DulcetConnectionStatus(
                        indicator: store.readerConnectionIndicator(serverReadFailed: model.current?.scope.isConnectionFailure == true),
                        identifier: "dulcet.search.connection",
                        retryIdentifier: deviceOnly ? "dulcet.reader.reconnect" : "dulcet.reader.retry",
                        retry: { model.retry { dulcetReaderRetry(store) } }, accountBannerStyle: .page,
                        offlineTitle: DulcetStrings.readerSearchServerOffline, asksServer: true)
                }
            }
            .modifier(DulcetAboveSearchField())
        }
    }

    /// The answer for the words in the field, or until it is there the rows of the words before.
    private func content(of model: DulcetReaderSearchModel) -> DulcetReaderSearchContent {
        let answer = answer(of: model)
        guard [.waiting, .checkingDevice].contains(answer.presentation), let previous = model.previous else { return answer }
        return self.answer(of: model, showing: previous)
    }

    private func answer(of model: DulcetReaderSearchModel, showing previous: DulcetReaderSearchPublication? = nil) -> DulcetReaderSearchContent {
        let publication = previous ?? model.current
        return DulcetReaderSearchContent(
            query: model.query,
            publication: publication,
            isDeviceOnly: store.librarySession?.mode == .deviceOnly || store.librarySession?.isDeviceOffline == true,
            isSettlingConnection: store.librarySession?.isSettlingConnection == true,
            isHeldOver: previous != nil,
            isAboutToAnswer: model.isListening && model.previous == nil,
            onActivate: { row in store.activateReaderSearchRow(row) }
        )
    }

    private func open() {
        guard let session = store.librarySession else { return }
        chosen.open(in: session, query: store.searchQuery)
        if showsServerInstead { server.open(in: session, query: store.searchQuery) }
    }
}

// MARK: - Notices

extension View {
    /// Shows the library session's latest notice briefly: a change that was not saved or is
    /// kept unsent, or why a row did not play.
    func dulcetLibraryNotices(store: DulcetPresentationStore, isActive: Bool = true) -> some View {
        modifier(DulcetLibraryNoticeOverlay(isActive: isActive, store: store))
    }
}

private struct DulcetLibraryNoticeOverlay: ViewModifier {
    let isActive: Bool
    @Bindable var store: DulcetPresentationStore

#if os(iOS)
    private static let edge = Alignment.top
#else
    /// On Apple TV the section bar is at the top.
    private static let edge = Alignment.bottom
#endif

    func body(content: Content) -> some View {
        content.overlay(alignment: Self.edge) {
            if isActive, let notice = store.librarySession?.notice {
                Text(notice.message)
                    .font(.callout.weight(.medium))
                    .dulcetForeground(.primaryTextOnRegularMaterial)
                    .multilineTextAlignment(.center)
                    .lineLimit(nil)
                    .padding(.horizontal, DulcetSpacing.md)
                    .padding(.vertical, DulcetSpacing.xs)
                    .background(.regularMaterial, in: Capsule())
#if os(iOS)
                    .padding(.top, DulcetSpacing.xxl + DulcetSpacing.xs)
#else
                    .padding(.vertical, DulcetSpacing.sm)
#endif
                    .padding(.horizontal, DulcetSpacing.md)
                    .transition(.move(edge: Self.edge == .top ? .top : .bottom).combined(with: .opacity))
                    .onTapGesture { store.librarySession?.dismissNotice(notice.id) }
                    // A tap dismisses it, so VoiceOver must hear it as something to press.
                    .accessibilityAddTraits(.isButton)
                    .accessibilityIdentifier("dulcet.reader.notice")
                    .task(id: notice.id) {
#if !os(tvOS)
                        AccessibilityNotification.Announcement(notice.message).post()
#endif
                        do { try await Task.sleep(for: .seconds(4)) } catch { return }
                        store.librarySession?.dismissNotice(notice.id)
                    }
            }
        }
        .animation(.default, value: store.librarySession?.notice)
    }
}

// MARK: - Sign-out

extension View {
    /// Account-wide alerts (sign-out with unsent changes, server replacement) on whichever surface is in front.
    func dulcetAccountAlerts(store: DulcetPresentationStore, isActive: Bool = true) -> some View {
        modifier(DulcetAccountAlerts(store: store, isActive: isActive))
    }

    /// The offer for changes that have not reached the server (§14.7 step 2).
    func dulcetSignOutOffer(store: DulcetPresentationStore, isActive: Bool = true) -> some View {
        modifier(DulcetSignOutOfferDialog(store: store, isActive: isActive))
    }
}

private struct DulcetAccountAlerts: ViewModifier {
    @Bindable var store: DulcetPresentationStore
    let isActive: Bool
    @State private var handledReplacementAction = false

    func body(content: Content) -> some View {
        content
            .dulcetSignOutOffer(store: store, isActive: isActive)
            .alert(DulcetStrings.serverReplacementTitle, isPresented: Binding(
                get: { isActive && store.pendingDownloadRemovalCount != nil },
                set: { presented in
                    guard !presented, isActive else { return }
                    if handledReplacementAction {
                        handledReplacementAction = false
                        return
                    }
                    if store.pendingReplacementChanges?.phase != .sending {
                        store.cancelServerReplacement()
                    }
                }
            )) {
                if let offer = store.pendingReplacementChanges {
                    switch offer.phase {
                    case .sending:
                        Button(DulcetStrings.cancel, role: .cancel) { store.cancelServerReplacement() }
                    case .asking(online: true):
                        Button(DulcetStrings.readerSignOutSend) {
                            handledReplacementAction = true
                            store.sendChangesThenConfirmReplacement()
                        }
                        Button(DulcetStrings.serverReplacementAction, role: .destructive) {
                            handledReplacementAction = true
                            store.confirmServerReplacement()
                        }
                            .accessibilityIdentifier("dulcet.account.confirm-replacement")
                        Button(DulcetStrings.cancel, role: .cancel) { store.cancelServerReplacement() }
                            .accessibilityIdentifier("dulcet.account.cancel-replacement")
                    case .asking(online: false), .sendFailed:
                        Button(DulcetStrings.serverReplacementAction, role: .destructive) {
                            handledReplacementAction = true
                            store.confirmServerReplacement()
                        }
                            .accessibilityIdentifier("dulcet.account.confirm-replacement")
                        Button(DulcetStrings.cancel, role: .cancel) { store.cancelServerReplacement() }
                            .accessibilityIdentifier("dulcet.account.cancel-replacement")
                    }
                } else {
                    Button(DulcetStrings.serverReplacementAction, role: .destructive) {
                        handledReplacementAction = true
                        store.confirmServerReplacement()
                    }
                        .accessibilityIdentifier("dulcet.account.confirm-replacement")
                    Button(DulcetStrings.cancel, role: .cancel) { store.cancelServerReplacement() }
                        .accessibilityIdentifier("dulcet.account.cancel-replacement")
                }
            } message: {
                Text(replacementMessage)
            }
    }

    private var replacementMessage: String {
        let downloads = store.pendingDownloadRemovalCount ?? 0
        guard let offer = store.pendingReplacementChanges else {
            return DulcetStrings.serverReplacementBody(downloadCount: downloads)
        }
        let pending = DulcetSignOutOfferDialog.message(offer)
        if offer.phase == .sending || downloads == 0 { return pending }
        return DulcetStrings.serverReplacementBody(downloadCount: downloads) + "\n\n" + pending
    }
}

private struct DulcetSignOutOfferDialog: ViewModifier {
    @Bindable var store: DulcetPresentationStore
    let isActive: Bool

    func body(content: Content) -> some View {
        content.alert(
            title,
            isPresented: Binding(
                get: { isActive && store.signOutOffer != nil },
                set: { presented in if !presented, isActive, store.signOutOffer?.phase != .sending { store.dismissSignOutOffer() } }
            ),
            presenting: store.signOutOffer
        ) { offer in
            switch offer.phase {
            case .sending:
                Button(DulcetStrings.cancel, role: .cancel) { store.dismissSignOutOffer() }
            case .asking(online: true):
                Button(DulcetStrings.readerSignOutSend) { store.sendChangesThenSignOut() }
                Button(DulcetStrings.readerSignOutDiscard, role: .destructive) { store.signOutDiscardingChanges() }
                Button(DulcetStrings.readerSignOutPendingStay, role: .cancel) { store.dismissSignOutOffer() }
            case .asking(online: false), .sendFailed:
                Button(DulcetStrings.readerSignOutDiscard, role: .destructive) { store.signOutDiscardingChanges() }
                Button(DulcetStrings.readerSignOutPendingStay, role: .cancel) { store.dismissSignOutOffer() }
            }
        } message: { offer in
            Text(Self.message(offer))
        }
    }

    private var title: String { DulcetStrings.readerSignOutTitle }

    static func message(_ offer: DulcetSignOutOffer) -> String {
        let count = offer.pendingCount.map { Int(clamping: $0) }
        switch offer.phase {
        case .sending:
            return DulcetStrings.readerSignOutSending
        case .sendFailed:
            let pending = count.map(DulcetStrings.readerSignOutPending) ?? DulcetStrings.readerSignOutPendingUnknown
            return DulcetStrings.readerSignOutSendFailed + " " + pending
        case .asking(online: true):
            return count.map(DulcetStrings.readerSignOutPendingOnline) ?? DulcetStrings.readerSignOutPendingUnknown
        case .asking(online: false):
            return count.map(DulcetStrings.readerSignOutPending) ?? DulcetStrings.readerSignOutPendingUnknown
        }
    }
}
#endif

#if os(iOS) || os(macOS)
extension DulcetPresentationStore {
    /// What the server has of an album from Discover or Search, from its first song or from `song`.
    func playDiscoverAlbum(_ album: DulcetDiscoverLibraryRef, title: String, from song: DulcetDiscoverLibraryRef? = nil, shuffle: Bool = false) {
        guard let session = librarySession, album.providerInstanceId == session.account?.providerInstanceID else { return }
        let id = DulcetProviderItemID(providerInstanceID: album.providerInstanceId, rawID: album.id)
        let stillWanted = beginReaderPlay()
        session.resolveTracks(of: .album(rawID: album.id)) { [weak self] tracks, window in
            guard stillWanted() else { return }
            let start = song.flatMap { song in tracks.first { $0.id.rawID == song.id } }
            // A copy of the song from another album.
            if let song, start == nil { self?.openDiscoverLibrary(song); return }
            self?.playReaderTracks(tracks, startingAt: start, shuffle: shuffle, sourceKind: .album, sourceID: id, sourceName: window.header?.displayTitle ?? title)
        }
    }

    func openDiscoverLibrary(_ reference: DulcetDiscoverLibraryRef) {
        guard let session = librarySession, let account = session.account,
              reference.providerInstanceId == account.providerInstanceID else { return }
        let id = DulcetProviderItemID(providerInstanceID: reference.providerInstanceId, rawID: reference.id)
        discoverLibraryLookupID = nil
        discoverLibraryLookup?.cancel(); discoverLibraryLookup = nil
        switch reference.type {
        case "album":
            DulcetUIProofMarkers.record("discover-library:\(id.providerInstanceID):album:\(id.rawID)")
            showReaderPage(.album(id))
        case "artist":
            DulcetUIProofMarkers.record("discover-library:\(id.providerInstanceID):artist:\(id.rawID)")
            showReaderPage(.artist(id))
        case "song":
            (session.reader as? any DulcetMyLibraryReading)?.refreshMyLibrary()
            if let track = session.myLibrary.songs.first(where: { $0.id == id })?.playableTrack {
                DulcetUIProofMarkers.record("discover-play:\(track.id.providerInstanceID):\(track.id.rawID)")
                playReaderTracks([track], sourceKind: .library, sourceID: nil, sourceName: DulcetStrings.library)
                return
            }
            guard let lookup = session.reader as? any DulcetLibrarySongLookingUp else {
                session.post(DulcetStrings.discoverLookupUnavailable); return
            }
            let stillWanted = beginReaderPlay()
            let requestID = UUID()
            discoverLibraryLookupID = requestID
            discoverLibraryLookup = lookup.lookupLibrarySong(reference) { [weak self, weak session] item in
                guard stillWanted(), let self, let session, self.discoverLibraryLookupID == requestID else { return }
                self.discoverLibraryLookupID = nil
                self.discoverLibraryLookup = nil
                guard let item, item.id == id, !item.isUnavailableOffline, let track = item.playableTrack else {
                    session.post(DulcetStrings.discoverLookupUnavailable); return
                }
                DulcetUIProofMarkers.record("discover-play:\(track.id.providerInstanceID):\(track.id.rawID)")
                self.playReaderTracks([track], sourceKind: .library, sourceID: nil, sourceName: DulcetStrings.library)
            }
        default: session.post(DulcetStrings.discoverLookupUnavailable)
        }
    }
}
#endif
