# Artist Release Sections Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the Apple artist page lead with a four-song Top Songs preview and a useful, newest-first, library-addable discography.

**Architecture:** The existing reader continues to supply 20 Top Songs, release metadata, and deterministic discography order. Core adds a song-count fallback only when `releaseTypes` is absent; shared SwiftUI adds a native See All route, artist-context subtitles, and the existing tile membership action.

**Tech Stack:** Kotlin Multiplatform, SwiftUI, Swift Testing, XCUITest, Gradle, GitHub Actions.

## Global Constraints

- Preserve iOS/tvOS 17 and macOS 14 deployment floors and existing native controls.
- Add no dependency, endpoint, schema, server write, or new file under an Xcode target.
- Keep tvOS's ten-row Top Songs focus behavior unchanged.
- Use existing design tokens, shared rows/tiles, US English, and Add to Library membership semantics.
- Verify against local disposable fixtures only. Never dispatch `release.yml` and never merge the PR.
- Commit with the repository's per-command `legitimate-apps` identity.

---

### Task 1: Core release grouping fallback

**Files:**
- Modify: `core/src/commonTest/kotlin/com/legitimateapps/dulcet/core/LibraryDepthTest.kt`
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/LibraryDepth.kt:93-101`
- Modify: `core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/LibraryWindow.kt:1670-1689`

**Interfaces:**
- Consumes: `CacheAlbumRecord.releaseTypes`, `CacheAlbumRecord.songCount`, `CachedAlbum.toItem`.
- Produces: `discographyGroup(types: List<String>, songCount: Int? = null): String` with values `albums`, `epsSingles`, `compilations`, `appearsOn`.

- [ ] **Step 1: Write the failing grouping test**

Add a test that drives the real cache-to-item bridge with hand-derived boundaries:

```kotlin
@Test fun untypedDiscographyUsesSongCountFallbackWithoutOverridingServerTypes() = withSeenCache { store, _ ->
    val cache = store.bind(binding)
    val records = listOf(
        CacheAlbumRecord("single", "Single", songCount = 1),
        CacheAlbumRecord("ep", "EP", songCount = 6),
        CacheAlbumRecord("album", "Album", songCount = 7),
        CacheAlbumRecord("empty", "Empty", songCount = 0),
        CacheAlbumRecord("unknown", "Unknown"),
        CacheAlbumRecord("typed", "Typed", songCount = 1, releaseTypes = listOf("album")),
        CacheAlbumRecord("live", "Live", songCount = 1, releaseTypes = listOf("live")),
        CacheAlbumRecord("typed-ep", "Typed EP", songCount = 12, releaseTypes = listOf("ep")),
        CacheAlbumRecord("compilation", "Compilation", songCount = 1, releaseTypes = listOf("compilation")),
    )
    cache.writeEntities(stamp(cache), CacheEntitySource.ListPage, CacheEntities(albums = records))
    val groups = records.map { cache.album(it.rawId)!!.toItem(null).discographyGroup }
    assertEquals(
        listOf("epsSingles", "epsSingles", "albums", "albums", "albums", "albums", "albums", "epsSingles", "compilations"),
        groups,
    )
}
```

- [ ] **Step 2: Run the test and watch it fail**

Run: `./gradlew :core:jvmTest --tests 'com.legitimateapps.dulcet.core.LibraryDepthTest'`
Expected: the new assertion fails because untyped one- and six-song releases currently map to `albums`; the pre-existing 20 tests remain green.

- [ ] **Step 3: Implement the minimal classifier and bridge**

```kotlin
internal fun discographyGroup(types: List<String>, songCount: Int? = null): String {
    val normalized = types.map { it.lowercase().replace("-", "").replace(" ", "") }
    return when {
        normalized.any { it in setOf("appearson", "appears_on") } -> "appearsOn"
        "compilation" in normalized -> "compilations"
        normalized.any { it in setOf("ep", "single") } -> "epsSingles"
        normalized.isNotEmpty() -> "albums"
        songCount in 1..6 -> "epsSingles"
        else -> "albums"
    }
}
```

Change the reader bridge to `discographyGroup(record.releaseTypes, record.songCount)`. Other callers use the default unknown count and remain Albums.

- [ ] **Step 4: Re-run and inspect JUnit**

Run the same command. Expected: 21 tests, zero failures/errors/skips in `TEST-com.legitimateapps.dulcet.core.LibraryDepthTest.xml`.

- [ ] **Step 5: Commit**

`git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Group untyped short releases as singles and EPs"`

---

### Task 2: Apple regression tests before presentation code

**Files:**
- Modify: `apple/DulcetKit/Tests/DulcetKitTests/LibraryReaderTests.swift`
- Modify: `apple/DulcetMyLibraryUITestSupport/DulcetMyLibraryUITests.swift:1123-1200`

**Interfaces:**
- Consumes: existing `window`, `item`, `rest`, `revealPhoneAlbumTile`, `awaitServerMembership`, and `fixtureAlbum` test helpers.
- Produces: tests for `DulcetArtistTopSongs.previewItems`, `showsSeeAll`, `displayItems`, and `dulcetTrackSubtitle`.

- [ ] **Step 1: Add Swift preview and subtitle tests**

```swift
@Test func artistTopSongsLimitAndSeeAllMatchPlatform() {
    let songs = (0..<25).map { item("track", "song-\($0)") }
#if os(tvOS)
    #expect(DulcetArtistTopSongs.displayItems(songs).count == 10)
    #expect(!DulcetArtistTopSongs.showsSeeAll(songs))
#else
    #expect(DulcetArtistTopSongs.previewItems(songs).map(\.id.rawID) == ["song-0", "song-1", "song-2", "song-3"])
    #expect(DulcetArtistTopSongs.displayItems(songs).count == 20)
    #expect(DulcetArtistTopSongs.showsSeeAll(songs))
    #expect(!DulcetArtistTopSongs.showsSeeAll(Array(songs.prefix(4))))
#endif
}

@Test func artistContextSubtitleDropsOnlyTheArtistPrefix() {
    #expect(dulcetTrackSubtitle(artists: ["Pavement"], album: "Crooked Rain, Crooked Rain", showsArtist: false) == "Crooked Rain, Crooked Rain")
    #expect(dulcetTrackSubtitle(artists: ["Pavement"], album: "Crooked Rain, Crooked Rain", showsArtist: true) == "Pavement · Crooked Rain, Crooked Rain")
    #expect(dulcetTrackSubtitle(artists: ["A", "B"], album: "Album", showsArtist: true) == "A and B · Album")
}
```

- [ ] **Step 2: Extend the existing native artist proof**

Before launch, remove `Threshold Boundary` from My Library with `defer` cleanup and scrobble ten disposable `Dulcet Fixtures` songs through `search3`/`scrobble`. Read `getTopSongs` with `count=20`, require 20 songs and a unique final title, then use that response—not a lazy cell count—as the full-page oracle. After opening the credited artist, require:

```swift
XCTAssertEqual(app.buttons.matching(identifier: "dulcet.reader.track").count, 4)
let seeAll = app.buttons["dulcet.artist.topSongs.seeAll"].firstMatch
XCTAssertTrue(seeAll.waitForExistence(timeout: 20))
activate(seeAll)
let finalTopSong = app.buttons.matching(NSPredicate(format: "identifier == %@ AND label BEGINSWITH %@",
    "dulcet.reader.track", finalTopSongTitle)).firstMatch
try reveal(finalTopSong)
XCTAssertTrue(finalTopSong.exists && finalTopSong.isHittable)
XCTAssertFalse(app.buttons["dulcet.library.loadMore"].exists)
app.navigationBars.buttons.firstMatch.tap()
let album = try fixtureAlbum()
let add = app.buttons["dulcet.membership.quick.album.\(album.id)"].firstMatch
revealPhoneAlbumTile(add)
XCTAssertTrue(add.waitForExistence(timeout: 20) && add.isHittable)
activate(add)
awaitLabel(add, "Remove from Library, " + album.title)
try awaitServerMembership(album.id, added: true)
```

- [ ] **Step 3: Watch the Swift tests fail and type-check the native test**

Run: `CLANG_MODULE_CACHE_PATH=/tmp/r10-artist-swift-mc swift test --package-path apple/DulcetKit --no-parallel --filter 'artistTopSongsLimitAndSeeAllMatchPlatform|artistContextSubtitleDropsOnlyTheArtistPrefix'`
Expected: compilation fails because the two Top Songs helpers and subtitle helper do not exist.

Run: `CLANG_MODULE_CACHE_PATH=/tmp/r10-artist-mc tools/typecheck-xcuitest-sources --self-test`
Expected: all five covered directories type-check.

- [ ] **Step 4: Commit the tests**

`git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Pin compact artist songs and release behavior"`

- [ ] **Step 5: Push the tests and observe the native red proof**

Push the branch, then run:

```sh
ghx workflow run apple-ci.yml --ref feat/artist-release-sections -f conformance_only=true
```

Record the run ID and require its head SHA to equal the pushed SHA. Expected: `testIPhoneLibrarySortShuffleAndArtistDepth` fails at the four-row/See All assertions on the unmodified Apple presentation. Do not treat infrastructure or a zero-test run as the expected red.

---

### Task 3: Shared Apple artist presentation

**Files:**
- Modify: `apple/DulcetKit/Sources/DulcetKit/PresentationStore.swift:125-142`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryDepth.swift:541-666`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryReadingViews.swift:1127-1279,2251-2273`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryViews.swift:798-924,1280-1384`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetLibraryDepthStrings.swift`
- Modify: `apple/DulcetKit/Sources/DulcetKit/Resources/en.lproj/Localizable.strings`

**Interfaces:**
- Consumes: `.artistTopSongs(rawID:)`, `DulcetShelfHeader`, `DulcetReaderListRows`, `DulcetMyLibraryButton`.
- Produces: `.artistTopSongs(DulcetProviderItemID)` reader route; four-row preview; 20-row full page; `showsArtist` row option defaulting to true; artist tiles with `showsLibraryQuickAction: true`.

- [ ] **Step 1: Implement preview helpers and native See All route**

Use `previewLimit = 4` and `displayLimit = 20`; implement the tested prefix/threshold helpers. Replace the plain preview heading with `DulcetShelfHeader(identifier: "dulcet.artist.topSongs.seeAll")` only when more than four songs exist. Push `.artistTopSongs(id)` and dispatch that route to a shared page using `.artistTopSongs(rawID: id.rawID)`, `displayItems`, and the same whole-window playback source.

```swift
static let previewLimit = 4
static let displayLimit = 20
nonisolated static func previewItems(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
    Array(items.prefix(previewLimit))
}
nonisolated static func displayItems(_ items: [DulcetReaderItem]) -> [DulcetReaderItem] {
    Array(items.prefix(displayLimit))
}
nonisolated static func showsSeeAll(_ items: [DulcetReaderItem]) -> Bool {
    items.count > previewLimit
}
```

The route cases are explicit on every Apple platform, but only non-tvOS artist sections offer the button:

```swift
case artistTopSongs(DulcetProviderItemID)
case let .artistTopSongs(id): DulcetArtistTopSongsPage(id: id)
```

The full page uses `DulcetReaderListRows` on iOS and `DulcetReaderListBody` on macOS, each with `displayLimit: DulcetArtistTopSongs.displayLimit`.

- [ ] **Step 2: Implement the subtitle option everywhere the row speaks**

Add the tested helper:

```swift
func dulcetTrackSubtitle(artists: [String], album: String, showsArtist: Bool) -> String {
    guard showsArtist else { return album }
    return DulcetStrings.trackSubtitle(artists: DulcetStrings.artistNames(artists), album: album)
}
```

Default `showsArtist` to true on both row types. Artist Top Songs passes false. Apply it to the normal and unplayable subtitles and accessibility label; do not alter track credits used by playback or menus.

- [ ] **Step 3: Add tile membership and section copy**

Pass `showsLibraryQuickAction: true` from `DulcetArtistDiscography.albumTile`. Rename the Apple label to `Singles & EPs`; update the untyped-release explanatory string to state the song-count fallback. Do not change membership files or Android labels.

- [ ] **Step 4: Run focused Swift tests and design checks**

Run all Task 2 Swift filters plus the existing `cappedTopSongsNeverOffersLoadMoreOverAnOpenEnd`, `artistTopSongsShowsOnlyWithASong`, and `artistHeaderCountsOnlyTheAlbumsGroupAndOmitsZero`. Expected: all pass. Run `python3 tools/verify_design_tokens.py` and the XCUITest type-check with isolated clang caches.

- [ ] **Step 5: Commit**

`git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Compact artist songs and surface release sections"`

---

### Task 4: Contract documentation and complete local verification

**Files:**
- Modify: `docs/superpowers/specs/2026-08-18-dulcet-design.md:8111,9791-9797`
- Modify: `docs/evidence/library-depth.md:133-146`
- Modify: `docs/superpowers/specs/2026-11-29-artist-release-sections-design.md`

- [ ] **Step 1: Update the superseded contract**

Record the four-song preview/native See All route, artist-context subtitle, tile membership action, unchanged four-group vocabulary, and the exact 1–6/7+/zero/unknown fallback in a dated §28 entry. Replace the older statement that every untyped release remains Albums.

- [ ] **Step 2: Run the full native package and core controls**

Run `swift test --package-path apple/DulcetKit --no-parallel` with a fresh clang cache and the required build lease. Read the executed test count. Re-run all 21 `LibraryDepthTest` cases with `--rerun-tasks`, design tokens, XCUITest self-test/type-check, and `git diff --check`.

- [ ] **Step 3: Commit**

`git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Record the compact artist page contract"`

---

### Task 5: Native evidence, design review, and PR

**Files:**
- Evidence outside the repository: round-10 state and compressed JPEG captures.

**Interfaces:**
- Consumes: pushed final head, `apple-ci.yml`, `apple-design-tour.yml`, `design-look`.
- Produces: green required checks, green native artist proof, before/after JPEGs, PR URL and head SHA.

- [ ] **Step 1: Push and run the final native artist proof**

Run `apple-ci.yml` with `conformance_only=true` on the final head. Require `testIPhoneLibrarySortShuffleAndArtistDepth` to execute once and pass, including four preview rows, the 20-song oracle's reachable final row, quick Add, and server membership read-back. Also require the existing tvOS artist controls to remain green.

- [ ] **Step 2: Capture paired iPhone, iPad, and Mac screenshots**

```sh
ghx workflow run apple-design-tour.yml --ref feat/artist-release-sections \
  -f device=mobile-mac -f phase=foundation -f batch_iphone=true \
  -f baseline_ref=6035a5beeb42e79915c533bc558e5d2baa8110b2 \
  -f paired_variants='iphone-batch ipad-light-landscape mac' \
  -f general_screens='artist artist-discography' -f include_personal_fixture=false
```

Require the run head to equal the final PR head and both before/after statuses to be zero. Download artifacts and retain compressed JPEGs at 800 px, quality 50. Inspect default and Accessibility XXXL iPhone frames plus iPad and Mac artist frames.

- [ ] **Step 3: Obtain the independent design review**

Run `design-look` on the compressed before/after artist captures with the design conventions and changed Swift files. Fix every BROKEN finding and re-capture; record any TASTE deferral explicitly.

- [ ] **Step 4: Open the PR and require green checks**

Open with `ghx pr create` as `legitimate-apps`. Require `core-ci`, `parity-gate`, and `apple-ci`/`apple-platform` green on the exact head. Do not merge or dispatch `release.yml`.

- [ ] **Step 5: Finish the state file**

Record changed `file:line` locations, screenshot paths, all observed test counts, native proof and CI run URLs, PR URL and head, design-review result, and anything left alone.
