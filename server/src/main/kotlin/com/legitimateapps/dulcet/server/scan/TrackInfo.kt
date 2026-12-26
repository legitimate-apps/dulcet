package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.Ids
import com.legitimateapps.dulcet.server.UNKNOWN_ALBUM
import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.fold
import java.text.Normalizer

data class Credit(val id: String, val name: String)

/** One track as the catalog stores it, derived from a probe and the file's place in the folder. */
data class TrackInfo(
    val path: String,
    val parentDir: String,
    val mtime: Long,
    val size: Long,
    val title: String,
    val sortTitle: String?,
    val album: String,
    val albumId: String,
    val artists: List<Credit>,
    val albumArtists: List<Credit>,
    val composers: List<Credit>,
    val trackNo: Int?,
    val discNo: Int?,
    val discSubtitle: String?,
    val year: Int?,
    val releaseDate: String?,
    val genres: List<String>,
    val duration: Double,
    val bitRate: Int,
    val sampleRate: Int?,
    val channels: Int?,
    val bitDepth: Int?,
    val codec: String?,
    val suffix: String,
    val contentType: String,
    val compilation: Boolean,
    val mbzTrackId: String?,
    val mbzRecordingId: String?,
    val mbzAlbumId: String?,
    val mbzArtistId: String?,
    val mbzAlbumArtistId: String?,
    /** Every MusicBrainz artist id in tag order (`;`-joined), paired with [artists] by position at scan. */
    val mbzArtistIds: String? = null,
    /** The album-artist ids likewise, paired with [albumArtists]. */
    val mbzAlbumArtistIds: String? = null,
    val hasEmbeddedArt: Boolean,
    val lyricsSidecar: String?,
    val embeddedLyrics: Map<String, String>,
    val comment: String?,
    val bpm: Int?,
    val rgTrackGain: Double?,
    val rgTrackPeak: Double?,
    val rgAlbumGain: Double?,
    val rgAlbumPeak: Double?,
    val profile: String? = null,
    val mbzReleaseGroupId: String? = null,
    val inheritsArtist: Boolean = false,
) {
    val artistDisplay: String get() = artists.joinToString(DISPLAY_JOIN) { it.name }
    val albumArtistDisplay: String get() = albumArtists.joinToString(DISPLAY_JOIN) { it.name }

    /** Kept in the original spelling to find songs from before persistent track ids. */
    fun candidateId(): String =
        if (mbzTrackId != null) Ids.of("track", "mbz", mbzTrackId)
        else {
            val legacy = mbzAlbumId?.let { releaseAlbumId(it) } ?: Ids.of("album", albumArtists.joinToString(";") { fold(it.name) }, fold(album))
            Ids.of("track", legacy, discNo?.toString(), trackNo?.toString(), fold(title))
        }

    fun searchText(): String = fold(listOf(title, album, artistDisplay, albumArtistDisplay).joinToString(" "))

    companion object {
        const val DISPLAY_JOIN = " • "

        private val spaces = Regex("\\s+")
        private val finalE = Regex("(?<=[a-z])é$")

        // Keep the familiar plain spelling of a final accented e. Elsewhere marks
        // can change the letter itself. Search still uses the much looser fold.
        private fun spelling(name: String) = Normalizer.normalize(name.trim().lowercase().replace(spaces, " "), Normalizer.Form.NFC)
        private fun artistName(name: String) = spelling(name).replace(finalE, "e")

        fun artistId(name: String): String = Ids.of("artist", artistName(name))

        internal fun credits(names: List<String>, ids: String?, first: String?, other: List<String>, otherIds: String?, otherFirst: String?): List<Credit> =
            names.mapIndexed { position, name ->
                val mbid = creditMbid(ids, first, position, names.size)
                    ?: other.indices.singleOrNull { spelling(other[it]) == spelling(name) }
                        ?.let { creditMbid(otherIds, otherFirst, it, other.size) }
                Credit(if (mbid == null) artistId(name) else "mbz:${mbid.lowercase()}", name)
            }.distinctBy { it.id }

        private val fourDigits = Regex("\\d{4}")
        private fun yearOf(date: String): Int? = fourDigits.find(date)?.value?.toInt()?.takeIf { it >= 1000 }

        /** The year a song first came out, which the files of a reissue say beside their own date. Where they name a later one, their own is right. */
        fun yearOf(tags: ProbedTags): Int? {
            fun first(vararg keys: String) = keys.firstNotNullOfOrNull { key -> tags.tag(key)?.let(::yearOf) }
            return listOfNotNull(first("originaldate", "originalyear", "tdor", "tory"), first("date", "year", "tyer", "tdrc")).minOrNull()
        }

        /** SQL: when song `t` first came out, its edition's date or only the year where that is earlier. */
        const val FIRST_OUT = "CASE WHEN t.year<CAST(substr(t.release_date,1,4) AS INTEGER) THEN CAST(t.year AS TEXT) ELSE COALESCE(t.release_date,CAST(t.year AS TEXT)) END"
        fun releaseAlbumId(release: String): String = Ids.of("album", "mbz", release)

        internal fun folderAlbumId(folder: String, title: String) = Ids.of("album", "folder", folder, title)

        internal fun inheritsArtist(tags: ProbedTags) = tags.tag("albumartists", "albumartist", "musicbrainzalbumartistid") == null

        fun namedAlbumId(artists: List<Credit>, title: String): String =
            if (artists.any { it.id.startsWith("mbz:") }) Ids.of("album", "credits", artists.joinToString(";") { it.id }, fold(title))
            else Ids.of("album", artists.joinToString(";") { artistName(it.name) }, fold(title))

        fun from(path: String, parentDir: String, fileName: String, mtime: Long, size: Long, tags: ProbedTags, lyricsSidecar: String?): TrackInfo {
            val suffix = fileName.substringAfterLast('.', "").lowercase()
            val title = tags.tag("title") ?: fileName.substringBeforeLast('.')
            val compilation = tags.tag("compilation", "cpil", "tcmp")?.let { it == "1" || it.equals("true", true) } == true
            val artistNames = splitArtists(tags.tag("artists") ?: tags.tag("artist"), artistSeparators = true)
                .ifEmpty { listOf(UNKNOWN_ARTIST) }
            val albumArtistNames = splitArtists(tags.tag("albumartists") ?: tags.tag("albumartist"), artistSeparators = false)
                .ifEmpty { if (compilation) listOf(VARIOUS_ARTISTS) else artistNames }
            val albumName = tags.tag("album") ?: UNKNOWN_ALBUM
            val mbzAlbumId = tags.tag("musicbrainzalbumid")
            val ids = mbids(tags.tag("musicbrainzartistid"))
            val albumIds = mbids(tags.tag("musicbrainzalbumartistid"))
            val artists = credits(artistNames, ids, null, albumArtistNames, albumIds, null)
            val albumArtists = credits(albumArtistNames, albumIds, null, artistNames, ids, null)
            val albumId = mbzAlbumId?.let(::releaseAlbumId) ?: if (albumName == UNKNOWN_ALBUM && albumArtistNames == listOf(UNKNOWN_ARTIST))
                folderAlbumId(parentDir, albumName) else namedAlbumId(albumArtists, albumName)
            // An empty date is written as "0001-01-01"; the next tag may know better.
            val date = listOf("date", "originaldate", "year", "tyer", "tdrc").firstNotNullOfOrNull { key -> tags.tag(key)?.takeIf { yearOf(it) != null } }
            val rg = { key: String -> tags.tag(key)?.replace(Regex("(?i)\\s*db$"), "")?.trim()?.toDoubleOrNull() }
            return TrackInfo(
                path = path,
                parentDir = parentDir,
                mtime = mtime,
                size = size,
                title = title,
                sortTitle = tags.tag("titlesort", "sorttitle"),
                album = albumName,
                albumId = albumId,
                artists = artists,
                albumArtists = albumArtists,
                composers = splitArtists(tags.tag("composer"), artistSeparators = false).distinctBy(::artistName).map { Credit(artistId(it), it) },
                trackNo = leadingInt(tags.tag("track", "tracknumber", "trck")),
                discNo = leadingInt(tags.tag("disc", "discnumber", "tpos")),
                discSubtitle = tags.tag("discsubtitle", "setsubtitle", "tsst"),
                year = yearOf(tags),
                releaseDate = date?.takeIf { Regex("\\d{4}(-\\d{2}(-\\d{2})?)?").matches(it) },
                genres = (tags.tag("genre") ?: "").split(';').map(String::trim).filter(String::isNotEmpty).distinct(),
                duration = tags.duration,
                bitRate = tags.bitRateKbps,
                sampleRate = tags.sampleRate,
                channels = tags.channels,
                bitDepth = tags.bitDepth,
                codec = tags.codec,
                profile = tags.profile,
                suffix = suffix,
                contentType = contentTypeFor(suffix),
                compilation = compilation,
                inheritsArtist = !compilation && mbzAlbumId == null && inheritsArtist(tags),
                mbzTrackId = tags.tag("musicbrainzreleasetrackid"),
                mbzRecordingId = tags.tag("musicbrainztrackid", "musicbrainzrecordingid"),
                mbzAlbumId = mbzAlbumId,
                mbzReleaseGroupId = tags.tag("musicbrainzreleasegroupid"),
                mbzArtistId = tags.tag("musicbrainzartistid")?.substringBefore(';'),
                mbzAlbumArtistId = tags.tag("musicbrainzalbumartistid")?.substringBefore(';'),
                mbzArtistIds = ids,
                mbzAlbumArtistIds = albumIds,
                hasEmbeddedArt = tags.hasEmbeddedArt,
                lyricsSidecar = lyricsSidecar,
                embeddedLyrics = tags.lyrics,
                comment = tags.tag("comment"),
                bpm = leadingInt(tags.tag("bpm", "tbpm", "tmpo")),
                rgTrackGain = rg("replaygaintrackgain"),
                rgTrackPeak = rg("replaygaintrackpeak"),
                rgAlbumGain = rg("replaygainalbumgain"),
                rgAlbumPeak = rg("replaygainalbumpeak"),
            )
        }

        private val FEATURING = Regex("\\s+(?:feat\\.|ft\\.|featuring)\\s+", RegexOption.IGNORE_CASE)

        /**
         * Splits a credit on `;` (how ffprobe joins repeated Vorbis fields and how multi-value
         * ID3v2.4 frames read). Track artists also split on "feat."; a `/` never splits, so
         * "AC/DC" stays one artist.
         */
        fun splitArtists(value: String?, artistSeparators: Boolean): List<String> {
            if (value.isNullOrBlank()) return emptyList()
            var parts = value.split(';', '\u0000').map(String::trim).filter(String::isNotEmpty)
            if (artistSeparators) parts = parts.flatMap { it.split(FEATURING) }.map(String::trim).filter(String::isNotEmpty)
            return parts
        }

        /** The ids of a multi-valued MusicBrainz artist tag, `;`-joined, or null when it holds none. */
        fun mbids(value: String?): String? = value?.split(';', '/', '\u0000')?.map(String::trim)?.filter(String::isNotEmpty)?.takeIf { it.isNotEmpty() }?.joinToString(";")

        /**
         * The id belonging to the credit at [position] of [credits]: only when the tag lists exactly one id per
         * credit, so "A feat. B" with a single id gives B none rather than A's. [legacyFirst] is a row written before
         * the full list was stored; it stays with the lead credit (position 0), as before, and no other.
         */
        fun creditMbid(ids: String?, legacyFirst: String?, position: Int, credits: Int): String? {
            // A row from before the id lists kept only the first id; it stays with the lead credit, as before, and no other.
            if (ids == null) return legacyFirst?.takeIf { position == 0 }
            val list = ids.split(';')
            return if (list.size == credits) list.getOrNull(position) else null
        }

        private fun leadingInt(value: String?): Int? = value?.trim()?.let { Regex("^\\d+").find(it)?.value?.toIntOrNull() }

        fun contentTypeFor(suffix: String): String = when (suffix.lowercase()) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a", "m4b", "mp4", "alac" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "aif", "aiff" -> "audio/aiff"
            "wma" -> "audio/x-ms-wma"
            "ape" -> "audio/x-ape"
            "wv" -> "audio/x-wavpack"
            "dsf" -> "audio/dsd"
            "mka" -> "audio/x-matroska"
            else -> "application/octet-stream"
        }

        val AUDIO_SUFFIXES = setOf("mp3", "flac", "m4a", "m4b", "mp4", "aac", "ogg", "oga", "opus", "wav", "aif", "aiff", "wma", "ape", "wv", "dsf", "mka")
    }
}
