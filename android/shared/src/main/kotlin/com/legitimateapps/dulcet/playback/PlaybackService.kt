package com.legitimateapps.dulcet.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import com.legitimateapps.dulcet.core.ConnectionNetworkEvents
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Binder
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.MediaMetadata
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.CredentialStoreException
import com.legitimateapps.dulcet.core.AndroidLocalPlaybackSource
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.core.NetworkCostClass
import com.legitimateapps.dulcet.core.PlaybackEndpointAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** One owner for playback across both native shells, activity recreation and backgrounding. */
class PlaybackService : MediaLibraryService() {
    var playback: AndroidPlaybackController? = null
        private set
    private var session: MediaLibrarySession? = null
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
    private var routeCapabilities: Pair<Network, NetworkCapabilities>? = null
    private var routeLink: Pair<Network, LinkProperties>? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ConnectionNetworkEvents.topologyChanged()
            networkAvailable = true
            playback?.setNetworkAvailable(true)
        }
        override fun onLost(network: Network) {
            networkAvailable = getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
            playback?.setNetworkAvailable(networkAvailable)
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val next = network to NetworkCapabilities(capabilities)
            if (routeCapabilities != next) {
                routeCapabilities = next
                ConnectionNetworkEvents.topologyChanged()
            }
            val cost = capabilities.costClass()
            networkCost = cost
            playback?.setNetworkCostClass(cost)
        }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val next = network to linkProperties
            if (routeLink != next) {
                routeLink = next
                ConnectionNetworkEvents.topologyChanged()
            }
        }
    }
    private var networkCallbackRegistered = false

    override fun onCreate() {
        super.onCreate()
        val settings = StreamingQualitySettings.get(this)
        serviceScope.launch { settings.preference.collect { playback?.setStreamingQuality(it) } }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        // Read now, not only when the callback first reports: the callback is posted to the main
        // looper, so without this the first song resolves before any network is classified.
        networkAvailable = connectivity?.activeNetwork != null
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
    private var widgetJob: Job? = null
    private var widgetMetadataListener: Player.Listener? = null
    private data class WidgetDisplay(val title: String, val subtitle: String, val playing: Boolean, val hasSession: Boolean, val needsReconnect: Boolean)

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
        val account = try { store.load() }
        catch (_: CredentialStoreException) {
            releasePlayback()
            unavailableReason = "Saved credentials are unavailable. Reconnect your account."
            return null
        } ?: run { releasePlayback(); return null }
        if (!com.legitimateapps.dulcet.core.MediaBindingIdentity.isValidBinding(account.id, account.serverUrl, account.username)) {
            unavailableReason = "Saved server details are invalid. Reconnect your account."
            return null
        }
        if (activeId != account.id) { releasePlayback(); return null }
        val endpoint = PlaybackEndpointAccount(account.id, account.serverUrl, account.username, account.password, account.allowLocalHttp)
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
        controller.setNetworkAvailable(networkAvailable)
        networkCost?.let(controller::setNetworkCostClass)
        playback = controller
        playbackAccountId = account.id
        playbackEndpointAccount = endpoint
        widgetJob?.cancel()
        widgetJob = serviceScope.launch {
            controller.state.map { WidgetDisplay(it.title, it.artist ?: it.album ?: "", it.playWhenReady, it.hasSession, it.needsReconnect) }
                .distinctUntilChanged().collect { shown ->
                    PlaybackWidgetState.publish(this@PlaybackService, shown.title, shown.subtitle, shown.playing, shown.hasSession, shown.needsReconnect)
                }
        }
        widgetMetadataListener = object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                PlaybackWidgetState.artwork(this@PlaybackService, mediaMetadata.artworkData)
            }
        }.also { controller.sessionPlayer.addListener(it) }
        PlaybackWidgetState.artwork(this, controller.sessionPlayer.mediaMetadata.artworkData)
        val sessionPlayer = object : ForwardingPlayer(controller.sessionPlayer) {
            override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SET_MEDIA_ITEM).add(Player.COMMAND_CHANGE_MEDIA_ITEMS).build()
            override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
            // External selections are resolved by SystemMediaLibrary, then enter core playQueue.
            override fun setMediaItems(items: MutableList<MediaItem>, resetPosition: Boolean) = Unit
            override fun setMediaItems(items: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit
            override fun setMediaItems(items: MutableList<MediaItem>) = Unit
            override fun clearMediaItems() = Unit
        }
        val builder = MediaLibrarySession.Builder(this, sessionPlayer,
            SystemMediaLibrary(this, serviceScope) { ensurePlayback() })
        // Tapping the notification or lock-screen card opens this app's own Now Playing.
        val show = PlaybackIntents.showNowPlaying(this)
        if (packageManager.resolveActivity(show, 0) != null)
            builder.setSessionActivity(PendingIntent.getActivity(this, 0, show,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        session = builder.build().also { addSession(it) }
        return controller
    }

    /**
     * Ends playback for an account that is signing out (spec §14.7): stops the session, removes
     * and releases the media session, and closes the controller, which held that account's
     * credentials. The next [ensurePlayback] builds a controller from whatever account is then
     * saved, so a later account never inherits this one's controller. A no-op without one.
     */
    fun releasePlayback() {
        val controller = playback ?: return
        widgetMetadataListener?.let { playback?.sessionPlayer?.removeListener(it) }; widgetMetadataListener = null
        widgetJob?.cancel(); widgetJob = null
        PlaybackWidgetState.publish(this, "Dulcet", "Open your music library", false)
        controller.stop()
        session?.let { removeSession(it); it.release() }
        controller.close()
        session = null
        playback = null
        playbackAccountId = null
        playbackEndpointAccount = null
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == LOCAL_BIND) LocalBinder() else super.onBind(intent)

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        ensurePlayback()
        return session
    }

    override fun onDestroy() {
        widgetMetadataListener?.let { playback?.sessionPlayer?.removeListener(it) }; widgetMetadataListener = null
        serviceScope.cancel()
        PlaybackWidgetState.publish(this, "Dulcet", "Open your music library", false)
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
        }
        session?.let { removeSession(it); it.release() }
        playback?.close()
        session = null
        playback = null
        super.onDestroy()
    }

    companion object {
        const val LOCAL_BIND = "com.legitimateapps.dulcet.playback.BIND"

        /** Sign-out release binds in flight ([releasePlaybackForSignOut]); while any is, onCreate builds nothing. */
        internal val releaseBindings = java.util.concurrent.atomic.AtomicInteger(0)
    }
}
