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

/**
 * INT-28 §3 — diagnóstico da omissão do Turbo em T6 (perto de 29,5 s).
 *
 * Reproduz o caminho REAL do arquivo (mesmos passos de `WhisperOfflineEngines.openOrt`:
 * pacote ORT por versão, tokenizer, política com timestamps, produtor do
 * produto, rota HTP admitida e snapshot NPU) e grava o transcript COMPLETO:
 * por janela, tokens gerados, timestamps (absolutos/relativos), segmentos
 * fechados, cauda pendente, seek e a regra de `join`. Texto + metadados vão
 * para `Android/data/<pkg>/files/int28/turbo-t6/`.
 */
@RunWith(AndroidJUnit4::class)
class Int28TurboT6DiagTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext

    private fun ts(id: Int, noTs: Int, vocab: Int): Boolean =
        WhisperOrtSegments.isTimestamp(id, noTs, vocab)

    private fun segundos(id: Int, noTs: Int): Double = WhisperOrtSegments.seconds(id, noTs)

    @Test(timeout = 1_200_000)
    fun diagnosticarTurboT6() {
        check(app.packageName.endsWith(".asracceptance")) { "rode na variante de aceite" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.SOC_MODEL == "SM8850") {
            "CPH2747/SM8850 esperado"
        }
        val sid = InstrumentationRegistry.getArguments().getString("int28_sid") ?: "T6"
        val modeloId = InstrumentationRegistry.getArguments().getString("int28_modelo") ?: WhisperLocalModel.V3TURBO.offlineId
        val modelo = requireNotNull(WhisperLocalCatalog.modelFor(modeloId)) { "modelo desconhecido: $modeloId" }
        val saida = File(app.getExternalFilesDir(null), "int28/diag-$modeloId-$sid").apply { mkdirs() }
        saida.listFiles()?.forEach { it.delete() }

        WhisperOrtRoute.setEnabled(app, true)
        WhisperOrtHtpRota.iniciar(app)
        val ids = WhisperOrtModelCatalog.taskIdsPara(modelo.ortModel)
        val prompt = WhisperOrtPrompt.forLanguageWithTimestamps("pt", ids.transcribe)
            ?: error("prompt sem timestamps para pt")
        val root = File(app.filesDir, "ort-model")
        val opened = WhisperOrtPackageInstaller.openVersion(
            root,
            WhisperOrtModelCatalog.identity(modelo.ortModel),
            WhisperOrtModelCatalog.conjuntoPara(modelo.ortModel),
        )
        val pkg = (opened as? WhisperOrtPackageInstaller.Outcome.Ready)?.validated
            ?: error("pacote ORT Turbo indisponivel: $opened")
        try {
            val hardware = WhisperSelectors.Hardware.NPU
            val rota = WhisperOrtRoute.rotaParaModelo(modelo.ortModel, hardware)
            assertEquals("rota Turbo", WhisperOrtHtpAdmissao.ROTA_HTP, rota)
            val identity = WhisperOrtHtpRota.identidadeNpu(modelo.ortModel).orEmpty()
            val snapshot = WhisperOrtHtpRota.snapshotDoModelo(modelo.ortModel)
            val config = WhisperOrtGenerationConfig.parse(pkg.generationConfig.readText(Charsets.UTF_8))
            val vocab = JSONObject(pkg.vocab.readText(Charsets.UTF_8))
            val mapa = HashMap<String, Int>(vocab.length())
            for (key in vocab.keys()) mapa[key] = vocab.getInt(key)
            val tokenizer = WhisperOrtTokenizer.fromVocab(
                mapa, WhisperOrtModelCatalog.especiaisPara(modelo.ortModel),
            )
            val policy = WhisperOrtGenerationPolicy(
                prompt = prompt,
                config = config,
                timestampMode = true,
                transcribeTokenId = ids.transcribe,
                translateTokenId = ids.translate,
                noTimestampsTokenId = ids.noTimestamps,
            )
            val wav = File(app.filesDir, "int27/audio/$sid.wav")
            check(wav.isFile) { "audio ausente: $wav" }
            val leitura = WhisperOrtWav.ler(wav.readBytes()) as? WhisperOrtWav.Leitura.Pcm
                ?: error("audio nao e PCM: $sid")
            val producer = WhisperOrtRoute.criarProdutorParaArquivo(tokenizer)
            val request = WhisperOrtTranscriptionProducer.Request(
                jobId = "int28-turbo-$sid",
                attempt = 1L,
                pcm = leitura.amostras,
                policy = policy,
                threads = WhisperOrtRoute.threadsEfetivos(app),
                isCancelled = { false },
                onPartialText = null,
                rota = rota,
                identidadeNpu = identity,
                snapshotNpu = snapshot,
                aoVivo = false,
                permitirReplayCpuPorFalhaHtp = false,
                permitirReplayCpuPorReplanejado = false,
            )
            val t0 = System.nanoTime()
            val outcome = producer.transcribe(pkg, request)
            val paredeMs = (System.nanoTime() - t0) / 1_000_000.0
            val recibo = JSONObject()
                .put("schema", "sig-whisper-int28-diag/v1").put("modelo", modeloId)
                .put("sid", sid).put("pid", android.os.Process.myPid())
                .put("soc", Build.SOC_MODEL).put("rota", rota)
                .put("identity", identity).put("paredeMs", paredeMs)
                .put("outcome_classe", outcome.javaClass.simpleName)
            if (outcome is WhisperOrtTranscriptionProducer.Outcome.Done) {
                val tx = outcome.transcript
                recibo.put("outcome", tx.outcome.name).put("stop", tx.stop.name)
                    .put("totalMillis", tx.totalMillis).put("audioMillis", tx.audioMillis)
                    .put("error", tx.error ?: JSONObject.NULL)
                    .put("rotaEfetiva", outcome.rotaEfetiva)
                    .put("replay", outcome.replay ?: JSONObject.NULL)
                    .put("texto_final", tx.text)
                val janelas = JSONArray()
                val noTs = policy.config.noTimestampsTokenId
                val vocabSize = tokenizer.vocabSize
                for ((indice, w) in tx.windows.withIndex()) {
                    val j = JSONObject()
                        .put("indice", indice)
                        .put("offsetSamples", w.window.offsetSamples)
                        .put("usableSamples", w.window.usableSamples)
                        .put("offsetSeconds", w.window.offsetSamples.toDouble() / WhisperOrtFrontend.SAMPLE_RATE)
                        .put("usableSeconds", w.window.usableSamples.toDouble() / WhisperOrtFrontend.SAMPLE_RATE)
                        .put("generation_text", w.generation.text)
                        .put("stop_reason", w.generation.stopReason.name)
                    val toks = w.generation.tokens
                    j.put("tokens", JSONArray(toks.toList()))
                    val det = JSONArray()
                    for ((i, id) in toks.withIndex()) {
                        val d = JSONObject().put("i", i).put("id", id)
                        if (ts(id, noTs, vocabSize)) {
                            d.put("timestamp_rel_s", segundos(id, noTs))
                            d.put("timestamp_abs_s",
                                w.window.offsetSamples.toDouble() / WhisperOrtFrontend.SAMPLE_RATE +
                                    segundos(id, noTs))
                        } else {
                            d.put("texto", tokenizer.decode(intArrayOf(id)))
                        }
                        det.put(d)
                    }
                    j.put("tokens_detalhe", det)
                    val r = w.retrieval
                    if (r != null) {
                        val segs = JSONArray()
                        for (s in r.segments) {
                            segs.put(
                                JSONObject().put("startSeconds", s.startSeconds)
                                    .put("endSeconds", s.endSeconds).put("text", s.text),
                            )
                        }
                        j.put("retrieval_segments", segs)
                            .put("retrieval_pendingText", r.pendingText)
                            .put("retrieval_seekSeconds", r.seekSeconds)
                            .put("retrieval_pendingFromSeconds", r.pendingFromSeconds)
                            .put("retrieval_singleTimestampEnding", r.singleTimestampEnding)
                            .put("retrieval_closedBoundaries", r.closedBoundaries)
                    }
                    janelas.put(j)
                }
                recibo.put("janelas", janelas)
            }
            File(saida, "diagnostico-$modeloId-$sid.json").writeText(recibo.toString(2), Charsets.UTF_8)
            assertTrue("diagnostico gravado", File(saida, "diagnostico-$modeloId-$sid.json").length() > 10)
        } finally {
            runCatching { pkg.close() }
        }
    }
}
