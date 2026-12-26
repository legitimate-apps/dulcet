package com.legitimateapps.dulcet.core

public class AndroidStreamingPageOutcome internal constructor(public val page: StreamingServicesPage?, public val error: DomainError? = null)

public class AndroidStreamingStepOutcome internal constructor(public val step: StreamingStep?, public val error: DomainError? = null)

public class AndroidStreamingSongs internal constructor(
    public val found: Map<String, AndroidTrack>, public val missing: List<String>, public val albumFound: Boolean?,
)

public class AndroidStreamingFindsOutcome internal constructor(public val finds: StreamingFinds?, public val error: DomainError? = null)

/**
 * The person's streaming services (spec §29.11), through the account's open reader. Every call
 * returns at once and completes on the main thread; a null page or step was not read.
 */
public class AndroidStreamingServices(private val reader: AndroidLibraryReader) {
    public val providerInstanceId: String? get() = reader.account?.providerInstanceId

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

    public fun find(songs: List<StreamingWanted>, album: StreamingWantedAlbum?, completion: (AndroidStreamingSongs?) -> Unit) {
        val provider = providerInstanceId ?: return completion(null)
        read(completion, { answer: StreamingFound?, _ ->
            answer?.let {
                AndroidStreamingSongs(it.found.associate { (key, song) ->
                    key to AndroidTrack(provider, song.rawId, song.title, song.credits.joinToString { credit -> credit.name },
                        song.albumTitle, song.durationMilliseconds, song.artworkKey, song.albumRawId, song.service, song.isrc,
                        trackGainDb = song.trackGainDb, trackPeak = song.trackPeak)
                }, it.missing, it.albumFound)
            }
        }) { it.find(songs, album) }
    }

    public fun cancel(id: String): Unit = step({}) { it.cancel(id); null }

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
