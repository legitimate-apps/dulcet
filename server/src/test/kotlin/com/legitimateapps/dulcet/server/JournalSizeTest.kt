package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.Journal
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The journal holds one row per entity, not the history of every scan, and shrinking it costs no client its place. */
class JournalSizeTest {
    private fun Db.source(id: Int) = write { execute("INSERT INTO music_folder VALUES(?,?,?)", id, "Generated $id", "generated-$id") }
    private fun Db.rows() = read { long("SELECT COUNT(*) FROM api_journal") }

    @Test fun aLaterChangeReplacesTheEntitysEarlierRow() {
        Db.temporary().use { db ->
            val journal = Journal(db, createTempDirectory("journal-replace"))
            db.source(1); db.source(2)
            val cursor = journal.cursor("user", "source")
            val rows = db.rows()
            repeat(50) { db.write { execute("INSERT INTO api_journal(type,id,op,at) VALUES('source','1','upsert',?)", System.currentTimeMillis()) } }
            assertEquals(rows, db.rows())
            assertEquals(journal.head(), db.read { long("SELECT MAX(seq) FROM api_journal WHERE type='source' AND id='1'") })
            assertEquals(1L, db.read { long("SELECT COUNT(*) FROM api_journal WHERE type='source' AND id='2'") }, "an entity that did not change keeps its row")
            assertEquals(1L, db.read { long("SELECT COUNT(*) FROM api_journal WHERE seq>? AND type='source'", journal.decodeCursor("user", "source", cursor)) })
            assertEquals(0L, db.read { long("SELECT COUNT(*) FROM api_journal_visibility v WHERE NOT EXISTS(SELECT 1 FROM api_journal j WHERE j.seq=v.seq)") })
        }
    }

    /**
     * Every song a scan writes also adds a row for its one music folder. Matching all the new ones
     * with all the old ones took a minute at this size and hours for a library's worth.
     */
    @Test fun oneEntityChangedThousandsOfTimesByTwoScansCostsNoMoreThanOnce() {
        Db.temporary().use { db ->
            Journal(db, createTempDirectory("journal-repeats"))
            db.source(1)
            fun scan() = db.write {
                execute("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<8000)
                    INSERT INTO api_journal(type,id,op,at) SELECT 'source','1','upsert',? FROM n""", System.currentTimeMillis())
            }
            scan()
            val took = measureTime { scan() }
            assertEquals(8000L, db.rows(), "the first scan's rows are all superseded")
            assertTrue(took < 10.seconds, "the second scan's commit took $took")
        }
    }

    @Test fun anOvergrownJournalIsMadeAgainWithoutMovingAnyCursorOrRevision() {
        val folder = createTempDirectory("journal-overgrown")
        val file = folder.resolve("dulcet.db")
        val cursor: String; val head: Long; val revision: String; val instance: String; val before: Long
        Db.open(file).use { db ->
            val journal = Journal(db, folder)
            db.source(1); db.source(2)
            db.write { execute("INSERT INTO api_journal(type,id,user_id,op,at) VALUES('itemState','song','user','upsert',1)") }
            cursor = journal.cursor("user", "itemState,source")
            // One commit keeps all its rows, as every commit once did.
            db.write {
                execute("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<150000)
                    INSERT INTO api_journal(type,id,op,at) SELECT 'source',CAST(1+i%2 AS TEXT),'upsert',? FROM n""", System.currentTimeMillis())
            }
            assertTrue(db.rows() > 150_000)
            head = journal.head(); revision = journal.revision("source", "1"); instance = journal.instanceId
            db.read { long("SELECT 1") }
        }
        before = Files.size(file)
        Db.open(file).use { db ->
            val journal = Journal(db, folder)
            assertEquals(db.read { long("SELECT COUNT(*) FROM api_revision WHERE seq IN (SELECT seq FROM api_journal)") }, db.rows())
            assertTrue(db.rows() < 20, "one row per entity: ${db.rows()}")
            assertTrue(Files.size(file) < before / 4, "the file went from $before to ${Files.size(file)}")
            assertEquals(instance, journal.instanceId, "a new timeline would make every client start over")
            assertEquals(head, journal.head())
            assertEquals(revision, journal.revision("source", "1"))
            val position = journal.decodeCursor("user", "itemState,source", cursor)
            assertEquals(2L, db.read { long("SELECT COUNT(*) FROM api_journal WHERE seq>?", position) }, "both sources changed since the cursor")
            assertEquals("[\"1\"]", db.read { string("SELECT v.source_ids FROM api_journal j JOIN api_journal_visibility v ON v.seq=j.seq WHERE j.type='source' AND j.id='1'") })
            // Recording goes on exactly as before.
            db.source(3)
            assertEquals(head + 1, journal.head())
            assertTrue(journal.revision("source", "3").endsWith("_${head + 1}"))
            assertEquals("ok", db.read { string("PRAGMA integrity_check") })
        }
    }
}
