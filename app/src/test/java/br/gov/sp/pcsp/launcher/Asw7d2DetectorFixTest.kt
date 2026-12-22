package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFinalTrack
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSegmenter
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import br.gov.sp.pcsp.launcher.livestream.PreviewSileroVad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7D2 §3 — fechamento das falhas do detector de fala (a regra selecionada
 * continua a da ASW7D, `SILERO_VAD`: nenhuma célula atendeu a todos os
 * critérios na remedição):
 * 1) falha do Silero por quadro nunca descarta fala: `NaN`/exceção/provider
 *    ausente ⇒ quadro de fala, trecho registrado e recibo; mutante `NaN` como
 *    silêncio precisa ser detectado; sem adaptador NÃO há fallback para (a);
 * 2) detector ausente na abertura (modelo ou `vadStream*`) ⇒ Streaming emulado
 *    indisponível com motivo, pela mesma via da admissão por rota; escolha
 *    gravada intacta;
 * 3) modo desmarcado não abre o Silero (0 aberturas, contadas).
 */
class Asw7d2DetectorFixTest {

    private fun pcm(vararg segments: Pair<Int, Int>): ByteArray {
        val frames = segments.sumOf { it.first }
        val out = ByteArray(frames * 320 * 2)
        var f = 0
        for ((n, amp) in segments) {
            repeat(n) {
                for (i in 0 until 320) {
                    val v = if (amp == 0) 0 else if (i % 2 == 0) amp else -amp
                    val idx = (f * 320 + i) * 2
                    out[idx] = (v and 0xFF).toByte()
                    out[idx + 1] = ((v shr 8) and 0xFF).toByte()
                }
                f++
            }
        }
        return out
    }

    private fun tmp(): File = Files.createTempDirectory("asw7d2-").toFile()

    private fun seg(rule: PreviewBlockSpeechRule, prob: ((Long) -> Float)? = null) =
        PreviewBlockSegmenter(
            minPauseSamples = PreviewBlockSegmenter.MIN_PAUSE_MS_ASW7D * 16L,
            rule = rule,
            sileroProb = prob,
        )

    private class FakeVad(private val p: (Long) -> Float) : PreviewSileroVad {
        override fun accept(pcm16le: ByteArray, offset: Int, length: Int) {}
        override fun probability(windowIndex: Long): Float = p(windowIndex)
        override fun reset() {}
        override fun close() {}
    }

    // ---- 1. falha do Silero por quadro: NaN/falha = fala + recibo ----

    @Test
    fun falhaNaNdoSileroDesdeOInicioContaComoFalaEMutanteDeSilencioEpego() {
        val bytes = pcm(100 to 0, 100 to 100)
        val real = seg(PreviewBlockSpeechRule.SILERO_VAD) { Float.NaN }
        val blocks = real.feed(bytes) + real.finish()
        assertTrue("há bloco decodificável apesar da falha", blocks.any { it.hasSpeech })
        val ranges = real.sileroFailureRanges()
        assertTrue("falha registrada para o recibo", ranges.isNotEmpty())
        assertTrue("falha desde o início", ranges.first().first <= 640L)
        assertTrue("falha cobre o áudio", ranges.last().last >= bytes.size / 2L - 1000L)

        // Mutante: NaN tratado como silêncio (provider 0) ⇒ nenhum bloco com fala.
        val mutante = seg(PreviewBlockSpeechRule.SILERO_VAD) { 0f }
        val bMut = mutante.feed(bytes) + mutante.finish()
        assertTrue("mutante (NaN=silêncio) zera a fala e o teste o detecta", bMut.none { it.hasSpeech })
        assertTrue("mutante não registra falha", mutante.sileroFailureRanges().isEmpty())
    }

    @Test
    fun falhaNaNNoMeioDaSessaoRegistraSoOTrechoFalhoEMantemFala() {
        // 3 s fala, 2 s "silêncio" com NaN, 2 s fala
        val bytes = pcm(150 to 6_000, 100 to 0, 100 to 6_000)
        val real = seg(PreviewBlockSpeechRule.SILERO_VAD) { w ->
            val t = w * 512.0 / 16_000.0
            if (t >= 3.0 && t < 5.0) Float.NaN else 0.95f
        }
        val blocks = real.feed(bytes) + real.finish()
        val ranges = real.sileroFailureRanges()
        assertTrue("falha do meio registrada", ranges.isNotEmpty())
        assertTrue("início do trecho falho vem depois da 1ª fala", ranges.first().first >= 2.8 * 16_000L)
        assertTrue("fim do trecho falho fica no trecho de NaN", ranges.last().last <= 5.2 * 16_000L)
        assertTrue("o bloco final tem fala", blocks.last().hasSpeech)
        assertTrue("blocos após a fala inicial seguem com fala", blocks.drop(1).all { it.hasSpeech })

        // Mutante: NaN como silêncio ⇒ a pausa de 2 s fecha bloco e nenhuma falha é registrada.
        val mutante = seg(PreviewBlockSpeechRule.SILERO_VAD) { w ->
            val t = w * 512.0 / 16_000.0
            if (t >= 3.0 && t < 5.0) 0f else 0.95f
        }
        val bMut = mutante.feed(bytes) + mutante.finish()
        assertTrue("mutante registra pausa que o real (NaN=fala) não fecha", bMut.any { it.close.name == "PAUSE" })
        assertTrue("mutante não tem falha registrada", mutante.sileroFailureRanges().isEmpty())
        assertTrue("o real não fecha bloco na pausa de NaN", blocks.none { it.close.name == "PAUSE" })
    }

    @Test
    fun falhaNaNNoBlocoDoPararContaComoFalaESegueParaDecode() {
        val bytes = pcm(100 to 6_000, 100 to 0)
        val real = seg(PreviewBlockSpeechRule.SILERO_VAD) { w ->
            if (w * 512.0 / 16_000.0 < 2.0) 0.95f else Float.NaN
        }
        val blocks = real.feed(bytes) + real.finish(kind = br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose.STOP)
        val last = blocks.last()
        assertTrue("bloco do Parar com fala (falha conta como fala)", last.hasSpeech)
        val ranges = real.sileroFailureRanges()
        assertTrue("trecho falho inclui o fim do bloco do Parar", ranges.any { it.last >= bytes.size / 2L - 1000L })
        val track = PreviewBlockFinalTrack()
        for (b in blocks) track.addClosed(b)
        assertTrue("o bloco do Parar entra na fila de decode", track.pendingCount() > 0)
        assertFalse("o bloco do Parar não é NO_SPEECH", track.blocks.last().state == PreviewBlockState.NO_SPEECH)

        val mutante = seg(PreviewBlockSpeechRule.SILERO_VAD) { w ->
            if (w * 512.0 / 16_000.0 < 2.0) 0.95f else 0f
        }
        val bMut = mutante.feed(bytes) + mutante.finish(kind = br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose.STOP)
        val tMut = PreviewBlockFinalTrack()
        for (b in bMut) tMut.addClosed(b)
        assertTrue("mutante fecha NO_SPEECH na cauda", tMut.blocks.last().state == PreviewBlockState.NO_SPEECH)
    }

    @Test
    fun sessaoComProviderNaNContaFalhaComoFalaEregistraTrechoNoRecibo() {
        val session = PreviewBlockSession(
            tmp(), "sessao-nan", speechRule = PreviewBlockSpeechRule.SILERO_VAD,
            sileroVad = FakeVad { Float.NaN },
        )
        val bytes = pcm(200 to 6_000) // 4 s
        session.onCapturePcm(bytes)
        session.onEof(bytes.size / 2L)
        assertTrue("bloco com fala vira decode", session.pendingCount() > 0)
        assertTrue("nenhum bloco do trecho falho vira NO_SPEECH", session.track.blocks.none { it.state == PreviewBlockState.NO_SPEECH && it.wsSample > 0L })
        val fails = session.detectorFailures()
        assertTrue("recibo registra o trecho falho", fails.isNotEmpty())
        assertTrue("falha começa no primeiro quadro com janela (≤ 640 amostras)", fails.first().wsSample <= 640L)
        assertTrue(fails.last().weSample >= bytes.size / 2L - 1000L)
        session.close()
    }

    @Test
    fun falhaNoBlocoDoPararPelaSessaoMantemPlanoeDecode() {
        val session = PreviewBlockSession(
            tmp(), "sessao-nan-parar", speechRule = PreviewBlockSpeechRule.SILERO_VAD,
            sileroVad = FakeVad { Float.NaN },
        )
        val bytes = pcm(200 to 6_000)
        session.onCapturePcm(bytes)
        val plan = session.onStop(bytes.size / 2L, 0.0)
        assertNotNull("bloco aberto com fala (NaN=fala) tem plano do Parar", plan)
        assertTrue("há parte decodificável no plano", plan!!.parts.isNotEmpty())
        val rec = session.nextStopTailPending()
        assertNotNull("cauda do Parar entra em decode", rec)
        assertTrue("falha do trecho registrada", session.detectorFailures().isNotEmpty())
        session.close()
    }

    @Test
    fun sessaoComSileroSaudavelNaoRegistraFalha() {
        val session = PreviewBlockSession(
            tmp(), "sessao-ok", speechRule = PreviewBlockSpeechRule.SILERO_VAD,
            sileroVad = FakeVad { 0.95f },
        )
        val bytes = pcm(200 to 6_000)
        session.onCapturePcm(bytes)
        session.onEof(bytes.size / 2L)
        assertTrue("há bloco com fala", session.track.blocks.any { it.state == PreviewBlockState.PENDING })
        assertTrue("provider saudável não registra falha", session.detectorFailures().isEmpty())
        session.close()
    }

    @Test
    fun semAdaptadorNaoHaFallbackParaLimiarRelativoEFalhaContaComoFala() {
        val session = PreviewBlockSession(tmp(), "sem-fallback", speechRule = PreviewBlockSpeechRule.SILERO_VAD)
        assertEquals(
            "a regra pedida é a efetiva: nada de cair para NOISE_RELATIVE (a)",
            PreviewBlockSpeechRule.SILERO_VAD, session.rule,
        )
        val bytes = pcm(200 to 6_000)
        session.onCapturePcm(bytes)
        session.onEof(bytes.size / 2L)
        assertTrue("provider ausente = falha = fala decodificada", session.pendingCount() > 0)
        assertTrue("recibo registra a falha do provider ausente", session.detectorFailures().isNotEmpty())
        session.close()
    }

    // ---- 2. admissão do detector pela via da admissão por rota ----

    @Test
    fun semDetectorOmodoFicaIndisponivelComMotivoPelaAdmissaoDaRota() {
        val regra = PreviewSpeechRuleSettings.SELECTED
        assertEquals("a ASW7D2 não elegeu regra nova; a seleção continua a da ASW7D", PreviewBlockSpeechRule.SILERO_VAD, regra)
        val semModelo = PreviewDetectorAvailability.check(regra, sileroModelPresent = false, streamNativePresent = true)
        assertFalse(semModelo.available)
        assertTrue(semModelo.reason.contains("modelo Silero ausente"))
        val semNativo = PreviewDetectorAvailability.check(regra, sileroModelPresent = true, streamNativePresent = false)
        assertFalse(semNativo.available)
        assertTrue(semNativo.reason.contains("vadStream"))
        val ok = PreviewDetectorAvailability.check(regra, sileroModelPresent = true, streamNativePresent = true)
        assertTrue(ok.available)
        assertTrue(PreviewDetectorAvailability.check(PreviewBlockSpeechRule.NOISE_RELATIVE, false, false).available)

        val rotaOk = PreviewBlockRouteAdmission.decide(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_NPU)
        assertTrue("rota ORT NPU medida deve admitir", rotaOk.available)
        val combinada = PreviewDetectorAvailability.combine(rotaOk, semModelo)
        assertFalse("detector ausente barra a admissão", combinada.available)
        assertEquals(PreviewBlockAdmissionStatus.INDISPONIVEL, combinada.status)
        assertEquals(rotaOk.cost20sMaxS, combinada.cost20sMaxS)
        val decisao = StreamingEmuladoDecision.decidir(true, "Large V3 Turbo", combinada)
        assertTrue(decisao.pedido)
        assertFalse(decisao.liberado)
        assertTrue(decisao.bloqueadoPelaRota)
        assertTrue(decisao.motivo.contains("modelo Silero ausente"))
        // a escolha gravada não é tocada: decisão é pura; o store só grava no toque
        var grava = 0
        val store = StreamingEmuladoPreference.Store(
            hasStored = { true }, readStored = { true }, writeStored = { grava++ },
        )
        assertTrue(store.current())
        assertEquals(0, grava)
        // rota negada tem prioridade no motivo
        val rotaNegada = PreviewBlockRouteAdmission.decide(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP)
        assertFalse(rotaNegada.available)
        assertEquals(rotaNegada.reason, PreviewDetectorAvailability.combine(rotaNegada, ok).reason)

        // O caminho da Activity usa a combinação na admissão e abre o Silero
        // atrás do wrapper do modo; o fallback sileroVad→NOISE_RELATIVE não existe.
        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val src = File(root, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        assertTrue(src.contains("PreviewDetectorAvailability.combine(rota, previewDetectorAvailability())"))
        assertTrue(src.contains("openPreviewSileroVadIfMode(previewBlocksMode)"))
        assertTrue(src.contains("sileroVad = previewSileroVad"))
        assertFalse(src.contains("blockGate ="))
    }

    // ---- 3. modo desmarcado: 0 aberturas ----

    @Test
    fun modoDesmarcadoNaoAbreSileroEContaAsAberturas() {
        var aberturas = 0
        val fake = FakeVad { 0.95f }
        assertNull(openPreviewSileroVadIfMode(false) { aberturas++; fake })
        assertEquals("modo desmarcado: 0 aberturas", 0, aberturas)
        assertNotNull(openPreviewSileroVadIfMode(true) { aberturas++; fake })
        assertEquals("modo marcado: 1 abertura", 1, aberturas)

        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val src = File(root, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        val iOpen = src.indexOf("openPreviewSileroVadIfMode(previewBlocksMode)")
        val iStream = src.indexOf("WhisperSileroVadStream.open")
        assertTrue("Silero só abre dentro do wrapper do modo", iOpen > 0 && iStream > iOpen)
        assertEquals(
            "uma única chamada de abertura no caminho do modo",
            1, Regex("WhisperSileroVadStream\\.open\\(").findAll(src).count(),
        )
    }

    @Test
    fun reciboDeclaraFalhaETrechoEmMs() {
        val json = PreviewDetectorReceipt.fields(
            listOf(
                PreviewDetectorFailure(16_000L, 32_000L, "modelo \"Silero\" ausente"),
                PreviewDetectorFailure(64_000L, 64_320L, "NaN"),
            ),
        )
        assertTrue(json.contains("\"detector_falhas\":2"))
        assertTrue(json.contains("\"detector_falhas_trechos\":[[1000,2000],[4000,4020]]"))
        assertTrue(json.contains("modelo \\\"Silero\\\" ausente"))
        assertTrue(PreviewDetectorReceipt.fields(emptyList()).contains("\"detector_falhas\":0"))
    }

    @Test
    fun sileroFailureRangesZeramNoReset() {
        val s = seg(PreviewBlockSpeechRule.SILERO_VAD) { Float.NaN }
        s.feed(pcm(50 to 0)) + s.finish()
        assertTrue(s.sileroFailureRanges().isNotEmpty())
        s.reset()
        assertTrue(s.sileroFailureRanges().isEmpty())
    }
}
