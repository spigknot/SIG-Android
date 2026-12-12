package br.gov.sp.pcsp.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

/** Vacina §9 D02: HTML do lote identico ao Windows (goldens congelados, sem PDF). */
class SttBatchHtmlTest {

    private val cases = listOf(
        "m1_valid", "m2_partial", "m3_allfail", "m4_last_valid_only",
        "empty_table", "m2_echo", "m1_weird", "m6_max"
    )

    private fun resource(path: String): String {
        val stream = javaClass.getResourceAsStream(path)
            ?: throw AssertionError("recurso ausente: $path")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun normalize(text: String): String = text.replace(Regex("\r+\n"), "\n")

    private fun assertSameDocument(caseName: String, expected: String, actual: String) {
        val exp = normalize(expected)
        val act = normalize(actual)
        if (exp != act) {
            var offset = 0
            while (offset < minOf(exp.length, act.length) && exp[offset] == act[offset]) offset++
            fail(
                "caso $caseName diverge no offset $offset: " +
                    "esperado=${exp.drop(offset).take(80).replace("\n", "\\n")} " +
                    "real=${act.drop(offset).take(80).replace("\n", "\\n")}"
            )
        }
    }

    private fun buildFromInput(input: JSONObject): Pair<String, String> {
        val models = input.optJSONArray("models")?.let { arr ->
            List(arr.length()) { arr.optString(it) }
        } ?: emptyList()
        val statsArray = input.optJSONArray("stats")
        val stats = if (statsArray != null) {
            List(statsArray.length()) { i ->
                val pair = statsArray.optJSONArray(i)
                pair.optString(0) to pair.optString(1)
            }
        } else {
            null
        }
        val jobsArray = input.optJSONArray("jobs") ?: JSONArray()
        val jobs = List(jobsArray.length()) { jobIndex ->
            val job = jobsArray.optJSONObject(jobIndex)
            val cellsArray = job.optJSONArray("cells") ?: JSONArray()
            SttBatchPlan.HtmlJob(
                originalName = job.optString("original_name"),
                sentName = job.optString("upload_name").ifBlank { null },
                cells = List(cellsArray.length()) { cellIndex ->
                    val cell = cellsArray.optJSONObject(cellIndex)
                    SttBatchPlan.HtmlCell(
                        text = cell.optString("text"),
                        error = cell.optString("error")
                    )
                }
            )
        }
        return SttBatchHtml.buildDocuments(jobs, models, stats)
    }

    @Test
    fun goldensWindows_allCasesMatchBothDocuments() {
        for (caseName in cases) {
            val input = JSONObject(resource("/stt-html/$caseName/input.json"))
            val (main, problems) = buildFromInput(input)
            assertSameDocument(
                "$caseName/principal",
                resource("/stt-html/$caseName/principal.html"),
                main
            )
            assertSameDocument(
                "$caseName/problemas",
                resource("/stt-html/$caseName/transcricoes_com_problemas.html"),
                problems
            )
            assertFalse(main.contains("pdf", ignoreCase = true))
            assertFalse(problems.contains("pdf", ignoreCase = true))
        }
    }

    @Test
    fun escape_apostropheIsX27Not39() {
        assertEquals("O&#x27;Neill &amp; &lt;x&gt; &quot;y&quot;", SttBatchHtml.escape("O'Neill & <x> \"y\""))
    }

    @Test
    fun fontesRecorded() {
        val fontes = JSONObject(resource("/stt-html/fontes.json"))
        val sources = fontes.optJSONObject("sources")
        assertEquals(
            "98c2aeed107c03f2d61890e13efeffd116bfbeee77bf7ebbdfcbbe0d773b93d3",
            sources.optString("reporting.py")
        )
    }
}
