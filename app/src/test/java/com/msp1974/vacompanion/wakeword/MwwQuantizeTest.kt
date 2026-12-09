package com.msp1974.vacompanion.wakeword

import com.msp1974.vacompanion.wakeword.microwakeword.MwwObserver
import org.junit.Assert.assertEquals
import org.junit.Test

class MwwQuantizeTest {
    // The frontend hands out u * 0.0390625 (u = its uint16 output).
    private fun feature(u: Int) = u * 0.0390625f

    // ESPHome micro_wake_word: clamp((u * 256 + 333) / 666 - 128) in integer arithmetic.
    private fun esphome(u: Int) = ((u * 256 + 333) / 666 - 128).coerceIn(-128, 127)

    @Test
    fun matchesEsphomeOverTheWholeFrontendRange() {
        for (u in 0..1023) assertEquals("u=$u", esphome(u), MwwObserver.quantize(feature(u)).toInt())
    }

    @Test
    fun clampsInsteadOfWrapping() {
        assertEquals(-128, MwwObserver.quantize(0f).toInt())
        assertEquals(0, MwwObserver.quantize(feature(333)).toInt())
        assertEquals(127, MwwObserver.quantize(feature(670)).toInt())
    }
}
