package com.legitimateapps.dulcet.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import java.sql.Statement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AtmosMigrationTest {
    @Test fun upgradingV16PreservesEverySongAndDefaultsAtmosToFalse() {
        val path = Files.createTempFile("dulcet-atmos-", ".db")
        try {
            Files.copy(Path.of("../tools/migration-fixtures/v16/database.db"), path, StandardCopyOption.REPLACE_EXISTING)
            val ids = listOf("one", "two")
            val before = DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
                connection.createStatement().use { sql ->
                    // v16 has only identity placeholders in cache_track and no mirror tracks.
                    for (id in ids) {
                        sql.execute("""INSERT INTO track(server_id, raw_id, title, normalized_title, normalized_album_title,
                            duration_milliseconds, source_container, content_key, valid_from_generation)
                            VALUES ('server', '$id', '$id', '$id', '', 60000, 'flac', 'key-$id', 42)""")
                        sql.execute("""INSERT INTO cache_track(server_id, raw_id, title, normalized_title, normalized_album_title,
                            duration_milliseconds, source_container, issue_seq, last_access_wall)
                            VALUES ('server', '$id', '$id', '$id', '', 60000, 'flac', 1, 100)""")
                    }
                    sql.songs()
                }
            }
            val store = DulcetDriverFactory(path.toString()).openDulcetDatabase()
            try {
                assertEquals(DULCET_SCHEMA_VERSION, store.metadata().schemaVersion)
                assertEquals(42L, store.metadata().committedGeneration)
                for (id in ids) {
                    val result = LocalLibrarySearch(store).search("server", id).single()
                    assertEquals(id, result.id.rawId)
                    assertEquals(false, result.atmos)
                }
            } finally { store.close() }

            DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
                connection.createStatement().use { sql ->
                    val after = sql.songs()
                    for ((table, rows) in before) {
                        assertTrue(rows.size >= 2)
                        val added = mapOf("atmos" to "0", "track_gain_db" to null, "track_peak" to null) +
                            if (table == "cache_track") mapOf("genre" to null, "added" to null) else emptyMap()
                        assertEquals(rows.map { it + added }, after.getValue(table), table)
                    }
                }
            }
            // Check the public cache read on a second open, after comparing all stored columns.
            val reopened = DulcetDriverFactory(path.toString()).openDulcetDatabase()
            try {
                val cache = SeenCacheStore(reopened, SeenCacheWallClock { 200L })
                    .bind(CacheBinding("server", "https://music.example", "listener"))
                for (id in ids) assertEquals(false, cache.track(id)?.record?.atmos)
            } finally { reopened.close() }
            assertTrue(Files.isRegularFile(Path.of("src/commonMain/sqldelight/databases/17.db")))
            assertTrue(Files.isRegularFile(Path.of("../tools/migration-fixtures/v17/database.db")))
        } finally { Files.deleteIfExists(path) }
    }

    private fun Statement.songs() = listOf("track", "cache_track").associateWith { table ->
        executeQuery("SELECT * FROM $table ORDER BY server_id, raw_id, rowid").use { rows ->
            val names = (1..rows.metaData.columnCount).map { rows.metaData.getColumnName(it) }
            buildList {
                while (rows.next()) add(names.associateWith { rows.getString(it) })
            }
        }
    }
}
