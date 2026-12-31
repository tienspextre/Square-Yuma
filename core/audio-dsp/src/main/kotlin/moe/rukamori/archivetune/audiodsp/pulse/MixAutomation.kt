package moe.rukamori.archivetune.audiodsp.pulse

import kotlin.math.pow

/** What one deck's filter does at one moment. Cutoffs of 0 mean off. */
data class DeckMix(
    val gain: Float = 1f,
    val highPassHz: Float = 0f,
    val lowPassHz: Float = 0f,
    /** What goes into the echo, how much of the echo is heard, and the time between its repeats (0 = no echo). */
    val echoSend: Float = 0f,
    val echoLevel: Float = 0f,
    val echoMs: Float = 0f,
) {
    companion object {
        val FULL = DeckMix()
        val SILENT = DeckMix(gain = 0f)
    }
}

/**
 * Apple Music AutoMix's recipes for the two songs, on the blend's own clock. The curves are the ones
 * measured and described by the ensemble project (MIT, github.com/videogorl/ensemble): cutoffs move
 * linearly in Hz along a power curve, so the two sweeps of [BlendStyle.FILTER] meet at one falling split.
 */
object MixAutomation {
    /** The songs come in and go out over this at the ends of a filter blend, where they are all but filtered away. */
    const val EDGE_MS = 300.0
    private const val OPEN_HZ = 20_000.0

    /** [sourceMs]: the old song's own position. */
    fun outgoing(plan: PulsePlan, sourceMs: Double): DeckMix {
        val t = plan.outTempo.targetAt(sourceMs)
        if (t <= 0) return DeckMix.FULL
        if (plan.style == BlendStyle.ECHO) {
            val p = t / plan.lengthMs
            if (p >= 0.5) return DeckMix.SILENT
            return DeckMix(
                gain = if (p < 0.25) 1f else 0f,
                lowPassHz = sweep(OPEN_HZ, 3_500.0, easeOut(ramp(p, 0.125, 0.25), 2)),
                echoSend = (0.5 * ramp(p, 0.0, 0.25)).toFloat(),
                echoLevel = (1 - ramp(p, 0.375, 0.5)).toFloat(),
                echoMs = ((plan.outEndMs - plan.outStartMs) / plan.style.beats).toFloat(),
            )
        }
        val (from, length) = sweepSpan(plan)
        val p = ((t - from) / length).coerceIn(0.0, 1.0)
        return DeckMix(
            gain = ((from + length - t) / EDGE_MS).coerceIn(0.0, 1.0).toFloat(),
            lowPassHz = sweep(OPEN_HZ, 200.0, easeOut(p, 2)),
        )
    }

    /** [sourceMs]: the new song's own position. */
    fun incoming(plan: PulsePlan, sourceMs: Double): DeckMix {
        val t = plan.inTempo.targetAt(sourceMs)
        if (plan.style == BlendStyle.ECHO) {
            val p = t / plan.lengthMs
            return DeckMix(
                gain = ramp(p, 0.1875, 0.375).toFloat(),
                highPassHz = sweep(5_200.0, 0.0, easeOut(ramp(p, 0.1875, 0.4375), 2)),
            )
        }
        val (from, length) = sweepSpan(plan)
        val p = ((t - from) / length).coerceIn(0.0, 1.0)
        return DeckMix(
            gain = ((t - from) / EDGE_MS).coerceIn(0.0, 1.0).toFloat(),
            highPassHz = sweep(OPEN_HZ, 0.0, easeOut(p, 2)),
            lowPassHz = sweep(1_200.0, OPEN_HZ, p.pow(4)),
        )
    }

    /** Where in the blend the filters sweep: start and length, ms. */
    private fun sweepSpan(plan: PulsePlan): Pair<Double, Double> =
        if (plan.style == BlendStyle.LONG_FILTER) plan.lengthMs / 4 to plan.lengthMs / 2 else 0.0 to plan.lengthMs

    /** 0 before [a], 1 after [b], straight between. */
    private fun ramp(x: Double, a: Double, b: Double) = ((x - a) / (b - a)).coerceIn(0.0, 1.0)
    private fun easeOut(x: Double, power: Int) = 1 - (1 - x).pow(power)
    private fun sweep(from: Double, to: Double, p: Double) = (from + (to - from) * p).toFloat()
}
