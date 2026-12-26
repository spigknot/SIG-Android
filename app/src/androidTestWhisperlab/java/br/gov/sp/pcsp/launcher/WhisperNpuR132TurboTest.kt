package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R132/T04 — MATRIZ TURBO no build final, no PJA110.
 *
 * Cada braço é um método próprio e roda como sessão separada, porque a matriz
 * muda estado que não pode ser misturado entre braços: pacote presente (v2
 * sozinho x v3), preferência `ort_hardware`, threads e a oferta da tela.
 *
 * Regras de prova:
 * - fixture `probe.wav` PINADA (SHA `a2e9c1d1…`), a mesma da R126;
 * - despacho pelo método da TELA (`despacharOrtParaTeste`), não por atalho;
 * - terminal completo: `SUCCESS`, rótulo de hardware, modelo efetivo, threads,
 *   SHA de entrada e SHA do texto — sem publicar o texto;
 * - `conferencia rapida ok` e versão do pacote conferidas no processo;
 * - recibo com o PID do processo, que o host cruza com o `logcat --pid`.
 *
 * O que a célula NÃO faz: quando a tela abre o fluxo de oferta em vez de
 * despachar, o braço falha e o recibo diz o estado. Nada é forçado por reflexão.
 */
class WhisperNpuR132TurboTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs by lazy { ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE) }
    private val turbo get() = WhisperOrtModelCatalog.MODEL

    @Volatile
    private var nomeDoBracoEmCurso: String = "(sem braco)"

    /** SHA do ARQUIVO `probe.wav` (pino da ordem). */
    private val shaProbeEsperado = "a2e9c1d11cff7e47bfbf75462f21ce23cb7663fcf19df1e9cf628334b3296540"

    /** SHA do PCM R126 do mesmo clipe: é o que o terminal carrega como entrada. */
    private val shaPcmEsperado = "5c99c3ebc0de0b2561ff61e996f1051534f25fb8d337d6dc6f8d4d574d6d7b6f"

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(b).joinToString("") { "%02x".format(it) }

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'").replace("\n", " ")).append('"')
                }
            }
            append("}\n")
        }
        File(ctx.filesDir, "r132-turbo.jsonl").appendText(linha)
    }

    /** `probe.wav` do APK de teste, conferido contra o pino da R126. */
    private fun clipePinvado(): File {
        val destino = File(ctx.cacheDir, "r132-probe.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open("probe.wav").use { fonte ->
            destino.outputStream().use { fonte.copyTo(it) }
        }
        assertEquals("SHA do probe.wav tem de ser o pinado", shaProbeEsperado, sha(destino.readBytes()))
        return destino
    }

    /** Preferência sem valor gravado: é o "sem preferência" da matriz. */
    private fun semPreferencia() {
        prefs.edit().remove("ort_hardware").commit()
    }

    private fun preferencia(hardware: WhisperSelectors.Hardware, threads: Int = 4) {
        prefs.edit().putString("ort_hardware", hardware.name)
            .putInt("whisper_threads", threads).commit()
    }

    private fun estadoTurbo(): String = runCatching { WhisperOrtNpuPacote.estado(ctx).toString() }
        .getOrElse { "ERRO:${it.message}" }

    private fun conferenciaRapida(): String =
        runCatching { WhisperOrtNpuPacote.conferenciaRapida(ctx).toString() }.getOrElse { "ERRO:${it.message}" }

    private fun versaoPacote(): String = runCatching {
        (WhisperOrtNpuPacote.estado(ctx) as? WhisperOrtNpuPacote.Estado.Pronto)?.manifesto?.versao ?: ""
    }.getOrDefault("")

    /**
     * R132 — por que a rota efetiva pode cair para CPU num braço que pediu NPU?
     *
     * O terminal carrega o rótulo (`CPU`/`NPU`/`NPU→CPU`), mas não o motivo. O
     * motivo tipado mora em `WhisperOrtHtpRota.motivoRota()` e é zerado entre
     * pedidos; por isso o braço lê o log da rota LOGO depois do terminal e
     * registra tudo no recibo, em vez de inferir.
     */
    private fun estadoDaRota(): Map<String, Any?> = runCatching {
        mapOf(
            "rotaDoPedido" to WhisperOrtHtpRota.rotaDoPedido(turbo),
            "motivoRota" to WhisperOrtHtpRota.motivoRota(),
            "runtimeQuebrado" to WhisperOrtHtpRota.runtimeQuebrado(),
            "desligadoNoProcesso" to WhisperOrtHtpRota.desligadoNoProcesso(
                WhisperOrtHtpRota.identidadeTurboCompleta(),
            ),
            "identidade" to WhisperOrtHtpRota.identidadeTurboCompleta(),
        )
    }.getOrElse { mapOf("erro" to (it.message ?: it.javaClass.simpleName)) }

    private fun v2Existe(): Boolean =
        File(WhisperOrtNpuPacote.raiz(ctx), WhisperOrtNpuPacote.VERSAO_ANTERIOR).isDirectory

    private fun v3Existe(): Boolean =
        File(WhisperOrtNpuPacote.raiz(ctx), WhisperOrtNpuPacote.VERSAO).isDirectory

    /**
     * Despacha pelo método da tela e espera o terminal do MESMO job.
     * Devolve `null` quando a tela não despachou (fluxo de pacote/oferta).
     */
    /**
     * Token de cancelamento do job, pela porta pública da admissão.
     *
     * É a MESMA consulta que o produtor faz a cada passo; aqui só se registra,
     * sem inferência, se o job fechou durante a execução.
     */
    private fun admissionCancelado(nomeDoBraco: String, job: WhisperOrtAdmission.Job): Boolean =
        runCatching {
            // A admissão é um objeto do processo; o cancelamento é chaveado pelo job.
            br.gov.sp.pcsp.launcher.WhisperOrtRoute.isCanceladoParaTeste(job)
        }.getOrDefault(false)

    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modeloPedido: String?,
        efetivoConsentido: String?,
    ): Pair<String, WhisperOrtAdmission.Terminal?> {
        val pronto = CountDownLatch(1)
        var job: WhisperOrtAdmission.Job? = null
        cenario.onActivity { activity ->
            job = activity.despacharOrtParaTeste(Uri.fromFile(clipe), modeloPedido, efetivoConsentido) {
                pronto.countDown()
            }
        }
        val jobId = job?.jobId ?: return "" to null
        pronto.await(1_200_000L, TimeUnit.MILLISECONDS)
        var terminal = job?.let { WhisperOrtRoute.terminalDe(it) }
        val limite = System.currentTimeMillis() + 1_200_000L
        while (terminal == null && System.currentTimeMillis() < limite) {
            Thread.sleep(200L)
            terminal = job?.let { WhisperOrtRoute.terminalDe(it) }
        }
        // Cancelamento OBSERVADO logo depois do terminal. Se o token fechar
        // durante a propria execucao, o produtor descarta a tentativa e refaz na
        // CPU: e a hipotese a confirmar para o hibrido cair em CPU.
        val canceladoAgora = job?.let { alvo -> admissionCancelado(nomeDoBracoEmCurso, alvo) } ?: false
        recibo("pos-terminal-$nomeDoBracoEmCurso", mapOf(
            "job" to jobId,
            "cancel_apos_terminal" to canceladoAgora,
            "hardware_terminal" to terminal?.hardware,
        ))
        return jobId to terminal
    }

    /** Um braço completo: despacha, espera e confere o terminal contra o esperado. */
    private fun braco(
        nome: String,
        hardwarePref: WhisperSelectors.Hardware?,
        esperadoLabel: String,
        modeloTela: String? = null,
        efetivoConsentido: String? = null,
        threads: Int = 4,
    ) {
        nomeDoBracoEmCurso = nome
        val clipe = clipePinvado()
        if (hardwarePref == null) semPreferencia() else preferencia(hardwarePref, threads)
        // O despacho da tela exige o pacote ORT DO MODELO EFETIVO pronto. A
        // ativação é o MESMO passo que o produto faz quando o usuário troca de
        // modelo ("ativar" quando a versão existe em disco) — sem ela a tela
        // oferece download em vez de transcrever.
        val ativacao = runCatching {
            WhisperOrtPackageInstaller.ativar(
                WhisperOrtPackageFlow.raiz(ctx),
                WhisperOrtModelCatalog.identity(turbo),
                WhisperOrtModelCatalog.conjuntoPara(turbo),
            )
        }.getOrElse { "ERRO: ${it.message}" }
        val ortEstado = runCatching { WhisperOrtPackageFlow.estado(ctx, turbo).toString() }
            .getOrElse { "ERRO:${it.message}" }
        val estado = estadoTurbo()
        val rapida = conferenciaRapida()
        val versao = versaoPacote()
        val identidade = runCatching { WhisperOrtHtpRota.identidadeTurboCompleta() }.getOrDefault("")
        recibo("pre-$nome", mapOf(
            "arm" to nome,
            "estado" to estado,
            "conferencia_rapida" to rapida,
            "versao" to versao,
            "v2_existe" to v2Existe(),
            "v3_existe" to v3Existe(),
            "pref_hardware" to (hardwarePref?.name ?: "(nenhuma)"),
            "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
            "identidade" to identidade,
            "cli_probe_sha256" to shaProbeEsperado,
            "ativacao_ort" to ativacao.toString(),
            "ort_modelo_efetivo" to ortEstado,
        ))

        android.util.Log.i(
            "WhisperTurboR132",
            "matriz arm=$nome pid=${android.os.Process.myPid()} fase=pre versao=$versao estado=$estado",
        )

        // AS DUAS ENTRADAS que decidem a rota do despacho, medidas no processo:
        // o hardware efetivo (o que a tela manda) e a rota que ele produz.
        val hardwareEfetivo = runCatching {
            WhisperSelectors.effectiveParaModelo(
                WhisperSelectors.Hardware.fromPreference(prefs.getString("ort_hardware", null)),
                true,
                turbo,
                2,
                floatPronto = WhisperOrtHtpRota.temPacoteFloatRapido(turbo),
            ).name
        }.getOrElse { "ERRO: ${it.message}" }
        val rotaDoHardware = runCatching {
            WhisperOrtRoute.rotaParaModelo(turbo, WhisperSelectors.Hardware.NPU)
        }.getOrElse { "ERRO: ${it.message}" }
        val rotaDoHibrido = runCatching {
            WhisperOrtRoute.rotaParaModelo(turbo, WhisperSelectors.Hardware.HYBRID)
        }.getOrElse { "ERRO: ${it.message}" }
        recibo("decisao-$nome", mapOf(
            "arm" to nome,
            "hardware_esperado" to (hardwarePref?.name ?: "(nenhuma)"),
            "hardware_efetivo" to hardwareEfetivo,
            "rota_para_NPU" to rotaDoHardware,
            "rota_para_HIBRIDO" to rotaDoHibrido,
            "rotaDoPedido" to runCatching { WhisperOrtHtpRota.rotaDoPedido(turbo) }.getOrDefault("?"),
            "pref_lida" to prefs.getString("ort_hardware", "(ausente)"),
        ))

        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            cenario.onActivity { activity ->
                activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val (jobId, terminal) = despachar(cenario, clipe, modeloTela, efetivoConsentido)
            recibo("recibo-$nome", mapOf(
                "arm" to nome,
                "job" to jobId,
                "outcome" to terminal?.outcome,
                "hardware" to terminal?.hardware,
                "modelo" to terminal?.model,
                "threads" to terminal?.threads,
                "input_sha256" to terminal?.inputSha256,
                "texto_bytes" to terminal?.textBytes,
                "texto_sha256" to terminal?.textSha256,
                "millis" to terminal?.totalMillis,
                "audio_ms" to terminal?.audioMillis,
                "parcial" to terminal?.partial,
                "erro" to terminal?.error,
                "esperado_label" to esperadoLabel,
                "rota_pedida_agora" to runCatching { WhisperOrtHtpRota.rotaDoPedido(turbo) }.getOrDefault("?"),
                "motivo_rota" to runCatching { WhisperOrtHtpRota.motivoRota() }.getOrDefault(""),
            ) + estadoDaRota())
            android.util.Log.i(
                "WhisperTurboR132",
                "matriz arm=$nome pid=${android.os.Process.myPid()} fase=terminal job=$jobId " +
                    "outcome=${terminal?.outcome} hardware=${terminal?.hardware} modelo=${terminal?.model}",
            )
            assertTrue("$nome: a tela despachou um job (o fluxo de oferta nao despacha)", jobId.isNotBlank())
            assertNotNull("$nome: terminal completo", terminal)
            assertEquals("$nome: outcome", "SUCCESS", terminal!!.outcome)
            assertEquals("$nome: rotulo de hardware", esperadoLabel, terminal.hardware)
            assertEquals("$nome: modelo efetivo", turbo, terminal.model)
            // O terminal identifica a ENTRADA do job: o PCM decodificado. O SHA do
            // arquivo WAV foi conferido em `clipePinvado()`; os dois pinos da ordem
            // entram separados para não confundir arquivo com amostras.
            assertEquals("$nome: entrada e o PCM pinado", shaPcmEsperado, terminal.inputSha256)
            assertTrue("$nome: sem texto vazio", terminal.textBytes > 0)
            assertTrue("$nome: nao parcial", !terminal.partial)
        }
    }

    // ---------------------------------------------------------------- braços

    /**
     * A — `v2` REAL sozinho: o pacote só tem encoder, então a rota é o híbrido
     * `NPU→CPU` com 4 threads. Não se infere v2 do híbrido v3: o SHA da
     * identidade tem de ser o do v2 (`ec25399a…`).
     *
     * INJETADO: a preferência `ort_hardware=NPU`. Sem preferência gravada a tela
     * abre o fluxo de OFERTA em vez de despachar (observado nesta rodada), e este
     * braço é sobre o PACOTE, não sobre a ausência de preferência.
     */
    @Test
    fun v2RealSozinhoHibrido() {
        assertTrue("braço A exige o v2 presente e o v3 AUSENTE", v2Existe() && !v3Existe())
        recibo("injecao-A", mapOf(
            "injetado" to "preferencia ort_hardware=HYBRID (NPU->CPU)",
            "justificativa" to "no v2 a escolha valida e NPU->CPU; com NPU o seletor " +
                "degrada para CPU (medido: hardware_efetivo=CPU, rota_para_NPU=cpu). " +
                "Sem preferencia a tela abre o fluxo de oferta em vez de despachar.",
            "pacote_presente" to "v2 sozinho (v3 ausente)",
        ))
        braco("A-v2-hibrido", hardwarePref = WhisperSelectors.Hardware.HYBRID, esperadoLabel = "NPU→CPU")
        val identidade = runCatching { WhisperOrtHtpRota.identidadeTurboCompleta() }.getOrDefault("")
        recibo("identidade-A", mapOf("identidade" to identidade, "versao" to versaoPacote()))
        assertTrue("identidade tem de nomear o v2: $identidade", identidade.contains("ec25399a3c4e"))
        assertEquals("versao v2 no manifesto", WhisperOrtNpuPacote.VERSAO_ANTERIOR, versaoPacote())
    }

    /**
     * Preparo — instala o `v3` pela PORTA REAL do produto (`instalar`), que baixa
     * o ZIP publicado, confere o SHA pinado, extrai, verifica e grava o marcador.
     * Não é atalho de teste: é o mesmo caminho que o usuário percorre.
     */
    @Test
    fun prepararV3PelaPortaReal() {
        if (versaoPacote() == WhisperOrtNpuPacote.VERSAO) {
            recibo("preparo-v3", mapOf("resultado" to "ja instalado", "versao" to versaoPacote()))
            return
        }
        val t0 = System.nanoTime()
        val resultado = WhisperOrtNpuPacote.instalar(ctx)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val estado = estadoTurbo()
        val rapida = conferenciaRapida()
        val versao = versaoPacote()
        recibo("preparo-v3", mapOf(
            "resultado" to resultado.fold({ "OK" }, { "ERRO: ${it.message}" }),
            "ms" to ms,
            "estado" to estado,
            "conferencia_rapida" to rapida,
            "versao" to versao,
            "v2_existe" to v2Existe(),
            "v3_existe" to v3Existe(),
        ))
        android.util.Log.i(
            "WhisperTurboR132",
            "matriz arm=preparo-v3 pid=${android.os.Process.myPid()} resultado=" +
                resultado.fold({ "OK" }, { "ERRO" }) + " versao=$versao rapida=$rapida",
        )
        assertTrue("instalacao v3 falhou: ${resultado.exceptionOrNull()?.message}", resultado.isSuccess)
        assertEquals("versao instalada", WhisperOrtNpuPacote.VERSAO, versao)
        assertTrue("conferencia rapida do v3 tem de ser Ok: $rapida", rapida.startsWith("Ok"))
        assertTrue("v3 de ponta a ponta", runCatching {
            (WhisperOrtNpuPacote.estado(ctx) as WhisperOrtNpuPacote.Estado.Pronto).manifesto.pontaAPonta
        }.getOrDefault(false))
    }

    /** B — `v3` SEM preferência gravada: a rota padrão é `NPU` ponta a ponta. */
    @Test
    fun v3SemPreferenciaPontaAPonta() {
        assertEquals("braço B exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        braco("B-v3-sem-pref", hardwarePref = null, esperadoLabel = "NPU W8A16")
        val identidade = runCatching { WhisperOrtHtpRota.identidadeTurboCompleta() }.getOrDefault("")
        recibo("identidade-B", mapOf("identidade" to identidade, "versao" to versaoPacote()))
        assertTrue("identidade tem de nomear o v3: $identidade", identidade.contains("9a1b9e9712cc"))
    }

    /** C — `v3` HÍBRIDO selecionado, com 4 threads. */
    @Test
    fun v3HibridoQuatroThreads() {
        assertEquals("braço C exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        braco("C-v3-hibrido", hardwarePref = WhisperSelectors.Hardware.HYBRID, esperadoLabel = "NPU→CPU", threads = 4)
        assertEquals("threads efetivas", 4, WhisperOrtRoute.threadsEfetivos(ctx))
    }

    /** D — CPU explícita, sem download: não abre pacote nem baixa nada. */
    @Test
    fun cpuExplicitaSemDownload() {
        braco("D-cpu-explicita", hardwarePref = WhisperSelectors.Hardware.CPU, esperadoLabel = "CPU")
    }

    /**
     * E — turbo a partir de OUTRO modelo, como a oferta `USAR TURBO INSTALADO`
     * produz: o pedido sai com o modelo da tela e o turbo entra como **modelo
     * efetivo consentido** (`modeloEfetivoConsentido`, R124/T02).
     *
     * INJETADO e declarado no recibo: o clique da oferta em si pertence à célula
     * de tela; aqui se prova a execução do turbo aceito por esse caminho.
     */
    @Test
    fun ofertaUsarTurboInstalado() {
        assertEquals("braço E exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        val outro = WhisperOrtModelCatalog.MODEL_TINY
        recibo("injecao-E", mapOf(
            "injetado" to "modelo efetivo consentido = turbo, a partir do modelo da tela",
            "modelo_tela" to outro,
            "modelo_consentido" to turbo,
            "justificativa" to "a oferta USAR TURBO INSTALADO entrega o turbo como modelo efetivo consentido",
        ))
        braco(
            "E-oferta-turbo",
            hardwarePref = WhisperSelectors.Hardware.NPU,
            esperadoLabel = "NPU W8A16",
            modeloTela = outro,
            efetivoConsentido = turbo,
            threads = 4,
        )
    }
}