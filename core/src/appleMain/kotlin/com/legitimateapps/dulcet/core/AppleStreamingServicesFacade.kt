package com.legitimateapps.dulcet.core

public class AppleStreamingPageOutcome internal constructor(public val page: StreamingServicesPage?, public val errorKind: String?)

public class AppleStreamingStepOutcome internal constructor(public val step: StreamingStep?, public val errorKind: String?)

public class AppleStreamingFindsOutcome internal constructor(public val finds: StreamingFinds?, public val errorKind: String?)

/** [keys] and [songs] stand side by side: what was found, and the song it is there. */
public class AppleStreamingSongs internal constructor(
    public val keys: List<String>, public val songs: List<AppleLibraryReaderItem>,
    public val waiting: List<String>, public val missing: List<String>, public val albumFound: Boolean?,
)

public class AppleStreamingSongsOutcome internal constructor(public val songs: AppleStreamingSongs?, public val errorKind: String?)

/** The person's streaming services, through the account's open reader. */
public class AppleStreamingServicesClient(private val reader: AppleLibraryReaderClient) {
    public fun page(completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.page() }

    public fun order(ids: List<String>, completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.order(ids) }

    public fun disconnect(id: String, completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.disconnect(id) }

    public fun finds(station: String, completion: (AppleStreamingFindsOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingFindsOutcome) { it.finds(station) }

    /** Looks for songs the library lacks, at most 25, in the order they would play. */
    public fun find(songs: List<StreamingWanted>, album: StreamingWantedAlbum?, completion: (AppleStreamingSongsOutcome) -> Unit): AppleLibraryReaderOperation =
        answer(completion, ::AppleStreamingSongsOutcome) { services ->
            services.find(songs, album).let { answer ->
                AppleStreamingSongs(answer.found.map { it.first }, answer.found.map { it.second.passing().toApple(reader.discoverProviderInstanceId) },
                    answer.waiting, answer.missing, answer.albumFound)
            }
        }

    public fun connect(service: String, app: String, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.connect(service, app) }

    public fun step(id: String, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.step(id) }

    public fun answer(id: String, answers: List<StreamingAnswer>, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.answer(id, answers) }

    public fun cancel(id: String, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.cancel(id); null }

    public fun playedElsewhere(artists: List<StreamingTaste>, songs: List<StreamingPlayed>, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.playedElsewhere(artists, songs); null }

    private fun <V, T> answer(completion: (T) -> Unit, outcome: (V?, String?) -> T, work: suspend (StreamingServicesReader) -> V?): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { outcome(null, it) }) { session ->
            try {
                outcome(work(session.streamingServices), null)
            } catch (failure: LibraryRequestFailure) {
                outcome(null, failure.error.appleLibraryKind())
            }
        }
}
