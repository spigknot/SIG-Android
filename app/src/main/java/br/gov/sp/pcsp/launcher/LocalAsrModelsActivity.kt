package br.gov.sp.pcsp.launcher

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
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
 * CPU e NPU do Parakeet têm configurações independentes e arquivos compartilhados.
 */
class LocalAsrModelsActivity : AppCompatActivity() {

    private lateinit var cardsContainer: LinearLayout
    private lateinit var statusText: TextView
    /** ASW4 — seção de perfil de cadência (texto de ajuda e botão seletor). */
    private lateinit var cadenceHelp: TextView
    private lateinit var cadenceButton: Button
    /** INT-5 §2.2 — "Ver último teste" fica na tela (não só no diálogo), quando há resultado salvo. */
    private lateinit var lastTestButton: Button
    private lateinit var manifest: LocalAsrManifest.Manifest
    private var category: String = CATEGORY_OFFLINE
    private val refreshGeneration = AtomicLong(0)
    private var installedIds = emptySet<String>()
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
        cadenceHelp = findViewById(R.id.models_cadence_help)
        cadenceButton = findViewById(R.id.models_cadence_button)
        renderCadence()
        cadenceButton.setOnClickListener {
            val atual = br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs.read()
            br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs.write(
                br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs.next(atual)
            )
            renderCadence()
        }
        findViewById<Button>(R.id.models_recommend).apply {
            styleModelButton()
            isEnabled = false
            setOnClickListener { showRecommendation() }
        }
        // INT-5 §2.2 — o botão sempre que há resultado salvo da categoria; antes
        // só existia dentro do diálogo de seleção do benchmark.
        lastTestButton = findViewById<Button>(R.id.models_last_test).apply {
            styleModelButton()
            setOnClickListener { if (!showSavedBenchmark()) updateLastTestButton() }
        }
        updateLastTestButton()
    }

    /** INT-5 §2.2 — visibilidade do "Ver último teste" pelo resultado salvo da categoria. */
    private fun updateLastTestButton() {
        lastTestButton.visibility = if (hasSavedBenchmark()) View.VISIBLE else View.GONE
    }

    private fun hasSavedBenchmark(): Boolean {
        val store = runCatching { LocalAsrHost.benchmarkStore(applicationContext) }.getOrNull() ?: return false
        return if (category == CATEGORY_STREAMING) {
            store.loadStreaming() != null
        } else {
            store.loadOffline() != null
        }
    }

    /**
     * ASW4/ASW5C §2.2 — custo da rota para a disponibilidade dos perfis.
     *
     * Ordem: benchmark de streaming persistido (medido no aparelho) → **custo de
     * referência versionado** ([LiveRouteReferenceCost]: R1 = `v3Turbo` na NPU
     * W8A16, máximo 1 131 ms em 12 s da ASW3B; `small` NPU, máximo 2 693 ms em
     * 12 s da ASW3C; R2 HYBRID só como parcial) → `NAO_MEDIDO`. Antes, sem
     * benchmark, o custo era `0 ms` e nenhum perfil ficava indisponível
     * ("sem benchmark" na ASW5 §1.6).
     */
    private fun cadenceRouteCost(): br.gov.sp.pcsp.launcher.livestream.LiveRouteCost {
        val bench = runCatching {
            val store = LocalAsrHost.benchmarkStore(this)
            val pontos = store.loadStreaming()?.pointsByModel()?.values?.flatten()
                ?.filter { it.valid && it.finishMs > 0.0 } ?: emptyList()
            pontos.minByOrNull { it.finishMs }
        }.getOrNull()
        val prefs = getSharedPreferences("whisper", MODE_PRIVATE)
        // ASW5E §2.5 — seleção REAL do produto, não o estado do laboratório:
        // modelo escolhido na Activity do Whisper, hardware salvo pelo
        // WhisperSelectors e rota efetiva (admissão + pacote verificado/float).
        val modelLabel = prefs.getString(WhisperSelectors.PREF_SELECTED_MODEL, null)
        val saved = WhisperSelectors.Hardware.fromPreference(
            prefs.getString(WhisperSelectors.PREF_ORT_HARDWARE, null)
        )
        val admitted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            WhisperOrtHtpAdmissao.socDe(Build.SOC_MODEL)?.habilitado == true &&
            WhisperOrtHtpAdmissao.fabricanteAdmitido(Build.SOC_MANUFACTURER)
        val socModelo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        val turboVerificado = if (QairtDependencyManager.isInstalled(this)) {
            val check = runCatching { WhisperOrtNpuPacote.conferenciaRapida(this, socModelo) }.getOrNull()
            if (check is WhisperOrtNpuPacote.Conferencia.Ok) {
                if (check.manifesto.pontaAPonta) 3 else 2
            } else 0
        } else 0
        val catalogo = WhisperSelectors.catalogModelForLabel(modelLabel)
        val floatPronto = runCatching {
            WhisperNpuFloatPacotes.prontoRapido(this, catalogo, socModelo)
        }.getOrDefault(false)
        return WhisperSelectors.cadenceRouteCost(
            modelLabel = modelLabel,
            savedHardware = saved,
            admitted = admitted,
            turboVerificado = turboVerificado,
            floatPronto = floatPronto,
            benchmarkMs = bench?.finishMs?.toLong(),
            benchmarkSource = bench?.let { "${it.modelId}" },
        )
    }

    /**
     * INT-11 §4 — mesma compatibilidade de NPU da cadência e do produto: o
     * aviso vermelho só manda preferir a NPU quando ela é compatível aqui.
     */
    private fun npuCompativel(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            WhisperOrtHtpAdmissao.socDe(Build.SOC_MODEL)?.habilitado == true &&
            WhisperOrtHtpAdmissao.fabricanteAdmitido(Build.SOC_MANUFACTURER)

    /** SoC do aparelho para escolher o texto de aviso (SM8550 x SM8850). */
    private fun socAtualLocal(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null

    /**
     * ASW4 — desenha a seção de cadência: perfil atual, ajuda com o custo de
     * cada um e o motivo de indisponibilidade por rota (nunca esconde perfil).
     */
    private fun renderCadence() {
        val atual = br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs.read()
        cadenceButton.text = atual.title
        val rota = cadenceRouteCost()
        val opcoes = br.gov.sp.pcsp.launcher.livestream.LiveStreamingGovernor.options(rota)
        val linhas = StringBuilder()
        linhas.append("Custo: ").append(atual.help)
        for (o in opcoes) {
            if (!o.available) {
                linhas.append("\n").append(o.profile.title).append(" indisponível: ").append(o.reason)
            }
        }
        linhas.append("\nOs tempos foram medidos no PJA110 e variam com o ambiente e a térmica.")
        linhas.append("\nOrigem do custo: ").append(rota.source).append(".")
        if (rota.source.startsWith("NAO_MEDIDO")) {
            linhas.append("\nSem benchmark e sem referência medida para esta rota/modelo: nenhum perfil é escondido por um número não medido.")
        }
        if (atual == br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile.DEFAULT) {
            linhas.append("\nPadrão de fábrica (provisório até a prova no aparelho).")
        }
        cadenceHelp.text = linhas.toString()
    }

    private class BenchmarkProgressViews(
        val modelText: TextView,
        val stageText: TextView,
        val progressBar: ProgressBar,
        val percentText: TextView,
        val etaText: TextView,
        val elapsedText: TextView,
        val lastResultText: TextView
    )

    private var benchmarkDialog: AlertDialog? = null
    private var benchmarkProgressViews: BenchmarkProgressViews? = null
    private var threadsPopup: PopupWindow? = null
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
                        "RUNNING" -> {
                            showBenchmarkProgress(key)
                            LocalAsrHost.operations().benchmarkProgress(key)?.let(::updateBenchmarkProgress)
                        }
                        "READY" -> {
                            benchmarkDialog?.dismiss()
                            benchmarkDialog = null
                            benchmarkProgressViews = null
                            when (val result = LocalAsrHost.operations().takeResult(key)) {
                                is LocalAsrBenchmark.OfflineRun -> showOfflineBenchmarkResult(result)
                                is LocalAsrBenchmark.StreamingRun -> showStreamingBenchmarkResult(result)
                                is String -> statusText.text = result
                            }
                            updateLastTestButton()
                        }
                    }
                    key == "benchmark-progress:benchmark:$category" -> {
                        val benchKey = "benchmark:$category"
                        val ops = LocalAsrHost.operations()
                        if (ops.stateOf(benchKey) == "RUNNING") {
                            showBenchmarkProgress(benchKey)
                            ops.benchmarkProgress(benchKey)?.let(::updateBenchmarkProgress)
                        }
                    }
                    // INT-4A §3.1/§3.3 — progresso do job do Whisper na chave do
                    // modelo: atualiza só o cartão, sem recolher fatos a cada %.
                    key.startsWith("work:") -> updateWhisperCardProgress(key.removePrefix("work:"))
                    key.startsWith("work-message:") -> Unit
                    !key.startsWith("benchmark:") && !key.startsWith("benchmark-progress:") -> refreshCards()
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
        benchmarkProgressViews = null
        threadsPopup?.dismiss()
        threadsPopup = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshCards()
        updateLastTestButton()
    }

    // ------------------------------------------------------------------ cards

    /**
     * INT-4A §3.1 — a lista vem da trava de runtime do pacote (aceite liga
     * `.asracceptance`; produto segue `WHISPER_PRODUCT_ENABLED`), nunca da
     * constante fixa.
     */
    private fun cards(): List<LocalAsrModelCard> =
        LocalAsrModelCards.forCategory(category, LocalAsrCatalog.runtimeEnabled(packageName))

    private fun refreshCards() {
        val generation = refreshGeneration.incrementAndGet()
        val snapshotCards = cards()
        // Não reconstruir cartões a cada mudança de outro download: mantém
        // a posição de rolagem, o foco e as barras que continuam em curso.
        if (cardsContainer.childCount == 0) {
            snapshotCards.forEach { cardsContainer.addView(inflateCard(it)) }
        }
        statusText.text = "Verificando pacotes…"
        val whisperCards = snapshotCards.filter { it.backend == "whisper" }
        val normalCards = snapshotCards.filter { it.backend != "whisper" }
        LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey("refresh-cards:$category")) {
            val existing = LocalAsrHost.existingFilesQuick(this, manifest)
            val states = normalCards.associate { card ->
                card.packageId to packageUiState(card, existing)
            }
            val whisperFacts = if (whisperCards.isEmpty()) null else
                runCatching { WhisperLocalRouteFacts.collect(this) }.getOrNull()
            runOnUiThread {
                if (generation == refreshGeneration.get() && !isFinishing && !isDestroyed) {
                    installedIds = normalCards.filter { states[it.packageId]?.installed == true }
                        .map { it.modelId }.toSet()
                    findViewById<Button>(R.id.models_recommend).isEnabled = true
                    statusText.text = "Depois de baixar, toque em Instalar. Ajuste as threads em cada modelo."
                    applyStates(normalCards, states)
                    if (whisperCards.isNotEmpty()) {
                        if (whisperFacts != null) {
                            applyWhisperCards(whisperCards, whisperFacts)
                        } else {
                            statusText.text = "Não consegui ler o estado dos modelos Whisper locais."
                        }
                    }
                }
            }
        }
    }

    private data class UiState(
        val installed: Boolean,
        val downloadedComplete: Boolean,
        val hasPartialDownload: Boolean,
        val partialBytes: Long,
        val totalBytes: Long,
        val remainingBytes: Long,
        val storeState: LocalAsrPackageState,
        val eligible: Boolean = true,
        val ineligibilityReason: String = ""
    )

    private fun packageUiState(
        card: LocalAsrModelCard,
        existing: Map<String, LocalAsrDownloadPolicy.Existing>
    ): UiState {
        val installer = LocalAsrHost.installer(this)
        val abi = LocalAsrEngines.abi()
        val installed = installer.packageInstalledQuick(card.packageId, manifest)
        val plan = LocalAsrDownloadPolicy.plan(manifest, listOf(card.packageId), abi, existing)
        val storeState = installer.store.stateOf(card.packageId)
        // Arquivos exclusivos deste pacote (ex.: qualcomm-cpu vs qualcomm-common):
        // impede que arquivos compartilhados de outro modelo facam um modelo
        // excluido parecer "Parcial / Retomar".
        val resolved = LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(card.packageId), abi)
        val exclusiveFiles = resolved.filter { installer.blockIdForKey(it.key) == card.packageId }
        val hasExclusiveBytes = exclusiveFiles.any { (existing[it.id]?.bytesOnDisk ?: 0L) > 0L }
        val downloadedComplete = plan.remainingBytes == 0L && plan.filesToDownload.isEmpty() &&
            (exclusiveFiles.isEmpty() || hasExclusiveBytes || storeState == LocalAsrPackageState.DOWNLOADED_VERIFIED)
        val hasPartialDownload = !installed && !downloadedComplete &&
            (storeState == LocalAsrPackageState.PARTIAL ||
                (storeState != LocalAsrPackageState.ABSENT && hasExclusiveBytes))
        val eligibility = if (card.packageId == "qualcomm-npu") {
            val facts = LocalAsrHost.npuFacts(this, installed)
            when {
                installed -> LocalAsrHardwarePolicy.npuEligibility(facts)
                downloadedComplete -> LocalAsrHardwarePolicy.npuInstall(facts)
                else -> LocalAsrHardwarePolicy.npuDownload(facts)
            }
        } else LocalAsrHardwarePolicy.Eligibility(true)
        return UiState(
            installed = installed,
            downloadedComplete = downloadedComplete,
            hasPartialDownload = hasPartialDownload,
            partialBytes = if (hasPartialDownload || downloadedComplete) (plan.totalBytes - plan.remainingBytes) else 0L,
            totalBytes = plan.totalBytes,
            remainingBytes = plan.remainingBytes,
            storeState = storeState,
            eligible = eligibility.eligible,
            ineligibilityReason = eligibility.reason
        )
    }

    private fun inflateCard(card: LocalAsrModelCard): View {
        val view = LayoutInflater.from(this)
            .inflate(R.layout.item_local_asr_model, cardsContainer, false)
        view.tag = card.packageId
        view.findViewById<TextView>(R.id.item_title).text = card.title
        view.findViewById<TextView>(R.id.item_description).text = card.description
        view.findViewById<Button>(R.id.item_download).styleModelButton()
        view.findViewById<Button>(R.id.item_delete).styleModelButton()
        view.findViewById<Button>(R.id.item_configure).styleModelButton()
        val threadsButton = view.findViewById<Button>(R.id.item_configure)
        val whisperWarning = view.findViewById<TextView>(R.id.item_whisper_warning)
        if (card.backend == "whisper") {
            // INT-4A §3.1 — o cartão do Whisper não tem Threads, Recomendar,
            // Baixar nem Excluir: o estado e as ações vivem na tela de rotas.
            // INT-11 §4 — aviso vermelho em todo cartão do Whisper, antes de
            // baixar e depois de instalado; só o texto e a visibilidade.
            whisperWarning.text = WhisperLocalCatalog.modelFor(card.modelId)
                ?.let { model ->
                    if (WhisperOrtHtpAdmissao.normalizarSoc(socAtualLocal()) ==
                        WhisperOrtHtpAdmissao.SOC_SM8850
                    ) {
                        WhisperModelWarnings.cardSm8850(model)
                    } else {
                        WhisperModelWarnings.card(model, npuCompativel())
                    }
                }.orEmpty()
            whisperWarning.visibility =
                if (whisperWarning.text.isNotBlank()) View.VISIBLE else View.GONE
            view.findViewById<Button>(R.id.item_download).visibility = View.GONE
            view.findViewById<Button>(R.id.item_delete).visibility = View.GONE
            threadsButton.text = "Rotas"
            threadsButton.setOnClickListener {
                startActivity(
                    Intent(this, WhisperLocalModelActivity::class.java)
                        .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, card.modelId)
                )
            }
            return view
        }
        whisperWarning.visibility = View.GONE
        view.findViewById<Button>(R.id.item_delete).setOnClickListener {
            confirmDelete(card)
        }
        threadsButton.setOnClickListener {
            showThreadsPopup(threadsButton, card)
        }
        return view
    }

    private fun currentThreadsFor(card: LocalAsrModelCard): Int = when {
        isNemotron(card.modelId) -> LocalAsrSettings.nemotronThreads(card.modelId)
        LocalAsrCatalog.isQualcomm(card.modelId) -> LocalAsrSettings.qualcommThreadsFor(card.backend)
        card.modelId == LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
            LocalAsrSettings.parakeetPtBr30sThreads()
        else -> LocalAsrSettings.tagarelaThreads()
    }

    private fun applyStates(cards: List<LocalAsrModelCard>, states: Map<String, UiState>) {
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
                state.downloadedComplete -> "Baixado — toque em Instalar"
                state.hasPartialDownload -> "Pausado — falta ${DownloadSizeFormat.legivel(state.remainingBytes)}"
                state.storeState == LocalAsrPackageState.INVALID_REPAIR -> "Inválido — reparar (instalar de novo)"
                else -> "Não instalado"
            }
            root.findViewById<TextView>(R.id.item_size).apply {
                visibility = if (downloading) View.GONE else View.VISIBLE
                text =
                    "Tamanho ${DownloadSizeFormat.legivel(state.totalBytes)}" +
                        if (state.remainingBytes > 0L && !state.installed && state.hasPartialDownload) {
                            " · faltam ${DownloadSizeFormat.legivel(state.remainingBytes)}"
                        } else {
                            ""
                        }
            }
            val progress = root.findViewById<ProgressBar>(R.id.item_progress)
            progress.visibility = if (downloading) View.VISIBLE else View.GONE
            if (downloading && state.totalBytes > 0) {
                progress.max = 100
                progress.progress = LocalAsrHost.operations().progress(card.packageId)?.percent
                    ?: ((state.partialBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100)
            }
            root.findViewById<Button>(R.id.item_download).apply {
                when {
                    state.installed || installing -> {
                        visibility = View.GONE
                        setOnClickListener(null)
                    }
                    downloading -> {
                        visibility = View.VISIBLE
                        text = "Pausar"
                        isEnabled = true
                        setOnClickListener { LocalAsrHost.cancelDownload(card.packageId) }
                    }
                    state.downloadedComplete -> {
                        visibility = View.VISIBLE
                        text = "Instalar"
                        isEnabled = state.eligible
                        setOnClickListener { startInstall(card) }
                    }
                    state.hasPartialDownload -> {
                        visibility = View.VISIBLE
                        text = "Retomar"
                        isEnabled = state.eligible
                        setOnClickListener { startDownload(card) }
                    }
                    else -> {
                        visibility = View.VISIBLE
                        text = "Baixar"
                        isEnabled = state.eligible
                        setOnClickListener { confirmDownload(card) }
                    }
                }
            }
            root.findViewById<Button>(R.id.item_delete).apply {
                val hasAnyData = state.installed || downloading || state.downloadedComplete ||
                    state.hasPartialDownload || state.storeState == LocalAsrPackageState.INVALID_REPAIR
                visibility = if (!installing && hasAnyData) View.VISIBLE else View.GONE
                text = "Excluir"
            }
            root.findViewById<Button>(R.id.item_configure).apply {
                visibility = View.VISIBLE
                text = "Threads: ${currentThreadsFor(card)}"
            }
        }
    }

    /**
     * INT-4A §3.1 — estado dos cartões Whisper vem só de
     * [WhisperLocalRouteFacts] (nunca do manifesto/`LocalAsrInstaller`). A
     * chave é a do modelo ([WhisperModelKey]) nas duas categorias, então
     * estado e progresso são os mesmos nos dois microfones.
     */
    private fun applyWhisperCards(cards: List<LocalAsrModelCard>, facts: WhisperRouteFacts) {
        val ops = LocalAsrHost.operations()
        for (card in cards) {
            val model = WhisperLocalCatalog.modelFor(card.modelId) ?: continue
            val root = cardsContainer.findViewWithTag<View>(card.packageId) ?: continue
            val status = root.findViewById<TextView>(R.id.item_status)
            val size = root.findViewById<TextView>(R.id.item_size)
            val progressBar = root.findViewById<ProgressBar>(R.id.item_progress)
            // INT-11 §4 — o aviso é do modelo, não do estado: continua visível
            // em qualquer estado (antes de baixar, instalando, pronto, pausado).
            root.findViewById<TextView>(R.id.item_whisper_warning).apply {
                text = if (WhisperOrtHtpAdmissao.normalizarSoc(socAtualLocal()) ==
                    WhisperOrtHtpAdmissao.SOC_SM8850
                ) {
                    WhisperModelWarnings.cardSm8850(model)
                } else {
                    WhisperModelWarnings.card(model, npuCompativel())
                }
                visibility = View.VISIBLE
            }
            val installing = ops.stateOf(card.packageId) == "INSTALLING"
            val progress = ops.workProgress(card.packageId)
            val decisions = if (installing) emptyList() else WhisperLocalRoutes.decideAll(model, facts)
            val ready = decisions.filter { it.status == WhisperRouteStatus.PRONTA }
            // INT-4B §2.5 — o `.part` do ggml deixado por download interrompido
            // aparece no cartão com o quanto falta e as ações de retomar/apagar.
            val pausado = if (installing) null else
                WhisperGgmlPartials.of(WhisperLocalAndroid.ggmlDir(this), model)
            if (installing) {
                val cancelando = ops.cancelled("install:${card.packageId}")
                status.text = if (cancelando) "Cancelando…" else "Instalando… ${progress?.percent ?: 0}%"
                size.visibility = View.VISIBLE
                size.text = progress?.label ?: "Preparando…"
                progressBar.visibility = View.VISIBLE
                progressBar.max = 100
                progressBar.progress = progress?.percent ?: 0
                // No apply abaixo, `progress` resolveria para a propriedade do
                // próprio ProgressBar; o percentual já ficou aplicado acima.
            } else if (pausado != null) {
                status.text = pausado.text
                size.visibility = View.VISIBLE
                size.text = "Rotas prontas: ${ready.size} de " +
                    "${decisions.count { it.status != WhisperRouteStatus.INCOMPATIVEL }} compatíveis."
                progressBar.visibility = View.GONE
            } else {
                val choice = WhisperLocalRoutes.choose(model, decisions, LocalAsrSettings.whisperRouteId(model))
                status.text = when {
                    ready.isNotEmpty() -> when (choice.status) {
                        WhisperRouteChoiceStatus.USAR -> "Pronta — em uso: ${choice.displayName ?: "rota pronta"}"
                        WhisperRouteChoiceStatus.PEDIR_ESCOLHA -> "Pronta — escolha uma rota no detalhe"
                        WhisperRouteChoiceStatus.INDISPONIVEL ->
                            "Pronta — rota escolhida indisponível: " +
                                choice.reason.removePrefix("rota gravada indisponível: ")
                    }
                    decisions.any { it.corruptPackages.isNotEmpty() } ->
                        "Parcial — pacote corrompido; use Rotas para reinstalar"
                    decisions.any { it.status != WhisperRouteStatus.INCOMPATIVEL } ->
                        "Não instalada"
                    else -> "Incompatível — ${decisions.first().reason.removePrefix("incompatível: ")}"
                }
                size.visibility = View.VISIBLE
                size.text = "Rotas prontas: ${ready.size} de " +
                    "${decisions.count { it.status != WhisperRouteStatus.INCOMPATIVEL }} compatíveis."
                progressBar.visibility = View.GONE
            }
            val downloadButton = root.findViewById<Button>(R.id.item_download)
            val deleteButton = root.findViewById<Button>(R.id.item_delete)
            if (pausado != null && !installing) {
                downloadButton.visibility = View.VISIBLE
                downloadButton.text = "Continuar"
                downloadButton.isEnabled = true
                downloadButton.setOnClickListener { startWhisperContinuar(model) }
                deleteButton.visibility = View.VISIBLE
                deleteButton.text = "Apagar download"
                deleteButton.isEnabled = true
                deleteButton.setOnClickListener { confirmWhisperDownloadDelete(model, pausado) }
            } else {
                downloadButton.visibility = View.GONE
                downloadButton.setOnClickListener(null)
                deleteButton.visibility = View.GONE
                deleteButton.setOnClickListener(null)
            }
            root.findViewById<Button>(R.id.item_configure).apply {
                visibility = View.VISIBLE
                text = "Rotas"
                isEnabled = true
            }
        }
    }

    /** INT-4B §2.5 — "Continuar" do cartão retoma o `.part` pela rota whisper.cpp. */
    private fun startWhisperContinuar(model: WhisperLocalModel) {
        val pkg = WhisperModelKey.forModel(model)
        val submitted = WhisperLocalAndroid.startInstallJob(
            context = applicationContext,
            model = model,
            route = br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.WHISPER_CPP,
            ops = LocalAsrHost.operations(),
            packageKey = pkg,
            jobKey = "install:$pkg",
        )
        if (submitted == null) busyPackage()
    }

    private fun confirmWhisperDownloadDelete(model: WhisperLocalModel, pausado: WhisperGgmlPartials.Paused) {
        AlertDialog.Builder(this)
            .setTitle("Apagar download")
            .setMessage(
                "Apagar o download pausado de ${model.title} " +
                    "(${DownloadSizeFormat.legivel(pausado.bytes)} já baixados)?"
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Apagar download") { _, _ ->
                val apagou = WhisperGgmlPartials.delete(WhisperLocalAndroid.ggmlDir(this), model)
                Toast.makeText(
                    this,
                    if (apagou) "Download apagado." else "Não consegui apagar o download.",
                    Toast.LENGTH_SHORT,
                ).show()
                refreshCards()
            }
            .show()
    }

    /** Atualização barata do cartão durante o job do Whisper (sem recolher fatos). */
    private fun updateWhisperCardProgress(packageId: String) {
        if (!packageId.startsWith("whisper-")) return
        val root = cardsContainer.findViewWithTag<View>(packageId) ?: return
        val ops = LocalAsrHost.operations()
        if (ops.stateOf(packageId) != "INSTALLING") return
        val progress = ops.workProgress(packageId)
        val cancelando = ops.cancelled("install:$packageId")
        root.findViewById<TextView>(R.id.item_status).text =
            if (cancelando) "Cancelando…" else "Instalando… ${progress?.percent ?: 0}%"
        root.findViewById<TextView>(R.id.item_size).apply {
            visibility = View.VISIBLE
            text = progress?.label ?: "Preparando…"
        }
        val percentual = progress?.percent ?: 0
        val barra = root.findViewById<ProgressBar>(R.id.item_progress)
        barra.visibility = View.VISIBLE
        barra.max = 100
        barra.progress = percentual
    }

    // ------------------------------------------------------------------ acoes

    private fun planFor(packageId: String) = LocalAsrDownloadPolicy.plan(
        manifest, listOf(packageId), LocalAsrEngines.abi(),
        LocalAsrHost.existingFiles(this, manifest)
    )

    private fun confirmDownload(card: LocalAsrModelCard) {
        LocalAsrHost.operations().submitOnce("plan:${card.packageId}") {
            val plan = planFor(card.packageId)
            val required = LocalAsrHost.requiredBytes(applicationContext, plan)
            runOnUiThread {
                if (observing && !isFinishing && !isDestroyed) showDownloadPlan(card, plan, required)
            }
        }
    }

    private fun showDownloadPlan(card: LocalAsrModelCard, plan: LocalAsrDownloadPolicy.Plan, required: Long) {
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

    private fun startDownload(card: LocalAsrModelCard) {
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

    private fun startInstall(card: LocalAsrModelCard) {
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

    private fun confirmDelete(card: LocalAsrModelCard) {
        AlertDialog.Builder(this)
            .setTitle("Excluir ${card.title}")
            .setMessage("Excluir os arquivos instalados ou baixados (inteiros ou parciais) de ${card.title}? Arquivos compartilhados com outros modelos são mantidos.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Excluir") { _, _ ->
                val app = applicationContext
                val ops = LocalAsrHost.operations()
                // Se houver download em andamento, pausa/cancela primeiro e aguarda
                // o job encerrar antes de excluir os arquivos parciais.
                ops.submitOnce(LocalAsrOperations.sessionKey("delete-flow:${card.packageId}")) {
                    if (ops.stateOf(card.packageId) == "DOWNLOADING") {
                        LocalAsrHost.cancelDownload(card.packageId)
                        ops.awaitJob("download:${card.packageId}", 5_000L)
                    }
                    val submitted = ops.submitPackage("delete", card.packageId) {
                        try {
                            LocalAsrHost.deletePackage(app, card.packageId)
                            val state = LocalAsrSettings.readStateRaw()
                            val pruned = LocalAsrSettings.pruneBatch(state.batchIds, card.modelId)
                            if (pruned != state.batchIds) LocalAsrSettings.setBatchIds(pruned)
                        } catch (error: Exception) {
                            runOnUiThread { if (observing) Toast.makeText(this, "Falha ao excluir: ${error.message}", Toast.LENGTH_LONG).show() }
                        } finally {
                            runOnUiThread { if (observing && !isFinishing && !isDestroyed) refreshCards() }
                        }
                    }
                    if (submitted == null) {
                        runOnUiThread { if (observing) busyPackage() }
                    }
                }
            }
            .show()
    }

    /**
     * Threads medidas salvas para ESTE modelo, se houver rodada persistida.
     * Offline: mais rápido do modelo (empate de 5% -> menos threads).
     * Streaming: maior % no prazo, depois menor p95 relativo. `null` = nada
     * medido salvo; o manual/automático atual fica como está.
     */
    private fun measuredThreadsFor(card: LocalAsrModelCard): Int? {
        val store = runCatching { LocalAsrHost.benchmarkStore(applicationContext) }.getOrNull()
            ?: return null
        return if (category == CATEGORY_STREAMING) {
            val saved = store.loadStreaming() ?: return null
            LocalAsrRecommendation.bestStreamingPerModel(saved.points)[card.modelId]?.threads
        } else {
            val saved = store.loadOffline() ?: return null
            LocalAsrRecommendation.bestPerRoute(saved.points)[card.modelId]?.threads
        }
    }

    private fun isNemotron(modelId: String): Boolean =
        modelId == LocalAsrCatalog.N320_ID || modelId == LocalAsrCatalog.N560_ID ||
            modelId == LocalAsrCatalog.N1120_ID

    private fun showThreadsPopup(anchor: Button, card: LocalAsrModelCard) {
        threadsPopup?.dismiss()
        val cores = LocalAsrSettings.cores()
        val maxThreads = (cores * 2).coerceAtLeast(2)
        val autoThreads = LocalAsrSettings.defaultThreads(cores)
        val initial = currentThreadsFor(card).coerceIn(1, maxThreads)
        val popupWidth = dp(268)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF0A151C.toInt())
                setStroke(dp(1), 0xFF305362.toInt())
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val valueText = TextView(this).apply {
            text = "Threads: $initial"
            textSize = 14f
            setTextColor(0xFF80DEEA.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val defaultText = TextView(this).apply {
            text = "Padrão: $autoThreads"
            textSize = 11f
            gravity = Gravity.END
            setTextColor(0xFF9EB3BF.toInt())
        }
        header.addView(valueText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        header.addView(defaultText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(header)

        val warning = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFFFFD54F.toInt())
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        val seekBar = SeekBar(this).apply {
            max = maxThreads - 1
            progress = initial - 1
            progressTintList = ColorStateList.valueOf(0xFF5EDAF2.toInt())
            thumbTintList = ColorStateList.valueOf(0xFF80DEEA.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0xFF20343E.toInt())
        }
        fun applyValue(value: Int) {
            val clamped = value.coerceIn(1, maxThreads)
            valueText.text = "Threads: $clamped"
            anchor.text = "Threads: $clamped"
            applyThreadsFor(card.modelId, card.backend, clamped)
            if (LocalAsrSettings.needsThreadWarning(clamped, cores)) {
                warning.text = "Acima dos $cores núcleos do aparelho."
                warning.visibility = View.VISIBLE
            } else {
                warning.visibility = View.GONE
            }
        }
        val minusButton = Button(this).apply {
            text = "−"
            styleModelButton()
            setPaddingRelative(dp(6), dp(2), dp(6), dp(2))
            setOnClickListener {
                val next = (seekBar.progress + 1 - 1).coerceIn(1, maxThreads)
                seekBar.progress = next - 1
                applyValue(next)
            }
        }
        val plusButton = Button(this).apply {
            text = "+"
            styleModelButton()
            setPaddingRelative(dp(6), dp(2), dp(6), dp(2))
            setOnClickListener {
                val next = (seekBar.progress + 1 + 1).coerceIn(1, maxThreads)
                seekBar.progress = next - 1
                applyValue(next)
            }
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyValue(progress + 1)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        sliderRow.addView(minusButton, LinearLayout.LayoutParams(dp(34), dp(32)))
        sliderRow.addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        sliderRow.addView(plusButton, LinearLayout.LayoutParams(dp(34), dp(32)))
        panel.addView(sliderRow)

        val boundsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(38), dp(2), dp(38), 0)
        }
        boundsRow.addView(TextView(this).apply {
            text = "1"
            textSize = 11f
            setTextColor(0xFF9EB3BF.toInt())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        boundsRow.addView(TextView(this).apply {
            text = "$maxThreads"
            textSize = 11f
            gravity = Gravity.END
            setTextColor(0xFF9EB3BF.toInt())
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(boundsRow)

        measuredThreadsFor(card)?.let { measured ->
            val clampedMeasured = measured.coerceIn(1, maxThreads)
            panel.addView(Button(this).apply {
                text = "Recomendado: $clampedMeasured"
                styleModelButton()
                setOnClickListener {
                    seekBar.progress = clampedMeasured - 1
                    applyValue(clampedMeasured)
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }
        if (LocalAsrSettings.needsThreadWarning(initial, cores)) {
            warning.text = "Acima dos $cores núcleos do aparelho."
            warning.visibility = View.VISIBLE
        }
        panel.addView(warning)

        val popup = PopupWindow(panel, popupWidth, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setOnDismissListener { if (threadsPopup === this) threadsPopup = null }
        }
        threadsPopup = popup
        popup.showAsDropDown(anchor, anchor.width - popupWidth, dp(6))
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
                LocalAsrCatalog.QUALCOMM_CPU_ID, LocalAsrCatalog.QUALCOMM_CPU_ID, "cpu",
                bytesOf("qualcomm-cpu")
            ),
            LocalAsrRecommendation.Candidate(
                LocalAsrCatalog.QUALCOMM_NPU_ID, LocalAsrCatalog.QUALCOMM_NPU_ID, "npu",
                bytesOf("qualcomm-npu"),
                eligible = npuEligibilityNow().eligible,
                ineligibilityReason = npuEligibilityNow().reason
            ),
            LocalAsrRecommendation.Candidate(
                LocalAsrCatalog.PARAKEET_PTBR_30S_ID,
                LocalAsrCatalog.PARAKEET_PTBR_30S_ID,
                "parakeet-ptbr-30s",
                bytesOf("parakeet-ptbr-30s")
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
        // INT-4B §5.1 — ao tocar em Recomendar/benchmark, uma lista com caixas
        // de seleção mostra os instalados da categoria (Whisper: uma por rota).
        val app = applicationContext
        LocalAsrHost.operations().submitOnce("benchmark-selection:$category") {
            val items = runCatching { buildBenchmarkChoices(app) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (items.isEmpty()) showEstimate() else showBenchmarkSelectionDialog(items)
            }
        }
    }

    private fun benchmarkPrefKey(): String =
        if (category == CATEGORY_STREAMING) LocalAsrBenchmarkSelection.PREF_STREAMING
        else LocalAsrBenchmarkSelection.PREF_OFFLINE

    private fun buildBenchmarkChoices(app: Context): List<BenchmarkChoice> {
        val installer = LocalAsrHost.installer(app)
        val store = runCatching { LocalAsrHost.benchmarkStore(app) }.getOrNull()
        val offlineEntries = runCatching { store?.loadOfflineEntries() }.getOrNull().orEmpty()
        val streamingEntries = runCatching { store?.loadStreamingEntries() }.getOrNull().orEmpty()
        val cores = LocalAsrSettings.cores()
        val whisperThreads = runCatching { WhisperOrtRoute.threadsEfetivos(app) }.getOrDefault(4)
        val items = ArrayList<BenchmarkChoice>()
        if (category == CATEGORY_STREAMING) {
            val streaming = listOf(
                "nemotron-320ms" to LocalAsrCatalog.N320_ID,
                "nemotron-560ms" to LocalAsrCatalog.N560_ID,
                "nemotron-1120ms" to LocalAsrCatalog.N1120_ID,
            )
            for ((pkg, modelId) in streaming) {
                if (!installer.packageInstalled(pkg, manifest)) continue
                val planned = LocalAsrBenchmark.threadCandidatesFor(cores, modelId).size
                items += BenchmarkChoice(
                    id = modelId,
                    modelId = modelId,
                    routeId = modelId,
                    title = LocalAsrCatalog.titleFor(modelId),
                    estimateMs = LocalAsrBenchmarkEstimate.streaming(
                        streamingEntries, modelId, planned, whisper = false,
                    ),
                )
            }
        } else {
            val offline = listOf(
                Triple("qualcomm-cpu", LocalAsrCatalog.QUALCOMM_CPU_ID, "cpu"),
                Triple("qualcomm-npu", LocalAsrCatalog.QUALCOMM_NPU_ID, "npu"),
                Triple("tagarela", LocalAsrCatalog.TAGARELA_ID, "cpu"),
                Triple("parakeet-ptbr-30s", LocalAsrCatalog.PARAKEET_PTBR_30S_ID, "parakeet-ptbr-30s"),
            )
            for ((pkg, modelId, _) in offline) {
                if (!installer.packageInstalled(pkg, manifest)) continue
                val planned = LocalAsrBenchmark.threadCandidatesFor(cores, modelId).size
                items += BenchmarkChoice(
                    id = modelId,
                    modelId = modelId,
                    routeId = modelId,
                    title = LocalAsrCatalog.titleFor(modelId),
                    estimateMs = LocalAsrBenchmarkEstimate.offline(
                        offlineEntries, modelId, planned, whisper = false,
                    ),
                )
            }
        }
        val facts = runCatching { WhisperLocalRouteFacts.collect(app) }.getOrNull()
        if (facts != null) {
            for (model in WhisperLocalModel.entries) {
                val prontas = WhisperLocalRoutes.decideAll(model, facts)
                    .filter { it.status == WhisperRouteStatus.PRONTA }
                for (decision in prontas) {
                    val route = decision.route
                    val key = WhisperBenchmarkIds.routeKey(model, route)
                    val planned = WhisperBenchmarkPlanner
                        .threadsForRoute(route, whisperThreads, cores).size
                    val estimate = if (category == CATEGORY_STREAMING) {
                        LocalAsrBenchmarkEstimate.streaming(streamingEntries, key, planned, whisper = true)
                    } else {
                        LocalAsrBenchmarkEstimate.offline(offlineEntries, key, planned, whisper = true)
                    }
                    items += BenchmarkChoice(
                        id = key,
                        modelId = if (category == CATEGORY_STREAMING) model.streamId else model.offlineId,
                        routeId = key,
                        title = "${model.title} — ${WhisperLocalRoutes.screenName(route)}",
                        whisperRoute = route,
                        whisper = true,
                        estimateMs = estimate,
                    )
                }
            }
        }
        return items
    }

    /** Diálogo de seleção: caixas, estimativa por item e total; "Marcar todos" e "Testar". */
    private fun showBenchmarkSelectionDialog(items: List<BenchmarkChoice>) {
        val prefs = getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE)
        val stored = if (prefs.contains(benchmarkPrefKey())) prefs.getString(benchmarkPrefKey(), null) else null
        val selected = LocalAsrBenchmarkSelection.initialSelection(stored, items).toMutableSet()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF09151E.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val total = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFA6F3FF.toInt())
            setPadding(0, dp(8), 0, 0)
        }
        // INT-5 §2.2 — "Ver último teste" deixou de ficar só dentro do diálogo:
        // o botão da tela (models_last_test) aparece sempre que há resultado
        // salvo da categoria, sem precisar abrir o diálogo de seleção.
        box.addView(TextView(this).apply {
            text = "Escolha o que testar nesta categoria:"
            textSize = 13f
            setTextColor(0xFFEDFAFF.toInt())
            setPadding(0, dp(8), 0, dp(4))
        })
        val checks = ArrayList<Pair<CheckBox, BenchmarkChoice>>()
        for (item in items) {
            val cb = CheckBox(this).apply {
                text = LocalAsrBenchmarkSelection.itemTitle(item.title, item.estimateMs)
                textSize = 13f
                setTextColor(0xFFEDFAFF.toInt())
                isChecked = item.id in selected
            }
            checks += cb to item
            box.addView(cb)
        }
        box.addView(total)
        val scroll = ScrollView(this).apply { addView(box) }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        val marcar = Button(this).apply { text = "Marcar todos"; styleModelButton() }
        val fechar = Button(this).apply { text = "Fechar"; styleModelButton() }
        val testar = Button(this).apply { text = "Testar"; styleModelButton() }
        footer.addView(marcar)
        footer.addView(fechar)
        footer.addView(testar)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll)
            addView(footer)
        }
        val dialog = AlertDialog.Builder(this).setView(container).create()
        fun refresh() {
            if (selected.isEmpty()) {
                total.text = "Selecione pelo menos um item para testar."
            } else {
                val millis = LocalAsrBenchmarkSelection.totalEstimateMs(items, selected)
                total.text = "Total estimado: ${LocalAsrBenchmarkSelection.estimateText(millis)}"
            }
            testar.isEnabled = selected.isNotEmpty()
        }
        checks.forEach { (cb, item) ->
            cb.setOnCheckedChangeListener { _, checked ->
                if (checked) selected += item.id else selected -= item.id
                refresh()
            }
        }
        marcar.setOnClickListener {
            checks.forEach { it.first.isChecked = true }
            selected.clear()
            selected += items.map { it.id }
            refresh()
        }
        fechar.setOnClickListener { dialog.dismiss() }
        testar.setOnClickListener {
            prefs.edit().putString(benchmarkPrefKey(), LocalAsrBenchmarkSelection.encode(selected)).apply()
            dialog.dismiss()
            ensureBenchmarkThenRun(items, selected.toSet())
        }
        refresh()
        dialog.show()
    }

    private fun showSavedBenchmark(): Boolean {
        val app = applicationContext
        val store = runCatching { LocalAsrHost.benchmarkStore(app) }.getOrNull() ?: return false
        return if (category == CATEGORY_STREAMING) {
            val saved = store.loadStreaming() ?: return false
            val entries = store.loadStreamingEntries()
            showStreamingTable(
                saved.points, saved.winner, saved.allDelayed, saved.savedAtMs,
                entryDates = entries.associate { it.routeId to it.savedAtMs },
                incomplete = entries.filter { it.incomplete }.associate { it.routeId to it.incompleteReason },
            )
            true
        } else {
            val saved = store.loadOffline() ?: return false
            val entries = store.loadOfflineEntries()
            showOfflineTable(
                saved.points, saved.winner, saved.savedAtMs,
                entryDates = entries.associate { it.routeId to it.savedAtMs },
                incomplete = entries.filter { it.incomplete }.associate { it.routeId to it.incompleteReason },
            )
            true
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
        val body = TextView(this).apply {
            text = "$info\n\n$suggestion\n\n${estimate.seal}" +
                if (reasons.isNotBlank()) "\n\n$reasons" else ""
            textSize = 13f
            setTextColor(0xFFEDFAFF.toInt())
            setBackgroundColor(0xFF09151E.toInt())
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val positiveAction: (() -> Unit)? = estimate.candidate?.let { candidate ->
            {
                val pkg = LocalAsrHost.packageForRoute(candidate.routeId)
                val card = cards().firstOrNull { it.packageId == pkg }
                if (card != null) confirmDownload(card)
            }
        }
        showBenchmarkModal(
            title = "Benchmark",
            body = body,
            negativeLabel = "Fechar",
            positiveLabel = if (positiveAction != null) "Baixar sugerido" else null,
            onPositive = positiveAction
        )
    }

    private fun ensureBenchmarkThenRun(items: List<BenchmarkChoice>, selected: Set<String>) {
        if (selected.isEmpty()) return
        val cached = LocalAsrHost.benchmarkAudioFile(this)
        if (cached != null) {
            runSelectedBenchmark(items, selected, cached)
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
                            runSelectedBenchmark(items, selected, file)
                        } else if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "Amostra não baixada", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }
    private fun dp(value: Int): Int = kotlin.math.round(value * resources.displayMetrics.density).toInt()

    private fun showBenchmarkProgress(key: String) {
        if (benchmarkDialog?.isShowing == true) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff09151e.toInt())
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val modelText = TextView(this).apply {
            text = "Preparando testes neste aparelho…"
            textSize = 14f
            setTextColor(0xffa6f3ff.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val stageText = TextView(this).apply {
            text = "Um motor por vez para medição fiel."
            textSize = 12f
            setTextColor(0xffedfaff.toInt())
            setPadding(0, dp(4), 0, dp(10))
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val percentText = TextView(this).apply {
            text = "0%"
            textSize = 12f
            setTextColor(0xff85f5c7.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val etaText = TextView(this).apply {
            text = "Calculando tempo restante…"
            textSize = 12f
            gravity = android.view.Gravity.END
            setTextColor(0xffcbdbe4.toInt())
        }
        metricsRow.addView(percentText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        metricsRow.addView(etaText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val elapsedText = TextView(this).apply {
            text = "Decorrido: 0 s"
            textSize = 11f
            setTextColor(0xff9eb3bf.toInt())
            setPadding(0, dp(4), 0, 0)
        }
        val lastResultText = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(0xff85f5c7.toInt())
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        root.addView(modelText)
        root.addView(stageText)
        root.addView(progressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(metricsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(elapsedText)
        root.addView(lastResultText)
        benchmarkProgressViews = BenchmarkProgressViews(
            modelText = modelText,
            stageText = stageText,
            progressBar = progressBar,
            percentText = percentText,
            etaText = etaText,
            elapsedText = elapsedText,
            lastResultText = lastResultText
        )
        val dialog = showBenchmarkModal(
            title = "Benchmark",
            body = root,
            negativeLabel = "Cancelar",
            onNegative = { LocalAsrHost.operations().cancel(key) },
            onCancel = { LocalAsrHost.operations().cancel(key) }
        )
        benchmarkDialog = dialog
    }

    private fun updateBenchmarkProgress(progress: LocalAsrBenchmark.Progress) {
        val views = benchmarkProgressViews ?: return
        val modelTitle = LocalAsrCatalog.titleFor(progress.modelId)
        views.modelText.text = "Modelo ${progress.routeIndex} de ${progress.totalRoutes} · $modelTitle"
        views.stageText.text =
            "Teste ${progress.pointIndex} de ${progress.totalPoints} · ${progress.threads} threads · ${progress.stage}"
        views.progressBar.progress = progress.percent
        views.percentText.text = "${progress.percent}%"
        views.etaText.text = progress.estimatedRemainingMs?.let { remaining ->
            "Falta ~${LocalAsrBenchmark.formatDuration(remaining)}"
        } ?: "Calculando tempo restante…"
        views.elapsedText.text = "Decorrido: ${LocalAsrBenchmark.formatDuration(progress.elapsedMs)}"
        if (progress.lastResultSummary.isNotBlank()) {
            views.lastResultText.text = "Último: ${progress.lastResultSummary}"
            views.lastResultText.visibility = View.VISIBLE
        }
    }

    /**
     * INT-4B §5.1/§5.2 — roda SÓ os itens marcados. Os modelos que não são
     * Whisper continuam no plano atual (varredura de threads); cada rota do
     * Whisper é medida com os motores do produto, no limite de 3 min por rota
     * e parando em térmica grave. O resultado é guardado por modelo e rota
     * (merge) e a tabela é exibida ao fim; nada é aplicado sem "Aplicar".
     */
    private fun runSelectedBenchmark(items: List<BenchmarkChoice>, selected: Set<String>, wav: File) {
        val chosen = items.filter { it.id in selected }
        if (chosen.isEmpty()) return
        val app = applicationContext
        val ops = LocalAsrHost.operations()
        val category = this.category
        val key = "benchmark:$category"
        val totalRoutes = chosen.size
        val cores = LocalAsrSettings.cores()
        val clockMs = { System.nanoTime() / 1_000_000L }
        ops.submitOnce(key) {
            ops.setState(key, "RUNNING")
            try {
                val runtime = LocalAsrHost.runtime(app)
                val benchmark = LocalAsrBenchmark(
                    factory = LocalAsrHost.benchmarkFactory(app, runtime),
                    clockNanos = System::nanoTime,
                    benchmarkWav = wav,
                    cores = cores,
                    pace = { tickMillis, elapsedMs ->
                        val remaining = (tickMillis - elapsedMs).toLong()
                        if (remaining > 0) Thread.sleep(remaining)
                    }
                )
                val nonWhisper = chosen.filter { !it.whisper }
                val whisperItems = chosen.filter { it.whisper }
                var routeIndex = 0
                if (category == CATEGORY_STREAMING) {
                    val routes = nonWhisper.map { item ->
                        LocalAsrBenchmark.Route(
                            item.routeId, item.modelId,
                            chunkMs = when (item.modelId) {
                                LocalAsrCatalog.N320_ID -> 320
                                LocalAsrCatalog.N560_ID -> 560
                                else -> 1120
                            },
                        )
                    }
                    val base = if (routes.isEmpty()) {
                        LocalAsrBenchmark.StreamingRun(emptyList(), null, false, false)
                    } else {
                        LocalAsrOperations.reserve { ops.cancelled(key) }.use {
                            benchmark.runStreaming(routes, { ops.cancelled(key) }) {
                                ops.publishBenchmarkProgress(key, it)
                            }
                        }
                    }
                    val points = base.points.toMutableList()
                    val incomplete = base.incompleteRoutes.toMutableMap()
                    var cancelled = base.cancelled
                    routeIndex = routes.size
                    val pcm20s = WhisperBenchmark.build20sBlock(wav)
                    val whisperThreads = runCatching { WhisperOrtRoute.threadsEfetivos(app) }.getOrDefault(4)
                    for (item in whisperItems) {
                        val model = WhisperLocalModel.fromCatalogId(item.modelId) ?: continue
                        val route = item.whisperRoute ?: continue
                        val plan = WhisperBenchmarkPlanner.threadsForRoute(route, whisperThreads, cores)
                        val r = if (pcm20s == null) {
                            WhisperBenchmark.StreamingRouteRun(emptyList(), "incompleto: amostra curta", false)
                        } else {
                            val start = clockMs()
                            LocalAsrOperations.reserve { ops.cancelled(key) }.use { WhisperBenchmark.runStreaming(
                                model = model, route = route, threadsPlan = plan, pcm20s = pcm20s,
                                clockMs = clockMs,
                                thermal = { WhisperBenchmark.thermalStatus(app) },
                                cancel = { ops.cancelled(key) },
                                openBlock = { threads, c ->
                                    WhisperBenchmark.openBlockDecoder(app, model, route, threads, c)
                                },
                                onStage = { threads, pointIndex, totalPoints, stage ->
                                    ops.publishBenchmarkProgress(
                                        key,
                                        LocalAsrBenchmark.Progress(
                                            routeIndex = routeIndex + 1,
                                            totalRoutes = totalRoutes,
                                            modelId = item.modelId,
                                            threads = threads,
                                            pointIndex = pointIndex,
                                            totalPoints = totalPoints,
                                            stage = stage,
                                            completedUnits = (pointIndex - 1).toDouble(),
                                            totalUnits = totalPoints.toDouble(),
                                            elapsedMs = clockMs() - start,
                                            estimatedRemainingMs = null,
                                        ),
                                    )
                                },
                            ) }
                        }
                        points += r.points
                        if (r.cancelled) cancelled = true
                        if (r.incompleteReason.isNotBlank()) incomplete[item.routeId] = r.incompleteReason
                        routeIndex++
                    }
                    if (ops.cancelled(key) || cancelled) {
                        ops.publishResult(key, "Teste cancelado — nenhuma recomendação aplicada")
                    } else {
                        val validos = points.filter { it.valid }
                        val run = LocalAsrBenchmark.StreamingRun(
                            points = points,
                            winner = LocalAsrRecommendation.compareStreaming(points),
                            cancelled = false,
                            allDelayed = validos.isNotEmpty() && validos.none { it.apto },
                            incompleteRoutes = incomplete,
                        )
                        runCatching { LocalAsrHost.benchmarkStore(app).saveStreaming(run) }
                            .onFailure {
                                runOnUiThread {
                                    Toast.makeText(app, "Não foi possível salvar o teste.", Toast.LENGTH_LONG).show()
                                }
                            }
                        ops.publishResult(key, run)
                    }
                } else {
                    val routes = nonWhisper.mapNotNull { item ->
                        when (item.modelId) {
                            LocalAsrCatalog.QUALCOMM_CPU_ID ->
                                LocalAsrBenchmark.Route(item.modelId, item.modelId, "cpu")
                            LocalAsrCatalog.QUALCOMM_NPU_ID ->
                                LocalAsrBenchmark.Route(item.modelId, item.modelId, "npu")
                            LocalAsrCatalog.TAGARELA_ID ->
                                LocalAsrBenchmark.Route(item.modelId, item.modelId, "cpu")
                            LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
                                LocalAsrBenchmark.Route(item.modelId, item.modelId, "parakeet-ptbr-30s")
                            else -> null
                        }
                    }
                    val base = if (routes.isEmpty()) {
                        LocalAsrBenchmark.OfflineRun(emptyList(), null, false, emptyMap())
                    } else {
                        LocalAsrOperations.reserve { ops.cancelled(key) }.use {
                            benchmark.runOffline(routes, { ops.cancelled(key) }) {
                                ops.publishBenchmarkProgress(key, it)
                            }
                        }
                    }
                    val points = base.points.toMutableList()
                    val load = base.loadSecondsByRoute.toMutableMap()
                    val incomplete = base.incompleteRoutes.toMutableMap()
                    var cancelled = base.cancelled
                    routeIndex = routes.size
                    val audioSeconds = runCatching { LocalAsrPcm.sampleCount(wav) }
                        .getOrDefault(0L) / 16000.0
                    val whisperThreads = runCatching { WhisperOrtRoute.threadsEfetivos(app) }.getOrDefault(4)
                    for (item in whisperItems) {
                        val model = WhisperLocalModel.fromCatalogId(item.modelId) ?: continue
                        val route = item.whisperRoute ?: continue
                        val plan = WhisperBenchmarkPlanner.threadsForRoute(route, whisperThreads, cores)
                        val start = clockMs()
                        val r = LocalAsrOperations.reserve { ops.cancelled(key) }.use { WhisperBenchmark.runOffline(
                            model = model, route = route, threadsPlan = plan, sampleWav = wav,
                            audioSeconds = audioSeconds,
                            clockMs = clockMs,
                            thermal = { WhisperBenchmark.thermalStatus(app) },
                            cancel = { ops.cancelled(key) },
                            openEngine = { threads, c ->
                                WhisperBenchmark.openOfflineEngine(app, model, route, threads, c)
                            },
                            onStage = { threads, pointIndex, totalPoints, stage ->
                                ops.publishBenchmarkProgress(
                                    key,
                                    LocalAsrBenchmark.Progress(
                                        routeIndex = routeIndex + 1,
                                        totalRoutes = totalRoutes,
                                        modelId = item.modelId,
                                        threads = threads,
                                        pointIndex = pointIndex,
                                        totalPoints = totalPoints,
                                        stage = stage,
                                        completedUnits = (pointIndex - 1).toDouble(),
                                        totalUnits = totalPoints.toDouble(),
                                        elapsedMs = clockMs() - start,
                                        estimatedRemainingMs = null,
                                    ),
                                )
                            },
                        ) }
                        points += r.points
                        load += r.loadSeconds
                        if (r.cancelled) cancelled = true
                        if (r.incompleteReason.isNotBlank()) incomplete[item.routeId] = r.incompleteReason
                        routeIndex++
                    }
                    if (ops.cancelled(key) || cancelled) {
                        ops.publishResult(key, "Teste cancelado — nenhuma recomendação aplicada")
                    } else {
                        val run = LocalAsrBenchmark.OfflineRun(
                            points = points,
                            winner = LocalAsrRecommendation.compareOffline(points),
                            cancelled = false,
                            loadSecondsByRoute = load,
                            incompleteRoutes = incomplete,
                        )
                        runCatching { LocalAsrHost.benchmarkStore(app).saveOffline(run) }
                            .onFailure {
                                runOnUiThread {
                                    Toast.makeText(app, "Não foi possível salvar o teste.", Toast.LENGTH_LONG).show()
                                }
                            }
                        ops.publishResult(key, run)
                    }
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
    // ------------------------------------------------- tabela de resultados
    // O resultado MEDIDO fica salvo/exibido separado do valor APLICADO: nada
    // aqui muda threads sem clique explícito (Aplicar ou Configurar).
    // Aplicar preenche apenas o número de threads ideal de cada modelo medido,
    // sem alterar qual modelo está selecionado nas Configurações.

    private fun fmtSavedAt(savedAtMs: Long?): String =
        savedAtMs?.let {
            java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT,
                java.util.Locale.forLanguageTag("pt-BR")
            ).format(java.util.Date(it))
        } ?: ""

    private fun showBenchmarkModal(
        title: String,
        body: View,
        negativeLabel: String,
        onNegative: (() -> Unit)? = null,
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null,
        positiveLabel: String? = null,
        onPositive: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): AlertDialog {
        lateinit var dialog: AlertDialog
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.BLACK)
                setStroke(dp(1), 0xFF20343E.toInt())
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        val header = TextView(this).apply {
            text = title
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setBackgroundColor(Color.BLACK)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val topDivider = View(this).apply { setBackgroundColor(0xFF20343E.toInt()) }
        val bottomDivider = View(this).apply { setBackgroundColor(0xFF20343E.toInt()) }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        if (neutralLabel != null) {
            footer.addView(Button(this).apply {
                text = neutralLabel
                styleModelButton()
                setOnClickListener {
                    dialog.dismiss()
                    onNeutral?.invoke()
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        footer.addView(Button(this).apply {
            text = negativeLabel
            styleModelButton()
            setOnClickListener {
                dialog.dismiss()
                onNegative?.invoke()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            if (positiveLabel != null) marginEnd = dp(8)
        })
        if (positiveLabel != null) {
            footer.addView(Button(this).apply {
                text = positiveLabel
                styleModelButton()
                setOnClickListener {
                    dialog.dismiss()
                    onPositive?.invoke()
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        container.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        container.addView(topDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        container.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(bottomDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        container.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        dialog = AlertDialog.Builder(this)
            .setView(container)
            .apply { if (onCancel != null) setOnCancelListener { onCancel() } }
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        return dialog
    }

    private fun applyThreadsFor(modelId: String, backend: String, threads: Int) {
        when {
            isNemotron(modelId) -> LocalAsrSettings.setNemotronThreads(modelId, threads)
            modelId == LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.setTagarelaThreads(threads)
            modelId == LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
                LocalAsrSettings.setParakeetPtBr30sThreads(threads)
            LocalAsrCatalog.isQualcomm(modelId) -> LocalAsrSettings.setQualcommThreadsFor(
                LocalAsrCatalog.backendFor(modelId, backend), threads
            )
        }
    }

    private fun showMeasurements(
        winner: LocalAsrRecommendation.Winner?,
        recommendations: List<LocalAsrRecommendation.ThreadRecommendation>,
        savedAtMs: Long?,
        delayed: Boolean = false,
        whisperThreads: Int? = null,
        incomplete: Map<String, String> = emptyMap(),
        fill: AsrPerformanceTable.() -> Unit
    ) {
        val summary = buildString {
            if (savedAtMs != null) appendLine("Medido em ${fmtSavedAt(savedAtMs)}")
            // INT-5 §2.1 — uma sugestão só para o Whisper (vale para todas as rotas);
            // a regra mora no seam puro BenchmarkTableText.
            append(
                BenchmarkTableText.suggestionLines(winner, whisperThreads) { LocalAsrCatalog.titleFor(it) }
                    .joinToString("\n")
            )
            if (delayed) append("\nTodos os modelos apresentaram atraso.")
            if (incomplete.isNotEmpty()) {
                append("\nIncompleto: ")
                append(incomplete.values.filter { it.isNotBlank() }.distinct().joinToString("; "))
            }
        }
        val positiveAction: (() -> Unit)? = if (recommendations.isNotEmpty() || whisperThreads != null) {
            {
                recommendations.forEach { rec ->
                    applyThreadsFor(rec.modelId, rec.backend, rec.threads)
                }
                if (whisperThreads != null) {
                    WhisperOrtRoute.setThreads(this, whisperThreads)
                }
                val message = buildString {
                    if (recommendations.isNotEmpty()) {
                        if (recommendations.size == 1) {
                            val only = recommendations.first()
                            append("Threads aplicadas: ${LocalAsrCatalog.titleFor(only.modelId)} (${only.threads})")
                        } else {
                            append("Threads ideais aplicadas para ${recommendations.size} modelos medidos")
                        }
                    }
                    if (whisperThreads != null) {
                        if (isNotEmpty()) append(" · ")
                        append("Whisper: $whisperThreads threads em todas as rotas")
                    }
                }
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                refreshCards()
            }
        } else null
        showBenchmarkModal(
            title = "Benchmark",
            body = AsrPerformanceTable(this, summary).apply(fill),
            negativeLabel = "Fechar",
            neutralLabel = "Refazer teste",
            onNeutral = { showRecommendation() },
            positiveLabel = if (positiveAction != null) "Aplicar" else null,
            onPositive = positiveAction
        )
    }

    private fun sectionTitleFor(routeId: String): String {
        for (model in WhisperLocalModel.entries) {
            for (route in br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.entries) {
                if (WhisperBenchmarkIds.routeKey(model, route) == routeId) {
                    return "${model.title} — ${WhisperLocalRoutes.screenName(route)}"
                }
            }
        }
        return LocalAsrCatalog.titleFor(routeId)
    }

    private fun sectionTitleFor(routeId: String, dateMs: Long?): String {
        val base = sectionTitleFor(routeId)
        return if (dateMs != null) "$base — ${fmtSavedAt(dateMs)}" else base
    }

    // INT-6A §2.2 — a sugestão global mora no seam puro e é a mesma para a
    // tabela ao vivo e para a tabela salva: as duas usam o universo de pontos
    // salvos por rota (o que falhou em qualquer rota medida continua no cálculo).
    private fun sugerirThreadsOffline(points: List<LocalAsrRecommendation.OfflinePoint>): Int? {
        val salvos = runCatching {
            LocalAsrHost.benchmarkStore(applicationContext).loadOfflineEntries().flatMap { it.points }
        }.getOrNull().orEmpty()
        return WhisperThreadSuggestion.offline(salvos.ifEmpty { points })
    }

    private fun sugerirThreadsStreaming(points: List<LocalAsrRecommendation.StreamPoint>): Int? {
        val salvos = runCatching {
            LocalAsrHost.benchmarkStore(applicationContext).loadStreamingEntries().flatMap { it.points }
        }.getOrNull().orEmpty()
        return WhisperThreadSuggestion.streaming(salvos.ifEmpty { points })
    }

    private fun showOfflineBenchmarkResult(run: LocalAsrBenchmark.OfflineRun) {
        if (run.cancelled) {
            Toast.makeText(this, "Teste cancelado — nenhuma recomendação aplicada", Toast.LENGTH_LONG).show()
            return
        }
        val now = System.currentTimeMillis()
        showOfflineTable(
            run.points, run.winner, savedAtMs = now,
            entryDates = run.points.map { it.routeId }.distinct().associateWith { now },
            incomplete = run.incompleteRoutes,
        )
    }

    private fun showOfflineTable(
        points: List<LocalAsrRecommendation.OfflinePoint>,
        winner: LocalAsrRecommendation.Winner?,
        savedAtMs: Long?,
        entryDates: Map<String, Long> = emptyMap(),
        incomplete: Map<String, String> = emptyMap(),
    ) {
        val best = LocalAsrRecommendation.bestPerRoute(points)
        val recommendations = LocalAsrRecommendation.recommendedThreadsOffline(points)
        val dateOrNull = { routeId: String -> entryDates[routeId] ?: savedAtMs }
        showMeasurements(
            winner, recommendations, savedAtMs,
            whisperThreads = sugerirThreadsOffline(points),
            incomplete = incomplete,
        ) {
            for ((routeId, measurements) in points.groupBy { it.routeId }) {
                sectionTitle(sectionTitleFor(routeId, dateOrNull(routeId)))
                incomplete[routeId]?.takeIf { it.isNotBlank() }?.let { note(it) }
                for (p in measurements) {
                    point(p.threads, p.speed, p.firstTextSeconds?.times(1000), best[routeId] == p,
                        if (p.valid) null else p.error)
                }
            }
        }
    }

    private fun showStreamingBenchmarkResult(run: LocalAsrBenchmark.StreamingRun) {
        if (run.cancelled) {
            Toast.makeText(this, "Teste cancelado — nenhuma recomendação aplicada", Toast.LENGTH_LONG).show()
            return
        }
        val now = System.currentTimeMillis()
        showStreamingTable(
            run.points, run.winner, run.allDelayed, savedAtMs = now,
            entryDates = run.points.map { it.routeId }.distinct().associateWith { now },
            incomplete = run.incompleteRoutes,
        )
    }

    private fun showStreamingTable(
        points: List<LocalAsrRecommendation.StreamPoint>,
        winner: LocalAsrRecommendation.Winner?,
        allDelayed: Boolean,
        savedAtMs: Long?,
        entryDates: Map<String, Long> = emptyMap(),
        incomplete: Map<String, String> = emptyMap(),
    ) {
        val best = points.filter { it.valid && it.burstsMs.isNotEmpty() }
            .groupBy { it.routeId }
            .mapValues { (_, ps) ->
                val pool = ps.filter { it.apto }.ifEmpty { ps }
                pool.sortedWith(
                    compareByDescending<LocalAsrRecommendation.StreamPoint> { it.onTimePct }
                        .thenBy { it.p95 / maxOf(1, it.chunkMs) }
                        .thenBy { it.threads }
                        .thenBy { it.firstTextMs ?: Double.POSITIVE_INFINITY }
                ).first()
            }
        val recommendations = LocalAsrRecommendation.recommendedThreadsStreaming(points)
        val dateOrNull = { routeId: String -> entryDates[routeId] ?: savedAtMs }
        showMeasurements(
            winner, recommendations, savedAtMs, allDelayed,
            whisperThreads = sugerirThreadsStreaming(points),
            incomplete = incomplete,
        ) {
            for ((routeId, measurements) in points.groupBy { it.routeId }) {
                // INT-5 §2.3 — no Whisper a 3ª coluna é o custo do bloco de 20 s.
                sectionTitle(
                    sectionTitleFor(routeId, dateOrNull(routeId)),
                    thirdColumn = BenchmarkTableText.streamingThirdColumn(routeId),
                )
                incomplete[routeId]?.takeIf { it.isNotBlank() }?.let { note(it) }
                for (p in measurements) {
                    point(p.threads, p.speed, p.firstTextMs, best[routeId] == p,
                        if (p.valid) null else p.error)
                }
            }
        }
    }
    // ------------------------------------------------------------------ apoio

    private fun statFreeBytes(): Long = runCatching {
        StatFs(LocalAsrHost.runtime(this).rootDir.absolutePath).availableBytes
    }.getOrDefault(0L)

    private fun npuEligibilityNow() = LocalAsrHardwarePolicy.npuDownload(LocalAsrHost.npuFacts(this))

    companion object {
        const val EXTRA_CATEGORY = "local_asr_category"
        const val CATEGORY_OFFLINE = LocalAsrModelCards.CATEGORY_OFFLINE
        const val CATEGORY_STREAMING = LocalAsrModelCards.CATEGORY_STREAMING
    }
}
