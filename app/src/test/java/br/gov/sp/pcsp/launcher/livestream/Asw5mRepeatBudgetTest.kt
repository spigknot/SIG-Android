package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.LiveSegmentTime
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * ASW5M §2/§4 — **repetição limitada com orçamento do Parar**:
 * - tabela R1 medida e orçamento (2,5 s pelo máximo; elo final ≤ 32 s + cadência);
 * - **vermelho**: a sequência real do Rápido ASW5I (passadas 101–145), alimentada
 *   pelo caminho do bridge/contrato com a evidência do PCM e o espelho da agenda
 *   ASW5I, não confirma nada (k_commit=0 nas 45) e o teto de 32 s deferido é
 *   separado em vez de repetido (passada 114 avança para `we − 2 s` = 181,21 s);
 * - **verde com a regra**: repetir a decodificação da geometria de 32 s (o hold
 *   que a variante ASW5M reabilita) dá ao LocalAgreement a chance de concordar:
 *   a passada repetida confirma o texto que a original deixou pendente;
 * - **mutantes**: repetição ilimitada (H) leva a cauda de 64 s a dois elos com
 *   custo máximo de 3,89 s (> 3 s); orçamento ignorado mantém a cauda de 39,88 s
 *   em dois elos (3,15 s > 3 s) — o orçamento é o que a limita a um elo;
 * - **negativos**: `ASW5M_R0` é o default (NONE) sem mudança — mesma sessão,
 *   mesmo estado; a suíte e os diferenciais provam o default de produto.
 */
class Asw5mRepeatBudgetTest {

    private fun receiptFile(name: String): File? {
        val dirs = listOfNotNull(
            System.getenv("ASW5M_C3_DIR"),
            "D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/asw5i-cauda-limitada-replay-20261218/aparelho/c3",
            "E:/SIG-whisper-testes/ASW5I/device/c3",
            "../docs/especialista/whisper/testes/evidencias/asw5i-cauda-limitada-replay-20261218/aparelho/c3",
        ).map { File(it, name) }
        return dirs.firstOrNull { it.isFile }
    }

    private fun pcmFile(): File? {
        val dirs = listOfNotNull(
            System.getenv("ASW5M_PCM"),
            "E:/SIG-whisper-testes/ASW5I/fixtures/asw5i-LONG-300S.pcm",
            "../docs/especialista/whisper/testes/evidencias/asw5i-cauda-limitada-replay-20261218/fixtures/asw5i-LONG-300S.pcm",
        ).map { File(it) }
        return dirs.firstOrNull { it.isFile }
    }

    private fun lerEventos(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (line in file.readLines(Charsets.UTF_8)) {
            val i = line.indexOf('{')
            if (i < 0) continue
            try {
                out.add(JSONObject(line.substring(i)))
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun arrStr(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it, "") }
    }

    private fun bytesToShorts(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
        }
        return out
    }

    private fun segsDe(r: JSONObject): List<LiveSegmentTime> {
        val out = ArrayList<LiveSegmentTime>()
        val sa = r.optJSONArray("segments")
        if (sa != null) for (i in 0 until sa.length()) {
            val so = sa.optJSONObject(i) ?: continue
            out.add(
                LiveSegmentTime(
                    so.optString("text", ""),
                    Math.round(so.optDouble("t0_ms", 0.0)),
                    Math.round(so.optDouble("t1_ms", 0.0)),
                ),
            )
        }
        return out
    }

    private class Receipts {
        val passas: List<JSONObject>
        val pcm: ShortArray

        constructor(passas: List<JSONObject>, pcm: ShortArray) {
            this.passas = passas
            this.pcm = pcm
        }
    }

    private fun recibosRapidoComPcm(): Receipts {
        val rf = receiptFile("c3-asw5i-sessao-rapido.jsonl")
        val pf = pcmFile()
        assumeTrue("recibo ASW5I Rápido indisponível", rf != null)
        assumeTrue("PCM LONG-300S da ASW5I indisponível", pf != null)
        val ev = lerEventos(rf!!)
        val term = ev.lastOrNull { it.optString("event") == "live_stream_terminal" }
        val gen = term?.optInt("gen", -1) ?: -1
        val passas = ev.filter {
            it.optString("event") == "live_stream_pass_receipt" &&
                (gen < 0 || !it.has("gen") || it.optInt("gen", -1) == gen)
        }
        return Receipts(passas, bytesToShorts(pf!!.readBytes()))
    }

    /**
     * Espelho do caminho do app para as passadas reais até a 145 (a sessão é
     * alimentada desde o início: o estado do contrato vem de todas as passadas,
     * como no replay), com a evidência do PCM calculada na janela e o avanço da
     * agenda da sessão.
     *
     * - `red` (ASW5I): clamp de 32 s do onTick; no teto 32 s deferido, separa e
     *   avança para `we − 2 s`; não repete geometria.
     * - `green` (ASW5M §2.1(a)(b), R=1, sem orçamento): clamp desligado; no teto
     *   32 s deferido com `decodes(G) ≤ R`, segura a origem e a MESMA geometria é
     *   decodificada de novo; esgotado R, separa pelo contrato e avança.
     *
     * @return (k_commit nas passadas 101–145, geometrias repetidas, deferidas 32 s
     *   em 101–145)
     */
    private fun rodarRapidoAte145(mode: String): Triple<Int, Int, List<Int>> {
        val rc = recibosRapidoComPcm()
        val seq = rc.passas.filter { it.optInt("pass", -1) in 1..145 }.sortedBy { it.optInt("pass") }
        assertTrue("ao menos 45 passadas reais 101–145", seq.count { it.optInt("pass", -1) in 101..145 } >= 45)
        val bridge = LiveStreamBridge(generation = 1, level = "SEGMENT", mutant = Mutant.NONE)
        val st = bridge.committer.state
        val green = mode == "green"
        var schedWs = 0L
        var analysedEnd = 0L
        var commits101a145 = 0
        val geoms = HashMap<String, Int>()
        val deferredAt32 = ArrayList<Int>()
        for (r in seq) {
            val p = r.optInt("pass", -1)
            val ws = r.optLong("ws_sample", 0L)
            val we = r.optLong("we_sample", 0L)
            val win = we - ws
            val key = "${ws}_${we}"
            if (!green && schedWs + 32_000L * 16L <= analysedEnd) {
                val limite = analysedEnd - 32_000L * 16L + 1_000L * 16L
                separateUnconfirmedBefore(st, limite, "?", Mutant.NONE, st.lastEvidenceAbs)
                schedWs = maxOf(st.ws, limite)
            }
            var res = passaPeloBridge(bridge, rc.pcm, r)
            geoms[key] = (geoms[key] ?: 0) + 1
            if (p in 101..145) commits101a145 += res.kCommit
            analysedEnd = maxOf(analysedEnd, we)
            var deferred32 = res.deferred && win >= 32_000L * 16L
            if (deferred32) {
                if (p in 101..145) deferredAt32.add(p)
                if (green && (geoms[key] ?: 0) <= 1) {
                    // segura a origem: a mesma geometria é decodificada de novo (R=1)
                    schedWs = res.trim ?: maxOf(st.ws, ws)
                    res = passaPeloBridge(bridge, rc.pcm, r)
                    geoms[key] = (geoms[key] ?: 0) + 1
                    if (p in 101..145) commits101a145 += res.kCommit
                    deferred32 = res.deferred && win >= 32_000L * 16L
                }
                if (deferred32) {
                    // R esgotado: separação do contrato (forced) e avanço do default
                    separateUnconfirmedBefore(st, we, "?", Mutant.NONE, st.lastEvidenceAbs)
                    schedWs = res.trim ?: maxOf(st.ws, we - 2_000L * 16L)
                } else {
                    schedWs = res.trim ?: maxOf(st.ws, ws)
                }
            } else {
                schedWs = res.trim ?: maxOf(st.ws, ws)
            }
        }
        val repeats = geoms.values.count { it > 1 }
        return Triple(commits101a145, repeats, deferredAt32)
    }

    /** Uma passada real pelo bridge/contrato (caminho do replay: onDecode). */
    private fun passaPeloBridge(bridge: LiveStreamBridge, pcm: ShortArray, r: JSONObject): PassResult {
        val ws = r.optLong("ws_sample", 0L)
        val we = r.optLong("we_sample", 0L)
        val words = arrStr(r.optJSONArray("words_raw"))
        val segs = ArrayList<SegmentTime>()
        val sa = r.optJSONArray("segments")
        if (sa != null) for (i in 0 until sa.length()) {
            val so = sa.optJSONObject(i) ?: continue
            segs.add(SegmentTime(so.optString("text", ""), so.optDouble("t0_ms", 0.0), so.optDouble("t1_ms", 0.0)))
        }
        val a = ws.coerceAtLeast(0L).toInt()
        val b = we.coerceAtMost(pcm.size.toLong()).toInt()
        val winPcm = if (b > a) pcm.copyOfRange(a, b) else ShortArray(0)
        val ev = liveVadEvidenceWindow(winPcm, ws)
        val evAbs = liveSilenceEvidenceAbsWindow(winPcm, ws)
        return bridge.onDecode(
            decode = LiveWindowDecode(words = words, segments = segs, wordTimes = emptyList()),
            wsSample = ws,
            weSample = we,
            reason = Reason.STREAMING,
            decodeEndSample = we,
            decodeHadPad = false,
            evidence = ev,
            evidenceAbs = evAbs,
            passIndex = r.optInt("pass", 0),
        )
    }

    /** §2.1(c) — tabela R1 medida: 16 s e 32 s batem com o cost-model da ASW5J. */
    @Test
    fun tabelaR1MedidaEhOrcamentoDoParar() {
        assertEquals(1.064, LiveR1DecodeCost.costS(12.0, true), 1e-4)
        assertEquals(1.177, LiveR1DecodeCost.costS(16.0, true), 2e-3)
        assertEquals(2.124, LiveR1DecodeCost.costS(32.0, true), 1e-3)
        assertEquals(1.988, LiveR1DecodeCost.costS(32.0, false), 1e-3)
        for (cad in listOf(1.25, 1.75, 2.5)) {
            val cap = LiveStopBudget.capSamples(cad)
            assertEquals("elo máximo (cap) é a cauda permitida (cad=$cad)", cap, LiveStopBudget.allowedTailSamples(cap, maxMode = true))
            assertTrue(LiveStopBudget.finalCostMs(cap, cap, maxMode = true) <= LiveStopBudget.MAX_COST_MS)
            // 1 ms além do cap já exige 2 elos e passa de 2,5 s pelo máximo
            assertTrue(LiveStopBudget.finalCostMs(cap + 16L, cap, maxMode = true) > LiveStopBudget.MAX_COST_MS)
        }
    }

    /**
     * Vermelho §4 — sequência real do Rápido ASW5I (101–145): 45 passadas sem
     * confirmação; o teto 32 s deferido (114 e 126) é separado e a agenda avança
     * para `we − 2 s`, sem repetir a geometria.
     */
    @Test
    fun sequenciaRealRapidoAsw5i101a145Vermelha() {
        val (commits, repeats, deferred) = rodarRapidoAte145("red")
        assertEquals("a sequência real 101–145 não confirma nada (vermelho)", 0, commits)
        assertEquals("nenhuma geometria repetida no vermelho", 0, repeats)
        assertTrue("há teto 32 s deferido na sequência: $deferred", deferred.size >= 2)
        assertTrue("passada 114 deferida no teto (deferidas=$deferred)", 114 in deferred)
    }

    /**
     * Verde com a regra — a passada 114 (32 s, deferida, sem confirmação) é
     * decodificada de novo (R=1, hold) e a repetida confirma pelo LocalAgreement
     * o que a original deixou pendente: k_commit > 0 na repetição.
     */
    @Test
    fun rapidoComARegraRepeteAJanelaDe32sELocalAgreementConfirma() {
        val (commits, repeats, deferred) = rodarRapidoAte145("green")
        assertTrue("há teto 32 s deferido na sequência: $deferred", deferred.isNotEmpty())
        assertTrue("a regra repete a geometria de 32 s (repeats=$repeats)", repeats >= 1)
        assertTrue("com a regra a sequência volta a confirmar texto (commits=$commits)", commits > 0)
    }

    /**
     * Mutante 1 (repetição ilimitada sem orçamento): a cauda de 64 s da H (a
     * geometria de 32 s repetida + final) vira dois elos FINAL_STOP cujo custo
     * pelo máximo passa de 3 s (3,89 s); o orçamento é quem impede esse caso.
     */
    @Test
    fun mutanteRepeticaoIlimitadaSemOrcamentoEstouraOCustoDoParar() {
        val cap = LiveStopBudget.capSamples(1.25)
        val cauda64 = Math.round(64.003438 * 16_000.0)
        val elos = LiveStopBudget.elos(cauda64, cap)
        assertEquals("64 s -> 2 elos (33,25 s + 30,75 s)", 2, elos.size)
        val custo = LiveStopBudget.finalCostMs(cauda64, cap, maxMode = true)
        assertTrue("custo máximo dos elos da cauda H de 64 s = ${"%.1f".format(custo)} ms > 3 s", custo > 3_000.0)
        assertTrue(LiveStopBudget.allowedTailSamples(cap, maxMode = true) < cauda64)
    }

    /**
     * Mutante 2 (orçamento ignorado): a cauda de 39,88 s do caso Rápido da ASW5L
     * vira 33,25 + 6,63 s e custa 3,152 s pelo máximo — acima de 3 s; com o
     * orçamento, a agenda separa o trecho mais antigo até a cauda caber no elo.
     */
    @Test
    fun mutanteOrcamentoIgnoradoDeixaCaudaAcimaDoRequisito() {
        val cap = LiveStopBudget.capSamples(1.25)
        val cauda39 = Math.round(39.8834375 * 16_000.0)
        val custo = LiveStopBudget.finalCostMs(cauda39, cap, maxMode = true)
        assertTrue("custo máximo de 39,88 s em dois elos = ${"%.1f".format(custo)} ms > 3 s", custo > 3_000.0)
        val permitido = LiveStopBudget.allowedTailSamples(cap, maxMode = true)
        assertTrue("cauda permitida (um elo) < 39,88 s", permitido < cauda39)
    }

    /**
     * Negativo: `ASW5M_R0` (sem repetição, sem orçamento) é o default (NONE) —
     * duas sessões iguais (NONE × R0) produzem o mesmo traço e o mesmo estado.
     */
    @Test
    fun negativoR0EhODefaultSemMudanca() {
        fun sessao(v: Mutant): LiveStreamSession {
            val s = LiveStreamSession(
                generation = 1,
                profile = LiveCadenceProfile.FAST,
                route = LiveRouteCost(1131L, "R1"),
                agenda = LiveStreamAgenda.G1,
                level = "SEGMENT",
                tailPadMs = 300L,
                initialTdecHatS = 0.5,
                variant = v,
            )
            val t = longArrayOf(0L)
            s.attach(LiveStreamClock { t[0] })
            val pcm = ByteArray(60 * 16_000 * 2)
            for (i in 0 until 60 * 16_000) {
                val vv = if (i % 2 == 0) 1000 else -1000
                pcm[2 * i] = (vv and 0xFF).toByte()
                pcm[2 * i + 1] = ((vv shr 8) and 0xFF).toByte()
            }
            s.writePcm16(pcm)
            var guard = 0
            while (guard++ < 8) {
                val p = s.onTick() ?: break
                t[0] += 600
                s.onPassCompleted(p, LiveWindowDecode(), decodeSecondsOverride = 0.5)
            }
            return s
        }
        val a = sessao(Mutant.NONE)
        val b = sessao(Mutant.ASW5M_R0)
        assertEquals("NONE × R0: passadas iguais", a.traces.size, b.traces.size)
        assertEquals("NONE × R0: committed igual", a.committer.state.committedText(), b.committer.state.committedText())
        assertEquals("NONE × R0: schedWs depois do 1º tick", a.traces.firstOrNull()?.weSample, b.traces.firstOrNull()?.weSample)
        assertNotNull(a.traces.firstOrNull())
    }
}
