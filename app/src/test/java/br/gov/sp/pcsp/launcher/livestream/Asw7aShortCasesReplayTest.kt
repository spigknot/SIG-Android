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
 * ASW7A §3.2 + ASW7A2 §2.1/§3 — casos curtos no modo prévia: N1-A, N1-B,
 * F-SILENCIO e F-BAIXA-46, com os PCMs selados. Os blocos C20-X0 são
 * decodificados pelo PROXY whisper.cpp (`whisper-cli` 0a0671fc…; modelo Large
 * V3 Turbo 1fc70f77…), declarado: proxy do R1, não medição da NPU/aparelho.
 *
 * ASW7A2: vale a **porta de fala por bloco** — F-SILENCIO tem de dar 2 blocos
 * sem fala, terminal `NO_SPEECH` e **0 decodes**; F-BAIXA-46 tem 3/3 blocos
 * com fala decodificados; N1-A/N1-B mantêm terminais `SUCCESS` e os textos
 * dos blocos com fala; as caudas silenciosas (N1-A bloco 6, N1-B bloco 4)
 * viram `NO_SPEECH` sem decode — os textos alucinados do proxy ("Legenda por
 * Sônia Ruberti", "Obrigado.") deixam de entrar (objetivo da porta).
 *
 * Entrada por ambiente: ASW7A2_SHORT_MANIFEST (ou ASW7A_SHORT_MANIFEST),
 * ASW7A2_SHORT_OUT (JSON de saída). Sem o manifesto, o teste é pulado no gate.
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
        val manifestPath = (System.getenv("ASW7A2_SHORT_MANIFEST") ?: System.getenv("ASW7A_SHORT_MANIFEST"))
            ?.trim().orEmpty()
        assumeTrue("ASW7A2_SHORT_MANIFEST/ASW7A_SHORT_MANIFEST não informado", manifestPath.isNotEmpty())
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
            var decodesRealizados = 0
            var semFala = 0
            for ((i, d) in decodes.withIndex()) {
                assertEquals("ws decode $name $i", got[i].wsSample, d.ws)
                assertEquals("we decode $name $i", got[i].weSample, d.we)
                if (!got[i].hasSpeech) {
                    // ASW7A2 §2.1 — bloco sem fala: NO_SPEECH sem decodificar.
                    semFala++
                    assertEquals("estado do bloco sem fala $name $i", PreviewBlockState.NO_SPEECH, track.blocks[i].state)
                    assertTrue("bloco sem fala não decodifica $name $i", runCatching { track.beginDecode(i) }.isFailure)
                    continue
                }
                track.beginDecode(i)
                decodesRealizados++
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
            when (name) {
                "F-SILENCIO" -> {
                    assertEquals("F-SILENCIO: 2 blocos sem fala", 2, semFala)
                    assertEquals("F-SILENCIO: 0 decodes", 0, decodesRealizados)
                }
                "F-BAIXA-46" -> {
                    assertEquals("F-BAIXA-46: 3 blocos com fala", 3, got.count { it.hasSpeech })
                    assertEquals("F-BAIXA-46: 3 decodes", 3, decodesRealizados)
                }
                "N1-A" -> {
                    assertEquals("N1-A: 6 blocos com fala e 1 cauda silenciosa", 6, got.count { it.hasSpeech })
                    assertEquals(1, semFala)
                    assertEquals(6, decodesRealizados)
                }
                "N1-B" -> {
                    assertEquals("N1-B: 4 blocos com fala e 1 cauda silenciosa", 4, got.count { it.hasSpeech })
                    assertEquals(1, semFala)
                    assertEquals(4, decodesRealizados)
                }
            }
            val totalSamples = (pcm.size / 2).toLong()
            val terminal = track.terminal(totalSamples)
            val anySpeech = got.any { it.hasSpeech }
            val expectedTerminal = if (anySpeech) JobTerminalState.SUCCESS else JobTerminalState.NO_SPEECH
            assertEquals("terminal de $name", expectedTerminal, terminal)
            if (name == "N1-A" || name == "N1-B") assertEquals(JobTerminalState.SUCCESS, terminal)
            val exported = track.exportText(totalSamples)
            val expectedText = textos.joinToString(" ")
            assertEquals("texto final de $name = concatenação dos blocos com fala", expectedText, exported)
            assertTrue("sem parcial em $name", !exported.contains("[PARCIAL"))

            outCases.put(
                JSONObject().put("name", name).put("pcm_sha256", c.getString("pcm_sha256"))
                    .put("samples", totalSamples).put("blocks", got.size)
                    .put("blocos_com_fala", got.count { it.hasSpeech })
                    .put("blocos_sem_fala", semFala)
                    .put("decodes_realizados", decodesRealizados)
                    .put("terminal", terminal.wire).put("text_chars", exported.length)
                    .put("words", decodes.sumOf { it.words.size })
                    .put("text_sha256", sha256(exported.toByteArray(Charsets.UTF_8)))
                    .put("proxy_texto_em_silencio", name == "F-SILENCIO" && exported.isNotBlank())
                    .put("decodes", org.json.JSONArray(decodes.filterIndexed { i, _ -> got[i].hasSpeech }.map { d ->
                        JSONObject().put("i", d.i).put("ws", d.ws).put("we", d.we)
                            .put("terminal", d.terminal).put("words", d.words.size)
                            .put("text_chars", d.text.length).put("decode_s", d.decodeS)
                    }))
            )
        }
        assertEquals(setOf("N1-A", "N1-B", "F-SILENCIO", "F-BAIXA-46"), seen)
        out.put("cases", outCases)
        val outPath = (System.getenv("ASW7A2_SHORT_OUT") ?: System.getenv("ASW7A_SHORT_OUT"))
            ?.trim().orEmpty()
        if (outPath.isNotEmpty()) {
            val f = File(outPath)
            f.parentFile?.mkdirs()
            f.writeText(out.toString(1), Charsets.UTF_8)
        }
        println("ASW7A2_CURTOS " + outCases.length() + " casos")
    }
}
