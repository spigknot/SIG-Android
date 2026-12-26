package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7E §2.1 — regra única do Streaming emulado no segmentador puro:
 * pausa por energia (p10+8 dB, histerese 4 dB, 800 ms, piso 2 s, sem gate de
 * início), teto de 20 s no início da corrida mais recente de ≥ 15 quadros
 * quietos (300 ms) nos últimos 10 s, com queda para o menor energia dos
 * últimos 2 s. Inclui os mutantes de teto cortando no meio da fala e de pausa
 * curta; o controle ASW7A2 fica preservado só para as 36 geometrias.
 */
class Asw7eCorteNoSilencioTest {

    /** Frames de 320 amostras; `amp` 0 = zero digital, >0 = alternância ±amp. */
    private fun frames(vararg segments: Pair<Int, Int>): ByteArray {
        val total = segments.sumOf { it.first }
        val out = ByteArray(total * 320 * 2)
        var f = 0
        for ((n, amp) in segments) {
            repeat(n) {
                for (i in 0 until 320) {
                    val v = when {
                        amp == 0 -> 0
                        i % 2 == 0 -> amp
                        else -> -amp
                    }
                    val idx = (f * 320 + i) * 2
                    out[idx] = (v and 0xFF).toByte()
                    out[idx + 1] = ((v shr 8) and 0xFF).toByte()
                }
                f++
            }
        }
        return out
    }

    /**
     * Fala sintética com quedas de energia a cada 4º quadro (10% do tempo),
     * para o p10 ficar no piso e o estado de energia entrar/sair como em fala
     * real; nenhuma corrida de 12 quadros quietos.
     */
    private fun speechLike(n: Int, amp: Int = 6_000, low: Int = 100): ByteArray {
        val out = ByteArray(n * 320 * 2)
        for (f in 0 until n) {
            val a = if (f % 4 == 3) low else amp
            for (i in 0 until 320) {
                val v = if (i % 2 == 0) a else -a
                val idx = (f * 320 + i) * 2
                out[idx] = (v and 0xFF).toByte()
                out[idx + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
    }

    private fun feedChunks(seg: PreviewBlockSegmenter, bytes: ByteArray, chunk: Int): List<PreviewBlockWindow> {
        val out = ArrayList<PreviewBlockWindow>()
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunk, bytes.size - off)
            out += seg.feed(bytes, off, n)
            off += n
        }
        return out
    }

    private fun newRule() = PreviewBlockSegmenter(rule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO)

    @Test
    fun pausaDe800msFechaNoInicioDoSilencioSemGateDeInicio() {
        // 2 s de silêncio inicial, 2 s de fala, 1 s de silêncio, 1 s de fala.
        val bytes = concat(
            frames(100 to 0),
            speechLike(100),
            frames(50 to 0),
            speechLike(50),
        )
        val s = newRule()
        val blocks = s.feed(bytes) + s.finish()
        assertTrue("pausa longa fecha bloco", blocks.isNotEmpty())
        val first = blocks.first()
        assertEquals("sem gate de início: o bloco nasce no 0", 0L, first.wsSample)
        assertEquals(PreviewBlockClose.PAUSE, first.close)
        assertEquals("pausa começa no primeiro quadro quieto", 200 * 320L, first.weSample)
        assertEquals(
            "o bloco seguinte começa na mesma amostra",
            first.weSample, blocks[1].wsSample,
        )
        assertEquals(PreviewBlockSpeechRule.CORTE_NO_SILENCIO, s.rule)
    }

    @Test
    fun pausaDe300msNaoFecha() {
        // 3 s de fala, 300 ms de silêncio, 2 s de fala: 15 quadros quietos < 800 ms.
        val bytes = concat(speechLike(150), frames(15 to 0), speechLike(100))
        val s = newRule()
        val blocks = s.feed(bytes) + s.finish()
        assertTrue("nenhum fechamento por pausa com 300 ms", blocks.none { it.close == PreviewBlockClose.PAUSE })
        assertEquals(PreviewBlockClose.EOF, blocks.last().close)
    }

    @Test
    fun tetoCortaNoInicioDaCorridaRecenteDeSilencio() {
        // 15 s de fala, 300 ms de silêncio (15 quadros), 4,7 s de fala = 20 s.
        // A corrida quieta fica ANTES dos últimos 2 s: só a regra nova corta nela.
        val bytes = concat(speechLike(750), frames(15 to 0), speechLike(235))
        assertEquals(1000 * 320, bytes.size / 2)
        val s = newRule()
        val blocks = s.feed(bytes) + s.finish()
        val ceiling = blocks.first()
        assertEquals(PreviewBlockClose.CEILING, ceiling.close)
        assertEquals("corte no início do silêncio de 300 ms", 750 * 320L, ceiling.weSample)
        assertEquals("partição contígua", ceiling.weSample, blocks[1].wsSample)
        assertEquals(1000 * 320L, (1000 * 320).toLong())
        assertEquals(1000 * 320L, blocks.sumOf { it.samples })
        assertTrue(
            "mutante (só o menor energia dos últimos 2 s) não cortaria antes de 18 s",
            ceiling.weSample < 900 * 320L,
        )
    }

    @Test
    fun tetoSemCorridaDeSilencioUsaMenorEnergiaDosUltimos2s() {
        // 20 s de fala; um quadro bem fraco em 19,5 s (quadro 975) é o mínimo
        // dos últimos 2 s. Nenhuma corrida de 15 quadros quietos.
        val base = speechLike(1000)
        // Substitui o quadro 975 por amplitude 1 (mais baixo que os 100 habituais).
        for (i in 0 until 320) {
            val idx = ((975 * 320 + i) * 2)
            val v = if (i % 2 == 0) 1 else -1
            base[idx] = (v and 0xFF).toByte()
            base[idx + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val s = newRule()
        val blocks = s.feed(base) + s.finish()
        val ceiling = blocks.first()
        assertEquals(PreviewBlockClose.CEILING, ceiling.close)
        assertEquals("menor energia dos últimos 2 s", 975 * 320L, ceiling.weSample)
    }

    @Test
    fun silencioDigitalJaNasceSemFalaNoSegmentador() {
        // INT-6B §2 — bloco só de quadros quietos já nasce sem fala: no app ele
        // vira NO_SPEECH sem decodificar e sem esperar a porta do Silero.
        val bytes = frames(200 to 0)
        val s = newRule()
        val blocks = s.feed(bytes) + s.finish()
        assertEquals(1, blocks.size)
        assertFalse("sem nenhum quadro-de-fala não há candidato à porta", blocks[0].hasSpeech)
        assertEquals(PreviewBlockClose.EOF, blocks[0].close)
    }

    @Test
    fun streamingEmPedacosIgualAoDeUmaVez() {
        val total = concat(
            frames(100 to 0),
            speechLike(250),
            frames(40 to 0),
            speechLike(300),
            frames(15 to 0),
            speechLike(400),
            frames(60 to 0),
        )
        val whole = newRule()
        val ref = whole.feed(total) + whole.finish()
        for (chunk in intArrayOf(1, 7, 319, 320, 641, 4_097, 16_000)) {
            val s = newRule()
            val got = feedChunks(s, total, chunk) + s.finish()
            assertEquals("chunk=$chunk", ref, got)
        }
        assertTrue("há pausas fechadas", ref.any { it.close == PreviewBlockClose.PAUSE })
        assertEquals(total.size / 2L, ref.sumOf { it.samples })
        var prev = 0L
        for (b in ref) { assertEquals(prev, b.wsSample); prev = b.weSample }
    }

    @Test
    fun controleLegacyContinuaDisponivelParaAs36Geometrias() {
        // Literal ASW7A2: piso −48 e pausa 400 ms; default do segmentador.
        val zeros = frames(200 to 0)
        val s = PreviewBlockSegmenter()
        assertEquals(PreviewBlockSpeechRule.ASW7A2_LEGACY, s.rule)
        val blocks = s.feed(zeros) + s.finish()
        assertTrue("controle legacy emite bloco", blocks.isNotEmpty())
        assertFalse("controle legacy usa o piso absoluto na porta", blocks.first().hasSpeech)
    }
}
