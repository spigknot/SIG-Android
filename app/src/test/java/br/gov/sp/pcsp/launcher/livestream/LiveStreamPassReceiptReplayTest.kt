package br.gov.sp.pcsp.launcher.livestream

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import sig2.asw1.Mutant
import sig2.asw1.PassInput
import sig2.asw1.Reason
import sig2.asw1.SegmentTime
import sig2.asw1.StreamState
import sig2.asw1.asw1rVadEvidence
import sig2.asw1.asw1zSilenceAbs
import sig2.asw1.cancel
import sig2.asw1.finalize
import sig2.asw1.onPass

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
        if (receipts.isEmpty()) {
            divs.add(Div(-1, "RECIBOS_POR_PASSADA", ">0", 0))
            return JSONObject().put("id", id).put("ok", false).put("geracao", gen)
                .put("divergencias", JSONArray().put("RECIBOS_POR_PASSADA"))
        }

        val pcm = loadPcm(cell.optString("pcm", "").takeIf { it.isNotBlank() }?.let { File(it) })
        if (pcm == null) notas.add("PCM ausente: evidência VAD/silêncio recomputada vazia")
        val st = StreamState(generation = gen)
        val camposPass = JSONArray()

        for (r in receipts) {
            val p = r.optInt("pass", r.optInt("window_index", -1))
            val ws = r.optLong("ws_ms", 0) * 16L
            val we = r.optLong("we_ms", 0) * 16L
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
            val ev = if (pcm != null && we > ws) asw1rVadEvidence(pcm, ws, we) else emptyList()
            val evAbs = if (pcm != null && we > ws) asw1zSilenceAbs(pcm, ws, we) else emptyList()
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
                decodeEndSample = r.optLong("decode_end_ms", r.optLong("we_ms", 0)) * 16L,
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
            if ((refTrim as Long?)?.toDouble() != (appTrim as Double?)) {
                divs.add(Div(p, "trim_ms", refTrim, appTrim))
            }
            if (res.committedText != r.optString("committed_text", "")) divs.add(Div(p, "committed_text", res.committedText, r.optString("committed_text", "")))
            if (res.forcedText != r.optString("forced_text", "")) divs.add(Div(p, "forced_text", res.forcedText, r.optString("forced_text", "")))
            if (res.provisionalText != r.optString("provisional_text", "")) divs.add(Div(p, "provisional_text", res.provisionalText, r.optString("provisional_text", "")))
            if (res.pendingDiv != arrStr(r.optJSONArray("pending_div"))) divs.add(Div(p, "pending_div", res.pendingDiv, arrStr(r.optJSONArray("pending_div"))))
            if (res.level != r.optString("level", res.level)) divs.add(Div(p, "level", res.level, r.optString("level", "")))
            if (st.committed.size != r.optInt("committed_count", -1)) divs.add(Div(p, "committed_count", st.committed.size, r.optInt("committed_count", -1)))
            val prov = st.pendingDiv.size + st.prevTail.size
            if (prov != r.optInt("provisional_count", -1)) divs.add(Div(p, "provisional_count", prov, r.optInt("provisional_count", -1)))
            if (divs.size > antes) {
                // registra o mínimo (primeira divergência da passada) na saída resumida
                val d = divs[antes]
                camposPass.put(JSONObject().put("pass", p).put("campo", d.field).put("ref", d.ref).put("app", d.app))
            }
        }

        val refTerminal: String
        val lost: Long? = if (term != null && term.has("lost_samples")) term.optLong("lost_samples", 0L) else null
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
        out.put("ok", divs.isEmpty())
        out.put("divergencias", camposPass)
        out.put("terminal_campos_divergentes", terminaisCampos)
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
