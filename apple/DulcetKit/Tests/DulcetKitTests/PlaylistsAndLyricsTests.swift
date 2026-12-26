import Foundation
import Testing
@testable import DulcetKit

// The Swift half of playlist editing (spec §18.6) and lyrics (§18.4): the words for the core's
// records and outcomes, what the session's editor keeps, the positional-edit context a playlist
// page builds, and the lyrics panel's model. The core behind the real adapters is covered by the
// core's own suites (ApplePlaylistLyricsFacadeTest and the playlist/lyrics suites).

// MARK: - Fakes

@MainActor
private final class RecordingPlaylists: DulcetPlaylistEditing {
    private(set) var edits: [DulcetPlaylistEdit] = []
    var completions: [@MainActor (DulcetPlaylistEditResult) -> Void] = []
    var outcomeHandler: (@MainActor (DulcetPlaylistOutcome) -> Void)?
    private(set) var cancelled = false
    /// What the core's outbox holds for `pendingChanges`; nil answers as a failed read.
    var pending: [DulcetPlaylistPendingChange]? = []
    private(set) var pendingReads = 0

    func pendingPlaylistChanges(completion: @escaping @MainActor ([DulcetPlaylistPendingChange]?) -> Void) {
        pendingReads += 1
        completion(pending)
    }

    func editPlaylist(_ edit: DulcetPlaylistEdit, completion: @escaping @MainActor (DulcetPlaylistEditResult) -> Void) {
        edits.append(edit)
        completions.append(completion)
    }

    func subscribePlaylistOutcomes(
        _ handler: @escaping @MainActor (DulcetPlaylistOutcome) -> Void
    ) -> any DulcetLibraryReaderCancellable {
        outcomeHandler = handler
        return Cancellation { [weak self] in self?.cancelled = true }
    }

    func complete(_ index: Int, record: String?, localID: String? = nil, errorKind: String? = nil) {
        completions[index](DulcetPlaylistEditResult(record: record, localID: localID, errorKind: errorKind))
    }
}

@MainActor
private final class Cancellation: DulcetLibraryReaderCancellable {
    private let action: () -> Void
    init(_ action: @escaping () -> Void) { self.action = action }
    func cancel() { action() }
}

@MainActor
private final class RecordingLyrics: DulcetLyricsReading {
    private(set) var reads: [(DulcetLyricsRequest, DulcetLyricsReadMode)] = []
    var completions: [@MainActor (DulcetLyricsPublication) -> Void] = []

    func readLyrics(
        _ request: DulcetLyricsRequest,
        mode: DulcetLyricsReadMode,
        completion: @escaping @MainActor (DulcetLyricsPublication) -> Void
    ) {
        reads.append((request, mode))
        completions.append(completion)
    }
}

private func outcome(
    _ kind: String,
    playlist: String = "p1",
    change: String? = "entries",
    localID: String? = nil,
    name: String? = nil,
    candidates: [String] = [],
    fields: [String] = [],
    errorKind: String? = nil
) -> DulcetPlaylistOutcome {
    DulcetPlaylistOutcome(
        kind: kind, playlistID: playlist, change: change, localID: localID, name: name,
        candidates: candidates, fields: fields, errorKind: errorKind
    )!
}

private func playlistItem(
    _ rawID: String = "p1",
    editable: Bool = true,
    pending: Bool = false,
    local: Bool = false,
    owner: String? = "someone",
    kind: String = "playlist"
) -> DulcetReaderItem {
    DulcetReaderItem(
        kind: kind, providerInstanceID: "provider-reader", rawID: rawID, title: "Mix",
        artistName: nil, artistRawID: nil, albumTitle: nil, albumRawID: nil, year: nil, genre: nil,
        durationMilliseconds: nil, songCount: 3, albumCount: nil, discNumber: nil, trackNumber: nil,
        sourceContainer: nil, artworkKey: nil, owner: owner, favourite: nil, rating: nil, playCount: nil,
        playability: nil, detailComplete: true, metadataMissing: false,
        editable: editable, pendingChanges: pending, local: local
    )!
}

private func track(_ rawID: String, album: String? = nil, cover: String? = nil) -> DulcetReaderItem {
    DulcetReaderItem(
        kind: "track", providerInstanceID: "provider-reader", rawID: rawID, title: rawID,
        artistName: "Artist", artistRawID: nil, albumTitle: nil, albumRawID: album, year: nil, genre: nil,
        durationMilliseconds: 1_000, songCount: nil, albumCount: nil, discNumber: nil, trackNumber: nil,
        sourceContainer: nil, artworkKey: cover, owner: nil, favourite: nil, rating: nil, playCount: nil,
        playability: "streamable", detailComplete: true, metadataMissing: false
    )!
}

private func playlistWindow(
    header: DulcetReaderItem?,
    tracks: [String],
    freshness: DulcetReaderFreshness = .live,
    coverage: String = "complete",
    leadingOffset: Int = 0
) -> DulcetLibraryWindow {
    DulcetLibraryWindow(
        sequence: 1, freshness: freshness, coverage: coverage, total: tracks.count,
        leadingOffset: leadingOffset, header: header, items: tracks.map { track($0) }, itemsState: "present",
        order: "server", anchorRawID: nil, anchorIndex: nil
    )
}

private let playlistID = DulcetProviderItemID(providerInstanceID: "provider-reader", rawID: "p1")

@Test
func pendingPlaylistCreatesNeverUseTheirCacheIdentityAsPlaybackContext() {
    let local = playlistItem("device-cache-id", pending: true, local: true)
    #expect(local.playbackSourceID == nil)
    #expect(local.playbackSourceKind == .library)
    let server = playlistItem("server-id/opaque:?", pending: true, local: false)
    #expect(server.playbackSourceKind == .playlist)
    #expect(server.playbackSourceID == server.id, "Pending membership edits keep the real server playlist identity")
}

// MARK: - Records and outcomes

@Test
func aRecordOutsideTheVocabularyIsTheDevicesFailureNeverASuccess() {
    let unknown = DulcetPlaylistEditResult(record: "savedProbably", localID: nil, errorKind: nil)
    #expect(unknown.record == nil)
    #expect(unknown.error == .internalFailure)
    #expect(DulcetPlaylistPresentation.notice(for: unknown, edit: .delete(playlistID: "p1")) == DulcetStrings.playlistEditNotRecorded)

    #expect(DulcetPlaylistOutcome(
        kind: "maybeSaved", playlistID: "p1", change: nil, localID: nil, name: nil,
        candidates: [], fields: [], errorKind: nil
    ) == nil)
}

@Test
func refusedPlaylistEditsExplainWhyAndRecordedCreatesAndAddsConfirm() {
    func notice(_ record: String, _ edit: DulcetPlaylistEdit = .delete(playlistID: "p1")) -> String? {
        DulcetPlaylistPresentation.notice(for: DulcetPlaylistEditResult(record: record, localID: nil, errorKind: nil), edit: edit)
    }
    #expect(notice("pending") == nil)
    #expect(notice("compactedAway") == nil)
    #expect(notice("unchanged") == nil)
    #expect(notice("pending", .create(name: "Road Mix", songs: ["t"])) == "Created “Road Mix”.")
    #expect(notice("pending", .append(playlistID: "p1", songs: ["t"])) == DulcetStrings.playlistAdded)
    #expect(notice("pending", .appendAlbum(playlistID: "p1", albumID: "a")) == DulcetStrings.playlistAdded)
    #expect(notice("invalid", .create(name: " ", songs: [])) == DulcetStrings.playlistNameRequired)
    #expect(notice("invalid", .rename(playlistID: "p1", name: "")) == DulcetStrings.playlistNameRequired)
    #expect(notice("invalid") == DulcetStrings.playlistEditInvalid)
    #expect(notice("notEditable") == DulcetStrings.playlistNotEditable)
    #expect(notice("notCached") == DulcetStrings.playlistNotCached)
    #expect(notice("staleView") == DulcetStrings.playlistStaleView)
    #expect(notice("deleted") == DulcetStrings.playlistDeleted)
    #expect(notice("notRecorded") == DulcetStrings.playlistEditNotRecorded)
    #expect(notice("alreadySent") == DulcetStrings.playlistAlreadySent)

    // A closed or cancelled client is the session ending, not something to tell the person.
    let closed = DulcetPlaylistEditResult(record: nil, localID: nil, errorKind: "closed")
    #expect(DulcetPlaylistPresentation.notice(for: closed, edit: .delete(playlistID: "p1")) == nil)
}

@Test
func aHeldChangeCanBeWithdrawnAndOtherFailuresOnlyExplained() {
    let held = DulcetPlaylistPresentation.problem(for: outcome("held", change: "details", errorKind: "forbidden"))
    #expect(held?.withdrawable == .details)
    #expect(held?.message.isEmpty == false)

    let busy = outcome("held", errorKind: "serverBusy")
    #expect(DulcetPlaylistPresentation.notice(for: busy) == DulcetStrings.playlistHeldBusy)

    for kind in ["notSaved", "changedElsewhere", "diverged", "superseded", "notRecorded"] {
        let problem = DulcetPlaylistPresentation.problem(for: outcome(kind, errorKind: "server"))
        #expect(problem != nil, "\(kind) must stay on the page")
        #expect(problem?.withdrawable == nil, "\(kind) has nothing left to withdraw")
    }
    #expect(DulcetPlaylistPresentation.problem(for: outcome("saved")) == nil)
    #expect(DulcetPlaylistPresentation.notice(for: outcome("saved")) == nil)

    let droppedOne = DulcetPlaylistOutcome(
        kind: "diverged", playlistID: "p1", change: "entries", localID: nil, name: nil,
        candidates: [], fields: [], errorKind: nil, droppedCount: 1
    )!
    #expect(DulcetPlaylistPresentation.notice(for: droppedOne) == "1 song wasn\u{2019}t added \u{2014} your server no longer has it.")
    #expect(DulcetPlaylistPresentation.problem(for: droppedOne)?.message == "1 song wasn\u{2019}t added \u{2014} your server no longer has it.")

    let droppedTwo = DulcetPlaylistOutcome(
        kind: "diverged", playlistID: "p1", change: "entries", localID: nil, name: nil,
        candidates: [], fields: [], errorKind: nil, droppedCount: 2
    )!
    #expect(DulcetPlaylistPresentation.notice(for: droppedTwo) == "2 songs weren\u{2019}t added \u{2014} your server no longer has them.")
    #expect(DulcetPlaylistPresentation.notice(for: outcome("diverged")) == DulcetStrings.playlistDiverged)
}

@Test
func aCreateInDoubtAsksAndIsNeverAnsweredForThePerson() {
    let duplicate = outcome("possibleDuplicate", change: "create", localID: "local-1", name: "Mix", candidates: ["s1", "s2"])
    let question = DulcetPlaylistPresentation.question(for: duplicate)
    #expect(question?.kind == .whichIsYours)
    #expect(question?.candidates == ["s1", "s2"])
    #expect(question?.localID == "local-1")

    let maybe = outcome("possiblyCreated", change: "create", localID: "local-2", name: "Mix", candidates: ["s3"])
    #expect(DulcetPlaylistPresentation.question(for: maybe)?.kind == .deleteMaybeCreated)
    #expect(DulcetPlaylistPresentation.question(for: outcome("saved")) == nil)
}

@Test
func aPlaylistsStatusSaysWhoseItIsAndWhetherItIsOnTheServer() {
    #expect(DulcetPlaylistPresentation.status(of: playlistItem()) == nil)
    #expect(DulcetPlaylistPresentation.status(of: playlistItem(pending: true)) == DulcetStrings.playlistChangesPending)
    #expect(DulcetPlaylistPresentation.status(of: playlistItem(pending: true, local: true)) == DulcetStrings.playlistNotYetOnServer)
    #expect(DulcetPlaylistPresentation.status(of: playlistItem(editable: false)) == DulcetStrings.playlistOwnedBy("someone"))
    // The playlist-only flags never leak onto another kind.
    let album = playlistItem(editable: true, pending: true, local: true, kind: "album")
    #expect(!album.isEditable && !album.hasPendingChanges && !album.isLocalPlaylist)
}

@Test
func playlistCollageUsesTheFirstFourDistinctAlbumCoversInOrder() {
    let tracks = [
        track("one", album: "a", cover: "cover-a"),
        track("two", album: "a", cover: "other-cover-for-a"),
        track("three", album: "b"),
        track("four", album: "b", cover: "cover-b"),
        track("five", cover: "cover-b"),
        track("six", cover: "cover-c"),
        track("seven", album: "d", cover: "cover-d"),
        track("eight", album: "e", cover: "cover-e"),
    ]
    let candidates = DulcetPlaylistPresentation.mosaicCandidates(in: tracks)
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: []).compactMap { $0.remoteReference?.artworkKey }
        == ["cover-a", "cover-b", "cover-c", "cover-d"])
    let missing = Set(candidates.compactMap(\.remoteReference).filter { $0.artworkKey == "cover-a" })
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: missing)
        .first?.remoteReference?.artworkKey == "other-cover-for-a")
    #expect(DulcetPlaylistPresentation.mosaicCandidates(in: [track("no-cover")]).isEmpty)
}

/// A mix's mosaic is built from songs that have a picture: a song whose album the server has no
/// cover for gives its tile to the next candidate, as Apple Music's mixes never show a blank tile.
@Test
func mixMosaicSkipsCoversTheServerHasNoPictureFor() {
    let tracks = [
        track("one", album: "a", cover: "cover-a"),
        track("two", album: "b", cover: "cover-b"),
        track("three", album: "c", cover: "cover-c"),
        track("four", album: "d", cover: "cover-d"),
        track("five", album: "e", cover: "cover-e"),
        track("six", album: "f", cover: "cover-f"),
    ]
    let candidates = DulcetPlaylistPresentation.mosaicCandidates(in: tracks)
    #expect(candidates.count == 6, "more candidates than tiles, so a coverless one can be replaced")
    let blank: Set<DulcetArtworkReference> = Set(candidates.compactMap(\.remoteReference)
        .filter { ["cover-a", "cover-c"].contains($0.artworkKey) })
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: blank)
        .compactMap { $0.remoteReference?.artworkKey } == ["cover-b", "cover-d", "cover-e", "cover-f"])
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: [])
        .compactMap { $0.remoteReference?.artworkKey } == ["cover-a", "cover-b", "cover-c", "cover-d"])
    let allBlank = Set(candidates.compactMap(\.remoteReference))
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: allBlank)
        .compactMap { $0.remoteReference?.artworkKey } == ["cover-a", "cover-b", "cover-c", "cover-d"],
            "with no real cover anywhere the first albums' made covers are drawn")
    let loose = DulcetPlaylistPresentation.mosaicCandidates(in: [track("loose", cover: "cover-x")])
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: loose, withoutPicture: Set(loose.compactMap(\.remoteReference))).isEmpty,
            "a song with no album has no made cover, so the collection's own fallback is drawn")
}

/// Each miss asks the server about one more cover, so a long mix of coverless albums stops looking.
@Test
func mixMosaicStopsLookingWhenEveryCoverIsMissing() {
    let candidates = DulcetPlaylistPresentation.mosaicCandidates(in: (0..<200).map { track("t\($0)", album: "a\($0)", cover: "c\($0)") })
    var missing: Set<DulcetArtworkReference> = []
    while let next = DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: missing)
        .compactMap(\.remoteReference).first(where: { !missing.contains($0) }) { missing.insert(next) }
    #expect(missing.count == DulcetPlaylistPresentation.mosaicMissLimit)
    #expect(DulcetPlaylistPresentation.mosaicCovers(from: candidates, withoutPicture: missing).count == 4)
}

@Test
func playlistRuntimeIncludesRepeatedEntriesAndRequiresTheWholePlaylist() {
    let complete = playlistWindow(header: playlistItem(), tracks: ["first", "first", "last"])
    #expect(DulcetPlaylistPresentation.duration(of: complete) == .seconds(3))
    #expect(DulcetPlaylistPresentation.duration(of: playlistWindow(header: playlistItem(), tracks: ["first"])) == nil)
    #expect(DulcetPlaylistPresentation.duration(of: playlistWindow(header: playlistItem(),
        tracks: ["first", "first", "last"], coverage: "open")) == nil)
}

// MARK: - The editor

@Test @MainActor
func addingSongsFromTheOpenPlaylistUsesTheExistingAppendEditor() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    editor.appendSongs(["song-1", "song-2"], to: "p1")
    #expect(fake.edits == [.append(playlistID: "p1", songs: ["song-1", "song-2"])])
}

#if os(macOS) || os(iOS)
@Test @MainActor
func theSongPickerKeepsPickOrderAcrossUndoAndCommitsEverySongOnce() throws {
    let tracks = ["song-1", "song-2", "song-3"].map { rawID in
        DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: "fixture", rawID: rawID),
            title: rawID,
            credits: [],
            albumTitle: nil,
            duration: .seconds(60),
            mediaSourceID: nil,
            artwork: DulcetArtwork(seed: rawID, palette: .indigoCoral)
        )
    }
    var selection = DulcetPlaylistSongPickerSelection()
    selection.toggle(tracks[1])
    selection.toggle(tracks[0])
    selection.toggle(tracks[2])
    #expect(selection.songIDs == [tracks[1].id.rawID, tracks[0].id.rawID, tracks[2].id.rawID])

    selection.toggle(tracks[0])
    #expect(!selection.contains(tracks[0]))
    #expect(selection.songIDs == [tracks[1].id.rawID, tracks[2].id.rawID])
    selection.toggle(tracks[0])
    #expect(selection.contains(tracks[0]))

    let fake = RecordingPlaylists()
    selection.commit(using: DulcetPlaylistEditor(editing: fake, session: nil), playlistID: "p1")
    #expect(fake.edits == [.append(
        playlistID: "p1",
        songs: [tracks[1].id.rawID, tracks[2].id.rawID, tracks[0].id.rawID]
    )])
}

@Test @MainActor
func theSongPickerRefusesAPlaylistOrPickOutsideTheAccountProvider() {
    func track(_ provider: String) -> DulcetTrack {
        DulcetTrack(
            id: DulcetProviderItemID(providerInstanceID: provider, rawID: "song"),
            title: "Song", credits: [], albumTitle: nil, duration: .seconds(60), mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "song", palette: .indigoCoral)
        )
    }
    let playlist = DulcetProviderItemID(providerInstanceID: "fixture", rawID: "playlist")
    var selection = DulcetPlaylistSongPickerSelection()
    selection.toggle(track("fixture"))
    #expect(selection.canCommit(to: playlist, accountProviderID: "fixture"))
    #expect(!selection.canCommit(to: playlist, accountProviderID: "other"))
    selection.toggle(track("other"))
    #expect(!selection.canCommit(to: playlist, accountProviderID: "fixture"))
}
#endif

@Test @MainActor
func theEditorKeepsProblemsQuestionsAndCreatedIDsFromOutcomes() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)

    fake.outcomeHandler?(outcome("held", errorKind: "forbidden"))
    #expect(editor.problems["p1"]?.withdrawable == .entries)
    fake.outcomeHandler?(outcome("saved"))
    #expect(editor.problems["p1"] == nil)

    fake.outcomeHandler?(outcome("created", playlist: "server-9", change: "create", localID: "local-1"))
    #expect(editor.created == ["local-1": "server-9"])
    #expect(editor.resolvedID("local-1") == "server-9")
    #expect(editor.resolvedID("other") == "other")

    fake.outcomeHandler?(outcome("possibleDuplicate", change: "create", localID: "local-2", name: "Mix", candidates: ["s1"]))
    let question = try? #require(editor.question)
    editor.answer(question!, choosing: "s1")
    #expect(editor.question == nil)
    guard case let .chooseCreated(localID, chosen) = fake.edits.last else {
        Issue.record("answering must send chooseCreated, got \(String(describing: fake.edits.last))")
        return
    }
    #expect(localID == "local-2" && chosen == "s1")

    editor.close()
    #expect(fake.cancelled)
}

private func waiting(_ localID: String, name: String = "Mix", candidates: [String]) -> DulcetPlaylistPendingChange {
    DulcetPlaylistPendingChange(playlistID: localID, change: "create", name: name, candidates: candidates)
}

// Review blocker 1: a playlist row's context-menu Delete records nothing until the person
// confirms, through the same dialog as the playlist's page.
@Test @MainActor
func aContextMenuDeleteIsRecordedOnlyOnceThePersonConfirms() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)

    editor.requestDeletion(of: "p1")
    #expect(editor.deletionToConfirm == "p1")
    #expect(fake.edits.isEmpty, "asking to delete must not record a delete")
    editor.cancelDeletion()
    #expect(editor.deletionToConfirm == nil)
    editor.confirmDeletion()
    #expect(fake.edits.isEmpty, "a cancelled request cannot be confirmed afterwards")

    editor.requestDeletion(of: "p2")
    editor.confirmDeletion()
    #expect(fake.edits == [.delete(playlistID: "p2")])
    #expect(editor.deletionToConfirm == nil)
}

// Review blocker 2: a create in doubt is never left waiting with no way to answer. Questions
// queue rather than overwrite; Decide Later leaves the page able to ask; a new editor asks
// again from the core's pending changes.
@Test @MainActor
func aSecondQuestionQueuesBehindTheFirstAndDecideLaterLeavesAWayBack() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    fake.pending = [waiting("local-1", candidates: ["s1"]), waiting("local-2", name: "Other", candidates: ["s2"])]

    fake.outcomeHandler?(outcome("possibleDuplicate", playlist: "local-1", change: "create", localID: "local-1", name: "Mix", candidates: ["s1"]))
    fake.outcomeHandler?(outcome("possibleDuplicate", playlist: "local-2", change: "create", localID: "local-2", name: "Other", candidates: ["s2"]))
    fake.outcomeHandler?(outcome("possiblyCreated", playlist: "local-3", change: "create", localID: "local-3", name: "Gone", candidates: ["s3"]))
    #expect(editor.questions.map(\.localID) == ["local-1", "local-2", "local-3"], "a later outcome overwrote an earlier question")

    let first = try! #require(editor.question)
    editor.dismissQuestion(first)
    #expect(editor.question?.localID == "local-2", "Decide Later must move on to the next question")
    #expect(!editor.questions.contains { $0.localID == "local-1" }, "a deferred question is not re-asked at once")
    #expect(editor.awaitingChoice["local-1"] != nil, "the page of a deferred create must be able to ask again")

    editor.reask("local-1")
    #expect(editor.questions.last?.localID == "local-1")

    // Keep It is an answer: the maybe-created question goes and deletes nothing.
    let maybe = try! #require(editor.questions.first { $0.kind == .deleteMaybeCreated })
    editor.dismissQuestion(maybe)
    #expect(!editor.questions.contains { $0.kind == .deleteMaybeCreated })
    #expect(fake.edits.isEmpty)

    // A create the core no longer keeps waiting is not asked about.
    fake.pending = [waiting("local-1", candidates: ["s1"])]
    editor.refreshQuestions()
    #expect(editor.questions.map(\.localID) == ["local-1"])
    #expect(editor.awaitingChoice["local-2"] == nil)

    // A failed read drops nothing.
    fake.pending = nil
    editor.refreshQuestions()
    #expect(editor.questions.map(\.localID) == ["local-1"])
}

@Test @MainActor
func aNewEditorAsksAgainWhatTheCoreStillKeepsWaitingAndWhatItsPredecessorLeft() {
    let fake = RecordingPlaylists()
    fake.pending = [
        DulcetPlaylistPendingChange(playlistID: "p9", change: "details", name: nil, candidates: nil),
        waiting("local-1", candidates: ["s1", "s2"]),
    ]
    let carried = DulcetPlaylistQuestion(kind: .deleteMaybeCreated, localID: "local-3", name: "Gone", candidates: ["s3"])
    let editor = DulcetPlaylistEditor(editing: fake, session: nil, carried: [carried])
    #expect(fake.pendingReads == 1, "the editor must read the core's pending changes when it starts")
    #expect(editor.questions.map(\.localID) == ["local-3", "local-1"])
    let asked = try! #require(editor.questions.last)
    #expect(asked.kind == .whichIsYours && asked.name == "Mix" && asked.candidates == ["s1", "s2"])
    #expect(editor.unansweredDeletionQuestions == [carried], "a maybe-created question must survive to the next editor")

    // A question the core asks afresh after a deferral is asked at once.
    editor.dismissQuestion(asked)
    #expect(!editor.questions.contains { $0.localID == "local-1" })
    fake.outcomeHandler?(outcome("possibleDuplicate", playlist: "local-1", change: "create", localID: "local-1", name: "Mix", candidates: ["s2"]))
    #expect(editor.questions.last?.candidates == ["s2"])

    editor.close()
    #expect(editor.questions.isEmpty)
    editor.refreshQuestions()
    #expect(fake.pendingReads == 2, "a closed editor reads nothing")
}

// Review blocker 3: candidates are named by id only and share the sent name, so two or more
// cannot be told apart -- neither adopting nor deleting one is offered, and a guessed answer is
// refused.
@Test @MainActor
func aCandidateIsOfferedOnlyWhenItIsTheOnlyOne() {
    let many = DulcetPlaylistQuestion(kind: .whichIsYours, localID: "local-1", name: "Mix", candidates: ["s1", "s2"])
    #expect(DulcetPlaylistPresentation.choices(for: many) == [.createAgain, .decideLater])
    let manyDeletions = DulcetPlaylistQuestion(kind: .deleteMaybeCreated, localID: "local-2", name: "Mix", candidates: ["s1", "s2"])
    #expect(DulcetPlaylistPresentation.choices(for: manyDeletions) == [.keep])
    #expect(DulcetPlaylistPresentation.message(for: many) == DulcetStrings.playlistWhichIsYoursManyMessage("Mix", 2))

    let one = DulcetPlaylistQuestion(kind: .whichIsYours, localID: "local-1", name: "Mix", candidates: ["s1"])
    #expect(DulcetPlaylistPresentation.choices(for: one) == [.adopt("s1"), .createAgain, .decideLater])
    let oneDeletion = DulcetPlaylistQuestion(kind: .deleteMaybeCreated, localID: "local-2", name: "Mix", candidates: ["s1"])
    #expect(DulcetPlaylistPresentation.choices(for: oneDeletion) == [.delete("s1"), .keep])

    let fake = RecordingPlaylists()
    fake.pending = [waiting("local-1", candidates: ["s1", "s2"])]
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    fake.outcomeHandler?(outcome("possiblyCreated", playlist: "local-2", change: "create", localID: "local-2", name: "Mix", candidates: ["s1", "s2"]))
    editor.answer(many, choosing: "s2")
    editor.answer(manyDeletions, choosing: "s1")
    #expect(fake.edits.isEmpty, "one of several candidates was adopted or deleted on a guess")
    #expect(editor.questions.count == 2, "a refused answer must leave its question asked")

    editor.answer(many, choosing: nil)
    #expect(fake.edits == [.chooseCreated(localID: "local-1", playlistID: nil)])
}

@Test @MainActor
func aWithdrawnChangeClearsItsProblemOnlyOnceTheCoreRecordedIt() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    fake.outcomeHandler?(outcome("held", errorKind: "forbidden"))

    editor.perform(.withdraw(playlistID: "p1", change: .entries))
    #expect(editor.problems["p1"] != nil, "cleared before the core answered")
    fake.complete(0, record: nil, errorKind: "internalFailure")
    #expect(editor.problems["p1"] != nil, "a withdrawal that never ran leaves the problem")

    editor.perform(.withdraw(playlistID: "p1", change: .entries))
    fake.complete(1, record: "compactedAway")
    #expect(editor.problems["p1"] == nil)
}

@Test @MainActor
func aRenameRefusedBecauseThePlaylistIsGoneIsSaidOnItsPage() {
    // The page learned the playlist is gone while the rename prompt was open: the core refuses
    // the rename before anything is sent, and the page must keep saying so after the notice.
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    editor.perform(.rename(playlistID: "p1", name: "New"))
    #expect(editor.problems["p1"] == nil, "said before the core answered")
    fake.complete(0, record: "deleted")
    #expect(editor.problems["p1"] == DulcetPlaylistProblem(message: DulcetStrings.playlistDeleted, withdrawable: nil))

    // Any other edit naming the playlist says it the same way; a refusal about the tap does not.
    editor.perform(.append(playlistID: "p2", songs: ["t1"]))
    fake.complete(1, record: "deleted")
    #expect(editor.problems["p2"]?.message == DulcetStrings.playlistDeleted)
    for (index, record) in ["staleView", "notCached", "notEditable", "invalid", "pending"].enumerated() {
        editor.perform(.rename(playlistID: "p3", name: "New"))
        fake.complete(2 + index, record: record)
    }
    editor.perform(.rename(playlistID: "p3", name: "New"))
    fake.complete(7, record: nil, errorKind: "internalFailure")
    #expect(editor.problems["p3"] == nil, "only a gone playlist is a state of the page")
}

@Test @MainActor
func aNewPlaylistFromAnAlbumIsMadeWithItsSongsInOneStep() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    editor.addition = .album("album-7", title: "Album")

    editor.createPlaylist(named: "Mix", with: editor.addition)
    #expect(editor.addition == nil)
    fake.complete(0, record: "notCached")
    #expect(fake.edits == [.createFromAlbum(name: "Mix", albumID: "album-7")], "no empty playlist beside it")
}

@Test @MainActor
func addingSongsAppendsInOrderAndClosesTheChooser() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    editor.addition = .songs(["t2", "t1", "t2"], title: "Songs")
    editor.add(editor.addition!, to: "p1")
    #expect(editor.addition == nil)
    #expect(fake.edits == [.append(playlistID: "p1", songs: ["t2", "t1", "t2"])])
}

@Test @MainActor
func theChooserTakesOneChoiceAndASecondTapWhileItClosesAddsNothing() {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    let songs = DulcetPlaylistAddition.songs(["t1"], title: "Song")
    editor.addition = songs
    // The sheet holds its own copy of the addition until it has left the screen, so a quick
    // second tap, on the same row or another, arrives with it after the first closed the chooser.
    editor.add(songs, to: "p1")
    editor.add(songs, to: "p1")
    editor.add(songs, to: "p2")
    editor.createPlaylist(named: "Mix", with: songs)
    #expect(fake.edits == [.append(playlistID: "p1", songs: ["t1"])])

    // Presented again, the same songs can be added again: that is a new choice.
    editor.addition = songs
    editor.add(songs, to: "p1")
    #expect(fake.edits == [.append(playlistID: "p1", songs: ["t1"]), .append(playlistID: "p1", songs: ["t1"])])

    // New Playlist from the playlists screen carries no addition and is never refused.
    editor.createPlaylist(named: "Empty", with: nil)
    #expect(fake.edits.last == .create(name: "Empty", songs: []))
}

// MARK: - The positional-edit context

@Test
func positionalEditsCarryTheViewThePersonActedOn() throws {
    let window = playlistWindow(header: playlistItem(), tracks: ["a", "b", "b", "c"])
    let context = try #require(DulcetPlaylistEditContext(window: window, id: playlistID))
    #expect(context.expected == ["a", "b", "b", "c"])
    #expect(context.remove(2) == .remove(playlistID: "p1", indices: [2], expected: ["a", "b", "b", "c"]))

    // List.onMove names the gap before the row is taken out; the core names the final index.
    #expect(context.move(IndexSet(integer: 0), toOffset: 4) == .move(playlistID: "p1", from: 0, to: 3, expected: context.expected))
    #expect(context.move(IndexSet(integer: 3), toOffset: 0) == .move(playlistID: "p1", from: 3, to: 0, expected: context.expected))
    #expect(context.move(IndexSet(integer: 1), toOffset: 2) == nil, "dropping a row into its own gap moves nothing")
    #expect(context.move(IndexSet(integer: 1), toOffset: 1) == nil)
    #expect(context.move(IndexSet([0, 1]), toOffset: 4) == nil, "one row moves at a time")
}

/// Each edit names the list the ones before it leave, or the core refuses it as made on an old view.
@Test
func editsOfSeveralRowsBuildOnEachOther() throws {
    let window = playlistWindow(header: playlistItem(), tracks: ["a", "b", "b", "c", "d"])
    let context = try #require(DulcetPlaylistEditContext(window: window, id: playlistID))
    #expect(try applying(context.moves([0, 3], toOffset: 5), to: context.expected) == ["b", "b", "d", "a", "c"])
    #expect(context.moves([1, 2], toOffset: 2).isEmpty)
}

#if os(macOS)
@Test @MainActor
func onlyARecordedRemovalOffersOneUndo() throws {
    let fake = RecordingPlaylists()
    let editor = DulcetPlaylistEditor(editing: fake, session: nil)
    let manager = UndoManager()
    let songs = ["a", "b", "a"]
    let edit = DulcetPlaylistEdit.remove(playlistID: "p", indices: [0, 2], expected: songs)
    editor.perform(inOrder: [edit], undoManager: manager)
    fake.complete(0, record: "staleView")
    editor.perform(inOrder: [edit], undoManager: manager)
    #expect(!manager.canUndo)
    fake.complete(1, record: "pending")
    manager.undo()
    #expect(fake.edits == [edit, edit, .restore(playlistID: "p", indices: [0, 2], original: songs)])
}

/// Songs is the table from the first frame, also while its rows are still being read; only a list that turned
/// out empty or cannot be read is the general page's to explain.
@Test
func songsOnTheMacWaitsForItsRowsAsTheTable() {
    let empty = playlistWindow(header: nil, tracks: [])
    #expect(DulcetMacSongsPage.shows(nil))
    #expect(DulcetMacSongsPage.shows(playlistWindow(header: nil, tracks: [], freshness: .loading)))
    #expect(DulcetMacSongsPage.shows(playlistWindow(header: nil, tracks: ["a"])))
    #expect(!DulcetMacSongsPage.shows(empty))
    #expect(!DulcetMacSongsPage.shows(playlistWindow(header: nil, tracks: [], freshness: .unavailable(.notCachedOffline))))
}

@Test @MainActor
func goToCurrentSongRevealsThePlayingCopyEvenAfterAnotherSongWasInserted() throws {
    typealias Row = DulcetMacPlaylistRow
    let songs = ["a", "b", "c", "b", "d"].map { track($0) }
    let queue = songs.compactMap(\.playableTrack)
    let playing = DulcetNowPlaying(
        current: queue[3], queue: queue, currentIndex: 3, source: .init(kind: .playlist, id: playlistID),
        elapsed: .zero, isPlaying: true, outputName: "", volume: 1, audioFormat: .init(codec: "", sampleRateKilohertz: 0)
    )
    let selection = DulcetMacSongSelection()
    selection.reveal(playing)
    let id = try #require(selection.rowToReveal)
    #expect(Row.matching(id, in: Row.rows(of: [track("x")] + songs))?.index == 4)
    #expect(Row.matching(id, in: Row.rows(of: Array(songs.prefix(3))))?.index == 1)
}

/// Delete takes what is chosen, so a second one must find nothing chosen that the listener did not choose.
@Test
func aPlaylistsOtherCopyOfASongIsNeverChosenByAnEdit() {
    typealias Row = DulcetMacPlaylistRow
    let songs = playlistWindow(header: playlistItem(), tracks: ["a", "b", "c", "b"]).items
    let rows = Row.rows(of: songs)
    let withoutFirst = Row.rows(of: Array(songs.dropFirst(2)))
    #expect(Row.chosen([rows[0].id, rows[1].id], from: rows.map(\.id), to: withoutFirst.map(\.id)).isEmpty)
    #expect(Row.chosen([rows[2].id], from: rows.map(\.id), to: withoutFirst.map(\.id)) == [rows[2].id])

    let moved = Row.chosen([rows[1].id], moving: [1], to: 4, in: songs)
    #expect(moved.items.map(\.id.rawID) == ["a", "c", "b", "b"])
    #expect(Row.rows(of: moved.items).filter { moved.chosen.contains($0.id) }.map(\.index) == [3])
}
#endif

/// What the core makes of the edits, refusing one made against another list.
private func applying(_ edits: [DulcetPlaylistEdit], to songs: [String]) throws -> [String] {
    var list = songs
    for edit in edits {
        switch edit {
        case let .move(_, from, to, expected):
            try #require(expected == list)
            list.insert(list.remove(at: from), at: to)
        default: Issue.record("not an edit of the list's rows: \(edit)")
        }
    }
    return list
}

@Test
func noPositionalEditIsOfferedOnAViewThatIsNotTheWholePlaylist() {
    #expect(DulcetPlaylistEditContext(window: playlistWindow(header: playlistItem(editable: false), tracks: ["a"]), id: playlistID) == nil)
    #expect(DulcetPlaylistEditContext(window: playlistWindow(header: nil, tracks: ["a"]), id: playlistID) == nil)
    #expect(DulcetPlaylistEditContext(window: playlistWindow(header: playlistItem(), tracks: ["a"], coverage: "open"), id: playlistID) == nil)
    #expect(DulcetPlaylistEditContext(window: playlistWindow(header: playlistItem(), tracks: ["a"], leadingOffset: 50), id: playlistID) == nil)
    #expect(DulcetPlaylistEditContext(
        window: playlistWindow(header: playlistItem(), tracks: [], freshness: .unavailable(.notCachedOffline)), id: playlistID
    ) == nil)
    // Offline edits of a cached playlist queue (§18.6).
    #expect(DulcetPlaylistEditContext(
        window: playlistWindow(header: playlistItem(), tracks: ["a"], freshness: .cached(.offline, asOf: nil)), id: playlistID
    ) != nil)
}

// MARK: - Lyrics

private func lyricsPublication(
    _ state: String,
    synced: Bool = true,
    freshness: DulcetReaderFreshness = .live,
    errorKind: String? = nil,
    cursor: @escaping @Sendable (Int64) -> DulcetLyricsCursor = { _ in .none }
) -> DulcetLyricsPublication {
    let document = DulcetLyricsDocument(
        synced: synced,
        lines: [DulcetLyricsLine(text: "one", startMilliseconds: 1_000), DulcetLyricsLine(text: "two", startMilliseconds: 2_000)],
        language: "en", trimmed: false, cursor: cursor
    )
    return DulcetLyricsPublication(
        trackRawID: "t1", state: state, document: state == "lyrics" ? document : nil,
        freshness: freshness, breakerOpen: false, errorKind: errorKind
    )
}

@Test
func theLyricsPanelDrawsWhatTheCorePublishedAndNeverASpinnerForNone() {
    guard case .synced = DulcetLyricsPresentation.state(lyricsPublication("lyrics"), loading: false) else {
        Issue.record("synced lyrics must draw synced"); return
    }
    guard case .plain = DulcetLyricsPresentation.state(lyricsPublication("lyrics", synced: false), loading: true) else {
        Issue.record("plain lyrics must draw plain"); return
    }
    #expect(DulcetLyricsPresentation.state(lyricsPublication("none"), loading: true) == .none)
    #expect(DulcetLyricsPresentation.state(nil, loading: false) == .loading)
    #expect(DulcetLyricsPresentation.state(lyricsPublication("unavailable"), loading: true) == .loading)
    #expect(DulcetLyricsPresentation.state(
        lyricsPublication("unavailable", freshness: .unavailable(.notCachedOffline)), loading: false
    ) == .unavailable(message: DulcetStrings.lyricsOffline, offersRetry: false))
    guard case let .unavailable(_, retry) = DulcetLyricsPresentation.state(
        lyricsPublication("unavailable", freshness: .unavailable(.failed(.server))), loading: false
    ) else { Issue.record("a failure must be unavailable"); return }
    #expect(retry)
    // A state word outside the vocabulary is unavailable, never lyrics.
    #expect(DulcetLyricsPublication(
        trackRawID: "t1", state: "maybe", document: nil, freshness: .live, breakerOpen: false, errorKind: nil
    ).content == .unavailable)
    #expect(DulcetLyricsPresentation.status(lyricsPublication("lyrics", freshness: .cached(.offline, asOf: nil))) == DulcetStrings.lyricsShownOffline)
    #expect(DulcetLyricsPresentation.status(lyricsPublication("lyrics")) == nil)
}

@Test
func theCurrentLineIsTheCoresCursorInWholeMillisecondsAndNoneWhenUnsynced() {
    final class Positions: @unchecked Sendable { var seen: [Int64] = [] }
    let positions = Positions()
    let publication = lyricsPublication("lyrics") { milliseconds in
        positions.seen.append(milliseconds)
        return DulcetLyricsCursor(index: 1, lastIndex: 1, isInterlude: false)
    }
    guard case let .lyrics(document) = publication.content else { Issue.record("expected lyrics"); return }
    let cursor = document.cursor(at: .milliseconds(2_345) + .nanoseconds(900_000))
    #expect(positions.seen == [2_345])
    #expect(cursor.contains(1) && !cursor.contains(0))

    guard case let .lyrics(plain) = lyricsPublication("lyrics", synced: false) { _ in
        Issue.record("an unsynced document must not ask the core"); return .none
    }.content else { return }
    #expect(plain.cursor(at: .seconds(5)) == .none)

    #expect(!DulcetLyricsCursor(index: 0, lastIndex: 0, isInterlude: true).contains(0))
    #expect(!DulcetLyricsCursor.none.contains(0))
}

@Test
func theClockMovesLyricsOnBetweenPlayerTicksButNeverFarAhead() {
    let start = Date(timeIntervalSince1970: 1_000)
    let anchor = DulcetLyricsClockAnchor(elapsed: .seconds(10), at: start)
    #expect(anchor.position(at: start.addingTimeInterval(0.5), playing: true) == .milliseconds(10_500))
    #expect(anchor.position(at: start.addingTimeInterval(30), playing: true) == .seconds(12))
    #expect(anchor.position(at: start.addingTimeInterval(0.5), playing: false) == .seconds(10))
    #expect(anchor.position(at: start.addingTimeInterval(-3), playing: true) == .seconds(10))
}

@Test @MainActor
func theModelPaintsTheStoredDocumentThenTheLiveOneAndDropsALateAnswer() {
    let reader = RecordingLyrics()
    let model = DulcetLyricsModel()
    let first = DulcetLyricsRequest(trackRawID: "t1", artist: "A", title: "One")
    model.load(first, from: reader)
    #expect(reader.reads.map(\.1) == [.cached, .read])
    #expect(model.state == .loading)

    reader.completions[0](lyricsPublication("lyrics", freshness: .cached(.offline, asOf: nil)))
    guard case .synced = model.state else { Issue.record("the stored document paints at once"); return }
    reader.completions[1](lyricsPublication("none"))
    #expect(model.state == .none)

    // The same request again reads nothing; another track drops the first one's answers.
    model.load(first, from: reader)
    #expect(reader.reads.count == 2)
    model.load(DulcetLyricsRequest(trackRawID: "t2", artist: nil, title: nil), from: reader)
    #expect(model.state == .loading)
    reader.completions[1](lyricsPublication("lyrics"))
    #expect(model.state == .loading, "a late answer for the previous track must not paint")

    model.retry(from: reader)
    #expect(reader.reads.last?.1 == .retry)
    reader.completions.last?(lyricsPublication("none"))
    #expect(model.state == .none)
}

@Test @MainActor
func aReloadKeepsWhatIsShownUntilItsAnswerAndDropsEveryEarlierRead() {
    let reader = RecordingLyrics()
    let model = DulcetLyricsModel()
    model.load(DulcetLyricsRequest(trackRawID: "t1", artist: nil, title: nil), from: reader)
    reader.completions[1](lyricsPublication("unavailable", freshness: .unavailable(.notCachedOffline)))
    let offline = model.state

    // A reconnect reads again; the offline answer stays until the new one arrives.
    model.reload(from: reader)
    #expect(reader.reads.last?.1 == .read)
    #expect(reader.reads.count == 3)
    #expect(model.publication?.freshness == .unavailable(.notCachedOffline))
    guard case .unavailable = offline else { Issue.record("expected the offline state first"); return }

    // The first load's stored read answering late must not repaint over the reload.
    reader.completions[0](lyricsPublication("none"))
    #expect(model.publication?.freshness == .unavailable(.notCachedOffline))
    reader.completions[2](lyricsPublication("lyrics"))
    guard case .synced = model.state else { Issue.record("the reload's answer must paint, got \(model.state)"); return }
}

@Test @MainActor
func withNoReaderTheModelSaysUnavailableRatherThanSpinning() {
    let model = DulcetLyricsModel()
    model.load(DulcetLyricsRequest(trackRawID: "t1", artist: nil, title: nil), from: nil)
    guard case .unavailable = model.state else { Issue.record("expected unavailable, got \(model.state)"); return }
}

private func syncedDocument(_ lines: [(String, Int64)]) -> DulcetLyricsDocument {
    DulcetLyricsDocument(
        synced: true,
        lines: lines.map { DulcetLyricsLine(text: $0.0, startMilliseconds: $0.1) },
        language: "en", trimmed: false, cursor: { _ in .none }
    )
}

@Test
func anInstrumentalGapShowsTheDotsWhereTheNextLineWillAppear() {
    let song = syncedDocument([("a line that is sung", 1_000), ("next one", 4_000), ("then silence", 6_500), ("two", 30_000)])
    // The song's pace is 312 ms a character, so "then silence" is sung until 10.2 s. Until then it
    // stays the current line; the dots stand at line 3 from there until "two" starts.
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(6_500)) == nil)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(10_200)) == nil)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(10_300)) == 3)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(29_999)) == 3)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(30_000)) == nil)
    // Lines that follow one another at a slow pace are sung, not silent.
    let slow = syncedDocument([("a slow line of this song", 0), ("another slow line of it", 6_000), ("and a third one like it", 12_000), ("end", 18_000)])
    #expect((0..<18).allSatisfy { DulcetLyricsPresentation.instrumentalGap(in: slow, at: .seconds($0)) == nil })
    // While the dots stand no line is lit, and the lines keep their places.
    let sung = DulcetLyricsCursor(index: 2, lastIndex: 2, isInterlude: false)
    #expect(!sung.resting.contains(2) && sung.resting.index == 2)
    #expect(DulcetLyricsDimming.distance(of: 2, cursor: sung.resting) == 1)
    // Under the threshold there are no dots: the first line starts one second in.
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .zero) == nil)
    // A long silence before the first line gets the dots at line 0.
    let slowStart = syncedDocument([("one", 6_000), ("two", 7_000)])
    #expect(DulcetLyricsPresentation.instrumentalGap(in: slowStart, at: .zero) == 0)
    // Exactly at the threshold the gap counts.
    let atThreshold = syncedDocument([("one", 4_000), ("two", 4_500)])
    #expect(DulcetLyricsPresentation.instrumentalGap(in: atThreshold, at: .zero) == 0)

    // A blank line marks where the singing ends (the fixture shape of "Thirty One Seconds": sung,
    // blank, sung): the dots stand in its row from its start, and a short one keeps its ellipsis.
    let withBlank = syncedDocument([("one", 1_000), ("", 2_000), ("three", 12_000)])
    #expect(DulcetLyricsPresentation.instrumentalGap(in: withBlank, at: .milliseconds(1_999)) == nil)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: withBlank, at: .milliseconds(2_000)) == 1)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: withBlank, at: .milliseconds(11_999)) == 1)
    #expect(DulcetLyricsPresentation.instrumentalGap(in: withBlank, at: .milliseconds(12_000)) == nil)
    let shortBlank = syncedDocument([("one", 1_000), ("", 2_000), ("three", 5_000)])
    #expect(DulcetLyricsPresentation.instrumentalGap(in: shortBlank, at: .milliseconds(3_000)) == nil)

    // Unsynced lyrics carry no starts and never show the dots.
    let plain = DulcetLyricsDocument(
        synced: false,
        lines: [DulcetLyricsLine(text: "one", startMilliseconds: nil)],
        language: "en", trimmed: false, cursor: { _ in .none }
    )
    #expect(DulcetLyricsPresentation.instrumentalGap(in: plain, at: .zero) == nil)
    // The control: a known long gap must be found, or the negatives above prove nothing.
    #expect(DulcetLyricsPresentation.instrumentalGap(in: song, at: .milliseconds(20_000)) == 3)
}

@Test
func aHandScrollPausesTheFollowUntilThreeSecondsAfterItStops() {
    let t0 = Date(timeIntervalSince1970: 1_000)
    var follow = DulcetLyricsFollow()
    #expect(follow.following(at: t0))

    follow.noteManualScroll(at: t0)
    #expect(!follow.following(at: t0))
    #expect(!follow.following(at: t0.addingTimeInterval(2.9)))
    #expect(follow.following(at: t0.addingTimeInterval(3)))

    // Another scroll before the pause runs out extends it.
    follow.noteManualScroll(at: t0.addingTimeInterval(2))
    follow.noteManualScroll(at: t0.addingTimeInterval(4))
    #expect(!follow.following(at: t0.addingTimeInterval(6.9)))
    #expect(follow.following(at: t0.addingTimeInterval(7)))
}

@Test
func aLineTapSeeksToItsStartAndResumesTheFollow() {
    let t0 = Date(timeIntervalSince1970: 1_000)
    var follow = DulcetLyricsFollow()
    follow.noteManualScroll(at: t0)
    #expect(!follow.following(at: t0))

    var seeks: [Duration] = []
    let line = DulcetLyricsLine(text: "two", startMilliseconds: 2_000)
    follow.lineTapped(line, canSeek: true, at: t0.addingTimeInterval(1)) { seeks.append($0) }
    #expect(seeks == [.milliseconds(2_000)])
    #expect(follow.following(at: t0.addingTimeInterval(1)), "a tap resumes the follow at once")

    // A track that cannot be sought and a line without a start send nothing and keep the pause.
    follow.noteManualScroll(at: t0)
    follow.lineTapped(line, canSeek: false, at: t0.addingTimeInterval(1)) { seeks.append($0) }
    follow.lineTapped(DulcetLyricsLine(text: "plain", startMilliseconds: nil), canSeek: true, at: t0.addingTimeInterval(1)) { seeks.append($0) }
    #expect(seeks == [.milliseconds(2_000)])
    #expect(!follow.following(at: t0.addingTimeInterval(1)))
}

@Test func syncedLyricsSetTheSungLineApartAndKeepItsNeighboursReadable() {
    // The sung line is full strength, full size and sharp.
    #expect(DulcetLyricsDimming.opacity(distance: 0, following: true) == 1)
    #expect(DulcetLyricsDimming.scale(distance: 0, following: true, reduceMotion: false) == 1)
    #expect(DulcetLyricsDimming.blur(distance: 0, following: true, reduceMotion: false) == 0)
    // Its neighbours are clearly dimmer and smaller but stay sharp enough to read ahead.
    let neighbour = DulcetLyricsDimming.opacity(distance: 1, following: true)
    #expect(neighbour >= 0.4 && neighbour <= 0.5)
    #expect(DulcetLyricsDimming.scale(distance: 1, following: true, reduceMotion: false) < 1)
    #expect(DulcetLyricsDimming.blur(distance: 1, following: true, reduceMotion: false) == 0)
    // Further lines fall off but never vanish.
    #expect(DulcetLyricsDimming.opacity(distance: 5, following: true) >= 0.25)
    #expect(DulcetLyricsDimming.opacity(distance: 5, following: true) < neighbour)
    // Before the first timed line every row counts as upcoming, none as sung.
    #expect(DulcetLyricsDimming.distance(of: 0, cursor: .none) == 1)
    // Reduce Motion keeps every line at full size and unblurred.
    #expect(DulcetLyricsDimming.scale(distance: 1, following: true, reduceMotion: true) == 1)
    #expect(DulcetLyricsDimming.blur(distance: 3, following: true, reduceMotion: true) == 0)
    // While the person scrolls by hand every line reads plainly.
    #expect(DulcetLyricsDimming.opacity(distance: 3, following: false) == 0.7)
    #expect(DulcetLyricsDimming.scale(distance: 3, following: false, reduceMotion: false) == 1)
}
