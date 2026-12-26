#if os(macOS) || os(iOS) || os(tvOS)
import SwiftUI

// The lyrics panel of Now Playing (spec §18.4), styled after the system player's: synced lyrics
// set large and bold over the playing cover's colours, the current line at full strength with
// past and upcoming lines dimmed and softly blurred by distance, a spring keeping the lit line
// in the reading position, a tap on a line seeking to it, an animated three-dot mark on long
// instrumental gaps, and hand scrolling that pauses the follow until the person stops. Plain
// lyrics scroll calmly; a track the server has no lyrics for says so; a failure says why and
// offers Try Again when trying again can help.

/// Keeps an iPhone's or iPad's screen on, and Apple TV's screen saver away, while lyrics follow a playing song: nobody touches it to
/// read along.
/// A pause, another page or leaving the app gives the screen back to the system's own time.
private struct DulcetScreenStaysOn: ViewModifier {
    /// Whether lyrics keep the screen on at all.
    static let isUsed = true
    let isWanted: Bool
#if os(iOS) || os(tvOS)
    /// The system goes by it only for the app in front. The player's own hosting controller knows no scene phase.
    private var staysOn: Bool { Self.isUsed && isWanted }

    func body(content: Content) -> some View {
        content
            .onAppear { UIApplication.shared.isIdleTimerDisabled = staysOn }
            .onChange(of: staysOn) { _, staysOn in UIApplication.shared.isIdleTimerDisabled = staysOn }
            .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
    }
#else
    func body(content: Content) -> some View { content }
#endif
}

/// Lyrics for the current track. `elapsed` is the player's media time; between its updates the
/// panel moves on by the clock while playing, so the lit line does not lag a whole tick behind.
struct DulcetLyricsPanel: View {
    @Environment(DulcetPresentationStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var advancing = false
    @State private var keepsScreenOn = false
    @State private var model = DulcetLyricsModel()
    @State private var anchor = DulcetLyricsClockAnchor(elapsed: .zero, at: .now)
#if !os(tvOS)
    @State private var translation = DulcetLyricsTranslation()
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
#endif
    let track: DulcetTrack
    let elapsed: Duration
    let isPlaying: Bool
    var progressing = true
    /// The color of the synced lines, for what the panel stands on: the player's artwork or a window.
    let lineColor: DulcetRegisteredContrastPair
    /// Whether the playing track can be sought; a line tap seeks only then.
    var canSeek: Bool = false
    /// Explicit state for previews and presentation-only capture instruments.
    var presentationState: DulcetLyricsPanelState? = nil
    /// A tapped line's seek request; the caller routes it into the player's control path.
    var onSeek: (Duration) -> Void = { _ in }
    var onAvailabilityChanged: (Bool) -> Void = { _ in }

    private var reader: (any DulcetLyricsReading)? {
        guard let session = store.librarySession,
              session.account?.providerInstanceID == track.id.providerInstanceID else { return nil }
        return session.reader as? any DulcetLyricsReading
    }

    var body: some View {
        content
#if !os(tvOS)
            // At the accessibility text sizes the sung line and its translation reach the foot of the page: the button
            // gets a row of its own there.
            .padding(.bottom, dynamicTypeSize.isAccessibilitySize && translation.offer != .none ? DulcetMetrics.minimumTouchTarget : 0)
#endif
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
#if !os(tvOS)
            .overlay(alignment: .bottomLeading) {
                if translation.offer != .none {
                    DulcetLyricsTranslationButton(translation: translation, color: lineColor).padding(.bottom, DulcetSpacing.xs)
                }
            }
            .dulcetLyricsTranslator(translation)
            .task(id: document) {
                await translation.show(document, account: store.librarySession?.account, files: store.librarySession?.pageFiles)
            }
#endif
            // A container of its own, so each state keeps its identifier: without it the panel's
            // identifier replaced the one on a single-element state (OBSERVED on iOS 26.5: the
            // no-lyrics text reported `dulcet.lyrics.panel`, not `dulcet.lyrics.none`).
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dulcet.lyrics.panel")
            .onChange(of: presentationState ?? model.state, initial: true) { _, state in
                onAvailabilityChanged(state == .none)
            }
            .modifier(DulcetScreenStaysOn(isWanted: isPlaying && followsSong && keepsScreenOn))
            .task(id: progress) {
                guard isPlaying, followsSong else {
                    advancing = false
                    keepsScreenOn = false
                    return
                }
                advancing = progressing
                if progressing {
                    keepsScreenOn = true
                    // The clock extrapolates for at most two seconds after the last report.
                    try? await Task.sleep(for: .seconds(2))
                    guard !Task.isCancelled else { return }
                    advancing = false
                }
                guard keepsScreenOn else { return }
                try? await Task.sleep(for: .seconds(progressing ? 8 : 10))
                if !Task.isCancelled { keepsScreenOn = false }
            }
            .onAppear {
                anchor = DulcetLyricsClockAnchor(elapsed: elapsed, at: .now)
                model.load(DulcetLyricsRequest(track: track), from: reader, opened: true)
            }
            .onChange(of: track.id) { _, _ in model.load(DulcetLyricsRequest(track: track), from: reader) }
            .onChange(of: elapsed) { _, new in anchor = DulcetLyricsClockAnchor(elapsed: new, at: .now) }
            .onChange(of: store.librarySession?.readerGeneration) { _, _ in
                model.reload(from: reader)
            }
            // Reconnect in place keeps the reader.
            .onChange(of: store.librarySession?.serverAnswers == true) { _, answers in
                if answers { model.serverAnswersAgain(from: reader) }
            }
    }

    private struct Progress: Equatable {
        let playing: Bool
        let position: Duration?
    }

    private var progress: Progress {
        let playing = isPlaying && followsSong
        return Progress(playing: playing, position: playing && progressing ? elapsed : nil)
    }

    /// Lines that move with the song. Whoever scrolls plain lyrics touches the screen anyway.
    private var followsSong: Bool {
        if case .synced = presentationState ?? model.state { true } else { false }
    }

    private var showsTranslation: Bool {
#if os(tvOS)
        false
#else
        translation.isOn && translation.translated != nil
#endif
    }

    private func translated(_ line: DulcetLyricsLine) -> String? {
#if os(tvOS)
        nil
#else
        translation.line(under: line.text)
#endif
    }

    /// The room the translation's button takes at the foot, where the lines have faded out already.
    private var foot: CGFloat {
#if os(tvOS)
        0
#else
        translation.offer == .none ? 0 : DulcetMetrics.minimumTouchTarget + DulcetSpacing.xs
#endif
    }

    private var document: DulcetLyricsDocument? {
        switch presentationState ?? model.state {
        case let .synced(document), let .plain(document): document
        default: nil
        }
    }

    @ViewBuilder
    private var content: some View {
        switch presentationState ?? model.state {
        case .loading:
            ContentUnavailableView {
                ProgressView().accessibilityLabel(DulcetStrings.lyricsLoading)
            } description: {
                Text(DulcetStrings.lyricsLoading)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        case let .synced(document):
            let status = DulcetLyricsPresentation.status(model.publication)
            DulcetLyricsClock(running: isPlaying && progressing && advancing) { now, follow in
                let position = anchor.position(at: now, playing: isPlaying && progressing && advancing)
                let gap = DulcetLyricsPresentation.instrumentalGap(in: document, at: position)
                let cursor = document.cursor(at: position)
                return DulcetSyncedLyrics(
                    trackID: track.id,
                    document: document,
                    gapIndex: gap,
                    // Only one thing looks current: while the dots stand, no line is lit.
                    cursor: gap == nil ? cursor : cursor.resting,
                    status: status,
                    following: follow.wrappedValue.following(at: now),
                    follow: follow,
                    canSeek: canSeek,
                    onSeek: onSeek,
                    reduceMotion: reduceMotion,
                    lineColor: lineColor,
                    translated: translated,
                    showsTranslation: showsTranslation,
                    foot: foot
                ).equatable()
            }
        case let .plain(document):
            ScrollView {
                VStack(alignment: .leading, spacing: DulcetSpacing.lg) {
                    notes(document)
                    ForEach(Array(document.lines.enumerated()), id: \.offset) { _, line in
                        DulcetLyricsLineText(text: line.text.isEmpty ? DulcetStrings.lyricsPlainBlankLine : line.text,
                                             translated: translated(line))
                            .dulcetForeground(.primaryTextOnWindow)
                            .frame(maxWidth: .infinity, alignment: .leading)
#if os(tvOS)
                            // A television scrolls only by moving focus, and plain lyrics have
                            // no current line to follow: each line takes focus, so Up and Down
                            // read through them.
                            .focusable()
#endif
                            .accessibilityIdentifier("dulcet.lyrics.line")
                    }
                }
                .padding(.vertical, DulcetSpacing.md)
            }
            .scrollIndicators(.never)
            .padding(.bottom, foot)
        case .none:
            ContentUnavailableView {
                Label(DulcetStrings.lyricsNone, systemImage: "quote.bubble")
                    .accessibilityIdentifier("dulcet.lyrics.none")
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        case let .unavailable(message, offersRetry):
            ContentUnavailableView {
                Label(DulcetStrings.lyricsFailureTitle, systemImage: "exclamationmark.bubble")
            } description: {
                Text(offersRetry ? DulcetStrings.lyricsUnavailable : message)
                    .dulcetForeground(.primaryTextOnWindow)
                    .accessibilityIdentifier("dulcet.lyrics.unavailable")
            } actions: {
                if offersRetry {
                    DulcetProminentAction(DulcetStrings.lyricsTryAgain, controlSize: .large,
                                          accessibilityIdentifier: "dulcet.lyrics.retry") { model.retry(from: reader) }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    @ViewBuilder
    private func notes(_ document: DulcetLyricsDocument) -> some View {
        if let status = DulcetLyricsPresentation.status(model.publication) {
            Text(status).font(.caption).dulcetForeground(.secondaryTextOnWindow)
        }
        if document.trimmed {
            Text(DulcetStrings.lyricsTrimmed).font(.caption).dulcetForeground(.secondaryTextOnWindow)
        }
    }

}

/// Both timed and untimed lyrics use the same type scale and column width.
private struct DulcetLyricsLineTypography: ViewModifier {
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @ScaledMetric(relativeTo: .largeTitle) private var wideLineSize: CGFloat = 44
#endif
    func body(content: Content) -> some View {
#if os(iOS)
        content.font(horizontalSizeClass == .regular
            ? .system(size: wideLineSize, weight: .bold) : .largeTitle.weight(.bold))
#else
        content.font(.largeTitle.weight(.bold))
#endif
    }
}

/// A translation is little more than half its line's size, as the system player's is.
private struct DulcetLyricsTranslationTypography: ViewModifier {
#if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
#endif
    func body(content: Content) -> some View {
#if os(iOS)
        content.font(horizontalSizeClass == .regular ? .title2.weight(.bold) : .headline.weight(.bold))
#else
        content.font(.title3.weight(.bold))
#endif
    }
}

/// A line with its translation under it, smaller, when there is one. VoiceOver reads both as one line.
private struct DulcetLyricsLineText: View {
    let text: String
    let translated: String?

    var body: some View {
        if let translated {
            VStack(alignment: .leading, spacing: DulcetSpacing.xxs) {
                Text(text).modifier(DulcetLyricsLineTypography())
                Text(translated).modifier(DulcetLyricsTranslationTypography()).transition(.opacity)
            }
            .accessibilityElement(children: .combine)
        } else {
            Text(text).modifier(DulcetLyricsLineTypography())
        }
    }
}

/// Media time at a moment, and how far it has moved since while playing.
struct DulcetLyricsClockAnchor: Equatable {
    let elapsed: Duration
    let at: Date

    /// The position at `date`: the player's last report, plus the clock since it while playing --
    /// at most two seconds of it, so a stalled player never runs the lyrics far ahead.
    func position(at date: Date, playing: Bool) -> Duration {
        guard playing else { return elapsed }
        let since = min(max(0, date.timeIntervalSince(at)), 2)
        return elapsed + .milliseconds(Int64(since * 1_000))
    }
}

extension DulcetLyricsPresentation {
    /// A silence long enough to mark with the instrumental indicator: from the end of one line's
    /// singing to the next line runs at least this long (the system player's mark appears on the
    /// same order of gap; its exact threshold is ASSUMED, not measured).
    static let instrumentalGapThreshold: Duration = .seconds(4)

    /// The row the instrumental indicator stands at during a long instrumental, or nil: above the line
    /// about to be sung, as the system player parks its animated dots, or in a blank line's own row,
    /// which marks where the singing ended. A gap too short for them keeps a blank line's ellipsis.
    ///
    /// After a sung line the dots wait until it has had its time (``sungTime(of:pace:)``): a line's start
    /// says nothing about its end, and counted from the start nearly every line of a slow song drew
    /// them while it was still being sung. Unsynced lyrics never have them, and neither has a song
    /// ending in silence: with no next line there is nothing for the dots to stand in for.
    static func instrumentalGap(in document: DulcetLyricsDocument, at position: Duration) -> Int? {
        let milliseconds = position.wholeMilliseconds
        let gaps = document.instrumentalGaps
        var low = 0
        var high = gaps.count
        while low < high {
            let middle = (low + high) / 2
            if gaps[middle].time.upperBound <= milliseconds { low = middle + 1 }
            else { high = middle }
        }
        guard low < gaps.count, gaps[low].time.contains(milliseconds) else { return nil }
        return gaps[low].index
    }

    struct Gap: Sendable {
        let time: Range<Int64>
        let index: Int
    }

    static func instrumentalGaps(in lines: [DulcetLyricsLine]) -> [Gap] {
        let pace = pace(of: lines)
        var gaps: [Gap] = []
        var blanks: [(start: Int64, index: Int)] = []
        var firstBlank: Int64?
        var sungEnd: Int64 = 0
        var latestStart = Int64.min
        for (index, line) in lines.enumerated() {
            guard let start = line.start?.wholeMilliseconds else { continue }
            if line.text.isEmpty {
                if firstBlank == nil { firstBlank = start }
                blanks.append((start, index))
                continue
            }

            // Only the first sung line still ahead can end a gap, even for out-of-order starts.
            let silence = firstBlank ?? sungEnd
            let lower = max(silence, latestStart)
            if start > lower, start - silence >= instrumentalGapThreshold.wholeMilliseconds {
                // The last blank reached holds the dots. Split at each change of row.
                var end = start
                let first = gaps.count
                for blank in blanks.reversed() where blank.start < end {
                    let begin = max(lower, blank.start)
                    gaps.append(Gap(time: begin..<end, index: blank.index))
                    end = begin
                    if end == lower { break }
                }
                if lower < end { gaps.append(Gap(time: lower..<end, index: index)) }
                gaps[first...].reverse()
            }
            firstBlank = nil
            sungEnd = start + sungTime(of: line.text, pace: pace)
            latestStart = max(latestStart, start)
        }
        return gaps
    }

    /// How long a line is taken to be sung, in milliseconds: its length at the song's own pace.
    static func sungTime(of text: String, pace: Int64) -> Int64 {
        max(2_000, Int64(text.count) * pace)
    }

    /// Milliseconds a character of this song's lyrics takes, from each line's start to the next: the
    /// slower lines' pace (three in four are quicker), so that a line stays lit while it is sung.
    /// Bounded, because a song of few lines and long pauses has no pace to read.
    static func pace(of lines: [DulcetLyricsLine]) -> Int64 {
        let paces = zip(lines, lines.dropFirst()).compactMap { line, next -> Int64? in
            guard !line.text.isEmpty, let start = line.start, let end = next.start, end > start else { return nil }
            return (end - start).wholeMilliseconds / Int64(line.text.count)
        }.sorted()
        guard !paces.isEmpty else { return 250 }
        return min(400, max(60, paces[(paces.count - 1) * 3 / 4]))
    }
}

private extension Duration {
    /// Whole milliseconds, truncated, as the core's cursor counts them.
    var wholeMilliseconds: Int64 {
        components.seconds * 1_000 + components.attoseconds / 1_000_000_000_000_000
    }
}

/// Whether the synced list is following the current line or the person has taken over the
/// scrolling. A hand scroll (touch drag, wheel, remote move) pauses the follow and draws every
/// line plainly so the sheet can be scanned; the follow resumes ``resumeDelay`` after the last
/// interaction, or at once when a line is tapped -- the system player's rule.
struct DulcetLyricsFollow: Equatable, Sendable {
    /// How long after the last hand scroll the follow resumes.
    static let resumeDelay: TimeInterval = 3

    /// The last hand scroll's moment; nil while following.
    private var manualScrollAt: Date?

    var resumeAt: Date? { manualScrollAt?.addingTimeInterval(Self.resumeDelay) }

    func following(at now: Date) -> Bool {
        guard let manualScrollAt else { return true }
        return now.timeIntervalSince(manualScrollAt) >= Self.resumeDelay
    }

    mutating func noteManualScroll(at now: Date = .now) {
        manualScrollAt = now
    }

    /// A tap on a synced line seeks to the line's start -- when it has one and the track can be
    /// sought -- and resumes the follow at once, so the lit line returns to the reading position.
    mutating func lineTapped(
        _ line: DulcetLyricsLine,
        canSeek: Bool,
        at now: Date = .now,
        seek: (Duration) -> Void
    ) {
        guard canSeek, let start = line.start else { return }
        seek(start)
        manualScrollAt = nil
    }
}

/// How strongly a synced line reads `distance` rows from the current one: the sung line in full
/// white, its neighbours dimmed but sharp, further lines quieter and softly blurred -- the system
/// player's reading falloff. Every line is white on the cover's colour field, whose brightest
/// field still holds white at 4.5:1 (``DulcetPlayerBackdrop/maximumLuminance``), so opacity and
/// size separate the sung line from the rest; it must read at a glance. While the person
/// scrolls by hand every line is drawn plainly. Reduce Motion swaps the blur for opacity alone.
enum DulcetLyricsDimming {
    static func opacity(distance: Int, following: Bool) -> Double {
        guard following else { return distance == 0 ? 1 : 0.7 }
        switch distance {
        case 0: return 1
        case 1: return 0.42
        case 2: return 0.34
        default: return 0.28
        }
    }

    /// Lines other than the sung one sit slightly smaller, so the sung line also stands out by
    /// size, as the system player's does. Reduce Motion keeps every line at full size.
    static func scale(distance: Int, following: Bool, reduceMotion: Bool) -> CGFloat {
        guard following, !reduceMotion, distance != 0 else { return 1 }
        return 0.94
    }

    static func blur(distance: Int, following: Bool, reduceMotion: Bool) -> CGFloat {
        guard following, !reduceMotion else { return 0 }
        switch distance {
        // The lines either side of the sung one stay sharp enough to read ahead; only
        // lines further off soften.
        case 0, 1: return 0
        case 2: return 0.8
        default: return 1.6
        }
    }

    /// Rows between a line and the current one: lit lines are at zero, the rows of an interlude's
    /// blank group count as neighbours of the gap, and before the first line every row is upcoming.
    static func distance(of line: Int, cursor: DulcetLyricsCursor) -> Int {
        if cursor.contains(line) { return 0 }
        guard cursor.index >= 0 else { return line + 1 }
        if line < cursor.index { return cursor.index - line }
        if line > cursor.lastIndex { return line - cursor.lastIndex }
        return 1
    }
}

private struct DulcetLyricsClock<Content: View>: View {
    @State private var follow = DulcetLyricsFollow()
    @State private var now = Date.now
    let running: Bool
    let content: (Date, Binding<DulcetLyricsFollow>) -> Content

    var body: some View {
        content(now, $follow)
            .task(id: running) {
                while running, !Task.isCancelled {
                    now = .now
                    try? await Task.sleep(for: .milliseconds(200))
                }
            }
            .task(id: running ? nil : follow.resumeAt) {
                guard !running, let deadline = follow.resumeAt else { return }
                let wait = deadline.timeIntervalSinceNow
                if wait > 0 { try? await Task.sleep(for: .seconds(wait)) }
                if !Task.isCancelled { now = .now }
            }
    }
}

private struct DulcetSyncedLyrics: View, Equatable {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let trackID: DulcetProviderItemID
    let document: DulcetLyricsDocument
    /// The row the instrumental dots stand at, while they stand.
    let gapIndex: Int?
    let cursor: DulcetLyricsCursor
    let status: String?
    let following: Bool
    let follow: Binding<DulcetLyricsFollow>
    let canSeek: Bool
    let onSeek: (Duration) -> Void
    let reduceMotion: Bool
    let lineColor: DulcetRegisteredContrastPair
    let translated: (DulcetLyricsLine) -> String?
    let showsTranslation: Bool
    let foot: CGFloat
    // Keep the requested type size unless the laid-out sung line cannot fit even at the top.
    @State private var needsTypeLimit = false
#if os(tvOS)
    /// The line the remote sits on; moving into the lines is a hand scroll, selecting one seeks.
    @FocusState private var focusedLine: Int?
#endif

    private static var lineSpacing: CGFloat { DulcetSpacing.lg }

    /// The top and bottom inset as a share of the panel's height, so the first and last lines can
    /// both reach the reading position.
    private static let edgeFraction: CGFloat = 0.33

    /// The lit line parks in the upper third, where the next lines are already in view -- the
    /// system player's reading position, not the centre.
    private var followAnchor: UnitPoint {
        dynamicTypeSize.isAccessibilitySize ? .top : UnitPoint(x: 0.5, y: 0.33)
    }

    private static let followAnimation: Animation = .spring(duration: 0.55, bounce: 0.12)

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.cursor == rhs.cursor && lhs.gapIndex == rhs.gapIndex && lhs.following == rhs.following
            && lhs.trackID == rhs.trackID && lhs.document == rhs.document && lhs.status == rhs.status
            && lhs.canSeek == rhs.canSeek && lhs.reduceMotion == rhs.reduceMotion && lhs.lineColor == rhs.lineColor
            && lhs.showsTranslation == rhs.showsTranslation && lhs.foot == rhs.foot
    }

    /// A blank line marks where the singing ends: the dots stand in its own row.
    private var dotsTakeBlankLine: Bool {
        gapIndex.map { document.lines[$0].text.isEmpty } ?? false
    }

    var body: some View {
        GeometryReader { geometry in
            ScrollViewReader { proxy in
                ScrollView {
                    // Every line stands: a lazy stack guesses the heights of those out of sight, and with lines of uneven
                    // height under the follow's scroll it laid them out again and again without an end (OBSERVED, macOS 26).
                    VStack(alignment: .leading, spacing: Self.lineSpacing) {
                        if let status {
                            Text(status).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                        }
                        if document.trimmed {
                            Text(DulcetStrings.lyricsTrimmed).font(.caption).dulcetForeground(.secondaryTextOnWindow)
                        }
                        ForEach(document.lines.indices, id: \.self) { index in
                            if gapIndex == index, !dotsTakeBlankLine {
                                DulcetLyricsGapDots(reduceMotion: reduceMotion, color: lineColor)
                                    .id(Self.gapDotsID)
                                    .transition(.opacity)
                            }
                            lineRow(index: index, line: document.lines[index])
                                .dynamicTypeSize(...(needsTypeLimit ? DynamicTypeSize.accessibility2 : .accessibility5))
                                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height in
                                    if cursor.contains(index), dynamicTypeSize.isAccessibilitySize,
                                       height > geometry.size.height, !needsTypeLimit {
                                        needsTypeLimit = true
                                    }
                                }
                                .modifier(DulcetLyricsEdgeFade(
                                    isCurrent: cursor.contains(index), viewport: geometry.frame(in: .global), foot: foot
                                ))
                                .id(index)
                        }
                    }
#if os(tvOS)
                    .padding(.horizontal, DulcetSpacing.md)
#endif
                    .padding(.top, dynamicTypeSize.isAccessibilitySize ? DulcetSpacing.sm : geometry.size.height * Self.edgeFraction)
                    .padding(.bottom, geometry.size.height)
                }
                .coordinateSpace(name: "dulcet.lyrics.viewport")
                .scrollIndicators(.never)
                // A drag on the sheet is a hand scroll, on the platforms with touch or a pointer.
                // A television scrolls by moving the remote's focus, which pauses the follow
                // through `focusedLine` below.
#if !os(tvOS)
                .simultaneousGesture(
                    DragGesture(minimumDistance: 1)
                        .onChanged { _ in follow.wrappedValue.noteManualScroll() }
                )
#endif
                // Wheel and trackpad scrolls raise no drag; scroll phases (where available)
                // catch them. `.animating` is excluded: the follow's own spring is programmatic.
                .modifier(DulcetLyricsScrollPhasePause {
                    follow.wrappedValue.noteManualScroll()
                })
                .onAppear {
                    if cursor.index >= 0 { proxy.scrollTo(cursor.index, anchor: followAnchor) }
                }
                .onChange(of: cursor.index) { _, index in
                    guard following, index >= 0 else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
                // The dots take the lit line's place on the sheet, as it dims above them.
                .onChange(of: gapIndex) { _, gap in
                    guard following, gap != nil else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
                // Back to the lit line when the pause runs out.
                .onChange(of: following) { _, nowFollowing in
                    guard nowFollowing, cursor.index >= 0 else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
                .onChange(of: geometry.size) { _, _ in
                    needsTypeLimit = false
                    guard following, cursor.index >= 0 else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
                // The lines grow or shrink around the sung one, which keeps its place.
                .onChange(of: showsTranslation) { _, _ in
                    needsTypeLimit = false
                    guard cursor.index >= 0 else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
                .onChange(of: needsTypeLimit) { _, _ in
                    guard following, cursor.index >= 0 else { return }
                    scrollToCurrentLine(proxy: proxy)
                }
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: following)
#if os(tvOS)
        // Moving the remote into the lines is a hand scroll: it pauses the follow, and the pause
        // runs out three seconds after the last move unless a line is selected first.
        .onChange(of: focusedLine) { _, line in
            if line != nil { follow.wrappedValue.noteManualScroll() }
        }
#endif
    }

    private func scrollToCurrentLine(proxy: ScrollViewProxy) {
        withAnimation(reduceMotion ? nil : Self.followAnimation) {
            if gapIndex != nil, !dotsTakeBlankLine {
                proxy.scrollTo(Self.gapDotsID, anchor: followAnchor)
            } else {
                proxy.scrollTo(cursor.index, anchor: followAnchor)
            }
        }
    }

    private static let gapDotsID = "dulcet.lyrics.gap-dots"

    /// The line's strength: the follow's distance dimming, overridden to full strength on the
    /// line the remote sits on (always false where there is no remote).
    private static func lineOpacity(distance: Int, following: Bool, focused: Bool) -> Double {
        if focused { return 1 }
        return DulcetLyricsDimming.opacity(distance: distance, following: following)
    }

    @ViewBuilder
    private func lineRow(index: Int, line: DulcetLyricsLine) -> some View {
        if gapIndex == index, dotsTakeBlankLine {
            DulcetLyricsGapDots(reduceMotion: reduceMotion, color: lineColor)
        } else {
            sungRow(index: index, line: line)
        }
    }

    private func sungRow(index: Int, line: DulcetLyricsLine) -> some View {
        let lit = cursor.contains(index)
        let distance = DulcetLyricsDimming.distance(of: index, cursor: cursor)
#if os(tvOS)
        let focused = focusedLine == index
#else
        let focused = false
#endif
        let text = DulcetLyricsLineText(text: line.text.isEmpty ? DulcetStrings.lyricsSyncedBlankLine : line.text,
                                        translated: translated(line))
            .multilineTextAlignment(.leading)
            .dulcetForeground(lineColor)
            .opacity(Self.lineOpacity(distance: distance, following: following, focused: focused))
            .blur(radius: DulcetLyricsDimming.blur(distance: distance, following: following, reduceMotion: reduceMotion))
            .frame(maxWidth: .infinity, alignment: .leading)
            .scaleEffect(
                focused ? 1 : DulcetLyricsDimming.scale(distance: distance, following: following, reduceMotion: reduceMotion),
                anchor: .leading
            )
#if os(tvOS)
        // A television has no tap: each line is a plain-styled button, so the remote's focus
        // scrolls the sheet line to line and Select seeks to the line's start. The button carries
        // the line's identifier -- a button's label text merges into its accessibility element,
        // so the identifier on the row reads as the line itself.
        return Button {
            follow.wrappedValue.lineTapped(line, canSeek: canSeek, seek: onSeek)
        } label: {
            text
        }
        .buttonStyle(.plain)
        .focused($focusedLine, equals: index)
        .scaleEffect(focused ? 1.02 : 1)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: distance)
        .accessibilityIdentifier(lit ? "dulcet.lyrics.line.current" : "dulcet.lyrics.line")
        .accessibilityAddTraits(lit ? .isSelected : [])
#else
        return text
            .contentShape(Rectangle())
            .onTapGesture {
                follow.wrappedValue.lineTapped(line, canSeek: canSeek, seek: onSeek)
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: distance)
            .accessibilityIdentifier(lit ? "dulcet.lyrics.line.current" : "dulcet.lyrics.line")
            .accessibilityAddTraits(lit ? .isSelected : [])
#endif
    }
}

/// Feather past/upcoming lines at the viewport edges. The sung line is never masked.
private struct DulcetLyricsEdgeFade: ViewModifier {
    let isCurrent: Bool
    let viewport: CGRect
    /// What stands over the viewport's foot.
    let foot: CGFloat

    func body(content: Content) -> some View {
        if isCurrent {
            content
        } else {
            content.mask {
                GeometryReader { geometry in
                    let frame = geometry.frame(in: .global)
                    // Reach zero before the scroll clip, then dissolve across 40 points of
                    // viewport space. Global frames avoid the scroll content's translated origin.
                    let top = viewport.minY + 8
                    let bottom = viewport.maxY - 8 - foot
                    let positions = [frame.minY, frame.maxY, top, top + 40, bottom - 40, bottom]
                        .filter { $0 >= frame.minY && $0 <= frame.maxY }.sorted()
                    LinearGradient(stops: positions.map { y in
                        Gradient.Stop(color: .black.opacity(Double(max(0, min(1, (y - top) / 40, (bottom - y) / 40)))),
                                      location: (y - frame.minY) / max(1, frame.height))
                    }, startPoint: .top, endPoint: .bottom)
                }
            }
        }
    }
}

/// A hand scroll reported by the scroll view's phases where the platform has them (iOS 18, macOS
/// 15, tvOS 18): wheel and trackpad scrolls raise no drag gesture. The follow's own animated
/// scroll reports `.animating`, which is not a hand scroll and never pauses the follow.
private struct DulcetLyricsScrollPhasePause: ViewModifier {
    let noteManualScroll: () -> Void

    func body(content: Content) -> some View {
        if #available(iOS 18.0, macOS 15.0, tvOS 18.0, *) {
            content.onScrollPhaseChange { _, phase in
                if phase == .tracking || phase == .interacting { noteManualScroll() }
            }
        } else {
            content
        }
    }
}

/// The three-dot mark of a long instrumental, pulsing in turn where the next line will appear,
/// as the system player draws it. Reduce Motion holds the dots still.
private struct DulcetLyricsGapDots: View {
    let reduceMotion: Bool
    let color: DulcetRegisteredContrastPair

#if os(tvOS)
    private static let dotSide: CGFloat = 14
#else
    private static let dotSide: CGFloat = 9
#endif

    var body: some View {
        if reduceMotion {
            dots(active: nil)
        } else {
            Color.clear
                .frame(width: 0, height: 0)
                .phaseAnimator([0, 1, 2]) { _, phase in
                    dots(active: phase)
                } animation: { _ in
                    .easeInOut(duration: 0.35)
                }
        }
    }

    private func dots(active: Int?) -> some View {
        HStack(spacing: DulcetSpacing.xs) {
            ForEach(0..<3, id: \.self) { index in
                Circle()
                    .fill()
                    .frame(width: Self.dotSide, height: Self.dotSide)
                    .opacity(active == nil || active == index ? 1 : 0.3)
                    .scaleEffect(active == index ? 1.3 : 1)
            }
        }
        .dulcetForeground(color)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(DulcetStrings.lyricsInstrumental)
        .accessibilityIdentifier("dulcet.lyrics.instrumental")
    }
}

/// Compatibility name for lyric hosts; the full player uses this same sampled cover backdrop.
struct DulcetLyricsBackdrop: View {
    let artwork: DulcetArtwork
    var body: some View { DulcetPlayerBackdrop(artwork: artwork) }
}
#endif
