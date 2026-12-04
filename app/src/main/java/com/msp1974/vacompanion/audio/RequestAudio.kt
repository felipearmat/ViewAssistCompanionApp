package com.msp1974.vacompanion.audio

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Request audio variants (setting request_audio_variants, off by default): the same request kept
 * three ways, frame by frame from the same microphone frames, so HA can compare offline which one
 * transcribes best:
 *  - "raw": the microphone as read, before anything;
 *  - "aec": only the echo canceller (a second WebRTC instance, no noise suppression, gain control
 *    or high-pass), with the music this device plays as reference;
 *  - "processed": exactly what went to HA's speech-to-text (echo cancellation if on for the output,
 *    noise suppression, gain control, noise gate, mic gain);
 *  - "reference" (setting request_audio_reference): what the canceller was given as reference,
 *    lined up with the microphone frames by arrival (silence where nothing played).
 * Kept from the wake word (or the start of a continued conversation) to the end of speech, at most
 * [MAX_SECONDS]; handed to [deliver] only once the pipeline has finished, one metadata object per
 * variant, trimmed at the start to the last [SEND_SECONDS] (the request itself is at the end).
 */
object RequestAudio {
    const val MAX_SECONDS = 30
    const val SEND_SECONDS = 20
    private const val RATE = 16000
    private const val RENDER_IDLE_NANOS = 2_000_000_000L

    @Volatile var enabled = false
        set(value) {
            field = value
            if (!value) closeAec()
        }
    @Volatile var withReference = false

    /** Called (on a background thread) with each variant's metadata and WAV bytes. */
    @Volatile var deliver: ((JsonObject, ByteArray) -> Unit)? = null

    private val lock = Any()
    private var aec: WebRtcMicProcessor? = null
    private var lastRenderNanos = 0L
    // Reference frames rendered since the last microphone frame.
    private val pendingRef = ArrayList<ShortArray>()

    private class Take(val eventId: Long, val startedAtMs: Long, val info: JsonObject) {
        val raw = ShortStream(); val aec = ShortStream(); val processed = ShortStream(); val reference = ShortStream()
        var aecActive = false
        var endedAtMs = 0L
    }
    private var take: Take? = null
    // Requests whose speech has ended, waiting for their pipeline to finish.
    private val ended = HashMap<Long, Take>()

    private class ShortStream {
        private val out = ByteArrayOutputStream()
        var samples = 0
            private set
        fun add(x: ShortArray) {
            val b = ByteBuffer.allocate(x.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in x) b.putShort(s)
            out.write(b.array()); samples += x.size
        }
        fun pcm(): ByteArray = out.toByteArray()
    }

    // Set when the canceller can't be created here (no native library): not tried again.
    private var aecUnavailable = false

    private fun ensureAec(): WebRtcMicProcessor? {
        aec?.let { return it }
        if (aecUnavailable) return null
        return WebRtcMicProcessor.createEchoOnly { frame -> onRendered(frame) }.also {
            if (it == null) aecUnavailable = true
            aec = it
        }
    }

    // The canceller is closed outside [lock]: its render thread takes its own lock, then [lock].
    private fun closeAec() {
        val old = synchronized(lock) {
            val a = aec
            aec = null; pendingRef.clear(); take = null; ended.clear()
            a
        }
        old?.close()
    }

    private fun onRendered(frame: ShortArray) {
        synchronized(lock) {
            lastRenderNanos = System.nanoTime()
            if (take != null && withReference) pendingRef.add(frame.copyOf())
        }
    }

    /**
     * Called by the microphone with every frame read: [raw] as read and [processed] as it goes on.
     * Runs the echo-only canceller (whose output is kept only while a request is recorded).
     */
    fun onFrame(raw: ShortArray, processed: ShortArray) {
        if (!enabled) return
        val canceller = synchronized(lock) { ensureAec() }
        val renderActive = System.nanoTime() - lastRenderNanos < RENDER_IDLE_NANOS
        // Without anything playing there is no echo: skip the canceller's work.
        val echoOnly = if (renderActive && canceller != null) canceller.process(raw) else raw
        synchronized(lock) {
            val t = take ?: return
            if (t.raw.samples >= MAX_SECONDS * RATE) return
            t.raw.add(raw); t.aec.add(echoOnly)
            t.processed.add(if (processed.size == raw.size) processed else processed.copyOf(raw.size))
            if (renderActive) t.aecActive = true
            if (withReference) {
                val ref = ShortArray(raw.size)
                var i = 0
                for (f in pendingRef) for (s in f) { if (i < ref.size) ref[i++] = s }
                pendingRef.clear()
                t.reference.add(ref)
            }
        }
    }

    /** Starts keeping the request [eventId] (no-op if it is already kept). */
    fun start(eventId: Long, info: JsonObject) {
        if (!enabled) return
        synchronized(lock) {
            if (take?.eventId == eventId) return
            pendingRef.clear()
            take = Take(eventId, System.currentTimeMillis(), info)
        }
    }

    /** The speech of [eventId] ended: stop keeping audio; it goes once [finish] is called. */
    fun endSpeech(eventId: Long) {
        synchronized(lock) {
            val t = take?.takeIf { it.eventId == eventId } ?: return
            take = null
            pendingRef.clear()
            t.endedAtMs = System.currentTimeMillis()
            ended[eventId] = t
            // Never keep more than a few unfinished ones.
            while (ended.size > 3) ended.remove(ended.keys.minOrNull())
        }
    }

    /** The pipeline of [eventId] finished: hand its variants over ([send] false drops them). */
    fun finish(eventId: Long, send: Boolean = true) {
        endSpeech(eventId)
        val t = synchronized(lock) { ended.remove(eventId) } ?: return
        if (!send || t.raw.samples == 0) return
        val out = deliver ?: return
        val keep = SEND_SECONDS * RATE
        val cut = maxOf(0, t.raw.samples - keep)
        val variants = buildList {
            add("raw" to t.raw); add("aec" to t.aec); add("processed" to t.processed)
            // Nothing played during the request: the reference is only silence, so it isn't sent.
            if (withReference && t.aecActive) add("reference" to t.reference)
        }
        for ((name, stream) in variants) {
            val pcm = stream.pcm().let { if (cut > 0 && it.size > cut * 2) it.copyOfRange(cut * 2, it.size) else it }
            val samples = pcm.size / 2
            val meta = buildJsonObject {
                put("event_id", t.eventId)
                put("variant", name)
                put("sample_rate", RATE)
                put("duration_s", Math.round(samples * 100f / RATE) / 100f)
                // Phone clock, first and last frame sent (the start is trimmed past SEND_SECONDS).
                put("start_epoch_ms", t.endedAtMs - samples * 1000L / RATE)
                put("end_epoch_ms", t.endedAtMs)
                put("trimmed_s", Math.round(cut * 100f / RATE) / 100f)
                put("aec_active", t.aecActive)
                put("app_build", com.msp1974.vacompanion.BuildConfig.VERSION_CODE)
                t.info.forEach { (k, v) -> put(k, v) }
            }
            runCatching { out(meta, wav(pcm)) }.onFailure { Timber.w(it, "Unable to send request audio $name") }
        }
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + pcm.size); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(1)
        b.putInt(RATE); b.putInt(RATE * 2); b.putShort(2); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(pcm.size); b.put(pcm)
        return b.array()
    }
}
