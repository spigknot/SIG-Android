package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * ASW7A §2.2 — prova do segmentador C20-X0: regra parametrizada, streaming em
 * pedaços (inclusive byte ímpar), pausa/piso/teto e identidade amostra a amostra
 * com as 36 geometrias da ASW6A quando o PCM selado é informado por ambiente.
 */
class PreviewBlockSegmenterTest {

    private fun pcm(samples: Int, amp: Int = 10_000, quietFrom: Int = -1, quietTo: Int = -1): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i in quietFrom until quietTo) 0 else {
                val phase = (i % 40)
                if (phase < 20) amp else -amp
            }
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun feedInChunks(seg: PreviewBlockSegmenter, bytes: ByteArray, chunk: Int): List<PreviewBlockWindow> {
        val out = ArrayList<PreviewBlockWindow>()
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunk, bytes.size - off)
            out += seg.feed(bytes, off, n)
            off += n
        }
        return out
    }

    @Test
    fun pausaDe400msFechaBlocoNoInicioEProximoComecaNaMesmaAmostra() {
        // 3 s de tom, 0,8 s de silêncio, 2,2 s de tom: pausa confirmada com
        // início no primeiro quadro quieto; o bloco seguinte começa nessa amostra.
        val s = PreviewBlockSegmenter()
        val silenceStart = 3 * 16_000
        val silenceEnd = silenceStart + 8 * 1_600
        val bytes = pcm(6 * 16_000, quietFrom = silenceStart, quietTo = silenceEnd)
        val blocks = feedInChunks(s, bytes, 4_096) + s.finish()
        assertEquals(2, blocks.size)
        assertEquals(0L, blocks[0].wsSample)
        assertEquals(PreviewBlockClose.PAUSE, blocks[0].close)
        assertEquals(silenceStart.toLong(), blocks[0].weSample)
        assertEquals(blocks[0].weSample, blocks[1].wsSample)
        assertEquals(6 * 16_000L, blocks[1].weSample)
        assertEquals(6 * 16_000L, blocks.sumOf { it.samples })
        assertTrue(blocks[0].samples >= PreviewBlockSegmenter.FLOOR_MS * 16L)
    }

    @Test
    fun pausaAntesDoPisoNaoFecha() {
        // 1 s de tom + 0,8 s de silêncio + 3,2 s de tom: a pausa não pode fechar
        // porque o bloco ainda não atingiu o piso de 2 s; o bloco continua.
        val s = PreviewBlockSegmenter()
        val silenceStart = 16_000
        val silenceEnd = silenceStart + 8 * 1_600
        val bytes = pcm(5 * 16_000, quietFrom = silenceStart, quietTo = silenceEnd)
        val blocks = feedInChunks(s, bytes, 1_003) + s.finish()
        assertEquals(1, blocks.size)
        assertEquals(0L, blocks[0].wsSample)
        assertEquals(5 * 16_000L, blocks[0].weSample)
        assertEquals(PreviewBlockClose.EOF, blocks[0].close)
    }

    @Test
    fun tetoDe20sCortaNoQuadroDeMenorEnergiaDosUltimos2s() {
        // 26 s de tom, com um quadro de energia baixa 0,4 s antes do teto
        // (quadro 980 = início em 19,6 s). O corte tem de cair nesse quadro e a
        // partição continua na mesma amostra.
        val total = 26 * 16_000
        val lowFrame = 980
        val bytes = ByteArray(total * 2)
        var i = 0
        while (i < total) {
            val v = if (i / 320 == lowFrame) 50 else if (i % 2 == 0) 9_000 else -9_000
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            i++
        }
        val s = PreviewBlockSegmenter()
        val blocks = feedInChunks(s, bytes, 8_191) + s.finish()
        assertEquals(2, blocks.size)
        assertEquals(PreviewBlockClose.CEILING, blocks[0].close)
        assertEquals(lowFrame * 320L, blocks[0].weSample)
        assertEquals(blocks[0].weSample, blocks[1].wsSample)
        assertEquals(total.toLong(), blocks[1].weSample)
        assertEquals(total.toLong(), blocks.sumOf { it.samples })
    }

    @Test
    fun streamingEmPedacosIgualAoDeUmaVezComByteImpar() {
        // Sinal com pausas e um teto de 20 s: o resultado não depende do tamanho
        // dos pedaços (inclusive 1 byte, 320 e 4.097 bytes).
        val total = 50 * 16_000
        val bytes = ByteArray(total * 2)
        var i = 0
        while (i < total) {
            val quiet = (i in 4 * 16_000 until 4 * 16_000 + 6_400) ||
                (i in 30 * 16_000 until 30 * 16_000 + 8_000)
            val v = if (quiet) 0 else if (i % 3 == 0) 7_000 else -5_000
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            i++
        }
        val one = PreviewBlockSegmenter()
        val ref = one.feed(bytes) + one.finish()
        for (chunk in intArrayOf(1, 7, 319, 320, 641, 4_097)) {
            val s = PreviewBlockSegmenter()
            val got = feedInChunks(s, bytes, chunk) + s.finish()
            assertEquals("chunk=$chunk", ref, got)
        }
        assertTrue("há blocos por pausa/teto", ref.size >= 3)
        assertEquals(total.toLong(), ref.sumOf { it.samples })
        var previousEnd = 0L
        for (b in ref) {
            assertEquals(previousEnd, b.wsSample)
            assertTrue(b.weSample > b.wsSample)
            previousEnd = b.weSample
        }
        assertEquals(total.toLong(), previousEnd)
    }

    @Test
    fun identidadeComAs36GeometriasDaLong300s() {
        val pcmPath = System.getenv("ASW7A_LONG_PCM")?.trim().orEmpty()
        assumeTrue("ASW7A_LONG_PCM não informado", pcmPath.isNotEmpty())
        val file = File(pcmPath)
        assumeTrue("PCM ausente: $pcmPath", file.isFile)
        val bytes = file.readBytes()
        assertEquals("9.600.000 bytes", 9_600_000, bytes.size)
        val s = PreviewBlockSegmenter()
        // Alimenta em pedaços como o microfone entregaria (tamanhos variados).
        val sizes = intArrayOf(4_096, 1_021, 8_192, 639, 3_201, 16_000)
        val got = ArrayList<PreviewBlockWindow>()
        var off = 0
        var k = 0
        while (off < bytes.size) {
            val n = minOf(sizes[k % sizes.size], bytes.size - off)
            got += s.feed(bytes, off, n)
            off += n
            k++
        }
        got += s.finish()
        assertEquals("36 blocos", 36, got.size)
        assertEquals("geometrias pinadas", EXPECTED_36, got.map { it.wsSample to it.weSample })
        assertEquals(4_800_000L, got.sumOf { it.samples })
        assertEquals(0L, got.first().wsSample)
        assertEquals(4_800_000L, got.last().weSample)
        for (i in 1 until got.size) assertEquals(got[i - 1].weSample, got[i].wsSample)
        for (b in got) {
            assertTrue("floor", b.samples >= PreviewBlockSegmenter.FLOOR_MS * 16L)
            assertTrue("ceiling", b.samples <= PreviewBlockSegmenter.CEILING_MS * 16L)
        }
    }

    @Test
    fun minEnergyCutEscolheQuadroDeMenorEnergiaNoIntervalo() {
        val s = PreviewBlockSegmenter()
        val total = 10 * 16_000
        val bytes = ByteArray(total * 2)
        for (i in 0 until total) {
            val v = if (i / 320 == 200) 0 else 8_000
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        s.feed(bytes)
        val cut = s.minEnergyCut(0L, total.toLong(), 7 * 16_000L)
        assertNotNull(cut)
        assertEquals(200 * 320L, cut)
    }

    @Test
    fun silencioDigitalNaoTemFalaELowSpeechDe200Tem() {
        val zeros = ByteArray(4 * 16_000 * 2)
        val s = PreviewBlockSegmenter()
        val blocks = s.feed(zeros) + s.finish()
        assertTrue("há bloco no silêncio", blocks.isNotEmpty())
        assertTrue("nenhum bloco de silêncio digital tem fala", blocks.none { it.hasSpeech })
        val real = PreviewBlockFinalTrack()
        for (b in blocks) real.addClosed(b)
        val total = 4L * 16_000L
        assertEquals("0 decodes no silêncio", 0, real.pendingCount())
        assertEquals(JobTerminalState.NO_SPEECH, real.terminal(total))
        assertEquals("", real.exportText(total))

        // 12 quadros (240 ms) de amplitude 200 (≈ -44,3 dBFS > piso -48) = fala.
        fun frames(hiCount: Int, total: Int): ByteArray {
            val out = ByteArray(total * 320 * 2)
            for (f in 0 until total) {
                val v = if (f < hiCount) 200 else 0
                for (i in 0 until 320) {
                    val idx = (f * 320 + i) * 2
                    out[idx] = (v and 0xFF).toByte()
                    out[idx + 1] = ((v shr 8) and 0xFF).toByte()
                }
            }
            return out
        }
        val s12 = PreviewBlockSegmenter()
        s12.feed(frames(12, 200))
        assertTrue("240 ms contíguos = fala", s12.blockHasSpeech(0, 12 * 320))
        val s11 = PreviewBlockSegmenter()
        s11.feed(frames(11, 200))
        assertTrue("220 ms (< 240 ms) não é fala", !s11.blockHasSpeech(0, 11 * 320))
        val s11gap11 = PreviewBlockSegmenter()
        s11gap11.feed(frames(11, 200) + frames(0, 1) + frames(11, 100))
        assertTrue("11 + 11 quadros separados não é 240 ms contíguos", !s11gap11.blockHasSpeech(0, 23 * 320))
    }

    @Test
    fun mutantePortaDeFalaDesligadaFalhaNoSilencio() {
        val s = PreviewBlockSegmenter()
        val blocks = s.feed(ByteArray(4 * 16_000 * 2)) + s.finish()
        assertTrue(blocks.isNotEmpty() && blocks.none { it.hasSpeech })
        // Mutante obrigatório: porta desligada = todo bloco com hasSpeech=true.
        val mutante = PreviewBlockFinalTrack()
        for (b in blocks) mutante.addClosed(b.copy(hasSpeech = true))
        assertTrue("mutante cria blocos para decodificar", mutante.pendingCount() > 0)
        assertTrue(
            "a asserção de 0 decodes no F-SILENCIO falharia com o mutante",
            runCatching { assertEquals(0, mutante.pendingCount()) }.isFailure,
        )
        val real = PreviewBlockFinalTrack()
        for (b in blocks) real.addClosed(b)
        assertEquals(0, real.pendingCount())
    }

    companion object {
        /** 36 geometrias `(ws, we)` observadas na ASW6A/C20-X0 e no banco ASW6B5. */
        val EXPECTED_36: List<Pair<Long, Long>> = listOf(
            0L to 79_680L, 79_680L to 188_480L, 188_480L to 306_240L,
            306_240L to 407_680L, 407_680L to 517_120L, 517_120L to 632_320L,
            632_320L to 733_120L, 733_120L to 847_040L, 847_040L to 950_400L,
            950_400L to 1_062_080L, 1_062_080L to 1_176_640L, 1_176_640L to 1_277_440L,
            1_277_440L to 1_390_720L, 1_390_720L to 1_502_080L, 1_502_080L to 1_613_760L,
            1_613_760L to 1_725_760L, 1_725_760L to 1_819_520L, 1_819_520L to 1_936_000L,
            1_936_000L to 2_076_480L, 2_076_480L to 2_393_600L, 2_393_600L to 2_508_160L,
            2_508_160L to 2_614_400L, 2_614_400L to 2_779_520L, 2_779_520L to 2_901_760L,
            2_901_760L to 3_210_880L, 3_210_880L to 3_320_320L, 3_320_320L to 3_352_320L,
            3_352_320L to 3_564_480L, 3_564_480L to 3_814_080L, 3_814_080L to 3_990_720L,
            3_990_720L to 4_142_720L, 4_142_720L to 4_234_240L, 4_234_240L to 4_349_440L,
            4_349_440L to 4_562_880L, 4_562_880L to 4_739_520L, 4_739_520L to 4_800_000L,
        )
    }
}
