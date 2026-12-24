package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * INT-2C §2 — testes próprios dos itens 7, 8 e 9 (vermelho no base
 * `d95bf1485`), mais o fallback do corte no ponto mais silencioso.
 */
class Int2cCorrecoesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun source(name: String): String {
        val roots = listOf(File("src/main"), File("app/src/main"), File("."))
        val file = roots.asSequence()
            .map { File(it, "java/br/gov/sp/pcsp/launcher/$name") }
            .firstOrNull { it.isFile }
            ?: listOf(File("src/main/java/br/gov/sp/pcsp/launcher/$name"),
                File("app/src/main/java/br/gov/sp/pcsp/launcher/$name")).first { it.isFile }
        return file.readText()
    }

    private fun speechSamples(frames: Int, amp: Int = 6000, low: Int = 100): ShortArray {
        val out = ShortArray(frames * 320)
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) low else amp
            for (i in 0 until 320) out[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort()
        }
        return out
    }

    private fun feed(session: WhisperLiveSession, samples: ShortArray) {
        var off = 0
        while (off < samples.size) {
            val n = minOf(320, samples.size - off)
            if (!session.offer(samples.copyOfRange(off, off + n))) break
            off += n
        }
    }

    private fun ate(ms: Long, c: () -> Boolean): Boolean {
        val d = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < d) {
            if (c()) return true
            Thread.sleep(3)
        }
        return c()
    }

    private class Sink : PreviewSink {
        val notices = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<String>()
        val t2 = java.util.concurrent.atomic.AtomicReference<TranscriptionOutcome?>(null)
        val latch = CountDownLatch(1)
        override fun onRouteNotice(route: String, reason: String) { notices += "$route|$reason" }
        override fun onRouteFailure(route: String, reason: String) { failures += "$route|$reason" }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            t2.set(outcome)
            latch.countDown()
        }
    }

    private class Dec(
        override val windowRoute: String = "ORT",
        override val blockRoute: String = "ORT/arquivo",
        val windowReplay: String? = null,
        val blockReplay: String? = null,
        val windowCalls: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(),
        val blockCalls: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(),
    ) : WhisperLiveDecoder {
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            windowCalls.incrementAndGet()
            return LiveChunkResult.Success("previa", replay = windowReplay)
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            blockCalls.incrementAndGet()
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute, replay = blockReplay)
        }
    }

    private fun session(
        dir: File,
        blocks: Boolean,
        dec: WhisperLiveDecoder,
        events: MutableList<String>,
        sink: PreviewSink,
        t1TimeoutMs: Long = 5_000L,
    ): WhisperLiveSession {
        val src = OfferPcmSource()
        val clock: () -> Long = { System.nanoTime() / 1_000_000L }
        val s = WhisperLiveSession(
            source = src, lease = null, clock = clock, startImmediately = false, t1TimeoutMs = t1TimeoutMs,
            buildController = { fonte, hooks ->
                WhisperLiveController(
                    source = fonte,
                    liveSettings = LiveJobSettings("pt", "teste", "ORT NPU", 5, 5, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = dir,
                    decoder = dec,
                    previewBlocksMode = blocks,
                    event = { name, _, fields -> events += "$name|$fields" },
                    hooks = hooks,
                    blockReadFailure = { false },
                    shouldCapture = { true },
                    externallyCancelled = { false },
                    preemptNative = null,
                    schedulePreempt = { _, _ -> },
                    streamingFlags = WhisperLiveController.StreamingFlags(),
                    streamingKey = "TESTE",
                    blockStartupError = null,
                    publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                    jobStartedAtMs = clock(),
                )
            },
            closeResources = {},
        )
        s.setPreviewSink(sink)
        return s
    }

    /** Item 7 — o adaptador real do produto não pode perder o replay no bloco. */
    @Test(timeout = 30_000)
    fun item7_adaptadorDoProdutoLevaTrechoRefeitoNoBloco() {
        val classe = Class.forName("br.gov.sp.pcsp.launcher.WhisperLiveSessions\$OrtLiveDecoder")
        val construtor = classe.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
        val sucesso: (ByteArray, () -> Boolean) -> LiveChunkResult = { _, _ ->
            LiveChunkResult.Success("texto", replay = "limite:posicao 199")
        }
        val dec = construtor.newInstance(sucesso, sucesso) as WhisperLiveDecoder
        val r = dec.decodeBlock(ByteArray(3_200), 3) { false }
        assertEquals(PreviewBlockDecodeKind.SUCCESS, r.kind)
        assertEquals("limite:posicao 199", r.replay)
    }

    /** Item 7 — ao vivo: resultado, recibo e tela dizem o trecho e o porquê, em aviso diferente de falha. */
    @Test(timeout = 40_000)
    fun item7_avisoDeReplayChegaNaTelaNoResultadoENoRecibo() {
        val dec = Dec(windowReplay = "limite:posicao 199")
        val events = CopyOnWriteArrayList<String>()
        val sink = Sink()
        val s = session(temp.newFolder("item7"), blocks = false, dec = dec, events = events, sink = sink)
        s.start()
        try {
            feed(s, speechSamples(400))
            assertTrue("houve passada", ate(10_000) { dec.windowCalls.get() >= 1 })
            s.stop()
            assertTrue("T2 chegou", sink.latch.await(10, TimeUnit.SECONDS))
            assertTrue("tela recebeu aviso: ${sink.notices}", sink.notices.any { it.contains("limite:posicao 199") })
            assertTrue("aviso cita trecho: ${sink.notices}", sink.notices.any { it.contains("trecho") })
            assertTrue("aviso não é falha: ${sink.failures}", sink.failures.isEmpty())
            val t2 = sink.t2.get()
            assertNotNull(t2)
            assertTrue("resultado cita trecho e motivo: '${t2!!.message}'",
                t2.message.contains("trecho") && t2.message.contains("limite:posicao 199"))
            assertTrue("recibo cita motivo: ${events.filter { it.contains("terminal") }}",
                events.any { it.startsWith("live_stream_terminal|") && it.contains("limite:posicao 199") })
        } finally {
            s.close()
        }
    }

    /** Item 7 — bloco real de prévia também leva o aviso de replay (não é falha). */
    @Test(timeout = 40_000)
    fun item7_blocoRefeitoLevaAvisoDeReplay() {
        val dec = Dec(blockReplay = "limite:posicao 199")
        val events = CopyOnWriteArrayList<String>()
        val sink = Sink()
        val s = session(temp.newFolder("item7b"), blocks = true, dec = dec, events = events, sink = sink)
        s.start()
        try {
            feed(s, concat(silence(20), speechSamples(200), silence(70), speechSamples(60)))
            assertTrue("bloco decodificado", ate(10_000) { dec.blockCalls.get() >= 1 && sink.notices.isNotEmpty() })
            assertTrue("tela recebeu aviso do bloco: ${sink.notices}", sink.notices.any { it.contains("limite:posicao 199") })
            assertTrue("aviso de bloco cita trecho: ${sink.notices}", sink.notices.any { it.contains("trecho") })
            assertTrue("aviso não é falha: ${sink.failures}", sink.failures.isEmpty())
            s.stop()
            assertTrue("T2 chegou", sink.latch.await(10, TimeUnit.SECONDS))
            val t2 = sink.t2.get()
            assertNotNull(t2)
            assertTrue("resultado do bloco cita motivo: '${t2!!.message}'",
                t2.message.contains("limite:posicao 199"))
        } finally {
            s.close()
        }
    }

    private fun silence(frames: Int) = ShortArray(frames * 320)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
    }

    private fun pcm16(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Item 8 — progresso percentual do áudio processado nas quatro rotas. */
    @Test(timeout = 40_000)
    fun item8_progressoPercentualNasQuatroRotas() {
        val rotas = listOf(
            PreviewBlockRoute.ORT_CPU,
            PreviewBlockRoute.ORT_NPU,
            PreviewBlockRoute.ORT_HYBRID,
            PreviewBlockRoute.WHISPER_CPP,
        )
        val nr = java.util.Random(7L)
        val pcm = ShortArray(6 * 16_000) { nr.nextInt(20_000).toShort() }
        val wav = File(temp.root, "progresso.wav")
        WhisperPcm16Wav.write(wav, pcm16(pcm))
        for (rota in rotas) {
            val progresso = CopyOnWriteArrayList<Int>()
            val backend = object : WhisperOfflineBackend {
                override val routeLabel = rota.id
                override val params: Map<String, Any?> = mapOf("rota" to rota.id)
                override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit) =
                    WhisperOfflineChunk.Text("x", routeLabel)
                override fun transcribeChunk(
                    pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit, onProgress: (Int) -> Unit,
                ): WhisperOfflineChunk {
                    onProgress(0); onProgress(50); onProgress(100)
                    return WhisperOfflineChunk.Text("x", routeLabel)
                }
                override fun close() {}
            }
            val engine = WhisperOfflineEngine(
                modelId = "m", route = rota, language = "pt", backend = backend,
                maxChunkSamples = 2 * 16_000,
            )
            val out = engine.transcribe(wav, { false }, { progresso += it })
            engine.close()
            assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
            assertTrue("$rota primeiro progresso 0: $progresso", progresso.first() == 0)
            assertEquals("$rota último progresso 100: $progresso", 100, progresso.last())
            assertTrue("$rota progresso monotônico: $progresso", progresso.zipWithNext().all { (a, b) -> b >= a })
            assertTrue("$rota progresso intermediário não só por bloco: $progresso",
                progresso.any { it in 1..99 && it != 33 && it != 66 })
        }
    }

    /** Item 9 — open confere cancelamento depois de carregar o modelo e libera tudo. */
    @Test(timeout = 20_000)
    fun item9_openConfereCancelamentoDepoisDaCargaDoModelo() {
        val src = source("WhisperLiveSession.kt")
        val start = src.indexOf("internal fun open(")
        assertTrue("open encontrado", start >= 0)
        val body = src.substring(start)
        fun depoisDe(marca: String, janela: Int = 1_500): Boolean {
            val i = body.indexOf(marca)
            if (i < 0) return false
            val trecho = body.substring(i, minOf(body.length, i + janela))
            return Regex("""if\s*\(\s*cancelled\(\)\s*\)""").containsMatchIn(trecho)
        }
        assertTrue("cpp: confere cancelled depois de carregar o ggml", depoisDe("cppGeneration = generation"))
        assertTrue("ORT: confere cancelled depois de abrir o pacote",
            depoisDe("packageHandle = pkg", 2_500))
        assertTrue("open aceita cancelled", src.contains("cancelled: () -> Boolean"))
    }

    /** Item 6 — sem pausa, o corte usa o ponto mais silencioso (não o limite do bloco). */
    @Test(timeout = 30_000)
    fun item6_semPausaUsaPontoMaisSilenciosoERegistra() {
        val total = 80 * 16_000
        val fala = speechSamples(total / 320, amp = 6000, low = 6000)
        val idx = 40 * 16_000
        for (i in 0 until 320) fala[idx + i] = if (i % 2 == 0) 1 else -1
        val wav = File(temp.root, "silencioso.wav")
        WhisperPcm16Wav.write(wav, pcm16(fala))
        val tamanhos = ArrayList<Int>()
        val backend = object : WhisperOfflineBackend {
            override val routeLabel = "fake"
            override val params: Map<String, Any?> = mapOf("rota" to "fake")
            override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit) =
                WhisperOfflineChunk.Text("t", "fake")
            override fun transcribeChunk(
                pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit, onProgress: (Int) -> Unit,
            ): WhisperOfflineChunk {
                synchronized(tamanhos) { tamanhos += pcm.size }
                onProgress(100)
                return WhisperOfflineChunk.Text("t", "fake")
            }
            override fun close() {}
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt", backend = backend,
            maxChunkSamples = 70 * 16_000,
        )
        val out = engine.transcribe(wav, { false }, {})
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
        assertTrue("chamou bloco", tamanhos.isNotEmpty())
        val primeiro = tamanhos.first()
        assertTrue("corte no ponto mais silencioso (~40s), veio ${primeiro / 16000.0}s",
            primeiro in (40 * 16_000 - 320)..(40 * 16_000 + 320))
        val rep = engine.lastReport
        assertNotNull(rep)
        assertTrue("sem pausa registra: forced=${rep!!.forcedCuts} notas=${rep.cutNotes}",
            rep.forcedCuts >= 1 || rep.cutNotes.isNotEmpty())
    }
}
