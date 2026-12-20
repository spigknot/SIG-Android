package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.ceil
import kotlin.math.min

/**
 * ASW7A2 §2.3/§3 — simulação de ROTA LENTA com custo do bloco = **1,2 × a sua
 * duração** (bloco de 20 s custa 24 s), no relógio virtual.
 *
 * 1. Admissão: o custo 24 s reprova o critério (`> 2,5 s`) — checkbox
 *    indisponível com motivo.
 * 2. Sessão FORÇADA (admissão indisponível, `admissionAvailable=false`):
 *    - a guarda de atraso alterna bloco e prévia e limita cada turno a 2,0 s
 *      de áudio (2,4 s a 1,2×): maior intervalo sem publicação na tela ≤ 5 s;
 *    - depois do Parar, T1 (cauda no orçamento) ≤ 3 s e T2 conclui toda a fila
 *      a partir do áudio: cobertura 100 %, nenhum bloco pendente, sem perda.
 * 3. Mutante "fila sem guarda": bloco inteiro sempre antes da prévia, sem
 *    alternância nem fatia — o maior intervalo na tela passa de 5 s (detectado).
 *
 * Entradas por ambiente: ASW7A2_REPLAY_PCM/ASW7A_REPLAY_PCM e
 * ASW7A2_REPLAY_BANK/ASW7A_REPLAY_BANK (LONG-300S + banco ASW6B5); saída
 * ASW7A2_ROTA_LENTA_OUT. Sem os arquivos o teste é pulado no gate.
 */
class Asw7a2RotaLentaGuardaTest {

    private data class Block(val i: Int, val ws: Long, val we: Long, val closeAtMs: Long)

    private data class SimOut(
        val maxGapMs: Long,
        val updates: Int,
        val t1Ms: Long,
        val t2Ms: Long,
        val decodedSamples: Long,
        val blockTurns: Int,
        val slicedTurns: Int,
        val previewTurns: Int,
        val pendingAtStop: Int,
        val marksAtStop: Boolean,
        val coversAll: Boolean,
    )

    private fun env(vararg names: String): String =
        names.asSequence().map { System.getenv(it)?.trim().orEmpty() }.firstOrNull { it.isNotEmpty() }.orEmpty()

    @Test
    fun rotaLentaUmPontoDoisDaDuracao() {
        val pcmPath = env("ASW7A2_REPLAY_PCM", "ASW7A_REPLAY_PCM")
        val bankPath = env("ASW7A2_REPLAY_BANK", "ASW7A_REPLAY_BANK")
        assumeTrue("PCM/banco não informados", pcmPath.isNotEmpty() && bankPath.isNotEmpty())
        val pcmFile = File(pcmPath)
        val bankFile = File(bankPath)
        assumeTrue("PCM/banco ausentes", pcmFile.isFile && bankFile.isFile)
        val pcm = pcmFile.readBytes()
        assertEquals(9_600_000, pcm.size)

        // Banco ASW6B5: geometria dos 36 blocos C20-X0 `arquivo`.
        val rows = ArrayList<JSONObject>()
        for (line in bankFile.readLines(Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val o = JSONObject(line)
            if (o.optString("event") == "live_stream_pass_receipt" &&
                o.optString("papel") == "bloco_c20x0" && o.optString("caminho") == "arquivo"
            ) rows.add(o)
        }
        rows.sortBy { it.getLong("ws_sample") }
        assertEquals(36, rows.size)

        // Instante de fechamento de cada bloco (20 ms por pedaço de 640 B).
        val seg = PreviewBlockSegmenter()
        val closeTimes = ArrayList<Long>()
        var off = 0
        var tMs = 0L
        while (off < pcm.size) {
            val n = minOf(640, pcm.size - off)
            val closed = seg.feed(pcm, off, n)
            if (n == 640) tMs += 20
            for (b in closed) closeTimes.add(tMs)
            off += n
        }
        for (b in seg.finish()) closeTimes.add(300_000L)
        assertEquals(36, closeTimes.size)

        val blocks = rows.mapIndexed { i, o ->
            Block(i, o.getLong("ws_sample"), o.getLong("we_sample"), closeTimes[i])
        }
        val audioEndMs = 300_000L
        val totalSamples = 4_800_000L

        fun previewCostMs(windowSamples: Long): Double =
            LiveR1DecodeCost.costS(windowSamples / 16_000.0, maxMode = true) * 1000.0

        fun run(useGuard: Boolean): SimOut {
            val guard = PreviewBlockLagGuard()
            val queue = ArrayDeque<Block>()
            val frontDecoded = LongArray(blocks.size) { blocks[it].ws } // posição absoluta já decodificada do bloco
            var nextBlock = 0
            var resolvedSample = 0L
            var analysedEndSample = 0L
            var busyKind: String? = null
            var busyUntil = 0L
            var busyBlock: Block? = null
            var busyTurnSamples = 0L
            var busyWindowSamples = 0L
            var blockTurns = 0
            var slicedTurns = 0
            var previewTurns = 0
            var updates = 0
            var maxGap = 0L
            var lastUpdate = 0L
            fun publish(at: Long) {
                val gap = (at - lastUpdate).coerceAtLeast(0L)
                if (gap > maxGap) maxGap = gap
                lastUpdate = at
                updates++
            }
            fun completeBusy() {
                val doneAt = busyUntil
                when (busyKind) {
                    "PREVIEW" -> {
                        analysedEndSample += busyWindowSamples
                        publish(doneAt)
                    }
                    "BLOCK" -> {
                        val b = busyBlock!!
                        frontDecoded[b.i] += busyTurnSamples
                        resolvedSample += busyTurnSamples
                        if (frontDecoded[b.i] >= b.we) queue.removeFirst()
                        publish(doneAt)
                    }
                }
                busyKind = null
                busyBlock = null
            }

            var t = 0L
            while (t <= audioEndMs) {
                if (busyKind != null && busyUntil <= t) completeBusy()
                while (nextBlock < blocks.size && blocks[nextBlock].closeAtMs <= t) {
                    queue.addLast(blocks[nextBlock])
                    nextBlock++
                }
                if (busyKind == null) {
                    val captured = min(t, audioEndMs) * 16L
                    val previewDue = captured - analysedEndSample >= 1_250L * 16L
                    if (!useGuard) {
                        // Mutante: fila sem guarda — bloco inteiro sempre antes da prévia.
                        if (queue.isNotEmpty()) {
                            val b = queue.first()
                            val remaining = b.we - frontDecoded[b.i]
                            val cost = ceil(remaining / 16.0 * 1.2).toLong()
                            busyKind = "BLOCK"; busyBlock = b; busyTurnSamples = remaining; busyUntil = t + cost
                            blockTurns++
                        } else if (previewDue) {
                            val window = min(captured - analysedEndSample, 16L * 16_000)
                            busyKind = "PREVIEW"; busyWindowSamples = window
                            busyUntil = t + ceil(previewCostMs(window)).toLong()
                            previewTurns++
                        }
                    } else {
                        val decision = guard.decide(
                            capturedSamples = captured,
                            resolvedEndSamples = resolvedSample,
                            unresolvedBlocks = queue.size,
                            admissionAvailable = false,
                        )
                        if (decision.preferPreview && previewDue) {
                            val window = min(captured - analysedEndSample, 16L * 16_000)
                            busyKind = "PREVIEW"; busyWindowSamples = window
                            busyUntil = t + ceil(previewCostMs(window)).toLong()
                            guard.notePreviewTurn()
                            previewTurns++
                        } else if (queue.isNotEmpty()) {
                            val b = queue.first()
                            val remaining = b.we - frontDecoded[b.i]
                            val turn = min(remaining, decision.maxTurnSamples)
                            val sliced = turn < remaining
                            val cost = ceil(turn / 16.0 * 1.2).toLong()
                            busyKind = "BLOCK"; busyBlock = b; busyTurnSamples = turn; busyUntil = t + cost
                            guard.noteBlockTurn(sliced = sliced)
                            blockTurns++
                            if (sliced) slicedTurns++
                        } else if (previewDue) {
                            val window = min(captured - analysedEndSample, 16L * 16_000)
                            busyKind = "PREVIEW"; busyWindowSamples = window
                            busyUntil = t + ceil(previewCostMs(window)).toLong()
                            previewTurns++
                        }
                    }
                }
                t += 10
            }

            // ---- Parar em 300 s (relógio virtual) ----
            val tStop = audioEndMs
            val pendingAtStop = queue.size
            val marksAtStop = queue.isNotEmpty()
            var cur = tStop
            var t1 = 0L
            if (busyKind == "BLOCK" && busyUntil > cur) {
                // Turno em voo no clique conclui no T1 (restante do turno).
                val rem = busyUntil - cur
                t1 += rem
                cur = busyUntil
                completeBusy()
            } else if (busyKind == "PREVIEW") {
                // Prévia em voo é preemptada (250 ms do contrato) e não entra no T1.
                busyKind = null
                busyBlock = null
            }
            // Cauda do Parar no T1: limitada pelo orçamento de 2,5 s (a 1,2×).
            val budgetMs = (2_500.0 - t1).coerceAtLeast(0.0)
            val front = queue.firstOrNull()
            if (front != null) {
                val remaining = front.we - frontDecoded[front.i]
                val tailSamples = min(remaining.toDouble(), Math.floor(budgetMs / 1.2 * 16.0)).toLong()
                if (tailSamples > 0L) {
                    val cost = ceil(tailSamples / 16.0 * 1.2).toLong()
                    t1 += cost
                    cur += cost
                    frontDecoded[front.i] += tailSamples
                    resolvedSample += tailSamples
                    publish(cur)
                    if (frontDecoded[front.i] >= front.we) queue.removeFirst()
                }
            }
            val t1Ms = t1
            // Conclusão (T2): toda a fila restante, em turnos de até 2,0 s.
            while (queue.isNotEmpty()) {
                val b = queue.first()
                val remaining = b.we - frontDecoded[b.i]
                val turn = min(remaining, 2_000L * 16L)
                val cost = ceil(turn / 16.0 * 1.2).toLong()
                cur += cost
                frontDecoded[b.i] += turn
                resolvedSample += turn
                blockTurns++
                if (turn < remaining) slicedTurns++
                publish(cur)
                if (frontDecoded[b.i] >= b.we) queue.removeFirst()
            }
            val t2Ms = cur - tStop
            return SimOut(
                maxGapMs = maxGap,
                updates = updates,
                t1Ms = t1Ms,
                t2Ms = t2Ms,
                decodedSamples = resolvedSample,
                blockTurns = blockTurns,
                slicedTurns = slicedTurns,
                previewTurns = previewTurns,
                pendingAtStop = pendingAtStop,
                marksAtStop = marksAtStop,
                coversAll = resolvedSample == totalSamples && queue.isEmpty(),
            )
        }

        // 1) Admissão: rota lenta (20 s → 24 s) reprova e a checkbox fica indisponível.
        val admissao = PreviewBlockRouteAdmission.decideWithCost(
            PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP,
            24.0, "simulação rota lenta 1,2× (20 s → 24 s)",
        )
        assertFalse("rota lenta indisponível", admissao.available)
        assertEquals(
            "indisponível: bloco de 20 s custa 24 s nesta rota",
            admissao.reason,
        )

        // 2) Sessão forçada com a guarda.
        val comGuarda = run(useGuard = true)
        assertTrue("tela atualizada em ≤ 5 s (foi ${comGuarda.maxGapMs} ms)", comGuarda.maxGapMs <= 5_000L)
        assertTrue("T1 ≤ 3 s (foi ${comGuarda.t1Ms} ms)", comGuarda.t1Ms <= 3_000L)
        assertTrue("houve fatias por turno (${comGuarda.slicedTurns})", comGuarda.slicedTurns > 0)
        assertTrue("houve prévias por alternância (${comGuarda.previewTurns})", comGuarda.previewTurns > 0)
        assertTrue("havia fila no Parar (${comGuarda.pendingAtStop})", comGuarda.pendingAtStop > 0)
        assertTrue("marcas no T1", comGuarda.marksAtStop)
        assertTrue("T2 > T1 (${comGuarda.t1Ms} → ${comGuarda.t2Ms})", comGuarda.t2Ms > comGuarda.t1Ms)
        assertTrue(
            "T2 conclui sem perda: decodificado=${comGuarda.decodedSamples} de $totalSamples, " +
                "t1=${comGuarda.t1Ms} t2=${comGuarda.t2Ms}",
            comGuarda.coversAll,
        )
        assertEquals("cobertura total", totalSamples, comGuarda.decodedSamples)

        // 3) Mutante: fila sem guarda estoura os 5 s na tela.
        val semGuarda = run(useGuard = false)
        assertTrue(
            "mutante sem guarda detectado: intervalo ${semGuarda.maxGapMs} ms > 5000 ms",
            semGuarda.maxGapMs > 5_000L,
        )
        assertTrue(
            "a asserção de ≤ 5 s falharia com o mutante",
            runCatching { assertTrue(semGuarda.maxGapMs <= 5_000L) }.isFailure,
        )

        val outPath = env("ASW7A2_ROTA_LENTA_OUT")
        if (outPath.isNotEmpty()) {
            val f = File(outPath)
            f.parentFile?.mkdirs()
            val out = JSONObject()
                .put("rodada", "ASW7A2")
                .put("cenario", "rota lenta 1,2x duracao (bloco de 20 s = 24 s), sessao forcada")
                .put("admissao_disponivel", admissao.available)
                .put("admissao_motivo", admissao.reason)
                .put("com_guarda", JSONObject()
                    .put("max_gap_ms", comGuarda.maxGapMs)
                    .put("updates", comGuarda.updates)
                    .put("t1_ms", comGuarda.t1Ms)
                    .put("t2_ms", comGuarda.t2Ms)
                    .put("decoded_samples", comGuarda.decodedSamples)
                    .put("block_turns", comGuarda.blockTurns)
                    .put("sliced_turns", comGuarda.slicedTurns)
                    .put("preview_turns", comGuarda.previewTurns)
                    .put("pending_at_stop", comGuarda.pendingAtStop)
                    .put("marks_at_stop", comGuarda.marksAtStop)
                    .put("sem_perda", comGuarda.coversAll))
                .put("mutante_sem_guarda", JSONObject()
                    .put("max_gap_ms", semGuarda.maxGapMs)
                    .put("detectado", semGuarda.maxGapMs > 5_000L))
            f.writeText(out.toString(1), Charsets.UTF_8)
        }
        println(
            "ASW7A2_ROTA_LENTA gap=${comGuarda.maxGapMs} t1=${comGuarda.t1Ms} t2=${comGuarda.t2Ms} " +
                "slices=${comGuarda.slicedTurns} previas=${comGuarda.previewTurns} " +
                "mutante_gap=${semGuarda.maxGapMs}"
        )
    }
}
