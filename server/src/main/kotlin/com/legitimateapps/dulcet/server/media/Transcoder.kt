package com.legitimateapps.dulcet.server.media

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val SONG_TIMEOUT_MILLIS = 600_000L

internal data class TranscodeCacheFile(val key: String, val path: Path)

private fun transcodeKey(stamp: String): String =
    java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stamp.toByteArray()), 0, 16)

internal fun transcodePath(
    root: Path, source: Path, identity: String, format: OutputFormat, bitrateKbps: Int, channels: Int?,
    encoder: String?, length: Long,
): TranscodeCacheFile {
    val made = if (format == OutputFormat.FLAC) "flac-2" else format.name
    val stamp = "$source|$identity|$made|$bitrateKbps|${channels ?: 0}"
    val key = transcodeKey(if (encoder == null) stamp else "$stamp|$encoder")
    val name = if (encoder == null) "$key.${format.suffix}" else "cbr2-$key-$length.blocks"
    return TranscodeCacheFile(key, root.resolve(key.take(2)).resolve(name))
}

internal fun transcodeFile(
    root: Path, source: Path, identity: SourceIdentity, format: OutputFormat, bitrateKbps: Int, channels: Int?,
    encoder: String? = null, length: Long = 0, legacy: () -> Boolean = { false },
): TranscodeCacheFile {
    fun file(mark: String) = transcodePath(root, source, mark, format, bitrateKbps, channels, encoder, length)
    val target = file(identity.stamp)
    if (!Files.exists(target.path)) {
        val old = file("SourceIdentity(size=${identity.size}, modified=${identity.modified})")
        if (Files.exists(old.path) && legacy()) runCatching {
            Files.createDirectories(target.path.parent)
            Files.move(old.path, target.path)
        }
    }
    return target
}

/** One output format the server can encode to: the container, the codec and its MIME type. */
data class OutputFormat(val name: String, val container: String, val codec: String, val contentType: String, val suffix: String) {
    /** What ffmpeg calls the container. */
    val muxer: String get() = if (container == "aac") "adts" else container

    fun ffmpegArgs(bitrateKbps: Int, channels: Int?): List<String> = buildList {
        add("-map"); add("0:a:0")
        add("-vn"); add("-sn"); add("-dn")
        if (channels != null && channels > 0) { add("-ac"); add(channels.toString()) }
        when (codec) {
            "mp3" -> { add("-c:a"); add("libmp3lame"); add("-b:a"); add("${bitrateKbps}k") }
            "opus" -> { add("-c:a"); add("libopus"); add("-b:a"); add("${bitrateKbps}k") }
            "aac" -> {
                add("-c:a"); add("aac"); add("-b:a"); add("${bitrateKbps}k")
                if (container == "mp4") { add("-movflags"); add("frag_keyframe+empty_moov+default_base_moof") }
            }
            "flac" -> { add("-c:a"); add("flac") }
            else -> error("unsupported codec $codec")
        }
    }

    companion object {
        val MP3 = OutputFormat("mp3", "mp3", "mp3", "audio/mpeg", "mp3")
        val OPUS = OutputFormat("opus", "ogg", "opus", "audio/ogg", "opus")
        val AAC = OutputFormat("aac", "aac", "aac", "audio/aac", "aac")
        val M4A = OutputFormat("m4a", "mp4", "aac", "audio/mp4", "m4a")
        val FLAC = OutputFormat("flac", "flac", "flac", "audio/flac", "flac")
        val ALL = listOf(MP3, OPUS, AAC, M4A, FLAC)

        /** The legacy `stream?format=` names. */
        fun byLegacyName(name: String): OutputFormat? = when (name.lowercase()) {
            "mp3" -> MP3
            "opus", "ogg", "oga" -> OPUS
            "aac", "adts" -> AAC
            "m4a", "mp4" -> M4A
            "flac" -> FLAC
            else -> null
        }

        /** A transcoding profile's (container, codec) pair. */
        fun forProfile(container: String, codec: String?): OutputFormat? {
            val c = container.lowercase()
            val k = codec?.lowercase()?.takeIf(String::isNotEmpty)
            return ALL.firstOrNull { f ->
                (f.container == c || (c == "m4a" && f.container == "mp4") || (c == "adts" && f.container == "aac") || (c == "oga" && f.container == "ogg")) &&
                    (k == null || f.codec == k)
            }
        }
    }
}

/** Runs ffmpeg for one transcode, writing to its standard output. */
class TranscodeBusyException : Exception("Transcode capacity reached")

class Transcoder(private val ffmpeg: String) {
    private val slots = Semaphore(4, true)
    private val background = Semaphore(3)

    @Volatile private var build: String? = null

    // A silent frame carries LAME's identifier. Include it with ffmpeg and libavcodec versions.
    private val probeCommand = listOf(ffmpeg, "-nostdin", "-f", "lavfi", "-i", "anullsrc=r=48000",
        "-c:a", "libmp3lame", "-frames:a", "1", "-f", "mp3", "-")

    private fun version(output: String): String =
        (output.substringBefore("Input #") + Regex("LAME[0-9.]+").find(output)?.value.orEmpty()).also { build = it }

    @Synchronized
    internal fun mp3Version(prefetch: Boolean): String {
        build?.let { return it }
        val probe = admitted(probeCommand, foreground = !prefetch, probe = true)
        val output = probe.inputStream.use { it.readBytes() }.decodeToString()
        check(probe.waitFor() == 0)
        return version(output)
    }

    // A listener must never wait on the background probe's monitor.
    internal fun versionAhead(root: Path, stop: () -> Boolean): String {
        build?.let { return it }
        val output = Files.createTempFile(root, "version", ".part")
        try {
            runAhead(probeCommand, stop, output)
            return version(Files.readAllBytes(output).decodeToString())
        } finally { Files.deleteIfExists(output) }
    }

    internal fun mp3Block(source: Path, rate: Int, startMillis: Long, frames: Int, foreground: Boolean): Process =
        admitted(mp3Command(source, startMillis, frames, mapOf(rate to "-")), foreground)

    private fun mp3Command(source: Path, startMillis: Long, frames: Int, outputs: Map<Int, String>) = buildList {
        addAll(listOf(ffmpeg, "-nostdin", "-loglevel", "error", "-y"))
        if (startMillis > 0) addAll(listOf("-ss", "${startMillis}ms"))
        addAll(AUDIO_INPUT_ARGS)
        addAll(listOf("-i", source.toString()))
        for ((rate, output) in outputs) {
            addAll(listOf("-map", "0:a:0", "-vn", "-sn", "-dn"))
            // The resampler can consume a one-sample clip without emitting anything.
            if (frames <= 4) addAll(listOf("-af", "asetnsamples=n=128:p=1"))
            addAll(listOf("-ar", "48000", "-ac", "2", "-c:a", "libmp3lame", "-b:a", "${rate}k", "-reservoir", "0",
                "-write_xing", "0", "-id3v2_version", "0", "-frames:a", frames.toString(), "-f", "mp3", output))
        }
    }

    internal fun blocksAhead(source: Path, part: Mp3Layout.Part, outputs: Map<Int, Path>, stop: () -> Boolean) {
        runAhead(mp3Command(source, part.startMillis, part.frames, outputs.mapValues { it.value.toString() }), stop)
    }

    private fun runAhead(command: List<String>, stop: () -> Boolean, probe: Path? = null) {
        if (active || stop()) throw TranscodeBusyException()
        val process = admitted(listOf("nice", "-n", "19") + command, foreground = false, probe = probe != null, output = probe)
        val started = System.nanoTime()
        try {
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                // One permit belongs to this process.
                if (slots.availablePermits() < 3 || stop()) throw TranscodeBusyException()
                if (System.nanoTime() - started > 60_000_000_000L) throw TimeoutException("MP3 block timed out")
            }
            check(process.exitValue() == 0)
        } finally { process.destroyForcibly() }
    }

    val active: Boolean get() = slots.availablePermits() < 4

    private val workers = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val making = HashMap<Path, Conversion>()
    internal var graceMillis = 30_000L

    private class Conversion(val work: Deferred<Unit>) {
        var listeners = 0
        var idle: Job? = null
    }

    /** A plain request waiting for a range request's file counts as a listener too. */
    suspend fun awaitMaking(target: Path): Boolean = share(target, null)

    /** The first listener takes stdout immediately. Others can wait for its copy just as
     * for a range conversion. A disconnect releases them to try again. */
    internal suspend fun stream(target: Path, send: suspend () -> Unit): Boolean {
        val done = CompletableDeferred<Unit>()
        val live = Conversion(done).apply { listeners = 1 }
        synchronized(making) {
            if (making.putIfAbsent(target, live) != null) return false
        }
        try {
            send()
            return true
        } finally {
            synchronized(making) { making.remove(target, live) }
            done.complete(Unit)
        }
    }

    private suspend fun share(target: Path, encode: (suspend () -> Unit)?): Boolean {
        val song = synchronized(making) {
            val current = making[target] ?: run {
                if (encode == null) return false
                val next = Conversion(workers.async { encode() })
                making[target] = next
                next.work.invokeOnCompletion { synchronized(making) { making.remove(target, next) } }
                next
            }
            current.idle?.cancel()
            current.listeners++
            current
        }
        try {
            song.work.await()
            return true
        } finally {
            synchronized(making) {
                if (--song.listeners == 0 && song.work.isActive) song.idle = workers.launch {
                    delay(graceMillis)
                    synchronized(making) {
                        if (isActive && song.listeners == 0 && making.remove(target, song)) song.work.cancel()
                    }
                }
            }
        }
    }

    /** Converts a whole song once for everyone waiting, independently of the request that came first. */
    internal suspend fun convert(
        source: Path, target: Path, format: OutputFormat, bitrateKbps: Int, channels: Int?,
        prefetch: Boolean = false, nice: Boolean = false, timeoutMillis: Long = SONG_TIMEOUT_MILLIS,
        startMs: Long = 0, sampleRate: Int? = null, bitDepth: Int? = null,
        identity: SourceIdentity = SourceIdentity.read(source), holdSource: () -> AutoCloseable? = { null },
    ) {
        share(target) {
            if (Files.exists(target)) return@share
            holdSource().use {
                currentCoroutineContext().ensureActive()
                val part = Files.createTempFile(target.parent, target.fileName.toString().substringBefore('.'), ".part")
                try {
                    val process = start(source, format, bitrateKbps, channels, 0, prefetch, file = part, live = false, nice = nice, startMs = startMs, sampleRate = sampleRate, bitDepth = bitDepth)
                    val limit = timeoutMillis.takeIf { it in 1..SONG_TIMEOUT_MILLIS } ?: SONG_TIMEOUT_MILLIS
                    val exit = try {
                        withTimeoutOrNull(limit) { process.onExit().await().exitValue() }
                    } finally { process.destroyForcibly() }
                    if (exit == null) throw TimeoutException("Song conversion timed out")
                    if (exit == 0 && SourceIdentity.read(source) == identity) Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally { Files.deleteIfExists(part) }
            }
        }
    }

    /**
     * Writes to standard output, and with [file] there as well, or [live] off, only there. A FLAC names its length in
     * its header, which ffmpeg can fill in at the end of a file and never in what has already been sent.
     */
    fun start(source: Path, format: OutputFormat, bitrateKbps: Int, channels: Int?, offsetSeconds: Int, prefetch: Boolean = false,
              file: Path? = null, live: Boolean = true, nice: Boolean = false,
              startMs: Long = offsetSeconds * 1000L, sampleRate: Int? = null, bitDepth: Int? = null): Process {
        val command = buildList {
            if (nice) { add("nice"); add("-n"); add("19") }
            add(ffmpeg); add("-hide_banner"); add("-loglevel"); add("error"); add("-nostdin")
            if (startMs > 0) { add("-ss"); add("${startMs}ms") }
            addAll(AUDIO_INPUT_ARGS)
            add("-i"); add(source.toString())
            addAll(format.ffmpegArgs(bitrateKbps, channels))
            if (sampleRate != null) addAll(listOf("-ar", sampleRate.toString()))
            if (bitDepth == 16) addAll(listOf("-sample_fmt", "s16"))
            add("-f")
            when {
                file == null -> { add(format.muxer); add("-") }
                live -> {
                    val path = file.toString().replace(Regex("[\\\\'|]")) { "\\" + it.value }
                    add("tee"); add("[f=${format.muxer}]pipe:1|[f=${format.muxer}]$path")
                }
                else -> { add(format.muxer); add("-y"); add(file.toString()) }
            }
        }
        return admitted(command, foreground = !prefetch)
    }

    private fun admitted(command: List<String>, foreground: Boolean, probe: Boolean = false, output: Path? = null): Process {
        if (!foreground && !background.tryAcquire()) throw TranscodeBusyException()
        val admitted = if (foreground) slots.tryAcquire(500, TimeUnit.MILLISECONDS) else slots.tryAcquire()
        try {
            if (!admitted) throw TranscodeBusyException()
            val builder = ProcessBuilder(command)
            if (output != null) builder.redirectOutput(output.toFile())
            if (probe) builder.redirectErrorStream(true) else builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            return builder.start().also { process ->
                process.onExit().whenComplete { _, _ ->
                    slots.release()
                    if (!foreground) background.release()
                }
            }
        } catch (error: Throwable) {
            if (admitted) slots.release()
            if (!foreground) background.release()
            throw error
        }
    }
}

/**
 * The opaque `transcodeParams` a decision hands out: the track, the output format, bitrate and
 * channels, signed with the server key so a client cannot ask for an arbitrary ffmpeg command.
 */
class TranscodeParams(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "HmacSHA256")

    data class Decoded(val trackId: String, val format: OutputFormat, val bitrateKbps: Int, val channels: Int?)

    fun encode(trackId: String, format: OutputFormat, bitrateKbps: Int, channels: Int?): String {
        val payload = listOf("v1", trackId, format.name, bitrateKbps.toString(), (channels ?: 0).toString()).joinToString("|")
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return encoder.encodeToString(payload.toByteArray()) + "." + encoder.encodeToString(sign(payload)).take(22)
    }

    fun decode(token: String): Decoded? {
        val dot = token.indexOf('.')
        if (dot <= 0) return null
        val payload = runCatching { String(Base64.getUrlDecoder().decode(token.substring(0, dot))) }.getOrNull() ?: return null
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payload)).take(22)
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), token.substring(dot + 1).toByteArray())) return null
        val parts = payload.split('|')
        if (parts.size != 5 || parts[0] != "v1") return null
        val format = OutputFormat.ALL.firstOrNull { it.name == parts[2] } ?: return null
        return Decoded(parts[1], format, parts[3].toIntOrNull() ?: return null, parts[4].toIntOrNull()?.takeIf { it > 0 })
    }

    private fun sign(payload: String): ByteArray = Mac.getInstance("HmacSHA256").apply { init(keySpec) }.doFinal(payload.toByteArray())
}
