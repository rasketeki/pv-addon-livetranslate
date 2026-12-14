package dev.livetranslate

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogMelSpectrogramTest {
    private val mel = LogMelSpectrogram()

    @Test
    fun `frame count matches GigaAM's non-centered STFT`() {
        assertEquals(0, mel.frameCount(319))
        assertEquals(1, mel.frameCount(320))
        assertEquals(99, mel.frameCount(16_000))
        assertEquals(64 * 99, mel.compute(FloatArray(16_000)).size)
    }

    @Test
    fun `silence is clamped to log of 1e-9`() {
        val out = mel.compute(FloatArray(1_000))
        assertTrue(out.all { kotlin.math.abs(it - ln(1e-9).toFloat()) < 1e-4f })
    }

    @Test
    fun `a pure tone lands in the HTK mel band of its frequency`() {
        val freq = 1_000.0
        val audio = FloatArray(16_000) { (0.5 * sin(2 * PI * freq * it / 16_000)).toFloat() }
        val out = mel.compute(audio)
        val frames = mel.frameCount(audio.size)
        val t = frames / 2
        val best = (0 until 64).maxBy { out[it * frames + t] }
        // Band centers are evenly spaced on the HTK mel scale between 0 Hz and 8 kHz.
        fun hzToMel(f: Double) = 2595 * log10(1 + f / 700)
        val expected = hzToMel(freq) / hzToMel(8_000.0) * 65 - 1
        assertTrue(kotlin.math.abs(best - expected) <= 1.0, "band $best, expected ≈ $expected")
    }
}
