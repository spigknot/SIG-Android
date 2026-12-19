package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW6B §2.2 — prova de PC do instrumento de coleta com decodificador FALSO:
 * recorte em amostras exatas, pad, formato do JSONL, retomada sem repetir
 * chave, chave sem duplicata, lotes e interrupção registrada.
 */
class Asw6bCollectionTest {

    private fun pcmBytes(samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = ((i * 37 + 11) % 20001 - 10000).toShort().toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun expectedSamples(pcm: ByteArray, ws: Long, we: Long, pad: Long): ByteArray {
        val out = ByteArray(((we - ws + pad) * 2).toInt())
        val from = (ws * 2).toInt()
        val n = ((we - ws) * 2).toInt()
        pcm.copyInto(out, 0, from, from + n)
        return out
    }

    private fun tmpDir(): File = Files.createTempDirectory("asw6b-coleta-").toFile()

    private fun manifest(keys: List<JSONObject>): String =
        JSONObject().put("chaves", JSONArray(keys)).toString()

    private fun key(
        id: String, bloco: String, caminho: String, ws: Long, we: Long, pad: Long,
        papel: String = "coleta",
    ): JSONObject = JSONObject()
        .put("id", id).put("bloco", bloco).put("caminho", caminho)
        .put("ws_sample", ws).put("we_sample", we).put("pad_samples", pad).put("papel", papel)

    private fun fakeDecode(id: String): Asw6bDecode = Asw6bDecode(
        wordsRaw = listOf("palavra-$id", "fim"),
        segments = listOf(SegmentTime("seg-$id", 12.5, 345.0)),
        decodeS = 0.25,
        inferMs = 180L,
        queueMs = 20L,
        voltasCpu = 0,
        tokensGerados = 7,
        loopAbortado = false,
        truncado = false,
        thermalStatus = 1,
        headroom = 0.42,
        skinC = 33.5,
        rota = "htp",
        terminal = "SUCCESS",
    )

    @Test
    fun recorteEmAmostrasExatasComPadDeZeros() {
        val pcm = pcmBytes(200)
        val ws = 10L; val we = 40L; val pad = 5L
        val slice = Asw6bPcm16.slice(pcm, ws, we, pad)
        assertEquals("bytes = (amostras + pad) * 2", 70, slice.size)
        assertArrayEquals(expectedSamples(pcm, ws, we, pad), slice)
        // sem pad
        assertArrayEquals(expectedSamples(pcm, 0, 20, 0), Asw6bPcm16.slice(pcm, 0, 20, 0))
        // o pad é zero digital no FIM
        for (i in 60 until 70) assertEquals("pad[$i] zero", 0, slice[i].toInt())

        // o mesmo recorte chega ao decodificador injetado
        val received = HashMap<String, ByteArray>()
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("k1", "L01", "vivo", ws, we, pad),
            key("k2", "L02", "arquivo", 0, 20, 0),
        )), pcm.size)
        val out = File(tmpDir(), "coleta.jsonl")
        val col = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out)
        col.run({ k, bytes -> received[k.id] = bytes.copyOf(); fakeDecode(k.id) })
        assertArrayEquals(expectedSamples(pcm, ws, we, pad), received["k1"])
        assertArrayEquals(expectedSamples(pcm, 0, 20, 0), received["k2"])
    }

    @Test
    fun formatoDoJsonlTemOsCamposDoReplay() {
        val pcm = pcmBytes(100)
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("v1", "L01", "vivo", 10, 40, 5),
            key("a1", "L01", "arquivo", 10, 40, 5),
        )), pcm.size)
        val out = File(tmpDir(), "coleta.jsonl")
        val col = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out)
        val r = col.run({ k, _ -> fakeDecode(k.id) })
        assertEquals(2, r.decoded)
        assertEquals(0, r.remaining)
        val lines = out.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        val o = JSONObject(lines[0])
        assertEquals("live_stream_pass_receipt", o.getString("event"))
        assertEquals("v1", o.getString("id"))
        assertEquals("L01", o.getString("bloco"))
        assertEquals("vivo", o.getString("caminho"))
        assertEquals(10L, o.getLong("ws_sample"))
        assertEquals(40L, o.getLong("we_sample"))
        assertEquals(5L, o.getLong("pad_samples"))
        assertEquals("palavra-v1", o.getJSONArray("words_raw").getString(0))
        val seg = o.getJSONArray("segments").getJSONObject(0)
        assertEquals("seg-v1", seg.getString("text"))
        assertEquals(12.5, seg.getDouble("t0_ms"), 0.0)
        assertEquals(345.0, seg.getDouble("t1_ms"), 0.0)
        assertEquals(0.25, o.getDouble("decode_s"), 0.0)
        assertEquals(180L, o.getLong("infer_ms"))
        assertEquals(20L, o.getLong("queue_ms"))
        assertEquals(0, o.getInt("voltas_cpu"))
        assertEquals(7, o.getInt("tokens_gerados"))
        assertFalse(o.getBoolean("loop_abortado"))
        assertFalse(o.getBoolean("truncado"))
        assertEquals(1, o.getInt("thermal_status"))
        assertEquals(0.42, o.getDouble("headroom"), 0.0)
        assertEquals(33.5, o.getDouble("skin_c"), 0.0)
        assertEquals("htp", o.getString("rota"))
        assertEquals(
            Asw6bPcm16.sha256Hex(expectedSamples(pcm, 10, 40, 5)),
            o.getString("pcm_sha256"),
        )
        val o2 = JSONObject(lines[1])
        assertEquals("arquivo", o2.getString("caminho"))
        assertEquals(
            Asw6bPcm16.sha256Hex(expectedSamples(pcm, 10, 40, 5)),
            o2.getString("pcm_sha256"),
        )
    }

    @Test
    fun retomadaNaoRepeteChaveEInterrupcaoFicaRegistrada() {
        val pcm = pcmBytes(200)
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("k1", "L01", "vivo", 0, 10, 0),
            key("k2", "L01", "vivo", 10, 20, 0),
            key("k3", "L01", "vivo", 20, 30, 0),
            key("k4", "L02", "arquivo", 30, 40, 0),
            key("k5", "L02", "arquivo", 40, 50, 0),
            key("k6", "L02", "arquivo", 50, 60, 0),
        )), pcm.size)
        val out = File(tmpDir(), "coleta.jsonl")
        val calls1 = ArrayList<String>()
        val r1 = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> calls1.add(k.id); fakeDecode(k.id) },
            abortReason = { k, _ -> if (k.id == "k2") "terminal inesperado" else null },
        )
        assertEquals(2, r1.decoded)
        assertEquals(4, r1.remaining)
        assertEquals("terminal inesperado", r1.abortedReason)
        assertEquals(listOf("k1", "k2"), calls1)
        // k2 foi gravado antes de interromper
        assertEquals(1, out.readLines().count { it.contains("\"event\":\"asw6b_coleta_interrompida\"") })

        val calls2 = ArrayList<String>()
        val r2 = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> calls2.add(k.id); fakeDecode(k.id) },
        )
        assertEquals(2, r2.skipped)
        assertEquals(4, r2.decoded)
        assertEquals(0, r2.remaining)
        assertNull(r2.abortedReason)
        assertEquals(listOf("k3", "k4", "k5", "k6"), calls2)
        val receipts = out.readLines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .filter { it.optString("event") == Asw6bCollection.EVENT_RECEIPT }
        assertEquals("um recibo por chave", 6, receipts.size)
        assertEquals("ids únicos", 6, receipts.map { it.getString("id") }.toSet().size)
        assertEquals(listOf("k1", "k2", "k3", "k4", "k5", "k6"), receipts.map { it.getString("id") })
        // não há recibo repetido na retomada
        assertEquals(1, receipts.count { it.getString("id") == "k3" })
    }

    @Test
    fun chaveSemDuplicataERejeicaoDeCopiaNaoDeclarada() {
        val pcm = pcmBytes(100)
        // id repetido
        runCatching {
            Asw6bManifest.parse(manifest(listOf(
                key("dup", "L01", "vivo", 0, 10, 0),
                key("dup", "L02", "vivo", 10, 20, 0),
            )), pcm.size)
        }.let { assertTrue("id duplicado recusado", it.isFailure) }
        // mesma geometria/caminho sem papel sentinela
        runCatching {
            Asw6bManifest.parse(manifest(listOf(
                key("x1", "L01", "vivo", 0, 10, 0),
                key("x2", "L02", "vivo", 0, 10, 0),
            )), pcm.size)
        }.let { assertTrue("geometria repetida recusada", it.isFailure) }
        // mesma geometria com caminhos diferentes é a coleta dos dois caminhos
        val doisCaminhos = Asw6bManifest.parse(manifest(listOf(
            key("v", "L01", "vivo", 0, 10, 0),
            key("a", "L02", "arquivo", 0, 10, 0),
        )), pcm.size)
        assertEquals(2, doisCaminhos.size)
        // sentinela repetida é permitida em lotes distantes
        val sent = Asw6bManifest.parse(manifest(listOf(
            key("s1", "L01", "vivo", 0, 10, 0, papel = "sentinela_nova"),
            key("s2", "L09", "vivo", 0, 10, 0, papel = "sentinela_nova"),
        )), pcm.size)
        assertEquals(2, sent.size)
        // manuseio de caminho inválido / geometria fora do PCM
        runCatching {
            Asw6bManifest.parse(manifest(listOf(key("bad", "L01", "aviao", 0, 10, 0))), pcm.size)
        }.let { assertTrue(it.isFailure) }
        runCatching {
            Asw6bManifest.parse(manifest(listOf(key("bad", "L01", "vivo", 0, 101, 0))), pcm.size)
        }.let { assertTrue(it.isFailure) }
    }

    @Test
    fun lotesComDescansoEAbortPorLote() {
        val pcm = pcmBytes(200)
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("a1", "L01", "vivo", 0, 10, 0),
            key("a2", "L01", "vivo", 10, 20, 0),
            key("b1", "L02", "vivo", 20, 30, 0),
            key("b2", "L02", "vivo", 30, 40, 0),
            key("c1", "L03", "vivo", 40, 50, 0),
        )), pcm.size)
        val out = File(tmpDir(), "coleta.jsonl")
        val blocks = ArrayList<String>()
        val r = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> fakeDecode(k.id) },
            beforeBlock = { bloco, _ ->
                blocks.add(bloco)
                if (bloco == "L02") "thermalStatus 3" else null
            },
        )
        assertEquals(listOf("L01", "L02"), blocks)
        assertEquals(2, r.decoded)
        assertEquals(3, r.remaining)
        assertEquals("thermalStatus 3", r.abortedReason)
        val events = out.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
        assertEquals(2, events.count { it.getString("event") == Asw6bCollection.EVENT_RECEIPT })
        val ab = events.last()
        assertEquals(Asw6bCollection.EVENT_ABORT, ab.getString("event"))
        assertEquals("thermalStatus 3", ab.getString("motivo"))
        assertEquals("L02", ab.getString("bloco"))
        assertEquals("before_block", ab.getString("fase"))
        // retomada continua de L02 (nada de L02 foi decodificado)
        val r2blocks = ArrayList<String>()
        val calls = ArrayList<String>()
        val r2 = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> calls.add(k.id); fakeDecode(k.id) },
            beforeBlock = { b, _ -> r2blocks.add(b); null },
        )
        assertEquals(listOf("L02", "L03"), r2blocks)
        assertEquals(listOf("b1", "b2", "c1"), calls)
        assertEquals(2, r2.skipped)
        assertEquals(3, r2.decoded)
        assertEquals(0, r2.remaining)
    }

    @Test
    fun linhaTruncadaNoFimERemovidaAntesDeRetomar() {
        val pcm = pcmBytes(100)
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("k1", "L01", "vivo", 0, 10, 0),
            key("k2", "L01", "vivo", 10, 20, 0),
        )), pcm.size)
        val dir = tmpDir()
        val out = File(dir, "coleta.jsonl")
        // 1º execução até k1; depois simula queda no meio da linha de k2
        Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> fakeDecode(k.id) },
            abortReason = { k, _ -> if (k.id == "k1") "simula-corte" else null },
        )
        // remove o recibo de k2 (não existe) e trunca o arquivo no meio: só k1 + linha parcial
        val good = out.readLines().first()
        out.writeText(good + "\n" + "{\"event\":\"live_stream_pass_receipt\",\"id\":\"k2\",\"ws_sa")
        val calls = ArrayList<String>()
        val r = Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run(
            decoder = { k, _ -> calls.add(k.id); fakeDecode(k.id) },
        )
        assertEquals(listOf("k2"), calls)
        assertEquals(1, r.skipped)
        assertEquals(1, r.decoded)
        // todas as linhas restantes são JSON válido; k1 não foi repetido
        val objs = out.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val recs = objs.filter { it.optString("event") == Asw6bCollection.EVENT_RECEIPT }
        assertEquals(listOf("k1", "k2"), recs.map { it.getString("id") })
        assertTrue("JSONL termina com newline", out.readText().endsWith("\n"))
    }

    @Test
    fun jsonlComIdDuplicadoERecusado() {
        val pcm = pcmBytes(100)
        val keys = Asw6bManifest.parse(manifest(listOf(
            key("k1", "L01", "vivo", 0, 10, 0),
            key("k2", "L01", "vivo", 10, 20, 0),
        )), pcm.size)
        val out = File(tmpDir(), "coleta.jsonl")
        val fakeLine = JSONObject()
            .put("event", Asw6bCollection.EVENT_RECEIPT).put("id", "k1")
            .put("ws_sample", 0).put("we_sample", 10).put("pad_samples", 0)
            .toString()
        out.writeText(fakeLine + "\n" + fakeLine + "\n")
        val res = runCatching {
            Asw6bCollection(pcm, Asw6bPcm16.sha256Hex(pcm), keys, out).run({ k, _ -> fakeDecode(k.id) })
        }
        assertTrue("id duplicado no JSONL recusado", res.isFailure)
    }
}
