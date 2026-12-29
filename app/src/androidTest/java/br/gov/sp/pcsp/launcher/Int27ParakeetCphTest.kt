package br.gov.sp.pcsp.launcher

import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-27 §3.7 — regressão do Parakeet NPU v81 no CPH2747 pela rota LocalAsr
 * do app de aceite, com o MESMO corpus de 14 sessões da INT-25. Duas passadas
 * (processos novos, força-parada entre elas) provam determinismo; a análise de
 * WER/CER e dos dois números críticos é feita no host contra `corpus.json`.
 */
@RunWith(AndroidJUnit4::class)
class Int27ParakeetCphTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test(timeout = 1_800_000)
    fun parakeet14() {
        check(app.packageName.endsWith(".asracceptance"))
        assertEquals("CPH2747/SM8850", "SM8850", Build.SOC_MODEL)
        val passada = args.getString("passada") ?: "p"
        check(passada.matches(Regex("[a-z0-9_-]+"))) { "passada inválida: $passada" }
        val manifest = LocalAsrHost.manifest(app)
        val installer = LocalAsrHost.installer(app)
        // O bloco compartilhado qualcomm-common nao e um pacote do manifesto;
        // packageInstalled("qualcomm-npu") valida os dois blocos pelo pacote.
        for (id in listOf("qualcomm-npu")) {
            assertTrue("pacote Parakeet $id ausente", installer.packageInstalled(id, manifest))
        }
        assertTrue("QAIRT ausente", QairtDependencyManager.isInstalled(app))
        val runtime = LocalAsrHost.runtime(app)
        val sids = listOf("N1","N2","N3","N4","S1","S2","T1","T2","T3","T4","T5","T6","S1r","S2r")
        val dir = Int27Apoio.dir("recibos/parakeet-$passada").apply { mkdirs() }
        val resumo = JSONObject().put("passada", passada).put("threads", 2).put("backend", "npu")
        val engine = LocalAsrEngines.createQualcomm(app, runtime, "npu", 2)
        val pss = mutableListOf<Int>()
        val parar = AtomicBoolean(false)
        val th = Thread {
            while (!parar.get()) {
                pss.add(Int27Apoio.pssKb())
                SystemClock.sleep(3000)
            }
        }
        val tAntes = Int27Apoio.thermal()
        th.start()
        try {
            for (sid in sids) {
                val f = Int27Apoio.audio(sid)
                val t0 = SystemClock.elapsedRealtime()
                val outcome = engine.transcribe(f, { false }) { p ->
                    Int27Apoio.jsonl("parakeet-$passada-progresso.jsonl",
                        JSONObject().put("sid", sid).put("progresso", p).put("t_ms", SystemClock.elapsedRealtime()))
                }
                val ms = SystemClock.elapsedRealtime() - t0
                File(dir, "$sid.txt").writeText(outcome.text, Charsets.UTF_8)
                Int27Apoio.jsonl("parakeet-$passada.jsonl", JSONObject()
                    .put("sid", sid).put("ms", ms).put("status", outcome.status.name)
                    .put("phase", outcome.phase).put("message", outcome.message)
                    .put("texto_chars", outcome.text.length).put("text_sha256",
                        java.security.MessageDigest.getInstance("SHA-256")
                            .digest(outcome.text.toByteArray()).joinToString("") { "%02x".format(it) })
                    .put("pss_kb", Int27Apoio.pssKb()).put("thermal", Int27Apoio.thermal())
                    .put("bateria_c", Int27Apoio.bateriaTempC()))
                assertEquals("Parakeet falhou em $sid: ${outcome.message}", TranscriptionOutcome.Status.SUCCESS, outcome.status)
                assertTrue("Parakeet vazio em $sid", outcome.text.isNotBlank())
            }
        } finally {
            parar.set(true)
            runCatching { th.join(2000) }
            runCatching { engine.close() }
        }
        resumo.put("sessoes", sids.size).put("pss_pico_kb", pss.maxOrNull() ?: -1)
            .put("thermal_antes", tAntes).put("thermal_depois", Int27Apoio.thermal())
            .put("qairt_htp", runCatching { QairtDependencyManager.htpArchitecture(app) }.getOrDefault("?"))
        Int27Apoio.json("parakeet-$passada-resumo.json", resumo)
    }
}
