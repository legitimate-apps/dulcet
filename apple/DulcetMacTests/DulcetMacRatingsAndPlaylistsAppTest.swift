import AppKit
import DulcetCore
import SwiftUI
import XCTest
@testable import DulcetKit
@testable import DulcetMac

/// The Mac's rating control and playlist editing, driven through the production root view hosted
/// in the app, over the production controller and library reader, against the disposable server
/// (spec §16.20, §18.6; CONF-84, CONF-88..91). The account is connected through the presentation
/// store, as the other hosted proofs connect it; everything after that goes through the rendered
/// views. A macOS host test does not inherit xcodebuild's environment, so the server arrives
/// through the DulcetMac scheme, from `DULCET_TEST_*` build settings.
@MainActor
final class DulcetMacRatingsAndPlaylistsAppTest: XCTestCase {
    private let username = "dulcet-admin"
    private let password = "dulcet-ci-canary-password"
    /// The track the rating proof rates: the first of "Threshold Boundary".
    private let track = "Twenty Nine Seconds"

    /// Rating is chosen in the native More > Rating submenu. Checkmarks must reflect the
    /// server's value, selecting a value must write it, reopening must re-read another client's
    /// value, and No Rating must clear it. The historical test identity remains stable.
    func nowPlayingStarsRateTheTrackOnTheServerThroughTheHostedMacApp() async throws {
        let server = try disposableServer()
        let album = "Threshold Boundary"
        let songID = try await server.songID(track, album: album)
        let before = try await server.rating(songID)
        addTeardownBlock { try? await server.setRating(songID, before) }
        let rating = before == 3 ? 2 : 3
        let elsewhere = rating == 4 ? 5 : 4
        let run = UUID().uuidString

        // 1. A click rates the track: shown at once, then saved on the server.
        let app = try await HostedApp(serverURL: server.baseURL, username: username, password: password, run: run, toolbar: true)
        try await app.play(query: "Twenty Nine", track: track)
        _ = try await app.windowElement(identifiedBy: "dulcet.now-playing.toolbar.more", timeout: .seconds(10))
        try await waitForShown(before, in: app, timeout: .seconds(15))
        try await clickStar(rating, in: app)
        try await waitForShown(rating, in: app, timeout: .seconds(3), allowingPending: true)
        let saved = try await awaitRating(rating, of: songID, on: server)
        XCTAssertEqual(saved, rating, "The click on star \(rating) must rate \(track) \(rating) on the server (was \(before))")
        try await waitForShown(rating, in: app, timeout: .seconds(15))
        XCTAssertEqual(app.store.snapshot.nowPlaying?.current.title, track, "Rating must not change what is playing")
        app.close()

        // 2. Re-read: another client's rating is what the reopened app shows.
        try await server.setRating(songID, elsewhere)
        let written = try await server.rating(songID)
        XCTAssertEqual(written, elsewhere, "The other client's rating must be on the server before the reopen")
        let reopened = try await HostedApp(serverURL: server.baseURL, username: username, password: password, run: run, toolbar: true)
        defer { reopened.close() }
        // The saved Search row can play before the server responds. Opening Now Playing
        // unmounts Search, so select the freshly read row when proving a cross-client update.
        try await reopened.play(query: "Twenty Nine", track: track, requiresServerResult: true)
        let reread = try await reopened.windowElement(identifiedBy: "dulcet.now-playing.toolbar.more", timeout: .seconds(10))
        try await waitForShown(elsewhere, in: reopened, timeout: .seconds(30))

        // 3. No Rating removes the current rating.
        try await clickStar(0, in: reopened)
        try await waitForShown(0, in: reopened, timeout: .seconds(3), allowingPending: true)
        let removed = try await awaitRating(0, of: songID, on: server)
        XCTAssertEqual(removed, 0, "No Rating must remove the rating on the server")
        print("DULCET MAC STARS PROOF PASS track=\(track.debugDescription) server-before=\(before) clicked=\(rating)"
            + " other-client=\(elsewhere) shown-after-reopen=\(elsewhere) removed=0 frame=\(try reopened.frame(reread)) window-width=\(reopened.hostingView.bounds.width)")
    }

    /// The Mac's hearts (spec §16.20, CONF-84), each clicked where it is drawn and read back from
    /// the server:
    ///
    /// The player toolbar retains its heart until the player presentation changes. Track rows
    /// expose Favorite through More. Each UI action is read back from the disposable server,
    /// and both controls leave the track unstarred. The shared state tests cover optimistic
    /// publication; this host proof covers the rendered controls and real server writes.
    func toolbarAndRowHeartsStarTheTrackOnTheServerThroughTheHostedMacApp() async throws {
        let server = try disposableServer()
        let album = "Threshold Boundary"
        let songID = try await server.songID(track, album: album)
        if try await server.starred(songID) { try await server.setStarred(songID, false) }
        addTeardownBlock { try? await server.setStarred(songID, false) }

        let app = try await HostedApp(serverURL: server.baseURL, username: username, password: password, toolbar: true)
        defer { app.close() }

        // 1. The toolbar's heart, for the playing track.
        try await app.play(query: "Twenty Nine", track: track)
        let toolbarHeart = try await app.windowElement(identifiedBy: "dulcet.now-playing.favorite", timeout: .seconds(10))
        try await toggleAndProve(toolbarHeart, named: "the toolbar's heart", songID: songID, on: server, in: app)
        XCTAssertEqual(app.store.snapshot.nowPlaying?.current.title, track, "Starring must not change what is playing")

        // 2. Favorite in the track row's native More menu.
        try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.section.albums")
        let tile = try await app.element(timeout: .seconds(30), described: "the \(album) tile") {
            app.identifier($0) == "dulcet.library.album" && (app.label($0) ?? "").hasPrefix(album)
        }
        try app.press(tile, named: "the \(album) tile")
        let content = app.contentScreenFrame
        var menuFrame = NSRect.zero
        for expected in [true, false] {
            try await app.chooseMenuItem(expected ? "Add to Favorites" : "Remove from Favorites", described: "the track More menu") {
                // Favorite changes the row's status and replaces its accessibility nodes.
                // Resolve the drawn control again after each mutation, as for playlist More.
                let row = try await app.element(timeout: .seconds(15), described: "the \(track) row") {
                    app.identifier($0) == "dulcet.reader.track" && app.rowNames($0, track: track)
                }
                let rowFrame = try app.frame(row)
                let rowMenus = app.windowElements { app.identifier($0) == "dulcet.track.more" }
                    .filter { (try? app.frame($0)).map { $0.midY > rowFrame.minY && $0.midY < rowFrame.maxY } ?? false }
                XCTAssertEqual(rowMenus.count, 1, "Exactly one More menu must sit beside \(track)'s row; row=\(rowFrame)")
                let rowMenu = try XCTUnwrap(rowMenus.first, "No More menu beside \(track)'s row")
                menuFrame = try app.frame(rowMenu)
                XCTAssertTrue(content.contains(menuFrame), "\(track)'s row More button \(menuFrame) must lie inside the window \(content)")
                try app.press(rowMenu, named: "the track More button")
            }
            let deadline = ContinuousClock.now.advanced(by: .seconds(30))
            var observed = try await server.starred(songID)
            while observed != expected, ContinuousClock.now < deadline {
                try await Task.sleep(for: .seconds(1))
                observed = try await server.starred(songID)
            }
            XCTAssertEqual(observed, expected, "The track More action must reach the server")
        }
        print("DULCET MAC HEARTS PROOF PASS track=\(track.debugDescription) toolbar=true->false row=true->false"
            + " row-more=\(menuFrame) content=\(content)")
    }

    /// A playlist on the server opens from the sidebar's Playlists and its Play starts it in ITS
    /// order (spec §18.6). The playlist is made for this run over `/rest` with "UI Playback Canary"
    /// first and "Thirty One Seconds" second -- the reverse of their album order -- so the track
    /// that starts, and the queue behind it, prove the playlist's order and not the album's. Play
    /// is pressed as VoiceOver presses it, once the page has read the entries and enabled it. The
    /// playlist is deleted afterwards, whatever the outcome.
    func aPlaylistPlaysInItsOwnOrderThroughTheHostedMacApp() async throws {
        let server = try disposableServer()
        let album = "Threshold Boundary"
        let order = [Self.albumOrder[2], Self.albumOrder[1]]
        let name = "Dulcet Mac Play Proof " + UUID().uuidString.prefix(8)
        let ids = [try await server.songID(order[0], album: album), try await server.songID(order[1], album: album)]
        let playlistID = try await server.createPlaylist(name, songIDs: ids)
        addTeardownBlock { try? await server.deletePlaylist(playlistID) }
        let entries = try await server.playlistEntries(playlistID)
        XCTAssertEqual(entries, order, "The control: the server must hold the run's playlist in the reverse of album order")

        let app = try await HostedApp(serverURL: server.baseURL, username: username, password: password, toolbar: true)
        defer { app.close() }
        try await openPlaylist(name, in: app)
        // The redesigned reader can publish the header before its entries. SwiftUI's AX
        // nodes answer the enabled getter without conforming to NSAccessibilityProtocol;
        // query the current node until it is enabled, rather than retaining the loading node.
        var readyPlay: Any?
        try await waitUntil(timeout: .seconds(15), "Play must be enabled once the entries are read") {
            guard let candidate = app.windowFirstElement(where: { app.identifier($0) == "dulcet.playlist.play" }),
                  app.isAccessibilityEnabled(candidate) else { return false }
            readyPlay = candidate
            return true
        }
        let play = try XCTUnwrap(readyPlay)
        XCTAssertNil(app.store.snapshot.nowPlaying, "The control: nothing plays before Play is pressed")
        try app.press(play, named: "dulcet.playlist.play")
        try await waitUntil(timeout: .seconds(20), "Play must start \(order[0]); now playing=\(String(describing: app.store.snapshot.nowPlaying?.current.title))") {
            app.store.snapshot.nowPlaying?.current.title == order[0]
        }
        let nowPlaying = try XCTUnwrap(app.store.snapshot.nowPlaying)
        XCTAssertEqual(nowPlaying.queue.map(\.title), order, "The queue must be the playlist's entries in its order")
        XCTAssertEqual(nowPlaying.currentIndex, 0, "Play must start at the playlist's first entry")
        try await waitUntil(timeout: .seconds(20), "playback must progress; phase=\(String(describing: app.store.snapshot.nowPlaying?.phase))") {
            app.store.snapshot.nowPlaying?.progressBegan == true
        }
        let extensions = try await server.call("getOpenSubsonicExtensions", [])["openSubsonicExtensions"] as? [[String: Any]] ?? []
        if extensions.contains(where: { $0["name"] as? String == "dulcetHome" && ($0["versions"] as? [Int] ?? []).contains(1) }) {
            // This unique playlist has never been submitted by any other client. A passing
            // now-playing report alone cannot populate this shelf.
            var submitted = false
            let deliveryDeadline = ContinuousClock.now.advanced(by: .seconds(50))
            repeat {
                let shelf = try await server.call("getDulcetHome", [URLQueryItem(name: "shelf", value: "recentPlaylists")])["dulcetHome"] as? [String: Any]
                submitted = (shelf?["playlist"] as? [[String: Any]] ?? []).contains { $0["id"] as? String == playlistID }
                if !submitted { try await Task.sleep(for: .milliseconds(250)) }
            } while !submitted && ContinuousClock.now < deliveryDeadline
            XCTAssertTrue(submitted, "The playlist play must reach server history")
            try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.listenNow")
            var refresh: Any?
            try await waitUntil(timeout: .seconds(15), "Home Refresh must appear") {
                refresh = app.windowFirstElement { app.identifier($0) == "dulcet.listenNow.refresh" }
                return refresh != nil
            }
            try app.press(try XCTUnwrap(refresh), named: "Home Refresh")
            try await waitUntil(timeout: .seconds(20), "Home must render the playlist this client just played") {
                app.windowFirstElement { app.identifier($0) == "dulcet.library.playlist" && (app.label($0) ?? "").hasPrefix(name) } != nil
            }
            print("PLAYLIST CONTEXT PROOF idiom=macos rawPlaylist=\(playlistID) serverHistory=\(submitted) homeTile=true source=actual-playlist-play")
        }
        print("DULCET MAC PLAYLIST PLAY PROOF PASS first=\(order[0].debugDescription)"
            + " queue=\(nowPlaying.queue.map(\.title)) source=\((nowPlaying.sourceDisplayName ?? "nil").debugDescription)")
    }

    /// The track's queue menu must keep the playlist origin even though the track itself also
    /// belongs to an album. Either action on an empty player starts the inserted entry.
    func playlistTrackQueueMenusSubmitTheirOwnPlaylistContextThroughTheHostedMacApp() async throws {
        let server = try disposableServer()
        let extensions = try await server.call("getOpenSubsonicExtensions", [])["openSubsonicExtensions"] as? [[String: Any]] ?? []
        guard extensions.contains(where: { $0["name"] as? String == "dulcetHome" && ($0["versions"] as? [Int] ?? []).contains(1) }) else {
            throw XCTSkip("Requires the disposable Dulcet Server playlist-history receiver")
        }
        let songID = try await server.songID("UI Playback Canary", album: "Threshold Boundary")
        for action in ["Play Next", "Add to Queue"] {
            let name = "Context Mac " + action + " " + UUID().uuidString.prefix(8)
            let playlistID = try await server.createPlaylist(name, songIDs: [songID])
            addTeardownBlock { try? await server.deletePlaylist(playlistID) }
            let app = try await HostedApp(serverURL: server.baseURL, username: username, password: password, toolbar: true)
            defer { app.close() }
            try await openPlaylist(name, in: app)
            let row = try await app.element(timeout: .seconds(20), described: "the playlist track") {
                app.identifier($0) == "dulcet.reader.track"
            }
            try await app.chooseMenuItem(action, described: "the playlist track context menu") { try app.rightClick(row) }
            try await waitUntil(timeout: .seconds(20), "The inserted track must start from its playlist") {
                app.store.snapshot.nowPlaying?.current.id.rawID == songID
                    && app.store.snapshot.nowPlaying?.sourceDisplayName == name
                    && app.store.snapshot.nowPlaying?.progressBegan == true
            }
            var submitted = false
            let deadline = ContinuousClock.now.advanced(by: .seconds(50))
            repeat {
                let shelf = try await server.call("getDulcetHome", [URLQueryItem(name: "shelf", value: "recentPlaylists")])["dulcetHome"] as? [String: Any]
                submitted = (shelf?["playlist"] as? [[String: Any]] ?? []).contains { $0["id"] as? String == playlistID }
                if !submitted { try await Task.sleep(for: .milliseconds(250)) }
            } while !submitted && ContinuousClock.now < deadline
            XCTAssertTrue(submitted, "The queued playlist track must submit its raw playlist ID")
            print("PLAYLIST TRACK QUEUE PROOF idiom=macos action=\(action) rawPlaylist=\(playlistID) serverHistory=\(submitted)")
        }
    }

    /// Every playlist edit the Mac offers, made through the rendered views and read back from the
    /// disposable server after each step:
    ///
    /// 1. New Playlist… in All Playlists and its name alert create an empty playlist;
    /// 2. an album tile's context menu, Add to Playlist… and the chooser append the album's tracks
    ///    in album order;
    /// 3. a track row's context menu adds one track, though the playlist already holds it;
    /// 4. the edit list's remove button on the fourth entry removes that entry alone;
    /// 5. the third entry's Move Up accessibility action, twice, brings it to the top (the Mac's
    ///    list reorders by drag or by these actions; the actions are what VoiceOver and a test can
    ///    reach without a synthesized drag);
    /// 6. the page's menu renames it, and 7. deletes it after the confirmation alert;
    /// 8. a rename of a playlist another client deleted is said on its page as a problem, and no
    ///    playlist of the new name reaches the server.
    ///
    /// The window's width is whatever the host's screen allows, so nothing here depends on it.
    func everyPlaylistEditReachesTheServerThroughTheHostedMacApp() async throws {
        let server = try disposableServer()
        let album = "Threshold Boundary"
        let albumOrder = Self.albumOrder
        let run = String(UUID().uuidString.prefix(8))
        let name = "Dulcet Mac Edit Proof " + run
        let renamed = name + " Renamed"
        let doomed = "Dulcet Mac Failed Edit Proof " + run
        let doomedRenamed = doomed + " Renamed"
        addTeardownBlock {
            for playlist in (try? await server.playlists()) ?? [] where playlist.name.contains(run) {
                try? await server.deletePlaylist(playlist.id)
            }
        }
        let canaryID = try await server.songID(albumOrder[2], album: album)
        let doomedID = try await server.createPlaylist(doomed, songID: canaryID)

        let app = try await HostedApp(serverURL: server.baseURL, username: username, password: password, toolbar: true)
        defer { app.close() }

        // 1. Create.
        try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.section.playlists")
        // In the window's toolbar, beside the page's order and its find field.
        let new = try await app.windowElement(identifiedBy: "dulcet.playlists.new", timeout: .seconds(15))
        try app.press(new, named: "dulcet.playlists.new")
        try await app.answerAlert(typing: name, pressing: "Create", described: "New Playlist")
        let playlistID = try await awaitPlaylist(named: name, on: server)
        let created = try await server.playlistEntries(playlistID)
        XCTAssertEqual(created, [], "A new playlist starts empty")

        // 2. Add an album from its tile's context menu.
        try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.section.albums")
        _ = try await app.element(timeout: .seconds(30), described: "the \(album) tile") {
            app.identifier($0) == "dulcet.library.album" && (app.label($0) ?? "").hasPrefix(album)
        }
        let visibleTile = try await revealedForSecondaryClick("the \(album) tile", in: app) {
            app.identifier($0) == "dulcet.library.album" && (app.label($0) ?? "").hasPrefix(album)
        }
        try await addToPlaylist(name, fromContextMenuOf: visibleTile, in: app)
        let withAlbum = try await awaitEntries(albumOrder, of: playlistID, on: server)
        XCTAssertEqual(withAlbum, albumOrder, "Adding the album must append its tracks in album order")

        // 3. Add a track from its row's context menu.
        try app.press(visibleTile, named: "the \(album) tile")
        _ = try await app.element(timeout: .seconds(15), described: "the \(albumOrder[0]) row") {
            app.identifier($0) == "dulcet.reader.track" && (app.label($0) ?? "").hasPrefix(albumOrder[0])
        }
        let row = try await revealedForSecondaryClick("the \(albumOrder[0]) row", in: app) {
            app.identifier($0) == "dulcet.reader.track" && (app.label($0) ?? "").hasPrefix(albumOrder[0])
        }
        try await addToPlaylist(name, fromContextMenuOf: row, in: app)
        let withTrack = albumOrder + [albumOrder[0]]
        let added = try await awaitEntries(withTrack, of: playlistID, on: server)
        XCTAssertEqual(added, withTrack, "Adding a track must append it, even when the playlist already holds it")

        // 4-5. Remove by position, then reorder, in the edit list.
        try await openPlaylist(name, in: app)
        // Edit is a toolbar button now: found in the whole window, toolbar included.
        let edit = try await app.windowElement(identifiedBy: "dulcet.playlist.edit", timeout: .seconds(10))
        try await waitUntil(timeout: .seconds(15), "Edit must be enabled once the entries are read") {
            (edit as? any NSAccessibilityProtocol)?.isAccessibilityEnabled() ?? true
        }
        try app.press(edit, named: "dulcet.playlist.edit")
        let removes = try await removeButtons(count: 4, in: app)
        try app.press(removes[3], named: "the fourth entry's remove button")
        let afterRemove = try await awaitEntries(albumOrder, of: playlistID, on: server)
        XCTAssertEqual(afterRemove, albumOrder, "Removing the fourth entry must remove that entry alone, not the first of the same track")
        _ = try await removeButtons(count: 3, in: app)
        let offered = try app.performCustomAction("Move Up", on: try await entry(albumOrder[2], in: app), described: "the third entry")
        let once = [albumOrder[0], albumOrder[2], albumOrder[1]]
        let movedOnce = try await awaitEntries(once, of: playlistID, on: server)
        XCTAssertEqual(movedOnce, once, "Move Up on the third entry must swap it with the second on the server")
        try await waitUntil(timeout: .seconds(10), "the edit list must redraw the canary second") {
            self.entryTitles(in: app).firstIndex(of: albumOrder[2]) == 1
        }
        try app.performCustomAction("Move Up", on: try await entry(albumOrder[2], in: app), described: "the second entry")
        let reordered = [albumOrder[2], albumOrder[0], albumOrder[1]]
        let movedTwice = try await awaitEntries(reordered, of: playlistID, on: server)
        XCTAssertEqual(movedTwice, reordered, "Move Up again must bring the canary to the top on the server")
        let done = try await app.windowElement(identifiedBy: "dulcet.playlist.done", timeout: .seconds(5))
        try app.press(done, named: "dulcet.playlist.done")

        // 6. Rename.
        try await renamePlaylist(to: renamed, in: app)
        try await waitUntil(timeout: .seconds(10), "the page must show the new name") {
            app.firstElement(where: { app.identifier($0) == "dulcet.playlist.title" }).flatMap(app.label) == renamed
        }
        let serverName = try await awaitName(renamed, of: playlistID, on: server)
        XCTAssertEqual(serverName, renamed, "The rename must reach the server")

        // 7. Delete.
        try await choosePlaylistMenuItem("Delete Playlist", in: app)
        let confirmation = try await app.answerAlert(pressing: "Delete Playlist", described: "the delete confirmation")
        let absent = try await awaitAbsent(playlistID, on: server)
        XCTAssertTrue(absent, "The deleted playlist must be gone from the server")
        try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.section.playlists")
        try await waitUntil(timeout: .seconds(10), "the list must no longer show the deleted playlist") {
            app.firstElement(where: { app.identifier($0) == "dulcet.library.playlist" && (app.label($0) ?? "").hasPrefix(renamed) }) == nil
        }

        // 8. A failed edit: the playlist is deleted elsewhere while its page is open, after the
        // page's own read (Edit is enabled once it has the entries), so the rename is sent and the
        // server's answer is what the page reports. Deleting before that read lands left the order
        // to chance: a page that learns first refuses the rename without sending it.
        try await openPlaylist(doomed, in: app)
        let doomedEdit = try await app.windowElement(identifiedBy: "dulcet.playlist.edit", timeout: .seconds(10))
        try await waitUntil(timeout: .seconds(30), "the page must read the playlist before the other client deletes it") {
            (doomedEdit as? any NSAccessibilityProtocol)?.isAccessibilityEnabled() ?? true
        }
        try await server.deletePlaylist(doomedID)
        let doomedAbsent = try await awaitAbsent(doomedID, on: server)
        XCTAssertTrue(doomedAbsent, "The other client's delete must reach the server first")
        XCTAssertNil(app.firstElement(where: { app.identifier($0) == "dulcet.playlist.problem" }),
            "No problem may be said before the rename")
        try await renamePlaylist(to: doomedRenamed, in: app)
        let problem = try await app.element(identifiedBy: "dulcet.playlist.problem", timeout: .seconds(30))
        let problemText = ((app.value("accessibilityChildren", of: problem) as? [Any]) ?? [])
            .compactMap(app.label).filter { !$0.isEmpty }.joined(separator: " | ")
        XCTAssertTrue(problemText.contains("no longer has this"),
            "The problem must say the server no longer has the playlist; says \(problemText.debugDescription)")
        let leaked = try await server.playlists().contains { $0.name == doomedRenamed }
        XCTAssertFalse(leaked, "The failed rename must not reach the server under any id")
        print("DULCET MAC PLAYLIST EDITS PROOF PASS window-width=\(app.hostingView.bounds.width) created=\(name.debugDescription)"
            + " album-added=\(albumOrder.count) track-added=1 removed-index=3 move-up-offered=\(offered) reordered=\(reordered)"
            + " renamed=true deleted=true confirmation=\(confirmation) failed-rename-problem=\(problemText.debugDescription)")
    }

    // MARK: - Helpers

    private func disposableServer() throws -> LiveServer {
        let environment = ProcessInfo.processInfo.environment
        let baseURL = try XCTUnwrap(environment["DULCET_CONFORMANCE_BASE_URL"], "The disposable server URL must be supplied")
        guard let components = URLComponents(string: baseURL), components.scheme == "http",
              components.host == "127.0.0.1" || components.host == "localhost",
              environment["DULCET_CONFORMANCE_DISPOSABLE"] == "true" else {
            XCTFail("Refused: \(baseURL.debugDescription) is not a disposable loopback server")
            throw HostedAppError.refused
        }
        return LiveServer(baseURL: baseURL, username: username, password: password)
    }

    private func ratingTitle(_ value: Int) -> String {
        value == 0 ? DulcetStrings.readerRatingMenuNone : DulcetStrings.readerRatingMenuStars(value)
    }

    /// Inspect the native menu's actual checkmarks, rather than reading the presentation store.
    private func shownRating(in app: HostedApp) async throws -> Int? {
        @MainActor final class Checked { var values: [Int] = [] }
        let checked = Checked()
        try await app.chooseMenuItem(nil, described: "current track rating", attempts: 2, inspecting: { menu in
            @MainActor func inspect(_ current: NSMenu) {
                for item in current.items {
                    if let value = (0...5).first(where: { self.ratingTitle($0) == item.title }), item.state == .on {
                        checked.values.append(value)
                    }
                    if let submenu = item.submenu { inspect(submenu) }
                }
            }
            inspect(menu)
        }) {
            let more = try await app.windowElement(identifiedBy: "dulcet.now-playing.toolbar.more", timeout: .seconds(5))
            try app.press(more, named: "Now Playing More")
        }
        return checked.values.count == 1 ? checked.values.first : nil
    }

    private func waitForShown(_ rating: Int, in app: HostedApp, timeout: Duration, allowingPending: Bool = false) async throws {
        let deadline = ContinuousClock.now.advanced(by: timeout)
        var actual: Int?
        repeat {
            actual = try await shownRating(in: app)
            if actual == rating { return }
            try await Task.sleep(for: .milliseconds(200))
        } while ContinuousClock.now < deadline
        XCTFail("The Rating submenu must check \(ratingTitle(rating)); checked value=\(String(describing: actual))")
        throw HostedAppError.refused
    }

    private func clickStar(_ value: Int, in app: HostedApp) async throws {
        try await app.chooseMenuItem(ratingTitle(value), described: "Now Playing Rating", attempts: 2) {
            let more = try await app.windowElement(identifiedBy: "dulcet.now-playing.toolbar.more", timeout: .seconds(5))
            try app.press(more, named: "Now Playing More")
        }
    }

    /// Clicks `heart` at its centre and proves the star reaches the server, then clicks it again
    /// and proves it is taken off. The heart's own label says what it shows.
    private func toggleAndProve(_ heart: Any, named name: String, songID: String, on server: LiveServer, in app: HostedApp) async throws {
        try await waitUntil(timeout: .seconds(10), "\(name) must show the track unstarred; label=\(app.label(heart) ?? "nil")") {
            app.label(heart) == "Add to Favorites"
        }
        let starredBefore = try await server.starred(songID)
        XCTAssertFalse(starredBefore, "The control: the server must not already hold the star \(name) makes")
        for expected in [true, false] {
            let frame = try app.frame(heart)
            XCTAssertGreaterThan(frame.width, 0, "\(name) must be drawn; frame=\(frame)")
            try app.click(atScreenPoint: NSPoint(x: frame.midX, y: frame.midY))
            let label = expected ? "Remove from Favorites" : "Add to Favorites"
            try await waitUntil(timeout: .seconds(3), "\(name) must show \(label) at once; label=\(app.label(heart) ?? "nil")") {
                app.label(heart) == label
            }
            let deadline = ContinuousClock.now.advanced(by: .seconds(30))
            var observed = try await server.starred(songID)
            while observed != expected, ContinuousClock.now < deadline {
                try await Task.sleep(for: .seconds(1))
                observed = try await server.starred(songID)
            }
            XCTAssertEqual(observed, expected, "\(name): the server must read the track \(expected ? "starred" : "unstarred")")
        }
    }

    private func awaitRating(_ expected: Int, of songID: String, on server: LiveServer) async throws -> Int {
        let deadline = ContinuousClock.now.advanced(by: .seconds(30))
        var observed = try await server.rating(songID)
        while observed != expected, ContinuousClock.now < deadline {
            try await Task.sleep(for: .seconds(1))
            observed = try await server.rating(songID)
        }
        return observed
    }

    // MARK: Playlist helpers

    private static let albumOrder = ["Twenty Nine Seconds", "Thirty One Seconds", "UI Playback Canary"]

    /// A context menu's Add to Playlist…, then the named playlist in the chooser sheet.
    /// A secondary click lands where the element is drawn, so it must be inside the window's content,
    /// as a person scrolls to an album before clicking it. The accessibility tree also holds
    /// elements below the fold, and a click at their centre reaches nothing.
    private func revealedForSecondaryClick(_ description: String, in app: HostedApp, where matches: (Any) -> Bool) async throws -> Any {
        for delta in [Int32(-400), Int32(400)] {
            for _ in 0..<18 {
                if let element = app.firstElement(where: matches) {
                    let frame = try app.frame(element)
                    if app.reachableScreenFrame.contains(NSPoint(x: frame.midX, y: frame.midY)) { return element }
                }
                try await app.scrollDetail(by: delta)
                try await Task.sleep(for: .milliseconds(150))
            }
        }
        XCTFail("Could not reveal \(description) through the native detail scroll view")
        throw HostedAppError.unexpected(description)
    }

    private func addToPlaylist(_ name: String, fromContextMenuOf element: Any, in app: HostedApp) async throws {
        try await app.chooseMenuItem("Add to Playlist\u{2026}", described: "the context menu") {
            try app.rightClick(element)
        }
        let choice = try await app.sheetElement(timeout: .seconds(15), described: "\(name) in the chooser") {
            app.identifier($0) == "dulcet.addToPlaylist.playlist" && (app.label($0) ?? "").hasPrefix(name)
        }
        try app.press(choice, named: "\(name) in the chooser")
        try await waitUntil(timeout: .seconds(10), "the chooser must close after a choice") { !app.showsSheet }
    }

    private func openPlaylist(_ name: String, in app: HostedApp) async throws {
        // A Dulcet Server separates the owned library from the server catalog. Wait briefly
        // for the advertised capability to publish its Browse row before choosing a catalog section.
        if await app.element(identifiedBy: "dulcet.sidebar.browse", within: .seconds(2)) != nil {
            try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.browse")
        }
        try await app.selectSidebarRow(identifiedBy: "dulcet.sidebar.section.playlists")
        let row = try await app.element(timeout: .seconds(30), described: "the \(name) row") {
            app.identifier($0) == "dulcet.library.playlist" && (app.label($0) ?? "").hasPrefix(name)
        }
        try app.press(row, named: "the \(name) row")
        try await waitUntil(timeout: .seconds(15), "the page must open on \(name)") {
            app.firstElement(where: { app.identifier($0) == "dulcet.playlist.title" }).flatMap(app.label) == name
        }
    }

    private func renamePlaylist(to name: String, in app: HostedApp) async throws {
        try await choosePlaylistMenuItem("Rename\u{2026}", in: app)
        try await app.answerAlert(typing: name, pressing: "Rename", described: "Rename")
    }

    /// The page's More menu of playlist edits, opened by AXPress as VoiceOver opens it, and the
    /// item `title` performed from it.
    private func choosePlaylistMenuItem(_ title: String, in app: HostedApp) async throws {
        // Found afresh for each press: after a rename the page redraws, and a press on the element
        // found before the redraw opened nothing (CI run 37117426402, after Rename… had worked).
        try await app.chooseMenuItem(title, described: "the playlist's More menu", attempts: 3) {
            // In the window's toolbar now, outside the hosting view `element(identifiedBy:)` reads.
            let more = try await app.windowElement(identifiedBy: "dulcet.playlist.more", timeout: .seconds(10))
            XCTAssertEqual(app.label(more), "More", "The playlist's menu must say what it is to accessibility")
            try app.press(more, named: "dulcet.playlist.more")
        }
    }

    /// The edit list's remove buttons, top first, once exactly `count` are drawn. Each is found
    /// by its label inside an entry: the entry's identifier reaches the button too, over the
    /// button's own `dulcet.playlist.entry.remove` (OBSERVED, macOS 26).
    private func removeButtons(count: Int, in app: HostedApp) async throws -> [Any] {
        var found: [Any] = []
        try await waitUntil(timeout: .seconds(15), "the edit list must draw \(count) remove buttons; draws \(found.count);"
            + " window holds \(app.windowElements(where: { (app.identifier($0) ?? "").hasPrefix("dulcet.") }).map { "\(app.identifier($0)!)=\(app.label($0) ?? "nil")" })") {
            found = app.windowElements(where: {
                (app.identifier($0) ?? "").hasPrefix("dulcet.playlist.entry") && app.label($0) == "Remove from Playlist"
                    && (app.value("accessibilityRole", of: $0) as? String) == NSAccessibility.Role.button.rawValue
            })
                .sorted { ((try? app.frame($0).maxY) ?? 0) > ((try? app.frame($1).maxY) ?? 0) }
            return found.count == count
        }
        return found
    }

    private func hasCustomActions(_ element: Any, in app: HostedApp) -> Bool {
        !((app.value("accessibilityCustomActions", of: element) as? [NSAccessibilityCustomAction]) ?? []).isEmpty
    }

    /// The edit list's entry titled `title`: the element that carries the entry's actions.
    private func entry(_ title: String, in app: HostedApp) async throws -> Any {
        try await app.element(timeout: .seconds(10), described: "the \(title) entry with actions") {
            app.identifier($0) == "dulcet.playlist.entry" && (app.label($0) ?? "").hasPrefix(title)
                && self.hasCustomActions($0, in: app)
        }
    }

    /// The edit list's entries' titles, top first.
    private func entryTitles(in app: HostedApp) -> [String] {
        app.windowElements(where: { app.identifier($0) == "dulcet.playlist.entry" && self.hasCustomActions($0, in: app) })
            .sorted { ((try? app.frame($0).maxY) ?? 0) > ((try? app.frame($1).maxY) ?? 0) }
            .compactMap { element in
                let label = app.label(element) ?? ""
                return Self.albumOrder.first { label.hasPrefix($0) }
            }
    }

    /// Polls the server once a second for up to 30 s until `read` returns `done`; the last read.
    private func poll<T>(_ read: () async throws -> T, until done: (T) -> Bool) async throws -> T {
        let deadline = ContinuousClock.now.advanced(by: .seconds(30))
        var observed = try await read()
        while !done(observed), ContinuousClock.now < deadline {
            try await Task.sleep(for: .seconds(1))
            observed = try await read()
        }
        return observed
    }

    private func awaitPlaylist(named name: String, on server: LiveServer) async throws -> String {
        let matches = try await poll({ try await server.playlists().filter { $0.name == name } }, until: { !$0.isEmpty })
        XCTAssertEqual(matches.count, 1, "The server must hold exactly one playlist named \(name.debugDescription)")
        return try XCTUnwrap(matches.first?.id, "The new playlist must reach the server")
    }

    private func awaitEntries(_ expected: [String], of id: String, on server: LiveServer) async throws -> [String]? {
        try await poll({ try await server.playlistEntries(id) }, until: { $0 == expected })
    }

    private func awaitName(_ expected: String, of id: String, on server: LiveServer) async throws -> String? {
        try await poll({ try await server.playlists().first { $0.id == id }?.name }, until: { $0 == expected })
    }

    private func awaitAbsent(_ id: String, on server: LiveServer) async throws -> Bool {
        try await poll({ try await server.playlists().allSatisfy { $0.id != id } }, until: { $0 })
    }
}
