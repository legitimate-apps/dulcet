package com.legitimateapps.dulcet.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether a playing song is short of sound and wants the line to itself. Songs that load by
 * themselves stand back meanwhile (spec §14.5): on a 100 kbit/s line a single one of them made a
 * song that otherwise played through stop every six seconds (measured 2026-12-25).
 */
internal object AndroidSongLine {
    private val players = mutableSetOf<Any>()
    private val mutableIsNeeded = MutableStateFlow(false)
    val isNeeded: StateFlow<Boolean> = mutableIsNeeded.asStateFlow()

    @Synchronized fun set(player: Any, needsLine: Boolean) {
        if (needsLine) players += player else players -= player
        mutableIsNeeded.value = players.isNotEmpty()
    }

    @Synchronized fun isNeededBy(player: Any): Boolean = player in players
}
