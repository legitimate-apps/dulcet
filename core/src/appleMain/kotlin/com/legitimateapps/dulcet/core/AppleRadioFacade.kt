package com.legitimateapps.dulcet.core

/**
 * One station on the Radio page (§29.4), started through [AppleRadioClient.start]. Create Station
 * makes one with [source] `artist`, [kind] `artist` and the artist's id as [id].
 */
public class AppleRadioStationDto(
    public val id: String,
    /** The bare name: an artist's, a genre's, "1990s", "Your Station". */
    public val title: String,
    /** `you`, `unheard`, `rest`, `artist`, `genre`, `decade`, or one a later server adds. */
    public val kind: String,
    public val source: String,
    public val artworkKey: String?,
    public val artistRawId: String?,
) {
    /** What Up Next calls the queue: "Gorillaz Station", "Your Station". */
    public val queueTitle: String get() = stationQueueTitle(title, kind)

    internal fun toCore() = RadioStation(id, title, kind, source, artworkKey, artistRawId)
}

public class AppleRadioSectionDto internal constructor(
    /** `yours`, `artists`, `genres`, `decades`, `moreGenres`, or one a later server adds. */
    public val id: String,
    public val title: String,
    public val stations: List<AppleRadioStationDto>,
)

/** [sections] is null when the page could not be read, or, for the cached page, never was. */
public class AppleRadioPageOutcome internal constructor(
    public val sections: List<AppleRadioSectionDto>?,
    public val errorKind: String?,
)

/** [tracks] is null when the songs could not be read; [station] is what the queue keeps, with its place. */
public class AppleStationStartOutcome internal constructor(
    public val tracks: List<AppleLibraryTrackDto>?,
    public val station: AppleQueueStationDto?,
    public val errorKind: String?,
)

/** The Radio page and a station's first songs, through the account's open reader. */
public class AppleRadioClient(private val reader: AppleLibraryReaderClient) {
    /** What this device last read, without a request. */
    public fun cachedPage(completion: (AppleRadioPageOutcome) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { AppleRadioPageOutcome(null, it) }) { session ->
            AppleRadioPageOutcome(session.radio.cachedPage()?.toApple(), null)
        }

    public fun page(completion: (AppleRadioPageOutcome) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { AppleRadioPageOutcome(null, it) }) { session ->
            try {
                AppleRadioPageOutcome(session.radio.page().toApple(), null)
            } catch (failure: LibraryRequestFailure) {
                AppleRadioPageOutcome(null, failure.error.appleLibraryKind())
            }
        }

    /** A station's first songs, and the station the queue keeps (§29.4). */
    public fun start(station: AppleRadioStationDto, count: Int, completion: (AppleStationStartOutcome) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { AppleStationStartOutcome(null, null, it) }) { session ->
            try {
                val started = session.radio.start(station.toCore(), count)
                AppleStationStartOutcome(started.songs.map(LibraryTrack::toAppleDto), started.station.toAppleDto(), null)
            } catch (failure: LibraryRequestFailure) {
                AppleStationStartOutcome(null, null, failure.error.appleLibraryKind())
            }
        }

    private fun RadioPage.toApple(): List<AppleRadioSectionDto> = sections.map { section ->
        AppleRadioSectionDto(section.id, section.title, section.stations.map {
            AppleRadioStationDto(it.id, it.title, it.kind, it.source, it.coverArt, it.artistId)
        })
    }
}
