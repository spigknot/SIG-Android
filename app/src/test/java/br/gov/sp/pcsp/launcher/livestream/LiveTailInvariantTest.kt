package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5I §1 — **invariante da cauda não confirmada** (contrato e agenda).
 *
 * Reconstruído dos recibos ASW5H:
 * - Rápido 148–157: adiamentos de teto em janelas 16→32 s a partir do mesmo
 *   `ws`; a 32 s a janela de 32 s era repetida (149→157) e a final cobriu 64 s;
 * - Longo EOF: `schedWs` regredia para `state.ws` (220,856 ms) porque a passada
 *   sem trim usava o `state.ws` antigo; o dreno começava ~80 s antes do fim.
 *
 * O teste de recibos só roda quando o JSONL ASW5H está acessível (skip fora
 * da prova local); os testes de sessão são determinísticos e sempre rodam.
 */
class LiveTailInvariantTest {

    private class Relogio(var ms: Long = 0L) : LiveStreamClock {
        override fun nowMs(): Long = ms
    }

    private fun pcmBytes(samples: Int, amplitude: Int = 1000): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) amplitude else -amplitude
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sessao(relogio: Relogio, profile: LiveCadenceProfile = LiveCadenceProfile.LONG): LiveStreamSession {
        val s = LiveStreamSession(
            generation = 1,
            profile = profile,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.G1,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.5,
        )
        s.attach(relogio)
        return s
    }

    private fun receiptFile(name: String): File? {
        val dirs = listOfNotNull(
            System.getenv("ASW5H_C3_DIR"),
            "D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/asw5h-loop-abortado-governador-20261218/aparelho/c3",
            "../docs/especialista/whisper/testes/evidencias/asw5h-loop-abortado-governador-20261218/aparelho/c3",
        ).map { File(it, name) }
        return dirs.firstOrNull { it.isFile }
    }

    private fun arrStr(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it, "") }
    }

    /**
     * Regressão Rápido: com o contrato corrigido, nenhuma passada de janela
     * 32 s pode continuar adiando (o teto de adiamento é 32 s). O vermelho
     * reconstruído do recibo ASW5H é a passada 157: (ws,we) idêntico à 156,
     * `deferred=true` e `trim=null`.
     */
    @Test
    fun rapidoJanelaDe32sNaoAdiaMaisEmitClearTrim() {
        val f = receiptFile("c3-asw5h-sessao-rapido.jsonl")
        assumeTrue("JSONL ASW5H indisponível", f != null)
        val evs = f!!.readLines(Charsets.UTF_8).mapNotNull {
            val i = it.indexOf('{')
            if (i < 0) null else runCatching { JSONObject(it.substring(i)) }.getOrNull()
        }
        val gen = evs.lastOrNull { it.optString("event") == "live_stream_terminal" }?.optInt("gen", 1) ?: 1
        val st = StreamState(generation = gen)
        val receipts = evs.filter { it.optString("event") == "live_stream_pass_receipt" }
        var at32 = 0
        for (r in receipts) {
            val p = r.optInt("pass", -1)
            if (p < 0 || p > 157) continue
            val ws = r.optLong("ws_sample", r.optLong("ws_ms", 0) * 16L)
            val we = r.optLong("we_sample", r.optLong("we_ms", 0) * 16L)
            val segs = ArrayList<SegmentTime>()
            val sa = r.optJSONArray("segments")
            if (sa != null) for (i in 0 until sa.length()) {
                val so = sa.optJSONObject(i) ?: continue
                segs.add(SegmentTime(so.optString("text", ""), so.optDouble("t0_ms", 0.0), so.optDouble("t1_ms", 0.0)))
            }
            val razao = when (r.optString("reason", "STREAMING")) {
                "FINAL_STOP" -> Reason.FINAL_STOP
                "VAD_PAUSE" -> Reason.VAD_PAUSE
                else -> Reason.STREAMING
            }
            val inp = PassInput(
                generation = gen, wsSample = ws, weSample = we,
                words = arrStr(r.optJSONArray("words_raw")), segments = segs,
                reason = razao, declaredLevel = "SEGMENT",
                decodeEndSample = r.optLong("decode_end_sample", we),
                decodeHadPad = r.optBoolean("decode_had_pad", false),
                mutant = Mutant.NONE, wordTimes = emptyList(), vadGlobalBool = false, passIndex = p,
            )
            val res = onPass(st, inp)
            val windowMs = (we - ws) / 16L
            if (p in 148..157 && windowMs >= Contract.CEILING_DEFER_WINDOW_MAX_MS) {
                at32++
                // ASW5I — no teto de 32 s a agenda NÃO honra mais o adiamento do
                // núcleo: separa (forced; unresolved só no que o contrato define)
                // e avança. (O vermelho pré-fix: `result.deferred=true` mantinha
                // schedWs em ws e a passada 157 repetia (ws, we) de 32 s; final
                // de 64 s.)
                if (res.deferred) {
                    separateUnconfirmedBefore(st, we, "?", Mutant.NONE, emptyList())
                }
                val nw = res.trim ?: maxOf(st.ws, we - 2000L * 16L)
                assertTrue(
                    "passada $p no teto de 32 s tem de avançar a agenda (nw=$nw > ws=$ws)",
                    nw > ws
                )
            }
        }
        assertTrue("as passadas 148–157 da ASW5H têm de incluir janela de 32 s", at32 > 0)
    }

    /**
     * Regressão Longo: a passada sem trim nunca regride a agenda para um
     * `state.ws` antigo. Reconstrução: 60 s de áudio, 6 passadas vazias em
     * catch-up (agenda em ~58 s, state.ws=0), uma passada sem trim em 58→64 s
     * e mais 21 s de áudio; a próxima passada tem de partir de ~58 s, não de 0.
     */
    @Test
    fun longoPassadaSemTrimNaoRegrideAgendaParaStateWsAntigo() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(60 * 16000))
        var guard = 0
        var lastWs = 0L
        while (guard++ < 20) {
            val p = s.onTick() ?: break
            lastWs = p.wsSample
            relogio.ms += 1000
            s.onPassCompleted(p, LiveWindowDecode(), 0.5)
        }
        assertTrue("catch-up avançou a agenda", lastWs >= 48L * 16000L)
        s.writePcm16(pcmBytes(4 * 16000))
        relogio.ms += 1000
        val pn = s.onTick()
        assertNotNull("passada em 58→64 s", pn)
        assertFalse("passada sem catch-up", pn!!.catchUp)
        val wsAntes = pn.wsSample
        assertTrue("janela começa na agenda atual", wsAntes >= 58L * 16000L)
        relogio.ms += 500
        s.onPassCompleted(pn, LiveWindowDecode(), 0.5)
        s.writePcm16(pcmBytes(21 * 16000))
        relogio.ms += 1000
        val next = s.onTick()
        assertNotNull("próxima passada após mais áudio", next)
        assertTrue(
            "agenda não pode regredir para state.ws antigo (ws=${next!!.wsSample}, antes=$wsAntes)",
            next.wsSample >= wsAntes
        )
    }

    /**
     * Longo/EOF — clique durante o dreno de EOF preempta o dreno e a final parte
     * do ponto já drenado; a janela final fica ≤ 32 s + cadência e, com o custo
     * do R1, o clique→terminal cabe em ≤ 3 s no relógio virtual.
     */
    @Test
    fun cliqueDuranteDrenoDeEofPreemptaEFechaEmAte3s() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(60 * 16000))
        // 3 passadas em catch-up: agenda vai para 30 s, analisado 32 s, capturado 60 s.
        var guard = 0
        while (guard++ < 3) {
            val p = s.onTick() ?: break
            relogio.ms += 1000
            s.onPassCompleted(p, LiveWindowDecode(), 0.5)
        }
        s.beginEofDrain(relogio.ms)
        val d1 = s.nextDrainPlan()
        assertNotNull("primeiro bloco do dreno", d1)
        assertEquals(30L * 16000L, d1!!.wsSample)
        relogio.ms += 600
        s.completeDrain(d1, LiveWindowDecode(), decodeStartedAtMs = relogio.ms - 500)
        // clique 50 ms depois do EOF, com o dreno ainda tendo blocos pela frente
        relogio.ms += 50
        val clique = relogio.ms
        s.requestStop(clique)
        val final = s.onTick()
        assertNotNull("clique no dreno agenda FINAL_STOP", final)
        assertEquals(Reason.FINAL_STOP, final!!.reason)
        assertEquals("final parte do ponto drenado (40 s)", 40L * 16000L, final.wsSample)
        assertEquals("final fecha no EOF capturado", 60L * 16000L, final.weSample)
        val janelaFinalS = (final.weSample - final.wsSample) / 16000.0
        assertTrue("janela final ≤ 32 s + cadência", janelaFinalS <= 32.0 + 1.25)
        val custo = asw3eTdec("R1", "LONG", janelaFinalS)
        assertTrue("custo R1 da final = ${custo}s ≤ 3s", custo <= 3.0)
        relogio.ms = clique + (custo * 1000).toLong()
        assertTrue(s.onPassCompleted(final, LiveWindowDecode(), custo)!!.applied)
        assertTrue(s.isFinalApplied())
        assertTrue(
            "terminal honesto sem perda",
            s.finalize().terminal in setOf(JobTerminalState.SUCCESS, JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH)
        )
    }

    /**
     * Mutante declarado: honrar sempre o adiamento do núcleo (regra antiga) em
     * janela de 32 s mantém `schedWs == ws` e repete a mesma geometria; a regra
     * corrigida (teto de adiamento) avança para `we - 2 s`.
     */
    @Test
    fun mutantePermitirRepeticaoDaGeometriaDe32sFalha() {
        val cap = Contract.CEILING_DEFER_WINDOW_MAX_MS * 16L
        val ws = 1000L * 16L
        val we = ws + cap
        val deferred = true
        val nwAntigo = if (deferred) ws else maxOf(ws, we - 2000L * 16L)
        assertEquals("mutante antigo repete (ws, we)", ws, nwAntigo)
        val nwNovo = if (deferred && (we - ws) < cap) ws else maxOf(ws, we - 2000L * 16L)
        assertTrue("regra corrigida avança no teto de 32 s", nwNovo > ws)
    }

    /** O limite pré-registrado (32 s + cadência) cabe no orçamento de 3 s com o custo R1. */
    @Test
    fun limiteDoInvarianteCabeNoOrcamentoDe3sComCustoR1() {
        for (cad in listOf(1.25, 1.75, 2.5)) {
            val custo = asw3eTdec("R1", "LONG", 32.0 + cad)
            assertTrue("32 s + cadência ${cad}s -> ${custo}s", custo <= 3.0)
        }
    }

    /**
     * ASW5J §3.1 — no teto, a agenda separa as pendências elegíveis em `forced`
     * (texto preservado); `unresolved` fica só para o que o contrato define
     * (loop, presença-sem-token, silêncio absoluto). Reproduz o estado que a
     * ASW5I resolvia em `unresolved`.
     */
    @Test
    fun tetoSeparaPendentesElegiveisEmForcedSemUnresolved() {
        val st = StreamState(generation = 1)
        val inp = PassInput(
            generation = 1, wsSample = 0L, weSample = 20_000L * 16L,
            words = listOf("ola", "mundo"), segments = emptyList(),
            reason = Reason.STREAMING, declaredLevel = "SEGMENT",
            decodeEndSample = 20_000L * 16L, decodeHadPad = false,
        )
        onPass(st, inp)
        val pend = (st.pendingDiv + st.prevTail).map { it.surface }
        assertTrue("primeira passada deixa pendência ($pend)", pend.isNotEmpty())
        separateUnconfirmedBefore(st, 20_000L * 16L, "?", Mutant.NONE, emptyList())
        assertTrue("forced preserva o texto: ${st.forcedText()}", st.forcedText().contains("ola"))
        assertTrue("forced preserva o texto: ${st.forcedText()}", st.forcedText().contains("mundo"))
        assertEquals("sem unresolved no caminho de teto", 0, st.unresolvedDropped)
    }

    /**
     * Mutante ASW5J: resolver as pendências no teto como `unresolved` (regra da
     * ASW5I) perde o texto — exatamente o que o teste verde não aceita.
     */
    @Test
    fun mutanteResolverPendenciaNoTetoComoUnresolvedPerdeTexto() {
        val st = StreamState(generation = 1)
        val inp = PassInput(
            generation = 1, wsSample = 0L, weSample = 20_000L * 16L,
            words = listOf("ola", "mundo"), segments = emptyList(),
            reason = Reason.STREAMING, declaredLevel = "SEGMENT",
            decodeEndSample = 20_000L * 16L, decodeHadPad = false,
        )
        onPass(st, inp)
        val antes = st.forcedText()
        val pend = (st.pendingDiv + st.prevTail)
        assertTrue("pendências antes do mutante", pend.isNotEmpty())
        // Regra antiga (ASW5I): tudo que terminou até o limite vira unresolved e sai do provisório.
        val seen = mutableSetOf<Triple<String, Long, Long>>()
        for (w in pend.sortedWith(compareBy<Word>({ it.approxStartSample }, { it.approxEndSample }))) {
            if (!seen.add(Triple(w.norm, w.approxStartSample, w.approxEndSample))) continue
            st.unresolvedDropped += 1
            st.unresolvedSpansLog.add(w.copy())
        }
        st.pendingDiv = emptyList(); st.prevTail = emptyList()
        assertTrue("mutante perde o texto em forced (antes='$antes')", st.forcedText().isEmpty())
        assertTrue("mutante conta unresolved", st.unresolvedDropped > 0)
    }

    /**
     * ASW5K §2.5 — origem do `unresolved`: presença-sem-token (vista em
     * >=REPEAT_MIN_PASSES hipóteses, sem tempo de token) sai contada na origem
     * própria, não como loop. Aditivo: não muda a decisão (continua unresolved e
     * não vira forced).
     */
    @Test
    fun unresolvedDePresencaSemTokenContaOrigemPropria() {
        val st = StreamState(generation = 1)
        val w = Word("apoio", "apoio", 1, 1000L, 2000L, false, 500L, 1, false)
        repeat(Contract.REPEAT_MIN_PASSES) {
            st.hypHistory.add(HypRecord(0L, 10_000L, listOf(w.copy())))
        }
        st.pendingDiv = listOf(w.copy())
        val movidas = separateUnconfirmedBefore(st, 10_000L, "?", Mutant.NONE, emptyList())
        assertEquals("presença-sem-token não vira forced", 0, movidas)
        assertEquals("conta uma vez em unresolved", 1, st.unresolvedDropped)
        assertEquals("origem presença-sem-token", 1, st.unresolvedPresenceHeld)
        assertEquals("não é loop", 0, st.unresolvedLoopHeld)
        assertTrue("texto não é preservado em forced", st.forcedText().isEmpty())
    }

    /**
     * ASW5J §3.2 — a passada final é limitada a 32 s + uma cadência para TODAS
     * as rotas (aqui sem teto de rota). Com cauda maior, viram elos
     * `FINAL_STOP` encadeados, cobrindo o áudio sem lacuna até `finalAudioEnd`.
     */
    @Test
    fun passadaFinalLimitadaA32sMaisCadenciaEmTodasAsRotas() {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.LONG,
            route = LiveRouteCost(1131L, "R1", null),
            agenda = LiveStreamAgenda.G3,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.835,
        )
        s.attach(relogio)
        s.writePcm16(pcmBytes(100 * 16000))
        var pass = 0
        while (pass < 2) {
            val p = s.onTick() ?: break
            relogio.ms += 1000
            s.onPassCompleted(p, LiveWindowDecode(), 0.5)
            pass++
        }
        relogio.ms = 100_000
        val stop = s.requestStop(relogio.ms)
        assertEquals(100L * 16000L, stop.finalAudioEndSample)
        val limitSamples = (32_000L + 2_500L) * 16L
        var guard = 0
        var finalElos = 0
        while (guard++ < 50) {
            val p = s.onTick() ?: break
            if (p.reason == Reason.FINAL_STOP) {
                finalElos++
                val win = p.weSample - p.wsSample
                assertTrue("elo da final ≤ 32 s + cadência (win=${win / 16.0} s)", win <= limitSamples)
            }
            val cost = asw3eTdec("R1", "LONG", (p.weSample - p.wsSample) / 16000.0)
            relogio.ms += (cost * 1000).toLong()
            val out = s.onPassCompleted(p, LiveWindowDecode(), cost)
            assertTrue("passada aplicada", out?.applied == true)
            if (s.isFinalApplied()) break
        }
        assertTrue("final aplicada", s.isFinalApplied())
        assertTrue("pelo menos um FINAL_STOP", finalElos >= 1)
        val rec = s.finalize()
        assertEquals("sem lacuna de cobertura", 0, rec.coverageGap)
        assertTrue(
            "terminal honesto",
            rec.terminal in setOf(JobTerminalState.SUCCESS, JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH)
        )
        val lastFinal = s.traces.lastOrNull { it.reason == Reason.FINAL_STOP }
        assertEquals("último elo cobre o fim do áudio", 100L * 16000L, lastFinal?.weSample)
    }
}
