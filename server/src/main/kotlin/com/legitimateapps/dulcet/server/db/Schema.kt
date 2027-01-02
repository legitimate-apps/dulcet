package com.legitimateapps.dulcet.server.db

import com.legitimateapps.dulcet.server.catalogSortKey
import com.legitimateapps.dulcet.server.v1.Journal
import java.time.Instant

/**
 * Forward-only migrations keyed by `PRAGMA user_version`. Catalog tables (track, album, artist and
 * their joins) are derived from the files and can be rebuilt by a full scan; user tables
 * (annotation, library_item, playlist*, user) are not, so they never cascade from catalog rows: an
 * item that disappears and comes back keeps its stars, ratings, play counts and membership.
 */
object Schema {
    internal const val VERSION = 17

    private val migrations: List<String> = listOf(
        """
        CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);

        CREATE TABLE music_folder (
            id INTEGER PRIMARY KEY,
            name TEXT NOT NULL,
            path TEXT NOT NULL
        );

        CREATE TABLE track (
            id TEXT PRIMARY KEY,
            path TEXT NOT NULL UNIQUE,
            folder_id INTEGER NOT NULL,
            parent_dir TEXT NOT NULL,
            mtime INTEGER NOT NULL,
            size INTEGER NOT NULL,
            title TEXT NOT NULL,
            sort_title TEXT,
            album TEXT NOT NULL,
            album_id TEXT NOT NULL,
            artist TEXT NOT NULL,
            artist_id TEXT NOT NULL,
            album_artist TEXT NOT NULL,
            album_artist_id TEXT NOT NULL,
            track_no INTEGER,
            disc_no INTEGER,
            disc_subtitle TEXT,
            year INTEGER,
            release_date TEXT,
            genre TEXT,
            duration REAL NOT NULL,
            bitrate INTEGER NOT NULL,
            sample_rate INTEGER,
            channels INTEGER,
            bit_depth INTEGER,
            codec TEXT,
            suffix TEXT NOT NULL,
            content_type TEXT NOT NULL,
            compilation INTEGER NOT NULL DEFAULT 0,
            mbz_track_id TEXT,
            mbz_recording_id TEXT,
            mbz_album_id TEXT,
            mbz_artist_id TEXT,
            mbz_album_artist_id TEXT,
            has_embedded_art INTEGER NOT NULL DEFAULT 0,
            lyrics_sidecar TEXT,
            embedded_lyrics TEXT,
            comment TEXT,
            bpm INTEGER,
            rg_track_gain REAL,
            rg_track_peak REAL,
            rg_album_gain REAL,
            rg_album_peak REAL,
            created INTEGER NOT NULL,
            updated INTEGER NOT NULL,
            search TEXT NOT NULL
        );
        CREATE INDEX track_album ON track(album_id, disc_no, track_no);
        CREATE INDEX track_by_artist ON track(artist_id);
        CREATE INDEX track_mbz ON track(mbz_recording_id);

        CREATE TABLE track_artist (
            track_id TEXT NOT NULL,
            role TEXT NOT NULL,
            artist_id TEXT NOT NULL,
            name TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY (track_id, role, artist_id)
        );
        CREATE INDEX track_artist_artist ON track_artist(artist_id, role);

        CREATE TABLE track_genre (
            track_id TEXT NOT NULL,
            genre TEXT NOT NULL,
            PRIMARY KEY (track_id, genre)
        );

        CREATE TABLE album (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            sort_name TEXT NOT NULL,
            album_artist TEXT NOT NULL,
            artist_id TEXT NOT NULL,
            year INTEGER,
            genre TEXT,
            compilation INTEGER NOT NULL,
            song_count INTEGER NOT NULL,
            duration REAL NOT NULL,
            size INTEGER NOT NULL,
            created INTEGER NOT NULL,
            mbz_album_id TEXT,
            art_track_id TEXT,
            folder_art TEXT,
            search TEXT NOT NULL
        );

        CREATE TABLE album_artist (
            album_id TEXT NOT NULL,
            artist_id TEXT NOT NULL,
            name TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY (album_id, artist_id)
        );
        CREATE INDEX album_artist_artist ON album_artist(artist_id);

        CREATE TABLE artist (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            sort_name TEXT NOT NULL,
            mbz_artist_id TEXT,
            album_count INTEGER NOT NULL,
            song_count INTEGER NOT NULL,
            search TEXT NOT NULL
        );

        CREATE TABLE user (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL UNIQUE COLLATE NOCASE,
            password_enc BLOB NOT NULL,
            is_admin INTEGER NOT NULL DEFAULT 0,
            created INTEGER NOT NULL
        );

        CREATE TABLE annotation (
            user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,
            item_type TEXT NOT NULL,
            item_id TEXT NOT NULL,
            starred INTEGER,
            rating INTEGER NOT NULL DEFAULT 0,
            play_count INTEGER NOT NULL DEFAULT 0,
            played INTEGER,
            PRIMARY KEY (user_id, item_type, item_id)
        );

        CREATE TABLE library_item (
            user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,
            item_type TEXT NOT NULL,
            item_id TEXT NOT NULL,
            added INTEGER NOT NULL,
            PRIMARY KEY (user_id, item_type, item_id)
        );
        CREATE INDEX library_item_added ON library_item(user_id, item_type, added);

        CREATE TABLE playlist (
            id TEXT PRIMARY KEY,
            owner_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            comment TEXT,
            public INTEGER NOT NULL DEFAULT 0,
            created INTEGER NOT NULL,
            changed INTEGER NOT NULL
        );

        CREATE TABLE playlist_track (
            playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,
            position INTEGER NOT NULL,
            track_id TEXT NOT NULL,
            PRIMARY KEY (playlist_id, position)
        );

        CREATE TABLE lyrics_cache (
            track_id TEXT PRIMARY KEY,
            source TEXT NOT NULL,
            status TEXT NOT NULL,
            synced_lrc TEXT,
            plain TEXT,
            fetched INTEGER NOT NULL
        );

        CREATE TABLE now_playing (
            user_id TEXT NOT NULL,
            client TEXT NOT NULL,
            track_id TEXT NOT NULL,
            at INTEGER NOT NULL,
            PRIMARY KEY (user_id, client)
        );
        """.trimIndent(),
        """
        CREATE TABLE track_identity (path TEXT PRIMARY KEY, track_id TEXT NOT NULL, fingerprint TEXT);
        INSERT INTO track_identity(path, track_id) SELECT path, id FROM track;
        CREATE INDEX track_identity_fingerprint ON track_identity(fingerprint);
        """.trimIndent(),
        "ALTER TABLE track ADD COLUMN mbz_release_group_id TEXT;",
        // Every artist id of a multi-artist tag, so each credit is paired with its own id; rows from earlier scans
        // stay NULL and keep only their first id, which stays with the lead credit alone.
        "ALTER TABLE track ADD COLUMN mbz_artist_ids TEXT; ALTER TABLE track ADD COLUMN mbz_album_artist_ids TEXT;",
        // Catalog browse and scan-status indexes: avoid full table scans and temp-B-tree sorts on large libraries.
        """
        CREATE INDEX IF NOT EXISTS track_title_nocase ON track(title COLLATE NOCASE, id);
        CREATE INDEX IF NOT EXISTS track_folder_parent ON track(folder_id, parent_dir);
        CREATE INDEX IF NOT EXISTS track_id_album_folder ON track(id, album_id, folder_id);
        CREATE INDEX IF NOT EXISTS track_genre_genre ON track_genre(genre, track_id);
        CREATE INDEX IF NOT EXISTS album_sort_name ON album(sort_name COLLATE NOCASE, id);
        CREATE INDEX IF NOT EXISTS album_artist_sort ON album(album_artist COLLATE NOCASE, year, sort_name COLLATE NOCASE, id);
        CREATE INDEX IF NOT EXISTS album_created ON album(created DESC, sort_name COLLATE NOCASE, id);
        CREATE INDEX IF NOT EXISTS artist_sort_name ON artist(sort_name COLLATE NOCASE, id);
        """.trimIndent(),
        // Worldwide listeners per song and per album, derived from the stored popularity answers (SongPopularity), and the
        // indexes the Home shelves read. All of it can be rebuilt.
        """
        CREATE TABLE IF NOT EXISTS track_popularity (track_id TEXT PRIMARY KEY, listeners INTEGER NOT NULL) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS track_popularity_rank ON track_popularity(listeners DESC, track_id);
        CREATE TABLE IF NOT EXISTS album_popularity (album_id TEXT PRIMARY KEY, listeners INTEGER NOT NULL) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS track_album_title ON track(album_id, title);
        CREATE INDEX IF NOT EXISTS track_release_date ON track(release_date, album_id);
        CREATE INDEX IF NOT EXISTS track_hi_res ON track(album_id, folder_id) WHERE bit_depth >= 24 AND sample_rate > 48000;
        """.trimIndent(),
        // When the album behind a MusicBrainz release id first came out in any edition (FirstReleases).
        "CREATE TABLE IF NOT EXISTS album_first_release (mbz_album_id TEXT PRIMARY KEY, released TEXT NOT NULL) WITHOUT ROWID;",
        """
        CREATE TABLE IF NOT EXISTS track_profile(track_id TEXT PRIMARY KEY REFERENCES track(id) ON DELETE CASCADE, profile TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS atmos_file(path TEXT PRIMARY KEY, mtime INTEGER, size INTEGER, artist TEXT, title TEXT, album TEXT,
            duration REAL, bitrate INTEGER, suffix TEXT, content_type TEXT, codec TEXT, channels INTEGER, sample_rate INTEGER, bit_depth INTEGER);
        CREATE TABLE IF NOT EXISTS atmos_copy(track_id TEXT PRIMARY KEY REFERENCES track(id) ON DELETE CASCADE, path TEXT NOT NULL);
        CREATE VIEW IF NOT EXISTS atmos_track AS SELECT track_id FROM atmos_copy UNION ALL
            SELECT track_id FROM track_profile WHERE profile LIKE '%Dolby Atmos%';
        """.trimIndent(),
        // Whether that album is a compilation, whose date says nothing about its songs; null until asked.
        "ALTER TABLE album_first_release ADD COLUMN compilation INTEGER;",
        """
        ALTER TABLE track ADD COLUMN measurement_key TEXT;
        ALTER TABLE track ADD COLUMN measured_track_gain REAL;
        ALTER TABLE track ADD COLUMN measured_track_peak REAL;
        ALTER TABLE track ADD COLUMN measured_album_gain REAL;
        ALTER TABLE track ADD COLUMN measured_album_peak REAL;
        ALTER TABLE track ADD COLUMN loudness_blocks TEXT;
        CREATE INDEX loudness_pending ON track(album_id) WHERE measured_album_gain IS NULL;
        """.trimIndent(),
        """CREATE TABLE IF NOT EXISTS loudness_retry(
            track_id TEXT PRIMARY KEY REFERENCES track(id) ON DELETE CASCADE,
            attempts INTEGER NOT NULL, due INTEGER NOT NULL
        ) WITHOUT ROWID;""",
        """
        CREATE TABLE IF NOT EXISTS lyric_source(id INTEGER PRIMARY KEY, track_id TEXT NOT NULL UNIQUE, stamp TEXT NOT NULL);
        CREATE VIRTUAL TABLE IF NOT EXISTS lyric_index USING fts5(words, lines UNINDEXED);
        """.trimIndent(),
        // The former index cannot prove which track incarnation supplied its text.
        "DELETE FROM lyric_index; DELETE FROM lyric_source;",
        // Give pending files one fresh attempt with final-frame recovery.
        "DELETE FROM loudness_retry;",
    )

    private fun installLyrics(s: Db.Session) = with(s) {
        // Retire text in the catalog transaction. The epoch also fences workers already reading files.
        for ((name, event) in listOf(
            "delete" to "DELETE", "change" to "UPDATE OF id, path, folder_id, lyrics_sidecar, embedded_lyrics",
            "replace" to "INSERT",
        )) {
            val id = if (name == "replace") "NEW.id" else "OLD.id"
            val condition = if (name == "replace") "WHEN EXISTS(SELECT 1 FROM lyric_source WHERE track_id=NEW.id)" else ""
            execute("""CREATE TRIGGER IF NOT EXISTS lyric_$name AFTER $event ON track $condition BEGIN
                DELETE FROM lyric_index WHERE rowid=(SELECT id FROM lyric_source WHERE track_id=$id);
                DELETE FROM lyric_source WHERE track_id=$id;
                INSERT INTO meta(key,value) VALUES('lyric_epoch',hex(randomblob(16)))
                    ON CONFLICT(key) DO UPDATE SET value=excluded.value;
            END""")
        }
    }

    /** Journals a change to the playlists `p` for which [which] holds: for everyone while one is public, otherwise for its maker and members. */
    internal fun playlistChanged(which: String, at: String): String {
        fun rows(person: String, from: String, condition: String) = "SELECT 'playlist',p.id,$person,'upsert',$at FROM $from WHERE $condition AND ($which)"
        return "INSERT INTO api_journal(type,id,user_id,op,at) " + listOf(
            rows("NULL", "playlist p", "p.public=1"),
            rows("p.owner_id", "playlist p", "p.public=0"),
            rows("m.user_id", "playlist p JOIN playlist_member m ON m.playlist_id=p.id", "p.public=0 AND m.user_id<>p.owner_id"),
        ).joinToString(" UNION ALL ")
    }

    /**
     * Schema v16: the people a playlist's maker named. The triggers of earlier versions journalled a private
     * playlist for its maker alone and are created only when missing, so they go here and [installJournal]
     * makes the present ones in the same transaction.
     */
    private fun migratePlaylistMembers(s: Db.Session) = with(s) {
        execute("""CREATE TABLE IF NOT EXISTS playlist_member (
            playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,
            added INTEGER NOT NULL,
            added_by TEXT NOT NULL,
            seen INTEGER,
            PRIMARY KEY (playlist_id, user_id)
        )""")
        execute("CREATE INDEX IF NOT EXISTS playlist_member_user ON playlist_member(user_id, playlist_id)")
        for (table in listOf("playlist", "playlist_track")) for (action in listOf("insert", "update", "delete"))
            execute("DROP TRIGGER IF EXISTS api_${table}_$action")
    }

    /** In `meta` while a playlist's songs are written, all in one transaction: the playlist's own row says once that it changed. */
    internal const val SAVING_PLAYLIST = "api_saving_playlist"

    /** What an administrator set for an account. Made here too, because the account routes make it only after the migration. */
    internal const val USER_ACCESS = """CREATE TABLE IF NOT EXISTS api_user_access(
        user_id TEXT PRIMARY KEY REFERENCES user(id) ON DELETE CASCADE,
        source_ids TEXT,
        permissions TEXT NOT NULL DEFAULT '{}')"""

    /**
     * Schema v16, once: `share` was enough to publish before, so whoever has a public playlist now keeps the say over it as
     * a right of the account, which an administrator can take away like any other. Administrators need nothing stored.
     */
    private fun publishersKeepTheirSay(s: Db.Session) = with(s) {
        execute(USER_ACCESS)
        execute("""INSERT INTO api_user_access(user_id,permissions) SELECT u.id,json_set(COALESCE(a.permissions,'{}'),'$.publishPlaylists',json('true'))
            FROM user u LEFT JOIN api_user_access a ON a.user_id=u.id
            WHERE u.is_admin=0 AND EXISTS(SELECT 1 FROM playlist WHERE owner_id=u.id AND public=1) AND COALESCE(json_extract(a.permissions,'$.share'),1)<>0
            ON CONFLICT(user_id) DO UPDATE SET permissions=excluded.permissions""")
    }

    /**
     * A playlist kept in somebody's library leaves it when they can no longer read it, whichever way that happens, and the
     * library clock moves for everyone whose own playlists became others. Naming somebody never takes a kept row away.
     */
    private fun installPlaylistsInLibraries(s: Db.Session) = with(s) {
        val now = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"
        fun moved(people: String) = "INSERT INTO meta(key,value) SELECT 'library_changed:'||u.id,CAST($now AS TEXT) FROM user u WHERE u.id IN ($people) " +
            "ON CONFLICT(key) DO UPDATE SET value=CAST(MAX(CAST(value AS INTEGER)+1,CAST(excluded.value AS INTEGER)) AS TEXT);"
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_withdrawn AFTER UPDATE OF public ON playlist WHEN OLD.public=1 AND NEW.public=0 BEGIN " +
            "DELETE FROM library_item WHERE item_type='playlist' AND item_id=NEW.id AND user_id<>NEW.owner_id AND user_id NOT IN (SELECT user_id FROM playlist_member WHERE playlist_id=NEW.id); END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_deleted AFTER DELETE ON playlist BEGIN DELETE FROM library_item WHERE item_type='playlist' AND item_id=OLD.id; ${moved("OLD.owner_id")} END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_made AFTER INSERT ON playlist BEGIN ${moved("NEW.owner_id")} END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_named AFTER INSERT ON playlist_member BEGIN ${moved("NEW.user_id")} END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_unnamed AFTER DELETE ON playlist_member BEGIN " +
            "DELETE FROM library_item WHERE item_type='playlist' AND item_id=OLD.playlist_id AND user_id=OLD.user_id AND NOT EXISTS(SELECT 1 FROM playlist WHERE id=OLD.playlist_id AND public=1); ${moved("OLD.user_id")} END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_kept AFTER INSERT ON library_item WHEN NEW.item_type='playlist' BEGIN ${moved("NEW.user_id")} END")
        execute("CREATE TRIGGER IF NOT EXISTS library_playlist_left AFTER DELETE ON library_item WHEN OLD.item_type='playlist' BEGIN ${moved("OLD.user_id")} END")
    }

    private fun installJournal(s: Db.Session) = with(s) {
        execute("CREATE TABLE IF NOT EXISTS api_journal (seq INTEGER PRIMARY KEY AUTOINCREMENT,type TEXT NOT NULL,id TEXT NOT NULL,user_id TEXT,op TEXT NOT NULL,at INTEGER NOT NULL,reason TEXT,replaced_by TEXT,stamp TEXT NOT NULL DEFAULT (lower(hex(randomblob(16)))))")
        execute("CREATE INDEX IF NOT EXISTS api_journal_entity ON api_journal(type,id,user_id,seq)")
        // The trigger maintains revisions transactionally. Backfill only when installing it or
        // its table on a legacy database, rather than grouping retained history on every open.
        val revisionBackfill = long("SELECT COUNT(*) FROM sqlite_master WHERE (type='table' AND name='api_revision') OR (type='trigger' AND name='api_journal_revision')") != 2L
        execute("CREATE TABLE IF NOT EXISTS api_revision(type TEXT NOT NULL,id TEXT NOT NULL,user_id TEXT NOT NULL DEFAULT '',seq INTEGER NOT NULL,PRIMARY KEY(type,id,user_id))")
        execute("CREATE TRIGGER IF NOT EXISTS api_journal_revision AFTER INSERT ON api_journal BEGIN INSERT INTO api_revision(type,id,user_id,seq) VALUES(NEW.type,NEW.id,COALESCE(NEW.user_id,''),NEW.seq) ON CONFLICT(type,id,user_id) DO UPDATE SET seq=NEW.seq; INSERT INTO meta(key,value) VALUES('api_journal_stamp',NEW.stamp) ON CONFLICT(key) DO UPDATE SET value=NEW.stamp; END")
        if (revisionBackfill) execute("INSERT INTO api_revision(type,id,user_id,seq) SELECT type,id,COALESCE(user_id,''),MAX(seq) FROM api_journal GROUP BY type,id,COALESCE(user_id,'') ON CONFLICT(type,id,user_id) DO UPDATE SET seq=MAX(api_revision.seq,excluded.seq)")
        execute("INSERT OR IGNORE INTO meta(key,value) SELECT 'api_journal_stamp',stamp FROM api_journal ORDER BY seq DESC LIMIT 1")
        execute("CREATE TABLE IF NOT EXISTS api_identity (type TEXT NOT NULL,id TEXT NOT NULL,reason TEXT,replaced_by TEXT,deleted_at INTEGER,PRIMARY KEY(type,id))")
        execute("CREATE TABLE IF NOT EXISTS api_group_identity (type TEXT NOT NULL,key TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(type,key))")
        execute("CREATE INDEX IF NOT EXISTS api_group_identity_id ON api_group_identity(type,id)")
        val fresh = string("SELECT value FROM meta WHERE key='api_journal_initialized'") == null
        val now = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"
        for (table in listOf("track", "album", "artist", "music_folder")) {
            val type = if (table == "music_folder") "source" else table
            for ((action, ref, op) in listOf(Triple("INSERT", "NEW", "upsert"), Triple("UPDATE", "NEW", "upsert"), Triple("DELETE", "OLD", "delete"))) {
                val identity = if (op == "delete") "INSERT INTO api_identity(type,id,reason,deleted_at) VALUES('$type',CAST($ref.id AS TEXT),'deleted',$now) ON CONFLICT(type,id) DO UPDATE SET reason='deleted',replaced_by=NULL,deleted_at=$now;" else "INSERT INTO api_identity(type,id) VALUES('$type',CAST($ref.id AS TEXT)) ON CONFLICT(type,id) DO UPDATE SET reason=NULL,replaced_by=NULL,deleted_at=NULL;"
                execute("CREATE TRIGGER IF NOT EXISTS api_${table}_${action.lowercase()} AFTER $action ON $table BEGIN $identity INSERT INTO api_journal(type,id,op,at,reason) VALUES('$type',CAST($ref.id AS TEXT),'$op',$now,${if (op == "delete") "'deleted'" else "NULL"}); END")
            }
            if (fresh) {
                execute("INSERT INTO api_identity(type,id) SELECT '$type',CAST(id AS TEXT) FROM $table")
                execute("INSERT INTO api_journal(type,id,op,at) SELECT '$type',CAST(id AS TEXT),'upsert',$now FROM $table")
            }
        }
        for ((action,ref) in listOf("INSERT" to "NEW","DELETE" to "OLD")) {
            execute("CREATE TRIGGER IF NOT EXISTS api_source_track_${action.lowercase()} AFTER $action ON track BEGIN INSERT INTO api_journal(type,id,op,at) VALUES('source',CAST($ref.folder_id AS TEXT),'upsert',$now); END")
        }
        execute("CREATE TRIGGER IF NOT EXISTS api_source_track_update AFTER UPDATE OF folder_id ON track WHEN OLD.folder_id<>NEW.folder_id BEGIN INSERT INTO api_journal(type,id,op,at) VALUES('source',CAST(OLD.folder_id AS TEXT),'upsert',$now); INSERT INTO api_journal(type,id,op,at) VALUES('source',CAST(NEW.folder_id AS TEXT),'upsert',$now); END")
        // Earlier versions wrote a line for every song of a playlist that was saved.
        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'api_playlist_track_%' AND sql NOT LIKE '%$SAVING_PLAYLIST%'") > 0)
            for (action in listOf("insert", "update", "delete")) execute("DROP TRIGGER IF EXISTS api_playlist_track_$action")
        for (table in listOf("annotation", "library_item", "playlist", "playlist_track", "playlist_member")) {
            for ((action, ref) in listOf("INSERT" to "NEW", "UPDATE" to "NEW", "DELETE" to "OLD")) {
                if (table == "playlist_member" && action == "UPDATE") continue
                val entry = when {
                    table in listOf("annotation", "library_item") -> "INSERT INTO api_journal(type,id,user_id,op,at) VALUES('itemState',$ref.item_id,$ref.user_id,'upsert',$now);"
                    // Its members' rows go with it, and the trigger on those tells them.
                    table == "playlist" && action == "DELETE" -> "INSERT INTO api_journal(type,id,user_id,op,at,reason) VALUES('playlist',OLD.id,CASE WHEN OLD.public=1 THEN NULL ELSE OLD.owner_id END,'delete',$now,'deleted');"
                    else -> playlistChanged(if (table == "playlist") "p.id=$ref.id" else "p.id=$ref.playlist_id", now) + ";"
                }
                // Whoever is taken off a playlist drops it, unless they can still read it: the feed then sends it instead.
                val dropped = if (table == "playlist_member" && action == "DELETE") "INSERT INTO api_journal(type,id,user_id,op,at,reason) VALUES('playlist',OLD.playlist_id,OLD.user_id,'delete',$now,CASE WHEN EXISTS(SELECT 1 FROM playlist WHERE id=OLD.playlist_id) THEN 'hidden' ELSE 'deleted' END);" else ""
                val unless = if (table == "playlist_track") "WHEN NOT EXISTS(SELECT 1 FROM meta WHERE key='$SAVING_PLAYLIST')" else ""
                execute("CREATE TRIGGER IF NOT EXISTS api_${table}_${action.lowercase()} AFTER $action ON $table $unless BEGIN $entry $dropped END")
            }
        }
        // That somebody has opened a playlist is news for their other devices and for nobody else.
        execute("CREATE TRIGGER IF NOT EXISTS api_playlist_member_seen AFTER UPDATE OF seen ON playlist_member WHEN OLD.seen IS NOT NEW.seen BEGIN INSERT INTO api_journal(type,id,user_id,op,at) VALUES('playlist',NEW.playlist_id,NEW.user_id,'upsert',$now); END")
        execute("CREATE TRIGGER IF NOT EXISTS api_playlist_visibility AFTER UPDATE OF public ON playlist WHEN OLD.public=1 AND NEW.public=0 BEGIN INSERT INTO meta(key,value) VALUES('api_visibility_epoch','1') ON CONFLICT(key) DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT); END")
        installPlaylistsInLibraries(this)
        execute("INSERT OR IGNORE INTO api_group_identity(type,key,id) SELECT 'source',CAST(id AS TEXT),CAST(id AS TEXT) FROM music_folder")
        execute("INSERT OR IGNORE INTO api_group_identity(type,key,id) SELECT 'genre',genre,lower(hex(randomblob(16))) FROM track_genre GROUP BY genre")
        for ((action,ref) in listOf("INSERT" to "NEW","DELETE" to "OLD")) {
            val op = if(action == "INSERT") "'upsert'" else "CASE WHEN EXISTS(SELECT 1 FROM track_genre WHERE genre=OLD.genre) THEN 'upsert' ELSE 'delete' END"
            execute("CREATE TRIGGER IF NOT EXISTS api_genre_${action.lowercase()} AFTER $action ON track_genre BEGIN INSERT OR IGNORE INTO api_group_identity(type,key,id) VALUES('genre',$ref.genre,lower(hex(randomblob(16)))); INSERT INTO api_journal(type,id,op,at,reason) SELECT 'genre',id,$op,$now,CASE WHEN $op='delete' THEN 'deleted' ELSE NULL END FROM api_group_identity WHERE type='genre' AND key=$ref.genre; INSERT INTO api_identity(type,id,reason,deleted_at) SELECT 'genre',id,CASE WHEN $op='delete' THEN 'deleted' ELSE NULL END,CASE WHEN $op='delete' THEN $now ELSE NULL END FROM api_group_identity WHERE type='genre' AND key=$ref.genre ON CONFLICT(type,id) DO UPDATE SET reason=excluded.reason,deleted_at=excluded.deleted_at; END")
        }
        if (fresh) {
            execute("INSERT INTO api_journal(type,id,op,at) SELECT 'genre',id,'upsert',$now FROM api_group_identity WHERE type='genre'")
            execute("INSERT OR IGNORE INTO api_identity(type,id) SELECT 'genre',id FROM api_group_identity WHERE type='genre'")
        }
        if (fresh) {
            execute("INSERT INTO api_journal(type,id,user_id,op,at) SELECT 'itemState',item_id,user_id,'upsert',$now FROM annotation UNION SELECT 'itemState',item_id,user_id,'upsert',$now FROM library_item")
            execute(playlistChanged("1=1", now))
            execute("INSERT INTO meta VALUES('api_journal_initialized','1')")
        }
    }

    /**
     * Schema v15 (and v17, after leading marks stopped deciding order): stored alphabetical sort
     * keys so letters of any script (accents folded) sort before numbers and signs, backed by
     * B-tree indexes. Runs inside [migrate]'s single WAL transaction, so an interrupted run rolls
     * back cleanly and retries on next start. Drops the catalog update triggers around the backfill
     * (reinstalled immediately by [installJournal] in the same transaction) so no spurious journal
     * rows are written, and advances `last_scan` when present so OpenSubsonic clients holding
     * earlier pages rebase rather than stitch across the sort change.
     */
    private fun migrateCatalogOrder(s: Db.Session) = with(s) {
        fun columns(table: String): Set<String> = query("PRAGMA table_info($table)") { it.string("name") }.toSet()
        if ("title_order" !in columns("track")) execute("ALTER TABLE track ADD COLUMN title_order TEXT NOT NULL DEFAULT ''")
        if ("name_order" !in columns("album")) execute("ALTER TABLE album ADD COLUMN name_order TEXT NOT NULL DEFAULT ''")
        if ("artist_order" !in columns("album")) execute("ALTER TABLE album ADD COLUMN artist_order TEXT NOT NULL DEFAULT ''")
        if ("name_order" !in columns("artist")) execute("ALTER TABLE artist ADD COLUMN name_order TEXT NOT NULL DEFAULT ''")

        execute("DROP TRIGGER IF EXISTS api_track_update")
        execute("DROP TRIGGER IF EXISTS api_album_update")
        execute("DROP TRIGGER IF EXISTS api_artist_update")

        val trackRows = query("SELECT id, title FROM track") { listOf<Any?>(catalogSortKey(it.string("title")), it.string("id")) }
        for (chunk in trackRows.chunked(1000)) {
            batch("UPDATE track SET title_order = ? WHERE id = ?", chunk)
        }
        val albumRows = query("SELECT id, sort_name, album_artist FROM album") {
            listOf<Any?>(catalogSortKey(it.string("sort_name")), catalogSortKey(it.string("album_artist")), it.string("id"))
        }
        for (chunk in albumRows.chunked(1000)) {
            batch("UPDATE album SET name_order = ?, artist_order = ? WHERE id = ?", chunk)
        }
        val artistRows = query("SELECT id, sort_name FROM artist") { listOf<Any?>(catalogSortKey(it.string("sort_name")), it.string("id")) }
        for (chunk in artistRows.chunked(1000)) {
            batch("UPDATE artist SET name_order = ? WHERE id = ?", chunk)
        }

        execute("DROP INDEX IF EXISTS track_title_nocase")
        execute("DROP INDEX IF EXISTS album_sort_name")
        execute("DROP INDEX IF EXISTS album_artist_sort")
        execute("DROP INDEX IF EXISTS artist_sort_name")

        execute("CREATE INDEX IF NOT EXISTS track_title_order ON track(title_order, id)")
        execute("CREATE INDEX IF NOT EXISTS album_name_order ON album(name_order, id)")
        execute("CREATE INDEX IF NOT EXISTS album_artist_order ON album(artist_order, year, name_order, id)")
        execute("CREATE INDEX IF NOT EXISTS artist_name_order ON artist(name_order, id)")

        catalogMoved(this)
    }

    /** Clients take the scan clock as the sign that the catalogue changed, so a change without a scan moves it too. */
    private fun catalogMoved(s: Db.Session) = with(s) {
        string("SELECT value FROM meta WHERE key = 'last_scan'")?.let { previous ->
            val prevMillis = runCatching { Instant.parse(previous).toEpochMilli() }.getOrNull()
            val nextMillis = maxOf(System.currentTimeMillis(), (prevMillis ?: 0L) + 1L)
            var next = Instant.ofEpochMilli(nextMillis).toString()
            if (next == previous) next = Instant.ofEpochMilli(nextMillis + 1L).toString()
            execute("UPDATE meta SET value = ? WHERE key = 'last_scan'", next)
        }
    }

    /** Takes out years that earlier versions read from an empty date such as "0001-01-01", once. A scan doesn't read unchanged files again. */
    private fun forgetEmptyDates(s: Db.Session) = with(s) {
        if (string("SELECT value FROM meta WHERE key='empty_dates_gone'") != null) return@with
        val albums = query("SELECT DISTINCT album_id FROM track WHERE year<1000") { it.string("album_id") } + query("SELECT id FROM album WHERE year<1000") { it.string("id") }
        execute("UPDATE track SET year=NULL,release_date=NULL WHERE year<1000")
        renewAlbumYears(this, albums.distinct())
        execute("INSERT INTO meta(key,value) VALUES('empty_dates_gone','1')")
    }

    /** An album has the year of its first song that has one, as a scan gives it. Returns how many changed. */
    internal fun renewAlbumYears(s: Db.Session, albums: Collection<String>): Int = with(s) {
        val first = "(SELECT t.year FROM track t WHERE t.album_id=album.id AND t.year IS NOT NULL ORDER BY t.disc_no,t.track_no,t.path LIMIT 1)"
        val changed = albums.sumOf { execute("UPDATE album SET year=$first WHERE id=? AND year IS NOT $first", it) }
        if (albums.isNotEmpty()) catalogMoved(this)
        changed
    }

    fun migrate(db: Db) {
        db.write {
            Journal.rememberOpened(this)
            var current = long("PRAGMA user_version").toInt()
            for (version in current until migrations.size) {
                migrations[version].split(";").map(String::trim).filter(String::isNotEmpty).forEach { execute(it) }
                execute("PRAGMA user_version = ${version + 1}")
                current = version + 1
            }
            if (current < 17) migrateCatalogOrder(this)
            if (current < 16) migratePlaylistMembers(this)
            installLyrics(this)
            installJournal(this)
            com.legitimateapps.dulcet.server.playlists.SmartPlaylists.install(this)
            com.legitimateapps.dulcet.server.streaming.ServiceSongs.install(this)
            if (current < 16) {
                publishersKeepTheirSay(this)
                // Who may change a playlist is decided anew with v16, and part of how it is shown: clients read them all again.
                execute(playlistChanged("1=1", System.currentTimeMillis().toString()))
            }
            forgetEmptyDates(this)
            // Without a song yet, there is none with an earlier version's year (`FirstYears`).
            if (long("SELECT EXISTS(SELECT 1 FROM track)") == 0L) execute("INSERT OR IGNORE INTO meta(key,value) VALUES(?,'1')", com.legitimateapps.dulcet.server.scan.FirstYears.DONE)
            if (current < VERSION) execute("PRAGMA user_version = $VERSION")
        }
    }
}
