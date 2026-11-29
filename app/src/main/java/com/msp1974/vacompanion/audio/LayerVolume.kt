package com.msp1974.vacompanion.audio

import android.content.Context
import android.media.AudioManager
import kotlin.math.pow

/**
 * Volume of the voice and alarm layers as a digital gain (layer_volume_mode "digital", per output).
 *
 * On some phones and speakers only the music step reaches the speaker: a Galaxy A20 with a JBL
 * Flip 6 in Bluetooth absolute volume plays the notification stream (the assistant's voice,
 * thinking and feedback sounds) and the alarm at the same loudness on every step, measured by the
 * calibration (29/11). In "digital" mode the app applies those streams' own step as a gain on what
 * it plays - [dbPerStep] dB per step below the top, silence at 0 - so the layer still follows its
 * volume; in "step" mode (default) Android's step does it and the gain is 1. The voice and the
 * alarm have a mode each: on a Redmi Note 11 with a JBL Flip 4 the voice follows its step and the
 * alarm doesn't.
 */
object LayerVolume {
    /** Voice layer (notification stream: the assistant's voice, thinking and feedback sounds). */
    @Volatile var voiceDigital = false
    /** Alarm layer. */
    @Volatile var alarmDigital = false
    @Volatile var dbPerStep = 3f

    /** Pure mapping, so it is unit tested: the gain for step [index] of [max]. */
    fun gainFor(index: Int, max: Int, perStep: Float = dbPerStep): Float {
        if (max <= 0) return 1f
        if (index <= 0) return 0f
        val db = -(max - index.coerceAtMost(max)) * perStep.coerceIn(0.5f, 10f)
        return 10f.pow(db / 20f)
    }

    /** Gain for what plays on [stream] now, when [digital]; else 1. */
    fun gain(context: Context, stream: Int, digital: Boolean): Float {
        if (!digital) return 1f
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return gainFor(am.getStreamVolume(stream), am.getStreamMaxVolume(stream))
    }

    fun voice(context: Context) = gain(context, AudioManager.STREAM_NOTIFICATION, voiceDigital)
    fun alarm(context: Context) = gain(context, AudioManager.STREAM_ALARM, alarmDigital)
}
