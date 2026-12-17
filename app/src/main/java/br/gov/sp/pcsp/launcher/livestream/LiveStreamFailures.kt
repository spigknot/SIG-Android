package br.gov.sp.pcsp.launcher.livestream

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
