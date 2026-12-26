package com.legitimateapps.dulcet.playback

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
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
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
            val wasAvailable = networkAvailable
            val switched = activeNetwork != null && activeNetwork != network
            if (switched || !wasAvailable) ConnectionNetworkEvents.networkChanged()
            else ConnectionNetworkEvents.topologyChanged()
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
            if (switched || !next) {
                ConnectionNetworkEvents.networkChanged()
                if (switched) playback?.notifyNetworkTopologyChanged(networkSwitched = true)
            }
            if (changed) libraryCallback?.notifyNetworkChanged(available = next, changed = true)
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val next = network to capabilities.way()
            val switched = activeNetwork != null && activeNetwork != network
            if (routeCapabilities != next) {
                routeCapabilities = next
                if (switched) ConnectionNetworkEvents.networkChanged()
                else ConnectionNetworkEvents.topologyChanged()
            }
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
                val switched = activeNetwork != null && activeNetwork != network
                if (switched) ConnectionNetworkEvents.networkChanged()
                else ConnectionNetworkEvents.topologyChanged()
                activeNetwork = network
                playback?.notifyNetworkTopologyChanged(networkSwitched = switched)
            }
        }
    }
    private var networkCallbackRegistered = false

    override fun onCreate() {
        super.onCreate()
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
        // A service created by a sign-out's release bind has nothing to release; a controller built
        // here would restore the signing-out account's queue and send its plays, only to be closed.
        // Every other entry builds it lazily, as it does for an account saved after creation.
        if (releaseBindings.get() == 0) ensurePlayback()
    }

    /** The account [playback] was built for; its credentials are the controller's for its life. */
    private var playbackAccountId: String? = null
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

    /**
     * The controller for the account saved NOW, created once one exists. The service may have been
     * created before the first connection (a media button, a bind from the connect screen), so
     * absence is re-checked on every local bind instead of being fixed at creation.
     *
     * A controller built for another account is released first, whatever replaced that account: a
     * sign-out releases it itself (spec §14.7), but an account can also be saved without one — on
     * the connect form shown when the saved record cannot be read, which is the only way to change
     * account on TV — and the new account must never be handed the old one's controller, which
     * carries its credentials, queue and server. Reuse compares the saved record too: a changed
     * endpoint or username under the same persistent id must retire the former controller.
     *
     * Opted in to Media3's unstable API for the session's connection callback: accepting a trusted
     * controller with the player's own commands (`isTrusted`, `AcceptedResultBuilder`) is marked unstable.
     */
    @OptIn(UnstableApi::class)
    fun ensurePlayback(): AndroidPlaybackController? {
        val store = AndroidAccountCredentialStore(this)
        val activeId = store.activeAccountId()
        if (activeId != null && AndroidAccountData.removalInProgress(activeId)) return null
        val account = try { store.load() }
        catch (_: CredentialStoreException) {
            if (playback != null) releasePlayback()
            unavailableReason = "Saved credentials are unavailable. Reconnect your account."
            return null
        } ?: run { if (playback != null) releasePlayback(); return null }
        if (!com.legitimateapps.dulcet.core.MediaBindingIdentity.isValidBinding(account.id, account.serverUrl, account.username)) {
            unavailableReason = "Saved server details are invalid. Reconnect your account."
            return null
        }
        if (activeId != account.id) { if (playback != null) releasePlayback(); return null }
        val endpoint = PlaybackEndpointAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp)
        SystemArtworkProvider.registerAccount(endpoint)
        playback?.let { existing ->
            if (activeId == account.id && existing.refreshAccount(endpoint)) {
                // The local-source closure may retain this adapter without reopening the factory.
                // Refresh its future streaming-cache/download requests as well as playback's wire.
                AndroidDownloads.existingController(account.id)?.refreshAccount(endpoint)
                playbackEndpointAccount = endpoint
                return existing
            }
            releasePlayback()
        }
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
                    ?: AndroidDownloads.controller(service)?.takeIf { it.matchesAccount(endpoint) }?.also { heldDownloads = it; it.setProtectedRawIds(protectedItems) }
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
            SavedAccountConnection.contact(account.id))
        // The quality for the next item: the person's choice for the network last reported.
        controller.setStreamingQuality(StreamingQualitySettings.get(this).preference.value)
        controller.setSoundCheck(SoundCheckSettings.get(this).enabled.value)
        controller.setNetworkAvailable(networkAvailable)
        networkCost?.let(controller::setNetworkCostClass)
        playback = controller
        playbackAccountId = account.id
        playbackEndpointAccount = endpoint
        lastArtworkTrackId = null; lastWidgetDisplay = null; lastButtonState = null
        val surface = SessionSurfacePlayer(applicationContext, controller, ::openConnectionForSystemPlay).also { surfacePlayer = it }
        widgetMetadataListener = object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val bytes = mediaMetadata.artworkData
                if (bytes != null || playback?.state?.value?.artworkKey.isNullOrBlank()) PlaybackWidgetState.artwork(this@PlaybackService, bytes)
            }
        }.also { controller.sessionPlayer.addListener(it) }
        controller.sessionPlayer.mediaMetadata.artworkData?.let { PlaybackWidgetState.artwork(this, it) }
        val existingSession = session
        if (existingSession != null) {
            existingSession.setPlayer(surface)
            sessionActivity()?.let(existingSession::setSessionActivity)
            existingSession.notifyChildrenChanged(SystemMediaLibrary.ROOT, Int.MAX_VALUE, null)
        } else {
            session = createSession(surface)
        }
        stateJob?.cancel()
        stateJob = serviceScope.launch { controller.state.collect(::onControllerState) }
        return controller
    }

    @OptIn(UnstableApi::class)
    private fun createSession(player: Player): MediaLibrarySession {
        val callback = SystemMediaLibrary(this, serviceScope, { ensurePlayback() }, { networkAvailable }, ::toggleCurrentFavourite)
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

    private fun toggleCurrentFavourite(): Boolean {
        val state = playback?.state?.value ?: return false
        val track = if (state.hasSession) state.currentIndex?.let(state.queue::getOrNull)?.track else null
        if (track == null || track.service != null) return false
        val ok = activeReader()?.toggleFavourite(AndroidLibraryEntity(AndroidLibraryEntityKind.Track, track.rawId)) == true
        if (ok) { currentFavourite = !(currentFavourite == true); updateSessionButtons(state) }
        return ok
    }

    private fun teardownPlayback(stopController: Boolean) {
        favouriteWatch?.close(); favouriteWatch = null; watchedTrackRawId = null; currentFavourite = null
        widgetMetadataListener?.let { playback?.sessionPlayer?.removeListener(it) }; widgetMetadataListener = null
        stateJob?.cancel(); stateJob = null
        libraryCallback?.close(); libraryCallback = null
        lastArtworkTrackId = null; lastWidgetDisplay = null; lastButtonState = null
        if (stopController) playback?.stop()
        session?.let { removeSession(it); it.release() }
        playback?.close()
        session = null; surfacePlayer = null; playback = null; playbackAccountId = null; playbackEndpointAccount = null
    }

    /** Ends playback for sign-out (spec §14.7) and always clears the widget, even without a live controller. */
    fun releasePlayback() {
        SystemArtworkProvider.clearAccount(playbackAccountId)
        PlaybackWidgetState.clear(this)
        teardownPlayback(stopController = true)
    }

    private var rejectMediaButtonSession = false

    private fun openConnectionForSystemPlay() {
        val controller = playback ?: return
        libraryCallback?.openConnectionForPlayback(controller)
    }

    @OptIn(UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            val controller = ensurePlayback()
            val accountId = playbackAccountId
            val blockedBySignIn = accountId != null && accountId in SavedAccountConnection.waitingForReconnect.value
            val canStart = controller != null && controller.canStartFromMediaButton() &&
                (!blockedBySignIn || controller.state.value.playingDownload)
            if (!canStart && !isPlaybackOngoing) {
                if (session != null) teardownPlayback(stopController = false)
                rejectMediaButtonSession = true
                try { return super.onStartCommand(intent, flags, startId) }
                finally { rejectMediaButtonSession = false }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == LOCAL_BIND) LocalBinder() else super.onBind(intent)

    @OptIn(UnstableApi::class)
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        if (rejectMediaButtonSession) return null
        ensurePlayback()
        return session ?: createSession(
            object : SimpleBasePlayer(Looper.getMainLooper()) { override fun getState(): State = State.Builder().build() },
        ).also { session = it }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        PlaybackWidgetState.markStopped(this)
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
        }
        teardownPlayback(stopController = false)
        super.onDestroy()
    }

    companion object {
        fun showWidgetPaused(context: Context) = PlaybackWidgetState.markStopped(context)

        const val LOCAL_BIND = "com.legitimateapps.dulcet.playback.BIND"
        const val ACTION_TOGGLE_FAVOURITE = "com.legitimateapps.dulcet.action.TOGGLE_FAVOURITE"
        const val ACTION_TOGGLE_SHUFFLE = "com.legitimateapps.dulcet.action.TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "com.legitimateapps.dulcet.action.CYCLE_REPEAT"

        /** Sign-out release binds in flight ([releasePlaybackForSignOut]); while any is, onCreate builds nothing. */
        internal val releaseBindings = java.util.concurrent.atomic.AtomicInteger(0)
    }
}
