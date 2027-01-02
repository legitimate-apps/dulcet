package com.legitimateapps.dulcet.playback

import android.content.*
import android.database.Cursor
import android.graphics.*
import android.net.ConnectivityManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.ui.StationLook
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Credential-free cover provider for Android Auto and system surfaces; URIs carry only opaque tokens. */
public class SystemArtworkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String? = if (resolveEntry(uri) != null) "image/*" else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Artwork provider is read-only")
        val ctx = context?.applicationContext ?: throw FileNotFoundException("Provider unavailable")
        val entry = resolveEntry(uri) ?: throw FileNotFoundException("Unknown artwork")
        val account = activeAccount(ctx, entry.accountId) ?: throw FileNotFoundException("Account unavailable")
        val file = when (entry) {
            is Entry.Cover -> loadCover(ctx, account, entry.artworkKey, entry.cachedOnly)
            // A genre's or decade's picture has its color only in the app: a car shows the drawn square.
            is Entry.Station -> entry.station.artworkKey?.takeIf { it.isNotBlank() && !StationLook.hasPicture(entry.station) }
                ?.let { loadCover(ctx, account, it) } ?: stationTile(ctx, entry.station)
        } ?: throw FileNotFoundException("Artwork unavailable")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    private fun loadCover(context: Context, account: PlaybackEndpointAccount, key: String, cachedOnly: Boolean = false): File? {
        val repo = repository(context, account)
        runBlocking(Dispatchers.IO) { repo.loadFile(key, ARTWORK_PIXELS, cachedOnly = true) }?.let { return it }
        if (cachedOnly || account.providerInstanceId in SavedAccountConnection.waitingForReconnect.value || !isNetworkAvailable(context)) return null
        val deferred = startFetch(account, repo, key)
        val longWait = longWaitPermits.tryAcquire()
        return try {
            runBlocking { withTimeoutOrNull(if (longWait) LONG_WAIT_MS else SHORT_WAIT_MS) { runCatching { deferred.await() }.getOrNull() } }
        } finally { if (longWait) longWaitPermits.release() }
    }

    private fun stationTile(context: Context, station: AndroidRadioStation): File? {
        val dir = File(context.cacheDir, "car-stations")
        val name = digest("2\u0000${station.kind}\u0000${station.title}") + ".png"
        val file = File(dir, name)
        if (file.isFile) return file
        return runCatching {
            dir.mkdirs()
            val bitmap = drawStationTile(station)
            val tmp = File(dir, "$name.tmp")
            try {
                tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                if (tmp.renameTo(file)) file else file.takeIf(File::isFile)
            } finally { bitmap.recycle(); if (tmp.exists()) tmp.delete() }
        }.getOrNull()
    }

    internal sealed interface Entry {
        val accountId: String
        data class Cover(override val accountId: String, val artworkKey: String, val cachedOnly: Boolean = false) : Entry
        data class Station(override val accountId: String, val station: AndroidRadioStation) : Entry
    }

    public companion object {
        private const val ARTWORK_PIXELS = 512
        private const val STATION_PIXELS = 256
        private const val LONG_WAIT_MS = 10_000L
        private const val SHORT_WAIT_MS = 1_000L
        private val lock = Any()
        private val random = SecureRandom()
        private val fetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val fetchPermits = Semaphore(4)
        private val longWaitPermits = java.util.concurrent.Semaphore(6)
        private val inFlight = mutableMapOf<String, Deferred<File?>>()
        private val byToken = LruCache<String, Entry>(4096)
        private val byKey = ConcurrentHashMap<String, String>()
        @Volatile private var registeredAccount: PlaybackEndpointAccount? = null
        @Volatile private var cachedRepo: Pair<PlaybackEndpointAccount, AndroidArtworkRepository>? = null

        internal fun authority(context: Context): String = "${context.applicationContext.packageName}.artwork"

        internal fun registerAccount(account: PlaybackEndpointAccount) = synchronized(lock) {
            if (registeredAccount?.providerInstanceId != account.providerInstanceId) {
                cancelFetches(null)
                byToken.evictAll(); byKey.clear()
            }
            registeredAccount = account
            if (cachedRepo?.first != account) cachedRepo = null
        }

        internal fun clearAccount(accountId: String? = null) = synchronized(lock) {
            if (accountId == null || registeredAccount?.providerInstanceId == accountId) {
                cancelFetches(accountId)
                registeredAccount = null; cachedRepo = null; byToken.evictAll(); byKey.clear()
            }
        }

        private fun cancelFetches(accountId: String?) {
            val iter = inFlight.entries.iterator()
            while (iter.hasNext()) {
                val (k, job) = iter.next()
                if (accountId == null || k.startsWith("$accountId\u0000")) { job.cancel(); iter.remove() }
            }
        }

        private fun startFetch(account: PlaybackEndpointAccount, repo: AndroidArtworkRepository, key: String): Deferred<File?> {
            val fetchKey = "${account.providerInstanceId}\u0000$key"
            return synchronized(lock) {
                inFlight[fetchKey]?.takeIf { it.isActive } ?: run {
                    lateinit var job: Deferred<File?>
                    job = fetchScope.async(start = CoroutineStart.LAZY) {
                        try { fetchPermits.withPermit { repo.loadFile(key, ARTWORK_PIXELS, cachedOnly = false) } }
                        finally { synchronized(lock) { if (inFlight[fetchKey] === job) inFlight.remove(fetchKey) } }
                    }
                    inFlight[fetchKey] = job
                    job.start()
                    job
                }
            }
        }

        public fun previewUri(context: Context, accountId: String?, key: String?): Uri? =
            if (accountId.isNullOrBlank() || key.isNullOrBlank()) null
            else uri(context, "c", "preview\u0000$accountId\u0000$key", Entry.Cover(accountId, key, cachedOnly = true))

        internal fun coverUri(context: Context, accountId: String?, key: String?): Uri? =
            if (accountId.isNullOrBlank() || key.isNullOrBlank()) null
            else uri(context, "c", "c\u0000$accountId\u0000$key", Entry.Cover(accountId, key))

        internal fun stationUri(context: Context, accountId: String?, station: AndroidRadioStation): Uri? =
            if (accountId.isNullOrBlank()) null
            else uri(context, "s", "s\u0000$accountId\u0000${station.source}\u0000${station.id}\u0000${station.artworkKey.orEmpty()}", Entry.Station(accountId, station))

        private fun uri(context: Context, kind: String, key: String, entry: Entry): Uri {
            val token = synchronized(lock) {
                byKey[key]?.takeIf { byToken.get(it) != null } ?: ByteArray(16).also(random::nextBytes)
                    .joinToString("") { "%02x".format(it) }.also { byToken.put(it, entry); byKey[key] = it }
            }
            return Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(authority(context))
                .appendPath(kind).appendPath(token).build()
        }

        private fun resolveEntry(uri: Uri): Entry? {
            val segs = uri.pathSegments?.takeIf { it.size == 2 } ?: return null
            val (kind, token) = segs[0] to segs[1]
            if (token.length != 32 || !token.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return synchronized(lock) { byToken.get(token) }
                ?.takeIf { (kind == "c" && it is Entry.Cover) || (kind == "s" && it is Entry.Station) }
        }

        private fun activeAccount(context: Context, expectedId: String): PlaybackEndpointAccount? {
            val store = AndroidAccountCredentialStore(context)
            if (store.activeAccountId() != expectedId) return null
            synchronized(lock) { registeredAccount?.takeIf { it.providerInstanceId == expectedId }?.let { return it } }
            val s = runCatching { store.load() }.getOrNull()?.takeIf { it.id == expectedId } ?: return null
            return PlaybackEndpointAccount(s.id, s.serverUrl, s.username, s.password, s.allowLocalHttp).also(::registerAccount)
        }

        private fun repository(context: Context, account: PlaybackEndpointAccount): AndroidArtworkRepository = synchronized(lock) {
            cachedRepo?.takeIf { it.first == account }?.second
                ?: AndroidArtworkRepository(context, account).also { cachedRepo = account to it }
        }

        private fun isNetworkAvailable(context: Context): Boolean =
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null }.getOrDefault(true)

        private fun drawStationTile(station: AndroidRadioStation): Bitmap {
            val size = STATION_PIXELS
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val hue = StationLook.hue(station.kind, station.title)
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
                    Color.HSVToColor(floatArrayOf(hue * 360f, 0.62f, 0.86f)),
                    Color.HSVToColor(floatArrayOf(((hue + 0.06f) % 1f) * 360f, 0.78f, 0.52f)), Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bg)
            val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = size * 0.055f; strokeCap = Paint.Cap.ROUND
            }
            val c = size / 2f
            canvas.drawCircle(c, c, size * 0.065f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            for (r in listOf(size * 0.17f, size * 0.28f)) {
                val oval = RectF(c - r, c - r, c + r, c + r)
                canvas.drawArc(oval, -42f, 84f, false, mark); canvas.drawArc(oval, 138f, 84f, false, mark)
            }
            return bitmap
        }

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
