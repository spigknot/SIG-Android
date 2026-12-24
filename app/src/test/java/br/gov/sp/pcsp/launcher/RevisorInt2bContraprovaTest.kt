package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Contraprovas do revisor sobre a INT-2B (commit d95bf1485), para a INT-3.
 *
 * Cada teste descreve o comportamento CORRETO e falha nesse commit. Pode ser
 * adaptado ao contrato novo, sem afrouxar a condição.
 * Copie para app/src/test/java/br/gov/sp/pcsp/launcher/.
 */
class RevisorInt2bContraprovaTest {
    @get:Rule val temp = TemporaryFolder()

    /** A trava de sessão é do processo: espera a sessão anterior terminar. */
    @After fun esperaSessaoAnterior() { ate(15_000) { Thread.getAllStackTraces().keys.none { it.name == "whisper-live-session" && it.isAlive } } }

    private fun ate(ms: Long, c: () -> Boolean): Boolean { val d = System.nanoTime() + ms * 1_000_000L; while (System.nanoTime() < d) { if (c()) return true; Thread.sleep(2) }; return c() }

    /** A — a falha da NPU num bloco final precisa continuar marcada ao passar pelo adaptador real do produto. */
    @Test
    fun a_adaptadorDoProdutoNaoPerdeAFalhaDaNpu() {
        val classe = Class.forName("br.gov.sp.pcsp.launcher.WhisperLiveSessions\$OrtLiveDecoder")
        val construtor = classe.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
        val falha: (ByteArray, () -> Boolean) -> LiveChunkResult = { _, _ -> LiveChunkResult.Failed("HTP caiu", origemHtp = true) }
        val dec = construtor.newInstance(falha, falha) as WhisperLiveDecoder
        val r = dec.decodeBlock(ByteArray(3_200), 0) { false }
        println("A bloco=$r")
        assertEquals(PreviewBlockDecodeKind.FAILED, r.kind)
        assertTrue("o bloco perdeu a origem da falha; a tela não é avisada", r.origemHtp)
    }

    /** B — o Parar responde em até 3 s, mesmo com um decode lento em andamento. */
    @Test(timeout = 40_000)
    fun b_pararRespondeEmAte3s() {
        var ctl: WhisperLiveController? = null; val src = OfferPcmSource(); val clock = { System.nanoTime() / 1_000_000L }; val dir = temp.newFolder()
        val dec = object : WhisperLiveDecoder {
            override val windowRoute = "ORT"; override val blockRoute = "ORT/arquivo"
            override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult = LiveChunkResult.Success("previa")
            override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode { Thread.sleep(4_500L); return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute) }
        }
        val s = WhisperLiveSession(
            source = src, lease = null, clock = clock, startImmediately = false,
            buildController = { fonte, hooks ->
                WhisperLiveController(
                    source = fonte, liveSettings = LiveJobSettings("pt", "teste", "teste", 1, 1, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock, thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"), profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, speechGate = null, workDir = dir,
                    decoder = dec, previewBlocksMode = true, hooks = hooks,
                ).also { ctl = it }
            },
        )
        val fim = CopyOnWriteArrayList<String>()
        s.setPreviewSink(object : PreviewSink {
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { fim += finalText }
        })
        s.start()
        val pcm = ShortArray(20 * 320) + fala(200) + ShortArray(70 * 320) + fala(60)
        var o = 0; while (o < pcm.size) { s.offer(pcm.copyOfRange(o, minOf(o + 320, pcm.size))); o += 320 }
        assertTrue("bloco em decodificação", ate(6_000) { ctl!!.blocks?.track?.blocks?.any { it.state == PreviewBlockState.IN_FLIGHT } == true })
        val t = clock(); val r = s.stop(); val ms = clock() - t
        assertTrue(ate(25_000) { fim.isNotEmpty() }); println("B parar=${ms}ms resposta=$r fim=$fim"); s.close()
        assertTrue("Parar levou $ms ms", ms <= 3_300L)
        assertTrue("resposta precisa dizer que está em conclusão: $r", r.pendingConclusion)
    }

    private fun fala(frames: Int): ShortArray { val o = ShortArray(frames * 320); for (f in 0 until frames) { val a = if (f % 4 == 3) 100 else 6000; for (i in 0 until 320) o[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort() }; return o }

    /** Monta um WAV por trechos (segundos, amplitude) e devolve os fins de cada parte entregue ao motor, em segundos. */
    private fun cortes(nome: String, limiteS: Int, trechos: List<Pair<Double, Int>>): Pair<List<Double>, Int> {
        val r = java.util.Random(11L); val total = trechos.sumOf { (it.first * 16_000).toInt() }; val b = ByteArray(total * 2); var k = 0
        for ((s, amp) in trechos) repeat((s * 16_000).toInt()) { val v = r.nextInt(2 * amp + 1) - amp; b[k++] = v.toByte(); b[k++] = (v shr 8).toByte() }
        val wav = File(temp.root, "$nome.wav"); WhisperPcm16Wav.write(wav, b); val fins = ArrayList<Double>(); var acc = 0L
        val motor = WhisperOfflineEngine("m", PreviewBlockRoute.ORT_CPU, "pt", object : WhisperOfflineBackend {
            override val routeLabel = "fake"; override val params: Map<String, Any?> = emptyMap()
            override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit): WhisperOfflineChunk { acc += pcm.size; fins += acc / 16_000.0; return WhisperOfflineChunk.Text("t", "fake") }
            override fun close() {}
        }, maxChunkSamples = limiteS * 16_000)
        motor.transcribe(wav, { false }, {}); return fins to motor.lastReport!!.forcedCuts
    }

    /** C — com o ruído de fundo de um microfone real, a pausa ainda é encontrada (pico de ~0,02 na pausa). */
    @Test(timeout = 60_000)
    fun c_pausaComRuidoDeMicrofoneEEncontrada() {
        val t = ArrayList<Pair<Double, Int>>(); repeat(17) { t += 5.0 to 9_000; t += 1.0 to 700 } // fala 5 s, pausa 1 s
        val (fins, forcados) = cortes("ruido", 70, t); println("C fins=$fins forcados=$forcados")
        val pos = fins.first() % 6.0
        assertEquals("corte forçado no meio da fala", 0, forcados)
        assertTrue("o corte caiu na fala (${fins.first()} s)", pos in 5.0..6.0 || pos < 0.02)
    }

    /** D — uma falha de 60 ms dentro da palavra não é pausa: o corte vai para a pausa de 1 s. */
    @Test(timeout = 60_000)
    fun d_corteNaoCaiDentroDaPalavra() {
        val (fins, _) = cortes("palavra", 70, listOf(62.0 to 9_000, 1.0 to 0, 6.0 to 9_000, 0.06 to 0, 31.0 to 9_000)); println("D fins=$fins")
        assertTrue("o corte caiu em ${fins.first()} s, dentro da palavra", fins.first() in 62.0..63.05)
    }

    private fun ruido(segundos: Int, amp: Int): ByteArray { val r = java.util.Random(5L); val b = ByteArray(segundos * 32_000); var k = 0; while (k < b.size) { val v = r.nextInt(2 * amp + 1) - amp; b[k++] = v.toByte(); b[k++] = (v shr 8).toByte() }; return b }

    /** E — um trecho parcial não interrompe o resto do arquivo; o resultado final é que sai como parcial. */
    @Test(timeout = 30_000)
    fun e_trechoParcialNaoInterrompeOArquivo() {
        val wav = File(temp.root, "parcial.wav"); WhisperPcm16Wav.write(wav, ruido(6, 9_000)); var n = 0
        val motor = WhisperOfflineEngine("m", PreviewBlockRoute.ORT_CPU, "pt", object : WhisperOfflineBackend {
            override val routeLabel = "fake"; override val params: Map<String, Any?> = emptyMap()
            override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit): WhisperOfflineChunk { n++; return WhisperOfflineChunk.Text("parte$n", "fake", partial = n == 1) }
            override fun close() {}
        }, maxChunkSamples = 2 * 16_000)
        val o = motor.transcribe(wav, { false }, {}); println("E resultado=$o partes=$n")
        assertEquals("o resto do arquivo não foi transcrito", "parte1 parte2 parte3", o.text)
        assertTrue("o resultado precisa continuar marcado como parcial", o.partial)
    }

    /** F — o texto na tela só cresce: a segunda janela de 30 s não apaga a primeira (backend ORT do produto). */
    @Test(timeout = 30_000)
    fun f_textoNaTelaNaoVoltaAtras() {
        val papeis = listOf("encoder_model_int8.onnx" to WhisperOrtModelPackage.Role.ENCODER, "decoder_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER,
            "decoder_with_past_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER_WITH_PAST, "vocab.json" to WhisperOrtModelPackage.Role.TOKENIZER, "generation_config.json" to WhisperOrtModelPackage.Role.CONFIG)
        val root = temp.newFolder("ort"); val stg = temp.newFolder("stg"); val id = WhisperOrtModelPackage.Identity("m", "r", "int8", "CPU", 14)
        val entradas = papeis.map { (nome, papel) -> val c = "x:$nome".toByteArray(); File(stg, nome).writeBytes(c); WhisperOrtModelCatalog.Entry(nome, c.size.toLong(), java.security.MessageDigest.getInstance("SHA-256").digest(c).joinToString("") { "%02x".format(it) }, papel) }
        assertTrue(WhisperOrtPackageInstaller.install(stg, root, id, entradas) is WhisperOrtPackageInstaller.Outcome.Ready)
        val pkg = (WhisperOrtPackageInstaller.openVersion(root, id, entradas) as WhisperOrtPackageInstaller.Outcome.Ready).validated
        val roteiro = listOf(listOf(65, WhisperOrtPrompt.END_OF_TEXT), listOf(66, WhisperOrtPrompt.END_OF_TEXT))
        val cache = WhisperOrtSessionCache(open = { }, abrirPorRota = { _, _, _, _, _ -> WhisperOrtFakeBackend(roteiro) })
        val tk = WhisperOrtTokenizer.fromSubset(mapOf("a" to 65, "b" to 66, "\u0120" to 220, "z" to 51_865)); var t = 0L
        val backend = OrtOfflineBackend(WhisperOrtTranscriptionProducer(cache, tk, clock = { t += 1_000_000_000L; t }), pkg, WhisperOrtGenerationPolicy(), 2, WhisperOrtHtpAdmissao.ROTA_CPU, "", null, emptyMap(), closeCache = { cache.closeAll() })
        val wav = File(temp.root, "duas.wav"); WhisperPcm16Wav.write(wav, ruido(31, 9_000)); val tela = CopyOnWriteArrayList<String>()
        val motor = WhisperOfflineEngine("m", PreviewBlockRoute.ORT_CPU, "pt", backend); val o = motor.transcribe(wav, { false }, {}, {}, { tela += it }); motor.close()
        println("F tela=$tela final=${o.text}"); assertEquals("a b", o.text)
        assertTrue("o texto da tela voltou atrás: $tela", tela.zipWithNext().all { (antes, depois) -> depois.startsWith(antes) })
    }

    /** G — se o whisper.cpp pular um trecho com fala, o resultado não pode sair como completo e sem aviso. */
    @Test(timeout = 30_000)
    fun g_lacunaComFalaNaoSaiComoCompleta() {
        var chamadas = 0
        fun roda(cb: WhisperNative.Callback): String { chamadas++; if (chamadas > 1) return ""; cb.onSegment("inicio", 0L, 10_000L); cb.onSegment("fim", 35_000L, 45_000L); return "inicio\nfim" }
        val gw = object : WhisperSessionController.NativeGateway {
            override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
            override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) = roda(callback)
            override fun cancelTranscription() {}
            override fun beginSession() = 1L
            override fun releaseModel() {}
            override fun lastTranscribeStatus() = "ok"
            override fun ownershipApiVersion() = 2
            override fun beginSessionOwned() = 1L
            override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
            override fun releaseModelOwned(owner: Long) = true
            override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) = roda(callback)
            override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) = roda(callback)
            override fun lastTranscribeStatusOwned(owner: Long) = "ok"
            override fun lastError() = ""
            override fun lastLoadLog() = ""
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> }); WhisperProductNative.controller = c
        try {
            val modelo = temp.newFile("modelo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val g = (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
            val wav = File(temp.root, "lacuna.wav"); WhisperPcm16Wav.write(wav, ruido(45, 9_000)) // 45 s de som contínuo
            val motor = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", CppOfflineBackend(g, "pt", temp.root, c))
            val o = motor.transcribe(wav, { false }, {}); println("G resultado=$o chamadas=$chamadas"); motor.close()
            assertTrue("25 s com fala sumiram e o resultado saiu completo: $o", o.partial || o.message.isNotBlank() || chamadas > 1)
        } finally { WhisperProductNative.reset(); c.shutdown() }
    }
}
