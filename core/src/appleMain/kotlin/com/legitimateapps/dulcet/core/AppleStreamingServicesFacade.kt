package com.legitimateapps.dulcet.core

public class AppleStreamingPageOutcome internal constructor(public val page: StreamingServicesPage?, public val errorKind: String?)

public class AppleStreamingStepOutcome internal constructor(public val step: StreamingStep?, public val errorKind: String?)

public class AppleStreamingFindsOutcome internal constructor(public val finds: StreamingFinds?, public val errorKind: String?)

/** The person's streaming services, through the account's open reader. */
public class AppleStreamingServicesClient(private val reader: AppleLibraryReaderClient) {
    public fun page(completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.page() }

    public fun order(ids: List<String>, completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.order(ids) }

    public fun disconnect(id: String, completion: (AppleStreamingPageOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingPageOutcome) { it.disconnect(id) }

    public fun finds(station: String, completion: (AppleStreamingFindsOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingFindsOutcome) { it.finds(station) }

    public fun connect(service: String, completion: (AppleStreamingStepOutcome) -> Unit): AppleLibraryReaderOperation = answer(completion, ::AppleStreamingStepOutcome) { it.connect(service) }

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
