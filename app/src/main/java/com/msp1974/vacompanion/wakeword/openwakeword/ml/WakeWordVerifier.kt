package com.msp1974.vacompanion.wakeword.openwakeword.ml

import android.content.Context
import com.msp1974.vacompanion.utils.CustomFileDownloader
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * Second opinion on a wake word: a small model, trained on this household's real and false
 * detections, that scores the openWakeWord embeddings around the detection.
 *
 * Input: float32 [1, 16, 96], the 16 most recent embeddings (80 ms each, the same ones the wake
 * word model reads). Output: float32 [1, 1], 0..1. At the detection frame k it is run on the three
 * windows that end at k-2, k-1 and k, and the score is the highest of the three. Nothing heard after
 * the detection is used.
 */
internal class WakeWordVerifier(file: File) : AutoCloseable {

    /** What the wake word engine last found: mode, model file, whether it loaded, and why not. */
    data class Status(val mode: String, val model: String?, val loaded: Boolean, val error: String?)

    companion object {
        const val SUBDIR = "verificador"
        const val WINDOW = 16
        const val WINDOWS = 3
        const val EMBEDDING_SIZE = 96

        /** The verifier as the wake word engine last found it, reported to HA in capabilities. */
        @Volatile var status = Status("off", null, false, null)

        /** Embeddings needed for one score: the three windows overlap. */
        const val NEEDED = WINDOW + WINDOWS - 1

        /** The windows ending at k-2, k-1 and k, k being the last of [features]; empty if too few. */
        fun windows(features: Array<FloatArray>): List<Array<FloatArray>> {
            if (features.size < NEEDED) return emptyList()
            val end = features.size
            return (WINDOWS - 1 downTo 0).map { back -> features.copyOfRange(end - back - WINDOW, end - back) }
        }

        /**
         * The model file: [name] (with or without ".tflite") in the custom "verificador" folder, or,
         * when no name is set, the newest .tflite there. Null when there is none.
         */
        fun modelFile(context: Context, name: String): File? {
            val dir = File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/$SUBDIR")
            if (name.isNotBlank()) {
                val fileName = (if (name.endsWith(".tflite")) name else "$name.tflite").lowercase()
                return File(dir, fileName).takeIf { it.isFile }
            }
            return dir.listFiles { f -> f.isFile && f.name.endsWith(".tflite") }?.maxByOrNull { it.lastModified() }
        }
    }

    val name: String = file.nameWithoutExtension

    private val interpreter: Interpreter = FileInputStream(file).use { stream ->
        val buffer = stream.channel.map(FileChannel.MapMode.READ_ONLY, 0, stream.channel.size())
        Interpreter(buffer, Interpreter.Options().apply { setNumThreads(1) })
    }

    init {
        interpreter.resizeInput(0, intArrayOf(1, WINDOW, EMBEDDING_SIZE))
        interpreter.allocateTensors()
    }

    /** Highest score of the three windows, or null when [features] holds fewer than [NEEDED]. */
    fun score(features: Array<FloatArray>): Float? {
        val windows = windows(features)
        if (windows.isEmpty()) return null
        val output = Array(1) { FloatArray(1) }
        var best = Float.NEGATIVE_INFINITY
        for (window in windows) {
            interpreter.run(arrayOf(window), output)
            if (output[0][0] > best) best = output[0][0]
        }
        return best
    }

    override fun close() {
        interpreter.close()
    }
}
