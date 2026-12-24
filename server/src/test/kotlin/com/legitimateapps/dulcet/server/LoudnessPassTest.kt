package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class LoudnessPassTest {
    @Test fun measurementBatchesKeepIncrementalVisibility() {
        Fixtures.context(Files.createTempDirectory("batch")).use { ctx ->
            repeat(4) { Fixtures.track(ctx.config.musicFolder.resolve("$it.flac"), tags = mapOf("album" to "Record")) }
            ctx.scanner.scan()
            val head = ctx.journal.head()
            val statements = mutableListOf<String>()
            var writes = 0
            var depth = 0
            ctx.db.workObserver = object : Db.WorkObserver {
                override fun statement(sql: String) { statements.add(sql) }
                // ApiEvents performs nested maintenance in the same lock hold.
                override fun transaction(write: Boolean) { if (depth++ == 0 && write) writes++ }
                override fun transactionFinished(write: Boolean, nanos: Long) { depth-- }
            }
            assertEquals(4, Loudness(ctx.db, ctx.config).runPass())
            ctx.db.workObserver = null
            assertFalse(statements.any { "api_live_visibility" in it })
            assertTrue(writes <= 2, "writes=$writes")
            assertEquals(4L, ctx.db.read {
                long("""SELECT count(distinct j.id) FROM api_journal j JOIN api_journal_visibility v USING(seq)
                    JOIN track t ON t.id=j.id JOIN api_revision r ON r.id=j.id AND r.type=j.type AND r.seq=j.seq
                    WHERE j.seq>? AND j.type='track' AND j.op='upsert' AND v.source_ids=json_array(CAST(t.folder_id AS TEXT))""", head)
            })
        }
    }

    @Test fun existingCursorReceivesOnlyVisibleMeasurements() = testApplication {
        val ctx = Fixtures.context(Files.createTempDirectory("sync-loudness"))
        Fixtures.track(ctx.config.musicFolder.resolve("one.flac"))
        ctx.scanner.scan()
        val allowed = ctx.users.create("allowed", "password", false)
        val denied = ctx.users.create("denied", "password", false)
        ctx.db.write { execute("INSERT INTO api_user_access(user_id,source_ids) VALUES(?,'[]')", denied.id) }
        val reader = ctx.apiAuth.bootstrapPersonal(allowed, setOf("catalog:read"))
        val blocked = ctx.apiAuth.bootstrapPersonal(denied, setOf("catalog:read"))
        application { dulcetModule(ctx) }
        suspend fun feed(token: String, query: String): JsonObject {
            val response = client.get("/dulcet/v1/sync/changes?types=track&$query") { bearerAuth(token) }
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject
        }
        val cursor = feed(reader, "start=now").getValue("nextCursor").jsonPrimitive.content
        val hidden = feed(blocked, "start=now").getValue("nextCursor").jsonPrimitive.content
        Loudness(ctx.db, ctx.config).use { assertEquals(1, it.runPass()) }
        val changes = feed(reader, "cursor=$cursor").getValue("changes").jsonArray
        val item = changes.single().jsonObject.getValue("resource").jsonObject
        assertEquals(4, item.getValue("loudness").jsonObject.size)
        assertTrue(feed(blocked, "cursor=$hidden").getValue("changes").jsonArray.isEmpty())
    }

    @Test fun missingFileBacksOffThenCompletesAlbumWithoutScan() {
        Fixtures.context(Files.createTempDirectory("retry")).use { ctx ->
            val file = ctx.config.musicFolder.resolve("song.flac")
            Fixtures.track(file)
            ctx.scanner.scan()
            val hidden = Files.move(file, file.resolveSibling("missing"))
            var now = 1000L
            fun pass() = Loudness(ctx.db, ctx.config, clock = { now }).runPass()
            assertEquals(0, pass())
            Files.move(hidden, file)
            assertEquals(0, pass())
            now += 120_000
            assertEquals(1, pass())
            assertEquals(1L, ctx.db.read { long("SELECT count(measured_album_gain) FROM track") })
        }
    }

    @Test fun pendingRetryWakesItself() {
        Fixtures.context(Files.createTempDirectory("wake")).use { ctx ->
            val file = ctx.config.musicFolder.resolve("song.flac")
            Fixtures.track(file)
            ctx.scanner.scan()
            val hidden = Files.move(file, file.resolveSibling("missing"))
            Loudness(ctx.db, ctx.config).use { assertEquals(0, it.runPass()) }
            Files.move(hidden, file)
            ctx.db.write { execute("UPDATE loudness_retry SET due=?", System.currentTimeMillis() + 500) }
            Loudness(ctx.db, ctx.config).use { pass ->
                pass.request()
                val deadline = System.nanoTime() + 10_000_000_000
                while (ctx.db.read { long("SELECT count(measured_album_gain) FROM track") } == 0L) {
                    assertTrue(System.nanoTime() < deadline)
                    Thread.sleep(50)
                }
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
            }
        }
    }

    @Test fun damagedSongsGetTheirLevelAfterTheStrictTriesAndHalfSongsNever() {
        Fixtures.context(Files.createTempDirectory("damaged")).use { ctx ->
            for (suffix in listOf("flac", "mp3")) {
                val clean = ctx.config.musicFolder.resolve("clean.$suffix")
                Fixtures.track(clean, seconds = 20.0)
                val data = Files.readAllBytes(clean)
                Files.write(clean.resolveSibling("half.$suffix"), data.copyOf(data.size / 2))
                data.fill(0, data.size / 2, data.size / 2 + 3000)
                Files.write(clean.resolveSibling("damaged.$suffix"), data)
            }
            ctx.scanner.scan()
            var now = 1000L
            fun measured() = ctx.db.read {
                query("SELECT path,measured_track_gain,measured_track_peak FROM track WHERE measured_track_gain IS NOT NULL") {
                    it.string("path") to (it.double("measured_track_gain") to it.double("measured_track_peak"))
                }
            }.toMap()
            Loudness(ctx.db, ctx.config, clock = { now }).use { pass ->
                repeat(3) {
                    pass.runPass()
                    assertEquals(setOf("clean.flac", "clean.mp3"), measured().keys)
                    now += 120_000
                }
                assertEquals(0, pass.runPass())
                now += 8 * 3_600_000L
                assertEquals(2, pass.runPass())
            }
            val levels = measured()
            assertEquals(setOf("clean.flac", "clean.mp3", "damaged.flac", "damaged.mp3"), levels.keys)
            for (suffix in listOf("flac", "mp3")) {
                val clean = levels.getValue("clean.$suffix")
                val damaged = levels.getValue("damaged.$suffix")
                assertEquals(clean.first, damaged.first, 0.2)
                // A FLAC frame that fails its checksum must be dropped: decoded, it is noise that peaks near 1.
                // MP3 has no such checksum, and the frames beside a gap decode wrongly, so only its level is sure.
                if (suffix == "flac") assertEquals(clean.second, damaged.second, 0.02)
            }
        }
    }

    @Test fun unavailableExecutorDoesNotPenalizeUnattemptedSongs() {
        Fixtures.context(Files.createTempDirectory("rejected")).use { ctx ->
            Fixtures.track(ctx.config.musicFolder.resolve("song.flac"))
            ctx.scanner.scan()
            Loudness(ctx.db, ctx.config).use { pass ->
                pass.decoder.close() // Reject submissions as a saturated pool would.
                pass.runPass()
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
            }
        }
    }

    @Test fun exceptionalWorkerCannotLeaveSiblingRunning() {
        val ready = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        assertFails {
            joinedWorkers(2) { i ->
                if (i == 0) {
                    ready.await()
                    error("failed query")
                }
                ready.countDown()
                try { Thread.sleep(150) } catch (_: InterruptedException) { Thread.sleep(150) }
                finished.set(true)
                0
            }
        }
        assertTrue(finished.get())
    }
}
