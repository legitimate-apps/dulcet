package com.legitimateapps.dulcet

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.icu.text.ListFormatter
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.legitimateapps.dulcet.core.AndroidTrack
import com.legitimateapps.dulcet.core.CreditRole
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.playback.SystemArtworkProvider
import com.legitimateapps.dulcet.ui.DulcetIcons
import kotlin.math.roundToInt

internal val SearchResultItem.artistNames get() = credits.filter { it.role == CreditRole.Artist }.map { it.name }

internal fun songToShare(title: String?, artists: List<String>, album: String?, milliseconds: Long?, rawId: String): SongLink? =
    SongLink.of(title.orEmpty(), artists, album, milliseconds?.let { (it / 1000.0).roundToInt() }, rawId)

internal fun AndroidTrack.songToShare(): SongLink? =
    if (service == null) songToShare(title, listOfNotNull(artist), album, durationMilliseconds, rawId) else null

@Composable
internal fun ShareSongItem(tag: String, song: SongLink?, artworkKey: String?, close: () -> Unit) {
    if (song == null) return
    val context = LocalContext.current
    val account = LocalAccountActions.current?.activeServerId
    PhoneMenuItem(
        text = { Text(stringResource(R.string.share_song)) },
        leadingIcon = { Icon(DulcetIcons.Share, null) },
        onClick = { close(); context.shareSong(song, account, artworkKey) },
        modifier = Modifier.testTag("$tag.share"),
    )
}

internal fun Context.shareSong(song: SongLink, account: String?, artworkKey: String?) {
    val preview = if (song.artists.isEmpty()) song.title
        else getString(R.string.song_share_title, song.title, ListFormatter.getInstance().format(song.artists))
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, song.url(development = packageName.endsWith(".dev")))
        putExtra(Intent.EXTRA_TITLE, preview)
        putExtra(Intent.EXTRA_SUBJECT, preview)
        SystemArtworkProvider.previewUri(this@shareSong, account, artworkKey)?.let {
            clipData = ClipData.newRawUri(preview, it)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    startActivity(Intent.createChooser(send, null))
}
