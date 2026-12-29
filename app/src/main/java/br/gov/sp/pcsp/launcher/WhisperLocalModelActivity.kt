package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import java.util.concurrent.atomic.AtomicLong

/**
 * INT-4A §3.2–§3.4 — **detalhe do modelo Whisper local** (tela "Rotas").
 *
 * Uma linha por rota (whisper.cpp, Onnx RT CPU, NPU e HYBRID), com o estado
 * vindo de [WhisperLocalRouteFacts], o motivo, quanto falta baixar e **só as
 * ações possíveis**: Instalar (quando falta/corrompeu), Usar esta rota (quando
 * pronta e ainda não escolhida) e Remover (quando o
 * [WhisperRemovalPlanner] deixa). Também "Remover modelo" e "Detalhes" (SHA,
 * ABI e nomes de arquivo ficam lá). A rota escolhida vale para os dois
 * microfones; nenhuma é sugerida.
 *
 * Instalação: um único [WhisperInstallOrchestrator] via
 * [WhisperLocalAndroid.installer] dentro de `LocalAsrOperations`, na chave do
 * modelo — sair não interrompe, e voltar mostra o progresso. Cancelar mantém o
 * que terminou; falha mostra o motivo e "Tentar de novo" recalcula o plano dos
 * fatos (não baixa de novo o que está íntegro). No fim os fatos são recolhidos
 * de novo e a rota só aparece pronta se estiver.
 *
 * Remoção: o diálogo lista o que sai, o que fica e por quê, quanto libera e o
 * aviso dos dois microfones; a reserva de uso é tomada antes de apagar
 * (`LocalAsrOperations.tryReserve`) e recusa com motivo se há transcrição em
 * andamento. Depois, se o modelo ficar sem rota pronta, o lote o descarta, mas
 * a rota escolhida nunca é trocada por outra.
 */
class WhisperLocalModelActivity : AppCompatActivity() {

    private var model: WhisperLocalModel? = null
    private var packageKey: String = ""
    private var installJobKey: String = ""

    private lateinit var statusText: TextView
    private lateinit var workText: TextView
    private lateinit var workProgress: ProgressBar
    private lateinit var cancelButton: Button
    private lateinit var messageText: TextView
    private lateinit var retryButton: Button
    private lateinit var routesContainer: LinearLayout
    private lateinit var removeModelButton: Button
    private lateinit var removeModelReason: TextView
    private lateinit var detailsButton: Button
    private lateinit var detailsText: TextView
    private lateinit var creditsButton: Button

    @Volatile private var facts: WhisperRouteFacts? = null
    @Volatile private var packageFacts: Map<String, WhisperPackageFact> = emptyMap()
    @Volatile private var externalRefs: Set<String> = emptySet()
    @Volatile private var lastRoute: PreviewBlockRoute? = null
    @Volatile private var removing = false
    private var detailsVisible = false
    private var observing = false
    private val generation = AtomicLong(0)

    private val listener: (String, String) -> Unit = { key, _ ->
        if (key == packageKey || key == "work:$packageKey" || key == "work-message:$packageKey") {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (key == packageKey) {
                    when (LocalAsrHost.operations().stateOf(packageKey)) {
                        "DONE", "FAILED", "CANCELLED" -> refreshFacts()
                    }
                }
                renderWork()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        val found = WhisperLocalCatalog.modelFor(intent.getStringExtra(EXTRA_MODEL_ID))
        if (found == null) {
            finish()
            return
        }
        model = found
        packageKey = WhisperModelKey.forModel(found)
        installJobKey = "install:$packageKey"
        setContentView(R.layout.activity_whisper_local_model)
        statusText = findViewById(R.id.whisper_detail_status)
        workText = findViewById(R.id.whisper_detail_work)
        workProgress = findViewById(R.id.whisper_detail_progress)
        cancelButton = findViewById(R.id.whisper_detail_cancel)
        messageText = findViewById(R.id.whisper_detail_message)
        retryButton = findViewById(R.id.whisper_detail_retry)
        routesContainer = findViewById(R.id.whisper_routes)
        removeModelButton = findViewById(R.id.whisper_remove_model)
        removeModelReason = findViewById(R.id.whisper_remove_model_reason)
        detailsButton = findViewById(R.id.whisper_details_button)
        detailsText = findViewById(R.id.whisper_details_text)
        creditsButton = findViewById(R.id.whisper_credits_button)
        findViewById<TextView>(R.id.whisper_detail_title).text = found.displayName
        applyModelWarning(found)
        findViewById<ImageButton>(R.id.whisper_detail_back).setOnClickListener { finish() }
        listOf(cancelButton, retryButton, removeModelButton, detailsButton, creditsButton).forEach { it.styleModelButton() }
        creditsButton.setOnClickListener { showCredits() }

        cancelButton.setOnClickListener {
            LocalAsrHost.operations().cancel(installJobKey)
            renderWork()
        }
        retryButton.setOnClickListener {
            lastRoute?.let { confirmInstall(it) }
        }
        removeModelButton.setOnClickListener { confirmRemoval(null) }
        detailsButton.setOnClickListener {
            detailsVisible = !detailsVisible
            detailsText.visibility = if (detailsVisible) View.VISIBLE else View.GONE
            if (detailsVisible) renderDetails()
        }
    }

    /**
     * INT-11 §4 — aviso vermelho do modelo no topo do detalhe (o mesmo do
     * cartão): todo modelo do Whisper tem o seu, instalado ou não. É só texto
     * e visibilidade; não bloqueia ação, não abre diálogo e não troca rota.
     */
    private fun applyModelWarning(model: WhisperLocalModel) {
        val warning = findViewById<TextView>(R.id.whisper_detail_precision_warning)
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        warning.text = if (WhisperOrtHtpAdmissao.normalizarSoc(soc) == WhisperOrtHtpAdmissao.SOC_SM8850) {
            WhisperModelWarnings.cardSm8850(model)
        } else {
            WhisperModelWarnings.detailHeader(model, npuCompativel())
        }
        warning.visibility = if (warning.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    /** INT-11 §4 — mesma compatibilidade de NPU do produto e da cadência. */
    private fun npuCompativel(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            WhisperOrtHtpAdmissao.socDe(Build.SOC_MODEL)?.habilitado == true &&
            WhisperOrtHtpAdmissao.fabricanteAdmitido(Build.SOC_MANUFACTURER)

    override fun onStart() {
        super.onStart()
        observing = true
        LocalAsrHost.operations().addListener(listener)
    }

    override fun onStop() {
        observing = false
        LocalAsrHost.operations().removeListener(listener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        renderWork()
        refreshFacts()
    }

    // ---------------------------------------------------------------- fatos

    private fun refreshFacts() {
        val alvo = model ?: return
        if (packageKey.isEmpty()) return
        val gen = generation.incrementAndGet()
        val app = applicationContext
        LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey("whisper-facts:$packageKey")) {
            val f = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
            val pf = if (f != null) {
                runCatching { WhisperLocalRouteFacts.packageFactsWithSizes(app, f) }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            val ext = runCatching { WhisperLocalAndroid.externalReferences(app) }.getOrDefault(emptySet())
            runOnUiThread {
                if (gen != generation.get() || isFinishing || isDestroyed) return@runOnUiThread
                if (f == null) {
                    statusText.text = "Não consegui ler o estado dos pacotes do Whisper."
                } else {
                    facts = f
                    packageFacts = pf
                    externalRefs = ext
                    render()
                }
                renderWork()
            }
        }
    }

    // --------------------------------------------------------------- desenho

    private fun render() {
        val model = model ?: return
        val f = facts ?: return
        val decisions = WhisperLocalRoutes.decideAll(model, f)
        val stored = LocalAsrSettings.whisperRouteId(model)
        val choice = WhisperLocalRoutes.choose(model, decisions, stored)
        statusText.text = when (choice.status) {
            WhisperRouteChoiceStatus.USAR ->
                "Rota em uso nos dois microfones: ${choice.displayName}. " +
                    "${decisions.count { it.status == WhisperRouteStatus.PRONTA }} rota(s) pronta(s)."
            WhisperRouteChoiceStatus.PEDIR_ESCOLHA ->
                "Nenhuma rota escolhida — ${choice.reason}"
            WhisperRouteChoiceStatus.INDISPONIVEL ->
                if (stored != null) {
                    "Rota escolhida indisponível: " +
                        choice.reason.removePrefix("rota gravada indisponível: ")
                } else "Nenhuma rota pronta para ${model.title}."
        }
        val installing = LocalAsrHost.operations().stateOf(packageKey) == "INSTALLING"
        routesContainer.removeAllViews()
        for (decision in decisions) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_whisper_route, routesContainer, false)
            val route = decision.route
            val installPlan = WhisperInstallPlanner.forRoute(model, route, f, packageFacts)
            val removalPlan = WhisperRemovalPlanner.plan(
                model = model,
                route = route,
                facts = f,
                packageFacts = packageFacts,
                externalReferences = externalRefs,
            )
            // INT-4B §2.5 — o `.part` do ggml é visível no detalhe e tem as
            // mesmas ações do cartão (Continuar e Apagar download).
            val pausado = if (route == PreviewBlockRoute.WHISPER_CPP &&
                decision.status != WhisperRouteStatus.PRONTA
            ) {
                WhisperGgmlPartials.of(WhisperLocalAndroid.ggmlDir(this), model)
            } else null
            row.findViewById<TextView>(R.id.route_name).text = WhisperLocalRoutes.screenName(route)
            row.findViewById<TextView>(R.id.route_state).text = when {
                pausado != null -> "Download pausado"
                decision.status == WhisperRouteStatus.PRONTA -> "Pronta"
                decision.status == WhisperRouteStatus.INCOMPATIVEL -> "Incompatível"
                decision.corruptPackages.isNotEmpty() -> "Corrompida"
                else -> "Não instalada"
            }
            row.findViewById<TextView>(R.id.route_reason).text = decision.reason
            // INT-11 §4 — linha vermelha própria da rota com limitação
            // importante; rota sem limitação relevante fica sem linha.
            row.findViewById<TextView>(R.id.route_warning).apply {
                val aviso = if (WhisperOrtHtpAdmissao.normalizarSoc(f.socModel) == WhisperOrtHtpAdmissao.SOC_SM8850) {
                    WhisperModelWarnings.routeWarningSm8850(model, route)
                } else {
                    WhisperModelWarnings.routeWarning(model, route, npuCompativel())
                }
                text = aviso.orEmpty()
                visibility = if (aviso.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            row.findViewById<TextView>(R.id.route_size).apply {
                text = when {
                    pausado != null -> pausado.text
                    decision.status == WhisperRouteStatus.INCOMPATIVEL -> ""
                    decision.status == WhisperRouteStatus.PRONTA -> "Instalada — nada a baixar."
                    installPlan.remainingBytes > 0L ->
                        "Falta baixar ${DownloadSizeFormat.legivel(installPlan.remainingBytes)}." +
                            if (decision.corruptPackages.isNotEmpty()) " Há pacote corrompido." else ""
                    else -> "Há pacote corrompido; a instalação confere e refaz."
                }
                visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            }

            val actions = row.findViewById<LinearLayout>(R.id.route_actions)
            fun addAction(label: String, enabled: Boolean, onClick: () -> Unit) {
                val b = Button(this).apply {
                    text = label
                    styleModelButton()
                    isEnabled = enabled
                    setOnClickListener { onClick() }
                }
                actions.addView(
                    b,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) },
                )
            }
            if (pausado != null) {
                addAction("Continuar", !installing && !removing) { confirmInstall(route) }
                addAction("Apagar download", !installing && !removing) {
                    confirmDeleteDownload(model, pausado)
                }
            } else if (decision.status != WhisperRouteStatus.INCOMPATIVEL &&
                decision.status != WhisperRouteStatus.PRONTA
            ) {
                addAction("Instalar", !installing && !removing) { confirmInstall(route) }
            }
            if (decision.status == WhisperRouteStatus.PRONTA) {
                val emUso = stored == route.id
                addAction(if (emUso) "Em uso" else "Usar esta rota", !emUso && !installing && !removing) {
                    val ok = LocalAsrSettings.selectWhisperRoute(model, route.id)
                    Toast.makeText(
                        this,
                        if (ok) "Rota definida para os dois microfones: ${WhisperLocalRoutes.screenName(route)}"
                        else "Não consegui salvar a rota.",
                        Toast.LENGTH_LONG,
                    ).show()
                    render()
                }
            }
            val removeReason = row.findViewById<TextView>(R.id.route_remove_reason)
            if (removalPlan.allowed) {
                addAction("Remover", !installing && !removing) { confirmRemoval(route) }
            } else if (decision.status == WhisperRouteStatus.PRONTA || decision.corruptPackages.isNotEmpty()) {
                // Só explica a recusa quando há algo desta rota instalado; rota
                // nunca instalada não precisa dizer que os nativos ficam.
                removeReason.visibility = View.VISIBLE
                removeReason.text = "Remover indisponível: ${removalPlan.reason}"
            }
            actions.visibility = if (actions.childCount == 0) View.GONE else View.VISIBLE
            routesContainer.addView(row)
        }

        val modelPlan = WhisperRemovalPlanner.plan(
            model = model,
            route = null,
            facts = f,
            packageFacts = packageFacts,
            externalReferences = externalRefs,
        )
        removeModelButton.visibility =
            if (modelPlan.allowed && !installing && !removing) View.VISIBLE else View.GONE
        removeModelButton.setOnClickListener { confirmRemoval(null) }
        removeModelReason.text = when {
            modelPlan.allowed -> ""
            modelPlan.requested.none {
                it.kind == WhisperPackageKind.GGML ||
                    it.kind == WhisperPackageKind.ORT_MODEL ||
                    it.kind == WhisperPackageKind.NPU_MODEL
            } -> modelPlan.reason
            else -> "Não dá para remover o modelo: ${modelPlan.reason}"
        }
        removeModelReason.visibility = if (removeModelReason.text.isBlank()) View.GONE else View.VISIBLE
        if (detailsVisible) renderDetails()
    }

    private fun renderDetails() {
        val model = model ?: return
        val f = facts ?: return
        val descriptor = runCatching { WhisperOrtModelCatalog.conjuntoPara(model.ortModel) }
            .getOrDefault(emptyList())
        detailsText.text = buildString {
            append("ABI: ${f.abi}\n")
            append("Android API: ${f.sdkInt}\n")
            append("SoC: ${f.socManufacturer ?: "?"} ${f.socModel ?: "?"}\n")
            // INT-26 — o pacote NPU DO APARELHO: SoC, tamanho e estado do que
            // está em disco (o mesmo tamanho que o plano de download usa).
            npuPackageSummary(f)?.let { append(it) }
            append("Arquivo ggml: ${model.ggmlFileName} (${model.ggmlBytes} bytes)\n")
            append("SHA-256 ggml: ${model.ggmlSha256}\n")
            append("Pacote Onnx RT (${model.ortModel}):\n")
            for (entry in descriptor) {
                append("  ${entry.name} — ${entry.sizeBytes} bytes — ${entry.sha256}\n")
            }
            append("Rota gravada: ${LocalAsrSettings.whisperRouteId(model) ?: "nenhuma"}\n")
            append("Arquivos ORT ficam em ${WhisperOrtPackageFlow.raiz(this@WhisperLocalModelActivity).path}\n")
            append("ggml em ${WhisperLocalAndroid.ggmlDir(this@WhisperLocalModelActivity).path}\n")
            // INT-4B §2.7 — o motivo técnico da última falha fica só aqui.
            val detalheTecnico = LocalAsrHost.operations().technicalDetail(packageKey)
            if (!detalheTecnico.isNullOrBlank()) {
                append("\nÚltimo detalhe técnico: $detalheTecnico\n")
            }
        }
    }

    private fun renderWork() {
        if (!::workText.isInitialized) return
        val ops = LocalAsrHost.operations()
        val state = ops.stateOf(packageKey)
        val installing = state == "INSTALLING"
        val progress = ops.workProgress(packageKey)
        val msg = ops.workMessage(packageKey)
        val cancelRequested = ops.cancelled(installJobKey)
        workText.visibility = if (installing) View.VISIBLE else View.GONE
        workProgress.visibility = if (installing) View.VISIBLE else View.GONE
        cancelButton.visibility = if (installing) View.VISIBLE else View.GONE
        if (installing) {
            workText.text = if (progress != null) "${progress.percent}% — ${progress.label}" else "Preparando…"
            workProgress.progress = progress?.percent ?: 0
            cancelButton.text = if (cancelRequested) "Cancelando…" else "Cancelar"
            cancelButton.isEnabled = !cancelRequested
        }
        val showMessage = !installing && !msg.isNullOrBlank()
        messageText.visibility = if (showMessage) View.VISIBLE else View.GONE
        if (showMessage) messageText.text = msg
        val showRetry = showMessage && (state == "FAILED" || state == "CANCELLED") &&
            lastRoute != null && !removing
        retryButton.visibility = if (showRetry) View.VISIBLE else View.GONE
        if (showRetry) retryButton.isEnabled = true
        if (detailsVisible) renderDetails()
    }

    // -------------------------------------------------------------- instalar

    private fun confirmInstall(route: PreviewBlockRoute) {
        val model = model ?: return
        val app = applicationContext
        LocalAsrHost.operations().submitOnce(
            LocalAsrOperations.sessionKey("whisper-install-plan:$packageKey:${route.id}")
        ) {
            val f = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
            val pf = if (f != null) {
                runCatching { WhisperLocalRouteFacts.packageFactsWithSizes(app, f) }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (f == null) {
                    Toast.makeText(this, "Não consegui ler o estado dos pacotes.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                facts = f
                packageFacts = pf
                render()
                val plan = WhisperInstallPlanner.forRoute(model, route, f, pf)
                if (!plan.compatible) {
                    AlertDialog.Builder(this).setTitle("Rota indisponível")
                        .setMessage(plan.reason).setPositiveButton("OK", null).show()
                    return@runOnUiThread
                }
                if (plan.filesToDownload.isEmpty()) {
                    Toast.makeText(this, "Nada a baixar: os pacotes desta rota já estão no aparelho.", Toast.LENGTH_LONG).show()
                    refreshFacts()
                    return@runOnUiThread
                }
                showInstallPlan(model, route, plan)
            }
        }
    }

    private fun showInstallPlan(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        plan: WhisperInstallPlan,
    ) {
        // INT-4B §2.4 — a conta vem dos instaladores e olha o disco de cada
        // pacote (interno para ZIP/extração/ORT/NPU; externo para o ggml).
        val space = WhisperLocalAndroid.spaceFor(this, plan)
        val temNativos = plan.filesToDownload.any { it.kind == WhisperPackageKind.NATIVE }
        val itens = plan.filesToDownload
            // O Silero viaja no ZIP dos nativos; listar "0 B" só confundiria.
            .filter { it.kind != WhisperPackageKind.SILERO || !temNativos }
            .joinToString("\n") { pkg ->
                if (pkg.kind == WhisperPackageKind.SILERO) {
                    "• Silero VAD (incluído nos componentes nativos)"
                } else {
                    "• ${friendlyPackage(pkg)} — ${DownloadSizeFormat.legivel(pkg.bytes)}"
                }
            }
        val avisoRede = runCatching { WhisperOrtNpuPacote.politicaDeRede(this) }.getOrNull()
        val msg = buildString {
            append(itens)
            append("\n\nTotal a baixar: ${DownloadSizeFormat.legivel(plan.remainingBytes)}")
            append("\nEspaço necessário: ${DownloadSizeFormat.legivel(space.totalRequired)}")
            append(" (${DownloadSizeFormat.legivel(space.internalRequired)} interno")
            if (space.externalRequired > 0L) append(" + ${DownloadSizeFormat.legivel(space.externalRequired)} externo")
            append(")")
            append("\nEspaço livre: ${DownloadSizeFormat.legivel(space.internalFree)} interno")
            if (space.externalRequired > 0L) append(" · ${DownloadSizeFormat.legivel(space.externalFree)} externo")
            if (avisoRede == "rede medida") {
                append("\n\nRede medida: este download consome ")
                append("${DownloadSizeFormat.legivel(plan.remainingBytes)} dos seus dados móveis.")
            }
        }
        if (!space.ok) {
            val faltas = buildList {
                if (space.internalMissing > 0L) {
                    add("${DownloadSizeFormat.legivel(space.internalMissing)} no armazenamento interno")
                }
                if (space.externalMissing > 0L) {
                    add("${DownloadSizeFormat.legivel(space.externalMissing)} no externo")
                }
            }.joinToString(" e ")
            AlertDialog.Builder(this)
                .setTitle("Espaço insuficiente")
                .setMessage("Faltam $faltas. Libere espaço e tente de novo.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Instalar ${model.displayName} — ${WhisperLocalRoutes.screenName(route)}")
            .setMessage(msg)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Instalar") { _, _ -> startInstall(model, route) }
            .show()
    }

    private fun startInstall(model: WhisperLocalModel, route: PreviewBlockRoute) {
        lastRoute = route
        // INT-4B §2.5 — o mesmo job único usado pelo "Continuar" do cartão.
        val submitted = WhisperLocalAndroid.startInstallJob(
            context = applicationContext,
            model = model,
            route = route,
            ops = LocalAsrHost.operations(),
            packageKey = packageKey,
            jobKey = installJobKey,
        )
        if (submitted == null) {
            Toast.makeText(this, "Já existe uma instalação em andamento para ${model.displayName}.", Toast.LENGTH_SHORT).show()
        }
    }

    // --------------------------------------------------------------- remover

    private fun confirmRemoval(route: PreviewBlockRoute?) {
        val model = model ?: return
        val app = applicationContext
        LocalAsrHost.operations().submitOnce(
            LocalAsrOperations.sessionKey("whisper-removal-plan:$packageKey:${route?.id ?: "modelo"}")
        ) {
            val f = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
            val pf = if (f != null) {
                runCatching { WhisperLocalRouteFacts.packageFactsWithSizes(app, f) }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            val ext = runCatching { WhisperLocalAndroid.externalReferences(app) }.getOrDefault(emptySet())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (f == null) {
                    Toast.makeText(this, "Não consegui ler o estado dos pacotes.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                facts = f
                packageFacts = pf
                externalRefs = ext
                render()
                val plan = WhisperRemovalPlanner.plan(model, route, f, pf, externalReferences = ext)
                if (!plan.allowed) {
                    AlertDialog.Builder(this)
                        .setTitle("Não é possível remover")
                        .setMessage(plan.reason)
                        .setPositiveButton("OK", null)
                        .show()
                    return@runOnUiThread
                }
                showRemovalDialog(model, route, plan)
            }
        }
    }

    private fun showRemovalDialog(
        model: WhisperLocalModel,
        route: PreviewBlockRoute?,
        plan: WhisperRemovalPlan,
    ) {
        val titulo = if (route == null) "Remover ${model.displayName}"
        else "Remover ${WhisperLocalRoutes.screenName(route)} de ${model.displayName}"
        val msg = buildString {
            append("Sai:\n")
            for (pkg in plan.removed) append("• ${friendlyPackage(pkg)} — ${DownloadSizeFormat.legivel(pkg.bytes)}\n")
            append("\nFica:\n")
            if (plan.kept.isEmpty()) {
                append("• nada\n")
            } else {
                for (pkg in plan.kept) {
                    // INT-4B §2.7 — o Silero já vem dentro dos componentes
                    // nativos; não listar os dois como itens separados.
                    if (pkg.kind == WhisperPackageKind.SILERO &&
                        plan.kept.any { it.kind == WhisperPackageKind.NATIVE }
                    ) continue
                    append("• ${friendlyPackage(pkg)} — ${plan.keptReasons[pkg.id] ?: "em uso"}\n")
                }
            }
            append("\nLibera: ${DownloadSizeFormat.legivel(plan.freedBytes)}\n\n")
            append(plan.warning)
        }
        AlertDialog.Builder(this)
            .setTitle(titulo)
            .setMessage(msg)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Remover") { _, _ ->
                val lease = LocalAsrOperations.tryReserve()
                if (lease == null) {
                    AlertDialog.Builder(this)
                        .setTitle("Transcrição em andamento")
                        .setMessage(
                            "Não removi nada: há uma transcrição em andamento agora. " +
                                "Espere terminar ou cancele a transcrição e tente de novo."
                        )
                        .setPositiveButton("OK", null)
                        .show()
                } else {
                    startRemoval(model, route, plan, lease)
                }
            }
            .show()
    }

    private fun startRemoval(
        model: WhisperLocalModel,
        route: PreviewBlockRoute?,
        plan: WhisperRemovalPlan,
        lease: LocalAsrOperations.Lease,
    ) {
        removing = true
        render()
        val app = applicationContext
        LocalAsrHost.operations().submitOnce("whisper-remove:${model.key}:${route?.id ?: "modelo"}") {
            var falha: String? = null
            var removidos: List<String> = emptyList()
            try {
                val r = WhisperLocalAndroid.remove(app, plan)
                if (r.ok) {
                    removidos = r.removedIds
                    // Mensagem/progresso de instalação anterior não vale mais
                    // depois que os arquivos saíram.
                    LocalAsrHost.operations().clearWork(packageKey)
                    LocalAsrHost.operations().setState(packageKey, "IDLE")
                    val depois = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
                    if (depois != null) {
                        val aindaPronta = WhisperLocalRoutes.decideAll(model, depois)
                            .any { it.status == WhisperRouteStatus.PRONTA }
                        if (!aindaPronta) {
                            val estado = LocalAsrSettings.readStateRaw()
                            var ids = estado.batchIds
                            ids = LocalAsrSettings.pruneBatch(ids, model.offlineId)
                            ids = LocalAsrSettings.pruneBatch(ids, model.streamId)
                            if (ids != estado.batchIds) LocalAsrSettings.setBatchIds(ids)
                        }
                    }
                } else {
                    falha = r.message
                }
            } catch (t: Throwable) {
                falha = "${t.javaClass.simpleName}: ${t.message ?: "falha ao remover"}"
            } finally {
                lease.close()
                removing = false
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (falha == null) {
                        // A remoção nunca troca a rota gravada; se ela ficou
                        // indisponível, o seletor mostra o motivo.
                        Toast.makeText(
                            this,
                            "Removido: ${plan.removed.joinToString { friendlyPackage(it) }}",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("Não removi")
                            .setMessage(falha ?: "falha desconhecida")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    refreshFacts()
                    renderWork()
                }
            }
            removidos
        }
    }

    // ------------------------------------------------------------------ pausado

    private fun confirmDeleteDownload(model: WhisperLocalModel, pausado: WhisperGgmlPartials.Paused) {
        AlertDialog.Builder(this)
            .setTitle("Apagar download")
            .setMessage(
                "Apagar o download pausado de ${model.displayName} " +
                    "(${DownloadSizeFormat.legivel(pausado.bytes)} já baixados)?"
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Apagar download") { _, _ ->
                val apagou = WhisperGgmlPartials.delete(WhisperLocalAndroid.ggmlDir(this), model)
                Toast.makeText(
                    this,
                    if (apagou) "Download apagado." else "Não consegui apagar o download.",
                    Toast.LENGTH_LONG,
                ).show()
                refreshFacts()
            }
            .show()
    }

    // --------------------------------------------------------------- ajudantes

    private fun friendlyPackage(pkg: WhisperInstallPackage): String {
        val model = model
        return when (pkg.kind) {
            WhisperPackageKind.NATIVE -> "Componentes nativos e Silero VAD"
            WhisperPackageKind.SILERO -> "Silero VAD"
            WhisperPackageKind.GGML -> "Modelo ${model?.displayName ?: pkg.label}"
            WhisperPackageKind.ORT_MODEL -> "Modelo ${model?.displayName ?: pkg.label} para Onnx RT"
            WhisperPackageKind.NPU_MODEL -> "Pacote NPU de ${model?.displayName ?: pkg.label}"
            WhisperPackageKind.QAIRT -> "Bibliotecas NPU (QAIRT)"
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Tamanho e estado do pacote NPU do modelo no SoC do aparelho. */
    private fun npuPackageSummary(f: WhisperRouteFacts): String? {
        val model = model ?: return null
        val soc = f.socModel
        val pacote: Triple<String, Long, String> = (when (model) {
            WhisperLocalModel.V3TURBO -> WhisperOrtNpuPacote.especDoSoc(soc)?.let {
                Triple(it.soc, it.bytesZip, it.nomeZip)
            }
            else -> WhisperNpuModelos.contratoDe(model.ortModel)?.artefatoPara(soc)?.let {
                Triple(
                    it.soc,
                    it.zipBytes,
                    "sig-whisper-${it.nomeBase}-${it.soc.lowercase()}-v${it.versao}.zip",
                )
            }
        }) ?: return null
        val estado = packageFacts["npu-model:${model.ortModel}"]?.state ?: WhisperPackageState.AUSENTE
        val estadoTexto = when (estado) {
            WhisperPackageState.PRESENTE -> "presente e verificado"
            WhisperPackageState.CORROMPIDO -> "presente, inválido/corrompido"
            WhisperPackageState.AUSENTE -> "ausente"
        }
        return "Pacote NPU do aparelho (${pacote.first}): ${pacote.third} — " +
            "${DownloadSizeFormat.legivel(pacote.second)} — $estadoTexto\n"
    }

    /**
     * INT-28 §2.6 — créditos de licença do Whisper: textos MIT (OpenAI) e
     * Apache-2.0 (transformers / Qualcomm AI Hub), NOTICE com atribuições e
     * link da RAIL da Qualcomm. Lidos dos assets do próprio APK.
     */
    private fun showCredits() {
        val texto = try {
            listOf("NOTICE.txt", "LICENSE-MIT.txt", "LICENSE-APACHE-2.0.txt").joinToString("\n\n") {
                assets.open("licenses/whisper/$it").bufferedReader(Charsets.UTF_8).use { r -> r.readText() }
            }
        } catch (falha: Throwable) {
            Toast.makeText(this, "Licenças indisponíveis: ${falha.message}", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Licenças e créditos do Whisper")
            .setMessage(texto)
            .setPositiveButton("Fechar", null)
            .setNeutralButton("RAIL da Qualcomm") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.qualcomm.com/site/responsible-ai-license"),
                        ),
                    )
                }
            }
            .show()
    }

    companion object {
        const val EXTRA_MODEL_ID: String = "modelId"
    }
}
