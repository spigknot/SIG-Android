package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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
    private lateinit var hardwareSelector: Spinner
    private lateinit var threadsInput: EditText
    private lateinit var threadsWarning: TextView
    private lateinit var hardwareRow: View
    private lateinit var offlineControls: View
    private lateinit var restUnavailable: TextView
    private lateinit var streamUnavailable: TextView
    private lateinit var hardwareEffective: TextView
    private var sttInstalled: Set<String> = emptySet()
    private var sttInventoryReady = false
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
        hardwareSelector = findViewById(R.id.stt_qualcomm_hardware)
        threadsInput = findViewById(R.id.stt_threads_input)
        threadsWarning = findViewById(R.id.stt_threads_warning)
        hardwareRow = findViewById(R.id.stt_qualcomm_hardware_row)
        offlineControls = findViewById(R.id.stt_offline_controls)
        restUnavailable = findViewById(R.id.stt_rest_unavailable)
        streamUnavailable = findViewById(R.id.stt_stream_unavailable)
        hardwareEffective = findViewById(R.id.stt_hardware_effective)
        hardwareSelector.adapter = spinnerAdapter(listOf("CPU", "NPU"))
        restSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (populating) return
                val descriptor = currentWhite.getOrNull(position) ?: return
                if (descriptor.id == LocalAsrCatalog.QUALCOMM_ID &&
                    !qualcommVariantQuickInstalled(LocalAsrSettings.qualcommBackend())
                ) {
                    offerLocalModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
                    populateSttSelectors()
                    return
                }
                LocalAsrSettings.setRestId(descriptor.id)
                updateOfflineControls(descriptor.id)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        streamSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (populating) return
                val descriptor = currentRed.getOrNull(position) ?: return
                LocalAsrSettings.setStreamId(descriptor.id)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        hardwareSelector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (populating) return
                val backend = if (position == 1) "npu" else "cpu"
                if (backend == "npu") {
                    val eligibility = npuEligibilityNow()
                    if (!eligibility.eligible) {
                        Toast.makeText(
                            this@ModelSettingsActivity,
                            eligibility.reason,
                            Toast.LENGTH_LONG
                        ).show()
                        hardwareSelector.setSelection(
                            if (LocalAsrSettings.qualcommBackend() == "npu") 1 else 0
                        )
                        return
                    }
                    if (!qualcommVariantQuickInstalled("npu")) {
                        offerLocalModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
                        hardwareSelector.setSelection(
                            if (LocalAsrSettings.qualcommBackend() == "npu") 1 else 0
                        )
                        return
                    }
                }
                LocalAsrSettings.setQualcommBackend(backend)
                updateOfflineControls(LocalAsrCatalog.QUALCOMM_ID)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        findViewById<Button>(R.id.stt_add_offline).setOnClickListener {
            offerLocalModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
        }
        findViewById<Button>(R.id.stt_add_stream).setOnClickListener {
            offerLocalModels(LocalAsrModelsActivity.CATEGORY_STREAMING)
        }
        findViewById<Button>(R.id.stt_threads_default).setOnClickListener {
            val modelId = LocalAsrSettings.readStateRaw().restId
            val default = when (modelId) {
                LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.DEFAULT_TAGARELA_THREADS
                else -> LocalAsrSettings.DEFAULT_QUALCOMM_THREADS
            }
            persistThreads(modelId, default)
            threadsInput.setText(default.toString())
            updateThreadsWarning(default)
        }
        threadsInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val modelId = LocalAsrSettings.readStateRaw().restId
                val parsed = LocalAsrSettings.parseThreads(threadsInput.text?.toString().orEmpty())
                if (parsed == null) {
                    threadsInput.error = "Use um inteiro de 1 a 64"
                    threadsInput.setText(storedThreads(modelId).toString())
                } else {
                    persistThreads(modelId, parsed)
                }
            }
        }
        threadsInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val parsed = LocalAsrSettings.parseThreads(s?.toString().orEmpty())
                updateThreadsWarning(parsed)
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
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
        findViewById<Button>(R.id.button_api_keys).setOnClickListener {
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }
        findViewById<Button>(R.id.button_prompts).setOnClickListener {
            startActivity(Intent(this, PromptsSettingsActivity::class.java))
        }
        findViewById<Button>(R.id.button_advanced).setOnClickListener {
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

    private var currentWhite: List<LocalAsrCatalog.Descriptor> = emptyList()
    private var currentRed: List<LocalAsrCatalog.Descriptor> = emptyList()

    private fun populateTranscription() {
        refreshSttSelectorsAsync()
    }

    /** Recalcula instalados fora da UI e repopula os seletores com guarda de geracao. */
    private fun refreshSttSelectorsAsync() {
        val generation = ++sttGeneration
        sttExecutor.execute {
            val installed = runCatching {
                val runtime = LocalAsrHost.runtime(this)
                LocalAsrEngines.installedModelIds(
                    runtime, LocalAsrHost.installer(this), LocalAsrHost.manifest(this)
                )
            }.getOrDefault(emptySet())
            runOnUiThread {
                if (generation == sttGeneration && !isFinishing && !isDestroyed) {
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
        descriptor.id == LocalAsrCatalog.QUALCOMM_ID -> {
            val backend = LocalAsrSettings.qualcommBackend()
            "${descriptor.title} · ${if (backend == "npu") "NPU" else "CPU"}"
        }
        else -> descriptor.title
    }

    private fun spinnerAdapter(labels: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getDropDownView(
                position: Int, convertView: View?, parent: ViewGroup
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                (view as? TextView)?.setTextColor(Color.WHITE)
                return view
            }
        }.also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun populateSttSelectors() {
        val wasPopulating = populating
        populating = true
        try {
            val validNames = TranscriptionModelStore.remoteNames() +
                LocalAsrCatalog.OFFLINE_IDS + LocalAsrCatalog.ONLINE_IDS
            LocalAsrSettings.ensureMigrated(validNames)
            val state = LocalAsrSettings.readStateRaw()
            val remote = TranscriptionModelStore.remoteDescriptors()
            currentWhite = SttRoutePolicy.eligibleForWhite(remote, sttInstalled)
            currentRed = SttRoutePolicy.eligibleForRed(remote, sttInstalled)
            val whiteLabels = if (!sttInventoryReady) {
                listOf("Carregando modelos locais…")
            } else {
                currentWhite.map { descriptorLabel(it) }
            }
            val redLabels = if (!sttInventoryReady) {
                listOf("Carregando modelos locais…")
            } else {
                currentRed.map { descriptorLabel(it) }
            }
            restSelector.adapter = spinnerAdapter(whiteLabels)
            streamSelector.adapter = spinnerAdapter(redLabels)
            val whiteIndex = currentWhite.indexOfFirst { it.id == state.restId }
            val redIndex = currentRed.indexOfFirst { it.id == state.streamId }
            restUnavailable.visibility = if (sttInventoryReady && whiteIndex < 0) View.VISIBLE else View.GONE
            streamUnavailable.visibility = if (sttInventoryReady && redIndex < 0) View.VISIBLE else View.GONE
            if (whiteIndex >= 0) restSelector.setSelection(whiteIndex)
            if (redIndex >= 0) streamSelector.setSelection(redIndex)
            val backendIndex = if (LocalAsrSettings.qualcommBackend() == "npu") 1 else 0
            hardwareSelector.setSelection(backendIndex)
            updateOfflineControls(state.restId)
        } finally {
            populating = wasPopulating
        }
    }

    private fun updateOfflineControls(modelId: String) {
        val isOfflineLocal = modelId == LocalAsrCatalog.QUALCOMM_ID ||
            modelId == LocalAsrCatalog.TAGARELA_ID
        offlineControls.visibility = if (isOfflineLocal) View.VISIBLE else View.GONE
        hardwareRow.visibility = if (modelId == LocalAsrCatalog.QUALCOMM_ID) View.VISIBLE else View.GONE
        if (!isOfflineLocal) return
        val stored = storedThreads(modelId)
        if (!threadsInput.hasFocus()) {
            threadsInput.setText(stored.toString())
        }
        updateThreadsWarning(LocalAsrSettings.parseThreads(threadsInput.text?.toString().orEmpty()))
        val backend = LocalAsrSettings.qualcommBackend()
        hardwareEffective.text = when (modelId) {
            LocalAsrCatalog.QUALCOMM_ID ->
                if (backend == "npu") {
                    "Hardware efetivo: NPU (encoder) + CPU com $stored threads"
                } else {
                    "Hardware efetivo: CPU com $stored threads"
                }
            else -> "Hardware efetivo: CPU INT8 com $stored threads"
        }
        findViewById<TextView>(R.id.stt_threads_label).text =
            if (modelId == LocalAsrCatalog.QUALCOMM_ID && backend == "npu") "Threads da CPU:" else "Threads:"
    }

    private fun storedThreads(modelId: String): Int = when (modelId) {
        LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.tagarelaThreads()
        else -> LocalAsrSettings.qualcommThreads()
    }

    private fun persistThreads(modelId: String, value: Int): Boolean = when (modelId) {
        LocalAsrCatalog.TAGARELA_ID -> LocalAsrSettings.setTagarelaThreads(value)
        LocalAsrCatalog.QUALCOMM_ID -> LocalAsrSettings.setQualcommThreads(value)
        else -> false
    }

    private fun updateThreadsWarning(value: Int?) {
        val cores = LocalAsrSettings.cores()
        if (value != null && LocalAsrSettings.needsThreadWarning(value, cores)) {
            threadsWarning.text = LocalAsrSettings.threadWarningText(cores)
            threadsWarning.visibility = View.VISIBLE
        } else {
            threadsWarning.visibility = View.GONE
        }
    }

    /** Marcador rapido de bloco (sem hash de GB na UI) para a variante escolhida. */
    private fun qualcommVariantQuickInstalled(backend: String): Boolean {
        val runtime = LocalAsrHost.runtime(this)
        val blockId = if (backend == "npu") "qualcomm-npu" else "qualcomm-cpu"
        val dir = runtime.installedBlockDir(blockId)
        val encoderName = if (backend == "npu") "encoder_ctx.onnx" else "encoder.onnx"
        return File(dir, ".asr-valid").isFile && File(dir, encoderName).isFile
    }

    private fun npuEligibilityNow(): LocalAsrHardwarePolicy.Eligibility {
        val manifest = LocalAsrHost.manifest(this)
        val npuInstalled = LocalAsrHost.installer(this).packageInstalled("qualcomm-npu", manifest)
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
        id = View.generateViewId(); text = label; textSize = 13f; isChecked = checked; setTextColor(Color.WHITE)
        buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Color.rgb(94, 218, 242), Color.GRAY))
        setPadding(dp(4), dp(5), dp(8), dp(5))
        layoutParams = RadioGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { if (!populating) onSelected() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
