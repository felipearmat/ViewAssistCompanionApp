package com.msp1974.vacompanion.wakeword.microwakeword

import android.content.Context
import com.example.microfeatures.MicroFrontend
import com.msp1974.vacompanion.utils.CustomFileDownloader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tensorflow.lite.Interpreter
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

/**
 * microWakeWord run alongside openWakeWord on the same audio, only to compare them (casa fork).
 * It never decides anything: the openWakeWord engine still detects, plays the wake sound and
 * arbitrates. Two models, both from the custom microwakeword folder and named by settings: the
 * wake word (`mww_word`) and a verifier (`mww_verifier`), each with its .json (probability
 * cutoff, sliding window).
 *
 * Features: the app's native micro frontend (same configuration as ESPHome's micro_wake_word),
 * quantized to int8 exactly as ESPHome does: clamp((u * 256 + 333) / 666 - 128), u being the
 * frontend's uint16 output (the frontend hands out u * 0.0390625).
 *
 * Every model's sliding average is kept for the last [HISTORY_MS], so a clip can say, around its
 * openWakeWord detection, whether each model fired, its peak and when ([summary]). Every wake word
 * firing is announced at once ([onWordFired], so its clip keeps the audio before it) and judged
 * [ALONE_MS] later: [onWordJudged] says whether an openWakeWord detection came within that time.
 */
object MwwObserver {
    const val WORD_BEFORE_MS = 1_000L
    const val WORD_AFTER_MS = 500L
    const val VERIFIER_BEFORE_MS = 300L
    const val VERIFIER_AFTER_MS = 90L
    /** A wake word firing with no openWakeWord detection this close to it is "mww only". */
    const val ALONE_MS = 1_000L
    private const val HISTORY_MS = 6_000L
    private const val CHECK_FRAMES = 125
    private const val BYTES_PER_CHUNK = 320  // 10 ms

    data class Status(val mode: String, val word: String?, val verifier: String?, val loaded: Boolean, val error: String?)

    @Volatile var status = Status("off", null, null, false, null)

    /** On the audio thread: the wake word model fired at [timestamp]. */
    @Volatile var onWordFired: ((timestamp: Long) -> Unit)? = null
    /** On the audio thread, [ALONE_MS] after a firing: its peak, and whether it had no openWakeWord detection near it. */
    @Volatile var onWordJudged: ((timestamp: Long, peak: Float, alone: Boolean) -> Unit)? = null

    private class Model(file: File, val name: String) : AutoCloseable {
        val cutoff: Float
        val window: Int
        private val interpreter: Interpreter
        private val inputSize: Int
        private val input: ByteBuffer
        private val outScale: Float
        private val outZero: Int
        private val recent = ArrayDeque<Float>()

        init {
            val meta = Json.parseToJsonElement(File(file.parentFile, "${file.nameWithoutExtension}.json").readText()).jsonObject
            val micro = meta["micro"]!!.jsonObject
            cutoff = micro["probability_cutoff"]!!.jsonPrimitive.doubleOrNull!!.toFloat()
            window = micro["sliding_window_size"]?.jsonPrimitive?.intOrNull ?: 5
            interpreter = FileInputStream(file).use { s ->
                Interpreter(s.channel.map(FileChannel.MapMode.READ_ONLY, 0, s.channel.size()),
                    Interpreter.Options().apply { setNumThreads(1) })
            }
            interpreter.allocateTensors()
            inputSize = interpreter.getInputTensor(0).numElements()
            input = ByteBuffer.allocateDirect(inputSize).order(ByteOrder.nativeOrder())
            val q = interpreter.getOutputTensor(0).quantizationParams()
            outScale = q.scale
            outZero = q.zeroPoint
        }

        /** Adds one feature slice (int8); returns the sliding average when a new probability came out. */
        fun add(slice: ByteArray): Float? {
            input.put(slice)
            if (input.position() < inputSize) return null
            input.rewind()
            val output = Array(1) { ByteArray(1) }
            interpreter.run(input, output)
            input.clear()
            val p = ((output[0][0].toInt() and 0xFF) - outZero) * outScale
            if (recent.size == window) recent.removeFirst()
            recent.addLast(p)
            return if (recent.size == window) recent.average().toFloat() else null
        }

        override fun close() = interpreter.close()
    }

    private class Point(val time: Long, val avg: Float, val fired: Boolean)

    private val lock = Any()
    private var frontend: MicroFrontend? = null
    private var word: Model? = null
    private var verifier: Model? = null
    private var key: String? = null
    private var framesSinceCheck = CHECK_FRAMES
    private val buffer = ByteBuffer.allocateDirect(BYTES_PER_CHUNK).order(ByteOrder.LITTLE_ENDIAN)
    private val wordHistory = ArrayDeque<Point>()
    private val verifierHistory = ArrayDeque<Point>()
    private val owwDetections = ArrayDeque<Long>()
    private var wordWasFiring = false
    private var pendingAlone: Pair<Long, Float>? = null

    /** Quantization of ESPHome's micro_wake_word for an int8 input of scale 26/255, zero point -128. */
    fun quantize(feature: Float): Byte {
        val u = (feature * 25.6f).roundToInt()
        return ((u * 256 + 333) / 666 - 128).coerceIn(-128, 127).toByte()
    }

    /** An openWakeWord detection (score over its threshold), so a wake word firing near it isn't "mww only". */
    fun noteOpenWakeWord(timestamp: Long) {
        synchronized(lock) {
            owwDetections.addLast(timestamp)
            while (owwDetections.size > 20) owwDetections.removeFirst()
        }
    }

    // Set after the observer failed: it stays off until the app restarts, so a broken model or
    // library can never take the wake word engine (or the app) down with it.
    @Volatile private var failure: String? = null

    /** The observer failed: it turns itself off and reports why (capabilities mww.error). */
    fun fail(e: Throwable) {
        Timber.e(e, "mWW observer failed, turned off until the app restarts")
        failure = "${e.javaClass.simpleName}: ${e.message}".take(200)
        synchronized(lock) {
            runCatching { close() }
            status = Status("failed", null, null, false, failure)
        }
    }

    /** Every frame the openWakeWord engine hears (16 kHz mono). */
    fun feed(context: Context, mode: String, wordName: String, verifierName: String, frame: ShortArray, timestamp: Long) {
        if (failure != null) return
        synchronized(lock) {
            if (++framesSinceCheck >= CHECK_FRAMES) {
                framesSinceCheck = 0
                reload(context, mode, wordName, verifierName)
            }
            val f = frontend ?: return
            if (word == null && verifier == null) return
            val bytes = ByteBuffer.allocateDirect(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(frame)
            bytes.rewind()
            // Each 10 ms slice ends at its own time inside the frame.
            val frameMs = frame.size * 1000L / 16_000
            var sliceEnd = timestamp - frameMs
            while (bytes.hasRemaining()) {
                val n = minOf(buffer.remaining(), bytes.remaining())
                val slice = bytes.slice().apply { limit(n) }
                buffer.put(slice)
                bytes.position(bytes.position() + n)
                if (buffer.hasRemaining()) break
                buffer.flip()
                val out = f.processSamples(buffer)
                buffer.position(out.samplesRead * 2)
                buffer.compact()
                sliceEnd += 10
                if (out.features.isEmpty()) continue
                val q = ByteArray(out.features.size) { quantize(out.features[it]) }
                word?.let { m -> m.add(q)?.let { avg -> record(wordHistory, sliceEnd, avg, avg > m.cutoff) } }
                verifier?.let { m -> m.add(q)?.let { avg -> record(verifierHistory, sliceEnd, avg, avg > m.cutoff) } }
            }
            checkAlone(timestamp)
        }
    }

    private fun record(history: ArrayDeque<Point>, time: Long, avg: Float, fired: Boolean) {
        history.addLast(Point(time, avg, fired))
        while (history.isNotEmpty() && history.first().time < time - HISTORY_MS) history.removeFirst()
        if (history === wordHistory) {
            if (fired && !wordWasFiring && pendingAlone == null) {
                pendingAlone = time to avg
                runCatching { onWordFired?.invoke(time) }.onFailure { Timber.e(it, "mWW fired callback failed") }
            }
            if (fired) pendingAlone?.let { (t, peak) -> if (avg > peak) pendingAlone = t to avg }
            wordWasFiring = fired
        }
    }

    // A firing is judged ALONE_MS after it, once a late openWakeWord detection would have shown up.
    private fun checkAlone(now: Long) {
        val (time, peak) = pendingAlone ?: return
        if (now < time + ALONE_MS) return
        pendingAlone = null
        val alone = owwDetections.none { kotlin.math.abs(it - time) <= ALONE_MS }
        runCatching { onWordJudged?.invoke(time, peak, alone) }.onFailure { Timber.e(it, "mWW judged callback failed") }
    }

    /** Highest sliding average of the wake word model between [from] and [to]; null when it isn't loaded or has no points. */
    fun wordPeak(from: Long, to: Long): Float? {
        synchronized(lock) {
            if (word == null) return null
            return wordHistory.filter { it.time in from..to }.maxOfOrNull { it.avg }
        }
    }

    /** Whether the mWW verifier model fired between [from] and [to]; null when it isn't loaded. */
    fun verifierFired(from: Long, to: Long): Boolean? {
        synchronized(lock) {
            if (verifier == null) return null
            return verifierHistory.any { it.fired && it.time in from..to }
        }
    }

    /** {palavra: {disparou, pico, ms_desde_v3}, verificador: {...}} around an openWakeWord detection at [timestamp]. */
    fun summary(timestamp: Long): JsonObject? {
        synchronized(lock) {
            val w = word
            val v = verifier
            if (w == null && v == null) return null
            return buildJsonObject {
                if (w != null) put("palavra", window(wordHistory, timestamp, WORD_BEFORE_MS, WORD_AFTER_MS, w))
                if (v != null) put("verificador", window(verifierHistory, timestamp, VERIFIER_BEFORE_MS, VERIFIER_AFTER_MS, v))
            }
        }
    }

    private fun window(history: ArrayDeque<Point>, t: Long, before: Long, after: Long, m: Model) = buildJsonObject {
        val points = history.filter { it.time >= t - before && it.time <= t + after }
        val firstFired = points.firstOrNull { it.fired }
        put("modelo", m.name)
        put("disparou", firstFired != null)
        put("pico", points.maxOfOrNull { it.avg }?.let { (it * 1000).roundToInt() / 1000.0 })
        put("ms_desde_v3", firstFired?.let { it.time - t })
        put("corte", m.cutoff)
        put("pontos", points.size)
    }

    private fun reload(context: Context, mode: String, wordName: String, verifierName: String) {
        if (mode != "observe" && mode != "vote") {
            if (key != null) close()
            status = Status(mode, null, null, false, null)
            return
        }
        val dir = File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.WAKEWORDS_DIR}/microwakeword")
        val wordFile = file(dir, wordName)
        val verifierFile = file(dir, verifierName)
        val newKey = listOf(wordFile, verifierFile).joinToString("|") { f -> f?.let { "${it.path}:${it.lastModified()}:${it.length()}" } ?: "-" }
        if (newKey == key) {
            // Same models, but observe <-> vote: only the reported mode changes.
            if (status.mode != mode) status = status.copy(mode = mode)
            return
        }
        close()
        key = newKey
        var error: String? = if (wordFile == null && verifierFile == null) "no_model" else null
        try {
            frontend = MicroFrontend()
            word = wordFile?.let { Model(it, it.nameWithoutExtension) }
            verifier = verifierFile?.let { Model(it, it.nameWithoutExtension) }
            Timber.i("mWW observer loaded: ${word?.name}, ${verifier?.name}")
        } catch (e: Throwable) {
            Timber.e(e, "Unable to load the mWW observer")
            error = "${e.javaClass.simpleName}: ${e.message}".take(200)
            close()
            key = newKey
        }
        status = Status(mode, word?.name, verifier?.name, word != null || verifier != null, error)
    }

    private fun file(dir: File, name: String): File? {
        // The model may be named with or without its extension, .tflite or .json.
        val base = name.trim().removeSuffix(".tflite").removeSuffix(".json")
        if (base.isBlank()) return null
        val n = "$base.tflite".lowercase()
        return File(dir, n).takeIf { it.isFile && File(dir, "${it.nameWithoutExtension}.json").isFile }
    }

    private fun close() {
        word?.close(); verifier?.close(); frontend?.close()
        word = null; verifier = null; frontend = null; key = null
        wordHistory.clear(); verifierHistory.clear(); pendingAlone = null; wordWasFiring = false
        buffer.clear()
    }
}
