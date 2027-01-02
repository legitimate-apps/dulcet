package com.legitimateapps.dulcet.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import com.legitimateapps.dulcet.core.ConnectionNetworkEvents
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Binder
import android.os.IBinder
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import com.google.common.collect.ImmutableList
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.R as MediaR
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionError
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.SessionCommand
import androidx.media3.common.Player
import androidx.media3.common.MediaMetadata
import androidx.media3.common.SimpleBasePlayer
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.CredentialStoreException
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.library.way
import com.legitimateapps.dulcet.shared.R
import com.legitimateapps.dulcet.AccountRemovalJournal
import com.legitimateapps.dulcet.StoredAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One owner for playback across both native shells, activity recreation and backgrounding. */
class PlaybackService : MediaLibraryService() {
    var playback: AndroidPlaybackController? = null
        private set
    private var session: MediaLibrarySession? = null
    private var surfacePlayer: SessionSurfacePlayer? = null
    private var libraryCallback: SystemMediaLibrary? = null
    var unavailableReason: String = "Connect an account before playing."
        private set
    inner class LocalBinder : Binder() { val service: PlaybackService get() = this@PlaybackService }

    /** Main-thread work that lives as long as the service: following the streaming-quality setting. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The default network's cost as last reported; null until the OS has reported one. */
    private var networkCost: NetworkCostClass? = null
    private var networkAvailable = true

    /**
     * Follows the default network's cost into the controller (spec §12.5). Only capabilities are
     * read: a default network's arrival always reports them, and a change of metering does too.
     */
    private var activeNetwork: Network? = null
    private var routeCapabilities: Pair<Network, List<Boolean>>? = null
    private var routeLink: Pair<Network, List<Any?>>? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ConnectionNetworkEvents.topologyChanged()
            val wasAvailable = networkAvailable
            val switched = activeNetwork != null && activeNetwork != network
            activeNetwork = network
            networkAvailable = true
            playback?.setNetworkAvailable(true)
            if (wasAvailable) playback?.notifyNetworkTopologyChanged(networkSwitched = switched)
            libraryCallback?.notifyNetworkChanged(available = true, changed = !wasAvailable)
        }
        override fun onLost(network: Network) {
            val current = getSystemService(ConnectivityManager::class.java)?.activeNetwork
            val next = current != null
            val changed = next != networkAvailable
            val switched = next && activeNetwork == network && current != network
            if (activeNetwork == network) activeNetwork = current
            networkAvailable = next
            playback?.setNetworkAvailable(networkAvailable)
            if (switched) {
                ConnectionNetworkEvents.topologyChanged()
                playback?.notifyNetworkTopologyChanged(networkSwitched = true)
            }
            if (changed) libraryCallback?.notifyNetworkChanged(available = next, changed = true)
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val next = network to capabilities.way()
            if (routeCapabilities != next) {
                routeCapabilities = next
                ConnectionNetworkEvents.topologyChanged()
            }
            val switched = activeNetwork != null && activeNetwork != network
            activeNetwork = network
            // A better signal alone is reason enough to try again what waits.
            playback?.notifyNetworkTopologyChanged(networkSwitched = switched)
            val cost = capabilities.costClass()
            networkCost = cost
            playback?.setNetworkCostClass(cost)
        }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val next = network to linkProperties.way()
            if (routeLink != next) {
                routeLink = next
                ConnectionNetworkEvents.topologyChanged()
                val switched = activeNetwork != null && activeNetwork != network
                activeNetwork = network
                playback?.notifyNetworkTopologyChanged(networkSwitched = switched)
            }
        }
    }
    private var networkCallbackRegistered = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        running = this
        // On Android 12 Media3 can refuse a controller's Play before it reaches the player.
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() { reportForegroundFailure() }
        })
        // The start obligation survives cancellation of the tap that requested it.
        requested?.let { generation -> promote(pending?.takeIf { it.generation == generation }, generation) }
        val provider = DefaultMediaNotificationProvider(this)
        setMediaNotificationProvider(object : MediaNotification.Provider by provider {
            override fun createNotification(
                mediaSession: MediaSession,
                mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                callback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                return provider.createNotification(mediaSession, mediaButtonPreferences, actionFactory) {
                    // Artwork can arrive after a new tap, bypassing onUpdateNotificationAsync.
                    if (session === mediaSession && notice === Media3) {
                        mediaNotification = it.notification
                        callback.onNotificationChanged(it)
                    }
                }.also { mediaNotification = it.notification }
            }
        })
    }

    private fun observePlayback() {
        val settings = StreamingQualitySettings.get(this)
        val soundCheck = SoundCheckSettings.get(this)
        serviceScope.launch { settings.preference.collect { playback?.setStreamingQuality(it) } }
        serviceScope.launch { soundCheck.enabled.collect { playback?.setSoundCheck(it) } }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        // Read now, not only when the callback first reports: the callback is posted to the main
        // looper, so without this the first song resolves before any network is classified.
        activeNetwork = connectivity?.activeNetwork
        networkAvailable = activeNetwork != null
        networkCost = runCatching {
            connectivity?.let { it.getNetworkCapabilities(it.activeNetwork)?.costClass() }
        }.getOrNull()
        networkCallbackRegistered = runCatching {
            connectivity?.registerDefaultNetworkCallback(networkCallback, Handler(Looper.getMainLooper()))
        }.getOrNull() != null
    }

    /** The account [playback] was built for; its credentials are the controller's for its life. */
    private var playbackAccountId: String? = null
    private var playbackRecord: String? = null
    private val observers by lazy { observePlayback() }
    private var playbackEndpointAccount: PlaybackEndpointAccount? = null
    private var stateJob: Job? = null
    private var widgetMetadataListener: Player.Listener? = null
    private var favouriteWatch: AndroidLibraryFavouriteWatch? = null
    private var watchedTrackRawId: String? = null
    private var currentFavourite: Boolean? = null
    private var lastArtworkTrackId: String? = null
    private var lastWidgetDisplay: WidgetDisplay? = null
    private var lastButtonState: ButtonState? = null
    private data class WidgetDisplay(val title: String, val subtitle: String, val playing: Boolean, val hasSession: Boolean, val needsReconnect: Boolean)
    private data class ButtonState(val hasSession: Boolean, val canFavourite: Boolean, val favourite: Boolean, val canShuffleRepeat: Boolean, val shuffle: Boolean, val repeatMode: AndroidRepeatMode)

    private var loading: Deferred<AndroidPlaybackController?>? = null
    private var retiringLoad: Job? = null
    private var accountReady: CompletableDeferred<Unit>? = null
    private var libraryAccount: Pair<StoredAccount, String?>? = null

    private fun savedAccount(): StoredAccount? =
        libraryAccount?.let { (account, record) -> account.takeIf { matches(it.id, record) } }

    private suspend fun awaitAccount() {
        if (savedAccount() != null || releaseBindings.get() != 0) return
        val load = preparePlayback()
        accountReady?.await()
        if (savedAccount() == null && load.isActive) load.await()
    }

    private fun matches(id: String, record: String?): Boolean =
        releaseBindings.get() == 0 && !AndroidAccountData.removalInProgress(id) &&
            AndroidAccountCredentialStore(this).activeAccountId() == id &&
            AndroidAccountCredentialStore.recordVersion(this, id) == record

    private fun installed(): AndroidPlaybackController? = playback?.takeIf {
        !it.isClosed && matches(it.providerInstanceId, playbackRecord)
    }

    fun preparePlayback(): Deferred<AndroidPlaybackController?> {
        ensureSessionAdded()
        if (releaseBindings.get() != 0) return CompletableDeferred<AndroidPlaybackController?>(value = null)
        loading?.takeIf { it.isActive }?.let { return it }
        if (playbackRecord != null) installed()?.let { return CompletableDeferred(it) }
        val ready = CompletableDeferred<Unit>()
        accountReady = ready
        return serviceScope.async {
            try { restorePlayback(ready) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                retirePlayback()
                null
            }
        }.also {
            loading = it
            it.invokeOnCompletion { ready.complete(Unit) }
        }
    }

    private suspend fun restorePlayback(ready: CompletableDeferred<Unit>): AndroidPlaybackController? {
        var snapshot = readPlaybackAccount()
        while (snapshot != null) {
            val (account, record) = snapshot
            val player = restorePlayback(snapshot, ready)
            // A sign-in can replace this record while the queue opens. Never carry a play to another account.
            if (player != null || releaseBindings.get() != 0 ||
                AndroidAccountCredentialStore.recordVersion(this, account.id) == record) return player
            snapshot = readPlaybackAccount()?.takeIf { it.first.id == account.id }
        }
        if (playback != null) retirePlayback()
        return null
    }

    private suspend fun readPlaybackAccount(): Pair<StoredAccount, String?>? = try {
        withContext(AndroidPlaybackStorage.accountDispatcher) {
            val store = AndroidAccountCredentialStore(this@PlaybackService)
            val id = store.activeAccountId() ?: return@withContext null
            if (AndroidAccountData.removalInProgress(id) || id in AccountRemovalJournal(this@PlaybackService).pending())
                return@withContext null
            val record = AndroidAccountCredentialStore.recordVersion(this@PlaybackService, id)
            val account = store.load()?.takeIf { it.id == id } ?: return@withContext null
            account to record
        }
    } catch (_: CredentialStoreException) {
        unavailableReason = "Saved credentials are unavailable. Reconnect your account."
        null
    }

    private suspend fun restorePlayback(
        snapshot: Pair<StoredAccount, String?>,
        ready: CompletableDeferred<Unit>,
    ): AndroidPlaybackController? {
        val (account, record) = snapshot
        if (!matches(account.id, record)) return null
        if (!MediaBindingIdentity.isValidBinding(account.id, account.serverUrl, account.username)) {
            if (playback != null) retirePlayback()
            unavailableReason = "Saved server details are invalid. Reconnect your account."
            return null
        }
        val endpoint = PlaybackEndpointAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp)
        playback?.let { existing ->
            if (existing.refreshSavedAccount(endpoint) { matches(account.id, record) }) {
                withContext(Dispatchers.IO) {
                    AndroidDownloads.existingController(account.id)?.refreshAccount(endpoint)
                }
                if (!matches(account.id, record) || existing.isClosed) return null
                rememberAccount(account, record, endpoint)
                return existing
            }
            if (!matches(account.id, record)) return null
            retirePlayback(replacementId = account.id)
        }
        libraryAccount = snapshot
        ready.complete(Unit)
        // Keep ownership here until the dispatcher has handed the open store back to main.
        var prepared: AndroidPlaybackStorage? = null
        try {
            withContext(AndroidPlaybackStorage.dispatcher) {
                StreamingQualitySettings.get(applicationContext)
                SoundCheckSettings.get(applicationContext)
                getSharedPreferences("dulcet.widget", Context.MODE_PRIVATE).all
                val opened = AndroidPlaybackStorage.read(applicationContext, endpoint)
                if (!isActive || releaseBindings.get() != 0) {
                    opened.close()
                    return@withContext
                }
                prepared = opened
            }
            if (prepared == null || !matches(account.id, record)) return null
            rememberAccount(account, record, endpoint)
            return installPlayback(account, endpoint, checkNotNull(prepared)).also { prepared = null }
        } finally {
            prepared?.close()
        }
    }

    private fun rememberAccount(account: StoredAccount, record: String?, endpoint: PlaybackEndpointAccount) {
        SystemArtworkProvider.registerAccount(endpoint)
        libraryAccount = account to record
        playbackAccountId = account.id
        playbackRecord = record
        playbackEndpointAccount = endpoint
    }

    @OptIn(UnstableApi::class)
    private fun installPlayback(account: StoredAccount, endpoint: PlaybackEndpointAccount, storage: AndroidPlaybackStorage): AndroidPlaybackController {
        observers
        val service = applicationContext
        // A downloaded song plays from its file (spec §14.5), and only this account's downloads.
        val controller = AndroidPlaybackController(this, endpoint,
            object : AndroidLocalPlaybackSource {
                // Called from the player's main-thread callbacks: opening the controller reads the
                // Keystore-backed account record and the database, so none of it runs on main.
                @Volatile private var protectedItems = emptySet<String>()
                @Volatile private var heldDownloads: com.legitimateapps.dulcet.core.AndroidDownloadController? = null
                private fun downloads() = heldDownloads?.takeUnless { it.isClosed }
                    ?.takeIf { it.matchesAccount(endpoint) }
                    ?: AndroidDownloads.controller(service, account.id)?.takeIf { it.matchesAccount(endpoint) }?.also { heldDownloads = it; it.setProtectedRawIds(protectedItems) }
                override suspend fun localPlan(rawId: String) = withContext(Dispatchers.IO) { downloads()?.localPlan(rawId) }
                override suspend fun acquireLocalPlan(rawId: String) = withContext(Dispatchers.IO) { downloads()?.acquireLocalPlan(rawId) }
                override suspend fun acquireLocalPlan(
                    rawId: String,
                    requestedQuality: com.legitimateapps.dulcet.core.StreamingQuality,
                    allowLowerQualityFallback: Boolean,
                ) = withContext(Dispatchers.IO) {
                    downloads()?.acquireLocalPlan(rawId, requestedQuality, allowLowerQualityFallback)
                }
                // A downloaded song's title, artist and album, kept with its download (§16.13).
                override suspend fun localTrack(rawId: String) = withContext(Dispatchers.IO) { downloads()?.localTrack(rawId) }
                override suspend fun localTracks(rawIds: Set<String>) = withContext(Dispatchers.IO) {
                    downloads()?.localTracks(rawIds).orEmpty()
                }
                override fun setProtectedRawIds(rawIds: Set<String>) { protectedItems = rawIds.toSet(); heldDownloads?.setProtectedRawIds(rawIds) }
                override fun isLocallyPlayable(rawId: String) =
                    (heldDownloads?.takeUnless { it.isClosed } ?: AndroidDownloads.existingController(account.id))
                        ?.takeIf { it.matchesAccount(endpoint) }?.isLocallyPlayable(rawId) == true
                override fun beginStreamCacheWrite(plan: com.legitimateapps.dulcet.core.RemotePlaybackWirePlan,
                    status: Int, contentType: String?, exactLength: Long?, position: Long) =
                    downloads()?.beginStreamCacheWrite(plan, status, contentType, exactLength, position)
            },
            // Restored playback waits for the foreground host to begin automatic reconnect:
            // the queue restores paused, downloads play, and plays wait in the outbox till then.
            SavedAccountConnection.contact(account.id), storage)
        // The quality for the next item: the person's choice for the network last reported.
        controller.setStreamingQuality(StreamingQualitySettings.get(this).preference.value)
        controller.setSoundCheck(SoundCheckSettings.get(this).enabled.value)
        controller.setNetworkAvailable(networkAvailable)
        networkCost?.let(controller::setNetworkCostClass)
        playback = controller
        if (failedAccount == account.id) {
            failedAccount = null
            controller.playbackStartFailed()
        }
        lastArtworkTrackId = null; lastWidgetDisplay = null; lastButtonState = null
        val surface = SessionSurfacePlayer(applicationContext, controller) { entry ->
            if (entry != null || (pending == null && libraryCallback?.playSelection() != true && !controller.state.value.playWhenReady))
                resumeQueue(controller, entry)
        }.also { surfacePlayer = it }
        widgetMetadataListener = object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val bytes = mediaMetadata.artworkData
                if (bytes != null || playback?.state?.value?.artworkKey.isNullOrBlank()) PlaybackWidgetState.artwork(this@PlaybackService, bytes)
            }
        }.also { controller.sessionPlayer.addListener(it) }
        controller.sessionPlayer.mediaMetadata.artworkData?.let { PlaybackWidgetState.artwork(this, it) }
        pending?.takeIf { (notice as? Opening)?.generation == it.generation && it.bind(controller) }?.let {
            surface.show(it)
        }
        val existingSession = session
        if (existingSession != null) {
            existingSession.setPlayer(surface)
            sessionActivity()?.let(existingSession::setSessionActivity)
            existingSession.notifyChildrenChanged(SystemMediaLibrary.ROOT, Int.MAX_VALUE, null)
        } else {
            session = createSession(surface)
        }
        // Rebuild the opening notification with the newly installed session token.
        pending?.takeIf { (notice as? Opening)?.generation == it.generation && it.accountId == account.id }
            ?.let { promote(it, it.generation) }
        stateJob?.cancel()
        stateJob = serviceScope.launch { controller.state.collect(::onControllerState) }
        return controller
    }

    @OptIn(UnstableApi::class)
    private fun createSession(player: Player): MediaLibrarySession {
        val callback = SystemMediaLibrary(this, serviceScope, ::installed, { networkAvailable }, ::toggleCurrentFavourite,
            { installed() ?: preparePlayback().await() }, ::savedAccount, ::awaitAccount)
            .also { libraryCallback = it }
        val builder = MediaLibrarySession.Builder(this, player, callback)
            .setLibraryErrorReplicationMode(MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_NON_FATAL)
        sessionActivity()?.let(builder::setSessionActivity)
        return builder.build().also { callback.attach(it); addSession(it) }
    }

    private fun sessionActivity(): PendingIntent? {
        val show = PlaybackIntents.showNowPlaying(this)
        return if (packageManager.resolveActivity(show, 0) != null) {
            PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else null
    }

    @OptIn(UnstableApi::class)
    private fun onControllerState(state: AndroidPlaybackState) {
        if (state.playWhenReady && notice !is Opening) ensureSessionAdded()
        if (notice === Removed && state.playWhenReady) notice = Media3
        if ((notice as? Opening)?.handover != null && !state.playWhenReady) removeStart()
        surfacePlayer?.sync(state)
        val entry = (state.currentIndex ?: state.queue.lastIndex.takeIf { it >= 0 })?.let(state.queue::getOrNull)
        val track = entry?.track
        entry?.queueEntryId?.let { id ->
            if (lastArtworkTrackId != null && lastArtworkTrackId != id && playback?.sessionPlayer?.mediaMetadata?.artworkData == null) {
                PlaybackWidgetState.artwork(this, null)
            }
            lastArtworkTrackId = id
        }
        val hasDisplay = state.hasSession || track != null
        val title = state.title.ifBlank { track?.title.orEmpty() }
        val subtitle = state.artist ?: state.album ?: track?.artist ?: track?.album ?: ""
        if (!hasDisplay || title.isNotBlank()) {
            val widget = WidgetDisplay(title, subtitle, state.playWhenReady, hasDisplay, state.needsReconnect)
            if (widget != lastWidgetDisplay) {
                lastWidgetDisplay = widget
                PlaybackWidgetState.publish(this, widget.title, widget.subtitle, widget.playing, widget.hasSession, widget.needsReconnect)
            }
        }
        val favTrackId = if (state.hasSession) track?.takeIf { it.service == null }?.rawId else null
        if (favTrackId != watchedTrackRawId) {
            favouriteWatch?.close(); favouriteWatch = null; watchedTrackRawId = favTrackId; currentFavourite = null
            if (favTrackId != null) {
                activeReader()?.let { r ->
                    favouriteWatch = r.watchFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, favTrackId)) { fav ->
                        currentFavourite = fav; playback?.state?.value?.let(::updateSessionButtons)
                    }
                }
            }
        }
        updateSessionButtons(state)
    }

    @OptIn(UnstableApi::class)
    private fun updateSessionButtons(state: AndroidPlaybackState) {
        val currentSession = session ?: return
        val track = if (state.hasSession) state.currentIndex?.let(state.queue::getOrNull)?.track else null
        val next = ButtonState(state.hasSession, track != null && track.service == null, currentFavourite == true,
            state.hasSession && state.station == null, state.shuffle, state.repeatMode)
        if (next == lastButtonState) return
        lastButtonState = next
        fun btn(icon: Int, label: Int, action: String) = CommandButton.Builder(icon)
            .setDisplayName(getString(label)).setSessionCommand(SessionCommand(action, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW).build()
        val buttons = buildList {
            if (next.canFavourite) add(btn(
                if (next.favourite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
                if (next.favourite) R.string.library_favourite_remove else R.string.library_favourite_add, ACTION_TOGGLE_FAVOURITE))
            if (next.canShuffleRepeat) {
                add(btn(if (next.shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF,
                    if (next.shuffle) R.string.car_shuffle_on else R.string.car_shuffle_off, ACTION_TOGGLE_SHUFFLE))
                val (icon, label) = when (next.repeatMode) {
                    AndroidRepeatMode.Off -> CommandButton.ICON_REPEAT_OFF to R.string.car_repeat_off
                    AndroidRepeatMode.All -> CommandButton.ICON_REPEAT_ALL to R.string.car_repeat_all
                    AndroidRepeatMode.One -> CommandButton.ICON_REPEAT_ONE to R.string.car_repeat_one
                }
                add(btn(icon, label, ACTION_CYCLE_REPEAT))
            }
        }
        currentSession.setMediaButtonPreferences(buttons)
    }

    private fun activeReader(): AndroidLibraryReader? = playbackEndpointAccount?.let { ep ->
        AndroidLibraryReader.forAccount(this, AndroidLibraryReaderAccount(ep.providerInstanceId, ep.normalizedBaseUrl, ep.username, ep.password, ep.allowLocalHttp), false)
    }

    private fun toggleCurrentFavourite(recorded: (Boolean) -> Unit) {
        val state = installed()?.state?.value ?: return recorded(false)
        val track = if (state.hasSession) state.currentIndex?.let(state.queue::getOrNull)?.track else null
        if (track == null || track.service != null) return recorded(false)
        activeReader()?.toggleTrackFavourite(track.rawId, recorded) ?: recorded(false)
    }

    private fun ensureSessionAdded() {
        session?.let { if (!isSessionAdded(it)) addSession(it) }
    }

    private fun teardownPlayback(stopController: Boolean) {
        favouriteWatch?.close(); favouriteWatch = null; watchedTrackRawId = null; currentFavourite = null
        widgetMetadataListener?.let { playback?.sessionPlayer?.removeListener(it) }; widgetMetadataListener = null
        stateJob?.cancel(); stateJob = null
        libraryCallback?.close(); libraryCallback = null
        lastArtworkTrackId = null; lastWidgetDisplay = null; lastButtonState = null
        if (stopController) playback?.stop()
        session?.let {
            if (isSessionAdded(it)) removeSession(it)
            it.release()
        }
        playback?.close()
        libraryAccount = null
        session = null; surfacePlayer = null; playback = null; playbackAccountId = null; playbackRecord = null; playbackEndpointAccount = null
    }

    /** Ends playback for sign-out (spec §14.7) and always clears the widget, even without a live controller. */
    fun releasePlayback() {
        buttonSequence++
        loading?.let {
            retiringLoad = it
            it.cancel()
        }
        loading = null
        retirePlayback()
    }

    internal suspend fun awaitReleased() {
        val load = retiringLoad ?: return
        load.join()
        if (retiringLoad === load) retiringLoad = null
    }

    private fun retirePlayback(replacementId: String? = null) {
        // The tap can already belong to the incoming account. Stop also cancels that choice.
        val keepStart = replacementId != null && pending?.let {
            it.job.isActive && it.accountId == replacementId && it.generation == AndroidPlaybackController.playbackChoice
        } == true
        if (!keepStart) {
            pending?.job?.cancel()
            removeStart()
        }
        SystemArtworkProvider.clearAccount(playbackAccountId)
        PlaybackWidgetState.clear(this)
        teardownPlayback(stopController = !keepStart)
    }

    private var delivered: PlaybackStart? = null
    private var promoted: Long? = null
    private var mediaNotification: android.app.Notification? = null
    private sealed interface Notice
    private object Media3 : Notice
    private object Removed : Notice
    private class Opening(val generation: Long, val title: String?) : Notice {
        var handover: Job? = null
    }
    private var notice: Notice = Media3
        set(value) {
            (field as? Opening)?.handover?.cancel()
            field = value
        }
    private var startId = 0

    @OptIn(UnstableApi::class)
    private fun notification(opening: Opening): android.app.Notification {
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(channel,
            getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID), NotificationManager.IMPORTANCE_LOW))
        val builder = NotificationCompat.Builder(this, channel)
            .setSmallIcon(MediaR.drawable.media3_notification_small_icon)
            .setContentTitle(opening.title.orEmpty().ifBlank { getString(com.legitimateapps.dulcet.core.R.string.playback_untitled) })
            .setOnlyAlertOnce(true).setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (opening.title != null) {
            val intent = Intent(this, PlaybackService::class.java).setAction(PAUSE_SELECTION)
                .putExtra(GENERATION, opening.generation)
            val pause = PendingIntent.getService(this, opening.generation.toInt(), intent, PendingIntent.FLAG_IMMUTABLE)
            builder.setContentIntent(sessionActivity()).setDeleteIntent(pause)
                .addAction(android.R.drawable.ic_media_pause, getString(MediaR.string.media3_controls_pause_description), pause)
            session?.let { builder.setStyle(MediaStyleNotificationHelper.MediaStyle(it).setShowActionsInCompactView(0)) }
        }
        return builder.build()
    }

    @OptIn(UnstableApi::class)
    private fun reportForegroundFailure() {
        session?.sendError(SessionError(SessionError.ERROR_IO, getString(R.string.now_playing_failed)))
    }

    @OptIn(UnstableApi::class)
    private fun promote(start: PlaybackStart?, generation: Long) {
        try {
            val opening = Opening(generation, start?.title)
            startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification(opening))
            // A bound controller may disconnect as soon as we answer. Promotion alone
            // doesn't keep the service started. We're already foreground, so a normal start suffices.
            if (start != null && !start.fromApp) {
                checkNotNull(startService(Intent(this, PlaybackService::class.java).setAction(KEEP_PLAYING)))
            }
            promoted = generation
            notice = opening
        } catch (_: RuntimeException) {
            // Only the instance receiving Android's command can finally refuse this start.
            if (start != null && requested != generation) {
                failed(start, playback)
                if (!start.fromApp) reportForegroundFailure()
                else if (promoted != generation) promote(null, generation)
                removeStart()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun deliver(start: PlaybackStart) {
        promote(start, start.generation)
        if (pending !== start || !start.job.isActive || (notice as? Opening)?.generation != start.generation) return
        serviceScope.launch { completeDelivery(start) }
    }

    private suspend fun completeDelivery(start: PlaybackStart) {
        val player = preparePlayback().await()
        if (player == null || player.providerInstanceId != start.accountId || pending !== start || !start.job.isActive) {
            start.job.cancel()
            return
        }
        surfacePlayer?.show(start)
        if (start.job.isActive) {
            delivered = start
            start.controller.complete(player)
        }
    }

    @OptIn(UnstableApi::class)
    private fun removeStart() {
        // Restoring a paused, prepared queue can provoke more updates, even minutes later.
        notice = Removed
        mediaNotification = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
        if (startId != 0) stopSelfResult(startId)
        startId = 0
    }

    @OptIn(UnstableApi::class)
    private fun handOver(opening: Opening) {
        opening.handover = serviceScope.launch {
            delay(5_000L)
            if (notice === opening) {
                ensureSessionAdded()
                triggerNotificationUpdate()
            }
        }
        triggerNotificationUpdate()
    }

    @OptIn(UnstableApi::class)
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> {
        // Android 12 and 12L can defer Play until this foreground check returns,
        // outside the controller interaction. Give it to the selection now and decline the late one.
        val update = updateNotification(session, startInForegroundRequired)
        return if (android.os.Build.VERSION.SDK_INT in 31..32 && startInForegroundRequired &&
            libraryCallback?.run { selectingMusic() && playSelection() } == true)
            Futures.immediateCancelledFuture() else update
    }

    @OptIn(UnstableApi::class)
    private fun updateNotification(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> {
        if (session !== this.session || notice === Removed) return Futures.immediateFuture(null)
        val opening = notice as? Opening ?: return super.onUpdateNotificationAsync(session, startInForegroundRequired)
        if (opening.handover == null || !startInForegroundRequired || playback?.state?.value?.playWhenReady != true)
            return Futures.immediateFuture(null)
        // A completed update may mean removal instead of a post if the controller disconnected.
        mediaNotification = null
        val update = super.onUpdateNotificationAsync(session, true)
        update.addListener({
            if (notice === opening && this.session === session) {
                if (runCatching { update.get() }.isSuccess && mediaNotification != null) notice = Media3
                else if (mediaNotification == null) answerStart()
            }
        }, { task -> serviceScope.launch { task.run() } })
        return update
    }

    private fun openConnectionForSystemPlay() {
        val controller = playback ?: return
        ensureSessionAdded()
        libraryCallback?.openConnectionForPlayback(controller)
    }

    @OptIn(UnstableApi::class)
    private fun resumeQueue(bound: AndroidPlaybackController? = null, entry: AndroidQueueEntry? = null, accountId: String? = null) {
        serviceScope.launch {
            val available = installed()
            val start = PlaybackStart(this@PlaybackService, accountId ?: (bound ?: available)?.providerInstanceId.orEmpty(),
                entry?.track?.title ?: available?.state?.value?.resumeTitle(this@PlaybackService).orEmpty(), coroutineContext.job)
            try {
                takeOver(start)
                if (!start.job.isActive) return@launch
                val controller = available ?: preparePlayback().await() ?: return@launch
                if (!start.bind(controller) || bound != null && controller !== bound) return@launch
                if (bound == null && (!controller.canStartFromMediaButton() ||
                    controller.providerInstanceId in SavedAccountConnection.waitingForReconnect.value &&
                    !controller.state.value.playingDownload)) return@launch
                controller.openQueue {
                    openConnectionForSystemPlay()
                    if (entry == null) AndroidPlaybackController::play else { player -> player.jumpTo(entry.queueEntryId) }
                }
            } finally {
                AndroidPlaybackController.finishChoice(start.job)
                finish(start)
            }
        }
    }

    // A foreground start can arrive after Pause, or after another tap replaced its notification.
    @OptIn(UnstableApi::class)
    private fun answerStart(): Boolean = try {
        val current = when (val owner = notice) {
            is Opening -> notification(owner)
            Media3 -> mediaNotification
            Removed -> null
        }
        startForeground(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            current ?: notification(Opening(MEDIA_BUTTON, null)))
        true
    } catch (_: RuntimeException) { false }

    @OptIn(UnstableApi::class)
    private fun restorePaused() {
        if (pending != null || playback?.state?.value?.playWhenReady == true) return
        if (notice === Removed || session == null) {
            removeStart()
            return
        }
        notice = Media3
        stopForeground(if (mediaNotification == null) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        triggerNotificationUpdate()
        if (startId != 0) stopSelfResult(startId)
    }

    @OptIn(UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        this.startId = startId
        if (intent == null) return super.onStartCommand(intent, flags, startId)
        val generation = intent.getLongExtra(GENERATION, -1L)
        val start = pending
        when (intent.action) {
            KEEP_PLAYING -> {
                // The lookup can finish or be cancelled before Android delivers the start.
                if (start == null && playback?.state?.value?.playWhenReady != true) stopSelfResult(startId)
            }
            PAUSE_SELECTION -> {
                // Next and Previous change the choice without replacing the opening notification.
                if (generation == (notice as? Opening)?.generation ||
                    (notice === Media3 && generation == promoted && generation == AndroidPlaybackController.playbackChoice)) {
                    playback?.pause() ?: start?.job?.cancel()
                }
                if (pending == null && playback?.state?.value?.playWhenReady != true) stopSelfResult(startId)
            }
            START_SELECTION -> {
                if (requested == generation) requested = null
                if (start != null && generation == start.generation && !start.controller.isCompleted) deliver(start)
                else {
                    answerStart()
                    if (start == null && playback?.state?.value?.playWhenReady != true) removeStart()
                }
            }
            Intent.ACTION_MEDIA_BUTTON -> {
                @Suppress("DEPRECATION")
                val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                val key = event?.takeIf { it.action == KeyEvent.ACTION_DOWN && it.repeatCount == 0 }?.keyCode
                val toggle = key == KeyEvent.KEYCODE_HEADSETHOOK || key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                // Notification navigation uses getService. Hardware events can start us in the foreground.
                val foreground = intent.data == null || toggle || key == KeyEvent.KEYCODE_MEDIA_PLAY
                val answered = !foreground || answerStart()
                val accountId = intent.getStringExtra(BUTTON_ACCOUNT)
                if (accountId != null && (intent.getLongExtra(BUTTON_SEQUENCE, -1) != buttonSequence ||
                        generation != AndroidPlaybackController.playbackChoice || releaseBindings.get() != 0 ||
                        AndroidAccountCredentialStore(this).activeAccountId() != accountId)) {
                    restorePaused()
                    return START_NOT_STICKY
                }
                val playing = pending != null || playback?.state?.value?.playWhenReady == true
                when {
                    key == KeyEvent.KEYCODE_MEDIA_PAUSE || toggle && playing -> pauseSelection()
                    toggle || key == KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        if (answered && !playing) playWhenLoaded(accountId)
                        else if (!playing) restorePaused()
                    }
                    else -> {
                        if (foreground) restorePaused()
                        return super.onStartCommand(intent, flags, startId)
                    }
                }
            }
            // Media3 pairs its own actionless start with startForeground synchronously.
            else -> return super.onStartCommand(intent, flags, startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == LOCAL_BIND) {
            if (releaseBindings.get() == 0) preparePlayback()
            LocalBinder()
        } else super.onBind(intent)

    @OptIn(UnstableApi::class)
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        preparePlayback()
        return session ?: createSession(RestoringPlayer()).also { session = it }
    }

    // Give Media3 a current item during restore. Otherwise it queues Pause behind its
    // resumption future and can issue a deferred Play after the person has paused.
    @OptIn(UnstableApi::class)
    private inner class RestoringPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        fun refresh() = invalidateState()

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAll(Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS).build())
            .setPlaylist(ImmutableList.of(MediaItemData.Builder(MEDIA_BUTTON).build()))
            .setPlayWhenReady(pending != null, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (!playWhenReady) pauseSelection()
            else playWhenLoaded()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetMediaItems(items: MutableList<androidx.media3.common.MediaItem>, startIndex: Int, startPositionMs: Long) =
            Futures.immediateVoidFuture()
    }

    @OptIn(UnstableApi::class)
    private fun showChoice(start: PlaybackStart?) {
        (session?.player as? RestoringPlayer)?.refresh()
        surfacePlayer?.show(start)
    }

    private fun pauseSelection() {
        playback?.pause() ?: AndroidPlaybackController.choosePlayback()
        restorePaused()
    }

    private fun playWhenLoaded(accountId: String? = null) {
        if (pending == null && libraryCallback?.playSelection() != true && playback?.state?.value?.playWhenReady != true) resumeQueue(accountId = accountId)
    }

    override fun onTrimMemory(level: Int) {
        AndroidPlaybackStorage.flushPending()
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        delivered?.job?.cancel()
        delivered = null
        if (running === this) {
            if (notice is Opening) removeStart()
            running = null
            PlaybackWidgetState.markStopped(this)
        }
        notice = Removed
        retiringLoad = null
        serviceScope.cancel()
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
        }
        teardownPlayback(stopController = false)
        super.onDestroy()
    }

    companion object {
        private const val BUTTON_ACCOUNT = "playback.button.account"
        private const val BUTTON_SEQUENCE = "playback.button.sequence"
        private var buttonSequence = 0L

        public fun markButton(intent: Intent, accountId: String) {
            intent.putExtra(BUTTON_ACCOUNT, accountId)
                .putExtra(BUTTON_SEQUENCE, ++buttonSequence)
                .putExtra(GENERATION, AndroidPlaybackController.playbackChoice)
        }

        private const val MEDIA_BUTTON = -2L
        private const val KEEP_PLAYING = "com.legitimateapps.dulcet.playback.KEEP_PLAYING"
        private const val START_SELECTION = "com.legitimateapps.dulcet.playback.START_SELECTION"
        private const val PAUSE_SELECTION = "com.legitimateapps.dulcet.playback.PAUSE_SELECTION"
        private const val GENERATION = "generation"
        private var running: PlaybackService? = null
        private var requested: Long? = null
        private var pending by mutableStateOf<PlaybackStart?>(null)
        private var failedAccount: String? = null
        public fun opening(accountId: String): Boolean = openingTitle(accountId) != null

        public fun openingTitle(accountId: String): String? = pending?.takeIf { it.accountId == accountId }?.title

        public fun pauseOpening(accountId: String) {
            if (pending?.accountId == accountId) interruptPlayback(accountId, stop = false)
        }

        /** A remote can reach the foreground activity before either its account or its player arrives. */
        public fun interruptPlayback(accountId: String?, stop: Boolean): Boolean {
            val start = pending ?: running?.delivered
            val owner = start?.accountId ?: running?.installed()?.providerInstanceId ?: return false
            if (accountId != null && accountId != owner) return false
            val player = running?.playback?.takeIf { !it.isClosed && it.providerInstanceId == owner }
            if (player == null) start?.job?.cancel() else if (stop) player.stop() else player.pause()
            return true
        }

        internal fun takeOver(start: PlaybackStart) {
            val service = running ?: return
            if (service.notice !is Opening && service.playback?.state?.value?.playWhenReady == true) return
            pending = start
            service.promote(start, start.generation)
            if (start.job.isActive) service.showChoice(start)
        }

        internal fun request(start: PlaybackStart, bound: AndroidPlaybackController?) {
            val context = start.context ?: return
            val service = running
            val player = service?.playback?.takeUnless { it.isClosed } ?: bound?.takeUnless { it.isClosed }
            failedAccount = null
            if (player?.state?.value?.playWhenReady == true && player.providerInstanceId == start.accountId) {
                if (service != null && service.installed() !== player) {
                    service.serviceScope.launch {
                        if (service.preparePlayback().await() === player && start.job.isActive) {
                            takeOver(start)
                            service.delivered = start
                            start.controller.complete(player)
                        } else start.job.cancel()
                    }.invokeOnCompletion { if (it != null) start.job.cancel() }
                    return
                }
                takeOver(start)
                if (!start.job.isActive) return
                service?.delivered = start
                start.controller.complete(player)
                return
            }
            pending = start
            val intent = Intent(context, PlaybackService::class.java).setAction(START_SELECTION)
                .putExtra(GENERATION, start.generation)
            val accepted = try { context.startForegroundService(intent) != null }
                catch (_: IllegalStateException) { false }
                catch (_: SecurityException) { false }
            if (!accepted) failed(start, player)
            else {
                requested = start.generation
                // The service about to be unbound can still be running. Only the start
                // command identifies the instance that will outlive the activity.
                service?.promote(start, start.generation)
                if (service != null && (service.notice as? Opening)?.generation == start.generation &&
                    service.playbackAccountId == start.accountId) service.showChoice(start)
            }
        }

        // A local bind can arrive between onCreate and onStartCommand. Only deliver()
        // may release a start waiting for this service's foreground notification.
        internal fun canBind(start: PlaybackStart, player: AndroidPlaybackController): Boolean =
            (running == null || pending !== start) && current(start, player)

        internal fun current(start: PlaybackStart, player: AndroidPlaybackController): Boolean {
            if (!start.job.isActive || start.generation != AndroidPlaybackController.playbackChoice) return false
            if (start.accountId.isNotEmpty() && player.providerInstanceId != start.accountId) return false
            val service = running ?: return true
            return service.playback === player &&
                service.installed() === player
        }

        internal fun failed(start: PlaybackStart, bound: AndroidPlaybackController?) {
            if (start.generation != AndroidPlaybackController.playbackChoice) return
            val player = running?.playback ?: bound
            if (player != null && player.providerInstanceId == start.accountId) player.playbackStartFailed()
            else failedAccount = start.accountId
            start.job.cancel()
            start.context?.let { android.widget.Toast.makeText(it, R.string.now_playing_failed, android.widget.Toast.LENGTH_LONG).show() }
        }

        @OptIn(UnstableApi::class)
        internal fun finish(start: PlaybackStart) {
            val service = running
            if (service != null && service.delivered === start) service.delivered = null
            if (pending !== start) return
            pending = null
            if (service == null) return
            val opening = service.notice as? Opening
            if (opening != null && opening.generation != start.generation) return
            val accepted = service.playback?.state?.value?.playWhenReady == true
            if (opening != null && !accepted) service.removeStart()
            service.showChoice(null)
            if (opening != null && accepted) service.handOver(opening)
        }

        fun showWidgetPaused(context: Context) = PlaybackWidgetState.markStopped(context)

        const val LOCAL_BIND = "com.legitimateapps.dulcet.playback.BIND"
        const val ACTION_TOGGLE_FAVOURITE = "com.legitimateapps.dulcet.action.TOGGLE_FAVOURITE"
        const val ACTION_TOGGLE_SHUFFLE = "com.legitimateapps.dulcet.action.TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "com.legitimateapps.dulcet.action.CYCLE_REPEAT"

        /** Sign-out release binds in flight ([releasePlaybackForSignOut]); while any is, a local bind builds nothing. */
        internal val releaseBindings = java.util.concurrent.atomic.AtomicInteger(0)
    }
}
