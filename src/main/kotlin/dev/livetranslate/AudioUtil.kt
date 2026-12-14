package dev.livetranslate

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Minimal audio helpers, no external deps. */
object AudioUtil {

    /** Speech models (Whisper, GigaAM) all expect 16 kHz mono. */
    const val MODEL_RATE = 16_000

    /** Count silence at the end of a packet, including packets containing both speech and silence. */
    fun trailingSilenceSamples(samples: ShortArray, silencePeak: Int): Int {
        var count = 0
        for (i in samples.indices.reversed()) {
            if (abs(samples[i].toInt()) >= silencePeak) break
            count++
        }
        return count
    }

    fun peak(pcm: ShortArray): Int {
        var peak = 0
        for (s in pcm) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        return peak
    }

    /** Interleaved stereo → mono (average of both channels). Mono input is returned as is. */
    fun toMono(samples: ShortArray, stereo: Boolean): ShortArray {
        if (!stereo) return samples
        val out = ShortArray(samples.size / 2)
        for (i in out.indices) out[i] = ((samples[2 * i] + samples[2 * i + 1]) / 2).toShort()
        return out
    }

    /**
     * Band-limited resampling between any two integer rates (windowed-sinc, Hann window).
     * Plasmo Voice servers may run at 8, 16, 24 or 48 kHz; the old code assumed 48 kHz,
     * which fed sped-up/slowed-down audio to the recognizer on other servers.
     */
    fun resample(input: ShortArray, fromRate: Int, toRate: Int = MODEL_RATE): ShortArray {
        require(fromRate > 0 && toRate > 0) { "invalid sample rates $fromRate -> $toRate" }
        if (fromRate == toRate || input.isEmpty()) return input.copyOf()
        val kernel = kernels.computeIfAbsent(fromRate.toLong() shl 32 or toRate.toLong()) { Kernel(fromRate, toRate) }
        return kernel.apply(input)
    }

    private val kernels = ConcurrentHashMap<Long, Kernel>()

    /** Polyphase filter table for one rate pair: output j sits at input position j·down/up. */
    private class Kernel(fromRate: Int, toRate: Int) {
        private val g = gcd(fromRate, toRate)
        val up = toRate / g
        val down = fromRate / g
        // Cut-off just below the lower Nyquist frequency, in cycles per input sample.
        private val cutoff = 0.5 * min(1.0, up.toDouble() / down) * 0.92
        val half = ceil(12.0 / min(1.0, up.toDouble() / down)).toInt()
        // weights[phase][k] for input offsets -half+1 .. half
        val weights: Array<FloatArray> = Array(up) { phase ->
            val frac = phase.toDouble() / up
            val w = DoubleArray(2 * half)
            var sum = 0.0
            for (k in 0 until 2 * half) {
                val d = (k - half + 1) - frac // input index minus exact position
                val x = 2.0 * cutoff * d
                val sinc = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
                val window = if (abs(d) >= half) 0.0 else 0.5 * (1.0 + cos(PI * d / half))
                w[k] = 2.0 * cutoff * sinc * window
                sum += w[k]
            }
            FloatArray(2 * half) { (w[it] / sum).toFloat() } // unity gain at DC
        }

        fun apply(input: ShortArray): ShortArray {
            val outLen = (input.size.toLong() * up / down).toInt()
            val out = ShortArray(outLen)
            for (j in 0 until outLen) {
                val pos = j.toLong() * down
                val base = (pos / up).toInt()
                val w = weights[(pos % up).toInt()]
                var acc = 0.0
                for (k in w.indices) {
                    val idx = base + k - half + 1
                    if (idx >= 0 && idx < input.size) acc += w[k] * input[idx]
                }
                out[j] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            return out
        }

        private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }

    /**
     * 16-bit PCM -> float [-1, 1], peak-normalized.
     * Proximity voice is distance-attenuated, so far players arrive quiet and recognition
     * accuracy drops sharply on low-level audio. Gain is capped at [maxGain] so background
     * noise isn't blown up to speech level.
     */
    fun pcm16ToFloat(pcm: ShortArray, maxGain: Float = 20f): FloatArray {
        val peak = peak(pcm)
        val gain = if (peak > 0) (0.95f * 32768f / peak).coerceAtMost(maxGain.coerceAtLeast(1f)) else 1f
        val out = FloatArray(pcm.size)
        for (i in pcm.indices) out[i] = (pcm[i] * gain / 32768.0f).coerceIn(-1f, 1f)
        return out
    }

    /** 16 kHz mono PCM16 as a WAV file (for HTTP speech APIs). */
    fun wav(pcm: ShortArray, rate: Int = MODEL_RATE): ByteArray {
        val data = pcm.size * 2
        val buf = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buf.put("data".toByteArray()).putInt(data)
        for (s in pcm) buf.putShort(s)
        return buf.array()
    }
}
