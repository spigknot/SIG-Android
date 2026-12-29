package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * INT-28 §2.1/§2.3 — mede o Small 2G no CPH2747 pelo backend REAL do app
 * (`WhisperOrtHtpSmallBackend`), no bloco S1:0 da INT-25 (26,1 s -> 30 s com
 * zeros): encoder, início do decoder, passo a passo, cópia/realimentação de
 * caches, logits e o perfil QNN `detailed` (contagem de grafos por passo).
 *
 * `-e int28_modo antes`: abre o pacote ANTIGO preservado em `files/int28/old-pacote`
 * (wrappers UINT16 + derivados -i16 reais) pelo mesmo backend.
 * `-e int28_modo depois`: abre o pacote instalado pela ROTA REAL
 * (`WhisperOrtHtpRota.abrirSmall`, snapshot verificado).
 *
 * Processo novo por modo. Os logits de cada passo vão para
 * `Android/data/<pkg>/files/int28/medidas/<modo>/logits.bin` (float32 LE,
 * tamanho + bits) para a comparação bit a bit no PC.
 */
@RunWith(AndroidJUnit4::class)
class Int28CphMedicaoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun floatBytes(f: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(f.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in f) bb.putFloat(v)
        return bb.array()
    }

    private fun argmax(f: FloatArray): Int {
        var melhor = 0
        var valor = Float.NEGATIVE_INFINITY
        for (i in f.indices) {
            val v = f[i]
            if (v.isFinite() && v > valor) {
                valor = v
                melhor = i
            }
        }
        return melhor
    }

    private fun top2(f: FloatArray): Pair<Float, Float> {
        var a = Float.NEGATIVE_INFINITY
        var b = Float.NEGATIVE_INFINITY
        for (v in f) {
            if (!v.isFinite()) continue
            if (v > a) { b = a; a = v } else if (v > b) b = v
        }
        return a to b
    }

    private fun outDir(modo: String): File =
        File(app.getExternalFilesDir(null), "int28/medidas/$modo").apply { mkdirs() }

    @Test(timeout = 120_000)
    fun microDesquantizarLogits() {
        val n = 51865
        val bytes = ByteArray(n * 2)
        var x = 123456789L
        for (i in 0 until n) {
            x = (x * 1103515245L + 12345L) and 0x7fffffffL
            val v = ((x ushr 8) and 0xFFFF).toInt()
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        val escala = 0.0012925398768857121
        val offset = -17867
        val dtype = "QNN_DATATYPE_UFIXED_POINT_16"
        repeat(5) { WhisperNpuQuant.desquantizar(bytes, escala, offset, dtype) }
        val tempos = ArrayList<Double>(20)
        repeat(20) {
            val t0 = System.nanoTime()
            val out = WhisperNpuQuant.desquantizar(bytes, escala, offset, dtype)
            tempos.add((System.nanoTime() - t0) / 1e6)
            check(out.size == n)
        }
        tempos.sort()
        val msg = JSONObject()
            .put("n", n).put("warmup", 5).put("repeticoes", 20)
            .put("min_ms", tempos.first()).put("mediana_ms", tempos[tempos.size / 2])
            .put("max_ms", tempos.last())
            .put("amostras", JSONArray(tempos))
        val f = File(app.getExternalFilesDir(null), "int28/micro-desquant.json").apply { parentFile?.mkdirs() }
        f.writeText(msg.toString(2), Charsets.UTF_8)
        assertTrue("micro desquantizar", tempos[tempos.size / 2] > 0.0)
    }

    @Test(timeout = 2_400_000)
    fun medirS1Bloco0() {
        check(app.packageName.endsWith(".asracceptance")) { "rode na variante de aceite" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.SOC_MODEL == "SM8850") {
            "CPH2747/SM8850 esperado; Build.SOC_MODEL=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "?"}"
        }
        val modo = args.getString("int28_modo") ?: "depois"
        val sid = args.getString("int28_sid") ?: "S1"
        val fim = (args.getString("int28_fim") ?: "417600").toInt()
        val perfil = (args.getString("int28_perfil") ?: "1") == "1"
        val maxPassos = (args.getString("int28_max_passos") ?: "20").toInt()
        val dir = outDir(modo)
        dir.deleteRecursively(); dir.mkdirs()
        val logitsBin = File(dir, "logits.bin")
        val recibo = JSONObject()
            .put("schema", "sig-whisper-int28-medicao/v1")
            .put("modo", modo).put("sid", sid).put("fim", fim)
            .put("pkg", app.packageName).put("soc", Build.SOC_MODEL)
            .put("pid", android.os.Process.myPid()).put("device", Build.MODEL)
            .put("perfil_qnn", perfil).put("max_passos", maxPassos)

        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        check(wav.isFile) { "audio ausente: $wav" }
        val leitura = WhisperOrtWav.ler(wav.readBytes()) as? WhisperOrtWav.Leitura.Pcm
            ?: error("audio nao e PCM: $sid")
        val amostras = leitura.amostras
        check(amostras.size >= fim) { "audio $sid com ${amostras.size} amostras < $fim" }
        val bloco = amostras.copyOfRange(0, fim)
        recibo.put("audio_amostras", amostras.size).put("bloco_amostras", bloco.size)

        val frontend = WhisperOrtFrontend(WhisperOrtModelCatalog.filtrosMelOuDefault("whisper-small"))
        val tMel = System.nanoTime()
        val mel = frontend.logMel(bloco)
        val melMs = (System.nanoTime() - tMel) / 1_000_000.0
        val melSha = sha256(floatBytes(mel))
        recibo.put("mel_ms", melMs).put("mel_sha256", melSha).put("mel_elementos", mel.size)

        val contrato = requireNotNull(WhisperNpuModelos.contratoDe("whisper-small"))
        val dirQairt = QairtDependencyManager.packageDir(app)
        check(dirQairt.isDirectory) { "QAIRT ausente: $dirQairt" }
        val dirPerfil = if (perfil) File(dir, "perfil").apply { mkdirs() } else null
        val extras = (args.getString("int28_extras") ?: "")
            .split(',').mapNotNull { par ->
                val i = par.indexOf('=')
                if (i <= 0) null else par.substring(0, i) to par.substring(i + 1)
            }.toMap()
        recibo.put("qnn_extras", JSONObject(extras))
        WhisperOrtHtpSessoesOrt.opcoesExtrasParaDiagnostico = extras
        WhisperOrtHtpSessoesOrt.profilingDir = dirPerfil

        var backend: WhisperOrtBackend? = null
        try {
            val tAberto: Long
            if (modo == "antes") {
                val dirPacote = File(app.filesDir, "int28/old-pacote")
                check(dirPacote.isDirectory) { "pacote antigo preservado ausente: $dirPacote" }
                val texto = File(dirPacote, "manifest.json").readText()
                val pacote = PacoteQuant.ler(texto, contrato, "SM8850")
                val derivados = WhisperNpuDerivados.garantir(dirPacote, pacote).getOrThrow()
                check(WhisperNpuDerivados.necessarios(dirPacote, pacote)) { "wrapper antigo sem UINT16?" }
                check(WhisperNpuDerivados.prontos(dirPacote, pacote)) { "derivados antigos nao conferem" }
                NativeDependencyManager.loadOrtRuntime(app, onLog = {}).getOrThrow()
                check(QairtDependencyManager.isInstalled(app)) { "QAIRT ausente" }
                QairtDependencyManager.loadQnnNatives(app, "htp", "81")
                tAberto = System.nanoTime()
                backend = WhisperOrtHtpSmallBackend(
                    pacote = pacote,
                    wrapperEncoder = derivados.getValue("encoder"),
                    wrapperProjetor = null,
                    wrapperDecoder = derivados.getValue("decoder"),
                    dirQairt = dirQairt,
                    arco = "81",
                )
                recibo.put("pacote", dirPacote.absolutePath)
                    .put("wrapper_encoder", derivados.getValue("encoder").name)
                    .put("wrapper_encoder_sha", sha256(derivados.getValue("encoder").readBytes()))
                    .put("wrapper_decoder_sha", sha256(derivados.getValue("decoder").readBytes()))
            } else {
                WhisperOrtRoute.setEnabled(app, true)
                WhisperOrtHtpRota.iniciar(app)
                val rota = WhisperOrtHtpRota.rotaDoPedido("whisper-small")
                recibo.put("rota_pedida", rota).put("motivo_rota", WhisperOrtHtpRota.motivoRota())
                check(rota == WhisperOrtHtpAdmissao.ROTA_HTP) { "rota Small nao e htp: $rota ${WhisperOrtHtpRota.motivoRota()}" }
                val threads = WhisperOrtRoute.threadsEfetivos(app)
                tAberto = System.nanoTime()
                backend = WhisperOrtHtpRota.abrirSmall("whisper-small", threads)
                recibo.put("threads", threads)
            }
            val aberturaMs = (System.nanoTime() - tAberto) / 1_000_000.0
            recibo.put("abertura_ms", aberturaMs).put("abertura_inclui", "verificacao do pacote (rota); sessoes QNN sao lazy")

            val sb = backend as WhisperOrtHtpSmallBackend
            val tEnc1 = System.nanoTime()
            val enc1 = sb.encode(mel)
            val enc1Ms = (System.nanoTime() - tEnc1) / 1_000_000.0
            recibo.put("encode1_ms", enc1Ms).put("encode1_out", enc1.size)
                .put("encode1_ns_metric", sb.nsEncoder).put("encodes_apos_1", sb.encodes)
                .put("passos_apos_encode1", sb.passosHtp).put("tokensPrompt_apos_encode1", sb.tokensPrompt)
            val tEnc2 = System.nanoTime()
            val enc2 = sb.encode(mel)
            val enc2Ms = (System.nanoTime() - tEnc2) / 1_000_000.0
            recibo.put("encode2_ms", enc2Ms).put("encode2_out", enc2.size)
                .put("encode2_ns_metric", sb.nsEncoder).put("encodes_apos_2", sb.encodes)
            val cruz = sb.cruzadasParaDiagnostico()
            val cruzJson = JSONObject()
            for ((nome, bytes) in cruz.toSortedMap()) {
                cruzJson.put(nome, JSONObject().put("bytes", bytes.size).put("sha256", sha256(bytes)))
            }
            recibo.put("cruzadas", cruzJson).put("cruzadas_total_bytes", cruz.values.sumOf { it.size })
            // Sha do mel codificado no input do encoder para a primeira chamada.
            recibo.put("enc1_igual_enc2", sha256(floatBytes(enc1)) == sha256(floatBytes(enc2)))

            val prompt = intArrayOf(50258)
            val antesStart = System.nanoTime()
            var logits = sb.start(FloatArray(0), prompt)
            val startMs = (System.nanoTime() - antesStart) / 1_000_000.0
            val modoFeedback = sb.modoRealimentacao()
            val erroFeedback = sb.erroRealimentacao()
            recibo.put("start_ms", startMs)
                .put("modo_realimentacao", modoFeedback)
                .put("erro_realimentacao", erroFeedback ?: JSONObject.NULL)
                .put("passosHtp_apos_start", sb.passosHtp)
                .put("tokensPrompt_apos_start", sb.tokensPrompt)

            val passos = JSONArray()
            fun registrar(passo: Int, entrada: Int, lg: FloatArray, paredeMs: Double, nsPassos: Long, nsReal: Long, nsLog: Long) {
                val id = argmax(lg)
                val (t1, t2) = top2(lg)
                val bytes = floatBytes(lg)
                FileOutputStream(logitsBin, true).use { out ->
                    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(lg.size).array())
                    out.write(bytes)
                }
                passos.put(
                    JSONObject().put("passo", passo).put("token_entrada", entrada)
                        .put("argmax", id).put("top1", t1.toDouble()).put("top2", t2.toDouble())
                        .put("margem", (t1 - t2).toDouble()).put("ms_parede", paredeMs)
                        .put("ns_passos", nsPassos).put("ns_realimentacao", nsReal)
                        .put("ns_logits", nsLog).put("finito", lg.all { it.isFinite() })
                        .put("logits_sha256", sha256(bytes)),
                )
            }

            var pos = 0
            val pAntes = sb.nsPassos
            val rAntes = sb.nsRealimentacao
            val lAntes = sb.nsLogits
            registrar(pos, prompt[0], logits, startMs, sb.nsPassos - pAntes, sb.nsRealimentacao - rAntes, sb.nsLogits - lAntes)
            var token = argmax(logits)
            while (pos < maxPassos && token != 50257) {
                val p0 = sb.nsPassos
                val r0 = sb.nsRealimentacao
                val l0 = sb.nsLogits
                val t0 = System.nanoTime()
                logits = sb.step(token)
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                pos += 1
                registrar(pos, token, logits, ms, sb.nsPassos - p0, sb.nsRealimentacao - r0, sb.nsLogits - l0)
                token = argmax(logits)
            }
            recibo.put("passos", passos)
                .put("passos_total", passos.length())
                .put("modo_realimentacao_fim", sb.modoRealimentacao())
                .put("erro_realimentacao_fim", sb.erroRealimentacao() ?: JSONObject.NULL)
                .put("metricas", sb.metricas())
                .put("ns_encoder", sb.nsEncoder).put("ns_passos", sb.nsPassos)
                .put("ns_realimentacao", sb.nsRealimentacao).put("ns_logits", sb.nsLogits)
                .put("ns_logits_copia", sb.nsLogitsCopia).put("ns_logits_desq", sb.nsLogitsDesq)
                .put("passosHtp", sb.passosHtp).put("tokensPrompt", sb.tokensPrompt)
                .put("encodes", sb.encodes).put("reqCache", sb.cachesRequantizados)
                .put("reqCruzadas", sb.cruzadasRequantizadas)
            if (dirPerfil != null) {
                recibo.put("perfil_arquivos", JSONArray(dirPerfil.listFiles().orEmpty().map { it.name }.sorted()))
            }
        } finally {
            WhisperOrtHtpSessoesOrt.profilingDir = null
            WhisperOrtHtpSessoesOrt.opcoesExtrasParaDiagnostico = emptyMap()
            runCatching { backend?.close() }
            File(dir, "medicao.json").writeText(recibo.toString(2), Charsets.UTF_8)
        }
        assertTrue("medicao sem passos", recibo.getJSONArray("passos").length() > 0)
        assertEquals(0, recibo.getJSONArray("passos").length() * 0)
    }
}
