package dev.lelonio.square.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import moe.rukamori.archivetune.audiodsp.pulse.TempoMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The stretcher coming on mid-song, as Automix starts to bend the tempo, must not be heard: it used
 * to leave 220 ms of silence there. Needs a host build of libspotstretch on java.library.path
 * (app/src/main/cpp/stretch.cpp with native-dsp/bungee); skipped without one.
 */
class StretchEngageTest {

    private class Run(val rate: Int, val packet: Int) {
        val p = BungeeAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        val out = ArrayList<Short>()
        var fed = 0

        /** The most a sink would run short by, fed at twice the speed it plays. */
        var starved = 0
        private var dry = 0

        fun feed(seconds: Double) {
            val until = fed + (seconds * rate).toInt()
            while (fed < until) {
                val b = ByteBuffer.allocateDirect(packet * 4).order(ByteOrder.nativeOrder())
                repeat(packet) { i ->
                    val s = (10000 * sin(2 * PI * 220 * (fed + i) / rate)).roundToInt().toShort()
                    b.putShort(s).putShort(s)
                }
                b.flip()
                p.queueInput(b)
                fed += packet
                val got = take()
                dry = (dry + packet / 2 - got).coerceAtLeast(0)
                starved = maxOf(starved, dry)
            }
        }

        fun take(): Int {
            val o = p.output.order(ByteOrder.nativeOrder()).asShortBuffer()
            val n = o.remaining() / 2
            while (o.hasRemaining()) { out += o.get(); o.get() }
            return n
        }
    }

    /** 1.0 up to [fromMs], easing to 1.05 over 3 s, then held. */
    private fun bend(fromMs: Double): TempoMap {
        val src = arrayListOf(fromMs)
        val tgt = arrayListOf(fromMs)
        for (k in 1..16) { src += src.last() + 187.5 * (1 + 0.05 * (k - 0.5) / 16); tgt += tgt.last() + 187.5 }
        src += src.last() + 30_000 * 1.05
        tgt += tgt.last() + 30_000
        return TempoMap(src.toDoubleArray(), tgt.toDoubleArray())
    }

    @Test
    fun comingOnMidSongIsNotHeard() {
        assumeTrue(runCatching { System.loadLibrary("spotstretch") }.isSuccess)
        for (rate in listOf(32000, 44100, 48000, 96000)) for (packet in listOf(1024, 4608)) {
            val r = Run(rate, packet)
            r.p.schedule = bend(2000.0)
            r.feed(7.0)
            val at = "$rate Hz, packets of $packet"
            val rms = r.out.chunked(rate / 100).dropLast(1).map { w -> sqrt(w.sumOf { it.toDouble() * it } / w.size) }
            assertTrue("$at: a hole of ${rms.count { it < 5000 } * 10} ms", rms.all { it > 5000 })
            val steepest = 10000 * 2 * PI * 220 / rate
            val step = r.out.zipWithNext { a, b -> abs(a - b) }.max()
            assertTrue("$at: a click of $step over $steepest", step < 2 * steepest)
            assertTrue("$at: the sink ran ${r.starved} frames short", r.starved < rate / 10 + packet)
            // The clock names what is heard: the song's own frames behind what came out.
            val heard = r.p.schedule!!.sourceAt(r.out.size * 1000.0 / rate) * rate / 1000
            assertEquals(at, heard, r.p.playout.mediaFrames(r.out.size.toLong())!!.toDouble(), rate / 200.0)
        }
    }

    @Test
    fun whatWasReadAheadIsPlayedWhenTheMixNeverComes() {
        for (callOff in listOf(true, false)) {
            val r = Run(44100, 1024)
            r.p.schedule = bend(60_000.0)
            r.feed(2.0)
            assertTrue("nothing read ahead", r.out.size < r.fed)
            if (callOff) { r.p.schedule = null; r.feed(0.1) } else { r.p.queueEndOfStream(); r.take() }
            assertEquals(r.fed, r.out.size)
            assertTrue(r.out.withIndex().all { (i, s) -> s == (10000 * sin(2 * PI * 220 * i / 44100)).roundToInt().toShort() })
        }
    }
}
