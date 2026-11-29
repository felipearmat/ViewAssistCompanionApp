package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class MeasureTest {
    private val rate = 16000

    @Test
    fun sweepGivesTheDelayAndAFlatResponseForAFlatSystem() {
        val sw = Measure.sweep(rate, 60.0, 7000.0, 2.0)
        val inv = Measure.inverseSweep(sw, 60.0, 7000.0)
        val start = rate / 10
        val delay = rate * 52 / 100
        val rnd = Random(1)
        val rec = DoubleArray(start + delay + sw.size + rate) { i ->
            val j = i - start - delay
            (if (j in sw.indices) 0.3 * sw[j] else 0.0) + (rnd.nextDouble() - 0.5) * 0.01
        }
        val r = Measure.analyseSweep(rec, inv, rate, start, rate * 9 / 10)
        assertEquals(delay, r.latencySamples)
        assertTrue((r.irSnrDb ?: 0f) > 40f)
        val bands = assertNotNullAndGet(r.bandsDb)
        for (fc in listOf(250, 500, 1000, 2000, 4000)) assertEquals("band $fc", 0f, bands[fc]!!, 1.5f)
    }

    @Test
    fun aSweepNobodyHeardHasNoLatency() {
        val sw = Measure.sweep(rate, 60.0, 7000.0, 2.0)
        val inv = Measure.inverseSweep(sw, 60.0, 7000.0)
        val rnd = Random(2)
        val rec = DoubleArray(rate * 4) { (rnd.nextDouble() - 0.5) * 0.01 }
        assertNull(Measure.analyseSweep(rec, inv, rate, 0, rate * 9 / 10).latencySamples)
    }

    @Test
    fun kWeightedLoudnessIsTheSameAtEveryRate() {
        for (r in listOf(16000, 48000)) {
            val l = Measure.Loudness(r)
            l.add(DoubleArray(r * 2) { sin(2 * PI * 1000 * it / r) })
            assertEquals("rate $r", -3.3f, l.loudness!!, 0.3f)
            assertEquals(2f, l.seconds, 0.01f)
        }
    }

    @Test
    fun bestLagFindsTheDelay() {
        val rnd = Random(3)
        val x = DoubleArray(rate) { rnd.nextDouble() - 0.5 }
        val lag = 4321
        val y = DoubleArray(rate + lag) { i -> if (i >= lag) 0.5 * x[i - lag] else 0.0 }
        val r = Measure.bestLag(x, y, rate)
        assertNotNull(r)
        assertEquals(lag, r!!.first)
        assertTrue(r.second > Measure.MIN_PEAK_RATIO)
    }

    @Test
    fun noiseAloneIsNoDelay() {
        val rnd = Random(4)
        val x = DoubleArray(rate * 3) { rnd.nextDouble() - 0.5 }
        val y = DoubleArray(rate * 3) { rnd.nextDouble() - 0.5 }
        val r = Measure.bestLag(x, y, rate * 9 / 10)
        assertNotNull(r)
        assertTrue("ratio ${r!!.second}", r.second < Measure.MIN_PEAK_RATIO)
    }

    @Test
    fun digitalLayerVolumeFollowsTheStep() {
        assertEquals(1f, LayerVolume.gainFor(15, 15, 3f), 1e-4f)
        assertEquals(0f, LayerVolume.gainFor(0, 15, 3f), 1e-6f)
        // 5 steps below the top at 3 dB each = -15 dB.
        assertEquals(0.1778f, LayerVolume.gainFor(10, 15, 3f), 1e-3f)
        // A step above the top counts as the top.
        assertEquals(1f, LayerVolume.gainFor(20, 15, 3f), 1e-4f)
    }

    @Test
    fun voiceEqIsLimitedAndNormalised() {
        assertEquals("125:-12,250:0,500:0,1000:0,2000:6,4000:1.5", VoiceEq.normalise("125:-20, 2000:+9, 4000:1.5, 300:4"))
        assertEquals("", VoiceEq.normalise(""))
        assertEquals("", VoiceEq.normalise("125:0,250:0"))
        assertNull(VoiceEq.parse("lixo"))
    }

    @Test
    fun theReferenceIsHeldBackByTheDelay() {
        val rendered = mutableListOf<Short>()
        val p = WebRtcMicProcessor({ _, _ -> 0 }, {}, { s, _ -> rendered.add(s[0]); 0 }, useEchoReference = false)
        p.delayOverrideMs = 30
        for (i in 1..5) p.render(ShortArray(WebRtcMicProcessor.FRAME_SAMPLES) { i.toShort() })
        // 30 ms = 3 frames held: only the first two have gone in.
        assertEquals(listOf<Short>(1, 2), rendered)
        p.close()
    }

    private fun <T> assertNotNullAndGet(v: T?): T { assertNotNull(v); return v!! }
}
