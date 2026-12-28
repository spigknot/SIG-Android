package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ASW7E2 §3.3 — vacina da SESSÃO INTEIRA do modo "Streaming emulado".
 *
 * Usa a sessão real (`PreviewBlockSession`), a thread da porta, a agenda, a
 * orquestração e o motor REAL da prévia do bloco aberto (`PreviewBlockOpenPreview`,
 * ASW7E3) sobre a sessão de captura real; os decodificadores de bloco/prévia e a
 * porta são simulados. O teste da
 * LONG-300S alimenta o PCM em pedaços de 20 ms e espera cada bloco ser
 * resolvido antes de alimentar o próximo (blocos chegando **espaçados** — o
 * mutante sem acordar a fila da porta só avalia o primeiro e falha aqui).
 * Também cobre os quatro momentos do Parar (fila vazia, bloco anterior
 * pendente, bloco em voo e porta ainda avaliando), porta lenta/travada/erro,
 * exceção no decode, cancelamento/saída da tela e 200 ciclos de abrir/fechar.
 */
class Asw7e2SessaoInteiraTest {

    private fun tmp(): File = Files.createTempDirectory("asw7e2-").toFile()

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

    /** 2 s de silêncio + 2 s de fala + 1 s de silêncio: fecha o bloco 0 na pausa. */
    private fun prefixBlock(): ByteArray = concat(frames(100, 0), speechLike(100), frames(50, 0))

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(1)
        }
        return condition()
    }

    private fun feed(
        session: PreviewBlockSession,
        preview: PreviewUnderTest,
        bytes: ByteArray,
        chunk: Int = 640,
        afterChunk: (() -> Unit)? = null,
    ) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunk, bytes.size - off)
            val slice = if (n == bytes.size && off == 0) bytes else bytes.copyOfRange(off, off + n)
            assertTrue("captura aceita", session.onCapturePcm(slice))
            preview.capture.writePcm16(slice)
            off += n
            afterChunk?.invoke()
        }
    }

    private fun startLoop(orch: PreviewBlockOrchestrator): Pair<Thread, AtomicReference<Throwable?>> {
        val error = AtomicReference<Throwable?>(null)
        val thread = Thread {
            try {
                orch.runLoop()
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        thread.start()
        return thread to error
    }

    private class FakeGate(
        private val handler: (Int, Long, Long) -> PreviewBlockGateEvaluation,
    ) : PreviewBlockSpeechGate {
        val calls = AtomicInteger()
        val keys: MutableList<Pair<Long, Long>> = java.util.Collections.synchronizedList(ArrayList())
        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            keys.add(wsSample to weSample)
            return handler(calls.incrementAndGet(), wsSample, weSample)
        }
    }

    private class FakeBlockEngine(
        private val handler: (PreviewBlockRecord) -> PreviewBlockDecode,
    ) : PreviewBlockEngine {
        val calls = AtomicInteger()
        val indices: MutableList<Int> = java.util.Collections.synchronizedList(ArrayList())
        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode = invoke(record)
        override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode = invoke(record)
        private fun invoke(record: PreviewBlockRecord): PreviewBlockDecode {
            calls.incrementAndGet()
            indices.add(record.index)
            return handler(record)
        }
    }

    /**
     * ASW7E3 §2.3 — motor REAL da prévia do bloco aberto, com a sessão de
     * captura real (`LiveStreamSession`) usada só como dona do áudio/Parar; o
     * decodificador da prévia é o `previewDecoder` de cada teste.
     */
    private class PreviewUnderTest(session: PreviewBlockSession) : PreviewBlockPreviewEngine {
        val capture = LiveStreamSession()
        val engine = PreviewBlockOpenPreview(
            session = session,
            capture = capture,
            cadenceStepMs = { 1_250L },
        )
        val captured: Long get() = engine.capturedSamples()
        fun stop(atMs: Long = System.nanoTime() / 1_000_000L) { engine.requestStop(atMs) }
        override fun isFinalized(): Boolean = engine.isFinalized()
        override fun isStopRequested(): Boolean = engine.isStopRequested()
        override fun isFinalApplied(): Boolean = engine.isFinalApplied()
        override fun isCancelled(): Boolean = engine.isCancelled()
        override fun capturedSamples(): Long = engine.capturedSamples()
        override fun onTick(): LivePassPlan? = engine.onTick()
        override fun traces(): List<LiveStreamTrace> = engine.traces()
        override fun onPassCompleted(
            plan: LivePassPlan,
            decode: LiveWindowDecode,
            preempted: Boolean,
            decodeStartedAtMs: Long?,
        ): LivePassOutcome? = engine.onPassCompleted(plan, decode, preempted, decodeStartedAtMs)
        override fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? =
            engine.onPassFailed(plan, failure)
        override fun requestStop(atMs: Long) { engine.requestStop(atMs) }
        override fun noteSourceFailure() { engine.noteSourceFailure() }
        override fun cancel() { engine.cancel() }
        override fun readWindowPcmDetailed(
            wsSample: Long,
            weSample: Long,
            padSamples: Long,
        ): LivePcmWindowRead = engine.readWindowPcmDetailed(wsSample, weSample, padSamples)
    }

    private fun speechEval() = PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Speech, 0.01)

    private fun evalOf(outcome: PreviewBlockGateOutcome) = PreviewBlockGateEvaluation(outcome, 0.01)

    // ------------------------------------------------------------------ LONG-300S

    /**
     * ASW7E2 §3.3 — LONG-300S em pedaços de 20 ms, blocos espaçados (o feeder
     * espera cada bloco decodificar antes de seguir). Confere uma avaliação da
     * porta por bloco, um decode por bloco com fala e texto final igual ao do
     * banco da ASW7E (sem trecho marcado).
     */
    @Test(timeout = 60_000)
    fun long300SInteiraBlocosEspacadosIgualAoBancoDaAsw7e() {
        val pcmFile = listOfNotNull(
            System.getenv("ASW7E2_LONG_PCM")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File),
            File("E:/SIG-whisper-testes/ASW5/20261216/fixtures/LONG-300S.pcm"),
            File("../docs/especialista/whisper/testes/evidencias/asw7e-corte-silencio-microfone-20261222/analise/corpora-asw7e.json")
                .parentFile?.resolve("../../../../../../../../E:/SIG-whisper-testes/ASW5/20261216/fixtures/LONG-300S.pcm"),
        ).firstOrNull { it.isFile }
        val bankFile = listOfNotNull(
            System.getenv("ASW7E2_DECODES_JSON")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File),
            File("E:/SIG-whisper-testes/ASW7E/tentativa1/work/decodes-asw7e.json"),
        ).firstOrNull { it.isFile }
        val geoFile = listOfNotNull(
            System.getenv("ASW7E2_GEOMETRY_JSON")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File),
            File("D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/asw7e-corte-silencio-microfone-20261222/analise/geometria-LONG-300S.json"),
            File("../docs/especialista/whisper/testes/evidencias/asw7e-corte-silencio-microfone-20261222/analise/geometria-LONG-300S.json"),
        ).firstOrNull { it.isFile }
        val expectedFile = listOfNotNull(
            System.getenv("ASW7E2_EXPECTED_TXT")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File),
            File("D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/asw7e-corte-silencio-microfone-20261222/analise/texto-LONG-300S.txt"),
            File("../docs/especialista/whisper/testes/evidencias/asw7e-corte-silencio-microfone-20261222/analise/texto-LONG-300S.txt"),
        ).firstOrNull { it.isFile }
        assumeTrue("fixtures da LONG-300S/banco ASW7E ausentes", pcmFile != null && bankFile != null && geoFile != null)
        val pcm = pcmFile!!.readBytes()
        assertEquals("LONG-300S.pcm 9.600.000 B", 9_600_000, pcm.size)
        val decodes = JSONObject(bankFile!!.readText(Charsets.UTF_8))
        val geo = JSONArray(geoFile!!.readText(Charsets.UTF_8))
        val byGeometry = HashMap<Pair<Long, Long>, Int>()
        for (i in 0 until geo.length()) {
            val o = geo.getJSONObject(i)
            byGeometry[o.getLong("ws") to o.getLong("we")] = i
        }
        val expected = StringBuilder()
        for (i in 0 until geo.length()) {
            val words = decodes.getJSONObject("LONG-300S-%03d".format(i)).getJSONArray("words")
            if (i > 0) expected.append(' ')
            for (w in 0 until words.length()) {
                if (w > 0) expected.append(' ')
                expected.append(words.getJSONObject(w).getString("text"))
            }
        }
        expectedFile?.let {
            assertEquals("banco ASW7E = texto congelado", it.readText(Charsets.UTF_8).trim(), expected.toString())
        }

        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val engine = FakeBlockEngine { rec ->
            val index = byGeometry[rec.wsSample to rec.weSample]
                ?: error("bloco fora da geometria da LONG-300S: ${rec.wsSample}-${rec.weSample}")
            val words = decodes.getJSONObject("LONG-300S-%03d".format(index)).getJSONArray("words")
            val text = (0 until words.length()).joinToString(" ") { words.getJSONObject(it).getString("text") }
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, text, decodeS = 0.01, route = "banco-asw7e")
        }
        val eof = java.util.concurrent.atomic.AtomicBoolean(false)
        val session = PreviewBlockSession(cache, "asw7e2-long", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session = session,
            preview = preview,
            blockEngine = engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            sourceEof = { eof.get() },
            idleSleepMs = 2L,
        )
        try {
            val (loopThread, error) = startLoop(orch)
            var fed = 0
            var lastBlocks = 0
            while (fed < pcm.size) {
                val n = minOf(640, pcm.size - fed) // 20 ms = 320 amostras = 640 B
                val slice = pcm.copyOfRange(fed, fed + n)
                assertTrue(session.onCapturePcm(slice))
                preview.capture.writePcm16(slice)
                fed += n
                val snapshot = session.blocksSnapshot()
                if (snapshot.size > lastBlocks) {
                    // Blocos ESPAÇADOS: espera o bloco novo ser decodificado antes
                    // de alimentar o próximo (a fila da porta fica vazia entre eles).
                    val index = snapshot.size - 1
                    assertTrue(
                        "bloco $index travou (porta/fila sem acordar?)",
                        waitUntil(10_000L) {
                            session.blocksSnapshot().getOrNull(index)?.state == PreviewBlockState.SUCCESS
                        },
                    )
                    lastBlocks = snapshot.size
                }
            }
            assertTrue(
                "blocos fechados durante o feed",
                waitUntil(5_000L) { session.blocksSnapshot().isNotEmpty() },
            )
            eof.set(true)
            loopThread.join(10_000)
            assertFalse("laço terminou no EOF", loopThread.isAlive)
            assertNull("sem exceção na orquestração: ${error.get()}", error.get())
            assertTrue("todos os blocos resolvidos", waitUntil(5_000L) {
                session.blocksSnapshot().all { it.state == PreviewBlockState.SUCCESS }
            })
            assertEquals("blocos da geometria", geo.length(), session.blocksSnapshot().size)
            // A thread da porta segue viva (sondas da prévia): copie sob o mesmo lock da lista.
            val keys = synchronized(gate.keys) { gate.keys.toList() }
            assertEquals(
                "uma avaliação da porta por bloco (fora as sondas da prévia)",
                geo.length(),
                keys.count { byGeometry.containsKey(it) },
            )
            assertEquals("um decode por bloco com fala", geo.length(), engine.calls.get())
            assertTrue("agenda livre", !session.agenda.isDecoding())
            assertEquals("sem decodes simultâneos", 0, session.agenda.overlapDetected)
            val end = preview.captured
            assertEquals("terminal SUCCESS", JobTerminalState.SUCCESS, session.terminal(end))
            val finalText = session.exportText(end)
            assertFalse("sem trecho marcado", finalText.contains("[PARCIAL"))
            assertEquals("texto final = banco ASW7E", expected.toString(), finalText)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ Parar (4 momentos)

    @Test(timeout = 15_000)
    fun pararComFilaVaziaT1EmAte3sEConclusaoSuccess() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "stop-vazio", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            assertEquals("fila vazia antes do Parar", 0, session.track.blocks.size)
            val t0 = System.nanoTime()
            preview.stop()
            thread.join(3_000)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("Parar terminou sem laço preso", thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s", t1 <= 3_000.0)
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            assertTrue("texto do bloco no final", session.exportText(orch.endSample).contains("b0"))
            assertFalse("sem marcador", session.exportText(orch.endSample).contains("[PARCIAL"))
            assertNull("agenda livre", session.agenda.inFlight)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun pararComBlocoAnteriorPendenteDecodificaCaudaEDepoisConclui() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "stop-anterior", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            // Sem orquestrador ainda: bloco 0 fecha e fica PENDING; bloco 1 aberto.
            feed(session, preview, prefixBlock())
            assertTrue("bloco 0 fechado", waitUntil { session.track.blocks.size == 1 })
            assertTrue("porta do bloco 0 avaliou", waitUntil { gate.calls.get() >= 1 })
            feed(session, preview, speechLike(100))
            assertEquals("bloco 1 ainda aberto", 1, session.track.blocks.size)
            preview.stop()
            val t0 = System.nanoTime()
            val (thread, error) = startLoop(orch)
            thread.join(3_000)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("Parar terminou", thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s", t1 <= 3_000.0)
            assertEquals("bloco anterior continua PENDING para a conclusão", PreviewBlockState.PENDING, session.track.blocks[0].state)
            assertTrue("cauda decodificada no T1", session.track.blocks.size >= 2 && session.track.blocks[1].state == PreviewBlockState.SUCCESS)
            assertTrue("conclusão devida", session.conclusionPending())
            val result = orch.runConclusion()
            assertTrue("conclusão decodificou o anterior", result.decodes >= 1)
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            val text = session.exportText(orch.endSample)
            assertTrue("texto b0 no final: $text", text.contains("b0"))
            assertTrue("texto b1 no final: $text", text.contains("b1"))
            assertFalse("sem marcador", text.contains("[PARCIAL"))
            assertEquals("um decode por bloco", 2, engine.calls.get())
            assertNull("agenda livre", session.agenda.inFlight)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun pararComBlocoEmVooEsperaODecodeETerminaSuccess() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val engine = FakeBlockEngine { rec ->
            if (rec.index == 0) {
                decodeStarted.countDown()
                releaseDecode.await(5, TimeUnit.SECONDS)
            }
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${rec.index}")
        }
        val session = PreviewBlockSession(cache, "stop-voo", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, prefixBlock())
            assertTrue("bloco 0 em voo", decodeStarted.await(5, TimeUnit.SECONDS))
            feed(session, preview, speechLike(100))
            val t0 = System.nanoTime()
            preview.stop()
            releaseDecode.countDown()
            thread.join(3_000)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("Parar terminou", thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s", t1 <= 3_000.0)
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            val text = session.exportText(orch.endSample)
            assertTrue("b0 preservado: $text", text.contains("b0"))
            assertTrue("b1 decodificado: $text", text.contains("b1"))
            assertFalse("sem marcador", text.contains("[PARCIAL"))
            assertEquals("um decode por bloco", 2, engine.calls.get())
            assertNull("agenda livre", session.agenda.inFlight)
        } finally {
            releaseDecode.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun pararComPortaAindaAvaliandoUsaLimiteDe1sENaoPerdeFala() {
        val cache = tmp()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate { _, _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            evalOf(PreviewBlockGateOutcome.NoSpeech)
        }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "stop-porta", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            val t0 = System.nanoTime()
            preview.stop()
            assertTrue("porta começou no Parar", started.await(3, TimeUnit.SECONDS))
            thread.join(3_500)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("Parar não pode esperar para sempre", thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s (limite 1 s + margem)", t1 <= 3_000.0)
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            val text = session.exportText(orch.endSample)
            assertTrue("fala aceita pelo timeout: $text", text.contains("b0"))
            // INT-6D §2 — o tempo esgotado da espera do Parar não é veredito de
            // falha da porta: a avaliação real continua e um NoSpeech atrasado
            // não altera o texto já aceito (a decodificação foi SUCCESS).
            assertTrue("tempo esgotado da espera não vira Failure", session.detectorFailures().isEmpty())
            assertTrue("porta sem Failure", session.gateInfos().none { it.outcome == "Failure" })
            assertNull("agenda livre", session.agenda.inFlight)
            val before = session.track.blocks.map { it.state to it.text }
            release.countDown()
            Thread.sleep(100)
            assertEquals("resultado atrasado da porta não altera o texto aceito", before, session.track.blocks.map { it.state to it.text })
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ porta lenta/erro, exceção, timeouts

    @Test(timeout = 15_000)
    fun portaLentaDentroDoLimiteNaoGeraFalhaENaoPerdeFala() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ ->
            Thread.sleep(150)
            speechEval()
        }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "slow-gate", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            val t0 = System.nanoTime()
            preview.stop()
            thread.join(3_000)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse(thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s", t1 <= 3_000.0)
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            assertTrue(session.exportText(orch.endSample).contains("b0"))
            assertTrue("porta lenta não gera falha", session.detectorFailures().isEmpty())
            assertNull(session.agenda.inFlight)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun portaComErroContaComoFalaERegistraFalha() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> evalOf(PreviewBlockGateOutcome.Failure("erro real do Silero")) }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "gate-error", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            preview.stop()
            thread.join(3_000)
            assertFalse(thread.isAlive)
            assertNull(error.get())
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            assertTrue("fala decodificada apesar do erro da porta", session.exportText(orch.endSample).contains("b0"))
            assertEquals("falha real no recibo", 1, session.detectorFailures().size)
            assertTrue(session.detectorFailures()[0].reason.contains("erro real do Silero"))
            assertEquals(1, engine.calls.get())
            assertNull(session.agenda.inFlight)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 20_000)
    fun portaTravadaNoPararEConclusaoRespeita1sE5sSemPerderFala() {
        val cache = tmp()
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate { call, _, _ ->
            if (call == 1) {
                firstStarted.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            evalOf(PreviewBlockGateOutcome.NoSpeech)
        }
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "stuck-gate", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            idleSleepMs = 2L,
        )
        try {
            feed(session, preview, prefixBlock())
            assertTrue("bloco 0 fechou", waitUntil { session.track.blocks.size == 1 })
            assertTrue("porta começou no bloco 0", firstStarted.await(5, TimeUnit.SECONDS))
            feed(session, preview, speechLike(100))
            preview.stop()
            val t0 = System.nanoTime()
            val (thread, error) = startLoop(orch)
            thread.join(3_500)
            val t1 = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("T1 sem espera ilimitada", thread.isAlive)
            assertNull(error.get())
            assertTrue("T1=$t1 ms ≤ 3 s", t1 <= 3_000.0)
            assertTrue("conclusão pendente com o bloco anterior", session.conclusionPending())
            // INT-6D §2 — o timeout do Parar não é mais Failure da porta; só a
            // consulta da conclusão (regra própria, inalterada) expira.
            assertTrue("Parar sem Failure da porta", session.detectorFailures().isEmpty())
            val t2Start = System.nanoTime()
            val conclusion = orch.runConclusion()
            val t2 = (System.nanoTime() - t2Start) / 1_000_000.0
            assertTrue("T2=$t2 ms limitado a ~5 s", t2 <= 6_500.0)
            assertTrue("conclusão decodificou bloco anterior", conclusion.decodes >= 1)
            assertEquals(JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            val text = session.exportText(orch.endSample)
            assertTrue("b0 presente: $text", text.contains("b0"))
            assertTrue("b1 presente: $text", text.contains("b1"))
            assertFalse("sem marcador", text.contains("[PARCIAL"))
            assertEquals("só a consulta da conclusão expira (1 falha)", 1, session.detectorFailures().size)
            assertTrue(session.detectorFailures().all { it.reason.contains("tempo esgotado") })
            assertNull("agenda livre", session.agenda.inFlight)
            assertEquals("sem overlap", 0, session.agenda.overlapDetected)
            val before = session.track.blocks.map { it.state to it.text }
            release.countDown()
            Thread.sleep(100)
            assertEquals("porta atrasada não altera o texto aceito", before, session.track.blocks.map { it.state to it.text })
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun excecaoNoDecodeLiberaAgendaERetentaSemPerderFala() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val first = AtomicInteger(0)
        val engine = FakeBlockEngine { rec ->
            if (first.getAndIncrement() == 0) throw IllegalStateException("falha simulada no motor")
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "recuperado-${rec.index}")
        }
        val session = PreviewBlockSession(cache, "decode-exception", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val eof = AtomicReference(false)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            sourceEof = { eof.get() },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            eof.set(true)
            thread.join(4_000)
            assertFalse("laço terminou após EOF", thread.isAlive)
            assertNull(error.get())
            assertEquals("terminal SUCCESS após retentativa", JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            assertTrue(session.exportText(orch.endSample).contains("recuperado-0"))
            assertFalse("sem marcador", session.exportText(orch.endSample).contains("[PARCIAL"))
            assertEquals("uma retentativa", 2, engine.calls.get())
            assertTrue("erro de I/O registrado na retentativa", session.track.blocks[0].ioRetried)
            assertNull("agenda livre", session.agenda.inFlight)
            assertEquals("sem overlap", 0, session.agenda.overlapDetected)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ cancelamento / saída da tela

    @Test(timeout = 15_000)
    fun cancelarDuranteDecodeDeBlocoEncerraSemPrenderAgenda() {
        val cache = tmp()
        val gate = FakeGate { _, _, _ -> speechEval() }
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val cancelled = AtomicReference(false)
        val engine = FakeBlockEngine { rec ->
            if (rec.index == 0 && decodeStarted.count == 1L) {
                decodeStarted.countDown()
                releaseDecode.await(5, TimeUnit.SECONDS)
            }
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${rec.index}")
        }
        val session = PreviewBlockSession(cache, "cancel-decode", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            isUserCancelled = { cancelled.get() },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, prefixBlock())
            assertTrue("decode do bloco 0 começou", decodeStarted.await(5, TimeUnit.SECONDS))
            cancelled.set(true)
            releaseDecode.countDown()
            thread.join(2_000)
            assertFalse("cancelamento durante decode encerra o laço", thread.isAlive)
            assertNull(error.get())
            assertEquals("terminal cancelado", JobTerminalState.CANCELLED, session.terminal(orch.endSample))
            assertNull("agenda livre", session.agenda.inFlight)
            assertEquals("sem overlap", 0, session.agenda.overlapDetected)
        } finally {
            releaseDecode.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun cancelamentoDuranteEsperaDaPortaEncerraRapidoELiberaAgenda() {
        val cache = tmp()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate { _, _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            speechEval()
        }
        val cancelled = AtomicReference(false)
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "cancel-wait", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            isUserCancelled = { cancelled.get() },
            idleSleepMs = 2L,
        )
        try {
            val (thread, error) = startLoop(orch)
            feed(session, preview, speechLike(100))
            preview.stop()
            assertTrue("porta começou", started.await(3, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            cancelled.set(true)
            thread.join(1_500)
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("cancelamento acorda a espera limitada", thread.isAlive)
            assertNull(error.get())
            assertTrue("cancelou em ${elapsed} ms", elapsed < 1_000.0)
            assertNull("agenda livre", session.agenda.inFlight)
            assertEquals("terminal cancelado", JobTerminalState.CANCELLED, session.terminal(orch.endSample))
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun saidaDaTelaDuranteConclusaoInterrompeELiberaAgenda() {
        val cache = tmp()
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = FakeGate { call, _, _ ->
            if (call == 1) {
                firstStarted.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            evalOf(PreviewBlockGateOutcome.NoSpeech)
        }
        val screenExit = AtomicReference(false)
        val engine = FakeBlockEngine { PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${it.index}") }
        val session = PreviewBlockSession(cache, "exit-conclusion", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
        val preview = PreviewUnderTest(session)
        val orch = PreviewBlockOrchestrator(
            session, preview, engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            isScreenExit = { screenExit.get() },
            stopGateTimeoutMs = 60L,
            conclusionGateTimeoutMs = 5_000L,
            idleSleepMs = 2L,
        )
        try {
            feed(session, preview, prefixBlock())
            assertTrue("bloco 0 fechou", waitUntil { session.track.blocks.size == 1 })
            assertTrue("porta começou no bloco 0", firstStarted.await(5, TimeUnit.SECONDS))
            feed(session, preview, speechLike(100))
            preview.stop()
            val (loopThread, loopError) = startLoop(orch)
            loopThread.join(1_500)
            assertFalse("Parar com timeout curto terminou", loopThread.isAlive)
            assertNull(loopError.get())
            assertTrue("conclusão devida", session.conclusionPending())
            val conclusionResult = AtomicReference<PreviewBlockOrchestrator.ConclusionResult?>(null)
            val conclusionError = AtomicReference<Throwable?>(null)
            val conclusionThread = Thread {
                try {
                    conclusionResult.set(orch.runConclusion())
                } catch (t: Throwable) {
                    conclusionError.set(t)
                }
            }
            conclusionThread.start()
            Thread.sleep(30)
            val t0 = System.nanoTime()
            screenExit.set(true)
            conclusionThread.join(1_500)
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("saída da tela interrompe a espera", conclusionThread.isAlive)
            assertNull(conclusionError.get())
            assertTrue("interrompeu em ${elapsed} ms", elapsed < 1_000.0)
            assertEquals("saída da tela", conclusionResult.get()?.interruption)
            assertTrue("terminal cancelado", session.track.isCancelled)
            assertNull("agenda livre", session.agenda.inFlight)
            assertEquals("sem overlap", 0, session.agenda.overlapDetected)
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ 200 ciclos abrir/fechar

    @Test(timeout = 60_000)
    fun duzentosCiclosAbrirEFecharComThreadEsperandoETrabalhandoSemExcecao() {
        val root = tmp()
        val baselineThreads = Thread.getAllStackTraces().keys.count {
            it.isAlive && it.name == "asw7e-block-gate"
        }
        val uncaught = AtomicInteger(0)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name == "asw7e-block-gate" || e is InterruptedException) uncaught.incrementAndGet()
            previous?.uncaughtException(t, e)
        }
        try {
            // 100 ciclos com a thread da porta ESPERANDO; 100 com ela TRABALHANDO.
            repeat(100) { i ->
                val cache = File(root, "wait-$i").apply { mkdirs() }
                val gate = FakeGate { _, _, _ -> speechEval() }
                val session = PreviewBlockSession(cache, "w$i", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
                val bytes = concat(frames(20, 0), speechLike(180))
                session.onCapturePcm(bytes)
                session.onEof(bytes.size / 2L)
                val ok = waitUntil(2_000L) {
                    session.track.blocks.isNotEmpty() && session.readyPendingCount() == 1
                }
                assertTrue("ciclo esperando $i: porta avaliou", ok)
                session.close()
                session.close() // close idempotente
            }
            repeat(100) { i ->
                val cache = File(root, "work-$i").apply { mkdirs() }
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val gate = FakeGate { _, _, _ ->
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    speechEval()
                }
                val session = PreviewBlockSession(cache, "t$i", speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, gate = gate)
                val bytes = concat(frames(20, 0), speechLike(180))
                session.onCapturePcm(bytes)
                session.onEof(bytes.size / 2L)
                assertTrue("ciclo trabalhando $i: porta começou", started.await(2, TimeUnit.SECONDS))
                session.close()
                release.countDown()
            }
            assertTrue(
                "threads da porta da sessão encerraram",
                waitUntil(5_000L) {
                    Thread.getAllStackTraces().keys.count {
                        it.isAlive && it.name == "asw7e-block-gate"
                    } <= baselineThreads
                },
            )
            assertEquals("nenhuma exceção não tratada nas 200 sessões", 0, uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            root.deleteRecursively()
        }
    }

    @Test
    fun limitesDeEsperaDeclaradosSao1sNoPararE5sNaConclusao() {
        assertEquals(1_000L, PreviewBlockSession.STOP_GATE_TIMEOUT_MS)
        assertEquals(5_000L, PreviewBlockSession.CONCLUSION_GATE_TIMEOUT_MS)
    }
}
