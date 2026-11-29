package com.msp1974.vacompanion.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Signal processing for calibration measurements (no Android dependencies, so it is unit tested):
 * an FFT, the exponential (Farina) sweep with its inverse filter, the impulse response and its
 * octave bands, K-weighted loudness (ITU-R BS.1770) and a cross-correlation delay search.
 */
object Measure {

    // ── FFT ──────────────────────────────────────────────────────────────────

    fun nextPow2(n: Int): Int { var p = 1; while (p < n) p = p shl 1; return p }

    /** In-place radix-2 FFT of (re, im); sizes must be equal powers of two. */
    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * if (inverse) 1 else -1
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }

    /** Linear convolution of [a] and [b] by FFT. */
    fun convolve(a: DoubleArray, b: DoubleArray): DoubleArray {
        val n = nextPow2(a.size + b.size - 1)
        val ar = a.copyOf(n); val ai = DoubleArray(n)
        val br = b.copyOf(n); val bi = DoubleArray(n)
        fft(ar, ai); fft(br, bi)
        for (i in 0 until n) {
            val r = ar[i] * br[i] - ai[i] * bi[i]
            ai[i] = ar[i] * bi[i] + ai[i] * br[i]; ar[i] = r
        }
        fft(ar, ai, inverse = true)
        return ar.copyOf(a.size + b.size - 1)
    }

    // ── Exponential sweep ───────────────────────────────────────────────────

    /** Exponential sine sweep from [f0] to [f1] Hz over [seconds], with 10 ms fades. */
    fun sweep(rate: Int, f0: Double, f1: Double, seconds: Double): DoubleArray {
        val n = (rate * seconds).toInt()
        val k = ln(f1 / f0)
        val fade = rate / 100
        return DoubleArray(n) { i ->
            val t = i.toDouble() / rate
            val g = when { i < fade -> i.toDouble() / fade; i > n - fade -> (n - i).toDouble() / fade; else -> 1.0 }
            sin(2 * PI * f0 * seconds / k * (exp(t / seconds * k) - 1)) * g
        }
    }

    /**
     * The sweep's inverse filter: time-reversed and rising 6 dB per octave, so sweep ⊗ inverse is
     * an impulse (scaled so a flat system gives a peak near 1).
     */
    fun inverseSweep(sweep: DoubleArray, f0: Double, f1: Double): DoubleArray {
        val n = sweep.size
        val k = ln(f1 / f0)
        val inv = DoubleArray(n) { i -> sweep[n - 1 - i] * exp(-i.toDouble() / n * k) }
        // Normalise with the sweep itself.
        val self = convolve(sweep, inv)
        var peak = 0.0
        for (v in self) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        if (peak > 0) for (i in inv.indices) inv[i] /= peak
        return inv
    }

    data class SweepResult(
        val latencySamples: Int?,
        val correlation: Float?,
        val irSnrDb: Float?,
        val bandsDb: Map<Int, Float>?,
    )

    val OCTAVES = intArrayOf(125, 250, 500, 1000, 2000, 4000)
    const val MIN_PEAK_RATIO = 10f

    /**
     * Impulse response of [rec] (recorded at [rate]) to the sweep whose inverse is [inv], searched
     * for its peak from [startOffset] to [startOffset] + [maxLagSamples]. Returns the delay of the
     * peak from [startOffset], the peak over the mean of the searched range, the peak over the
     * noise in the response (ir_snr_db) and the octave bands of a window around the peak,
     * relative to the mean of 500-2000 Hz.
     */
    fun analyseSweep(rec: DoubleArray, inv: DoubleArray, rate: Int, startOffset: Int, maxLagSamples: Int): SweepResult {
        val full = convolve(rec, inv)
        // sweep ⊗ inverse peaks at (inverse length - 1): that index is "no delay".
        val zero = inv.size - 1 + startOffset.coerceAtLeast(0)
        val end = minOf(full.size - 1, zero + maxLagSamples)
        if (end <= zero) return SweepResult(null, null, null, null)
        var peak = 0.0; var at = -1; var sum = 0.0
        for (i in zero..end) {
            val a = kotlin.math.abs(full[i]); sum += a
            if (a > peak) { peak = a; at = i }
        }
        val mean = sum / (end - zero + 1)
        val corr = if (mean > 0) (peak / mean).toFloat() else null
        // Noise alone reaches about 5-6 here (the largest of ~14 000 |samples| over their mean);
        // a heard sweep gives hundreds or more.
        if (at < 0 || corr == null || corr < MIN_PEAK_RATIO) return SweepResult(null, corr, null, null)

        // Noise: the response well before the direct sound (harmonics of a log sweep land there
        // too, but far earlier than this window).
        val noiseFrom = maxOf(0, zero - rate / 2); val noiseTo = maxOf(noiseFrom, zero - rate / 20)
        var nsq = 0.0
        for (i in noiseFrom until noiseTo) nsq += full[i] * full[i]
        val noiseRms = if (noiseTo > noiseFrom) sqrt(nsq / (noiseTo - noiseFrom)) else 0.0
        val snr = if (noiseRms > 0) (20 * log10(peak / noiseRms)).toFloat() else null

        // Window: 2 ms before the peak to 60 ms after (direct sound and early reflections), Hann tail.
        val pre = rate * 2 / 1000; val post = rate * 60 / 1000
        val win = DoubleArray(pre + post) { i ->
            val src = at - pre + i
            val v = if (src in full.indices) full[src] else 0.0
            val w = if (i < pre) 0.5 - 0.5 * cos(PI * i / pre) else 0.5 + 0.5 * cos(PI * (i - pre) / post)
            v * w
        }
        val n = nextPow2(maxOf(win.size, rate / 4))
        val re = win.copyOf(n); val im = DoubleArray(n)
        fft(re, im)
        val bandsAbs = HashMap<Int, Double>()
        for (fc in OCTAVES) {
            val lo = fc / sqrt(2.0); val hi = fc * sqrt(2.0)
            var e = 0.0; var count = 0
            for (b in 1 until n / 2) {
                val f = b.toDouble() * rate / n
                if (f >= lo && f < hi) { e += re[b] * re[b] + im[b] * im[b]; count++ }
            }
            if (count > 0) bandsAbs[fc] = 10 * log10(e / count + 1e-30)
        }
        val ref = listOf(500, 1000, 2000).mapNotNull { bandsAbs[it] }
        val bands = if (ref.isEmpty()) null else {
            val m = ref.average()
            OCTAVES.filter { it in bandsAbs }.associateWith { Math.round((bandsAbs[it]!! - m) * 10) / 10f }
        }
        return SweepResult(at - zero, corr, snr?.let { Math.round(it * 10) / 10f }, bands)
    }

    // ── K-weighted loudness (BS.1770) ──────────────────────────────────────

    /** A biquad (direct form I), coefficients normalised by a0. */
    class Biquad(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    /**
     * K-weighting filter for [rate]: the BS.1770 high-shelf and high-pass, designed for any rate
     * from their analogue parameters (as pyloudnorm does), so 16 kHz works too.
     */
    class KWeighting(rate: Int) {
        private val shelf: Biquad
        private val hp: Biquad
        init {
            shelf = run {
                val g = 3.999843853973347; val q = 0.7071752369554196; val fc = 1681.974450955533
                val a = Math.pow(10.0, g / 40)
                val w = 2 * PI * fc / rate
                val alpha = sin(w) / (2 * q)
                val c = cos(w)
                val sa = 2 * sqrt(a) * alpha
                val b0 = a * ((a + 1) + (a - 1) * c + sa)
                val b1 = -2 * a * ((a - 1) + (a + 1) * c)
                val b2 = a * ((a + 1) + (a - 1) * c - sa)
                val a0 = (a + 1) - (a - 1) * c + sa
                val a1 = 2 * ((a - 1) - (a + 1) * c)
                val a2 = (a + 1) - (a - 1) * c - sa
                Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
            }
            hp = run {
                val q = 0.5003270373238773; val fc = 38.13547087602444
                val k = tan(PI * fc / rate)
                val norm = 1 / (1 + k / q + k * k)
                Biquad(norm, -2 * norm, norm, 2 * (k * k - 1) * norm, (1 - k / q + k * k) * norm)
            }
        }
        fun process(x: Double) = hp.process(shelf.process(x))
    }

    /** Accumulates K-weighted energy of 16-bit samples; [loudness] in LUFS-like dB (full scale sine ≈ -3). */
    class Loudness(rate: Int) {
        private val k = KWeighting(rate)
        private val rate = rate
        private var sumSq = 0.0
        var samples = 0L
            private set
        fun add(frame: ShortArray) {
            for (s in frame) { val y = k.process(s / 32768.0); sumSq += y * y }
            samples += frame.size
        }
        fun add(x: DoubleArray) {
            for (s in x) { val y = k.process(s); sumSq += y * y }
            samples += x.size
        }
        val seconds: Float get() = samples.toFloat() / rate
        val loudness: Float?
            get() = if (samples == 0L) null else (-0.691 + 10 * log10(sumSq / samples + 1e-12)).toFloat().coerceAtLeast(-100f)
        fun reset() { sumSq = 0.0; samples = 0 }
    }

    // ── Delay by cross-correlation ─────────────────────────────────────────

    /**
     * Lag (in samples, 0..[maxLag]) at which [y] best matches [x] delayed (y[i] ≈ x[i - lag]),
     * by FFT cross-correlation, with the peak over the mean as a confidence. Null if empty.
     */
    fun bestLag(x: DoubleArray, y: DoubleArray, maxLag: Int): Pair<Int, Float>? {
        if (x.isEmpty() || y.isEmpty() || maxLag <= 0) return null
        val rev = DoubleArray(x.size) { x[x.size - 1 - it] }
        val c = convolve(y, rev)
        // c[x.size - 1 + lag] = sum y[i + lag] * x[i]
        val zero = x.size - 1
        var best = 0.0; var at = -1; var sum = 0.0; var count = 0
        for (lag in 0..maxLag) {
            val idx = zero + lag
            if (idx >= c.size) break
            val a = kotlin.math.abs(c[idx]); sum += a; count++
            if (a > best) { best = a; at = lag }
        }
        if (at < 0 || count == 0 || sum == 0.0) return null
        return at to (best / (sum / count)).toFloat()
    }
}
