package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Contraprovas do revisor sobre a INT-2 (commit 640211b79), para a INT-2A.
 *
 * Cada teste descreve o comportamento CORRETO e falha nesse commit. Pode ser
 * adaptado ao contrato novo, sem afrouxar a condição. Decodificadores simulados.
 * Copie para app/src/test/java/br/gov/sp/pcsp/launcher/.
 */
class RevisorInt2ContraprovaTest {
    @get:Rule val temp = TemporaryFolder()

    private class Sink : PreviewSink {
        val ev = CopyOnWriteArrayList<String>()
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { ev += "display" }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {
            ev += "block:$blockId:$terminal:$startMs-$endMs:$text"
        }
        override fun onConclusionPending(t1: TranscriptionOutcome) {
            ev += "T1:${t1.status}:partial=${t1.partial}:pending=${t1.pendingConclusion}:${t1.text}"
        }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            ev += "T2:${outcome.status}:partial=${outcome.partial}:$finalText"
        }
        fun t2() = ev.firstOrNull { it.startsWith("T2:") }
    }

    private class Dec(
        val blockMs: (Int) -> Long = { 0L },
        val windowMs: () -> Long = { 0L },
        val failBlock: (Int) -> Boolean = { false },
    ) : WhisperLiveDecoder {
        override val windowRoute = "ORT"
        override val blockRoute = "ORT/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            dorme(windowMs()); return LiveChunkResult.Success("previa")
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            dorme(blockMs(blockIndex))
            if (failBlock(blockIndex)) return PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, error = "simulada", route = blockRoute)
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
        }
        private fun dorme(ms: Long) { if (ms > 0) Thread.sleep(ms) }
    }

    private class Built(val s: WhisperLiveSession, val sink: Sink, val ctl: () -> WhisperLiveController)

    private fun build(
        dir: File, blocos: Boolean, dec: Dec,
        lease: LocalAsrOperations.Lease? = null,
        shouldCapture: () -> Boolean = { true },
        ligaSink: Boolean = true,
        onEvent: (String, String) -> Unit = { _, _ -> },
    ): Built {
        val sink = Sink(); var ctl: WhisperLiveController? = null
        val clock: () -> Long = { System.nanoTime() / 1_000_000L }
        val s = WhisperLiveSession(
            source = OfferPcmSource(), lease = lease, clock = clock, startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "teste", "teste", 1, 1, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"), profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO, speechGate = null,
                    workDir = dir, decoder = dec, previewBlocksMode = blocos,
                    event = { n, _, f -> onEvent(n, f) }, hooks = hooks, shouldCapture = shouldCapture,
                ).also { ctl = it }
            },
        )
        if (ligaSink) s.setPreviewSink(sink)
        return Built(s, sink) { requireNotNull(ctl) }
    }

    private fun fala(frames: Int): ShortArray {
        val o = ShortArray(frames * 320)
        for (f in 0 until frames) { val a = if (f % 4 == 3) 100 else 6000; for (i in 0 until 320) o[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort() }
        return o
    }
    private fun silencio(frames: Int) = ShortArray(frames * 320)
    private fun feed(s: WhisperLiveSession, x: ShortArray) { var o = 0; while (o < x.size) { val n = minOf(320, x.size - o); s.offer(x.copyOfRange(o, o + n)); o += n } }
    private fun ate(ms: Long, c: () -> Boolean): Boolean { val d = System.nanoTime() + ms * 1_000_000L; while (System.nanoTime() < d) { if (c()) return true; Thread.sleep(3) }; return c() }

    /**
     * INT-6C §2 — oráculo de fala pela AMOSTRA ESPERADA (não pelo estado que o
     * código sob teste produziu): todo bloco que contém amostra não nula no
     * áudio de entrada tem de terminar SUCCESS com o texto do decodificador
     * correspondente; bloco integralmente zerado tem de ser NO_SPEECH; o texto
     * final tem de terminar pela palavra do último bloco com fala.
     */
    private fun violacoesDeFala(
        x: ShortArray,
        blocos: List<PreviewBlockRecord>,
        finalText: String,
    ): List<String> {
        val out = ArrayList<String>()
        if (blocos.isEmpty()) return listOf("sem blocos")
        if (blocos.first().wsSample != 0L) out.add("primeiro bloco não começa em 0")
        if (blocos.last().weSample != x.size.toLong()) out.add("fim ${blocos.last().weSample} != áudio ${x.size}")
        for (i in 1 until blocos.size) {
            if (blocos[i].wsSample != blocos[i - 1].weSample) {
                out.add("partição não contígua entre ${i - 1} e $i")
            }
        }
        val comFala = ArrayList<PreviewBlockRecord>()
        for (b in blocos) {
            val ini = b.wsSample.coerceIn(0L, x.size.toLong()).toInt()
            val fim = b.weSample.coerceIn(0L, x.size.toLong()).toInt()
            var temFala = false
            for (i in ini until fim) {
                if (x[i].toInt() != 0) { temFala = true; break }
            }
            if (temFala) {
                comFala.add(b)
                if (b.state != PreviewBlockState.SUCCESS) {
                    out.add("bloco ${b.index} [$ini,$fim) tem amostra não nula mas estado=${b.state}")
                } else if (b.text.trim() != "b${b.index}") {
                    out.add("bloco ${b.index} [$ini,$fim) tem fala mas texto='${b.text}'")
                }
            } else if (b.state != PreviewBlockState.NO_SPEECH) {
                out.add("bloco ${b.index} [$ini,$fim) é silêncio digital mas estado=${b.state}")
            }
        }
        if (comFala.isEmpty()) out.add("nenhum bloco com fala no áudio esperado")
        val esperado = comFala.joinToString(" ") { "b${it.index}" }
        if (!finalText.trim().endsWith(esperado)) {
            out.add("texto final '$finalText' não termina com '$esperado' (última palavra)")
        }
        return out
    }

    /** A — bloco pendente com mais de 30 s de idade no Parar não pode sumir do texto final. */
    @Test(timeout = 60_000)
    fun a_conclusaoNaoPerdeBlocoForaDosUltimos30s() {
        val rotas = CopyOnWriteArrayList<String>()
        val b = build(temp.newFolder(), true, Dec(blockMs = { 1_500L })) { n, f -> if (n == "live_preview_block_conclusao") rotas += f }
        b.s.start()
        val x = silencio(20) + fala(850) + silencio(50) + fala(850) + silencio(50) + fala(850) + silencio(50) + fala(500)
        feed(b.s, x)
        assertTrue("4 blocos/pendências", ate(5_000) { (b.ctl().blocks?.track?.blocks?.size ?: 0) >= 3 })
        b.s.stop()
        assertTrue("T2", ate(30_000) { b.sink.t2() != null })
        val blocos = b.ctl().blocks!!.track.blocks
        println("A geometria=" + blocos.map { "${it.index}[${it.wsSample / 16000.0}-${it.weSample / 16000.0}]${it.state}:${it.error}" })
        println("A conclusao=$rotas"); println("A T2=${b.sink.t2()} terminal=${b.ctl().t2?.terminal}")
        // INT-6C §2 — nada de "qualquer NO_SPEECH serve": o oráculo confere os
        // intervalos com fala contra as AMOSTRAS da entrada, o texto de cada
        // bloco e a última palavra do texto final.
        val finalText = b.sink.t2()!!.substringAfter(":partial=").substringAfter(':')
        val violacoes = violacoesDeFala(x, blocos, finalText)
        for (p in blocos) assertNotNull("o WAV da sessao tem o audio do bloco ${p.index}", b.ctl().blocks!!.readSessionAudioPcm(p.wsSample, p.weSample))
        b.s.close()
        assertTrue("oráculo de fala (intervalos+texto+última palavra): ${violacoes.joinToString("; ")}", violacoes.isEmpty())
    }

    /** INT-6C §2 — suprimir um bloco com fala tem de matar o oráculo (não é prova decorativa). */
    @Test(timeout = 40_000)
    fun a2_oraculoDeFalaMataBlocoSuprimido() {
        val b = build(temp.newFolder(), true, Dec())
        b.s.start()
        try {
            val x = silencio(20) + fala(100) + silencio(50)
            feed(b.s, x)
            assertTrue("bloco formado", ate(5_000) { (b.ctl().blocks?.track?.blocks?.size ?: 0) >= 1 })
            b.s.stop()
            assertTrue("T2", ate(15_000) { b.sink.t2() != null })
            val blocos = b.ctl().blocks!!.track.blocks.toList()
            val finalText = b.sink.t2()!!.substringAfter(":partial=").substringAfter(':')
            val limpo = violacoesDeFala(x, blocos, finalText)
            assertTrue("linha de base sem violação: ${limpo.joinToString("; ")}", limpo.isEmpty())
            val alvo = blocos.first { bl ->
                (bl.wsSample until bl.weSample).any { i -> i < x.size && x[i.toInt()].toInt() != 0 }
            }
            val suprimido = blocos.map {
                if (it.index == alvo.index) it.copy(state = PreviewBlockState.NO_SPEECH, text = "") else it
            }
            val violacoes = violacoesDeFala(x, suprimido, finalText)
            assertTrue("suprimir o bloco ${alvo.index} com fala tem de matar a prova", violacoes.isNotEmpty())
        } finally {
            b.s.close()
        }
    }

    /** B — Parar logo depois de abrir não pode ser esquecido. */
    @Test(timeout = 60_000)
    fun b_pararLogoNoInicioNaoSePerde() {
        var perdidos = 0; val n = 6; val tempos = ArrayList<Long>()
        repeat(n) {
            val b = build(temp.newFolder(), true, Dec()); b.s.start()
            val t = System.nanoTime(); val r = b.s.stop(); tempos += (System.nanoTime() - t) / 1_000_000L
            if (r.status == TranscriptionOutcome.Status.FAILURE) perdidos++
            b.s.close()
        }
        println("B perdidos=$perdidos/$n tempos=$tempos"); assertEquals("cliques em Parar perdidos", 0, perdidos)
    }

    /** C1 — primeiro decode lento (aquecimento de 7,5 s do NPU + CPU): o texto não pode ser descartado. */
    @Test(timeout = 60_000)
    fun c1_primeiroDecodeLentoNaoDescartaTexto_emulado() {
        val b = build(temp.newFolder(), true, Dec(blockMs = { 7_500L })); b.s.start()
        feed(b.s, silencio(20) + fala(200)); Thread.sleep(150)
        val t1 = b.s.stop(); ate(20_000) { b.sink.t2() != null }
        println("C1 T1=$t1 eventos=${b.sink.ev.filter { !it.startsWith("display") }} terminal=${b.ctl().t2?.terminal}")
        b.s.close(); assertTrue("fala entregue como concluída: ${b.sink.t2()}", b.sink.t2()?.startsWith("T2:SUCCESS") == true && b.sink.t2()!!.contains("b0"))
    }

    /** C2 — mesmo caso no streaming direto (rota de CPU com ~9 s por janela). */
    @Test(timeout = 60_000)
    fun c2_passadaFinalLentaNaoDescartaTexto_direto() {
        val b = build(temp.newFolder(), false, Dec(windowMs = { 6_500L })); b.s.start()
        feed(b.s, fala(200)); Thread.sleep(150)
        val t1 = b.s.stop(); ate(25_000) { b.sink.t2() != null }
        println("C2 T1=$t1 eventos=${b.sink.ev.filter { !it.startsWith("display") }} terminal=${b.ctl().t2?.terminal}")
        b.s.close(); assertTrue("fala entregue como concluída: ${b.sink.t2()}", b.sink.t2()?.startsWith("T2:SUCCESS") == true && b.sink.t2()!!.contains("previa"))
    }

    /** D — tela que se liga depois do terminal precisa receber o T2. */
    @Test(timeout = 30_000)
    fun d_sinkLigadoDepoisRecebeOTerminal() {
        val b = build(temp.newFolder(), true, Dec(), ligaSink = false); b.s.start()
        feed(b.s, silencio(20) + fala(100)); Thread.sleep(100); b.s.stop(); assertTrue(ate(5_000) { b.ctl().t2 != null })
        b.s.setPreviewSink(b.sink); val ok = ate(1_000) { b.sink.t2() != null }
        println("D eventos=${b.sink.ev}"); b.s.close(); assertTrue("T2 entregue a quem chegou depois", ok)
    }

    /** E — trecho que falhou não pode chegar à tela como SUCCESS. */
    @Test(timeout = 30_000)
    fun e_parcialNaoViraSucesso() {
        val b = build(temp.newFolder(), true, Dec(failBlock = { it == 0 })); b.s.start()
        feed(b.s, silencio(20) + fala(200) + silencio(50) + fala(100)); ate(4_000) { (b.ctl().blocks?.track?.blocks?.size ?: 0) >= 1 }
        Thread.sleep(200); b.s.stop(); assertTrue(ate(8_000) { b.sink.t2() != null })
        println("E terminal=${b.ctl().t2?.terminal} T2=${b.sink.t2()}"); val real = b.ctl().t2?.terminal; b.s.close()
        assertEquals("pré-condição: terminal real parcial", JobTerminalState.PARTIAL, real)
        val t2 = b.sink.t2()!!
        assertFalse("PARTIAL entregue como SUCCESS pleno", t2.startsWith("T2:SUCCESS:partial=false"))
        assertTrue("estado parcial honesto no T2: $t2", t2.contains("partial=true"))
    }

    /** F — sair da tela (WhisperActivity.onDestroy só zera liveMicActive) tem de encerrar a sessão. */
    @Test(timeout = 40_000)
    fun f_sairDaTelaEncerraASessao() {
        val ativo = AtomicBoolean(true)
        val b = build(temp.newFolder(), true, Dec(), shouldCapture = { ativo.get() }); b.s.start()
        feed(b.s, silencio(20) + fala(150)); Thread.sleep(200)
        ativo.set(false)
        val encerrou = ate(6_000) { b.ctl().t2 != null }
        val nova = build(temp.newFolder(), true, Dec()); nova.s.start(); ate(1_500) { nova.sink.t2() != null }
        println("F encerrou=$encerrou proximaSessao=${nova.ctl().t1?.outcome}")
        b.s.close(); nova.s.close(); assertTrue("sessão continuou viva 6 s depois de sair da tela", encerrou)
    }

    /** G — a rota validada precisa do mesmo custo de referência da bancada. */
    @Test
    fun g_custoDaRotaValidadaIgualAoDaBancada() {
        val bancada = LiveRouteReferenceCost.resolve("v3Turbo", "NPU W8A16", null, null)
        val produto = LiveRouteReferenceCost.resolve(WhisperLocalModel.V3TURBO.displayName, PreviewBlockRoute.ORT_NPU.id, null, null)
        println("G bancada=${bancada.decodeMsPerWindow} produto=${produto.decodeMsPerWindow} (${produto.source})")
        assertEquals(bancada.decodeMsPerWindow, produto.decodeMsPerWindow)
    }

    /** H — Error fora de LinkageError no motor não pode prender a reserva do Nemotron. */
    @Test(timeout = 20_000)
    fun h_nemotronLiberaReservaEmError() {
        val lease = LocalAsrOperations.reserve(); val fechou = AtomicBoolean(false)
        val backend = object : NemotronEngine.StreamingBackend {
            override fun accept(pcm: FloatArray) { throw OutOfMemoryError("simulado") }
            override fun drainPartial() = ""
            override fun finishNative() = ""
            override fun newStream() = Unit
            override fun closeStream() = Unit
            override fun closeAll() { fechou.set(true) }
        }
        val e = NemotronEngine({ backend }, chunkMs = 560, threads = 1); e.start()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        val s = LocalAsrLiveSession(e, temp.newFolder(), reservation = lease)
        s.offer(ShortArray(16_000) { 100 }); s.producerClose()
        val livre = java.util.concurrent.CountDownLatch(1)
        Thread { LocalAsrOperations.reserve().close(); livre.countDown() }.apply { isDaemon = true; start() }
        val ok = livre.await(4, java.util.concurrent.TimeUnit.SECONDS)
        println("H reservaLiberada=$ok motorFechado=${fechou.get()}"); if (!ok) lease.close()
        assertTrue("reserva presa depois do Error", ok)
    }
}
