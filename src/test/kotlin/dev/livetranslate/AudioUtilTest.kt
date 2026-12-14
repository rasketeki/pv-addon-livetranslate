package dev.livetranslate

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AudioUtilTest {
    @Test
    fun `pause starts inside a packet containing speech`() {
        assertEquals(3, AudioUtil.trailingSilenceSamples(shortArrayOf(1200, -900, 0, 30, -20), 600))
    }

    @Test
    fun `entirely silent packet contributes its full length`() {
        assertEquals(960, AudioUtil.trailingSilenceSamples(ShortArray(960), 600))
    }

    @Test
    fun `speech at end resets silence including negative PCM limit`() {
        assertEquals(0, AudioUtil.trailingSilenceSamples(shortArrayOf(0, 0, Short.MIN_VALUE), 600))
        assertEquals(0, AudioUtil.trailingSilenceSamples(shortArrayOf(0, -600), 600))
    }

    @Test
    fun `empty packet adds no silence`() {
        assertEquals(0, AudioUtil.trailingSilenceSamples(shortArrayOf(), 600))
    }

    private fun sine(rate: Int, freq: Double, seconds: Double, amp: Double = 10_000.0) =
        ShortArray((rate * seconds).toInt()) { (amp * sin(2 * PI * freq * it / rate)).toInt().toShort() }

    private fun rms(x: ShortArray, from: Int = 0, to: Int = x.size): Double {
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return sqrt(s / (to - from))
    }

    /** Correlation with a reference sine at [freq]: ~amplitude/√2 when the tone is preserved at the right pitch. */
    private fun toneLevel(x: ShortArray, rate: Int, freq: Double): Double {
        var re = 0.0
        var im = 0.0
        val from = x.size / 4
        val to = x.size * 3 / 4
        for (i in from until to) {
            re += x[i] * sin(2 * PI * freq * i / rate)
            im += x[i] * kotlin.math.cos(2 * PI * freq * i / rate)
        }
        return sqrt(re * re + im * im) * 2 / (to - from) / sqrt(2.0)
    }

    @Test
    fun `every Plasmo Voice server rate is resampled to 16 kHz at the right pitch`() {
        for (rate in listOf(8_000, 16_000, 24_000, 48_000)) {
            val input = sine(rate, 440.0, 1.0)
            val out = AudioUtil.resample(input, rate)
            assertEquals(16_000, out.size, "length for $rate Hz")
            val level = toneLevel(out, 16_000, 440.0)
            assertTrue(abs(level - 10_000 / sqrt(2.0)) < 200, "440 Hz tone preserved from $rate Hz (got $level)")
        }
    }

    @Test
    fun `content above the new Nyquist frequency is filtered instead of aliased`() {
        val out = AudioUtil.resample(sine(48_000, 12_000.0, 1.0), 48_000)
        assertTrue(rms(out, 200, out.size - 200) < 300, "12 kHz must not alias into 16 kHz audio")
    }

    @Test
    fun `stereo is mixed down to mono`() {
        assertEquals(listOf<Short>(150, -50), AudioUtil.toMono(shortArrayOf(100, 200, -100, 0), stereo = true).toList())
        val mono = shortArrayOf(1, 2, 3)
        assertTrue(mono === AudioUtil.toMono(mono, stereo = false))
    }

    @Test
    fun `normalization gain is capped`() {
        val quiet = shortArrayOf(100, -100)
        assertEquals(100f * 5f / 32768f, AudioUtil.pcm16ToFloat(quiet, maxGain = 5f)[0], 1e-6f)
        val loud = shortArrayOf(16000)
        assertEquals(0.95f, AudioUtil.pcm16ToFloat(loud, maxGain = 20f)[0], 1e-4f)
    }

    @Test
    fun `wav header describes 16 kHz mono PCM`() {
        val wav = AudioUtil.wav(shortArrayOf(1, -1))
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(wav.size - 8, b.getInt(4))
        assertEquals(1, b.getShort(22).toInt())   // channels
        assertEquals(16_000, b.getInt(24))        // rate
        assertEquals(4, b.getInt(40))             // data bytes
    }
}
