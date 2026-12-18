package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5E §2.1 — telemetria de UMA janela decodificada no backend (rota HTP/ORT).
 *
 * Os contadores vêm do WhisperOrtHtpLoopBackend por janela (não cumulativos):
 * `voltasCpu`/`passosCpu`/`passosHtp`, motivo da volta (`limite:...` ou
 * `falha:...`), tokens gerados e tamanho do prompt, e se os decoders CPU já
 * foram carregados. `queueMs`/`inferMs` separam o tempo de espera do tempo de
 * inferência medido no produtor.
 */
data class LiveDecodeTelemetry(
    val voltasCpu: Int = 0,
    val passosCpu: Int = 0,
    val passosHtp: Int = 0,
    val motivoVoltaCpu: String? = null,
    val tokensGerados: Int = 0,
    val tokensPrompt: Int = 0,
    val decodersCpuCarregados: Boolean = false,
    val queueMs: Long? = null,
    val inferMs: Long? = null,
    /** ASW5F §2.2 — detector de repetição abortou a janela (sem volta à CPU). */
    val loopAbortado: Boolean = false,
    val loopMotivo: String? = null,
    val loopTokensDescartados: Int = 0,
    /**
     * ASW5F §2.2 — estouro do cache HTP (199) SEM loop detectado (texto
     * legítimo longo): a volta para a CPU é mantida e contada à parte.
     */
    val voltasCpuLimiteSemLoop: Int = 0,
    /** ASW5F §2.2 — a janela devolveu texto truncado (loop ou teto). */
    val truncado: Boolean = false,
)

/**
 * ASW5B §2.4 — **falha de decode da janela**, tipada e localizada.
 *
 * O defeito da ASW5 era o silêncio: os 7 chunks falhos do `Equilibrado` e os 6
 * do `Longo` terminaram em `ERROR` sem que o recibo dissesse **o que** falhou,
 * **em que fase**, **em que rota** e **em que janela**. O `TerminalSummary` só
 * contava `failedChunks`.
 *
 * Esta classe é o fato cru de uma falha, no vocabulário que o §2.4 pede:
 * tipo da exceção, fase (carga, encoder, decoder, QNN), rota, janela,
 * `thermalStatus` e `headroom` do instante. Ela viaja em
 * [LiveStreamSession.onPassFailed] e sai no recibo por passada (§2.7) e no evento
 * `live_stream_decode_failure`.
 *
 * ## Regra de terminal (ESPEC §2.5 do parecer, linhas 356–364)
 * - Falha **recuperável** (o áudio ainda pode ser coberto por uma próxima
 *   janela) **não** é perda e **não** vira `ERROR`: entra como `recoverable=true`
 *   e, no máximo, como pendência/`PARTIAL` honesto.
 * - `ERROR` só com perda irrecuperável: `lostSamples > 0`, trecho sem cobertura
 *   ([LiveStreamSession.uncoveredSamples]) ou dreno impossível.
 */
data class LiveDecodeFailure(
    /** Nome simples da exceção/resultado (`IllegalStateException`, `OrtException`, ...). */
    val exceptionType: String,
    /** Fase do decode: uma das constantes de [LiveDecodePhase]. */
    val phase: String,
    /** Rota do decode (`ORT`, `cpp`, `NPU`, ...). */
    val route: String,
    val message: String = "",
    val reason: String = Reason.STREAMING.name,
    val windowStartSample: Long = 0L,
    val windowEndSample: Long = 0L,
    val padSamples: Long = 0L,
    val attempt: Int = 0,
    val thermalStatus: Int = 0,
    val headroom: Double? = null,
    val skinC: Double? = null,
    /** `true` = o áudio ainda pode ser coberto por uma próxima janela. */
    val recoverable: Boolean = true,
    /** Instante da falha no relógio da sessão (ms). */
    val atMs: Long = 0L,
    /** ASW5E §2.2 — PCM pedido/entregue, origem e alinhamento quando a falha é de leitura. */
    val requestedBytes: Long? = null,
    val deliveredBytes: Long? = null,
    val origin: String? = null,
    val alignment: String? = null,
    val missingSamples: Long? = null,
) {
    val windowMs: Long get() = maxOf(0L, (windowEndSample - windowStartSample) / 16L)

    /** Copia a geometria/razão da passada (a falha nasce no decoder, sem o plano). */
    fun withGeometry(plan: LivePassPlan): LiveDecodeFailure = copy(
        reason = plan.reason.name,
        windowStartSample = plan.wsSample,
        windowEndSample = plan.weSample,
        padSamples = plan.padSamples,
        attempt = maxOf(attempt, 1),
    )

    /** Preenche a leitura térmica do instante quando o chamador não a informou. */
    fun withThermal(reading: LiveThermalReading): LiveDecodeFailure =
        if (thermalStatus != 0 || headroom != null || skinC != null) this
        else copy(thermalStatus = reading.thermalStatus, headroom = reading.headroom, skinC = reading.skinC)

    /** ASW5E §2.2 — preenche a proveniência da leitura PCM que falhou. */
    fun withPcmRead(read: LivePcmWindowRead): LiveDecodeFailure = copy(
        requestedBytes = read.requestedBytes,
        deliveredBytes = read.deliveredBytes,
        origin = read.origin,
        alignment = read.alignment,
        missingSamples = read.missingSamples,
    )

    /** Objeto JSON do recibo por passada (§2.7) / evento de instrumentação. */
    fun toJson(): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("exception_type", exceptionType)
        o.put("phase", phase)
        o.put("route", route)
        o.put("message", message.take(400))
        o.put("reason", reason)
        o.put("ws_ms", windowStartSample / 16L)
        o.put("we_ms", windowEndSample / 16L)
        o.put("window_ms", windowMs)
        o.put("pad_samples", padSamples)
        o.put("attempt", attempt)
        o.put("thermal_status", thermalStatus)
        o.put("headroom", headroom ?: org.json.JSONObject.NULL)
        o.put("skin_c", skinC ?: org.json.JSONObject.NULL)
        o.put("recoverable", recoverable)
        o.put("at_ms", atMs)
        o.put("pcm_requested_bytes", requestedBytes ?: org.json.JSONObject.NULL)
        o.put("pcm_delivered_bytes", deliveredBytes ?: org.json.JSONObject.NULL)
        o.put("pcm_origin", origin ?: org.json.JSONObject.NULL)
        o.put("pcm_alignment", alignment ?: org.json.JSONObject.NULL)
        o.put("pcm_missing_samples", missingSamples ?: org.json.JSONObject.NULL)
        return o
    }
}

/**
 * Fases do decode usadas na instrumentação da falha (§2.4). São strings porque
 * viajam cruas no recibo e no evento, e o consumidor (validador Python) compara
 * texto.
 */
object LiveDecodePhase {
    /** Carregamento/preparo do modelo ou da sessão ORT/QNN. */
    const val LOAD: String = "carga"
    /** Extração de features (log-mel/encoder). */
    const val ENCODER: String = "encoder"
    /** Decoder de tokens (whisper/ORT). */
    const val DECODER: String = "decoder"
    /** Backend QNN/HTP/. */
    const val QNN: String = "qnn"
    /** ASW5E — leitura do PCM da janela (anel/spool/alinhamento). */
    const val PCM: String = "pcm"
    /** Não classificada — nunca omitida. */
    const val UNKNOWN: String = "desconhecida"

    /**
     * Classifica a falha pela mensagem, na ordem em que os sintomas aparecem no
     * aparelho. Heurística explícita: quando não reconhece, devolve [UNKNOWN]
     * (nunca inventa uma fase).
     */
    fun infer(message: String?): String {
        val m = message?.lowercase().orEmpty()
        return when {
            m.contains("qnn") || m.contains("htp") || m.contains("hexagon") ||
                m.contains("epcontext") || m.contains("qairt") -> QNN
            m.contains("encoder") || m.contains("log-mel") || m.contains("logmel") ||
                m.contains("mel ") || m.contains("mel_") -> ENCODER
            m.contains("decoder") || m.contains("token") || m.contains("beam") -> DECODER
            m.contains("load") || m.contains("carreg") || m.contains("model") ||
                m.contains("ort ") || m.contains("session") -> LOAD
            else -> UNKNOWN
        }
    }

    /** Fase a partir da exceção (tipo + mensagem). */
    fun infer(t: Throwable): String {
        val type = t::class.java.simpleName.lowercase()
        return when {
            type.contains("qnn") || t.message?.lowercase()?.contains("qnn") == true -> QNN
            else -> infer(t.message)
        }
    }
}

/**
 * ASW5B §2.4 — teto de retentativa na MESMA origem de janela.
 *
 * 1 tentativa + 1 retentativa: a segunda cobertura pega uma janela maior (o
 * áudio cresceu), o que é a recuperação de fato. Esgotado, o trecho é declarado
 * descoberto (perda irrecuperável) e a agenda avança — a sessão nunca trava
 * retentando para sempre, e o `Parar` sempre emite a `FINAL_STOP`.
 */
const val MAX_DECODE_ATTEMPTS: Int = 2

/**
 * ASW5H §1 — retentativa com OUTRA geometria, pré-registrada.
 *
 * Falha de decode determinística (mesma janela, mesma entrada) devolve o mesmo
 * resultado: repetir o mesmo retângulo `[ws, we)` só queima a tentativa. A
 * regra declarada é:
 * 1. `we` **recuado 1 000 ms** em relação à janela que falhou;
 * 2. se a janela não comporta o recuo (`we - ws < 1,5 s`), **divide ao meio**
 *    (mínimo prático de 500 ms; janelas menores que 1 s são raras e só no
 *    fecho);
 * 3. janela degenerada (≤ 1 amostra) não tem geometria alternativa (`null`) e
 *    o chamador esgota a tentativa.
 *
 * O retorno é sempre estritamente menor que [failedWe] e maior que [ws].
 */
object LiveRetryGeometry {
    const val BACKOFF_MS: Long = 1000L
    const val MIN_WINDOW_MS: Long = 500L
    const val BACKOFF_SAMPLES: Long = BACKOFF_MS * 16L
    const val MIN_WINDOW_SAMPLES: Long = MIN_WINDOW_MS * 16L

    fun alternative(ws: Long, failedWe: Long): Long? {
        val len = failedWe - ws
        if (len <= 1L) return null
        val back = failedWe - BACKOFF_SAMPLES
        if (back - ws >= MIN_WINDOW_SAMPLES) return back
        if (len >= 2L * MIN_WINDOW_SAMPLES) return ws + len / 2
        return ws + len / 2
    }
}
