package moe.rukamori.archivetune.audiodsp.pulse

import moe.rukamori.archivetune.audiodsp.MixFeatures
import moe.rukamori.archivetune.audiodsp.MixStyle
import moe.rukamori.archivetune.audiodsp.MixStyles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PulsePlannerTest {

    private fun env(len: Double, f: (Double) -> Double) =
        Envelope(listOf(Envelope.Seg(0.0, 0.05, DoubleArray((len / 0.05).toInt()) { f(it * 0.05) })))

    /** A steady track: a bar line every four beats from [first], drums on every beat, the rhythm in from [drop] on. */
    private fun side(
        len: Double, bpm: Double, first: Double = 0.0, drop: Double = 0.0,
        misread: (Int) -> Double = { 0.0 }, drums: (Int) -> Double = { 0.0 }, rms: (Double) -> Double = { -15.0 },
    ): PulsePlanner.Side {
        val beat = 60.0 / bpm
        val beats = generateSequence(first) { it + beat }.takeWhile { it < len }.toList()
        val mix = MixFeatures(
            bpm = bpm, beatConfidence = 0.9, key = "", contentEnd = len,
            downbeats = beats.filterIndexed { i, _ -> i % 4 == 0 }.mapIndexed { i, t -> t + misread(i) }.toDoubleArray(),
            phrases = DoubleArray(0), curveT = DoubleArray(0), energy = DoubleArray(0), vocal = DoubleArray(0),
            inCues = emptyList(), outCues = emptyList(), coveredFrom = 0.0,
        )
        val pulse = PulseFeatures(
            drumOnsets = beats.mapIndexed { i, t -> t + drums(i) * beat }.toDoubleArray(),
            rmsDb = env(len, rms), rhythmDb = env(len) { if (it < drop) -50.0 else -20.0 },
        )
        return PulsePlanner.Side(mix, pulse, len)
    }

    private fun plan(out: PulsePlanner.Side, inc: PulsePlanner.Side) =
        PulsePlanner.plan(out, inc, "p").let { v -> checkNotNull(v.plan) { v.reason ?: "" } }

    @Test
    fun wholeBarsMeetBeatOnBeatAllTheWay() {
        val p = plan(side(200.3, 120.0, first = 0.3), side(240.0, 126.0, first = 0.1, drop = 40.1))
        assertEquals(BlendStyle.FILTER, p.style)
        // The old song's last eight bars.
        assertEquals(184_300.0, p.outStartMs, 1.0)
        assertEquals(200_300.0, p.outEndMs, 1.0)
        // Every beat of either is heard at the same moment as the other's.
        for (i in 0..32) {
            val o = p.outTempo.targetAt(p.outStartMs + i * 60_000 / 120.0)
            val n = p.inTempo.targetAt(p.inStartMs + i * 60_000 / 126.0)
            assertEquals("beat $i", o, n, 1.0)
        }
        // The tempo glides from the one song's own to the other's, and each plays as recorded outside the blend.
        assertEquals(1.0, p.outTempo.rateAt(p.outStartMs + 1), 0.001)
        assertEquals(1.05, p.outTempo.rateAt(p.outEndMs - 1), 0.001)
        assertEquals(1 / 1.05, p.inTempo.rateAt(p.inStartMs + 1), 0.001)
        assertEquals(1.0, p.inTempo.rateAt(p.inEndMs - 1), 0.001)
        assertEquals(1.0, p.outTempo.rateAt(p.outStartMs - 1), 0.0)
        assertEquals(1.0, p.inTempo.rateAt(p.inEndMs + 1), 0.0)
    }

    @Test
    fun theNewSongLandsOnItsDrumsAsTheOldOneGoes() {
        val out = side(200.0, 120.0)
        // In at 24 s: eight bars of run-up before it.
        plan(out, side(240.0, 120.0, drop = 24.0)).let { assertEquals(8_000.0, it.inStartMs, 1.0); assertEquals(24_000.0, it.inEndMs, 1.0) }
        // At 14 s there are seven bars: it starts at its opening. At 4 s there is hardly any run-up: on the cue itself.
        assertEquals(0.0, plan(out, side(240.0, 120.0, drop = 14.0)).inStartMs, 1.0)
        assertEquals(4_000.0, plan(out, side(240.0, 120.0, drop = 4.0)).inStartMs, 1.0)
        // The last bar with sound in it, not the silence after.
        assertEquals(190_000.0, plan(side(200.0, 120.0, rms = { if (it < 190) -15.0 else -80.0 }), out).outEndMs, 1.0)
    }

    @Test
    fun theFurtherApartTheTemposTheLongerOrTheShorterTheBlend() {
        val out = side(240.0, 120.0)
        assertEquals(BlendStyle.FILTER, plan(out, side(240.0, 140.0)).style)
        assertEquals(BlendStyle.LONG_FILTER, plan(out, side(240.0, 100.0)).style)
        assertEquals(BlendStyle.ECHO, plan(out, side(240.0, 161.0)).style)
        assertNull(PulsePlanner.plan(out, side(240.0, 165.0), "p").plan)
        // Half and double time are the same tempo.
        plan(out, side(240.0, 62.0)).let { assertEquals(BlendStyle.FILTER, it.style); assertEquals(62 / 60.0, it.ratio, 0.001) }
        plan(side(240.0, 62.0), out).let { assertEquals(BlendStyle.FILTER, it.style); assertEquals(60 / 62.0, it.ratio, 0.001) }
    }

    @Test
    fun aFewBarsReadWrongDoNotMoveTheBeat() {
        val p = plan(side(200.0, 120.0, misread = { if (it % 4 == 1) 0.17 else if (it % 5 == 2) 0.5 else 0.0 }), side(240.0, 120.0))
        assertEquals(200_000.0, p.outEndMs, 1.0)
        assertEquals(184_000.0, p.outStartMs, 1.0)
    }

    @Test
    fun withoutASteadyBeatThereIsNoBlend() {
        val steady = side(240.0, 120.0)
        val loose = side(240.0, 120.0, misread = { (it * 7 % 10) * 0.1 })
        val rubato = side(240.0, 120.0, drums = { (it * 7 % 10) * 0.1 })
        for (s in listOf(loose, rubato)) {
            assertEquals("incoming: no steady beat", PulsePlanner.plan(steady, s, "p").reason)
            assertEquals("outgoing: no steady beat", PulsePlanner.plan(s, steady, "p").reason)
        }
        val report = PulsePlanner.report(PulsePlanner.plan(steady, loose, "p"), "p", "a", "b")
        assertEquals("incoming: no steady beat", report.getString("reason"))
    }

    @Test
    fun oneSongGivesWayToTheOther() {
        for (inBpm in listOf(126.0, 100.0, 161.0)) {
            val p = plan(side(240.0, 120.0), side(240.0, inBpm))
            fun out(x: Double) = MixAutomation.outgoing(p, p.outTempo.sourceAt(x * p.lengthMs))
            fun inc(x: Double) = MixAutomation.incoming(p, p.inTempo.sourceAt(x * p.lengthMs))
            val at = p.style.name
            assertEquals(at, DeckMix.FULL, out(0.0))
            assertEquals(at, 0f, inc(0.0).gain, 0f)
            assertEquals(at, 0f, out(1.0).gain, 0f)
            assertEquals(at, 0f, out(1.1).gain, 0f)
            for (x in listOf(1.0, 1.1)) inc(x).let {
                assertEquals(at, 1f, it.gain, 0f)
                assertEquals(at, 0f, it.highPassHz, 1f)
                assertTrue(at, it.lowPassHz == 0f || it.lowPassHz >= 19_999f)
            }
        }
    }

    @Test
    fun aSongThatIsNotMixedPlaysToItsEnd() {
        fun out(rms: (Double) -> Double) = side(200.0, 120.0, rms = rms).pulse
        val inc = side(240.0, 100.0, rms = { if (it < 2.0) -90.0 else -15.0 }).pulse
        // Fades from 190 s at 5 dB a second: under -30 dB at 193 s, inaudible from 198 s on.
        val faded = PulsePlanner.playOut(out { if (it < 190) -15.0 else -15.0 - (it - 190) * 5 }, 200.0, inc)
        assertEquals(MixStyle.PLAY_OUT, faded.style)
        assertEquals(193_000.0, faded.triggerAtMs!!.toDouble(), 100.0)
        assertEquals(5_000.0, faded.durationMs.toDouble(), 150.0)
        assertEquals(1_950.0, faded.incomingStartMs.toDouble(), 51.0) // its leading silence skipped
        // Loud to the last second, then 4 s of silence: only the silence goes.
        val abrupt = PulsePlanner.playOut(out { if (it < 196) -15.0 else -90.0 }, 200.0, null)
        assertEquals(195_000.0, abrupt.triggerAtMs!!.toDouble(), 100.0)
        assertEquals(1_000L, abrupt.durationMs)
        assertEquals(0L, abrupt.incomingStartMs)
        // A quiet song is not one long ending; an ending never analysed is not guessed at.
        assertEquals(1_000L, PulsePlanner.playOut(out { -36.0 }, 200.0, inc).durationMs)
        assertEquals(298_700L, PulsePlanner.playOut(out { -15.0 }, 300.0, inc).triggerAtMs)
        // The new song opens as recorded, not faded in.
        assertEquals(1f, MixStyles.shape(MixStyle.PLAY_OUT, 0f, 0.5, 0.1, 0.0).second.gain, 0f)
    }
}
