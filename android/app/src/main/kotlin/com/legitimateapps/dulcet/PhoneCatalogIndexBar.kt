package com.legitimateapps.dulcet

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.legitimateapps.dulcet.core.AndroidLibraryPublication
import com.legitimateapps.dulcet.library.CatalogIndex
import com.legitimateapps.dulcet.library.growsAtEnd
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Wraps a [LazyListState] list with an A–Z bar when [enabled] and longer than two screens. */
@Composable
internal fun IndexedListFrame(
    list: LazyListState, names: List<String>, enabled: Boolean, skipsArticle: Boolean,
    headerCount: Int = 1, publication: AndroidLibraryPublication? = null, onJump: ((String) -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val total = maxOf(names.size, publication?.total ?: 0)
    val longer by remember(list, total, headerCount) {
        derivedStateOf {
            val vp = list.layoutInfo.viewportSize.height
            if (vp <= 0 || total == 0) return@derivedStateOf false
            val visible = list.layoutInfo.visibleItemsInfo.filter { it.index >= headerCount }
            val avg = if (visible.isNotEmpty()) visible.map { it.size }.average().toFloat() else with(density) { DulcetIndexSizes.rowGuess.toPx() }
            total * avg > vp * 2f
        }
    }
    IndexedFrame(enabled && longer, names, skipsArticle, headerCount, publication, onJump,
        firstVisible = { list.firstVisibleItemIndex }, scrollTo = list::scrollToItem, content = content)
}

/** Wraps a [LazyGridState] grid with an A–Z bar when [enabled] and longer than two screens. */
@Composable
internal fun IndexedGridFrame(
    grid: LazyGridState, names: List<String>, enabled: Boolean, skipsArticle: Boolean,
    headerCount: Int = 1, publication: AndroidLibraryPublication? = null, onJump: ((String) -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val total = maxOf(names.size, publication?.total ?: 0)
    val longer by remember(grid, total, headerCount) {
        derivedStateOf {
            val vp = grid.layoutInfo.viewportSize.height
            if (vp <= 0 || total == 0) return@derivedStateOf false
            val visible = grid.layoutInfo.visibleItemsInfo.filter { it.index >= headerCount }
            val cols = visible.map { it.column }.distinct().size.coerceAtLeast(1)
            val avg = if (visible.isNotEmpty()) visible.map { it.size.height + grid.layoutInfo.mainAxisItemSpacing }.average().toFloat() else with(density) { DulcetIndexSizes.gridLineGuess.toPx() }
            ((total + cols - 1) / cols) * avg > vp * 2f
        }
    }
    IndexedFrame(enabled && longer, names, skipsArticle, headerCount, publication, onJump,
        firstVisible = { grid.firstVisibleItemIndex }, scrollTo = grid::scrollToItem, content = content)
}

@Composable
private fun IndexedFrame(
    show: Boolean, names: List<String>, skipsArticle: Boolean, headerCount: Int,
    publication: AndroidLibraryPublication?, onJump: ((String) -> Unit)?,
    firstVisible: () -> Int, scrollTo: suspend (Int) -> Unit, content: @Composable (Modifier) -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (publication != null) LaunchedEffect(publication.sequence) {
        val idx = publication.takeIf { it.anchorIsChosen }?.anchorIndex ?: return@LaunchedEffect
        if (idx in publication.items.indices) scrollTo(headerCount + idx)
    }
    Box(Modifier.fillMaxSize()) {
        content(Modifier.fillMaxSize().padding(end = if (show) DulcetIndexSizes.reserve else 0.dp))
        if (show) {
            val current by remember(names, skipsArticle, headerCount) {
                derivedStateOf { names.getOrNull((firstVisible() - headerCount).coerceAtLeast(0))?.let { CatalogIndex.letter(it, skipsArticle) } ?: "A" }
            }
            CatalogIndexBar(
                currentLetter = current,
                immediate = onJump == null || (publication?.growsAtEnd() != true && (publication?.leadingOffset ?: 0) == 0),
                onSelect = onJump ?: { letter ->
                    CatalogIndex.indexForLetter(names, letter, skipsArticle)?.let { scope.launch { scrollTo(headerCount + it) } }
                    Unit
                },
            )
        }
    }
}

/**
 * A–Z scrubber at the trailing edge of alphabetical lists on the phone. Horizontal edge swipes are
 * ignored so the system back gesture keeps working; TalkBack sees one adjustable element.
 */
@Composable
internal fun BoxScope.CatalogIndexBar(currentLetter: String, immediate: Boolean, onSelect: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val latestSelect by rememberUpdatedState(onSelect)
    val latestImmediate by rememberUpdatedState(immediate)
    var barHeightPx by remember { mutableFloatStateOf(0f) }
    var activeLetter by remember { mutableStateOf<String?>(null) }
    var fingerYPx by remember { mutableFloatStateOf(0f) }
    var lastDispatched by remember { mutableStateOf<String?>(null) }
    var pendingJump by remember { mutableStateOf<Job?>(null) }
    var dismissJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) { onDispose { pendingJump?.cancel(); dismissJob?.cancel() } }
    fun scheduleDismiss() { dismissJob?.cancel(); dismissJob = scope.launch { delay(350L); activeLetter = null } }
    fun scrubTo(y: Float) {
        val letter = CatalogIndex.letterAt(y, barHeightPx) ?: return
        fingerYPx = y.coerceIn(0f, barHeightPx); dismissJob?.cancel()
        if (activeLetter == letter) return
        activeLetter = letter
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        pendingJump?.cancel()
        if (latestImmediate) { lastDispatched = letter; latestSelect(letter) }
        else pendingJump = scope.launch { delay(120L); lastDispatched = letter; latestSelect(letter) }
    }
    fun selectImmediate(letter: String, y: Float? = null) {
        pendingJump?.cancel(); dismissJob?.cancel()
        if (y != null) fingerYPx = y.coerceIn(0f, barHeightPx)
        activeLetter = letter; lastDispatched = null
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        latestSelect(letter); scheduleDismiss()
    }
    val indexLabel = stringResource(R.string.library_letter_index)
    val shown = activeLetter ?: currentLetter
    val activeIndex = CatalogIndex.LETTERS.indexOf(shown).coerceAtLeast(0)
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = DulcetIndexSizes.edge, top = DulcetSpacing.s, bottom = DulcetSpacing.s), Alignment.CenterEnd) {
        val minRowPx = with(density) { maxOf(DulcetIndexSizes.minRow.toPx(), DulcetIndexSizes.letter.toPx() * 1.35f) }
        val letters = remember(constraints.maxHeight, minRowPx) { CatalogIndex.visibleLetters(constraints.maxHeight.toFloat(), minRowPx) }
        if (letters.isEmpty()) return@BoxWithConstraints
        activeLetter?.let { letter ->
            val bubblePx = with(density) { DulcetIndexSizes.bubble.roundToPx() }
            val topY = (fingerYPx - bubblePx / 2f).roundToInt().coerceIn(0, (barHeightPx.roundToInt() - bubblePx).coerceAtLeast(0))
            Surface(
                Modifier.align(Alignment.TopEnd).padding(end = DulcetIndexSizes.bar + DulcetSpacing.m).offset { IntOffset(0, topY) }
                    .size(DulcetIndexSizes.bubble).clearAndSetSemantics {}.testTag("library.index.bubble"),
                shape = RoundedCornerShape(DulcetIndexSizes.bubbleCorner), color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shadowElevation = DulcetIndexSizes.bubbleElevation,
            ) { Box(contentAlignment = Alignment.Center) { Text(letter, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1) } }
        }
        Column(
            Modifier.align(Alignment.CenterEnd).width(DulcetIndexSizes.bar).fillMaxHeight()
                .onSizeChanged { barHeightPx = it.height.toFloat() }
                .pointerInput(touchSlop) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val start = down.position
                        var dragging = false; var horizontal = false; var lastY = start.y
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (!horizontal) {
                                    if (dragging) {
                                        // A busy phone reports fewer moves; where the finger left is what counts.
                                        lastY = change.position.y
                                        val finalLetter = CatalogIndex.letterAt(lastY, barHeightPx) ?: activeLetter
                                        pendingJump?.cancel()
                                        if (finalLetter != null && lastDispatched != finalLetter) latestSelect(finalLetter)
                                        lastDispatched = null; scheduleDismiss()
                                    } else CatalogIndex.letterAt(lastY, barHeightPx)?.let { selectImmediate(it, lastY) }
                                }
                                break
                            }
                            val dx = abs(change.position.x - start.x); val dy = abs(change.position.y - start.y)
                            if (!dragging && !horizontal) {
                                if (dx > touchSlop && dx > dy) horizontal = true else if (dy > touchSlop) dragging = true
                            }
                            if (dragging) { change.consume(); lastY = change.position.y; scrubTo(lastY) }
                        }
                    }
                }
                .clearAndSetSemantics {
                    contentDescription = indexLabel; stateDescription = shown
                    progressBarRangeInfo = ProgressBarRangeInfo(activeIndex.toFloat(), 0f..CatalogIndex.LETTERS.lastIndex.toFloat(), CatalogIndex.LETTERS.size - 2)
                    setProgress { value ->
                        val target = value.roundToInt().coerceIn(0, CatalogIndex.LETTERS.lastIndex)
                        if (target == activeIndex) false else { selectImmediate(CatalogIndex.LETTERS[target]); true }
                    }
                }
                .testTag("library.index"),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly,
        ) {
            for (letter in letters) Text(letter, fontSize = DulcetIndexSizes.letter, lineHeight = DulcetIndexSizes.letterLine, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, maxLines = 1)
        }
    }
}
