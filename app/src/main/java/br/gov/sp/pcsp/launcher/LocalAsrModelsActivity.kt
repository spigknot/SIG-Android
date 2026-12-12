package br.gov.sp.pcsp.launcher

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.StatFs
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Tela de modelos locais por categoria (§6.4): baixar nao instala.
 *
 * Uma categoria obrigatoria por abertura (`OFFLINE`/`STREAMING`); cards com
 * pros/contras obrigatorios, tamanho decimal real, estados observaveis e
 * acoes Baixar/Retomar, Cancelar download, Instalar e Excluir arquivos.
 * O Qualcomm e um card unico com sublinhas CPU e NPU gerenciaveis.
 */
class LocalAsrModelsActivity : AppCompatActivity() {

    private data class PackageCard(
        val packageId: String,
        val modelId: String,
        val title: String,
        val description: String,
        val backend: String = ""
    )

    private lateinit var cardsContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var manifest: LocalAsrManifest.Manifest
    private var category: String = CATEGORY_OFFLINE
    private val refreshGeneration = AtomicLong(0)
    private val benchmarkCancel = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_local_asr_models)
        category = intent.getStringExtra(EXTRA_CATEGORY) ?: CATEGORY_OFFLINE
        manifest = LocalAsrHost.manifest(this)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.models_title).text =
            if (category == CATEGORY_STREAMING) "Modelos locais — streaming" else "Modelos locais — offline"
        cardsContainer = findViewById(R.id.models_cards)
        statusText = findViewById(R.id.models_status)
        findViewById<Button>(R.id.models_recommend).setOnClickListener { showRecommendation() }
    }

    private var benchmarkDialog: AlertDialog? = null
    private var observing = false
    private val observer: (String, String) -> Unit = { key, value ->
        runOnUiThread {
            if (observing && !isFinishing && !isDestroyed) {
                when {
                    key.startsWith("progress:") -> {
                        val id = key.removePrefix("progress:")
                        val ops = LocalAsrHost.operations()
                        if (ops.stateOf(id) == "DOWNLOADING" && ops.stateOf(key) == value) {
                            val card = cardsContainer.findViewWithTag<View>(id)
                            card?.findViewById<TextView>(R.id.item_status)?.text = value
                            ops.progress(id)?.let { card?.findViewById<ProgressBar>(R.id.item_progress)?.progress = it.percent }
                        }
                    }
                    key == "benchmark:$category" -> when (value) {
                        "RUNNING" -> showBenchmarkProgress(key)
                        "READY" -> {
                            benchmarkDialog?.dismiss()
                            when (val result = LocalAsrHost.operations().takeResult(key)) {
                                is LocalAsrBenchmark.OfflineRun -> showOfflineBenchmarkResult(result)
                                is LocalAsrBenchmark.StreamingRun -> showStreamingBenchmarkResult(result)
                                is String -> statusText.text = result
                            }
                        }
                    }
                    !key.startsWith("benchmark:") -> refreshCards()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        observing = true
        LocalAsrHost.operations().addListener(observer)
    }

    override fun onStop() {
        observing = false
        LocalAsrHost.operations().removeListener(observer)
        benchmarkDialog?.dismiss()
        benchmarkDialog = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshCards()
    }

    // ------------------------------------------------------------------ cards

    private fun cards(): List<PackageCard> = if (category == CATEGORY_STREAMING) {
        listOf(
            PackageCard(
                "nemotron-320ms", LocalAsrCatalog.N320_ID, "Local (Nemotron 320 ms)",
                "Atualizações mais frequentes. Exige mais processamento e pode acumular atraso. " +
                    OFFLINE_FOOTER
            ),
            PackageCard(
                "nemotron-560ms", LocalAsrCatalog.N560_ID, "Local (Nemotron 560 ms)",
                "Equilíbrio entre frequência e estabilidade. Melhor resultado dos três na amostra " +
                    "em português. Pode demorar mais para exibir a primeira prévia que o de 320 ms. " +
                    OFFLINE_FOOTER
            ),
            PackageCard(
                "nemotron-1120ms", LocalAsrCatalog.N1120_ID, "Local (Nemotron 1120 ms)",
                "Blocos maiores, com mais tempo para processar cada bloco. Atualiza o texto " +
                    "com menos frequência. " + OFFLINE_FOOTER
            )
        )
    } else {
        listOf(
            PackageCard(
                "qualcomm-cpu", LocalAsrCatalog.QUALCOMM_ID, "CPU",
                "Encoder, decoder e joint na CPU.", backend = "cpu"
            ),
            PackageCard(
                "qualcomm-npu", LocalAsrCatalog.QUALCOMM_ID, "NPU",
                "Encoder HTP no aparelho compatível; decoder e joint continuam na CPU.",
                backend = "npu"
            ),
            PackageCard(
                "tagarela", LocalAsrCatalog.TAGARELA_ID, "Local (TAGARELA PT-BR)",
                "Ajustado para português brasileiro. Rápido em CPU nos testes de arquivo. " +
                    "Não dá prévias ao vivo; arquivos longos exigem memória e são processados " +
                    "em partes. " + OFFLINE_FOOTER
            )
        )
    }

    private fun refreshCards() {
        val generation = refreshGeneration.incrementAndGet()
        val snapshotCards = cards()
        val streaming = category == CATEGORY_STREAMING
        cardsContainer.removeAllViews()
        if (!streaming) {
            val header = TextView(this).apply {
                text = "Local (Qualcomm Parakeet)\n" +
                    "Para gravações e arquivos. Boa precisão na amostra; a CPU exige mais tempo " +
                    "e armazenamento. Em aparelho compatível, a NPU acelera o encoder; o restante " +
                    "continua na CPU.\n$OFFLINE_FOOTER\n" +
                    "CPU e NPU compartilham decoder, joint e tokenizer (baixados uma única vez)."
                setTextColor(android.graphics.Color.WHITE)
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 6)
            }
            val group = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF101418.toInt())
                setPadding(24, 24, 24, 24)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.bottomMargin = 24 }
            }
            group.addView(header)
            cardsContainer.addView(group)
            snapshotCards.filter { it.modelId == LocalAsrCatalog.QUALCOMM_ID }.forEach { card ->
                group.addView(inflateCard(card))
            }
            snapshotCards.filter { it.modelId != LocalAsrCatalog.QUALCOMM_ID }.forEach { card ->
                cardsContainer.addView(inflateCard(card))
            }
        } else {
            snapshotCards.forEach { cardsContainer.addView(inflateCard(it)) }
        }
        statusText.text = "Verificando pacotes…"
        LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey("refresh-cards:$category")) {
            val states = snapshotCards.associate { card ->
                card.packageId to packageUiState(card)
            }
            runOnUiThread {
                if (generation == refreshGeneration.get() && !isFinishing && !isDestroyed) {
                    statusText.text = "Toque em Baixar para descarregar; instalar é uma ação separada."
                    applyStates(snapshotCards, states)
                }
            }
        }
    }

    private data class UiState(
        val installed: Boolean,
        val downloadedComplete: Boolean,
        val partialBytes: Long,
        val totalBytes: Long,
        val remainingBytes: Long,
        val storeState: LocalAsrPackageState,
        val eligible: Boolean = true,
        val ineligibilityReason: String = ""
    )

    private fun packageUiState(card: PackageCard): UiState {
        val installer = LocalAsrHost.installer(this)
        val installed = installer.packageInstalled(card.packageId, manifest)
        val plan = LocalAsrDownloadPolicy.plan(
            manifest, listOf(card.packageId), LocalAsrEngines.abi(),
            LocalAsrHost.existingFiles(this, manifest)
        )
        val eligibility = if (card.packageId == "qualcomm-npu") {
            val facts = LocalAsrHost.npuFacts(this, installed)
            when {
                installed -> LocalAsrHardwarePolicy.npuEligibility(facts)
                plan.filesToDownload.isEmpty() -> LocalAsrHardwarePolicy.npuInstall(facts)
                else -> LocalAsrHardwarePolicy.npuDownload(facts)
            }
        } else LocalAsrHardwarePolicy.Eligibility(true)
        return UiState(
            installed = installed,
            downloadedComplete = plan.remainingBytes == 0L && plan.filesToDownload.isEmpty(),
            partialBytes = plan.totalBytes - plan.remainingBytes,
            totalBytes = plan.totalBytes,
            remainingBytes = plan.remainingBytes,
            storeState = installer.store.stateOf(card.packageId),
            eligible = eligibility.eligible,
            ineligibilityReason = eligibility.reason
        )
    }

    private fun inflateCard(card: PackageCard): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_local_asr_model, cardsContainer, false)
        view.tag = card.packageId
        view.findViewById<TextView>(R.id.item_title).text = card.title
        view.findViewById<TextView>(R.id.item_description).text = card.description
        view.findViewById<Button>(R.id.item_download).setOnClickListener {
            confirmDownload(card)
        }
        view.findViewById<Button>(R.id.item_cancel_download).setOnClickListener {
            LocalAsrHost.cancelDownload(card.packageId)
        }
        view.findViewById<Button>(R.id.item_install).setOnClickListener {
            startInstall(card)
        }
        view.findViewById<Button>(R.id.item_delete).setOnClickListener {
            confirmDelete(card)
        }
        view.findViewById<Button>(R.id.item_configure).setOnClickListener {
            showConfigureDialog(card)
        }
        view.findViewById<Button>(R.id.item_use).setOnClickListener {
            useModel(card)
        }
        return view
    }

    private fun applyStates(cards: List<PackageCard>, states: Map<String, UiState>) {
        for (card in cards) {
            val state = states[card.packageId] ?: continue
            val root = cardsContainer.findViewWithTag<View>(card.packageId) ?: continue
            val downloading = state.storeState == LocalAsrPackageState.DOWNLOADING ||
                LocalAsrHost.operations().stateOf(card.packageId) == "DOWNLOADING"
            val installing = state.storeState == LocalAsrPackageState.INSTALLING ||
                LocalAsrHost.operations().stateOf(card.packageId) == "INSTALLING"
            val status = root.findViewById<TextView>(R.id.item_status)
            status.text = when {
                !state.eligible -> "Incompatível — ${state.ineligibilityReason}"
                installing -> "Instalando…"
                downloading -> LocalAsrHost.operations().stateOf("progress:${card.packageId}") ?: "Baixando…"
                state.installed -> "Instalado"
                state.downloadedComplete -> "Baixado e verificado — toque em Instalar"
                state.partialBytes > 0L -> "Parcial — falta ${DownloadSizeFormat.legivel(state.remainingBytes)}"
                state.storeState == LocalAsrPackageState.INVALID_REPAIR -> "Inválido — reparar (instalar de novo)"
                else -> "Não instalado"
            }
            root.findViewById<TextView>(R.id.item_size).text =
                "Tamanho ${DownloadSizeFormat.legivel(state.totalBytes)}" +
                    if (state.remainingBytes > 0L && !state.installed) {
                        " · faltam ${DownloadSizeFormat.legivel(state.remainingBytes)}"
                    } else {
                        ""
                    }
            val progress = root.findViewById<ProgressBar>(R.id.item_progress)
            progress.visibility = if (downloading) View.VISIBLE else View.GONE
            if (downloading && state.totalBytes > 0) {
                progress.max = 100
                progress.progress = LocalAsrHost.operations().progress(card.packageId)?.percent
                    ?: ((state.partialBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
            }
            root.findViewById<Button>(R.id.item_download).apply {
                visibility = if (!state.installed && !downloading && !installing) View.VISIBLE else View.GONE
                text = if (state.partialBytes > 0L) "Retomar" else "Baixar"
                isEnabled = state.eligible
            }
            root.findViewById<Button>(R.id.item_cancel_download).visibility =
                if (downloading) View.VISIBLE else View.GONE
            root.findViewById<Button>(R.id.item_install).apply {
                visibility = if (!state.installed && state.downloadedComplete && !downloading && !installing) View.VISIBLE else View.GONE
                isEnabled = state.eligible
            }
            root.findViewById<Button>(R.id.item_delete).visibility =
                if (!installing && !downloading && (state.installed || state.downloadedComplete || state.partialBytes > 0L)) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            root.findViewById<Button>(R.id.item_configure).visibility =
                if (category == CATEGORY_OFFLINE) View.VISIBLE else View.GONE
            root.findViewById<Button>(R.id.item_use).visibility =
                if (state.installed && state.eligible && !installing) View.VISIBLE else View.GONE
        }
    }

    // ------------------------------------------------------------------ acoes

    private fun planFor(packageId: String) = LocalAsrDownloadPolicy.plan(
        manifest, listOf(packageId), LocalAsrEngines.abi(),
        LocalAsrHost.existingFiles(this, manifest)
    )

    private fun confirmDownload(card: PackageCard) {
        LocalAsrHost.operations().submitOnce("plan:${card.packageId}") {
            val plan = planFor(card.packageId)
            val required = LocalAsrHost.requiredBytes(applicationContext, plan)
            runOnUiThread {
                if (observing && !isFinishing && !isDestroyed) showDownloadPlan(card, plan, required)
            }
        }
    }

    private fun showDownloadPlan(card: PackageCard, plan: LocalAsrDownloadPolicy.Plan, required: Long) {
        val free = statFreeBytes()
        if (free < required) {
            AlertDialog.Builder(this)
                .setTitle("Espaço insuficiente")
                .setMessage(
                    "Necessários ${DownloadSizeFormat.legivel(required)} para download, cópia de instalação e margem. " +
                        "Livres: ${DownloadSizeFormat.legivel(free)}."
                )
                .setPositiveButton("Continuar", null)
                .show()
            return
        }
        val arquivos = plan.filesToDownload.map { file ->
            DownloadSizeFormat.Arquivo(file.key, file.bytes)
        } + plan.validSkipped.map { file ->
            DownloadSizeFormat.Arquivo(file.key, file.bytes, jaBaixado = true)
        }
        DownloadPlanDialog.confirmar(
            activity = this,
            plano = DownloadSizeFormat.Plano(
                rotulo = "Baixar ${card.title}",
                arquivos = arquivos
            ),
            prefacio = "Arquivos compartilhados entre modelos são baixados uma única vez. " +
                "Baixar não instala: a instalação é uma ação separada.",
            positivo = "Baixar",
            aoConfirmar = { startDownload(card) }
        )
    }

    private fun startDownload(card: PackageCard) {
        val app = applicationContext
        LocalAsrHost.operations().submitPackage("download", card.packageId) {
            val result = LocalAsrHost.downloadPackages(app, listOf(card.packageId)) { _, _ -> }
            if (result.status == LocalAsrDownloader.Status.FAILED) runOnUiThread {
                if (observing && !isFinishing && !isDestroyed) Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
            }
            result
        } ?: busyPackage()
    }

    private fun busyPackage() {
        Toast.makeText(this, "Já existe uma operação para este pacote.", Toast.LENGTH_SHORT).show()
    }

    private fun startInstall(card: PackageCard) {
        LocalAsrHost.operations().submitPackage("install", card.packageId) {
            val result = LocalAsrHost.installPackages(this, listOf(card.packageId))
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this,
                        if (result.success) "${card.title} instalado" else "Falha: ${result.message}",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshCards()
                }
            }
            result
        } ?: busyPackage()
    }

    private fun confirmDelete(card: PackageCard) {
        AlertDialog.Builder(this)
            .setTitle("Excluir arquivos")
            .setMessage("Excluir os arquivos instalados/baixados de ${card.title}? Arquivos compartilhados com outros modelos instalados são mantidos.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Excluir") { _, _ ->
                LocalAsrHost.operations().submitPackage("delete", card.packageId) {
                    try {
                        LocalAsrHost.deletePackage(applicationContext, card.packageId)
                        val state = LocalAsrSettings.readStateRaw()
                        val pruned = LocalAsrSettings.pruneBatch(state.batchIds, card.modelId)
                        if (pruned != state.batchIds && (card.modelId != LocalAsrCatalog.QUALCOMM_ID ||
                            card.packageId == "qualcomm-${LocalAsrSettings.qualcommBackend()}")) LocalAsrSettings.setBatchIds(pruned)
                    } catch (error: Exception) {
                        runOnUiThread { if (observing) Toast.makeText(this, "Falha ao excluir: ${error.message}", Toast.LENGTH_LONG).show() }
                    } finally {
                        runOnUiThread { if (observing && !isFinishing && !isDestroyed) refreshCards() }
                    }
                } ?: busyPackage()
            }
            .show()
    }

    private fun useModel(card: PackageCard) {
        if (category == CATEGORY_STREAMING) {
            LocalAsrSettings.setStreamId(card.modelId)
        } else {
            LocalAsrSettings.setRestId(card.modelId)
            if (card.backend.isNotBlank()) {
                LocalAsrSettings.setQualcommBackend(card.backend)
            }
        }
        Toast.makeText(this, "${card.title} selecionado", Toast.LENGTH_SHORT).show()
        refreshCards()
    }

    private fun showConfigureDialog(card: PackageCard) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 0)
        }
        val label = TextView(this).apply {
            text = if (card.backend == "npu") "Threads da CPU:" else "Threads:"
            setTextColor(android.graphics.Color.WHITE)
        }
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            val stored = when (card.modelId) {
                LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.tagarelaThreads()
                else -> LocalAsrSettings.qualcommThreads()
            }
            setText(stored.toString())
        }
        val warning = TextView(this).apply {
            setBackgroundColor(0xFFD54F.toInt())
            setTextColor(android.graphics.Color.BLACK)
            setPadding(16, 16, 16, 16)
            visibility = View.GONE
        }
        fun refreshWarning() {
            val parsed = LocalAsrSettings.parseThreads(input.text?.toString().orEmpty())
            val cores = LocalAsrSettings.cores()
            if (parsed != null && LocalAsrSettings.needsThreadWarning(parsed, cores)) {
                warning.text = LocalAsrSettings.threadWarningText(cores)
                warning.visibility = View.VISIBLE
            } else {
                warning.visibility = View.GONE
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = refreshWarning()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        refreshWarning()
        container.addView(label)
        container.addView(input)
        container.addView(warning)
        AlertDialog.Builder(this)
            .setTitle("Configurar ${card.title}")
            .setView(container)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Salvar", null)
            .create()
            .also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val parsed = LocalAsrSettings.parseThreads(input.text?.toString().orEmpty())
                        if (parsed == null) {
                            input.error = "Use um inteiro de 1 a 64"
                        } else {
                            val saved = when (card.modelId) {
                                LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.setTagarelaThreads(parsed)
                                else -> LocalAsrSettings.setQualcommThreads(parsed)
                            }
                            if (saved) dialog.dismiss()
                        }
                    }
                }
            }
            .show()
    }

    // ------------------------------------------------------------ assistente

    private fun deviceCandidates(): List<LocalAsrRecommendation.Candidate> {
        fun bytesOf(packageId: String): Long =
            LocalAsrDownloadPolicy.plan(
                manifest, listOf(packageId), LocalAsrEngines.abi(), emptyMap()
            ).requiredBytes()
        val offline = listOf(
            LocalAsrRecommendation.Candidate(
                "local.tagarela", "local.tagarela", "cpu", bytesOf("tagarela")
            ),
            LocalAsrRecommendation.Candidate(
                "local.qualcomm+cpu", "local.qualcomm", "cpu", bytesOf("qualcomm-cpu")
            ),
            LocalAsrRecommendation.Candidate(
                "local.qualcomm+npu", "local.qualcomm", "npu", bytesOf("qualcomm-npu"),
                eligible = npuEligibilityNow().eligible,
                ineligibilityReason = npuEligibilityNow().reason
            )
        )
        val streaming = listOf(
            "local.n320" to "nemotron-320ms",
            "local.n560" to "nemotron-560ms",
            "local.n1120" to "nemotron-1120ms"
        ).map { (modelId, pkg) ->
            LocalAsrRecommendation.Candidate(modelId, modelId, "", bytesOf(pkg))
        }
        return if (category == CATEGORY_STREAMING) streaming else offline
    }

    private fun showRecommendation() {
        val installedCards = cards().filter { card ->
            LocalAsrHost.installer(applicationContext).packageInstalled(card.packageId, manifest)
        }
        if (installedCards.isEmpty()) {
            showEstimate()
        } else {
            ensureBenchmarkThenRun()
        }
    }

    private fun showEstimate() {
        val cores = LocalAsrSettings.cores()
        val memory = ActivityManager.MemoryInfo().also {
            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val free = statFreeBytes()
        val lowMemory = memory.lowMemory
        val margin = maxOf(50_000_000L, free / 20)
        val estimate = if (category == CATEGORY_STREAMING) {
            LocalAsrRecommendation.estimateStreaming(
                deviceCandidates(), cores, lowMemory, free, margin
            )
        } else {
            LocalAsrRecommendation.estimateOffline(deviceCandidates(), free, margin)
        }
        val info = "Núcleos disponíveis ao app: $cores\n" +
            "ABI: ${LocalAsrEngines.abi()}\n" +
            "RAM total: ${DownloadSizeFormat.legivel(memory.totalMem)} · " +
            "disponível: ${DownloadSizeFormat.legivel(memory.availMem)}" +
            if (lowMemory) " (pouca memória)" else "" +
            "\nEspaço livre: ${DownloadSizeFormat.legivel(free)}\n" +
            "NPU: ${if (npuEligibilityNow().eligible) "compatível" else "não compatível"}"
        val suggestion = estimate.candidate?.let { candidate ->
            "Sugerido: ${candidate.routeId}\n" +
                "Espaço estimado em instalação limpa: ${DownloadSizeFormat.legivel(candidate.bytes)}"
        } ?: "Nenhum modelo cabe com margem neste aparelho."
        val reasons = estimate.reasons.joinToString("\n").ifBlank { "" }
        val builder = AlertDialog.Builder(this)
            .setTitle("Qual modelo usar?")
            .setMessage(
                "$info\n\n$suggestion\n\n${estimate.seal}" +
                    if (reasons.isNotBlank()) "\n\n$reasons" else ""
            )
            .setNegativeButton("Fechar", null)
        if (estimate.candidate != null) {
            builder.setPositiveButton("Baixar sugerido") { _, _ ->
                val pkg = LocalAsrHost.packageForRoute(estimate.candidate.routeId)
                val card = cards().firstOrNull { it.packageId == pkg }
                if (card != null) confirmDownload(card)
            }
        }
        builder.show()
    }

    private fun ensureBenchmarkThenRun() {
        val cached = LocalAsrHost.benchmarkAudioFile(this)
        if (cached != null) {
            runBenchmark(cached)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Amostra de benchmark")
            .setMessage(
                "Para testar neste aparelho é preciso baixar a amostra de benchmark " +
                    "(${DownloadSizeFormat.legivel(manifest.benchmark?.bytes ?: 0)}). " +
                    "Sem rede, a amostra em cache é reutilizada; sem cache, não há medição."
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Baixar amostra") { _, _ ->
                benchmarkCancel.set(false)
                LocalAsrHost.operations().submitOnce("benchmark-audio") {
                    val file = LocalAsrHost.downloadBenchmarkAudio(this) { benchmarkCancel.get() }
                    runOnUiThread {
                        if (file != null) {
                            runBenchmark(file)
                        } else if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "Amostra não baixada", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showBenchmarkProgress(key: String) {
        if (benchmarkDialog?.isShowing == true) return
        val progressText = TextView(this).apply {
            text = "Testando neste aparelho… um motor por vez."
            setPadding(48, 32, 48, 0)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Qual modelo usar?")
            .setView(progressText)
            .setNegativeButton("Cancelar") { _, _ -> LocalAsrHost.operations().cancel(key) }
            .setOnCancelListener { LocalAsrHost.operations().cancel(key) }
            .create()
        benchmarkDialog = dialog
        dialog.show()
    }

    private fun runBenchmark(wav: File) {
        val app = applicationContext
        val ops = LocalAsrHost.operations()
        val category = this.category
        val manifest = this.manifest
        val key = "benchmark:$category"
        ops.submitOnce(key) {
            ops.setState(key, "RUNNING")
            try {
            val runtime = LocalAsrHost.runtime(app)
            val benchmark = LocalAsrBenchmark(
                factory = LocalAsrHost.benchmarkFactory(app, runtime),
                clockNanos = System::nanoTime,
                benchmarkWav = wav,
                cores = LocalAsrSettings.cores(),
                pace = { tickMillis, elapsedMs ->
                    val remaining = (tickMillis - elapsedMs).toLong()
                    if (remaining > 0) Thread.sleep(remaining)
                }
            )
            if (category == CATEGORY_STREAMING) {
                val routes = listOf(
                    LocalAsrBenchmark.Route("local.n320", "local.n320", chunkMs = 320),
                    LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560),
                    LocalAsrBenchmark.Route("local.n1120", "local.n1120", chunkMs = 1120)
                ).filter { route ->
                    LocalAsrHost.installer(app).packageInstalled(
                        LocalAsrHost.packageForRoute(route.routeId), manifest
                    )
                }
                val run = LocalAsrOperations.reserve { ops.cancelled(key) }.use {
                    benchmark.runStreaming(routes) { ops.cancelled(key) }
                }
                if (ops.cancelled(key)) ops.publishResult(key, "Teste cancelado — nenhuma recomendação aplicada")
                else ops.publishResult(key, run)
            } else {
                val routes = mutableListOf<LocalAsrBenchmark.Route>()
                if (LocalAsrHost.installer(app).packageInstalled("qualcomm-cpu", manifest)) {
                    routes += LocalAsrBenchmark.Route("local.qualcomm+cpu", "local.qualcomm", "cpu")
                }
                if (LocalAsrHost.installer(app).packageInstalled("qualcomm-npu", manifest)) {
                    routes += LocalAsrBenchmark.Route("local.qualcomm+npu", "local.qualcomm", "npu")
                }
                if (LocalAsrHost.installer(app).packageInstalled("tagarela", manifest)) {
                    routes += LocalAsrBenchmark.Route("local.tagarela", "local.tagarela", "cpu")
                }
                val run = LocalAsrOperations.reserve { ops.cancelled(key) }.use {
                    benchmark.runOffline(routes) { ops.cancelled(key) }
                }
                if (ops.cancelled(key)) ops.publishResult(key, "Teste cancelado — nenhuma recomendação aplicada")
                else ops.publishResult(key, run)
            }
            } catch (_: java.util.concurrent.CancellationException) {
                ops.publishResult(key, "Teste cancelado — nenhuma recomendação aplicada")
            } catch (error: Exception) {
                ops.publishResult(key, "Falha no teste: ${error.message}")
            } catch (error: LinkageError) {
                ops.publishResult(key, "Falha de carga: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun showOfflineBenchmarkResult(run: LocalAsrBenchmark.OfflineRun) {
        if (run.cancelled) {
            Toast.makeText(this, "Teste cancelado — nenhuma recomendação aplicada", Toast.LENGTH_LONG).show()
            return
        }
        val lines = run.points.joinToString("\n") { point ->
            if (point.valid) {
                "${point.routeId} · ${point.threads} threads · " +
                    "${"%.2f".format(point.computeSeconds)} s · " +
                    "${"%.2f".format(point.speed)}× (RTF ${"%.2f".format(point.rtf)})"
            } else {
                "${point.routeId} · ${point.threads} threads · inválido (${point.error})"
            }
        }.ifBlank { "Nenhum ponto válido." }
        val winner = run.winner
        val builder = AlertDialog.Builder(this)
            .setTitle("Qual modelo usar?")
            .setMessage(
                "$lines\n\nMede velocidade, não qualidade." +
                    (winner?.let { "\n\nSugerido: ${it.routeId} · ${it.threads} threads" } ?: "")
            )
            .setNegativeButton("Fechar", null)
        if (winner != null) {
            builder.setPositiveButton("Aplicar recomendação") { _, _ ->
                val state = LocalAsrSettings.readStateRaw()
                val applied = LocalAsrRecommendation.applyWinner(
                    state, LocalAsrRecommendation.Channel.OFFLINE, winner
                )
                LocalAsrSettings.setRestId(applied.restId)
                if (winner.modelId == LocalAsrCatalog.QUALCOMM_ID && winner.backend.isNotBlank()) {
                    LocalAsrSettings.setQualcommBackend(winner.backend)
                }
                winner.threads?.let { threads ->
                    when (winner.modelId) {
                        LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.setTagarelaThreads(threads)
                        LocalAsrCatalog.QUALCOMM_ID -> LocalAsrSettings.setQualcommThreads(threads)
                    }
                }
                Toast.makeText(this, "Recomendação aplicada", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun showStreamingBenchmarkResult(run: LocalAsrBenchmark.StreamingRun) {
        if (run.cancelled) {
            Toast.makeText(this, "Teste cancelado — nenhuma recomendação aplicada", Toast.LENGTH_LONG).show()
            return
        }
        val lines = run.points.joinToString("\n") { point ->
            if (point.valid) {
                "${point.modelId} · p50 ${"%.0f".format(point.p50)} ms · " +
                    "p95 ${"%.0f".format(point.p95)} ms · ${"%.0f".format(point.onTimePct)}% no prazo · " +
                    (point.firstPreviewMs?.let { "primeira prévia ${"%.0f".format(it)} ms" } ?: "sem prévia")
            } else {
                "${point.modelId} · inválido (${point.error})"
            }
        }.ifBlank { "Nenhum ponto válido." }
        val winner = run.winner
        val delayedNote = if (run.allDelayed) "\n\nTodos apresentaram atraso" else ""
        val builder = AlertDialog.Builder(this)
            .setTitle("Qual modelo usar?")
            .setMessage(
                "$lines$delayedNote\n\nMede velocidade e prazo, não qualidade." +
                    (winner?.let { "\n\nSugerido: ${it.modelId}" } ?: "")
            )
            .setNegativeButton("Fechar", null)
        if (winner != null) {
            builder.setPositiveButton("Aplicar recomendação") { _, _ ->
                LocalAsrSettings.setStreamId(winner.modelId)
                Toast.makeText(this, "Recomendação aplicada", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    // ------------------------------------------------------------------ apoio

    private fun statFreeBytes(): Long = runCatching {
        StatFs(LocalAsrHost.runtime(this).rootDir.absolutePath).availableBytes
    }.getOrDefault(0L)

    private fun npuEligibilityNow() = LocalAsrHardwarePolicy.npuDownload(LocalAsrHost.npuFacts(this))

    companion object {
        const val EXTRA_CATEGORY = "local_asr_category"
        const val CATEGORY_OFFLINE = "OFFLINE"
        const val CATEGORY_STREAMING = "STREAMING"
        private const val OFFLINE_FOOTER =
            "Depois de instalado, transcreve neste aparelho, sem enviar o áudio. " +
                "O tempo real depende do aparelho."
    }
}
