package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewModeDisplay
import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * ASW7E4 §2.3.4 — relógio virtual da prévia com a trava de fala.
 *
 * Usa a agenda gerada com o MESMO agendador do app (sonda Silero no bloco
 * aberto, custos do aparelho da ASW7E2/ASW7E3) e a composição/medida REAIS
 * (`PreviewModeDisplay`, `PreviewBlockAgenda`). Exige:
 * - tela com fala ≤ 5 s;
 * - NPU da prévia da LONG-300S ≤ 117,3 s;
 * - texto final e geometrias idênticos aos da ASW7E3;
 * - nenhuma janela de prévia sobre áudio de bloco fechado.
 */
class Asw7e4TelaVirtualTest {

    private val agendaPath = File(
        "D:/Projetos/SIG/docs/especialista/whisper/testes/evidencias/" +
            "asw7e4-previa-fala-confirmada-20261223/analise/agenda-previa-asw7e4.json",
    )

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
    fun agendaAsW7e4TemTelaComFalaEmAte5sECustoDentroDoTeto() {
        assumeTrue("agenda-previa-asw7e4.json ausente", agendaPath.isFile)
        val root = JSONObject(agendaPath.readText(Charsets.UTF_8))
        val corpora = root.getJSONObject("corpora")
        var longCost = -1.0
        for (name in listOf("LONG-300S", "MICROFONE")) {
            val corpus = corpora.getJSONObject(name)
            val blocksJson = corpus.getJSONArray("blocks")
            val blocks = ArrayList<BlockInfo>()
            for (i in 0 until blocksJson.length()) blocks.add(blockInfo(blocksJson.getJSONObject(i)))
            val total = corpus.getLong("samples")
            val finalText = corpus.getString("final_text").trim()
            assertTrue("$name: texto final igual ao da ASW7E3", corpus.getBoolean("asw7e3_final_text_equal"))
            assertEquals(
                "$name: sha do texto final da ASW7E3",
                corpus.getString("asw7e3_final_text_sha256"),
                corpus.getString("final_text_sha256"),
            )

            // 1) janela no bloco aberto, ≤ 20 s, sem áudio de bloco já fechado.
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
            val cost = corpus.getDouble("preview_cost_s")
            if (name == "LONG-300S") longCost = cost
            assertTrue("$name: NPU da prévia ≤ 117,3 s (medido $cost)", cost <= 117.3)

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
            assertEquals("$name: texto final da composição = ASW7E3", finalText, lastComposed)
            assertTrue(
                "$name: tela com fala ≤ 5 s (medido ${agenda.maxScreenSpeechGapMs} ms)",
                agenda.maxScreenSpeechGapMs <= 5_000L,
            )
            // Nenhuma confirmação veio de bloco sem fala.
            val confirms = corpus.getJSONArray("confirmations")
            val noSpeechStarts = blocks.filter { it.gate != "Speech" }.map { it.ws }.toSet()
            for (k in 0 until confirms.length()) {
                val cs = confirms.getJSONObject(k)
                val bloco = cs.optLong("bloco_ws", cs.optLong("open_start"))
                assertFalse("$name: confirmação em bloco sem fala ($bloco)", bloco in noSpeechStarts)
            }
            println(
                "ASW7E4_TELA $name fala_ms=${agenda.maxScreenSpeechGapMs} relogio_ms=${agenda.maxScreenGapMs} " +
                    "mudancas=${agenda.screenUpdateCount} encolheu=${agenda.screenShrinkCount} " +
                    "encolhida_ms=${agenda.screenShrinkTotalMs} passadas=${passesJson.length()} " +
                    "npu_estimada_s=$cost",
            )
            // 3) export real pela trilha final = texto final; prévia não entra.
            val track = PreviewBlockFinalTrack()
            for (b in blocks) {
                val w = PreviewBlockWindow(b.i, b.ws, b.we, b.close, hasSpeech = b.gate == "Speech")
                val rec = track.addClosed(w)
                if (b.gate == "Speech") {
                    track.beginDecode(rec.index)
                    track.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, b.text))
                }
            }
            assertEquals("$name: export da trilha final = ASW7E3", finalText, track.exportText(total))
            assertFalse("$name: prévia não é exportada", track.exportText(total).contains("[PARCIAL"))
        }
        assertTrue("LONG-300S: NPU da prévia ≤ 117,3 s (medido $longCost)", longCost <= 117.3)
    }
}
