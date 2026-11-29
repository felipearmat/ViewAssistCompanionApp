package com.msp1974.vacompanion.audio

import android.media.audiofx.DynamicsProcessing
import android.os.Build
import timber.log.Timber

/**
 * The voice's equaliser (voice_eq, per output): one gain per octave, "125:-3,250:0,...,4000:1",
 * set by HA from the calibration's sweep. Applied to the assistant's voice only, with Android's
 * DynamicsProcessing (Android 9+; older devices play the voice without it). Each band is limited
 * to -12..+6 dB here, whatever HA sends; an empty text means no EQ.
 */
object VoiceEq {
    val OCTAVES = intArrayOf(125, 250, 500, 1000, 2000, 4000)
    const val MIN_DB = -12f
    const val MAX_DB = 6f

    /** The gains in [text] by octave, limited; null if empty or nothing valid. */
    fun parse(text: String): Map<Int, Float>? {
        val out = HashMap<Int, Float>()
        for (part in text.split(',', ';')) {
            val kv = part.split(':')
            if (kv.size != 2) continue
            val f = kv[0].trim().toIntOrNull() ?: continue
            val g = kv[1].trim().replace("+", "").toFloatOrNull() ?: continue
            if (f in OCTAVES) out[f] = g.coerceIn(MIN_DB, MAX_DB)
        }
        return out.takeIf { m -> m.isNotEmpty() && m.values.any { it != 0f } }
    }

    /** [text] limited and in the canonical form, "" for none: what the app reports back to HA. */
    fun normalise(text: String): String =
        parse(text)?.let { m -> OCTAVES.joinToString(",") { "$it:${fmt(m[it] ?: 0f)}" } } ?: ""

    private fun fmt(v: Float) = if (v == Math.round(v).toFloat()) Math.round(v).toString() else (Math.round(v * 10) / 10f).toString()

    class Handle internal constructor(private val dp: Any?) {
        fun release() {
            if (dp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { (dp as DynamicsProcessing).release() }
        }
    }

    /**
     * Attaches the EQ in [text] to the audio session of a track before it plays; returns a handle
     * to release with the track (null when there is nothing to apply or it isn't available).
     */
    fun attach(sessionId: Int, text: String): Handle? {
        val gains = parse(text) ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val bands = OCTAVES.size
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 1,
                true, bands, false, 0, false, 0, false,
            ).build()
            val eq = DynamicsProcessing.Eq(true, true, bands)
            OCTAVES.forEachIndexed { i, fc ->
                // Each band reaches up to the point halfway (in octaves) to the next one.
                val cutoff = if (i < bands - 1) (fc * Math.sqrt(2.0)).toFloat() else 20000f
                eq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, gains[fc] ?: 0f))
            }
            config.setPreEqAllChannelsTo(eq)
            val dp = DynamicsProcessing(0, sessionId, config).apply { enabled = true }
            Handle(dp)
        } catch (e: Exception) {
            Timber.w("Voice EQ not available: ${e.message}")
            null
        }
    }
}
