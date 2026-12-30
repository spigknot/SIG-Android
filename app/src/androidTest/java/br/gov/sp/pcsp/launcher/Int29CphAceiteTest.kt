package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-29 §2.4 — aceite no CPH2747 (SM8850, HTP v81) depois da correção da
 * conferência na tela: recusa SHA com tela e estado em segundo plano, S1 em
 * Small e Turbo pelo lote, e N1 ao vivo no Small. Os textos são comparados no
 * PC contra os da INT-28.
 */
@RunWith(AndroidJUnit4::class)
class Int29CphAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext

    private fun checkSoc() {
        check(app.packageName.endsWith(".asracceptance")) {
            "rode com -PlocalAsrAcceptance=true: ${app.packageName}"
        }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "SOC_MODEL exige API 31+" }
        assertEquals("CPH2747/SM8850", "SM8850", Build.SOC_MODEL)
    }

    private fun recibo(nome: String, obj: JSONObject) {
        val arquivo = if (nome.endsWith(".json")) nome else "$nome.json"
        val f = File(app.filesDir, "int29/recibos/$arquivo")
        f.parentFile?.mkdirs()
        f.writeText(obj.toString(2), Charsets.UTF_8)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String = sha256(file.readBytes())

    private fun copiarTexto(texto: String, dest: File) {
        dest.parentFile?.mkdirs()
        dest.writeText(texto, Charsets.UTF_8)
    }

    private fun snap(nome: String): String {
        val ext = File(app.getExternalFilesDir(null), "int29-capturas/$nome.png")
        ext.parentFile?.mkdirs()
        runCatching { Int28Apoio.device.takeScreenshot(ext) }
        val dst = File(app.filesDir, "int29/capturas/$nome.png")
        dst.parentFile?.mkdirs()
        if (ext.isFile) ext.copyTo(dst, overwrite = true)
        return dst.absolutePath
    }

    private fun routeNames(a: WhisperLocalModelActivity): List<String> {
        var names = emptyList<String>()
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            names = (0 until c.childCount).map {
                c.getChildAt(it).findViewById<TextView>(R.id.route_name)?.text?.toString().orEmpty()
            }
        }
        return names
    }

    private fun rowTexts(a: WhisperLocalModelActivity, name: String): JSONObject {
        val o = JSONObject()
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            var r: View? = null
            for (i in 0 until c.childCount) {
                val x = c.getChildAt(i)
                if (x.findViewById<TextView>(R.id.route_name)?.text?.toString() == name) { r = x; break }
            }
            o.put("estado", r?.findViewById<TextView>(R.id.route_state)?.text?.toString().orEmpty())
            o.put("motivo", r?.findViewById<TextView>(R.id.route_reason)?.text?.toString().orEmpty())
        }
        return o
    }

    private fun openDetail(model: WhisperLocalModel): WhisperLocalModelActivity {
        val i = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, model.offlineId)
        val a = inst.startActivitySync(i) as WhisperLocalModelActivity
        Int28Apoio.aguardar("tela de rotas de ${model.key}", 180_000) {
            Int28Apoio.dismissNative()
            routeNames(a).isNotEmpty()
        }
        return a
    }

    private fun routeActionDisponivel(a: WhisperLocalModelActivity, rota: String, acao: String): Boolean {
        var ok = false
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            for (i in 0 until c.childCount) {
                val r = c.getChildAt(i)
                if (r.findViewById<TextView>(R.id.route_name)?.text?.toString() != rota) continue
                val acts = r.findViewById<LinearLayout>(R.id.route_actions)
                for (j in 0 until acts.childCount) {
                    val b = acts.getChildAt(j) as? Button ?: continue
                    if (b.text?.toString() == acao && b.isEnabled) ok = true
                }
            }
        }
        return ok
    }

    private fun clicarAcaoDaRota(a: WhisperLocalModelActivity, rota: String, acao: String): Boolean {
        var clicou = false
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            for (i in 0 until c.childCount) {
                val r = c.getChildAt(i)
                if (r.findViewById<TextView>(R.id.route_name)?.text?.toString() != rota) continue
                val acts = r.findViewById<LinearLayout>(R.id.route_actions)
                for (j in 0 until acts.childCount) {
                    val b = acts.getChildAt(j) as? Button ?: continue
                    if (b.text?.toString() == acao && b.isEnabled) clicou = b.performClick()
                }
            }
        }
        return clicou
    }

    @Test(timeout = 1_800_000)
    fun recusaShaSmallComTelaESegundoPlano() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val recibo = JSONObject()
        val contrato = requireNotNull(WhisperNpuModelos.contratoDe(WhisperLocalModel.SMALL.ortModel))
        val dir = requireNotNull(WhisperNpuFloatPacotes.dirDoModelo(app, contrato.id, "SM8850"))
        val encoder = File(dir, "encoder_qairt_context.bin")
        val original = encoder.readBytes()
        var a: WhisperLocalModelActivity? = null
        val chaveNpu = "${WhisperPackageKind.NPU_MODEL.id}:${WhisperLocalModel.SMALL.ortModel}"
        try {
            val bytes = original.copyOf()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x33).toByte()
            encoder.writeBytes(bytes)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            val rapido = WhisperNpuFloatPacotes.prontoRapido(app, contrato.id, "SM8850")
            assertTrue("conferência rápida não vê byte trocado de mesmo tamanho", rapido)
            assertNull("o memo tem de começar vazio", WhisperNpuFloatPacotes.estadoJaVerificado(app, contrato.id, "SM8850"))

            val t0 = SystemClock.elapsedRealtime()
            var facts: WhisperRouteFacts? = null
            inst.runOnMainSync {
                facts = WhisperLocalRouteFacts.collectTela(app, WhisperLocalModel.SMALL)
            }
            val primeiraMs = SystemClock.elapsedRealtime() - t0
            assertEquals(
                "sem resultado completo a tela usa a conferência rápida (ainda não sabia do byte trocado)",
                WhisperPackageState.PRESENTE, facts?.packageStates?.get(chaveNpu),
            )

            var estadoBg: WhisperNpuFloatPacotes.Estado? = null
            val tBg = SystemClock.elapsedRealtime()
            Int28Apoio.aguardar("verificação completa em segundo plano marca SHA inválido", 180_000) {
                estadoBg = WhisperNpuFloatPacotes.estadoJaVerificado(app, contrato.id, "SM8850")
                estadoBg is WhisperNpuFloatPacotes.Estado.Invalido &&
                    estadoBg.toString().contains("sha")
            }
            val bgMs = SystemClock.elapsedRealtime() - tBg
            assertTrue(rapido && WhisperNpuFloatPacotes.prontoRapido(app, contrato.id, "SM8850"))

            val t1 = SystemClock.elapsedRealtime()
            var depoisBg: WhisperRouteFacts? = null
            inst.runOnMainSync {
                depoisBg = WhisperLocalRouteFacts.collectTela(app, WhisperLocalModel.SMALL)
            }
            val depoisBgMs = SystemClock.elapsedRealtime() - t1
            assertEquals(
                "depois da verificação completa em segundo plano, o pacote reprovado continua corrompido na tela",
                WhisperPackageState.CORROMPIDO, depoisBg?.packageStates?.get(chaveNpu),
            )

            // A abertura da NPU continua exigindo SHA completo: zera o memo e a
            // admissão do modelo precisa rehashar e recusar, mesmo com a tela já aberta.
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            assertNull(WhisperNpuFloatPacotes.estadoJaVerificado(app, contrato.id, "SM8850"))
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            WhisperOrtHtpRota.iniciar(app)
            val rotaSemCache = WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel)
            val motivoSemCache = WhisperOrtHtpRota.motivoRota()
            val estadoDepoisRota = WhisperNpuFloatPacotes.estadoJaVerificado(app, contrato.id, "SM8850")
            assertEquals("abertura sem cache tem de exigir SHA e cair para CPU", "cpu", rotaSemCache)
            assertTrue("motivo da rota: $motivoSemCache", motivoSemCache.isNotBlank())
            assertTrue("rota recusada pelo SHA: $estadoDepoisRota",
                estadoDepoisRota is WhisperNpuFloatPacotes.Estado.Invalido)

            // A tela de detalhe mostra o motivo.
            LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_NPU.id)
            a = openDetail(WhisperLocalModel.SMALL)
            var ui = JSONObject()
            Int28Apoio.aguardar("linha NPU do Small como corrompida na tela", 120_000) {
                ui = rowTexts(a!!, "NPU (Onnx RT)")
                ui.optString("estado").isNotBlank() && ui.optString("estado") != "Pronta" &&
                    ui.optString("motivo").isNotBlank()
            }
            val png = snap("recusa-sha-small-tela-int29")
            recibo.put("pkg", app.packageName).put("pid", android.os.Process.myPid())
                .put("soc", Build.SOC_MODEL).put("modelo", Build.MODEL)
                .put("estado_inicial_tela", facts?.packageStates?.get(chaveNpu)?.name)
                .put("primeira_coleta_tela_ms", primeiraMs)
                .put("conferencia_rapida_ok_apesar_do_byte", rapido)
                .put("estado_segundo_plano", estadoBg.toString())
                .put("tempo_ate_estado_segundo_plano_ms", bgMs)
                .put("segunda_coleta_tela", depoisBg?.packageStates?.get(chaveNpu)?.name)
                .put("segunda_coleta_tela_ms", depoisBgMs)
                .put("rota_abertura_sem_cache", rotaSemCache)
                .put("motivo_abertura_sem_cache", motivoSemCache)
                .put("estado_apos_rota_sem_cache", estadoDepoisRota.toString())
                .put("ui_estado", ui.optString("estado")).put("ui_motivo", ui.optString("motivo"))
                .put("captura", png)
        } finally {
            runCatching { a?.let { x -> inst.runOnMainSync { x.finish() } } }
            encoder.writeBytes(original)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            WhisperOrtHtpRota.iniciar(app)
            val voltou = runCatching {
                Int28Apoio.aguardar("restauração HTP do Small após SHA", 180_000) {
                    WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel) == "htp"
                }
                true
            }.getOrDefault(false)
            recibo.put("restaurado_htp", voltou)
            // O teste termina com o arquivo restaurado mesmo se algo acima falhou;
            // o recibo de falha não é gravado como sucesso pelo JUnit.
            runCatching { recibo("recusa-sha-small-tela-segundo-plano.json", recibo) }
            for (p in prefs.reversed()) p.restore()
        }
        recibo("recusa-sha-small-tela-segundo-plano.json", recibo)
    }

    @Test(timeout = 2_400_000)
    fun arquivoS1SmallETurbo() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val recibo = JSONObject().put("pkg", app.packageName)
            .put("pid", android.os.Process.myPid()).put("soc", Build.SOC_MODEL)
        try {
            WhisperOrtRoute.setEnabled(app, true)
            for (model in listOf(WhisperLocalModel.SMALL, WhisperLocalModel.V3TURBO)) {
                LocalAsrSettings.setStreamId(model.streamId)
                LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
                LocalAsrSettings.selectWhisperEmulated(true)
                val tag = "int29-${model.key}-s1"
                val lote = Int28Apoio.rodarLote(tag, listOf(model.offlineId), listOf("S1"), 1_200_000)
                assertEquals("1 modelo × S1 -> 1 texto (${model.key})", 1, lote.textos.size)
                val texto = lote.textos.entries.single()
                assertTrue("texto vazio em S1/${model.key}", texto.value.isNotBlank())
                assertTrue("lote S1/${model.key} não concluiu: ${lote.status}",
                    lote.status.contains("Lote concluído"))
                val diretorioLote = File(app.filesDir, "int28/recibos/lotes/$tag")
                val arquivoTexto = File(diretorioLote, "textos/${texto.key}")
                assertTrue("texto do lote ausente: $arquivoTexto", arquivoTexto.isFile)
                val dst = File(app.filesDir, "int29/recibos/arquivo-${model.key}-s1/texto.txt")
                dst.parentFile?.mkdirs()
                arquivoTexto.copyTo(dst, overwrite = true)
                recibo.put(model.key, JSONObject()
                    .put("sid", "S1").put("model_id", model.offlineId)
                    .put("texto_arquivo", texto.key).put("bytes", dst.length())
                    .put("chars", texto.value.length).put("sha256", sha256(dst))
                    .put("ms", lote.duracaoMs).put("status", lote.status)
                    .put("thermal_antes", lote.thermalAntes).put("thermal_depois", lote.thermalDepois))
            }
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        recibo("arquivo-s1-small-turbo.json", recibo)
    }

    /**
     * INT-29 §4.4 — remove SÓ o pacote SM8850 de Tiny e Small (os diretórios
     * exatos), depois usa o BOTÃO NORMAL "Instalar" da tela de detalhe, que
     * baixa do R2 público e valida bytes/SHA; por fim transcreve S1 pelo lote
     * e compara o texto com o aceito na INT-28.
     */
    @Test(timeout = 3_000_000)
    fun telaInstalaDaUrlPublicaTinyESmall() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val recibo = JSONObject().put("pkg", app.packageName)
            .put("pid", android.os.Process.myPid()).put("soc", Build.SOC_MODEL)
            .put("fonte_publica", WhisperNpuModelos.BASE_R2)
        val esperadosS1 = mapOf(
            WhisperLocalModel.TINY to "d2119618044ff347ecd84df0c356da97da373f6cad1f806fef81cb5365825c8e",
            WhisperLocalModel.SMALL to "5edcde453fbb6ec96ec983e1456ccd9f61d626aeb1ec42baaeee60e1d513462e",
        )
        try {
            WhisperOrtRoute.setEnabled(app, true)
            for (model in listOf(WhisperLocalModel.TINY, WhisperLocalModel.SMALL)) {
                val contrato = requireNotNull(WhisperNpuModelos.contratoDe(model.ortModel))
                val dir = requireNotNull(WhisperNpuFloatPacotes.dirDoModelo(app, contrato.id, "SM8850"))
                val caminho = dir.canonicalPath
                val raiz = app.noBackupFilesDir.canonicalPath + File.separator
                check(caminho.startsWith(raiz + "whisper-npu-") &&
                    caminho.contains(File.separator + "SM8850" + File.separator)) {
                    "diretório fora do pacote SM8850 permitido: $caminho"
                }
                WhisperNpuFloatPacotes.esquecer(contrato.id)
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val existiaAntes = dir.isDirectory
                if (existiaAntes) {
                    check(dir.deleteRecursively() && !dir.exists()) { "não removeu o pacote SM8850: $caminho" }
                }
                WhisperNpuFloatPacotes.esquecer(contrato.id)
                WhisperOrtHtpRota.reiniciarEstadoParaTeste()
                WhisperOrtHtpRota.iniciar(app)
                check(WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
                    is WhisperNpuFloatPacotes.Estado.Ausente) { "estado deveria ser Ausente após remoção" }
                LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
                val item = JSONObject().put("removido_dir", caminho).put("existia_antes", existiaAntes)
                recibo.put(model.key, item)
                var a: WhisperLocalModelActivity? = null
                try {
                    a = openDetail(model)
                    val tela = a
                    Int28Apoio.aguardar("NPU Não instalada e botão Instalar em ${model.key}", 180_000) {
                        val ui = rowTexts(tela, "NPU (Onnx RT)")
                        ui.optString("estado") == "Não instalada" &&
                            routeActionDisponivel(tela, "NPU (Onnx RT)", "Instalar")
                    }
                    assertTrue("clique no botão Instalar da linha NPU", clicarAcaoDaRota(tela, "NPU (Onnx RT)", "Instalar"))
                    val plano = Int28Apoio.aguardarUi("diálogo do plano de instalação de ${model.key}", 60_000) {
                        Int28Apoio.device.findObject(By.textContains("Total a baixar"))
                    }
                    item.put("plano", plano.text.orEmpty())
                    snap("int29-r2-instalar-${model.key}-plano")
                    // AppCompat: o botão positivo não usa android:id/button1; no
                    // diálogo ativo, localize o Button pelo rótulo Instalar.
                    val positivo = Int28Apoio.aguardarUi("botão Instalar do diálogo de ${model.key}", 30_000) {
                        Int28Apoio.device.findObjects(By.clazz("android.widget.Button"))
                            .firstOrNull { it.text?.contains("Instalar", ignoreCase = true) == true && it.isEnabled }
                    }
                    val t0 = SystemClock.elapsedRealtime()
                    positivo.click()
                    Int28Apoio.aguardar("instalação pela URL pública terminar em ${model.key}", 1_200_000) {
                        rowTexts(tela, "NPU (Onnx RT)").optString("estado") == "Pronta"
                    }
                    val ms = SystemClock.elapsedRealtime() - t0
                    val estadoFinal = WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
                    assertTrue("pacote não ficou Pronto depois do botão: $estadoFinal",
                        estadoFinal is WhisperNpuFloatPacotes.Estado.Pronto)
                    assertTrue("pacote SM8850 não foi recriado em $caminho", dir.isDirectory)
                    snap("int29-r2-instalar-${model.key}-pronto")
                    item.put("instalacao_ms", ms).put("estado_final", estadoFinal.toString())
                        .put("ui_estado", "Pronta")
                } finally {
                    runCatching { a?.let { x -> inst.runOnMainSync { x.finish() } } }
                    SystemClock.sleep(300)
                }
                LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
                LocalAsrSettings.setStreamId(model.streamId)
                val lote = Int28Apoio.rodarLote(
                    "int29-publico-${model.key}-s1", listOf(model.offlineId), listOf("S1"), 1_200_000,
                )
                assertEquals("S1 pela URL pública (${model.key}): 1 texto", 1, lote.textos.size)
                val entrada = lote.textos.entries.single()
                assertTrue("texto S1 vazio (${model.key})", entrada.value.isNotBlank())
                assertTrue("lote S1 (${model.key}) não concluiu: ${lote.status}",
                    lote.status.contains("Lote concluído"))
                val dst = File(app.filesDir, "int29/recibos/publico-${model.key}-s1/texto.txt")
                dst.parentFile?.mkdirs()
                entrada.value.toByteArray(Charsets.UTF_8).let { dst.writeBytes(it) }
                val sha = sha256(dst)
                item.put("s1_texto_sha256", sha)
                    .put("s1_esperado_int28", esperadosS1[model])
                    .put("s1_igual_int28", sha == esperadosS1[model])
                    .put("s1_ms", lote.duracaoMs).put("s1_status", lote.status)
                assertEquals("texto S1 de ${model.key} deveria ser igual ao da INT-28", esperadosS1[model], sha)
            }
        } finally {
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            for (p in prefs.reversed()) p.restore()
        }
        recibo("tela-instala-url-publica-tiny-small.json", recibo)
    }

    @Test(timeout = 1_800_000)
    fun aoVivoN1Small() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val audio = Int28Apoio.audio("N1")
        val todas = LocalAsrPcm.readWav(audio).samples
        val modelo = WhisperLocalModel.SMALL
        val antesEventos = app.filesDir.listFiles().orEmpty()
            .filter { it.name.startsWith("eventos-live-") }.toSet()
        val pss = mutableListOf<Int>()
        var parar = AtomicBoolean(false)
        var act: RemoteSttActivity? = null
        val recibo = JSONObject().put("pkg", app.packageName)
            .put("pid", android.os.Process.myPid()).put("soc", Build.SOC_MODEL)
            .put("modelo", modelo.key).put("sid", "N1")
        try {
            LocalAsrSettings.setStreamId(modelo.streamId)
            LocalAsrSettings.selectWhisperRoute(modelo, PreviewBlockRoute.ORT_NPU.id)
            LocalAsrSettings.selectWhisperEmulated(true)
            WhisperOrtRoute.setEnabled(app, true)
            val thPss = Thread {
                while (!parar.get()) {
                    pss.add(Int28Apoio.pssKb())
                    SystemClock.sleep(3000)
                }
            }.also { it.start() }
            val tAntes = Int28Apoio.thermal()
            val t0 = SystemClock.elapsedRealtime()
            act = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val a = act
            Int28Apoio.dismissNative()
            fun click(id: Int) {
                val nome = app.resources.getResourceEntryName(id)
                Int28Apoio.aguardar("controle $nome", 90_000) {
                    var ok = false
                    inst.runOnMainSync { val v = a.findViewById<View>(id); ok = v != null && v.isShown && v.isEnabled }
                    ok
                }
                inst.runOnMainSync { assertTrue(nome, a.findViewById<View>(id).performClick()) }
            }
            fun textNow(): String {
                var s = ""
                inst.runOnMainSync { s = a.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty() }
                return s
            }
            fun statusNow(): String {
                var s = ""
                inst.runOnMainSync { s = a.findViewById<TextView>(R.id.status)?.text?.toString().orEmpty() }
                return s
            }
            inst.runOnMainSync { a.injectLocalReplay(todas) }
            click(R.id.button_live_mic_stop)
            runCatching {
                if (Int28Apoio.device.wait(androidx.test.uiautomator.Until.hasObject(By.text("Deseja sobrescrever?")), 3000)) {
                    Int28Apoio.device.findObject(By.res("android", "button1"))?.click()
                }
            }
            var lastText = ""
            var firstTextMs = -1L
            var mudancas = 0
            fun observar(agora: Long) {
                val atual = textNow()
                if (atual.isNotBlank() && atual != lastText) {
                    if (firstTextMs < 0) firstTextMs = agora - t0
                    mudancas++
                    lastText = atual
                }
            }
            Int28Apoio.aguardar("PCM do replay N1 chegou", 120_000) {
                observar(SystemClock.elapsedRealtime())
                if (a.replaySamples >= 22_400) return@aguardar true
                val continuar = Int28Apoio.device.findObject(
                    By.text(java.util.regex.Pattern.compile("continuar", java.util.regex.Pattern.CASE_INSENSITIVE))
                )
                if (continuar != null) {
                    runCatching { continuar.click() }
                    SystemClock.sleep(250)
                }
                false
            }
            var interrompida = false
            while (a.replaySamples < todas.size) {
                val now = SystemClock.elapsedRealtime()
                observar(now)
                if (Int28Apoio.thermal() >= 4 || Int28Apoio.bateriaTempC() > 45f) {
                    interrompida = true
                    break
                }
                if (now - t0 > 900_000) break
                SystemClock.sleep(100)
            }
            assertFalse("replay N1 interrompido pela guarda térmica", interrompida)
            assertEquals("replay N1 incompleto", todas.size, a.replaySamples)
            Int28Apoio.aguardar("botão Parar disponível", 30_000) {
                var ok = false
                inst.runOnMainSync { ok = a.findViewById<View>(R.id.button_live_mic_stop).isShown }
                ok
            }
            inst.runOnMainSync { a.findViewById<View>(R.id.button_live_mic_stop).performClick() }
            Int28Apoio.aguardar("final do ao vivo N1", 900_000) { a.replayFinals >= 1 }
            inst.waitForIdleSync()
            SystemClock.sleep(500)
            val txt = textNow()
            val st = statusNow()
            var pararVis = true
            var refineVis = false
            var refineHab = false
            inst.runOnMainSync {
                pararVis = a.findViewById<View>(R.id.button_live_mic_stop).isShown
                val r = a.findViewById<View>(R.id.button_refine_recording)
                refineVis = r?.isShown == true
                refineHab = r?.isEnabled == true
            }
            assertTrue("texto vazio no ao vivo N1/Small: $st", txt.trim().length > 80)
            assertTrue("Refinar não apareceu habilitado", refineVis && refineHab)
            val dst = File(app.filesDir, "int29/recibos/ao-vivo-n1-small")
            dst.mkdirs()
            copiarTexto(txt, File(dst, "texto.txt"))
            copiarTexto(st, File(dst, "status.txt"))
            val novos = app.filesDir.listFiles().orEmpty()
                .filter { it.name.startsWith("eventos-live-") && it !in antesEventos }
            for (e in novos) e.copyTo(File(dst, e.name), overwrite = true)
            val png = snap("ao-vivo-n1-small-int29")
            recibo.put("emulated", LocalAsrSettings.whisperEmulated())
                .put("texto_chars", txt.length).put("texto_sha256", sha256(txt.toByteArray(Charsets.UTF_8)))
                .put("texto_path", File(dst, "texto.txt").absolutePath)
                .put("status", st).put("ms", SystemClock.elapsedRealtime() - t0)
                .put("first_text_ms", firstTextMs).put("mudancas_texto", mudancas)
                .put("pss_pico_kb", pss.maxOrNull() ?: -1)
                .put("thermal_antes", tAntes).put("thermal_depois", Int28Apoio.thermal())
                .put("parar_visivel_depois", pararVis).put("refinar_visivel", refineVis)
                .put("refinar_habilitado", refineHab).put("interrompida_termica", interrompida)
                .put("replay", "${a.replaySamples}/${todas.size}")
                .put("eventos", JSONArray(novos.map { it.name })).put("captura", png)
            parar.set(true)
            runCatching { thPss.join(2_000) }
        } finally {
            parar.set(true)
            runCatching { act?.let { x -> inst.runOnMainSync { x.finish() } } }
            SystemClock.sleep(300)
            for (p in prefs.reversed()) p.restore()
        }
        recibo("ao-vivo-n1-small.json", recibo)
    }
}
