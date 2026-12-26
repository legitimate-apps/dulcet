package com.legitimateapps.dulcet.playback

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackStorage
import kotlinx.coroutines.*

/**
 * The two playback intents every Dulcet shell answers. Each app declares its own Now Playing
 * activity for them, so the phone renders Material 3 and TV renders its lean-back surface without
 * the shared module depending on either design system. Extras carry opaque identity only; the
 * service resolves the song with its own saved account, never with credentials from an intent.
 */
public object PlaybackIntents {
    public const val ACTION_PLAY_TRACK: String = "com.legitimateapps.dulcet.action.PLAY_TRACK"
    public const val ACTION_SHOW_NOW_PLAYING: String = "com.legitimateapps.dulcet.action.SHOW_NOW_PLAYING"
    public const val PROVIDER: String = "playback.provider"
    public const val SONG: String = "playback.song"
    public const val ALREADY_REQUESTED: String = "playback.requested"
    public const val TITLE: String = "playback.title"

    public fun playTrack(context: Context, provider: String, rawId: String, title: String): Intent =
        Intent(ACTION_PLAY_TRACK).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PROVIDER, provider).putExtra(SONG, rawId).putExtra(TITLE, title)

    public fun showNowPlaying(context: Context): Intent =
        Intent(ACTION_SHOW_NOW_PLAYING).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** A play request read from an intent, or null when the intent is not one. */
    public fun playRequest(intent: Intent?): PlayRequest? {
        if (intent?.action != ACTION_PLAY_TRACK) return null
        val provider = intent.getStringExtra(PROVIDER).orEmpty()
        val song = intent.getStringExtra(SONG).orEmpty()
        if (provider.isBlank() || song.isBlank()) return null
        return PlayRequest(provider, song, intent.getStringExtra(TITLE).orEmpty())
    }
}

public data class PlayRequest(val provider: String, val rawId: String, val title: String) {
    /** The service holds the choice even if the screen is recreated before the account opens. */
    public fun start(context: Context) {
        PlaybackBinding(context).play(provider, title) { it.playSong(provider, rawId, title) }
    }
}

/** The service's controller while this composition is started; null before binding or without an account. */
@Composable
public fun rememberPlaybackController(): AndroidPlaybackController? {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var controller by remember { mutableStateOf<AndroidPlaybackController?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    DisposableEffect(context, lifecycle) {
        var loading: Job? = null
        var bound = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = (binder as? PlaybackService.LocalBinder)?.service ?: return
                loading?.cancel()
                loading = scope.launch {
                    do {
                        controller = service.preparePlayback().await()?.takeUnless { it.isClosed }
                        if (controller != null || !AndroidPlaybackStorage.lacksSpace.value) break
                        AndroidPlaybackStorage.lacksSpace.first { !it }
                    } while (isActive)
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) { loading?.cancel(); controller = null }
        }
        fun bind() {
            if (bound) return
            bound = context.bindService(Intent(context, PlaybackService::class.java)
                .setAction(PlaybackService.LOCAL_BIND), connection, Context.BIND_AUTO_CREATE)
        }
        fun unbind() {
            if (!bound) return
            loading?.cancel()
            context.unbindService(connection); bound = false; controller = null
        }
        // Bound only while started: a stopped screen must not be what keeps the service alive.
        // Media3's foreground ownership keeps playback running once the activity goes away.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> bind()
                Lifecycle.Event.ON_STOP -> {
                    AndroidPlaybackStorage.flushPending()
                    unbind()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); unbind() }
    }
    return controller?.takeUnless { it.isClosed }
}

internal const val OPENING_TIMEOUT_MS = 90_000L

internal class PlaybackStart(
    val context: Context?, accountId: String, val title: String, val job: Job, val fromApp: Boolean = false, play: Boolean = true,
) {
    // The activity protects the tap while binding. A background session needs its
    // foreground notification first, then openQueue takes focus before lookup.
    val generation = AndroidPlaybackController.choosePlayback(job, accountId, context, requestFocus = fromApp, play = play)
    val controller = CompletableDeferred<AndroidPlaybackController>()
    var accountId = accountId
        private set

    fun bind(player: AndroidPlaybackController): Boolean {
        if (!player.bindPlaybackChoice(job)) return false
        accountId = player.providerInstanceId
        return true
    }
}

/** The tap outlives the binding. The service can deliver the controller even after ON_STOP. */
public class PlaybackBinding(context: Context? = null) {
    private val app = context?.applicationContext
    private var controller: AndroidPlaybackController? = null
        get() = field?.takeUnless { it.isClosed }
    private var held: PlaybackStart? = null

    public val holding: Boolean get() = held?.controller?.isCompleted == false

    public fun play(accountId: String = "", title: String = "", action: (AndroidPlaybackController) -> Unit) {
        prepare(accountId, title) { action }
    }

    public fun prepare(
        accountId: String,
        title: String,
        lookup: suspend () -> ((AndroidPlaybackController) -> Unit)?,
    ): Job = CoroutineScope(Dispatchers.Main.immediate).launch {
        val start = PlaybackStart(app, accountId, title, coroutineContext.job, fromApp = true)
        held = start
        try {
            ensureActive()
            PlaybackService.request(start, controller)
            ensureActive()
            if (!start.controller.isCompleted) controller?.let(::bind)
            val finished = withTimeoutOrNull(OPENING_TIMEOUT_MS) {
                val player = start.controller.await()
                suspend fun selection(): ((AndroidPlaybackController) -> Unit)? {
                    val action = lookup() ?: return null
                    ensureActive()
                    return action.takeIf { !player.isClosed && PlaybackService.current(start, player) }
                }
                player.openQueue(::selection)
            }
            if (finished == null) PlaybackService.failed(start, controller)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PlaybackService.failed(start, controller)
        } finally {
            if (held === start) held = null
            AndroidPlaybackController.finishChoice(start.job)
            PlaybackService.finish(start)
        }
    }

    public fun bind(controller: AndroidPlaybackController?) {
        this.controller = controller?.takeUnless { it.isClosed }
        val start = held ?: return
        if (controller != null && !controller.isClosed && PlaybackService.canBind(start, controller)) {
            start.controller.complete(controller)
        }
    }
}

@Composable
public fun rememberPlaybackBinding(controller: AndroidPlaybackController?): PlaybackBinding {
    val context = LocalContext.current
    val binding = remember(context) { PlaybackBinding(context) }
    SideEffect { binding.bind(controller) }
    return binding
}

/** A transport control already has a player, but it may only be bound. */
public fun AndroidPlaybackController.playFromApp(title: String = state.value.title, action: (AndroidPlaybackController) -> Unit = { it.play() }) {
    if (!isClosed) PlaybackBinding(playbackContext).apply { bind(this@playFromApp) }.play(providerInstanceId, title, action)
}

public fun AndroidPlaybackController.toggleFromApp() {
    if (state.value.playWhenReady || PlaybackService.opening(providerInstanceId)) pause() else playFromApp()
}
