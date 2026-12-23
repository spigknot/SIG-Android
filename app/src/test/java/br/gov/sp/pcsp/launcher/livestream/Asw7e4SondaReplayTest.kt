package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream

/**
 * ASW7E4 §2.3 — replay da SONDA do bloco aberto com o MESMO agendador do app
 * (`PreviewBlockSession`) sobre os WAVs reais das 9 sessões da ASW7E3.
 *
 * Duas fases, guiadas por variáveis de ambiente (fora da suíte padrão):
 * `ASW7E4_REPLAY_MODE=log` grava as janelas que o app pediria; depois um
 * script externo roda o Silero (`vadseg.exe`) nessas janelas; então
 * `ASW7E4_REPLAY_MODE=evaluate` relê os resultados e grava as confirmações.
 *
 * `ASW7E4_REPLAY_EVID` = `.../asw7e3-previa-bloco-aberto-20261222/parte-b`
 * `ASW7E4_REPLAY_WAVS` = pasta dos WAVs do aparelho (só em E:)
 * `ASW7E4_REPLAY_OUT`  = JSON de saída
 * `ASW7E4_REPLAY_IN`   = JSON de resultados do Silero (fase evaluate)
 */
class Asw7e4SondaReplayTest {

    private val sessoes = listOf(
        "s-n1a", "s-long", "m1-silencio", "m2-texto", "c-fsilencio",
        "c-fbaixa46", "c-n1b", "m3-pausas", "m4-baixa",
    )

    private fun readEvents(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8).use { r ->
            r.lineSequence().forEach { line ->
                val i = line.indexOf('{')
                if (i >= 0) out.add(JSONObject(line.substring(i)))
            }
        }
        return out
    }

    private data class BlockInfo(val i: Int, val ws: Long, val we: Long, val state: String)

    private fun blocksOf(events: List<JSONObject>): List<BlockInfo> {
        val term = events.first { it.optString("event") == "live_preview_blocks_terminal" }
        val arr = term.getJSONArray("blocos_detalhe")
        val out = ArrayList<BlockInfo>()
        for (k in 0 until arr.length()) {
            val o = arr.getJSONObject(k)
            out.add(BlockInfo(o.getInt("i"), o.getLong("ws"), o.getLong("we"), o.getString("state")))
        }
        return out
    }

    private fun readWavPcm(file: File): ByteArray {
        val bytes = file.readBytes()
        require(bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "WAV inválido: ${file.name}" }
        var p = 12
        while (p + 8 <= bytes.size) {
            val id = String(bytes, p, 4, Charsets.US_ASCII)
            val size = (bytes[p + 4].toInt() and 0xFF) or
                ((bytes[p + 5].toInt() and 0xFF) shl 8) or
                ((bytes[p + 6].toInt() and 0xFF) shl 16) or
                ((bytes[p + 7].toInt() and 0xFF) shl 24)
            if (id == "data") {
                val from = p + 8
                return bytes.copyOfRange(from, minOf(from + size, bytes.size))
            }
            p += 8 + size + (size and 1)
        }
        error("WAV sem chunk data: ${file.name}")
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(1)
        }
        return condition()
    }

    private class ReplayGate(
        private val blocks: Map<Pair<Long, Long>, PreviewBlockGateOutcome>,
        private val mode: String,
        private val outcomes: Map<String, JSONObject>?,
        private val sessionName: String,
    ) : PreviewBlockSpeechGate {
        val probeWindows: MutableList<Pair<Long, Long>> = java.util.concurrent.CopyOnWriteArrayList()
        val probeResults: MutableList<JSONObject> = java.util.concurrent.CopyOnWriteArrayList()
        val missing: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val blockCalls: MutableList<Pair<Long, Long>> = java.util.concurrent.CopyOnWriteArrayList()

        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            val block = blocks[wsSample to weSample]
            if (block != null) {
                blockCalls.add(wsSample to weSample)
                return PreviewBlockGateEvaluation(block, 0.01)
            }
            probeWindows.add(wsSample to weSample)
            if (mode == "log") {
                return PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 0.01)
            }
            val key = "$sessionName|$wsSample|$weSample"
            val rec = outcomes?.get(key)
            if (rec == null) {
                missing.add(key)
                return PreviewBlockGateEvaluation(
                    PreviewBlockGateOutcome.Failure("resultado Silero ausente para $key"),
                    0.0,
                )
            }
            val outcome = when (rec.optString("outcome")) {
                "Speech" -> PreviewBlockGateOutcome.Speech
                "NoSpeech" -> PreviewBlockGateOutcome.NoSpeech
                else -> PreviewBlockGateOutcome.Failure(rec.optString("reason", "erro Silero"))
            }
            val result = JSONObject()
                .put("ws", wsSample).put("we", weSample)
                .put("outcome", rec.optString("outcome"))
                .put("ms", rec.optDouble("ms", -1.0))
            probeResults.add(result)
            return PreviewBlockGateEvaluation(outcome, rec.optDouble("ms", 0.0) / 1000.0)
        }
    }

    @Test(timeout = 900_000)
    fun replayComAgendadorDoApp() {
        val mode = System.getenv("ASW7E4_REPLAY_MODE")?.trim().orEmpty()
        val evidDir = System.getenv("ASW7E4_REPLAY_EVID")?.trim().orEmpty()
        val wavDir = System.getenv("ASW7E4_REPLAY_WAVS")?.trim().orEmpty()
        val outPath = System.getenv("ASW7E4_REPLAY_OUT")?.trim().orEmpty()
        assumeTrue(
            "ASW7E4_REPLAY_MODE/EVID/WAVS/OUT ausentes",
            mode in setOf("log", "evaluate") && evidDir.isNotEmpty() && wavDir.isNotEmpty() && outPath.isNotEmpty(),
        )
        val evid = File(evidDir)
        val wavs = File(wavDir)
        val wavMap = JSONObject(File(evid, "wav-map.json").readText(Charsets.UTF_8))
        val outcomes: Map<String, JSONObject>? = if (mode == "evaluate") {
            val input = File(System.getenv("ASW7E4_REPLAY_IN")?.trim().orEmpty())
            val root = JSONObject(input.readText(Charsets.UTF_8))
            val map = HashMap<String, JSONObject>()
            root.keys().forEach { k -> map[k] = root.getJSONObject(k) }
            map
        } else null
        val sessionsOut = JSONObject()
        val missingAll = ArrayList<String>()
        for (name in sessoes) {
            val c3 = File(evid, "c3/c3-asw7e3-$name.jsonl.gz")
            val events = readEvents(c3)
            val blocks = blocksOf(events)
            val blockOutcomes = HashMap<Pair<Long, Long>, PreviewBlockGateOutcome>()
            for (b in blocks) {
                blockOutcomes[b.ws to b.we] =
                    if (b.state == "NO_SPEECH") PreviewBlockGateOutcome.NoSpeech
                    else PreviewBlockGateOutcome.Speech
            }
            val wavName = wavMap.getJSONArray("asw7e3-$name").getString(0)
            val pcm = readWavPcm(File(wavs, wavName))
            val gate = ReplayGate(blockOutcomes, mode, outcomes, name)
            val cache = Files.createTempDirectory("asw7e4-replay-$name-").toFile()
            val clock = java.util.concurrent.atomic.AtomicLong(0L)
            val session = PreviewBlockSession(
                cacheDir = cache,
                sessionId = "replay-$name",
                nowMs = { clock.get() },
                speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                gate = gate,
            )
            try {
                // ASW7E3 terminou por STOP (evento do lab) antes do fim do WAV:
                // o último bloco fecha em `endSample`, não no comprimento do WAV.
                val endSample = blocks.maxOf { it.we }
                val feedBytes = minOf(pcm.size.toLong(), endSample * 2L).toInt()
                var off = 0
                while (off < feedBytes) {
                    val n = minOf(640, feedBytes - off)
                    clock.addAndGet(20L)
                    session.onCapturePcm(pcm.copyOfRange(off, off + n))
                    off += n
                    waitUntil(5_000L) {
                        session.previewProbeInfos().all {
                            it.completedAtMs != null || it.timeoutMs != null
                        }
                    }
                }
                session.onStop(endSample, 0.0)
                val s = JSONObject()
                val blocksJson = JSONArray()
                for (b in blocks) {
                    blocksJson.put(
                        JSONObject()
                            .put("i", b.i).put("ws", b.ws).put("we", b.we).put("state", b.state),
                    )
                }
                s.put("blocks", blocksJson)
                val probesJson = JSONArray()
                for (w in gate.probeWindows) {
                    probesJson.put(JSONObject().put("ws", w.first).put("we", w.second))
                }
                s.put("probes", probesJson)
                if (mode == "evaluate") {
                    val confirms = JSONArray()
                    for (c in session.previewConfirmations()) {
                        confirms.put(
                            JSONObject()
                                .put("bloco_ws", c.blockStartSample).put("at_ms", c.atMs)
                                .put("como", c.how).put("sondas", c.probes)
                                .put("motivo", c.reason ?: ""),
                        )
                    }
                    s.put("confirmations", confirms)
                    val infos = JSONArray()
                    for (p in session.previewProbeInfos()) {
                        infos.put(
                            JSONObject()
                                .put("ws", p.wsSample).put("we", p.weSample)
                                .put("bloco_ws", p.blockStartSample)
                                .put("outcome", p.outcome ?: "Pendente")
                                .put("ms", p.elapsedS?.times(1000.0) ?: -1.0)
                                .put("solicitada_ms", p.requestedAtMs)
                                .put("concluida_ms", p.completedAtMs ?: -1L)
                                .put("timeout_ms", p.timeoutMs ?: -1L),
                        )
                    }
                    s.put("probe_infos", infos)
                    s.put("missing", gate.missing.size)
                }
                missingAll.addAll(gate.missing)
                sessionsOut.put(name, s)
            } finally {
                runCatching { session.close() }
                cache.deleteRecursively()
            }
        }
        val root = JSONObject()
            .put("modo", mode)
            .put("sessoes", sessionsOut)
            .put("sondas_ausentes", missingAll.size)
        val out = File(outPath)
        out.parentFile?.mkdirs()
        out.writeText(root.toString(2), Charsets.UTF_8)
        if (missingAll.isNotEmpty()) {
            error("SILERO sem resultado para ${missingAll.size} janelas: ${missingAll.take(5)}")
        }
    }
}
