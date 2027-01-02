package com.legitimateapps.dulcet.server.dj

import com.legitimateapps.dulcet.server.Config
import com.legitimateapps.dulcet.server.v1.ApiProblem
import com.legitimateapps.dulcet.server.v1.j
import io.ktor.utils.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.FileTime
import kotlinx.serialization.json.*

internal class DjFiles(config: Config) {
    private val folder = config.dataFolder.resolve("cache/dj")
    private val limit = (config.djCacheGb * 1024 * 1024 * 1024).toLong()

    fun start() {
        if (Files.isDirectory(folder)) Files.newDirectoryStream(folder, "*.part").use { parts ->
            parts.forEach { Files.deleteIfExists(it) }
        }
    }

    private fun pair(id: String): Neighbours? {
        if (!valid.matches(id) || !Files.isRegularFile(folder.resolve("$id.flac"))) return null
        return runCatching {
            val data = Json.parseToJsonElement(Files.readString(folder.resolve("$id.json"))).jsonObject
            Neighbours(data.getValue("from").jsonPrimitive.content, data.getValue("to").jsonPrimitive.content)
        }.getOrNull()
    }

    @Synchronized fun has(id: String, songs: Neighbours) = pair(id) == songs

    @Synchronized fun use(id: String, to: String, readable: (String) -> Boolean): Path? {
        val songs = pair(id) ?: return null
        if (songs.to != to || !readable(to) || !readable(songs.from)) return null
        // Touch the description so the audio keeps its ETag and its transcodes.
        Files.setLastModifiedTime(folder.resolve("$id.json"), FileTime.fromMillis(System.currentTimeMillis()))
        return folder.resolve("$id.flac")
    }

    suspend fun put(id: String, songs: Neighbours, input: ByteReadChannel, allowed: () -> Unit): Boolean {
        require(valid.matches(id))
        Files.createDirectories(folder)
        val part = Files.createTempFile(folder, id, ".part")
        try {
            Files.newOutputStream(part).use { out ->
                var total = 0
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (total + count > MAX_BYTES) throw ApiProblem(413, "invalid-request")
                    for (i in 0 until minOf(count, signature.size - total)) {
                        if (buffer[i] != signature[total + i]) throw ApiProblem(400, "invalid-request", "Expected FLAC")
                    }
                    out.write(buffer, 0, count)
                    total += count
                }
                if (total < signature.size) throw ApiProblem(400, "invalid-request", "Expected FLAC")
            }
            allowed()
            return publish(id, songs, part)
        } finally {
            Files.deleteIfExists(part)
        }
    }

    @Synchronized private fun publish(id: String, songs: Neighbours, part: Path): Boolean {
        pair(id)?.let {
            if (it != songs) throw ApiProblem(400, "invalid-request", "File belongs to another pair")
            return false
        }
        val info = folder.resolve("$id.json")
        val temporary = folder.resolve("$id.json.part")
        try {
            Files.writeString(temporary, j("from" to songs.from, "to" to songs.to).toString())
            Files.deleteIfExists(info)
            Files.move(part, folder.resolve("$id.flac"), ATOMIC_MOVE)
            Files.move(temporary, info, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
        trim()
        return true
    }

    private fun trim() {
        val cutoff = System.currentTimeMillis() - 6 * 60 * 60 * 1000L
        var bytes = 0L
        val old = mutableMapOf<Path, Long>()
        Files.newDirectoryStream(folder, "*.flac").use { files ->
            for (file in files) {
                val id = file.fileName.toString().removeSuffix(".flac")
                if (!valid.matches(id)) continue
                bytes += Files.size(file)
                val info = folder.resolve("$id.json")
                val used = Files.getLastModifiedTime(if (Files.exists(info)) info else file).toMillis()
                if (used <= cutoff) old[file] = used
            }
        }
        if (bytes <= limit) return
        for (file in old.keys.sortedBy { old[it] }) {
            bytes -= Files.size(file)
            Files.delete(file)
            Files.deleteIfExists(folder.resolve(file.fileName.toString().removeSuffix(".flac") + ".json"))
            if (bytes <= limit) break
        }
    }

    companion object {
        val valid = Regex("[a-z0-9]{12,64}")
        const val MAX_BYTES = 400 * 1024 * 1024
        private val signature = "fLaC".toByteArray()
    }
}
