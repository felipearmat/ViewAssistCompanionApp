package com.msp1974.vacompanion.audio

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

/**
 * Measure mode (HA action measure_mode): while active, the microphone is captured as raw as the
 * device allows (UNPROCESSED source, or MIC) with no echo cancellation, noise suppression, gain
 * control, noise gate or mic gain, and nothing is ducked - so HA can measure what the device plays
 * through its own microphone. It is always temporary: Satellite turns it off at the end of the
 * requested time, on request, or when HA disconnects.
 */
object MeasureMode {
    @Volatile var active = false
        private set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** Called (on the caller's thread) whenever [active] changes, e.g. to reopen the microphone. */
    fun addListener(listener: () -> Unit) = listeners.add(listener)
    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    fun set(on: Boolean) {
        if (active == on) return
        active = on
        listeners.forEach { runCatching { it() } }
    }

    /**
     * The capture source for measure mode on this device: UNPROCESSED where supported, else
     * VOICE_RECOGNITION, which Android's compatibility rules require to have no gain control or
     * noise reduction. MIC is not used: on a Galaxy A20 its own gain control turned the microphone
     * down ~17 dB after the loud test sounds and kept it there while measuring (29/11).
     */
    fun audioSource(context: Context): Int =
        if (unprocessedSupported(context)) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION

    fun sourceName(context: Context): String = if (unprocessedSupported(context)) "unprocessed" else "voice_recognition"

    private fun unprocessedSupported(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }
}

/**
 * The raw microphone, frame by frame, before any processing: share of clipped samples, and a tap
 * for measurements that need each frame with the time it was read (test tones).
 */
object RawMic {
    fun interface Tap {
        fun onFrame(frame: ShortArray, readAtNanos: Long)
    }

    private val taps = CopyOnWriteArraySet<Tap>()
    fun addTap(tap: Tap) = taps.add(tap)
    fun removeTap(tap: Tap) = taps.remove(tap)

    private var samples = 0L
    private var clipped = 0L

    /** Called by the microphone with every raw frame. */
    fun onFrame(frame: ShortArray) {
        val now = System.nanoTime()
        var c = 0
        for (s in frame) if (abs(s.toInt()) >= CLIP_LEVEL) c++
        synchronized(this) {
            samples += frame.size
            clipped += c
        }
        if (taps.isNotEmpty()) taps.forEach { runCatching { it.onFrame(frame, now) } }
    }

    /** Percentage of clipped samples since the last call (null if nothing was heard). */
    @Synchronized fun takeClipPct(): Float? {
        if (samples == 0L) return null
        val pct = clipped * 100f / samples
        samples = 0; clipped = 0
        return Math.round(pct * 100) / 100f
    }

    const val CLIP_LEVEL = 32000
}
