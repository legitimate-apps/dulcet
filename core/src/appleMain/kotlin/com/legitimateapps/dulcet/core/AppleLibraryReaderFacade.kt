package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The Apple facade over one account's reader (spec §16.18, the Apple paragraph; §7.1–§7.3).
 *
 * **What it is.** One [LibraryReaderSession] — the reader, its seen-cache, its favourites and its
 * searches — behind an Objective-C-shaped surface: library windows and search as event streams
 * (`subscribeX(listener) -> Subscription`, §7.2), favourites and ratings as calls whose outcomes
 * arrive on their own stream, and the connection lifecycle forwarded to the session. Every product
 * rule — freshness, coverage, playability, search scope, the overlay of a pending change — is
 * computed in the core and only copied here (§16.18 "core-owned rules, never shell-owned").
 *
 * **Threading, in both directions.** The reader is confined to one dedicated thread
 * ([newLibraryReaderDispatcher]) and checks it at every entry point. This facade owns the hop: it is
 * created on the caller's thread, builds the session ON the reader's thread (the reader records the
 * thread that created it), and runs every call there, in call order — the dispatcher is serial.
 * Every listener call and every completion is delivered on the main thread. Nothing here waits for
 * the reader's thread, so no call blocks the main thread.
 *
 * **No Kotlin exception crosses** (it would terminate the process). Every public method returns
 * normally; a throw on the reader's thread becomes a publication that says the screen failed — over
 * the content already shown, never instead of it — or an error kind on a completion.
 *
 * **Credentials.** The account is held only to build the transport; nothing this facade publishes
 * has a field that can carry a URL, a query string, server error text or an exception message:
 * errors cross as a closed kind (CORPUS §4 line 5, docs/TRAPS.md trap 12).
 *
 * **Reachability — the one supported pattern.** Call [setOnline] on EVERY reachability change the
 * platform reports, and [reconnect] when the app returns to the foreground online. Nothing else is
 * needed, and neither the order nor a duplicate matters: reporting the server reachable while the
 * reader is offline requests the reconnect itself, a reconnect already running is joined, and a
 * reconnect is the only way back online — so for a reader that was offline, nothing is read before
 * its outbox flush and epoch read. A foreground reconnect of a reader that is already online leaves
 * it online throughout: its screens and searches keep reading, so a read can go out before the
 * flush's send, and a change made while connected can be overtaken (§18.3).
 * A reconnect whose epoch read fails says why in its completion, and nothing after that read runs:
 * the reader stays offline and no screen is revalidated, though the outbox flush before it may
 * already have sent changes. A reconnect in which the reader itself fails completes with
 * `internalFailure`; if that happened after the reader came back online, it is offline again. No
 * screen says `live` until a reconnect has run every step. A reader left offline runs the whole
 * sequence again, every step included: by itself, after a bounded backoff, when the epoch read
 * failed transiently (a timeout, `unreachable`, a busy or unknown server error) while the app is in
 * the foreground and the platform reports the server reachable; otherwise — authentication,
 * security, an unrecognised server, the reader's own failure — at the next report, return to the
 * foreground or reconnect, and meanwhile every screen says what the failure is rather than
 * `offline`. A reader that was already online stays online, and its next epoch reading runs what the
 * failed reconnect still owed. A read the reader went offline before sending is not a failure: the
 * screen keeps saying `offline`, and the reconnect makes the read.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
public class AppleLibraryReaderClient internal constructor(
    private val compose: (scope: CoroutineScope, foreground: Boolean) -> AppleLibraryReaderComposition,
    private val initiallyForeground: Boolean,
    private val readerDispatcher: CloseableCoroutineDispatcher,
    mainDispatcher: CoroutineDispatcher,
    private val identityAuthorization: AppleLibraryReaderIdentityAuthorization = AppleLibraryReaderIdentityAuthorization(),
    internal val discoverProviderInstanceId:String = "",
) {
    /**
     * One account's reader over the app's database. [databaseName] is the same database the other
     * facades open. The account's credentials reach only the transport.
     *
     * [foreground] is whether the app is in the foreground NOW, read from the app's lifecycle at
     * construction — required, with no default. The reader reads on a timer (the epoch cadence, a
     * reconnect's automatic retry) only in the foreground; a default of `false` would silently
     * disable the retry for a shell that forgot, and `true` would read in the background. Report
     * every later change with [setForeground].
     */
    public constructor(databaseName: String, account: AppleLibraryReaderAccount, foreground: Boolean) : this(
        databaseName,
        account,
        foreground,
        readsDownloads = false,
    )

    /**
     * As above; [readsDownloads] is whether this device keeps downloads (macOS, iOS and iPadOS),
     * so a track whose file is on the device reads as `downloaded` and plays offline (§14.5,
     * §16.14). tvOS keeps none and passes false: it is given no download source at all, rather
     * than one that happens to find nothing.
     */
    public constructor(
        databaseName: String,
        account: AppleLibraryReaderAccount,
        foreground: Boolean,
        readsDownloads: Boolean,
    ) : this(
        databaseName, account, foreground, readsDownloads,
        downloadRootPath = null,
    )

    public constructor(
        databaseName: String,
        account: AppleLibraryReaderAccount,
        foreground: Boolean,
        readsDownloads: Boolean,
        downloadRootPath: String?,
    ) : this(
        databaseName, account, foreground, readsDownloads, downloadRootPath,
        AppleLibraryReaderIdentityAuthorization.capture(databaseName, account.providerInstanceId),
    )

    private constructor(
        databaseName: String, account: AppleLibraryReaderAccount, foreground: Boolean,
        readsDownloads: Boolean, downloadRootPath: String?, authorization: AppleLibraryReaderIdentityAuthorization,
    ) : this(
        productionComposer(databaseName, account, readsDownloads, downloadRootPath, authorization), foreground,
        newLibraryReaderDispatcher(), Dispatchers.Main, authorization, account.providerInstanceId,
    )

    internal val identityAuthorizationToken: Long? get() = identityAuthorization.currentToken()

    /** Revoke on the calling thread, before the confined reader can resume a suspended reply. */
    public fun rejectServerIdentity() {
        identityAuthorization.reject()
        onReader { composition?.session?.reader?.rejectServerIdentity() }
    }

    private val discoverClients=AtomicReference<Set<AppleDiscoverClient>>(emptySet())
    internal fun registerDiscover(client:AppleDiscoverClient):Boolean {
        if(isClosed)return false
        updateDiscover {it+client}
        if(isClosed){unregisterDiscover(client);return false}
        return true
    }
    internal fun unregisterDiscover(client:AppleDiscoverClient){updateDiscover {it-client}}
    private fun updateDiscover(transform:(Set<AppleDiscoverClient>)->Set<AppleDiscoverClient>){
        while(true){val before=discoverClients.load();if(discoverClients.compareAndSet(before,transform(before)))return}
    }
    private val closed = AtomicBoolean(false)

    /**
     * Read at every delivery, on the main thread. A client-level [close] marks it on the caller's
     * thread and only then tells the reader, so a publication already queued for the main thread
     * when [close] returns is dropped rather than delivered after it.
     */
    internal val isClosed: Boolean get() = closed.load()

    /** Anything that reached a scope's last-resort handler instead of a publication; for tests. */
    internal val uncaughtFailures = mutableListOf<Throwable>()

    private val readerScope = CoroutineScope(
        SupervisorJob() + readerDispatcher + CoroutineExceptionHandler { _, failure -> uncaughtFailures += failure },
    )

    /** A supervisor, so one listener's failure never stops another's deliveries (CONF-86). */
    private val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher + CoroutineExceptionHandler { _, _ -> })

    private val terminated = CompletableDeferred<Unit>()

    // ---- Reader-thread state. Touched only inside onReader blocks. ---------------------------------------

    private var composition: AppleLibraryReaderComposition? = null
    private val windows = mutableListOf<AppleLibraryWindowSubscription>()
    private val searches = mutableListOf<AppleLibrarySearchSubscription>()
    private val outcomeSubscriptions = mutableListOf<AppleLibraryFavouriteOutcomeSubscription>()

    init {
        onReader {
            composition = try {
                compose(readerScope, initiallyForeground).also { built ->
                    built.session.favourites.addOutcomeListener(::fanOutOutcome)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Every entry point answers a missing session with a closed failure; the throwable's
                // text is dropped here, because it may carry the address or credentials.
                AppleReaderDiagnostics.failed("setup", failure)
                null
            }
        }
    }

    /** Resolves a scoped local song directly, including a one-character title and an uncached
     * reference. Uses this reader's transport/cache/identity fence; never searches by title. */
    public fun lookupLibrarySong(reference: AppleDiscoverLibraryRef,
        completion: (AppleLibrarySongLookup) -> Unit): AppleLibraryReaderOperation =
        lookupScopedLibrarySong(this, reference, completion)

    /** The opaque cover key for a song's album or artist. Reading an older device cache
     * works offline too. An absent key can be learned through the normal scoped reader.
     * [rejectedKeys] already answered with a stand-in. When the album's own row names no cover and
     * a song on it only lent one of those, the album's detail is read for a cover of its own. */
    public fun artworkOwnerKey(providerInstanceId: String, kind: String, rawId: String, rejectedKeys: List<String>,
        cachedOnly: Boolean,
        completion: (AppleArtworkOwnerLookup) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = { AppleArtworkOwnerLookup(null, retryable = true) }) { session ->
            val library = session.reader
            val missing = AppleArtworkOwnerLookup(null)
            if (providerInstanceId != library.cache.serverId || rawId.isBlank()) return@operation missing
            val authorized = library.captureRequestAuthorization()
            val cache = library.cache
            fun saved(): String? = when (kind) {
                "album" -> cache.albumArtworkKey(rawId)
                "artist" -> cache.artist(rawId)?.takeUnless { it.row.gone }?.record?.artworkKey
                else -> null
            }
            fun lent(key: String) = kind == "album" && key in rejectedKeys && cache.album(rawId)?.record?.artworkKey == null
            saved()?.takeUnless(::lent)?.let { return@operation AppleArtworkOwnerLookup(it) }
            if (cachedOnly) return@operation missing
            // The server was not asked or did not answer, so nothing was learned about its cover.
            val unasked = AppleArtworkOwnerLookup(null, retryable = true)
            if (!library.online || !authorized()) return@operation unasked
            when (kind) {
                "album" -> {
                    when (library.readAlbumDetail(rawId)) {
                        DetailReadResult.Read, DetailReadResult.Gone, is DetailReadResult.Replaced -> Unit
                        // Refused: the reader went offline while this read waited for its turn.
                        is DetailReadResult.Failed, DetailReadResult.Refused -> return@operation unasked
                    }
                }
                "artist" -> {
                    val sent = try {
                        library.sendChecked("getArtist", mapOf("id" to rawId))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        return@operation AppleArtworkOwnerLookup(null, retryable = !failure.asReaderError().isNotFound())
                    }
                    val artist = parseReaderArtist(sent.response.body, rawId).first
                    if (!authorized()) return@operation unasked
                    cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), library.sessionEpoch?.key),
                        CacheEntitySource.Detail, CacheEntities(artists = listOf(artist)))
                }
                else -> return@operation missing
            }
            if (authorized()) AppleArtworkOwnerLookup(saved()) else unasked
        }

    /** The words printed on the cover the app makes for an album that has none. The album's own
     * row decides them; a song seen without its album stands in only when that row can't be read. */
    public fun albumSleeveWords(providerInstanceId: String, rawId: String, cachedOnly: Boolean,
        completion: (AppleAlbumSleeveWords?) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = { null }) { session ->
            val library = session.reader
            if (providerInstanceId != library.cache.serverId || rawId.isBlank()) return@operation null
            val authorized = library.captureRequestAuthorization()
            fun saved() = library.cache.album(rawId)?.takeUnless { it.row.gone }?.record
            if (saved() == null && !cachedOnly && library.online && authorized()) library.readAlbumDetail(rawId)
            if (!authorized()) return@operation null
            library.cache.albumSleeveWords(rawId)?.let { AppleAlbumSleeveWords(it.title, it.artist, it.artistRawId, it.fromAlbum) }
        }

    // ---- Library windows --------------------------------------------------------------------------------

    /**
     * Opens one screen as an event stream. The first publication is the cached content if there is
     * any — built before any request is issued (CONF-76) — then each later state. A home screen is a
     * list of independent row subscriptions, one `homeRow` request each (CONF-86).
     *
     * A subscribe on the main thread after [close] returned publishes one `closed` failure. A
     * subscribe on ANOTHER thread racing a [close] may instead receive nothing at all: the close can
     * stop the reader before the open runs. Subscribe and close on the main thread.
     */
    public fun libraryDepthState(completion: (LibraryDepthState) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = { LibraryDepthState(errorKind = it) }) { it.reader.libraryDepthState() }

    public fun setLibraryCategory(category: String, sort: String, filter: String): Boolean = depthChange {
        it.cache.setLibraryCategory(category, sort, filter)
    }
    public fun setLibraryPin(kind: String, rawId: String, pinned: Boolean): Boolean = depthChange {
        it.cache.setLibraryPin(kind, rawId, pinned)
    }
    public fun recordSearch(text: String): Boolean = depthChange { it.cache.recordSearch(text) }
    public fun recordSearched(kind: String, rawId: String): Boolean = depthChange { it.cache.recordSearched(kind, rawId) }
    public fun clearRecentSearches(): Boolean = depthChange { it.cache.clearRecentSearches() }
    private fun depthChange(work: (LibraryReader) -> Unit): Boolean = onSession { session ->
        session.reader.changeLibraryDepth(work)
    }

    public fun subscribeLibraryWindow(
        request: AppleLibraryWindowRequest,
        listener: AppleLibraryWindowListener,
    ): AppleLibraryWindowSubscription = subscribeLibraryWindow(request, forCar = false, listener = listener)

    public fun subscribeLibraryWindow(
        request: AppleLibraryWindowRequest,
        forCar: Boolean,
        listener: AppleLibraryWindowListener,
    ): AppleLibraryWindowSubscription {
        val subscription = AppleLibraryWindowSubscription(this, listener)
        if (!onReader { subscription.open(composition, request, forCar) }) subscription.emitClosed()
        return subscription
    }

    /**
     * The next rows of [request]'s list for a queue started from it ([ListWindow.readOn]); [sort] and [filter]
     * are Songs' when it was started. A page showing the list is not touched. Null: ask again later.
     */
    public fun readOn(
        request: AppleLibraryWindowRequest,
        after: List<String>,
        offset: Int,
        count: Int,
        sort: String?,
        filter: String?,
        completion: (AppleLibraryListRun?) -> Unit,
    ): AppleLibraryReaderOperation = operation(completion, failed = { null }) { session ->
        val query = (request.toTarget() as AppleLibraryWindowTarget.Screen).query
        val choice = if (sort != null && filter != null) sort to filter else null
        session.reader.readOn(query, after, offset, count, choice)?.let { run ->
            AppleLibraryListRun(run.items.map { it.toApple(session.reader.cache.serverId) }, run.passed, run.nextOffset, run.ends)
        }
    }

    /**
     * What the device has for one screen now: a single [AppleLibraryWindowListener.prepareWindowPublication]
     * on the reader's thread. No window stays open, so nothing is read again when the server is
     * expected or answers, and whatever is asked next waits for this one read only.
     */
    public fun readStoredWindow(request: AppleLibraryWindowRequest, listener: AppleLibraryWindowListener) {
        val subscription = AppleLibraryWindowSubscription(this, listener)
        onReader {
            subscription.open(composition, request)
            subscription.closeFromClient()
        }
    }

    // ---- Search -------------------------------------------------------------------------------------------

    /** Search as you type over what this device has seen and the server (§16.15, §18.1). Threading as [subscribeLibraryWindow]. */
    public fun subscribeSearch(listener: AppleLibrarySearchListener): AppleLibrarySearchSubscription =
        subscribeSearch(inMyLibrary = false, listener)

    /** As above; [inMyLibrary] finds only what the person's My Library holds, where the server keeps one. */
    public fun subscribeSearch(inMyLibrary: Boolean, listener: AppleLibrarySearchListener): AppleLibrarySearchSubscription {
        val subscription = AppleLibrarySearchSubscription(this, listener, inMyLibrary)
        if (!onReader { subscription.open(composition) }) subscription.openedOnClosedClient()
        return subscription
    }

    /** Null acknowledges durable ingestion, including a duplicate or a short listen. */
    public fun acceptWatchReport(
        providerInstanceId: String, rawId: String, source: String, sequence: Long,
        beganMillis: Long, heardMillis: Long, durationMillis: Long, heart: Int,
        completion: (String?) -> Unit,
    ): AppleLibraryReaderOperation = operation<String?>(completion, failed = { it }) { session ->
        if (identityAuthorizationToken == null || providerInstanceId != session.reader.cache.serverId ||
            rawId.isBlank() || source.isBlank() || sequence <= 0
        ) return@operation "invalid"
        val accepted = session.watchReports.acceptWatchReport(
            ProviderItemId(providerInstanceId, rawId), source, sequence, beganMillis, heardMillis, durationMillis, heart,
        ) { value ->
            session.favourites.setFavourite(LibraryEntityRef(LibraryEntityKind.Track, rawId), value) !in
                listOf(MutationRecord.NotRecorded, MutationRecord.Invalid)
        }
        if (accepted) null else "missingReport"
    }

    // ---- Favourites and ratings ----------------------------------------------------------------------------

    /**
     * Makes an `artist`, `album` or `track` a favourite or not. The change is in the next publication
     * of every open window and search that shows it, before any request (§16.20); how the send ended
     * arrives on [subscribeFavouriteOutcomes]. Returns false, and does nothing, for an unknown kind,
     * a blank id or a closed client.
     */
    public fun setFavourite(kind: String, rawId: String, favourite: Boolean): Boolean =
        change(kind, rawId, MutationField.Starred) { favourites, target -> favourites.setFavourite(target, favourite) }

    /** Flips the favourite state as shown (an unknown state becomes a favourite). See [setFavourite]. */
    public fun toggleFavourite(kind: String, rawId: String): Boolean =
        change(kind, rawId, MutationField.Starred) { favourites, target -> favourites.toggleFavourite(target) }

    /** Sets a rating of 1–5, or removes it with 0. Any other value returns false. See [setFavourite]. */
    public fun setRating(kind: String, rawId: String, rating: Int): Boolean {
        if (rating !in 0..5) return false
        return change(kind, rawId, MutationField.Rating) { favourites, target -> favourites.setRating(target, rating) }
    }

    /**
     * How each favourite or rating change ended, or why it is waiting: `saved`, `notSaved`, `held`,
     * `superseded` or `notRecorded` ([AppleLibraryFavouriteOutcome]).
     */
    public fun subscribeFavouriteOutcomes(
        listener: AppleLibraryFavouriteOutcomeListener,
    ): AppleLibraryFavouriteOutcomeSubscription {
        val subscription = AppleLibraryFavouriteOutcomeSubscription(this, listener)
        onReader { outcomeSubscriptions += subscription }
        return subscription
    }

    /**
     * The changes that have not reached the server, for the sign-out offer (§14.7): favourites and
     * ratings, and playlist edits. A count the core cannot read — either outbox — completes with a
     * null count and `internalFailure`, never a zero or a partial sum.
     */
    public fun pendingChangeCount(completion: (AppleLibraryPendingChanges) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = { kind -> AppleLibraryPendingChanges(null, kind) }) { session ->
            val changes = session.pendingChangeCount()
            val other = composition?.pendingOtherChanges?.invoke()
            val count = if (changes != null && other != null) changes + other else null
            AppleLibraryPendingChanges(count, if (count == null) "internalFailure" else null)
        }

    // ---- Connection lifecycle --------------------------------------------------------------------------------

    /**
     * Whether this client's session was built (§16.18, the Apple paragraph): completes once, on the
     * main thread, after the build has run — with `null` when it was built, `internalFailure` when
     * the build threw (its database or transport could not be opened), or `closed` or `cancelled`.
     * A client builds its session once and never again, so a shell that hears `internalFailure`
     * replaces the client with a new one for the same account to retry the setup. Sends nothing.
     */
    public fun setupOutcome(completion: (String?) -> Unit): AppleLibraryReaderOperation =
        operation<String?>(completion, failed = { kind -> kind }) { null }

    /**
     * The connect-time epoch reading (two requests, §16.11); the completion says whether THIS call
     * read it. While the reader is offline it reads the device only — no request — and completes
     * with the epoch not known and `unreachable`; the reconnect that brings the reader back reads it.
     */
    public fun connect(completion: (AppleLibraryReaderConnection) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = ::failedConnection) { session ->
            session.connection(session.reader.connectReporting())
        }

    /**
     * The app came back to the foreground online (§16.14), or the shell wants to wait for a
     * reconnect: the reader's reconnect runs in its fixed order — outbox flush, epoch read, and only
     * if that read succeeded, back online and the visible screen revalidated (open windows, then
     * open searches) and the downloaded-album recheck — and nothing else. A reconnect already
     * running (one [setOnline] requested) is joined. The completion names the failure when the epoch
     * could not be read, and says `internalFailure` when the reader itself failed — after the
     * transition, that leaves the reader offline again. It never overwrites the platform's
     * reachability: after a failed reconnect the reader acts on the last [setOnline]. Cancelling
     * this operation stops only the wait, not the reconnect.
     */
    public fun reconnect(completion: (AppleLibraryReaderConnection) -> Unit): AppleLibraryReaderOperation =
        reconnect(onlyCar = false, completion = completion)

    public fun reconnect(
        onlyCar: Boolean,
        completion: (AppleLibraryReaderConnection) -> Unit,
    ): AppleLibraryReaderOperation =
        operation(completion, failed = ::failedConnection) { session ->
            session.connection(session.reader.reconnect(onlyCar))
        }

    /** Sign-out needs the writable outboxes, without a catalog read or screen refresh. */
    public fun submitPendingChanges(completion: (AppleLibraryReaderConnection) -> Unit): AppleLibraryReaderOperation =
        operation(completion, failed = ::failedConnection) { session ->
            val failure = session.reader.flushBeforeSignOut()
            if (failure != null) return@operation failedConnection(failure.readerErrorKind())
            composition?.flushOtherChanges?.invoke()
            AppleLibraryReaderConnection(false, false, session.discardedPendingChanges, null)
        }

    /**
     * Whether signing in to the saved account is under way. While it is, songs that are not on this
     * device read as `streamable`, though nothing is sent yet: the shell holds a song tapped now
     * until the sign-in ends. False when it fails; an answer or an unreachable report ends it too.
     */
    public fun expectServer(expected: Boolean) {
        onReader { composition?.session?.reader?.expectServer(expected) }
    }

    /**
     * Calls [listener] on the main thread each time a reconnect finds the server there, before the
     * open screens are read again; [reconnect]'s own completion comes after them. A retry the reader
     * makes by itself is told here too. One listener: a later call replaces it.
     */
    public fun observeServerAnswers(listener: () -> Unit) {
        onReader {
            composition?.session?.reader?.serverAnswered = { onMain { if (!isClosed) listener() } }
        }
    }

    /** Whether a song waits for its sound, so that a line that brings nothing is noticed for it too. */
    public fun songWaits(waits: Boolean) {
        onReader { composition?.session?.reader?.songWaits(waits) }
    }

    /**
     * Calls [listener] on the main thread with true once nothing gets through to the server although the device has a
     * network, and with false once something does again. One listener: a later call replaces it.
     */
    public fun observeServerAway(listener: (Boolean) -> Unit) {
        onReader {
            composition?.session?.reader?.serverAwayChanged = { away -> onMain { if (!isClosed) listener(away) } }
        }
    }

    /**
     * Local download promotion/removal: republishes playability without any server read. Every state a
     * download passes through calls this, and one pass republishes every open screen, so calls that
     * arrive while a pass is still queued are that pass: a library downloading in the background
     * must not line up ahead of the page the listener just opened.
     */
    public fun downloadsChanged() {
        if (!downloadsPassQueued.compareAndSet(expectedValue = false, newValue = true)) return
        val queued = onReader {
            downloadsPassQueued.store(false)
            composition?.session?.reader?.downloadsChanged()
        }
        if (!queued) downloadsPassQueued.store(false)
    }

    private val downloadsPassQueued = AtomicBoolean(false)

    /**
     * Reachability as the platform reports it; call it on every change. Unreachable takes the reader
     * offline at once: from then on nothing is read or sent — no window, search, look-ahead,
     * [connect] or change — until a reachable report or a [reconnect] starts the reconnect, whose
     * outbox flush and epoch read come first. Reachable while offline requests a [reconnect]; the
     * reader is back online only once that reconnect has read the epoch.
     */
    public fun setOnline(reachable: Boolean) {
        onReader { composition?.session?.setOnline(reachable) }
    }

    /** A restored transport path retires a reconnect still waiting on the previous path. */
    public fun networkPathRestored() {
        networkPathRestored(onlyCar = false)
    }

    public fun networkPathRestored(onlyCar: Boolean) {
        onReader { composition?.session?.reader?.setOnline(true, newPath = true, onlyCar = onlyCar) }
    }

    /**
     * Foreground transitions after construction, whose `foreground` argument stated the first; call
     * it on every change. The epoch cadence and a reconnect's automatic retry run only in the
     * foreground (core policy, §16.11 and §16.14), and a return to the foreground while offline and
     * reported reachable starts a reconnect.
     */
    public fun setForeground(foreground: Boolean) {
        onReader { composition?.session?.reader?.setForeground(foreground) }
    }

    /** Low Data Mode or a metered connection: no speculative reads (§16.13). */
    public fun setNetworkConstrained(constrained: Boolean) {
        onReader { composition?.session?.reader?.setNetworkConstrained(constrained) }
    }

    /**
     * Closes every subscription, cancels every read, releases the database and transport and stops
     * the reader's thread. Idempotent, and returns at once. Nothing is published after it returns —
     * a publication already queued for the main thread is dropped when it arrives — provided it is
     * called on the main thread; from another thread, a delivery already running may finish.
     *
     * The teardown runs on the reader's thread BEHIND every call already queued there. A window or
     * search subscription call among them does nothing when it runs — no SQL, no request, no
     * delivery; every other call still runs first. So each pending completion is delivered exactly
     * once, possibly after this returns:
     * an operation that finished before the teardown with its result (a success that has already
     * completed wins, §7.2), one still in flight at the teardown as `cancelled`, and one requested
     * after this call as `closed`. The reader may still write to the database until the teardown has
     * run — use [close] with a completion when that matters.
     */
    public fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closingDiscover=discoverClients.load()
        closingDiscover.forEach {it.close()}
        try {
            readerScope.launch {
                val closing = composition
                composition = null
                try {
                    closingDiscover.forEach {it.closeFromReader()}
                    windows.toList().forEach(AppleLibraryWindowSubscription::closeFromClient)
                    searches.toList().forEach(AppleLibrarySearchSubscription::closeFromClient)
                    outcomeSubscriptions.toList().forEach(AppleLibraryFavouriteOutcomeSubscription::closeFromClient)
                    closing?.session?.closeDiscoverClients()
                    closing?.session?.reader?.setForeground(false)
                } catch (_: Throwable) {
                    // Closing is best effort and exports nothing.
                }
                // Every read is cancelled BEFORE the database and transport are released, so no
                // coroutine resumes into a closed store. This block runs on, synchronously.
                readerScope.cancel()
                try {
                    closing?.release?.invoke()
                } catch (_: Throwable) {
                }
            }.invokeOnCompletion { stopReaderThread() }
        } catch (_: Throwable) {
            stopReaderThread()
        }
    }

    /**
     * [close], then [completion] on the main thread once the reader's thread has stopped: every call
     * queued before the close has run, the database and transport are released, and nothing will
     * read or write the database again. Account deletion (§14.7 step 6) must wait for this before it
     * deletes the account's rows, or the reader could write seen-cache rows after them. Called
     * exactly once; a second close waits for the same moment.
     */
    public fun close(completion: () -> Unit) {
        close()
        try {
            terminated.invokeOnCompletion { onMain(completion) }
        } catch (_: Throwable) {
        }
    }

    /** Completes once the reader's thread has stopped; for tests, which then close their database. */
    internal suspend fun awaitTermination() = terminated.await()

    /** For tests: whether the reader's thread has stopped. */
    internal val isTerminated: Boolean get() = terminated.isCompleted

    // ---- Internals ----------------------------------------------------------------------------------------------

    /**
     * Runs [block] on the reader's thread, after every call made before it. Returns false, running
     * nothing, once the client is closed.
     */
    internal fun onReader(block: () -> Unit): Boolean {
        if (closed.load()) return false
        return try {
            readerScope.launch { block() }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Runs [block] on the main thread. A failing listener stops only its own delivery. */
    internal fun onMain(block: () -> Unit) {
        try {
            mainScope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // A listener's own failure is not the facade's to propagate (§7.2).
                }
            }
        } catch (_: Throwable) {
            // The main dispatcher refused the block; there is nothing left to deliver to.
        }
    }

    /**
     * The composition hook for the playlist and lyrics facades ([AppleLibraryPlaylistClient],
     * [AppleLibraryLyricsClient]): runs [block] on the reader's thread with this client's session,
     * after every call made before it, or does nothing once the client is closed or when the
     * session could not be built. [block] must not throw.
     */
    internal fun onSession(block:(LibraryReaderSession)->Unit):Boolean = onSession({},block)
    internal fun onSession(onUnavailable:()->Unit,block:(LibraryReaderSession)->Unit):Boolean = onReader {
        val session=composition?.session
        if(session==null){onUnavailable();return@onReader}
        try {block(session)} catch(cancelled:CancellationException){throw cancelled}
        catch(failure:Throwable){uncaughtFailures+=failure;onUnavailable()}
    }

    internal fun register(subscription: AppleLibraryWindowSubscription) {
        windows += subscription
    }

    internal fun unregister(subscription: AppleLibraryWindowSubscription) {
        windows -= subscription
    }

    internal fun register(subscription: AppleLibrarySearchSubscription) {
        searches += subscription
    }

    internal fun unregister(subscription: AppleLibrarySearchSubscription) {
        searches -= subscription
    }

    internal fun unregister(subscription: AppleLibraryFavouriteOutcomeSubscription) {
        outcomeSubscriptions -= subscription
    }

    private fun fanOutOutcome(outcome: MutationOutcome) {
        val converted = try {
            outcome.toApple()
        } catch (_: Throwable) {
            return
        }
        outcomeSubscriptions.toList().forEach { it.emit(converted) }
    }

    /**
     * My Library's add or remove (§29.9), with the same input checks, NotRecorded fallback and
     * outcome stream as a favourite; [AppleMyLibraryClient] is the public entry point.
     */
    internal fun changeInLibrary(kind: String, rawId: String, member: Boolean, albumRawId: String? = null): Boolean {
        val entity = LibraryEntityKind.fromWireName(kind) ?: return false
        if (rawId.isBlank()) return false
        val target = LibraryEntityRef(entity, rawId)
        return onReader {
            val library = composition?.session?.myLibrary
            if (library == null) {
                fanOutOutcome(MutationOutcome.NotRecorded(target, MutationField.InLibrary))
                return@onReader
            }
            try {
                if (member) library.add(target) else library.remove(target, albumRawId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                fanOutOutcome(MutationOutcome.NotRecorded(target, MutationField.InLibrary))
            }
        }
    }

    private fun change(
        kind: String,
        rawId: String,
        field: MutationField,
        apply: (LibraryFavourites, LibraryEntityRef) -> Unit,
    ): Boolean {
        // A playlist can be kept in My Library, but no server takes a favourite or a rating of one.
        val entity = LibraryEntityKind.fromWireName(kind)?.takeIf { it != LibraryEntityKind.Playlist } ?: return false
        if (rawId.isBlank()) return false
        val target = LibraryEntityRef(entity, rawId)
        return onReader {
            val favourites = composition?.session?.favourites
            if (favourites == null) {
                fanOutOutcome(MutationOutcome.NotRecorded(target, field))
                return@onReader
            }
            try {
                // Through the favourites, never the outbox directly: they republish every window
                // and search showing the target synchronously, before any send (§16.20, CONF-84).
                apply(favourites, target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                fanOutOutcome(MutationOutcome.NotRecorded(target, field))
            }
        }
    }

    /**
     * §7.2's operation: returns a handle at once and completes exactly once, on the main thread —
     * with the result, or with [failed] of `cancelled`, `closed` or `internalFailure`.
     */
    internal fun <T> operation(
        completion: (T) -> Unit,
        failed: (String) -> T,
        work: suspend (LibraryReaderSession) -> T,
    ): AppleLibraryReaderOperation {
        val operation = AppleLibraryReaderOperation()
        fun finish(result: T) {
            if (operation.claim()) onMain { completion(result) }
        }
        if (closed.load()) {
            finish(failed("closed"))
            return operation
        }
        try {
            val job = readerScope.launch(start = CoroutineStart.LAZY) {
                val session = composition?.session
                val result = if (session == null) {
                    failed("internalFailure")
                } else {
                    try {
                        work(session)
                    } catch (cancelled: CancellationException) {
                        finish(failed("cancelled"))
                        throw cancelled
                    } catch (_: Throwable) {
                        failed("internalFailure")
                    }
                }
                finish(result)
            }
            job.invokeOnCompletion { cause -> if (cause != null) finish(failed("cancelled")) }
            operation.attach(job)
            job.start()
        } catch (_: Throwable) {
            finish(failed("closed"))
        }
        return operation
    }

    private fun stopReaderThread() {
        // Never on the reader's own thread: closing the dispatcher waits for that thread to finish.
        try {
            GlobalScope.launch(Dispatchers.Default) {
                try {
                    readerDispatcher.close()
                } catch (_: Throwable) {
                }
                terminated.complete(Unit)
            }
        } catch (_: Throwable) {
            terminated.complete(Unit)
        }
    }
}

/** A session and what closing it releases; the production one owns its database and transport. */
internal class AppleLibraryReaderComposition(
    val session: LibraryReaderSession,
    val searchConfig: LibrarySearchConfig = LibrarySearchConfig(searchLyrics = true),
    val pendingOtherChanges: () -> Long? = { 0L },
    val flushOtherChanges: suspend () -> Unit = {},
    val release: () -> Unit = {},
)

/** What THIS connect or reconnect read — never an earlier reading of the session. */
private fun LibraryReaderSession.connection(outcome: ReaderConnectionOutcome) = when (outcome) {
    is ReaderConnectionOutcome.Read -> AppleLibraryReaderConnection(
        epochKnown = true,
        serverReportsNoEpoch = outcome.epoch.stamp == null,
        discardedPendingChanges = discardedPendingChanges,
        errorKind = null,
    )
    is ReaderConnectionOutcome.Failed ->
        AppleLibraryReaderConnection(false, false, discardedPendingChanges, outcome.error.readerErrorKind())
    ReaderConnectionOutcome.InternalFailure ->
        AppleLibraryReaderConnection(false, false, discardedPendingChanges, "internalFailure")
}

private fun failedConnection(kind: String) = AppleLibraryReaderConnection(false, false, 0, kind)

private fun productionComposer(
    databaseName: String,
    account: AppleLibraryReaderAccount,
    readsDownloads: Boolean,
    downloadRootPath: String?,
    authorization: AppleLibraryReaderIdentityAuthorization,
): (CoroutineScope, Boolean) -> AppleLibraryReaderComposition = { scope, foreground ->
    var store: DulcetDatabaseStore? = null
    var transport: KtorLibraryEndpointTransport? = null
    try {
        require(databaseName.isNotBlank())
        val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase().also { store = it }
        val live = KtorLibraryEndpointTransport(
            LibraryBrowseRequest(
                providerInstanceId = account.providerInstanceId,
                normalizedBaseUrl = account.normalizedBaseUrl,
                username = account.username,
                password = account.password,
                allowLocalHttp = account.allowLocalHttp,
            ),
            saltSource = null,
            logSink = null,
            hostResolver = systemHostResolver(),
        ).also { transport = it }
        val cache = SeenCacheStore(opened, AppleLibraryReaderWallClock)
            .bind(CacheBinding(account.providerInstanceId, account.normalizedBaseUrl, account.username))
        val scrobbleClock = OutboxWallClock { AppleLibraryReaderWallClock.nowEpochMilliseconds() }
        val validateIdentity: suspend () -> DomainError? = {
            val error = ServerIdentityGate(opened.database, account.providerInstanceId,
                AccountConnectionRequest(account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)).validate()
            if (error == DomainError.Protocol.ServerIdentityChanged) authorization.reject()
            if (authorization.currentToken() == null) DomainError.Protocol.ServerIdentityChanged else error
        }
        AppleLibraryReaderComposition(
            // The download source is the same database's `download` table, where this device keeps
            // downloads; tvOS keeps none (§14.5) and is given no source.
            // Playlist editing reaches the shells through [AppleLibraryPlaylistClient], using the
            // server's advertised `formPost` capability (remembered across launches).
            session = LibraryReaderSession(
                opened.database, cache, live, scope,
                LibraryReaderConfig(keepsWholeAlbumList = true),
                downloads = if (readsDownloads) {
                    DownloadedTrackSource.fromDownloads(opened.database, downloadRootPath, okio.FileSystem.SYSTEM)
                } else {
                    DownloadedTrackSource.None
                },
                formPost = null,
                foreground = foreground,
                identityAuthorization = authorization::currentToken,
                validateServerIdentity = validateIdentity,
            ),
            pendingOtherChanges = {
                try {
                    PersistentScrobbleOutbox(opened.database, scrobbleClock)
                        .pending(ServerId(account.providerInstanceId)).size.toLong()
                } catch (_: Throwable) {
                    null
                }
            },
            flushOtherChanges = {
                val outbox = PersistentScrobbleOutbox(opened.database, scrobbleClock)
                if (outbox.pending(ServerId(account.providerInstanceId)).isNotEmpty()) {
                    val sender = ScrobbleEndpointSender(
                        PlaybackEndpointAccount(
                            providerInstanceId = account.providerInstanceId,
                            normalizedBaseUrl = account.normalizedBaseUrl,
                            username = account.username,
                            password = account.password,
                            allowLocalHttp = account.allowLocalHttp,
                        ),
                        authorization::currentToken,
                    )
                    val monotonicOrigin = TimeSource.Monotonic.markNow()
                    try {
                        withTimeoutOrNull(5.seconds) {
                            ScrobbleOutboxDeliveryWorker(
                                serverId = ServerId(account.providerInstanceId),
                                outbox = outbox,
                                sender = sender,
                                wallClock = scrobbleClock,
                                monotonicClock = OutboxMonotonicClock { monotonicOrigin.elapsedNow() },
                                diagnosticSink = ScrobbleOutboxDiagnosticSink {},
                                validateServerIdentity = validateIdentity,
                            ).onForeground()
                        }
                    } finally {
                        sender.close()
                    }
                }
            },
            release = {
                live.close()
                opened.close()
            },
        )
    } catch (failure: Throwable) {
        try {
            transport?.close()
            store?.close()
        } catch (_: Throwable) {
        }
        throw failure
    }
}

/** Wall-clock milliseconds for the seen-cache's ages and retention; never used to order anything. */
private object AppleLibraryReaderWallClock : SeenCacheWallClock {
    override fun nowEpochMilliseconds(): Long = (NSDate().timeIntervalSince1970 * 1_000.0).toLong()
}

// ---- Inputs ---------------------------------------------------------------------------------------------------

/** Credential-bearing account input copied from Swift; never rendered, logged or published. */
public class AppleLibraryReaderAccount(
    public val providerInstanceId: String,
    public val normalizedBaseUrl: String,
    public val username: String,
    public val password: String,
    public val allowLocalHttp: Boolean,
) {
    override fun toString(): String = "AppleLibraryReaderAccount(<redacted>)"
}

/**
 * Which screen to open (§16.9). [kind] is one of:
 *
 * - `albumList` — [listType] is a `getAlbumList2` type: `alphabeticalByName`,
 *   `alphabeticalByArtist`, `newest`, `byYear` (needs [fromYear] and [toYear]), `byGenre` (needs
 *   [genre]), `recent`, `frequent`, `highest`, `starred` or `random`; [musicFolderId] optional.
 * - `artists` ([musicFolderId] optional), `playlists`, `starred`, `genres`.
 * - `playlists.mine`, `playlists.server` — the playlists of My Library and of the Server Library (§29.9).
 * - `artist`, `album`, `playlist` — [rawId] is the opaque id.
 * - `songsByGenre` — [genre]; [musicFolderId] optional.
 * - `homeRow` — one row of a home screen: [listType] is `favourites` or a single-page album list
 *   type. A home screen is one subscription per row, so each row publishes on its own (CONF-86).
 *
 * A request that names nothing the core can open publishes one `unavailable` publication whose
 * reason is `failed` with error kind `input`.
 */
public class AppleLibraryWindowRequest(
    public val kind: String,
    public val rawId: String?,
    public val listType: String?,
    public val genre: String?,
    /** `byYear` only; zero or negative means none. */
    public val fromYear: Int,
    /** `byYear` only; zero or negative means none. */
    public val toYear: Int,
    public val musicFolderId: String?,
)

/** What [AppleLibraryReaderClient.readOn] found: the rows that can play, all rows passed, and the place after them. */
public class AppleLibraryListRun internal constructor(
    public val items: List<AppleLibraryReaderItem>,
    public val passed: List<String>,
    public val nextOffset: Int,
    /** The list has nothing after these. */
    public val ends: Boolean,
)

/** What a request opens: one screen, or one home-screen row. */
internal sealed interface AppleLibraryWindowTarget {
    class Screen(val query: LibraryQuery) : AppleLibraryWindowTarget
    class HomeRow(val row: LibraryHomeRow) : AppleLibraryWindowTarget
}

/** Throws [IllegalArgumentException] for a request that names nothing the core can open. */
internal fun AppleLibraryWindowRequest.toTarget(): AppleLibraryWindowTarget {
    fun id(): String = requireNotNull(rawId?.takeIf { it.isNotBlank() }) { "missing id" }
    fun type(): AlbumListType = requireNotNull(AlbumListType.entries.firstOrNull { it.wireName == listType }) { "unknown list type" }
    fun year(value: Int): Int? = value.takeIf { it > 0 }
    val folder = musicFolderId?.takeIf { it.isNotBlank() }
    return when (kind) {
        "listenNow" -> AppleLibraryWindowTarget.Screen(LibraryQuery.ListenNow(
            requireNotNull(ListenNowShelf.entries.firstOrNull { it.wireName == listType }) { "unknown shelf" },
            seedRawId = rawId?.takeIf { it.isNotBlank() },
        ))
        "albumList" -> AppleLibraryWindowTarget.Screen(
            LibraryQuery.AlbumList(type(), year(fromYear), year(toYear), genre?.takeIf { it.isNotBlank() }, folder),
        )
        "artists" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Artists(folder))
        "artist" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Artist(id()))
        "album" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Album(id(), downloadedOnly = listType == "downloaded"))
        "playlists" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Playlists)
        "playlists.page" -> AppleLibraryWindowTarget.Screen(LibraryQuery.PlaylistsPage)
        "playlists.mine" -> AppleLibraryWindowTarget.Screen(LibraryQuery.MyPlaylists())
        "playlists.mine.page" -> AppleLibraryWindowTarget.Screen(LibraryQuery.MyPlaylists(isPage = true))
        "playlists.server" -> AppleLibraryWindowTarget.Screen(LibraryQuery.ServerPlaylists())
        "playlists.server.page" -> AppleLibraryWindowTarget.Screen(LibraryQuery.ServerPlaylists(isPage = true))
        "playlist" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Playlist(id()))
        "shuffleSongs" -> AppleLibraryWindowTarget.Screen(LibraryQuery.ShuffleSongs)
        "starred" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Starred)
        "songs" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Songs(listType ?: "title", genre ?: ""))
        "songs.found" -> AppleLibraryWindowTarget.Screen(LibraryQuery.SongsFound(requireNotNull(genre?.takeIf { it.isNotBlank() }) { "missing text" }))
        "albums.found" -> AppleLibraryWindowTarget.Screen(LibraryQuery.AlbumsFound(requireNotNull(genre?.takeIf { it.isNotBlank() }) { "missing text" }))
        "downloaded" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Downloaded)
        "downloaded.albums" -> AppleLibraryWindowTarget.Screen(LibraryQuery.DownloadedAlbums)
        "downloaded.albums.recent" -> AppleLibraryWindowTarget.Screen(LibraryQuery.DownloadedAlbumsRecent)
        "downloaded.artists" -> AppleLibraryWindowTarget.Screen(LibraryQuery.DownloadedArtists)
        "downloaded.playlists" -> AppleLibraryWindowTarget.Screen(LibraryQuery.DownloadedPlaylists)
        "pinned" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Pinned)
        "searched" -> AppleLibraryWindowTarget.Screen(LibraryQuery.RecentlySearched)
        "artistTopSongs" -> AppleLibraryWindowTarget.Screen(LibraryQuery.ArtistTopSongs(id()))
        "similarArtists" -> AppleLibraryWindowTarget.Screen(LibraryQuery.SimilarArtists(id()))
        "genres" -> AppleLibraryWindowTarget.Screen(LibraryQuery.Genres)
        "songsByGenre" -> AppleLibraryWindowTarget.Screen(
            LibraryQuery.SongsByGenre(requireNotNull(genre?.takeIf { it.isNotBlank() }) { "missing genre" }, folder),
        )
        "homeRow" -> AppleLibraryWindowTarget.HomeRow(
            if (listType == "favourites") {
                LibraryHomeRow.Favourites
            } else {
                // A home row is one page of an album list, under the same rules as the list itself.
                val type = type()
                LibraryQuery.AlbumList(type)
                LibraryHomeRow.Albums(type)
            },
        )
        else -> throw IllegalArgumentException("unknown window kind")
    }
}

// ---- Listeners ------------------------------------------------------------------------------------------------

/** Receives a window's publications, on the main thread, until its subscription is closed. */
public interface AppleLibraryWindowListener {
    /**
     * The same publication on the reader's thread, before it is delivered: a shell copies the rows
     * here, so that a list of 10,000 is never copied on the main thread. A row that did not change
     * since the last publication is the same object, so only the others need a new copy (§16.18).
     */
    public fun prepareWindowPublication(publication: AppleLibraryWindowPublication) {}

    public fun onWindowPublication(publication: AppleLibraryWindowPublication)
}

/** Receives search publications, on the main thread, until the subscription is closed. */
public interface AppleLibrarySearchListener {
    /** Copies the rows on the reader's thread before delivery, as for a window. */
    public fun prepareSearchPublication(publication: AppleLibrarySearchPublication) {}

    public fun onSearchPublication(publication: AppleLibrarySearchPublication)
}

/** Receives how each favourite or rating change ended, on the main thread. */
public interface AppleLibraryFavouriteOutcomeListener {
    public fun onOutcome(outcome: AppleLibraryFavouriteOutcome)
}

/**
 * The synchronous handle of one asynchronous operation (§7.2). [cancel] is best-effort and
 * idempotent; the completion is always called exactly once, on the main thread, and a cancelled
 * operation completes with error kind `cancelled`. A success that has already completed wins.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AppleLibraryReaderOperation internal constructor() {
    private val finished = AtomicBoolean(false)
    private val job = AtomicReference<kotlinx.coroutines.Job?>(null)

    public fun cancel() {
        try {
            job.load()?.cancel()
        } catch (_: Throwable) {
        }
    }

    internal fun attach(job: kotlinx.coroutines.Job) = this.job.store(job)

    /** The completion barrier: true exactly once. */
    internal fun claim(): Boolean = finished.compareAndSet(false, true)
}

// ---- Subscriptions --------------------------------------------------------------------------------------------

/**
 * One open screen (§16.18). Every method returns at once and runs on the reader's thread in call
 * order; publications arrive on the listener on the main thread.
 *
 * [close] is idempotent, cancels the screen's in-flight reads and drops the listener: nothing is
 * delivered after it returns — including a publication the reader built before the close and had
 * not yet delivered. Call it on the main thread for that guarantee; from another thread, a delivery
 * already running may finish.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AppleLibraryWindowSubscription internal constructor(
    private val client: AppleLibraryReaderClient,
    listener: AppleLibraryWindowListener,
) {
    private val listener = AtomicReference<AppleLibraryWindowListener?>(listener)

    /** The latest publication DELIVERED to the listener — what the shell's indexes refer to. */
    private val delivered = AtomicReference<AppleLibraryWindowPublication?>(null)

    // Reader-thread state.
    private var handle: LibraryWindowHandle? = null
    private var home: LibraryHomeHandle? = null
    private var providerInstanceId = ""
    private var sequence = 0
    private var emitted: AppleLibraryWindowPublication? = null
    private var rows = AppleReaderRows()

    /** The reader's wall clock, and its reading when the latest `live` publication was emitted. */
    private var clock: (() -> Long)? = null
    private var liveAt: Long? = null

    /**
     * Reads the next page of a paged list, at most one page beyond the viewport. One not made —
     * offline, failed, or discarded by a rebase — is owed: the screen says `cached` with reason
     * `failed` or `owed`, never `live`, and the next [refresh] or reconnect makes it (§16.14).
     */
    public fun loadMore() {
        call { it.loadMore() }
    }

    public fun setCovered(value: Boolean) {
        call { it.setCovered(value) }
    }

    /**
     * Reads the page before a window that starts below the top (after a rebase, §16.12). Owed when
     * not made, as [loadMore] is.
     */
    public fun loadBefore() {
        call { it.loadBefore() }
    }

    /** Moves an alphabetical list to [letter] (`"A"`..`"Z"` or `"#"`), anchoring in place or rebasing. */
    public fun jumpToLetter(letter: String) {
        call(publishFailure = false) { it.jumpToLetter(letter) }
    }

    /** Reads a long list at the server positions [first]..[last], where none of their rows is loaded. */
    public fun jumpToPositions(first: Int, last: Int) {
        call(publishFailure = false) { it.jumpToPositions(first, last) }
    }

    /**
     * Re-reads the visible pages whatever their age, then makes any [loadMore] or [loadBefore]
     * still owed — so a "Try again" for a screen saying `failed` retries a failed "load more" too.
     * It does nothing while the reader is offline —
     * a screen saying `offline`, or naming the reconnect failure that keeps the reader offline, such
     * as `failed` of kind `authentication`, or `internalFailure`. A "Try again" for such a screen
     * must call the client's `reconnect`, which runs the whole sequence and then re-reads every
     * screen (§16.14).
     */
    public fun refresh() {
        call { it.refresh() }
    }

    /**
     * The visible range, as indexes into the latest publication THIS LISTENER RECEIVED. The reader
     * may already have published a newer one that is still on its way to the main thread (a page
     * prepended, a rebase, a revalidation that shortened the list); the range is then carried over
     * to that publication by item identity and clamped to it, so the viewport the reader rebases and
     * looks ahead around is the one on screen. Any range is accepted. A viewport is a hint: it never
     * publishes anything, and never a failure.
     */
    public fun setViewport(first: Int, last: Int) {
        val seen = delivered.load()
        val anchors = seen?.let { publication ->
            SeenViewport(publication.sequence, publication.items.getOrNull(first)?.key(), publication.items.getOrNull(last)?.key())
        }
        call(publishFailure = false) { handle ->
            val (from, to) = translateViewport(first, last, anchors, emitted)
            handle.setViewport(from, to)
        }
    }

    /**
     * Idempotent. Called on the main thread, nothing is delivered after it returns; and a call on
     * this subscription queued before it does nothing when it runs.
     */
    public fun close() {
        if (listener.exchange(null) == null) return
        client.onReader(::closeOnReader)
    }

    // ---- Reader thread ----------------------------------------------------------------------------------------

    internal fun open(composition: AppleLibraryReaderComposition?, request: AppleLibraryWindowRequest, forCar: Boolean = false) {
        if (listener.load() == null) return
        client.register(this)
        if (composition == null) {
            AppleReaderDiagnostics.failed("window open")
            emit(readerFailurePublication(sequence + 1, emitted, errorKind = null))
            return
        }
        val reader = composition.session.reader
        providerInstanceId = reader.cache.serverId
        clock = reader.cache::now
        try {
            when (val target = request.toTarget()) {
                is AppleLibraryWindowTarget.Screen -> handle = reader.open(target.query, forCar, ::publish)
                is AppleLibraryWindowTarget.HomeRow -> {
                    val row = reader.openHome(listOf(target.row)) { _, publication -> publish(publication) }
                    home = row
                    handle = row.row(0)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            emit(readerFailurePublication(sequence + 1, emitted, errorKind = "input"))
        } catch (failure: Throwable) {
            AppleReaderDiagnostics.failed("window open", failure)
            emit(readerFailurePublication(sequence + 1, emitted, errorKind = null))
        }
    }

    internal fun closeFromClient() {
        listener.store(null)
        closeOnReader()
    }

    private fun closeOnReader() {
        try {
            home?.close() ?: handle?.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
        home = null
        handle = null
        client.unregister(this)
    }

    /**
     * Runs [action] on the reader's thread. A throw says the screen failed — over the content shown
     * — unless the call is only a hint ([publishFailure] false), which records it for tests instead.
     */
    private fun call(publishFailure: Boolean = true, action: (LibraryWindowHandle) -> Unit) {
        if (listener.load() == null) return
        client.onReader {
            // Checked again when it RUNS: a call queued before a close of this subscription or of
            // the client does nothing once that close has returned — no SQL, no request.
            if (listener.load() == null || client.isClosed) return@onReader
            val current = handle ?: return@onReader
            try {
                action(current)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (publishFailure) {
                    AppleReaderDiagnostics.failed("window call", failure)
                    emit(failurePublication())
                } else {
                    client.uncaughtFailures += failure
                }
            }
        }
    }

    private fun failurePublication() = readerFailurePublication(sequence + 1, emitted, errorKind = null, previousLiveAt = liveAt)

    /** The core's publication, copied into the closed shape on the reader's thread. */
    private fun publish(publication: LibraryPublication) {
        val converted = try {
            rows = rows.next(publication.items, providerInstanceId)
            publication.toApple(providerInstanceId, sequence + 1, rows.apple)
        } catch (failure: Throwable) {
            AppleReaderDiagnostics.failed("window publication", failure)
            failurePublication()
        }
        emit(converted)
    }

    private fun emit(publication: AppleLibraryWindowPublication) {
        sequence = publication.sequence
        emitted = publication
        if (publication.freshness.kind == "live") {
            liveAt = try {
                clock?.invoke()
            } catch (_: Throwable) {
                null
            }
        }
        try {
            listener.load()?.prepareWindowPublication(publication)
        } catch (_: Throwable) {
            // As its delivery: a listener's own failure is not the facade's to propagate (§7.2).
        }
        client.onMain { deliver(publication) }
    }

    /**
     * Main thread. The listener and the client's state are read HERE, so a close of this
     * subscription or of the client that ran first drops this publication.
     */
    private fun deliver(publication: AppleLibraryWindowPublication) {
        if (client.isClosed) return
        val current = listener.load() ?: return
        delivered.store(publication)
        current.onWindowPublication(publication)
    }

    /** A subscription made on a closed client: one statement of fact, never silence. */
    internal fun emitClosed() {
        val publication = readerFailurePublication(1, null, errorKind = "closed")
        client.onMain { listener.load()?.onWindowPublication(publication) }
    }
}

/**
 * One search (§16.15). [updateQuery] publishes the device's rows at once and the server's after
 * the core's debounce; [close] is idempotent and cancels the server request.
 *
 * Every keystroke is answered. With no search session (the client's session could not be built),
 * a keystroke is kept and answered at once with the reader's failure for that query; on a
 * subscription made on a closed client, with `closed` for it. A failure always names the text in
 * the field, so the shell can show it rather than wait for an answer that will not come. A
 * subscription open when its client closes says nothing more, as every subscription.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AppleLibrarySearchSubscription internal constructor(
    private val client: AppleLibraryReaderClient,
    listener: AppleLibrarySearchListener,
    private val inMyLibrary: Boolean = false,
) {
    private val listener = AtomicReference<AppleLibrarySearchListener?>(listener)

    /**
     * The query in the field. New typing can supersede a lookup already running on the reader,
     * and a keystroke on a closed client can still be answered without entering the reader.
     */
    private val lastTyped = AtomicReference<String?>(null)

    /** Made on a client already closed: never opened, so every call is answered with `closed`. */
    private val bornClosed = AtomicBoolean(false)

    // Reader-thread state.
    private var session: LibrarySearchSession? = null
    private var sequence = 0
    private val memory = SearchFacadeMemory<AppleLibrarySearchRow>()

    public fun updateQuery(text: String) {
        if (listener.load() == null) return
        val typedAt = TimeSource.Monotonic.markNow()
        lastTyped.store(text)
        call(typed = text) { current ->
            current.updateQuery(text, typedAt) {
                if (lastTyped.load() != text || listener.load() == null || client.isClosed) {
                    throw CancellationException("Search superseded")
                }
            }
        }
    }

    /**
     * Runs the current query again, as if retyped. With no search session it answers again with
     * the reader's failure for the current query: an Apple client does not retry a setup that
     * failed (§16.15).
     */
    public fun refresh() {
        call { it.refresh() }
    }

    /**
     * Idempotent. Called on the main thread, nothing is delivered after it returns; and a call on
     * this subscription queued before it does nothing when it runs.
     */
    public fun close() {
        if (listener.exchange(null) == null) return
        client.onReader(::closeOnReader)
    }

    internal fun open(composition: AppleLibraryReaderComposition?) {
        if (listener.load() == null) return
        client.register(this)
        if (composition == null) {
            AppleReaderDiagnostics.failed("search open")
            emit(searchFailurePublication("internalFailure"))
            return
        }
        try {
            session = composition.session.openSearch(composition.searchConfig, inMyLibrary, ::publish)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            AppleReaderDiagnostics.failed("search open", failure)
            emit(searchFailurePublication("internalFailure"))
        }
    }

    internal fun closeFromClient() {
        listener.store(null)
        closeOnReader()
    }

    private fun closeOnReader() {
        try {
            session?.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
        session = null
        client.unregister(this)
    }

    /**
     * Runs [action] on the reader's thread with the search session; [typed], when given, is kept
     * first. With no session the call is answered with the reader's failure for the current query.
     */
    private fun call(typed: String? = null, action: (LibrarySearchSession) -> Boolean) {
        if (listener.load() == null) return
        val queued = client.onReader {
            // Checked again when it RUNS: a call queued before a close of this subscription or of
            // the client does nothing once that close has returned — no SQL, no request.
            if (listener.load() == null || client.isClosed) return@onReader
            if (typed != null) memory.type(typed)
            val current = session
            if (current == null) {
                AppleReaderDiagnostics.failed("search call")
                emit(searchFailurePublication("internalFailure"))
                return@onReader
            }
            try {
                if (!action(current)) {
                    AppleReaderDiagnostics.failed("search device lookup")
                    emit(searchFailurePublication("internalFailure"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AppleReaderDiagnostics.failed("search call", failure)
                emit(searchFailurePublication("internalFailure"))
            }
        }
        if (!queued && bornClosed.load()) emitClosed()
    }

    private fun publish(publication: LibrarySearchPublication) {
        if (lastTyped.load() != publication.query) return
        val converted = try {
            publication.toApple()
        } catch (failure: Throwable) {
            AppleReaderDiagnostics.failed("search publication", failure)
            searchFailurePublication("internalFailure")
        }
        emit(converted)
    }

    private fun emit(publication: AppleLibrarySearchPublication) {
        sequence += 1
        val numbered = AppleLibrarySearchPublication(
            publication.query, sequence, publication.scope, publication.errorKind,
            publication.seenArtistCount, publication.seenAlbumCount, publication.seenTrackCount, publication.rows,
            publication.topResultIndex, publication.serverPending,
        )
        memory.shown(numbered.query, numbered.rows)
        try {
            listener.load()?.prepareSearchPublication(numbered)
        } catch (_: Throwable) {
            // A listener's failure must not stop delivery.
        }
        client.onMain { deliver(numbered) }
    }

    /** Main thread; see the window subscription's `deliver`. */
    private fun deliver(publication: AppleLibrarySearchPublication) {
        if (client.isClosed) return
        listener.load()?.onSearchPublication(publication)
    }

    /**
     * For the query in the field: the device's rows already shown for it stay, under a failed
     * scope (an error never replaces content).
     */
    private fun searchFailurePublication(errorKind: String) = AppleLibrarySearchPublication(
        query = memory.failureQuery,
        sequence = 0,
        scope = "deviceServerFailed",
        errorKind = errorKind,
        seenArtistCount = null,
        seenAlbumCount = null,
        seenTrackCount = null,
        rows = memory.failureRows,
        topResultIndex = null,
        serverPending = false,
    )

    /** Made on a closed client: one statement of fact, never silence. */
    internal fun openedOnClosedClient() {
        AppleReaderDiagnostics.failed("search on a closed reader")
        bornClosed.store(true)
        emitClosed()
    }

    /** `closed`, for the query last typed. */
    private fun emitClosed() {
        val publication = AppleLibrarySearchPublication(
            lastTyped.load() ?: "", 1, "deviceServerFailed", "closed", null, null, null, emptyList(), null, false,
        )
        client.onMain { listener.load()?.onSearchPublication(publication) }
    }
}

/** The stream of favourite and rating outcomes. [close] is idempotent. */
@OptIn(ExperimentalAtomicApi::class)
public class AppleLibraryFavouriteOutcomeSubscription internal constructor(
    private val client: AppleLibraryReaderClient,
    listener: AppleLibraryFavouriteOutcomeListener,
) {
    private val listener = AtomicReference<AppleLibraryFavouriteOutcomeListener?>(listener)

    public fun close() {
        if (listener.exchange(null) == null) return
        client.onReader { client.unregister(this) }
    }

    internal fun closeFromClient() {
        listener.store(null)
        client.unregister(this)
    }

    /** Reader thread. */
    internal fun emit(outcome: AppleLibraryFavouriteOutcome) {
        if (listener.load() == null) return
        client.onMain { if (!client.isClosed) listener.load()?.onOutcome(outcome) }
    }
}

// ---- Viewport translation -----------------------------------------------------------------------------------

internal data class SeenViewport(val sequence: Int, val first: String?, val last: String?)

private fun AppleLibraryReaderItem.key(): String = "$kind\u0000$rawId"

/**
 * Carries a range of indexes into the publication the shell has seen ([seen]) over to the latest
 * one the reader has emitted, by item identity — unchanged when they are the same publication or
 * the first anchor is no longer present — and clamps it to that publication's items: a range past
 * the end (a list that shrank) becomes its last item, a reversed one its first index.
 */
internal fun translateViewport(
    first: Int,
    last: Int,
    seen: SeenViewport?,
    emitted: AppleLibraryWindowPublication?,
): Pair<Int, Int> {
    val carried = carryViewport(first, last, seen, emitted)
    val lastIndex = emitted?.items?.lastIndex ?: return carried
    if (lastIndex < 0) return 0 to 0
    val from = carried.first.coerceIn(0, lastIndex)
    return from to carried.second.coerceIn(from, lastIndex)
}

private fun carryViewport(
    first: Int,
    last: Int,
    seen: SeenViewport?,
    emitted: AppleLibraryWindowPublication?,
): Pair<Int, Int> {
    if (seen == null || emitted == null || seen.sequence == emitted.sequence) return first to last
    val from = emitted.indexNearest(seen.first, first) ?: return first to last
    val to = emitted.indexNearest(seen.last, last) ?: (from + (last - first))
    return from to maxOf(from, minOf(to, emitted.items.lastIndex))
}

private fun AppleLibraryWindowPublication.indexNearest(key: String?, near: Int): Int? {
    key ?: return null
    var best = -1
    for (index in items.indices) {
        if (items[index].key() != key) continue
        if (best < 0 || kotlin.math.abs(index - near) < kotlin.math.abs(best - near)) best = index
    }
    return best.takeIf { it >= 0 }
}

/** A transient metadata failure leaves a visible cover eligible for retry. */
public data class AppleArtworkOwnerLookup(val key: String?, val retryable: Boolean = false)

/** [fromAlbum] is false when a song on the album supplied the words. */
public data class AppleAlbumSleeveWords(val title: String, val artist: String?, val artistRawId: String?, val fromAlbum: Boolean)
