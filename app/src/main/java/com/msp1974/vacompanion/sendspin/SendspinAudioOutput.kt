package com.msp1974.vacompanion.sendspin

import com.msp1974.vacompanion.audio.EchoReference
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import timber.log.Timber
import java.nio.ByteBuffer

/**
 * AudioTrack output for the Sendspin player. sendspin-cpp owns all scheduling: this only writes
 * the PCM it is handed and reports how many frames have actually been presented, so the library
 * can keep playback aligned with the server clock.
 */
class SendspinAudioOutput {

    /** Frames presented since the previous [pollPlayed], and when (CLOCK_MONOTONIC, µs). */
    class Played(val frames: Long, val atUs: Long)

    private val lock = Any()
    private var track: AudioTrack? = null

    @Volatile
    var isStarted = false
        private set

    private var sampleRate = 0
    private var channels = 0
    private var bytesPerFrame = 0

    // Presented-frame bookkeeping, reset whenever the track is flushed.
    private var lastPresented = 0L
    private var headFrames = 0L
    private var lastHead = 0L
    private val timestamp = AudioTimestamp()

    @Volatile
    private var gain = 1f

    @Volatile
    private var preferredDevice: AudioDeviceInfo? = null

    /** (Re)starts output for a new stream. Reuses the track if the format is unchanged. */
    fun start(sampleRate: Int, channels: Int, bitDepth: Int): Boolean = synchronized(lock) {
        if (bitDepth != 16) {
            Timber.e("Sendspin: unsupported bit depth $bitDepth")
            return false
        }
        val channelMask = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> {
                Timber.e("Sendspin: unsupported channel count $channels")
                return false
            }
        }

        val existing = track
        if (existing != null && this.sampleRate == sampleRate && this.channels == channels &&
            existing.state == AudioTrack.STATE_INITIALIZED
        ) {
            try {
                existing.pause()
                existing.flush()
                resetProgress()
                existing.setVolume(gain)
                existing.play()
                isStarted = true
                return true
            } catch (e: Exception) {
                Timber.w(e, "Sendspin: reusing AudioTrack failed, recreating")
            }
        }
        releaseLocked()

        val frameBytes = channels * 2
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) {
            Timber.e("Sendspin: unsupported output format rate=$sampleRate channels=$channels")
            return false
        }
        // Deep enough to ride out scheduling jitter, shallow enough that gain changes stay prompt.
        val bufferBytes = maxOf(minBuffer * 2, sampleRate * BUFFER_FLOOR_MS / 1000 * frameBytes)

        val newTrack = try {
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
                bufferBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        } catch (e: Exception) {
            Timber.e(e, "Sendspin: creating AudioTrack failed")
            return false
        }
        if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
            Timber.e("Sendspin: AudioTrack failed to initialise")
            newTrack.release()
            return false
        }

        this.sampleRate = sampleRate
        this.channels = channels
        this.bytesPerFrame = frameBytes
        newTrack.setPreferredDevice(preferredDevice)
        newTrack.setVolume(gain)
        resetProgress()
        newTrack.play()
        track = newTrack
        isStarted = true
        Timber.d("Sendspin: output started rate=$sampleRate channels=$channels buffer=$bufferBytes")
        true
    }

    /**
     * Writes up to [length] bytes of [buffer], waiting at most [timeoutMs]. Returns the bytes
     * consumed - always a whole number of frames, as the library counts played frames from it -
     * and advances the buffer position by the same amount so the remainder is resent.
     */
    fun write(buffer: ByteBuffer, length: Int, timeoutMs: Int): Int {
        val t = track
        if (!isStarted || t == null || length <= 0) {
            // Nothing to play into: don't let the library's sync thread spin.
            sleepQuietly(minOf(timeoutMs, IDLE_WAIT_MS).toLong())
            return 0
        }
        val startPosition = buffer.position()
        val end = startPosition + length.coerceAtMost(buffer.remaining())
        buffer.limit(end)

        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(1, MAX_WRITE_WAIT_MS)
        while (buffer.position() < end && isStarted) {
            val written = try {
                t.write(buffer, end - buffer.position(), AudioTrack.WRITE_NON_BLOCKING)
            } catch (e: Exception) {
                Timber.e(e, "Sendspin: AudioTrack write failed")
                markDead(t)
                break
            }
            if (written < 0) {
                Timber.w("Sendspin: AudioTrack write error $written")
                markDead(t)
                break
            }
            if (written == 0) {
                if (SystemClock.elapsedRealtime() >= deadline) break
                sleepQuietly(WRITE_RETRY_MS)
            }
        }

        var consumed = buffer.position() - startPosition
        val partialFrame = consumed % bytesPerFrame
        if (partialFrame != 0) {
            consumed -= partialFrame
            buffer.position(startPosition + consumed)
        }
        if (consumed > 0) com.msp1974.vacompanion.audio.OutputLevel.add("music", buffer, startPosition, consumed, gain)
        if (consumed > 0 && EchoReference.isActive) {
            EchoReference.queue(buffer, startPosition, consumed, sampleRate, channels, gain)
        }
        return consumed
    }

    /** Frames presented since the last call, or null if nothing new has been presented. */
    fun pollPlayed(): Played? = synchronized(lock) {
        val t = track ?: return null
        if (!isStarted) return null

        // The AudioTrack timestamp pairs a frame position with the exact moment it was
        // presented; the playback head is only a fallback for drivers that don't provide one.
        val presented: Long
        val atUs: Long
        val head = t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        headFrames += (head - lastHead) and 0xFFFF_FFFFL
        lastHead = head
        val stamped = runCatching { t.getTimestamp(timestamp) }.getOrDefault(false)
        if (stamped) {
            presented = timestamp.framePosition
            atUs = timestamp.nanoTime / 1000
        } else if (readings.isEmpty()) {
            presented = headFrames
            atUs = System.nanoTime() / 1000
        } else {
            // No timestamp this time: never mix in the playback head (it runs ahead by the output
            // latency, a jump); go on from the last timestamp instead.
            val last = readings.last()
            presented = last[1]
            atUs = last[0]
        }
        stats.polls++
        if (!stamped) stats.noStamp++
        // Bluetooth (A2DP) reports the presented position in bursts, ~90 ms apart on a Samsung
        // A20, which made the library lose and regain sync (audible stutter). A straight line is
        // fitted to the readings of the last few seconds (position against time): it smooths the
        // bursts and follows the real playback rate, which differs a little from the nominal one.
        // The position reported is where that line puts playback now.
        val nowUs = System.nanoTime() / 1000
        if (stamped || readings.isEmpty()) addReading(atUs, presented)
        // Too few readings for a line (some Bluetooth stacks, e.g. a Redmi with a JBL Flip 6,
        // update the timestamp only every few seconds): carry the last reading on at the nominal
        // rate rather than report it as it is, which put playback a whole burst (~90 ms) back
        // every few seconds - an audible stutter.
        val fitted = fittedPosition(nowUs)
            ?: (presented + sampleRate * (nowUs - atUs).coerceAtLeast(0L) / 1_000_000).also { stats.noFit++ }
        // Never further than a burst ahead of what the track reported, so a real stall (underrun)
        // still shows. The report is from [atUs], often 100+ ms ago on Bluetooth: the limit moves
        // on from there at the nominal rate. (Capping at the bare report held the estimate back
        // whenever a report came late, and it then jumped ~90 ms forward: an audible stutter.)
        val sinceUs = (nowUs - atUs).coerceAtLeast(0L)
        val limit = presented + sampleRate * (sinceUs + MAX_LEAD_MS * 1000) / 1_000_000
        val estimated = minOf(fitted, limit)
        stats.maybeLog(readings.size)
        val delta = estimated - lastPresented
        if (delta <= 0) return null
        lastPresented = estimated
        EchoReference.release(delta)
        Played(delta, nowUs)
    }

    // How the playback estimate is doing, logged once a minute while playing (to tell, on a new
    // device, whether its timestamps are missing, sparse or bursty).
    private class Stats {
        var polls = 0
        var noStamp = 0
        var noFit = 0
        var clears = 0
        private var since = System.currentTimeMillis()
        fun maybeLog(readings: Int) {
            val now = System.currentTimeMillis()
            if (now - since < 60_000) return
            Timber.i("Sendspin timing: $polls polls, $noStamp without timestamp, $noFit without a line, $clears restarts, $readings readings in window")
            polls = 0; noStamp = 0; noFit = 0; clears = 0; since = now
        }
    }
    private val stats = Stats()

    // Distinct (time µs, presented frames) readings of the last FIT_WINDOW_US, for fittedPosition.
    private val readings = ArrayDeque<LongArray>()

    private fun addReading(atUs: Long, frames: Long) {
        val last = readings.lastOrNull()
        if (last != null && last[0] == atUs && last[1] == frames) return
        // A jump far off the line (flush, route change): start over.
        val predicted = fittedPosition(atUs)
        if (predicted != null && kotlin.math.abs(predicted - frames) > sampleRate * JUMP_MS / 1000) {
            readings.clear()
            stats.clears++
        }
        readings.addLast(longArrayOf(atUs, frames))
        while (readings.size > 2 && atUs - readings.first()[0] > FIT_WINDOW_US) readings.removeFirst()
    }

    /** Least-squares line through the readings, evaluated at [atUs]; null with too few. */
    private fun fittedPosition(atUs: Long): Long? {
        if (readings.size < MIN_FIT_READINGS) return null
        val t0 = readings.first()[0]
        val f0 = readings.first()[1]
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (r in readings) {
            val x = (r[0] - t0).toDouble()
            val y = (r[1] - f0).toDouble()
            sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val n = readings.size.toDouble()
        val den = n * sxx - sx * sx
        if (den <= 0.0) return null
        val slope = (n * sxy - sx * sy) / den
        // A rate far from nominal means bad readings: don't trust the line.
        val nominal = sampleRate / 1_000_000.0
        if (slope < nominal * 0.9 || slope > nominal * 1.1) return null
        val intercept = (sy - slope * sx) / n
        return f0 + (intercept + slope * (atUs - t0)).toLong()
    }

    fun setGain(value: Float) {
        gain = value.coerceIn(0f, 1f)
        lastGain = gain
        runCatching { track?.setVolume(gain) }
    }

    fun setPreferredDevice(device: AudioDeviceInfo?) {
        preferredDevice = device
        // Only when it changes anything: setting it invalidates the track (a brief gap).
        track?.let { t -> runCatching { com.msp1974.vacompanion.audio.AudioOutputRouter.routeIfNeeded(t, device) } }
    }

    /** Stops output and drops queued audio, keeping the track for the next stream. */
    fun pause() {
        synchronized(lock) {
            isStarted = false
            val t = track ?: return
            try {
                t.pause()
                t.flush()
                resetProgress()
            } catch (e: Exception) {
                Timber.w(e, "Sendspin: pausing AudioTrack failed, releasing it")
                releaseLocked()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            isStarted = false
            releaseLocked()
        }
    }

    private fun resetProgress() {
        readings.clear()
        EchoReference.reset()
        lastPresented = 0
        headFrames = 0
        lastHead = 0
    }

    private fun markDead(t: AudioTrack) {
        synchronized(lock) {
            if (track === t) {
                isStarted = false
                releaseLocked()
            }
        }
    }

    private fun releaseLocked() {
        val t = track ?: return
        track = null
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.release() }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        /** The digital gain last set for the music (the player's volume): calibration tests use it. */
        @Volatile var lastGain = 1f
            private set
        private const val BUFFER_FLOOR_MS = 250
        // Readings the playback line is fitted over, how many it needs, and the jump that resets it.
        // Long enough for a line even where the timestamp moves only every couple of seconds.
        private const val FIT_WINDOW_US = 8_000_000L
        private const val MIN_FIT_READINGS = 4
        private const val JUMP_MS = 400L
        private const val MAX_LEAD_MS = 150L
        private const val IDLE_WAIT_MS = 10
        private const val MAX_WRITE_WAIT_MS = 2000
        private const val WRITE_RETRY_MS = 3L
    }
}
