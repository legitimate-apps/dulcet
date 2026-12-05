# Song Menus and Playlist Filling Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give every song the full applicable menu, make playlists fillable in place, add song/artist stations, and correct the related artist, artwork and row presentation.

**Architecture:** Apple song rows converge on `DulcetTrackMenuItems`. A seeded variant of the existing Listen Now reader supplies stations; a playlist-local sheet uses the existing search/window readers and playlist editor. Album artwork fallback remains in the core's batched seen-cache read.

**Tech Stack:** Kotlin Multiplatform, SQLDelight, Swift 6, SwiftUI, Swift Testing, XCTest/XCUITest, existing disposable OpenSubsonic fixtures.

## Global Constraints

- IDs remain opaque strings scoped by provider/account; no private server or production writes.
- Public committed content uses project-relative paths and the existing localization catalogs.
- iOS 17 / macOS 14 / tvOS 17 floors stay unchanged; no new dependencies.
- Search query and ranking code, Now Playing layout, and sibling-owned player transitions stay unchanged.
- Read-only playlists expose no editing action. Inapplicable offline and cross-account actions stay hidden.
- Use `anybuild -- xcodebuild ...` for Apple builds/tests and `-parallel-testing-enabled NO` for simulator tests. Read executed test counts from result bundles.
- Commit with the repository's per-command `legitimate-apps` identity. Push and open the PR, but do not merge or dispatch a release.

---

### Task 1: Seeded station reads through Listen Now

**Files:**
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/LibraryReader.kt`
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/ListenNow.kt`
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/LibraryWindow.kt`
- Modify: `core/src/appleMain/kotlin/com/legitimateapps/dulcet/core/AppleLibraryReaderFacade.kt`
- Modify: `core/src/commonTest/kotlin/com/legitimateapps/dulcet/core/ListenNowTest.kt`
- Modify: `core/src/appleTest/kotlin/com/legitimateapps/dulcet/core/AppleLibraryReaderFacadeTest.kt`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingModels.swift`
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/ListenNowTests.swift`

**Interfaces:**
- Consumes: existing `ListenNowTransport`, `listenNowSpec`, `AppleLibraryWindowRequest`, `DulcetLibraryQuery.request`.
- Produces: `LibraryQuery.ListenNow(shelf: ListenNowShelf, seedRawId: String? = null)` and `DulcetLibraryQuery.listenNowStation(DulcetProviderItemID)`. A seeded request is `kind == "listenNow"`, `listType == "artistStation"`, `rawID == seed.rawID`; its cache key includes the seed.

- [ ] **Step 1: Write failing seeded-read tests**

Add core cases that return distinct songs for song seed `song-seed` and artist seed `artist-seed`, then assert:

```kotlin
assertEquals("song-seed", requests.single { it.first == "getSimilarSongs2" }.second["id"])
assertEquals(listOf("song-neighbour"), songPubs.ids())
assertEquals("artist-seed", artistRequests.single { it.first == "getSimilarSongs2" }.second["id"])
```

Add unsupported cases for error 70, HTTP 404 and HTTP 501, each requiring a live empty publication and no failed playback output. Add a Swift request assertion:

```swift
let seed = DulcetProviderItemID(providerInstanceID: "server", rawID: "opaque/song")
let request = DulcetLibraryQuery.listenNowStation(seed).request
#expect(request.kind == "listenNow")
#expect(request.listType == "artistStation")
#expect(request.rawID == "opaque/song")
```

Add an Apple facade test proving `rawId` reaches `LibraryQuery.ListenNow.seedRawId` rather than being discarded.

- [ ] **Step 2: Run the tests to prove the old code fails**

Run:

```bash
./gradlew :core:jvmTest --tests 'com.legitimateapps.dulcet.core.ListenNowTest'
```

Expected: compilation fails because the seed case and behavior do not exist. Run the Swift test through `DulcetKit-Package`; expected failure is the missing `listenNowStation` case.

- [ ] **Step 3: Implement the seeded query and reader path**

Carry `seedRawId` through the core query and Apple facade. Build seeded parameters with `"id" to seedRawId`, and include the seed in `listenNowSpec`'s `listKey`. Keep unseeded Home requests byte-for-byte compatible.

Refactor the similar-song request into a helper that accepts an opaque seed:

```kotlin
private suspend fun similar(size: String, seedRawId: String): SentResponse = try {
    reader.sendChecked("getSimilarSongs2", mapOf("id" to seedRawId, "count" to size))
} catch (failure: LibraryRequestFailure) {
    if (!failure.indicatesAbsentSimilarSongs()) throw failure
    reader.sendChecked("ping")
}
```

Use the existing error 70 / HTTP 404 / HTTP 501 classification, including the existing `ReaderSendRefused` exclusion. The existing unseeded path first chooses its recent-album representative and then calls this helper. Normalize the result through the existing `dulcetHome` payload and `listenNowSpec` parser.

- [ ] **Step 4: Run focused and facade tests**

Run:

```bash
./gradlew :core:jvmTest --tests 'com.legitimateapps.dulcet.core.ListenNowTest'
./gradlew :core:macosArm64Test --tests 'com.legitimateapps.dulcet.core.AppleLibraryReaderFacadeTest'
```

Expected: both commands pass with nonzero executed test counts read from their XML results.

- [ ] **Step 5: Commit the station reader**

```bash
git add core apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingModels.swift apple/DulcetKit/Tests/DulcetKitTests/ListenNowTests.swift
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Read stations seeded by a song or artist"
```

### Task 2: One full song menu and station playback

**Files:**
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryViews.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingViews.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetSearchView.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetNowPlayingView.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetStrings.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/Resources/en.lproj/Localizable.strings`
- Create: `apple/DulcetKit/Sources/DulcetKit/DulcetStationMenuItem.swift`
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/LibraryReaderTests.swift`
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/ListenNowTests.swift`

**Interfaces:**
- Consumes: `DulcetLibraryQuery.listenNowStation`, `DulcetLibrarySession.resolveTracks`, `DulcetPresentationStore.playReaderTracks`, and `DulcetPlaylistEditor` already used by shared menus.
- Produces: `DulcetCreateStationMenuItem(seed: DulcetProviderItemID, title: String)`; the shared song builder includes Add to Playlist, Rating and this station action whenever each is applicable.

- [ ] **Step 1: Write failing menu and playback tests**

Add a Swift test that opens the station query through `RecordingReader`, publishes known songs, invokes the playback action and asserts the recorded queue intent:

```swift
#expect(reader.windows.last?.query == .listenNowStation(seed))
#expect(source.queues.last?.tracks.map(\.id.rawID) == ["neighbour-1", "neighbour-2"])
#expect(source.queues.last?.sourceDisplayName == "Seed Song Station")
#expect(source.queues.last?.startIndex == 0)
```

Add an empty-publication case proving no play intent is produced. Add UI-test declarations for every required song surface; their shared assertion is:

```swift
XCTAssertTrue(app.buttons["dulcet.track.addToPlaylist"].waitForExistence(timeout: 5))
XCTAssertTrue(app.buttons["Rating"].exists)
XCTAssertTrue(app.buttons["Create Station"].exists)
```

The UI test must drive Search, Library > Songs, a playlist row, Up Next and Now Playing separately; a source-only assertion is not a substitute.

- [ ] **Step 2: Run the focused tests to capture the old failure**

Run the Swift tests through `DulcetKit-Package`. Expected: station playback and menu assertions fail before implementation.

- [ ] **Step 3: Unify song actions**

Replace the track branch of `DulcetSearchResultMenuItems` with `DulcetTrackMenuItems`, passing `result.playableTrack`, `onActivate`, `.searchResult(track)`, `readerRow?.rating`, and a download closure only when downloads and connectivity allow it. Leave album/artist search cases unchanged. Carry an explicit unavailable-offline flag into the shared queue item if needed so offline search does not regain Play Next or Add to Queue.

Keep `DulcetTrackMenuItems` as the single builder used by ordinary rows, context menus and `DulcetPlayerQueueRow`. Do not duplicate its actions in those call sites.

- [ ] **Step 4: Implement station preparation and playback**

In `DulcetCreateStationMenuItem`, resolve `.listenNowStation(seed)` when the menu item's content appears and when activated. Hold only the current generation's result. A live empty result in the current account hides the command without playing; offline and failed reads do not revoke it. On activation:

```swift
store.playReaderTracks(
    tracks,
    sourceKind: sourceKind,
    sourceID: sourceID,
    sourceName: DulcetStrings.stationName(title)
)
```

Use `.artist` plus the artist ID for an artist seed and `.library` with no ID for a song seed. Keep the menu hidden while loading, empty, offline-unavailable or after account change. Add the item to the shared song builder, artist page More menus and Now Playing More without moving Now Playing controls.

Add localized `Create Station` and `%@ Station` strings and stable identifiers `dulcet.track.createStation` / `dulcet.artist.createStation`.

- [ ] **Step 5: Run Swift tests and the real menu proof**

Run the Swift suite through `anybuild -- xcodebuild` and then the focused iPhone UI proof against the disposable fixture. Expected: all new Swift cases pass; each song menu exposes the same applicable commands; station activation starts the returned songs and Up Next shows that order.

- [ ] **Step 6: Commit shared menus and stations**

```bash
git add apple/DulcetKit
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Give every song the full menu and station action"
```

### Task 3: Fill a playlist from its own page

**Files:**
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetPlaylistViews.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetPlaylistEditing.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingViews.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetStrings.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/Resources/en.lproj/Localizable.strings`
- Create: `apple/DulcetKit/Sources/DulcetKit/DulcetPlaylistSongPicker.swift`
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/PlaylistsAndLyricsTests.swift`

**Interfaces:**
- Consumes: `DulcetReaderSearchModel`, `.songs` windows, `DulcetTrackRow`, `DulcetPlaylistEditor.perform`, and the resolved playlist ID already maintained by `DulcetPlaylistPage`.
- Produces: `DulcetPlaylistSongPicker(playlistID: DulcetProviderItemID, onAdded: () -> Void)` and `DulcetReaderEmptyState(..., action: DulcetStateAction?)`.

- [ ] **Step 1: Write failing editor and empty-state tests**

Use `RecordingPlaylists` to require the picker's append helper to record:

```swift
.append(playlistID: "playlist-1", songs: ["song-1", "song-2"])
```

Add empty-state construction tests requiring an Add Songs action for an editable loaded playlist and no action for a read-only, loading or unavailable one. The UI proof will verify the actual visible controls and server readback.

- [ ] **Step 2: Run those tests to prove the old failure**

Run the playlist Swift tests. Expected: the direct-append helper and actionable empty state do not exist.

- [ ] **Step 3: Implement the picker and entry points**

Add an `action` field with a default nil to `DulcetReaderEmptyState`, and pass it to `DulcetStateMessage` in both list-body variants. Keep current callers unchanged.

In the picker, expose segmented Search and Library choices. Search binds a local query to `DulcetReaderSearchModel`; Library opens `.songs`. Filter search rows to current-account songs. Reuse the shared song row and reader loading/empty/paging components. Activating a song calls the editor's append operation for the resolved playlist and dismisses once, with no direct playback and no destination-playlist chooser.

On `DulcetPlaylistPageContent`, present the picker only when the header is editable and an editor exists. Offer Add Songs as the empty state's one prominent action, from More, and beside Done in Edit. Localize Add Songs, Search, Library and Done through existing string facilities.

- [ ] **Step 4: Verify filling through the real page**

Run the Swift playlist tests, then create a uniquely named empty playlist on the disposable fixture. From its own Add Songs, search for one known song and add it; open Library in the picker and add another. Require the optimistic page rows and read the fixture playlist back with both IDs in order. Capture the before/after page and Edit's Add Songs control.

- [ ] **Step 5: Commit playlist filling**

```bash
git add apple/DulcetKit
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Let an empty playlist add its own songs"
```

### Task 4: Correct counts, Most Played art and playlist durations

**Files:**
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryDepth.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingViews.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetPlaylistViews.swift`
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/LibraryReaderTests.swift`
- Modify: `core/src/commonMain/sqldelight/com/legitimateapps/dulcet/database/SeenCache.sq`
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/SeenCacheStore.kt`
- Modify: `core/src/commonTest/kotlin/com/legitimateapps/dulcet/core/SeenCacheStoreTest.kt`

**Interfaces:**
- Consumes: artist `header.albumCount`, all discography items, cached track `album_raw_id` / `artwork_key`, and the existing `showingDuration` row modifier.
- Produces: `DulcetArtistDiscography.releaseCountLabel(_:publishedCount:)` and one batched album-art fallback read for list rows.

- [ ] **Step 1: Add failing regression cases**

Change the artist test's expected values to total releases, including a published-count control:

```swift
#expect(DulcetArtistDiscography.releaseCountLabel([album] + otherReleases, publishedCount: nil) == "4 releases")
#expect(DulcetArtistDiscography.releaseCountLabel([album], publishedCount: 8) == "8 releases")
#expect(DulcetArtistDiscography.releaseCountLabel([], publishedCount: 0) == nil)
```

Add a cache test with an art-less album and a present cached track carrying `track-cover`. Require that list row to expose `track-cover`; require an album's explicit `album-cover` to win, a gone or other-account track not to contribute, and unrelated album rows to remain unchanged.

- [ ] **Step 2: Run to prove the current failures**

Run the Swift artist test and:

```bash
./gradlew :core:jvmTest --tests 'com.legitimateapps.dulcet.core.SeenCacheStoreTest'
```

Expected: the new release-count and artwork-fallback assertions fail on the old implementation.

- [ ] **Step 3: Implement the three corrections**

Use `publishedCount ?? albums.count` with `artistReleaseCount`, preserving nil for zero. Update every artist-header call without changing discography grouping.

Add one SQL query for the window's album IDs that selects a deterministic cached track cover only where the album has none and the track is present in the same account. Use the fallback while mapping `selectListAlbumRows`; do not issue one query per album and do not overwrite explicit art.

Pass `showsDuration: false` for playlist rows on iOS. Keep duration in `rowAccessibilityValue` and leave macOS/tvOS presentation unchanged.

- [ ] **Step 4: Run focused and adjacent tests**

Run the core cache suite, Swift reader suite, and existing iPhone album/queue row checks. Expected: new cases pass and existing duration accessibility assertions remain green.

- [ ] **Step 5: Commit the presentation fixes**

```bash
git add core apple/DulcetKit
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Align artist counts and song shelf presentation"
```

### Task 5: End-to-end evidence and release gates

**Files:**
- Modify: `apple/DulcetiOSUITests/DulcetiOSUITests.swift` or a focused existing target source if the proof is clearer as its own class.
- Modify: `FEATURES.yml` only if the changed user-facing claims need their evidence references updated.
- Modify: `docs/superpowers/specs/2026-08-18-dulcet-design.md` to replace the obsolete similar/radio deferral with the implemented station behavior and record the contract change under §28.
- External evidence: the round's assigned `r13-songmenus-evidence` directory, never the repository.

- [ ] **Step 1: Complete the focused iPhone proof**

Use unique playlist names and disposable-fixture IDs. Assert real server readback after playlist additions. For both station seeds, require the mini player's current track and Up Next's returned order. Include a negative control proving a read-only playlist has no Add Songs and an unsupported similar-song response does not expose a failing station command.

- [ ] **Step 2: Capture the required user views**

Capture shrunk JPEGs for Search, Library > Songs, playlist-row and Up Next menus with Add to Playlist; an empty playlist filled through its own Add Songs; song and artist station queues; matching artist counts; and Most Played with art. Repeat the applicable screens in light and dark, and capture the empty playlist at XXXL. Keep full captures outside the repository and view only compressed copies.

- [ ] **Step 3: Run all changed-area regression checks**

Run the focused core and Swift suites, existing playlist/rating/row UI checks, `python3 tools/verify_design_tokens.py`, `python3 tools/parity_gate.py`, the XCUITest source type-check, and the project generation verifier if project metadata changed. Record actual executed counts from XML or xcresult, not build success text.

- [ ] **Step 4: Review and correct the deliverable**

Inspect `git diff` for accidental player/search-layout edits, private paths, stale comments, generated-file drift and test artifacts. Review compressed screenshots as whole screens. Fix blockers and rerun the affected checks; leave unrelated existing failures explicitly reported.

- [ ] **Step 5: Push, open the PR and watch required checks**

Rebase on current `origin/main` before pushing. Open as `legitimate-apps` with the observed behavior, evidence paths and exact test counts. Require `core-ci`, `parity-gate` and `apple-ci` / `apple-platform` to be green on the PR head. Do not merge or dispatch `release.yml`.

- [ ] **Step 6: Finish the external state report**

Record PR URL and head SHA, changed behavior with file:line references, simulator observations and screenshot paths, executed test counts, CI URLs and anything left alone. Mark unobserved claims ASSUMED.
