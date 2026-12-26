package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.FileSystem
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The device-held half of signing out on Android (spec §14.7): the account's unsent plays, sending
 * them, counting edits when the account has no open reader, and removing the account's data.
 *
 * **What can still write after a removal.** [removeAccountData] waits for the process's library
 * reader to terminate before it deletes anything, because that reader writes seen-cache rows on its
 * own thread. Its termination is bounded, not exact (see [AndroidLibraryReader.close]): a read that
 * ignores cancellation past those bounds can still write a row afterwards, and so can any writer
 * this class does not know of. Such a row is orphaned under an account id that is never reused, and
 * [sweepAccountsOtherThan], run at every launch, deletes it. An artwork load that finishes after the
 * removal does not recreate the account's directory ([isRemoved]); one already past that check when
 * the removal runs can, and the sweep deletes that too.
 *
 * Every entry point opens its own connection to the database and closes it before returning.
 */
public class AndroidAccountData internal constructor(
    private val serverId: String,
    private val openStore: () -> DulcetDatabaseStore,
    private val artworkRoot: File,
    private val downloadRoot: File,
    private val senderFor: (PlaybackEndpointAccount) -> ScrobbleEndpointSender,
    private val wall: OutboxWallClock,
    private val monotonic: OutboxMonotonicClock,
    /** How long a removal waits for the library reader before it gives up and deletes nothing. */
    private val readerCloseBound: Duration = READER_CLOSE_BOUND,
    private val validateIdentity: suspend (DulcetDatabaseStore, PlaybackEndpointAccount) -> DomainError? = { _, _ -> null },
    /** Returns once the process's library reader has terminated (§14.7 step 6 waits for it). */
    private val closeLibraryReader: suspend () -> Unit,
) {
    public constructor(context: Context, serverId: String) : this(
        serverId = serverId,
        openStore = { DulcetDriverFactory(context.applicationContext).openDulcetDatabase() },
        artworkRoot = artworkRootFor(context.applicationContext, serverId),
        downloadRoot = downloadRootFor(context.applicationContext),
        senderFor = { account -> ScrobbleEndpointSender(account, identityAuthorization = {
            AndroidServerIdentity.authorizationEpoch(account.providerInstanceId)
        }) },
        wall = OutboxWallClock(System::currentTimeMillis),
        monotonic = OutboxMonotonicClock { SystemClock.elapsedRealtime().milliseconds },
        closeLibraryReader = ::closeProcessLibraryReader,
        validateIdentity = { store, account -> AndroidServerIdentity.validate(account.providerInstanceId) {
            ServerIdentityGate(store.database, account.providerInstanceId,
                AccountConnectionRequest(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
        } },
    )

    init {
        require(serverId.isNotBlank())
    }

    /** Favourites, ratings and playlist edits share one outbox. Wishes have their own. */
    public suspend fun pendingEdits(): Long? = withContext(Dispatchers.IO) {
        try {
            withStore(openStore) { store ->
                store.database.protectedReservedDataQueries.countPendingMutations(serverId).executeAsOne() +
                    store.database.wishlistQueries.countPending(serverId).executeAsOne()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The account's unsent plays, each by its identity (the song and when its session started), or
     * null when they cannot be read. Identities rather than a count, so a sign-out can tell a play
     * it has not offered from one it has, even when one was sent and another recorded meanwhile.
     * An unreadable outbox is never reported as empty: that would let a sign-out discard it unasked.
     */
    public suspend fun pendingPlays(): Set<String>? = withContext(Dispatchers.IO) {
        try {
            withStore(openStore) { store ->
                PersistentScrobbleOutbox(store.database, wall).pending(ServerId(serverId))
                    .mapTo(mutableSetOf()) { "${it.rawId}\u0000${it.sessionStartWallClock.epochMilliseconds}" }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Sends the account's unsent plays once, oldest first, and returns those still unsent afterwards
     * (null when that cannot be read). Delivery stops at the first play the server fails to take
     * (no answer, a 5xx, a rate limit, a refused account); that play and every later one stay unsent.
     * A play the server says is gone (error 70) stays unsent too, but the plays behind it are still
     * sent: this one-shot worker refuses it at most once, which never drops a play, so the person is still
     * offered it (spec §15.3).
     */
    public suspend fun submitPlays(account: PlaybackEndpointAccount): Set<String>? {
        require(account.providerInstanceId == serverId) { "the account must be the one being signed out" }
        return withContext(Dispatchers.IO) {
            val sender = senderFor(account)
            try {
                withStore(openStore) { store ->
                    ScrobbleOutboxDeliveryWorker(
                        ServerId(serverId),
                        PersistentScrobbleOutbox(store.database, wall),
                        sender,
                        wall,
                        monotonic,
                        ScrobbleOutboxDiagnosticSink {},
                        validateServerIdentity = {
                            validateIdentity(store, account)
                        },
                    ).onForeground()
                }
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Whatever did not go stays unsent; the read below says which.
            } finally {
                sender.close()
            }
            pendingPlays()
        }
    }

    /**
     * Deletes everything the device holds for the account, in the order of spec §14.7: once the
     * process's library reader has terminated (step 6 waits for it), the account's cached artwork
     * and downloaded media (step 5), then every database row it owns (step 6: the seen-cache and its
     * binding, the outboxes, the queue, resume positions and the library). Idempotent, so an
     * interrupted sign-out can run it again at launch. Throws when anything the account owns may
     * survive; nothing is deleted before the reader has terminated.
     *
     * The wait is bounded by [READER_CLOSE_BOUND], past the reader's own worst case of about 85 s
     * (§14.7), because a reader task that never finishes holds that completion forever. The bound is
     * the coroutine timeout of the dispatcher this runs on, a monotonic clock. Past it nothing is
     * deleted and this throws [LibraryReaderStillRunning]: the caller keeps its `removing` mark, and
     * the launch sweep ([sweepAccountsOtherThan]) deletes the data at a later launch.
     */
    public suspend fun removeAccountData() {
        withTimeoutOrNull(readerCloseBound) { closeLibraryReader() } ?: throw LibraryReaderStillRunning()
        removeStored(serverId, openStore, artworkRoot, downloadRoot)
    }

    public companion object {
        /** How long [removeAccountData] waits for the library reader to terminate. */
        public val READER_CLOSE_BOUND: Duration = 90.seconds

        /** The directory [AndroidArtworkRepository] caches this account's artwork in. */
        internal fun artworkRootFor(context: Context, serverId: String): File =
            File(artworkParentFor(context), AndroidArtworkRepository.digest(serverId))

        internal fun artworkParentFor(context: Context): File = File(context.cacheDir, "artwork")

        /**
         * Where downloaded media lives on Android: app-private, excluded from backup, and the root
         * [AndroidDownloadController] writes every temporary and promoted file under (spec §14.5), so
         * a removal deletes an account's downloads with its rows.
         */
        internal fun downloadRootFor(context: Context): File = File(context.noBackupFilesDir, "downloads")

        private val removing = ConcurrentHashMap.newKeySet<String>()

        public fun removalInProgress(serverId: String): Boolean = serverId in removing

        public suspend fun <T> duringRemoval(serverId: String, work: suspend () -> T): T? {
            if (!removing.add(serverId)) return null
            return try { work() } finally { removing.remove(serverId) }
        }

        /** Removed in this process; ids are random and never reused, so this never needs undoing. */
        private val removed: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Whether [serverId]'s data was removed in this process: nothing may be written for it again. */
        internal fun isRemoved(serverId: String): Boolean = serverId in removed

        /**
         * Deletes the rows, cached artwork and downloaded media of every account except the one saved
         * now — accounts a sign-out began and did not finish, and anything written for a signed-out
         * account after its removal (see the class documentation) — and every downloaded or partial
         * file that no download row names. Returns the ids whose rows it deleted. Throws, having
         * deleted what it could, when anything may survive.
         *
         * It closes no library reader, and it runs whenever an activity creates its sign-out, not
         * only at a cold start: in a process that is still alive a reader closed by an earlier
         * removal may not have terminated yet, and a sign-out may begin while this runs. A row such
         * a reader writes after this has read the rows is left for the next sweep, which deletes it;
         * nothing here claims that none can be written.
         *
         * [activeAccountId] is read only AFTER the rows, directories and download files are listed,
         * and the download rows' file names only after that. An account saved after the listing
         * cannot own a row, an artwork directory or a file at listing time — all are written only for
         * an account already saved, and a download's row before its file — so nothing an account
         * saved meanwhile owns is ever listed, whichever moment it was saved.
         */
        public suspend fun sweepAccountsOtherThan(context: Context, activeAccountId: () -> String?): Set<String> {
            val application = context.applicationContext
            return sweep(
                openStore = { DulcetDriverFactory(application).openDulcetDatabase() },
                artworkParent = artworkParentFor(application),
                downloadRoot = downloadRootFor(application),
                activeAccountId = activeAccountId,
            )
        }

        /** Retains every saved server, including accounts not currently selected. */
        public suspend fun sweepAccountsExcept(context: Context, savedAccountIds: () -> Set<String>): Set<String> {
            val application = context.applicationContext
            return sweepRetaining(
                { DulcetDriverFactory(application).openDulcetDatabase() }, artworkParentFor(application),
                downloadRootFor(application), savedAccountIds,
            )
        }

        /** Non-cache download items a replacement removes, including queued and interrupted transfers. */
        public suspend fun downloadedTrackCount(context: Context, serverId: String): Int = withContext(Dispatchers.IO) {
            withStore({ DulcetDriverFactory(context.applicationContext).openDulcetDatabase() }) { store ->
                val cached = store.database.offlineLibraryQueries.selectServerRetentions(serverId).executeAsList()
                    .filter { it.explicit_download == 0L && it.automatic_download == 0L }
                    .mapTo(mutableSetOf()) { it.raw_id to it.transcode_profile }
                store.database.downloadsQueries.selectDownloadItemsForServer(serverId).executeAsList()
                    .filter { (it.raw_id to it.transcode_profile) !in cached }
                    .map { it.raw_id }.distinct().size
            }
        }

        internal suspend fun sweep(
            openStore: () -> DulcetDatabaseStore,
            artworkParent: File,
            downloadRoot: File,
            activeAccountId: () -> String?,
        ): Set<String> = sweepRetaining(openStore, artworkParent, downloadRoot) { setOfNotNull(activeAccountId()) }

        private suspend fun sweepRetaining(
            openStore: () -> DulcetDatabaseStore,
            artworkParent: File,
            downloadRoot: File,
            savedAccountIds: () -> Set<String>,
        ): Set<String> = withContext(AndroidDownloadController.databaseDispatcher) {
            // Revoke bindings only between download turns, never between a queued callback's
            // ownership check and its file/policy work. The same boundary orders close cleanup.
            val files = downloadFiles(downloadRoot)
            val listedFiles = files.listFiles()
            val withRows = withStore(openStore) { store ->
                store.database.serverDataQueries.selectServerIdsWithRows().executeAsList().toSet()
            }
            val directories = artworkParent.listFiles { entry -> entry.isDirectory }.orEmpty().toList()
            val saved = savedAccountIds()
            val named = withStore(openStore) { store ->
                store.database.downloadsQueries.selectDownloadFileNames().executeAsList()
                    .map { DownloadId(it.download_id) to it.file_relative_path }
            }
            val keptDirectories = saved.mapTo(mutableSetOf(), AndroidArtworkRepository::digest)
            var failure: IOException? = null
            val swept = mutableSetOf<String>()
            for (id in withRows) {
                if (id in saved) continue
                removed += id
                withStore(openStore) { store -> DownloadPolicyEngine(store.database, files).removeAccountData(id) }
                swept += id
            }
            for (directory in directories) {
                if (directory.name in keptDirectories) continue
                if (!deleteCovers(directory)) failure = IOException("cached artwork could not be deleted")
            }
            // A file no row names belongs to no account: nothing could find it to delete it later.
            try {
                files.deleteUnnamed(listedFiles, named)
            } catch (unreadable: IOException) {
                failure = unreadable
            }
            failure?.let { throw it }
            swept
        }

        private suspend fun removeStored(serverId: String, openStore: () -> DulcetDatabaseStore, artworkRoot: File, downloadRoot: File) =
            withContext(AndroidDownloadController.databaseDispatcher) {
                // Before the directory goes, so an artwork load finishing after this cannot recreate it.
                removed += serverId
                if (!deleteCovers(artworkRoot)) {
                    throw IOException("cached artwork for the account could not be deleted")
                }
                // The account's downloaded files, then every row, in one transaction checked to leave none.
                withStore(openStore) { store ->
                    DownloadPolicyEngine(store.database, downloadFiles(downloadRoot)).removeAccountData(serverId)
                }
            }

        /** A cover whose load began before the account went can still be put down here, and a folder with a new file in it stays. */
        private fun deleteCovers(directory: File): Boolean {
            repeat(10) {
                if (directory.deleteRecursively() || !directory.exists()) return true
                Thread.sleep(30)
            }
            return false
        }

        private fun downloadFiles(root: File) = DownloadFileStore(root.path, FileSystem.SYSTEM)

        private inline fun <T> withStore(openStore: () -> DulcetDatabaseStore, block: (DulcetDatabaseStore) -> T): T {
            val store = openStore()
            try {
                return block(store)
            } finally {
                store.close()
            }
        }

        /** Closes the process's library reader and returns once it has terminated. */
        internal suspend fun closeProcessLibraryReader(): Unit = suspendCancellableCoroutine { continuation ->
            AndroidLibraryReader.closeCurrent { if (continuation.isActive) continuation.resume(Unit) }
        }
    }
}

/** The library reader had not terminated within [AndroidAccountData.READER_CLOSE_BOUND]; nothing was deleted. */
public class LibraryReaderStillRunning : IOException("the library reader did not terminate within its bound")
