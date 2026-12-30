package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Build
import java.io.File

/**
 * INT-1 §3.3 — coleta, no Android, dos FATOS de presença/compatibilidade do
 * Whisper local para a regra pura [WhisperLocalRoutes].
 *
 * Só usa conferências rápidas que já existem:
 * - modelo ggml: `DownloadFileStorage.isComplete` (tamanho medido no R2);
 * - pacote ORT: [WhisperOrtPackageInstaller.estadoRapido] (marcador +
 *   fingerprints da versão da identidade; **não** lê/publica/recupera o
 *   ponteiro `active`);
 * - NPU Turbo: [WhisperOrtNpuPacote.conferenciaRapida];
 * - NPU Tiny/Base/Small: [WhisperNpuFloatPacotes.estado];
 * - QAIRT: [QairtDependencyManager.isInstalled];
 * - nativos: [NativeDependencyManager.isInstalled]; Silero:
 *   [NativeDependencyManager.sileroModelFile].
 *
 * Nenhuma descarga, instalação, ativação ou alteração de preferência aqui.
 */
object WhisperLocalRouteFacts {

    /** Fatos de todos os modelos (ou de um só, quando [model] é informado). */
    fun collect(context: Context, model: WhisperLocalModel? = null): WhisperRouteFacts =
        coletar(context, model, paraTela = false)

    /**
     * INT-29 §2.2 — coleta para a THREAD PRINCIPAL das telas do produto.
     *
     * No SM8850, Tiny/Base/Small usam só um resultado já verificado neste
     * processo ou a conferência rápida; se ainda não houver resultado completo,
     * ele é agendado em segundo plano e atualiza o estado sem bloquear a tela.
     * A abertura da NPU continua passando por [collect] (SHA completo). O
     * SM8550 e o Turbo mantêm exatamente o caminho de antes.
     */
    fun collectTela(context: Context, model: WhisperLocalModel? = null): WhisperRouteFacts =
        coletar(context, model, paraTela = true)

    private fun coletar(
        context: Context,
        model: WhisperLocalModel?,
        paraTela: Boolean,
    ): WhisperRouteFacts {
        // INT-3A §4 — a variante de aceite injeta fatos simulados; produção
        // recebe null e segue o caminho real.
        AcceptanceSeams.routeFacts(context, model)?.let { return it }
        val states = LinkedHashMap<String, WhisperPackageState>()
        states[WhisperPackageKind.NATIVE.id] =
            if (NativeDependencyManager.isInstalled(context)) {
                WhisperPackageState.PRESENTE
            } else {
                WhisperPackageState.AUSENTE
            }
        states[WhisperPackageKind.SILERO.id] = sileroState(context)
        states[WhisperPackageKind.QAIRT.id] = qairtState(context)

        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        val models = if (model != null) listOf(model) else WhisperLocalModel.entries
        for (item in models) {
            states[ggmlKey(item)] = ggmlState(context, item)
            states[ortKey(item)] = ortState(context, item)
            states[npuKey(item)] = npuState(context, item, socModel, paraTela)
        }

        val socManufacturer =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null
        return WhisperRouteFacts(
            abi = LocalAsrEngines.abi(),
            sdkInt = Build.VERSION.SDK_INT,
            socModel = socModel,
            socManufacturer = socManufacturer,
            packageStates = states,
        )
    }

    /** As quatro rotas do [model] já decididas com os fatos do aparelho. */
    fun decide(context: Context, model: WhisperLocalModel): List<WhisperRouteDecision> =
        WhisperLocalRoutes.decideAll(model, collect(context, model))

    /**
     * INT-4A §3 — fatos de pacotes com os **tamanhos reais** que a tela de
     * rotas mostra (baixar, quanto falta, quanto libera) e que o
     * orquestrador/plano de remoção recebem. Tudo vem dos catálogos já
     * existentes; Silero viaja no ZIP dos nativos, por isso seu tamanho é 0.
     */
    fun packageFactsWithSizes(
        context: Context,
        facts: WhisperRouteFacts,
    ): Map<String, WhisperPackageFact> {
        val result = LinkedHashMap<String, WhisperPackageFact>()
        fun put(id: String, bytes: Long) {
            result[id] = WhisperPackageFact(
                state = facts.packageStates[id] ?: WhisperPackageState.AUSENTE,
                bytes = bytes.coerceAtLeast(0L),
            )
        }
        put(WhisperPackageKind.NATIVE.id, runCatching { NativeDependencyManager.packageSpec()?.downloadBytes ?: 0L }.getOrDefault(0L))
        put(WhisperPackageKind.SILERO.id, 0L)
        put(WhisperPackageKind.QAIRT.id, runCatching { QairtDependencyManager.downloadSize() }.getOrDefault(0L))
        for (item in WhisperLocalModel.entries) {
            put(ggmlKey(item), item.ggmlBytes)
            put(ortKey(item), runCatching { WhisperOrtModelCatalog.tamanhoPacoteBytes(item.ortModel) }.getOrDefault(0L))
            put(npuKey(item), npuBytes(item, facts.socModel))
        }
        return result
    }

    private fun npuBytes(model: WhisperLocalModel, socModelo: String?): Long = runCatching {
        if (model == WhisperLocalModel.V3TURBO) {
            WhisperOrtNpuPacote.bytesParaBaixar(qairtInstalado = true, npuInstalado = false, socModelo = socModelo)
        } else {
            WhisperNpuModelos.planoDeDownload(
                model.ortModel, qairtInstalado = true, bytesQairt = 0L, socModelo = socModelo,
            ).totalBytes
        }
    }.getOrDefault(0L)

    private fun ggmlKey(model: WhisperLocalModel): String =
        "${WhisperPackageKind.GGML.id}:${model.key}"

    private fun ortKey(model: WhisperLocalModel): String =
        "${WhisperPackageKind.ORT_MODEL.id}:${model.ortModel}"

    private fun npuKey(model: WhisperLocalModel): String =
        "${WhisperPackageKind.NPU_MODEL.id}:${model.ortModel}"

    /**
     * INT-2B §4 — caminho do ggml CONFERIDO (presença + tamanho completo) para
     * o produto carregar em CPU. `null` = ausente/corrompido; o chamador recusa
     * com motivo, sem baixar nem trocar de modelo.
     */
    fun ggmlFile(context: Context, model: WhisperLocalModel): File? {
        val dir = context.getExternalFilesDir("whisper_models")
            ?: File(context.filesDir, "whisper_models")
        val file = File(dir, model.ggmlFileName)
        return file.takeIf { it.isFile && DownloadFileStorage.isComplete(it, model.ggmlBytes) }
    }

    private fun ggmlState(context: Context, model: WhisperLocalModel): WhisperPackageState {
        val dir = context.getExternalFilesDir("whisper_models")
            ?: File(context.filesDir, "whisper_models")
        return ggmlStateOf(File(dir, model.ggmlFileName), model.ggmlBytes)
    }

    /**
     * INT-4 §4.3 — estado de um ggml só pelo arquivo: **rota pronta exige o
     * arquivo completo** (o tamanho esperado é a âncora rápida; o instalar
     * confere também o SHA-256 antes de ativar). Puro sobre [File].
     */
    internal fun ggmlStateOf(file: File, expectedBytes: Long): WhisperPackageState {
        if (!file.isFile) return WhisperPackageState.AUSENTE
        return if (DownloadFileStorage.isComplete(file, expectedBytes)) {
            WhisperPackageState.PRESENTE
        } else {
            WhisperPackageState.CORROMPIDO
        }
    }

    private fun sileroState(context: Context): WhisperPackageState {
        val file = runCatching { NativeDependencyManager.sileroModelFile(context) }.getOrNull()
            ?: return WhisperPackageState.AUSENTE
        if (!file.isFile) return WhisperPackageState.AUSENTE
        return if (file.length() > 100_000L) {
            WhisperPackageState.PRESENTE
        } else {
            WhisperPackageState.CORROMPIDO
        }
    }

    private fun qairtState(context: Context): WhisperPackageState {
        if (runCatching { QairtDependencyManager.isInstalled(context) }.getOrDefault(false)) {
            return WhisperPackageState.PRESENTE
        }
        val dir = runCatching { QairtDependencyManager.packageDir(context) }.getOrNull()
            ?: return WhisperPackageState.AUSENTE
        return if (dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)) {
            WhisperPackageState.CORROMPIDO
        } else {
            WhisperPackageState.AUSENTE
        }
    }

    private fun ortState(context: Context, model: WhisperLocalModel): WhisperPackageState =
        runCatching {
            val root = WhisperOrtPackageFlow.raiz(context)
            val identity = WhisperOrtModelCatalog.identity(model.ortModel)
            val descriptor = WhisperOrtModelCatalog.conjuntoPara(model.ortModel)
            when (WhisperOrtPackageInstaller.estadoRapido(root, identity, descriptor)) {
                WhisperOrtPackageInstaller.EstadoRapido.PRESENTE -> WhisperPackageState.PRESENTE
                WhisperOrtPackageInstaller.EstadoRapido.AUSENTE -> WhisperPackageState.AUSENTE
                WhisperOrtPackageInstaller.EstadoRapido.CORROMPIDO -> WhisperPackageState.CORROMPIDO
            }
        }.getOrDefault(WhisperPackageState.CORROMPIDO)

    private fun npuState(
        context: Context,
        model: WhisperLocalModel,
        socModelo: String?,
        paraTela: Boolean,
    ): WhisperPackageState {
        if (model == WhisperLocalModel.V3TURBO) return npuStateTurbo(context, socModelo)
        if (WhisperOrtHtpAdmissao.normalizarSoc(socModelo) == WhisperOrtHtpAdmissao.SOC_SM8850) {
            return if (paraTela) {
                npuStateTelaSm8850(context, model, socModelo)
            } else {
                npuStateCompletoSm8850(context, model, socModelo)
            }
        }
        return npuStateRapido(context, model, socModelo)
    }

    private fun npuStateTurbo(context: Context, socModelo: String?): WhisperPackageState =
        runCatching {
            when (val check = WhisperOrtNpuPacote.conferenciaRapida(context, socModelo)) {
                is WhisperOrtNpuPacote.Conferencia.Ok -> WhisperPackageState.PRESENTE
                is WhisperOrtNpuPacote.Conferencia.Reverificar ->
                    if (check.motivo == "marcador_ausente") {
                        WhisperPackageState.AUSENTE
                    } else {
                        WhisperPackageState.CORROMPIDO
                    }
                is WhisperOrtNpuPacote.Conferencia.Recusar -> WhisperPackageState.CORROMPIDO
            }
        }.getOrDefault(WhisperPackageState.CORROMPIDO)

    /** Caminho inalterado do SM8550: só presença/tamanho, sem SHA. */
    private fun npuStateRapido(
        context: Context,
        model: WhisperLocalModel,
        socModelo: String?,
    ): WhisperPackageState = runCatching {
        val dir = WhisperNpuFloatPacotes.dirDoModelo(context, model.ortModel, socModelo)
        if (dir == null || !dir.isDirectory) {
            WhisperPackageState.AUSENTE
        } else if (WhisperNpuFloatPacotes.prontoRapido(context, model.ortModel, socModelo)) {
            WhisperPackageState.PRESENTE
        } else {
            WhisperPackageState.CORROMPIDO
        }
    }.getOrDefault(WhisperPackageState.CORROMPIDO)

    /**
     * INT-28 R3 — abertura/coleta completa: no SM8850 exige o estado real
     * (manifesto + bytes + SHA). Também confirma o pacote quando a verificação
     * agendada pela tela termina em segundo plano.
     */
    private fun npuStateCompletoSm8850(
        context: Context,
        model: WhisperLocalModel,
        socModelo: String?,
    ): WhisperPackageState = runCatching {
        val dir = WhisperNpuFloatPacotes.dirDoModelo(context, model.ortModel, socModelo)
        if (dir == null || !dir.isDirectory) {
            WhisperPackageState.AUSENTE
        } else {
            when (WhisperNpuFloatPacotes.estado(context, model.ortModel, socModelo = socModelo)) {
                is WhisperNpuFloatPacotes.Estado.Pronto -> WhisperPackageState.PRESENTE
                is WhisperNpuFloatPacotes.Estado.Ausente -> WhisperPackageState.AUSENTE
                is WhisperNpuFloatPacotes.Estado.Invalido -> WhisperPackageState.CORROMPIDO
            }
        }
    }.getOrDefault(WhisperPackageState.CORROMPIDO)

    /**
     * INT-29 — caminho da tela: nunca chama `estado()`/hash. Usa o resultado
     * completo já verificado neste processo, se houver; senão a conferência
     * rápida e agenda a completa. Um `Invalido` já verificado prevalece e o
     * pacote continua aparecendo como corrompido até nova instalação/remoção.
     */
    private fun npuStateTelaSm8850(
        context: Context,
        model: WhisperLocalModel,
        socModelo: String?,
    ): WhisperPackageState = runCatching {
        val dir = WhisperNpuFloatPacotes.dirDoModelo(context, model.ortModel, socModelo)
        if (dir == null || !dir.isDirectory) return@runCatching WhisperPackageState.AUSENTE
        val verificado = WhisperNpuFloatPacotes.estadoJaVerificado(context, model.ortModel, socModelo)
        val rapido = if (verificado == null) {
            WhisperNpuFloatPacotes.prontoRapido(context, model.ortModel, socModelo)
        } else {
            false
        }
        if (verificado == null) {
            WhisperNpuFloatPacotes.verificarEmSegundoPlano(context, model.ortModel, socModelo)
        }
        when (WhisperNpuFloatPacotes.estadoTela(verificado, diretorioExiste = true, rapido = rapido)) {
            WhisperNpuFloatPacotes.EstadoTela.PRESENTE -> WhisperPackageState.PRESENTE
            WhisperNpuFloatPacotes.EstadoTela.AUSENTE -> WhisperPackageState.AUSENTE
            WhisperNpuFloatPacotes.EstadoTela.CORROMPIDO -> WhisperPackageState.CORROMPIDO
        }
    }.getOrDefault(WhisperPackageState.CORROMPIDO)
}
