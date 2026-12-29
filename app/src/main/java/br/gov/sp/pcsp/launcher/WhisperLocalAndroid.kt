package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.StatFs
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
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

    /**
     * INT-4B §2.4 — espaço necessário por volume. Os pacotes ZIP precisam do
     * ZIP (cache, interno) **e** do conteúdo extraído (interno); o ORT precisa
     * da cópia do staging para a versão instalada; o ggml grava no diretório
     * externo do app (dados do modelo).
     */
    data class InstallSpace(
        val internalRequired: Long,
        val externalRequired: Long,
        val internalFree: Long,
        val externalFree: Long,
    ) {
        val totalRequired: Long get() = internalRequired + externalRequired
        val ok: Boolean get() = internalFree >= internalRequired && externalFree >= externalRequired
        val internalMissing: Long get() = (internalRequired - internalFree).coerceAtLeast(0L)
        val externalMissing: Long get() = (externalRequired - externalFree).coerceAtLeast(0L)
    }

    private const val MARGEM_BYTES = 64L * 1024L * 1024L

    private val http: OkHttpClient by lazy { OkHttpClient() }

    /** SoC do aparelho; no host JVM (stub) cai no SM8550 para os testes puros. */
    private fun socAtual(): String =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            android.os.Build.SOC_MODEL ?: WhisperOrtHtpAdmissao.SOC_SM8550
        } else {
            WhisperOrtHtpAdmissao.SOC_SM8550
        }

    /** Diretório onde os ggml (e `.part`) vivem — o mesmo de `WhisperGgmlDownload`. */
    fun ggmlDir(context: Context): File =
        context.getExternalFilesDir("whisper_models") ?: File(context.filesDir, "whisper_models")

    /**
     * INT-4B §2.4 — espaço necessário para a ação inteira, somando as contas
     * dos próprios instaladores: nativos = ZIP + extração; ORT = download +
     * cópia da instalação; QAIRT e NPU = ZIP + conteúdo (735/[espacoNecessario]);
     * ggml = o que falta do arquivo. Margem de 64 MiB por pacote, como fazem
     * os instaladores que já tinham essa conta.
     *
     * @param context quando informado, desconta o `.part` do ggml já baixado.
     */
    fun requiredBytes(plan: WhisperInstallPlan, context: Context? = null): Long {
        val (internal, external) = needByVolume(plan, context)
        return internal + external
    }

    /** Conta de espaço por volume: interno (cache/files/noBackup) e externo (ggml). */
    fun needByVolume(plan: WhisperInstallPlan, context: Context? = null): Pair<Long, Long> {
        var internal = 0L
        var external = 0L
        val abi = runCatching { NativeDependencyManager.supportedAbi() ?: LocalAsrEngines.abi() }.getOrNull()
        for (pkg in plan.filesToDownload) {
            when (pkg.kind) {
                WhisperPackageKind.NATIVE -> {
                    val zip = runCatching { NativeDependencyManager.packageSpec()?.downloadBytes ?: 0L }.getOrDefault(0L)
                    val conteudo = if (abi == null) 0L else runCatching {
                        NativeDependencyManager.conteudoInstalado(abi).sumOf { it.bytes }
                    }.getOrDefault(0L)
                    internal += zip + conteudo + MARGEM_BYTES
                }
                WhisperPackageKind.SILERO -> Unit // viaja no ZIP dos nativos
                WhisperPackageKind.GGML -> {
                    val model = WhisperLocalModel.entries.firstOrNull { "ggml:${it.key}" == pkg.id }
                    val total = model?.ggmlBytes ?: pkg.bytes
                    val baixado = if (context != null && model != null) {
                        runCatching { WhisperGgmlPartials.of(ggmlDir(context), model)?.bytes ?: 0L }.getOrDefault(0L)
                    } else 0L
                    external += (total - baixado).coerceAtLeast(0L) + MARGEM_BYTES
                }
                WhisperPackageKind.ORT_MODEL -> {
                    // WhisperOrtModelDownload baixa no staging (cache) e a
                    // instalação copia para a versão em filesDir.
                    internal += 2L * pkg.bytes.coerceAtLeast(0L) + MARGEM_BYTES
                }
                WhisperPackageKind.QAIRT -> {
                    val zip = runCatching { QairtDependencyManager.downloadSize() }.getOrDefault(0L)
                    val conteudo = runCatching { QairtDependencyManager.conteudoBytes() }.getOrDefault(0L)
                    internal += zip + conteudo + MARGEM_BYTES
                }
                WhisperPackageKind.NPU_MODEL -> {
                    val model = WhisperLocalModel.entries.firstOrNull { "npu-model:${it.ortModel}" == pkg.id }
                    val soc = socAtual()
                    internal += if (model == WhisperLocalModel.V3TURBO) {
                        // Conta do próprio instalador (ZIP + 987 MB de conteúdo + margem).
                        runCatching {
                            WhisperOrtNpuPacote.espacoNecessario(
                                qairtInstalado = true, npuInstalado = false, socModelo = soc,
                            )
                        }
                            .getOrDefault(0L)
                    } else {
                        val contrato = runCatching {
                            WhisperNpuFloatPacotes.contratoComPacote(model?.ortModel, soc)
                        }.getOrNull()
                        val artefato = contrato?.artefatoParaSoc(soc)
                        if (contrato == null || artefato == null) 0L else WhisperNpuPromocao.espacoNecessario(
                            zipBytes = artefato.zipBytes,
                            bytesDescompactados = artefato.zipBytes,
                            bytesPacoteAnterior = pkg.bytes.coerceAtLeast(0L),
                            margem = WhisperNpuPromocao.MARGEM_BYTES,
                        )
                    }
                }
            }
        }
        return internal to external
    }

    /**
     * Confere o disco onde cada pacote é gravado (INT-4B §2.4): o interno
     * (cache/files/noBackupFiles) e o externo (diretório dos ggml) podem ser
     * volumes diferentes — o diálogo precisa olhar o livre de cada um.
     */
    fun spaceFor(context: Context, plan: WhisperInstallPlan): InstallSpace {
        val app = context.applicationContext
        val (internal, external) = needByVolume(plan, app)
        val internalFree = runCatching {
            StatFs(app.noBackupFilesDir.absolutePath).availableBytes
        }.getOrDefault(0L)
        val externo = ggmlDir(app).apply { mkdirs() }
        val externalFree = runCatching { StatFs(externo.absolutePath).availableBytes }.getOrDefault(0L)
        return InstallSpace(internal, external, internalFree, externalFree)
    }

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
                                socModelo = socAtual(),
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

    /**
     * INT-4B §2.5/§2.7 — instalação de UMA rota como job único (usada pelo
     * detalhe e pelo "Continuar" do cartão, que retoma o `.part` do ggml).
     *
     * A mensagem de tela é curta ([WhisperInstallFailure.userMessage]); o
     * motivo cru fica em [LocalAsrOperations.technicalDetail] para "Detalhes".
     * Devolve `null` quando já há instalação em andamento para o modelo.
     */
    fun startInstallJob(
        context: Context,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        ops: LocalAsrOperations,
        packageKey: String,
        jobKey: String,
    ): LocalAsrOperations.JobHandle<WhisperInstallOrchestrator.Result>? {
        val app = context.applicationContext
        if (ops.stateOf(packageKey) == "INSTALLING") return null
        return ops.submitPackage("install", packageKey) {
            ops.clearWork(packageKey)
            ops.publishWorkMessage(packageKey, "")
            ops.publishTechnicalDetail(packageKey, "")
            ops.setState(packageKey, "INSTALLING")
            ops.publishWork(packageKey, "Preparando…", 0)
            val f = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
            val pf = if (f != null) {
                runCatching { WhisperLocalRouteFacts.packageFactsWithSizes(app, f) }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            val plan = if (f != null) {
                WhisperInstallPlanner.forRoute(model, route, f, pf)
            } else {
                WhisperInstallPlan(
                    model, route, compatible = false,
                    reason = "não consegui ler o estado dos pacotes", packages = emptyList(),
                )
            }
            val result = installer(app).run(
                plan = plan,
                cancel = { ops.cancelled(jobKey) },
                progress = { label, pct -> ops.publishWork(packageKey, label, pct) },
                verify = {
                    val agora = WhisperLocalRouteFacts.collect(app)
                    val decision = WhisperLocalRoutes.decide(model, route, agora)
                    if (decision.status == WhisperRouteStatus.PRONTA) null
                    else "a rota não ficou pronta depois de instalar: ${decision.reason}"
                },
            )
            ops.publishTechnicalDetail(packageKey, result.message)
            ops.publishWorkMessage(
                packageKey,
                if (result.status == WhisperInstallOrchestrator.Status.FAILED) {
                    WhisperInstallFailure.userMessage(result.message, result.message)
                } else {
                    result.message
                },
            )
            ops.setState(
                packageKey,
                when (result.status) {
                    WhisperInstallOrchestrator.Status.DONE -> "DONE"
                    WhisperInstallOrchestrator.Status.CANCELLED -> "CANCELLED"
                    WhisperInstallOrchestrator.Status.FAILED -> "FAILED"
                },
            )
            result
        }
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
     * INT-4A §2.2/§3.4 + INT-4B §2.3 — outro motor ou a página antiga ainda usa
     * o QAIRT? O LocalAsr Qualcomm NPU instalado, o **Granite** instalado
     * (Turbo ou NAR, ambos usam QAIRT) e a escolha NPU/HYBRID da página antiga
     * seguram o QAIRT; nesse caso `externalReferences` leva `qairt` e a remoção
     * o mantém.
     */
    fun otherEnginesNeedQairt(context: Context): Boolean {
        val granite = runCatching {
            GraniteEngine.packageComplete(context) || GraniteNarEngine.packageComplete(context)
        }.getOrDefault(false)
        if (granite) return true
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
        val soc = socAtual()
        if (model == WhisperLocalModel.V3TURBO) {
            val root = WhisperOrtNpuPacote.raiz(app, soc)
            return apagar(root, root) ?: apagar(File(root, "active"), root)
        }
        val contrato = WhisperNpuFloatPacotes.contratoComPacote(model.ortModel, soc)
            ?: return "modelo sem pacote NPU por modelo: ${model.title}"
        val raiz = WhisperNpuFloatPacotes.raiz(app, contrato.tipo, soc)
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
