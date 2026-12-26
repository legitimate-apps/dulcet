#!/usr/bin/env python3
"""Protected-data migration gate for every released Dulcet schema fixture."""

from __future__ import annotations

from contextlib import closing
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import sqlite3
import tempfile


ROOT = Path(__file__).resolve().parents[1]
SCHEMA_SNAPSHOTS = ROOT / "core/src/commonMain/sqldelight/databases"
SQLDELIGHT_ROOT = ROOT / "core/src/commonMain/sqldelight"
FIXTURES = ROOT / "tools/migration-fixtures"
RESERVATIONS = FIXTURES / "reserved-tables.json"
SHIPPING_FOREIGN_KEYS = 1

SCHEMA_INTENT_TABLES = {
    "connection_enrollment", "server_route",
    "discover_read", "wishlist_snapshot", "wish_clock", "wish_intent", "wish_receipt",
    "server_account",
    "music_folder",
    "artist",
    "album",
    "track",
    "credit",
    "genre",
    "library_starred",
    "library_depth_entry",
    "my_library_item",
    "my_library_state",
    "playlist",
    "playlist_entry",
    "queue_entry",
    "download",
    "download_policy_state",
    "offline_library_settings",
    "offline_media_retention",
    "offline_source_snapshot",
    "scrobble_outbox",
    "mutation_outbox",
    "artwork_cache",
    "resume_position",
    "sync_checkpoint",
    "sync_seen",
    "sync_generation",
    "deletion_reconciliation",
    "schema_meta",
    "cache_binding",
    "cache_epoch",
    "cache_artist",
    "cache_album",
    "cache_track",
    "cache_playlist",
    "cache_credit",
    "cache_list",
    "cache_list_member",
    "cache_pin",
    "cache_lyrics",
    "cache_lyrics_layer",
    "cache_lyrics_line",
}
REQUIRED_IMPLEMENTED_TABLES = {
    "connection_enrollment", "server_route",
    "discover_read", "wishlist_snapshot", "wish_clock", "wish_intent", "wish_receipt",
    "my_library_item",
    "my_library_state",
    "music_folder",
    "artist",
    "album",
    "track",
    "credit",
    "genre",
    "library_starred",
    "library_depth_entry",
    "playlist",
    "playlist_entry",
    "queue_entry",
    "download",
    "download_policy_state",
    "offline_library_settings",
    "offline_media_retention",
    "offline_source_snapshot",
    "scrobble_outbox",
    "mutation_outbox",
    "resume_position",
    "sync_checkpoint",
    "sync_seen",
    "sync_generation",
    "deletion_reconciliation",
    "schema_meta",
    "cache_pin",
    "cache_track",
    "cache_album",
}
PROTECTED_COLUMNS = {
    "connection_enrollment": ("server_id", "ownership_anchor", "username", "server_identity", "principal_id", "directory_revision", "bootstrap_base", "selected_route_id", "generation", "directory_json"),
    "server_route": ("server_id", "route_id", "normalized_base_url", "label", "role", "priority", "enabled", "tombstoned", "directory_revision", "last_verified_wall"),
    "wish_clock": ("server_id", "last_action_time", "last_sequence"),
    "wish_intent": ("server_id", "operation_id", "row_key", "target_key", "payload", "status", "error", "ordinal"),
    "wish_receipt": ("server_id", "operation_id", "wish_id", "payload", "issue_seq"),
    "queue_entry": (
        "server_id", "queue_entry_id", "raw_id", "source_context_kind",
        "source_context_raw_id", "source_context_display_name", "added_by",
        "original_position", "playback_position", "duration_milliseconds", "album_raw_id",
    ),
    "scrobble_outbox": (
        "server_id",
        "raw_id",
        "session_start_wall_clock",
        "created_at_wall_clock",
        "attempt_count",
        "playlist_raw_id",
    ),
    "mutation_outbox": (
        "server_id",
        "target_id",
        "field",
        "value",
        "local_sequence",
        "wall_clock",
    ),
    "download": (
        "server_id",
        "raw_id",
        "transcode_profile",
        "download_id",
        "state",
        "file_relative_path",
        "expected_byte_length",
        "file_size_bytes",
        "platform_resume_data",
        "resume_data_created_at_wall_clock",
    ),
    "resume_position": (
        "server_id",
        "raw_id",
        "position_milliseconds",
    ),
    # Revision 99 (spec §11.4): the pins of downloaded and queued items are protected, because a
    # downloaded file with nothing to display is exactly the case offline use exists for.
    "cache_pin": (
        "server_id",
        "item_kind",
        "raw_id",
        "reason",
    ),
    # Device preferences and download ownership cannot be reconstructed from the server. Losing
    # explicit ownership can turn a retained file into evictable cache without changing download.
    "offline_library_settings": (
        "server_id",
        "automatic_downloads",
        "cache_budget_bytes",
    ),
    "offline_media_retention": (
        "server_id",
        "raw_id",
        "transcode_profile",
        "explicit_download",
        "automatic_download",
        "added_rank",
        "last_access_wall",
    ),
}
# A protected table that a released schema introduced is compared only from that version on; the
# migration that introduces it is held to the pin-coverage contract instead.
PROTECTED_SINCE_VERSION = {
    "connection_enrollment": 15, "server_route": 15,
    "wish_clock": 14, "wish_intent": 14, "wish_receipt": 14,
    "cache_pin": 6,
    "offline_library_settings": 11,
    "offline_media_retention": 11,
}
PIN_COVERAGE_SINCE_VERSION = 6
# Cache tables are re-derivable and so not protected (§11.4), but a column a released schema added
# to one is compared WITH DATA from the first fixture that holds it: every later migration must keep
# those rows as they were. A cache rebuilt on purpose goes through §11.5 and changes this map.
COMPARED_CACHE_ROWS_SINCE_VERSION = {
    "cache_playlist": 7,
    "track": 17,
    "cache_track": 17,
    "my_library_item": 9,
    "my_library_state": 9,
    "library_depth_entry": 10,
    "offline_source_snapshot": 11,
    "download_policy_state": 20,
}


def protected_tables(version: int) -> tuple[str, ...]:
    return tuple(
        table
        for table in PROTECTED_COLUMNS
        if version >= PROTECTED_SINCE_VERSION.get(table, 1)
    )


class MigrationGateError(AssertionError):
    pass


def numbered_paths(directory: Path, suffix: str) -> dict[int, Path]:
    result: dict[int, Path] = {}
    for path in directory.glob(f"*{suffix}"):
        try:
            version = int(path.name.removesuffix(suffix))
        except ValueError:
            continue
        result[version] = path
    return result


def current_schema_version() -> int:
    snapshots = numbered_paths(SCHEMA_SNAPSHOTS, ".db")
    if not snapshots:
        raise MigrationGateError("no numbered SQLDelight schema snapshots found")
    return max(snapshots)


def current_cache_format_version() -> int:
    source = (
        ROOT / "core/src/commonMain/kotlin/com/legitimateapps/dulcet/core/DulcetDatabase.kt"
    ).read_text()
    match = re.search(r"DULCET_CACHE_FORMAT_VERSION:\s*Long\s*=\s*(\d+)", source)
    if match is None:
        raise MigrationGateError("cannot resolve current cache-format version")
    return int(match.group(1))


def table_names(connection: sqlite3.Connection) -> set[str]:
    return {
        row[0]
        for row in connection.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'"
        )
    }


def validate_schema_and_forbidden_column_name_contract(version: int) -> None:
    reservation_document = json.loads(RESERVATIONS.read_text())
    reserved = set(reservation_document["reserved_unpopulated_table_names"])
    declared_implemented = set(reservation_document["implemented_table_names"])
    with sqlite3.connect(SCHEMA_SNAPSHOTS / f"{version}.db") as connection:
        implemented = table_names(connection)
        if declared_implemented != implemented:
            raise MigrationGateError(
                "implemented table registry differs from the schema snapshot: "
                f"declared={sorted(declared_implemented)} actual={sorted(implemented)}"
            )
        missing = REQUIRED_IMPLEMENTED_TABLES - implemented
        if missing:
            raise MigrationGateError(
                f"schema v{version} is missing implemented tables: {sorted(missing)}"
            )
        collision = reserved & implemented
        if collision:
            raise MigrationGateError(
                f"implemented tables remain incorrectly reserved: {sorted(collision)}"
            )
        unaccounted = SCHEMA_INTENT_TABLES - implemented - reserved
        if unaccounted:
            raise MigrationGateError(
                f"schema intent names are neither implemented nor reserved: {sorted(unaccounted)}"
            )
        for table in implemented:
            for column in connection.execute(f'PRAGMA table_info("{table}")'):
                normalized = column[1].lower()
                if "monotonic" in normalized:
                    raise MigrationGateError(
                        f"{table}.{column[1]} persists a forbidden monotonic value"
                    )
                if any(token in normalized for token in ("password", "credential", "secret", "salt")):
                    raise MigrationGateError(
                        f"{table}.{column[1]} is a forbidden credential-bearing column"
                    )


def fixture_versions() -> dict[int, Path]:
    fixtures: dict[int, Path] = {}
    for path in FIXTURES.glob("v*"):
        if not path.is_dir():
            continue
        try:
            version = int(path.name[1:])
        except ValueError:
            continue
        fixtures[version] = path
    return fixtures


def apply_released_migrations(
    connection: sqlite3.Connection,
    fixture_version: int,
    target_version: int,
) -> None:
    migrations = {
        int(path.stem): path
        for path in SQLDELIGHT_ROOT.rglob("*.sqm")
        if path.stem.isdigit()
    }
    for version in range(fixture_version, target_version):
        migration = migrations.get(version)
        if migration is None:
            raise MigrationGateError(
                f"missing SQLDelight migration {version}.sqm for v{version} -> v{version + 1}"
            )
        connection.executescript(migration.read_text())


def reconcile_runtime_metadata(
    connection: sqlite3.Connection,
    target_schema_version: int,
    target_cache_format_version: int,
) -> None:
    connection.execute(
        "UPDATE schema_meta SET schema_version = ?, cache_format_version = ? "
        "WHERE singleton_id = 1",
        (target_schema_version, target_cache_format_version),
    )


def canonical_rows(connection: sqlite3.Connection, table: str) -> list[dict[str, object]]:
    columns = PROTECTED_COLUMNS[table]
    available = {row[1] for row in connection.execute(f'PRAGMA table_info("{table}")')}
    selected_columns = []
    for column in columns:
        if column not in available and table == "scrobble_outbox" and column == "playlist_raw_id":
            selected_columns.append("NULL")
        elif column not in available and table == "queue_entry" and column in (
            "duration_milliseconds", "album_raw_id"
        ):
            # Before v13, the expected value is the cached track's field at upgrade time.
            # Pre-cache schemas and uncached tracks have no metadata to backfill.
            selected_columns.append(
                f'(SELECT "{column}" FROM cache_track WHERE '
                'cache_track.server_id = queue_entry.server_id '
                'AND cache_track.raw_id = queue_entry.raw_id)'
                if "cache_track" in table_names(connection) else "NULL"
            )
        else:
            selected_columns.append(f'"{column}"')
    selected = ", ".join(selected_columns)
    rows = []
    for raw_row in connection.execute(f'SELECT {selected} FROM "{table}"'):
        row: dict[str, object] = {}
        for column, value in zip(columns, raw_row, strict=True):
            row[column] = value.hex() if isinstance(value, bytes) else value
        rows.append(row)
    return sorted(rows, key=lambda row: json.dumps(row, sort_keys=True))


SQL_TOKEN = re.compile(
    r"""'(?:''|[^'])*'|"(?:""|[^"])*"|`(?:``|[^`])*`|\[[^]]*\]|
        --[^\n]*(?:\n|$)|/\*.*?\*/|<=|>=|<>|!=|==|\|\||
        [A-Za-z_][A-Za-z0-9_$]*|(?:\d+(?:\.\d*)?|\.\d+)(?:[Ee][+-]?\d+)?|\S""",
    re.VERBOSE | re.DOTALL,
)


def normalized_sql(sql: str | None) -> str | None:
    if sql is None:
        return None
    tokens: list[str] = []
    for match in SQL_TOKEN.finditer(sql):
        token = match.group(0)
        if token.startswith(("--", "/*")) or token == ";":
            continue
        tokens.append(token if token.startswith("'") else token.lower())
    return " ".join(tokens)


def protected_schema(connection: sqlite3.Connection, version: int) -> dict[str, object]:
    tables: dict[str, object] = {}
    for table in protected_tables(version):
        table_sql_row = connection.execute(
            "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?",
            (table,),
        ).fetchone()
        indexes: list[dict[str, object]] = []
        for index_row in connection.execute(f'PRAGMA index_list("{table}")'):
            index_name = index_row[1]
            index_sql_row = connection.execute(
                "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = ?",
                (index_name,),
            ).fetchone()
            indexes.append(
                {
                    "name": index_name,
                    "unique": index_row[2],
                    "origin": index_row[3],
                    "partial": index_row[4],
                    "sql": normalized_sql(index_sql_row[0] if index_sql_row else None),
                    "columns": [
                        list(column)
                        for column in connection.execute(
                            f'PRAGMA index_xinfo("{index_name}")'
                        )
                    ],
                }
            )
        tables[table] = {
            "sql": normalized_sql(table_sql_row[0] if table_sql_row else None),
            "columns": [
                list(column)
                for column in connection.execute(f'PRAGMA table_xinfo("{table}")')
            ],
            "foreign_keys": [
                list(foreign_key)
                for foreign_key in connection.execute(f'PRAGMA foreign_key_list("{table}")')
            ],
            "indexes": sorted(indexes, key=lambda index: str(index["name"])),
        }
    if version < 12 and "scrobble_outbox" in tables:
        # Compare the pre-12 protected structure, allowing only the specified additive column.
        # The full post-upgrade schema is independently compared with the fresh install below.
        outbox = tables["scrobble_outbox"]
        outbox["columns"] = [column for column in outbox["columns"] if column[1] != "playlist_raw_id"]
        outbox["sql"] = normalized_sql(re.sub(r", playlist_raw_id text(?= ,| \))", "", outbox["sql"]))
    if version < 13 and "queue_entry" in tables:
        queue = tables["queue_entry"]
        queue["columns"] = [column for column in queue["columns"]
                            if column[1] not in ("duration_milliseconds", "album_raw_id")]
        queue["sql"] = normalized_sql(re.sub(
            r", (?:duration_milliseconds integer|album_raw_id text)(?= ,| \))", "", queue["sql"]
        ))
        if version < 2:
            # Schema 2 rebuilt the table to allow the Library source context.
            queue["sql"] = queue["sql"].replace('"queue_entry"', "queue_entry").replace(
                "'library' , ", ""
            )
    triggers = [
        {
            "name": name,
            "table": table,
            "sql": normalized_sql(sql),
        }
        for name, table, sql in connection.execute(
            "SELECT name, tbl_name, sql FROM sqlite_master "
            "WHERE type = 'trigger' ORDER BY name"
        )
    ]
    return {"tables": tables, "triggers": triggers}


SQ_OBJECT_ORDER = {"table": 0, "index": 1, "view": 2, "trigger": 3}
SQ_IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_$]*")


def sq_create_statements() -> list[str]:
    """Every unlabeled CREATE statement in the current .sq files, in file order.

    Those are what SQLDelight's generated schema executes on a fresh install. A labeled query
    (`name:`) and a grouped statement (`name { ... }`) are not schema and are skipped; a statement
    ends at the first `;` outside a BEGIN/CASE ... END, so a trigger body stays whole.
    """
    statements: list[str] = []
    for path in sorted(SQLDELIGHT_ROOT.rglob("*.sq")):
        text = path.read_text()
        tokens = [
            match
            for match in SQL_TOKEN.finditer(text)
            if not match.group(0).startswith(("--", "/*"))
        ]
        index = 0
        while index < len(tokens):
            first = tokens[index].group(0)
            following = tokens[index + 1].group(0) if index + 1 < len(tokens) else None
            if following == "{" and SQ_IDENTIFIER.fullmatch(first):
                depth = 0
                while index < len(tokens):
                    token = tokens[index].group(0)
                    if token == "{":
                        depth += 1
                    elif token == "}":
                        depth -= 1
                        if depth == 0:
                            break
                    index += 1
                index += 1
                continue
            labeled = following == ":" and SQ_IDENTIFIER.fullmatch(first) is not None
            start = index + 2 if labeled else index
            end = start
            depth = 0
            while end < len(tokens):
                token = tokens[end].group(0).lower()
                if token in ("begin", "case"):
                    depth += 1
                elif token == "end":
                    depth -= 1
                elif token == ";" and depth == 0:
                    break
                end += 1
            if not labeled and start < end and tokens[start].group(0).lower() == "create":
                statements.append(text[tokens[start].start() : tokens[end - 1].end()])
            index = end + 1
    return statements


def schema_from_sq() -> sqlite3.Connection:
    """A fresh in-memory database built from the current .sq files alone."""
    ordered: list[tuple[int, str]] = []
    for statement in sq_create_statements():
        words = (normalized_sql(statement) or "").split()
        kind = next((word for word in words[1:4] if word in SQ_OBJECT_ORDER), None)
        if kind is None:
            raise MigrationGateError(f"unrecognised CREATE in the .sq files: {statement[:80]}")
        ordered.append((SQ_OBJECT_ORDER[kind], statement))
    connection = sqlite3.connect(":memory:")
    # Tables before what refers to them; a stable sort keeps file order within each kind.
    for _, statement in sorted(ordered, key=lambda item: item[0]):
        connection.execute(statement)
    return connection


def schema_sql(sql: str | None) -> str | None:
    """[normalized_sql] with quoting of plain identifiers removed: SQLite writes a table it renamed
    as `"name"`, and a table rebuilt by a migration is the same table as the one the .sq creates."""
    normalized = normalized_sql(sql)
    if normalized is None:
        return None
    tokens = []
    for match in SQL_TOKEN.finditer(normalized):
        token = match.group(0)
        if token[:1] in ('"', "`", "[") and SQ_IDENTIFIER.fullmatch(token[1:-1]):
            token = token[1:-1].lower()
        tokens.append(token)
    return " ".join(tokens)


def full_schema(connection: sqlite3.Connection) -> dict[str, dict[str, object]]:
    """Every schema object: its normalized SQL and, for tables and indexes, its structure."""
    schema: dict[str, dict[str, object]] = {}
    for kind, name, table, sql in connection.execute(
        "SELECT type, name, tbl_name, sql FROM sqlite_master "
        "WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
    ).fetchall():
        entry: dict[str, object] = {"on": table, "sql": schema_sql(sql)}
        if kind == "table":
            entry["columns"] = [
                list(column) for column in connection.execute(f'PRAGMA table_xinfo("{name}")')
            ]
            entry["foreign_keys"] = sorted(
                list(foreign_key)[2:]
                for foreign_key in connection.execute(f'PRAGMA foreign_key_list("{name}")')
            )
        elif kind == "index":
            entry["columns"] = [
                list(column) for column in connection.execute(f'PRAGMA index_xinfo("{name}")')
            ]
        schema[f"{kind} {name}"] = entry
    return schema


def schema_differences(
    expected: dict[str, dict[str, object]],
    actual: dict[str, dict[str, object]],
) -> list[str]:
    errors: list[str] = []
    for key in sorted(set(expected) | set(actual)):
        if key not in actual:
            errors.append(f"{key}: missing")
            continue
        if key not in expected:
            errors.append(f"{key}: not in the .sq schema")
            continue
        for field in sorted(set(expected[key]) | set(actual[key])):
            wanted, found = expected[key].get(field), actual[key].get(field)
            if wanted == found:
                continue
            if field == "columns" and key.startswith("table "):
                wanted_names = [column[1] for column in wanted or []]
                found_names = [column[1] for column in found or []]
                missing = [name for name in wanted_names if name not in found_names]
                extra = [name for name in found_names if name not in wanted_names]
                if missing:
                    errors.append(f"{key}: missing columns {missing}")
                if extra:
                    errors.append(f"{key}: extra columns {extra}")
                if not missing and not extra:
                    errors.append(f"{key}: column definitions differ: sq={wanted} actual={found}")
            else:
                errors.append(f"{key}: {field} differs: sq={wanted} actual={found}")
    return errors


def validate_latest_fixture_matches_sq(version: int, fixture: Path) -> int:
    """The newest fixture must be the schema the current .sq files create, object for object.

    Migrating the newest fixture runs no migration at all, and the protected-table comparison sees
    only protected tables, so without this a fixture missing an unprotected column passes the
    gate. Returns the object count.
    """
    with closing(schema_from_sq()) as fresh:
        expected = full_schema(fresh)
    # The positive control: the parse above reproduces SQLDelight's own snapshot of the .sq files,
    # so an empty difference below is the instrument agreeing, not the instrument reading nothing.
    with closing(sqlite3.connect(f"file:{SCHEMA_SNAPSHOTS / f'{version}.db'}?mode=ro", uri=True)) as snapshot:
        errors = schema_differences(expected, full_schema(snapshot))
    if errors:
        raise MigrationGateError(
            f"the .sq schema as parsed differs from SQLDelight's snapshot {version}.db:\n"
            + "\n".join(errors)
        )
    with closing(sqlite3.connect(f"file:{fixture / 'database.db'}?mode=ro", uri=True)) as connection:
        errors = schema_differences(expected, full_schema(connection))
    if errors:
        raise MigrationGateError(
            f"fixture v{version} schema differs from the current .sq files:\n" + "\n".join(errors)
        )
    return len(expected)


def prove_latest_fixture_drift_is_rejected(version: int, fixture: Path) -> None:
    """Negative control: the newest fixture with one column dropped must fail the check above."""
    with tempfile.TemporaryDirectory(prefix="dulcet-fixture-drift-") as temp:
        drifted = Path(temp) / fixture.name
        shutil.copytree(fixture, drifted)
        dropped = None
        with closing(sqlite3.connect(drifted / "database.db")) as connection:
            # The first column SQLite lets go of (not a key, not indexed, not in a constraint).
            for table in sorted(table_names(connection)):
                for column in connection.execute(f'PRAGMA table_info("{table}")').fetchall():
                    try:
                        connection.execute(f'ALTER TABLE "{table}" DROP COLUMN "{column[1]}"')
                    except sqlite3.OperationalError:
                        continue
                    dropped = (table, column[1])
                    break
                if dropped is not None:
                    break
            connection.commit()
        if dropped is None:
            raise MigrationGateError("negative control latest_fixture_drift found no column to drop")
        marker = f"table {dropped[0]}: missing columns ['{dropped[1]}']"
        try:
            validate_latest_fixture_matches_sq(version, drifted)
        except MigrationGateError as failure:
            if marker not in str(failure):
                raise MigrationGateError(
                    f"negative control latest_fixture_drift failed for incomplete reasons; "
                    f"missing {marker!r}\n{failure}"
                ) from failure
            return
    raise MigrationGateError(
        f"negative control latest_fixture_drift was unexpectedly accepted: dropped {dropped}"
    )


def reconcile_download_files(
    downloads: list[dict[str, object]],
    files_root: Path,
) -> tuple[list[dict[str, object]], list[str]]:
    errors: list[str] = []
    referenced: set[str] = set()
    enriched: list[dict[str, object]] = []
    for row in downloads:
        relative = str(row["file_relative_path"])
        pure = PurePosixPath(relative)
        if pure.is_absolute() or ".." in pure.parts:
            errors.append(f"download has unsafe relative path: {relative}")
            enriched.append(row)
            continue
        referenced.add(relative)
        path = files_root.joinpath(*pure.parts)
        enriched_row = dict(row)
        if not path.is_file():
            errors.append(f"missing download file for row: {relative}")
        else:
            content = path.read_bytes()
            enriched_row["reconciled_file_size"] = len(content)
            enriched_row["reconciled_file_sha256"] = hashlib.sha256(content).hexdigest()
            if row["file_size_bytes"] != len(content):
                errors.append(
                    f"download file size differs from row for {relative}: "
                    f"row={row['file_size_bytes']} file={len(content)}"
                )
        enriched.append(enriched_row)
    actual_files = {
        path.relative_to(files_root).as_posix()
        for path in files_root.rglob("*")
        if path.is_file()
    }
    for orphan in sorted(actual_files - referenced):
        errors.append(f"orphan download fixture file: {orphan}")
    return enriched, errors


def protected_state(
    connection: sqlite3.Connection,
    files: Path,
    version: int,
) -> tuple[dict[str, list[dict[str, object]]], list[str]]:
    state: dict[str, list[dict[str, object]]] = {}
    errors: list[str] = []
    for table in protected_tables(version):
        try:
            state[table] = canonical_rows(connection, table)
        except sqlite3.DatabaseError as failure:
            errors.append(f"{table}: cannot read protected rows: {failure}")
            state[table] = []
    downloads, file_errors = reconcile_download_files(state["download"], files)
    state["download"] = downloads
    errors.extend(file_errors)
    return state, errors


def pin_coverage_errors(connection: sqlite3.Connection) -> list[str]:
    """CONF-81: every download and queue entry pins its track, and every pin names a cached row."""
    errors: list[str] = []
    for table, reason in (("download", "download"), ("queue_entry", "queue")):
        for server_id, raw_id in connection.execute(
            f'SELECT server_id, raw_id FROM "{table}" AS source WHERE NOT EXISTS ('
            "SELECT 1 FROM cache_pin AS pin WHERE pin.server_id = source.server_id "
            "AND pin.item_kind = 'track' AND pin.raw_id = source.raw_id AND pin.reason = ?)",
            (reason,),
        ):
            errors.append(f"missing pin: {table} row {server_id}/{raw_id} has no {reason} pin")
    for server_id, kind, raw_id in connection.execute(
        "SELECT server_id, item_kind, raw_id FROM cache_pin AS pin WHERE "
        "(item_kind = 'track' AND NOT EXISTS (SELECT 1 FROM cache_track AS t "
        "WHERE t.server_id = pin.server_id AND t.raw_id = pin.raw_id)) OR "
        "(item_kind = 'album' AND NOT EXISTS (SELECT 1 FROM cache_album AS a "
        "WHERE a.server_id = pin.server_id AND a.raw_id = pin.raw_id))"
    ):
        errors.append(f"pinned {kind} has no cache row: {server_id}/{raw_id}")
    return errors


def check_constraints(create_sql: str) -> list[str]:
    """The CHECK constraints of a CREATE TABLE statement, each its parenthesised expression with all
    whitespace removed, sorted: where a constraint sits in the text, and how the text is laid out,
    differ between an upgraded table and a fresh one; what it checks does not."""
    checks: list[str] = []
    for match in re.finditer(r"\bCHECK\s*\(", create_sql, flags=re.IGNORECASE):
        depth, start = 0, match.end() - 1
        quote = None
        for position in range(start, len(create_sql)):
            character = create_sql[position]
            if quote is not None:
                if character == quote:
                    quote = None
                continue
            if character in "'\"":
                quote = character
            elif character == "(":
                depth += 1
            elif character == ")":
                depth -= 1
                if depth == 0:
                    checks.append(re.sub(r"\s+", "", create_sql[start:position + 1]))
                    break
        else:
            raise MigrationGateError(f"unbalanced CHECK constraint in: {create_sql}")
    return sorted(checks)


def table_structure(connection: sqlite3.Connection) -> dict[str, dict[str, object]]:
    """Every table and index as SQLite reports its structure: a table's columns in order (name,
    type, NOT NULL, default, key position, hidden), its foreign keys, its implicit indexes (the
    UNIQUE and PRIMARY KEY constraints SQLite backs with `sqlite_autoindex_*`, compared by what they
    index, not by their numbered names) and its CHECK constraints; a named index's table and
    columns. The CREATE text as a whole is deliberately not compared: SQLite records `ALTER TABLE
    ... ADD COLUMN` by editing the stored text, so an upgraded table and a fresh one are the same
    table with different text."""
    structure: dict[str, dict[str, object]] = {}
    for kind, name, table, sql in connection.execute(
        "SELECT type, name, tbl_name, sql FROM sqlite_master "
        "WHERE type IN ('table', 'index') AND name NOT LIKE 'sqlite_%' ORDER BY type, name"
    ).fetchall():
        entry: dict[str, object] = {"on": table}
        if kind == "table":
            entry["columns"] = [
                list(column) for column in connection.execute(f'PRAGMA table_xinfo("{name}")')
            ]
            entry["foreign_keys"] = sorted(
                list(foreign_key)[2:]
                for foreign_key in connection.execute(f'PRAGMA foreign_key_list("{name}")')
            )
            entry["implicit_indexes"] = sorted(
                (
                    [unique, origin, partial]
                    + [
                        list(column)[1:]
                        for column in connection.execute(f'PRAGMA index_xinfo("{index}")')
                    ]
                    for _, index, unique, origin, partial in connection.execute(
                        f'PRAGMA index_list("{name}")'
                    )
                    if origin in ("u", "pk")
                ),
                key=repr,
            )
            entry["checks"] = check_constraints(sql)
        else:
            entry["columns"] = [
                list(column) for column in connection.execute(f'PRAGMA index_xinfo("{name}")')
            ]
        structure[f"{kind} {name}"] = entry
    return structure


def fresh_install_structure(version: int) -> dict[str, dict[str, object]]:
    """The schema a fresh install of [version] creates: SQLDelight's own snapshot of the .sq files."""
    snapshot = SCHEMA_SNAPSHOTS / f"{version}.db"
    connection = sqlite3.connect(f"file:{snapshot}?mode=ro", uri=True)
    try:
        structure = table_structure(connection)
    finally:
        connection.close()
    # The instrument must have read a schema, or every comparison with it is vacuous.
    if not any(key.startswith("table ") for key in structure):
        raise MigrationGateError(f"fresh-install snapshot {snapshot.name} holds no tables")
    return structure


def upgrade_structure_errors(
    expected: dict[str, dict[str, object]],
    actual: dict[str, dict[str, object]],
) -> list[str]:
    """How an upgraded database differs from a fresh install of the same version."""
    errors: list[str] = []
    for key in sorted(set(expected) | set(actual)):
        if key not in actual:
            errors.append(f"{key}: missing")
            continue
        if key not in expected:
            errors.append(f"{key}: not in a fresh install")
            continue
        for field in sorted(set(expected[key]) | set(actual[key])):
            wanted, found = expected[key].get(field), actual[key].get(field)
            if wanted == found:
                continue
            if field == "columns" and key.startswith("table "):
                wanted_names = [column[1] for column in wanted or []]
                found_names = [column[1] for column in found or []]
                missing = [name for name in wanted_names if name not in found_names]
                extra = [name for name in found_names if name not in wanted_names]
                if missing:
                    errors.append(f"{key}: missing columns {missing}")
                if extra:
                    errors.append(f"{key}: extra columns {extra}")
                if not missing and not extra:
                    errors.append(f"{key}: column definitions differ: fresh={wanted} upgraded={found}")
            else:
                errors.append(f"{key}: {field} differs: fresh={wanted} upgraded={found}")
    return errors


def compared_cache_rows(
    connection: sqlite3.Connection,
    version: int,
) -> dict[str, tuple[list[str], list[dict[str, object]]]]:
    """Each compared cache table the fixture [version] holds: its columns, and its rows by them."""
    compared: dict[str, tuple[list[str], list[dict[str, object]]]] = {}
    for table, since in COMPARED_CACHE_ROWS_SINCE_VERSION.items():
        if version < since:
            continue
        columns = [column[1] for column in connection.execute(f'PRAGMA table_info("{table}")')]
        compared[table] = (columns, cache_rows(connection, table, columns))
    return compared


def cache_rows(
    connection: sqlite3.Connection,
    table: str,
    columns: list[str],
) -> list[dict[str, object]]:
    selected = ", ".join(f'"{column}"' for column in columns)
    rows = [
        {column: value.hex() if isinstance(value, bytes) else value for column, value in zip(columns, row, strict=True)}
        for row in connection.execute(f'SELECT {selected} FROM "{table}"')
    ]
    return sorted(rows, key=lambda row: json.dumps(row, sort_keys=True))


def assert_fixture_preserved(
    database: Path,
    files: Path,
    expected_state: dict[str, list[dict[str, object]]],
    expected_schema: dict[str, object],
    source_metadata: tuple[int, int, int],
    target_version: int,
    target_cache_format_version: int,
    expected_cache_rows: dict[str, tuple[list[str], list[dict[str, object]]]] | None = None,
) -> None:
    errors: list[str] = []
    source_version = source_metadata[0]
    with sqlite3.connect(database) as connection:
        actual, state_errors = protected_state(connection, files, source_version)
        errors.extend(state_errors)
        actual_schema = protected_schema(connection, source_version)
        if target_version >= PIN_COVERAGE_SINCE_VERSION:
            errors.extend(pin_coverage_errors(connection))
        # An upgrade must end where a fresh install starts: the same tables, columns and indexes.
        if target_version == current_schema_version():
            structure_errors = upgrade_structure_errors(
                fresh_install_structure(target_version), table_structure(connection)
            )
            if structure_errors:
                errors.append(
                    f"upgraded schema differs from a fresh install of v{target_version}:\n"
                    + "\n".join(structure_errors)
                )
        for table, (columns, rows) in (expected_cache_rows or {}).items():
            try:
                found = cache_rows(connection, table, columns)
            except sqlite3.DatabaseError as failure:
                errors.append(f"{table}: cannot read compared cache rows: {failure}")
                continue
            if found != rows:
                errors.append(
                    f"{table}: compared cache rows changed\n"
                    f"expected={json.dumps(rows, sort_keys=True)}\n"
                    f"actual={json.dumps(found, sort_keys=True)}"
                )
        metadata = connection.execute(
            "SELECT schema_version, cache_format_version, committed_generation "
            "FROM schema_meta WHERE singleton_id = 1"
        ).fetchone()
        actual["schema_meta"] = list(metadata) if metadata is not None else None
    for table in protected_tables(source_version):
        if actual[table] != expected_state[table]:
            errors.append(
                f"{table}: protected rows changed\n"
                f"expected={json.dumps(expected_state[table], sort_keys=True)}\n"
                f"actual={json.dumps(actual[table], sort_keys=True)}"
            )
    if actual_schema != expected_schema:
        errors.append(
            "protected schema or trigger definitions changed\n"
            f"expected={json.dumps(expected_schema, sort_keys=True)}\n"
            f"actual={json.dumps(actual_schema, sort_keys=True)}"
        )
    expected_metadata = [
        target_version,
        target_cache_format_version,
        source_metadata[2],
    ]
    if actual["schema_meta"] != expected_metadata:
        errors.append(
            "schema_meta: target version/cache format or committed generation changed incorrectly\n"
            f"expected={json.dumps(expected_metadata)}\n"
            f"actual={json.dumps(actual['schema_meta'])}"
        )
    if errors:
        raise MigrationGateError("\n".join(errors))


def migrate_and_assert_fixture(
    fixture_version: int,
    fixture: Path,
    target_version: int,
    destructive_sql: str | None = None,
    target_cache_format_version: int | None = None,
) -> None:
    if target_cache_format_version is None:
        target_cache_format_version = current_cache_format_version()
    with tempfile.TemporaryDirectory(prefix=f"dulcet-migration-v{fixture_version}-") as temp:
        work = Path(temp)
        database = work / "database.db"
        files = work / "files"
        shutil.copy2(fixture / "database.db", database)
        shutil.copytree(fixture / "files", files)
        with sqlite3.connect(database) as connection:
            connection.execute(f"PRAGMA foreign_keys = {SHIPPING_FOREIGN_KEYS}")
            actual_foreign_keys = connection.execute("PRAGMA foreign_keys").fetchone()
            if actual_foreign_keys != (SHIPPING_FOREIGN_KEYS,):
                raise MigrationGateError(
                    "cannot configure the shipping foreign_keys pragma state: "
                    f"expected={SHIPPING_FOREIGN_KEYS} actual={actual_foreign_keys}"
                )
            source_metadata = connection.execute(
                "SELECT schema_version, cache_format_version, committed_generation "
                "FROM schema_meta WHERE singleton_id = 1"
            ).fetchone()
            if source_metadata is None or source_metadata[0] != fixture_version:
                raise MigrationGateError(
                    f"fixture v{fixture_version} schema_meta has the wrong source version: "
                    f"actual={source_metadata}"
                )
            expected_state, fixture_errors = protected_state(connection, files, fixture_version)
            if fixture_errors:
                raise MigrationGateError(
                    "invalid pre-migration fixture:\n" + "\n".join(fixture_errors)
                )
            expected_schema = protected_schema(connection, fixture_version)
            expected_cache_rows = compared_cache_rows(connection, fixture_version)
            apply_released_migrations(connection, fixture_version, target_version)
            reconcile_runtime_metadata(
                connection,
                target_version,
                target_cache_format_version,
            )
            if destructive_sql is not None:
                connection.executescript(destructive_sql)
            connection.commit()
        assert_fixture_preserved(
            database,
            files,
            expected_state,
            expected_schema,
            source_metadata,
            target_version,
            target_cache_format_version,
            expected_cache_rows,
        )


def prove_cache_format_bump_is_legal(fixture: Path, version: int) -> None:
    migrate_and_assert_fixture(
        fixture_version=version,
        fixture=fixture,
        target_version=version,
        target_cache_format_version=current_cache_format_version() + 1,
    )


NEGATIVE_CONTROLS = (
    (
        "trigger_change",
        """
        CREATE TRIGGER delete_scrobbles_after_resume_insert
        AFTER INSERT ON resume_position
        BEGIN
          DELETE FROM scrobble_outbox;
        END;
        """,
        ("protected schema or trigger definitions changed",),
    ),
    (
        "scrobble_session_key_collapse",
        """
        ALTER TABLE scrobble_outbox RENAME TO scrobble_outbox_before_key_collapse;
        CREATE TABLE scrobble_outbox (
          server_id TEXT NOT NULL,
          raw_id TEXT NOT NULL,
          session_start_wall_clock INTEGER NOT NULL,
          created_at_wall_clock INTEGER NOT NULL,
          attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
          PRIMARY KEY (server_id, raw_id)
        );
        INSERT OR IGNORE INTO scrobble_outbox
        SELECT * FROM scrobble_outbox_before_key_collapse;
        DROP TABLE scrobble_outbox_before_key_collapse;
        """,
        (
            "scrobble_outbox: protected rows changed",
            "protected schema or trigger definitions changed",
        ),
    ),
    (
        "download_profile_key_collapse",
        """
        ALTER TABLE download RENAME TO download_before_key_collapse;
        CREATE TABLE download (
          server_id TEXT NOT NULL,
          raw_id TEXT NOT NULL,
          transcode_profile TEXT NOT NULL,
          download_id TEXT NOT NULL,
          state TEXT NOT NULL CHECK (
            state IN ('queued', 'downloading', 'interrupted', 'complete', 'stale')
          ),
          file_relative_path TEXT NOT NULL,
          expected_byte_length INTEGER,
          file_size_bytes INTEGER NOT NULL DEFAULT 0 CHECK (file_size_bytes >= 0),
          platform_resume_data BLOB,
          resume_data_created_at_wall_clock INTEGER,
          PRIMARY KEY (server_id, raw_id),
          UNIQUE (download_id),
          UNIQUE (file_relative_path),
          CHECK (expected_byte_length IS NULL OR expected_byte_length >= 0)
        );
        INSERT OR IGNORE INTO download
        SELECT * FROM download_before_key_collapse;
        DROP TABLE download_before_key_collapse;
        """,
        (
            "download: protected rows changed",
            "protected schema or trigger definitions changed",
        ),
    ),
    (
        "mutation_constraints_stripped",
        """
        ALTER TABLE mutation_outbox RENAME TO mutation_outbox_before_constraints_stripped;
        CREATE TABLE mutation_outbox (
          server_id TEXT,
          target_id TEXT,
          field TEXT,
          value TEXT,
          local_sequence INTEGER,
          wall_clock INTEGER
        );
        INSERT INTO mutation_outbox
        SELECT * FROM mutation_outbox_before_constraints_stripped;
        DROP TABLE mutation_outbox_before_constraints_stripped;
        """,
        ("protected schema or trigger definitions changed",),
    ),
    (
        "predicate_deletes",
        """
        DELETE FROM scrobble_outbox WHERE attempt_count = 0;
        DELETE FROM mutation_outbox WHERE field = 'favorite';
        DELETE FROM download WHERE state IN ('queued', 'stale');
        DELETE FROM resume_position WHERE position_milliseconds < 1000;
        DELETE FROM queue_entry WHERE queue_entry_id = 'queue:alpha-1';
        """,
        tuple(f"{table}: protected rows changed" for table in protected_tables(1)),
    ),
    (
        "download_resume_data_nulled",
        """
        UPDATE download
        SET platform_resume_data = NULL,
            resume_data_created_at_wall_clock = NULL;
        """,
        ("download: protected rows changed",),
    ),
    (
        "position_units_reinterpreted",
        """
        UPDATE resume_position
        SET position_milliseconds = position_milliseconds / 1000;
        """,
        ("resume_position: protected rows changed",),
    ),
    (
        "session_wall_clock_failed_conversion",
        """
        UPDATE scrobble_outbox
        SET session_start_wall_clock =
          CAST('invalid-' || session_start_wall_clock AS INTEGER) + rowid;
        """,
        ("scrobble_outbox: protected rows changed",),
    ),
    (
        "forged_golden_values",
        """
        UPDATE resume_position SET position_milliseconds = 0;
        UPDATE scrobble_outbox SET attempt_count = 0;
        """,
        (
            "scrobble_outbox: protected rows changed",
            "resume_position: protected rows changed",
        ),
    ),
)


# Pin controls run on the first fixture that the pin rules apply to, migrated to the current
# schema, so they exercise the introducing migration and every later one.
PIN_NEGATIVE_CONTROLS = (
    (
        "queue_pins_dropped",
        "DELETE FROM cache_pin WHERE reason = 'queue';",
        ("missing pin: queue_entry row",),
    ),
    (
        "pinned_rows_dropped",
        "DELETE FROM cache_track WHERE metadata_missing = 1;",
        ("pinned track has no cache row",),
    ),
)
# The upgrade controls run on the fixture before the one that added the compared cache columns,
# migrated to the current schema; the cache-row controls on the first fixture that holds them.
UPGRADE_NEGATIVE_CONTROLS = (
    (
        "added_column_dropped",
        "ALTER TABLE cache_playlist DROP COLUMN readonly;",
        (
            "upgraded schema differs from a fresh install",
            "table cache_playlist: missing columns ['readonly']",
        ),
    ),
)
# The structure controls run on the newest fixture: each rebuilds one table as the same columns,
# keys and rows, less one constraint, which only the implicit-index or CHECK comparison can see.
STRUCTURE_NEGATIVE_CONTROLS = (
    (
        "implicit_unique_added",
        "CREATE TABLE cache_binding_rebuilt (server_id TEXT NOT NULL PRIMARY KEY, "
        "normalized_base_url TEXT NOT NULL, username TEXT NOT NULL, created_at_wall INTEGER NOT NULL, "
        "UNIQUE (normalized_base_url, username)); "
        "INSERT INTO cache_binding_rebuilt SELECT * FROM cache_binding; "
        "DROP TABLE cache_binding; "
        "ALTER TABLE cache_binding_rebuilt RENAME TO cache_binding;",
        (
            "upgraded schema differs from a fresh install",
            "table cache_binding: implicit_indexes differs",
        ),
    ),
    (
        "implicit_primary_key_reordered",
        "CREATE TABLE cache_epoch_rebuilt (server_id TEXT NOT NULL, last_scan TEXT, "
        "folder_ids TEXT NOT NULL, scanning INTEGER NOT NULL CHECK (scanning IN (0, 1)), "
        "read_at_wall INTEGER NOT NULL, PRIMARY KEY (server_id DESC)); "
        "INSERT INTO cache_epoch_rebuilt SELECT * FROM cache_epoch; "
        "DROP TABLE cache_epoch; "
        "ALTER TABLE cache_epoch_rebuilt RENAME TO cache_epoch;",
        (
            "upgraded schema differs from a fresh install",
            "table cache_epoch: implicit_indexes differs",
        ),
    ),
    (
        "check_dropped",
        "CREATE TABLE cache_meta_rebuilt (singleton_id INTEGER NOT NULL PRIMARY KEY, "
        "last_issued INTEGER NOT NULL CHECK (last_issued >= 0), "
        "normalization_version INTEGER NOT NULL CHECK (normalization_version >= 0)); "
        "INSERT INTO cache_meta_rebuilt SELECT * FROM cache_meta; "
        "DROP TABLE cache_meta; "
        "ALTER TABLE cache_meta_rebuilt RENAME TO cache_meta;",
        (
            "upgraded schema differs from a fresh install",
            "table cache_meta: checks differs",
        ),
    ),
)
CACHE_ROW_NEGATIVE_CONTROLS = (
    (
        "added_fields_cleared",
        "UPDATE cache_playlist SET comment = NULL, is_public = NULL, readonly = NULL;",
        ("cache_playlist: compared cache rows changed",),
    ),
)
# Device-only Library choices cannot be reconstructed from the server.
LIBRARY_DEPTH_NEGATIVE_CONTROLS = (
    (
        "library_category_values_replaced",
        "UPDATE library_depth_entry SET value = '[\"title\",\"all\"]' WHERE category = 'category'",
        ("library_depth_entry: compared cache rows changed",),
    ),
    (
        "library_pins_and_recents_deleted",
        "DELETE FROM library_depth_entry WHERE category IN ('pin.album', 'search')",
        ("library_depth_entry: compared cache rows changed",),
    ),
    (
        "library_account_namespace_dropped",
        "DELETE FROM library_depth_entry WHERE server_id = 'server:fixture-beta'",
        ("library_depth_entry: compared cache rows changed",),
    ),
)

OFFLINE_LIBRARY_NEGATIVE_CONTROLS = (
    (
        "offline_settings_reset_to_defaults",
        "UPDATE offline_library_settings SET automatic_downloads = 1, cache_budget_bytes = 1073741824;",
        ("offline_library_settings: protected rows changed",),
    ),
    (
        "offline_settings_account_deleted",
        "DELETE FROM offline_library_settings WHERE server_id = 'server:fixture-beta';",
        ("offline_library_settings: protected rows changed",),
    ),
    (
        "explicit_download_ownership_lost",
        "UPDATE offline_media_retention SET explicit_download = 0 WHERE explicit_download = 1;",
        ("offline_media_retention: protected rows changed",),
    ),
    (
        "automatic_download_ownership_lost",
        "UPDATE offline_media_retention SET automatic_download = 0 WHERE automatic_download = 1;",
        ("offline_media_retention: protected rows changed",),
    ),
    (
        "offline_retention_profile_deleted",
        "DELETE FROM offline_media_retention WHERE transcode_profile = 'transcode:opus-192k';",
        ("offline_media_retention: protected rows changed",),
    ),
    (
        "offline_retention_account_deleted",
        "DELETE FROM offline_media_retention WHERE server_id = 'server:fixture-beta';",
        ("offline_media_retention: protected rows changed",),
    ),
    (
        "offline_source_snapshots_discarded",
        "DELETE FROM offline_source_snapshot;",
        ("offline_source_snapshot: compared cache rows changed",),
    ),
)

# Once download/queue pins exist in a released fixture they are protected rows like any other.
PROTECTED_PIN_NEGATIVE_CONTROLS = (
    (
        "download_pins_dropped",
        "DELETE FROM cache_pin WHERE reason = 'download';",
        ("cache_pin: protected rows changed", "missing pin: download row"),
    ),
)


def prove_negative_controls(
    fixture: Path,
    fixture_version: int,
    target_version: int,
    controls: tuple[tuple[str, str, tuple[str, ...]], ...],
) -> None:
    for name, sql, required_evidence in controls:
        try:
            migrate_and_assert_fixture(fixture_version, fixture, target_version, sql)
        except MigrationGateError as failure:
            message = str(failure)
            missing = {marker for marker in required_evidence if marker not in message}
            if missing:
                raise MigrationGateError(
                    f"negative control {name} failed for incomplete reasons; "
                    f"missing {sorted(missing)}\n{message}"
                ) from failure
            continue
        raise MigrationGateError(f"negative control {name} was unexpectedly accepted")


def write_forged_expected_file(fixture: Path, version: int, sql: str) -> None:
    with tempfile.TemporaryDirectory(prefix="dulcet-forged-golden-") as temp:
        shadow_database = Path(temp) / "database.db"
        shutil.copy2(fixture / "database.db", shadow_database)
        with sqlite3.connect(shadow_database) as connection:
            connection.executescript(sql)
            forged_state, errors = protected_state(connection, fixture / "files", version)
            if errors:
                raise MigrationGateError(
                    "cannot build forged expected file:\n" + "\n".join(errors)
                )
            metadata = connection.execute(
                "SELECT schema_version, cache_format_version, committed_generation "
                "FROM schema_meta WHERE singleton_id = 1"
            ).fetchone()
    if metadata is None:
        raise MigrationGateError("cannot build forged expected file without schema_meta")
    forged_state["schema_meta"] = {
        "source_schema_version": version,
        "cache_format_version": metadata[1],
        "committed_generation": metadata[2],
    }
    (fixture / "expected.json").write_text(
        json.dumps(forged_state, indent=2, sort_keys=True) + "\n"
    )


def prove_destructive_migrations_are_rejected(fixture: Path, version: int) -> None:
    for name, sql, required_evidence in NEGATIVE_CONTROLS:
        temporary_fixture = None
        try:
            control_fixture = fixture
            if name == "forged_golden_values":
                temporary_fixture = tempfile.TemporaryDirectory(
                    prefix="dulcet-forged-fixture-"
                )
                control_fixture = Path(temporary_fixture.name) / fixture.name
                shutil.copytree(fixture, control_fixture)
                write_forged_expected_file(control_fixture, version, sql)
            try:
                migrate_and_assert_fixture(version, control_fixture, version, sql)
            except MigrationGateError as failure:
                message = str(failure)
                missing = {marker for marker in required_evidence if marker not in message}
                if missing:
                    raise MigrationGateError(
                        f"negative control {name} failed for incomplete reasons; "
                        f"missing {sorted(missing)}\n{message}"
                    ) from failure
                continue
            raise MigrationGateError(f"negative control {name} was unexpectedly accepted")
        finally:
            if temporary_fixture is not None:
                temporary_fixture.cleanup()


def main() -> None:
    current = current_schema_version()
    validate_schema_and_forbidden_column_name_contract(current)
    fixtures = fixture_versions()
    expected_versions = set(range(1, current + 1))
    if set(fixtures) != expected_versions:
        raise MigrationGateError(
            f"fixture versions differ from released schemas: "
            f"expected={sorted(expected_versions)} actual={sorted(fixtures)}"
        )
    latest_objects = validate_latest_fixture_matches_sq(current, fixtures[current])
    prove_latest_fixture_drift_is_rejected(current, fixtures[current])
    for version, fixture in sorted(fixtures.items()):
        migrate_and_assert_fixture(version, fixture, current)
    compared_since = COMPARED_CACHE_ROWS_SINCE_VERSION["cache_playlist"]
    with sqlite3.connect(f"file:{fixtures[compared_since] / 'database.db'}?mode=ro", uri=True) as connection:
        compared_rows = compared_cache_rows(connection, compared_since)["cache_playlist"][1]
    # The control for the row comparison: the fixture carries the added fields WITH values, so the
    # comparison above compared data, not two empty lists.
    stated = [row for row in compared_rows if None not in (row["comment"], row["is_public"], row["readonly"])]
    if not stated:
        raise MigrationGateError(
            f"fixture v{compared_since} holds no cache_playlist row with its added fields stated"
        )
    prove_cache_format_bump_is_legal(fixtures[current], current)
    prove_destructive_migrations_are_rejected(fixtures[1], 1)
    pin_fixture_version = PIN_COVERAGE_SINCE_VERSION - 1
    prove_negative_controls(
        fixtures[pin_fixture_version], pin_fixture_version, current, PIN_NEGATIVE_CONTROLS
    )
    protected_pin_version = PROTECTED_SINCE_VERSION["cache_pin"]
    prove_negative_controls(
        fixtures[protected_pin_version],
        protected_pin_version,
        current,
        PROTECTED_PIN_NEGATIVE_CONTROLS,
    )
    prove_negative_controls(
        fixtures[compared_since - 1], compared_since - 1, current, UPGRADE_NEGATIVE_CONTROLS
    )
    prove_negative_controls(
        fixtures[compared_since], compared_since, current, CACHE_ROW_NEGATIVE_CONTROLS
    )
    prove_negative_controls(fixtures[current], current, current, STRUCTURE_NEGATIVE_CONTROLS)
    depth_version = COMPARED_CACHE_ROWS_SINCE_VERSION["library_depth_entry"]
    prove_negative_controls(fixtures[depth_version], depth_version, current, LIBRARY_DEPTH_NEGATIVE_CONTROLS)
    offline_version = PROTECTED_SINCE_VERSION["offline_media_retention"]
    prove_negative_controls(fixtures[offline_version], offline_version, current, OFFLINE_LIBRARY_NEGATIVE_CONTROLS)
    loudness_controls = tuple(
        (f"{table}_loudness_erased", f"UPDATE {table} SET track_gain_db = NULL, track_peak = NULL;",
         (f"{table}: compared cache rows changed",))
        for table in ("track", "cache_track")
    )
    prove_negative_controls(fixtures[18], 18, current, loudness_controls)
    library_shows_controls = (
        ("my_library_shows_erased", "UPDATE my_library_state SET shows_everything = 0, can_choose_shows = 0;",
         ("my_library_state: compared cache rows changed",)),
    )
    prove_negative_controls(fixtures[19], 19, current, library_shows_controls)
    download_format_controls = (
        ("download_format_erased",
         "UPDATE download_policy_state SET delivered_codec = NULL, delivered_bitrate_kbps = NULL, transfer_quality = NULL;",
         ("download_policy_state: compared cache rows changed",)),
    )
    prove_negative_controls(fixtures[20], 20, current, download_format_controls)
    library_added_controls = (("my_library_added_time_erased", "UPDATE my_library_item SET added_at = NULL;",
                               ("my_library_item: compared cache rows changed",)),)
    prove_negative_controls(fixtures[21], 21, current, library_added_controls)
    song_genre_controls = (("song_genre_erased", "UPDATE cache_track SET genre = NULL;",
                            ("cache_track: compared cache rows changed",)),)
    prove_negative_controls(fixtures[22], 22, current, song_genre_controls)
    playlist_library_controls = (
        ("playlist_library_erased", "UPDATE cache_playlist SET owner_name = NULL, in_library = NULL, shared = NULL, "
         "may_rename = NULL, may_publish = NULL, may_delete = NULL, people = NULL, added_by = NULL;", ("cache_playlist: compared cache rows changed",)),
        ("playlist_right_erased", "UPDATE my_library_state SET playlist_libraries = 0, publishes_playlists = 0;",
         ("my_library_state: compared cache rows changed",)),
    )
    prove_negative_controls(fixtures[23], 23, current, playlist_library_controls)
    playlist_people_controls = (("playlist_people_erased", "UPDATE cache_playlist SET people_names = NULL, is_new = NULL;",
                                 ("cache_playlist: compared cache rows changed",)),)
    prove_negative_controls(fixtures[24], 24, current, playlist_people_controls)
    download_size_controls = (("source_sizes_erased",
                               "UPDATE download_policy_state SET installed_source_size_bytes = NULL, transfer_source_size_bytes = NULL;",
                               ("download_policy_state: compared cache rows changed",)),)
    prove_negative_controls(fixtures[25], 25, current, download_size_controls)
    context_controls = (("playlist_context_erased", "UPDATE scrobble_outbox SET playlist_raw_id = NULL;",
                         ("scrobble_outbox: protected rows changed",)),)
    prove_negative_controls(fixtures[current], current, current, context_controls)
    queue_controls = (
        ("queue_row_erased", "DELETE FROM queue_entry WHERE queue_entry_id = 'queue:alpha-1';",
         ("queue_entry: protected rows changed",)),
        ("queue_metadata_erased", "UPDATE queue_entry SET duration_milliseconds = NULL, album_raw_id = NULL;",
         ("queue_entry: protected rows changed",)),
        ("queue_unknown_metadata_invented", "UPDATE queue_entry SET duration_milliseconds = 0 "
         "WHERE duration_milliseconds IS NULL;", ("queue_entry: protected rows changed",)),
    )
    prove_negative_controls(fixtures[current], current, current, queue_controls)
    control_count = (
        len(context_controls) + len(queue_controls) + len(loudness_controls)
        + len(library_shows_controls) + len(download_format_controls) + len(library_added_controls) + len(song_genre_controls)
        + len(playlist_library_controls) + len(playlist_people_controls) + len(download_size_controls)
        +         len(NEGATIVE_CONTROLS)
        + len(PIN_NEGATIVE_CONTROLS)
        + len(PROTECTED_PIN_NEGATIVE_CONTROLS)
        + len(UPGRADE_NEGATIVE_CONTROLS)
        + len(CACHE_ROW_NEGATIVE_CONTROLS)
        + len(STRUCTURE_NEGATIVE_CONTROLS)
        + len(LIBRARY_DEPTH_NEGATIVE_CONTROLS)
        + len(OFFLINE_LIBRARY_NEGATIVE_CONTROLS)
        + 1  # latest_fixture_drift
    )
    print(
        f"Migration gate valid: {len(fixtures)} fixture database(s), "
        f"{len(protected_tables(current))} protected table comparisons at v{current}, "
        f"pin coverage from v{PIN_COVERAGE_SINCE_VERSION}, "
        f"every fixture upgraded to v{current} equal to a fresh install "
        f"({len(fresh_install_structure(current))} tables and named indexes, with implicit "
        f"indexes and CHECK constraints), "
        f"cache_playlist rows compared from v{compared_since} ({len(compared_rows)} rows, "
        f"{len(stated)} with the added fields stated), "
        f"library_depth_entry rows compared from v{depth_version}, "
        f"offline settings/retention protected and source snapshots compared from v{offline_version}, "
        f"fixture v{current} equal to the .sq schema ({latest_objects} objects), "
        f"download file reconciliation, and {control_count} explicit destructive "
        "negative controls"
    )


if __name__ == "__main__":
    main()
