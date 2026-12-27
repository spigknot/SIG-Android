package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-6C §3 — o log de eventos da variante de aceite é JSONL estrito:
 * cada linha é objeto, `fields` é objeto (inclusive `live_stream_pass_receipt`),
 * o arquivo inteiro passa em leitor JSON e cada execução tem o seu arquivo.
 */
class Int6CEventosLiveTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun cadaLinhaEobjetoComFieldsObjetoEArquivoInteiroPassaEmJsonEstrito() {
        val f = File(temp.root, "eventos-live-run1.jsonl")
        var t = 1000L
        val log = WhisperAcceptanceEventLog(f, "run1", clockMs = { t++ })
        log.append("live_stream_session_start", -1, "\"rota\":\"cpp\",\"valor\":123,\"ok\":true")
        log.append(
            "live_stream_pass_receipt", 0,
            JSONObject().put("ws", 0).put("we", 1600).put("arr", JSONArray().put(1).put(2)).toString(),
        )
        log.append("evento_vazio", -1, "")
        log.close()
        assertTrue("sem erro de serialização", log.semErroDeSerializacao)
        val linhas = f.readLines().filter { it.isNotEmpty() }
        assertEquals(3, linhas.size)
        var anterior = -1L
        for (linha in linhas) {
            val o = JSONObject(linha)
            assertTrue("run na linha", o.getString("run") == "run1")
            assertTrue("fields é objeto", o.get("fields") is JSONObject)
            val seq = o.getLong("seq")
            assertTrue("seq cresce", seq > anterior)
            anterior = seq
            assertTrue("t_ms monotônico", o.getLong("t_ms") >= 1000L)
        }
        val rec = JSONObject(linhas[1])
        assertEquals("live_stream_pass_receipt", rec.getString("name"))
        assertEquals(0, rec.getInt("index"))
        assertEquals(1600, rec.getJSONObject("fields").getInt("we"))
        assertEquals(2, rec.getJSONObject("fields").getJSONArray("arr").length())
        assertEquals("evento_vazio", JSONObject(linhas[2]).getString("name"))
    }

    @Test
    fun execucoesDiferentesNaoSeMisturamNoMesmoArquivo() {
        val f1 = File(temp.root, "eventos-live-runA.jsonl")
        val f2 = File(temp.root, "eventos-live-runB.jsonl")
        val a = WhisperAcceptanceEventLog(f1, "runA")
        val b = WhisperAcceptanceEventLog(f2, "runB")
        a.append("evento", 1, "\"x\":1")
        a.append("evento", 2, "\"x\":2")
        b.append("evento", 9, "\"x\":9")
        a.close()
        b.close()
        val la = f1.readLines().filter { it.isNotEmpty() }
        val lb = f2.readLines().filter { it.isNotEmpty() }
        assertEquals(2, la.size)
        assertEquals(1, lb.size)
        assertTrue(la.all { JSONObject(it).getString("run") == "runA" })
        assertTrue(lb.all { JSONObject(it).getString("run") == "runB" })
        assertTrue(la.none { JSONObject(it).getLong("seq") == 3L })
        assertEquals(9, JSONObject(lb[0]).getInt("index"))
    }

    @Test
    fun fragmentoMalformadoNaoProduzLinhaInvalidaNemLanca() {
        val f = File(temp.root, "eventos-live-bad.jsonl")
        val log = WhisperAcceptanceEventLog(f, "bad")
        log.append("quebrado", 0, "\"ws\":1,isto-nao-e-json")
        log.append("depois", 1, "\"ok\":true")
        log.close()
        assertFalse(log.semErroDeSerializacao)
        val linhas = f.readLines().filter { it.isNotEmpty() }
        assertEquals(2, linhas.size)
        val bad = JSONObject(linhas[0])
        assertTrue(bad.get("fields") is JSONObject)
        assertTrue(bad.getJSONObject("fields").optBoolean("_erro_serializacao"))
        assertTrue(JSONObject(linhas[1]).getJSONObject("fields").getBoolean("ok"))
    }

    private class FakeDecoder : WhisperLiveDecoder {
        override val windowRoute = "cpp"
        override val blockRoute = "cpp/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult =
            LiveChunkResult.Success("previa")
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode =
            PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
    }

    private fun waitAte(ms: Long, c: () -> Boolean): Boolean {
        val fim = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < fim) {
            if (c()) return true
            Thread.sleep(3)
        }
        return c()
    }

    @Test(timeout = 25_000)
    fun arquivoDaSessaoRealInteiroEhJsonEstritoEIncluiPassReceipt() {
        val dir = temp.newFolder("sessao-real")
        val f = File(temp.root, "eventos-live-sessao.jsonl")
        val log = WhisperAcceptanceEventLog(f, "sessao-teste")
        val source = OfferPcmSource()
        var ctl: WhisperLiveController? = null
        val clock: () -> Long = { System.nanoTime() / 1_000_000L }
        val session = WhisperLiveSession(
            source = source, lease = null, clock = clock, startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "teste", "cpp", 1, 1, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = dir,
                    decoder = FakeDecoder(),
                    previewBlocksMode = true,
                    event = { name, index, fields -> log.append(name, index, fields) },
                    hooks = hooks,
                    blockReadFailure = { false },
                    shouldCapture = { true },
                    externallyCancelled = { false },
                    preemptNative = null,
                    schedulePreempt = { _, _ -> },
                    streamingFlags = WhisperLiveController.StreamingFlags(),
                    streamingKey = "TESTE",
                    blockStartupError = null,
                    publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                    jobStartedAtMs = clock(),
                ).also { ctl = it }
            },
            closeResources = { },
        )
        session.start()
        try {
            // 2 s de fala sintética no bloco aberto (gera passadas de prévia e recibos).
            val fala = ShortArray(100 * 320) { i ->
                val a = if ((i / 320) % 4 == 3) 100 else 6000
                (if (i % 2 == 0) a else -a).toShort()
            }
            var off = 0
            while (off < fala.size) {
                val n = minOf(320, fala.size - off)
                session.offer(fala.copyOfRange(off, off + n))
                off += n
            }
            assertTrue("prévia executou (gera recibo de passada)", waitAte(5_000) {
                ctl?.previewEngine?.traces()?.isNotEmpty() == true
            })
            session.stop()
            assertTrue("T2", waitAte(8_000) { ctl?.t2 != null })
        } finally {
            session.close()
        }
        log.close()
        assertTrue("nenhum fields malformado na sessão real", log.semErroDeSerializacao)
        val linhas = f.readLines().filter { it.isNotEmpty() }
        assertTrue("houve eventos: ${linhas.size}", linhas.isNotEmpty())
        var receipts = 0
        for (linha in linhas) {
            val o = JSONObject(linha)
            assertEquals("sessao-teste", o.getString("run"))
            assertTrue("fields objeto em ${o.optString("name")}", o.get("fields") is JSONObject)
            if (o.getString("name") == "live_stream_pass_receipt") {
                receipts += 1
                assertTrue("pass receipt é objeto", o.get("fields") is JSONObject)
            }
        }
        assertTrue("a sessão real precisa ter emitido live_stream_pass_receipt", receipts > 0)
        val nomes = linhas.map { JSONObject(it).getString("name") }.toSet()
        assertTrue("tem terminal/preview_final_completo: $nomes",
            nomes.any { it == "preview_final_completo" } && nomes.any { it == "int6c_t2" })
    }
}
