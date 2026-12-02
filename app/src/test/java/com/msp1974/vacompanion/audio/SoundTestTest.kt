package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SoundTestTest {

    @Test
    fun noPayloadIsTheWakeSound() {
        assertEquals(SoundTest(SoundTest.Kind.WAKE, SoundTest.DEFAULT_SECONDS), SoundTest.parse(""))
    }

    @Test
    fun readsTheKindAndTheSeconds() {
        assertEquals(SoundTest(SoundTest.Kind.THINKING, 3), SoundTest.parse("""{"kind":"thinking","seconds":3}"""))
        assertEquals(SoundTest(SoundTest.Kind.ALARM, SoundTest.DEFAULT_SECONDS), SoundTest.parse("""{"kind":"alarm"}"""))
    }

    @Test
    fun secondsAreKeptWithinLimits() {
        assertEquals(SoundTest.MAX_SECONDS, SoundTest.parse("""{"kind":"alarm","seconds":600}""")!!.seconds)
        assertEquals(1, SoundTest.parse("""{"kind":"alarm","seconds":0}""")!!.seconds)
    }

    @Test
    fun anUnknownKindIsRefused() {
        assertNull(SoundTest.parse("""{"kind":"siren"}"""))
    }

    @Test
    fun aBrokenPayloadFallsBackToTheWakeSound() {
        assertEquals(SoundTest.Kind.WAKE, SoundTest.parse("not json")!!.kind)
    }
}
