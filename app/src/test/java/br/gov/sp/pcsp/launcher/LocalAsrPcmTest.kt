package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina C02 (apoio): PCM16 LE <-> float e WAV 16 kHz mono. */
class LocalAsrPcmTest {

    @Test
    fun rejectNonPcmStereoWrongRateAndTruncatedDataBeforeInference() {
        val file = Files.createTempFile("asr-header", ".wav").toFile()
        LocalAsrPcm.writeWav16Mono(file, shortArrayOf(100, -100))
        assertTrue(LocalAsrPcm.readyForInference(file))
        val good = file.readBytes()
        for ((offset, value) in listOf(20 to 3, 22 to 2, 24 to 0, 32 to 4, 34 to 8, 40 to 12)) {
            file.writeBytes(good.copyOf().also { it[offset] = value.toByte() })
            assertTrue("offset=$offset", !LocalAsrPcm.readyForInference(file))
        }
    }

    @Test
    fun shortsFloat_roundtrip32768() {
        val shorts = shortArrayOf(0, 16384, -32768, 32767, -1)
        val floats = LocalAsrPcm.shortsToFloat(shorts)
        assertEquals(0f, floats[0], 0f)
        assertEquals(0.5f, floats[1], 0f)
        assertEquals(-1f, floats[2], 0f)
        assertEquals(32767f / 32768f, floats[3], 0f)
        assertArrayEquals(shorts, LocalAsrPcm.floatsToShorts(floats))
        assertEquals(-1f, LocalAsrPcm.normalizeShort(-32768))
    }

    @Test
    fun wavWriteRead_roundtrip16kMono() {
        val dir = Files.createTempDirectory("asr-pcm").toFile()
        val samples = ShortArray(16000) { (it % 2000 - 1000).toShort() }
        val file = File(dir, "t.wav")
        LocalAsrPcm.writeWav16Mono(file, samples)
        val read = LocalAsrPcm.readWav(file)
        assertEquals(16000, read.sampleRate)
        assertEquals(1, read.channels)
        assertArrayEquals(samples, read.samples)
        assertTrue(file.length() > 44)
    }
}
