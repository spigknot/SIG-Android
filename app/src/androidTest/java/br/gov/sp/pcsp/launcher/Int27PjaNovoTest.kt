package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-27 §4/§2.1 — prova no PJA110, depois de atualizar do APK base para o APK
 * novo sem apagar dados, que a contagem de falhas gravada pela base no formato
 * de 4 campos/SHA inteiro (`modelo|SoC|vversão|sha64`) foi mantida pela chave
 * nova com variante, sem ressuscitar pela abreviada nem somar contagens.
 */
@RunWith(AndroidJUnit4::class)
class Int27PjaNovoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext

    @Test(timeout = 900_000)
    fun migracaoContagemAntigaPreservada() {
        check(app.packageName.endsWith(".asracceptance"))
        assertEquals("PJA110/SM8550", "SM8550", Build.SOC_MODEL)
        val prefs = app.getSharedPreferences("whisper_ort_htp", Context.MODE_PRIVATE)
        val sha = WhisperNpuModelos.TURBO.zipSha256
        val nova = requireNotNull(WhisperNpuSnapshot.IdentidadeArtefato.de(
            "whisper-large-v3-turbo", "3", sha, "SM8550",
        )).chave
        val antiga = "whisper-large-v3-turbo|SM8550|v3|$sha"
        val curta = "whisper-large-v3-turbo|SM8550|v3|${sha.take(12)}"
        val rec = JSONObject().put("identidade_nova", nova).put("chave_antiga", antiga)
            .put("chave_curta", curta)
        assertEquals("chave antiga intacta antes", 3, prefs.getInt("falhas:$antiga", -999))
        assertEquals("chave abreviada intacta antes", 1, prefs.getInt("falhas:$curta", -999))
        assertTrue("chave nova ainda não existia", !prefs.contains("falhas:$nova"))
        rec.put("antes", JSONObject().put("antiga", prefs.getInt("falhas:$antiga", -999))
            .put("curta", prefs.getInt("falhas:$curta", -999)))
        WhisperOrtHtpRota.iniciar(app)
        var rota = ""
        Int27Apoio.aguardar("migração desliga a NPU por 3 falhas (rota CPU)", 120_000) {
            rota = WhisperOrtHtpRota.rotaDoPedido("whisper-large-v3-turbo")
            rota == "cpu"
        }
        val migrada = prefs.getInt("falhas:$nova", -999)
        assertEquals("contagem antiga de 3 preservada na chave nova", 3, migrada)
        assertEquals("curta de 1 não sobrescreve", 1, prefs.getInt("falhas:$curta", -999))
        rec.put("depois", JSONObject().put("nova", migrada).put("curta", prefs.getInt("falhas:$curta", -999))
            .put("antiga", prefs.getInt("falhas:$antiga", -999)).put("rota", rota)
            .put("motivo", WhisperOrtHtpRota.motivoRota()))
        // Devolve a NPU ao uso normal da regressão: sucesso zera a chave nova;
        // a antiga permanece, mas a chave nova (zero) prevalece.
        WhisperOrtHtpRota.registrarSucesso(nova)
        assertEquals("chave nova zerada", 0, prefs.getInt("falhas:$nova", -999))
        // registrarSucesso usa apply(); o fim imediato do processo de
        // instrumentacao pode matar a thread de gravacao antes do flush e a
        // proxima passada releria 3. commit() sela o MESMO valor zero em disco
        // para provar a persistencia entre processos.
        assertTrue("zero da chave nova precisa persistir",
            prefs.edit().putInt("falhas:$nova", 0).commit())
        assertTrue("antiga preservada como registro", prefs.getInt("falhas:$antiga", -999) == 3)
        Int27Apoio.json("pja-migracao-contagem-antiga.json", rec)
    }
}
