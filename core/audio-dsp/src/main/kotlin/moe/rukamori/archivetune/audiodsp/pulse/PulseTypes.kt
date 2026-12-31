package moe.rukamori.archivetune.audiodsp.pulse

import kotlin.math.ceil
import kotlin.math.max
import org.json.JSONObject

/** A frame curve made of windows (head, tail); NaN where nothing covers [t]. */
class Envelope(val segments: List<Seg>) {
    class Seg(val t0: Double, val hop: Double, val v: DoubleArray)

    fun at(t: Double): Double {
        // Later segments win: the tail overrides the head's overlap.
        for (s in segments.asReversed()) {
            val i = ((t - s.t0) / s.hop).toInt()
            if (t >= s.t0 && i < s.v.size) return s.v[i]
        }
        return Double.NaN
    }

    /** Frames of [hop] seconds over [from, to), uncovered ones as NaN. */
    fun frames(from: Double, to: Double, hop: Double = HOP): DoubleArray {
        val n = max(0, ((to - from) / hop).toInt())
        return DoubleArray(n) { at(from + it * hop) }
    }

    companion object {
        const val HOP = 0.05

        fun parse(o: JSONObject?, shift: Double): Seg? {
            o ?: return null
            val a = o.optJSONArray("v") ?: return null
            val hop = o.optDouble("hop", HOP).takeIf { it > 0.0 } ?: return null
            return Seg(o.optDouble("t0", 0.0) + shift, hop, DoubleArray(a.length()) { a.optDouble(it, Double.NaN) })
        }
    }
}

/** The Pulse engine's per-track input beside MixFeatures, on the track clock (see docs/automix-pulse-rfc.md §3). */
class PulseFeatures(val drumOnsets: DoubleArray, val rmsDb: Envelope, val rhythmDb: Envelope) {
    companion object {
        fun parse(headJson: String, tailJson: String = "", tailOffset: Double = 0.0): PulseFeatures? = runCatching {
            if (headJson.isBlank()) return null
            val head = JSONObject(headJson)
            val tail = tailJson.takeIf { it.isNotBlank() }?.let(::JSONObject)
            fun onsets(o: JSONObject, shift: Double) =
                o.optJSONArray("drumOnsets")?.let { a -> List(a.length()) { a.optDouble(it) + shift } }.orEmpty()
            fun env(name: String) = Envelope(
                listOfNotNull(Envelope.parse(head.optJSONObject(name), 0.0), Envelope.parse(tail?.optJSONObject(name), tailOffset)),
            )
            val h = onsets(head, 0.0)
            PulseFeatures(
                drumOnsets = (if (tail == null) h else h.filter { it < tailOffset } + onsets(tail, tailOffset)).toDoubleArray(),
                rmsDb = env("rmsDb"),
                rhythmDb = env("rhythmDb"),
            )
        }.getOrNull()
    }
}

/** A steady beat over one end of a song. [first] is a bar line, and every fourth [beat] from it is one. */
class BeatGrid(val first: Double, val beat: Double) {
    val bar get() = beat * BEATS_PER_BAR
    fun bar(n: Int) = first + n * bar

    /** The first bar line in the song. */
    val opening get() = ceil(-first / bar - 0.02).toInt()

    companion object { const val BEATS_PER_BAR = 4 }
}

/** A tempo map: source (track) ms → target (mix clock) ms, monotonic. Rate is d(source)/d(target). */
class TempoMap(val sourceMs: DoubleArray, val targetMs: DoubleArray) {
    init { require(sourceMs.size == targetMs.size && sourceMs.size >= 2) }

    /** Playback rate at [source] ms; 1.0 before the first point and past the last. */
    fun rateAt(source: Double): Double {
        if (source < sourceMs.first() || source >= sourceMs.last()) return 1.0
        var i = sourceMs.binarySearch(source)
        if (i < 0) i = -i - 2
        i = i.coerceIn(0, sourceMs.size - 2)
        return (sourceMs[i + 1] - sourceMs[i]) / (targetMs[i + 1] - targetMs[i])
    }

    fun targetAt(source: Double): Double = lerp(sourceMs, targetMs, source)
    fun sourceAt(target: Double): Double = lerp(targetMs, sourceMs, target)

    private fun lerp(x: DoubleArray, y: DoubleArray, v: Double): Double {
        if (v <= x.first()) return y.first() + (v - x.first())
        if (v >= x.last()) return y.last() + (v - x.last())
        var i = x.binarySearch(v)
        if (i < 0) i = -i - 2
        i = i.coerceIn(0, x.size - 2)
        return y[i] + (y[i + 1] - y[i]) * (v - x[i]) / (x[i + 1] - x[i])
    }
}

/**
 * How two songs are blended, after Apple Music AutoMix (its style number in brackets). [beats] of
 * the old song it lasts, and [pivot], the share of it after which the new song is what one hears.
 */
enum class BlendStyle(val beats: Int, val pivot: Double) {
    /** [8] The split between the two songs sweeps down from the top of the spectrum. */
    FILTER(32, 0.75),

    /** [12] The same over the middle half of twice the length: tempos further apart need the time. */
    LONG_FILTER(64, 0.625),

    /** [16] The old song is cut into its own echo, a beat long, and the new one opens up under it. */
    ECHO(16, 0.3),
}

/**
 * What the two decks play: [outStartMs]..[outEndMs] of the old song over [inStartMs]..[inEndMs] of
 * the new one, both whole bars, so the beats meet all the way. The tempo they share glides from the
 * old song's to the new one's, evenly over the blend.
 */
class PulsePlan(
    val style: BlendStyle,
    val outStartMs: Double,
    val outEndMs: Double,
    val inStartMs: Double,
    val inEndMs: Double,
    val pairId: String,
) {
    /** The speed the old song ends at; the new one starts at its inverse. */
    val ratio = (outEndMs - outStartMs) / (inEndMs - inStartMs)
    val lengthMs = (outEndMs - outStartMs) / ((1 + ratio) / 2)

    /** Track ms → ms into the blend, for each song. */
    val outTempo = glide(outStartMs, 1.0, ratio)
    val inTempo = glide(inStartMs, 1 / ratio, 1.0)

    private fun glide(from: Double, v0: Double, v1: Double): TempoMap {
        val u = DoubleArray(GLIDE_STEPS + 1) { it / GLIDE_STEPS.toDouble() }
        return TempoMap(
            DoubleArray(u.size) { from + lengthMs * (v0 * u[it] + (v1 - v0) * u[it] * u[it] / 2) },
            DoubleArray(u.size) { lengthMs * u[it] },
        )
    }

    private companion object { const val GLIDE_STEPS = 128 }
}
