package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewModeDisplay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * ASW7E3 §2.3.1/§2.3.3 — a tela medida pelo TEXTO que muda, não por oportunidade
 * de publicação.
 *
 * 1. Vermelho (c3 da S LONG-300S da ASW7E2): a composição antiga por contagem
 *    de palavras deixa a tela parada mais de 15 s; o critério antigo (contar
 *    toda passada como atualização) dá intervalo ≤ 5 s — é o falso verde que
 *    deixou a ASW7E2 passar.
 * 2. Verde (agenda da ASW7E3 gerada com custos medidos no aparelho e janelas
 *    decodificadas pelo proxy): os textos passam pela composição REAL
 *    ([PreviewModeDisplay.compose]) e pela medida REAL ([PreviewBlockAgenda]);
 *    a tela com fala fica ≤ 5 s, nenhuma janela inclui áudio de bloco
 *    fechado, o texto final é o da ASW7E e a prévia nunca entra no export.
 */
class Asw7e3TelaVirtualTest {

    private fun readEvents(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val stream = if (file.name.endsWith(".gz")) {
            GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8)
        } else {
            file.bufferedReader(Charsets.UTF_8)
        }
        stream.useLines { lines ->
            for (line in lines) {
                val i = line.indexOf('{')
                if (i < 0) continue
                runCatching { out.add(JSONObject(line.substring(i))) }
            }
        }
        return out
    }

    private val marker = Regex("\\[PARCIAL [^\\]]*\\]")

    /** ASW7A §2.2 — composição ANTIGA, por contagem de palavras (mutante). */
    private fun legacyCompose(finalText: String, previewText: String): String {
        val f = finalText.trim().replace(Regex("\\s+"), " ")
        val p = previewText.trim().replace(Regex("\\s+"), " ")
        val spoken = marker.replace(f, " ").trim().replace(Regex("\\s+"), " ")
        val spokenCount = if (spoken.isEmpty()) 0 else spoken.split(' ').size
        val previewWords = if (p.isEmpty()) emptyList() else p.split(' ')
        val tail = if (previewWords.isEmpty()) emptyList() else
            previewWords.drop(spokenCount.coerceAtMost(previewWords.size))
        val provisional = tail.joinToString(" ")
        return when {
            f.isEmpty() -> provisional
            provisional.isEmpty() -> f
            else -> "$f $provisional"
        }
    }

    @Test
    fun redC3DaLong300SReproduzTelaParadaEMostraOFalsoVerdeDaOportunidade() {
        val c3 = System.getenv("ASW7E3_C3_LONG")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
            ?: File("D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/" +
                "asw7e2-sessao-de-blocos-20261222/parte-b/c3/c3-asw7e2-s-long.jsonl.gz")
        val fulltext = System.getenv("ASW7E3_FULLTEXT_LONG")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
            ?: File("D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/" +
                "asw7e2-sessao-de-blocos-20261222/parte-b/fulltext/asw7e2-s-long.txt")
        assumeTrue("c3/fulltext da ASW7E2 ausentes", c3.isFile && fulltext.isFile)
        val events = readEvents(c3)
        val job = events.first { it.optString("event") == "live_job_start" }
        val t0 = job.getLong("mono")
        val terminal = events.first { it.optString("event") == "live_preview_blocks_terminal" }
        val details = terminal.getJSONArray("blocos_detalhe")
        val finalText = fulltext.readText(Charsets.UTF_8).trim()
        val blockTexts = ArrayList<String>()
        var pos = 0
        for (i in 0 until details.length()) {
            val chars = details.getJSONObject(i).getInt("text_chars")
            blockTexts.add(finalText.substring(pos, pos + chars))
            pos += chars + 1
        }
        assertEquals("partição do texto final por bloco", finalText.length + 1, pos)

        val blockEvents = events.filter { it.optString("event") == "live_preview_block" }
            .sortedBy { it.getLong("mono") }
        val passEvents = events.filter { it.optString("event") == "live_stream_pass_receipt" }
            .sortedBy { it.getLong("mono") }
        assertEquals("25 blocos", blockTexts.size, blockEvents.size)

        data class Ev(val t: Long, val kind: Int, val idx: Int)
        val flat = ArrayList<Ev>()
        blockEvents.forEachIndexed { i, e -> flat.add(Ev(e.getLong("mono") - t0, 1, i)) }
        passEvents.forEach { e -> flat.add(Ev(e.getLong("mono") - t0, 0, 0)) }
        val sorted = flat.sortedWith(compareBy<Ev> { it.t }.thenBy { it.kind })

        var final = ""
        var previous: String? = null
        var lastChange = 0L
        var maxTextGap = 0L
        var blockIdx = 0
        for (ev in sorted) {
            if (ev.kind == 1) {
                final = if (final.isEmpty()) blockTexts[blockIdx] else "$final ${blockTexts[blockIdx]}"
                blockIdx++
                continue
            }
            val e = passEvents.first { it.getLong("mono") - t0 == ev.t }
            val preview = listOf(
                e.optString("committed_text"),
                e.optString("forced_text"),
                e.optString("provisional_text"),
            ).joinToString(" ").trim()
            val full = legacyCompose(final, preview)
            if (full != previous) {
                if (previous != null) maxTextGap = maxOf(maxTextGap, ev.t - lastChange)
                previous = full
                lastChange = ev.t
            }
        }
        // O critério antigo: toda passada/entrega de bloco era uma publicação.
        val opportunities = (passEvents.map { it.getLong("mono") - t0 } +
            blockEvents.map { it.getLong("mono") - t0 }).sorted()
        var opportunityGap = 0L
        for (i in 1 until opportunities.size) {
            opportunityGap = maxOf(opportunityGap, opportunities[i] - opportunities[i - 1])
        }
        println(
            "ASW7E3_TELA_RED texto_parado_ms=$maxTextGap oportunidade_ms=$opportunityGap " +
                "passadas=${passEvents.size} blocos=${blockEvents.size}",
        )
        assertTrue("a composição antiga para a tela por >15 s (medido $maxTextGap ms)", maxTextGap > 15_000L)
        assertTrue(
            "o critério antigo (oportunidades) dava falso verde (medido $opportunityGap ms)",
            opportunityGap <= 5_000L,
        )
        assertTrue(
            "a meta falharia com a composição antiga",
            runCatching { assertTrue(maxTextGap <= 5_000L) }.isFailure,
        )
    }

    private data class BlockInfo(
        val i: Int,
        val ws: Long,
        val we: Long,
        val close: PreviewBlockClose,
        val closeMs: Double,
        val gate: String,
        val text: String,
    )

    private fun blockInfo(o: JSONObject): BlockInfo = BlockInfo(
        i = o.getInt("i"),
        ws = o.getLong("ws"),
        we = o.getLong("we"),
        close = PreviewBlockClose.valueOf(o.getString("close")),
        closeMs = o.getDouble("close_ms"),
        gate = o.getString("gate"),
        text = o.optString("text", ""),
    )

    @Test
    fun agendaRealDaAsw7e3TemTelaComFalaEmAte5sESemPreviaNoFinal() {
        val path = System.getenv("ASW7E3_AGENDA_JSON")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
            ?: File("D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/" +
                "asw7e3-previa-bloco-aberto-20261222/analise/agenda-previa.json")
        assumeTrue("agenda-previa.json da ASW7E3 ausente", path.isFile)
        val root = JSONObject(path.readText(Charsets.UTF_8))
        val corpora = root.getJSONObject("corpora")
        for (name in listOf("LONG-300S", "MICROFONE")) {
            val corpus = corpora.getJSONObject(name)
            val blocksJson = corpus.getJSONArray("blocks")
            val blocks = ArrayList<BlockInfo>()
            for (i in 0 until blocksJson.length()) blocks.add(blockInfo(blocksJson.getJSONObject(i)))
            val total = corpus.getLong("samples")
            val finalText = corpus.getString("final_text").trim()
            assertTrue("$name: texto final igual ao da ASW7E", corpus.getBoolean("asw7e_final_text_equal"))
            assertEquals(
                "$name: sha do texto final da ASW7E",
                corpus.getString("asw7e_final_text_sha256"),
                corpus.getString("final_text_sha256"),
            )

            // 1) nenhuma janela inclui áudio de bloco já fechado e o teto de 20 s vale.
            val passesJson = corpus.getJSONArray("passes")
            for (i in 0 until passesJson.length()) {
                val p = passesJson.getJSONObject(i)
                val at = p.getDouble("schedule_ms")
                val lastClosed = blocks.filter { it.closeMs <= at + 1e-6 }.maxByOrNull { it.i }
                val openStart = lastClosed?.we ?: 0L
                val ws = p.getLong("ws")
                val we = p.getLong("we")
                assertEquals("$name pass ${p.getInt("pass")}: início do bloco aberto", openStart, p.getLong("block_start"))
                assertTrue("$name pass ${p.getInt("pass")}: não recua para bloco fechado", ws >= openStart)
                assertTrue("$name pass ${p.getInt("pass")}: janela ≤ 20 s", we - ws <= 20_000L * 16L)
                assertTrue("$name pass ${p.getInt("pass")}: fim no áudio capturado", we <= total)
            }
            assertTrue(
                "$name: NPU estimada da prévia ≤ 155,6 s (medido ${corpus.getDouble("preview_cost_s")} s)",
                corpus.getDouble("preview_cost_s") <= 155.6,
            )

            // 2) composição REAL + medida REAL sobre os eventos da agenda.
            var nowMs = 0L
            var speechMs = 0L
            val agenda = PreviewBlockAgenda(nowMs = { nowMs }, speechMs = { speechMs })
            agenda.noteScreenStart()
            val resolved = HashSet<Int>()
            val hypotheses = HashMap<Long, String>()
            val events = corpus.getJSONArray("screen_events")
            var lastComposed = ""
            for (i in 0 until events.length()) {
                val e = events.getJSONObject(i)
                nowMs = Math.round(e.getDouble("t_ms"))
                speechMs = e.getLong("speech_ms")
                when (e.getString("kind")) {
                    "block_resolved" -> resolved.add(e.getInt("block"))
                    "pass" -> {
                        if (e.getBoolean("accepted")) {
                            hypotheses[e.getLong("block_start")] = e.getString("text")
                        } else {
                            // passada ruim: mantém a hipótese anterior; registra motivo
                            assertTrue(
                                "$name pass ${e.getInt("pass")}: motivo da passada ruim",
                                e.getString("reason").isNotBlank(),
                            )
                        }
                    }
                    else -> error("evento de tela desconhecido: ${e.getString("kind")}")
                }
                val lastClosed = blocks.filter { it.closeMs <= nowMs + 1e-6 }.maxByOrNull { it.i }
                val openStart = lastClosed?.we ?: 0L
                val records = blocks.filter { it.closeMs <= nowMs + 1e-6 }.map { b ->
                    val isResolved = b.i in resolved
                    val state = when {
                        !isResolved -> PreviewBlockState.PENDING
                        b.gate == "Speech" -> PreviewBlockState.SUCCESS
                        else -> PreviewBlockState.NO_SPEECH
                    }
                    PreviewBlockRecord(
                        index = b.i,
                        wsSample = b.ws,
                        weSample = b.we,
                        close = b.close,
                        state = state,
                        text = if (isResolved) b.text else "",
                        done = isResolved,
                        decodedUntilSample = if (isResolved) b.we else b.ws,
                    )
                }
                val composed = PreviewModeDisplay.compose(
                    blocks = records,
                    hypotheses = hypotheses.toMap(),
                    openBlockStart = openStart,
                )
                agenda.noteScreenUpdate(composed.fullText)
                lastComposed = composed.fullText
            }
            assertEquals(
                "$name: texto final da composição real = texto final da ASW7E",
                finalText, lastComposed,
            )
            assertEquals("$name: sem provisório no fim", "", PreviewModeDisplay.compose(
                blocks = blocks.map { b ->
                    PreviewBlockRecord(
                        b.i, b.ws, b.we, b.close,
                        state = if (b.gate == "Speech") PreviewBlockState.SUCCESS else PreviewBlockState.NO_SPEECH,
                        text = b.text, done = true, decodedUntilSample = b.we,
                    )
                },
                hypotheses = emptyMap(),
            ).provisionalText)
            println(
                "ASW7E3_TELA $name fala_ms=${agenda.maxScreenSpeechGapMs} relogio_ms=${agenda.maxScreenGapMs} " +
                    "mudancas=${agenda.screenUpdateCount} encolheu=${agenda.screenShrinkCount} " +
                    "encolhida_ms=${agenda.screenShrinkTotalMs} passadas=${passesJson.length()} " +
                    "npu_estimada_s=${corpus.getDouble("preview_cost_s")}",
            )
            assertTrue(
                "$name: tela com fala em ≤ 5 s (medido ${agenda.maxScreenSpeechGapMs} ms)",
                agenda.maxScreenSpeechGapMs <= 5_000L,
            )

            // 3) export real (trilha final) contém SÓ blocos: a prévia não entra.
            val track = PreviewBlockFinalTrack()
            for (b in blocks) {
                val w = PreviewBlockWindow(
                    b.i, b.ws, b.we, b.close, hasSpeech = b.gate == "Speech",
                )
                val rec = track.addClosed(w)
                if (b.gate == "Speech") {
                    track.beginDecode(rec.index)
                    track.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, b.text))
                }
            }
            assertEquals("$name: export da trilha final = ASW7E", finalText, track.exportText(total))
            assertFalse("$name: prévia não é exportada", track.exportText(total).contains("[PARCIAL"))
        }
    }
}
