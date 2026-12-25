package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.StatFs
import okhttp3.OkHttpClient
import java.io.File

/**
 * INT-4A §3 — **ponte Android** entre a tela de rotas do Whisper local e os
 * instaladores/removedores reais que já existem.
 *
 * - [installer] monta o [WhisperInstallOrchestrator] da rodada com os passos do
 *   §3.3 (nativos/Silero, ggml, ORT do modelo + instalador atômico, QAIRT, NPU
 *   do Turbo e NPU FP16/W8A16 dos menores), cada um usando a API indicada no
 *   prompt; a instalação ORT **não** troca o ponteiro `active` da página
 *   antiga (`publicarAtivo = false`), e a rota abre por `openVersion`.
 * - [remove] apaga só o que o [WhisperRemovalPlan] mandou sair: ggml e `.part`,
 *   versões ORT do modelo por [WhisperOrtPackageInstaller.removerVersao], NPU
 *   do modelo, QAIRT quando o plano permite; nunca nativos nem Silero.
 * - [otherEnginesNeedQairt] diz se outro motor (LocalAsr Qualcomm NPU) ou a
 *   página antiga com hardware NPU/HYBRID escolhido ainda precisa do QAIRT.
 *
 * O `LocalAsrOperations.tryReserve()` e a poda do lote ficam na tela, que é
 * quem coordena a ação do usuário; aqui não há Activity, só I/O.
 */
object WhisperLocalAndroid {

    /** Progresso em bytes/percentual para a tela. */
    data class RemovalResult(val ok: Boolean, val message: String, val removedIds: List<String>)

    private val http: OkHttpClient by lazy { OkHttpClient() }

    /** Diretório onde os ggml (e `.part`) vivem — o mesmo de `WhisperGgmlDownload`. */
    fun ggmlDir(context: Context): File =
        context.getExternalFilesDir("whisper_models") ?: File(context.filesDir, "whisper_models")

    /** Espaço necessário para baixar e descompactar com folga (64 MB). */
    fun requiredBytes(plan: WhisperInstallPlan): Long =
        plan.remainingBytes + 64L * 1024L * 1024L

    fun freeBytes(context: Context): Long = runCatching {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        dir.mkdirs()
        StatFs(dir.path).availableBytes
    }.getOrDefault(0L)

    /**
     * INT-4A §3.3 — orquestrador único com os seis instaladores do quadro.
     * O mesmo [WhisperInstallOrchestrator] é reutilizado na retomada: o plano
     * novo já exclui o que ficou íntegro.
     */
    fun installer(context: Context): WhisperInstallOrchestrator {
        val app = context.applicationContext
        return WhisperInstallOrchestrator(
            mapOf(
                WhisperPackageKind.NATIVE to nativeInstaller(app),
                WhisperPackageKind.SILERO to sileroInstaller(app),
                WhisperPackageKind.GGML to object : WhisperInstallOrchestrator.PackageInstaller {
                    override fun install(
                        pkg: WhisperInstallPackage,
                        cancel: () -> Boolean,
                        progress: (Int, String) -> Unit,
                    ): WhisperInstallOrchestrator.StepOutcome {
                        val model = WhisperLocalModel.entries.firstOrNull { "ggml:${it.key}" == pkg.id }
                            ?: return WhisperInstallOrchestrator.StepOutcome.Failed("modelo ggml desconhecido: ${pkg.id}")
                        val dl = WhisperGgmlDownload(http, ggmlDir(app))
                        progress(0, "Baixando ${model.ggmlFileName}")
                        val out = dl.download(model, cancel) { done, total ->
                            progress(if (total > 0) ((done * 100) / total).toInt() else 0, "Baixando ${model.ggmlFileName}")
                        }
                        return when {
                            out.ok -> WhisperInstallOrchestrator.StepOutcome.Ok
                            out.status == LocalAsrDownloader.Status.CANCELLED || cancel() ->
                                WhisperInstallOrchestrator.StepOutcome.Cancelled
                            else -> WhisperInstallOrchestrator.StepOutcome.Failed(
                                out.message.ifBlank { "download falhou (${out.status})" }
                            )
                        }
                    }
                },
                WhisperPackageKind.ORT_MODEL to object : WhisperInstallOrchestrator.PackageInstaller {
                    override fun install(
                        pkg: WhisperInstallPackage,
                        cancel: () -> Boolean,
                        progress: (Int, String) -> Unit,
                    ): WhisperInstallOrchestrator.StepOutcome {
                        val model = WhisperLocalModel.entries.firstOrNull { "ort-model:${it.ortModel}" == pkg.id }
                            ?: return WhisperInstallOrchestrator.StepOutcome.Failed("modelo ORT desconhecido: ${pkg.id}")
                        val staging = File(app.cacheDir, "whisper-ort-${model.key}")
                        // Staging de download é sempre refeito (baixarDoModelo limpa e
                        // confere cada arquivo; versão já instalada não cai aqui porque o
                        // plano só a inclui quando está ausente/corrompida).
                        runCatching { staging.deleteRecursively() }
                        progress(0, "Baixando o pacote de ${model.title} para o Onnx RT")
                        val baixado = WhisperOrtModelDownload.baixarDoModelo(
                            modelo = model.ortModel,
                            stagingDir = staging,
                            isCancelada = cancel,
                            onProgresso = { p ->
                                val pct = if (p.total > 0) ((p.baixadosTotal * 100) / p.total).toInt() else 0
                                progress(pct, "Baixando ${p.arquivoAtual}")
                            },
                        )
                        return try {
                            when (baixado) {
                                is WhisperOrtModelDownload.Resultado.Cancelado ->
                                    WhisperInstallOrchestrator.StepOutcome.Cancelled
                                is WhisperOrtModelDownload.Resultado.Falhou ->
                                    WhisperInstallOrchestrator.StepOutcome.Failed(baixado.motivo)
                                is WhisperOrtModelDownload.Resultado.Pronto -> {
                                    progress(95, "Instalando o pacote ORT")
                                    val root = WhisperOrtPackageFlow.raiz(app)
                                    val identity = WhisperOrtModelCatalog.identity(model.ortModel)
                                    val descriptor = WhisperOrtModelCatalog.conjuntoPara(model.ortModel)
                                    when (val out = WhisperOrtPackageInstaller.installPreservandoAtivo(
                                        staging = baixado.staging,
                                        root = root,
                                        identity = identity,
                                        descriptor = descriptor,
                                        // §3.3: a página antiga abre pelo `active`; instalar
                                        // por aqui não pode trocar o modelo que ela está usando.
                                        isCancelled = cancel,
                                    )) {
                                        is WhisperOrtPackageInstaller.Outcome.Ready -> {
                                            progress(100, "Pacote ORT instalado")
                                            WhisperInstallOrchestrator.StepOutcome.Ok
                                        }
                                        is WhisperOrtPackageInstaller.Outcome.Refused -> {
                                            if (out.reason == "CANCELADO" || cancel()) {
                                                WhisperInstallOrchestrator.StepOutcome.Cancelled
                                            } else {
                                                WhisperInstallOrchestrator.StepOutcome.Failed("${out.reason}: ${out.detail}")
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            runCatching { staging.deleteRecursively() }
                        }
                    }
                },
                WhisperPackageKind.QAIRT to object : WhisperInstallOrchestrator.PackageInstaller {
                    override fun install(
                        pkg: WhisperInstallPackage,
                        cancel: () -> Boolean,
                        progress: (Int, String) -> Unit,
                    ): WhisperInstallOrchestrator.StepOutcome {
                        val out = QairtDependencyManager.install(app) { p ->
                            val pct = if (p.total > 0) ((p.downloaded * 100) / p.total).toInt() else 0
                            progress(pct, p.stage)
                        }
                        return out.fold(
                            onSuccess = { WhisperInstallOrchestrator.StepOutcome.Ok },
                            onFailure = { error ->
                                if (cancel()) WhisperInstallOrchestrator.StepOutcome.Cancelled
                                else WhisperInstallOrchestrator.StepOutcome.Failed(error.message ?: "falha ao instalar o pacote QAIRT")
                            },
                        )
                    }
                },
                WhisperPackageKind.NPU_MODEL to object : WhisperInstallOrchestrator.PackageInstaller {
                    override fun install(
                        pkg: WhisperInstallPackage,
                        cancel: () -> Boolean,
                        progress: (Int, String) -> Unit,
                    ): WhisperInstallOrchestrator.StepOutcome {
                        val model = WhisperLocalModel.entries.firstOrNull { "npu-model:${it.ortModel}" == pkg.id }
                            ?: return WhisperInstallOrchestrator.StepOutcome.Failed("modelo NPU desconhecido: ${pkg.id}")
                        if (model == WhisperLocalModel.V3TURBO) {
                            val out = WhisperOrtNpuPacote.instalar(
                                app,
                                cancelado = cancel,
                                onProgresso = { p ->
                                    progress(
                                        if (p.total > 0) ((p.baixados * 100) / p.total).toInt().coerceIn(0, 100) else 0,
                                        p.fase,
                                    )
                                },
                            )
                            return out.fold(
                                onSuccess = { WhisperInstallOrchestrator.StepOutcome.Ok },
                                onFailure = { error -> npiFailure(error, cancel) },
                            )
                        }
                        val out = WhisperNpuFloatInstalador.instalar(
                            app,
                            model.ortModel,
                            cancelado = cancel,
                            onProgresso = { p ->
                                progress(
                                    if (p.total > 0) ((p.baixados * 100) / p.total).toInt().coerceIn(0, 100) else 0,
                                    p.fase.name.lowercase(),
                                )
                            },
                        )
                        return out.fold(
                            onSuccess = { WhisperInstallOrchestrator.StepOutcome.Ok },
                            onFailure = { error -> npiFailure(error, cancel) },
                        )
                    }
                },
            ),
        )
    }

    private fun npiFailure(error: Throwable, cancel: () -> Boolean): WhisperInstallOrchestrator.StepOutcome {
        if (error is WhisperOrtNpuPacote.Cancelado ||
            error is WhisperNpuFloatInstalador.Cancelado ||
            error is WhisperNpuFloatInstalador.CanceladoAntesDoCommit ||
            cancel()
        ) {
            return WhisperInstallOrchestrator.StepOutcome.Cancelled
        }
        return WhisperInstallOrchestrator.StepOutcome.Failed(error.message ?: error.javaClass.simpleName)
    }

    private fun nativeInstaller(app: Context) = object : WhisperInstallOrchestrator.PackageInstaller {
        override fun install(
            pkg: WhisperInstallPackage,
            cancel: () -> Boolean,
            progress: (Int, String) -> Unit,
        ): WhisperInstallOrchestrator.StepOutcome {
            val out = NativeDependencyManager.install(app) { p ->
                val pct = if (p.total > 0) ((p.downloaded * 100) / p.total).toInt() else 0
                progress(pct, p.stage)
            }
            return out.fold(
                onSuccess = { WhisperInstallOrchestrator.StepOutcome.Ok },
                onFailure = { error ->
                    if (cancel()) WhisperInstallOrchestrator.StepOutcome.Cancelled
                    else WhisperInstallOrchestrator.StepOutcome.Failed(error.message ?: "falha ao instalar os componentes nativos")
                },
            )
        }
    }

    private fun sileroInstaller(app: Context) = object : WhisperInstallOrchestrator.PackageInstaller {
        override fun install(
            pkg: WhisperInstallPackage,
            cancel: () -> Boolean,
            progress: (Int, String) -> Unit,
        ): WhisperInstallOrchestrator.StepOutcome {
            // O Silero vem dentro do ZIP dos nativos; a instalação é a mesma.
            progress(0, "Instalando o Silero VAD (vem no pacote dos componentes nativos)")
            val out = NativeDependencyManager.install(app) { p ->
                val pct = if (p.total > 0) ((p.downloaded * 100) / p.total).toInt() else 0
                progress(pct, p.stage)
            }
            if (out.isFailure) {
                val error = out.exceptionOrNull()
                return if (cancel()) WhisperInstallOrchestrator.StepOutcome.Cancelled
                else WhisperInstallOrchestrator.StepOutcome.Failed(error?.message ?: "falha ao instalar os componentes nativos")
            }
            val file = runCatching { NativeDependencyManager.sileroModelFile(app) }.getOrNull()
            if (file == null || !file.isFile || file.length() <= 100_000L) {
                return WhisperInstallOrchestrator.StepOutcome.Failed(
                    "o pacote nativo não deixou o Silero VAD instalado (arquivo ausente ou incompleto)"
                )
            }
            return WhisperInstallOrchestrator.StepOutcome.Ok
        }
    }

    /**
     * INT-4A §2.2/§3.4 — outro motor ou a página antiga ainda usa o QAIRT?
     * O LocalAsr Qualcomm NPU instalado e a escolha NPU/HYBRID da página
     * antiga seguram o QAIRT; nesse caso `externalReferences` leva `qairt` e a
     * remoção o mantém.
     */
    fun otherEnginesNeedQairt(context: Context): Boolean {
        val localNpu = runCatching {
            val manifest = LocalAsrHost.manifest(context)
            LocalAsrHost.installer(context).packageInstalledQuick("qualcomm-npu", manifest)
        }.getOrDefault(false)
        if (localNpu) return true
        val hardware = runCatching {
            context.getSharedPreferences("whisper", Context.MODE_PRIVATE)
                .getString(WhisperSelectors.PREF_ORT_HARDWARE, null)
        }.getOrNull()
        return hardware == WhisperSelectors.Hardware.NPU.name || hardware == WhisperSelectors.Hardware.HYBRID.name
    }

    fun externalReferences(context: Context): Set<String> =
        if (otherEnginesNeedQairt(context)) setOf(WhisperPackageKind.QAIRT.id) else emptySet()

    /**
     * INT-4A §3.4 — executa o [plan.removed] no disco. Chamar com a reserva de
     * uso já adquirida (quem chama é a tela). Nunca apaga nativos/Silero
     * (o plano não os inclui) e nunca sai da raiz esperada de cada pacote.
     */
    fun remove(context: Context, plan: WhisperRemovalPlan): RemovalResult {
        val app = context.applicationContext
        val removed = ArrayList<String>()
        for (pkg in plan.removed) {
            val why: String? = when (pkg.kind) {
                WhisperPackageKind.GGML -> {
                    val model = WhisperLocalModel.entries.firstOrNull { "ggml:${it.key}" == pkg.id }
                    if (model == null) "modelo ggml desconhecido: ${pkg.id}"
                    else removeGgml(app, model)
                }
                WhisperPackageKind.ORT_MODEL -> {
                    val model = WhisperLocalModel.entries.firstOrNull { "ort-model:${it.ortModel}" == pkg.id }
                    if (model == null) "modelo ORT desconhecido: ${pkg.id}"
                    else removeOrt(app, model)
                }
                WhisperPackageKind.NPU_MODEL -> {
                    val model = WhisperLocalModel.entries.firstOrNull { "npu-model:${it.ortModel}" == pkg.id }
                    if (model == null) "modelo NPU desconhecido: ${pkg.id}"
                    else removeNpu(app, model)
                }
                WhisperPackageKind.QAIRT -> removeQairt(app)
                WhisperPackageKind.NATIVE ->
                    "componentes nativos não são removidos por esta tela"
                WhisperPackageKind.SILERO ->
                    "Silero VAD não é removido por esta tela"
            }
            if (why != null) return RemovalResult(false, why, removed)
            removed += pkg.id
        }
        return RemovalResult(true, "arquivos removidos: ${removed.size}", removed)
    }

    private fun removeGgml(app: Context, model: WhisperLocalModel): String? {
        val dir = ggmlDir(app)
        val final = File(dir, model.ggmlFileName)
        val part = File(dir, model.ggmlFileName + ".part")
        val meta = File(part.path + ".meta.json")
        return apagar(final, dir) ?: apagar(part, dir) ?: apagar(meta, dir)
    }

    private fun removeOrt(app: Context, model: WhisperLocalModel): String? {
        val root = WhisperOrtPackageFlow.raiz(app)
        val identity = WhisperOrtModelCatalog.identity(model.ortModel)
        val chaves = runCatching { WhisperOrtPackageInstaller.versoesDoModelo(root, identity) }.getOrElse {
            return "não consegui ler as versões do pacote ORT de ${model.title}: ${it.message}"
        }
        val emUso = WhisperOrtPackageInstaller.inUseVersions(root)
        for (chave in chaves) {
            if (!WhisperOrtPackageInstaller.removerVersao(root, chave, emUso)) {
                return "versão ORT ${chave.take(12)} de ${model.title} está em uso; nada foi apagado"
            }
        }
        return null
    }

    private fun removeNpu(app: Context, model: WhisperLocalModel): String? {
        if (model == WhisperLocalModel.V3TURBO) {
            val root = WhisperOrtNpuPacote.raiz(app)
            return apagar(root, root) ?: apagar(File(root, "active"), root)
        }
        val contrato = WhisperNpuFloatPacotes.contratoComPacote(model.ortModel)
            ?: return "modelo sem pacote NPU por modelo: ${model.title}"
        val raiz = WhisperNpuFloatPacotes.raiz(app, contrato.tipo)
        val alvo = File(raiz, contrato.id)
        return apagar(alvo, raiz)
    }

    private fun removeQairt(app: Context): String? {
        val dir = QairtDependencyManager.packageDir(app)
        val pai = dir.parentFile ?: return "diretório do QAIRT sem pai"
        return apagar(dir, pai)
    }

    /** Apaga [alvo] só se `alvo` ou seu conteúdo estiver dentro de [raiz]; `null` = ok. */
    private fun apagar(alvo: File, raiz: File): String? {
        if (!alvo.exists()) return null
        val canonAlvo = runCatching { alvo.canonicalFile }.getOrNull() ?: return "caminho inválido: ${alvo.path}"
        val canonRaiz = runCatching { raiz.canonicalFile }.getOrNull() ?: return "raiz inválida: ${raiz.path}"
        if (canonAlvo != canonRaiz && !canonAlvo.path.startsWith(canonRaiz.path + File.separator)) {
            return "caminho fora da raiz esperada: ${alvo.path}"
        }
        return if (alvo.deleteRecursively()) null else "não foi possível apagar ${alvo.path}"
    }
}
