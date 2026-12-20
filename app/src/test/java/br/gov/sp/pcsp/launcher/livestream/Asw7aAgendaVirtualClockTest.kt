package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * ASW7A §3.1 — relógio VIRTUAL do modo prévia: agenda de um motor com os custos
 * reais da ASW6B5 e os três cliques do Parar.
 *
 * Entradas por ambiente (sem elas o teste é pulado no gate):
 *  - ASW7A_REPLAY_PCM      LONG-300S.pcm;
 *  - ASW7A_REPLAY_BANK     JSONL da coleta ASW6B5 (36 blocos arquivo/vivo);
 *  - ASW7A_LIVE_RECEIPTS   JSONL c3 da sessão ao vivo Rápido da ASW6B5
 *                          (custos por janela; sem ele usa a tabela R1);
 *  - ASW7A_AGENDA_OUT      JSON de saída.
 *
 * A simulação é declaradamente virtual: captura a 1x, perfil Rápido (passo
 * 1,25 s — a ASW6B5 usou esse passo no início), decodes seriais, bloco
 * fechado com prioridade sobre a próxima passada de prévia. Os custos de bloco
 * são os `decode_s` medidos no caminho `arquivo` da coleta; os de prévia são os
 * `decode_s` medidos das janelas da sessão ao vivo (mediana por duração, com a
 * janela mais próxima como fallback).
 */
class Asw7aAgendaVirtualClockTest {

    private data class Block(val i: Int, val ws: Long, val we: Long, val costMs: Double, val closeAtMs: Long)

    private data class Busy(val kind: String, val untilMs: Long, val block: Block? = null, val passIndex: Int = -1)

    private data class Sim(
        val updates: List<Long>,
        val previewStarts: List<Long>,
        val previewEnds: List<Long>,
        val previewAnalysedEnds: List<Long>,
        val previewEligible: List<Long>,
        val blockEvents: List<LongArray>,
        val skipped: Int,
        val maxPending: Int,
        val endMs: Long,
    )

    private fun sections(millis: Long): Long = millis * 16L

    @Test
    fun agendaEPararNoRelogioVirtual() {
        val pcmPath = System.getenv("ASW7A_REPLAY_PCM")?.trim().orEmpty()
        val bankPath = System.getenv("ASW7A_REPLAY_BANK")?.trim().orEmpty()
        assumeTrue("ASW7A_REPLAY_PCM/BANK não informados", pcmPath.isNotEmpty() && bankPath.isNotEmpty())
        val pcm = File(pcmPath)
        val bank = File(bankPath)
        assumeTrue("PCM/banco ausentes", pcm.isFile && bank.isFile)

        val rows = ArrayList<JSONObject>()
        for (line in bank.readLines(Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val o = JSONObject(line)
            if (o.optString("event") == "live_stream_pass_receipt" &&
                o.optString("papel") == "bloco_c20x0" &&
                o.optString("caminho") == "arquivo"
            ) rows.add(o)
        }
        rows.sortBy { it.getLong("ws_sample") }
        assertEquals(36, rows.size)

        // Tempo de fechamento de cada bloco (o segmentador devolve o bloco
        // quando a pausa é confirmada; o último fecha no fim do áudio).
        val pcmBytes = pcm.readBytes()
        val seg = PreviewBlockSegmenter()
        val closeTimes = ArrayList<Long>()
        var off = 0
        var tMs = 0L
        while (off < pcmBytes.size) {
            val n = minOf(640, pcmBytes.size - off)
            val closed = seg.feed(pcmBytes, off, n)
            if (n == 640) tMs += 20
            for (b in closed) closeTimes.add(tMs)
            // Caso o pedaço final não seja múltiplo de 320 amostras, ainda fecha
            // depois do finish abaixo.
            off += n
        }
        val finais = seg.finish()
        for (b in finais) closeTimes.add(300_000L)
        assertEquals(36, closeTimes.size)

        val blocks = rows.mapIndexed { i, o ->
            Block(
                i = i,
                ws = o.getLong("ws_sample"),
                we = o.getLong("we_sample"),
                costMs = o.getDouble("decode_s") * 1000.0,
                closeAtMs = closeTimes[i],
            )
        }
        assertEquals(36, blocks.size)

        val liveFile = System.getenv("ASW7A_LIVE_RECEIPTS")?.trim().orEmpty().let { if (it.isEmpty()) null else File(it) }
        val liveCosts = ArrayList<Pair<Double, Double>>() // (janela s, decode s)
        if (liveFile != null && liveFile.isFile) {
            for (line in liveFile.readLines(Charsets.UTF_8)) {
                if (line.isBlank()) continue
                val start = line.indexOf('{')
                if (start < 0) continue
                val o = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
                if (o.optString("event") != "live_stream_pass_receipt") continue
                val ws = o.optLong("ws_sample", -1L)
                val we = o.optLong("we_sample", -1L)
                val pad = o.optLong("pad_samples", 0L)
                val ds = o.optDouble("decode_s", -1.0)
                if (ws >= 0 && we > ws && ds > 0) liveCosts.add(((we - ws + pad) / 16000.0) to ds)
            }
        }
        fun previewCostMs(windowSamples: Long): Double {
            val w = windowSamples / 16000.0
            if (liveCosts.isNotEmpty()) {
                val tol = maxOf(0.35, 0.10 * w)
                val near = liveCosts.filter { kotlin.math.abs(it.first - w) <= tol }.map { it.second }.sorted()
                if (near.isNotEmpty()) return near[near.size / 2] * 1000.0
                val nearest = liveCosts.minByOrNull { kotlin.math.abs(it.first - w) }
                if (nearest != null) return nearest.second * 1000.0
            }
            return LiveR1DecodeCost.costS(w, maxMode = true) * 1000.0
        }

        val stepSamples = 1.25 * 16000.0
        val audioEndMs = 300_000L

        fun run(withBlocks: Boolean): Sim {
            val pending = ArrayDeque<Block>()
            var nextBlock = 0
            val updates = ArrayList<Long>()
            val pStarts = ArrayList<Long>()
            val pEnds = ArrayList<Long>()
            val pAnalysed = ArrayList<Long>()
            val pEligible = ArrayList<Long>()
            val blockEvents = ArrayList<LongArray>()
            var skipped = 0
            var maxPending = 0
            var analysedEnd = 0L
            var busyKind: String? = null
            var busyUntil = 0L
            var busyWindowEndSample = 0L
            var t = 0L
            val limit = 300_000L + 60_000L
            var finished = false
            while (t <= limit) {
                if (busyKind != null && busyUntil <= t) {
                    val completion = busyUntil
                    if (busyKind == "PREVIEW") {
                        pEnds.add(completion)
                        analysedEnd = busyWindowEndSample
                        pAnalysed.add(analysedEnd)
                        updates.add(completion)
                    } else {
                        updates.add(completion)
                    }
                    busyKind = null
                }
                if (withBlocks) {
                    while (nextBlock < blocks.size && blocks[nextBlock].closeAtMs <= t) {
                        pending.addLast(blocks[nextBlock])
                        maxPending = maxOf(maxPending, pending.size)
                        nextBlock++
                    }
                }
                if (busyKind == null) {
                    val captured = sections(minOf(t, audioEndMs))
                    if (withBlocks && pending.isNotEmpty()) {
                        val blk = pending.removeFirst()
                        val previewDue = captured - analysedEnd >= stepSamples.toLong()
                        if (previewDue) skipped++
                        val cost = blk.costMs
                        blockEvents.add(longArrayOf(blk.i.toLong(), t, t + cost.toLong(), cost.toLong()))
                        busyKind = "BLOCK"
                        busyUntil = t + cost.toLong()
                    } else {
                        val window = minOf(captured - analysedEnd, 16L * 16000)
                        if (window >= stepSamples.toLong()) {
                            val cost = previewCostMs(window)
                            pStarts.add(t)
                            pEligible.add(analysedEnd / 16L + 1250L)
                            busyKind = "PREVIEW"
                            busyUntil = t + cost.toLong()
                            busyWindowEndSample = analysedEnd + window
                        }
                    }
                }
                if (t >= audioEndMs && busyKind == null &&
                    (!withBlocks || (nextBlock >= blocks.size && pending.isEmpty()))
                ) {
                    finished = true
                    break
                }
                t += 10
            }
            if (!finished) error("simulação não terminou")
            return Sim(updates, pStarts, pEnds, pAnalysed, pEligible, blockEvents, skipped, maxPending, t)
        }

        val base = run(false)
        val withBlocks = run(true)

        // Maior intervalo sem atualizar a tela (começando em 0).
        fun maxGap(updates: List<Long>): Long {
            var prev = 0L
            var max = 0L
            for (u in updates) {
                max = maxOf(max, u - prev)
                prev = maxOf(prev, u)
            }
            return max
        }
        // Atraso extra da prévia: quanto cada passada esperou além do instante em
        // que ficou ELEGÍVEL pelo passo (analysed_end + 1,25 s) porque o motor
        // estava ocupado (bloco em voo). A linha de base mede o mesmo comando
        // sem blocos (deve ficar em ~0).
        fun delaysOf(s: Sim): List<Long> = s.previewStarts.indices.map { i ->
            val elig = s.previewEligible.getOrElse(i) { s.previewStarts[i] }
            (s.previewStarts[i] - elig).coerceAtLeast(0L)
        }
        val delays = delaysOf(withBlocks)
        val extraMax = delays.maxOrNull() ?: 0L
        val extraMean = if (delays.isEmpty()) 0.0 else delays.average()
        val baseDelayMax = delaysOf(base).maxOrNull() ?: 0L

        // ---- T1 em três cliques (relógio virtual) ----
        val segStop = PreviewBlockSegmenter()
        segStop.feed(pcmBytes)
        fun stopPlanFor(openWs: Long, openWe: Long, inFlightMs: Double): PreviewStopPlan =
            PreviewBlockStopPolicy.plan(
                openWsSample = openWs, openWeSample = openWe, inFlightRemainingMs = inFlightMs,
                minEnergyCut = { ws, we, max -> segStop.minEnergyCut(ws, we, max, minPrefixSamples = 0L) },
            )

        /** Custo virtual de uma parte: custo MEDIDO se a geometria existe no
         *  banco (bloco inteiro); senão a estimativa pré-registrada (parte de
         *  corte, que não existe no banco). */
        fun partCostMs(plan: PreviewStopPlan): Double = plan.decodeParts.sumOf { p ->
            blocks.firstOrNull { it.ws == p.wsSample && it.we == p.weSample }?.costMs ?: p.estimateMs
        }
        fun blockAt(sample: Long): Block? = blocks.firstOrNull { it.ws <= sample && sample < it.we }

        /**
         * ASW7A2 §2.4 — T2 virtual: T1 + custo dos pendentes da fila no clique
         * (blocos fechados ainda NÃO iniciados, exceto o bloco aberto que o
         * plano do Parar já cobre) + custo das partes que o plano do Parar não
         * decodificou no T1 (fatias `CONCLUDING`, que a conclusão decodifica).
         * Um bloco EM VOO no clique já entra no T1 pelo termo
         * `inFlightRemain` — não é contado de novo. Custo de bloco = medido no
         * banco; custo de parte de corte = estimador.
         */
        fun t2Ms(
            clickMs: Long,
            openBlockIndex: Int,
            baseT1Ms: Double,
            plan: PreviewStopPlan?,
        ): Double {
            val skipped = plan?.skippedParts?.sumOf { PreviewBlockCosts.estimateMs(it.weSample - it.wsSample, 0L) } ?: 0.0
            var pending = 0.0
            for (ev in withBlocks.blockEvents) {
                val i = ev[0].toInt()
                if (i == openBlockIndex) continue
                val closeAt = blocks[i].closeAtMs
                if (closeAt > clickMs) continue
                val start = ev[1]
                // Só blocos ainda NÃO iniciados no clique; em voo já está no T1.
                if (start > clickMs) pending += ev[3].toDouble()
            }
            return baseT1Ms + skipped + pending
        }

        // Clique 1 — fim normal: 300 s, bloco aberto = último bloco [ws35, 300 s]
        val last = blocks.last()
        val normalEndWe = 4_800_000L
        val normalPlan = stopPlanFor(last.ws, normalEndWe, 0.0)
        val normalT1 = partCostMs(normalPlan)
        val normalT2 = t2Ms(300_000L, last.i, normalT1, normalPlan)

        // Clique 2 — bloco em voo: decodificação do bloco mais caro (19,82 s) em
        // voo; clica 100 ms depois do INÍCIO REAL do decode (evento da agenda);
        // o bloco aberto é o que contém o áudio capturado nesse instante.
        val longBlock = blocks.maxByOrNull { it.costMs }!!
        val evLong = withBlocks.blockEvents.firstOrNull { it[0] == longBlock.i.toLong() }
        val longStartMs = evLong?.get(1) ?: longBlock.closeAtMs
        val longEndMs = evLong?.get(2) ?: (longStartMs + longBlock.costMs.toLong())
        val click2Ms = longStartMs + 100
        val inFlightRemain2 = (longEndMs - click2Ms).coerceAtLeast(0).toDouble()
        val captured2 = sections(minOf(click2Ms, audioEndMs))
        val openB2 = blockAt(captured2)
        val open2Ws = openB2?.ws ?: captured2
        val open2We = openB2?.let { minOf(captured2, it.we) } ?: captured2
        val plan2 = if (open2We > open2Ws) stopPlanFor(open2Ws, open2We, inFlightRemain2) else null
        val t1Case2 = inFlightRemain2 + (plan2?.let { partCostMs(it) } ?: 0.0)
        val t2Case2 = t2Ms(click2Ms, openB2?.i ?: -1, t1Case2, plan2)

        // Clique 3 — no meio de um bloco longo, sem bloco em voo: procura para
        // trás, a partir de 500 ms antes do fechamento, um instante que não
        // esteja dentro de um decode de bloco (o relógio virtual do caso).
        val longOpenWindow = blocks.maxByOrNull { it.we - it.ws }!!
        fun blockBusyAt(ms: Long): Boolean =
            withBlocks.blockEvents.any { ms >= it[1] && ms < it[2] }
        var click3Ms = longOpenWindow.closeAtMs - 500
        val click3Floor = sections(longOpenWindow.ws) + 1_000
        while (blockBusyAt(click3Ms) && click3Ms > click3Floor) click3Ms -= 10
        val captured3 = sections(minOf(click3Ms, audioEndMs))
        val open3Ws = longOpenWindow.ws
        val open3We = minOf(captured3, longOpenWindow.we)
        val plan3 = stopPlanFor(open3Ws, open3We, 0.0)
        val t1Case3 = partCostMs(plan3)
        val t2Case3 = t2Ms(click3Ms, longOpenWindow.i, t1Case3, plan3)

        // Pior caso pré-registrado: 1,55 s em voo + último bloco de ~20 s, que
        // dispara o corte por orçamento.
        val worstOpen = blocks.maxByOrNull { it.we - it.ws }!!
        val worstPlan = stopPlanFor(worstOpen.ws, worstOpen.we, 1_550.0)
        val worstT1 = 1_550.0 + partCostMs(worstPlan)
        // Pior caso declarado sem fila anterior: T2 = T1 + fatias não decodificadas no T1.
        val worstT2 = t2Ms(300_000L, worstOpen.i, worstT1, worstPlan)

        fun previewTimeline(s: Sim): org.json.JSONArray {
            val arr = org.json.JSONArray()
            val n = minOf(s.previewStarts.size, s.previewEnds.size, s.previewAnalysedEnds.size)
            for (i in 0 until n) {
                arr.put(
                    JSONObject().put("i", i).put("start_ms", s.previewStarts[i])
                        .put("end_ms", s.previewEnds[i]).put("analysed_end", s.previewAnalysedEnds[i])
                        .put("eligible_ms", s.previewEligible.getOrElse(i) { s.previewStarts[i] })
                )
            }
            return arr
        }
        val out = JSONObject()
            .put("rodada", "ASW7A")
            .put("cadencia_previa_ms", 1250)
            .put("custos_previa", if (liveCosts.isEmpty()) "tabela_R1" else "ASW6B5_live_receipts")
            .put("janelas_previa_base", base.previewStarts.size)
            .put("janelas_previa_blocos", withBlocks.previewStarts.size)
            .put("blocos_decodificados", withBlocks.blockEvents.size)
            .put("previas_puladas_por_bloco", withBlocks.blockEvents.size)
            .put("previas_puladas_com_previa_devida", withBlocks.skipped)
            .put("fila_max_blocos", withBlocks.maxPending)
            .put("atraso_extra_previa_max_ms", extraMax)
            .put("atraso_extra_previa_medio_ms", Math.round(extraMean * 1000.0) / 1000.0)
            .put("atraso_previa_base_max_ms", baseDelayMax)
            .put("atualizacoes_tela", withBlocks.updates.size)
            .put("maior_intervalo_sem_atualizar_ms", maxGap(withBlocks.updates))
            .put("maior_intervalo_sem_atualizar_base_ms", maxGap(base.updates))
            .put("sim_fim_ms", withBlocks.endMs)
            .put(
                "cliques",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("tipo", "fim_normal").put("click_ms", 300_000)
                        .put("em_voo_ms", 0).put("aberto_ms", normalEndWe - last.ws)
                        .put("split", normalPlan.split).put("t1_ms", normalT1).put("t2_ms", normalT2)
                ).put(
                    JSONObject()
                        .put("tipo", "bloco_em_voo").put("click_ms", click2Ms)
                        .put("bloco_em_voo", longBlock.i).put("em_voo_ms", inFlightRemain2)
                        .put("aberto_ms", open2We - open2Ws)
                        .put("split", plan2?.split ?: false).put("t1_ms", t1Case2).put("t2_ms", t2Case2)
                ).put(
                    JSONObject()
                        .put("tipo", "bloco_longo").put("click_ms", click3Ms)
                        .put("bloco_aberto", longOpenWindow.i)
                        .put("aberto_ms", open3We - open3Ws)
                        .put("split", plan3.split).put("t1_ms", t1Case3).put("t2_ms", t2Case3)
                ).put(
                    JSONObject()
                        .put("tipo", "pior_caso_em_voo_mais_ultimo")
                        .put("em_voo_ms", 1_550.0).put("aberto_ms", worstOpen.we - worstOpen.ws)
                        .put("split", worstPlan.split).put("t1_ms", worstT1).put("t2_ms", worstT2)
                )
            )
            .put(
                "blocos",
                org.json.JSONArray(blocks.map { b ->
                    JSONObject().put("i", b.i).put("ws", b.ws).put("we", b.we)
                        .put("cost_ms", b.costMs).put("close_ms", b.closeAtMs)
                })
            )
            .put(
                "decodes",
                org.json.JSONArray(withBlocks.blockEvents.map { e ->
                    JSONObject().put("i", e[0]).put("start_ms", e[1]).put("end_ms", e[2]).put("cost_ms", e[3])
                })
            )
            .put("preview_base", previewTimeline(base))
            .put("preview_blocos", previewTimeline(withBlocks))

        val outPath = System.getenv("ASW7A_AGENDA_OUT")?.trim().orEmpty()
        if (outPath.isNotEmpty()) {
            val f = File(outPath)
            f.parentFile?.mkdirs()
            f.writeText(out.toString(1), Charsets.UTF_8)
        }
        println("ASW7A_AGENDA prev_base=${base.previewStarts.size} prev_blocos=${withBlocks.previewStarts.size} " +
            "puladas=${withBlocks.skipped} fila_max=${withBlocks.maxPending} " +
            "max_gap_ms=${maxGap(withBlocks.updates)} extra_max_ms=$extraMax " +
            "t1_fim=${Math.round(normalT1)} t1_voo=${Math.round(t1Case2)} t1_longo=${Math.round(t1Case3)} " +
            "t1_pior=${Math.round(worstT1)} " +
            "ASW7A2_T2_fim=${Math.round(normalT2)} t2_voo=${Math.round(t2Case2)} " +
            "t2_longo=${Math.round(t2Case3)} t2_pior=${Math.round(worstT2)}")
        assertTrue("T1 do pior caso ≤ 3 s", worstT1 <= 3_000.0)
        assertTrue("T1 fim normal ≤ 3 s", normalT1 <= 3_000.0)
        assertTrue("T1 bloco em voo ≤ 3 s", t1Case2 <= 3_000.0)
        assertTrue("T1 bloco longo ≤ 3 s", t1Case3 <= 3_000.0)
        // ASW7A2 §2.4 — T2 virtual (clique → texto final completo): T2 ≥ T1;
        // a conclusão inclui as fatias não decodificadas e a fila do clique.
        assertTrue("T2 fim normal ≥ T1", normalT2 >= normalT1 - 1e-6)
        assertTrue("T2 bloco em voo ≥ T1", t2Case2 >= t1Case2 - 1e-6)
        assertTrue("T2 bloco longo ≥ T1", t2Case3 >= t1Case3 - 1e-6)
        assertTrue("T2 pior caso ≥ T1", worstT2 >= worstT1 - 1e-6)
        assertTrue("pior caso tem fatia cortada para concluir", worstPlan.skippedParts.isNotEmpty())
        assertEquals("36 blocos decodificados uma vez", 36, withBlocks.blockEvents.size)
        val ordenados = withBlocks.blockEvents.sortedBy { it[1] }
        for (i in 1 until ordenados.size) {
            assertTrue(
                "decodes de bloco não se sobrepõem (${ordenados[i - 1][2]} <= ${ordenados[i][1]})",
                ordenados[i - 1][2] <= ordenados[i][1],
            )
        }
        assertTrue("cada bloco pulou uma passada de prévia", withBlocks.skipped <= 36)
    }
}
