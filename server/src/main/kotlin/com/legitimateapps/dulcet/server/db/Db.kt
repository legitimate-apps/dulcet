package com.legitimateapps.dulcet.server.db

import com.legitimateapps.dulcet.server.plain
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock
import org.slf4j.LoggerFactory
import kotlin.concurrent.withLock

/**
 * One SQLite database file in WAL mode: one connection that writes, behind a lock, and a few that
 * only read. A [read] sees the last committed state for as long as it runs and never waits for a
 * [write], however long that one takes; a transaction is a [write] block.
 */
class Db private constructor(
    private val connection: Connection,
    val file: Path,
    private val temporary: Path? = null,
    private val readerCacheKib: Int = READER_CACHE_KIB,
    private val busyTimeoutMillis: Int = DEFAULT_BUSY_TIMEOUT_MILLIS,
) : AutoCloseable {
    private val lock = ReentrantLock()

    /** Connections for [read], opened when needed and reused warmest first. */
    private val readers = java.util.concurrent.ConcurrentLinkedDeque<Connection>()
    private val readerSlots = Semaphore(READERS)
    @Volatile internal var closed = false
        private set
    @Volatile private var replacing: Thread? = null

    /** What this thread's outermost [read] is reading, so that nested ones share its snapshot. */
    private class Reading(val connection: Connection) {
        var wantsToWrite = false
        fun refuse(): Nothing { wantsToWrite = true; throw ReadWantsToWrite() }
    }
    private val reading = ThreadLocal<Reading>()

    /** Thrown to leave a [read] that turns out to write; it then runs again as a write. */
    private class ReadWantsToWrite : RuntimeException("A read has to write", null, false, false)

    /** Internal, opt-in work accounting. Never receives bound parameters or result rows. */
    internal interface WorkObserver {
        fun statement(sql: String)
        fun transaction(write: Boolean)
        fun statementFinished(sql: String, nanos: Long) {}
        fun transactionFinished(write: Boolean, nanos: Long) {}
    }
    @Volatile internal var workObserver: WorkObserver? = null

    /** Keeps every other writer out for several transactions. Readers go on. */
    fun <T> exclusive(block: () -> T): T = lock.withLock(block)

    /** [exclusive] for putting another database in place: reads that start meanwhile wait too. */
    fun <T> replacing(block: () -> T): T = lock.withLock {
        if (replacing != null) return@withLock block()
        replacing = Thread.currentThread()
        try { block() } finally { replacing = null }
    }

    /**
     * Gives the disk back what the file no longer uses, when that is most of it. It rewrites what
     * is left, so it does nothing unless a cleanup has emptied a large table.
     */
    fun releaseUnusedSpace() = lock.withLock {
        check(connection.autoCommit) { "Cannot shrink the file during a transaction" }
        connection.createStatement().use { statement ->
            fun pages(name: String) = statement.executeQuery("PRAGMA $name").use { it.next(); it.getLong(1) }
            val unused = pages("freelist_count")
            if (unused < WORTH_SHRINKING_PAGES || unused * 2 < pages("page_count")) return@withLock
            statement.execute("VACUUM")
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        }
    }

    /** SQLite's online backup includes committed WAL pages without closing existing references. */
    fun checkpoint(destination: Path) = lock.withLock {
        check(connection.autoCommit) { "Cannot checkpoint during a transaction" }
        val target = destination.toAbsolutePath().normalize()
        require(file != target && (!Files.exists(target) || !Files.isSameFile(file, target))) { "Checkpoint must use a different file" }
        Files.createDirectories(target.parent)
        val temporary = Files.createTempFile(target.parent, ".checkpoint-", ".db")
        try {
            val sqlite = connection as org.sqlite.SQLiteConnection
            val result = sqlite.database.backup("main", temporary.toString(), null)
            if (result != org.sqlite.SQLiteErrorCode.SQLITE_OK.code) throw org.sqlite.core.DB.newSQLException(result, "Checkpoint failed")
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(target.parent, StandardOpenOption.READ).use { it.force(true) }
        } finally { Files.deleteIfExists(temporary) }
    }

    /** Replace main through SQLite's backup API while keeping this connection and Db object. */
    fun restore(source: Path) = replacing {
        check(connection.autoCommit) { "Cannot restore during a transaction" }
        val backup = source.toAbsolutePath().normalize()
        require(Files.isRegularFile(backup) && !Files.isSameFile(file, backup)) { "Restore requires a separate database file" }
        val config = org.sqlite.SQLiteConfig().apply { setReadOnly(true) }
        DriverManager.getConnection("jdbc:sqlite:$backup", config.toProperties()).use { candidate ->
            candidate.createStatement().use { statement ->
                statement.executeQuery("PRAGMA integrity_check").use { rows ->
                    require(rows.next() && rows.getString(1) == "ok" && !rows.next()) { "Invalid checkpoint" }
                }
            }
        }
        val result = (connection as org.sqlite.SQLiteConnection).database.restore("main", backup.toString(), null)
        if (result != org.sqlite.SQLiteErrorCode.SQLITE_OK.code) throw org.sqlite.core.DB.newSQLException(result, "Restore failed")
        postponed.clear()
    }

    private val beforeCommit = ArrayList<(Session) -> Unit>()
    fun beforeCommit(listener: (Session) -> Unit) = lock.withLock { beforeCommit.add(listener); Unit }

    private val afterCommit = ArrayList<(Session) -> Unit>()
    /** Observers run after commit with autoCommit restored; observer failure cannot undo committed data. */
    fun afterCommit(listener: (Session) -> Unit) = lock.withLock { afterCommit.add(listener); Unit }

    /** True while this thread is inside a read or write; work that can wait on the network must not start then. */
    fun heldByCurrentThread(): Boolean = lock.isHeldByCurrentThread || reading.get() != null

    /**
     * Nested reads share the enclosing snapshot, and a read inside a write sees what that write has
     * done so far. A block that writes after all is stopped there and run again as one write.
     */
    fun <T> read(block: Session.() -> T): T {
        reading.get()?.let { return Session(it.connection, workObserver, readOnly = it::refuse).block() }
        if (lock.isHeldByCurrentThread) return onWriter(block)
        // A database being replaced is not read halfway.
        if (replacing != null) lock.withLock { }
        readerSlots.acquireUninterruptibly()
        val state: Reading
        try {
            state = Reading(readers.pollFirst() ?: openReader())
        } catch (error: Throwable) { readerSlots.release(); throw error }
        reading.set(state)
        val observer = workObserver
        val started = if (observer == null) 0L else System.nanoTime()
        observer?.let { synchronized(it) { it.transaction(false) } }
        try {
            state.connection.autoCommit = false
            val result = try { Session(state.connection, observer, readOnly = state::refuse).block() }
                finally { state.connection.rollback(); state.connection.autoCommit = true }
            // The refusal may have been caught inside the block.
            if (!state.wantsToWrite) return result
        } catch (error: Throwable) {
            if (!state.wantsToWrite) throw error
        } finally {
            // First of all the reader goes back, so that nothing below is waited for while holding it.
            reading.remove()
            if (closed) runCatching { state.connection.close() } else {
                readers.addFirst(state.connection)
                if (closed) closeReaders()
            }
            readerSlots.release()
            observer?.let { synchronized(it) { it.transactionFinished(false, System.nanoTime() - started) } }
            writePostponed()
        }
        return lock.withLock { onWriter(block) }
    }

    private fun <T> onWriter(block: Session.() -> T): T =
        if (!connection.autoCommit) Session(connection, workObserver).block() else transaction(false, block)

    fun <T> write(block: Session.() -> T): T {
        reading.get()?.let { it.refuse() }
        return writeNow(block)
    }

    /** [write] when nobody else is writing, otherwise nothing: for bookkeeping no request should wait for. */
    fun writeIfFree(block: Session.() -> Unit): Boolean {
        if (!lock.tryLock()) return false
        try { write(block) } finally { lock.unlock() }
        return true
    }

    private val postponed = java.util.concurrent.ConcurrentHashMap<Any, Session.() -> Unit>()

    /**
     * A write that nobody waits for: made as soon as this thread is outside the database and nobody
     * else is writing, and otherwise together with the next write. Until then only its latest version
     * under [key] is kept, and only in memory, so whoever has to see it earlier must remember it too.
     */
    fun later(key: Any, write: Session.() -> Unit) {
        postponed[key] = write
        if (!heldByCurrentThread()) writePostponed()
    }

    private fun writePostponed() { if (postponed.isNotEmpty() && !heldByCurrentThread() && !closed) runCatching { writeIfFree { } } }

    private fun <T> writeNow(block: Session.() -> T): T = lock.withLock {
        if (!connection.autoCommit) {
            val savepoint = connection.setSavepoint()
            try {
                val result = Session(connection, workObserver).block()
                connection.releaseSavepoint(savepoint)
                return@withLock result
            } catch (error: Throwable) {
                connection.rollback(savepoint)
                connection.releaseSavepoint(savepoint)
                throw error
            }
        }
        transaction(true, block)
    }

    /**
     * An empty private database for [block], next to this one as it is now under the name it is given.
     * Neither sees the other's changes, and nobody waits for it.
     */
    internal fun <T> scratch(block: (scratch: Connection, live: String) -> T): T =
        DriverManager.getConnection("jdbc:sqlite::memory:", org.sqlite.SQLiteConfig().apply { setOpenMode(org.sqlite.SQLiteOpenMode.OPEN_URI) }.toProperties()).use { connection ->
            connection.createStatement().use {
                it.execute("PRAGMA foreign_keys=ON")
                it.execute("ATTACH DATABASE '${file.toUri().toString().replace("'", "''")}?mode=ro' AS $LIVE")
            }
            connection.autoCommit = false
            try { block(connection, LIVE) } finally { connection.rollback() }
        }

    private fun openReader(): Connection {
        check(!closed) { "The database is closed" }
        return connect(file, readerCacheKib, busyTimeoutMillis, immediate = false, create = false).also { opened ->
            opened.createStatement().use { it.execute("PRAGMA query_only=ON") }
        }
    }

    private fun closeReaders() { while (true) runCatching { (readers.pollFirst() ?: return).close() } }

    private fun <T> transaction(notify: Boolean, block: Session.() -> T): T {
        val observer = workObserver
        val started = System.nanoTime()
        var begun = false
        try {
            connection.autoCommit = false
            begun = true
            observer?.let { synchronized(it) { it.transaction(notify) } }
            val session = Session(connection, workObserver)
            val initialChanges = session.long("SELECT total_changes()")
            val result = session.block()
            val caughtUp = if (notify) postponed.entries.map { it.key to it.value } else emptyList()
            caughtUp.forEach { (_, write) -> runCatching { session.write() }.onFailure { log.warn("postponed write failed: {}", it.plain()) } }
            // Some read helpers reconcile stored metadata. Those writes must commit through the
            // journal hook too; a pure read must not trigger retention or alter the timeline.
            if (notify || session.long("SELECT total_changes()") != initialChanges) beforeCommit.forEach { it(session) }
            // Driver commit()/rollback() immediately start a new transaction, which can fail busy after the commit already succeeded.
            connection.createStatement().use { it.execute("COMMIT") }
            runCatching { connection.autoCommit = true }
            caughtUp.forEach { (key, write) -> postponed.remove(key, write) }
            if (notify || session.long("SELECT total_changes()") != initialChanges) afterCommit.forEach { listener -> runCatching { listener(session) } }
            return result
        } catch (error: Throwable) {
            if (begun) runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }.onFailure { error.addSuppressed(it) }
            throw error
        } finally {
            runCatching { connection.autoCommit = true }
            if (begun) {
                val nanos = System.nanoTime() - started
                observer?.let { synchronized(it) { it.transactionFinished(notify, nanos) } }
                // Every other writer waited this long.
                val millis = nanos / 1_000_000
                if (millis >= SLOW_WRITE_MILLIS) log.info("slow database write: {} ms in {}", millis, writer())
                else if (log.isDebugEnabled) log.debug("database write: {} ms in {}", millis, writer())
            }
        }
    }

    /** The class outside this file that asked for the running transaction. */
    private fun writer(): String = StackWalker.getInstance().walk { frames ->
        frames.map { it.className.substringAfterLast('.') }.filter { !it.startsWith("Db") }.findFirst().orElse("unknown")
    }

    override fun close() = lock.withLock {
        closed = true
        // The writer goes last: it folds the write-ahead log back into the file.
        closeReaders()
        connection.close()
        temporary?.let { it.toFile().deleteRecursively(); temporaries.remove(it) }
        Unit
    }

    /** One write as it was made, to be made again elsewhere. */
    internal sealed interface Step {
        class Statement(val sql: String, val args: Array<out Any?>) : Step
        class Batch(val sql: String, val rows: List<List<Any?>>) : Step
        class Block(val block: Session.() -> Unit) : Step
    }

    class Session internal constructor(
        val connection: Connection,
        private val observer: WorkObserver? = null,
        private val readOnly: (() -> Nothing)? = null,
        /** When set, collects every write that changed a row. */
        private val steps: MutableList<Step>? = null,
    ) {
        internal val isReader get() = readOnly != null

        // Only for top-level writes that change measurements and retry state exclusively.
        internal var measurementHead: Long? = null
            private set

        internal fun markMeasurementBatch() {
            measurementHead = long("SELECT seq FROM sqlite_sequence WHERE name='api_journal'")
        }

        private inline fun <T> observed(sql: String, block: () -> T): T {
            val started = if (observer == null) 0L else System.nanoTime()
            observer?.let { synchronized(it) { it.statement(sql) } }
            try { return block() } finally { observer?.let { synchronized(it) { it.statementFinished(sql, System.nanoTime() - started) } } }
        }

        fun execute(sql: String, vararg args: Any?): Int {
            readOnly?.invoke()
            val changed = observed(sql) { prepare(sql, args).use { it.executeUpdate() } }
            if (changed > 0) steps?.add(Step.Statement(sql, args))
            return changed
        }

        /**
         * Work on rows that others write too. While writes are being collected it is only noted, and
         * runs where they are made again; otherwise it runs here.
         */
        internal fun live(block: Session.() -> Unit) { if (steps != null) steps.add(Step.Block(block)) else block() }

        internal fun repeat(steps: List<Step>) = steps.forEach { step ->
            when (step) {
                is Step.Statement -> execute(step.sql, *step.args)
                is Step.Batch -> batch(step.sql, step.rows)
                is Step.Block -> step.block(this)
            }
        }

        fun <T> query(sql: String, vararg args: Any?, map: (Row) -> T): List<T> =
            observed(sql) { prepare(sql, args).use { statement ->
                statement.executeQuery().use { rows ->
                    val result = ArrayList<T>()
                    val row = Row(rows)
                    while (rows.next()) result.add(map(row))
                    result
                }
            } }

        fun <T> single(sql: String, vararg args: Any?, map: (Row) -> T): T? = query(sql, *args, map = map).firstOrNull()

        fun long(sql: String, vararg args: Any?): Long = single(sql, *args) { it.long(1) } ?: 0L

        fun string(sql: String, vararg args: Any?): String? = single(sql, *args) { it.stringOrNull(1) }

        fun batch(sql: String, rows: List<List<Any?>>) {
            if (rows.isEmpty()) return
            readOnly?.invoke()
            val changed = observed(sql) { connection.prepareStatement(sql).use { statement ->
                for (row in rows) {
                    bind(statement, row.toTypedArray())
                    statement.addBatch()
                }
                statement.executeBatch()
            } }
            steps?.let { all -> rows.filterIndexed { index, _ -> changed[index] > 0 }.takeIf { it.isNotEmpty() }?.let { all.add(Step.Batch(sql, it)) } }
        }

        private fun prepare(sql: String, args: Array<out Any?>): PreparedStatement {
            val statement = connection.prepareStatement(sql)
            bind(statement, args)
            return statement
        }

        private fun bind(statement: PreparedStatement, args: Array<out Any?>) {
            args.forEachIndexed { index, value ->
                val position = index + 1
                when (value) {
                    null -> statement.setNull(position, Types.NULL)
                    is String -> statement.setString(position, value)
                    is Int -> statement.setInt(position, value)
                    is Long -> statement.setLong(position, value)
                    is Double -> statement.setDouble(position, value)
                    is Float -> statement.setDouble(position, value.toDouble())
                    is Boolean -> statement.setInt(position, if (value) 1 else 0)
                    is ByteArray -> statement.setBytes(position, value)
                    else -> error("unsupported SQL parameter type ${value::class}")
                }
            }
        }
    }

    /** A cursor view by column name or 1-based index; values are read while the row is current. */
    class Row(private val rows: ResultSet) {
        fun string(name: String): String = rows.getString(name) ?: ""
        fun stringOrNull(name: String): String? = rows.getString(name)
        fun stringOrNull(index: Int): String? = rows.getString(index)
        fun long(name: String): Long = rows.getLong(name)
        fun long(index: Int): Long = rows.getLong(index)
        fun longOrNull(name: String): Long? = rows.getLong(name).takeUnless { rows.wasNull() }
        fun int(name: String): Int = rows.getInt(name)
        fun intOrNull(name: String): Int? = rows.getInt(name).takeUnless { rows.wasNull() }
        fun double(name: String): Double = rows.getDouble(name)
        fun doubleOrNull(name: String): Double? = rows.getDouble(name).takeUnless { rows.wasNull() }
        fun bool(name: String): Boolean = rows.getInt(name) != 0
        fun bytes(name: String): ByteArray? = rows.getBytes(name)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Db::class.java)
        private const val PAGE_CACHE_KIB = 64 * 1024
        // Each reader has its own cache, filled only as far as its reads go.
        private const val READER_CACHE_KIB = 32 * 1024
        private const val COMMAND_CACHE_KIB = 8 * 1024
        private const val DEFAULT_BUSY_TIMEOUT_MILLIS = 5_000
        internal const val COMMAND_BUSY_TIMEOUT_MILLIS = 30_000
        private const val READERS = 8
        private const val LIVE = "live"
        private const val SLOW_WRITE_MILLIS = 250L
        private const val WORTH_SHRINKING_PAGES = 1_024L

        private fun connect(
            file: Path,
            cacheKib: Int,
            busyTimeoutMillis: Int = DEFAULT_BUSY_TIMEOUT_MILLIS,
            immediate: Boolean = true,
            create: Boolean = true,
        ): Connection {
            val config = org.sqlite.SQLiteConfig().apply {
                setBusyTimeout(busyTimeoutMillis)
                // Writers take the write lock up front so busy_timeout waits instead of failing with SQLITE_BUSY_SNAPSHOT on a read-then-write.
                setTransactionMode(if (immediate) org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE else org.sqlite.SQLiteConfig.TransactionMode.DEFERRED)
                if (!create) resetOpenMode(org.sqlite.SQLiteOpenMode.CREATE)
            }
            val connection = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}", config.toProperties())
            try {
                connection.createStatement().use { statement ->
                    statement.execute("PRAGMA busy_timeout=$busyTimeoutMillis")
                    statement.execute("PRAGMA foreign_keys=ON")
                    statement.execute("PRAGMA synchronous=NORMAL")
                    // SQLite's own default is 2 MB, which the indexes of one home shelf do not fit in.
                    statement.execute("PRAGMA cache_size=-$cacheKib")
                }
            } catch (error: Throwable) {
                runCatching { connection.close() }.onFailure { error.addSuppressed(it) }
                throw error
            }
            return connection
        }

        fun open(file: Path): Db = open(file, null)

        /** Opens an existing database without changing journal mode or running migrations. */
        fun openExisting(file: Path, busyTimeoutMillis: Int = COMMAND_BUSY_TIMEOUT_MILLIS): Db {
            val normalized = file.toAbsolutePath().normalize()
            val connection = connect(normalized, COMMAND_CACHE_KIB, busyTimeoutMillis, immediate = true, create = false)
            return Db(connection, normalized, temporary = null, readerCacheKib = COMMAND_CACHE_KIB, busyTimeoutMillis = busyTimeoutMillis)
        }

        /** An empty database that goes away when it is closed. */
        fun temporary(): Db = Files.createTempDirectory("dulcet-db-").let { temporaries.add(it); open(it.resolve("dulcet.db"), it) }

        /** One that nobody closed goes away with the program. */
        private val temporaries: MutableSet<Path> by lazy {
            java.util.concurrent.ConcurrentHashMap.newKeySet<Path>().also { all -> Runtime.getRuntime().addShutdownHook(Thread { all.forEach { it.toFile().deleteRecursively() } }) }
        }

        private fun open(file: Path, temporary: Path?): Db {
            file.parent?.let(Files::createDirectories)
            val connection = connect(file, PAGE_CACHE_KIB, DEFAULT_BUSY_TIMEOUT_MILLIS, immediate = true, create = true)
            try {
                connection.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
                val db = Db(connection, file.toAbsolutePath().normalize(), temporary)
                Schema.migrate(db)
                return db
            } catch (error: Throwable) {
                runCatching { connection.close() }.onFailure { error.addSuppressed(it) }
                throw error
            }
        }
    }
}
