package br.gov.sp.pcsp.launcher

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.ScrollingMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import br.gov.sp.pcsp.launcher.livestream.LiveDecodeFailure
import br.gov.sp.pcsp.launcher.livestream.LiveDecodePhase
import br.gov.sp.pcsp.launcher.livestream.LivePassPlan
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamClock
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveStreamTrace
import br.gov.sp.pcsp.launcher.livestream.LiveThermalAndroid
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecoder
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockLagGuard
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import br.gov.sp.pcsp.launcher.livestream.SegmentTime
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** UI e orquestracao da transcricao local com Whisper.
 *
 * A Activity cuida de tela, selecao de arquivo e relatorio; o nativo fica em
 * WhisperNative. Nenhuma regra de transcricao mora aqui.
 */

class WhisperActivity : AppCompatActivity(), JobCancelBridge.UiSink {

    private lateinit var whisperScroll: ScrollView
    private lateinit var selectedFileView: TextView
    private lateinit var buttonModel: TextView
    private lateinit var buttonTranscribe: ImageButton
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var resumoText: TextView
    private lateinit var terminalText: TextView

    /**
     * R9/B2: publicadores coalescidos do terminal e do log global. O histórico
     * inteiro é reconstruído/medido no máximo uma vez por janela de publicação
     * (`MainTextCoalescer`), em vez de a cada linha anexada — o único snapshot de
     * main_stall fora do renderer na R8-H é justamente medida/layout de texto
     * grande na main (`Paint.nGetCharArrayBounds`, 423 ms). A escrita continua
     * na main; nada de View/setText em worker.
     */
    private val terminalPublisher: MainTextCoalescer by lazy {
        MainTextCoalescer(
            minIntervalMs = MainTextCoalescer.DEFAULT_MIN_INTERVAL_MS,
            now = { SystemClock.uptimeMillis() },
            postDelayed = { delay, action -> terminalText.postDelayed(action, delay) },
        ) { text ->
            terminalText.text = text
            // O scroll depende do layout, calculado no próximo traversal.
            terminalText.post { scrollTerminalToBottom() }
        }
    }

    private lateinit var buttonLanguage: TextView
    private lateinit var buttonBackend: TextView
    private lateinit var outputFileName: TextView
    private lateinit var outputActions: View
    private lateinit var buttonOutputExport: ImageButton
    private lateinit var buttonOutputFolder: ImageButton
    private lateinit var buttonEngine: TextView
    private lateinit var buttonThreads: TextView
    private lateinit var buttonVad: TextView
    private lateinit var cppDecodingControls: LinearLayout
    private val selectorPrefs by lazy { getSharedPreferences("whisper", MODE_PRIVATE) }

    /**
     * ASW4 — chave de laboratório do caminho novo do contrato ao vivo.
     * Desligada por padrão: com ela desligada nada do contrato novo é consultado
     * e `LiveTextCommitter`/`LiveRepairPass`/pipeline seguem intactos.
     */
    private val liveStreamLabEnabled by lazy {
        br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.enabled(
            selectorPrefs.getBoolean(
                br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.PREF_KEY,
                br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.DEFAULT_ENABLED,
            )
        )
    }

    /**
     * ASW4B — sessão DONA do caminho novo, existente **só** com a chave de
     * laboratório ligada. Com ela ligada, o pipeline antigo não inicia (não há
     * sombra nem dois decodificadores ao mesmo tempo). Com a chave desligada,
     * este campo fica nulo e o caminho antigo segue byte a byte.
     */
    @Volatile private var liveStreamSession: br.gov.sp.pcsp.launcher.livestream.LiveStreamSession? = null
    /** Trava de exclusividade: inexistente segunda sessão decodificando no mesmo job. */
    private val liveStreamSessionGate = br.gov.sp.pcsp.launcher.livestream.LiveStreamSessionGate()
    /** Texto final da sessão nova (COMMITTED + forçados), usado no fecho da UI/saída. */
    @Volatile private var liveStreamFinalText: String? = null
    private var npuDownloadActive = false
    /**
     * URI escolhida no seletor interno (snapshot da seleção).
     *
     * `transcribeSelectedMedia` consultava só a URI do intent; quando o arquivo
     * vinha do picker, a rota recebia A enquanto a tela mostrava B, ou caía no
     * CPP por "faltar URI no intent". Este campo congela a escolha real.
     */
    private var uriEscolhida: android.net.Uri? = null

    /**
     * Consentimento "usar whisper.cpp NESTE arquivo".
     *
     * Ligado apenas pelo diálogo de fallback e consumido no despacho seguinte. Não
     * mexe na preferência geral: o próximo arquivo volta ao default (ORT).
     */
    private var cppParaEstaEntrada: android.net.Uri? = null

    /** Job ORT cujo resultado esta tela está exibindo (§4: identidade do observador). */
    private var jobOrtNaTela: WhisperOrtAdmission.Job? = null
    private var ortObserverGeneration = 0L
    private var ortDownload: WhisperOrtDownloadOwner.Attempt? = null
    private var ortDownloadDialog: android.app.AlertDialog? = null

    /**
     * Último despacho efetivo da ferramenta (`ORT:<uri>`, `CPP:<uri>` ou `NENHUM`).
     *
     * Costura de teste autorizada: registra QUAL motor atendeu QUAL entrada, para
     * provar seleção, checkbox e consentimento sem dirigir o seletor do sistema.
     */
    var ultimoDespacho: String = "NENHUM"
        private set

    /** Diálogo de fallback em exibição (costura de teste: permite clicar os botões). */
    var dialogoFallbackEmExibicao: android.app.AlertDialog? = null
        private set

    private lateinit var checkboxFlashAttention: CheckBox
    private lateinit var checkboxWordTimestamps: CheckBox
    private lateinit var inputBeamSize: TextView
    private lateinit var inputBestOf: TextView

    // Controles de gravação de microfone (branco) e transcrição ao vivo (vermelho)
    private lateinit var buttonRecordingAction: ImageButton
    private lateinit var buttonLiveMicStop: ImageButton
    private lateinit var recordingPanel: View
    private lateinit var recordingTimer: TextView
    private lateinit var liveTranscriptContainer: View
    private lateinit var liveTranscriptText: EditText
    private lateinit var liveTranscriptClipboardActions: View
    private lateinit var buttonClearTranscript: View
    private lateinit var buttonShareLiveTranscript: ImageButton
    private lateinit var buttonCopyLiveTranscript: ImageButton
    private lateinit var buttonPasteTranscript: ImageButton

    private val selectedItems = mutableListOf<MediaItem>()
    private var selectedModel: WhisperModel? = null
    private var selectedLanguage = WhisperLanguage.PT
    private var selectedBackend = WhisperBackend.CPU
    private var lastSession: OutputSession? = null
    /**
     * O1-R2 — estado das SAÍDAS desta Activity (sessão corrente, órfão e
     * motivo). A Activity só consulta `WhisperSaidaSessao`: nenhuma regra de
     * vínculo (Copiar/Compartilhar/Exportar/Salvar/Limpar/recriação) mora aqui.
     */
    private var saidaSessao = WhisperSaidaSessao.Estado()
    private lateinit var buttonSelectOutputFolder: ImageButton
    private lateinit var arrowInputOutput: View
    private lateinit var buttonSaveToFolder: ImageButton
    private var preSelectedOutputDirUri: Uri? = null
    private var finalOutputDirUri: Uri? = null
    private var tempSessionDir: File? = null
    private var hasSaved = false
    private var sourcePopup: PopupWindow? = null
    private var isBusy = false
    private var isTranscribing = false
    @Volatile private var cancelRequested = false
    private val timerHandler = Handler(Looper.getMainLooper())
    private var transcriptionStartedAt = 0L
    private var currentTranscriptionStatus = ""
    private var currentTranscriptionProgress = 0
    private var currentEstimatedMs: Long? = null
    private var currentTotalAudioSeconds = 0.0
    private var currentEstimatedEfficiency: Double? = null

    // Estados de gravação
    @Volatile private var whiteRecordingActive = false
    private var whiteRecordingThread: Thread? = null
    private var whiteRecordingOrtModel: String? = null
    private var whiteRecordingFinishing = false
    private var whiteRecordingPcmFile: File? = null
    private var whiteRecordingWavFile: File? = null
    private var whiteRecordingAudioRecord: AudioRecord? = null
    private var whiteRecordingStartedAt = 0L

    @Volatile private var liveMicActive = false
    /**
     * R13/§3 — o cartão do job live já foi publicado? Cobre o cancelamento
     * DURANTE A CARGA, quando o laço (`runLiveMicLoopCorpo`) nunca chegou a rodar
     * e, sem esta marca, nenhum resumo aparecia.
     */
    @Volatile private var liveResumoPublicado = false
    private var liveMicThread: Thread? = null
    private var liveMicAudioRecord: AudioRecord? = null
    /** R3/C1: pipeline leitor->spool->worker do caminho ao vivo (cancel em
     * teardown). R4/C1: resultado TIPADO por chunk (nada de String? ambíguo). */
    private var liveMicPipeline: LivePcmPipeline<LiveChunkResult>? = null
    /** R13/F2-fix: geração do job AO VIVO (capturada no início do laço) — o
     * stop encaminha o cancelamento para ELA, nunca para a geração global lida
     * tarde demais (um sucessor não pode ser atingido). */
    @Volatile private var liveMicGeneration = 0L
    /** Adendo 18 §2 — TOKEN de RESERVA do job ao vivo (dono do serviço FGS);
     * paralelo à geração lógica (`liveMicGeneration`), que continua a falar
     * com o controller/sessão. Capturado na admissão, zerado no terminal. */
    @Volatile private var liveReservaToken = 0L
    // R56/B01-B07 (adendo8 §1-2) — ACK TERMINAL INDEPENDENTE DA ACTIVITY.
    // Guarda a geração já confirmada para o terminal do live: o sink do worker
    // e o caminho de UI podem chamar; só o primeiro emite, e só da própria
    // geração (nunca libera dono alheio).
    @Volatile private var liveAckGenEmitido = 0L
    /** Sink terminal DESTE job (identidade imutável capturada na admissão). */
    @Volatile private var terminalSinkAtual: WhisperJobTerminalSink? = null
    /** R13/F2-fix: pedido ÚNICO de parada do job ao vivo (cancelar a janela em
     * voo por-dono + descartar o pendente). Recriado a cada job. */
    @Volatile private var liveStopRequest: LiveStopRequest? = null
    /** R4/C1: snapshot imutável das configurações do job ao vivo (capturado no
     * INÍCIO; encaminhado ao JNI a cada chunk). */
    @Volatile private var liveMicSettings: LiveJobSettings? = null
    /** R4/C1/C2: contadores por desfecho e retrato terminal do job ao vivo. */
    @Volatile private var liveChunkTally: LiveChunkTally? = null
    @Volatile private var liveTerminalSnapshot: LiveTerminalSummary? = null
    private var liveTerminalLines: StringBuilder? = null
    @Volatile private var liveReaderReason: String = ""
    /** O1-R1 B1 (DEF-ORT-008) — texto final da recusa de carga, preservado
     * através de `stopLiveMicTranscription()` para `completeLiveMicStop()`
     * não sobrescrever com "finalizada". Nulo fora de recusa. */
    @Volatile private var liveRecusaTextoFinal: String? = null
    /** O1-R1 B4 (DEF-ORT-006) — rotas EFETIVAS por chunk do ao vivo ORT
     * (`htp`/`cpu`/`htp-cpu`); o cartão compõe sem esconder fallback.
     * O1-R4/B3 — acumulador ordenado COM CONTAGEM (`LiveRotasAcumulador`): o
     * `Set` anterior devolvia `· 1 trecho` para toda rota. */
    private val liveRotasEfetivas = LiveRotasAcumulador()
    /** O1-R1 B4 — modelo ORT do ao vivo (id, p.ex. `whisper-base`) para o
     * rótulo efetivo (FP16/W8A16). Nulo fora de job ORT. */
    @Volatile private var liveModeloOrtId: String? = null
    /** R4/C2: o pipeline terminou por cancel (teardown) — entra no retrato. */
    @Volatile private var liveWasCancelled = false
    /**
     * R14/§1.3 — o stop do usuário ABORTA o job em voo no motor (por desenho),
     * mas para o CARTÃO ele é encerramento NORMAL: `Concluído` com o texto
     * produzido. Só o cancelamento explícito (botão de cancelar) marca CANCELADO.
     */
    @Volatile private var liveStopFoiCancelamento = false
    /** R14/§1.3 — o usuário pediu PARADA normal (dreno) desta sessão. */
    @Volatile private var liveStopDoUsuario = false
    /** R3/C1: teto VISÍVEL antes de anunciar "worker ainda ativo" no stop (inj.)
     * — a espera continua e nada é liberado até o worker terminal. */
    @Volatile private var liveMicDrainTimeoutMs: Long = LIVE_MIC_DRAIN_TIMEOUT_MS
    private var liveMicStartedAt = 0L
    // R6/D2 — commit/janela do caminho ao vivo (por job; nada atravessa sessão).
    @Volatile private var liveTextCommitter: LiveTextCommitter? = null
    @Volatile private var liveFirstSpeechMs: Long = -1L
    @Volatile private var liveFirstPartialMs: Long = -1L
    /** R8/D — 1º texto INCREMENTAL publicado (candidata 2); -1 = nunca. */
    @Volatile private var liveFirstIncrementalMs: Long = -1L
    /** R8/D — o overlay incremental já apareceu NESTE job (cancel derruba). */
    @Volatile private var liveIncrementalShown: Boolean = false
    /** R8/D (integridade) — último texto publicado na UI pelo caminho ao vivo
     * (commit/repair/terminal/incremental); base da promoção sem setText cego. */
    @Volatile private var liveLastPublishedText: String? = null
    /** ASW7D §3 — último estilo publicado no modo "Streaming emulado" (para
     * reconhecer mudança só de fronteira provisória como atualização). */
    @Volatile private var liveLastPreviewStyle: LiveTranscriptRenderer.LiveRenderedTranscript? = null
    /** R04/Frente C — fronteira `COMMITTED` exibida (`[0, offset)` jamais
     * reescrita pelo sufixo; zerada por geração/limpeza/cancel). */
    @Volatile private var liveLastCommittedEndOffset: Int = 0
    /** R04/Frente B — coalescedor transitório do job (`180 ms`, last-wins,
     * bypass definitivo, fence por geração; `null` fora de job). */
    @Volatile private var liveTranscriptCoalescer: LiveTranscriptCoalescer? = null
    /** R04/Frente C — usuário tocando/arrastando o transcript (preserva scroll). */
    @Volatile private var liveUserTouchingTranscript: Boolean = false
    /** R02/Frente B — parcial transitória intra-decode do ORT (nunca no
     * committer, nunca reescreve COMMITTED). Exibida como cauda após
     * `committer.displayText()`; zerada ao concluir o chunk. */
    @Volatile private var liveOrtPartialText: String? = null
    /** R02/Frente B — geração dona da parcial transitória (fence de sessão). */
    @Volatile private var liveOrtPartialGen: Long = 0L
    /** R03/Frente C — política da prévia adaptativa do job (`null` = desligada
     * em `B0`/`C1`; comportamento idêntico à R02). */
    @Volatile private var livePreviewPolicy: LivePreviewPolicy? = null
    /** R03/Frente C — estabilizador da cauda de prévia (mesmo slot transitório
     * da R02, com fence por geração e `openStartSample`/sequência). */
    private var livePreviewStabilizer: LivePreviewTextStabilizer? = null
    /** R03/Frente C — geração dona da cauda de prévia (fence de sessão). */
    @Volatile private var livePreviewGen: Long = 0L
    /** R03/Frente C — `openStartSample` da prévia exibida (fence por segmento). */
    @Volatile private var livePreviewOpenStart: Long = -1L
    /** R03/Frente C — texto de prévia estabilizado em exibição (cauda). */
    @Volatile private var livePreviewText: String? = null
    /** R03/Frente C — `true` enquanto uma prévia ORT decodifica no worker;
     * o `onPartialText` intra-decode é suprimido nesse intervalo (a prévia
     * entrega o resultado ao fim da janela curta, sem parcial intermediária). */
    @Volatile private var livePreviewRunning: Boolean = false
    /** R03/Frente C — decode ORT já preparado, reutilizado pela prévia sem
     * recarregar modelo e sem trocar hardware (`null` = rota CPP). */
    @Volatile private var liveOrtDecodeForPreview: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null
    /** ASW7A §2.1 + ADENDO ASW7D-01/02 — checkbox "Streaming emulado" e ajuda. */
    private lateinit var livePreviewBlocksSection: View
    private lateinit var checkboxLivePreviewBlocks: CheckBox
    /** ASW7A — modo desta sessão ao vivo (capturado no início do job). */
    @Volatile private var livePreviewBlocksMode: Boolean = false
    /** ADENDO ASW7D-01 §2.2 — decisão "Streaming emulado" desta sessão (recibo). */
    @Volatile private var streamingEmuladoPedido: Boolean = false
    @Volatile private var streamingEmuladoLiberado: Boolean = false
    @Volatile private var streamingEmuladoBloqueadoPelaRota: Boolean = false
    @Volatile private var streamingEmuladoMotivo: String = ""
    /** ASW7A — sessão pura da trilha final (blocos) do job em curso. */
    @Volatile private var livePreviewBlocksSession: br.gov.sp.pcsp.launcher.PreviewBlockSession? = null
    /** ASW7A — fim lógico congelado no clique do Parar (`LiveStopResult.finalAudioEndSample`). */
    @Volatile private var livePreviewBlocksStopEndSample: Long = -1L
    /** ASW7A — estimativa restante (ms) do bloco em voo no instante do clique. */
    @Volatile private var livePreviewBlocksStopRemainingMs: Double = 0.0
    /** ASW7A — bloco em voo: início e estimativa de custo (para a regra do Parar). */
    @Volatile private var livePreviewBlocksInFlightStartedAtMs: Long = 0L
    @Volatile private var livePreviewBlocksInFlightEstimateMs: Double = 0.0
    /** ASW7A — a tela foi editada pelo usuário; não substituir sem aviso. */
    @Volatile private var livePreviewBlocksUserEdited: Boolean = false
    /** ASW7A — relógio monotônico do clique em Parar (T1) e fim congelado. */
    @Volatile private var livePreviewBlocksStopClickAtMs: Long = -1L
    /** R02/Frente C — posição de áudio coberta até o momento (ms, max
     * `uniqueEndSample/16` publicado). Base do `covered_audio_ms`/`lag`. */
    @Volatile private var liveCoveredAudioMs: Long = 0L
    @Volatile private var liveDecodeWallMsTotal: Long = 0L
    @Volatile private var liveDecodeWindowsCount: Int = 0
    /** R13/F1 — `attempt_id` do log de reparo (por job; NÃO é política de
     * reparo: o committer continua decidindo quantas tentativas existem). */
    private val liveRepairAttemptIds = LiveTelemetry.AttemptIds()
    @Volatile private var liveWindowDesc: String = ""
    /** R7/A1: identidade do PRODUTOR do job ao vivo (run/act/job/seq/mono) —
     * carimbada em todo evento; NUNCA deduzida do arquivo do laboratório. */
    private val activityInstanceId = LiveEventIdentity.nextActivityInstanceId()

    /**
     * R14/B2 — token de cancelamento DESTA Activity. Registrado no serviço e
     * removido só ele mesmo no destroy: a instância vizinha não perde o seu.
     */
    /**
     * R14/C2 — registra a ROTA FA efetiva (contadores do backend) no artefato do
     * lab. Em produção `liveEvent` é inerte; a chamada é barata e não muda o job.
     */
    private fun logFaRoute(tag: String) {
        runCatching {
            val st = WhisperNative.faRouteStatus().replace("\"", "'")
            liveEvent("fa_route", currentSessionGeneration,
                      fields = "\"tag\":\"$tag\",\"status\":\"$st\"")
            // R14/B4 — MEDIÇÃO do trabalho em voo (submits/nós/bytes do grafo).
            runCatching {
                val b4 = WhisperNative.b4InflightState().replace("\"", "'")
                liveEvent("b4_inflight", currentSessionGeneration,
                          fields = "\"tag\":\"$tag\",\"state\":\"$b4\"")
            }
        }
    }

    /**
     * R15/B2 — o forwarder devolve ACK: `true` só quando a sessão DESTA geração
     * aceitou o pedido. Um no-op (geração desconhecida/já terminada) devolve
     * `false` e o serviço encerra localmente em vez de esperar para sempre.
     */
    /**
     * R15/B3 — o forwarder agora é de PROCESSO (`JobCancelBridge`): ele não
     * captura esta Activity e por isso NÃO precisa ser desregistrado no
     * destroy. O serviço continua tendo quem aceite o cancelamento enquanto o
     * worker existir, e a UI só é avisada se houver Activity viva.
     */
    private val jobCancelForwarder: (Long) -> Boolean = JobCancelBridge.forwarder

    /**
     * Chamado pela ponte quando um cancelamento foi ACEITO. Seguro depois do
     * destroy (não mexe em views): só marca o pedido e atualiza status na UI
     * viva, pela geração.
     * ADENDO 19 §1.2 — o aviso chega com a GERAÇÃO LÓGICA traduzida e ACEITO
     * comprovado; encaminhamento alheio/atrasado (de A expirado ou da rota
     * ORT) NÃO pode bater no job do CPP successor: sem ACK ou sem ser a
     * sessão CORRENTE desta Activity, nada muda a flag nem o status.
     */
    override fun onJobCancelForwarded(generation: Long, aceito: Boolean) {
        if (!aceito || generation != currentSessionGeneration) return
        cancelRequested = true
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            whisperSession.runIfCurrent(generation) {
                setTranscriptionStatus("Cancelando transcrição...")
            }
        }
    }
    private val liveStamp = LiveEventStamp(activityInstanceId)

    private val modelLoadLock = Any()
    private val modelImportSelection = ModelImportSupport.SelectionGate()
    @Volatile private var currentlyLoadedModelKey: String? = null

    /** R3/B2: cache do modelo carregado com dono/sessão + existência do contexto
     * nativo (owned) — substitui o antigo fast-path só-por-chave. */
    private val loadedModelCache = ModelLoadCache(
        contextOwner = { WhisperNative.contextOwnerSafe() },
        ownedNative = { whisperSession.ownershipAvailable() },
    )
    private var pendingAudioAction: (() -> Unit)? = null

    // W01/W02: ciclo de vida de sessão fora da UI thread.
    private val whisperSession = WhisperSessions.shared
    @Volatile private var currentSessionGeneration = 0L
    // W03: encerramento da transcrição ao vivo sem join na UI thread.
    private var liveMicStopping = false
    private var liveMicStopStartedAt = 0L

    private val transcriptionTimer = object : Runnable {
        override fun run() {
            if (!isTranscribing || transcriptionStartedAt <= 0L) return
            refreshTranscriptionStatus()
            timerHandler.postDelayed(this, 1000L)
        }
    }

    private val recordingTicker = object : Runnable {
        override fun run() {
            if (!whiteRecordingActive && !liveMicActive) return
            val startedAt = if (whiteRecordingActive) whiteRecordingStartedAt else liveMicStartedAt
            if (startedAt > 0L) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val mins = (elapsed / 1000) / 60
                val secs = (elapsed / 1000) % 60
                val millis = elapsed % 1000
                recordingTimer.text = String.format(Locale.US, "%02d:%02d.%03d", mins, secs, millis)
            }
            timerHandler.postDelayed(this, 50)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        retireLegacyGlobalLog()
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_whisper)
        // R14/§1.1 — a reentrega ficou DEPOIS das ligações de view (abaixo): aqui o
        // `resumoText` ainda não existe e `mostrarResumo` estourava dentro do
        // runCatching, exibindo o texto sem cartão e SEM confirmar a entrega.
        val appParaThreads = applicationContext
        whisperSession.threadsForJob = { WhisperOrtRoute.threadsEfetivos(appParaThreads) }

        whisperScroll = findViewById(R.id.whisper_scroll)
        selectedFileView = findViewById(R.id.selected_file)
        buttonModel = findViewById(R.id.button_model)
        buttonTranscribe = findViewById(R.id.button_transcribe)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        resumoText = findViewById(R.id.resumo_text)
        // R14/§1.1 — reentrega do que ficou sem confirmação (Activity recriada/
        // após erro). Precisa rodar DEPOIS de `resumoText` estar ligado.
        runCatching { recuperarEntregasPendentes() }
        terminalText = findViewById(R.id.terminal_text)
        buttonLanguage = findViewById(R.id.button_language)
        buttonBackend = findViewById(R.id.button_backend)
        outputFileName = findViewById(R.id.output_file_name)
        outputActions = findViewById(R.id.output_actions)
        buttonOutputExport = findViewById(R.id.button_output_export)
        buttonOutputFolder = findViewById(R.id.button_output_folder)
        buttonSelectOutputFolder = findViewById(R.id.button_select_output_folder)
        arrowInputOutput = findViewById(R.id.arrow_input_output)
        buttonSaveToFolder = findViewById(R.id.button_save_to_folder)
        buttonSelectOutputFolder.visibility = View.GONE
        arrowInputOutput.visibility = View.GONE

        buttonRecordingAction = findViewById(R.id.button_recording_action)
        buttonLiveMicStop = findViewById(R.id.button_live_mic_stop)
        recordingPanel = findViewById(R.id.recording_panel)
        recordingTimer = findViewById(R.id.recording_timer)
        liveTranscriptContainer = findViewById(R.id.live_transcript_container)
        liveTranscriptText = findViewById(R.id.live_transcript_text)
        liveTranscriptClipboardActions = findViewById(R.id.live_transcript_clipboard_actions)
        buttonClearTranscript = findViewById(R.id.button_clear_transcript)
        buttonShareLiveTranscript = findViewById(R.id.button_share_live_transcript)
        buttonCopyLiveTranscript = findViewById(R.id.button_copy_live_transcript)
        buttonPasteTranscript = findViewById(R.id.button_paste_transcript)
        livePreviewBlocksSection = findViewById(R.id.live_preview_blocks_section)
        checkboxLivePreviewBlocks = findViewById(R.id.checkbox_live_preview_blocks)
        checkboxLivePreviewBlocks.text = WhisperPreviewModeSettings.LABEL
        findViewById<TextView>(R.id.live_preview_blocks_help).text = WhisperPreviewModeSettings.HELP
        val streamingEmuladoPrefs = streamingEmuladoPref()
        checkboxLivePreviewBlocks.isChecked = streamingEmuladoPrefs.current()
        checkboxLivePreviewBlocks.setOnCheckedChangeListener { _, checked ->
            streamingEmuladoPrefs.userToggled(checked)
        }
        val streamingEmuladoHelpButton =
            findViewById<TextView>(R.id.button_streaming_emulado_help)
        streamingEmuladoHelpButton.contentDescription = StreamingEmuladoHelp.CONTENT_DESCRIPTION
        streamingEmuladoHelpButton.setOnClickListener { showStreamingEmuladoHelp() }

        buttonEngine = findViewById(R.id.button_engine)
        buttonThreads = findViewById(R.id.button_threads)
        buttonVad = findViewById(R.id.button_whisper_vad)
        cppDecodingControls = findViewById(R.id.cpp_decoding_controls)
        checkboxFlashAttention = findViewById(R.id.checkbox_flash_attention)
        checkboxWordTimestamps = findViewById(R.id.checkbox_word_timestamps)
        inputBeamSize = findViewById(R.id.input_beam_size)
        inputBestOf = findViewById(R.id.input_best_of)
        checkboxFlashAttention.isChecked = selectorPrefs.getBoolean("flash_attention", false)
        checkboxWordTimestamps.isChecked = selectorPrefs.getBoolean("word_timestamps", false)
        inputBeamSize.text = selectorPrefs.getInt("beam_size", DEFAULT_BEAM_SIZE).coerceIn(1, 16).toString()
        inputBestOf.text = selectorPrefs.getInt("best_of", DEFAULT_BEST_OF).coerceIn(1, 16).toString()
        checkboxFlashAttention.setOnCheckedChangeListener { _, enabled ->
            selectorPrefs.edit().putBoolean("flash_attention", enabled).apply()
        }
        checkboxWordTimestamps.setOnCheckedChangeListener { _, enabled ->
            selectorPrefs.edit().putBoolean("word_timestamps", enabled).apply()
        }

        findViewById<View>(R.id.btn_beam_size_dec).setOnClickListener {
            val current = inputBeamSize.text.toString().toIntOrNull() ?: DEFAULT_BEAM_SIZE
            val value = (current - 1).coerceIn(1, 16)
            inputBeamSize.text = value.toString()
            selectorPrefs.edit().putInt("beam_size", value).apply()
        }
        findViewById<View>(R.id.btn_beam_size_inc).setOnClickListener {
            val current = inputBeamSize.text.toString().toIntOrNull() ?: DEFAULT_BEAM_SIZE
            val value = (current + 1).coerceIn(1, 16)
            inputBeamSize.text = value.toString()
            selectorPrefs.edit().putInt("beam_size", value).apply()
        }
        findViewById<View>(R.id.btn_best_of_dec).setOnClickListener {
            val current = inputBestOf.text.toString().toIntOrNull() ?: DEFAULT_BEST_OF
            val value = (current - 1).coerceIn(1, 16)
            inputBestOf.text = value.toString()
            selectorPrefs.edit().putInt("best_of", value).apply()
        }
        findViewById<View>(R.id.btn_best_of_inc).setOnClickListener {
            val current = inputBestOf.text.toString().toIntOrNull() ?: DEFAULT_BEST_OF
            val value = (current + 1).coerceIn(1, 16)
            inputBestOf.text = value.toString()
            selectorPrefs.edit().putInt("best_of", value).apply()
        }

        findViewById<View>(R.id.help_beam_size).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Beam size (Tamanho de busca)")
                .setMessage("Determina quantos caminhos de palavras o Whisper avalia simultaneamente ao transcrever.\n\n" +
                    "• Vantagem: Valores maiores podem melhorar a precisão em falas rápidas ou com ruído.\n" +
                    "• Desvantagem: Deixa a transcrição mais lenta e consome mais bateria/processamento.\n\n" +
                    "O padrão recomendado é 5.")
                .setPositiveButton("Fechar", null)
                .show()
        }
        findViewById<View>(R.id.help_best_of).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Best of (Melhor de)")
                .setMessage("Número de transcrições candidatas geradas internamente para que o modelo escolha a melhor.\n\n" +
                    "• Vantagem: Valores maiores ajudam a evitar repetições e alucinações de texto.\n" +
                    "• Desvantagem: Aumenta consideravelmente o tempo de processamento.\n\n" +
                    "O padrão recomendado é 5.")
                .setPositiveButton("Fechar", null)
                .show()
        }


        terminalText.movementMethod = ScrollingMovementMethod.getInstance()
        terminalText.setOnTouchListener { view, event ->
            view.parent.requestDisallowInterceptTouchEvent(true)
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                view.parent.requestDisallowInterceptTouchEvent(false)
            }
            if (event.action == MotionEvent.ACTION_UP) view.performClick()
            false
        }
        // R04/Frente C — preserva scroll manual: rastreia toque/arrasto sem
        // consumir o evento (retorna false para manter scroll/seleção).
        liveTranscriptText.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    liveUserTouchingTranscript = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    liveUserTouchingTranscript = false
            }
            false
        }
        buttonRecordingAction.setOnClickListener {
            if (whiteRecordingActive) stopWhiteRecording() else startWhiteRecording()
        }
        buttonLiveMicStop.setOnClickListener {
            if (liveMicActive) stopLiveMicTranscription() else startLiveMicTranscription()
        }
        buttonClearTranscript.setOnClickListener {
            limparTranscricaoVisivel()
        }
        buttonCopyLiveTranscript.setOnClickListener {
            copyTranscriptToClipboard()
        }
        buttonShareLiveTranscript.setOnClickListener {
            shareTranscript()
        }
        buttonPasteTranscript.setOnClickListener {
            pasteTranscript()
        }

        if (selectedModel == null) {
            val available = officialModels()
            // R15/A2 — o modelo pode ser pedido pelo ENSAIO (o lab sabe qual
            // modelo a célula deve usar; sem isso o produto escolhe o primeiro
            // que existe — o BASE — e a medição é do modelo errado).
            // A identificação é conferida no evento `model_loaded` (key + sha).
            val pedidoLabel = WhisperLabSeams.requestedModelLabel()
                ?: intent?.getStringExtra("labModelLabel")
            selectedModel = if (!pedidoLabel.isNullOrBlank()) {
                available.firstOrNull { it.label == pedidoLabel }
            } else null
            selectedModel = selectedModel
                ?: available.firstOrNull { DownloadFileStorage.isComplete(it.file, it.bytes) }
                ?: available.first()
            buttonModel.text = selectedModel?.label ?: "Modelo"
        }
        buttonModel.visibility = View.VISIBLE
        buttonLanguage.visibility = View.VISIBLE
        buttonBackend.visibility = View.VISIBLE

        buttonLanguage.text = selectedLanguage.shortLabel
        refreshSelectors()
        val exitHandler = installCancelAndExitGuard(
            isTaskRunning = { isTranscribing || isBusy || whiteRecordingActive || liveMicActive },
            cancelTask = { cancelRunningTaskForExit() }
        )
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { exitHandler() }
        findViewById<View>(R.id.button_select_media).setOnClickListener { showSourceMenu(it) }
        buttonTranscribe.setOnClickListener {
            if (isTranscribing) cancelTranscription() else transcribeSelectedMedia()
        }
        outputFileName.setOnClickListener { openOutputFile(lastSession?.txtFile, "text/plain") }
        buttonOutputExport.setOnClickListener { showExportMenu() }
        buttonOutputFolder.setOnClickListener { openOutputFolder() }
        buttonSelectOutputFolder.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            startActivityForResult(intent, REQUEST_CHOOSE_PRE_OUTPUT_DIR)
        }
        buttonSaveToFolder.setOnClickListener {
            val preUri = preSelectedOutputDirUri
            if (preUri != null) {
                saveTempOutputsToUri(preUri)
            } else {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivityForResult(intent, REQUEST_CHOOSE_OUTPUT_DIR)
            }
        }
        // Diagnóstico permanece interno; o cabeçalho de log não é exibido.
        buttonModel.setOnClickListener { showModelMenu() }
        buttonLanguage.setOnClickListener { showLanguageMenu() }
        buttonBackend.setOnClickListener { showBackendMenu() }
        buttonEngine.setOnClickListener { showEngineMenu() }
        buttonThreads.setOnClickListener { showThreadsMenu() }
        buttonVad.setOnClickListener { showVadMenu() }

        updateTranscribeEnabled()

        // O1-R2 (DEF-WCPP-008) — recriação da Activity: a sessão de saída volta
        // junto com o texto (ou o texto entra marcado como órfão, com motivo).
        runCatching { restaurarSaidaDepoisDeRecriar(savedInstanceState) }

        // R11/D4 — pedido de POST_NOTIFICATIONS: SÓ em produção (no lab o diálogo
        // do sistema roubaria o foco do roteiro; a célula mede o FGS, não a
        // permissão). O serviço roda igual sem ela: o sistema só não exibe a
        // notificação.
        if (!WhisperLabSeams.isLab()) requestJobNotificationPermission()

        // R11/D4 — o job passa a ter DONO DE LIFECYCLE (foreground service +
        // wake lock com teto). O botão "Cancelar" da notificação chega à sessão
        // desta Activity pelo mesmo caminho do botão na tela.
        WhisperJobService.forceEnabled = WhisperLabSeams.jobServiceEnabled()
        // R15/B3 — registro de PROCESSO (idempotente); sobrevive ao destroy.
        JobCancelBridge.attach(this)

        // R4/C3: gancho de laboratório no FIM do onCreate (produção: no-op —
        // o objeto de produção é inerte e nenhum roteiro externo existe).
        WhisperLabSeams.onActivityReady(this)

        // R6/D3: rota de ARQUIVO injetável (SÓ flavor lab; produção = null) —
        // entrega à MESMA callback do picker a Uri do provider de fixture do
        // lab (sondagem→conversão→load→JNI→relatório idênticos ao produto).
        WhisperLabSeams.injectedMediaUri(this)?.let { uri ->
            val data = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            onActivityResult(REQUEST_PICK_MEDIA, Activity.RESULT_OK, data)
            // Lab: a escolha de arquivo reseta o modelo (fluxo real do usuário);
            // re-seleciona o primeiro modelo existente para o clique real de
            // transcrever exercitar a rota completa. Produção nunca entra aqui.
            // R15/A2 — mas a re-seleção NÃO pode trocar o modelo pedido pelo
            // ensaio: aqui ela caía no BASE e anulava a escolha do turbo.
            val pedidoLabel = WhisperLabSeams.requestedModelLabel()
                ?: intent?.getStringExtra("labModelLabel")
            if (selectedModel == null) {
                val available = officialModels()
                selectedModel = if (!pedidoLabel.isNullOrBlank()) {
                    available.firstOrNull { it.label == pedidoLabel }
                } else null
                selectedModel = selectedModel
                    ?: available.firstOrNull { DownloadFileStorage.isComplete(it.file, it.bytes) }
                    ?: available.firstOrNull()
                buttonModel.text = selectedModel?.label ?: "Modelo"
            }
            updateTranscribeEnabled()
        }
    }

    private var npuDialogoAberto = false

    /** R129/T03f — oferta/download do pacote NPU do MODELO (menores FP16). */
    private var npuFloatDialogoAberto = false
    private var npuFloatDownloadActive = false

    /** Situação do pacote da NPU para a entrada fixa (R106). */
    private fun situacaoNpu(): WhisperNpuOferta.Situacao {
        val corrompido = runCatching { WhisperOrtNpuPacote.corrompido(this) }.getOrNull()
        if (corrompido != null) return WhisperNpuOferta.Situacao.CORROMPIDO
        return when (runCatching { WhisperOrtNpuPacote.estado(this) }.getOrNull()) {
            is WhisperOrtNpuPacote.Estado.Pronto -> WhisperNpuOferta.Situacao.PRONTO
            is WhisperOrtNpuPacote.Estado.Ausente -> WhisperNpuOferta.Situacao.AUSENTE
            else -> WhisperNpuOferta.Situacao.RECUSADO
        }
    }

    /** R115 — qual pacote da NPU está instalado (v2, v3 ou nenhum). */
    private fun instaladoNpu(): WhisperNpuOferta.Instalado =
        when (val estado = runCatching { WhisperOrtNpuPacote.estado(this) }.getOrNull()) {
            is WhisperOrtNpuPacote.Estado.Pronto -> when (estado.manifesto.versao) {
                WhisperOrtNpuPacote.VERSAO -> WhisperNpuOferta.Instalado.V3
                WhisperOrtNpuPacote.VERSAO_ANTERIOR -> WhisperNpuOferta.Instalado.V2
                else -> WhisperNpuOferta.Instalado.NENHUM
            }
            else -> WhisperNpuOferta.Instalado.NENHUM
        }

    private fun oferecerAceleracaoNpu(hardware: WhisperSelectors.Hardware) {
        if (npuDialogoAberto || npuDownloadActive || isFinishing || isDestroyed) return
        val qairt = QairtDependencyManager.isInstalled(this)
        val situacao = situacaoNpu()
        val instalado = instaladoNpu()
        val atualizacao = instalado == WhisperNpuOferta.Instalado.V2
        val npu = instalado == WhisperNpuOferta.Instalado.V3
        if (situacao == WhisperNpuOferta.Situacao.RECUSADO ||
            situacao == WhisperNpuOferta.Situacao.CORROMPIDO
        ) {
            dialogoPacoteRecusado(situacao, hardware)
            return
        }
        npuDialogoAberto = true

        val plano = WhisperOrtNpuPacote.planoDeDownload(qairt, atualizacao)
        val livre = DownloadSizeFormat.legivel(WhisperOrtNpuPacote.espacoNecessario(qairt, npu))
        val baixar = DownloadSizeFormat.legivel(WhisperOrtNpuPacote.bytesParaBaixar(qairt, npu))
        val rede = runCatching { WhisperOrtNpuPacote.politicaDeRede(this) }.getOrNull()
        val avisoRede = when (rede) {
            null -> ""
            "rede medida" ->
                "\n\nAtenção: a rede atual é MEDIDA (dados móveis). " +
                    "O download consome $baixar da sua franquia."
            else -> "\n\nAgora não há rede adequada ($rede). Você pode repetir a ação no Wi-Fi."
        }
        status.text = if (atualizacao) {
            "Atualização da aceleração NPU disponível neste aparelho."
        } else {
            "Aceleração NPU disponível neste aparelho."
        }
        val prefacio = "A opção ${hardware.label} usa a NPU Hexagon. " +
            "Até concluir a instalação, a transcrição usa a CPU."
        DownloadPlanDialog.confirmar(
            activity = this,
            plano = plano,
            negativo = "Agora não",
            positivo = "Baixar",
            prefacio = prefacio,
            sufixo = "Espaço livre necessário: $livre.$avisoRede",
            aoNegar = { recusarNpu() },
            aoCancelar = { recusarNpu() },
        ) {
            npuDialogoAberto = false
            baixarPacoteNpu(hardware)
        }
    }

    /**
     * R106/T02 — pacote em disco RECUSADO pela conferência rápida (data/tamanho)
     * ou marcado como CORROMPIDO pela verificação completa.
     *
     * Nada é apagado e nenhum download começa sozinho: "Verificar novamente"
     * roda a verificação completa por SHA sem baixar nada; "Reinstalar aceleração
     * NPU" é o download explícito de sempre; "Agora não" mantém a CPU.
     */
    /**
     * R129/T03f — oferta de download do pacote NPU **do modelo** (menores FP16).
     *
     * Mostra o plano com os bytes reais do ZIP do modelo, o espaço necessário e o
     * aviso de rede; "Agora não" (ou Voltar) mantém a CPU e não grava preferência.
     */
    private fun oferecerAceleracaoNpuFloat(modelo: String) {
        if (npuFloatDialogoAberto || npuFloatDownloadActive || isFinishing || isDestroyed) return
        val contrato = WhisperNpuFloatPacotes.contratoComPacote(modelo) ?: return
        npuFloatDialogoAberto = true
        val qairt = QairtDependencyManager.isInstalled(this)
        val plano = planoFloatParaDialogo(modelo, qairt)
        val baixarBytes = plano.arquivos.sumOf { it.bytes }
        val livre = DownloadSizeFormat.legivel(
            contrato.zipBytes + contrato.zipBytes + 96L * 1024 * 1024 +
                if (qairt) 0L else QairtDependencyManager.downloadSize() + 148L * 1024 * 1024,
        )
        val rede = runCatching { WhisperOrtNpuPacote.politicaDeRede(this) }.getOrNull()
        val avisoRede = when (rede) {
            null -> ""
            "rede medida" ->
                "\n\nAtenção: a rede atual é MEDIDA (dados móveis). " +
                    "O download consome ${DownloadSizeFormat.legivel(baixarBytes)} da sua franquia."
            else -> "\n\nAgora não há rede adequada ($rede). Você pode repetir a ação no Wi-Fi."
        }
        status.text = "Aceleração NPU de ${contrato.id} disponível neste aparelho."
        DownloadPlanDialog.confirmar(
            activity = this,
            plano = plano,
            negativo = "Agora não",
            positivo = "Baixar",
            prefacio = "A opção NPU usa o pacote de ${contrato.id} (${contrato.tipo.rotulo}, " +
                "${contrato.melBins} bins mel). Até concluir a instalação, a transcrição usa a CPU.",
            sufixo = "Espaço livre necessário: $livre.$avisoRede",
            aoNegar = { npuFloatDialogoAberto = false },
            aoCancelar = { npuFloatDialogoAberto = false },
        ) {
            npuFloatDialogoAberto = false
            baixarPacoteNpuFloat(modelo)
        }
    }

    /**
     * R129/T03f — plano de download do modelo no formato da tela.
     *
     * Os bytes vêm do contrato (ZIP congelado na T02); o QAIRT só entra quando
     * ainda não está instalado — o pacote do modelo nunca repete o runtime.
     */
    private fun planoFloatParaDialogo(modelo: String, qairtInstalado: Boolean): DownloadSizeFormat.Plano {
        val contrato = WhisperNpuFloatPacotes.contratoComPacote(modelo)
        val plano = WhisperNpuModelos.planoDeDownload(modelo, qairtInstalado, QairtDependencyManager.downloadSize())
        return DownloadSizeFormat.Plano(
            rotulo = "Aceleração NPU (${contrato?.id ?: modelo})",
            arquivos = plano.itens.map { DownloadSizeFormat.Arquivo(it.nome, it.bytes) },
        )
    }

    /** Download + verificação + staging + promoção do pacote float do modelo. */
    private fun baixarPacoteNpuFloat(modelo: String) {
        if (npuFloatDownloadActive) return
        val contrato = WhisperNpuFloatPacotes.contratoComPacote(modelo) ?: return
        npuFloatDownloadActive = true
        val qairtInstalado = QairtDependencyManager.isInstalled(this)
        val plano = planoFloatParaDialogo(modelo, qairtInstalado)
        val cancelado = AtomicBoolean(false)
        // R133/T02 (B5) — a fase observada manda no diálogo: a partir de
        // `PROMOVENDO` não existe mais cancelamento, e um toque tardio NÃO pode
        // gravar "cancelado" nem esconder `REVERTIDO_FALHOU`/caminho do backup.
        var faseInstalador = WhisperNpuFloatInstalador.Fase.BAIXANDO
        val progresso = DownloadPlanDialog.progresso(
            activity = this,
            plano = plano,
            titulo = "Ativando aceleração NPU (${contrato.id})",
            cancelavel = true,
            negativo = "Cancelar",
            aoCancelar = {
                val decisao = WhisperNpuDialogoPromocao.decidir(
                    fase = WhisperNpuDialogoPromocao.de(faseInstalador),
                    toqueDoUsuario = true,
                )
                if (decisao.toqueAceito) {
                    cancelado.set(true)
                } else {
                    // Toque depois do ponto de commit: registra a mensagem real e
                    // NÃO fecha o token.
                    status.text = decisao.mensagem
                }
            },
        )
        status.text = "Baixando o pacote da NPU de ${contrato.id}…"
        Thread {
            val resultado = runCatching {
                if (!qairtInstalado) {
                    QairtDependencyManager.install(this) { p ->
                        runOnUiThread { progresso.atualizarPacote(p.downloaded, p.total, p.stage, p.baixando) }
                    }.getOrThrow()
                }
                if (cancelado.get()) throw WhisperNpuFloatInstalador.Cancelado()
                WhisperNpuFloatInstalador.instalar(this, modelo, cancelado = { cancelado.get() }) { p ->
                    runOnUiThread {
                        faseInstalador = p.fase
                        progresso.atualizarPacote(p.baixados, p.total, p.fase.name.lowercase(), p.fase == WhisperNpuFloatInstalador.Fase.BAIXANDO)
                        val decisao = WhisperNpuDialogoPromocao.decidir(
                            fase = WhisperNpuDialogoPromocao.de(p.fase),
                            toqueDoUsuario = false,
                        )
                        if (!decisao.ofereceCancelar) progresso.naoCancelaMais(decisao.rotuloNegativo ?: "Fechar")
                    }
                }.getOrThrow()
                plano.totalBytes
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                npuFloatDownloadActive = false
                resultado.fold(
                    onSuccess = { total ->
                        progresso.concluirContinuando(total)
                        selectOrtHardware(WhisperSelectors.Hardware.NPU)
                        status.text = "Aceleração NPU de ${contrato.id} pronta."
                        refreshSelectors()
                    },
                    onFailure = { falha ->
                        progresso.fechar()
                        // R133/T02 (B5) — o desfecho REAL manda na mensagem: só é
                        // "cancelado" quando o cancelamento aconteceu antes do ponto
                        // de commit; `RollbackNaoProvado` mostra o caminho do backup.
                        val desfechoDialogo = when (falha) {
                            is WhisperNpuFloatInstalador.Cancelado,
                            is WhisperNpuFloatInstalador.CanceladoAntesDoCommit,
                            -> WhisperNpuDialogoPromocao.Fase.CANCELADO
                            is WhisperNpuFloatInstalador.RollbackNaoProvado ->
                                WhisperNpuDialogoPromocao.Fase.REVERTIDO_FALHOU
                            else -> WhisperNpuDialogoPromocao.Fase.FALHOU
                        }
                        val decisao = WhisperNpuDialogoPromocao.decidir(
                            fase = WhisperNpuDialogoPromocao.de(faseInstalador),
                            toqueDoUsuario = cancelado.get(),
                            desfecho = desfechoDialogo,
                        )
                        val mensagem = falha.message ?: falha.javaClass.simpleName
                        status.text = if (decisao.gravaCancelado) {
                            "Download do pacote de ${contrato.id} cancelado; a transcrição segue na CPU."
                        } else {
                            "Falha ao instalar a NPU de ${contrato.id}: $mensagem " +
                                "(a transcrição segue na CPU)."
                        }
                        refreshSelectors()
                    },
                )
            }
        }.start()
    }

    private fun dialogoPacoteRecusado(
        situacao: WhisperNpuOferta.Situacao,
        hardware: WhisperSelectors.Hardware,
    ) {
        npuDialogoAberto = true
        val corrompido = situacao == WhisperNpuOferta.Situacao.CORROMPIDO
        val motivo = runCatching { WhisperOrtNpuPacote.corrompido(this) }.getOrNull()
        val mensagem = if (corrompido) {
            "O pacote da aceleração NPU está corrompido" +
                (motivo?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                ". Nada foi apagado. Você pode conferir de novo ou reinstalar o pacote."
        } else {
            "A conferência do pacote da aceleração NPU não passou: a data ou o tamanho " +
                "de um arquivo mudou depois da instalação. A transcrição segue na CPU. " +
                "Você pode conferir de novo (sem baixar nada) ou reinstalar o pacote."
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Aceleração NPU")
            .setMessage(mensagem)
            .setPositiveButton("Verificar novamente") { _, _ ->
                npuDialogoAberto = false
                verificarPacoteNpu(hardware)
            }
            .setNeutralButton("Reinstalar aceleração NPU") { _, _ ->
                npuDialogoAberto = false
                baixarPacoteNpu(hardware)
            }
            .setNegativeButton("Agora não") { _, _ -> recusarNpu() }
            .setOnCancelListener { recusarNpu() }
            .show()
    }

    /**
     * R106/T02 — "Verificar novamente": verificação completa por SHA do pacote em
     * disco, **sem download**. Se o SHA conferir, o marcador é regravado com a
     * impressão de disco atual e a HTP volta já no pedido seguinte; se não, o
     * pacote fica marcado como corrompido e a entrada fixa oferece a reinstalação.
     */
    private fun verificarPacoteNpu(hardware: WhisperSelectors.Hardware) {
        status.text = "Conferindo o pacote da NPU (sem download)…"
        WhisperOrtNpuPacote.verificarAgora(this) { estado ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (hardwareChoice(hardware) == WhisperSelectors.Choice.READY) {
                    selectOrtHardware(hardware)
                }
                status.text = when (estado) {
                    is WhisperOrtNpuPacote.Estado.Pronto ->
                        "Pacote da NPU conferido."
                    is WhisperOrtNpuPacote.Estado.Invalido ->
                        "O pacote da NPU está corrompido; nada foi apagado. " +
                            "Use \"Reinstalar aceleração NPU\" quando quiser."
                    is WhisperOrtNpuPacote.Estado.Ausente ->
                        "O pacote da NPU não está instalado."
                }
            }
        }
    }

    /**
     * Executa a ação confirmada: QAIRT (se faltar) e depois o pacote da NPU, com
     * progresso e cancelamento. Nada aqui roda na thread da UI.
     */
    private fun baixarPacoteNpu(hardware: WhisperSelectors.Hardware) {
        if (npuDownloadActive) return
        npuDownloadActive = true
        val qairtInstalado = QairtDependencyManager.isInstalled(this)
        // R115 — só o v3 conta como "instalado" para o plano: com o v2 em disco
        // o download é o pacote inteiro novo.
        val instalado = instaladoNpu()
        val npuInstalado = instalado == WhisperNpuOferta.Instalado.V3
        val atualizacao = instalado == WhisperNpuOferta.Instalado.V2
        val plano = WhisperOrtNpuPacote.planoDeDownload(qairtInstalado, atualizacao)
        val cancelado = AtomicBoolean(false)
        val progresso = DownloadPlanDialog.progresso(
            activity = this,
            plano = plano,
            titulo = if (atualizacao) "Atualizando aceleração NPU" else "Ativando aceleração NPU",
            cancelavel = true,
            negativo = "Cancelar",
            aoCancelar = { cancelado.set(true) },
        )
        status.text = "Baixando o pacote da NPU…"
        Thread {
            val resultado = runCatching {
                if (!qairtInstalado) {
                    QairtDependencyManager.install(this) { p ->
                        runOnUiThread {
                            progresso.atualizarPacote(p.downloaded, p.total, p.stage, p.baixando)
                        }
                    }.getOrThrow()
                }
                if (cancelado.get()) throw WhisperOrtNpuPacote.Cancelado()
                WhisperOrtNpuPacote.instalar(this, cancelado = { cancelado.get() }) { p ->
                    runOnUiThread {
                        progresso.atualizarPacote(p.baixados, p.total, p.fase, p.fase == "baixando")
                    }
                }.getOrThrow()
                WhisperOrtNpuPacote.bytesParaBaixar(qairtInstalado, npuInstalado)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                npuDownloadActive = false
                resultado.fold(
                    onSuccess = { total ->
                        progresso.concluirContinuando(total)
                        selectOrtHardware(hardware)
                        status.text = "Aceleração NPU pronta."
                    },
                    onFailure = { falha ->
                        progresso.fechar()
                        if (cancelado.get() || falha is WhisperOrtNpuPacote.Cancelado) {
                            status.text = "Download da NPU cancelado; a transcrição segue na CPU."
                        } else {
                            val mensagem = falha.message ?: falha.javaClass.simpleName
                            status.text = "Falha ao instalar a NPU: $mensagem (a transcrição segue na CPU)."
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Aceleração NPU")
                                .setMessage(mensagem)
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    },
                )
            }
        }.start()
    }

    override fun onDestroy() {
        // ADENDO 27 §2 — FLUSH do recibo: a UI está morrendo, então a
        // finalização não virá por post. Marca o fato (ausente) e persiste a
        // linha final das tentativas que já têm o terminal, no destino delas.
        runCatching { publicarRecibosPendentesNoDestroy() }
        ortObserverGeneration++
        ortDownload?.cancel()
        ortDownload = null
        ortDownloadDialog?.dismiss()
        ortDownloadDialog = null
        dialogoFallbackEmExibicao?.dismiss()
        dialogoFallbackEmExibicao = null
        modelImportSelection.invalidate()
        // R3/B2: INVALIDA o owner ANTES do cleanup — posts/callbacks tardios
        // deste ciclo de vida morrem no runIfCurrent mesmo sem sucessor (a
        // Activity destruída não recebe evento antigo).
        val dyingGeneration = currentSessionGeneration
        whisperSession.invalidateOwner(dyingGeneration)
        // R4/C3: destroy visível no lab (produção: no-op).
        // R55/B04 — ORIGEM do destroy explícita: `finishing` (usuário/back),
        // `changing_config` (rotação/tema: o dono morre mas o processo fica) e
        // `destroyed`. Sem estes três, "destroy" era um nome só para causas
        // diferentes e a medição de UI não sabia o que estava medindo.
        liveEvent(
            "activity_destroy", dyingGeneration,
            fields = "\"finishing\":$isFinishing," +
                "\"changing_config\":$isChangingConfigurations," +
                "\"destroyed\":$isDestroyed," +
                "\"live_worker\":${liveMicPipeline?.isFinished() == false}"
        )
        // R9/B2: nada de texto final preso na janela de coalescência — o dump
        // final do lab lê o widget do terminal.
        terminalPublisher.flush()
        // R04/Frente B — teardown: descarta transitória pendente (fence).
        liveTranscriptCoalescer?.cancelPending()
        // R5/A3: CANCELAMENTO EFETIVO da sessão que está em inferência/carga —
        // encaminhado ao BINDING do job (por token; inclui init pendente, que
        // registra o pedido e o encaminha quando o owner nasce). Nunca atinge a
        // sucessora; nada de await/join/free na main (cancel é não-bloqueante).
        whisperSession.cancel(dyingGeneration)
        liveEvent(
            "destroy_cancel_forwarded",
            dyingGeneration,
            fields = "\"owner\":${whisperSession.bindingOwnerOf(dyingGeneration)}"
        )
        if (whiteRecordingActive) {
            whiteRecordingActive = false
            try { whiteRecordingAudioRecord?.stop() } catch (_: Throwable) {}
            try { whiteRecordingAudioRecord?.release() } catch (_: Throwable) {}
            whiteRecordingAudioRecord = null
        }
        if (liveMicActive) {
            liveMicActive = false
            try { liveMicAudioRecord?.stop() } catch (_: Throwable) {}
            try { liveMicAudioRecord?.release() } catch (_: Throwable) {}
            // R5/A3: desregistra o handle já liberado — o laço ao vivo confere a
            // identidade no finally e não libera o mesmo AudioRecord duas vezes.
            liveMicAudioRecord = null
        }
        // E1/R2: cancelar é estado distinto do stop — invalida callbacks do
        // caminho ao vivo e descarta pendentes contados; a thread do worker
        // termina sozinha depois do chunk em voo.
        liveMicPipeline?.cancel()
        liveMicPipeline = null
        // R11/D4 — o dono do job morreu: libera lock/notificação AQUI (nunca
        // deixa wake lock órfão se o sistema destruir a Activity do job).
        // R14/B2: destroy da dona NÃO é terminal — o serviço pede o cancel e
        // mantém FGS/wake lock até o worker reconhecer (prazo curto de segurança).
        WhisperJobService.ownerGone(dyingGeneration)
        // R15/B3 — NÃO desregistra: o forwarder é de processo e o cancelamento
        // precisa continuar aceito enquanto o worker drenar. Só a UI é solta.
        JobCancelBridge.detach(this)
        // W01: release assíncrono — nada de esperar liberação do modelo na UI
        // thread. O release leva o TOKEN da sessão que carregou o contexto.
        whisperSession.releaseAsync(dyingGeneration)
        loadedModelCache.clear()
        currentlyLoadedModelKey = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD_AUDIO_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingAudioAction?.invoke()
                pendingAudioAction = null
            } else {
                status.text = "Permissão do microfone necessária para gravação."
                Toast.makeText(this, "Permissão do microfone negada.", Toast.LENGTH_SHORT).show()
                pendingAudioAction = null
            }
        }
    }

    @Deprecated("Deprecated Android callback kept for this legacy XML activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // ORT1/M4 (a): botao PROPRIO da rota ORT. O botao existente e o
        // default do app continuam intocados.
        if (requestCode == REQUEST_PICK_MEDIA_ORT && resultCode == Activity.RESULT_OK) {
            val ortUri = data?.data
            if (ortUri != null) {
                uriEscolhida = ortUri
                // Honra o "forçar whisper.cpp": o botão de caminho alternativo não
                // pode burlar a escolha feita na caixa.
                if (WhisperOrtRoute.isEnabled(this)) {
                    despacharOrt(ortUri, data, selectedModel?.label)
                } else {
                    ultimoDespacho = "CPP:$ortUri"
                    loadPickedMedia(data)
                    transcribeSelectedMedia()
                }
                return
            }
        }
        if (resultCode != Activity.RESULT_OK) return

        when (requestCode) {
            REQUEST_PICK_MEDIA -> data?.let { loadPickedMedia(it) }
            REQUEST_PICK_FOLDER -> data?.let { loadPickedFolder(it) }
            REQUEST_PICK_MODEL -> {
                // R14/E1 — no lab, o Uri do MODELO é entregue pela MESMA callback
                // que o picker real usaria (o caminho SAF do produto, sem
                // exportar o serviço nem contornar a importação).
                val modelUri = WhisperLabSeams.injectedModelUri(this)
                if (modelUri != null) {
                    loadPickedModel(Intent().setData(modelUri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } else {
                    data?.let { loadPickedModel(it) }
                }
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

    private fun showSourceMenu(anchor: View) {
        val density = resources.displayMetrics.density
        val menuView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.ffmpeg_popup_menu_bg)
            addView(sourceMenuItem("Selecionar arquivos") {
                sourcePopup?.dismiss()
                openMediaPicker()
            })
            addView(sourceMenuItem("Selecionar pasta") {
                sourcePopup?.dismiss()
                openFolderPicker()
            })
        }
        sourcePopup = PopupWindow(
            menuView,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            elevation = 0f
            setBackgroundDrawable(getDrawable(android.R.color.transparent))
            showAsDropDown(anchor, 0, (4 * density).toInt(), Gravity.START)
        }
    }

    private fun sourceMenuItem(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setPadding(
                (14 * resources.displayMetrics.density).toInt(),
                0,
                (14 * resources.displayMetrics.density).toInt(),
                0
            )
            background = getDrawable(android.R.color.transparent)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * Fallback de compatibilidade: PERGUNTA antes de usar o whisper.cpp.
     *
     * ORT e o padrao; se ele recusar/falhar (formato, canais, duracao, pacote),
     * o usuario decide. Nunca troca de motor em silencio.
     */
    private fun confirmarFallbackCpp(motivo: String, data: Intent?) {
        if (isFinishing || isDestroyed || data == null) {
            WhisperOrtRoute.avisar(this, "ORT indisponivel: $motivo")
            return
        }
        // Aceitar cria o pedido CPP DESTA entrada com override explícito (a
        // preferência geral continua ORT); recusar não mexe em nada. BUSY, dreno e
        // cancelamento nunca chegam aqui (ver `isFallbackElegivel`).
        val alvo = data.data ?: uriEscolhida ?: return
        val itensConsentidos = selectedItems.toList()
        val modeloConsentido = selectedModel
        val entrada = if (itensConsentidos.size > 1) "este lote" else "este arquivo"
        dialogoFallbackEmExibicao = android.app.AlertDialog.Builder(this)
            .setTitle("Não foi possível usar o ORT")
            .setMessage("$motivo\n\nUsar o whisper.cpp para $entrada?")
            .setPositiveButton("Usar whisper.cpp") { dialogo, _ ->
                if (uriEscolhida == alvo && selectedItems == itensConsentidos && selectedModel == modeloConsentido) {
                    cppParaEstaEntrada = alvo
                    transcribeSelectedMedia()
                } else {
                    status.text = "A seleção mudou. Inicie a transcrição novamente."
                }
                dialogo.dismiss()
                dialogoFallbackEmExibicao = null
            }
            .setNegativeButton("Cancelar") { dialogo, _ ->
                dialogo.dismiss()
                dialogoFallbackEmExibicao = null
            }
            .setOnCancelListener { dialogoFallbackEmExibicao = null }
            .show()
    }

    private fun loadPickedMedia(data: Intent) {
        // Congela a escolha real: o despacho ORT e o CPP passam a ver o MESMO
        // arquivo, em vez de "A por intent, B na tela".
        uriEscolhida = data.data ?: data.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        selectedItems.clear()
        data.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                addSelectedUri(clip.getItemAt(index).uri, data.flags)
            }
        } ?: data.data?.let { addSelectedUri(it, data.flags) }

        if (selectedItems.isEmpty()) return

        uriEscolhida = selectedItems.first().uri
        selectedFileView.text = selectedSummary()
        selectedFileView.visibility = View.VISIBLE
        buttonSelectOutputFolder.visibility = View.VISIBLE
        arrowInputOutput.visibility = View.VISIBLE
        if (preSelectedOutputDirUri != null) {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        } else {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        }
        buttonModel.visibility = View.VISIBLE
        buttonLanguage.visibility = View.VISIBLE
        buttonBackend.visibility = View.VISIBLE
        buttonTranscribe.visibility = View.VISIBLE
        status.text = "Mídia selecionada."
        clearOutput()
        updateTranscribeEnabled()
        // A mídia não muda o modelo escolhido. Só o laboratório pode aplicar
        // uma seleção pendente depois de receber a mídia.
        runCatching { WhisperLabSeams.applyPendingModelSelection(this) }
    }

    private fun loadPickedFolder(data: Intent) {
        val treeUri = data.data ?: return
        try {
            if (data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: SecurityException) {
        }

        val folder = DocumentFile.fromTreeUri(this, treeUri)
        if (folder == null || !folder.isDirectory) {
            Toast.makeText(this, "Não consegui abrir essa pasta.", Toast.LENGTH_SHORT).show()
            return
        }

        selectedItems.clear()
        folder.listFiles()
            .filter { it.isFile && isAudioOrVideo(it.type.orEmpty(), it.name.orEmpty()) }
            .sortedBy { it.name.orEmpty().lowercase(Locale.US) }
            .forEach { file ->
                selectedItems += MediaItem(file.uri, file.name ?: "midia_${selectedItems.size + 1}")
            }

        if (selectedItems.isEmpty()) {
            Toast.makeText(this, "A pasta escolhida não tem áudio ou vídeo reconhecido.", Toast.LENGTH_SHORT).show()
            return
        }

        uriEscolhida = selectedItems.first().uri
        selectedFileView.text = selectedSummary()
        selectedFileView.visibility = View.VISIBLE
        buttonSelectOutputFolder.visibility = View.VISIBLE
        arrowInputOutput.visibility = View.VISIBLE
        if (preSelectedOutputDirUri != null) {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
        } else {
            buttonSelectOutputFolder.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        }
        buttonModel.visibility = View.VISIBLE
        buttonLanguage.visibility = View.VISIBLE
        buttonBackend.visibility = View.VISIBLE
        buttonTranscribe.visibility = View.VISIBLE
        status.text = "Mídia selecionada."
        clearOutput()
        updateTranscribeEnabled()
    }

    private fun addSelectedUri(uri: Uri, flags: Int) {
        try {
            contentResolver.takePersistableUriPermission(uri, flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        val name = MediaUriSupport.queryDisplayName(contentResolver, uri) ?: "audio_${selectedItems.size + 1}"
        selectedItems += MediaItem(uri, name)
    }

    private fun selectedSummary(): String {
        return if (selectedItems.size == 1) {
            selectedItems.first().name
        } else {
            "${selectedItems.size} arquivos: ${selectedItems.take(3).joinToString(", ") { it.name }}"
        }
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
        val downloadsUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:${Environment.DIRECTORY_DOWNLOADS}"
        )
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, downloadsUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_FOLDER)
    }

    /**
     * R14/E1 — Importação de modelo pelo fluxo REAL, disparada pelo lab.
     * Usa a MESMA função do produto ([loadPickedModel]): mesma leitura de
     * tamanho, mesmo hash, mesma cópia atômica, mesmo sidecar de identidade.
     * O shell não consegue navegar o DocumentsUI do SAF, então o lab entrega o
     * Uri — o resto do caminho é o do produto, sem atalho.
     */
    fun labImportModel(uri: android.net.Uri) {
        liveEvent("model_import_injected", currentSessionGeneration,
            fields = "\"uri\":\"$uri\"")
        loadPickedModel(Intent().setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun openModelPicker() {
        // R14/E1 — no lab, o Uri do modelo é entregue SEM abrir o SAF (o shell
        // não consegue navegar o DocumentsUI): a MESMA rota de importação do
        // produto é usada (`loadPickedModel`), com a mesma callback.
        val injected = runCatching { WhisperLabSeams.injectedModelUri(this) }
            .onFailure { Log.w(TAG, "seam de modelo indisponivel: $it") }
            .getOrNull()
        Log.i(TAG, "openModelPicker: injected=$injected")
        if (injected != null) {
            liveEvent("model_import_injected", currentSessionGeneration,
                fields = "\"uri\":\"$injected\"")
            loadPickedModel(Intent().setData(injected)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "application/x-binary", "*/*"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_MODEL)
    }

    private fun loadPickedModel(data: Intent) {
        val uri = data.data ?: return
        val name = MediaUriSupport.queryDisplayName(contentResolver, uri)?.takeIf { it.lowercase(Locale.US).endsWith(".bin") }
            ?: "modelo_${System.currentTimeMillis()}.bin"
        val destination = File(modelsDir(), name)
        val importToken = modelImportSelection.beginImport()
        Thread {
            try {
                if (!modelImportSelection.isCurrent(importToken)) throw CancellationException("importação substituída")
                modelsDir().mkdirs()
                val sourceSize = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                val identitySidecar = ModelImportSupport.identityFile(destination)
                val existing = ModelImportSupport.readIdentity(identitySidecar)
                // R18/A2 — sha do arquivo PUBLICADO (COPY calcula; REUSE lê o sidecar).
                var publicadoSha: String? = null
                val sourceSha = if (destination.isFile && existing != null && sourceSize > 0L && existing.second == sourceSize) {
                    contentResolver.openInputStream(uri)?.use { ModelImportSupport.sha256(it) }
                } else {
                    null
                }
                var freeBytes = -1L
                val decision = ModelImportSupport.importDecision(
                    destination,
                    existing,
                    sourceSha,
                    sourceSize,
                ) {
                    freeBytes = destination.parentFile?.usableSpace ?: -1L
                    freeBytes
                }
                when (decision) {
                    ModelImportSupport.ImportDecision.REUSE -> Unit
                    ModelImportSupport.ImportDecision.INSUFFICIENT_SPACE -> {
                        throw IOException("espaço insuficiente para importar o modelo: precisa " +
                            "${sourceSize / (1024 * 1024)} MB, livre ${freeBytes / (1024 * 1024)} MB")
                    }
                    ModelImportSupport.ImportDecision.COPY -> {
                    val tmp = ModelImportSupport.partFile(destination)
                    try {
                        val sha = contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(tmp).use { output ->
                                val digest = ModelImportSupport.copyAndDigest(input, output)
                                output.fd.sync()
                                digest
                            }
                        } ?: throw IllegalStateException("não consegui abrir o modelo selecionado")
                        if (sourceSize > 0L && tmp.length() != sourceSize) {
                            throw IOException("tamanho copiado difere da origem: ${tmp.length()} != $sourceSize")
                        }
                        ModelImportSupport.publishAtomically(
                            part = tmp,
                            destination = destination,
                            identity = sha to tmp.length(),
                            commitIfCurrent = { action -> modelImportSelection.runIfCurrent(importToken, action) },
                            atomicMove = { source, target ->
                                synchronized(modelLoadLock) { Os.rename(source.absolutePath, target.absolutePath) }
                            },
                        )
                        publicadoSha = sha
                    } catch (e: Throwable) {
                        tmp.delete()
                        throw e
                    }
                }
                }
                if (publicadoSha == null) publicadoSha = existing?.first
                val model = WhisperModel(name.removeSuffix(".bin"), name, destination, null)
                runOnUiThread {
                    // R18/A2 — PUBLICAR não é SELECIONAR. Só emite "selecionado"
                    // quando o callback corrente aceitou; stale/recusa vira
                    // evento próprio, com o motivo.
                    val aplicada = modelImportSelection.selectIfCurrent(importToken) { applyModelSelection(model) }
                    val campos = "\"name\":\"$name\",\"bytes\":${destination.length()}," +
                        "\"sha256\":\"${publicadoSha ?: ""}\",\"applied\":$aplicada,\"token\":$importToken"
                    if (aplicada) {
                        liveEvent("model_import_selected", currentSessionGeneration, fields = campos)
                        // compatibilidade com o consumo antigo do lab
                        liveEvent("model_imported", currentSessionGeneration,
                            fields = "\"name\":\"$name\",\"bytes\":${destination.length()}," +
                                "\"sha256\":\"${publicadoSha ?: ""}\"")
                    } else {
                        Log.i(TAG, "Ignoring stale model import selection: $name")
                        liveEvent("model_import_stale", currentSessionGeneration,
                            fields = campos + ",\"motivo\":\"callback_obsoleto\"")
                    }
                }
            } catch (_: CancellationException) {
                Log.i(TAG, "Model import superseded: $name")
            } catch (e: Throwable) {
                Log.e(TAG, "Could not import model", e)
                // R14/E1 — o erro da importação precisa ser OBSERVÁVEL pelo
                // ensaio (o logcat some na rotação).
                liveEvent("model_import_failed", currentSessionGeneration,
                    fields = "\"error\":\"${e.javaClass.simpleName}: ${e.message}\",\"name\":\"$name\"")
                runOnUiThread {
                    if (modelImportSelection.isCurrent(importToken)) {
                        status.text = "Erro ao importar modelo: ${e.message ?: "falha inesperada"}"
                    }
                }
            }
        }.start()
    }

    private fun isAudioOrVideo(mime: String, name: String): Boolean {
        val lowerName = name.lowercase(Locale.US)
        return mime.startsWith("audio/") ||
            mime.startsWith("video/") ||
            lowerName.endsWith(".mp3") ||
            lowerName.endsWith(".wav") ||
            lowerName.endsWith(".m4a") ||
            lowerName.endsWith(".aac") ||
            lowerName.endsWith(".ogg") ||
            lowerName.endsWith(".flac") ||
            lowerName.endsWith(".mp4") ||
            lowerName.endsWith(".mkv") ||
            lowerName.endsWith(".mov") ||
            lowerName.endsWith(".avi") ||
            lowerName.endsWith(".webm")
    }

    private fun supportsVulkanCompute(): Boolean {
        return packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE)
    }

    private fun showLanguageMenu() {
        PopupMenu(this, buttonLanguage).apply {
            val ort = WhisperOrtRoute.isEnabled(this@WhisperActivity)
            WhisperLanguage.values().forEach { language ->
                val indisponivel = ort && language.code !in setOf("pt", "en", "es")
                menu.add(if (indisponivel) "${language.label} — só Whisper.cpp" else language.label)
                    .isEnabled = !indisponivel
            }
            setOnMenuItemClickListener { item ->
                selectedLanguage = WhisperLanguage.values().first { it.label == item.title.toString() }
                buttonLanguage.text = selectedLanguage.shortLabel
                true
            }
            show()
        }
    }

    private fun showModelMenu() {
        val models = officialModels()
        PopupMenu(this, buttonModel).apply {
            models.forEachIndexed { index, model ->
                val display = if (DownloadFileStorage.isComplete(model.file, model.bytes)) "✓ ${model.label}" else model.label
                menu.add(0, index + 1, 0, display)
            }
            menu.add(0, models.size + 1, 0, "Selecionar arquivo de modelo...")
            setOnMenuItemClickListener { item ->
                val itemId = item.itemId
                if (itemId == models.size + 1) {
                    openModelPicker()
                    return@setOnMenuItemClickListener true
                }
                val model = models.getOrNull(itemId - 1) ?: return@setOnMenuItemClickListener true
                if (DownloadFileStorage.isComplete(model.file, model.bytes)) {
                    selectModel(model)
                } else {
                    confirmModelDownload(model)
                }
                true
            }
            show()
        }
    }

    private fun selectModel(model: WhisperModel) {
        modelImportSelection.invalidate()
        applyModelSelection(model)
    }

    private fun applyModelSelection(model: WhisperModel) {
        selectedModel = model
        buttonModel.text = model.label
        selectorPrefs.edit().putString(WhisperSelectors.PREF_SELECTED_MODEL, model.label).apply()
        status.text = "${model.label} pronto."
        updateTranscribeEnabled()
    }

    private fun confirmModelDownload(model: WhisperModel) {
        val url = model.downloadUrl ?: return
        // O diálogo ANTES não dizia tamanho nenhum — e o v3Turbo são 1,6 GB.
        DownloadPlanDialog.confirmar(
            activity = this,
            plano = DownloadSizeFormat.Plano(
                rotulo = "Modelo Whisper ${model.label}",
                arquivos = listOf(
                    DownloadSizeFormat.Arquivo(model.fileName, model.bytes, jaBaixado = DownloadFileStorage.isComplete(model.file, model.bytes))
                ),
            ),
            negativo = "Cancelar",
            positivo = "Baixar",
            prefacio = "Ainda não temos o modelo ${model.label} no aparelho.",
            sufixo = "Baixar agora?",
        ) {
            downloadModelWithProgress(
                    label = model.label,
                    url = url,
                    destination = model.file
                ) { selectModel(model) }
        }
    }

    private fun vadSelection() = LocalVad.Selection(
        LocalVad.Mode.fromPreference(selectorPrefs.getString("vad_mode", null)),
        selectorPrefs.getInt("vad_level", 1).coerceIn(LocalVad.levels),
    )

    private fun showVadMenu() {
        PopupMenu(this, buttonVad).apply {
            LocalVad.addModes(this, separateLevel = false) { mode, level ->
                selectorPrefs.edit().putString("vad_mode", mode.preferenceKey)
                    .putInt("vad_level", level ?: vadSelection().level).apply()
                refreshSelectors()
            }
            show()
        }
    }

    private fun showEngineMenu() {
        PopupMenu(this, buttonEngine).apply {
            for ((label, ort) in listOf("Onnx RT" to true, "Whisper.cpp" to false)) {
                menu.add(label).setOnMenuItemClickListener {
                    WhisperOrtRoute.setEnabled(this@WhisperActivity, ort)
                    updateTranscribeEnabled()
                    true
                }
            }
            show()
        }
    }

    private fun showThreadsMenu() {
        PopupMenu(this, buttonThreads).apply {
            for (threads in WhisperOrtRoute.THREADS_MIN..WhisperOrtRoute.THREADS_MAX) {
                menu.add(threads.toString()).setOnMenuItemClickListener {
                    WhisperOrtRoute.setThreads(this@WhisperActivity, threads)
                    refreshSelectors()
                    true
                }
            }
            show()
        }
    }

    private fun admittedNpu(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            WhisperOrtHtpAdmissao.socDe(Build.SOC_MODEL)?.habilitado == true &&
            WhisperOrtHtpAdmissao.fabricanteAdmitido(Build.SOC_MANUFACTURER)

    private fun verifiedNpuVersion(): Int {
        if (!QairtDependencyManager.isInstalled(this)) return 0
        val check = runCatching { WhisperOrtNpuPacote.conferenciaRapida(this) }.getOrNull()
        if (check !is WhisperOrtNpuPacote.Conferencia.Ok) return 0
        return if (check.manifesto.pontaAPonta) 3 else 2
    }

    /**
     * Modelo EFETIVO que o despacho usaria para o modelo do BOTÃO.
     *
     * R124/T02 — o rótulo, o menu e o despacho têm de decidir pelo mesmo
     * modelo. `modeloParaPedido(botão)` ou, quando ele é nulo (pedido sem
     * pacote ORT), o turbo, que é o único modelo que a oferta consentida
     * deixa rodar. Usar o modelo do BOTÃO aqui era o defeito da revisão
     * R123 §3: `tiny` no botão + turbo aceito dava `CPU` no lugar da NPU.
     */
    private fun modeloEfetivoDoDespacho(): String? = WhisperSelectors.modeloEfetivoDoBotao(
        selectedModel?.label,
        WhisperOrtModelCatalog::modeloParaPedido,
    )

    private fun hardwareChoice(hardware: WhisperSelectors.Hardware): WhisperSelectors.Choice {
        val modelo = modeloEfetivoDoDespacho()
        return WhisperSelectors.choiceParaModelo(
            modeloEfetivo = modelo,
            hardware = hardware,
            admitted = admittedNpu(),
            turboVerificado = verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, modelo),
        )
    }

    /**
     * Hardware da TELA (rótulo e menu): o mesmo que o despacho usaria.
     *
     * R124/T02 — antes calculava o "turbo" pelo `selectedModel`; agora pelo
     * modelo EFETIVO do despacho ([modeloEfetivoDoDespacho]).
     */
    private fun ortHardware(): WhisperSelectors.Hardware {
        val modelo = modeloEfetivoDoDespacho()
        return WhisperSelectors.effectiveParaModelo(
            WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null)),
            admittedNpu(),
            modelo,
            verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, modelo),
        )
    }

    /**
     * Hardware de um JOB: sempre pelo modelo EFETIVO resolvido no despacho.
     *
     * R124/T02 — o despacho chamava `ortHardware()`, que decide pelo modelo do
     * BOTÃO. Com `tiny` no botão e o turbo aceito pela oferta, o job rodava o
     * turbo e viajava `hardware = CPU`: a NPU da 81 se perdia na atualização
     * (revisão R123 §3). O modelo e o hardware saem da mesma resolução.
     */
    private fun hardwareDoJob(modeloEfetivo: String?): WhisperSelectors.Hardware =
        WhisperSelectors.effectiveParaModelo(
            WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null)),
            admittedNpu(),
            modeloEfetivo,
            verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, modeloEfetivo),
        )

    /**
     * Despacho da rota ORT a partir da TELA — o método que a tela usa.
     *
     * R124/T03 — a célula do aparelho precisa despachar pelo MESMO caminho da
     * tela (resolver o modelo efetivo e chamar [WhisperOrtRoute.transcribe]),
     * sem passar pelo seletor de arquivos. `@VisibleForTesting` só existe para
     * dar esse acesso; a produção chega aqui pelo picker, pelo botão ORT e pelo
     * intent, como antes.
     *
     * [aoTerminar] recebe o `Result` final; em produção, `null` — a tela trata
     * o resultado pelo seu próprio observador.
     */
    @VisibleForTesting
    internal fun despacharOrtParaTeste(
        uri: android.net.Uri,
        modeloPedido: String?,
        modeloEfetivoConsentido: String? = null,
        aoTerminar: ((WhisperOrtRoute.Result) -> Unit)? = null,
    ): WhisperOrtAdmission.Job? {
        observadorDeTeste = aoTerminar
        despacharOrt(uri, null, modeloPedido, modeloEfetivoConsentido)
        // `despacharOrt` guarda o job aceito em `jobOrtNaTela`; a recusa na porta
        // não cria job e devolve `null`.
        return jobOrtNaTela
    }

    /** Observador da célula (R124/T03); `null` em produção. */
    private var observadorDeTeste: ((WhisperOrtRoute.Result) -> Unit)? = null

    /** Job ORT que a tela está acompanhando agora (`null` = nenhum em voo). */
    @VisibleForTesting
    internal fun jobOrtDaTelaParaTeste(): WhisperOrtAdmission.Job? = jobOrtNaTela

    private fun selectOrtHardware(hardware: WhisperSelectors.Hardware) {
        selectorPrefs.edit().putString("ort_hardware", hardware.name).apply()
        refreshSelectors()
    }

    private fun recusarNpu() {
        npuDialogoAberto = false
        selectOrtHardware(WhisperSelectors.Hardware.CPU)
        status.text = "A transcrição segue na CPU."
    }

    private fun refreshSelectors() {
        // ASW5E §2.5 — a tela de perfis lê a seleção real do produto; registra o
        // modelo escolhido junto com o hardware (`ort_hardware`).
        selectedModel?.label?.let {
            selectorPrefs.edit().putString(WhisperSelectors.PREF_SELECTED_MODEL, it).apply()
        }
        val ort = WhisperOrtRoute.isEnabled(this)
        buttonEngine.text = if (ort) "Onnx RT" else "Whisper.cpp"
        buttonBackend.text = if (ort) rotuloHardwareDaTela() else selectedBackend.shortLabel
        buttonThreads.text = getString(R.string.whisper_threads_value, WhisperOrtRoute.threadsEfetivos(this))
        buttonVad.text = vadSelection().label
        cppDecodingControls.visibility = if (ort) View.GONE else View.VISIBLE
        refreshPreviewBlocksSection()
    }

    /**
     * ASW7A2 §2.2 — admissão de rota do modo prévia (função pura) para o
     * modelo selecionado e a rota efetiva da tela (motor + hardware).
     */
    private fun previewBlocksAdmission(
        modelLabel: String? = selectedModel?.label,
        probeFilterVad: Boolean = true,
    ):
        br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission {
        val ort = WhisperOrtRoute.isEnabled(this)
        val hardwareLabel = if (ort) {
            val catalogo = WhisperSelectors.catalogModelForLabel(modelLabel)
            WhisperSelectors.effectiveParaModelo(
                saved = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null)),
                admitted = admittedNpu(),
                modeloEfetivo = catalogo,
                verifiedVersion = verifiedNpuVersion(),
                floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, catalogo),
            ).label
        } else null
        val rota = PreviewBlockRouteAdmission.decideForSelection(modelLabel, ort, hardwareLabel)
        // ASW7D2 §3.2 + ASW7E §2.1 — o detector da regra escolhida entra na
        // MESMA admissão: modelo/função nativa ausente ⇒ modo indisponível com
        // motivo, sessão no ao vivo atual, escolha gravada intacta
        // (StreamingEmuladoDecision).
        return PreviewDetectorAvailability.combine(rota, previewDetectorAvailability(probeFilterVad))
    }

    /**
     * ASW7E §2.1 — estado do detector da regra única na admissão do modo.
     *
     * A sonda de presença de `filterVad` chama o JNI com caminhos vazios: o
     * `read_wav` falha antes de qualquer contexto e o símbolo ausente continua
     * lançando `UnsatisfiedLinkError` (capturado aqui); não toca o modelo nem
     * o `g_mutex` de inferência.
     */
    private fun previewDetectorAvailability(probeFilterVad: Boolean = true): PreviewDetectorAvailability.State {
        val regra = PreviewSpeechRuleSettings.SELECTED
        val modeloPresente = runCatching {
            val f = NativeDependencyManager.sileroModelFile(this)
            f.isFile && f.length() > 100_000L
        }.getOrDefault(false)
        val filterVadPresente = if (PreviewDetectorAvailability.kind(regra) ==
            PreviewDetectorAvailability.Kind.BLOCK_FILTER && probeFilterVad
        ) {
            runCatching {
                WhisperNative.filterVad("", "", "", 1, 1)
                true
            }.getOrDefault(false)
        } else true
        return PreviewDetectorAvailability.check(regra, modeloPresente, filterVadPresente)
    }

    /** ADENDO ASW7D-01/02 — preferência lembrada em `SharedPreferences("whisper")`. */
    private fun streamingEmuladoPref(): StreamingEmuladoPreference.Store =
        StreamingEmuladoPreference.Store(
            hasStored = { selectorPrefs.contains(WhisperPreviewModeSettings.KEY) },
            readStored = {
                selectorPrefs.getBoolean(
                    WhisperPreviewModeSettings.KEY, WhisperPreviewModeSettings.DEFAULT,
                )
            },
            writeStored = { value ->
                selectorPrefs.edit().putBoolean(WhisperPreviewModeSettings.KEY, value).apply()
            },
        )

    /** ADENDO ASW7D-02 §2.2 — botão "?" no padrão existente (diálogo com OK). */
    private fun showStreamingEmuladoHelp() {
        AlertDialog.Builder(this)
            .setTitle(StreamingEmuladoHelp.TITLE)
            .setMessage(StreamingEmuladoHelp.text(
                previewBlocksAdmission(probeFilterVad = streamingEmuladoPref().current()),
            ))
            .setPositiveButton("OK", null)
            .show()
    }

    /**
     * ASW7A §2.1 + ASW7A2 §2.2 + ADENDOS ASW7D-01/02 — a checkbox "Streaming
     * emulado" só aparece com um Whisper LOCAL selecionado e só fica habilitada
     * quando a admissão por rota diz DISPONÍVEL (custo de bloco medido e dentro
     * do critério); o motivo vai no mesmo TextView de ajuda e o "?" abre o texto
     * completo. A checkbox desabilitada por rota NÃO altera a preferência
     * gravada (a escolha é lembrada e volta a valer em rota disponível).
     */
    private fun refreshPreviewBlocksSection() {
        if (!::livePreviewBlocksSection.isInitialized || !::checkboxLivePreviewBlocks.isInitialized) return
        val label = selectedModel?.label
        val show = WhisperPreviewModeSettings.shouldShow(label)
        livePreviewBlocksSection.visibility = if (show) View.VISIBLE else View.GONE
        val checked = streamingEmuladoPref().current()
        if (checkboxLivePreviewBlocks.isChecked != checked) checkboxLivePreviewBlocks.isChecked = checked
        val admission = previewBlocksAdmission(label, probeFilterVad = checked)
        val controlsEnabled = !isBusy && !whiteRecordingActive && !whiteRecordingFinishing && !liveMicActive &&
            jobOrtNaTela == null
        checkboxLivePreviewBlocks.isEnabled = controlsEnabled && admission.available
        checkboxLivePreviewBlocks.alpha = if (checkboxLivePreviewBlocks.isEnabled) 1f else 0.45f
        val help = findViewById<TextView>(R.id.live_preview_blocks_help)
        help.text = when {
            admission.available -> WhisperPreviewModeSettings.HELP
            show -> "${WhisperPreviewModeSettings.HELP}\n${admission.displayText()}"
            else -> WhisperPreviewModeSettings.HELP
        }
    }

    /**
     * O1-R3/B3 (resíduo da O1-R1) — RÓTULO do hardware na tela.
     *
     * Com `HYBRID` salvo em modelo MENOR o rótulo mostrava `CPU`: a escolha do
     * usuário desaparecia da UI. O rótulo sai da MESMA decisão do despacho
     * ([WhisperHybridDecision.resolver]): `NPU→CPU (indisponível para <modelo>)`,
     * nunca `CPU` por conversão silenciosa.
     */
    private fun rotuloHardwareDaTela(): String {
        val modelo = modeloEfetivoDoDespacho()
        return WhisperHybridDecision.rotuloTela(
            modeloEfetivo = modelo,
            salvo = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null)),
            admitted = admittedNpu(),
            turboVerificado = verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, modelo),
        )
    }

    /** O1-R3/B3 — a escolha HYBRID está inválida para o modelo efetivo? */
    private fun recusaHibridaDoModelo(): WhisperHybridDecision.Saida.Recusa? {
        val modelo = modeloEfetivoDoDespacho()
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = modelo,
            salvo = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null)),
            admitted = admittedNpu(),
            turboVerificado = verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, modelo),
        )
        return saida as? WhisperHybridDecision.Saida.Recusa
    }

    private fun showBackendMenu() {
        PopupMenu(this, buttonBackend).apply {
            if (WhisperOrtRoute.isEnabled(this@WhisperActivity)) {
                // O1-R3/B3 — a entrada `HYBRID` em modelo MENOR mostra o estado
                // real (`NPU→CPU (indisponível para <modelo>)`), nunca o rótulo
                // genérico com motivo de outra escolha.
                val recusaHibrida = recusaHibridaDoModelo()
                for (hardware in WhisperSelectors.Hardware.entries) {
                    val choice = hardwareChoice(hardware)
                    val reason = choice.reason
                    val hibridaInvalida =
                        hardware == WhisperSelectors.Hardware.HYBRID && recusaHibrida != null
                    val label = when {
                        hibridaInvalida -> rotuloHardwareDaTela()
                        reason == null -> hardware.label
                        else -> "${hardware.label} — $reason"
                    }
                    menu.add(label).setEnabled(!hibridaInvalida && reason == null)
                        .setOnMenuItemClickListener {
                        when (hardwareChoice(hardware)) {
                            WhisperSelectors.Choice.READY -> selectOrtHardware(hardware)
                            WhisperSelectors.Choice.DOWNLOAD -> {
                                selectOrtHardware(WhisperSelectors.Hardware.CPU)
                                val modeloDoPacote = modeloEfetivoDoDespacho()
                                if (WhisperNpuFloatPacotes.contratoComPacote(modeloDoPacote) != null) {
                                    oferecerAceleracaoNpuFloat(modeloDoPacote!!)
                                } else {
                                    oferecerAceleracaoNpu(hardware)
                                }
                            }
                            else -> refreshSelectors()
                        }
                        true
                    }
                }
            } else {
                for (kind in WhisperBackendDisponibilidade.ativos) {
                    val backend = WhisperBackend.entries.first { it.nativeKind == kind }
                    menu.add(backend.shortLabel).setOnMenuItemClickListener {
                        if (backend == WhisperBackend.VULKAN && !supportsVulkanCompute()) {
                            status.text = "Este aparelho não anuncia suporte a Vulkan Compute."
                        } else {
                            selectedBackend = backend
                            refreshSelectors()
                        }
                        true
                    }
                }
            }
            show()
        }
    }

    /**
     * Publica o desfecho da rota ORT na ferramenta.
     *
     * Texto COMPLETO, não um toast de 200 caracteres. CANCELLED, PARTIAL e ERROR
     * aparecem com o rótulo real: um resultado parcial nunca é apresentado como
     * sucesso integral.
     */
    private fun publicarResultadoOrt(resultado: WhisperOrtRoute.Result) {
        // §4 — OBSERVADOR: resultado de uma tela que já morreu não pode escrever em
        // view morta nem confirmar entrega. O recibo fica pendente para a próxima
        // Activity recuperar (recuperarEntregasPendentes).
        if (isFinishing || isDestroyed) return
        // ASW7A §2.8 — o produto não ficava com o status preso em "ORT: lendo
        // áudio…" depois do worker: o desfecho vira texto final aqui (puro e
        // testado em `WhisperOrtStatusTextTest`).
        status.text = when (resultado) {
            is WhisperOrtRoute.Result.Done ->
                WhisperOrtStatusText.forDone(resultado.outcome, resultado.text.length)
            is WhisperOrtRoute.Result.Cancelled ->
                WhisperOrtStatusText.forCancelled(resultado.partial)
            is WhisperOrtRoute.Result.Refused ->
                WhisperOrtStatusText.forRefused(resultado.reason)
            is WhisperOrtRoute.Result.Failed ->
                WhisperOrtStatusText.forFailed(resultado.reason)
        }
        // R12/§3 — resumo do job ORT: sai do PRÓPRIO resultado (identidade do
        // job), nunca da seleção atual; campos ausentes viram "indisponível".
        run {
            val concluidos: Int
            val total: Int
            val statusResumo: WhisperResumoStatus
            when (resultado) {
                // R13/§2 — o status sai do TERMINAL real, não de "qualquer coisa
                // diferente de SUCCESS vira 1". Só SUCCESS conta fonte concluída.
                is WhisperOrtRoute.Result.Done -> {
                    total = 1
                    when (resultado.outcome) {
                        "SUCCESS" -> {
                            concluidos = 1
                            statusResumo = WhisperResumoStatus.CONCLUIDO
                        }
                        "NO_SPEECH" -> {
                            concluidos = 0
                            statusResumo = WhisperResumoStatus.PARCIAL
                        }
                        // ASW4B — parcial não é erro: é execução concluída com
                        // retenção declarada; não conta fonte concluída.
                        "PARTIAL" -> {
                            concluidos = 0
                            statusResumo = WhisperResumoStatus.PARCIAL
                        }
                        else -> {
                            concluidos = 0
                            statusResumo = WhisperResumoStatus.ERRO
                        }
                    }
                }
                // R13/§2 — CANCELADO não declara fonte concluída. `audioMillis`
                // aqui é o PCM INTEIRO da entrada, não o que foi processado:
                // vira `indisponível` em vez de virar "áudio transcrito".
                is WhisperOrtRoute.Result.Cancelled -> {
                    concluidos = 0; total = 1; statusResumo = WhisperResumoStatus.CANCELADO
                }
                else -> {
                    concluidos = 0; total = 1; statusResumo = WhisperResumoStatus.ERRO
                }
            }
            val audio = when (resultado) {
                is WhisperOrtRoute.Result.Done ->
                    resultado.audioMillis.takeIf { resultado.outcome == "SUCCESS" }
                is WhisperOrtRoute.Result.Cancelled -> null
                else -> null
            }
            val tempo = when (resultado) {
                is WhisperOrtRoute.Result.Done -> resultado.millis
                is WhisperOrtRoute.Result.Cancelled -> resultado.millis
                else -> null
            }
            val modeloResumo = when (resultado) {
                is WhisperOrtRoute.Result.Done -> resultado.modelLabel
                is WhisperOrtRoute.Result.Cancelled -> resultado.modelLabel
                else -> null
            }
            val hw = when (resultado) {
                is WhisperOrtRoute.Result.Done -> resultado.hardwareLabel
                is WhisperOrtRoute.Result.Cancelled -> resultado.hardwareLabel
                // R13/§2 — Refused NÃO prova execução em CPU: fica desconhecido.
                else -> null
            }
            mostrarResumo(modeloResumo, hw, concluidos, total, audio, tempo, statusResumo)
        }
        val rotulo = when (resultado) {
            is WhisperOrtRoute.Result.Done -> resultado.outcome
            is WhisperOrtRoute.Result.Cancelled -> if (resultado.partial) "CANCELLED (parcial)" else "CANCELLED"
            is WhisperOrtRoute.Result.Refused -> "RECUSADO"
            is WhisperOrtRoute.Result.Failed -> "ERRO"
        }
        val texto = when (resultado) {
            is WhisperOrtRoute.Result.Done -> resultado.text
            is WhisperOrtRoute.Result.Cancelled -> resultado.text
            else -> ""
        }
        val detalhe = when (resultado) {
            is WhisperOrtRoute.Result.Refused -> resultado.reason
            is WhisperOrtRoute.Result.Failed -> resultado.reason
            else -> null
        }
        // O grupo começa GONE no layout: preencher o TextView sem exibir o container
        // não mostra nada ao usuário (defeito apontado no adendo 10).
        findViewById<android.view.View?>(R.id.live_transcript_container)?.visibility = View.VISIBLE
        findViewById<android.view.View?>(R.id.live_transcript_clipboard_actions)?.visibility = View.VISIBLE
        findViewById<android.widget.TextView?>(R.id.live_transcript_text)?.text = texto
        val hardware = when (resultado) {
            is WhisperOrtRoute.Result.Done -> resultado.hardwareLabel
            is WhisperOrtRoute.Result.Cancelled -> resultado.hardwareLabel
            else -> null
        }
        val rota = hardware?.let { "ORT/$it" } ?: "ORT"
        val resumo = "$rota [$rotulo] ${texto.length} caracteres"
        // O1-R2 (DEF-WCPP-009) — a rota de arquivo ORT também publica a sessão
        // de saída (texto + transcricoes.txt/html + log + terminal + saida.json),
        // com a identidade do RECIBO: jobId/geração/SHA da entrada. Antes, o
        // Exportar/Salvar depois de uma transcrição ORT morria em silêncio.
        if (texto.isNotBlank()) {
            val reciboDaSaida = resultado.recibo
            publicarSaidaDaRota(
                origem = WhisperSaidaSessao.Origem.ARQUIVO,
                jobId = reciboDaSaida?.jobId ?: "ort-sem-recibo",
                geracao = reciboDaSaida?.generation ?: currentSessionGeneration,
                texto = texto,
                logLinhas = listOf("rota=$rota", "outcome=$rotulo", "hardware=${hardware ?: "?"}"),
            )
        }
        WhisperOrtRoute.avisar(this, detalhe?.let { "$resumo - $it" } ?: resumo)
        // Recibo da PRÓPRIA tentativa (não o global): o global confirmava o job mais
        // recente e deixava o exibido pendente. Terminais sem texto (NO_SPEECH,
        // cancel antes do 1º token, erro) também são entrega válida. A identidade
        // (recibo deste job) já foi conferida pelo chamador, ANTES de qualquer
        // escrita — aqui só se entrega e confirma.
        val recibo = resultado.recibo
        if (recibo == null) {
            // Recusa na porta não publica terminal: nada a persistir, nada a avisar
            // além do motivo já exibido. Done/Cancelled sem recibo é falha de
            // entrega e fica observável.
            if (resultado is WhisperOrtRoute.Result.Done || resultado is WhisperOrtRoute.Result.Cancelled) {
                WhisperOrtRoute.avisar(this, "resultado NAO persistido (entrega falhou)")
            }
        } else {
            WhisperOrtRoute.confirmarEntrega(this, recibo)
        }
        // O1-R3/B1 (DEF-WCPP-015) — terminal da rota ORT sem sessão publicada
        // (recusa, falha, cancelamento ou texto vazio): as ações continuam
        // recusando com o motivo do terminal; a sessão anterior não volta.
        if (texto.isBlank()) {
            encerrarSaidaSemSessao(detalhe ?: "Resultado ORT sem texto: $rotulo")
        }
    }

    /**
     * Adendo 17 §1 — ativa o pacote do modelo efetivo JÁ instalado (sem novo
     * download) e despacha a entrada com o override consentido.
     *
     * Usado ao trocar de modelo com pacote válido em disco e no aceite de
     * turbo para entrada small com turbo instalado. Nada é transcrito sem
     * pacote válido; se a ativação falhar, cai no download.
     */
    private fun ativarModeloOrt(uri: android.net.Uri, pedido: String?, efetivo: String) {
        if (isFinishing || isDestroyed) return
        val attempt = WhisperOrtDownloadOwner.begin()
        if (attempt == null) {
            status.text = "Uma operação ORT ainda está em andamento; aguarde o encerramento."
            return
        }
        android.util.Log.i(TAG, "ativarModeloOrt pedido=$pedido efetivo=$efetivo")
        val app = applicationContext
        Thread({
            try {
                val root = WhisperOrtPackageFlow.raiz(app)
                val ativado = WhisperOrtPackageInstaller.ativar(
                    root, WhisperOrtModelCatalog.identity(efetivo),
                    WhisperOrtModelCatalog.conjuntoPara(efetivo),
                    withPublication = { action ->
                        attempt.publish(action) ?: WhisperOrtPackageInstaller.Outcome.Refused("CANCELADO", "cancelado antes de ativar")
                    },
                )
                runOnUiThread {
                    WhisperOrtDownloadOwner.finish(attempt)
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    when (ativado) {
                        is WhisperOrtPackageInstaller.Outcome.Ready -> {
                            status.text = "Modelo ORT pronto ($efetivo)."
                            if (uriEscolhida == uri) despacharOrt(uri, null, efetivo, efetivo)
                        }
                        is WhisperOrtPackageInstaller.Outcome.Refused ->
                            oferecerDownloadModeloOrt(uri, pedido, efetivo)
                    }
                }
            } catch (falha: Throwable) {
                WhisperOrtDownloadOwner.finish(attempt)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        oferecerDownloadModeloOrt(uri, pedido, efetivo)
                    }
                }
            }
        }, "whisper-ort-ativar").apply { isDaemon = true }.start()
    }

    /**
     * Fluxo gerenciado do pacote ORT (§4 + adendo 17 §1): quando o pacote do
     * modelo efetivo não está pronto, oferece baixar (com tamanho, progresso
     * e cancelamento), usar o whisper.cpp só para este arquivo, ou cancelar.
     * Nada é transcrito sem pacote válido. Pedido e efetivo viajam juntos
     * para o redispatch não trocar o modelo no meio do caminho.
     */
    private fun oferecerDownloadModeloOrt(uri: android.net.Uri, pedido: String?, efetivo: String) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        val identidade = runCatching { WhisperOrtModelCatalog.identity(efetivo) }.getOrNull()
        val revisao = identidade?.revision?.take(8) ?: "?"
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT não instalado")
            .setMessage(
                "Pedido: ${pedido ?: "?"} × ORT a usar: $efetivo " +
                    "(${totalMb} MB, Hugging Face, revisão $revisao). " +
                    "O que fazer com este arquivo?",
            )
            .setPositiveButton("Baixar $efetivo ($totalMb MB)") { dialogo, _ ->
                dialogo.dismiss()
                baixarModeloOrt(uri, pedido, efetivo)
            }
            .setNeutralButton("Usar whisper.cpp") { dialogo, _ ->
                dialogo.dismiss()
                cppParaEstaEntrada = uri
                loadPickedMedia(Intent().setData(uri))
                transcribeSelectedMedia()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /**
     * Adendo 17 §1 — pacote do modelo efetivo JÁ instalado (outra versão
     * ativa): oferece usar sem novo download.
     *
     * O aceite ativa a versão existente ([ativarModeloOrt]) e redispatcha com
     * o override consentido da entrada. Nada é transcrito sem pacote válido.
     */
    private fun oferecerAtivarModeloOrt(uri: android.net.Uri, pedido: String?, efetivo: String) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT já instalado")
            .setMessage(
                "Pedido: ${pedido ?: "?"} × ORT a usar: $efetivo " +
                    "($totalMb MB, já instalado e válido). " +
                    "O que fazer com este arquivo?",
            )
            .setPositiveButton("Usar $efetivo instalado") { dialogo, _ ->
                dialogo.dismiss()
                ativarModeloOrt(uri, pedido, efetivo)
            }
            .setNeutralButton("Usar whisper.cpp") { dialogo, _ ->
                dialogo.dismiss()
                cppParaEstaEntrada = uri
                loadPickedMedia(Intent().setData(uri))
                transcribeSelectedMedia()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /**
     * O1-R1 B2 — ATIVAR para o microfone branco: sem redownload; aceito, ativa
     * e inicia a gravação na mesma seleção. Recusar mantém estado e mensagem.
     */
    private fun oferecerAtivarMicBranco(efetivo: String, injected: LivePcmSource?) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT já instalado")
            .setMessage(
                "Modelo $efetivo ($totalMb MB, já instalado e válido). " +
                    "Ativar e começar a gravar?",
            )
            .setPositiveButton("Usar $efetivo instalado") { dialogo, _ ->
                dialogo.dismiss()
                ativarOrtParaMic(efetivo, continuar = { beginWhiteRecording(injected) })
            }
            .setNegativeButton("Cancelar") { dialogo, _ ->
                dialogo.dismiss()
                status.text = "Ativação cancelada ($efetivo). Nada foi gravado."
            }
            .show()
    }

    /**
     * O1-R1 B2 — BAIXAR para o microfone branco: aceito, baixa e inicia a
     * gravação na mesma seleção. Recusar mantém estado e mensagem.
     */
    private fun oferecerDownloadMicBranco(efetivo: String, injected: LivePcmSource?) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT não instalado")
            .setMessage(
                "Modelo $efetivo ($totalMb MB). Baixar e começar a gravar?",
            )
            .setPositiveButton("Baixar $efetivo ($totalMb MB)") { dialogo, _ ->
                dialogo.dismiss()
                baixarOrtParaMic(efetivo, continuar = { beginWhiteRecording(injected) })
            }
            .setNegativeButton("Cancelar") { dialogo, _ ->
                dialogo.dismiss()
                status.text = "Download cancelado ($efetivo). Nada foi gravado."
            }
            .show()
    }

    /**
     * O1-R1 B2 — ATIVAR para o microfone vermelho: sem redownload; aceito,
     * ativa e inicia o ao vivo na mesma seleção.
     */
    private fun oferecerAtivarMicVermelho(efetivo: String) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT já instalado")
            .setMessage("Modelo $efetivo ($totalMb MB, já instalado e válido). Ativar e começar o ao vivo?")
            .setPositiveButton("Usar $efetivo instalado") { dialogo, _ ->
                dialogo.dismiss()
                ativarOrtParaMic(efetivo, continuar = { startLiveMicTranscription() })
            }
            .setNegativeButton("Cancelar") { dialogo, _ ->
                dialogo.dismiss()
                status.text = "Ativação cancelada ($efetivo). Nada foi iniciado."
            }
            .show()
    }

    /**
     * O1-R1 B2 — BAIXAR para o microfone vermelho: aceito, baixa e inicia o
     * ao vivo na mesma seleção.
     */
    private fun oferecerDownloadMicVermelho(efetivo: String) {
        if (isFinishing || isDestroyed) return
        val totalMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo ORT não instalado")
            .setMessage("Modelo $efetivo ($totalMb MB). Baixar e começar o ao vivo?")
            .setPositiveButton("Baixar $efetivo ($totalMb MB)") { dialogo, _ ->
                dialogo.dismiss()
                baixarOrtParaMic(efetivo, continuar = { startLiveMicTranscription() })
            }
            .setNegativeButton("Cancelar") { dialogo, _ ->
                dialogo.dismiss()
                status.text = "Download cancelado ($efetivo). Nada foi iniciado."
            }
            .show()
    }

    /** O1-R1 B2 — ativa o pacote e continua no mic; falha cai no download. */
    private fun ativarOrtParaMic(efetivo: String, continuar: () -> Unit) {
        if (isFinishing || isDestroyed) return
        val attempt = WhisperOrtDownloadOwner.begin()
        if (attempt == null) {
            status.text = "Uma operação ORT ainda está em andamento; aguarde o encerramento."
            return
        }
        val app = applicationContext
        Thread({
            try {
                val ativado = WhisperOrtPackageInstaller.ativar(
                    WhisperOrtPackageFlow.raiz(app),
                    WhisperOrtModelCatalog.identity(efetivo),
                    WhisperOrtModelCatalog.conjuntoPara(efetivo),
                    withPublication = { action ->
                        attempt.publish(action) ?: WhisperOrtPackageInstaller.Outcome.Refused("CANCELADO", "cancelado antes de ativar")
                    },
                )
                runOnUiThread {
                    WhisperOrtDownloadOwner.finish(attempt)
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    when (ativado) {
                        is WhisperOrtPackageInstaller.Outcome.Ready -> {
                            status.text = "Modelo ORT pronto ($efetivo)."
                            continuar()
                        }
                        is WhisperOrtPackageInstaller.Outcome.Refused ->
                            status.text = "Modelo ORT inválido ($efetivo): ${ativado.detail}"
                    }
                }
            } catch (falha: Throwable) {
                WhisperOrtDownloadOwner.finish(attempt)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        status.text = "Ativação ORT falhou ($efetivo): ${falha.message}"
                    }
                }
            }
        }, "whisper-ort-ativar-mic").apply { isDaemon = true }.start()
    }

    /** O1-R1 B2 — baixa o pacote e continua no mic; nada automático sem aceite. */
    private fun baixarOrtParaMic(efetivo: String, continuar: () -> Unit) {
        if (isFinishing || isDestroyed) return
        val attempt = WhisperOrtDownloadOwner.begin()
        if (attempt == null) {
            status.text = "Uma operação ORT ainda está em andamento; aguarde o encerramento."
            return
        }
        val dialogo = android.app.AlertDialog.Builder(this)
            .setTitle("Baixando modelo ORT ($efetivo)")
            .setMessage("pedido: microfone → pacote: $efetivo")
            .setNegativeButton("Cancelar") { _, _ -> attempt.cancel() }
            .setCancelable(false).show()
        val app = applicationContext
        Thread({
            try {
                val staging = java.io.File(app.filesDir, "ort-staging-mic-${attempt.id}")
                val entradas = WhisperOrtModelCatalog.conjuntoPara(efetivo)
                val identidade = WhisperOrtModelCatalog.identity(efetivo)
                val baixado = WhisperOrtModelDownload.baixar(
                    entradas, staging,
                    urlDe = { nome -> WhisperOrtModelDownload.urlDe(efetivo, nome) },
                    isCancelada = attempt::isCancelled,
                    onProgresso = { p ->
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing) {
                                dialogo.setMessage("${p.arquivoAtual}: ${p.baixadosTotal / 1_048_576} de ${p.total / 1_048_576} MB")
                            }
                        }
                    },
                )
                val instalado = if (baixado is WhisperOrtModelDownload.Resultado.Pronto && !attempt.isCancelled()) {
                    WhisperOrtPackageInstaller.install(
                        baixado.staging, WhisperOrtPackageFlow.raiz(app), identidade,
                        entradas, isCancelled = attempt::isCancelled,
                        withPublication = { action ->
                            attempt.publish(action) ?: WhisperOrtPackageInstaller.Outcome.Refused("CANCELADO", "cancelado antes de ativar")
                        },
                    )
                } else null
                runOnUiThread {
                    dialogo.dismiss()
                    WhisperOrtDownloadOwner.finish(attempt)
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    when {
                        attempt.isCancelled() || baixado is WhisperOrtModelDownload.Resultado.Cancelado ->
                            status.text = "Download ORT cancelado ($efetivo). Nada foi iniciado."
                        instalado is WhisperOrtPackageInstaller.Outcome.Ready -> {
                            status.text = "Modelo ORT pronto ($efetivo)."
                            continuar()
                        }
                        else -> status.text = when {
                            baixado is WhisperOrtModelDownload.Resultado.Falhou -> "Download ORT: ${baixado.motivo}"
                            instalado is WhisperOrtPackageInstaller.Outcome.Refused -> "Pacote ORT: ${instalado.detail}"
                            else -> "Download ORT não concluído."
                        }
                    }
                }
            } catch (falha: Throwable) {
                runOnUiThread {
                    runCatching { dialogo.dismiss() }
                    WhisperOrtDownloadOwner.finish(attempt)
                    if (!isDestroyed && !isFinishing) {
                        status.text = "Download ORT falhou ($efetivo): ${falha.message}"
                    }
                }
            }
        }, "whisper-ort-baixar-mic").apply { isDaemon = true }.start()
    }

    /**
     * O1-R1 B3 — recusa explícita do HYBRID em modelo menor (arquivo).
     * Sem job em CPU sozinho; a escolha salva a preferência só no toque e
     * redispatcha na mesma entrada. Cancelar mantém a preferência intacta.
     */
    private fun oferecerEscolhaHybridArquivo(
        uri: android.net.Uri,
        modeloPedido: String?,
        efetivo: String,
        recusa: WhisperHybridDecision.Saida.Recusa,
    ) {
        if (isFinishing || isDestroyed) return
        val temNpu = recusa.opcoes.contains(WhisperSelectors.Hardware.NPU)
        val dialogo = android.app.AlertDialog.Builder(this)
            .setTitle("Hardware inválido para este modelo")
            .setMessage("${recusa.mensagem} (pedido NPU→CPU). Escolha como continuar; nada foi iniciado.")
            .setPositiveButton("Usar CPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.CPU)
                despacharOrt(uri, null, modeloPedido, efetivo)
            }
            .setNegativeButton("Cancelar") { d, _ ->
                d.dismiss()
                status.text = "${recusa.mensagem}. Job não iniciado; preferência mantida."
            }
        if (temNpu) {
            dialogo.setNeutralButton("Usar NPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.NPU)
                despacharOrt(uri, null, modeloPedido, efetivo)
            }
        }
        dialogo.show()
    }

    /**
     * O1-R1 B3 — recusa explícita do HYBRID em modelo menor (branco).
     * Não inicia a gravação; a escolha salva só no toque e retoma na mesma
     * seleção.
     */
    private fun oferecerEscolhaHybridBranco(
        efetivo: String,
        injected: LivePcmSource?,
        recusa: WhisperHybridDecision.Saida.Recusa,
    ) {
        if (isFinishing || isDestroyed) return
        val temNpu = recusa.opcoes.contains(WhisperSelectors.Hardware.NPU)
        val dialogo = android.app.AlertDialog.Builder(this)
            .setTitle("Hardware inválido para este modelo")
            .setMessage("${recusa.mensagem} (pedido NPU→CPU). Escolha como continuar; nada foi gravado.")
            .setPositiveButton("Usar CPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.CPU)
                beginWhiteRecording(injected)
            }
            .setNegativeButton("Cancelar") { d, _ ->
                d.dismiss()
                status.text = "${recusa.mensagem}. Nada foi gravado; preferência mantida."
            }
        if (temNpu) {
            dialogo.setNeutralButton("Usar NPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.NPU)
                beginWhiteRecording(injected)
            }
        }
        dialogo.show()
    }

    /**
     * O1-R1 B3 — recusa explícita do HYBRID em modelo menor (vermelho).
     * Não inicia o ao vivo; a escolha salva só no toque e retoma na mesma
     * seleção.
     */
    private fun oferecerEscolhaHybridVermelho(
        efetivo: String,
        injected: LivePcmSource?,
        recusa: WhisperHybridDecision.Saida.Recusa,
    ) {
        if (isFinishing || isDestroyed) return
        val temNpu = recusa.opcoes.contains(WhisperSelectors.Hardware.NPU)
        val dialogo = android.app.AlertDialog.Builder(this)
            .setTitle("Hardware inválido para este modelo")
            .setMessage("${recusa.mensagem} (pedido NPU→CPU). Escolha como continuar; nada foi iniciado.")
            .setPositiveButton("Usar CPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.CPU)
                startLiveMicTranscription(injected)
            }
            .setNegativeButton("Cancelar") { d, _ ->
                d.dismiss()
                status.text = "${recusa.mensagem}. Nada foi iniciado; preferência mantida."
            }
        if (temNpu) {
            dialogo.setNeutralButton("Usar NPU") { d, _ ->
                d.dismiss()
                selectOrtHardware(WhisperSelectors.Hardware.NPU)
                startLiveMicTranscription(injected)
            }
        }
        dialogo.show()
    }

    /**
     * Adendo 17 §1 — pedido fora do catálogo ORT (ex.: tiny/base).
     *
     * Mostra pedido × turbo com os tamanhos reais ANTES de qualquer download.
     * Se o turbo já está instalado e válido, oferece USÁ-LO (sem novo download
     * de 1,4 GB); senão, baixar. Nada inicia sem clique, e o aceite viaja como
     * override consentido da ENTRADA (não muda a preferência geral).
     */
    private fun oferecerModeloNaoSuportadoOrt(uri: android.net.Uri, pedido: String) {
        if (isFinishing || isDestroyed) return
        val efetivo = WhisperOrtModelCatalog.MODEL
        val ggmlBytes = officialModels().firstOrNull { it.label == pedido }?.bytes
        val pedidoTamanho = if (ggmlBytes != null && ggmlBytes > 0L) {
            "GGML ${ggmlBytes / 1_048_576L} MB, só whisper.cpp"
        } else {
            "sem pacote nesta ferramenta"
        }
        val turboMb = WhisperOrtModelCatalog.tamanhoPacoteBytes(efetivo) / 1_048_576L
        val turboPronto = runCatching {
            WhisperOrtPackageFlow.estado(this, efetivo) is WhisperOrtPackageFlow.Estado.Pronto
        }.getOrDefault(false)
        // Instalado mas inativo: ativar é instantâneo (sem novo download).
        val turboInstalado = !turboPronto && runCatching {
            WhisperOrtPackageFlow.temVersaoInstalada(this, efetivo)
        }.getOrDefault(false)
        val acaoTurbo = when {
            turboPronto -> "Usar turbo instalado"
            turboInstalado -> "Ativar turbo instalado"
            else -> "Baixar turbo ($turboMb MB)"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Modelo sem pacote ORT")
            .setMessage(
                "Pedido: $pedido ($pedidoTamanho) × ORT disponível: " +
                    "$efetivo ($turboMb MB, revisão congelada). " +
                    "O que fazer com este arquivo?",
            )
            .setPositiveButton(acaoTurbo) { dialogo, _ ->
                dialogo.dismiss()
                when {
                    turboPronto ->
                        despacharOrt(uri, null, efetivo, efetivo)
                    turboInstalado ->
                        ativarModeloOrt(uri, pedido, efetivo)
                    else ->
                        baixarModeloOrt(uri, pedido, efetivo)
                }
            }
            .setNeutralButton("Usar whisper.cpp") { dialogo, _ ->
                dialogo.dismiss()
                cppParaEstaEntrada = uri
                loadPickedMedia(Intent().setData(uri))
                transcribeSelectedMedia()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /**
     * Baixa o pacote do MODELO EFETIVO com progresso e cancelamento, valida e
     * ativa atomicamente.
     *
     * Pedido e efetivo ficam CONGELADOS na chamada (não relidos no fim): se a
     * seleção mudar (B) enquanto A baixa, o redispatch usa o efetivo de A.
     * A versão atual continua utilizável se cancelar/falhar; o pacote em uso fica
     * protegido (staging à parte, ativação pelo `install` existente). Ao concluir,
     * despacha o arquivo que originou o pedido com o override consentido.
     */
    private fun baixarModeloOrt(uri: android.net.Uri, pedidoOriginal: String?, efetivo: String) {
        val attempt = WhisperOrtDownloadOwner.begin()
        android.util.Log.i(TAG, "baixarModeloOrt pedido=$pedidoOriginal efetivo=$efetivo attempt=${attempt != null}")
        if (attempt == null) {
            status.text = "Um download ORT ainda está em andamento; aguarde o encerramento."
            return
        }
        ortDownload = attempt
        val generation = ++ortObserverGeneration
        val dialogo = android.app.AlertDialog.Builder(this)
            .setTitle("Baixando modelo ORT ($efetivo)")
            .setMessage("pedido: ${pedidoOriginal ?: "?"} → pacote: $efetivo")
            .setNegativeButton("Cancelar") { _, _ -> attempt.cancel() }
            .setCancelable(false).show()
        ortDownloadDialog = dialogo
        val app = applicationContext
        val observer = java.lang.ref.WeakReference(this)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // O worker só retém app, token e referência fraca. Tela destruída cancela
        // a tentativa; o owner global permanece ocupado até fechar rede/staging.
        fun enviar(action: (WhisperActivity) -> Unit) {
            handler.post {
                val tela = observer.get()
                if (tela != null && !tela.isDestroyed && !tela.isFinishing &&
                    tela.ortObserverGeneration == generation && tela.ortDownload === attempt
                ) action(tela)
            }
        }
        Thread({
            val staging = File(app.filesDir, "ort-staging-${attempt.id}")
            android.util.Log.i(TAG, "baixarModeloOrt worker inicio efetivo=$efetivo staging=${staging.path}")
            val entradas = WhisperOrtModelCatalog.conjuntoPara(efetivo)
            val identidade = WhisperOrtModelCatalog.identity(efetivo)
            try {
                val root = WhisperOrtPackageFlow.raiz(app)
                val baixado = WhisperOrtModelDownload.baixar(
                    entradas, staging,
                    urlDe = { nome -> WhisperOrtModelDownload.urlDe(efetivo, nome) },
                    isCancelada = attempt::isCancelled,
                    onProgresso = { p ->
                        enviar { tela ->
                            tela.ortDownloadDialog?.setMessage(
                                "${p.arquivoAtual}: ${p.baixadosTotal / 1_048_576} de ${p.total / 1_048_576} MB",
                            )
                        }
                    },
                )
                val instalado = if (baixado is WhisperOrtModelDownload.Resultado.Pronto && !attempt.isCancelled()) {
                    WhisperOrtPackageInstaller.install(
                        baixado.staging, root, identidade,
                        entradas, isCancelled = attempt::isCancelled,
                        withPublication = { action ->
                            attempt.publish(action) ?: WhisperOrtPackageInstaller.Outcome.Refused("CANCELADO", "cancelado antes de ativar")
                        },
                    )
                } else null
                enviar { tela ->
                    tela.ortDownloadDialog?.dismiss()
                    tela.ortDownloadDialog = null
                    tela.ortDownload = null
                    android.util.Log.i(TAG, "baixarModeloOrt fim efetivo=$efetivo cancelado=${attempt.isCancelled()} baixado=$baixado instalado=$instalado")
                    when {
                        attempt.isCancelled() || baixado is WhisperOrtModelDownload.Resultado.Cancelado ->
                            tela.status.text = "Download ORT cancelado."
                        instalado is WhisperOrtPackageInstaller.Outcome.Ready -> {
                            tela.status.text = "Modelo ORT pronto ($efetivo)."
                            // Override consentido CONGELADO: o redispatch carrega
                            // o efetivo desta entrada, sem reler a seleção atual
                            // (que pode ser outra — ex.: B enquanto A baixava).
                            if (tela.uriEscolhida == uri) tela.despacharOrt(uri, null, efetivo, efetivo)
                        }
                        else -> tela.status.text = when {
                            baixado is WhisperOrtModelDownload.Resultado.Falhou -> "Download ORT: ${baixado.motivo}"
                            instalado is WhisperOrtPackageInstaller.Outcome.Refused -> "Pacote ORT: ${instalado.detail}"
                            else -> "Download ORT não concluído."
                        }
                    }
                }
            } catch (failure: Exception) {
                enviar { tela ->
                    tela.ortDownloadDialog?.dismiss()
                    tela.ortDownloadDialog = null
                    tela.ortDownload = null
                    tela.status.text = "Download ORT: ${failure.message}"
                }
            } finally {
                staging.deleteRecursively()
                WhisperOrtDownloadOwner.finish(attempt)
            }
        }, "whisper-ort-download").apply { isDaemon = true }.start()
    }

    /** Despacho único da rota ORT (picker normal, botão ORT e intent). */
    private fun despacharOrt(
        uri: android.net.Uri,
        data: Intent?,
        modeloPedido: String? = null,
        modeloEfetivoConsentido: String? = null,
        gravacaoTemporaria: File? = null,
    ) {
        if (jobOrtNaTela != null || isBusy) {
            gravacaoTemporaria?.delete()
            status.text = "Aguarde o encerramento do trabalho atual."
            return
        }
        // O caminho do botão normal não tem Intent: sintetiza um com a URI congelada
        // para o consentimento de fallback valer em TODOS os caminhos.
        val contexto = data ?: Intent().setData(uri)
        // Adendo 17 §1 — o override consentido viaja com a ENTRADA (4º
        // parâmetro), sem tocar a preferência geral; sem ele, o pedido resolve
        // para o modelo do catálogo. Nada é transcrito nem baixado sem clique.
        val efetivo = modeloEfetivoConsentido
            ?: WhisperOrtModelCatalog.modeloParaPedido(modeloPedido)
        if (efetivo == null) {
            val pedido = modeloPedido ?: "?"
            val estado = WhisperOrtPackageFlow.Estado.ModeloNaoSuportado(
                pedido = pedido,
                detalhe = "sem export ONNX validado; ORT atende ${WhisperOrtModelCatalog.MODEL} e ${WhisperOrtModelCatalog.MODEL_SMALL}",
            )
            status.text = "ORT sem pacote validado para “$pedido”."
            WhisperOrtRoute.avisar(this, WhisperOrtPackageFlow.explicar(estado))
            oferecerModeloNaoSuportadoOrt(uri, pedido)
            return
        }
        // §4: se o pacote DO MODELO EFETIVO não está pronto, o usuário sabe
        // ANTES — a rota ainda recusa com motivo tipado e o diálogo de fallback
        // continua valendo. Com pacote válido em disco (outra versão ativa),
        // oferece ATIVAR em vez de baixar de novo (adendo 17 §1).
        val estadoPacote = runCatching { WhisperOrtPackageFlow.estado(this, efetivo) }.getOrNull()
        if (gravacaoTemporaria != null && estadoPacote !is WhisperOrtPackageFlow.Estado.Pronto) {
            gravacaoTemporaria.delete()
            status.text = "Modelo Onnx RT indisponível: $efetivo. Nenhum outro motor foi usado."
            return
        }
        // O1-R1 B2 — decisão única via seam puro (arquivo usa o mesmo que
        // branco/vermelho). Comportamento preservado: ATIVAR sem redownload.
        if (estadoPacote != null && estadoPacote !is WhisperOrtPackageFlow.Estado.Pronto) {
            WhisperOrtRoute.avisar(this, WhisperOrtPackageFlow.explicar(estadoPacote))
            val instalado = runCatching { WhisperOrtPackageFlow.temVersaoInstalada(this, efetivo) }.getOrDefault(false)
            when (val decisao = WhisperOrtPackageDecision.decidir(estadoPacote, instalado)) {
                is WhisperOrtPackageDecision.Acao.Ativar -> oferecerAtivarModeloOrt(uri, modeloPedido, efetivo)
                is WhisperOrtPackageDecision.Acao.Baixar -> oferecerDownloadModeloOrt(uri, modeloPedido, efetivo)
                is WhisperOrtPackageDecision.Acao.Bloquear ->
                    status.text = "Modelo ORT inválido ($efetivo): ${decisao.motivo}"
                is WhisperOrtPackageDecision.Acao.Pronto -> { /* segue abaixo */ }
            }
            return
        }
        // O1-R1 B3 — HYBRID em menor nunca vira CPU sozinho: recusa explícita
        // com escolha CPU/NPU; a escolha salva a preferência só no toque.
        val salvoHybrid = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null))
        val hybridArquivo = WhisperHybridDecision.resolver(
            modeloEfetivo = efetivo,
            salvo = salvoHybrid,
            admitted = admittedNpu(),
            turboVerificado = verifiedNpuVersion(),
            floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, efetivo),
        )
        if (hybridArquivo is WhisperHybridDecision.Saida.Recusa) {
            oferecerEscolhaHybridArquivo(uri, modeloPedido, efetivo, hybridArquivo)
            return
        }
        val hardwareArquivo = (hybridArquivo as WhisperHybridDecision.Saida.Efetivo).hardware
        // A identidade do evento é capturada AQUI (thread chamadora), antes de
        // qualquer escrita em view, progresso, confirmação ou diálogo. Só o
        // resultado COM o recibo deste job passa; callback antigo não escreve,
        // não confirma e não oferece fallback sobre outro pedido.
        val generation = ++ortObserverGeneration
        var meuJob: WhisperOrtAdmission.Job? = null
        meuJob = WhisperOrtRoute.transcribe(
            this,
            uri,
            // Progresso do preparo (cópia/conversão) no status: a tela deixa de
            // ficar parada sem sinal de vida durante a conversão.
            onProgresso = { etapa -> runOnUiThread {
                if (!isDestroyed && !isFinishing && ortObserverGeneration == generation && jobOrtNaTela == meuJob) {
                    status.text = "ORT: $etapa"
                }
            } },
            // Threads do seletor compartilhado (default 4, máx 8, pedido do usuário).
            threads = WhisperOrtRoute.threadsEfetivos(this),
            // R124/T02 — o hardware sai do modelo EFETIVO deste job, o mesmo
            // que vai em `modelo` logo abaixo. O modelo do BOTÃO não decide
            // mais a rota (revisão R123 §3). O1-R1 B3: usa o Efetivo do gate
            // HYBRID (sem conversão silenciosa).
            hardware = hardwareArquivo,
            vad = vadSelection(),
            idioma = selectedLanguage.code,
            // Modelo efetivo desta entrada (adendo 17 §1): override consentido
            // ou resolução do pedido — nunca outro pacote por engano.
            modelo = efetivo,
            onResult = { resultado ->
            // R124/T03 — observador da célula (null em produção).
            gravacaoTemporaria?.delete()
            runCatching { observadorDeTeste?.invoke(resultado) }
            if (isDestroyed || isFinishing || ortObserverGeneration != generation) return@transcribe
            if (meuJob == null) {
                // Recusa ANTES de enfileirar: sem job e sem recibo, só informa.
                // Não apaga a identidade do job que já está rodando.
                if (resultado is WhisperOrtRoute.Result.Refused || resultado is WhisperOrtRoute.Result.Failed) {
                    publicarResultadoOrt(resultado)
                }
                return@transcribe
            }
            val dono = meuJob
            val recibo = resultado.recibo
            if (dono == null || jobOrtNaTela != dono ||
                (recibo != null && (recibo.jobId != dono.jobId || recibo.generation != dono.generation))) {
                return@transcribe
            }
            isTranscribing = false
            cancelRequested = false
            setBusy(false)
            jobOrtNaTela = null
            updateSelectorAvailability()
            publicarResultadoOrt(resultado)
            // Fallback SOMENTE quando elegível (recusa por capacidade): BUSY,
            // dreno e cancelamento não oferecem troca de motor.
            if (gravacaoTemporaria == null && resultado is WhisperOrtRoute.Result.Refused &&
                WhisperOrtRoute.isFallbackElegivel(resultado.reason)
            ) {
                confirmarFallbackCpp(resultado.reason, contexto)
            }
            },
        )
        // Recusa na porta NÃO apaga a identidade do que já está rodando.
        if (meuJob != null) {
            jobOrtNaTela = meuJob
            updateSelectorAvailability()
            cancelRequested = false
            isTranscribing = true
            setBusy(true)
            buttonTranscribe.visibility = View.VISIBLE
            ultimoDespacho = "ORT:$uri"
            // O1-R3/B1 (DEF-WCPP-015) — o job ORT de ARQUIVO começou.
            iniciarJanelaDeSaida()
        }
    }

    /**
     * Reentrega o resultado que ficou pendente.
     *
     * Se a Activity morreu antes de confirmar, o terminal está no sink sem ACK.
     * Aqui ele é exibido e SÓ ENTÃO confirmado — a recuperação não depende do
     * callback antigo nem de a tela ter sobrevivido.
     */
    private fun recuperarEntregasPendentes() {
        // R13/§4 — nunca atropelar sessão ativa na tela: se houver job em voo,
        // o recibo permanece em `pendentes/` para entrega quando a tela estiver livre.
        if (jobOrtNaTela != null ||
            isBusy || isTranscribing || liveMicActive || liveMicStopping || whiteRecordingActive
        ) {
            return
        }
        val fila = runCatching { WhisperOrtRoute.pendentes(this) }.getOrDefault(emptyList())
            .sortedByDescending { it.publicadoEmMillis }
        if (fila.isEmpty()) return
        // Exibe o mais recente e confirma SÓ ele. Antes, um terminal sem texto
        // retornava sem confirmar e BLOQUEAVA os anteriores para sempre.
        val pendente = fila.first()
        val json = runCatching {
            org.json.JSONObject(java.io.File(pendente.caminho).readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        val texto = json.optString("texto", "")
        val outcome = json.optString("outcome", "?")
        findViewById<android.view.View?>(R.id.live_transcript_container)?.visibility = View.VISIBLE
        findViewById<android.widget.TextView?>(R.id.live_transcript_text)?.text =
            if (texto.isBlank()) "[$outcome] sem texto (fala ausente, cancelamento ou erro)" else texto
        // R13/§4 — reentrega consome o que o recibo PERSISTIU no job que produziu
        // o texto (modelo, millis, áudio e hardware). Recibo antigo simplesmente
        // não tem a chave: vira `indisponível`, nunca número inventado.
        val modeloPersistido = json.optString("model", "").takeIf { it.isNotBlank() }
        val hardwarePersistido = json.optString("hardware", "").takeIf { it.isNotBlank() }
        val millisPersistido = json.optLong("millis", -1L).takeIf { it > 0L }
        val audioPersistido = json.optLong("audio_ms", -1L).takeIf { it > 0L }
        // Terminal autoritativo: só SUCCESS conta fonte concluída; NO_SPEECH e
        // erro NÃO viram Parcial por padrão.
        val (concluidosRecibo, statusRecibo) = when (outcome.uppercase()) {
            "SUCCESS" -> 1 to WhisperResumoStatus.CONCLUIDO
            "CANCELLED" -> 0 to WhisperResumoStatus.CANCELADO
            "NO_SPEECH" -> 0 to WhisperResumoStatus.PARCIAL
            "PARTIAL" -> 0 to WhisperResumoStatus.PARCIAL
            "ERROR", "FAILED", "REFUSED" -> 0 to WhisperResumoStatus.ERRO
            else -> 0 to WhisperResumoStatus.ERRO
        }
        mostrarResumo(
            modelo = modeloPersistido,
            backendLabel = hardwarePersistido,
            concluidos = concluidosRecibo,
            total = 1,
            duracaoMs = audioPersistido,
            tempoMs = millisPersistido,
            statusResumo = statusRecibo,
        )
        WhisperOrtRoute.confirmarEntrega(this, pendente)
    }

    private fun transcribeSelectedMedia() {
        // R11 §5 — resumo pertence ao job encerrado: nada de herdar o anterior.
        resumoText.text = ""
        resumoText.visibility = View.GONE
        // ORT1/M4 - rota opt-in (arquivo/CPU/uma janela). Default continua CPP;
        // falha ORT NAO cai para CPP silenciosamente.
        // Override por arquivo vence o default: consentimento do usuário no fallback.
        val forcadoCpp = WhisperOrtSelecao.forcarCpp(
            cppParaEstaEntrada?.toString(),
            uriEscolhida?.toString(),
        )
        cppParaEstaEntrada = null
        if (WhisperOrtRoute.isEnabled(this) && !forcadoCpp) {
            if (selectedItems.size > 1) {
                confirmarFallbackCpp("ORT recebe um arquivo por vez. Para este lote, use whisper.cpp.",
                    Intent().setData(uriEscolhida))
                return
            }
            // Snapshot da seleção: o arquivo escolhido no picker vence o intent.
            // Adendo 16 §2 — o MODELO selecionado viaja junto: small nunca
            // baixa turbo silenciosamente (gate dentro de despacharOrt).
            val modeloPedido = selectedModel?.label
            val ortUri = WhisperOrtSelecao.resolver(
                uriEscolhida?.toString(),
                WhisperOrtRoute.resolveUri(this)?.toString(),
            )?.let { android.net.Uri.parse(it) }
            if (ortUri != null) {
                despacharOrt(ortUri, null, modeloPedido)
                return
            }
        } else if (forcadoCpp) {
            // Pedido CPP efetivo desta entrada (override do consentimento): registra
            // a identidade para prova e segue o fluxo CPP da ferramenta.
            ultimoDespacho = "CPP:${uriEscolhida}"
        }
        val model = selectedModel ?: return
        // R16/A2 — GATE DE IDENTIDADE (pedido x selecionado).
        //
        // A R15 rodou uma célula "Q5" em que o produto selecionou BASE e nada
        // falhou: o relatório saiu como PASS. Aqui a divergência é terminal.
        val esperado = WhisperLabSeams.expectedModelPath()
        if (esperado != null) {
            val selecionado = modelFile(model).absolutePath
            // R16/A2 — compara pelo NOME: o ensaio pode apontar para outro
            // diretório com o MESMO arquivo (files/whisperlab-model vs
            // files/whisper_models), e comparar path literal gerava falso
            // positivo, bloqueando célula legítima.
            if (File(selecionado).name != File(esperado).name) {
                status.text = "Modelo divergente do pedido — célula inválida."
                runCatching { WhisperLabSeams.onModelIdentityMismatch(esperado, selecionado) }
                Log.w(TAG, "model_identity_mismatch pedido=$esperado selecionado=$selecionado")
                updateTranscribeEnabled()
                return
            }
            Log.i(TAG, "model_identity_ok path=$selecionado")
        }
        val items = selectedItems.toList()
        // R19/A4 — backend/FA da CELULA tem precedencia sobre o default do
        // produto; sem isso o job rodava CPU mesmo pedindo Vulkan.
        val forcedKind = WhisperLabSeams.forcedBackendKind(this)
        val forcedFa = WhisperLabSeams.forcedFlashAttention(this)
        Log.i(TAG, "lab_forced_backend kind=$forcedKind fa=$forcedFa default=${selectedBackend.nativeKind}")
        // R56/adendo20 — pedido EXPLÍCITO de backend pausado é RECUSADO de forma
        // tipada antes de carregar/executar. Converter em CPU silenciosamente
        // faria o ensaio registrar "OpenCL" tendo rodado em outro backend.
        if (forcedKind != null) {
            val motivoRecusa = WhisperBackendDisponibilidade.motivoIndisponivel(forcedKind)
            if (motivoRecusa != null) {
                WhisperLabSeams.onBackendRecusado(forcedKind, motivoRecusa)
                Log.w(TAG, "backend_recusado kind=$forcedKind motivo=$motivoRecusa")
                status.text = "Backend $forcedKind recusado: $motivoRecusa."
                updateTranscribeEnabled()
                return
            }
        }
        val backend = forcedKind
            ?.let { k -> WhisperBackend.values().firstOrNull { it.nativeKind == k } }
            ?: WhisperBackend.values()
                .firstOrNull { it.nativeKind == WhisperBackendDisponibilidade.resolver(selectedBackend.nativeKind) }
            ?: WhisperBackend.CPU
        val settings = readDecodingSettings().let { st ->
            WhisperLabSeams.forcedFlashAttention(this)?.let { fa -> st.copy(flashAttention = fa) } ?: st
        }
        if (items.isEmpty()) return
        if (!DownloadFileStorage.isComplete(modelFile(model), model.bytes)) {
            model.downloadUrl?.let {
                confirmModelDownload(model)
                return
            }
            status.text = "Escolha um modelo existente."
            updateTranscribeEnabled()
            return
        }
        if (backend == WhisperBackend.VULKAN && !supportsVulkanCompute()) {
            status.text = "Este aparelho não anuncia suporte a Vulkan Compute."
            return
        }


        clearOutput()
        cancelRequested = false
        // O1-R3/B1 (DEF-WCPP-015) — o job começou: a sessão anterior deixa de
        // ser a saída das ações até este job publicar a dele.
        iniciarJanelaDeSaida()
        // W02: nova sessão descarta cancelamentos e callbacks da anterior.
        currentSessionGeneration = whisperSession.beginSession()
        val sessionGeneration = currentSessionGeneration
        // Adendo 17 §4 — a RESERVA da via ARQUIVO vive no domínio único
        // comparável:
        // Adendo 18 §2 — o token agora vem do alocador COMUM de todos os
        // produtores (arquivo/ORT/gravação/live): estritamente crescente e
        // único, separado da geração lógica e do owner nativo. O adendo 17
        // já tinha unificado em maxOf(sessão, relógio); com a alocação
        // comum, dois jobs no mesmo milissegundo recebem identidades
        // diferentes e nenhum produtor volta a ficar stale permanentemente.
        val reservaGeneration =
            WorkerReservation.Tokens.alocar(SystemClock.elapsedRealtime())
        // Adendo 18 §2 — a ponte token⇄gen lógica sai do ciclo completo:
        // o FGS/cancelamento da notização precisa invocar a sessão do
        // controller na geração LÓGICA mesmo com o Serviço ownership no
        // token, e o cancelamento tem de seguir ao nativo certo.
        ReservationJobIdentity.registrar(reservaGeneration, sessionGeneration)
        // R12/A2: identidade do job no PRODUTOR — o resultado publicado leva
        // job_id/owner/input_id/attempt_id; export e relatório leem daqui
        // (nunca do widget, que pode estar vazio ou ser de outro job).
        val jobId = TranscriptionJobResults.ledger.beginJob(
            LiveEventIdentity.runId, activityInstanceId, sessionGeneration
        )
        isTranscribing = true
        startTranscriptionTimer()
        setBusy(true)
        // R11/D4 — execução INICIADA PELO USUÁRIO e OBSERVÁVEL: o job de arquivo
        // ganha dono de lifecycle (FGS `dataSync` = processamento LOCAL de
        // arquivo + wake lock com teto). Com a tela apagada o processo deixa de
        // ser candidato ao congelador: o job vai a terminal em vez de congelar
        // em "Carregando…".
        val admissaoArquivo = WhisperJobService.startJobOutcome(
            this, reservaGeneration, WhisperJobLifecycle.KIND_FILE, "Preparando arquivos…",
            // R15/B1 — prazo curto só quando o ENSAIO pede (produção = padrão).
            timeoutMs = WhisperLabSeams.leaseTimeoutMs()
                ?: WhisperJobService.DEFAULT_LOCK_TIMEOUT_MS
        )
        // R56/B02 — admissão recusada NÃO pode seguir: a geração não é dona, o
        // FGS não subiu e o terminal seria recusado depois. Antes, o fluxo
        // continuava e deixava a reserva em quarentena.
        if (admissaoArquivo == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) {
            // Adendo 18 §2 — sem dono, o PAR (token⇄lógico) morre com o job.
            ReservationJobIdentity.esquecer(reservaGeneration)
            isTranscribing = false
            stopTranscriptionTimer()
            setBusy(false)
            status.text = "Job recusado: outra geração é dona da reserva."
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        // Adendo 17 §2 — threads CONGELADAS no despacho deste job (antes do
        // compute): UI alterada no meio vale só no próximo; relatório e fases
        // usam este fato, nunca releem a preferência no fim.
        val threadsCongeladasJob = WhisperOrtRoute.threadsEfetivos(this@WhisperActivity)
        val liveText = StringBuilder()
        val logLines = StringBuilder()
        val terminalLines = StringBuilder()
        val results = mutableListOf<TranscriptionResult>()

        Thread {
            // R8/A2: marcador `faJobBegin` DESTE job no log nativo — o estado FA
            // lido para cada arquivo só vale para linhas DEPOIS deste ponto.
            whisperSession.faJobBegin("file")
            var sessionDir: File? = null
            var tempWavDir: File? = null
            var modelLoadMs = 0L
            // ADENDO 27 §2 — observador da última tentativa, visível também nos
            // caminhos de CANCEL/ERRO (o recibo fecha nos três desfechos).
            var hardwareEfetivo: String? = null
            var observadorUltimoArquivo: WhisperApresentacaoObservador? = null
            // R12/§3 — contagem POR FONTE, visível também nos desfechos de
            // CANCEL/ERRO: só conta arquivo cujo texto foi aceito (SUCCESS).
            val fontesConcluidas = java.util.concurrent.atomic.AtomicInteger(0)
            try {
                sessionDir = createSessionDir()
                val perFileDir = File(sessionDir, "Transcricoes").apply { mkdirs() }
                tempWavDir = File(cacheDir, "whisper_wavs_${System.currentTimeMillis()}").apply { mkdirs() }
                appendTerminal(terminalLines, "$ whisper --model ${model.fileName} --language ${selectedLanguage.code} --input ${items.size} arquivo(s)")
                appendTerminal(terminalLines, "output: ${sessionDir.absolutePath}")
                appendTerminal(terminalLines, "backend: ${backend.reportLabel}")
                appendTerminal(terminalLines, "decode: ${settings.describe()}")
                appendTerminal(terminalLines, WhisperNative.buildInfo())
                TranscriptionReport.appendLog(logLines, "Sessão: ${sessionDir.name}")
                TranscriptionReport.appendLog(logLines, "Pasta de saída: ${sessionDir.absolutePath}")
                TranscriptionReport.appendLog(logLines, "Modelo: ${model.label}")
                TranscriptionReport.appendLog(logLines, "Backend: ${backend.reportLabel}")
                TranscriptionReport.appendLog(logLines, "Idioma: ${selectedLanguage.label}")
                TranscriptionReport.appendLog(logLines, "Decode: ${settings.describe()}")
                TranscriptionReport.appendLog(logLines, WhisperNative.buildInfo())
                TranscriptionReport.appendLog(logLines, "CPU: ${cpuName()}")

                postIfCurrent(sessionGeneration) {
                    updateTerminalText(terminalLines)
                }

                TranscriptionReport.appendLog(logLines, "Convertendo arquivos para WAV temporário...")
                val convertedItems = prepareWavFiles(items, tempWavDir, terminalLines, logLines, sessionGeneration)
                    .map { item ->
                        checkNotCancelled()
                        val wav = filterWhisperWav(item.wavFile, settings.vad)
                        item.copy(wavFile = wav)
                    }
                checkNotCancelled()
                val totalAudioSeconds = convertedItems.sumOf { it.durationSeconds }
                currentTotalAudioSeconds = totalAudioSeconds

                appendTerminal(terminalLines, "")
                appendTerminal(terminalLines, "loading model: ${modelFile(model).absolutePath}")
                TranscriptionReport.appendLog(logLines, "Carregando modelo...")
                postIfCurrent(sessionGeneration) {
                    setTranscriptionStatus("Carregando modelo...")
                }
                val modelStartedAt = SystemClock.elapsedRealtime()
                // R19/C1 — RESERVA antes do primeiro passo bloqueante. Se outra
                // geração detém o worker, este job NÃO inicia compute. Antes
                // disto a marca só chegava por startService, depois da carga.
                // R55/B01 — a leitura da decisão é a MESMA do Serviço e do
                // startJob (WhisperJobLifecycle.admission). Antes, o `else`
                // aceitava qualquer decisão nova: uma geração JÁ ENCERRADA
                // (REFUSED_STALE_GENERATION) passava e o job computava sem
                // reserva, disputando o worker com a geração viva.
                val porta = WhisperJobLifecycle.admission(
                    WorkerReservationStore.reserve(reservaGeneration)
                )
                if (!porta.start) {
                    liveEvent(
                        "worker_reserve_refused", sessionGeneration,
                        fields = "\"motivo\":\"${porta.reason}\"," +
                            "\"dono\":${WorkerReservationStore.owner()}"
                    )
                    throw IllegalStateException(
                        "worker indisponível (${porta.reason}; dono=${WorkerReservationStore.owner()}) — job não iniciado"
                    )
                }
                liveEvent("worker_reserved", sessionGeneration)
                runCatching { WhisperLabSeams.setCurrentGen(sessionGeneration) }
                val loaded = synchronized(modelLoadLock) { ensureModelLoaded(model, backend, settings.flashAttention, sessionGeneration) }
                modelLoadMs = SystemClock.elapsedRealtime() - modelStartedAt
                checkNotCancelled()
                if (!loaded.ok) {
                    // R5/A1: diagnóstico CAPTURADO na própria carga (worker) — a
                    // UI/relatório nunca releem lastError global.
                    throw IllegalStateException(loaded.failureText)
                }
                // R19/A4 — GATE DE ABORTO: o backend EFETIVO tem de ser o
                // pedido. Antes disto a chave de cache registrava o PEDIDO

                // ("|1|true|") e um fallback para CPU passava despercebido — a
                // coorte da R18 media CPU achando que era Vulkan.
                run {
                    // R20/A2 — DUAS POLÍTICAS, um só evento:
                    //  * LAB: identidade e coerência são REQUISITOS. Getter
                    //    indisponível/desconhecido não passa; backend ou FA
                    //    divergentes invalidam a célula antes do compute.
                    //  * PRODUTO: fallback tipado continua permitido e é
                    //    registrado — jamais vira "célula inválida".
                    val getterOk = runCatching { WhisperNative.effectiveBackendKind() }.isSuccess
                    val efetivo = runCatching { WhisperNative.effectiveBackendKind() }.getOrDefault(-1)
                    hardwareEfetivo = WhisperBackend.entries.firstOrNull { it.nativeKind == efetivo }?.reportLabel
                    Log.i(TAG, "whisper-cpp backend_pedido=${backend.nativeKind} backend_efetivo=$efetivo threads=$threadsCongeladasJob")
                    val faGetterOk = runCatching { WhisperNative.effectiveFlashGraph() }.isSuccess
                    val faEfetiva = runCatching { WhisperNative.effectiveFlashGraph() }.getOrNull()
                    val lab = WhisperLabSeams.isLab()
                    liveEvent(
                        "backend_gate", sessionGeneration,
                        fields = "\"pedido_backend\":${backend.nativeKind}," +
                            "\"efetivo_backend\":$efetivo," +
                            "\"pedido_fa\":${settings.flashAttention}," +
                            "\"efetivo_fa\":${faEfetiva ?: -1}," +
                            "\"getter_ok\":$getterOk," +
                            "\"fa_getter_ok\":$faGetterOk," +
                            "\"lab\":$lab"
                    )
                    if (lab) {
                        if (!getterOk || efetivo < 0) {
                            throw IllegalStateException(
                                "backend efetivo desconhecido — célula inválida"
                            )
                        }
                        if (efetivo != backend.nativeKind) {
                            throw IllegalStateException(
                                "backend divergente: pedido=${backend.reportLabel} efetivo=$efetivo — célula inválida"
                            )
                        }
                        if (settings.flashAttention) {
                            if (!faGetterOk || faEfetiva == null) {
                                throw IllegalStateException(
                                    "FA efetiva desconhecida — célula inválida"
                                )
                            }
                            if (!faEfetiva) {
                                throw IllegalStateException(
                                    "FA pedida não executada (grafo sem FA) — célula inválida"
                                )
                            }
                        }
                    } else if (efetivo >= 0 && efetivo != backend.nativeKind) {
                        // Produto: fallback suportado, registrado — não aborta.
                        liveEvent(
                            "backend_fallback_produto", sessionGeneration,
                            fields = "\"pedido_backend\":${backend.nativeKind}," +
                                "\"efetivo_backend\":$efetivo"
                        )
                    }
                }
                appendTerminal(terminalLines, "model loaded in ${formatElapsedCompact(modelLoadMs)}")
                loaded.loadLog.trimEnd()
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .forEach { appendTerminal(terminalLines, it) }
                // D3/R2: explica o FA efetivo (aplicado ou não + motivo) — a
                // decisão de capacidade é do JNI; aqui só se reporta.
                FlashAttentionNotice.message(settings.flashAttention, backend.nativeKind, loaded.loadLog)?.let {
                    appendTerminal(terminalLines, it)
                    TranscriptionReport.appendLog(logLines, it)
                }
                // R11/E (E1): a recusa de PERFIL OpenCL (quando houver) chega
                // ESTRUTURADA do motor (`SIG_OCL_GUARD`): pedido/efetivo/motivo
                // no terminal e no relatório. A decisão — e a troca para o
                // backend seguro — é do JNI; aqui só se reporta.
                OpenClProfileNotice.message(backend.nativeKind, loaded.loadLog)?.let {
                    appendTerminal(terminalLines, it)
                    TranscriptionReport.appendLog(logLines, it)
                }
                appendTerminal(terminalLines, "native backends:\n${WhisperNative.backendInfo()}")
                TranscriptionReport.appendLog(logLines, "Modelo carregado em ${formatElapsedCompact(modelLoadMs)}")
                loaded.loadLog.trimEnd().takeIf { it.isNotBlank() }?.let {
                    TranscriptionReport.appendLog(logLines, "Log de carregamento do modelo:\n$it")
                }
                TranscriptionReport.appendLog(logLines, "Transcrevendo...")

                // Adendo 17 §4 — instantes do ÚLTIMO arquivo (o M2 do job mede o
                // pós do lote; cada arquivo já tem sua linha de fases).
                var ultimoRetornoEm = 0L
                var ultimoParseEm = 0L
                convertedItems.forEachIndexed { index, converted ->
                    checkNotCancelled()
                    val item = converted.item
                    val fileNumber = index + 1
                    // R12/A2: tentativa (entrada) DESTE job — segmentos de um
                    // callback atrasado de outro job/tentativa são recusados.
                    // R13/A2: beginAttempt é aquisição atômica — job
                    // substituído/terminal/desconhecido devolve null ANTES de
                    // tocar no estado; a Activity trata a recusa antes do
                    // decode ou de qualquer escrita.
                    val attemptKey = TranscriptionJobResults.ledger.beginAttempt(
                        jobId, sessionGeneration, item.name, LiveEventIdentity.runId, activityInstanceId
                    )
                    if (attemptKey == null) {
                        appendTerminal(terminalLines, "whisper.cpp: stale attempt recusado em ${item.name} (job substituído)")
                        TranscriptionReport.appendLog(logLines, "Tentativa tardia recusada em ${item.name}: job substituído")
                        postIfCurrent(sessionGeneration) {
                            updateTerminalText(terminalLines)
                        }
                        return@forEachIndexed
                    }
                    TranscriptionReport.appendTranscriptionHeader(liveText, item.name)
                    val fileText = StringBuilder()
                    appendTerminal(terminalLines, "whisper.cpp: begin ${item.name}")
                    postIfCurrent(sessionGeneration) {
                        updateTerminalText(terminalLines)
                    }

                    TranscriptionReport.appendLog(logLines, "Transcrevendo $fileNumber/${convertedItems.size}: ${item.name}")
                    postIfCurrent(sessionGeneration) {
                        setTranscriptionStatus("Transcrevendo $fileNumber/${convertedItems.size}: ${item.name}")
                    }

                    fun makeCallback(languageLabel: String, fases: FasesArquivo): WhisperNative.Callback {
                        val lastTerminalUpdateMs = longArrayOf(0L)
                        // ADENDO 26 §2 — sequência IMUTÁVEL por segmento desta
                        // tentativa: emissão e apresentação falam do MESMO id.
                        var seqSegmento = 0L
                        fun updateTerminalThrottled(force: Boolean = false) {
                            val now = SystemClock.elapsedRealtime()
                            if (force || now - lastTerminalUpdateMs[0] >= 250L) {
                                lastTerminalUpdateMs[0] = now
                                runOnUiThread {
                                    // R2/B2: re-checagem na EXECUÇÃO do post — uma nova
                                    // sessão pode ter começado depois do agendamento.
                                    whisperSession.runIfCurrent(sessionGeneration) {
                                        updateTerminalText(terminalLines)
                                    }
                                }
                            }
                        }
                        return object : WhisperNative.Callback {
                            override fun onSegment(text: String, startMs: Long, endMs: Long) {
                                val segment = text.trim()
                                if (segment.isBlank()) return
                                // ADENDO 26 §2 — EMISSÃO (post agendado) com
                                // sequência própria; o id vale para a tentativa.
                                val sequencia = ++seqSegmento
                                fases.observador.emitido(sequencia)
                                // Adendo 17 §4 — último segmento apresentado e seu
                                // fim: separa "texto na tela" do retorno do compute.
                                fases.ultimoSegmentoEm = SystemClock.elapsedRealtime()
                                if (endMs > fases.ultimoSegmentoFimMs) fases.ultimoSegmentoFimMs = endMs
                                // R12/A2: o ledger do PRODUTOR recebe o segmento
                                // com a identidade desta tentativa. Segmento de um
                                // job/tentativa antiga é recusado (false) e NÃO
                                // entra no resultado atual.
                                TranscriptionJobResults.ledger.appendSegment(
                                    attemptKey, segment, startMs, endMs)
                                synchronized(liveText) {
                                    fileText.append(segment).append('\n')
                                    liveText.append(segment).append('\n')
                                }
                                runOnUiThread {
                                    if (isDestroyed || isFinishing) {
                                        // ADENDO 26 §2 — ausência por DESTROY:
                                        // registrada, não confundida com "ainda na fila".
                                        fases.observador.recusar(
                                            sequencia, WhisperApresentacaoObservador.MotivoRecusa.DESTROY
                                        )
                                        // ADENDO 27 §2 — a UI morreu: fato TIPADO,
                                        // não espera por um post que não vai rodar.
                                        fases.observador.finalizacaoAusente()
                                        publicarReciboFinalSeFechado(
                                            fases.observador, terminalLines, sessionGeneration
                                        )
                                        return@runOnUiThread
                                    }
                                    val executou = whisperSession.runIfCurrent(sessionGeneration) {
                                        // ADENDO 26 §2 — a escrita da view acontece
                                        // DENTRO de `apresentar`: identidade divergente
                                        // NÃO escreve no sucessor.
                                        fases.observador.apresentar(sequencia, attemptKey) {
                                            if (liveTranscriptContainer.visibility != View.VISIBLE) {
                                                liveTranscriptContainer.visibility = View.VISIBLE
                                                liveTranscriptClipboardActions.visibility = View.VISIBLE
                                            }
                                            val cur = liveTranscriptText.text.toString()
                                            val sep = if (cur.isEmpty() || cur.endsWith("\n") || cur.endsWith(" ")) "" else " "
                                            liveTranscriptText.append(sep + segment)
                                            liveTranscriptText.setSelection(liveTranscriptText.text.length)
                                            // ADENDO 21 §3 — APRESENTAÇÃO REAL: dentro
                                            // do post EXECUTADO, DEPOIS de atualizar a
                                            // view (diferente do callback emitido).
                                            fases.ultimoSegmentoApresentadoEm = SystemClock.elapsedRealtime()
                                            // ADENDO 22 §3 — observável pelo teste:
                                            ultimoApresentadoGlobal = fases.ultimoSegmentoApresentadoEm
                                        }
                                    }
                                    if (!executou) {
                                        // Geração trocada: o post executou, mas a view
                                        // deste job já não é corrente — nada foi escrito.
                                        fases.observador.recusar(
                                            sequencia, WhisperApresentacaoObservador.MotivoRecusa.GERACAO_TROCADA
                                        )
                                    }
                                    publicarReciboFinalSeFechado(fases.observador, terminalLines, sessionGeneration)
                                }
                                appendTerminal(terminalLines, "${formatTime(startMs)} --> ${formatTime(endMs)}  $segment")
                                updateTerminalThrottled()
                            }

                            override fun onProgress(progress: Int) {
                                val safeProgress = progress.coerceIn(0, 100)
                                if (safeProgress >= 99) {
                                    // Adendo 17 §4 — primeiro E último 99%: a
                                    // permanência em 99 é o intervalo entre eles.
                                    val agora = SystemClock.elapsedRealtime()
                                    if (fases.primeiro99Em == 0L) fases.primeiro99Em = agora
                                    fases.ultimo99Em = agora
                                    // ADENDO 26 §2 — primeiro/último 99 no MESMO
                                    // relógio/origem do recibo final.
                                    fases.observador.progresso99(agora)
                                }
                                appendTerminal(terminalLines, "whisper.cpp: progress $safeProgress%")
                                runOnUiThread {
                                    whisperSession.runIfCurrent(sessionGeneration) {
                                        setTranscriptionStatus(
                                            "Transcrevendo $fileNumber/${convertedItems.size}: ${item.name} ($languageLabel)... $safeProgress%",
                                            safeProgress
                                        )
                                    }
                                }
                                updateTerminalThrottled()
                            }

                            override fun onNativeLog(line: String) {
                                line.trimEnd().lineSequence()
                                    .filter { it.isNotBlank() }
                                    .forEach { appendTerminal(terminalLines, it) }
                                updateTerminalThrottled(force = true)
                            }
                        }
                    }

                    appendTerminal(terminalLines, "whisper.cpp: language=${selectedLanguage.code}")
                    appendTerminal(terminalLines, "whisper.cpp: build_info")
                    appendTerminal(terminalLines, WhisperNative.buildInfo())
                    appendTerminal(terminalLines, "system_info: ${WhisperNative.systemInfo()}")
                    appendTerminal(terminalLines, "whisper.cpp: calling whisper_full_parallel")
                    // Adendo 16 §3 — pedidas do seletor compartilhado; o efetivo
                    // nativo sai no log (`native params … threads=`).
                    appendTerminal(terminalLines, "whisper.cpp: threads_pedidas=${threadsCongeladasJob} (seletor compartilhado ORT/CPP)")
                    postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
                    val transcribeStartedAt = SystemClock.elapsedRealtime()
                    // R18/C1 — início real do worker (caminho de lote/import).
                    runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, reservaGeneration) }
                    // R2/B2: texto+status do MESMO job numa única chamada (par
                    // protegido); o callback é envolvido pelo controller.
                    // Adendo 17 §4 — cronômetros DESTE arquivo/tentativa (nunca
                    // compartilhados entre arquivos do lote).
                    val fases = FasesArquivo(
                        registrarObservadorApresentacao(attemptKey, sessionDir?.let { File(it, "terminal.txt") })
                    )
                    observadorUltimoArquivo = fases.observador
                    // ADENDO 26 §2 — ORIGEM do recibo: o compute começa AQUI,
                    // depois do preparo/abertura (não no início do teste).
                    fases.observador.inicioCompute(transcribeStartedAt)
                    val (returnedRaw, transcribeStatus) = whisperSession.transcribeAndStatus(
                        sessionGeneration,
                        converted.wavFile.absolutePath,
                        selectedLanguage.code,
                        settings.beamSize,
                        settings.bestOf,
                        settings.wordTimestamps,
                        false,
                        "",
                        makeCallback(selectedLanguage.code, fases)
                    )
                    val retornoEm = SystemClock.elapsedRealtime()
                    // ADENDO 26 §2 — retorno do compute no mesmo domínio do recibo.
                    fases.observador.retorno(retornoEm)
                    // Depois do retorno não há mais segmento a emitir; posts já
                    // emitidos continuam válidos (o último pode executar depois).
                    fases.observador.fecharEmissao()
                    val returnedText = returnedRaw.trim()
                    appendTerminal(terminalLines, "whisper.cpp: whisper_full_parallel returned in ${formatElapsedCompact(retornoEm - transcribeStartedAt)}")
                    // Adendo 17 §4 — separa compute do pós-retorno POR ARQUIVO:
                    // primeiro/último 99 (permanência), último segmento exibido.
                    // Nada aqui simula conclusão: só nomeia a fase real.
                    val fasesLinha =
                        "whisper.cpp: fases job=$sessionGeneration arquivo=${item.name} " +
                            "compute_ms=${retornoEm - transcribeStartedAt} " +
                            "p99_primeiro_ms=${if (fases.primeiro99Em > 0) fases.primeiro99Em - transcribeStartedAt else -1} " +
                            "p99_ultimo_ms=${if (fases.ultimo99Em > 0) fases.ultimo99Em - transcribeStartedAt else -1} " +
                            "ultimo_segmento_ms=${if (fases.ultimoSegmentoEm > 0) fases.ultimoSegmentoEm - transcribeStartedAt else -1} " +
                            "ultimo_segmento_apresentado_ms=${if (fases.ultimoSegmentoApresentadoEm > 0) fases.ultimoSegmentoApresentadoEm - transcribeStartedAt else -1} " +
                            "ultimo_segmento_fim_audio_ms=${fases.ultimoSegmentoFimMs}"
                    appendTerminal(terminalLines, fasesLinha)
                    Log.i(TAG, fasesLinha)
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            setTranscriptionStatus("Processando resultado de ${item.name}...")
                        }
                    }
                    postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
                    val parsed = WhisperResultParser.parse(returnedText, transcribeStatus)
                    val parseEm = SystemClock.elapsedRealtime()
                    fases.observador.parse(parseEm)
                    ultimoRetornoEm = retornoEm
                    ultimoParseEm = parseEm
                    // R8/A2: o aviso de FA ATUALIZA com o estado ESTRUTURADO do
                    // MESMO job (SIG_FA_EXEC deste transcribe) — distingue CARGA
                    // (SIG_FA_STATUS) de EXECUÇÃO e não herda do job anterior.
                    if (settings.flashAttention) {
                        val faNow = runCatching { whisperSession.loadLogForDiagnostics() }.getOrDefault("")
                        FlashAttentionNotice.message(true, backend.nativeKind, faNow)?.let { faMsg ->
                            appendTerminal(terminalLines, "[FA exec] $faMsg")
                            TranscriptionReport.appendLog(logLines, "[FA exec] $faMsg")
                        }
                        FlashAttentionNotice.executionSummary(true, backend.nativeKind, faNow)?.let { execLine ->
                            appendTerminal(terminalLines, "[FA estado] $execLine")
                            TranscriptionReport.appendLog(logLines, "[FA estado] $execLine")
                        }
                        postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
                    }
                    when (parsed) {
                        is WhisperTranscriptResult.Cancelled -> throw CancellationException(parsed.message)
                        is WhisperTranscriptResult.Error -> throw IllegalStateException(parsed.message)
                        is WhisperTranscriptResult.NoSpeech -> {
                            // W10: sem fala não é erro genérico nem sucesso silencioso: pula o
                            // arquivo com a causa explícita no terminal e no log.
                            TranscriptionJobResults.ledger.finishAttempt(
                                attemptKey, JobTerminalState.NO_SPEECH, transcribeStatus
                            )
                            appendTerminal(terminalLines, "sem fala detectada em ${item.name}")
                            TranscriptionReport.appendLog(logLines, "Sem fala detectada em ${item.name}")
                            postIfCurrent(sessionGeneration) {
                                updateTerminalText(terminalLines)
                            }
                            return@forEachIndexed
                        }
                        is WhisperTranscriptResult.Success -> {
                            checkNotCancelled()
                            if (fileText.isBlank() && parsed.text.isNotBlank()) {
                                TranscriptionJobResults.ledger.appendSegment(attemptKey, parsed.text)
                                synchronized(liveText) {
                                    fileText.append(parsed.text).append('\n')
                                    liveText.append(parsed.text).append('\n')
                                }
                                appendTerminal(terminalLines, parsed.text)
                            }
                            if (fileText.isBlank()) throw IllegalStateException("transcrição vazia em ${item.name}")
                            // R12/A2: fecha a tentativa no MESMO terminal em que o
                            // texto foi aceito (SUCCESS + status nativo "ok").
                            TranscriptionJobResults.ledger.finishAttempt(
                                attemptKey, JobTerminalState.SUCCESS, transcribeStatus
                            )
                            fontesConcluidas.incrementAndGet()
                        }
                    }

                    TranscriptionReport.appendTranscriptionSeparator(liveText)
                    appendTerminal(terminalLines, "whisper.cpp: end ${item.name}")
                    val text = fileText.toString().trim()
                    val individual = uniqueOutputFile(perFileDir, "${TranscriptionReport.safeBaseName(item.name)}.txt")
                    individual.writeText(text, Charsets.UTF_8)
                    // ADENDO 26 §2 — PERSISTÊNCIA do arquivo, mesma origem.
                    fases.observador.persistencia(SystemClock.elapsedRealtime())
                    // Fotografia do worker: pode sair PENDENTE se o post do
                    // último segmento ainda não executou — o fechamento real é
                    // publicado quando o post executa (rotulo=final).
                    fases.observador.linha("fase1").let { linha ->
                        appendTerminal(terminalLines, linha)
                        Log.i(TAG, linha)
                    }
                    results += TranscriptionResult(item.name, text, individual, converted.durationSeconds)

                    TranscriptionReport.appendLog(logLines, "Concluído: ${item.name}")
                    postIfCurrent(sessionGeneration) {
                        updateTerminalText(terminalLines)
                    }
                }

                // R12/A2: TERMINAL do job publicado pelo PRODUTOR, com
                // identidade e origem do texto. `job.json` viaja junto do
                // export do produto (transcricoes.txt/html) — quem consome
                // sabe de QUAL job é o texto e se ele é elegível a métrica.
                val jobResult = TranscriptionJobResults.ledger.publishJob(
                    jobId, sessionGeneration, JobTerminalState.SUCCESS, "ok"
                )
                // R14/C2 — rota FA efetiva DESTE job no artefato.
                logFaRoute("file")
                releaseLoadedModel()
                appendTerminal(terminalLines, "model released")
                tempWavDir?.deleteRecursively()
                appendTerminal(terminalLines, "temporary wav files removed")
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val txtFile = File(sessionDir, "transcricoes.txt")
                val htmlFile = File(sessionDir, "transcricoes.html")
                val sessionLogFile = File(sessionDir, "log.txt")
                val sessionTerminalFile = File(sessionDir, "terminal.txt")
                txtFile.writeText(liveText.toString(), Charsets.UTF_8)
                htmlFile.writeText(TranscriptionReport.buildHtml(results.map { TranscriptionReport.Row(it.fileName, it.text) }), Charsets.UTF_8)
                jobResult?.let {
                    File(sessionDir, "job.json").writeText(it.toJsonString(), Charsets.UTF_8)
                    TranscriptionReport.appendLog(
                        logLines,
                        "Resultado: job=${it.key.jobId} attempt=${it.key.attemptId} terminal=${it.terminal.wire} " +
                            "origem=${it.origin.name.lowercase()} wer_eligivel=${it.werEligible}"
                    )
                }

                val report = buildReport(model, backend, items.size, totalAudioSeconds, elapsedMs, modelLoadMs, threadsCongeladasJob)
                TranscriptionReport.appendLog(logLines, report)
                sessionLogFile.writeText(logLines.toString(), Charsets.UTF_8)
                sessionTerminalFile.writeText(snapshotText(terminalLines), Charsets.UTF_8)
                // Adendo 17 §4 — fim dos writes: retorno→parse e parse→writes do
                // ÚLTIMO arquivo (o M1 de cada arquivo já separou compute de
                // retorno). Re-snapshot para a linha entrar no terminal.txt.
                val fimWritesEm = SystemClock.elapsedRealtime()
                val m2Linha =
                    "whisper.cpp: fases job=$sessionGeneration retorno_ate_parse_ms=${ultimoParseEm - ultimoRetornoEm} " +
                        "parse_ate_writes_ms=${fimWritesEm - ultimoParseEm}"
                appendTerminal(terminalLines, m2Linha)
                Log.i(TAG, m2Linha)
                sessionTerminalFile.writeText(snapshotText(terminalLines), Charsets.UTF_8)
                observadorUltimoArquivo?.persistencia()
                val duracaoTranscritaMs =
                    (results.sumOf { it.durationSeconds } * 1000.0).toLong().takeIf { it > 0L }
                mostrarResumo(
                    modelo = model.label,
                    backendLabel = hardwareEfetivo,
                    concluidos = fontesConcluidas.get(),
                    total = items.size,
                    duracaoMs = duracaoTranscritaMs,
                    tempoMs = elapsedMs,
                    // Parcial = nem toda fonte produziu texto (NoSpeech, falha
                    // recuperada); nunca chamar a seleção inteira de concluída.
                    statusResumo =
                        if (fontesConcluidas.get() == items.size) WhisperResumoStatus.CONCLUIDO
                        else WhisperResumoStatus.PARCIAL,
                    geracao = sessionGeneration,
                )
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        setTranscriptionStatus("Finalizando transcrição...")
                    }
                }

                val outputSession = OutputSession(sessionDir, txtFile, htmlFile, sessionLogFile)
                runOnUiThread {
                    whisperSession.runIfCurrent(sessionGeneration) {
                    lastSession = outputSession
                    tempSessionDir = sessionDir
                    isTranscribing = false
                    cancelRequested = false
                    stopTranscriptionTimer()
                    setBusy(false)
                    
                    outputFileName.visibility = View.GONE
                    
                    // O1-R2 (DEF-WCPP-002) — a sessão de saída da rota de arquivo
                    // passa a ter identidade (jobId/geração/origem/SHA do texto).
                    WhisperSaidaSessao.sessaoPara(
                        origem = WhisperSaidaSessao.Origem.ARQUIVO,
                        jobId = jobId.toString(),
                        geracao = sessionGeneration,
                        texto = liveText.toString().trim(),
                        pasta = sessionDir.absolutePath,
                        temArquivos = txtFile.isFile,
                        shaEntrada = shaEntradaDoReciboOrt(liveText.toString()),
                    )?.let { sessao -> saidaSessao = saidaSessao.abrir(sessao) }
                    // Visibilidade das ações = existência de sessão exportável:
                    // nunca botão visível que falha em silêncio (DEF-WCPP-008).
                    aplicarEstadoSaida()
                    // O1-R3/B1 (DEF-WCPP-015) — sucesso SEM texto: não há sessão
                    // publicada, então as ações recusam com motivo explícito.
                    encerrarSaidaSemSessao("Nenhum texto produzido para esta transcrição.")

                    val fullText = liveText.toString().trim()
                    if (fullText.isNotBlank()) {
                        liveTranscriptText.setText(fullText)
                        liveTranscriptContainer.visibility = View.VISIBLE
                        liveTranscriptClipboardActions.visibility = View.VISIBLE
                    }
                    
                    status.text = "Transcrição concluída com sucesso! Clique no disquete para salvar."
                    updateTerminalText(terminalLines)
                    whisperScroll.post { whisperScroll.smoothScrollTo(0, outputActions.bottom) }
                    updateTranscribeEnabled()
                    // ADENDO 26 §2 — finalização no MESMO domínio do recibo; se o
                    // último post de segmento já executou, o recibo final sai aqui.
                    observadorUltimoArquivo?.let { obs ->
                        obs.finalizacao()
                        publicarReciboFinalSeFechado(obs, terminalLines, sessionGeneration)
                    }
                    }
                }
                // R11/D4 — TERMINAL do job de arquivo: libera lock/notificação.
                WhisperJobService.finishJob(reservaGeneration, "SUCCESS")
                // ADENDO 26 §2 — terminal/liberação: só marca LIBERACAO quando a
                // reserva DESTE job realmente não está mais presa.
                observadorUltimoArquivo?.let { obs ->
                    if (isDestroyed || isFinishing || !whisperSession.isCurrent(sessionGeneration)) {
                        obs.finalizacaoAusente()
                    }
                    obs.terminal(
                        liberacaoConfirmada = !WorkerReservationStore.heldBy(reservaGeneration)
                    )
                    publicarReciboFinalSeFechado(obs, terminalLines, sessionGeneration)
                }
            } catch (e: CancellationException) {
                Log.i(TAG, "Transcription cancelled", e)
                // R12/A2: terminal do PRODUTOR. Sem decode deste job o texto é
                // NONE (export vazio/sem resultado); com fala já decodificada é
                // PARTIAL e continua marcado como parcial — nunca vira o texto
                // do job anterior nem "sucesso" para WER.
                val cancelResult = TranscriptionJobResults.ledger.publishJob(
                    jobId, sessionGeneration, JobTerminalState.CANCELLED, "cancelled"
                )
                val cancelExport = TranscriptionJobResults.ledger.exportOf(cancelResult)
                releaseLoadedModel()
                tempWavDir?.deleteRecursively()
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val duracaoTranscritaCancelMs =
                    (results.sumOf { it.durationSeconds } * 1000.0).toLong().takeIf { it > 0L }
                // R12/§3 — cancelado com a contagem REAL do que já tinha sido
                // aceito (lote interrompido não pode dizer "0 de N" nem "N de N").
                mostrarResumo(
                    modelo = model.label,
                    backendLabel = hardwareEfetivo,
                    concluidos = fontesConcluidas.get(),
                    total = items.size,
                    duracaoMs = duracaoTranscritaCancelMs,
                    tempoMs = elapsedMs,
                    statusResumo = WhisperResumoStatus.CANCELADO,
                    geracao = sessionGeneration,
                )
                val cancelReport = buildErrorReport(
                    title = "Transcrição cancelada pelo usuário.",
                    elapsedMs = elapsedMs,
                    modelLoadMs = modelLoadMs,
                    progressValue = currentTranscriptionProgress
                )
                appendTerminal(terminalLines, "CANCELADO: transcrição cancelada pelo usuário")
                appendTerminal(terminalLines, cancelReport)
                TranscriptionReport.appendLog(logLines, cancelReport)
                sessionDir?.let {
                    try {
                        File(it, "log.txt").writeText(logLines.toString(), Charsets.UTF_8)
                        File(it, "terminal.txt").writeText(snapshotText(terminalLines), Charsets.UTF_8)
                        cancelResult?.let { r ->
                            File(it, "job.json").writeText(r.toJsonString(), Charsets.UTF_8)
                        }
                        observadorUltimoArquivo?.persistencia()
                    } catch (_: Throwable) {
                    }
                }
                runOnUiThread {
                    whisperSession.runIfCurrent(sessionGeneration) {
                    isTranscribing = false
                    cancelRequested = false
                    stopTranscriptionTimer()
                    setBusy(false)
                    // R12/A2: a UI só mostra o que é DESTE job. Com parcial, o
                    // painel exibe o parcial com a identidade do job; sem
                    // parcial, o painel fica vazio (nada herdado do job anterior).
                    if (!cancelExport.empty) {
                        liveTranscriptText.setText(cancelExport.text)
                        liveTranscriptContainer.visibility = View.VISIBLE
                        liveTranscriptClipboardActions.visibility = View.VISIBLE
                        status.text = cancelReport + "\nPARCIAL do job " +
                            "${cancelResult?.key?.shortForm} — sem WER"
                    } else {
                        liveTranscriptText.setText("")
                        liveTranscriptContainer.visibility = View.GONE
                        liveTranscriptClipboardActions.visibility = View.GONE
                        status.text = cancelReport + "\nSEM resultado do job atual (nada decodificado)"
                    }
                    updateTerminalText(terminalLines)
                    updateTranscribeEnabled()
                    // O1-R3/B1 (DEF-WCPP-015) — job CANCELADO sem sessão: as
                    // ações continuam recusando com o motivo do terminal.
                    encerrarSaidaSemSessao(
                        WhisperSaidaSessao.MOTIVO_CANCELADO,
                        invalidaPor = "cancelado",
                    )
                    }
                }
                // R11/D4 — TERMINAL tipado (cancel): libera lock/notificação.
                WhisperJobService.finishJob(reservaGeneration, "CANCELLED")
                // ADENDO 27 §2 — o recibo fecha no CANCEL/ERRO com o mesmo
                // contrato do sucesso (terminal + liberação provada).
                observadorUltimoArquivo?.let { obs ->
                    obs.finalizacaoAusente()
                    obs.terminal(
                        liberacaoConfirmada = !WorkerReservationStore.heldBy(reservaGeneration)
                    )
                    publicarReciboFinalSeFechado(obs, terminalLines, sessionGeneration)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Transcription failed", e)
                val errorResult = TranscriptionJobResults.ledger.publishJob(
                    jobId, sessionGeneration, JobTerminalState.ERROR, "error"
                )
                val errorExport = TranscriptionJobResults.ledger.exportOf(errorResult)
                releaseLoadedModel()
                tempWavDir?.deleteRecursively()
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                val errorMessage = e.message ?: "falha inesperada"
                val duracaoTranscritaErroMs =
                    (results.sumOf { it.durationSeconds } * 1000.0).toLong().takeIf { it > 0L }
                // R12/§3 — erro com a contagem REAL do que foi aceito antes da
                // falha; o status é Erro, não Concluído/Parcial.
                mostrarResumo(
                    modelo = model.label,
                    backendLabel = hardwareEfetivo,
                    concluidos = fontesConcluidas.get(),
                    total = items.size,
                    duracaoMs = duracaoTranscritaErroMs,
                    tempoMs = elapsedMs,
                    statusResumo = WhisperResumoStatus.ERRO,
                    geracao = sessionGeneration,
                )
                val errorReport = buildErrorReport(
                    title = "Erro: $errorMessage",
                    elapsedMs = elapsedMs,
                    modelLoadMs = modelLoadMs,
                    progressValue = currentTranscriptionProgress
                )
                appendTerminal(terminalLines, "ERROR: $errorMessage")
                appendTerminal(terminalLines, errorReport)
                TranscriptionReport.appendLog(logLines, errorReport)
                sessionDir?.let {
                    try {
                        File(it, "log.txt").writeText(logLines.toString(), Charsets.UTF_8)
                        File(it, "terminal.txt").writeText(snapshotText(terminalLines), Charsets.UTF_8)
                        errorResult?.let { r ->
                            File(it, "job.json").writeText(r.toJsonString(), Charsets.UTF_8)
                        }
                        observadorUltimoArquivo?.persistencia()
                    } catch (_: Throwable) {
                    }
                }
                runOnUiThread {
                    whisperSession.runIfCurrent(sessionGeneration) {
                    isTranscribing = false
                    cancelRequested = false
                    stopTranscriptionTimer()
                    setBusy(false)
                    // R12/A2: erro também não herda texto: só o parcial DESTE
                    // job (marcado) ou painel vazio.
                    if (!errorExport.empty) {
                        liveTranscriptText.setText(errorExport.text)
                        liveTranscriptContainer.visibility = View.VISIBLE
                        liveTranscriptClipboardActions.visibility = View.VISIBLE
                        status.text = errorReport + "\nPARCIAL do job " +
                            "${errorResult?.key?.shortForm} — sem WER"
                    } else {
                        liveTranscriptText.setText("")
                        liveTranscriptContainer.visibility = View.GONE
                        liveTranscriptClipboardActions.visibility = View.GONE
                        status.text = errorReport + "\nSEM resultado do job atual (nada decodificado)"
                    }
                    updateTerminalText(terminalLines)
                    updateTranscribeEnabled()
                    // O1-R3/B1 (DEF-WCPP-015) — job com ERRO sem sessão: as ações
                    // recusam com o motivo do terminal (nada do job anterior).
                    encerrarSaidaSemSessao(status.text.toString())
                    }
                }
                // R11/D4 — TERMINAL tipado (erro): libera lock/notificação.
                WhisperJobService.finishJob(reservaGeneration, "ERROR")
                // ADENDO 27 §2 — o recibo fecha no CANCEL/ERRO com o mesmo
                // contrato do sucesso (terminal + liberação provada).
                observadorUltimoArquivo?.let { obs ->
                    obs.finalizacaoAusente()
                    obs.terminal(
                        liberacaoConfirmada = !WorkerReservationStore.heldBy(reservaGeneration)
                    )
                    publicarReciboFinalSeFechado(obs, terminalLines, sessionGeneration)
                }
            }
        }.start()
    }

    private fun convertToWav(inputFile: File, wavFile: File, originalName: String, terminalLines: StringBuilder, sessionGeneration: Long) {
        val arguments = arrayOf(
            "-y",
            "-i", inputFile.absolutePath,
            "-vn",
            "-ar", "16000",
            "-ac", "1",
            "-c:a", "pcm_s16le",
            "-f", "wav",
            wavFile.absolutePath
        )
        appendTerminal(terminalLines, "# original: $originalName")
        appendTerminal(terminalLines, "ffmpeg ${arguments.joinToString(" ")}")
        postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
        val convertSession = executeFfmpegWithTerminal(arguments, terminalLines, sessionGeneration)
        if (!ReturnCode.isSuccess(convertSession.returnCode) || !wavFile.exists() || wavFile.length() == 0L) {
            val logTail = convertSession.allLogsAsString.orEmpty().lines().takeLast(2).joinToString(" ")
            throw IllegalStateException("falha ao converter áudio. ${logTail.take(90)}")
        }
    }

    private fun executeFfmpegWithTerminal(arguments: Array<String>, terminalLines: StringBuilder, sessionGeneration: Long): FFmpegSession {
        val latch = CountDownLatch(1)
        val sessionRef = AtomicReference<FFmpegSession>()
        FFmpegKit.executeWithArgumentsAsync(
            arguments,
            { session ->
                sessionRef.set(session)
                latch.countDown()
            },
            { log ->
                appendTerminal(terminalLines, log.message.orEmpty().trimEnd())
                postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
            },
            { statistics ->
                appendTerminal(terminalLines, "ffmpeg stats: time=${statistics.time} size=${statistics.size} bitrate=${statistics.bitrate} speed=${statistics.speed}")
                postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
            }
        )
        latch.await()
        return sessionRef.get()
    }

    private fun prepareWavFiles(
        items: List<MediaItem>,
        tempWavDir: File,
        terminalLines: StringBuilder,
        logLines: StringBuilder,
        sessionGeneration: Long
    ): List<ConvertedMediaItem> {
        val copiedInputs = items.mapIndexed { index, item ->
            val fileNumber = index + 1
            appendTerminal(terminalLines, "")
            appendTerminal(terminalLines, "prepare input[$fileNumber/${items.size}]: ${item.name}")
            TranscriptionReport.appendLog(logLines, "Preparando $fileNumber/${items.size}: ${item.name}")
            postIfCurrent(sessionGeneration) {
                status.text = "Preparando $fileNumber/${items.size}: ${item.name}"
                updateTerminalText(terminalLines)
            }

            val copyStartedAt = SystemClock.elapsedRealtime()
            val inputFile = copyUriToCache(item.uri, item.name)
            val wavFile = File(tempWavDir, "${index + 1}_${TranscriptionReport.safeBaseName(item.name)}.wav")
            val inputWavInfo = readWavInfo(inputFile)
            appendTerminal(terminalLines, "copy input done in ${formatElapsedCompact(SystemClock.elapsedRealtime() - copyStartedAt)}")
            postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
            PreparedInput(index, item, inputFile, wavFile, inputWavInfo)
        }

        val needsFfmpeg = copiedInputs.count { it.wavInfo?.isWhisperReady != true }
        val parallelism = if (needsFfmpeg > 1) {
            (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1).coerceAtMost(needsFfmpeg)
        } else {
            1
        }
        appendTerminal(
            terminalLines,
            if (needsFfmpeg > 1) {
                "ffmpeg parallel conversions: $needsFfmpeg arquivo(s), $parallelism worker(s)"
            } else {
                "ffmpeg parallel conversions: not needed"
            }
        )
        TranscriptionReport.appendLog(logLines, "Conversões FFmpeg necessárias: $needsFfmpeg; paralelismo: $parallelism")
        postIfCurrent(sessionGeneration) {
            status.text = if (needsFfmpeg > 1) {
                "Convertendo $needsFfmpeg arquivos em paralelo..."
            } else {
                "Preparando áudio..."
            }
            updateTerminalText(terminalLines)
        }

        val executor = Executors.newFixedThreadPool(parallelism)
        return try {
            val futures = copiedInputs.map { prepared ->
                executor.submit<ConvertedMediaItem> {
                    prepareSingleWav(prepared, terminalLines, logLines, sessionGeneration)
                }
            }
            futures.map { it.get() }.sortedBy { it.index }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun prepareSingleWav(
        prepared: PreparedInput,
        terminalLines: StringBuilder,
        logLines: StringBuilder,
        sessionGeneration: Long
    ): ConvertedMediaItem {
        val prepareStartedAt = SystemClock.elapsedRealtime()
        try {
            if (prepared.wavInfo?.isWhisperReady == true) {
                appendTerminal(terminalLines, "[${prepared.item.name}] ffmpeg skipped: input already WAV PCM s16le mono 16000 Hz")
                prepared.inputFile.copyTo(prepared.wavFile, overwrite = true)
                TranscriptionReport.appendLog(logLines, "FFmpeg dispensado: ${prepared.item.name} já está em WAV 16 kHz mono.")
            } else {
                convertToWav(prepared.inputFile, prepared.wavFile, prepared.item.name, terminalLines, sessionGeneration)
            }
            appendTerminal(terminalLines, "[${prepared.item.name}] wav preparation done in ${formatElapsedCompact(SystemClock.elapsedRealtime() - prepareStartedAt)}")
            val durationStartedAt = SystemClock.elapsedRealtime()
            val duration = wavDurationSeconds(prepared.wavFile)
            appendTerminal(terminalLines, "[${prepared.item.name}] wav duration read in ${formatElapsedCompact(SystemClock.elapsedRealtime() - durationStartedAt)} (${formatSeconds(duration)})")
            TranscriptionReport.appendLog(logLines, "WAV temporário pronto: ${prepared.item.name}")
            postIfCurrent(sessionGeneration) {
                updateTerminalText(terminalLines)
            }
            return ConvertedMediaItem(prepared.index, prepared.item, prepared.wavFile, duration)
        } finally {
            prepared.inputFile.delete()
        }
    }

    private fun copyUriToCache(uri: Uri, displayName: String): File {
        val extension = displayName.substringAfterLast('.', "tmp").ifBlank { "tmp" }
        val inputFile = File(cacheDir, "whisper_input_${System.currentTimeMillis()}.$extension")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(inputFile).use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("não consegui abrir o arquivo selecionado")
        return inputFile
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

    private fun snapshotText(builder: StringBuilder): String {
        return synchronized(builder) { builder.toString() }
    }

    private fun updateTerminalText(builder: StringBuilder) {
        // R9/B2: o histórico inteiro é reconstruído/medido no máximo uma vez por
        // janela de publicação (antes: a cada linha anexada).
        terminalPublisher.request {
            snapshotText(builder).ifBlank { "$ whisper --aguardando arquivo" }
        }
    }

    /** R9/B2: rolagem do terminal para o fim após a publicação coalescida. */
    private fun scrollTerminalToBottom() {
        val layout = terminalText.layout ?: return
        val scrollAmount = layout.getLineTop(terminalText.lineCount) - terminalText.height +
            terminalText.totalPaddingTop + terminalText.totalPaddingBottom
        terminalText.scrollTo(0, scrollAmount.coerceAtLeast(0))
    }

    private fun filterWhisperWav(input: File, vad: LocalVad.Selection): File {
        if (vad.mode == LocalVad.Mode.NONE) return input
        val filtered = File(input.parentFile, "${input.nameWithoutExtension}_vad.wav")
        try {
            LocalVad.filter(this, input, filtered, vad)
            return filtered
        } catch (failure: Exception) {
            filtered.delete()
            throw failure
        }
    }

    private fun setDecodingEnabled(enabled: Boolean) {
        checkboxFlashAttention.isEnabled = enabled
        checkboxWordTimestamps.isEnabled = enabled
        inputBeamSize.isEnabled = enabled
        inputBestOf.isEnabled = enabled
        findViewById<View>(R.id.btn_beam_size_dec).isEnabled = enabled
        findViewById<View>(R.id.btn_beam_size_inc).isEnabled = enabled
        findViewById<View>(R.id.btn_best_of_dec).isEnabled = enabled
        findViewById<View>(R.id.btn_best_of_inc).isEnabled = enabled
        cppDecodingControls.alpha = if (enabled) 1f else 0.55f
    }

    private fun readDecodingSettings(): WhisperDecodingSettings {
        val beam = inputBeamSize.text.toString().toIntOrNull()?.coerceIn(1, 16) ?: DEFAULT_BEAM_SIZE
        val bestOf = inputBestOf.text.toString().toIntOrNull()?.coerceIn(1, 16) ?: DEFAULT_BEST_OF
        inputBeamSize.setText(beam.toString())
        inputBestOf.setText(bestOf.toString())
        return WhisperDecodingSettings(
            vad = vadSelection(),
            flashAttention = WhisperSelectors.flashAttention(
                WhisperOrtRoute.isEnabled(this), checkboxFlashAttention.isChecked,
            ),
            wordTimestamps = checkboxWordTimestamps.isChecked,
            beamSize = beam,
            bestOf = bestOf
        )
    }

    private fun createSessionDir(): File {
        val root = whisperOutputRoot()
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

    private fun whisperOutputRoot(): File {
        val publicRoot = File(
            File(Environment.getExternalStorageDirectory(), SIG_OUTPUT_FOLDER),
            WHISPER_OUTPUT_FOLDER
        )
        val appSpecificRoot = File(
            getExternalFilesDir(null) ?: filesDir,
            WHISPER_OUTPUT_FOLDER
        )
        val preferredRoot = SttOutputStorage.chooseRoot(
            publicRoot = publicRoot,
            appSpecificRoot = appSpecificRoot,
            publicStorageAvailable = this.hasPublicStorageAccess()
        )
        val candidates = if (preferredRoot == publicRoot) {
            listOf(publicRoot, appSpecificRoot)
        } else {
            listOf(appSpecificRoot)
        }
        return candidates.firstOrNull { SttOutputStorage.ensureDirectory(it) }
            ?: throw IllegalStateException("não consegui preparar o armazenamento da sessão")
    }

    private fun retireLegacyGlobalLog() {
        val app = applicationContext
        Thread({
            SttOutputStorage.retireLegacyWhisperLog(
                publicStorage = Environment.getExternalStorageDirectory().takeIf { app.hasPublicStorageAccess() },
                externalFiles = app.getExternalFilesDir(null),
                internalFiles = app.filesDir,
            )
        }, "whisper-legacy-log-cleanup").start()
    }

    private fun Context.hasPublicStorageAccess(): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            else -> true
        }
    }

    /**
     * R11 §5 — resumo do job encerrado. Valores congelados; dado não mensurável
     * vira "indisponível" dentro de [WhisperResumo], nunca número inventado.
     */
    /**
     * R12/§3 — resumo pertence ao job encerrado: nova rota começa sem resumo na
     * tela. [transcribeSelectedMedia] já fazia isso; aqui cobre os microfones.
     */
    private fun limparResumo() {
        resumoText.text = ""
        resumoText.visibility = View.GONE
    }

    /**
     * O1-R1 B4 — hardware EFETIVO para o cartão do ao vivo.
     * ORT: compõe as rotas efetivas por chunk (`liveRotasEfetivas`); vazio =
     * sem recibo = `indisponível` genuíno (nunca o pedido no lugar do efetivo).
     * CPP (`liveModeloOrtId == null`): mantém o `fallback` (efetivo do WCPP).
     */
    private fun hardwareEfetivoLiveParaCartao(fallback: String?, chamada: String = "-"): String? {
        val modeloId = liveModeloOrtId ?: run {
            WhisperLabSeams.cartaoHardwareComposto(chamada, null, emptyList(), fallback, null)
            return null
        }
        val rotas = liveRotasEfetivas.rotas()
        val composto = WhisperResumo.comporHardware(rotas, modeloId, null)
        // O1-R4/B1 — diagnóstico (no-op no produto): o estado EXATO do cartão no
        // instante da composição, com as rotas acumuladas até aqui.
        WhisperLabSeams.cartaoHardwareComposto(chamada, modeloId, rotas, fallback, composto)
        return composto
    }

    private fun mostrarResumo(
        modelo: String?,
        backendLabel: String?,
        concluidos: Int,
        total: Int,
        duracaoMs: Long?,
        tempoMs: Long?,
        statusResumo: WhisperResumoStatus,
        streaming: Boolean = false,
        geracao: Long? = null,
        // O1-R4/B2 — hardware EFETIVO já composto (contagem por rota inclusa).
        // `null` = caminho sem composição: normaliza o rótulo bruto do recibo.
        hardwareEfetivo: String? = null,
    ) {
        val hardware = WhisperResumo.hardwareDoCartao(hardwareEfetivo, backendLabel)
        val resumo = WhisperResumo(
            modelo = modelo,
            hardware = hardware,
            concluidos = concluidos,
            total = total,
            duracaoAudioMs = duracaoMs,
            tempoProcessamentoMs = tempoMs,
            status = statusResumo,
            streaming = streaming,
        )
        // O1-R4/B1 — diagnóstico (no-op no produto): o que a UI VAI exibir na
        // linha `Hardware:` depois da normalização do cartão.
        WhisperLabSeams.cartaoHardwareFinal(backendLabel, hardwareEfetivo, resumo.hardware)
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            // R12/§3 — identidade do job: callback de geração antiga NÃO publica.
            // `geracao == null` só é aceito para recibo pendente/rota sem job vivo.
            if (geracao != null && geracao != currentSessionGeneration) {
                Log.i(TAG, "resumo descartado: geração $geracao != atual $currentSessionGeneration")
                return@runOnUiThread
            }
            resumoText.text = resumo.texto()
            resumoText.visibility = View.VISIBLE
        }
    }

    private fun buildReport(
        model: WhisperModel,
        backend: WhisperBackend,
        fileCount: Int,
        totalAudioSeconds: Double,
        elapsedMs: Long,
        modelLoadMs: Long,
        threadsPedidas: Int = 0,
    ): String {
        val elapsedSeconds = (elapsedMs / 1000.0).coerceAtLeast(0.001)
        val efficiency = totalAudioSeconds / elapsedSeconds
        return listOf(
            "Modelo: ${model.label} (${backend.reportLabel})",
            // Adendo 16 §3/§5 — pedidas do seletor compartilhado; a efetiva do
            // CPP sai no log (`native params … threads=`).
            "Threads pedidas: $threadsPedidas (seletor compartilhado ORT/CPP)",
            "Arquivos: $fileCount",
            "Total de áudio processado: ${formatSeconds(totalAudioSeconds)}",
            "Tempo de carregamento do modelo: ${formatElapsedCompact(modelLoadMs)}",
            "Tempo de processamento: ${formatSeconds(elapsedSeconds)}",
            "Eficiência: ${String.format(Locale.US, "%.2fx", efficiency)}"
        ).joinToString("\n")
    }

    private fun buildErrorReport(
        title: String,
        elapsedMs: Long,
        modelLoadMs: Long,
        progressValue: Int
    ): String {
        val lines = mutableListOf(
            title,
            "Tempo decorrido: ${formatElapsedCompact(elapsedMs)}",
            "Progresso: ${progressValue.coerceIn(0, 100)}%"
        )
        if (modelLoadMs > 0L) {
            lines += "Tempo de carregamento do modelo: ${formatElapsedCompact(modelLoadMs)}"
        }
        return lines.joinToString("\n")
    }

    private fun wavDurationSeconds(wavFile: File): Double {
        return readWavInfo(wavFile)?.durationSeconds ?: 0.0
    }

    private fun readWavInfo(wavFile: File): WavInfo? {
        RandomAccessFile(wavFile, "r").use { file ->
            val riff = ByteArray(4)
            file.readFully(riff)
            file.skipBytes(4)
            val wave = ByteArray(4)
            file.readFully(wave)
            if (String(riff) != "RIFF" || String(wave) != "WAVE") return null
            var audioFormat = 0
            var channels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataSize = 0
            while (file.filePointer < file.length()) {
                val chunk = ByteArray(4)
                file.readFully(chunk)
                val size = file.readLittleInt()
                when (String(chunk)) {
                    "fmt " -> {
                        audioFormat = file.readLittleShort()
                        channels = file.readLittleShort()
                        sampleRate = file.readLittleInt()
                        file.skipBytes(6)
                        bitsPerSample = file.readLittleShort()
                        val remaining = size - 16
                        if (remaining > 0) file.skipBytes(remaining)
                    }
                    "data" -> {
                        dataSize = size
                        file.seek(file.filePointer + size + (size % 2))
                    }
                    else -> file.seek(file.filePointer + size + (size % 2))
                }
            }
            val bytesPerSecond = sampleRate.toDouble() * channels.toDouble() * (bitsPerSample.toDouble() / 8.0)
            val duration = if (bytesPerSecond > 0.0) dataSize.toDouble() / bytesPerSecond else 0.0
            return WavInfo(audioFormat, channels, sampleRate, bitsPerSample, dataSize, duration)
        }
    }

    private fun RandomAccessFile.readLittleShort(): Int {
        val b1 = read()
        val b2 = read()
        if (b2 < 0) return 0
        return (b1 and 0xff) or ((b2 and 0xff) shl 8)
    }

    private fun RandomAccessFile.readLittleInt(): Int {
        val b1 = read()
        val b2 = read()
        val b3 = read()
        val b4 = read()
        if (b4 < 0) return 0
        return (b1 and 0xff) or ((b2 and 0xff) shl 8) or ((b3 and 0xff) shl 16) or ((b4 and 0xff) shl 24)
    }

    private fun uniqueOutputFile(outputDir: File, outputName: String): File {
        val base = outputName.substringBeforeLast('.', outputName)
        val extension = outputName.substringAfterLast('.', "")
        var candidate = File(outputDir, outputName)
        var suffix = 2
        while (candidate.exists()) {
            candidate = File(outputDir, "${base}_$suffix.$extension")
            suffix++
        }
        return candidate
    }

    private fun modelFile(model: WhisperModel): File {
        return model.file
    }

    private fun modelsDir(): File {
        return getExternalFilesDir("whisper_models")
            ?: File(filesDir, "whisper_models")
    }

    private fun officialModels(): List<WhisperModel> {
        val dir = modelsDir().apply { mkdirs() }
        // Tamanhos medidos no R2 em 25/09/2026 (HEAD): o v3Turbo são 1,6 GB e o
        // diálogo precisa dizer isso antes de o usuário aceitar.
        return listOf(
            WhisperModel(
                "tiny",
                "ggml-tiny.bin",
                File(dir, "ggml-tiny.bin"),
                "$MODEL_BASE_URL/ggml-tiny.bin",
                77_691_713L
            ),
            WhisperModel(
                "base",
                "ggml-base.bin",
                File(dir, "ggml-base.bin"),
                "$MODEL_BASE_URL/ggml-base.bin",
                147_951_465L
            ),
            WhisperModel(
                "small",
                "ggml-small.bin",
                File(dir, "ggml-small.bin"),
                "$MODEL_BASE_URL/ggml-small.bin",
                487_601_967L
            ),
            WhisperModel(
                "v3Turbo",
                "ggml-large-v3-turbo.bin",
                File(dir, "ggml-large-v3-turbo.bin"),
                "$MODEL_BASE_URL/ggml-large-v3-turbo.bin",
                1_624_555_275L
            )
        )
    }

    private fun bytesConhecidos(url: String, destination: File): Long {
        officialModels().firstOrNull { it.downloadUrl == url }?.bytes?.takeIf { it > 0L }?.let { return it }
        return destination.takeIf { it.isFile }?.length() ?: 0L
    }

    private fun downloadModelWithProgress(label: String, url: String, destination: File, onSuccess: () -> Unit) {
        val expectedBytes = bytesConhecidos(url, destination)
        if (DownloadFileStorage.isComplete(destination, expectedBytes)) { onSuccess(); return }
        val plano = DownloadSizeFormat.Plano(
            rotulo = "Modelo Whisper $label",
            arquivos = listOf(
                DownloadSizeFormat.Arquivo(destination.name, expectedBytes)
            ),
        )
        val progresso = DownloadPlanDialog.progresso(this, plano, titulo = "Baixando modelo $label")
        Thread {
            try {
                destination.parentFile?.mkdirs()
                val temp = File(destination.parentFile, "${destination.name}.download")
                // Declarado fora do `let` para o bloco de sucesso ter o total.
                var total = 0L
                URL(url).openConnection().apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                }.let { connection ->
                    total = connection.contentLengthLong.takeIf { it > 0L } ?: expectedBytes
                    connection.getInputStream().use { input ->
                        FileOutputStream(temp).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var copied = 0L
                            var lastUi = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                copied += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastUi > 300L) {
                                    lastUi = now
                                    val percent = if (total > 0L) (copied * 100L / total).coerceIn(0L, 100L) else -1L
                                    val downloaded = copied
                                    runOnUiThread {
                                        progresso.atualizar(downloaded, total, percent.toInt())
                                    }
                                }
                            }
                        }
                    }
                }
                DownloadFileStorage.activate(temp, destination, expectedBytes.takeIf { it > 0L } ?: total)
                runOnUiThread {
                    progresso.atualizar(
                        if (total > 0L) total else destination.length(),
                        if (total > 0L) total else destination.length(),
                        100,
                        plano.arquivos.map { it.nome }.toSet(),
                    )
                    progresso.concluirContinuando(if (total > 0L) total else destination.length())
                    status.text = "$label pronto."
                    onSuccess()
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Download failed", e)
                runOnUiThread {
                    progresso.fechar()
                    status.text = "Erro ao baixar $label: ${e.message ?: "falha inesperada"}"
                }
            }
        }.start()
    }

    private fun openOutputFile(file: File?, mimeType: String) {
        if (file == null) return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Não encontrei um app para abrir o arquivo.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showExportMenu() {
        // O1-R2 (DEF-WCPP-002/007/008) — o menu só abre para a sessão CORRENTE.
        // Sem sessão o motivo vai para a tela: nunca um botão que retorna em
        // silêncio (`lastSession ?: return` era o `EXPORT_STALE`/`EXPORT morto`).
        val decisao = saidaSessao.decidir(
            WhisperSaidaSessao.Acao.EXPORTAR,
            liveTranscriptText.text.toString(),
        )
        registrarSaidaAcao(WhisperSaidaSessao.Acao.EXPORTAR, decisao)
        if (decisao is WhisperSaidaSessao.Decisao.Recusar) {
            aplicarEstadoSaida()
            status.text = decisao.motivo
            Toast.makeText(this, decisao.motivo, Toast.LENGTH_LONG).show()
            return
        }
        val session = lastSession ?: run {
            status.text = WhisperSaidaSessao.MOTIVO_SEM_SESSAO
            Toast.makeText(this, WhisperSaidaSessao.MOTIVO_SEM_SESSAO, Toast.LENGTH_LONG).show()
            return
        }
        PopupMenu(this, buttonOutputExport).apply {
            menu.add("txt")
            menu.add("html")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "txt" -> shareFile(session.txtFile, "text/plain", "Compartilhar TXT")
                    "html" -> shareFile(session.htmlFile, "text/html", "Compartilhar HTML")
                }
                true
            }
            show()
        }
    }

    private fun shareFile(file: File, mimeType: String, title: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, title))
    }

    private fun saveTempOutputsToUri(treeUri: Uri) {
        // O1-R2 (DEF-WCPP-002/007/008) — Salvar em pasta também pertence à
        // sessão corrente: sem sessão, o motivo é explícito.
        val decisao = saidaSessao.decidir(
            WhisperSaidaSessao.Acao.SALVAR_PASTA,
            liveTranscriptText.text.toString(),
        )
        registrarSaidaAcao(WhisperSaidaSessao.Acao.SALVAR_PASTA, decisao)
        if (decisao is WhisperSaidaSessao.Decisao.Recusar) {
            aplicarEstadoSaida()
            status.text = decisao.motivo
            Toast.makeText(this, decisao.motivo, Toast.LENGTH_LONG).show()
            return
        }
        val destDir = DocumentFile.fromTreeUri(this, treeUri)
        if (destDir == null || !destDir.isDirectory) {
            status.text = "Erro: pasta de destino inválida."
            return
        }

        val sessionDir = tempSessionDir ?: return
        val sessionName = sessionDir.name

        try {
            val sessionDestDir = destDir.createDirectory(sessionName)
            if (sessionDestDir == null) {
                status.text = "Erro ao criar pasta da sessão."
                return
            }

            var savedCount = 0

            // Copy main files
            val txtFile = File(sessionDir, "transcricoes.txt")
            val htmlFile = File(sessionDir, "transcricoes.html")
            val logFile = File(sessionDir, "log.txt")
            val terminalFile = File(sessionDir, "terminal.txt")

            val destTxt = copyFileToDocument(txtFile, "text/plain", sessionDestDir, "transcricoes.txt")
            if (destTxt != null) savedCount++
            val destHtml = copyFileToDocument(htmlFile, "text/html", sessionDestDir, "transcricoes.html")
            if (destHtml != null) savedCount++
            copyFileToDocument(logFile, "text/plain", sessionDestDir, "log.txt")
            copyFileToDocument(terminalFile, "text/plain", sessionDestDir, "terminal.txt")
            // R12/A2: o payload estruturado (job/attempt/terminal/origem/WER
            // elegível) viaja com o export — o texto exportado tem identidade.
            val jobFile = File(sessionDir, "job.json")
            copyFileToDocument(jobFile, "application/json", sessionDestDir, "job.json")

            // Copy Transcricoes subfolder
            val perFileDir = File(sessionDir, "Transcricoes")
            if (perFileDir.exists() && perFileDir.isDirectory) {
                val perFileDestDir = sessionDestDir.createDirectory("Transcricoes")
                if (perFileDestDir != null) {
                    perFileDir.listFiles()?.forEach { file ->
                        if (file.isFile) {
                            copyFileToDocument(file, "text/plain", perFileDestDir, file.name)
                        }
                    }
                }
            }

            if (savedCount > 0) {
                hasSaved = true
                finalOutputDirUri = treeUri

                val folderName = destDir.name ?: "Pasta selecionada"
                status.text = "Arquivo(s) salvo(s) na pasta \"$folderName\""
                
                outputFileName.text = txtFile.name
                outputFileName.visibility = View.VISIBLE

                buttonSaveToFolder.visibility = View.GONE
                buttonOutputFolder.visibility = View.VISIBLE
                buttonOutputExport.visibility = View.VISIBLE

                whisperScroll.post { whisperScroll.smoothScrollTo(0, outputActions.bottom) }
            } else {
                status.text = "Erro ao salvar os arquivos na pasta selecionada."
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save session to SAF", e)
            status.text = "Erro ao salvar: ${e.message}"
        }
    }

    private fun copyFileToDocument(sourceFile: File, mimeType: String, destParent: DocumentFile, destName: String): DocumentFile? {
        if (!sourceFile.exists()) return null
        try {
            val document = destParent.createFile(mimeType, destName)
            if (document != null) {
                contentResolver.openOutputStream(document.uri)?.use { output ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(output)
                    }
                }
                return document
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy file ${sourceFile.name} to SAF document", e)
        }
        return null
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

    private fun clearOutput() {
        lastSession = null
        tempSessionDir = null
        hasSaved = false
        outputFileName.visibility = View.GONE
        outputActions.visibility = View.GONE
        terminalText.text = "$ whisper --aguardando arquivo"
        // R12/A2: o painel de transcrição é do JOB ATUAL. Sem esta limpeza um
        // job cancelado/errado deixava na tela o texto do job anterior, sem
        // identidade, copiável/exportável como se fosse o resultado deste job
        // (foi o que o instrumento P4 da R11 exportou).
        liveTranscriptText.setText("")
        liveTranscriptContainer.visibility = View.GONE
        liveTranscriptClipboardActions.visibility = View.GONE
        // O1-R2 (DEF-WCPP-002/007) — a limpeza REAL também invalida a sessão de
        // saída: nenhuma ação pode entregar o texto/arquivo do job anterior.
        saidaSessao = saidaSessao.limpar()
        resumoText.text = ""
        resumoText.visibility = View.GONE
    }

    // ------------------------------------------------------------------
    // O1-R2 — publicação e consulta das SAÍDAS (ver WhisperSaidaSessao)
    // ------------------------------------------------------------------

    /**
     * O1-R2 (`DEF-WCPP-009`) — publica a saída de UMA rota (arquivo, branco ou
     * vermelho) no mesmo formato: pasta de sessão com `transcricoes.txt`,
     * `transcricoes.html`, `log.txt`, `terminal.txt` e `saida.json` (identidade
     * jobId/geração/origem/SHA do texto).
     *
     * Falha de gravação vira ERRO NOMEADO no status — nunca silêncio, nunca
     * sessão sem arquivo apresentada como exportável.
     *
     * @return a sessão publicada, ou `null` quando não havia texto ou a
     * gravação falhou (nesse caso o status já explica o motivo).
     */
    private fun publicarSaidaDaRota(
        origem: WhisperSaidaSessao.Origem,
        jobId: String,
        geracao: Long,
        texto: String,
        logLinhas: List<String> = emptyList(),
        shaEntrada: String = "",
    ): WhisperSaidaSessao.Sessao? {
        val limpo = texto.trim()
        if (limpo.isEmpty()) return null
        val dir = try {
            createSessionDir()
        } catch (e: Exception) {
            status.text = "Erro ao criar a pasta da saída (${origem.rotulo}): ${e.message}"
            Log.w(TAG, "O1R2 falha ao criar pasta da saida ${origem.rotulo}", e)
            return null
        }
        val txtFile = File(dir, "transcricoes.txt")
        val htmlFile = File(dir, "transcricoes.html")
        val logFile = File(dir, "log.txt")
        try {
            txtFile.writeText(limpo, Charsets.UTF_8)
            htmlFile.writeText(
                TranscriptionReport.buildHtml(
                    listOf(TranscriptionReport.Row("${origem.rotulo}.wav", limpo))
                ),
                Charsets.UTF_8,
            )
            logFile.writeText(
                (listOf("Sessão: ${dir.name}", "Rota: ${origem.rotulo}", "jobId=$jobId geração=$geracao") +
                    logLinhas).joinToString("\n"),
                Charsets.UTF_8,
            )
            File(dir, "terminal.txt").writeText(terminalText.text.toString(), Charsets.UTF_8)
            // O1-R3/B4 — `saida.json` é identidade de bancada: a recriação
            // (`DEF-WCPP-008`) restaura pelo `Bundle` + `transcricoes.txt`, nunca
            // por ele. No build de produção, não é gravado. O `job_id` sai
            // canônico (STRING, sem o prefixo `ort-route-`) para as três rotas.
            if (WhisperSaidaSessao.gravaSaidaJson(WhisperLabSeams.isLab())) {
                File(dir, "saida.json").writeText(
                    WhisperSaidaSessao.identidadeJson(jobId, geracao, origem, limpo),
                    Charsets.UTF_8,
                )
            }
        } catch (e: Exception) {
            // DEF-WCPP-009: falha de gravação do arquivo vira erro nomeado.
            status.text = "Erro ao gravar a saída da rota ${origem.rotulo}: ${e.message}"
            Log.w(TAG, "O1R2 falha ao gravar saida ${origem.rotulo}", e)
            return null
        }
        val sessao = WhisperSaidaSessao.sessaoPara(
            origem = origem,
            jobId = jobId,
            geracao = geracao,
            texto = limpo,
            pasta = dir.absolutePath,
            temArquivos = txtFile.isFile,
            shaEntrada = shaEntrada.ifBlank { shaEntradaDoReciboOrt(limpo) },
        ) ?: return null
        saidaSessao = saidaSessao.abrir(sessao)
        lastSession = OutputSession(dir, txtFile, htmlFile, logFile)
        tempSessionDir = dir
        // O1-R2: a TELA passa a mostrar exatamente o texto da sessão publicada —
        // o widget deixa de ser a fonte da verdade das saídas.
        if (liveTranscriptText.text.toString().trim() != limpo) {
            liveTranscriptText.setText(limpo)
        }
        outputFileName.visibility = View.GONE
        outputActions.visibility = View.VISIBLE
        buttonSaveToFolder.visibility = View.VISIBLE
        buttonOutputExport.visibility = View.VISIBLE
        buttonOutputFolder.visibility = View.VISIBLE
        liveTranscriptContainer.visibility = View.VISIBLE
        liveTranscriptClipboardActions.visibility = View.VISIBLE
        Log.i(TAG, "O1R2 saida publicada ${sessao.identificador} pasta=${dir.name}")
        return sessao
    }

    /**
     * O1-R2 — SHA-256 da ENTRADA transcrita, lido do recibo terminal da rota
     * ORT (`files/ort-route/terminais.jsonl`) e casado pelo SHA do TEXTO de
     * saída. Devolve vazio quando a rota não publica recibo (CPP) — a entrada
     * nunca é inventada.
     */
    private fun shaEntradaDoReciboOrt(texto: String): String = runCatching {
        val sha = WhisperSaidaSessao.sha256(texto.trim())
        val f = File(filesDir, "ort-route/terminais.jsonl")
        if (!f.isFile) return@runCatching ""
        f.readLines(Charsets.UTF_8).lastOrNull { it.contains("\"text_sha256\":\"$sha\"") }
            ?.let { org.json.JSONObject(it).optString("input") } ?: ""
    }.getOrDefault("")

    /**
     * O1-R3/B1 (`DEF-WCPP-015`) — o job COMEÇOU.
     *
     * A sessão anterior deixa de ser a saída das ações: até este job publicar a
     * sessão dele, Copiar/Compartilhar/Exportar/Salvar recusam com
     * [WhisperSaidaSessao.MOTIVO_EM_ANDAMENTO]. Era o buraco do H7: o Copiar
     * lia a sessão de A enquanto a tela já mostrava B.
     */
    private fun iniciarJanelaDeSaida() {
        saidaSessao = saidaSessao.iniciarJob()
        aplicarEstadoSaida()
        Log.i(TAG, "O1R3 job iniciado: saida em andamento")
    }

    /**
     * O1-R3/B1 — terminal do job SEM sessão publicada (falha, cancelamento ou
     * texto vazio): as ações continuam recusando, agora com o motivo do
     * terminal. A sessão anterior NÃO volta; os arquivos dela continuam no disco.
     */
    private fun encerrarSaidaSemSessao(motivo: String, invalidaPor: String = "terminal") {
        if (saidaSessao.sessao != null) return
        val texto = motivo.trim().ifBlank { WhisperSaidaSessao.MOTIVO_SEM_SESSAO }
        saidaSessao = saidaSessao.encerrarSemSessao(texto, invalidaPor)
        aplicarEstadoSaida()
        Log.i(TAG, "O1R3 job sem sessao: motivo=$texto")
    }

    /**
     * O1-R2 — espelha o [WhisperSaidaSessao.Estado] nas views: com sessão, as
     * ações de arquivo ficam disponíveis; sem sessão, ficam escondidas e o
     * status diz o motivo (nunca botão visível que falha em silêncio).
     */
    private fun aplicarEstadoSaida() {
        val estado = saidaSessao
        if (estado.temSaidaExportavel()) {
            outputActions.visibility = View.VISIBLE
            buttonOutputExport.visibility = View.VISIBLE
            buttonSaveToFolder.visibility = View.VISIBLE
        } else {
            outputActions.visibility = View.GONE
            buttonOutputExport.visibility = View.GONE
            buttonSaveToFolder.visibility = View.GONE
        }
    }

    /**
     * O1-R2 — recibo da ação de saída (payload conferível, sem enviar nada):
     * uma linha JSONL em `saida.jsonl` na pasta da sessão corrente.
     *
     * O1-R3/B4 — este recibo é INSTRUMENTO DE BANCADA: o arquivo
     * `saida.jsonl` só é gravado no flavor de laboratório
     * ([WhisperSaidaSessao.gravaReciboJsonl]). No build de produção sobra
     * apenas o evento do lab, que lá também é no-op: nenhuma linha em disco.
     */
    private fun registrarSaidaAcao(acao: WhisperSaidaSessao.Acao, decisao: WhisperSaidaSessao.Decisao) {
        val linha = WhisperSaidaSessao.recibo(acao, decisao, System.currentTimeMillis())
        Log.i(TAG, "O1R2 acao ${acao.etiqueta} $linha")
        // O JSONL da sessão do LAB recebe o recibo sempre (memória de execução);
        // o arquivo `saida.jsonl` da pasta só existe no lab.
        WhisperLabSeams.event("saida_acao", linha)
        val pasta = saidaSessao.sessao?.pasta ?: return
        if (!WhisperSaidaSessao.gravaReciboJsonl(WhisperLabSeams.isLab())) return
        runCatching {
            File(pasta, "saida.jsonl").appendText(linha + "\n", Charsets.UTF_8)
        }
    }

    /**
     * O1-R2 (`DEF-WCPP-008`) — recriação da Activity: restaura a sessão quando
     * a pasta e o `transcricoes.txt` persistidos conferem com o texto da tela;
     * caso contrário, marca o texto como órfão e explica o motivo.
     */
    private fun restaurarSaidaDepoisDeRecriar(bundle: Bundle?) {
        if (bundle == null) return
        val texto = liveTranscriptText.text.toString()
        val dirPath = bundle.getString(EXTRA_SAIDA_DIR)
        val jobId = bundle.getString(EXTRA_SAIDA_JOB).orEmpty()
        val geracao = bundle.getLong(EXTRA_SAIDA_GEN, 0L)
        val origemNome = bundle.getString(EXTRA_SAIDA_ORIGEM)
        val persistido = bundle.getString(EXTRA_SAIDA_TEXTO).orEmpty()
        val textoReferencia = if (texto.isNotBlank()) texto.trim() else persistido.trim()
        val sessaoPersistida = runCatching {
            val origem = WhisperSaidaSessao.Origem.values().first { it.rotulo == origemNome }
            val dir = dirPath?.let { File(it) } ?: return@runCatching null
            val txt = File(dir, "transcricoes.txt")
            if (!txt.isFile) return@runCatching null
            val conteudo = txt.readText(Charsets.UTF_8)
            if (textoReferencia.isEmpty() || conteudo.trim() != textoReferencia) return@runCatching null
            WhisperSaidaSessao.sessaoPara(origem, jobId, geracao, conteudo.trim(), dir.absolutePath, true)
        }.getOrNull()

        saidaSessao = saidaSessao.recriar(sessaoPersistida, textoReferencia)
        val restaurada = saidaSessao.sessao
        if (restaurada != null) {
            val dir = File(restaurada.pasta)
            lastSession = OutputSession(
                dir,
                File(dir, "transcricoes.txt"),
                File(dir, "transcricoes.html"),
                File(dir, "log.txt"),
            )
            tempSessionDir = dir
            aplicarEstadoSaida()
            liveTranscriptText.setText(restaurada.texto)
            liveTranscriptContainer.visibility = View.VISIBLE
            liveTranscriptClipboardActions.visibility = View.VISIBLE
            status.text = "Sessão restaurada após recriar a tela (${restaurada.identificador})."
            Log.i(TAG, "O1R2 sessao restaurada ${restaurada.identificador}")
        } else {
            lastSession = null
            tempSessionDir = null
            aplicarEstadoSaida()
            val motivo = saidaSessao.motivo.orEmpty()
            if (motivo.isNotBlank()) {
                status.text = motivo
                Log.i(TAG, "O1R2 recriacao sem sessao: $motivo")
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // O1-R2 (DEF-WCPP-008): a sessão de saída viaja com o texto da tela.
        val sessao = saidaSessao.sessao
        if (sessao != null) {
            outState.putString(EXTRA_SAIDA_DIR, sessao.pasta)
            outState.putString(EXTRA_SAIDA_JOB, sessao.jobId)
            outState.putLong(EXTRA_SAIDA_GEN, sessao.geracao)
            outState.putString(EXTRA_SAIDA_ORIGEM, sessao.origem.rotulo)
            outState.putString(EXTRA_SAIDA_TEXTO, sessao.texto)
        }
    }

    /**
     * O1-R2 (`DEF-WCPP-007`) — Limpar limpa a TELA e invalida a SESSÃO de
     * saída. Antes, o botão só esvaziava a View: `lastSession`, `status`,
     * `resumo_text` e as ações de saída sobreviviam, e o Exportar entregava o
     * texto do job anterior (`EXPORT_STALE`, T03 S04 3/3).
     *
     * Fronteira: durante um job ATIVO a limpeza espera o terminal — recusa de
     * forma explícita (nunca mistura o texto do job em curso com o limpo).
     */
    private fun limparTranscricaoVisivel() {
        if (isTranscribing || liveMicActive || whiteRecordingActive) {
            val motivo = "Transcrição em andamento: aguarde terminar (ou cancele) para limpar a tela."
            status.text = motivo
            Toast.makeText(this, motivo, Toast.LENGTH_LONG).show()
            return
        }
        // R04/Frente C — limpeza em texto limpo: reseta fronteira, último
        // publicado e coalescedor (sem spans órfãos).
        liveTranscriptCoalescer?.cancelPending()
        livePreviewStabilizer?.reset()
        livePreviewText = null
        livePreviewOpenStart = -1L
        liveOrtPartialText = null
        liveLastCommittedEndOffset = 0
        liveLastPublishedText = null
        liveLastPreviewStyle = null
        liveTranscriptText.setText("")
        // A limpeza REAL: sessão invalidada, ações escondidas e resumo apagado.
        clearOutput()
        aplicarEstadoSaida()
        status.text = WhisperSaidaSessao.MOTIVO_LIMPO
        Log.i(TAG, "O1R2 limpar: sessao de saida invalidada")
    }

    private fun updateTranscribeEnabled() {
        refreshSelectors()
        updateSelectorAvailability()
        val hasMedia = selectedItems.isNotEmpty()
        buttonTranscribe.visibility = if (hasMedia) View.VISIBLE else View.GONE
        // Com ORT o motor da rota não usa GGML: exigir o modelo do CPP deixava o
        // botão desabilitado mesmo havendo pacote ORT válido e entrada escolhida.
        val temModeloCpp = selectedModel?.let { DownloadFileStorage.isComplete(modelFile(it), it.bytes) } == true
        val temMotorOrt = WhisperOrtRoute.isEnabled(this)
        val enabled = !isBusy && hasMedia && (temModeloCpp || temMotorOrt) && !whiteRecordingActive && !liveMicActive
        buttonTranscribe.alpha = if (enabled) 1f else 0.45f
        buttonTranscribe.isClickable = enabled
        buttonTranscribe.isFocusable = enabled
        // O botão ORT abre o próprio seletor, então não depende de mídia prévia:
        // aparece sempre que a rota está ligada e respeita o mesmo estado de ocupado.
    }

    private fun updateSelectorAvailability() {
        val enabled = !isBusy && !whiteRecordingActive && !whiteRecordingFinishing && !liveMicActive && jobOrtNaTela == null
        buttonEngine.isEnabled = enabled
        buttonThreads.isEnabled = enabled
        buttonVad.isEnabled = enabled
        buttonBackend.isEnabled = enabled
        buttonBackend.alpha = if (enabled) 1f else 0.45f
        setDecodingEnabled(enabled)
        if (::checkboxLivePreviewBlocks.isInitialized) {
            checkboxLivePreviewBlocks.isEnabled = enabled
            checkboxLivePreviewBlocks.alpha = if (enabled) 1f else 0.45f
            refreshPreviewBlocksSection()
        }
    }

    private fun setBusy(busy: Boolean) {
        isBusy = busy
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        buttonModel.isEnabled = !busy
        buttonModel.alpha = if (busy) 0.45f else 1f
        buttonLanguage.isEnabled = !busy
        buttonLanguage.alpha = if (busy) 0.45f else 1f
        updateSelectorAvailability()
        buttonRecordingAction.isEnabled = !busy && !liveMicActive
        buttonRecordingAction.alpha = if (busy || liveMicActive) 0.45f else 1f
        buttonLiveMicStop.isEnabled = !busy && !whiteRecordingActive
        buttonLiveMicStop.alpha = if (busy || whiteRecordingActive) 0.45f else 1f
        if (busy && isTranscribing) {
            buttonTranscribe.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
            buttonTranscribe.setBackgroundResource(R.drawable.ffmpeg_outline_red_button_bg)
            buttonTranscribe.contentDescription = "Cancelar"
            buttonTranscribe.alpha = 1f
            buttonTranscribe.isClickable = true
            buttonTranscribe.isFocusable = true
        } else if (busy) {
            buttonTranscribe.alpha = 0.45f
            buttonTranscribe.isClickable = false
            buttonTranscribe.isFocusable = false
        } else {
            buttonTranscribe.setImageResource(R.drawable.ic_whisper_transcribe)
            buttonTranscribe.setBackgroundResource(R.drawable.ffmpeg_outline_green_button_bg)
            buttonTranscribe.contentDescription = "Transcrever"
            updateTranscribeEnabled()
        }
    }

    private fun startTranscriptionTimer() {
        transcriptionStartedAt = SystemClock.elapsedRealtime()
        currentTranscriptionStatus = ""
        currentTranscriptionProgress = 0
        currentEstimatedMs = null
        currentEstimatedEfficiency = null
        currentTotalAudioSeconds = 0.0
        timerHandler.removeCallbacks(transcriptionTimer)
        timerHandler.post(transcriptionTimer)
    }

    private fun stopTranscriptionTimer() {
        timerHandler.removeCallbacks(transcriptionTimer)
        transcriptionStartedAt = 0L
        currentTranscriptionStatus = ""
        currentTranscriptionProgress = 0
        currentEstimatedMs = null
        currentEstimatedEfficiency = null
        currentTotalAudioSeconds = 0.0
    }

    private fun setTranscriptionStatus(message: String, progressPercent: Int? = null) {
        currentTranscriptionStatus = message
        // R11/D4 — o status vivo do job vira o texto da notificação do FGS
        // (dono conferido lá dentro; nenhuma notificação de sessão antiga).
        WhisperJobService.updateStatus(this, currentSessionGeneration, message)
        progressPercent?.let {
            currentTranscriptionProgress = it.coerceIn(0, 100)
            currentEstimatedMs = if (currentTranscriptionProgress > 0 && transcriptionStartedAt > 0L) {
                val elapsed = SystemClock.elapsedRealtime() - transcriptionStartedAt
                val estimatedTotal = ((elapsed / currentTranscriptionProgress.toDouble()) * 100.0).roundToLong()
                currentEstimatedEfficiency = if (elapsed > 0L && currentTotalAudioSeconds > 0.0) {
                    val processedSeconds = currentTotalAudioSeconds * currentTranscriptionProgress / 100.0
                    processedSeconds / (elapsed / 1000.0)
                } else {
                    null
                }
                (estimatedTotal - elapsed).coerceAtLeast(0L)
            } else {
                currentEstimatedEfficiency = null
                null
            }
        }
        refreshTranscriptionStatus()
    }

    private fun refreshTranscriptionStatus() {
        if (!isTranscribing || transcriptionStartedAt <= 0L) return
        val elapsed = SystemClock.elapsedRealtime() - transcriptionStartedAt
        val base = currentTranscriptionStatus.ifBlank { "Transcrevendo..." }
        val estimatedLine = currentEstimatedMs?.let {
            "\nTempo restante: +/- ${formatTimer(it)}"
        } ?: run {
            ""
        }
        val efficiencyLine = currentEstimatedEfficiency?.let {
            "\nEficiência estimada: ${String.format(Locale.US, "%.2fx", it)}"
        }.orEmpty()
        status.text = "$base\nTempo percorrido: ${formatTimer(elapsed)}$estimatedLine$efficiencyLine"
    }

    private fun formatTimer(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun cancelTranscription() {
        if (jobOrtNaTela != null) {
            if (WhisperOrtRoute.cancelar(jobOrtNaTela)) status.text = "Cancelando ORT; aguardando término…"
            return
        }
        // R13/§3 — cancelar a sessão VERMELHA, inclusive durante a carga do
        // modelo. Antes, este caminho só conhecia a transcrição de arquivo: o
        // pedido do usuário não chegava ao job live e o terminal saía como Erro
        // (falha do leitor) em vez de Cancelado.
        if (liveMicActive || liveMicStopping) {
            liveWasCancelled = true
            liveStopFoiCancelamento = true
            // ASW4B — o caminho novo cancela pelo contrato (CANCELLED, sem
            // confirmar a cauda); o antigo continua pelo LiveStopRequest.
            livePreviewBlocksSession?.markCancelled()
            liveStreamSession?.cancel()
            liveStopRequest?.request(liveMicGeneration)
            runCatching { stopLiveMicTranscription() }
                .onFailure { Log.w(TAG, "falha ao cancelar sessão live: $it") }
            return
        }
        if (!isTranscribing || cancelRequested) return
        cancelRequested = true
        setTranscriptionStatus("Cancelando transcrição...")
        // R3/B1: id CAPTURADO pelo solicitante — cancelar não lê a geração global.
        whisperSession.cancel(currentSessionGeneration)
        // R16/D2 — retrato do trabalho em voo no instante do ACEITE do cancel
        // (última submissão/nós/bytes do grafo): alimenta a cadeia
        // pedido→aceite→…→worker_end→terminal→release. Inerte em produção.
        logFaRoute("cancel_pedido")
    }

    /**
     * R16/C3 — troca a mídia selecionada no meio da sequência do lab (a mesma
     * via de `loadPickedMedia` do picker; produção nunca chama). A troca limpa
     * o modelo (comportamento do produto), então o rótulo pedido é reposto.
     */
    /**
     * R21/Q1 — SEAM DE BANCADA: seleciona um modelo por ARQUIVO, sem passar pelo
     * menu do catálogo. Necessário para o Turbo Q5, que não está em
     * `officialModels()` — o menu não tem item e a seleção caía no BASE.
     * Só existe no flavor de laboratório; `false` quando fora dele.
     */
    fun labSelectModelFile(fileName: String): Boolean {
        if (!WhisperLabSeams.isLab()) return false
        val f = File(modelsDir(), fileName)
        if (!f.isFile) return false
        selectedModel = WhisperModel(
            label = fileName,
            fileName = fileName,
            file = f,
            downloadUrl = null,
            bytes = f.length()
        )
        buttonModel.text = fileName
        selectorPrefs.edit().putString(WhisperSelectors.PREF_SELECTED_MODEL, fileName).apply()
        return true
    }

    fun labReselectFixture(fixtureName: String, modelLabel: String?) {
        if (!WhisperLabSeams.isLab()) return
        val uri = android.net.Uri.parse("content://br.gov.sp.pcsp.whisperlab.fixtures/$fixtureName")
        val data = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        loadPickedMedia(data)
        if (selectedModel == null && !modelLabel.isNullOrBlank()) {
            selectedModel = officialModels().firstOrNull { it.label == modelLabel }
                ?: officialModels().firstOrNull { it.file.exists() }
            buttonModel.text = selectedModel?.label ?: "Modelo"
            selectedModel?.label?.let {
                selectorPrefs.edit().putString(WhisperSelectors.PREF_SELECTED_MODEL, it).apply()
            }
        }
    }

    private fun cancelRunningTaskForExit() {
        cancelRequested = true
        if (whiteRecordingActive) {
            whiteRecordingActive = false
            try { whiteRecordingAudioRecord?.stop() } catch (_: Throwable) {}
        }
        if (liveMicActive) {
            liveMicActive = false
            try { liveMicAudioRecord?.stop() } catch (_: Throwable) {}
        }
        if (isTranscribing) {
            cancelTranscription()
        } else {
            FFmpegKit.cancel()
            setBusy(false)
        }
        // R3/B1: id capturado (não a geração global de outra sessão).
        whisperSession.cancel(currentSessionGeneration)
    }

    /** R11/D4 — a notificação do FGS é o canal de OBSERVAÇÃO do job: pede
     * POST_NOTIFICATIONS (API 33+) sem bloquear o job; o serviço roda mesmo sem
     * a permissão (o sistema só não mostra a notificação). */
    private fun requestJobNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_POST_NOTIFICATIONS_PERMISSION
        )
    }

    private fun checkAudioPermission(onGranted: () -> Unit) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
        } else {
            pendingAudioAction = onGranted
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO_PERMISSION
            )
        }
    }

    private fun copyTranscriptToClipboard() {
        // O1-R2 (DEF-WCPP-002) — o texto copiado é o da SESSÃO corrente, não o
        // que estiver na View (retenção de clipboard/View velha).
        val decisao = saidaSessao.decidir(
            WhisperSaidaSessao.Acao.COPIAR,
            liveTranscriptText.text.toString(),
        )
        registrarSaidaAcao(WhisperSaidaSessao.Acao.COPIAR, decisao)
        when (decisao) {
            is WhisperSaidaSessao.Decisao.Recusar -> {
                val motivo = if (decisao.motivo == WhisperSaidaSessao.MOTIVO_VAZIO) {
                    "Nenhum texto para copiar."
                } else {
                    decisao.motivo
                }
                status.text = motivo
                Toast.makeText(this, motivo, Toast.LENGTH_SHORT).show()
            }
            is WhisperSaidaSessao.Decisao.Permitir -> {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("Transcrição Whisper", decisao.texto)
                )
                Toast.makeText(this, "Transcrição copiada!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareTranscript() {
        // O1-R2 (DEF-WCPP-002) — o payload do Compartilhar é o da sessão corrente.
        // O recibo (`saida.jsonl`) registra o payload exato; nada é enviado.
        val decisao = saidaSessao.decidir(
            WhisperSaidaSessao.Acao.COMPARTILHAR,
            liveTranscriptText.text.toString(),
        )
        registrarSaidaAcao(WhisperSaidaSessao.Acao.COMPARTILHAR, decisao)
        when (decisao) {
            is WhisperSaidaSessao.Decisao.Recusar -> {
                val motivo = if (decisao.motivo == WhisperSaidaSessao.MOTIVO_VAZIO) {
                    "Nenhum texto para compartilhar."
                } else {
                    decisao.motivo
                }
                status.text = motivo
                Toast.makeText(this, motivo, Toast.LENGTH_SHORT).show()
            }
            is WhisperSaidaSessao.Decisao.Permitir -> {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, decisao.texto)
                }
                startActivity(Intent.createChooser(intent, "Compartilhar transcrição"))
            }
        }
    }

    private fun pasteTranscript() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        if (!clip.isNullOrBlank()) {
            val cur = liveTranscriptText.text.toString()
            val sep = if (cur.isEmpty() || cur.endsWith(" ") || cur.endsWith("\n")) "" else " "
            liveTranscriptText.append(sep + clip)
        }
    }

    /** R3/B2: executa [block] na UI thread SOMENTE na execução (não basta o
     * agendamento) e apenas se a sessão do JOB [sessionGeneration] ainda for a
     * atual; sessionGeneration < 0 = sem checagem (chamadas de setup). */
    private fun postIfCurrent(sessionGeneration: Long, block: () -> Unit) {
        runOnUiThread {
            if (sessionGeneration < 0L) {
                block()
            } else {
                whisperSession.runIfCurrent(sessionGeneration) { block() }
            }
        }
    }

    /** R4/C1: atualiza o terminal se a geração do job [generation] ainda for a
     * atual (post re-checado na execução). */
    private fun updateTerminalTextForGeneration(generation: Long, builder: StringBuilder) {
        postIfCurrent(generation) { updateTerminalText(builder) }
    }

    /** R7/A1: emite um evento do caminho ao vivo com a identidade CARIMBADA
     * pelo produtor (run_id/act_id/job_id/gen/seq/mono[/window_index]) e os
     * campos específicos em [fields] (JSON sem chaves externas). */
    /** R8/B: escape JSON mínimo para texto de janela/reparo no JSONL do lab. */
    private fun jsonEscape(v: String): String =
        v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    private fun liveEvent(name: String, generation: Long, windowIndex: Int = -1, fields: String = "") {
        val header = liveStamp.header(generation, windowIndex)
        // Normaliza os campos: aceita com ou sem as chaves externas; NUNCA
        // deixa o corpo sem o fechamento (payload inválido quebra o parser do
        // consumidor — defeito real detectável pelo analisador).
        val extras = fields.removePrefix("{").removeSuffix("}")
        val body = if (extras.isBlank()) "{$header}" else "{$header,$extras}"
        WhisperLabSeams.event(name, body)
    }

    /** R4/C2: acrescenta UMA linha ao terminal do job ao vivo e reflete na UI
     * somente se a geração [generation] ainda for a atual. Chamado da thread do
     * worker do pipeline — o builder é compartilhado com a UI e sincronizado. */
    private fun appendLiveTerminal(generation: Long, line: String) {
        val builder = liveTerminalLines ?: return
        synchronized(builder) { appendTerminal(builder, line) }
        updateTerminalTextForGeneration(generation, builder)
    }

    /** R8/D (integridade) — PROMOÇÃO do texto do committer ATÉ a UI: publica
     * agora (main; fence de geração/destroy; política em [LiveTextPublication]).
     * Fatia única usada pelo fim de janela (commit), pelo passe de reparo e
     * pelo terminal — sem ela, o texto resolvido/reparado/drenado ficava só nos
     * contadores e nunca no texto final visível (defeito R8-D w01/f05a/f03).
     *
     * R02/Frente C — quando há mudança efetiva, emite também `live_ui_publish`
     * (`t_mono_ms`, `source`, `text_len`, `covered_audio_ms`, `queue_size`,
     * `is_partial=false` para commit/reparo/terminal). */
    private fun publishLiveTextNow(
        gen: Long,
        source: String,
        windowIndex: Int = -1,
        terminalNormal: Boolean = false,
    ) {
        if (isDestroyed || !whisperSession.isCurrent(gen)) return
        // R04: terminal sem flag normal nunca publica (mesma guarda do
        // LiveTextPublication).
        if (source == LiveTextPublication.SOURCE_TERMINAL && !terminalNormal) return
        val committer = liveTextCommitter ?: return
        val parts = committer.displayParts()
        val next = LiveTranscriptRenderer.compose(parts.committed, parts.reviewable, null)
        // Garantia R04: terminal/cancel saem 100% sem itálico/translúcido.
        if ((source == LiveTextPublication.SOURCE_TERMINAL ||
                source == LiveTextPublication.SOURCE_CANCEL_DROP) && next.hasRevisable
        ) return
        val force = (source == LiveTextPublication.SOURCE_CANCEL_DROP)
        val coalescer = ensureLiveTranscriptCoalescer(gen)
        // Bypass definitivo: cancela transitória pendente e publica já.
        coalescer.flushNow(gen) {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@flushNow
            val ok = applyLivePatch(next, force)
            if (!ok) return@flushNow
            liveEvent(
                "clock_ui_publish",
                gen,
                windowIndex,
                fields = "\"source\":\"$source\",\"chars\":${next.fullText.length}"
            )
            emitLiveUiPublish(gen, windowIndex, source, next.fullText, isPartial = false)
        }
    }

    /** R04/Frente B — coalescedor do job (cria sob demanda na UI). */
    private fun ensureLiveTranscriptCoalescer(gen: Long): LiveTranscriptCoalescer {
        val existing = liveTranscriptCoalescer
        if (existing != null) return existing
        val created = LiveTranscriptCoalescer(
            now = { SystemClock.uptimeMillis() },
            postDelayed = { delay, action -> liveTranscriptText.postDelayed(action, delay) },
        )
        created.reset(gen)
        liveTranscriptCoalescer = created
        return created
    }

    /** R04/Frente C — auto-scroll só no rodapé e sem toque (antes da mutação). */
    private fun computeLiveShouldAutoScroll(): Boolean {
        val userTouching = liveUserTouchingTranscript
        val h = runCatching { liveTranscriptText.height }.getOrDefault(0)
        if (h <= 0) return !userTouching
        val layout = liveTranscriptText.layout
        val contentH = layout?.height
            ?: (liveTranscriptText.lineCount * liveTranscriptText.lineHeight)
        val viewH = (h - liveTranscriptText.paddingTop - liveTranscriptText.paddingBottom)
            .coerceAtLeast(0)
        if (viewH <= 0) return !userTouching
        val tolerance = (liveTranscriptText.lineHeight * 2).coerceAtLeast(0)
        return LiveTranscriptRenderer.shouldAutoScroll(
            liveTranscriptText.scrollY, viewH, contentH, tolerance, userTouching
        )
    }

    /**
     * R04/Frente C — aplica o patch incremental com spans, sem tocar
     * `[0, liveLastCommittedEndOffset)` e sem saltar scroll manual.
     * Roda na main; retorna `true` quando publicou (não-`NoOp`).
     */
    private fun applyLivePatch(
        next: LiveTranscriptRenderer.LiveRenderedTranscript,
        forceFullReplace: Boolean,
        styleOnlyChange: Boolean = false,
    ): Boolean {
        val currentText = liveTranscriptText.text?.toString().orEmpty()
        val patch = LiveTranscriptRenderer.computePatch(
            currentText, liveLastCommittedEndOffset, next, forceFullReplace
        )
        if (patch is LiveTranscriptRenderer.LiveEditPatch.NoOp) {
            if (!styleOnlyChange) return false
            // ASW7D §3 — mesma palavra, fronteira provisória diferente: a
            // mudança só de estilo conta como atualização. Reaplica os spans no
            // texto atual sem trocar o conteúdo.
            val editable = liveTranscriptText.text
            for (s in editable.getSpans(0, editable.length, ForegroundColorSpan::class.java)) {
                editable.removeSpan(s)
            }
            for (s in editable.getSpans(0, editable.length, StyleSpan::class.java)) {
                editable.removeSpan(s)
            }
            val rs = next.revisableStartOffset.coerceIn(0, editable.length)
            val re = next.revisableEndOffset.coerceIn(0, editable.length)
            if (re > rs) {
                editable.setSpan(
                    ForegroundColorSpan(0x88B8F7FF.toInt()), rs, re,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                editable.setSpan(
                    StyleSpan(Typeface.ITALIC), rs, re,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            liveLastCommittedEndOffset = next.committedEndOffset
            liveLastPublishedText = next.fullText
            return true
        }
        val autoScroll = computeLiveShouldAutoScroll()
        when (patch) {
            is LiveTranscriptRenderer.LiveEditPatch.ReplaceSuffix -> {
                val editable = liveTranscriptText.text
                val start = patch.startOffset.coerceIn(0, editable.length)
                for (s in editable.getSpans(
                    start, editable.length, ForegroundColorSpan::class.java
                )) editable.removeSpan(s)
                for (s in editable.getSpans(
                    start, editable.length, StyleSpan::class.java
                )) editable.removeSpan(s)
                val replacement = patch.replacement
                val styled = SpannableStringBuilder(replacement)
                val rs = (next.revisableStartOffset - start).coerceAtLeast(0)
                val re = (next.revisableEndOffset - start)
                    .coerceAtLeast(0).coerceAtMost(replacement.length)
                if (re > rs) {
                    styled.setSpan(
                        ForegroundColorSpan(0x88B8F7FF.toInt()), rs, re,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    styled.setSpan(
                        StyleSpan(Typeface.ITALIC), rs, re,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                editable.replace(start, editable.length, styled)
                liveLastCommittedEndOffset = next.committedEndOffset
                liveLastPublishedText = next.fullText
            }
            is LiveTranscriptRenderer.LiveEditPatch.FullReplace -> {
                val builder = SpannableStringBuilder(patch.fullText)
                if (next.hasRevisable) {
                    val rs = next.revisableStartOffset.coerceIn(0, builder.length)
                    val re = next.revisableEndOffset.coerceIn(0, builder.length)
                    if (re > rs) {
                        builder.setSpan(
                            ForegroundColorSpan(0x88B8F7FF.toInt()), rs, re,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        builder.setSpan(
                            StyleSpan(Typeface.ITALIC), rs, re,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                liveTranscriptText.setText(builder)
                liveLastCommittedEndOffset = next.committedEndOffset
                liveLastPublishedText = next.fullText
            }
            else -> return false
        }
        if (autoScroll) {
            if (!liveTranscriptText.hasSelection()) {
                liveTranscriptText.setSelection(liveTranscriptText.text.length)
            }
        }
        return true
    }

    /** R02/Frente C — evento estruturado de publicação de texto na tela. */
    private fun emitLiveUiPublish(
        gen: Long,
        windowIndex: Int,
        source: String,
        text: String,
        isPartial: Boolean,
    ) {
        val tMono = SystemClock.elapsedRealtime()
        val covered = liveCoveredAudioMs
        val queue = runCatching { liveMicPipeline?.counters()?.pendingSamples() ?: 0L }.getOrDefault(0L)
        liveEvent(
            "live_ui_publish",
            gen,
            windowIndex,
            fields = "\"t_mono_ms\":$tMono,\"source\":\"$source\"," +
                "\"text_len\":${text.length},\"covered_audio_ms\":$covered," +
                "\"queue_size\":$queue,\"is_partial\":$isPartial"
        )
    }

    /**
     * R02/Frente B + R04/Frente B+C — parcial intra-decode do ORT coalescida.
     *
     * Regra de ouro: a parcial NUNCA entra no [LiveTextCommitter] e NUNCA
     * reescreve `COMMITTED`. Passa pelo coalescedor (~180 ms, last-wins, fence
     * por geração); o bypass definitivo cancela a pendência. Publica com spans
     * (`REVIEWABLE + TRANSIENT`) e preserva scroll manual. Emite
     * `clock_ui_publish` + `live_ui_publish` (`is_partial = true`) só quando há
     * publicação efetiva.
     */
    private fun publishOrtPartialNow(gen: Long, partial: String, windowIndex: Int = -1) {
        if (isDestroyed || !whisperSession.isCurrent(gen)) return
        if (gen != liveOrtPartialGen && liveOrtPartialGen != 0L) return
        val p = partial.trim()
        if (p.isEmpty()) return
        liveOrtPartialText = p
        val coalescer = ensureLiveTranscriptCoalescer(gen)
        coalescer.requestTransient(gen) {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@requestTransient
            if (gen != liveOrtPartialGen && liveOrtPartialGen != 0L) return@requestTransient
            val committer = liveTextCommitter ?: return@requestTransient
            val latest = liveOrtPartialText?.trim().orEmpty()
            if (latest.isEmpty()) return@requestTransient
            val parts = committer.displayParts()
            val next = LiveTranscriptRenderer.compose(parts.committed, parts.reviewable, latest)
            val ok = applyLivePatch(next, false)
            if (!ok) return@requestTransient
            if (liveFirstPartialMs < 0L && next.fullText.isNotEmpty() && liveMicStartedAt > 0L) {
                liveFirstPartialMs = SystemClock.elapsedRealtime() - liveMicStartedAt
            }
            liveEvent(
                "clock_ui_publish",
                gen,
                windowIndex,
                fields = "\"source\":\"${LiveTextPublication.SOURCE_ORT_PARTIAL}\",\"chars\":${next.fullText.length}"
            )
            emitLiveUiPublish(
                gen, windowIndex, LiveTextPublication.SOURCE_ORT_PARTIAL,
                next.fullText, isPartial = true
            )
        }
    }

    // R02/Frente B — a parcial transitória é zerada com `liveOrtPartialText = null`
    // nos pontos de conclusão do chunk (deliver/terminal); o oficial é
    // republicado em seguida via [publishLiveTextNow].
    // R03/Frente C — a cauda de prévia (`livePreviewText`) usa o MESMO slot
    // transitório (mesmo `TextView`, nunca no committer, nunca reescreve
    // COMMITTED), com fence extra por `openStartSample`.

    /**
     * R03/Frente C + R04/Frente B+C — prévia especulativa coalescida.
     *
     * A cauda já vem estabilizada ([LivePreviewTextStabilizer]) contra o
     * `displayText()` corrente; aqui compõe via [LiveTranscriptRenderer] com
     * `displayParts()` (sem duplicar fronteira) e publica como transitória
     * com spans, fence por geração e coalescência (~180 ms, last-wins).
     * Prévia vigente invalida a parcial ORT (nunca duas caudas).
     */
    private fun publishLivePreviewNow(gen: Long, openStartSample: Long, previewTail: String) {
        if (isDestroyed || !whisperSession.isCurrent(gen)) return
        if (gen != livePreviewGen && livePreviewGen != 0L) return
        val p = previewTail.trim()
        if (p.isEmpty()) {
            if (livePreviewText != null) {
                livePreviewText = null
                livePreviewOpenStart = -1L
            }
            return
        }
        livePreviewText = p
        livePreviewOpenStart = openStartSample
        liveOrtPartialText = null
        val coalescer = ensureLiveTranscriptCoalescer(gen)
        coalescer.requestTransient(gen) {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@requestTransient
            if (gen != livePreviewGen && livePreviewGen != 0L) return@requestTransient
            val committer = liveTextCommitter ?: return@requestTransient
            val latest = livePreviewText?.trim().orEmpty()
            if (latest.isEmpty()) return@requestTransient
            val parts = committer.displayParts()
            val next = LiveTranscriptRenderer.compose(parts.committed, parts.reviewable, latest)
            val ok = applyLivePatch(next, false)
            if (!ok) return@requestTransient
            if (liveFirstPartialMs < 0L && next.fullText.isNotEmpty() && liveMicStartedAt > 0L) {
                liveFirstPartialMs = SystemClock.elapsedRealtime() - liveMicStartedAt
            }
            liveEvent(
                "clock_ui_publish",
                gen,
                -1,
                fields = "\"source\":\"${LiveTextPublication.SOURCE_LIVE_PREVIEW}\",\"chars\":${next.fullText.length}"
            )
            emitLiveUiPublish(
                gen, -1, LiveTextPublication.SOURCE_LIVE_PREVIEW,
                next.fullText, isPartial = true
            )
        }
    }

    /**
     * R03/Frente C — zera a cauda transitória (prévia + parcial ORT) e reseta
     * o estabilizador, atomicamente antes de publicar o texto oficial.
     * Chamar na thread do worker (antes do `post` na main).
     *
     * R04: não toca no coalescedor aqui — o `flushNow` do definitivo cancela a
     * pendência na main; a ação pendente que disparar antes do flush lê campos
     * já nulos e vira no-op (sem flicker).
     */
    private fun clearLiveTransientAndResetPreview() {
        livePreviewStabilizer?.reset()
        livePreviewText = null
        livePreviewOpenStart = -1L
        liveOrtPartialText = null
    }

    /** R5/A1: resultado da carga com diagnóstico ATRELADO À OPERAÇÃO (mesma
     * seção crítica do controller). A UI NUNCA lê lastError/lastLoadLog globais
     * depois de um load — o texto vem da MESMA carga (ou é recusa local). */
    private class EnsureLoadResult(val ok: Boolean, val failureText: String, val loadLog: String)

    private fun ensureModelLoaded(model: WhisperModel, backend: WhisperBackend, flashAttention: Boolean, sessionGeneration: Long): EnsureLoadResult {
        // R12/F1: a chave inclui SHA-256 + tamanho dos bytes validados, não só
        // tamanho/mtime. O hash é calculado uma vez na fronteira de carga/job
        // (nunca por janela live), e trocar conteúdo no mesmo caminho força miss.
        val key = "${model.file.absolutePath}|${backend.nativeKind}|$flashAttention|" +
            ModelImportSupport.cacheIdentity(model.file)
        // R3/B2: fast-path só com chave + contexto EXISTENTE + transferência
        // atômica de posse (nativo reconfere a chave real sob g_mutex, sem
        // recarga). Chave apontando para contexto destruído vira miss.
        val hit = loadedModelCache.tryReuse(
            sessionGeneration,
            key,
            { whisperSession.isCurrent(it) },
            { generation -> whisperSession.assumeContext(generation, modelFile(model).absolutePath, backend.nativeKind, flashAttention) },
        )
        if (hit) {
            // R4/C3: fast-path (cache-hit) visível no lab; produção: no-op.
            liveEvent("model_cache_hit", sessionGeneration)
            return EnsureLoadResult(ok = true, failureText = "", loadLog = "")
        }
        // R2/B2 + R5/A1: load via controller (coordenado e atrelado à sessão do
        // JOB) devolvendo o diagnóstico DA MESMA operação — nada de ler o
        // diagnóstico global do sucessor.
        val outcome = whisperSession.loadModelDetailed(
            sessionGeneration,
            modelFile(model).absolutePath,
            backend.nativeKind,
            flashAttention
        )
        if (outcome.ok) {
            loadedModelCache.record(sessionGeneration, key)
            liveEvent("model_loaded", sessionGeneration, fields = "\"key\":\"${key.replace("\"", "'")}\"")
        } else {
            loadedModelCache.clear()
            liveEvent(
                "model_load_failed",
                sessionGeneration,
                fields = "\"refusal\":\"${outcome.refusal.replace("\"", "'")}\"," +
                    "\"native_error\":\"${outcome.nativeError.replace("\"", "'")}\""
            )
        }
        currentlyLoadedModelKey = if (outcome.ok) key else null
        val failure = outcome.refusal.ifBlank {
            outcome.nativeError.ifBlank { "não consegui carregar o modelo com ${backend.reportLabel}" }
        }
        return EnsureLoadResult(outcome.ok, if (outcome.ok) "" else failure, outcome.loadLog)
    }

    private fun releaseLoadedModel() {
        // R2/B2: release assíncrono atrelado à sessão que CARREGOU o contexto
        // (token do próprio dono); o nativo reconfere sob g_mutex — um release
        // atrasado de outra sessão vira no-op e JAMAIS libera o contexto de B.
        whisperSession.releaseAsync(loadedModelCache.loadedGeneration)
        loadedModelCache.clear()
        currentlyLoadedModelKey = null
    }

    private fun writeWavFile(file: File, pcm: ByteArray, sampleRate: Int) {
        FileOutputStream(file).use { output ->
            val byteRate = sampleRate * 2
            output.write("RIFF".toByteArray(Charsets.US_ASCII))
            LittleEndianIo.writeIntLe(output, 36 + pcm.size)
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
            LittleEndianIo.writeIntLe(output, pcm.size)
            output.write(pcm)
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

    private fun microfoneCompativel(aoVivo: Boolean): Boolean {
        val motivo = when {
            aoVivo && vadSelection().mode != LocalVad.Mode.NONE ->
                "O modo ao vivo usa segmentação própria. Selecione Sem VAD para continuar sem o filtro adicional."
            else -> return true
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Configuração do microfone")
            .setMessage(motivo)
            .setPositiveButton("OK", null)
            .show()
        return false
    }

    private fun startWhiteRecording() {
        if (liveMicActive || liveMicStopping || whiteRecordingActive || whiteRecordingFinishing || isBusy || isTranscribing) return
        limparResumo()
        // R4/C3: no laboratório a fonte de gravação pode ser injetada (arquivo
        // PCM); o caminho de permissão só é pulado quando HÁ injeção — em
        // produção o seam devolve null e o AudioRecord segue obrigatório.
        val injectedRecording = WhisperLabSeams.injectedRecordingSource(this)
        // ASW7E2 §3.4 — microfone real do lab só grava com autorização de uso
        // único consumida; produção devolve true e não muda o caminho.
        if (injectedRecording == null && !WhisperLabSeams.realMicrophoneAllowed()) {
            WhisperLabSeams.onRealMicrophoneRefused("record")
            status.text = "mic_sem_autorizacao"
            return
        }
        if (injectedRecording != null) {
            beginWhiteRecording(injectedRecording)
        } else {
            checkAudioPermission { beginWhiteRecording(null) }
        }
    }

    private fun beginWhiteRecording(injectedRecording: LivePcmSource?) {
        val model = selectedModel ?: run {
            status.text = "Selecione um modelo."
            return
        }
        val ortModel = if (WhisperOrtRoute.isEnabled(this)) {
            val efetivo = WhisperOrtModelCatalog.modeloParaPedido(model.label)
            if (efetivo == null || selectedLanguage.code !in setOf("pt", "en", "es")) {
                status.text = "Selecione um modelo Onnx RT compatível e português, inglês ou espanhol."
                return
            }
            // O1-R1 B2 (DEF-ORT-001) — branco oferece ATIVAR/BAIXAR como o
            // arquivo já oferece; recusar mantém estado e mensagem.
            val pacote = WhisperOrtPackageFlow.estado(this, efetivo)
            if (pacote !is WhisperOrtPackageFlow.Estado.Pronto) {
                val instalado = runCatching { WhisperOrtPackageFlow.temVersaoInstalada(this, efetivo) }.getOrDefault(false)
                when (val decisao = WhisperOrtPackageDecision.decidir(pacote, instalado)) {
                    is WhisperOrtPackageDecision.Acao.Ativar -> {
                        oferecerAtivarMicBranco(efetivo, injectedRecording)
                        return
                    }
                    is WhisperOrtPackageDecision.Acao.Baixar -> {
                        oferecerDownloadMicBranco(efetivo, injectedRecording)
                        return
                    }
                    is WhisperOrtPackageDecision.Acao.Bloquear -> {
                        status.text = "Modelo ORT inválido ($efetivo): ${decisao.motivo}"
                        return
                    }
                    is WhisperOrtPackageDecision.Acao.Pronto -> { /* segue */ }
                }
                status.text = "Instale ou ative $efetivo no Onnx RT pelo fluxo de arquivo antes de gravar."
                return
            }
            // O1-R1 B3 — HYBRID em menor não grava em CPU sozinho.
            val salvoBranco = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null))
            when (val hybridBranco = WhisperHybridDecision.resolver(
                modeloEfetivo = efetivo,
                salvo = salvoBranco,
                admitted = admittedNpu(),
                turboVerificado = verifiedNpuVersion(),
                floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, efetivo),
            )) {
                is WhisperHybridDecision.Saida.Recusa -> {
                    oferecerEscolhaHybridBranco(efetivo, injectedRecording, hybridBranco)
                    return
                }
                is WhisperHybridDecision.Saida.Efetivo -> { /* segue */ }
            }
            efetivo
        } else {
            if (!DownloadFileStorage.isComplete(modelFile(model), model.bytes)) {
                confirmModelDownload(model)
                return
            }
            null
        }

        whiteRecordingOrtModel = ortModel
        whiteRecordingActive = true
        whiteRecordingStartedAt = SystemClock.elapsedRealtime()
        // O1-R3/B1 (DEF-WCPP-015) — o job do microfone BRANCO começou.
        iniciarJanelaDeSaida()
        buttonRecordingAction.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
        buttonRecordingAction.setBackgroundResource(R.drawable.ffmpeg_outline_red_button_bg)
        buttonRecordingAction.contentDescription = "Parar gravação"

        buttonLiveMicStop.isEnabled = false
        buttonLiveMicStop.alpha = 0.4f
        findViewById<View>(R.id.button_select_media).isEnabled = false
        buttonTranscribe.isEnabled = false
        buttonModel.isEnabled = false
        buttonLanguage.isEnabled = false
        updateSelectorAvailability()

        recordingPanel.visibility = View.VISIBLE
        recordingTimer.text = "00:00.000"
        timerHandler.post(recordingTicker)
        status.text = if (injectedRecording == null) {
            "Gravando áudio do microfone..."
        } else {
            "Gravando (fonte de laboratório injetada)..."
        }

        val stamp = System.currentTimeMillis()
        whiteRecordingPcmFile = File(cacheDir, "whisper_mic_$stamp.pcm")
        whiteRecordingWavFile = File(cacheDir, "whisper_mic_$stamp.wav")

        whiteRecordingThread = Thread {
            recordWhitePcm(injectedRecording)
        }.also { it.start() }
    }

    private fun stopWhiteRecording() {
        if (!whiteRecordingActive) return
        whiteRecordingActive = false
        timerHandler.removeCallbacks(recordingTicker)

        buttonRecordingAction.setImageResource(R.drawable.ic_mic_outline)
        buttonRecordingAction.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        buttonRecordingAction.contentDescription = "Gravar e transcrever"
        recordingPanel.visibility = View.GONE

        buttonLiveMicStop.isEnabled = true
        buttonLiveMicStop.alpha = 1.0f
        findViewById<View>(R.id.button_select_media).isEnabled = true
        buttonModel.isEnabled = true
        updateSelectorAvailability()
        updateTranscribeEnabled()

        val pcm = whiteRecordingPcmFile
        val wav = whiteRecordingWavFile
        val ortModel = whiteRecordingOrtModel
        whiteRecordingFinishing = true
        updateSelectorAvailability()
        buttonRecordingAction.isEnabled = false
        buttonLiveMicStop.isEnabled = false
        buttonModel.isEnabled = false
        buttonLanguage.isEnabled = false
        findViewById<View>(R.id.button_select_media).isEnabled = false
        buttonTranscribe.isEnabled = false

        val gravador = whiteRecordingThread
        Thread {
            val capturaEncerrada = runCatching {
                gravador?.join(3000)
                if (gravador?.isAlive == true) {
                    runCatching { whiteRecordingAudioRecord?.stop() }
                    gravador.join(2000)
                }
                gravador?.isAlive != true
            }.getOrDefault(false)
            val pronta = capturaEncerrada && pcm != null && pcm.isFile && pcm.length() > 0 && wav != null &&
                runCatching { writeWavFile(wav, pcm, 16000) }.isSuccess
            pcm?.delete()
            runOnUiThread {
                whiteRecordingThread = null
                whiteRecordingPcmFile = null
                whiteRecordingWavFile = null
                whiteRecordingOrtModel = null
                whiteRecordingFinishing = false
                if (isDestroyed || isFinishing) {
                    wav?.delete()
                    return@runOnUiThread
                }
                buttonRecordingAction.isEnabled = true
                buttonLiveMicStop.isEnabled = true
                buttonModel.isEnabled = true
                buttonLanguage.isEnabled = true
                findViewById<View>(R.id.button_select_media).isEnabled = true
                buttonTranscribe.isEnabled = true
                updateTranscribeEnabled()
                if (!pronta || wav == null) {
                    wav?.delete()
                    status.text = "Gravação vazia, cancelada ou não foi possível preparar o WAV."
                } else if (ortModel != null) {
                    despacharOrt(Uri.fromFile(wav), null, ortModel, ortModel, gravacaoTemporaria = wav)
                } else {
                    transcribeRecordedWav(wav)
                }
            }
        }.start()
    }

    /** R4/C3: laço leitura→PCM do produto alimentado pela fonte injetada do
     * laboratório (em produção o seam devolve null e este caminho não roda).
     * EOF da fonte encerra o laço; o WAV é fechado e o stop segue o fluxo
     * normal (junção → transcribeRecordedWav). Sem microfone incidental. */
    private fun recordWhitePcmFromSource(source: LivePcmSource) {
        try {
            val pcmFile = whiteRecordingPcmFile ?: return
            FileOutputStream(pcmFile).use { output ->
                val buffer = ByteArray(8192)
                try {
                    while (whiteRecordingActive) {
                        val read = source.read(buffer)
                        if (read > 0) {
                            output.write(buffer, 0, read)
                        } else if (read < 0) {
                            break
                        }
                    }
                } finally {
                    output.flush()
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Injected PCM recording failed", e)
        } finally {
            runCatching { source.close() }
        }
    }

    private fun recordWhitePcm(injectedRecording: LivePcmSource?) {
        // R4/C3: fonte injetada do laboratório — mesmo laço leitura→PCM.
        if (injectedRecording != null) {
            recordWhitePcmFromSource(injectedRecording)
            return
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread {
                whiteRecordingActive = false
                status.text = "Permissão do microfone removida."
                buttonRecordingAction.setImageResource(R.drawable.ic_mic_outline)
                buttonRecordingAction.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
            }
            return
        }
        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBuffer <= 0) {
            runOnUiThread {
                whiteRecordingActive = false
                status.text = "Microfone indisponível."
                buttonRecordingAction.setImageResource(R.drawable.ic_mic_outline)
                buttonRecordingAction.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
            }
            return
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            encoding,
            minBuffer * 2
        )
        whiteRecordingAudioRecord = recorder
        try {
            val pcmFile = whiteRecordingPcmFile ?: return
            FileOutputStream(pcmFile).use { output ->
                val buffer = ByteArray(minBuffer)
                recorder.startRecording()
                try {
                    while (whiteRecordingActive) {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read > 0) output.write(buffer, 0, read)
                    }
                } finally {
                    runCatching { recorder.stop() }
                    output.flush()
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "White microphone recording failed", e)
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            if (whiteRecordingAudioRecord == recorder) whiteRecordingAudioRecord = null
        }
    }

    private fun transcribeRecordedWav(wavFile: File) {
        val model = selectedModel ?: return
        val backend = selectedBackend
        val settings = readDecodingSettings()
        // W02: nova sessão descarta cancelamentos e callbacks da anterior.
        currentSessionGeneration = whisperSession.beginSession()
        val sessionGeneration = currentSessionGeneration
        // R11/D4 — a transcrição da gravação é um job de ARQUIVO de verdade:
        // mesmo dono de lifecycle do caminho de arquivo (FGS `dataSync`).
        // Adendo 18 §2 — RESERVA no alocador COMUM: com geração lógica pura,
        // `State.reserve` recusava a gravação como stale para sempre depois
        // de qualquer job de arquivo (`gen <= lastTerminalGen`), e um token
        // de relógio puro não é único no mesmo milissegundo.
        // R13/§2 — relógio MONOTÔNICO do job de transcrição da gravação: começa
        // depois do stop (a captura já terminou) e termina no terminal, então
        // cobre preparo+carga+compute+finalização, sem espera de download.
        val inicioWorkerGravacao = SystemClock.elapsedRealtime()
        val tokenGravacao = WorkerReservation.Tokens.alocar(inicioWorkerGravacao)
        ReservationJobIdentity.registrar(tokenGravacao, sessionGeneration)
        val admissaoGravacao = WhisperJobService.startJobOutcome(
            this, tokenGravacao, WhisperJobLifecycle.KIND_FILE, "Carregando modelo e transcrevendo…"
        )
        if (admissaoGravacao == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) {
            ReservationJobIdentity.esquecer(tokenGravacao)
            status.text = "Job recusado: outra geração é dona da reserva."
            progress.visibility = View.GONE
            return
        }
        // R56/adendo18 — IDENTIDADE DO JOB NO PRODUTOR. A gravação publicava só
        // o ACK; o texto saía pelo widget e o export virava
        // `widget_sem_identidade` (job_id=0/owner=0, terminal NONE). Aqui o job
        // admitido ganha identidade imutável e o resultado passa a ser
        // publicado no MESMO ledger da rota de arquivo.
        val jobIdGravacao = TranscriptionJobResults.ledger.beginJob(
            LiveEventIdentity.runId, activityInstanceId, sessionGeneration
        )
        liveTranscriptContainer.visibility = View.VISIBLE
        liveTranscriptClipboardActions.visibility = View.VISIBLE
        status.text = "Carregando modelo e transcrevendo..."
        progress.visibility = View.VISIBLE

        Thread {
            // R56/B03 — DESFECHO TIPADO do job de gravação. `RECORDED_TERMINAL`
            // não existe no contrato de `TerminalKind` (cai em UNKNOWN) e o dono
            // nunca recebia ACK. Vai como o desfecho real, igual às demais
            // rotas: SUCCESS/CANCELLED/ERROR.
            var desfechoGravacao = "ERROR"
            // R56/adendo19 — tentativa e finalizador criados ANTES da etapa que
            // pode falhar. Todo desfecho de job ADMITIDO converge para uma única
            // publicação; nenhum `return`/`catch` deixa o job sem resultado.
            val chaveGravacao = TranscriptionJobResults.ledger.beginAttempt(
                jobIdGravacao, sessionGeneration, wavFile.name,
                LiveEventIdentity.runId, activityInstanceId
            )
            val segmentosGravacao = StringBuilder()
            val finalizador = GravacaoResultadoFinal(
                TranscriptionJobResults.ledger, jobIdGravacao, sessionGeneration
            )
            try {
                val modelLoaded = synchronized(modelLoadLock) {
                    ensureModelLoaded(model, backend, settings.flashAttention, sessionGeneration)
                }
                if (!modelLoaded.ok) {
                    // R56/adendo19 — falha PRÉ-PARSE também publica o resultado
                    // do próprio job (antes só havia ACK ERROR, sem payload).
                    finalizador.publicar(JobTerminalState.ERROR, "model_load_failed")
                    val tempoFalhaCargaMs = SystemClock.elapsedRealtime() - inicioWorkerGravacao
                    mostrarResumo(
                        modelo = model.label,
                        backendLabel = backend.reportLabel,
                        concluidos = 0,
                        total = 1,
                        duracaoMs = null,
                        tempoMs = tempoFalhaCargaMs,
                        statusResumo = WhisperResumoStatus.ERRO,
                        geracao = sessionGeneration,
                    )
                    // R5/A1: texto IMUTÁVEL capturado no worker; o post confere o
                    // lease NA EXECUÇÃO — sessão substituída/destruída não muda a
                    // UI nem consulta diagnóstico global de outra sessão.
                    val err = modelLoaded.failureText.ifBlank { "Falha ao carregar modelo." }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        whisperSession.runIfCurrent(sessionGeneration) {
                            status.text = "Erro: $err"
                            progress.visibility = View.GONE
                        }
                    }
                    return@Thread
                }

                val cb = object : WhisperNative.Callback {
                    override fun onSegment(text: String, startMs: Long, endMs: Long) {
                        val segment = text.trim()
                        if (segment.isNotBlank()) {
                            // R56/adendo18 — o segmento entra no ledger DESTE
                            // job (por chave), independente da fila de UI.
                            synchronized(segmentosGravacao) {
                                if (segmentosGravacao.isNotEmpty()) segmentosGravacao.append('\n')
                                segmentosGravacao.append(segment)
                            }
                            chaveGravacao?.let { chave ->
                                runCatching {
                                    TranscriptionJobResults.ledger.appendSegment(
                                        chave, segment, startMs, endMs
                                    )
                                }
                            }
                            runOnUiThread {
                                // R2/B2: re-checagem na EXECUÇÃO do post.
                                whisperSession.runIfCurrent(sessionGeneration) {
                                    val cur = liveTranscriptText.text.toString()
                                    val sep = if (cur.isEmpty() || cur.endsWith("\n") || cur.endsWith(" ")) "" else " "
                                    liveTranscriptText.append(sep + segment)
                                    liveTranscriptText.setSelection(liveTranscriptText.text.length)
                                }
                            }
                        }
                    }
                    override fun onProgress(progress: Int) {
                        runOnUiThread {
                            whisperSession.runIfCurrent(sessionGeneration) {
                                status.text = "Transcrevendo gravação... $progress%"
                            }
                        }
                    }
                    override fun onNativeLog(line: String) {}
                }

                // R18/C1 — INÍCIO REAL do worker ANTES do trabalho nativo. O
                // serviço passa a saber que existe worker por esta ação, não
                // pelo primeiro status publicado.
                // Adendo 18 §2 — a marca leva o TOKEN de reserva do job.
                runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, tokenGravacao) }

                val wavParaTranscrever = filterWhisperWav(wavFile, settings.vad)
                // R2/B2: par texto+status do mesmo job, numa única chamada.
                val (returnedRaw, transcribeStatus) = synchronized(modelLoadLock) {
                    whisperSession.transcribeAndStatus(
                        sessionGeneration,
                        wavParaTranscrever.absolutePath,
                        selectedLanguage.code,
                        settings.beamSize,
                        settings.bestOf,
                        settings.wordTimestamps,
                        false,
                        "",
                        cb
                    )
                }
                val returnedText = returnedRaw.trim()

                // Adendo 16 §5 — separa compute do pós-retorno também na
                // gravação (mesma honestidade de fase do lote; só log).
                Log.i(TAG, "gravacao: compute_retornou")
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        status.text = "Processando gravação..."
                    }
                }
                val parsed = WhisperResultParser.parse(returnedText, transcribeStatus)
                // R56/B03 (checkpoint9) — DESFECHO CALCULADO UMA VEZ NO WORKER,
                // ANTES de enfileirar qualquer atualização visual. Antes, quem
                // atribuía era o Runnable da main, e o `finally` da própria
                // thread lia o valor: o ACK dependia do escalonamento da UI
                // (podia sair ERROR com a fila retida e SUCCESS depois).
                // A UI recebe só um retrato imutável para exibir.
                // R56/adendo18 — RESULTADO PUBLICADO NO PRODUTOR. O ACK sozinho
                // não é resultado: o export precisa de job/owner/input/attempt e
                // de terminal próprio. Publica ANTES de qualquer post de UI, para
                // que fila retida ou Activity destruída não suprimam o payload.
                val terminalGravacao = when (parsed) {
                    is WhisperTranscriptResult.Success -> JobTerminalState.SUCCESS
                    is WhisperTranscriptResult.NoSpeech -> JobTerminalState.NO_SPEECH
                    is WhisperTranscriptResult.Cancelled -> JobTerminalState.CANCELLED
                    else -> JobTerminalState.ERROR
                }
                // ACK e publicação saem da MESMA fonte (um só mapeamento,
                // `GravacaoResultadoFinal.terminalDeAckDe`). O `when` permanece
                // explícito para o contrato estrutural R56 (calc no worker antes
                // de qualquer post de UI) e delega o valor ao mapa único.
                desfechoGravacao = when (terminalGravacao) {
                    JobTerminalState.SUCCESS, JobTerminalState.NO_SPEECH,
                    JobTerminalState.PARTIAL, JobTerminalState.CANCELLED,
                    JobTerminalState.ERROR -> GravacaoResultadoFinal.terminalDeAckDe(terminalGravacao)
                }
                // Fallback: se o callback não entregou nenhum segmento, o texto
                // do PRÓPRIO resultado entra UMA vez. Nunca texto de widget.
                val textoDoJob = synchronized(segmentosGravacao) { segmentosGravacao.toString() }
                if (chaveGravacao != null && textoDoJob.isBlank()) {
                    val textoFinal = (parsed as? WhisperTranscriptResult.Success)?.text?.trim().orEmpty()
                    if (textoFinal.isNotEmpty()) {
                        runCatching {
                            TranscriptionJobResults.ledger.appendSegment(chaveGravacao, textoFinal)
                        }
                    }
                }
                runCatching { finalizador.publicar(terminalGravacao, transcribeStatus) }
                    .onFailure { Log.w(TAG, "falha ao publicar resultado da gravacao: $it") }
                // Congelar antes do post: o finally pode remover o WAV antes de a UI executar.
                val duracaoWavMs =
                    ((wavFile.length() - 44).coerceAtLeast(0L) / 32L).takeIf { it > 0L }
                // R13/§2 — tempo de processamento MEDIDO (monotônico), não
                // `indisponível` por falta de variável: preparo+carga+compute+fim.
                val tempoGravacaoMs = SystemClock.elapsedRealtime() - inicioWorkerGravacao
                runOnUiThread {
                    // Post visual: só exibe, nunca decide o terminal. Se a
                    // Activity morreu ou a geração mudou, o retrato é
                    // descartado — o ACK do worker segue valendo.
                    if (isDestroyed) return@runOnUiThread
                    whisperSession.runIfCurrent(sessionGeneration) {
                        progress.visibility = View.GONE
                        // R13/§3 — microfone branco: 1 fonte, duração do WAV
                        // gravado só quando concluída com fala (`Success`).
                        run {
                            val statusResumo = when (parsed) {
                                is WhisperTranscriptResult.Cancelled -> WhisperResumoStatus.CANCELADO
                                is WhisperTranscriptResult.Error -> WhisperResumoStatus.ERRO
                                is WhisperTranscriptResult.NoSpeech -> WhisperResumoStatus.PARCIAL
                                is WhisperTranscriptResult.Success -> WhisperResumoStatus.CONCLUIDO
                            }
                            val concluida = parsed is WhisperTranscriptResult.Success
                            mostrarResumo(
                                modelo = model.label,
                                backendLabel = backend.reportLabel,
                                concluidos = if (concluida) 1 else 0,
                                total = 1,
                                duracaoMs = duracaoWavMs.takeIf { concluida },
                                tempoMs = tempoGravacaoMs,
                                statusResumo = statusResumo,
                                geracao = sessionGeneration,
                            )
                        }
                        when (parsed) {
                            is WhisperTranscriptResult.Cancelled ->
                                status.text = "Transcrição cancelada."
                            is WhisperTranscriptResult.Error ->
                                status.text = "Erro: ${parsed.message}"
                            is WhisperTranscriptResult.NoSpeech ->
                                status.text = "Sem fala detectada."
                            is WhisperTranscriptResult.Success -> {
                                status.text = "Transcrição concluída com sucesso!"
                                if (liveTranscriptText.text.isEmpty() && parsed.text.isNotBlank()) {
                                    liveTranscriptText.setText(parsed.text)
                                }
                                // O1-R2 (DEF-WCPP-009) — o microfone branco publica
                                // a MESMA sessão de saída da rota de arquivo:
                                // transcricoes.txt/html + log + terminal + saida.json.
                                publicarSaidaDaRota(
                                    origem = WhisperSaidaSessao.Origem.BRANCO,
                                    jobId = jobIdGravacao.toString(),
                                    geracao = sessionGeneration,
                                    texto = liveTranscriptText.text.toString(),
                                    logLinhas = listOf(
                                        "modelo=${model.label}",
                                        "backend=${backend.reportLabel}",
                                        "duracao_ms=${duracaoWavMs ?: 0L}",
                                    ),
                                )
                            }
                        }
                        // O1-R3/B1 (DEF-WCPP-015) — terminal SEM sessão publicada
                        // (cancelled/erro/sem fala): as ações continuam recusando
                        // com o motivo do terminal.
                        encerrarSaidaSemSessao(status.text.toString())
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error transcribing recorded wav", e)
                // R56/adendo19 — exceção no worker TAMBÉM publica o resultado do
                // próprio job; sem isto o job admitido ficava só com ACK.
                runCatching {
                    finalizador.publicar(JobTerminalState.ERROR, e.message ?: "exception")
                }.onFailure { Log.w(TAG, "falha ao publicar erro da gravacao: $it") }
                val tempoErroGravacaoMs = SystemClock.elapsedRealtime() - inicioWorkerGravacao
                mostrarResumo(
                    modelo = model.label,
                    backendLabel = backend.reportLabel,
                    concluidos = 0,
                    total = 1,
                    duracaoMs = null,
                    tempoMs = tempoErroGravacaoMs,
                    statusResumo = WhisperResumoStatus.ERRO,
                    geracao = sessionGeneration,
                )
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    whisperSession.runIfCurrent(sessionGeneration) {
                        progress.visibility = View.GONE
                        status.text = "Erro: ${e.message}"
                    }
                }
            } finally {
                // R56/adendo19 — CONVERGÊNCIA: se nenhum caminho publicou (ex.:
                // retorno antecipado novo, erro fora do try), o resultado sai
                // aqui UMA vez. O ACK é derivado do que foi realmente aceito.
                if (finalizador.publicado == null) {
                    runCatching {
                        finalizador.publicar(JobTerminalState.ERROR, "sem_desfecho")
                    }.onFailure { Log.w(TAG, "falha ao publicar desfecho final: $it") }
                }
                desfechoGravacao = finalizador.terminalDeAck()
                // R56/B03 — cleanup NÃO pode pular o sink terminal: se
                // `delete()` falhar, o ACK do worker ainda tem de sair.
                runCatching { wavFile.delete() }
                    .onFailure { Log.w(TAG, "falha ao apagar wav temporário: $it") }
                runCatching { File(wavFile.parentFile, "${wavFile.nameWithoutExtension}_vad.wav").delete() }
                // R11/D4 — TERMINAL do job de transcrição da gravação.
                // R56/B03 — desfecho TIPADO (o literal antigo caía em UNKNOWN e
                // o dono ficava sem ACK).
                // Adendo 18 §2 — terminal no TOKEN de reserva do job.
                ReservationJobIdentity.esquecer(tokenGravacao)
                WhisperJobService.finishJob(tokenGravacao, desfechoGravacao)
            }
        }.start()
    }

    private fun startLiveMicTranscription() = startLiveMicTranscription(null)

    private fun startLiveMicTranscription(injectedForTest: LivePcmSource?) {
        if (whiteRecordingActive || whiteRecordingFinishing || liveMicActive || liveMicStopping || isBusy || isTranscribing || !microfoneCompativel(aoVivo = true)) return
        // ASW7A — o modo é por job; nada do job anterior atravessa a preparação.
        livePreviewBlocksMode = false
        streamingEmuladoPedido = false
        streamingEmuladoLiberado = false
        streamingEmuladoBloqueadoPelaRota = false
        streamingEmuladoMotivo = ""
        livePreviewBlocksSession = null
        livePreviewBlocksStopEndSample = -1L
        livePreviewBlocksStopRemainingMs = 0.0
        livePreviewBlocksInFlightStartedAtMs = 0L
        livePreviewBlocksInFlightEstimateMs = 0.0
        livePreviewBlocksStopClickAtMs = -1L
        livePreviewBlocksUserEdited = false
        limparResumo()
        liveResumoPublicado = false
        val start: () -> Unit = checkAudioPermission@{
            val model = selectedModel ?: run {
                status.text = "Selecione um modelo."
                return@checkAudioPermission
            }
            val ort = if (WhisperOrtRoute.isEnabled(this)) {
                val id = WhisperOrtModelCatalog.modeloParaPedido(model.label) ?: run {
                    status.text = "Modelo sem suporte Onnx RT ao vivo."
                    return@checkAudioPermission
                }
                // O1-R1 B2 (DEF-ORT-001) — vermelho pré-checa o pacote como o
                // arquivo: instalado-inativo oferece ATIVAR, ausente oferece
                // BAIXAR, inválido mostra o motivo. Sem automática.
                val pacoteVermelho = WhisperOrtPackageFlow.estado(this, id)
                if (pacoteVermelho !is WhisperOrtPackageFlow.Estado.Pronto) {
                    val instaladoVermelho = runCatching { WhisperOrtPackageFlow.temVersaoInstalada(this, id) }.getOrDefault(false)
                    when (val decisaoVermelha = WhisperOrtPackageDecision.decidir(pacoteVermelho, instaladoVermelho)) {
                        is WhisperOrtPackageDecision.Acao.Ativar -> {
                            oferecerAtivarMicVermelho(id)
                            return@checkAudioPermission
                        }
                        is WhisperOrtPackageDecision.Acao.Baixar -> {
                            oferecerDownloadMicVermelho(id)
                            return@checkAudioPermission
                        }
                        is WhisperOrtPackageDecision.Acao.Bloquear -> {
                            status.text = "Modelo ORT inválido ($id): ${decisaoVermelha.motivo}"
                            return@checkAudioPermission
                        }
                        is WhisperOrtPackageDecision.Acao.Pronto -> { /* segue */ }
                    }
                }
                // O1-R1 B3 — HYBRID em menor não inicia o ao vivo em CPU sozinho.
                val salvoVermelho = WhisperSelectors.Hardware.fromPreference(selectorPrefs.getString("ort_hardware", null))
                val hybridVermelho = WhisperHybridDecision.resolver(
                    modeloEfetivo = id,
                    salvo = salvoVermelho,
                    admitted = admittedNpu(),
                    turboVerificado = verifiedNpuVersion(),
                    floatPronto = WhisperNpuFloatPacotes.prontoRapido(this, id),
                )
                if (hybridVermelho is WhisperHybridDecision.Saida.Recusa) {
                    oferecerEscolhaHybridVermelho(id, injectedForTest, hybridVermelho)
                    return@checkAudioPermission
                }
                val hardware = (hybridVermelho as WhisperHybridDecision.Saida.Efetivo).hardware
                WhisperOrtRoute.LiveSelection(id, selectedLanguage.code, hardware, WhisperOrtRoute.threadsEfetivos(this))
            } else null
            if (ort == null && !DownloadFileStorage.isComplete(modelFile(model), model.bytes)) {
                confirmModelDownload(model)
                return@checkAudioPermission
            }
            val settings = readDecodingSettings()
            // R56/B02 — a admissão é feita depois da preparação e, em caso de
            // recusa, a preparação é DESFEITA localmente (idempotente, sem
            // tocar no dono antigo).
            liveMicActive = true
            // O1-R3/B1 (DEF-WCPP-015) — o job do microfone VERMELHO começou: a
            // sessão anterior (A) deixa de ser a saída até B publicar a dele.
            iniciarJanelaDeSaida()
            buttonLiveMicStop.setImageResource(R.drawable.ic_ffmpeg_cancel_red)
            buttonLiveMicStop.setBackgroundResource(R.drawable.ffmpeg_outline_red_button_bg)
            buttonLiveMicStop.contentDescription = "Parar transcrição ao vivo"

            buttonRecordingAction.isEnabled = false
            buttonRecordingAction.alpha = 0.4f
            findViewById<View>(R.id.button_select_media).isEnabled = false
            buttonTranscribe.isEnabled = false
            buttonModel.isEnabled = false
            buttonLanguage.isEnabled = false
            updateSelectorAvailability()

            recordingPanel.visibility = View.VISIBLE
            recordingTimer.text = "00:00.000"
            liveTranscriptContainer.visibility = View.VISIBLE
            liveTranscriptClipboardActions.visibility = View.VISIBLE
            // R04/Frente C — novo job começa com tela limpa (texto puro, sem
            // spans) e fronteira zerada; pendência transitória antiga descartada.
            liveTranscriptText.setText("")
            liveLastCommittedEndOffset = 0
            liveLastPublishedText = null
            liveUserTouchingTranscript = false
            liveTranscriptCoalescer?.cancelPending()

            val backend = selectedBackend
            // R4/C1: SNAPSHOT dos settings/idioma/modelo/backend no INÍCIO do job;
            // este retrato (e nada além dele) alimenta o caminho live.
            val liveSettings = LiveJobSettings(
                language = selectedLanguage.code,
                modelLabel = model.label,
                backendLabel = ort?.let { "Onnx RT / ${it.hardware.label} (pedido)" } ?: backend.reportLabel,
                beamSize = settings.beamSize,
                bestOf = settings.bestOf,
                wordTimestamps = settings.wordTimestamps,
                vadFilter = false,
                vadModelPath = "",
            )
            liveMicSettings = liveSettings
            liveChunkTally = LiveChunkTally()
            liveTerminalSnapshot = null
            liveRecusaTextoFinal = null
            // O1-R4/B3 — job novo começa com o acumulador de rotas zerado.
            liveRotasEfetivas.limpar()
            liveModeloOrtId = ort?.model
            liveReaderReason = ""
            liveWasCancelled = false
            liveStopFoiCancelamento = false
            liveStopDoUsuario = false
            val terminalLines = StringBuilder()
            liveTerminalLines = terminalLines
            appendTerminal(terminalLines, "$ whisper-live --model ${ort?.model ?: model.fileName} --language ${liveSettings.language}")
            appendTerminal(terminalLines, "backend: ${liveSettings.backendLabel}")
            appendTerminal(terminalLines, "parametros efetivos (live): ${liveSettings.describe()}")
            status.text = "Carregando modelo para tempo real... (${liveSettings.describe()})"
            // W02: nova sessão descarta cancelamentos e callbacks da anterior.
            currentSessionGeneration = whisperSession.beginSession()
            val liveGeneration = currentSessionGeneration
            // R04/Frente B+C — fence por geração: coalescedor novo (180 ms,
            // last-wins, bypass definitivo) + fronteiras do job.
            val freshCoalescer = LiveTranscriptCoalescer(
                now = { SystemClock.uptimeMillis() },
                postDelayed = { delay, action -> liveTranscriptText.postDelayed(action, delay) },
            )
            liveTranscriptCoalescer = freshCoalescer
            freshCoalescer.reset(liveGeneration)
            liveOrtPartialGen = liveGeneration
            livePreviewGen = liveGeneration
            livePreviewOpenStart = -1L
            livePreviewText = null
            liveOrtPartialText = null
            livePreviewRunning = false
            liveLastCommittedEndOffset = 0
            liveLastPublishedText = null
            updateTerminalTextForGeneration(liveGeneration, terminalLines)
            // R11/D4 — execução iniciada pelo usuário e observável: FGS tipo
            // `microphone` (RECORD_AUDIO já autorizado por checkAudioPermission),
            // com wake lock e notificação de status/cancelar.
            // Adendo 18 §2 — RESERVA no alocador COMUM: a geração lógica pura
            // era recusada como stale depois de qualquer job de arquivo.
            val tokenLive = WorkerReservation.Tokens.alocar(SystemClock.elapsedRealtime())
            ReservationJobIdentity.registrar(tokenLive, liveGeneration)
            val admissaoLive = WhisperJobService.startJobOutcome(
                this, tokenLive, WhisperJobLifecycle.KIND_LIVE, "Preparando transcrição ao vivo…"
            )
            if (admissaoLive == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) {
                // Tentativa NAO admitida: desfaz a preparação local e nao abre
                // áudio nem worker. Nada do dono antigo é cancelado aqui.
                ReservationJobIdentity.esquecer(tokenLive)
                desfazPreparacaoLive()
                status.text = "Job recusado: outra geração é dona da reserva."
            } else {
                // R56/B01-B07 — sink com a identidade IMUTÁVEL deste job, criado
                // antes de qualquer trabalho que possa terminar cedo. A
                // INSTÂNCIA viaja com o job (nota11 §2): nenhuma saída de A
                // pode encontrar o sink de C por lookup em campo mutável.
                // Adendo 18 §2 — a identidade do sink é o TOKEN de reserva
                // (mesma do dono do serviço); a sessão lógica continua na
                // geração do controller.
                liveReservaToken = tokenLive
                val sinkDoJob = WhisperJobTerminalSink(tokenLive) { g, d ->
                    runCatching {
                        ReservationJobIdentity.esquecer(g)
                        WhisperJobService.finishJob(g, d)
                        true
                    }.getOrDefault(false)
                }
                terminalSinkAtual = sinkDoJob
                val preferenciaGravada = if (selectorPrefs.contains(WhisperPreviewModeSettings.KEY)) {
                    selectorPrefs.getBoolean(WhisperPreviewModeSettings.KEY, WhisperPreviewModeSettings.DEFAULT)
                } else null
                // Modo desmarcado não chama `filterVad` nem na sonda de admissão.
                val admissaoPrevia = previewBlocksAdmission(
                    model.label, probeFilterVad = preferenciaGravada != false,
                )
                val decisaoStreaming = StreamingEmuladoDecision.decidir(
                    preferenciaGravada, model.label, admissaoPrevia,
                )
                val previewBlocksMode = decisaoStreaming.liberado
                streamingEmuladoPedido = decisaoStreaming.pedido
                streamingEmuladoLiberado = decisaoStreaming.liberado
                streamingEmuladoBloqueadoPelaRota = decisaoStreaming.bloqueadoPelaRota
                streamingEmuladoMotivo = decisaoStreaming.motivo
                if (decisaoStreaming.bloqueadoPelaRota) {
                    Log.i(
                        TAG,
                        "ASW7D: Streaming emulado pedido e bloqueado pela admissão por rota: " +
                            decisaoStreaming.motivo,
                    )
                }
                livePreviewBlocksMode = previewBlocksMode
                liveMicThread = Thread {
                    runLiveMicLoop(
                        model, backend, settings, liveSettings, liveGeneration, tokenLive, sinkDoJob, ort, injectedForTest,
                        previewBlocksMode,
                    )
                }.also { it.start() }
            }
        }
        checkAudioPermission(start)
    }

    /**
     * R56/B02 — desfaz a PREPARAÇÃO local de uma tentativa live **não admitida**.
     *
     * Idempotente e estritamente local: não chama stop/cancel do job, não toca
     * reserva nem dono de outra geração — só devolve a tela ao repouso para que
     * o usuário possa tentar de novo. Ordem importa: `liveMicActive=false`
     * ANTES de `setBusy(false)`, porque `setBusy` deriva o estado dos botões de
     * `!busy && !liveMicActive`.
     */
    private fun desfazPreparacaoLive() {
        liveMicActive = false
        liveMicStartedAt = 0L
        timerHandler.removeCallbacks(recordingTicker)
        recordingTimer.text = "00:00.000"
        recordingPanel.visibility = View.GONE
        liveTranscriptContainer.visibility = View.GONE
        liveTranscriptClipboardActions.visibility = View.GONE
        buttonLiveMicStop.setImageResource(R.drawable.ic_mic_outline_red)
        buttonLiveMicStop.contentDescription = "Transcrição ao vivo"
        setBusy(false)
        buttonRecordingAction.isEnabled = true
        buttonRecordingAction.alpha = 1f
        buttonTranscribe.isEnabled = true
        findViewById<View>(R.id.button_select_media).isEnabled = true
    }

    private fun stopLiveMicTranscription() {
        if (!liveMicActive) return
        liveMicActive = false
        // R14/§1.3 — parada NORMAL: para o cartão não é cancelamento.
        liveStopDoUsuario = true
        timerHandler.removeCallbacks(recordingTicker)

        // R01/Frente C — parada NORMAL (botão vermelho) DRENA a cauda, não
        // cancela: o leitor para de capturar (liveMicActive=false), o
        // LiveVadSegmenter.flush() emite a cauda (kind="tail") e o worker
        // drena o(s) último(s) chunk(s) + reparo deferido + finalize().
        // Cancelamento explícito continua em cancelTranscription(), via
        // LiveStopRequest (pipeline.cancel + committer.cancel + SOURCE_CANCEL_DROP).
        // O teto de segurança (LIVE_MIC_STOP_TIMEOUT_MS) e o estado honesto
        // de espera seguem em evaluateLiveMicStop(), sem nunca anunciar
        // "finalizada" enquanto o worker estiver vivo.
        liveMicPipeline?.requestStop()
        // ASW4B — com a chave ligada, o Parar é da sessão nova: trava o
        // `finalAudioEndSample` e decide a passada em voo (250 ms). A rota
        // whisper.cpp recebe a preempção cooperativa depois do prazo (a ORT a
        // recebe pela lambda de cancelamento do próprio decode).
        if (liveStreamLabEnabled || livePreviewBlocksMode) {
            val sessao = liveStreamSession
            if (sessao != null) {
                val agora = SystemClock.elapsedRealtime()
                val stopRes = sessao.requestStop(agora)
                if (livePreviewBlocksMode) {
                    livePreviewBlocksStopClickAtMs = agora
                    livePreviewBlocksStopEndSample = stopRes.finalAudioEndSample
                    val emVoo = livePreviewBlocksInFlightStartedAtMs > 0L
                    livePreviewBlocksStopRemainingMs = if (emVoo) {
                        (livePreviewBlocksInFlightEstimateMs -
                            (agora - livePreviewBlocksInFlightStartedAtMs)).coerceAtLeast(0.0)
                    } else 0.0
                    if (liveModeloOrtId == null && !emVoo) {
                        timerHandler.postDelayed({
                            val s = liveStreamSession
                            if (s != null && s.shouldPreempt(SystemClock.elapsedRealtime()) && !s.isFinalApplied() &&
                                !(livePreviewBlocksMode && livePreviewBlocksInFlightStartedAtMs > 0L)
                            ) {
                                runCatching { whisperSession.cancel(liveMicGeneration) }
                            }
                        }, 260L)
                    }
                } else if (liveModeloOrtId == null) {
                    timerHandler.postDelayed({
                        val s = liveStreamSession
                        if (s != null && s.shouldPreempt(SystemClock.elapsedRealtime()) && !s.isFinalApplied() &&
                            !(livePreviewBlocksMode && livePreviewBlocksInFlightStartedAtMs > 0L)
                        ) {
                            runCatching { whisperSession.cancel(liveMicGeneration) }
                        }
                    }, 260L)
                }
            }
        }

        val thread = liveMicThread
        if (thread == null || !thread.isAlive) {
            completeLiveMicStop()
            return
        }
        if (liveMicStopping) return
        liveMicStopping = true
        liveMicStopStartedAt = SystemClock.elapsedRealtime()
        status.text = LIVE_MIC_STOPPING_LABEL

        // W03: o join acontece em thread própria, nunca na UI thread. A UI só é
        // reabilitada quando a thread de live morrer (ou após o teto de 30s).
        Thread {
            try {
                thread.join(3000)
            } catch (_: Throwable) {}
            timerHandler.post { evaluateLiveMicStop() }
        }.start()
    }

    private fun evaluateLiveMicStop() {
        if (isDestroyed) {
            liveMicStopping = false
            return
        }
        val thread = liveMicThread
        // R3/C1: observar o coordenador INTEIRO — a thread do leitor pode morrer
        // antes do worker; "finalizada" (e liberar controles) SÓ com o worker
        // terminal, nunca só porque a thread acabou.
        val pipeline = liveMicPipeline
        val workerBusy = pipeline != null && !pipeline.isFinished()
        val threadAlive = thread != null && thread.isAlive
        if (!threadAlive && !workerBusy) {
            completeLiveMicStop()
            return
        }
        val elapsedMs = SystemClock.elapsedRealtime() - liveMicStopStartedAt
        if (elapsedMs >= LIVE_MIC_STOP_TIMEOUT_MS || workerBusy) {
            // R2/B2: com worker vivo NÃO se anuncia "finalizada" nem se libera a
            // UI — mantém a referência ao worker, troca a mensagem e continua
            // re-checando até ele morrer (só então completeLiveMicStop roda).
            Log.w(TAG, "Thread/worker da transcrição ao vivo ainda vivos após ${elapsedMs}ms; aguardando o worker terminar.")
            status.text = LIVE_MIC_STOPPING_WORKER_LABEL
            timerHandler.postDelayed({ evaluateLiveMicStop() }, LIVE_MIC_STOP_POLL_MS)
            return
        }
        status.text = LIVE_MIC_STOPPING_LABEL
        timerHandler.postDelayed({ evaluateLiveMicStop() }, LIVE_MIC_STOP_POLL_MS)
    }

    /**
     * R56/B01-B07 (adendo8 §1-2) — SINK TERMINAL do job ao vivo, independente da
     * Activity viva.
     *
     * O caminho antigo só chamava `finishJob(...)` dentro de
     * `completeLiveMicStop()`, alcançado por `runOnUiThread`: com a Activity
     * destruída o post é descartado e o dono fica sem ACK
     * (`job_owner_gone_sem_ack` → `job_stuck`). Este sink é chamado pelo próprio
     * worker, DEPOIS do término real, e é idempotente por geração — repetição
     * não libera nem reescreve geração alheia, e pedido de cancelamento não
     * serve como prova de fim.
     */
    private fun ackTerminalLive(geracao: Long, desfecho: String) {
        if (geracao <= 0L) return
        // Caminho preferencial: o sink do JOB (idempotente por identidade).
        val sink = terminalSinkAtual
        if (sink != null && sink.geracao == geracao) {
            sink.concluir(desfecho)
            return
        }
        // Fallback (gravação/rotas sem sink): dedupe pela última geração.
        synchronized(this) {
            if (liveAckGenEmitido == geracao) return
            liveAckGenEmitido = geracao
        }
        WhisperJobService.finishJob(geracao, desfecho)
    }

    private fun completeLiveMicStop() {
        // R13/§3 — cancelamento/erro durante a CARGA: o laço nunca rodou, então
        // nenhum resumo foi publicado. Publica o terminal correto aqui (0 fonte
        // concluída, sem duração inventada) em vez de deixar a tela sem cartão.
        val settingsDesteStop = liveMicSettings
        val genDesteStopResumo = liveMicGeneration.takeIf { it > 0L }
        if (!liveResumoPublicado) {
            val statusCarga = if (liveWasCancelled) {
                WhisperResumoStatus.CANCELADO
            } else {
                WhisperResumoStatus.ERRO
            }
            mostrarResumo(
                modelo = settingsDesteStop?.modelLabel,
                // O1-R1 B4 — cartão com o EFETIVO; sem recibo/chunks = indisponível genuíno.
                backendLabel = settingsDesteStop?.backendLabel,
                hardwareEfetivo = hardwareEfetivoLiveParaCartao(settingsDesteStop?.backendLabel, "completeLiveMicStop"),
                concluidos = 0,
                total = 1,
                duracaoMs = null,
                tempoMs = liveDecodeWallMsTotal.takeIf { it > 0L },
                statusResumo = statusCarga,
                streaming = true,
                geracao = genDesteStopResumo,
            )
            liveResumoPublicado = true
            Log.i(TAG, "resumo live na carga: status=$statusCarga cancelado=$liveWasCancelled")
        }
        liveMicStopping = false
        liveMicThread = null
        // R13/F2-fix: o pedido é do job que terminou — o próximo job cria o seu.
        liveStopRequest = null
        // R55/B01 — o terminal pertence à geração DESTE laço, capturada ANTES
        // de zerar o campo. Antes daqui o código zerava `liveMicGeneration` e
        // chamava `finishJob(currentSessionGeneration, ...)`: se um job novo
        // tinha começado na janela, o terminal ao vivo caía na geração do
        // SUCESSOR (terminal de outra identidade).
        // Adendo 18 §2 — o dono do serviço é o TOKEN do alocador comum; o
        // ACK sai por ele (a identidade do sink também é o token), com
        // fallback na geração lógica para rotas sem PAR registrado.
        val tokenDesteStop = liveReservaToken
        liveReservaToken = 0L
        val genDesteStop = liveMicGeneration
        liveMicGeneration = 0L
        // R11/D4 — TERMINAL do job ao vivo (stop do usuário, cancel pela
        // notificação ou erro do worker): libera lock/notificação.
        ReservationJobIdentity.esquecer(tokenDesteStop)
        if (tokenDesteStop > 0L) {
            ackTerminalLive(tokenDesteStop, "LIVE_TERMINAL")
        } else if (genDesteStop > 0L) {
            ackTerminalLive(genDesteStop, "LIVE_TERMINAL")
        }
        buttonLiveMicStop.setImageResource(R.drawable.ic_mic_outline_red)
        buttonLiveMicStop.setBackgroundResource(R.drawable.ffmpeg_outline_button_bg)
        buttonLiveMicStop.contentDescription = "Transcrição ao vivo"
        recordingPanel.visibility = View.GONE

        buttonRecordingAction.isEnabled = true
        buttonRecordingAction.alpha = 1.0f
        findViewById<View>(R.id.button_select_media).isEnabled = true
        buttonModel.isEnabled = true
        updateSelectorAvailability()
        updateTranscribeEnabled()

        // R4/C2: NUNCA sobrescrever erro/parcial/cancelado com "finalizada"
        // genérica — o retrato terminal (preservado ANTES do pipeline sumir)
        // manda na UI: veredito + duração + amostras falhas/perdidas/canceladas
        // + motivo + parâmetros efetivos.
        // R02/Frente C — registra `stop_finalize_ms` (tempo entre o pedido de
        // stop e o terminal na UI). `liveMicStopStartedAt <= 0` = sem pedido
        // (término por EOF/erro): 0 e evento omitido.
        val stopFinalizeMs = if (liveMicStopStartedAt > 0L) {
            SystemClock.elapsedRealtime() - liveMicStopStartedAt
        } else 0L
        if (stopFinalizeMs > 0L) {
            liveEvent(
                "live_stop_finalize",
                liveStamp.currentJobGeneration(),
                fields = "\"stop_finalize_ms\":$stopFinalizeMs"
            )
        }
        liveMicStopStartedAt = 0L
        val snapshot = liveTerminalSnapshot
        if (snapshot != null) {
            status.text = snapshot.statusLine()
            liveTerminalLines?.let { builder ->
                appendTerminal(builder, snapshot.statusLine())
                updateTerminalText(builder)
            }
            liveEvent("live_stop_ui", liveStamp.currentJobGeneration(), fields = "\"status\":\"${snapshot.statusLine().replace("\"", "'")}\"")
        } else {
            // O1-R1 B1 (DEF-ORT-008) — recusa de carga preserva o motivo via
            // seam puro; nunca "finalizada" para sessão sem `model_ready`.
            // Término normal sem snapshot mantém o texto de sucesso atual.
            val recusa = liveRecusaTextoFinal
            status.text = recusa ?: WhisperLiveRecusaPolicy.FINALIZADA
        }

        // O1-R2 (DEF-WCPP-009) — o microfone VERMELHO publica a MESMA sessão de
        // saída da rota de arquivo (texto final + transcricoes.txt/html + log +
        // terminal + saida.json). Sem isso o Exportar após o ao vivo morria em
        // silêncio (sem sessão) ou entregava o arquivo de outro job.
        // O1-R2 (DEF-WCPP-002/015) — a saída do ao vivo é o texto COMMITADO do
        // job (`LiveTextCommitter.displayText`: committed + reviewable), nunca a
        // cauda de PRÉVIA que ainda está no widget. A prévia é transitória: se
        // ela virasse resultado, a tela (que volta ao commitado no próximo
        // render) passaria a divergir do arquivo.
        val textoCommitado = runCatching {
            // ASW4B — com a chave ligada, o texto final é o do CONTRATO
            // (COMMITTED + forçados); a cauda provisória não sobrevive ao
            // finalize. Com a chave desligada, segue o caminho antigo.
            liveStreamFinalText ?: liveTextCommitter?.displayText()?.trim().orEmpty()
        }.getOrDefault("")
        liveStreamFinalText = null
        liveStreamSession = null
        val textoDaSaida = textoCommitado.ifBlank { liveTranscriptText.text.toString() }
        publicarSaidaDaRota(
            origem = WhisperSaidaSessao.Origem.VERMELHO,
            jobId = liveStamp.currentJobId().toString(),
            geracao = if (genDesteStop > 0L) genDesteStop else currentSessionGeneration,
            texto = textoDaSaida,
            logLinhas = listOf(
                "modelo=${settingsDesteStop?.modelLabel ?: "?"}",
                "backend=${settingsDesteStop?.backendLabel ?: "?"}",
                "stop_finalize_ms=$stopFinalizeMs",
            ),
        )
        // O1-R3/B1 (DEF-WCPP-015) — terminal SEM sessão publicada (sem texto,
        // recusa na carga, cancelamento): as ações continuam recusando com o
        // motivo do terminal; a sessão anterior não volta.
        encerrarSaidaSemSessao(status.text.toString())
    }

    /**
     * R56/B01-B07 — WRAPPER de lifetime/termino do job ao vivo.
     *
     * Cobre por construção os caminhos que faltavam (adendo10 §1, lacuna "b"):
     * fim normal, exceção do corpo e TODOS os retornos do pipeline, sem
     * depender de `stopLiveMicTranscription()`/UI. O ACK é emitido no worker,
     * com a geração da ADMISSÃO, e o sink o torna idempotente — os retornos
     * precoces que já chamam `ackTerminalLive` não duplicam nada.
     */
    private fun runLiveMicLoop(
        model: WhisperModel,
        backend: WhisperBackend,
        settings: WhisperDecodingSettings,
        liveSettings: LiveJobSettings,
        geracaoJob: Long,
        tokenReserva: Long,
        sinkDoJob: WhisperJobTerminalSink,
        ort: WhisperOrtRoute.LiveSelection?,
        injectedForTest: LivePcmSource?,
        previewBlocksMode: Boolean,
    ) {
        // R56/B01-B07 — o ACK só sai com término COMPROVADO e pela INSTÂNCIA do
        // próprio job. Exceção no corpo pode acontecer com o pipeline em voo;
        // nesse caso publicar PENDING e conservar a proteção é o honesto —
        // fabricar ACK para "fechar o teste" é o que a ordem proíbe.
        var corpoConcluiu = false
        try {
            runLiveMicLoopCorpo(
                model, backend, settings, liveSettings, geracaoJob, tokenReserva, sinkDoJob, ort, injectedForTest,
                previewBlocksMode,
            )
            corpoConcluiu = true
        } catch (t: Throwable) {
            Log.e(TAG, "worker live terminou com exceção sem dreno provado", t)
        } finally {
            if (corpoConcluiu) {
                // Sem lookup em `terminalSinkAtual`: se C já substituiu o campo,
                // A continua concluindo o SEU sink.
                sinkDoJob.concluir("LIVE_TERMINAL")
            } else if (geracaoJob > 0L) {
                runCatching {
                    liveEvent(
                        "live_terminal_pendente", geracaoJob,
                        fields = "\"why\":\"excecao_sem_dreno_provado\""
                    )
                }
                Log.w(
                    TAG,
                    "job $geracaoJob: exceção sem dreno comprovado — ACK NÃO emitido; " +
                        "proteção conservada para reconciliação"
                )
            }
        }
    }

    private fun runLiveMicLoopCorpo(
        model: WhisperModel,
        backend: WhisperBackend,
        settings: WhisperDecodingSettings,
        liveSettings: LiveJobSettings,
        // R56/B01-B07 — geração e SINK capturados na ADMISSÃO, disponíveis
        // ANTES de qualquer retorno precoce (inclusive checagem de buffer).
        geracaoJob: Long,
        tokenReserva: Long,
        sinkDoJob: WhisperJobTerminalSink,
        ort: WhisperOrtRoute.LiveSelection?,
        injectedForTest: LivePcmSource?,
        previewBlocksMode: Boolean = false,
    ) {
        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        // R4/C3: fonte injetada SÓ no flavor de lab (produção devolve null e o
        // caminho é AudioRecord puro). Nada de algoritmo próprio do lab: é o
        // MESMO laço leitor->spool->worker do produto.
        val injectedSource = injectedForTest ?: WhisperLabSeams.injectedLiveSource(this)
        // ASW7E2 §3.4 — o microfone real nunca grava sozinho no lab: sem a
        // autorização de uso único consumida, recusa antes de criar AudioRecord.
        if (injectedSource == null && !WhisperLabSeams.realMicrophoneAllowed()) {
            WhisperLabSeams.onRealMicrophoneRefused("live")
            runOnUiThread { status.text = "mic_sem_autorizacao" }
            return
        }
        val minBuffer = if (injectedSource != null) 8192 else AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBuffer <= 0) {
            mostrarResumo(
                modelo = liveSettings.modelLabel,
                // O1-R1 B4 — sem pipeline/recibo: indisponível genuíno quando ORT.
                backendLabel = liveSettings.backendLabel,
                hardwareEfetivo = hardwareEfetivoLiveParaCartao(liveSettings.backendLabel, "sem_audio"),
                concluidos = 0,
                total = 1,
                duracaoMs = null,
                tempoMs = null,
                statusResumo = WhisperResumoStatus.ERRO,
                streaming = true,
                geracao = geracaoJob,
            )
            liveResumoPublicado = true
            runOnUiThread {
                status.text = "Microfone indisponível."
                stopLiveMicTranscription()
            }
            // Sink do worker: ACK mesmo se a Activity morrer antes do post.
            // Pela INSTÂNCIA do job — sem lookup em campo mutável.
            sinkDoJob.concluir("LIVE_TERMINAL")
            return
        }

        // R3/B2: geração capturada no início do loop ao vivo (job do live);
        // o load usa a geração do JOB, não a global lida tarde demais.
        // R56/B01-B03 (nota11 §1) — a geração vem da ADMISSÃO (`geracaoJob`),
        // nunca de `currentSessionGeneration`: reler a global aqui fazia carga,
        // liveStamp e ACKs internos dependerem do valor vivo, enquanto o
        // `finally` já usava a geração da admissão. A geração atual só pode ser
        // consultada para COMPARAR validade (`isCurrent`), jamais para escolher
        // o dono deste job.
        val sessionGeneration = geracaoJob
        // R13/F2-fix: o stop do usuário cancela O JOB DESTE laço. A geração e o
        // pedido ficam ligados ao job (não à geração global) e são limpos no
        // terminal; o pedido é idempotente (clique duplo/notificação).
        liveMicGeneration = sessionGeneration
        liveStopRequest = LiveStopRequest(
            cancelNative = { gen -> if (ort == null) whisperSession.cancel(gen) },
            cancelPipeline = { liveMicPipeline?.cancel() },
            onForwarded = { gen ->
                liveEvent(
                    "live_stop_cancel_forwarded",
                    gen,
                    fields = "\"owner\":${whisperSession.bindingOwnerOf(gen)}"
                )
            },
        )
        // R7/A1: abre o job NO PRODUTOR (job_id novo por job — parar e recomeçar
        // na MESMA Activity não reusa id) e registra o início com identidade.
        val liveJobId = liveStamp.beginJob(sessionGeneration)
        // R8/A1: identidade IMUTÁVEL do job (run/act/job/gen) — usada em TODAS
        // as saídas deste job; um sucessor NÃO muda este carimbo.
        val jobIdentity = liveStamp.identitySnapshot(sessionGeneration)
        val jobStartedAt = SystemClock.elapsedRealtime()
        var jobPhase = LiveJobPhase.PREPARATION
        var jobFailure: String? = null
        // R8/A1: EMISSOR TERMINAL ÚNICO — qualquer saída do job (falha, cancel,
        // sucesso, exceção) passa por aqui; exatamente UM live_terminal por job.
        val terminalEmitter = LiveJobTerminalEmitter(
            identity = jobIdentity,
            emitEvent = { name, identity, fields -> emitLiveEventWithIdentity(name, identity, fields) },
        )
        liveEvent(
            "live_job_start",
            sessionGeneration,
            fields = "\"job_id_local\":$liveJobId,\"sample_rate\":$sampleRate"
        )
        // R8/A2: marcador `faJobBegin` no log nativo — delimita o estado FA do
        // job DO AO VIVO (leitura posterior nunca herda o job anterior).
        if (ort == null) whisperSession.faJobBegin("live")
        try {
        // R4/C3: atraso injetável ANTES do load (somente lab; 0 em produção) —
        // alimenta os cenários de cancel/sair DURANTE o load.
        jobPhase = LiveJobPhase.LOAD
        val loadDelay = WhisperLabSeams.modelLoadDelayMs()
        if (loadDelay > 0) {
            try { Thread.sleep(loadDelay) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        val ortDecoder = ort?.let { sel ->
            runCatching {
                WhisperOrtRoute.prepareLive(
                    applicationContext,
                    sel,
                    onPartialText = { partial ->
                        // R02/Frente B — parcial intra-decode no worker: publica como
                        // cauda transitória na UI (nunca no committer). Fence por
                        // geração; cancel nunca emite (o gerador já garante).
                        // R03/Frente C — suprimida enquanto uma prévia ORT decodifica
                        // no mesmo worker (a prévia entrega o resultado ao fim da
                        // janela curta; parcial intermediária só geraria flicker).
                        if (livePreviewRunning) return@prepareLive
                        val gen = sessionGeneration
                        runOnUiThread {
                            if (!isDestroyed && whisperSession.isCurrent(gen)) {
                                publishOrtPartialNow(gen, partial)
                            }
                        }
                    },
                    // O1-R1 B4 — rota EFETIVA por chunk para o cartão.
                    onRotaEfetiva = { rota ->
                        liveRotasEfetivas.registrar(rota)
                        // O1-R4/B1 — diagnóstico (no-op no produto): cada
                        // chamada do motor, com geração e instância da Activity.
                        WhisperLabSeams.liveRotaObservada(
                            rota, sessionGeneration, System.identityHashCode(this@WhisperActivity)
                        )
                    },
                )
            }
        }
        val modelLoaded = if (ortDecoder == null) synchronized(modelLoadLock) {
            ensureModelLoaded(model, backend, settings.flashAttention, sessionGeneration)
        } else EnsureLoadResult(ortDecoder.isSuccess, ortDecoder.exceptionOrNull()?.message.orEmpty(), "")
        if (!modelLoaded.ok) {
            // R5/A1: diagnóstico capturado no WORKER e atrelado à operação; o
            // post abaixo só entrega DADOS IMUTÁVEIS e re-checa o lease/destroy
            // NA EXECUÇÃO — nada de lastError na main (g_mutex) e nada de
            // montar string de erro do sucessor.
            val reason = modelLoaded.failureText.ifBlank { "Falha ao carregar modelo para tempo real." }
            // R8/A1: se a carga foi recusada PORQUE o job foi cancelado/encerrado
            // (destroy, novo job, stop), o desfecho é CANCEL — erro continua erro,
            // cancel continua cancel.
            val supersededOnRefusal = when {
                isDestroyed -> "destroy da Activity durante a carga"
                !whisperSession.isCurrent(sessionGeneration) -> "cancel/destroy (lease invalidado) durante a carga"
                liveStamp.currentJobId() != liveJobId -> "novo job iniciado nesta Activity durante a carga"
                !liveMicActive -> "cancel/stop durante a carga"
                else -> null
            }
            jobFailure = if (supersededOnRefusal != null) null else "carga recusada: $reason"
            liveEvent(
                "live_load_refused",
                sessionGeneration,
                fields = "\"current_gen\":${whisperSession.currentGeneration()}," +
                    "\"still_current\":${whisperSession.isCurrent(sessionGeneration)}," +
                    "\"current_activity\":${!isDestroyed}," +
                    "\"superseded\":\"${(supersededOnRefusal ?: "").replace("\"", "'")}\"," +
                    "\"reason\":\"${reason.replace("\"", "'")}\""
            )
            // R8/A1: TERMINAL do job MESMO com o pipeline jamais criado —
            // contadores ZERO (nunca inventados nem do sucessor).
            terminalEmitter.emit(
                outcome = if (supersededOnRefusal != null) LiveJobOutcome.CANCELLED else LiveJobOutcome.ERROR,
                reason = if (supersededOnRefusal != null) "cancel durante a carga: $supersededOnRefusal"
                         else "carga recusada: $reason",
                phase = LiveJobPhase.LOAD,
                durationMs = SystemClock.elapsedRealtime() - jobStartedAt,
                decodeWindows = 0,
                decodeWallMs = 0L,
                summary = null,
            )
            mostrarResumo(
                modelo = liveSettings.modelLabel,
                // O1-R1 B4 — recusa na carga: sem chunks/recibo = indisponível
                // genuíno (nunca o pedido no lugar do efetivo).
                backendLabel = null,
                hardwareEfetivo = hardwareEfetivoLiveParaCartao(null, "carga_recusada"),
                concluidos = 0,
                total = 1,
                duracaoMs = null,
                tempoMs = null,
                statusResumo =
                    if (supersededOnRefusal != null) WhisperResumoStatus.CANCELADO
                    else WhisperResumoStatus.ERRO,
                streaming = true,
                geracao = sessionGeneration,
            )
            liveResumoPublicado = true
            runOnUiThread {
                if (isDestroyed) {
                    liveEvent("stale_post_dropped", sessionGeneration, fields = "\"kind\":\"live_load_refused\",\"why\":\"destroyed\"")
                    return@runOnUiThread
                }
                // O1-R1 B1 (DEF-ORT-008) — texto final via seam puro, com motivo
                // NPU da admissão quando a recusa for da HTP; preservado para
                // `completeLiveMicStop()` não sobrescrever com "finalizada".
                val motivoNpu = if (reason.contains("NPU", ignoreCase = true)) {
                    runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()
                } else null
                val textoRecusa = WhisperLiveRecusaPolicy.textoFinal(
                    fase = LiveJobPhase.LOAD,
                    outcome = if (supersededOnRefusal != null) LiveJobOutcome.CANCELLED else LiveJobOutcome.ERROR,
                    motivo = reason,
                    temSnapshot = false,
                    linhaSnapshot = null,
                    motivoNpu = motivoNpu,
                )
                liveRecusaTextoFinal = textoRecusa
                val ran = whisperSession.runIfCurrent(sessionGeneration) {
                    status.text = textoRecusa
                    stopLiveMicTranscription()
                }
                if (!ran) {
                    liveEvent("stale_post_dropped", sessionGeneration, fields = "\"kind\":\"live_load_refused\",\"why\":\"stale\"")
                }
            }
            // Sink do worker: a carga falhou/foi recusada, mas o job terminou —
            // o ACK não pode depender do post de UI.
            sinkDoJob.concluir("LIVE_TERMINAL")
            return
        }
        liveEvent(
            "model_ready",
            sessionGeneration,
            fields = "\"owner\":${whisperSession.bindingOwnerOf(sessionGeneration)},\"delay_ms\":$loadDelay"
        )

        // R8/A1: re-checagem PÓS-CARGA em CADA saída assíncrona — a carga pode
        // terminar DEPOIS de um cancel/destroy/novo job. Cancel durante a carga
        // SUPRIME o início da captura, NÃO publica sucesso e NÃO libera contexto
        // de dono novo (nada de release aqui: o lease do sucessor é intocado).
        // Sem promessa de preempção do driver: a carga nativa conclui por si; o
        // que se garante é o cleanup seguro + a VISIBILIDADE do resultado do job.
        jobPhase = LiveJobPhase.CAPTURE
        val superseded = when {
            isDestroyed -> "destroy da Activity durante a carga"
            !whisperSession.isCurrent(sessionGeneration) -> "cancel/destroy (lease invalidado) durante a carga"
            liveStamp.currentJobId() != liveJobId -> "novo job iniciado nesta Activity durante a carga"
            !liveMicActive -> "cancel/stop durante a carga"
            else -> null
        }
        if (superseded != null) {
            jobFailure = null
            liveEvent(
                "live_superseded_after_load",
                sessionGeneration,
                fields = "\"why\":\"${superseded.replace("\"", "'")}\"," +
                    "\"still_current\":${whisperSession.isCurrent(sessionGeneration)}," +
                    "\"current_job\":${liveStamp.currentJobId()},\"job\":$liveJobId"
            )
            terminalEmitter.emit(
                outcome = LiveJobOutcome.CANCELLED,
                reason = "cancel durante a carga: $superseded",
                phase = LiveJobPhase.LOAD,
                durationMs = SystemClock.elapsedRealtime() - jobStartedAt,
                decodeWindows = 0,
                decodeWallMs = 0L,
                summary = null,
            )
            mostrarResumo(
                modelo = liveSettings.modelLabel,
                // O1-R1 B4 — cancel após carga, sem pipeline: indisponível genuíno.
                backendLabel = null,
                hardwareEfetivo = hardwareEfetivoLiveParaCartao(null, "cancel_pos_carga"),
                concluidos = 0,
                total = 1,
                duracaoMs = null,
                tempoMs = null,
                statusResumo = WhisperResumoStatus.CANCELADO,
                streaming = true,
                geracao = sessionGeneration,
            )
            liveResumoPublicado = true
            return
        }

        // D3/R2: registra o FA efetivo (aplicado ou não + motivo) do caminho
        // ao vivo — a decisão de capacidade é do JNI; aqui só se reporta.
        // R5/A1: usa o log CAPTURADO na própria carga (worker), não o global.
        FlashAttentionNotice.message(settings.flashAttention, backend.nativeKind, modelLoaded.loadLog)?.let { faMessage ->
            Log.i(TAG, faMessage)
        }

        runOnUiThread {
            status.text = "Ouvindo e transcrevendo ao vivo... (${liveSettings.describe()})"
        }

        var recorder: AudioRecord? = null
        // R5/A3: handle LOCAL do job — o onDestroy pode zerar o campo
        // compartilhado liveMicPipeline; o terminal/cleanup do loop NUNCA pode
        // ser pulado por isso.
        var pipelineLocal: LivePcmPipeline<LiveChunkResult>? = null
        // R6/D2: ESTRATÉGIA do caminho ao vivo — janela deslizante com contexto
        // anterior limitado (default do produto; números = hipóteses iniciais
        // medidas na fase D). O lab pode fixar o baseline 2 s (diagnóstico) ou
        // outra janela via seam; nada disso existe no APK normal.
        // R7/E3: ESTRATÉGIA do caminho ao vivo — (1)/(2) blocos fixos (2 s do
        // controle, 4+4 do R6) e (3) VAD segmentando intervalos com padding e
        // overlap contextual. O lab pode fixar qualquer uma via seam; o APK
        // normal usa SEMPRE [DEFAULT_LIVE_STRATEGY] (nada externo aciona isto).
        val strategy = WhisperLabSeams.liveStrategySpec()
            ?: WhisperLabSeams.liveWindowSpec()?.let { LiveStrategy.Fixed(it.uniqueMs, it.contextMs) }
            ?: DEFAULT_LIVE_STRATEGY
        val contextMs = when (strategy) {
            is LiveStrategy.Fixed -> strategy.contextMs
            is LiveStrategy.VadSegment -> strategy.contextMs
        }
        val chunkSamples = when (strategy) {
            is LiveStrategy.Fixed -> (sampleRate * strategy.uniqueMs / 1000).toInt()
            // No VAD a janela é o TRECHO DE FALA (≤ máximo); o chunk nominal é
            // o teto — o corte real é decisão do planejador.
            is LiveStrategy.VadSegment -> (sampleRate * strategy.maxSegmentMs / 1000).toInt()
        }.coerceAtLeast(1)
        val contextSamples = (sampleRate * contextMs / 1000).toInt()
        liveWindowDesc = strategy.describe()
        liveEvent(
            "live_window_spec",
            sessionGeneration,
            fields = "\"strategy\":\"${strategy::class.simpleName?.lowercase() ?: "?"}\"," +
                "\"unique_ms\":$chunkSamples,\"context_ms\":$contextMs," +
                "\"chunk_samples\":$chunkSamples,\"context_samples\":$contextSamples," +
                "\"strategy_desc\":\"${strategy.describe()}\""
        )
        // R6/D2: commit de texto do job (provisório×comprometido) — instância
        // NOVA por job; cancel não publica provisório; stop/EOF drenam a cauda.
        val committer = LiveTextCommitter(
            // ADENDO 27 §1 — no LAB, os fatos da decisão de áudio da região
            // retida vão para o log (em produção o seam é inerte e o custo é 0).
            onRegion = if (WhisperLabSeams.isLab()) {
                { diag -> WhisperLabSeams.event("live_region", diag.toJson()) }
            } else null,
        )
        liveTextCommitter = committer
        liveFirstSpeechMs = -1L
        liveFirstPartialMs = -1L
        liveFirstIncrementalMs = -1L
        liveIncrementalShown = false
        liveLastPublishedText = null
        liveLastPreviewStyle = null
        // R04/Frente C — fronteira COMMITTED por geração (worker confirma o
        // reset da UI; idempotente).
        liveLastCommittedEndOffset = 0
        // R02/Frente B+C — estado da parcial transitória e da cobertura de áudio.
        liveOrtPartialText = null
        liveOrtPartialGen = sessionGeneration
        // R03/Frente C — perfil e política por job: prévia só em `C2`/`C2_700`.
        val previewEnabledForJob = LiveStrategyProfiles.previewEnabled(strategy)
        livePreviewPolicy = if (previewEnabledForJob) LivePreviewPolicy(enabled = true) else null
        livePreviewStabilizer = if (previewEnabledForJob) LivePreviewTextStabilizer() else null
        livePreviewGen = sessionGeneration
        livePreviewOpenStart = -1L
        livePreviewText = null
        livePreviewRunning = false
        liveCoveredAudioMs = 0L
        liveDecodeWallMsTotal = 0L
        liveDecodeWindowsCount = 0
        liveRepairAttemptIds.reset()

        var liveLabPathRan = false
        try {
            val source: LivePcmSource
            if (injectedSource != null) {
                source = injectedSource
            } else {
                if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    jobFailure = "permissão do microfone não concedida (fase=captura)"
                    runOnUiThread {
                        status.text = "Permissão do microfone não concedida."
                        stopLiveMicTranscription()
                    }
                    sinkDoJob.concluir("LIVE_TERMINAL")
                    return
                }
                val recordBufferSize = maxOf(minBuffer * 2, sampleRate * 2)
                recorder = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, encoding, recordBufferSize)
                liveMicAudioRecord = recorder
                recorder.startRecording()
                source = AudioRecordPcmSource(recorder)
            }

            // R12/§2 — ordem carga→captura→relógio: a preparação/carga acontece
            // antes; o marco de CAPTURA só é armado aqui, quando a fonte está
            // efetivamente pronta (AudioRecord.startRecording() OK ou fonte
            // injetada criada). Identidade do job obrigatória: worker antigo não
            // liga o relógio de outro job; cancelamento durante a carga impede o
            // início tardio porque liveMicActive já é falso.
            runOnUiThread {
                if (currentSessionGeneration == geracaoJob && liveMicActive) {
                    liveMicStartedAt = SystemClock.elapsedRealtime()
                    recordingTimer.text = "00:00.000"
                    timerHandler.post(recordingTicker)
                }
            }

            // ASW4B — a chave escolhe UM dono (LiveStreamOwnership): ligada, a
            // sessão nova é dona única da captura e do decode; desligada, o
            // pipeline antigo segue. O branch garante que nunca há dois decoders.
            if (br.gov.sp.pcsp.launcher.livestream.LiveStreamOwnership.contractSessionAllowed(
                    br.gov.sp.pcsp.launcher.livestream.LiveStreamOwnership.owner(liveStreamLabEnabled || previewBlocksMode)
                )
            ) {
                liveLabPathRan = true
                runLiveStreamLabPath(
                    source = source,
                    liveSettings = liveSettings,
                    sessionGeneration = sessionGeneration,
                    tokenReserva = tokenReserva,
                    ort = ort,
                    ortDecoder = ortDecoder,
                    terminalEmitter = terminalEmitter,
                    jobStartedAtMs = jobStartedAt,
                    previewBlocksMode = previewBlocksMode,
                )
                return
            }

            // R3/C1: coordenador ÚNICO (mesma rota do laboratório): leitor ->
            // SPOOL temporário -> worker. Nada de descartar o mais antigo: o
            // aceito é preservado; perdas só por falha/limite, QUANTIFICADAS.
            // R4/C1: resultado TIPADO por chunk — silêncio NUNCA é erro; erro
            // NUNCA é silêncio; falha conta em failedSamples e o job CONTINUA
            // (o trecho já aceito é conservado).
            // R7/E3: (3) VAD segmentando intervalos — o planejador decide o
            // corte; cada intervalo decidido vira EVENTO (mapa do áudio em
            // amostras originais) e o que não é decodificado é contado.
            val planner: LiveWindowPlanner? = when (strategy) {
                is LiveStrategy.VadSegment -> LiveVadSegmenter(
                    sampleRate = sampleRate,
                    padMs = strategy.padMs,
                    silenceCutMs = strategy.silenceCutMs,
                    maxSegmentMs = strategy.maxSegmentMs,
                    relativePeakFraction = strategy.relativePeakFraction,
                    absoluteRmsFloor = strategy.absoluteRmsFloor,
                    // R8/D (candidata 1): 1ª janela curta/adaptativa (0 = desligado).
                    firstSegmentMs = strategy.firstSegmentMs,
                    firstSilenceCutMs = strategy.firstSilenceCutMs,
                    record = { iv ->
                        liveEvent(
                            "live_vad_interval",
                            sessionGeneration,
                            fields = "\"start_sample\":${iv.startSample},\"end_sample\":${iv.endSample}," +
                                "\"samples\":${iv.endSample - iv.startSample},\"kind\":\"${iv.kind}\""
                        )
                    }
                )
                is LiveStrategy.Fixed -> null
            }
            // R14/A2 — IDENTIDADE DO PRODUTOR NO LIVE: o job ao vivo passa a
            // publicar no MESMO ledger do job de arquivo, com job/owner/
            // tentativa/terminal. Antes disto o live só existia no widget
            // (widget_sem_identidade, wer_eligivel=false) e nenhum ensaio
            // conseguia provar pertencimento do resultado.
            val liveJobId = TranscriptionJobResults.ledger.beginJob(
                LiveEventIdentity.runId, activityInstanceId, sessionGeneration
            )
            val liveAttemptKey = TranscriptionJobResults.ledger.beginAttempt(
                liveJobId, sessionGeneration, "live-pcm", LiveEventIdentity.runId, activityInstanceId
            )
            // R03/Frente B+C — prévia *latest-only* fora do spool (só em C2/C2_700).
            // Objeto de opções explícito (sem lambda opcional por último).
            liveOrtDecodeForPreview = runCatching { ortDecoder?.getOrThrow() }.getOrNull()
            val previewConfig: LivePcmPipeline.PreviewConfig? = run {
                val policy = livePreviewPolicy ?: return@run null
                if (!previewEnabledForJob) return@run null
                val runner = object : LivePcmPipeline.PreviewRunner {
                    override fun shouldRunPreview(
                        snapshot: LiveOpenSpeechSnapshot,
                        queueSize: Int,
                    ): LivePreviewPolicy.Decision {
                        val p = livePreviewPolicy ?: return LivePreviewPolicy.Decision.Skip(
                            LivePreviewPolicy.SkipReason.DISABLED, 2_000L
                        )
                        val now = System.currentTimeMillis()
                        val d = p.decide(
                            nowMs = now,
                            inSpeech = true,
                            queueSize = queueSize,
                            stopping = false,
                            cancelled = false,
                            remainingToMaxMs = snapshot.remainingToMaxMs,
                            openStartSample = snapshot.openStartSample,
                            snapshotEndSample = snapshot.snapshotEndSample,
                            quietRunMs = snapshot.quietRunMs,
                        )
                        if (d is LivePreviewPolicy.Decision.Skip) {
                            liveEvent(
                                "live_preview_skipped",
                                sessionGeneration,
                                fields = "\"reason\":\"${d.reason.name.lowercase()}\"," +
                                    "\"queue_size\":$queueSize," +
                                    "\"ema_rtf\":${p.emaDefinitiveRtfOrNull() ?: -1.0}," +
                                    "\"ema_preview_ms\":${p.emaPreviewMsOrNull()?.toLong() ?: -1L}"
                            )
                        }
                        return d
                    }

                    override fun runPreview(
                        request: LivePcmPipeline.PreviewRequest,
                        isPreempted: () -> Boolean,
                    ) {
                        runLivePreviewOnce(request, liveSettings, sessionGeneration, tokenReserva, isPreempted)
                    }
                }
                LivePcmPipeline.PreviewConfig(
                    runner = runner,
                    maxAudioSamples = 8 * 16_000,
                    contextMs = 1_000,
                )
            }
            val coordinator = LiveTranscriptionCoordinator<LiveChunkResult>(
                spoolDir = cacheDir,
                chunkSamples = chunkSamples,
                contextSamples = contextSamples,
                planner = planner,
                preview = previewConfig,
                readBufferBytes = minBuffer.coerceAtLeast(4096),
                processChunk = { chunk ->
                    val decode = ortDecoder?.getOrThrow()
                    if (decode == null) transcribeLiveChunk(chunk, liveSettings, sessionGeneration, tokenReserva)
                    else {
                        // R01/Frente B: paridade com o CPP — reparo deferido fora
                        // do lock do pipeline, antes do decode deste chunk.
                        val repairCommitterOrt = liveTextCommitter
                        if (repairCommitterOrt != null && repairCommitterOrt.pendingRepairCount() > 0) {
                            runLiveRepairPass(repairCommitterOrt, liveSettings, sessionGeneration, tokenReserva, decode)
                            postIfCurrent(sessionGeneration) {
                                publishLiveTextNow(sessionGeneration, LiveTextPublication.SOURCE_REPAIR)
                            }
                        }
                        // R01/Frente C: parada normal drena; só cancelamento
                        // explícito ou troca de sessão aborta o chunk em voo.
                        val cancelled = {
                            WhisperOrtLiveSegments.deveCancelarChunkOrt(
                                liveMicActive = liveMicActive,
                                liveStopDoUsuario = liveStopDoUsuario,
                                liveStopFoiCancelamento = liveStopFoiCancelamento,
                                sessaoAtual = whisperSession.isCurrent(sessionGeneration),
                            )
                        }
                        if (cancelled()) LiveChunkResult.Cancelled("Onnx RT cancelado")
                        else if (LiveEnergyGate.isDigitalSilence(LiveEnergyGate.measure(chunk.pcm))) {
                            // R01/Frente B: telemetria do portão, como no CPP.
                            liveEvent(
                                "live_window",
                                sessionGeneration,
                                chunk.index,
                                fields = "\"unique_start\":${chunk.uniqueStartSample}," +
                                    "\"unique_end\":${chunk.uniqueEndSample},\"context_samples\":${chunk.contextSamplesInChunk}," +
                                    "\"decode_samples\":${chunk.sampleCount},\"wall_ms\":0,\"kind\":\"gate\"," +
                                    "\"gate_reason\":\"zero-digital\",\"text_len\":0"
                            )
                            LiveChunkResult.NoSpeech("zero-digital")
                        } else {
                            // R01/Frente B: paridade de telemetria/contadores.
                            val t0 = SystemClock.elapsedRealtime()
                            liveEvent(
                                "clock_worker_start",
                                sessionGeneration,
                                chunk.index,
                                fields = "\"unique_start\":${chunk.uniqueStartSample},\"unique_end\":${chunk.uniqueEndSample}," +
                                    "\"t_start_mono\":$t0"
                            )
                            if (liveFirstSpeechMs < 0L) {
                                liveFirstSpeechMs = SystemClock.elapsedRealtime() - liveMicStartedAt
                                val markerFields = "\"ms_job\":$liveFirstSpeechMs,\"unique_start\":${chunk.uniqueStartSample}"
                                liveEvent("live_first_speech", sessionGeneration, chunk.index, fields = markerFields)
                                liveEvent("first_window_ready", sessionGeneration, chunk.index, fields = markerFields)
                            }
                            WhisperJobService.markWorkerStarted(this, tokenReserva)
                            val outcome = runCatching { decode(chunk.pcm, cancelled) }
                                .getOrElse { LiveChunkResult.Failed(it.message ?: "Erro no segmento Onnx RT") }
                            val wallMs = SystemClock.elapsedRealtime() - t0
                            liveDecodeWallMsTotal += wallMs
                            liveDecodeWindowsCount += 1
                            // R03/Frente C — alimenta a EMA do RTF definitivo
                            // (ambos os motores; prévia nunca entra nestes totais).
                            // R06a/1.3 — repassa o índice da janela p/ proteger o
                            // `ema_rtf` contra a janela 0 curta/fria.
                            runCatching {
                                val uniqueMs = chunk.uniqueSampleCount.toLong() * 1000L / 16_000L
                                livePreviewPolicy?.recordDefinitiveChunk(uniqueMs, wallMs, chunk.index)
                            }
                            val kind = when (outcome) {
                                is LiveChunkResult.Success -> "ok"
                                is LiveChunkResult.NoSpeech -> "silence"
                                is LiveChunkResult.Failed -> "fail"
                                is LiveChunkResult.Cancelled -> "cancel"
                            }
                            val textLen = (outcome as? LiveChunkResult.Success)?.text?.length ?: 0
                            val textField = (outcome as? LiveChunkResult.Success)?.text?.let { jsonEscape(it) } ?: ""
                            liveEvent(
                                "live_window",
                                sessionGeneration,
                                chunk.index,
                                fields = "\"unique_start\":${chunk.uniqueStartSample}," +
                                    "\"unique_end\":${chunk.uniqueEndSample},\"context_samples\":${chunk.contextSamplesInChunk}," +
                                    "\"decode_samples\":${chunk.sampleCount},\"wall_ms\":$wallMs,\"kind\":\"$kind\",\"text_len\":$textLen," +
                                    "\"text\":\"$textField\"," +
                                    "\"t_start_mono\":$t0,\"t_end_mono\":${t0 + wallMs}"
                            )
                            outcome
                        }
                    }
                },
                silenceCheck = { it is LiveChunkResult.NoSpeech },
                failureCheck = { it is LiveChunkResult.Failed },
                maxSpoolBytes = WhisperLabSeams.spoolLimitBytes() ?: DEFAULT_LIVE_SPOOL_MAX_BYTES,
                deliver = { chunk, result, ok ->
                    // R4/C3: falha de listener injetada (lab) atravessa o MESMO
                    // listener do produto — o pipeline tem de sobreviver e ainda
                    // garantir terminal/cleanup.
                    if (WhisperLabSeams.listenerFaultFor(chunk.index)) {
                        throw RuntimeException("lab: falha de listener injetada (chunk ${chunk.index})")
                    }
                    if (ok && result != null) {
                        liveChunkTally?.count(result)
                        when (result) {
                            is LiveChunkResult.Success -> {
                                // R02/Frente C — cobertura de áudio até aqui (ms).
                                val coveredMs = chunk.uniqueEndSample / 16L
                                if (coveredMs > liveCoveredAudioMs) liveCoveredAudioMs = coveredMs
                                // R6/D2: commit por alinhamento (contexto×único);
                                // provisório é revisável, comprometido não.
                                val info = committer.onWindow(
                                    chunk.index, result.text,
                                    chunk.uniqueStartSample, chunk.uniqueEndSample,
                                    chunk.contextSamplesInChunk,
                                    segments = result.segments,
                                    generation = sessionGeneration,
                                    // R8/B: áudio da janela p/ preservar região retida
                                    // (re-decode restrito; cópia limitada no seam).
                                    windowPcm = chunk.pcm
                                )
                                if (info != null) {
                                    // R13/F1 — TELEMETRIA ADITIVA do replay: os
                                    // segmentos REAIS (texto+ms) que alimentaram
                                    // o commit, o sha256 do PCM entregue e o
                                    // word_times explícito. Só no lab; nenhum
                                    // destes campos é lido pelo pipeline.
                                    val replayFields = if (WhisperLabSeams.isLab()) {
                                        LiveTelemetry.join(
                                            LiveTelemetry.segmentsField(result.segments),
                                            LiveTelemetry.wordTimesField(null),
                                            LiveTelemetry.pcmField(chunk.pcm),
                                        )
                                    } else ""
                                    liveEvent(
                                        "live_commit",
                                        sessionGeneration,
                                        chunk.index,
                                        fields = "\"added\":${info.committedWordsAdded}," +
                                            "\"provisional\":${info.provisionalWords},\"committed_words\":${info.committedWordCount}," +
                                            "\"alignment\":\"${info.alignment}\"" +
                                            (if (replayFields.isEmpty()) "" else ",$replayFields")
                                    )
                                    // R8/B: contabilidade por região (revisões, retidas,
                                    // resoluções, reparo) — o analisador acompanha sem
                                    // tocar no lock do committer.
                                    liveEvent(
                                        "live_commit_b",
                                        sessionGeneration,
                                        chunk.index,
                                        fields = "\"revised\":${info.revisedWords},\"held\":${info.heldWords}," +
                                            "\"conflicts_held\":${info.conflictsHeld},\"held_resolved\":${info.heldResolved}," +
                                            "\"held_hypotheses\":${info.heldHypotheses},\"pending_repair\":${info.pendingRepairRegions}," +
                                            "\"repair_attempts\":${info.repairAttempts},\"repair_ok\":${info.repairCompleted}," +
                                            "\"repair_fail\":${info.repairFailed},\"retained_bytes\":${info.retainedAudioBytes}"
                                    )
                                }
                                val elapsed = SystemClock.elapsedRealtime() - liveMicStartedAt
                                if (liveFirstPartialMs < 0L) {
                                    val display = committer.displayText()
                                    if (display.isNotEmpty()) {
                                        liveFirstPartialMs = elapsed
                                        val sinceSpeech = if (liveFirstSpeechMs >= 0L) elapsed - liveFirstSpeechMs else -1L
                                        liveEvent(
                                            "live_first_partial",
                                            sessionGeneration,
                                            chunk.index,
                                            fields = "\"ms_job\":$elapsed,\"ms_desde_1a_fala\":$sinceSpeech," +
                                                "\"words\":${committer.committedWordCount() + committer.provisionalWordCount()}"
                                        )
                                    }
                                }
                                runOnUiThread {
                                    // R2/B2: re-checagem na EXECUÇÃO do post (o chunk pode ter
                                    // terminado depois de uma nova sessão começar).
                                    whisperSession.runIfCurrent(sessionGeneration) {
                                        // R8/D — clock de PUBLICAÇÃO na UI (executou na main).
                                        // R02/Frente B — zera a parcial transitória e
                                        // publica o texto oficial do committer.
                                        // R03/Frente C — reseta o estabilizador e zera a
                                        // cauda de prévia atomicamente antes do oficial.
                                        clearLiveTransientAndResetPreview()
                                        publishLiveTextNow(sessionGeneration, LiveTextPublication.SOURCE_COMMIT, chunk.index)
                                    }
                                }
                                // R8/B (R8/D-fix): a re-decodificação RESTRITA saiu
                                // do deliver — o deliver roda SOB o lock do pipeline
                                // (LivePcmPipeline.workerLoop) e o reparo de ~5,5 s
                                // aqui DENTRO estancava o feed do leitor (medido no
                                // d3pre: 4 stalls de 5,4–5,7 s, déficit 13,8 s).
                                // Agora o passe roda no início de transcribeLiveChunk
                                // e no terminal — FORA do lock, mesma thread do
                                // worker (decodes serializados, captura não bloqueia).
                            }
                            is LiveChunkResult.Failed -> {
                                // Erro de chunk NÃO encerra o job: trecho aceito
                                // conservado; motivo visível no terminal/status.
                                // R02/Frente B — derruba a parcial transitória e
                                // republica o oficial (remove a cauda).
                                // R03/Frente C — idem para a cauda de prévia.
                                clearLiveTransientAndResetPreview()
                                runOnUiThread {
                                    whisperSession.runIfCurrent(sessionGeneration) {
                                        publishLiveTextNow(sessionGeneration, LiveTextPublication.SOURCE_COMMIT, chunk.index)
                                    }
                                }
                                appendLiveTerminal(sessionGeneration, "chunk ${chunk.index}: ERRO — ${result.reason}")
                                postIfCurrent(sessionGeneration) { status.text = "Falha em trecho ao vivo: ${result.reason}" }
                            }
                            is LiveChunkResult.Cancelled -> {
                                // R02/Frente B — cancel derruba a parcial.
                                // R03/Frente C — idem para a cauda de prévia.
                                clearLiveTransientAndResetPreview()
                                runOnUiThread {
                                    whisperSession.runIfCurrent(sessionGeneration) {
                                        publishLiveTextNow(sessionGeneration, LiveTextPublication.SOURCE_CANCEL_DROP, chunk.index)
                                    }
                                }
                                appendLiveTerminal(sessionGeneration, "chunk ${chunk.index}: cancelado (${result.reason})")
                            }
                            is LiveChunkResult.NoSpeech -> {
                                // R02/Frente B — silêncio derruba a parcial.
                                liveOrtPartialText = null
                            }
                        }
                    } else if (!ok) {
                        appendLiveTerminal(sessionGeneration, "chunk ${chunk.index}: EXCEÇÃO no worker (contada em falha)")
                    }
                },
                terminal = { cancelled ->
                    // R14/§1.3 — cancelamento do MOTOR por stop do usuário não é
                    // "Cancelado" no cartão; só o cancel explícito é.
                    liveWasCancelled = cancelled && liveStopFoiCancelamento
                    val c = liveMicPipeline?.counters()
                    // R8/D (integridade): o reparo DEFERIDO do ÚLTIMO chunk roda
                    // AQUI (terminal = pós-loop do worker, FORA do lock) ANTES do
                    // finalize — o texto reparado entra no TEXTO FINAL; cancel
                    // não repara (o cancel() descarta o retido).
                    if (!cancelled) {
                        val repairCommitter = liveTextCommitter
                        if (repairCommitter != null && repairCommitter.pendingRepairCount() > 0) {
                            runLiveRepairPass(repairCommitter, liveSettings, sessionGeneration, tokenReserva, ortDecoder?.getOrThrow())
                        }
                    }
                    // R6/D2: stop/EOF DRENAM a cauda provisória; cancel NÃO a
                    // publica (o comprometido permanece).
                    val finInfo = if (cancelled) {
                        committer.cancel()
                        null
                    } else {
                        committer.finalize()
                    }
                    // R9/D2: CONTRATO de resultado PARCIAL por região (estados ≠).
                    val regOut = committer.regionOutcome()
                    // R14/A2 — PUBLICAÇÃO NO LEDGER com identidade do produtor:
                    // terminal + texto realmente comprometido. Cancel mantém no
                    // máximo a parcial válida DESTE job (nunca o texto do widget
                    // nem o resultado de um job anterior). Recusa (null) é
                    // silenciosa: significa que outro job tomou a posse.
                    if (liveAttemptKey != null) {
                        val committedNow = committer.committedText()
                        if (committedNow.isNotBlank()) {
                            runCatching {
                                TranscriptionJobResults.ledger.appendSegment(liveAttemptKey, committedNow)
                            }
                        }
                        // R16/B2 — TERMINAL TIPADO a partir dos fatos do committer.
                        // Nao cancelado NAO significa sucesso: no-speech, reparo
                        // falho e regiao pendente tem estados proprios.
                        val temPendencia = !regOut.integral ||
                            regOut.promotedRepairFailed > 0 ||
                            regOut.promotedAudioMissing > 0 ||
                            regOut.promotedNoRepair > 0 ||
                            regOut.promotedRepairInvalidEvidence > 0
                        val factsLive = LiveTerminalPolicy.Facts(
                            cancelled = cancelled,
                            integral = regOut.integral,
                            repairFailed = regOut.promotedRepairFailed,
                            audioMissing = regOut.promotedAudioMissing,
                            noRepair = regOut.promotedNoRepair,
                            invalidEvidence = regOut.promotedRepairInvalidEvidence,
                            semTexto = committedNow.isBlank(),
                            // R17/B2 — fatos do PIPELINE que o committer não vê:
                            // chunk falho, perda de spool e amostras pendentes.
                            failedSamples = c?.failedSamples ?: 0L,
                            lostSamples = c?.lostSamples ?: 0L,
                            pendingSamples = c?.pendingSamples() ?: 0L,
                        )
                        val terminalLive = LiveTerminalPolicy.decide(factsLive)
                        val statusLive = LiveTerminalPolicy.nativeStatus(terminalLive)
                        liveEvent(
                            "live_terminal_tipado",
                            sessionGeneration,
                            fields = "\"terminal\":\"${terminalLive.wire}\"," +
                                "\"pendencia\":$temPendencia," +
                                "\"reparo_falho\":${regOut.promotedRepairFailed}," +
                                "\"integral\":${regOut.integral}," +
                                "\"texto_vazio\":${committedNow.isBlank()}," +
                                // R17/B2 — fatos do pipeline no MESMO evento
                                // que decide o terminal.
                                "\"falha_pipeline\":${factsLive.falhaPipeline}," +
                                "\"failed_samples\":${factsLive.failedSamples}," +
                                "\"lost_samples\":${factsLive.lostSamples}," +
                                "\"pending_samples\":${factsLive.pendingSamples}," +
                                "\"motivo\":\"${LiveTerminalPolicy.motivo(factsLive)}\""
                        )
                        // R18/D1 — FECHO DA CAPTURA na fronteira do terminal
                        // REAL. Antes disto ninguém chamava `fechar()`: toda
                        // captura ficava sem `final`/`capture_end` e o leitor
                        // (corretamente) a classificava INCOMPLETE.
                        runCatching {
                            CommitCapture.fechar(
                                motivo = LiveTerminalPolicy.motivo(factsLive),
                                terminal = terminalLive.wire,
                                texto = committedNow
                            )
                        }.onFailure { Log.w(TAG, "capture_fechar_falhou: $it") }
                        val pub = runCatching {
                            TranscriptionJobResults.ledger.publishJob(
                                liveJobId,
                                sessionGeneration,
                                terminalLive,
                                // R15/A4 — o `nativeStatus` tem de satisfazer o
                                // CONTRATO do audit ("ok"/"cancelled"); a R14
                                // mandava "live-success"/"live-cancelled", o que
                                // fazia o export marcar o sucesso como
                                // INCOERENTE (motivo=incoerente, wer_eligivel=false).
                                // A ROTA (live) fica como metadado separado, no
                                // evento e no log — não no status nativo.
                                nativeStatus = statusLive,
                            )
                        }.getOrNull()
                        liveEvent(
                            "live_ledger_publish",
                            sessionGeneration,
                            fields = "\"job_id\":$liveJobId,\"publicado\":${pub != null}," +
                                "\"rota\":\"live\"," +
                                // R17/B2 — o evento publica o terminal TIPADO,
                                // não o `cancelled ? CANCELLED : SUCCESS` antigo.
                                "\"terminal\":\"${terminalLive.wire}\"," +
                                "\"status_nativo\":\"$statusLive\"," +
                                "\"motivo\":\"${LiveTerminalPolicy.motivo(factsLive)}\"," +
                                "\"audit_vazio\":${pub?.audit()?.isEmpty() ?: false}," +
                                "\"wer_eligivel\":${pub?.werEligible ?: false}," +
                                "\"chars\":${committedNow.length}"
                        )
                    }
                    logFaRoute("live")
                    val genNow = sessionGeneration
                    // R8/D: se o overlay INCREMENTAL apareceu, cancel o derruba
                    // (a parcial provisória nunca sobrevive a um cancelamento).
                    if (cancelled && liveIncrementalShown) {
                        runOnUiThread {
                            if (!isDestroyed && whisperSession.isCurrent(genNow)) {
                                publishLiveTextNow(
                                    genNow,
                                    LiveTextPublication.SOURCE_CANCEL_DROP
                                )
                            }
                            liveIncrementalShown = false
                        }
                    }
                    // R8/D (integridade): TERMINAL NORMAL publica o texto FINAL do
                    // committer — promoção do que resolveu/reparou/drenou DEPOIS
                    // da última janela. Sem isto, w01 (palavra única), f05a/f03
                    // (cauda pós-fala) e d01-inject (frase re-decodificada)
                    // terminavam invisíveis no texto final.
                    // R02/Frente B — zera a parcial transitória antes do oficial.
                    // R03/Frente C — idem para a cauda de prévia + reset do estabilizador.
                    clearLiveTransientAndResetPreview()
                    livePreviewRunning = false
                    liveOrtDecodeForPreview = null
                    if (!cancelled) {
                        runOnUiThread {
                            publishLiveTextNow(
                                genNow,
                                LiveTextPublication.SOURCE_TERMINAL,
                                terminalNormal = true,
                            )
                        }
                    }
                    liveEvent(
                        "live_text_final",
                        genNow,
                        fields = "\"cancelled\":$cancelled,\"committed_words\":${committer.committedWordCount()}," +
                            "\"committed_len\":${committer.committedText().length}," +
                            "\"display_len\":${committer.displayText().length}," +
                            "\"held_words\":${committer.heldWordCount()},\"held_hypotheses\":${committer.heldHypothesisCount()}," +
                            "\"pending_repair\":${committer.pendingRepairCount()}," +
                            "\"unresolved_regions\":${finInfo?.unresolvedRegionsClosed ?: -1}," +
                            // R9/D2: CONTRATO de resultado PARCIAL por região (estados ≠).
                            "\"regions_resolved_confirmed\":${regOut.resolvedConfirmed}," +
                            "\"regions_resolved_by_repair\":${regOut.resolvedByRepair}," +
                            "\"regions_promoted_unconfirmed\":${regOut.promotedUnconfirmed}," +
                            "\"regions_promoted_unconfirmed_words\":${regOut.promotedUnconfirmedWords}," +
                            "\"regions_promoted_repair_partial\":${regOut.promotedRepairPartial}," +
                            "\"regions_promoted_repair_failed\":${regOut.promotedRepairFailed}," +
                            // R10/E1: reparo recusado por evidência de tempo inválida (tipado).
                            "\"regions_promoted_repair_invalid_evidence\":${regOut.promotedRepairInvalidEvidence}," +
                            "\"regions_promoted_audio_missing\":${regOut.promotedAudioMissing}," +
                            "\"regions_promoted_no_repair\":${regOut.promotedNoRepair}," +
                            "\"text_integral\":${regOut.integral}," +
                            "\"pre_first_ms\":$liveFirstPartialMs,\"fs_ms\":$liveFirstSpeechMs," +
                            "\"pre_inc_first_ms\":$liveFirstIncrementalMs," +
                            "\"decode_wall_ms\":$liveDecodeWallMsTotal,\"decode_windows\":${liveDecodeWindowsCount}," +
                            "\"repair_invalid_evidence\":${committer.repairInvalidEvidenceCount()}," +
                            // R10/E3: contabilidade PCM do job (o mesmo resumo do Log.i) e
                            // PCM preservado para reparo — export integral por job.
                            "\"retained_audio_bytes\":${committer.retainedAudioBytes()}," +
                            "\"pcm_counters\":\"${jsonEscape(c?.summary() ?: "")}\""
                    )
                    // R9/D2: terminal de PIPELINE com sucesso ≠ texto integralmente
                    // resolvido. Estado parcial é TIPADO e VISÍVEL (nunca mudo).
                    if (!regOut.integral || (finInfo != null && finInfo.unresolvedRegionsClosed > 0)) {
                        appendLiveTerminal(
                            genNow,
                            "texto: RESULTADO PARCIAL — ${regOut.summary()}" +
                                (if (finInfo != null && finInfo.unresolvedRegionsClosed > 0)
                                    " (${finInfo.unresolvedRegionsClosed} região(ões) promovida(s) no terminal sem confirmação)"
                                else "")
                        )
                    }
                    Log.i(
                        TAG,
                        "live pcm finalizado (cancelled=$cancelled) counters=${c?.summary()} balanced=${c?.isBalanced()}"
                    )
                },
            )
            pipelineLocal = coordinator.pipeline
            liveMicPipeline = pipelineLocal
            coordinator.start()
            // R8/D — clock de CAPTURA: instante em que o leitor COMEÇA a puxar
            // áudio (depois da carga do modelo, antes da 1ª leitura).
            liveEvent(
                "clock_capture_start",
                sessionGeneration,
                fields = "\"strategy\":\"${strategy::class.simpleName?.lowercase() ?: "?"}\"," +
                    "\"run_ms\":${SystemClock.elapsedRealtime() - jobStartedAt}"
            )

            val outcome = coordinator.runReader(source, { liveMicActive })
            liveReaderReason = outcome.reason
            // R8/D — clock de EOF do leitor (fim da fonte) + tamanho lido.
            liveEvent(
                "clock_reader_eof",
                sessionGeneration,
                fields = "\"reason\":\"${outcome.reason}\",\"samples_read\":${outcome.samplesRead}," +
                    "\"odd_bytes\":${outcome.oddBytesDropped},\"fragment_dropped\":${outcome.fragmentDropped}"
            )
            appendLiveTerminal(
                sessionGeneration,
                "leitor terminou: reason=${outcome.reason} amostrasLidas=${outcome.samplesRead} " +
                    "fragmentoFinal=${outcome.fragmentDropped} oddBytes=${outcome.oddBytesDropped}"
            )
            Log.i(
                TAG,
                "live pcm leitor terminou: reason=${outcome.reason} samplesRead=${outcome.samplesRead} oddBytes=${outcome.oddBytesDropped}"
            )

            // R3/C1: stop com estado pendente VISÍVEL; a espera CONTINUA até o
            // worker TERMINAL — handle e controles não são liberados antes.
            coordinator.stopAndAwait(
                stopTimeoutMs = liveMicDrainTimeoutMs,
                onPending = { elapsed ->
                    Log.w(TAG, "live pcm: worker ainda ativo após ${elapsed}ms; aguardando o worker terminar (handle mantido).")
                    runOnUiThread {
                        if (!isDestroyed && liveMicStopping) status.text = LIVE_MIC_STOPPING_WORKER_LABEL
                    }
                },
            )
            val counters = coordinator.counters()
            Log.i(TAG, "live pcm counters: ${counters.summary()} balanced=${counters.isBalanced()}")
            if (counters.lossVisible() || !counters.isBalanced()) {
                Log.w(TAG, "live pcm: perdas visíveis no relatório — ${counters.summary()}")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error in live mic loop", e)
            // R8/A1: exceção do job vira FAILURE TIPADA (nunca terminal ausente).
            if (jobFailure == null) {
                jobFailure = "exceção no pipeline: ${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
            }
            if (liveMicActive) {
                runOnUiThread {
                    status.text = "Erro na gravação ao vivo: ${e.message}"
                }
            }
        } finally {
            // R3/C1: o handle/fonte só somem com o worker TERMINAL; no caminho
            // de exceção ainda drenamos com stop (contado) antes de liberar.
            // R5/A3: o handle vem do LOCAL do job (não do campo, que o
            // onDestroy pode ter zerado).
            val pipelineNow = pipelineLocal
            if (pipelineNow != null && !pipelineNow.isFinished()) {
                pipelineNow.requestStop()
                var waitedMs = 0L
                while (!pipelineNow.awaitFinished(1000)) {
                    waitedMs += 1000
                    Log.w(TAG, "live pcm: worker ainda ativo no teardown (${waitedMs}ms); aguardando.")
                }
            }
            // R4/C2: RETRATO TERMINAL preservado ANTES de apagar o pipeline —
            // é ele que a UI/relatório usam (nada de "finalizada" genérica).
            val countersNow = pipelineNow?.counters()
            var terminalSummary: LiveTerminalSummary? = null
            var terminalExtra = ""
            if (!liveLabPathRan) {
            if (countersNow != null) {
                // R7/E3: retrato do PLANO (VAD) — o corte é evidência e vai ao
                // terminal (janelas, cortes forçados, silêncio contabilizado).
                val planStats = pipelineNow.planStats()
                val planSummary = if (planStats != null) {
                    "plano: janelas=${planStats.windows} cortesForcados=${planStats.forcedCuts} " +
                        "caudas=${planStats.tails} lacunas=${planStats.gaps} " +
                        "incertas=${planStats.uncertainWindows}(${planStats.uncertainSamples}amostras) " +
                        "silencioIgnorado=${planStats.skippedSilenceSamples}amostras"
                } else ""
                // R12/§2 — captura que nunca começou não pode virar duração enorme
                val capturaIniciada = liveMicStartedAt
                val duracaoCapturaMs =
                    if (capturaIniciada > 0L) SystemClock.elapsedRealtime() - capturaIniciada else 0L
                val snapshot = LiveTerminalSummary.of(
                    cancelled = liveWasCancelled,
                    durationMs = duracaoCapturaMs,
                    counters = countersNow,
                    readerReason = liveReaderReason,
                    tally = liveChunkTally ?: LiveChunkTally(),
                    lastError = countersNow.workerError,
                    effective = listOfNotNull(
                        liveSettings.describe().takeIf { it.isNotBlank() },
                        liveWindowDesc.takeIf { it.isNotBlank() }
                    ).joinToString(" | "),
                    identity = jobIdentity.shortForm,
                    silenceSkippedSamples = countersNow.silenceSkippedSamples,
                    planSummary = planSummary,
                )
                liveTerminalSnapshot = snapshot
                terminalSummary = snapshot
                // R13/§2 — duração por AMOSTRAS PCM (sem overlap/padding), não
                // por relógio de parede: `capturedSamples` é o capturado e
                // `okSamples` é o efetivamente transcrito. O numerador do cartão
                // ("áudio transcrito") é o TRANSCRITO; o capturado não entra no
                // numerador silenciosamente.
                val amostrasParaMs = { amostras: Long -> amostras * 1000L / 16_000L }
                val capturadoMs = amostrasParaMs(countersNow.capturedSamples)
                val transcritoMs = amostrasParaMs(countersNow.okSamples)
                val temTextoLive = countersNow.okSamples > 0L
                // R13/§3 — status do resultado AUTORITATIVO: `snapshot.interrupted`
                // distingue falha real de leitor (`source-error`/`stalled`/
                // `pipeline-rejected`) de encerramento normal (`stopped`/`eof`);
                // falhas de chunk/worker e `jobFailure` entram como `ERRO`.
                val statusLive = when {
                    snapshot.cancelled || liveStopFoiCancelamento -> WhisperResumoStatus.CANCELADO
                    // Falha real do job sempre é Erro.
                    jobFailure != null -> WhisperResumoStatus.ERRO
                    // R14/§1.3 — quando o usuário PAROU normalmente, o abort da
                    // cauda é consequência do stop, não falha: não vira Erro.
                    !liveStopDoUsuario && (snapshot.interrupted || snapshot.lastError != null ||
                        snapshot.failedChunks > 0 || snapshot.failedSamples > 0L) -> WhisperResumoStatus.ERRO
                    snapshot.hasLoss || snapshot.listenerErrors > 0 || !temTextoLive -> WhisperResumoStatus.PARCIAL
                    else -> WhisperResumoStatus.CONCLUIDO
                }
                Log.i(
                    TAG,
                    "resumo live: capturado=${capturadoMs}ms transcrito=${transcritoMs}ms " +
                        "ok=${countersNow.okSamples} captura_parede=${duracaoCapturaMs}ms " +
                        "decode_wall=${liveDecodeWallMsTotal}ms removido=${countersNow.silenceSamples}amostras " +
                        "status=$statusLive reader=$liveReaderReason"
                )
                mostrarResumo(
                    modelo = liveSettings.modelLabel,
                    // O1-R1 B4 — cartão com o EFETIVO do recibo/chunks (composição
                    // multirrota); pedido nunca no lugar do efetivo.
                    backendLabel = liveSettings.backendLabel,
                    hardwareEfetivo = hardwareEfetivoLiveParaCartao(liveSettings.backendLabel, "stop_pipeline"),
                    concluidos = if (statusLive == WhisperResumoStatus.CONCLUIDO) 1 else 0,
                    total = 1,
                    duracaoMs = transcritoMs.takeIf { it > 0L },
                    // Tempo ativo de decode acumulado do job; `null` só se nada
                    // foi decodificado. A espera de captura NÃO entra aqui.
                    tempoMs = liveDecodeWallMsTotal.takeIf { it > 0L },
                    statusResumo = statusLive,
                    streaming = true,
                    geracao = sessionGeneration,
                )
                liveResumoPublicado = true
                // Campos extras (compat R7): SÓ do pipeline DESTE job.
                terminalExtra = (planStats?.let {
                    "\"vad_windows\":${it.windows},\"vad_forced_cuts\":${it.forcedCuts}," +
                        "\"vad_tails\":${it.tails},\"vad_gaps\":${it.gaps}," +
                        "\"vad_uncertain_windows\":${it.uncertainWindows}," +
                        "\"vad_uncertain_samples\":${it.uncertainSamples}," +
                        "\"vad_silence_intervals\":${it.silenceIntervals.size},"
                } ?: "") +
                    "\"idx_peak\":${countersNow.indexHighWatermark},\"spool_peak\":${countersNow.spoolBytesPeak}," +
                    "\"pending_samples\":${countersNow.pendingSamples()}," +
                    "\"first_partial_ms\":$liveFirstPartialMs,\"first_speech_ms\":$liveFirstSpeechMs"
            } else {
                // R13/§3 — carga cancelada ou falha ANTES de existir pipeline: não
                // há contadores, mas o cartão precisa do terminal correto
                // (Cancelado/Erro), 0 fonte concluída e nenhuma duração inventada.
                mostrarResumo(
                    modelo = liveSettings.modelLabel,
                    // O1-R1 B4 — sem pipeline: indisponível genuíno quando ORT.
                    backendLabel = liveSettings.backendLabel,
                    hardwareEfetivo = hardwareEfetivoLiveParaCartao(liveSettings.backendLabel, "stop_sem_pipeline"),
                    concluidos = 0,
                    total = 1,
                    duracaoMs = null,
                    tempoMs = liveDecodeWallMsTotal.takeIf { it > 0L },
                    statusResumo = when {
                        liveWasCancelled -> WhisperResumoStatus.CANCELADO
                        else -> WhisperResumoStatus.ERRO
                    },
                    streaming = true,
                    geracao = sessionGeneration,
                )
                liveResumoPublicado = true
                Log.i(
                    TAG,
                    "resumo live sem pipeline: cancelado=$liveWasCancelled " +
                        "reader=$liveReaderReason falha=$jobFailure"
                )
            }
            // R8/A1: TERMINAL ÚNICO do job — emitido para TODOS os desfechos,
            // inclusive quando o pipeline NUNCA existiu (cancel/erro na carga):
            // nesse caso os contadores são ZERO (nunca inventados nem tomados
            // do sucessor). Cancel continua cancel; erro continua erro.
            val terminalOutcome = when {
                liveWasCancelled -> LiveJobOutcome.CANCELLED
                jobFailure != null -> LiveJobOutcome.ERROR
                terminalSummary != null -> LiveJobTerminalEmitter.classify(terminalSummary!!)
                else -> LiveJobOutcome.CANCELLED
            }
            val terminalReason = when {
                liveWasCancelled -> "cancel/stop do job (fase=${jobPhase.wire})"
                jobFailure != null -> jobFailure!!
                terminalSummary != null -> terminalSummary!!.statusLine()
                else -> "job encerrado antes do pipeline (fase=${jobPhase.wire})"
            }
            terminalEmitter.emit(
                outcome = terminalOutcome,
                reason = terminalReason,
                phase = LiveJobPhase.TEARDOWN,
                durationMs = SystemClock.elapsedRealtime() - jobStartedAt,
                decodeWindows = liveDecodeWindowsCount,
                decodeWallMs = liveDecodeWallMsTotal,
                summary = terminalSummary,
                extraFields = terminalExtra,
            )
            // R8/A2: o aviso de FA passa a refletir a EXECUÇÃO do MESMO job
            // (delta real da SIG_FA_EXEC) — após o terminal, com identidade já
            // carimbada; nenhum contador do sucessor entra aqui.
            if (settings.flashAttention) {
                val faNow = runCatching { whisperSession.loadLogForDiagnostics() }.getOrDefault("")
                FlashAttentionNotice.executionSummary(true, backend.nativeKind, faNow)?.let { execLine ->
                    appendLiveTerminal(sessionGeneration, "[FA estado] $execLine")
                }
            }
            } // fim do caminho antigo (chave desligada); a chave ligada já publicou resumo/terminal
            // R4/C2: cleanup do spool AGORA (worker terminal) e handle liberado.
            try { pipelineNow?.close() } catch (_: Throwable) {}
            liveMicPipeline = null
            // R03/Frente C — libera o decode de prévia e o flag de supressão.
            liveOrtDecodeForPreview = null
            livePreviewRunning = false
            // R5/A3: AudioRecord encerrado EXATAMENTE uma vez — se o onDestroy
            // já parou/liberou (e desregistrou do campo), o laço não libera de
            // novo; liberar duas vezes quem ainda é dono.
            if (recorder != null && liveMicAudioRecord === recorder) {
                try { recorder.stop() } catch (_: Throwable) {}
                try { recorder.release() } catch (_: Throwable) {}
                liveMicAudioRecord = null
            }
        }
        } catch (t: Throwable) {
            // R8/A1: exceção ANTES/DEPOIS do pipeline (ex.: falha de setup antes
            // do try interno) NUNCA deixa o job sem terminal — emite ERROR e
            // segue (é a thread do worker do job; a UI reflete via status).
            Log.e(TAG, "Error in live mic job (outer)", t)
            if (jobFailure == null) {
                jobFailure = "exceção no job: ${t.javaClass.simpleName}: ${t.message ?: "sem mensagem"}"
            }
            terminalEmitter.emit(
                outcome = LiveJobOutcome.ERROR,
                reason = jobFailure!!,
                phase = jobPhase,
                durationMs = SystemClock.elapsedRealtime() - jobStartedAt,
                decodeWindows = 0,
                decodeWallMs = 0L,
                summary = null,
            )
        }
    }

    /** R8/A1: emite um evento do caminho ao vivo com a identidade IMMUTABLE do
     * job (run/act/job/gen do snapshot) — saídas tardias de um job NÃO são
     * carimbadas com a identidade do sucessor. seq/mono continuam do carimbo. */
    /**
     * ASW4B — `runLiveStreamLabPath`: dono UNICO da sessao ao vivo com a chave
     * `LiveStreamingLab.PREF_KEY` ligada (ESPEC §2). Nao existe sombra: o
     * pipeline antigo nem inicia quando esta funcao e chamada.
     *
     * Ela apenas liga os seams de producao: captura no LiveRollingAudioBuffer,
     * agenda/governador (perfil x rota x termica), decoder de janela pela rota
     * escolhida (ORT ou whisper.cpp), ponte/contrato, Parar/cancelar e terminal
     * do contrato. A decisao e do nucleo (LiveStreamContract); a Activity nao
     * recalcula texto, retencao nem terminal.
     */
    private fun runLiveStreamLabPath(
        source: LivePcmSource,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
        ort: WhisperOrtRoute.LiveSelection?,
        ortDecoder: Result<(ByteArray, () -> Boolean) -> LiveChunkResult>?,
        terminalEmitter: LiveJobTerminalEmitter,
        jobStartedAtMs: Long,
        previewBlocksMode: Boolean = false,
    ) {
        if (!liveStreamSessionGate.claim()) {
            // Inalcançável no fluxo normal (o worker anterior é aguardado até o
            // terminal), mas a invariante é explícita: nunca dois decoders.
            Log.w(TAG, "ASW4B: já existe sessão do contrato decodificando; recusando a nova.")
            liveRecusaTextoFinal = "Sessão anterior ainda decodificando (sem segundo decodificador)."
            return
        }
        // ASW5G §2.1 — spool órfão de sessão anterior (crash/morte do processo)
        // é removido no início da sessão, só pelo padrão exclusivo do spool.
        val spoolOrfaos = br.gov.sp.pcsp.launcher.livestream.LiveSpoolOrphans.sweep(cacheDir)
        Log.i(
            TAG,
            "live_spool_orphans origem=sessao removidos=${spoolOrfaos.removed.size} " +
                "falhas=${spoolOrfaos.failed.size} nomes=${spoolOrfaos.removed}"
        )
        val perfil = br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs.read()
        val rota = caminhoNovoCustoRota(perfil, liveSettings.modelLabel, liveSettings.backendLabel)
        val sessao = LiveStreamSession(
            generation = sessionGeneration.toInt().coerceAtLeast(1),
            profile = perfil,
            route = rota,
            agenda = br.gov.sp.pcsp.launcher.livestream.LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            // ASW5F §1 — spool em arquivo no cache privado do app (fora do heap).
            buffer = br.gov.sp.pcsp.launcher.livestream.LiveRollingAudioBuffer(spoolDir = cacheDir),
            initialTdecHatS = if (rota.decodeMsPerWindow > 0L) rota.decodeMsPerWindow / 1000.0 else 0.55,
        )
        val relogio = LiveStreamClock { SystemClock.elapsedRealtime() }
        sessao.attach(relogio) { LiveThermalAndroid.read(applicationContext) }
        liveStreamSession = sessao
        liveStreamFinalText = null
        liveTextCommitter = null
        liveOrtDecodeForPreview = null
        livePreviewPolicy = null
        livePreviewRunning = false
        val ortDecode = ortDecoder?.getOrNull()
        // ASW7A §2 — trilha final em blocos (modo "ao vivo como prévia"). A prévia
        // continua sendo o contrato ASW-LA2; o texto dos blocos fica em trilha
        // separada e nunca é publicado no committer/COMMITTED da prévia.
        val previewSpeechRule = PreviewSpeechRuleSettings.SELECTED
        // ASW7E §2.1 — porta Silero por bloco, criada só com o modo ligado (0
        // chamadas a `filterVad` com o modo desmarcado). Modelo ausente no
        // runtime vira Failure na porta (conta como fala e vai ao recibo); a
        // admissão já impede abrir o modo sem modelo + filterVad.
        val previewGate: br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate? =
            if (previewBlocksMode && PreviewSpeechRuleSettings.usesBlockGate(previewSpeechRule)) {
                val modelo = runCatching { NativeDependencyManager.sileroModelFile(this) }.getOrNull()
                val gateDir = File(cacheDir, "asw7e-porta").also { runCatching { it.mkdirs() } }
                PreviewBlockFilterVadGate(
                    modelPath = { modelo?.takeIf { it.isFile && it.length() > 100_000L }?.absolutePath },
                    filterVad = { input, output, model, mode, level ->
                        WhisperNative.filterVad(input, output, model, mode, level)
                    },
                    tempDir = gateDir,
                )
            } else null
        val previewBlocks: br.gov.sp.pcsp.launcher.PreviewBlockSession? = if (previewBlocksMode) {
            runCatching {
                br.gov.sp.pcsp.launcher.PreviewBlockSession(
                    cacheDir = cacheDir,
                    sessionId = "gen${sessionGeneration}-${System.currentTimeMillis()}",
                    speechRule = previewSpeechRule,
                    gate = previewGate,
                )
            }.getOrElse { t ->
                Log.w(TAG, "ASW7A: não foi possível abrir a sessão de blocos: ${t.message}")
                null
            }
        } else null
        livePreviewBlocksSession = previewBlocks
        livePreviewBlocksStopEndSample = -1L
        livePreviewBlocksStopRemainingMs = 0.0
        livePreviewBlocksInFlightStartedAtMs = 0L
        livePreviewBlocksInFlightEstimateMs = 0.0
        livePreviewBlocksStopClickAtMs = -1L
        livePreviewBlocksUserEdited = false
        // O decoder de bloco é o MESMO motor/rota da sessão no caminho de arquivo
        // (ORT: `aoVivo=false`; whisper.cpp: mesmo `transcribeAndStatus` da
        // sessão). Falha aqui é ERROR honesto, sem fallback silencioso.
        var blockDecoderError: String? = null
        val ortBlockDecode: ((ByteArray, () -> Boolean) -> LiveChunkResult)? =
            if (previewBlocks != null && ortDecode != null && ort != null) {
                runCatching {
                    WhisperOrtRoute.prepareLiveDecoder(applicationContext, ort, aoVivo = false)
                }.getOrElse { t ->
                    blockDecoderError = "prepare do decoder de bloco ORT falhou: ${t.message ?: t.javaClass.simpleName}"
                    null
                }
            } else null
        liveEvent(
            "live_stream_session_start",
            sessionGeneration,
            fields = "\"agenda\":\"PROFILE\",\"perfil\":\"${perfil.wire}\"," +
                "\"rota\":\"${if (ortDecode != null) "ORT" else "cpp"}\"," +
                "\"rota_ms\":${rota.decodeMsPerWindow},\"origem_rota\":\"${rota.source}\"," +
                "\"chave\":\"${br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.stateLabel(liveStreamLabEnabled)}\""
        )
        liveEvent(
            "live_spool_orphans_removed",
            sessionGeneration,
            fields = "\"origem\":\"sessao\",\"removidos\":${spoolOrfaos.removed.size}," +
                "\"falhas\":${spoolOrfaos.failed.size}"
        )
        val liveJobId = TranscriptionJobResults.ledger.beginJob(
            LiveEventIdentity.runId, activityInstanceId, sessionGeneration
        )
        val liveAttemptKey = TranscriptionJobResults.ledger.beginAttempt(
            liveJobId, sessionGeneration, "live-pcm", LiveEventIdentity.runId, activityInstanceId
        )
        val captureActive = AtomicBoolean(true)
        val sourceEof = AtomicBoolean(false)
        val sourceFailed = AtomicBoolean(false)
        val readerReason = AtomicReference("stopped")
        val captureThread = Thread {
            val buf = ByteArray(8192)
            var carried = -1
            try {
                while (captureActive.get() && liveMicActive) {
                    val n = try {
                        source.read(buf)
                    } catch (t: Throwable) {
                        readerReason.set("source-error")
                        sourceFailed.set(true)
                        break
                    }
                    if (n < 0) {
                        readerReason.set("eof")
                        sourceEof.set(true)
                        break
                    }
                    if (n == 0) {
                        Thread.yield()
                        continue
                    }
                    var data: ByteArray = buf
                    var total: Int = n
                    if (carried >= 0) {
                        val merged = ByteArray(n + 1)
                        merged[0] = carried.toByte()
                        System.arraycopy(buf, 0, merged, 1, n)
                        data = merged
                        total = n + 1
                    }
                    carried = if (total % 2 != 0) data[total - 1].toInt() and 0xFF else -1
                    val even = total - (total % 2)
                    if (even > 0) {
                        val evenBytes = data.copyOf(even)
                        runCatching { sessao.writePcm16(evenBytes) }
                        // ASW7A §2.2/§2.7 — o MESMO PCM da captura alimenta o
                        // segmentador C20-X0 e o WAV incremental da sessão.
                        previewBlocks?.onCapturePcm(evenBytes)
                    }
                }
            } finally {
                runCatching { source.close() }
            }
        }.also { it.start() }

        // ASW4B — LiveWindowDecoder de produção: lê a janela do buffer (com pad
        // digital) e chama a rota ESCOLHIDA (ORT ou whisper.cpp) devolvendo o
        // DecodeOut do contrato (palavras + segmentos com tempo).
        //
        // ASW5B §2.4 — a falha do decode NÃO pode virar "janela vazia aplicada":
        // o decoder publica aqui o FATO da falha (tipo de exceção, fase, rota) e
        // o laço o entrega a `onPassFailed`/`failDrain`, que decidem recuperação
        // (retenta a janela) ou perda. Antes, `Failed` devolvia `LiveWindowDecode()`
        // e a passada avançava a agenda como se o áudio tivesse sido processado —
        // o trecho sumia E a sessão terminava em `ERROR` (ASW5 §1.4).
        val chunkIndexSeq = java.util.concurrent.atomic.AtomicInteger(0)
        val falhaDecode = java.util.concurrent.atomic.AtomicReference<LiveDecodeFailure?>(null)
        val preemptado = java.util.concurrent.atomic.AtomicBoolean(false)
        val rotaDecode = if (ortDecode != null) "ORT" else "cpp"
        val decodificador = LiveWindowDecoder { wsSample, weSample, _level, padSamples ->
            falhaDecode.set(null)
            preemptado.set(false)
            // ASW5E §2.2 — a leitura carrega pedido/entregue/origem/alinhamento;
            // janela parcial ou vazia NÃO vai ao motor: sem retenção honesta, o
            // ORT recebia menos bytes e o erro virava "PCM16 mono incompleto".
            val leitura = sessao.readWindowPcmDetailed(wsSample, weSample, padSamples)
            val pcmBytes = leitura.bytes
            if (!br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.usable(leitura)) {
                val msg = br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.failureMessage(leitura)
                falhaDecode.set(
                    LiveDecodeFailure(
                        exceptionType = "PcmWindowUnavailable",
                        phase = LiveDecodePhase.PCM,
                        route = rotaDecode,
                        message = msg,
                        windowStartSample = wsSample,
                        windowEndSample = weSample,
                        padSamples = padSamples,
                        recoverable = true,
                    ).withPcmRead(leitura)
                )
                return@LiveWindowDecoder LiveWindowDecode(pcmRead = leitura)
            }
            val result: LiveChunkResult = if (ortDecode != null) {
                val cancelar = {
                    val p = sessao.isStopRequested() &&
                        (liveStopFoiCancelamento || sessao.shouldPreempt(SystemClock.elapsedRealtime()))
                    // Preempção cooperativa (orçamento de 250 ms do clique estourado).
                    if (p && !liveStopFoiCancelamento) preemptado.set(true)
                    p
                }
                runCatching { ortDecode(pcmBytes, cancelar) }
                    .getOrElse { t ->
                        falhaDecode.set(
                            LiveDecodeFailure(
                                exceptionType = t::class.java.simpleName,
                                phase = LiveDecodePhase.infer(t),
                                route = rotaDecode,
                                message = t.message ?: "",
                                windowStartSample = wsSample,
                                windowEndSample = weSample,
                                padSamples = padSamples,
                            ).withPcmRead(leitura)
                        )
                        LiveChunkResult.Failed(t.message ?: "erro no ORT")
                    }
            } else {
                val chunk = LivePcmPipeline.Chunk(
                    index = chunkIndexSeq.getAndIncrement(),
                    pcm = pcmBytes,
                    uniqueStartSample = wsSample,
                    uniqueEndSample = weSample,
                )
                transcribeLiveChunk(chunk, liveSettings, sessionGeneration, tokenReserva)
            }
            when (result) {
                is LiveChunkResult.Success -> {
                    val words = result.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    LiveWindowDecode(
                        words = words,
                        segments = result.segments.map {
                            SegmentTime(it.text, it.t0Ms.toDouble(), it.t1Ms.toDouble())
                        },
                        wordTimes = emptyList(),
                        telemetry = result.telemetry,
                        pcmRead = leitura,
                    )
                }
                is LiveChunkResult.NoSpeech -> LiveWindowDecode(
                    telemetry = result.telemetry, pcmRead = leitura,
                )
                is LiveChunkResult.Cancelled -> {
                    if (!preemptado.get()) {
                        falhaDecode.set(
                            LiveDecodeFailure(
                                exceptionType = "LiveChunkResult.Cancelled",
                                phase = LiveDecodePhase.DECODER,
                                route = rotaDecode,
                                message = result.reason,
                                windowStartSample = wsSample,
                                windowEndSample = weSample,
                                padSamples = padSamples,
                                recoverable = true,
                            ).withPcmRead(leitura)
                        )
                    }
                    LiveWindowDecode(pcmRead = leitura)
                }
                is LiveChunkResult.Failed -> {
                    if (falhaDecode.get() == null) {
                        falhaDecode.set(
                            LiveDecodeFailure(
                                exceptionType = "LiveChunkResult.Failed",
                                phase = LiveDecodePhase.infer(result.reason),
                                route = rotaDecode,
                                message = result.reason,
                                windowStartSample = wsSample,
                                windowEndSample = weSample,
                                padSamples = padSamples,
                            ).withPcmRead(leitura)
                        )
                    }
                    LiveWindowDecode(pcmRead = leitura)
                }
            }
        }

        /** ASW5B §2.4/§2.7 — a falha vai para o recibo e para o log do laboratório. */
        fun registrarFalha(f: LiveDecodeFailure) {
            liveEvent(
                "live_stream_decode_failure",
                sessionGeneration,
                fields = f.toJson().toString()
            )
        }

        /** ASW5B §2.7 — recibo por passada (texto bruto, segmentos, janela, custo, cadência). */
        fun registrarReciboPassada(trace: LiveStreamTrace) {
            liveEvent(
                "live_stream_pass_receipt",
                sessionGeneration,
                trace.passIndex,
                fields = trace.toJson().toString()
            )
        }

        /** ASW5B §2.4 — log de falhas como JSON (vai no recibo do terminal). */
        fun falhasJson(s: LiveStreamSession): String =
            s.decodeFailures().joinToString(",", "[", "]") { it.toJson().toString() }

        var eofDrained = false
        var previewBlocksStopped = false
        var previewBlocksEndSample = 0L
        val previewBlocksOpenFailed = previewBlocksMode && previewBlocks == null

        // ASW7A2 §2.3 — guarda de atraso (alterna bloco e prévia; limita o
        // turno em rota forçada) e métricas para o recibo.
        val previewLagGuard = PreviewBlockLagGuard()
        var previewBlocksEngine: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview? = null

        var previewOrchestrator: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator? = null
        try {
            if (previewBlocks != null) {
                val pb = previewBlocks
                val blockEngine = object : br.gov.sp.pcsp.launcher.livestream.PreviewBlockEngine {
                    override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val upTo = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (upTo == rec.weSample) rec.padSamples else 0L
                        return if (ortBlockDecode != null) {
                            decodeBlockOrt(sessao, rec, ortBlockDecode, from, upTo, pad)
                        } else {
                            decodeBlockViaCpp(sessao, rec, liveSettings, sessionGeneration, tokenReserva, from, upTo, pad)
                        }
                    }

                    override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val to = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (to == rec.weSample) rec.padSamples else 0L
                        val t0 = SystemClock.elapsedRealtime()
                        val pcm = pb.readSessionAudioPcm(from, to, pad)
                        return when {
                            pcm == null -> PreviewBlockDecode(
                                PreviewBlockDecodeKind.IO_FAILED,
                                error = "PCM da sessão indisponível [$from,$to)",
                                route = "wav-sessao",
                            )
                            ortBlockDecode != null -> decodeOrtPcm(pcm, ortBlockDecode, t0, "ORT/sessao-wav")
                            else -> decodeCppPcm(pcm, rec.index, liveSettings, sessionGeneration, tokenReserva, t0)
                        }
                    }
                }
                // ASW7E3 §2.1 — prévia própria do Streaming emulado: janela do
                // bloco aberto, sem confirmação; captura/leitura/Parar/governador
                // continuam no LiveStreamSession abaixo.
                val previewEngine = br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview(
                    session = pb,
                    capture = sessao,
                    cadenceStepMs = { sessao.previewStepMs() },
                    clockMs = { SystemClock.elapsedRealtime() },
                )
                previewBlocksEngine = previewEngine
                val hooks = object : br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator.Hooks() {
                    override fun onPreviewRequested(plan: LivePassPlan) {
                        liveEvent(
                            "live_stream_pass_request",
                            sessionGeneration,
                            plan.passIndex,
                            fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}"
                        )
                    }

                    override fun onPreviewFailure(failure: LiveDecodeFailure) {
                        registrarFalha(failure)
                    }

                    override fun onPreviewTrace(trace: LiveStreamTrace) {
                        registrarReciboPassada(trace)
                    }

                    override fun onPreviewOutcome(
                        plan: LivePassPlan,
                        outcome: br.gov.sp.pcsp.launcher.livestream.LivePassOutcome?,
                    ) {
                        if (outcome?.applied == true) {
                            liveDecodeWindowsCount += 1
                            liveEvent(
                                "live_stream_pass",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\",\"k_commit\":${outcome.result?.kCommit ?: 0}," +
                                    "\"forced\":${outcome.result?.forced ?: false}," +
                                    "\"partial\":${outcome.result?.partial ?: false}," +
                                    "\"committed_chars\":0," +
                                    "\"provisional_chars\":${outcome.previewHypothesis.length}," +
                                    "\"preview_aceita\":${outcome.previewAccepted}," +
                                    "\"preview_motivo\":\"${jsonEscape(outcome.previewReason ?: "")}\"," +
                                    "\"preview_hipotese_chars\":${outcome.previewHypothesis.length}," +
                                    "\"reused_inflight\":${outcome.reusedInflight}"
                            )
                        } else if (outcome?.previewAccepted == false) {
                            // ASW7E3 §2.1 — passada ruim manteve a hipótese anterior e
                            // fica registrada no recibo (não apaga a tela).
                            liveEvent(
                                "live_preview_pass_ruim",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\"," +
                                    "\"motivo\":\"${jsonEscape(outcome.previewReason ?: "")}\"," +
                                    "\"hipotese_chars\":${outcome.previewHypothesis.length}"
                            )
                        }
                    }

                    override fun onBlockStart(rec: PreviewBlockRecord, from: Long, upTo: Long, estimateMs: Double) {
                        livePreviewBlocksInFlightEstimateMs = estimateMs
                        livePreviewBlocksInFlightStartedAtMs = SystemClock.elapsedRealtime()
                    }

                    override fun onBlockEnd() {
                        livePreviewBlocksInFlightStartedAtMs = 0L
                        livePreviewBlocksInFlightEstimateMs = 0.0
                    }

                    override fun onBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long,
                        upTo: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        gate: PreviewBlockGateOutcome?,
                        wallMs: Long,
                    ) {
                        val gateLabel = when (gate) {
                            is PreviewBlockGateOutcome.Speech -> "Speech"
                            is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                            is PreviewBlockGateOutcome.Failure -> "Failure"
                            null -> "-"
                        }
                        liveEvent(
                            "live_preview_block",
                            sessionGeneration,
                            rec.index,
                            fields = "\"ws\":${from / 16},\"we\":${upTo / 16}," +
                                "\"bloco_ws\":${rec.wsSample / 16},\"bloco_we\":${rec.weSample / 16}," +
                                "\"fatiado\":${upTo < rec.weSample}," +
                                "\"close\":\"${rec.close.name}\",\"state\":\"${after.state.name}\"," +
                                "\"attempts\":${after.attempts},\"decode_s\":${after.decodeS}," +
                                "\"wall_ms\":$wallMs,\"route\":\"${decode.route ?: "-"}\"," +
                                "\"gate\":\"$gateLabel\"," +
                                "\"loop_abortado\":${after.loopAborted},\"truncado\":${after.truncado}," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                    }

                    override fun onConclusionBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long,
                        to: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        wallMs: Long,
                    ) {
                        liveEvent(
                            "live_preview_block_conclusao",
                            sessionGeneration,
                            rec.index,
                            fields = "\"ws\":${from / 16},\"we\":${to / 16}," +
                                "\"state\":\"${after.state.name}\",\"decode_s\":${after.decodeS}," +
                                "\"route\":\"${decode.route ?: "-"}\"," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                    }

                    override fun onPublishBlocksText() {
                        publishPreviewBlocksText(sessionGeneration, pb, previewEngine)
                    }

                    override fun onPublishConclusionText() {
                        publishPreviewBlocksConclusion(sessionGeneration, pb, previewEngine)
                    }
                }
                val orchestrator = br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator(
                    session = pb,
                    preview = previewEngine,
                    blockEngine = blockEngine,
                    previewDecoder = { plan, _ ->
                        val decode = decodificador.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
                        val falha = falhaDecode.getAndSet(null)
                        val preempt = preemptado.getAndSet(false)
                        br.gov.sp.pcsp.launcher.livestream.PreviewPassDecode(
                            decode = decode,
                            failure = falha,
                            preempted = preempt,
                        )
                    },
                    clockMs = { SystemClock.elapsedRealtime() },
                    hooks = hooks,
                    sourceEof = { sourceEof.get() },
                    sourceFailed = { sourceFailed.get() },
                    isUserCancelled = { liveStopFoiCancelamento },
                    isScreenExit = { isDestroyed || isFinishing || Thread.currentThread().isInterrupted },
                    stopEndSample = { livePreviewBlocksStopEndSample.takeIf { it >= 0L } },
                    stopRemainingMs = { livePreviewBlocksStopRemainingMs },
                    startupError = blockDecoderError,
                    lagGuard = previewLagGuard,
                )
                previewOrchestrator = orchestrator
                orchestrator.runLoop()
                previewBlocksStopped = orchestrator.stopped
                previewBlocksEndSample = orchestrator.endSample
            } else if (previewBlocksMode && previewBlocksOpenFailed) {
                // O modo foi pedido mas a sessão de blocos não abriu: sem fallback
                // silencioso para a prévia antiga; terminal honesto/erro.
                previewBlocksStopped = true
                previewBlocksEndSample = sessao.capturedSamples()
                sessao.cancel()
            } else {
                // Modo desmarcado: o caminho ao vivo anterior permanece o mesmo.
                while (!sessao.isFinalized()) {
                    if (sourceFailed.get() && !sessao.isStopRequested()) {
                        sessao.noteSourceFailure()
                        sessao.requestStop(SystemClock.elapsedRealtime())
                    }
                    val plan = sessao.onTick()
                    if (plan != null) {
                        // ASW5 — início da passada (antes do decode).
                        liveEvent(
                            "live_stream_pass_request",
                            sessionGeneration,
                            plan.passIndex,
                            fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}"
                        )
                        val tracesAntes = sessao.traces.size
                        val decodeStart = SystemClock.elapsedRealtime()
                        val decode = decodificador.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
                        val falha = falhaDecode.getAndSet(null)
                        val outcome = if (falha != null) {
                            registrarFalha(falha)
                            sessao.onPassFailed(plan, falha)
                        } else {
                            sessao.onPassCompleted(
                                plan, decode,
                                preempted = preemptado.getAndSet(false),
                                decodeStartedAtMs = decodeStart,
                            )
                        }
                        for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                        if (outcome?.applied == true) {
                            liveDecodeWindowsCount += 1
                            publishLiveStreamText(sessionGeneration, sessao)
                            liveEvent(
                                "live_stream_pass",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\",\"k_commit\":${outcome.result?.kCommit ?: 0}," +
                                    "\"forced\":${outcome.result?.forced ?: false}," +
                                    "\"partial\":${outcome.result?.partial ?: false}," +
                                    "\"committed_chars\":${sessao.committedText().length}," +
                                    "\"provisional_chars\":${sessao.provisionalText().length}," +
                                    "\"reused_inflight\":${outcome.reusedInflight}"
                            )
                        }
                        continue
                    }
                    if (sessao.isStopRequested() && sessao.isFinalApplied()) break
                    if (sourceEof.get() && !sessao.isStopRequested() && !eofDrained) {
                        eofDrained = true
                        sessao.beginEofDrain()
                        var guard = 0
                        // ASW5I — um clique em Parar durante o dreno preempta o dreno:
                        // o bloco em voo conclui, e o laço externo agenda a FINAL_STOP.
                        while (guard++ < 2000 && !sessao.isStopRequested()) {
                            val dp = sessao.nextDrainPlan() ?: break
                            val tracesAntes = sessao.traces.size
                            val decodeStart = SystemClock.elapsedRealtime()
                            val decode = decodificador.decode(dp.wsSample, dp.weSample, dp.level, dp.padSamples)
                            val falha = falhaDecode.getAndSet(null)
                            if (falha != null) {
                                registrarFalha(falha)
                                sessao.failDrain(dp, falha)
                            } else {
                                sessao.completeDrain(dp, decode, decodeStartedAtMs = decodeStart)
                            }
                            for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                            publishLiveStreamText(sessionGeneration, sessao)
                        }
                        if (sessao.isStopRequested() && !sessao.isFinalApplied()) continue
                        break
                    }
                    Thread.sleep(50)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "ASW4B: sessão ao vivo falhou", t)
            sessao.noteSourceFailure()
        } finally {
            captureActive.set(false)
            runCatching { captureThread.join(1500) }
        }

        try {
        val receipt = sessao.finalize()
        val terminalPrevioContrato = sessao.terminalOrNull() ?: JobTerminalState.ERROR
        val terminal: JobTerminalState
        val textoFinal: String
        val previewBlocksConclusaoPendente: Boolean
        if (previewBlocks != null) {
            // ASW7A §2.6 + ASW7A2 §2.4 — o terminal e o texto do modo prévia são
            // os da TRILHA FINAL (blocos); o contrato ASW-LA2 é só a prévia
            // visual e não exporta nada. Cancelamento explícito vence.
            if (!previewBlocksStopped) previewBlocks.markCancelled()
            if (previewBlocksEndSample <= 0L) previewBlocksEndSample = sessao.capturedSamples()
            // ASW7E §2.1 — a sessão (áudio + thread da porta) fica viva durante a
            // conclusão (T2): blocos `CONCLUDING` ainda esperam a porta. O close
            // é no finally, depois do `preview_final_completo`.
            val end = previewBlocksEndSample
            terminal = previewBlocks.terminal(end)
            textoFinal = previewBlocks.exportText(end)
            previewBlocksConclusaoPendente = previewBlocks.conclusionPending()
            liveStreamFinalText = textoFinal
            if (previewBlocksConclusaoPendente) {
                // T1 com pendências/fatias: texto final marcado + prévia
                // restante + aviso "texto final em conclusão".
                previewBlocksEngine?.let {
                    publishPreviewBlocksConclusion(sessionGeneration, previewBlocks, it)
                }
            } else {
                publishPreviewBlocksTerminal(sessionGeneration, textoFinal)
            }
        } else {
            terminal = terminalPrevioContrato
            textoFinal = if (terminal == JobTerminalState.CANCELLED) sessao.committedText() else sessao.finalText()
            previewBlocksConclusaoPendente = false
            liveStreamFinalText = textoFinal
            publishLiveStreamText(sessionGeneration, sessao)
        }
        if (liveAttemptKey != null && textoFinal.isNotBlank()) {
            runCatching { TranscriptionJobResults.ledger.appendSegment(liveAttemptKey, textoFinal) }
        }
        val statusNativo = when (terminal) {
            JobTerminalState.SUCCESS, JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> "ok"
            JobTerminalState.CANCELLED -> "cancelled"
            JobTerminalState.ERROR -> "error"
        }
        val publicado = runCatching {
            TranscriptionJobResults.ledger.publishJob(liveJobId, sessionGeneration, terminal, statusNativo)
        }.getOrNull()
        val statusResumo = when (terminal) {
            JobTerminalState.SUCCESS -> WhisperResumoStatus.CONCLUIDO
            JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> WhisperResumoStatus.PARCIAL
            JobTerminalState.CANCELLED -> WhisperResumoStatus.CANCELADO
            JobTerminalState.ERROR -> WhisperResumoStatus.ERRO
        }
        val capturaMs = sessao.capturedSamples() * 1000L / 16_000L
        mostrarResumo(
            modelo = liveSettings.modelLabel,
            backendLabel = liveSettings.backendLabel,
            hardwareEfetivo = hardwareEfetivoLiveParaCartao(liveSettings.backendLabel, "stop_contrato"),
            concluidos = if (terminal == JobTerminalState.SUCCESS) 1 else 0,
            total = 1,
            duracaoMs = capturaMs.takeIf { it > 0L },
            tempoMs = null,
            statusResumo = statusResumo,
            streaming = true,
            geracao = sessionGeneration,
        )
        liveResumoPublicado = true
        liveRecusaTextoFinal = if (previewBlocks != null) {
            "Streaming emulado — terminal ${terminal.wire} (trilha final em blocos)"
        } else {
            "Ao vivo — terminal ${terminal.wire} (contrato ASW4B)"
        }
        if (previewBlocks != null) {
            val pb = previewBlocks
            val t1Ms = if (livePreviewBlocksStopClickAtMs > 0L) {
                SystemClock.elapsedRealtime() - livePreviewBlocksStopClickAtMs
            } else 0L
            val parcial = pb.track.blocks.count {
                it.state == PreviewBlockState.PARTIAL || it.state == PreviewBlockState.FAILED
            }
            val blocosJson = pb.track.blocks.joinToString(",", "[", "]") { b ->
                "{" +
                    "\"i\":${b.index},\"ws\":${b.wsSample},\"we\":${b.weSample}," +
                    "\"close\":\"${b.close.name}\",\"state\":\"${b.state.name}\"," +
                    "\"attempts\":${b.attempts},\"pad_samples\":${b.padSamples}," +
                    "\"decode_s\":${b.decodeS},\"route\":\"${jsonEscape(b.route ?: "")}\"," +
                    "\"loop_abortado\":${b.loopAborted},\"truncado\":${b.truncado}," +
                    "\"text_chars\":${b.text.length},\"error\":\"${jsonEscape(b.error ?: "")}\"}"
            }
            // ASW7D2 §3.1 — falha do detector nunca descarta fala: o recibo
            // declara a contagem, os trechos (ms) e os motivos; cada trecho já
            // conta como fala e foi decodificado.
            val detectorJson = PreviewDetectorReceipt.fields(pb.detectorFailures())
            // ASW7E §2.1 — tempo/resultado da porta por bloco (bancada e P8).
            val gateJson = pb.gateInfos().joinToString(",", "[", "]") { g ->
                "{" +
                    "\"ws\":${g.wsSample / 16L},\"we\":${g.weSample / 16L}," +
                    "\"outcome\":\"${g.outcome}\",\"ms\":${g.elapsedS * 1000.0}," +
                    "\"reason\":\"${jsonEscape(g.reason ?: "")}\"}"
            }
            // ASW7E3 §2.2 — fecha o encolhimento aberto e publica a medida certa:
            // só mudança de texto visível, intervalo em relógio e em FALA.
            pb.agenda.finishScreen()
            val previaInfos = previewBlocksEngine?.passInfos().orEmpty()
            val previaInfosJson = previaInfos.joinToString(",", "[", "]") { p ->
                "{" +
                    "\"pass\":${p.pass},\"ws\":${p.wsSample / 16},\"we\":${p.weSample / 16}," +
                    "\"bloco_ws\":${p.blockStartSample / 16},\"aceita\":${p.accepted}," +
                    "\"motivo\":\"${jsonEscape(p.reason)}\",\"text_chars\":${p.textChars}," +
                    "\"hipotese_chars\":${p.hypothesisChars},\"decode_s\":${p.decodeS}}"
            }
            val previaAceitas = previaInfos.count { it.accepted }
            // ASW7E4 §2.1 — sonda Silero do bloco aberto: pedidos, tempo de cada
            // um, timeout, confirmação por bloco e passadas barradas pela trava.
            val sondaInfos = pb.previewProbeInfos()
            val sondaJson = sondaInfos.joinToString(",", "[", "]") { s ->
                "{" +
                    "\"sonda\":${s.probe},\"bloco_ws\":${s.blockStartSample / 16L}," +
                    "\"ws\":${s.wsSample / 16L},\"we\":${s.weSample / 16L}," +
                    "\"pedida_ms\":${s.requestedAtMs}," +
                    "\"concluida_ms\":${s.completedAtMs ?: -1L}," +
                    "\"ms\":${s.elapsedS ?: -1.0}," +
                    "\"resultado\":\"${jsonEscape(s.outcome ?: "Pendente")}\"," +
                    "\"motivo\":\"${jsonEscape(s.reason ?: "")}\"," +
                    "\"timeout_ms\":${s.timeoutMs ?: -1L}," +
                    "\"timeout_em_ms\":${s.timeoutAtMs ?: -1L}}"
            }
            val confirmJson = pb.previewConfirmations().joinToString(",", "[", "]") { c ->
                "{" +
                    "\"bloco_ws\":${c.blockStartSample / 16L},\"confirmado_ms\":${c.atMs}," +
                    "\"como\":\"${c.how}\",\"sondas\":${c.probes}," +
                    "\"motivo\":\"${jsonEscape(c.reason ?: "")}\"}"
            }
            liveEvent(
                "live_preview_blocks_terminal",
                sessionGeneration,
                fields = "\"terminal\":\"${terminal.wire}\",\"regra_fala\":\"${pb.rule.name}\"," +
                    "$detectorJson,\"porta\":$gateJson,\"blocos\":${pb.track.blocks.size}," +
                    "\"parciais\":$parcial,\"t1_ms\":$t1Ms," +
                    "\"fase_previa\":\"${terminalPrevioContrato.wire}\"," +
                    "\"fila_max\":${pb.agenda.maxPendingQueue}," +
                    "\"previas_puladas\":${pb.agenda.skippedPreviewCount}," +
                    "\"intervalo_max_tela_ms\":${pb.agenda.maxScreenGapMs}," +
                    "\"intervalo_max_tela_com_fala_ms\":${pb.agenda.maxScreenSpeechGapMs}," +
                    "\"tela_encolheu_n\":${pb.agenda.screenShrinkCount}," +
                    "\"tela_encolhida_ms\":${pb.agenda.screenShrinkTotalMs}," +
                    "\"tela_encolhida_max_ms\":${pb.agenda.screenShrinkMaxMs}," +
                    "\"previa_passadas\":${previaInfos.size}," +
                    "\"previa_aceitas\":$previaAceitas," +
                    "\"previa_ruins\":${previaInfos.size - previaAceitas}," +
                    "\"previa_decode_ms\":${pb.agenda.previewDecodeTotalMs}," +
                    "\"previa_infos\":$previaInfosJson," +
                    "\"previa_sondas\":${sondaInfos.size}," +
                    "\"previa_sonda_falhas\":${sondaInfos.count { it.outcome == "Failure" }}," +
                    "\"previa_sonda_timeouts\":${sondaInfos.count { it.timeoutMs != null }}," +
                    "\"previa_sonda_infos\":$sondaJson," +
                    "\"previa_confirmacoes\":$confirmJson," +
                    "\"previa_passadas_evitadas\":${previewBlocksEngine?.avoidedPassCount() ?: 0}," +
                    "\"overlap_decodes\":${pb.agenda.overlapDetected}," +
                    "\"audio_error\":\"${jsonEscape(pb.audioErrorOrNull ?: "")}\"," +
                    "\"texto_chars\":${textoFinal.length}," +
                    "\"stop_plan_split\":${pb.stopPlan?.split ?: false}," +
                    "\"conclusao_pendente\":$previewBlocksConclusaoPendente," +
                    "\"abertos_t1\":${pb.track.unresolvedCount()}," +
                    "\"guarda_atraso_episodios\":${previewLagGuard.lagEpisodes}," +
                    "\"atraso_max_ms\":${previewLagGuard.maxObservedLagMs}," +
                    "\"previas_por_alternancia\":${previewLagGuard.previewTurnsByGuard}," +
                    "\"turnos_fatiados\":${previewLagGuard.slicedBlockTurns}," +
                    "\"blocos_detalhe\":$blocosJson"
            )
        }
        // ASW5 — telemetria do recibo por passada (cadência/térmica/Parar).
        // O evento é aditivo: não muda decisão, texto, terminal nem UI.
        val cadenciaJson = sessao.cadence.entries.joinToString(",", "[", "]") { e ->
            val o = org.json.JSONObject()
            o.put("pass", e.passIndex)
            o.put("profile", e.profile)
            o.put("step_ms", e.stepMs)
            o.put("adjusted_by", e.adjustedBy ?: org.json.JSONObject.NULL)
            o.put("reason", e.reason)
            o.put("skin_c", e.skinC ?: org.json.JSONObject.NULL)
            o.put("thermal_status", e.thermalStatus)
            o.put("headroom", e.headroom ?: org.json.JSONObject.NULL)
            o.toString()
        }
        // ASW7D2 §3.1 — falhas do detector também no recibo do contrato ao vivo
        // (cada trecho contou como fala e foi decodificado; vazio sem o modo).
        val detectorTerminalJson = PreviewDetectorReceipt.fields(
            previewBlocks?.detectorFailures() ?: emptyList()
        )
        liveEvent(
            "live_stream_terminal",
            sessionGeneration,
            fields = "\"terminal\":\"${terminal.wire}\",\"terminal_count\":${receipt.terminalCount}," +
                "$detectorTerminalJson," +
                "\"streaming_emulado_pedido\":$streamingEmuladoPedido," +
                "\"streaming_emulado_liberado\":$streamingEmuladoLiberado," +
                "\"streaming_emulado_bloqueado_pela_rota\":$streamingEmuladoBloqueadoPelaRota," +
                "\"streaming_emulado_motivo\":\"${jsonEscape(streamingEmuladoMotivo)}\"," +
                "\"committed_words\":${receipt.committedWords},\"forced_words\":${receipt.forcedWords}," +
                "\"unresolved\":${receipt.unresolvedDropped},\"loop_held\":${receipt.loopHeld}," +
                "\"presence_held\":${receipt.presenceHeld},\"ceiling_separated\":${receipt.ceilingSeparated}," +
                "\"closure_tail\":${receipt.closureTail},\"coverage_gaps\":${receipt.coverageGap}," +
                "\"lost_samples\":${receipt.lostSamples},\"inflight_at_click\":${receipt.inflightAtClick}," +
                "\"inflight_reused\":${receipt.inflightReused},\"inflight_reason\":\"${receipt.inflightReason}\"," +
                "\"click_wait_ms\":${receipt.clickWaitMs}," +
                "\"click_wait_real_ms\":${receipt.clickWaitRealMs ?: -1L}," +
                "\"final_reason\":\"${receipt.finalPassReason}\"," +
                "\"pad_ms\":${receipt.finalPassPadMs},\"final_pass_seq\":${receipt.finalPassSeq}," +
                "\"final_prefix_cut\":${receipt.finalCommittedPrefixCut}," +
                "\"final_prefix_reemit_dropped\":${receipt.finalPrefixReemitDropped}," +
                "\"stop_final_ok\":${receipt.stopFinalReasonOk}," +
                "\"final_audio_end_s\":${receipt.finalAudioEndSample / 16000.0}," +
                "\"final_window_end_s\":${receipt.finalWindowEndSampleExact / 16000.0}," +
                "\"discarded_over_silence\":${receipt.discardedOverSilence}," +
                "\"loop_legit_repeated\":${receipt.loopLegitRepeated}," +
                "\"provisional_at_export_empty\":${receipt.provisionalAtExport.isEmpty()}," +
                "\"click_to_terminal_s\":${receipt.clickToTerminalS}," +
                "\"ledger_publicado\":${publicado != null},\"audit_vazio\":${publicado?.audit()?.isEmpty() ?: false}," +
                "\"wer_elegivel\":${publicado?.werEligible ?: false},\"chars\":${textoFinal.length}," +
                "\"cadence\":$cadenciaJson,\"reader\":\"${readerReason.get()}\"," +
                // ASW5B §2.4 — falhas de decode por tipo/fase/rota e o que restou
                // sem cobertura (a única causa honesta de ERROR por falha).
                "\"decode_failures\":${sessao.decodeFailureCount()}," +
                "\"decode_failed_samples\":${sessao.decodeFailedSamples()}," +
                "\"uncovered_samples\":${sessao.uncoveredSamples()}," +
                "\"preemptions\":${sessao.preemptionCount()}," +
                "\"decode_failure_log\":${falhasJson(sessao)}"
        )
        val summary = LiveTerminalSummary(
            cancelled = terminal == JobTerminalState.CANCELLED,
            durationMs = SystemClock.elapsedRealtime() - jobStartedAtMs,
            capturedSamples = sessao.capturedSamples(),
            processedSamples = sessao.traces.sumOf { it.weSample - it.wsSample },
            okSamples = sessao.traces.sumOf { it.weSample - it.wsSample },
            silenceSamples = 0L,
            failedSamples = if (sessao.decodeFailureCount() > 0) 1L else 0L,
            cancelledSamples = 0L,
            lostSamples = sessao.buffer.lostSamples() + sessao.uncoveredSamples(),
            lateLostSamples = 0L,
            oddBytesDropped = 0L,
            sourceFailure = if (sessao.isSourceFailed()) "falha na fonte" else null,
            storageFailure = null,
            sourceStalled = false,
            readerReason = readerReason.get() ?: "",
            uniqueSamples = 0L,
            contextualSamples = 0L,
            successChunks = sessao.traces.size,
            noSpeechChunks = 0,
            failedChunks = sessao.decodeFailureCount(),
            cancelledChunks = 0,
            digitalZeroSkippedChunks = 0,
            lastError = null,
            effective = liveSettings.describe(),
            listenerErrors = 0,
            identity = terminalEmitter.identity.shortForm,
            silenceSkippedSamples = 0L,
            planSummary = "buffer rolante ASW4B (${sessao.traces.size} passadas)",
        )
        val outcome = when (terminal) {
            JobTerminalState.SUCCESS -> LiveJobOutcome.SUCCESS
            JobTerminalState.PARTIAL -> LiveJobOutcome.PARTIAL
            JobTerminalState.NO_SPEECH -> LiveJobOutcome.NO_SPEECH
            JobTerminalState.CANCELLED -> LiveJobOutcome.CANCELLED
            JobTerminalState.ERROR -> LiveJobOutcome.ERROR
        }
        terminalEmitter.emit(
            outcome = outcome,
            reason = "terminal do contrato: ${terminal.wire}",
            phase = LiveJobPhase.TEARDOWN,
            durationMs = SystemClock.elapsedRealtime() - jobStartedAtMs,
            decodeWindows = sessao.traces.size,
            decodeWallMs = 0L,
            summary = summary,
            extraFields = "\"terminal_contrato\":\"${terminal.wire}\",\"coverage_gaps\":${receipt.coverageGap}," +
                "\"rota\":\"${if (ortDecode != null) "ORT" else "cpp"}\"",
        )
        // ASW7A2 §2.4 — conclusão depois do terminal (T2): pendentes e fatias
        // marcadas são decodificados do WAV da sessão, substituindo as marcas
        // no texto final; evento ÚNICO `preview_final_completo` com o terminal
        // real. Cancelamento/saída da tela/erro interrompem com terminal honesto.
        if (previewBlocks != null) {
            val pb = previewBlocks
            val end = previewBlocksEndSample
            var concluidos = 0
            var interrupcao: String? = null
            var conclusaoErro: String? = null
            if (pb.conclusionPending()) {
                val conclusion = previewOrchestrator?.runConclusion()
                    ?: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator.ConclusionResult(
                        0, null, null,
                    )
                concluidos = conclusion.decodes
                interrupcao = conclusion.interruption
                conclusaoErro = conclusion.error
            }
            if (pb.conclusionPending()) {
                val motivo = interrupcao ?: conclusaoErro ?: "conclusão interrompida"
                pb.abortConclusion(motivo, cancelled = interrupcao != null || conclusaoErro == null)
            }
            val terminalReal = pb.terminal(end)
            val textoReal = pb.exportText(end)
            liveStreamFinalText = textoReal
            val t2Ms = if (livePreviewBlocksStopClickAtMs > 0L) {
                SystemClock.elapsedRealtime() - livePreviewBlocksStopClickAtMs
            } else 0L
            publishPreviewBlocksTerminal(sessionGeneration, textoReal)
            runOnUiThread {
                if (!isDestroyed && status.text?.toString() == PreviewModeDisplay.CONCLUSION_NOTICE) {
                    status.text = "texto final concluído"
                }
            }
            if (pb.track.takeFinalComplete()) {
                liveEvent(
                    "preview_final_completo",
                    sessionGeneration,
                    fields = "\"terminal_real\":\"${terminalReal.wire}\",\"texto_chars\":${textoReal.length}," +
                        "\"t2_ms\":$t2Ms,\"conclusao_decodes\":$concluidos," +
                        "\"interrompido\":\"${jsonEscape(interrupcao ?: "")}\"," +
                        "\"erro_conclusao\":\"${jsonEscape(conclusaoErro ?: "")}\"," +
                        "\"terminal_t1\":\"${terminal.wire}\",\"conclusao_pendente_t1\":$previewBlocksConclusaoPendente"
                )
            }
        }
        } finally {
            runCatching { previewBlocks?.close() }
            liveStreamSessionGate.release()
        }
    }

    /**
     * Custo da rota para o governador.
     *
     * ASW5C §2.2 — o benchmark persistido continua mandando quando existe; sem
     * ele, vale o **custo de referência versionado** por rota/modelo
     * ([LiveRouteReferenceCost]) em vez do `0 ms` ("sem benchmark") que deixava
     * todo perfil disponível. A rota principal é `v3Turbo` + NPU W8A16 (1 131 ms
     * em 12 s, máximo da ASW3B); `NAO_MEDIDO` fica declarado na origem.
     */
    private fun caminhoNovoCustoRota(
        perfil: br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile,
        modelLabel: String? = null,
        hardware: String? = null,
    ): LiveRouteCost {
        val benchmark = runCatching {
            val store = LocalAsrHost.benchmarkStore(this)
            val stored = store.loadStreaming()
            val pontos = stored?.pointsByModel()?.values?.flatten()
                ?.filter { it.valid && it.finishMs > 0.0 } ?: emptyList()
            val melhor = pontos.minByOrNull { it.finishMs }
            if (melhor == null) null to null
            else melhor.finishMs.toLong() to "${melhor.modelId} (${perfil.wire})"
        }.getOrNull()
        return br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost.resolve(
            modelLabel = modelLabel,
            hardware = hardware,
            benchmarkMs = benchmark?.first,
            benchmarkSource = benchmark?.second,
        )
    }

    /**
     * ASW7A §2.3 + ASW7A2 §2.3 — decode de UM bloco (ou fatia de turno) da
     * trilha final pelo caminho de arquivo do ORT (`aoVivo=false`: sem teto de
     * 7,5 tok/s e sem guarda de loop), lendo `[fromSample, toSample)` do
     * buffer do contrato. Erro de leitura/escrita de arquivo é `IO_FAILED` (a
     * trilha retenta UMA vez); demais falhas são `FAILED`; loop/truncamento
     * vêm da telemetria.
     */
    private fun decodeBlockOrt(
        sessao: LiveStreamSession,
        block: PreviewBlockRecord,
        decoder: (ByteArray, () -> Boolean) -> LiveChunkResult,
        fromSample: Long = block.decodedUntilSample,
        toSample: Long = block.inFlightEndSample.takeIf { it > fromSample && it <= block.weSample }
            ?: block.weSample,
        padSamples: Long = if (toSample == block.weSample) block.padSamples else 0L,
    ): PreviewBlockDecode {
        val t0 = SystemClock.elapsedRealtime()
        val pcm = try {
            readBlockPcm(sessao, fromSample, toSample, padSamples, block.index)
        } catch (io: java.io.IOException) {
            return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = "ORT/arquivo",
            )
        }
        return decodeOrtPcm(pcm, decoder, t0, "ORT/arquivo")
    }

    /** Núcleo do decode ORT de arquivo (PCM já lido). */
    private fun decodeOrtPcm(
        pcm: ByteArray,
        decoder: (ByteArray, () -> Boolean) -> LiveChunkResult,
        t0: Long,
        route: String,
    ): PreviewBlockDecode {
        return try {
            when (val r = decoder(pcm) { false }) {
                is LiveChunkResult.Success -> {
                    val s = (SystemClock.elapsedRealtime() - t0) / 1000.0
                    if (r.text.isBlank()) {
                        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = route)
                    } else {
                        PreviewBlockDecode(
                            PreviewBlockDecodeKind.SUCCESS, r.text.trim(),
                            loopAborted = r.telemetry?.loopAbortado ?: false,
                            truncated = r.telemetry?.truncado ?: false,
                            decodeS = s, route = route,
                        )
                    }
                }
                is LiveChunkResult.NoSpeech -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.NO_SPEECH,
                    decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = route,
                )
                is LiveChunkResult.Failed -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.FAILED, error = r.reason,
                    decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = route,
                )
                is LiveChunkResult.Cancelled -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.CANCELLED, error = r.reason,
                    decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = route,
                )
            }
        } catch (io: java.io.IOException) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = route,
            )
        } catch (t: Throwable) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.FAILED, error = "${t.javaClass.simpleName}: ${t.message}",
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = route,
            )
        }
    }

    /**
     * ASW7A §2.3 + ASW7A2 §2.3 — decode de UM bloco/fatia pelo whisper.cpp:
     * equivalente de arquivo declarado = `WhisperSessionController
     * .transcribeAndStatus` sobre o WAV do bloco, com o MESMO modelo/backend/
     * flash-attention/parâmetros da sessão. Sem fallback de rota.
     */
    private fun decodeBlockViaCpp(
        sessao: LiveStreamSession,
        block: PreviewBlockRecord,
        liveSettings: LiveJobSettings,
        generation: Long,
        tokenReserva: Long,
        fromSample: Long = block.decodedUntilSample,
        toSample: Long = block.inFlightEndSample.takeIf { it > fromSample && it <= block.weSample }
            ?: block.weSample,
        padSamples: Long = if (toSample == block.weSample) block.padSamples else 0L,
    ): PreviewBlockDecode {
        val t0 = SystemClock.elapsedRealtime()
        val pcm = try {
            readBlockPcm(sessao, fromSample, toSample, padSamples, block.index)
        } catch (io: java.io.IOException) {
            return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = "cpp/arquivo",
            )
        }
        return decodeCppPcm(pcm, block.index, liveSettings, generation, tokenReserva, t0)
    }

    /** Núcleo do decode whisper.cpp de arquivo (PCM já lido). */
    private fun decodeCppPcm(
        pcm: ByteArray,
        blockIndex: Int,
        liveSettings: LiveJobSettings,
        generation: Long,
        tokenReserva: Long,
        t0: Long,
    ): PreviewBlockDecode {
        var wav: File? = null
        return try {
            val f = File(cacheDir, "asw7ab-block-${generation}-${blockIndex}-${System.nanoTime()}.wav")
            wav = f
            writeWavFile(f, pcm, 16_000)
            val (rawText, rawStatus) = synchronized(modelLoadLock) {
                runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, tokenReserva) }
                whisperSession.transcribeAndStatus(
                    generation, f.absolutePath, liveSettings.language, liveSettings.beamSize,
                    liveSettings.bestOf, liveSettings.wordTimestamps, liveSettings.vadFilter,
                    liveSettings.vadModelPath,
                    object : WhisperNative.Callback {
                        override fun onSegment(text: String, startMs: Long, endMs: Long) {}
                        override fun onProgress(progress: Int) {}
                        override fun onNativeLog(line: String) {}
                    },
                )
            }
            val s = (SystemClock.elapsedRealtime() - t0) / 1000.0
            when (val parsed = WhisperResultParser.parse(rawText, rawStatus)) {
                is WhisperTranscriptResult.Success ->
                    if (parsed.text.isBlank()) {
                        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = "cpp/arquivo")
                    } else {
                        PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, parsed.text.trim(), decodeS = s, route = "cpp/arquivo")
                    }
                WhisperTranscriptResult.NoSpeech ->
                    PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = "cpp/arquivo")
                is WhisperTranscriptResult.Cancelled ->
                    PreviewBlockDecode(PreviewBlockDecodeKind.CANCELLED, error = parsed.message, decodeS = s, route = "cpp/arquivo")
                is WhisperTranscriptResult.Error ->
                    PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, error = parsed.message, decodeS = s, route = "cpp/arquivo")
            }
        } catch (io: java.io.IOException) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = "cpp/arquivo",
            )
        } catch (t: Throwable) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.FAILED, error = "${t.javaClass.simpleName}: ${t.message}",
                decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0, route = "cpp/arquivo",
            )
        } finally {
            wav?.let { runCatching { it.delete() } }
        }
    }

    /** ASW7A2 §2.3 — PCM exato da fatia `[from, to)` + pad só quando fecha em `we`. */
    private fun readBlockPcm(
        sessao: LiveStreamSession,
        fromSample: Long,
        toSample: Long,
        padSamples: Long,
        blockIndex: Int = -1,
    ): ByteArray {
        // ASW7D §4.2 — seam de falha de I/O SÓ do bloco (lab): a falha é
        // injetada antes de ler o buffer/spool da fonte, que fica intacto.
        if (blockIndex >= 0 && WhisperLabSeams.falhaLeituraBloco(blockIndex)) {
            throw java.io.IOException("falha de I/O injetada no bloco $blockIndex (lab)")
        }
        val leitura = sessao.readWindowPcmDetailed(fromSample, toSample, padSamples)
        if (!br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.usable(leitura)) {
            throw java.io.IOException(
                "PCM do bloco indisponível: " +
                    br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.failureMessage(leitura)
            )
        }
        return leitura.bytes
    }

    /**
     * ASW7E3 §2.4 — publica na tela a TELA do modo prévia por estado de bloco:
     * texto final dos blocos resolvidos + última hipótese dos blocos fechados
     * que esperam transcrição + hipótese do bloco aberto (sem contagem de
     * palavras). A hipótese é do [PreviewBlockOpenPreview]; a prévia nunca é
     * exportada (o export usa só [PreviewBlockFinalTrack.exportText]).
     * Se o usuário editou a tela, não substitui automaticamente; avisa uma vez.
     */
    private fun publishPreviewBlocksText(
        gen: Long,
        pb: PreviewBlockSession,
        engine: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview,
    ) {
        val composed = engine.composeDisplay()
        runOnUiThread {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@runOnUiThread
            val tv = liveTranscriptText
            val current = tv.text?.toString().orEmpty()
            val last = liveLastPublishedText
            if (last != null && current != last) {
                if (!livePreviewBlocksUserEdited) {
                    livePreviewBlocksUserEdited = true
                    Toast.makeText(
                        this,
                        "Texto editado: a tela não será substituída durante a sessão; a transcrição final segue para a exportação.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return@runOnUiThread
            }
            val next = LiveTranscriptRenderer.LiveRenderedTranscript(
                fullText = composed.fullText,
                committedEndOffset = composed.finalEndOffset,
                revisableStartOffset = composed.provisionalStartOffset,
                revisableEndOffset = composed.provisionalEndOffset,
            )
            val ok = applyLivePatch(
                next, forceFullReplace = false,
                styleOnlyChange = LiveTranscriptRenderer.styleChangeOnly(liveLastPreviewStyle, next),
            )
            if (ok) {
                // ASW7E3 §2.2 — só a mudança do TEXTO visível conta na medida.
                val changed = last != composed.fullText
                liveLastPublishedText = composed.fullText
                liveLastPreviewStyle = next
                if (changed) pb.agenda.noteScreenUpdate(composed.fullText)
                runCatching { liveCoveredAudioMs = engine.capturedSamples() / 16L }
            }
        }
    }

    /**
     * ASW7E3 §2.4 — durante a conclusão (T2): texto final com os trechos
     * marcados + hipóteses restantes (composição por BLOCO) e o aviso "texto
     * final em conclusão" no TextView de status existente. A guarda de
     * edição/cópia existente continua valendo: a tela não é substituída sem
     * aviso (o aviso/Toast aparece; o terminal final avisa antes de substituir).
     */
    private fun publishPreviewBlocksConclusion(
        gen: Long,
        pb: PreviewBlockSession,
        engine: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview,
    ) {
        val composed = engine.composeDisplay(inConclusion = true)
        runOnUiThread {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@runOnUiThread
            val tv = liveTranscriptText
            val current = tv.text?.toString().orEmpty()
            val last = liveLastPublishedText
            val edited = livePreviewBlocksUserEdited || (last != null && current != last)
            if (edited) {
                if (!livePreviewBlocksUserEdited) {
                    livePreviewBlocksUserEdited = true
                    Toast.makeText(
                        this,
                        "Texto editado: a conclusão não substitui a tela; o texto final completo segue para a exportação.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } else {
                if (current != composed.fullText) tv.setText(composed.fullText)
                val changed = last != composed.fullText
                liveLastPublishedText = composed.fullText
                if (changed) pb.agenda.noteScreenUpdate(composed.fullText)
            }
            composed.notice?.let { status.text = it }
        }
    }

    /** ASW7A — terminal da trilha final na tela, sem itálico e sem prévia. */
    private fun publishPreviewBlocksTerminal(gen: Long, text: String) {
        runOnUiThread {
            if (isDestroyed || !whisperSession.isCurrent(gen)) return@runOnUiThread
            if (livePreviewBlocksUserEdited) {
                Toast.makeText(
                    this,
                    "A transcrição final substituiu o texto editado (aviso).",
                    Toast.LENGTH_LONG,
                ).show()
            }
            val tv = liveTranscriptText
            if (tv.text?.toString().orEmpty() != text) {
                tv.setText(text)
                if (text.isNotEmpty()) tv.setSelection(text.length)
            }
            liveLastPublishedText = text
            liveLastCommittedEndOffset = text.length
        }
    }

    /** ASW4B — publica COMMITTED + cauda provisória do contrato na tela. */
    private fun publishLiveStreamText(gen: Long, sessao: LiveStreamSession) {
        val texto = sessao.displayText()
        runOnUiThread {
            if (!isDestroyed && whisperSession.isCurrent(gen)) {
                val tv = liveTranscriptText
                if (tv.text.toString() != texto) {
                    tv.setText(texto)
                    if (texto.isNotEmpty()) tv.setSelection(texto.length)
                }
                runCatching { liveCoveredAudioMs = sessao.capturedSamples() / 16L }
            }
        }
    }

    private fun emitLiveEventWithIdentity(name: String, identity: LiveJobIdentity, fields: String) {
        val header = liveStamp.headerFor(identity)
        val extras = fields.removePrefix("{").removeSuffix("}")
        val body = if (extras.isBlank()) "{$header}" else "{$header,$extras}"
        WhisperLabSeams.event(name, body)
    }

    /** R4/C1 (+R7/A2): inferência de UM chunk do job ao vivo — roda na thread do
     * worker do pipeline. Resultado TIPADO: Success(texto), NoSpeech (silêncio
     * legítimo do nativo OU portão de energia só-zero-digital), Failed (status
     * error/perdido, exceção, chunkWav — conta em failedSamples) e Cancelled.
     * TODOS os settings do snapshot vão ao JNI — nada fixado em beam=1/bestOf=1/
     * timestamps=false/vad=false. */
    private fun transcribeLiveChunk(
        chunk: LivePcmPipeline.Chunk,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
    ): LiveChunkResult {
        // R8/D (integridade/cadência): REPARO DEFERIDO — o passe de reparo do
        // chunk ANTERIOR roda AQUI (thread do worker, FORA do lock do pipeline).
        // O deliver roda sob o lock; o reparo de ~5,5 s lá dentro estancava o
        // feed do leitor (d3pre: 4 stalls de 5,4–5,7 s → déficit 13,8 s). Aqui
        // fica serializado com os decodes (mesma thread) — nunca concorrente.
        val repairCommitter = liveTextCommitter
        if (repairCommitter != null && repairCommitter.pendingRepairCount() > 0) {
            runLiveRepairPass(repairCommitter, liveSettings, sessionGeneration, tokenReserva)
            postIfCurrent(sessionGeneration) {
                publishLiveTextNow(sessionGeneration, LiveTextPublication.SOURCE_REPAIR)
            }
        }
        val pcm = chunk.pcm
        if (pcm.size < 2) return LiveChunkResult.NoSpeech("chunk vazio (0 amostras)")
        // R6/D2: medição por janela (clock monotônico) — inclui o portão.
        val t0 = SystemClock.elapsedRealtime()
        // R8/D — clock de INÍCIO do worker para o chunk (chegada real ao decode):
        // contra o clock_enqueue dá a espera de fila/backlog; contra o
        // clock_worker_end (o próprio live_window) dá o decode.
        liveEvent(
            "clock_worker_start",
            sessionGeneration,
            chunk.index,
            fields = "\"unique_start\":${chunk.uniqueStartSample},\"unique_end\":${chunk.uniqueEndSample}," +
                "\"t_start_mono\":$t0"
        )
        // R7/A2: portão SÓ-ZERO-DIGITAL — decide sem-fala apenas quando o PCM é
        // VÁLIDO (nº par de bytes, ≥1 amostra) e TODAS as amostras são zero.
        // RMS/pico são MEDIDOS como diagnóstico (evento), NUNCA critério de
        // descarte: fala fraca, onset curto e qualquer amostra não nula
        // (inclusive -32768) seguem para o modelo/VAD. Fragmento inválido
        // (nº ímpar de bytes) NÃO vira silêncio.
        val energy = LiveEnergyGate.measure(pcm)
        if (LiveEnergyGate.isDigitalSilence(energy)) {
            liveEvent(
                "live_window",
                sessionGeneration,
                chunk.index,
                fields = "\"unique_start\":${chunk.uniqueStartSample}," +
                    "\"unique_end\":${chunk.uniqueEndSample},\"context_samples\":${chunk.contextSamplesInChunk}," +
                    "\"decode_samples\":${chunk.sampleCount},\"wall_ms\":0,\"kind\":\"gate\"," +
                    "\"gate_reason\":\"zero-digital\",\"pcm_valid\":${energy.validPcm}," +
                    "\"rms\":${String.format(Locale.US, "%.2f", energy.rms)},\"peak\":${energy.peak},\"text_len\":0}"
            )
            return LiveChunkResult.NoSpeech(
                String.format(Locale.US, "zero-digital (%d amostras todas 0; pcm valido=%b)", energy.sampleCount, energy.validPcm)
            )
        }
        if (liveFirstSpeechMs < 0L) {
            // R7/A1: marcador honesto = 1ª JANELA ENERGÉTICA ENTREGUE ao worker
            // (passou o portão só-zero, está indo para o modelo) — NÃO é o
            // início da fala capturada nem latência da 1ª fala. Emitimos o nome
            // legado (live_first_speech) e o nome correto (first_window_ready);
            // o onset real de fala vem do fixture/PCM, não daqui.
            liveFirstSpeechMs = SystemClock.elapsedRealtime() - liveMicStartedAt
            val markerFields = "\"ms_job\":$liveFirstSpeechMs,\"unique_start\":${chunk.uniqueStartSample}"
            liveEvent("live_first_speech", sessionGeneration, chunk.index, fields = markerFields)
            liveEvent("first_window_ready", sessionGeneration, chunk.index, fields = markerFields)
        }

        val chunkWav = File(cacheDir, "live_chunk_${System.currentTimeMillis()}_${chunk.index}.wav")
        try {
            // R4/C3: atraso injetável (lab) para worker comprovadamente lento.
            val delayMs = WhisperLabSeams.chunkDelayMs()
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            writeWavFile(chunkWav, pcm, 16000)
            // R7/E2: segmentos REAIS do JNI (texto+ms) sobem para o commit como
            // evidência de INTERVALO. Só quando os tempos são relativos À JANELA
            // (sem VAD: com filtro os tempos são do áudio filtrado, não do
            // chunk) — senão o commit cai no caminho estimado.
            val chunkSegments = ArrayList<LiveSegmentTime>()
            val captureSegments = !liveSettings.vadFilter
            // R8/D (candidata 2): publicação INCREMENTAL — o texto de cada
            // onSegment VÁLIDO do job corrente vai à UI como parcial PROVISÓRIA,
            // aproveitando o MESMO decode (nenhuma inferência nova, nenhum
            // reload). O commit continua sendo do committer (reconciliação B):
            // no fim da janela o texto é substituído pelo display oficial e o
            // incremental morre; cancel descarta o overlay.
            val incEnabled = WhisperLabSeams.incrementalPartialEnabled()
            val incSegments = ArrayList<String>()
            val incOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            val chunkCallback = object : WhisperNative.Callback {
                override fun onSegment(text: String, startMs: Long, endMs: Long) {
                    if (!captureSegments) return
                    val t = text.trim()
                    if (t.isEmpty() || startMs < 0 || endMs < startMs) return
                    chunkSegments.add(LiveSegmentTime(t, startMs, endMs))
                    if (!incEnabled) return
                    incSegments.add(t)
                    val incText = incSegments.joinToString(" ")
                    val cbGeneration = sessionGeneration
                    val cbChunk = chunk.index
                    runOnUiThread {
                        if (!isDestroyed && whisperSession.isCurrent(cbGeneration)) {
                            // R04: incremental (lab) também usa o renderizador
                            // (displayParts + compose + patch incremental com
                            // spans, sem setText de tela inteira e sem saltar
                            // scroll). Eventos próprios preservados; sem
                            // live_ui_publish (como antes).
                            val parts = liveTextCommitter?.displayParts()
                            if (parts != null) {
                                val next = LiveTranscriptRenderer.compose(
                                    parts.committed, parts.reviewable, incText
                                )
                                if (next.fullText.isNotEmpty()) {
                                    val ok = applyLivePatch(next, false)
                                    if (ok) {
                                        liveIncrementalShown = true
                                        val isFirst = incOnce.compareAndSet(false, true)
                                        if (liveFirstIncrementalMs < 0L) {
                                            liveFirstIncrementalMs =
                                                SystemClock.elapsedRealtime() - liveMicStartedAt
                                        }
                                        val sinceSpeech = if (liveFirstSpeechMs >= 0L) {
                                            SystemClock.elapsedRealtime() - liveMicStartedAt - liveFirstSpeechMs
                                        } else -1L
                                        liveEvent(
                                            "clock_ui_publish",
                                            cbGeneration,
                                            cbChunk,
                                            fields = "\"source\":\"incremental\",\"chars\":${next.fullText.length}," +
                                                "\"first\":$isFirst,\"ms_job\":${SystemClock.elapsedRealtime() - liveMicStartedAt}," +
                                                "\"ms_desde_1a_fala\":$sinceSpeech"
                                        )
                                        if (isFirst) {
                                            liveEvent(
                                                "live_first_incremental_partial",
                                                cbGeneration,
                                                cbChunk,
                                                fields = "\"ms_job\":${liveFirstIncrementalMs}," +
                                                    "\"ms_desde_1a_fala\":$sinceSpeech," +
                                                    "\"ms_desde_capture_start\":${SystemClock.elapsedRealtime() - liveMicStartedAt}"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onProgress(progress: Int) {}

                override fun onNativeLog(line: String) {}
            }

            // R2/B2: par texto+status do mesmo job, numa única chamada.
            val (rawText, rawStatus) = synchronized(modelLoadLock) {
                // R18/C1 — início real do worker (caminho ao vivo).
                // Adendo 18 §2 — a marca leva o TOKEN de reserva do job.
                runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, tokenReserva) }
                whisperSession.transcribeAndStatus(
                    sessionGeneration,
                    chunkWav.absolutePath,
                    liveSettings.language,
                    liveSettings.beamSize,
                    liveSettings.bestOf,
                    liveSettings.wordTimestamps,
                    liveSettings.vadFilter,
                    liveSettings.vadModelPath,
                    chunkCallback
                    // R06c — a janela DEFINITIVA (2–11 s) fica no DEFAULT SEGURO
                    // (`audio_ctx = 0` → 1.500 posições), SEM `WinMode.WINDOW`.
                    // A R06b provou que o contexto reduzido é 3,3× mais rápido
                    // (RTF p50 0,81 → 0,24), mas degenera em LOOPS DE REPETIÇÃO
                    // em 2–4/11 janelas definitivas (WER@N2 34 % → 130 %). No
                    // texto final isso é inaceitável: a Otimização do encoder
                    // volta ao default e o ganho de RTF fica só na PRÉVIA
                    // descartável (`transcribeLivePreviewCpp`, que nunca entra no
                    // `LiveTextCommitter`).
                )
            }
            // R4/C3: substituição injetada (lab) atravessa o MESMO parse e a
            // MESMA classificação tipada do produto — nunca vira null/silêncio.
            val (chunkText, chunkStatus) = WhisperLabSeams.overrideChunkResult(chunk.index, rawText, rawStatus)
            val outcome = when (val parsed = WhisperResultParser.parse(chunkText, chunkStatus)) {
                is WhisperTranscriptResult.Success ->
                    if (parsed.text.isBlank()) LiveChunkResult.NoSpeech("texto vazio com status ok")
                    else LiveChunkResult.Success(parsed.text, chunkSegments)
                WhisperTranscriptResult.NoSpeech -> LiveChunkResult.NoSpeech("no_speech do modelo")
                is WhisperTranscriptResult.Cancelled -> LiveChunkResult.Cancelled(parsed.message)
                is WhisperTranscriptResult.Error -> LiveChunkResult.Failed(parsed.message)
            }
            // R6/D2: medição por janela — wall real de inferência e desfecho.
            val wallMs = SystemClock.elapsedRealtime() - t0
            liveDecodeWallMsTotal += wallMs
            liveDecodeWindowsCount += 1
            // R03/Frente C — alimenta a EMA do RTF definitivo (CPP; a prévia
            // nunca entra nestes totais).
            // R06a/1.3 — repassa o índice da janela p/ proteger o `ema_rtf`
            // contra a janela 0 curta/fria.
            runCatching {
                val uniqueMs = chunk.uniqueSampleCount.toLong() * 1000L / 16_000L
                livePreviewPolicy?.recordDefinitiveChunk(uniqueMs, wallMs, chunk.index)
            }
            val kind = when (outcome) {
                is LiveChunkResult.Success -> "ok"
                is LiveChunkResult.NoSpeech -> "silence"
                is LiveChunkResult.Failed -> "fail"
                is LiveChunkResult.Cancelled -> "cancel"
            }
            val textLen = (outcome as? LiveChunkResult.Success)?.text?.length ?: 0
            // R8/B: o TEXTO da janela vai ao JSONL do lab (artefato privado do
            // flavor; a produção usa o objeto inerte e nunca grava) — insumo da
            // auditoria de reconciliação por janela.
            val textField = (outcome as? LiveChunkResult.Success)?.text?.let { jsonEscape(it) } ?: ""
            liveEvent(
                "live_window",
                sessionGeneration,
                chunk.index,
                fields = "\"unique_start\":${chunk.uniqueStartSample}," +
                    "\"unique_end\":${chunk.uniqueEndSample},\"context_samples\":${chunk.contextSamplesInChunk}," +
                    "\"decode_samples\":${chunk.sampleCount},\"wall_ms\":$wallMs,\"kind\":\"$kind\",\"text_len\":$textLen," +
                    "\"text\":\"$textField\"," +
                    "\"t_start_mono\":$t0,\"t_end_mono\":${t0 + wallMs}"
            )
            return outcome
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to transcribe live chunk ${chunk.index}", e)
            return LiveChunkResult.Failed("excecao ao transcrever chunk: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            chunkWav.delete()
        }
    }

    /**
     * R03/Frente C — UMA prévia especulativa *latest-only* fora do spool.
     * Roda na thread do worker do pipeline, FORA do `lock` (o `feed()` nunca
     * bloqueia). Nunca toca em `liveDecodeWallMsTotal`, `liveDecodeWindowsCount`
     * ou `LiveChunkTally` (estatísticas definitivas puras); nunca insere no
     * `committer` e nunca reescreve `COMMITTED`.
     */
    private fun runLivePreviewOnce(
        request: LivePcmPipeline.PreviewRequest,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
        isPreempted: () -> Boolean,
    ) {
        val policy = livePreviewPolicy ?: return
        val stabilizer = livePreviewStabilizer ?: return
        if (!whisperSession.isCurrent(sessionGeneration)) return
        val audioMs = request.pcm.size / 32L
        val contextMs = request.contextSamples.toLong() * 1000L / 16_000L
        val tStart = SystemClock.elapsedRealtime()
        liveEvent(
            "clock_preview_start",
            sessionGeneration,
            fields = "\"open_start\":${request.openStartSample}," +
                "\"audio_ms\":$audioMs,\"context_ms\":$contextMs," +
                "\"t_start_mono\":$tStart"
        )
        // Preempção imediata antes do decode.
        if (isPreempted()) {
            liveEvent(
                "clock_preview_end",
                sessionGeneration,
                fields = "\"open_start\":${request.openStartSample}," +
                    "\"audio_ms\":$audioMs,\"wall_ms\":0,\"preempted\":true," +
                    "\"text_len\":0,\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                    "\"next_interval_ms\":${policy.nextIntervalMs()}"
            )
            return
        }
        val decodeOrt = try {
            ortDecoderForPreview()
        } catch (_: Throwable) {
            null
        }
        val outcome: LiveChunkResult = if (decodeOrt != null) {
            runLivePreviewOrt(request, sessionGeneration, isPreempted, decodeOrt)
        } else {
            transcribeLivePreviewCpp(request, liveSettings, sessionGeneration, tokenReserva, isPreempted)
        }
        val wallMs = SystemClock.elapsedRealtime() - tStart
        val preempted = isPreempted()
        // Preempção via `isPreempted()` devolve `Cancelled` e NÃO incrementa o
        // contador de falhas do disjuntor HTP (`zerarFalhasPermitido` recusa
        // cancelamento — ver `WhisperOrtTranscriptionProducer`).
        if (preempted) {
            runCatching { policy.recordPreviewWall(wallMs) }
            liveEvent(
                "clock_preview_end",
                sessionGeneration,
                fields = "\"open_start\":${request.openStartSample}," +
                    "\"audio_ms\":$audioMs,\"wall_ms\":$wallMs,\"preempted\":true," +
                    "\"text_len\":0,\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                    "\"next_interval_ms\":${policy.nextIntervalMs()}"
            )
            return
        }
        val success = outcome as? LiveChunkResult.Success
        if (success == null) {
            // R06a/1.2 — registra cada desfecho não preemptado: `Cancelled`
            // (ex.: sessão velha/stop, neutro: sem avanço, sem falha) vs
            // `Failed`/`NoSpeech` (avanço anti-spin + falha consecutiva).
            val nowMs = System.currentTimeMillis()
            if (outcome is LiveChunkResult.Cancelled) {
                runCatching { policy.recordPreviewWall(wallMs) }
                liveEvent(
                    "clock_preview_end",
                    sessionGeneration,
                    fields = "\"open_start\":${request.openStartSample}," +
                        "\"audio_ms\":$audioMs,\"wall_ms\":$wallMs,\"preempted\":false," +
                        "\"text_len\":0,\"outcome\":\"cancelled\"," +
                        "\"preview_failures\":${policy.previewFailureCount()}," +
                        "\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                        "\"next_interval_ms\":${policy.nextIntervalMs()}"
                )
            } else {
                val kind = if (outcome is LiveChunkResult.NoSpeech) "nospeech" else "failed"
                runCatching {
                    policy.recordPreviewFailure(wallMs, request.openStartSample, request.snapshotEndSample, nowMs)
                }
                liveEvent(
                    "clock_preview_end",
                    sessionGeneration,
                    fields = "\"open_start\":${request.openStartSample}," +
                        "\"audio_ms\":$audioMs,\"wall_ms\":$wallMs,\"preempted\":false," +
                        "\"text_len\":0,\"outcome\":\"$kind\"," +
                        "\"preview_failures\":${policy.previewFailureCount()}," +
                        "\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                        "\"next_interval_ms\":${policy.nextIntervalMs()}"
                )
            }
            return
        }
        val raw = success.text.trim()
        if (raw.isEmpty()) {
            // R06a/1.2 — sucesso com texto vazio = sem texto útil (anti-spin).
            runCatching {
                policy.recordPreviewFailure(
                    wallMs, request.openStartSample, request.snapshotEndSample, System.currentTimeMillis()
                )
            }
            liveEvent(
                "clock_preview_end",
                sessionGeneration,
                fields = "\"open_start\":${request.openStartSample}," +
                    "\"audio_ms\":$audioMs,\"wall_ms\":$wallMs,\"preempted\":false," +
                    "\"text_len\":0,\"outcome\":\"empty\"," +
                    "\"preview_failures\":${policy.previewFailureCount()}," +
                    "\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                    "\"next_interval_ms\":${policy.nextIntervalMs()}"
            )
            return
        }
        val committer = liveTextCommitter ?: return
        if (!whisperSession.isCurrent(sessionGeneration)) return
        val official = committer.displayText()
        val stabilized = stabilizer.stabilize(
            rawText = raw,
            segments = success.segments,
            contextMs = contextMs,
            officialDisplayText = official,
            openStartSample = request.openStartSample,
        )
        runCatching {
            policy.recordPreview(wallMs, request.openStartSample, request.snapshotEndSample, System.currentTimeMillis())
        }
        liveEvent(
            "clock_preview_end",
            sessionGeneration,
            fields = "\"open_start\":${request.openStartSample}," +
                "\"audio_ms\":$audioMs,\"wall_ms\":$wallMs,\"preempted\":false," +
                "\"text_len\":${stabilized.length},\"outcome\":\"ok\"," +
                "\"preview_failures\":${policy.previewFailureCount()}," +
                "\"ema_preview_ms\":${policy.emaPreviewMsOrNull()?.toLong() ?: -1L}," +
                "\"next_interval_ms\":${policy.nextIntervalMs()}"
        )
        if (stabilized.isEmpty()) return
        val gen = sessionGeneration
        val openStart = request.openStartSample
        val tail = stabilized
        runOnUiThread {
            if (!isDestroyed && whisperSession.isCurrent(gen)) {
                publishLivePreviewNow(gen, openStart, tail)
            }
        }
    }

    /** R03/Frente C — decode ORT já preparado para a prévia (sem recarregar, sem trocar hardware). */
    private fun ortDecoderForPreview(): ((ByteArray, () -> Boolean) -> LiveChunkResult)? {
        return liveOrtDecodeForPreview
    }

    /**
     * R03/Frente C — execução da prévia no `Onnx RT`.
     * Invoca o mesmo `decode` já preparado, com `isCancelled = { isPreempted() ||
     * deveCancelarChunkOrt(...) }`. O `onPartialText` intra-decode fica
     * suprimido via [livePreviewRunning] (foco no resultado ao fim da janela
     * curta, com preempção instantânea por token se um chunk definitivo chegar).
     */
    private fun runLivePreviewOrt(
        request: LivePcmPipeline.PreviewRequest,
        sessionGeneration: Long,
        isPreempted: () -> Boolean,
        decode: (ByteArray, () -> Boolean) -> LiveChunkResult,
    ): LiveChunkResult {
        livePreviewRunning = true
        return try {
            if (isPreempted()) return LiveChunkResult.Cancelled("prévia ORT preemptada antes do decode")
            val cancelled = {
                isPreempted() || WhisperOrtLiveSegments.deveCancelarChunkOrt(
                    liveMicActive = liveMicActive,
                    liveStopDoUsuario = liveStopDoUsuario,
                    liveStopFoiCancelamento = liveStopFoiCancelamento,
                    sessaoAtual = whisperSession.isCurrent(sessionGeneration),
                )
            }
            runCatching { decode(request.pcm, cancelled) }
                .getOrElse { LiveChunkResult.Failed(it.message ?: "Erro na prévia Onnx RT") }
        } finally {
            livePreviewRunning = false
        }
    }

    /**
     * R03/Frente C — helper dedicado da prévia no `Whisper.cpp`.
     * Deriva cópia de `liveSettings` com `beamSize = 1`, `bestOf = 1`,
     * `wordTimestamps = false` (os definitivos seguem intactos). NUNCA chama
     * `cancelTranscriptionOwned` (evita corrida de consumo de cancel no chunk
     * definitivo seguinte). Verifica `isPreempted()` antes do JNI e logo após;
     * se preemptada, descarta sem publicar. Limpa o WAV temporário no `finally`.
     */
    private fun transcribeLivePreviewCpp(
        request: LivePcmPipeline.PreviewRequest,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
        isPreempted: () -> Boolean,
    ): LiveChunkResult {
        if (isPreempted()) return LiveChunkResult.Cancelled("prévia CPP preemptada antes do decode")
        if (!whisperSession.isCurrent(sessionGeneration)) {
            return LiveChunkResult.Cancelled("prévia CPP com sessão velha")
        }
        val previewWav = File(cacheDir, "live_preview_${System.currentTimeMillis()}_${request.openStartSample}.wav")
        return try {
            writeWavFile(previewWav, request.pcm, 16000)
            if (isPreempted()) return LiveChunkResult.Cancelled("prévia CPP preemptada antes do JNI")
            val segments = ArrayList<LiveSegmentTime>()
            val callback = object : WhisperNative.Callback {
                override fun onSegment(text: String, startMs: Long, endMs: Long) {
                    val t = text.trim()
                    if (t.isEmpty() || startMs < 0 || endMs < startMs) return
                    segments.add(LiveSegmentTime(t, startMs, endMs))
                }

                override fun onProgress(progress: Int) {}

                override fun onNativeLog(line: String) {}
            }
            val previewSettings = liveSettings.copy(
                beamSize = 1,
                bestOf = 1,
                wordTimestamps = false,
            )
            val (rawText, rawStatus) = synchronized(modelLoadLock) {
                runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, tokenReserva) }
                whisperSession.transcribeAndStatus(
                    sessionGeneration,
                    previewWav.absolutePath,
                    previewSettings.language,
                    previewSettings.beamSize,
                    previewSettings.bestOf,
                    previewSettings.wordTimestamps,
                    previewSettings.vadFilter,
                    previewSettings.vadModelPath,
                    callback,
                    // R06b — audio_ctx PROPORCIONAL à janela desta prévia
                    // (2–8 s): o pedido sai com `win=window;win_samples=<n>` e o
                    // nativo deriva o contexto das amostras. Lib sem
                    // `transcribeOwnedReq` cai no default sem falhar
                    // (`LiveAudioCtxWindow.semJanela`).
                    // R06c — ESTE é o ÚNICO sítio com `WinMode.WINDOW`: a prévia
                    // é DESCARTÁVEL (nunca entra no `LiveTextCommitter`), então um
                    // loop de repetição aqui some no próximo recorte e não
                    // contamina o texto final. O chunk definitivo fica no default
                    // seguro (`audio_ctx = 0`) — ver `transcribeLiveChunk`.
                    audioCtxWindowSamples = LiveAudioCtxWindow.amostrasParaPedido(
                        request.pcm.size,
                        !WhisperLabSeams.audioCtxWindowOff()
                    )
                )
            }
            if (isPreempted()) return LiveChunkResult.Cancelled("prévia CPP preemptada após o JNI")
            when (val parsed = WhisperResultParser.parse(rawText, rawStatus)) {
                is WhisperTranscriptResult.Success ->
                    if (parsed.text.isBlank()) LiveChunkResult.NoSpeech("prévia vazia com status ok")
                    else LiveChunkResult.Success(parsed.text, segments)
                WhisperTranscriptResult.NoSpeech -> LiveChunkResult.NoSpeech("no_speech da prévia")
                is WhisperTranscriptResult.Cancelled -> LiveChunkResult.Cancelled(parsed.message)
                is WhisperTranscriptResult.Error -> LiveChunkResult.Failed(parsed.message)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to transcribe live preview ${request.openStartSample}", e)
            LiveChunkResult.Failed("excecao na prévia: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                previewWav.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * R8/B — PASSE de reparo restrito do committer: pega regiões retidas com
     * áudio preservado e re-decodifica SÓ o PCM recortado da região (nunca o
     * histórico inteiro), no máximo [LIVE_REPAIR_MAX_PER_WINDOW] por janela e
     * UMA tentativa por região. Roda na thread do worker (nunca sob o lock do
     * committer e nunca na main); cancel/geração velha fecham a região tipada.
     */
    private fun runLiveRepairPass(
        committer: LiveTextCommitter,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
        ortDecode: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null,
    ) {
        var passes = 0
        while (passes < LIVE_REPAIR_MAX_PER_WINDOW) {
            val req = committer.takeRepairRequest() ?: break
            passes++
            // R13/F1 — identidade do log: o MESMO regionId do committer + um
            // attempt_id por job, para casar pedido/resposta no replay. Não é
            // entrada de decisão: nada além do log lê este número.
            val attemptId = liveRepairAttemptIds.next()
            if (cancelRequested || !whisperSession.isCurrent(sessionGeneration)) {
                committer.failRepair(req.regionId, "cancel/geracao")
                break
            }
            val t0 = SystemClock.elapsedRealtime()
            val outcome = if (ortDecode == null) transcribeLiveRepairPcm(req, liveSettings, sessionGeneration, tokenReserva)
            else runCatching {
                ortDecode(req.pcm) { liveStopFoiCancelamento || !whisperSession.isCurrent(sessionGeneration) }
            }.getOrElse { LiveChunkResult.Failed(it.message ?: "Erro no reparo Onnx RT") }
            val wallMs = SystemClock.elapsedRealtime() - t0
            val ok = when (outcome) {
                is LiveChunkResult.Success -> committer.completeRepair(req.regionId, outcome.text, outcome.segments)
                is LiveChunkResult.NoSpeech -> committer.failRepair(req.regionId, "no_speech do reparo")
                is LiveChunkResult.Cancelled -> committer.failRepair(req.regionId, "cancelado")
                is LiveChunkResult.Failed -> committer.failRepair(req.regionId, "falha do reparo")
            }
            val repairTextField = (outcome as? LiveChunkResult.Success)?.text?.let { jsonEscape(it) } ?: ""
            val repairIdFields =
                if (WhisperLabSeams.isLab()) LiveTelemetry.repairFields(req.regionId, attemptId) + "," else ""
            liveEvent(
                "live_repair",
                sessionGeneration,
                req.windowIndex,
                fields = repairIdFields +
                    "\"region\":${req.regionId},\"start\":${req.startSample},\"end\":${req.endSample}," +
                    "\"bytes\":${req.pcm.size},\"words\":${req.wordCount},\"wall_ms\":$wallMs,\"ok\":$ok," +
                    "\"text\":\"$repairTextField\""
            )
        }
    }

    /** R8/B — re-decode do PCM PRESERVADO de uma região (mesma fiação JNI do
     * chunk: par texto+status, mesmo parse tipado e mesmos settings do job). */
    private fun transcribeLiveRepairPcm(
        req: LiveTextCommitter.RepairRequest,
        liveSettings: LiveJobSettings,
        sessionGeneration: Long,
        tokenReserva: Long,
    ): LiveChunkResult {
        val pcm = req.pcm
        if (pcm.size < 2) return LiveChunkResult.NoSpeech("reparo vazio (0 amostras)")
        val repairWav = File(cacheDir, "live_repair_${req.regionId}_${System.currentTimeMillis()}.wav")
        return try {
            writeWavFile(repairWav, pcm, 16000)
            val chunkSegments = ArrayList<LiveSegmentTime>()
            val captureSegments = !liveSettings.vadFilter
            val callback = object : WhisperNative.Callback {
                override fun onSegment(text: String, startMs: Long, endMs: Long) {
                    if (!captureSegments) return
                    val t = text.trim()
                    if (t.isEmpty() || startMs < 0 || endMs < startMs) return
                    chunkSegments.add(LiveSegmentTime(t, startMs, endMs))
                }

                override fun onProgress(progress: Int) {}

                override fun onNativeLog(line: String) {}
            }
            val (rawText, rawStatus) = synchronized(modelLoadLock) {
                // R18/C1 — início real do worker (caminho ao vivo).
                // Adendo 18 §2 — a marca leva o TOKEN de reserva do job.
                runCatching { WhisperJobService.markWorkerStarted(this@WhisperActivity, tokenReserva) }
                whisperSession.transcribeAndStatus(
                    sessionGeneration,
                    repairWav.absolutePath,
                    liveSettings.language,
                    liveSettings.beamSize,
                    liveSettings.bestOf,
                    liveSettings.wordTimestamps,
                    liveSettings.vadFilter,
                    liveSettings.vadModelPath,
                    callback
                )
            }
            when (val parsed = WhisperResultParser.parse(rawText, rawStatus)) {
                is WhisperTranscriptResult.Success ->
                    if (parsed.text.isBlank()) LiveChunkResult.NoSpeech("texto vazio no reparo")
                    else LiveChunkResult.Success(parsed.text, chunkSegments)
                WhisperTranscriptResult.NoSpeech -> LiveChunkResult.NoSpeech("no_speech do reparo")
                is WhisperTranscriptResult.Cancelled -> LiveChunkResult.Cancelled(parsed.message)
                is WhisperTranscriptResult.Error -> LiveChunkResult.Failed(parsed.message)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Falha no reparo da região ${req.regionId}", e)
            LiveChunkResult.Failed("excecao no reparo: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            repairWav.delete()
        }
    }

    private fun checkNotCancelled() {
        if (cancelRequested) throw CancellationException("transcrição cancelada")
    }

    private fun formatSeconds(seconds: Double): String {
        val rounded = seconds.roundToLong()
        return "${rounded}s"
    }

    private fun formatElapsedCompact(elapsedMs: Long): String {
        return String.format(Locale.US, "%.3fs", elapsedMs / 1000.0)
    }

    private fun formatTime(milliseconds: Long): String {
        val safeMilliseconds = milliseconds.coerceAtLeast(0L)
        val totalSeconds = safeMilliseconds / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        val millis = safeMilliseconds % 1000
        return String.format(Locale.US, "[%02d:%02d:%02d.%03d]", hours, minutes, seconds, millis)
    }

    private fun cpuName(): String {
        return try {
            val lines = File("/proc/cpuinfo").readLines()
            val preferred = lines.firstOrNull { it.startsWith("Hardware", true) }
                ?: lines.firstOrNull { it.startsWith("model name", true) }
                ?: lines.firstOrNull { it.startsWith("Processor", true) }
            preferred?.substringAfter(':')?.trim().orEmpty().ifBlank { Build.HARDWARE }
        } catch (_: Throwable) {
            Build.HARDWARE
        }
    }

    companion object {
        private const val LIVE_MIC_STOPPING_LABEL = "Encerrando transcrição ao vivo..."
        /** R2/B2: estado honesto quando o teto de espera estoura com o worker
         * ainda vivo (a UI só é reabilitada quando ele realmente morre). */
        private const val LIVE_MIC_STOPPING_WORKER_LABEL = "Encerrando... (worker ainda ativo)"
        private const val LIVE_MIC_STOP_POLL_MS = 500L
        private const val LIVE_MIC_STOP_TIMEOUT_MS = 30_000L
        /** R3/C1: teto do dreno visível; a espera real vai até o worker terminal. */
        private const val LIVE_MIC_DRAIN_TIMEOUT_MS = 60_000L
        /** R4/C1: teto do spool do caminho ao vivo (o lab injeta um menor). */
        private const val DEFAULT_LIVE_SPOOL_MAX_BYTES = 256L * 1024L * 1024L
        /** R8/B: teto de reparos restritos POR JANELA (cada região tem 1 tentativa). */
        private const val LIVE_REPAIR_MAX_PER_WINDOW = 2
        /** R6/D2: janela default do caminho ao vivo — único 4 s + contexto 4 s
         * (hipóteses iniciais medidas na fase D; o lab pode trocar/fixar 2 s). */
        private const val DEFAULT_LIVE_HOP_MS = 4_000L
        private const val DEFAULT_LIVE_CONTEXT_MS = 4_000L

        /** R03/Frente A — ESTRATÉGIA DEFAULT do caminho ao vivo no APK NORMAL.
         *
         * `B0` (baseline até a R01): 15 s / 3 s nas janelas 2+ (ver
         * [LiveStrategyProfiles.B0]). `C1` (alternativa simples da R02):
         * 8 s / 1 s nas janelas 2+ (ver [LiveStrategyProfiles.C1]).
         * `C2` (padrão desde a R03): 9 s / 1 s nas janelas 2+, com prévia
         * revisável adaptativa (ver [LiveStrategyProfiles.C2] e
         * [LivePreviewPolicy]). `C2_700` é a célula de sensibilidade
         * (silêncio 700 ms). A 1ª janela é CURTA/adaptativa em todos (teto
         * 2 s de fala, corte 600 ms) para entregar o 1º texto cedo. O
         * laboratório seleciona `B0` vs `C1` vs `C2` vs `C2_700` por nome via
         * `WhisperLabSeams.liveStrategySpec()` (extras
         * `strategy=b0|c1|c2|c2_700`) sem recompilar; o APK normal usa sempre
         * [LiveStrategyProfiles.C2]. */
        private val DEFAULT_LIVE_STRATEGY: LiveStrategy = LiveStrategyProfiles.C2
        private const val REQUEST_PICK_MEDIA = 6101

        /** Seletor do botao ORT (rota opt-in arquivo/CPU). */
        private const val REQUEST_PICK_MEDIA_ORT = 6107
        private const val REQUEST_PICK_FOLDER = 6102
        private const val REQUEST_PICK_MODEL = 6103
        private const val REQUEST_CHOOSE_OUTPUT_DIR = 6104
        private const val REQUEST_CHOOSE_PRE_OUTPUT_DIR = 6105
        private const val REQUEST_RECORD_AUDIO_PERMISSION = 6106
        /** R11/D4 — pedido de POST_NOTIFICATIONS (observabilidade do job). */
        private const val REQUEST_POST_NOTIFICATIONS_PERMISSION = 6107
        private const val SIG_OUTPUT_FOLDER = "SIG"
        private const val WHISPER_OUTPUT_FOLDER = "Whisper"
        /** O1-R2 (DEF-WCPP-008) — chaves da sessão de saída no saved state. */
        private const val EXTRA_SAIDA_DIR = "o1r2_saida_dir"
        private const val EXTRA_SAIDA_JOB = "o1r2_saida_job"
        private const val EXTRA_SAIDA_GEN = "o1r2_saida_gen"
        private const val EXTRA_SAIDA_ORIGEM = "o1r2_saida_origem"
        private const val EXTRA_SAIDA_TEXTO = "o1r2_saida_texto"
        /** Primario: espelho no R2 (mesma pasta dos modelos do Whisper).
         *  Alternativa: HuggingFace (origem) — usada se o R2 falhar. */
        /** Tamanho real do VAD publicado (HEAD no HuggingFace, 25/09/2026). */
        private const val MODEL_BASE_URL = "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/models/whisper"
        private const val DEFAULT_BEAM_SIZE = 5
        private const val DEFAULT_BEST_OF = 5
        private const val TAG = "WhisperActivity"
    }

    /**
     * Adendo 17 §4 — cronômetros de fase por arquivo/tentativa (lote CPP).
     *
     * Uma instância por arquivo: primeiro/último 99% (início vs fim da
     * permanência em 99), último segmento apresentado e seu fim em ms.
     * Relógio monotônico; a UI confere geração/dono antes de exibir
     * (nunca simula conclusão).
     *
     * ADENDO 26 §2 — [observador] é o recibo ASSÍNCRONO desta tentativa
     * (identidade imutável job/attempt + sequência por segmento). Os campos
     * abaixo continuam alimentando a linha `fases` histórica; o observador é
     * a fonte do recibo final (último esperado × apresentado).
     */
    private class FasesArquivo(val observador: WhisperApresentacaoObservador) {
        var primeiro99Em: Long = 0L
        var ultimo99Em: Long = 0L
        var ultimoSegmentoEm: Long = 0L
        var ultimoSegmentoFimMs: Long = 0L

        /**
         * ADENDO 21 §3 — FRONTEIRA de APRESENTAÇÃO: marca DEBAIXO do
         * `runOnUiThread` EXECUTADO (depois de atualizar a view), no relógio
         * monotônico. `ultimoSegmentoEm` é o callback ORIGINAL (antes do
         * post); este separa "texto na tela" de "retorno do compute".
         */
        @Volatile var ultimoSegmentoApresentadoEm: Long = 0L
    }

    /**
     * ADENDO 22 §3 — observável pelo TESTE/APARELHO: o último `runOnUiThread`
     * EXECUTADO com atualização de view. Escrito na UI thread; lido pelo
     * teste após o fim do job. Volátil dá visibilidade entre threads; NÃO
     * é sincronização.
     */
    @Volatile private var ultimoApresentadoGlobal: Long = 0L

    /** Leitura para o teste/aparelho (recibo por tentativa). */
    fun ultimoApresentadoParaTeste(): Long = ultimoApresentadoGlobal

    /**
     * ADENDO 26 §2 + ADENDO 27 §2 — registro dos recibos por TENTATIVA:
     * observador (identidade/segmentos/fases), DESTINO preso à identidade e
     * reserva de publicação única. Nunca um "último global" nem `tempSessionDir`.
     */
    private val registroApresentacao = WhisperApresentacaoRegistro()

    private fun registrarObservadorApresentacao(
        key: TranscriptionJobKey,
        destino: File?,
    ): WhisperApresentacaoObservador {
        val observador = registroApresentacao.registrar(key) { SystemClock.elapsedRealtime() }
        if (destino != null) registroApresentacao.vincularDestino(key, destino)
        return observador
    }

    /** Destino DESTA tentativa (nunca o de outra). `null` = não persistível. */
    private fun destinoApresentacao(key: TranscriptionJobKey): File? =
        registroApresentacao.destino(key)

    /**
     * ADENDO 26 §2 — recibo da tentativa EXATA (job+attempt). `null` = esta
     * Activity não observou essa tentativa. O chamador (teste/aparelho) decide
     * se aguarda o post pendente; nada aqui bloqueia UI ou worker.
     */
    fun reciboApresentacaoParaTeste(
        job: Long,
        attempt: Long,
    ): WhisperApresentacaoObservador.Recibo? = registroApresentacao.recibo(job, attempt)

    /**
     * ADENDO 26 §2 — todos os recibos observados por esta Activity, cada um com
     * a SUA identidade. O teste escolhe pela identidade (entrada/job/attempt);
     * não existe "último global" cross-tentativa.
     */
    fun recibosApresentacaoParaTeste(): List<WhisperApresentacaoObservador.Recibo> =
        registroApresentacao.recibos()

    /**
     * ADENDO 27 §2 — fechamento fora da UI: marca `finalizacao_ausente` em quem
     * não finalizou e persiste a linha final das tentativas já terminais. Não
     * depende de post, de geração corrente nem de `tempSessionDir`.
     */
    private fun publicarRecibosPendentesNoDestroy() {
        val pendentes = registroApresentacao.observadoresVivos()
        for (obs in pendentes) {
            val r = obs.recibo()
            if (!obs.recibo().marcasMs.containsKey("finalizacao")) obs.finalizacaoAusente()
            if (!obs.recibo().podeFechar) continue
            if (!obs.reservarPublicacaoFinal()) continue
            val linha = obs.linha("final")
            destinoApresentacao(obs.identidade)?.let { destino ->
                runCatching { destino.appendText(linha + "\n", Charsets.UTF_8) }
            }
            Log.i(TAG, linha)
        }
    }

    private fun publicarReciboFinalSeFechado(
        obs: WhisperApresentacaoObservador,
        terminalLines: StringBuilder,
        sessionGeneration: Long,
    ) {
        if (!registroApresentacao.reservarFinal(obs.identidade)) return
        val linha = obs.linha("final")
        appendTerminal(terminalLines, linha)
        Log.i(TAG, linha)
        // A UI é só apresentação: se o post não rodar (destroy/geração), a
        // LINHA FINAL ainda é persistida no destino DESTA tentativa.
        postIfCurrent(sessionGeneration) { updateTerminalText(terminalLines) }
        destinoApresentacao(obs.identidade)?.let { destino ->
            runCatching { destino.writeText(snapshotText(terminalLines), Charsets.UTF_8) }
        }
    }

    /**
     * Um modelo Whisper do menu.
     *
     * @param bytes tamanho real do arquivo publicado (medido no R2 em
     *   25/09/2026). Vem no mesmo data class para o menu e o diálogo compartilharem
     *   a verdade: um `bytes` divergente da URL mostraria o número errado. 0 = o
     *   modelo foi escolhido pelo seletor de arquivos (não tem tamanho conhecido).
     */
    private data class WhisperModel(
        val label: String,
        val fileName: String,
        val file: File,
        val downloadUrl: String?,
        val bytes: Long = 0L
    )

    private data class MediaItem(
        val uri: Uri,
        val name: String
    )

    private data class PreparedInput(
        val index: Int,
        val item: MediaItem,
        val inputFile: File,
        val wavFile: File,
        val wavInfo: WavInfo?
    )

    private data class ConvertedMediaItem(
        val index: Int,
        val item: MediaItem,
        val wavFile: File,
        val durationSeconds: Double
    )

    private data class TranscriptionResult(
        val fileName: String,
        val text: String,
        val file: File,
        val durationSeconds: Double
    )

    private data class OutputSession(
        val dir: File,
        val txtFile: File,
        val htmlFile: File,
        val logFile: File
    )

    private data class WhisperDecodingSettings(
        val vad: LocalVad.Selection,
        val flashAttention: Boolean,
        val wordTimestamps: Boolean,
        val beamSize: Int,
        val bestOf: Int
    ) {
        fun describe(): String {
            return "beam_search=$beamSize; best_of=$bestOf; flash_attn=${if (flashAttention) "on" else "off"}; " +
                "word_timestamps=${if (wordTimestamps) "on" else "off"}; vad=${vad.mode.preferenceKey} nivel=${vad.level}"
        }
    }

    private data class WavInfo(
        val audioFormat: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataSize: Int,
        val durationSeconds: Double
    ) {
        val isWhisperReady: Boolean
            get() = audioFormat == 1 && channels == 1 && sampleRate == 16000 && bitsPerSample == 16 && dataSize > 0
    }

    private enum class WhisperBackend(
        val label: String,
        val shortLabel: String,
        val reportLabel: String,
        val nativeKind: Int
    ) {
        CPU("CPU", "CPU", "CPU", 0),
        VULKAN("GPU (Vulkan)", "Vulkan", "GPU+Vulkan", 1),
        OPENCL("GPU (OpenCL)", "OpenCL", "GPU+OpenCL", 2);
    }

    private enum class WhisperLanguage(
        val code: String,
        val label: String,
        val shortLabel: String
    ) {
        AUTO("auto", "detectar idioma", "auto"),
        PT("pt", "português", "pt"),
        EN("en", "inglês", "en"),
        ES("es", "espanhol", "es");
    }
}
