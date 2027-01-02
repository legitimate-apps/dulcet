package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * A Dulcet Server's `dulcetLibrary` in process (wire contract
 * `docs/dulcet-server/dulcet-library-extension.md`), over [SessionTestServer]'s catalog: detection,
 * `getDulcetLibrary` paging with `since`, add and remove (error 70 for an unknown id, all or
 * nothing), the `changed` clock, and the `dulcetInLibrary` flag on every catalog object it answers.
 */
internal class DulcetLibraryTestServer(val inner: SessionTestServer = SessionTestServer(FakeReaderServer(albumCount = 12))) :
    LibraryEndpointTransport {
    var advertise = true
    var advertisedVersions: List<Int> = listOf(1, 2)
    var shows: String = "added"

    /** The `server` object as the server writes it, or null for one that has none. */
    var serverTotals: String? = null
    var atmosSongId: String? = null

    /** `getArtists` names a picture for every artist; song and album credits never do. */
    var artistPictures = false

    /** False: a server whose lists and pages leave the flag out for what is in the library. */
    var flagsLists = true

    /** Overrides extension discovery only, leaving the supported library and writes intact. */
    var detectionResponse: LibraryEndpointResponse? = null

    data class Member(val kind: String, val id: String, val addedAt: Long)

    val members = mutableListOf<Member>()
    var clock: String? = null
    private var now = 1_790_000_000_000L
    private var clockMillis = 0L

    /** Called before a `getDulcetLibrary` page with offset > 0 is answered: a write mid-read. */
    var beforeLaterPage: () -> Unit = {}

    val requests = mutableListOf<SessionTestServer.Request>()

    fun count(endpoint: String) = requests.count { it.endpoint == endpoint }

    private val base get() = inner.base

    fun trackIds(): List<String> = base.albums.flatMap { it.songs }

    private fun known(kind: String, id: String): Boolean = when (kind) {
        "song" -> id in trackIds()
        "album" -> base.albums.any { it.id == id }
        else -> base.artists.any { it.first == id }
    }

    /** A write on the server, as another device or the web would make it. */
    fun serverAdd(kind: String, id: String) {
        if (members.none { it.kind == kind && it.id == id }) members += Member(kind, id, tick())
        bump()
    }

    fun serverRemove(kind: String, id: String) {
        members.removeAll { it.kind == kind && it.id == id }
        bump()
    }

    /** Another device changing the user's `shows` setting on the server. */
    fun serverSetShows(value: String, moveClock: Boolean = true) {
        val changed = shows != value
        shows = value
        if (changed && moveClock) {
            now += 120_000
            bump()
        }
    }

    private fun tick(): Long {
        now += 1_000
        return now
    }

    private fun bump() {
        clockMillis = maxOf(clockMillis + 1, now)
        clock = isoMillis(clockMillis)
    }

    override suspend fun request(endpoint: String, parameters: Map<String, String>): LibraryEndpointResponse {
        requests += SessionTestServer.Request(endpoint, parameters)
        return when (endpoint) {
            "getArtists" -> inner.request(endpoint, parameters).let { answer ->
                if (!artistPictures) return answer
                answer.copy(body = answer.body.replace(Regex("\"id\":\"([^\"]+)\"")) { "${it.value},\"coverArt\":\"ar-${it.groupValues[1]}\"" })
            }
            "getOpenSubsonicExtensions" -> when {
                detectionResponse != null -> detectionResponse!!
                else -> envelope(
                    """"openSubsonicExtensions":[{"name":"songLyrics","versions":[1]}""" +
                        (if (advertise) """,{"name":"dulcetLibrary","versions":[${advertisedVersions.joinToString(",")}]}""" else "") + "]",
                )
            }
            "getDulcetLibrary" -> {
                inner.log += SessionTestServer.Request(endpoint, parameters)
                if (!advertise) return envelope(""""error":{"code":0,"message":"unknown endpoint"}""")
                if ((parameters["offset"]?.toInt() ?: 0) > 0) beforeLaterPage()
                library(parameters)
            }
            "setDulcetLibraryShows" -> {
                inner.log += SessionTestServer.Request(endpoint, parameters)
                if (!advertise || 2 !in advertisedVersions) return envelope(""""error":{"code":0,"message":"unknown endpoint"}""")
                inner.failWithCode[endpoint]?.let { return envelope(""""error":{"code":$it,"message":"refused"}""") }
                inner.failWithError[endpoint]?.let { throw LibraryRequestFailure(it) }
                val value = parameters["shows"]?.takeIf(String::isNotEmpty)
                    ?: return envelope(""""error":{"code":10,"message":"missing shows"}""")
                if (value !in setOf("added", "everything")) {
                    return envelope(""""error":{"code":0,"message":"invalid shows"}""")
                }
                if (shows != value) {
                    shows = value
                    bump()
                }
                envelope(null)
            }
            "addToDulcetLibrary", "removeFromDulcetLibrary" -> {
                inner.log += SessionTestServer.Request(endpoint, parameters)
                inner.failWithCode[endpoint]?.let { return envelope(""""error":{"code":$it,"message":"refused"}""") }
                inner.failWithError[endpoint]?.let { throw LibraryRequestFailure(it) }
                val targets = listOfNotNull(
                    parameters["id"]?.let { "song" to it },
                    parameters["albumId"]?.let { "album" to it },
                    parameters["artistId"]?.let { "artist" to it },
                )
                if (targets.isEmpty()) return envelope(""""error":{"code":10,"message":"missing id"}""")
                if (endpoint == "addToDulcetLibrary") {
                    if (targets.any { (kind, id) -> !known(kind, id) }) return envelope(""""error":{"code":70,"message":"not found"}""")
                    targets.forEach { (kind, id) -> if (members.none { it.kind == kind && it.id == id }) members += Member(kind, id, tick()) }
                } else {
                    val albumSongs = 3 in advertisedVersions && parameters["albumSongs"] == "true"
                    targets.forEach { (kind, id) ->
                        val songs = if (kind == "song") base.albums.firstOrNull { id in it.songs }?.let { it.id to it.songs } else null
                        val album = songs?.let { (album, _) -> members.firstOrNull { it.kind == "album" && it.id == album } }
                        if (albumSongs && album != null) {
                            songs.second.filter { song -> song != id && members.none { it.id == song } }.forEach { members += Member("song", it, album.addedAt) }
                            members -= album
                        }
                        if (albumSongs && kind == "album") base.albums.firstOrNull { it.id == id }?.songs?.forEach { song -> members.removeAll { it.id == song } }
                        members.removeAll { it.kind == kind && it.id == id }
                    }
                }
                bump()
                envelope(null)
            }
            else -> flag(inner.request(endpoint, parameters))
        }
    }

    private fun library(p: Map<String, String>): LibraryEndpointResponse {
        val size = p["size"]?.toInt() ?: 500
        val offset = p["offset"]?.toInt() ?: 0
        val since = p["since"]?.toLong()
        val albumSongs = 3 in advertisedVersions && p["albumSongs"] == "true"
        val inherited = if (!albumSongs) emptyList() else members.filter { it.kind == "album" }.flatMap { album ->
            base.albums.firstOrNull { it.id == album.id }?.songs.orEmpty().filter { song -> members.none { it.id == song } }.map { Member("song", it, album.addedAt) }
        }
        val members = (if (albumSongs) trackIds().toSet().let { known -> members.filter { it.kind != "song" || it.id in known } } else members) + inherited
        fun dated(member: Member) = if (albumSongs) ""","dulcetAdded":"${isoMillis(member.addedAt)}"""" else ""
        fun of(kind: String) = members.filter { it.kind == kind && (since == null || it.addedAt > since) }
            .sortedWith(compareByDescending<Member> { it.addedAt }.thenBy { it.id })
            .drop(offset).take(size)
        val artists = of("artist").joinToString(",") { m ->
            val name = base.artists.first { it.first == m.id }.second
            """{"id":"${m.id}","name":"$name","albumCount":1,"dulcetInLibrary":true${dated(m)}}"""
        }
        val albums = of("album").joinToString(",") { m ->
            val album = base.albums.first { it.id == m.id }
            """{"id":"${album.id}","name":"${album.name}","artist":"Artist One","artistId":"artist-1","songCount":${album.songs.size},"dulcetInLibrary":true${dated(m)}}"""
        }
        val songs = of("song").joinToString(",") { m ->
            val album = base.albums.first { m.id in it.songs }
            val mix = if (m.id == atmosSongId) ""","atmos":true""" else ""
            """{"id":"${m.id}","title":"Song ${m.id}","album":"${album.name}","albumId":"${album.id}","artist":"Artist One","artistId":"artist-1","duration":60,"suffix":"flac","${if (m in inherited) "dulcetInLibraryByAlbum" else "dulcetInLibrary"}":true$mix${dated(m)}}"""
        }
        val counts = listOf("artist", "album", "song").map { kind -> members.count { it.kind == kind } }
        val showsField = (if (2 in advertisedVersions) ""","shows":"$shows"""" else "") + serverTotals?.let { ""","server":$it""" }.orEmpty()
        return envelope(
            """"dulcetLibrary":{"artistCount":${counts[0]},"albumCount":${counts[1]},"songCount":${counts[2]}$showsField""" +
                (if (albumSongs) ""","songSet":"${librarySongSet(members.filter { it.kind == "song" }.map { it.id })}"""" else "") +
                (clock?.let { ""","changed":"$it"""" } ?: "") +
                ""","artist":[$artists],"album":[$albums],"song":[$songs]}""",
        )
    }

    private fun flag(response: LibraryEndpointResponse): LibraryEndpointResponse {
        if (!advertise || !flagsLists) return response
        val root = LIBRARY_JSON.parseToJsonElement(response.body)
        return response.copy(body = walk(root).toString())
    }

    private fun walk(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> JsonArray(element.map(::walk))
        is JsonObject -> {
            val id = (element["id"] as? JsonPrimitive)?.content
            val fields = element.mapValues { walk(it.value) }.toMutableMap()
            if (id != null && (element.containsKey("name") || element.containsKey("title")) && members.any { it.id == id }) {
                fields["dulcetInLibrary"] = JsonPrimitive(true)
            }
            JsonObject(fields)
        }
        else -> element
    }

    fun envelope(body: String?): LibraryEndpointResponse = LibraryEndpointResponse(
        statusCode = 200,
        body = """{"subsonic-response":{"status":"${if (body?.startsWith("\"error\"") == true) "failed" else "ok"}","version":"1.16.1","openSubsonic":true${body?.let { ",$it" } ?: ""}}}""",
        redactedUrl = "http://fixture.invalid/rest",
    )

    companion object {
        fun isoMillis(millis: Long): String {
            val days = millis.floorDiv(86_400_000L)
            val rest = millis - days * 86_400_000L
            // Civil from days (Howard Hinnant).
            val z = days + 719468
            val era = (if (z >= 0) z else z - 146096) / 146097
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = doy - (153 * mp + 2) / 5 + 1
            val m = if (mp < 10) mp + 3 else mp - 9
            val y = yoe + era * 400 + (if (m <= 2) 1 else 0)
            fun two(v: Long) = v.toString().padStart(2, '0')
            val h = rest / 3_600_000
            val mi = rest / 60_000 % 60
            val s = rest / 1_000 % 60
            val ms = (rest % 1_000).toString().padStart(3, '0')
            return "$y-${two(m)}-${two(d)}T${two(h)}:${two(mi)}:${two(s)}.${ms}Z"
        }
    }
}

class MyLibraryTest {
    @Test fun myLibraryRestoresAtmosForMemberSongs() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val id = server.trackIds().first()
        server.serverAdd("song", id)
        server.atmosSongId = id
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val song = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).songs.single()
        assertEquals(id, song.record.rawId)
        assertTrue(song.record.atmos)
    }

    private val album3 = LibraryEntityRef(LibraryEntityKind.Album, albumId(3))
    private val album5 = LibraryEntityRef(LibraryEntityKind.Album, albumId(5))
    private val track7 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(7)}-track-0")

    private fun session(
        env: SessionEnv,
        server: DulcetLibraryTestServer,
        config: MyLibraryConfig = MyLibraryConfig(),
        binding: CacheBinding = SessionEnv.BINDING,
        downloads: DownloadedTrackSource = DownloadedTrackSource.None,
        monotonic: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ): LibraryReaderSession = LibraryReaderSession(
        database = env.database.database,
        cache = env.store.bind(binding),
        transport = server,
        scope = env.scope,
        config = LibraryReaderConfig(lookAheadMaxPerViewport = 0, monotonic = monotonic),
        downloads = downloads,
        formPost = false,
        foreground = false,
        myLibraryConfig = config,
    )

    private suspend fun TestScope.online(session: LibraryReaderSession): LibraryReaderSession {
        session.reader.connect()
        advanceUntilIdle()
        return session
    }

    private fun MyLibrarySnapshot.albumIds() = albums.map { it.record.rawId }

    // ---- When the lists are built --------------------------------------------------------------------

    @Test
    fun quickTriggersAreOneRebuildNoneIsLostAndARemovalShowsAtOnce() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", album3.rawId)
        server.serverAdd("album", album5.rawId)
        val library = online(session(env, server, monotonic = testScheduler.timeSource)).myLibrary
        library.refresh()
        advanceUntilIdle()
        val shown = mutableListOf<List<String>>()
        library.addChangeListener { shown += library.snapshot(MyLibrarySort.Alphabetical).albumIds() }
        library.snapshot(MyLibrarySort.Alphabetical)

        repeat(5) { library.changedSoon() }
        assertEquals(0, shown.size, "the lists were built this moment")
        advanceUntilIdle()
        assertEquals(1, shown.size, "five triggers are one rebuild, and it comes")
        assertTrue(album5.rawId in shown.single())

        library.changedSoon()
        library.remove(album3)
        library.remove(album5)
        runCurrent()
        assertEquals(listOf(emptyList()), shown.drop(1), "a removal waits for nothing, and two together show as one")
        val removed = shown.size
        library.refresh()
        library.changedSoon()
        advanceUntilIdle()
        assertTrue(shown.size > removed)
        assertTrue(shown.drop(removed).none { album5.rawId in it }, "no older list comes back")
    }

    // ---- Detection --------------------------------------------------------------------------------

    @Test
    fun capabilitySetReportsTheVersionOnlyWhenAdvertised() {
        val v1 = CapabilitySet(extensions = mapOf("dulcetLibrary" to setOf(1)), permissions = UserPermissions(download = true, playlist = true, share = false, jukebox = false, admin = false), legacySubsonic = false)
        val v2 = CapabilitySet(extensions = mapOf("dulcetLibrary" to setOf(1, 2)), permissions = UserPermissions(download = true, playlist = true, share = false, jukebox = false, admin = false), legacySubsonic = false)
        val newer = CapabilitySet(extensions = mapOf("dulcetLibrary" to setOf(99)), permissions = UserPermissions(download = true, playlist = true, share = false, jukebox = false, admin = false), legacySubsonic = false)
        val off = CapabilitySet(extensions = mapOf("songLyrics" to setOf(1)), permissions = UserPermissions(download = true, playlist = true, share = false, jukebox = false, admin = false), legacySubsonic = false)
        assertEquals(1, v1.dulcetLibraryVersion())
        assertEquals(2, v2.dulcetLibraryVersion())
        assertNull(newer.dulcetLibraryVersion(), "a version this client does not implement is not offered")
        assertNull(off.dulcetLibraryVersion())
        assertTrue(v1.supportsMyLibrary())
        assertTrue(v2.supportsMyLibrary())
    }

    @Test
    fun aServerWithoutTheExtensionOffersNoLibraryAndIsNeverPaged() = sessionTest { env ->
        val server = DulcetLibraryTestServer().apply { advertise = false }
        val session = online(session(env, server))
        assertEquals(MyLibraryRefreshOutcome.Unavailable, session.myLibrary.refresh())
        assertEquals(MyLibraryAvailability.Unavailable, session.myLibrary.availability())
        assertEquals(0, server.count("getDulcetLibrary"))
        assertEquals(MyLibraryMembership.Unknown, session.myLibrary.membership(album3))
    }

    @Test
    fun anUnavailableExtensionEndpointIsRememberedWithoutFurtherRequests() {
        for (status in listOf(200, 404, 501)) sessionTest { env ->
            val server = DulcetLibraryTestServer().apply {
                detectionResponse = if (status == 200) envelope(""""error":{"code":70,"message":"not found"}""")
                    else LibraryEndpointResponse(status, "endpoint unavailable", "http://fixture.invalid/rest")
            }
            val session = online(session(env, server))
            session.myLibrary.add(album3)
            advanceUntilIdle()
            val outcomes = mutableListOf<MutationOutcome>()
            session.favourites.addOutcomeListener { outcomes += it }
            assertEquals(MyLibraryRefreshOutcome.Unavailable, session.myLibrary.refresh(), "HTTP $status")
            advanceUntilIdle()
            assertEquals(MyLibraryAvailability.Unavailable, session.myLibrary.availability())
            assertEquals(0L, session.favourites.pendingCount(), "a definitive absence resolves queued changes")
            assertEquals(DomainError.CapabilityUnsupported(CapabilityFeature.MyLibrary), assertIs<MutationOutcome.NotSaved>(outcomes.single()).error)
            val requests = server.requests.size
            session.myLibrary.refresh()
            assertEquals(requests, server.requests.size, "remembered absence sends nothing on refresh")
            session.reader.reconnect()
            advanceUntilIdle()
            assertEquals(1, server.count("getOpenSubsonicExtensions"))
            assertEquals(0, server.count("getDulcetLibrary"))
            assertEquals(0, server.count("addToDulcetLibrary"))
        }
    }

    @Test
    fun authAndPermissionDetectionErrorsKeepTheQueuedAddUntilDetectionSucceeds() {
        for (code in listOf(40, 41, 42, 43, 44, 50)) detectionErrorKeepsQueuedAdd(code)
    }

    @Test
    fun genericAndUnknownDetectionErrorsKeepTheQueuedAddUntilDetectionSucceeds() {
        for (code in listOf(0, 999, 10, 20, 30, 60)) detectionErrorKeepsQueuedAdd(code)
    }

    private fun detectionErrorKeepsQueuedAdd(code: Int) = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val error = AccountConnectionContract.mapSubsonicError(code, "", "")
        assertDetectionFailureKeepsQueuedAdd(env, server, server.envelope(""""error":{"code":$code,"message":"refused"}"""), error)
    }

    @Test
    fun httpDetectionFailuresKeepTheQueuedAddUntilDetectionSucceeds() {
        for (status in listOf(401, 403, 407, 500, 503)) sessionTest { env ->
            val error = if (status == 401) DomainError.Auth.InvalidCredentials else DomainError.Server.HttpStatus(status)
            assertDetectionFailureKeepsQueuedAdd(env, DulcetLibraryTestServer(), LibraryEndpointResponse(status, "refused", "http://fixture.invalid/rest"), error)
        }
    }

    @Test
    fun anErrorEnvelopeAtANotFoundStatusDoesNotEstablishEndpointAbsence() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        assertDetectionFailureKeepsQueuedAdd(
            env, server, server.envelope(""""error":{"code":42,"message":"refused"}""").copy(statusCode = 404),
            DomainError.Server.Unknown(42),
        )
    }

    @Test
    fun failedRedetectionRetainsTheAdvertisementAndQueuedRemove() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", album3.rawId)
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.setOnline(false)
        first.myLibrary.remove(album3)
        val queries = env.database.database.myLibraryQueries
        val before = queries.selectState(SessionEnv.BINDING.serverId).executeAsOne()
        val second = online(session(env, server))
        server.detectionResponse = server.envelope(""""error":{"code":0,"message":"refused"}""")
        assertEquals(MyLibraryRefreshOutcome.Failed(DomainError.Server.Known(0)), second.myLibrary.refresh())
        assertEquals(before, queries.selectState(SessionEnv.BINDING.serverId).executeAsOne(), "failed redetection writes nothing")
        assertEquals(MyLibraryAvailability.Available, second.myLibrary.availability())
        assertEquals(1L, second.favourites.pendingCount())
        assertEquals(0, server.count("removeFromDulcetLibrary"))
        server.detectionResponse = null
        second.myLibrary.refresh()
        second.favourites.flush()
        assertEquals(1, server.count("removeFromDulcetLibrary"))
        assertTrue(server.members.isEmpty())
        assertEquals(0L, second.favourites.pendingCount())
    }

    @Test
    fun malformedExtensionListsKeepTheQueuedAddUntilDetectionSucceeds() {
        for (body in listOf(
            null,
            """"openSubsonicExtensions":{}""",
            """"openSubsonicExtensions":[{"name":"dulcetLibrary","versions":["1"]}]""",
            """"openSubsonicExtensions":[{"name":"dulcetLibrary","versions":[1]},null]""",
        )) sessionTest { env ->
            val server = DulcetLibraryTestServer()
            assertDetectionFailureKeepsQueuedAdd(env, server, server.envelope(body), DomainError.Protocol.MalformedEnvelope)
        }
    }

    private suspend fun TestScope.assertDetectionFailureKeepsQueuedAdd(
        env: SessionEnv,
        server: DulcetLibraryTestServer,
        response: LibraryEndpointResponse,
        error: DomainError,
    ) {
        server.detectionResponse = response
        val session = online(session(env, server))
        assertEquals(MyLibraryRefreshOutcome.Failed(error), session.myLibrary.refresh())
        assertEquals(MyLibraryAvailability.Unknown, session.myLibrary.availability())
        assertNull(env.database.database.myLibraryQueries.selectState(SessionEnv.BINDING.serverId).executeAsOneOrNull(), "failed detection persists no answer")
        val outcomes = mutableListOf<MutationOutcome>()
        session.favourites.addOutcomeListener { outcomes += it }
        assertEquals(MutationRecord.Pending, session.myLibrary.add(album3))
        advanceUntilIdle()
        session.favourites.flush()
        assertEquals(1L, session.favourites.pendingCount())
        assertTrue(outcomes.isEmpty())
        assertEquals(0, server.count("addToDulcetLibrary"))
        assertEquals(0, server.count("getDulcetLibrary"))
        // The failed attempt must not suppress detection on the next sync of this connection.
        assertEquals(MyLibraryRefreshOutcome.Failed(error), session.myLibrary.refresh())
        assertEquals(2, server.count("getOpenSubsonicExtensions"))
        assertEquals(1L, session.favourites.pendingCount())
        server.detectionResponse = null
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        advanceUntilIdle()
        assertEquals(3, server.count("getOpenSubsonicExtensions"))
        assertEquals(1, server.count("addToDulcetLibrary"))
        assertTrue(server.members.any { it.id == album3.rawId })
        assertEquals(0L, session.favourites.pendingCount())
        assertEquals(MutationOutcome.Saved(album3, MutationField.InLibrary, 1), outcomes.single())
    }

    @Test
    fun aWithdrawnCapabilityResolvesQueuedAddsAndRemovesWithoutSendingThem() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", album3.rawId)
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.setOnline(false)
        first.myLibrary.remove(album3)
        first.myLibrary.add(album5)
        assertEquals(2L, first.favourites.pendingCount())
        // A new connection detects the server's explicit withdrawal before a flush.
        server.advertise = false
        val second = online(session(env, server))
        val outcomes = mutableListOf<MutationOutcome>()
        second.favourites.addOutcomeListener { outcomes += it }
        assertEquals(MyLibraryRefreshOutcome.Unavailable, second.myLibrary.refresh())
        advanceUntilIdle()
        assertEquals(0L, second.favourites.pendingCount())
        assertEquals(setOf(album3, album5), outcomes.map { assertIs<MutationOutcome.NotSaved>(it).target }.toSet())
        outcomes.forEach { assertEquals(DomainError.CapabilityUnsupported(CapabilityFeature.MyLibrary), assertIs<MutationOutcome.NotSaved>(it).error) }
        assertEquals(0, server.count("addToDulcetLibrary"))
        assertEquals(0, server.count("removeFromDulcetLibrary"))
    }

    @Test
    fun detectionRequestedWhileOfflineRunsOnReconnectAndDeliversTheQueuedAdd() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = session(env, server)
        session.setOnline(false)
        assertIs<MyLibraryRefreshOutcome.Failed>(session.myLibrary.refresh())
        session.myLibrary.add(album3)
        advanceUntilIdle()
        assertEquals(0, server.count("getOpenSubsonicExtensions"), "no discovery is sent offline")
        assertEquals(1L, session.favourites.pendingCount())
        session.setOnline(true)
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(1, server.count("getOpenSubsonicExtensions"), "the requested detection is retried without another shell refresh")
        assertEquals(MyLibraryAvailability.Available, session.myLibrary.availability())
        assertEquals(1, server.count("addToDulcetLibrary"))
        assertEquals(0L, session.favourites.pendingCount())
        assertTrue(server.members.any { it.id == album3.rawId })
    }

    @Test
    fun failedRequestedDetectionRetriesOnReconnectAndDeliversTheQueuedAdd() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.detectionResponse = server.envelope(""""error":{"code":0,"message":"refused"}""")
        val session = online(session(env, server))
        assertIs<MyLibraryRefreshOutcome.Failed>(session.myLibrary.refresh())
        session.myLibrary.add(album3)
        advanceUntilIdle()
        assertEquals(1L, session.favourites.pendingCount())
        server.detectionResponse = null
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(2, server.count("getOpenSubsonicExtensions"))
        assertEquals(MyLibraryAvailability.Available, session.myLibrary.availability())
        assertEquals(1, server.count("addToDulcetLibrary"))
        assertEquals(0L, session.favourites.pendingCount())
        assertTrue(server.members.any { it.id == album3.rawId })
    }

    @Test
    fun anAddOnAServerWithoutTheExtensionIsRefusedAndRolledBack() = sessionTest { env ->
        val server = DulcetLibraryTestServer().apply { advertise = false }
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val outcomes = mutableListOf<MutationOutcome>()
        session.favourites.addOutcomeListener { outcomes += it }
        session.myLibrary.add(album3)
        advanceUntilIdle()
        val refused = assertIs<MutationOutcome.NotSaved>(outcomes.single())
        assertEquals(DomainError.CapabilityUnsupported(CapabilityFeature.MyLibrary), refused.error)
        assertEquals(0, server.count("addToDulcetLibrary"))
        assertEquals(0L, session.favourites.pendingCount())
    }

    // ---- Full read, paging and presentation -------------------------------------------------------

    @Test
    fun aFullReadPagesEveryKindAndPresentsTheLibrary() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        listOf(1, 2, 3, 4, 5).forEach { server.serverAdd("album", albumId(it)) }
        server.serverAdd("song", "${albumId(7)}-track-0")
        server.serverAdd("artist", "artist-2")
        val session = online(session(env, server, MyLibraryConfig(pageSize = 2)))

        val outcome = assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        assertEquals(7, outcome.members)
        assertTrue(outcome.stable)
        // probe + pages at offsets 0, 2, 4 (the last short on every kind)
        assertEquals(listOf("0", "0", "2", "4"), server.requests.filter { it.endpoint == "getDulcetLibrary" }.map { it.parameters["offset"] })

        val recent = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertEquals(listOf(albumId(5), albumId(4), albumId(3), albumId(2), albumId(1)), recent.albumIds().filter { it != albumId(7) }, "newest first")
        assertTrue(albumId(7) in recent.albumIds(), "album 7 is shown for its member song")
        assertEquals(listOf("${albumId(7)}-track-0"), recent.songs.map { it.record.rawId })
        assertEquals(setOf("artist-1", "artist-2"), recent.artists.map { it.record.rawId }.toSet(), "explicit plus the artist of member albums")
        assertEquals(false, recent.albums.first { it.record.rawId == albumId(7) }.explicitlyAdded)
        assertEquals(1, recent.albums.first { it.record.rawId == albumId(7) }.memberSongCount)

        val alphabetical = session.myLibrary.snapshot(MyLibrarySort.Alphabetical)
        assertEquals(listOf(albumId(1), albumId(2), albumId(3), albumId(4), albumId(5), albumId(7)), alphabetical.albumIds())

        assertEquals(MyLibraryMembership.Added, session.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.Partial, session.myLibrary.membership(LibraryEntityRef(LibraryEntityKind.Album, albumId(7))))
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(LibraryEntityRef(LibraryEntityKind.Album, albumId(9))))
        assertEquals(MyLibrarySyncState.Current, recent.syncState)
    }

    @Test
    fun recentlyAddedStaysNewestFirstWhateverTheAlbumsPageIsSortedBy() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        listOf(3, 5, 1).forEach { server.serverAdd("album", albumId(it)) }
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.cache.setLibraryCategory("myLibrary.albums", "title", "favorites")
        assertEquals(listOf(albumId(1), albumId(5), albumId(3)), session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())
        assertEquals(emptyList(), session.myLibrary.snapshot(MyLibrarySort.Alphabetical).albumIds(), "control: the Albums page takes the filter")
        session.reader.cache.setLibraryCategory("myLibrary.albums", "title", "all")
        assertEquals(listOf(albumId(1), albumId(3), albumId(5)), session.myLibrary.snapshot(MyLibrarySort.Alphabetical).albumIds())
    }

    @Test
    fun artistsKnownOnlyFromCreditsGetTheirPicturesInOneRead() = sessionTest { env ->
        val server = DulcetLibraryTestServer().apply { artistPictures = true }
        server.serverAdd("song", "${albumId(7)}-track-0")
        val session = online(session(env, server))
        val before = server.count("getArtists")
        session.myLibrary.refresh()
        assertEquals(listOf(null), session.myLibrary.snapshot(MyLibrarySort.Alphabetical).artists.map { it.record.artworkKey }, "control: credits carry none")
        advanceUntilIdle()
        val artist = session.myLibrary.snapshot(MyLibrarySort.Alphabetical).artists.single().record
        assertEquals("ar-${artist.rawId}", artist.artworkKey)
        session.myLibrary.refresh()
        advanceUntilIdle()
        assertEquals(before + 1, server.count("getArtists"), "asked for once")
    }

    @Test
    fun anUnchangedClockCostsOneProbe() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val before = server.count("getDulcetLibrary")
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
        assertEquals(before + 1, server.count("getDulcetLibrary"))
    }

    @Test
    fun additionsOnlyAreReadWithSinceAndRemovalsForceAFullRead() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()

        server.serverAdd("album", albumId(5))
        val incremental = assertIs<MyLibraryRefreshOutcome.Incremental>(session.myLibrary.refresh())
        assertTrue(incremental.added >= 1)
        assertTrue(server.requests.last { it.endpoint == "getDulcetLibrary" }.parameters.containsKey("since"))
        assertEquals(listOf(albumId(5), albumId(3)), session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())

        server.serverRemove("album", albumId(3))
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh(), "a since read cannot see a removal; the totals send it to a full read")
        assertEquals(listOf(albumId(5)), session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
    }

    @Test
    fun aLibraryThatChangesUnderEveryReadIsNeverMarkedComplete() = sessionTest { env ->
        val server = DulcetLibraryTestServer(SessionTestServer(FakeReaderServer(albumCount = 60)))
        listOf(1, 2, 3).forEach { server.serverAdd("album", albumId(it)) }
        var next = 4
        server.beforeLaterPage = { server.serverAdd("album", albumId(next++)) }
        val session = online(session(env, server, MyLibraryConfig(pageSize = 2)))
        val first = session.myLibrary.refresh()
        val outcome = assertIs<MyLibraryRefreshOutcome.Full>(first)
        assertEquals(false, outcome.stable)
        assertEquals(MyLibrarySyncState.Never, session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).syncState)
        assertEquals(MyLibraryMembership.Unknown, session.myLibrary.membership(LibraryEntityRef(LibraryEntityKind.Album, albumId(59))))

        server.beforeLaterPage = {}
        assertEquals(true, assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh()).stable)
        assertEquals(MyLibrarySyncState.Current, session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).syncState)
    }

    // ---- The flag on ordinary responses -----------------------------------------------------------

    @Test
    fun theFlagOnAnAlbumResponseSetsAndClearsMembership() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh() // detects; the library is empty
        server.members += DulcetLibraryTestServer.Member("album", albumId(3), 1) // added elsewhere, clock not read

        val pubs = Recorder<LibraryPublication>(server.inner)
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), pubs)
        advanceUntilIdle()
        assertEquals(MyLibraryMembership.Added, session.myLibrary.membership(album3), "flag on the list page")

        server.members.clear()
        session.reader.open(LibraryQuery.Album(albumId(3)), Recorder(server.inner))
        advanceUntilIdle()
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3), "a live response without the flag")
    }

    @Test
    fun theFlagIsIgnoredOnAServerWithoutTheExtension() = sessionTest { env ->
        val server = DulcetLibraryTestServer().apply { advertise = false }
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), Recorder(server.inner))
        advanceUntilIdle()
        assertEquals(0L, env.database.database.myLibraryQueries.selectMembers(SessionEnv.BINDING.serverId).executeAsList().size.toLong())
    }

    // ---- Writes -----------------------------------------------------------------------------------

    // ---- Downloaded music is under Downloaded (§29.9, §28 2026-12-23) ---------------------------

    /**
     * My Library is what was added. An album that is only downloaded, as one of a playlist's is, is in none
     * of its lists or counts, online and offline. Offline is no refresh failure, also with nothing added.
     */
    @Test
    fun musicThatIsOnlyDownloadedIsNotInMyLibrary() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val downloaded = setOf("${albumId(3)}-track-0", "${albumId(3)}-track-1")
        val session = online(session(env, server, downloads = DownloadedTrackSource { downloaded }))
        // A download pins its tracks' metadata; opening the album is how this fixture caches it.
        session.reader.open(LibraryQuery.Album(albumId(3)), Recorder(server.inner))
        advanceUntilIdle()
        session.myLibrary.refresh()
        assertTrue(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).let { it.albums.isEmpty() && it.artists.isEmpty() && it.songs.isEmpty() })

        server.serverAdd("song", "${albumId(3)}-track-0")
        session.myLibrary.refresh()
        fun check(state: MyLibrarySyncState) {
            val shown = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
            assertEquals(listOf("${albumId(3)}-track-0"), shown.songs.map { it.record.rawId }, "the added song, not the other downloaded one")
            assertEquals(mapOf(albumId(3) to 1), shown.memberSongCounts)
            assertEquals(state, shown.syncState)
            assertNull(shown.lastError)
        }
        check(MyLibrarySyncState.Current)
        session.setOnline(false)
        assertIs<MyLibraryRefreshOutcome.Failed>(session.myLibrary.refresh(), "fixture: a refresh offline fails")
        check(MyLibrarySyncState.Offline)
        assertEquals(0, server.count("addToDulcetLibrary"), "a download writes nothing")
    }

    // ---- Searching My Library ---------------------------------------------------------------------

    private fun LibrarySearchPublication.ids() = rows.map { it.item.id.rawId }.sorted()

    @Test
    fun aSearchOfMyLibraryFindsOnlyWhatWasAddedAndAsksTheServerNothing() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(5))
        server.serverAdd("song", "${albumId(7)}-track-0")
        val session = online(session(env, server, downloads = DownloadedTrackSource { setOf("${albumId(9)}-track-0") }))
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)) {}
        listOf(5, 7, 9).forEach { session.reader.open(LibraryQuery.Album(albumId(it))) {} }
        advanceUntilIdle()
        session.myLibrary.refresh()

        val everything = Recorder<LibrarySearchPublication>(server.inner)
        session.openSearch(listener = everything).updateQuery("Album")
        assertTrue(albumId(9) in everything.last.ids(), "control: this device knows music outside My Library")
        advanceUntilIdle()

        val before = server.requests.size
        val mine = Recorder<LibrarySearchPublication>(server.inner)
        val search = session.openSearch(inMyLibrary = true, listener = mine)
        search.updateQuery("Album")
        advanceUntilIdle()
        val expected = listOf(albumId(5), "${albumId(5)}-track-0", "${albumId(5)}-track-1", albumId(7), "${albumId(7)}-track-0").sorted()
        assertEquals(expected, mine.last.ids(), "an added album brings its songs, an added song its album but not that album's other songs")
        assertEquals(SearchScope.ServerAndDevice, mine.last.scope, "the device holds all of it")
        assertTrue(mine.last.rows.all { it.source == SearchResultSource.Server }, "no row is marked as merely on this device")
        assertEquals(before, server.requests.size, "no request for a search of My Library")

        search.updateQuery("Albun 0005")
        assertEquals(listOf(albumId(5)), mine.last.rows.filter { it.item.type == SearchResultType.Album }.map { it.item.id.rawId }, "a typing mistake finds the added album")
        search.updateQuery("Album 0009")
        assertTrue(mine.last.rows.isEmpty(), "music that was not added is not found")
    }

    @Test
    fun aSearchOfMyLibraryFollowsWhatIsAddedWhateverTheListsShow() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)) {}
        advanceUntilIdle()
        session.myLibrary.refresh()
        val mine = Recorder<LibrarySearchPublication>(server.inner)
        val search = session.openSearch(inMyLibrary = true, listener = mine)
        search.updateQuery("Album 0009")
        assertTrue(mine.last.rows.isEmpty())

        val album = LibraryEntityRef(LibraryEntityKind.Album, albumId(9))
        session.myLibrary.add(album)
        runCurrent()
        assertEquals(listOf(albumId(9)), mine.last.ids(), "an added album appears in the open search at once")
        advanceUntilIdle()
        session.myLibrary.remove(album)
        runCurrent()
        assertTrue(mine.last.rows.isEmpty(), "and leaves it when it is taken out")
        advanceUntilIdle()

        assertTrue(session.myLibrary.setShowsEverything(true))
        advanceUntilIdle()
        assertTrue(mine.last.rows.isEmpty(), "lists that show the whole server do not make it the person's own")

        val published = mine.all.size
        search.close()
        session.myLibrary.add(album)
        advanceUntilIdle()
        assertEquals(published, mine.all.size, "a closed search hears nothing")
    }

    /**
     * The server's artist record counts its whole discography; offline an artist says what this device holds (use test 2026-11-26: "8 albums" for an
     * artist with one album downloaded).
     */
    @Test
    fun anArtistsAlbumCountIsWhatTheDeviceHoldsOfflineAndTheServersOnline() {
        fun album(id: String, artist: String) = MyLibraryAlbum(
            CacheAlbumRecord(id, "Title $id", credits = listOf(CacheCredit(CreditRole.AlbumArtist, artist, artist))),
            explicitlyAdded = false, memberSongCount = 0, pending = false, rank = 0)
        fun artist(id: String) =
            MyLibraryArtist(CacheArtistRecord(id, id, albumCount = 8), explicitlyAdded = false, pending = false, rank = 0)
        val albums = listOf(album("a1", "peach"), album("a2", "other"), album("a3", "other"))
        fun snapshot(state: MyLibrarySyncState) = MyLibrarySnapshot(
            availability = MyLibraryAvailability.Available, syncState = state, lastError = null, lastReadAtWall = null,
            albums = albums, artists = emptyList(), songs = emptyList(), memberIds = emptyMap(),
            albumsWithMemberSongs = emptySet(), complete = true)
        val peach = artist("peach")
        assertEquals(8, snapshot(MyLibrarySyncState.Current).albumCountFor(peach), "online a member artist: the server's count")
        assertEquals(1, snapshot(MyLibrarySyncState.Offline).albumCountFor(peach), "offline: the one album on this device")
        assertEquals(2, snapshot(MyLibrarySyncState.Offline).albumCountFor(artist("other")))
        assertEquals(0, snapshot(MyLibrarySyncState.Offline).albumCountFor(artist("nobody")))
    }

    /**
     * A snapshot asks the downloads source once, not once per song: reading it costs a full pass
     * over the download table and a stat of every downloaded file, so a per-row read stalls the
     * reader's only thread for seconds on a real library (round 18).
     */
    @Test
    fun aSnapshotReadsTheDownloadsOnceForEverySong() = sessionTest { env ->
        val server = DulcetLibraryTestServer(SessionTestServer(FakeReaderServer(albumCount = 40)))
        val ids = server.trackIds().take(60).toSet()
        assertEquals(60, ids.size, "fixture: 60 distinct songs to download")
        ids.forEach { server.serverAdd("song", it) }
        val downloads = CountingDownloads(ids)
        val session = online(session(env, server, downloads = downloads))
        session.myLibrary.refresh()
        val songs = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).songs
        assertEquals(ids, songs.map { it.record.rawId }.toSet(), "fixture: every downloaded song is a member row")

        downloads.reset()
        session.myLibrary.snapshot(MyLibrarySort.Alphabetical)
        assertEquals(1, downloads.calls, "one snapshot asks the downloads source once, not once per song")
    }

    /** A member song that is also downloaded is listed once, as a member. */
    @Test
    fun aDownloadedMemberSongIsListedOnceAsAMember() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("song", "${albumId(7)}-track-0")
        val session = online(session(env, server, downloads = DownloadedTrackSource { setOf("${albumId(7)}-track-0") }))
        session.myLibrary.refresh()
        val snapshot = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertEquals(listOf("${albumId(7)}-track-0"), snapshot.songs.map { it.record.rawId })
        assertEquals(1, snapshot.albums.single().memberSongCount)
    }

    /**
     * Offline, nothing of an album that has no song on this device can play: its tracks are
     * unavailable offline, so a shell's Play has nothing to start, and its row or tile says so.
     */
    @Test
    fun offlineAnAlbumWithNothingDownloadedHasNothingToPlay() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server, downloads = DownloadedTrackSource { setOf("${albumId(3)}-track-0") }))
        listOf(3, 9).forEach { id ->
            session.reader.open(LibraryQuery.Album(albumId(id)), Recorder(server.inner))
            advanceUntilIdle()
        }
        session.setOnline(false)
        fun playability(id: Int): List<LibraryPlayability?> {
            val pubs = Recorder<LibraryPublication>(server.inner)
            session.reader.open(LibraryQuery.Album(albumId(id)), pubs)
            return pubs.last.items.map { (it as LibraryItem.Track).playability }
        }
        val album9 = playability(9)
        assertEquals(2, album9.size, "fixture: album 9's tracks are cached")
        assertTrue(album9.all { it == LibraryPlayability.UnavailableOffline }, "nothing of album 9 can play: $album9")
        assertEquals(listOf(LibraryPlayability.Downloaded, LibraryPlayability.UnavailableOffline), playability(3))
        assertEquals(LibraryPlayability.UnavailableOffline, albumPlayability(hasDownloadedSong = false, online = false))
        assertEquals(LibraryPlayability.Downloaded, albumPlayability(hasDownloadedSong = true, online = false))
        assertEquals(LibraryPlayability.Streamable, albumPlayability(hasDownloadedSong = false, online = true))
    }

    @Test
    fun anOfflineAddSurvivesARelaunchAndIsSentOnReconnect() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val first = online(session(env, server))
        first.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), Recorder(server.inner))
        advanceUntilIdle()
        first.myLibrary.refresh()
        first.setOnline(false)
        assertEquals(MutationRecord.Pending, first.myLibrary.add(album5))
        val shown = first.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertEquals(listOf(albumId(5)), shown.albumIds(), "shown at once")
        assertTrue(shown.albums.single().pending)
        assertEquals(0, server.count("addToDulcetLibrary"))

        // Relaunch: a new session over the same device database.
        val second = session(env, server)
        val outcomes = mutableListOf<MutationOutcome>()
        second.favourites.addOutcomeListener { outcomes += it }
        assertEquals(1L, second.favourites.pendingCount())
        assertEquals(listOf(albumId(5)), second.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())
        second.reader.connect()
        second.reader.reconnect()
        advanceUntilIdle()

        assertEquals(listOf(mapOf("albumId" to albumId(5))), server.requests.filter { it.endpoint == "addToDulcetLibrary" }.map { it.parameters })
        assertTrue(server.members.any { it.id == albumId(5) })
        assertEquals(MutationOutcome.Saved(album5, MutationField.InLibrary, 1), outcomes.single())
        assertEquals(0L, second.favourites.pendingCount())
        val after = second.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertEquals(listOf(albumId(5)), after.albumIds())
        assertEquals(false, after.albums.single().pending)
    }

    @Test
    fun anAddMadeBeforeDetectionWaitsAndIsSentOnceTheExtensionIsKnown() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.add(track7)
        advanceUntilIdle()
        assertEquals(0, server.count("addToDulcetLibrary"), "availability unknown: kept, not sent")
        assertEquals(1L, session.favourites.pendingCount())
        session.myLibrary.refresh()
        advanceUntilIdle()
        assertEquals(listOf(mapOf("id" to track7.rawId)), server.requests.filter { it.endpoint == "addToDulcetLibrary" }.map { it.parameters })
        assertEquals(0L, session.favourites.pendingCount())
    }

    @Test
    fun errorSeventyIsPermanentAndRollsTheAddBack() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val outcomes = mutableListOf<MutationOutcome>()
        session.favourites.addOutcomeListener { outcomes += it }
        val unknown = LibraryEntityRef(LibraryEntityKind.Album, "album-gone")
        session.myLibrary.add(unknown)
        assertEquals(MyLibraryMembership.Added, session.myLibrary.membership(unknown))
        advanceUntilIdle()
        assertEquals(1, server.count("addToDulcetLibrary"))
        assertIs<MutationOutcome.NotSaved>(outcomes.single())
        assertEquals(0L, session.favourites.pendingCount())
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(unknown), "rolled back to the server's state")
    }

    @Test
    fun removingAnAlbumAlsoRemovesItsMemberSongs() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("song", track7.rawId)
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val album7 = LibraryEntityRef(LibraryEntityKind.Album, albumId(7))
        assertEquals(MyLibraryMembership.Partial, session.myLibrary.membership(album7))
        session.myLibrary.remove(album7)
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album7))
        advanceUntilIdle()
        assertTrue(server.members.isEmpty())
        assertEquals(emptyList(), session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())
    }

    @Test
    fun aRemoveIsShownAtOnceAndSent() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.myLibrary.remove(album3)
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
        advanceUntilIdle()
        assertEquals(listOf(mapOf("albumId" to albumId(3))), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
        // The remove moved the server's clock; the next refresh proves by the totals that nothing else changed.
        assertEquals(MyLibraryRefreshOutcome.Incremental(0), session.myLibrary.refresh())
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
    }

    @Test
    fun addingAnAlbumMarksItsSongsAsAddedOnlineOfflineAndAfterRelaunch() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val first = online(session(env, server))
        first.myLibrary.refresh()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")
        val track1 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-1")
        assertEquals(MyLibraryMembership.NotAdded, first.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.NotAdded, first.myLibrary.membership(track0, albumRawId = album3.rawId))

        // Add album before its tracks are cached: surfaces supplying albumRawId agree at once.
        first.myLibrary.add(album3)
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track0, albumRawId = album3.rawId))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track1, albumRawId = album3.rawId))
        advanceUntilIdle()
        assertEquals(1, server.count("addToDulcetLibrary"))

        // Opening the album caches its tracks and republishes so callers without albumRawId also see Added.
        var notifications = 0
        first.myLibrary.addChangeListener { notifications += 1 }
        first.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        advanceUntilIdle()
        assertTrue(notifications >= 1, "caching tracks of a member album notifies subscribers")
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track1))

        // Relaunch offline: album and every track still read as Added.
        val offline = session(env, server)
        offline.setOnline(false)
        assertEquals(MyLibraryMembership.Added, offline.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.Added, offline.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.Added, offline.myLibrary.membership(track1))
        assertEquals(MyLibraryMembership.Added, offline.myLibrary.membership(track0, albumRawId = album3.rawId))

        // Remove the album offline: album and every track flip to NotAdded and stay so across relaunch.
        offline.myLibrary.remove(album3)
        assertEquals(MyLibraryMembership.NotAdded, offline.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.NotAdded, offline.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.NotAdded, offline.myLibrary.membership(track1, albumRawId = album3.rawId))

        val offlineAfterRemove = session(env, server)
        offlineAfterRemove.setOnline(false)
        assertEquals(MyLibraryMembership.NotAdded, offlineAfterRemove.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.NotAdded, offlineAfterRemove.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.NotAdded, offlineAfterRemove.myLibrary.membership(track1))
    }

    @Test
    fun removingATrackWhoseMembershipComesOnlyFromItsAlbumRemovesTheAlbumOnce() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        advanceUntilIdle()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")
        val track1 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-1")

        session.myLibrary.add(album3)
        advanceUntilIdle()
        assertEquals(MutationRecord.Pending, session.myLibrary.remove(track0))
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(track1))
        advanceUntilIdle()

        // One user action is one album removal, never independent adds for the other tracks.
        assertEquals(listOf(mapOf("albumId" to albumId(3))), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertEquals(1, server.count("addToDulcetLibrary"), "only the setup's album add")
        assertTrue(server.members.isEmpty())
    }

    @Test
    fun removingAnExplicitSongFromANonmemberAlbumRemovesOnlyThatSong() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        advanceUntilIdle()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")

        session.myLibrary.add(track0)
        advanceUntilIdle()
        assertEquals(MutationRecord.Pending, session.myLibrary.remove(track0))
        advanceUntilIdle()
        assertEquals(listOf(mapOf("id" to track0.rawId)), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertTrue(server.members.isEmpty())
        assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(album3))
    }

    @Test
    fun removingAnUncachedInheritedTrackUsesTheSuppliedAlbumId() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.myLibrary.add(album3)
        advanceUntilIdle()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")
        assertNull(session.reader.cache.track(track0.rawId), "fixture: no cached album lookup is available")
        assertTrue(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).trackHasOnlyAlbumMembership(track0.rawId, album3.rawId))

        assertEquals(MutationRecord.Pending, session.myLibrary.remove(track0, albumRawId = album3.rawId))
        advanceUntilIdle()
        assertEquals(listOf(mapOf("albumId" to albumId(3))), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertTrue(server.members.isEmpty())
    }

    @Test
    fun anExplicitSongOnAMemberAlbumKeepsItsOwnRemoval() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        advanceUntilIdle()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")
        session.myLibrary.add(track0)
        session.myLibrary.add(album3)
        advanceUntilIdle()

        assertFalse(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).trackHasOnlyAlbumMembership(track0.rawId, album3.rawId))
        assertEquals(MutationRecord.Pending, session.myLibrary.remove(track0, albumRawId = album3.rawId))
        advanceUntilIdle()
        assertEquals(listOf(mapOf("id" to track0.rawId)), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertTrue(server.members.any { it.kind == "album" && it.id == album3.rawId })
        assertTrue(server.members.none { it.kind == "song" })
    }

    @Test
    fun pendingAlbumAddCanBeRemovedByAnInheritedTrackAfterRelaunch() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        advanceUntilIdle()
        first.setOnline(false)
        first.myLibrary.add(album3)

        val relaunched = session(env, server)
        relaunched.setOnline(false)
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(3)}-track-0")
        relaunched.myLibrary.remove(track0, albumRawId = album3.rawId)
        assertEquals(MyLibraryMembership.NotAdded, relaunched.myLibrary.membership(album3))
        assertEquals(0L, relaunched.favourites.pendingCount(), "the unattempted album add compacts away")

        relaunched.setOnline(true)
        relaunched.reader.connect()
        relaunched.reader.reconnect()
        advanceUntilIdle()
        assertEquals(0, server.count("addToDulcetLibrary"))
        assertEquals(0, server.count("removeFromDulcetLibrary"))
        assertTrue(server.members.isEmpty())
    }

    @Test
    fun pendingAlbumAddProtectsCompleteCachedDetailsFromRelease() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.reader.open(LibraryQuery.Album(album3.rawId), Recorder(server.inner))
        first.reader.open(LibraryQuery.Album(album5.rawId), Recorder(server.inner))
        advanceUntilIdle()
        first.setOnline(false)
        assertEquals(MutationRecord.Pending, first.myLibrary.add(album3))

        val relaunched = session(env, server)
        relaunched.setOnline(false)
        val releasable = env.database.database.seenCacheQueries.selectReleasableDetails(SessionEnv.BINDING.serverId, 100).executeAsList()
        assertFalse(album3.rawId in releasable, "a pending member album keeps its complete detail after relaunch")
        assertTrue(album5.rawId in releasable, "control: a nonmember complete detail remains releasable")

        val other = session(env, server, binding = CacheBinding("server:other", SessionEnv.BINDING.normalizedBaseUrl, SessionEnv.BINDING.username))
        other.setOnline(false)
        other.myLibrary.add(album5)
        val afterOtherAccount = env.database.database.seenCacheQueries.selectReleasableDetails(SessionEnv.BINDING.serverId, 100).executeAsList()
        assertTrue(album5.rawId in afterOtherAccount, "another provider's pending add must not protect this provider's detail")
    }

    @Test
    fun offlineAlbumAddMarksItsCachedSongsImmediatelyAndAcrossOfflineRelaunch() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.reader.open(LibraryQuery.Album(album5.rawId), Recorder(server.inner))
        advanceUntilIdle()
        val track0 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(5)}-track-0")
        val track1 = LibraryEntityRef(LibraryEntityKind.Track, "${albumId(5)}-track-1")

        first.setOnline(false)
        assertEquals(MutationRecord.Pending, first.myLibrary.add(album5))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(album5))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(track1))

        val relaunched = session(env, server)
        relaunched.setOnline(false)
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(album5))
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(track1))
        assertEquals(0, server.count("addToDulcetLibrary"))

        relaunched.setOnline(true)
        relaunched.reader.connect()
        relaunched.reader.reconnect()
        advanceUntilIdle()
        assertEquals(1, server.count("addToDulcetLibrary"))
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(album5))
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(track0))
        assertEquals(MyLibraryMembership.Added, relaunched.myLibrary.membership(track1))
    }

    // ---- Accounts ---------------------------------------------------------------------------------

    @Test
    fun signOutRemovesTheAccountsLibrary() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val queries = env.database.database.serverDataQueries
        val serverId = SessionEnv.BINDING.serverId
        assertTrue(env.database.database.myLibraryQueries.selectMembers(serverId).executeAsList().isNotEmpty())
        queries.deleteSeenCacheForServer(serverId)
        assertEquals(0L, queries.countRowsForServer(serverId).executeAsOne().sum)
        assertTrue(env.database.database.myLibraryQueries.selectMembers(serverId).executeAsList().isEmpty())
        assertNull(env.database.database.myLibraryQueries.selectState(serverId).executeAsOneOrNull())
    }

    @Test
    fun anotherUserOnTheSameServerStartsWithNoLibrary() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val first = online(session(env, server))
        first.myLibrary.refresh()
        assertEquals(MyLibraryMembership.Added, first.myLibrary.membership(album3))

        val other = session(env, server, binding = CacheBinding(SessionEnv.BINDING.serverId, SessionEnv.BINDING.normalizedBaseUrl, "someone-else"))
        assertEquals(MyLibraryAvailability.Unknown, other.myLibrary.availability())
        assertEquals(MyLibraryMembership.Unknown, other.myLibrary.membership(album3))
        assertTrue(other.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albums.isEmpty())
    }

    // ---- Wire helpers -----------------------------------------------------------------------------

    @Test
    fun theClockParsesAsEpochMillis() {
        assertEquals(1_790_000_001_532L, parseIsoInstantMillis(DulcetLibraryTestServer.isoMillis(1_790_000_001_532L)))
        assertEquals(0L, parseIsoInstantMillis("1970-01-01T00:00:00Z"))
        assertNull(parseIsoInstantMillis("2026-10-12 18:04:11"))
    }

    @Test
    fun extensionVersionsParseFromTheList() {
        val body = """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[{"name":"dulcetLibrary","versions":[1,2]},{"name":"x","versions":[1]}]}}"""
        assertEquals(setOf(1, 2), parseOpenSubsonicExtensionVersions(body, "dulcetLibrary"))
        assertEquals(emptySet(), parseOpenSubsonicExtensionVersions(body, "absent"))
    }

    // ---- An added album's songs (dulcetLibrary v3) ------------------------------------------------

    private fun albumSongsServer() = DulcetLibraryTestServer(SessionTestServer(FakeReaderServer(albumCount = 12, tracksPerAlbum = 3))).apply { advertisedVersions = listOf(1, 2, 3) }
    private fun song(album: Int, n: Int) = "${albumId(album)}-track-$n"
    private fun track(album: Int, n: Int) = LibraryEntityRef(LibraryEntityKind.Track, song(album, n))
    private fun LibraryReaderSession.library() = myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
    private fun MyLibrarySnapshot.songIds() = songs.map { it.record.rawId }
    private fun SessionEnv.downloadable() = OfflineLibraryProjection(database.database).members(SessionEnv.BINDING.serverId, true, 0, 0)
        .first.mapTo(mutableSetOf()) { it.request.identity.rawId }

    @Test
    fun anAddedAlbumBringsItsSongsOnceInOrderAndToDownloads() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("song", song(7, 0))
        server.serverAdd("album", albumId(3))
        server.serverAdd("song", song(3, 1))
        val session = online(session(env, server))
        assertEquals(MyLibraryRefreshOutcome.Full(3, stable = true), session.myLibrary.refresh())

        val shown = session.library()
        assertEquals(listOf(song(3, 1), song(3, 0), song(3, 2), song(7, 0)), shown.songIds(), "newest first, an album's songs with the album's time")
        assertEquals(mapOf(albumId(3) to 3, albumId(7) to 1), shown.memberSongCounts)
        assertEquals(MyLibraryMembership.Added, session.myLibrary.membership(track(3, 0)))
        assertFalse(shown.trackHasOnlyAlbumMembership(song(3, 0), albumId(3)), "removing it no longer removes the album")
        assertEquals(shown.songIds().toSet(), env.downloadable())

        // Added here without its page ever opened: its songs are read as soon as the add is through.
        session.myLibrary.add(album5)
        advanceUntilIdle()
        assertEquals(listOf(song(5, 0), song(5, 1), song(5, 2)), session.library().songIds().take(3))
        assertEquals(7, session.library().songs.size)
        assertEquals(0, server.requests.count { it.endpoint == "getDulcetLibrary" && "since" !in it.parameters && it.parameters["size"] != "1" } - 1, "the added album is read as an addition, not by reading everything again")
        val requests = server.requests.size
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
        assertEquals(1, server.requests.size - requests, "an unchanged library costs one probe")
    }

    @Test
    fun takingOneSongOutLeavesTheRestOfItsAlbumOfflineAndAfterReconnect() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("album", albumId(3))
        server.serverAdd("song", song(3, 2))
        val first = online(session(env, server))
        first.myLibrary.refresh()
        first.setOnline(false)
        assertEquals(MutationRecord.Pending, first.myLibrary.remove(track(3, 1), albumRawId = albumId(3)))

        fun check(session: LibraryReaderSession, whenever: String) {
            assertEquals(setOf(song(3, 0), song(3, 2)), session.library().songIds().toSet(), whenever)
            assertEquals(setOf(song(3, 0), song(3, 2)), env.downloadable(), whenever)
            assertEquals(MyLibraryMembership.NotAdded, session.myLibrary.membership(track(3, 1), albumId(3)), whenever)
            assertEquals(MyLibraryMembership.Partial, session.myLibrary.membership(album3), whenever)
            assertEquals(listOf(albumId(3)), session.library().albumIds(), whenever)
        }
        check(first, "at once, offline")
        val second = session(env, server).also { it.setOnline(false) }
        check(second, "after an offline relaunch")
        assertEquals(0, server.count("removeFromDulcetLibrary"))

        second.setOnline(true)
        second.reader.connect()
        second.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf(mapOf("id" to song(3, 1), "albumSongs" to "true", "removedAgo" to "0")), server.requests.filter { it.endpoint == "removeFromDulcetLibrary" }.map { it.parameters })
        assertEquals(setOf("song" to song(3, 0), "song" to song(3, 2)), server.members.map { it.kind to it.id }.toSet())
        check(second, "after the reconnect")
        assertEquals(0L, second.favourites.pendingCount())

        // A song in by itself AND through its album leaves as well.
        server.serverAdd("album", albumId(5))
        server.serverAdd("song", song(5, 0))
        second.myLibrary.refresh()
        second.myLibrary.remove(track(5, 0))
        advanceUntilIdle()
        assertFalse(song(5, 0) in second.library().songIds())
        assertTrue(song(5, 1) in second.library().songIds())
    }

    /**
     * Another device takes one song out, and a list or the album's page says so here before the library is
     * read. The files of the album's other songs must stay, and only that one be released, after the read.
     */
    @Test
    fun aSongTakenOutElsewhereReleasesNoDownloadOfTheOthers() = sessionTest { env ->
        for ((album, look) in listOf(3 to LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), 5 to LibraryQuery.Album(albumId(5)))) {
            val server = albumSongsServer()
            server.inner.base.playlists = emptyList()
            server.serverAdd("album", albumId(album))
            val session = online(session(env, server))
            session.myLibrary.refresh()
            // Downloads are planned completely only once the playlists are known too.
            session.reader.open(LibraryQuery.Playlists, Recorder(server.inner))
            advanceUntilIdle()
            val all = setOf(song(album, 0), song(album, 1), song(album, 2))
            fun projected() = OfflineLibraryProjection(env.database.database).members(SessionEnv.BINDING.serverId, true, 0, 0)
                .let { (members, complete) -> members.map { it.request.identity.rawId }.toSet() to complete }
            assertEquals(all to true, projected())

            server.request("removeFromDulcetLibrary", mapOf("id" to song(album, 1), "albumSongs" to "true"))
            val seen = mutableListOf<Pair<Set<String>, Boolean>>()
            session.myLibrary.addChangeListener { seen += projected() }
            session.reader.open(look, Recorder(server.inner))
            advanceUntilIdle()
            assertEquals((all - song(album, 1)) to true, projected(), "the look alone brought the library up to date")
            assertTrue(seen.none { (songs, complete) -> complete && !songs.containsAll(all - song(album, 1)) }, "never a complete library without them: $seen")

            // An album page that no longer has a song releases nothing by itself either.
            server.serverAdd("album", albumId(7))
            session.myLibrary.refresh()
            server.inner.base.albums.first { it.id == albumId(7) }.songs.removeAt(0)
            session.reader.open(LibraryQuery.Album(albumId(7)), Recorder(server.inner))
            advanceUntilIdle()
            assertFalse(projected().second, "until the library itself was read")
            session.myLibrary.refresh()
            assertTrue(projected().second)
        }
    }

    @Test
    fun aListThatKeepsDenyingAHeldAlbumStartsOneRead() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        server.flagsLists = false
        val reads = server.count("getDulcetLibrary")
        repeat(3) {
            session.reader.open(LibraryQuery.Album(albumId(3)), Recorder(server.inner))
            advanceUntilIdle()
        }
        assertEquals(1, server.count("getDulcetLibrary") - reads)
        assertEquals(MyLibraryMembership.Added, session.myLibrary.membership(album3))
    }

    @Test
    fun changesToAnAlbumAndItsSongsWaitingTogetherEndAsTheyLook() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        session.reader.open(LibraryQuery.Album(album5.rawId), Recorder(server.inner))
        advanceUntilIdle()
        suspend fun offline(change: MyLibrary.() -> Unit): Set<String> {
            session.setOnline(false)
            session.myLibrary.change()
            val shown = session.library().songIds().toSet()
            session.setOnline(true)
            session.reader.reconnect()
            testScheduler.advanceUntilIdle()
            assertEquals(0L, session.favourites.pendingCount())
            assertEquals(shown, session.library().songIds().toSet())
            val held = server.members.flatMap { m -> if (m.kind == "album") server.inner.base.albums.first { it.id == m.id }.songs else listOf(m.id) }.toSet()
            assertEquals(shown, held, "the server ends where the device was")
            return shown
        }
        val three = setOf(song(3, 0), song(3, 1), song(3, 2))
        assertEquals(three, offline { remove(track(3, 0)); add(album3) }, "adding the album again takes the song's removal back")
        assertEquals(three + song(5, 1) + song(5, 2), offline { add(album5); remove(track(5, 0)) }, "an album added without one song")
        assertEquals(setOf(song(3, 2), song(5, 1), song(5, 2)), offline { remove(album3); add(track(3, 2)) }, "one song kept of an album removed")
        assertEquals(setOf(song(3, 2)), offline { remove(album5); add(track(5, 1)); remove(album5) }, "a song put back leaves with its album after all")
        assertEquals(emptySet(), offline { remove(album3) }, "an album leaves with what was left of it")
    }

    @Test
    fun aScanThatAddsOrSwapsASongOfAnAddedAlbumIsNoticed() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        val clock = server.clock
        val songs = server.inner.base.albums.first { it.id == albumId(3) }.songs

        songs += "scanned-1"
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        assertEquals(setOf(song(3, 0), song(3, 1), song(3, 2), "scanned-1"), session.library().songIds().toSet())

        songs[0] = "scanned-2"
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        assertEquals(setOf("scanned-1", "scanned-2", song(3, 1), song(3, 2)), session.library().songIds().toSet(), "as many as before, but another one")
        assertEquals(clock, server.clock, "the scans moved no clock")
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())

        // An addition elsewhere in the same breath as a swap must not hide the swap.
        songs[1] = "scanned-3"
        server.serverAdd("song", song(7, 0))
        session.myLibrary.refresh()
        assertEquals(setOf("scanned-1", "scanned-2", "scanned-3", song(3, 2), song(7, 0)), session.library().songIds().toSet())

        // Retagged into an album nobody added: one read settles what is still cached under the added one.
        songs -= "scanned-3"
        server.inner.base.albums.first { it.id == albumId(8) }.songs += "scanned-3"
        assertTrue("scanned-3" in env.downloadable())
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        assertFalse("scanned-3" in env.downloadable())
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh(), "and the next one finds nothing to do")
    }

    @Test
    fun everyItemSaysWhenItWasAddedAndRecentlyAddedFollowsIt() = sessionTest { env ->
        val server = albumSongsServer()
        fun at(kind: String, id: String, millis: Long) { server.serverAdd(kind, id); server.members[server.members.lastIndex] = server.members.last().copy(addedAt = millis) }
        at("album", albumId(3), 5_000_000)
        at("song", song(7, 0), 3_000_000)
        val session = online(session(env, server))
        session.myLibrary.refresh()
        fun MyLibrarySnapshot.times() = albums.map { it.record.rawId to it.addedAt }
        assertEquals(listOf<Pair<String, Long?>>(albumId(3) to 5_000_000, albumId(7) to 3_000_000), session.library().times())
        assertEquals(listOf<Long?>(5_000_000, 5_000_000, 5_000_000, 3_000_000), session.library().songs.map { it.addedAt })
        assertEquals(5_000_000L, session.library().artists.maxOf { it.addedAt!! })

        // Read later, added earlier: it stands where its time says, not on top.
        at("album", albumId(8), 4_000_000)
        session.myLibrary.refresh()
        assertEquals(listOf(albumId(3), albumId(8), albumId(7)), session.library().albumIds())

        // Added offline: the device's time, through the relaunch, until a read brings the server's.
        // The person adds it from its page, so the device has its details.
        session.reader.open(LibraryQuery.Album(album5.rawId), Recorder(server.inner))
        advanceUntilIdle()
        session.setOnline(false)
        env.clock.now = 6_000_000
        session.myLibrary.add(album5)
        env.clock.now = 7_000_000
        val relaunched = session(env, server).also { it.setOnline(false) }
        assertEquals(albumId(5) to 6_000_000L, relaunched.library().times().first())
        relaunched.setOnline(true)
        relaunched.reader.connect()
        relaunched.reader.reconnect()
        advanceUntilIdle()
        relaunched.myLibrary.refresh()
        val servers = server.members.first { it.id == albumId(5) }.addedAt
        assertTrue(servers != 6_000_000L, "the server's clock is another one, so this can tell them apart")
        assertEquals(servers, relaunched.library().times().toMap()[albumId(5)])
        assertTrue(relaunched.library().songs.filter { it.record.albumRawId == albumId(5) }.let { rows -> rows.size == 3 && rows.all { it.addedAt == servers } })
    }

    @Test
    fun anOlderServerGivesNoTimesAndNoneIsGuessed() = sessionTest { env ->
        val server = DulcetLibraryTestServer(SessionTestServer())
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        // The person adds it from its page, so the device has its details.
        session.reader.open(LibraryQuery.Album(album5.rawId), Recorder(server.inner))
        advanceUntilIdle()
        session.myLibrary.add(album5)
        assertEquals(listOf(null, null), session.library().albums.map { it.addedAt }, "waiting")
        advanceUntilIdle()
        assertEquals(listOf(null, null), session.library().albums.map { it.addedAt }, "acknowledged")
    }

    @Test
    fun aServerThatGainsVersionThreeIsReadOnceMoreAndOlderOnesStayAsTheyWere() = sessionTest { env ->
        val server = albumSongsServer().apply { advertisedVersions = listOf(1, 2) }
        server.serverAdd("album", albumId(3))
        val before = online(session(env, server))
        before.myLibrary.refresh()
        assertEquals(emptyList(), before.library().songIds())
        assertTrue(server.requests.none { "albumSongs" in it.parameters })

        server.advertisedVersions = listOf(1, 2, 3)
        val after = online(session(env, server))
        assertIs<MyLibraryRefreshOutcome.Full>(after.myLibrary.refresh())
        assertEquals(3, after.library().songs.size, "the clock stood still, and the songs are here")
    }

    // ---- Library shows (dulcetLibrary v2) ---------------------------------------------------------

    @Test
    fun versionOneServerKeepsCanChooseShowsFalseAndAnswersUnchanged() = sessionTest { env ->
        val server = DulcetLibraryTestServer().apply { advertisedVersions = listOf(1) }
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        val snap = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertEquals(MyLibraryAvailability.Available, snap.availability)
        assertFalse(snap.canChooseShows)
        assertFalse(snap.showsEverything)
        assertEquals(listOf(albumId(3)), snap.albumIds())
        assertFalse(session.myLibrary.setShowsEverything(true))
        assertEquals(0, server.count("setDulcetLibraryShows"))
    }

    @Test
    fun theServersNumbersComeWithTheLibraryAndWithEveryLaterLook() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        fun totals() = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).serverTotals
        assertNull(totals(), "a server that does not say")

        server.serverTotals = """{"artistCount":789,"albumCount":4458,"songCount":44051,"genreCount":585,"playlistCount":3}"""
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
        assertEquals(ServerLibraryTotals(789, 4458, 44051, 585, 3), totals(), "though nothing in the person's own library changed")

        server.serverTotals = """{"artistCount":789,"albumCount":4458}"""
        session.myLibrary.refresh()
        assertNull(totals(), "half an answer is none")
    }

    @Test
    fun showsEverythingChangeOnAnotherDeviceArrivesThroughTheClockWithNoItemChanges() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val session = online(session(env, server, config = MyLibraryConfig(sinceSlackMillis = 0)))
        assertIs<MyLibraryRefreshOutcome.Full>(session.myLibrary.refresh())
        val initial = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertTrue(initial.canChooseShows)
        assertFalse(initial.showsEverything)
        assertEquals(listOf(albumId(3)), initial.albumIds())

        // Another device flips shows=everything (moves the clock, adds/removes nothing).
        server.serverSetShows("everything", moveClock = true)
        val incremental = assertIs<MyLibraryRefreshOutcome.Incremental>(session.myLibrary.refresh())
        assertEquals(0, incremental.added)
        val after = session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertTrue(after.showsEverything)
        assertTrue(after.canChooseShows)
        assertEquals(listOf(albumId(3)), after.albumIds())

        // Even on an unchanged-clock probe, reading the page updates shows if the server value differs.
        server.serverSetShows("added", moveClock = false)
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
        assertFalse(session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).showsEverything)
        assertEquals(listOf(albumId(3)), session.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).albumIds())
    }

    @Test
    fun offlineLaunchKeepsShowsEverythingAndRefusesWritesWithoutQueueing() = sessionTest { env ->
        val server = DulcetLibraryTestServer()
        server.serverAdd("album", albumId(3))
        val first = online(session(env, server))
        first.myLibrary.refresh()
        var notifications = 0
        first.myLibrary.addChangeListener { notifications += 1 }
        assertTrue(first.myLibrary.setShowsEverything(true))
        assertTrue(notifications >= 1)
        assertEquals(1, server.count("setDulcetLibraryShows"))
        assertTrue(first.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).showsEverything)

        // Failed send returns false and leaves stored value untouched.
        server.inner.failWithCode["setDulcetLibraryShows"] = 0
        assertFalse(first.myLibrary.setShowsEverything(false))
        assertTrue(first.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).showsEverything)
        server.inner.failWithCode.remove("setDulcetLibraryShows")

        // Offline relaunch reads the persisted setting at once, before any network call.
        val offline = session(env, server).also { it.setOnline(false) }
        val countBefore = server.requests.size
        val snap = offline.myLibrary.snapshot(MyLibrarySort.RecentlyAdded)
        assertTrue(snap.showsEverything)
        assertTrue(snap.canChooseShows)
        assertEquals(listOf(albumId(3)), snap.albumIds())
        assertEquals(countBefore, server.requests.size)

        // Changing shows offline returns false and never enqueues in the mutation outbox.
        assertFalse(offline.myLibrary.setShowsEverything(false))
        assertEquals(countBefore, server.requests.size)
        assertTrue(env.database.database.protectedReservedDataQueries.selectPendingMutations(SessionEnv.BINDING.serverId).executeAsList().isEmpty())
        assertTrue(offline.myLibrary.snapshot(MyLibrarySort.RecentlyAdded).showsEverything)

        // Membership and outbox still work identically while showsEverything is enabled.
        offline.myLibrary.add(album5)
        assertEquals(MyLibraryMembership.Added, offline.myLibrary.membership(album5))
        assertEquals(1, env.database.database.protectedReservedDataQueries.selectPendingMutations(SessionEnv.BINDING.serverId).executeAsList().size)
    }

    @Test
    fun removingASongAlsoChecksArtistsChangedElsewhere() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("artist", "artist-2")
        server.serverAdd("song", song(3, 1))
        val session = online(session(env, server))
        session.myLibrary.refresh()
        server.serverRemove("artist", "artist-2")
        server.serverAdd("artist", "artist-1")
        session.myLibrary.remove(track(3, 1))
        advanceUntilIdle()
        assertEquals(listOf("artist-1"), session.library().artists.filter { it.explicitlyAdded }.map { it.record.rawId })
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
    }

    /**
     * Downloaded-album rechecks, missing artist pictures and full-catalog Songs walks wait for an
     * unmetered network; a stamp-less server skips periodic album rechecks; and removing one song
     * avoids a full library re-read when the incremental read accounts for all members.
     */
    @Test
    fun bulkWalksWaitForUnmeteredNetworkAndSingleSongRemovalAvoidsFullRead() = sessionTest { env ->
        val server = albumSongsServer()
        server.serverAdd("album", albumId(3))
        val session = session(env, server, downloads = CountingDownloads(setOf(song(3, 0))))
        session.reader.setNetworkConstrained(true)
        online(session)
        session.myLibrary.refresh()
        advanceUntilIdle()
        assertEquals(0, server.count("getArtists"), "artist pictures wait for an unmetered network")

        // A person who sorts Songs gets them all sorted, on a metered network too.
        val songsHandle = session.reader.open(LibraryQuery.Songs(sort = "artist"), Recorder(server.inner))
        advanceUntilIdle()
        assertTrue(
            server.requests.any { it.endpoint == "search3" && it.parameters["songOffset"] == "${session.reader.config.wholeSongsLimit}" },
            "a chosen order needs the whole list",
        )
        songsHandle.close()

        // An epoch change while metered defers recheckDownloadedAlbums until unmetered.
        server.inner.base.lastScan = "2026-09-25T10:00:00Z"
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(0, server.count("getAlbum"), "downloaded-album recheck waits for an unmetered network")

        session.reader.setNetworkConstrained(false)
        advanceUntilIdle()
        assertEquals(1, server.count("getAlbum"), "owed downloaded-album recheck runs once unmetered")
        assertEquals(1, server.count("getArtists"), "artist pictures run once unmetered")

        // A server without lastScan does not recheck downloaded albums on periodic epoch ticks.
        val albumsBeforeNoEpoch = server.count("getAlbum")
        server.inner.base.lastScan = null
        session.reader.refreshEpoch()
        advanceUntilIdle()
        assertEquals(albumsBeforeNoEpoch, server.count("getAlbum"), "stamp-less server skips periodic album recheck")

        // Removing one song updates locally and verifies changes since the previous read without reading everything again.
        server.inner.base.lastScan = "2026-09-25T10:00:00Z"
        val beforeRemove = server.requests.size
        session.myLibrary.remove(track(3, 1))
        advanceUntilIdle()
        val libraryAfter = server.requests.drop(beforeRemove).filter { it.endpoint == "getDulcetLibrary" }
        assertTrue(libraryAfter.isNotEmpty(), "fixture: probe ran after removal")
        assertTrue(libraryAfter.all { it.parameters["size"] == "1" || "since" in it.parameters }, "single-song removal must not trigger a full walk: $libraryAfter")
        assertEquals(setOf(song(3, 0), song(3, 2)), session.library().songIds().toSet())
        assertEquals(MyLibraryRefreshOutcome.Unchanged, session.myLibrary.refresh())
    }
}

/**
 * A downloads source that counts how often a snapshot asks it. The real one reads the whole
 * download table and stats every file on each call, so the call count is the cost a snapshot pays.
 */
private class CountingDownloads(private val tracks: Set<String>) : DownloadedTrackSource {
    var calls = 0
        private set

    fun reset() {
        calls = 0
    }

    override fun downloadedTrackRawIds(serverId: String): Set<String> {
        calls += 1
        return tracks
    }

    override fun localTrackRawIds(serverId: String): Set<String> {
        calls += 1
        return tracks
    }

    /** Both sets come from the one pass this counts, as the real source's override does. */
    override fun trackSets(serverId: String): DownloadedTrackSets {
        calls += 1
        return DownloadedTrackSets(tracks, tracks)
    }
}

