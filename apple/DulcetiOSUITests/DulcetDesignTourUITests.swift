import CryptoKit
import UIKit
import ObjectiveC
import XCTest

/// A screenshot tour of the app's key screens against a live disposable server, for design review.
///
/// This instrument asserts that each screen was reached and checks the playlist's action-row
/// geometry, single title at rest and action margins. A shot is never of a spinner or an error
/// in place of the screen it is named after. `tools/design-tour-apple`
/// runs it and exports the attachments; it returns at once unless `DULCET_DESIGN_TOUR=1`, so no ordinary
/// run of this target photographs anything.
///
/// Each shot is an attachment named `<nn>-<screen>`. A screen that could not be reached is still
/// photographed, as `<nn>-<screen>-UNREACHED`, and recorded as a failure, and the tour continues:
/// one broken screen must not cost the reviewer every later one.
final class DulcetDesignTourUITests: PlayerHittabilityTestCase {
    private struct TourServer {
        let url: String
        let username: String
        let password: String
    }

    private static let playlistName = "Design Tour Mix"
    private var shotNumber = 0
    private var connectionWordsOutageControl: String?

    override func tearDown() {
        if let control = connectionWordsOutageControl {
            connectionWordsOutageControl = nil
            _ = setTourOutage(control, enabled: false)
        }
        super.tearDown()
    }

    @MainActor
    func testOfflineMusicSettingsPersistAcrossRelaunch() throws {
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_OFFLINE_PROOF"] == "1" else { throw XCTSkip("Requires the disposable offline-library fixture") }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        if let expected = environment["DULCET_OFFLINE_IDIOM"] {
            XCTAssertEqual(UIDevice.current.userInterfaceIdiom == .pad ? "ipados" : "iphone", expected)
        }
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact))
        let automatic = app.switches["dulcet.offline.automaticDownloads"].firstMatch
        let storageLink = app.buttons["dulcet.account.downloadsStorage"].firstMatch
        XCTAssertTrue(storageLink.waitForExistence(timeout: 10)); storageLink.tap()
        let settingsForm = app.descendants(matching: .any)["dulcet.settings.downloadsStorage"].firstMatch
        XCTAssertTrue(settingsForm.waitForExistence(timeout: 20), app.debugDescription)
        // Form rows are lazy: on iPhone this setting does not exist in accessibility
        // until its owning Form has scrolled it into the viewport.
        XCTAssertTrue(scrollIntoView(automatic, in: app, verticalMargin: 16, scrollContainer: settingsForm))
        XCTAssertTrue(automatic.waitForExistence(timeout: 20), app.debugDescription)
        // SwiftUI exposes a row-sized switch wrapper and its native thumb. The wrapper's
        // centre lies in the label's empty space on iPad; actuate the actual UISwitch.
        let automaticControl = automatic.switches.firstMatch
        XCTAssertTrue(automaticControl.exists, automatic.debugDescription)
        XCTAssertTrue(automaticControl.isHittable, automatic.debugDescription)
        print("DULCET OFFLINE NATIVE before outer=\(String(describing: automatic.value)) child=\(String(describing: automaticControl.value)) frame=\(automaticControl.frame) app=\(app.state.rawValue)")
        if automatic.value as? String == "1" { automaticControl.tap() }
        _ = waitFor(timeout: 5) { automatic.value as? String == "0" }
        print("DULCET OFFLINE NATIVE after outer=\(String(describing: automatic.value)) child=\(String(describing: automaticControl.value)) frame=\(automaticControl.frame) app=\(app.state.rawValue)")
        XCTAssertEqual(automatic.value as? String, "0")
        shoot("offline-settings-automatic-off", app)
        app.terminate()
        app.launchArguments = []
        launchInInteractionScope(app)
        XCTAssertTrue(openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact))
        XCTAssertTrue(storageLink.waitForExistence(timeout: 10)); storageLink.tap()
        XCTAssertTrue(settingsForm.waitForExistence(timeout: 20))
        XCTAssertTrue(scrollIntoView(automatic, in: app, verticalMargin: 16, scrollContainer: settingsForm))
        XCTAssertTrue(automatic.waitForExistence(timeout: 20))
        XCTAssertEqual(automatic.value as? String, "0", "The account setting must survive relaunch")
        XCTAssertTrue(automaticControl.isHittable, automatic.debugDescription)
        automaticControl.tap()
        _ = waitFor(timeout: 5) { automatic.value as? String == "1" }
        XCTAssertEqual(automatic.value as? String, "1")
        let clear = app.buttons["dulcet.offline.clearCache"].firstMatch
        XCTAssertTrue(scrollIntoView(clear, in: app, verticalMargin: 16, scrollContainer: settingsForm))
        XCTAssertTrue(clear.waitForExistence(timeout: 10))
        // An empty cache has nothing to clear, and the action says so by being disabled.
        if clear.isEnabled {
            clear.tap()
            let confirmation = app.buttons.matching(NSPredicate(format: "label == %@ AND identifier != %@", "Clear Streaming Cache", "dulcet.offline.clearCache")).firstMatch
            XCTAssertTrue(confirmation.waitForExistence(timeout: 10))
            confirmation.tap()
            XCTAssertFalse(app.alerts.firstMatch.exists)
        }
        shoot("offline-settings-controls", app)
        print("OFFLINE-SETTINGS idiom=\(UIDevice.current.userInterfaceIdiom == .pad ? "ipados" : "iphone") automatic=off-relaunch-on clear=invoked")
    }

    /// An artist's picture saved before the server had a photo is replaced on the next visit, with no
    /// reinstall. Phase `standin`: connect to a disposable Dulcet Server with no artist-image source and
    /// photograph the artist page (the hero is the album cover stand-in) and Discover. Phase `photo`, run
    /// after the same server restarts with a stub Lidarr that has the photos: relaunch with the saved
    /// account and cache and photograph both again. Skipped unless `DULCET_ARTIST_ART_PROOF` names a phase.
    @MainActor
    func testArtistPhotoReplacesASavedStandIn() throws {
        let environment = ProcessInfo.processInfo.environment
        guard let phase = environment["DULCET_ARTIST_ART_PROOF"] else {
            throw XCTSkip("Requires the disposable artist-photo fixture")
        }
        let artist = environment["DULCET_ARTIST_ART_ARTIST"] ?? "Velvet Harbor"
        let app = XCUIApplication()
        if phase == "standin" {
            let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
            let host = URLComponents(string: url)?.host ?? ""
            XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
            app.launchArguments += ["-dulcet-debug-connect-account",
                "-dulcet-debug-account-server-url", url,
                "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
                "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        }
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        if phase == "standin" { XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription) }
        XCTAssertTrue(openArtist(artist, in: app, compact: compact), app.debugDescription)
        _ = settle(app, seconds: 4)
        shoot("artist-art-\(phase)-hero", app)
        XCTAssertTrue(openDestination("Discover", sidebar: "dulcet.sidebar.discover", in: app, compact: compact),
            app.debugDescription)
        _ = settle(app, seconds: 6)
        shoot("artist-art-\(phase)-discover", app)
        if environment["DULCET_ARTIST_ART_RAIL"] == "1" {
            // The artists further along the rail were never on screen: they show a photo only when it was saved.
            let start = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.85, dy: 0.42))
            let end = app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.05, dy: 0.42))
            for _ in 0..<2 { start.press(forDuration: 0.1, thenDragTo: end) }
            _ = settle(app, seconds: 2)
            shoot("artist-art-\(phase)-discover-rail", app)
        }
        print("ARTIST-ART phase=\(phase) artist=\(artist)")
    }

    /// Play plays in order and turns Shuffle off; Shuffle shuffles and turns it on; a Play button whose
    /// context is the one playing shows Pause and pauses. Drives the real pages against a disposable server
    /// that has a playlist "Road Mix" and the albums "First Light" and "Tide Lines". Skipped unless
    /// `DULCET_PLAY_PROOF` names a shot prefix.
    @MainActor
    func testPlayShuffleAndPauseFollowTheContextPlaying() throws {
        let environment = ProcessInfo.processInfo.environment
        guard let phase = environment["DULCET_PLAY_PROOF"] else { throw XCTSkip("Requires the disposable play-intent fixture") }
        continueAfterFailure = true
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        let bar = app.buttons["dulcet.mini-player.open"].firstMatch
        let barToggle = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        func check(_ ok: Bool, _ what: String) {
            print("DULCET PLAY PROOF \(ok ? "pass" : "FAIL") \(what)")
            XCTAssertTrue(ok, what)
        }
        /// Opens Now Playing, reads the Shuffle control's value, shoots it and closes the player.
        func shuffleValueInPlayer(_ screen: String) -> String? {
            guard bar.waitForExistence(timeout: 20) else { return nil }
            bar.tap()
            guard app.staticTexts["dulcet.now-playing.title"].firstMatch.waitForExistence(timeout: 10) else { return nil }
            _ = self.settle(app, seconds: 1.5)
            let control = app.buttons.matching(NSPredicate(format: "label == 'Shuffle' AND (value == 'On' OR value == 'Off')")).firstMatch
            let value = control.waitForExistence(timeout: 5) ? control.value as? String : nil
            self.shoot("\(phase)-\(screen)-player", app)
            self.closePlayer(in: app)
            _ = self.settle(app, seconds: 0.8)
            return value
        }
        func playing() -> Bool { self.waitFor(timeout: 15) { barToggle.exists && barToggle.label == "Pause" } }
        func paused() -> Bool { self.waitFor(timeout: 15) { barToggle.exists && barToggle.label == "Play" } }

        // 1. Shuffle a playlist: Shuffle is on. Then Play an album: in order, Shuffle off.
        XCTAssertTrue(openPlaylist("Road Mix", in: app, compact: compact), app.debugDescription)
        app.buttons["dulcet.playlist.shuffle"].firstMatch.tap()
        check(playing(), "playlist Shuffle starts playback")
        check(shuffleValueInPlayer("1-playlist-shuffled") == "On", "Shuffle is On after the playlist's Shuffle")
        XCTAssertTrue(openAlbum("First Light", in: app, compact: compact), app.debugDescription)
        let albumPlay = app.buttons["dulcet.album.play"].firstMatch
        XCTAssertTrue(albumPlay.waitForExistence(timeout: 10))
        check(albumPlay.label == "Play", "the album's Play reads Play while another context plays (was \(albumPlay.label))")
        albumPlay.tap()
        check(playing(), "album Play starts playback")
        _ = settle(app, seconds: 1.5)
        shoot("\(phase)-2-album-playing", app)
        check(albumPlay.label == "Pause", "the album's Play shows Pause while its songs play (was \(albumPlay.label))")
        check(shuffleValueInPlayer("3-album-after-play") == "Off", "Play turns Shuffle off")
        // Pressing Pause pauses; Play comes back.
        if albumPlay.label == "Pause" {
            albumPlay.tap()
            check(paused(), "pressing the album's Pause pauses")
            _ = settle(app, seconds: 1)
            check(albumPlay.label == "Play", "the album's button returns to Play when paused (was \(albumPlay.label))")
            shoot("\(phase)-4-album-paused", app)
        }
        // The album's Shuffle shuffles and turns it on; a later Play turns it off again.
        app.buttons["dulcet.album.shuffle"].firstMatch.tap()
        check(playing(), "album Shuffle starts playback")
        check(shuffleValueInPlayer("5-album-shuffled") == "On", "Shuffle is On after the album's Shuffle")
        // 2. An artist's Play: order, Shuffle off, Pause while playing.
        XCTAssertTrue(openArtist("Velvet Harbor", in: app, compact: compact), app.debugDescription)
        let artistPlay = app.buttons["dulcet.artist.play"].firstMatch
        XCTAssertTrue(artistPlay.waitForExistence(timeout: 10))
        artistPlay.tap()
        check(playing(), "artist Play starts playback")
        _ = settle(app, seconds: 1.5)
        shoot("\(phase)-6-artist-playing", app)
        check(artistPlay.label == "Pause", "the artist's Play shows Pause while its songs play (was \(artistPlay.label))")
        check(shuffleValueInPlayer("7-artist-after-play") == "Off", "the artist's Play turns Shuffle off")
        if artistPlay.label == "Pause" {
            artistPlay.tap()
            check(paused(), "pressing the artist's Pause pauses")
        }
        // 3. The search Top Result: an album, then a song.
        for query in ["Tide Lines", "Song 3"] {
            guard openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact) else {
                check(false, "open Search"); continue
            }
            let field = dulcetSearchField(in: app)
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            if let current = field.value as? String, !current.isEmpty, current != "Search" {
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count))
            }
            field.typeText(query)
            let top = app.buttons["dulcet.search.topResult"].firstMatch
            XCTAssertTrue(top.waitForExistence(timeout: 20), app.debugDescription)
            let topPlay = app.buttons["dulcet.search.topResult.play"].firstMatch
            guard topPlay.waitForExistence(timeout: 5) else { check(false, "Top Result for \(query) has Play: \(top.label)"); continue }
            print("DULCET PLAY PROOF top result for \(query): \(top.label)")
            if barToggle.exists, barToggle.label == "Pause" { barToggle.tap(); _ = paused() }
            // The card is rebuilt as the typed query settles; press the button that is there now.
            _ = settle(app, seconds: 1.5)
            guard topPlay.waitForExistence(timeout: 10) else { check(false, "Top Result Play stays for \(query)"); continue }
            topPlay.tap()
            check(playing(), "Top Result Play starts playback (\(query))")
            _ = settle(app, seconds: 1.5)
            shoot("\(phase)-8-top-\(query.replacingOccurrences(of: " ", with: "-").lowercased())-playing", app)
            check(topPlay.label == "Pause", "the Top Result's button shows Pause while it plays (\(query), was \(topPlay.label))")
            if topPlay.label == "Pause" {
                topPlay.tap()
                check(paused(), "pressing the Top Result's Pause pauses (\(query))")
            }
        }
    }

    /// Downloads one playlist with Automatic Downloads off, browses Downloaded, then (in the
    /// `offline` phase, run after the disposable server is stopped) reads the page status line,
    /// Downloaded and Search with no server. Skipped unless `DULCET_PLAYLIST_DOWNLOAD_PROOF` names a phase.
    @MainActor
    func testPlaylistDownloadAndOfflineReading() throws {
        let environment = ProcessInfo.processInfo.environment
        guard let phase = environment["DULCET_PLAYLIST_DOWNLOAD_PROOF"] else {
            throw XCTSkip("Requires the disposable playlist-download fixture")
        }
        let app = XCUIApplication()
        if phase == "online" {
            let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
            let host = URLComponents(string: url)?.host ?? ""
            XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
            app.launchArguments += ["-dulcet-debug-connect-account",
                "-dulcet-debug-account-server-url", url,
                "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
                "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        }
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        let status = app.descendants(matching: .any)["dulcet.playlist.downloadStatus"].firstMatch
        if phase == "online" {
            XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
            // Automatic Downloads off, so only the playlist the person downloads comes down.
            XCTAssertTrue(openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact))
            let storageLink = app.buttons["dulcet.account.downloadsStorage"].firstMatch
            XCTAssertTrue(storageLink.waitForExistence(timeout: 10)); storageLink.tap()
            let settingsForm = app.descendants(matching: .any)["dulcet.settings.downloadsStorage"].firstMatch
            XCTAssertTrue(settingsForm.waitForExistence(timeout: 20))
            let automatic = app.switches["dulcet.offline.automaticDownloads"].firstMatch
            XCTAssertTrue(scrollIntoView(automatic, in: app, verticalMargin: 16, scrollContainer: settingsForm))
            if automatic.value as? String == "1" { automatic.switches.firstMatch.tap() }
            XCTAssertTrue(waitFor(timeout: 5) { automatic.value as? String == "0" })
            step("pd-playlist-before", app) { self.openPlaylist("Road Trip", in: app, compact: compact) }
            step("pd-menu", app) {
                return self.openPlaylistMore(in: app) && self.menuAction("Download", in: app).waitForExistence(timeout: 8) && self.settle(app, seconds: 0.6)
            }
            _ = tapNativeMenuAction("Download", in: app)
            step("pd-downloading", app) { status.waitForExistence(timeout: 10) }
            step("pd-downloaded", app) {
                self.waitFor(timeout: 90) { status.label.hasPrefix("Downloaded") } && self.settle(app)
            }
            print("DULCET PLAYLIST DOWNLOAD status=\(status.label)")
            step("pd-menu-remove", app) {
                return self.openPlaylistMore(in: app) && self.menuAction("Remove Download", in: app).waitForExistence(timeout: 8) && self.settle(app, seconds: 0.6)
            }
            dismissOverlay(in: app)
            // A second playlist downloaded and then removed leaves Road Trip's songs alone.
            step("pd-evening-downloaded", app) {
                guard self.openPlaylist("Evening", in: app, compact: compact) else { return false }
                guard self.openPlaylistMore(in: app), self.menuAction("Download", in: app).waitForExistence(timeout: 8) else { return false }
                _ = self.tapNativeMenuAction("Download", in: app)
                return self.waitFor(timeout: 90) { status.label.hasPrefix("Downloaded") } && self.settle(app)
            }
            step("pd-evening-removed", app) {
                _ = self.settle(app, seconds: 1)
                guard self.openPlaylistMore(in: app), self.menuAction("Remove Download", in: app).waitForExistence(timeout: 8) else { return false }
                _ = self.tapNativeMenuAction("Remove Download", in: app)
                return status.waitForNonExistence(timeout: 20) && self.settle(app)
            }
        } else {
            step("pd-offline-library", app) {
                self.openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact)
                    && app.buttons["dulcet.library.downloaded"].firstMatch.waitForExistence(timeout: 30) && self.settle(app)
            }
            step("pd-offline-playlist", app) {
                self.openPlaylist("Road Trip", in: app, compact: compact)
                    && self.waitFor(timeout: 20) { status.label.hasPrefix("Downloaded") }
                    && app.staticTexts["You\u{2019}re offline"].firstMatch.waitForExistence(timeout: 30) && self.settle(app)
            }
        }
        let sections = app.segmentedControls["dulcet.downloaded.section"].firstMatch
        step("pd-\(phase)-downloaded-albums", app) {
            guard self.openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact) else { return false }
            guard self.openSectionLink(app.buttons["dulcet.library.downloaded"].firstMatch, in: app) else { return false }
            return sections.waitForExistence(timeout: 15) && self.settle(app, seconds: 2)
        }
        for name in ["Artists", "Playlists", "Songs"] {
            step("pd-\(phase)-downloaded-\(name.lowercased())", app) {
                let segment = sections.buttons[name].firstMatch
                guard segment.waitForExistence(timeout: 5) else { return false }
                segment.tap()
                return self.settle(app, seconds: 2)
            }
        }
        sections.buttons["Albums"].firstMatch.tap()
        if phase != "online" {
            for query in ["Conformance", "Double"] {
                step("pd-offline-search-\(query.lowercased())", app) {
                    guard self.openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact) else { return false }
                    let field = dulcetSearchField(in: app)
                    guard field.waitForExistence(timeout: 10) else { return false }
                    field.tap()
                    if let current = field.value as? String, !current.isEmpty, current != "Search" {
                        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count))
                    }
                    field.typeText(query)
                    self.dismissKeyboard(in: app)
                    return app.buttons["dulcet.search.result.0"].firstMatch.waitForExistence(timeout: 20) && self.settle(app)
                }
                let rows = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "dulcet.search.result."))
                for row in rows.allElementsBoundByIndex {
                    print("DULCET OFFLINE SEARCH query=\(query) label=\(row.label) value=\(String(describing: row.value))")
                }
            }
        }
    }

    /// A native menu's actions carry their labels, not their identifiers.
    private func menuAction(_ label: String, in app: XCUIApplication) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label == %@", label)).firstMatch
    }

    @MainActor
    private func openPlaylistMore(in app: XCUIApplication) -> Bool {
        let more = app.buttons["dulcet.playlist.more"].firstMatch
        guard more.waitForExistence(timeout: 10) else { return false }
        let play = app.buttons.matching(NSPredicate(format: "label == 'Play Next'")).firstMatch
        for _ in 0..<3 {
            _ = settle(app, seconds: 1.5)
            more.tap()
            if play.waitForExistence(timeout: 5) { return true }
        }
        return false
    }

    @MainActor
    private func openPlaylist(_ name: String, in app: XCUIApplication, compact: Bool) -> Bool {
        guard openPlaylists(in: app, compact: compact) else { return false }
        let row = app.buttons.matching(identifier: "dulcet.library.playlist")
            .matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch
        guard row.waitForExistence(timeout: 30), scrollIntoView(row, in: app) else { return false }
        row.tap()
        return app.staticTexts["dulcet.playlist.title"].firstMatch.waitForExistence(timeout: 15)
            && app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 20)
            && settle(app)
    }

    @MainActor
    func testListenNowLaunchAlbumAndRelaunch() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_HOME_PROOF"] == "1" else { throw XCTSkip("Requires a disposable home fixture") }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        if let expected = environment["DULCET_HOME_IDIOM"] {
            XCTAssertEqual(UIDevice.current.userInterfaceIdiom == .pad ? "ipados" : "iphone", expected)
        }
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        // Saved Home can appear before reconnect completes. Wait for the real connection
        // before choosing a tile, so a freshly published shelf cannot move it under the tap.
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact))
        let home = app.descendants(matching: .any)["dulcet.listenNow"].firstMatch
        XCTAssertTrue(home.waitForExistence(timeout: 40), app.debugDescription)
        let album = app.buttons["dulcet.library.album"].firstMatch
        XCTAssertTrue(album.waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(scrollIntoView(album, in: app), app.debugDescription)
        let label = album.label
        let albumName = try XCTUnwrap((try? album.staticTexts.firstMatch.snapshot())?.label)
        let chosen = app.buttons.matching(identifier: "dulcet.library.album")
            .matching(NSPredicate(format: "label == %@", label)).firstMatch
        shoot("listen-now", app)
        // A partially visible tile can have its top covered by the Listen Now bar.
        // Tap the visible part after the capture, using the same album identity.
        XCTAssertTrue(tapVisibleFrame(chosen, in: app), "The selected album must have a visible hit region")
        let title = app.staticTexts["dulcet.album.title"].firstMatch
        XCTAssertTrue(title.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertEqual(title.label, albumName, "The tap must open the selected album")
        shoot("listen-now-album", app)
        app.terminate()
        app.launchArguments = []
        launchInInteractionScope(app)
        XCTAssertTrue(home.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(album.waitForExistence(timeout: 20), "Cached home must survive relaunch")
        shoot("listen-now-relaunch", app)
        XCTAssertTrue(openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact))
        XCTAssertTrue(openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact))
        XCTAssertTrue(home.waitForExistence(timeout: 10))
        try provePlaylistContextIfAdvertised(in: app, compact: compact, environment: environment)
    }

    /// Listen Now opens on Top Picks made from this listener's plays and stars, the hero moves as it
    /// is paged and scrolled, and one tap on a card's Play plays it. Frames are shot in quick
    /// succession so the motion can be seen. With `DULCET_HOME_HERO_PROOF=before` it only
    /// photographs the page (for a build without the hero). Skipped unless that variable is set.
    @MainActor
    func testListenNowHeroPlaysAndMoves() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard let phase = environment["DULCET_HOME_HERO_PROOF"] else {
            throw XCTSkip("Requires a disposable home fixture with plays and stars")
        }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact))
        let home = app.descendants(matching: .any)["dulcet.listenNow"].firstMatch
        XCTAssertTrue(home.waitForExistence(timeout: 40), app.debugDescription)
        _ = settle(app, seconds: 6)
        shoot("home-\(phase)-top", app)
        app.swipeUp(velocity: .slow)
        _ = settle(app, seconds: 2)
        shoot("home-\(phase)-shelves", app)
        app.swipeUp(velocity: .slow)
        _ = settle(app, seconds: 2)
        shoot("home-\(phase)-shelves-more", app)
        guard phase != "before" else { return }

        app.swipeDown(velocity: .fast)
        app.swipeDown(velocity: .fast)
        let hero = app.descendants(matching: .any)["dulcet.listenNow.hero"].firstMatch
        XCTAssertTrue(hero.waitForExistence(timeout: 20), app.debugDescription)
        let first = app.buttons["dulcet.listenNow.hero.card.0"].firstMatch
        XCTAssertTrue(first.waitForExistence(timeout: 10), app.debugDescription)
        _ = settle(app, seconds: 2)
        shoot("home-hero", app)
        // Paging: the card leaving shrinks and dims while the next one grows in. The first shot
        // after each swipe lands while the cards are still settling.
        for index in 0..<2 {
            hero.swipeLeft(velocity: .slow)
            shoot("home-hero-page-\(index)", app)
            _ = settle(app, seconds: 1.2)
            shoot("home-hero-paged-\(index)", app)
        }
        hero.swipeRight(velocity: .fast)
        hero.swipeRight(velocity: .fast)
        _ = settle(app, seconds: 1.5)
        // Scrolling the page: the hero fades as it leaves.
        let page = app.windows.firstMatch
        for step in 0..<3 {
            page.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75))
                .press(forDuration: 0.05, thenDragTo: page.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75 - 0.12 * Double(step + 1))),
                       withVelocity: .slow, thenHoldForDuration: 0)
            shoot("home-hero-scroll-\(step)", app)
        }
        app.swipeDown(velocity: .fast)
        app.swipeDown(velocity: .fast)
        _ = settle(app, seconds: 1.5)

        // One tap plays the first pick.
        // Control: nothing is sounding yet (a queue restored from an earlier run is paused).
        let play = app.buttons["dulcet.listenNow.hero.play.0"].firstMatch
        XCTAssertTrue(play.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(play.label.contains("Pause"), "control: the pick is not playing yet: \(play.label)")
        let restored = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        XCTAssertTrue(!restored.exists || restored.label == "Play", "control: nothing plays yet: \(restored.label)")
        print("DULCET HOME HERO first=\(first.label) play=\(play.label)")
        play.tap()
        let mini = app.buttons["dulcet.mini-player.open"].firstMatch
        XCTAssertTrue(mini.waitForExistence(timeout: 20), app.debugDescription)
        let toggle = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        XCTAssertTrue(waitFor(timeout: 20) { toggle.label == "Pause" }, "the hero's Play must start playback: \(toggle.label)")
        XCTAssertTrue(waitFor(timeout: 10) { play.label.contains("Pause") }, "the card playing shows Pause: \(play.label)")
        print("DULCET HOME HERO playing=\(mini.label)")
        shoot("home-hero-playing", app)

        // Opening the card zooms into its page.
        first.tap()
        for frame in 0..<3 { shoot("home-hero-open-\(frame)", app) }
        _ = settle(app, seconds: 2)
        shoot("home-hero-opened", app)

        // Discover opens on artists like the listener's own, ahead of what is trending.
        XCTAssertTrue(openDestination("Discover", sidebar: "dulcet.sidebar.discover", in: app, compact: compact),
            app.debugDescription)
        let forYou = app.descendants(matching: .any)["discover.forYou"].firstMatch
        let shown = forYou.waitForExistence(timeout: 30)
        _ = settle(app, seconds: 3)
        shoot("home-discover", app)
        XCTAssertTrue(shown, "Discover leads with For You when the listener has similar artists")
    }

    /// A search result opens inside the Search tab, as in the platform's own Music app: the tab
    /// bar stays on Search, Back returns to the same results with the same query, and the page
    /// and the query are both still there after another tab and back.
    @MainActor
    func testSearchResultOpensInsideSearch() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_SEARCH_STACK_PROOF"] == "1" else { throw XCTSkip("Requires a disposable fixture") }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        let query = environment["DULCET_SEARCH_STACK_QUERY"] ?? "Alpha"
        XCTAssertTrue(openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact))
        let field = dulcetSearchField(in: app)
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText(query)
        dismissKeyboard(in: app)
        let firstResult = app.buttons["dulcet.search.result.0"].firstMatch
        XCTAssertTrue(firstResult.waitForExistence(timeout: 20), app.debugDescription)
        _ = settle(app)
        print("DULCET SEARCH STACK result0=\(firstResult.label)")
        firstResult.tap()

        let artistTitle = app.staticTexts["dulcet.artist.title"].firstMatch
        let albumTitle = app.staticTexts["dulcet.album.title"].firstMatch
        XCTAssertTrue(waitFor(timeout: 20) { artistTitle.exists || albumTitle.exists }, app.debugDescription)
        _ = settle(app)
        let searchTab = app.tabBars.buttons["Search"].firstMatch
        let libraryTab = app.tabBars.buttons["Library"].firstMatch
        let back = app.navigationBars.buttons.element(boundBy: 0)
        print("DULCET SEARCH STACK page searchSelected=\(searchTab.isSelected) librarySelected=\(libraryTab.isSelected) back=\(back.exists ? back.label : "none")")
        XCTAssertTrue(searchTab.isSelected, "the result opens inside Search")
        XCTAssertFalse(libraryTab.isSelected, "the tab bar does not jump to Library")
        shoot("search-stack-page", app)

        XCTAssertTrue(openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact))
        XCTAssertTrue(openSearchTab(in: app))
        XCTAssertTrue(waitFor(timeout: 10) { artistTitle.exists || albumTitle.exists },
                      "the page opened from Search is still there after another tab")

        XCTAssertTrue(back.waitForExistence(timeout: 5) && back.isHittable, app.debugDescription)
        back.tap()
        XCTAssertTrue(firstResult.waitForExistence(timeout: 10), "Back returns to the results")
        XCTAssertTrue(waitFor(timeout: 5) { (dulcetSearchField(in: app).value as? String) == query },
                      "the field still shows \(query): \(String(describing: dulcetSearchField(in: app).value))")
        _ = settle(app)
        shoot("search-stack-back", app)

        XCTAssertTrue(openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact))
        XCTAssertTrue(openSearchTab(in: app))
        XCTAssertTrue(firstResult.waitForExistence(timeout: 10), "the results survive another tab")
        XCTAssertTrue(waitFor(timeout: 5) { (dulcetSearchField(in: app).value as? String) == query },
                      "the query survives another tab: \(String(describing: dulcetSearchField(in: app).value))")
        _ = settle(app)
        shoot("search-stack-return", app)
    }

    /// An artist the listener has never played opens on Top Songs led by the artist's popular
    /// songs, and Play starts the most popular one. The page is reached from an album, so the
    /// artist's own row is not cached when Top Songs is first read. Needs a disposable Dulcet
    /// Server whose ListenBrainz (a fake) ranks DULCET_ARTIST_TOP_EXPECTED first.
    @MainActor
    func testUnplayedArtistOpensOnPopularTopSongs() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_ARTIST_TOP_PROOF"] == "1" else { throw XCTSkip("Requires a disposable fixture") }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let album = try XCTUnwrap(environment["DULCET_ARTIST_TOP_ALBUM"])
        let expected = try XCTUnwrap(environment["DULCET_ARTIST_TOP_EXPECTED"])
        let artist = try XCTUnwrap(environment["DULCET_ARTIST_TOP_ARTIST"])
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact))
        let field = dulcetSearchField(in: app)
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText(album)
        dismissKeyboard(in: app)
        let albumResult = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'dulcet.search.result.' AND label CONTAINS %@", album)).firstMatch
        XCTAssertTrue(albumResult.waitForExistence(timeout: 20), app.debugDescription)
        _ = settle(app)
        albumResult.tap()
        // The reading album page's artist link is a button named for the artist.
        let albumArtist = app.buttons[artist].firstMatch
        XCTAssertTrue(albumArtist.waitForExistence(timeout: 20), app.debugDescription)
        _ = settle(app)
        albumArtist.tap()

        let artistTitle = app.staticTexts["dulcet.artist.title"].firstMatch
        XCTAssertTrue(artistTitle.waitForExistence(timeout: 20), app.debugDescription)
        let topSongs = app.descendants(matching: .any)["dulcet.artist.topSongs"].firstMatch
        XCTAssertTrue(waitFor(timeout: 20) { topSongs.exists && app.staticTexts[expected].exists },
                      "Top Songs with \(expected): \(app.debugDescription)")
        _ = settle(app)
        print("DULCET ARTIST TOP topSongs=\(topSongs.exists) expected=\(app.staticTexts[expected].exists)")
        shoot("artist-top-songs", app)

        let play = app.buttons["dulcet.artist.play"].firstMatch
        XCTAssertTrue(play.waitForExistence(timeout: 10) && play.isHittable, app.debugDescription)
        play.tap()
        let mini = app.buttons["dulcet.mini-player.open"].firstMatch
        XCTAssertTrue(waitFor(timeout: 20) { mini.exists && mini.label.contains(expected) },
                      "Play starts \(expected): \(mini.exists ? mini.label : "no mini player")")
        _ = settle(app)
        print("DULCET ARTIST TOP mini=\(mini.label)")
        shoot("artist-play", app)
    }

    /// Search leads with a Top Result card, and using a result ends the typing. The card names the
    /// best match with artwork and a Play button; tapping a song row puts the keyboard away so the
    /// mini player that says playback started is not hidden under it, in one tap.
    @MainActor
    func testSearchTopResultAndKeyboardGivesWayToMiniPlayer() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_SEARCH_TOP_RESULT_PROOF"] == "1" else { throw XCTSkip("Requires a disposable fixture") }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: url)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        guard let width = settledWindowWidth(app.windows.firstMatch) else { return }
        let compact = width < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact))
        let field = dulcetSearchField(in: app)
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText(environment["DULCET_SEARCH_TOP_RESULT_QUERY"] ?? "Paging Atlas")

        let topResult = app.buttons["dulcet.search.topResult"].firstMatch
        XCTAssertTrue(topResult.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(app.buttons["dulcet.search.topResult.play"].firstMatch.exists, "an album's card has Play")
        // A song title shared by an original and a cover: the card must lead with the version named here
        // (the original, which more people play), not the one the listener happened to play twice.
        if let lead = environment["DULCET_SEARCH_TOP_RESULT_LEAD"] {
            print("DULCET SEARCH TOP RESULT label=\(topResult.label)")
            XCTAssertTrue(topResult.label.contains(lead) && !topResult.label.contains("Like a Version"),
                          "the Top Result leads with \(lead): \(topResult.label)")
        }
        let songs = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH 'dulcet.search.result.' AND label ENDSWITH ', Song'"))
        XCTAssertTrue(songs.firstMatch.waitForExistence(timeout: 20), app.debugDescription)
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.exists, "control: the keyboard is up while typing")
        XCTAssertFalse(app.buttons["dulcet.mini-player.open"].firstMatch.exists, "control: nothing is playing yet")
        _ = settle(app)
        shoot("search-top-result-typing", app)

        songs.firstMatch.tap()
        XCTAssertTrue(app.buttons["dulcet.mini-player.open"].firstMatch.waitForExistence(timeout: 15),
                      "the mini player shows after one tap on a song: " + app.debugDescription)
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), "the keyboard went down with the tap")
        _ = settle(app)
        shoot("search-top-result-playing", app)
    }

    @MainActor
    func testSearchKeepsTheOriginalBeforeAndAfterTheServerAnswer() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_SEARCH_STABILITY_PROOF"] == "1" else { throw XCTSkip("Requires a disposable fixture") }
        let proxy = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        let host = URLComponents(string: proxy)?.host ?? ""
        XCTAssertTrue(host == "localhost" || host.hasPrefix("127."))
        let app = XCUIApplication()
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US",
            "-dulcet-debug-connect-account", "-dulcet-debug-account-fixture", UUID().uuidString,
            "-dulcet-debug-account-server-url", proxy,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        let compact = try XCTUnwrap(settledWindowWidth(app.windows.firstMatch)) < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        XCTAssertTrue(openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact))

        let field = dulcetSearchField(in: app)
        let scope = app.descendants(matching: .any).matching(identifier: "dulcet.search.scope").firstMatch
        let top = app.buttons["dulcet.search.topResult"].firstMatch
        let songs = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH 'dulcet.search.result.' AND label ENDSWITH ', Song'"))
        let studio = songs.matching(NSPredicate(format: "label CONTAINS %@", "Original Artist")).firstMatch
        let cover = songs.matching(NSPredicate(format: "label CONTAINS %@", "Cover Artist")).firstMatch
        let coverRelease = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH 'dulcet.search.result.' AND label BEGINSWITH %@",
            "Harbor Signal (triple j Like a Version),")).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText("Harbor Signal")
        XCTAssertTrue(studio.waitForExistence(timeout: 20))
        XCTAssertTrue(cover.waitForExistence(timeout: 20))
        XCTAssertTrue(waitFor(timeout: 15) { coverRelease.exists && coverRelease.label.hasSuffix(", Album") },
                      "the warm-up answer reached Search")

        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "Harbor Signal".count))
        XCTAssertTrue(top.waitForNonExistence(timeout: 5))
        guard setTourRule(proxy, action: "hold", enabled: true, endpoint: "search3") else {
            XCTFail("Could not hold the fixture's search3 answer")
            return
        }
        defer { _ = setTourRule(proxy, action: "hold", enabled: false) }
        field.tap()
        field.typeText("Harbor Signal")
        XCTAssertTrue(top.waitForExistence(timeout: 6))
        XCTAssertTrue(scope.exists, "the server answer is held during the device paint")
        XCTAssertTrue(coverRelease.label.hasSuffix(", Album, On this device"), coverRelease.label)
        XCTAssertTrue(studio.exists && cover.exists, "both recordings are visible in the device results")
        print("DULCET SEARCH DEVICE TOP RESULT \(top.label)")
        XCTAssertTrue(top.label.contains("Original Artist"), top.label)
        shoot("search-original-device", app, includeMetadata: false)

        XCTAssertTrue(setTourRule(proxy, action: "hold", enabled: false))
        XCTAssertTrue(waitFor(timeout: 15) { coverRelease.exists && coverRelease.label.hasSuffix(", Album") },
                      "the server answer reached Search")
        XCTAssertTrue(studio.exists && cover.exists)
        print("DULCET SEARCH SERVER TOP RESULT \(top.label)")
        XCTAssertTrue(top.label.contains("Original Artist"), top.label)
        shoot("search-original-server", app, includeMetadata: false)
    }

    @MainActor
    func testSearchClearsItsFailureAfterTheServerRestarts() throws {
        let (app, control, compact) = try launchConnectionRecoveryFixture()
        XCTAssertTrue(openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact))
        let field = dulcetSearchField(in: app)
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        if let text = field.value as? String, text != field.placeholderValue {
            field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: text.count))
        }
        XCTAssertTrue(setTourOutage(control, enabled: true))
        field.typeText("Tide Lines\n")
        try captureConnectionRecovery("search", control: control, in: app)
        XCTAssertTrue(app.buttons["dulcet.search.topResult"].firstMatch.exists, app.debugDescription)
    }

    @MainActor
    func testOpenArtistClearsItsFailureAfterTheServerRestarts() throws {
        let (app, control, compact) = try launchConnectionRecoveryFixture()
        XCTAssertTrue(openSection("artists", in: app, compact: compact))
        let artist = app.buttons.matching(identifier: "dulcet.library.artist")
            .matching(NSPredicate(format: "label BEGINSWITH %@", "Velvet Harbor")).firstMatch
        XCTAssertTrue(artist.waitForExistence(timeout: 20))
        XCTAssertTrue(scrollIntoView(artist, in: app))
        XCTAssertTrue(setTourOutage(control, enabled: true))
        artist.tap()
        try captureConnectionRecovery("artist", control: control, in: app)
        XCTAssertTrue(app.buttons["dulcet.artist.play"].firstMatch.exists, app.debugDescription)
    }

    @MainActor
    func testDiscoverClearsItsRefreshFailureAfterTheServerRestarts() throws {
        let (app, control, compact) = try launchConnectionRecoveryFixture()
        XCTAssertTrue(openDestination("Discover", sidebar: "dulcet.sidebar.discover", in: app, compact: compact))
        let refresh = app.buttons["discover.home.refresh"].firstMatch
        let shelfItem = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@",
            "discover.shelf.trendingArtists.item.")).firstMatch
        XCTAssertTrue(refresh.waitForExistence(timeout: 20))
        XCTAssertTrue(shelfItem.waitForExistence(timeout: 20), app.debugDescription)
        XCTAssertTrue(setTourOutage(control, enabled: true))
        refresh.tap()
        try captureConnectionRecovery("discover", control: control, in: app)
        XCTAssertTrue(shelfItem.exists, app.debugDescription)
    }

    @MainActor
    private func launchConnectionRecoveryFixture() throws -> (XCUIApplication, String, Bool) {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard let control = environment["DULCET_CONNECTION_RECOVERY_CONTROL_URL"] else {
            throw XCTSkip("Requires a disposable Dulcet Server and outage control")
        }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        for endpoint in [url, control] {
            XCTAssertEqual(URLComponents(string: endpoint)?.host, "127.0.0.1")
        }

        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        let compact = try XCTUnwrap(settledWindowWidth(app.windows.firstMatch)) < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        connectionWordsOutageControl = control
        return (app, control, compact)
    }

    @MainActor
    private func captureConnectionRecovery(_ screen: String, control: String, in app: XCUIApplication) throws {
        let failure = app.staticTexts.matching(NSPredicate(format: "label == %@", "Can’t reach your server"))
        let offline = app.staticTexts.matching(NSPredicate(format: "label == %@", "You’re offline"))
        let retry = app.buttons.matching(NSPredicate(format: "label == %@", "Try Again"))
        XCTAssertTrue(failure.firstMatch.waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertEqual(failure.count, 1, screen)
        XCTAssertEqual(offline.count, 0, screen)
        XCTAssertEqual(retry.count, 1, screen)
        shoot(screen + "-server-stopped", app, includeMetadata: false)

        XCTAssertTrue(setTourOutage(control, enabled: false))
        connectionWordsOutageControl = nil
        let restarted = ContinuousClock.now
        print("DULCET RECOVERY screen=\(screen) restart answered")
        shoot(screen + "-restart", app, includeMetadata: false)
        print("DULCET RECOVERY screen=\(screen) restart shot=\(ContinuousClock.now - restarted)")
        let untilProof = restarted + .seconds(5) - ContinuousClock.now
        let parts = untilProof.components
        if untilProof > .zero {
            RunLoop.current.run(until: Date().addingTimeInterval(
                Double(parts.seconds) + Double(parts.attoseconds) / 1e18))
        }
        shoot(screen + "-five-seconds", app, includeMetadata: false)
        print("DULCET RECOVERY screen=\(screen) settled shot=\(ContinuousClock.now - restarted)")
        XCTAssertEqual(failure.count, 0, screen)
        XCTAssertEqual(offline.count, 0, screen)
        XCTAssertEqual(retry.count, 0, screen)
        XCTAssertFalse(app.staticTexts["discover.home.error"].firstMatch.exists)
        XCTAssertFalse(app.staticTexts["discover.home.age"].firstMatch.exists)
    }

    /// The server can disappear while the simulator still has a usable network path.
    @MainActor
    func testOneConnectionMessagePerDestination() throws {
        continueAfterFailure = false
        let environment = ProcessInfo.processInfo.environment
        guard let control = environment["DULCET_CONNECTION_WORDS_CONTROL_URL"] else {
            throw XCTSkip("Requires a disposable server and outage control")
        }
        let url = try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])
        for endpoint in [url, control] {
            XCTAssertEqual(URLComponents(string: endpoint)?.host, "127.0.0.1")
        }

        let app = XCUIApplication()
        app.launchArguments += ["-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", url,
            "-dulcet-debug-account-username", try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
            "-dulcet-debug-account-password", try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"])]
        launchInInteractionScope(app)
        let compact = try XCTUnwrap(settledWindowWidth(app.windows.firstMatch)) < 700
        XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)

        let failure = app.staticTexts.matching(NSPredicate(format: "label == %@", "Can’t reach your server"))
        let offline = app.staticTexts.matching(NSPredicate(format: "label == %@", "You’re offline"))
        let retry = app.buttons.matching(NSPredicate(format: "label == %@", "Try Again"))

        func capture(_ screen: String, failed: Bool) {
            if failed {
                XCTAssertTrue(failure.firstMatch.waitForExistence(timeout: 30), app.debugDescription)
                XCTAssertEqual(failure.count, 1, screen)
                XCTAssertEqual(retry.count, 1, screen)
            } else {
                XCTAssertTrue(failure.firstMatch.waitForNonExistence(timeout: 20), app.debugDescription)
                XCTAssertEqual(retry.count, 0, screen)
            }
            XCTAssertEqual(offline.count, 0, screen)
            _ = settle(app)
            shoot((failed ? "server-stopped-" : "recovered-") + screen, app)
        }

        func open(_ tab: String, _ id: String) {
            XCTAssertTrue(openDestination(tab, sidebar: "dulcet.sidebar." + id, in: app, compact: compact),
                app.debugDescription)
        }

        func search(_ text: String) {
            open("Search", "search")
            let field = dulcetSearchField(in: app)
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            if let value = field.value as? String, value != field.placeholderValue {
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: value.count))
            }
            field.typeText(text + "\n")
        }

        let album = try XCTUnwrap(environment["DULCET_CONNECTION_WORDS_ALBUM"])
        XCTAssertTrue(openAlbum(album, in: app, compact: compact), app.debugDescription)
        open("Discover", "discover")
        XCTAssertTrue(app.descendants(matching: .any)["discover.home.refresh"].firstMatch.waitForExistence(timeout: 20))
        search(album)
        XCTAssertTrue(app.buttons["dulcet.search.topResult"].firstMatch.waitForExistence(timeout: 20))

        connectionWordsOutageControl = control
        XCTAssertTrue(setTourOutage(control, enabled: true))
        // The first failure comes from Search while the connected app stays in the foreground.
        search(String(album.dropLast()))
        capture("search", failed: true)
        // The iPhone keeps Search expanded after submitting, covering the normal tab bar.
        if compact {
            let close = app.buttons["Close"].firstMatch
            XCTAssertTrue(close.waitForExistence(timeout: 10))
            let frame = close.frame
            XCTAssertTrue(app.frame.contains(CGPoint(x: frame.midX, y: frame.midY)))
            app.coordinate(withNormalizedOffset: .zero)
                .withOffset(CGVector(dx: frame.midX - app.frame.minX, dy: frame.midY - app.frame.minY)).tap()
            XCTAssertTrue(close.waitForNonExistence(timeout: 10))
        }
        // Foreground reconnects the existing reader and shares its failure with every screen.
        XCUIDevice.shared.press(.home)
        app.activate()
        for (tab, id) in [("Listen Now", "listenNow"), ("Library", "library"), ("Discover", "discover"), ("Browse", "browse")] {
            open(tab, id)
            capture(id, failed: true)
        }
        XCTAssertTrue(openAlbum(album, in: app, compact: compact), app.debugDescription)
        capture("album", failed: true)

        XCTAssertTrue(setTourOutage(control, enabled: false))
        connectionWordsOutageControl = nil
        retry.firstMatch.tap()
        capture("album", failed: false)
        for (tab, id) in [("Listen Now", "listenNow"), ("Library", "library"), ("Discover", "discover"), ("Browse", "browse")] {
            open(tab, id)
            capture(id, failed: false)
        }
        search(album)
        XCTAssertTrue(app.buttons["dulcet.search.topResult"].firstMatch.waitForExistence(timeout: 20))
        capture("search", failed: false)
    }

    /// Chooses the Search tab even while a page covers its field.
    @MainActor
    private func openSearchTab(in app: XCUIApplication) -> Bool {
        let tab = [app.tabBars.buttons["Search"].firstMatch,
                   app.descendants(matching: .any)["dulcet.tab.search"].firstMatch]
        guard waitFor(timeout: 10, { tab.contains { $0.exists && $0.isHittable } }),
              let button = tab.first(where: { $0.exists && $0.isHittable }) else { return false }
        button.tap()
        return settle(app)
    }

    /// The ordinary-server Home proof remains unchanged. On the advertised disposable server,
    /// a brand-new playlist cannot appear in history until this client actually submits its play.
    @MainActor
    private func provePlaylistContextIfAdvertised(in app: XCUIApplication, compact: Bool,
                                                   environment: [String: String]) throws {
        let server = TourServer(url: try (environment["DULCET_PLAYLIST_CONTEXT_UPSTREAM"] ?? XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"])),
                                username: try XCTUnwrap(environment["DULCET_UI_TEST_USERNAME"]),
                                password: try XCTUnwrap(environment["DULCET_UI_TEST_PASSWORD"]))
        let extensions = rest("getOpenSubsonicExtensions", [], server)?["openSubsonicExtensions"] as? [[String: Any]] ?? []
        guard extensions.contains(where: { $0["name"] as? String == "dulcetHome" && ($0["versions"] as? [Int] ?? []).contains(1) }) else { return }
        let songs = (rest("search3", [URLQueryItem(name: "query", value: "UI Playback Canary"),
                                    URLQueryItem(name: "songCount", value: "20")], server)?["searchResult3"] as? [String: Any])?["song"] as? [[String: Any]] ?? []
        let song = try XCTUnwrap(songs.first { $0["title"] as? String == "UI Playback Canary" })
        let songID = try XCTUnwrap(song["id"] as? String)
        let idiom = UIDevice.current.userInterfaceIdiom == .pad ? "ipados" : "iphone"
        let name = "Context " + idiom + " " + UUID().uuidString.prefix(8)
        let made = rest("createPlaylist", [URLQueryItem(name: "name", value: name),
                                           URLQueryItem(name: "songId", value: songID)], server)?["playlist"] as? [String: Any]
        let playlistID = try XCTUnwrap(made?["id"] as? String)
        defer { _ = rest("deletePlaylist", [URLQueryItem(name: "id", value: playlistID)], server) }
        func historyContainsPlaylist() -> Bool {
            let home = rest("getDulcetHome", [URLQueryItem(name: "shelf", value: "recentPlaylists")], server)?["dulcetHome"] as? [String: Any]
            return (home?["playlist"] as? [[String: Any]] ?? []).contains { $0["id"] as? String == playlistID }
        }
        XCTAssertFalse(historyContainsPlaylist(), "Creating or reading the playlist must not supply a play")
        if !compact {
            // The wide shell can already own its playlist window before this external fixture
            // create. Reconnect the actual app so that window revalidates its first publication.
            app.terminate()
            app.launchArguments = ["-dulcet-debug-connect-account", "-dulcet-debug-account-server-url",
                                   try XCTUnwrap(environment["DULCET_UI_TEST_SERVER_URL"]),
                                   "-dulcet-debug-account-username", server.username,
                                   "-dulcet-debug-account-password", server.password]
            launchInInteractionScope(app)
            XCTAssertTrue(awaitConnection(in: app, compact: compact), app.debugDescription)
        }
        XCTAssertTrue(openPlaylists(in: app, compact: compact), app.debugDescription)
        let row = app.buttons.matching(identifier: "dulcet.library.playlist")
            .matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(scrollIntoView(row, in: app))
        row.tap()
        let play = app.buttons["dulcet.playlist.play"].firstMatch
        XCTAssertTrue(play.waitForExistence(timeout: 20))
        XCTAssertTrue(waitFor(timeout: 20) { play.isEnabled })
        XCTAssertFalse(historyContainsPlaylist(), "Playlist reads must still leave history empty")
        play.tap()
        let miniPlayer = app.buttons["dulcet.mini-player.open"].firstMatch
        XCTAssertTrue(miniPlayer.waitForExistence(timeout: 15), "Playlist Play must open a real player: " + app.debugDescription)
        miniPlayer.tap()
        let elapsed = app.staticTexts["Elapsed"].firstMatch
        XCTAssertTrue(elapsed.waitForExistence(timeout: 15), "A player must report progressing media time: " + app.debugDescription)
        let initialElapsed = elapsed.value as? String
        XCTAssertTrue(waitFor(timeout: 8) { (elapsed.value as? String) != initialElapsed }, "Elapsed media time must advance before the delivery proof")
        var offlineRelaunch = false
        if let proxy = environment["DULCET_PLAYLIST_CONTEXT_OFFLINE_PROXY"] {
            func setOffline(_ offline: Bool) throws {
                let url = try XCTUnwrap(URL(string: proxy + "/fixture/network?offline=" + (offline ? "1" : "0")))
                XCTAssertEqual(String(data: try Data(contentsOf: url), encoding: .utf8), offline ? "offline" : "online")
            }
            // The fixture proxy buffers this 31-second local file before serving it. Block
            // new requests only after the real player's elapsed media time has advanced.
            try setOffline(true)
            defer { try? setOffline(false) }
            Thread.sleep(forTimeInterval: 23)
            XCTAssertFalse(historyContainsPlaylist(), "The failed submission must remain local while offline")
            app.terminate(); app.launchArguments = []; launchInInteractionScope(app)
            XCTAssertTrue(app.descendants(matching: .any)["dulcet.listenNow"].firstMatch.waitForExistence(timeout: 20), "Saved Home must reopen offline")
            XCTAssertFalse(historyContainsPlaylist(), "Offline relaunch must not fabricate delivery")
            try setOffline(false)
            app.terminate(); launchInInteractionScope(app)
            offlineRelaunch = true
        }
        XCTAssertTrue(waitFor(timeout: 50) { historyContainsPlaylist() }, "A real playlist play must reach the server with its raw playlist ID")
        if app.buttons["dulcet.now-playing.close"].firstMatch.exists { closePlayer(in: app) }
        dismissOverlay(in: app)
        XCTAssertTrue(openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact))
        let refresh = app.buttons["dulcet.listenNow.refresh"].firstMatch
        XCTAssertTrue(scrollIntoView(refresh, in: app))
        refresh.tap()
        let recent = app.buttons.matching(identifier: "dulcet.library.playlist")
            .matching(NSPredicate(format: "label BEGINSWITH %@", name)).firstMatch
        XCTAssertTrue(recent.waitForExistence(timeout: 30), "Home must render the playlist this client just played: " + app.debugDescription)
        XCTAssertTrue(scrollIntoView(recent, in: app))
        shoot("playlist-context-" + idiom, app)
        print("PLAYLIST CONTEXT PROOF idiom=\(idiom) rawPlaylist=\(playlistID) serverHistory=true homeTile=true offlineRelaunch=\(offlineRelaunch) source=actual-playlist-play")
    }

    @MainActor
    func testDesignTour() {
        guard ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR"] == "1" else { return }
        let app = XCUIApplication()
        withoutIdleWaits(app) { self.driveDesignTour(app) }
    }

    @MainActor
    private func driveDesignTour(_ app: XCUIApplication) {
        let environment = ProcessInfo.processInfo.environment
        guard environment["DULCET_DESIGN_TOUR"] == "1" else {
            print("DULCET DESIGN TOUR not requested; it runs only from tools/design-tour-apple")
            return
        }
        guard let url = environment["DULCET_UI_TEST_SERVER_URL"], !url.isEmpty,
              let username = environment["DULCET_UI_TEST_USERNAME"], !username.isEmpty,
              let password = environment["DULCET_UI_TEST_PASSWORD"], !password.isEmpty else {
            XCTFail("The tour needs DULCET_UI_TEST_SERVER_URL, _USERNAME and _PASSWORD")
            return
        }
        let host = URLComponents(string: url)?.host?.lowercased() ?? ""
        guard host == "localhost" || host == "::1" || host.hasPrefix("127.") else {
            XCTFail("The tour requires a loopback disposable server")
            return
        }
        continueAfterFailure = true
        guard let proxyURL = environment["DULCET_UI_TEST_LYRICS_FAULT_PROXY_URL"],
              let proxy = URLComponents(string: proxyURL), proxy.scheme == "http",
              proxy.host == "127.0.0.1", proxy.port != nil else {
            XCTFail("The tour requires the disposable loopback fault proxy for its offline relaunch")
            return
        }
        let server = TourServer(url: proxyURL, username: username, password: password)
        let requested = Set((environment["DULCET_DESIGN_TOUR_SCREENS"] ?? "")
            .split(whereSeparator: \.isWhitespace).map(String.init))
        let transferRepair: Set<String> = ["downloads-failed", "downloads-downloading",
            "downloads-queued", "listen-now-offline"]
        let isolatedTransferRepair = environment["DULCET_DESIGN_TOUR_PHASE"] == "foundation"
            && !requested.isEmpty && requested.isSubset(of: transferRepair)
        // Automatic offline music is enabled by default. A server playlist can start
        // transfers during connection, before this test reaches any explicit Download menu.
        if isolatedTransferRepair {
            guard setTourRule(server.url, action: "fail", enabled: true, endpoint: "stream") else { return }
        }
        if environment["DULCET_DESIGN_TOUR_PHASE"] != "foundation" { preparePlaylist(on: server) }

        if environment["DULCET_DESIGN_TOUR_REDUCE_TRANSPARENCY"] == "1" {
            guard enableReduceTransparency() else { return }
        }
        XCUIDevice.shared.orientation = environment["DULCET_DESIGN_TOUR_ORIENTATION"] == "landscape" ? .landscapeLeft : .portrait
        if let size = environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", size]
        }
        let namespace = UUID().uuidString
        app.launchArguments += [
            "-dulcet-debug-account-fixture", namespace,
            "-dulcet-debug-download-handoff", namespace,
            "-dulcet-debug-capture-hide-diagnostics",
            "-dulcet-debug-ui-markers",
            "-dulcet-debug-connect-account",
            "-dulcet-debug-account-server-url", server.url,
            "-dulcet-debug-account-username", server.username,
            "-dulcet-debug-account-password", server.password,
        ]
        if environment["DULCET_DESIGN_TOUR_PLAYER_ONLY"] == "1" {
            // Keep disposable account storage, without enabling the unrelated download probe
            // and its diagnostic overlay over the navigation bar.
            if let index = app.launchArguments.firstIndex(of: "-dulcet-debug-download-handoff") {
                app.launchArguments.removeSubrange(index...index + 1)
            }
            app.launchArguments += ["-dulcet-debug-download-handoff-clear"]
        }
        launchInInteractionScope(app)
        let accessibility = app.staticTexts["dulcet.debug.ui-markers"].firstMatch
        if environment["DULCET_DESIGN_TOUR_INCREASE_CONTRAST"] == "1" {
            XCTAssertTrue(waitFor(timeout: 10) { accessibility.label.contains("contrast=increased") },
                          "Increase Contrast must reach the running app before its photographs")
        }
        if environment["DULCET_DESIGN_TOUR_REDUCE_TRANSPARENCY"] == "1" {
            XCTAssertTrue(waitFor(timeout: 10) { accessibility.label.contains("reduceTransparency=true") },
                          "Reduce Transparency must reach the running app before its photographs")
        }
        print("DULCET ACCESSIBILITY app=\(accessibility.label)")
        let window = app.windows.firstMatch
        XCTAssertTrue(window.waitForExistence(timeout: 15), "The app window must exist")
        guard let width = settledWindowWidth(window) else { return }
        let compact = width < 700
        print("DULCET DESIGN TOUR start compact=\(compact) width=\(width)")
        let searchCaptureNames: Set<String> = [
            "search-landing", "search", "search-ax-song", "search-recents", "search-empty", "search-error",
        ]
        let searchOnly = !requested.isEmpty && requested.isSubset(of: searchCaptureNames)
        guard awaitConnection(in: app, compact: compact)
            || (searchOnly && retryTimedOutSearchTourConnection(in: app, compact: compact)) else {
            shoot("connection-UNREACHED", app)
            XCTFail("The disposable account must connect before the tour: " + app.debugDescription)
            return
        }

        if requested.contains(where: { $0.hasPrefix("r11-") }) {
            driveRound11(app, compact: compact, before: environment["DULCET_R11_BEFORE"] == "1", requested: requested)
            return
        }

        let artistCaptureNames: Set<String> = ["artist", "artist-discography"]
        if !requested.isEmpty && requested.isSubset(of: artistCaptureNames) {
            if environment["DULCET_DESIGN_TOUR_PHASE"] == "foundation" { preparePlaylist(on: server) }
            let topSongs = ((rest("getTopSongs", [URLQueryItem(name: "artist", value: "Dulcet Fixtures"),
                URLQueryItem(name: "count", value: "20")], server)?["topSongs"] as? [String: Any])?["song"] as? [[String: Any]] ?? [])
            XCTAssertGreaterThanOrEqual(topSongs.count, 4, "The artist fixture must establish Top Songs before capture")
            step("artist", app) {
                self.openArtist("Dulcet Fixtures", in: app, compact: compact)
                    && app.staticTexts["Top Songs"].firstMatch.waitForExistence(timeout: 30)
                    && app.buttons["dulcet.artist.play"].firstMatch.waitForExistence(timeout: 20)
                    && app.buttons["dulcet.artist.shuffle"].firstMatch.exists
                    && app.buttons["dulcet.artist.more"].firstMatch.exists
                    && self.settle(app)
            }
            if environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL"
                && requested.contains("artist-discography") {
                step("artist-discography", app) {
                    let title = app.staticTexts["dulcet.artist.title"].firstMatch
                    guard title.waitForExistence(timeout: 10), title.label == "Dulcet Fixtures",
                          app.buttons["dulcet.artist.play"].firstMatch.exists else { return false }
                    let album = app.buttons["dulcet.library.album"].firstMatch
                    return self.scrollIntoView(album, in: app) && album.exists && self.settle(app)
                }
            }
            return
        }

        if searchOnly {
            let compactAccessibility = compact
                && environment["DULCET_DESIGN_TOUR_TEXT_SIZE"]?.hasPrefix("UICTContentSizeCategoryAccessibility") == true
            self.searchScreens(app, compact: compact,
                               captureAccessibilitySong: compactAccessibility && requested.contains("search-ax-song"))
            if requested.contains("search-error") {
                step("search-error", app) {
                    guard self.setTourRule(server.url, action: "fail", enabled: true, endpoint: "search3") else { return false }
                    defer { _ = self.setTourRule(server.url, action: "fail", enabled: false) }
                    let field = dulcetSearchField(in: app)
                    guard field.exists else { return false }
                    field.tap()
                    field.typeText("SearchFaultCanary")
                    self.dismissKeyboard(in: app)
                    let failure = app.descendants(matching: .any)["dulcet.search.failed"].firstMatch
                    guard failure.waitForExistence(timeout: 30), self.settle(app) else { return false }
                    if compactAccessibility {
                        let inlineField = app.textFields["dulcet.search.field"].firstMatch
                        guard inlineField.exists else {
                            XCTFail("Compact Search must show the inline field at accessibility sizes")
                            return false
                        }
                        let retry = app.buttons["Try Again"].firstMatch
                        app.scrollViews.firstMatch.swipeUp()
                        _ = self.settle(app)
                        XCTAssertTrue(retry.isHittable, "Try Again must be reachable at accessibility sizes")
                        XCTAssertLessThanOrEqual(inlineField.frame.maxY, retry.frame.minY,
                                                 "The inline Search field must leave Try Again uncovered")
                        XCTAssertLessThanOrEqual(retry.frame.maxY, self.contentViewport(in: app).maxY,
                                                 "Try Again must stay above the bottom controls")
                    }
                    return true
                }
            }
            return
        }

        if environment["DULCET_DESIGN_TOUR_PHASE"] == "foundation" {
            if isolatedTransferRepair {
                // Start real transfer requests before any player or streaming-cache activity.
                // Screenshot filtering alone does not skip the full tour's navigation/actions.
                transferScreens(app, server: server, compact: compact)
                offlineScreens(app, server: server, compact: compact,
                    textSize: environment["DULCET_DESIGN_TOUR_TEXT_SIZE"])
                return
            }
            step("listen-now-no-history", app) {
                self.openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact)
                    && app.descendants(matching: .any)["dulcet.listenNow"].firstMatch.waitForExistence(timeout: 20)
                    && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
            }
            preparePlaylist(on: server)
            driveFoundationTour(app, compact: compact)
            if environment["DULCET_DESIGN_TOUR_VARIANT"] == "iphone-light-default" {
                let wantsTransfers = requested.isEmpty || !requested.isDisjoint(with: transferRepair.subtracting(["listen-now-offline"]))
                if wantsTransfers {
                    // Playback can cache the entire short fixture album. Transfer-state proof
                    // needs a fresh store, otherwise an explicit download can complete from cache.
                    let originalArguments = app.launchArguments
                    app.terminate()
                    let transferNamespace = UUID().uuidString
                    for flag in ["-dulcet-debug-account-fixture", "-dulcet-debug-download-handoff"] {
                        if let index = app.launchArguments.firstIndex(of: flag) { app.launchArguments[index + 1] = transferNamespace }
                    }
                    guard setTourRule(server.url, action: "fail", enabled: true, endpoint: "stream") else { return }
                    launchInInteractionScope(app)
                    guard awaitConnection(in: app, compact: compact) else { return }
                    transferScreens(app, server: server, compact: compact)
                    app.terminate()
                    app.launchArguments = originalArguments
                    launchInInteractionScope(app)
                    guard awaitConnection(in: app, compact: compact) else { return }
                }
                offlineScreens(app, server: server, compact: compact, textSize: environment["DULCET_DESIGN_TOUR_TEXT_SIZE"])
            }
            return
        }

        if environment["DULCET_DESIGN_TOUR_PHASE"] == "offline" {
            offlineScreens(app, server: server, compact: compact, textSize: environment["DULCET_DESIGN_TOUR_TEXT_SIZE"])
            return
        }

        if environment["DULCET_DESIGN_TOUR_PLAYER_ONLY"] == "1" {
        step("mini-player-no-track", app) {
            guard self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
            return !app.buttons["dulcet.mini-player.open"].firstMatch.exists && self.settle(app)
        }
        // Now Playing, playing: Threshold Boundary's first track carries synced lyrics.
        step("now-playing", app) {
            guard self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
            let play = app.buttons["dulcet.album.play"].firstMatch
            guard play.waitForExistence(timeout: 10) else { return false }
            play.tap()
            let bar = app.buttons["dulcet.mini-player.open"].firstMatch
            guard bar.waitForExistence(timeout: 20), self.waitFor(timeout: 20, { bar.label.contains("Twenty Nine Seconds") }) else {
                return false
            }
            let miniPause = app.buttons["dulcet.mini-player.play-pause"].firstMatch
            // The label can lag the play tap; a track left running ended during a slow runner's shots.
            if self.waitFor(timeout: 5, { miniPause.label == "Pause" }) { miniPause.tap() }
            _ = self.settle(app)
            print("DULCET MINI before-scroll " + app.debugDescription)
            self.shoot("mini-player-inline", app)
            if compact, app.scrollViews.firstMatch.exists {
                app.scrollViews.firstMatch.swipeDown()
                app.scrollViews.firstMatch.swipeDown()
                _ = self.settle(app)
            }
            print("DULCET MINI after-scroll " + app.debugDescription)
            self.shoot("mini-player", app)
            bar.tap()
            let title = app.staticTexts["dulcet.now-playing.title"].firstMatch
            return title.waitForExistence(timeout: 10) && self.freezePlayer(at: 16.25, duration: 29, in: app)
                && self.settle(app, seconds: 2)
        }
            let transport = app.buttons["dulcet.now-playing.play-pause"].firstMatch
            step("player-paused", app) {
                guard transport.waitForExistence(timeout: 10) else { return false }
                if transport.label == "Pause" { transport.tap() }
                return self.waitFor(timeout: 10) { transport.label == "Play" }
            }
            let ratingItem = app.descendants(matching: .any)["dulcet.now-playing.rating"].firstMatch
            // A native menu's items keep their labels and drop their identifiers.
            let ratingValue = app.buttons["Rate 3 stars"].firstMatch
            step("now-playing-more", app) {
                let more = app.buttons["dulcet.now-playing.more"].firstMatch
                guard more.waitForExistence(timeout: 10) else { return false }
                more.tap()
                return ratingItem.waitForExistence(timeout: 10) && self.settle(app)
            }
            step("now-playing-star", app) {
                guard ratingItem.exists else { return false }
                ratingItem.tap()
                return ratingValue.waitForExistence(timeout: 10) && self.settle(app)
            }
            // A tap outside closes the open menus; nothing is chosen.
            for _ in 0..<2 where ratingItem.exists || ratingValue.exists {
                app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.06)).tap()
                _ = settle(app)
            }
        step("lyrics", app) {
            let toggle = app.buttons["dulcet.now-playing.lyrics"].firstMatch
            guard toggle.waitForExistence(timeout: 10) else { return false }
            toggle.tap()
            let lit = app.staticTexts["dulcet.lyrics.line.current"].firstMatch
            let panel = app.descendants(matching: .any)["dulcet.lyrics.panel"].firstMatch
            // The tap can land while the closing rating menu still takes touches.
            if !panel.waitForExistence(timeout: 5) { toggle.tap() }
            guard panel.waitForExistence(timeout: 10), lit.waitForExistence(timeout: 25), self.settle(app) else { return false }
            if environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL" {
                let fits = lit.frame.minY >= panel.frame.minY - 1 && lit.frame.maxY <= panel.frame.maxY + 1
                print("DULCET PLAYER LYRICS current=\(lit.frame) viewport=\(panel.frame) fully-visible=\(fits)")
                return fits
            }
            return true
        }
        step("up-next", app) {
            let lyrics = app.buttons["dulcet.now-playing.lyrics"].firstMatch
            if app.descendants(matching: .any)["dulcet.lyrics.panel"].firstMatch.exists, lyrics.exists { lyrics.tap() }
            let toggle = app.buttons["dulcet.now-playing.up-next"].firstMatch
            if !app.descendants(matching: .any)["dulcet.upNext"].firstMatch.exists,
               toggle.waitForExistence(timeout: 3) { toggle.tap() }
            guard app.descendants(matching: .any)["dulcet.upNext"].firstMatch.waitForExistence(timeout: 10), self.settle(app) else { return false }
            let autoplay = app.switches["dulcet.upNext.autoplay.toggle"].firstMatch
            guard autoplay.waitForExistence(timeout: 5), autoplay.isHittable,
                  let value = autoplay.value as? String, ["0", "1"].contains(value) else { return false }
            // Match the existing proof's native-switch hit point, then restore the fixture's
            // preference so the following photographs retain their original state.
            let hit = autoplay.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 0.5))
                .withOffset(CGVector(dx: -24, dy: 0))
            hit.tap()
            guard self.waitFor(timeout: 8, { (autoplay.value as? String) == (value == "1" ? "0" : "1") }) else { return false }
            if value == "1" { self.shoot("up-next-autoplay-off", app) }
            hit.tap()
            guard self.waitFor(timeout: 8, { (autoplay.value as? String) == value }) else { return false }
            if value == "0" { self.shoot("up-next-autoplay-off", app) }
            print("DULCET PLAYER AX autoplay=switch value=\(value) toggle-and-restore=passed identifier=dulcet.upNext.autoplay.toggle")
            return true
        }
            if compact {
                step("up-next-edit", app) {
                    let edit = app.buttons["dulcet.upNext.edit"].firstMatch
                    guard edit.waitForExistence(timeout: 5) else { return false }
                    edit.tap()
                    if environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL" {
                        let remove = app.buttons["dulcet.upNext.remove.0"].firstMatch
                        let move = app.buttons["dulcet.upNext.move-down.0"].firstMatch
                        guard remove.waitForExistence(timeout: 5), remove.isHittable, move.isHittable else { return false }
                        let moveUp = app.buttons["dulcet.upNext.move-up.0"].firstMatch
                        guard moveUp.exists, !moveUp.isEnabled else { return false }
                        print("DULCET PLAYER AX edit remove=visible move-down=visible move-up=disabled full-width-row=true")
                    }
                    return self.settle(app)
                }
                let done = app.buttons["dulcet.upNext.edit"].firstMatch
                if done.exists { done.tap() }
            }
            closePlayer(in: app)
            step("player-second-artwork", app) {
                guard self.openAlbum("Player Color Study", in: app, compact: compact),
                      app.buttons["dulcet.album.play"].firstMatch.waitForExistence(timeout: 10) else { return false }
                app.buttons["dulcet.album.play"].firstMatch.tap()
                let bar = app.buttons["dulcet.mini-player.open"].firstMatch
                guard self.waitFor(timeout: 15, { bar.label.contains("Amber Evening") }) else { return false }
                let miniPause = app.buttons["dulcet.mini-player.play-pause"].firstMatch
                // The label can lag the play tap; a track left running ended during a slow runner's shots.
            if self.waitFor(timeout: 5, { miniPause.label == "Pause" }) { miniPause.tap() }
                bar.tap()
                return app.staticTexts["dulcet.now-playing.title"].firstMatch.waitForExistence(timeout: 10)
                    && self.freezePlayer(at: 16.25, duration: 60, in: app) && self.settle(app, seconds: 2)
            }
            // The one-track album leaves nothing upcoming; with AutoPlay off Up Next is empty.
            step("up-next-empty", app) {
                let toggle = app.buttons["dulcet.now-playing.up-next"].firstMatch
                if !app.descendants(matching: .any)["dulcet.upNext"].firstMatch.exists,
                   toggle.waitForExistence(timeout: 3) { toggle.tap() }
                let autoplay = app.switches["dulcet.upNext.autoplay.toggle"].firstMatch
                if autoplay.waitForExistence(timeout: 5), (autoplay.value as? String) == "1" {
                    autoplay.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 0.5))
                        .withOffset(CGVector(dx: -24, dy: 0)).tap()
                }
                // The list's own identifier covers the empty label's, so this finds the words.
                return app.staticTexts["Nothing Up Next"].firstMatch.waitForExistence(timeout: 10)
                    && self.settle(app)
            }
            closePlayer(in: app)
            if compact, environment["DULCET_DESIGN_TOUR_SCREENS"]?.contains("mini-player-buffering") == true {
                app.terminate()
                app.launchArguments += ["-dulcet-capture-mini-buffering"]
                launchInInteractionScope(app)
                step("mini-player-buffering", app) {
                    guard self.awaitConnection(in: app, compact: compact),
                          self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
                    let play = app.buttons["dulcet.album.play"].firstMatch
                    guard play.waitForExistence(timeout: 10) else { return false }
                    play.tap()
                    let bar = app.buttons["dulcet.mini-player.open"].firstMatch
                    guard bar.waitForExistence(timeout: 20), self.waitFor(timeout: 10, { bar.label.contains("Buffering") }) else { return false }
                    if app.scrollViews.firstMatch.exists {
                        app.scrollViews.firstMatch.swipeDown()
                        app.scrollViews.firstMatch.swipeDown()
                    }
                    print("DULCET PLAYER MINI buffering evidence=presentation-projection engine=unchanged")
                    return self.settle(app)
                }
            }
            return
        }

        step("listen-now", app) {
            self.openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact)
                && app.descendants(matching: .any)["dulcet.listenNow"].firstMatch.waitForExistence(timeout: 20)
                && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30) && self.settle(app)
        }
        step("connection-connected", app) {
            // At accessibility sizes Sign Out is a whole screen down and has no row yet; the
            // status row at the top says the account is connected just as well.
            self.openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact)
                && (app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Connected to'")).firstMatch.waitForExistence(timeout: 20)
                    || app.buttons["Sign Out"].firstMatch.exists)
                && self.settle(app)
        }
        // The signed-in account offers its Connections page as a row, like Playback.
        let connectionsRow = app.buttons["dulcet.account.connections"].firstMatch
        step("connections-entry", app) {
            guard self.revealSettingsControl(connectionsRow, in: app, searchingDown: true) else { return false }
            // At accessibility sizes the reveal can stop with the two-line row under the
            // Account bar (run 41583029496): the photograph cut it and the tap hit the bar.
            // Drag slowly by the covered height; a fling at the top would pull the sheet.
            let bar = app.navigationBars["Account"].firstMatch
            let form = app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch
            for _ in 0..<3 where bar.exists && connectionsRow.frame.minY < bar.frame.maxY + 8 {
                let covered = min(bar.frame.maxY + 24 - connectionsRow.frame.minY, form.frame.height * 0.4)
                let start = form.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))
                start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: 0, dy: covered)),
                            withVelocity: .slow, thenHoldForDuration: 0.3)
            }
            return connectionsRow.isHittable
                && (!bar.exists || connectionsRow.frame.minY >= bar.frame.maxY) && self.settle(app)
        }
        step("connections", app) {
            guard connectionsRow.exists, connectionsRow.isHittable else { return false }
            connectionsRow.tap()
            return app.navigationBars["Connections"].firstMatch.waitForExistence(timeout: 10)
                && app.textFields["dulcet.connections.https-address"].firstMatch.waitForExistence(timeout: 15)
                && self.settle(app)
        }
        // Back inside the same Account stack before the settings photographs. The pushed
        // Connections page has no Account bar or close button, so openDestination alone
        // cannot tell where it is; run 41583029496 left the sheet and lost every settings
        // and library step. Use the page's own back button first.
        let connectionsBar = app.navigationBars["Connections"].firstMatch
        if connectionsBar.exists {
            let back = [connectionsBar.buttons["BackButton"].firstMatch, connectionsBar.buttons.element(boundBy: 0)]
                .first(where: { $0.exists && $0.isHittable })
            back?.tap()
            _ = app.navigationBars["Account"].firstMatch.waitForExistence(timeout: 10)
        }
        _ = openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact)
        // Playback and Downloads & Storage are rows on the Account page that push their own
        // pages, as Settings does; the quality picker and storage switches live on those pages.
        func openAccountPage(_ row: String, title: String) -> Bool {
            guard openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact) else { return false }
            let link = app.buttons[row].firstMatch
            guard revealSettingsControl(link, in: app, searchingDown: true), link.isHittable else { return false }
            link.tap()
            return app.navigationBars[title].firstMatch.waitForExistence(timeout: 10)
        }
        step("settings-quality", app) {
            guard openAccountPage("dulcet.account.playback", title: "Playback") else { return false }
            let quality = app.buttons["dulcet.streaming-quality.unmetered"].firstMatch
            let form = app.descendants(matching: .any)["dulcet.settings.playback"].firstMatch
            return quality.waitForExistence(timeout: 10)
                && self.scrollIntoView(quality, in: app, scrollContainer: form) && self.settle(app)
        }
        step("quality-options", app) {
            let choice = app.buttons["dulcet.streaming-quality.unmetered"].firstMatch
            guard choice.exists, choice.isHittable else { return false }
            choice.tap()
            return app.buttons["96 kbps"].firstMatch.waitForExistence(timeout: 10) && self.settle(app)
        }
        dismissOverlay(in: app)
        step("settings-storage", app) {
            guard openAccountPage("dulcet.account.downloadsStorage", title: "Downloads & Storage") else { return false }
            let page = app.descendants(matching: .any)["dulcet.settings.downloadsStorage"].firstMatch
            let automatic = app.switches["dulcet.offline.automaticDownloads"].firstMatch
            return automatic.waitForExistence(timeout: 10)
                && self.scrollIntoView(automatic, in: app, verticalMargin: 16, scrollContainer: page) && self.settle(app)
        }
        // Leave the pushed page for the Account page, whose close button the next
        // destination uses to dismiss the sheet.
        _ = openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact)

        // Library root: the personal library (Playlists, Downloaded, Favorites, pins). The
        // catalog shelves (Recently Added, Most Played) live on Browse.
        step("library", app) {
            guard self.openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact) else { return false }
            return app.buttons["dulcet.reader.section.playlists"].firstMatch.waitForExistence(timeout: 30)
                && self.settle(app)
        }
        // Phone Home exposes two full-list links even when their shelves are empty. Regular
        // widths also expose Recently Added's See All button. Photograph the real list page,
        // including its empty state, rather than requiring this synthetic corpus to fill it.
        // Browse ends with the Recently Added and Most Played shelves; each See All opens its full
        // list. Recently Played has no full-list page any more (Listen Now's Recent shelf covers it).
        let homeLists = [("recentlyAdded", "Recently Added", "recently-added"), ("mostPlayed", "Most Played", "most-played")]
        for (row, title, screen) in homeLists {
            step(screen, app) {
                guard self.openDestination("Browse", sidebar: "dulcet.sidebar.browse", in: app, compact: compact) else { return false }
                let link = app.buttons["dulcet.reader.home.\(row).all"].firstMatch
                // The shelves sit below Browse's section rows; a lazy list makes them only when scrolled near.
                _ = app.buttons["dulcet.reader.section.albums"].firstMatch.waitForExistence(timeout: 30)
                for _ in 0..<8 where !link.exists { app.swipeUp() }
                guard link.waitForExistence(timeout: 10), self.scrollIntoView(link, in: app),
                      self.openSectionLink(link, in: app) else { return false }
                return app.navigationBars[title].firstMatch.waitForExistence(timeout: 15)
                    && self.settle(app, seconds: 2)
            }
        }
        if !compact {
            step("sidebar-albums", app) {
                self.openSection("albums", in: app, compact: false)
                    && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
                    && self.settle(app)
            }
        }
        for section in ["albums", "artists", "genres", "favourites"] {
            step(section, app) {
                let row = section == "favourites" ? "dulcet.reader.track" : "dulcet.library.\(section == "albums" ? "album" : section == "artists" ? "artist" : "genre")"
                return self.openSection(section, in: app, compact: compact)
                    && app.buttons[row].firstMatch.waitForExistence(timeout: 30) && self.settle(app, seconds: 2)
            }
        }
        step("album-sort", app) {
            guard self.openSection("albums", in: app, compact: compact) else { return false }
            // Sort and filter live in the navigation bar's Sort By menu.
            let sort = app.buttons["dulcet.library.albums.options"].firstMatch
            guard sort.waitForExistence(timeout: 10) else { return false }
            sort.tap()
            // The menu holds Sort By and Filter submenus (run 41695770448); open Sort By.
            let sortBy = app.buttons["dulcet.library.albums.sort"].firstMatch
            if sortBy.waitForExistence(timeout: 5) { sortBy.tap() }
            return app.buttons["Artist"].firstMatch.waitForExistence(timeout: 10) && self.settle(app)
        }
        if app.buttons["Done"].firstMatch.exists { app.buttons["Done"].firstMatch.tap() }
        dismissOverlay(in: app)
        step("album-menu", app) {
            guard self.openSection("albums", in: app, compact: compact) else { return false }
            let album = app.buttons.matching(identifier: "dulcet.library.album")
                .matching(NSPredicate(format: "label BEGINSWITH 'Threshold Boundary'")).firstMatch
            guard app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 20),
                  self.scrollIntoView(album, in: app) else { return false }
            let offered = app.buttons.matching(NSPredicate(format: "label == 'Shuffle'" )).firstMatch
            for _ in 0..<2 {
                _ = self.settle(app, seconds: 0.8)
                // Press the artwork rather than XCTest's inferred activation point, which can
                // land on a clipped caption near the bottom of the large-text grid.
                let visible = album.frame.intersection(self.contentViewport(in: app))
                guard !visible.isNull, visible.height >= 44 else { return false }
                app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: visible.midX, dy: visible.midY)).press(forDuration: 1.2)
                if offered.waitForExistence(timeout: 5) {
                    guard self.settle(app) else { return false }
                    if ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL" {
                        let more = app.cells.buttons.matching(NSPredicate(format: "label == %@", "More")).firstMatch
                        XCTAssertTrue(more.waitForExistence(timeout: 5), "The album's secondary actions must remain available")
                        print("DULCET ALBUM MENU GEOMETRY window=\(app.frame) more=\(more.frame) hittable=\(more.isHittable)")
                        XCTAssertTrue(app.frame.contains(more.frame),
                            "The complete album More action must fit at accessibility XXXL: \(more.frame) in \(app.frame)")
                        XCTAssertTrue(more.isHittable, "The album More action must be tappable at accessibility XXXL")
                        // Native action collections can extend beyond their clipping hosts.
                        // Intersect the containing ancestors, not only the collection or window.
                        let ancestors = app.otherElements.containing(.button, identifier: "More")
                            .allElementsBoundByIndex.map(\.frame).filter { !$0.isEmpty }
                        XCTAssertFalse(ancestors.isEmpty, "The native album action hosts must be observable")
                        let viewport = ancestors.reduce(app.frame) { $0.intersection($1) }
                        print("DULCET ALBUM ACTION VIEWPORT \(viewport) ancestors=\(ancestors) more=\(more.frame)")
                        if !viewport.contains(more.frame) { print("DULCET ALBUM MENU HIERARCHY\n\(app.debugDescription)") }
                        XCTAssertTrue(viewport.contains(more.frame),
                            "The complete album More action must fit inside every native clipping host: \(more.frame) in \(viewport)")
                        // Check the source and its adjacent row after the native lift:
                        // unlimited text must remain within its measured tile height.
                        let nextAlbum = app.buttons.matching(identifier: "dulcet.library.album")
                            .matching(NSPredicate(format: "label BEGINSWITH %@", "Zephyr Collected")).firstMatch
                        for row in [album, nextAlbum] where row.exists {
                            let captions = row.staticTexts.allElementsBoundByIndex
                            XCTAssertFalse(captions.isEmpty, "Lifted album captions must remain observable")
                            let rowFrame = row.frame
                            for caption in captions {
                                print("DULCET ALBUM CAPTION row=\(row.label) tile=\(rowFrame) text=\(caption.label) frame=\(caption.frame)")
                                XCTAssertLessThanOrEqual(caption.frame.maxY, rowFrame.maxY + 1,
                                    "The native album preview must include its complete caption inside the row")
                            }
                        }
                        if nextAlbum.exists {
                            let lastCaption = album.staticTexts.allElementsBoundByIndex.map(\.frame.maxY).max()
                            let nextTitle = nextAlbum.staticTexts["Zephyr Collected"].firstMatch
                            if let lastCaption, nextTitle.exists {
                                XCTAssertLessThanOrEqual(lastCaption, nextTitle.frame.minY,
                                    "An album's caption must not overlap the following album title while its native menu is open")
                            }
                        }
                    }
                    return true
                }
            }
            return false
        }
        dismissOverlay(in: app)
        step("artist-menu", app) {
            guard self.openSection("artists", in: app, compact: compact) else { return false }
            let artist = app.buttons["dulcet.library.artist"].firstMatch
            guard artist.waitForExistence(timeout: 20), self.scrollIntoView(artist, in: app) else { return false }
            _ = self.settle(app, seconds: 0.8)
            artist.press(forDuration: 1.2)
            // Artist summaries need not carry a playable track query. Their native menu
            // must keep its marking actions directly available in that case.
            let offered = app.cells.buttons.matching(
                NSPredicate(format: "label IN %@", ["Shuffle", "Add to Favorites", "Remove from Favorites"])).firstMatch
            return offered.waitForExistence(timeout: 10) && self.settle(app)
        }
        dismissOverlay(in: app)
        step("genre", app) {
            guard self.openSection("genres", in: app, compact: compact) else { return false }
            let genre = app.buttons["dulcet.library.genre"].firstMatch
            guard genre.waitForExistence(timeout: 20), self.scrollIntoView(genre, in: app) else { return false }
            genre.tap()
            // The genre's name is the large navigation title; its Play button marks the page.
            return app.buttons["dulcet.genre.play"].firstMatch.waitForExistence(timeout: 15) && self.settle(app)
        }
        step("album", app) { self.openAlbum("Threshold Boundary", in: app, compact: compact) && self.settle(app) }
        step("artist", app) {
            self.openArtist("Dulcet Fixtures", in: app, compact: compact)
                // An artist opens with Play and Shuffle, as an album and a playlist do; Favorite
                // and the other marks are in the toolbar's More, as an album's are.
                && app.buttons["dulcet.artist.play"].firstMatch.waitForExistence(timeout: 20)
                && app.buttons["dulcet.artist.shuffle"].firstMatch.exists
                && app.buttons["dulcet.artist.more"].firstMatch.exists
                && self.settle(app)
        }
        if environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL" {
            step("artist-discography", app) {
                // The artist's large header alone does not exercise its album tiles.
                // Verify the owning artist before scrolling to the actual discography.
                let title = app.staticTexts["dulcet.artist.title"].firstMatch
                guard title.waitForExistence(timeout: 10), title.label == "Dulcet Fixtures",
                      app.buttons["dulcet.artist.play"].firstMatch.exists else { return false }
                // The tiles sit below Top Songs, which at this size is taller than the screen,
                // so the lazy page has not built them yet: scroll first, then expect them.
                let album = app.buttons["dulcet.library.album"].firstMatch
                return self.scrollIntoView(album, in: app)
                    && album.exists
                    && self.settle(app)
            }
        }

        // Now Playing, playing: Threshold Boundary's first track carries synced lyrics.
        step("now-playing", app) {
            guard self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
            let play = app.buttons["dulcet.album.play"].firstMatch
            guard play.waitForExistence(timeout: 10) else { return false }
            play.tap()
            let bar = app.buttons["dulcet.mini-player.open"].firstMatch
            guard bar.waitForExistence(timeout: 20), self.waitFor(timeout: 20, { bar.label.contains("Twenty Nine Seconds") }) else {
                return false
            }
            // The play glyph turns into pause with a symbol transition; a shot taken as the label
            // changed caught it half drawn (round 11 iPad mini-player).
            _ = self.settle(app)
            self.shoot("mini-player", app)
            bar.tap()
            let title = app.staticTexts["dulcet.now-playing.title"].firstMatch
            return title.waitForExistence(timeout: 10) && self.settle(app, seconds: 2)
        }
        step("lyrics", app) {
            let toggle = app.buttons["dulcet.now-playing.lyrics"].firstMatch
            guard toggle.waitForExistence(timeout: 10) else { return false }
            toggle.tap()
            let lit = app.staticTexts["dulcet.lyrics.line.current"].firstMatch
            return app.descendants(matching: .any)["dulcet.lyrics.panel"].firstMatch.waitForExistence(timeout: 10)
                && lit.waitForExistence(timeout: 25) && self.settle(app)
        }
        step("up-next", app) {
            let lyrics = app.buttons["dulcet.now-playing.lyrics"].firstMatch
            if app.descendants(matching: .any)["dulcet.lyrics.panel"].firstMatch.exists, lyrics.exists { lyrics.tap() }
            let toggle = app.buttons["dulcet.now-playing.up-next"].firstMatch
            if !app.descendants(matching: .any)["dulcet.upNext"].firstMatch.exists,
               toggle.waitForExistence(timeout: 3) { toggle.tap() }
            return app.descendants(matching: .any)["dulcet.upNext"].firstMatch.waitForExistence(timeout: 10)
                && self.settle(app)
        }
        closePlayer(in: app)
        // Paused, from the now-playing bar, for the rest of the tour: the simulator's audio is the host's.
        let pause = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        if pause.waitForExistence(timeout: 3), pause.label == "Pause", self.playerElementIsHittable(pause) { pause.tap() }

        step("playlists", app) {
            self.openPlaylists(in: app, compact: compact)
                && app.buttons.matching(identifier: "dulcet.library.playlist").firstMatch.waitForExistence(timeout: 30)
                && self.settle(app)
        }
        step("playlist-menu", app) {
            let row = app.buttons.matching(identifier: "dulcet.library.playlist")
                .matching(NSPredicate(format: "label BEGINSWITH %@", Self.playlistName)).firstMatch
            guard row.waitForExistence(timeout: 20), self.scrollIntoView(row, in: app) else { return false }
            _ = self.settle(app, seconds: 0.8)
            row.press(forDuration: 1.2)
            // At accessibility sizes secondary actions, including Delete, live inside More.
            // Both playback actions must be present directly in the native menu.
            let play = app.cells.buttons.matching(NSPredicate(format: "label == 'Play'")).firstMatch
            let shuffle = app.cells.buttons.matching(NSPredicate(format: "label == 'Shuffle'")).firstMatch
            return play.waitForExistence(timeout: 10) && shuffle.exists && self.settle(app)
        }
        dismissOverlay(in: app)
        step("playlist", app) {
            let row = app.buttons.matching(identifier: "dulcet.library.playlist")
                .matching(NSPredicate(format: "label BEGINSWITH %@", Self.playlistName)).firstMatch
            guard row.waitForExistence(timeout: 20), self.scrollIntoView(row, in: app) else { return false }
            row.tap()
            let title = app.staticTexts["dulcet.playlist.title"].firstMatch
            let reached = title.waitForExistence(timeout: 10)
                && app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 20)
                && self.settle(app)
            if reached {
                XCTAssertEqual(app.navigationBars.staticTexts.matching(identifier: Self.playlistName).count, 0,
                               "The playlist's header title must appear only once at rest")
                let shuffle = app.buttons["dulcet.playlist.shuffle"].firstMatch
                print("DULCET PLAYLIST LAYOUT shuffle=\(shuffle.frame)")
                XCTAssertLessThan(shuffle.frame.height, 110,
                                  "Shuffle must remain a single readable row, never a stack of letters")
                XCTAssertGreaterThan(shuffle.frame.width, 100,
                                     "Shuffle must have room for its whole label")
            }
            return reached
        }
        step("playlist-edit", app) {
            // Edit is a toolbar button now, always on screen: nothing to scroll to.
            let edit = app.buttons["dulcet.playlist.edit"].firstMatch
            guard edit.waitForExistence(timeout: 10) else { return false }
            let done = app.buttons["dulcet.playlist.done"].firstMatch
            for _ in 0..<2 {
                _ = self.settle(app, seconds: 0.8)
                edit.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
                if done.waitForExistence(timeout: 5) { return self.settle(app) }
            }
            return false
        }
        if app.buttons["dulcet.playlist.done"].firstMatch.exists { app.buttons["dulcet.playlist.done"].firstMatch.tap() }
        step("playlist-more", app) {
            // More is in the toolbar now, always on screen: nothing to scroll to.
            let more = app.buttons["dulcet.playlist.more"].firstMatch
            guard more.waitForExistence(timeout: 10) else { return false }
            // A tap on a list still decelerating from the reveal's swipe only stops the list
            // (run 41695770448: More tapped 1.4 s after the swipe, no menu).
            let delete = app.buttons["Delete Playlist"].firstMatch
            var opened = false
            for _ in 0..<2 where !opened {
                _ = self.settle(app, seconds: 1.5)
                more.tap()
                opened = delete.waitForExistence(timeout: 8)
            }
            let reached = opened && self.settle(app)
            if reached {
                let bounds = app.windows.firstMatch.frame
                print("DULCET PLAYLIST ACTION MARGINS delete=\(delete.frame) window=\(bounds)")
                XCTAssertGreaterThanOrEqual(delete.frame.minX, bounds.minX + 8,
                                            "Playlist actions must stay inside the screen margins")
                XCTAssertLessThanOrEqual(delete.frame.maxX, bounds.maxX - 8,
                                         "Playlist actions must stay inside the screen margins")
            }
            return reached
        }
        step("playlist-delete-confirmation", app) {
            let delete = app.buttons["Delete Playlist"].firstMatch
            guard delete.waitForExistence(timeout: 5) else { return false }
            // At accessibility sizes the menu is taller than its visible panel, and Delete, its
            // last item, reports a frame below the panel's clipped edge (run 44187812681:
            // y 618-804 under a panel ending near 580), so a tap there lands on the page and
            // closes the menu. Scroll the menu itself to the end first.
            if environment["DULCET_DESIGN_TOUR_TEXT_SIZE"]?.hasPrefix("UICTContentSizeCategoryAccessibility") == true {
                let window = app.windows.firstMatch.frame
                let start = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: window.midX, dy: window.maxY * 0.45))
                let end = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: window.midX, dy: window.maxY * 0.1))
                start.press(forDuration: 0.05, thenDragTo: end)
                _ = self.settle(app, seconds: 1)
            }
            guard self.tapNativeMenuAction("Delete Playlist", in: app) else { return false }
            return app.alerts.firstMatch.waitForExistence(timeout: 10)
                && app.alerts.buttons["Cancel"].firstMatch.exists && self.settle(app)
        }
        if app.alerts.buttons["Cancel"].firstMatch.exists { app.alerts.buttons["Cancel"].firstMatch.tap() }
        step("playlist-rename", app) {
            let more = app.buttons["dulcet.playlist.more"].firstMatch
            guard more.waitForExistence(timeout: 10) else { return false }
            more.tap()
            let rename = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Rename'")).firstMatch
            guard rename.waitForExistence(timeout: 5) else { return false }
            guard self.tapNativeMenuAction(rename.label, in: app) else { return false }
            return app.alerts.textFields.firstMatch.waitForExistence(timeout: 10) && self.settle(app)
        }
        if app.buttons["Cancel"].firstMatch.exists { app.buttons["Cancel"].firstMatch.tap() }
        step("playlist-create", app) {
            guard self.openPlaylists(in: app, compact: compact) else { return false }
            let new = app.buttons["dulcet.playlists.new"].firstMatch
            guard new.waitForExistence(timeout: 10), self.scrollIntoView(new, in: app) else { return false }
            new.tap()
            return app.alerts.textFields.firstMatch.waitForExistence(timeout: 10) && self.settle(app)
        }
        step("playlist-create-filled", app) {
            let field = app.alerts.textFields.firstMatch
            guard field.waitForExistence(timeout: 5) else { return false }
            field.tap()
            field.typeText("Evening Mix")
            return (field.value as? String) == "Evening Mix" && self.settle(app)
        }
        if app.buttons["Cancel"].firstMatch.exists { app.buttons["Cancel"].firstMatch.tap() }
        searchScreens(app, compact: compact)
        step("track-menu", app) {
            guard self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
            let track = app.buttons["dulcet.reader.track"].firstMatch
            guard track.waitForExistence(timeout: 20), self.scrollIntoView(track, in: app) else { return false }
            // The row's More button opens the same actions a person finds there.
            let more = app.buttons["dulcet.track.more"].firstMatch
            guard more.waitForExistence(timeout: 10) else { return false }
            _ = self.settle(app, seconds: 0.8)
            more.tap()
            return self.waitFor(timeout: 8) { self.addToPlaylistItem(in: app).exists } && self.settle(app)
        }
        step("playlist-add", app) {
            let add = self.addToPlaylistItem(in: app)
            guard add.waitForExistence(timeout: 5) else { return false }
            add.tap()
            return app.buttons["dulcet.addToPlaylist.playlist"].firstMatch.waitForExistence(timeout: 15) && self.settle(app)
        }
        if app.buttons["Cancel"].firstMatch.exists { app.buttons["Cancel"].firstMatch.tap() }
        offlineScreens(app, server: server, compact: compact, textSize: environment["DULCET_DESIGN_TOUR_TEXT_SIZE"])
        // connections-entry and connections add two shots to every width.
        let discographyShot = environment["DULCET_DESIGN_TOUR_TEXT_SIZE"] == "UICTContentSizeCategoryAccessibilityXXXL" ? 1 : 0
        XCTAssertEqual(shotNumber, (compact ? 44 : 45) + discographyShot, "The connected tour must photograph every requested destination and overlay")
        print("DULCET DESIGN TOUR done shots=\(shotNumber)")
    }

    /// "Add to Playlist…" in an open track menu, by identifier or, inside a menu section, by label.
    @MainActor
    private func addToPlaylistItem(in app: XCUIApplication) -> XCUIElement {
        let byID = app.buttons["dulcet.track.addToPlaylist"].firstMatch
        return byID.exists ? byID : app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Add to Playlist'")).firstMatch
    }

    @MainActor
    private func withoutIdleWaits(_ app: XCUIApplication, _ body: @escaping () -> Void) {
        let selector = NSSelectorFromString("_performWithInteractionOptions:block:")
        guard let method = class_getInstanceMethod(type(of: app), selector),
              let encoding = method_getTypeEncoding(method).map({ String(cString: $0) }),
              encoding.filter({ !$0.isNumber }) == "v@:I@?" else {
            print("DULCET ACCOUNT STATES interaction scope unavailable; using ordinary idle waits")
            body()
            return
        }
        typealias Perform = @convention(c) (AnyObject, Selector, UInt32, @convention(block) () -> Void) -> Void
        let perform = unsafeBitCast(method_getImplementation(method), to: Perform.self)
        perform(app, selector, 3, body)
    }

    /// XCTest stores these options on both XCUIApplication and its current process. A relaunch
    /// keeps the application's value but creates a process with ordinary waits. Re-entering the
    /// active scope after launch applies its options to that new process too; the nested scope
    /// restores the outer value, and the outer scope restores ordinary waits when the proof ends.
    @MainActor
    private func launchInInteractionScope(_ app: XCUIApplication) {
        app.launch()
        withoutIdleWaits(app) {}
    }

    // MARK: - Steps and shots

    /// Runs one screen: reach it, then photograph it whether or not it was reached.
    @MainActor
    private func enableReduceTransparency() -> Bool {
        if UIAccessibility.isReduceTransparencyEnabled {
            print("DULCET ACCESSIBILITY reduceTransparency=true evidence=UIAccessibility")
            return true
        }
        let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
        settings.launch()
        for _ in 0..<8 {
            if settings.navigationBars["Settings"].firstMatch.exists { break }
            let back = settings.navigationBars.buttons.firstMatch
            if !back.exists { break }
            back.tap()
        }
        func setting(_ title: String) -> XCUIElement {
            settings.descendants(matching: .any).matching(NSPredicate(format: "label == %@", title)).firstMatch
        }
        func revealSetting(_ element: XCUIElement) -> Bool {
            for _ in 0..<8 {
                if element.exists && element.isHittable { return true }
                settings.swipeUp()
            }
            return element.exists && element.isHittable
        }
        let accessibility = setting("Accessibility")
        guard revealSetting(accessibility) else {
            shoot("reduce-transparency-setting-UNREACHED", settings)
            XCTFail("Settings must expose Accessibility: " + settings.debugDescription)
            return false
        }
        accessibility.tap()
        let display = setting("Display & Text Size")
        guard display.waitForExistence(timeout: 10), revealSetting(display) else {
            XCTFail("Accessibility must expose Display & Text Size"); return false
        }
        display.tap()
        let transparency = settings.switches["Reduce Transparency"].firstMatch
        guard transparency.waitForExistence(timeout: 10), revealSetting(transparency) else {
            XCTFail("Display & Text Size must expose Reduce Transparency"); return false
        }
        print("DULCET ACCESSIBILITY before switch=\(transparency.value as? String ?? "unknown") runner=\(UIAccessibility.isReduceTransparencyEnabled)")
        // Native Settings exposes a row wrapper and an actual switch. Activate the switch
        // through XCTest so UIKit can resolve its hit target after navigation settles. A
        // second event is allowed only after observing that the first left the setting off.
        var enabled = transparency.value as? String == "1"
        for attempt in 1...2 where !enabled {
            let thumb = transparency.switches.firstMatch
            if thumb.exists && thumb.isHittable { thumb.tap() }
            else { transparency.tap() }
            enabled = waitFor(timeout: 5) { transparency.value as? String == "1" }
            print("DULCET ACCESSIBILITY reduceTransparency attempt=\(attempt) observed=\(enabled)")
        }
        print("DULCET ACCESSIBILITY after switch=\(transparency.value as? String ?? "unknown") runner=\(UIAccessibility.isReduceTransparencyEnabled)")
        shoot(enabled ? "reduce-transparency-enabled" : "reduce-transparency-setting-UNREACHED", settings)
        XCTAssertTrue(enabled, "The real system setting must be enabled before a labelled capture: " + settings.debugDescription)
        print("DULCET ACCESSIBILITY reduceTransparency=\(enabled) evidence=Settings-switch")
        settings.terminate()
        return enabled
    }

    /// The finite foundation tour asserts each destination before photographing it.
    @MainActor
    private func driveFoundationTour(_ app: XCUIApplication, compact: Bool) {
        let nativeAccount = app.buttons["dulcet.account.open"].firstMatch.exists
            || app.buttons["dulcet.account.close"].firstMatch.exists
        let tabs = app.tabBars.buttons.allElementsBoundByIndex.map(\.label).joined(separator: "|")
        print("DULCET FOUNDATION fixture=navidrome tabs=\(tabs) nativeAccount=\(nativeAccount)")
        func destination(_ title: String, _ identifier: String) -> Bool {
            if nativeAccount { return openDestination(title, sidebar: identifier, in: app, compact: compact) }
            if compact {
                let tab = app.tabBars.buttons[title].firstMatch
                guard tab.waitForExistence(timeout: 10) else { return false }
                tab.tap()
                if title == "Library" { tab.tap() }
                return settle(app)
            }
            let row = app.buttons[identifier].firstMatch
            guard row.waitForExistence(timeout: 10), row.isHittable else { return false }
            row.tap()
            return settle(app)
        }
        step("connection-connected", app) {
            destination("Connection", "dulcet.sidebar.settings")
                && self.awaitConnection(in: app, compact: compact)
        }
        let requestedFoundationScreens = ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR_SCREENS"]?
            .split(separator: " ").map(String.init) ?? []
        if requestedFoundationScreens.contains("connection-sign-out") {
            step("connection-sign-out", app) {
                let form = app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch
                let signOut = app.buttons["dulcet.account.signOut"].firstMatch
                return self.scrollIntoView(signOut, in: app, verticalMargin: 16, scrollContainer: form)
                    && signOut.isHittable && self.settle(app)
            }
            if requestedFoundationScreens == ["connection-sign-out"] { return }
            let playback = app.buttons["dulcet.account.playback"].firstMatch
            guard revealSettingsControl(playback, in: app, searchingDown: false) else { return }
        }
        step("settings-quality", app) {
            if nativeAccount {
                let link = app.buttons["dulcet.account.playback"].firstMatch
                let accountForm = app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch
                guard link.waitForExistence(timeout: 10),
                      self.scrollIntoView(link, in: app, scrollContainer: accountForm),
                      link.isHittable else { return false }
                withoutIdleWaits(app) { link.tap() }
            }
            if nativeAccount, !app.navigationBars["Playback"].firstMatch.waitForExistence(timeout: 5) {
                print("DULCET FOUNDATION playback-link-unacknowledged " + app.debugDescription)
                return false
            }
            let quality = app.buttons["dulcet.streaming-quality.unmetered"].firstMatch
            let form = app.descendants(matching: .any)[nativeAccount ? "dulcet.settings.playback" : "dulcet.account.settingsForm"].firstMatch
            return self.scrollIntoView(quality, in: app, scrollContainer: form)
                && quality.waitForExistence(timeout: 10) && self.settle(app)
        }
        step("settings-storage", app) {
            if nativeAccount {
                guard destination("Connection", "dulcet.sidebar.settings") else { return false }
                let link = app.buttons["dulcet.account.downloadsStorage"].firstMatch
                let accountForm = app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch
                guard link.waitForExistence(timeout: 10),
                      self.scrollIntoView(link, in: app, scrollContainer: accountForm),
                      link.isHittable else { return false }
                withoutIdleWaits(app) { link.tap() }
            }
            let automatic = app.switches["dulcet.offline.automaticDownloads"].firstMatch
            let form = app.descendants(matching: .any)[nativeAccount ? "dulcet.settings.downloadsStorage" : "dulcet.account.settingsForm"].firstMatch
            return form.waitForExistence(timeout: 15)
                && self.scrollIntoView(automatic, in: app, verticalMargin: 16, scrollContainer: form)
                && automatic.waitForExistence(timeout: 10) && self.settle(app)
        }
        if nativeAccount {
            step("settings-storage-rows", app) {
                let form = app.descendants(matching: .any)["dulcet.settings.downloadsStorage"].firstMatch
                return self.scrollIntoView(app.buttons["dulcet.offline.clearCache"].firstMatch, in: app, scrollContainer: form)
                    && app.staticTexts["Streaming Cache"].firstMatch.exists
            }
            let close = app.buttons["dulcet.account.close"].firstMatch
            if close.exists {
                close.tap()
                XCTAssertTrue(close.waitForNonExistence(timeout: 10), "Account must dismiss before visiting the tabs")
                _ = settle(app)
            }
        }
        step("listen-now", app) {
            destination("Listen Now", "dulcet.sidebar.listenNow")
                && app.descendants(matching: .any)["dulcet.listenNow"].firstMatch.waitForExistence(timeout: 20)
                && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
        }
        step("library", app) {
            guard destination("Library", "dulcet.sidebar.library") else { return false }
            return app.buttons[nativeAccount ? "dulcet.reader.section.favourites" : "dulcet.reader.home.recentlyAdded.all"].firstMatch
                .waitForExistence(timeout: 20) || (!nativeAccount && app.buttons["dulcet.reader.section.albums"].firstMatch.exists)
        }
        if nativeAccount {
            step("browse", app) {
                destination("Browse", "dulcet.sidebar.browse")
                    && app.navigationBars["Browse"].firstMatch.waitForExistence(timeout: 15)
                    && app.buttons["dulcet.reader.section.albums"].firstMatch.waitForExistence(timeout: 20)
                    && self.scrollIntoView(app.buttons["dulcet.reader.home.recentlyAdded.all"].firstMatch, in: app)
                    && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
                    && self.scrollIntoView(app.buttons["dulcet.reader.section.albums"].firstMatch, in: app)
            }
            step("browse-shelves", app) {
                self.scrollIntoView(app.buttons["dulcet.reader.home.recentlyAdded.all"].firstMatch, in: app)
                    && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
            }
            step("most-played-rank", app) {
                // The tile combines its caption for VoiceOver. Measure that entire tile,
                // including the visible rank caption, rather than its artwork alone.
                let rankedTile = app.buttons.matching(identifier: "dulcet.library.album")
                    .matching(NSPredicate(format: "label BEGINSWITH %@", "1, ")).firstMatch
                // At accessibility sizes this lazy shelf begins below the instantiated
                // content. Scrolling must create its node before an existence wait can pass.
                guard self.scrollIntoView(rankedTile, in: app),
                      rankedTile.waitForExistence(timeout: 30) else { return false }
                let bars = app.tabBars.firstMatch
                let lowerEdge = bars.exists ? bars.frame.minY : app.windows.firstMatch.frame.maxY
                for _ in 0..<3 where rankedTile.frame.maxY >= lowerEdge - 12 {
                    app.swipeUp()
                    _ = self.settle(app, seconds: 0.6)
                }
                let frame = rankedTile.frame
                return frame.height > 0 && frame.maxY < lowerEdge - 12
            }
        } else {
            print("DULCET FOUNDATION absent=browse reason=ordinary-server-had-no-browse-destination")
        }
        step("albums", app) {
            guard destination(nativeAccount ? "Browse" : "Library", nativeAccount ? "dulcet.sidebar.browse" : "dulcet.sidebar.library") else { return false }
            if !compact && !nativeAccount { return self.tapSidebarSection("albums", in: app)
                && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30) }
            let link = app.buttons["dulcet.reader.section.albums"].firstMatch
            return self.openSectionLink(link, in: app)
                && app.navigationBars[nativeAccount ? "Server Albums" : "Albums"].firstMatch.waitForExistence(timeout: 15)
                && app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30)
        }
        if nativeAccount {
            let options = app.buttons["dulcet.library.albums.options"].firstMatch
            step("album-sort-options", app) {
                guard options.waitForExistence(timeout: 10) else { return false }
                options.tap()
                let sort = app.buttons["Sort By"].firstMatch
                guard sort.waitForExistence(timeout: 5) else { return false }
                sort.tap()
                return app.buttons["Title"].firstMatch.waitForExistence(timeout: 5)
            }
            dismissAlbumOptions(in: app)
            step("album-filter-options", app) {
                guard options.exists else { return false }
                options.tap()
                let filter = app.buttons["Filter"].firstMatch
                guard filter.waitForExistence(timeout: 5) else { return false }
                filter.tap()
                return app.buttons["All"].firstMatch.waitForExistence(timeout: 5)
            }
            dismissAlbumOptions(in: app)
        }
        step("album", app) {
            let tile = app.buttons.matching(identifier: "dulcet.library.album")
                .matching(NSPredicate(format: "label BEGINSWITH %@", "Threshold Boundary")).firstMatch
            let title = app.staticTexts["dulcet.album.title"].firstMatch
            for _ in 0..<3 {
                guard self.scrollIntoView(tile, in: app, scrollContainer: app.scrollViews.firstMatch) else { return false }
                _ = self.settle(app, seconds: 0.5)
                guard self.tapVisibleFrame(tile, in: app) else { return false }
                if title.waitForExistence(timeout: 5), title.label == "Threshold Boundary",
                   app.buttons["dulcet.album.play"].firstMatch.waitForExistence(timeout: 5) {
                    self.shoot("album-arrival", app)
                    if compact {
                        XCTAssertTrue(app.tabBars.buttons["Library"].firstMatch.isHittable,
                                      "An album push must arrive with the full native tab bar expanded")
                    }
                    return true
                }
            }
            return false
        }
        if nativeAccount {
            step("mini-player", app) {
                let play = app.buttons["dulcet.album.play"].firstMatch
                guard self.scrollIntoView(play, in: app) else { return false }
                play.tap()
                return app.buttons["dulcet.mini-player.open"].firstMatch.waitForExistence(timeout: 30)
            }
        }
    }

    /// A cold hosted simulator can outlast the disposable server's first sign-in request.
    /// Retry that specific timeout once before the independent Search interactions.
    @MainActor
    private func retryTimedOutSearchTourConnection(in app: XCUIApplication, compact: Bool) -> Bool {
        let signIn = app.buttons["dulcet.account-connect.primary-action"].firstMatch
        guard app.staticTexts["The server took too long to respond"].firstMatch.exists,
              signIn.exists, signIn.isHittable, signIn.isEnabled else { return false }
        signIn.tap()
        return awaitConnection(in: app, compact: compact)
    }

    @MainActor
    private func driveRound11(_ app: XCUIApplication, compact: Bool, before: Bool, requested: Set<String>) {
        // This reaches the same long track title and leaves a distinct blank end on
        // the Recent Searches row at the largest text size.
        let search = "Threshold"
        if requested.contains("r11-search") || requested.contains("r11-recents") {
            let field = dulcetSearchField(in: app)
            step("r11-search", app) {
                guard openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact),
                      field.waitForExistence(timeout: 10) else { return false }
                field.tap()
                field.typeText(" " + search)
                let typingTip = app.staticTexts.containing(NSPredicate(
                    format: "label CONTAINS[c] %@", "Speed up your typing"
                )).firstMatch
                let continueTyping = app.buttons["Continue"].firstMatch
                if continueTyping.waitForExistence(timeout: 3), continueTyping.isHittable {
                    continueTyping.tap()
                } else if typingTip.exists {
                    // The QuickPath tutorial can leave Search visible in the keyboard's
                    // accessibility tree while intercepting the Search key's touch.
                    app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.95)).tap()
                }
                dismissKeyboard(in: app)
                if app.keyboards.firstMatch.exists, field.isHittable {
                    field.typeText("\n")
                }
                let rows = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "dulcet.search.result."))
                let top = app.buttons["dulcet.search.topResult"].firstMatch
                let hasResults = waitFor(timeout: 20) { rows.firstMatch.exists || top.exists }
                _ = settle(app, seconds: 1)
                XCTAssertEqual(field.value as? String, " " + search)
                XCTAssertEqual(top.exists, !before)
                return hasResults
            }
            step("r11-recents", app) {
                guard field.exists else { return false }
                let clear = [app.buttons["dulcet.search.clearQuery"].firstMatch,
                             field.buttons["Clear text"].firstMatch,
                             app.buttons["Clear text"].firstMatch]
                guard let clear = clear.first(where: { $0.exists && $0.isHittable }) else { return false }
                clear.tap()
                let recent = app.buttons["dulcet.search.recent." + search].firstMatch
                return recent.waitForExistence(timeout: 12) && settle(app)
            }
            let recent = app.buttons["dulcet.search.recent." + search].firstMatch
            if recent.exists {
                let window = app.windows.firstMatch.frame
                app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(
                    dx: window.width * 0.93, dy: recent.frame.midY - window.minY
                )).tap()
                let reopens = waitFor(timeout: 3) { (field.value as? String) == search }
                XCTAssertEqual(reopens, !before, "Recent Searches trailing row tap")
                if !before { shoot("r11-recents-opened", app, includeMetadata: false) }
            }
        }

        if requested.contains("r11-artists") || requested.contains("r11-server-artists") {
            let shortcut = app.buttons["dulcet.myLibrary.artists.browse"].firstMatch
            step("r11-artists", app) {
                guard openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact) else { return false }
                let link = app.buttons["dulcet.myLibrary.section.artists"].firstMatch
                guard openSectionLink(link, in: app),
                      app.buttons["dulcet.library.artist"].firstMatch.waitForExistence(timeout: 15) else { return false }
                XCTAssertEqual(shortcut.exists, !before, "The seeded library has four saved artists")
                return settle(app)
            }
            if !before {
                step("r11-server-artists", app) {
                    guard shortcut.waitForExistence(timeout: 8),
                          shortcut.isHittable || scrollIntoView(shortcut, in: app) else { return false }
                    shortcut.tap()
                    return app.staticTexts["Server Artists"].firstMatch.waitForExistence(timeout: 15)
                        && app.buttons["dulcet.library.artist"].firstMatch.waitForExistence(timeout: 15)
                        && settle(app)
                }
            }
        }

        if requested.contains("r11-favorites") {
            step("r11-favorites", app) {
                guard openSection("favourites", in: app, compact: compact),
                      app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 20) else { return false }
                if !before {
                    XCTAssertTrue(app.buttons["dulcet.favourites.play"].firstMatch.exists)
                    XCTAssertTrue(app.buttons["dulcet.favourites.shuffle"].firstMatch.exists)
                }
                return settle(app)
            }
        }
        if requested.contains("r11-daily-mix") {
            step("r11-daily-mix", app) {
                guard openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact) else { return false }
                let shelf = app.buttons["dulcet.listenNow.dailyMix.all"].firstMatch
                guard scrollIntoView(shelf, in: app) else { return false }
                shelf.tap()
                guard app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 20) else { return false }
                if !before {
                    XCTAssertTrue(app.buttons["dulcet.dailyMix.play"].firstMatch.exists)
                    XCTAssertTrue(app.buttons["dulcet.dailyMix.shuffle"].firstMatch.exists)
                }
                return settle(app, seconds: 1.5)
            }
        }
        if requested.contains("r11-playlist") || requested.contains("r11-paused-before-next") {
            step("r11-playlist", app) {
                guard openPlaylist("Round 11 Mix", in: app, compact: compact) else { return false }
                return settle(app, seconds: 2)
            }
        }
        if requested.contains("r11-paused-before-next"), compact {
            captureRound11PausedSkip(app)
        }
        if requested.contains("r11-now-playing-more") {
            step("r11-now-playing-more", app) {
                guard openAlbum("Elm Sessions", in: app, compact: compact) else { return false }
                let play = app.buttons["dulcet.album.play"].firstMatch
                guard scrollIntoView(play, in: app) else { return false }
                play.tap()
                let mini = app.buttons["dulcet.mini-player.open"].firstMatch
                let transport = app.buttons["dulcet.mini-player.play-pause"].firstMatch
                guard mini.waitForExistence(timeout: 20),
                      waitFor(timeout: 20, { mini.label.contains("Evening Walk") && transport.label == "Pause" }) else { return false }
                transport.tap()
                mini.tap()
                let more = app.buttons["dulcet.now-playing.more"].firstMatch
                guard more.waitForExistence(timeout: 10) else { return false }
                more.tap()
                let add = app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Add to Library")).firstMatch
                let download = app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Download")).firstMatch
                return add.waitForExistence(timeout: 10) && download.waitForExistence(timeout: 10) && settle(app)
            }
        }
    }

    @MainActor
    private func captureRound11PausedSkip(_ app: XCUIApplication) {
        let play = app.buttons["dulcet.playlist.play"].firstMatch
        let transport = app.buttons["dulcet.mini-player.play-pause"].firstMatch
        let mini = app.buttons["dulcet.mini-player.open"].firstMatch
        guard scrollIntoView(play, in: app) else { return XCTFail("Round 11 playback fixture has no Play action") }
        play.tap()
        guard waitFor(timeout: 30, { mini.label.contains("Threshold Signal") && transport.label == "Pause" }) else {
            return XCTFail("Round 11 playback fixture did not start its first track")
        }
        transport.tap()
        guard waitFor(timeout: 10, { transport.label == "Play" }) else { return XCTFail("Fixture did not pause") }
        let board = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let title = board.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS[c] %@", "Threshold Signal")).firstMatch
        let next = board.buttons.matching(NSPredicate(
            format: "label LIKE[c] 'Next*' OR identifier CONTAINS[c] 'NextTrack'"
        )).firstMatch
        // Cover Sheet uses the system media card and is reachable without pressing
        // the hardware lock button. Control Center is the fallback system surface.
        func openSystemSurface(at x: Double) {
            app.coordinate(withNormalizedOffset: CGVector(dx: x, dy: 0.002))
                .press(forDuration: 0.03, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: x, dy: 0.66)))
        }
        openSystemSurface(at: 0.37)
        if !waitFor(timeout: 6, { next.exists && next.isHittable && title.exists }) {
            app.activate()
            openSystemSurface(at: 0.97)
        }
        guard waitFor(timeout: 6, { next.exists && next.isHittable && title.exists }) else {
            print("DULCET R11 simulator media controls unavailable: " + board.debugDescription)
            app.activate()
            return
        }
        shoot("r11-paused-before-next", board, includeMetadata: false)
        next.tap()
        shoot("r11-paused-after-next", board, includeMetadata: false)
        let second = board.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS[c] %@", "Riverside")).firstMatch
        XCTAssertTrue(second.waitForExistence(timeout: 12))
        shoot("r11-paused-next-settled", board, includeMetadata: false)
        app.activate()
    }

    @MainActor
    private func searchScreens(_ app: XCUIApplication, compact: Bool, captureAccessibilitySong: Bool = false) {
        step("search-landing", app) {
            self.openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact)
                && dulcetSearchField(in: app).waitForExistence(timeout: 10) && self.settle(app)
        }
        step("search", app) {
            guard self.openDestination("Search", sidebar: "dulcet.sidebar.search", in: app, compact: compact) else { return false }
            let field = dulcetSearchField(in: app)
            guard field.waitForExistence(timeout: 10) else { return false }
            field.tap()
            field.typeText("Threshold")
            self.dismissKeyboard(in: app)
            guard app.buttons["dulcet.search.result.0"].firstMatch.waitForExistence(timeout: 20) else { return false }
            _ = self.settle(app)
            // Results stand for what the field says: it must not fall back to its placeholder.
            let shown = field.value as? String
            print("DULCET DESIGN TOUR search-field value=\(shown.debugDescription)")
            XCTAssertEqual(shown, "Threshold", "The field must keep the query its results answer")
            return true
        }
        if captureAccessibilitySong {
            step("search-ax-song", app) {
                let rows = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@",
                                                            "dulcet.search.result."))
                let field = app.textFields["dulcet.search.field"].firstMatch
                guard field.exists else { return false }
                let results = app.collectionViews.firstMatch.exists ? app.collectionViews.firstMatch : app.scrollViews.firstMatch
                for _ in 0..<4 {
                    let songs = rows.allElementsBoundByIndex.filter { row in
                        (row.value as? String)?.range(of: #"^\d+:\d{2}"#, options: .regularExpression) != nil
                    }
                    let viewport = self.contentViewport(in: app)
                    let top = max(viewport.minY, field.frame.maxY)
                    if songs.contains(where: {
                        let frame = $0.frame
                        return $0.isHittable && frame.minY >= top && frame.maxY <= viewport.maxY
                    }) {
                        return self.settle(app)
                    }
                    results.swipeUp(velocity: .slow)
                    _ = self.settle(app, seconds: 0.6)
                }
                XCTFail("A full Song row must fit between the inline field and bottom controls")
                return false
            }
        }
        step("search-recents", app) {
            let field = dulcetSearchField(in: app)
            guard field.exists else { return false }
            field.tap(); field.typeText("\n")
            let clear = app.buttons["dulcet.search.clearQuery"].firstMatch
            if clear.exists {
                clear.tap()
            } else {
                field.tap()
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "Threshold".count))
            }
            self.dismissKeyboard(in: app)
            return app.buttons["dulcet.search.recent.Threshold"].firstMatch.waitForExistence(timeout: 15) && self.settle(app)
        }
        step("search-empty", app) {
            let field = dulcetSearchField(in: app)
            guard field.exists else { return false }
            field.tap(); field.typeText("BaselineAbsentQuery75319")
            self.dismissKeyboard(in: app)
            return app.staticTexts["No Results"].firstMatch.waitForExistence(timeout: 20) && self.settle(app)
        }
    }

    @MainActor
    private func step(_ screen: String, _ app: XCUIApplication, _ reach: () -> Bool) {
        let reached = reach()
        shoot(reached ? screen : screen + "-UNREACHED", app)
        if !reached {
            XCTFail("The design tour could not reach \(screen): " + app.debugDescription)
        }
        print("DULCET DESIGN TOUR screen=\(screen) reached=\(reached)")
    }

    @MainActor
    private func shoot(_ screen: String, _ app: XCUIApplication, includeMetadata: Bool = true) {
        shotNumber += 1
        let requested = ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR_SCREENS"]?
            .split(separator: " ").map(String.init) ?? []
        guard requested.isEmpty || requested.contains(screen.replacingOccurrences(of: "-UNREACHED", with: "")) else { return }
        let name = String(format: "%02d-%@", shotNumber, screen)
        if includeMetadata {
            let tabs = app.tabBars.buttons.allElementsBoundByIndex.map(\.label).joined(separator: "|")
            let accessibility = app.staticTexts["dulcet.debug.ui-markers"].firstMatch
            print("DULCET CAPTURE META screen=\(screen) tabs=\(tabs) accessibility=\(accessibility.exists ? accessibility.label : "not-recorded")")
        }
        // Element screenshots use a stale crop rectangle after landscape rotation on Simulator.
        // The screen request preserves the whole iPad display and its orientation metadata.
        // Portrait uses the element request: whole-display capture has stalled after grid navigation.
        let landscape = ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR_ORIENTATION"] == "landscape"
        let screenshot = landscape || screen.hasPrefix("r11-paused-") ? XCUIScreen.main.screenshot() : app.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        // Also straight to the tool's directory: a simulator's test runner writes the host's file
        // system, and the tool need not wait for the result bundle to be finalized.
        if let directory = ProcessInfo.processInfo.environment["DULCET_DESIGN_TOUR_OUT"], !directory.isEmpty {
            try? screenshot.pngRepresentation.write(to: URL(fileURLWithPath: directory).appendingPathComponent(name + ".png"))
        }
    }

    /// Lets artwork and list animations land before a shot, without asserting anything.
    @MainActor
    private func freezePlayer(at seconds: Double, duration: Double, in app: XCUIApplication) -> Bool {
        let transport = app.buttons["dulcet.now-playing.play-pause"].firstMatch
        if transport.label == "Pause" { transport.tap() }
        let slider = app.sliders["Now Playing"].firstMatch
        guard slider.waitForExistence(timeout: 15), slider.isHittable else { return false }
        slider.coordinate(withNormalizedOffset: CGVector(dx: seconds / duration, dy: 0.5)).tap()
        let elapsed = app.staticTexts["Elapsed"].firstMatch
        let matched = waitFor(timeout: 8) { (elapsed.value as? String) == "0:16" && transport.label == "Play" }
        if matched { print("DULCET PLAYER POSITION elapsed=0:16 paused=true duration=\(duration)") }
        return matched
    }

    /// The saved track must remain visible independently of the download index. Preserve the
    /// hierarchy and failed frame if restoration is absent, alongside the elapsed observation.
    private func restoredMiniPlayerSettled(in app: XCUIApplication) -> Bool {
        let started = Date()
        let shown = app.buttons["dulcet.mini-player.open"].firstMatch.waitForExistence(timeout: 30)
        print("DULCET DESIGN TOUR restored-mini-player shown=\(shown) after=\(String(format: "%.1f", Date().timeIntervalSince(started)))s")
        if !shown {
            let description = app.debugDescription
            // The tour preserves its console log after removing the bulky result bundle.
            print("DULCET OFFLINE MISSING MINI PLAYER HIERARCHY BEGIN\n\(description)\nDULCET OFFLINE MISSING MINI PLAYER HIERARCHY END")
            let hierarchy = XCTAttachment(string: description)
            hierarchy.name = "offline-restoration-missing-mini-player-hierarchy"
            hierarchy.lifetime = .keepAlways
            add(hierarchy)
            XCTFail("A saved offline launch must show the restored current track before visiting an album")
        }
        return true
    }

    private func settle(_ app: XCUIApplication, seconds: TimeInterval = 1.2) -> Bool {
        RunLoop.current.run(until: Date().addingTimeInterval(seconds))
        return true
    }

    @MainActor
    private func waitFor(timeout: TimeInterval, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition(), Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        }
        return condition()
    }

    // MARK: - Navigation

    @MainActor
    private func dismissOverlay(in app: XCUIApplication) {
        // Outside the menu and its source, in the navigation/header margin. Do not select a
        // quality/sort option or a destructive menu action merely to dismiss its photograph.
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.02, dy: 0.12)).tap()
        _ = settle(app, seconds: 0.4)
    }

    @MainActor
    private func dismissAlbumOptions(in app: XCUIApplication) {
        let option = app.buttons["Title"].firstMatch
        let filter = app.buttons["Filter"].firstMatch
        for _ in 0..<3 {
            if !option.exists && !filter.exists { break }
            dismissOverlay(in: app)
        }
        _ = option.waitForNonExistence(timeout: 5)
        _ = filter.waitForNonExistence(timeout: 5)
        _ = settle(app, seconds: 0.8)
    }

    /// A first launch waits on Connection while it connects; a saved account opens into its library.
    @MainActor
    private func awaitConnection(in app: XCUIApplication, compact: Bool) -> Bool {
        // Account is a sheet, and its Sign Out row is lazy at accessibility text sizes.
        // The connected status is visible before those lower account actions are realized.
        let connected = app.staticTexts.matching(NSPredicate(
            format: "identifier == %@ AND label BEGINSWITH %@", "dulcet.account-connect.title", "Connected to "
        )).firstMatch
        let status = app.descendants(matching: .any)["dulcet.account.connected"].firstMatch
        let signOut = app.buttons["Sign Out"].firstMatch
        func connectedStateShown() -> Bool { status.exists || connected.exists || signOut.exists }
        if connectedStateShown() { return true }
        var remainingScrolls = 3
        guard openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact) else { return false }
        revealConnectionStatus(in: app, compact: compact, remainingScrolls: &remainingScrolls)
        if signOut.waitForExistence(timeout: 10) || connectedStateShown() { return true }
        let deadline = Date().addingTimeInterval(30)
        repeat {
            // A completed connection can navigate to Listen Now while readiness is observed.
            guard openDestination("Connection", sidebar: "dulcet.sidebar.settings", in: app, compact: compact) else { return false }
            revealConnectionStatus(in: app, compact: compact, remainingScrolls: &remainingScrolls)
            let remaining = max(0, deadline.timeIntervalSince(Date()))
            if signOut.waitForExistence(timeout: min(10, remaining)) || connectedStateShown() { return true }
        } while Date() < deadline
        return false
    }

    /// Connections and credentials can put status below the lazy phone Form's viewport.
    /// Reveal only that named Form; the caller still requires the actual connected control
    /// within its original ten- then thirty-second waits. Keep visible failure actions in view.
    @MainActor
    private func revealConnectionStatus(in app: XCUIApplication, compact: Bool, remainingScrolls: inout Int) {
        guard compact, remainingScrolls > 0,
              !app.buttons["Sign Out"].firstMatch.exists,
              !app.buttons["Try Again"].firstMatch.exists else { return }
        let form = app.collectionViews["dulcet.account.settingsForm"].firstMatch
        guard form.exists else { return }
        form.swipeUp()
        remainingScrolls -= 1
    }

    @MainActor
    private func openDestination(_ tab: String, sidebar: String, in app: XCUIApplication, compact: Bool) -> Bool {
        if tab != "Search" {
            let field = app.searchFields.firstMatch
            let closeSearch = app.buttons["Close"].firstMatch
            if field.exists, closeSearch.exists, closeSearch.isHittable,
               abs(closeSearch.frame.midY - field.frame.midY) < field.frame.height {
                closeSearch.tap()
                guard field.waitForNonExistence(timeout: 10) else { return false }
            } else if !compact, field.exists, field.isHittable {
                field.tap()
                field.typeText("\n")
            }
        }
        if tab == "Connection" {
            if app.navigationBars["Account"].firstMatch.exists,
               app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch.exists { return true }
            let legacySidebar = app.buttons[sidebar].firstMatch
            if !compact, legacySidebar.exists, legacySidebar.isHittable { legacySidebar.tap(); return settle(app) }
            let legacy = app.tabBars.buttons["Connection"].firstMatch
            if legacy.exists { if !legacy.isSelected { legacy.tap() }; return settle(app) }
            let close = app.buttons["dulcet.account.close"].firstMatch
            if close.exists {
                if app.navigationBars["Account"].firstMatch.exists { return true }
                // Return inside the same presented NavigationStack. Dismissing and
                // immediately reopening the sheet needlessly queries two presenters
                // during the system's dismissal transition.
                let backButtons = [app.navigationBars.buttons["Account"].firstMatch,
                                   app.navigationBars.buttons["BackButton"].firstMatch]
                guard let back = backButtons.first(where: { $0.exists && $0.isHittable }) else { return false }
                back.tap()
                return app.navigationBars["Account"].firstMatch.waitForExistence(timeout: 10)
            }
            let account = app.navigationBars.buttons["dulcet.account.open"].firstMatch
            if !account.exists, !app.tabBars.buttons["Connection"].firstMatch.exists {
                let roots = [app.tabBars.buttons["Listen Now"].firstMatch,
                             app.descendants(matching: .any)["dulcet.tab.listenNow"].firstMatch]
                // iPad exposes adaptable tabs outside tabBars. A first tap may restore
                // a retained page; reselect its native tab to reach the account entry.
                for _ in 0..<2 {
                    guard !account.exists,
                          let root = roots.first(where: { $0.exists && $0.isHittable }) else { break }
                    root.tap()
                    if account.waitForExistence(timeout: 5) { break }
                }
            }
            if !account.exists, legacySidebar.exists, legacySidebar.isHittable { legacySidebar.tap(); return settle(app) }
            guard account.waitForExistence(timeout: 10), account.isHittable else { return false }
            account.tap()
            return app.navigationBars["Account"].firstMatch.waitForExistence(timeout: 10)
        }
        let close = app.buttons["dulcet.account.close"].firstMatch
        if close.exists {
            close.tap()
            guard close.waitForNonExistence(timeout: 10) else { return false }
            _ = settle(app, seconds: 1.2)
        } else {
            // The system sheet can still be dismissed by its native drag gesture when its
            // toolbar close control is absent. Drag the header, not the scrolling Form.
            let account = app.navigationBars["Account"].firstMatch
            if account.exists {
                account.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0))
                    .press(forDuration: 0.2, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.98)))
                guard account.waitForNonExistence(timeout: 10) else { return false }
            }
        }
        let nativeTab = app.tabBars.buttons[tab].firstMatch
        if tab == "Search", app.searchFields.firstMatch.exists { return true }
        // The system exposes the same Tab as a Button on phone and a Cell in iPad's sidebar.
        let nativeSidebar = app.descendants(matching: .any)[sidebar.replacingOccurrences(of: "dulcet.sidebar.", with: "dulcet.tab.")].firstMatch
        let legacySidebar = app.descendants(matching: .any)[sidebar].firstMatch
        guard waitFor(timeout: 10, { [nativeTab, nativeSidebar, legacySidebar].contains { $0.exists && $0.isHittable } }) else { return false }
        guard let button = [nativeTab, nativeSidebar, legacySidebar].first(where: { $0.exists && $0.isHittable }) else { return false }
        button.tap()
        if tab == "Library" || tab == "Browse" { button.tap() }
        return waitFor(timeout: 5, {
            (tab == "Search" && app.searchFields.firstMatch.exists) || (button.exists && button.isSelected)
        }) && settle(app, seconds: 1.2)
    }

    @MainActor
    private func tapSidebarSection(_ section: String, in app: XCUIApplication) -> Bool {
        let row = app.descendants(matching: .any)["dulcet.sidebar.section.\(section)"].firstMatch
        guard row.waitForExistence(timeout: 10), row.isHittable else { return false }
        row.tap()
        return true
    }

    @MainActor
    private func openAlbum(_ album: String, in app: XCUIApplication, compact: Bool) -> Bool {
        guard openSection("albums", in: app, compact: compact) else { return false }
        let tile = app.buttons.matching(identifier: "dulcet.library.album")
            .matching(NSPredicate(format: "label BEGINSWITH %@", album)).firstMatch
        // Accessibility sizes use a taller grid. LazyVGrid need not instantiate this last
        // fixture until scrolling reaches it; wait for the grid, then scroll its target in.
        guard app.buttons["dulcet.library.album"].firstMatch.waitForExistence(timeout: 30),
              scrollIntoView(tile, in: app) else { return false }
        let title = app.staticTexts["dulcet.album.title"].firstMatch
        guard tile.exists, scrollIntoView(tile, in: app), tapVisibleFrame(tile, in: app) else { return false }
        return title.waitForExistence(timeout: 15) && waitFor(timeout: 5) { title.label == album }
    }

    /// The artist a person reaches from Library > Artists.
    @MainActor
    private func openArtist(_ artist: String, in app: XCUIApplication, compact: Bool) -> Bool {
        guard openSection("artists", in: app, compact: compact) else { return false }
        let row = app.buttons.matching(identifier: "dulcet.library.artist")
            .matching(NSPredicate(format: "label BEGINSWITH %@", artist)).firstMatch
        guard row.waitForExistence(timeout: 30), scrollIntoView(row, in: app) else { return false }
        row.tap()
        // The page names the artist over its album tiles.
        let title = app.staticTexts["dulcet.artist.title"].firstMatch
        return title.waitForExistence(timeout: 15) && waitFor(timeout: 5) { title.label == artist }
    }

    @MainActor
    private func openSection(_ section: String, in app: XCUIApplication, compact: Bool) -> Bool {
        let personal = section == "favourites" || section == "downloaded"
        guard openDestination(personal ? "Library" : "Browse",
            sidebar: personal ? "dulcet.sidebar.library" : "dulcet.sidebar.browse", in: app, compact: compact) else { return false }
        let link = app.buttons["dulcet.reader.section.\(section)"].firstMatch
        return openSectionLink(link, in: app)
    }

    @MainActor
    private func openPlaylists(in app: XCUIApplication, compact: Bool) -> Bool {
        guard openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact) else { return false }
        let link = app.buttons["dulcet.reader.section.playlists"].firstMatch
        let membershipLink = app.buttons["dulcet.myLibrary.section.playlists"].firstMatch
        return openSectionLink(link.exists ? link : membershipLink, in: app)
    }

    @MainActor
    private func openSectionLink(_ link: XCUIElement, in app: XCUIApplication) -> Bool {
        guard link.waitForExistence(timeout: 15) else { return false }
        for _ in 0..<3 {
            guard scrollIntoView(link, in: app) else { return false }
            _ = settle(app, seconds: 0.6)
            link.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
            if link.waitForNonExistence(timeout: 4) { return settle(app) }
        }
        return false
    }

    @MainActor
    private func closePlayer(in app: XCUIApplication) {
        let close = app.buttons["dulcet.now-playing.close"].firstMatch
        if close.waitForExistence(timeout: 5) { close.tap() } else { app.swipeDown() }
        _ = app.buttons["dulcet.now-playing.close"].firstMatch.waitForNonExistence(timeout: 5)
    }

    @MainActor
    private func dismissKeyboard(in app: XCUIApplication) {
        let keyboard = app.keyboards.firstMatch
        guard keyboard.exists else { return }
        let search = keyboard.buttons["Search"].firstMatch
        let hide = keyboard.buttons["Hide keyboard"].firstMatch
        if search.exists { search.tap() } else if hide.exists { hide.tap() }
        _ = keyboard.waitForNonExistence(timeout: 5)
    }

    @MainActor
    private func revealSettingsControl(_ element: XCUIElement, in app: XCUIApplication, searchingDown: Bool) -> Bool {
        let form = app.descendants(matching: .any)["dulcet.account.settingsForm"].firstMatch
        guard form.waitForExistence(timeout: 10) else { return false }
        for _ in 0..<12 {
            if element.exists, scrollIntoView(element, in: app, verticalMargin: 116, scrollContainer: form) { return true }
            if searchingDown { form.swipeUp() } else { form.swipeDown() }
        }
        return false
    }

    /// Native menu actions can publish a visible frame but no synthesized hit point on
    /// iPad. Resolve their window and button from one snapshot, then send an ordinary tap.
    /// Callers still assert the resulting alert or destination before photography.
    @MainActor
    private func tapNativeMenuAction(_ label: String, in app: XCUIApplication) -> Bool {
        guard let snapshot = try? app.snapshot() else { return false }
        var pending = snapshot.children
        var frames: [CGRect] = []
        while let candidate = pending.popLast() {
            if candidate.elementType == .button, candidate.label == label,
               !candidate.frame.isEmpty, snapshot.frame.contains(candidate.frame) {
                // UIKit can mirror one native action in two accessibility branches.
                // Equal rectangles are one physical target; distinct targets stay an error.
                if !frames.contains(candidate.frame) { frames.append(candidate.frame) }
            }
            pending.append(contentsOf: candidate.children)
        }
        guard frames.count == 1, let frame = frames.first else {
            XCTFail("Native menu action needs one visible target: \(label), frames=\(frames), window=\(snapshot.frame)")
            return false
        }
        app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(
            dx: frame.midX - snapshot.frame.minX, dy: frame.midY - snapshot.frame.minY
        )).tap()
        return true
    }

    /// Use the published viewport geometry when native AX hit-point synthesis is stale.
    /// The caller still observes the destination produced by this ordinary input event.
    @MainActor
    private func tapVisibleFrame(_ element: XCUIElement, in app: XCUIApplication) -> Bool {
        guard let snapshot = try? element.snapshot(), element.isHittable else { return false }
        let visible = snapshot.frame.intersection(contentViewport(in: app))
        guard !visible.isNull, visible.width > 0, visible.height > 0 else { return false }
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: visible.midX - app.frame.minX,
                                 dy: visible.midY - app.frame.minY)).tap()
        return true
    }

    @MainActor
    private func contentViewport(in app: XCUIApplication) -> CGRect {
        var bounds = app.windows.firstMatch.frame
        if let nav = app.navigationBars.allElementsBoundByIndex.first, nav.exists { bounds.origin.y = max(bounds.minY, nav.frame.maxY) }
        let status = app.descendants(matching: .any)["dulcet.reader.status"].firstMatch
        if status.exists { bounds.origin.y = max(bounds.minY, status.frame.maxY) }
        var bottom = app.windows.firstMatch.frame.maxY
        for id in ["dulcet.mini-player", "dulcet.mini-player.open"] {
            let bar = app.descendants(matching: .any)[id].firstMatch
            if bar.exists, bar.frame.height > 0 { bottom = min(bottom, bar.frame.minY) }
        }
        if app.tabBars.firstMatch.exists { bottom = min(bottom, app.tabBars.firstMatch.frame.minY) }
        bounds.size.height = max(0, bottom - bounds.minY)
        return bounds
    }

    @MainActor
    private func scrollIntoView(_ element: XCUIElement, in app: XCUIApplication,
                                verticalMargin: CGFloat = 0, scrollContainer: XCUIElement? = nil) -> Bool {
        let window = app.windows.firstMatch
        let scrolling = scrollContainer ?? app
        // Lazy grids can recycle a tile between `exists` and a separate frame query while a
        // swipe decelerates. A throwing snapshot gives one frame or lets the next swipe retry.
        func frame() -> CGRect? { (try? element.snapshot())?.frame }
        func visible(_ frame: CGRect?) -> Bool {
            guard let frame, !frame.isEmpty, element.isHittable else { return false }
            let bounds = contentViewport(in: app)
            // The first native row can rest directly below the navigation bar. A fixed
            // 100-point exclusion made that reachable row impossible to admit at scroll limits.
            if frame.height > bounds.height {
                let intersection = frame.intersection(bounds)
                return !intersection.isNull && intersection.height >= 80
            }
            return frame.midY >= bounds.minY + verticalMargin && frame.midY <= bounds.maxY - verticalMargin
                && bounds.contains(CGPoint(x: frame.midX, y: frame.midY))
        }
        for _ in 0..<14 {
            let current = frame()
            if visible(current) { return true }
            if scrollContainer == nil {
                let bounds = contentViewport(in: app).insetBy(dx: 30, dy: 20)
                guard bounds.height >= 60 else { return false }
                let downward = current.map { $0.midY < bounds.minY } ?? false
                let top = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: bounds.midX, dy: bounds.minY))
                let bottom = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: bounds.midX, dy: bounds.maxY))
                if downward { top.press(forDuration: 0.05, thenDragTo: bottom) }
                else { bottom.press(forDuration: 0.05, thenDragTo: top) }
            } else if let current, current.midY < window.frame.minY + verticalMargin { scrolling.swipeDown() }
            else { scrolling.swipeUp() }
            _ = settle(app, seconds: 0.6)
        }
        return visible(frame())
    }

    @MainActor
    private func offlineScreens(_ app: XCUIApplication, server: TourServer, compact: Bool, textSize: String?) {
        step("downloads-populated", app) {
            guard self.openAlbum("Threshold Boundary", in: app, compact: compact) else { return false }
            let track = app.buttons["dulcet.reader.track"].firstMatch
            guard track.waitForExistence(timeout: 20), self.scrollIntoView(track, in: app) else { return false }
            // A retake can reuse the real file downloaded by its preceding pass. Its badge is
            // the required state; the menu correctly offers removal instead of Download then.
            if (track.value as? String)?.contains("Downloaded") == true { return self.settle(app) }
            _ = self.settle(app, seconds: 0.8)
            track.press(forDuration: 1.2)
            let download = app.buttons["Download"].firstMatch
            if !download.waitForExistence(timeout: 2) {
                let more = app.buttons["More"].firstMatch
                if more.exists { more.tap() }
            }
            if download.waitForExistence(timeout: 5) { download.tap() }
            else { app.tap(); return false }
            return self.waitFor(timeout: 60) { (track.value as? String)?.contains("Downloaded") == true }
                && self.settle(app)
        }
        // A failed earlier album visit can leave no saved queue to restore. Diagnose that
        // prerequisite directly instead of presenting its empty launch as a restoration result.
        guard app.buttons["dulcet.mini-player.open"].firstMatch.exists else {
            XCTFail("Offline restoration capture requires the preceding real playback and saved current track: " + app.debugDescription)
            return
        }
        // Hold a real outage before saved launch; reachable saved accounts reconnect themselves.
        guard setTourOutage(server.url, enabled: true) else { return }
        defer { _ = setTourOutage(server.url, enabled: false) }
        app.terminate()
        // Preserve the fixture's database and credential namespace across a saved launch.
        // Only the one-shot automatic connection instruction leaves the arguments.
        app.launchArguments.removeAll { $0 == "-dulcet-debug-connect-account" }
        self.launchInInteractionScope(app)
        step("listen-now-offline", app) {
            self.openDestination("Listen Now", sidebar: "dulcet.sidebar.listenNow", in: app, compact: compact)
                && app.staticTexts["Can’t reach your server"].firstMatch.waitForExistence(timeout: 60)
                && app.buttons["Try Again"].firstMatch.exists
                && self.restoredMiniPlayerSettled(in: app) && self.settle(app)
                && self.offlineCatalogueShelvesAbsent(in: app)
        }
        step("device-only-library", app) {
            self.openDestination("Library", sidebar: "dulcet.sidebar.library", in: app, compact: compact)
                && app.descendants(matching: .any)["dulcet.reader.deviceOnly"].firstMatch.waitForExistence(timeout: 20) && self.settle(app)
        }
        step("browse-offline", app) {
            self.openDestination("Browse", sidebar: "dulcet.sidebar.browse", in: app, compact: compact)
                && app.descendants(matching: .any)["dulcet.reader.deviceOnly"].firstMatch.waitForExistence(timeout: 20) && self.settle(app)
        }
        step("downloads-offline", app) {
            self.openAlbum("Threshold Boundary", in: app, compact: compact)
                && self.scrollIntoView(app.buttons["dulcet.reader.track"].firstMatch, in: app)
                && app.buttons["dulcet.reader.track"].firstMatch.waitForExistence(timeout: 15) && self.settle(app)
        }
    }

    @MainActor
    private func offlineCatalogueShelvesAbsent(in app: XCUIApplication) -> Bool {
        for shelf in ["newest", "random", "rediscover"] {
            let element = app.descendants(matching: .any)["dulcet.listenNow.\(shelf)"].firstMatch
            guard !element.exists else {
                XCTFail("An offline launch must not advertise a server catalogue shelf: " + shelf)
                return false
            }
        }
        return true
    }

    /// Transfer states are real download jobs held or failed by the disposable loopback proxy.
    @MainActor
    private func transferScreens(_ app: XCUIApplication, server: TourServer, compact: Bool) {
        guard openAlbum("Threshold Boundary", in: app, compact: compact) else { return }
        let tracks = app.buttons.matching(identifier: "dulcet.reader.track").allElementsBoundByIndex
            .filter { !$0.label.hasPrefix("More") }
        guard let first = tracks.first else { return }
        guard tracks.allSatisfy({
            let state = $0.value as? String ?? ""
            return state.isEmpty || state.contains("Failed")
        }) else {
            XCTFail("Transfer proof requires tracks with no prior downloads or playback cache: " + app.debugDescription)
            return
        }
        func request(_ row: XCUIElement) -> Bool {
            guard scrollIntoView(row, in: app) else { return false }
            row.press(forDuration: 1.2)
            let action = app.buttons.matching(NSPredicate(format: "label == 'Download' OR label == 'Retry Download'")).firstMatch
            guard action.waitForExistence(timeout: 5) else { dismissOverlay(in: app); return false }
            // Retry Download can vanish after UIKit synthesizes input even when its AX
            // activation point is invalid. Send one ordinary event at the published frame;
            // the caller still requires the resulting real transfer state.
            return tapVisibleFrame(action, in: app)
        }
        guard setTourRule(server.url, action: "fail", enabled: true, endpoint: "stream") else { return }
        defer {
            _ = setTourRule(server.url, action: "fail", enabled: false)
            _ = setTourRule(server.url, action: "hold", enabled: false)
        }
        step("downloads-failed", app) {
            request(first) && self.waitFor(timeout: 60) { (first.value as? String)?.contains("Failed") == true }
        }
        _ = setTourRule(server.url, action: "fail", enabled: false)
        guard setTourRule(server.url, action: "hold", enabled: true, endpoint: "stream") else { return }
        _ = request(first)
        step("downloads-downloading", app) {
            self.waitFor(timeout: 20) { tracks.contains { ($0.value as? String)?.contains("Downloading") == true } }
        }
        // Original-quality jobs may download concurrently. Hold the next job's identity
        // preparation instead: the engine publishes Queued before starting that real read.
        guard tracks.count > 1,
              setTourRule(server.url, action: "hold", enabled: true, endpoint: "ping") else { return }
        step("downloads-queued", app) {
            request(tracks[1]) && self.waitFor(timeout: 10) { (tracks[1].value as? String)?.contains("Queued") == true }
        }
    }

    private func setTourRule(_ proxyURL: String, action: String, enabled: Bool, endpoint: String = "") -> Bool {
        guard let url = URL(string: proxyURL + "/__dulcet/rule?action=" + action + "&state=" + (enabled ? "on" : "off") + "&endpoint=" + endpoint) else { return false }
        var request = URLRequest(url: url); request.httpMethod = "POST"
        final class Outcome: @unchecked Sendable { var status = -1 }
        let outcome = Outcome(); let done = DispatchSemaphore(value: 0)
        let task = URLSession.shared.dataTask(with: request) { _, response, _ in
            outcome.status = (response as? HTTPURLResponse)?.statusCode ?? -1; done.signal()
        }
        task.resume()
        guard done.wait(timeout: .now() + 20) == .success else { task.cancel(); return false }
        XCTAssertEqual(outcome.status, 200, "The disposable transfer control must answer")
        return outcome.status == 200
    }

    /// This is the tour's own disposable proxy; changing it never stops a shared server process.
    private func setTourOutage(_ proxyURL: String, enabled: Bool) -> Bool {
        guard let url = URL(string: proxyURL + "/__dulcet/outage?state=" + (enabled ? "on" : "off")) else { return false }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        final class Outcome: @unchecked Sendable { var status = -1 }
        let outcome = Outcome()
        let done = DispatchSemaphore(value: 0)
        let task = URLSession.shared.dataTask(with: request) { _, response, _ in
            outcome.status = (response as? HTTPURLResponse)?.statusCode ?? -1
            done.signal()
        }
        task.resume()
        guard done.wait(timeout: .now() + 20) == .success else { task.cancel(); return false }
        XCTAssertEqual(outcome.status, 200, "The tour's disposable outage control must answer")
        return outcome.status == 200
    }

    // MARK: - Server fixture

    /// One playlist of the corpus's own tracks, named so a rerun finds and replaces it.
    private func preparePlaylist(on server: TourServer) {
        let existing = (rest("getPlaylists", [], server)?["playlists"] as? [String: Any])?["playlist"] as? [[String: Any]] ?? []
        for playlist in existing where playlist["name"] as? String == Self.playlistName {
            if let id = playlist["id"] as? String {
                _ = rest("deletePlaylist", [URLQueryItem(name: "id", value: id)], server)
            }
        }
        let found = (rest("search3", [
            URLQueryItem(name: "query", value: "Dulcet"), URLQueryItem(name: "songCount", value: "12"),
            URLQueryItem(name: "albumCount", value: "0"), URLQueryItem(name: "artistCount", value: "0"),
        ], server)?["searchResult3"] as? [String: Any])?["song"] as? [[String: Any]] ?? []
        let threshold = (rest("search3", [
            URLQueryItem(name: "query", value: "Threshold"), URLQueryItem(name: "songCount", value: "5"),
            URLQueryItem(name: "albumCount", value: "0"), URLQueryItem(name: "artistCount", value: "0"),
        ], server)?["searchResult3"] as? [String: Any])?["song"] as? [[String: Any]] ?? []
        let ids = (threshold + found).compactMap { $0["id"] as? String }.prefix(8)
        if let id = ids.first {
            XCTAssertNotNil(rest("star", [URLQueryItem(name: "id", value: id)], server))
            XCTAssertNotNil(rest("scrobble", [URLQueryItem(name: "id", value: id), URLQueryItem(name: "submission", value: "true")], server),
                            "A disposable play populates the reachable Recently Played and Most Played shelves")
        }
        // Ten played songs give the artist a four-song preview and a populated native See All page.
        let artistSongs = ((rest("search3", [
            URLQueryItem(name: "query", value: "Dulcet"), URLQueryItem(name: "songCount", value: "40"),
            URLQueryItem(name: "albumCount", value: "0"), URLQueryItem(name: "artistCount", value: "0"),
        ], server)?["searchResult3"] as? [String: Any])?["song"] as? [[String: Any]] ?? [])
            .filter { $0["artist"] as? String == "Dulcet Fixtures" }.compactMap { $0["id"] as? String }
        var plays = 0
        for id in artistSongs.prefix(10) {
            // Navidrome's local Top Songs admits starred or five-star songs, not plays alone.
            let starred = rest("star", [URLQueryItem(name: "id", value: id)], server)
            let played = rest("scrobble", [
                URLQueryItem(name: "id", value: id), URLQueryItem(name: "submission", value: "true"),
            ], server)
            if starred != nil && played != nil { plays += 1 }
        }
        print("DULCET DESIGN TOUR top-songs plays=\(plays)")
        let created = rest("createPlaylist", [URLQueryItem(name: "name", value: Self.playlistName)]
            + ids.map { URLQueryItem(name: "songId", value: $0) }, server)
        XCTAssertNotNil(created, "The tour's playlist must be made on the disposable server")
        print("DULCET DESIGN TOUR playlist songs=\(ids.count)")
    }

    /// One `/rest` call with the disposable account; the body on `ok`, else nil. Never logs the URL.
    private func rest(_ endpoint: String, _ query: [URLQueryItem], _ server: TourServer) -> [String: Any]? {
        let salt = (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        let token = Insecure.MD5.hash(data: Data((server.password + salt).utf8)).map { String(format: "%02x", $0) }.joined()
        guard var components = URLComponents(string: server.url) else { return nil }
        let base = components.path.hasSuffix("/") ? String(components.path.dropLast()) : components.path
        components.path = base + "/rest/" + endpoint
        components.queryItems = [
            URLQueryItem(name: "u", value: server.username), URLQueryItem(name: "t", value: token),
            URLQueryItem(name: "s", value: salt), URLQueryItem(name: "v", value: "1.16.1"),
            URLQueryItem(name: "c", value: "dulcet-design-tour"), URLQueryItem(name: "f", value: "json"),
        ] + query
        guard let url = components.url else { return nil }
        final class Outcome: @unchecked Sendable { var data: Data? }
        let outcome = Outcome()
        let done = DispatchSemaphore(value: 0)
        let task = URLSession.shared.dataTask(with: url) { data, response, error in
            if error == nil, (response as? HTTPURLResponse)?.statusCode == 200 { outcome.data = data }
            done.signal()
        }
        task.resume()
        guard done.wait(timeout: .now() + 15) == .success else {
            task.cancel()
            return nil
        }
        guard let data = outcome.data,
              let document = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let envelope = document["subsonic-response"] as? [String: Any],
              envelope["status"] as? String == "ok" else { return nil }
        return envelope
    }
}
