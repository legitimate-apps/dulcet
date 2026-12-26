package com.legitimateapps.dulcet.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.media3.common.C

/**
 * The last API level on which the Wi-Fi lock Media3 takes stays effective with the screen off.
 * From 34, the platform turns the same request into a low-latency lock that applies only with the
 * screen on and the app in front, trading throughput and roaming for latency a music stream has
 * no use for.
 */
private const val LAST_SCREEN_OFF_WIFI_LOCK_SDK = Build.VERSION_CODES.TIRAMISU

/**
 * Media3 defaults to [C.WAKE_MODE_LOCAL], which holds the CPU while a player plays. A stream adds
 * the Wi-Fi lock where it can do anything for playback with the screen off; a downloaded file reads
 * no network, and a player reused for it gives the lock up.
 */
internal fun androidPlaybackWakeMode(plan: PlaybackPlan, sdk: Int): Int =
    if (plan is RemotePlaybackWirePlan && sdk <= LAST_SCREEN_OFF_WIFI_LOCK_SDK) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL

/**
 * Holds the CPU while the next track starts. A foreground service does not, and Media3 releases
 * its locks when a player ends, so without this nothing keeps the device awake from the end of one
 * track until the next one's song read and resolution reach a playing player.
 *
 * The timeout outlasts both reads at their thirty-second limit, and bounds any wait that has no
 * reply coming. Each hold replaces the last, so a replaced start ending does not release
 * the newer one's lock.
 */
internal class AndroidPlaybackStartWakeLock(context: Context) {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dulcet:PlaybackStart")
        .apply { setReferenceCounted(false) }
    private var current = 0L

    @Synchronized fun hold(timeoutMs: Long = TIMEOUT_MILLISECONDS): Long {
        lock.acquire(timeoutMs)
        return ++current
    }

    @Synchronized fun release(hold: Long) {
        if (hold == current && lock.isHeld) lock.release()
    }

    private companion object {
        const val TIMEOUT_MILLISECONDS = 90_000L
    }
}

/**
 * The same focus request covers opening, playback (including both sides of a crossfade)
 * and route recovery. Only recovery needs the extra wake lock.
 */
internal class AndroidPlaybackWaitingGuard(
    private val context: Context,
    private val wakeLock: AndroidPlaybackStartWakeLock,
    private val onPause: () -> Unit,
    private val onDuck: (Boolean) -> Unit,
    private val onInterrupted: (Boolean) -> Unit,
) {
    private var wakeHold: Long? = null
    private var wakeTimeout: Long? = null
    private var output: AndroidPlaybackOutputGuard? = null

    val isActive: Boolean get() = output != null
    val isInterrupted: Boolean get() = output?.isInterrupted == true
    val holdsWakeLock: Boolean get() = wakeHold != null

    fun protectOutput(opening: AndroidPlaybackOutputGuard? = null) {
        if (isActive) return
        val guard = opening ?: AndroidPlaybackOutputGuard(context, onPause)
        output = guard
        guard.onPause = onPause
        guard.onDuck = onDuck
        if (guard.isDucked) onDuck(true)
        guard.onInterrupted = { interrupted ->
            updateWakeLock()
            onInterrupted(interrupted)
        }
        guard.observe()
        if (!guard.requestFocus()) { release(); onPause() }
    }

    fun acquire(remainingMs: Long) {
        protectOutput()
        if (!isActive) return
        wakeTimeout = remainingMs.coerceIn(1_000L, AndroidPlaybackOutagePolicy.OUTAGE_MAX_MS)
        updateWakeLock()
    }

    private fun updateWakeLock() {
        wakeHold?.let(wakeLock::release)
        wakeHold = if (isInterrupted) null else wakeTimeout?.let(wakeLock::hold)
    }

    fun releaseWakeLock() {
        wakeTimeout = null
        updateWakeLock()
    }

    fun release() {
        releaseWakeLock()
        output?.release()
        output = null
    }
}

internal class AndroidPlaybackOutputGuard(
    context: Context,
    var onPause: () -> Unit,
) {
    var onInterrupted: (Boolean) -> Unit = {}
    var onDuck: (Boolean) -> Unit = {}
    var isDucked = false
        private set(value) {
            if (field == value) return
            field = value
            onDuck(value)
        }
    var isInterrupted = false
        private set(value) {
            if (field == value) return
            field = value
            onInterrupted(value)
        }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var active = false
    private var noisyRegistered = false
    private var focusRequest: AudioFocusRequest? = null
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && active) onPause()
        }
    }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (active) when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> onPause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> isInterrupted = true
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> isDucked = true
            AudioManager.AUDIOFOCUS_GAIN -> {
                isDucked = false
                isInterrupted = false
            }
        }
    }

    fun observe() {
        if (active) return
        active = true
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                appContext.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") appContext.registerReceiver(noisyReceiver, filter)
            noisyRegistered = true
        }
    }

    fun release() {
        if (!active) return
        active = false
        isDucked = false
        if (noisyRegistered) { noisyRegistered = false; runCatching { appContext.unregisterReceiver(noisyReceiver) } }
        focusRequest?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    fun requestFocus(): Boolean {
        if (focusRequest != null) return true
        val manager = audioManager ?: return false
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(PlatformAudioAttributes.Builder().setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener, main).build()
        // AudioManager registers the listener even when the system refuses focus.
        focusRequest = request
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return true
        release()
        return false
    }
}
