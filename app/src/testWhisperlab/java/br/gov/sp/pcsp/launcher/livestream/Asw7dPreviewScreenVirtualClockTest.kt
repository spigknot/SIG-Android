package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.LiveTranscriptRenderer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * ASW7D §3 — relógio VIRTUAL da tela do "Streaming emulado".
 *
 * Entradas (sem elas o teste é pulado no gate):
 *  - `ASW7D_P2B_C3`: c3-asw7b-p2b-long-previa.jsonl(.gz) — cadência real das
 *    passadas de prévia e dos decodes de bloco;
 *  - `ASW7D_BANK`: coleta ASW6B5 (banco C20-X0) — confirma o bloco de 19,32 s.
 *
 * Regra velha (mutante): a tela só muda quando um decode de bloco entrega
 * texto (passada sem mudança de texto / NoOp não atualiza). Regra nova: cada
 * passada de prévia publica a cauda provisória (inclusive k_commit=0) e a
 * mudança só de estilo conta; o relógio usa os instantes reais dos recibos.
 * A meta é o maior intervalo sem atualização ≤ 5 s durante fala contínua.
 */
class Asw7dPreviewScreenVirtualClockTest {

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

    @Test
    fun telaDoStreamingEmuladoEmAte5sNoRelogioVirtual() {
        val p2b = System.getenv("ASW7D_P2B_C3")?.trim().orEmpty().let(::File)
        val bank = System.getenv("ASW7D_BANK")?.trim().orEmpty().let(::File)
        assumeTrue("ASW7D_P2B_C3/ASW7D_BANK não informados", p2b.isFile && bank.isFile)

        val bankEvents = readEvents(bank)
        val geometric = bankEvents.filter {
            it.optString("event") == "live_stream_pass_receipt" &&
                it.optString("papel") == "bloco_c20x0" &&
                it.optString("caminho") == "arquivo"
        }.map { it.getLong("ws_sample") to it.getLong("we_sample") }.distinct()
        assertTrue(
            "o banco ASW6B5 contém o bloco de 19,32 s",
            geometric.any { (ws, we) -> (we - ws) == 19_320L * 16L },
        )

        val events = readEvents(p2b)
        val passTimes = events.filter { it.optString("event") == "live_stream_pass_receipt" }
            .map { it.getLong("mono") }.sorted()
        val blockTimes = events.filter { it.optString("event") == "live_preview_block" }
            .map { it.getLong("mono") }.sorted()
        assertTrue("há recibos da ASW7B P2b", passTimes.size > 100 && blockTimes.size == 36)
        assertTrue(
            "P2b tem o bloco de 19,32 s",
            events.any {
                it.optString("event") == "live_preview_block" &&
                    (it.getLong("bloco_we") - it.getLong("bloco_ws")) == 19_320L
            },
        )

        fun maxGap(times: List<Long>): Long {
            if (times.size < 2) return 0L
            var max = 0L
            for (i in 1 until times.size) max = maxOf(max, times[i] - times[i - 1])
            return max
        }

        // Regra nova: toda passada publica (inclusive k_commit=0) + decodes de bloco.
        val newUpdates = (passTimes + blockTimes).sorted()
        val newGap = maxGap(newUpdates)
        // Mutante: publicar só quando o bloco entrega texto (NoOp nas passadas).
        val oldUpdates = blockTimes.sorted()
        val oldGap = maxGap(oldUpdates)

        println(
            "ASW7D_TELA passadas=${passTimes.size} blocos=${blockTimes.size} " +
                "intervalo_novo_ms=$newGap intervalo_mutante_ms=$oldGap",
        )
        assertTrue("meta ≤ 5 s cumprida (novo=$newGap ms)", newGap <= 5_000L)
        assertTrue("mutante (só com applied) falha na meta (mutante=$oldGap ms)", oldGap > 5_000L)
        assertTrue(
            "a asserção da meta falharia com o mutante",
            runCatching { assertTrue(oldGap <= 5_000L) }.isFailure,
        )
    }

    @Test
    fun mudancaSoDeEstiloContaComoAtualizacao() {
        val a = LiveTranscriptRenderer.LiveRenderedTranscript("um dois tres", 7, 8, 13)
        val b = LiveTranscriptRenderer.LiveRenderedTranscript("um dois tres", 7, 8, 13)
        val c = LiveTranscriptRenderer.LiveRenderedTranscript("um dois tres", 7, 8, 12)
        assertFalse(LiveTranscriptRenderer.styleChangeOnly(a, b))
        assertTrue("mesmo texto, fronteira provisória diferente", LiveTranscriptRenderer.styleChangeOnly(a, c))
        assertFalse(LiveTranscriptRenderer.styleChangeOnly(null, a))
        // O patch puro continua NoOp quando texto/fronteira committed são iguais;
        // a regra de estilo é aplicada pelo chamador só no modo streaming emulado.
        val patch = LiveTranscriptRenderer.computePatch("um dois tres", 7, c, false)
        assertTrue(patch is LiveTranscriptRenderer.LiveEditPatch.NoOp)
        assertEquals("um dois tres", a.fullText)
    }

    @Test
    fun activityPublicaPorPassadaESoEstiloSemTocarNoModoAntigo() {
        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        // INT-5 §5 — a página antiga do Whisper mudou para o source set do lab.
        val labRoot = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val src = File(labRoot, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        val orch = File(root, "java/br/gov/sp/pcsp/launcher/livestream/PreviewBlockOrchestrator.kt").readText()
        // A publicação da prévia saiu do bloco `outcome.applied` e é chamada pelo
        // seam de orquestração em toda passada (inclusive k_commit=0); a Activity
        // mantém só a publicação/UI no hook.
        val ctl = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLiveController.kt").readText()
        assertTrue(ctl.contains("override fun onPublishBlocksText()"))
        assertTrue(src.contains("private fun applyPreviewBlocksDisplay("))
        assertTrue(orch.contains("hooks.onPublishBlocksText()"))
        assertTrue(src.contains("styleOnlyChange = LiveTranscriptRenderer.styleChangeOnly(liveLastPreviewStyle, next)"))
        val applyBlock = src.substringAfter("private fun applyLivePatch(")
        assertTrue(applyBlock.contains("if (!styleOnlyChange) return false"))
    }
}
