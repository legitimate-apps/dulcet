package com.legitimateapps.dulcet.playback

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Only display metadata, shared inside this application's sandbox. */
internal object PlaybackWidgetState {
    private const val PREFS = "dulcet.widget"
    private const val ART_FILE = "dulcet-widget-art.jpg"
    private val artworkGeneration = AtomicLong(0)
    @Volatile private var lastArtHash: Int? = null
    internal var artworkDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val scope = CoroutineScope(SupervisorJob())

    fun publish(context: Context, title: String, subtitle: String, playing: Boolean, hasSession: Boolean = false, needsReconnect: Boolean = false) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("title", title.ifBlank { "Dulcet" }).putString("subtitle", subtitle)
            .putBoolean("playing", playing).putBoolean("hasSession", hasSession).putBoolean("needsReconnect", needsReconnect).apply()
        if (!hasSession) { artworkGeneration.incrementAndGet(); lastArtHash = null; File(app.filesDir, ART_FILE).delete() }
        update(app)
    }

    fun clear(context: Context) = publish(context, "Dulcet", "Open your music library", playing = false, hasSession = false)

    fun markStopped(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("hasSession", false)) return
        prefs.edit().putBoolean("playing", false).apply()
        update(app)
    }

    /** Metadata already validated by the media session; encode a small private widget cover off main. */
    fun artwork(context: Context, bytes: ByteArray?) {
        val app = context.applicationContext
        val hash = bytes?.contentHashCode()
        if (bytes != null && hash == lastArtHash && File(app.filesDir, ART_FILE).isFile) return
        val gen = artworkGeneration.incrementAndGet()
        val payload = bytes?.copyOf()
        scope.launch(artworkDispatcher) { writeArtworkOffMain(app, payload, hash, gen) }
    }

    private fun writeArtworkOffMain(context: Context, bytes: ByteArray?, hash: Int?, gen: Long) {
        val file = File(context.filesDir, ART_FILE)
        val tmp = File(context.filesDir, "$ART_FILE.tmp")
        fun clearArt() {
            tmp.delete()
            if (artworkGeneration.get() == gen) { lastArtHash = null; file.delete(); update(context) }
        }
        if (artworkGeneration.get() != gen) return
        val bitmap = bytes?.let {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(it, 0, it.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
                while (maxOf(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > 320) opts.inSampleSize *= 2
                BitmapFactory.decodeByteArray(it, 0, it.size, opts)
            }
        } ?: return clearArt()
        val scale = minOf(1f, 160f / maxOf(bitmap.width, bitmap.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
        val ok = try {
            tmp.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            artworkGeneration.get() == gen && tmp.renameTo(file)
        } catch (_: IOException) { false } finally { if (small !== bitmap) small.recycle(); bitmap.recycle() }
        if (ok) { lastArtHash = hash; if (artworkGeneration.get() == gen) update(context) } else clearArt()
    }

    private fun update(context: Context) {
        val component = ComponentName(context.packageName, "com.legitimateapps.dulcet.DulcetPlaybackWidget")
        val ids = AppWidgetManager.getInstance(context).getAppWidgetIds(component)
        if (ids.isNotEmpty()) context.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .setComponent(component).putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
    }
}
