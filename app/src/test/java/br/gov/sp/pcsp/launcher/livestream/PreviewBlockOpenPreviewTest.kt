package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewBlockSession
import br.gov.sp.pcsp.launcher.PreviewModeDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7E3 §2.1 — motor da prévia do BLOCO ABERTO:
 * janela = início do bloco aberto → áudio atual (≤ 20 s, nunca áudio de bloco
 * fechado), sem confirmação (COMMITTED/FORCED/LocalAgreement), passada ruim
 * mantém a hipótese anterior e vai ao recibo, bloco novo roda sem esperar a
 * cadência, hipótese nunca entra na exportação.
 */
class PreviewBlockOpenPreviewTest {

    private fun tmp(): File = Files.createTempDirectory("asw7e3-open-").toFile()

    private fun frames(n: Int, amp: Int): ByteArray {
        val out = ByteArray(n * 320 * 2)
        var f = 0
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
        return out
    }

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
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    private fun prefixBlock(): ByteArray = concat(frames(100, 0), speechLike(100), frames(50, 0))

    private fun newSession(cache: File, id: String): PreviewBlockSession =
        PreviewBlockSession(cache, id, speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO)

    private fun feedBoth(session: PreviewBlockSession, capture: LiveStreamSession, bytes: ByteArray) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(640, bytes.size - off)
            val slice = bytes.copyOfRange(off, off + n)
            assertTrue("captura aceita", session.onCapturePcm(slice))
            capture.writePcm16(slice)
            off += n
        }
    }

    private fun resolvePending(session: PreviewBlockSession, text: String = "b") {
        var guard = 0
        while (guard++ < 100) {
            val rec = session.nextPending() ?: break
            session.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "$text${rec.index}"))
        }
    }

    private fun engine(
        session: PreviewBlockSession,
        capture: LiveStreamSession,
        stepMs: Long = 1_250L,
        maxWindowSamples: Long = PreviewBlockOpenPreview.MAX_WINDOW_MS * 16L,
    ): PreviewBlockOpenPreview = PreviewBlockOpenPreview(
        session = session,
        capture = capture,
        cadenceStepMs = { stepMs },
        clockMs = { 0L },
        maxWindowSamples = maxWindowSamples,
    )

    @Test
    fun janelaComecaNoInicioDoBlocoAbertoENaoIncluiBlocoFechado() {
        val cache = tmp()
        val session = newSession(cache, "janela-bloco")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, prefixBlock())
            val block0 = session.blocksSnapshot().single()
            resolvePending(session)
            assertEquals(PreviewBlockState.SUCCESS, session.blocksSnapshot().single().state)
            feedBoth(session, capture, speechLike(100))
            val openStart = session.openBlockStartSample()
            assertEquals("bloco aberto começa no fim do fechado", block0.weSample, openStart)
            val plan = eng.onTick()
            assertNotNull("há fala no bloco aberto", plan)
            assertEquals("janela não recua para o bloco finalizado", block0.weSample, plan!!.wsSample)
            assertTrue("janela termina no áudio atual", plan.weSample <= session.samplesConsumed())
            assertTrue("janela de bloco aberto", plan.wsSample < plan.weSample)
            assertEquals("sem pad", 0L, plan.padSamples)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun janelaNaoPassaDoTetoDe20s() {
        val cache = tmp()
        val session = newSession(cache, "janela-20s")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            // 10 s de fala contínua, sem pausa: o bloco aberto tem 10 s.
            feedBoth(session, capture, speechLike(500))
            val plan = eng.onTick()
            assertNotNull(plan)
            assertTrue("janela ≤ 20 s", plan!!.weSample - plan.wsSample <= 20_000L * 16L)
            assertEquals("início no bloco aberto", 0L, plan.wsSample)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun passadaAceitaSubstituiHipoteseDoMesmoBloco() {
        val cache = tmp()
        val session = newSession(cache, "substitui")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, speechLike(100))
            val p1 = eng.onTick()!!
            val o1 = eng.onPassCompleted(p1, LiveWindowDecode(words = listOf("tres", "palavras")), false, 0L)!!
            assertTrue(o1.previewAccepted)
            assertEquals("tres palavras", o1.previewHypothesis)
            assertEquals("tres palavras", eng.hypothesesSnapshot()[0L])
            assertEquals("tres palavras", eng.composeDisplay().provisionalText)

            feedBoth(session, capture, speechLike(100))
            val p2 = eng.onTick()!!
            val o2 = eng.onPassCompleted(p2, LiveWindowDecode(words = listOf("quatro", "palavras")), false, 0L)!!
            assertTrue(o2.previewAccepted)
            assertEquals("a hipótese nova substitui a anterior do MESMO bloco",
                "quatro palavras", eng.hypothesesSnapshot()[0L])
            assertEquals("quatro palavras", eng.composeDisplay().fullText)
            assertFalse("sem contagem de palavras, nada da hipótese antiga fica",
                eng.composeDisplay().fullText.contains("tres"))
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun passadaRuimMantemAHipoteseAnteriorERegistraNoRecibo() {
        val cache = tmp()
        val session = newSession(cache, "passada-ruim")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, speechLike(100))
            val p1 = eng.onTick()!!
            eng.onPassCompleted(p1, LiveWindowDecode(words = listOf("primeira", "hipotese")), false, 0L)
            val baseline = eng.hypothesesSnapshot()[0L]!!

            feedBoth(session, capture, speechLike(100))
            val p2 = eng.onTick()!!
            val vazia = eng.onPassCompleted(p2, LiveWindowDecode(), false, 0L)!!
            assertFalse(vazia.previewAccepted)
            assertTrue("vazia com fala: ${vazia.previewReason}", vazia.previewReason!!.contains("vazia com fala"))
            assertEquals("hipótese anterior mantida", baseline, eng.hypothesesSnapshot()[0L])
            assertEquals(baseline, eng.composeDisplay().provisionalText)

            feedBoth(session, capture, speechLike(100))
            val p3 = eng.onTick()!!
            val loop = eng.onPassCompleted(
                p3,
                LiveWindowDecode(words = listOf("loop"), telemetry = LiveDecodeTelemetry(loopAbortado = true)),
                false, 0L,
            )!!
            assertFalse(loop.previewAccepted)
            assertEquals("loop", loop.previewReason)
            assertEquals("hipótese anterior mantida", baseline, eng.hypothesesSnapshot()[0L])

            feedBoth(session, capture, speechLike(100))
            val p4 = eng.onTick()!!
            val truncada = eng.onPassCompleted(
                p4,
                LiveWindowDecode(words = listOf("truncada"), telemetry = LiveDecodeTelemetry(truncado = true)),
                false, 0L,
            )!!
            assertFalse(truncada.previewAccepted)
            assertEquals("truncada", truncada.previewReason)
            assertEquals("hipótese anterior mantida", baseline, eng.hypothesesSnapshot()[0L])
            val ruins = eng.passInfos().filter { !it.accepted }
            assertEquals(3, ruins.size)
            assertTrue(ruins.all { it.hypothesisChars == baseline.length })
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun silencioPuroNaoGeraPassadaDePrevia() {
        val cache = tmp()
        val session = newSession(cache, "silencio")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, frames(100, 0))
            assertNull("silêncio puro não agenda passada", eng.onTick())
            assertTrue(eng.passInfos().isEmpty())
            assertTrue(eng.composeDisplay().fullText.isEmpty())
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun blocoNovoRodaSemEsperarACadencia() {
        val cache = tmp()
        val session = newSession(cache, "bloco-novo")
        val capture = LiveStreamSession()
        val eng = engine(session, capture, stepMs = 5_000L)
        try {
            // Bloco 0 fecha e é transcrito.
            feedBoth(session, capture, prefixBlock())
            val block0 = session.blocksSnapshot().single()
            resolvePending(session)
            // Bloco 1 aberto com 2 s de fala: primeira passada.
            feedBoth(session, capture, speechLike(100))
            val p1 = eng.onTick()!!
            assertEquals(block0.weSample, p1.wsSample)
            eng.onPassCompleted(p1, LiveWindowDecode(words = listOf("um")), false, 0L)
            val weAposPrimeira = p1.weSample
            // Mais 1 s de fala: ainda não passou o passo de 5 s.
            feedBoth(session, capture, speechLike(50))
            assertNull("mesmo bloco respeita a cadência", eng.onTick())
            // Fecha o bloco 1 por pausa, transcreve, abre o bloco 2 com fala.
            feedBoth(session, capture, frames(50, 0))
            assertTrue("bloco 1 fechou", session.blocksSnapshot().size >= 2)
            resolvePending(session)
            val open2 = session.openBlockStartSample()
            feedBoth(session, capture, speechLike(100))
            assertTrue("menos de 5 s de áudio novos", session.samplesConsumed() - weAposPrimeira < 5_000L * 16L)
            val p2 = eng.onTick()
            assertNotNull("bloco novo roda logo em seguida", p2)
            assertEquals("janela do bloco novo começa no início dele", open2, p2!!.wsSample)
            assertFalse("não reusa o bloco anterior", p2.wsSample == p1.wsSample)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun semConfirmacaoNemCommitedForced() {
        val cache = tmp()
        val session = newSession(cache, "sem-confirmacao")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, speechLike(100))
            val plan = eng.onTick()!!
            val out = eng.onPassCompleted(plan, LiveWindowDecode(words = listOf("livre", "solta")), false, 0L)!!
            assertTrue(out.previewAccepted)
            assertEquals("kCommit=0", 0, out.result?.kCommit)
            assertFalse("sem forced", out.result?.forced ?: false)
            assertFalse("sem partial", out.result?.partial ?: false)
            assertEquals("", out.result?.committedText ?: "x")
            assertEquals("", out.result?.forcedText ?: "x")
            assertTrue("contrato não foi alimentado", capture.traces.isEmpty())
            assertTrue("sem COMMITTED do ASW-LA2", capture.committedText().isEmpty())
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun hipoteseNuncaEntraNoTextoFinal() {
        val cache = tmp()
        val session = newSession(cache, "export")
        val capture = LiveStreamSession()
        val eng = engine(session, capture)
        try {
            feedBoth(session, capture, prefixBlock())
            resolvePending(session, "final")
            feedBoth(session, capture, speechLike(100))
            val plan = eng.onTick()!!
            eng.onPassCompleted(plan, LiveWindowDecode(words = listOf("HIPOTESE", "PROVISORIA")), false, 0L)
            assertTrue(eng.composeDisplay().fullText.contains("HIPOTESE"))
            val exportado = session.exportText(session.samplesConsumed())
            assertFalse("exportação não contém hipótese: $exportado", exportado.contains("HIPOTESE"))
            assertTrue("exportação mantém o texto final do bloco resolvido", exportado.contains("final0"))
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test
    fun tetoDeJanelaDoMotorE20s() {
        assertEquals(20_000L, PreviewBlockOpenPreview.MAX_WINDOW_MS)
        val cache = tmp()
        val session = newSession(cache, "teto")
        val capture = LiveStreamSession()
        val eng = engine(session, capture, maxWindowSamples = 5_000L * 16L)
        try {
            feedBoth(session, capture, speechLike(500))
            val plan = eng.onTick()!!
            assertTrue("mutante sem teto passaria de 20 s", plan.weSample - plan.wsSample <= 5_000L * 16L)
            assertEquals("clamp mantém o áudio mais recente", session.samplesConsumed(), plan.weSample)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }
}
