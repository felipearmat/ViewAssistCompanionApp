package com.msp1974.vacompanion.audio

import com.viewassist.webrtc.WebRtcApm
import timber.log.Timber
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The microphone's automatic gain control and noise suppression: WebRTC's audio processing does the
 * levelling (AGC2), noise suppression and a high-pass filter in one native pass. This is the only
 * app file that touches the `webrtc-apm` module.
 *
 * Its output level is fixed, so the `mic_gain` setting is applied afterwards with [applyGainDb].
 *
 * Echo cancellation (AEC3) is optional (`echo_cancellation`): when on, the music this device
 * plays through Sendspin is fed in as the reference via [EchoReference], so it can be taken out
 * of the microphone. Without a reference it only costs CPU, so it is off by default.
 */
class WebRtcMicProcessor(
    private val processFrame: (samples: ShortArray, offset: Int) -> Int,
    private val closeNative: () -> Unit,
    private val processRender: ((samples: ShortArray, offset: Int) -> Int)? = null,
    useEchoReference: Boolean = true,
) : AutoCloseable {

    private var closed = false

    // Far-end frames go into the same native instance, serialised with capture and close.
    private val renderSink = EchoReference.Sink { frame -> render(frame) }
    private val listening = processRender != null && useEchoReference

    init {
        if (listening) EchoReference.addSink(renderSink)
    }

    // The reference can be held back by [renderDelayMs] (aec_delay_ms, per output) for outputs
    // whose own delay - a Bluetooth speaker's half second - is more than the canceller finds by
    // itself. Held frames are dropped after a gap, so an old song never meets a new one.
    private val delayed = ArrayDeque<ShortArray>()
    private var lastRenderNanos = 0L

    /** This instance's own reference delay in ms (the echo test's), instead of [renderDelayMs]. */
    @Volatile var delayOverrideMs: Int? = null

    /** Called with each reference frame as it goes into the canceller (after the delay). */
    @Volatile var renderTap: ((ShortArray) -> Unit)? = null

    /** A 10 ms far-end frame, held back by the current [renderDelayMs]. */
    @Synchronized
    fun render(frame: ShortArray) {
        if (closed || processRender == null) return
        val now = System.nanoTime()
        if (now - lastRenderNanos > GAP_NANOS) delayed.clear()
        lastRenderNanos = now
        val hold = ((delayOverrideMs ?: renderDelayMs) / 10).coerceIn(0, MAX_DELAY_MS / 10)
        delayed.addLast(frame.copyOf())
        while (delayed.size > hold) {
            val f = delayed.removeFirst()
            val result = processRender.invoke(f, 0)
            if (result != 0) Timber.w("WebRTC render frame processing returned $result")
            renderTap?.invoke(f)
        }
    }

    /**
     * Processes [input] and returns the result as a new array. WebRTC works on whole 10 ms frames,
     * so any trailing part of a frame is passed through as it is. The microphone reads in whole
     * frames, so in practice there is none.
     *
     * Serialised with [close]: the native module is not safe to use once released.
     */
    @Synchronized
    fun process(input: ShortArray): ShortArray {
        val out = input.copyOf()
        if (closed) return out
        var offset = 0
        while (offset + FRAME_SAMPLES <= out.size) {
            val result = processFrame(out, offset)
            if (result != 0) {
                Timber.w("WebRTC frame processing returned $result")
                break
            }
            offset += FRAME_SAMPLES
        }
        return out
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (listening) EchoReference.removeSink(renderSink)
        delayed.clear()
        runCatching { closeNative() }
    }

    companion object {
        /** 10 ms at 16 kHz. */
        const val FRAME_SAMPLES = 160

        /** Extra delay of the echo reference, in ms (aec_delay_ms of the output in use; 0 = none). */
        @Volatile var renderDelayMs = 0
        const val MAX_DELAY_MS = 1000
        private const val GAP_NANOS = 200_000_000L

        /** [samples] made [gainDb] louder (or quieter, if negative), without wrapping when it clips. */
        fun applyGainDb(samples: ShortArray, gainDb: Float): ShortArray {
            if (gainDb == 0f) return samples
            val gain = 10f.pow(gainDb / 20f)
            return ShortArray(samples.size) {
                (samples[it] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }

        /**
         * Starts WebRTC processing, or returns null - after logging why - if it can't be started,
         * such as on a device the native library doesn't support. The microphone then carries on
         * without gain control or noise suppression.
         */
        /** True once WebRTC processing (with its gain control) has started on this device. */
        @Volatile var active = false
            private set

        fun create(echoCancellation: Boolean = false): WebRtcMicProcessor? = try {
            val config = WebRtcApm.Config().apply {
                aecEnabled = echoCancellation
                nsEnabled = true
                nsLevel = WebRtcApm.NsLevel.MODERATE
                agcEnabled = true
                hpfEnabled = true
                transientSuppressionEnabled = false
                vadEnabled = false
            }
            val apm = WebRtcApm(config)
            Timber.i("WebRTC audio processing started (echo cancellation ${if (echoCancellation) "on" else "off"})")
            active = true
            WebRtcMicProcessor(
                apm::processCaptureStream,
                apm::close,
                if (echoCancellation) apm::processRenderStream else null,
            )
        } catch (t: Throwable) {
            // Includes UnsatisfiedLinkError, which is an Error, not an Exception.
            Timber.e(t, "WebRTC audio processing is not available on this device")
            active = false
            null
        }

        /**
         * An echo canceller alone (no noise suppression, gain control or high-pass), fed by the
         * caller with [render] instead of [EchoReference]: for the calibration's echo test, which
         * measures how much of a test sound it takes out, without touching the microphone in use.
         */
        /**
         * An echo canceller alone fed by [EchoReference] like the microphone's (with its reference
         * delay), for the "aec" request audio variant; [onRender] sees each reference frame used.
         */
        fun createEchoOnly(onRender: (ShortArray) -> Unit): WebRtcMicProcessor? = try {
            val config = WebRtcApm.Config().apply {
                aecEnabled = true
                nsEnabled = false
                agcEnabled = false
                hpfEnabled = false
                transientSuppressionEnabled = false
                vadEnabled = false
            }
            val apm = WebRtcApm(config)
            WebRtcMicProcessor(apm::processCaptureStream, apm::close, apm::processRenderStream).also { it.renderTap = onRender }
        } catch (t: Throwable) {
            Timber.e(t, "WebRTC echo-only canceller is not available on this device")
            null
        }

        fun createEchoTest(): WebRtcMicProcessor? = try {
            val config = WebRtcApm.Config().apply {
                aecEnabled = true
                nsEnabled = false
                agcEnabled = false
                hpfEnabled = false
                transientSuppressionEnabled = false
                vadEnabled = false
            }
            val apm = WebRtcApm(config)
            WebRtcMicProcessor(apm::processCaptureStream, apm::close, apm::processRenderStream, useEchoReference = false)
        } catch (t: Throwable) {
            Timber.e(t, "WebRTC echo test is not available on this device")
            null
        }
    }
}
