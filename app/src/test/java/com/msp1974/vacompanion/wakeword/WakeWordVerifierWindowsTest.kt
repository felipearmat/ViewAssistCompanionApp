package com.msp1974.vacompanion.wakeword

import com.msp1974.vacompanion.wakeword.openwakeword.ml.WakeWordVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordVerifierWindowsTest {
    // Frame i holds the value i in every slot, so a window is identified by its first and last values.
    private fun frames(n: Int) = Array(n) { i -> FloatArray(WakeWordVerifier.EMBEDDING_SIZE) { i.toFloat() } }

    @Test
    fun threeWindowsEndingAtTheLastThreeFrames() {
        val windows = WakeWordVerifier.windows(frames(18))
        assertEquals(3, windows.size)
        // k = 17: windows end at 15, 16 and 17, each 16 frames long.
        assertEquals(listOf(0f to 15f, 1f to 16f, 2f to 17f), windows.map { it.first()[0] to it.last()[0] })
        assertTrue(windows.all { it.size == WakeWordVerifier.WINDOW })
    }

    @Test
    fun usesOnlyTheMostRecentFramesOfALongerBuffer() {
        val windows = WakeWordVerifier.windows(frames(120))
        assertEquals(listOf(102f to 117f, 103f to 118f, 104f to 119f), windows.map { it.first()[0] to it.last()[0] })
    }

    @Test
    fun noWindowsWithTooFewFrames() {
        assertTrue(WakeWordVerifier.windows(frames(17)).isEmpty())
    }
}
