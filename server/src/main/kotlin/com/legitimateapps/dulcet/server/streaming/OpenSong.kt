package com.legitimateapps.dulcet.server.streaming

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A song from a service that did not come or did not go on. Its text names nothing but the reason, so a log may have it. */
internal open class SongFailure(message: String) : IOException(message)

/** Music Assistant took the song from another account than the person's, because theirs was busy or had just gone. */
internal class OtherAccount : SongFailure("it came from another account")

/**
 * One song from a streaming service while somebody listens to it. It is held in memory only and
 * forgotten with this object; nothing of it reaches a disk.
 *
 * Music Assistant hands a song over at listening speed after a head start and starts over for every
 * part it is asked for, so a single request runs from where the listener is. It moves only when a
 * reader wants something it would not reach soon.
 */
internal class OpenSong(
    val size: Long, private val http: HttpClient, scope: CoroutineScope,
    /** Asked at each request once sound arrives and before any of it is kept; throws where it is not from where it should be. */
    private val prove: suspend () -> Unit = {},
    /** The song's address; given the one that has stopped working to get another. */
    private val address: suspend (broken: URI?) -> URI,
) {
    private val blocks = arrayOfNulls<ByteArray>(((size + BLOCK - 1) / BLOCK).toInt())
    private val filled = IntArray(blocks.size)
    private val lock = Any()
    /** Where the running request writes next, and which move of it is the latest. */
    private var at = 0L
    private var move = 0
    private var running = false
    private var body: InputStream? = null
    /** When the running request last delivered something; 0 until it has. */
    private var gotAt = 0L
    private var failure: Throwable? = null
    /** Whether it broke for good; whoever wants the song then opens it anew. */
    val failed get() = synchronized(lock) { failure != null }
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Changes whenever there is something new to read. */
    private val news = MutableStateFlow(0)
    @Volatile var used = System.nanoTime()
        private set

    private val job = scope.launch(Dispatchers.IO) {
        var broken: URI? = null
        var failures = 0
        while (true) {
            ensureActive()
            // Together, or a jump in between would put the old place's sound at the new one.
            val (start, mine) = synchronized(lock) { missing(at)?.also { at = it }.also { running = it != null; gotAt = 0 } to move }
            if (start == null) { wake.receive(); continue }
            var uri: URI? = null
            try {
                uri = address(broken)
                broken = null
                if (fetch(uri, start, mine)) failures = 0
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error !is OtherAccount && synchronized(lock) { move != mine }) continue
                broken = uri
                // From another account it is not tried again: each try would start the song there.
                if (++failures >= 4 || error is OtherAccount) {
                    synchronized(lock) { failure = error; running = false }
                    news.value++
                    return@launch
                }
                delay(300L * failures)
            }
        }
    }

    private fun length(block: Int) = minOf(BLOCK.toLong(), size - block.toLong() * BLOCK).toInt()

    /** The start of the first block from [offset]'s on that is not whole; null when all of them are. */
    private fun missing(offset: Long): Long? =
        ((offset / BLOCK).toInt() until blocks.size).firstOrNull { filled[it] < length(it) }?.let { it.toLong() * BLOCK }

    /** Reads on from [start] until the song ends, a whole block follows or the request is moved. Whether anything came. */
    private suspend fun fetch(uri: URI, start: Long, mine: Int): Boolean {
        val response = http.send(
            HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).header("Range", "bytes=$start-").build(), HttpResponse.BodyHandlers.ofInputStream(),
        )
        response.body().use { input ->
            if (response.statusCode() != 206) {
                prove()
                throw SongFailure("status ${response.statusCode()}")
            }
            synchronized(lock) { if (move != mine) return true; body = input }
            val buffer = ByteArray(16 * 1024)
            var proven = false
            while (true) {
                val read = input.read(buffer)
                if (!proven) prove().also { proven = true }
                val more = synchronized(lock) {
                    if (move != mine) return true
                    // A song may end a little before the length it declared; the rest is silence. One that breaks off is asked for again.
                    if (read < 0 && size - at > SHORT) throw SongFailure("the song broke off")
                    if (read < 0) while (at < size) fill(buffer.apply { fill(0) }, buffer.size) else fill(buffer, read)
                    gotAt = System.nanoTime()
                    at < size && (at % BLOCK != 0L || filled[(at / BLOCK).toInt()] < length((at / BLOCK).toInt()))
                }
                news.value++
                if (!more) return true
            }
        }
    }

    private fun fill(bytes: ByteArray, count: Int) {
        var done = 0
        while (done < count && at < size) {
            val block = (at / BLOCK).toInt()
            val into = (at % BLOCK).toInt()
            val part = minOf(count - done, length(block) - into)
            val held = blocks[block] ?: ByteArray(length(block)).also { blocks[block] = it }
            bytes.copyInto(held, into, done, done + part)
            filled[block] = maxOf(filled[block], into + part)
            done += part
            at += part
        }
    }

    /** Up to [most] bytes from [offset], waiting for the first of them. */
    suspend fun read(offset: Long, most: Int): ByteArray {
        used = System.nanoTime()
        // Players look for a tag at the end of a file. There is none, and looking must not move the song.
        if (offset >= size - TAG) return ByteArray(minOf(most.toLong(), size - offset).toInt())
        val block = (offset / BLOCK).toInt()
        val into = (offset % BLOCK).toInt()
        var movedAt = 0L
        return withTimeoutOrNull(WAIT_MILLIS) {
            var part: ByteArray? = null
            while (part == null) {
                val seen = news.value
                synchronized(lock) {
                    if (failure is OtherAccount) throw failure!!
                    if (filled[block] > into) part = blocks[block]!!.copyOfRange(into, minOf(filled[block], into + most))
                    else {
                        failure?.let { throw it }
                        // Two readers far apart would pull the request to and fro, so each moves it now and then only.
                        // A request that began to deliver and then stopped is given up and made again.
                        val stalled = gotAt != 0L && System.nanoTime() - gotAt > STALL_NANOS
                        val coming = !stalled && running && offset >= at - at % BLOCK && offset <= at + SOON
                        if (!coming && System.nanoTime() - movedAt > PATIENCE_NANOS) {
                            movedAt = System.nanoTime()
                            moveTo(offset - into)
                        }
                    }
                }
                if (part == null) withTimeoutOrNull(1_000) { news.first { it != seen } }
            }
            used = System.nanoTime()
            part
        } ?: run {
            // Whoever asks next gets a new request, not the one that hangs.
            synchronized(lock) { if (failure == null && filled[block] <= into) moveTo(offset - into) }
            throw SongFailure("the song stopped arriving")
        }
    }

    /** Gives the running request up for one at [place]; called with the lock held. */
    private fun moveTo(place: Long) {
        at = place
        move++
        running = true
        gotAt = 0
        runCatching { body?.close() }
        body = null
        wake.trySend(Unit)
    }

    fun close() {
        job.cancel()
        synchronized(lock) { failure = failure ?: SongFailure("the song was let go"); move++; runCatching { body?.close() }; body = null; blocks.fill(null); filled.fill(0) }
        news.value++
    }

    companion object {
        private const val BLOCK = 64 * 1024
        /** How far ahead of the running request a reader may be and still wait for it: eight seconds of music. */
        private const val SOON = 320 * 1024L
        private const val TAG = 128L
        /** Four seconds of music. */
        private const val SHORT = 160 * 1024L
        private const val WAIT_MILLIS = 20_000L
        private const val PATIENCE_NANOS = 3_000_000_000L
        private const val STALL_NANOS = 7_000_000_000L
    }
}
