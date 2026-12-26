package com.legitimateapps.dulcet.core

/** One station on the Radio page (§29.4), started through [AndroidRadio.start]. */
public data class AndroidRadioStation(
    val id: String,
    /** The bare name: an artist's, a genre's, "1990s", "Your Station". */
    val title: String,
    /** `you`, `discovery`, `unheard`, `rest`, `artist`, `genre`, `decade`, or one a later server adds. */
    val kind: String,
    val source: String,
    val artworkKey: String? = null,
    val artistRawId: String? = null,
) {
    /** What Up Next calls the queue: "Gorillaz Station", "Your Station". */
    val queueTitle: String get() = stationQueueTitle(title, kind)

    /** Tells the station a queue plays from the page's others. */
    val key: AndroidStationKey get() = AndroidStationKey(source, id)

    internal fun toCore() = RadioStation(id, title, kind, source, artworkKey, artistRawId)

    public companion object {
        /** The station of the artist [rawId] (Create Station, §18.5), called after [title]. */
        public fun ofArtist(rawId: String, title: String): AndroidRadioStation =
            AndroidRadioStation(rawId, title, "artist", StationSource.Artist.storageValue, artistRawId = rawId)
    }
}

public data class AndroidStationKey(val source: String, val id: String)

/** The station a queue plays, as the player and Up Next name it. */
public data class AndroidPlayingStation(val key: AndroidStationKey, val title: String)

public data class AndroidRadioSection(
    /** `yours`, `artists`, `genres`, `decades`, `moreGenres`, or one a later server adds. */
    val id: String,
    val title: String,
    val stations: List<AndroidRadioStation>,
)

/** [sections] is null when the page could not be read, or, for the cached page, never was. */
public class AndroidRadioPageOutcome internal constructor(
    public val sections: List<AndroidRadioSection>?,
    public val error: DomainError? = null,
)

/** A station's first songs, with its place after them; [AndroidPlaybackController.playStation] plays it. */
public class AndroidStationStart internal constructor(public val tracks: List<AndroidTrack>, internal val station: QueueStation) {
    public val title: String get() = station.title
}

/** [start] is null when the songs could not be read; it holds no songs when the station has none now. */
public class AndroidStationStartOutcome internal constructor(
    public val start: AndroidStationStart?,
    public val error: DomainError? = null,
)

/**
 * The Radio page and a station's first songs, through the account's open reader. Every call returns
 * at once and completes on the main thread.
 */
public class AndroidRadio(private val reader: AndroidLibraryReader) {
    public val providerInstanceId: String? get() = reader.account?.providerInstanceId

    /** What this device last read, without a request. */
    public fun cachedPage(completion: (AndroidRadioPageOutcome) -> Unit) {
        reader.operation(completion, { AndroidRadioPageOutcome(null) }) { session ->
            AndroidRadioPageOutcome(session.radio.cachedPage()?.toAndroid())
        }
    }

    public fun page(completion: (AndroidRadioPageOutcome) -> Unit) {
        reader.operation(completion, { AndroidRadioPageOutcome(null) }) { session ->
            try {
                AndroidRadioPageOutcome(session.radio.page().toAndroid())
            } catch (failure: LibraryRequestFailure) {
                AndroidRadioPageOutcome(null, failure.error)
            }
        }
    }

    /** [first] opens the station, for one made from a song. */
    public fun start(station: AndroidRadioStation, count: Int, first: AndroidTrack? = null, completion: (AndroidStationStartOutcome) -> Unit) {
        reader.operation(completion, { AndroidStationStartOutcome(null) }) { session ->
            try {
                val started = session.radio.start(station.toCore(), count)
                val songs = started.songs.map(LibraryTrack::toAndroidTrack)
                AndroidStationStartOutcome(AndroidStationStart(
                    if (first == null) songs else listOf(first) + songs.filter { it.rawId != first.rawId }, started.station))
            } catch (failure: LibraryRequestFailure) {
                AndroidStationStartOutcome(null, failure.error)
            }
        }
    }

    private fun RadioPage.toAndroid(): List<AndroidRadioSection> = sections.map { section ->
        AndroidRadioSection(section.id, section.title, section.stations.map {
            AndroidRadioStation(it.id, it.title, it.kind, it.source, it.coverArt, it.artistId)
        })
    }
}

internal fun LibraryTrack.toAndroidTrack(): AndroidTrack = AndroidTrack(
    id.providerInstanceId, id.rawId, title, credits.joinToString { it.name }, albumTitle,
    duration.inWholeMilliseconds, artworkKey, albumRawId, service, isrc,
    artistRawId = credits.firstNotNullOfOrNull { it.id?.rawId },
    trackGainDb = trackGainDb, trackPeak = trackPeak,
)
