package dev.livetranslate

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Log-mel spectrogram matching torchaudio's `MelSpectrogram(center=False, power=2,
 * mel_scale="htk", norm=None)` followed by `log(clamp(x, 1e-9, 1e9))` — the GigaAM v3/v4
 * front end (16 kHz, 64 mels, n_fft = window = 320, hop = 160, periodic Hann window).
 */
internal class LogMelSpectrogram(
    sampleRate: Int = 16_000,
    private val nFft: Int = 320,
    private val hop: Int = 160,
    val nMels: Int = 64,
    fMin: Double = 0.0,
    fMax: Double = sampleRate / 2.0
) {
    private val nFreq = nFft / 2 + 1
    private val window = DoubleArray(nFft) { 0.5 - 0.5 * cos(2.0 * PI * it / nFft) }
    // DFT tables with the window folded in: re/im[k * nFft + n]
    private val re = DoubleArray(nFreq * nFft)
    private val im = DoubleArray(nFreq * nFft)
    // Triangular filters, stored sparsely: bins [first[m], last[m]] with weights.
    private val first = IntArray(nMels)
    private val weights: Array<DoubleArray>

    init {
        for (k in 0 until nFreq) for (n in 0 until nFft) {
            val angle = 2.0 * PI * ((k.toLong() * n) % nFft) / nFft
            re[k * nFft + n] = window[n] * cos(angle)
            im[k * nFft + n] = -window[n] * sin(angle)
        }
        val freqs = DoubleArray(nFreq) { it * (sampleRate / 2.0) / (nFreq - 1) }
        val mMin = hzToMel(fMin)
        val mMax = hzToMel(fMax)
        val pts = DoubleArray(nMels + 2) { melToHz(mMin + (mMax - mMin) * it / (nMels + 1)) }
        weights = Array(nMels) { m ->
            val full = DoubleArray(nFreq) { k ->
                val up = (freqs[k] - pts[m]) / (pts[m + 1] - pts[m])
                val down = (pts[m + 2] - freqs[k]) / (pts[m + 2] - pts[m + 1])
                max(0.0, min(up, down))
            }
            val lo = full.indexOfFirst { it > 0.0 }.let { if (it < 0) 0 else it }
            val hi = full.indexOfLast { it > 0.0 }.let { if (it < 0) -1 else it }
            first[m] = lo
            if (hi < lo) DoubleArray(0) else full.copyOfRange(lo, hi + 1)
        }
    }

    fun frameCount(samples: Int): Int = if (samples < nFft) 0 else (samples - nFft) / hop + 1

    /** Features laid out mel-major: `out[m * frames + t]`, shape [nMels, frames]. */
    fun compute(audio: FloatArray): FloatArray {
        val frames = frameCount(audio.size)
        val out = FloatArray(nMels * frames)
        val power = DoubleArray(nFreq)
        for (t in 0 until frames) {
            val offset = t * hop
            for (k in 0 until nFreq) {
                var r = 0.0
                var i = 0.0
                val row = k * nFft
                for (n in 0 until nFft) {
                    val x = audio[offset + n].toDouble()
                    r += re[row + n] * x
                    i += im[row + n] * x
                }
                power[k] = r * r + i * i
            }
            for (m in 0 until nMels) {
                val w = weights[m]
                var acc = 0.0
                for (j in w.indices) acc += w[j] * power[first[m] + j]
                out[m * frames + t] = ln(acc.coerceIn(1e-9, 1e9)).toFloat()
            }
        }
        return out
    }

    private fun hzToMel(f: Double) = 2595.0 * log10(1.0 + f / 700.0)
    private fun melToHz(m: Double) = 700.0 * (10.0.pow(m / 2595.0) - 1.0)
}
