package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Tela de chaves de API: digitacao, mascara e importacao.
 *
 * A gravacao cifrada e do ApiKeyStore; nenhuma chave aparece em log
 * ou relatorio.
 */

class ApiKeysSettingsActivity : AppCompatActivity() {
    private lateinit var googleAiStudioKey: EditText
    private lateinit var xaiKey: EditText
    private lateinit var deepseekKey: EditText
    private lateinit var deepgramKey: EditText
    private lateinit var assemblyaiKey: EditText
    private lateinit var elevenlabsKey: EditText
    private lateinit var metamuseKey: EditText
    private lateinit var alibabaKey: EditText
    private lateinit var imeiCheckKey: EditText
    private lateinit var buttonToggleKeys: Button
    private var keysRevealed = false
    private var importPickerOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_api_keys_settings)
        googleAiStudioKey = findViewById(R.id.edit_google_ai_studio_key)
        xaiKey = findViewById(R.id.edit_xai_key)
        deepseekKey = findViewById(R.id.edit_deepseek_key)
        deepgramKey = findViewById(R.id.edit_deepgram_key)
        assemblyaiKey = findViewById(R.id.edit_assemblyai_key)
        elevenlabsKey = findViewById(R.id.edit_elevenlabs_key)
        metamuseKey = findViewById(R.id.edit_metamuse_key)
        alibabaKey = findViewById(R.id.edit_alibaba_key)
        imeiCheckKey = findViewById(R.id.edit_imei_check_key)
        buttonToggleKeys = findViewById(R.id.button_toggle_keys)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.button_import_api_keys).apply { styleModelButton() }
            .setOnClickListener { openImportPicker() }
        findViewById<Button>(R.id.button_save_api_keys).apply { styleModelButton() }
            .setOnClickListener { saveKeys() }
        buttonToggleKeys.apply { styleModelButton() }
            .setOnClickListener { toggleKeysVisibility() }
    }

    @Deprecated("Deprecated Android callback kept for this legacy XML activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT_API_KEYS) return
        importPickerOpen = false
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        try {
            if (data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: SecurityException) {
            // Um provedor pode conceder somente uma permissão de leitura temporária.
        }
        importKeysFromUri(uri)
    }

    override fun onResume() {
        super.onResume()
        if (importPickerOpen) return
        googleAiStudioKey.setText(GrokApiSettings.googleAiStudioApiKey())
        xaiKey.setText(GrokApiSettings.xaiApiKey())
        deepseekKey.setText(GrokApiSettings.deepseekApiKey())
        deepgramKey.setText(GrokApiSettings.deepgramApiKey())
        assemblyaiKey.setText(GrokApiSettings.assemblyaiApiKey())
        elevenlabsKey.setText(GrokApiSettings.elevenlabsApiKey())
        metamuseKey.setText(GrokApiSettings.metamuseApiKey())
        alibabaKey.setText(GrokApiSettings.alibabaApiKey())
        imeiCheckKey.setText(ImeiApiSettings.apiKey())
        applyKeysMask()
    }

    private fun saveKeys() {
        GrokApiSettings.setGoogleAiStudioApiKey(googleAiStudioKey.text.toString())
        GrokApiSettings.setXaiApiKey(xaiKey.text.toString())
        GrokApiSettings.setDeepseekApiKey(deepseekKey.text.toString())
        GrokApiSettings.setDeepgramApiKey(deepgramKey.text.toString())
        GrokApiSettings.setAssemblyaiApiKey(assemblyaiKey.text.toString())
        GrokApiSettings.setElevenlabsApiKey(elevenlabsKey.text.toString())
        GrokApiSettings.setMetamuseApiKey(metamuseKey.text.toString())
        GrokApiSettings.setAlibabaApiKey(alibabaKey.text.toString())
        ImeiApiSettings.setApiKey(imeiCheckKey.text.toString())
        // Só avisa quando há chave preenchida mas inválida; em branco
        // (não informada) ou válida, o salvamento é silencioso.
        val invalid = buildList {
            if (isFilledButInvalid(GrokApiSettings.googleAiStudioApiKey(), GeminiSttProtocol::plausibleKey)) add("Google AI Studio")
            if (isFilledButInvalid(GrokApiSettings.xaiApiKey(), GrokApiSettings::isPlausibleXaiKey)) add("xAI")
            if (isFilledButInvalid(GrokApiSettings.deepseekApiKey(), GrokApiSettings::isPlausibleDeepseekKey)) add("Deepseek")
            if (isFilledButInvalid(GrokApiSettings.deepgramApiKey(), GrokApiSettings::isPlausibleDeepgramKey)) add("Deepgram")
            if (isFilledButInvalid(GrokApiSettings.assemblyaiApiKey(), GrokApiSettings::isPlausibleAssemblyaiKey)) add("AssemblyAI")
            if (isFilledButInvalid(GrokApiSettings.elevenlabsApiKey(), GrokApiSettings::isPlausibleElevenlabsKey)) add("ElevenLabs")
            if (isFilledButInvalid(GrokApiSettings.metamuseApiKey(), GrokApiSettings::isPlausibleMetamuseKey)) add("Muse Voice")
        }
        if (invalid.isNotEmpty()) {
            Toast.makeText(
                this,
                "Chave inválida: ${invalid.joinToString(", ")}.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun isFilledButInvalid(value: String, validator: (String) -> Boolean): Boolean =
        value.isNotBlank() && !validator(value)

    private fun toggleKeysVisibility() {
        keysRevealed = !keysRevealed
        applyKeysMask()
    }

    private fun applyKeysMask() {
        val method: android.text.method.TransformationMethod? =
            if (keysRevealed) null else PasswordTransformationMethod.getInstance()
        listOf(googleAiStudioKey, xaiKey, deepseekKey, deepgramKey, assemblyaiKey, elevenlabsKey, metamuseKey, alibabaKey, imeiCheckKey).forEach {
            it.transformationMethod = method
        }
        buttonToggleKeys.text = if (keysRevealed) "Ocultar" else "Revelar"
    }

    private fun openImportPicker() {
        importPickerOpen = true
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "text/*", "application/octet-stream"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_IMPORT_API_KEYS)
    }

    private fun importKeysFromUri(uri: android.net.Uri) {
        Thread {
            try {
                val content = contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: throw IllegalStateException("não consegui ler o arquivo selecionado")
                val result = ApiKeysImportParser.parse(content)
                runOnUiThread { applyImportedKeys(result) }
            } catch (e: Throwable) {
                Log.e(TAG, "Could not import API keys file", e)
                runOnUiThread {
                    Toast.makeText(this, "Não consegui importar o arquivo de API KEYS.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun applyImportedKeys(result: ApiKeysImportParser.Result) {
        result.keys[ApiKeysImportParser.Service.GOOGLE_AI_STUDIO]?.let { value -> googleAiStudioKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.XAI]?.let { value -> xaiKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.DEEPSEEK]?.let { value -> deepseekKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.DEEPGRAM]?.let { value -> deepgramKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.ASSEMBLYAI]?.let { value -> assemblyaiKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.ELEVENLABS]?.let { value -> elevenlabsKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.METAMUSE]?.let { value -> metamuseKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.ALIBABA]?.let { value -> alibabaKey.setText(value) }
        result.keys[ApiKeysImportParser.Service.IMEI_CHECK]?.let { value -> imeiCheckKey.setText(value) }

        if (result.keys.isEmpty()) {
            Toast.makeText(this, "Nenhum serviço reconhecido no arquivo.", Toast.LENGTH_LONG).show()
            return
        }

        val ignored = result.ignoredLineNumbers.size
        val suffix = if (ignored == 0) "" else " $ignored linha(s) ignorada(s)."
        Toast.makeText(
            this,
            "${result.keys.size} chave(s) importada(s). Confira e toque em Salvar chaves.$suffix",
            Toast.LENGTH_LONG
        ).show()
    }

    companion object {
        private const val REQUEST_IMPORT_API_KEYS = 7401
        private const val TAG = "ApiKeysSettings"
    }
}
