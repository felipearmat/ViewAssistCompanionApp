package com.msp1974.vacompanion.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import com.msp1974.vacompanion.settings.APPConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random

/**
 * Test sounds for calibration (HA action play_test): a click (to measure how late the output
 * plays, from the first write to when the raw microphone hears it) or noise (to measure level),
 * played through the real path of one layer of sound - "tts" (the voice's usage and voice gain),
 * "music", "alarm" or "notification" - on the current output, while the raw microphone is measured.
 */
object TestTone {
    private const val RATE = 48000
    // Long enough to stand out in a whole microphone frame, short enough to time it.
    private const val CLICK_MS = 20
    private const val CLICK_TAIL_MS = 1200
    // The click is heard when the raw microphone goes this far above the level before it.
    private const val DETECT_DB = 15f

    private fun usageFor(stream: String) = when (stream) {
        "music" -> AudioAttributes.USAGE_MEDIA
        "alarm" -> AudioAttributes.USAGE_ALARM
        else -> AudioAttributes.USAGE_NOTIFICATION // tts and notification
    }

    fun streamTypeFor(stream: String) = when (stream) {
        "music" -> AudioManager.STREAM_MUSIC
        "alarm" -> AudioManager.STREAM_ALARM
        else -> AudioManager.STREAM_NOTIFICATION
    }

    private fun samples(kind: String, level: Float, seconds: Float): ShortArray {
        val amp = (level.coerceIn(0f, 1f) * 32767).toInt()
        return if (kind == "click") {
            val n = RATE * (CLICK_MS + CLICK_TAIL_MS) / 1000
            val click = RATE * CLICK_MS / 1000
            ShortArray(n) { i -> if (i < click) (amp * sin(2 * PI * 1000 * i / RATE)).toInt().toShort() else 0 }
        } else {
            val n = (RATE * seconds.coerceIn(0.5f, 10f)).toInt()
            val rnd = Random(1)
            ShortArray(n) { (rnd.nextFloat() * 2 - 1).let { v -> (v * amp).toInt().toShort() } }
        }
    }

    private fun db(sumSq: Double, n: Long) = if (n == 0L) null else (10 * log10(sumSq / n + 1e-12)).toFloat()

    /** Plays the test and returns the test_result (without output fields, added by the caller). */
    suspend fun play(context: Context, config: APPConfig, kind: String, stream: String, level: Float, seconds: Float): JsonObject =
        withContext(Dispatchers.IO) {
            val pcm = samples(kind, level, seconds)
            // Raw microphone during the test: the level before it (baseline) and after the first write.
            val before = mutableListOf<Float>()
            var startNanos = 0L
            var heardNanos = 0L
            var sumSq = 0.0
            var count = 0L
            var peak = 0
            var clipped = 0L
            val tap = RawMic.Tap { frame, at ->
                var s2 = 0.0
                var pk = 0
                var c = 0
                for (x in frame) {
                    val a = abs(x.toInt())
                    s2 += x.toDouble() * x
                    if (a > pk) pk = a
                    if (a >= RawMic.CLIP_LEVEL) c++
                }
                val frameDb = (10 * log10(s2 / frame.size / (32768.0 * 32768.0) + 1e-12)).toFloat()
                synchronized(this@TestTone) {
                    if (startNanos == 0L) {
                        before.add(frameDb)
                    } else {
                        sumSq += s2 / (32768.0 * 32768.0)
                        count += frame.size
                        if (pk > peak) peak = pk
                        clipped += c
                        val base = before.sorted().let { if (it.isEmpty()) -90f else it[it.size / 2] }
                        if (heardNanos == 0L && kind == "click" && frameDb > base + DETECT_DB) heardNanos = at
                    }
                }
            }
            RawMic.addTap(tap)
            var track: AudioTrack? = null
            var loudness: LoudnessEnhancer? = null
            try {
                delay(300) // baseline
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(usageFor(stream))
                        .setContentType(if (stream == "music") AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2)
                    .build()
                AudioOutputRouter.routeIfNeeded(track, AudioOutputRouter.resolvePreferredDevice(context, config))
                if (stream == "tts" && config.voiceGainDb > 0) {
                    loudness = runCatching {
                        LoudnessEnhancer(track.audioSessionId).apply { setTargetGain(config.voiceGainDb * 100); enabled = true }
                    }.getOrNull()
                }
                track.play()
                synchronized(this@TestTone) { startNanos = System.nanoTime() }
                track.write(pcm, 0, pcm.size)
                // Let the end of the sound (and the output's delay) reach the microphone.
                delay(pcm.size * 1000L / RATE + 600)
            } catch (e: Exception) {
                Timber.w(e, "Test tone failed")
                return@withContext buildJsonObject { put("kind", kind); put("stream", stream); put("error", e.toString().take(200)) }
            } finally {
                RawMic.removeTap(tap)
                loudness?.let { runCatching { it.release() } }
                track?.let { runCatching { it.stop() }; runCatching { it.release() } }
            }
            synchronized(this@TestTone) {
                buildJsonObject {
                    put("kind", kind)
                    put("stream", stream)
                    put("level", level)
                    if (kind == "click") {
                        if (heardNanos > 0) put("latency_ms", ((heardNanos - startNanos) / 1_000_000).toInt())
                        else put("latency_ms", null as Int?)
                    }
                    db(sumSq, count)?.let { put("mic_rms_dbfs", Math.round(it * 10) / 10f) }
                    if (peak > 0) put("mic_peak_dbfs", Math.round(20 * log10(peak / 32768.0) * 10) / 10f)
                    put("mic_clip_pct", if (count == 0L) 0f else Math.round(clipped * 10000f / count) / 100f)
                    put("mic_source", if (MeasureMode.active) MeasureMode.sourceName(context) else "normal")
                }
            }
        }
}
