package com.legitimateapps.dulcet.server.streaming

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
    private var failure: Throwable? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Changes whenever there is something new to read. */
    private val news = MutableStateFlow(0)
    @Volatile var used = System.nanoTime()
        private set

    private val job = scope.launch(Dispatchers.IO) {
        var broken: URI? = null
        var failures = 0
        while (true) {
            val start = synchronized(lock) { missing(at)?.also { at = it }.also { running = it != null } }
            if (start == null) { wake.receive(); continue }
            val mine = synchronized(lock) { move }
            var uri: URI? = null
            try {
                uri = address(broken)
                broken = null
                if (fetch(uri, start, mine)) failures = 0
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (synchronized(lock) { move != mine }) continue
                broken = uri
                if (++failures >= 4) {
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
    private fun fetch(uri: URI, start: Long, mine: Int): Boolean {
        val response = http.send(
            HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).header("Range", "bytes=$start-").build(), HttpResponse.BodyHandlers.ofInputStream(),
        )
        response.body().use { input ->
            if (response.statusCode() != 206) throw IOException("status ${response.statusCode()}")
            synchronized(lock) { if (move != mine) return true; body = input }
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                val more = synchronized(lock) {
                    if (move != mine) return true
                    // A song may end a little before the length it declared; the rest is silence. One that breaks off is asked for again.
                    if (read < 0 && size - at > SHORT) throw IOException("the song broke off")
                    if (read < 0) while (at < size) fill(buffer.apply { fill(0) }, buffer.size) else fill(buffer, read)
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
                    if (filled[block] > into) part = blocks[block]!!.copyOfRange(into, minOf(filled[block], into + most))
                    else {
                        failure?.let { throw it }
                        // Two readers far apart would pull the request to and fro, so each moves it now and then only.
                        val coming = running && offset >= at - at % BLOCK && offset <= at + SOON
                        if (!coming && System.nanoTime() - movedAt > PATIENCE_NANOS) {
                            movedAt = System.nanoTime()
                            at = offset - into
                            move++
                            running = true
                            runCatching { body?.close() }
                            body = null
                            wake.trySend(Unit)
                        }
                    }
                }
                if (part == null) withTimeoutOrNull(1_000) { news.first { it != seen } }
            }
            used = System.nanoTime()
            part
        } ?: throw IOException("the song stopped arriving")
    }

    fun close() {
        job.cancel()
        synchronized(lock) { move++; runCatching { body?.close() }; body = null; blocks.fill(null); filled.fill(0) }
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
    }
}
