package moe.rukamori.archivetune.audiodsp.pulse

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import moe.rukamori.archivetune.audiodsp.AutomixPlan
import moe.rukamori.archivetune.audiodsp.MixFeatures
import moe.rukamori.archivetune.audiodsp.MixStyle
import org.json.JSONObject

/**
 * Where two songs meet, after Apple Music AutoMix: whole bars of the one over whole bars of the
 * other, the old song's last over the new one's run-up to where it really starts.
 * See docs/automix-pulse-rfc.md §2.
 */
object PulsePlanner {
    /** What is analysed of a song at either end. */
    const val WINDOW_S = 65.0
    /** Tempos are read here, where a bar is a bar: a tracker counts some songs at half or double. */
    const val MIN_BPM = 88.0
    /** How far a downbeat may lie off the steady grid, and how many must not. */
    const val GRID_TOLERANCE_S = 0.04
    const val GRID_MIN_SHARE = 0.5
    const val GRID_MIN_BARS = 6
    /** The drums have to keep to the grid too (0 = anywhere, 1 = dead on): a ballad's do not. */
    const val DRUMS_MIN_LOCK = 0.2
    /** Apple's limits on how far apart the tempos may be, as |ln ratio|: for a plain blend, and for the long one. */
    const val TEMPO_GAP = 0.16
    const val TEMPO_GAP_LONG = 0.287
    /** Only the echo hides more than that, and not by much. */
    const val TEMPO_GAP_ECHO = 0.30
    /** Of either song, this much is left alone. */
    const val LEAVE_S = 30.0
    /** The old song's last bar is one still louder than this. */
    const val LAST_BAR_DB = -32.0
    /** ponytail: the head window is 65 s; cues past this leave too little after them to score. */
    const val MAX_ENTRY_S = 40.0
    const val CUE_BARS = 2
    const val CUE_MIN_ROOM = 0.75
    const val CUE_RISE_WEIGHT = 0.65
    const val CUE_RISE_CAP_DB = 12.0
    const val CUE_STRONG_BELOW_P90_DB = 10.0
    const val CUE_MIN_GAIN_DB = 3.0
    /** Play-out: the new song comes in once the old one's ending has dropped this far for good... */
    const val PLAY_OUT_DB = -30.0
    /** ...and this far below its own level, so a quiet song is not taken for an ending. */
    const val PLAY_OUT_BELOW_REF_DB = 15.0
    const val AUDIBLE_DB = -55.0
    const val PLAY_OUT_MIN_S = 1.0
    const val PLAY_OUT_MAX_S = 10.0
    /** Handed over this long before the file ends: a deck that reaches it stops, and shows as paused. */
    const val PLAY_OUT_END_GUARD_S = 0.3

    class Side(val mix: MixFeatures, val pulse: PulseFeatures, val durationSec: Double)

    /** [plan], or the [reason] there is none and the old song is to play out. */
    class Verdict(val plan: PulsePlan?, val reason: String? = null)

    fun plan(out: Side, inc: Side, pairId: String): Verdict {
        val og = grid(out.mix.downbeats, out.mix.outBpm, out.pulse.drumOnsets, out.durationSec - WINDOW_S, out.durationSec)
            ?: return Verdict(null, "outgoing: no steady beat")
        val ig = grid(inc.mix.downbeats, inc.mix.bpm, inc.pulse.drumOnsets, 0.0, WINDOW_S)
            ?: return Verdict(null, "incoming: no steady beat")
        // Incoming beats per outgoing one: 2 or ½ where one song counts twice as fast as the other.
        val step = doubleArrayOf(1.0, 0.5, 2.0).minBy { abs(ln(ig.beat * it / og.beat)) }
        val gap = abs(ln(ig.beat * step / og.beat))
        val styles = when {
            gap <= TEMPO_GAP -> listOf(BlendStyle.FILTER)
            gap <= TEMPO_GAP_LONG -> listOf(BlendStyle.LONG_FILTER, BlendStyle.ECHO)
            gap <= TEMPO_GAP_ECHO -> listOf(BlendStyle.ECHO)
            else -> return Verdict(null, "tempos too far apart (%.0f and %.0f)".format(60 / og.beat, 60 / ig.beat))
        }
        val last = lastBar(out, og) ?: return Verdict(null, "outgoing: ending too quiet")
        val cue = cueBar(inc, ig)
        for (style in styles) {
            val outEnd = og.bar(last)
            val outStart = outEnd - style.beats * og.beat
            // The new song lands on its cue as the old one goes; with the cue too near its opening, it starts there.
            val bars = (style.beats * step / BeatGrid.BEATS_PER_BAR).roundToInt()
            val inStart = ig.bar(if (cue - ig.opening >= CUE_MIN_ROOM * bars) max(ig.opening, cue - bars) else cue)
            val inEnd = inStart + bars * ig.bar
            if (outStart < max(LEAVE_S, out.durationSec - WINDOW_S) || inEnd > inc.durationSec - LEAVE_S) continue
            return Verdict(PulsePlan(style, outStart * 1000, outEnd * 1000, max(0.0, inStart) * 1000, inEnd * 1000, pairId))
        }
        return Verdict(null, "no room for a blend")
    }

    // ---- play-out ----

    /**
     * The songs that are not beat-mixed: the old one plays to its own end, and the new one comes in
     * from its first sound as that ending dies away, so only the dead air between them goes.
     */
    fun playOut(out: PulseFeatures?, outSec: Double, inc: PulseFeatures?): AutomixPlan {
        val from = max(0.0, outSec - 60.0)
        // An ending nobody analysed is taken as loud to the last second.
        val tail = out?.rmsDb?.takeIf { !it.at(outSec - 1.0).isNaN() }?.frames(from, outSec) ?: DoubleArray(0)
        val quiet = min(PLAY_OUT_DB, percentile(tail.filter { it > AUDIBLE_DB }.toDoubleArray(), 50.0) - PLAY_OUT_BELOW_REF_DB)
        fun after(db: Double) = tail.indexOfLast { it > db }.let { if (it < 0) outSec else min(outSec, from + (it + 1) * Envelope.HOP) }
        val end = min(after(AUDIBLE_DB), outSec - PLAY_OUT_END_GUARD_S)
        val overlap = (end - after(quiet)).coerceIn(PLAY_OUT_MIN_S, PLAY_OUT_MAX_S)
        val entry = inc?.rmsDb?.frames(0.0, MAX_ENTRY_S)?.indexOfFirst { it > AUDIBLE_DB } ?: 0
        val ms = (overlap * 1000).roundToLong()
        return AutomixPlan(
            triggerOffsetMs = ms,
            durationMs = ms,
            incomingStartMs = (max(0, entry - 1) * Envelope.HOP * 1000).roundToLong(),
            enableBassSwap = false,
            triggerAtMs = ((end - overlap) * 1000).roundToLong(),
            style = MixStyle.PLAY_OUT,
        )
    }

    // ---- the beat ----

    /**
     * The steady beat [downbeats] keep to between [from] and [to], or null when they keep to none or
     * the drums do not follow it. [bpm] says roughly how fast; the exact beat is the line through the
     * most downbeats, so a few read wrong move nothing.
     */
    fun grid(downbeats: DoubleArray, bpm: Double, drums: DoubleArray, from: Double, to: Double): BeatGrid? {
        if (bpm <= 0.0) return null
        val d = downbeats.filter { it in from..to }.sorted()
        if (d.size < GRID_MIN_BARS) return null
        var rough = 60.0 / bpm
        while (rough > 60 / MIN_BPM) rough /= 2
        while (rough <= 30 / MIN_BPM) rough *= 2
        fun fits(a: Double, beat: Double) = d.filter { abs(it - a - round((it - a) / beat) * beat) < GRID_TOLERANCE_S }
        var best = emptyList<Double>()
        var first = 0.0
        var beat = rough
        for (i in d.indices) for (j in i + 1 until d.size) {
            val k = round((d[j] - d[i]) / rough)
            if (k < 4 * BeatGrid.BEATS_PER_BAR) continue
            val b = (d[j] - d[i]) / k
            if (abs(b / rough - 1) > 0.02) continue
            val on = fits(d[i], b)
            if (on.size > best.size) { best = on; first = d[i]; beat = b }
        }
        if (best.size < GRID_MIN_BARS || best.size < GRID_MIN_SHARE * d.size) return null
        // Least squares through those that fit.
        val k = best.map { round((it - first) / beat) }
        val mk = k.average()
        val mt = best.average()
        val slope = k.indices.sumOf { (k[it] - mk) * (best[it] - mt) } / k.sumOf { (it - mk) * (it - mk) }
        val zero = mt - slope * mk
        // Bars open where most of them say.
        val (phase, agree) = k.groupingBy { it.toInt().mod(BeatGrid.BEATS_PER_BAR) }.eachCount().maxBy { it.value }
        if (agree < GRID_MIN_SHARE * k.size) return null
        val grid = BeatGrid(zero + phase * slope, slope)
        val on = drums.filter { it in from..to }
        return grid.takeIf { max(lock(on, grid, 2), lock(on, grid, 4)) >= DRUMS_MIN_LOCK }
    }

    /** How well [onsets] keep to the grid cut in [parts] to a beat: 0 spread evenly, 1 all on it. */
    private fun lock(onsets: List<Double>, g: BeatGrid, parts: Int): Double {
        if (onsets.isEmpty()) return 0.0
        val a = onsets.map { 2 * PI * (it - g.first) / g.beat * parts }
        return hypot(a.sumOf { cos(it) }, a.sumOf { sin(it) }) / a.size
    }

    // ---- where they meet ----

    /** The bar line the old song is over on: its last with sound still before it. */
    private fun lastBar(s: Side, g: BeatGrid): Int? {
        var n = floor((s.durationSec - g.first) / g.bar + 0.05).toInt()
        while (g.bar(n - 1) > s.durationSec - WINDOW_S) {
            if (mean(s.pulse.rmsDb.frames(g.bar(n - 1), g.bar(n))) >= LAST_BAR_DB) return n
            n--
        }
        return null
    }

    /** The bar the new song's drums and bass come in on, or its first cue when none stands out. */
    fun cueBar(s: Side, g: BeatGrid): Int {
        val limit = min(0.35 * s.durationSec, MAX_ENTRY_S)
        fun nearest(t: Double) = ((t - g.first) / g.bar).roundToInt()
        fun score(n: Int): Pair<Double, Double> {
            val after = mean(s.pulse.rhythmDb.frames(g.bar(n), g.bar(n + CUE_BARS)))
            val before = mean(s.pulse.rhythmDb.frames(g.bar(n - CUE_BARS), g.bar(n)))
            val rise = if (before.isNaN()) 0.0 else after - before
            return after to (after + CUE_RISE_WEIGHT * min(rise, CUE_RISE_CAP_DB))
        }
        val original = max(g.opening, s.mix.inCues.minOfOrNull { it.t }?.takeIf { it <= limit }?.let(::nearest) ?: g.opening)
        val p90 = percentile(s.pulse.rhythmDb.frames(0.0, limit + CUE_BARS * g.bar), 90.0)
        fun strong(after: Double) = after >= p90 - CUE_STRONG_BELOW_P90_DB
        val (after, value) = score(original)
        val best = (g.opening..nearest(limit)).map { it to score(it) }.filter { strong(it.second.first) }
            .maxByOrNull { it.second.second } ?: return original
        return if (value.isNaN() || !strong(after) || best.second.second - value >= CUE_MIN_GAIN_DB) best.first else original
    }

    private fun mean(v: DoubleArray): Double = v.filter { !it.isNaN() }.let { if (it.isEmpty()) Double.NaN else it.average() }

    fun percentile(v: DoubleArray, p: Double): Double {
        val s = v.filter { !it.isNaN() }.sorted()
        if (s.isEmpty()) return Double.NaN
        val x = p / 100 * (s.size - 1)
        val lo = x.toInt()
        val hi = min(lo + 1, s.size - 1)
        return s[lo] + (s[hi] - s[lo]) * (x - lo)
    }

    // ---- report ----

    fun report(v: Verdict, pairId: String, outId: String, inId: String): JSONObject = JSONObject().apply {
        put("pairId", pairId)
        put("out", outId)
        put("in", inId)
        put("reason", v.reason ?: JSONObject.NULL)
        val p = v.plan ?: return@apply
        put("style", p.style.name)
        for ((name, ms) in listOf("outStart" to p.outStartMs, "outEnd" to p.outEndMs, "inStart" to p.inStartMs, "inEnd" to p.inEndMs, "length" to p.lengthMs))
            put(name + "Ms", ms.roundToLong())
        put("tempoRatio", Math.round(p.ratio * 1000) / 1000.0)
    }
}
