package moe.rukamori.archivetune.audiodsp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import moe.rukamori.archivetune.audiodsp.pulse.DeckMix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DjFilterMixTest {
    private val rate = 44100

    /** [n] frames of [wave], stereo 16-bit in FLAC-sized packets, starting [fromMs] into the song; one channel back. */
    private fun run(n: Int, fromMs: Long, wave: (Int) -> Double, mix: ((Double) -> DeckMix)?): DoubleArray {
        val p = DjFilterAudioProcessor()
        p.mix = mix
        p.reset() // the old song's reset may come after the mix is set: it must not take it along
        p.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata(fromMs * 1000))
        val out = ArrayList<Double>()
        for (i in 0 until n step 4608) {
            val m = minOf(4608, n - i)
            val b = ByteBuffer.allocateDirect(m * 4).order(ByteOrder.nativeOrder())
            for (k in 0 until m) repeat(2) { b.putShort((wave(i + k) * 32767).toInt().toShort()) }
            b.flip()
            p.queueInput(b)
            val o = p.output.order(ByteOrder.nativeOrder())
            while (o.hasRemaining()) { out += o.short / 32768.0; o.short }
        }
        return out.toDoubleArray()
    }

    private fun tone(hz: Double, a: Double = 0.4) = { i: Int -> a * sin(2 * PI * hz * i / rate) }
    private fun DoubleArray.rms(fromSec: Double, toSec: Double) =
        slice((fromSec * rate).toInt() until (toSec * rate).toInt()).let { v -> sqrt(v.sumOf { it * it } / v.size) }

    @Test
    fun withoutAMixTheSongIsUntouched() {
        val t = tone(1000.0)
        for (mix in listOf(null, { _: Double -> DeckMix.FULL })) {
            val out = run(rate, 0, t, mix)
            for (i in out.indices) assertEquals(t(i), out[i], 1e-4)
        }
    }

    @Test
    fun theMixFollowsTheSongsOwnPosition() {
        // Silent until 60.5 s, then only its bass until 61 s, then all of it.
        val mix = { ms: Double ->
            if (ms <= 60_500) DeckMix.SILENT else if (ms <= 61_000) DeckMix(lowPassHz = 200f) else DeckMix.FULL
        }
        val high = run(2 * rate, 60_000, tone(5000.0), mix)
        assertTrue("silent from the very first sample", high.take(rate * 48 / 100).all { it == 0.0 })
        assertTrue(high.rms(0.6, 0.98) < 0.01)
        assertEquals(0.4 / sqrt(2.0), high.rms(1.05, 2.0), 0.01)
        assertEquals(0.4 / sqrt(2.0), run(2 * rate, 60_000, tone(40.0), mix).rms(0.6, 0.98), 0.02)
    }

    @Test
    fun aFilterComingOnOrGoingOffDoesNotClick() {
        // Where a sweep ends the high-pass is still at 30 Hz, and turns a bass note by a quarter.
        val out = run(rate, 0, tone(50.0, 0.8)) { DeckMix(highPassHz = if (it in 300.0..600.0) 31f else 0f) }
        val steepest = 0.8 * 2 * PI * 50 / rate
        assertTrue(out.asList().zipWithNext { a, b -> abs(a - b) }.max() < 2 * steepest)
    }

    @Test
    fun theEchoRepeatsWhatWasSentAndDiesAway() {
        val burst = { i: Int -> if (i < rate / 10) tone(1000.0)(i) else 0.0 }
        val out = run(2 * rate, 0, burst) { DeckMix(echoSend = 0.5f, echoLevel = 1f, echoMs = 500f) }
        val dry = out.rms(0.0, 0.1)
        assertEquals(0.5, out.rms(0.5, 0.6) / dry, 0.02)
        assertEquals(0.3, out.rms(1.0, 1.1) / dry, 0.02)
        assertTrue(out.rms(0.7, 0.9) < 1e-3)
    }
}
