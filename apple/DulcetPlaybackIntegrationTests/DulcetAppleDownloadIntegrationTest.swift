import DulcetCore
@testable import DulcetKit
import AVFoundation
import Darwin
import Foundation
import Network
import SQLite3
import XCTest
#if os(iOS)
import UIKit
#endif

@MainActor
final class DulcetAppleDownloadIntegrationTest: XCTestCase {
    private let providerInstanceID = "apple-download-provider:opaque-id"
    private let fixtureUsername = "dulcet-admin"
    private let fixturePassword = "dulcet-ci-canary-password"

    func testEmptyDownloadQueueStaysQuietThroughRecovery() async throws {
        let server = try ProductionPathLoopbackServer(audio: Data(), answersIdentity: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let database = "quiet-downloads-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: database, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            server.stop()
            removeAdapterTestDatabase(database)
            try? FileManager.default.removeItem(at: root)
        }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: true, credentialGeneration: 1))
        try await waitUntil(timeout: .seconds(5), failureMessage: "membership never started") {
            controller.myLibraryPlansStarted > 0
        }
        controller.serverAnswersAgain()
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertTrue(server.requestPaths.isEmpty)
    }

    func testChunkedStreamsRequireTheTerminatingChunkBeforeCachePromotion() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        for ending in ProductionPathLoopbackServer.MediaEnding.allCases {
            let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, mediaEnding: ending)
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-chunked-cache-\(UUID())")
            let databaseName = "dulcet-chunked-cache-\(UUID()).db"
            let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                          sessionConfiguration: .ephemeral)
            let context = DownloadIntegrationContext(controller: controller, downloadRoot: root,
                baseURL: server.baseURL.absoluteString, databaseName: databaseName)
            defer { context.tearDown(); server.stop(); removeAdapterTestDatabase(databaseName) }
            controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
                normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
                allowLocalHTTP: true, credentialGeneration: 1))
            controller.setAutomaticDownloadsEnabled(false)
            try await waitUntil(timeout: .seconds(5), failureMessage: "cache policy did not reconcile") {
                controller.offlineLibraryStorage.cacheBudgetBytes > 0
            }
            let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "chunked-cache"),
                title: "Chunked cache", credits: [], albumTitle: nil, duration: .seconds(120),
                sourceContainer: .mp3, mediaSourceID: nil, artwork: .init(seed: "chunked-cache", palette: .indigoCoral))
            let wire = ApplePlaybackWireClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
                normalizedBaseUrl: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
                allowLocalHttp: true))
            defer { wire.close() }
            let plan = try await resolveStreamingPlan(wire: wire, context: context, track: track)
            let resource = try XCTUnwrap(plan.resource as? any DulcetPlaybackResourceLoading)
            let outcome = await load(resource: resource, range: .init(start: 0, endInclusive: Int64(audio.count - 1)))
            if ending == .complete {
                guard case let .loaded(bytes, _) = outcome else { XCTFail("complete chunked stream failed"); continue }
                XCTAssertEqual(bytes, audio)
                try await waitUntil(timeout: .seconds(5), failureMessage: "complete chunked stream did not promote to cache") {
                    controller.status(for: track.id) == .cached
                }
                XCTAssertEqual(controller.offlineLibraryStorage.cacheBytes, Int64(audio.count))
                XCTAssertNotNil(controller.offlinePlaybackAsset(for: track))
            } else {
                if case .failed = outcome {}
                else {
                    XCTFail("a cut-off stream was accepted")
                    try await waitUntil(timeout: .seconds(5), failureMessage: "accepted cut-off stream did not reach its cache writer") {
                        controller.status(for: track.id) == .cached
                    }
                }
                await Task.yield()
                XCTAssertNil(controller.offlinePlaybackAsset(for: track))
                XCTAssertEqual(controller.offlineLibraryStorage.cacheBytes, 0)
            }
            XCTAssertGreaterThan(server.requestQueries.count, 0)
        }
    }

    /// A library page asks for My Library's reconcile. Pages that change nothing My Library follows
    /// must not reconcile on the main thread, and a burst of pages coalesces into one more plan.
    func testLibraryPageBurstPlansOffMainAndReconcilesNothingWhenNothingChanged() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: try Data(contentsOf: audioURL), answersIdentity: true,
                                                      mediaEnding: .complete)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-library-plan-\(UUID())")
        let databaseName = "dulcet-library-plan-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let context = DownloadIntegrationContext(controller: controller, downloadRoot: root,
            baseURL: server.baseURL.absoluteString, databaseName: databaseName)
        defer { context.tearDown(); server.stop(); removeAdapterTestDatabase(databaseName) }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.setAutomaticDownloadContactPermitted(true)
        controller.setAutomaticDownloadsEnabled(true)
        // Reconciled, with the setting written: from here nothing My Library follows changes.
        try await waitUntil(timeout: .seconds(10), failureMessage: "automatic downloads setting never persisted") {
            controller.offlineLibraryStorage.automaticDownloadsEnabled
        }
        for _ in 0..<50 { await Task.yield() }
        let reconciles = controller.myLibraryReconcilesRun
        let plans = controller.myLibraryPlansStarted
        for _ in 0..<20 { controller.requestMyLibraryReconcile() }
        XCTAssertEqual(controller.myLibraryReconcilesRun, reconciles, "a page reconciled on the main thread")
        XCTAssertEqual(controller.myLibraryPlansStarted, plans + 1, "a burst of pages must share one plan")
        try await waitUntil(timeout: .seconds(5), failureMessage: "the coalesced follow-up plan never ran") {
            controller.myLibraryPlansStarted == plans + 2
        }
        for _ in 0..<50 { await Task.yield() }
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertEqual(controller.myLibraryPlansStarted, plans + 2, "requests during a plan coalesce into one more")
        XCTAssertEqual(controller.myLibraryReconcilesRun, reconciles, "a plan that found no change reconciled anyway")
        // The warm-up answer comes from the plan, read off the main thread.
        XCTAssertEqual(controller.missingAutomaticDownloadDetails()?.enabled, true)
    }

    /// A cover arriving trims the artwork cache. The trim's database reads happen once, off the
    /// main thread; the plans it then makes match the policy's own and read nothing on main.
    func testArtworkTrimReadsItsInputsOffMainAndPlansAsThePolicyDoes() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: try Data(contentsOf: audioURL), answersIdentity: true,
                                                      mediaEnding: .complete)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-artwork-plan-\(UUID())")
        let databaseName = "dulcet-artwork-plan-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let context = DownloadIntegrationContext(controller: controller, downloadRoot: root,
            baseURL: server.baseURL.absoluteString, databaseName: databaseName)
        defer { context.tearDown(); server.stop(); removeAdapterTestDatabase(databaseName) }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.setAutomaticDownloadsEnabled(false)
        try await waitUntil(timeout: .seconds(5), failureMessage: "cache policy did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        // Let the start-up reconcile and its follow-ups finish: a trim that meets one skips itself.
        for _ in 0..<50 { await Task.yield() }
        try await Task.sleep(for: .milliseconds(300))
        let budget = controller.offlineLibraryStorage.cacheBudgetBytes
        let intents: [DulcetArtworkCacheIntent] = [
            .reconcile(reservationBytes: 0, budgetBytesOverride: nil),
            .reconcile(reservationBytes: 1_000, budgetBytesOverride: nil),
            .reconcile(reservationBytes: 0, budgetBytesOverride: budget / 2),
            .clear,
        ]
        for intent in intents {
            let reads = controller.artworkInputReadsStarted
            let answer = await controller.artworkCachePlanner(serverID: providerInstanceID, intent: intent)
            let planner = try XCTUnwrap(answer, "no planner for \(intent)")
            XCTAssertEqual(controller.artworkInputReadsStarted, reads + 1)
            let mainThreadPlans = controller.artworkMainThreadPlansRun
            // A trim plans three times: before protecting, before trimming, and to report.
            let planned = (0..<3).compactMap { _ in planner(4_096, 512) }
            XCTAssertEqual(controller.artworkMainThreadPlansRun, mainThreadPlans, "a trim planned on the main thread")
            XCTAssertEqual(planned.count, 3)
            let direct = try XCTUnwrap(controller.artworkCachePlan(serverID: providerInstanceID, evictableBytes: 4_096,
                                                                   pinnedBytes: 512, intent: intent))
            XCTAssertEqual(planned.first?.targetEvictableBytes, direct.targetEvictableBytes, "\(intent)")
            XCTAssertEqual(Set(planned.first?.protectedArtworkKeys ?? []), Set(direct.protectedArtworkKeys))
        }
        let otherAccount = await controller.artworkCachePlanner(serverID: "another-account", intent: .clear)
        XCTAssertNil(otherAccount)
    }

    /// A trim reads the covers downloads keep before it protects them, and protecting deletes the
    /// durable covers left off that list. An album download completing between the read and the
    /// protect saves its full-size cover in that gap; the trim must not delete it.
    func testATrimReadBeforeADownloadCompletesKeepsThatAlbumsDurableCover() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: try Data(contentsOf: audioURL), answersIdentity: true,
                                                      mediaEnding: .complete)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-artwork-race-\(UUID())")
        let databaseName = "dulcet-artwork-race-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let context = DownloadIntegrationContext(controller: controller, downloadRoot: root,
            baseURL: server.baseURL.absoluteString, databaseName: databaseName)
        let artworkRoot = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-artwork-race-art-\(UUID())")
        defer {
            context.tearDown(); server.stop(); removeAdapterTestDatabase(databaseName)
            try? FileManager.default.removeItem(at: artworkRoot)
        }
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: true, credentialGeneration: 1)
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        try await waitUntil(timeout: .seconds(5), failureMessage: "cache policy did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        for _ in 0..<50 { await Task.yield() }
        try await Task.sleep(for: .milliseconds(300))
        // The album was browsed, so its rows and its full-size cover are on the device already.
        let albumCover = "race-album-cover"
        try seedBrowsedTrack(databaseName, rawID: "race-track", albumRawID: "race-album", albumArtworkKey: albumCover)
        let cache = DulcetArtworkDiskCache(rootDirectory: artworkRoot.appendingPathComponent("cache"),
                                           protectedDirectory: artworkRoot.appendingPathComponent("offline"))
        let cover = try XCTUnwrap(Data(base64Encoded:
            "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGMwTZgNRAwQCgAftgTBdUWg4wAAAABJRU5ErkJggg=="))
        await cache.insert(cover, for: .init(serverID: providerInstanceID, artworkKey: albumCover, sizeBucket: .pixels1024))
        let fetcher = DulcetCoreArtworkFetcher(cache: cache, databaseName: databaseName)
        let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "race-track"),
            title: "Race", credits: [], albumTitle: "Race Album", duration: .seconds(31), sourceContainer: .mp3,
            mediaSourceID: nil, artwork: .init(seed: "race", palette: .indigoCoral))
        final class Gap { var downloaded = false; var savedCover = false }
        let gap = Gap()
        fetcher.cacheBudgetPlanner = { [weak controller, weak fetcher] serverID, intent in
            guard let controller else { return nil }
            let planner = await controller.artworkCachePlanner(serverID: serverID, intent: intent)
            guard !gap.downloaded else { return planner }
            // Read; now the album download completes and saves its cover, as the asset sync does.
            controller.requestDownload(track)
            let deadline = ContinuousClock.now + .seconds(15)
            while controller.status(for: track.id) != .downloaded, ContinuousClock.now < deadline {
                try? await Task.sleep(for: .milliseconds(20))
            }
            gap.downloaded = controller.status(for: track.id) == .downloaded
            await fetcher?.ensureProtectedArtwork(serverID: serverID, artworkKey: albumCover, account: account)
            gap.savedCover = await cache.hasProtectedArtwork(serverID: serverID, artworkKey: albumCover, sizeBucket: .pixels1024)
            return planner
        }
        await fetcher.reconcileSharedCacheBudget(serverID: providerInstanceID)
        XCTAssertTrue(gap.downloaded, "the album never downloaded")
        XCTAssertTrue(gap.savedCover, "the download never saved its durable cover")
        let kept = await cache.hasProtectedArtwork(serverID: providerInstanceID, artworkKey: albumCover, sizeBucket: .pixels1024)
        XCTAssertTrue(kept, "a trim planned before the download completed deleted its durable cover")
        // A fresh trim protects it too, so the download really is on the list.
        await fetcher.reconcileSharedCacheBudget(serverID: providerInstanceID)
        let keptAfterFreshTrim = await cache.hasProtectedArtwork(serverID: providerInstanceID, artworkKey: albumCover,
                                                                 sizeBucket: .pixels1024)
        XCTAssertTrue(keptAfterFreshTrim)
        fetcher.cacheBudgetPlanner = nil
    }

    func testLateEvictableCoverDoesNotDiscardAPlayingResourcesWrittenPrefix() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let databaseName = "stream-range-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        controller.configure(account: .init(providerInstanceID: providerInstanceID,
            normalizedServerURL: "http://127.0.0.1:9", username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        await withCheckedContinuation { ready in
            controller.whenLocalMediaSettles { ready.resume() }
        }
        let bytes = try XCTUnwrap(Data(base64Encoded:
            "UklGRjQAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YRAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        let total = Int64(bytes.count)
        controller.setStreamingCacheBudgetBytes(total)
        try await waitUntil(timeout: .seconds(5), failureMessage: "stream budget was not applied") {
            controller.offlineLibraryStorage.cacheBudgetBytes == total
        }
        let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "current"),
            title: "Current", credits: [], albumTitle: nil, duration: .milliseconds(1), sourceContainer: .wav,
            mediaSourceID: nil, artwork: .init(seed: "cover", palette: .indigoCoral))
        let source = root.appendingPathComponent("fixture.wav")
        try bytes.write(to: source)
        let resource = controller.cachingResource(DulcetLocalFilePlaybackResource(fileURL: source,
            exactByteLength: total), track: track, expectedContainer: .wav)
        let split = total / 2
        _ = await load(resource: resource, range: .init(start: 0, endInclusive: split - 1))
        try await waitUntil(timeout: .seconds(5), failureMessage: "first range did not reach the cache file") {
            (try? self.regularFiles(in: root))?.contains {
                $0.pathExtension == "partial" && (try? Data(contentsOf: $0)) == bytes.prefix(Int(split))
            } == true
        }

        // A cover arrives after the writer reserved the whole file. The second range lands
        // after the budget planner sees the cover but before its disk executor removes it.
        let cache = DulcetArtworkDiskCache(rootDirectory: root.appendingPathComponent("covers"))
        let cover = DulcetArtworkCacheKey(serverID: providerInstanceID, artworkKey: "late", sizeBucket: .pixels256)
        await cache.insert(Data([1]), for: cover)
        let fetcher = DulcetCoreArtworkFetcher(cache: cache, databaseName: databaseName)
        fetcher.cacheBudgetPlanner = { [weak controller] serverID, intent in
            await controller?.artworkCachePlanner(serverID: serverID, intent: intent)
        }
        controller.reconcileArtworkCache = { serverID, intent in
            await fetcher.reconcileSharedCacheBudget(serverID: serverID, intent: intent)
        }
        let plan = controller.artworkCachePlan(serverID: providerInstanceID, evictableBytes: 1, pinnedBytes: 0,
                                              intent: .reconcile(reservationBytes: 0, budgetBytesOverride: nil))
        XCTAssertEqual(plan?.targetEvictableBytes, 0)
        _ = await load(resource: resource, range: .init(start: split, endInclusive: total - 1))

        try await waitUntil(timeout: .seconds(5), failureMessage: "the second range did not promote the stream") {
            controller.offlineLibraryStorage.cacheBytes == total
        }
        let offline = try XCTUnwrap(controller.offlinePlaybackAsset(for: track))
        guard case let .loaded(cached, _) = await load(resource: offline.resource, range: .init(start: 0, endInclusive: total - 1))
            else { return XCTFail("the completed stream could not be read offline") }
        XCTAssertEqual(cached, bytes)
    }

    func testQueuedTrimsRefreshStreamOwnershipBeforeRemovingAnyCover() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("stream-trim-\(UUID())")
        defer { try? FileManager.default.removeItem(at: root) }
        let cache = DulcetArtworkDiskCache(rootDirectory: root.appendingPathComponent("cache"),
                                           protectedDirectory: root.appendingPathComponent("offline"))
        let server = providerInstanceID
        let key = DulcetArtworkCacheKey(serverID: server, artworkKey: "album", sizeBucket: .pixels256)
        let bytes = Data([1, 2, 3])
        await cache.insert(bytes, for: key)
        let fetcher = DulcetCoreArtworkFetcher(cache: cache)
        var revision = 0
        var reads = 0
        var suspendFirst: CheckedContinuation<Void, Never>?
        fetcher.cacheBudgetPlanner = { _, _ in
            let snapshot = revision
            reads += 1
            if reads == 1 {
                await withCheckedContinuation { suspendFirst = $0 }
            }
            return DulcetArtworkCacheBudgetPlanning(isCurrent: { snapshot == revision }, finish: { _ in false }) { _, _ in
                ArtworkCacheBudgetPlan(targetEvictableBytes: 0, protectedArtworkKeys: [],
                                       streamedArtworkKeys: snapshot == 0 ? [] : [key.artworkKey], needsMediaTrim: false)
            }
        }
        let clear = Task { await fetcher.reconcileSharedCacheBudget(serverID: server, intent: .clear) }
        try await waitUntil(timeout: .seconds(5), failureMessage: "first trim never reached its ownership read") {
            suspendFirst != nil
        }
        // Audio finished while Clear was reading. Its completion queues a second reconciliation.
        revision += 1
        var secondStarted = false
        let completion = Task {
            secondStarted = true
            await fetcher.reconcileSharedCacheBudget(serverID: server)
        }
        try await waitUntil(timeout: .seconds(5), failureMessage: "completion never requested its trim") { secondStarted }
        XCTAssertEqual(reads, 1, "the completion must wait for Clear to finish its full trim")
        suspendFirst?.resume()
        await clear.value
        await completion.value
        XCTAssertEqual(reads, 3, "Clear must re-read the ownership change before it can delete artwork")
        let retained = await cache.saved(for: key)
        XCTAssertEqual(retained?.data, bytes)
        fetcher.cacheBudgetPlanner = nil
    }

    /// Writes the rows browsing an album leaves, which tell the downloads which cover to keep.
    private func seedBrowsedTrack(_ databaseName: String, rawID: String, albumRawID: String,
                                  albumArtworkKey: String) throws {
        let path = URL(fileURLWithPath: NSHomeDirectory())
            .appendingPathComponent("Library/Application Support/databases/\(databaseName)").path
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(path, &database), SQLITE_OK)
        defer { sqlite3_close(database) }
        let sql = """
            INSERT INTO cache_album (server_id, raw_id, title, artwork_key, issue_seq, last_access_wall)
            VALUES ('\(providerInstanceID)', '\(albumRawID)', 'Race Album', '\(albumArtworkKey)', 1, 1);
            INSERT INTO cache_track (server_id, raw_id, album_raw_id, title, issue_seq, last_access_wall)
            VALUES ('\(providerInstanceID)', '\(rawID)', '\(albumRawID)', 'Race', 1, 1);
            """
        var error: UnsafeMutablePointer<CChar>?
        let result = sqlite3_exec(database, sql, nil, nil, &error)
        let message = error.map { String(cString: $0) }
        sqlite3_free(error)
        XCTAssertEqual(result, SQLITE_OK, message ?? "")
    }

    func testDownloadBackupExclusionMissingFileDetectionRemoveAndQualityKeyedStreamCache() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, mediaEnding: .complete)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-offline-reliability-\(UUID())")
        let databaseName = "dulcet-offline-reliability-\(UUID()).db"
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral
        )
        defer {
            controller.disconnect()
            server.stop()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }

        // 1. Download root directory must exclude re-downloadable media from iCloud backup.
        let backupValues = try root.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(backupValues.isExcludedFromBackup, true)

        var missingNotices: [Int] = []
        controller.setMissingFilesHandler { count in missingNotices.append(count) }
        controller.configure(account: DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 1
        ))
        controller.setAutomaticDownloadsEnabled(false)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }

        // 2. Download a song, delete its file behind the app's back, verify detection before Play, then re-download.
        let downloadedTrack = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "missing-file-track"),
            title: "Missing File Proof",
            credits: [],
            albumTitle: "Proof Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "missing", palette: .indigoCoral)
        )
        controller.requestDownload(downloadedTrack)
        try await waitUntil(timeout: .seconds(15), failureMessage: "initial download did not complete") {
            controller.status(for: downloadedTrack.id) == .downloaded
        }
        let downloadedFiles = try regularFiles(in: root)
        XCTAssertEqual(downloadedFiles.count, 1)
        try FileManager.default.removeItem(at: downloadedFiles[0])

        controller.verifyStoredFiles()
        // The size checks run off the main actor; the repair lands back on it.
        try await waitUntil(timeout: .seconds(5), failureMessage: "the missing file was not reported") {
            missingNotices == [1]
        }
        XCTAssertEqual(controller.status(for: downloadedTrack.id), .missingFile)
        XCTAssertNil(controller.offlinePlaybackAsset(for: downloadedTrack))

        // Re-downloading restores the file immediately without retry-backoff stalling.
        controller.requestDownload(downloadedTrack)
        try await waitUntil(timeout: .seconds(15), failureMessage: "re-download after missing file did not complete") {
            controller.status(for: downloadedTrack.id) == .downloaded
        }
        // 3. Remove Download defers while the playback resource protects the file, then deletes on release.
        var activeAsset: DulcetOfflinePlaybackAsset? = controller.offlinePlaybackAsset(for: downloadedTrack)
        XCTAssertNotNil(activeAsset)
        let deferredRemoval = controller.removeDownload(downloadedTrack.id)
        XCTAssertEqual(deferredRemoval.deferredProtectedRawIDs, [downloadedTrack.id.rawID])
        XCTAssertFalse(try regularFiles(in: root).isEmpty, "file must stay open while playback resource holds it")

        activeAsset = nil
        try await waitUntil(timeout: .seconds(5), failureMessage: "deferred Remove Download did not delete after playback released") {
            controller.status(for: downloadedTrack.id) == .notDownloaded &&
                ((try? self.regularFiles(in: root).isEmpty) == true)
        }
        XCTAssertNil(controller.offlinePlaybackAsset(for: downloadedTrack))

        // Immediate Remove Download when no playback resource holds the track deletes at once.
        controller.requestDownload(downloadedTrack)
        try await waitUntil(timeout: .seconds(15), failureMessage: "re-download before immediate removal did not complete") {
            controller.status(for: downloadedTrack.id) == .downloaded
        }
        let immediateRemoval = controller.removeDownload(downloadedTrack.id)
        XCTAssertEqual(immediateRemoval.removedRawIDs, [downloadedTrack.id.rawID])
        XCTAssertEqual(controller.status(for: downloadedTrack.id), .notDownloaded)
        XCTAssertNil(controller.offlinePlaybackAsset(for: downloadedTrack))
        XCTAssertTrue(try regularFiles(in: root).isEmpty)

        // 4. Quality-keyed cellular stream cache: replay at 96 kbps hits cache, Wi-Fi Original does not online, offline falls back.
        let streamedTrack = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "cellular-stream-track"),
            title: "Cellular Transcode Proof",
            credits: [],
            albumTitle: "Proof Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "cellular", palette: .indigoCoral)
        )
        let wire = ApplePlaybackWireClient(account: PlaybackEndpointAccount(
            providerInstanceId: providerInstanceID,
            normalizedBaseUrl: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHttp: true
        ))
        defer { wire.close() }
        let context = DownloadIntegrationContext(
            controller: controller,
            downloadRoot: root,
            baseURL: server.baseURL.absoluteString,
            databaseName: databaseName
        )
        let wrappedPlan = try await resolveStreamingPlan(
            wire: wire,
            context: context,
            track: streamedTrack,
            quality: .kbps96
        )
        let resource = try XCTUnwrap(wrappedPlan.resource as? any DulcetPlaybackResourceLoading)
        let streamOutcome = await load(resource: resource, range: .init(start: 0, endInclusive: Int64(audio.count - 1)))
        guard case let .loaded(streamBytes, _) = streamOutcome else {
            XCTFail("cellular stream load failed")
            return
        }
        XCTAssertEqual(streamBytes, audio)
        try await waitUntil(timeout: .seconds(5), failureMessage: "cellular 96 kbps stream did not promote to cache") {
            controller.offlinePlaybackAsset(
                for: streamedTrack,
                preferredQualityWireName: StreamingQuality.kbps96.wireName,
                allowLowerQualityFallback: false
            ) != nil
        }
        // Wi-Fi Original online must NOT serve the 96 kbps cellular transcode.
        XCTAssertNil(controller.offlinePlaybackAsset(
            for: streamedTrack,
            preferredQualityWireName: StreamingQuality.original.wireName,
            allowLowerQualityFallback: false
        ))
        // Offline falls back to the cached 96 kbps copy.
        XCTAssertNotNil(controller.offlinePlaybackAsset(
            for: streamedTrack,
            preferredQualityWireName: StreamingQuality.original.wireName,
            allowLowerQualityFallback: true
        ))
    }

    func testDownloadsWaitForWiFiDownloadNowIsScopedAndRunawayFailuresStop() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-wifi-cap-\(UUID())")
        let databaseName = "dulcet-wifi-cap-\(UUID()).db"
        let suiteName = "dulcet.test.wifi.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defaults.removePersistentDomain(forName: suiteName)
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral,
            defaults: defaults
        )
        defer {
            controller.disconnect()
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let providerInstanceID = "loopback-wifi-cap"
        let account = DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 1
        )
        controller.configure(account: account)
        controller.setAutomaticDownloadContactPermitted(true)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }

        // Put device on a cellular/expensive network with automatic cellular downloads OFF (default).
        XCTAssertFalse(controller.automaticDownloadsOnCellular)
        controller.setNetworkExpensiveOrConstrained(true)

        // The ordinary tap waits. Only the separate Download Now action allows cellular.
        let manualTrack = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "manual-cellular-track"),
            title: "Manual Cellular",
            credits: [],
            albumTitle: "Cellular Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "m", palette: .indigoCoral)
        )
        controller.requestDownload(manualTrack)
        let otherTrack = rejectionTrack("held-beside-override", provider: providerInstanceID)
        controller.requestDownload(otherTrack)
        XCTAssertEqual(controller.status(for: manualTrack.id), .waitingForWiFi)
        XCTAssertEqual(controller.status(for: otherTrack.id), .waitingForWiFi)
        XCTAssertFalse(server.requestPaths.contains { $0.contains("stream") })
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        let seedAlbums = """
            INSERT OR REPLACE INTO cache_track(server_id,raw_id,album_raw_id,album_ordinal,title,issue_seq,last_access_wall)
            VALUES ('loopback-wifi-cap','manual-cellular-track','manual-album',0,'Fixture',1,1),
                   ('loopback-wifi-cap','held-beside-override','held-album',0,'Fixture',1,1);
            """
        let seedResult = sqlite3_exec(database, seedAlbums, nil, nil, nil)
        sqlite3_close(database)
        XCTAssertEqual(seedResult, SQLITE_OK)
        let manualAlbumID = DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: "manual-album")
        let heldAlbumID = DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: "held-album")
        // The getter is read by menus. It reads the last publication without consulting storage.
        XCTAssertFalse(controller.albumHasDownloadsWaitingForWiFi(manualAlbumID))
        try await waitUntil(timeout: .seconds(5), failureMessage: "the waiting albums were not published") {
            controller.albumHasDownloadsWaitingForWiFi(manualAlbumID) &&
                controller.albumHasDownloadsWaitingForWiFi(heldAlbumID)
        }
        controller.downloadNow(manualTrack)
        try await waitUntil(timeout: .seconds(15), failureMessage: "Download Now did not complete on cellular") {
            controller.status(for: manualTrack.id) == .downloaded
        }

        try await waitUntil(timeout: .seconds(5), failureMessage: "the override did not update the waiting albums") {
            !controller.albumHasDownloadsWaitingForWiFi(manualAlbumID) &&
                controller.albumHasDownloadsWaitingForWiFi(heldAlbumID)
        }

        XCTAssertEqual(controller.status(for: otherTrack.id), .waitingForWiFi)
        XCTAssertFalse(controller.automaticDownloadsOnCellular)
        XCTAssertFalse(server.requestQueries.contains { $0.contains("id=held-beside-override") })
        // Isolate the retry witness from the earlier queue before preparing it by the legacy facade.
        controller.removeDownload(otherTrack.id)

        // Verify runaway download retries stop cleanly at the core ceiling (5 attempts), do not
        // strand another queued download behind them, and can be reset by an explicit manual tap.
        let facade = AppleDownloadClient(
            account: PlaybackEndpointAccount(
                providerInstanceId: providerInstanceID,
                normalizedBaseUrl: server.baseURL.absoluteString,
                username: fixtureUsername,
                password: fixturePassword,
                allowLocalHttp: true
            ),
            databaseName: databaseName,
            downloadRootPath: root.path
        )
        defer { facade.close() }
        XCTAssertNil(facade.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
        let brokenTrackID = DulcetProviderItemID(providerInstanceID: providerInstanceID, rawID: "broken-loop-track")
        let prepExpectation = expectation(description: "prepare broken track")
        var preparedID: String?
        _ = facade.startPrepareOriginalDownload(
            rawId: brokenTrackID.rawID,
            sourceContainer: .mp3,
            durationMilliseconds: 31_000,
            credentialGeneration: 1,
            wallClockMilliseconds: 10_000,
            diskBudgetBytes: 100_000_000,
            unknownLengthReservationBytes: 1_000_000
        ) { outcome in
            XCTAssertEqual(outcome.prepared?.rawId, brokenTrackID.rawID)
            preparedID = outcome.prepared?.downloadIdentifier
            prepExpectation.fulfill()
        }
        await fulfillment(of: [prepExpectation], timeout: 10)
        let brokenDownloadID = try XCTUnwrap(preparedID)
        XCTAssertTrue(facade.enqueueOriginalDownload(
            rawId: brokenTrackID.rawID, sourceContainer: .mp3, durationMilliseconds: 31_000,
            credentialGeneration: 1, wallClockMilliseconds: 10_000, downloadNow: true
        ))
        XCTAssertTrue(facade.hasMeteredOverride(downloadIdentifier: brokenDownloadID))
        var exhaustedAtAttempt = 0
        for attempt in 1 ... 10 {
            let outcome = facade.recordFailure(downloadIdentifier: brokenDownloadID, wallClockMilliseconds: Int64(10_000 + attempt * 1000))
            if outcome.retryExhausted {
                exhaustedAtAttempt = attempt
                XCTAssertEqual(outcome.state, "failed")
                break
            }
        }
        XCTAssertEqual(exhaustedAtAttempt, 5, "automatic download retries must stop after 5 failures")
        XCTAssertEqual(facade.status(rawId: brokenTrackID.rawID).state, "failed")
        XCTAssertTrue(facade.status(rawId: brokenTrackID.rawID).retryExhausted)
        controller.requestDownload(rejectionTrack(brokenTrackID.rawID, provider: providerInstanceID))
        XCTAssertEqual(controller.status(for: brokenTrackID), .waitingForWiFi)
        XCTAssertFalse(facade.hasMeteredOverride(downloadIdentifier: brokenDownloadID))

        // Turning cellular downloads on updates persisted preference and keeps the controller usable.
        controller.setAutomaticDownloadsOnCellular(true)
        XCTAssertTrue(controller.automaticDownloadsOnCellular)
        XCTAssertTrue(controller.offlineLibraryStorage.automaticDownloadsOnCellular)
    }

    func testBackgroundSessionStagesAnAlbumAndLeavesWiFiUncapped() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: Data(contentsOf: audioURL), answersIdentity: true, holdStreams: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-background-\(UUID())")
        let databaseName = "dulcet-background-\(UUID()).db"
        let suiteName = "dulcet.test.background.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let session = URLSessionConfiguration.background(withIdentifier: suiteName)
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName, downloadRootURL: root, sessionConfiguration: session,
            unknownLengthReservationBytes: 1_000_000, defaults: defaults
        )
        defer {
            controller.disconnect()
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let provider = "loopback-background-staging"
        controller.setNetworkExpensiveOrConstrained(true)
        controller.configure(account: .init(providerInstanceID: provider,
            normalizedServerURL: server.baseURL.absoluteString, username: fixtureUsername,
            password: fixturePassword, allowLocalHTTP: true, credentialGeneration: 1))
        try await waitUntil(timeout: .seconds(5), failureMessage: "downloads did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }

        let tracks = (1...52).map { rejectionTrack("background-track-\($0)", provider: provider) }
        tracks.forEach(controller.requestDownload)
        try await assertBackgroundTasks(controller, count: 50)
        XCTAssertTrue(tracks.allSatisfy { controller.status(for: $0.id) == .waitingForWiFi })

        // No transfer completes. The unrestricted path must submit the rest without a completion wake.
        controller.setNetworkExpensiveOrConstrained(false)
        try await assertBackgroundTasks(controller, count: tracks.count)
        server.releaseStreams()
        // The system takes the songs of a server it had to wait for six at a time, often 15 s apart: 2 to 88 s in all, whatever this app does.
        try await waitUntil(timeout: .seconds(150), failureMessage: "the album did not finish") {
            tracks.allSatisfy { controller.status(for: $0.id) == .downloaded }
        }
    }

    private func assertBackgroundTasks(_ controller: DulcetCoreDownloadController, count: Int) async throws {
        let clock = ContinuousClock()
        let timeout = clock.now.advanced(by: .seconds(18))
        while true {
            let tasks = await controller.allSessionTasks().filter { $0.taskDescription != nil }
            if tasks.count >= count || clock.now >= timeout {
                XCTAssertEqual(tasks.count, count)
                XCTAssertTrue(tasks.allSatisfy {
                    $0.originalRequest?.allowsCellularAccess == false &&
                    $0.originalRequest?.allowsExpensiveNetworkAccess == false &&
                    $0.originalRequest?.allowsConstrainedNetworkAccess == false
                })
                return
            }
            try await Task.sleep(for: .milliseconds(100))
        }
    }

    func testLeavingWiFiFiveTimesPausesAutomaticDownloadWithoutRecordingFailure() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, holdStreams: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-wifi-5x-\(UUID())")
        let databaseName = "dulcet-wifi-5x-\(UUID()).db"
        let suiteName = "dulcet.test.wifi5x.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defaults.removePersistentDomain(forName: suiteName)
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral,
            defaults: defaults
        )
        let providerInstanceID = "loopback-wifi-5x"
        let account = DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 1
        )
        let inspector = AppleDownloadClient(
            account: PlaybackEndpointAccount(
                providerInstanceId: providerInstanceID,
                normalizedBaseUrl: server.baseURL.absoluteString,
                username: fixtureUsername,
                password: fixturePassword,
                allowLocalHttp: true
            ),
            databaseName: databaseName,
            downloadRootPath: root.path
        )
        defer {
            inspector.close()
            controller.disconnect()
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        var stoppedNotices = 0
        controller.setDownloadStoppedNoticeHandler { stoppedNotices += 1 }
        controller.configure(account: account)
        controller.setAutomaticDownloadContactPermitted(true)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        XCTAssertNil(inspector.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)

        let autoTrack = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "auto-wifi-5x-track"),
            title: "Auto Wi-Fi Track",
            credits: [],
            albumTitle: "Wi-Fi Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "w", palette: .indigoCoral),
            albumID: .init(providerInstanceID: providerInstanceID, rawID: "auto-wifi-album")
        )
        // Enqueue the download while the loopback server holds the stream open, then mark its
        // retention row automatic-only before exercising five mid-transfer Wi-Fi departures.
        controller.setAutomaticDownloadsEnabled(true)
        controller.requestDownload(autoTrack)
        try await waitUntil(timeout: .seconds(10), failureMessage: "initial download did not reach wire") {
            server.requestPaths.filter { $0.contains("stream") }.count >= 1
        }
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var dbHandle: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &dbHandle), SQLITE_OK)
        XCTAssertEqual(
            sqlite3_exec(
                dbHandle,
                "UPDATE offline_media_retention SET explicit_download = 0, automatic_download = 1 WHERE raw_id = 'auto-wifi-5x-track';",
                nil, nil, nil
            ),
            SQLITE_OK
        )
        sqlite3_close(dbHandle)

        // Leave Wi-Fi five times while the automatic download is in flight on the wire.
        for departure in 1 ... 5 {
            try await waitUntil(timeout: .seconds(10), failureMessage: "automatic download did not start on Wi-Fi (#\(departure))") {
                server.requestPaths.filter { $0.contains("stream") }.count >= departure
            }
            controller.setNetworkExpensiveOrConstrained(true)
            try await waitUntil(timeout: .seconds(10), failureMessage: "automatic download did not pause to waitingForWiFi (#\(departure))") {
                controller.status(for: autoTrack.id) == .waitingForWiFi
            }
            XCTAssertEqual(inspector.retryAttemptCount(rawId: autoTrack.id.rawID), 0,
                "leaving Wi-Fi (#\(departure)) must never record a failure")
            XCTAssertEqual(stoppedNotices, 0, "leaving Wi-Fi must not post a stopped-download failure notice")
            if departure < 5 {
                controller.setNetworkExpensiveOrConstrained(false)
            }
        }

        // Return to Wi-Fi after five departures and allow the server to deliver the audio: completes with 0 failures.
        server.releaseStreams()
        controller.setNetworkExpensiveOrConstrained(false)
        try await waitUntil(timeout: .seconds(15), failureMessage: "automatic download did not complete after 5 Wi-Fi departures") {
            controller.status(for: autoTrack.id) == .downloaded
        }
        XCTAssertEqual(inspector.retryAttemptCount(rawId: autoTrack.id.rawID), 0)
        XCTAssertEqual(stoppedNotices, 0)
    }

    func testWaitingAutomaticDownloadResumesImmediatelyWhenWiFiReturnsAfterOfflineValidationFailure() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, holdStreams: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-wifi-offline-resume-\(UUID())")
        let databaseName = "dulcet-wifi-offline-resume-\(UUID()).db"
        let suiteName = "dulcet-wifi-offline-resume-\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let providerInstanceID = "wifi-offline-resume-\(UUID())"
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName,
            providerInstanceId: providerInstanceID,
            identity: #"["navidrome",""]"#
        ))
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral,
            defaults: defaults
        )
        let account = DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 1
        )
        defer {
            controller.disconnect()
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        controller.configure(account: account)
        controller.setAutomaticDownloadContactPermitted(true)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }

        // Start a download on Wi-Fi and convert its retention to automatic-only.
        let autoTrack = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "auto-wifi-offline-track"),
            title: "Auto Offline Track",
            credits: [],
            albumTitle: "Wi-Fi Return Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "w", palette: .indigoCoral),
            albumID: .init(providerInstanceID: providerInstanceID, rawID: "auto-wifi-offline-album")
        )
        controller.setAutomaticDownloadsEnabled(true)
        controller.requestDownload(autoTrack)
        try await waitUntil(timeout: .seconds(10), failureMessage: "initial stream did not start") {
            server.requestPaths.filter { $0.contains("stream") }.count >= 1
        }
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var dbHandle: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &dbHandle), SQLITE_OK)
        XCTAssertEqual(
            sqlite3_exec(
                dbHandle,
                "UPDATE offline_media_retention SET explicit_download = 0, automatic_download = 1 WHERE raw_id = 'auto-wifi-offline-track';",
                nil, nil, nil
            ),
            SQLITE_OK
        )
        sqlite3_close(dbHandle)

        // Simulate leaving Wi-Fi onto cellular while the home server is unreachable:
        // validation fails and drops remoteEligible to false, and the automatic download waits for Wi-Fi.
        server.setOffline(true)
        controller.setNetworkExpensiveOrConstrained(true)
        try await waitUntil(timeout: .seconds(10), failureMessage: "automatic download did not enter waitingForWiFi") {
            controller.status(for: autoTrack.id) == .waitingForWiFi
        }
        // Open the account again while offline, so its check of the server fails (as after a real LTE validation failure).
        // Keep automatic contact off so the synthetic automatic row isn't pruned by My Library sync.
        controller.setAutomaticDownloadContactPermitted(false)
        controller.disconnect()
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "offline validation did not hit server") {
            server.requestPaths.filter { $0.contains("ping") }.count >= 2 &&
                controller.status(for: autoTrack.id) == .waitingForWiFi
        }
        XCTAssertEqual(controller.status(for: autoTrack.id), .waitingForWiFi)

        // Return to Wi-Fi with the server reachable: controller must revalidate remoteEligible
        // immediately (without waiting for a 30 s retry timer) and finish the waiting download.
        server.setOffline(false)
        server.releaseStreams()
        controller.setNetworkExpensiveOrConstrained(false)
        try await waitUntil(timeout: .seconds(10), failureMessage: "waiting automatic download stalled after Wi-Fi returned") {
            controller.status(for: autoTrack.id) == .downloaded
        }
    }

    func testPendingManualDownloadShowsQueuedWhileValidationIsPendingAndCompletesOnRecovery() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        server.holdIdentityAnswers()
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-pending-queued-\(UUID())")
        let databaseName = "dulcet-pending-queued-\(UUID()).db"
        let suiteName = "dulcet-pending-queued-\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let providerInstanceID = "pending-queued-\(UUID())"
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName,
            providerInstanceId: providerInstanceID,
            identity: #"["navidrome",""]"#
        ))
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral,
            defaults: defaults
        )
        let account = DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 1
        )
        defer {
            controller.disconnect()
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }

        let track = DulcetTrack(
            id: .init(providerInstanceID: providerInstanceID, rawID: "manual-pending-track"),
            title: "Pending Manual",
            credits: [],
            albumTitle: "Pending Album",
            duration: .seconds(31),
            sourceContainer: .mp3,
            mediaSourceID: nil,
            artwork: .init(seed: "p", palette: .indigoCoral),
            albumID: .init(providerInstanceID: providerInstanceID, rawID: "pending-album")
        )
        controller.requestDownload(track)
        XCTAssertEqual(controller.status(for: track.id), .queued,
            "A manual download queued while validation is pending must report .queued rather than vanishing")

        try await waitUntil(timeout: .seconds(5), failureMessage: "queued download did not start validation") {
            server.hasHeldIdentityAnswer
        }
        // The path returning supersedes any validation from the previous path.
        controller.networkPathChanged(reachable: false, restricted: false)
        controller.networkPathChanged(reachable: true, restricted: false)
        try await waitUntil(timeout: .seconds(5), failureMessage: "returning path did not start a new validation") {
            server.requestPaths.filter { $0.contains("ping") }.count >= 2
        }
        server.releaseIdentityAnswers()
        try await waitUntil(timeout: .seconds(10), failureMessage: "pending manual download did not complete after recovery") {
            controller.status(for: track.id) == .downloaded
        }
    }

    func testWaitingManualDownloadSurvivesControllerRelaunch() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: Data(contentsOf: audioURL), answersIdentity: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("waiting-relaunch-\(UUID())")
        let databaseName = "waiting-relaunch-\(UUID()).db"
        let suiteName = "waiting-relaunch-\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let provider = "waiting-relaunch"
        let account = DulcetPlaybackAccount(
            providerInstanceID: provider, normalizedServerURL: server.baseURL.absoluteString,
            username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: true, credentialGeneration: 1
        )
        func launch() -> DulcetCoreDownloadController {
            let controller = DulcetCoreDownloadController(
                databaseName: databaseName, downloadRootURL: root,
                sessionConfiguration: .ephemeral, defaults: defaults
            )
            controller.networkPathChanged(reachable: true, restricted: true)
            controller.configure(account: account)
            return controller
        }
        defer {
            server.stop()
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let track = rejectionTrack("held-across-relaunch", provider: provider)
        let first = launch()
        try await waitUntil(timeout: .seconds(5), failureMessage: "first controller did not reconcile") {
            first.activeProviderInstanceID == provider
        }
        first.requestDownload(track)
        XCTAssertEqual(first.status(for: track.id), .waitingForWiFi)
        first.disconnect()

        let restored = launch()
        defer { restored.disconnect() }
        try await waitUntil(timeout: .seconds(5), failureMessage: "relaunch did not restore the waiting intent") {
            restored.status(for: track.id) == .waitingForWiFi
        }
        XCTAssertFalse(server.requestPaths.contains { $0.contains("stream") })
        restored.networkPathChanged(reachable: true, restricted: false)
        try await waitUntil(timeout: .seconds(10), failureMessage: "restored download did not resume on Wi-Fi") {
            restored.status(for: track.id) == .downloaded
        }
    }

    func testChunkedDownloadsRequireTheTerminatingChunkBeforePromotion() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        for ending in ProductionPathLoopbackServer.MediaEnding.allCases {
            let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, mediaEnding: ending)
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-chunked-download-\(UUID())")
            let databaseName = "dulcet-chunked-download-\(UUID()).db"
            let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                          sessionConfiguration: .ephemeral)
            defer {
                controller.disconnect(); server.stop()
                try? FileManager.default.removeItem(at: root)
                removeAdapterTestDatabase(databaseName)
            }
            controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
                normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
                allowLocalHTTP: true, credentialGeneration: 1))
            controller.setAutomaticDownloadsEnabled(false)
            let track = rejectionTrack("chunked-download")
            controller.requestDownload(track)
            try await waitUntil(timeout: .seconds(10), failureMessage: "chunked download never completed or failed") {
                [.downloaded, .interrupted, .failed].contains(controller.status(for: track.id))
            }
            if ending == .complete {
                XCTAssertEqual(controller.status(for: track.id), .downloaded)
                XCTAssertNotNil(controller.offlinePlaybackAsset(for: track))
                XCTAssertGreaterThanOrEqual(server.requestQueries.count, 1, "the fixture must serve the actual download")
            } else {
                XCTAssertEqual(controller.status(for: track.id), .interrupted)
                XCTAssertNil(controller.offlinePlaybackAsset(for: track), "a cut-off song must never be playable offline")
                XCTAssertEqual(controller.offlineLibraryStorage.downloadBytes, 0)
            }
        }
    }

    func testStrictDownloadRedirectWaitsForItsDestinationAndRejectsLoops() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        for rejectLoop in [false, true] {
            let target = try ProductionPathLoopbackServer(audio: audio, holdStreams: true)
            let source = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true,
                mediaEnding: .complete, redirectAfterFirstStream: rejectLoop ? .loop : .destination(target.baseURL))
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-redirect-download-\(UUID())")
            let databaseName = "dulcet-redirect-download-\(UUID()).db"
            let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                sessionConfiguration: .ephemeral)
            defer {
                controller.disconnect(); source.stop(); target.stop()
                try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName)
            }
            controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
                normalizedServerURL: source.baseURL.absoluteString, username: "fixture", password: "fixture",
                allowLocalHTTP: true, credentialGeneration: 1))
            controller.setAutomaticDownloadsEnabled(false)
            let track = rejectionTrack("redirect-download")
            controller.requestDownload(track)
            if rejectLoop {
                try await waitUntil(timeout: .seconds(5), failureMessage: "refused strict download redirect did not finish") {
                    [.interrupted, .failed].contains(controller.status(for: track.id))
                }
                // One initial download, one strict replacement, and five allowed redirect hops.
                XCTAssertEqual(source.requestQueries.count, 7, "the strict replacement must reach the five-redirect policy limit")
                XCTAssertEqual(target.requestQueries.count, 0)
                XCTAssertNil(controller.offlinePlaybackAsset(for: track))
                XCTAssertEqual(controller.offlineLibraryStorage.downloadBytes, 0)
            } else {
                try await waitUntil(timeout: .seconds(5), failureMessage: "strict download redirect never reached its destination") {
                    target.requestQueries.count == 1
                }
                XCTAssertEqual(source.requestQueries.count, 2, "only the strict replacement redirects")
                XCTAssertNil(controller.offlinePlaybackAsset(for: track), "a held destination has supplied no bytes to promote")
                XCTAssertFalse([.downloaded, .interrupted, .failed].contains(controller.status(for: track.id)))
                target.releaseStreams()
                try await waitUntil(timeout: .seconds(5), failureMessage: "redirected strict download did not promote its complete response") {
                    controller.status(for: track.id) == .downloaded
                }
                XCTAssertNotNil(controller.offlinePlaybackAsset(for: track))
                XCTAssertEqual(controller.offlineLibraryStorage.downloadBytes, Int64(audio.count))
            }
        }
    }

    func testAnUnknownLengthDeliveryCannotStartReplacementBeforeAccountAuthority() async throws {
        let server = try ProductionPathLoopbackServer(audio: Data("ID3socket-delivery".utf8), mediaEnding: .chunkBoundary)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-unowned-framing-\(UUID())")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let databaseName = "dulcet-unowned-framing-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let session = URLSession(configuration: .ephemeral)
        defer {
            controller.disconnect(); session.invalidateAndCancel()
            try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName)
        }
        let holder = NativeFramingTaskHolder()
        let delivered: URL = try await withCheckedThrowingContinuation { continuation in
            let task = session.downloadTask(with: server.baseURL.appendingPathComponent("rest/download.view")) { location, _, error in
                do {
                    if let error { throw error }
                    let saved = root.appendingPathComponent("os-delivery")
                    try FileManager.default.copyItem(at: XCTUnwrap(location), to: saved)
                    continuation.resume(returning: saved)
                } catch { continuation.resume(throwing: error) }
            }
            holder.task = task
            task.taskDescription = "unowned-download"
            task.resume()
        }
        let task = try XCTUnwrap(holder.task)
        controller.urlSession(session, downloadTask: task, didFinishDownloadingTo: delivered)
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(server.requestQueries.count, 1, "unconfirmed OS delivery must not resend its credentials")
        XCTAssertFalse(FileManager.default.fileExists(atPath: delivered.path))
    }

    func testRestoredOwnedChunkedDeliveryValidatesIdentityBeforeItsReplacement() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: Data(contentsOf: audioURL), answersIdentity: true, mediaEnding: .complete)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-restored-framing-\(UUID())")
        let databaseName = "dulcet-restored-framing-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let session = URLSession(configuration: .ephemeral)
        defer {
            controller.disconnect(); session.invalidateAndCancel(); server.stop()
            try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName)
        }
        var prepared: (() -> Void)?
        controller.preparedDownloadDelivery = { prepared = $0 }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("restored-framing")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(5), failureMessage: "owned download was not prepared") { prepared != nil }
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        defer { sqlite3_close(database) }
        var statement: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(database, "SELECT download_id FROM download WHERE raw_id='restored-framing'", -1, &statement, nil), SQLITE_OK)
        defer { sqlite3_finalize(statement) }
        XCTAssertEqual(sqlite3_step(statement), SQLITE_ROW)
        let identifier = String(cString: try XCTUnwrap(sqlite3_column_text(statement, 0)))
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let holder = NativeFramingTaskHolder()
        let delivered: URL = try await withCheckedThrowingContinuation { continuation in
            let task = session.downloadTask(with: server.baseURL.appendingPathComponent("rest/download.view")) { location, _, error in
                do {
                    if let error { throw error }
                    let saved = root.appendingPathComponent("restored-os-delivery")
                    try FileManager.default.copyItem(at: XCTUnwrap(location), to: saved)
                    continuation.resume(returning: saved)
                } catch { continuation.resume(throwing: error) }
            }
            holder.task = task; task.taskDescription = identifier; task.resume()
        }
        server.holdIdentityAnswers()
        controller.urlSession(session, downloadTask: try XCTUnwrap(holder.task), didFinishDownloadingTo: delivered)
        try await waitUntil(timeout: .seconds(5), failureMessage: "restored delivery skipped identity validation") {
            server.hasHeldIdentityAnswer
        }
        XCTAssertEqual(server.requestQueries.count, 1, "replacement must wait for current identity confirmation")
        XCTAssertNil(controller.offlinePlaybackAsset(for: track))
        server.releaseIdentityAnswers()
        try await waitUntil(timeout: .seconds(5), failureMessage: "confirmed restored delivery did not finish its strict replacement") {
            controller.status(for: track.id) == .downloaded
        }
        XCTAssertEqual(server.requestQueries.count, 2)
        XCTAssertNotNil(controller.offlinePlaybackAsset(for: track))
    }

    func testRejectingIdentityCancelsAnActiveStrictReplacement() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: Data(contentsOf: audioURL), answersIdentity: true,
            mediaEnding: .complete, holdAfterFirstStream: true)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-retired-framing-\(UUID())")
        let databaseName = "dulcet-retired-framing-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect(); server.stop()
            try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName)
        }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("held-framing")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(10), failureMessage: "strict replacement never reached the held socket") {
            server.requestQueries.count == 2
        }
        controller.rejectServerIdentity()
        try await waitUntil(timeout: .seconds(5), failureMessage: "identity rejection did not close the replacement socket") {
            server.closedHeldStreams > 0
        }
        server.releaseStreams()
        await Task.yield()
        XCTAssertNil(controller.offlinePlaybackAsset(for: track))
        XCTAssertEqual(controller.offlineLibraryStorage.downloadBytes, 0)
    }

    func testAutomaticDownloadPreferenceIsNotLostDuringSameAccountReconciliation() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-pending-setting-\(UUID())")
        let databaseName = "dulcet-pending-setting-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://media.example.invalid", username: "fixture", password: "fixture",
            allowLocalHTTP: false, credentialGeneration: 1)
        let readyBudget: Int64 = 1_024 * 1_024 * 1_024
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "initial account did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes == readyBudget
        }
        XCTAssertTrue(controller.offlineLibraryStorage.automaticDownloadsEnabled)

        // Keep configure and the action in one MainActor turn: the real URLSession
        // enumeration callback cannot finish reconciliation before this user intent.
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        // A second same-binding configure must not erase an accepted preference either.
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "replacement account did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes == readyBudget
        }
        XCTAssertFalse(controller.offlineLibraryStorage.automaticDownloadsEnabled,
                       "Automatic Downloads off must survive asynchronous same-account reconciliation")
        let persisted = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL, username: account.username,
            password: account.password, allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
        defer { persisted.close() }
        XCTAssertNil(persisted.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
        XCTAssertFalse(persisted.offlineLibraryStorage().automaticDownloadsEnabled,
                       "The preference must be durable, not only an optimistic switch value")
    }

    func testPendingAutomaticDownloadPreferenceUsesLatestIntentAndDoesNotCrossAccounts() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-setting-scope-\(UUID())")
        let databaseName = "dulcet-setting-scope-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://media.example.invalid", username: "fixture", password: "fixture",
            allowLocalHTTP: false, credentialGeneration: 1)
        let readyBudget: Int64 = 1_024 * 1_024 * 1_024
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "initial account did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes == readyBudget
        }
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        controller.setAutomaticDownloadsEnabled(true)
        controller.setAutomaticDownloadsEnabled(false)
        try await waitUntil(timeout: .seconds(5), failureMessage: "same account did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes == readyBudget
        }
        XCTAssertFalse(controller.offlineLibraryStorage.automaticDownloadsEnabled,
                       "The most recent preference must win while reconciliation is pending")

        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "different-setting-owner",
            normalizedServerURL: account.normalizedServerURL, username: "another", password: "fixture",
            allowLocalHTTP: false, credentialGeneration: 1))
        try await waitUntil(timeout: .seconds(5), failureMessage: "different account did not reconcile") {
            controller.offlineLibraryStorage.cacheBudgetBytes == readyBudget
        }
        XCTAssertTrue(controller.offlineLibraryStorage.automaticDownloadsEnabled,
                      "A pending action for the previous account must not turn off another account's downloads")
    }

    /// No network fixture: use the real facade to validate/promote bytes, then the real Swift
    /// adapter to resolve the same raw ID before and after a saved-account binding edit.
    func testRebindingTheSameProviderRejectsPriorLocalBytesAndLateCacheCallbacks() async throws {
        for editUsername in [false, true] {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-rebind-\(UUID())")
            let databaseName = "dulcet-rebind-\(UUID()).db"
            defer {
                try? FileManager.default.removeItem(at: root)
                removeAdapterTestDatabase(databaseName)
            }
            let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
                normalizedServerURL: "https://media.example.invalid", username: "first", password: "fixture",
                allowLocalHTTP: false, credentialGeneration: 1)
            let bytes = try XCTUnwrap(Data(base64Encoded: "UklGRjQAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YRAAAAAAAAAAAAAAAAAAAAAAAAAA"))
            let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
                normalizedBaseUrl: account.normalizedServerURL, username: account.username,
                password: account.password, allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
            defer { seed.close() }
            XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
            let write = try XCTUnwrap(seed.beginStreamingCache(rawId: "same-raw-id", container: .wav,
                totalLength: Int64(bytes.count), durationMilliseconds: 1, rangeStart: 0,
                credentialGeneration: 1, wallClockMilliseconds: 1))
            XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
            XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
            let previousFilePath = try XCTUnwrap(seed.localPlaybackPlan(rawId: "same-raw-id").plan?.filePath)
            seed.close()
            let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                          sessionConfiguration: .ephemeral)
            defer { controller.disconnect() }
            let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "same-raw-id"),
                title: "Binding control", credits: [], albumTitle: nil, duration: .milliseconds(1), sourceContainer: .wav, mediaSourceID: nil,
                artwork: DulcetArtwork(seed: "binding-control", palette: .indigoCoral))
            controller.configure(account: account)
            try await waitUntil(timeout: .seconds(5), failureMessage: "same binding did not retain validated cache") {
                controller.offlineLibraryStorage.cacheBytes == Int64(bytes.count)
            }
            XCTAssertNotNil(controller.offlinePlaybackAsset(for: track), "same URL and username must retain local bytes")
            let sourceURL = root.appendingPathComponent("late-playback.wav")
            try bytes.write(to: sourceURL)
            let late = controller.cachingResource(DulcetLocalFilePlaybackResource(fileURL: sourceURL,
                exactByteLength: Int64(bytes.count)), track: track, expectedContainer: .wav)
            controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
                normalizedServerURL: editUsername ? account.normalizedServerURL : "https://other.example.invalid",
                username: editUsername ? "second" : account.username, password: "fixture",
                allowLocalHTTP: false, credentialGeneration: 2))
            try await waitUntil(timeout: .seconds(5), failureMessage: "new binding did not reconcile") {
                controller.offlineLibraryStorage.cacheBudgetBytes > 0
            }
            XCTAssertNil(controller.offlinePlaybackAsset(for: track), "same raw ID must not resolve prior binding bytes")
            XCTAssertFalse(FileManager.default.fileExists(atPath: previousFilePath), "old binding file must actually be purged")
            let lateResult = await load(resource: late, range: .init(start: 0, endInclusive: Int64(bytes.count - 1)))
            if case let .loaded(data, _) = lateResult { XCTAssertEqual(data, bytes) }
            else { XCTFail("old resource must actually deliver bytes to exercise stale-tap rejection") }
            // Drain the tap's main-actor callback rather than depending on a network request.
            await Task.yield()
            await Task.yield()
            XCTAssertEqual(controller.offlineLibraryStorage.cacheBytes, 0, "old playback tap must not publish into new binding")
            XCTAssertNil(controller.offlinePlaybackAsset(for: track))
        }
    }

    func testRemovingAndRequestingAgainStartsOnlyTheNewDownload() async throws {
        try await removeProtectedDownload(requestBeforeDelivery: true)
        try await removeProtectedDownload(requestBeforeDelivery: false)
    }

    private func removeProtectedDownload(requestBeforeDelivery: Bool) async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-remove-race-\(UUID())")
        let name = "dulcet-remove-race-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1)
        let controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { controller.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        var held: (() -> Void)?
        controller.preparedDownloadDelivery = { held = $0 }
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("requested-again")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Real core preparation did not complete") { held != nil }
        let deliver = try XCTUnwrap(held)
        controller.preparedDownloadDelivery = nil
        let playing = controller.cachingResource(DulcetLocalFilePlaybackResource(fileURL: audioURL,
            exactByteLength: Int64(audio.count)), track: track, expectedContainer: .mp3)
        defer { withExtendedLifetime(playing) {} }
        XCTAssertTrue(controller.removeDownload(track.id).removedRawIDs.contains(track.id.rawID))
        if requestBeforeDelivery { controller.requestDownload(track) }
        deliver()
        if !requestBeforeDelivery { controller.requestDownload(track) }
        try await waitUntil(timeout: .seconds(5), failureMessage: "The new download did not finish") {
            controller.status(for: track.id).isLocallyPlayable
        }
        XCTAssertEqual(server.requestQueries.count, 1)
    }

    func testACompletedDeliveryWinsAgainstALatePreparedDownload() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-delivery-race-\(UUID())")
        let name = "dulcet-delivery-race-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1)
        let controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { controller.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        var held: (() -> Void)?
        controller.preparedDownloadDelivery = { held = $0 }
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("delivered")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Real core preparation did not complete") { held != nil }
        // An OS-delivered secured payload promotes while the earlier prepare callback is delayed.
        let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: account.providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL, username: account.username, password: account.password,
            allowLocalHttp: true), databaseName: name, downloadRootPath: root.path)
        defer { seed.close() }
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(name)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='delivered'", -1, &statement, nil), SQLITE_OK)
        defer { sqlite3_finalize(statement) }
        XCTAssertEqual(sqlite3_step(statement), SQLITE_ROW)
        let id = String(cString: try XCTUnwrap(sqlite3_column_text(statement, 0)))
        let target = try XCTUnwrap(seed.fileTarget(downloadIdentifier: id).temporaryFilePath)
        try FileManager.default.createDirectory(at: URL(fileURLWithPath: target).deletingLastPathComponent(), withIntermediateDirectories: true)
        try audio.write(to: URL(fileURLWithPath: target))
        XCTAssertEqual(seed.finishDownload(downloadIdentifier: id, statusCode: 200, contentType: "audio/mpeg",
            contentLength: Int64(audio.count), retryAfterMilliseconds: -1, wallClockMilliseconds: 2).state, "downloaded")
        let answer = try XCTUnwrap(held)
        held = nil; answer()
        try await Task.sleep(for: .milliseconds(250))
        XCTAssertEqual(server.requestQueries.count, 0, "A delayed prepare must not fetch an already-promoted delivery")
        XCTAssertTrue(controller.status(for: track.id).isLocallyPlayable)
        controller.preparedDownloadDelivery = nil
        let ordinary = rejectionTrack("ordinary-after-delivery")
        controller.requestDownload(ordinary)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Ordinary pending download did not resume") {
            controller.status(for: ordinary.id).isLocallyPlayable
        }
        XCTAssertEqual(server.requestQueries.count, 1, "Only the new ordinary track may fetch after delivery reconciliation")
    }

    /// Nobody would see on the screen that a cut download begins again at zero, or goes on over mobile data. A request made of
    /// resume data that may use mobile data is dropped and the download begins anew, so the ranges prove both.
    func testADownloadLimitedToWiFiGoesOnWhereEachCutLeftIt() async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        server.breakOff(answers: 2)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-cut-download-\(UUID())")
        let name = "dulcet-cut-download-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { controller.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("cut-twice")
        controller.requestDownload(track)
        // The app asks again 5 s after the first cut and 10 s after the second.
        try await waitUntil(timeout: .seconds(40), failureMessage: "the cut download never came whole") {
            controller.status(for: track.id).isLocallyPlayable
        }
        // Of the last bytes before a cut some may not have arrived.
        let starts = server.rangeHeaders.map { header in header.flatMap { Int($0.dropFirst("bytes=".count).dropLast()) } }
        guard starts.count == 3, starts[0] == nil, let first = starts[1], let second = starts[2] else {
            return XCTFail("a cut download asks for the rest and nothing else: \(server.rangeHeaders)")
        }
        XCTAssertTrue(0 < first && first <= audio.count / 2 && first < second, "\(first), \(second)")
    }

    /// What is left of a cut download holds the sign-in it began with. Refused, the song is asked for once from its start, and
    /// refused again it waits for a new sign-in.
    func testADownloadRefusedWhereItWasCutBeginsAnewAfterSigningInAgain() async throws {
        let audio = try Data(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3")))
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        server.breakOff(answers: 1, thenRefuse: 2)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-refused-download-\(UUID())")
        let name = "dulcet-refused-download-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { controller.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        func signIn(_ password: String, generation: Int64) {
            controller.configure(account: DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
                normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: password,
                allowLocalHTTP: true, credentialGeneration: generation))
        }
        signIn("old", generation: 1)
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("cut-and-refused")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(20), failureMessage: "the cut download never asked for the rest and then for all") {
            server.rangeHeaders.count == 3 && controller.status(for: track.id) == .interrupted
        }
        signIn("new", generation: 2)
        try await waitUntil(timeout: .seconds(20), failureMessage: "the download never came after the new sign-in") {
            controller.status(for: track.id).isLocallyPlayable
        }
        XCTAssertEqual(server.rangeHeaders.map { $0 == nil }, [true, false, true, true], "\(server.rangeHeaders)")
    }

    func testAnAuthorizedNativeDeliveryPromotesOfflineWithoutAnotherIdentityRequest() async throws {
        try await proveAuthorizedNativeDelivery(rejectBeforePromotion: false)
    }

    func testKnownReplacementRejectsAnAlreadyDeliveredAuthorizedNativeTask() async throws {
        try await proveAuthorizedNativeDelivery(rejectBeforePromotion: true)
    }

    private func proveAuthorizedNativeDelivery(rejectBeforePromotion: Bool) async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true, holdStreams: true)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-offline-delivery-\(UUID())")
        let name = "dulcet-offline-delivery-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1)
        let downloads = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        let playback = DulcetCorePlaybackController(databaseName: name, downloadController: downloads)
        defer { playback.disconnect(); downloads.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        var delivery: (() -> Void)?
        if rejectBeforePromotion { downloads.completedDownloadDelivery = { delivery = $0 } }
        downloads.configure(account: account)
        downloads.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("offline-delivery")
        downloads.requestDownload(track)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Native task did not reach the held real stream") {
            server.requestQueries.count == 1 && downloads.status(for: track.id) == .downloading
        }
        // Match the hosted reader proof: playback becomes device-only while its existing
        // authenticated native transfer remains held; no new contact may follow that boundary.
        playback.configureOffline(account: account)
        downloads.setAutomaticDownloadContactPermitted(false)
        let baseline = server.requestPaths.count
        server.releaseStreams()
        if rejectBeforePromotion {
            try await waitUntil(timeout: .seconds(5), failureMessage: "Real native delivery did not reach the held completion") { delivery != nil }
            downloads.rejectServerIdentity()
            try XCTUnwrap(delivery)()
            for _ in 0..<20 { await Task.yield() }
            XCTAssertFalse(downloads.status(for: track.id).isLocallyPlayable, "Known rejection must fence even an already-delivered authorized task")
            XCTAssertNil(downloads.offlinePlaybackAsset(for: track))
            XCTAssertEqual(Array(server.requestPaths.dropFirst(baseline)), [], "Rejected delivery must not initiate replacement contact")
            return
        }
        try await waitUntil(timeout: .seconds(5), failureMessage: "The already-authorized receipt did not promote locally") {
            downloads.status(for: track.id) == .downloaded
        }
        try await Task.sleep(for: .milliseconds(250))
        XCTAssertEqual(Array(server.requestPaths.dropFirst(baseline)), [],
                       "Promotion must not schedule new contact after publishing Complete")
        downloads.closeNetworkAccessForTesting()
        let asset = try XCTUnwrap(downloads.offlinePlaybackAsset(for: track))
        let local = await load(resource: asset.resource, range: .init(start: 0, endInclusive: Int64(audio.count - 1)))
        if case let .loaded(bytes, _) = local { XCTAssertEqual(bytes, audio) }
        else { XCTFail("Offline promotion must retain the exact delivered bytes") }
        let additional = Array(server.requestPaths.dropFirst(baseline))
        XCTAssertEqual(additional, [], "Already-authorized native delivery must promote without new HTTP; paths=\(additional)")
        XCTAssertEqual(server.requestQueries.count, 1, "Offline promotion must keep the original single stream")
    }

    func testRestoredReceiptWinsBeforeRemoteTaskEnumerationReturns() async throws {
        try await provePendingReceiptWins(restored: true)
    }

    func testPendingReceiptWinsAgainstAnAlreadyPreparedDownload() async throws {
        try await provePendingReceiptWins(restored: false)
    }

    private func provePendingReceiptWins(restored: Bool) async throws {
        let audioURL = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let audio = try Data(contentsOf: audioURL)
        let server = try ProductionPathLoopbackServer(audio: audio, answersIdentity: true)
        defer { server.stop() }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-pending-receipt-\(UUID())")
        let name = "dulcet-pending-receipt-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1)
        var controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { controller.disconnect(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        var prepared: (() -> Void)?
        controller.preparedDownloadDelivery = { prepared = $0 }
        controller.configure(account: account)
        controller.setAutomaticDownloadsEnabled(false)
        let track = rejectionTrack("pending-receipt")
        controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Real core preparation did not finish") { prepared != nil }
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(name)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='pending-receipt'", -1, &statement, nil), SQLITE_OK)
        defer { sqlite3_finalize(statement) }
        XCTAssertEqual(sqlite3_step(statement), SQLITE_ROW)
        let downloadID = String(cString: try XCTUnwrap(sqlite3_column_text(statement, 0)))
        if restored {
            controller.disconnect()
            controller = DulcetCoreDownloadController(databaseName: name, downloadRootURL: root, sessionConfiguration: .ephemeral)
        }
        // The durable inbox pair is the same format written synchronously by the OS delegate.
        let inbox = root.appendingPathComponent(".incoming")
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        func writeReceipt(_ id: String) throws {
            let receiptID = UUID().uuidString
            try audio.write(to: inbox.appendingPathComponent("\(receiptID).download"))
            let receipt: [String: Any] = ["identifier": receiptID, "downloadIdentifier": id,
                "statusCode": 200, "contentType": "audio/mpeg", "contentLength": String(audio.count),
                "deliveredFileLength": audio.count]
            try JSONSerialization.data(withJSONObject: receipt).write(to: inbox.appendingPathComponent("\(receiptID).json"))
        }
        try writeReceipt(downloadID)
        let identityRequestsBeforeReceipt = server.requestPaths.filter { $0 == "/rest/ping.view" }.count
        var validations: [String: () -> Void] = [:]
        controller.securedDownloadValidationDelivery = { validations[$0] = $1 }
        if restored {
            var enumeration: (() -> Void)?
            controller.remoteTaskEnumerationDelivery = { enumeration = $0 }
            controller.configure(account: account)
            try await waitUntil(timeout: .seconds(5), failureMessage: "Remote task enumeration did not return") { enumeration != nil }
            controller.requestDownload(track)
            try await Task.sleep(for: .milliseconds(250))
            XCTAssertEqual(server.requestQueries.count, 0, "A restored receipt must block streams before enumeration delivery")
            try XCTUnwrap(enumeration)()
        } else {
            controller.processSecuredDownloads()
        }
        try await waitUntil(timeout: .seconds(5), failureMessage: "Receipt did not reach real identity validation") { validations.count == 1 }
        XCTAssertGreaterThan(server.requestPaths.filter { $0 == "/rest/ping.view" }.count, identityRequestsBeforeReceipt,
                             "A receipt without current-process authorization must still negotiate identity")
        if !restored { try XCTUnwrap(prepared)() }
        try await Task.sleep(for: .milliseconds(250))
        XCTAssertEqual(server.requestQueries.count, 0, "A prepared URL must wait while its secured receipt is validating")
        controller.securedDownloadValidationDelivery = nil
        validations.values.forEach { $0() }
        try await waitUntil(timeout: .seconds(5), failureMessage: "Validated receipt did not promote") {
            controller.status(for: track.id).isLocallyPlayable
        }
        try await Task.sleep(for: .milliseconds(250))
        XCTAssertEqual(server.requestQueries.count, 0, "Promoted receipt must never be fetched again")
        XCTAssertEqual(controller.status(for: track.id), .downloaded)
        let asset = try XCTUnwrap(controller.offlinePlaybackAsset(for: track))
        let local = await load(resource: asset.resource, range: .init(start: 0, endInclusive: Int64(audio.count - 1)))
        if case let .loaded(bytes, _) = local { XCTAssertEqual(bytes, audio) }
        else { XCTFail("Promoted receipt must retain its exact playable bytes") }
        controller.preparedDownloadDelivery = nil
        controller.remoteTaskEnumerationDelivery = nil
        let ordinary = rejectionTrack("ordinary-after-receipt")
        controller.requestDownload(ordinary)
        try await waitUntil(timeout: .seconds(5), failureMessage: "Ordinary successor was starved") {
            controller.status(for: ordinary.id).isLocallyPlayable
        }
        XCTAssertEqual(server.requestQueries.count, 1, "Only the ordinary successor may fetch")
    }

    func testKnownReplacementRetiresNetworkDeliveryOnceAndKeepsTheSavedQueue() throws {
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        defer { queue.close() }
        var offlineConfigurations = 0
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: RejectionPlaybackEngine(),
            catalog: [], configureOfflineDelivery: {
                offlineConfigurations += 1
                return queue.configureOfflineDelivery()
            })
        defer { controller.disconnect() }
        controller.configure(account: .init(providerInstanceID: "loopback-provider",
            normalizedServerURL: "http://127.0.0.1:9", username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        XCTAssertNil(queue.replaceAndStart(request: ApplePlaybackQueueRequestDto(
            items: [ApplePlaybackQueueItemDto(providerInstanceId: "loopback-provider", rawId: "saved-song", durationMilliseconds: 120_000)],
            sourceKind: "playlist", sourceRawId: "saved-playlist", sourceDisplayName: "Saved playlist",
            startIndex: 0, shuffle: false), allowUnavailable: false).errorKind)
        controller.rejectServerIdentity()
        controller.rejectServerIdentity()
        controller.setNetworkAvailable(true)
        controller.setServerAvailable(true)
        XCTAssertEqual(offlineConfigurations, 1, "Known lineage rejection must retire network delivery exactly once")
        XCTAssertEqual(queue.snapshot().snapshot?.entries.map(\.rawId), ["saved-song"], "Quarantine must keep the saved queue")
        XCTAssertEqual(queue.snapshot().snapshot?.entries.map(\.sourceDisplayName), ["Saved playlist"])
    }

    func testKnownReplacementRejectsLateCurrentResolve() async throws {
        try await proveRejectedPlaybackResolve(preload: false)
    }

    func testKnownReplacementRejectsLatePreloadResolve() async throws {
        try await proveRejectedPlaybackResolve(preload: true)
    }

    func testDownloadFirstRejectionBlocksHeldCurrentBeforeSourceNotification() async throws {
        try await proveCrossClientPlaybackAuthority(preload: false, reject: true)
    }

    func testDownloadFirstRejectionBlocksHeldPreloadBeforeSourceNotification() async throws {
        try await proveCrossClientPlaybackAuthority(preload: true, reject: true)
    }

    func testSameIdentityDownloadProbePreservesHeldCurrentAuthority() async throws {
        try await proveCrossClientPlaybackAuthority(preload: false, reject: false)
    }

    private func proveCrossClientPlaybackAuthority(preload: Bool, reject: Bool) async throws {
        let name = "dulcet-cross-client-authority-\(UUID()).db"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-cross-client-authority-\(UUID())")
        let server = try ProductionPathLoopbackServer(audio: Data(), answersIdentity: true)
        defer { server.stop() }
        let account = PlaybackEndpointAccount(providerInstanceId: "loopback-provider",
            normalizedBaseUrl: server.baseURL.absoluteString, username: "fixture", password: "fixture", allowLocalHttp: true)
        XCTAssertTrue(AppleMediaBindingClient.shared.seedServerIdentity(databaseName: name,
            providerInstanceId: "loopback-provider", identity: #"["navidrome",""]"#))
        let downloads = AppleDownloadClient(account: account, databaseName: name, downloadRootPath: root.path)
        let queue = ApplePlaybackQueueClient(databaseName: name)
        let engine = RejectionPlaybackEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: [], identityDatabaseName: name)
        defer {
            controller.disconnect(); downloads.close(); queue.close()
            try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name)
        }
        controller.configure(account: .init(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        var held: [() -> Void] = []
        controller.resolvePlayback = { client, request, completion in
            client.startResolve(request: request) { outcome in
                Task { @MainActor in held.append { completion(outcome) } }
            }
        }
        controller.replaceQueueAndPlay(.init(tracks: [rejectionTrack("first"), rejectionTrack("second")],
            sourceKind: .library, sourceID: nil, sourceDisplayName: "Cross-client authority", startIndex: 0, shuffle: false))
        try await waitUntil(timeout: .seconds(3), failureMessage: "Current resolve was not held") { !held.isEmpty }
        if preload {
            held.removeFirst()()
            try await waitUntil(timeout: .seconds(3), failureMessage: "Current plan did not install") { engine.plans.count == 1 }
            let plan = try XCTUnwrap(engine.plans.first)
            engine.emit(.ready(attemptID: plan.attemptID, duration: 120, seekability: .seekable))
            engine.emit(.playbackProgressBegan(attemptID: plan.attemptID,
                wallClock: Date(timeIntervalSince1970: 1), mediaPosition: 1))
            try await waitUntil(timeout: .seconds(3), failureMessage: "Preload resolve was not held") { !held.isEmpty }
        }
        if reject {
            // Deliberately omit the source/controller notification: the Kotlin account token must suffice.
            downloads.rejectServerIdentity()
        } else {
            var completed = false
            var validationError: String?
            let validation = downloads.startValidateServerIdentity { validationError = $0; completed = true }
            try await waitUntil(timeout: .seconds(5), failureMessage: "Same-identity probe did not complete") { completed }
            withExtendedLifetime(validation) {}
            XCTAssertNil(validationError)
            XCTAssertTrue(server.requestPaths.contains("/rest/ping.view"))
        }
        controller.setServerAvailable(true)
        held.removeFirst()()
        if !reject {
            try await waitUntil(timeout: .seconds(3), failureMessage: "Ordinary probe revoked accepted playback") { engine.plans.count == 1 }
        } else {
            try await Task.sleep(for: .milliseconds(150))
        }
        XCTAssertEqual(engine.plans.count, preload || !reject ? 1 : 0)
        XCTAssertEqual(engine.preloads.count, 0)
    }

    func testDownloadRejectionStopsAutoplayFallbacksAfterHeldSeedReply() async throws {
        try await proveAutoplayAccountAuthority(reject: true)
    }

    func testSameIdentityProbePreservesAutoplayFallbacksAfterHeldSeedReply() async throws {
        try await proveAutoplayAccountAuthority(reject: false)
    }

    private func proveAutoplayAccountAuthority(reject: Bool) async throws {
        let name = "dulcet-autoplay-authority-\(UUID()).db"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-autoplay-authority-\(UUID())")
        let server = try ProductionPathLoopbackServer(audio: Data(), answersIdentity: true, autoplay: true)
        defer { server.stop() }
        let provider = "autoplay-authority-\(UUID())"
        XCTAssertTrue(AppleMediaBindingClient.shared.seedServerIdentity(databaseName: name,
            providerInstanceId: provider, identity: #"["navidrome",""]"#))
        let account = PlaybackEndpointAccount(providerInstanceId: provider, normalizedBaseUrl: server.baseURL.absoluteString,
            username: "fixture", password: "fixture", allowLocalHttp: true)
        let downloads = AppleDownloadClient(account: account, databaseName: name, downloadRootPath: root.path)
        defer { downloads.close(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(name) }
        let client = AppleAutoplayClient(databaseName: name)
        var outcome: AppleAutoplayOutcome?
        let operation = client.startCandidates(request: AppleLibraryBrowseRequest(providerInstanceId: provider,
            normalizedBaseUrl: server.baseURL.absoluteString, username: "fixture", password: "fixture", allowLocalHttp: true),
            seedRawId: "seed", excludedRawIds: [], count: 2) { outcome = $0 }
        defer { operation.cancel() }
        try await waitUntil(timeout: .seconds(5), failureMessage: "Actual AutoPlay seed HTTP reply was not held") { server.hasHeldAutoplaySeed }
        if reject {
            downloads.rejectServerIdentity()
        } else {
            var probed = false
            var error: String?
            let validation = downloads.startValidateServerIdentity { error = $0; probed = true }
            try await waitUntil(timeout: .seconds(5), failureMessage: "Matching identity probe did not finish") { probed }
            withExtendedLifetime(validation) {}
            XCTAssertNil(error)
        }
        server.releaseAutoplaySeed()
        try await waitUntil(timeout: .seconds(5), failureMessage: "AutoPlay facade completion did not arrive") { outcome != nil }
        let paths = server.requestPaths.filter { !$0.contains("ping") }
        if reject {
            XCTAssertEqual(paths, ["/rest/getSong.view"], "No fallback may send old IDs after the held seed returns")
            XCTAssertNil(outcome?.tracks)
            XCTAssertNotNil(outcome?.error)
        } else {
            XCTAssertEqual(paths, ["/rest/getSong.view", "/rest/getSimilarSongs2.view", "/rest/getSimilarSongs.view",
                "/rest/getTopSongs.view", "/rest/getRandomSongs.view", "/rest/getRandomSongs.view"])
            XCTAssertEqual(outcome?.tracks?.map(\.rawId), ["candidate"])
            XCTAssertNil(outcome?.error)
        }
    }

    private func rejectionTrack(_ raw: String, provider: String = "loopback-provider") -> DulcetTrack {
        DulcetTrack(id: .init(providerInstanceID: provider, rawID: raw),
            title: raw, credits: [], albumTitle: nil, duration: .seconds(120),
            sourceContainer: .mp3, mediaSourceID: nil, artwork: .init(seed: raw, palette: .indigoCoral))
    }

    private func proveRejectedPlaybackResolve(preload: Bool) async throws {
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        defer { queue.close() }
        let engine = RejectionPlaybackEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: [])
        defer { controller.disconnect() }
        controller.configure(account: .init(providerInstanceID: "loopback-provider",
            normalizedServerURL: "http://127.0.0.1:9", username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        var held: [() -> Void] = []
        controller.resolvePlayback = { client, request, completion in
            client.startResolve(request: request) { outcome in
                Task { @MainActor in held.append { completion(outcome) } }
            }
        }
        controller.replaceQueueAndPlay(.init(tracks: [rejectionTrack("first"), rejectionTrack("second")],
            sourceKind: .library, sourceID: nil, sourceDisplayName: "Rejected fixture", startIndex: 0, shuffle: false))
        try await waitUntil(timeout: .seconds(3), failureMessage: "real current resolve did not complete") { !held.isEmpty }
        if preload {
            let answer = try XCTUnwrap(held.first)
            held.removeFirst(); answer()
            try await waitUntil(timeout: .seconds(3), failureMessage: "current plan was not installed") { engine.plans.count == 1 }
            let plan = try XCTUnwrap(engine.plans.first)
            engine.emit(.ready(attemptID: plan.attemptID, duration: 120, seekability: .seekable))
            engine.emit(.playbackProgressBegan(attemptID: plan.attemptID,
                wallClock: Date(timeIntervalSince1970: 1), mediaPosition: 1))
            try await waitUntil(timeout: .seconds(3), failureMessage: "real preload resolve did not complete") { !held.isEmpty }
        }
        controller.rejectServerIdentity()
        controller.setServerAvailable(true) // Ordinary progress/reconnect signals cannot reopen a rejected lineage.
        let answer = try XCTUnwrap(held.first)
        held.removeFirst(); answer()
        for _ in 0..<20 { await Task.yield() }
        XCTAssertEqual(engine.plans.count, preload ? 1 : 0, "Late remote current plan must not be installed")
        XCTAssertEqual(engine.preloads.count, 0, "Late remote preload must not be installed")
    }

    func testKnownReplacementBlocksAnInstalledResourcesNextHTTPRange() async throws {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "navidrome-reference", withExtension: "mp3"))
        let server = try ProductionPathLoopbackServer(audio: Data(contentsOf: url))
        defer { server.stop() }
        let queue = ApplePlaybackQueueClient(databaseName: ":memory:")
        defer { queue.close() }
        let engine = RejectionPlaybackEngine()
        let controller = DulcetCorePlaybackController(queueClient: queue, engine: engine, catalog: [])
        defer { controller.disconnect() }
        controller.configure(account: .init(providerInstanceID: "loopback-provider",
            normalizedServerURL: server.baseURL.absoluteString, username: "fixture", password: "fixture",
            allowLocalHTTP: true, credentialGeneration: 1))
        controller.replaceQueueAndPlay(.init(tracks: [rejectionTrack("loopback-track")],
            sourceKind: .library, sourceID: nil, sourceDisplayName: "HTTP guard", startIndex: 0, shuffle: false))
        try await waitUntil(timeout: .seconds(3), failureMessage: "remote plan was not installed") { engine.plans.count == 1 }
        let resource = try XCTUnwrap(engine.plans.first?.resource as? any DulcetPlaybackResourceLoading)
        func load(_ start: Int64) async -> DulcetPlaybackResourceLoadOutcome {
            var operation: (any DulcetPlaybackResourceLoadOperation)?
            let result: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { continuation in
                operation = resource.load(.init(range: .init(start: start, endInclusive: start + 1023),
                    requiresAudioSignature: start == 0)) { continuation.resume(returning: $0) }
            }
            withExtendedLifetime(operation) {}
            return result
        }
        guard case .loaded = await load(0) else { XCTFail("Positive real HTTP range must load"); return }
        XCTAssertEqual(server.requestQueries.count, 1)
        controller.rejectServerIdentity()
        controller.setServerAvailable(true)
        if case .loaded = await load(1024) { XCTFail("Known rejected server cannot receive another range") }
        XCTAssertEqual(server.requestQueries.count, 1, "No new HTTP request after identity rejection")
    }

    func testKnownServerReplacementQuarantinesLateMediaAndKeepsOfflinePlayback() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-rejected-identity-\(UUID())")
        let databaseName = "dulcet-rejected-identity-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://media.example.invalid", username: "alice", password: "fixture",
            allowLocalHTTP: false, credentialGeneration: 1)
        let bytes = bindingPCMWave(seconds: 1)
        let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL, username: account.username,
            password: account.password, allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
        let write = try XCTUnwrap(seed.beginStreamingCache(rawId: "retained", container: .wav,
            totalLength: Int64(bytes.count), durationMilliseconds: 1000, rangeStart: 0, credentialGeneration: 1, wallClockMilliseconds: 1))
        XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
        XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
        let path = try XCTUnwrap(seed.localPlaybackPlan(rawId: "retained").plan?.filePath)
        seed.close()
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        func track(_ raw: String) -> DulcetTrack {
            DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: raw), title: raw, credits: [], albumTitle: nil,
                duration: .seconds(1), sourceContainer: .wav, mediaSourceID: nil,
                artwork: DulcetArtwork(seed: raw, palette: .indigoCoral))
        }
        controller.configure(account: account)
        try await waitUntil(timeout: .seconds(5), failureMessage: "offline media did not reconcile") {
            controller.offlineLibraryStorage.cacheBytes == Int64(bytes.count)
        }
        let sourceURL = root.appendingPathComponent("late-source.wav")
        try bytes.write(to: sourceURL)
        let late = controller.cachingResource(DulcetLocalFilePlaybackResource(fileURL: sourceURL,
            exactByteLength: Int64(bytes.count)), track: track("late"), expectedContainer: .wav)
        controller.rejectServerIdentity()
        controller.requestDownload(track("queued-after-rejection"))
        let delivered = await load(resource: late, range: .init(start: 0, endInclusive: Int64(bytes.count - 1)))
        if case let .loaded(actual, _) = delivered { XCTAssertEqual(actual, bytes) }
        else { XCTFail("the real late resource must deliver bytes to exercise its callback") }
        await Task.yield()
        await Task.yield()
        XCTAssertNil(controller.offlinePlaybackAsset(for: track("late")))
        XCTAssertEqual(controller.offlineLibraryStorage.cacheBytes, Int64(bytes.count))
        XCTAssertEqual(try Data(contentsOf: URL(fileURLWithPath: path)), bytes)
        let retained = try XCTUnwrap(controller.offlinePlaybackAsset(for: track("retained")))
        let local = await load(resource: retained.resource, range: .init(start: 0, endInclusive: Int64(bytes.count - 1)))
        if case let .loaded(actual, _) = local { XCTAssertEqual(actual, bytes) }
        else { XCTFail("quarantine must preserve ordinary offline playback") }
        let tasks = await controller.debugSessionTasks()
        XCTAssertTrue(tasks.isEmpty, "known rejected namespaces cannot start a transfer")
        print("DULCET REJECTED SERVER MEDIA PASS late-promotion=blocked offline-bytes=retained remote-tasks=0")
    }

    func testRestoredCompletionWhoseRowWasRemovedCleansOnlyItsSecuredInboxPair() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-orphan-\(UUID())")
        let databaseName = "dulcet-orphan-\(UUID()).db"
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                                                      sessionConfiguration: .ephemeral)
        let session = URLSession(configuration: .ephemeral)
        defer {
            session.invalidateAndCancel()
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let systemFile = root.appendingPathComponent("system-delivery")
        try Data("late removed automatic bytes".utf8).write(to: systemFile)
        let task = session.downloadTask(with: URL(string: "https://media.example.invalid/stream")!)
        task.taskDescription = "removed-download-row"
        controller.urlSession(session, downloadTask: task, didFinishDownloadingTo: systemFile)
        let inbox = root.appendingPathComponent(".incoming")
        let secured = try FileManager.default.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil)
        XCTAssertEqual(secured.count, 2, "completion before reconciliation must secure payload and metadata")
        let unrelated = inbox.appendingPathComponent("unrelated.keep")
        try Data("unrelated".utf8).write(to: unrelated)
        controller.configure(account: DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://media.example.invalid", username: "fixture", password: "fixture",
            allowLocalHTTP: false, credentialGeneration: 1))
        try await waitUntil(timeout: .seconds(5), failureMessage: "restored orphan remained in secured inbox") {
            secured.allSatisfy { !FileManager.default.fileExists(atPath: $0.path) }
        }
        XCTAssertEqual(try Data(contentsOf: unrelated), Data("unrelated".utf8))
        XCTAssertEqual(controller.offlineLibraryStorage.downloadBytes, 0)
        XCTAssertEqual(controller.offlineLibraryStorage.cacheBytes, 0)
    }

    func testEnrolledRestoredDeliveryPromotesSavedRouteAndDiscardsMismatchedWithoutRetry() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-enrolled-restore-\(UUID())")
        let databaseName = "dulcet-enrolled-restore-\(UUID()).db"
        let serverID = "enrolled-restore-\(UUID().uuidString)"
        let hostSuffix = UUID().uuidString.lowercased()
        let anchor = "https://home-\(hostSuffix).example.invalid/music"
        let secondary = "https://remote-\(hostSuffix).example.invalid/music"
        let identity = #"["dulcet","lineage-restore-a"]"#
        let audio = bindingPCMWave(seconds: 1)
        let endpointAccount = PlaybackEndpointAccount(
            providerInstanceId: serverID, normalizedBaseUrl: anchor, username: "alice",
            password: "fixture", allowLocalHttp: false
        )
        let playbackAccount = DulcetPlaybackAccount(
            providerInstanceID: serverID, normalizedServerURL: anchor, username: "alice",
            password: "fixture", allowLocalHTTP: false, credentialGeneration: 2
        )
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName, providerInstanceId: serverID, identity: identity
        ))
        let seed = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 2).errorKind)
        XCTAssertTrue(seed.enqueueOriginalDownload(
            rawId: "saved-route", sourceContainer: .wav, durationMilliseconds: 1000,
            credentialGeneration: 2, wallClockMilliseconds: 1, downloadNow: false
        ))
        XCTAssertTrue(seed.enqueueOriginalDownload(
            rawId: "wrong-route", sourceContainer: .wav, durationMilliseconds: 1000,
            credentialGeneration: 2, wallClockMilliseconds: 2, downloadNow: false
        ))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        func downloadID(for rawID: String) throws -> String {
            var stmt: OpaquePointer?
            XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='\(rawID)'", -1, &stmt, nil), SQLITE_OK)
            defer { sqlite3_finalize(stmt) }
            XCTAssertEqual(sqlite3_step(stmt), SQLITE_ROW)
            return String(cString: try XCTUnwrap(sqlite3_column_text(stmt, 0)))
        }
        let savedID = try downloadID(for: "saved-route")
        let wrongID = try downloadID(for: "wrong-route")
        let sql = """
        INSERT INTO connection_enrollment VALUES ('\(serverID)','\(anchor)','alice','\(identity)','principal-1',1,'\(anchor)','home',1,'{}');
        INSERT INTO server_route VALUES ('\(serverID)','home','\(anchor)','Home','private',10,1,0,1,1);
        INSERT INTO server_route VALUES ('\(serverID)','remote','\(secondary)','Remote','public',20,1,0,1,1);
        """
        XCTAssertEqual(sqlite3_exec(db, sql, nil, nil, nil), SQLITE_OK)
        sqlite3_close(db)
        let connections = AppleConnectionsClient(databaseName: databaseName)
        let restoredRoutes = connections.restore(
            accountId: serverID, anchorUrl: anchor, username: "alice", serverIdentity: identity
        )
        XCTAssertTrue(restoredRoutes.enrolled)
        let inbox = root.appendingPathComponent(".incoming", isDirectory: true)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        func writeReceipt(downloadID: String, url: String) throws -> String {
            let id = UUID().uuidString
            try audio.write(to: inbox.appendingPathComponent("\(id).download"))
            let meta: [String: Any] = [
                "identifier": id, "downloadIdentifier": downloadID, "statusCode": 200,
                "contentType": "audio/wav", "contentLength": String(audio.count),
                "deliveredFileLength": audio.count, "requestURL": url,
                "credentialGeneration": 2, "serverIdentity": identity,
            ]
            try JSONSerialization.data(withJSONObject: meta).write(to: inbox.appendingPathComponent("\(id).json"))
            return id
        }
        let goodReceipt = try writeReceipt(downloadID: savedID, url: "\(secondary)/rest/stream.view?id=saved-route")
        let badReceipt = try writeReceipt(downloadID: wrongID, url: "https://other.example.invalid/music/rest/stream.view?id=wrong-route")
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        controller.networkPathChanged(reachable: false, restricted: false)
        controller.configure(account: playbackAccount)
        let savedTrack = DulcetTrack(
            id: .init(providerInstanceID: serverID, rawID: "saved-route"), title: "Saved", credits: [],
            albumTitle: nil, duration: .seconds(1), sourceContainer: .wav, mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "saved-route", palette: .indigoCoral)
        )
        let wrongTrack = DulcetTrack(
            id: .init(providerInstanceID: serverID, rawID: "wrong-route"), title: "Wrong", credits: [],
            albumTitle: nil, duration: .seconds(1), sourceContainer: .wav, mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "wrong-route", palette: .indigoCoral)
        )
        try await waitUntil(timeout: .seconds(5), failureMessage: "enrolled restored delivery did not settle") {
            controller.status(for: savedTrack.id) == .downloaded &&
                !FileManager.default.fileExists(atPath: inbox.appendingPathComponent("\(badReceipt).json").path)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: inbox.appendingPathComponent("\(goodReceipt).download").path))
        XCTAssertNotEqual(controller.status(for: wrongTrack.id), .downloaded)
        let check = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        defer { check.close() }
        XCTAssertNil(check.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 2).errorKind)
        XCTAssertEqual(check.retryAttemptCount(rawId: "wrong-route"), 0, "mismatched address must be discarded without costing a retry")
    }

    func testRestoredWholeDownloadPromotesOfflineWithoutNetwork() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-plane-restore-\(UUID())")
        let databaseName = "dulcet-plane-restore-\(UUID()).db"
        let serverID = "plane-restore-\(UUID().uuidString)"
        let anchor = "http://127.0.0.1:9"
        let identity = #"["navidrome",""]"#
        let audio = bindingPCMWave(seconds: 1)
        let endpointAccount = PlaybackEndpointAccount(
            providerInstanceId: serverID, normalizedBaseUrl: anchor, username: "alice",
            password: "fixture", allowLocalHttp: true
        )
        let playbackAccount = DulcetPlaybackAccount(
            providerInstanceID: serverID, normalizedServerURL: anchor, username: "alice",
            password: "fixture", allowLocalHTTP: true, credentialGeneration: 3
        )
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName, providerInstanceId: serverID, identity: identity
        ))
        let seed = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 3).errorKind)
        XCTAssertTrue(seed.enqueueOriginalDownload(
            rawId: "plane-song", sourceContainer: .wav, durationMilliseconds: 1000,
            credentialGeneration: 3, wallClockMilliseconds: 1, downloadNow: false
        ))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        var stmt: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='plane-song'", -1, &stmt, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_step(stmt), SQLITE_ROW)
        let downloadID = String(cString: try XCTUnwrap(sqlite3_column_text(stmt, 0)))
        sqlite3_finalize(stmt)
        sqlite3_close(db)
        let inbox = root.appendingPathComponent(".incoming", isDirectory: true)
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        let receiptID = UUID().uuidString
        try audio.write(to: inbox.appendingPathComponent("\(receiptID).download"))
        let meta: [String: Any] = [
            "identifier": receiptID, "downloadIdentifier": downloadID, "statusCode": 200,
            "contentType": "audio/wav", "contentLength": String(audio.count),
            "deliveredFileLength": audio.count, "requestURL": "\(anchor)/rest/stream.view?id=plane-song",
            "credentialGeneration": 3, "serverIdentity": identity,
        ]
        try JSONSerialization.data(withJSONObject: meta).write(to: inbox.appendingPathComponent("\(receiptID).json"))
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer {
            controller.disconnect()
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        controller.networkPathChanged(reachable: false, restricted: false)
        controller.configure(account: playbackAccount)
        let track = DulcetTrack(
            id: .init(providerInstanceID: serverID, rawID: "plane-song"), title: "Plane", credits: [],
            albumTitle: nil, duration: .seconds(1), sourceContainer: .wav, mediaSourceID: nil,
            artwork: DulcetArtwork(seed: "plane-song", palette: .indigoCoral)
        )
        try await waitUntil(timeout: .seconds(5), failureMessage: "whole restored file did not promote offline") {
            controller.status(for: track.id) == .downloaded
        }
        let asset = try XCTUnwrap(controller.offlinePlaybackAsset(for: track))
        let local = await load(resource: asset.resource, range: .init(start: 0, endInclusive: Int64(audio.count - 1)))
        if case let .loaded(bytes, _) = local { XCTAssertEqual(bytes, audio) }
        else { XCTFail("offline promoted file must play back its exact bytes") }
    }

    func testPinnedLocalHttpDownloadMatchesSavedHostWithoutWritingQuery() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-pinned-http-\(UUID())")
        let databaseName = "dulcet-pinned-http-\(UUID()).db"
        let serverID = "pinned-http-\(UUID().uuidString)"
        let anchor = "http://localhost:4533"
        let identity = #"["navidrome",""]"#
        let audio = bindingPCMWave(seconds: 1)
        let endpointAccount = PlaybackEndpointAccount(
            providerInstanceId: serverID, normalizedBaseUrl: anchor, username: "alice",
            password: "fixture", allowLocalHttp: true
        )
        let playbackAccount = DulcetPlaybackAccount(
            providerInstanceID: serverID, normalizedServerURL: anchor, username: "alice",
            password: "fixture", allowLocalHTTP: true, credentialGeneration: 3
        )
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName, providerInstanceId: serverID, identity: identity
        ))
        let seed = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 3).errorKind)
        XCTAssertTrue(seed.enqueueOriginalDownload(
            rawId: "pinned-song", sourceContainer: .wav, durationMilliseconds: 1000,
            credentialGeneration: 3, wallClockMilliseconds: 1, downloadNow: false
        ))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        var stmt: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='pinned-song'", -1, &stmt, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_step(stmt), SQLITE_ROW)
        let downloadID = String(cString: try XCTUnwrap(sqlite3_column_text(stmt, 0)))
        sqlite3_finalize(stmt)
        sqlite3_close(db)

        let source = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-pinned-src-\(UUID())")
        try audio.write(to: source)
        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        let session = URLSession(configuration: .ephemeral)
        defer {
            session.invalidateAndCancel()
            controller.disconnect()
            try? FileManager.default.removeItem(at: source)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        var pinnedRequest = URLRequest(url: URL(string: "http://127.0.0.1:4533/rest/stream.view?u=alice&t=secret-token&s=salt")!)
        pinnedRequest.setValue("localhost:4533", forHTTPHeaderField: "Host")
        let task = session.downloadTask(with: pinnedRequest)
        task.taskDescription = "\(downloadID)\n3\n\(identity)\n\(anchor)"
        controller.urlSession(session, downloadTask: task, didFinishDownloadingTo: source)

        let inbox = root.appendingPathComponent(".incoming", isDirectory: true)
        let jsonFile = try XCTUnwrap(try FileManager.default.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil)
            .first { $0.pathExtension == "json" })
        let jsonText = try String(contentsOf: jsonFile, encoding: .utf8)
        XCTAssertFalse(jsonText.contains("secret-token"))
        XCTAssertFalse(jsonText.contains("?"))
        XCTAssertFalse(jsonText.contains("127.0.0.1"))
        XCTAssertTrue(jsonText.contains("localhost:4533"))

        // Supply the 200 Content-Length headers the unstarted URLSessionDownloadTask lacked.
        var meta = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: jsonFile)) as? [String: Any])
        meta["statusCode"] = 200
        meta["contentType"] = "audio/wav"
        meta["contentLength"] = String(audio.count)
        try JSONSerialization.data(withJSONObject: meta).write(to: jsonFile)

        controller.networkPathChanged(reachable: false, restricted: false)
        controller.configure(account: playbackAccount)
        let trackID = DulcetProviderItemID(providerInstanceID: serverID, rawID: "pinned-song")
        try await waitUntil(timeout: .seconds(5), failureMessage: "pinned plain-HTTP delivery was not promoted offline") {
            controller.status(for: trackID) == .downloaded
        }
    }

    func testRefusedSecuredDeliveryRequeuesDownloadingRowWithoutSpendingRetry() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-refused-requeue-\(UUID())")
        let databaseName = "dulcet-refused-requeue-\(UUID()).db"
        let serverID = "refused-requeue-\(UUID().uuidString)"
        let anchor = "https://home-\(UUID().uuidString.lowercased()).example.invalid/music"
        let identity = #"["dulcet","lineage-refused-a"]"#
        let audio = bindingPCMWave(seconds: 1)
        let endpointAccount = PlaybackEndpointAccount(
            providerInstanceId: serverID, normalizedBaseUrl: anchor, username: "alice",
            password: "fixture", allowLocalHttp: false
        )
        let playbackAccount = DulcetPlaybackAccount(
            providerInstanceID: serverID, normalizedServerURL: anchor, username: "alice",
            password: "fixture", allowLocalHTTP: false, credentialGeneration: 2
        )
        XCTAssertTrue(AppleMediaBindingClient.shared.acceptServerIdentity(
            databaseName: databaseName, providerInstanceId: serverID, identity: identity
        ))
        let seed = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 2).errorKind)
        XCTAssertTrue(seed.enqueueOriginalDownload(
            rawId: "refused-song", sourceContainer: .wav, durationMilliseconds: 1000,
            credentialGeneration: 2, wallClockMilliseconds: 1, downloadNow: false
        ))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        var stmt: OpaquePointer?
        XCTAssertEqual(sqlite3_prepare_v2(db, "SELECT download_id FROM download WHERE raw_id='refused-song'", -1, &stmt, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_step(stmt), SQLITE_ROW)
        let downloadID = String(cString: try XCTUnwrap(sqlite3_column_text(stmt, 0)))
        sqlite3_finalize(stmt)
        sqlite3_close(db)

        let controller = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        let session = URLSession(configuration: .ephemeral)
        let source = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-refused-src-\(UUID())")
        try audio.write(to: source)
        defer {
            session.invalidateAndCancel()
            controller.disconnect()
            try? FileManager.default.removeItem(at: source)
            try? FileManager.default.removeItem(at: root)
            removeAdapterTestDatabase(databaseName)
        }
        let trackID = DulcetProviderItemID(providerInstanceID: serverID, rawID: "refused-song")
        controller.networkPathChanged(reachable: false, restricted: false)
        controller.configure(account: playbackAccount)
        try await waitUntil(timeout: .seconds(5), failureMessage: "controller did not reconcile") {
            controller.status(for: trackID) == .queued
        }

        // Place the row in downloading state as if an in-flight transfer had just delivered.
        XCTAssertEqual(sqlite3_open(databaseFile.path, &db), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, "UPDATE download SET state = 'downloading' WHERE download_id = '\(downloadID)'", nil, nil, nil), SQLITE_OK)
        sqlite3_close(db)
        XCTAssertEqual(controller.status(for: trackID), .downloading)

        let task = session.downloadTask(with: URL(string: "https://other.example.invalid/music/rest/stream.view")!)
        task.taskDescription = "\(downloadID)\n2\n\(identity)\nhttps://other.example.invalid/music"
        controller.urlSession(session, downloadTask: task, didFinishDownloadingTo: source)

        let inbox = root.appendingPathComponent(".incoming", isDirectory: true)
        let remaining = (try? FileManager.default.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil)) ?? []
        XCTAssertTrue(remaining.isEmpty, "refused payload and metadata must be removed")
        XCTAssertEqual(controller.status(for: trackID), .queued, "refused file must return its row to waiting, not leave it loading")
        let check = AppleDownloadClient(account: endpointAccount, databaseName: databaseName, downloadRootPath: root.path)
        defer { check.close() }
        XCTAssertNil(check.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 2).errorKind)
        XCTAssertEqual(check.retryAttemptCount(rawId: "refused-song"), 0, "refused delivery must not spend a retry attempt")
    }

    /// Drive the downloads-first entry with real promoted files and real current/prepared players.
    /// The forwarding protocol witness runs INSIDE the real adapter's binding-change callback:
    /// files must still exist there, while native items have already been invalidated.
    func testLocalPlaybackStopsBeforeARealBindingPurgeAndEquivalentRefreshKeepsIt() async throws {
        for change in ["endpoint", "username", "password", "equivalent", "invalid", "authenticated"] {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-live-rebind-\(UUID())")
            let databaseName = "dulcet-live-rebind-\(UUID()).db"
            let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
                normalizedServerURL: "https://media.example.invalid/base", username: change == "authenticated" ? "Alice" : "first", password: "fixture",
                allowLocalHTTP: false, credentialGeneration: 1)
            let bytes = bindingPCMWave(seconds: 30)
            let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
                normalizedBaseUrl: account.normalizedServerURL, username: account.username,
                password: account.password, allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
            XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 1).errorKind)
            var paths: [String] = []
            for raw in ["current", "incoming"] {
                let write = try XCTUnwrap(seed.beginStreamingCache(rawId: raw, container: .wav,
                    totalLength: Int64(bytes.count), durationMilliseconds: 30_000, rangeStart: 0,
                    credentialGeneration: 1, wallClockMilliseconds: 1))
                XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
                XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
                paths.append(try XCTUnwrap(seed.localPlaybackPlan(rawId: raw).plan?.filePath))
            }
            seed.close()
            if change == "authenticated" {
                try makeCurrentBindingFixtureExplicit(databaseName)
            }
            let downloads = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root,
                sessionConfiguration: .ephemeral)
            let proxy = BindingBoundaryDownloads(downloads)
            let nativePlayer = AVQueuePlayer()
            let engine = DulcetAVPlayerEngine(player: nativePlayer)
            let ownedQueue = ApplePlaybackQueueClient(databaseName: databaseName)
            let playback = DulcetCorePlaybackController(queueClient: ownedQueue, engine: engine,
                catalog: [], downloadController: proxy, identityDatabaseName: databaseName)
            defer {
                playback.disconnect()
                ownedQueue.close()
                downloads.disconnect()
                try? FileManager.default.removeItem(at: root)
                removeAdapterTestDatabase(databaseName)
            }
            downloads.configure(account: account)
            playback.configureOffline(account: account)
            try await waitUntil(timeout: .seconds(5), failureMessage: "local binding did not reconcile") {
                downloads.offlineLibraryStorage.cacheBytes == Int64(bytes.count * (change == "authenticated" ? 1 : 2))
                    && downloads.offlineLibraryStorage.downloadBytes == Int64(change == "authenticated" ? bytes.count : 0)
            }
            for (index, raw) in ["current", "incoming"].enumerated() {
                let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: raw),
                    title: raw, credits: [], albumTitle: nil, duration: .seconds(30), sourceContainer: .wav,
                    mediaSourceID: nil, artwork: DulcetArtwork(seed: raw, palette: .indigoCoral))
                let local = try XCTUnwrap(downloads.offlinePlaybackAsset(for: track))
                let plan = DulcetPlaybackPlan(playbackSessionID: .init(raw), attemptID: .init(raw),
                    deliveryProtocol: .httpProgressive, expectedContainer: .wav, resource: local.resource,
                    metadata: .init(title: raw))
                let command: DulcetPlaybackCommand = index == 0
                    ? .prepare(commandID: .init(raw), plan: plan)
                    : .preloadNext(commandID: .init(raw), plan: plan)
                let outcome = await bindingExecute(engine, command)
                XCTAssertEqual(outcome, .accepted(commandID: .init(raw)))
            }
            let fadeOutcome = await bindingExecute(engine, .setCrossfade(commandID: .init("fade"),
                attemptID: .init("current"), duration: 2))
            XCTAssertEqual(fadeOutcome, .completed(commandID: .init("fade"), result: .withoutData))
            try await waitUntil(timeout: .seconds(30), failureMessage: "both real local decoders must prepare") {
                nativePlayer.currentItem?.status == .readyToPlay && engine.preparedCrossfadeStateForTesting()?.isReady == true
            }
            let playOutcome = await bindingExecute(engine, .play(commandID: .init("play-local")))
            XCTAssertEqual(playOutcome, .accepted(commandID: .init("play-local")))
            try await waitUntil(timeout: .seconds(10), failureMessage: "current local file must actually play before rebind") {
                nativePlayer.rate > 0 && CMTimeGetSeconds(nativePlayer.currentTime()) > 0.1
            }
            let current = try XCTUnwrap(nativePlayer.currentItem)
            let incoming = try XCTUnwrap(engine.preparedCrossfadeStateForTesting())
            let actualChange = change == "endpoint" || change == "username"
            var witnessedBeforePurge = 0
            proxy.afterRetirement = {
                witnessedBeforePurge += 1
                XCTAssertTrue(paths.allSatisfy { FileManager.default.fileExists(atPath: $0) },
                    "witness must occur before the real unlink, not after it")
                XCTAssertNil(nativePlayer.currentItem, "current player must be empty BEFORE deletion")
                XCTAssertTrue(nativePlayer.items().isEmpty, "native queue must be empty BEFORE deletion")
                XCTAssertNil(engine.preparedCrossfadeStateForTesting(), "incoming decoder must be retired BEFORE deletion")
                XCTAssertEqual(nativePlayer.rate, 0)
            }
            let replacement = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
                normalizedServerURL: change == "endpoint" ? "https://other.example.invalid/base"
                    : change == "equivalent" ? "https://MEDIA.example.invalid:443/base/"
                    : change == "invalid" ? "not a server URL" : account.normalizedServerURL,
                username: change == "username" ? "second" : change == "authenticated" ? "alice" : account.username,
                password: change == "password" ? "replacement-password" : account.password,
                allowLocalHTTP: false, credentialGeneration: 2)
            var savedPresentation: DulcetPresentationStore?
            var savedConnector: BindingSavedConnector?
            var savedCredentials: BindingSavedCredentials?
            if change == "authenticated" {
                let request = DulcetAccountConnectRequest(serverURL: account.normalizedServerURL,
                    username: account.username, password: account.password, allowLocalHTTP: false)
                let credentials = BindingSavedCredentials(provider: providerInstanceID, request: request)
                let connector = BindingSavedConnector()
                savedConnector = connector
                savedCredentials = credentials
                let source = DulcetAccountDataSource(connector: connector, credentialStore: credentials,
                    playbackController: playback, downloadController: proxy)
                savedPresentation = DulcetPresentationStore(source: source)
                XCTAssertEqual(connector.requests, [request], "Automatic reconnect must authenticate the exact saved credentials")
                connector.complete(.connected(.init(serverName: "Binding proof", normalizedServerURL: account.normalizedServerURL,
                    canonicalUsername: "alice")))
                XCTAssertEqual(try credentials.load()?.username, "alice")
                XCTAssertEqual(credentials.providerInstanceID, providerInstanceID)
                XCTAssertEqual(try? Data(contentsOf: URL(fileURLWithPath: paths[0])), bytes,
                    "The legacy explicit payload must survive the real saved-account reconnect path")
            } else {
                // Downloads may be opened before any presentation/playback reconfiguration.
                downloads.configure(account: replacement)
            }
            if actualChange {
                XCTAssertEqual(witnessedBeforePurge, 1, "real binding purge must pass the retirement barrier")
                XCTAssertNil(nativePlayer.currentItem)
                XCTAssertNil(engine.preparedCrossfadeStateForTesting())
                XCTAssertTrue(paths.allSatisfy { !FileManager.default.fileExists(atPath: $0) })
            } else {
                XCTAssertEqual(witnessedBeforePurge, 0)
                XCTAssertTrue(nativePlayer.currentItem === current, "same binding must preserve native current")
                XCTAssertEqual(engine.preparedCrossfadeStateForTesting()?.itemIdentity, incoming.itemIdentity,
                    "password/equivalent refresh must preserve prepared incoming")
                XCTAssertTrue(paths.allSatisfy { FileManager.default.fileExists(atPath: $0) })
            }
            playback.configureOffline(account: replacement)
            if !actualChange {
                XCTAssertTrue(nativePlayer.currentItem === current)
                XCTAssertEqual(engine.preparedCrossfadeStateForTesting()?.itemIdentity, incoming.itemIdentity)
            }
            if change == "authenticated", let presentation = savedPresentation,
               let connector = savedConnector, let credentials = savedCredentials {
                // The original spelling is an authorized crash-recovery alias, but a later
                // manually typed login is not a reconnect using the current saved credentials.
                presentation.accountUsername = "Alice"
                presentation.submitAccountConnection()
                XCTAssertEqual(connector.requests.last?.username, "Alice")
                connector.complete(.connected(.init(serverName: "Binding proof", normalizedServerURL: account.normalizedServerURL,
                    canonicalUsername: "Alice")))
                XCTAssertEqual(presentation.pendingDownloadRemovalCount, 1)
                XCTAssertEqual(try credentials.load()?.username, "alice", "Consent precedes credential replacement")
                XCTAssertTrue(nativePlayer.currentItem === current, "The confirmation keeps playback intact")
                XCTAssertTrue(paths.allSatisfy { FileManager.default.fileExists(atPath: $0) })
                presentation.cancelServerReplacement()
                XCTAssertEqual(try credentials.load()?.username, "alice")
                presentation.accountUsername = "Alice"
                presentation.submitAccountConnection()
                connector.complete(.connected(.init(serverName: "Binding proof", normalizedServerURL: account.normalizedServerURL,
                    canonicalUsername: "Alice")))
                presentation.confirmServerReplacement()
                try await waitUntil(timeout: .seconds(10), failureMessage: "Confirmed account replacement did not complete") {
                    (try? credentials.load()?.username) == "Alice"
                }
                XCTAssertEqual(try credentials.load()?.username, "Alice")
                XCTAssertEqual(witnessedBeforePurge, 1, "Unproven typed alias must retire once before forced replacement")
                XCTAssertNil(nativePlayer.currentItem)
                XCTAssertNil(engine.preparedCrossfadeStateForTesting())
                XCTAssertTrue(paths.allSatisfy { !FileManager.default.fileExists(atPath: $0) },
                    "An old authenticated spelling cannot authorize retaining another typed login's files")
                print("BINDING-ROUND4 unproven-typed-alias retired-before-purge=true")
            }
            _ = await bindingExecute(engine, .release(commandID: .init("cleanup")))
            withExtendedLifetime(playback) {}
            withExtendedLifetime(savedPresentation) {}
            print("BINDING-ROUND4 case=\(change) preserved=\(!actualChange) explicit=\(change == "authenticated")")
        }
    }

    /// A legacy completed payload is explicit when retention says so. Seed that durable fixture
    /// directly, after the real facade has validated and promoted the WAV, without another fetch.
    private func makeCurrentBindingFixtureExplicit(_ name: String) throws {
        let file = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(name)
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(file.path, &db), SQLITE_OK)
        defer { sqlite3_close(db) }
        XCTAssertEqual(sqlite3_exec(db, "UPDATE offline_media_retention SET explicit_download=1 WHERE raw_id='current'", nil, nil, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_changes(db), 1, "The fixture must mark an existing payload explicit")
    }

    /// The production account data source selects two durable namespaces; the real download,
    /// queue and reader facades must each return the first server's state when it is selected again.
    /// Credentials and connector results are controlled; media validation, files and SQLite are real.
    func testSavedServerRoundTripRestoresLocalMediaQueueAndSeenLibrary() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-saved-roundtrip-\(UUID())")
        let databaseName = "dulcet-saved-roundtrip-\(UUID()).db"
        let credentials = BindingMultiCredentials()
        let accounts: [(String, DulcetAccountConnectRequest)] = [
            ("saved-a", .init(serverURL: "https://one.example.invalid", username: "alice", password: "fixture-a", allowLocalHTTP: false)),
            ("saved-b", .init(serverURL: "https://two.example.invalid", username: "bob", password: "fixture-b", allowLocalHTTP: false))
        ]
        var payloads: [String: Data] = [:]
        let queue = ApplePlaybackQueueClient(databaseName: databaseName)
        defer { queue.close(); try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName) }
        for (id, request) in accounts {
            let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: id,
                normalizedBaseUrl: request.serverURL, username: request.username, password: request.password,
                allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
            XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 0).errorKind)
            var bytes = bindingPCMWave(seconds: 1)
            bytes[bytes.count - 1] = id == "saved-a" ? 1 : 2
            payloads[id] = bytes
            let write = try XCTUnwrap(seed.beginStreamingCache(rawId: "same-raw-id", container: .wav,
                totalLength: Int64(bytes.count), durationMilliseconds: 1000, rangeStart: 0,
                credentialGeneration: 0, wallClockMilliseconds: 1))
            XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
            XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
            seed.close()
            try credentials.save(request, providerInstanceID: id, serverIdentity: "stable-\(id)")
            XCTAssertNil(queue.selectAccount(providerInstanceId: id).errorKind)
            XCTAssertNil(queue.replaceAndStart(request: ApplePlaybackQueueRequestDto(
                items: [ApplePlaybackQueueItemDto(providerInstanceId: id, rawId: "same-raw-id", durationMilliseconds: 1000)],
                sourceKind: "album", sourceRawId: "album-\(id)", sourceDisplayName: id,
                startIndex: 0, shuffle: false), allowUnavailable: false).errorKind)
        }
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        defer { sqlite3_close(database) }
        let seedSQL = """
        UPDATE offline_media_retention SET explicit_download=1;
        INSERT OR REPLACE INTO cache_track(server_id,raw_id,title,normalized_title,duration_milliseconds,source_container,issue_seq,last_access_wall)
        VALUES ('saved-a','same-raw-id','Library A','library a',1000,'wav',1,1),('saved-b','same-raw-id','Library B','library b',1000,'wav',1,1);
        """
        XCTAssertEqual(sqlite3_exec(database, seedSQL, nil, nil, nil), SQLITE_OK)
        try credentials.activate(providerInstanceID: "saved-a")
        let downloads = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { downloads.disconnect() }
        let playback = DulcetCorePlaybackController(queueClient: queue, engine: DulcetAVPlayerEngine(), catalog: [])
        defer { playback.disconnect() }
        let connector = BindingSavedConnector()
        let store = DulcetPresentationStore(source: DulcetAccountDataSource(connector: connector,
            credentialStore: credentials, playbackController: playback, downloadController: downloads))
        for index in [0, 1, 0] {
            let (id, request) = accounts[index]
            if credentials.providerInstanceID != id || index == 1 { store.selectSavedServer(id) }
            connector.complete(.connected(.init(serverName: id, normalizedServerURL: request.serverURL,
                canonicalUsername: request.username, serverIdentity: "stable-\(id)")))
            try await waitUntil(timeout: .seconds(10), failureMessage: "Selected server media did not reconcile") {
                downloads.status(for: .init(providerInstanceID: id, rawID: "same-raw-id")).isLocallyPlayable
            }
            XCTAssertEqual(credentials.providerInstanceID, id)
            XCTAssertEqual(queue.snapshot().snapshot?.entries.map(\.providerInstanceId), [id])
            XCTAssertEqual(queue.snapshot().snapshot?.entries.map(\.rawId), ["same-raw-id"])
            XCTAssertTrue(downloads.status(for: .init(providerInstanceID: id, rawID: "same-raw-id")).isLocallyPlayable)
            XCTAssertEqual(downloads.downloadCountToRemove, 1)
            let local = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: id,
                normalizedBaseUrl: request.serverURL, username: request.username, password: request.password, allowLocalHttp: false),
                databaseName: databaseName, downloadRootPath: root.path)
            XCTAssertNil(local.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 0).errorKind)
            let plan = try XCTUnwrap(local.localPlaybackPlan(rawId: "same-raw-id").plan)
            XCTAssertEqual(try Data(contentsOf: URL(fileURLWithPath: plan.filePath)), payloads[id])
            local.close()
            let reader = AppleLibraryReaderClient(databaseName: databaseName, account: AppleLibraryReaderAccount(
                providerInstanceId: id, normalizedBaseUrl: request.serverURL, username: request.username,
                password: request.password, allowLocalHttp: false), foreground: false)
            reader.setOnline(reachable: false)
            let listener = BindingLibraryListener()
            let subscription = reader.subscribeLibraryWindow(request: AppleLibraryWindowRequest(kind: "songs", rawId: nil,
                listType: "title", genre: "", fromYear: 0, toYear: 0, musicFolderId: nil), listener: listener)
            try await waitUntil(timeout: .seconds(5), failureMessage: "Selected server's seen library was not restored") {
                listener.titles == [index == 0 ? "Library A" : "Library B"]
            }
            subscription.close()
            await withCheckedContinuation { done in reader.close { done.resume() } }
        }
        XCTAssertEqual(credentials.savedProviderInstanceIDs, ["saved-a", "saved-b"])
        print("DULCET SAVED SERVER STORAGE PASS selection=A->B->A media=distinct-bytes queue=restored library=restored deleted=0")
    }

    /// A relaunch with no server restores the saved queue while the download store is still
    /// reading what is on this device. A downloaded current track must wait for that and play
    /// from its file, not be presented as a track that could not play.
    func testADownloadedTrackRestoredOfflineAtLaunchWaitsForLocalMediaInsteadOfFailing() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-offline-restore-\(UUID())")
        let databaseName = "dulcet-offline-restore-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://offline.example.invalid", username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: false, credentialGeneration: 0)
        defer { try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName) }
        let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL, username: fixtureUsername, password: fixturePassword,
            allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 0).errorKind)
        let bytes = bindingPCMWave(seconds: 1)
        let write = try XCTUnwrap(seed.beginStreamingCache(rawId: "offline-restore", container: .wav,
            totalLength: Int64(bytes.count), durationMilliseconds: 1000, rangeStart: 0,
            credentialGeneration: 0, wallClockMilliseconds: 1))
        XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
        XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(database, "UPDATE offline_media_retention SET explicit_download=1;", nil, nil, nil), SQLITE_OK)
        let seedMetadata = "INSERT OR REPLACE INTO cache_track(server_id, raw_id, title, duration_milliseconds, source_container, issue_seq, last_access_wall) VALUES ('\(providerInstanceID)', 'offline-restore', 'Offline restore', 1000, 'wav', 1, 1);"
        XCTAssertEqual(sqlite3_exec(database, seedMetadata, nil, nil, nil), SQLITE_OK)
        sqlite3_close(database)
        let saved = ApplePlaybackQueueClient(databaseName: databaseName)
        XCTAssertNil(saved.selectAccount(providerInstanceId: providerInstanceID).errorKind)
        XCTAssertNil(saved.replaceAndStart(request: ApplePlaybackQueueRequestDto(
            items: [ApplePlaybackQueueItemDto(providerInstanceId: providerInstanceID, rawId: "offline-restore", durationMilliseconds: 1000)],
            sourceKind: "album", sourceRawId: "album-offline", sourceDisplayName: "Offline",
            startIndex: 0, shuffle: false), allowUnavailable: false).errorKind)
        saved.close()

        // The relaunch: a new download store and player over the same database, with no server.
        let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "offline-restore"),
            title: "Offline restore", credits: [], albumTitle: nil, duration: .seconds(1),
            sourceContainer: .wav, mediaSourceID: nil, artwork: .init(seed: "offline-restore", palette: .indigoCoral))
        let queue = ApplePlaybackQueueClient(databaseName: databaseName)
        defer { queue.close() }
        XCTAssertNil(queue.selectAccount(providerInstanceId: providerInstanceID).errorKind)
        let downloads = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { downloads.disconnect() }
        let playback = DulcetCorePlaybackController(queueClient: queue, engine: DulcetAVPlayerEngine(), catalog: [],
                                                    downloadController: downloads)
        let savedSource = DulcetAccountDataSource(connector: DownloadRecoveryConnector(),
            credentialStore: DownloadRecoveryCredentialStore(request: .init(serverURL: account.normalizedServerURL,
                username: account.username, password: account.password, allowLocalHTTP: account.allowLocalHTTP),
                providerInstanceID: providerInstanceID, credentialGeneration: 0),
            playbackController: playback, downloadController: downloads)
        defer { _ = savedSource.currentSnapshot }
        var statuses = [savedSource.currentSnapshot.playbackStatus]
        savedSource.setSnapshotHandler { statuses.append($0.playbackStatus) }
        playback.setNetworkAvailable(false)
        // The condition this test is about: the store has not read the device's files yet.
        XCTAssertTrue(downloads.localMediaIsSettling, "the restore must arrive before the store has read its files")
        XCTAssertNil(downloads.offlinePlaybackAsset(for: track))
        // No screen has opened an album or supplied tracks after launch.
        XCTAssertEqual(playback.currentPresentation.nowPlaying?.current.title, "Offline restore",
                       "The saved track must be visible before the downloads index settles")
        XCTAssertEqual(savedSource.currentSnapshot.nowPlaying?.current.title, "Offline restore",
                       "The launch snapshot must publish the restored track without opening a reader page")
        XCTAssertEqual(savedSource.currentSnapshot.nowPlaying?.phase, .paused,
                       "Launch restores the saved queue paused")
        playback.send(.play)
        try await waitUntil(timeout: .seconds(10), failureMessage: "the restored download never became the paused current track") {
            (!downloads.localMediaIsSettling && statuses.last == .ready) || statuses.contains(.failed)
        }
        XCTAssertFalse(downloads.localMediaIsSettling)
        XCTAssertFalse(statuses.contains(.failed), "a downloaded track restored offline was presented as failed: \(statuses)")
        XCTAssertEqual(statuses.last, .ready)
        try await waitUntil(timeout: .seconds(10), failureMessage: "Play did not start the restored local file") {
            playback.currentPresentation.nowPlaying?.progressBegan == true
        }
        XCTAssertTrue(playback.currentPresentation.nowPlaying?.progressBegan == true)
        print("DULCET OFFLINE RESTORE OBSERVATION localPlaybackProgress=true statuses=\(statuses)")
    }

    /// A streamed queue can reconnect after the local index has settled with no cached file.
    /// The launch selection remains paused during that gap; no user has asked it to play yet.
    func testASavedRemoteOnlyQueueStaysPausedWhileItsAccountReconnects() async throws {
        let databaseName = "dulcet-remote-restore-\(UUID()).db"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-remote-restore-\(UUID())")
        defer { try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName) }
        let seed = ApplePlaybackQueueClient(databaseName: databaseName)
        XCTAssertNil(seed.selectAccount(providerInstanceId: providerInstanceID).errorKind)
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(database, "INSERT OR REPLACE INTO cache_track(server_id, raw_id, title, duration_milliseconds, source_container, issue_seq, last_access_wall) VALUES ('\(providerInstanceID)', 'remote-restore', 'Remote restore', 1000, 'wav', 1, 1);", nil, nil, nil), SQLITE_OK)
        sqlite3_close(database)
        XCTAssertNil(seed.replaceAndStart(request: ApplePlaybackQueueRequestDto(
            items: [ApplePlaybackQueueItemDto(providerInstanceId: providerInstanceID, rawId: "remote-restore", durationMilliseconds: 1000)],
            sourceKind: "album", sourceRawId: "remote-album", sourceDisplayName: "Remote album",
            startIndex: 0, shuffle: false), allowUnavailable: false).errorKind)
        seed.close()
        let queue = ApplePlaybackQueueClient(databaseName: databaseName)
        defer { queue.close() }
        let downloads = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        defer { downloads.disconnect() }
        let playback = DulcetCorePlaybackController(queueClient: queue, engine: DulcetAVPlayerEngine(), catalog: [], downloadController: downloads)
        defer { playback.disconnect() }
        let source = DulcetAccountDataSource(connector: DownloadRecoveryConnector(),
            credentialStore: DownloadRecoveryCredentialStore(request: .init(serverURL: "https://offline.example.invalid",
                username: fixtureUsername, password: fixturePassword, allowLocalHTTP: false),
                providerInstanceID: providerInstanceID, credentialGeneration: 0),
            playbackController: playback, downloadController: downloads)
        XCTAssertEqual(source.currentSnapshot.nowPlaying?.current.title, "Remote restore")
        try await waitUntil(timeout: .seconds(5), failureMessage: "The empty local index never settled") { !downloads.localMediaIsSettling }
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(source.currentSnapshot.nowPlaying?.current.title, "Remote restore",
                       "A saved remote queue must remain named while account negotiation is pending")
        XCTAssertEqual(source.currentSnapshot.nowPlaying?.phase, .paused,
                       "A saved remote queue must not fail merely because reconnect has not finished")
        XCTAssertNotEqual(source.currentSnapshot.playbackStatus, .failed)
    }

    /// A store that settles without reading its files (its reconcile failed) leaves
    /// `localMediaIsSettling` true. The restored start must go ahead with what the store has,
    /// not wait for it again forever with nothing on screen.
    func testARestoredOfflineStartGoesAheadWhenTheStoreSettlesWithoutReadingItsFiles() async throws {
        let store = UnsettledDownloadStore()
        let (playback, statuses, close) = try restoredOfflinePlayback(store: store, name: "settles-unread")
        defer { close() }
        try await waitUntil(timeout: .seconds(5), failureMessage: "the restored start never waited for the store") {
            !store.waiters.isEmpty
        }
        store.releaseWithoutReading()
        try await waitUntil(timeout: .seconds(5), failureMessage: "the restored start waited again after the store settled: \(statuses.values)") {
            statuses.values.contains(.failed) || playback.currentPresentation.nowPlaying?.sessionID != nil
        }
        XCTAssertEqual(store.waiters.count, 1, "One attempt may wait for the download store only once")
    }

    /// A store that never settles must not hold a restored start for ever either.
    func testARestoredOfflineStartGoesAheadWhenTheStoreNeverSettles() async throws {
        let store = UnsettledDownloadStore()
        let (playback, statuses, close) = try restoredOfflinePlayback(store: store, name: "never-settles",
            limit: .milliseconds(300))
        defer { close() }
        try await waitUntil(timeout: .seconds(5), failureMessage: "a store that never settled held the restored start: \(statuses.values)") {
            statuses.values.contains(.failed) || playback.currentPresentation.nowPlaying?.sessionID != nil
        }
        XCTAssertFalse(store.waiters.isEmpty, "the start must have waited for the store first")
        _ = playback
    }

    func testPlayThenPauseWhileTheDownloadStoreIsSettlingRestoresPaused() async throws {
        let store = UnsettledDownloadStore()
        let (playback, _, close) = try restoredOfflinePlayback(store: store, name: "play-then-pause")
        defer { close() }
        XCTAssertEqual(playback.currentPresentation.nowPlaying?.current.title, "Unsettled")
        XCTAssertFalse(store.waiters.isEmpty)
        playback.send(.play)
        playback.send(.pause)
        try await waitUntil(timeout: .seconds(5), failureMessage: "The fixture's local file did not become readable") {
            !store.base.localMediaIsSettling
        }
        store.releaseWithoutReading()
        try await waitUntil(timeout: .seconds(5), failureMessage: "The paused local resource never became ready") {
            playback.currentPresentation.nowPlaying?.sessionID != nil
        }
        XCTAssertEqual(playback.currentPresentation.nowPlaying?.phase, .paused)
        XCTAssertFalse(playback.currentPresentation.nowPlaying?.progressBegan ?? true)
    }

    private final class StatusLog { var values: [DulcetPlaybackSurfaceStatus] = [] }

    private func restoredOfflinePlayback(store: UnsettledDownloadStore, name: String,
                                         limit: Duration? = nil) throws
        -> (DulcetCorePlaybackController, StatusLog, () -> Void) {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("dulcet-unsettled-\(name)-\(UUID())")
        let databaseName = "dulcet-unsettled-\(name)-\(UUID()).db"
        let account = DulcetPlaybackAccount(providerInstanceID: providerInstanceID,
            normalizedServerURL: "https://offline.example.invalid", username: fixtureUsername, password: fixturePassword,
            allowLocalHTTP: false, credentialGeneration: 0)
        // Saved as the passing restore test saves it: a downloaded track, queued.
        let seed = AppleDownloadClient(account: PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: account.normalizedServerURL, username: fixtureUsername, password: fixturePassword,
            allowLocalHttp: false), databaseName: databaseName, downloadRootPath: root.path)
        XCTAssertNil(seed.reconcile(outstandingTaskIdentifiers: [], credentialGeneration: 0).errorKind)
        let bytes = bindingPCMWave(seconds: 1)
        let write = try XCTUnwrap(seed.beginStreamingCache(rawId: "unsettled", container: .wav,
            totalLength: Int64(bytes.count), durationMilliseconds: 1000, rangeStart: 0,
            credentialGeneration: 0, wallClockMilliseconds: 1))
        XCTAssertTrue(seed.appendStreamingCache(writeId: write, bytes: bytes, offset: 0))
        XCTAssertTrue(seed.finishStreamingCache(writeId: write, totalLength: Int64(bytes.count), wallClockMilliseconds: 2))
        seed.close()
        let databaseFile = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(databaseName)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(databaseFile.path, &database), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(database, "UPDATE offline_media_retention SET explicit_download=1;", nil, nil, nil), SQLITE_OK)
        sqlite3_close(database)
        let saved = ApplePlaybackQueueClient(databaseName: databaseName)
        XCTAssertNil(saved.selectAccount(providerInstanceId: providerInstanceID).errorKind)
        XCTAssertNil(saved.replaceAndStart(request: ApplePlaybackQueueRequestDto(
            items: [ApplePlaybackQueueItemDto(providerInstanceId: providerInstanceID, rawId: "unsettled", durationMilliseconds: 1000)],
            sourceKind: "album", sourceRawId: "album-unsettled", sourceDisplayName: "Unsettled",
            startIndex: 0, shuffle: false), allowUnavailable: false).errorKind)
        saved.close()
        let track = DulcetTrack(id: .init(providerInstanceID: providerInstanceID, rawID: "unsettled"),
            title: "Unsettled", credits: [], albumTitle: nil, duration: .seconds(1),
            sourceContainer: .wav, mediaSourceID: nil, artwork: .init(seed: "unsettled", palette: .indigoCoral))
        let queue = ApplePlaybackQueueClient(databaseName: databaseName)
        XCTAssertNil(queue.selectAccount(providerInstanceId: providerInstanceID).errorKind)
        let downloads = DulcetCoreDownloadController(databaseName: databaseName, downloadRootURL: root, sessionConfiguration: .ephemeral)
        store.base = downloads
        let playback = DulcetCorePlaybackController(queueClient: queue, engine: DulcetAVPlayerEngine(), catalog: [],
                                                    downloadController: store)
        if let limit { playback.localMediaSettleLimit = limit }
        let log = StatusLog()
        playback.setPresentationHandler { log.values.append($0.status) }
        store.configure(account: account)
        playback.configureOffline(account: account)
        playback.setNetworkAvailable(false)
        playback.restorePersistedQueue(with: [track], catalogCoverage: .wholeLibrary)
        return (playback, log, { [self] in
            downloads.disconnect(); queue.close()
            try? FileManager.default.removeItem(at: root); removeAdapterTestDatabase(databaseName)
        })
    }

    /// SQLite's descriptor must retain its vnode until its owner has closed it. Unlinking a
    /// fixture while another native facade is still draining poisons that live connection.
    func testAdapterCleanupKeepsAnOpenSQLiteFixtureLinked() throws {
        let name = "dulcet-cleanup-ownership-\(UUID()).db"
        let file = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases").appendingPathComponent(name)
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        var database: OpaquePointer?
        XCTAssertEqual(sqlite3_open(file.path, &database), SQLITE_OK)
        defer { if let database { sqlite3_close(database) }; removeAdapterTestDatabase(name) }
        XCTAssertEqual(sqlite3_exec(database, "CREATE TABLE fixture(value INTEGER)", nil, nil, nil), SQLITE_OK)
        removeAdapterTestDatabase(name)
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path),
            "Cleanup must keep an open SQLite fixture linked until its owner closes")
        XCTAssertEqual(sqlite3_close(database), SQLITE_OK)
        database = nil
        removeAdapterTestDatabase(name)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path),
            "A closed fixture should still be removed")
    }

    private func removeAdapterTestDatabase(_ name: String) {
        let directory = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            .appendingPathComponent("Library/Application Support/databases")
        let files = ["", "-wal", "-shm"].map { directory.appendingPathComponent(name + $0) }
        let fixturePaths = Set(files.map { $0.resolvingSymlinksInPath().path })
        var openFiles: Set<String> = []
        // Disconnecting a Swift adapter is not a join on its native readers or scrobble
        // delivery. Keep the entire SQLite family linked while any owner holds a descriptor.
        // These UUID fixtures belong to a disposable test process. Do not schedule a delayed
        // unlink: an owner can enqueue more work after this call, so retained fixtures live
        // until explicit owner teardown calls us again, or the test container is discarded.
        for descriptor in 0..<getdtablesize() {
            var buffer = [CChar](repeating: 0, count: Int(MAXPATHLEN))
            let result = buffer.withUnsafeMutableBufferPointer { fcntl(descriptor, F_GETPATH, $0.baseAddress!) }
            guard result == 0 else { continue }
            let path = URL(fileURLWithPath: String(cString: buffer)).resolvingSymlinksInPath().path
            if fixturePaths.contains(path) { openFiles.insert(path) }
        }
        guard openFiles.isEmpty else {
            print("DULCET FIXTURE CLEANUP database=\(name) deferred=1 openFiles=\(openFiles.count) removed=0")
            return
        }
        var removed = 0
        for file in files where FileManager.default.fileExists(atPath: file.path) {
            do { try FileManager.default.removeItem(at: file); removed += 1 }
            catch { XCTFail("A closed adapter fixture could not be removed: \(name)") }
        }
        print("DULCET FIXTURE CLEANUP database=\(name) deferred=0 openFiles=0 removed=\(removed)")
    }

    func testOnlyTheRestOfTheSameRecordingCanFinishAPartialDownload() throws {
        let first = DownloadPart(server: "library", tag: "\"one\"", total: 10, received: 6)
        func finish(_ tag: String, server: String = "library", range: String = "bytes 6-9/10") -> DownloadPart? {
            DownloadPart.answer(after: first, request: "bytes=6-9", server: server, tag: tag,
                                contentRange: range, length: 4, declared: "4")
        }
        XCTAssertEqual(finish(first.tag)?.received, 10)
        XCTAssertNil(finish("\"two\""))
        XCTAssertNil(finish("W/\"one\""))
        XCTAssertNil(finish(first.tag, server: "another"))
        XCTAssertNil(finish(first.tag, range: "bytes 6-9/11"))
        XCTAssertNil(finish(first.tag, range: "bytes 5-8/10"))
    }

    func http206ExactLengthFailsClosedWithoutAValidConsistentContentRange() throws {
        let cases: [(label: String, headers: [String: String], expected: Int64?)] = [
            (
                "valid-range",
                ["Content-Range": "bytes 90-99/100", "Content-Length": "10"],
                100
            ),
            ("missing-range", ["Content-Length": "10"], nil),
            (
                "malformed-range",
                ["Content-Range": "definitely-not-a-range", "Content-Length": "10"],
                nil
            ),
            (
                "unknown-total",
                ["Content-Range": "bytes 90-99/*", "Content-Length": "10"],
                nil
            ),
            (
                "total-does-not-match-file",
                ["Content-Range": "bytes 90-99/101", "Content-Length": "10"],
                nil
            ),
            (
                "range-length-does-not-match-content-length",
                ["Content-Range": "bytes 90-99/100", "Content-Length": "9"],
                nil
            ),
        ]

        for testCase in cases {
            let response = try XCTUnwrap(HTTPURLResponse(
                url: URL(string: "https://music.example.invalid/stream")!,
                statusCode: 206,
                httpVersion: "HTTP/1.1",
                headerFields: testCase.headers
            ))
            XCTAssertEqual(
                response.downloadExactContentLength(deliveredFileLength: 100),
                testCase.expected,
                "206-\(testCase.label)"
            )
        }
    }

    func downloadDelegateSecuresTemporaryFileBeforeFacadeReconciliation() throws {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("dulcet-download-inbox-\(UUID().uuidString)", isDirectory: true)
        let source = FileManager.default.temporaryDirectory
            .appendingPathComponent("dulcet-system-download-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try Data("only-copy".utf8).write(to: source)
        defer {
            try? FileManager.default.removeItem(at: source)
            try? FileManager.default.removeItem(at: root)
        }
        let controller = DulcetCoreDownloadController(
            databaseName: "dulcet-inbox-\(UUID().uuidString).db",
            downloadRootURL: root,
            sessionConfiguration: .ephemeral
        )
        let session = URLSession(configuration: .ephemeral)
        let task = session.downloadTask(with: URL(string: "https://music.example.invalid/stream")!)
        task.taskDescription = "download:completion-before-reconciliation"

        controller.urlSession(session, downloadTask: task, didFinishDownloadingTo: source)

        XCTAssertFalse(
            FileManager.default.fileExists(atPath: source.path),
            "the Foundation-owned temporary URL must be moved before the delegate returns"
        )
        let securedFiles = try FileManager.default.contentsOfDirectory(
            at: root.appendingPathComponent(".incoming", isDirectory: true),
            includingPropertiesForKeys: nil
        )
        XCTAssertEqual(securedFiles.filter { $0.pathExtension == "download" }.count, 1)
        XCTAssertEqual(securedFiles.filter { $0.pathExtension == "json" }.count, 1)
        session.invalidateAndCancel()
        controller.disconnect()
    }

    func backgroundSessionFinishDelegateIsImplemented() {
        let controller = DulcetCoreDownloadController(
            databaseName: "dulcet-background-\(UUID().uuidString).db",
            downloadRootURL: FileManager.default.temporaryDirectory,
            sessionConfiguration: .ephemeral
        )

        XCTAssertTrue(
            controller.responds(
                to: #selector(URLSessionDelegate.urlSessionDidFinishEvents(forBackgroundURLSession:))
            )
        )
        controller.disconnect()
    }

    func backgroundSessionHandoffWaitsUntilDelegateFinishesEvents() async throws {
        let controller = DulcetCoreDownloadController(
            databaseName: "dulcet-background-wait-\(UUID().uuidString).db",
            downloadRootURL: FileManager.default.temporaryDirectory,
            sessionConfiguration: .ephemeral
        )
        var handoffFinished = false
        Task { @MainActor in
            await controller.handleBackgroundSessionEvents()
            handoffFinished = true
        }
        try await Task.sleep(for: .milliseconds(20))
        XCTAssertFalse(handoffFinished)

        controller.urlSessionDidFinishEvents(forBackgroundURLSession: .shared)

        try await waitUntil(
            timeout: .seconds(1),
            failureMessage: "the app-level background handoff did not finish"
        ) {
            handoffFinished
        }
        controller.disconnect()
    }

    #if os(macOS)
    func downloadTriggerPromotesValidatedResponseAtomically() async throws {
        try await proveDownloadTriggerPromotesValidatedResponseAtomically()
    }

    func offlinePlaybackLoadsIdenticalBytesAfterNetworkClientsClose() async throws {
        try await proveOfflinePlaybackLoadsIdenticalBytesAfterNetworkClientsClose()
    }
    #elseif os(iOS)
    func downloadTriggerPromotesValidatedResponseAtomicallyOnIOS() async throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .phone)
        try await proveDownloadTriggerPromotesValidatedResponseAtomically()
    }

    func offlinePlaybackLoadsIdenticalBytesAfterNetworkClientsCloseOnIOS() async throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .phone)
        try await proveOfflinePlaybackLoadsIdenticalBytesAfterNetworkClientsClose()
    }

    func downloadTriggerPromotesValidatedResponseAtomicallyOnIPadOS() async throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        try await proveDownloadTriggerPromotesValidatedResponseAtomically()
    }

    func offlinePlaybackLoadsIdenticalBytesAfterNetworkClientsCloseOnIPadOS() async throws {
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad)
        try await proveOfflinePlaybackLoadsIdenticalBytesAfterNetworkClientsClose()
    }
    #endif

    /// §13.1's exception covers recovery of an earlier Download; it does not require Reconnect.
    func savedLaunchRecoversAMissingPreviouslyDownloadedFileBeforeReconnect() async throws {
        try await proveSavedLaunchRecovery(.missingFile)
    }

    func savedLaunchRecoversAPreviouslyDownloadedFileAfterCredentialGenerationChanges() async throws {
        try await proveSavedLaunchRecovery(.changedCredentialGeneration)
    }

    /// An intact download requires no recovery request while launch negotiation is running.
    func savedLaunchWithAnIntactDownloadMakesNoDownloadRecoveryRequests() async throws {
        try await proveSavedLaunchRecovery(.intact)
    }

    /// A new Download is outside §13.1's recovery exception, even after the saved controller
    /// has reconciled and could issue a stream immediately if presentation allowed the action.
    func savedLaunchDownloadTapWaitsForNegotiation() async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let browseBaseline = try await downloadProxyRequests(baseURL: context.baseURL, since: 0).total
        let track = try await loadLiveTrack(baseURL: context.baseURL)
        XCTAssertEqual(track.availability, .playable)
        let browseRequests = try await downloadProxyRequests(baseURL: context.baseURL, since: browseBaseline)
        XCTAssertGreaterThan(browseRequests.entries.count, 0, "the request counter must observe the live seed read")
        XCTAssertTrue(browseRequests.entries.contains { $0.answered && $0.status == 200 })
        context.controller.disconnect()

        let replacement = DulcetCoreDownloadController(
            databaseName: context.databaseName,
            downloadRootURL: context.downloadRoot,
            sessionConfiguration: .ephemeral
        )
        defer { replacement.disconnect() }
        let connector = DownloadRecoveryConnector()
        let source = DulcetAccountDataSource(
            connector: connector,
            credentialStore: DownloadRecoveryCredentialStore(
                request: DulcetAccountConnectRequest(
                    serverURL: context.baseURL,
                    username: fixtureUsername,
                    password: fixturePassword,
                    allowLocalHTTP: true
                ),
                providerInstanceID: providerInstanceID,
                credentialGeneration: 7
            ),
            downloadController: replacement
        )
        defer { _ = source.currentSnapshot }
        var reconciled = false
        // configure's getAllTasks answer is delivered asynchronously to this main actor. Install
        // the witness before yielding, so the action is driven after actual local reconciliation.
        replacement.setStateRefreshHandler { reconciled = true }
        try await waitUntil(timeout: .seconds(10), failureMessage: "saved downloads did not reconcile") {
            reconciled
        }
        XCTAssertEqual(source.currentSnapshot.accountConnection, .connecting)
        XCTAssertTrue(source.downloadsEnabled)
        XCTAssertEqual(replacement.status(for: track.id), .notDownloaded)

        source.send(.requestDownload(track))

        try await Task.sleep(for: .seconds(3))
        let observed = try await downloadProxyRequests(baseURL: context.baseURL, since: browseRequests.total)
        XCTAssertEqual(observed.entries.filter { $0.endpoint != "ping" }.count, 0,
                       "Only the authenticated identity check may run; a new Download must wait for successful negotiation")
        XCTAssertEqual(replacement.status(for: track.id), .notDownloaded, "the tap must not enqueue a transfer")
        XCTAssertEqual(connector.requestCount, 1, "saved launch reconnects without permitting a new stream yet")
        XCTAssertEqual(source.currentSnapshot.accountConnection, .connecting)
        XCTAssertTrue(try regularFiles(in: context.downloadRoot).isEmpty)
    }

    private enum SavedDownloadRecovery: Equatable {
        case missingFile, changedCredentialGeneration, intact
    }

    private func proveSavedLaunchRecovery(_ recovery: SavedDownloadRecovery) async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let track = try await loadLiveTrack(baseURL: context.baseURL)
        let seedBaseline = try await downloadProxyRequests(baseURL: context.baseURL, since: 0).total
        context.controller.requestDownload(track)
        try await waitUntil(timeout: .seconds(60), failureMessage: "the earlier Download did not finish") {
            context.controller.status(for: track.id) == .downloaded
        }
        let originalFile = try XCTUnwrap(try regularFiles(in: context.downloadRoot).first)
        let originalBytes = try Data(contentsOf: originalFile)
        XCTAssertFalse(originalBytes.isEmpty)
        context.controller.disconnect()
        if recovery == .missingFile {
            try FileManager.default.removeItem(at: originalFile)
            XCTAssertFalse(FileManager.default.fileExists(atPath: originalFile.path))
        } else {
            XCTAssertTrue(FileManager.default.fileExists(atPath: originalFile.path))
        }

        // Nothing after this baseline browses, connects, or asks for another Download. The real
        // saved-account presentation configures the replacement controller as production does.
        let seedRequests = try await downloadProxyRequests(baseURL: context.baseURL, since: seedBaseline)
        let seedTransfers = seedRequests.entries.filter { $0.endpoint != "ping" }
        XCTAssertEqual(seedTransfers.count, 1, "the request counter must observe the earlier Download beside its identity checks")
        let seedStream = try XCTUnwrap(seedTransfers.first)
        XCTAssertEqual(seedStream.endpoint, "stream")
        XCTAssertEqual(seedStream.rawID, track.id.rawID)
        XCTAssertTrue(seedStream.answered)
        XCTAssertEqual(seedStream.status, 200)
        let baseline = seedRequests.total
        let replacement = DulcetCoreDownloadController(
            databaseName: context.databaseName,
            downloadRootURL: context.downloadRoot,
            sessionConfiguration: .ephemeral
        )
        defer { replacement.disconnect() }
        let connector = DownloadRecoveryConnector()
        let source = DulcetAccountDataSource(
            connector: connector,
            credentialStore: DownloadRecoveryCredentialStore(
                request: DulcetAccountConnectRequest(
                    serverURL: context.baseURL,
                    username: fixtureUsername,
                    password: fixturePassword,
                    allowLocalHTTP: true
                ),
                providerInstanceID: providerInstanceID,
                credentialGeneration: recovery == .changedCredentialGeneration ? 8 : 7
            ),
            downloadController: replacement
        )
        defer { _ = source.currentSnapshot }
        XCTAssertEqual(source.currentSnapshot.accountConnection, .connecting)
        try await waitUntil(timeout: .seconds(60), failureMessage: "saved launch did not recover the download") {
            replacement.status(for: track.id) == .downloaded
        }
        let asset = try XCTUnwrap(replacement.offlinePlaybackAsset(for: track))
        XCTAssertEqual(asset.exactByteLength, Int64(originalBytes.count))
        XCTAssertEqual(try Data(contentsOf: originalFile), originalBytes)

        // A duplicate recovery can arrive after promotion; count only after that work settles.
        try await Task.sleep(for: .seconds(3))
        let observed = try await downloadProxyRequests(baseURL: context.baseURL, since: baseline)
        XCTAssertEqual(connector.requestCount, 1, "saved launch reconnects independently of download recovery")
        XCTAssertEqual(source.currentSnapshot.accountConnection, .connecting)
        XCTAssertTrue(observed.entries.contains { $0.endpoint == "ping" && $0.answered && $0.status == 200 },
                      "Saved recovery must authenticate server identity before resuming remote work")
        let recoveryTransfers = observed.entries.filter { $0.endpoint != "ping" }
        if recovery == .intact {
            XCTAssertEqual(recoveryTransfers.count, 0, "an intact download has no recovery read to make")
        } else {
            XCTAssertEqual(recoveryTransfers.count, 1, "only the permitted recovery stream may be sent beside identity checks")
            let stream = try XCTUnwrap(recoveryTransfers.first)
            XCTAssertEqual(stream.endpoint, "stream")
            XCTAssertEqual(stream.rawID, track.id.rawID)
            XCTAssertTrue(stream.answered, "the replacement must promote the actual server response")
            XCTAssertEqual(stream.status, 200)
        }
    }

    private func downloadProxyRequests(
        baseURL: String, since: Int
    ) async throws -> (total: Int, entries: [DownloadRecoveryWireEntry]) {
        // makeContext already restricts this URL to the disposable loopback server. The proof
        // routes that server through its counting proxy; this control path never forwards to /rest.
        var components = try XCTUnwrap(URLComponents(string: baseURL))
        components.path = "/__dulcet/requests"
        components.queryItems = [URLQueryItem(name: "since", value: String(since))]
        let url = try XCTUnwrap(components.url)
        let (bytes, response) = try await URLSession.shared.data(from: url)
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
        let object = try XCTUnwrap(try JSONSerialization.jsonObject(with: bytes) as? [String: Any])
        let total = try XCTUnwrap(object["total"] as? Int)
        let entries = try XCTUnwrap(object["requests"] as? [[String: Any]])
        return (total, try entries.map { entry in
            DownloadRecoveryWireEntry(
                endpoint: try XCTUnwrap(entry["endpoint"] as? String),
                rawID: entry["id"] as? String,
                answered: try XCTUnwrap(entry["answered"] as? Bool),
                status: try XCTUnwrap(entry["status"] as? Int)
            )
        })
    }

    private func proveDownloadTriggerPromotesValidatedResponseAtomically() async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let track = try await loadLiveTrack(baseURL: context.baseURL)

        XCTAssertTrue(try regularFiles(in: context.downloadRoot).isEmpty)
        context.controller.requestDownload(track)

        try await waitUntil(
            timeout: .seconds(60),
            failureMessage: "the \(platformLabel) executor did not reach the downloaded state"
        ) {
            context.controller.status(for: track.id) == .downloaded
        }

        let asset = try XCTUnwrap(context.controller.offlinePlaybackAsset(for: track))
        let files = try regularFiles(in: context.downloadRoot)
        XCTAssertEqual(files.count, 1, "a successful transfer must leave exactly one promoted file")
        XCTAssertFalse(
            files.contains { $0.lastPathComponent.hasSuffix(".partial") },
            "the temporary transfer file must not remain visible after promotion"
        )
        let file = try XCTUnwrap(files.first)
        let attributes = try FileManager.default.attributesOfItem(atPath: file.path)
        let storedByteCount = try XCTUnwrap(attributes[.size] as? NSNumber).int64Value
        XCTAssertGreaterThan(storedByteCount, 0)
        XCTAssertEqual(storedByteCount, asset.exactByteLength)

        try await proveStreamCacheThroughPlaybackEngine()
        try await proveStreamCacheAndAutomaticRetention()
        // Existing Mac/iPhone/iPad conformance selectors also execute these isolated adapter
        // regressions, so the next full run exercises ownership, inbox cleanup and preference
        // delivery across asynchronous transfer reconciliation.
        try testAdapterCleanupKeepsAnOpenSQLiteFixtureLinked()
        try await testRebindingTheSameProviderRejectsPriorLocalBytesAndLateCacheCallbacks()
        try await testLocalPlaybackStopsBeforeARealBindingPurgeAndEquivalentRefreshKeepsIt()
        try await testSavedServerRoundTripRestoresLocalMediaQueueAndSeenLibrary()
        try await testKnownServerReplacementQuarantinesLateMediaAndKeepsOfflinePlayback()
        try await testACompletedDeliveryWinsAgainstALatePreparedDownload()
        try await testAnAuthorizedNativeDeliveryPromotesOfflineWithoutAnotherIdentityRequest()
        try await testKnownReplacementRejectsAnAlreadyDeliveredAuthorizedNativeTask()
        try await testRestoredReceiptWinsBeforeRemoteTaskEnumerationReturns()
        try await testPendingReceiptWinsAgainstAnAlreadyPreparedDownload()
        try testKnownReplacementRetiresNetworkDeliveryOnceAndKeepsTheSavedQueue()
        try await testKnownReplacementRejectsLateCurrentResolve()
        try await testKnownReplacementRejectsLatePreloadResolve()
        try await testDownloadFirstRejectionBlocksHeldCurrentBeforeSourceNotification()
        try await testDownloadFirstRejectionBlocksHeldPreloadBeforeSourceNotification()
        try await testSameIdentityDownloadProbePreservesHeldCurrentAuthority()
        try await testDownloadRejectionStopsAutoplayFallbacksAfterHeldSeedReply()
        try await testSameIdentityProbePreservesAutoplayFallbacksAfterHeldSeedReply()
        #if os(macOS)
        try await DulcetCorePlaybackSystemTests().testRejectedArtworkCompletionCannotReplacePausedPlayersExistingImage()
        #endif
        try await testKnownReplacementBlocksAnInstalledResourcesNextHTTPRange()
        try await testRestoredCompletionWhoseRowWasRemovedCleansOnlyItsSecuredInboxPair()
        try await testAutomaticDownloadPreferenceIsNotLostDuringSameAccountReconciliation()
        try await testPendingAutomaticDownloadPreferenceUsesLatestIntentAndDoesNotCrossAccounts()

        print(
            "CONF-51 \(platformLabel) DOWNLOAD trigger=platform-executor"
                + " response=validated promotion=atomic exact_bytes=\(storedByteCount)"
        )
    }

    /// A real AVPlayer consumes the streamed response; cache promotion cannot be caused by
    /// the manual sparse-range proof below. A fresh engine then consumes only the local file.
    private func proveStreamCacheThroughPlaybackEngine() async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let track = try await loadLiveTrack(baseURL: context.baseURL,
            minimumDurationMilliseconds: 2_000, maximumDurationMilliseconds: 5_000)
        try await waitUntil(timeout: .seconds(10), failureMessage: "engine cache policy never reconciled") {
            context.controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        let account = PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: context.baseURL, username: fixtureUsername, password: fixturePassword, allowLocalHttp: true)
        let wire = ApplePlaybackWireClient(account: account)
        defer { wire.close() }
        let plan = try await resolveStreamingPlan(wire: wire, context: context, track: track)
        let onlineMediaTime = try await withPlaybackEngine { online in
            let onlineProgress = OfflineEngineProgress()
            online.setEventListener { event in
                onlineProgress.record(event)
            }
            let onlinePrepared = await execute(online, .prepare(commandID: .init("cache-engine-online-prepare"), plan: plan))
            XCTAssertEqual(onlinePrepared, .accepted(commandID: .init("cache-engine-online-prepare")))
            _ = await execute(online, .setVolume(commandID: .init("cache-engine-online-mute"), volume: 0))
            _ = await execute(online, .play(commandID: .init("cache-engine-online-play")))
            try await waitUntil(timeout: .seconds(20), failureMessage: "AVPlayer did not stream, advance and promote cache: \(onlineProgress.failure ?? "no engine failure")") {
                onlineProgress.position > 0 && context.controller.status(for: track.id) == .cached
            }
            XCTAssertGreaterThan(onlineProgress.position, 0, "the production player clock must advance while streaming")
            XCTAssertNil(onlineProgress.failure)
            XCTAssertGreaterThan(context.controller.offlineLibraryStorage.cacheBytes, 0)
            XCTAssertEqual(context.controller.offlineLibraryStorage.downloadBytes, 0)
            return onlineProgress.position
        }
        context.controller.closeNetworkAccessForTesting()
        wire.close()
        let local = try XCTUnwrap(context.controller.offlinePlaybackAsset(for: track))
        let localPlan = DulcetPlaybackPlan(playbackSessionID: .init("cache-engine-local-session"),
            attemptID: .init("cache-engine-local-attempt"), deliveryProtocol: .httpProgressive,
            expectedContainer: local.expectedContainer, resource: local.resource,
            metadata: .init(title: track.title, artist: nil, albumTitle: track.albumTitle))
        let offlineMediaTime = try await withPlaybackEngine { offline in
            let offlineProgress = OfflineEngineProgress()
            offline.setEventListener { offlineProgress.record($0) }
            let offlinePrepared = await execute(offline, .prepare(commandID: .init("cache-engine-offline-prepare"), plan: localPlan))
            XCTAssertEqual(offlinePrepared, .accepted(commandID: .init("cache-engine-offline-prepare")))
            _ = await execute(offline, .setVolume(commandID: .init("cache-engine-offline-mute"), volume: 0))
            _ = await execute(offline, .play(commandID: .init("cache-engine-offline-play")))
            try await waitUntil(timeout: .seconds(15), failureMessage: "cached AVPlayer did not advance with network closed: \(offlineProgress.failure ?? "no engine failure")") {
                offlineProgress.position > 0
            }
            XCTAssertGreaterThan(offlineProgress.position, 0, "cached playback must advance the real player clock")
            XCTAssertNil(offlineProgress.failure)
            return offlineProgress.position
        }
        print("OFFLINE-CACHE-ENGINE \(platformLabel) online-media-time=\(onlineMediaTime) cache=promoted network=closed offline-media-time=\(offlineMediaTime)")
    }

    /// Await release on success, cancellation and assertion-wait errors before the caller's
    /// context teardown can remove the media files AVFoundation was reading.
    private func withPlaybackEngine<T>(_ body: (DulcetAVPlayerEngine) async throws -> T) async throws -> T {
        let engine = DulcetAVPlayerEngine()
        do {
            let result = try await body(engine)
            _ = await execute(engine, .release(commandID: .init("cache-engine-scope-release")))
            return result
        } catch {
            _ = await execute(engine, .release(commandID: .init("cache-engine-scope-release-error")))
            throw error
        }
    }

    private func execute(_ engine: DulcetAVPlayerEngine, _ command: DulcetPlaybackCommand) async -> DulcetPlaybackCommandOutcome {
        await withCheckedContinuation { continuation in
            engine.execute(command) { continuation.resume(returning: $0) }
        }
    }

    private func resolveStreamingPlan(wire: ApplePlaybackWireClient, context: DownloadIntegrationContext,
                                      track: DulcetTrack,
                                      quality: StreamingQuality = .original) async throws -> DulcetPlaybackPlan {
        let container = try XCTUnwrap(track.sourceContainer)
        let coreContainer: AudioContainer = switch container {
        case .mp3: .mp3; case .mp4: .mp4; case .wav: .wav
        case .flac: .flac; case .ogg: .ogg; case .adtsAAC: .adtsaac; case .other: .other
        }
        let resolved: DulcetPlaybackPlan? = await withCheckedContinuation { continuation in
            _ = wire.startResolve(request: PlaybackResolveRequest(
                playbackSessionId: PlaybackSessionId(value: "offline-cache-session"),
                attemptId: AttemptId(value: "offline-cache-attempt"),
                itemId: ProviderItemId(providerInstanceId: providerInstanceID, rawId: track.id.rawID),
                sourceContainer: coreContainer, supportsTranscodingExtension: false,
                deviceProfile: PlaybackDeviceProfile(name: "Dulcet offline proof", platform: "Apple",
                    maxAudioBitrate: 1_536_000, maxTranscodingAudioBitrate: 320_000,
                    directPlayProfiles: [DirectPlayAudioProfile(containers: [coreContainer], audioCodecs: ["mp3", "aac", "flac", "pcm", "vorbis"], protocols: ["http"], maxAudioChannels: 8)],
                    transcodingProfiles: [TranscodingAudioProfile(container: .mp3, audioCodec: "mp3", protocol: "http", maxAudioChannels: 2)]),
                legacyPreference: LegacyPlaybackPreference(format: nil, maxBitRateKbps: nil), legacyTimeOffset: nil).withStreamingQuality(quality: quality)) {
                    // Keep the Kotlin DTO in this callback's actor region. Only the Swift
                    // Sendable plan crosses the continuation boundary.
                    let plan = $0.plan.map { corePlan in
                        DulcetCorePlaybackPlanFactory.makePlan(client: wire, corePlan: corePlan,
                            metadata: .init(title: track.title, artist: nil, albumTitle: track.albumTitle),
                            wrapResource: { resource, expected in
                                context.controller.cachingResource(
                                    resource,
                                    track: track,
                                    expectedContainer: expected,
                                    qualityWireName: quality.wireName
                                )
                            })
                    }
                    continuation.resume(returning: plan)
                }
        }
        return try XCTUnwrap(resolved)
    }

    /// Runs under each existing Mac/iPhone/iPad download selector, so the regular full Apple
    /// conformance run exercises the same streamed bytes and ownership transitions as the apps.
    private func proveStreamCacheAndAutomaticRetention() async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let track = try await loadLiveTrack(baseURL: context.baseURL)
        try await waitUntil(timeout: .seconds(10), failureMessage: "offline policy never reconciled") {
            context.controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        let endpointAccount = PlaybackEndpointAccount(providerInstanceId: providerInstanceID,
            normalizedBaseUrl: context.baseURL, username: fixtureUsername, password: fixturePassword, allowLocalHttp: true)
        let wire = ApplePlaybackWireClient(account: endpointAccount)
        defer { wire.close() }
        let plan = try await resolveStreamingPlan(wire: wire, context: context, track: track)
        let resource = try XCTUnwrap(plan.resource as? any DulcetPlaybackResourceLoading)
        let head = await load(resource: resource, range: .init(start: 0, endInclusive: 4_095))
        guard case let .loaded(_, headerInfo) = head else { XCTFail("stream header did not validate: \(head), track=\(track.title), container=\(String(describing: track.sourceContainer))"); return }
        // AVFoundation commonly reads the metadata tail before returning to the audio body.
        // Exercise that real request ordering, followed by overlapping sequential reads.
        let tail = await load(resource: resource, range: .init(start: max(0, headerInfo.contentLength - 4_096),
                                                             endInclusive: headerInfo.contentLength - 1))
        guard case .loaded = tail else { XCTFail("out-of-order metadata tail did not validate"); return }
        var streamed = Data()
        var total: Int64 = .max
        while Int64(streamed.count) < total {
            let start = Int64(streamed.count)
            let outcome = await load(resource: resource, range: .init(start: start, endInclusive: min(total - 1, start + 256 * 1024 - 1)))
            guard case let .loaded(bytes, info) = outcome else { XCTFail("streamed bytes did not pass inline validation"); return }
            XCTAssertFalse(bytes.isEmpty)
            guard !bytes.isEmpty else { return }
            total = info.contentLength
            streamed.append(bytes)
        }
        try await waitUntil(timeout: .seconds(10), failureMessage: "streaming response did not promote to cache") {
            context.controller.offlineLibraryStorage.cacheBytes == Int64(streamed.count)
        }
        XCTAssertEqual(context.controller.status(for: track.id), .cached)
        context.controller.closeNetworkAccessForTesting()
        wire.close()
        let cached = try XCTUnwrap(context.controller.offlinePlaybackAsset(for: track))
        let replay = await load(resource: cached.resource, range: .init(start: 0, endInclusive: cached.exactByteLength - 1))
        if case let .loaded(bytes, _) = replay { XCTAssertEqual(bytes, streamed) }
        else { XCTFail("cached song failed with network clients closed") }
        XCTAssertEqual(context.controller.offlineLibraryStorage.downloadBytes, 0)

        // The real Settings executor must trim artwork using the prospective limit before
        // mutating the stream quota. A clear uses a separate target-zero shared plan.
        let originalBudget = context.controller.offlineLibraryStorage.cacheBudgetBytes
        let smallerBudget = max(Int64(streamed.count), originalBudget / 2)
        var artworkBudgetApplied = false
        var artworkClearApplied = false
        context.controller.reconcileArtworkCache = { serverID, intent in
            XCTAssertEqual(serverID, self.providerInstanceID)
            switch intent {
            case let .reconcile(reservationBytes, budgetBytesOverride):
                guard let budgetBytesOverride else { return }
                XCTAssertEqual(reservationBytes, 0)
                XCTAssertEqual(budgetBytesOverride, smallerBudget)
                XCTAssertEqual(context.controller.offlineLibraryStorage.cacheBudgetBytes, originalBudget)
                let plan = context.controller.artworkCachePlan(serverID: serverID, evictableBytes: 20,
                    pinnedBytes: 0, intent: intent)
                XCTAssertNotNil(plan)
                // The executor reports the completed trim before media eviction is considered.
                _ = context.controller.artworkCachePlan(serverID: serverID, evictableBytes: 0,
                    pinnedBytes: 0, intent: intent)
                artworkBudgetApplied = true
            case .clear:
                XCTAssertGreaterThan(context.controller.offlineLibraryStorage.cacheBytes, 0)
                let plan = context.controller.artworkCachePlan(serverID: serverID, evictableBytes: 20,
                    pinnedBytes: 0, intent: intent)
                XCTAssertEqual(plan?.targetEvictableBytes, 0)
                _ = context.controller.artworkCachePlan(serverID: serverID, evictableBytes: 0,
                    pinnedBytes: 0, intent: intent)
                artworkClearApplied = true
            }
        }
        context.controller.setStreamingCacheBudgetBytes(smallerBudget)
        try await waitUntil(timeout: .seconds(10), failureMessage: "cache budget did not follow artwork trim") {
            context.controller.offlineLibraryStorage.cacheBudgetBytes == smallerBudget
        }
        XCTAssertTrue(artworkBudgetApplied)
        XCTAssertEqual(context.controller.offlineLibraryStorage.cacheBytes, Int64(streamed.count))
        context.controller.clearStreamingCache()
        try await waitUntil(timeout: .seconds(10), failureMessage: "clear did not follow artwork trim") { artworkClearApplied }
        // The active playback resource keeps its validated local file protected from Clear.
        XCTAssertNotNil(context.controller.offlinePlaybackAsset(for: track))
        context.controller.reconcileArtworkCache = nil
        print("OFFLINE-CACHE \(platformLabel) validated-stream=tee sparse-ranges=true offline=identical artwork-first=true active-clear=protected bytes=\(streamed.count)")

        // Automatic downloads require the advertised My Library contract. Plain OpenSubsonic
        // retains the cache proof above; the Dulcet Server fixture also runs the real add/remove.
        let automatic = try makeContext()
        defer { automatic.tearDown() }
        let reader = AppleLibraryReaderClient(databaseName: automatic.databaseName,
            account: AppleLibraryReaderAccount(providerInstanceId: providerInstanceID, normalizedBaseUrl: automatic.baseURL,
                username: fixtureUsername, password: fixturePassword, allowLocalHttp: true), foreground: true, readsDownloads: true)
        defer { reader.close() }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            _ = reader.connect { _ in continuation.resume() }
        }
        let library = AppleMyLibraryClient(reader: reader)
        let listener = OfflineLibraryIntegrationListener(rawID: track.id.rawID) {
            automatic.controller.reconcileMyLibrary()
        }
        let subscription = library.subscribe(sort: "recentlyAdded", listener: listener)
        defer { subscription.close() }
        let availability: String = await withCheckedContinuation { continuation in
            _ = library.refresh { continuation.resume(returning: $0.availability) }
        }
        guard availability == "available" else { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            _ = library.warmAutomaticDownloadDetails(albumIds: [], trackIds: [track.id.rawID], playlistIds: [], loadPlaylistIndex: false) {
                _ in continuation.resume()
            }
        }
        automatic.controller.setAutomaticDownloadContactPermitted(false)
        automatic.controller.setAutomaticDownloadsEnabled(true)
        XCTAssertTrue(library.add(kind: "track", rawId: track.id.rawID))
        try await waitUntil(timeout: .seconds(10), failureMessage: "cached My Library member never published") {
            listener.membership == "added"
        }
        let heldConnector = DownloadRecoveryConnector()
        let savedSource = DulcetAccountDataSource(connector: heldConnector,
            credentialStore: DownloadRecoveryCredentialStore(request: .init(serverURL: automatic.baseURL,
                username: fixtureUsername, password: fixturePassword, allowLocalHTTP: true),
                providerInstanceID: providerInstanceID, credentialGeneration: 7, allowsNegotiatedSave: true),
            downloadController: automatic.controller)
        defer { _ = savedSource.currentSnapshot }
        try await waitUntil(timeout: .seconds(10), failureMessage: "saved automatic policy never reconciled") {
            automatic.controller.offlineLibraryStorage.cacheBudgetBytes > 0
        }
        automatic.controller.reconcileMyLibrary()
        XCTAssertEqual(automatic.controller.status(for: track.id), .notDownloaded,
                       "Cached membership cannot create a new download while saved negotiation is held")
        XCTAssertEqual(automatic.controller.offlineLibraryStorage.queuedAutomaticCount, 0)
        XCTAssertTrue(try regularFiles(in: automatic.downloadRoot).isEmpty)
        XCTAssertEqual(savedSource.currentSnapshot.accountConnection, .connecting)
        heldConnector.complete(.connected(.init(serverName: "Disposable fixture", normalizedServerURL: automatic.baseURL)))
        try await waitUntil(timeout: .seconds(60), failureMessage: "My Library add did not automatically download") {
            automatic.controller.status(for: track.id) == .downloaded
        }
        XCTAssertGreaterThan(automatic.controller.offlineLibraryStorage.downloadBytes, 0)
        let explicitUpgrade = expectation(description: "explicit Keep Download ownership recorded")
        automatic.controller.setStatusHandler { id, state in
            if id == track.id, state == .downloaded { explicitUpgrade.fulfill() }
        }
        automatic.controller.requestDownload(track) // Explicit Keep Download upgrades the same row.
        await fulfillment(of: [explicitUpgrade], timeout: 10)
        XCTAssertTrue(library.remove(kind: "track", rawId: track.id.rawID))
        try await waitUntil(timeout: .seconds(10), failureMessage: "My Library removal did not publish") {
            listener.membership == "notAdded"
        }
        XCTAssertNotNil(automatic.controller.offlinePlaybackAsset(for: track), "explicit download must survive My Library removal")
        automatic.controller.setAutomaticDownloadsEnabled(false)
        XCTAssertNotNil(automatic.controller.offlinePlaybackAsset(for: track), "explicit download must survive disabling Automatic Downloads")
        XCTAssertEqual(automatic.controller.status(for: track.id), .downloaded)
        print("OFFLINE-AUTO \(platformLabel) trigger=my-library-add held-contact=no-new-row negotiated=downloaded explicit-survives-remove-and-off=true")
    }

    private func proveOfflinePlaybackLoadsIdenticalBytesAfterNetworkClientsClose() async throws {
        let context = try makeContext()
        defer { context.tearDown() }
        let track = try await loadLiveTrack(baseURL: context.baseURL)
        context.controller.requestDownload(track)

        try await waitUntil(
            timeout: .seconds(60),
            failureMessage: "the independent offline-playback setup download did not complete"
        ) {
            context.controller.status(for: track.id) == .downloaded
        }

        let file = try XCTUnwrap(try regularFiles(in: context.downloadRoot).first)
        let expectedBytes = try Data(contentsOf: file)
        XCTAssertFalse(expectedBytes.isEmpty)

        context.controller.closeNetworkAccessForTesting()
        let asset = try XCTUnwrap(
            context.controller.offlinePlaybackAsset(for: track),
            "the durable policy must still produce a local plan after its network clients close"
        )
        XCTAssertEqual(asset.exactByteLength, Int64(expectedBytes.count))
        let outcome = await load(
            resource: asset.resource,
            range: DulcetPlaybackByteRange(
                start: 0,
                endInclusive: asset.exactByteLength - 1
            )
        )
        switch outcome {
        case let .loaded(actualBytes, information):
            XCTAssertEqual(actualBytes, expectedBytes)
            XCTAssertEqual(information.contentLength, Int64(expectedBytes.count))
            XCTAssertTrue(information.supportsByteRanges)
        case let .failed(error, refreshReason):
            XCTFail(
                "local playback failed after network close: error=\(error)"
                    + " refresh=\(String(describing: refreshReason))"
            )
        case .cancelled:
            XCTFail("local playback was unexpectedly cancelled after network close")
        }

        print(
            "CONF-52 \(platformLabel) OFFLINE PLAYBACK network=closed"
                + " source=local-file identical_bytes=\(expectedBytes.count)"
        )
    }

    private var platformLabel: String {
        #if os(macOS)
        "MACOS"
        #elseif os(iOS)
        UIDevice.current.userInterfaceIdiom == .pad ? "IPADOS" : "IOS"
        #endif
    }

    private func makeContext() throws -> DownloadIntegrationContext {
        let environment = ProcessInfo.processInfo.environment
        let baseURL = environment["DULCET_CONFORMANCE_BASE_URL"] ?? ""
        let disposable = environment["DULCET_CONFORMANCE_DISPOSABLE"]
        var violations: [String] = []

        if disposable == nil {
            violations.append("DULCET_CONFORMANCE_DISPOSABLE is missing from the test process")
        } else if disposable != "true" {
            violations.append("DULCET_CONFORMANCE_DISPOSABLE must equal true")
        }

        if baseURL.isEmpty {
            violations.append("DULCET_CONFORMANCE_BASE_URL is missing or empty in the test process")
        } else if let components = URLComponents(string: baseURL) {
            if components.scheme != "http" {
                violations.append("DULCET_CONFORMANCE_BASE_URL scheme must be http")
            }
            if components.host != "127.0.0.1" {
                violations.append("DULCET_CONFORMANCE_BASE_URL host must be literal 127.0.0.1")
            }
            if components.port == nil {
                violations.append("DULCET_CONFORMANCE_BASE_URL must include a port")
            }
            if !components.path.isEmpty {
                violations.append("DULCET_CONFORMANCE_BASE_URL path must be empty")
            }
            if components.query != nil {
                violations.append("DULCET_CONFORMANCE_BASE_URL query must be absent")
            }
            if components.fragment != nil {
                violations.append("DULCET_CONFORMANCE_BASE_URL fragment must be absent")
            }
        } else {
            violations.append("DULCET_CONFORMANCE_BASE_URL must be a valid URL")
        }

        guard violations.isEmpty else {
            XCTFail(
                "downloads may run only against the disposable loopback conformance server; "
                    + "environment violations: \(violations.joined(separator: "; "))"
            )
            throw DownloadIntegrationPrecondition.invalidEnvironment
        }
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("dulcet-apple-download-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let databaseName = "dulcet-apple-download-\(UUID().uuidString).db"
        let controller = DulcetCoreDownloadController(
            databaseName: databaseName,
            downloadRootURL: root,
            sessionConfiguration: .ephemeral
        )
        controller.configure(account: DulcetPlaybackAccount(
            providerInstanceID: providerInstanceID,
            normalizedServerURL: baseURL,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHTTP: true,
            credentialGeneration: 7
        ))
        controller.setAutomaticDownloadContactPermitted(true)
        return DownloadIntegrationContext(
            controller: controller,
            downloadRoot: root,
            baseURL: baseURL,
            databaseName: databaseName
        )
    }

    private func loadLiveTrack(baseURL: String, minimumDurationMilliseconds: Int64 = 0,
                               maximumDurationMilliseconds: Int64 = .max) async throws -> DulcetTrack {
        let client = AppleLibraryBrowseClient()
        let request = AppleLibraryBrowseRequest(
            providerInstanceId: providerInstanceID,
            normalizedBaseUrl: baseURL,
            username: fixtureUsername,
            password: fixturePassword,
            allowLocalHttp: true
        )
        // The album grid is read without a request per album, so a browse answers albums with
        // empty track lists and a declared count. A download seed is a TRACK, so this reads one
        // album's tracks through the same lazy path the album screen uses, taking the first album
        // that declares any. Every failure below still names what was actually seen: a bare
        // unwrap here would turn "the corpus has no downloadable format" and "the server stopped
        // answering" into the same nil.
        let albums = try await browseAlbumSeeds(client: client, request: request)
        var albumsRead = 0
        var tracksSeen = 0
        var albumsDeclaringTracks = 0
        var seed: LiveDownloadTrackSeed?
        for album in albums where album.trackCount > 0 {
            albumsDeclaringTracks += 1
            let read = try await readAlbumSeed(
                client: client,
                request: request,
                albumRawID: album.rawID,
                minimumDurationMilliseconds: minimumDurationMilliseconds,
                maximumDurationMilliseconds: maximumDurationMilliseconds
            )
            albumsRead += 1
            tracksSeen += read.trackCount
            if let source = read.seed {
                seed = source
                break
            }
        }
        let source = try XCTUnwrap(
            seed,
            "the disposable library must expose one downloadable track; "
                + "albums=\(albums.count), albums declaring tracks=\(albumsDeclaringTracks), "
                + "albums read=\(albumsRead), tracks seen=\(tracksSeen), "
                + "tracks carrying a source container=0"
        )
        let container = try XCTUnwrap(
            source.sourceContainer.flatMap(downloadContainer),
            "download seed has an unsupported source container: \(source.sourceContainer ?? "missing")"
        )
        return DulcetTrack(
            id: DulcetProviderItemID(
                providerInstanceID: source.providerInstanceID,
                rawID: source.rawID
            ),
            title: source.title,
            credits: [],
            albumTitle: source.albumTitle,
            discNumber: source.discNumber,
            trackNumber: source.trackNumber,
            duration: .milliseconds(source.durationMilliseconds),
            sourceContainer: container,
            mediaSourceID: source.mediaSourceID,
            artwork: DulcetArtwork(seed: "download-integration", palette: .indigoCoral)
        )
    }

    /// Kotlin DTOs are not `Sendable`, so every continuation below extracts plain values inside
    /// the callback rather than carrying a DTO across the boundary.
    private func browseAlbumSeeds(
        client: AppleLibraryBrowseClient,
        request: AppleLibraryBrowseRequest
    ) async throws -> [LiveDownloadAlbumSeed] {
        let (albums, failure): ([LiveDownloadAlbumSeed]?, String) =
            await withCheckedContinuation { continuation in
                _ = client.startBrowse(request: request) { outcome in
                    if let error = outcome.error {
                        continuation.resume(returning: (nil, "library browse failed: kind=\(error.kind)"))
                        return
                    }
                    guard let snapshot = outcome.snapshot else {
                        continuation.resume(
                            returning: (nil, "library browse returned neither snapshot nor error")
                        )
                        return
                    }
                    guard !snapshot.albums.isEmpty else {
                        continuation.resume(returning: (nil, "library empty: albums=0"))
                        return
                    }
                    continuation.resume(returning: (
                        snapshot.albums.map {
                            LiveDownloadAlbumSeed(rawID: $0.rawId, trackCount: Int($0.trackCount))
                        },
                        ""
                    ))
                }
            }
        return try XCTUnwrap(
            albums,
            "the disposable library must expose at least one album; \(failure)"
        )
    }

    private func readAlbumSeed(
        client: AppleLibraryBrowseClient,
        request: AppleLibraryBrowseRequest,
        albumRawID: String,
        minimumDurationMilliseconds: Int64 = 0,
        maximumDurationMilliseconds: Int64 = .max
    ) async throws -> (seed: LiveDownloadTrackSeed?, trackCount: Int) {
        let (result, failure): ((LiveDownloadTrackSeed?, Int)?, String) =
            await withCheckedContinuation { continuation in
                _ = client.startAlbumTracks(request: request, albumRawId: albumRawID) { outcome in
                    if let error = outcome.error {
                        continuation.resume(
                            returning: (nil, "album track read failed: kind=\(error.kind)")
                        )
                        return
                    }
                    guard let album = outcome.album else {
                        continuation.resume(
                            returning: (nil, "album track read returned neither album nor error")
                        )
                        return
                    }
                    let source = album.tracks.first {
                        $0.sourceContainer != nil && $0.durationMilliseconds >= minimumDurationMilliseconds
                            && $0.durationMilliseconds <= maximumDurationMilliseconds
                    }
                    continuation.resume(returning: ((
                        source.map {
                            LiveDownloadTrackSeed(
                                providerInstanceID: $0.providerInstanceId,
                                rawID: $0.rawId,
                                title: $0.title,
                                albumTitle: $0.albumTitle,
                                discNumber: $0.discNumber?.intValue,
                                trackNumber: $0.trackNumber?.intValue,
                                durationMilliseconds: $0.durationMilliseconds,
                                sourceContainer: $0.sourceContainer,
                                mediaSourceID: $0.mediaSourceId
                            )
                        },
                        album.tracks.count
                    ), ""))
                }
            }
        let unwrapped = try XCTUnwrap(
            result,
            "reading album \(albumRawID) must answer a track list; \(failure)"
        )
        return (unwrapped.0, unwrapped.1)
    }

    private func downloadContainer(coreName: String) -> DulcetAudioContainer? {
        switch coreName {
        case "Mp3": .mp3
        case "Mp4": .mp4
        case "Wav": .wav
        case "Flac": .flac
        case "Ogg": .ogg
        case "AdtsAac": .adtsAAC
        default: nil
        }
    }

    private func regularFiles(in root: URL) throws -> [URL] {
        guard let enumerator = FileManager.default.enumerator(
            at: root,
            includingPropertiesForKeys: [.isRegularFileKey],
            options: []
        ) else { return [] }
        return try enumerator.compactMap { element in
            guard let url = element as? URL,
                  try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
                return nil
            }
            return url
        }
    }

    private func load(
        resource: any DulcetPlaybackResourceLoading,
        range: DulcetPlaybackByteRange
    ) async -> DulcetPlaybackResourceLoadOutcome {
        // The caller owns an asynchronous load, just as the production AV resource loader does.
        // Its callbacks weakly reference the operation so dropping it means cancellation.
        var operation: (any DulcetPlaybackResourceLoadOperation)?
        let outcome: DulcetPlaybackResourceLoadOutcome = await withCheckedContinuation { continuation in
            operation = resource.load(DulcetPlaybackResourceLoadRequest(
                range: range,
                requiresAudioSignature: range.start == 0
            )) { outcome in
                continuation.resume(returning: outcome)
            }
        }
        withExtendedLifetime(operation) { }
        return outcome
    }

    private func waitUntil(
        timeout: Duration,
        failureMessage: @autoclosure () -> String,
        condition: @MainActor () -> Bool
    ) async throws {
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: timeout)
        while !condition() {
            if clock.now >= deadline {
                XCTFail(failureMessage())
                return
            }
            try await Task.sleep(for: .milliseconds(50))
        }
    }
}

private struct LiveDownloadAlbumSeed: Sendable {
    let rawID: String
    /// The count the server declares on the album list, which is what says an album is worth
    /// reading without reading it first.
    let trackCount: Int
}

private struct LiveDownloadTrackSeed: Sendable {
    let providerInstanceID: String
    let rawID: String
    let title: String
    let albumTitle: String?
    let discNumber: Int?
    let trackNumber: Int?
    let durationMilliseconds: Int64
    let sourceContainer: String?
    let mediaSourceID: String?
}

private enum DownloadIntegrationPrecondition: Error {
    case invalidEnvironment
}

@MainActor
private struct DownloadIntegrationContext {
    let controller: DulcetCoreDownloadController
    let downloadRoot: URL
    let baseURL: String
    let databaseName: String

    func tearDown() {
        controller.disconnect()
        try? FileManager.default.removeItem(at: downloadRoot)
    }
}

private struct DownloadRecoveryWireEntry {
    let endpoint: String
    let rawID: String?
    let answered: Bool
    let status: Int
}

@MainActor
private final class DownloadRecoveryCredentialStore: DulcetProviderInstanceCredentialStoring {
    let request: DulcetAccountConnectRequest
    let providerInstanceID: String?
    let credentialGeneration: Int64
    private let allowsNegotiatedSave: Bool

    init(request: DulcetAccountConnectRequest, providerInstanceID: String, credentialGeneration: Int64,
         allowsNegotiatedSave: Bool = false) {
        self.request = request
        self.providerInstanceID = providerInstanceID
        self.credentialGeneration = credentialGeneration
        self.allowsNegotiatedSave = allowsNegotiatedSave
    }

    func load() throws -> DulcetAccountConnectRequest? { request }
    func save(_ request: DulcetAccountConnectRequest) throws {
        if !allowsNegotiatedSave { XCTFail("saved launch unexpectedly saved credentials") }
    }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        if !allowsNegotiatedSave { XCTFail("saved launch unexpectedly saved an account") }
    }
    func delete() throws { XCTFail("saved launch unexpectedly deleted credentials") }
}

@MainActor
private final class DownloadRecoveryConnector: DulcetAccountConnecting {
    private(set) var requestCount = 0
    private var completion: (@MainActor (DulcetAccountConnectOutcome) -> Void)?

    func complete(_ outcome: DulcetAccountConnectOutcome) {
        let callback = completion
        completion = nil
        callback?(outcome)
    }

    func connect(
        _ request: DulcetAccountConnectRequest,
        completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void
    ) -> any DulcetAccountConnectOperation {
        requestCount += 1
        self.completion = completion
        return DownloadRecoveryConnectOperation()
    }
}

@MainActor
private final class DownloadRecoveryConnectOperation: DulcetAccountConnectOperation {
    func cancel() {}
}


@MainActor
private final class OfflineLibraryIntegrationListener: NSObject, AppleMyLibraryListener {
    private nonisolated let rawID: String
    private let handler: @MainActor () -> Void
    var membership = "notAdded"
    init(rawID: String, handler: @escaping @MainActor () -> Void) {
        self.rawID = rawID
        self.handler = handler
    }
    nonisolated func onMyLibraryPublication(publication: AppleMyLibraryPublication) {
        // The facade documents main-thread delivery. Extract a Sendable value before the
        // actor check, so the Kotlin publication never enters another Swift isolation region.
        let value = publication.membership(kind: "track", rawId: rawID)
        MainActor.assumeIsolated { membership = value; handler() }
    }
}

private final class OfflineEngineProgress: @unchecked Sendable {
    private let lock = NSLock()
    private var storedPosition: TimeInterval = 0
    private var storedFailure: String?
    var position: TimeInterval { lock.lock(); defer { lock.unlock() }; return storedPosition }
    var failure: String? { lock.lock(); defer { lock.unlock() }; return storedFailure }
    func record(_ event: DulcetPlaybackEvent) {
        lock.lock()
        defer { lock.unlock() }
        switch event {
        case let .playbackProgressBegan(_, _, mediaPosition), let .positionChanged(_, mediaPosition, _):
            storedPosition = max(storedPosition, mediaPosition)
        case let .failedBeforeStart(_, error), let .failedAfterPartial(_, _, error):
            storedFailure = String(describing: error)
        default: break
        }
    }
}

@MainActor
private final class BindingBoundaryDownloads: DulcetDownloadControlling {
    let base: DulcetCoreDownloadController
    var afterRetirement: (() -> Void)?
    init(_ base: DulcetCoreDownloadController) { self.base = base }
    var downloadsEnabled: Bool { base.downloadsEnabled }
    var downloadCountToRemove: Int? { base.downloadCountToRemove }
    func setMediaBindingWillChangeHandler(_ handler: @escaping @MainActor (DulcetPlaybackAccount) -> Void) {
        base.setMediaBindingWillChangeHandler { [weak self] upcoming in
            handler(upcoming)
            self?.afterRetirement?()
        }
    }
    func setMediaBindingWillBeReplacedHandler(_ handler: @escaping @MainActor () -> Void) {
        base.setMediaBindingWillBeReplacedHandler { [weak self] in
            handler()
            self?.afterRetirement?()
        }
    }
    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws {
        try base.replaceUnconfirmedAccount(previous: previous, confirmed: confirmed)
    }
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) { base.setStatusHandler(handler) }
    func configure(account: DulcetPlaybackAccount) { base.configure(account: account) }
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool {
        try base.adoptAuthenticatedAccount(previous: previous, confirmed: confirmed)
    }
    func isSameMediaBinding(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        base.isSameMediaBinding(first: first, second: second)
    }
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        base.hasSameMediaOrigin(first: first, second: second)
    }
    func setAutomaticDownloadContactPermitted(_ permitted: Bool) { base.setAutomaticDownloadContactPermitted(permitted) }
    func requestDownload(_ track: DulcetTrack) { base.requestDownload(track) }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { base.status(for: id) }
    /// Unread files: the store cannot name one yet.
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? { nil }
    func removeAccountData() async -> Bool {
        afterRetirement?()
        afterRetirement = nil
        return await base.removeAccountData()
    }
    func disconnect() { base.disconnect() }
    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void) { base.setStateRefreshHandler(handler) }
}

@MainActor
private func bindingExecute(_ engine: DulcetAVPlayerEngine, _ command: DulcetPlaybackCommand) async -> DulcetPlaybackCommandOutcome {
    await withCheckedContinuation { continuation in engine.execute(command) { continuation.resume(returning: $0) } }
}

private func bindingPCMWave(seconds: Int) -> Data {
    let sampleRate = 8_000
    let size = seconds * sampleRate * 2
    var data = Data()
    func text(_ value: String) { data.append(contentsOf: value.utf8) }
    func le<T: FixedWidthInteger>(_ value: T) { var value = value.littleEndian; withUnsafeBytes(of: &value) { data.append(contentsOf: $0) } }
    text("RIFF"); le(UInt32(36 + size)); text("WAVEfmt "); le(UInt32(16))
    le(UInt16(1)); le(UInt16(1)); le(UInt32(sampleRate)); le(UInt32(sampleRate * 2))
    le(UInt16(2)); le(UInt16(16)); text("data"); le(UInt32(size))
    data.append(Data(repeating: 0, count: size))
    return data
}

@MainActor
final class BindingSavedCredentials: DulcetProviderInstanceCredentialStoring {
    private(set) var providerInstanceID: String?
    private var request: DulcetAccountConnectRequest?
    init(provider: String, request: DulcetAccountConnectRequest) { providerInstanceID = provider; self.request = request }
    func load() throws -> DulcetAccountConnectRequest? { request }
    func save(_ request: DulcetAccountConnectRequest) throws { self.request = request }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        self.providerInstanceID = providerInstanceID
        self.request = request
    }
    func stageReplacement(_ request: DulcetAccountConnectRequest, id: String, serverIdentity: String,
                          replacing old: String) throws -> @MainActor (Bool) -> Void {
        { [self] committed in if committed { try? save(request, providerInstanceID: id) } }
    }
    func delete() throws { request = nil }
}

@MainActor
final class BindingSavedConnector: DulcetAccountConnecting {
    var requests: [DulcetAccountConnectRequest] = []
    private var completion: (@MainActor (DulcetAccountConnectOutcome) -> Void)?
    func connect(_ request: DulcetAccountConnectRequest,
                 completion: @escaping @MainActor (DulcetAccountConnectOutcome) -> Void) -> any DulcetAccountConnectOperation {
        requests.append(request); self.completion = completion
        return BindingSavedOperation()
    }
    func complete(_ outcome: DulcetAccountConnectOutcome) { completion?(outcome); completion = nil }
}

@MainActor
private final class BindingSavedOperation: DulcetAccountConnectOperation { func cancel() {} }


private final class BindingLibraryListener: NSObject, AppleLibraryWindowListener, @unchecked Sendable {
    @MainActor var titles: [String] = []
    func prepareWindowPublication(publication _: AppleLibraryWindowPublication) {}
    func onWindowPublication(publication: AppleLibraryWindowPublication) {
        let publishedTitles = publication.items.compactMap(\.title)
        MainActor.assumeIsolated { titles = publishedTitles }
    }
}

@MainActor
private final class BindingMultiCredentials: DulcetSavedServerCredentialStoring {
    private var records: [String: (DulcetAccountConnectRequest, String)] = [:]
    var providerInstanceID: String?
    private(set) var savedProviderInstanceIDs: [String] = []
    var serverIdentity: String { providerInstanceID.flatMap { records[$0]?.1 } ?? "" }
    func load() throws -> DulcetAccountConnectRequest? { providerInstanceID.flatMap { records[$0]?.0 } }
    func load(providerInstanceID: String) throws -> DulcetAccountConnectRequest {
        try XCTUnwrap(records[providerInstanceID]?.0)
    }
    func serverIdentity(providerInstanceID: String) throws -> String { records[providerInstanceID]?.1 ?? "" }
    func activate(providerInstanceID: String) throws { self.providerInstanceID = providerInstanceID }
    func save(_ request: DulcetAccountConnectRequest) throws {
        try save(request, providerInstanceID: providerInstanceID ?? "new", serverIdentity: serverIdentity)
    }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String) throws {
        try save(request, providerInstanceID: providerInstanceID, serverIdentity: serverIdentity)
    }
    func save(_ request: DulcetAccountConnectRequest, providerInstanceID: String, serverIdentity: String) throws {
        records[providerInstanceID] = (request, serverIdentity)
        if !savedProviderInstanceIDs.contains(providerInstanceID) { savedProviderInstanceIDs.append(providerInstanceID) }
        self.providerInstanceID = providerInstanceID
    }
    func delete() throws { if let providerInstanceID { try delete(providerInstanceID: providerInstanceID) } }
    func delete(providerInstanceID: String) throws {
        records[providerInstanceID] = nil
        savedProviderInstanceIDs.removeAll { $0 == providerInstanceID }
        if self.providerInstanceID == providerInstanceID { self.providerInstanceID = nil }
    }
}

private final class RejectionPlaybackEngine: DulcetCorePlaybackEngine, @unchecked Sendable {
    private let lock = NSLock()
    private var listener: DulcetPlaybackEventHandler?
    private var storedPlans: [DulcetPlaybackPlan] = []
    private var storedPreloads: [DulcetPlaybackPlan] = []
    var plans: [DulcetPlaybackPlan] { lock.withLock { storedPlans } }
    var preloads: [DulcetPlaybackPlan] { lock.withLock { storedPreloads } }
    func setEventListener(_ listener: DulcetPlaybackEventHandler?) { lock.withLock { self.listener = listener } }
    func emit(_ event: DulcetPlaybackEvent) { lock.withLock { listener }?(event) }
    func stopForAccountChange() {}
    func execute(_ command: DulcetPlaybackCommand, completion: @escaping DulcetPlaybackCommandCompletion) {
        lock.withLock {
            if case let .prepare(_, plan) = command { storedPlans.append(plan) }
            if case let .handOver(_, plan, _) = command { storedPlans.append(plan) }
            if case let .preloadNext(_, plan) = command { storedPreloads.append(plan) }
        }
        completion(.accepted(commandID: command.commandID))
    }
    func setRemoteCommandRouter(_ router: (any DulcetRemotePlaybackCommandRouting)?) {}
    func updateRemoteCommandCapabilities(_ capabilities: DulcetRemoteCommandCapabilities,
        for sessionID: DulcetPlaybackSessionID) {}
}

final class ProductionPathLoopbackServer: @unchecked Sendable {
    enum MediaEnding: CaseIterable { case complete, chunkBoundary, midChunk }
    enum MediaRedirect { case destination(URL), loop }
    private let redirectAfterFirstStream: MediaRedirect?
    private let mediaEnding: MediaEnding?
    private let audio: Data
    private let answersIdentity: Bool
    private let autoplay: Bool
    private var heldAutoplaySeed: (@Sendable () -> Void)?
    var hasHeldAutoplaySeed: Bool { lock.withLock { heldAutoplaySeed != nil } }
    func releaseAutoplaySeed() {
        let reply = lock.withLock { let reply = heldAutoplaySeed; heldAutoplaySeed = nil; return reply }
        reply?()
    }
    private let listener: NWListener
    private let queue = DispatchQueue(label: "com.legitimateapps.dulcet.tests.production-http")
    private let lock = NSLock()
    private var rangeStorage: [String?] = []
    private var queryStorage: [String] = []
    private var fixtureOriginStorage: [String?] = []
    private var pathStorage: [String] = []
    private var holdingStreams: Bool
    private let holdAfterFirstStream: Bool
    private var closedHeldStreamCount = 0
    var closedHeldStreams: Int { lock.withLock { closedHeldStreamCount } }
    private var heldResponses: [@Sendable () -> Void] = []
    private var holdingIdentity = false
    private var heldIdentityResponses: [@Sendable () -> Void] = []
    var hasHeldIdentityAnswer: Bool { lock.withLock { !heldIdentityResponses.isEmpty } }
    private var offlineStorage = false
    func setOffline(_ offline: Bool) { lock.withLock { offlineStorage = offline } }
    /// Answers getOpenSubsonicExtensions with `dulcetAtmos` v1 (spec §29.4) and `transcodeOffset` v1.
    var advertisesAtmos = false
    var mp3RangeVersion = 1

    private var answersToBreakOff: Int?
    private var answersToRefuse = 0
    /// The next songs' answers break off half way, and those after them refuse the sign-in. Every song's answer then names an
    /// ETag, as Dulcet Server's do.
    func breakOff(answers: Int, thenRefuse refused: Int = 0) { lock.withLock { answersToBreakOff = answers; answersToRefuse = refused } }

    func holdIdentityAnswers() { lock.withLock { holdingIdentity = true } }
    func releaseIdentityAnswers() {
        let answers = lock.withLock {
            holdingIdentity = false
            let answers = heldIdentityResponses; heldIdentityResponses = []; return answers
        }
        answers.forEach { $0() }
    }

    var requestQueries: [String] { lock.withLock { queryStorage } }
    var fixtureOriginHeaders: [String?] { lock.withLock { fixtureOriginStorage } }
    var requestPaths: [String] { lock.withLock { pathStorage } }

    func releaseStreams() {
        let responses = lock.withLock {
            holdingStreams = false
            let pending = heldResponses
            heldResponses = []
            return pending
        }
        responses.forEach { $0() }
    }

    var baseURL: URL {
        URL(string: "http://127.0.0.1:\(listener.port!.rawValue)")!
    }

    var rangeHeaders: [String?] {
        lock.lock()
        defer { lock.unlock() }
        return rangeStorage
    }

    init(audio: Data, answersIdentity: Bool = false, holdStreams: Bool = false, autoplay: Bool = false,
         mediaEnding: MediaEnding? = nil, holdAfterFirstStream: Bool = false,
         redirectAfterFirstStream: MediaRedirect? = nil) throws {
        self.redirectAfterFirstStream = redirectAfterFirstStream
        self.holdAfterFirstStream = holdAfterFirstStream
        self.mediaEnding = mediaEnding
        self.audio = audio
        self.answersIdentity = answersIdentity
        self.autoplay = autoplay
        holdingStreams = holdStreams
        listener = try NWListener(using: .tcp, on: .any)
        let startup = ProductionPathLoopbackStartup()
        listener.stateUpdateHandler = { state in
            switch state {
            case .ready:
                startup.complete()
            case let .failed(error):
                startup.complete(error: error)
            default:
                break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        listener.start(queue: queue)
        guard startup.wait(timeout: 5) else {
            listener.cancel()
            throw ProductionPathLoopbackError.startupTimedOut
        }
        if let startupError = startup.error {
            listener.cancel()
            throw startupError
        }
        guard listener.port != nil else {
            listener.cancel()
            throw ProductionPathLoopbackError.missingPort
        }
    }

    func stop() {
        releaseStreams()
        releaseIdentityAnswers()
        listener.cancel()
    }

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        receive(from: connection, accumulated: Data())
    }

    private func receive(from connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) {
            [weak self, weak connection] data, _, isComplete, error in
            guard let self, let connection else { return }
            var requestData = accumulated
            if let data { requestData.append(data) }
            if requestData.range(of: Data("\r\n\r\n".utf8)) != nil {
                respond(to: connection, requestData: requestData)
            } else if error != nil || isComplete {
                connection.cancel()
            } else {
                receive(from: connection, accumulated: requestData)
            }
        }
    }

    private func respond(to connection: NWConnection, requestData: Data) {
        let request = String(decoding: requestData, as: UTF8.self)
        let path = request.split(separator: " ").dropFirst().first?
            .split(separator: "?").first.map(String.init) ?? ""
        let isOffline = lock.withLock {
            pathStorage.append(path)
            return offlineStorage
        }
        if isOffline {
            connection.cancel()
            return
        }
        if advertisesAtmos, path.contains("getOpenSubsonicExtensions") {
            let body = Data(#"{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonic":true,"openSubsonicExtensions":[{"name":"dulcetAtmos","versions":[1]},{"name":"dulcetMp3Ranges","versions":[\#(mp3RangeVersion)]},{"name":"transcodeOffset","versions":[1]}]}}"#.utf8)
            var response = Data("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
            response.append(body)
            let responseBytes = response
            connection.send(content: responseBytes, completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let rangeHeader = request
            .split(separator: "\r\n")
            .first { $0.lowercased().hasPrefix("range:") }
            .map { String($0.dropFirst("range:".count)).trimmingCharacters(in: .whitespaces) }
        if answersIdentity, request.split(separator: " ").dropFirst().first?.contains("/ping") == true {
            let body = Data(#"{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"test"}}"#.utf8)
            var response = Data("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
            response.append(body)
            let responseBytes = response
            let send: @Sendable () -> Void = {
                connection.send(content: responseBytes, completion: .contentProcessed { _ in connection.cancel() })
            }
            let held = lock.withLock {
                if holdingIdentity { heldIdentityResponses.append(send); return true }
                return false
            }
            if !held { send() }
            return
        }
        if autoplay {
            let endpoint = path.split(separator: "/").last.map(String.init) ?? ""
            let payload: String
            switch endpoint {
            case "getSong.view": payload =  #""song":{"id":"seed","title":"Seed","artistId":"artist","artist":"Artist","genre":"Jazz"}"#
            case "getSimilarSongs2.view": payload =  #""similarSongs2":{"song":[]}"#
            case "getSimilarSongs.view": payload =  #""similarSongs":{"song":[]}"#
            case "getTopSongs.view": payload =  #""topSongs":{"song":[]}"#
            default:
                payload = request.contains("genre=") ?  #""randomSongs":{"song":[]}"#
                    :  #""randomSongs":{"song":[{"id":"candidate","title":"Candidate","album":"A","albumId":"album","duration":200}]}"#
            }
            let body = Data((#"{"subsonic-response":{"status":"ok","version":"1.16.1","# + payload + "}}").utf8)
            let reply: @Sendable () -> Void = {
                var response = Data("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
                response.append(body)
                connection.send(content: response, completion: .contentProcessed { _ in connection.cancel() })
            }
            if endpoint == "getSong.view" { lock.withLock { heldAutoplaySeed = reply } } else { reply() }
            return
        }
        lock.lock()
        rangeStorage.append(rangeHeader)
        queryStorage.append(request.split(separator: " ").dropFirst().first.map(String.init) ?? "")
        fixtureOriginStorage.append(request.components(separatedBy: "\r\n")
            .first { $0.lowercased().hasPrefix("x-dulcet-playback-origin:") }
            .map { String($0.dropFirst("x-dulcet-playback-origin:".count)).trimmingCharacters(in: .whitespaces) })
        lock.unlock()

        if let redirectAfterFirstStream, lock.withLock({ queryStorage.count > 1 }) {
            let destination: URL
            switch redirectAfterFirstStream {
            case let .destination(url): destination = url
            case .loop: destination = baseURL.appendingPathComponent("rest/download.view")
            }
            let response = Data("HTTP/1.1 302 Found\r\nLocation: \(destination.absoluteString)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8)
            connection.send(content: response, completion: .contentProcessed { _ in connection.cancel() })
            return
        }

        if let mediaEnding {
            var response = Data("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".utf8)
            response.append(Data("\(String(audio.count, radix: 16))\r\n".utf8))
            response.append(mediaEnding == .midChunk ? audio.prefix(audio.count / 2) : audio)
            if mediaEnding != .midChunk { response.append(Data("\r\n".utf8)) }
            if mediaEnding == .complete { response.append(Data("0\r\n\r\n".utf8)) }
            let responseBytes = response
            let send: @Sendable () -> Void = {
                connection.send(content: responseBytes, contentContext: .finalMessage, isComplete: true,
                    completion: .contentProcessed { _ in connection.cancel() })
            }
            let held = lock.withLock {
                if holdingStreams || (holdAfterFirstStream && queryStorage.count > 1) {
                    heldResponses.append(send); return true
                }
                return false
            }
            if held {
                connection.receive(minimumIncompleteLength: 1, maximumLength: 1) { [weak self] _, _, eof, error in
                    if eof || error != nil { self?.lock.withLock { self?.closedHeldStreamCount += 1 } }
                }
            } else { send() }
            return
        }
        let bounds = requestedBounds(from: rangeHeader)
        let body = audio.subdata(in: bounds.start..<(bounds.endInclusive + 1))
        let (left, refuses) = lock.withLock {
            let left = answersToBreakOff
            answersToBreakOff = left.map { max(0, $0 - 1) }
            guard left == 0, answersToRefuse > 0 else { return (left, false) }
            answersToRefuse -= 1
            return (left, true)
        }
        if refuses {
            connection.send(content: Data("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8),
                completion: .contentProcessed { _ in connection.cancel() })
            return
        }
        let status = rangeHeader == nil ? "200 OK" : "206 Partial Content"
        var headers = [
            "HTTP/1.1 \(status)",
            "Content-Type: audio/mpeg",
            "Content-Length: \(body.count)",
            "Accept-Ranges: bytes",
            "Connection: close",
        ]
        if left != nil { headers.append("ETag: \"song\"") }
        if rangeHeader != nil {
            headers.append(
                "Content-Range: bytes \(bounds.start)-\(bounds.endInclusive)/\(audio.count)"
            )
        }
        var response = Data((headers.joined(separator: "\r\n") + "\r\n\r\n").utf8)
        response.append(left ?? 0 > 0 ? body.prefix(body.count / 2) : body)
        let responseBytes = response
        let send: @Sendable () -> Void = {
            connection.send(content: responseBytes, completion: .contentProcessed { _ in connection.cancel() })
        }
        let held = lock.withLock {
            if holdingStreams { heldResponses.append(send); return true }
            return false
        }
        if !held { send() }
    }

    private func requestedBounds(from rangeHeader: String?) -> (start: Int, endInclusive: Int) {
        guard let rangeHeader,
              rangeHeader.lowercased().hasPrefix("bytes="),
              let separator = rangeHeader.firstIndex(of: "-") else {
            return (0, audio.count - 1)
        }
        let startText = rangeHeader[rangeHeader.index(rangeHeader.startIndex, offsetBy: 6)..<separator]
        let endText = rangeHeader[rangeHeader.index(after: separator)...]
        let start = min(Int(startText) ?? 0, audio.count - 1)
        let requestedEnd = Int(endText) ?? (audio.count - 1)
        return (start, min(max(start, requestedEnd), audio.count - 1))
    }
}

private final class ProductionPathLoopbackStartup: @unchecked Sendable {
    private let lock = NSLock()
    private let semaphore = DispatchSemaphore(value: 0)
    private var completed = false
    private var errorStorage: Error?

    var error: Error? {
        lock.lock()
        defer { lock.unlock() }
        return errorStorage
    }

    func complete(error: Error? = nil) {
        lock.lock()
        guard !completed else {
            lock.unlock()
            return
        }
        completed = true
        errorStorage = error
        lock.unlock()
        semaphore.signal()
    }

    func wait(timeout: TimeInterval) -> Bool {
        semaphore.wait(timeout: .now() + timeout) == .success
    }
}

enum ProductionPathLoopbackError: Error {
    case lifecycleTimedOut
    case missingFixture
    case missingPort
    case resolveFailed
    case startupTimedOut
}

private final class NativeFramingTaskHolder: @unchecked Sendable {
    var task: URLSessionDownloadTask?
}

/// The real download store, except that it has not read which files are on this device:
/// it says so, and holds what waits for it.
@MainActor
private final class UnsettledDownloadStore: DulcetDownloadControlling {
    var base: DulcetCoreDownloadController!
    var waiters: [@MainActor () -> Void] = []
    var downloadsEnabled: Bool { base.downloadsEnabled }
    var downloadCountToRemove: Int? { base.downloadCountToRemove }
    func setStatusHandler(_ handler: @escaping @MainActor (DulcetProviderItemID, DulcetDownloadState) -> Void) {
        base.setStatusHandler(handler)
    }
    func setMediaBindingWillChangeHandler(_ handler: @escaping @MainActor (DulcetPlaybackAccount) -> Void) {
        base.setMediaBindingWillChangeHandler(handler)
    }
    func setMediaBindingWillBeReplacedHandler(_ handler: @escaping @MainActor () -> Void) {
        base.setMediaBindingWillBeReplacedHandler(handler)
    }
    func configure(account: DulcetPlaybackAccount) { base.configure(account: account) }
    func rejectServerIdentity() { base.rejectServerIdentity() }
    func adoptAuthenticatedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws -> Bool {
        try base.adoptAuthenticatedAccount(previous: previous, confirmed: confirmed)
    }
    func replaceUnconfirmedAccount(previous: DulcetPlaybackAccount, confirmed: DulcetPlaybackAccount) throws {
        try base.replaceUnconfirmedAccount(previous: previous, confirmed: confirmed)
    }
    func isSameMediaBinding(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        base.isSameMediaBinding(first: first, second: second)
    }
    func hasSameMediaOrigin(first: DulcetPlaybackAccount, second: DulcetPlaybackAccount) -> Bool {
        base.hasSameMediaOrigin(first: first, second: second)
    }
    func setAutomaticDownloadContactPermitted(_ permitted: Bool) { base.setAutomaticDownloadContactPermitted(permitted) }
    func requestDownload(_ track: DulcetTrack) { base.requestDownload(track) }
    func status(for id: DulcetProviderItemID) -> DulcetDownloadState { base.status(for: id) }
    func offlinePlaybackAsset(for track: DulcetTrack) -> DulcetOfflinePlaybackAsset? { base.offlinePlaybackAsset(for: track) }
    var localMediaIsSettling: Bool { true }
    func whenLocalMediaSettles(_ body: @escaping @MainActor () -> Void) { waiters.append(body) }
    /// Settles as a failed reconcile does: the waiters run, the files remain unread.
    func releaseWithoutReading() { let pending = waiters; pending.forEach { $0() } }
    func removeAccountData() async -> Bool { await base.removeAccountData() }
    func disconnect() { base.disconnect() }
    func setServerIdentityChangedHandler(_ handler: @escaping @MainActor () -> Void) { base.setServerIdentityChangedHandler(handler) }
    func setStateRefreshHandler(_ handler: @escaping @MainActor () -> Void) { base.setStateRefreshHandler(handler) }
}
