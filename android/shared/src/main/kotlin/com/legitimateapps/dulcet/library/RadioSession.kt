package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidRadio
import com.legitimateapps.dulcet.core.AndroidRadioSection
import com.legitimateapps.dulcet.core.AndroidRadioStation
import com.legitimateapps.dulcet.core.AndroidStationKey
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.playback.PlaybackBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The Radio page (spec §29.4) for one [LibrarySession]. Main thread only. */
public class RadioSession internal constructor(reader: AndroidLibraryReader) : AutoCloseable {
    private val radio = AndroidRadio(reader)
    private var closed = false
    private var reads = 0
    private var starts = 0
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
     * [ended] hears of a start that came to nothing.
     */
    public fun start(station: AndroidRadioStation, playback: PlaybackBinding, ended: (RadioStartFailure) -> Unit) {
        if (closed) return
        val mine = ++starts
        val choice = playback.choices
        mutableStarting.value = station.key
        radio.start(station, FIRST_PAGE) { outcome ->
            if (closed || mine != starts) return@start
            mutableStarting.value = null
            if (playback.choices != choice) return@start
            val start = outcome.start
            when {
                start == null -> ended(RadioStartFailure.Unread)
                start.tracks.isEmpty() -> ended(RadioStartFailure.Empty)
                else -> playback.play { it.playStation(start) }
            }
        }
    }

    override fun close() { closed = true }

    private companion object {
        /** The songs a station opens with; the queue asks for more with ten left. */
        const val FIRST_PAGE = 25
    }
}

public enum class RadioStartFailure { Unread, Empty }

/** From 0 to 1. A name keeps its color on every device, matching the Apple apps. */
public fun stationHue(kind: String, title: String): Float = when (kind) {
    "you" -> .97f
    "discovery" -> .61f
    "unheard" -> .72f
    "rest" -> .08f
    else -> {
        var hash = 2166136261u
        for (byte in title.lowercase().encodeToByteArray()) hash = (hash xor byte.toUByte().toUInt()) * 16777619u
        (hash % 360u).toInt() / 360f
    }
}
