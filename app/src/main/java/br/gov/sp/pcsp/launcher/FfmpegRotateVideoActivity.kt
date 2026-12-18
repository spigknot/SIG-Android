package br.gov.sp.pcsp.launcher

import org.json.JSONObject

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Matrix
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.DownloadManager
import androidx.appcompat.app.AlertDialog
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Tela de rotacao de video (UI + orquestracao FFmpeg). */

class FfmpegRotateVideoActivity : AppCompatActivity() {

    private lateinit var rotateScroll: ScrollView
    private lateinit var previewFrame: View
    private lateinit var videoPreview: TextureView
    private lateinit var controls: View
    private lateinit var timeline: FfmpegRangeSlider
    private lateinit var currentTime: TextView
    private lateinit var inputFrom: EditText
    private lateinit var inputTo: EditText
    private lateinit var buttonFromPrev: ImageButton
    private lateinit var buttonFromNext: ImageButton
    private lateinit var buttonToPrev: ImageButton
    private lateinit var buttonToNext: ImageButton
    private lateinit var rotationOptions: RadioGroup
    private lateinit var metadataRotation: CheckBox
    private lateinit var flipHorizontal: CheckBox
    private lateinit var flipVertical: CheckBox
    private lateinit var parallelKeyframes: CheckBox
    private lateinit var inputParallelSegments: EditText
    private lateinit var parallelSegmentsContainer: View
    private lateinit var buttonPlayPause: ImageButton
    private lateinit var buttonSpeedDown: ImageButton
    private lateinit var buttonSpeedUp: ImageButton
    private lateinit var playbackSpeedLabel: TextView
    private lateinit var buttonVideoEncoder: TextView
    private lateinit var buttonVideoQuality: TextView
    private lateinit var buttonRotate: ImageButton
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var outputFileName: TextView
    private lateinit var outputStats: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val previewSource = FfmpegPreviewSource(handler)
    private var selectedUri: Uri? = null
    private var selectedName = ""
    private var durationMs = 0L
    private var syncingTimeFields = false
    private var previewPlayer: MediaPlayer? = null
    private var previewSurface: Surface? = null
    private var lastOutputUri: Uri? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var isProcessing = false
    @Volatile private var parallelProcessing = false
    private var playbackSpeed = 1f
    private val transformOrder = mutableListOf<TransformOp>()
    @Volatile private var currentSessionId: Long? = null
    private val speedSteps = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f)

    private lateinit var buttonOutputFolder: ImageButton
    private lateinit var buttonOutputShare: ImageButton
    private lateinit var buttonSelectOutputFolder: ImageButton
    private lateinit var arrowInputOutput: View
    private lateinit var buttonSaveToFolder: ImageButton
    private lateinit var outputActions: View
    private var preSelectedOutputDirUri: Uri? = null
    private var finalOutputDirUri: Uri? = null
    private val tempOutputFiles = mutableListOf<File>()
    @Volatile private var isSaving = false
    private var lastOutputName = ""

    private var selectedCodec: FfmpegVideoEncoder? = null
    private var encoderCatalog: List<FfmpegVideoEncoders.Option> = emptyList()
    private var encoderPath: String = FfmpegVideoEncoders.PATH_HARDWARE
    private var encoderAdvanced: String = FfmpegVideoEncoders.ADVANCED_AUTO
    private var sourceCodecFamily: String? = null
    private lateinit var previewOverlay: FfmpegPreviewOverlayView
    /** Seleção de área (frações do quadro exibido); `null` = sem recorte. */
    private var previewSelection: FfmpegPreviewSelection.Selection? = null
    /** Filtros com que a seleção foi desenhada (para reexpressá-la no giro). */
    private var selectionFilters: String = ""
    private var selectedVideoQuality = FfmpegVideoQuality.default
    private var savedFlipHorizontal = false
    private var savedFlipVertical = false
    private var savedTrimStartMs: Long? = null
    private var savedTrimEndMs: Long? = null
    private var metadataModeWasActive = false
    private var previewVideoBitrate = FALLBACK_VIDEO_BITRATE
    private var previewMetadataRotation = 0
    private var previewGopSize = 60
    private var previewKeyframesMs: List<Long> = emptyList()
    @Volatile private var previewAnalysisGeneration = 0
    private var previewAnalysisThread: Thread? = null
    private var playWhenSeekCompletes = false
    private val previewSeeker = FfmpegPreviewSeeker(handler) {
        if (playWhenSeekCompletes) {
            playWhenSeekCompletes = false
            startPreviewPlayback()
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val player = previewPlayer
            if (videoPreview.visibility == View.VISIBLE && previewSeeker.isReady &&
                !previewSeeker.isSeeking && player?.isPlaying == true) {
                val position = player.currentPosition.toLong().coerceIn(0L, durationMs)
                val startMs = timeline.getStartMs()
                val endMs = timeline.getEndMs()
                if (position < startMs) {
                    seekPreview(startMs)
                } else if (position >= endMs) {
                    player.pause()
                    seekPreview(endMs)
                    timeline.setCurrent(endMs)
                    currentTime.text = formatTime(endMs)
                    setPlaybackButtonPlaying(false)
                } else {
                    timeline.setCurrent(position)
                    currentTime.text = formatTime(position)
                }
            }
            handler.postDelayed(this, 80L)
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            previewSurface = Surface(surfaceTexture)
            selectedUri?.let { preparePreview(it) }
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            applyPreviewTransform()
        }

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            previewSource.detachSurface(previewPlayer)
            previewSurface?.release()
            previewSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
    }

    private val recovery by lazy { FfmpegRecoveryUi(this,"rotate",::recoveryRequest,::restoreRecovery) { rotateSelectedVideo(true) } }
    private fun recoveryRequest(): JSONObject = JSONObject().put("uri",selectedUri.toString()).put("name",selectedName).put("duration",durationMs).put("width",videoWidth).put("height",videoHeight)
        .put("quality",selectedVideoQuality.name).put("path",encoderPath).put("advanced",encoderAdvanced).put("selectionFilters",selectionFilters)
        .put("selection",FfmpegRecoveryUi.selection(previewSelection)).put("order",org.json.JSONArray(transformOrder.map { it.name }))
        .put("encoder",FfmpegRecoveryUi.encoder(selectedCodec))
    private fun restoreRecovery(r: JSONObject) {
        selectedUri=recovery.uri(r.getString("uri"));selectedName=r.getString("name");durationMs=r.getLong("duration");videoWidth=r.getInt("width");videoHeight=r.getInt("height")
        selectedVideoQuality=FfmpegVideoQuality.valueOf(r.getString("quality"));encoderPath=r.getString("path");encoderAdvanced=r.getString("advanced");selectionFilters=r.getString("selectionFilters")
        previewSelection=FfmpegRecoveryUi.selection(r.optJSONObject("selection"));transformOrder.clear()
        val order=r.getJSONArray("order");for(i in 0 until order.length())transformOrder+=TransformOp.valueOf(order.getString(i))
        sourceCodecFamily=selectedUri?.let { detectSourceCodecFamily(it) };timeline.setRange(durationMs,0L,durationMs)
        selectedCodec=FfmpegRecoveryUi.encoder(r.optJSONObject("encoder"))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_ffmpeg_rotate_video)

        rotateScroll = findViewById(R.id.rotate_scroll)
        previewFrame = findViewById(R.id.preview_frame)
        videoPreview = findViewById(R.id.video_preview)
        previewOverlay = findViewById(R.id.preview_overlay)
        previewOverlay.onViewportChanged = { applyPreviewTransform() }
        previewOverlay.onSelectionChanged = { selection ->
            previewSelection = selection
            onSelectionChangedForRotate()
        }
        previewOverlay.onSelectionMenuRequested = { showSelectionMenu() }
        previewOverlay.onSelectionCommitted = { selection ->
            val crop = selection?.let {
                FfmpegPreviewSelection.cropPixels(it, displayWidth(), displayHeight())
            }
            if (crop != null) {
                Toast.makeText(this, "Seleção: ${crop[2]} x ${crop[3]} pixels", Toast.LENGTH_SHORT).show()
            }
        }
        controls = findViewById(R.id.rotate_controls)
        timeline = findViewById(R.id.timeline)
        currentTime = findViewById(R.id.current_time)
        inputFrom = findViewById(R.id.input_from)
        inputTo = findViewById(R.id.input_to)
        buttonFromPrev = findViewById(R.id.button_from_prev)
        buttonFromNext = findViewById(R.id.button_from_next)
        buttonToPrev = findViewById(R.id.button_to_prev)
        buttonToNext = findViewById(R.id.button_to_next)
        rotationOptions = findViewById(R.id.rotation_options)
        metadataRotation = findViewById(R.id.check_metadata_rotation)
        flipHorizontal = findViewById(R.id.check_flip_horizontal)
        flipVertical = findViewById(R.id.check_flip_vertical)
        parallelKeyframes = findViewById(R.id.check_parallel_keyframes)
        inputParallelSegments = findViewById(R.id.input_parallel_segments)
        parallelSegmentsContainer = findViewById(R.id.parallel_segments_container)
        buttonPlayPause = findViewById(R.id.button_play_pause)
        buttonSpeedDown = findViewById(R.id.button_speed_down)
        buttonSpeedUp = findViewById(R.id.button_speed_up)
        playbackSpeedLabel = findViewById(R.id.playback_speed_label)
        buttonVideoEncoder = findViewById(R.id.button_video_encoder)
        buttonVideoQuality = findViewById(R.id.button_video_quality)
        buttonRotate = findViewById(R.id.button_rotate)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        outputFileName = findViewById(R.id.output_file_name)
        outputStats = findViewById(R.id.output_stats)
        buttonOutputFolder = findViewById(R.id.button_output_folder)
        buttonOutputShare = findViewById(R.id.button_output_share)
        buttonSelectOutputFolder = findViewById(R.id.button_select_output_folder)
        arrowInputOutput = findViewById(R.id.arrow_input_output)
        buttonSaveToFolder = findViewById(R.id.button_save_to_folder)
        outputActions = findViewById(R.id.output_actions)
        buttonSelectOutputFolder.visibility = View.GONE
        arrowInputOutput.visibility = View.GONE

        videoPreview.surfaceTextureListener = surfaceListener
        val exitHandler = installCancelAndExitGuard(
            isTaskRunning = { isProcessing || parallelProcessing || isSaving },
            cancelTask = { if (isProcessing || parallelProcessing) cancelRotation() }
        )
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { exitHandler() }
        findViewById<View>(R.id.button_select_video).setOnClickListener { openVideoPicker() }
        buttonVideoEncoder.setOnClickListener { showVideoEncoderMenu() }
        findViewById<TextView>(R.id.help_video_encoder).setOnClickListener {
            FfmpegVideoEncoderRegistry.showHelp(this)
        }
        buttonVideoQuality.setOnClickListener { showVideoQualityMenu() }
        findViewById<TextView>(R.id.help_video_quality).setOnClickListener { selectedVideoQuality.showHelp(this) }
        buttonPlayPause.setOnClickListener { togglePlayback() }
        buttonSpeedDown.setOnClickListener { changePlaybackSpeed(-1) }
        buttonSpeedUp.setOnClickListener { changePlaybackSpeed(1) }
        buttonRotate.setOnClickListener {
            if (isProcessing) cancelRotation() else rotateSelectedVideo()
        }
        outputFileName.setOnClickListener { openOutputFile() }
        buttonOutputFolder.setOnClickListener { openOutputFolder() }
        buttonOutputShare.setOnClickListener { shareOutputFile() }
        buttonSelectOutputFolder.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            startActivityForResult(intent, REQUEST_CHOOSE_PRE_OUTPUT_DIR)
        }
        buttonSaveToFolder.setOnClickListener {
            if (isSaving) return@setOnClickListener
            val preUri = preSelectedOutputDirUri
            if (preUri != null) {
                saveTempOutputsToUri(preUri)
            } else {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivityForResult(intent, REQUEST_CHOOSE_OUTPUT_DIR)
            }
        }
        
        detectAvailableCodecs()

        
        findViewById<TextView>(R.id.help_metadata_rotation).setOnClickListener {
            showHelp("Giro quase instantâneo, sem reencodar o vídeo. Nem todo player respeita.")
        }
        findViewById<TextView>(R.id.help_parallel_keyframes).setOnClickListener {
            showHelp("Modo experimental: o app corta o vídeo em trechos próximos de 1 minuto usando keyframes, gira os trechos em paralelo e junta tudo no final. Pode acelerar vídeos grandes em alguns aparelhos, mas também pode não ajudar quando o encoder já estiver no limite.")
        }
        findViewById<TextView>(R.id.help_parallel_segments).setOnClickListener {
            showParallelSegmentsHelp()
        }

        timeline.setRangeMarkersVisible(true)
        timeline.onRangeChanged = { startMs, endMs, fromUser, thumb ->
            updateTimeFields(startMs, endMs)
            if (fromUser) {
                val target = if (thumb == FfmpegRangeSlider.Thumb.END) endMs else startMs
                currentTime.text = formatTime(target)
                seekPreview(target)
            }
            refreshCommandPreview()
        }
        timeline.onPositionChanged = { positionMs, fromUser ->
            currentTime.text = formatTime(positionMs)
            if (fromUser) seekPreview(positionMs)
        }
        inputFrom.addTextChangedListener(timeFieldWatcher { timeline.setStart(it) })
        inputTo.addTextChangedListener(timeFieldWatcher { timeline.setEnd(it) })
        buttonFromPrev.setOnClickListener { adjustTimelineBound(true, -1) }
        buttonFromNext.setOnClickListener { adjustTimelineBound(true, 1) }
        buttonToPrev.setOnClickListener { adjustTimelineBound(false, -1) }
        buttonToNext.setOnClickListener { adjustTimelineBound(false, 1) }
        rotationOptions.setOnCheckedChangeListener { _, _ ->
            recordRotationSelection()
            applyPreviewTransform()
            refreshCommandPreview()
        }
        metadataRotation.isChecked = getSharedPreferences(ROTATE_PREFS, MODE_PRIVATE)
            .getBoolean(PREF_METADATA_ROTATION, false)
        metadataRotation.setOnCheckedChangeListener { _, checked ->
            if (checked && durationMs > 0L && (timeline.getStartMs() > 0L || timeline.getEndMs() < durationMs)) {
                Toast.makeText(
                    this,
                    "O intervalo de corte será preservado, mas não será aplicado no modo por metadados.",
                    Toast.LENGTH_LONG
                ).show()
            }
            getSharedPreferences(ROTATE_PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_METADATA_ROTATION, checked)
                .apply()
            updateMetadataModeState()
            applyPreviewTransform()
        }
        flipHorizontal.setOnCheckedChangeListener { _, checked ->
            recordToggleSelection(TransformOp.HFLIP, checked)
            applyPreviewTransform()
            refreshCommandPreview()
        }
        flipVertical.setOnCheckedChangeListener { _, checked ->
            recordToggleSelection(TransformOp.VFLIP, checked)
            applyPreviewTransform()
            refreshCommandPreview()
        }
        parallelKeyframes.setOnCheckedChangeListener { _, _ -> updateMetadataModeState() }
        inputParallelSegments.doAfterTextChanged { refreshCommandPreview() }
        updateMetadataModeState()
        refreshCommandPreview()
        handleIncomingShareIntent(intent)
        window.decorView.post { recovery.offer() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    /** Girar aceita somente video, e apenas um por compartilhamento. */
    private fun handleIncomingShareIntent(intent: Intent?) {
        if (!SharedMediaIntents.isShareAction(intent)) return
        val media = SharedMediaIntents.mediaFrom(this, intent)
        val video = media.firstOrNull { it.isVideo }
        if (video == null) {
            Toast.makeText(this, "A ferramenta Girar aceita apenas vídeo.", Toast.LENGTH_LONG).show()
            status.text = "Compartilhe um vídeo para girar."
            return
        }
        loadSelectedVideo(video.uri)
        status.text = "Vídeo recebido pelo compartilhamento."
    }

    override fun onResume() {
        super.onResume()
        handler.post(progressTicker)
    }

    override fun onPause() {
        handler.removeCallbacks(progressTicker)
        playWhenSeekCompletes = false
        previewSeeker.cancelPending()
        if (previewSeeker.isReady && previewPlayer?.isPlaying == true) {
            previewPlayer?.pause()
            setPlaybackButtonPlaying(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        previewAnalysisGeneration++
        previewAnalysisThread?.interrupt()
        handler.removeCallbacks(commandPreviewRefresh)
        releasePreviewPlayer()
        previewSurface?.release()
        previewSurface = null
        previewSource.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated Android callback kept for this legacy XML activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return

        when (requestCode) {
            REQUEST_PICK_VIDEO -> {
                val uri = data?.data ?: return
                try {
                    if (data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } catch (_: SecurityException) {
                }
                loadSelectedVideo(uri)
            }
            REQUEST_CHOOSE_PRE_OUTPUT_DIR -> {
                val treeUri = data?.data ?: return
                try {
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(treeUri, takeFlags)
                } catch (_: SecurityException) {}
                preSelectedOutputDirUri = treeUri
                val doc = DocumentFile.fromTreeUri(this, treeUri)
                Toast.makeText(this, "Pasta de saída: ${doc?.name ?: "Selecionada"}", Toast.LENGTH_SHORT).show()
                buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
            }
            REQUEST_CHOOSE_OUTPUT_DIR -> {
                val treeUri = data?.data ?: return
                try {
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(treeUri, takeFlags)
                } catch (_: SecurityException) {}
                saveTempOutputsToUri(treeUri)
            }
        }
    }

    private fun openVideoPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_VIDEO)
    }

    private fun loadSelectedVideo(uri: Uri) {
        selectedUri = uri
        selectedName = MediaUriSupport.queryDisplayName(contentResolver, uri) ?: "video.mp4"
        status.text = ""
        clearOutputResult()
        controls.visibility = View.VISIBLE
        videoPreview.visibility = View.VISIBLE
        previewOverlay.visibility = View.VISIBLE
        previewOverlay.reset()
        previewSelection = null
        setRotateEnabled(true)
        setPlaybackButtonPlaying(false)
        timeline.isEnabled = false
        timeline.setRange(1L, 0L, 1L)
        timeline.setCurrent(0L)
        updateTimeFields(0L, 1L)
        currentTime.text = formatTime(0L)

        buttonSelectOutputFolder.visibility = View.VISIBLE
        arrowInputOutput.visibility = View.VISIBLE
        playbackSpeed = 1f
        updateSpeedButton()
        if (preSelectedOutputDirUri != null) {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        } else {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        }

        if (previewSurface != null) {
            preparePreview(uri)
        }
        sourceCodecFamily = null
        refreshResolvedEncoder()
        scheduleRotatePreviewAnalysis(uri)
        refreshCommandPreview()
    }

    private fun preparePreview(uri: Uri) {
        val surface = previewSurface ?: return
        releasePreviewPlayer()
        previewPlayer = MediaPlayer().apply {
            setOnErrorListener { failed, _, _ ->
                if (previewPlayer === failed) {
                    releasePreviewPlayer()
                    status.text = "Não foi possível reproduzir o vídeo."
                    setPlaybackButtonPlaying(false)
                }
                true
            }
            setSurface(surface)
            setOnPreparedListener { player ->
                if (previewPlayer !== player) return@setOnPreparedListener
                previewSeeker.attach(player)
                durationMs = player.duration.toLong().coerceAtLeast(1L)
                this@FfmpegRotateVideoActivity.videoWidth = player.videoWidth
                this@FfmpegRotateVideoActivity.videoHeight = player.videoHeight
                timeline.isEnabled = true
                timeline.setRange(durationMs, 0L, durationMs)
                timeline.setCurrent(0L)
                updateTimeFields(0L, durationMs)
                currentTime.text = formatTime(0L)
                applyPreviewTransform()
                seekPreview(0L)
            }
            setOnCompletionListener {
                if (previewPlayer !== it) return@setOnCompletionListener
                setPlaybackButtonPlaying(false)
                timeline.setCurrent(durationMs)
                currentTime.text = formatTime(durationMs)
            }
            val loading = this
            previewSource.prepare(loading, { loading.setDataSource(this@FfmpegRotateVideoActivity, uri) }) { error ->
                if (previewPlayer === loading) {
                    Log.w(TAG, "Não foi possível abrir a prévia", error)
                    status.text = "Não foi possível abrir a prévia."
                    releasePreviewPlayer()
                }
            }
        }
    }

    private fun releasePreviewPlayer() {
        playWhenSeekCompletes = false
        previewSeeker.reset()
        previewSource.release(previewPlayer)
        previewPlayer = null
    }

    private fun rotateSelectedVideo(containerRemapConfirmed: Boolean = false) {
        val uri = selectedUri ?: return

        when (val probe = videoTrackProbe(uri)) {
            is FfmpegTrackProbeResult.Failed -> {
                status.text = "Não foi possível analisar as faixas de vídeo: ${probe.message}"
                return
            }
            is FfmpegTrackProbeResult.Count -> if (probe.value != 1) {
                status.text = if (probe.value == 0) {
                    "O arquivo não possui uma faixa de vídeo."
                } else {
                    "O arquivo possui ${probe.value} faixas de vídeo. Esta ferramenta aceita exatamente uma para não descartar conteúdo."
                }
                return
            }
        }

        // Com seleção de área o Executar pede confirmação (texto do Windows) e o
        // modo por metadados cai: o recorte exige recodificar o quadro.
        if (!containerRemapConfirmed) {
            val confirmedCrop = previewSelection?.let {
                FfmpegPreviewSelection.cropPixels(it, displayWidth(), displayHeight())
            }
            if (confirmedCrop != null) {
                showSelectionConfirmation(confirmedCrop)
                return
            }
        }

        val degrees = readDegrees()
        val metadataOnly = metadataRotation.isChecked
        if (metadataOnly && !containerRemapConfirmed &&
            FfmpegMediaPolicies.metadataRotationContainerExtension(selectedName) != selectedName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        ) {
            AlertDialog.Builder(this)
                .setTitle("A saída precisa usar MP4")
                .setMessage("O container atual não preserva rotação por metadados no FFmpeg 6.0 (ex.: MKV/WebM/AVI). O app fará um preflight real e, se compatível, salvará a saída em MP4. Deseja continuar?")
                .setPositiveButton("Usar MP4") { _, _ -> rotateSelectedVideo(containerRemapConfirmed = true) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val startMs = timeline.getStartMs()
        val endMs = timeline.getEndMs()
        if (endMs <= startMs) {
            status.text = "Confira os tempos de início e fim."
            return
        }
        val hasTrim = startMs > 0L || endMs < durationMs
        if (!metadataOnly && selectedCodec == null) {
            status.text = "Nenhum encoder de vídeo compatível está disponível."
            return
        }
        val hasHorizontalFlip = !metadataOnly && flipHorizontal.isChecked
        val hasVerticalFlip = !metadataOnly && flipVertical.isChecked
        if (!metadataOnly && degrees == 0 && !hasHorizontalFlip && !hasVerticalFlip && previewSelection == null) {
            AlertDialog.Builder(this)
                .setMessage("Você não pediu nenhuma mudança. Tem certeza?")
                .setPositiveButton("Sim") { _, _ -> executeRotation(uri, degrees, metadataOnly) }
                .setNegativeButton("Não", null)
                .show()
            return
        }

        if (!metadataOnly && degrees == 180 && flipHorizontal.isChecked && flipVertical.isChecked) {
            AlertDialog.Builder(this)
                .setMessage("Ao girar 180° e inverter horizontal e verticalmente, o vídeo ficará igual ao original. Tem certeza?")
                .setPositiveButton("Sim") { _, _ -> executeRotation(uri, degrees, metadataOnly) }
                .setNegativeButton("Não", null)
                .show()
            return
        }

        executeRotation(uri, degrees, metadataOnly)
    }

    private fun videoTrackProbe(uri: Uri): FfmpegTrackProbeResult {
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(this, uri, null)
            FfmpegTrackProbeResult.Count((0 until extractor.trackCount).count { index ->
                extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            })
        } catch (error: Throwable) {
            FfmpegTrackProbeResult.Failed(error.message ?: "falha do MediaExtractor")
        } finally {
            extractor.release()
        }
    }

    private fun executeRotation(uri: Uri, degrees: Int, metadataOnly: Boolean) {
        recovery.begin()
        val processingStartMs = SystemClock.elapsedRealtime()
        clearOutputResult()
        val startMs = timeline.getStartMs()
        val endMs = timeline.getEndMs()
        val hasTrim = startMs > 0L || endMs < durationMs
        val requestedParallel = parallelKeyframes.isChecked
        val orderedFilters = buildOrderedFilters()
        val hasVisualTransform = orderedFilters.isNotBlank() || currentSelectionCropFilter() != null
        val canUseParallel = !hasTrim && !metadataOnly && requestedParallel && hasVisualTransform
        val encoder = selectedCodec ?: FfmpegVideoEncoder("h264_mediacodec", "h264")
        val quality = selectedVideoQuality

        if (requestedParallel && hasTrim) {
            Toast.makeText(
                this,
                "Processamento paralelo ignorado: corte (trim) requer processamento sequencial.",
                Toast.LENGTH_SHORT
            ).show()
        } else if (requestedParallel && !hasVisualTransform) {
            Toast.makeText(
                this,
                "Processamento paralelo ignorado: não há transformação física para dividir em trechos.",
                Toast.LENGTH_SHORT
            ).show()
        }

        setProcessing(true)
        Thread {
            var inputFile: File? = null
            var tempOutput: File? = null
            var tempIntermediate: File? = null
            var keepOutput = false
            try {
                val currentInputFile = copyUriToCache(uri, selectedName)
                inputFile = currentInputFile
                val outputName = buildOutputName(selectedName, metadataOnly)
                val currentTempOutput = recovery.file("output", "_$outputName") { File(cacheDir, "rotate_${System.currentTimeMillis()}_$outputName") }
                tempOutput = currentTempOutput
                
                val tracker: FfmpegTaskTracker
                if (canUseParallel) {
                    tracker = FfmpegTaskTracker(status, listOf("Dividindo vídeo em trechos"))
                } else {
                    val taskLabel = when {
                        metadataOnly -> "Aplicando metadados"
                        hasTrim -> "Girando e cortando vídeo"
                        else -> "Girando vídeo"
                    }
                    val tasks = if (metadataOnly) {
                        listOf("Preparando rotação", "Validando container e faixas", taskLabel)
                    } else {
                        listOf("Preparando rotação", taskLabel)
                    }
                    tracker = FfmpegTaskTracker(status, tasks)
                    tracker.completeCurrentTask()
                }

                val usesEncoder = !metadataOnly
                if (!canUseParallel && usesEncoder) {
                    tracker.setTaskEncoder(1, encoder.shortName)
                    tracker.startTask(1)
                }
                val metadataPreflightFailure = if (metadataOnly) {
                    tracker.startCurrentTask()
                    val preflightOutput = File(
                        cacheDir,
                        "rotate_preflight_${System.currentTimeMillis()}.${currentTempOutput.extension}"
                    )
                    try {
                        val currentRotation = detectCurrentMetadataRotation(currentInputFile)
                        val expectedRotation = FfmpegMediaPolicies.metadataRotationAfterClockwiseRequest(currentRotation, degrees)
                        val preflight = FFmpegKit.executeWithArguments(
                            FfmpegMediaPolicies.metadataCopyPreflightArguments(
                                currentInputFile.absolutePath,
                                preflightOutput.absolutePath,
                                currentRotation,
                                degrees
                            )
                        )
                        if (ReturnCode.isSuccess(preflight.returnCode)) {
                            val appliedRotation = detectCurrentMetadataRotation(preflightOutput)
                            if (appliedRotation != expectedRotation) {
                                "O container ${preflightOutput.extension} não aplicou a rotação solicitada nos metadados (esperado ${expectedRotation}°, obtido ${appliedRotation}°)."
                            } else {
                                tracker.completeCurrentTask()
                                tracker.startCurrentTask()
                                null
                            }
                        } else {
                            preflight.allLogsAsString.orEmpty().lines()
                                .map(String::trim)
                                .filter(String::isNotBlank)
                                .takeLast(3)
                                .joinToString(" ")
                                .take(180)
                                .ifBlank { "O container de saída não aceita todas as faixas do arquivo." }
                        }
                    } finally {
                        preflightOutput.delete()
                    }
                } else {
                    null
                }

                val result = if (metadataPreflightFailure != null) {
                    RotationExecutionResult(
                        success = false,
                        cancelled = false,
                        failureMessage = "Compatibilidade recusada antes da cópia: $metadataPreflightFailure",
                        encoderInfo = ""
                    )
                } else if (canUseParallel) {
                    val parallelResult = executeParallelKeyframeRotation(currentInputFile, currentTempOutput, encoder, quality, tracker)
                    if (!parallelResult.success && !parallelResult.cancelled) {
                        currentTempOutput.delete()
                        tracker.appendTasks(listOf("Fallback sequencial"))
                        val fallbackIndex = tracker.taskCount() - 1
                        tracker.setTaskEncoder(fallbackIndex, encoder.shortName)
                        tracker.startTask(fallbackIndex)
                        val fallbackOutput = rotationEncodingOutput(currentTempOutput, encoder).also {
                            tempIntermediate = it.takeIf { file -> file != currentTempOutput }
                        }
                        val fallbackEncode = executeFfmpegWithProgress(
                            buildFfmpegArguments(
                                currentInputFile, fallbackOutput, degrees,
                                encoder = encoder, metadataOnly = false,
                                startMs = startMs, endMs = endMs,
                                filters = orderedFilters, quality = quality
                            ),
                            tracker,
                            expectedDurationMs = (endMs - startMs).coerceAtLeast(1L)
                        )
                        val fallback = if (isMediaCodecEncoder(encoder) && ReturnCode.isSuccess(fallbackEncode.returnCode)) {
                            remuxRotationOutput(fallbackOutput, currentTempOutput, tracker, (endMs - startMs).coerceAtLeast(1L))
                        } else {
                            fallbackEncode
                        }
                        if (ReturnCode.isSuccess(fallback.returnCode)) tracker.completeTask(fallbackIndex, encoder.shortName)
                        RotationExecutionResult(
                            success = ReturnCode.isSuccess(fallback.returnCode) && currentTempOutput.exists() && currentTempOutput.length() > 0L,
                            cancelled = ReturnCode.isCancel(fallback.returnCode),
                            failureMessage = ffmpegFailureDetails(fallback.allLogsAsString.orEmpty()),
                            encoderInfo = "${encoder.ffmpegName}\nFallback sequencial"
                        )
                    } else {
                        parallelResult
                    }
                } else {
                    val encodingOutput = if (metadataOnly) {
                        currentTempOutput
                    } else {
                        rotationEncodingOutput(currentTempOutput, encoder)
                    }
                    tempIntermediate = encodingOutput.takeIf { it != currentTempOutput }
                    val encodeSession = executeFfmpegWithProgress(
                        buildFfmpegArguments(
                            currentInputFile, encodingOutput, degrees,
                            encoder = encoder, metadataOnly = metadataOnly,
                            startMs = startMs, endMs = endMs,
                            filters = orderedFilters, quality = quality
                        ),
                        tracker,
                        expectedDurationMs = (endMs - startMs).coerceAtLeast(1L)
                    )
                    val session = if (!metadataOnly && isMediaCodecEncoder(encoder) && ReturnCode.isSuccess(encodeSession.returnCode)) {
                        remuxRotationOutput(encodingOutput, currentTempOutput, tracker, (endMs - startMs).coerceAtLeast(1L))
                    } else {
                        encodeSession
                    }
                    RotationExecutionResult(
                        success = ReturnCode.isSuccess(session.returnCode) &&
                            currentTempOutput.exists() &&
                            currentTempOutput.length() > 0L,
                        cancelled = ReturnCode.isCancel(session.returnCode),
                        failureMessage = ffmpegFailureDetails(session.allLogsAsString.orEmpty()),
                        encoderInfo = when {
                            metadataOnly -> "\nModo: metadados"
                            else -> ""
                        }
                    )
                }
                if (!canUseParallel && usesEncoder && result.success) {
                    tracker.completeTask(1, encoder.shortName)
                }
                val success = result.success
                var completionWarning: String?=null
                if (success) keepOutput = true
                var finalOutputFile = currentTempOutput
                var finalOutputName = outputName
                if (success && !metadataOnly) {
                    tracker.appendTasks(listOf("Convertendo para o formato original"))
                    val convertIndex = tracker.taskCount() - 1
                    tracker.startTask(convertIndex)
                    var remuxRan = false
                    val remux = FfmpegOutputRemuxer.remuxToOriginalContainer(
                        currentTempOutput,
                        FfmpegOutputRemuxer.originalVideoExtension(selectedName),
                        preserveIntermediate=true,
                        execute={ arguments -> executeFfmpegWithProgress(arguments,tracker,endMs-startMs) }
                    ) { arguments ->
                        remuxRan = true
                        FfmpegCommandPresenter.show(status, arguments.asIterable())
                        Log.i(TAG, FfmpegMediaPolicies.formatCommand(arguments.asIterable()))
                    }
                    if (remux.converted) {
                        FfmpegCommandPresenter.completeLastShown(status, true)
                        finalOutputFile = remux.file
                        finalOutputName = remux.file.name.substringAfter('_')
                        tempOutput = finalOutputFile
                    } else if (remuxRan) {
                        FfmpegCommandPresenter.completeLastShown(status, false)
                    }
                    tracker.completeTask(convertIndex)
                    completionWarning=remux.warning
                }

                runOnUiThread {
                    setProcessing(false)
                    if (result.cancelled) {
                        tracker.fail("Operação cancelada.")
                        return@runOnUiThread
                    }
                    if (!success) {
                        tracker.fail("Não consegui girar o vídeo. ${result.failureMessage}")
                        return@runOnUiThread
                    }
                    
                    val elapsedMs = SystemClock.elapsedRealtime() - processingStartMs
                    val elapsedSeconds = (elapsedMs / 1000.0).coerceAtLeast(0.001)
                    val processedDurationMs = (timeline.getEndMs() - timeline.getStartMs()).coerceAtLeast(1L)
                    val mediaSeconds = processedDurationMs / 1000.0
                    val efficiency = String.format(Locale.US, "%.2fx", mediaSeconds / elapsedSeconds)
                    tracker.success("Tempo de processamento: ${formatTime(elapsedMs)}\nMídia processada: ${formatTime(processedDurationMs)}\nEficiência: $efficiency${result.encoderInfo}")
                    
                    tempOutputFiles.clear()
                    tempOutputFiles.add(finalOutputFile)
                    lastOutputName = finalOutputName

                    outputActions.visibility = View.VISIBLE
                    buttonSaveToFolder.visibility = View.VISIBLE
                    buttonOutputFolder.visibility = View.GONE
                    buttonOutputShare.visibility = View.GONE

                    // Estatisticas fora do status (apos os botoes), para o
                    // usuario ver Salvar/Compartilhar logo apos os passos.
                    val statsText = tracker.successMessageOrEmpty()
                    if (statsText.isNotBlank()) {
                        outputStats.text = listOfNotNull(completionWarning,"Estatísticas:\n$statsText").joinToString("\n\n")
                        outputStats.setTextColor(android.graphics.Color.parseColor(if(completionWarning==null)"#FF2ECC71" else "#FFFFC857"))
                        outputStats.visibility = View.VISIBLE
                    }

                    rotateScroll.post { rotateScroll.smoothScrollTo(0, outputActions.bottom) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to rotate video", e)
                runOnUiThread {
                    setProcessing(false)
                    status.text = "Erro: ${e.message ?: "falha inesperada"}"
                }
            } finally {
                recovery.finish(keepOutput)
                recovery.delete(inputFile)
                recovery.delete(tempIntermediate)
                if (!keepOutput) recovery.delete(tempOutput)
            }
        }.start()
    }

    private fun executeFfmpegWithProgress(
        arguments: Array<String>,
        tracker: FfmpegTaskTracker,
        expectedDurationMs: Long = durationMs
    ): FFmpegSession {
        recovery.reuse(arguments)?.let { return it }
        recovery.starting(arguments)
        FfmpegCommandPresenter.show(status, arguments.asIterable())
        Log.i(TAG, FfmpegMediaPolicies.formatCommand(arguments.asIterable()))
        val latch = CountDownLatch(1)
        val sessionRef = AtomicReference<FFmpegSession>()
        val safeDuration = expectedDurationMs.coerceAtLeast(1L)
        val startedAt = SystemClock.elapsedRealtime()
        val session = FFmpegKit.executeWithArgumentsAsync(
            arguments,
            { session ->
                sessionRef.set(session)
                latch.countDown()
            },
            { },
            { statistics ->
                val percent = ((statistics.time / safeDuration.toDouble()) * 100.0)
                    .toInt()
                    .coerceIn(0, 99)
                val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                val relativeSpeed = statistics.time.toDouble() / elapsedMs.toDouble()
                tracker.setProgress(percent, String.format(Locale.US, "%.1fx", relativeSpeed))
            }
        )
        currentSessionId = session.sessionId
        latch.await()
        currentSessionId = null
        val completed = sessionRef.get() ?: session
        FfmpegCommandPresenter.completeLastShown(status, ReturnCode.isSuccess(completed.returnCode))
        recovery.completed(arguments, completed)
        return completed
    }

    private fun executeFfmpegWithIndexedProgress(
        arguments: Array<String>,
        tracker: FfmpegTaskTracker,
        taskIndex: Int,
        expectedDurationMs: Long
    ): FFmpegSession {
        recovery.reuse(arguments)?.let { return it }
        recovery.starting(arguments)
        FfmpegCommandPresenter.show(status, arguments.asIterable())
        Log.i(TAG, FfmpegMediaPolicies.formatCommand(arguments.asIterable()))
        val latch = CountDownLatch(1)
        val sessionRef = AtomicReference<FFmpegSession>()
        val safeDuration = expectedDurationMs.coerceAtLeast(1L)
        val startedAt = SystemClock.elapsedRealtime()
        val session = FFmpegKit.executeWithArgumentsAsync(
            arguments,
            { completed ->
                sessionRef.set(completed)
                latch.countDown()
            },
            { },
            { statistics ->
                val percent = ((statistics.time / safeDuration.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                tracker.setTaskProgress(taskIndex, percent, String.format(Locale.US, "%.1fx", statistics.time / elapsedMs))
            }
        )
        currentSessionId = session.sessionId
        latch.await()
        currentSessionId = null
        val completed = sessionRef.get() ?: session
        FfmpegCommandPresenter.completeLastShown(status, ReturnCode.isSuccess(completed.returnCode))
        recovery.completed(arguments, completed)
        return completed
    }

    private fun executeParallelKeyframeRotation(
        inputFile: File,
        outputFile: File,
        encoder: FfmpegVideoEncoder,
        quality: FfmpegVideoQuality,
        tracker: FfmpegTaskTracker
    ): RotationExecutionResult {
        parallelProcessing = true
        val workDir = recovery.work("rotate_parallel") { File(cacheDir, "rotate_parallel_${System.currentTimeMillis()}") }
        val segmentDir = File(workDir, "segments").apply { mkdirs() }
        val rotatedDir = File(workDir, "rotated").apply { mkdirs() }
        val videoBitrate = detectVideoBitrate(inputFile)
        val videoGopSize = recommendedGopSize(inputFile)
        val sourceRotationFilters = FfmpegMediaPolicies.physicalRotationFilters(detectCurrentMetadataRotation(inputFile))
        var previousSessionHistorySize: Int? = null
        try {
            val defaultWorkerCount = Runtime.getRuntime().availableProcessors().minus(1).coerceAtLeast(1)
            val requestedSegmentCount = inputParallelSegments.text.toString().trim().toIntOrNull()
                ?.takeIf { it > 0 }
            val targetSegmentCount = requestedSegmentCount ?: defaultWorkerCount
            
            val keyframesMs = extractKeyframesSync(inputFile).filter { it > 100L && it < durationMs - 100L }
            val splitPoints = mutableListOf<Double>()
            
            if (keyframesMs.size < targetSegmentCount - 1) {
                splitPoints.addAll(keyframesMs.map { it / 1000.0 })
            } else {
                val targetSegmentDurationMs = durationMs / targetSegmentCount.toDouble()
                val usedKeyframes = mutableSetOf<Long>()
                for (i in 1 until targetSegmentCount) {
                    val targetMs = targetSegmentDurationMs * i
                    val bestKeyframe = keyframesMs.filter { it !in usedKeyframes }.minByOrNull { kotlin.math.abs(it - targetMs) }
                    if (bestKeyframe != null) {
                        usedKeyframes.add(bestKeyframe)
                        splitPoints.add(bestKeyframe / 1000.0)
                    }
                }
            }

            val splitTaskIndex = 0
            val segmentPattern = File(segmentDir, "part_%05d.mkv").absolutePath
            val splitSession = if (splitPoints.isNotEmpty()) {
                val times = splitPoints.sorted().joinToString(",") { String.format(Locale.US, "%.3f", it) }
                executeFfmpegWithIndexedProgress(
                    arrayOf(
                        "-y",
                        "-noautorotate",
                        "-display_rotation:v:0", "0",
                        "-i", inputFile.absolutePath,
                        "-map", "0",
                        "-c", "copy",
                        "-f", "segment",
                        "-segment_times", times,
                        "-reset_timestamps", "1",
                        "-segment_format", "matroska",
                        "-avoid_negative_ts", "make_zero",
                        segmentPattern
                    ),
                    tracker,
                    splitTaskIndex,
                    durationMs
                )
            } else {
                executeFfmpegWithIndexedProgress(
                    arrayOf(
                        "-y",
                        "-noautorotate",
                        "-display_rotation:v:0", "0",
                        "-i", inputFile.absolutePath,
                        "-map", "0",
                        "-c", "copy",
                        "-f", "segment",
                        "-segment_time", String.format(Locale.US, "%.1f", (durationMs / 1000.0) / targetSegmentCount.toDouble()),
                        "-reset_timestamps", "1",
                        "-segment_format", "matroska",
                        "-avoid_negative_ts", "make_zero",
                        segmentPattern
                    ),
                    tracker,
                    splitTaskIndex,
                    durationMs
                )
            }
            if (ReturnCode.isCancel(splitSession.returnCode)) {
                return RotationExecutionResult(false, true, "", "")
            }
            if (!ReturnCode.isSuccess(splitSession.returnCode)) {
                return RotationExecutionResult(
                    false,
                    false,
                    splitSession.allLogsAsString.orEmpty().lines().takeLast(2).joinToString(" ").take(120),
                    encoder.ffmpegName
                )
            }
            // O segmentador pode terminar sem emitir estatistica de 100%.
            // O retorno bem-sucedido e a referencia definitiva para fechar esta etapa visual.
            tracker.completeTask(splitTaskIndex)

            val segments = segmentDir.listFiles { file -> file.extension.equals("mkv", ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()
            if (segments.isEmpty()) {
                return RotationExecutionResult(false, false, "Nenhum trecho foi gerado.", encoder.ffmpegName)
            }
            if (segments.size < targetSegmentCount) {
                tracker.setLiveStatus("Paralelo ajustado: ${segments.size} trecho(s) utilizável(is).")
            }

            val segmentTasks = segments.mapIndexed { i, _ -> "Girando trecho ${i + 1}" }
            tracker.appendTasks(segmentTasks)
            tracker.appendTasks(listOf("Juntando vídeo final"))
            val segmentTaskOffset = splitTaskIndex + 1
            val finalJoinTaskIndex = segmentTaskOffset + segments.size
            segmentTasks.indices.forEach { index ->
                tracker.setTaskEncoder(segmentTaskOffset + index, encoder.shortName)
            }
            
            val filters = (sourceRotationFilters + buildOrderedFilters().split(',').filter { it.isNotBlank() } + listOfNotNull(currentSelectionCropFilter())).joinToString(",")
            // Um valor manual controla tanto a divisao quanto o total de trechos codificados juntos.
            // Sem valor manual, preservamos o padrao seguro de usar todos os nucleos menos um.
            val workerCount = minOf(requestedSegmentCount ?: defaultWorkerCount, segments.size).coerceAtLeast(1)
            // A AAR mantem apenas 10 sessoes no historico por padrao. Acima disso,
            // sessoes em curso podem perder log/estatisticas embora continuem codificando.
            previousSessionHistorySize = FFmpegKitConfig.getSessionHistorySize()
            FFmpegKitConfig.setSessionHistorySize((workerCount + 8).coerceAtMost(999))
            // Separa o coordenador das sessoes FFmpeg. O executor dedicado e passado
            // diretamente ao FFmpegKit para nao cair no limite da fila async padrao.
            val executor = Executors.newFixedThreadPool(workerCount)
            val ffmpegSessionExecutor = Executors.newFixedThreadPool(workerCount)
            val cancelCount = AtomicInteger(0)
            val failures = Collections.synchronizedList(mutableListOf<String>())
            val activeSegmentSpeeds = ConcurrentHashMap<Int, Double>()
            val startedAt = SystemClock.elapsedRealtime()
            val representativeExtension = if (isMediaCodecEncoder(encoder)) "mp4" else "mkv"
            val representativeArguments = buildSegmentRotationArguments(
                segments.first(),
                File(rotatedDir, "rotated_00000.$representativeExtension"),
                filters,
                encoder,
                quality,
                videoBitrate,
                videoGopSize
            )
            FfmpegCommandPresenter.show(status, representativeArguments, segments.size)

            val futures = segments.mapIndexed { index, segment ->
                // O muxer MPEG-TS exige H.264/HEVC em Annex-B. Alguns
                // MediaCodec entregam o primeiro pacote em AVCC/HVCC
                // (ou ainda sem start code), o que torna o caminho TS
                // intermitente. O MP4 aceita o formato nativo do
                // encoder e continua servindo como intermediario para
                // o remux final em MKV.
                val chunkExtension = if (isMediaCodecEncoder(encoder)) "mp4" else "mkv"
                val chunkOutput = File(rotatedDir, "rotated_${index.toString().padStart(5, '0')}.$chunkExtension")
                executor.submit {
                    try {
                        // Algumas sessoes nao emitem estatisticas antes de concluir, sobretudo
                        // com muitos encodes MediaCodec. Marque-as como ativas desde o disparo.
                        tracker.setTaskProgress(segmentTaskOffset + index, 0)
                        val durationMs = detectDurationMs(segment).coerceAtLeast(1000L)
                        val segmentStartedAt = SystemClock.elapsedRealtime()
                        val latch = CountDownLatch(1)
                        val reportedProgressMs = AtomicLong(0L)
                        var finalSession: FFmpegSession? = null

                        fun publishSegmentProgress(processedMs: Long) {
                            val safeProcessedMs = processedMs.coerceIn(0L, durationMs)
                            while (true) {
                                val previous = reportedProgressMs.get()
                                if (safeProcessedMs < previous) return
                                if (reportedProgressMs.compareAndSet(previous, safeProcessedMs)) break
                            }
                            val percent = ((safeProcessedMs / durationMs.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                            val elapsedMs = (SystemClock.elapsedRealtime() - segmentStartedAt).coerceAtLeast(1L)
                            val relativeSpeed = safeProcessedMs.toDouble() / elapsedMs.toDouble()
                            activeSegmentSpeeds[index] = relativeSpeed
                            tracker.setTaskProgress(
                                segmentTaskOffset + index,
                                percent,
                                String.format(Locale.US, "%.1fx", relativeSpeed)
                            )
                            val combinedSpeed = activeSegmentSpeeds.values.sum()
                            tracker.setLiveStatus(
                                "Velocidade real estimada: ${String.format(Locale.US, "%.1fx", combinedSpeed)}"
                            )
                        }

                        val segmentArguments = buildSegmentRotationArguments(segment, chunkOutput, filters, encoder, quality, videoBitrate, videoGopSize).toTypedArray()
                        Log.i(TAG, FfmpegMediaPolicies.formatCommand(segmentArguments.asIterable()))
                        val cachedSession=recovery.reuse(segmentArguments)
                        if(cachedSession!=null)finalSession=cachedSession else {
                            recovery.starting(segmentArguments)
                        FFmpegKit.executeWithArgumentsAsync(
                            segmentArguments,
                            { s ->
                                finalSession = s
                                latch.countDown()
                            },
                            { log ->
                                parseFfmpegProgressTimeMs(log.message)?.let(::publishSegmentProgress)
                            },
                            { statistics ->
                                publishSegmentProgress(statistics.time.toLong())
                            },
                            ffmpegSessionExecutor
                        )
                        latch.await()
                        
                        }
                        val session = finalSession!!
                        recovery.completed(segmentArguments,session)
                        if (ReturnCode.isCancel(session.returnCode)) {
                            cancelCount.incrementAndGet()
                        } else if (ReturnCode.isSuccess(session.returnCode) && chunkOutput.exists() && chunkOutput.length() > 0L) {
                            tracker.completeTask(segmentTaskOffset + index)
                        } else {
                            val logs = session.allLogsAsString.orEmpty()
                            val diagnosticPath = saveParallelFailureDiagnostic(index + 1, logs)
                            failures += buildFfmpegFailureSummary(logs, diagnosticPath)
                        }
                        activeSegmentSpeeds.remove(index)
                        val combinedSpeed = activeSegmentSpeeds.values.sum()
                        if (combinedSpeed > 0.0) {
                            tracker.setLiveStatus(
                                "Velocidade real estimada: ${String.format(Locale.US, "%.1fx", combinedSpeed)}"
                            )
                        }
                    } catch (e: Throwable) {
                        activeSegmentSpeeds.remove(index)
                        failures += (e.message ?: "falha ao girar trecho")
                    }
                }
            }

            futures.forEach { it.get() }
            executor.shutdown()
            ffmpegSessionExecutor.shutdown()
            tracker.clearLiveStatus()

            if (cancelCount.get() > 0) {
                FfmpegCommandPresenter.completeLastShown(status, false)
                return RotationExecutionResult(false, true, "", encoder.ffmpegName)
            }
            if (failures.isNotEmpty()) {
                FfmpegCommandPresenter.completeLastShown(status, false)
                return RotationExecutionResult(false, false, failures.firstOrNull().orEmpty(), encoder.ffmpegName)
            }
            // Todas as N execucoes paralelas terminaram com sucesso: o comando
            // unico com "Repeticoes: Nx" so agora fica verde.
            FfmpegCommandPresenter.completeLastShown(status, true)

            val rotatedExtension = if (isMediaCodecEncoder(encoder)) "mp4" else "mkv"
            val rotatedSegments = rotatedDir.listFiles { file -> file.extension.equals(rotatedExtension, ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()
            if (rotatedSegments.size != segments.size) {
                return RotationExecutionResult(false, false, "Nem todos os trechos foram processados.", encoder.ffmpegName)
            }

            val listFile = File(workDir, "rotate_list.txt")
            listFile.writeText(
                rotatedSegments.joinToString("\n") { "file '${it.absolutePath.replace("\\", "/")}'" },
                Charsets.UTF_8
            )
            val concatSession = executeFfmpegWithIndexedProgress(
                arrayOf(
                    "-y",
                    "-f", "concat",
                    "-safe", "0",
                    "-i", listFile.absolutePath,
                    "-map", "0",
                    "-c", "copy",
                    "-map_metadata", "0",
                    "-map_chapters", "0",
                    "-avoid_negative_ts", "make_zero",
                    outputFile.absolutePath
                ),
                tracker,
                finalJoinTaskIndex,
                durationMs
            )
            val concatSuccess = ReturnCode.isSuccess(concatSession.returnCode) && outputFile.exists() && outputFile.length() > 0L
            if (concatSuccess) tracker.completeTask(finalJoinTaskIndex)
            return RotationExecutionResult(
                success = concatSuccess,
                cancelled = ReturnCode.isCancel(concatSession.returnCode),
                failureMessage = concatSession.allLogsAsString.orEmpty().lines().takeLast(2).joinToString(" ").take(90),
                encoderInfo = "\nEncoder: ${encoder.ffmpegName}\nParalelo: ${segments.size} trechos ($workerCount threads)"
            )
        } catch (e: Throwable) {
            return RotationExecutionResult(false, false, e.message.orEmpty(), encoder.ffmpegName)
        } finally {
            previousSessionHistorySize?.let { FFmpegKitConfig.setSessionHistorySize(it) }
            parallelProcessing = false
            recovery.delete(workDir)
        }
    }

    private fun detectDurationMs(file: File): Long {
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            val dur = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            retriever.release()
            dur
        } catch (_: Exception) {
            0L
        }
    }

    private fun recommendedGopSize(file: File): Int {
        return try {
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                val videoFormat = (0 until extractor.trackCount)
                    .map { extractor.getTrackFormat(it) }
                    .firstOrNull { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                val frameRate = videoFormat
                    ?.takeIf { it.containsKey(android.media.MediaFormat.KEY_FRAME_RATE) }
                    ?.getInteger(android.media.MediaFormat.KEY_FRAME_RATE)
                    ?.coerceIn(1, 120)
                    ?: 30
                (frameRate * 2).coerceAtLeast(frameRate)
            } finally {
                extractor.release()
            }
        } catch (_: Throwable) {
            60
        }
    }

    private fun extractKeyframesSync(inputFile: File): List<Long> {
        val extractor = android.media.MediaExtractor()
        val keyframes = mutableListOf<Long>()
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var videoTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME)
                if (mime?.startsWith("video/") == true) {
                    videoTrackIndex = i
                    break
                }
            }
            if (videoTrackIndex >= 0) {
                extractor.selectTrack(videoTrackIndex)
                while (true) {
                    val sampleTime = extractor.sampleTime
                    if (extractor.sampleTrackIndex < 0) break
                    if (sampleTime >= 0 && (extractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        keyframes.add(sampleTime / 1000L)
                    }
                    extractor.advance()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting keyframes", e)
        } finally {
            extractor.release()
        }
        return keyframes
    }

    private fun buildSegmentRotationArguments(
        inputFile: File,
        outputFile: File,
        filters: String,
        encoder: FfmpegVideoEncoder,
        quality: FfmpegVideoQuality,
        videoBitrate: String,
        gopSize: Int
    ): List<String> {
        return mutableListOf(
            "-y",
            "-stats_period", "0.1",
            "-progress", "pipe:1",
            "-nostats",
            // Muitos trechos em paralelo podem abrir dezenas de threads auxiliares
            // de decodificacao/filtro. O MediaCodec continua no hardware.
            "-threads", "1",
            "-filter_threads", "1",
            "-noautorotate",
            "-display_rotation:v:0", "0",
            "-i", inputFile.absolutePath,
            "-map", "0:v:0",
            "-map", "0:a?"
        ).apply {
            val mp4Intermediate = outputFile.extension.equals("mp4", ignoreCase = true)
            if (!mp4Intermediate) {
                addAll(listOf("-map", "0:s?", "-map", "0:d?", "-map", "0:t?"))
            }
            addAll(listOf("-vf", filters))
            addAll(videoEncodingArguments(encoder, quality, videoBitrate))
            if (encoder.ffmpegName.endsWith("_mediacodec")) {
                addAll(listOf("-g", gopSize.toString()))
            }
            addAll(listOf("-c:a", "copy"))
            if (!mp4Intermediate) {
                addAll(listOf("-c:s", "copy", "-c:d", "copy", "-c:t", "copy"))
            }
            addAll(
                listOf(
                    "-map_metadata", "0",
                    "-map_chapters", "0",
                    "-avoid_negative_ts", "make_zero",
                )
            )
            if (outputFile.extension.equals("ts", ignoreCase = true)) {
                addAll(listOf("-mpegts_flags", "+resend_headers", "-f", "mpegts"))
            }
            add(outputFile.absolutePath)
        }
    }

    private fun parseFfmpegProgressTimeMs(text: String): Long? {
        val match = PROGRESS_OUT_TIME_REGEX.findAll(text).lastOrNull() ?: return null
        val parts = match.groupValues[1].split(":")
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val secondsAndFraction = parts[2].split(".", limit = 2)
        val seconds = secondsAndFraction[0].toLongOrNull() ?: return null
        val millis = secondsAndFraction.getOrNull(1)
            ?.take(3)
            ?.padEnd(3, '0')
            ?.toLongOrNull()
            ?: 0L
        return (((hours * 60 + minutes) * 60 + seconds) * 1000) + millis
    }

    private fun buildFfmpegFailureSummary(logs: String, diagnosticPath: String?): String {
        val relevant = logs.lineSequence()
            .filter {
                it.contains("error", ignoreCase = true) ||
                    it.contains("failed", ignoreCase = true) ||
                    it.contains("resource", ignoreCase = true) ||
                    it.contains("mediacodec", ignoreCase = true)
            }
            .toList()
            .takeLast(3)
            .joinToString(" ")
            .take(220)
        val summary = relevant.ifBlank { logs.lines().takeLast(4).joinToString(" ").take(220) }
        return if (diagnosticPath != null) "$summary Diagnóstico: $diagnosticPath" else summary
    }

    private fun saveParallelFailureDiagnostic(segmentNumber: Int, logs: String): String? {
        if (logs.isBlank()) return null
        return try {
            val root = if (MediaUriSupport.hasSigStorageAccess()) {
                File(sigOutputDir(), "diagnosticos")
            } else {
                File(getExternalFilesDir(null), "diagnosticos")
            }.apply { mkdirs() }
            val timestamp = SimpleDateFormat("HHmmss_SSS", Locale.US).format(Date())
            val file = File(root, "giro_paralelo_trecho_${segmentNumber}_$timestamp.txt")
            file.writeText(logs, Charsets.UTF_8)
            file.absolutePath
        } catch (e: Throwable) {
            Log.w(TAG, "Could not save parallel rotation diagnostic", e)
            null
        }
    }

    private fun recordRotationSelection() {
        if (readDegrees() == 0) {
            transformOrder.remove(TransformOp.ROTATE)
        } else {
            transformOrder.remove(TransformOp.ROTATE)
            transformOrder.add(TransformOp.ROTATE)
        }
    }

    private fun recordToggleSelection(operation: TransformOp, checked: Boolean) {
        if (checked) {
            if (!transformOrder.contains(operation)) transformOrder.add(operation)
        } else {
            transformOrder.remove(operation)
        }
    }

    private fun detectAvailableCodecs() {
        encoderCatalog = FfmpegVideoEncoderRegistry.detect()
        updateVideoEncoderButton()
        // A sondagem real roda fora da UI thread (encode de 1 quadro por encoder).
        Thread {
            val probed = FfmpegVideoEncoderRegistry.probed()
            runOnUiThread {
                encoderCatalog = probed
                refreshResolvedEncoder()
                updateVideoEncoderButton()
            }
        }.start()
    }

    /** Encoder resolvido para a tarefa (codec do arquivo + duração da tarefa). */
    private fun resolveEncoderForTask(codecFamily: String?, seconds: Double): FfmpegVideoEncoder? {
        val choice = FfmpegVideoEncoders.resolve(
            codec = codecFamily ?: DEFAULT_VIDEO_CODEC_FAMILY,
            path = encoderPath,
            available = encoderCatalog,
            advanced = encoderAdvanced,
            seconds = seconds
        ) ?: return null
        return FfmpegVideoEncoderRegistry.toEncoder(choice.option, choice.forced)
    }

    private fun currentTaskSeconds(): Double = (durationMs / 1000.0).coerceAtLeast(0.0)

    private fun refreshResolvedEncoder() {
        selectedCodec = resolveEncoderForTask(sourceCodecFamily, currentTaskSeconds())
    }

    /** Codec de vídeo do arquivo (video/avc -> h264, video/hevc -> hevc). */
    private fun detectSourceCodecFamily(uri: Uri): String? {
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(this, uri, null)
            (0 until extractor.trackCount).firstNotNullOfOrNull { index ->
                when (extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)) {
                    "video/hevc" -> "hevc"
                    "video/avc" -> "h264"
                    else -> null
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun showVideoEncoderMenu() {
        if (isProcessing) return
        PopupMenu(this, buttonVideoEncoder).apply {
            menu.add(0, 1, 0, "GPU (recomendado)")
            menu.add(0, 2, 1, "CPU (libx264)")
            setOnMenuItemClickListener { item ->
                encoderPath = if (item.itemId == 2) {
                    FfmpegVideoEncoders.PATH_CPU
                } else {
                    FfmpegVideoEncoders.PATH_HARDWARE
                }
                if (encoderPath == FfmpegVideoEncoders.PATH_CPU) {
                    encoderAdvanced = FfmpegVideoEncoders.ADVANCED_AUTO
                }
                refreshResolvedEncoder()
                updateVideoEncoderButton()
                true
            }
            show()
        }
    }

    private fun updateVideoEncoderButton(refreshPreview: Boolean = true) {
        val hardware = encoderPath == FfmpegVideoEncoders.PATH_HARDWARE
        buttonVideoEncoder.text = if (hardware) "GPU" else "CPU"
        val enabled = selectedCodec != null && !metadataRotation.isChecked && !isProcessing
        buttonVideoEncoder.isEnabled = !isProcessing
        buttonVideoEncoder.alpha = if (buttonVideoEncoder.isEnabled) 1f else 0.42f
        buttonVideoQuality.text = selectedVideoQuality.label
        buttonVideoQuality.isEnabled = enabled
        buttonVideoQuality.alpha = if (enabled) 1f else 0.42f
        // A restauracao automatica de UI apos o processamento nao deve
        // substituir o historico verde dos comandos executados pelo preview.
        if (refreshPreview) refreshCommandPreview()
    }

    private fun scheduleRotatePreviewAnalysis(uri: Uri) {
        val generation = ++previewAnalysisGeneration
        previewAnalysisThread?.interrupt()
        previewAnalysisThread = Thread {
            val codecFamily = detectSourceCodecFamily(uri)
            // A escolha do encoder não precisa aguardar a varredura inteira de keyframes.
            runOnUiThread {
                if (generation == previewAnalysisGeneration && selectedUri == uri && !isDestroyed && !isProcessing) {
                    sourceCodecFamily = codecFamily
                    refreshResolvedEncoder()
                }
            }
            var bitrate = FALLBACK_VIDEO_BITRATE
            var gop = 60
            val keyframes = mutableListOf<Long>()
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(this, uri, null)
                val videoTrack = (0 until extractor.trackCount).firstOrNull { index ->
                    extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
                }
                if (videoTrack != null) {
                    val format = extractor.getTrackFormat(videoTrack)
                    bitrate = runCatching { format.getInteger(android.media.MediaFormat.KEY_BIT_RATE) }.getOrNull()
                        ?.takeIf { it > 0 }?.let { "${(it / 1000).coerceAtLeast(1)}k" } ?: FALLBACK_VIDEO_BITRATE
                    val fps = runCatching { format.getInteger(android.media.MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                        ?: runCatching { format.getFloat(android.media.MediaFormat.KEY_FRAME_RATE).toInt() }.getOrNull()
                        ?: 30
                    gop = (fps.coerceIn(1, 120) * 2).coerceAtLeast(1)
                    extractor.selectTrack(videoTrack)
                    while (generation == previewAnalysisGeneration && !Thread.currentThread().isInterrupted && extractor.sampleTime >= 0L) {
                        if (extractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                            keyframes += extractor.sampleTime / 1_000L
                        }
                        if (!extractor.advance()) break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                extractor.release()
            }
            if (generation != previewAnalysisGeneration || Thread.currentThread().isInterrupted) return@Thread
            val retriever = android.media.MediaMetadataRetriever()
            val rotation = try {
                retriever.setDataSource(this, uri)
                FfmpegMediaPolicies.displayRotationFromAndroidClockwise(
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                )
            } catch (_: Throwable) {
                0
            } finally {
                retriever.release()
            }
            runOnUiThread {
                if (generation == previewAnalysisGeneration && selectedUri == uri && !isDestroyed) {
                    sourceCodecFamily = codecFamily
                    refreshResolvedEncoder()
                    previewVideoBitrate = bitrate
                    previewGopSize = gop
                    previewMetadataRotation = rotation
                    previewKeyframesMs = keyframes
                    refreshCommandPreview()
                }
            }
        }.also { it.start() }
    }

    private val commandPreviewRefresh = Runnable { renderCommandPreview() }
    private fun refreshCommandPreview() {
        handler.removeCallbacks(commandPreviewRefresh)
        handler.postDelayed(commandPreviewRefresh, 120L)
    }

    private fun renderCommandPreview() {
        if (isProcessing || parallelProcessing || !::status.isInitialized) return
        val encoder = selectedCodec
        val input = File(selectedName.takeIf(String::isNotBlank) ?: "input.ext")
        val metadataOnly = metadataRotation.isChecked
        val startMs = parseTime(inputFrom.text?.toString().orEmpty()) ?: 0L
        val endMs = (parseTime(inputTo.text?.toString().orEmpty()) ?: durationMs.takeIf { it > startMs } ?: 1_000L)
            .coerceAtLeast(startMs + 1L)
        if (metadataOnly) {
            val extension = FfmpegMediaPolicies.metadataRotationContainerExtension(input.name)
            val args = FfmpegMediaPolicies.metadataRotationCopyArguments(
                input.absolutePath,
                File("output.$extension").absolutePath,
                previewMetadataRotation,
                readDegrees()
            )
            FfmpegCommandPresenter.preview(status, args.asIterable())
            return
        }
        if (encoder == null) {
            FfmpegCommandPresenter.preview(
                status,
                listOf("-y", "-i", input.absolutePath, "-map", "0", "-c", "copy", File("output.mkv").absolutePath)
            )
            return
        }
        val requestedFilters = buildOrderedFilters()
        val hasVisualTransform = requestedFilters.isNotBlank() || currentSelectionCropFilter() != null
        val canUseParallel = parallelKeyframes.isChecked && startMs == 0L &&
            (durationMs <= 0L || endMs >= durationMs) && hasVisualTransform
        val commands = if (canUseParallel) {
            buildParallelCommandPreview(input, encoder, requestedFilters)
        } else {
            val intermediate = if (isMediaCodecEncoder(encoder)) File("output.mp4") else File("output.mkv")
            val main = buildFfmpegArguments(
                input, intermediate, readDegrees(), encoder, false, startMs, endMs,
                requestedFilters, selectedVideoQuality, previewVideoBitrate, previewMetadataRotation, previewGopSize
            )
            buildList {
                add(FfmpegCommandPresenter.PreviewCommand(main.asIterable()))
                if (isMediaCodecEncoder(encoder)) {
                    add(FfmpegCommandPresenter.PreviewCommand(rotationIntermediateRemuxPreview("mp4")))
                }
                finalRotationRemuxPreview("mkv", encoder.codecFamily == "hevc")?.let {
                    add(FfmpegCommandPresenter.PreviewCommand(it))
                }
            }
        }
        FfmpegCommandPresenter.preview(status, commands)
    }

    private fun buildParallelCommandPreview(
        input: File,
        encoder: FfmpegVideoEncoder,
        requestedFilters: String
    ): List<FfmpegCommandPresenter.PreviewCommand> {
        val defaultCount = Runtime.getRuntime().availableProcessors().minus(1).coerceAtLeast(1)
        val requestedCount = inputParallelSegments.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val targetCount = requestedCount ?: defaultCount
        val usableKeyframes = previewKeyframesMs.filter { it > 100L && (durationMs <= 0L || it < durationMs - 100L) }
        val splitPoints = if (usableKeyframes.size < targetCount - 1) {
            usableKeyframes.map { it / 1000.0 }
        } else {
            val used = mutableSetOf<Long>()
            (1 until targetCount).mapNotNull { index ->
                val target = durationMs / targetCount.toDouble() * index
                usableKeyframes.filter { it !in used }.minByOrNull { kotlin.math.abs(it - target) }?.also(used::add)?.div(1000.0)
            }
        }.sorted()
        val segmentCount = if (splitPoints.isNotEmpty()) splitPoints.size + 1 else targetCount
        val splitArgs = mutableListOf(
            "-y", "-noautorotate", "-display_rotation:v:0", "0", "-i", input.absolutePath,
            "-map", "0", "-c", "copy", "-f", "segment"
        )
        if (splitPoints.isNotEmpty()) {
            splitArgs += listOf("-segment_times", splitPoints.joinToString(",") { String.format(Locale.US, "%.3f", it) })
        } else {
            splitArgs += listOf("-segment_time", String.format(Locale.US, "%.1f", durationMs.coerceAtLeast(1L) / 1000.0 / targetCount))
        }
        splitArgs += listOf(
            "-reset_timestamps", "1", "-segment_format", "matroska", "-avoid_negative_ts", "make_zero",
            File("output_%05d.mkv").absolutePath
        )
        val filters = (FfmpegMediaPolicies.physicalRotationFilters(previewMetadataRotation) +
            requestedFilters.split(',').filter(String::isNotBlank) +
            listOfNotNull(currentSelectionCropFilter())).joinToString(",")
        val chunkExtension = if (isMediaCodecEncoder(encoder)) "mp4" else "mkv"
        val rotateArgs = buildSegmentRotationArguments(
            File("input.mkv"), File("output.$chunkExtension"), filters, encoder,
            selectedVideoQuality, previewVideoBitrate, previewGopSize
        )
        val result = mutableListOf(
            FfmpegCommandPresenter.PreviewCommand(splitArgs),
            FfmpegCommandPresenter.PreviewCommand(rotateArgs, segmentCount),
            FfmpegCommandPresenter.PreviewCommand(
                listOf(
                    "-y", "-f", "concat", "-safe", "0", "-i", File("input.txt").absolutePath,
                    "-map", "0", "-c", "copy", "-map_metadata", "0", "-map_chapters", "0",
                    "-avoid_negative_ts", "make_zero", File("output.mkv").absolutePath
                )
            )
        )
        finalRotationRemuxPreview("mkv", encoder.codecFamily == "hevc")?.let {
            result += FfmpegCommandPresenter.PreviewCommand(it)
        }
        return result
    }

    private fun rotationIntermediateRemuxPreview(inputExtension: String): List<String> = listOf(
        "-y", "-i", File("input.$inputExtension").absolutePath, "-map", "0", "-c", "copy",
        "-map_metadata", "0", "-map_chapters", "0", "-avoid_negative_ts", "make_zero", File("output.mkv").absolutePath
    )

    private fun finalRotationRemuxPreview(inputExtension: String, hevc: Boolean): List<String>? {
        val extension = FfmpegOutputRemuxer.originalVideoExtension(selectedName)
        return FfmpegOutputRemuxer.previewRemuxArguments(
            inputExtension = inputExtension,
            targetExtension = extension,
            isHevc = hevc,
            preserveInBandHevc = false,
            rotationDegrees = 0
        )
    }

    private fun showParallelSegmentsHelp() {
        val baseMessage = "Define quantos trechos serão criados e quantos o app tentará processar ao mesmo tempo. Valores altos podem consumir muita memória, aquecer o aparelho, atingir o limite do encoder ou travar a tarefa. Use apenas para testes."
        val advertisedLimit = selectedCodec?.let(FfmpegVideoEncoderRegistry::advertisedMaxInstances)
        val safeLimit = advertisedLimit?.minus(1)?.coerceAtLeast(1)
        if (metadataRotation.isChecked || !parallelKeyframes.isChecked || safeLimit == null) {
            showHelp(baseMessage)
            return
        }

        val warning = "\n\nO limite de seu dispositivo parece ser $safeLimit processos simultâneos."
        val message = SpannableString(baseMessage + warning).apply {
            setSpan(
                ForegroundColorSpan(Color.rgb(255, 90, 90)),
                baseMessage.length,
                length,
                SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showVideoQualityMenu() {
        if (selectedCodec == null || isProcessing) return
        PopupMenu(this, buttonVideoQuality).apply {
            FfmpegVideoQuality.entries.forEach { menu.add(it.menuLabel) }
            setOnMenuItemClickListener { item ->
                selectedVideoQuality = FfmpegVideoQuality.entries.first { it.menuLabel == item.title.toString() }
                updateVideoEncoderButton()
                true
            }
            show()
        }
    }

    private fun videoEncodingArguments(encoder: FfmpegVideoEncoder, quality: FfmpegVideoQuality, sourceBitrate: String): List<String> {
        val settings = encoder.encodingFor(quality, sourceBitrate)
        return settings.arguments + settings.targetBitrate.orEmpty().takeIf { it.isNotBlank() }
            ?.let { listOf("-b:v", it) }
            .orEmpty()
    }



    private fun buildFfmpegArguments(
        inputFile: File,
        outputFile: File,
        degrees: Int,
        encoder: FfmpegVideoEncoder,
        metadataOnly: Boolean,
        startMs: Long = 0L,
        endMs: Long = durationMs,
        filters: String = buildOrderedFilters(),
        quality: FfmpegVideoQuality = selectedVideoQuality,
        sourceBitrate: String? = null,
        sourceMetadataRotation: Int? = null,
        gopSize: Int? = null
    ): Array<String> {
        val hasTrim = startMs > 0L || endMs < durationMs
        val trimDurationMs = (endMs - startMs).coerceAtLeast(1L)
        if (FfmpegMediaPolicies.usesMetadataCopyCommand(metadataOnly)) {
            val currentMetadataDegrees = sourceMetadataRotation ?: detectCurrentMetadataRotation(inputFile)
            return FfmpegMediaPolicies.metadataRotationCopyArguments(
                inputPath = inputFile.absolutePath,
                outputPath = outputFile.absolutePath,
                currentCounterClockwise = currentMetadataDegrees,
                requestedClockwise = degrees
            )
        }

        val videoBitrate = sourceBitrate ?: detectVideoBitrate(inputFile)
        val sourceRotationFilters = FfmpegMediaPolicies.physicalRotationFilters(
            sourceMetadataRotation ?: detectCurrentMetadataRotation(inputFile)
        )
        val requestedFilters = filters.split(',').filter { it.isNotBlank() }
        val physicalFilters = (sourceRotationFilters + requestedFilters).joinToString(",")

        val args = mutableListOf("-y")
        if (hasTrim) args.addAll(listOf("-ss", formatFfmpegTime(startMs)))
        args.addAll(listOf("-noautorotate", "-display_rotation:v:0", "0", "-i", inputFile.absolutePath))
        if (hasTrim) args.addAll(listOf("-t", formatFfmpegTime(trimDurationMs)))
        // Recorte por seleção: entra DEPOIS dos filtros de giro/espelho, como no
        // Windows ("transpose=1,crop=200:100:5:5").
        val cropFilter = currentSelectionCropFilter()
        val outputFilters = listOfNotNull(physicalFilters.takeIf { it.isNotEmpty() }, cropFilter).joinToString(",")
        if (outputFilters.isNotEmpty()) {
            args.addAll(listOf("-vf", outputFilters))
        }
        val mp4Intermediate = outputFile.extension.equals("mp4", ignoreCase = true)
        if (mp4Intermediate) {
            args.addAll(listOf("-map", "0:v:0", "-map", "0:a?"))
            args.addAll(listOf("-c:a", "copy"))
        } else {
            args.addAll(listOf("-map", "0:v:0", "-map", "0:a?", "-map", "0:s?", "-map", "0:d?", "-map", "0:t?"))
            args.addAll(listOf("-c", "copy"))
        }
        args.addAll(videoEncodingArguments(encoder, quality, videoBitrate))
        if (isMediaCodecEncoder(encoder)) {
            args.addAll(listOf("-g", (gopSize ?: recommendedGopSize(inputFile)).toString()))
        }
        args.addAll(
            listOf(
                "-map_metadata", "0",
                "-map_chapters", "0",
                "-avoid_negative_ts", "make_zero"
            )
        )
        if (outputFile.extension.equals("ts", ignoreCase = true)) {
            args.addAll(listOf("-mpegts_flags", "+resend_headers", "-f", "mpegts"))
        }
        args.add(outputFile.absolutePath)
        return args.toTypedArray()
    }

    private fun isMediaCodecEncoder(encoder: FfmpegVideoEncoder): Boolean =
        encoder.ffmpegName.endsWith("_mediacodec")

    private fun rotationEncodingOutput(finalOutput: File, encoder: FfmpegVideoEncoder): File {
        if (!isMediaCodecEncoder(encoder)) return finalOutput
        // Nao usar MPEG-TS aqui: o muxer rejeita de forma intermitente
        // pacotes MediaCodec sem start code Annex-B. O muxer MP4 aceita
        // AVCC/HVCC e o arquivo e remuxado para MKV logo depois do encode.
        return File(cacheDir, "rotate_encoded_${System.currentTimeMillis()}.mp4")
    }

    private fun remuxRotationOutput(
        encodedOutput: File,
        finalOutput: File,
        tracker: FfmpegTaskTracker,
        expectedDurationMs: Long
    ): FFmpegSession {
        return executeFfmpegWithProgress(
            arrayOf(
                "-y", "-i", encodedOutput.absolutePath,
                "-map", "0", "-c", "copy",
                "-map_metadata", "0", "-map_chapters", "0",
                "-avoid_negative_ts", "make_zero", finalOutput.absolutePath
            ),
            tracker,
            expectedDurationMs
        )
    }

    private fun applyPreviewTransform() {
        keepPreviewFrameFilled()
        if (videoPreview.width == 0 || videoPreview.height == 0 || videoWidth <= 0 || videoHeight <= 0) return
        val frameWidth = videoPreview.width.toFloat()
        val frameHeight = videoPreview.height.toFloat()
        val centerX = frameWidth / 2f
        val centerY = frameHeight / 2f
        val rotated = isQuarterTurn()
        val boundingWidth = if (rotated) videoHeight else videoWidth
        val boundingHeight = if (rotated) videoWidth else videoHeight
        val fitScale = minOf(frameWidth / boundingWidth.toFloat(), frameHeight / boundingHeight.toFloat())
        val fittedWidth = videoWidth * fitScale
        val fittedHeight = videoHeight * fitScale
        // Zoom/deslocamento do palco (mesma matemática do Cortar, por cima da
        // rotação): o quadro ampliado é posicionado pelo viewRect do palco e
        // nunca deixa aparecer fundo.
        val zoom = previewOverlay.viewportZoom()
        val (drawnWidth, drawnHeight, _) = FfmpegPreviewSelection.drawnSize(
            videoPreview.width, videoPreview.height, zoom
        )
        val (originX, originY) = FfmpegPreviewSelection.viewRect(
            videoPreview.width, videoPreview.height, drawnWidth, drawnHeight,
            previewOverlay.viewportOffsetX(), previewOverlay.viewportOffsetY()
        )
        val matrix = Matrix()
        matrix.postScale(
            (fittedWidth * zoom.toFloat()) / frameWidth,
            (fittedHeight * zoom.toFloat()) / frameHeight,
            centerX,
            centerY
        )
        for (operation in transformOrder) {
            when (operation) {
                TransformOp.ROTATE -> {
                    val degrees = readDegrees()
                    if (degrees != 0) matrix.postRotate(degrees.toFloat(), centerX, centerY)
                }
                TransformOp.HFLIP -> {
                    if (!metadataRotation.isChecked && flipHorizontal.isChecked) {
                        matrix.postScale(-1f, 1f, centerX, centerY)
                    }
                }
                TransformOp.VFLIP -> {
                    if (!metadataRotation.isChecked && flipVertical.isChecked) {
                        matrix.postScale(1f, -1f, centerX, centerY)
                    }
                }
            }
        }
        // Posiciona o quadro ampliado no retângulo do palco (zero quando 1x).
        matrix.postTranslate(
            originX + drawnWidth / 2f - centerX,
            originY + drawnHeight / 2f - centerY
        )
        videoPreview.setTransform(matrix)
        videoPreview.invalidate()
        // O recorte trabalha sobre a mídia COMO ELA É EXIBIDA (dimensões
        // trocadas no giro de 90°), igual ao palco do Windows.
        previewOverlay.setMediaSize(displayWidth(), displayHeight(), resetSelection = false)
        applyPreviewFrameAspect(displayWidth(), displayHeight())
        syncSelectionFilters()
    }

    private fun isQuarterTurn(): Boolean =
        transformOrder.contains(TransformOp.ROTATE) && (readDegrees() == 90 || readDegrees() == -90)

    /** Largura da mídia como é exibida (trocada no giro de 90°). */
    private fun displayWidth(): Int = if (isQuarterTurn()) videoHeight else videoWidth

    /** Altura da mídia como é exibida (trocada no giro de 90°). */
    private fun displayHeight(): Int = if (isQuarterTurn()) videoWidth else videoHeight

    /** Dá ao quadro do player a proporção da mídia exibida (palco do Windows). */
    private fun applyPreviewFrameAspect(mediaWidth: Int, mediaHeight: Int) {
        if (mediaWidth <= 0 || mediaHeight <= 0) return
        val widthPx = previewFrame.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val heightPx = (widthPx.toDouble() / (mediaWidth.toDouble() / mediaHeight.toDouble()))
            .toInt()
            .coerceIn(
                (120 * resources.displayMetrics.density).toInt(),
                (620 * resources.displayMetrics.density).toInt()
            )
        if (previewFrame.layoutParams.height != heightPx) {
            previewFrame.layoutParams = previewFrame.layoutParams.apply { height = heightPx }
        }
    }

    /** A seleção continua sobre os MESMOS pixels quando o giro/espelho muda. */
    private fun syncSelectionFilters() {
        val current = buildOrderedFilters()
        if (current == selectionFilters) return
        val previous = selectionFilters
        selectionFilters = current
        if (previewSelection != null) {
            previewOverlay.reexpressSelection(previous, current)
        }
    }

    private fun onSelectionChangedForRotate() {
        val hasSelection = previewSelection != null
        if (hasSelection && metadataRotation.isChecked) {
            // Seleção de área não combina com o modo por metadados: o quadro
            // precisa ser recodificado para o recorte.
            metadataRotation.isChecked = false
        }
        metadataRotation.isEnabled = !hasSelection
        metadataRotation.alpha = if (hasSelection) 0.42f else 1f
        updateVideoEncoderButton()
    }

    /** Menu da seleção de área (equivalente ao botão direito do Windows). */
    private fun showSelectionMenu() {
        if (previewSelection == null) return
        AlertDialog.Builder(this)
            .setTitle("Seleção de área")
            .setItems(arrayOf("Desfazer seleção")) { _, _ -> previewOverlay.clearSelection() }
            .show()
    }

    /** Confirmação da seleção antes de Executar (texto literal do Windows). */
    private fun showSelectionConfirmation(crop: IntArray) {
        val metadataOnly = metadataRotation.isChecked
        val message = buildString {
            append("Será salvo apenas o que está DENTRO da seleção: ${crop[2]} x ${crop[3]} pixels, ")
            append("a partir de (${crop[0]}, ${crop[1]}).\nO restante do quadro será descartado.\n\n")
            if (metadataOnly) {
                append("O modo por metadados será trocado pelo ${FfmpegCutModes.REENCODE}: ")
                append("o quadro precisa ser recodificado para o recorte.")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Usar seleção de área")
            .setMessage(message)
            .setPositiveButton("OK") { _, _ ->
                if (metadataRotation.isChecked) {
                    metadataRotation.isChecked = false
                    updateMetadataModeState()
                }
                rotateSelectedVideo(containerRemapConfirmed = true)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun buildOrderedFilters(): String {
        val filters = mutableListOf<String>()
        for (operation in transformOrder) {
            when (operation) {
                TransformOp.ROTATE -> {
                    when (readDegrees()) {
                        -90 -> filters.add("transpose=2")
                        90 -> filters.add("transpose=1")
                        180 -> filters.addAll(listOf("hflip", "vflip"))
                    }
                }
                TransformOp.HFLIP -> {
                    if (flipHorizontal.isChecked) filters.add("hflip")
                }
                TransformOp.VFLIP -> {
                    if (flipVertical.isChecked) filters.add("vflip")
                }
            }
        }
        return filters.joinToString(",")
    }

    private fun detectVideoBitrate(inputFile: File): String {
        return try {
            val session = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-i", inputFile.absolutePath))
            val logs = session.allLogsAsString.orEmpty()
            parseBitrateFromText(logs.lines().firstOrNull { it.contains("Video:", ignoreCase = true) }.orEmpty())
                ?: parseBitrateFromText(logs)
                ?: FALLBACK_VIDEO_BITRATE
        } catch (e: Throwable) {
            Log.w(TAG, "Could not detect video bitrate", e)
            FALLBACK_VIDEO_BITRATE
        }
    }

    private fun parseBitrateFromText(text: String): String? {
        val match = Regex("""(\d+(?:\.\d+)?)\s*kb/s""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val kbps = match.groupValues[1].toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
        return "${kbps.toInt().coerceAtLeast(1)}k"
    }

    private fun keepPreviewFrameFilled() {
        val params = videoPreview.layoutParams as android.widget.FrameLayout.LayoutParams
        if (params.width != android.widget.FrameLayout.LayoutParams.MATCH_PARENT ||
            params.height != android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ) {
            params.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            params.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            params.gravity = android.view.Gravity.CENTER
            videoPreview.layoutParams = params
        }
    }

    private fun updateMetadataModeState(refreshPreview: Boolean = true) {
        val metadataOnly = metadataRotation.isChecked
        if (metadataOnly && !metadataModeWasActive) {
            savedFlipHorizontal = flipHorizontal.isChecked
            savedFlipVertical = flipVertical.isChecked
            savedTrimStartMs = timeline.getStartMs()
            savedTrimEndMs = timeline.getEndMs()
            flipHorizontal.isChecked = false
            flipVertical.isChecked = false
            transformOrder.remove(TransformOp.HFLIP)
            transformOrder.remove(TransformOp.VFLIP)
        } else if (!metadataOnly && metadataModeWasActive) {
            flipHorizontal.isChecked = savedFlipHorizontal
            flipVertical.isChecked = savedFlipVertical
            val restoreStart = savedTrimStartMs
            val restoreEnd = savedTrimEndMs
            if (restoreStart != null && restoreEnd != null && restoreEnd > restoreStart) {
                timeline.setStart(restoreStart)
                timeline.setEnd(restoreEnd)
                updateTimeFields(restoreStart, restoreEnd)
            }
            savedTrimStartMs = null
            savedTrimEndMs = null
        }
        metadataModeWasActive = metadataOnly
        flipHorizontal.isEnabled = !metadataOnly
        flipVertical.isEnabled = !metadataOnly
        parallelKeyframes.isEnabled = !metadataOnly
        val alpha = if (metadataOnly) 0.42f else 1f
        flipHorizontal.alpha = alpha
        flipVertical.alpha = alpha
        parallelKeyframes.alpha = alpha
        parallelSegmentsContainer.visibility = if (!metadataOnly && parallelKeyframes.isChecked) View.VISIBLE else View.GONE
        inputParallelSegments.isEnabled = !metadataOnly && parallelKeyframes.isChecked
        inputParallelSegments.alpha = if (inputParallelSegments.isEnabled) 1f else 0.42f
        updateVideoEncoderButton(refreshPreview)

        timeline.setRangeMarkersVisible(!metadataOnly)
        if (metadataOnly && durationMs > 0L) {
            timeline.setStart(0L)
            timeline.setEnd(durationMs)
            updateTimeFields(0L, durationMs)
        }
        val trimEnabled = !metadataOnly
        listOf(inputFrom, inputTo, buttonFromPrev, buttonFromNext, buttonToPrev, buttonToNext).forEach {
            it.isEnabled = trimEnabled
            it.alpha = if (trimEnabled) 1f else 0.42f
        }

    }

    private fun detectCurrentMetadataRotation(inputFile: File): Int {
        return try {
            val session = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-i", inputFile.absolutePath))
            val logs = session.allLogsAsString.orEmpty()
            parseDisplayRotation(logs) ?: 0
        } catch (e: Throwable) {
            Log.w(TAG, "Could not detect current metadata rotation", e)
            0
        }
    }

    private fun currentSelectionCropFilter(): String? =
        previewSelection
            ?.let { FfmpegPreviewSelection.cropPixels(it, displayWidth(), displayHeight()) }
            ?.let { FfmpegPreviewSelection.cropFilter(it) }

    private fun parseDisplayRotation(logs: String): Int? =
        FfmpegMediaPolicies.parseDisplayRotation(logs)

    private fun readDegrees(): Int {
        return when (rotationOptions.checkedRadioButtonId) {
            R.id.rotate_minus_90 -> -90
            R.id.rotate_0 -> 0
            R.id.rotate_90 -> 90
            R.id.rotate_180 -> 180
            else -> 0
        }
    }

    private fun setRotateEnabled(enabled: Boolean) {
        if (isProcessing) return
        buttonRotate.alpha = if (enabled) 1f else 0.45f
        buttonRotate.isClickable = enabled
        buttonRotate.isFocusable = enabled
    }

    private fun showHelp(message: String) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun setProcessing(processing: Boolean) {
        isProcessing = processing
        progress.visibility = if (processing) View.VISIBLE else View.GONE
        buttonRotate.isEnabled = true
        buttonRotate.isClickable = true
        buttonRotate.isFocusable = true
        buttonRotate.alpha = 1f
        if (processing) {
            // Invalida a analise assincrona de preview em voo: ela nao deve
            // substituir o historico da execucao quando terminar depois do run.
            previewAnalysisGeneration++
            buttonRotate.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
            buttonRotate.setBackgroundResource(R.drawable.ffmpeg_outline_red_button_bg)
            buttonRotate.contentDescription = "Cancelar"
            status.text = ""
        } else {
            currentSessionId = null
            buttonRotate.setImageResource(R.drawable.ic_ffmpeg_rotate_video)
            buttonRotate.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
            buttonRotate.contentDescription = "Girar vídeo"
            setRotateEnabled(selectedUri != null)
        }
        metadataRotation.isEnabled = !processing
        flipHorizontal.isEnabled = !processing
        flipVertical.isEnabled = !processing
        parallelKeyframes.isEnabled = !processing
        inputParallelSegments.isEnabled = !processing
        buttonVideoEncoder.isEnabled = !processing
        buttonVideoQuality.isEnabled = !processing
        timeline.isEnabled = !processing
        buttonPlayPause.isEnabled = !processing
        buttonSpeedDown.isEnabled = !processing
        buttonSpeedUp.isEnabled = !processing
        buttonSelectOutputFolder.isEnabled = !processing
        findViewById<View>(R.id.button_select_video).isEnabled = !processing
        inputFrom.isEnabled = !processing
        inputTo.isEnabled = !processing
        buttonFromPrev.isEnabled = !processing
        buttonFromNext.isEnabled = !processing
        buttonToPrev.isEnabled = !processing
        buttonToNext.isEnabled = !processing
        for (i in 0 until rotationOptions.childCount) {
            rotationOptions.getChildAt(i).isEnabled = !processing
        }
        updateVideoEncoderButton(refreshPreview = false)
        if (!processing) updateMetadataModeState(refreshPreview = false)
    }

    private fun cancelRotation() {
        recovery.cancel()
        status.text = "Cancelando..."
        if (parallelProcessing) {
            FFmpegKit.cancel()
        } else {
            currentSessionId?.let { FFmpegKit.cancel(it) } ?: FFmpegKit.cancel()
        }
    }

    private fun clearOutputResult() {
        lastOutputUri = null
        tempOutputFiles.forEach { it.delete() }
        tempOutputFiles.clear()
        outputFileName.text = ""
        outputFileName.visibility = View.GONE
        outputActions.visibility = View.GONE
        outputStats.visibility = View.GONE
    }

    private fun saveTempOutputsToUri(treeUri: Uri) {
        val destDir = DocumentFile.fromTreeUri(this, treeUri)
        if (destDir == null || !destDir.isDirectory) {
            status.text = "Erro: pasta de destino inválida."
            return
        }

        val filesToSave = tempOutputFiles.filter { it.exists() && it.length() > 0L }
        if (filesToSave.isEmpty()) {
            status.text = "Não encontrei o arquivo processado para salvar."
            return
        }

        isSaving = true
        buttonSaveToFolder.isEnabled = false
        buttonSaveToFolder.alpha = 0.45f
        status.text = "Salvando arquivo grande... 0%"

        Thread {
            var savedCount = 0
            var lastSavedUri: Uri? = null
            var lastSavedName = ""
            var failure: Throwable? = null

            for (tempFile in filesToSave) {
                val outputName = pendingOutputName(tempFile)
                var document: DocumentFile? = null
                try {
                    val targetName = FfmpegMediaPolicies.uniqueOutputName(outputName) { candidate ->
                        destDir.findFile(candidate) != null
                    }
                    document = destDir.createFile(FfmpegMediaPolicies.videoMimeForName(targetName), targetName)
                        ?: throw IllegalStateException("não consegui criar o arquivo de destino")
                    val copied = copyLargeFileToDocument(tempFile, document, outputName)
                    val expected = tempFile.length()
                    if (copied != expected) {
                        throw IllegalStateException("cópia incompleta: ${formatBytes(copied)} de ${formatBytes(expected)}")
                    }
                    savedCount++
                    lastSavedUri = document.uri
                    lastSavedName = document.name ?: outputName
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to save file $outputName to selected folder", e)
                    try {
                        document?.delete()
                    } catch (_: Throwable) {
                    }
                    failure = e
                    break
                }
            }

            runOnUiThread {
                isSaving = false
                buttonSaveToFolder.isEnabled = true
                buttonSaveToFolder.alpha = 1f
                if (failure == null && savedCount == filesToSave.size) {
                    recovery.saved()
                    finalOutputDirUri = treeUri
                    lastOutputUri = lastSavedUri
                    lastOutputName = lastSavedName

                    val folderName = destDir.name ?: "Pasta selecionada"
                    status.text = "Arquivo(s) salvo(s) na pasta \"$folderName\""
                    outputFileName.text = lastSavedName
                    outputFileName.visibility = View.VISIBLE

                    buttonSaveToFolder.visibility = View.GONE
                    buttonOutputFolder.visibility = View.VISIBLE
                    buttonOutputShare.visibility = View.VISIBLE
                    filesToSave.forEach { it.delete() }
                    tempOutputFiles.removeAll(filesToSave.toSet())

                    rotateScroll.post { rotateScroll.smoothScrollTo(0, outputFileName.bottom) }
                } else {
                    status.text = "Erro ao salvar. Arquivo parcial removido. ${failure?.message.orEmpty()}".trim()
                }
            }
        }.start()
    }

    private fun pendingOutputName(tempFile: File): String {
        if (tempOutputFiles.size == 1 && lastOutputName.isNotBlank()) return lastOutputName
        return tempFile.name.substringAfter('_')
    }

    private fun copyLargeFileToDocument(source: File, document: DocumentFile, outputName: String): Long {
        val total = source.length().coerceAtLeast(1L)
        var copied = 0L
        var lastUiUpdate = 0L
        val buffer = ByteArray(1024 * 1024)
        val output = contentResolver.openOutputStream(document.uri, "w")
            ?: throw IllegalStateException("não consegui abrir o arquivo de destino")
        output.use { out ->
            source.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    copied += read.toLong()
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiUpdate >= 500L || copied == total) {
                        lastUiUpdate = now
                        val percent = ((copied * 100L) / total).coerceIn(0L, 100L)
                        runOnUiThread {
                            status.text = "Salvando \"$outputName\"... $percent% (${formatBytes(copied)} / ${formatBytes(total)})"
                        }
                    }
                }
            }
            out.flush()
            if (out is FileOutputStream) {
                try {
                    out.fd.sync()
                } catch (_: Throwable) {
                }
            }
        }
        return copied
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        return if (unitIndex == 0) {
            "${bytes} B"
        } else {
            String.format(Locale.US, "%.1f %s", value, units[unitIndex])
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
        } catch (_: Exception) {
            val dlIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            try {
                startActivity(dlIntent)
            } catch (_: Exception) {
                Toast.makeText(this, "Não consegui abrir a pasta.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareOutputFile() {
        val uri = lastOutputUri ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = FfmpegMediaPolicies.videoMimeForName(lastOutputName)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Compartilhar arquivo"))
        } catch (e: Exception) {
            Log.w(TAG, "Could not share output file", e)
            Toast.makeText(this, "Não consegui compartilhar o arquivo.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatFfmpegTime(valueMs: Long): String =
        String.format(Locale.US, "%.3f", valueMs.coerceAtLeast(0L) / 1000.0)

    private fun parseTime(value: String): Long? {
        val parts = value.trim().split(":")
        if (parts.isEmpty() || parts.size > 3) return null
        val seconds = parts.lastOrNull()?.replace(",", ".")?.toDoubleOrNull() ?: return null
        val minutes = parts.getOrNull(parts.size - 2)?.toLongOrNull() ?: 0L
        val hours = parts.getOrNull(parts.size - 3)?.toLongOrNull() ?: 0L
        return ((hours * 3600 + minutes * 60) * 1000 + seconds * 1000).toLong()
    }

    private fun updateTimeFields(startMs: Long, endMs: Long) {
        syncingTimeFields = true
        inputFrom.setText(formatTime(startMs))
        inputTo.setText(formatTime(endMs))
        syncingTimeFields = false
    }

    private fun timeFieldWatcher(update: (Long) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            if (syncingTimeFields) return
            val value = parseTime(s?.toString().orEmpty()) ?: return
            update(value.coerceIn(0L, durationMs))
        }
    }

    private fun adjustTimelineBound(isStart: Boolean, direction: Int) {
        val currentMs = if (isStart) timeline.getStartMs() else timeline.getEndMs()
        val seconds = currentMs / 1000.0
        val nextSeconds = if (direction > 0) kotlin.math.floor(seconds + 1.001)
            else kotlin.math.ceil(seconds - 1.001)
        val nextMs = (nextSeconds * 1000.0).toLong().coerceIn(0L, durationMs)
        if (isStart) {
            timeline.setStart(nextMs.coerceAtMost(timeline.getEndMs()), true)
        } else {
            timeline.setEnd(nextMs.coerceAtLeast(timeline.getStartMs()), true)
        }
    }

    private fun togglePlayback() {
        if (!previewSeeker.isReady) return
        val player = previewPlayer ?: return
        if (player.isPlaying || playWhenSeekCompletes) {
            playWhenSeekCompletes = false
            previewSeeker.cancelPending()
            player.pause()
            setPlaybackButtonPlaying(false)
            return
        }
        val startMs = timeline.getStartMs()
        val endMs = timeline.getEndMs()
        val position = if (previewSeeker.isSeeking) timeline.getCurrentMs() else player.currentPosition.toLong()
        val target = if (position !in startMs until endMs) startMs else position
        if (!previewSeeker.isSeeking && position in startMs until endMs) {
            startPreviewPlayback()
            return
        }
        playWhenSeekCompletes = true
        previewSeeker.request(target, immediate = true)
    }

    private fun startPreviewPlayback() {
        val player = previewPlayer ?: return
        player.start()
        applyPlaybackSpeed()
        setPlaybackButtonPlaying(player.isPlaying)
        syncPlaybackButtonSoon()
    }

    private fun setPlaybackButtonPlaying(isPlaying: Boolean) {
        buttonPlayPause.setImageResource(if (isPlaying) R.drawable.ic_ffmpeg_pause else R.drawable.ic_ffmpeg_play)
        buttonPlayPause.contentDescription = if (isPlaying) "Pausar" else "Reproduzir"
    }

    private fun syncPlaybackButtonSoon() {
        handler.postDelayed({
            setPlaybackButtonPlaying(previewSeeker.isReady && previewPlayer?.isPlaying == true)
        }, 180L)
    }

    private fun seekPreview(positionMs: Long) {
        val safePosition = positionMs.coerceIn(0L, durationMs).coerceAtMost(Int.MAX_VALUE.toLong())
        previewSeeker.request(safePosition)
    }

    private fun changePlaybackSpeed(direction: Int) {
        val currentIndex = speedSteps.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.01f }
        val safeIndex = if (currentIndex >= 0) currentIndex else speedSteps.indexOfFirst { it == 1f }
        playbackSpeed = speedSteps[(safeIndex + direction).coerceIn(0, speedSteps.lastIndex)]
        applyPlaybackSpeed()
        updateSpeedButton()
    }

    private fun applyPlaybackSpeed() {
        if (!previewSeeker.isReady) return
        val player = previewPlayer ?: return
        try {
            val playing = player.isPlaying
            player.playbackParams = player.playbackParams.setSpeed(playbackSpeed)
            if (!playing) player.pause()
        } catch (e: Exception) {
            Log.w(TAG, "Could not change playback speed", e)
            playbackSpeed = 1f
            updateSpeedButton()
        }
    }

    private fun updateSpeedButton() {
        val label = when (playbackSpeed) {
            0.25f -> "0,25x"
            0.5f -> "0,5x"
            1f -> "1x"
            2f -> "2x"
            else -> String.format(Locale("pt", "BR"), "%.2fx", playbackSpeed)
        }
        playbackSpeedLabel.text = label
        buttonSpeedDown.alpha = if (playbackSpeed <= speedSteps.first()) 0.35f else 1f
        buttonSpeedUp.alpha = if (playbackSpeed >= speedSteps.last()) 0.35f else 1f
    }

    private fun copyUriToCache(uri: Uri, displayName: String): File {
        recovery.input(uri,displayName) { target ->
            contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output ->
                val buffer=ByteArray(1 shl 20)
                while(true) { if (Thread.currentThread().isInterrupted) throw InterruptedException("Operação cancelada.");val count=input.read(buffer);if(count<0)break;output.write(buffer,0,count) }
            } } ?: error("Não consegui abrir $displayName")
        }?.let { return it }

        val extension = displayName.substringAfterLast('.', "mp4")
        val inputFile = File(cacheDir, "rotate_input_${System.currentTimeMillis()}.$extension")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(inputFile).use { output -> input.copyTo(output) }
        }
        return inputFile
    }

    private fun buildOutputName(name: String, metadataOnly: Boolean): String {
        val base = name.substringBeforeLast('.', name).ifBlank { "video" }
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
        val extension = if (metadataOnly) FfmpegMediaPolicies.metadataRotationContainerExtension(name) else "mkv"
        return "${base}_girado.$extension"
    }

    private fun sigOutputDir(): File {
        return File(File(Environment.getExternalStorageDirectory(), SIG_OUTPUT_FOLDER), currentOutputDateFolder())
    }

    private fun currentOutputDateFolder(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun openOutputFile() {
        val uri = lastOutputUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, FfmpegMediaPolicies.videoMimeForName(lastOutputName))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Não encontrei um app para abrir o vídeo.", Toast.LENGTH_SHORT).show()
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

    private data class RotationExecutionResult(
        val success: Boolean,
        val cancelled: Boolean,
        val failureMessage: String,
        val encoderInfo: String
    )

    companion object {
        private const val REQUEST_PICK_VIDEO = 4301
        private const val REQUEST_CHOOSE_OUTPUT_DIR = 4302
        private const val REQUEST_CHOOSE_PRE_OUTPUT_DIR = 4303
        private const val SIG_OUTPUT_FOLDER = "SIG"
        private const val FALLBACK_VIDEO_BITRATE = "15M"
        private const val DEFAULT_VIDEO_CODEC_FAMILY = "h264"
        private const val TAG = "FfmpegRotateVideo"
        private const val ROTATE_PREFS = "ffmpeg_rotate_preferences"
        private const val PREF_METADATA_ROTATION = "metadata_rotation"
        private val PROGRESS_OUT_TIME_REGEX = Regex("out_time=([0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]+)?)")
    }

    private enum class TransformOp {
        ROTATE,
        HFLIP,
        VFLIP
    }
}
