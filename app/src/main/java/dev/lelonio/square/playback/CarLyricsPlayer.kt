package dev.lelonio.square.playback

import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The line being sung, in the slot Android Auto shows under the title.
 *
 * Beside the map, Auto draws its own now-playing card and reads nothing but the
 * session's metadata; the app has no way to draw lyrics there itself. So while
 * the phone is in the car the artist line carries the current lyric instead, and
 * the moment [line] goes back to null the real artist returns. The players behind
 * this are untouched: MotoSyncBridge and the queue still see the true metadata.
 *
 * ponytail: the artist slot because every Auto surface shows it. If Auto turns out
 * to honour the display subtitle on its own, drop the artist override and keep the
 * subtitle, so the phone's notification stops showing lyrics as the artist.
 */
@UnstableApi
class CarLyricsPlayer(player: Player) : ForwardingPlayer(player) {

    /** The session's listeners, kept to tell them about a metadata change the player never made. */
    private val listeners = CopyOnWriteArraySet<Player.Listener>()

    /** The lyric to show, or null for the track's own metadata. Main thread only. */
    var line: String? = null
        set(value) {
            if (field == value) return
            field = value
            val metadata = mediaMetadata
            val events = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build())
            listeners.forEach {
                it.onMediaMetadataChanged(metadata)
                it.onEvents(this, events)
            }
        }

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        listeners += listener
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        listeners -= listener
    }

    override fun getMediaMetadata(): MediaMetadata {
        val base = super.getMediaMetadata()
        val text = line ?: return base
        return base.buildUpon().setArtist(text).setSubtitle(text).build()
    }
}
