package com.legitimateapps.dulcet.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

/** A row whose newest comes in at the front, and in sight: left to itself the row would stay on the old first one. */
@Composable
public fun rememberRailState(first: Any?, rail: LazyListState = rememberLazyListState()): LazyListState {
    val shown = remember { arrayOfNulls<Any>(1) }
    SideEffect {
        if (shown[0] != null && shown[0] != first && !rail.canScrollBackward) rail.requestScrollToItem(0)
        shown[0] = first
    }
    return rail
}
