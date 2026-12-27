package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.LinearLayout
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import java.io.File
import java.util.concurrent.Executors
import okhttp3.Call
import okhttp3.OkHttpClient

/** Tela de configuracao de modelos e servidores.
 *
 * Persistencia em ModelServerStore/TranscriptionModelStore; a chamada
 * externa e das telas de transcricao.
 */

class ModelSettingsActivity : AppCompatActivity() {
    private data class TextModelControls(
        val modelGroup: RadioGroup,
        val proxyControls: View,
        val proxyGroup: RadioGroup,
        val reasoningControls: View,
        val reasoningGroup: RadioGroup,
    )

    private lateinit var restSelector: Spinner
    private lateinit var streamSelector: Spinner
    private lateinit var restUnavailable: TextView
    private lateinit var streamUnavailable: TextView
    private lateinit var restRouteLabel: TextView
    private lateinit var streamRouteLabel: TextView
    private lateinit var restTinyPrecision: TextView
    private lateinit var streamTinyPrecision: TextView
    private lateinit var emulatedRow: View
    private lateinit var emulatedCheck: CheckBox
    private lateinit var emulatedHelp: Button
    private var sttInstalled: Set<String> = emptySet()
    private var sttInventoryReady = false
    private var whisperOn = false
    private var whisperFacts: Map<WhisperLocalModel, WhisperRouteFacts> = emptyMap()
    private var whisperReady: Set<WhisperLocalModel> = emptySet()
    private var emulatedPopulating = false
    private var lastEmulatedHelp: String = ""
    @Volatile private var sttGeneration = 0
    private val sttExecutor = Executors.newSingleThreadExecutor()
    private lateinit var historyControls: TextModelControls
    private lateinit var statementControls: TextModelControls
    private lateinit var partsSection: View
    private lateinit var partsMethodGroup: RadioGroup
    private lateinit var partsModelControls: View
    private lateinit var partsModelGroup: RadioGroup
    private lateinit var partsProxyModelLabel: View
    private lateinit var partsProxyModelGroup: RadioGroup
    private lateinit var partsReasoningLabel: View
    private lateinit var partsReasoningGroup: RadioGroup
    private var populating = false
    // INT-3A §3 — o Spinner entrega `onItemSelected` atrasado depois de
    // trocar o adapter; sem uma janela de silêncio, abrir a tela ou cancelar o
    // diálogo de rota reabria o chooser e trocava a seleção sozinho.
    private var selectionSuppressedUntil = 0L
    private val selectionSuppressHandler = Handler(Looper.getMainLooper())
    private val clearSelectionSuppression = Runnable { selectionSuppressedUntil = 0L }
    private val modelHandler = Handler(Looper.getMainLooper())
    private val modelClient = OkHttpClient()
    private var modelCall: Call? = null
    private var modelRefreshGeneration = 0
    private val modelRefresh = object : Runnable {
        override fun run() {
            val generation = modelRefreshGeneration
            modelCall = TranscriptAssistantClient.refreshLocalModel(modelClient) { result ->
                runOnUiThread {
                    if (generation == modelRefreshGeneration && !isFinishing && !isDestroyed && result.isSuccess) {
                        populateAll()
                    }
                }
            }
            modelHandler.postDelayed(this, 30000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_model_settings)
        restSelector = findViewById(R.id.stt_rest_selector)
        streamSelector = findViewById(R.id.stt_stream_selector)
        restUnavailable = findViewById(R.id.stt_rest_unavailable)
        streamUnavailable = findViewById(R.id.stt_stream_unavailable)
        restRouteLabel = findViewById(R.id.stt_rest_route)
        streamRouteLabel = findViewById(R.id.stt_stream_route)
        restTinyPrecision = findViewById(R.id.stt_rest_tiny_precision)
        streamTinyPrecision = findViewById(R.id.stt_stream_tiny_precision)
        emulatedRow = findViewById(R.id.stt_whisper_emulated_row)
        emulatedCheck = findViewById(R.id.stt_whisper_emulated)
        emulatedHelp = findViewById(R.id.stt_whisper_emulated_help)
        emulatedCheck.setOnCheckedChangeListener { _, checked ->
            if (!emulatedPopulating) {
                LocalAsrSettings.selectWhisperEmulated(checked)
                refreshWhisperControls(LocalAsrSettings.readStateRaw())
            }
        }
        emulatedHelp.setOnClickListener { showEmulatedHelp() }
        restSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (populating || SystemClock.uptimeMillis() < selectionSuppressedUntil) return
                val item = currentWhite.getOrNull(position) ?: return
                if (item.unavailable) {
                    refreshWhisperControls(LocalAsrSettings.readStateRaw())
                    return
                }
                if (handleWhisperSelection(item.id, white = true)) return
                if (item.id == LocalAsrCatalog.QUALCOMM_NPU_ID) {
                    val eligibility = npuEligibilityNow()
                    if (!eligibility.eligible) {
                        Toast.makeText(
                            this@ModelSettingsActivity,
                            eligibility.reason,
                            Toast.LENGTH_LONG
                        ).show()
                        populateSttSelectors()
                        return
                    }
                }
                if (LocalAsrCatalog.isQualcomm(item.id) &&
                    !qualcommVariantQuickInstalled(item.id)
                ) {
                    offerLocalModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
                    populateSttSelectors()
                    return
                }
                LocalAsrSettings.setRestId(item.id)
                refreshWhisperControls(LocalAsrSettings.readStateRaw())
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        streamSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (populating || SystemClock.uptimeMillis() < selectionSuppressedUntil) return
                val item = currentRed.getOrNull(position) ?: return
                if (item.unavailable) {
                    refreshWhisperControls(LocalAsrSettings.readStateRaw())
                    return
                }
                if (handleWhisperSelection(item.id, white = false)) return
                LocalAsrSettings.setStreamId(item.id)
                refreshWhisperControls(LocalAsrSettings.readStateRaw())
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        findViewById<Button>(R.id.stt_add_offline).apply { styleModelButton() }
            .setOnClickListener {
                offerLocalModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
            }
        findViewById<Button>(R.id.stt_add_stream).apply { styleModelButton() }
            .setOnClickListener {
                offerLocalModels(LocalAsrModelsActivity.CATEGORY_STREAMING)
            }
        historyControls = TextModelControls(
            modelGroup = findViewById(R.id.radio_history_models),
            proxyControls = findViewById(R.id.history_proxy_controls),
            proxyGroup = findViewById(R.id.radio_history_proxy_models),
            reasoningControls = findViewById(R.id.history_reasoning_controls),
            reasoningGroup = findViewById(R.id.radio_history_reasoning),
        )
        statementControls = TextModelControls(
            modelGroup = findViewById(R.id.radio_statement_models),
            proxyControls = findViewById(R.id.statement_proxy_controls),
            proxyGroup = findViewById(R.id.radio_statement_proxy_models),
            reasoningControls = findViewById(R.id.statement_reasoning_controls),
            reasoningGroup = findViewById(R.id.radio_statement_reasoning),
        )
        partsSection = findViewById(R.id.parts_extraction_section)
        partsMethodGroup = findViewById(R.id.radio_parts_extraction)
        partsModelControls = findViewById(R.id.parts_model_controls)
        partsModelGroup = findViewById(R.id.radio_parts_model)
        partsProxyModelLabel = findViewById(R.id.label_parts_proxy_model)
        partsProxyModelGroup = findViewById(R.id.radio_parts_proxy_model)
        partsReasoningLabel = findViewById(R.id.label_parts_reasoning)
        partsReasoningGroup = findViewById(R.id.radio_parts_reasoning)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.button_api_keys).apply { styleModelButton() }
            .setOnClickListener {
                startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
            }
        findViewById<Button>(R.id.button_prompts).apply { styleModelButton() }
            .setOnClickListener {
                startActivity(Intent(this, PromptsSettingsActivity::class.java))
            }
        findViewById<Button>(R.id.button_advanced).apply { styleModelButton() }
            .setOnClickListener {
            startActivity(Intent(this, AdvancedSettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        populateAll()
        modelHandler.post(modelRefresh)
    }

    override fun onPause() {
        sttGeneration += 1
        modelRefreshGeneration += 1
        modelHandler.removeCallbacks(modelRefresh)
        modelCall?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        sttExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun populateAll() {
        populating = true
        populateTranscription()
        populateText(TextModelPurpose.HISTORY, historyControls)
        populateText(TextModelPurpose.STATEMENT, statementControls)
        populateParts()
        populating = false
        refreshVisibility()
    }

    private var currentWhite: List<SttRoutePolicy.SelectorItem> = emptyList()
    private var currentRed: List<SttRoutePolicy.SelectorItem> = emptyList()

    private fun populateTranscription() {
        refreshSttSelectorsAsync()
    }

    /** Recalcula instalados fora da UI e repopula os seletores com guarda de geracao. */
    private fun refreshSttSelectorsAsync() {
        val generation = ++sttGeneration
        val pkg = packageName
        sttExecutor.execute {
            val enabled = LocalAsrCatalog.runtimeEnabled(pkg)
            val facts = if (enabled) WhisperLocalModel.entries.associateWith { model ->
                runCatching { WhisperLocalRouteFacts.collect(this, model) }
                    .getOrElse { WhisperRouteFacts("", 0, null, null) }
            } else emptyMap()
            val ready = if (enabled) {
                WhisperLocalModel.entries.filter { model ->
                    facts[model]?.let { f ->
                        WhisperLocalRoutes.decideAll(model, f).any { it.status == WhisperRouteStatus.PRONTA }
                    } == true
                }.toSet()
            } else emptySet()
            val installed = runCatching {
                val runtime = LocalAsrHost.runtime(this)
                LocalAsrEngines.installedModelIdsQuick(
                    runtime, LocalAsrHost.installer(this), LocalAsrHost.manifest(this),
                    whisperReadyModels = ready, includeWhisper = enabled,
                )
            }.getOrDefault(emptySet())
            runOnUiThread {
                if (generation == sttGeneration && !isFinishing && !isDestroyed) {
                    whisperOn = enabled
                    whisperFacts = facts
                    whisperReady = ready
                    sttInstalled = installed
                    sttInventoryReady = true
                    populateSttSelectors()
                }
            }
        }
    }

    private fun descriptorLabel(descriptor: LocalAsrCatalog.Descriptor): String = when {
        descriptor.id == TranscriptionModelStore.SERVER_NAME -> {
            val server = TranscriptionModelStore.readConfigs()
                .firstOrNull { it.name == TranscriptionModelStore.SERVER_NAME }
            "servidor (${server?.displayModelName ?: "granite-speech-4.1-2b-nar"})"
        }
        else -> descriptor.title
    }

    private fun populateSttSelectors() {
        val wasPopulating = populating
        populating = true
        try {
            val validNames = TranscriptionModelStore.remoteNames() +
                LocalAsrCatalog.offlineIds(whisperOn) + LocalAsrCatalog.onlineIds(whisperOn)
            LocalAsrSettings.ensureMigrated(validNames)
            val state = LocalAsrSettings.readStateRaw()
            val remote = TranscriptionModelStore.remoteDescriptors()
            val whiteElegiveis = SttRoutePolicy.eligibleForWhite(remote, sttInstalled, whisperOn)
            val redElegiveis = SttRoutePolicy.eligibleForRed(remote, sttInstalled, whisperOn)
            // INT-4B §2.6 — o modelo gravado aparece marcado como indisponível
            // nos dois seletores, em vez de o Spinner mostrar outro modelo.
            currentWhite = SttRoutePolicy.selectorItems(
                eligible = whiteElegiveis,
                storedId = state.restId,
                labelOf = { descriptorLabel(it) },
                labelForMissing = { id -> selectorLabelForMissing(id) },
            )
            currentRed = SttRoutePolicy.selectorItems(
                eligible = redElegiveis,
                storedId = state.streamId,
                labelOf = { descriptorLabel(it) },
                labelForMissing = { id -> selectorLabelForMissing(id) },
            )
            val whiteLabels = if (!sttInventoryReady) {
                listOf("Carregando modelos locais…")
            } else {
                currentWhite.map { it.label }
            }
            val redLabels = if (!sttInventoryReady) {
                listOf("Carregando modelos locais…")
            } else {
                currentRed.map { it.label }
            }
            restSelector.adapter = modelSpinnerAdapter(this, whiteLabels)
            streamSelector.adapter = modelSpinnerAdapter(this, redLabels)
            val whiteIndex = currentWhite.indexOfFirst { it.id == state.restId }
            val redIndex = currentRed.indexOfFirst { it.id == state.streamId }
            restUnavailable.text = if (currentWhite.getOrNull(whiteIndex)?.unavailable == true) {
                "Modelo escolhido indisponível — selecione outro"
            } else "Modelo indisponível — selecione outro"
            streamUnavailable.text = if (currentRed.getOrNull(redIndex)?.unavailable == true) {
                "Modelo escolhido indisponível — selecione outro"
            } else "Modelo indisponível — selecione outro"
            restUnavailable.visibility =
                if (sttInventoryReady && (state.restId.isBlank() || whiteIndex < 0 ||
                        currentWhite.getOrNull(whiteIndex)?.unavailable == true)) View.VISIBLE else View.GONE
            streamUnavailable.visibility =
                if (sttInventoryReady && (state.streamId.isBlank() || redIndex < 0 ||
                        currentRed.getOrNull(redIndex)?.unavailable == true)) View.VISIBLE else View.GONE
            if (whiteIndex >= 0) restSelector.setSelection(whiteIndex)
            if (redIndex >= 0) streamSelector.setSelection(redIndex)
            refreshWhisperControls(state)
            suppressSpinnerCallbacks()
        } finally {
            populating = wasPopulating
        }
    }

    /** Rótulo do modelo gravado que saiu da lista de elegíveis (Whisper, API ou servidor). */
    private fun selectorLabelForMissing(id: String): String {
        val remoto = TranscriptionModelStore.remoteDescriptors().firstOrNull { it.id == id }
        val base = when {
            remoto != null -> descriptorLabel(remoto)
            LocalAsrCatalog.isWhisper(id) -> LocalAsrCatalog.titleFor(id)
            else -> LocalAsrCatalog.titleFor(id).takeIf { it != id } ?: id
        }
        return "$base (indisponível)"
    }

    private fun suppressSpinnerCallbacks() {
        selectionSuppressedUntil = SystemClock.uptimeMillis() + 500L
        selectionSuppressHandler.removeCallbacks(clearSelectionSuppression)
        selectionSuppressHandler.postDelayed(clearSelectionSuppression, 600L)
    }

    private fun restoreRouteSelection(white: Boolean) {
        val state = LocalAsrSettings.readStateRaw()
        val list = if (white) currentWhite else currentRed
        val wanted = if (white) state.restId else state.streamId
        val index = list.indexOfFirst { it.id == wanted }
        val wasPopulating = populating
        populating = true
        try {
            if (index >= 0) {
                if (white) restSelector.setSelection(index) else streamSelector.setSelection(index)
            }
            refreshWhisperControls(state)
            suppressSpinnerCallbacks()
        } finally {
            populating = wasPopulating
        }
    }

    private fun handleWhisperSelection(id: String, white: Boolean): Boolean {
        if (!whisperOn || !LocalAsrCatalog.isWhisper(id)) return false
        val model = LocalAsrCatalog.whisperModelFor(id)
        val facts = model?.let { whisperFacts[it] }
        if (model == null || facts == null) {
            Toast.makeText(this, "Modelo indisponível: Whisper local desconhecido ($id)", Toast.LENGTH_LONG).show()
            populateSttSelectors()
            return true
        }
        val stored = LocalAsrSettings.whisperRouteId(model)
        return when (val action = WhisperSelectorPolicy.select(id, facts, stored, true)) {
            is WhisperSelectorPolicy.SelectionAction.Applied -> {
                if (white) LocalAsrSettings.setRestId(id) else LocalAsrSettings.setStreamId(id)
                populateSttSelectors()
                true
            }
            is WhisperSelectorPolicy.SelectionAction.AskRoute -> {
                showRouteChooser(id, white, model, action.options, action.reason, unavailable = false)
                true
            }
            is WhisperSelectorPolicy.SelectionAction.Unavailable -> {
                val options = WhisperSelectorPolicy.readyOptions(model, facts)
                if (options.isNotEmpty()) {
                    showRouteChooser(id, white, model, options, action.reason, unavailable = true)
                } else {
                    Toast.makeText(this, action.reason, Toast.LENGTH_LONG).show()
                    populateSttSelectors()
                }
                true
            }
        }
    }

    private fun showRouteChooser(
        id: String,
        white: Boolean,
        model: WhisperLocalModel,
        options: List<WhisperSelectorPolicy.RouteOption>,
        reason: String,
        unavailable: Boolean,
    ) {
        val labels = options.map { it.label }.toTypedArray()
        val title = if (unavailable) "Rota indisponível — escolha outra" else "Escolha a rota de ${model.title}"
        val reasonText = reason.ifBlank { "Mais de uma rota pronta; escolha explicitamente." }
        // INT-3A §3.1 — o Android mostra só a mensagem quando o Builder recebe
        // setMessage e setItems juntos (a lista não aparece e não dá para
        // escolher). O motivo vai num título customizado e a lista fica no
        // corpo do diálogo (setItems), que é o próprio ListView.
        val titleView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(4))
        }
        titleView.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 20f
        })
        if (reasonText.isNotBlank()) {
            titleView.addView(TextView(this).apply {
                text = reasonText
                setTextColor(0xFFB8F7FF.toInt())
                textSize = 14f
            })
        }
        // INT-4 §2.4 — o diálogo usa o overlay escuro do app (o mesmo dos
        // downloads): título branco e motivo azul-claro ficam legíveis sobre o
        // fundo escuro, em vez de sumirem no branco do tema diurno.
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, R.style.ThemeOverlay_SIG_DownloadDialog,
        )
            .setCustomTitle(titleView)
            .setItems(labels) { _, which ->
                val option = options[which]
                LocalAsrSettings.selectWhisperRoute(model, option.route.id)
                if (white) LocalAsrSettings.setRestId(id) else LocalAsrSettings.setStreamId(id)
                populateSttSelectors()
            }
            .setNegativeButton("Cancelar") { _, _ -> restoreRouteSelection(white) }
            .setOnCancelListener { restoreRouteSelection(white) }
            .show()
    }

    private fun refreshWhisperControls(state: LocalAsrSettings.State) {
        val whiteModel = if (whisperOn) LocalAsrCatalog.whisperModelFor(state.restId) else null
        val redModel = if (whisperOn) LocalAsrCatalog.whisperModelFor(state.streamId) else null
        applyWhisperDisplay(
            state.restId, whiteModel, restRouteLabel, restUnavailable, restTinyPrecision, white = true,
        )
        applyWhisperDisplay(
            state.streamId, redModel, streamRouteLabel, streamUnavailable, streamTinyPrecision, white = false,
        )
        updateEmulatedOption(state.streamId, redModel)
    }

    /** INT-9 §3 — o aviso de precisão é só do Tiny: mostra ou esconde, nada mais. */
    private fun applyTinyPrecisionWarning(warning: TextView, model: WhisperLocalModel?) {
        warning.text = WhisperTinyPrecisionWarning.TEXT
        warning.visibility =
            if (whisperOn && WhisperTinyPrecisionWarning.appliesTo(model)) View.VISIBLE else View.GONE
    }

    private fun applyWhisperDisplay(
        id: String,
        model: WhisperLocalModel?,
        routeView: TextView,
        unavailable: TextView,
        precisionWarning: TextView,
        white: Boolean,
    ) {
        applyTinyPrecisionWarning(precisionWarning, model)
        if (!whisperOn || model == null) {
            routeView.visibility = View.GONE
            if (whisperOn && id.startsWith("local.whisper")) {
                unavailable.text = "Modelo indisponível: modelo Whisper local desconhecido: $id"
                unavailable.visibility = View.VISIBLE
            }
            return
        }
        val facts = whisperFacts[model]
        if (facts == null) {
            routeView.visibility = View.GONE
            unavailable.text = "Modelo indisponível: fatos do aparelho indisponíveis"
            unavailable.visibility = View.VISIBLE
            return
        }
        val stored = LocalAsrSettings.whisperRouteId(model)
        when (val c = WhisperSelectorPolicy.choice(model, facts, stored)) {
            is WhisperSelectorPolicy.RouteChoice.Ready -> {
                routeView.text = "Rota: ${c.label}"
                routeView.visibility = View.VISIBLE
                unavailable.visibility = View.GONE
            }
            is WhisperSelectorPolicy.RouteChoice.Choose -> {
                routeView.text = "Escolha uma rota para ${model.title}"
                routeView.visibility = View.VISIBLE
                unavailable.text = "Rota não escolhida: ${c.reason}"
                unavailable.visibility = View.VISIBLE
            }
            is WhisperSelectorPolicy.RouteChoice.Unavailable -> {
                routeView.visibility = View.GONE
                unavailable.text = "Modelo indisponível: " +
                    c.reason.removePrefix("rota gravada indisponível: ")
                unavailable.visibility = View.VISIBLE
            }
        }
        if (!white) {
            // id já resolvido por apply
        }
    }

    private fun updateEmulatedOption(selectedId: String, model: WhisperLocalModel?) {
        if (!whisperOn || model == null) {
            emulatedRow.visibility = View.GONE
            lastEmulatedHelp = ""
            return
        }
        val facts = whisperFacts[model]
        val route = facts?.let {
            when (val c = WhisperSelectorPolicy.choice(model, it, LocalAsrSettings.whisperRouteId(model))) {
                is WhisperSelectorPolicy.RouteChoice.Ready -> c.route
                else -> null
            }
        }
        val currentsThreads = runCatching { WhisperOrtRoute.threadsEfetivos(this) }.getOrDefault(4)
        val deviceCost = if (route == null) null else runCatching {
            WhisperBlockMeasurement.deviceCost(
                LocalAsrHost.benchmarkStore(applicationContext).loadStreamingEntries(),
                model, route, currentsThreads,
            )
        }.getOrNull()
        val state = StreamingEmuladoOption.state(
            selectedModelId = selectedId,
            route = route,
            storedPreference = LocalAsrSettings.whisperEmulatedStored(),
            whisperEnabled = whisperOn,
            deviceCost = deviceCost,
        )
        emulatedRow.visibility = if (state.visivel) View.VISIBLE else View.GONE
        lastEmulatedHelp = state.ajuda
        emulatedPopulating = true
        try {
            emulatedCheck.isEnabled = state.habilitada
            emulatedCheck.isChecked = state.marcada
            emulatedCheck.alpha = if (state.habilitada) 1f else 0.55f
        } finally {
            emulatedPopulating = false
        }
    }

    private fun showEmulatedHelp() {
        AlertDialog.Builder(this)
            .setTitle("Streaming emulado")
            .setMessage(lastEmulatedHelp.ifBlank { StreamingEmuladoHelp.text(null) })
            .setPositiveButton("Fechar", null)
            .show()
    }

    /** Marcador rapido de bloco (sem hash de GB na UI) para o ID Qualcomm escolhido. */
    private fun qualcommVariantQuickInstalled(modelId: String): Boolean {
        val runtime = LocalAsrHost.runtime(this)
        val npu = LocalAsrCatalog.backendFor(
            modelId, LocalAsrSettings.qualcommBackend()
        ) == "npu"
        val blockId = if (npu) "qualcomm-npu" else "qualcomm-cpu"
        val dir = runtime.installedBlockDir(blockId)
        val encoderName = if (npu) "encoder_ctx.onnx" else "encoder.onnx"
        return File(dir, ".asr-valid").isFile && File(dir, encoderName).isFile
    }

    private fun npuEligibilityNow(): LocalAsrHardwarePolicy.Eligibility {
        val manifest = LocalAsrHost.manifest(this)
        val npuInstalled = LocalAsrHost.installer(this).packageInstalledQuick("qualcomm-npu", manifest)
        return LocalAsrHardwarePolicy.npuEligibility(
            LocalAsrHardwarePolicy.Input(
                abi = LocalAsrEngines.abi(),
                sdkInt = Build.VERSION.SDK_INT,
                socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL ?: "" else "",
                hasHtpV81Context = npuInstalled,
                htpContextValid = npuInstalled,
                qairtRuntimePresent = QairtDependencyManager.isInstalled(this),
                htpStubPresent = QairtDependencyManager.htpArchitecture(this) == "81"
            )
        )
    }

    private fun offerLocalModels(category: String) {
        startActivity(
            Intent(this, LocalAsrModelsActivity::class.java)
                .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, category)
        )
    }

    private fun populateText(purpose: TextModelPurpose, controls: TextModelControls) {
        controls.modelGroup.removeAllViews()
        ModelServerStore.readConfigs(purpose).forEach { config ->
            controls.modelGroup.addView(radio(config.displayName, config.selected) {
                ModelServerStore.select(purpose, config.name)
                refreshVisibility()
            })
        }
        populateProxyModelGroup(controls.proxyGroup)
        refreshTextControls(purpose, controls)
    }

    private fun populateProxyModelGroup(group: RadioGroup) {
        group.removeAllViews()
        val selected = GrokApiSettings.selectedProxyModel()
        GrokApiSettings.IA_PROXY_MODELS.forEach { model ->
            group.addView(radio(model, model == selected) {
                GrokApiSettings.selectProxyModel(model)
                refreshVisibility()
            })
        }
    }

    private fun reasoningOptions(model: String): List<Pair<String, String>> = when (model) {
        GrokApiSettings.TEXT_NAME -> listOf(
            "low" to "Low",
            "medium" to "Medium",
            "high" to "High",
            "xhigh" to "XHigh",
        )
        GrokApiSettings.DEEPSEEK_TEXT_NAME -> listOf(
            "none" to "Nenhum",
            "low" to "Low",
            "high" to "High",
            "max" to "Max",
        )
        else -> emptyList()
    }

    private fun populateReasoningGroup(
        group: RadioGroup,
        model: String,
        selected: String,
        onSelected: (String) -> Unit,
    ) {
        group.removeAllViews()
        val options = reasoningOptions(model)
        val current = selected.takeIf { saved -> options.any { it.first == saved } }
            ?: options.firstOrNull()?.first
        options.forEach { (value, label) ->
            group.addView(radio(label, value == current) { onSelected(value) })
        }
    }

    private fun refreshTextControls(purpose: TextModelPurpose, controls: TextModelControls) {
        val config = ModelServerStore.selectedConfig(purpose)
        if (config.isProxy) {
            controls.proxyControls.visibility = View.VISIBLE
            controls.reasoningControls.visibility = View.GONE
            populateProxyModelGroup(controls.proxyGroup)
            return
        }
        controls.proxyControls.visibility = View.GONE
        val options = reasoningOptions(config.modelName)
        if (options.isEmpty()) {
            controls.reasoningControls.visibility = View.GONE
            controls.reasoningGroup.removeAllViews()
            return
        }
        val current = GrokApiSettings.textReasoning()
            .takeIf { saved -> options.any { it.first == saved } }
            ?: options.first().first
        if (current != GrokApiSettings.textReasoning()) GrokApiSettings.setTextReasoning(current)
        populateReasoningGroup(controls.reasoningGroup, config.modelName, current) { value ->
            GrokApiSettings.setTextReasoning(value)
        }
        controls.reasoningControls.visibility = View.VISIBLE
    }

    private fun populateParts() {
        partsMethodGroup.removeAllViews()
        val selectedMethod = PartsExtractionSettings.selectedMethod(this)
        listOf(
            PartsExtractionSettings.Method.UPPERCASE to "Maiúsculas",
            PartsExtractionSettings.Method.NAME_DATABASE to "Base de nomes",
            PartsExtractionSettings.Method.AI to "IA"
        ).forEach { (method, label) ->
            partsMethodGroup.addView(radio(label, method == selectedMethod) {
                PartsExtractionSettings.select(this, method)
                refreshVisibility()
            })
        }
        partsModelGroup.removeAllViews()
        val configs = ModelServerStore.readConfigs()
        val selectedModel = PartsExtractionSettings.selectedModel(this)
        val resolvedModel = selectedModel.takeIf { model -> configs.any { it.name == model } }
            ?: PartsExtractionSettings.MODEL_PROXY.also {
                PartsExtractionSettings.selectModel(this, it)
            }
        configs.forEach { config ->
            partsModelGroup.addView(radio(config.displayName, config.name == resolvedModel) {
                PartsExtractionSettings.selectModel(this, config.name)
                refreshVisibility()
            })
        }
        populateProxyModelGroup(partsProxyModelGroup)
        refreshPartsModelControls()
    }

    private fun refreshPartsModelControls() {
        val selected = PartsExtractionSettings.selectedModel(this)
        val config = ModelServerStore.readConfigs().firstOrNull { it.name == selected }
        if (config == null || PartsExtractionSettings.selectedMethod(this) != PartsExtractionSettings.Method.AI) {
            partsProxyModelLabel.visibility = View.GONE
            partsProxyModelGroup.visibility = View.GONE
            partsReasoningLabel.visibility = View.GONE
            partsReasoningGroup.visibility = View.GONE
            return
        }
        if (config.isProxy) {
            partsProxyModelLabel.visibility = View.VISIBLE
            partsProxyModelGroup.visibility = View.VISIBLE
            partsReasoningLabel.visibility = View.GONE
            partsReasoningGroup.visibility = View.GONE
            populateProxyModelGroup(partsProxyModelGroup)
            return
        }
        partsProxyModelLabel.visibility = View.GONE
        partsProxyModelGroup.visibility = View.GONE
        val options = reasoningOptions(config.modelName)
        if (options.isEmpty()) {
            partsReasoningLabel.visibility = View.GONE
            partsReasoningGroup.visibility = View.GONE
            return
        }
        val current = PartsExtractionSettings.reasoning(this)
            .takeIf { saved -> options.any { it.first == saved } }
            ?: options.first().first
        if (current != PartsExtractionSettings.reasoning(this)) {
            PartsExtractionSettings.selectReasoning(this, current)
        }
        partsReasoningLabel.visibility = View.VISIBLE
        partsReasoningGroup.visibility = View.VISIBLE
        populateReasoningGroup(partsReasoningGroup, config.modelName, current) { value ->
            PartsExtractionSettings.selectReasoning(this, value)
        }
    }

    private fun refreshVisibility() {
        refreshTextControls(TextModelPurpose.HISTORY, historyControls)
        refreshTextControls(TextModelPurpose.STATEMENT, statementControls)
        val partsVisible = PartsExtractionSettings.selectedMethod(this) == PartsExtractionSettings.Method.AI
        partsModelControls.visibility = if (partsVisible) View.VISIBLE else View.GONE
        refreshPartsModelControls()
        disablePartsSection()
    }

    private fun disablePartsSection() {
        setEnabledRecursively(partsSection, false)
        partsSection.alpha = 0.45f
    }

    private fun setEnabledRecursively(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                setEnabledRecursively(view.getChildAt(index), enabled)
            }
        }
    }

    private fun radio(label: String, checked: Boolean, onSelected: () -> Unit): RadioButton = RadioButton(this).apply {
        id = View.generateViewId(); text = label; isChecked = checked; setTextColor(Color.WHITE)
        buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Color.rgb(94, 218, 242), Color.GRAY))
        layoutParams = RadioGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(3)
            bottomMargin = dp(3)
        }
        setOnClickListener { if (!populating) onSelected() }
        styleModelButton()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
