package com.legitimateapps.dulcet.core

public class AndroidStreamingPageOutcome internal constructor(public val page: StreamingServicesPage?, public val error: DomainError? = null)

public class AndroidStreamingStepOutcome internal constructor(public val step: StreamingStep?, public val error: DomainError? = null)

/** What the services have of the songs asked for. Those in neither [songs] nor [missing] are still being looked for. */
public class AndroidStreamingSongs internal constructor(
    public val songs: Map<String, AndroidTrack>,
    public val waiting: List<String>,
    public val missing: List<String>,
    public val albumFound: Boolean?,
)

public class AndroidStreamingSongsOutcome internal constructor(public val songs: AndroidStreamingSongs?, public val error: DomainError? = null)

public class AndroidStreamingFindsOutcome internal constructor(public val finds: StreamingFinds?, public val error: DomainError? = null)

/**
 * The person's streaming services (spec §29.11), through the account's open reader. Every call
 * returns at once and completes on the main thread; a null page or step was not read.
 */
public class AndroidStreamingServices(private val reader: AndroidLibraryReader) {
    /** Nothing in [StreamingServicesPage.available] on a server that plays from no service. */
    public fun page(completion: (AndroidStreamingPageOutcome) -> Unit): Unit = page(completion) { it.page() }

    /** The first asked first. */
    public fun order(ids: List<String>, completion: (AndroidStreamingPageOutcome) -> Unit): Unit = page(completion) { it.order(ids) }

    public fun disconnect(id: String, completion: (AndroidStreamingPageOutcome) -> Unit): Unit = page(completion) { it.disconnect(id) }

    public fun connect(service: String, completion: (AndroidStreamingStepOutcome) -> Unit): Unit = step(completion) { it.connect(service) }

    public fun step(id: String, completion: (AndroidStreamingStepOutcome) -> Unit): Unit = step(completion) { it.step(id) }

    public fun answer(id: String, answers: List<StreamingAnswer>, completion: (AndroidStreamingStepOutcome) -> Unit): Unit =
        step(completion) { it.answer(id, answers) }

    /** What [station] has, or with a service would have, beside the library's songs. */
    public fun finds(station: String, completion: (AndroidStreamingFindsOutcome) -> Unit): Unit =
        read(completion, ::AndroidStreamingFindsOutcome) { it.finds(station) }

    public fun cancel(id: String): Unit = step({}) { it.cancel(id); null }

    /** Looks for songs the library lacks, at most 25, in the order they would play. */
    public fun find(songs: List<StreamingWanted>, album: StreamingWantedAlbum?, completion: (AndroidStreamingSongsOutcome) -> Unit) {
        reader.operation(completion, { AndroidStreamingSongsOutcome(null, null) }) { session ->
            try {
                val provider = session.reader.cache.serverId
                val answer = session.streamingServices.find(songs, album)
                val found = LinkedHashMap<String, AndroidTrack>(answer.found.size)
                for ((key, record) in answer.found) {
                    found.putIfAbsent(key, record.toAndroidTrack(provider))
                }
                AndroidStreamingSongsOutcome(AndroidStreamingSongs(found, answer.waiting, answer.missing, answer.albumFound), null)
            } catch (failure: LibraryRequestFailure) {
                AndroidStreamingSongsOutcome(null, failure.error)
            }
        }
    }

    private fun page(completion: (AndroidStreamingPageOutcome) -> Unit, work: suspend (StreamingServicesReader) -> StreamingServicesPage): Unit =
        read(completion, ::AndroidStreamingPageOutcome, work)

    private fun step(completion: (AndroidStreamingStepOutcome) -> Unit, work: suspend (StreamingServicesReader) -> StreamingStep?): Unit =
        read(completion, ::AndroidStreamingStepOutcome, work)

    private fun <V, T> read(completion: (T) -> Unit, outcome: (V?, DomainError?) -> T, work: suspend (StreamingServicesReader) -> V?) {
        reader.operation(completion, { outcome(null, null) }) { session ->
            try {
                outcome(work(session.streamingServices), null)
            } catch (failure: LibraryRequestFailure) {
                outcome(null, failure.error)
            }
        }
    }
}

internal fun CacheTrackRecord.toAndroidTrack(providerInstanceId: String): AndroidTrack = AndroidTrack(
    providerInstanceId = providerInstanceId,
    rawId = rawId,
    title = title,
    artist = credits.joinToString { it.name }.takeIf { it.isNotBlank() },
    album = albumTitle,
    durationMilliseconds = durationMilliseconds,
    artworkKey = artworkKey,
    albumRawId = albumRawId,
    service = service,
    isrc = isrc,
    artistRawId = credits.firstNotNullOfOrNull { it.artistRawId },
)
