package com.legitimateapps.dulcet.ui

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import com.legitimateapps.dulcet.core.AndroidPlaybackController
import com.legitimateapps.dulcet.core.AndroidPlaybackState
import com.legitimateapps.dulcet.core.AndroidPlayingSource

/** The page whose music is playing now, and how its Play button, which reads Pause meanwhile, stops it. */
public class PlayingPage(public val source: AndroidPlayingSource, public val pause: () -> Unit)

/** The page [state] plays from; null while nothing plays, or where it came from no page. */
public fun playingPage(state: AndroidPlaybackState, playback: AndroidPlaybackController?): PlayingPage? =
    state.source?.takeIf { state.playWhenReady }?.let { from -> playback?.let { PlayingPage(from, it::pause) } }

public val LocalPlayingPage: ProvidableCompositionLocal<PlayingPage?> = compositionLocalOf { null }
