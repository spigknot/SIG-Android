package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * ASW7A §3.1 — replay EXATO do modo prévia sobre a LONG-300S com o banco da
 * ASW6B5 (36 blocos C20-X0 por caminho; 100% de cobertura):
 *
 * 1. o [PreviewBlockSegmenter] alimentado em pedaços como o microfone entrega
 *    produz as 36 mesmas geometrias `(ws, we, pad=0)` do banco (vivo=arquivo);
 * 2. cada bloco é decodificado UMA vez com o decode `arquivo` gravado; a
 *    trilha final monta o texto e ele tem de ser byte a byte igual à
 *    concatenação dos 36 decodes `arquivo`;
 * 3. WER/S/D/I contra a referência derivada (667 palavras) = 7,65 % / 38/8/5.
 *
 * Entrada por ambiente (sem as variáveis o teste é pulado no gate):
 *  - ASW7A_REPLAY_PCM   caminho de LONG-300S.pcm;
 *  - ASW7A_REPLAY_BANK  caminho do JSONL da coleta ASW6B5;
 *  - ASW7A_REPLAY_REF   caminho de LONG-300S.normalizada.txt;
 *  - ASW7A_REPLAY_OUT   JSON de saída da prova.
 */
class Asw7aPreviewBlocksReplayTest {

    private data class BankRow(
        val id: String,
        val caminho: String,
        val ws: Long,
        val we: Long,
        val pad: Long,
        val decodeS: Double,
        val text: String,
        val words: List<String>,
        val terminal: String,
        val loopAbortado: Boolean,
        val truncado: Boolean,
    )

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun normalizar(texto: String): List<String> {
        var s = Normalizer.normalize(texto, Normalizer.Form.NFKD)
        val b = StringBuilder()
        for (ch in s) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
            b.append(ch)
        }
        s = b.toString().lowercase(Locale.ROOT)
        s = Regex("[^0-9a-z]+").replace(s, " ")
        return s.split(' ').filter { it.isNotEmpty() }
    }

    private fun lev(ref: List<String>, hyp: List<String>): IntArray {
        val n = ref.size
        val m = hyp.size
        val rows = Array(n + 1) { IntArray(m + 1) }
        for (j in 0..m) rows[0][j] = j
        for (i in 1..n) {
            rows[i][0] = i
            for (j in 1..m) {
                val cost = if (ref[i - 1] == hyp[j - 1]) 0 else 1
                var v = rows[i - 1][j - 1] + cost
                val d = rows[i - 1][j] + 1
                if (d < v) v = d
                val ins = rows[i][j - 1] + 1
                if (ins < v) v = ins
                rows[i][j] = v
            }
        }
        var i = n
        var j = m
        var s = 0
        var d = 0
        var ins = 0
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0) {
                val cost = if (ref[i - 1] == hyp[j - 1]) 0 else 1
                if (rows[i][j] == rows[i - 1][j - 1] + cost) {
                    if (cost == 1) s++
                    i--; j--
                    continue
                }
            }
            if (i > 0 && rows[i][j] == rows[i - 1][j] + 1) {
                d++; i--; continue
            }
            if (j > 0 && rows[i][j] == rows[i][j - 1] + 1) {
                ins++; j--; continue
            }
            error("backtrace do Levenshtein")
        }
        return intArrayOf(s, d, ins)
    }

    private fun readBank(file: File): List<BankRow> {
        val out = ArrayList<BankRow>()
        for (line in file.readLines(Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val o = JSONObject(line)
            if (o.optString("event") != "live_stream_pass_receipt") continue
            if (o.optString("papel") != "bloco_c20x0") continue
            val words = o.optJSONArray("words_raw")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            } ?: emptyList()
            out.add(
                BankRow(
                    id = o.optString("id"),
                    caminho = o.optString("caminho"),
                    ws = o.optLong("ws_sample"),
                    we = o.optLong("we_sample"),
                    pad = o.optLong("pad_samples"),
                    decodeS = o.optDouble("decode_s", 0.0),
                    text = words.joinToString(" "),
                    words = words,
                    terminal = o.optString("terminal"),
                    loopAbortado = o.optBoolean("loop_abortado"),
                    truncado = o.optBoolean("truncado"),
                )
            )
        }
        return out
    }

    @Test
    fun replayLong300sGeometriasTextoEWer() {
        val pcmPath = System.getenv("ASW7A_REPLAY_PCM")?.trim().orEmpty()
        val bankPath = System.getenv("ASW7A_REPLAY_BANK")?.trim().orEmpty()
        assumeTrue("ASW7A_REPLAY_PCM/ASW7A_REPLAY_BANK não informados", pcmPath.isNotEmpty() && bankPath.isNotEmpty())
        val pcmFile = File(pcmPath)
        val bankFile = File(bankPath)
        assumeTrue("PCM/banco ausentes", pcmFile.isFile && bankFile.isFile)

        val pcm = pcmFile.readBytes()
        assertEquals("LONG-300S.pcm 9.600.000 B", 9_600_000, pcm.size)
        val pcmSha = sha256(pcm)
        assertEquals("0684516b8e29a6c32e76bd2eba8bfd74550174257ccab5b059fe78238167fa7c", pcmSha)
        val bank = readBank(bankFile)
        val arquivo = bank.filter { it.caminho == "arquivo" }.sortedBy { it.ws }
        val vivo = bank.filter { it.caminho == "vivo" }.sortedBy { it.ws }
        assertEquals("36 blocos arquivo", 36, arquivo.size)
        assertEquals("36 blocos vivo", 36, vivo.size)
        assertEquals(
            "vivo=arquivo geometria",
            arquivo.map { listOf(it.ws, it.we, it.pad) },
            vivo.map { listOf(it.ws, it.we, it.pad) },
        )
        for (b in arquivo) assertEquals("pad=0 (contexto 0)", 0L, b.pad)
        assertEquals(4_800_000L, arquivo.sumOf { it.we - it.ws })

        // 1) segmentador causal, alimentado em pedaços como o microfone entrega.
        val seg = PreviewBlockSegmenter()
        val got = ArrayList<PreviewBlockWindow>()
        val sizes = intArrayOf(4_096, 1_021, 8_192, 639, 3_201, 16_000)
        var off = 0
        var k = 0
        while (off < pcm.size) {
            val n = minOf(sizes[k % sizes.size], pcm.size - off)
            got += seg.feed(pcm, off, n)
            off += n
            k++
        }
        got += seg.finish()
        assertEquals("36 blocos segmentados", 36, got.size)
        // ASW7A2 §2.1 — a porta de fala não pode retirar nenhum dos 36 blocos.
        assertTrue("36/36 blocos com fala (LONG-300S)", got.all { it.hasSpeech })
        assertEquals(
            "geometrias idênticas ao banco ASW6B5",
            arquivo.map { it.ws to it.we },
            got.map { it.wsSample to it.weSample },
        )
        assertEquals("cobertura 100%", 4_800_000L, got.sumOf { it.samples })

        // 2) trilha final: cada bloco decodificado UMA vez com o decode `arquivo`.
        val track = PreviewBlockFinalTrack()
        for (b in got) track.addClosed(b)
        var decodes = 0
        for ((i, b) in got.withIndex()) {
            val rec = track.beginDecode(i)
            assertEquals(1, rec.attempts)
            val row = arquivo[i]
            track.completeDecode(
                i,
                PreviewBlockDecode(
                    PreviewBlockDecodeKind.SUCCESS,
                    row.text,
                    loopAborted = row.loopAbortado,
                    truncated = row.truncado,
                    decodeS = row.decodeS,
                    route = "ORT/arquivo (banco ASW6B5)",
                ),
            )
            decodes++
        }
        assertEquals("um decode por bloco", got.size, decodes)
        assertEquals(JobTerminalState.SUCCESS, track.terminal(4_800_000L))
        val textoFinal = track.exportText(4_800_000L)
        val esperado = arquivo.map { it.text }.joinToString(" ")
        assertEquals("texto final byte-idêntico à concatenação dos 36 decodes arquivo", esperado, textoFinal)
        assertTrue("sem marcador de parcial no SUCCESS", !textoFinal.contains("[PARCIAL"))
        val textoSha = sha256(textoFinal.toByteArray(Charsets.UTF_8))

        // 3) WER/S/D/I contra a referência derivada (667 palavras).
        val refPath = System.getenv("ASW7A_REPLAY_REF")?.trim().orEmpty()
        var werPct = -1.0
        var sdI = intArrayOf(-1, -1, -1)
        var nRef = -1
        if (refPath.isNotEmpty() && File(refPath).isFile) {
            val ref = normalizar(File(refPath).readText(Charsets.UTF_8))
            val hyp = normalizar(textoFinal)
            nRef = ref.size
            sdI = lev(ref, hyp)
            werPct = 100.0 * sdI.sum() / ref.size
            assertEquals("667 palavras de referência", 667, ref.size)
            assertEquals("WER 7,65%", 7.65, werPct, 0.005)
            assertEquals("S/D/I 38/8/5", listOf(38, 8, 5), sdI.toList())
        }

        val outPath = System.getenv("ASW7A_REPLAY_OUT")?.trim().orEmpty()
        val result = JSONObject()
            .put("rodada", "ASW7A")
            .put("pcm_bytes", pcm.size)
            .put("pcm_sha256", pcmSha)
            .put("banco", bankFile.name)
            .put("banco_sha256", sha256(bankFile.readBytes()))
            .put("blocos_arquivo", arquivo.size)
            .put("blocos_vivo", vivo.size)
            .put("cobertura_amostras", got.sumOf { it.samples })
            .put("geometrias_iguais", true)
            .put("texto_chars", textoFinal.length)
            .put("texto_sha256", textoSha)
            .put("texto_igual_concatenacao", textoFinal == esperado)
            .put("wer_pct", if (werPct < 0) JSONObject.NULL else werPct)
            .put("S", if (sdI[0] < 0) JSONObject.NULL else sdI[0])
            .put("D", if (sdI[1] < 0) JSONObject.NULL else sdI[1])
            .put("I", if (sdI[2] < 0) JSONObject.NULL else sdI[2])
            .put("n_ref", if (nRef < 0) JSONObject.NULL else nRef)
            .put(
                "geometrias",
                org.json.JSONArray(arquivo.map { listOf(it.ws, it.we, it.pad) }),
            )
        if (outPath.isNotEmpty()) {
            val f = File(outPath)
            f.parentFile?.mkdirs()
            f.writeText(result.toString(1), Charsets.UTF_8)
        }
        println("ASW7A_REPLAY blocos=${got.size} texto_sha=$textoSha wer=$werPct SDI=${sdI.toList()}")
    }
}
