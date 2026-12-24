package com.legitimateapps.dulcet.tv

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.ListItemDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.legitimateapps.dulcet.library.LibrarySession
import com.legitimateapps.dulcet.shared.R as SharedR
import com.legitimateapps.dulcet.ui.DulcetIcons

/*
 * Queue editing with a remote (spec §14.1). A remote has no swipe or drag worth relying on, so each
 * edit is a named choice in a dialog — opened by a held centre key (long-Select) on the row it
 * edits, on an Up Next row or a library track row alike. The dialog is one Material surface (28 dp
 * corners, elevated colour, a strong scrim behind), its choices ListItems with icons, its
 * destructive choices in the error colour and never under the opening focus, and Cancel last. Back
 * and Cancel close it having done nothing; a choice closes it having acted, and focus returns to
 * what opened it. Add to playlist… closes it and opens the playlist chooser ([TvAddToPlaylist]).
 */

/**
 * One choice in a [TvQueueMenu]: its words, its test tag, and what it does. [icon] leads the row;
 * a [destructive] choice is drawn in the error colour and never takes the dialog's initial focus.
 */
internal class TvQueueChoice(
    val label: String,
    val tag: String,
    val icon: ImageVector? = null,
    val destructive: Boolean = false,
    val action: () -> Unit,
) {
    /** The long-standing shape: words, tag, action. */
    constructor(label: String, tag: String, action: () -> Unit) : this(label, tag, null, false, action)
}

/**
 * A dialog of [choices] under a header of [title], an optional [supporting] line and [artwork]: the
 * first non-destructive choice focused (Cancel when every choice is destructive), then Cancel,
 * `<tag>.cancel`. [tag] tags the dialog.
 */
@Composable
internal fun TvQueueMenu(tag: String, title: String, choices: List<TvQueueChoice>, cancel: String,
                         supporting: String? = null, artwork: (@Composable () -> Unit)? = null, onDismiss: () -> Unit) {
    val rows = choices + TvQueueChoice(cancel, "$tag.cancel", DulcetIcons.Close, action = onDismiss)
    val focusIndex = rows.indexOfFirst { !it.destructive }
    // The title and all action labels use the same leading slot, with or without a cover.
    val labelInset = TV_ROW_INSET + TV_MENU_LEADING_SLOT + TV_ROW_LEADING_GAP
    TvDialogShell(
        tag, onDismiss, width = TvDialogWidth.List,
        header = {
            TvDialogHeader(
                title, supporting, artwork,
                modifier = if (artwork == null) Modifier.padding(start = labelInset) else Modifier,
                artworkSize = labelInset - TvSpacing.l,
            )
        },
    ) {
        val labelHeight = with(LocalDensity.current) { MaterialTheme.typography.titleMedium.lineHeight.toDp() }
        val rowHeight = maxOf(TV_MENU_ROW_MIN, labelHeight + TvSpacing.xl)
        TvDialogList(tag, rows.map { it.tag }, rowHeight, focusIndex) { index, modifier ->
            val choice = rows[index]
            ListItem(
                scale = TvRowScale,
                selected = false,
                onClick = {
                    if (index != choices.size) onDismiss()
                    choice.action()
                },
                colors = if (choice.destructive) tvDestructiveRowColors()
                    else ListItemDefaults.colors(contentColor = MaterialTheme.colorScheme.onSurface),
                headlineContent = {
                    Text(choice.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                leadingContent = { Icon(choice.icon ?: queueChoiceIcon(choice.tag), null, Modifier.size(TV_MENU_ICON)) },
                modifier = modifier.testTag(choice.tag),
            )
        }
    }
}

/**
 * Something to add to the queue: [title] names it in the dialog, and [playNext] and [addToQueue] add
 * it, each saying so itself when the queue refuses. [toPlaylist], when given, is what Add to
 * Playlist adds (spec §18.6).
 */
internal class TvQueueAddition(
    val title: String,
    val playNext: () -> Unit,
    val addToQueue: () -> Unit,
    val toPlaylist: TvPlaylistAddition? = null,
)

/**
 * Play Next and Add to Queue for [addition], while there is one; tagged `queue.add`. With a
 * [session] and something to add to a playlist, Add to playlist… follows, and opens the playlist
 * chooser once this dialog has closed.
 */
@Composable
internal fun TvAddToUpNext(addition: TvQueueAddition?, session: LibrarySession? = null, account: com.legitimateapps.dulcet.search.SearchAccount? = null,
                           library: TvLibraryToggle? = null, onDismiss: () -> Unit) {
    // Held here rather than in the addition: the menu closes before the chooser opens.
    var choosing by remember(session) { mutableStateOf<TvPlaylistAddition?>(null) }
    if (session != null) choosing?.let { TvAddToPlaylist(session, it, account) { choosing = null } }
    if (addition == null) return
    val resources = androidx.compose.ui.platform.LocalContext.current.resources
    val toPlaylist = addition.toPlaylist?.takeIf { session != null }
    TvQueueMenu("queue.add", addition.title, listOfNotNull(
        library?.choice(resources, "queue.add.library"),
        TvQueueChoice(resources.getString(SharedR.string.queue_play_next), "queue.add.playNext",
            icon = DulcetIcons.PlaylistPlay) { addition.playNext() },
        TvQueueChoice(resources.getString(SharedR.string.queue_add_to_queue), "queue.add.addToQueue",
            icon = DulcetIcons.QueueMusic) { addition.addToQueue() },
        toPlaylist?.let { TvQueueChoice(resources.getString(R.string.tv_playlist_add), "queue.add.playlist",
            icon = DulcetIcons.PlaylistAdd) { choosing = it } },
    ), resources.getString(SharedR.string.queue_cancel), onDismiss = onDismiss)
}

/** Add to Library, or Remove from Library, as a choice in a row's menu. */
internal fun TvLibraryToggle.choice(resources: android.content.res.Resources, tag: String): TvQueueChoice = TvQueueChoice(
    resources.getString(if (added) SharedR.string.library_remove_from_library else SharedR.string.library_add_to_library), tag,
    icon = if (added) DulcetIcons.Delete else DulcetIcons.Add, destructive = added, action = toggle)

private fun queueChoiceIcon(tag: String): ImageVector = when {
    tag.contains("playNext", ignoreCase = true) -> DulcetIcons.PlaylistPlay
    tag.contains("addToQueue", ignoreCase = true) || tag.endsWith(".queue") -> DulcetIcons.QueueMusic
    tag.contains("playlist", ignoreCase = true) && !tag.contains("delete", ignoreCase = true) -> DulcetIcons.PlaylistAdd
    tag.contains("favourite", ignoreCase = true) || tag.contains("favorite", ignoreCase = true) -> DulcetIcons.Favourite
    tag.contains("download", ignoreCase = true) -> DulcetIcons.Download
    tag.contains("pin", ignoreCase = true) -> DulcetIcons.PushPin
    tag.contains("refresh", ignoreCase = true) -> DulcetIcons.Refresh
    tag.contains("remove", ignoreCase = true) || tag.contains("delete", ignoreCase = true) || tag.contains("clear", ignoreCase = true) -> DulcetIcons.Delete
    else -> DulcetIcons.Add
}
