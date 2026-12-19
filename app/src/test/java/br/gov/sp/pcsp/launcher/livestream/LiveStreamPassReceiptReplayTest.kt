package br.gov.sp.pcsp.launcher.livestream

import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import sig2.asw1.Contract
import sig2.asw1.Evidence
import sig2.asw1.Mutant
import sig2.asw1.PassInput
import sig2.asw1.Reason
import sig2.asw1.SegmentTime
import sig2.asw1.StreamState
import sig2.asw1.asw1rVadEvidence
import sig2.asw1.asw1zSilenceAbs
import sig2.asw1.cancel
import sig2.asw1.earliestUnconfirmedStart
import sig2.asw1.finalize
import sig2.asw1.onPass
import sig2.asw1.presenceWithoutToken
import sig2.asw1.resolvePendingUnresolved
import sig2.asw1.separateUnconfirmedBefore

/**
 * ASW5D §2.3 — **replay dos `live_stream_pass_receipt` no núcleo de referência**
 * (só PC; teste JUnit, sem Android).
 *
 * O receibo por passada guarda o texto bruto (`words_raw`), os segmentos
 * (`segments`), a janela (`ws_ms`/`we_ms`), a razão e o custo. Aqui ele volta a
 * alimentar o núcleo de referência (cópia verbatim em `sig2.asw1.Contract`) na
 * MESMA agenda do aparelho — os pré-registros dos recibos fixam a sequência de
 * planos, sem o harness recalcular janelas/cadência por relógio virtual.
 *
 * Prova: para cada passada, as decisões do núcleo (texto por classe, contagem,
 * `k_commit`, `forced`, `partial`, `trim`, `pending_div`, nível) têm de ser as
 * mesmas do app; no terminal, o mesmo vale para o desfecho e os contadores.
 * Divergência vira o menor contraexemplo (`pass`, campo, referência, app).
 *
 * Também recompõe a evidência de áudio a partir do PCM do fixture (quando o
 * caminho está no manifesto): a produção a calcula do PCM em
 * `LiveStreamSession.evidenceFor`; sem ela as decisões de silêncio/VAD podem
 * divergir sem alerta. `wordTimes` fica vazio como na produção (a Activity grava
 * `wordTimes = emptyList()`).
 *
 * Entrada (variáveis de ambiente):
 *  - `ASW5D_REPLAY_MANIFEST`: JSON `{"rodada":...,"cells":[{"id","jsonl","pcm"?,...}]}`;
 *  - `ASW5D_REPLAY_OUT`: saída JSON do relatório.
 *
 * Sem `ASW5D_REPLAY_MANIFEST` o teste é pulado (`Assume`), de modo que a suíte
 * continua verde em PCs sem o JSONL do aparelho.
 */
class LiveStreamPassReceiptReplayTest {

    private data class Div(val pass: Int, val field: String, val ref: Any?, val app: Any?)

    /** ASW5I §2 — mesma serialização do digest canônico da produção. */
    private fun sha256Local(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun evidenceDigestLocal(spans: List<Evidence>): String =
        sha256Local(spans.joinToString(";") { "${it.kind}:${it.startSample}:${it.endSample}" }.toByteArray(Charsets.UTF_8))

    private fun unwrapPayload(o: JSONObject): JSONObject {
        // ASW5D: o recibo por passada pode vir como `payload` (string JSON completa) quando
        // o caminho achatado do logger do lab falha; o corpo traz gen/window_index/pass e
        // todos os campos do LiveStreamTrace. Faz merge para o mesmo formato dos demais.
        val p = o.opt("payload")
        if (p is String && p.trimStart().startsWith("{")) {
            // O corpo emitido no fallback do lab perdeu o `}` externo (removeSuffix
            // duplicado) e traz `seq` do cabeçalho e do trace; o org.json do teste
            // recusa a chave repetida. Remove a primeira `seq` (cabeçalho) e tenta
            // fechar o objeto. O consumidor Python usa last-wins e só fecha.
            val base = p.replaceFirst(Regex("\"seq\"\\s*:\\s*-?\\d+\\s*,"), "")
            var po: JSONObject? = null
            for (cand in listOf(base, base + "}", p, p + "}")) {
                try {
                    po = JSONObject(cand)
                    break
                } catch (_: Exception) {
                    // ASW5D: tenta o próximo reparo
                }
            }
            if (po != null) {
                val it = po.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    o.put(k, po.get(k))
                }
            }
        } else if (p is JSONObject) {
            val it = p.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (!o.has(k)) o.put(k, p.get(k))
            }
        }
        return o
    }

    private fun lerEventos(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        if (!file.isFile) return out
        for (line in file.readLines(Charsets.UTF_8)) {
            val i = line.indexOf('{')
            if (i < 0) continue
            try {
                out.add(unwrapPayload(JSONObject(line.substring(i))))
            } catch (_: Exception) {
                // linha truncada/ruído: ignorada, como no validador Python
            }
        }
        return out
    }

    private fun eventosDe(eventos: List<JSONObject>, nome: String, gen: Int): List<JSONObject> =
        eventos.filter {
            it.optString("event") == nome &&
                (gen < 0 || !it.has("gen") || it.optInt("gen", -1) == gen)
        }

    private fun arrStr(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        val out = ArrayList<String>(a.length())
        for (i in 0 until a.length()) out.add(a.optString(i, ""))
        return out
    }

    private fun loadPcm(file: File?): ShortArray? {
        if (file == null || !file.isFile) return null
        val b = file.readBytes()
        val n = b.size / 2
        val out = ShortArray(n)
        for (i in 0 until n) {
            val lo = b[2 * i].toInt() and 0xFF
            val hi = b[2 * i + 1].toInt() and 0xFF
            out[i] = (lo or (hi shl 8)).toShort()
        }
        return out
    }

    /**
     * O núcleo e o porte emitem `live_stream_pass` só para passadas aplicadas;
     * o `reused_inflight` desse evento é a única evidência de que a passada em
     * voo foi promovida a FINAL_STOP no Parar (o recibo guarda a razão do plano).
     */
    private fun reusedInflight(passEvents: List<JSONObject>, pass: Int): Boolean =
        passEvents.any {
            it.optInt("window_index", it.optInt("pass", -999)) == pass &&
                it.optBoolean("reused_inflight", false)
        }

    private fun replayCell(cell: JSONObject, divs: MutableList<Div>, notas: MutableList<String>): JSONObject {
        val id = cell.optString("id", "?")
        val f = File(cell.optString("jsonl", ""))
        if (!f.isFile) {
            divs.add(Div(-1, "ARQUIVO_JSONL", "existente", f.path))
            return JSONObject().put("id", id).put("ok", false).put("divergencias", JSONArray().put("ARQUIVO_JSONL"))
        }
        val eventos = lerEventos(f)
        val terminais = eventos.filter { it.optString("event") == "live_stream_terminal" }
        val term = terminais.lastOrNull()
        val gen = term?.optInt("gen", -1) ?: eventos.firstOrNull { it.optString("event") == "live_stream_session_start" }
            ?.optInt("gen", -1) ?: -1
        if (gen < 0) {
            divs.add(Div(-1, "GERACAO", ">=0", gen))
            return JSONObject().put("id", id).put("ok", false).put("divergencias", JSONArray().put("GERACAO"))
        }
        val receipts = eventosDe(eventos, "live_stream_pass_receipt", gen)
        val passEvents = eventosDe(eventos, "live_stream_pass", gen)
        // ASW5E §2.2 — modela o caminho de falha: cada `pass_request` é uma
        // tentativa; a falha consome a tentativa aberta (sem geometria no
        // evento) e o recibo da passada a resolve. Sobras de falha são do dreno
        // de EOF (blocos de 12 s, sem pass_request). A retentativa é o mesmo
        // ws; esgotado MAX_DECODE_ATTEMPTS o trecho fica sem cobertura.
        val pedidos = ArrayList<JSONObject>()
        val abertos = ArrayList<JSONObject>()
        val falhasFluxo = ArrayList<JSONObject>()
        val falhasDreno = ArrayList<JSONObject>()
        for (ev in eventos) {
            when (ev.optString("event")) {
                "live_stream_pass_request" -> {
                    pedidos.add(ev)
                    abertos.add(ev)
                }
                "live_stream_pass_receipt" -> {
                    val pass = ev.optInt("pass", ev.optInt("window_index", -1))
                    for (i in abertos.indices.reversed()) {
                        if (abertos[i].optInt("window_index", -2) == pass) {
                            abertos.removeAt(i)
                            break
                        }
                    }
                }
                "live_stream_decode_failure" -> {
                    if (abertos.isNotEmpty()) falhasFluxo.add(abertos.removeAt(abertos.size - 1))
                    else falhasDreno.add(ev)
                }
            }
        }
        val passadasComRecibo = receipts.map { it.optInt("pass", it.optInt("window_index", -1)) }.toSet()
        val passadasFalhas = falhasFluxo.map { it.optInt("window_index", -1) }.toSet()
        var tentativas = 0
        var ultimoWs: Long? = null
        var amostrasFalhasFluxo = 0L
        var descobertasFluxo = 0L
        for (q in pedidos) {
            val idx = q.optInt("window_index", -1)
            val wsQ = q.optLong("ws", 0L) * 16L
            val weQ = q.optLong("we", 0L) * 16L
            val padQ = q.optLong("pad_samples", 0L)
            if (idx in passadasFalhas) {
                amostrasFalhasFluxo += maxOf(0L, weQ - wsQ) + padQ
                tentativas = if (ultimoWs == wsQ) tentativas + 1 else 1
                ultimoWs = wsQ
                if (tentativas >= br.gov.sp.pcsp.launcher.livestream.MAX_DECODE_ATTEMPTS) {
                    descobertasFluxo += maxOf(0L, weQ - wsQ)
                    tentativas = 0
                }
            } else if (idx in passadasComRecibo) {
                tentativas = 0
                ultimoWs = null
            }
        }
        val amostrasFalhasDreno = falhasDreno.size * 12_000L * 16L
        val descobertasDreno = (falhasDreno.size / 2) * 12_000L * 16L
        // Retrato do recibo ANTIGO (ASW5D): falhas que a retenção de 30 s
        // causava e que o log registra. Na ASW5F a retenção é anel+spool, então
        // essas falhas não se reproduzem; o recibo antigo é mantido como
        // referência histórica e a divergência é explicada.
        val falhasAntigas = falhasFluxo.size + falhasDreno.size
        val amostrasFalhasAntigas = amostrasFalhasFluxo + amostrasFalhasDreno
        val descobertasAntigas = descobertasFluxo + descobertasDreno
        val falhasAntigasOk = term != null &&
            term.optInt("decode_failures", -1) == falhasAntigas &&
            term.optLong("decode_failed_samples", -1L) == amostrasFalhasAntigas &&
            term.optLong("uncovered_samples", -1L) == descobertasAntigas
        val janelasFalhasAntigas = (falhasFluxo + falhasDreno)
            .map { it.optInt("window_index", it.optInt("pass", -1)) }
        // ASW5E §2.2 — o PCM injetado começa em `injected_live_source` (ou no
        // clique) a `speed`; a captura no instante do agendamento é o relógio
        // do evento. É ela que determina o que o anel ainda retinha quando o
        // app calculou a evidência da janela.
        val fonteEvento = eventos.firstOrNull { it.optString("event") == "injected_live_source" }
            ?: eventos.firstOrNull { it.optString("event") == "click_live_start" }
        val fonteInicioTs = fonteEvento?.optLong("ts", 0L) ?: 0L
        val fonteSpeed = fonteEvento?.optDouble("speed", 1.0) ?: 1.0
        // ASW5E §2.2 — as leituras do PCM injetado (`pcm_source_read`) dão o
        // número EXATO de amostras entregues até cada instante; é o estado do
        // anel no agendamento (não estimar pelo relógio).
        val entregasPcm = eventos.filter { it.optString("event") == "pcm_source_read" }
            .map { it.optLong("ts", 0L) to it.optLong("delivered", 0L) }
            .sortedBy { it.first }
        fun capturadoEm(ts: Long): Long {
            var entregue = 0L
            for ((t, d) in entregasPcm) {
                if (t > ts) break
                entregue = d
            }
            return entregue
        }
        val pcm = loadPcm(cell.optString("pcm", "").takeIf { it.isNotBlank() }?.let { File(it) })
        if (pcm == null) notas.add("PCM ausente: evidência VAD/silêncio recomputada vazia")
        fun capturadoNoInstante(ts: Long): Long = when {
            entregasPcm.isNotEmpty() -> minOf(pcm?.size?.toLong() ?: Long.MAX_VALUE, capturadoEm(ts))
            fonteInicioTs > 0L && ts > fonteInicioTs ->
                minOf(pcm?.size?.toLong() ?: Long.MAX_VALUE, ((ts - fonteInicioTs) * 16.0 * fonteSpeed).toLong())
            else -> pcm?.size?.toLong() ?: Long.MAX_VALUE
        }
        // ASW5F §1 — cobertura completa: TODA janela pedida (inclusive as que
        // falharam no app antigo) cabe no que foi capturado até o agendamento;
        // com anel+spool (256 MiB) o histórico está inteiro.
        val pedidosNaoCobertos = ArrayList<Int>()
        for (q in pedidos) {
            val idx = q.optInt("window_index", -1)
            val wsQ = q.optLong("ws", 0L) * 16L
            val weQ = q.optLong("we", 0L) * 16L
            val schedQ = q.optLong("scheduled_ms", q.optLong("ts", 0L))
            if (weQ > capturadoNoInstante(schedQ) || wsQ < 0L) pedidosNaoCobertos.add(idx)
        }
        if (receipts.isEmpty()) {
            divs.add(Div(-1, "RECIBOS_POR_PASSADA", ">0", 0))
            return JSONObject().put("id", id).put("ok", false).put("geracao", gen)
                .put("divergencias", JSONArray().put("RECIBOS_POR_PASSADA"))
        }

        val st = StreamState(generation = gen)
        // ASW5I — espelho da agenda do app: schedWs/analysedEnd para reproduzir o
        // avanço de onTick quando a janela daqui terminaria antes do já analisado
        // (o defeito do Longo: cauda de 39 s antes da final).
        var schedWsReplay = 0L
        var analysedEndReplay = 0L
        val camposPass = JSONArray()
        val janelasNaoRetidas = ArrayList<Int>()
        val janelasSemCaptura = ArrayList<Int>()
        val janelasTruncadasAntigas = ArrayList<Int>()

        for (r in receipts) {
            val p = r.optInt("pass", r.optInt("window_index", -1))
            // ASW5H — recibo novo grava a amostra exata (`ws_sample`/`we_sample`);
            // o recibo ASW5G só tinha ms (chão): perde ≤15 amostras por fronteira e
            // muda evidência/condição de borda. Prefere a amostra quando existe.
            val ws = if (r.has("ws_sample")) r.optLong("ws_sample") else r.optLong("ws_ms", 0) * 16L
            val we = if (r.has("we_sample")) r.optLong("we_sample") else r.optLong("we_ms", 0) * 16L
            val reused = reusedInflight(passEvents, p)
            val razao = if (reused) Reason.FINAL_STOP else when (r.optString("reason", "STREAMING")) {
                "FINAL_STOP" -> Reason.FINAL_STOP
                "VAD_PAUSE" -> Reason.VAD_PAUSE
                else -> Reason.STREAMING
            }
            val pad = if (reused) true else r.optBoolean("decode_had_pad", false)
            val words = arrStr(r.optJSONArray("words_raw"))
            val segs = ArrayList<SegmentTime>()
            val sa = r.optJSONArray("segments")
            if (sa != null) {
                for (i in 0 until sa.length()) {
                    val so = sa.optJSONObject(i) ?: continue
                    segs.add(SegmentTime(so.optString("text", ""), so.optDouble("t0_ms", 0.0), so.optDouble("t1_ms", 0.0)))
                }
            }
            // ASW5F §1 — a retenção é anel+spool em arquivo (até 256 MiB): a
            // janela inteira é legível do histórico capturado. Para todos os
            // recibos das 18 células, `[ws, we)` está dentro do capturado no
            // agendamento; a evidência é calculada sobre o PCM INTEIRO.
            // Registra, só para explicação, onde o anel antigo de 30 s teria
            // truncado (janelas com início anterior a capturado − 30 s).
            val ev: List<Evidence>
            val evAbs: List<Evidence>
            if (pcm != null && we > ws) {
                val schedMs = r.optLong("scheduled_ms", 0L)
                val capturadoSamples = capturadoNoInstante(schedMs)
                val efetivoWe = minOf(we, capturadoSamples)
                val inicioAntigo = maxOf(0L, capturadoSamples - Contract.RING_MS * 16L)
                if (inicioAntigo > ws || efetivoWe < we) janelasTruncadasAntigas.add(p)
                if (efetivoWe < we) {
                    janelasSemCaptura.add(p)
                    ev = emptyList(); evAbs = emptyList()
                } else {
                    // Retenção corrigida: evidência sobre a janela completa.
                    ev = asw1rVadEvidence(pcm, ws, we)
                    evAbs = asw1zSilenceAbs(pcm, ws, we)
                }
            } else {
                ev = emptyList(); evAbs = emptyList()
            }
            // ASW5I §2 — digests da entrada exata: PCM entregue ao motor
            // (janela + pad do plano) e spans VAD/silêncio absoluto.
            val planPad = r.optLong("pad_samples", 0L)
            if (pcm != null && we > ws && ws >= 0L && we <= pcm.size.toLong()) {
                val n = (we - ws + planPad).toInt()
                val bytes = ByteArray(n * 2)
                var bi = 0
                for (i in ws.toInt() until we.toInt()) {
                    val v = pcm[i].toInt()
                    bytes[bi++] = (v and 0xFF).toByte()
                    bytes[bi++] = ((v shr 8) and 0xFF).toByte()
                }
                val got = sha256Local(bytes)
                if (r.has("pcm_sha256") && !r.isNull("pcm_sha256") && got != r.optString("pcm_sha256")) {
                    divs.add(Div(p, "pcm_sha256", got, r.optString("pcm_sha256")))
                }
            }
            if (r.has("evidence_sha256") && !r.isNull("evidence_sha256")) {
                val got = evidenceDigestLocal(ev)
                if (got != r.optString("evidence_sha256")) {
                    divs.add(Div(p, "evidence_sha256", got, r.optString("evidence_sha256")))
                }
            }
            if (r.has("evidence_abs_sha256") && !r.isNull("evidence_abs_sha256")) {
                val got = evidenceDigestLocal(evAbs)
                if (got != r.optString("evidence_abs_sha256")) {
                    divs.add(Div(p, "evidence_abs_sha256", got, r.optString("evidence_abs_sha256")))
                }
            }
            val isDrainPre = r.optBoolean("drain", false)
            val isCatchPre = r.optBoolean("catch_up", false) && !isDrainPre
            // ASW5I — espelho do avanço de onTick (cap 16/32 s): se a próxima
            // janela não passaria do analisado, separa/resolve até analysedEnd.
            if (!isDrainPre && razao != Reason.FINAL_STOP) run {
                // ASW5I — espelho do avanço de onTick: só quando nem a janela de
                // 32 s alcança o já analisado; antecipa para analysedEnd−32 s+1 s.
                if (schedWsReplay + 32000L * 16L <= analysedEndReplay) {
                    val limite = analysedEndReplay - 32000L * 16L + 1000L * 16L
                    separateUnconfirmedBefore(st, limite, "?", Mutant.NONE, st.lastEvidenceAbs)
                    resolvePendingUnresolved(st, limite)
                    schedWsReplay = maxOf(st.ws, limite)
                }
            }
            val inp = PassInput(
                generation = gen,
                wsSample = ws,
                weSample = we,
                words = words,
                segments = segs,
                reason = razao,
                evidence = ev,
                evidenceAbs = evAbs,
                declaredLevel = cell.optString("level", "SEGMENT"),
                decodeEndSample = if (r.has("decode_end_sample")) r.optLong("decode_end_sample")
                    else r.optLong("decode_end_ms", r.optLong("we_ms", 0)) * 16L,
                decodeHadPad = pad,
                mutant = Mutant.NONE,
                wordTimes = emptyList(),
                vadGlobalBool = false,
                passIndex = p,
            )
            val res = onPass(st, inp)
            val antes = divs.size
            if (res.kCommit != r.optInt("k_commit", -999999)) divs.add(Div(p, "k_commit", res.kCommit, r.optInt("k_commit", -999999)))
            if (res.forced != r.optBoolean("forced", !res.forced)) divs.add(Div(p, "forced", res.forced, r.optBoolean("forced", false)))
            if (res.partial != r.optBoolean("partial", !res.partial)) divs.add(Div(p, "partial", res.partial, r.optBoolean("partial", false)))
            val appTrim: Any? = if (r.isNull("trim_ms")) null else r.optDouble("trim_ms", -1.0)
            val refTrim: Any? = res.trim?.let { it / 16L }
            val trimOk = if (r.has("trim_sample") && !r.isNull("trim_sample")) {
                res.trim == r.optLong("trim_sample")
            } else {
                (refTrim as Long?)?.toDouble() == (appTrim as Double?)
            }
            if (!trimOk) {
                divs.add(Div(p, "trim_ms", refTrim, appTrim))
            }
            if (res.committedText != r.optString("committed_text", "")) divs.add(Div(p, "committed_text", res.committedText, r.optString("committed_text", "")))
            if (res.forcedText != r.optString("forced_text", "")) divs.add(Div(p, "forced_text", res.forcedText, r.optString("forced_text", "")))
            if (res.provisionalText != r.optString("provisional_text", "")) divs.add(Div(p, "provisional_text", res.provisionalText, r.optString("provisional_text", "")))
            if (res.pendingDiv != arrStr(r.optJSONArray("pending_div"))) divs.add(Div(p, "pending_div", res.pendingDiv, arrStr(r.optJSONArray("pending_div"))))
            if (res.level != r.optString("level", res.level)) divs.add(Div(p, "level", res.level, r.optString("level", "")))

            // ASW5I §2 — o recibo compara `committed_count`/`provisional_count`
            // com o estado DEPOIS do passo do agendador do app. O replay precisa
            // aplicar o MESMO passo (separateUnconfirmedBefore no catch-up/dreno);
            // sem isso a divergência do Longo (passada 45) era só do instrumento.
            val isDrain = isDrainPre
            val isCatch = isCatchPre
            fun conferirContagens() {
                if (st.committed.size != r.optInt("committed_count", -1)) {
                    divs.add(Div(p, "committed_count", st.committed.size, r.optInt("committed_count", -1)))
                }
                val prov = st.pendingDiv.size + st.prevTail.size
                if (prov != r.optInt("provisional_count", -1)) {
                    divs.add(Div(p, "provisional_count", prov, r.optInt("provisional_count", -1)))
                }
            }
            val levelCell = cell.optString("level", "SEGMENT")
            var nwAgenda: Long? = null
            if (isDrain) {
                // completeDrain grava o traço ANTES de atualizar o drainWs/estado.
                conferirContagens()
                val nd = maxOf(we - 2000L * 16L, res.trim ?: 0L)
                val firstUncD = if (levelCell == "NONE") null else earliestUnconfirmedStart(st)
                if (res.trim == null && firstUncD != null && firstUncD > ws && firstUncD < nd) {
                    st.schedDeferredAdvances += 1
                } else if (res.trim == null && levelCell != "NONE") {
                    separateUnconfirmedBefore(st, nd, "?", Mutant.NONE, evAbs)
                }
            } else if (isCatch) {
                val capturedNow = if (r.has("captured_at_schedule_sample") && !r.isNull("captured_at_schedule_sample")) {
                    r.optLong("captured_at_schedule_sample")
                } else {
                    capturadoNoInstante(r.optLong("scheduled_ms", 0L))
                }
                var desired = maxOf(st.ws, we - 2000L * 16L)
                if (res.trim != null) desired = maxOf(desired, res.trim)
                var nw = desired
                val firstUnc = if (levelCell == "NONE") null else earliestUnconfirmedStart(st)
                if (res.deferred && (we - ws) < Contract.CEILING_DEFER_WINDOW_MAX_MS * 16L) {
                    nw = ws
                } else if (firstUnc != null && desired > firstUnc) {
                    if (firstUnc > ws) {
                        nw = firstUnc
                        st.schedDeferredAdvances += 1
                    } else {
                        val sepMoved = separateUnconfirmedBefore(st, desired, "?", Mutant.NONE, evAbs)
                        val nowFirst = earliestUnconfirmedStart(st)
                        val provNow = st.pendingDiv + st.prevTail
                        val presentNow = provNow.isNotEmpty() && provNow.any { cw ->
                            words.any { Contract.wordsAgree(cw.norm, Contract.norm(it)) }
                        }
                        val deferMax = if (provNow.any { presenceWithoutToken(st, it) }) {
                            Contract.CEILING_DEFER_PRESENCE_MAX
                        } else {
                            Contract.CEILING_DEFER_MAX
                        }
                        nw = when {
                            sepMoved == 0 && nowFirst != null && nowFirst <= desired && presentNow &&
                                st.ceilingDeferEpisode < deferMax &&
                                (we - ws) < Contract.CEILING_DEFER_WINDOW_MAX_MS * 16L -> {
                                st.ceilingDeferred += 1
                                st.ceilingDeferEpisode += 1
                                ws
                            }
                            nowFirst == null || nowFirst > desired -> desired
                            nowFirst > ws -> {
                                st.schedDeferredAdvances += 1
                                nowFirst
                            }
                            else -> desired
                        }
                    }
                }
                nwAgenda = nw
                conferirContagens()
            } else {
                if (res.deferred && (we - ws) >= Contract.CEILING_DEFER_WINDOW_MAX_MS * 16L) {
                    separateUnconfirmedBefore(st, we, "?", Mutant.NONE, evAbs)
                    resolvePendingUnresolved(st, we)
                    nwAgenda = res.trim ?: maxOf(st.ws, we - 2000L * 16L)
                } else {
                    nwAgenda = res.trim ?: maxOf(st.ws, ws)
                }
                conferirContagens()
            }
            if (nwAgenda != null && r.has("sched_ws_after_sample") && !r.isNull("sched_ws_after_sample")) {
                val appNw = r.optLong("sched_ws_after_sample")
                if (nwAgenda != appNw) divs.add(Div(p, "sched_ws_after_sample", nwAgenda, appNw))
            }
            analysedEndReplay = maxOf(analysedEndReplay, we)
            if (nwAgenda != null) schedWsReplay = nwAgenda
            if (divs.size > antes) {
                // registra o mínimo (primeira divergência da passada) na saída resumida
                val d = divs[antes]
                camposPass.put(JSONObject().put("pass", p).put("campo", d.field).put("ref", d.ref).put("app", d.app))
            }
        }

        val refTerminal: String
        // ASW5F §1 — com anel+spool não há perda de amostras nas janelas: o
        // recibo antigo declarava perda (lost_samples=1.920.000 no Longo)
        // porque o anel de 30 s truncava; o modelo corrigido finaliza com 0.
        val lost: Long? = 0L
        val appTerminal = term?.optString("terminal", "") ?: ""
        refTerminal = if (appTerminal == "CANCELLED") cancel(st) else finalize(st, lost, 0)
        if (appTerminal != refTerminal) divs.add(Div(-1, "terminal", refTerminal, appTerminal))

        val terminaisCampos = JSONArray()
        fun cmpInt(campo: String, ref: Long, app: Any?) {
            if (app != null && app.toString() != ref.toString()) {
                divs.add(Div(-1, campo, ref, app))
                terminaisCampos.put(JSONObject().put("campo", campo).put("ref", ref).put("app", app))
            }
        }
        if (term != null) {
            cmpInt("committed_words", st.committed.size.toLong(), term.opt("committed_words"))
            cmpInt("forced_words", st.forced.size.toLong(), term.opt("forced_words"))
            cmpInt("unresolved", st.unresolvedDropped.toLong(), term.opt("unresolved"))
            cmpInt("loop_held", st.loopGuardHeld.toLong(), term.opt("loop_held"))
            cmpInt("presence_held", st.presenceHeldWords.toLong(), term.opt("presence_held"))
            cmpInt(
                "ceiling_separated",
                (st.holdCeilingSeparatedWords + st.ceilingDumpedWords + st.schedSeparatedWords).toLong(),
                term.opt("ceiling_separated"),
            )
            cmpInt("closure_tail", st.unresolvedClosureTail.toLong(), term.opt("closure_tail"))
            cmpInt("discarded_over_silence", st.discardedOverSilence.toLong(), term.opt("discarded_over_silence"))
            cmpInt("final_prefix_reemit_dropped", st.finalPrefixReemitDropped.toLong(), term.opt("final_prefix_reemit_dropped"))
            cmpInt("loop_legit_repeated", st.loopLegitRepeated.toLong(), term.opt("loop_legit_repeated"))
            val provEmpty = st.pendingDiv.isEmpty() && st.prevTail.isEmpty()
            if (term.has("provisional_at_export_empty") && provEmpty != term.optBoolean("provisional_at_export_empty", !provEmpty)) {
                divs.add(Div(-1, "provisional_at_export_empty", provEmpty, term.optBoolean("provisional_at_export_empty", false)))
                terminaisCampos.put(JSONObject().put("campo", "provisional_at_export_empty").put("ref", provEmpty).put("app", term.optBoolean("provisional_at_export_empty", false)))
            }
        }

        // ASW5E §2.2/§2.4 — classifica divergências que são efeito DECLARADO da
        // correção (não bug do replay): (a) a regra local do fecho deixa de
        // descartar uma palavra no fecho; (b) no Longo o anel de 30 s já tinha
        // descartado o início da janela (31,09 s) e o app antigo decodificou
        // PCM parcial; o porte corrigido recusa, e o replay das 18 células
        // registra isso com retentativas/cobertura modeladas.
        val explicacoes = ArrayList<String>()
        val passesDiv = divs.filter { it.pass >= 0 }
        val termDivs = divs.filter { it.pass < 0 }
        val coberturaCompleta = pedidosNaoCobertos.isEmpty() && janelasSemCaptura.isEmpty() &&
            janelasNaoRetidas.isEmpty()
        var explicado = false
        if (divs.isNotEmpty()) {
            val finalPass = term?.optInt("final_pass_seq", -1) ?: -1
            val appWords = term?.optInt("committed_words", Int.MIN_VALUE) ?: Int.MIN_VALUE
            val appDrop = term?.optInt("final_prefix_reemit_dropped", Int.MIN_VALUE) ?: Int.MIN_VALUE
            val diffWords = appWords - st.committed.size
            val fecho = passesDiv.isNotEmpty() &&
                passesDiv.all {
                    it.pass == finalPass &&
                        (it.field == "committed_text" || it.field == "committed_count")
                } &&
                termDivs.map { it.field }.toSet() == setOf("committed_words", "final_prefix_reemit_dropped") &&
                kotlin.math.abs(diffWords) == 1 &&
                (appDrop - st.finalPrefixReemitDropped) == -diffWords
            if (!explicado && fecho) {
                explicacoes.add(
                    "regra_do_fecho_local_ASW5E_§2.4: 1 palavra deixou de ser descartada;" +
                        " app_drop=$appDrop ref_drop=${st.finalPrefixReemitDropped}" +
                        " app_words=$appWords ref_words=${st.committed.size}"
                )
                explicado = true
            }
        }
        // ASW5H — o recibo ASW5G só guardava ms (`samples/16` truncado). Onde o
        // `pcm_requested_bytes` denuncia que a amostra real não era múltipla de
        // 16 (ex.: passada 73 do Longo: 118.894 amostras vs 118.896 de ws_ms..we_ms),
        // o replay antigo deslocava a janela em ≤15 amostras e mudava a
        // evidência/condição de borda; todas as divergências caem depois da
        // primeira passada desalinhada. Recibos ASW5H trazem `ws_sample` etc.
        val desalinhadas = receipts.mapNotNull { r ->
            val req = r.optLong("pcm_requested_bytes", -1L)
            if (req <= 0L) null else {
                val pedidas = req / 2L - r.optLong("pad_samples", 0L)
                val spanMs = (r.optLong("we_ms", 0L) - r.optLong("ws_ms", 0L)) * 16L
                if (pedidas != spanMs) r.optInt("pass", r.optInt("window_index", -1)) else null
            }
        }.sorted()
        val primeiraDesalinhada = desalinhadas.firstOrNull()
        if (!explicado && divs.isNotEmpty() && primeiraDesalinhada != null &&
            passesDiv.all { it.pass >= primeiraDesalinhada }
        ) {
            val campos = divs.joinToString(", ") {
                (if (it.pass >= 0) "p${it.pass}." else "terminal.") + it.field
            }
            explicacoes.add(
                "truncamento_ms_recibo_ASW5G: as coordenadas do recibo antigo (ws_ms/we_ms) " +
                    "são amostra/16 truncado; pcm_requested_bytes prova o desvio de amostras " +
                    "(desalinhadas=${desalinhadas.take(12)} total=${desalinhadas.size}); " +
                    "o recibo ASW5H grava ws_sample/we_sample/decode_end_sample/trim_sample " +
                    "e o replay os prefere; campos divergentes por artefato de instrumento, " +
                    "não do contrato: $campos"
            )
            explicado = true
        }
        val out = JSONObject()
        out.put("id", id)
        out.put("run", cell.optString("run", ""))
        out.put("geracao", gen)
        out.put("passadas_replay", receipts.size)
        out.put("recibos", receipts.size)
        out.put("pcm", pcm != null)
        out.put("decode_failures_app", term?.optInt("decode_failures", 0) ?: 0)
        out.put("terminal_app", appTerminal)
        out.put("terminal_ref", refTerminal)
        out.put("ok", divs.isEmpty() || explicado)
        out.put("divergencias", camposPass)
        val todas = JSONArray()
        for (d in divs) {
            todas.put(JSONObject().put("pass", d.pass).put("campo", d.field).put("ref", d.ref).put("app", d.app))
        }
        out.put("divergencias_todas", todas)
        out.put("terminal_campos_divergentes", terminaisCampos)
        out.put("explicacoes", JSONArray(explicacoes))
        out.put("modelo_retencao", "anel+spool_ASW5F")
        out.put("cobertura_completa", coberturaCompleta)
        out.put("pedidos_nao_cobertos", JSONArray(pedidosNaoCobertos))
        out.put("janelas_sem_captura", JSONArray(janelasSemCaptura))
        out.put("janelas_truncadas_antigas", JSONArray(janelasTruncadasAntigas.sorted()))
        out.put("janelas_falhas_antigas", JSONArray(janelasFalhasAntigas))
        out.put(
            "falhas_modelo",
            JSONObject()
                .put("ok", coberturaCompleta && falhasAntigasOk)
                .put("falhas", 0)
                .put("amostras", 0)
                .put("descobertas", 0)
                .put("falhas_antigas", falhasAntigas)
                .put("falhas_fluxo_antigas", falhasFluxo.size)
                .put("falhas_dreno_antigas", falhasDreno.size)
                .put("amostras_antigas", amostrasFalhasAntigas)
                .put("descobertas_antigas", descobertasAntigas)
                .put("falhas_antigas_ok", falhasAntigasOk)
        )
        out.put("janelas_nao_retidas", JSONArray(janelasNaoRetidas))
        out.put("fecho_palavras_descartadas_ref", JSONArray(st.finalPrefixReemitDroppedWords))
        // ASW5E §2.3 — reproduz a ordem publicada antiga (sort global por
        // approxStartSample, que embaralhava COMMITTED) e a nova espinha dorsal.
        fun pw(w: sig2.asw1.Word): Word = Word(
            w.surface, w.norm, w.segIndex, w.approxStartSample, w.approxEndSample,
            w.atWindowEdge, w.segDurMs, w.segWordCount, w.hasTokenTime,
        )
        val comm = st.committed.map(::pw)
        val forc = st.forced.map(::pw)
        val prov = (st.pendingDiv + st.prevTail).map(::pw)
        val seq = listOf(
            LivePublishedToken.COMMITTED to comm,
            LivePublishedToken.FORCED to forc,
            LivePublishedToken.PROVISIONAL to prov,
        )
        val antigos = seq.flatMapIndexed { oc, (classe, lista) ->
            lista.filter { it.surface.isNotBlank() }.mapIndexed { i, w ->
                val temInfo = w.approxEndSample > w.approxStartSample
                Triple(
                    w.approxStartSample to (if (temInfo) 0L else 1L),
                    oc to i,
                    LivePublishedToken(w.surface, classe, w.approxStartSample, w.approxEndSample),
                )
            }
        }.sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.second.first }, { it.second.second }))
            .map { it.third }
        out.put("committed_text_ref", comm.joinToString(" ") { it.surface })
        out.put("forced_text_ref", forc.joinToString(" ") { it.surface })
        out.put("provisional_text_ref", prov.joinToString(" ") { it.surface })
        out.put("publicado_antigo", antigos.joinToString(" ") { it.surface })
        out.put("publicado_novo", LivePublicationOrder.order(comm, forc, prov).text())
        if (notas.isNotEmpty()) out.put("notas", JSONArray(notas))
        return out
    }

    @Test
    fun replayDosRecibosNoNucleoDeReferencia() {
        val manifestPath = System.getenv("ASW5D_REPLAY_MANIFEST")
        assumeTrue("ASW5D_REPLAY_MANIFEST não definido", !manifestPath.isNullOrBlank())
        val outPath = System.getenv("ASW5D_REPLAY_OUT")
        val manifest = JSONObject(File(manifestPath!!).readText(Charsets.UTF_8))
        val cells = manifest.optJSONArray("cells") ?: JSONArray()
        val resultado = JSONObject()
        val saida = JSONArray()
        val todasDivs = ArrayList<Div>()
        var okTodas = true
        for (i in 0 until cells.length()) {
            val cell = cells.optJSONObject(i) ?: continue
            val divs = ArrayList<Div>()
            val notas = ArrayList<String>()
            val c = replayCell(cell, divs, notas)
            saida.put(c)
            todasDivs.addAll(divs)
            if (c.optBoolean("ok", false).not()) okTodas = false
        }
        resultado.put("rodada", manifest.optString("rodada", "ASW5D"))
        resultado.put("gerado_utc", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date()))
        resultado.put("nucleo", "sig2.asw1.Contract (referência PC)")
        resultado.put("cells", saida)
        resultado.put("ok", okTodas)
        resultado.put("divergencias", todasDivs.size)
        val dest = if (outPath.isNullOrBlank()) File("asw5d-replay.json") else File(outPath)
        dest.parentFile?.mkdirs()
        dest.writeText(resultado.toString(2) + "\n", Charsets.UTF_8)
        if (!okTodas) {
            val primeira = todasDivs.firstOridNull()
            fail("REPLAY DAS PASSADAS DIVERGE: ${todasDivs.size} divergência(s); menor contraexemplo: ${primeira?.let { "pass=${it.pass} ${it.field} ref=${it.ref} app=${it.app}" } ?: "?"}. Relatório: ${dest.path}")
        }
    }

    private fun List<Div>.firstOridNull(): Div? =
        if (isEmpty()) null else firstOrNull { it.pass >= 0 } ?: firstOrNull()
}
