package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * ASW7E §2.1 — replay das GEOMETRIAS da regra única: o segmentador do app
 * (`CORTE_NO_SILENCIO`) tem de produzir as mesmas `(ws, we)` do simulador,
 * alimentado de uma vez e em pedaços (inclusive byte ímpar), em todos os
 * corpora da rodada.
 *
 * Entradas por ambiente (sem elas o teste é pulado no gate):
 *  - `ASW7E_CORPORA_JSON`: `{ "<nome>": { "pcm": "<arquivo>", "geometry": "<arquivo>" } }`;
 *  - ou o par `ASW7E_PCM` + `ASW7E_GEOMETRY_JSON` para um corpus;
 *  - `ASW7E_REPLAY_OUT` (opcional): JSON com o resultado da prova.
 */
class Asw7eCorteNoSilencioReplayTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun expectedOf(geoFile: File): List<Pair<Long, Long>> {
        val arr = JSONArray(geoFile.readText())
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            o.getLong("ws") to o.getLong("we")
        }
    }

    private fun replay(name: String, pcm: ByteArray, expected: List<Pair<Long, Long>>): JSONObject {
        val segWhole = PreviewBlockSegmenter(rule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO)
        val whole = segWhole.feed(pcm) + segWhole.finish()
        assertEquals("$name: geometria (de uma vez) = simulador", expected, whole.map { it.wsSample to it.weSample })
        assertEquals("$name: cobertura do simulador", pcm.size / 2L, expected.sumOf { it.second - it.first })

        val chunks = intArrayOf(4_096, 1_021, 8_192, 639, 3_201, 16_000, 1, 7, 319, 641)
        for (c in chunks) {
            val seg = PreviewBlockSegmenter(rule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO)
            val got = ArrayList<PreviewBlockWindow>()
            var off = 0
            while (off < pcm.size) {
                val n = minOf(c, pcm.size - off)
                got += seg.feed(pcm, off, n)
                off += n
            }
            got += seg.finish()
            assertEquals("$name: geometria em pedaços ($c) = simulador", expected, got.map { it.wsSample to it.weSample })
            assertEquals("$name: close em pedaços ($c)", whole.map { it.close }, got.map { it.close })
        }
        return JSONObject()
            .put("pcm_bytes", pcm.size.toLong())
            .put("pcm_sha256", sha256(pcm))
            .put("amostras", pcm.size / 2L)
            .put("blocos", whole.size)
            .put("pausas", whole.count { it.close == PreviewBlockClose.PAUSE })
            .put("tetos", whole.count { it.close == PreviewBlockClose.CEILING })
            .put("geometrias", JSONArray(whole.map {
                JSONObject().put("ws", it.wsSample).put("we", it.weSample).put("close", it.close.name)
            }))
    }

    @Test
    fun geometriasDoAppIgualAoSimuladorEmPedaços() {
        val corporaPath = System.getenv("ASW7E_CORPORA_JSON")?.trim().orEmpty()
        val pcmPath = System.getenv("ASW7E_PCM")?.trim().orEmpty()
        val geoPath = System.getenv("ASW7E_GEOMETRY_JSON")?.trim().orEmpty()
        val out = JSONObject()
        if (corporaPath.isNotEmpty()) {
            val f = File(corporaPath)
            assumeTrue("ASW7E_CORPORA_JSON ausente: $corporaPath", f.isFile)
            val map = JSONObject(f.readText())
            for (name in map.keys()) {
                val o = map.getJSONObject(name)
                val pcmFile = File(o.getString("pcm"))
                val geoFile = File(o.getString("geometry"))
                assumeTrue("PCM/geometria ausentes para $name", pcmFile.isFile && geoFile.isFile)
                out.put(name, replay(name, pcmFile.readBytes(), expectedOf(geoFile)))
            }
        } else {
            val pcmFile = File(pcmPath)
            val geoFile = File(geoPath)
            assumeTrue("ASW7E_CORPORA_JSON ou ASW7E_PCM/ASW7E_GEOMETRY_JSON não informados",
                pcmFile.isFile && geoFile.isFile)
            out.put("corpus", replay("corpus", pcmFile.readBytes(), expectedOf(geoFile)))
        }
        val outPath = System.getenv("ASW7E_REPLAY_OUT")?.trim().orEmpty()
        if (outPath.isNotEmpty()) File(outPath).writeText(out.toString(1))
    }
}
