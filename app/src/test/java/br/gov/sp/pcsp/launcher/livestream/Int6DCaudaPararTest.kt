package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * INT-6D §2 — a cauda do Parar espera a porta ANTES do motor.
 *
 * Cenários (todos em `CORTE_NO_SILENCIO` com porta injetada):
 *  A) porta lenta que responde NoSpeech dentro do limite não chama o motor;
 *  B) na cauda, porta e motor nunca rodam juntos (Speech decodifica uma vez);
 *  C) tempo esgotado decodifica e não perde a última palavra;
 *  D) falha + vazio -> nova consulta NoSpeech termina SUCCESS sem parcial;
 *  E) falha + vazio -> nova consulta Speech/vazio retenta e termina parcial;
 *  F) cancelar durante a espera encerra sem decodificar;
 *  G) EOF e conclusão já esperam a porta antes de chamar o motor.
 */
class Int6DCaudaPararTest {

    private fun tmp(): File = Files.createTempDirectory("int6d-").toFile()

    private fun pcmBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Fala sintética com quedas a cada 4º quadro (mesma do Int6CPreservacaoFalaTest). */
    private fun speechLike(frames: Int, amp: Int = 6_000, low: Int = 100): ShortArray =
        ShortArray(frames * 320) { i ->
            val f = i / 320
            val a = if (f % 4 == 3) low else amp
            (if (i % 2 == 0) a else -a).toShort()
        }

    private fun silence(frames: Int): ShortArray = ShortArray(frames * 320)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
    }

    /**
     * Porta com roteiro: cada chamada consome (resultado, atraso em ms) e marca
     * se uma avaliação está em curso no instante da chamada.
     */
    private class RoteiroGate(
        private val roteiro: List<Pair<PreviewBlockGateOutcome, Long>>,
    ) : PreviewBlockSpeechGate {
        val calls = AtomicInteger()
        val emCurso = AtomicBoolean(false)
        val inicioMs = AtomicLong(-1L)
        val fimMs = AtomicLong(-1L)
        /** Instante em que a porta terminou para cada bloco (chave ws-we). */
        val fimPorBloco = java.util.concurrent.ConcurrentHashMap<String, Long>()

        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            val n = calls.getAndIncrement()
            val (outcome, atraso) = roteiro.getOrElse(n) { roteiro.last() }
            emCurso.set(true)
            inicioMs.compareAndSet(-1L, System.nanoTime() / 1_000_000L)
            try {
                if (atraso > 0L) Thread.sleep(atraso)
            } finally {
                emCurso.set(false)
                val agora = System.nanoTime() / 1_000_000L
                fimMs.set(agora)
                fimPorBloco["$wsSample-$weSample"] = agora
            }
            return PreviewBlockGateEvaluation(outcome, atraso / 1000.0)
        }
    }

    /** Motor roteirizado que registra se a porta estava em curso na chamada. */
    private class RoteiroEngine(
        private val script: List<PreviewBlockDecode>,
        private val gateEmCurso: (() -> Boolean)? = null,
        private val gateFimDoBloco: ((Long, Long) -> Long?)? = null,
        private val atrasoDecodeMs: Long = 0L,
    ) : PreviewBlockEngine {
        val calls = AtomicInteger()
        val viuGateEmCurso = AtomicBoolean(false)
        /** Motor chamado para um bloco cuja porta ainda não tinha resposta. */
        val viuBlocoSemPorta = AtomicBoolean(false)
        val inicioMs = AtomicLong(-1L)

        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
            val n = calls.getAndIncrement()
            inicioMs.compareAndSet(-1L, System.nanoTime() / 1_000_000L)
            if (gateEmCurso?.invoke() == true) viuGateEmCurso.set(true)
            if (gateFimDoBloco != null && gateFimDoBloco.invoke(record.wsSample, record.weSample) == null) {
                viuBlocoSemPorta.set(true)
            }
            if (atrasoDecodeMs > 0L) Thread.sleep(atrasoDecodeMs)
            return script.getOrElse(n) { script.last() }
        }

        override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode = decodeLiveBlock(record)
    }

    private class StubPreview : PreviewBlockPreviewEngine {
        override fun isFinalized(): Boolean = false
        override fun isStopRequested(): Boolean = false
        override fun isFinalApplied(): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun capturedSamples(): Long = 0L
        override fun onTick(): LivePassPlan? = null
        override fun traces(): List<LiveStreamTrace> = emptyList()
        override fun onPassCompleted(
            plan: LivePassPlan,
            decode: LiveWindowDecode,
            preempted: Boolean,
            decodeStartedAtMs: Long?,
        ): LivePassOutcome? = null
        override fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? = null
        override fun requestStop(atMs: Long) {}
        override fun noteSourceFailure() {}
        override fun cancel() {}
        override fun readWindowPcmDetailed(
            wsSample: Long,
            weSample: Long,
            padSamples: Long,
        ): LivePcmWindowRead = LivePcmWindowRead(
            bytes = ByteArray(0), requestedBytes = 0L, deliveredBytes = 0L,
            requestedSamples = 0L, deliveredSamples = 0L, padSamples = 0L,
            origin = "teste", alignment = "ok", audioCompleto = false,
            retainedFromSample = 0L, retainedToSample = 0L,
        )
    }

    private fun session(cache: File, id: String, gate: PreviewBlockSpeechGate): PreviewBlockSession =
        PreviewBlockSession(
            cache, id,
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = gate,
            previewProbesEnabled = false,
        )

    private fun orchestrator(
        s: PreviewBlockSession,
        engine: PreviewBlockEngine,
        stopGateTimeoutMs: Long = PreviewBlockSession.STOP_GATE_TIMEOUT_MS,
        isUserCancelled: () -> Boolean = { false },
    ): PreviewBlockOrchestrator = PreviewBlockOrchestrator(
        session = s,
        preview = StubPreview(),
        blockEngine = engine,
        previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
        idleSleepMs = 0L,
        stopGateTimeoutMs = stopGateTimeoutMs,
        isUserCancelled = isUserCancelled,
    )

    private fun sucesso(texto: String = "texto completo fim") =
        PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, texto, route = "mesma-rota")

    private fun vazio() =
        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota")

    // ---------------------------------------------------------------- A

    @Test(timeout = 30_000)
    fun portaLentaNoSpeechDentroDoLimiteNaoChamaMotor() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.NoSpeech to 120L))
        val engine = RoteiroEngine(listOf(sucesso()), { gate.emCurso.get() })
        val s = session(cache, "int6d-a", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            assertEquals("NoSpeech dentro do limite: o motor não pode ser chamado", 0, engine.calls.get())
            assertEquals(1, gate.calls.get())
            assertEquals(PreviewBlockState.NO_SPEECH, s.blocksSnapshot().last().state)
            assertFalse(s.exportText(total).contains("[PARCIAL"))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- B / C1

    @Test(timeout = 30_000)
    fun portaEMotorNuncaRodamJuntosNaCaudaESpeechDecodificaUmaVez() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 150L))
        val engine = RoteiroEngine(listOf(sucesso("a última palavra")), { gate.emCurso.get() })
        val s = session(cache, "int6d-b", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            assertFalse("motor chamado com a porta ainda em curso", engine.viuGateEmCurso.get())
            assertEquals("Speech decodifica uma vez", 1, engine.calls.get())
            assertTrue(
                "o motor só pode começar depois de a porta terminar (gate fim=${gate.fimMs.get()}, motor=${engine.inicioMs.get()})",
                engine.inicioMs.get() >= gate.fimMs.get(),
            )
            val b = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.SUCCESS, b.state)
            assertEquals(1, b.attempts)
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            assertTrue(s.exportText(total).contains("última palavra"))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- C2

    @Test(timeout = 30_000)
    fun tempoEsgotadoDecodificaENaoPerdeAUltimaPalavra() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 500L))
        val engine = RoteiroEngine(listOf(sucesso("texto inteiro última palavra")), { gate.emCurso.get() })
        val s = session(cache, "int6d-c", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 100L).drainStopTail()
            assertEquals("tempo esgotado decodifica uma vez", 1, engine.calls.get())
            assertTrue("a espera limitada precede o motor", engine.inicioMs.get() - gate.inicioMs.get() >= 90L)
            // Tempo esgotado da espera NÃO é veredito de falha da porta: a
            // avaliação real continua; só se a decodificação vier vazia é que
            // a porta é consultada de novo (com o motor parado).
            assertTrue(
                "tempo esgotado da espera não pode virar Failure da porta: ${s.gateInfos().map { it.outcome }}",
                s.gateInfos().none { it.outcome == "Failure" },
            )
            val texto = s.exportText(total)
            assertTrue("a última palavra não pode sumir: $texto", texto.contains("última palavra"))
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            assertEquals(PreviewBlockState.SUCCESS, s.blocksSnapshot().last().state)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun tempoEsgotadoComDecodeVazioENovaConsultaNoSpeechEncerraSemParcial() {
        val cache = tmp()
        // A primeira espera estoura (50 ms); a porta real termina aos 70 ms e
        // a nova consulta (com o motor parado) recebe NoSpeech.
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.NoSpeech to 70L))
        val engine = RoteiroEngine(listOf(vazio()))
        val s = session(cache, "int6d-c-timeout-nospeech", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 50L).drainStopTail()
            assertEquals("a cauda decodifica UMA vez (vazia)", 1, engine.calls.get())
            assertEquals(1, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.NO_SPEECH, cauda.state)
            assertEquals("sem retentativa depois de NoSpeech confirmado", 1, cauda.attempts)
            val texto = s.exportText(total)
            assertFalse("sem parcial: $texto", texto.contains("[PARCIAL"))
            assertTrue(
                "tempo esgotado da espera segue sem Failure da porta",
                s.gateInfos().none { it.outcome == "Failure" },
            )
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- D

    /**
     * Sessão com um bloco anterior já resolvido SUCCESS (fala) + bloco aberto
     * finalizado pelo Parar. O bloco anterior é cadastrado na porta (chamada 1).
     */
    private fun sessaoComBlocoAnterior(cache: File, id: String): Pair<PreviewBlockSession, RoteiroGate> {
        val gate = RoteiroGate(
            listOf(
                PreviewBlockGateOutcome.Speech to 5L,             // bloco anterior (pausa)
                PreviewBlockGateOutcome.Failure("Silero falhou") to 5L, // cauda
                PreviewBlockGateOutcome.NoSpeech to 5L,           // nova consulta
            ),
        )
        val s = session(cache, id, gate)
        val pcmAntes = concat(speechLike(120), silence(60))
        assertTrue(s.onCapturePcm(pcmBytes(pcmAntes)))
        val primeira = s.nextPending(waitForGate = true, waitTimeoutMs = 5_000L)
        assertNotNull("o bloco anterior precisa fechar pela pausa", primeira)
        s.completeDecode(
            primeira!!.index,
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "bloco anterior", route = "teste"),
        )
        val pcmCauda = speechLike(20)
        assertTrue(s.onCapturePcm(pcmBytes(pcmCauda)))
        val totalSamples = (pcmAntes.size + pcmCauda.size).toLong()
        assertNotNull(s.onStop(totalSamples, inFlightRemainingMs = 0.0))
        return s to gate
    }

    @Test(timeout = 30_000)
    fun falhaSeguidaDeNoSpeechNaNovaConsultaTerminaSuccessSemParcial() {
        val cache = tmp()
        val (s, gate) = sessaoComBlocoAnterior(cache, "int6d-d")
        val engine = RoteiroEngine(listOf(vazio()))
        try {
            val total = s.blocksSnapshot().last().weSample
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            assertEquals("só a primeira decodificação (vazia) da cauda", 1, engine.calls.get())
            assertEquals("porta consultada de novo antes da retentativa", 3, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.NO_SPEECH, cauda.state)
            assertEquals("sem retentativa após NoSpeech confirmado", 1, cauda.attempts)
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            val texto = s.exportText(total)
            assertTrue(texto.contains("bloco anterior"))
            assertFalse("sem parcial: $texto", texto.contains("[PARCIAL"))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- E

    @Test(timeout = 30_000)
    fun falhaSeguidaDeSpeechComTextoVazioTerminaParcial() {
        val cache = tmp()
        val gate = RoteiroGate(
            listOf(
                PreviewBlockGateOutcome.Failure("Silero falhou") to 5L,
                PreviewBlockGateOutcome.Speech to 5L,
            ),
        )
        val engine = RoteiroEngine(listOf(vazio(), vazio()))
        val s = session(cache, "int6d-e", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            assertEquals("retenta uma vez após nova consulta Speech", 2, engine.calls.get())
            assertEquals("nova consulta à porta antes da retentativa", 2, gate.calls.get())
            val b = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.FAILED, b.state)
            assertEquals(2, b.attempts)
            assertEquals(JobTerminalState.PARTIAL, s.terminal(total))
            val texto = s.exportText(total)
            assertTrue("parcial com intervalo: $texto", texto.contains("[PARCIAL 00:00-00:00]"))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- F

    @Test(timeout = 30_000)
    fun cancelarDuranteEsperaDaPortaEncerraSemDecodificar() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 1_500L))
        val engine = RoteiroEngine(listOf(sucesso()), { gate.emCurso.get() })
        val s = session(cache, "int6d-f", gate)
        val cancelado = AtomicBoolean(false)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine, stopGateTimeoutMs = 5_000L) { cancelado.get() }
            val t = Thread { orch.drainStopTail() }
            t.start()
            val limite = System.nanoTime() + 3_000_000_000L
            while (gate.calls.get() == 0 && System.nanoTime() < limite) Thread.sleep(5)
            assertTrue("a porta precisa ter começado", gate.calls.get() > 0)
            // Dá tempo de a cauda entrar na espera (a porta leva 1,5 s).
            Thread.sleep(200)
            cancelado.set(true)
            t.join(5_000L)
            assertFalse("a cauda precisa encerrar ao cancelar", t.isAlive)
            assertEquals("cancelar durante a espera não decodifica", 0, engine.calls.get())
            assertEquals(JobTerminalState.CANCELLED, s.terminal(total))
        } finally {
            cancelado.set(true)
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- G

    @Test(timeout = 30_000)
    fun eofJaEsperaAPortaAntesDoMotor() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 150L))
        val engine = RoteiroEngine(
            listOf(sucesso("fim do eof")),
            { gate.emCurso.get() },
            { ws, we -> gate.fimPorBloco["$ws-$we"] },
        )
        val s = session(cache, "int6d-g-eof", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            s.onEof(total)
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainEofBlocks()
            assertEquals(1, engine.calls.get())
            assertFalse("EOF chamou o motor com a porta em curso", engine.viuGateEmCurso.get())
            assertFalse("EOF chamou o motor sem a porta deste bloco", engine.viuBlocoSemPorta.get())
            assertEquals(PreviewBlockState.SUCCESS, s.blocksSnapshot().last().state)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 60_000)
    fun conclusaoJaEsperaAPortaAntesDoMotor() {
        val cache = tmp()
        // constRms: o teto de 20 s fecha um bloco e deixa outro aberto (fila).
        val pcm = ShortArray(1100 * 320) { i -> if (i % 2 == 0) 1500.toShort() else (-1500).toShort() }
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 150L))
        val engine = RoteiroEngine(
            listOf(sucesso("conclusao")),
            { gate.emCurso.get() },
            { ws, we -> gate.fimPorBloco["$ws-$we"] },
        )
        val s = session(cache, "int6d-g-conclusao", gate)
        try {
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine, stopGateTimeoutMs = 1_000L)
            orch.drainStopTail()
            assertEquals("só a cauda do Parar decodificou no T1", 1, engine.calls.get())
            assertTrue("a conclusão precisa ter bloco pendente", s.conclusionPending())
            orch.runConclusion()
            assertEquals("cauda + bloco do teto na conclusão", 2, engine.calls.get())
            // A porta pode estar avaliando OUTRO bloco enquanto a cauda decodifica
            // (blocos distintos); a prova é a porta DESTE bloco já resolvida.
            assertFalse("conclusão chamou o motor sem a porta do bloco", engine.viuBlocoSemPorta.get())
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- INT-7 §2
    // Texto devolvido pelo motor depois de a espera antes do motor esgotar:
    // a porta é consultada de novo com o motor parado. NoSpeech confirmado
    // descarta o texto do motor; Speech/falha/novo tempo esgotado o mantêm.

    /**
     * O caso da auditoria: a porta responde NoSpeech ENQUANTO o motor ainda
     * trabalha e devolve texto. Até a INT-6D esse texto era publicado.
     */
    @Test(timeout = 30_000)
    fun noSpeechQueChegaDuranteOMotorDescartaTextoDoMotor() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.NoSpeech to 150L))
        val engine = RoteiroEngine(
            listOf(sucesso("frase inventada no silencio absoluto")),
            { gate.emCurso.get() },
            atrasoDecodeMs = 150L,
        )
        val s = session(cache, "int7-nospeech-durante-motor", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 100L).drainStopTail()
            assertEquals("o motor trabalhou uma vez", 1, engine.calls.get())
            assertEquals("a segunda consulta encontra o veredito já decidido", 1, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.NO_SPEECH, cauda.state)
            assertEquals("sem retentativa depois de NoSpeech confirmado", 1, cauda.attempts)
            assertEquals(JobTerminalState.NO_SPEECH, s.terminal(total))
            val texto = s.exportText(total)
            assertFalse("o texto do motor não pode aparecer: $texto", texto.contains("frase inventada"))
            assertFalse("sem parcial: $texto", texto.contains("[PARCIAL"))
            assertTrue(
                "tempo esgotado da espera não pode virar Failure da porta: ${s.gateInfos().map { it.outcome }}",
                s.gateInfos().none { it.outcome == "Failure" },
            )
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** A porta responde NoSpeech durante a SEGUNDA espera (depois do motor). */
    @Test(timeout = 30_000)
    fun noSpeechQueChegaNaNovaEsperaDescartaTexto() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.NoSpeech to 150L))
        val engine = RoteiroEngine(listOf(sucesso("outra frase inventada")))
        val s = session(cache, "int7-nospeech-na-nova-espera", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 100L).drainStopTail()
            assertEquals(1, engine.calls.get())
            assertEquals(1, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.NO_SPEECH, cauda.state)
            assertEquals(JobTerminalState.NO_SPEECH, s.terminal(total))
            val texto = s.exportText(total)
            assertFalse("o texto do motor não pode aparecer: $texto", texto.contains("frase inventada"))
            assertFalse("sem parcial: $texto", texto.contains("[PARCIAL"))
            assertTrue(
                "sem Failure da porta: ${s.gateInfos().map { it.outcome }}",
                s.gateInfos().none { it.outcome == "Failure" },
            )
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun speechTardioMantemTextoInteiroInclusiveAUltimaPalavra() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 150L))
        val textoInteiro = "texto inteiro sem perder a última palavra"
        val engine = RoteiroEngine(listOf(sucesso(textoInteiro)))
        val s = session(cache, "int7-speech-tardio", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 100L).drainStopTail()
            assertEquals(1, engine.calls.get())
            assertEquals(1, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.SUCCESS, cauda.state)
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            val texto = s.exportText(total)
            assertTrue("texto inteiro, inclusive a última palavra: $texto", texto.contains(textoInteiro))
            assertTrue(
                "Speech tardio não vira Failure: ${s.gateInfos().map { it.outcome }}",
                s.gateInfos().none { it.outcome == "Failure" },
            )
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun portaTravadaMantemTextoComT1Ate3sESemFailure() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 3_000L))
        val texto = "texto mantido mesmo com a porta travada"
        val engine = RoteiroEngine(listOf(sucesso(texto)))
        val s = session(cache, "int7-porta-travada", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val t0 = System.nanoTime()
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            val t1Ms = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("T1 deve ser até 3 s: $t1Ms ms", t1Ms <= 3_000L)
            assertTrue("a segunda espera de 1 s precisa ocorrer antes de manter o texto: $t1Ms ms", t1Ms >= 1_800L)
            assertEquals(1, engine.calls.get())
            assertEquals(1, gate.calls.get())
            val cauda = s.blocksSnapshot().last()
            assertEquals(PreviewBlockState.SUCCESS, cauda.state)
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            assertTrue("texto mantido: ${s.exportText(total)}", s.exportText(total).contains(texto))
            assertTrue(
                "porta travada não registra Failure: ${s.gateInfos().map { it.outcome }}",
                s.gateInfos().none { it.outcome == "Failure" },
            )
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun cancelarNaNovaEsperaNaoPublicaTexto() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 3_000L))
        val texto = "texto que nao pode ser publicado"
        val engine = RoteiroEngine(listOf(sucesso(texto)))
        val s = session(cache, "int7-cancelar-na-nova-espera", gate)
        val cancelado = AtomicBoolean(false)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine, stopGateTimeoutMs = 1_000L) { cancelado.get() }
            val t = Thread { orch.drainStopTail() }
            t.start()
            val limite = System.nanoTime() + 5_000_000_000L
            while (engine.calls.get() == 0 && System.nanoTime() < limite) Thread.sleep(5)
            assertEquals("o motor precisa ter devolvido texto", 1, engine.calls.get())
            // O motor acabou de voltar (≈1 s); a segunda espera vai até ≈2 s.
            Thread.sleep(150L)
            cancelado.set(true)
            t.join(5_000L)
            assertFalse("a cauda precisa encerrar ao cancelar", t.isAlive)
            assertEquals(JobTerminalState.CANCELLED, s.terminal(total))
            val exportado = s.exportText(total)
            assertFalse("cancelar na segunda espera não publica o texto: $exportado", exportado.contains("texto que nao pode"))
            assertEquals("não decodifica de novo", 1, engine.calls.get())
        } finally {
            cancelado.set(true)
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun portaQueRespondeuATempoNaoGeraSegundaConsulta() {
        val cache = tmp()
        val gate = RoteiroGate(listOf(PreviewBlockGateOutcome.Speech to 5L))
        val texto = "texto com porta a tempo"
        val engine = RoteiroEngine(listOf(sucesso(texto)))
        val s = session(cache, "int7-porta-a-tempo", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            orchestrator(s, engine, stopGateTimeoutMs = 1_000L).drainStopTail()
            assertEquals("porta a tempo não é consultada de novo", 1, gate.calls.get())
            assertEquals(1, engine.calls.get())
            assertEquals(PreviewBlockState.SUCCESS, s.blocksSnapshot().last().state)
            assertTrue(s.exportText(total).contains(texto))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }
}
