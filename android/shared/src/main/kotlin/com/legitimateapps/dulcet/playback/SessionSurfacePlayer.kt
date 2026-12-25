package com.legitimateapps.dulcet.playback

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.legitimateapps.dulcet.core.*

/** Projects [AndroidPlaybackController]'s queue, commands and opening intent onto Media3. */
@OptIn(UnstableApi::class)
internal class SessionSurfacePlayer(
    context: Context,
    private val controller: AndroidPlaybackController,
    private val onPlayRequested: () -> Unit = {},
) : ForwardingSimpleBasePlayer(controller.sessionPlayer) {
    /** The session can answer Pause and Stop before there is even a controller to forward to. */
    class Opening(generation: Long, title: String, private val cancel: () -> Unit) : SimpleBasePlayer(Looper.getMainLooper()) {
        private val metadata = MediaMetadata.Builder().setTitle(title).build()
        private val item = MediaItemData.Builder(generation)
            .setMediaItem(MediaItem.Builder().setMediaId(generation.toString()).setMediaMetadata(metadata).build())
            .setMediaMetadata(metadata).build()

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAll(
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP,
            ).build())
            .setPlaylist(ImmutableList.of(item)).setCurrentMediaItemIndex(0)
            .setPlaybackState(Player.STATE_BUFFERING)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> =
            Futures.immediateVoidFuture().also { if (!playWhenReady) cancel() }

        override fun handleStop(): ListenableFuture<*> = Futures.immediateVoidFuture().also { cancel() }
    }

    private val appContext = context.applicationContext
    private var lastState = controller.state.value
    private var lastQueueKey: QueueKey? = null
    private var lastArtwork: ByteArray? = null
    private var windowEntries: List<AndroidQueueEntry> = emptyList()
    private var windowCurrentIndex = 0
    private var cachedPlaylist: ImmutableList<MediaItemData> = ImmutableList.of()

    private data class QueueKey(
        val entries: List<AndroidQueueEntry>,
        val currentIndex: Int,
        val seekable: Boolean,
        val durationMs: Long?,
    )

    fun sync(state: AndroidPlaybackState) {
        lastState = state
        invalidateState()
    }

    private fun ensurePlaylist(state: AndroidPlaybackState) {
        val index = if (state.queue.isEmpty()) -1 else (state.currentIndex ?: state.queue.lastIndex).coerceIn(0, state.queue.lastIndex)
        val start = if (index < 0) 0 else (index - QUEUE_BEFORE).coerceAtLeast(0)
        val slice = if (index < 0) emptyList() else state.queue.subList(start, minOf(state.queue.size, index + QUEUE_AFTER + 1))
        val wrapped = controller.sessionPlayer
        val dur = wrapped.duration.takeIf { it != C.TIME_UNSET && it >= 0 } ?: state.durationMilliseconds
        val qk = QueueKey(slice, if (index < 0) 0 else index - start, state.seekable, dur)
        val wrappedMeta = wrapped.mediaMetadata
        val artwork = wrappedMeta.artworkData
        if (qk == lastQueueKey && artwork === lastArtwork) return
        lastQueueKey = qk
        lastArtwork = artwork
        windowEntries = qk.entries
        windowCurrentIndex = qk.currentIndex
        cachedPlaylist = ImmutableList.copyOf(qk.entries.mapIndexed { i, entry ->
            val t = entry.track
            val meta = MediaMetadata.Builder()
                .setTitle(t.title.ifBlank { null }).setArtist(t.artist).setAlbumTitle(t.album)
                .setSubtitle(t.artist ?: t.album).setIsPlayable(true).setIsBrowsable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            t.durationMilliseconds?.let(meta::setDurationMs)
            SystemArtworkProvider.coverUri(appContext, t.providerInstanceId, t.artworkKey)?.let(meta::setArtworkUri)
            if (i == windowCurrentIndex && artwork != null) {
                meta.setArtworkData(artwork, wrappedMeta.artworkDataType ?: MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
            val built = meta.build()
            val durMs = if (i == windowCurrentIndex) qk.durationMs else t.durationMilliseconds
            MediaItemData.Builder(entry.queueEntryId)
                .setMediaItem(MediaItem.Builder().setMediaId(entry.queueEntryId).setMediaMetadata(built).build())
                .setMediaMetadata(built).setIsSeekable(i == windowCurrentIndex && qk.seekable)
                .setDurationUs(durMs?.takeIf { it >= 0 }?.let { it * 1_000L } ?: C.TIME_UNSET).build()
        })
    }

    override fun getState(): State {
        val base = super.getState()
        val state = lastState
        ensurePlaylist(state)
        val cmds = base.availableCommands.buildUpon().addAll(
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE, Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP,
        )
        fun gate(on: Boolean, vararg c: Int) = if (on) cmds.addAll(*c) else cmds.removeAll(*c)
        gate(state.canGoNext, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        gate(state.canGoPrevious || state.canRestart, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        gate(state.seekable, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
        gate(windowEntries.size > 1, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        gate(state.hasSession && state.station == null, Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE)

        val opening = state.hasSession && state.playWhenReady &&
            (base.playbackState == Player.STATE_IDLE || base.playbackState == Player.STATE_ENDED)
        val playlistTitle = (state.station?.title ?: state.sourceName)?.takeIf(String::isNotBlank)
        val builder = base.buildUpon().setAvailableCommands(cmds.build()).setShuffleModeEnabled(state.shuffle)
            .setRepeatMode(when (state.repeatMode) {
                AndroidRepeatMode.Off -> Player.REPEAT_MODE_OFF
                AndroidRepeatMode.All -> Player.REPEAT_MODE_ALL
                AndroidRepeatMode.One -> Player.REPEAT_MODE_ONE
            })
            .setPlaylistMetadata(playlistTitle?.let { MediaMetadata.Builder().setTitle(it).build() } ?: MediaMetadata.EMPTY)
        if (cachedPlaylist.isNotEmpty()) builder.setPlaylist(cachedPlaylist).setCurrentMediaItemIndex(windowCurrentIndex)
        if (opening) {
            builder.setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
                .setContentPositionMs(state.positionMilliseconds.coerceAtLeast(0L))
                .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        } else if (state.hasSession && state.playWhenReady && !base.playWhenReady) {
            builder.setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        } else if (state.hasSession && !state.playWhenReady && state.error == null && base.playbackState == Player.STATE_IDLE) {
            builder.setPlayerError(null).setContentPositionMs(state.positionMilliseconds.coerceAtLeast(0L))
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) onPlayRequested()
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> controller.next()
            Player.COMMAND_SEEK_TO_PREVIOUS -> controller.skipToPrevious()
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> controller.previous()
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD ->
                if (lastState.seekable) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
            else -> when {
                mediaItemIndex != C.INDEX_UNSET && mediaItemIndex != windowCurrentIndex ->
                    windowEntries.getOrNull(mediaItemIndex)?.let { controller.jumpTo(it.queueEntryId) }
                lastState.seekable -> controller.seek(if (positionMs == C.TIME_UNSET) 0L else positionMs)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> =
        Futures.immediateVoidFuture().also { if (lastState.station == null) controller.setShuffle(shuffleModeEnabled) }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> = Futures.immediateVoidFuture().also {
        if (lastState.station != null) return@also
        val target = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> AndroidRepeatMode.All
            Player.REPEAT_MODE_ONE -> AndroidRepeatMode.One
            else -> AndroidRepeatMode.Off
        }
        repeat(2) { if (controller.state.value.repeatMode != target) controller.cycleRepeatMode() }
    }

    override fun handleSetMediaItems(items: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) = Futures.immediateVoidFuture()
    override fun handleAddMediaItems(index: Int, items: MutableList<MediaItem>) = Futures.immediateVoidFuture()
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = Futures.immediateVoidFuture()
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = Futures.immediateVoidFuture()
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, items: MutableList<MediaItem>) = Futures.immediateVoidFuture()

    private companion object { const val QUEUE_BEFORE = 5; const val QUEUE_AFTER = 50 }
}
