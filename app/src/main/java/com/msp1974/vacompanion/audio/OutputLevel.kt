package com.msp1974.vacompanion.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.max

/**
 * Level of what the app itself writes to its outputs (volume diagnostics): the assistant's voice
 * ("tts") and Sendspin music ("music"), as 16-bit PCM, including the gain applied to the track.
 * Only measured while [enabled]. Audio the app doesn't write itself (the music player page) can't
 * be measured here.
 */
object OutputLevel {
    @Volatile var enabled = false

    private class Meter {
        private var sum = 0.0
        private var count = 0L
        private var peak = 0.0

        @Synchronized fun add(v: Double) {
            sum += v * v
            count++
            peak = max(peak, kotlin.math.abs(v))
        }

        /** (mean dBFS, peak dBFS) since the last call, or null if nothing was written. */
        @Synchronized fun take(): Pair<Float, Float>? {
            if (count == 0L) return null
            val mean = (10 * log10(sum / count + 1e-12)).toFloat()
            val pk = (20 * log10(peak + 1e-12)).toFloat()
            sum = 0.0; count = 0; peak = 0.0
            return mean.coerceAtLeast(-100f) to pk.coerceAtLeast(-100f)
        }
    }

    private val meters = mapOf("tts" to Meter(), "music" to Meter())

    /** [length] bytes of little-endian 16-bit PCM from [offset] of [buffer], played at [gain]. */
    fun add(source: String, buffer: ByteBuffer, offset: Int, length: Int, gain: Float = 1f) {
        if (!enabled) return
        val meter = meters[source] ?: return
        val src = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var i = offset
        while (i + 1 < offset + length) {
            meter.add(src.getShort(i) / 32768.0 * gain)
            i += 2
        }
    }

    fun add(source: String, bytes: ByteArray, gain: Float = 1f) =
        add(source, ByteBuffer.wrap(bytes), 0, bytes.size, gain)

    fun take(source: String): Pair<Float, Float>? = meters[source]?.take()
}
