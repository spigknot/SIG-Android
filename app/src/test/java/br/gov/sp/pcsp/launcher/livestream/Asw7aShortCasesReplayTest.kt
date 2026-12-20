package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * ASW7A §3.2 — casos curtos no modo prévia: N1-A, N1-B, F-SILENCIO e
 * F-BAIXA-46, com os PCMs selados. Os blocos C20-X0 são decodificados pelo
 * PROXY whisper.cpp (`whisper-cli` 0a0671fc…; modelo Large V3 Turbo
 * 1fc70f77…), declarado: proxy do R1, não medição da NPU/aparelho.
 *
 * O teste roda o MESMO [PreviewBlockSegmenter] nos PCMs, compara a geometria
 * com a do instrumento de coleta e monta a [PreviewBlockFinalTrack] com um
 * decode por bloco; exige cobertura 100% e terminal coerente (N1-A/B com fala
 * → SUCCESS; F-SILENCIO sem fala → NO_SPEECH).
 *
 * Entrada por ambiente: ASW7A_SHORT_MANIFEST (manifest do script de coleta),
 * ASW7A_SHORT_OUT (JSON de saída). Sem o manifesto, o teste é pulado no gate.
 */
class Asw7aShortCasesReplayTest {

    private data class Case(
        val name: String,
        val pcm: String,
        val pcmSha: String,
        val blocks: List<Pair<Long, Long>>,
    )

    private data class Decode(
        val i: Int,
        val ws: Long,
        val we: Long,
        val terminal: String,
        val words: List<String>,
        val text: String,
        val decodeS: Double,
        val close: String,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun casosCurtosComProxyWhisperCpp() {
        val manifestPath = System.getenv("ASW7A_SHORT_MANIFEST")?.trim().orEmpty()
        assumeTrue("ASW7A_SHORT_MANIFEST não informado", manifestPath.isNotEmpty())
        val manifestFile = File(manifestPath)
        assumeTrue("manifesto ausente", manifestFile.isFile)
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val jsonl = File(manifest.getString("jsonl"))
        assertTrue("JSONL de decodes ausente", jsonl.isFile)
        assertEquals("proxy whisper-cli pinado", "0a0671fc5fc315cb31ae91774fb7b848b1dd4d2b10d9cfaf046cb7f87ef80c7a",
            manifest.getString("proxy_sha256"))
        assertEquals("modelo pinado", "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69",
            manifest.getString("model_sha256"))

        val decodesByCase = HashMap<String, MutableList<Decode>>()
        for (line in jsonl.readLines(Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val o = JSONObject(line)
            if (o.optString("event") != "asw7a_short_block") continue
            val words = o.optJSONArray("words_raw")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            } ?: emptyList()
            decodesByCase.getOrPut(o.getString("case")) { ArrayList() }.add(
                Decode(
                    i = o.getInt("i"), ws = o.getLong("ws_sample"), we = o.getLong("we_sample"),
                    terminal = o.getString("terminal"), words = words, text = o.getString("text"),
                    decodeS = o.optDouble("decode_s", 0.0), close = o.optString("close"),
                )
            )
        }

        val cases = manifest.getJSONArray("cases")
        assertEquals(4, cases.length())
        val out = JSONObject().put("rodada", "ASW7A").put("proxy", "whisper.cpp whisper-cli")
            .put("proxy_sha256", manifest.getString("proxy_sha256"))
            .put("model_sha256", manifest.getString("model_sha256"))
        val outCases = org.json.JSONArray()
        val seen = HashSet<String>()
        for (ci in 0 until cases.length()) {
            val c = cases.getJSONObject(ci)
            val name = c.getString("name")
            seen.add(name)
            val pcmFile = File(c.getString("pcm"))
            assertTrue("PCM ausente: ${pcmFile.path}", pcmFile.isFile)
            val pcm = pcmFile.readBytes()
            assertEquals("bytes do PCM", c.getLong("pcm_bytes"), pcm.size.toLong())
            assertEquals("SHA do PCM", c.getString("pcm_sha256"), sha256(pcm))
            assertEquals("amostras", c.getLong("samples"), (pcm.size / 2).toLong())

            val seg = PreviewBlockSegmenter()
            val got = ArrayList<PreviewBlockWindow>()
            val sizes = intArrayOf(4_096, 1_021, 8_192, 639, 3_201)
            var off = 0
            var k = 0
            while (off < pcm.size) {
                val n = minOf(sizes[k % sizes.size], pcm.size - off)
                got += seg.feed(pcm, off, n)
                off += n
                k++
            }
            got += seg.finish()
            val expectedBlocks = c.getJSONArray("block_list")
            assertEquals("nº de blocos de $name", expectedBlocks.length(), got.size)
            for (i in 0 until expectedBlocks.length()) {
                val b = expectedBlocks.getJSONObject(i)
                assertEquals("ws de $name bloco $i", b.getLong("ws"), got[i].wsSample)
                assertEquals("we de $name bloco $i", b.getLong("we"), got[i].weSample)
            }
            assertEquals("cobertura de $name", pcm.size.toLong() / 2, got.sumOf { it.samples })

            val decodes = decodesByCase[name]?.sortedBy { it.i } ?: error("sem decodes de $name")
            assertEquals("decodes de $name", got.size, decodes.size)
            val track = PreviewBlockFinalTrack()
            for (b in got) track.addClosed(b)
            val textos = ArrayList<String>()
            for ((i, d) in decodes.withIndex()) {
                assertEquals("ws decode $name $i", got[i].wsSample, d.ws)
                assertEquals("we decode $name $i", got[i].weSample, d.we)
                track.beginDecode(i)
                track.completeDecode(
                    i,
                    PreviewBlockDecode(
                        kind = if (d.terminal == "NO_SPEECH") PreviewBlockDecodeKind.NO_SPEECH
                        else PreviewBlockDecodeKind.SUCCESS,
                        text = d.text,
                        decodeS = d.decodeS,
                        route = "whisper-cli proxy (arquivo)",
                    ),
                )
                textos.add(d.text)
            }
            val totalSamples = (pcm.size / 2).toLong()
            val terminal = track.terminal(totalSamples)
            val anySpeech = decodes.any { it.text.isNotBlank() }
            val expectedTerminal = if (anySpeech) JobTerminalState.SUCCESS else JobTerminalState.NO_SPEECH
            assertEquals("terminal de $name", expectedTerminal, terminal)
            if (name == "N1-A" || name == "N1-B") assertEquals(JobTerminalState.SUCCESS, terminal)
            val exported = track.exportText(totalSamples)
            val expectedText = textos.joinToString(" ")
            assertEquals("texto final de $name = concatenação dos blocos", expectedText, exported)
            assertTrue("sem parcial em $name", !exported.contains("[PARCIAL"))

            outCases.put(
                JSONObject().put("name", name).put("pcm_sha256", c.getString("pcm_sha256"))
                    .put("samples", totalSamples).put("blocks", got.size)
                    .put("terminal", terminal.wire).put("text_chars", exported.length)
                    .put("words", decodes.sumOf { it.words.size })
                    .put("text_sha256", sha256(exported.toByteArray(Charsets.UTF_8)))
                    .put("proxy_texto_em_silencio", name == "F-SILENCIO" && anySpeech)
                    .put("decodes", org.json.JSONArray(decodes.map { d ->
                        JSONObject().put("i", d.i).put("ws", d.ws).put("we", d.we)
                            .put("terminal", d.terminal).put("words", d.words.size)
                            .put("text_chars", d.text.length).put("decode_s", d.decodeS)
                    }))
            )
        }
        assertEquals(setOf("N1-A", "N1-B", "F-SILENCIO", "F-BAIXA-46"), seen)
        out.put("cases", outCases)
        val outPath = System.getenv("ASW7A_SHORT_OUT")?.trim().orEmpty()
        if (outPath.isNotEmpty()) {
            val f = File(outPath)
            f.parentFile?.mkdirs()
            f.writeText(out.toString(1), Charsets.UTF_8)
        }
        println("ASW7A_CURTOS " + outCases.length() + " casos")
    }
}
