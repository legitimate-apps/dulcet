package com.legitimateapps.dulcet.server.scan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Everything the scanner needs from one audio file, read with ffprobe. */
data class ProbedTags(
    val formatName: String,
    val duration: Double,
    val bitRateKbps: Int,
    val codec: String?,
    val sampleRate: Int?,
    val channels: Int?,
    val bitDepth: Int?,
    val hasEmbeddedArt: Boolean,
    /** Tag keys lowercased with every non-alphanumeric character removed; first value wins. */
    val tags: Map<String, String>,
    /** Embedded lyrics by language ("xxx" when the tag carries none). */
    val lyrics: Map<String, String>,
    val profile: String? = null,
) {
    fun tag(vararg keys: String): String? = keys.firstNotNullOfOrNull { tags[it]?.trim()?.takeIf(String::isNotEmpty) }
}

/** What ffprobe says is wrong with a file. When it [isLate] it said nothing: the share may have lost its request. */
class FfprobeException(message: String, val isLate: Boolean = false) : Exception(message)

/**
 * ffprobe is the tag reader: it understands every container the transcoder can play, and the
 * server needs ffmpeg anyway. One process per changed file; unchanged files are never probed.
 */
class Probe(private val ffprobe: String) {
    private val json = Json { ignoreUnknownKeys = true }

    fun probe(file: Path): ProbedTags {
        val process = ProcessBuilder(
            *(listOf(ffprobe, "-v", "error", "-hide_banner") + com.legitimateapps.dulcet.server.media.AUDIO_INPUT_ARGS +
                listOf("-print_format", "json", "-show_format", "-show_streams", file.toAbsolutePath().toString())).toTypedArray(),
        ).redirectErrorStream(false).start()
        // Its output ends when it does, so the clock runs while that is read.
        val isLate = AtomicBoolean()
        process.onExit().orTimeout(60, TimeUnit.SECONDS).whenComplete { _, late -> if (late != null) { isLate.set(true); process.destroyForcibly() } }
        val stderr = java.io.ByteArrayOutputStream()
        val drainErrors = Thread({
            process.errorStream.use { input ->
                val chunk = ByteArray(4096)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    val keep = minOf(n, 4096 - stderr.size())
                    if (keep > 0) stderr.write(chunk, 0, keep)
                }
            }
        }, "ffprobe-stderr").apply { isDaemon = true; start() }
        val output = process.inputStream.readBytes().decodeToString()
        drainErrors.join()
        val errors = stderr.toString(Charsets.UTF_8)
        if (process.waitFor() != 0) throw if (isLate.get()) FfprobeException("ffprobe timed out", isLate = true) else FfprobeException("ffprobe failed: ${errors.take(300)}")
        return parse(output, file)
    }

    /** Compressed audio packet hashes exclude editable tags, artwork and container placement. */
    fun fingerprint(file: Path, sampleRate: Int?, channels: Int?): String {
        val command = listOf(ffprobe,"-v","error","-hide_banner") + com.legitimateapps.dulcet.server.media.AUDIO_INPUT_ARGS +
            listOf("-select_streams","a:0","-show_packets","-show_data_hash","sha256","-show_entries","packet=data_hash","-of","csv=p=0",file.toAbsolutePath().toString())
        val process=ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val timeout=java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val isLate=AtomicBoolean()
        val deadline=timeout.schedule({ isLate.set(true); process.destroyForcibly() },120,TimeUnit.SECONDS)
        try {
            val digest=java.security.MessageDigest.getInstance("SHA-256")
            var count=0
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    // ffprobe can emit packet side-data columns too; hash only the actual payload digest.
                    Regex("SHA256:[0-9a-fA-F]{64}").find(line)?.value?.let { hash ->
                        digest.update(hash.lowercase().toByteArray()); count++
                    }
                }
            }
            if(process.waitFor()!=0 || count == 0) throw FfprobeException("Could not fingerprint audio packets", isLate.get())
            return "packet-sha256:$sampleRate:$channels:" + digest.digest().joinToString("") { "%02x".format(it) }
        } finally { deadline.cancel(false); timeout.shutdown(); process.destroy() }
    }

    fun parse(output: String, file: Path? = null): ProbedTags {
        val root = json.parseToJsonElement(output) as? JsonObject ?: throw FfprobeException("ffprobe printed no object")
        val format = root["format"] as? JsonObject ?: throw FfprobeException("ffprobe printed no format")
        val streams = (root["streams"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val audio = streams.firstOrNull { it.str("codec_type") == "audio" } ?: throw FfprobeException("no audio stream")
        val art = streams.any { stream ->
            stream.str("codec_type") == "video" &&
                ((stream["disposition"] as? JsonObject)?.get("attached_pic") as? JsonPrimitive)?.intOrNull == 1
        }
        val tags = LinkedHashMap<String, String>()
        val lyrics = LinkedHashMap<String, String>()
        for (container in listOf(format, audio) + streams) {
            val containerTags = container["tags"] as? JsonObject ?: continue
            for ((key, value) in containerTags) {
                val text = (value as? JsonPrimitive)?.contentOrNull ?: continue
                val lyricsLanguage = lyricsLanguage(key)
                if (lyricsLanguage != null) {
                    lyrics.putIfAbsent(lyricsLanguage, text)
                    continue
                }
                tags.putIfAbsent(normalizeKey(key), text)
            }
        }
        val duration = format.str("duration")?.toDoubleOrNull() ?: audio.str("duration")?.toDoubleOrNull() ?: 0.0
        // The audio stream's rate when ffprobe knows it. FLAC streams carry none, and the container
        // rate counts metadata (pictures, padding), so for FLAC count only the audio frames.
        val streamBits = audio.str("bit_rate")?.toLongOrNull()
            ?: file?.let(::flacAudioBytes)?.takeIf { duration > 0 }?.let { (it * 8 / duration).toLong() }
        val bitRate = (streamBits ?: format.str("bit_rate")?.toLongOrNull() ?: 0L) / 1000
        return ProbedTags(
            formatName = format.str("format_name") ?: "",
            duration = duration,
            bitRateKbps = bitRate.toInt(),
            profile = audio.str("profile"),
            codec = audio.str("codec_name"),
            sampleRate = audio.str("sample_rate")?.toIntOrNull(),
            channels = (audio["channels"] as? JsonPrimitive)?.intOrNull,
            bitDepth = audio.str("bits_per_raw_sample")?.toIntOrNull()?.takeIf { it > 0 }
                ?: (audio["bits_per_sample"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 },
            hasEmbeddedArt = art,
            tags = tags,
            lyrics = lyrics,
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        fun normalizeKey(key: String): String = key.lowercase().filter { it.isLetterOrDigit() }

        private val LYRICS_KEY = Regex("^(?:lyrics|unsyncedlyrics|unsynced lyrics|uslt)(?:[-:_ ]([A-Za-z]{3}))?$", RegexOption.IGNORE_CASE)

        fun lyricsLanguage(key: String): String? {
            val match = LYRICS_KEY.matchEntire(key.trim()) ?: return null
            return match.groupValues[1].lowercase().ifEmpty { "xxx" }
        }
    }
}

/** Bytes after a FLAC file's metadata blocks, or null when the file is not FLAC. */
internal fun flacAudioBytes(file: Path): Long? = runCatching {
    java.io.RandomAccessFile(file.toFile(), "r").use { input ->
        val magic = ByteArray(4)
        input.readFully(magic)
        if (String(magic, Charsets.ISO_8859_1) != "fLaC") return null
        while (true) {
            val header = input.readInt()
            val last = header ushr 31 == 1
            input.seek(input.filePointer + (header and 0xFFFFFF))
            if (last) break
        }
        input.length() - input.filePointer
    }
}.getOrNull()
