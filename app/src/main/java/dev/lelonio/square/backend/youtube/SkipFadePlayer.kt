package dev.lelonio.square.backend.youtube

import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.lelonio.square.playback.ExoShuffleController
import dev.lelonio.square.playback.KeepsShuffle
import dev.lelonio.square.playback.ShuffleOrders.queueInsertAt
import java.util.concurrent.CopyOnWriteArraySet

/** Keeps the public queue on the main player while its outgoing audio overlaps the next song. */
@UnstableApi
class SkipFadePlayer(
    player: Player,
    private val fades: YouTubeFadeController,
    /** Zero while the listener has the setting off; see PreferencesStore. */
    private val fadeMs: () -> Int,
) : ForwardingPlayer(player), KeepsShuffle {

    private val shuffleController = ExoShuffleController()
    private val externalListeners = CopyOnWriteArraySet<Player.Listener>()

    private fun changing(change: () -> Unit) = fades.changeWith(fadeMs(), change)

    override fun addListener(listener: Player.Listener) {
        externalListeners += listener
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        externalListeners -= listener
        super.removeListener(listener)
    }

    override fun release() {
        fades.release()
        super.release()
        fades.releaseMixer()
    }

    // Hand-queued songs land after the song playing (see ShuffleOrders.queueInsertAt); ExoPlayer
    // on its own appends, which put a queued song behind the rest of the playlist or the radio.

    override fun addMediaItem(mediaItem: MediaItem) = addMediaItems(mediaItemCount, mutableListOf(mediaItem))

    override fun addMediaItems(mediaItems: MutableList<MediaItem>) = addMediaItems(mediaItemCount, mediaItems)

    override fun addMediaItem(index: Int, mediaItem: MediaItem) = addMediaItems(index, mutableListOf(mediaItem))

    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {
        val at = queueInsertAt(mediaItems, index.coerceIn(0, mediaItemCount))
        super.addMediaItems(at, mediaItems)
        exo?.let { shuffleController.onItemsAdded(it, at, mediaItems) }
    }

    override fun moveMediaItem(currentIndex: Int, newIndex: Int) =
        moveMediaItems(currentIndex, currentIndex + 1, newIndex)

    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
        super.moveMediaItems(fromIndex, toIndex, newIndex)
        shuffleController.onItemsMoved(fromIndex, toIndex, newIndex)
    }

    override fun removeMediaItem(index: Int) = removeMediaItems(index, index + 1)

    override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
        super.removeMediaItems(fromIndex, toIndex)
        shuffleController.onItemsRemoved(fromIndex, toIndex)
    }

    override fun replaceMediaItem(index: Int, mediaItem: MediaItem) =
        replaceMediaItems(index, index + 1, mutableListOf(mediaItem))

    override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: MutableList<MediaItem>) {
        super.replaceMediaItems(fromIndex, toIndex, mediaItems)
        shuffleController.onItemsReplaced(fromIndex, toIndex, mediaItems.size)
    }

    override fun clearMediaItems() {
        super.clearMediaItems()
        shuffleController.onCleared()
    }

    override fun seekToNext() = changing { super.seekToNext() }

    override fun seekToNextMediaItem() = changing { super.seekToNextMediaItem() }

    override fun seekToPrevious() = changing { super.seekToPrevious() }

    override fun seekToPreviousMediaItem() = changing { super.seekToPreviousMediaItem() }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (mediaItemIndex == currentMediaItemIndex) {
            super.seekTo(mediaItemIndex, positionMs)
        } else {
            changing { super.seekTo(mediaItemIndex, positionMs) }
        }
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (mediaItemIndex == currentMediaItemIndex) {
            super.seekToDefaultPosition(mediaItemIndex)
        } else {
            changing { super.seekToDefaultPosition(mediaItemIndex) }
        }
    }

    override fun setMediaItem(mediaItem: MediaItem) =
        changing { shuffleController.onSingleItemSet(); super.setMediaItem(mediaItem) }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) =
        changing { shuffleController.onSingleItemSet(); super.setMediaItem(mediaItem, startPositionMs) }

    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) =
        changing { shuffleController.onSingleItemSet(); super.setMediaItem(mediaItem, resetPosition) }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = changing {
        val (items, start) = shuffleController.prepareSetMediaItems(mediaItems, 0)
        if (shuffleController.enabled && items.size >= 2) {
            super.setMediaItems(items.toMutableList(), start, C.TIME_UNSET)
        } else {
            super.setMediaItems(items.toMutableList())
        }
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = changing {
        val baseIndex = if (resetPosition) 0 else currentMediaItemIndex.coerceIn(0, maxOf(0, mediaItems.lastIndex))
        val basePos = if (resetPosition) C.TIME_UNSET else currentPosition
        val (items, start) = shuffleController.prepareSetMediaItems(mediaItems, baseIndex)
        if (shuffleController.enabled && items.size >= 2) {
            super.setMediaItems(items.toMutableList(), start, basePos)
        } else {
            super.setMediaItems(items.toMutableList(), resetPosition)
        }
    }

    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) = changing {
        val (items, start) = if (shuffleController.holds(this, mediaItems)) mediaItems to startIndex
        else shuffleController.prepareSetMediaItems(mediaItems, startIndex)
        super.setMediaItems(items.toMutableList(), start, startPositionMs)
    }

    override fun getShuffleModeEnabled(): Boolean = shuffleController.enabled

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        if (shuffleModeEnabled == shuffleController.enabled) return
        val target = exo
        if (target != null) {
            if (shuffleController.setEnabled(target, shuffleModeEnabled)) shuffleChanged()
        } else {
            super.setShuffleModeEnabled(shuffleModeEnabled)
        }
    }

    override val unshuffledOrder: List<Int>? get() = shuffleController.unshuffled()

    override fun restoreShuffle(order: List<Int>) {
        shuffleController.restore(order)
        shuffleChanged()
    }

    private fun shuffleChanged() {
        val events = FlagSet.Builder().add(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED).build()
        externalListeners.forEach {
            it.onShuffleModeEnabledChanged(shuffleController.enabled)
            it.onEvents(this, Player.Events(events))
        }
    }

    private val exo get() = wrappedPlayer as? androidx.media3.exoplayer.ExoPlayer
}
