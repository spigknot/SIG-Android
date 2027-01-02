package br.gov.sp.pcsp.launcher

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.ScrollingMovementMethod
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.Gravity
import android.view.MotionEvent
import android.widget.EditText
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import br.gov.sp.pcsp.launcher.livestream.LiveServerLiveSession
import br.gov.sp.pcsp.launcher.livestream.LiveServerPhase
import br.gov.sp.pcsp.launcher.livestream.LiveServerUpload
import br.gov.sp.pcsp.launcher.livestream.LiveServerUploadKind
import br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult
import br.gov.sp.pcsp.launcher.livestream.LiveServerSpeechProbe
import br.gov.sp.pcsp.launcher.livestream.LiveServerSpeechVerdict
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.pow
import kotlin.random.Random

/** Captura local ao vivo com aquisição protegida: falha ao criar/iniciar o gravador fecha o produtor. */
internal fun runLocalLiveAudioLoop(
    session: LocalAsrLive,
    createRecorder: () -> AudioRecord,
    isActive: () -> Boolean,
    isPaused: () -> Boolean,
    onRejected: () -> Unit,
    onFailure: (Exception) -> Unit,
    onRecorderReleased: (AudioRecord?) -> Unit = {},
    onAccepted: (ShortArray) -> Unit = {}
) {
    var recorder: AudioRecord? = null
    try {
        val activeRecorder = createRecorder().also { recorder = it }
        activeRecorder.startRecording()
        val buffer = ShortArray(1600)
        while (isActive()) {
            val read = activeRecorder.read(buffer, 0, buffer.size)
            if (read > 0) {
                val chunk = buffer.copyOf(read)
                val stored = session.offer(chunk)
                if (stored) onAccepted(chunk)
                if (!stored && !isPaused() && isActive()) {
                    onRejected()
                    break
                }
            } else if (read < 0 && isActive()) {
                throw IOException("Falha de leitura do microfone: $read")
            }
        }
    } catch (error: Exception) {
        if (isActive()) {
            session.producerFailed(error)
            onFailure(error)
        }
    } finally {
        recorder?.let { activeRecorder ->
            runCatching { activeRecorder.stop() }
            activeRecorder.release()
        }
        onRecorderReleased(recorder)
        session.producerClose()
    }
}

/** HOTSPOT: UI e orquestracao da transcricao remota (REST) e ao vivo (WebSocket).
 *
 * Ferramentas Transcricao e Ocorrencia na mesma Activity (EXTRA_MODE). Regra
 * testavel mora nos seams: SttRequestBuilders, SttResponseParsers,
 * SttLanguageSettings, SttDiarization, AssemblyAiAsyncFlow,
 * LiveDiagnosticContext e TranscriptionReport. Mudanca aqui exige o gate
 * completo (ver AGENTS.md).
 */

class RemoteSttActivity : AppCompatActivity() {

    private lateinit var serverScroll: ScrollView
    private var previewFrame: View? = null
    private var videoPreview: TextureView? = null
    private var audioWaveform: FfmpegWaveformView? = null
    private var playbackControls: View? = null
    private var timelineFrame: View? = null
    private var timeline: FfmpegRangeSlider? = null
    private var playbackSpeedLabel: TextView? = null
    private var currentTime: TextView? = null
    private var timeFields: View? = null
    private var inputFrom: EditText? = null
    private var inputTo: EditText? = null
    private var prepareModeButtons: View? = null
    private var vadModeRow: View? = null
    private var buttonVadMode: TextView? = null
    private var buttonVadLevel: TextView? = null
    private var batchOptionsRow: View? = null
    private var checkboxOnlyConvert: CheckBox? = null
    private var checkboxOnlyVad: CheckBox? = null
    private var checkboxSendZip: CheckBox? = null
    private var buttonZipLevel: TextView? = null
    private var videoPrepareWarning: TextView? = null
    private var buttonCompactFiles: TextView? = null
    private var buttonPrepareHelp: TextView? = null
    private var buttonReadyFiles: TextView? = null
    private var buttonOriginalFiles: TextView? = null
    private lateinit var advancedModel: TextView
    private var buttonGrokRateLimitHelp: TextView? = null
    private var buttonGeminiRateLimitHelp: TextView? = null
    private var selectedFile: TextView? = null
    private var selectedListBox: View? = null
    private var selectedList: TextView? = null
    private var terminalText: TextView? = null
    private var buttonSelectOutputFolder: ImageButton? = null
    private var arrowInputOutput: View? = null
    private var buttonPlayPause: ImageButton? = null
    private var buttonSpeedDown: ImageButton? = null
    private var buttonSpeedUp: ImageButton? = null
    private var buttonTranscribe: ImageButton? = null
    private var progress: ProgressBar? = null
    private lateinit var status: TextView
    private var outputFileName: TextView? = null
    private var outputActions: View? = null
    private var buttonSaveToFolder: ImageButton? = null
    private var buttonOutputExport: ImageButton? = null
    private var buttonOutputFolder: ImageButton? = null
    private var buttonCopyTranscript: ImageButton? = null
    private lateinit var liveTranscriptTextView: EditText
    private var historyTextView: EditText? = null
    private var statementTextView: EditText? = null
    private lateinit var liveAiProgress: TextView
    private var livePostActions: View? = null
    private var historyOutputContainer: View? = null
    private var historyClipboardActions: View? = null
    private var historyPostActions: View? = null
    private var statementOutputContainer: View? = null
    private var statementClipboardActions: View? = null
    private var buttonHistory: TextView? = null
    private var buttonPersonSelector: TextView? = null
    private var buttonStatement: TextView? = null
    private var buttonPasteTranscript: View? = null
    private var buttonCopyLiveTranscript: View? = null
    private var buttonPasteHistory: View? = null
    private var buttonCopyHistory: View? = null
    private var buttonPasteStatement: View? = null
    private var buttonCopyStatement: View? = null
    private var buttonRecoverTranscript: ImageButton? = null
    private var buttonClearTranscript: TextView? = null
    private var buttonClearHistory: TextView? = null
    private var buttonClearStatement: TextView? = null
    private var buttonShareLiveTranscript: ImageButton? = null
    private var buttonShareHistory: ImageButton? = null
    private var buttonShareStatement: ImageButton? = null
    private var liveTranscriptClipboardActions: View? = null
    private lateinit var serverGate: View
    private lateinit var sourceBar: View
    private lateinit var serverGateStatus: TextView
    private lateinit var buttonPingServer: ImageButton
    private lateinit var ipInputs: List<EditText>
    private lateinit var recordingPanel: View
    private var buttonRecordingAction: ImageButton? = null
    private var buttonLiveMicTest: ImageButton? = null
    private var buttonLiveMicStop: ImageButton? = null
    private var recordingTimer: TextView? = null
    private var buttonSaveRecording: ImageButton? = null
    private var inputLiveInterval: TextView? = null
    private var buttonLiveIntervalMinus: TextView? = null
    private var buttonLiveIntervalPlus: TextView? = null
    private lateinit var buttonLiveLanguage: TextView
    private lateinit var grokDiarizeRow: View
    private lateinit var checkboxLiveDiarize: CheckBox
    private var checkboxGeminiTimestamps: CheckBox? = null

    /** "Tempos por palavra" da Ocorrência: só existe no motor Nemotron. */
    private var checkboxLiveTimestamps: CheckBox? = null
    @Volatile private var serverModelCall: Call? = null
    private val serverProbeGeneration = AtomicLong()
    private var serverModelCheckedAt = 0L
    private lateinit var buttonLiveDiarizeHelp: TextView
    private lateinit var buttonLiveDiarizeRealtimeHelp: TextView
    private lateinit var buttonLiveKeywords: TextView
    private lateinit var buttonLiveKeywordsHelp: TextView

    private val selectedItems = mutableListOf<MediaItem>()
    private val tempOutputFiles = mutableListOf<File>()
    private val outputItems = mutableListOf<OutputItem>()
    private val handler = Handler(Looper.getMainLooper())
    private val speedSteps = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f)
    private val client = AcceptanceSeams.httpClient(
        OkHttpClient.Builder()
            .connectTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS),
    ).build()
    // Client da transcrição DEFINITIVA (áudio integral no fim do live): com
    // timeout finito — sem isso, um servidor que não responde trava a
    // finalização para sempre e deixa o microfone inutilizável.
    private val finalizationClient = client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
    private val grokWebSocketClient = client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var grokBatchMetrics = GrokSttRequestPolicy.Metrics()
    private val grokBatchClient = GrokSttHttpClient.create(
        client, checkCancelled = { ensureNotCancelled() }, metrics = { grokBatchMetrics },
    )

    private var previewPlayer: MediaPlayer? = null
    private var audioPlayer: MediaPlayer? = null
    private var previewSurface: Surface? = null
    private var durationMs = 1L
    private var videoWidth = 0
    private var videoHeight = 0
    private var playbackSpeed = 1f
    private var syncingFields = false
    private var isProcessing = false
    @Volatile private var cancelRequested = false
    private val currentCalls = Collections.synchronizedSet(mutableSetOf<Call>())
    private var currentFfmpegSessionId: Long? = null
    private var preSelectedOutputDirUri: Uri? = null
    private var finalOutputDirUri: Uri? = null
    private var lastSession: OutputSession? = null
    private var lastTranscriptionResults: List<TranscriptionResult> = emptyList()
    private var lastReceivedTranscription: String = ""
    private var timestampPlainTranscript: String = ""
    private var timestampedTranscript: String = ""
    private var zipFile: File? = null
    private var playWhenSeekCompletes = false
    private var selectedPrepareMode: PrepareMode? = null
    private var selectedVadMode: LocalVad.Mode = LocalVad.Mode.NONE
    private var selectedVadLevel: Int = 1
    private var selectedZipLevel: Int = 1
    private var serverBaseUrl: String = ""
    private var serverFallbackIps: List<String> = emptyList()
    private var serverIpIndex = -1
    private var serverEntries: List<ServerEntry> = emptyList()
    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    @Volatile private var recordingActive = false
    @Volatile private var recordingAudioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private var recordingPcmFile: File? = null
    private var whiteMicSelection = false
    private var recordingStartedAt = 0L
    @Volatile private var liveTimerStarted = false
    @Volatile private var liveTranscribing = false
    @Volatile private var liveFinalizing = false
    @Volatile private var livePaused = false
    private var transcriptionMode = false
    @Volatile private var recordingPaused = false
    private var diarizeMemory = false
    // Trava se a requisição atual solicitou diarização (controle da
    // alternância instantânea entre texto plano e por interlocutores).
    @Volatile private var wasDiarizationRequested = false
    // Correlação do fluxo async da AssemblyAI (diagnóstico de falha).
    @Volatile private var assemblyaiRunId: String? = null
    @Volatile private var assemblyaiLastTranscriptId: String? = null
    // Correlação reader-safe de qualquer sessão live (REST definitivo ou WS).
    @Volatile private var liveDiagnosticContext: LiveDiagnosticContext? = null
    private val liveDiagnosticLock = Any()
    private var liveDiagnosticDir: File? = null
    private var batchProgressBox: View? = null
    private var batchProgressRows: LinearLayout? = null
    private val batchRowCells = mutableListOf<Triple<TextView, TextView, TextView>>()
    @Volatile private var liveUsesGrokWebSocket = false
    @Volatile private var sttIsDeepgram = false
    @Volatile private var sttIsAssemblyai = false
    @Volatile private var sttIsElevenlabs = false
    @Volatile private var sttIsMetamuse = false
    @Volatile private var sttIsGemini = false
    @Volatile private var geminiRotating = false
    @Volatile private var geminiDraining = false
    @Volatile private var geminiEnding = false
    @Volatile private var geminiEndSent = false
    @Volatile private var geminiPendingSpeech = false
    private val geminiPendingAudio = java.util.ArrayDeque<ByteArray>()
    private var geminiSetupRunnable: Runnable? = null
    private var geminiRotationRunnable: Runnable? = null
    private var geminiFinishRunnable: Runnable? = null
    @Volatile private var sttIsAlibaba = false
    @Volatile private var alibabaTaskId: String? = null
    @Volatile private var liveDraftIntervalMillis = DEFAULT_LIVE_DRAFT_INTERVAL_MILLIS
    private var liveThread: Thread? = null
    // ASR local (§7): sessao ao vivo do microfone vermelho e cancelamento do branco.
    private var localLiveSession: LocalAsrLive? = null
    private var localLiveLoading = false
    private var localLiveIsWhisper = false
    private var localLiveModelId: String? = null
    private var localLiveT2Handled = false
    private var localLiveDefinitive = true
    /** INT-4 §2.6 — indicador do Whisper perto do texto (null = fluxo comum). */
    @Volatile private var whisperIndicator: WhisperLiveIndicatorState? = null
    /** INT-4A §2.1 — o indicador só pertence à sessão do Whisper; outra tarefa o limpa. */
    @Volatile private var whisperIndicatorOwnedByWhisper = false
    private var pendingWhisperCpuFileRoute: PreviewBlockRoute? = null
    @Volatile private var batchGeneration = 0
    private var batchModelsButton: Button? = null
    // INT-6A §3 — job de primeiro plano (FGS + wake lock) dos fluxos novos do
    // Whisper (ao vivo do Whisper na Ocorrência). O token é do alocador comum.
    @Volatile private var liveJobToken = 0L
    @Volatile private var liveJobActive = false
    private var liveJobCancelForwarder: ((Long) -> Boolean)? = null
    @Volatile private var localLiveGeneration = 0
    private val whiteLocalCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    // INT-4 §2.3 — cancelamento do refazer na CPU do microfone vermelho: o
    // cancelar e a saída da tela interrompem o motor; o texto anterior fica.
    private val redRetryCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var activeMicChannel: SttControlPolicy.MicChannel? = null
    private var liveUploadExecutor: ExecutorService? = null
    /** INT-35 — executor próprio das prévias do servidor: não bloqueia o definitivo. */
    private var livePreviewExecutor: ExecutorService? = null
    // INT-35 — ao vivo do microfone vermelho pelo servidor local (Granite/Nemotron).
    private val liveServerLock = Any()
    @Volatile private var liveServerSession: LiveServerLiveSession? = null
    private val liveServerCalls = HashMap<Long, Call>()
    @Volatile private var liveServerPreviewCall: Call? = null
    private var liveServerPreviewCallId = -1L
    /** INT-38 — veredito/tempo de cada checagem de resposta vazia, no recibo. */
    private val liveServerSpeechChecks = ArrayList<JSONObject>()
    /** Replay só do APK de aceite (sem microfone): lido em runLiveMicLoop. */
    @Volatile private var liveServerReplay: ShortArray? = null
    @Volatile internal var liveServerReplaySamples = 0
        private set
    /** INT-36 — a captura do microfone falhou nesta sessão; a tela precisa avisar. */
    @Volatile private var liveServerMicFailed = false
    @Volatile private var liveServerFileProofRunning = false
    @Volatile private var liveServerFileProofDone = false
    @Volatile private var liveServerFileProofText: String? = null
    @Volatile private var liveAudioRecord: AudioRecord? = null
    private var redAudio: RedMicAudio? = null
    private var refineButton: ImageButton? = null
    private var refinementBackup: String? = null
    private var refiningAudio = false

    private fun resetRedAudio(start: Boolean = false) {
        redAudio?.close()
        redAudio = if (start && !transcriptionMode) RedMicAudio(cacheDir) else null
        refinementBackup = null
        refineButton?.visibility = View.GONE
    }

    private fun offerRefinement(audio: RedMicAudio?, producer: Thread? = null) {
        if (audio == null) return
        Thread {
            producer?.join()
            val ready = audio.finish() != null
            runOnUiThread {
                if (redAudio !== audio || isFinishing || isDestroyed) return@runOnUiThread
                if (ready) refineButton?.visibility = View.VISIBLE
                else Toast.makeText(this, "Áudio indisponível para refinamento.", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun refineRecording() {
        if (refiningAudio) {
            redRetryCancel.set(true)
            cancelRequested = true
            synchronized(currentCalls) { currentCalls.forEach { it.cancel() } }
            status.text = "Cancelando refinamento…"
            return
        }
        if (transcriptionMode || hasRunningTaskForExit()) {
            Toast.makeText(this, "Aguarde a conclusão da tarefa atual.", Toast.LENGTH_SHORT).show()
            return
        }
        val audio = redAudio ?: return
        val file = audio.finish() ?: run {
            resetRedAudio()
            status.text = "Áudio não disponível para refinamento."
            return
        }
        val id = currentSttState().restId
        val local = SttRoutePolicy.isLocalId(id)
        val config = if (local) null else TranscriptionModelStore.exactConfig(id)
        if (!local && (config == null || replayPcm != null)) {
            status.text = "Modelo offline/REST indisponível: $id"
            return
        }
        val options = config?.let { captureOptions(it) }
        if (config != null) {
            AlertDialog.Builder(this)
                .setTitle("Refinar pela internet?")
                .setMessage("A gravação completa será enviada a $id (${config.modelName}) para refinar o texto. Deseja continuar?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Enviar") { _, _ -> startRefinement(audio, file, id, config, options, id) }
                .show()
        } else startRefinement(audio, file, id, null, null, null)
    }

    private fun startRefinement(audio: RedMicAudio, file: File, id: String,
                                config: TranscriptionModelStore.Config?, options: RequestOptions?, confirmedId: String?) {
        if (isFinishing || isDestroyed || redAudio !== audio || hasRunningTaskForExit()) return
        val settings = if (config == null) snapshotLocalOptions(listOf(id)) else null
        val before = liveTranscriptTextView.text.toString()
        val edit = RefinementEdit(before, refinementBackup ?: before)
        val app = applicationContext
        refiningAudio = true
        setProcessing(true)
        buttonLiveMicStop?.isEnabled = false
        buttonRecordingAction?.isEnabled = false
        buttonRecoverTranscript?.isEnabled = false
        refineButton?.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
        refineButton?.contentDescription = "Cancelar refinamento"
        status.text = "Refinando com $id…"
        Thread {
            var failureReason: String? = null
            var openFailure: String? = null
            val result = try {
                audio.readRecording { path ->
                    check(path == file)
                    ensureNotCancelled()
                    refinementRoute(id, { model ->
                    LocalAsrOperations.reserve { cancelRequested }.use {
                        val engine = try {
                            openOffline(app, model, checkNotNull(settings)) { cancelRequested }
                        } catch (error: Exception) {
                            openFailure = error.message ?: "falha ao abrir o modelo"
                            throw error
                        }
                        val outcome = try { engine.transcribe(file, { cancelRequested }) { } }
                            finally { engine.close() }
                        check(outcome.status == TranscriptionOutcome.Status.SUCCESS && !outcome.partial) {
                            outcome.message.ifBlank {
                                if (outcome.partial) "Resultado parcial preserva o texto atual."
                                else "Nenhuma fala reconhecida."
                            }
                        }
                        TranscriptionResult(0, file.name, outcome.text)
                    }
                }, {
                    val duration = (file.length() - 44L) / 32L
                    val item = MediaItem(Uri.fromFile(file), file.name, "audio/wav", duration)
                    val upload = UploadFile(file, item.mime, item.name)
                    val prepared = PreparedUpload(0, item, upload, duration, "WAV 16 kHz", "WAV 16 kHz")
                    sendSingleToServer(prepared, 1, StringBuilder(), AtomicLong(), AtomicLong(),
                        MutableTranscriptionRunTimings(), checkNotNull(config), checkNotNull(options))
                    }, confirmedId)
                }
            } catch (_: LinkageError) { null } catch (error: Exception) {
                failureReason = error.message
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || redAudio !== audio) return@runOnUiThread
                val accepted = edit.accept(result?.text.orEmpty(), liveTranscriptTextView.text.toString(), cancelRequested)
                refiningAudio = false
                setProcessing(false)
                buttonLiveMicStop?.isEnabled = true
                buttonRecordingAction?.isEnabled = true
                buttonRecoverTranscript?.isEnabled = true
                refineButton?.setImageResource(R.drawable.ic_refine_recording)
                refineButton?.contentDescription = "Refinar gravação com o modelo offline/REST"
                if (accepted == null) {
                    status.text = if (cancelRequested) "Refinamento cancelado."
                    else "Não foi possível refinar com $id. Texto preservado." +
                        (failureReason?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
                    if (!cancelRequested && LocalAsrCatalog.isWhisper(id) &&
                        openFailure != null && (failureReason == null || failureReason == openFailure)
                    ) {
                        showWhisperOpenError(openFailure!!, id)
                    }
                    return@runOnUiThread
                }
                wasDiarizationRequested = options?.diarize == true
                val labeled = result?.timestampedText.orEmpty().ifBlank { if (wasDiarizationRequested) accepted else "" }
                storeReceivedTranscription(if (wasDiarizationRequested) SttResponseParsers.stripDiarizationLabels(accepted) else accepted, labeled)
                refinementBackup = edit.recover
                status.text = "Refinado com $id. Use Recuperar transcrição para desfazer."
            }
        }.start()
    }
    @Volatile private var grokLiveWebSocket: WebSocket? = null
    @Volatile private var grokConnectionState = GrokConnectionState.DISCONNECTED
    @Volatile private var grokSocketReady = false
    @Volatile private var grokIntentionalClose = false
    @Volatile private var grokFinishRequested = false
    @Volatile private var grokCompletionHandled = false
    private val grokAudioLock = Any()
    private val grokReplayBuffer = PcmRingBuffer(GROK_REPLAY_BUFFER_BYTES)
    private var grokLiveAudioFlow = SttLiveAudioFlow(isMuse = false, pcmBytesPerSecond = GROK_PCM_BYTES_PER_SECOND)
    private var grokReconnectAttempts = 0
    private var grokReconnectRunnable: Runnable? = null
    private var grokStableResetRunnable: Runnable? = null
    private var deepgramFinishRunnable: Runnable? = null
    private var finishingSocket: WebSocket? = null
    // Deadline ABSOLUTO da finalização: mesmo que o provedor continue mandando
    // finais (ruído de fundo, etc.), a transcrição é completada até este instante.
    // Evita ficar preso em "Esperando transcrição final" para sempre.
    @Volatile private var finishDeadlineMillis = 0L
    private val assemblyaiSpeakerNumbers = mutableMapOf<String, Int>()
    private val metamuseSpeakerNumbers = mutableMapOf<String, Int>()
    private var metamuseCurrentSpeaker: String? = null
    private var grokEverConnected = false
    private var grokDisconnectedAudioBytes = 0L
    private var grokAudioLossReported = false
    private var grokTranscriptPrefix = ""
    private val grokLiveFinalSegments = mutableListOf<String>()
    private var grokLivePartialSegment = ""
    private val liveTerminalLines = StringBuilder()
    private val liveTranscriptText = StringBuilder()
    private val liveRequestLock = Any()
    private var liveDraftText = ""
    private var liveDraftGeneration = 0
    private var liveCurrentCall: Call? = null
    private var liveCurrentCallIsFinal = false
    private var livePausedAt = 0L
    private var livePausedAccumulatedMs = 0L
    private var selectedLiveLanguage = LiveLanguage.PT
    private var pendingAudioPermissionAction = AudioPermissionAction.NONE
    private val assistantCalls = Collections.synchronizedSet(mutableSetOf<Call>())
    private var assistantRequestGeneration = 0
    private var historyTaskState = AssistantTaskState.IDLE
    private var namesTaskState = AssistantTaskState.IDLE
    private var statementTaskState = AssistantTaskState.IDLE
    private var historyElapsedMs: Long? = null
    private var namesElapsedMs: Long? = null
    private var statementElapsedMs: Long? = null
    private var historyRequestModel: String? = null
    private var namesRequestModel: String? = null
    private var statementRequestModel: String? = null
    private var assistantNames: List<String> = emptyList()
    /** INT-41 — caminho que aguarda a resposta do diálogo de trecho a conferir. */
    private enum class AssistantReviewRequest { HISTORY, STATEMENT, PARTS }
    private var assistantReviewDialog: AlertDialog? = null
    private var assistantReviewRequest: AssistantReviewRequest? = null
    private var assistantReviewToken: Long = 0L
    private var progressPhase = ProgressPhase.TRANSCRIPTION
    private var transcriptionTaskState = AssistantTaskState.IDLE
    private var refiningTaskState = AssistantTaskState.IDLE

    private val progressTicker = object : Runnable {
        override fun run() {
            val player = currentPlayer()
            if (playbackControls?.visibility == View.VISIBLE && player?.isPlaying == true) {
                val end = timeline?.getEndMs() ?: return
                val position = player.currentPosition.toLong().coerceIn(0L, durationMs)
                if (position >= end) {
                    pausePreview()
                    timeline?.setCurrent(end)
                    audioWaveform?.setCurrent(end)
                    currentTime?.text = formatTime(end)
                    setPlaybackButtonPlaying(false)
                } else {
                    timeline?.setCurrent(position)
                    audioWaveform?.setCurrent(position)
                    currentTime?.text = formatTime(position)
                }
            }
            handler.postDelayed(this, 80L)
        }
    }

    private val recordingTicker = object : Runnable {
        override fun run() {
            if (recordingActive || mediaRecorder != null || liveTranscribing) {
                val now = SystemClock.elapsedRealtime()
                val pausedNow = if ((livePaused || recordingPaused) && livePausedAt > 0L) now - livePausedAt else 0L
                val elapsed = now - recordingStartedAt - livePausedAccumulatedMs - pausedNow
                recordingTimer?.text = formatElapsedCompact(elapsed.coerceAtLeast(0L))
                handler.postDelayed(this, 80L)
            }
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            previewSurface = Surface(surfaceTexture)
            selectedItems.firstOrNull()?.takeIf { MediaTypeRules.isVideo(it.mime, it.name) }?.let { prepareVideoPreview(it.uri) }
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            applyPreviewTransform()
        }

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            previewPlayer?.setSurface(null)
            previewSurface?.release()
            previewSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Keywords SEMPRE começam desligadas: a seleção é zerada a cada entrada
        // na tela (rotação não conta — o estado salvo preserva o que o usuário
        // acabou de escolher). O envio só acontece se ele ativar manualmente.
        if (savedInstanceState == null) GrokApiSettings.resetKeywordProfile()
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        // Um intent-filter do manifest nao carrega extras, entao o alvo de
        // compartilhamento "Transcrever" nao consegue pedir o modo por EXTRA_MODE.
        // Compartilhamento sempre abre a transcricao; a ocorrencia segue sendo
        // escolhida explicitamente pelo menu de ferramentas.
        transcriptionMode = intent.getStringExtra(EXTRA_MODE) == MODE_TRANSCRIPTION ||
            SharedMediaIntents.isShareAction(intent)
        setContentView(
            if (transcriptionMode) R.layout.activity_remote_stt_transcription
            else R.layout.activity_remote_stt_occurrence
        )

        serverScroll = findViewById(R.id.server_scroll)
        serverGate = findViewById(R.id.server_gate)
        sourceBar = findViewById(R.id.source_bar)
        serverGateStatus = findViewById(R.id.server_gate_status)
        buttonPingServer = findViewById(R.id.button_ping_server)
        ipInputs = listOf(
            findViewById(R.id.input_ip_1),
            findViewById(R.id.input_ip_2),
            findViewById(R.id.input_ip_3),
            findViewById(R.id.input_ip_4)
        )
        previewFrame = findViewById(R.id.preview_frame)
        videoPreview = findViewById(R.id.video_preview)
        audioWaveform = findViewById(R.id.audio_waveform)
        playbackControls = findViewById(R.id.playback_controls)
        timelineFrame = findViewById(R.id.timeline_frame)
        timeline = findViewById(R.id.timeline)
        playbackSpeedLabel = findViewById(R.id.playback_speed_label)
        currentTime = findViewById(R.id.current_time)
        timeFields = findViewById(R.id.time_fields)
        inputFrom = findViewById(R.id.input_from)
        inputTo = findViewById(R.id.input_to)
        prepareModeButtons = findViewById(R.id.prepare_mode_buttons)
        vadModeRow = findViewById(R.id.vad_mode_row)
        buttonVadMode = findViewById(R.id.button_vad_mode)
        buttonVadLevel = findViewById(R.id.button_vad_level)
        batchOptionsRow = findViewById(R.id.batch_options_row)
        checkboxOnlyConvert = findViewById(R.id.checkbox_only_convert)
        checkboxOnlyVad = findViewById(R.id.checkbox_only_vad)
        checkboxSendZip = findViewById(R.id.checkbox_send_zip)
        buttonZipLevel = findViewById(R.id.button_zip_level)
        videoPrepareWarning = findViewById(R.id.video_prepare_warning)
        buttonCompactFiles = findViewById(R.id.button_compact_files)
        buttonPrepareHelp = findViewById(R.id.button_prepare_help)
        buttonReadyFiles = findViewById(R.id.button_ready_files)
        buttonOriginalFiles = findViewById(R.id.button_original_files)
        advancedModel = findViewById(R.id.advanced_model)
        buttonGrokRateLimitHelp = findViewById(R.id.button_grok_rate_limit_help)
        buttonGeminiRateLimitHelp = findViewById(R.id.button_gemini_rate_limit_help)
        buttonGeminiRateLimitHelp?.setOnClickListener { showGeminiRateLimitHelp() }
        buttonGrokRateLimitHelp?.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Grok STT — limite de requisições")
                .setMessage(GrokSttRequestPolicy.HELP_TEXT)
                .setPositiveButton("OK", null)
                .show()
        }
        selectedFile = findViewById(R.id.selected_file)
        selectedListBox = findViewById(R.id.selected_list_box)
        selectedList = findViewById(R.id.selected_list)
        batchProgressBox = findViewById(R.id.batch_progress_box)
        batchProgressRows = findViewById(R.id.batch_progress_rows)
        terminalText = findViewById(R.id.terminal_text)
        buttonSelectOutputFolder = findViewById(R.id.button_select_output_folder)
        recordingPanel = findViewById(R.id.recording_panel)
        buttonRecordingAction = findViewById(R.id.button_recording_action)
        buttonLiveMicTest = findViewById(R.id.button_live_mic_test)
        buttonLiveMicStop = findViewById(R.id.button_live_mic_stop)
        recordingTimer = findViewById(R.id.recording_timer)
        buttonSaveRecording = findViewById(R.id.button_save_recording)
        inputLiveInterval = findViewById(R.id.input_live_interval)
        buttonLiveIntervalMinus = findViewById(R.id.button_live_interval_minus)
        buttonLiveIntervalPlus = findViewById(R.id.button_live_interval_plus)
        buttonLiveLanguage = findViewById(R.id.button_live_language)
        grokDiarizeRow = findViewById(R.id.grok_diarize_row)
        checkboxLiveDiarize = findViewById(R.id.checkbox_live_diarize)
        checkboxGeminiTimestamps = findViewById(R.id.checkbox_gemini_timestamps)
        checkboxGeminiTimestamps?.apply {
            isChecked = GrokApiSettings.geminiTimestamps()
            setOnCheckedChangeListener { _, checked -> GrokApiSettings.setGeminiTimestamps(checked) }
        }
        checkboxLiveTimestamps = findViewById(R.id.checkbox_live_timestamps)
        checkboxLiveTimestamps?.apply {
            isChecked = GrokApiSettings.nemotronTimestamps()
            setOnCheckedChangeListener { _, checked -> GrokApiSettings.setNemotronTimestamps(checked) }
        }
        buttonLiveDiarizeHelp = findViewById(R.id.button_live_diarize_help)
        buttonLiveDiarizeRealtimeHelp = findViewById(R.id.button_live_diarize_realtime_help)
        buttonLiveKeywords = findViewById(R.id.button_live_keywords)
        buttonLiveKeywordsHelp = findViewById(R.id.button_live_keywords_help)
        arrowInputOutput = findViewById(R.id.arrow_input_output)
        buttonPlayPause = findViewById(R.id.button_play_pause)
        buttonSpeedDown = findViewById(R.id.button_speed_down)
        buttonSpeedUp = findViewById(R.id.button_speed_up)
        buttonTranscribe = findViewById(R.id.button_transcribe)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        outputFileName = findViewById(R.id.output_file_name)
        outputActions = findViewById(R.id.output_actions)
        buttonSaveToFolder = findViewById(R.id.button_save_to_folder)
        buttonOutputExport = findViewById(R.id.button_output_export)
        buttonOutputFolder = findViewById(R.id.button_output_folder)
        buttonCopyTranscript = findViewById(R.id.button_copy_transcript)
        liveTranscriptTextView = findViewById(R.id.live_transcript_text)
        historyTextView = findViewById(R.id.history_text)
        statementTextView = findViewById(R.id.statement_text)
        liveAiProgress = findViewById(R.id.live_ai_progress)
        livePostActions = findViewById(R.id.live_post_actions)
        historyOutputContainer = findViewById(R.id.history_output_container)
        historyClipboardActions = findViewById(R.id.history_clipboard_actions)
        historyPostActions = findViewById(R.id.history_post_actions)
        statementOutputContainer = findViewById(R.id.statement_output_container)
        statementClipboardActions = findViewById(R.id.statement_clipboard_actions)
        buttonHistory = findViewById(R.id.button_history)
        buttonPersonSelector = findViewById(R.id.button_person_selector)
        buttonStatement = findViewById(R.id.button_statement)
        buttonPasteTranscript = findViewById(R.id.button_paste_transcript)
        buttonCopyLiveTranscript = findViewById(R.id.button_copy_live_transcript)
        buttonPasteHistory = findViewById(R.id.button_paste_history)
        buttonCopyHistory = findViewById(R.id.button_copy_history)
        buttonPasteStatement = findViewById(R.id.button_paste_statement)
        buttonCopyStatement = findViewById(R.id.button_copy_statement)
        buttonRecoverTranscript = findViewById(R.id.button_recover_transcript)
        buttonClearTranscript = findViewById(R.id.button_clear_transcript)
        buttonClearHistory = findViewById(R.id.button_clear_history)
        buttonClearStatement = findViewById(R.id.button_clear_statement)
        buttonShareLiveTranscript = findViewById(R.id.button_share_live_transcript)
        buttonShareHistory = findViewById(R.id.button_share_history)
        buttonShareStatement = findViewById(R.id.button_share_statement)
        liveTranscriptClipboardActions = findViewById(R.id.live_transcript_clipboard_actions)

        videoPreview?.surfaceTextureListener = surfaceListener
        terminalText?.movementMethod = ScrollingMovementMethod.getInstance()
        terminalText?.setOnTouchListener { view, event ->
            view.parent.requestDisallowInterceptTouchEvent(true)
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                view.parent.requestDisallowInterceptTouchEvent(false)
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP) view.performClick()
            false
        }
        liveTranscriptTextView.movementMethod = ScrollingMovementMethod.getInstance()
        historyTextView?.movementMethod = ScrollingMovementMethod.getInstance()
        statementTextView?.movementMethod = ScrollingMovementMethod.getInstance()
        liveTranscriptTextView.setOnTouchListener { view, event ->
            view.parent.requestDisallowInterceptTouchEvent(true)
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                view.parent.requestDisallowInterceptTouchEvent(false)
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP) view.performClick()
            false
        }
        listOfNotNull(historyTextView, statementTextView).forEach { textView ->
            textView.setOnTouchListener { view, event ->
                view.parent.requestDisallowInterceptTouchEvent(true)
                if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                    view.parent.requestDisallowInterceptTouchEvent(false)
                }
                if (event.actionMasked == android.view.MotionEvent.ACTION_UP) view.performClick()
                false
            }
        }

        val exitHandler = installCancelAndExitGuard(
            isTaskRunning = { hasRunningTaskForExit() },
            cancelTask = { cancelRunningTaskForExit() }
        )
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { exitHandler() }
        findViewById<ImageButton>(R.id.button_model_settings).setOnClickListener {
            startActivity(Intent(this, ModelSettingsActivity::class.java))
        }
        findViewById<View>(R.id.button_select_media)?.setOnClickListener { showSourceMenu(it) }
        buttonPingServer.setOnClickListener { testManualServerIp() }
        buttonRecordingAction?.setOnClickListener {
            if (!recordingActive) startMicrophoneRecording() else stopMicrophoneRecording()
        }
        refineButton = findViewById(R.id.button_refine_recording)
        refineButton?.setOnClickListener { refineRecording() }
        buttonLiveMicTest?.setOnClickListener { toggleMicPause() }
        findViewById<Button>(R.id.button_batch_models)?.also { button ->
            batchModelsButton = button
            button.styleModelButton()
            button.setOnClickListener { showBatchModelsDialog() }
        }
        buttonLiveMicStop?.setOnClickListener {
            // INT-36 — toque duplo em Parar durante a conclusão não reabre a captura.
            if (liveFinalizing) {
                status.text = "Ainda concluindo a transcrição ao vivo; use Cancelar para interromper."
            } else if (liveTranscribing) stopLiveMicTranscription() else startLiveMicWithOverwriteCheck()
        }
        buttonLiveLanguage.setOnClickListener { showLiveLanguageMenu() }
        buttonLiveDiarizeHelp.setOnClickListener { showDiarizationHelp() }
        buttonLiveDiarizeRealtimeHelp.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(
                    "O ElevenLabs (Scribe v2) só aceita diarização por requisições REST " +
                        "(envio de arquivos). A transcrição ao vivo (WebSocket) não aplica diarização."
                )
                .setPositiveButton("OK", null)
                .show()
        }
        checkboxLiveDiarize.setOnCheckedChangeListener { _, _ ->
            // Alternância instantânea entre texto plano e por interlocutores
            // (0ms, sem novas chamadas de rede).
            renderTranscriptAccordingToTimestampSelection()
            // A diarização muda os parâmetros da conexão: se houver uma sessão
            // ativa, encerre-a para que a próxima abra com os valores novos.
            if (liveTranscribing) {
                stopLiveMicTranscription()
                Toast.makeText(
                    this,
                    "Diarização alterada: inicie novamente a transcrição ao vivo.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        buttonLiveKeywordsHelp.setOnClickListener { showKeywordsHelp() }
        buttonLiveKeywords.setOnClickListener { showKeywordsProfileMenu() }
        buttonSaveRecording?.setOnClickListener { openOutputFolderPicker(REQUEST_SAVE_RECORDING_DIR) }
        buttonSelectOutputFolder?.setOnClickListener { openOutputFolderPicker(REQUEST_CHOOSE_PRE_OUTPUT_DIR) }
        buttonPlayPause?.setOnClickListener { togglePlayback() }
        buttonSpeedDown?.setOnClickListener { changePlaybackSpeed(-1) }
        buttonSpeedUp?.setOnClickListener { changePlaybackSpeed(1) }
        buttonTranscribe?.setOnClickListener {
            if (isProcessing) cancelTranscription() else startServerTranscription()
        }
        buttonSaveToFolder?.setOnClickListener {
            val preUri = preSelectedOutputDirUri
            if (preUri != null) saveTempOutputsToUri(preUri) else openOutputFolderPicker(REQUEST_CHOOSE_OUTPUT_DIR)
        }
        buttonOutputExport?.setOnClickListener { showTranscriptShareMenu(it) }
        buttonOutputFolder?.setOnClickListener { openOutputFolder() }
        buttonCopyTranscript?.setOnClickListener { copyTranscriptToClipboard() }
        buttonHistory?.setOnClickListener { requestHistory() }
        buttonPersonSelector?.setOnClickListener { showPersonMenu() }
        buttonStatement?.setOnClickListener { requestStatement() }
        buttonPasteTranscript?.setOnClickListener { pasteTranscriptFromClipboard() }
        buttonCopyLiveTranscript?.setOnClickListener { copyTranscriptToClipboard() }
        buttonPasteHistory?.setOnClickListener {
            historyTextView?.let { tv -> pasteTextFromClipboard(tv, "Histórico") { showHistoryText(it) } }
        }
        buttonCopyHistory?.setOnClickListener { historyTextView?.let { copyTextToClipboard(it, "Histórico") } }
        buttonPasteStatement?.setOnClickListener {
            statementTextView?.let { tv -> pasteTextFromClipboard(tv, "Oitiva") { showStatementText(it) } }
        }
        buttonCopyStatement?.setOnClickListener { statementTextView?.let { copyTextToClipboard(it, "Oitiva") } }
        buttonRecoverTranscript?.setOnClickListener { recoverLastTranscription() }
        buttonClearTranscript?.setOnClickListener { clearTextWithConfirmation(liveTranscriptTextView, "Transcrição") }
        buttonClearHistory?.setOnClickListener { historyTextView?.let { clearTextWithConfirmation(it, "Histórico") } }
        buttonClearStatement?.setOnClickListener { statementTextView?.let { clearTextWithConfirmation(it, "Oitiva") } }
        buttonShareLiveTranscript?.setOnClickListener { shareEditorText(liveTranscriptTextView, "Transcrição") }
        buttonShareHistory?.setOnClickListener { historyTextView?.let { shareEditorText(it, "Histórico") } }
        buttonShareStatement?.setOnClickListener { statementTextView?.let { shareEditorText(it, "Oitiva") } }
        outputFileName?.setOnClickListener { openOutputFile(lastSession?.txtFile, "text/plain") }

        timeline?.let { tl ->
            tl.onRangeChanged = { startMs, endMs, fromUser, _ ->
                updateTimeFields(startMs, endMs)
                if (fromUser) {
                    val current = tl.getCurrentMs().coerceIn(startMs, endMs)
                    tl.setCurrent(current)
                    seekPreview(current)
                }
            }
            tl.onPositionChanged = { positionMs, fromUser ->
                currentTime?.text = formatTime(positionMs)
                audioWaveform?.setCurrent(positionMs)
                if (fromUser) seekPreview(positionMs)
            }
        }
        inputFrom?.addTextChangedListener(timeFieldWatcher { timeline?.setStart(it, true) })
        inputTo?.addTextChangedListener(timeFieldWatcher { timeline?.setEnd(it, true) })
        buttonCompactFiles?.setOnClickListener { selectPrepareMode(PrepareMode.COMPACT) }
        buttonPrepareHelp?.setOnClickListener { showPrepareModeHelp() }
        buttonReadyFiles?.setOnClickListener { selectPrepareMode(PrepareMode.READY) }
        buttonOriginalFiles?.setOnClickListener { selectPrepareMode(PrepareMode.ORIGINAL) }
        selectedVadMode = LocalVad.Mode.fromPreference(
            getSharedPreferences(VAD_PREFERENCES, MODE_PRIVATE).getString(VAD_MODE_KEY, LocalVad.Mode.NONE.preferenceKey)
        )
        selectedVadLevel = getSharedPreferences(VAD_PREFERENCES, MODE_PRIVATE)
            .getInt(VAD_LEVEL_KEY, 1)
            .coerceIn(0, 3)
        updateVadModeButton()
        buttonVadMode?.setOnClickListener { showVadModeMenu() }
        buttonVadLevel?.setOnClickListener { showVadLevelMenu() }
        checkboxOnlyConvert?.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                checkboxOnlyVad?.isChecked = false
                checkboxSendZip?.isChecked = false
                if (selectedPrepareMode == PrepareMode.ORIGINAL) selectedPrepareMode = PrepareMode.READY
            }
            updatePrepareModeButtons()
            updateTranscribeEnabled()
        }
        checkboxOnlyVad?.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                checkboxOnlyConvert?.isChecked = false
                checkboxSendZip?.isChecked = false
            }
            updateBatchOptionVisibility()
            updateTranscribeEnabled()
        }
        checkboxSendZip?.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                checkboxOnlyConvert?.isChecked = false
                checkboxOnlyVad?.isChecked = false
            }
            updateBatchOptionVisibility()
        }
        buttonZipLevel?.setOnClickListener { showZipLevelMenu() }
        setupLiveIntervalControls()
        updateSpeedButton()
        refreshGrokApiControls()
        updateTranscribeEnabled()
        updateTextEditorsLock()
        loadServersAndActivateDefault()
        if (!handleIncomingShareIntent(intent)) {
            restoreInMemoryDraft()
        }
        ensureNativeDependenciesPrompt()
        restorePendingAssistantReview(savedInstanceState)
    }

    /** Na abertura do app: oferece o download dos componentes nativos quando
     * ainda não instalados. Se o usuário recusar, o aviso volta na próxima
     * abertura até o download ser aceito/concluído. */
    private fun ensureNativeDependenciesPrompt() {
        if (NativeDependencyManager.isInstalled(this)) return
        // O texto lia "componentes nativos (~41 MB, somente na primeira vez)" — número
        // CONGELADO do pacote v1, enquanto o COMPONENT_VERSION 8 publica 71,0 MB
        // (arm64). Além do valor errado, não dizia QUAIS arquivos. O ZIP é
        // arquivo único (listar as 18 libs mentiria sobre o download).
        DownloadPlanDialog.confirmar(
            activity = this,
            plano = NativeDependencyManager.downloadPlan(),
            negativo = "Agora não",
            positivo = "Baixar",
            prefacio = "Para usar as ferramentas de vídeo/áudio e o transcritor offline, o SIG precisa " +
                "baixar os componentes nativos (somente na primeira vez).",
            sufixo = "Deseja baixar agora?",
        ) {
            downloadNativeDependencies()
        }
    }

    private fun downloadNativeDependencies() {
        val plano = NativeDependencyManager.downloadPlan()
        // `cancelavel = false`: o diálogo original era setCancelable(false) e o
        // motivo é real — fechar no meio deixaria o pacote pela metade sem o
        // usuário ter escolha consciente. O botão "Continuar" (que só abre no
        // fim) é a saída.
        val progresso = DownloadPlanDialog.progresso(
            this, plano, titulo = "Baixando componentes nativos", cancelavel = false,
        )
        Thread {
            val result = NativeDependencyManager.install(this) { progress ->
                runOnUiThread {
                    progresso.atualizarPacote(progress.downloaded, progress.total, progress.stage, progress.baixando)
                }
            }
            runOnUiThread {
                result.fold(
                    onSuccess = {
                        NativeDependencyManager.activateIfInstalled(this)
                        // Lista e log ficam para o usuário rolar e ler. O total
                        // vem do próprio plano (o mesmo número da lista).
                        progresso.concluirContinuando(plano.totalBytes)
                    },
                    onFailure = { error ->
                        progresso.fechar()
                        AlertDialog.Builder(this)
                            .setTitle("Falha ao baixar os componentes nativos")
                            .setMessage(error.message ?: error.javaClass.simpleName)
                            .setPositiveButton("Tentar novamente") { _, _ -> downloadNativeDependencies() }
                            .setNegativeButton("Agora não", null)
                            .setCancelable(false)
                            .show()
                    }
                )
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Compartilhar para uma instância já aberta é um NOVO uso: as keywords
        // voltam a ficar desligadas, como em toda abertura da tela.
        if (SharedMediaIntents.isShareAction(intent)) {
            GrokApiSettings.resetKeywordProfile()
            refreshKeywordsButton()
        }
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        handler.post(progressTicker)
        refreshGrokApiControls()
        updateBatchOptionVisibility()
        refreshBatchModelsButton()
        refreshModelSummaryStatusIfIdle()
    }

    override fun onPause() {
        saveInMemoryDraft()
        invalidateServerProbe()
        handler.removeCallbacks(progressTicker)
        pausePreview()
        setPlaybackButtonPlaying(false)
        super.onPause()
    }

    private fun invalidateServerProbe() {
        serverProbeGeneration.incrementAndGet()
        serverModelCall?.cancel()
        serverModelCall = null
    }

    /**
     * Relê o modelo antes de enviar áudio (fora da UI). Um cache curto evita
     * uma consulta por arquivo/fatia, mas o envio nunca usa um motor que o
     * painel do servidor já trocou: falha de `/health` mantém o último lido.
     */
    private fun refreshServerModelBeforeRequest() {
        val now = SystemClock.elapsedRealtime()
        if (serverModelCheckedAt != 0L && now - serverModelCheckedAt < SERVER_MODEL_FRESH_MILLIS) return
        val generation = serverProbeGeneration.get()
        val model = LocalGraniteModel.fetchBlocking(client) { call ->
            serverModelCall = call
            if (generation != serverProbeGeneration.get()) call.cancel()
        }
        if (generation != serverProbeGeneration.get() || isDestroyed || isFinishing) throw CancellationException()
        if (model != null) {
            serverModelCheckedAt = now
            TranscriptionModelStore.updateGraniteModel(model)
        }
    }

    override fun onDestroy() {
        // INT-41 — sair da tela descarta a pergunta pendente; nada é enviado sem resposta.
        assistantReviewToken += 1
        assistantReviewRequest = null
        assistantReviewDialog?.dismiss()
        assistantReviewDialog = null
        assistantRequestGeneration += 1
        cancelRequested = true
        whiteLocalCancel.set(true)
        redRetryCancel.set(true)
        saveInMemoryDraft()
        synchronized(currentCalls) {
            currentCalls.forEach { it.cancel() }
            currentCalls.clear()
        }
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        stopLiveMicTranscription(generateDefinitive = false)
        resetRedAudio()
        releaseRecorder()
        releasePreviewPlayers()
        previewSurface?.release()
        previewSurface = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // INT-41 — a pergunta pendente sobrevive à recriação (fonte grande, etc.);
        // quem responde continua sendo o usuário: restaurar não envia nada.
        if (assistantReviewDialog?.isShowing == true) {
            assistantReviewRequest?.let { outState.putString(ASSISTANT_REVIEW_PENDING_KEY, it.name) }
        }
    }

    private fun hasRunningTaskForExit(): Boolean {
        return isProcessing ||
            recordingActive ||
            mediaRecorder != null ||
            liveTranscribing ||
            liveFinalizing ||
            liveThread != null ||
            liveUploadExecutor != null ||
            livePreviewExecutor != null ||
            grokLiveWebSocket != null ||
            synchronized(currentCalls) { currentCalls.isNotEmpty() } ||
            synchronized(assistantCalls) { assistantCalls.isNotEmpty() }
    }

    private fun cancelRunningTaskForExit() {
        assistantRequestGeneration += 1
        redRetryCancel.set(true)
        if (isProcessing) cancelTranscription()
        stopLiveMicTranscription(generateDefinitive = false)
        releaseRecorder()
        synchronized(currentCalls) {
            currentCalls.forEach { it.cancel() }
            currentCalls.clear()
        }
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        FFmpegKit.cancel()
    }

    private fun activateServer(ip: String, candidates: List<String> = listOf(ip), index: Int = 0) {
        serverFallbackIps = candidates
        serverIpIndex = index
        serverBaseUrl = "http://$ip:$SERVER_PORT"
        serverGate.visibility = View.GONE
        sourceBar.visibility = View.VISIBLE
        recordingPanel.visibility = View.VISIBLE
        buttonTranscribe?.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        terminalText?.visibility = View.GONE
        terminalText?.text = ""
        // Informativo de modelos removido definitivamente (pedido do usuário).
        status.text = ""
        liveTranscriptTextView.visibility = View.VISIBLE
        liveTranscriptClipboardActions?.visibility = View.VISIBLE
        livePostActions?.visibility = View.VISIBLE
        clearAssistantOutputViews()
        applyToolModeVisibility()
        buttonHistory?.isEnabled = true
        buttonHistory?.alpha = 1f
        buttonPersonSelector?.isEnabled = true
        buttonPersonSelector?.alpha = 1f
        buttonStatement?.isEnabled = true
        buttonStatement?.alpha = 1f
        resetTranscriptionProgress()
        liveAiProgress.visibility = View.GONE
        updateAdvancedInfo()
        updateTranscribeEnabled()
    }

    private fun refreshModelSummaryStatusIfIdle() {
        if (!::status.isInitialized || status.visibility != View.VISIBLE) return
        val current = status.text?.toString().orEmpty()
        if (
            current.isBlank() ||
            current.startsWith("Servidor conectado:")
        ) {
            // Informativo de modelos removido definitivamente (pedido do usuário).
            status.text = ""
        }
    }

    private fun loadServersAndActivateDefault() {
        serverEntries = listOf(ServerEntry(DEFAULT_SERVER_IP, DEFAULT_SERVER_NAME))
        activateServerEntry(serverEntries.first())
    }

    private fun activateServerEntry(entry: ServerEntry) {
        val orderedEntries = listOf(entry) + serverEntries.filter { it.ip != entry.ip }
        activateServer(entry.ip, orderedEntries.map { it.ip }, 0)
    }

    private fun testManualServerIp() {
        val ip = manualIpOrNull()
        if (ip == null) {
            serverGateStatus.text = "IP inválido."
            return
        }
        buttonPingServer.isEnabled = false
        serverGateStatus.text = "Testando $ip..."
        Thread {
            val ok = pingIp(ip)
            runOnUiThread {
                buttonPingServer.isEnabled = true
                if (ok) {
                    activateServer(ip)
                } else {
                    serverGateStatus.text = "$ip não respondeu."
                }
            }
        }.start()
    }

    private fun manualIpOrNull(): String? {
        val octets = ipInputs.map { input ->
            input.text.toString().toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        }
        return octets.joinToString(".")
    }

    private fun pingIp(ip: String): Boolean {
        try {
            val process = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", ip)
                .redirectErrorStream(true)
                .start()
            val deadline = SystemClock.elapsedRealtime() + 1600L
            var finished = false
            while (SystemClock.elapsedRealtime() < deadline) {
                try {
                    process.exitValue()
                    finished = true
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(40L)
                }
            }
            if (!finished) {
                process.destroy()
                return false
            }
            if (process.exitValue() == 0) return true
        } catch (_: Throwable) {
        }
        return try {
            InetAddress.getByName(ip).isReachable(1200)
        } catch (_: Throwable) {
            false
        }
    }

    @Deprecated("Deprecated Android callback kept for this legacy XML activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return

        when (requestCode) {
            REQUEST_PICK_MEDIA -> handlePickedMedia(data)
            REQUEST_PICK_FOLDER -> data?.data?.let { handlePickedFolder(it, data.flags) }
            REQUEST_CHOOSE_PRE_OUTPUT_DIR -> data?.data?.let {
                takeTreePermission(it)
                preSelectedOutputDirUri = it
                buttonSelectOutputFolder?.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
                Toast.makeText(this, "Pasta de saída selecionada.", Toast.LENGTH_SHORT).show()
            }
            REQUEST_CHOOSE_OUTPUT_DIR -> data?.data?.let {
                takeTreePermission(it)
                saveTempOutputsToUri(it)
            }
            REQUEST_SAVE_RECORDING_DIR -> data?.data?.let {
                takeTreePermission(it)
                saveRecordedAudioToUri(it)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD_AUDIO_PERMISSION) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                when (pendingAudioPermissionAction) {
                    AudioPermissionAction.RECORD_FILE -> startMicrophoneRecording()
                    AudioPermissionAction.LIVE_TEST -> startLiveMicTranscription()
                    AudioPermissionAction.NONE -> Unit
                }
            } else {
                Toast.makeText(this, "Permissão de microfone negada.", Toast.LENGTH_SHORT).show()
            }
            pendingAudioPermissionAction = AudioPermissionAction.NONE
        }
    }

    private fun showSourceMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add("Selecionar arquivos")
            menu.add("Selecionar pasta")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Selecionar arquivos" -> openMediaPicker()
                    "Selecionar pasta" -> openFolderPicker()
                }
                true
            }
            show()
        }
    }

    private fun setupLiveIntervalControls() {
        refreshLiveIntervalInput()
        buttonLiveIntervalMinus?.setOnClickListener {
            moveLiveDraftInterval(-1)
        }
        buttonLiveIntervalPlus?.setOnClickListener {
            moveLiveDraftInterval(1)
        }
    }

    private fun moveLiveDraftInterval(direction: Int) {
        val currentIndex = LIVE_DRAFT_INTERVAL_OPTIONS.indexOf(liveDraftIntervalMillis)
            .takeIf { it >= 0 }
            ?: LIVE_DRAFT_INTERVAL_OPTIONS.indexOf(DEFAULT_LIVE_DRAFT_INTERVAL_MILLIS)
        val nextIndex = (currentIndex + direction).coerceIn(0, LIVE_DRAFT_INTERVAL_OPTIONS.lastIndex)
        liveDraftIntervalMillis = LIVE_DRAFT_INTERVAL_OPTIONS[nextIndex]
        liveServerSession?.previewIntervalMs = liveDraftIntervalMillis.toLong()
        refreshLiveIntervalInput()
    }

    private fun refreshLiveIntervalInput() {
        val value = String.format(Locale.US, "%.1f", liveDraftIntervalMillis / 1000.0)
        inputLiveInterval?.text = "t = $value"
    }

    // ---------------------------------------------------------- ASR local (§7)

    private fun currentSttState(): LocalAsrSettings.State {
        val whisperEnabled = LocalAsrCatalog.runtimeEnabled(packageName)
        val valid = TranscriptionModelStore.remoteNames() +
            LocalAsrCatalog.offlineIds(whisperEnabled) + LocalAsrCatalog.onlineIds(whisperEnabled)
        LocalAsrSettings.ensureMigrated(valid)
        return LocalAsrSettings.readStateRaw()
    }

    private fun isLocalRouteId(id: String): Boolean = SttRoutePolicy.isLocalId(id)

    private fun isOfflineLocalId(id: String): Boolean =
        id in LocalAsrCatalog.offlineIds(LocalAsrCatalog.runtimeEnabled(packageName))

    private fun isOnlineLocalId(id: String): Boolean =
        id in LocalAsrCatalog.onlineIds(LocalAsrCatalog.runtimeEnabled(packageName))

    private fun updateProviderOptionVisibility() {
        val channel = SttControlPolicy.optionsChannel(null, activeMicChannel)
        val state = currentSttState()
        val routeId = if (channel == SttControlPolicy.MicChannel.WHITE_REST) {
            state.restId
        } else {
            state.streamId
        }
        if (!isLocalRouteId(routeId)) return
        // Local: oculta idioma/diarizacao/keywords remotos sem apagar preferencias.
        checkboxLiveDiarize.visibility = View.GONE
        buttonLiveDiarizeHelp.visibility = View.GONE
        buttonLiveDiarizeRealtimeHelp.visibility = View.GONE
        if (LocalAsrCatalog.isWhisper(routeId) && LocalAsrCatalog.runtimeEnabled(packageName)) {
            // INT-3 §3.2 — Whisper tem pt/en/es nas quatro rotas.
            buttonLiveLanguage.visibility = View.VISIBLE
            refreshLiveLanguageButton()
        } else {
            buttonLiveLanguage.visibility = View.GONE
        }
    }

    private fun runWhiteLocalTranscription(
        file: File,
        modelId: String,
        optionsOverride: LocalOptions? = null,
    ) {
        beginOtherTaskProgress()
        whiteLocalCancel.set(false)
        val generation = ++localLiveGeneration
        activeMicChannel = SttControlPolicy.MicChannel.WHITE_REST
        status.text = "Transcrevendo localmente…"
        updateProviderOptionVisibility()
        val options = optionsOverride ?: checkNotNull(whiteLocalOptions)
        if (optionsOverride != null) whiteLocalOptions = optionsOverride
        val app = applicationContext
        val whisperModel = LocalAsrCatalog.isWhisper(modelId)
        LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey("white-local")) {
            val cancelled = { whiteLocalCancel.get() || generation != localLiveGeneration }
            var openFailure: String? = null
            val outcome = try {
                LocalAsrOperations.reserve(cancelled).use {
                    // INT-3A §3.4 — abertura separada do decode: falha de abrir é
                    // "load" (Whisper local indisponível), nunca "Falha na rota NPU".
                    val engine = try {
                        openOffline(app, modelId, options, cancelled)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        openFailure = error.message ?: error.javaClass.simpleName
                        null
                    }
                    if (engine == null) {
                        TranscriptionOutcome.failure(
                            "load", openFailure ?: "falha ao abrir o modelo",
                        )
                    } else try {
                        engine.transcribe(
                            file,
                            cancelled,
                            progress = { done ->
                                runOnUiThread {
                                    if (!cancelled() && !isFinishing && !isDestroyed) {
                                        status.text = if (whisperModel) "Transcrevendo localmente… ($done%)"
                                        else "Transcrevendo localmente… ($done)"
                                    }
                                }
                            },
                            onFirstText = {},
                            onPartialText = { preview ->
                                runOnUiThread {
                                    if (!cancelled() && !isFinishing && !isDestroyed) {
                                        liveTranscriptTextView.setText(preview)
                                        liveTranscriptTextView.setMinLines(5)
                                        liveTranscriptTextView.visibility = View.VISIBLE
                                    }
                                }
                            }
                        )
                    } finally {
                        engine.close()
                    }
                }
            } catch (_: CancellationException) {
                TranscriptionOutcome.cancelled()
            } catch (error: LinkageError) {
                TranscriptionOutcome.failure("load", error.javaClass.simpleName)
            } catch (error: Exception) {
                TranscriptionOutcome.failure("decode", error.message ?: error.javaClass.simpleName)
            }
            runOnUiThread {
                if (generation != localLiveGeneration || isFinishing || isDestroyed) return@runOnUiThread
                activeMicChannel = null
                when (outcome.status) {
                    TranscriptionOutcome.Status.SUCCESS -> {
                        wasDiarizationRequested = false
                        if (replayPcm != null) replayFinals++
                        storeReceivedTranscription(outcome.text, "")
                        outputActions?.visibility = View.VISIBLE
                        // INT-3 §3.2 — parcial nunca vira completo: texto + aviso + intervalo.
                        status.text = if (outcome.partial) {
                            WhisperPartialText.paraOutcome(outcome, ofereceRefinar = false)
                        } else ""
                        // INT-3A §3.5 — parcial originado na NPU também oferece refazer.
                        if (outcome.partial && outcome.phase == "npu" && whisperModel) {
                            val model = LocalAsrCatalog.whisperModelFor(modelId)
                            if (model != null) {
                                offerWhiteWhisperCpuRetry(
                                    file, modelId, model, options,
                                    outcome.message.ifBlank { "falha na rota NPU" },
                                )
                            }
                        }
                    }
                    TranscriptionOutcome.Status.NO_SPEECH -> {
                        transcriptionTaskState = AssistantTaskState.ERROR
                        renderLiveProgress()
                        status.text = "Nenhuma fala reconhecida."
                    }
                    TranscriptionOutcome.Status.CANCELLED -> {
                        status.text = "Transcrição local cancelada."
                    }
                    TranscriptionOutcome.Status.FAILURE -> {
                        transcriptionTaskState = AssistantTaskState.ERROR
                        renderLiveProgress()
                        val reason = outcome.message.ifBlank { "falha desconhecida" }
                        status.text = "Falha local (${outcome.phase}): $reason"
                        if (whisperModel) {
                            val model = LocalAsrCatalog.whisperModelFor(modelId)
                            // INT-3A §3.4 — só a falha originada na NPU oferece CPU;
                            // arquivo/abertura mostram o próprio motivo.
                            if (outcome.phase == "npu" && model != null) {
                                offerWhiteWhisperCpuRetry(file, modelId, model, options, reason)
                            } else {
                                showWhisperOpenError(
                                    reason, modelId,
                                    title = WhisperFailurePolicy.title(outcome.phase),
                                )
                            }
                        }
                    }
                }
                updateProviderOptionVisibility()
            }
        }
    }

    private fun chunkMsForModel(modelId: String): Int = when (modelId) {
        LocalAsrCatalog.N320_ID -> 320
        LocalAsrCatalog.N560_ID -> 560
        else -> 1120
    }

    /**
     * INT-6A §3 — job observável do ao vivo do Whisper. A admissão é em par:
     * todo [WhisperJobService.startJobOutcome] aceito tem um
     * [terminarJobVivoWhisper] no terminal do worker (cancel/erro/fim),
     * inclusive quando a abertura falha. Recusa não sobe serviço nem registra
     * encaminhador (nada órfão).
     */
    private fun iniciarJobVivoWhisper(status: String): Boolean {
        val token = WorkerReservation.Tokens.alocar(SystemClock.elapsedRealtime())
        val admissao = WhisperJobService.startJobOutcome(
            applicationContext,
            token,
            WhisperJobLifecycle.KIND_LIVE,
            status,
        )
        if (admissao == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) return false
        val forwarder: (Long) -> Boolean = { gen ->
            WhisperJobWiring.liveCancel(gen, liveJobToken, liveJobActive) {
                runOnUiThread {
                    if (gen == liveJobToken && liveJobActive) {
                        stopLiveMicTranscription(generateDefinitive = false)
                    }
                }
            }
        }
        liveJobToken = token
        liveJobActive = true
        liveJobCancelForwarder = forwarder
        WhisperJobService.registerCancelForwarder(forwarder)
        // Carregar o modelo e abrir a sessão já é trabalho ativo: o worker
        // precisa estar declarado para o dono não ser substituído no meio.
        WhisperJobService.markWorkerStarted(applicationContext, token)
        Log.i("RemoteSttJob", "live_job_admitido gen=$token")
        return true
    }

    private fun terminarJobVivoWhisper(terminal: String) {
        if (!liveJobActive) return
        val token = liveJobToken
        Log.i("RemoteSttJob", "live_job_terminal gen=$token terminal=$terminal")
        liveJobActive = false
        liveJobCancelForwarder?.let { WhisperJobService.unregisterCancelForwarder(it) }
        liveJobCancelForwarder = null
        liveJobToken = 0L
        if (token > 0L) WhisperJobService.finishJob(token, terminal)
    }

    private fun startLocalLiveMicTranscription(modelId: String, skipEmulatedWarning: Boolean = false) {
        // INT-3A §2.3 — antes de gravar, quando o Streaming emulado foi pedido
        // mas a rota não o admite, avisa que o streaming direto roda e o texto
        // pode faltar. A rota salva não é alterada.
        if (!skipEmulatedWarning && LocalAsrCatalog.isWhisper(modelId) &&
            LocalAsrCatalog.runtimeEnabled(packageName)
        ) {
            val model = LocalAsrCatalog.whisperModelFor(modelId)
            val warn = model?.let { m ->
                val facts = runCatching {
                    WhisperLocalRouteFacts.collectTela(applicationContext, m)
                }.getOrNull()
                val route = facts?.let { f ->
                    when (val c = WhisperSelectorPolicy.choice(
                        m, f, LocalAsrSettings.whisperRouteId(m),
                    )) {
                        is WhisperSelectorPolicy.RouteChoice.Ready -> c.route
                        else -> null
                    }
                }
                val threads = runCatching { WhisperOrtRoute.threadsEfetivos(applicationContext) }.getOrDefault(4)
                val deviceCost = route?.let { r ->
                    runCatching {
                        WhisperBlockMeasurement.deviceCost(
                            LocalAsrHost.benchmarkStore(applicationContext).loadStreamingEntries(),
                            m, r, threads,
                        )
                    }.getOrNull()
                }
                val admission = if (deviceCost != null) {
                    PreviewBlockRouteAdmission.decideWithCost(
                        m.previewModel, route,
                        deviceCost.cost20sMaxS, deviceCost.source,
                        deviceCost.sessionMeasured, deviceCost.note,
                    )
                } else {
                    PreviewBlockRouteAdmission.decide(m.previewModel, route)
                }
                val decision = StreamingEmuladoDecision.decidir(
                    LocalAsrSettings.whisperEmulatedStored(), m.previewModel.label, admission,
                )
                // INT-11 §4.2 — se outra rota do mesmo modelo está pronta e
                // aceita o Streaming emulado, o diálogo diz qual; a rota
                // escolhida nunca é trocada sozinha.
                val sugestaoRota = if (decision.bloqueadoPelaRota && facts != null && route != null) {
                    val prontas = WhisperLocalRoutes.decideAll(m, facts)
                        .filter { it.status == WhisperRouteStatus.PRONTA }
                        .map { it.route }
                        .toSet()
                    val store = runCatching { LocalAsrHost.benchmarkStore(applicationContext) }.getOrNull()
                    val entries = runCatching { store?.loadStreamingEntries() }.getOrNull().orEmpty()
                    StreamingEmuladoHelp.suggestedRoute(m, route, prontas) { r ->
                        val custo = runCatching {
                            WhisperBlockMeasurement.deviceCost(entries, m, r, threads)
                        }.getOrNull()
                        val adm = if (custo != null) {
                            PreviewBlockRouteAdmission.decideWithCost(
                                m.previewModel, r, custo.cost20sMaxS, custo.source,
                                custo.sessionMeasured, custo.note,
                            )
                        } else {
                            PreviewBlockRouteAdmission.decide(m.previewModel, r)
                        }
                        adm.available
                    }?.let { WhisperLocalRoutes.screenName(it) }
                } else {
                    null
                }
                StreamingEmuladoHelp.directModeWarning(decision, admission, route, sugestaoRota)
            }
            if (warn != null) {
                AlertDialog.Builder(this)
                    .setTitle("Streaming direto")
                    .setMessage(warn)
                    .setPositiveButton("Continuar") { _, _ ->
                        startLocalLiveMicTranscription(modelId, skipEmulatedWarning = true)
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
                return
            }
        }
        // Enquanto conclui (T1 recebido, T2 pendente), não aceita gravação nova.
        if (liveFinalizing || localLiveLoading || localLiveSession != null) return
        if (replayPcm == null && ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAudioPermissionAction = AudioPermissionAction.LIVE_TEST
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO_PERMISSION
            )
            return
        }
        if (isProcessing) return
        if (liveFinalizing) {
            status.text = "Ainda concluindo a transcrição ao vivo; use Cancelar para interromper."
            return
        }
        // INT-6A §3 — Whisper local no ao vivo: FGS + wake lock antes de
        // carregar o modelo e gravar. A tela apagada não congela o trabalho.
        if (LocalAsrCatalog.isWhisper(modelId) && LocalAsrCatalog.runtimeEnabled(packageName)) {
            if (!iniciarJobVivoWhisper("Carregando modelo local…")) {
                status.text = "Já há outro trabalho de transcrição em andamento. Espere terminar ou cancele."
                return
            }
        }
        releaseRecorder()
        stopMicrophonePreview()
        clearOutputResult()
        activeMicChannel = SttControlPolicy.MicChannel.RED_STREAM
        wasDiarizationRequested = false
        val generation = ++localLiveGeneration
        localLiveIsWhisper = false
        setWhisperIndicator(null)
        localLiveModelId = modelId
        localLiveT2Handled = false
        localLiveDefinitive = true
        prepareLiveTranscriptUi()
        transcriptionTaskState = AssistantTaskState.RUNNING
        refiningTaskState = AssistantTaskState.IDLE
        renderLiveProgress()
        status.visibility = View.VISIBLE
        status.text = "Carregando modelo local…"
        recordingPanel.visibility = View.VISIBLE
        recordingTimer?.text = "00:00.000"
        handler.removeCallbacks(recordingTicker)
        resetRedAudio(start = true)
        liveTranscribing = true
        livePaused = false
        livePausedAt = 0L
        livePausedAccumulatedMs = 0L
        liveFinalizing = false
        updateTextEditorsLock()
        buttonLiveMicTest?.visibility = View.VISIBLE
        buttonLiveMicTest?.alpha = 1f
        buttonLiveMicTest?.setImageResource(R.drawable.ic_live_pause_yellow)
        buttonLiveMicTest?.contentDescription = "Pausar transcrição ao vivo"
        buttonLiveMicStop?.visibility = View.VISIBLE
        buttonLiveMicStop?.setImageResource(R.drawable.ic_check_green)
        buttonLiveMicStop?.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        buttonLiveMicStop?.contentDescription = "Finalizar transcrição ao vivo"
        updateProviderOptionVisibility()
        val app = applicationContext
        val threads = LocalAsrSettings.nemotronThreads(modelId)
        // INT-3 §3.3 — modelo, rota e idioma do Whisper ficam fixos no clique.
        val whisperModel = LocalAsrCatalog.whisperModelFor(modelId)
        var whisperRoute: PreviewBlockRoute? = null
        var whisperRouteError: String? = null
        if (LocalAsrCatalog.isWhisper(modelId)) {
            if (!LocalAsrCatalog.runtimeEnabled(packageName)) {
                whisperRouteError = "Whisper local desligado nesta versão"
            } else if (whisperModel == null) {
                whisperRouteError = "Modelo Whisper local desconhecido: $modelId"
            } else {
                val facts = runCatching { WhisperLocalRouteFacts.collectTela(app, whisperModel) }.getOrNull()
                if (facts == null) {
                    whisperRouteError = "fatos do aparelho indisponíveis"
                } else {
                    when (val c = WhisperSelectorPolicy.choice(
                        whisperModel, facts, LocalAsrSettings.whisperRouteId(whisperModel),
                    )) {
                        is WhisperSelectorPolicy.RouteChoice.Ready -> whisperRoute = c.route
                        is WhisperSelectorPolicy.RouteChoice.Choose ->
                            whisperRouteError = "mais de uma rota pronta sem escolha (${c.reason})"
                        is WhisperSelectorPolicy.RouteChoice.Unavailable -> whisperRouteError = c.reason
                    }
                }
            }
        }
        val whisperLanguage = selectedLiveLanguage.serverCode
        val whisperEmulated = LocalAsrSettings.whisperEmulatedStored()
        localLiveLoading = true
        LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey("local-live-load")) {
            if (LocalAsrCatalog.isWhisper(modelId)) {
                openWhisperLiveSession(
                    app, modelId, generation, whisperRoute, whisperRouteError,
                    whisperLanguage, whisperEmulated,
                )
                return@submitOnce
            }
            var session: LocalAsrLiveSession? = null
            var lease: LocalAsrOperations.Lease? = null
            var loading: NemotronEngine? = null
            val loadError = try {
                lease = LocalAsrOperations.reserve { generation != localLiveGeneration }
                check(LocalAsrHost.installer(app).packageInstalled(LocalAsrHost.packageForRoute(modelId), LocalAsrHost.manifest(app))) {
                    "Pacote indisponível: $modelId"
                }
                val engine = LocalAsrEngines.createNemotron(
                    LocalAsrHost.runtime(app),
                    modelId,
                    chunkMsForModel(modelId),
                    threads
                ) { stable, tail ->
                    if (generation == localLiveGeneration) {
                        runOnUiThread {
                            if (generation == localLiveGeneration && !isFinishing && !isDestroyed) {
                                val text = listOf(stable, tail)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" ")
                                liveTranscriptTextView.setText(text)
                            }
                        }
                    }
                }
                loading = engine
                check(generation == localLiveGeneration) { "Sessão cancelada" }
                val started = engine.start()
                if (started.status == TranscriptionOutcome.Status.FAILURE) {
                    started.message
                } else {
                    val spoolDir = File(app.cacheDir, "asr-local-live").apply { mkdirs() }
                    session = LocalAsrLiveSession(engine, spoolDir, reservation = lease)
                    null
                }
            } catch (error: LinkageError) {
                error.javaClass.simpleName
            } catch (error: Exception) {
                error.message ?: error.javaClass.simpleName
            } finally {
                if (session == null) {
                    try { loading?.close() } finally { lease?.close() }
                }
            }
            runOnUiThread {
                if (generation != localLiveGeneration || isFinishing || isDestroyed) {
                    session?.requestCancel()
                    return@runOnUiThread
                }
                localLiveLoading = false
                val readySession = session
                if (readySession == null) {
                    applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.MOTOR_LOCAL_NAO_WHISPER)
                    status.text = "Falha ao carregar modelo local: ${loadError ?: "erro desconhecido"}"
                    return@runOnUiThread
                }
                localLiveSession = readySession
                liveTimerStarted = true
                recordingStartedAt = SystemClock.elapsedRealtime()
                handler.post(recordingTicker)
                status.text = "Ouvindo e transcrevendo localmente…"
                liveThread = Thread { runLocalLiveMicLoop(readySession, generation) }
                    .also { it.start() }
            }
        }
    }

    /**
     * INT-9 §2 — aplicação única da regra [LocalLiveOpenFailure] aos três
     * caminhos que mostram "Falha ao carregar modelo local" (rota do Whisper
     * ausente, abertura do Whisper recusada e falha do motor local que não é
     * Whisper): encerra a carga e a transcrição, põe a tarefa em ERROR (o
     * indicador mostra "ERRO Transcrevendo", como nos outros caminhos de
     * falha da tela) e destrava as caixas de texto. Texto de status, diálogo
     * e fim do job continuam específicos de cada caminho.
     */
    private fun applyLocalLiveOpenFailure(path: LocalLiveOpenFailure.Path) {
        val outcome = LocalLiveOpenFailure.afterFailure(path)
        localLiveLoading = outcome.loading
        liveTranscribing = outcome.transcribing
        activeMicChannel = null
        resetLiveMicButtons()
        transcriptionTaskState = outcome.taskState
        renderLiveProgress()
        updateTextEditorsLock()
        updateProviderOptionVisibility()
    }

    private fun openWhisperLiveSession(
        app: android.content.Context,
        modelId: String,
        generation: Int,
        route: PreviewBlockRoute?,
        routeError: String?,
        language: String,
        emulated: Boolean?,
    ) {
        if (route == null) {
            val reason = routeError?.ifBlank { null } ?: "Rota do Whisper indisponível: escolha uma rota nos seletores."
            runOnUiThread {
                if (generation != localLiveGeneration || isFinishing || isDestroyed) {
                    terminarJobVivoWhisper("CANCELLED")
                    return@runOnUiThread
                }
                applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.ROTA_AUSENTE)
                status.text = "Falha ao carregar modelo local: $reason"
                showWhisperOpenError(reason, modelId)
                terminarJobVivoWhisper("ERROR")
            }
            return
        }
        val opened = try {
            WhisperLiveSessions.open(
                app = app,
                modelId = modelId,
                language = language,
                emulatedPreference = emulated,
                routeOverride = route,
                cancelled = { generation != localLiveGeneration || isFinishing || isDestroyed },
            )
        } catch (t: Throwable) {
            WhisperLiveSessions.Open.Refused(t.message ?: t.javaClass.simpleName)
        }
        runOnUiThread {
            if (generation != localLiveGeneration || isFinishing || isDestroyed) {
                (opened as? WhisperLiveSessions.Open.Ready)?.session?.requestCancel()
                terminarJobVivoWhisper("CANCELLED")
                return@runOnUiThread
            }
            localLiveLoading = false
            when (opened) {
                is WhisperLiveSessions.Open.Refused -> {
                    applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.ABERTURA_RECUSADA)
                    status.text = "Falha ao carregar modelo local: ${opened.reason}"
                    showWhisperOpenError(opened.reason, modelId)
                    terminarJobVivoWhisper("ERROR")
                }
                is WhisperLiveSessions.Open.Ready -> {
                    val session = opened.session
                    localLiveSession = session
                    localLiveIsWhisper = true
                    localLiveModelId = modelId
                    localLiveT2Handled = false
                    localLiveDefinitive = true
                    setWhisperIndicator(WhisperLiveIndicatorState.RUNNING)
                    renderLiveProgress()
                    session.setPreviewSink(whisperLiveSink(session))
                    liveTimerStarted = true
                    recordingStartedAt = SystemClock.elapsedRealtime()
                    handler.post(recordingTicker)
                    status.text = "Ouvindo e transcrevendo localmente…"
                    if (liveJobActive) {
                        WhisperJobService.updateStatus(
                            app, liveJobToken, "Ouvindo e transcrevendo localmente…",
                        )
                    }
                    liveThread = Thread { runLocalLiveMicLoop(session, generation) }
                        .also { it.start() }
                }
            }
        }
    }

    /** Entrada interna do APK isolado: não aceita intent, arquivo externo ou rota remota. */
    private var replayPcm: ShortArray? = null
    @Volatile internal var replaySamples = 0
        private set
    @Volatile internal var replayFinals = 0
        private set

    internal fun injectLocalReplay(samples: ShortArray) {
        check(packageName.endsWith(".asracceptance") && samples.isNotEmpty())
        check(!recordingActive && !liveTranscribing && !liveFinalizing)
        replaySamples = 0
        replayPcm = samples.copyOf()
    }

    private fun replayAudio(samples: ShortArray, active: () -> Boolean, paused: () -> Boolean, accept: (ShortArray) -> Boolean) {
        var offset = 0
        while (active() && offset < samples.size) {
            if (paused()) {
                Thread.sleep(10)
                continue
            }
            val end = minOf(samples.size, offset + 1600)
            if (accept(samples.copyOfRange(offset, end))) {
                offset = end
                replaySamples = offset
            }
            Thread.sleep(100)
        }
    }

    private fun runLocalLiveMicLoop(session: LocalAsrLive, generation: Int) {
        replayPcm?.let { samples ->
            try {
                val capture = redAudio
                replayAudio(samples, { liveTranscribing && generation == localLiveGeneration }, { livePaused }) { chunk ->
                    session.offer(chunk).also { if (it) capture?.append(chunk) }
                }
            } finally { session.producerClose() }
            return
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread { status.text = "Permissão do microfone removida." }
            stopLiveMicTranscription(generateDefinitive = false)
            return
        }
        val sampleRate = 16000
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            runOnUiThread { status.text = "Microfone indisponível." }
            stopLiveMicTranscription(generateDefinitive = false)
            return
        }
        val capture = redAudio
        runLocalLiveAudioLoop(
            session = session,
            onAccepted = { capture?.append(it) },
            createRecorder = {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer * 2, sampleRate * 2)
                ).also { recorder -> liveAudioRecord = recorder }
            },
            isActive = { liveTranscribing && generation == localLiveGeneration },
            isPaused = { livePaused },
            onRejected = {
                runOnUiThread {
                    if (generation == localLiveGeneration) stopLocalLiveMicTranscription(true)
                }
            },
            onFailure = {
                runOnUiThread {
                    if (generation == localLiveGeneration) stopLocalLiveMicTranscription(true)
                }
            },
            onRecorderReleased = { recorder ->
                if (liveAudioRecord == recorder) liveAudioRecord = null
            }
        )
    }

    private fun stopLocalLiveMicTranscription(generateDefinitive: Boolean) {
        val session = localLiveSession ?: return
        if (liveFinalizing) {
            if (!generateDefinitive) {
                // INT-4 §2.2 — refazer pedido durante a conclusão: o T2 é
                // cancelado e o pedido de refazer com o áudio gravado vira o
                // caminho não definitivo do finalize (nunca é descartado).
                if (localLiveIsWhisper && pendingWhisperCpuFileRoute != null) {
                    localLiveDefinitive = false
                }
                session.requestCancel()
            }
            return
        }
        liveFinalizing = true
        localLiveDefinitive = generateDefinitive
        localLiveT2Handled = false
        localLiveGeneration += 1
        val generation = localLiveGeneration
        val producer = liveThread
        val whisper = localLiveIsWhisper
        liveTranscribing = false
        updateTextEditorsLock()
        livePaused = false
        livePausedAt = 0L
        try {
            liveAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        handler.removeCallbacks(recordingTicker)
        resetLiveMicButtons()
        if (whisper && generateDefinitive) {
            showConclusionCancelButton()
            setWhisperIndicator(WhisperLiveIndicatorState.CONCLUSION)
            renderLiveProgress()
        }
        if (!generateDefinitive) session.requestCancel()
        Thread {
            producer?.join()
            if (whisper) {
                // INT-3 §3.3 — no Whisper o T1 só é exibido; o texto final (T2)
                // é a única fonte gravada na tela. Em conclusão continua visível
                // e o Parar/Cancelar seguem aceitos.
                try {
                    if (generateDefinitive) {
                        val t1 = session.stop()
                        val pending = WhisperRedLivePolicy.fromStop(t1)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (localLiveSession === session && liveFinalizing) {
                                status.text = pending.statusText
                            }
                        }
                    } else {
                        val outcome = session.cancel()
                        runOnUiThread {
                            if (isFinishing || isDestroyed) {
                                // INT-6A §3 — a tela saiu antes do terminal: o job
                                // não pode ficar órfão. Só termina aqui porque a
                                // Activity está indo embora (não há sessão nova).
                                terminarJobVivoWhisper(
                                    WhisperJobWiring.liveTerminal(localLiveDefinitive, outcome),
                                )
                                return@runOnUiThread
                            }
                            if (localLiveSession === session) {
                                finalizeLocalLiveWhisper(session, outcome, outcome.text)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    val failure = TranscriptionOutcome.failure(
                        "sessao", t.message ?: t.javaClass.simpleName,
                    )
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            terminarJobVivoWhisper("ERROR")
                        }
                        if (localLiveSession === session) {
                            finalizeLocalLiveWhisper(session, failure, "")
                        }
                    }
                }
            } else {
                val outcome = if (generateDefinitive) {
                    session.stop()
                } else {
                    session.cancel()
                }
                runOnUiThread {
                    if (generation != localLiveGeneration || isFinishing || isDestroyed) return@runOnUiThread
                    localLiveSession = null
                    liveThread = null
                    liveFinalizing = false
                    if (generateDefinitive) offerRefinement(redAudio) else resetRedAudio()
                    updateTextEditorsLock()
                    activeMicChannel = null
                    if (!generateDefinitive) {
                        status.text = "Transcrição ao vivo encerrada."
                        updateProviderOptionVisibility()
                        return@runOnUiThread
                    }
                    when (outcome.status) {
                        TranscriptionOutcome.Status.SUCCESS,
                        TranscriptionOutcome.Status.NO_SPEECH -> {
                            val text = outcome.text.trim()
                            wasDiarizationRequested = false
                            storeReceivedTranscription(text)
                            if (replayPcm != null) replayFinals++
                            if (text.isNotBlank()) {
                                synchronized(liveTranscriptText) {
                                    liveTranscriptText.clear()
                                    liveTranscriptText.append(text)
                                }
                                synchronized(grokLiveFinalSegments) {
                                    grokLiveFinalSegments.clear()
                                    grokLivePartialSegment = ""
                                    grokTranscriptPrefix = ""
                                }
                                liveDraftText = ""
                            }
                            progressPhase = ProgressPhase.TRANSCRIPTION
                            transcriptionTaskState = AssistantTaskState.DONE
                            refiningTaskState = AssistantTaskState.DONE
                            renderLiveProgress()
                            status.text = ""
                            finishLiveTranscriptOutput(null)
                        }
                        TranscriptionOutcome.Status.CANCELLED -> {
                            status.text = "Transcrição ao vivo encerrada."
                        }
                        TranscriptionOutcome.Status.FAILURE -> {
                            transcriptionTaskState = AssistantTaskState.ERROR
                            renderLiveProgress()
                            status.text = "Falha local (${outcome.phase}): ${outcome.message}"
                        }
                    }
                    updateProviderOptionVisibility()
                }
            }
        }.start()
    }

    /** Sink da sessão Whisper do microfone vermelho (T1 só avisa; T2 grava). */
    private fun whisperLiveSink(session: LocalAsrLive): PreviewSink = object : PreviewSink {
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
            runOnUiThread {
                if (localLiveSession === session && !isFinishing && !isDestroyed) {
                    liveTranscriptTextView.setText(display.fullText)
                    liveTranscriptTextView.setMinLines(5)
                    liveTranscriptTextView.visibility = View.VISIBLE
                    // INT-4 §2.6 — texto final em conclusão: o indicador perto do
                    // texto diz "Em conclusão…" e o status acompanha.
                    if (inConclusion && liveFinalizing) {
                        setWhisperIndicator(WhisperLiveIndicatorState.CONCLUSION)
                        renderLiveProgress()
                        status.text = "Em conclusão…"
                    }
                }
            }
        }

        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}

        override fun onConclusionPending(t1: TranscriptionOutcome) {
            runOnUiThread {
                if (localLiveSession === session && !isFinishing && !isDestroyed && liveFinalizing) {
                    setWhisperIndicator(WhisperLiveIndicatorState.CONCLUSION)
                    renderLiveProgress()
                    status.text = "Em conclusão…"
                }
            }
        }

        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            runOnUiThread {
                if (localLiveSession === session && !isFinishing && !isDestroyed) {
                    finalizeLocalLiveWhisper(session, outcome, finalText)
                }
            }
        }

        override fun onRouteFailure(route: String, reason: String) {
            runOnUiThread {
                if (localLiveSession === session && !isFinishing && !isDestroyed) {
                    handleWhisperRouteFailure(reason)
                }
            }
        }

        override fun onRouteNotice(route: String, reason: String) {
            runOnUiThread {
                if (localLiveSession === session && !isFinishing && !isDestroyed) {
                    // Aviso distinto de falha (trecho refeito na CPU por limite).
                    status.text = "Aviso de rota: $reason"
                    Toast.makeText(this@RemoteSttActivity, "Aviso: $reason", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun finalizeLocalLiveWhisper(
        session: LocalAsrLive,
        outcome: TranscriptionOutcome,
        finalText: String,
    ) {
        if (localLiveT2Handled) return
        if (localLiveSession !== session) return
        localLiveT2Handled = true
        terminarJobVivoWhisper(WhisperJobWiring.liveTerminal(localLiveDefinitive, outcome))
        localLiveSession = null
        liveThread = null
        localLiveLoading = false
        liveFinalizing = false
        liveTranscribing = false
        livePaused = false
        livePausedAt = 0L
        handler.removeCallbacks(recordingTicker)
        try {
            liveAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        resetLiveMicButtons()
        updateTextEditorsLock()
        activeMicChannel = null
        val cpuFileRoute = pendingWhisperCpuFileRoute
        pendingWhisperCpuFileRoute = null
        val modelIdAtEnd = localLiveModelId
        val wasDefinitive = localLiveDefinitive
        localLiveIsWhisper = false
        localLiveModelId = null
        if (!wasDefinitive) {
            localLiveGeneration += 1
            if (cpuFileRoute != null && modelIdAtEnd != null) {
                // INT-3A §3.2 — preserva a gravação: refaz o áudio já gravado
                // na CPU como arquivo; o texto anterior fica até o novo completo.
                startWhisperRedFileRetry(cpuFileRoute, modelIdAtEnd)
                return
            }
            resetRedAudio()
            setWhisperIndicator(WhisperLiveIndicator.fromOutcome(outcome))
            renderLiveProgress()
            status.text = "Transcrição ao vivo encerrada."
            updateProviderOptionVisibility()
            return
        }
        offerRefinement(redAudio)
        when (outcome.status) {
            TranscriptionOutcome.Status.SUCCESS,
            TranscriptionOutcome.Status.NO_SPEECH -> {
                val saved = WhisperRedLivePolicy.fromFinal(
                    outcome, finalText, ofereceRefinar = redAudio != null,
                ) ?: return
                setWhisperIndicator(WhisperLiveIndicatorState.DONE)
                val text = saved.text
                wasDiarizationRequested = false
                storeReceivedTranscription(text)
                if (replayPcm != null) replayFinals++
                if (text.isNotBlank()) {
                    synchronized(liveTranscriptText) {
                        liveTranscriptText.clear()
                        liveTranscriptText.append(text)
                    }
                    synchronized(grokLiveFinalSegments) {
                        grokLiveFinalSegments.clear()
                        grokLivePartialSegment = ""
                        grokTranscriptPrefix = ""
                    }
                    liveDraftText = ""
                }
                progressPhase = ProgressPhase.TRANSCRIPTION
                transcriptionTaskState = AssistantTaskState.DONE
                refiningTaskState = AssistantTaskState.DONE
                renderLiveProgress()
                status.text = saved.warning
                finishLiveTranscriptOutput(null, saved.warning)
            }
            TranscriptionOutcome.Status.CANCELLED -> {
                setWhisperIndicator(WhisperLiveIndicatorState.CANCELLED)
                renderLiveProgress()
                status.text = "Transcrição ao vivo encerrada."
            }
            TranscriptionOutcome.Status.FAILURE -> {
                setWhisperIndicator(WhisperLiveIndicatorState.FAILED)
                transcriptionTaskState = AssistantTaskState.ERROR
                renderLiveProgress()
                // INT-3A §3.8 — o texto já transcrito fica na tela, marcado como
                // parcial; o título corresponde à falha (nunca o de abertura).
                val partialText = finalText.trim().ifEmpty {
                    liveTranscriptTextView.text?.toString()?.trim().orEmpty()
                }
                if (partialText.isNotBlank()) {
                    liveTranscriptTextView.setText(partialText)
                    liveTranscriptTextView.setMinLines(5)
                    liveTranscriptTextView.visibility = View.VISIBLE
                    status.text = WhisperFailurePolicy.partialStatus(
                        outcome.phase, outcome.message, ofereceRefinar = redAudio != null,
                    )
                } else {
                    status.text = "Falha local (${outcome.phase}): ${outcome.message}"
                }
                showWhisperOpenError(
                    WhisperPartialText.causaDaFalha(outcome.phase, outcome.message),
                    modelIdAtEnd,
                    title = WhisperFailurePolicy.title(outcome.phase),
                )
            }
        }
        updateProviderOptionVisibility()
    }

    private fun handleWhisperRouteFailure(reason: String) {
        val model = LocalAsrCatalog.whisperModelFor(localLiveModelId) ?: run {
            status.text = "Falha na rota: $reason"
            return
        }
        val facts = runCatching { WhisperLocalRouteFacts.collectTela(applicationContext, model) }.getOrNull()
        val retry = if (facts == null) {
            WhisperSelectorPolicy.CpuRetry.None
        } else {
            WhisperSelectorPolicy.cpuRetry(model, facts)
        }
        when (retry) {
            WhisperSelectorPolicy.CpuRetry.None -> {
                status.text = "Falha na rota: $reason (nenhuma rota de CPU pronta)"
                Toast.makeText(
                    this,
                    "Falha na rota: $reason. Nenhuma rota de CPU pronta.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            is WhisperSelectorPolicy.CpuRetry.Confirm -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$reason\n\nO trecho ficou parcial. Refazer na ${retry.option.label}?\n" +
                        "A rota salva não será alterada.")
                    .setPositiveButton("Refazer na CPU") { _, _ -> requestWhisperCpuRetry(retry.option.route) }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
            is WhisperSelectorPolicy.CpuRetry.Choose -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$reason\n\nO trecho ficou parcial. Refazer na CPU? Escolha a rota:")
                    .setPositiveButton("Escolher rota") { _, _ ->
                        val labels = retry.options.map { it.label }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle("Rota de CPU para refazer")
                            .setItems(labels) { _, which ->
                                requestWhisperCpuRetry(retry.options[which].route)
                            }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
        }
    }

    /**
     * Refazer na CPU: rota só desta sessão, nunca gravada em preferências.
     * INT-3A §3.2 — encerra a captura e refaz o áudio já gravado como arquivo;
     * nunca descarta a gravação nem começa outra gravação.
     */
    private fun requestWhisperCpuRetry(route: PreviewBlockRoute) {
        pendingWhisperCpuFileRoute = route
        if (localLiveSession != null) {
            stopLocalLiveMicTranscription(generateDefinitive = false)
        } else {
            val modelId = localLiveModelId ?: currentSttState().streamId
            val pending = pendingWhisperCpuFileRoute
            pendingWhisperCpuFileRoute = null
            if (pending != null) startWhisperRedFileRetry(pending, modelId)
        }
    }

    /** INT-3A §3.2 — transcrição na CPU do áudio já gravado; preserva o texto até o novo completo. */
    private fun startWhisperRedFileRetry(route: PreviewBlockRoute, modelId: String) {
        if (isFinishing || isDestroyed) return
        val audio = redAudio
        val file = audio?.finish()
        val model = LocalAsrCatalog.whisperModelFor(modelId)
        if (audio == null || file == null || model == null) {
            status.text = "Áudio gravado indisponível para refazer na CPU; texto anterior preservado."
            return
        }
        val app = applicationContext
        val previousText = liveTranscriptTextView.text?.toString().orEmpty()
        val baseOptions = snapshotLocalOptions(listOf(modelId))
        val retryOptions = baseOptions.copy(
            whisperRoutes = baseOptions.whisperRoutes + (model.key to route),
            whisperErrors = baseOptions.whisperErrors - model.key,
        )
        redRetryCancel.set(false)
        val cancelled = { redRetryCancel.get() || isFinishing || isDestroyed }
        refiningAudio = true
        setProcessing(true)
        buttonLiveMicStop?.isEnabled = false
        updateTextEditorsLock()
        status.text = "Refazendo na CPU o áudio gravado…"
        setWhisperIndicator(WhisperLiveIndicatorState.RETRYING)
        renderLiveProgress()
        liveThread = Thread {
            var openFailure: String? = null
            val outcome = try {
                LocalAsrOperations.reserve(cancelled).use {
                    val engine = try {
                        openOffline(app, modelId, retryOptions, cancelled)
                    } catch (error: Exception) {
                        openFailure = error.message ?: error.javaClass.simpleName
                        null
                    }
                    if (engine == null) {
                        TranscriptionOutcome.failure(
                            "load", openFailure ?: "falha ao abrir o modelo na CPU",
                        )
                    } else {
                        try {
                            engine.transcribe(file, cancelled) { }
                        } finally {
                            engine.close()
                        }
                    }
                }
            } catch (_: CancellationException) {
                TranscriptionOutcome.cancelled()
            } catch (error: Exception) {
                TranscriptionOutcome.failure(
                    "transcricao", error.message ?: error.javaClass.simpleName,
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (redAudio !== audio) return@runOnUiThread
                val wasCancelled = redRetryCancel.get()
                val effective = if (wasCancelled) TranscriptionOutcome.cancelled() else outcome
                val decision = WhisperRedCpuRetry.decide(previousText, effective, ofereceRefinar = true)
                status.text = decision.status
                if (decision.replaceText && decision.newText != null) {
                    wasDiarizationRequested = false
                    storeReceivedTranscription(decision.newText)
                }
                setWhisperIndicator(WhisperLiveIndicator.fromOutcome(effective))
                renderLiveProgress()
                refiningAudio = false
                redRetryCancel.set(false)
                setProcessing(false)
                buttonLiveMicStop?.isEnabled = true
                updateTextEditorsLock()
                updateProviderOptionVisibility()
                offerRefinement(audio)
            }
        }.also { it.start() }
    }

    /** Falha da NPU no arquivo/branco: refazer na CPU só com confirmação (rota salva intacta). */
    private fun offerWhiteWhisperCpuRetry(
        file: File,
        modelId: String,
        model: WhisperLocalModel,
        options: LocalOptions,
        reason: String,
    ) {
        if (isFinishing || isDestroyed) return
        val facts = runCatching { WhisperLocalRouteFacts.collectTela(applicationContext, model) }.getOrNull()
        val retry = if (facts == null) {
            WhisperSelectorPolicy.CpuRetry.None
        } else {
            WhisperSelectorPolicy.cpuRetry(model, facts)
        }
        fun retryWith(route: PreviewBlockRoute) {
            val retryOptions = options.copy(
                whisperRoutes = options.whisperRoutes + (model.key to route),
                whisperErrors = options.whisperErrors - model.key,
            )
            runWhiteLocalTranscription(file, modelId, retryOptions)
        }
        when (retry) {
            WhisperSelectorPolicy.CpuRetry.None -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$reason\n\nNenhuma rota de CPU pronta para refazer.")
                    .setPositiveButton("Modelos locais") { _, _ ->
                        showWhisperOpenError(reason, modelId)
                    }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
            is WhisperSelectorPolicy.CpuRetry.Confirm -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$reason\n\nRefazer na ${retry.option.label}?\n" +
                        "A rota salva não será alterada.")
                    .setPositiveButton("Refazer na CPU") { _, _ -> retryWith(retry.option.route) }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
            is WhisperSelectorPolicy.CpuRetry.Choose -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$reason\n\nRefazer na CPU? Escolha a rota:")
                    .setPositiveButton("Escolher rota") { _, _ ->
                        val labels = retry.options.map { it.label }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle("Rota de CPU para refazer")
                            .setItems(labels) { _, which -> retryWith(retry.options[which].route) }
                            .setNegativeButton("Continuar", null)
                            .show()
                    }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
        }
    }

    private fun showWhisperOpenError(
        reason: String,
        modelId: String?,
        title: String = WhisperFailurePolicy.TITLE_OPEN,
    ) {
        if (isFinishing || isDestroyed) return
        val id = modelId ?: WhisperLocalModel.TINY.offlineId
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(reason.ifBlank { "Falha ao abrir o Whisper local." })
            .setPositiveButton("Modelos locais") { _, _ ->
                val category = if (LocalAsrCatalog.purposeFor(id) == LocalAsrCatalog.Purpose.RED_STREAM) {
                    LocalAsrModelsActivity.CATEGORY_STREAMING
                } else {
                    LocalAsrModelsActivity.CATEGORY_OFFLINE
                }
                startActivity(
                    Intent(this, LocalAsrModelsActivity::class.java)
                        .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, category)
                )
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private class RequestOptions(
        val credentialFingerprint: ByteArray?,
        val diarize: Boolean,
        val timestamps: Boolean,
        val keywords: List<String>,
        val deepgram: String?,
        val assemblyRest: Pair<Boolean, String?>,
        val assemblyWs: List<String>,
        val elevenRest: String?,
        val elevenWs: Pair<String?, List<String>>,
        val grok: String?,
        val muse: List<String>,
        val gemini: List<String>,
        val alibaba: List<String>?,
        val nemotron: String?,
        val geminiTimestamps: Boolean
    )

    private fun captureOptions(config: TranscriptionModelStore.Config, streaming: Boolean = false): RequestOptions {
        val provider = when {
            config.isGrokApi -> "grok"
            config.isDeepgramApi -> "deepgram"
            config.isAssemblyaiApi -> "assemblyai"
            config.isElevenlabsApi -> "elevenlabs"
            config.isMetamuseApi -> "metamuse"
            config.isGeminiApi -> "gemini"
            config.isAlibabaApi -> "alibaba"
            else -> null
        }
        val supportsDiarize = provider?.let { SttDiarization.supportsDiarize(it, isLive = streaming) }
            ?: (config.name == TranscriptionModelStore.SERVER_NAME && !transcriptionMode)
        return RequestOptions(
            credentialFingerprint = routeCredential(config)?.let(::credentialFingerprint),
            diarize = (diarizeMemory || checkboxLiveDiarize.isChecked) && supportsDiarize,
            timestamps = isLiveTimestampsChecked(),
            keywords = if (provider != null && SttKeywords.supportsKeywords(provider)) activeSttKeywords().toList() else emptyList(),
            deepgram = if (config.isDeepgramApi) SttLanguageSettings.deepgramLanguageParam() else null,
            assemblyRest = if (config.isAssemblyaiApi && !streaming) SttLanguageSettings.assemblyaiRestLanguage() else false to null,
            assemblyWs = if (config.isAssemblyaiApi && streaming) SttLanguageSettings.assemblyaiWsLanguageCodes().toList() else emptyList(),
            elevenRest = if (config.isElevenlabsApi && !streaming) SttLanguageSettings.elevenlabsRestLanguageCode() else null,
            elevenWs = if (config.isElevenlabsApi && streaming) SttLanguageSettings.elevenlabsWsLanguage() else null to emptyList(),
            grok = if (config.isGrokApi) SttLanguageSettings.grokLanguageParam() else null,
            muse = if (config.isMetamuseApi) SttLanguageSettings.museLanguageBias().toList() else emptyList(),
            gemini = if (config.isGeminiApi) SttLanguageSettings.geminiLanguageCodes().toList() else emptyList(),
            alibaba = if (config.isAlibabaApi) SttLanguageSettings.alibabaLanguageHints()?.toList() else null,
            nemotron = if (provider == null) SttLanguageSettings.nemotronLanguageParam() else null,
            geminiTimestamps = checkboxGeminiTimestamps?.isChecked == true
        )
    }

    private fun routeCredential(config: TranscriptionModelStore.Config): String? = when {
        config.isGrokApi -> GrokApiSettings.apiKey()
        config.isDeepgramApi -> GrokApiSettings.deepgramApiKey()
        config.isAssemblyaiApi -> GrokApiSettings.assemblyaiApiKey()
        config.isElevenlabsApi -> GrokApiSettings.elevenlabsApiKey()
        config.isMetamuseApi -> GrokApiSettings.metamuseApiKey()
        config.isGeminiApi -> GrokApiSettings.googleAiStudioApiKey()
        config.isAlibabaApi -> GrokApiSettings.alibabaApiKey()
        else -> null
    }

    private fun credentialFingerprint(value: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun routeAuthorized(config: TranscriptionModelStore.Config, options: RequestOptions): Boolean {
        if (TranscriptionModelStore.exactConfig(config.name) == null) return false
        val current = routeCredential(config)
        val expected = options.credentialFingerprint
        return if (current == null) expected == null
        else expected != null && java.security.MessageDigest.isEqual(expected, credentialFingerprint(current))
    }

    private data class LocalOptions(
        val backend: String = LocalAsrSettings.qualcommBackend(),
        val qThreads: Int = LocalAsrSettings.qualcommThreads(),
        // Snapshot por variante (CPU/NPU independentes, fallback legado):
        // capturado uma vez aqui, nunca consultado por arquivo no lote.
        val cpuThreads: Int = LocalAsrSettings.qualcommThreadsFor("cpu"),
        val npuThreads: Int = LocalAsrSettings.qualcommThreadsFor("npu"),
        val tagThreads: Int = LocalAsrSettings.tagarelaThreads(),
        val parakeetPtBr30sThreads: Int = LocalAsrSettings.parakeetPtBr30sThreads(),
        val cores: Int = LocalAsrSettings.cores(),
        /** INT-3 §3.2 — idioma e rota do Whisper fixados no clique. */
        val whisperLanguage: String = "pt",
        val whisperRoutes: Map<String, PreviewBlockRoute> = emptyMap(),
        val whisperErrors: Map<String, String> = emptyMap(),
    )

    /**
     * INT-3A §3.3 — pedido de refazer no lote: resultados anteriores (para
     * preservar os demais) + células (modelo → índices de entrada) que falharam
     * ou ficaram parciais na NPU.
     */
    private data class BatchRetry(
        val results: SttBatchPlan.BatchResults,
        val cells: Map<String, Set<Int>>,
    )

    private fun snapshotLocalOptions(modelIds: Collection<String>): LocalOptions {
        val enabled = LocalAsrCatalog.runtimeEnabled(packageName)
        val routes = LinkedHashMap<String, PreviewBlockRoute>()
        val errors = LinkedHashMap<String, String>()
        if (enabled) {
            for (modelId in modelIds.distinct()) {
                val model = LocalAsrCatalog.whisperModelFor(modelId) ?: continue
                val facts = runCatching { WhisperLocalRouteFacts.collectTela(this, model) }.getOrNull()
                if (facts == null) {
                    errors[model.key] = "fatos do aparelho indisponíveis"
                    continue
                }
                val stored = LocalAsrSettings.whisperRouteId(model)
                when (val c = WhisperSelectorPolicy.choice(model, facts, stored)) {
                    is WhisperSelectorPolicy.RouteChoice.Ready -> routes[model.key] = c.route
                    is WhisperSelectorPolicy.RouteChoice.Choose ->
                        errors[model.key] = "mais de uma rota pronta sem escolha (${c.reason})"
                    is WhisperSelectorPolicy.RouteChoice.Unavailable -> errors[model.key] = c.reason
                }
            }
        } else {
            for (modelId in modelIds.distinct()) {
                LocalAsrCatalog.whisperModelFor(modelId)?.let { errors[it.key] = "Whisper local desligado nesta versão" }
            }
        }
        return LocalOptions(
            whisperLanguage = selectedLiveLanguage.serverCode,
            whisperRoutes = routes,
            whisperErrors = errors,
        )
    }
    private var whiteLocalOptions: LocalOptions? = null
    private var whiteOptions: RequestOptions? = null
    @Volatile private var liveOptions: RequestOptions? = null
    private var whiteRouteId: String? = null
    private var whiteRemoteConfig: TranscriptionModelStore.Config? = null
    @Volatile private var liveRemoteConfig: TranscriptionModelStore.Config? = null

    private fun startMicrophoneRecording() {
        beginOtherTaskProgress()
        if (replayPcm != null) check(isOfflineLocalId(currentSttState().restId))
        if (replayPcm == null && ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAudioPermissionAction = AudioPermissionAction.RECORD_FILE
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO_PERMISSION
            )
            return
        }
        val routeId = currentSttState().restId
        val routeConfig = TranscriptionModelStore.exactConfig(routeId)
        if (!isOfflineLocalId(routeId) && routeConfig == null) {
            status.text = "Modelo indisponível: $routeId — selecione outro."
            return
        }
        resetRedAudio()
        releaseRecorder()
        whiteRouteId = routeId
        whiteRemoteConfig = routeConfig
        whiteOptions = routeConfig?.let { captureOptions(it) }
        whiteLocalOptions = if (routeConfig == null) snapshotLocalOptions(listOf(routeId)) else null
        releasePreviewPlayers()
        clearOutputResult()
        selectedItems.clear()
        whiteMicSelection = false
        checkboxOnlyConvert?.isChecked = false
        checkboxOnlyVad?.isChecked = false
        checkboxSendZip?.isChecked = false
        selectedPrepareMode = PrepareMode.READY
        updatePrepareModeButtons()
        showSinglePreview(null)
        prepareWhiteRecordingUi()
        recordingPanel.visibility = View.VISIBLE
        buttonSaveRecording?.visibility = View.GONE
        recordingTimer?.text = "00:00.000"
        val stamp = System.currentTimeMillis()
        recordingFile = File(cacheDir, "granite_speech_gravacao_$stamp.wav")
        recordingPcmFile = File(cacheDir, "granite_speech_gravacao_$stamp.pcm")
        recordingActive = true
        activeMicChannel = SttControlPolicy.MicChannel.WHITE_REST
        updateProviderOptionVisibility()
        recordingPaused = false
        updateTextEditorsLock()
        recordingStartedAt = SystemClock.elapsedRealtime()
        livePausedAt = 0L
        livePausedAccumulatedMs = 0L
        buttonRecordingAction?.setImageResource(R.drawable.ic_check_green)
        buttonRecordingAction?.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        buttonRecordingAction?.contentDescription = "Parar gravação"
        buttonLiveMicTest?.visibility = View.VISIBLE
        buttonLiveMicTest?.alpha = 1f
        buttonLiveMicTest?.contentDescription = "Pausar gravação"
        status.text = ""
        handler.post(recordingTicker)
        recordingThread = Thread { recordWhiteMicrophonePcm() }.also { it.start() }
    }

    private fun stopMicrophoneRecording() {
        recordingActive = false
        updateTextEditorsLock()
        // Espera a thread de gravação terminar (ela própria para o AudioRecord
        // e fecha o stream do PCM). O stop() aqui é só um fallback defensivo.
        recordingThread?.join(5_000)
        if (recordingThread?.isAlive == true) {
            runCatching { recordingAudioRecord?.stop() }
            recordingThread?.join(2_000)
        }
        recordingThread = null
        recordingAudioRecord = null
        recordingPaused = false
        buttonLiveMicTest?.visibility = View.INVISIBLE
        buttonLiveMicTest?.alpha = 1f
        val file = recordingFile
        val pcmFile = recordingPcmFile
        if (file != null && pcmFile?.exists() == true && pcmFile.length() > 0L) {
            writeWavFile(file, pcmFile, WHITE_RECORDING_SAMPLE_RATE)
        }
        pcmFile?.delete()
        recordingPcmFile = null
        resetRecordingButton()
        if (file == null || !file.exists() || file.length() == 0L) {
            transcriptionTaskState = AssistantTaskState.ERROR
            renderLiveProgress()
            status.text = "Gravação vazia."
            return
        }
        buttonSaveRecording?.visibility = View.VISIBLE
        val item = MediaItem(Uri.fromFile(file), file.name, "audio/wav", readDurationFromFile(file))
        selectedItems.clear()
        selectedItems += item
        whiteMicSelection = true
        selectedPrepareMode = PrepareMode.ORIGINAL
        transcriptionTaskState = AssistantTaskState.DONE
        renderLiveProgress()
        recordingTimer?.text = formatElapsedCompact(item.durationMs)
        status.text = ""
        val restId = whiteRouteId ?: return
        if (isOfflineLocalId(restId)) {
            runWhiteLocalTranscription(file, restId)
        } else {
            activeMicChannel = null
            startServerTranscription()
        }
    }

    private fun resetRecordingButton() {
        handler.removeCallbacks(recordingTicker)
        buttonRecordingAction?.setImageResource(R.drawable.ic_mic_outline)
        buttonRecordingAction?.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        buttonRecordingAction?.contentDescription = "Iniciar gravação"
    }

    private fun releaseRecorder() {
        handler.removeCallbacks(recordingTicker)
        recordingActive = false
        runCatching { recordingAudioRecord?.stop() }
        recordingAudioRecord?.release()
        recordingAudioRecord = null
        recordingThread?.interrupt()
        recordingThread = null
        recordingPcmFile?.delete()
        recordingPcmFile = null
        mediaRecorder?.runCatching { release() }
        mediaRecorder = null
    }

    private fun recordWhiteMicrophonePcm() {
        replayPcm?.let { samples ->
            FileOutputStream(checkNotNull(recordingPcmFile)).use { output ->
                replayAudio(samples, { recordingActive }, { recordingPaused }) { chunk ->
                    val bytes = java.nio.ByteBuffer.allocate(chunk.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    bytes.asShortBuffer().put(chunk)
                    output.write(bytes.array())
                    true
                }
            }
            return
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread {
                recordingActive = false
                status.text = "Permissão do microfone removida."
                resetRecordingButton()
            }
            return
        }
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(WHITE_RECORDING_SAMPLE_RATE, channelConfig, encoding)
        if (minBuffer <= 0) {
            runOnUiThread {
                recordingActive = false
                status.text = "Microfone indisponível."
                resetRecordingButton()
            }
            return
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            WHITE_RECORDING_SAMPLE_RATE,
            channelConfig,
            encoding,
            minBuffer * 2
        )
        recordingAudioRecord = recorder
        try {
            val pcmFile = recordingPcmFile ?: return
            FileOutputStream(pcmFile).use { output ->
                val buffer = ByteArray(minBuffer)
                recorder.startRecording()
                try {
                    while (recordingActive) {
                        if (recordingPaused) {
                            Thread.sleep(20)
                            continue
                        }
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read > 0) output.write(buffer, 0, read)
                    }
                } finally {
                    // O stop() roda DENTRO da thread: garante que o último buffer
                    // é escrito e o stream fechado antes do writeWavFile ler o PCM.
                    runCatching { recorder.stop() }
                    output.flush()
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "WAV recording failed", e)
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            if (recordingAudioRecord == recorder) recordingAudioRecord = null
        }
    }

    private fun saveRecordedAudioToUri(treeUri: Uri) {
        val file = recordingFile?.takeIf { it.exists() } ?: run {
            Toast.makeText(this, "Nenhuma gravação para salvar.", Toast.LENGTH_SHORT).show()
            return
        }
        val dir = DocumentFile.fromTreeUri(this, treeUri) ?: return
        try {
            val targetName = nextRecordedAudioName(dir)
            copyFileToDocumentAs(file, dir, targetName, "audio/wav")
            Toast.makeText(this, "Áudio salvo como $targetName.", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            Toast.makeText(this, "Não consegui salvar o áudio.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Nome "audio-dd-mm-yyyy_nnn.wav" com sequencial diário (próximo número livre na pasta). */
    private fun nextRecordedAudioName(dir: DocumentFile): String {
        val today = SimpleDateFormat("dd-MM-yyyy", Locale.US).format(Date())
        val prefix = "audio-$today-"
        val lastSequence = dir.listFiles()
            .mapNotNull { it.name }
            .filter { it.startsWith(prefix) && it.endsWith(".wav") }
            .mapNotNull { name ->
                name.removePrefix(prefix).removeSuffix(".wav").toIntOrNull()
            }
            .maxOrNull() ?: 0
        return String.format(Locale.US, "%s%03d.wav", prefix, lastSequence + 1)
    }

    private fun startLiveMicTranscription() {
        beginOtherTaskProgress()
        // §7: o vermelho local ramifica antes de qualquer gate/requisito remoto.
        val streamId = currentSttState().streamId
        if (replayPcm != null) check(isOnlineLocalId(streamId))
        if (isOnlineLocalId(streamId)) {
            liveRemoteConfig = null
            liveOptions = null
            startLocalLiveMicTranscription(streamId)
            return
        }
        val transcriptionConfig = TranscriptionModelStore.exactConfig(streamId) ?: run {
            status.text = "Modelo indisponível: $streamId — selecione outro."
            return
        }
        val capturedOptions = captureOptions(transcriptionConfig, streaming = true)
        wasDiarizationRequested = capturedOptions.diarize
        val useWebSocket = transcriptionConfig.isGrokApi || transcriptionConfig.isDeepgramApi ||
            transcriptionConfig.isAssemblyaiApi || transcriptionConfig.isElevenlabsApi ||
            transcriptionConfig.isMetamuseApi || transcriptionConfig.isAlibabaApi || transcriptionConfig.isGeminiApi
        sttIsDeepgram = transcriptionConfig.isDeepgramApi
        sttIsAssemblyai = transcriptionConfig.isAssemblyaiApi
        sttIsElevenlabs = transcriptionConfig.isElevenlabsApi
        sttIsMetamuse = transcriptionConfig.isMetamuseApi
        sttIsGemini = transcriptionConfig.isGeminiApi
        geminiRotating = false
        geminiDraining = false
        geminiEnding = false
        geminiEndSent = false
        geminiPendingSpeech = false
        synchronized(grokAudioLock) { geminiPendingAudio.clear() }
        grokLiveAudioFlow = SttLiveAudioFlow(isMuse = sttIsMetamuse, pcmBytesPerSecond = GROK_PCM_BYTES_PER_SECOND, isGemini = sttIsGemini)
        sttIsAlibaba = transcriptionConfig.isAlibabaApi
        if (serverBaseUrl.isBlank() && !useWebSocket) {
            status.text = "Informe e teste o IP do servidor."
            return
        }
        if (useWebSocket && transcriptionConfig.isGrokApi && !GrokApiSettings.hasApiKey()) {
            status.text = "Insira a chave API do Grok nas configurações."
            return
        }
        if (useWebSocket && transcriptionConfig.isDeepgramApi && !GrokApiSettings.hasDeepgramApiKey()) {
            status.text = "Insira a chave API do Deepgram nas configurações."
            return
        }
        if (useWebSocket && transcriptionConfig.isAssemblyaiApi && !GrokApiSettings.hasAssemblyaiApiKey()) {
            status.text = "Insira a chave API da AssemblyAI nas configurações."
            return
        }
        if (useWebSocket && transcriptionConfig.isElevenlabsApi && !GrokApiSettings.hasElevenlabsApiKey()) {
            status.text = "Insira a chave API da ElevenLabs nas configurações."
            return
        }
        if (useWebSocket && transcriptionConfig.isMetamuseApi && !GrokApiSettings.hasMetamuseApiKey()) {
            status.text = "Insira a chave API do Muse Voice nas configurações."
            return
        }
        if (useWebSocket && transcriptionConfig.isAlibabaApi && !GrokApiSettings.hasAlibabaApiKey()) {
            status.text = "Insira a chave API do Alibaba Cloud nas configurações."
            return
        }
        if (useWebSocket && sttIsGemini && !GrokApiSettings.hasGoogleAiStudioApiKey()) {
            status.text = "Insira a chave API do Google AI Studio nas configurações."
            return
        }
        if (isProcessing) return
        if (liveFinalizing) {
            status.text = "Ainda concluindo a transcrição ao vivo; use Cancelar para interromper."
            return
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAudioPermissionAction = AudioPermissionAction.LIVE_TEST
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO_PERMISSION
            )
            return
        }
        releaseRecorder()
        stopMicrophonePreview()
        clearOutputResult()

        liveRemoteConfig = transcriptionConfig
        liveOptions = capturedOptions
        activeMicChannel = SttControlPolicy.MicChannel.RED_STREAM
        refreshGrokApiControls()
        liveUsesGrokWebSocket = useWebSocket
        liveDiagnosticContext = LiveDiagnosticContext.create(
            provider = if (useWebSocket) sttProviderName() else "server",
        ).also { it.recordState("STARTING") }
        synchronized(liveDiagnosticLock) { liveDiagnosticDir = null }
        if (useWebSocket) liveDraftIntervalMillis = grokWebSocketChunkMillis()
        resetRedAudio(start = true)
        liveTranscribing = true
        updateTextEditorsLock()
        liveFinalizing = false
        setWhisperIndicator(null)
        livePaused = false
        livePausedAt = 0L
        livePausedAccumulatedMs = 0L
        liveUploadExecutor = if (useWebSocket) null else Executors.newFixedThreadPool(LIVE_UPLOAD_WORKERS)
        livePreviewExecutor = if (useWebSocket) null else Executors.newFixedThreadPool(LIVE_UPLOAD_WORKERS)
        synchronized(liveTerminalLines) { liveTerminalLines.clear() }
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveDraftText = ""
        }
        synchronized(grokLiveFinalSegments) {
            grokLiveFinalSegments.clear()
            grokLivePartialSegment = ""
            grokTranscriptPrefix = ""
        }
        synchronized(grokAudioLock) {
            grokReplayBuffer.clear()
            grokDisconnectedAudioBytes = 0L
            grokAudioLossReported = false
        }
        assemblyaiSpeakerNumbers.clear()
        metamuseSpeakerNumbers.clear()
        metamuseCurrentSpeaker = null
        alibabaTaskId = null
        cancelGrokReconnectCallbacks()
        deepgramFinishRunnable?.let(handler::removeCallbacks)
        deepgramFinishRunnable = null
        finishingSocket = null
        grokReconnectAttempts = 0
        grokEverConnected = false
        grokSocketReady = false
        grokIntentionalClose = false
        grokFinishRequested = false
        grokCompletionHandled = false
        grokConnectionState = GrokConnectionState.DISCONNECTED
        synchronized(liveRequestLock) {
            liveDraftGeneration = 0
            liveCurrentCall = null
            liveCurrentCallIsFinal = false
        }
        refreshLiveLanguageButton()
        prepareLiveTranscriptUi()
        transcriptionTaskState = AssistantTaskState.RUNNING
        refiningTaskState = AssistantTaskState.IDLE
        renderLiveProgress()
        status.visibility = View.VISIBLE
        status.text = "Ouvindo e transcrevendo ao vivo..."
        recordingPanel.visibility = View.VISIBLE
        recordingTimer?.text = "00:00.000"
        handler.removeCallbacks(recordingTicker)
        // No WebSocket, o cronômetro só dispara no CONNECTED
        // (onGrokWebSocketReady): antes disso não há captura nem transcrição.
        liveTimerStarted = !useWebSocket
        if (!useWebSocket) {
            recordingStartedAt = SystemClock.elapsedRealtime()
            handler.post(recordingTicker)
        }
        buttonLiveMicTest?.visibility = View.VISIBLE
        buttonLiveMicTest?.alpha = 1f
        buttonLiveMicTest?.setImageResource(R.drawable.ic_live_pause_yellow)
        buttonLiveMicTest?.contentDescription = "Pausar transcrição ao vivo"
        buttonLiveMicStop?.visibility = View.VISIBLE
        buttonLiveMicStop?.setImageResource(R.drawable.ic_check_green)
        buttonLiveMicStop?.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        buttonLiveMicStop?.contentDescription = "Finalizar transcrição ao vivo"
        if (useWebSocket) {
            emitGrokConnectionEvent(GrokConnectionEvent.CONNECTING)
            connectGrokLiveWebSocket()
        } else {
            liveServerReplaySamples = 0
            liveServerMicFailed = false
            synchronized(liveServerLock) {
                liveServerSession = LiveServerLiveSession(liveDraftIntervalMillis.toLong(), liveServerListener)
                liveServerCalls.clear()
                liveServerPreviewCall = null
                liveServerPreviewCallId = -1L
                liveServerSpeechChecks.clear()
            }
            runOnUiThread { updateLiveTerminalText() }
            liveThread = Thread { runLiveMicLoop() }.also { it.start() }
        }
    }

    private fun startLiveMicWithOverwriteCheck() {
        if (liveTranscriptTextView.text?.toString()?.trim().isNullOrBlank()) {
            startLiveMicTranscription()
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Deseja sobrescrever?")
            .setPositiveButton("Sim") { _, _ ->
                liveTranscriptTextView.setText("")
                startLiveMicTranscription()
            }
            .setNegativeButton("Não", null)
            .show()
    }

    private fun connectGrokLiveWebSocket(reconnecting: Boolean = false) {
        if (!liveUsesGrokWebSocket || (!liveTranscribing && !liveFinalizing)) return
        val options = liveOptions ?: return
        val config = liveRemoteConfig ?: return
        val admittedKey = try {
            SttRunPlan.RemoteAction(config, options, TranscriptionModelStore::readConfigs, ::routeAuthorized)
                .dispatch { route, frozen ->
                    SttRunPlan.checkedKey(frozen.credentialFingerprint, routeCredential(route).orEmpty())
                }
        } catch (_: IllegalStateException) {
            runOnUiThread {
                if (liveOptions !== options) return@runOnUiThread
                stopLiveMicTranscription(false)
                status.text = "Provedor indisponível: ${config.name}"
            }
            return
        }
        grokReconnectRunnable?.let(handler::removeCallbacks)
        grokReconnectRunnable = null
        grokIntentionalClose = false
        grokSocketReady = false
        emitGrokConnectionEvent(
            if (reconnecting) GrokConnectionEvent.RECONNECTING else GrokConnectionEvent.CONNECTING,
            if (reconnecting) "tentativa $grokReconnectAttempts/$GROK_MAX_RECONNECT_ATTEMPTS" else null
        )
        val requestSpec = when {
            sttIsGemini -> SttWebSocketSpec(GeminiSttProtocol.LIVE_URL,
                SttRequestHeader("x-goog-api-key", admittedKey))
            sttIsDeepgram -> SttRequestBuilders.deepgramWebSocket(
                apiKey = admittedKey,
                language = checkNotNull(options.deepgram),
                diarize = options.diarize,
                keywords = options.keywords,
            )
            sttIsAssemblyai -> SttRequestBuilders.assemblyaiWebSocket(
                apiKey = admittedKey,
                languageCodes = options.assemblyWs,
                diarize = options.diarize,
                keywords = options.keywords,
            )
            sttIsElevenlabs -> {
                val (primary, secondary) = options.elevenWs
                SttRequestBuilders.elevenlabsWebSocket(
                    apiKey = admittedKey,
                    primaryLanguage = primary,
                    secondaryLanguages = secondary,
                    keywords = options.keywords,
                )
            }
            sttIsMetamuse -> SttRequestBuilders.museWebSocket(
                apiKey = admittedKey,
            )
            sttIsAlibaba -> SttRequestBuilders.alibabaWebSocket(
                apiKey = admittedKey,
            )
            else -> SttRequestBuilders.grokWebSocket(
                apiKey = admittedKey,
                language = options.grok,
                diarize = options.diarize,
                keywords = options.keywords,
            )
        }
        val request = Request.Builder()
            .url(requestSpec.url)
            .header(requestSpec.header.name, requestSpec.header.value)
            .build()
        val isReconnectAttempt = reconnecting
        val socket = grokWebSocketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (grokLiveWebSocket !== webSocket) return
                if (sttIsGemini) {
                    val setup = GeminiSttProtocol.setup(options.gemini, options.keywords)
                    if (!webSocket.send(setup)) handleGrokWebSocketDisconnect(webSocket, "não consegui enviar setup do Gemini")
                } else if (sttIsMetamuse) {
                    // O Muse autentica DENTRO do 1º frame JSON (o header é
                    // ignorado): envia o handshake e aguarda o "session" antes
                    // de liberar o áudio (onGrokWebSocketReady).
                    val handshake = SttRequestBuilders.museHandshake(
                        apiKey = admittedKey,
                        mode = SttDiarization.museMode(options.diarize),
                        audioEncoding = SttRequestBuilders.MUSE_AUDIO_ENCODING_LIVE_16K,
                        languageBias = options.muse,
                        keywords = options.keywords,
                    )
                    if (!webSocket.send(handshake)) {
                        handleGrokWebSocketDisconnect(webSocket, "não consegui enviar o handshake do Muse")
                        return
                    }
                    emitGrokConnectionEvent(
                        if (isReconnectAttempt) GrokConnectionEvent.RECONNECTING else GrokConnectionEvent.CONNECTING,
                        "handshake do Muse enviado; aguardando sessão"
                    )
                } else if (sttIsDeepgram || sttIsAssemblyai || sttIsElevenlabs) {
                    // Deepgram (Metadata ~12s), AssemblyAI e Scribe aceitam áudio
                    // assim que o socket abre (onOpen).
                    onGrokWebSocketReady(webSocket)
                } else if (sttIsAlibaba) {
                    // DashScope: a credencial vai no header do handshake; aqui
                    // envia o run-task (UUID novo por sessão) e aguarda o
                    // task-started antes de liberar o áudio.
                    val taskId = java.util.UUID.randomUUID().toString().replace("-", "")
                    alibabaTaskId = taskId
                    val runTask = SttRequestBuilders.alibabaRunTask(
                        taskId = taskId,
                        languageHints = options.alibaba,
                        vocabulary = SttKeywords.alibabaVocabulary(options.keywords, isLive = true),
                    )
                    if (!webSocket.send(runTask)) {
                        handleGrokWebSocketDisconnect(webSocket, "não consegui enviar o run-task do Alibaba")
                        return
                    }
                    emitGrokConnectionEvent(
                        if (isReconnectAttempt) GrokConnectionEvent.RECONNECTING else GrokConnectionEvent.CONNECTING,
                        "run-task enviado; aguardando task-started"
                    )
                } else {
                    emitGrokConnectionEvent(
                        if (isReconnectAttempt) GrokConnectionEvent.RECONNECTING else GrokConnectionEvent.CONNECTING,
                        "sessão aberta; aguardando o Grok"
                    )
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleGrokLiveEvent(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (sttIsGemini) handleGrokLiveEvent(webSocket, bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleGrokWebSocketDisconnect(
                    webSocket,
                    response?.let { "HTTP ${it.code}" } ?: t.message ?: "falha de conexão"
                )
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!grokIntentionalClose && code != 1000) {
                    handleGrokWebSocketDisconnect(webSocket, "fechamento $code: $reason")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (grokLiveWebSocket === webSocket) {
                    if (grokIntentionalClose || (!liveTranscribing && !liveFinalizing)) {
                        grokLiveWebSocket = null
                        grokSocketReady = false
                        emitGrokConnectionEvent(GrokConnectionEvent.DISCONNECTED)
                    } else if (sttIsGemini) {
                        handleGrokWebSocketDisconnect(webSocket, "Gemini encerrou antes da confirmação final ($code)")
                    } else if (grokFinishRequested) {
                        completeGrokLiveTranscription(webSocket, "")
                    } else {
                        handleGrokWebSocketDisconnect(webSocket, "conexão encerrada ($code): $reason")
                    }
                }
            }
        })
        grokLiveWebSocket = socket
        if (sttIsGemini) {
            geminiSetupRunnable?.let(handler::removeCallbacks)
            val timeout = Runnable {
                if (grokLiveWebSocket === socket && !grokSocketReady) {
                    finishGrokWebSocketPermanently("Gemini: tempo esgotado aguardando setupComplete.")
                }
            }
            geminiSetupRunnable = timeout
            handler.postDelayed(timeout, 20_000L)
        }
    }

    private fun handleGrokLiveEvent(webSocket: WebSocket, rawEvent: String) {
        if (grokLiveWebSocket !== webSocket) return
        val event = runCatching { JSONObject(rawEvent) }.getOrElse {
            handleGrokWebSocketDisconnect(webSocket, "resposta inválida do ${sttProviderName()}")
            return
        }
        if (sttIsGemini) {
            handleGeminiLiveEvent(webSocket, event)
            return
        }
        // O Scribe v2 usa "message_type"; os demais provedores usam "type".
        // O Muse responde o handshake como {"sessionId":"..."} puro, sem "type".
        // O Alibaba (DashScope) tipa os eventos em header.event.
        val eventType = event.optString("type")
            .ifBlank { event.optString("message_type") }
            .ifBlank { if (event.has("sessionId")) "session" else "" }
            .ifBlank { event.optJSONObject("header")?.optString("event").orEmpty() }
        when (eventType) {
            "transcript.created" -> onGrokWebSocketReady(webSocket)
            "Metadata" -> if (sttIsDeepgram) onGrokWebSocketReady(webSocket)
            "Results" -> if (sttIsDeepgram) {
                val channel = event.optJSONObject("channel")
                val alternatives = channel?.optJSONArray("alternatives")
                val text = (0 until (alternatives?.length() ?: 0))
                    .firstNotNullOfOrNull { index ->
                        alternatives?.optJSONObject(index)?.optString("transcript")?.trim()?.takeIf { it.isNotBlank() }
                    }.orEmpty()
                if (text.isEmpty()) return
                val isFinal = event.optBoolean("is_final", false) || event.optBoolean("speech_final", false)
                synchronized(grokLiveFinalSegments) {
                    if (isFinal) {
                        if (grokLiveFinalSegments.lastOrNull() != text) grokLiveFinalSegments += text
                        grokLivePartialSegment = ""
                    } else {
                        grokLivePartialSegment = text
                    }
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
                // O speech_final é o sinal definitivo do Deepgram: se a
                // finalização já foi pedida, completa na hora (o Deepgram
                // às vezes mantém a sessão aberta após o CloseStream).
                if (event.optBoolean("speech_final", false) && grokFinishRequested && !grokCompletionHandled) {
                    completeGrokLiveTranscription(webSocket, "")
                    return
                }
                // Blindagem extra: o speech_final nem sempre chega (com alguns
                // valores de language). Se a finalização foi pedida e os finais
                // estão chegando, completa 3s após a última rajada.
                if (isFinal && grokFinishRequested && !grokCompletionHandled) {
                    rescheduleDeepgramFastFinish()
                }
            }
            "Begin" -> if (sttIsAssemblyai) onGrokWebSocketReady(webSocket)
            "Turn" -> if (sttIsAssemblyai) {
                var text = event.optString("transcript").trim()
                if (text.isEmpty()) return
                if (checkboxLiveDiarize.isChecked && event.has("speaker_label")) {
                    val label = event.optString("speaker_label")
                    val number = assemblyaiSpeakerNumbers.getOrPut(label) { assemblyaiSpeakerNumbers.size + 1 }
                    text = "Interlocutor $number: $text"
                }
                val isFinal = event.optBoolean("end_of_turn", false)
                synchronized(grokLiveFinalSegments) {
                    if (isFinal) {
                        if (grokLiveFinalSegments.lastOrNull() != text) grokLiveFinalSegments += text
                        grokLivePartialSegment = ""
                    } else {
                        grokLivePartialSegment = text
                    }
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
            }
            "Termination" -> if (sttIsAssemblyai) completeGrokLiveTranscription(webSocket, "")
            "session_started" -> if (sttIsElevenlabs) onGrokWebSocketReady(webSocket)
            "partial_transcript" -> if (sttIsElevenlabs) {
                val text = event.optString("text").trim()
                if (text.isEmpty()) return
                synchronized(grokLiveFinalSegments) {
                    grokLivePartialSegment = text
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
            }
            "final_transcript" -> if (sttIsElevenlabs) {
                val text = event.optString("text").trim()
                if (text.isEmpty()) return
                synchronized(grokLiveFinalSegments) {
                    // Refinamento: se o texto novo contém o último segmento (ou
                    // vice-versa), substitui em vez de duplicar (o Scribe pode
                    // mandar final_transcript com a frase ainda sendo refinada).
                    val last = grokLiveFinalSegments.lastOrNull().orEmpty()
                    if (last == text) {
                        // já commitado; nada a fazer
                    } else if (last.contains(text) || text.contains(last)) {
                        grokLiveFinalSegments[grokLiveFinalSegments.lastIndex] = text
                    } else {
                        grokLiveFinalSegments += text
                    }
                    grokLivePartialSegment = ""
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
            }
            "committed_transcript" -> if (sttIsElevenlabs) {
                // O Scribe v2 commita a frase após silêncio. ACUMULA o texto
                // commitado (não substitui): cada committed_transcript é uma
                // frase nova que entra na transcrição acumulada.
                // Se o último segmento já contém este texto (refinamento do
                // final_transcript), substitui em vez de duplicar.
                val text = event.optString("text").trim()
                if (text.isNotEmpty()) {
                    synchronized(grokLiveFinalSegments) {
                        val last = grokLiveFinalSegments.lastOrNull().orEmpty()
                        if (last == text) {
                            // já commitado; nada a fazer
                        } else if (last.contains(text) || text.contains(last)) {
                            grokLiveFinalSegments[grokLiveFinalSegments.lastIndex] = text
                        } else {
                            grokLiveFinalSegments += text
                        }
                        grokLivePartialSegment = ""
                        updateGrokLiveTranscriptLocked()
                    }
                    runOnUiThread { updateLiveTerminalText() }
                }
                if (grokFinishRequested) completeGrokLiveTranscription(webSocket, "")
            }
            "committed_transcript_with_timestamps" -> if (sttIsElevenlabs) {
                // Mesma regra do committed_transcript: acumula o texto.
                val text = event.optString("text").trim()
                if (text.isNotEmpty()) {
                    synchronized(grokLiveFinalSegments) {
                        val last = grokLiveFinalSegments.lastOrNull().orEmpty()
                        if (last == text) {
                            // já commitado; nada a fazer
                        } else if (last.contains(text) || text.contains(last)) {
                            grokLiveFinalSegments[grokLiveFinalSegments.lastIndex] = text
                        } else {
                            grokLiveFinalSegments += text
                        }
                        grokLivePartialSegment = ""
                        updateGrokLiveTranscriptLocked()
                    }
                    runOnUiThread { updateLiveTerminalText() }
                }
                if (grokFinishRequested) completeGrokLiveTranscription(webSocket, "")
            }
            // ---------------- Muse Voice (Meta) ----------------
            // Partials CUMULATIVAS (cada uma substitui a anterior, render em
            // place); "final":true é o sinal de conclusão do turno. O evento
            // "speaker" rotula o trecho ANTERIOR (A, B, ...); "speechComplete"
            // traz o turno inteiro (correlacionar por turnId, que chega junto).
            "session" -> if (sttIsMetamuse) onGrokWebSocketReady(webSocket)
            "transcript" -> if (sttIsMetamuse) {
                val rawText = event.optString("transcript").trim()
                if (rawText.isEmpty()) return
                val isFinal = event.optBoolean("final", false)
                if (isFinal) {
                    val text = SttResponseParsers.prefixMetamuseSpeaker(rawText, checkboxLiveDiarize.isChecked, metamuseCurrentSpeaker, metamuseSpeakerNumbers)
                    synchronized(grokLiveFinalSegments) {
                        SttResponseParsers.commitMetamuseLiveSegment(grokLiveFinalSegments, text)
                        grokLivePartialSegment = ""
                        updateGrokLiveTranscriptLocked()
                    }
                    runOnUiThread { updateLiveTerminalText() }
                    if (isFinal && grokFinishRequested && !grokCompletionHandled) {
                        rescheduleDeepgramFastFinish()
                    }
                } else {
                    synchronized(grokLiveFinalSegments) {
                        grokLivePartialSegment = SttResponseParsers.prefixMetamuseSpeaker(rawText, checkboxLiveDiarize.isChecked, metamuseCurrentSpeaker, metamuseSpeakerNumbers)
                        updateGrokLiveTranscriptLocked()
                    }
                    runOnUiThread { updateLiveTerminalText() }
                }
            }
            "speaker" -> if (sttIsMetamuse) {
                // Rótulo do trecho que ACABOU de ser falado (letras A, B...).
                val label = event.optString("label").trim()
                if (label.isNotEmpty()) {
                    metamuseSpeakerNumbers.getOrPut(label) { metamuseSpeakerNumbers.size + 1 }
                    metamuseCurrentSpeaker = label
                    runOnUiThread { updateLiveTerminalText() }
                }
            }
            "speechComplete" -> if (sttIsMetamuse) {
                val rawText = event.optString("transcript").trim()
                // O turno pode trazer o próprio "speaker"; senão vale o
                // rótulo corrente (evento "speaker" do trecho anterior).
                val directLabel = event.optString("speaker").trim()
                if (directLabel.isNotEmpty()) {
                    metamuseSpeakerNumbers.getOrPut(directLabel) { metamuseSpeakerNumbers.size + 1 }
                    metamuseCurrentSpeaker = directLabel
                }
                if (rawText.isNotEmpty()) {
                    val text = SttResponseParsers.prefixMetamuseSpeaker(rawText, checkboxLiveDiarize.isChecked, metamuseCurrentSpeaker, metamuseSpeakerNumbers)
                    synchronized(grokLiveFinalSegments) {
                        SttResponseParsers.commitMetamuseLiveSegment(grokLiveFinalSegments, text)
                        grokLivePartialSegment = ""
                        updateGrokLiveTranscriptLocked()
                    }
                    runOnUiThread { updateLiveTerminalText() }
                }
                if (grokFinishRequested && !grokCompletionHandled) {
                    rescheduleDeepgramFastFinish()
                }
            }
            "speechStart", "speechEnd" -> if (sttIsMetamuse) {
                runOnUiThread { updateLiveTerminalText() }
            }
            // ---------------- Alibaba (DashScope) ----------------
            // run-task -> task-started -> áudio binário -> result-generated
            // (sentence_end fecha o segmento) -> finish-task -> task-finished.
            "task-started" -> if (sttIsAlibaba) onGrokWebSocketReady(webSocket)
            "result-generated" -> if (sttIsAlibaba) {
                val (rawText, isFinal) = SttRequestBuilders.alibabaSentenceText(event)
                if (rawText.isEmpty()) return
                synchronized(grokLiveFinalSegments) {
                    if (isFinal) {
                        if (grokLiveFinalSegments.lastOrNull() != rawText) grokLiveFinalSegments += rawText
                        grokLivePartialSegment = ""
                    } else {
                        grokLivePartialSegment = rawText
                    }
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
                if (isFinal && grokFinishRequested && !grokCompletionHandled) {
                    rescheduleDeepgramFastFinish()
                }
            }
            "task-finished" -> if (sttIsAlibaba) completeGrokLiveTranscription(webSocket, "")
            "task-failed" -> if (sttIsAlibaba) {
                handleGrokWebSocketDisconnect(webSocket, SttResponseParsers.alibabaWsErrorMessage(event))
            }
            "transcript.partial" -> {
                val text = SttResponseParsers.formatGrokDiarizedTranscript(event, event.optString("text").trim(), checkboxLiveDiarize.isChecked)
                if (text.isBlank()) return
                val isFinal = event.optBoolean("is_final", false)
                synchronized(grokLiveFinalSegments) {
                    if (isFinal) {
                        if (grokLiveFinalSegments.lastOrNull() != text) grokLiveFinalSegments += text
                        grokLivePartialSegment = ""
                    } else {
                        grokLivePartialSegment = text
                    }
                    updateGrokLiveTranscriptLocked()
                }
                runOnUiThread { updateLiveTerminalText() }
            }
            "transcript.done" -> {
                val finalText = SttResponseParsers.formatGrokDiarizedTranscript(event, event.optString("text").trim(), checkboxLiveDiarize.isChecked)
                completeGrokLiveTranscription(webSocket, finalText)
            }
            "error" -> handleGrokWebSocketDisconnect(
                webSocket,
                event.optString("message", "erro desconhecido")
            )
        }
    }

    private fun handleGeminiLiveEvent(webSocket: WebSocket, payload: JSONObject) {
        val event = GeminiSttProtocol.liveEvent(payload)
        if (event.error) {
            finishGrokWebSocketPermanently("Gemini retornou erro na sessão. Verifique chave, modelo e limites.")
            return
        }
        if (event.ready) {
            geminiSetupRunnable?.let(handler::removeCallbacks)
            geminiSetupRunnable = null
            onGrokWebSocketReady(webSocket)
        }
        if (payload.optJSONObject("voiceActivity")?.optString("type") == "ACTIVITY_START") geminiPendingSpeech = true
        synchronized(grokLiveFinalSegments) {
            event.draft?.let {
                grokLivePartialSegment = it.trim()
                geminiPendingSpeech = it.isNotBlank()
            }
            event.final?.let {
                if (it.isNotBlank()) grokLiveFinalSegments += it.trim()
                grokLivePartialSegment = ""
                geminiPendingSpeech = false
            }
            updateGrokLiveTranscriptLocked()
        }
        runOnUiThread { updateLiveTerminalText() }
        if (geminiEndSent && (event.final != null || event.complete)) scheduleGeminiFinish(webSocket)
        if (event.goAway && liveTranscribing && !geminiRotating) rotateGeminiSession(webSocket)
    }

    private fun drainGeminiPendingAudio(webSocket: WebSocket) {
        synchronized(grokAudioLock) { geminiDraining = geminiPendingAudio.isNotEmpty() }
        if (!geminiDraining) return
        Thread {
            while (grokLiveWebSocket === webSocket && !grokIntentionalClose) {
                val audio = synchronized(grokAudioLock) {
                    if (geminiPendingAudio.isEmpty()) { geminiDraining = false; null }
                    else geminiPendingAudio.removeFirst()
                } ?: break
                if (!sendAudioChunk(webSocket, audio, 0, audio.size)) {
                    finishGrokWebSocketPermanently("Gemini: falha ao enviar áudio aguardando renovação.")
                    break
                }
                try { Thread.sleep(80L) } catch (_: InterruptedException) { break }
            }
        }.apply { name = "gemini-stt-drain"; start() }
    }

    private fun scheduleGeminiRotation(webSocket: WebSocket) {
        geminiRotationRunnable?.let(handler::removeCallbacks)
        val rotate = Runnable {
            if (grokLiveWebSocket === webSocket && liveTranscribing && !grokFinishRequested) rotateGeminiSession(webSocket)
        }
        geminiRotationRunnable = rotate
        handler.postDelayed(rotate, GeminiSttProtocol.ROTATE_AFTER_MS)
    }

    private fun rotateGeminiSession(webSocket: WebSocket) {
        if (grokLiveWebSocket !== webSocket || geminiRotating || grokFinishRequested) return
        geminiRotating = true
        emitGrokConnectionEvent(GrokConnectionEvent.RECONNECTING, "renovando sessão Gemini")
        finishGeminiAudio(webSocket)
        val timeout = Runnable {
            if (grokLiveWebSocket === webSocket && geminiRotating) {
                finishGrokWebSocketPermanently("Gemini: tempo esgotado na renovação da sessão.")
            }
        }
        geminiRotationRunnable = timeout
        handler.postDelayed(timeout, GeminiSttProtocol.FINISH_TIMEOUT_MS)
    }

    private fun finishGeminiAudio(webSocket: WebSocket) {
        synchronized(grokAudioLock) {
            if (geminiEnding) return
            geminiEnding = true
        }
        Thread {
            // Ajuste validado no Windows: silêncio antes do EOF permite fechar a última fala.
            while (geminiDraining && grokLiveWebSocket === webSocket) Thread.sleep(20L)
            repeat(20) {
                if (grokLiveWebSocket !== webSocket || grokIntentionalClose) return@Thread
                if (!webSocket.send(GeminiSttProtocol.audio(ByteArray(3200)))) {
                    handleGrokWebSocketDisconnect(webSocket, "Gemini: falha ao finalizar áudio")
                    return@Thread
                }
                Thread.sleep(100L)
            }
            if (grokLiveWebSocket !== webSocket || grokIntentionalClose) return@Thread
            geminiEndSent = true
            if (!webSocket.send(GeminiSttProtocol.endAudio())) {
                handleGrokWebSocketDisconnect(webSocket, "Gemini: falha ao enviar fim do áudio")
            } else if (!geminiPendingSpeech) scheduleGeminiFinish(webSocket)
        }.apply { name = "gemini-stt-finish"; start() }
    }

    private fun scheduleGeminiFinish(webSocket: WebSocket) {
        geminiFinishRunnable?.let(handler::removeCallbacks)
        val finish = Runnable {
            if (grokLiveWebSocket !== webSocket || !geminiEndSent || geminiPendingSpeech) return@Runnable
            if (geminiRotating && (!grokFinishRequested || synchronized(grokAudioLock) { geminiPendingAudio.isNotEmpty() })) {
                geminiRotationRunnable?.let(handler::removeCallbacks)
                archiveCurrentGrokTranscript()
                grokLiveWebSocket = null
                grokSocketReady = false
                webSocket.close(1000, "Renovação")
                connectGrokLiveWebSocket(reconnecting = true)
            } else if (grokFinishRequested) completeGrokLiveTranscription(webSocket, "")
        }
        geminiFinishRunnable = finish
        handler.postDelayed(finish, 1000L)
    }

    private fun rescheduleDeepgramFastFinish() {
        deepgramFinishRunnable?.let(handler::removeCallbacks)
        // Nunca adia além do deadline absoluto: se o provedor continua mandando
        // finais (ruído), o timeout rápido é reagendado mas o deadline final
        // (DEEPGRAM_FINISH_TIMEOUT_MILLIS após o pedido) é mantido.
        val remaining = finishDeadlineMillis - SystemClock.elapsedRealtime()
        val delay = minOf(DEEPGRAM_FINISH_FAST_MILLIS, remaining.coerceAtLeast(50L))
        val timeout = Runnable {
            deepgramFinishRunnable = null
            completeGrokLiveTranscription(finishingSocket ?: grokLiveWebSocket, "")
        }
        deepgramFinishRunnable = timeout
        handler.postDelayed(timeout, delay)
    }

    private fun sendAudioChunk(webSocket: WebSocket, bytes: ByteArray, offset: Int, length: Int): Boolean {
        if (sttIsGemini) {
            if (webSocket.queueSize() > 1_000_000L) return false
            return webSocket.send(GeminiSttProtocol.audio(bytes, offset, length))
        }
        if (sttIsElevenlabs) {
            val chunk = bytes.copyOfRange(offset, offset + length)
            val payload = JSONObject()
                .put("message_type", "input_audio_chunk")
                .put("audio_base_64", android.util.Base64.encodeToString(chunk, android.util.Base64.NO_WRAP))
                .put("commit", false)
                .put("sample_rate", LIVE_SAMPLE_RATE)
            return webSocket.send(payload.toString())
        }
        return webSocket.send(bytes.toByteString(offset, length))
    }

    private fun onGrokWebSocketReady(webSocket: WebSocket) {
        if ((!liveTranscribing && !liveFinalizing) || grokLiveWebSocket !== webSocket) return
        if (grokSocketReady) return
        val reconnectSucceeded = grokEverConnected
        var replaySucceeded = true
        var discardedAudioBytes = 0L
        synchronized(grokAudioLock) {
            val recovery = grokLiveAudioFlow.recoverAudio(
                bufferedAudio = if (reconnectSucceeded && grokLiveAudioFlow.replaysAudio) grokReplayBuffer.snapshot() else ByteArray(0),
                disconnectedAudioBytes = grokDisconnectedAudioBytes,
            )
            val replay = recovery.replayAudio
            var offset = 0
            while (offset < replay.size) {
                val length = minOf(grokWebSocketChunkBytes(), replay.size - offset)
                if (!sendAudioChunk(webSocket, replay, offset, length)) {
                    replaySucceeded = false
                    break
                }
                offset += length
            }
            if (replaySucceeded) {
                discardedAudioBytes = recovery.discardedAudioBytes
                grokLiveAudioFlow.resetPacing(SystemClock.elapsedRealtime())
                grokSocketReady = true
                grokDisconnectedAudioBytes = 0L
            }
        }
        if (!replaySucceeded) {
            handleGrokWebSocketDisconnect(webSocket, "não consegui reenviar o áudio bufferizado")
            return
        }
        grokEverConnected = true
        val discardedSeconds = String.format(Locale.US, "%.1fs", discardedAudioBytes.toDouble() / GROK_PCM_BYTES_PER_SECOND)
        if (discardedAudioBytes > 0L) {
            emitGrokConnectionEvent(GrokConnectionEvent.AUDIO_LOST, discardedSeconds)
        }
        emitGrokConnectionEvent(
            if (reconnectSucceeded) GrokConnectionEvent.RECONNECTED else GrokConnectionEvent.CONNECTED,
            if (discardedAudioBytes > 0L) "Áudio do intervalo descartado ($discardedSeconds)." else null,
        )
        if (sttIsGemini) {
            geminiRotating = false
            geminiEnding = false
            geminiEndSent = false
            geminiPendingSpeech = false
            drainGeminiPendingAudio(webSocket)
            scheduleGeminiRotation(webSocket)
        }
        scheduleGrokReconnectCounterReset(webSocket)
        if (!liveTimerStarted) {
            // O cronômetro do ao vivo nasce junto da captura, no CONNECTED —
            // descontando eventual pausa acionada ainda durante a conexão.
            liveTimerStarted = true
            val now = SystemClock.elapsedRealtime()
            val pausedNow =
                if ((livePaused || recordingPaused) && livePausedAt > 0L) now - livePausedAt else 0L
            recordingStartedAt = now - livePausedAccumulatedMs - pausedNow
            handler.removeCallbacks(recordingTicker)
            handler.post(recordingTicker)
        }
        if (liveTranscribing) startGrokAudioCaptureIfNeeded()
        // Finalização pedida durante a reconexão: um único endStream depois
        // de liberar a sessão (o timeout de backup continua de segurança).
        if (grokFinishRequested) sendGrokAudioDone(webSocket)
    }

    private fun startGrokAudioCaptureIfNeeded() {
        if (liveThread != null) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishGrokWebSocketPermanently("permissão do microfone removida")
            return
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            LIVE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            finishGrokWebSocketPermanently("microfone indisponível")
            return
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            LIVE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, grokWebSocketChunkBytes() * 2)
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            finishGrokWebSocketPermanently("não consegui iniciar o microfone")
            return
        }
        liveAudioRecord = recorder
        val capture = redAudio
        liveThread = Thread {
            val buffer = ByteArray(grokWebSocketChunkBytes())
            try {
                recorder.startRecording()
                while (liveTranscribing && liveUsesGrokWebSocket) {
                    val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read <= 0) continue
                    if (liveTranscribing) capture?.append(buffer, read, livePaused)
                    val delayMillis = synchronized(grokAudioLock) {
                        if (grokSocketReady) grokLiveAudioFlow.delayBeforeSendMillis(read, SystemClock.elapsedRealtime()) else 0L
                    }
                    // Só a thread de captura espera; o leitor do socket e os
                    // callbacks de reconexão continuam livres.
                    if (delayMillis > 0L) Thread.sleep(delayMillis)
                    var failedSocket: WebSocket? = null
                    var geminiOverflow = false
                    var audioLossSeconds: Double? = null
                    synchronized(grokAudioLock) {
                        if (!liveTranscribing || !liveUsesGrokWebSocket) return@synchronized
                        val audio = grokLiveAudioFlow.outgoingAudio(buffer, read, livePaused) ?: return@synchronized
                        if (!livePaused && grokLiveAudioFlow.replaysAudio) grokReplayBuffer.append(audio, 0, read)
                        val socket = grokLiveWebSocket
                        if (sttIsGemini && (geminiRotating || geminiDraining)) {
                            if (geminiPendingAudio.size >= 100) geminiOverflow = true
                            else geminiPendingAudio.addLast(audio.copyOf(read))
                        } else if (grokSocketReady && socket != null) {
                            if (!sendAudioChunk(socket, audio, 0, read)) failedSocket = socket
                        } else if (!livePaused) {
                            grokDisconnectedAudioBytes += read
                            if (grokLiveAudioFlow.replaysAudio && !grokAudioLossReported && grokDisconnectedAudioBytes > GROK_REPLAY_BUFFER_BYTES) {
                                grokAudioLossReported = true
                                audioLossSeconds = (grokDisconnectedAudioBytes - GROK_REPLAY_BUFFER_BYTES).toDouble() /
                                    GROK_PCM_BYTES_PER_SECOND
                            }
                        }
                    }
                    audioLossSeconds?.let {
                        emitGrokConnectionEvent(GrokConnectionEvent.AUDIO_LOST, String.format(Locale.US, "%.1fs", it))
                    }
                    if (geminiOverflow) {
                        finishGrokWebSocketPermanently("Gemini: fila de áudio excedeu 10 segundos durante a renovação.")
                        break
                    }
                    failedSocket?.let { handleGrokWebSocketDisconnect(it, "fila de envio do WebSocket fechada") }
                }
            } catch (error: Throwable) {
                if (liveTranscribing) finishGrokWebSocketPermanently(error.message ?: "falha ao gravar")
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
                if (liveAudioRecord === recorder) liveAudioRecord = null
            }
        }.apply {
            name = "grok-stt-websocket"
            start()
        }
    }

    private fun updateGrokLiveTranscriptLocked() {
        val display = buildString {
            grokLiveFinalSegments.forEach { segment ->
                if (isNotEmpty()) append('\n')
                append(segment)
            }
            if (grokLivePartialSegment.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(grokLivePartialSegment)
            }
        }.trim()
        val mergedDisplay = mergeGrokTranscript(grokTranscriptPrefix, display)
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveTranscriptText.append(mergedDisplay)
            liveDraftText = ""
            rebuildLiveTranscriptDisplayLocked()
        }
    }

    private fun handleGrokWebSocketDisconnect(webSocket: WebSocket, message: String) {
        if (grokLiveWebSocket !== webSocket || grokIntentionalClose) return
        if (sttIsGemini && geminiEndSent && !geminiPendingSpeech) {
            scheduleGeminiFinish(webSocket)
            return
        }
        if (sttIsGemini && (grokFinishRequested || geminiRotating)) {
            finishGrokWebSocketPermanently("Gemini: conexão interrompida antes da confirmação final.")
            return
        }
        if (grokFinishRequested) {
            completeGrokLiveTranscription(webSocket, "")
            return
        }
        grokLiveWebSocket = null
        grokSocketReady = false
        archiveCurrentGrokTranscript()
        webSocket.cancel()
        scheduleGrokReconnect(message)
    }

    @Synchronized
    private fun completeGrokLiveTranscription(webSocket: WebSocket?, finalText: String) {
        if (grokCompletionHandled) return
        // Durante a finalização (finishRequested), aceita o complete de
        // qualquer fonte (onClosed, disconnect ou timeout de backup) mesmo
        // que o socket atual já tenha sido trocado/anulado.
        if (grokLiveWebSocket !== webSocket && grokLiveWebSocket != null && !grokFinishRequested) return

        val accumulatedText = synchronized(grokLiveFinalSegments) {
            buildString {
                grokLiveFinalSegments.forEach { segment ->
                    if (isNotEmpty()) append('\n')
                    append(segment)
                }
                if (grokLivePartialSegment.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(grokLivePartialSegment)
                }
            }.trim()
        }
        val sessionText = finalText.trim().ifBlank { accumulatedText }
        val mergedFinal = mergeGrokTranscript(grokTranscriptPrefix, sessionText)
        if (mergedFinal.isBlank()) {
            finishGrokWebSocketPermanently("o ${sttProviderName()} retornou uma transcrição vazia")
            return
        }

        grokCompletionHandled = true
        finishDeadlineMillis = 0L
        deepgramFinishRunnable?.let(handler::removeCallbacks)
        deepgramFinishRunnable = null
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveTranscriptText.append(mergedFinal)
            liveDraftText = ""
            rebuildLiveTranscriptDisplayLocked()
        }
        grokIntentionalClose = true
        grokFinishRequested = false
        grokSocketReady = false
        cancelGrokReconnectCallbacks()
        liveFinalizing = false
        liveUsesGrokWebSocket = false
        if (grokLiveWebSocket === webSocket) grokLiveWebSocket = null
        webSocket?.close(1000, "Concluído")
        liveDiagnosticContext?.recordState("DONE")
        emitGrokConnectionEvent(GrokConnectionEvent.DISCONNECTED)
        runOnUiThread {
            // Guarda o par plano/diarizado para a alternância instantânea da
            // checkbox (DENTRO da UI thread: o store toca nas Views e este
            // complete pode vir da thread do socket — fora dela, o setText
            // derruba a Activity com CalledFromWrongThreadException).
            storeReceivedTranscription(SttResponseParsers.stripDiarizationLabels(mergedFinal), mergedFinal)
            transcriptionTaskState = AssistantTaskState.DONE
            refiningTaskState = AssistantTaskState.IDLE
            renderLiveProgress()
            updateLiveTerminalText()
            renderTranscriptAccordingToTimestampSelection()
            status.text = ""
            updateTextEditorsLock()
        }
        finishLiveTranscriptOutput(null)
    }

    private fun scheduleGrokReconnect(reason: String) {
        if (!liveUsesGrokWebSocket || (!liveTranscribing && !liveFinalizing)) {
            emitGrokConnectionEvent(GrokConnectionEvent.DISCONNECTED)
            return
        }
        if (livePaused && !liveFinalizing) {
            grokConnectionState = GrokConnectionState.DISCONNECTED
            Log.i(TAG, "Grok WebSocket: desconectado durante a pausa; reconexão adiada")
            runOnUiThread { status.text = "Transcrição pausada. Reconectarei ao retomar." }
            return
        }
        if (grokReconnectRunnable != null) return
        if (grokReconnectAttempts >= GROK_MAX_RECONNECT_ATTEMPTS) {
            emitGrokConnectionEvent(GrokConnectionEvent.RECONNECT_FAILED, reason)
            finishGrokWebSocketPermanently("não foi possível reconectar após $GROK_MAX_RECONNECT_ATTEMPTS tentativas")
            return
        }
        grokReconnectAttempts += 1
        val exponential = GROK_RECONNECT_BASE_MILLIS * 2.0.pow((grokReconnectAttempts - 1).toDouble())
        val jittered = exponential * Random.nextDouble(0.75, 1.25)
        val delayMillis = jittered.toLong().coerceIn(250L, GROK_RECONNECT_MAX_MILLIS)
        emitGrokConnectionEvent(
            GrokConnectionEvent.RECONNECTING,
            "tentativa $grokReconnectAttempts/$GROK_MAX_RECONNECT_ATTEMPTS em ${delayMillis}ms: $reason"
        )
        val reconnect = Runnable {
            grokReconnectRunnable = null
            connectGrokLiveWebSocket(reconnecting = true)
        }
        grokReconnectRunnable = reconnect
        handler.postDelayed(reconnect, delayMillis)
    }

    private fun scheduleGrokReconnectCounterReset(webSocket: WebSocket) {
        grokStableResetRunnable?.let(handler::removeCallbacks)
        val reset = Runnable {
            if (grokLiveWebSocket === webSocket && grokSocketReady) {
                grokReconnectAttempts = 0
                grokAudioLossReported = false
            }
        }
        grokStableResetRunnable = reset
        handler.postDelayed(reset, GROK_STABLE_CONNECTION_MILLIS)
    }

    private fun archiveCurrentGrokTranscript() {
        synchronized(grokLiveFinalSegments) {
            val sessionText = buildString {
                grokLiveFinalSegments.forEach { segment ->
                    if (isNotEmpty()) append('\n')
                    append(segment)
                }
                if (grokLivePartialSegment.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(grokLivePartialSegment)
                }
            }.trim()
            grokTranscriptPrefix = mergeGrokTranscript(grokTranscriptPrefix, sessionText)
            grokLiveFinalSegments.clear()
            grokLivePartialSegment = ""
        }
    }

    private fun mergeGrokTranscript(prefix: String, continuation: String): String {
        val first = prefix.trim()
        val second = continuation.trim()
        if (first.isBlank()) return second
        if (second.isBlank()) return first
        if (sttIsGemini) return "$first\n$second"
        val firstWords = first.split(Regex("\\s+"))
        val secondWords = second.split(Regex("\\s+"))
        val maxOverlap = minOf(firstWords.size, secondWords.size, GROK_MAX_OVERLAP_WORDS)
        for (overlap in maxOverlap downTo GROK_MIN_OVERLAP_WORDS) {
            val suffix = firstWords.takeLast(overlap).joinToString(" ").lowercase(Locale.ROOT)
            val start = secondWords.take(overlap).joinToString(" ").lowercase(Locale.ROOT)
            if (suffix == start) {
                return (firstWords + secondWords.drop(overlap)).joinToString(" ")
            }
        }
        return "$first\n$second"
    }

    private fun sendGrokAudioDone(webSocket: WebSocket) {
        if (grokLiveWebSocket !== webSocket || !grokSocketReady) return
        if (sttIsGemini) {
            finishGeminiAudio(webSocket)
            return
        }
        val payload = when {
            sttIsDeepgram -> "{\"type\":\"CloseStream\"}"
            sttIsAssemblyai -> "{\"type\":\"Terminate\"}"
            sttIsMetamuse -> SttRequestBuilders.museEndStream()
            sttIsAlibaba -> SttRequestBuilders.alibabaFinishTask(alibabaTaskId.orEmpty())
            sttIsElevenlabs -> {
                // Força a finalização com um chunk de silêncio commitado (a VAD
                // fecharia sozinha, mas o commit garante o último segmento).
                val silence = ByteArray(3200)
                JSONObject()
                    .put("message_type", "input_audio_chunk")
                    .put("audio_base_64", android.util.Base64.encodeToString(silence, android.util.Base64.NO_WRAP))
                    .put("commit", true)
                    .put("sample_rate", LIVE_SAMPLE_RATE)
                    .toString()
            }
            else -> "{\"type\":\"audio.done\"}"
        }
        if (!webSocket.send(payload)) {
            handleGrokWebSocketDisconnect(webSocket, "não consegui finalizar o áudio no servidor")
        }
    }

    private fun finishGrokWebSocketPermanently(message: String) {
        grokIntentionalClose = true
        finishDeadlineMillis = 0L
        cancelGrokReconnectCallbacks()
        deepgramFinishRunnable?.let(handler::removeCallbacks)
        deepgramFinishRunnable = null
        val socket = grokLiveWebSocket
        grokLiveWebSocket = null
        grokSocketReady = false
        liveTranscribing = false
        liveFinalizing = false
        liveUsesGrokWebSocket = false
        runCatching { liveAudioRecord?.stop() }
        liveAudioRecord?.release()
        liveAudioRecord = null
        liveThread = null
        socket?.cancel()
        emitGrokConnectionEvent(GrokConnectionEvent.RECONNECT_FAILED, message)
        writeLiveFailureDiagnostics("websocket_terminal_failure")
        runOnUiThread {
            transcriptionTaskState = AssistantTaskState.ERROR
            refiningTaskState = AssistantTaskState.IDLE
            renderLiveProgress()
            status.text = "Erro do ${sttProviderName()}: $message"
            resetLiveMicButtons()
            updateTextEditorsLock()
        }
    }

    private fun cancelGrokReconnectCallbacks() {
        geminiSetupRunnable?.let(handler::removeCallbacks)
        geminiSetupRunnable = null
        geminiRotationRunnable?.let(handler::removeCallbacks)
        geminiFinishRunnable?.let(handler::removeCallbacks)
        geminiRotationRunnable = null
        geminiFinishRunnable = null
        grokReconnectRunnable?.let(handler::removeCallbacks)
        grokStableResetRunnable?.let(handler::removeCallbacks)
        grokReconnectRunnable = null
        grokStableResetRunnable = null
    }

    private fun sttProviderName(): String = when {
        sttIsGemini -> "Gemini"
        sttIsDeepgram -> "Deepgram"
        sttIsAssemblyai -> "AssemblyAI"
        sttIsElevenlabs -> "Scribe"
        sttIsMetamuse -> "Muse"
        sttIsAlibaba -> "Alibaba"
        else -> "Grok"
    }

    private fun emitGrokConnectionEvent(event: GrokConnectionEvent, detail: String? = null) {
        grokConnectionState = event.state
        liveDiagnosticContext?.recordState(event.name)
        val provider = sttProviderName()
        Log.i(TAG, "$provider WebSocket: ${event.state.label}${detail?.let { " - $it" }.orEmpty()}")
        runOnUiThread {
            if (!::status.isInitialized) return@runOnUiThread
            status.text = when (event) {
                GrokConnectionEvent.CONNECTING -> "Conectando ao $provider${detail?.let { ": $it" }.orEmpty()}..."
                GrokConnectionEvent.CONNECTED -> "Conectado ao $provider. Ouvindo e transcrevendo..."
                GrokConnectionEvent.RECONNECTING -> "Reconectando ao $provider${detail?.let { ": $it" }.orEmpty()}"
                GrokConnectionEvent.RECONNECTED -> if (sttIsMetamuse) {
                    "Reconectado ao $provider. Ouvindo o áudio atual.${detail?.let { " $it" }.orEmpty()}"
                } else {
                    "Reconectado ao $provider. Áudio recente reenviado."
                }
                GrokConnectionEvent.RECONNECT_FAILED -> "Falha na conexão com o $provider${detail?.let { ": $it" }.orEmpty()}"
                GrokConnectionEvent.AUDIO_LOST -> "Áudio perdido durante a reconexão: ${detail.orEmpty()}"
                GrokConnectionEvent.DISCONNECTED -> "Desconectado do $provider."
            }
            if (event == GrokConnectionEvent.AUDIO_LOST) {
                Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun toggleMicPause() {
        if (recordingActive) {
            recordingPaused = !recordingPaused
            val now = SystemClock.elapsedRealtime()
            if (recordingPaused) {
                livePausedAt = now
            } else {
                if (livePausedAt > 0L) livePausedAccumulatedMs += now - livePausedAt
                livePausedAt = 0L
            }
            buttonLiveMicTest?.alpha = if (recordingPaused) 0.55f else 1f
            buttonLiveMicTest?.contentDescription =
                if (recordingPaused) "Retomar gravação" else "Pausar gravação"
            return
        }
        toggleLiveMicPause()
    }

    private fun toggleLiveMicPause() {
        if (liveFinalizing) {
            // INT-3A §3.7 — na conclusão não há Pausar (o motor continua
            // trabalhando): o botão visível é Cancelar e ele encerra de fato.
            stopLiveMicTranscription(generateDefinitive = false)
            return
        }
        if (!liveTranscribing) return
        val now = SystemClock.elapsedRealtime()
        livePaused = !livePaused
        localLiveSession?.setPaused(livePaused)
        if (livePaused) {
            livePausedAt = now
            if (liveUsesGrokWebSocket) {
                synchronized(grokAudioLock) {
                    grokReplayBuffer.clear()
                    grokDisconnectedAudioBytes = 0L
                    grokAudioLossReported = false
                }
            }
            buttonLiveMicTest?.alpha = 0.55f
            buttonLiveMicTest?.contentDescription = "Retomar transcrição ao vivo"
            status.text = "Transcrição ao vivo pausada."
        } else {
            if (livePausedAt > 0L) {
                livePausedAccumulatedMs += now - livePausedAt
            }
            livePausedAt = 0L
            buttonLiveMicTest?.alpha = 1f
            buttonLiveMicTest?.contentDescription = "Pausar transcrição ao vivo"
            if (liveUsesGrokWebSocket && grokLiveWebSocket == null && grokReconnectRunnable == null) {
                grokReconnectAttempts = 0
                scheduleGrokReconnect("retomando após pausa")
            } else {
                status.text = "Ouvindo e transcrevendo ao vivo..."
            }
        }
    }

    private fun stopLiveMicTranscription(generateDefinitive: Boolean = true) {
        if (localLiveLoading) {
            localLiveLoading = false
            localLiveGeneration++
            liveTranscribing = false
            livePaused = false
            activeMicChannel = null
            handler.removeCallbacks(recordingTicker)
            resetLiveMicButtons()
            updateTextEditorsLock()
            status.text = "Carregamento local cancelado."
            return
        }
        if (localLiveSession != null) {
            stopLocalLiveMicTranscription(generateDefinitive)
            return
        }
        if (!liveUsesGrokWebSocket) {
            stopLiveServerLive(generateDefinitive)
            return
        }
        if (!liveTranscribing && liveThread == null && liveUploadExecutor == null && grokLiveWebSocket == null) return
        activeMicChannel = null
        val useGrokWebSocket = liveUsesGrokWebSocket
        liveDiagnosticContext?.recordState(if (generateDefinitive) "FINALIZING" else "STOPPED")
        liveTranscribing = false
        updateTextEditorsLock()
        livePaused = false
        livePausedAt = 0L
        val recordingThread = liveThread
        if (generateDefinitive) offerRefinement(redAudio, recordingThread) else resetRedAudio()
        recordingThread?.interrupt()
        liveThread = null
        try {
            liveAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        liveUploadExecutor?.shutdownNow()
        liveUploadExecutor = null
        synchronized(liveRequestLock) {
            liveDraftGeneration += 1
            liveCurrentCall?.cancel()
            liveCurrentCall = null
            liveCurrentCallIsFinal = false
        }
        synchronized(currentCalls) {
            currentCalls.forEach { it.cancel() }
            currentCalls.clear()
        }
        handler.removeCallbacks(recordingTicker)
        resetLiveMicButtons()
        if (useGrokWebSocket) {
            if (generateDefinitive) {
                progressPhase = ProgressPhase.TRANSCRIPTION
                transcriptionTaskState = AssistantTaskState.RUNNING
                refiningTaskState = AssistantTaskState.IDLE
                liveFinalizing = true
                grokFinishRequested = true
                liveAiProgress.visibility = View.VISIBLE
                renderLiveProgress()
                status.text = "Recebendo a transcrição final do ${sttProviderName()}..."
                // Deadline absoluto: completa até 10s após o pedido, mesmo que o
                // provedor continue mandando finais (evita travar para sempre).
                finishDeadlineMillis = SystemClock.elapsedRealtime() + if (sttIsGemini) GeminiSttProtocol.FINISH_TIMEOUT_MS else DEEPGRAM_FINISH_TIMEOUT_MILLIS
                val socket = grokLiveWebSocket
                finishingSocket = socket
                if (socket != null) {
                    sendGrokAudioDone(socket)
                }
                // Backup incondicional: mesmo sem socket pronto, o timeout
                // finaliza com o texto já recebido (evita ficar preso em
                // "esperando a transcrição final" quando a conexão caiu).
                deepgramFinishRunnable?.let(handler::removeCallbacks)
                val timeout = Runnable {
                    deepgramFinishRunnable = null
                    if (sttIsGemini) finishGrokWebSocketPermanently("Gemini: tempo esgotado aguardando confirmação final.")
                    else completeGrokLiveTranscription(finishingSocket ?: grokLiveWebSocket, "")
                }
                deepgramFinishRunnable = timeout
                handler.postDelayed(timeout, if (sttIsGemini) GeminiSttProtocol.FINISH_TIMEOUT_MS else DEEPGRAM_FINISH_TIMEOUT_MILLIS)
            } else {
                grokIntentionalClose = true
                grokFinishRequested = false
                grokSocketReady = false
                cancelGrokReconnectCallbacks()
                liveFinalizing = false
                liveUsesGrokWebSocket = false
                grokLiveWebSocket?.cancel()
                grokLiveWebSocket = null
                emitGrokConnectionEvent(GrokConnectionEvent.DISCONNECTED)
            }
            return
        }
    }

    private fun resetLiveMicButtons() {
        buttonLiveMicTest?.visibility = View.INVISIBLE
        buttonLiveMicTest?.alpha = 1f
        buttonLiveMicStop?.visibility = View.VISIBLE
        buttonLiveMicStop?.setImageResource(R.drawable.ic_mic_outline_red)
        buttonLiveMicStop?.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        buttonLiveMicStop?.contentDescription = "Transcrição ao vivo"
    }

    /**
     * INT-3A §3.7 — durante a conclusão não há Pausar: o botão de pausa vira um
     * Cancelar visível e funcional (o toque chama `toggleLiveMicPause`, que na
     * conclusão cancela de verdade).
     */
    private fun showConclusionCancelButton() {
        buttonLiveMicTest?.visibility = View.VISIBLE
        buttonLiveMicTest?.alpha = 1f
        buttonLiveMicTest?.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
        buttonLiveMicTest?.contentDescription = "Cancelar transcrição"
        buttonLiveMicStop?.visibility = View.INVISIBLE
    }

    private fun stopMicrophonePreview() {
        if (mediaRecorder != null) {
            try {
                mediaRecorder?.stop()
            } catch (_: Throwable) {
            }
            releaseRecorder()
            resetRecordingButton()
        }
    }

    private fun runLiveMicLoop() {
        val replay = liveServerReplay
        if (replay != null) {
            runLiveServerReplayLoop(replay)
            return
        }
        val session = liveServerSession ?: return
        fun reportMicFailure(message: String) {
            // INT-36 §2.4 — erro do microfone conclui com o que já foi gravado,
            // como num Parar, e diz na tela que o microfone falhou.
            runOnUiThread {
                if (liveTranscribing && session === liveServerSession) {
                    liveServerMicFailed = true
                    status.text = message
                    stopLiveMicTranscription(generateDefinitive = true)
                }
            }
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            reportMicFailure("Erro no microfone ao vivo: permissão removida. Concluindo com o áudio já gravado...")
            return
        }
        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBuffer <= 0) {
            reportMicFailure("Erro no microfone ao vivo: aparelho indisponível. Concluindo com o áudio já gravado...")
            return
        }
        val recordBufferSize = maxOf(minBuffer * 2, sampleRate)
        // INT-36 §2.5 — fatias curtas (10 ms) para o Parar ser percebido sem
        // atrasar o fechamento do último trecho.
        val readBuffer = ByteArray(minOf(minBuffer.coerceAtMost(sampleRate * 2), 320).coerceAtLeast(320))
        val capture = redAudio
        var recorder: AudioRecord? = null
        try {
            recorder = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, encoding, recordBufferSize)
            liveAudioRecord = recorder
            recorder.startRecording()
            while (true) {
                if (!liveTranscribing) break
                val read = recorder.read(readBuffer, 0, readBuffer.size)
                if (read < 0) {
                    if (liveTranscribing) throw IllegalStateException("Falha de leitura do microfone: $read")
                    break
                }
                if (read <= 0) continue
                if (livePaused) continue
                // A leitura que já estava em voo quando o Parar foi pedido ainda
                // pertence ao áudio captado até o toque: é entregue e o laço
                // encerra, sem emitir nova leitura de captura.
                val bytes = read - (read and 1)
                if (bytes > 0) deliverLiveServerPcm(session, capture, readBuffer, bytes)
            }
        } catch (e: Throwable) {
            if (liveTranscribing) {
                Log.e(TAG, "Live mic failed", e)
                liveDiagnosticContext?.recordState("FAILED")
                writeLiveFailureDiagnostics("microphone_capture_failure")
                reportMicFailure("Erro no microfone ao vivo. Concluindo com o áudio já gravado...")
            }
        } finally {
            try {
                recorder?.stop()
            } catch (_: Throwable) {
            }
            // INT-36 §2.5 — esvazia o que o AudioRecord já tinha capturado no
            // instante do Parar (nada novo é captado depois do toque) e só então
            // a thread de finalização fecha o último trecho. Roda na thread de
            // captura, nunca na thread principal, com teto de 500 ms.
            if (recorder != null && !livePaused) {
                drainLiveServerMicBuffer(recorder, session, capture, readBuffer)
            }
            try {
                recorder?.release()
            } catch (_: Throwable) {
            }
            liveAudioRecord = null
        }
    }

    /** INT-36 — entrega PCM do microfone à sessão e ao áudio do refino. */
    private fun deliverLiveServerPcm(
        session: LiveServerLiveSession,
        capture: RedMicAudio?,
        buffer: ByteArray,
        bytes: Int,
    ) {
        synchronized(liveServerLock) {
            if (session !== liveServerSession || session.phase != LiveServerPhase.ACTIVE) return
            capture?.append(buffer, bytes, false)
            session.feed(buffer, 0, bytes)
        }
    }

    /**
     * INT-36 §2.5 — drena o buffer que o AudioRecord já tinha capturado com
     * leitura não bloqueante, entregando na sessão e no áudio do refino, com
     * teto de 500 ms. Chamada pela thread de captura (nunca a principal).
     */
    private fun drainLiveServerMicBuffer(
        recorder: AudioRecord,
        session: LiveServerLiveSession,
        capture: RedMicAudio?,
        buffer: ByteArray,
    ) {
        val deadline = SystemClock.elapsedRealtime() + LIVE_SERVER_STOP_DRAIN_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val read = try {
                recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            } catch (_: Throwable) {
                break
            }
            if (read <= 0) break
            val bytes = read - (read and 1)
            if (bytes > 0) deliverLiveServerPcm(session, capture, buffer, bytes)
        }
    }

    /**
     * INT-35 — replay do APK de aceite: 1600 amostras (100 ms) a cada 100 ms,
     * o mesmo ritmo do replay do laboratório. Sem microfone. Em produção
     * `liveServerReplay` nunca é preenchido ([AcceptanceSeams.liveServerReplayAllowed] é false).
     */
    private fun runLiveServerReplayLoop(samples: ShortArray) {
        var offset = 0
        try {
            while (liveTranscribing && offset < samples.size) {
                if (livePaused) {
                    Thread.sleep(10)
                    continue
                }
                val end = minOf(samples.size, offset + 1_600)
                val chunk = samples.copyOfRange(offset, end)
                val bytes = ByteArray(chunk.size * 2)
                for (i in chunk.indices) {
                    val v = chunk[i].toInt()
                    bytes[2 * i] = (v and 0xFF).toByte()
                    bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
                }
                synchronized(liveServerLock) {
                    val session = liveServerSession
                    if (session != null && liveTranscribing) {
                        redAudio?.append(chunk)
                        session.feed(bytes, 0, bytes.size)
                    }
                }
                offset = end
                liveServerReplaySamples = offset
                Thread.sleep(100)
            }
        } catch (_: InterruptedException) {
        }
    }

    /**
     * INT-35 — entrada interna do APK de aceite para o ao vivo do servidor
     * local por replay (sem microfone). Só existe na variante `.asracceptance`:
     * o seam de produção responde false e isto lança.
     */
    internal fun injectLiveServerReplay(samples: ShortArray) {
        check(AcceptanceSeams.liveServerReplayAllowed() && packageName.endsWith(".asracceptance") && samples.isNotEmpty())
        check(!recordingActive && !liveTranscribing && !liveFinalizing)
        liveServerReplaySamples = 0
        liveServerReplay = samples.copyOf()
    }

    internal fun clearLiveServerReplay() {
        liveServerReplay = null
        liveServerReplaySamples = 0
    }

    /**
     * INT-35 — recibo JSON do estado puro do ao vivo pelo servidor (somente
     * leitura; usado pelo instrumento da variante de aceite). A variante base
     * deste harness devolve o mesmo formato com os trechos de 30 s que enviou.
     */
    internal fun liveServerReceiptJson(): String {
        val s = liveServerSession ?: return "{}"
        val blocks = JSONArray()
        for (b in s.blocksInfo) {
            blocks.put(JSONObject()
                .put("index", b.index)
                .put("startSample", b.startSample)
                .put("endSample", b.endSample ?: JSONObject.NULL)
                .put("startMs", b.startMs)
                .put("endMs", b.endMs ?: JSONObject.NULL)
                .put("state", b.state.name)
                .put("attempts", b.attempts)
                .put("close", b.close?.name ?: JSONObject.NULL)
                .put("silent", b.silent)
                .put("finalText", b.finalText ?: JSONObject.NULL)
                .put("previewText", b.previewText ?: JSONObject.NULL)
                .put("speechVerdict", b.speechVerdict?.name ?: JSONObject.NULL)
                .put("speechElapsedMs", b.speechElapsedMs ?: JSONObject.NULL)
                .put("speechMarked", b.speechMarked))
        }
        val gaps = JSONArray()
        for (g in s.gaps) {
            gaps.put(JSONObject().put("startMs", g.startMs).put("endMs", g.endMs).put("reason", g.reason))
        }
        return JSONObject()
            .put("phase", s.phase.name)
            .put("totalSamples", s.totalSamples)
            .put("displayText", s.displayText)
            .put("blocks", blocks)
            .put("gaps", gaps)
            .put("connectionWarning", s.connectionWarning)
            .put("micFailed", liveServerMicFailed)
            .put("retainedPcmBytes", s.retainedPcmBytes)
            .put("peakRetainedPcmBytes", s.peakRetainedPcmBytes)
            .put("nativeInstalled", NativeDependencyManager.isInstalled(this))
            .put("sileroModelBytes", NativeDependencyManager.sileroModelFile(this).let { if (it.isFile) it.length() else 0L })
            .put("speechChecks", synchronized(liveServerLock) { JSONArray(liveServerSpeechChecks) })
            .put("pendingSpeechChecks", s.pendingSpeechCheckCount)
            .put("speechMarkedCount", s.speechMarkedCount)
            .toString()
    }

    internal fun liveServerPhaseName(): String = liveServerSession?.phase?.name ?: "NONE"

    // ---------------------- INT-36: instrumento só do APK de aceite (.asracceptance)

    private fun liveProofAllowed(): Boolean =
        AcceptanceSeams.liveServerReplayAllowed() && packageName.endsWith(".asracceptance")

    internal fun liveServerStatusTextForProof(): String =
        if (liveProofAllowed()) status.text?.toString().orEmpty() else ""

    internal fun liveServerRefineVisibleForProof(): Boolean =
        liveProofAllowed() && refineButton?.visibility == View.VISIBLE

    /** WAV da gravação inteira desta sessão (áudio do "Refinar gravação"). */
    internal fun liveServerRecordedAudioForProof(): File? =
        if (liveProofAllowed()) redAudio?.finish() else null

    /** Inicia o mesmo `startRefinement` do diálogo "Refinar pela internet?". Chamar na thread principal. */
    internal fun liveServerStartRefineForProof(): Boolean {
        check(liveProofAllowed()) { "somente no APK de aceite" }
        if (refiningAudio) return false
        val audio = redAudio ?: return false
        val file = audio.finish() ?: return false
        val id = currentSttState().restId
        if (SttRoutePolicy.isLocalId(id)) return false
        val config = TranscriptionModelStore.exactConfig(id) ?: return false
        val options = captureOptions(config)
        startRefinement(audio, file, id, config, options, id)
        return true
    }

    internal fun liveServerRefiningForProof(): Boolean = refiningAudio

    /**
     * Transcrição de UM arquivo inteiro pelo mesmo `sendSingleToServer` do
     * fluxo de arquivo (PreparedUpload montado como no refino de WAV).
     * Chamar na thread principal; o texto sai em [liveServerFileForProofText].
     */
    internal fun liveServerStartFileForProof(file: File): Boolean {
        check(liveProofAllowed()) { "somente no APK de aceite" }
        if (liveServerFileProofRunning) return false
        val id = currentSttState().restId
        if (SttRoutePolicy.isLocalId(id)) return false
        val config = TranscriptionModelStore.exactConfig(id) ?: return false
        val options = captureOptions(config)
        liveServerFileProofRunning = true
        liveServerFileProofDone = false
        liveServerFileProofText = null
        Thread {
            try {
                val duration = ((file.length() - 44L) / 32L).coerceAtLeast(1L)
                val item = MediaItem(Uri.fromFile(file), file.name, "audio/wav", duration)
                val upload = UploadFile(file, item.mime, item.name)
                val prepared = PreparedUpload(0, item, upload, duration, "WAV 16 kHz", "WAV 16 kHz")
                val result = sendSingleToServer(
                    prepared, 1, StringBuilder(), AtomicLong(), AtomicLong(),
                    MutableTranscriptionRunTimings(), config, options
                )
                liveServerFileProofText = result.text
            } catch (e: Throwable) {
                liveServerFileProofText = "ERRO: ${e.javaClass.name}: ${e.message}"
            } finally {
                liveServerFileProofDone = true
                liveServerFileProofRunning = false
            }
        }.start()
        return true
    }

    internal fun liveServerFileForProofDone(): Boolean = liveServerFileProofDone

    internal fun liveServerFileForProofText(): String = liveServerFileProofText.orEmpty()

    private val liveServerListener = object : LiveServerLiveSession.Listener {
        override fun onChanged(session: LiveServerLiveSession) {
            applyLiveServerDisplay(session)
        }

        override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) {
            dispatchLiveServerUpload(session, upload)
        }

        override fun onConcluded(session: LiveServerLiveSession) {
            handler.post { onLiveServerConcluded(session) }
        }
    }

    private fun applyLiveServerDisplay(session: LiveServerLiveSession) {
        if (session !== liveServerSession) return
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveTranscriptText.append(session.displayText)
            liveDraftText = ""
        }
        runOnUiThread {
            if (session !== liveServerSession || isFinishing || isDestroyed) return@runOnUiThread
            updateLiveTerminalText()
            // INT-36 §2.6 — dois definitivos seguidos sem conexão avisam na tela
            // sem interromper a captura.
            if (session.phase == LiveServerPhase.ACTIVE && session.connectionWarning &&
                liveTranscribing && !livePaused
            ) {
                status.text = LIVE_SERVER_CONNECTION_WARNING
            }
        }
    }

    /**
     * Um upload por vez no executor do ao vivo. A prévia em voo é cancelada
     * quando chega outra prévia (substituída) ou um definitivo (prioridade);
     * prévias obsoletas ainda na fila são puladas por
     * [LiveServerLiveSession.isUploadWanted].
     */
    private fun dispatchLiveServerUpload(session: LiveServerLiveSession, upload: LiveServerUpload) {
        if (session !== liveServerSession) return
        val preview = upload.kind == LiveServerUploadKind.PREVIEW
        if (!preview) {
            // O definitivo tem prioridade: pede ao servidor que abandone a
            // prévia em voo (e o executor de prévias fica livre para a próxima).
            cancelLiveServerPreviewCall()
        }
        // Prévia em executor próprio e SEM cancelar a anterior a cada tique:
        // as que ficaram para trás são puladas por isUploadWanted (só a última
        // interessa). Assim o servidor recebe uma prévia por vez, sem enxurrada
        // de conexões canceladas, e o definitivo não espera a prévia.
        val executor = if (preview) livePreviewExecutor else liveUploadExecutor
        if (executor == null || executor.isShutdown) return
        try {
            executor.execute { runLiveServerUpload(session, upload) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun shutdownLiveServerExecutors() {
        liveUploadExecutor?.shutdownNow()
        liveUploadExecutor = null
        livePreviewExecutor?.shutdownNow()
        livePreviewExecutor = null
    }
    private fun cancelLiveServerPreviewCall() {
        synchronized(liveServerLock) {
            val call = liveServerPreviewCall
            liveServerPreviewCall = null
            val id = liveServerPreviewCallId
            liveServerPreviewCallId = -1L
            if (id >= 0L) liveServerCalls.remove(id)
            if (call != null) {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun cancelLiveServerCalls() {
        synchronized(liveServerLock) {
            liveServerPreviewCall = null
            liveServerPreviewCallId = -1L
            val calls = liveServerCalls.values.toList()
            liveServerCalls.clear()
            calls.forEach { call ->
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * INT-37 — porta Silero por bloco do ao vivo pelo servidor, a MESMA do ao
     * vivo local: `PreviewBlockFilterVadGate` sobre `WhisperNative.filterVad`
     * (modo 1 = Silero CPU, nível 1). O modelo vem do pacote de componentes
     * nativos (`NativeDependencyManager.sileroModelFile`), não de um modelo
     * local do Whisper. Sem o pacote/modelo a porta devolve Failure e o probe
     * trata como dúvida (avisa), sem descartar nem deixar de enviar áudio.
     */
    private fun liveServerSpeechGate(): PreviewBlockSpeechGate = PreviewBlockFilterVadGate(
        modelPath = {
            NativeDependencyManager.sileroModelFile(applicationContext)
                .takeIf { it.isFile && it.length() > 100_000L }?.absolutePath
        },
        filterVad = { input, output, modelPath, mode, level ->
            WhisperNative.filterVad(input, output, modelPath, mode, level)
        },
        tempDir = File(cacheDir, "live-server-vad").also { it.mkdirs() },
    )

    private fun runLiveServerUpload(session: LiveServerLiveSession, upload: LiveServerUpload) {
        val wanted = synchronized(liveServerLock) {
            session === liveServerSession && session.isUploadWanted(upload.id)
        }
        if (!wanted) return
        val result: LiveServerUploadResult = try {
            val text = sendLiveServerUpload(session, upload)
            // INT-38 — resposta vazia: a porta Silero continua sendo a que
            // decide o desfecho do definitivo, em pool assíncrono próprio.
            // INT-40 — definitivo com texto: o texto é confirmado e mostrado
            // na hora e a MESMA checagem roda em paralelo; o veredito só pode
            // acrescentar a marca de conferência. O envio do próximo trecho e
            // o Cancelar não esperam o detector.
            if (upload.kind == LiveServerUploadKind.FINAL) {
                if (text.isBlank()) {
                    scheduleLiveServerSpeechCheck(session, upload, textFinal = false)
                    return
                }
                // A espera é registrada ANTES de o texto ser confirmado: Parar
                // não pode concluir no intervalo entre mostrar o texto e
                // receber o veredito (cada checagem tem o prazo de 4 s).
                val textFinalCheck = synchronized(liveServerLock) {
                    session === liveServerSession && session.expectSpeechCheckForTextFinal(upload.id)
                }
                deliverLiveServerUploadResult(session, upload, LiveServerUploadResult.Success(text))
                if (textFinalCheck) scheduleLiveServerSpeechCheck(session, upload, textFinal = true)
                return
            }
            LiveServerUploadResult.Success(text)
        } catch (e: Throwable) {
            Log.i(TAG, "live_server_upload id=${upload.id} kind=${upload.kind} attempt=${upload.attempt} falhou: ${e.javaClass.simpleName}")
            if (isLiveServerConnectionFailure(e)) {
                LiveServerUploadResult.ConnectionFailure
            } else {
                LiveServerUploadResult.Failure
            }
        }
        deliverLiveServerUploadResult(session, upload, result)
    }

    private fun deliverLiveServerUploadResult(
        session: LiveServerLiveSession,
        upload: LiveServerUpload,
        result: LiveServerUploadResult,
    ) {
        synchronized(liveServerLock) {
            if (session === liveServerSession) session.onUploadResult(upload.id, result)
        }
    }

    private fun deliverLiveServerSpeechVerdict(
        session: LiveServerLiveSession,
        upload: LiveServerUpload,
        verdict: LiveServerSpeechVerdict,
        elapsedMs: Long,
    ) {
        synchronized(liveServerLock) {
            if (session === liveServerSession) {
                session.onTextSpeechCheckResult(upload.id, verdict, elapsedMs)
            }
        }
    }

    /**
     * INT-40 — recibo de uma checagem do detector: veredito, tempo de parede e
     * intervalo do trecho. Não inclui o texto transcrito (o log comum também
     * não o guarda).
     */
    private fun speechCheckJson(
        upload: LiveServerUpload,
        verdict: LiveServerSpeechVerdict,
        elapsedMs: Long,
        textFinal: Boolean,
        notStarted: Boolean,
    ): JSONObject {
        val check = JSONObject()
            .put("block", upload.blockIndex)
            .put("attempt", upload.attempt)
            .put("uploadId", upload.id)
            .put("result", verdict.name)
            .put("elapsedMs", elapsedMs)
            .put("startMs", upload.startMs)
            .put("endMs", upload.endMs)
            .put("source", if (textFinal) "text_final" else "empty_final")
        if (notStarted) check.put("notStarted", true)
        return check
    }

    private class LiveServerSpeechCheckKey(val session: LiveServerLiveSession, val blockIndex: Int)

    private fun scheduleLiveServerSpeechCheck(
        session: LiveServerLiveSession,
        upload: LiveServerUpload,
        textFinal: Boolean,
    ) {
        val key = LiveServerSpeechCheckKey(session, upload.blockIndex)
        val gate = try { liveServerSpeechGate() } catch (_: Throwable) { null }
        val started = LiveServerSpeechProbe.submit(
            key = key,
            gate = gate,
            pcm16le = upload.pcm,
            wsSample = upload.startMs * 16L,
            weSample = upload.endMs * 16L,
            timeoutMs = LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS,
        ) { verdict, elapsedMs ->
            val check = speechCheckJson(upload, verdict, elapsedMs, textFinal, notStarted = false)
            synchronized(liveServerLock) { liveServerSpeechChecks.add(check) }
            Log.i(
                TAG,
                "live_server_speech_check block=${upload.blockIndex} attempt=${upload.attempt} " +
                    "id=${upload.id} result=${verdict.name} elapsed_ms=$elapsedMs " +
                    "start_ms=${upload.startMs} end_ms=${upload.endMs} source=${check.optString("source")}",
            )
            if (textFinal) {
                // INT-40 — definitivo já confirmado com texto: o veredito só
                // decide se a linha de conferência aparece; nunca apaga texto.
                deliverLiveServerSpeechVerdict(session, upload, verdict, elapsedMs)
            } else {
                val result = when (verdict) {
                    LiveServerSpeechVerdict.SPEECH -> LiveServerUploadResult.EmptySpeech
                    LiveServerSpeechVerdict.NO_SPEECH -> LiveServerUploadResult.EmptyNoSpeech
                    LiveServerSpeechVerdict.DOUBT -> LiveServerUploadResult.EmptyDoubt
                }
                deliverLiveServerUploadResult(session, upload, result)
            }
        }
        if (!started) {
            val check = speechCheckJson(
                upload, LiveServerSpeechVerdict.DOUBT, 0L, textFinal, notStarted = true,
            )
            synchronized(liveServerLock) { liveServerSpeechChecks.add(check) }
            Log.i(
                TAG,
                "live_server_speech_check block=${upload.blockIndex} attempt=${upload.attempt} " +
                    "id=${upload.id} result=DOUBT elapsed_ms=0 not_started=true " +
                    "start_ms=${upload.startMs} end_ms=${upload.endMs} source=${check.optString("source")}",
            )
            if (textFinal) {
                deliverLiveServerSpeechVerdict(
                    session, upload, LiveServerSpeechVerdict.DOUBT, 0L,
                )
            } else {
                deliverLiveServerUploadResult(session, upload, LiveServerUploadResult.EmptyDoubt)
            }
        }
    }

    /** INT-36 — falta de conexão (rede/timeout do OkHttp) é diferente de o servidor responder erro. */
    private fun isLiveServerConnectionFailure(e: Throwable): Boolean = e is IOException

    private fun sendLiveServerUpload(session: LiveServerLiveSession, upload: LiveServerUpload): String {
        val config = checkNotNull(liveRemoteConfig)
        val options = checkNotNull(liveOptions)
        var call: Call? = null
        try {
            return SttRunPlan.RemoteAction(
                config, options, TranscriptionModelStore::readConfigs, ::routeAuthorized
            ).dispatch { _, opts ->
                // O servidor local muda de contrato com o motor anunciado em /health.
                refreshServerModelBeforeRequest()
                val nemotron = TranscriptionModelStore.nemotronActive()
                val diarize = nemotron && opts.diarize
                val timestamps = nemotron && opts.timestamps
                val spec = SttRequestBuilders.localServerOccurrence(
                    engine = if (nemotron) LocalServerEngine.NEMOTRON else LocalServerEngine.GRANITE,
                    language = if (nemotron) opts.nemotron else null,
                    diarize = diarize,
                    timestamps = timestamps,
                )
                val chosen = if (upload.kind == LiveServerUploadKind.FINAL) finalizationClient else client
                LocalServerLiveUpload.perform(
                    client = chosen,
                    spec = spec,
                    pcm = upload.pcm,
                    fileName = "live_server_${upload.id}.wav",
                    nemotron = nemotron,
                    diarize = diarize,
                    timestamps = timestamps,
                    onCall = { c ->
                        call = c
                        var cancelNow = false
                        synchronized(liveServerLock) {
                            if (session !== liveServerSession || !session.isUploadWanted(upload.id)) {
                                cancelNow = true
                            } else {
                                liveServerCalls[upload.id] = c
                                if (upload.kind == LiveServerUploadKind.PREVIEW) {
                                    liveServerPreviewCall = c
                                    liveServerPreviewCallId = upload.id
                                }
                            }
                        }
                        if (cancelNow) c.cancel()
                    },
                )
            }
        } finally {
            synchronized(liveServerLock) {
                liveServerCalls.remove(upload.id)
                if (liveServerPreviewCallId == upload.id) {
                    liveServerPreviewCall = null
                    liveServerPreviewCallId = -1L
                }
            }
        }
    }

    /**
     * INT-35 — Parar/Cancelar do ao vivo pelo servidor local. No Parar, o
     * engine fecha o trecho aberto e envia o resto como definitivo; a conclusão
     * chega assíncrona em [onLiveServerConcluded]. No cancelamento, nada é
     * gravado e nada é repetido.
     */
    private fun stopLiveServerLive(generateDefinitive: Boolean) {
        val session = liveServerSession ?: return
        when (session.phase) {
            LiveServerPhase.ACTIVE -> {
                if (!generateDefinitive && liveFinalizing) {
                    // INT-36 — Cancelar durante o dreno do Parar (ou já na
                    // conclusão): preserva o áudio já gravado e o refino.
                    cancelLiveServerFinalization(session)
                    return
                }
                activeMicChannel = null
                liveDiagnosticContext?.recordState(if (generateDefinitive) "FINALIZING" else "STOPPED")
                liveTranscribing = false
                updateTextEditorsLock()
                val recordingThread = liveThread
                liveThread = null
                val captureAudio = redAudio
                handler.removeCallbacks(recordingTicker)
                if (generateDefinitive) {
                    // INT-36 §2.5 — o Parar NÃO fecha o último trecho enquanto a
                    // thread de captura não devolver o que o AudioRecord já tinha
                    // capturado. A espera é limitada a 500 ms, fora da thread
                    // principal; o dreno entrega na sessão e no áudio do refino.
                    progressPhase = ProgressPhase.TRANSCRIPTION
                    transcriptionTaskState = AssistantTaskState.DONE
                    refiningTaskState = AssistantTaskState.RUNNING
                    liveAiProgress.visibility = View.VISIBLE
                    renderLiveProgress()
                    status.visibility = View.VISIBLE
                    status.text = "Concluindo a transcrição: enviando os trechos finais ao servidor..."
                    liveFinalizing = true
                    showConclusionCancelButton()
                    updateTextEditorsLock()
                    offerRefinement(captureAudio, recordingThread)
                    Thread {
                        try {
                            recordingThread?.join(LIVE_SERVER_STOP_DRAIN_TIMEOUT_MS)
                        } catch (_: InterruptedException) {
                        }
                        synchronized(liveServerLock) {
                            if (session === liveServerSession && session.phase == LiveServerPhase.ACTIVE) {
                                session.stop()
                            }
                        }
                    }.start()
                } else {
                    livePaused = false
                    livePausedAt = 0L
                    synchronized(liveServerLock) {
                        if (session === liveServerSession) session.cancel()
                    }
                    resetRedAudio()
                    cancelLiveServerCalls()
                    shutdownLiveServerExecutors()
                    liveFinalizing = false
                    liveServerReplay = null
                    resetLiveMicButtons()
                    updateTextEditorsLock()
                    status.text = "Transcrição ao vivo encerrada."
                }
            }
            LiveServerPhase.STOPPING -> {
                if (!generateDefinitive) cancelLiveServerFinalization(session)
            }
            else -> {
                if (!generateDefinitive) {
                    shutdownLiveServerExecutors()
                    liveFinalizing = false
                    resetLiveMicButtons()
                    updateTextEditorsLock()
                }
            }
        }
    }

    private fun cancelLiveServerFinalization(session: LiveServerLiveSession) {
        synchronized(liveServerLock) {
            if (session === liveServerSession) session.cancel()
        }
        cancelLiveServerCalls()
        shutdownLiveServerExecutors()
        liveFinalizing = false
        livePaused = false
        livePausedAt = 0L
        liveServerReplay = null
        // INT-36 §2.3 — o texto confirmado, as prévias e o áudio gravado ficam;
        // o botão de refinar continua disponível (nada de resetRedAudio aqui).
        offerRefinement(redAudio)
        resetLiveMicButtons()
        updateTextEditorsLock()
        liveDiagnosticContext?.recordState("STOPPED")
        if (!isFinishing && !isDestroyed) {
            status.text = "Transcrição cancelada; trechos pendentes ficaram sem transcrição. " +
                "O áudio foi mantido para refinar."
        }
    }

    private fun onLiveServerConcluded(session: LiveServerLiveSession) {
        if (session !== liveServerSession) return
        if (isFinishing || isDestroyed) return
        val micFailed = liveServerMicFailed
        val text = session.displayText
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveTranscriptText.append(text)
            liveDraftText = ""
        }
        updateLiveTerminalText()
        shutdownLiveServerExecutors()
        liveFinalizing = false
        livePaused = false
        livePausedAt = 0L
        liveServerReplay = null
        resetLiveMicButtons()
        updateTextEditorsLock()
        // INT-38 — silêncio legítimo confirmado pelo detector também conclui
        // sem texto; só é "sem áudio" quando nenhum bloco/amostra foi gravado
        // ou quando o microfone falhou (aí o status próprio de falha fica).
        if (text.isBlank() && (micFailed || session.blocksInfo.isEmpty())) {
            liveDiagnosticContext?.recordState("FAILED")
            writeLiveFailureDiagnostics("missing_audio")
            val emptyStatus = if (micFailed) LIVE_SERVER_MIC_FAILED_EMPTY_STATUS else "Nenhum áudio foi gravado."
            status.text = emptyStatus
            finishLiveTranscriptOutput(null, blankStatus = emptyStatus)
            return
        }
        liveDiagnosticContext?.recordState("DONE")
        refiningTaskState = AssistantTaskState.DONE
        renderLiveProgress()
        val finalStatus = buildString {
            if (micFailed) append(LIVE_SERVER_MIC_FAILED_STATUS)
            if (session.gaps.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append("Transcrição concluída com trecho(s) sem confirmação do servidor.")
            }
            if (session.speechMarkedCount > 0) {
                if (isNotEmpty()) append(' ')
                append(LIVE_SERVER_SPEECH_MARKED_STATUS)
            }
        }
        status.text = finalStatus
        finishLiveTranscriptOutput(null, finalStatus)
    }

    private fun buildMultipartBody(spec: SttRequestSpec, uploadFile: UploadFile): RequestBody {
        val fileField = requireNotNull(spec.fileField) { "Contrato STT sem campo de arquivo." }
        return MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply {
                spec.multipartFields.forEach { field ->
                    addFormDataPart(field.name, field.value)
                }
            }
            // O arquivo permanece por último para preservar o contrato do Grok.
            .addFormDataPart(
                fileField,
                uploadFile.file.name,
                uploadFile.file.asRequestBody(uploadFile.mime.toMediaType())
            )
            .build()
    }

    private fun buildPostRequest(spec: SttRequestSpec, body: RequestBody): Request =
        Request.Builder()
            .url(spec.url)
            .apply {
                spec.headers.forEach { header(it.name, it.value) }
            }
            .post(body)
            .build()
    private fun sendGrokApiTranscription(
        uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null, terminalLines: StringBuilder? = null
    ): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.apiKey())
        require(GrokApiSettings.isPlausibleXaiKey(apiKey)) { "A chave API da xAI salva nas configurações é inválida." }
        val requestSpec = SttRequestBuilders.grokRest(
            apiKey = apiKey,
            // multi/custom com vários omitem o language (detecção nativa da xAI).
            language = options.grok,
            diarize = SttDiarization.grokRestDiarize(options.diarize),
            keywords = options.keywords,
        )
        val requestBody = buildMultipartBody(requestSpec, uploadFile)
        val request = buildPostRequest(requestSpec, requestBody)
        val protectedBatch = transcriptionMode && isLiveFinal == null
        val metrics = grokBatchMetrics
        fun executeOnce(): GrokSttRequestPolicy.Reply<String> {
            val call = (if (protectedBatch) grokBatchClient else client).newCall(request)
            currentCalls.add(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    liveCurrentCall = call
                    liveCurrentCallIsFinal = isLiveFinal
                }
            }
            try {
                if (protectedBatch) ensureNotCancelled()
                call.execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    return GrokSttRequestPolicy.Reply(response.code, body, response.header("Retry-After"))
                }
            } finally {
                if (protectedBatch) GrokSttRequestPolicy.sharedPacer.end()
                currentCalls.remove(call)
                if (isLiveFinal != null) {
                    synchronized(liveRequestLock) {
                        if (liveCurrentCall == call) {
                            liveCurrentCall = null
                            liveCurrentCallIsFinal = false
                        }
                    }
                }
            }
        }
        fun logPolicy(line: String) {
            Log.i(TAG, line)
            if (terminalLines != null) {
                appendTerminal(terminalLines, line)
                runOnUiThread { updateTerminalText(terminalLines) }
            }
        }
        val reply = if (protectedBatch) {
            GrokSttRequestPolicy.execute(
                checkCancelled = { ensureNotCancelled() }, request = ::executeOnce,
                metrics = metrics, onRetry = ::logPolicy, onResponse = ::logPolicy,
            )
        } else executeOnce()
        if (reply.status !in 200..299) {
            throw IllegalStateException("Grok respondeu ${reply.status}: ${reply.value.take(240)}")
        }
        val payload = JSONObject(reply.value)
        val rawText = payload.optString("text").trim()
        if (rawText.isBlank()) throw IllegalStateException("O Grok retornou uma transcrição vazia.")
        return SttResponseParsers.formatGrokDiarizedTranscript(payload, rawText, options.diarize)
    }

    private fun sendDeepgramApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.deepgramApiKey())
        require(GrokApiSettings.isPlausibleDeepgramKey(apiKey)) { "A chave API do Deepgram salva nas configurações é inválida." }
        val requestSpec = SttRequestBuilders.deepgramRest(
            apiKey = apiKey,
            language = checkNotNull(options.deepgram),
            diarize = options.diarize,
            keywords = options.keywords,
        )
        val requestBody = uploadFile.file.asRequestBody(uploadFile.mime.toMediaType())
        var attempt = 0
        while (true) {
            attempt += 1
            val call = client.newCall(buildPostRequest(requestSpec, requestBody))
            currentCalls.add(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    liveCurrentCall = call
                    liveCurrentCallIsFinal = isLiveFinal
                }
            }
            try {
                call.execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw IllegalStateException("Deepgram respondeu ${response.code}: ${body.take(240)}")
                    val payload = JSONObject(body)
                    val results = payload.optJSONObject("results")
                    val channels = results?.optJSONArray("channels")
                    val alternatives = channels?.optJSONObject(0)?.optJSONArray("alternatives")
                    val rawText = alternatives?.optJSONObject(0)?.optString("transcript")?.trim().orEmpty()
                    if (rawText.isBlank()) {
                        val duration = results?.optString("duration").orEmpty()
                        val language = channels?.optJSONObject(0)?.optString("detected_language").orEmpty()
                        throw IllegalStateException(
                            "O Deepgram retornou uma transcrição vazia (duration=${duration.ifBlank { "?" }}, " +
                                "language=${language.ifBlank { "?" }}, arquivo=${uploadFile.file.name} " +
                                "(${uploadFile.file.length()} bytes), resposta=${body.take(300)})"
                        )
                    }
                    return rawText
                }
            } catch (error: java.io.IOException) {
                // StreamReset HTTP/2 (race de conexão) é benigno: o body é um
                // arquivo (replayable) e uma única nova tentativa resolve.
                if (attempt >= 2) throw IllegalStateException("Deepgram falhou após 2 tentativas: ${error.message}")
                Thread.sleep(300)
            } finally {
                currentCalls.remove(call)
                if (isLiveFinal != null) {
                    synchronized(liveRequestLock) {
                        if (liveCurrentCall == call) {
                            liveCurrentCall = null
                            liveCurrentCallIsFinal = false
                        }
                    }
                }
            }
        }
    }

    private fun sendAssemblyaiApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.assemblyaiApiKey())
        require(GrokApiSettings.isPlausibleAssemblyaiKey(apiKey)) { "A chave API da AssemblyAI salva nas configurações é inválida." }
        val (languageDetection, languageCode) = options.assemblyRest
        val (speakerLabels, punctuate) =
            SttDiarization.assemblyaiRest(options.diarize)
        val requestSpec = SttRequestBuilders.assemblyaiRest(
            apiKey = apiKey,
            languageDetection = languageDetection,
            languageCode = languageCode,
            speakerLabels = speakerLabels,
            punctuate = punctuate,
            keywords = options.keywords,
        )
        val requestBody = buildMultipartBody(requestSpec, uploadFile)
        val call = client.newCall(
            buildPostRequest(requestSpec, requestBody)
        )
        currentCalls.add(call)
        if (isLiveFinal != null) {
            synchronized(liveRequestLock) {
                liveCurrentCall = call
                liveCurrentCallIsFinal = isLiveFinal
            }
        }
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IllegalStateException("AssemblyAI respondeu ${response.code}: ${body.take(240)}")
                val payload = JSONObject(body)
                val rawText = payload.optString("text").trim()
                if (rawText.isEmpty()) throw IllegalStateException("A AssemblyAI retornou uma transcrição vazia.")
                return rawText
            }
        } finally {
            currentCalls.remove(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    if (liveCurrentCall == call) {
                        liveCurrentCall = null
                        liveCurrentCallIsFinal = false
                    }
                }
            }
        }
    }

    private fun sendElevenlabsApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.elevenlabsApiKey())
        require(GrokApiSettings.isPlausibleElevenlabsKey(apiKey)) { "A chave API da ElevenLabs salva nas configurações é inválida." }
        val languageCode = options.elevenRest
        val requestSpec = SttRequestBuilders.elevenlabsRest(
            apiKey = apiKey,
            languageCode = languageCode,
            // Scribe v2 REST: diarize=true quando a checkbox está marcada.
            diarize = SttDiarization.elevenlabsRestDiarize(options.diarize),
            keywords = options.keywords,
        )
        val requestBody = buildMultipartBody(requestSpec, uploadFile)
        val call = client.newCall(
            buildPostRequest(requestSpec, requestBody)
        )
        currentCalls.add(call)
        if (isLiveFinal != null) {
            synchronized(liveRequestLock) {
                liveCurrentCall = call
                liveCurrentCallIsFinal = isLiveFinal
            }
        }
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IllegalStateException("ElevenLabs respondeu ${response.code}: ${body.take(240)}")
                val payload = JSONObject(body)
                val rawText = payload.optString("text").trim()
                if (rawText.isEmpty()) throw IllegalStateException("A ElevenLabs retornou uma transcrição vazia.")
                return rawText
            }
        } finally {
            currentCalls.remove(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    if (liveCurrentCall == call) {
                        liveCurrentCall = null
                        liveCurrentCallIsFinal = false
                    }
                }
            }
        }
    }

    private fun sendMetamuseApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.metamuseApiKey())
        require(GrokApiSettings.isPlausibleMetamuseKey(apiKey)) { "A chave API do Muse Voice salva nas configurações é inválida." }
        val mode = SttDiarization.museMode(options.diarize)
        val requestSpec = SttRequestBuilders.museRest(apiKey = apiKey)
        val requestJson = SttRequestBuilders.museRestRequestJson(
            mode = mode,
            languageBias = options.muse,
            keywords = options.keywords,
        )
        // O one-shot do Muse recebe os parâmetros como parte JSON "request"
        // (application/json) + o áudio como parte "audio" (não são form fields).
        // O corpo sai do museRestBody com headers mínimos (ver o kdoc lá).
        val requestBody = SttRequestBuilders.museRestBody(
            requestJson = requestJson,
            fileName = uploadFile.file.name,
            audioFile = uploadFile.file
        )
        val call = client.newCall(buildPostRequest(requestSpec, requestBody))
        currentCalls.add(call)
        if (isLiveFinal != null) {
            synchronized(liveRequestLock) {
                liveCurrentCall = call
                liveCurrentCallIsFinal = isLiveFinal
            }
        }
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IllegalStateException("Muse respondeu ${response.code}: ${body.take(240)}")
                val payload = JSONObject(body)
                val turns = payload.optJSONArray("turns")
                if (turns != null && turns.length() > 0) {
                    val diarized = SttResponseParsers.formatMetamuseDiarizedTurns(turns)
                    if (diarized.isNotBlank()) return diarized
                }
                val rawText = payload.optString("transcript").trim()
                if (rawText.isEmpty()) throw IllegalStateException("O Muse retornou uma transcrição vazia.")
                return rawText
            }
        } finally {
            currentCalls.remove(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    if (liveCurrentCall == call) {
                        liveCurrentCall = null
                        liveCurrentCallIsFinal = false
                    }
                }
            }
        }
    }

    private fun sendGeminiApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null, terminalLines: StringBuilder? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.googleAiStudioApiKey())
        require(GeminiSttProtocol.plausibleKey(apiKey)) { "Insira a chave API do Google AI Studio nas configurações." }
        require(uploadFile.file.length() in 1..2_000_000_000L) { "Gemini aceita arquivos de até 2 GB." }
        val languages = options.gemini
        val diarize = options.diarize
        val keywords = options.keywords
        // Valida incompatibilidades antes de subir o áudio.
        val timestamps = transcriptionMode && GrokApiSettings.geminiTimestamps()
        GeminiSttProtocol.restBody("", uploadFile.mime, languages, diarize, keywords, timestamps)
        val limitMs = if (diarize || timestamps) 1_800_000L else 3_600_000L
        val durationMs = probeDurationMs(uploadFile.file)
        require(durationMs == null || durationMs <= limitMs) {
            "Gemini aceita até ${limitMs / 60_000} minutos por arquivo nesta configuração. Divida o áudio."
        }
        val protectedBatch = transcriptionMode && isLiveFinal == null
        val quota = if (protectedBatch) GeminiSttQuotaStore.policy(apiKey) else null
        quota?.checkAvailable()
        val baseHttp = client.newBuilder().connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        // A espera por uma permissão pode durar minutos. Read/connect timeout
        // continuam ativos; o deadline total não deve cancelar a fila de pacing.
        val http = if (quota != null) GeminiSttHttpClient.create(
            baseHttp.newBuilder().callTimeout(0, TimeUnit.SECONDS).build(), quota, { ensureNotCancelled() },
        ) else baseHttp
        fun execute(request: Request, cleanup: Boolean = false): Pair<String, String?> {
            val inference = quota != null && !cleanup && request.method == "POST" && request.url.toString() == GeminiSttProtocol.REST_URL
            fun executeOnce(): GeminiSttRequestPolicy.Reply<Pair<String, String?>> {
                if (!cleanup && cancelRequested) throw CancellationException()
                val call = (if (cleanup) http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build() else http).newCall(request)
                if (!cleanup) currentCalls.add(call)
                if (!cleanup && isLiveFinal != null) synchronized(liveRequestLock) {
                    liveCurrentCall = call
                    liveCurrentCallIsFinal = isLiveFinal
                }
                try {
                    if (!cleanup && cancelRequested) { call.cancel(); throw CancellationException() }
                    call.execute().use { response ->
                        val raw = response.body?.string().orEmpty()
                        val details = if (response.code == 429) GeminiSttProtocol.quotaErrorDetails(raw) else false to 0L
                        return GeminiSttRequestPolicy.Reply(response.code, raw to response.header("X-Goog-Upload-URL"),
                            response.headers.toMultimap().mapValues { it.value.last() }, details.first, details.second)
                    }
                } finally {
                    if (inference) quota?.end()
                    currentCalls.remove(call)
                    synchronized(liveRequestLock) {
                        if (liveCurrentCall === call) { liveCurrentCall = null; liveCurrentCallIsFinal = false }
                    }
                }
            }
            val reply = if (inference) quota!!.execute(
                checkCancelled = { ensureNotCancelled() }, request = ::executeOnce,
                onRetry = { line ->
                    Log.i(TAG, line)
                    if (terminalLines != null) {
                        appendTerminal(terminalLines, line)
                        runOnUiThread { updateTerminalText(terminalLines) }
                    }
                },
            ) else executeOnce()
            if (reply.status !in 200..299) {
                throw IllegalStateException(if (reply.dailyExhausted) "Gemini: cota diária esgotada; novos envios bloqueados até a meia-noite do Pacífico."
                    else "Gemini respondeu HTTP ${reply.status}.")
            }
            return reply.value
        }
        fun builder(url: String): Request.Builder = Request.Builder().url(url).header("x-goog-api-key", apiKey)
        val jsonMime = "application/json".toMediaType()
        var fileName: String? = null
        try {
            val metadata = JSONObject().put("file", JSONObject().put("display_name", "sig-transcribe"))
            val (_, uploadUrl) = execute(builder(GeminiSttProtocol.FILES_URL)
                .header("X-Goog-Upload-Protocol", "resumable").header("X-Goog-Upload-Command", "start")
                .header("X-Goog-Upload-Header-Content-Type", uploadFile.mime)
                .header("X-Goog-Upload-Header-Content-Length", uploadFile.file.length().toString())
                .post(metadata.toString().toRequestBody(jsonMime)).build())
            val (uploaded, _) = execute(builder(GeminiSttProtocol.uploadUrl(uploadUrl.orEmpty()))
                .header("X-Goog-Upload-Command", "upload, finalize").header("X-Goog-Upload-Offset", "0")
                .post(uploadFile.file.asRequestBody(uploadFile.mime.toMediaType())).build())
            var file = JSONObject(uploaded).getJSONObject("file")
            fileName = file.getString("name")
            val fileUrl = GeminiSttProtocol.fileUrl(fileName)
            val deadline = SystemClock.elapsedRealtime() + 180_000L
            while (file.optString("state") == "PROCESSING") {
                if (cancelRequested) throw CancellationException()
                require(SystemClock.elapsedRealtime() < deadline) { "Gemini: tempo esgotado no processamento do arquivo." }
                Thread.sleep(500L)
                val (polled, _) = execute(builder(fileUrl).get().build())
                file = JSONObject(polled)
            }
            require(file.optString("state") != "FAILED") { "Gemini não conseguiu processar o arquivo." }
            val body = GeminiSttProtocol.restBody(file.getString("uri"), uploadFile.mime, languages, diarize, keywords, timestamps)
            val (result, _) = execute(builder(GeminiSttProtocol.REST_URL).post(body.toRequestBody(jsonMime)).build())
            return GeminiSttProtocol.restText(JSONObject(result), diarize)
        } finally {
            fileName?.let { name -> runCatching { execute(builder(GeminiSttProtocol.fileUrl(name)).delete().build(), cleanup = true) } }
        }
    }

    private fun sendAlibabaApiTranscription(uploadFile: UploadFile, options: RequestOptions, isLiveFinal: Boolean? = null): String {
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.alibabaApiKey())
        require(GrokApiSettings.isPlausibleAlibabaKey(apiKey)) { "Insira a chave API do Alibaba Cloud nas configurações." }
        val requestSpec = SttRequestBuilders.alibabaRest(apiKey = apiKey)
        val wavBytes = uploadFile.file.readBytes()
        val dataUri = "data:audio/wav;base64," +
            android.util.Base64.encodeToString(wavBytes, android.util.Base64.NO_WRAP)
        val requestJson = SttRequestBuilders.alibabaRestBody(
            audioDataUri = dataUri,
            languageHints = options.alibaba,
            vocabulary = SttKeywords.alibabaVocabulary(options.keywords, isLive = false),
        )
        val call = client.newCall(
            Request.Builder()
                .url(requestSpec.url)
                .apply {
                    requestSpec.headers.forEach { header(it.name, it.value) }
                }
                .post(requestJson.toRequestBody("application/json".toMediaType()))
                .build()
        )
        currentCalls.add(call)
        if (isLiveFinal != null) {
            synchronized(liveRequestLock) {
                liveCurrentCall = call
                liveCurrentCallIsFinal = isLiveFinal
            }
        }
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                val code = response.code
                if (code == 401 || code == 403) {
                    throw IllegalStateException("${SttRequestBuilders.ALIBABA_AUTH_ERROR} (HTTP $code)")
                }
                if (code == 429) {
                    throw IllegalStateException("${SttRequestBuilders.ALIBABA_RATE_LIMIT_ERROR} (HTTP 429)")
                }
                val payload = runCatching { JSONObject(body) }.getOrNull()
                val errorCode = payload?.optString("code").orEmpty()
                val errorMessage = payload?.optString("message").orEmpty()
                if (errorCode in listOf("InvalidApiKey", "Unauthorized", "Forbidden", "AccessDenied")) {
                    throw IllegalStateException(SttRequestBuilders.ALIBABA_AUTH_ERROR)
                }
                if (errorCode == "CLIENT_ERROR" && "NO_WORDS" in errorMessage) {
                    return ""
                }
                if (!response.isSuccessful) {
                    throw IllegalStateException("Alibaba respondeu $code: ${body.take(240)}")
                }
                if (errorCode.isNotBlank()) {
                    throw IllegalStateException("$errorCode: ${errorMessage.ifBlank { "erro desconhecido" }}")
                }
                return SttResponseParsers.formatAlibabaRestResponse(payload ?: JSONObject())
            }
        } finally {
            currentCalls.remove(call)
            if (isLiveFinal != null) {
                synchronized(liveRequestLock) {
                    if (liveCurrentCall == call) {
                        liveCurrentCall = null
                        liveCurrentCallIsFinal = false
                    }
                }
            }
        }
    }

    // Labels de exibição do idioma (SOMENTE cosmético): o usuário vê "auto",
    // mas o valor salvo/enviado continua sendo "multi". Nunca mude os valores.
    private fun languageLabel(value: String, provider: String? = null): String = when {
        value == "multi" -> "auto"
        provider == "gemini" -> when (value) {
            "pt-BR" -> "pt"
            "en-US" -> "en"
            "es-419" -> "es"
            else -> value
        }
        else -> value
    }
    private fun languageValue(label: String): String = if (label == "auto") "multi" else label

    private fun activeLocalWhisperIdForLanguage(): String? {
        if (!LocalAsrCatalog.runtimeEnabled(packageName)) return null
        val state = currentSttState()
        val id = when {
            transcriptionMode -> state.restId
            activeMicChannel == SttControlPolicy.MicChannel.WHITE_REST -> state.restId
            activeMicChannel == SttControlPolicy.MicChannel.RED_STREAM -> state.streamId
            LocalAsrCatalog.isWhisper(state.restId) -> state.restId
            else -> state.streamId
        }
        return id.takeIf { LocalAsrCatalog.isWhisper(it) }
    }

    private fun showLiveLanguageMenu() {
        val config = optionsRemoteConfig()
        if (config == null) {
            if (activeLocalWhisperIdForLanguage() != null) {
                PopupMenu(this, buttonLiveLanguage).apply {
                    WhisperLanguages.CODES.forEach { code -> menu.add(WhisperLanguages.label(code)) }
                    setOnMenuItemClickListener { item ->
                        val code = WhisperLanguages.CODES.firstOrNull {
                            WhisperLanguages.label(it) == item.title.toString()
                        }
                        if (code != null) {
                            selectedLiveLanguage = LiveLanguage.values().first { it.serverCode == code }
                            refreshLiveLanguageButton()
                        }
                        true
                    }
                    show()
                }
            }
            return
        }
        val apiProvider = when {
            config.isDeepgramApi -> "deepgram"
            config.isAssemblyaiApi -> "assemblyai"
            config.isElevenlabsApi -> "elevenlabs"
            config.isMetamuseApi -> "metamuse"
            config.isGeminiApi -> "gemini"
            config.isAlibabaApi -> "alibaba"
            config.isGrokApi -> "grok"
            // Servidor local no motor Nemotron: único caso do servidor com
            // seletor de idioma (o Granite não aceita `language`).
            config.name == TranscriptionModelStore.SERVER_NAME &&
                TranscriptionModelStore.nemotronActive() -> "nemotron"
            else -> null
        }
        if (apiProvider == null) {
            PopupMenu(this, buttonLiveLanguage).apply {
                LiveLanguage.values().forEach { language -> menu.add(language.label) }
                setOnMenuItemClickListener { item ->
                    selectedLiveLanguage = LiveLanguage.values().first { it.label == item.title.toString() }
                    refreshLiveLanguageButton()
                    true
                }
                show()
            }
            return
        }
        val options = when (apiProvider) {
            "gemini" -> listOf("multi", "pt", "en", "es", "custom")
            "deepgram" -> listOf("multi", "pt-BR", "en", "es", "custom")
            else -> listOf("multi", "pt", "es", "en", "custom")
        }
        PopupMenu(this, buttonLiveLanguage).apply {
            options.forEach { menu.add(languageLabel(it)) }
            setOnMenuItemClickListener { item ->
                val chosen = languageValue(item.title.toString())
                if (chosen == "custom") {
                    showCustomLanguageDialog(apiProvider)
                } else {
                    setProviderLanguageMode(apiProvider, chosen)
                    refreshLiveLanguageButton()
                }
                true
            }
            show()
        }
    }

    private fun setProviderLanguageMode(provider: String, mode: String) {
        when (provider) {
            "gemini" -> GrokApiSettings.setGeminiLanguageMode(mode)
            "deepgram" -> GrokApiSettings.setDeepgramLanguageMode(mode)
            "assemblyai" -> GrokApiSettings.setAssemblyaiLanguageMode(mode)
            "elevenlabs" -> GrokApiSettings.setElevenlabsLanguageMode(mode)
            "metamuse" -> GrokApiSettings.setMetamuseLanguageMode(mode)
            "alibaba" -> GrokApiSettings.setAlibabaLanguageMode(mode)
            "grok" -> GrokApiSettings.setGrokLanguageMode(mode)
            "nemotron" -> GrokApiSettings.setNemotronLanguageMode(mode)
        }
    }

    private fun providerLanguageLabel(provider: String): String {
        val (mode, custom) = when (provider) {
            "gemini" -> GrokApiSettings.geminiLanguageMode() to GrokApiSettings.geminiCustomLanguage()
            "deepgram" -> GrokApiSettings.deepgramLanguageMode() to GrokApiSettings.deepgramCustomLanguage()
            "assemblyai" -> GrokApiSettings.assemblyaiLanguageMode() to GrokApiSettings.assemblyaiCustomLanguage()
            "elevenlabs" -> GrokApiSettings.elevenlabsLanguageMode() to GrokApiSettings.elevenlabsCustomLanguage()
            "metamuse" -> GrokApiSettings.metamuseLanguageMode() to GrokApiSettings.metamuseCustomLanguage()
            "alibaba" -> GrokApiSettings.alibabaLanguageMode() to GrokApiSettings.alibabaCustomLanguage()
            "grok" -> GrokApiSettings.grokLanguageMode() to GrokApiSettings.grokCustomLanguage()
            "nemotron" -> GrokApiSettings.nemotronLanguageMode() to GrokApiSettings.nemotronCustomLanguage()
            else -> return selectedLiveLanguage.shortLabel
        }
        return if (mode == "custom" && custom.isNotBlank()) custom else languageLabel(mode, provider)
    }

    private fun showCustomLanguageDialog(provider: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val edit = EditText(this).apply {
            if (provider == "gemini") setText(GrokApiSettings.geminiCustomLanguage())
            if (provider == "nemotron") setText(GrokApiSettings.nemotronCustomLanguage())
            hint = when (provider) {
                "gemini" -> "Ex: pt-BR, en-US"
                "deepgram" -> "código do idioma (ex.: fr-CA)"
                "nemotron" -> "um código (ex.: pt, en, de)"
                else -> "Ex: en, es, pt"
            }
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        container.addView(
            edit,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val helpButton = Button(this).apply {
            text = "?"
            setOnClickListener { showLanguageCodesHelp(provider) }
        }
        container.addView(
            helpButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12 }
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("Código do idioma")
            .setMessage(
                if (provider == "deepgram") "Digite o código do idioma desejado."
                // Nemotron aceita UM idioma por requisição.
                else if (provider == "nemotron") "Digite um código de idioma aceito pelo Nemotron."
                else "Digite um ou mais códigos, separados por vírgula."
            )
            .setView(container)
            .setNegativeButton("Voltar", null)
            .setPositiveButton("OK", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = edit.text.toString()
                val codes = SttLanguageSettings.parseCodes(raw)
                val invalid = SttLanguageSettings.invalidCodes(provider, codes)
                if (codes.isEmpty()) {
                    edit.error = "Digite pelo menos um código de idioma."
                } else if (invalid.isNotEmpty()) {
                    val providerName = when (provider) {
                        "gemini" -> "Gemini 3.5 Transcribe"
                        "deepgram" -> "Deepgram"
                        "assemblyai" -> "Universal-3.5 Pro"
                        "metamuse", "muse" -> "Muse Voice"
                        "alibaba" -> "Alibaba Fun ASR/Qwen"
                        "grok" -> "Grok"
                        "nemotron" -> "Nemotron 3.5 Transcribe"
                        else -> "Scribe v2"
                    }
                    val listed = invalid.joinToString(", ")
                    val verb = if (invalid.size == 1) "não suporta o código $listed" else "não suporta os códigos $listed"
                    edit.error = "$providerName $verb."
                    // Mantém a entrada para o usuário corrigir; o diálogo não fecha.
                } else {
                    val normalized = codes.joinToString(",")
                    when (provider) {
                        "gemini" -> {
                            GrokApiSettings.setGeminiCustomLanguage(normalized)
                            GrokApiSettings.setGeminiLanguageMode("custom")
                        }
                        "deepgram" -> {
                            GrokApiSettings.setDeepgramCustomLanguage(normalized)
                            GrokApiSettings.setDeepgramLanguageMode("custom")
                        }
                        "assemblyai" -> {
                            GrokApiSettings.setAssemblyaiCustomLanguage(normalized)
                            GrokApiSettings.setAssemblyaiLanguageMode("custom")
                        }
                        "elevenlabs" -> {
                            GrokApiSettings.setElevenlabsCustomLanguage(normalized)
                            GrokApiSettings.setElevenlabsLanguageMode("custom")
                        }
                        "metamuse" -> {
                            GrokApiSettings.setMetamuseCustomLanguage(normalized)
                            GrokApiSettings.setMetamuseLanguageMode("custom")
                        }
                        "alibaba" -> {
                            GrokApiSettings.setAlibabaCustomLanguage(normalized)
                            GrokApiSettings.setAlibabaLanguageMode("custom")
                        }
                        "grok" -> {
                            GrokApiSettings.setGrokCustomLanguage(normalized)
                            GrokApiSettings.setGrokLanguageMode("custom")
                        }
                        "nemotron" -> {
                            GrokApiSettings.setNemotronCustomLanguage(normalized)
                            GrokApiSettings.setNemotronLanguageMode("custom")
                        }
                    }
                    refreshLiveLanguageButton()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showLanguageCodesHelp(provider: String) {
        val codes = when (provider) {
            "gemini" -> SttLanguageSettings.GEMINI_CODES.sorted().joinToString(", ")
            "deepgram" -> SttLanguageSettings.DEEPGRAM_CODES.sorted().joinToString(", ")
            "assemblyai" -> SttLanguageSettings.ASSEMBLYAI_CODES.sorted().joinToString(", ")
            "metamuse", "muse" -> SttLanguageSettings.MUSE_CODE_TO_LANGUAGE.keys.sorted().joinToString(", ")
            "alibaba" -> SttLanguageSettings.ALIBABA_CODES.sorted().joinToString(", ")
            "grok" -> SttLanguageSettings.GROK_CODES.sorted().joinToString(", ")
            "nemotron" -> SttLanguageSettings.NEMOTRON_CODES.sorted().joinToString(", ")
            // ElevenLabs: a tela "?" mostra APENAS os códigos de 2 letras.
            else -> SttLanguageSettings.ELEVENLABS_CODES_2.sorted().joinToString(", ")
        }
        val scroll = ScrollView(this).apply {
            addView(
                TextView(this@RemoteSttActivity).apply {
                    text = codes
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setPadding(40, 28, 40, 28)
                }
            )
        }
        AlertDialog.Builder(this)
            .setTitle(
                when (provider) {
                    "gemini" -> "Códigos aceitos pelo Gemini"
                    "deepgram" -> "Códigos aceitos pelo Deepgram"
                    "assemblyai" -> "Códigos aceitos pelo Universal-3.5 Pro"
                    "metamuse", "muse" -> "Códigos aceitos pelo Muse Voice"
                    "alibaba" -> "Códigos aceitos pelo Alibaba Fun ASR/Qwen"
                    "grok" -> "Códigos aceitos pelo Grok (xAI)"
                    "nemotron" -> "Códigos aceitos pelo Nemotron 3.5 Transcribe"
                    else -> "Códigos de idioma do Scribe v2"
                }
            )
            .setView(scroll)
            .setPositiveButton("OK", null)
            .show()
    }

    /** Quadro de progresso do lote: tabela real com colunas de largura fixa
     *  (nome estica | tamanho fixo | estado fixo na borda direita) e bordas
     *  verticais contínuas entre as colunas. */
    private var batchSnapshotKey: String = ""
    private var batchSessionFinished = false
    private val batchSizeCache = mutableMapOf<Uri, String>()

    private fun resolveMediaSize(item: MediaItem): String {
        batchSizeCache[item.uri]?.let { return it }
        val size = try {
            val file = item.uri.path?.let { File(it) }
            if (file != null && file.exists()) {
                file.length()
            } else {
                contentResolver.query(
                    item.uri, arrayOf(OpenableColumns.SIZE), null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else -1L
                } ?: -1L
            }
        } catch (e: Throwable) {
            -1L
        }
        val formatted = if (size >= 0L) TranscriptionReport.formatMediaSize(size) else "?"
        batchSizeCache[item.uri] = formatted
        return formatted
    }

    private fun refreshBatchProgressUi() {
        val key = selectedItems.joinToString("|") { it.name }
        if (key != batchSnapshotKey) {
            batchSnapshotKey = key
            batchSessionFinished = false
        }
        if (!transcriptionMode || selectedItems.size < 2 || batchSessionFinished) {
            batchProgressBox?.visibility = View.GONE
            if (transcriptionMode) liveTranscriptTextView.visibility = View.VISIBLE
            batchRowCells.clear()
            batchProgressRows?.removeAllViews()
            return
        }
        batchProgressBox?.visibility = View.VISIBLE
        liveTranscriptTextView.visibility = View.GONE
        if (batchRowCells.size != selectedItems.size) {
            batchRowCells.clear()
            batchProgressRows?.removeAllViews()
            // Larguras medidas: cada coluna tem 20% a mais que o conteúdo máximo.
            val measurePaint = Paint().apply {
                textSize = 12f * resources.displayMetrics.scaledDensity
                typeface = Typeface.MONOSPACE
            }
            val cellPadding = dp(4)
            val cellPaddingEnd = dp(6)
            val sizeCellWidth = (measurePaint.measureText("9999.9 mb") * 1.2f).toInt() + cellPadding + cellPaddingEnd
            val stateCellWidth = (measurePaint.measureText("Aplicando VAD") * 1.2f).toInt() + cellPadding + cellPaddingEnd
            selectedItems.forEach { item ->
                val nameView = TextView(this).apply {
                    text = item.name
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(cellPadding, dp(5), cellPadding, dp(5))
                }
                val sizeView = TextView(this).apply {
                    text = resolveMediaSize(item)
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.WHITE)
                    gravity = Gravity.END
                    maxLines = 1
                    setBackgroundResource(R.drawable.batch_cell_left_border)
                    setPadding(cellPadding, dp(5), cellPaddingEnd, dp(5))
                }
                val stateView = TextView(this).apply {
                    text = "Aguardando"
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setBackgroundResource(R.drawable.batch_cell_left_border)
                    setPadding(cellPadding, dp(5), cellPadding, dp(5))
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(nameView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(sizeView, LinearLayout.LayoutParams(sizeCellWidth, LinearLayout.LayoutParams.WRAP_CONTENT))
                    addView(stateView, LinearLayout.LayoutParams(stateCellWidth, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                batchProgressRows?.addView(row)
                batchRowCells += Triple(nameView, sizeView, stateView)
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun updateBatchProgressLine(number: Int, state: String) {
        if (!transcriptionMode) return
        val index = number - 1
        runOnUiThread {
            val cells = batchRowCells.getOrNull(index) ?: return@runOnUiThread
            cells.third.text = state
            if (state == "OK") {
                val green = Color.rgb(94, 240, 142)
                cells.first.setTextColor(green)
                cells.second.setTextColor(green)
                cells.third.setTextColor(green)
            }
            applyToolModeVisibility()
        }
    }

    private fun applyToolModeVisibility() {
        findViewById<TextView>(R.id.tool_mode_title).text =
            if (transcriptionMode) "Transcrição" else "Ocorrência"
        if (transcriptionMode) {
            // Ferramenta Transcrição: somente arquivos (sem microfones, sem
            // controles de live, sem Histórico/Oitiva, sem timestamps e sem os
            // conjuntos de botões das caixas de texto).
            buttonRecordingAction?.visibility = View.GONE
            buttonLiveMicTest?.visibility = View.GONE
            buttonLiveMicStop?.visibility = View.GONE
            buttonLiveIntervalMinus?.visibility = View.GONE
            inputLiveInterval?.visibility = View.GONE
            buttonLiveIntervalPlus?.visibility = View.GONE
            recordingTimer?.visibility = View.GONE
            buttonSaveRecording?.visibility = View.GONE
            historyOutputContainer?.visibility = View.GONE
            statementOutputContainer?.visibility = View.GONE
            buttonHistory?.visibility = View.GONE
            buttonStatement?.visibility = View.GONE
            buttonPersonSelector?.visibility = View.GONE
            liveTranscriptClipboardActions?.visibility = View.GONE
            livePostActions?.visibility = View.GONE
            historyClipboardActions?.visibility = View.GONE
            historyPostActions?.visibility = View.GONE
            statementClipboardActions?.visibility = View.GONE
            // Sem o quadro de log (fonte azul) na ferramenta Transcrição.
            terminalText?.visibility = View.GONE
            // O painel de gravação permanece para o seletor de idioma e a diarização.
            recordingPanel.visibility = View.VISIBLE
        } else {
            // Ferramenta Ocorrência: sem seleção de arquivos, preview, timeline,
            // conversão, VAD e opções de lote.
            findViewById<View>(R.id.button_select_media)?.visibility = View.GONE
            previewFrame?.visibility = View.GONE
            timelineFrame?.visibility = View.GONE
            prepareModeButtons?.visibility = View.GONE
            vadModeRow?.visibility = View.GONE
            batchOptionsRow?.visibility = View.GONE
            selectedListBox?.visibility = View.GONE
            buttonHistory?.visibility = View.VISIBLE
            buttonStatement?.visibility = View.VISIBLE
            buttonPersonSelector?.visibility = View.GONE
            historyOutputContainer?.visibility = View.VISIBLE
            statementOutputContainer?.visibility = View.VISIBLE
            buttonRecordingAction?.visibility = View.VISIBLE
            buttonLiveMicTest?.visibility = View.INVISIBLE
            buttonLiveMicStop?.visibility = View.VISIBLE
            // O botão verde Executar só existe na ferramenta Transcrição.
            buttonTranscribe?.visibility = View.GONE
        }
        refreshBatchProgressUi()
    }

    /** Keywords que entram na requisição: os termos do PERFIL ativo (REST e
     *  WebSocket). Perfil "Não" (ou nenhum perfil criado) = nada é enviado. */
    private fun activeSttKeywords(): List<String> = GrokApiSettings.activeSttKeywords()

    /** Rótulo do seletor: "Keywords: Não" ou "Keywords: <perfil>". */
    private fun refreshKeywordsButton() {
        if (::buttonLiveKeywords.isInitialized) {
            buttonLiveKeywords.text =
                SttKeywordProfiles.label(GrokApiSettings.selectedKeywordProfile())
        }
    }

    /** Menu de perfis do seletor das telas de transcrição. */
    private fun showKeywordsProfileMenu() {
        val profiles = GrokApiSettings.keywordProfiles()
        val popup = PopupMenu(this, buttonLiveKeywords)
        popup.menu.add(0, KEYWORDS_OFF_MENU_ID, 0, SttKeywordProfiles.OFF_LABEL)
        profiles.forEachIndexed { index, profile ->
            popup.menu.add(0, index + 1, index + 1, profile.name)
        }
        popup.setOnMenuItemClickListener { item ->
            // Resolve pelo itemId: o título pode ter prefixos/acentos e os
            // perfis podem repetir palavras — nunca case por título.
            val name = if (item.itemId == KEYWORDS_OFF_MENU_ID) {
                null
            } else {
                profiles.getOrNull(item.itemId - 1)?.name
            }
            if (name != GrokApiSettings.selectedKeywordProfile()) {
                GrokApiSettings.selectKeywordProfile(name)
                refreshKeywordsButton()
                // O perfil entra nos parâmetros da conexão ao vivo: uma sessão
                // ativa precisa ser reiniciada. No REST a lista é lida no
                // início de cada transcrição, sem interrupção.
                if (liveTranscribing) {
                    stopLiveMicTranscription()
                    Toast.makeText(
                        this,
                        "Perfil de keywords alterado: inicie novamente a transcrição ao vivo.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            true
        }
        popup.show()
    }

    private fun optionsRemoteConfig(): TranscriptionModelStore.Config? {
        val state = currentSttState()
        if (transcriptionMode) return state.batchIds.firstNotNullOfOrNull { TranscriptionModelStore.exactConfig(it) }
        return when (SttControlPolicy.optionsChannel(null, activeMicChannel)) {
            SttControlPolicy.MicChannel.WHITE_REST ->
                if (activeMicChannel == SttControlPolicy.MicChannel.WHITE_REST) whiteRemoteConfig
                else TranscriptionModelStore.exactConfig(state.restId)
            SttControlPolicy.MicChannel.RED_STREAM ->
                if (activeMicChannel == SttControlPolicy.MicChannel.RED_STREAM) liveRemoteConfig
                else TranscriptionModelStore.exactConfig(state.streamId)
        }
    }

    /** Provedor de API do modelo selecionado (null = servidor local/Granite). */
    private fun currentApiProvider(): String? {
        val config = optionsRemoteConfig() ?: return null
        return when {
            config.isDeepgramApi -> "deepgram"
            config.isAssemblyaiApi -> "assemblyai"
            config.isElevenlabsApi -> "elevenlabs"
            config.isMetamuseApi -> "metamuse"
            config.isGeminiApi -> "gemini"
            config.isAlibabaApi -> "alibaba"
            config.isGrokApi -> "grok"
            else -> null
        }
    }

    /** Tela de ajuda do "?" das keywords: o que faz e quanto cada modelo aproveita. */
    private fun showKeywordsHelp() {
        val provider = currentApiProvider()
        val message = if (provider == null) {
            SttKeywordsHelp.text(provider = null, isLive = !transcriptionMode)
        } else {
            SttKeywordsHelp.text(
                provider = provider,
                isLive = !transcriptionMode,
                keywords = GrokApiSettings.activeSttKeywords(),
            )
        }
        AlertDialog.Builder(this)
            .setTitle("Keywords")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showGeminiRateLimitHelp() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("Gemini — 10 por minuto / 100 por dia")
            .setMessage(GeminiSttRequestPolicy.HELP_TEXT)
            .setPositiveButton("Fechar", null).create()
        val refresh = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val key = GrokApiSettings.googleAiStudioApiKey()
                val stats = if (key.isBlank()) "Configure a chave Google AI Studio para acompanhar a cota."
                    else runCatching { GeminiSttQuotaStore.policy(key).statistics() }
                        .getOrDefault("Não foi possível ler o registro local de cota.")
                dialog.setMessage(GeminiSttRequestPolicy.HELP_TEXT + stats)
                handler.postDelayed(this, 1000)
            }
        }
        dialog.setOnDismissListener { handler.removeCallbacks(refresh) }
        dialog.show()
        refresh.run()
    }

    private fun refreshGrokApiControls() {
        val config = optionsRemoteConfig()
        if (config == null) {
            listOf(checkboxLiveDiarize, buttonLiveDiarizeHelp, buttonLiveDiarizeRealtimeHelp, buttonLiveLanguage,
                buttonLiveKeywords, buttonLiveKeywordsHelp, checkboxLiveTimestamps, buttonLiveIntervalMinus,
                inputLiveInterval, buttonLiveIntervalPlus, buttonGrokRateLimitHelp, buttonGeminiRateLimitHelp,
                checkboxGeminiTimestamps).forEach { it?.visibility = View.GONE }
            if (activeLocalWhisperIdForLanguage() != null) {
                buttonLiveLanguage.visibility = View.VISIBLE
                refreshLiveLanguageButton()
            }
            applyToolModeVisibility()
            return
        }
        buttonGrokRateLimitHelp?.visibility =
            if (GrokSttRequestPolicy.showWarning(transcriptionMode, config.isGrokApi)) View.VISIBLE else View.GONE
        buttonGeminiRateLimitHelp?.visibility =
            if (GeminiSttRequestPolicy.showWarning(transcriptionMode, config.isGeminiApi)) View.VISIBLE else View.GONE
        checkboxGeminiTimestamps?.visibility =
            if (transcriptionMode && config.isGeminiApi) View.VISIBLE else View.GONE
        val apiTranscription = config.isGrokApi || config.isDeepgramApi ||
            config.isAssemblyaiApi || config.isElevenlabsApi || config.isMetamuseApi ||
            config.isAlibabaApi || config.isGeminiApi
        // Servidor local: com Granite não há idioma, diarização nem tempos por
        // palavra (o motor não aceita esses parâmetros). Com Nemotron há
        // idioma nas DUAS abas e diarização/tempos SÓ na Ocorrência.
        val localServer = config.name == TranscriptionModelStore.SERVER_NAME
        val nemotron = localServer && TranscriptionModelStore.nemotronActive()
        // Regra de diarização por provedor: Deepgram, AssemblyAI, Grok e Muse
        // sempre; Scribe v2 só em REST (a Ocorrência usa WebSocket/Realtime);
        // Granite nunca; Nemotron só na Ocorrência.
        val apiProvider = currentApiProvider()
        val diarizeEnabled = (apiProvider != null &&
            SttDiarization.supportsDiarize(apiProvider, isLive = !transcriptionMode)) ||
            (nemotron && !transcriptionMode)
        // A checkbox nem aparece para o Granite e, no Nemotron, fica fora da
        // Transcrição (lá o único campo avançado é o idioma).
        val diarizeHidden = localServer && (!nemotron || transcriptionMode)
        // Para o granite, escondemos apenas os filhos (idioma/diarização); o
        // cronômetro vive na mesma linha e precisa continuar visível na
        // Ocorrência. Na Transcrição o row só existe para API (o timer não aparece).
        checkboxLiveDiarize.visibility = if (diarizeHidden) View.GONE else View.VISIBLE
        buttonLiveDiarizeHelp.visibility = if (diarizeHidden) View.GONE else View.VISIBLE
        // O "?" vermelho (aviso REST vs WebSocket) só existe para o ElevenLabs.
        buttonLiveDiarizeRealtimeHelp.visibility =
            if (!diarizeHidden && config.isElevenlabsApi) View.VISIBLE else View.GONE
        buttonLiveLanguage.visibility = if (localServer && !nemotron) View.GONE else View.VISIBLE
        // "Tempos por palavra": campo avançado do Nemotron, só na Ocorrência.
        // Ausente no layout da Transcrição (findViewById devolve null).
        checkboxLiveTimestamps?.visibility =
            if (nemotron && !transcriptionMode) View.VISIBLE else View.GONE
        refreshLiveLanguageButton()
        grokDiarizeRow.visibility =
            if (localServer && !nemotron && transcriptionMode) View.GONE else View.VISIBLE
        // Desabilitar a checkbox (Scribe Realtime) não destrói a
        // preferência: o valor é guardado e restaurado ao voltar a um
        // provedor que suporta.
        if (diarizeEnabled) {
            checkboxLiveDiarize.isEnabled = true
            checkboxLiveDiarize.isChecked = diarizeMemory
        } else if (!diarizeHidden) {
            diarizeMemory = checkboxLiveDiarize.isChecked
            checkboxLiveDiarize.isEnabled = false
            checkboxLiveDiarize.isChecked = false
        }
        // Keywords: o seletor de perfis existe só para os provedores de API
        // (o servidor local não tem parâmetro de reforço).
        val keywordsSupported = apiProvider != null && SttKeywords.supportsKeywords(apiProvider)
        buttonLiveKeywords.visibility = if (keywordsSupported) View.VISIBLE else View.GONE
        // O "?" do Keywords acompanha o seletor — e nunca aparece para um
        // modelo do SERVIDOR (qualquer motor, atual ou futuro): ali não há
        // parâmetro de reforço e o "?" ficaria órfão.
        buttonLiveKeywordsHelp.visibility =
            if (keywordsSupported && !localServer) View.VISIBLE else View.GONE
        refreshKeywordsButton()
        // O seletor t= e seus botões existem apenas para o Granite NAR.
        val narModel = config.name == TranscriptionModelStore.SERVER_NAME
        buttonLiveIntervalMinus?.visibility = if (narModel) View.VISIBLE else View.GONE
        inputLiveInterval?.visibility = if (narModel) View.VISIBLE else View.GONE
        buttonLiveIntervalPlus?.visibility = if (narModel) View.VISIBLE else View.GONE
        if (apiTranscription) {
            liveDraftIntervalMillis = grokWebSocketChunkMillis()
        } else if (liveDraftIntervalMillis == grokWebSocketChunkMillis()) {
            liveDraftIntervalMillis = DEFAULT_LIVE_DRAFT_INTERVAL_MILLIS
        }
        refreshLiveIntervalInput()
        applyToolModeVisibility()
    }

    private fun showDiarizationHelp() {
        val config = optionsRemoteConfig() ?: return
        AlertDialog.Builder(this)
            .setMessage(
                if (config.isGeminiApi && !transcriptionMode) "Gemini Transcribe Live não oferece diarização. Ela está disponível na transcrição de arquivos via REST."
                else if (config.isGeminiApi) "A diarização identifica interlocutores no REST. Para ativá-la no Gemini, desligue Keywords."
                else if (config.isAlibabaApi) "Diarização não disponível para Alibaba Fun ASR/Qwen."
                else "A diarização identifica interlocutores diferentes na transcrição. As falas de cada pessoa recebem rótulos como Interlocutor 1 e Interlocutor 2."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun refreshLiveLanguageButton() {
        if (::buttonLiveLanguage.isInitialized) {
            val config = optionsRemoteConfig()
            if (config == null) {
                if (activeLocalWhisperIdForLanguage() != null) {
                    buttonLiveLanguage.text = "Idioma: ${selectedLiveLanguage.label}"
                }
                return
            }
            val label = when {
                config.isDeepgramApi -> providerLanguageLabel("deepgram")
                config.isAssemblyaiApi -> providerLanguageLabel("assemblyai")
                config.isElevenlabsApi -> providerLanguageLabel("elevenlabs")
                config.isMetamuseApi -> providerLanguageLabel("metamuse")
                config.isGeminiApi -> providerLanguageLabel("gemini")
                config.isAlibabaApi -> providerLanguageLabel("alibaba")
                config.isGrokApi -> providerLanguageLabel("grok")
                // Nemotron: idioma próprio do servidor local (Granite não tem).
                config.name == TranscriptionModelStore.SERVER_NAME &&
                    TranscriptionModelStore.nemotronActive() -> providerLanguageLabel("nemotron")
                else -> selectedLiveLanguage.shortLabel
            }
            buttonLiveLanguage.text = "Idioma: $label"
        }
    }

    /** A caixa "Tempos por palavra" só vale quando está visível (Nemotron na
     *  Ocorrência): no layout da Transcrição ela não existe. */
    private fun isLiveTimestampsChecked(): Boolean {
        val box = checkboxLiveTimestamps ?: return false
        return box.visibility == View.VISIBLE && box.isChecked
    }

    private fun rebuildLiveTranscriptDisplayLocked() {
        synchronized(liveTerminalLines) {
            liveTerminalLines.clear()
            val committed = liveTranscriptText.toString().trim()
            if (committed.isNotBlank()) {
                liveTerminalLines.append(TRANSCRIPTION_START).append(committed).append(TRANSCRIPTION_END).append('\n')
            }
            val draft = liveDraftText.trim()
            if (draft.isNotBlank()) {
                liveTerminalLines.append(TRANSCRIPTION_START).append(draft).append(TRANSCRIPTION_END).append('\n')
            }
        }
    }

    private fun writeWavFile(file: File, pcmFile: File, sampleRate: Int) {
        val pcmSize = pcmFile.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        FileOutputStream(file).use { output ->
            val byteRate = sampleRate * 2
            output.write("RIFF".toByteArray(Charsets.US_ASCII))
            LittleEndianIo.writeIntLe(output, 36 + pcmSize)
            output.write("WAVE".toByteArray(Charsets.US_ASCII))
            output.write("fmt ".toByteArray(Charsets.US_ASCII))
            LittleEndianIo.writeIntLe(output, 16)
            LittleEndianIo.writeShortLe(output, 1)
            LittleEndianIo.writeShortLe(output, 1)
            LittleEndianIo.writeIntLe(output, sampleRate)
            LittleEndianIo.writeIntLe(output, byteRate)
            LittleEndianIo.writeShortLe(output, 2)
            LittleEndianIo.writeShortLe(output, 16)
            output.write("data".toByteArray(Charsets.US_ASCII))
            LittleEndianIo.writeIntLe(output, pcmSize)
            pcmFile.inputStream().use { input -> input.copyTo(output) }
        }
    }

    private fun finishLiveTranscriptOutput(
        executor: ExecutorService?,
        finalStatus: String = "",
        blankStatus: String = "Transcrição ao vivo encerrada.",
    ) {
        Thread {
            executor?.awaitTermination(12, TimeUnit.SECONDS)
            val text = synchronized(liveTranscriptText) {
                buildString {
                    val committed = liveTranscriptText.toString().trim()
                    val draft = liveDraftText.trim()
                    if (committed.isNotBlank()) append(committed)
                    if (draft.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(draft)
                    }
                }.trim()
            }
            runOnUiThread {
                if (text.isBlank()) {
                    status.text = blankStatus
                    return@runOnUiThread
                }
                try {
                    val sessionDir = createSessionDir()
                    val txtFile = File(sessionDir, "transcricao_ao_vivo.txt")
                    val htmlFile = File(sessionDir, "transcricao_ao_vivo.html")
                    val logFile = File(sessionDir, "log.txt")
                    val terminalFile = File(sessionDir, "terminal.txt")
                    txtFile.writeText(text + "\n", Charsets.UTF_8)
                    htmlFile.writeText(buildLiveHtml(text), Charsets.UTF_8)
                    logFile.writeText("", Charsets.UTF_8)
                    terminalFile.writeText(text + "\n", Charsets.UTF_8)
                    liveDiagnosticContext?.let { context ->
                        File(sessionDir, "correlation.txt")
                            .writeText(context.correlationText(), Charsets.UTF_8)
                    }
                    File(sessionDir, "Transcricoes").mkdirs()
                    lastSession = OutputSession(sessionDir, txtFile, htmlFile, logFile, terminalFile)
                    outputFileName?.visibility = View.GONE
                    outputActions?.visibility = View.GONE
                    buttonOutputFolder?.visibility = View.GONE
                    liveTranscriptTextView.setMinLines(5)
                    livePostActions?.visibility = View.VISIBLE
                    renderLiveProgress()
                    liveAiProgress.visibility = View.VISIBLE
                    // INT-3A §3.8 — aviso de parcial do T2 sobrevive à escrita do arquivo.
                    status.text = finalStatus
                    serverScroll.post { serverScroll.smoothScrollTo(0, livePostActions?.bottom ?: 0) }
                } catch (e: Throwable) {
                    Log.e(TAG, "Could not create live transcription output", e)
                    status.text = "Não consegui gerar o arquivo de transcrição."
                }
            }
        }.start()
    }

    private fun openMediaPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_MEDIA)
    }

    private fun openFolderPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_FOLDER)
    }

    private fun openOutputFolderPicker(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, requestCode)
    }

    private fun handlePickedMedia(data: Intent?) {
        val nextItems = mutableListOf<MediaItem>()
        val clipData = data?.clipData
        if (clipData != null) {
            for (index in 0 until clipData.itemCount) {
                val uri = clipData.getItemAt(index).uri
                takeReadPermission(uri, data.flags)
                addMediaItem(uri, nextItems)
            }
        } else {
            data?.data?.let { uri ->
                takeReadPermission(uri, data.flags)
                addMediaItem(uri, nextItems)
            }
        }
        applySelection(nextItems)
    }

    private fun handleIncomingShareIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return false
        val nextItems = mutableListOf<MediaItem>()
        sharedUrisFrom(intent).forEach { uri ->
            takeReadPermission(uri, intent.flags)
            addMediaItem(uri, nextItems)
        }
        applySelection(nextItems)
        status.text = if (nextItems.isNotEmpty()) {
            "Arquivo recebido pelo compartilhamento."
        } else {
            "Compartilhe um arquivo de áudio ou vídeo."
        }
        return true
    }

    /** Keeps the current work while this app process is alive, without creating a permanent draft. */
    private fun saveInMemoryDraft() {
        if (!::liveTranscriptTextView.isInitialized) return
        val draft = RemoteSttDraft(
            items = selectedItems.toList(),
            prepareMode = selectedPrepareMode,
            transcript = liveTranscriptTextView.text?.toString().orEmpty(),
            history = historyTextView?.text?.toString().orEmpty(),
            statement = statementTextView?.text?.toString().orEmpty(),
            terminal = terminalText?.text?.toString().orEmpty(),
            status = status.text?.toString().orEmpty(),
            lastTranscription = lastReceivedTranscription,
            refinementBackup = refinementBackup,
            personNames = assistantNames.toList(),
            selectedPerson = buttonPersonSelector?.text?.toString().orEmpty(),
            interval = inputLiveInterval?.text?.toString().orEmpty(),
            liveLanguage = selectedLiveLanguage,
            diarize = checkboxLiveDiarize.isChecked,
            fromTime = inputFrom?.text?.toString().orEmpty(),
            toTime = inputTo?.text?.toString().orEmpty(),
            outputFolderUri = preSelectedOutputDirUri,
        )
        synchronized(inMemoryDrafts) {
            inMemoryDrafts[draftKey()] = draft
        }
    }

    /** Chave do draft por modo: cada ferramenta (Transcrição/Ocorrência) tem a sua caixa. */
    private fun draftKey(): String = if (transcriptionMode) MODE_TRANSCRIPTION else MODE_OCCURRENCE

    private fun restoreInMemoryDraft() {
        val draft = synchronized(inMemoryDrafts) { inMemoryDrafts[draftKey()] } ?: return

        if (draft.items.isNotEmpty()) {
            applySelection(draft.items)
            selectedPrepareMode = draft.prepareMode ?: PrepareMode.READY
            updatePrepareModeButtons()
        }

        liveTranscriptTextView.setText(draft.transcript)
        historyTextView?.setText(draft.history)
        statementTextView?.setText(draft.statement)
        liveTranscriptTextView.setMinLines(if (draft.transcript.isBlank()) 5 else 0)
        historyTextView?.setMinLines(if (draft.history.isBlank()) 5 else 0)
        statementTextView?.setMinLines(if (draft.statement.isBlank()) 5 else 0)
        lastReceivedTranscription = draft.lastTranscription
        refinementBackup = draft.refinementBackup
        timestampPlainTranscript = draft.lastTranscription.ifBlank { draft.transcript }
        timestampedTranscript = ""
        assistantNames = draft.personNames
        buttonPersonSelector?.text = draft.selectedPerson.ifBlank { "Partes" }
        terminalText?.text = draft.terminal
        terminalText?.visibility = if (draft.terminal.isBlank()) View.GONE else View.VISIBLE
        // Informativo de modelos removido definitivamente (pedido do usuário).
        status.text = draft.status.ifBlank { "" }
        selectedLiveLanguage = draft.liveLanguage
        checkboxLiveDiarize.isChecked = draft.diarize
        refreshLiveLanguageButton()
        inputLiveInterval?.setText(draft.interval)
        preSelectedOutputDirUri = draft.outputFolderUri
        inputFrom?.setText(draft.fromTime)
        inputTo?.setText(draft.toTime)
        updateTranscribeEnabled()
        updateTextEditorsLock()
    }

    @Suppress("DEPRECATION")
    private fun sharedUrisFrom(intent: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        intent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let { uris += it }
            }
        }
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
        } else {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
        }
        intent.data?.let { uris += it }
        return uris.distinct()
    }

    private fun handlePickedFolder(treeUri: Uri, flags: Int) {
        takeTreePermission(treeUri)
        val folder = DocumentFile.fromTreeUri(this, treeUri)
        val nextItems = mutableListOf<MediaItem>()
        folder?.listFiles()?.forEach { file ->
            if (file.isFile) {
                val name = file.name ?: "midia_${nextItems.size + 1}"
                val mime = file.type ?: MediaTypeRules.guessMime(name)
                if (MediaTypeRules.isSupportedMedia(mime, name)) {
                    nextItems += MediaItem(file.uri, name, mime, readDuration(file.uri))
                }
            }
        }
        applySelection(nextItems)
        if (nextItems.isEmpty()) status.text = "Não encontrei áudio ou vídeo nessa pasta."
    }

    private fun addMediaItem(uri: Uri, target: MutableList<MediaItem>) {
        val name = MediaUriSupport.queryDisplayName(contentResolver, uri) ?: "midia_${target.size + 1}"
        val mime = contentResolver.getType(uri) ?: MediaTypeRules.guessMime(name)
        if (MediaTypeRules.isSupportedMedia(mime, name)) {
            target += MediaItem(uri, name, mime, readDuration(uri))
        }
    }

    private fun applySelection(items: List<MediaItem>) {
        releasePreviewPlayers()
        selectedItems.clear()
        selectedItems.addAll(items)
        if (!recordingActive) whiteMicSelection = false
        selectedPrepareMode = if (items.isNotEmpty()) PrepareMode.READY else null
        updatePrepareModeButtons()
        clearOutputResult()
        status.text = ""
        terminalText?.text = "$ granite-speech --${items.size} arquivo(s) selecionado(s)"
        buttonSelectOutputFolder?.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
        arrowInputOutput?.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
        buttonSelectOutputFolder?.setBackgroundResource(
            if (preSelectedOutputDirUri != null) R.drawable.ffmpeg_outline_green_button_bg else R.drawable.ffmpeg_outline_button_bg
        )

        if (items.isEmpty()) {
            selectedFile?.visibility = View.GONE
            selectedListBox?.visibility = View.GONE
            showSinglePreview(null)
        } else if (items.size == 1) {
            selectedFile?.text = "1 arquivo selecionado"
            selectedFile?.visibility = View.VISIBLE
            selectedListBox?.visibility = View.GONE
            showSinglePreview(items.first())
        } else {
            selectedFile?.text = "${items.size} arquivos selecionados"
            selectedFile?.visibility = View.VISIBLE
            selectedList?.text = ""
            selectedListBox?.visibility = View.GONE
            showSinglePreview(null)
        }
        updateTranscribeEnabled()
    }

    private fun showPrepareModeHelp() {
        AlertDialog.Builder(this)
            .setTitle("Formato de envio")
            .setMessage(
                "Enviar compactado é ideal para conexões limitadas, pois consome menos dados.\n\n" +
                    "Enviar pronto exige mais da conexão, mas ajuda na velocidade de processamento do servidor.\n\n" +
                    "Enviar como está não consome nenhum processamento do telefone e é ideal para telefones antigos."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun selectPrepareMode(mode: PrepareMode) {
        selectedPrepareMode = mode
        updatePrepareModeButtons()
        updateTranscribeEnabled()
    }

    private fun updatePrepareModeButtons() {
        prepareModeButtons?.visibility = if (selectedItems.isNotEmpty()) View.VISIBLE else View.GONE
        vadModeRow?.visibility = if (selectedItems.isNotEmpty()) View.VISIBLE else View.GONE
        updateBatchOptionVisibility()
        videoPrepareWarning?.visibility = View.GONE

        val selected = selectedPrepareMode
        buttonCompactFiles?.setBackgroundResource(
            if (selected == PrepareMode.COMPACT) R.drawable.ffmpeg_outline_green_button_bg else R.drawable.ffmpeg_outline_button_bg
        )
        buttonReadyFiles?.setBackgroundResource(
            if (selected == PrepareMode.READY) R.drawable.ffmpeg_outline_green_button_bg else R.drawable.ffmpeg_outline_button_bg
        )
        buttonOriginalFiles?.setBackgroundResource(
            if (selected == PrepareMode.ORIGINAL) R.drawable.ffmpeg_outline_green_button_bg else R.drawable.ffmpeg_outline_button_bg
        )
        buttonOriginalFiles?.isEnabled = checkboxOnlyConvert?.isChecked != true
        buttonOriginalFiles?.alpha = if (buttonOriginalFiles?.isEnabled == true) 1f else 0.38f
    }

    private fun updateBatchOptionVisibility() {
        if (batchOptionsRow == null) return
        val hasFiles = selectedItems.isNotEmpty()
        val zipAllowed = selectedItems.size > 1 && transcriptionMode &&
            currentSttState().batchIds.singleOrNull()?.let { TranscriptionModelStore.exactConfig(it) }?.let(::supportsBatchZip) == true
        batchOptionsRow?.visibility = if (hasFiles) View.VISIBLE else View.GONE
        checkboxSendZip?.visibility = if (zipAllowed) View.VISIBLE else View.GONE
        if (!zipAllowed && checkboxSendZip?.isChecked == true) checkboxSendZip?.isChecked = false
        buttonZipLevel?.visibility = if (zipAllowed && checkboxSendZip?.isChecked == true) View.VISIBLE else View.GONE
        checkboxOnlyVad?.isEnabled = selectedVadMode != LocalVad.Mode.NONE
        checkboxOnlyVad?.alpha = if (checkboxOnlyVad?.isEnabled == true) 1f else 0.38f
        if (checkboxOnlyVad?.isEnabled != true && checkboxOnlyVad?.isChecked == true) checkboxOnlyVad?.isChecked = false
    }

    private fun showZipLevelMenu() {
        val anchor = buttonZipLevel ?: return
        PopupMenu(this, anchor).apply {
            (0..9).forEach { level ->
                menu.add(level.toString()).setOnMenuItemClickListener {
                    selectedZipLevel = level
                    buttonZipLevel?.text = "Nível ZIP: $level"
                    true
                }
            }
            show()
        }
    }

    private fun showVadModeMenu() {
        val anchor = buttonVadMode ?: return
        PopupMenu(this, anchor).apply {
            LocalVad.addModes(this, separateLevel = true) { mode, _ ->
                selectedVadMode = mode
                getSharedPreferences(VAD_PREFERENCES, MODE_PRIVATE)
                    .edit()
                    .putString(VAD_MODE_KEY, mode.preferenceKey)
                    .apply()
                updateVadModeButton()
                updateBatchOptionVisibility()
                updateTranscribeEnabled()
            }
            show()
        }
    }

    private fun updateVadModeButton() {
        buttonVadMode?.text = selectedVadMode.label
        buttonVadLevel?.text = "Nível: $selectedVadLevel"
        buttonVadLevel?.isEnabled = selectedVadMode != LocalVad.Mode.NONE
        buttonVadLevel?.alpha = if (buttonVadLevel?.isEnabled == true) 1f else 0.38f
    }

    private fun showVadLevelMenu() {
        val anchor = buttonVadLevel ?: return
        PopupMenu(this, anchor).apply {
            LocalVad.levels.forEach { level ->
                menu.add(level.toString()).setOnMenuItemClickListener {
                    selectedVadLevel = level
                    getSharedPreferences(VAD_PREFERENCES, MODE_PRIVATE)
                        .edit()
                        .putInt(VAD_LEVEL_KEY, level)
                        .apply()
                    updateVadModeButton()
                    true
                }
            }
            show()
        }
    }

    private fun updateAdvancedInfo() {
        if (!::advancedModel.isInitialized) return
        advancedModel.text = "Modelo: ${optionsRemoteConfig()?.modelName ?: "local ou indisponível"}"
    }

    private fun showSinglePreview(item: MediaItem?) {
        val visible = item != null
        playbackControls?.visibility = if (visible) View.VISIBLE else View.GONE
        timelineFrame?.visibility = if (visible) View.VISIBLE else View.GONE
        currentTime?.visibility = if (visible) View.VISIBLE else View.GONE
        timeFields?.visibility = if (visible) View.VISIBLE else View.GONE
        audioWaveform?.visibility = View.GONE
        previewFrame?.visibility = View.GONE
        videoPreview?.visibility = View.GONE
        if (item == null) return

        durationMs = item.durationMs.coerceAtLeast(1L)
        timeline?.isEnabled = true
        timeline?.setRange(durationMs, 0L, durationMs)
        timeline?.setCurrent(0L)
        updateTimeFields(0L, durationMs)
        currentTime?.text = formatTime(0L)
        playbackSpeed = 1f
        updateSpeedButton()

        if (MediaTypeRules.isVideo(item.mime, item.name)) {
            previewFrame?.visibility = View.VISIBLE
            videoPreview?.visibility = View.VISIBLE
            if (videoPreview?.isAvailable == true) {
                videoPreview?.surfaceTexture?.let { st -> previewSurface = Surface(st) }
                prepareVideoPreview(item.uri)
            }
        } else {
            audioWaveform?.visibility = View.VISIBLE
            audioWaveform?.configure(item.name, durationMs)
            audioWaveform?.setRange(0L, durationMs)
            prepareAudioPreview(item.uri)
        }
    }

    private fun prepareVideoPreview(uri: Uri) {
        val surface = previewSurface ?: return
        releasePreviewPlayer()
        previewPlayer = MediaPlayer().apply {
            setDataSource(this@RemoteSttActivity, uri)
            setSurface(surface)
            setOnPreparedListener { player ->
                this@RemoteSttActivity.durationMs = player.duration.toLong().coerceAtLeast(durationMs)
                this@RemoteSttActivity.videoWidth = player.videoWidth
                this@RemoteSttActivity.videoHeight = player.videoHeight
                timeline?.setRange(durationMs, timeline?.getStartMs() ?: 0L, timeline?.getEndMs()?.coerceAtMost(durationMs) ?: durationMs)
                applyPreviewTransform()
                seekPreview(0L)
            }
            setOnCompletionListener {
                setPlaybackButtonPlaying(false)
                timeline?.setCurrent(timeline?.getEndMs() ?: 0L)
            }
            prepareAsync()
        }
    }

    private fun prepareAudioPreview(uri: Uri) {
        releaseAudioPlayer()
        audioPlayer = MediaPlayer().apply {
            setDataSource(this@RemoteSttActivity, uri)
            setOnPreparedListener { player ->
                durationMs = player.duration.toLong().coerceAtLeast(durationMs)
                timeline?.setRange(durationMs, timeline?.getStartMs() ?: 0L, timeline?.getEndMs()?.coerceAtMost(durationMs) ?: durationMs)
                audioWaveform?.configure(selectedItems.firstOrNull()?.name ?: "áudio", durationMs)
                audioWaveform?.setRange(timeline?.getStartMs() ?: 0L, timeline?.getEndMs() ?: durationMs)
            }
            setOnCompletionListener {
                setPlaybackButtonPlaying(false)
                timeline?.setCurrent(timeline?.getEndMs() ?: 0L)
            }
            prepareAsync()
        }
    }

    // ------------------------------------------------------------- lote A×M (§8)

    /** Marcadores rapidos de instalacao (sem hash de GB na UI). */
    private fun quickInstalledModelIds(): Set<String> {
        val runtime = LocalAsrHost.runtime(this)
        fun marker(blockId: String, vararg files: String): Boolean {
            val dir = runtime.installedBlockDir(blockId)
            return File(dir, ".asr-valid").isFile && files.all { File(dir, it).isFile }
        }
        val runtimeAbis = listOf("arm64-v8a", "x86_64").filter { abi ->
            marker("sherpa-runtime-$abi", "libsherpa-onnx-jni.so")
        }
        val installedBlocks = mutableSetOf<String>()
        if (marker("qualcomm-common", "decoder.onnx", "decoder.data", "joint.onnx", "joint.data", "especiais.txt", "vocab.txt")) installedBlocks += "qualcomm-common"
        if (marker("qualcomm-cpu", "encoder.onnx") &&
            marker("qualcomm-cpu", "encoder.data")) {
            installedBlocks += "qualcomm-cpu"
        }
        if (marker("qualcomm-npu", "encoder_ctx.onnx") &&
            marker("qualcomm-npu", "encoder_ctx_qnn.bin")) {
            installedBlocks += "qualcomm-npu"
        }
        if (marker("tagarela", "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) installedBlocks += "tagarela"
        if (marker(
                "parakeet-ptbr-30s", "nemo128.onnx", "encoder-model.int8.onnx",
                "decoder_joint-model.int8.onnx", "vocab.txt", "config.json"
            )
        ) {
            installedBlocks += "parakeet-ptbr-30s"
        }
        if (marker("nemotron-common", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) installedBlocks += "nemotron-common"
        if (marker("nemotron-320ms", "encoder.int8.onnx")) installedBlocks += "nemotron-320ms"
        if (marker("nemotron-560ms", "encoder.int8.onnx")) installedBlocks += "nemotron-560ms"
        if (marker("nemotron-1120ms", "encoder.int8.onnx")) installedBlocks += "nemotron-1120ms"
        installedBlocks += runtimeAbis.map { abi -> "sherpa-runtime-$abi" }
        val enabled = LocalAsrCatalog.runtimeEnabled(packageName)
        val readyWhisper = if (enabled) {
            WhisperLocalModel.entries.filter { model ->
                val facts = runCatching { WhisperLocalRouteFacts.collectTela(this, model) }.getOrNull()
                facts != null && WhisperLocalRoutes.decideAll(model, facts)
                    .any { it.status == WhisperRouteStatus.PRONTA }
            }.toSet()
        } else emptySet()
        val currentAbi = LocalAsrEngines.abi()
        return SttRoutePolicy.quickInstalledModelIds(
            abi = currentAbi,
            sherpaRuntimeReady = "sherpa-runtime-$currentAbi" in installedBlocks,
            installedBlocks = installedBlocks,
            whisperReadyModels = readyWhisper,
            includeWhisper = enabled,
        )
    }

    /** Modelos elegiveis no lote, na ordem do catalogo (locais prontos, depois remotos). */
    private fun availableBatchModels(): List<SttBatchPlan.BatchModel> {
        val installed = quickInstalledModelIds()
        val locals = SttRoutePolicy.eligibleOffline(
            installed, includeWhisper = LocalAsrCatalog.runtimeEnabled(packageName),
        ).map { descriptor ->
            SttBatchPlan.BatchModel(
                routeId = descriptor.id,
                modelId = descriptor.id,
                title = descriptor.title,
                isLocal = true,
                backend = descriptor.backend
            )
        }
        val remotes = TranscriptionModelStore.remoteDescriptors().map { descriptor ->
            SttBatchPlan.BatchModel(
                routeId = descriptor.id,
                modelId = descriptor.id,
                title = descriptor.title,
                isLocal = false
            )
        }
        return locals + remotes
    }

    private fun executableBatchIds(): List<String> {
        val available = availableBatchModels().map { it.routeId }.toSet()
        return SttRoutePolicy.batchExecutableIds(currentSttState().batchIds, available)
    }

    private fun refreshBatchModelsButton() {
        val button = batchModelsButton ?: run {
            batchModelsButton = findViewById<Button>(R.id.button_batch_models)
            batchModelsButton
        } ?: return
        button.text = "Modelos: ${executableBatchIds().size} ▾"
    }

    private fun showBatchModelsDialog() {
        val available = availableBatchModels()
        val availableIds = available.map { it.routeId }.toSet()
        val persistedIds = currentSttState().batchIds.distinct()
        val unavailablePersistedIds = persistedIds.filter { it !in availableIds }
        val checked = SttRoutePolicy.batchExecutableIds(persistedIds, availableIds).toMutableSet()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            setBackgroundColor(0xff09151e.toInt())
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(list) }
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))
        if (available.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nenhum modelo disponível. Instale um modelo local ou configure uma chave de API."
                setTextColor(Color.WHITE)
            })
        }
        for (model in available) {
            val check = android.widget.CheckBox(this).apply {
                styleModelButton()
                text = model.title
                isChecked = model.routeId in checked
                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) checked += model.routeId else checked -= model.routeId
                    val ordered = available
                        .filter { it.routeId in checked }
                        .map { it.routeId }
                    LocalAsrSettings.setBatchIds((ordered + unavailablePersistedIds).distinct())
                    refreshBatchModelsButton()
                }
            }
            list.addView(check, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }
        val serialCheck = android.widget.CheckBox(this).apply {
            styleModelButton()
            text = "Um por vez"
            isChecked = LocalAsrSettings.batchSerial()
            setOnCheckedChangeListener { _, isChecked ->
                LocalAsrSettings.setBatchSerial(isChecked)
            }
        }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        container.addView(footer)
        footer.addView(serialCheck, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val dialog = AlertDialog.Builder(this).setView(container).create()
        footer.addView(Button(this).apply {
            styleModelButton()
            text = "Concluído"
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        dialog.setOnDismissListener {
            refreshBatchModelsButton()
            refreshGrokApiControls()
            updateBatchOptionVisibility()
            updateTranscribeEnabled()
        }
        dialog.show()
    }

    private fun sanitizeFailureDetail(message: String?): String =
        message.orEmpty().replace(Regex("[\\r\\n]+"), " ").take(240)
            .ifBlank { "falha" }

    /**
     * Despacha o lote A×M. Retorna false apenas para cair no fluxo legado ZIP
     * (um unico modelo remoto, o mesmo do branco, com a opcao ZIP marcada).
     */
    private fun startBatchTranscription(items: List<MediaItem>): Boolean {
        beginOtherTaskProgress()
        val requested = executableBatchIds()
        if (requested.isEmpty()) {
            status.text = "Selecione ao menos um modelo em Modelos antes de transcrever. " +
                "Apenas converter e Apenas VAD não exigem modelo."
            return true
        }
        val available = availableBatchModels()
        val models = available.filter { it.routeId in requested }
        if (models.isEmpty()) {
            status.text = "Nenhum dos modelos marcados está disponível. Revise em Modelos."
            return true
        }
        val sendZip = checkboxSendZip?.isChecked == true && items.size > 1
        val remoteConfigs = models.filterNot { it.isLocal }.associate { model ->
            model.routeId to TranscriptionModelStore.exactConfig(model.routeId)
        }
        val zipConfig = if (SttBatchRunner.zipAllowed(models)) remoteConfigs[models.single().routeId] else null
        if (sendZip && zipConfig?.let(::supportsBatchZip) == true) {
            startServerTranscription(zipConfig)
            return true
        }
        val serial = LocalAsrSettings.batchSerial()
        val remoteOptions = remoteConfigs.mapValues { (_, config) -> config?.let { captureOptions(it) } }
        val localOptions = snapshotLocalOptions(models.filter { it.isLocal }.map { it.modelId })
        val mixed = models.any { it.isLocal } && models.any { !it.isLocal }
        if (mixed) {
            val remoteNames = models.filter { !it.isLocal }.joinToString(", ") { it.title }
            AlertDialog.Builder(this)
                .setTitle("Modelos selecionados")
                .setMessage("Os arquivos também serão enviados a: $remoteNames\n\nContinuar?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Continuar") { _, _ ->
                    runBatchTranscription(items, models, remoteConfigs, remoteOptions, serial, localOptions)
                }
                .show()
            return true
        }
        runBatchTranscription(items, models, remoteConfigs, remoteOptions, serial, localOptions)
        return true
    }

    /**
     * Falha da NPU no lote: só com confirmação, rota salva intacta; refaz só
     * as células do Whisper que falharam por NPU (`SttBatchRetry.npuCells`),
     * sem reenviar nada à rede e preservando os outros resultados.
     */
    private fun offerBatchWhisperCpuRetry(
        models: List<SttBatchPlan.BatchModel>,
        localOptions: LocalOptions,
        results: SttBatchPlan.BatchResults,
        serial: Boolean,
        items: List<MediaItem>,
    ) {
        val whisperModels = models.filter {
            it.isLocal && LocalAsrCatalog.isWhisper(it.modelId)
        }
        val npuCells = SttBatchPlan.SttBatchRetry.npuCells(results, whisperModels)
        val targetModelId = npuCells.keys.firstOrNull() ?: return
        val target = whisperModels.firstOrNull { it.modelId == targetModelId } ?: return
        val whisper = LocalAsrCatalog.whisperModelFor(target.modelId) ?: return
        val failure = npuCells[target.modelId].orEmpty().sorted().firstNotNullOfOrNull { index ->
            when (val cell = results.cell(index, target.modelId)) {
                is SttBatchPlan.CellResult.Failure -> cell.detail.ifBlank { null }
                is SttBatchPlan.CellResult.Success ->
                    cell.note.ifBlank { null } ?: "resultado parcial na rota NPU"
                else -> null
            }
        } ?: "falha na rota NPU"
        val facts = runCatching { WhisperLocalRouteFacts.collectTela(applicationContext, whisper) }.getOrNull()
        val retry = if (facts == null) {
            WhisperSelectorPolicy.CpuRetry.None
        } else {
            WhisperSelectorPolicy.cpuRetry(whisper, facts)
        }
        fun retryWith(route: PreviewBlockRoute) {
            val retryOptions = localOptions.copy(
                whisperRoutes = localOptions.whisperRoutes + (whisper.key to route),
                whisperErrors = localOptions.whisperErrors - whisper.key,
            )
            val cells = SttBatchPlan.SttBatchRetry.npuCells(results, whisperModels)
                .filterKeys { it == target.modelId }
            if (cells.isEmpty()) return
            runBatchTranscription(
                items, whisperModels.filter { it.modelId == target.modelId },
                emptyMap(), emptyMap(), serial, retryOptions,
                retry = BatchRetry(results, cells),
            )
        }
        when (retry) {
            WhisperSelectorPolicy.CpuRetry.None -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$failure\n\nNenhuma rota de CPU pronta para refazer.")
                    .setPositiveButton("Modelos locais") { _, _ ->
                        showWhisperOpenError(failure, target.modelId)
                    }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
            is WhisperSelectorPolicy.CpuRetry.Confirm -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$failure\n\nRefazer as falhas na ${retry.option.label}?\n" +
                        "A rota salva não será alterada.")
                    .setPositiveButton("Refazer na CPU") { _, _ -> retryWith(retry.option.route) }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
            is WhisperSelectorPolicy.CpuRetry.Choose -> {
                AlertDialog.Builder(this)
                    .setTitle("Falha na rota NPU")
                    .setMessage("$failure\n\nRefazer as falhas na CPU? Escolha a rota:")
                    .setPositiveButton("Escolher rota") { _, _ ->
                        val labels = retry.options.map { it.label }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle("Rota de CPU para refazer")
                            .setItems(labels) { _, which -> retryWith(retry.options[which].route) }
                            .setNegativeButton("Continuar", null)
                            .show()
                    }
                    .setNegativeButton("Continuar", null)
                    .show()
            }
        }
    }

    private fun runBatchTranscription(
        items: List<MediaItem>,
        models: List<SttBatchPlan.BatchModel>,
        remoteConfigs: Map<String, TranscriptionModelStore.Config?>,
        remoteOptions: Map<String, RequestOptions?>,
        serial: Boolean,
        localOptions: LocalOptions,
        retry: BatchRetry? = null,
    ) {
        val generation = ++batchGeneration
        val plan = SttRunPlan.capture(
            generation = generation.toLong(),
            whiteId = currentSttState().restId,
            redId = currentSttState().streamId,
            batchIds = (retry?.results?.models ?: models).map { it.routeId },
            language = "pt-BR",
            diarization = checkboxLiveDiarize.isChecked && checkboxLiveDiarize.isEnabled,
            keywords = activeSttKeywords().joinToString(", ")
        )
        wasDiarizationRequested = plan.diarization
        val prepareMode = (if (whiteMicSelection) PrepareMode.ORIGINAL else selectedPrepareMode)
            ?: PrepareMode.ORIGINAL
        val snapshotTimelineStartMs = if (items.size == 1) timeline?.getStartMs() ?: 0L else 0L
        val snapshotTimelineEndMs = if (items.size == 1) {
            timeline?.getEndMs() ?: items.firstOrNull()?.durationMs?.coerceAtLeast(1L) ?: 0L
        } else {
            0L
        }
        val snapshotVadMode = selectedVadMode
        val snapshotVadLevel = selectedVadLevel
        clearOutputResult()
        setProcessing(true)
        grokBatchMetrics = GrokSttRequestPolicy.Metrics()
        val startedAt = SystemClock.elapsedRealtime()
        val terminalLines = newTerminalSession(
            if (retry != null) {
                "$ stt-lote --refazer-cpu ${models.joinToString(",") { it.routeId }}"
            } else {
                "$ stt-lote --modelos ${models.joinToString(",") { it.routeId }}"
            }
        )
        val logLines = StringBuilder()
        val vadStats = VadRunStats()
        val runTimings = MutableTranscriptionRunTimings()
        val serverStartedAt = AtomicLong(0L)
        val serverFinishedAt = AtomicLong(0L)
        val doneCells = java.util.concurrent.atomic.AtomicInteger(0)
        val totalCells = retry?.cells?.values?.sumOf { it.size } ?: (items.size * models.size)
        val reportModels = retry?.results?.models ?: models

        // INT-6A §3 — FGS + wake lock do lote (arquivos na Transcrição).
        // Admissão aqui, ainda na ação do usuário; terminal no finally do worker.
        val jobToken = WorkerReservation.Tokens.alocar(SystemClock.elapsedRealtime())
        val jobAdmissao = WhisperJobService.startJobOutcome(
            applicationContext,
            jobToken,
            WhisperJobLifecycle.KIND_FILE,
            "Preparando transcrição…",
        )
        if (jobAdmissao == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) {
            setProcessing(false)
            status.text = "Já há outro trabalho de transcrição em andamento. Espere terminar ou cancele."
            return
        }
        val cancelForwarder: (Long) -> Boolean = { gen ->
            WhisperJobWiring.batchCancel(gen, jobToken) { cancelRequested = true }
        }
        WhisperJobService.registerCancelForwarder(cancelForwarder)
        Log.i("RemoteSttJob", "file_job_admitido gen=$jobToken")

        Thread {
            var sessionDir: File? = null
            var jobTerminal = "ERROR"
            val preparedCache = SttBatchRunner.Preparation<Int, PreparedUpload>()
            val localWavCache = SttBatchRunner.Preparation<Int, File>()
            try {
                WhisperJobService.markWorkerStarted(applicationContext, jobToken)
                WhisperJobService.updateStatus(applicationContext, jobToken, "Transcrevendo lote…")
                sessionDir = createSessionDir()
                val transcriptionDir = File(sessionDir, "Transcricoes").apply { mkdirs() }
                val tempDir = File(cacheDir, "asr_batch_temp_${System.currentTimeMillis()}")
                    .apply { mkdirs() }
                appendTerminal(terminalLines, "output: ${sessionDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Pasta de saída: ${sessionDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Arquivos: ${items.size}")
                TranscriptionReport.appendLog(logLines, "Modelos: ${reportModels.joinToString(", ") { it.title }}")

                // Durações dos preparados para o bloco final de estatísticas
                // (item 13): só entram os arquivos que de fato foram preparados.
                val preparedInputs = java.util.concurrent.ConcurrentHashMap<Int, PreparedUpload>()

                fun preparedFor(index: Int): PreparedUpload {
                    val prepared = preparedCache.get(index, { cancelRequested }) {
                        prepareUploadTask(
                            items, prepareMode, tempDir, terminalLines, index, items[index],
                            vadStats, runTimings,
                            applyVad = snapshotVadMode != LocalVad.Mode.NONE,
                            useTimeline = true,
                            timelineStartMs = snapshotTimelineStartMs,
                            timelineEndMs = snapshotTimelineEndMs,
                            vadMode = snapshotVadMode,
                            vadLevel = snapshotVadLevel
                        ).call()
                    }
                    preparedInputs[index] = prepared
                    return prepared
                }

                fun localWavFor(index: Int): File = localWavCache.get(index, { cancelRequested }) {
                    val prepared = preparedFor(index)
                    val source = prepared.uploadFile.file
                    val isWav16Mono = LocalAsrPcm.readyForInference(source)
                    val wav = if (isWav16Mono) {
                        source
                    } else {
                        val out = File(
                            tempDir,
                            "local_${prepared.index}_${TranscriptionReport.safeBaseName(items[index].name)}.wav"
                        )
                        convertToReadyWav(
                            source, out, items[index].name,
                            0L, maxOf(1L, prepared.durationMs), terminalLines
                        )
                        out
                    }
                    check(LocalAsrPcm.readyForInference(wav)) { "Esperado WAV PCM16 mono 16 kHz" }
                    wav
                }

                val factory = SttBatchRunner.ColumnFactory { model ->
                    if (model.isLocal) {
                        val engine = openOffline(
                            applicationContext, model.modelId,
                            localOptions.copy(backend = model.backend),
                        ) { cancelRequested }
                        object : SttBatchRunner.ColumnSession {
                            override fun transcribe(
                                inputIndex: Int, cancel: () -> Boolean
                            ): SttBatchPlan.CellResult {
                                val wav = try {
                                    localWavFor(inputIndex)
                                } catch (error: Exception) {
                                    return SttBatchPlan.CellResult.Failure(
                                        sanitizeFailureDetail(error.message)
                                    )
                                }
                                if (cancel()) return SttBatchPlan.CellResult.Pending
                                val showSingleFilePreview = items.size == 1 && models.size == 1
                                val outcome = if (showSingleFilePreview) {
                                    engine.transcribe(
                                        wav,
                                        cancel,
                                        progress = {},
                                        onFirstText = {},
                                        onPartialText = { preview ->
                                            runOnUiThread {
                                                if (!cancel() && generation == batchGeneration && !isFinishing && !isDestroyed) {
                                                    liveTranscriptTextView.setText(preview)
                                                    liveTranscriptTextView.setMinLines(5)
                                                    liveTranscriptTextView.visibility = View.VISIBLE
                                                }
                                            }
                                        }
                                    )
                                } else {
                                    engine.transcribe(wav, cancel) { }
                                }
                                return when (outcome.status) {
                                    TranscriptionOutcome.Status.SUCCESS ->
                                        SttBatchPlan.CellResult.Success(
                                            outcome.text, 0L,
                                            partial = outcome.partial,
                                            note = if (outcome.partial) outcome.message.ifBlank { "texto incompleto" } else "",
                                            phase = outcome.phase,
                                        )
                                    TranscriptionOutcome.Status.NO_SPEECH ->
                                        SttBatchPlan.CellResult.Success("", 0L)
                                    TranscriptionOutcome.Status.CANCELLED ->
                                        SttBatchPlan.CellResult.Failure("cancelado")
                                    TranscriptionOutcome.Status.FAILURE ->
                                        SttBatchPlan.CellResult.Failure(
                                            sanitizeFailureDetail(outcome.message),
                                            phase = outcome.phase,
                                        )
                                }
                            }

                            override fun close() = engine.close()
                        }
                    } else {
                        val config = remoteConfigs[model.routeId]
                            ?: error("Modelo indisponível: ${model.routeId}")
                        object : SttBatchRunner.ColumnSession {
                            override fun transcribe(
                                inputIndex: Int, cancel: () -> Boolean
                            ): SttBatchPlan.CellResult {
                                if (cancel()) {
                                    return SttBatchPlan.CellResult.Failure("cancelado")
                                }
                                return try {
                                    val prepared = preparedFor(inputIndex)
                                    val result = sendSingleToServer(
                                        prepared, items.size, terminalLines,
                                        serverStartedAt, serverFinishedAt, runTimings, config, checkNotNull(remoteOptions[model.routeId])
                                    )
                                    SttBatchPlan.CellResult.Success(
                                        result.text,
                                        prepared.uploadFile.file.length(),
                                        prepared.uploadFile.file.name
                                    )
                                } catch (error: Exception) {
                                    SttBatchPlan.CellResult.Failure(
                                        sanitizeFailureDetail(error.message)
                                    )
                                }
                            }

                            override fun close() = Unit
                        }
                    }
                }

                val runner = SttBatchRunner(
                    columnFactory = factory,
                    serial = serial,
                    onRow = { index, label ->
                        runOnUiThread {
                            if (generation == batchGeneration && !isFinishing && !isDestroyed) {
                                updateBatchProgressLine(index + 1, label)
                            }
                        }
                    },
                    onCell = { inputIndex, model, _ ->
                        val done = doneCells.incrementAndGet()
                        appendTerminal(
                            terminalLines,
                            "celula: ${items[inputIndex].name} × ${model.title} ($done/$totalCells)"
                        )
                        runOnUiThread {
                            if (generation == batchGeneration && !isFinishing && !isDestroyed) {
                                status.text = "Transcrevendo $done/$totalCells"

                                updateTerminalText(terminalLines)
                            }
                        }
                    }
                )
                val results = if (retry != null) {
                    // INT-3A §3.3 — só as células NPU do Whisper; nada de rede.
                    runner.runSelected(
                        results = retry.results,
                        models = models,
                        selected = retry.cells,
                        cancel = { cancelRequested },
                    )
                } else {
                    runner.run(
                        runId = "batch-$generation",
                        inputs = items.map { it.name },
                        models = models,
                        cancel = { cancelRequested }
                    )
                }

                val finalText = results.exportText(transcriptionDir)

                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val htmlJobs = results.toHtmlJobs()
                val vadSnapshot = vadStats.snapshot()
                val statsInput = SttBatchHtml.BatchStatsInput(
                    method = "Requisições individuais",
                    fileCount = items.size,
                    modeLabel = prepareMode.label,
                    serverLabel = reportModels.firstOrNull()?.title ?: "",
                    modelLabels = reportModels.map { it.title },
                    multiModel = reportModels.size > 1,
                    parallelRequests = if (serial) 1 else 2,
                    totalSentBytes = results.totalSentBytes(),
                    vadSpeechText = vadSnapshot?.let {
                        BatchStatsFormat.vadSpeechText(it.filteredMs, it.originalMs)
                    },
                    vadInputText = vadSnapshot?.beforeBytes?.let { DownloadSizeFormat.legivel(it) },
                    vadOutputText = vadSnapshot?.afterBytes?.let { DownloadSizeFormat.legivel(it) },
                    vadReductionText = vadSnapshot?.let { snap ->
                        if (snap.beforeBytes > 0) {
                            String.format(
                                Locale.US, "%.1f%%",
                                maxOf(0.0, (1.0 - snap.afterBytes.toDouble() / snap.beforeBytes) * 100.0)
                            )
                        } else {
                            ""
                        }
                    },
                    vadProcessingText = vadSnapshot?.elapsedMs?.let { BatchStatsFormat.durationMs(it) },
                    validCount = results.validRowCount(),
                    problemCount = htmlJobs.size - results.validRowCount(),
                    elapsedText = BatchStatsFormat.durationMs(elapsedMs)
                )
                val (mainHtml, problemsHtml) = SttBatchHtml.buildDocuments(
                    htmlJobs,
                    reportModels.map { it.title },
                    SttBatchHtml.buildStats(statsInput)
                )
                val txtFile = File(sessionDir, "transcricoes.txt")
                val htmlFile = File(sessionDir, "transcricoes.html")
                val problemsFile = File(sessionDir, "transcricoes_com_problemas.html")
                val logFile = File(sessionDir, "log.txt")
                val terminalFile = File(sessionDir, "terminal.txt")
                txtFile.writeText(finalText, Charsets.UTF_8)
                htmlFile.writeText(mainHtml, Charsets.UTF_8)
                problemsFile.writeText(problemsHtml, Charsets.UTF_8)
                val report = "Lote concluído: ${results.validRowCount()}/${htmlJobs.size} arquivo(s) na tabela" +
                    " · ${BatchStatsFormat.durationMs(elapsedMs)}"
                TranscriptionReport.appendLog(logLines, report)
                // Estatísticas finais iguais às do SIG Windows (item 13): bloco
                // entre separadores (totais + eficiências) no log e no terminal.
                // Cada entrada conta uma vez, mesmo com vários modelos. Áudio = soma
                // dos preparados (selecionado, antes do VAD); com VAD, o total
                // do bloco é o filtrado e a linha mostra o antes -> depois.
                val preparedAudioSeconds = preparedInputs.values.sumOf { it.durationMs } / 1000.0
                val filteredVadSeconds = vadSnapshot?.filteredSeconds?.takeIf { it > 0.0 }
                val multiTimings = runTimings.snapshot(
                    totalMs = elapsedMs,
                    firstRequestMs = serverStartedAt.get().takeIf { it > 0L }
                        ?.let { (it - startedAt).coerceAtLeast(0L) },
                    serverWindowMs = calculateServerElapsedMs(serverStartedAt, serverFinishedAt)
                )
                val statsBlock = BatchStatsFormat.summaryBlockLines(
                    fileCount = preparedInputs.size,
                    audioSeconds = filteredVadSeconds ?: preparedAudioSeconds,
                    sentBytes = preparedInputs.values.sumOf { it.uploadFile.file.length() },
                    elapsedMs = elapsedMs,
                    audioBeforeVadSeconds = filteredVadSeconds?.let { preparedAudioSeconds },
                    serverWindowMs = multiTimings.serverWindowMs,
                    serverProcessingMs = multiTimings.serverProcessingMs,
                    serverAudioSeconds = multiTimings.serverAudioMs?.let { it / 1000.0 }
                )
                statsBlock.forEach { line ->
                    TranscriptionReport.appendLog(logLines, line)
                    appendTerminal(terminalLines, line)
                }
                logFile.writeText(logLines.toString(), Charsets.UTF_8)
                terminalFile.writeText(snapshotText(terminalLines), Charsets.UTF_8)
                appendTerminal(terminalLines, report)
                tempDir.deleteRecursively()

                runOnUiThread {
                    if (generation != batchGeneration || isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    lastSession = OutputSession(sessionDir, txtFile, htmlFile, logFile, terminalFile)
                    val headline = if (cancelRequested) "Transcrição cancelada (parcial)." else report
                    val partialNotes = results.partialNotes()
                    val partialLine = if (partialNotes.isNotEmpty()) {
                        "Resultados parciais (${partialNotes.size}): " + partialNotes.joinToString(" | ")
                    } else null
                    status.text = (listOfNotNull(headline, partialLine) + statsBlock).joinToString("\n")
                    outputFileName?.visibility = View.GONE
                    outputActions?.visibility = View.VISIBLE
                    buttonOutputFolder?.visibility = View.GONE
                    if (!whiteMicSelection) results.singleText()?.let { text ->
                        storeReceivedTranscription(text, "")
                        liveTranscriptTextView.visibility = View.VISIBLE
                    }
                    updateTerminalText(terminalLines)
                    applyToolModeVisibility()
                    setProcessing(false)
                    serverScroll.post { serverScroll.fullScroll(View.FOCUS_DOWN) }
                    if (!cancelRequested) {
                        offerBatchWhisperCpuRetry(
                            reportModels, localOptions, results, serial, items,
                        )
                    }
                }
                jobTerminal = WhisperJobWiring.batchTerminal(cancelRequested)
            } catch (error: CancellationException) {
                jobTerminal = WhisperJobWiring.batchTerminal(cancelRequested = true)
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                appendTerminal(terminalLines, "CANCELADO: transcrição cancelada pelo usuário")
                sessionDir?.let {
                    writeFailureFiles(it, terminalLines, logLines, "Cancelado após ${formatElapsedCompact(elapsedMs)}")
                }
                runOnUiThread {
                    if (generation == batchGeneration && !isFinishing && !isDestroyed) {
                        status.text = "Transcrição cancelada."
                        setProcessing(false)
                        updateTerminalText(terminalLines)
                    }
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Batch transcription failed", error)
                val message = error.message ?: "falha inesperada"
                appendTerminal(terminalLines, "ERROR: $message")
                sessionDir?.let {
                    writeFailureFiles(it, terminalLines, logLines, "Erro: $message")
                }
                runOnUiThread {
                    if (generation == batchGeneration && !isFinishing && !isDestroyed) {
                        status.text = "Erro: $message"
                        setProcessing(false)
                        updateTerminalText(terminalLines)
                    }
                }
            } finally {
                WhisperJobService.unregisterCancelForwarder(cancelForwarder)
                Log.i("RemoteSttJob", "file_job_terminal gen=$jobToken terminal=$jobTerminal")
                WhisperJobService.finishJob(jobToken, jobTerminal)
            }
        }.start()
    }

    private fun openOffline(
        app: android.content.Context,
        modelId: String,
        options: LocalOptions,
        cancelled: () -> Boolean = { false },
    ): OfflineEngine {
        // INT-3 §3.2 — Whisper abre pelo motor novo na rota fixada no clique
        // (nunca reescolhe rota dentro da reserva); o chamador mantém a reserva.
        if (LocalAsrCatalog.isWhisper(modelId)) {
            check(LocalAsrCatalog.runtimeEnabled(app.packageName)) {
                "Whisper local desligado nesta versão"
            }
            val model = LocalAsrCatalog.whisperModelFor(modelId)
                ?: error("Modelo Whisper local desconhecido: $modelId")
            val route = options.whisperRoutes[model.key]
                ?: error(
                    options.whisperErrors[model.key]
                        ?: "Rota do Whisper indisponível: escolha uma rota nos seletores"
                )
            return when (val opened = WhisperOfflineEngines.open(
                app, modelId, route, options.whisperLanguage, cancelled = cancelled,
            )) {
                is WhisperOfflineEngines.Open.Ready -> opened.engine
                is WhisperOfflineEngines.Open.Refused -> error(opened.reason)
            }
        }
        // Pós-separação o backend vem do ID; o legado usa o backend das opções.
        val qualcommBackend = if (LocalAsrCatalog.isQualcomm(modelId)) {
            LocalAsrCatalog.backendFor(modelId, options.backend)
        } else {
            options.backend
        }
        val packageId = when (modelId) {
            LocalAsrCatalog.QUALCOMM_CPU_ID -> "qualcomm-cpu"
            LocalAsrCatalog.QUALCOMM_NPU_ID -> "qualcomm-npu"
            LocalAsrCatalog.QUALCOMM_ID -> "qualcomm-${options.backend}"
            LocalAsrCatalog.TAGARELA_ID -> "tagarela"
            LocalAsrCatalog.PARAKEET_PTBR_30S_ID -> "parakeet-ptbr-30s"
            else -> error("Modelo offline desconhecido: $modelId")
        }
        check(LocalAsrHost.installer(app).packageInstalled(packageId, LocalAsrHost.manifest(app))) {
            "Pacote indisponível: $packageId. Instale ou repare o modelo selecionado."
        }
        val runtime = LocalAsrHost.runtime(app)
        return when {
        LocalAsrCatalog.isQualcomm(modelId) -> {
            val threads = when (qualcommBackend) {
                "npu" -> options.npuThreads
                "cpu" -> options.cpuThreads
                else -> options.qThreads
            }
            LocalAsrEngines.createQualcomm(
                app, runtime, qualcommBackend, threads, cores = options.cores
            )
        }
        modelId == LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
            LocalAsrEngines.createParakeetPtBr30s(
                app, runtime, options.parakeetPtBr30sThreads
            )
        else -> LocalAsrEngines.createTagarela(runtime, options.tagThreads)
    }
    }

    private fun supportsBatchZip(config: TranscriptionModelStore.Config): Boolean =
        config.name == TranscriptionModelStore.SERVER_NAME

    private fun startServerTranscription(zipConfig: TranscriptionModelStore.Config? = null) {
        beginOtherTaskProgress()
        val whiteRecording = whiteMicSelection
        wasDiarizationRequested = checkboxLiveDiarize.isChecked && checkboxLiveDiarize.isEnabled
        if (whiteRecording) {
            progressPhase = ProgressPhase.WHITE_TRANSCRIPTION
            transcriptionTaskState = AssistantTaskState.RUNNING
            liveAiProgress.visibility = View.VISIBLE
            liveTranscriptTextView.visibility = View.VISIBLE
            liveTranscriptClipboardActions?.visibility = View.VISIBLE
            liveTranscriptTextView.setText("")
            livePostActions?.visibility = View.GONE
            outputActions?.visibility = View.GONE
            renderLiveProgress()
        } else {
            hideLiveTranscriptUi()
        }
        val items = selectedItems.toList()
        if (items.isEmpty()) return
        val onlyConvert = checkboxOnlyConvert?.isChecked ?: false
        val onlyVad = checkboxOnlyVad?.isChecked ?: false
        val sendZip = checkboxSendZip?.isChecked == true && items.size > 1
        if (onlyVad && selectedVadMode == LocalVad.Mode.NONE) {
            status.text = "Escolha um VAD antes de usar Apenas VAD."
            return
        }
        if (zipConfig == null && !whiteRecording && transcriptionMode && !onlyConvert && !onlyVad) {
            if (startBatchTranscription(items)) return
        }
        val routeConfig = if (whiteRecording) whiteRemoteConfig else zipConfig
        val routeOptions = if (whiteRecording) whiteOptions else zipConfig?.let { captureOptions(it) }
        if (!onlyConvert && !onlyVad && routeConfig == null) {
            status.text = "Rota remota indisponível."
            return
        }
        val prepareMode = (if (whiteRecording) PrepareMode.ORIGINAL else selectedPrepareMode) ?: run {
            status.text = "Escolha uma forma de envio."
            updateTranscribeEnabled()
            return
        }

        val snapshotTimelineStartMs = if (items.size == 1 && !whiteRecording) timeline?.getStartMs() ?: 0L else 0L
        val snapshotTimelineEndMs = if (items.size == 1 && !whiteRecording) timeline?.getEndMs() ?: items.firstOrNull()?.durationMs?.coerceAtLeast(1L) ?: 0L else 0L
        val snapshotVadMode = selectedVadMode
        val snapshotVadLevel = selectedVadLevel
        val snapshotPrepareMode = prepareMode

        clearOutputResult()
        setProcessing(true)
        grokBatchMetrics = GrokSttRequestPolicy.Metrics()
        val startedAt = SystemClock.elapsedRealtime()
        val terminalLines = newTerminalSession(
            "$ stt-remoto --server ${routeConfig?.url.orEmpty()} --endpoint /transcribe"
        )
        val logLines = StringBuilder()
        val results = mutableListOf<TranscriptionResult>()
        val vadStats = VadRunStats()
        // Tempos da rodada: preparação por arquivo + tempos reportados pelo servidor.
        val runTimings = MutableTranscriptionRunTimings()
        val serverStartedAt = AtomicLong(0L)
        val serverFinishedAt = AtomicLong(0L)

        Thread {
            var sessionDir: File? = null
            try {
                sessionDir = createSessionDir()
                val transcriptionDir = File(sessionDir, "Transcricoes").apply { mkdirs() }
                val tempDir = File(cacheDir, "granite_speech_temp_${System.currentTimeMillis()}").apply { mkdirs() }
                appendTerminal(terminalLines, "output: ${sessionDir.absolutePath}")
                appendTerminal(terminalLines, "temporários: ${tempDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Servidor: ${routeConfig?.url.orEmpty()}")
                TranscriptionReport.appendLog(logLines, "Pasta de saída: ${sessionDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Pasta temporária: ${tempDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Arquivos: ${items.size}")
                TranscriptionReport.appendLog(logLines, "Preparo: ${prepareMode.label}")
                TranscriptionReport.appendLog(logLines, "Modo: ${when { onlyConvert -> "Apenas converter"; onlyVad -> "Apenas VAD"; sendZip -> "ZIP nível $selectedZipLevel"; else -> "Transcrição normal" }}")
                val cores = Runtime.getRuntime().availableProcessors()
                val parallelism = conversionParallelism()
                val uploadParallelism = uploadParallelism(items.size)
                appendTerminal(terminalLines, "CPU: $cores núcleo(s); preparação paralela: $parallelism conversão(ões) por vez")
                appendTerminal(terminalLines, "envio em esteira Granite: até $uploadParallelism requisição(ões) simultânea(s)")
                TranscriptionReport.appendLog(logLines, "Núcleos detectados: $cores")
                TranscriptionReport.appendLog(logLines, "Conversões paralelas: $parallelism")
                TranscriptionReport.appendLog(logLines, "Requisições Granite paralelas: $uploadParallelism")
                runOnUiThread { updateTerminalText(terminalLines) }

                val conversionExecutor = Executors.newFixedThreadPool(parallelism)
                val prepareCompletion = ExecutorCompletionService<PreparedUpload>(conversionExecutor)
                val uploadExecutor = if (!onlyConvert && !onlyVad && !sendZip) Executors.newFixedThreadPool(uploadParallelism) else null
                val uploadCompletion = uploadExecutor?.let { ExecutorCompletionService<TranscriptionResult>(it) }
                val preparedUploads = mutableListOf<PreparedUpload>()
                items.forEachIndexed { index, item ->
                    prepareCompletion.submit(
                        prepareUploadTask(
                            items, snapshotPrepareMode, tempDir, terminalLines, index, item, vadStats, runTimings,
                            applyVad = !onlyConvert && !whiteRecording && snapshotVadMode != LocalVad.Mode.NONE,
                            useTimeline = !whiteRecording,
                            timelineStartMs = snapshotTimelineStartMs,
                            timelineEndMs = snapshotTimelineEndMs,
                            vadMode = snapshotVadMode,
                            vadLevel = snapshotVadLevel
                        )
                    )
                }

                var totalSentSeconds = 0.0
                var totalSentBytes = 0L
                var submittedUploads = 0
                try {
                    repeat(items.size) {
                        ensureNotCancelled()
                        val prepared = prepareCompletion.take().get()
                        ensureNotCancelled()
                        totalSentSeconds += prepared.durationMs / 1000.0
                        totalSentBytes += prepared.uploadFile.file.length()
                        if (onlyConvert || onlyVad || sendZip) {
                            preparedUploads += prepared
                        } else {
                            uploadCompletion!!.submit(
                                uploadTask(
                                    prepared, items.size, transcriptionDir, terminalLines,
                                    serverStartedAt, serverFinishedAt, runTimings, checkNotNull(routeConfig), checkNotNull(routeOptions)
                                )
                            )
                            submittedUploads++
                        }
                    }

                    if (onlyConvert || onlyVad) {
                        finishPreparedOnly(
                            sessionDir, preparedUploads.sortedBy { it.index }, onlyVad,
                            terminalLines, logLines, startedAt
                        )
                        tempDir.deleteRecursively()
                        return@Thread
                    } else if (sendZip) {
                        results += sendZipBatchToServer(
                            preparedUploads.sortedBy { it.index }, transcriptionDir, tempDir,
                            terminalLines, serverStartedAt, serverFinishedAt, selectedZipLevel,
                            timings = runTimings, config = checkNotNull(routeConfig), options = checkNotNull(routeOptions)
                        )
                    } else {
                        repeat(submittedUploads) {
                            ensureNotCancelled()
                            results += uploadCompletion!!.take().get()
                        }
                    }
                } finally {
                    conversionExecutor.shutdownNow()
                    uploadExecutor?.shutdownNow()
                }

                val orderedResults = results.sortedBy { it.index }
                val finalText = buildTranscriptionsText(orderedResults)
                tempDir.deleteRecursively()
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val txtFile = File(sessionDir, "transcricoes.txt")
                val htmlFile = File(sessionDir, "transcricoes.html")
                val logFile = File(sessionDir, "log.txt")
                val terminalFile = File(sessionDir, "terminal.txt")
                txtFile.writeText(finalText, Charsets.UTF_8)
                if (transcriptionMode && !whiteRecording) {
                    // Ferramenta Transcrição: HTML identico ao Windows (§8.2),
                    // inclusive no caminho legado ZIP de um unico modelo remoto.
                    val legacyJobs = orderedResults.map { result ->
                        SttBatchPlan.HtmlJob(
                            originalName = result.fileName,
                            sentName = result.fileName,
                            cells = listOf(SttBatchPlan.HtmlCell(text = result.text))
                        )
                    }
                    val legacyValid = legacyJobs.count { job ->
                        SttBatchPlan.problemReason(job.cells.single(), job.sentName).isEmpty()
                    }
                    val legacyStats = SttBatchHtml.buildStats(
                        SttBatchHtml.BatchStatsInput(
                            method = "ZIP",
                            fileCount = items.size,
                            modeLabel = prepareMode.label,
                            serverLabel = checkNotNull(routeConfig).name,
                            zipLevel = selectedZipLevel.toString(),
                            validCount = legacyValid,
                            problemCount = legacyJobs.size - legacyValid,
                            elapsedText = BatchStatsFormat.durationMs(elapsedMs)
                        )
                    )
                    val (legacyMain, legacyProblems) = SttBatchHtml.buildDocuments(
                        legacyJobs,
                        listOf(checkNotNull(routeConfig).name),
                        legacyStats
                    )
                    htmlFile.writeText(legacyMain, Charsets.UTF_8)
                    File(sessionDir, "transcricoes_com_problemas.html")
                        .writeText(legacyProblems, Charsets.UTF_8)
                } else {
                    htmlFile.writeText(TranscriptionReport.buildHtml(orderedResults.map { TranscriptionReport.Row(it.fileName, it.text) }), Charsets.UTF_8)
                }
                val serverElapsedMs = calculateServerElapsedMs(serverStartedAt, serverFinishedAt)
                val firstRequestMs = serverStartedAt.get()
                    .takeIf { it > 0L }
                    ?.let { (it - startedAt).coerceAtLeast(0L) }
                val reportTimings = runTimings.snapshot(
                    totalMs = elapsedMs,
                    firstRequestMs = firstRequestMs,
                    serverWindowMs = serverElapsedMs
                )
                val report = buildReport(
                    items.size, totalSentSeconds, totalSentBytes, reportTimings, prepareMode, vadStats
                )
                TranscriptionReport.appendLog(logLines, report)
                logFile.writeText(logLines.toString(), Charsets.UTF_8)
                terminalFile.writeText(snapshotText(terminalLines), Charsets.UTF_8)
                appendTerminal(terminalLines, "")
                appendTerminal(terminalLines, report)

                runOnUiThread {
                    lastSession = OutputSession(sessionDir, txtFile, htmlFile, logFile, terminalFile)
                    lastTranscriptionResults = orderedResults
                    status.text = report
                    outputFileName?.visibility = View.GONE
                    outputActions?.visibility = View.GONE
                    buttonOutputFolder?.visibility = View.GONE
                    if (whiteRecording) {
                        val transcriptDisplay = buildTranscriptDisplayText(orderedResults)
                        storeReceivedTranscription(
                            SttResponseParsers.stripDiarizationLabels(transcriptDisplay),
                            transcriptDisplay
                        )
                        transcriptionTaskState = AssistantTaskState.DONE
                        renderLiveProgress()
                        livePostActions?.visibility = View.VISIBLE
                        terminalText?.visibility = View.GONE
                    } else if (transcriptionMode) {
                        // Ferramenta Transcrição: a saída é a tabela HTML/TXT e os
                        // botões de compartilhar/salvar. A caixa de texto com a
                        // transcrição só aparece para UM arquivo; com vários, a
                        // tabela permanece na tela com os estados finais.
                        if (orderedResults.size <= 1) {
                            val transcriptDisplay = buildTranscriptDisplayText(orderedResults)
                            storeReceivedTranscription(
                                SttResponseParsers.stripDiarizationLabels(transcriptDisplay),
                                transcriptDisplay
                            )
                            liveTranscriptTextView.visibility = View.VISIBLE
                        }
                        outputFileName?.visibility = View.GONE
                        outputActions?.visibility = View.VISIBLE
                        buttonOutputFolder?.visibility = View.GONE
                        updateTerminalText(terminalLines)
                        applyToolModeVisibility()
                    } else {
                        val transcriptDisplay = buildTranscriptDisplayText(orderedResults)
                        storeReceivedTranscription(
                            transcriptDisplay,
                            buildTimestampedDisplayText(orderedResults)
                        )
                        renderTranscriptAccordingToTimestampSelection()
                        liveTranscriptTextView.setMinLines(5)
                        liveTranscriptTextView.visibility = View.VISIBLE
                        liveTranscriptClipboardActions?.visibility = View.VISIBLE
                        livePostActions?.visibility = View.VISIBLE
                        updateTerminalText(terminalLines)
                    }
                    setProcessing(false)
                    serverScroll.post { serverScroll.fullScroll(View.FOCUS_DOWN) }
                }
            } catch (e: CancellationException) {
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                appendTerminal(terminalLines, "CANCELADO: transcrição cancelada pelo usuário")
                appendTerminal(terminalLines, "Tempo decorrido: ${formatElapsedCompact(elapsedMs)}")
                sessionDir?.let { writeFailureFiles(it, terminalLines, logLines, "Cancelado após ${formatElapsedCompact(elapsedMs)}") }
                runOnUiThread {
                    if (whiteRecording) {
                        transcriptionTaskState = AssistantTaskState.ERROR
                        renderLiveProgress()
                    }
                    status.text = "Transcrição cancelada."
                    setProcessing(false)
                    updateTerminalText(terminalLines)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Server transcription failed", e)
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val message = e.message ?: "falha inesperada"
                appendTerminal(terminalLines, "ERROR: $message")
                appendTerminal(terminalLines, "Tempo decorrido: ${formatElapsedCompact(elapsedMs)}")
                sessionDir?.let { writeFailureFiles(it, terminalLines, logLines, "Erro: $message") }
                runOnUiThread {
                    if (whiteRecording) {
                        transcriptionTaskState = AssistantTaskState.ERROR
                        renderLiveProgress()
                    }
                    status.text = "Erro: $message\nTempo decorrido: ${formatElapsedCompact(elapsedMs)}"
                    setProcessing(false)
                    updateTerminalText(terminalLines)
                }
            }
        }.start()
    }

    private fun prepareUploadTask(
        items: List<MediaItem>,
        mode: PrepareMode,
        tempDir: File,
        terminalLines: StringBuilder,
        index: Int,
        item: MediaItem,
        vadStats: VadRunStats,
        timings: MutableTranscriptionRunTimings,
        applyVad: Boolean = true,
        useTimeline: Boolean = true,
        timelineStartMs: Long = 0L,
        timelineEndMs: Long = 0L,
        vadMode: LocalVad.Mode = selectedVadMode,
        vadLevel: Int = selectedVadLevel
    ): Callable<PreparedUpload> {
        return Callable {
            val preparationStartedAt = SystemClock.elapsedRealtime()
            ensureNotCancelled()
            val number = index + 1
            updateBatchProgressLine(number, if (applyVad) "Aplicando VAD" else "Convertendo")
            appendTerminal(terminalLines, "")
            appendTerminal(terminalLines, "prepare input[$number/${items.size}]: ${item.name}")
            runOnUiThread {
                status.text = "Preparando $number/${items.size}: ${item.name}"
                updateTerminalText(terminalLines)
            }

            val inputFile = copyUriToCache(item.uri, item.name)
            val originalAudioInfo = SttAudioProbe.describe(inputFile)
            // A timeline do editor só se aplica a arquivos selecionados; a
            // gravação do microfone branco envia SEMPRE o áudio inteiro.
            val startMs = if (items.size == 1 && useTimeline) timelineStartMs else 0L
            val endMs = if (items.size == 1 && useTimeline) {
                if (timelineEndMs > 0L) timelineEndMs else item.durationMs.coerceAtLeast(1L)
            } else {
                item.durationMs.coerceAtLeast(1L)
            }
            val durationToSend = (endMs - startMs).coerceAtLeast(1L)
            val preparedUploadFile = prepareUploadFile(
                mode = mode,
                inputFile = inputFile,
                tempDir = tempDir,
                index = number,
                item = item,
                startMs = startMs,
                durationMs = durationToSend,
                terminalLines = terminalLines
            )
            val uploadFile = if (applyVad) {
                applySelectedVad(
                    preparedUploadFile = preparedUploadFile,
                    sourceFile = inputFile,
                    tempDir = tempDir,
                    index = number,
                    item = item,
                    startMs = startMs,
                    durationMs = durationToSend,
                    terminalLines = terminalLines,
                    vadStats = vadStats,
                    vadMode = vadMode,
                    vadLevel = vadLevel
                )
            } else {
                preparedUploadFile
            }
            val sentAudioInfo = SttAudioProbe.describe(uploadFile.file)
            appendTerminal(terminalLines, "prepare done[$number/${items.size}]: ${item.name}")
            runOnUiThread { updateTerminalText(terminalLines) }
            timings.recordPreparation(SystemClock.elapsedRealtime() - preparationStartedAt)
            PreparedUpload(number, item, uploadFile, durationToSend, originalAudioInfo, sentAudioInfo)
        }
    }

    private fun conversionParallelism(): Int {
        return ConversionParallelismSettings.selected(this)
    }

    private fun uploadParallelism(itemCount: Int): Int {
        val configured = GraniteParallelismSettings.selectedRequests(this)
        return itemCount.coerceAtMost(configured).coerceAtLeast(1)
    }

    private fun uploadTask(
        prepared: PreparedUpload,
        itemCount: Int,
        transcriptionDir: File,
        terminalLines: StringBuilder,
        serverStartedAt: AtomicLong,
        serverFinishedAt: AtomicLong,
        timings: MutableTranscriptionRunTimings,
        config: TranscriptionModelStore.Config,
        options: RequestOptions
    ): Callable<TranscriptionResult> {
        return Callable {
            ensureNotCancelled()
            val item = prepared.item
            val number = prepared.index
            updateBatchProgressLine(number, "Transcrevendo")
            appendTerminal(terminalLines, "upload liberado: ${item.name}")
            appendTerminalAudioInfo(terminalLines, "original: ${prepared.originalAudioInfo}")
            appendTerminalAudioInfo(terminalLines, "enviado: ${prepared.sentAudioInfo}")
            runOnUiThread {
                status.text = "Enviando arquivo pronto $number/$itemCount: ${item.name}"
                updateTerminalText(terminalLines)
            }

            val result = sendSingleToServer(prepared, itemCount, terminalLines, serverStartedAt, serverFinishedAt, timings, config, options)
            if (result.text.isBlank()) {
                appendTerminal(terminalLines, "transcrição vazia em ${result.fileName}")
                throw IllegalStateException("transcrição vazia em ${result.fileName}")
            }
            val individual = TranscriptionReport.uniqueFile(transcriptionDir, "${TranscriptionReport.safeBaseName(result.fileName)}.txt")
            individual.writeText(result.text.trim() + "\n", Charsets.UTF_8)
            updateBatchProgressLine(number, "OK")
            runOnUiThread { updateTerminalText(terminalLines) }
            result
        }
    }

    private fun finishPreparedOnly(
        sessionDir: File,
        preparedUploads: List<PreparedUpload>,
        onlyVad: Boolean,
        terminalLines: StringBuilder,
        logLines: StringBuilder,
        startedAt: Long
    ) {
        val outputDir = File(sessionDir, if (onlyVad) "VAD" else "Convertidos").apply { mkdirs() }
        preparedUploads.forEachIndexed { index, prepared ->
            ensureNotCancelled()
            val suffix = prepared.uploadFile.file.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".wav"
            val marker = if (onlyVad) "_vad" else "_convertido"
            val target = TranscriptionReport.uniqueFile(outputDir, "${TranscriptionReport.safeBaseName(prepared.item.name)}$marker$suffix")
            prepared.uploadFile.file.copyTo(target, overwrite = true)
            appendTerminal(terminalLines, "salvo ${index + 1}/${preparedUploads.size}: ${target.name}")
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val summary = "${if (onlyVad) "VAD" else "Conversão"} concluído: ${preparedUploads.size} arquivo(s) em ${formatElapsedCompact(elapsed)}"
        appendTerminal(terminalLines, summary)
        TranscriptionReport.appendLog(logLines, summary)
        val txtFile = File(sessionDir, "resultado.txt").apply { writeText(summary + "\n", Charsets.UTF_8) }
        val htmlFile = File(sessionDir, "resultado.html").apply {
            writeText("<meta charset=\"utf-8\"><p>${TranscriptionReport.escapeHtml(summary)}</p>", Charsets.UTF_8)
        }
        val logFile = File(sessionDir, "log.txt").apply { writeText(logLines.toString(), Charsets.UTF_8) }
        val terminalFile = File(sessionDir, "terminal.txt").apply { writeText(snapshotText(terminalLines), Charsets.UTF_8) }
        runOnUiThread {
            lastSession = OutputSession(sessionDir, txtFile, htmlFile, logFile, terminalFile)
            status.text = summary
            outputActions?.visibility = View.VISIBLE
            buttonOutputFolder?.visibility = View.GONE
            setProcessing(false)
            updateTerminalText(terminalLines)
        }
    }

    private fun sendZipBatchToServer(
        preparedUploads: List<PreparedUpload>,
        transcriptionDir: File,
        tempDir: File,
        terminalLines: StringBuilder,
        serverStartedAt: AtomicLong,
        serverFinishedAt: AtomicLong,
        compressionLevel: Int,
        timings: MutableTranscriptionRunTimings? = null,
        config: TranscriptionModelStore.Config,
        options: RequestOptions
    ): List<TranscriptionResult> {
        if (config.isGrokApi) throw IllegalStateException("Envio ZIP não está disponível para o Grok STT.")
        if (config.isMetamuseApi) throw IllegalStateException("Envio ZIP não está disponível para o Muse Voice.")
        if (config.isGeminiApi) throw IllegalStateException("Envio ZIP não está disponível para Gemini Transcribe.")
        if (config.isAlibabaApi) throw IllegalStateException("Envio ZIP não está disponível para o Alibaba Fun ASR/Qwen.")
        val level = compressionLevel.coerceIn(0, 9)
        val requestZip = File(tempDir, "lote_nivel_$level.zip")
        val usedNames = mutableSetOf<String>()
        val entryStemByIndex = mutableMapOf<Int, String>()
        appendTerminal(terminalLines, "Criando ZIP nível $level: 0/${preparedUploads.size}")
        ZipOutputStream(FileOutputStream(requestZip)).use { zip ->
            zip.setLevel(if (level == 0) Deflater.NO_COMPRESSION else level)
            preparedUploads.forEachIndexed { index, prepared ->
                ensureNotCancelled()
                val extension = prepared.uploadFile.file.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".wav"
                var entryName = "${TranscriptionReport.safeBaseName(prepared.item.name)}$extension"
                var suffix = 2
                while (!usedNames.add(entryName.lowercase(Locale.ROOT))) {
                    entryName = "${TranscriptionReport.safeBaseName(prepared.item.name)}_$suffix$extension"
                    suffix++
                }
                entryStemByIndex[prepared.index] = TranscriptionReport.safeBaseName(entryName).lowercase(Locale.ROOT)
                zip.putNextEntry(ZipEntry(entryName))
                prepared.uploadFile.file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                appendTerminal(terminalLines, "Criando ZIP nível $level: ${index + 1}/${preparedUploads.size}")
                runOnUiThread {
                    status.text = "Criando ZIP: ${index + 1}/${preparedUploads.size}"
                    progress?.progress = ((index + 1) * 35 / preparedUploads.size.coerceAtLeast(1))
                    updateTerminalText(terminalLines)
                }
            }
        }
        zipFile = requestZip
        appendTerminal(terminalLines, "ZIP pronto: ${humanFileSize(requestZip.length())}")
        runOnUiThread { status.text = "Enviando ZIP e aguardando o servidor..." }

        refreshServerModelBeforeRequest()
        // Lote em ZIP: mesma rota `/transcribe` e o mesmo campo `files`. No
        // Nemotron o `language` escolhido vai junto; o Granite não recebe
        // campo avançado nenhum.
        val zipSpec = SttRequestBuilders.localServerTranscription(
            engine = if (TranscriptionModelStore.nemotronActive()) {
                LocalServerEngine.NEMOTRON
            } else {
                LocalServerEngine.GRANITE
            },
            language = options.nemotron
        )
        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply {
                zipSpec.multipartFields.forEach { field -> addFormDataPart(field.name, field.value) }
                val zipBody = requestZip.asRequestBody("application/zip".toMediaType())
                addFormDataPart(
                    requireNotNull(zipSpec.fileField) { "Contrato STT sem campo de arquivo." },
                    requestZip.name,
                    timings?.let { acc -> UploadTimingBody(zipBody) { acc.recordUploadWritten(it) } } ?: zipBody
                )
            }
            .build()
        val request = Request.Builder()
            .url(zipSpec.url)
            .addHeader("accept", "application/zip, application/octet-stream")
            .post(requestBody)
            .build()
        val call = client.newCall(request)
        currentCalls.add(call)
        val responseBytes = try {
            val requestStartedAt = SystemClock.elapsedRealtime()
            serverStartedAt.compareAndSet(0L, requestStartedAt)
            timings?.recordRequestStarted(requestStartedAt)
            call.execute().use { response ->
                appendTerminal(terminalLines, "http ${response.code} ${response.message}")
                if (!response.isSuccessful) {
                    throw IllegalStateException("servidor respondeu ${response.code}. ${response.body?.string().orEmpty().take(240)}")
                }
                response.body?.bytes() ?: throw IllegalStateException("resposta ZIP vazia")
            }
        } finally {
            markServerFinished(serverFinishedAt)
            currentCalls.remove(call)
        }

        val texts = mutableMapOf<String, String>()
        ZipInputStream(responseBytes.inputStream()).use { zip ->
            while (true) {
                ensureNotCancelled()
                val entry = zip.nextEntry ?: break
                val leafName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (!entry.isDirectory && leafName.lowercase(Locale.ROOT).endsWith(".txt")) {
                    texts[TranscriptionReport.safeBaseName(leafName).lowercase(Locale.ROOT)] =
                        ByteArrayOutputStream().use { output -> zip.copyTo(output); output.toString(Charsets.UTF_8.name()) }
                }
                zip.closeEntry()
            }
        }
        if (texts.isEmpty()) throw IllegalStateException("o servidor não retornou arquivos TXT no ZIP")
        return preparedUploads.sortedBy { it.index }.mapIndexed { index, prepared ->
            val key = entryStemByIndex[prepared.index] ?: TranscriptionReport.safeBaseName(prepared.item.name).lowercase(Locale.ROOT)
            val text = texts[key]?.trim() ?: throw IllegalStateException("TXT não retornado para ${prepared.item.name}")
            TranscriptionReport.uniqueFile(transcriptionDir, "${TranscriptionReport.safeBaseName(prepared.item.name)}.txt").writeText(text + "\n", Charsets.UTF_8)
            appendTerminal(terminalLines, "Resposta ZIP: ${index + 1}/${preparedUploads.size}")
            runOnUiThread {
                status.text = "Processando resposta ZIP: ${index + 1}/${preparedUploads.size}"
                progress?.progress = 70 + ((index + 1) * 30 / preparedUploads.size.coerceAtLeast(1))
                updateTerminalText(terminalLines)
            }
            TranscriptionResult(prepared.index, prepared.item.name, text)
        }
    }

    private fun sendSingleToServer(
        prepared: PreparedUpload,
        itemCount: Int,
        terminalLines: StringBuilder,
        serverStartedAt: AtomicLong,
        serverFinishedAt: AtomicLong,
        timings: MutableTranscriptionRunTimings,
        config: TranscriptionModelStore.Config,
        options: RequestOptions
    ): TranscriptionResult {
        val action = SttRunPlan.RemoteAction(config, options, TranscriptionModelStore::readConfigs, ::routeAuthorized)
        // A decisão sync/async usa a duração REAL do arquivo preparado (medida
        // pelo ffprobe), não o metadata do item — que pode divergir em alguns
        // codecs (ex.: .opus do WhatsApp) e enviaria curto como async.
        val audioDurationMs = AssemblyAiAsyncFlow.effectiveDurationMs(
            probeDurationMs(prepared.uploadFile.file),
            prepared.item.durationMs
        )
        val result = action.dispatch { admitted, frozen ->
            ensureNotCancelled()
            if (admitted.isAssemblyaiApi && AssemblyAiAsyncFlow.shouldUseAsync(audioDurationMs)) {
                sendAssemblyaiAsyncTranscription(prepared, terminalLines, frozen)
            } else {
                sendBatchToServerOnce(
                    preparedUploads = listOf(prepared),
                    terminalLines = terminalLines,
                    config = admitted,
                    options = frozen,
                    serverStartedAt = serverStartedAt,
                    serverFinishedAt = serverFinishedAt,
                    timings = timings
                ).firstOrNull() ?: TranscriptionResult(prepared.index, prepared.item.name, "")
            }
        }
        return result.copy(index = prepared.index, fileName = prepared.item.name)
    }

    /** Fluxo async da AssemblyAI (v2/upload -> v2/transcript -> polling GET /v2/transcript/{id}
     *  a cada 3 segundos), usado quando o áudio tem 2 minutos ou mais. */
    private fun sendAssemblyaiAsyncTranscription(
        prepared: PreparedUpload,
        terminalLines: StringBuilder,
        options: RequestOptions
    ): TranscriptionResult {
        val uploadFile = prepared.uploadFile
        val apiKey = SttRunPlan.checkedKey(options.credentialFingerprint, GrokApiSettings.assemblyaiApiKey())
        require(GrokApiSettings.isPlausibleAssemblyaiKey(apiKey)) {
            "A chave API da AssemblyAI salva nas configurações é inválida."
        }

        // 1) Upload do áudio para obter o upload_url.
        val uploadCall = client.newCall(
            Request.Builder()
                .url("https://api.assemblyai.com/v2/upload")
                .header("Authorization", apiKey)
                .post(uploadFile.file.asRequestBody("application/octet-stream".toMediaType()))
                .build()
        )
        currentCalls.add(uploadCall)
        val uploadUrl = try {
            uploadCall.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("AssemblyAI upload respondeu ${response.code}: ${body.take(240)}")
                }
                JSONObject(body).optString("upload_url").ifBlank {
                    throw IllegalStateException("AssemblyAI não retornou upload_url: ${body.take(240)}")
                }
            }
        } finally {
            currentCalls.remove(uploadCall)
        }

        // 2) Submissão assíncrona.
        val (languageDetection, languageCode) = options.assemblyRest
        val params = JSONObject().apply {
            put("audio_url", uploadUrl)
            put("speech_models", JSONArray().put("universal-3-5-pro").put("universal-2"))
            // AssemblyAI: `keyterms_prompt` (array JSON com os termos).
            val keywordTerms = SttKeywords.assemblyaiPrompt(options.keywords)
            if (keywordTerms.isNotEmpty()) {
                put("keyterms_prompt", JSONArray().apply { keywordTerms.forEach { put(it) } })
            }
            if (languageDetection) put("language_detection", true)
            languageCode?.let { put("language_code", it) }
            val (speakerLabels, punctuate) =
                SttDiarization.assemblyaiRest(options.diarize)
            if (speakerLabels) {
                put("speaker_labels", true)
                put("punctuate", true)
            }
        }
        val submitCall = client.newCall(
            Request.Builder()
                .url("https://api.assemblyai.com/v2/transcript")
                .header("Authorization", apiKey)
                .post(params.toString().toRequestBody("application/json".toMediaType()))
                .build()
        )
        currentCalls.add(submitCall)
        val transcriptId = try {
            submitCall.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("AssemblyAI async respondeu ${response.code}: ${body.take(240)}")
                }
                JSONObject(body).optString("id").ifBlank {
                    throw IllegalStateException("AssemblyAI não retornou id: ${body.take(240)}")
                }
            }
        } finally {
            currentCalls.remove(submitCall)
        }
        assemblyaiLastTranscriptId = transcriptId
        assemblyaiRunId = "aai-" + java.util.UUID.randomUUID().toString().substring(0, 8)

        // 3) Polling a cada 3 segundos com orçamento terminal (AssemblyAiAsyncFlow).
        val outcome = AssemblyAiAsyncFlow.pollUntilTerminal(
            fetchStatus = {
                val pollCall = client.newCall(
                    Request.Builder()
                        .url("https://api.assemblyai.com/v2/transcript/$transcriptId")
                        .header("Authorization", apiKey)
                        .get()
                        .build()
                )
                currentCalls.add(pollCall)
                try {
                    pollCall.execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            throw IllegalStateException("AssemblyAI poll respondeu ${response.code}: ${body.take(240)}")
                        }
                        val payload = JSONObject(body)
                        Triple(payload.optString("status"), payload.optString("text"), payload.optString("error"))
                    }
                } finally {
                    currentCalls.remove(pollCall)
                }
            },
            isCancelled = { cancelRequested },
            onAttempt = { attempt ->
                runOnUiThread {
                    status.text = "AssemblyAI: aguardando transcrição assíncrona (${prepared.item.name}, tentativa $attempt)..."
                }
                appendTerminal(terminalLines, "AssemblyAI async: aguardando resposta (tentativa $attempt)")
                runOnUiThread { updateTerminalText(terminalLines) }
            },
        )
        when (outcome) {
            is AssemblyAiAsyncFlow.PollOutcome.Completed ->
                return TranscriptionResult(prepared.index, prepared.item.name, outcome.text)
            is AssemblyAiAsyncFlow.PollOutcome.Failed ->
                throw IllegalStateException(outcome.message)
            is AssemblyAiAsyncFlow.PollOutcome.Cancelled -> {
                ensureNotCancelled()
                throw IllegalStateException("AssemblyAI async cancelado.")
            }
            is AssemblyAiAsyncFlow.PollOutcome.TimedOut -> throw IllegalStateException(
                "AssemblyAI async expirou após ${outcome.attempts} tentativas " +
                    "(~${AssemblyAiAsyncFlow.POLL_BUDGET_MILLIS / 60000} min); " +
                    "transcriptId=$transcriptId — a transcrição pode concluir depois."
            )
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("AssemblyAI async terminou sem estado.")
    }

    private fun humanFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.2f MB", kb / 1024.0)
    }

    private fun probeDurationMs(file: File): Long? {
        return try {
            val session = FFmpegKit.executeWithArguments(
                arrayOf("-hide_banner", "-i", file.absolutePath)
            )
            TranscriptionReport.parseDurationSeconds(session.allLogsAsString.orEmpty())
                ?.takeIf { it > 0.0 }
                ?.let { (it * 1000.0).toLong() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sendBatchToServerOnce(
        preparedUploads: List<PreparedUpload>,
        terminalLines: StringBuilder,
        config: TranscriptionModelStore.Config,
        options: RequestOptions,
        serverStartedAt: AtomicLong? = null,
        serverFinishedAt: AtomicLong? = null,
        timings: MutableTranscriptionRunTimings? = null
    ): List<TranscriptionResult> {
        ensureNotCancelled()
        if (config.isGrokApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendGrokApiTranscription(prepared.uploadFile, options, terminalLines = terminalLines)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isDeepgramApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendDeepgramApiTranscription(prepared.uploadFile, options)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isAssemblyaiApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendAssemblyaiApiTranscription(prepared.uploadFile, options)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isElevenlabsApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendElevenlabsApiTranscription(prepared.uploadFile, options)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isMetamuseApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendMetamuseApiTranscription(prepared.uploadFile, options)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isGeminiApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendGeminiApiTranscription(prepared.uploadFile, options, terminalLines = terminalLines)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        if (config.isAlibabaApi) {
            return preparedUploads.sortedBy { it.index }.map { prepared ->
                val text = sendAlibabaApiTranscription(prepared.uploadFile, options)
                TranscriptionResult(prepared.index, prepared.item.name, text)
            }
        }
        refreshServerModelBeforeRequest()
        // Transcrição (arquivos) no servidor local: sempre `/transcribe`, com o
        // campo `files`. Granite não recebe idioma; Nemotron recebe
        // `language=<código>` quando há idioma escolhido — e nunca `model`.
        val spec = SttRequestBuilders.localServerTranscription(
            engine = if (TranscriptionModelStore.nemotronActive()) {
                LocalServerEngine.NEMOTRON
            } else {
                LocalServerEngine.GRANITE
            },
            language = options.nemotron
        )
        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply {
                spec.multipartFields.forEach { field -> addFormDataPart(field.name, field.value) }
                preparedUploads.forEach { prepared ->
                    val fileBody = prepared.uploadFile.file.asRequestBody(prepared.uploadFile.mime.toMediaType())
                    addFormDataPart(
                        requireNotNull(spec.fileField) { "Contrato STT sem campo de arquivo." },
                        prepared.uploadFile.file.name,
                        timings?.let { acc -> UploadTimingBody(fileBody) { acc.recordUploadWritten(it) } } ?: fileBody
                    )
                }
            }
            .build()
        val request = buildPostRequest(spec, requestBody)

        val call = client.newCall(request)
        currentCalls.add(call)
        try {
            val requestStartedAt = SystemClock.elapsedRealtime()
            serverStartedAt?.compareAndSet(0L, requestStartedAt)
            timings?.recordRequestStarted(requestStartedAt)
            call.execute().use { response ->
                appendTerminal(terminalLines, "http ${response.code} ${response.message}")
                if (!response.isSuccessful) {
                    if (response.code == 500) throw ServerUnavailableException()
                    val body = response.body?.string().orEmpty().take(240)
                    throw IllegalStateException("servidor respondeu ${response.code}. $body")
                }
                val bodyText = response.body?.string().orEmpty()
                recordServerTiming(bodyText, timings, terminalLines)
                return parseGraniteTranscriptions(bodyText, preparedUploads, terminalLines)
            }
        } finally {
            serverFinishedAt?.let(::markServerFinished)
            currentCalls.remove(call)
        }
    }

    private fun parseGraniteTranscriptions(
        responseText: String,
        preparedUploads: List<PreparedUpload>,
        terminalLines: StringBuilder
    ): List<TranscriptionResult> {
        val parsed = SttResponseParsers.parseResponseItems(responseText)
        if (parsed.isEmpty()) {
            appendTerminal(terminalLines, responseText.take(600))
            throw IllegalStateException("resposta sem transcrição")
        }
        val uploadKeys = preparedUploads.map {
            SttResponseParsers.UploadKey(it.index, it.item.name, it.uploadFile.file.name)
        }
        return SttResponseParsers.matchTranscriptions(parsed, uploadKeys).map { matched ->
            if (matched.text.isNotBlank()) appendTerminalTranscription(terminalLines, matched.text)
            TranscriptionResult(matched.index, matched.itemName, matched.text, matched.timestampedText)
        }
    }

    private fun prepareUploadFile(
        mode: PrepareMode,
        inputFile: File,
        tempDir: File,
        index: Int,
        item: MediaItem,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder
    ): UploadFile {
        return when (mode) {
            PrepareMode.COMPACT -> prepareCompactUpload(inputFile, tempDir, index, item, startMs, durationMs, terminalLines)
            PrepareMode.ORIGINAL -> prepareOriginalUpload(inputFile, tempDir, index, item, startMs, durationMs, terminalLines)
            PrepareMode.READY -> {
                val fullFile = startMs <= 0L && durationMs >= item.durationMs - 10L
                if (fullFile && SttAudioProbe.isAlreadyReadyWav(inputFile, item.name) { appendTerminal(terminalLines, it) }) {
                    appendTerminal(terminalLines, "[${item.name}] conversão ignorada: WAV já está pronto para envio")
                    return UploadFile(inputFile, "audio/wav", "wav original 16 kHz mono PCM s16le")
                }
                val wavFile = File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}.wav")
                convertToReadyWav(inputFile, wavFile, item.name, startMs, durationMs, terminalLines)
                UploadFile(wavFile, "audio/wav", "wav 16 kHz mono PCM s16le")
            }
        }
    }

    /**
     * VAD is intentionally applied after the normal media preparation. This keeps the
     * existing compact/original/ready choices untouched when VAD is disabled and gives
     * every enabled VAD implementation the same PCM 16 kHz mono input.
     */
    private fun applySelectedVad(
        preparedUploadFile: UploadFile,
        sourceFile: File,
        tempDir: File,
        index: Int,
        item: MediaItem,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder,
        vadStats: VadRunStats,
        vadMode: LocalVad.Mode = selectedVadMode,
        vadLevel: Int = selectedVadLevel
    ): UploadFile {
        val mode = vadMode
        if (mode == LocalVad.Mode.NONE) return preparedUploadFile

        ensureNotCancelled()
        val startedAt = SystemClock.elapsedRealtime()
        runOnUiThread { status.text = "Filtrando voz com VAD..." }
        appendTerminal(terminalLines, "[${item.name}] VAD selecionado: ${mode.label}")
        appendTerminal(terminalLines, "[${item.name}] Agressividade VAD: $vadLevel")
        runOnUiThread { updateTerminalText(terminalLines) }

        val readyWav = if (preparedUploadFile.mime == "audio/wav" &&
            preparedUploadFile.file.name.lowercase(Locale.ROOT).endsWith(".wav") &&
            SttAudioProbe.isAlreadyReadyWav(preparedUploadFile.file, preparedUploadFile.file.name) { appendTerminal(terminalLines, it) }
        ) {
            preparedUploadFile.file
        } else {
            File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}_vad_input.wav").also { wav ->
                convertToReadyWav(sourceFile, wav, item.name, startMs, durationMs, terminalLines)
            }
        }
        val filteredWav = File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}_vad.wav")
        val (originalSamples, filteredSamples, segments, backend) = LocalVad.filter(
            this, readyWav, filteredWav, LocalVad.Selection(mode, vadLevel), ::ensureNotCancelled,
        )
        val reducedSamples = (originalSamples - filteredSamples).coerceAtLeast(0L)
        val reductionPercent = if (originalSamples > 0L) reducedSamples * 100.0 / originalSamples else 0.0
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        vadStats.record(readyWav.length(), filteredWav.length(), elapsed, originalSamples, filteredSamples)
        appendTerminal(
            terminalLines,
            "[${item.name}] VAD concluído: $segments segmentos; reduziu ${String.format(Locale.US, "%.2f", reducedSamples / 16000.0)}s " +
                "(${String.format(Locale.US, "%.1f", reductionPercent)}%); backend=$backend; tempo=${formatElapsedCompact(elapsed)}; " +
                "tamanho: ${readyWav.length()} bytes -> ${filteredWav.length()} bytes"
        )
        runOnUiThread { updateTerminalText(terminalLines) }
        return UploadFile(filteredWav, "audio/wav", "WAV 16 kHz mono PCM s16le filtrado por ${mode.label}")
    }

    private fun prepareOriginalUpload(
        inputFile: File,
        tempDir: File,
        index: Int,
        item: MediaItem,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder
    ): UploadFile {
        val fullFile = startMs <= 0L && durationMs >= item.durationMs - 10L
        val probe = SttAudioProbe.probe(inputFile)

        if (fullFile && !probe.hasVideo && !MediaTypeRules.isVideo(item.mime, item.name)) {
            appendTerminal(terminalLines, "[${item.name}] envio direto: áudio original sem conversão")
            return UploadFile(inputFile, MediaTypeRules.contentMimeForUpload(item.mime, item.name), "arquivo original")
        }

        val ext = "m4a"
        val extractedFile = File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}_extracted.$ext")

        appendTerminal(terminalLines, "[${item.name}] extraindo áudio original (m4a)...")
        val arguments = mutableListOf("-y")
        if (startMs > 0L) arguments.addAll(listOf("-ss", formatSeconds(startMs)))
        arguments.addAll(listOf("-i", inputFile.absolutePath))
        if (!fullFile) arguments.addAll(listOf("-t", formatSeconds(durationMs)))
        
        if (probe.codec.contains("aac") || probe.codec.contains("mp4a") || probe.codec.contains("alac")) {
            arguments.addAll(listOf("-vn", "-c:a", "copy"))
        } else {
            arguments.addAll(listOf("-vn", "-c:a", "aac", "-b:a", "256k"))
        }
        arguments.add(extractedFile.absolutePath)

        val session = FFmpegKit.executeWithArguments(arguments.toTypedArray())
        if (!ReturnCode.isSuccess(session.returnCode)) {
            appendTerminal(terminalLines, "[${item.name}] falha ao extrair áudio, usando conversão de segurança (FLAC)...")
            val flacFile = File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}_extracted.flac")
            val fallbackArgs = mutableListOf("-y")
            if (startMs > 0L) fallbackArgs.addAll(listOf("-ss", formatSeconds(startMs)))
            fallbackArgs.addAll(listOf("-i", inputFile.absolutePath))
            if (!fullFile) fallbackArgs.addAll(listOf("-t", formatSeconds(durationMs)))
            fallbackArgs.addAll(listOf("-vn", "-c:a", "flac", flacFile.absolutePath))
            
            val fallbackSession = FFmpegKit.executeWithArguments(fallbackArgs.toTypedArray())
            if (!ReturnCode.isSuccess(fallbackSession.returnCode)) {
                val tail = fallbackSession.allLogsAsString.orEmpty().takeLast(1000).replace("\n", "  ")
                throw IllegalStateException("falha ao extrair áudio FLAC. $tail")
            }
            return UploadFile(flacFile, "audio/flac", "áudio extraído (FLAC)")
        }

        return UploadFile(extractedFile, "audio/mp4", "áudio extraído original")
    }

    private fun prepareCompactUpload(
        inputFile: File,
        tempDir: File,
        index: Int,
        item: MediaItem,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder
    ): UploadFile {
        val fullFile = startMs <= 0L && durationMs >= item.durationMs - 10L
        if (fullFile && SttAudioProbe.isAlreadyCompact(inputFile, item.name) { appendTerminal(terminalLines, it) }) {
            val mime = "audio/ogg"
            appendTerminal(terminalLines, "[${item.name}] conversão ignorada: arquivo já está compacto")
            return UploadFile(inputFile, mime, "arquivo compacto original")
        }
        val oggFile = File(tempDir, "${index}_${TranscriptionReport.safeBaseName(item.name)}.ogg")
        convertToCompactOgg(inputFile, oggFile, item.name, startMs, durationMs, terminalLines)
        return UploadFile(oggFile, "audio/ogg", "ogg opus 16 kHz mono 32k")
    }

    private fun convertToCompactOgg(
        inputFile: File,
        outputFile: File,
        originalName: String,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder
    ) {
        val arguments = mutableListOf("-y")
        if (startMs > 0L) arguments.addAll(listOf("-ss", formatSeconds(startMs)))
        arguments.addAll(listOf("-i", inputFile.absolutePath))
        arguments.addAll(
            listOf(
                "-t", formatSeconds(durationMs),
                "-vn",
                "-map", "0:a:0",
                "-ac", "1",
                "-ar", "16000",
                "-c:a", "libopus",
                "-b:a", "32k",
                "-f", "ogg",
                outputFile.absolutePath
            )
        )
        appendTerminal(terminalLines, "# original: $originalName")
        appendTerminal(terminalLines, "ffmpeg ${arguments.joinToString(" ")}")
        runOnUiThread { updateTerminalText(terminalLines) }
        val session = executeFfmpegWithTerminal(arguments.toTypedArray(), terminalLines)
        if (!ReturnCode.isSuccess(session.returnCode) || !outputFile.exists() || outputFile.length() == 0L) {
            val tail = session.allLogsAsString.orEmpty().lines().takeLast(3).joinToString(" ")
            throw IllegalStateException("falha ao gerar áudio .ogg. ${tail.take(160)}")
        }
    }

    private fun convertToReadyWav(
        inputFile: File,
        outputFile: File,
        originalName: String,
        startMs: Long,
        durationMs: Long,
        terminalLines: StringBuilder
    ) {
        val arguments = mutableListOf("-y")
        if (startMs > 0L) arguments.addAll(listOf("-ss", formatSeconds(startMs)))
        arguments.addAll(listOf("-i", inputFile.absolutePath))
        arguments.addAll(
            listOf(
                "-t", formatSeconds(durationMs),
                "-vn",
                "-map", "0:a:0",
                "-ac", "1",
                "-ar", "16000",
                "-c:a", "pcm_s16le",
                "-f", "wav",
                outputFile.absolutePath
            )
        )
        appendTerminal(terminalLines, "# original: $originalName")
        appendTerminal(terminalLines, "ffmpeg ${arguments.joinToString(" ")}")
        runOnUiThread { updateTerminalText(terminalLines) }
        val session = executeFfmpegWithTerminal(arguments.toTypedArray(), terminalLines)
        if (!ReturnCode.isSuccess(session.returnCode) || !outputFile.exists() || outputFile.length() == 0L) {
            val tail = session.allLogsAsString.orEmpty().lines().takeLast(3).joinToString(" ")
            throw IllegalStateException("falha ao gerar áudio .wav. ${tail.take(160)}")
        }
    }

    private fun executeFfmpegWithTerminal(arguments: Array<String>, terminalLines: StringBuilder): FFmpegSession {
        val latch = CountDownLatch(1)
        val sessionRef = AtomicReference<FFmpegSession>()
        val session = FFmpegKit.executeWithArgumentsAsync(
            arguments,
            { completed ->
                sessionRef.set(completed)
                latch.countDown()
            },
            { log ->
                val text = log.message.orEmpty().trimEnd()
                if (text.isNotBlank()) {
                    appendTerminal(terminalLines, text)
                    runOnUiThread { updateTerminalText(terminalLines) }
                }
            },
            { statistics ->
                appendTerminal(terminalLines, "ffmpeg stats: time=${statistics.time} size=${statistics.size} speed=${statistics.speed}")
                runOnUiThread { updateTerminalText(terminalLines) }
            }
        )
        currentFfmpegSessionId = session.sessionId
        latch.await()
        currentFfmpegSessionId = null
        ensureNotCancelled()
        return sessionRef.get() ?: session
    }

    private fun cancelTranscription() {
        invalidateServerProbe()
        if (localLiveLoading || localLiveSession != null) {
            stopLiveMicTranscription(false)
            return
        }
        cancelRequested = true
        whiteLocalCancel.set(true)
        redRetryCancel.set(true)
        status.text = "Cancelando..."
        synchronized(currentCalls) {
            currentCalls.forEach { it.cancel() }
        }
        FFmpegKit.cancel()
    }

    private fun setProcessing(processing: Boolean) {
        isProcessing = processing
        updateTextEditorsLock()
        progress?.visibility = if (processing) View.VISIBLE else View.GONE
        buttonTranscribe?.isEnabled = true
        buttonTranscribe?.isClickable = true
        buttonTranscribe?.isFocusable = true
        buttonTranscribe?.alpha = 1f
        if (processing) {
            cancelRequested = false
            buttonTranscribe?.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
            buttonTranscribe?.setBackgroundResource(R.drawable.ffmpeg_outline_red_button_bg)
            buttonTranscribe?.contentDescription = "Cancelar"
        } else {
            currentCalls.clear()
            currentFfmpegSessionId = null
            buttonTranscribe?.setImageResource(R.drawable.ic_whisper_transcribe)
            buttonTranscribe?.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
            buttonTranscribe?.contentDescription = "Transcrever no servidor"
            updateTranscribeEnabled()
        }
        val notProcessing = !processing
        timeline?.isEnabled = notProcessing
        buttonVadMode?.isEnabled = notProcessing
        buttonVadLevel?.isEnabled = notProcessing
        checkboxOnlyConvert?.isEnabled = notProcessing
        checkboxOnlyVad?.isEnabled = notProcessing
        checkboxSendZip?.isEnabled = notProcessing
        buttonZipLevel?.isEnabled = notProcessing
        buttonCompactFiles?.isEnabled = notProcessing
        buttonReadyFiles?.isEnabled = notProcessing
        buttonOriginalFiles?.isEnabled = notProcessing
        buttonSelectOutputFolder?.isEnabled = notProcessing
        findViewById<View>(R.id.button_select_media)?.isEnabled = notProcessing
        batchModelsButton?.isEnabled = notProcessing
        buttonPlayPause?.isEnabled = notProcessing
        buttonSpeedDown?.isEnabled = notProcessing
        buttonSpeedUp?.isEnabled = notProcessing
        inputFrom?.isEnabled = notProcessing
        inputTo?.isEnabled = notProcessing
    }

    private fun updateTranscribeEnabled() {
        if (isProcessing) return
        if (!transcriptionMode) {
            buttonTranscribe?.visibility = View.GONE
            return
        }
        val batchReady = !transcriptionMode ||
            checkboxOnlyConvert?.isChecked == true ||
            checkboxOnlyVad?.isChecked == true ||
            currentSttState().batchIds.any { id ->
                availableBatchModels().any { it.routeId == id }
            }
        val enabled = selectedItems.isNotEmpty() &&
            selectedItems.all { MediaTypeRules.isSupportedMedia(it.mime, it.name) } &&
            selectedPrepareMode != null && batchReady &&
            (checkboxOnlyVad?.isChecked != true || selectedVadMode != LocalVad.Mode.NONE)
        buttonTranscribe?.visibility = if (selectedItems.isNotEmpty() && selectedItems.all { MediaTypeRules.isSupportedMedia(it.mime, it.name) }) {
            View.VISIBLE
        } else {
            View.GONE
        }
        buttonTranscribe?.alpha = if (enabled) 1f else 0.45f
        buttonTranscribe?.isClickable = enabled
        buttonTranscribe?.isFocusable = enabled
        refreshBatchProgressUi()
    }

    private fun togglePlayback() {
        val player = currentPlayer() ?: return
        if (player.isPlaying) {
            pausePreview()
            setPlaybackButtonPlaying(false)
            return
        }
        val tl = timeline ?: return
        val start = tl.getStartMs()
        val end = tl.getEndMs() ?: return
        val current = player.currentPosition.toLong()
        val playFrom = if (current < start || current >= end) start else current
        if (current != playFrom) {
            playWhenSeekCompletes = true
            seekPreview(playFrom)
            handler.postDelayed({
                if (playWhenSeekCompletes) {
                    playWhenSeekCompletes = false
                    startPreview()
                }
            }, 120L)
        } else {
            startPreview()
        }
        setPlaybackButtonPlaying(currentPlayer()?.isPlaying == true)
        syncPlaybackButtonSoon()
    }

    private fun startPreview() {
        applyPlaybackSpeed()
        currentPlayer()?.start()
        setPlaybackButtonPlaying(currentPlayer()?.isPlaying == true)
        syncPlaybackButtonSoon()
    }

    private fun pausePreview() {
        previewPlayer?.pause()
        audioPlayer?.pause()
    }

    private fun currentPlayer(): MediaPlayer? {
        return if (videoPreview?.visibility == View.VISIBLE) previewPlayer else audioPlayer
    }

    private fun setPlaybackButtonPlaying(isPlaying: Boolean) {
        buttonPlayPause?.setImageResource(if (isPlaying) R.drawable.ic_ffmpeg_pause else R.drawable.ic_ffmpeg_play)
        buttonPlayPause?.contentDescription = if (isPlaying) "Pausar" else "Reproduzir"
    }

    private fun syncPlaybackButtonSoon() {
        handler.postDelayed({
            setPlaybackButtonPlaying(currentPlayer()?.isPlaying == true)
        }, 180L)
    }

    private fun seekPreview(positionMs: Long) {
        val safePosition = positionMs.coerceIn(0L, durationMs).coerceAtMost(Int.MAX_VALUE.toLong())
        timeline?.setCurrent(safePosition)
        audioWaveform?.setCurrent(safePosition)
        currentTime?.text = formatTime(safePosition)
        val player = currentPlayer() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                player.seekTo(safePosition, MediaPlayer.SEEK_CLOSEST)
            } else {
                player.seekTo(safePosition.toInt())
            }
        } catch (e: Exception) {
            Log.w(TAG, "seek failed", e)
        }
    }

    private fun changePlaybackSpeed(direction: Int) {
        val currentIndex = speedSteps.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.01f }
        val safeIndex = if (currentIndex >= 0) currentIndex else speedSteps.indexOfFirst { it == 1f }
        playbackSpeed = speedSteps[(safeIndex + direction).coerceIn(0, speedSteps.lastIndex)]
        updateSpeedButton()
        applyPlaybackSpeed()
    }

    private fun applyPlaybackSpeed() {
        val player = currentPlayer() ?: return
        try {
            player.playbackParams = player.playbackParams.setSpeed(playbackSpeed)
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
        playbackSpeedLabel?.text = label
        buttonSpeedDown?.alpha = if (playbackSpeed <= speedSteps.first()) 0.35f else 1f
        buttonSpeedUp?.alpha = if (playbackSpeed >= speedSteps.last()) 0.35f else 1f
    }

    private fun applyPreviewTransform() {
        if (videoPreview?.width == 0 || videoPreview?.height == 0 || videoWidth <= 0 || videoHeight <= 0) return
        val frameWidth = videoPreview?.width?.toFloat() ?: 0f
        val frameHeight = videoPreview?.height?.toFloat() ?: 0f
        val centerX = frameWidth / 2f
        val centerY = frameHeight / 2f
        val fitScale = minOf(frameWidth / videoWidth.toFloat(), frameHeight / videoHeight.toFloat())
        val fittedWidth = videoWidth * fitScale
        val fittedHeight = videoHeight * fitScale
        val matrix = Matrix()
        matrix.postScale(fittedWidth / frameWidth, fittedHeight / frameHeight, centerX, centerY)
        videoPreview?.setTransform(matrix)
        videoPreview?.invalidate()
    }

    private fun timeFieldWatcher(update: (Long) -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingFields) return
                val value = parseTime(s?.toString().orEmpty()) ?: return
                update(value.coerceIn(0L, durationMs))
            }
        }
    }

    private fun updateTimeFields(startMs: Long, endMs: Long) {
        syncingFields = true
        inputFrom?.setText(formatTime(startMs))
        inputTo?.setText(formatTime(endMs))
        audioWaveform?.setRange(startMs, endMs)
        syncingFields = false
    }

    private fun saveTempOutputsToUri(treeUri: Uri) {
        val session = lastSession ?: return
        val root = DocumentFile.fromTreeUri(this, treeUri)
        if (root == null || !root.isDirectory) {
            Toast.makeText(this, "Pasta inválida.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val sessionDoc = root.createDirectory(session.dir.name) ?: root
            copyFileToDocument(session.txtFile, sessionDoc, "text/plain")
            copyFileToDocument(session.htmlFile, sessionDoc, "text/html")
            copyFileToDocument(session.logFile, sessionDoc, "text/plain")
            copyFileToDocument(session.terminalFile, sessionDoc, "text/plain")
            val transcriptionsDoc = sessionDoc.createDirectory("Transcricoes") ?: sessionDoc
            File(session.dir, "Transcricoes").listFiles()?.forEach { file ->
                copyFileToDocument(file, transcriptionsDoc, "text/plain")
            }
            listOf("Convertidos", "VAD").forEach { folderName ->
                val localDir = File(session.dir, folderName)
                if (localDir.isDirectory) {
                    val outputDoc = sessionDoc.createDirectory(folderName) ?: sessionDoc
                    localDir.listFiles()?.forEach { file ->
                        copyFileToDocument(file, outputDoc, contentResolver.getType(Uri.fromFile(file)) ?: "application/octet-stream")
                    }
                }
            }
            finalOutputDirUri = sessionDoc.uri
            buttonOutputFolder?.visibility = View.VISIBLE
            status.text = "Arquivos salvos em ${sessionDoc.name ?: "pasta selecionada"}"
        } catch (e: Throwable) {
            Log.e(TAG, "Save failed", e)
            Toast.makeText(this, "Não consegui salvar os arquivos.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyFileToDocument(file: File, dir: DocumentFile, mime: String) {
        copyFileToDocumentAs(file, dir, file.name, mime)
    }

    private fun copyFileToDocumentAs(file: File, dir: DocumentFile, targetName: String, mime: String) {
        val doc = dir.createFile(mime, targetName) ?: throw IllegalStateException("não consegui criar $targetName")
        contentResolver.openOutputStream(doc.uri)?.use { output ->
            file.inputStream().use { input -> input.copyTo(output) }
        } ?: throw IllegalStateException("não consegui escrever $targetName")
    }

    private fun showTranscriptShareMenu(anchor: View) {
        val session = lastSession
        PopupMenu(this, anchor).apply {
            menu.add("txt")
            menu.add("html")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "txt" -> shareTranscriptAsTextOrFile()
                    "html" -> {
                        if (session != null && session.htmlFile.exists()) {
                            shareFile(session.htmlFile, "text/html")
                        } else {
                            Toast.makeText(this@RemoteSttActivity, "Ainda não há HTML para compartilhar.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                true
            }
            show()
        }
    }

    private fun openOutputFile(file: File?, mime: String) {
        if (file == null || !file.exists()) return
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Não encontrei app para abrir o arquivo.", Toast.LENGTH_SHORT).show()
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
            try {
                startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            } catch (_: Exception) {
                Toast.makeText(this, "Não consegui abrir a pasta.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareFile(file: File, mime: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartilhar"))
    }

    private fun shareOutputText() {
        val text = currentShareableTranscriptText()
        if (text.isBlank()) {
            Toast.makeText(this, "Ainda não há texto para compartilhar.", Toast.LENGTH_SHORT).show()
            return
        }
        shareTextAsFile(text, "transcricao")
    }

    private fun shareTextAsFile(text: String, label: String) {
        val safeLabel = label.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifBlank { "texto" }
        val file = File(cacheDir, "sig_${safeLabel}_${System.currentTimeMillis()}.txt")
        try {
            file.writeText(text.trimEnd() + "\n", Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not prepare text file for sharing", e)
            Toast.makeText(this, "Não consegui preparar o arquivo de texto.", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartilhar transcrição"))
    }

    private fun shareTranscriptAsTextOrFile() {
        val session = lastSession
        if (session?.txtFile?.exists() == true) {
            shareFile(session.txtFile, "text/plain")
            return
        }
        shareOutputText()
    }

    private fun copyTranscriptToClipboard() {
        val text = liveTranscriptTextView.text?.toString()?.trim().orEmpty()
            .ifBlank { currentShareableTranscriptText() }
        copyTextToClipboard(text, "Transcrição")
    }

    private fun copyTextToClipboard(textView: TextView, label: String) {
        copyTextToClipboard(textView.text?.toString().orEmpty(), label)
    }

    private fun copyTextToClipboard(text: String, label: String) {
        val clean = text.trim()
        if (clean.isBlank()) {
            Toast.makeText(this, "Ainda não há texto para copiar.", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, clean))
        Toast.makeText(this, "Texto copiado.", Toast.LENGTH_SHORT).show()
    }

    private fun shareEditorText(target: TextView, label: String) {
        val text = target.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) {
            Toast.makeText(this, "Ainda não há texto para compartilhar.", Toast.LENGTH_SHORT).show()
            return
        }
        shareTextAsFile(text, label)
    }

    private fun clearTextWithConfirmation(target: EditText, label: String) {
        val clear = {
            target.setText("")
            if (target === liveTranscriptTextView) {
                timestampPlainTranscript = ""
                timestampedTranscript = ""
            }
        }
        if (target.text?.toString()?.trim().isNullOrBlank()) {
            clear()
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Deseja sobrescrever?")
            .setPositiveButton("Sim") { _, _ -> clear() }
            .setNegativeButton("Não", null)
            .show()
    }

    private fun recoverLastTranscription() {
        if (lastReceivedTranscription.isBlank() && refinementBackup == null) return
        val restore = {
            val original = refinementBackup
            if (original != null) {
                refinementBackup = null
                lastReceivedTranscription = original
                timestampedTranscript = ""
                wasDiarizationRequested = false
                status.text = "Transcrição anterior recuperada."
            }
            timestampPlainTranscript = lastReceivedTranscription
            renderTranscriptAccordingToTimestampSelection()
        }
        if (liveTranscriptTextView.text?.toString()?.trim().isNullOrBlank()) {
            restore()
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Deseja sobrescrever?")
            .setPositiveButton("Sim") { _, _ -> restore() }
            .setNegativeButton("Não", null)
            .show()
    }

    private fun storeReceivedTranscription(text: String, timestampedText: String = "") {
        val clean = text.trim()
        lastReceivedTranscription = if (timestampedText.isNotBlank()) timestampedText.trim() else clean
        timestampPlainTranscript = clean
        timestampedTranscript = timestampedText.trim()
        renderTranscriptAccordingToTimestampSelection()
    }

    private fun renderTranscriptAccordingToTimestampSelection() {
        val diarized = timestampedTranscript
        val plain = timestampPlainTranscript.ifBlank { lastReceivedTranscription }
        // Alternância instantânea: só mostra o texto por interlocutores quando a
        // requisição SOLICITOU diarização E a checkbox está marcada.
        val text = if (wasDiarizationRequested && checkboxLiveDiarize.isChecked && diarized.isNotBlank()) {
            diarized
        } else {
            plain
        }
        liveTranscriptTextView.setText(text)
        // Altura FIXA: nunca alternar minLines (0/5) — isso redimensiona a caixa
        // quando o texto chega. minLines fixo mantém a caixa estável sempre.
        liveTranscriptTextView.setMinLines(5)
        liveTranscriptTextView.visibility = View.VISIBLE
    }

    private fun plainTranscriptForRequests(): String {
        return liveTranscriptTextView.text?.toString()?.trim().orEmpty()
    }

    private fun updateTextEditorsLock() {
        if (!::liveTranscriptTextView.isInitialized) return
        val locked = recordingActive || liveTranscribing || liveFinalizing || isProcessing ||
            historyTaskState == AssistantTaskState.RUNNING ||
            namesTaskState == AssistantTaskState.RUNNING ||
            statementTaskState == AssistantTaskState.RUNNING
        listOfNotNull(liveTranscriptTextView, historyTextView, statementTextView).forEach { editor ->
            editor.isEnabled = !locked
            editor.isFocusableInTouchMode = !locked
            editor.isCursorVisible = !locked
        }
    }

    private fun pasteTranscriptFromClipboard() {
        pasteTextFromClipboard(liveTranscriptTextView, "Transcrição") { replaceLiveTranscript(it) }
    }

    private fun pasteTextFromClipboard(
        target: EditText,
        label: String,
        onReplaced: ((String) -> Unit)? = null
    ) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val pasted = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
        if (pasted.isBlank()) return
        val apply = {
            target.setText(pasted)
            target.setMinLines(5)
            onReplaced?.invoke(pasted)
        }
        if (target.text?.toString()?.isBlank() != false) {
            apply()
        } else {
            AlertDialog.Builder(this)
                .setMessage("Deseja sobrescrever?")
                .setPositiveButton("Sim") { _, _ -> apply() }
                .setNegativeButton("Não", null)
                .show()
        }
    }

    private fun setAssistantText(editor: EditText?, text: String, streaming: Boolean) {
        if (editor == null) return
        if (!streaming) {
            editor.setText(text.trim())
            return
        }
        val current = editor.text
        if (current != null && text.startsWith(current.toString())) {
            if (text.length > current.length) current.append(text, current.length, text.length)
        } else {
            editor.setText(text)
        }
    }

    private fun showHistoryText(text: String, streaming: Boolean = false) {
        setAssistantText(historyTextView, text, streaming)
        historyTextView?.setMinLines(0)
        historyTextView?.visibility = View.VISIBLE
        historyOutputContainer?.visibility = View.VISIBLE
        historyClipboardActions?.visibility = View.VISIBLE
        historyPostActions?.visibility = View.VISIBLE
    }

    private fun showStatementText(text: String, streaming: Boolean = false) {
        setAssistantText(statementTextView, text, streaming)
        statementTextView?.setMinLines(0)
        statementTextView?.visibility = View.VISIBLE
        statementOutputContainer?.visibility = View.VISIBLE
        statementClipboardActions?.visibility = View.VISIBLE
    }

    private fun clearAssistantOutputViews(showEditors: Boolean = true) {
        historyTextView?.setText("")
        historyTextView?.setMinLines(5)
        historyTextView?.visibility = if (showEditors) View.VISIBLE else View.GONE
        historyOutputContainer?.visibility = if (showEditors) View.VISIBLE else View.GONE
        historyClipboardActions?.visibility = if (showEditors) View.VISIBLE else View.GONE
        historyPostActions?.visibility = if (showEditors) View.VISIBLE else View.GONE
        statementTextView?.setText("")
        statementTextView?.setMinLines(5)
        statementTextView?.visibility = if (showEditors) View.VISIBLE else View.GONE
        statementOutputContainer?.visibility = if (showEditors) View.VISIBLE else View.GONE
        statementClipboardActions?.visibility = if (showEditors) View.VISIBLE else View.GONE
    }

    private fun prepareLiveTranscriptUi() {
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        assistantRequestGeneration += 1
        assistantNames = emptyList()
        historyTaskState = AssistantTaskState.IDLE
        namesTaskState = AssistantTaskState.IDLE
        statementTaskState = AssistantTaskState.IDLE
        historyElapsedMs = null
        namesElapsedMs = null
        statementElapsedMs = null
        historyRequestModel = null
        namesRequestModel = null
        statementRequestModel = null
        progressPhase = ProgressPhase.TRANSCRIPTION
        transcriptionTaskState = AssistantTaskState.IDLE
        refiningTaskState = AssistantTaskState.IDLE
        buttonPersonSelector?.text = "Partes"
        buttonHistory?.isEnabled = true
        buttonHistory?.alpha = 1f
        liveAiProgress.visibility = View.VISIBLE
        renderLiveProgress()
        livePostActions?.visibility = View.GONE
        clearAssistantOutputViews()
        liveTranscriptTextView.setText("")
        timestampPlainTranscript = ""
        timestampedTranscript = ""
        liveTranscriptTextView.setMinLines(5)
        liveTranscriptTextView.visibility = View.VISIBLE
        liveTranscriptClipboardActions?.visibility = View.VISIBLE
        outputFileName?.visibility = View.GONE
        outputActions?.visibility = View.GONE
        terminalText?.visibility = View.GONE
    }

    private fun prepareWhiteRecordingUi() {
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        assistantRequestGeneration += 1
        assistantNames = emptyList()
        buttonPersonSelector?.text = "Partes"
        historyTaskState = AssistantTaskState.IDLE
        namesTaskState = AssistantTaskState.IDLE
        statementTaskState = AssistantTaskState.IDLE
        historyElapsedMs = null
        namesElapsedMs = null
        statementElapsedMs = null
        historyRequestModel = null
        namesRequestModel = null
        statementRequestModel = null
        progressPhase = ProgressPhase.WHITE_RECORDING
        transcriptionTaskState = AssistantTaskState.RUNNING
        refiningTaskState = AssistantTaskState.IDLE
        liveTranscriptTextView.setText("")
        timestampPlainTranscript = ""
        timestampedTranscript = ""
        liveTranscriptTextView.setMinLines(5)
        liveTranscriptTextView.visibility = View.VISIBLE
        liveTranscriptClipboardActions?.visibility = View.VISIBLE
        batchSnapshotKey = ""
        applyToolModeVisibility()
        livePostActions?.visibility = View.GONE
        clearAssistantOutputViews()
        liveAiProgress.visibility = View.VISIBLE
        outputFileName?.visibility = View.GONE
        outputActions?.visibility = View.GONE
        terminalText?.visibility = View.GONE
        renderLiveProgress()
    }

    private fun hideLiveTranscriptUi() {
        liveTranscriptTextView.visibility = View.GONE
        liveTranscriptClipboardActions?.visibility = View.GONE
        liveAiProgress.visibility = View.GONE
        livePostActions?.visibility = View.GONE
        clearAssistantOutputViews()
    }

    /** Entrega trechos à UI sem espera artificial; mantém só a prévia mais recente na fila. */
    private fun assistantPreviewCallback(generation: Int, history: Boolean): (String) -> Unit {
        val lock = Any()
        var latest = ""
        var pending = false
        return { text ->
            val schedule = synchronized(lock) {
                latest = text
                if (pending) false else { pending = true; true }
            }
            if (schedule) handler.post {
                val snapshot = synchronized(lock) { pending = false; latest }
                val running = if (history) historyTaskState else statementTaskState
                if (generation == assistantRequestGeneration && !isFinishing && !isDestroyed &&
                    running == AssistantTaskState.RUNNING) {
                    if (history && historyRequestModel?.startsWith("servidor") == true) {
                        historyRequestModel = LocalTextModel.label(ModelServerStore.localModelId())
                    } else if (!history && statementRequestModel?.startsWith("servidor") == true) {
                        statementRequestModel = LocalTextModel.label(ModelServerStore.localModelId())
                    }
                    if (history) showHistoryText(snapshot, streaming = true)
                    else showStatementText(snapshot, streaming = true)
                    renderLiveProgress()
                }
            }
        }
    }

    /**
     * INT-41 — portão dos três caminhos de IA (Histórico, Oitiva e Partes).
     * Devolve true quando o texto atual da caixa não tem aviso e o fluxo segue
     * exatamente como hoje. Com aviso, mostra o diálogo e devolve false: só
     * "Gerar assim mesmo" chama [proceed]; "Conferir" só leva o cursor ao
     * primeiro trecho. Diálogo já aberto ignora novos toques, e a tela saindo
     * não abre nem envia nada.
     */
    private fun ensureTranscriptReviewed(
        request: AssistantReviewRequest,
        proceed: () -> Unit,
    ): Boolean {
        if (isFinishing || isDestroyed) return false
        if (assistantReviewDialog?.isShowing == true) return false
        val review = TranscriptReviewWarnings.review(liveTranscriptTextView.text?.toString().orEmpty())
        if (!review.needsReview) return true
        showAssistantReviewDialog(request, review, proceed)
        return false
    }

    private fun showAssistantReviewDialog(
        request: AssistantReviewRequest,
        review: TranscriptReviewWarnings.Review,
        proceed: () -> Unit,
    ) {
        if (isFinishing || isDestroyed) return
        if (assistantReviewDialog?.isShowing == true) return
        val token = ++assistantReviewToken
        assistantReviewRequest = request
        val dialog = AlertDialog.Builder(this)
            .setMessage(TranscriptReviewWarnings.message(review))
            .setPositiveButton("Gerar assim mesmo") { _, _ ->
                if (!consumeAssistantReview(token)) return@setPositiveButton
                proceed()
            }
            .setNegativeButton("Conferir") { _, _ ->
                if (!consumeAssistantReview(token)) return@setNegativeButton
                focusFirstTranscriptReview()
            }
            .setOnCancelListener { consumeAssistantReview(token) }
            .create()
        dialog.setOnDismissListener {
            if (assistantReviewDialog === dialog) assistantReviewDialog = null
            if (token == assistantReviewToken) {
                assistantReviewToken += 1
                assistantReviewRequest = null
            }
        }
        assistantReviewDialog = dialog
        dialog.show()
    }

    private fun consumeAssistantReview(token: Long): Boolean {
        if (isFinishing || isDestroyed) return false
        if (token != assistantReviewToken) return false
        assistantReviewToken += 1
        assistantReviewRequest = null
        return true
    }

    private fun focusFirstTranscriptReview() {
        if (isFinishing || isDestroyed) return
        val text = liveTranscriptTextView.text?.toString().orEmpty()
        val review = TranscriptReviewWarnings.review(text)
        if (!review.needsReview) return
        val offset = review.firstOffset.coerceIn(0, text.length)
        liveTranscriptTextView.requestFocus()
        liveTranscriptTextView.setSelection(offset)
        liveTranscriptTextView.bringPointIntoView(offset)
    }

    private fun restorePendingAssistantReview(state: Bundle?) {
        val saved = state?.getString(ASSISTANT_REVIEW_PENDING_KEY) ?: return
        val request = AssistantReviewRequest.entries.firstOrNull { it.name == saved } ?: return
        handler.post {
            if (isFinishing || isDestroyed) return@post
            val review = TranscriptReviewWarnings.review(liveTranscriptTextView.text?.toString().orEmpty())
            // Sem aviso no texto restaurado não há pergunta pendente: não envia nada.
            if (!review.needsReview) return@post
            showAssistantReviewDialog(request, review) { performAssistantReviewRequest(request) }
        }
    }

    private fun performAssistantReviewRequest(request: AssistantReviewRequest) {
        when (request) {
            AssistantReviewRequest.HISTORY -> requestHistoryAfterReview()
            AssistantReviewRequest.STATEMENT -> requestStatementAfterReview()
            AssistantReviewRequest.PARTS -> detectPartsFromCurrentHistoryAfterReview()
        }
    }

    private fun requestHistory() {
        if (!ensureTranscriptReviewed(AssistantReviewRequest.HISTORY) { requestHistoryAfterReview() }) return
        requestHistoryAfterReview()
    }

    private fun requestHistoryAfterReview() {
        beginOtherTaskProgress()
        val transcript = plainTranscriptForRequests()
        if (transcript.isBlank()) {
            Toast.makeText(this, "Ainda não há transcrição para processar.", Toast.LENGTH_SHORT).show()
            return
        }
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        val generation = ++assistantRequestGeneration
        val requestStartedAt = SystemClock.elapsedRealtime()
        progressPhase = ProgressPhase.ASSISTANT
        historyTaskState = AssistantTaskState.RUNNING
        namesTaskState = AssistantTaskState.IDLE
        statementTaskState = AssistantTaskState.IDLE
        historyElapsedMs = null
        namesElapsedMs = null
        statementElapsedMs = null
        namesRequestModel = null
        statementRequestModel = null
        val historyConfig = ModelServerStore.selectedConfig(TextModelPurpose.HISTORY)
        historyRequestModel = RequestModelLabel.from(historyConfig)
        assistantNames = emptyList()
        clearAssistantOutputViews()
        buttonHistory?.isEnabled = false
        buttonHistory?.alpha = 0.55f
        liveAiProgress.visibility = View.VISIBLE
        renderLiveProgress()
        updateTextEditorsLock()

        val call = TranscriptAssistantClient.requestHistory(
            client = client,
            serverConfig = historyConfig,
            transcript = transcript,
            historySystemPrompt = PromptTemplateStore.historySystemPrompt(),
            historyUserPrompt = PromptTemplateStore.historyUserPrompt(transcript),
            onPartial = assistantPreviewCallback(generation, history = true),
        ) { result ->
            runOnUiThread {
                if (generation != assistantRequestGeneration) return@runOnUiThread
                result.fold(
                    onSuccess = { history ->
                        historyElapsedMs = SystemClock.elapsedRealtime() - requestStartedAt
                        historyTaskState = AssistantTaskState.DONE
                        showHistoryText(history)
                        updateTextEditorsLock()
                    },
                    onFailure = {
                        historyElapsedMs = SystemClock.elapsedRealtime() - requestStartedAt
                        historyTaskState = AssistantTaskState.ERROR
                        Toast.makeText(
                            this,
                            it.message ?: "Não consegui gerar o histórico.",
                            Toast.LENGTH_LONG
                        ).show()
                        updateTextEditorsLock()
                    }
                )
                finishAssistantTaskIfReady()
            }
        }
        synchronized(assistantCalls) { assistantCalls.add(call) }
    }

    private fun requestStatement() {
        if (!ensureTranscriptReviewed(AssistantReviewRequest.STATEMENT) { requestStatementAfterReview() }) return
        requestStatementAfterReview()
    }

    private fun requestStatementAfterReview() {
        beginOtherTaskProgress()
        val material = historyTextView?.text?.toString()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: plainTranscriptForRequests()
        if (material.isBlank()) {
            Toast.makeText(this, "Ainda não há texto para redigir a oitiva.", Toast.LENGTH_SHORT).show()
            return
        }
        synchronized(assistantCalls) {
            assistantCalls.forEach { it.cancel() }
            assistantCalls.clear()
        }
        val generation = ++assistantRequestGeneration
        val requestStartedAt = SystemClock.elapsedRealtime()
        progressPhase = ProgressPhase.STATEMENT
        statementTaskState = AssistantTaskState.RUNNING
        statementElapsedMs = null
        val statementConfig = ModelServerStore.selectedConfig(TextModelPurpose.STATEMENT)
        statementRequestModel = RequestModelLabel.from(statementConfig)
        buttonStatement?.isEnabled = false
        buttonStatement?.alpha = 0.55f
        liveAiProgress.visibility = View.VISIBLE
        renderLiveProgress()
        updateTextEditorsLock()

        val call = TranscriptAssistantClient.requestStatement(
            client = client,
            serverConfig = statementConfig,
            material = material,
            statementSystemPrompt = PromptTemplateStore.statementSystemPrompt(),
            statementUserPrompt = PromptTemplateStore.statementUserPrompt(null, material),
            onPartial = assistantPreviewCallback(generation, history = false),
        ) { result ->
            runOnUiThread {
                if (generation != assistantRequestGeneration) return@runOnUiThread
                result.fold(
                    onSuccess = { statement ->
                        statementElapsedMs = SystemClock.elapsedRealtime() - requestStartedAt
                        statementTaskState = AssistantTaskState.DONE
                        showStatementText(statement)
                        updateTextEditorsLock()
                    },
                    onFailure = {
                        statementElapsedMs = SystemClock.elapsedRealtime() - requestStartedAt
                        statementTaskState = AssistantTaskState.ERROR
                        Toast.makeText(
                            this,
                            it.message ?: "Não consegui redigir a oitiva.",
                            Toast.LENGTH_LONG
                        ).show()
                        updateTextEditorsLock()
                    }
                )
                renderLiveProgress()
                buttonStatement?.isEnabled = true
                buttonStatement?.alpha = 1f
                synchronized(assistantCalls) { assistantCalls.clear() }
            }
        }
        synchronized(assistantCalls) { assistantCalls.add(call) }
    }

    private fun replaceLiveTranscript(text: String) {
        val clean = text.trim()
        if (clean != timestampPlainTranscript) {
            timestampPlainTranscript = clean
            timestampedTranscript = ""
        }
        liveTranscriptTextView.setText(clean)
        liveTranscriptTextView.setMinLines(5)
        synchronized(liveTranscriptText) {
            liveTranscriptText.clear()
            liveTranscriptText.append(clean)
            liveDraftText = ""
            rebuildLiveTranscriptDisplayLocked()
        }
        lastSession?.let { session ->
            runCatching {
                session.txtFile.writeText(clean + "\n", Charsets.UTF_8)
                session.htmlFile.writeText(buildLiveHtml(clean), Charsets.UTF_8)
                session.terminalFile.writeText(clean + "\n", Charsets.UTF_8)
            }
        }
    }

    private fun finishAssistantTaskIfReady() {
        renderLiveProgress()
        if (historyTaskState != AssistantTaskState.RUNNING) {
            buttonHistory?.isEnabled = true
            buttonHistory?.alpha = 1f
            synchronized(assistantCalls) { assistantCalls.clear() }
        }
    }

    private fun resetTranscriptionProgress() {
        progressPhase = ProgressPhase.TRANSCRIPTION
        transcriptionTaskState = AssistantTaskState.IDLE
        refiningTaskState = AssistantTaskState.IDLE
        setWhisperIndicator(null)
        renderLiveProgress()
    }

    /**
     * INT-4A §2.1 — o indicador do Whisper vale só para a sessão do Whisper.
     * Toda atribuição passa por aqui para manter a posse em sincronia.
     */
    private fun setWhisperIndicator(state: WhisperLiveIndicatorState?) {
        whisperIndicator = state
        whisperIndicatorOwnedByWhisper = state != null
    }

    /** INT-4A §2.1 — outra tarefa começou: limpa o indicador do Whisper. */
    private fun beginOtherTaskProgress() {
        setWhisperIndicator(WhisperIndicatorOwnership.afterOtherTaskStarts(whisperIndicator))
    }

    private fun renderLiveProgress() {
        // INT-4 §2.6 — no Whisper o indicador é o estado da fala/conclusão/
        // refazer (perto do texto), nunca o "Transcrevendo" genérico.
        // INT-4A §2.1 — só enquanto a tarefa dona ainda é a sessão do Whisper.
        WhisperIndicatorOwnership.visible(whisperIndicator, whisperIndicatorOwnedByWhisper)?.let { state ->
            val label = WhisperLiveIndicator.text(state)
            val spannable = SpannableString(label)
            val color = when (state) {
                WhisperLiveIndicatorState.RUNNING -> Color.WHITE
                WhisperLiveIndicatorState.CONCLUSION -> Color.rgb(255, 213, 79)
                WhisperLiveIndicatorState.RETRYING -> Color.rgb(255, 213, 79)
                WhisperLiveIndicatorState.DONE -> Color.rgb(94, 240, 142)
                WhisperLiveIndicatorState.CANCELLED -> Color.rgb(176, 190, 197)
                WhisperLiveIndicatorState.FAILED -> Color.rgb(255, 92, 92)
            }
            spannable.setSpan(
                ForegroundColorSpan(color), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            liveAiProgress.text = spannable
            return
        }
        val entries = when (progressPhase) {
            ProgressPhase.WHITE_RECORDING -> listOf(
                Triple("Gravando", transcriptionTaskState, null)
            )
            ProgressPhase.WHITE_TRANSCRIPTION -> listOf(
                Triple("Transcrevendo", transcriptionTaskState, null)
            )
            ProgressPhase.TRANSCRIPTION -> {
                val graniteNar = liveRemoteConfig?.name == TranscriptionModelStore.SERVER_NAME
                if (graniteNar) {
                    listOf(
                        Triple("Transcrevendo", transcriptionTaskState, null),
                        Triple("Refinando", refiningTaskState, null)
                    )
                } else {
                    listOf(Triple("Transcrevendo", transcriptionTaskState, null))
                }
            }
            ProgressPhase.ASSISTANT -> buildList {
                historyRequestModel?.let { model ->
                    add(Triple("Histórico requisitado - $model", historyTaskState, historyElapsedMs))
                }
                namesRequestModel?.let { model ->
                    if (namesTaskState != AssistantTaskState.IDLE) {
                        add(Triple("Partes requisitadas - $model", namesTaskState, namesElapsedMs))
                    }
                }
            }
            ProgressPhase.STATEMENT -> listOf(
                Triple(
                    "Oitiva requisitada - ${statementRequestModel ?: "modelo não identificado"}",
                    statementTaskState,
                    statementElapsedMs
                )
            )
        }
        val text = entries.joinToString("\n") { (label, state, elapsedMs) ->
            AssistantTaskProgress.line(label, state, formatRequestElapsed(elapsedMs))
        }
        val spannable = SpannableString(text)
        var start = 0
        entries.forEachIndexed { index, (_, state, _) ->
            val end = if (index == entries.lastIndex) text.length else text.indexOf('\n', start)
            val color = when (state) {
                AssistantTaskState.IDLE -> Color.rgb(145, 145, 145)
                AssistantTaskState.RUNNING -> Color.WHITE
                AssistantTaskState.DONE -> Color.rgb(94, 240, 142)
                AssistantTaskState.ERROR -> Color.rgb(255, 92, 92)
            }
            spannable.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            start = end + 1
        }
        liveAiProgress.text = spannable
    }

    private fun formatRequestElapsed(elapsedMs: Long?): String {
        if (elapsedMs == null) return ""
        return String.format(Locale.US, " (%.1fs)", elapsedMs / 1000.0)
    }

    private fun showPersonMenu() {
        val anchor = buttonPersonSelector ?: return
        PopupMenu(this, anchor).apply {
            assistantNames.forEach { menu.add(it) }
            menu.add("Detectar")
            setOnMenuItemClickListener {
                if (it.title.toString() == "Detectar") {
                    detectPartsFromCurrentHistory()
                } else {
                    buttonPersonSelector?.text = it.title
                }
                true
            }
            show()
        }
    }

    private fun detectPartsFromCurrentHistory() {
        val currentHistory = historyTextView?.text?.toString()?.trim().orEmpty()
        if (currentHistory.isNotBlank() &&
            !ensureTranscriptReviewed(AssistantReviewRequest.PARTS) { detectPartsFromCurrentHistoryAfterReview() }
        ) return
        detectPartsFromCurrentHistoryAfterReview()
    }

    private fun detectPartsFromCurrentHistoryAfterReview() {
        beginOtherTaskProgress()
        val history = historyTextView?.text?.toString()?.trim().orEmpty()
        if (history.isBlank()) {
            Toast.makeText(this, "Escreva ou gere um histórico antes de detectar as partes.", Toast.LENGTH_SHORT).show()
            return
        }
        val method = PartsExtractionSettings.selectedMethod(this)
        val partsConfig = PartsExtractionSettings.selectedConfig(this)
        namesTaskState = AssistantTaskState.RUNNING
        namesElapsedMs = null
        namesRequestModel = method
            .takeIf { it == PartsExtractionSettings.Method.AI }
            ?.let { RequestModelLabel.from(partsConfig) }
        assistantNames = emptyList()
        buttonPersonSelector?.text = "Partes"
        liveAiProgress.visibility = View.VISIBLE
        progressPhase = ProgressPhase.ASSISTANT
        renderLiveProgress()
        updateTextEditorsLock()
        val database = if (method == PartsExtractionSettings.Method.NAME_DATABASE) NameDatabaseStore.load(this) else emptySet()
        val call = TranscriptAssistantClient.requestNames(
            client,
            partsConfig,
            history,
            PromptTemplateStore.partsSystemPrompt(),
            PromptTemplateStore.partsUserPromptFromHistory(history),
            method,
            database
        ) { result, elapsed ->
            runOnUiThread {
                result.fold(
                    onSuccess = { names ->
                        assistantNames = names
                        namesTaskState = AssistantTaskState.DONE
                        namesElapsedMs = elapsed
                        buttonPersonSelector?.text = names.firstOrNull() ?: "Partes"
                    },
                    onFailure = {
                        namesTaskState = AssistantTaskState.ERROR
                        namesElapsedMs = elapsed
                        Toast.makeText(this, it.message ?: "Não consegui identificar as partes.", Toast.LENGTH_LONG).show()
                    }
                )
                renderLiveProgress()
                updateTextEditorsLock()
            }
        }
        call?.let { synchronized(assistantCalls) { assistantCalls.add(it) } }
    }

    private fun clearOutputResult() {
        outputItems.clear()
        zipFile = null
        tempOutputFiles.clear()
        lastSession = null
        lastTranscriptionResults = emptyList()
        finalOutputDirUri = null
        outputFileName?.visibility = View.GONE
        outputActions?.visibility = View.GONE
        buttonOutputFolder?.visibility = View.GONE
    }

    private fun writeFailureFiles(sessionDir: File, terminalLines: StringBuilder, logLines: StringBuilder, message: String) {
        // Correlação reader-safe (F5): run id + transcriptId + provedor quando
        // disponíveis; nenhum segredo nem corpo de áudio entra aqui.
        val correlation = buildMap {
            assemblyaiRunId?.let { put("run_id", it) }
            assemblyaiLastTranscriptId?.let { put("transcript_id", it) }
            if (assemblyaiRunId != null || assemblyaiLastTranscriptId != null) {
                put("provider", "AssemblyAI")
            }
        }
        val warnings = AssemblyAiAsyncFlow.writeDiagnostics(
            sessionDir = sessionDir,
            correlation = correlation,
            terminalSnapshot = snapshotText(terminalLines),
            logSnapshot = logLines.toString(),
            message = message,
        )
        // A falha de persistência do diagnóstico é OBSERVÁVEL (não mascarada).
        for (warning in warnings) {
            appendTerminal(logLines, "Aviso: $warning")
            runOnUiThread { updateTerminalText(logLines) }
        }
    }

    private fun writeLiveFailureDiagnostics(category: String) {
        val context = liveDiagnosticContext ?: return
        val sessionDir = synchronized(liveDiagnosticLock) {
            liveDiagnosticDir ?: runCatching { createSessionDir() }
                .getOrNull()
                ?.also { liveDiagnosticDir = it }
        }
        if (sessionDir == null) {
            Log.w(TAG, "não consegui criar a pasta de diagnóstico live")
            return
        }
        val safeCategory = category.replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
        val warnings = AssemblyAiAsyncFlow.writeDiagnostics(
            sessionDir = sessionDir,
            correlation = context.correlation(),
            terminalSnapshot = context.correlationText(),
            logSnapshot = "outcome=failure\nfailure_category=$safeCategory",
            message = "outcome=failure",
        )
        warnings.forEach { warning -> Log.w(TAG, warning) }
    }

    private fun appendTerminal(builder: StringBuilder, line: String) {
        synchronized(builder) {
            builder.append(line).append('\n')
            val lines = builder.lines()
            if (lines.size > 1200) {
                builder.clear()
                builder.append(lines.takeLast(1000).joinToString("\n")).append('\n')
            }
        }
    }

    private fun newTerminalSession(header: String): StringBuilder {
        val existing = terminalText?.text?.toString()?.trimEnd().orEmpty()
        return StringBuilder().apply {
            if (existing.isNotBlank()) {
                append(existing).append("\n\n")
            }
            append("============================================================\n")
            append(header).append('\n')
            append("============================================================\n")
        }
    }

    private fun markServerFinished(serverFinishedAt: AtomicLong) {
        val now = SystemClock.elapsedRealtime()
        while (true) {
            val previous = serverFinishedAt.get()
            if (now <= previous || serverFinishedAt.compareAndSet(previous, now)) return
        }
    }

    private fun calculateServerElapsedMs(serverStartedAt: AtomicLong, serverFinishedAt: AtomicLong): Long {
        val started = serverStartedAt.get()
        val finished = serverFinishedAt.get()
        return if (started > 0L && finished >= started) finished - started else 0L
    }

    /**
     * Corpo de requisição que avisa quando o arquivo terminou de ser entregue
     * ao socket — é o FIM DO UPLOAD. A resposta pode demorar mais (o servidor
     * segue processando), mas o custo de rede do envio acaba aqui, e assim ele
     * é MEDIDO em vez de estimado por subtração.
     */
    private class UploadTimingBody(
        private val delegate: RequestBody,
        private val onWritten: (Long) -> Unit
    ) : RequestBody() {
        override fun contentType() = delegate.contentType()

        override fun contentLength() = delegate.contentLength()

        override fun isOneShot() = delegate.isOneShot()

        override fun writeTo(sink: BufferedSink) {
            delegate.writeTo(sink)
            sink.flush()
            onWritten(SystemClock.elapsedRealtime())
        }
    }

    /**
     * Guarda os tempos que o servidor reporta na resposta (quando os informa) e
     * deixa o número visível no terminal. É a medida DELE: pode ultrapassar a
     * janela do cliente quando há fila/paralelismo no servidor.
     */
    private fun recordServerTiming(
        responseText: String,
        timings: MutableTranscriptionRunTimings?,
        terminalLines: StringBuilder
    ) {
        val accumulator = timings ?: return
        val timing = SttResponseParsers.parseServerTiming(responseText) ?: return
        accumulator.recordServerTiming(timing)
        val filesNote = if (timing.files > 0) " (${timing.files} arquivo(s))" else ""
        appendTerminal(terminalLines, "servidor: ${formatSeconds(timing.processingSeconds)}s de processamento$filesNote")
    }

    private fun appendTerminalTranscription(builder: StringBuilder, text: String) {
        appendTerminal(builder, "$TRANSCRIPTION_START$text$TRANSCRIPTION_END")
    }

    private fun appendTerminalAudioInfo(builder: StringBuilder, text: String) {
        appendTerminal(builder, "$AUDIO_INFO_START$text$AUDIO_INFO_END")
    }

    private fun updateTerminalText(builder: StringBuilder) {
        val rawText = synchronized(builder) { builder.toString() }
        terminalText?.text = renderTerminalText(rawText.ifBlank { "$ granite-speech --aguardando arquivo" })
        terminalText?.post {
            val tt = terminalText ?: return@post
            val layout = tt.layout ?: return@post
            val scrollAmount = layout.getLineTop(tt.lineCount) - tt.height + tt.totalPaddingTop + tt.totalPaddingBottom
            tt.scrollTo(0, scrollAmount.coerceAtLeast(0))
        }
    }

    private fun updateLiveTerminalText() {
        val text = synchronized(liveTranscriptText) {
            buildString {
                val committed = liveTranscriptText.toString().trim()
                val draft = liveDraftText.trim()
                if (committed.isNotBlank()) append(committed)
                if (draft.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(draft)
                }
            }.trim()
        }
        liveTranscriptTextView.visibility = View.VISIBLE
        liveTranscriptClipboardActions?.visibility = View.VISIBLE
        liveTranscriptTextView.setText(text)
        liveTranscriptTextView.post {
            val layout = liveTranscriptTextView.layout ?: return@post
            val scrollAmount = layout.getLineTop(liveTranscriptTextView.lineCount) -
                liveTranscriptTextView.height +
                liveTranscriptTextView.totalPaddingTop +
                liveTranscriptTextView.totalPaddingBottom
            liveTranscriptTextView.scrollTo(0, scrollAmount.coerceAtLeast(0))
        }
    }

    private fun currentShareableTranscriptText(): String {
        if (::liveTranscriptTextView.isInitialized && liveTranscriptTextView.visibility == View.VISIBLE) {
            liveTranscriptTextView.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val liveText = synchronized(liveTranscriptText) {
            buildString {
                val committed = liveTranscriptText.toString().trim()
                val draft = liveDraftText.trim()
                if (committed.isNotBlank()) append(committed)
                if (draft.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(draft)
                }
            }.trim()
        }
        if (liveText.isNotBlank()) return liveText
        return lastSession?.txtFile
            ?.takeIf { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?.trim()
            .orEmpty()
    }

    private fun renderTerminalText(rawText: String): SpannableString {
        val clean = StringBuilder()
        val ranges = mutableListOf<Pair<IntRange, Int>>()
        var index = 0
        while (index < rawText.length) {
            val transcriptionStart = rawText.indexOf(TRANSCRIPTION_START, index)
            val audioInfoStart = rawText.indexOf(AUDIO_INFO_START, index)
            val nextStart = listOf(transcriptionStart, audioInfoStart).filter { it >= 0 }.minOrNull() ?: -1
            if (nextStart < 0) {
                clean.append(rawText.substring(index))
                break
            }
            clean.append(rawText.substring(index, nextStart))
            val textStart = clean.length
            val isAudioInfo = nextStart == audioInfoStart
            val startMarker = if (isAudioInfo) AUDIO_INFO_START else TRANSCRIPTION_START
            val endMarker = if (isAudioInfo) AUDIO_INFO_END else TRANSCRIPTION_END
            val color = if (isAudioInfo) Color.rgb(255, 216, 86) else Color.rgb(88, 255, 150)
            val contentStart = nextStart + startMarker.length
            val end = rawText.indexOf(endMarker, contentStart)
            if (end < 0) {
                clean.append(rawText.substring(contentStart))
                ranges += (textStart until clean.length) to color
                break
            }
            clean.append(rawText.substring(contentStart, end))
            ranges += (textStart until clean.length) to color
            index = end + endMarker.length
        }
        val spannable = SpannableString(clean.toString())
        ranges.forEach { (range, color) ->
            if (!range.isEmpty()) {
                spannable.setSpan(
                    ForegroundColorSpan(color),
                    range.first,
                    range.last + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return spannable
    }

    private fun snapshotText(builder: StringBuilder): String {
        return synchronized(builder) {
            builder.toString()
                .replace(TRANSCRIPTION_START, "")
                .replace(TRANSCRIPTION_END, "")
                .replace(AUDIO_INFO_START, "")
                .replace(AUDIO_INFO_END, "")
        }
    }

    private fun buildReport(
        fileCount: Int,
        totalAudioSeconds: Double,
        totalSentBytes: Long,
        timings: TranscriptionRunTimings,
        mode: PrepareMode,
        vadStats: VadRunStats
    ): String {
        // Estatísticas finais iguais às do SIG Windows (item 13): bloco entre
        // separadores com Total de arquivos/Total áudio/Tamanho total e as
        // eficiências. Com VAD, o total de áudio é o PÓS-filtro e a linha
        // mostra o antes -> depois ("Total áudio: 12m15s (VAD -> 10m40s)").
        val vad = vadStats.snapshot()
        val filteredSeconds = vad?.filteredSeconds?.takeIf { it > 0.0 }
        val audioSeconds = filteredSeconds ?: totalAudioSeconds
        val lines = mutableListOf(
            "Servidor: ${liveRemoteConfig?.url.orEmpty()}",
            "Formato enviado: ${mode.reportLabel}"
        )
        lines += BatchStatsFormat.totalsLines(
            fileCount = fileCount,
            audioSeconds = audioSeconds,
            sentBytes = totalSentBytes,
            audioBeforeVadSeconds = filteredSeconds?.let { totalAudioSeconds }
        )
        lines += timings.reportLines(audioSeconds)
        lines += BatchStatsFormat.SEPARATOR
        vad?.let { summary ->
            lines += "VAD: ${selectedVadMode.label}, nível $selectedVadLevel (${summary.files} arquivo(s))"
            lines += "Tempo de filtragem VAD: ${BatchStatsFormat.durationMs(summary.elapsedMs)}"
            lines += "Tamanho antes do VAD: ${summary.beforeBytes} bytes"
            lines += "Tamanho após o VAD: ${summary.afterBytes} bytes"
            // O servidor informa o áudio que efetivamente processou (pós-VAD).
            timings.serverAudioMs?.let {
                lines += "Áudio efetivamente processado no servidor: ${formatSeconds(it)}s"
            }
        }
        return lines.joinToString("\n")
    }

    private fun buildLiveHtml(text: String): String {
        return """
            <!doctype html>
            <html lang="pt-BR">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Transcrição ao vivo</title>
              <style>
                body { font-family: sans-serif; margin: 24px; color: #111; background: #f6f6f6; }
                h1 { margin: 0 0 16px; font-size: 22px; }
                .box {
                  border: 1px solid #bbb;
                  background: #fff;
                  padding: 16px;
                  line-height: 1.45;
                  white-space: pre-wrap;
                  overflow-wrap: anywhere;
                }
              </style>
            </head>
            <body>
              <h1>Transcrição ao vivo</h1>
              <div class="box">${TranscriptionReport.escapeHtml(text)}</div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildTranscriptionsText(results: List<TranscriptionResult>): String {
        val builder = StringBuilder()
        results.forEach { result ->
            TranscriptionReport.appendTranscriptionHeader(builder, result.fileName)
            builder.append(result.text.trim()).append('\n')
            TranscriptionReport.appendTranscriptionSeparator(builder)
        }
        return builder.toString()
    }

    private fun buildTranscriptDisplayText(results: List<TranscriptionResult>): String {
        return if (results.size == 1) {
            results.firstOrNull()?.text.orEmpty().trim()
        } else {
            buildTranscriptionsText(results).trim()
        }
    }

    private fun buildTimestampedDisplayText(results: List<TranscriptionResult>): String {
        if (results.isEmpty() || results.any { it.timestampedText.isBlank() }) return ""
        return if (results.size == 1) {
            results.first().timestampedText.trim()
        } else {
            buildString {
                results.forEach { result ->
                    TranscriptionReport.appendTranscriptionHeader(this, result.fileName)
                    append(result.timestampedText.trim()).append('\n')
                    TranscriptionReport.appendTranscriptionSeparator(this)
                }
            }.trim()
        }
    }

    private fun createSessionDir(): File {
        val publicRoot = File(File(Environment.getExternalStorageDirectory(), "SIG"), "Granite Speech")
        val appSpecificRoot = File(getExternalFilesDir(null) ?: filesDir, "Granite Speech")
        val preferredRoot = SttOutputStorage.chooseRoot(
            publicRoot = publicRoot,
            appSpecificRoot = appSpecificRoot,
            publicStorageAvailable = hasPublicStorageAccess(),
            packageName = packageName
        )
        val candidates = if (preferredRoot == publicRoot) {
            listOf(publicRoot, appSpecificRoot)
        } else {
            listOf(appSpecificRoot)
        }
        val root = candidates.firstOrNull { SttOutputStorage.ensureDirectory(it) }
            ?: throw IllegalStateException("não consegui preparar o armazenamento da sessão")
        val stamp = SimpleDateFormat("yyyy-MM-dd 'as' HH'h'mm", Locale.US).format(Date())
        var candidate = File(root, stamp)
        var suffix = 2
        while (candidate.exists()) {
            candidate = File(root, "${stamp}_$suffix")
            suffix++
        }
        if (!candidate.mkdirs()) throw IllegalStateException("não consegui criar a pasta da sessão")
        return candidate
    }

    private fun hasPublicStorageAccess(): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            else -> true
        }
    }

    private fun copyUriToCache(uri: Uri, displayName: String): File {
        val extension = displayName.substringAfterLast('.', "tmp")
        val inputFile = File(cacheDir, "server_input_${System.currentTimeMillis()}.$extension")
        if (uri.scheme == "file") {
            val source = File(uri.path ?: "")
            if (source.exists()) {
                source.copyTo(inputFile, overwrite = true)
                return inputFile
            }
        }
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(inputFile).use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("não consegui ler $displayName")
        return inputFile
    }

    private fun releasePreviewPlayers() {
        releasePreviewPlayer()
        releaseAudioPlayer()
    }

    private fun releasePreviewPlayer() {
        previewPlayer?.release()
        previewPlayer = null
    }

    private fun releaseAudioPlayer() {
        audioPlayer?.release()
        audioPlayer = null
    }

    private fun takeReadPermission(uri: Uri, flags: Int) {
        try {
            contentResolver.takePersistableUriPermission(uri, flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    private fun takeTreePermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        }
    }

    private fun readDuration(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1L
        } catch (_: Exception) {
            1L
        } finally {
            retriever.release()
        }
    }

    private fun readDurationFromFile(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1L
        } catch (_: Exception) {
            1L
        } finally {
            retriever.release()
        }
    }

    private fun parseTime(value: String): Long? {
        val parts = value.trim().split(":")
        if (parts.isEmpty() || parts.size > 3) return null
        val seconds = parts.lastOrNull()?.replace(",", ".")?.toDoubleOrNull() ?: return null
        val minutes = parts.getOrNull(parts.size - 2)?.toLongOrNull() ?: 0L
        val hours = parts.getOrNull(parts.size - 3)?.toLongOrNull() ?: 0L
        return ((hours * 3600 + minutes * 60) * 1000 + seconds * 1000).toLong()
    }

    private fun formatTime(milliseconds: Long): String {
        val safeMilliseconds = milliseconds.coerceAtLeast(0L)
        val totalSeconds = safeMilliseconds / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        val millis = safeMilliseconds % 1000
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
    }

    private fun formatSeconds(milliseconds: Long): String {
        return String.format(Locale.US, "%.3f", milliseconds / 1000.0)
    }

    private fun formatSeconds(seconds: Double): String {
        return String.format(Locale.US, "%.1f", seconds)
    }

    private fun formatElapsedCompact(elapsedMs: Long): String {
        val totalSeconds = elapsedMs / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val milliseconds = elapsedMs % 1000
        return String.format(Locale.US, "%02d:%02d.%03d", minutes, seconds, milliseconds)
    }

    private fun ensureNotCancelled() {
        if (cancelRequested) throw CancellationException()
    }

    private class CancellationException : Exception()

    private class ServerUnavailableException : Exception("O servidor está indisponível")

    private data class MediaItem(
        val uri: Uri,
        val name: String,
        val mime: String,
        val durationMs: Long
    )

    private data class TranscriptionResult(
        val index: Int,
        val fileName: String,
        val text: String,
        val timestampedText: String = ""
    )

    private data class OutputSession(
        val dir: File,
        val txtFile: File,
        val htmlFile: File,
        val logFile: File,
        val terminalFile: File
    )

    private data class OutputItem(
        val uri: Uri,
        val name: String,
        val mime: String
    )

    private data class UploadFile(
        val file: File,
        val mime: String,
        val label: String
    )

    private data class ServerEntry(
        val ip: String,
        val name: String
    )

    private data class PreparedUpload(
        val index: Int,
        val item: MediaItem,
        val uploadFile: UploadFile,
        val durationMs: Long,
        val originalAudioInfo: String,
        val sentAudioInfo: String
    )

    private data class VadRunSnapshot(
        val files: Int,
        val beforeBytes: Long,
        val afterBytes: Long,
        val elapsedMs: Long,
        // Durações do filtro a partir das amostras (WAV 16 kHz mono): alimentam
        // o "Total áudio (VAD -> ...)" e o "VAD — voz detectada" das estatísticas.
        val originalMs: Long = 0L,
        val filteredMs: Long = 0L
    ) {
        val originalSeconds: Double get() = originalMs / 1000.0
        val filteredSeconds: Double get() = filteredMs / 1000.0
    }

    private class VadRunStats {
        private var files = 0
        private var beforeBytes = 0L
        private var afterBytes = 0L
        private var elapsedMs = 0L
        private var originalMs = 0L
        private var filteredMs = 0L

        @Synchronized
        fun record(
            before: Long,
            after: Long,
            elapsed: Long,
            originalSamples: Long = 0L,
            filteredSamples: Long = 0L
        ) {
            files++
            beforeBytes += before
            afterBytes += after
            elapsedMs += elapsed
            originalMs += originalSamples * 1000L / 16_000L
            filteredMs += filteredSamples * 1000L / 16_000L
        }

        @Synchronized
        fun snapshot(): VadRunSnapshot? {
            return if (files == 0) {
                null
            } else {
                VadRunSnapshot(files, beforeBytes, afterBytes, elapsedMs, originalMs, filteredMs)
            }
        }
    }

    private data class RemoteSttDraft(
        val items: List<MediaItem>,
        val prepareMode: PrepareMode?,
        val transcript: String,
        val history: String,
        val statement: String,
        val terminal: String,
        val status: String,
        val lastTranscription: String,
        val refinementBackup: String?,
        val personNames: List<String>,
        val selectedPerson: String,
        val interval: String,
        val liveLanguage: LiveLanguage,
        val diarize: Boolean,
        val fromTime: String,
        val toTime: String,
        val outputFolderUri: Uri?
    )

    private enum class PrepareMode(
        val label: String,
        val reportLabel: String
    ) {
        COMPACT("Enviar compactado", "ogg opus 16 kHz mono 32k"),
        ORIGINAL("Enviar como está", "arquivo original, sem conversão local"),
        READY("Arquivos prontos", "wav 16 kHz mono PCM s16le")
    }

    private enum class LiveLanguage(
        val serverCode: String,
        val label: String,
        val shortLabel: String
    ) {
        PT("pt", "pt", "pt"),
        EN("en", "en", "en"),
        ES("es", "es", "es")
    }

    private enum class AudioPermissionAction {
        NONE,
        RECORD_FILE,
        LIVE_TEST
    }

    private enum class ProgressPhase {
        WHITE_RECORDING,
        WHITE_TRANSCRIPTION,
        TRANSCRIPTION,
        ASSISTANT,
        STATEMENT
    }

    private enum class GrokConnectionState(val label: String) {
        CONNECTING("Conectando"),
        CONNECTED("Conectado"),
        RECONNECTING("Reconectando"),
        FAILED("Falhou"),
        DISCONNECTED("Desconectado")
    }

    private enum class GrokConnectionEvent(val state: GrokConnectionState) {
        CONNECTING(GrokConnectionState.CONNECTING),
        CONNECTED(GrokConnectionState.CONNECTED),
        RECONNECTING(GrokConnectionState.RECONNECTING),
        RECONNECTED(GrokConnectionState.CONNECTED),
        RECONNECT_FAILED(GrokConnectionState.FAILED),
        AUDIO_LOST(GrokConnectionState.RECONNECTING),
        DISCONNECTED(GrokConnectionState.DISCONNECTED)
    }

    private class PcmRingBuffer(private val capacity: Int) {
        private val bytes = ByteArray(capacity)
        private var start = 0
        private var size = 0

        fun clear() {
            start = 0
            size = 0
        }

        fun append(source: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            if (length >= capacity) {
                System.arraycopy(source, offset + length - capacity, bytes, 0, capacity)
                start = 0
                size = capacity
                return
            }
            val overflow = (size + length - capacity).coerceAtLeast(0)
            if (overflow > 0) {
                start = (start + overflow) % capacity
                size -= overflow
            }
            var writeAt = (start + size) % capacity
            var remaining = length
            var sourceAt = offset
            while (remaining > 0) {
                val copyLength = minOf(remaining, capacity - writeAt)
                System.arraycopy(source, sourceAt, bytes, writeAt, copyLength)
                writeAt = (writeAt + copyLength) % capacity
                sourceAt += copyLength
                remaining -= copyLength
                size += copyLength
            }
        }

        fun snapshot(): ByteArray {
            val result = ByteArray(size)
            if (size == 0) return result
            val firstLength = minOf(size, capacity - start)
            System.arraycopy(bytes, start, result, 0, firstLength)
            if (firstLength < size) {
                System.arraycopy(bytes, 0, result, firstLength, size - firstLength)
            }
            return result
        }
    }

    private fun grokWebSocketChunkMillis(): Int = grokLiveAudioFlow.chunkMillis(GrokApiSettings.grokChunkMillis())

    private fun grokWebSocketChunkBytes(): Int =
        (LIVE_SAMPLE_RATE * 2L * grokWebSocketChunkMillis() / 1000L).toInt().coerceAtLeast(640)

    companion object {
        /** Id do item "Não" (desligado) no menu de perfis de keywords. */
        private const val KEYWORDS_OFF_MENU_ID = 0

        const val EXTRA_MODE = "remote_stt_mode"
        const val MODE_TRANSCRIPTION = "transcription"
        const val MODE_OCCURRENCE = "occurrence"

        // Draft separado POR MODO: a caixa de texto da Transcrição e da
        // Ocorrência são independentes (o texto digitado numa não vaza para a outra).
        // Acesso protegido por synchronized (o mapa é estático e compartilhado).
        private val inMemoryDrafts = mutableMapOf<String, RemoteSttDraft>()

        private const val REQUEST_PICK_MEDIA = 7201
        private const val REQUEST_PICK_FOLDER = 7202
        private const val REQUEST_CHOOSE_PRE_OUTPUT_DIR = 7203
        private const val REQUEST_CHOOSE_OUTPUT_DIR = 7204
        private const val REQUEST_SAVE_RECORDING_DIR = 7205
        private const val REQUEST_RECORD_AUDIO_PERMISSION = 7206
        private const val DEFAULT_SERVER_IP = ServiceEndpoints.GRANITE_HOST
        private const val DEFAULT_SERVER_NAME = "servidor (granite-speech-4.1-2b-nar)"
        private const val SERVER_PORT = ServiceEndpoints.GRANITE_STT_PORT
        private const val LIVE_UPLOAD_WORKERS = 1
        private const val LIVE_SAMPLE_RATE = 16_000
        private const val DEFAULT_LIVE_DRAFT_INTERVAL_MILLIS = 1000
        /** INT-36 §2.5 — espera máxima pelo dreno do AudioRecord no Parar (fora da thread principal). */
        private const val LIVE_SERVER_STOP_DRAIN_TIMEOUT_MS = 500L
        /** INT-37 — prazo da porta Silero depois de resposta vazia; estourou = dúvida (avisa). */
        private const val LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS = 4_000L
        /** INT-40 — status final quando o detector disse "sem fala" em trecho com texto. */
        private const val LIVE_SERVER_SPEECH_MARKED_STATUS =
            "Há trecho(s) para conferir: o app não detectou fala em parte do áudio transcrito."
        /** INT-36 §2.6 — aviso na tela depois de dois definitivos seguidos sem conexão. */
        private const val LIVE_SERVER_CONNECTION_WARNING =
            "Sem conexão com o servidor: trechos seguidos ficaram sem transcrição. A gravação continua."
        /** INT-36 §2.4 — a conclusão avisa que o microfone falhou. */
        private const val LIVE_SERVER_MIC_FAILED_STATUS =
            "O microfone falhou; a transcrição foi concluída com o áudio já gravado."
        private const val LIVE_SERVER_MIC_FAILED_EMPTY_STATUS =
            "O microfone falhou e nenhum áudio foi gravado."
        /** INT-41 — pergunta pendente do diálogo de trecho a conferir (onSaveInstanceState). */
        private const val ASSISTANT_REVIEW_PENDING_KEY = "int41_assistant_review_pending"

        /** Validade do modelo lido em `/health` antes de um envio: evita uma
         *  consulta por arquivo/fatia sem ficar cego a uma troca de motor. */
        private const val SERVER_MODEL_FRESH_MILLIS = 60_000L
        private const val GROK_REPLAY_BUFFER_SECONDS = 8
        private const val GROK_PCM_BYTES_PER_SECOND = LIVE_SAMPLE_RATE * 2
        private const val GROK_REPLAY_BUFFER_BYTES = GROK_PCM_BYTES_PER_SECOND * GROK_REPLAY_BUFFER_SECONDS
        private const val GROK_MAX_RECONNECT_ATTEMPTS = 7
        private const val GROK_RECONNECT_BASE_MILLIS = 500L
        private const val GROK_RECONNECT_MAX_MILLIS = 7000L
        private const val GROK_STABLE_CONNECTION_MILLIS = 10000L
        private const val DEEPGRAM_FINISH_TIMEOUT_MILLIS = 10000L
        private const val DEEPGRAM_FINISH_FAST_MILLIS = 3000L
        private const val GROK_MIN_OVERLAP_WORDS = 2
        private const val GROK_MAX_OVERLAP_WORDS = 80
        private const val MIN_LIVE_DRAFT_INTERVAL_MILLIS = 100
        private const val MAX_LIVE_DRAFT_INTERVAL_MILLIS = 30000
        private val LIVE_DRAFT_INTERVAL_OPTIONS = intArrayOf(
            100, 200, 300, 400, 500, 600, 700, 800, 900,
            1000, 2000, 3000, 4000, 5000, 6000, 7000, 8000, 9000, 10000,
            15000, 20000, 25000, 30000
        )
        private const val WHITE_RECORDING_SAMPLE_RATE = 16000
        private const val VAD_PREFERENCES = "remote_stt_vad"
        private const val VAD_MODE_KEY = "selected_mode"
        private const val VAD_LEVEL_KEY = "aggressiveness_level"
        private const val TAG = "GraniteSpeech"
        private const val TRANSCRIPTION_START = "\uE000TS\uE000"
        private const val TRANSCRIPTION_END = "\uE000TE\uE000"
        private const val AUDIO_INFO_START = "\uE000AI\uE000"
        private const val AUDIO_INFO_END = "\uE000AE\uE000"
    }
}
