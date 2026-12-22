package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * ASW7D2 §4 — relógio VIRTUAL da tela do "Streaming emulado" com as
 * **geometrias novas** medidas na rodada (blocos de cada candidata na
 * LONG-300S limpa).
 *
 * Entradas (sem elas o teste é pulado no gate):
 *  - `ASW7D2_P2B_C3`: `c3-asw7b-p2b-long-previa.jsonl` (recibos reais de
 *    passada da ASW7B P2b, 157 passadas);
 *  - `ASW7D2_GEOMETRY_JSON`: JSON com uma lista `[{ws, we}, ...]` em amostras
 *    (a geometria nova de uma candidata; ver `replay/geo-*.json`).
 *
 * Modelo: cada passada publica (regra da ASW7D); cada bloco publica na
 * primeira passada que já vê o bloco fechado (`we_sample >= bloco.we`) mais a
 * estimativa conservadora de custo do bloco ([PreviewBlockCosts.estimateMs]).
 * O intervalo máximo sem atualização tem de ficar ≤ 5 s. O mutante (publicar
 * só na entrega de bloco) usa só os instantes dos blocos e precisa estourar a
 * meta.
 */
class Asw7d2PreviewScreenVirtualClockTest {

    private fun readEvents(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        file.useLines { lines ->
            for (line in lines) {
                val i = line.indexOf('{')
                if (i < 0) continue
                runCatching { out.add(JSONObject(line.substring(i))) }
            }
        }
        return out
    }

    private fun maxGap(times: List<Long>): Long {
        if (times.size < 2) return 0L
        var max = 0L
        for (i in 1 until times.size) max = maxOf(max, times[i] - times[i - 1])
        return max
    }

    @Test
    fun telaComAsGeometriasNovasFicaEmAte5sNoRelogioVirtual() {
        val p2bPath = System.getenv("ASW7D2_P2B_C3")?.trim().orEmpty()
        val geoPath = System.getenv("ASW7D2_GEOMETRY_JSON")?.trim().orEmpty()
        val p2b = File(p2bPath)
        val geo = File(geoPath)
        assumeTrue("ASW7D2_P2B_C3/ASW7D2_GEOMETRY_JSON não informados", p2b.isFile && geo.isFile)

        val events = readEvents(p2b)
        val passReceipts = events.filter { it.optString("event") == "live_stream_pass_receipt" }
            .map { it.getLong("mono") to it.getLong("we_sample") }
            .sortedBy { it.first }
        assertTrue("recibos de passada da P2b (157)", passReceipts.size > 100)
        val passTimes = passReceipts.map { it.first }

        val arr = JSONArray(geo.readText())
        assertTrue("geometria nova com > 20 blocos", arr.length() >= 20)
        val blockPublish = ArrayList<Long>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val ws = o.getLong("ws")
            val we = o.getLong("we")
            val pass = passReceipts.firstOrNull { it.second >= we } ?: passReceipts.last()
            val decodeMs = PreviewBlockCosts.estimateMs(we - ws)
            blockPublish.add(pass.first + decodeMs.toLong())
        }
        val newUpdates = (passTimes + blockPublish).sorted()
        val newGap = maxGap(newUpdates)
        val mutanteGap = maxGap(blockPublish.sorted())
        println(
            "ASW7D2_TELA geometria=${geo.name} passadas=${passTimes.size} blocos=${arr.length()} " +
                "intervalo_novo_ms=$newGap intervalo_mutante_ms=$mutanteGap",
        )
        assertTrue("meta ≤ 5 s cumprida com a geometria nova (novo=$newGap ms)", newGap <= 5_000L)
        assertTrue("mutante (só blocos) falha na meta (mutante=$mutanteGap ms)", mutanteGap > 5_000L)
        assertTrue(
            "a asserção da meta falharia com o mutante",
            runCatching { assertTrue(mutanteGap <= 5_000L) }.isFailure,
        )
    }
}
