package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidStationStartOutcome
import com.legitimateapps.dulcet.core.AndroidRadio
import com.legitimateapps.dulcet.core.AndroidRadioSection
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.core.AndroidStationKey
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.playback.PlaybackBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The Radio page (spec §29.4) for one [LibrarySession]. Main thread only. */
public class RadioSession internal constructor(reader: AndroidLibraryReader) : AutoCloseable {
    private val radio = AndroidRadio(reader)
    private var closed = false
    private var reads = 0
    private var lookup: Job? = null
    private val mutablePage = MutableStateFlow(Page())
    private val mutableStarting = MutableStateFlow<AndroidStationKey?>(null)

    /** [sections] is null until the page was ever read; [failed] when the last read of it did not answer. */
    public data class Page(
        val sections: List<AndroidRadioSection>? = null,
        val loading: Boolean = false,
        val failed: Boolean = false,
        val error: DomainError? = null,
    )

    public val page: StateFlow<Page> = mutablePage.asStateFlow()
    /** The station whose first songs are being read. */
    public val starting: StateFlow<AndroidStationKey?> = mutableStarting.asStateFlow()

    /** What this device last read, then the server's page where it can be reached. */
    public fun refresh(online: Boolean) {
        if (closed) return
        if (mutablePage.value.sections == null) radio.cachedPage { cached ->
            if (!closed && mutablePage.value.sections == null) mutablePage.value = mutablePage.value.copy(sections = cached.sections)
        }
        if (!online) return
        val mine = ++reads
        mutablePage.value = mutablePage.value.copy(loading = true)
        radio.page { answer ->
            if (closed || mine != reads) return@page
            mutablePage.value = Page(answer.sections ?: mutablePage.value.sections, failed = answer.sections == null, error = answer.error)
        }
    }

    /**
     * Starts [station] on [playback]. Anything chosen while its first songs are read wins over it.
     * [first] opens it, for a station made from a song. [ended] hears of a start that came to nothing.
     */
    public fun start(station: AndroidRadioStation, playback: PlaybackBinding, first: AndroidTrack? = null, ended: (RadioStartFailure) -> Unit) {
        if (closed) return
        val provider = radio.providerInstanceId ?: return
        lookup = playback.prepare(provider, first?.title ?: station.queueTitle) {
            mutableStarting.value = station.key
            val reply = CompletableDeferred<AndroidStationStartOutcome>()
            radio.start(station, FIRST_PAGE, first) { reply.complete(it) }
            val start = try { reply.await().start } finally { mutableStarting.value = null }
            when {
                start == null -> { ended(RadioStartFailure.Unread); null }
                start.tracks.isEmpty() -> { ended(RadioStartFailure.Empty); null }
                else -> { controller -> controller.playStation(start) }
            }
        }
    }

    override fun close() {
        closed = true
        if (mutableStarting.value != null) lookup?.cancel()
    }

    private companion object {
        /** The songs a station opens with; the queue asks for more with ten left. */
        const val FIRST_PAGE = 25
    }
}

public enum class RadioStartFailure { Unread, Empty }
