package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAgenda
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadReply
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ASW7E §2.1 — porta de fala por bloco (`filterVad` modo 1, nível 1):
 * - `NoSpeech` marca o bloco sem decodificar (mutante: porta desligada decodifica);
 * - erro real da porta conta como FALA, vai ao recibo e o bloco é decodificado
 *   (mutante: erro tratado como silêncio zera o bloco e some do recibo);
 * - a porta roda fora da captura e não segura a prévia (mutante: chamada inline);
 * - no Parar, a porta e o decode do último bloco correm em paralelo, e o texto
 *   só entra se a porta aprovar ou falhar;
 * - disponibilidade exige modelo + `filterVad`, sem fallback; a produção só
 *   cria a porta com o modo ligado e não tem `vadStream`.
 */
class Asw7ePortaDeFalaTest {

    private fun frames(n: Int, amp: Int): ByteArray {
        val out = ByteArray(n * 320 * 2)
        for (f in 0 until n) {
            for (i in 0 until 320) {
                val v = if (amp == 0) 0 else if (i % 2 == 0) amp else -amp
                val idx = (f * 320 + i) * 2
                out[idx] = (v and 0xFF).toByte()
                out[idx + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    /** Fala sintética com 10% de quadros fracos: p10 no piso sem corrida de 12 quietos. */
    private fun speechLike(n: Int): ByteArray = ByteArray(n * 320 * 2).also { out ->
        for (f in 0 until n) {
            val a = if (f % 4 == 3) 100 else 6_000
            for (i in 0 until 320) {
                val v = if (i % 2 == 0) a else -a
                val idx = (f * 320 + i) * 2
                out[idx] = (v and 0xFF).toByte()
                out[idx + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
    }

    private fun audio4s(): ByteArray {
        val a = frames(20, 0)
        val b = speechLike(180)
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }

    private fun tmp(): File = Files.createTempDirectory("asw7e-").toFile()

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (condition()) return true
            Thread.sleep(5L)
        }
        return condition()
    }

    private class FakeGate(
        private val outcome: PreviewBlockGateOutcome,
        private val started: CountDownLatch? = null,
        private val release: CountDownLatch? = null,
    ) : PreviewBlockSpeechGate {
        val calls = AtomicInteger()
        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            calls.incrementAndGet()
            started?.countDown()
            release?.await(5, TimeUnit.SECONDS)
            return PreviewBlockGateEvaluation(outcome, 0.01)
        }
    }

    // ---- resposta do filterVad ----

    @Test
    fun respostaDoFilterVadSeparaSemFalaDeErroReal() {
        assertEquals(PreviewBlockGateOutcome.Speech, PreviewBlockFilterVadReply.parse("OK|320|160|1|CPU"))
        assertEquals(PreviewBlockGateOutcome.NoSpeech, PreviewBlockFilterVadReply.parse("OK|320|0|0|CPU"))
        assertEquals(
            PreviewBlockGateOutcome.NoSpeech,
            PreviewBlockFilterVadReply.parse("ERRO|Silero VAD não encontrou fala"),
        )
        assertTrue(PreviewBlockFilterVadReply.parse("ERRO|não consegui carregar o modelo Silero VAD") is PreviewBlockGateOutcome.Failure)
        assertTrue(PreviewBlockFilterVadReply.parse("") is PreviewBlockGateOutcome.Failure)
        assertTrue(PreviewBlockFilterVadReply.parse("OK|malformado") is PreviewBlockGateOutcome.Failure)
        assertTrue(PreviewBlockFilterVadReply.parse("lixo") is PreviewBlockGateOutcome.Failure)
    }

    @Test
    fun portaApagaTemporariosSempre() {
        val dir = tmp()
        val falha = PreviewBlockFilterVadGate(
            modelPath = { "modelo.bin" },
            filterVad = { _, _, _, _, _ -> "ERRO|falha real" },
            tempDir = dir,
        ).evaluate(ByteArray(640), 0L, 640L)
        assertTrue(falha.outcome is PreviewBlockGateOutcome.Failure)
        assertTrue("temporários apagados no erro", dir.listFiles().orEmpty().isEmpty())

        val excecao = PreviewBlockFilterVadGate(
            modelPath = { "modelo.bin" },
            filterVad = { _, _, _, _, _ -> throw UnsatisfiedLinkError("filterVad") },
            tempDir = dir,
        ).evaluate(ByteArray(640), 0L, 640L)
        assertTrue(excecao.outcome is PreviewBlockGateOutcome.Failure)
        assertTrue("temporários apagados na exceção", dir.listFiles().orEmpty().isEmpty())

        val ok = PreviewBlockFilterVadGate(
            modelPath = { "modelo.bin" },
            filterVad = { _, _, _, _, _ -> "OK|320|160|1|CPU" },
            tempDir = dir,
        ).evaluate(ByteArray(640), 0L, 640L)
        assertEquals(PreviewBlockGateOutcome.Speech, ok.outcome)
        assertTrue("temporários apagados no sucesso", dir.listFiles().orEmpty().isEmpty())

        val semModelo = PreviewBlockFilterVadGate(
            modelPath = { null },
            filterVad = { _, _, _, _, _ -> "OK|320|160|1|CPU" },
            tempDir = dir,
        ).evaluate(ByteArray(640), 0L, 640L)
        assertTrue(semModelo.outcome is PreviewBlockGateOutcome.Failure)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        dir.deleteRecursively()
    }

    // ---- sessão: NoSpeech, Failure e Speech ----

    @Test
    fun noSpeechMarcaBlocoSemDecodificarEMutanteDaPortaDesligadaDecodifica() {
        val cache = tmp()
        val gate = FakeGate(PreviewBlockGateOutcome.NoSpeech)
        val session = PreviewBlockSession(
            cache, "gate-nospeech", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate,
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        session.onEof(pcm.size / 2L)
        assertTrue(
            "porta decide NoSpeech em thread própria",
            waitUntil { session.pendingCount() == 0 && gate.calls.get() == 1 },
        )
        val blk = session.track.blocks.single()
        assertEquals(PreviewBlockState.NO_SPEECH, blk.state)
        assertEquals("sem decodificar", 0, blk.attempts)
        assertEquals(0, session.readyPendingCount())
        assertEquals(1, gate.calls.get())
        session.close()

        // Mutante: porta desligada (gate=null) expõe o bloco ao decode.
        val mut = PreviewBlockSession(cache, "gate-off", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = null)
        mut.onCapturePcm(pcm)
        mut.onEof(pcm.size / 2L)
        assertTrue("mutante da porta desligada decodifica", mut.pendingCount() > 0)
        assertEquals(PreviewBlockState.PENDING, mut.track.blocks.single().state)
        assertTrue("mutante não tem recibo de porta", mut.detectorFailures().isEmpty())
        mut.close()
        cache.deleteRecursively()
    }

    @Test
    fun erroDaPortaContaComoFalaERegistraRecibo() {
        val cache = tmp()
        val gate = FakeGate(PreviewBlockGateOutcome.Failure("erro real do Silero"))
        val session = PreviewBlockSession(
            cache, "gate-falha", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate,
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        session.onEof(pcm.size / 2L)
        assertTrue("bloco segue para decode", waitUntil { session.readyPendingCount() == 1 })
        assertEquals(1, session.pendingCount())
        val fails = session.detectorFailures()
        assertEquals(1, fails.size)
        assertEquals("erro real do Silero", fails[0].reason)
        val rec = session.nextPending()
        assertNotNull("o bloco com falha da porta é decodificado", rec)
        val after = session.completeDecode(
            rec!!.index,
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto reconhecido"),
        )
        assertEquals(PreviewBlockState.SUCCESS, after.state)
        session.close()
        cache.deleteRecursively()
    }

    @Test
    fun portaAprovadaDeixaBlocoProntoParaDecode() {
        val cache = tmp()
        val session = PreviewBlockSession(
            cache, "gate-ok", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = FakeGate(PreviewBlockGateOutcome.Speech),
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        session.onEof(pcm.size / 2L)
        assertTrue(waitUntil { session.readyPendingCount() == 1 })
        assertTrue("porta saudável não gera recibo de falha", session.detectorFailures().isEmpty())
        assertNotNull(session.nextPending())
        session.close()
        cache.deleteRecursively()
    }

    // ---- porta assíncrona e Parar paralelo ----

    @Test(timeout = 10_000)
    fun portaNaSeguraAPreviaNemACaptura() {
        val cache = tmp()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate(PreviewBlockGateOutcome.Speech, started = started, release = release)
        val session = PreviewBlockSession(
            cache, "gate-async", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate,
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        session.onEof(pcm.size / 2L)
        assertTrue("a porta começou", started.await(3, TimeUnit.SECONDS))
        // Captura e EOF já retornaram; a porta está presa no latch.
        assertEquals("porta em andamento", 0, session.readyPendingCount())
        assertEquals("há bloco pendente", 1, session.pendingCount())
        assertNull("o worker pode rodar a prévia (própria passada) enquanto a porta não decide", session.nextPending())
        release.countDown()
        assertTrue(waitUntil { session.readyPendingCount() == 1 })
        session.close()
        cache.deleteRecursively()
    }

    @Test(timeout = 10_000)
    fun portaNaoOcupaOMotorEAgendaRecusaSegundoDecode() {
        val cache = tmp()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate(PreviewBlockGateOutcome.Speech, started = started, release = release)
        val session = PreviewBlockSession(
            cache, "gate-motor", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate,
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        session.onEof(pcm.size / 2L)
        assertTrue("porta em andamento", started.await(3, TimeUnit.SECONDS))
        assertFalse("porta é CPU e não ocupa o motor da NPU", session.agenda.isDecoding())
        assertTrue(session.agenda.beginDecode(PreviewBlockAgenda.OWNER_BLOCK))
        // Mutante de dois decodes simultâneos: a agenda recusa e conta o evento.
        assertFalse(session.agenda.beginDecode(PreviewBlockAgenda.OWNER_PREVIEW))
        assertEquals(1, session.agenda.overlapDetected)
        session.agenda.endDecode()
        release.countDown()
        session.close()
        cache.deleteRecursively()
    }

    @Test(timeout = 10_000)
    fun pararDecodificaUltimoBlocoEmParaleloComAPorta() {
        val cache = tmp()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate(PreviewBlockGateOutcome.NoSpeech, started = started, release = release)
        val session = PreviewBlockSession(
            cache, "gate-parar", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate,
        )
        val pcm = audio4s()
        session.onCapturePcm(pcm)
        val plan = session.onStop(pcm.size / 2L, 0.0)
        assertNotNull("plano do Parar", plan)
        assertTrue("a porta do bloco aberto começou", started.await(3, TimeUnit.SECONDS))
        // Mutante (porta antes do decode) não devolveria o bloco aqui.
        val rec = session.nextStopTailPending()
        assertNotNull("decode da cauda começa sem esperar a porta", rec)
        release.countDown()
        assertEquals(
            "a porta decide NoSpeech em paralelo",
            PreviewBlockGateOutcome.NoSpeech,
            session.awaitGateOutcome(rec!!.index),
        )
        // O decode já correu; texto não entra quando a porta reprova.
        val after = session.completeDecodeNoSpeech(
            rec.index,
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto que não pode entrar"),
        )
        assertEquals(PreviewBlockState.NO_SPEECH, after.state)
        assertEquals("", after.text)
        session.close()
        cache.deleteRecursively()
    }

    // ---- disponibilidade e ausência de fallback ----

    @Test
    fun disponibilidadeExigeModeloEFilterVad() {
        val regra = PreviewSpeechRuleSettings.SELECTED
        assertEquals(PreviewBlockSpeechRule.CORTE_NO_SILENCIO, regra)
        val semModelo = PreviewDetectorAvailability.check(regra, sileroModelPresent = false, filterVadPresent = true)
        assertFalse(semModelo.available)
        assertTrue(semModelo.reason.contains("modelo Silero ausente"))
        val semFuncao = PreviewDetectorAvailability.check(regra, sileroModelPresent = true, filterVadPresent = false)
        assertFalse(semFuncao.available)
        assertTrue(semFuncao.reason.contains("filterVad"))
        val ok = PreviewDetectorAvailability.check(regra, sileroModelPresent = true, filterVadPresent = true)
        assertTrue(ok.available)
        assertTrue(
            "a regra de controle não é selecionável no app e não exige detector",
            PreviewDetectorAvailability.check(PreviewBlockSpeechRule.ASW7A2_LEGACY, false, false).available,
        )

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
        var grava = 0
        val store = StreamingEmuladoPreference.Store(
            hasStored = { true }, readStored = { true }, writeStored = { grava++ },
        )
        assertTrue(store.current())
        assertEquals("a escolha gravada não é tocada", 0, grava)
        val rotaNegada = PreviewBlockRouteAdmission.decide(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP)
        assertEquals(rotaNegada.reason, PreviewDetectorAvailability.combine(rotaNegada, ok).reason)
    }

    @Test
    fun producaoSoCriaAPortaComOModoLigadoESemVadStream() {
        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        // INT-5 §5 — a página antiga do Whisper mudou para o source set do lab.
        val labRoot = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val activity = File(labRoot, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        val session = File(root, "java/br/gov/sp/pcsp/launcher/PreviewBlockSession.kt").readText()
        val iIf = activity.indexOf("if (previewBlocksMode && PreviewSpeechRuleSettings.usesBlockGate(previewSpeechRule))")
        val iGate = activity.indexOf("PreviewBlockFilterVadGate(")
        val iArg = activity.indexOf("speechGate = previewGate")
        assertTrue("porta criada atrás do modo ligado", iIf > 0 && iGate > iIf)
        assertTrue("sessão recebe a porta", iArg > iGate)
        assertTrue(activity.contains("PreviewDetectorAvailability.combine(rota, previewDetectorAvailability(probeFilterVad))"))
        assertTrue(activity.contains("probeFilterVad = preferenciaGravada != false"))
        assertTrue(activity.contains("probeFilterVad = checked"))
        assertTrue(session.contains("private val gateActive: Boolean"))
        // A captura não chama a porta; quem a executa é a thread própria.
        val capture = session.substringAfter("fun onCapturePcm(").substringBefore("fun samplesConsumed")
        assertFalse("captura não chama gate.evaluate", capture.contains("gate!!.evaluate"))
        assertTrue("thread própria da porta", session.contains("Thread({ gateLoop() }"))
        val prod = File(root, "java/br/gov/sp/pcsp/launcher").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(
            "produção sem vadStream/WhisperSileroVadStream/PreviewSileroVad",
            prod.none {
                val t = it.readText()
                t.contains("vadStream") || it.name == "WhisperSileroVadStream.kt" || it.name == "PreviewSileroVad.kt"
            },
        )
        val cpp = File(root, "cpp/whisper_jni.cpp")
        if (cpp.isFile) {
            assertFalse("JNI sem vadStream", cpp.readText().contains("vadStream"))
        }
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
}
