#!/usr/bin/env python3
"""Generate a released-schema migration fixture from the one before it.

tools/migration_gate.py migrates every fixture under tools/migration-fixtures/ to the current
schema and compares its protected rows. A fixture is therefore evidence only if it holds what an
installed copy of that schema would hold, and it can be regenerated only if the steps that made
it are written down. This tool is those steps:

    tools/migration-fixtures/v<N>/database.db
      + PRE_MIGRATION_SEEDS[N + 1], if needed to exercise a data backfill
      + migrations/<N>.sqm, exactly as SQLDelight ships it
      + schema_meta.schema_version, PRAGMA user_version = N + 1
      + the rows in SEEDS[N + 1], which give the new tables something to migrate
      + VACUUM
    = tools/migration-fixtures/v<N+1>/database.db, with v<N>'s files/ copied beside it

    tools/generate_migration_fixture.py --to 8            # write v8 from v7
    tools/generate_migration_fixture.py --to 8 --check    # regenerate into a temporary
                                                           # directory; exit 1 unless the
                                                           # committed v8 is byte-identical
    tools/generate_migration_fixture.py --to 8 --check-semantic
                                                           # the same, compared by content:
                                                           # schema and rows, any SQLite
    tools/generate_migration_fixture.py --all --check-semantic
                                                           # every version with a seed (CI)

Fixtures v1-v3 were written with SQLite 3.50.6, v4-v9 with SQLite 3.51.0, and v10-v11 with
SQLite 3.54.0 (also v13), and v12/v14 with SQLite 3.53.4, by Python's sqlite3 module; none reserves bytes per page. Writing and --check
require the SQLite version recorded for that fixture and refuse a result that reserves bytes, because
a different build lays pages out differently and a regeneration would then differ for reasons that
have nothing to do with the schema. --check is
therefore a local check. --check-semantic runs anywhere, and is what CI runs: it compares the
normalised schema (sqlite_master, whitespace collapsed), PRAGMA user_version and every table's rows,
and the files/ tree, between the committed fixture and a regeneration.

Seeds preserve existing user data and never lower a sequence an earlier seed set (last_issued is
raised with MAX). Preparatory seeds can populate cached metadata before testing a data backfill.
"""

from __future__ import annotations

import argparse
import filecmp
import json
import shutil
import sqlite3
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "tools/migration-fixtures"
MIGRATIONS = ROOT / "core/src/commonMain/sqldelight/migrations"
SQLITE_VERSION = "3.51.0"
SQLITE_VERSION_BY_FIXTURE = {10: "3.54.0", 11: "3.54.0", 12: "3.53.4", 13: "3.54.0", 14: "3.53.4", 15: "3.53.4", 16: "3.54.0", 17: "3.54.0", 18: "3.54.0", 19: "3.54.0", 20: "3.54.0", 21: "3.54.0", 22: "3.54.0", 23: "3.54.0", 24: "3.54.0", 25: "3.54.0"}
PAGE_SIZE = 4096


def lyrics_stored_bytes(server_id, raw_id, source, layers):
    """Mirrors lyricsStoredBytes in SeenCacheStore.kt: what the document's rows hold (spec §18.4)."""
    def utf8(text):
        return 0 if text is None else len(text.encode("utf-8"))
    integer = 8
    keys = 2 * (utf8(server_id) + utf8(raw_id))
    total = keys + utf8(source) + 5 * integer
    for layer in layers:
        ordinal = 2 * integer
        total += keys + ordinal + 2 * integer
        total += utf8(layer["language"]) + utf8(layer["kind"])
        total += utf8(layer["display_artist"]) + utf8(layer["display_title"])
        total += sum(keys + 2 * ordinal + integer + utf8(text) for _, text in layer["lines"])
    return total


def seed_v7(connection):
    """Playlist header fields (6.sqm): one playlist stating all three, one read-only one stating an
    empty comment, and one read before schema 7 that states none of them (spec §18.6)."""
    wall = 1_788_000_000_000
    playlists = [
        # server_id, raw_id, name, song_count, duration_ms, owner, issue_seq, comment, is_public, readonly
        ("server:fixture-alpha", "playlist:stated", "Road Trip", 3, 540_000, "listener", 11,
         "for the car", 1, 0),
        ("server:fixture-alpha", "playlist:readonly", "Shared", 1, 180_000, "someone-else", 12,
         "", 1, 1),
        ("server:fixture-beta", "playlist:unstated", "Morning", 0, 0, "listener", 13,
         None, None, None),
    ]
    for (server_id, raw_id, name, song_count, duration, owner, issue_seq,
         comment, is_public, readonly) in playlists:
        connection.execute(
            "INSERT INTO cache_playlist (server_id, raw_id, name, song_count, duration_milliseconds, "
            "owner, artwork_key, detail_complete, detail_issue_seq, fetched_at_wall, fetched_epoch, "
            "issue_seq, last_access_wall, gone, comment, is_public, readonly) "
            "VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 0, ?, NULL, ?, ?, 0, ?, ?, ?)",
            (server_id, raw_id, name, song_count, duration, owner, wall, issue_seq, wall,
             comment, is_public, readonly),
        )
    # The next issue number the seen-cache hands out is past every seeded row's; raised with MAX, so
    # a seed never lowers what an earlier one set (v6 holds 0, so v7 is unchanged by the MAX).
    connection.execute("UPDATE cache_meta SET last_issued = MAX(last_issued, 13) WHERE singleton_id = 1")


def seed_v8(connection):
    """Lyrics (7.sqm): one structured document with a synced layer and one legacy empty one."""
    documents = [
        {
            "server_id": "server:fixture-alpha",
            "raw_id": "track:download-opaque",
            "source": "songLyrics",
            "issue_seq": 43,
            "dropped_layers": 2,
            "layers": [
                {
                    "language": "eng",
                    "synced": 1,
                    "offset": 250,
                    "kind": "main",
                    "display_artist": "Fixture Artist",
                    "display_title": "Fixture Title",
                    "lines": [(500, "first line"), (2000, "")],
                },
            ],
        },
        {
            "server_id": "server:fixture-beta",
            "raw_id": "track:download-stale",
            "source": "getLyrics",
            "issue_seq": 44,
            "dropped_layers": 0,
            "layers": [],
        },
    ]
    wall = 1_790_000_000_000
    for document in documents:
        stored = lyrics_stored_bytes(
            document["server_id"], document["raw_id"], document["source"], document["layers"]
        )
        connection.execute(
            "INSERT INTO cache_lyrics (server_id, raw_id, source, fetched_at_wall, issue_seq, "
            "last_access_wall, dropped_layers, stored_bytes) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (document["server_id"], document["raw_id"], document["source"], wall,
             document["issue_seq"], wall, document["dropped_layers"], stored),
        )
        for ordinal, layer in enumerate(document["layers"]):
            connection.execute(
                "INSERT INTO cache_lyrics_layer (server_id, raw_id, layer_ordinal, language, synced, "
                "offset_milliseconds, kind, display_artist, display_title) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (document["server_id"], document["raw_id"], ordinal, layer["language"],
                 layer["synced"], layer["offset"], layer["kind"], layer["display_artist"],
                 layer["display_title"]),
            )
            for line_ordinal, (start, text) in enumerate(layer["lines"]):
                connection.execute(
                    "INSERT INTO cache_lyrics_line (server_id, raw_id, layer_ordinal, line_ordinal, "
                    "start_milliseconds, text) VALUES (?, ?, ?, ?, ?, ?)",
                    (document["server_id"], document["raw_id"], ordinal, line_ordinal, start, text),
                )
    # The issue sequence the seen-cache hands out next must be past every seeded row's, and must
    # never be lowered below what an earlier seed set.
    connection.execute("UPDATE cache_meta SET last_issued = MAX(last_issued, 44) WHERE singleton_id = 1")


def seed_v9(connection):
    """My Library (8.sqm): known and unknown capability, membership, and a pending add/remove.

    The read model is re-derivable; the pending changes in mutation_outbox are protected data.
    """
    wall = 1_791_000_000_000
    connection.executemany(
        "INSERT INTO my_library_state (server_id, advertised, library_clock, complete, "
        "read_issue_seq, read_at_wall, next_rank) VALUES (?, ?, ?, ?, ?, ?, ?)",
        [
            ("server:fixture-alpha", 1, "library:clock-1", 1, 45, wall, 3),
            ("server:fixture-beta", None, None, 0, 0, None, 1),
        ],
    )
    connection.executemany(
        "INSERT INTO my_library_item (server_id, item_kind, raw_id, member, added_rank, issue_seq) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        [
            ("server:fixture-alpha", "album", "album:my-library-member", 1, 2, 45),
            ("server:fixture-alpha", "track", "track:my-library-removed", 0, 1, 45),
        ],
    )
    connection.executemany(
        "INSERT INTO mutation_outbox (server_id, target_id, field, value, local_sequence, wall_clock) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        [
            ("server:fixture-beta", "album:pending-library-add", "album.inLibrary", '{"value":1}', 46, wall),
            ("server:fixture-alpha", "album:my-library-member", "album.inLibrary", '{"value":0}', 47, wall),
        ],
    )
    connection.execute("UPDATE cache_meta SET last_issued = MAX(last_issued, 47) WHERE singleton_id = 1")


def seed_v10(connection):
    """Library depth (9.sqm): device preferences, pins, recents and optional album metadata.

    Shared category/item IDs in two accounts make namespace loss observable to the row gate.
    """
    rows = [
        ("server:fixture-alpha", "category", "songs", '["artist","favorites"]', 48),
        ("server:fixture-alpha", "pin.album", "album:depth-shared", "", 49),
        ("server:fixture-alpha", "search", "thresholdboundary", "ThresholdBoundary", 50),
        ("server:fixture-alpha", "albumMetadata", "album:depth-shared", '{"types":["ep"],"date":"2026-10-16"}', 51),
        ("server:fixture-beta", "category", "songs", '["title","all"]', 52),
        ("server:fixture-beta", "pin.album", "album:depth-shared", "", 53),
        ("server:fixture-beta", "search", "thresholdboundary", "thresholdboundary", 54),
    ]
    connection.executemany(
        "INSERT INTO library_depth_entry (server_id, category, raw_id, value, issue_seq) "
        "VALUES (?, ?, ?, ?, ?)", rows,
    )
    connection.execute("UPDATE cache_meta SET last_issued = MAX(last_issued, 54) WHERE singleton_id = 1")


def seed_v11(connection):
    """Offline retention (10.sqm): device settings and explicit/automatic/cache ownership.

    Reuse the prior fixture's downloads and matching files, including three representations of
    one item. All four ownership combinations and two accounts make destructive reinterpretation
    observable. Source snapshots are compared cache data, independently of representation length.
    """
    wall = 1_792_000_000_000
    connection.executemany(
        "INSERT INTO offline_library_settings (server_id, automatic_downloads, cache_budget_bytes) "
        "VALUES (?, ?, ?)",
        [
            ("server:fixture-alpha", 0, 64_000_000),
            ("server:fixture-beta", 1, 0),
        ],
    )
    connection.executemany(
        "INSERT INTO offline_media_retention (server_id, raw_id, transcode_profile, "
        "explicit_download, automatic_download, added_rank, last_access_wall) "
        "VALUES (?, ?, ?, ?, ?, ?, ?)",
        [
            ("server:fixture-alpha", "track:download-opaque", "direct:audio/flac", 1, 1, 2, wall),
            ("server:fixture-alpha", "track:download-shared", "direct:audio/flac", 1, 0, 0, wall + 1),
            ("server:fixture-alpha", "track:download-shared", "transcode:opus-96k", 0, 1, 3, wall + 2),
            ("server:fixture-alpha", "track:download-shared", "transcode:opus-192k", 0, 0, 0, wall + 3),
            ("server:fixture-beta", "track:download-stale", "direct:audio/aac", 0, 1, 1, wall + 4),
        ],
    )
    connection.executemany(
        "INSERT INTO offline_source_snapshot (server_id, raw_id, duration_milliseconds, size_bytes) "
        "VALUES (?, ?, ?, ?)",
        [
            ("server:fixture-alpha", "track:download-opaque", 180_000, 28),
            ("server:fixture-alpha", "track:download-shared", 181_000, 12_000),
            ("server:fixture-beta", "track:download-stale", 182_000, None),
        ],
    )


def seed_v12(connection):
    """Keep a submitted playlist context alongside pre-upgrade song-only events."""
    connection.execute(
        "INSERT INTO scrobble_outbox (server_id, raw_id, session_start_wall_clock, "
        "created_at_wall_clock, attempt_count, playlist_raw_id) VALUES (?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "track:playlist-play", 1_788_000_100_000,
         1_788_000_100_100, 2, "playlist:opaque/context"),
    )


def prepare_v13(connection):
    """An installed v12 queue with known, partial and unknown cached track metadata."""
    connection.execute(
        "UPDATE cache_track SET album_raw_id = 'album:queue-backfill', "
        "duration_milliseconds = 213000 WHERE server_id = 'server:fixture-alpha' "
        "AND raw_id = 'track:scrobble-opaque'"
    )
    connection.execute(
        "UPDATE cache_track SET duration_milliseconds = 184000 "
        "WHERE server_id = 'server:fixture-alpha' AND raw_id = 'track:download-shared'"
    )
    # Same opaque ID on another server: a backfill must join on both parts of the track key.
    connection.execute(
        "INSERT INTO cache_track (server_id, raw_id, album_raw_id, duration_milliseconds, "
        "issue_seq, last_access_wall, metadata_missing) VALUES (?, ?, ?, ?, ?, ?, 1)",
        ("server:fixture-alpha", "track:download-stale", "album:other-server", 99000,
         0, 1_790_137_097_000),
    )
    connection.execute(
        "INSERT INTO cache_track (server_id, raw_id, issue_seq, last_access_wall, metadata_missing) "
        "VALUES ('server:fixture-beta', 'track:scrobble-opaque', 0, 1790137097000, 1)"
    )
    connection.execute(
        "INSERT INTO queue_entry VALUES ('server:fixture-beta', 'queue:beta-2', "
        "'track:scrobble-opaque', 'search', NULL, 'Fixture Search', 'add_to_queue', 1, 1)"
    )
    connection.execute(
        "INSERT INTO cache_pin VALUES ('server:fixture-beta', 'track', 'track:scrobble-opaque', 'queue')"
    )


def seed_v13(connection):
    """Assert the migration did the backfill; never manufacture the expected output afterwards."""
    rows = connection.execute(
        "SELECT server_id, queue_entry_id, duration_milliseconds, album_raw_id "
        "FROM queue_entry ORDER BY server_id, queue_entry_id"
    ).fetchall()
    expected = [
        ("server:fixture-alpha", "queue:alpha-1", 213000, "album:queue-backfill"),
        ("server:fixture-alpha", "queue:alpha-2", 184000, None),
        ("server:fixture-beta", "queue:beta-1", None, None),
        ("server:fixture-beta", "queue:beta-2", None, None),
        ("server:library-fixture", "queue:library-fixture", None, None),
    ]
    if rows != expected:
        fail(f"v13 queue backfill differs: expected={expected!r} actual={rows!r}")


PRE_MIGRATION_SEEDS = {13: prepare_v13}
def seed_v14(connection):
    """Scoped Discover cache and durable wish generations, independent of library membership."""
    connection.execute("INSERT INTO discover_read VALUES (?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "search:fixture", b"{}", 0, 50, 50))
    connection.execute("INSERT INTO wishlist_snapshot VALUES (?, ?, ?, ?)",
        ("server:fixture-alpha", "{}", '{"items":[],"stamp":null}', 50))
    connection.execute("INSERT INTO wish_clock VALUES (?, ?, ?)", ("server:fixture-alpha", 1000, 51))
    connection.execute("INSERT INTO wish_intent VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "11111111-1111-4111-8111-111111111111", "add:11111111-1111-4111-8111-111111111111", "fixture-target",
         json.dumps({"type": "com.legitimateapps.dulcet.core.WishMutation.Add", "operationId": "11111111-1111-4111-8111-111111111111", "actionTimeMillis": 1000,
            "target": {"kind": "Song", "mbid": "22222222-2222-4222-8222-222222222222"},
            "snapshot": {"title": "Fixture", "artist": None, "year": None, "artworkId": None}, "source": {"type": "search", "id": None}}), "pending", None, 51))
    connection.execute("INSERT INTO wish_receipt VALUES (?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "fixture-receipt", None, '{"applied":false,"wish":null,"removed":true}', 51))


def seed_v15(connection):
    """An enrolled HTTPS route and disabled/tombstoned alias, without changing owned rows."""
    connection.execute("INSERT INTO connection_enrollment VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "https://home.example.test/music", "listener", '["dulcet","fixture-lineage"]',
         "fixture-user", 7, "https://home.example.test/music", "home", 1, "{}"))
    connection.execute("INSERT INTO server_route VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "home", "https://home.example.test/music", "Home", "private", 10, 1, 0, 7, 1000))
    connection.execute("INSERT INTO server_route VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ("server:fixture-alpha", "removed", "https://remote.example.test/music", "Remote", "public", 20, 0, 1, 7, 1000))


def seed_v16(connection):
    """A queue that is a station part way through, beside queues that are not one."""
    connection.execute("UPDATE queue_state SET station_source = 'server', station_id = 'station:opaque', "
        "station_title = 'Fixture Station', station_session = 'fixture-session', station_next_offset = 25, "
        "station_repeat_before = 'one', repeat_mode = 'off' WHERE server_id = 'server:fixture-beta'")


def seed_v17(connection):
    """Keep a marked song in both the committed library and the seen cache."""
    connection.execute("""INSERT INTO track(server_id, raw_id, title, duration_milliseconds,
        content_key, valid_from_generation, normalized_title, normalized_album_title, atmos)
        VALUES ('server:fixture-alpha', 'track:atmos', 'Mix', 60000, 'mix', 42, 'mix', '', 1)""")
    connection.execute("""INSERT INTO cache_track(server_id, raw_id, title, duration_milliseconds,
        issue_seq, last_access_wall, normalized_title, normalized_album_title, atmos)
        VALUES ('server:fixture-alpha', 'track:atmos', 'Mix', 60000, 1, 1790137097000, 'mix', '', 1)""")


def seed_v18(connection):
    for table in ("track", "cache_track"):
        connection.execute(f"UPDATE {table} SET track_gain_db = -7.25, track_peak = 1.125 WHERE raw_id = 'track:atmos'")


def seed_v19(connection):
    """A server advertising dulcetLibrary v2 with Library set to show everything, beside one that does not."""
    connection.execute(
        "UPDATE my_library_state SET shows_everything = 1, can_choose_shows = 1 WHERE server_id = 'server:fixture-alpha'"
    )


def seed_v20(connection):
    """A completed download recording its delivered codec/bitrate and an in-flight transfer quality."""
    connection.execute(
        "UPDATE download_policy_state SET delivered_codec = 'mp3', delivered_bitrate_kbps = 256 "
        "WHERE server_id = 'server:fixture-alpha' AND raw_id = 'track:download-opaque' "
        "AND transcode_profile = 'direct:audio/flac'"
    )
    connection.execute(
        "UPDATE download_policy_state SET transfer_quality = '192' "
        "WHERE server_id = 'server:fixture-alpha' AND raw_id = 'track:download-shared' "
        "AND transcode_profile = 'transcode:opus-96k'"
    )


def seed_v21(connection):
    """My Library's items with the time each was added, as `dulcetLibrary` version 3 says it."""
    connection.execute("UPDATE my_library_item SET added_at = 1790000000000 WHERE member = 1")


def seed_v22(connection):
    """A song in the seen cache with the genre its row was read with."""
    connection.execute("UPDATE cache_track SET genre = 'Dream Pop' WHERE raw_id = 'track:atmos'")


def seed_v23(connection):
    """Playlists as Dulcet Server says them to the person asking, on an account that may publish them."""
    connection.execute(
        "UPDATE cache_playlist SET owner_name = 'Sam', in_library = 1, shared = 0, may_rename = 1, may_publish = 1, may_delete = 1, "
        "people = 2, added_by = '[[\"user:sam\",\"Sam\",false,[\"track:atmos\"]]]'"
    )
    connection.execute("UPDATE my_library_state SET playlist_libraries = 1, publishes_playlists = 1")


def seed_v24(connection):
    """Who is in a shared playlist, by name, and that it was opened here before the server heard of it."""
    connection.execute(
        "UPDATE cache_playlist SET people_names = '[{\"id\":\"user:sam\",\"name\":\"Sam\"},{\"id\":\"user:me\",\"name\":\"Me\",\"me\":true}]', is_new = 2"
    )


def seed_v25(connection):
    """When music was added and last played, as the lists say it."""
    connection.execute("UPDATE cache_track SET added = '2026-12-01T10:00:00Z' WHERE raw_id = 'track:atmos'")
    connection.execute("UPDATE cache_playlist SET created = '2026-11-01T10:00:00Z', changed = '2026-12-02T10:00:00Z', played = '2026-12-30T20:00:00Z', play_count = 1")


SEEDS = {7: seed_v7, 8: seed_v8, 9: seed_v9, 10: seed_v10, 11: seed_v11, 12: seed_v12, 13: seed_v13, 14: seed_v14, 15: seed_v15, 16: seed_v16, 17: seed_v17, 18: seed_v18, 19: seed_v19, 20: seed_v20, 21: seed_v21, 22: seed_v22, 23: seed_v23, 24: seed_v24, 25: seed_v25}


def require_sqlite_version(version):
    expected = SQLITE_VERSION_BY_FIXTURE.get(version, SQLITE_VERSION)
    if sqlite3.sqlite_version != expected:
        fail(f"fixture v{version} was written with SQLite {expected}; this is {sqlite3.sqlite_version}")


def fail(message):
    sys.exit(f"generate_migration_fixture: {message}")


def header(path):
    data = path.read_bytes()[:100]
    return {
        "page_size": int.from_bytes(data[16:18], "big"),
        "reserved": data[20],
        "sqlite_version_number": int.from_bytes(data[96:100], "big"),
    }


def generate(target, output, require_layout=True):
    source = FIXTURES / f"v{target - 1}"
    migration = MIGRATIONS / f"{target - 1}.sqm"
    if not (source / "database.db").is_file():
        fail(f"no fixture {source}")
    if not migration.is_file():
        fail(f"no migration {migration}")
    if target not in SEEDS:
        fail(f"no seed for v{target}; add one to SEEDS")
    output.mkdir(parents=True, exist_ok=True)
    database = output / "database.db"
    shutil.copyfile(source / "database.db", database)
    connection = sqlite3.connect(database, isolation_level=None)
    try:
        if connection.execute("PRAGMA user_version").fetchone()[0] != target - 1:
            fail(f"{source} is not schema {target - 1}")
        if target in PRE_MIGRATION_SEEDS:
            PRE_MIGRATION_SEEDS[target](connection)
        connection.executescript(migration.read_text(encoding="utf-8"))
        connection.execute("BEGIN")
        connection.execute(
            "UPDATE schema_meta SET schema_version = ? WHERE singleton_id = 1", (target,)
        )
        SEEDS[target](connection)
        connection.execute("COMMIT")
        connection.execute(f"PRAGMA user_version = {target}")
        connection.execute("VACUUM")
        problems = connection.execute("PRAGMA integrity_check").fetchall()
        if problems != [("ok",)]:
            fail(f"integrity_check: {problems}")
        violations = connection.execute("PRAGMA foreign_key_check").fetchall()
        if violations:
            fail(f"foreign_key_check: {violations}")
    finally:
        connection.close()
    shutil.copytree(source / "files", output / "files", dirs_exist_ok=True)
    written = header(database)
    if require_layout and (written["reserved"] != 0 or written["page_size"] != PAGE_SIZE):
        fail(f"{database} has page size {written['page_size']} and {written['reserved']} reserved bytes")


def semantic(path):
    """What a fixture holds, independent of how SQLite laid it out: schema, version, rows."""
    connection = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        schema = sorted(
            (kind, name, table, " ".join((sql or "").split()))
            for kind, name, table, sql in connection.execute(
                "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'"
            )
        )
        tables = [name for kind, name, _, _ in schema if kind == "table"]
        rows = {}
        for table in tables:
            fetched = connection.execute(f'SELECT * FROM "{table}"').fetchall()
            rows[table] = sorted(fetched, key=repr)
        version = connection.execute("PRAGMA user_version").fetchone()[0]
    finally:
        connection.close()
    return {"schema": schema, "user_version": version, "rows": rows}


def semantic_differences(generated, committed):
    left, right = semantic(generated), semantic(committed)
    differences = []
    if left["user_version"] != right["user_version"]:
        differences.append(f"user_version {right['user_version']} != {left['user_version']}")
    if left["schema"] != right["schema"]:
        differences.append("schema differs")
    for table in sorted(set(left["rows"]) | set(right["rows"])):
        if left["rows"].get(table) != right["rows"].get(table):
            differences.append(f"rows of {table} differ")
    return differences


def same_files(left, right):
    """The files/ trees, byte for byte (they are copied, never written by SQLite)."""
    if not Path(left).exists() and not Path(right).exists():
        return True
    return Path(left).exists() and Path(right).exists() and same_tree(left, right)


def same_tree(left, right):
    comparison = filecmp.dircmp(left, right)
    if comparison.left_only or comparison.right_only or comparison.funny_files:
        return False
    _, mismatch, errors = filecmp.cmpfiles(left, right, comparison.common_files, shallow=False)
    if mismatch or errors:
        return False
    return all(same_tree(Path(left) / name, Path(right) / name) for name in comparison.common_dirs)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--to", type=int, help="the schema version to generate")
    target.add_argument("--all", action="store_true", help="every version this tool has a seed for (checks only)")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="compare with the committed fixture, byte for byte")
    mode.add_argument(
        "--check-semantic",
        action="store_true",
        help="compare with the committed fixture by schema and rows; any SQLite version",
    )
    args = parser.parse_args()
    if args.all:
        if not (args.check or args.check_semantic):
            fail("--all only checks; write one version at a time with --to")
        for version in sorted(SEEDS):
            check(version, args.check_semantic)
        return
    if args.check or args.check_semantic:
        check(args.to, args.check_semantic)
        return
    require_sqlite_version(args.to)
    committed = FIXTURES / f"v{args.to}"
    with tempfile.TemporaryDirectory(prefix="dulcet-fixture-") as directory:
        generated = Path(directory) / f"v{args.to}"
        generate(args.to, generated)
        if committed.exists():
            shutil.rmtree(committed)
        shutil.copytree(generated, committed)
    print(f"{committed}: written from v{args.to - 1} with SQLite {sqlite3.sqlite_version}")


def check(version, semantic_only):
    committed = FIXTURES / f"v{version}"
    if semantic_only:
        with tempfile.TemporaryDirectory(prefix="dulcet-fixture-") as directory:
            generated = Path(directory) / f"v{version}"
            generate(version, generated, require_layout=False)
            if not (committed / "database.db").is_file():
                fail(f"no committed fixture {committed}")
            differences = semantic_differences(generated / "database.db", committed / "database.db")
            if not same_files(generated / "files", committed / "files"):
                differences.append("files/ differs")
            if differences:
                fail(f"{committed} differs from what this tool generates: {'; '.join(differences)}")
        print(f"{committed}: same schema and rows as its regeneration (SQLite {sqlite3.sqlite_version})")
        return
    require_sqlite_version(version)
    with tempfile.TemporaryDirectory(prefix="dulcet-fixture-") as directory:
        generated = Path(directory) / f"v{version}"
        generate(version, generated)
        if not committed.is_dir() or not same_tree(generated, committed):
            fail(f"{committed} differs from what this tool generates; rerun without --check")
    print(f"{committed}: byte-identical to its regeneration")


if __name__ == "__main__":
    main()
