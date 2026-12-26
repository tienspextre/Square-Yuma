package dev.lelonio.square.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A queue and where playback had got to in it. */
@Serializable
data class SavedPlayback(
    /** In the queue's *original* order, before any shuffle. */
    val tracks: List<CatalogTrack>,
    /**
     * The shuffle permutation in force, or null when not shuffled.
     *
     * Saved as a permutation rather than a boolean because re-enabling shuffle
     * on restore would draw a new random order, losing the queue the user had.
     */
    val shuffleOrder: List<Int>? = null,
    /** Index into the *current* (possibly shuffled) order. */
    val index: Int,
    val positionMs: Long,
    val repeatMode: Int = 0,
    /** The playlist or album the queue came from, when it came from one. */
    val contextUri: String? = null,
    /** Whether the queue is that context in its own order. */
    val contextOrdered: Boolean = false,
    /** What the player shows as the source: "Playlist · Estate 2025". */
    val contextLabel: String = "",
    val smartShuffle: Boolean = false,
    /** Shuffle on, for a queue saved off the Media3 timeline before that kept a [shuffleOrder]. */
    val shuffleMode: Boolean = false,
)

/**
 * Persists the playing queue so a restart resumes where the user left off.
 *
 * Deliberately never records that playback was *running*: an app that starts
 * playing music by itself when opened is worse than one that forgets. The
 * restored session is always paused, ready at the right position.
 */
class PlaybackStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /** Apart from the queue, so that the tick that moves it does not write the queue again. */
    private val place = context.applicationContext
        .getSharedPreferences(PLACE_FILE_NAME, Context.MODE_PRIVATE)

    private val json = Json { ignoreUnknownKeys = true }

    /** The queue on disk, without the place in it. */
    private var written: SavedPlayback? = null

    fun save(state: SavedPlayback) {
        if (state.tracks.isEmpty()) {
            clear()
            return
        }
        place.edit().putInt(KEY_INDEX, state.index).putLong(KEY_POSITION, state.positionMs).apply()
        // The whole queue, however long, but only when it changed: it was cut to 200
        // tracks to keep a write every few seconds small, and a longer one came back cut.
        val queue = state.copy(index = 0, positionMs = 0)
        if (queue == written) return
        written = queue
        prefs.edit().putString(KEY_STATE, json.encodeToString(SavedPlayback.serializer(), state)).apply()
    }

    fun load(): SavedPlayback? {
        val raw = prefs.getString(KEY_STATE, null) ?: return null
        return runCatching { json.decodeFromString(SavedPlayback.serializer(), raw) }
            .getOrNull()
            ?.takeIf { it.tracks.isNotEmpty() }
            ?.let {
                it.copy(index = place.getInt(KEY_INDEX, it.index), positionMs = place.getLong(KEY_POSITION, it.positionMs))
            }
    }

    fun clear() {
        written = null
        prefs.edit().remove(KEY_STATE).apply()
        place.edit().clear().apply()
    }

    private companion object {
        const val FILE_NAME = "square_playback"
        const val PLACE_FILE_NAME = "square_playback_place"
        const val KEY_STATE = "state"
        const val KEY_INDEX = "index"
        const val KEY_POSITION = "position"
    }
}
