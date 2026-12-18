package br.gov.sp.pcsp.launcher

import org.json.JSONObject

import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** Tela de limpeza/melhoria de audio (UI + orquestracao FFmpeg). */

class FfmpegCleanAudioActivity : AppCompatActivity() {

    private lateinit var cleanScroll: ScrollView
    private lateinit var selectedFileText: TextView
    private lateinit var buttonFilterMode: TextView
    private lateinit var helpFilter: TextView
    private lateinit var buttonClean: ImageButton
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var terminalBox: ScrollView
    private lateinit var terminalText: TextView
    private lateinit var outputFileName: TextView
    private lateinit var outputStats: TextView
    private lateinit var outputActions: View
    private lateinit var buttonSelectOutputFolder: ImageButton
    private lateinit var arrowInputOutput: View
    private lateinit var buttonSaveToFolder: ImageButton
    private lateinit var buttonOutputFolder: ImageButton
    private lateinit var buttonOutputShare: ImageButton
    private lateinit var buttonSelectAudio: View

    private var selectedUri: Uri? = null
    private var selectedName = ""
    private var selectedMode = CleanMode.BALANCED
    private var isProcessing = false
    @Volatile private var cleaningCancelled = false
    @Volatile private var currentSessionId: Long? = null
    private var preSelectedOutputDirUri: Uri? = null
    private var finalOutputDirUri: Uri? = null
    private var tempOutputFile: File? = null
    private var lastOutputUri: Uri? = null
    private var lastOutputName = ""
    private val terminalLines = StringBuilder()

    private val recovery by lazy { FfmpegRecoveryUi(this,"clean",::recoveryRequest,::restoreRecovery) { cleanSelectedAudio(true) } }
    private fun recoveryRequest(): JSONObject = JSONObject().put("uri",selectedUri.toString()).put("name",selectedName).put("mode",selectedMode.name)
    private fun restoreRecovery(r: JSONObject) {
        selectedUri=recovery.uri(r.getString("uri"));selectedName=r.getString("name");selectedMode=CleanMode.valueOf(r.getString("mode"))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_ffmpeg_clean_audio)

        cleanScroll = findViewById(R.id.clean_scroll)
        selectedFileText = findViewById(R.id.selected_file)
        buttonFilterMode = findViewById(R.id.button_filter_mode)
        helpFilter = findViewById(R.id.help_filter)
        buttonClean = findViewById(R.id.button_clean)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        terminalBox = findViewById(R.id.terminal_box)
        terminalText = findViewById(R.id.terminal_text)
        outputFileName = findViewById(R.id.output_file_name)
        outputStats = findViewById(R.id.output_stats)
        outputActions = findViewById(R.id.output_actions)
        buttonSelectOutputFolder = findViewById(R.id.button_select_output_folder)
        arrowInputOutput = findViewById(R.id.arrow_input_output)
        buttonSaveToFolder = findViewById(R.id.button_save_to_folder)
        buttonOutputFolder = findViewById(R.id.button_output_folder)
        buttonOutputShare = findViewById(R.id.button_output_share)

        val exitHandler = installCancelAndExitGuard(
            isTaskRunning = { isProcessing },
            cancelTask = { cancelCleaning() }
        )
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { exitHandler() }
        buttonSelectAudio = findViewById<View>(R.id.button_select_audio)
        buttonSelectAudio.setOnClickListener { openAudioPicker() }
        buttonSelectOutputFolder.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_CHOOSE_PRE_OUTPUT_DIR)
        }
        buttonFilterMode.setOnClickListener { showFilterMenu() }
        helpFilter.setOnClickListener { showFilterHelp() }
        buttonClean.setOnClickListener {
            if (isProcessing) cancelCleaning() else cleanSelectedAudio()
        }
        outputFileName.setOnClickListener { openOutputFile() }
        buttonSaveToFolder.setOnClickListener {
            val preUri = preSelectedOutputDirUri
            if (preUri != null) saveTempOutputToUri(preUri) else {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_CHOOSE_OUTPUT_DIR)
            }
        }
        buttonOutputFolder.setOnClickListener { openOutputFolder() }
        buttonOutputShare.setOnClickListener { shareOutputFile() }
        refreshModeUi()
        handleIncomingShareIntent(intent)
        window.decorView.post { recovery.offer() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    /** Limpar audio aceita somente audio, e apenas um por compartilhamento. */
    private fun handleIncomingShareIntent(intent: Intent?) {
        if (!SharedMediaIntents.isShareAction(intent)) return
        val audio = SharedMediaIntents.mediaFrom(this, intent).firstOrNull { it.isAudio }
        if (audio == null) {
            Toast.makeText(this, "A ferramenta Limpar áudio aceita apenas áudio.", Toast.LENGTH_LONG).show()
            status.text = "Compartilhe um arquivo de áudio."
            return
        }
        handlePickedAudio(audio.uri)
        status.text = "Áudio recebido pelo compartilhamento."
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        when (requestCode) {
            REQUEST_PICK_AUDIO -> handlePickedAudio(data?.data)
            REQUEST_CHOOSE_PRE_OUTPUT_DIR -> {
                val treeUri = data?.data ?: return
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                preSelectedOutputDirUri = treeUri
                buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
            }
            REQUEST_CHOOSE_OUTPUT_DIR -> data?.data?.let { saveTempOutputToUri(it) }
        }
    }

    override fun onDestroy() {
        cleaningCancelled = true
        recovery.cancel()
        currentSessionId?.let { FFmpegKit.cancel(it) }
        super.onDestroy()
    }

    private fun openAudioPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_AUDIO)
    }

    private fun handlePickedAudio(uri: Uri?) {
        uri ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {
        }
        selectedUri = uri
        selectedName = displayName(uri).ifBlank { "audio" }
        selectedFileText.text = selectedName
        selectedFileText.visibility = View.VISIBLE
        buttonFilterMode.visibility = View.VISIBLE
        helpFilter.visibility = View.VISIBLE
        buttonSelectOutputFolder.visibility = View.VISIBLE
        arrowInputOutput.visibility = View.VISIBLE
        clearOutputResult()
        setCleanEnabled(true)
        status.text = ""
        refreshCommandPreview()
    }

    private fun cleanSelectedAudio(strongConfirmed: Boolean = false) {
        val uri = selectedUri ?: return
        if (!MediaUriSupport.hasSigStorageAccess()) {
            requestSigStorageAccess()
            status.text = "Libere o acesso a todos os arquivos para salvar na pasta SIG."
            return
        }
        val audioTracks = inspectAudioSource(uri)?.trackCount ?: 0
        if (audioTracks != 1) {
            status.text = "O arquivo precisa ter exatamente uma faixa de áudio."
            return
        }
        if (selectedMode == CleanMode.STRONG && !strongConfirmed) {
            val mediaDuration = readDuration(uri)
            val estimate = if (mediaDuration > 0L) {
                " Estimativa conservadora: ${formatTime(mediaDuration * 2)} a ${formatTime(mediaDuration * 6)}."
            } else ""
            AlertDialog.Builder(this)
                .setTitle("Limpeza forte")
                .setMessage("Este modo é bem mais lento e pode alterar um pouco a voz.$estimate Deseja continuar?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Continuar") { _, _ -> cleanSelectedAudio(strongConfirmed = true) }
                .show()
            return
        }
        recovery.begin()
        cleaningCancelled = false
        clearOutputResult()
        clearTerminal()
        val jobFilterMode = selectedMode
        setProcessing(true)
        Thread {
            var inputFile: File? = null
            var outputFile: File? = null
            var keepOutput = false
            try {
                inputFile = copyUriToCache(uri, selectedName)
                val outputName = buildOutputName(selectedName)
                outputFile = recovery.file("output", ".wav") { File(cacheDir, "clean_${System.currentTimeMillis()}_$outputName") }
                val duration = readDuration(inputFile).coerceAtLeast(1L)
                val sourceProfile = inspectAudioSource(inputFile)
                    ?: error("Não foi possível identificar os parâmetros do áudio.")
                val startedAt = SystemClock.elapsedRealtime()
                val args = buildFfmpegArguments(inputFile, outputFile, jobFilterMode, sourceProfile)
                appendTerminal(FfmpegMediaPolicies.formatCommand(args.asIterable()))
                
                val tracker = FfmpegTaskTracker(status, listOf("Preparando áudio", "Limpando áudio"))
                tracker.completeCurrentTask()
                tracker.setTaskEncoder(1, sourceProfile.pcmEncoder)
                tracker.startTask(1)
                
                val session = executeFfmpegWithProgress(args, duration, tracker)
                val success = ReturnCode.isSuccess(session.returnCode) && outputFile.exists() && outputFile.length() > 0L
                if (success) keepOutput = true
                runOnUiThread {
                    setProcessing(false)
                    if (ReturnCode.isCancel(session.returnCode)) {
                        tracker.fail("Operação cancelada.")
                    } else if (success) {
                        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                        val elapsedSeconds = (elapsedMs / 1000.0).coerceAtLeast(0.001)
                        val mediaSeconds = duration / 1000.0
                        val efficiency = String.format(Locale.US, "%.2fx", mediaSeconds / elapsedSeconds)
                        tracker.success("Tempo de processamento: ${formatTime(elapsedMs)}\nMídia processada: ${formatTime(duration)}\nEficiência: $efficiency")

                        tempOutputFile = outputFile
                        lastOutputName = outputName
                        outputFileName.text = outputName
                        outputFileName.visibility = View.VISIBLE
                        outputActions.visibility = View.VISIBLE
                        buttonSaveToFolder.visibility = View.VISIBLE
                        buttonOutputFolder.visibility = View.GONE
                        buttonOutputShare.visibility = View.GONE
                        // Estatisticas fora do status (apos os botoes), para o
                        // usuario ver Salvar/Compartilhar logo apos os passos.
                        val statsText = tracker.successMessageOrEmpty()
                        if (statsText.isNotBlank()) {
                            outputStats.text = "Estatísticas:\n$statsText"
                            outputStats.visibility = View.VISIBLE
                        }
                        cleanScroll.post { cleanScroll.smoothScrollTo(0, outputActions.bottom) }
                    } else {
                        val tail = session.allLogsAsString.orEmpty().lines().takeLast(3).joinToString(" ")
                        tracker.fail("Não consegui limpar o áudio. ${tail.take(160)}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clean audio", e)
                runOnUiThread {
                    setProcessing(false)
                    status.text = "Erro: ${e.message ?: "falha inesperada"}"
                }
            } finally {
                recovery.finish(keepOutput)
                recovery.delete(inputFile)
                if (!keepOutput) recovery.delete(outputFile)
            }
        }.start()
    }

    private fun buildFfmpegArguments(
        inputFile: File,
        outputFile: File,
        mode: CleanMode = selectedMode,
        sourceProfile: AudioSourceProfile = inspectAudioSource(inputFile)
            ?: AudioSourceProfile(1, 48000, 2, "pcm_s16le")
    ): Array<String> {
        return FfmpegMediaPolicies.cleanAudioCommandArguments(
            inputPath = inputFile.absolutePath,
            outputPath = outputFile.absolutePath,
            audioMap = FfmpegMediaPolicies.audioMapSpecifier(0, 0),
            filter = mode.filter,
            pcmEncoder = sourceProfile.pcmEncoder,
            sampleRate = sourceProfile.sampleRate,
            channels = sourceProfile.channels
        )
    }

    private fun inspectAudioSource(uri: Uri): AudioSourceProfile? {
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(this, uri, null)
            audioSourceProfile(extractor)
        } catch (_: Throwable) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun inspectAudioSource(file: File): AudioSourceProfile? {
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            audioSourceProfile(extractor)
        } catch (_: Throwable) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun audioSourceProfile(extractor: android.media.MediaExtractor): AudioSourceProfile? {
        val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
        val audioFormats = formats.filter {
            it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        val format = audioFormats.singleOrNull() ?: return AudioSourceProfile(audioFormats.size, 48000, 2, "pcm_s16le")
        val sampleRate = runCatching { format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(48000)
        val channels = runCatching { format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2)
        val pcmEncoding = runCatching { format.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) }.getOrNull()
        val encoder = when (pcmEncoding) {
            3 -> "pcm_u8"
            4 -> "pcm_f32le"
            21 -> "pcm_s24le"
            22 -> "pcm_s32le"
            else -> "pcm_s16le"
        }
        return AudioSourceProfile(1, sampleRate, channels, encoder)
    }

    private fun saveTempOutputToUri(treeUri: Uri) {
        val source = tempOutputFile ?: return
        val destDir = DocumentFile.fromTreeUri(this, treeUri)
        if (destDir == null || !destDir.isDirectory) {
            status.text = "Erro: pasta de destino inválida."
            return
        }
        try {
            val targetName = FfmpegMediaPolicies.uniqueOutputName(lastOutputName) { candidate ->
                destDir.findFile(candidate) != null
            }
            val document = destDir.createFile("audio/wav", targetName)
                ?: throw IllegalStateException("não consegui criar o arquivo de destino")
            contentResolver.openOutputStream(document.uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, 1024 * 1024) }
            } ?: throw IllegalStateException("não consegui abrir o arquivo de destino")
            lastOutputUri = document.uri
            lastOutputName = document.name ?: lastOutputName
            finalOutputDirUri = treeUri
            status.text = "Arquivo salvo na pasta \"${destDir.name ?: "selecionada"}\""
            outputFileName.text = lastOutputName
            buttonSaveToFolder.visibility = View.GONE
            buttonOutputFolder.visibility = View.VISIBLE
            buttonOutputShare.visibility = View.VISIBLE
            recovery.saved()
            source.delete()
            tempOutputFile = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save clean audio", e)
            status.text = "Erro ao salvar o áudio limpo."
        }
    }

    private fun showFilterMenu() {
        PopupMenu(this, buttonFilterMode).apply {
            CleanMode.values().forEach { menu.add(it.label) }
            setOnMenuItemClickListener { item ->
                selectedMode = CleanMode.values().first { it.label == item.title.toString() }
                refreshModeUi()
                true
            }
            show()
        }
    }

    private fun showFilterHelp() {
        AlertDialog.Builder(this)
            .setMessage(
                "Equilibrado usa afftdn, bom para chiado e ruído constante.\n\n" +
                    "Forte usa afftdn com parâmetros mais agressivos: limpa mais, mas pode alterar um pouco a voz.\n\n" +
                    "Isso reduz ruído no áudio inteiro. Não separa vozes de música nem remove perfeitamente barulho por cima da fala."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun executeFfmpegWithProgress(arguments: Array<String>, durationMs: Long, tracker: FfmpegTaskTracker): FFmpegSession {
        recovery.reuse(arguments)?.let { return it }
        recovery.starting(arguments)
        FfmpegCommandPresenter.show(status, arguments.asIterable())
        Log.i(TAG, "FFmpeg: ${FfmpegMediaPolicies.formatCommand(arguments.asIterable())}")
        val latch = CountDownLatch(1)
        val sessionRef = AtomicReference<FFmpegSession>()
        val startedAt = SystemClock.elapsedRealtime()
        val session = FFmpegKit.executeWithArgumentsAsync(
            arguments,
            { session ->
                sessionRef.set(session)
                latch.countDown()
            },
            { log ->
                val message = log.message?.trim().orEmpty()
                if (message.isNotBlank()) appendTerminal(message)
            },
            { statistics ->
                val percent = ((statistics.time / durationMs.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                tracker.setProgress(percent)
            }
        )
        currentSessionId = session.sessionId
        if (cleaningCancelled) FFmpegKit.cancel(session.sessionId)
        latch.await()
        currentSessionId = null
        val completed = sessionRef.get() ?: session
        FfmpegCommandPresenter.completeLastShown(status, ReturnCode.isSuccess(completed.returnCode))
        recovery.completed(arguments, completed)
        return completed
    }

    private fun appendTerminal(line: String) {
        synchronized(terminalLines) {
            if (terminalLines.isNotEmpty()) terminalLines.append('\n')
            terminalLines.append(line)
        }
        runOnUiThread {
            terminalBox.visibility = View.VISIBLE
            terminalText.text = synchronized(terminalLines) { terminalLines.toString() }
            terminalBox.post { terminalBox.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun clearTerminal() {
        synchronized(terminalLines) { terminalLines.clear() }
        terminalText.text = ""
        terminalBox.visibility = View.GONE
    }

    private fun setProcessing(processing: Boolean) {
        isProcessing = processing
        progress.visibility = if (processing) View.VISIBLE else View.GONE
        buttonClean.setImageResource(if (processing) R.drawable.ic_ffmpeg_cancel_red else R.drawable.ic_ffmpeg_clean_audio)
        buttonClean.setBackgroundResource(if (processing) R.drawable.ffmpeg_outline_red_button_bg else R.drawable.ffmpeg_outline_green_button_bg)
        buttonClean.contentDescription = if (processing) "Cancelar" else "Limpar áudio"
        if (processing) {
            status.text = ""
        } else {
            currentSessionId = null
            setCleanEnabled(selectedUri != null)
        }
        buttonFilterMode.isEnabled = !processing
        buttonSelectOutputFolder.isEnabled = !processing
        buttonSelectAudio.isEnabled = !processing
    }

    private fun setCleanEnabled(enabled: Boolean) {
        buttonClean.isEnabled = enabled
        buttonClean.alpha = if (enabled) 1f else 0.45f
    }

    private fun cancelCleaning() {
        cleaningCancelled = true
        recovery.cancel()
        status.text = "Cancelando..."
        currentSessionId?.let { FFmpegKit.cancel(it) }
    }

    private fun clearOutputResult() {
        lastOutputUri = null
        lastOutputName = ""
        tempOutputFile?.delete()
        tempOutputFile = null
        outputFileName.visibility = View.GONE
        outputActions.visibility = View.GONE
        outputStats.visibility = View.GONE
    }

    private fun openOutputFile() {
        val uri = lastOutputUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "audio/wav")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Não encontrei app para abrir o áudio.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openOutputFolder() {
        val uri = finalOutputDirUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val downloadIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            try {
                startActivity(downloadIntent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Não consegui abrir a pasta.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareOutputFile() {
        val uri = lastOutputUri ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartilhar áudio"))
    }

    private fun copyUriToCache(uri: Uri, displayName: String): File {
        recovery.input(uri,displayName) { target ->
            contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output ->
                val buffer=ByteArray(1 shl 20)
                while(true) { if (Thread.currentThread().isInterrupted) throw InterruptedException("Operação cancelada.");val count=input.read(buffer);if(count<0)break;output.write(buffer,0,count) }
            } } ?: error("Não consegui abrir $displayName")
        }?.let { return it }

        val extension = displayName.substringAfterLast('.', "audio")
        val inputFile = File(cacheDir, "clean_input_${System.currentTimeMillis()}.$extension")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(inputFile).use { output -> input.copyTo(output, 1024 * 1024) }
        }
        return inputFile
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "audio"
    }

    private fun buildOutputName(name: String): String {
        val base = name.substringBeforeLast('.', name).ifBlank { "audio" }
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
        return "${base}_limpo.wav"
    }

    private fun readDuration(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1L
        } catch (_: Exception) {
            1L
        } finally {
            retriever.release()
        }
    }

    private fun readDuration(uri: Uri): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            retriever.release()
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val milliseconds = ms % 1000
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, milliseconds)
    }

    private fun requestSigStorageAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appSettings = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(appSettings)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun refreshModeUi() {
        buttonFilterMode.text = "Filtro: ${selectedMode.label}"
        refreshCommandPreview()
    }

    private fun refreshCommandPreview() {
        if (isProcessing || !::status.isInitialized) return
        val sourceProfile = selectedUri?.let(::inspectAudioSource)
            ?: AudioSourceProfile(1, 48000, 2, "pcm_s16le")
        val inputName = selectedName.takeIf(String::isNotBlank) ?: "input.ext"
        val arguments = buildFfmpegArguments(
            File(inputName),
            File("output.wav"),
            selectedMode,
            sourceProfile
        )
        FfmpegCommandPresenter.preview(status, arguments.asIterable())
    }

    private enum class CleanMode(
        val label: String,
        val filter: String
    ) {
        BALANCED("equilibrado", FfmpegMediaPolicies.CLEAN_FILTER_BALANCED),
        STRONG("forte", FfmpegMediaPolicies.CLEAN_FILTER_STRONG)
    }

    private data class AudioSourceProfile(
        val trackCount: Int,
        val sampleRate: Int,
        val channels: Int,
        val pcmEncoder: String
    )

    companion object {
        private const val TAG = "FfmpegCleanAudio"
        private const val REQUEST_PICK_AUDIO = 9301
        private const val REQUEST_CHOOSE_OUTPUT_DIR = 9302
        private const val REQUEST_CHOOSE_PRE_OUTPUT_DIR = 9303
    }
}
