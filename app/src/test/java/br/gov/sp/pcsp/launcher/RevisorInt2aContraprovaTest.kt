package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Contraprovas do revisor sobre a INT-2A (commit d9c5d380c), para a INT-2B.
 *
 * Cada teste descreve o comportamento CORRETO e falha nesse commit. Pode ser
 * adaptado ao contrato novo, sem afrouxar a condição. Decodificadores simulados.
 * Copie para app/src/test/java/br/gov/sp/pcsp/launcher/.
 */
class RevisorInt2aContraprovaTest {
    @get:Rule val temp = TemporaryFolder()

    /** A trava de sessão é do processo: um teste não pode começar com a sessão do anterior ainda viva. */
    @org.junit.After fun esperaSessaoAnterior() { ate(15_000) { Thread.getAllStackTraces().keys.none { it.name == "whisper-live-session" && it.isAlive } } }

    private open class Sink : PreviewSink {
        val ev = CopyOnWriteArrayList<String>()
        val t2Ms = AtomicLong(-1L)
        val ultimo = java.util.concurrent.atomic.AtomicReference("")
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { ultimo.set(display.fullText) }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) { ev += "block:$blockId:$terminal:$text" }
        override fun onConclusionPending(t1: TranscriptionOutcome) { ev += "T1:$t1" }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { this.t2Ms.set(t2Ms); ev += "T2:${outcome.status}:$finalText" }
        fun t2() = ev.firstOrNull { it.startsWith("T2:") }
    }

    private class Dec(val blockMs: () -> Long = { 0L }, val windowMs: () -> Long = { 0L }) : WhisperLiveDecoder {
        override val windowRoute = "ORT"
        override val blockRoute = "ORT/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            val ms = windowMs(); if (ms > 0) Thread.sleep(ms)
            // Uma palavra a cada 400 ms de áudio, com tempos, para o contrato do streaming direto poder confirmar.
            val ini = (wsSample / 16L).toInt(); val fim = (weSample / 16L).toInt()
            val ks = ((ini + 399) / 400..fim / 400).filter { it * 400 + 350 <= fim }
            if (ks.isEmpty()) return LiveChunkResult.NoSpeech("vazio")
            val segs = ks.groupBy { it / 5 }.values.map { g -> LiveSegmentTime(g.joinToString(" ") { "w$it" }, (g.first() * 400 - ini).toLong(), (g.last() * 400 + 350 - ini).toLong()) }
            return LiveChunkResult.Success(ks.joinToString(" ") { "w$it" }, segs)
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            val ms = blockMs(); if (ms > 0) Thread.sleep(ms)
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
        }
    }

    private class Built(val s: WhisperLiveSession, val src: OfferPcmSource, val sink: Sink, val ctl: () -> WhisperLiveController)

    private fun agora() = System.nanoTime() / 1_000_000L

    private fun build(
        blocos: Boolean, dec: Dec, t1Ms: Long = 5_000L, sink: Sink = Sink(), clock: () -> Long = { agora() },
        embrulha: (LivePcmSource) -> LivePcmSource = { it }, dir: File = temp.newFolder(),
    ): Built {
        var ctl: WhisperLiveController? = null; val src = OfferPcmSource()
        val s = WhisperLiveSession(
            source = src, lease = null, clock = clock, startImmediately = false, t1TimeoutMs = t1Ms,
            buildController = { fonte, hooks ->
                WhisperLiveController(
                    source = embrulha(fonte), liveSettings = LiveJobSettings("pt", "teste", "teste", 1, 1, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = { agora() },
                    thermal = { LiveThermalReading.unavailable() }, routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT, previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null, workDir = dir, decoder = dec, previewBlocksMode = blocos, hooks = hooks,
                ).also { ctl = it }
            },
        )
        s.setPreviewSink(sink); return Built(s, src, sink) { requireNotNull(ctl) }
    }

    private fun fala(frames: Int): ShortArray {
        val o = ShortArray(frames * 320)
        for (f in 0 until frames) { val a = if (f % 4 == 3) 100 else 6000; for (i in 0 until 320) o[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort() }
        return o
    }
    private fun silencio(frames: Int) = ShortArray(frames * 320)
    private fun feed(s: WhisperLiveSession, x: ShortArray): Long { var o = 0; var ok = 0L; while (o < x.size) { val n = minOf(320, x.size - o); if (s.offer(x.copyOfRange(o, o + n))) ok += n; o += n }; return ok }
    private fun ate(ms: Long, c: () -> Boolean): Boolean { val d = System.nanoTime() + ms * 1_000_000L; while (System.nanoTime() < d) { if (c()) return true; Thread.sleep(2) }; return c() }

    /** A — limite do T1 com bloco em decodificação: o Parar devolve "em conclusão", nunca erro. */
    @Test(timeout = 30_000)
    fun a_limiteDoT1ComBlocoEmDecodificacaoNaoEErro() {
        val b = build(true, Dec(blockMs = { 2_500L }), t1Ms = 500L); b.s.start()
        feed(b.s, silencio(20) + fala(200) + silencio(70) + fala(60))
        assertTrue("bloco em decodificação", ate(6_000) { b.ctl().blocks?.track?.blocks?.any { it.state == PreviewBlockState.IN_FLIGHT } == true })
        val r = b.s.stop(); assertTrue(ate(15_000) { b.sink.t2() != null }); println("A stop=$r t2=${b.sink.t2()}"); b.s.close()
        assertTrue("Parar devolveu $r", r.status != TranscriptionOutcome.Status.FAILURE && r.pendingConclusion)
    }

    /** B — limite do T1 no streaming direto: o Parar devolve o texto que já estava na tela. */
    @Test(timeout = 30_000)
    fun b_limiteDoT1NoDiretoDevolveOTextoPronto() {
        val lento = AtomicBoolean(false)
        val b = build(false, Dec(windowMs = { if (lento.get()) 2_500L else 0L }), t1Ms = 500L); b.s.start()
        fun naTela() = b.sink.ultimo.get().isNotBlank()
        var n = 0; while (n++ < 60 && !naTela()) { feed(b.s, fala(25)); Thread.sleep(150) }
        assertTrue("pré-condição: já havia texto na tela", naTela()); val tela = b.sink.ultimo.get(); lento.set(true); feed(b.s, fala(100)); Thread.sleep(1_500)
        val r = b.s.stop(); assertTrue(ate(15_000) { b.sink.t2() != null }); println("B tela='$tela' stop=$r t2=${b.sink.t2()}"); b.s.close()
        assertTrue("texto pronto devolvido no Parar: $r", r.text.isNotBlank() && r.pendingConclusion)
    }

    /** C — `t2Ms` conta do Parar até o texto completo, e não a duração da sessão. */
    @Test(timeout = 30_000)
    fun c_t2MsContaDesdeOParar() {
        val b = build(true, Dec()); b.s.start(); feed(b.s, silencio(20) + fala(150)); Thread.sleep(2_000)
        val t = agora(); b.s.stop(); assertTrue(ate(8_000) { b.sink.t2() != null }); val real = agora() - t
        println("C t2Ms=${b.sink.t2Ms.get()} real=$real"); b.s.close()
        assertTrue("t2Ms=${b.sink.t2Ms.get()} para $real ms reais", b.sink.t2Ms.get() in 0L..(real + 50L))
    }

    /** D — Parar não pode ser confundido com fim do áudio (atraso simulado entre fechar a fonte e pedir o Parar). */
    @Test(timeout = 30_000)
    fun d_pararNaoViraFimDoAudio() {
        val armado = AtomicBoolean(false); val n = AtomicInteger(0)
        val b = build(true, Dec(), clock = { if (armado.get() && n.incrementAndGet() == 2) Thread.sleep(300); agora() }); b.s.start()
        val x = silencio(20) + fala(200); val total = feed(b.s, x); assertTrue(ate(5_000) { (b.ctl().session?.capturedSamples() ?: 0L) == total }); Thread.sleep(200)
        armado.set(true); b.s.stop(); assertTrue(ate(8_000) { b.sink.t2() != null })
        val fecho = b.ctl().blocks!!.track.blocks.map { it.close.name }; println("D fechamento=$fecho"); b.s.close()
        assertFalse("o último bloco fechou como fim de arquivo", fecho.last() == "EOF")
    }

    /** E — todo áudio aceito antes do Parar entra no texto (atraso simulado entre ler e gravar). */
    @Test(timeout = 30_000)
    fun e_fimDoAudioAceitoEntraNoTexto() {
        val armado = AtomicBoolean(false)
        val b = build(true, Dec(), embrulha = { f -> object : LivePcmSource { override fun read(buffer: ByteArray): Int { val r = f.read(buffer); if (r > 0 && armado.get()) Thread.sleep(150); return r }; override fun close() = f.close() } }); b.s.start()
        var total = feed(b.s, silencio(20) + fala(200)); assertTrue(ate(5_000) { (b.ctl().session?.capturedSamples() ?: 0L) == total })
        armado.set(true); total += feed(b.s, fala(5)); b.s.stop(); assertTrue(ate(8_000) { b.sink.t2() != null })
        val fim = b.ctl().stopEndSample; println("E aceito=$total fim=$fim perdido=${total - fim} (${(total - fim) / 16} ms)"); b.s.close()
        assertEquals("amostras aceitas fora do texto", total, fim)
    }

    /** F — fechar a sessão dentro do aviso final não pode travar a própria sessão. */
    @Test(timeout = 40_000)
    fun f_fecharDentroDoAvisoFinalNaoTrava() {
        var sessao: WhisperLiveSession? = null; val gasto = AtomicLong(-1L)
        val sink = object : Sink() { override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { val t = System.nanoTime(); sessao!!.close(); gasto.set((System.nanoTime() - t) / 1_000_000L); super.onConclusionFinished(outcome, finalText, t2Ms) } }
        val b = build(true, Dec(), sink = sink); sessao = b.s; b.s.start(); feed(b.s, silencio(20) + fala(100)); b.s.stop()
        assertTrue(ate(20_000) { gasto.get() >= 0L }); println("F close dentro do aviso final=${gasto.get()} ms"); b.s.close()
        assertTrue("close() prendeu a sessão por ${gasto.get()} ms", gasto.get() < 1_500L)
    }
}
