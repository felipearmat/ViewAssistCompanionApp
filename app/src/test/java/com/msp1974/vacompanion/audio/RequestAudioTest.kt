package com.msp1974.vacompanion.audio

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RequestAudioTest {
    private val sent = mutableListOf<Pair<JsonObject, ByteArray>>()

    @Before
    fun setUp() {
        RequestAudio.enabled = true
        RequestAudio.withReference = false
        RequestAudio.deliver = { meta, wav -> sent.add(meta to wav) }
    }

    @After
    fun tearDown() {
        RequestAudio.enabled = false
        RequestAudio.deliver = null
    }

    private fun frame(v: Int) = ShortArray(160) { v.toShort() }

    @Test
    fun keepsTheSameFramesThreeWaysUntilTheEndOfSpeech() {
        RequestAudio.start(1L, buildJsonObject { put("mic_source", "test") })
        repeat(10) { RequestAudio.onFrame(frame(100), frame(7)) }
        RequestAudio.endSpeech(1L)
        // After the end of speech nothing more is kept, and nothing goes before the pipeline ends.
        repeat(5) { RequestAudio.onFrame(frame(100), frame(7)) }
        assertEquals(0, sent.size)
        RequestAudio.finish(1L)
        assertEquals(listOf("raw", "aec", "processed"), sent.map { it.first["variant"]!!.jsonPrimitive.content })
        // 10 frames of 160 samples, 2 bytes each, plus the 44-byte WAV header.
        sent.forEach { assertEquals(44 + 10 * 160 * 2, it.second.size) }
        assertEquals("test", sent[0].first["mic_source"]!!.jsonPrimitive.content)
        // No echo canceller in a JVM test and nothing playing: "aec" is the raw audio.
        assertTrue(sent[0].second.contentEquals(sent[1].second))
    }

    @Test
    fun aLostRequestIsDropped() {
        RequestAudio.start(2L, buildJsonObject {})
        repeat(3) { RequestAudio.onFrame(frame(1), frame(1)) }
        RequestAudio.finish(2L, send = false)
        assertEquals(0, sent.size)
    }

    @Test
    fun keepsOnlyTheEndOfALongRequest() {
        RequestAudio.start(3L, buildJsonObject {})
        // 25 s of 10 ms frames.
        repeat(2500) { RequestAudio.onFrame(frame(1), frame(1)) }
        RequestAudio.finish(3L)
        val raw = sent.first { it.first["variant"]!!.jsonPrimitive.content == "raw" }
        assertEquals(44 + RequestAudio.SEND_SECONDS * 16000 * 2, raw.second.size)
        assertEquals("5.0", raw.first["trimmed_s"]!!.jsonPrimitive.content)
    }
}
