package com.legitimateapps.dulcet.core

import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player

/** Keeps the media session stable and single-item while gapless or overlap preloads are held. */
internal class AndroidSwitchingSessionPlayer(player: Player) : ForwardingSimpleBasePlayer(player) {
    fun switchTo(incoming: Player) { setPlayer(incoming) }
    fun refresh() { invalidateState() }

    override fun getState(): State {
        val state = super.getState()
        if (state.playlist.isEmpty()) return state
        val index = state.currentMediaItemIndex.takeIf { it in state.playlist.indices } ?: 0
        return state.buildUpon()
            .setPlaylist(listOf(state.playlist[index]))
            .setCurrentMediaItemIndex(0)
            .build()
    }
}
