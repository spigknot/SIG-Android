package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Um trecho do arquivo com a rota que efetivamente o produziu (sem texto). */
data class WhisperOfflineChunkDecision(
    val index: Int,
    val route: String,
    val replay: String? = null,
)

/** Tempos de um segmento do `whisper.cpp` guardados no relatório (sem texto). */
data class WhisperOfflineSegment(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val chars: Int,
)

/** Lacuna/segmento suspeito detectado no `whisper.cpp` (sem texto). */
data class WhisperOfflineGap(
    val startMs: Long,
    val endMs: Long,
    val kind: String,
    val gate: String = "",
    val redone: Boolean = false,
    val stillEmpty: Boolean = false,
)

/** Trecho refeito na mesma rota (sem texto). */
data class WhisperOfflineRedo(
    val startMs: Long,
    val endMs: Long,
    val gate: String,
    val chars: Int,
    val outcome: String,
)

/** INT-34 — uma janela de retomada em que a reescuta inicial foi descartada (sem texto). */
data class WhisperOfflineDescarte(
    val trecho: Int,
    val palavras: Int,
)

/**
 * Relatório de uma transcrição de ARQUIVO, sem texto nem áudio. É o "recibo"
 * do motor novo: rota efetiva, parâmetros, divisões e replays de capacidade.
 */
data class WhisperOfflineReport(
    val modelId: String,
    val routeId: String,
    val language: String,
    val params: Map<String, Any?>,
    val chunks: List<WhisperOfflineChunkDecision>,
    val forcedCuts: Int,
    val capacityNotes: List<String>,
    val elapsedMs: Long,
    /** Tempos dos segmentos (sem texto), usado pelo laboratório. */
    val segments: List<WhisperOfflineSegment> = emptyList(),
    /** Lacunas e segmentos suspeitos do `whisper.cpp` (sem texto). */
    val gaps: List<WhisperOfflineGap> = emptyList(),
    /** Trechos refeitos na mesma rota (sem texto). */
    val redone: List<WhisperOfflineRedo> = emptyList(),
    /** `true` se algum texto parcial emitido deixou de crescer. */
    val partialShrank: Boolean = false,
    /** Notas dos cortes de bloco (pausa/mais silencioso), sem texto. */
    val cutNotes: List<String> = emptyList(),
    /** INT-34 — descartes da reescuta na retomada, sem texto. */
    val dedupeDescartes: List<WhisperOfflineDescarte> = emptyList(),
)

internal sealed class WhisperOfflineChunk {
    data class Text(
        val text: String,
        val route: String,
        val replay: String? = null,
        val partial: Boolean = false,
        val noSpeech: Boolean = false,
        /** Amostras processadas a partir do início do bloco (null = bloco inteiro). */
        val coveredSamples: Int? = null,
        /** Motivo do parcial (sem texto). */
        val partialReason: String? = null,
        /**
         * INT-32 — o parcial veio de uma janela com repetição cortada
         * (`LOOP_ABORTED`), não de limite de tokens ou de outro motivo. Pausa
         * saltada só por causa dessa retomada é silêncio, não perda.
         * INT-34 — [wordEndMs] traz o fim estimado de cada palavra do texto,
         * relativo ao início da janela (null = estimativa proporcional).
         */
        val loopAbortado: Boolean = false,
        val wordEndMs: List<Long>? = null,
    ) : WhisperOfflineChunk()

    data class Failure(
        val reason: String,
        val phase: String,
        val origemHtp: Boolean = false,
    ) : WhisperOfflineChunk()

    data class Cancelled(val reason: String = "") : WhisperOfflineChunk()
}

/**
 * INT-33 — intervalo de áudio ainda não coberto por texto depois de uma
 * repetição cortada (`LOOP_ABORTED`). A pendência só some quando uma janela
 * posterior reapresenta todo o intervalo (ou quando uma nova janela confirma
 * que o restante é apenas silêncio); não vira aviso enquanto está sendo
 * recuperada.
 */
private data class WhisperOfflinePendenciaLoop(
    var inicioAbs: Long,
    var fimAbs: Long,
    val motivo: String,
    val rota: String,
    val trecho: Int,
)

/** Diagnóstico do motor (tempos sem texto) preenchido pelo backend. */
data class WhisperOfflineDiagnostics(
    val segments: List<WhisperOfflineSegment> = emptyList(),
    val gaps: List<WhisperOfflineGap> = emptyList(),
    val redone: List<WhisperOfflineRedo> = emptyList(),
)

/** Fronteira de motor do arquivo (ORT ou whisper.cpp), testável por fake. */
internal interface WhisperOfflineBackend {
    val routeLabel: String
    val params: Map<String, Any?>

    fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk

    /**
     * Variante com progresso percentual (0..100) do bloco em andamento.
     * O default preserva os backends/fakes que só implementam a variante de 3
     * argumentos.
     */
    fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
        onProgress: (Int) -> Unit,
    ): WhisperOfflineChunk = transcribeChunk(pcm, cancel, onPartialText)

    /**
     * Caminho de arquivo inteiro para motores que aceitam o WAV diretamente
     * (whisper.cpp). `null` = o motor quer o laço de blocos (ORT).
     */
    fun transcribeFile(
        file: File,
        info: WhisperPcm16Wav.Info,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome? = null

    /** Tempos/diagnóstico sem texto (laboratório); `null` quando não aplicável. */
    fun diagnostics(): WhisperOfflineDiagnostics? = null

    fun close()
}

/**
 * INT-2B §3 — motor de arquivos do Whisper atrás de [OfflineEngine].
 *
 * Não converte, não aplica VAD e não faz reserva (`LocalAsrOperations.reserve`
 * fica com o chamador). O WAV PCM16 mono 16 kHz é lido streaming; a rota ORT é
 * dividida em blocos de até 20 min (preferindo silêncio) e a rota whisper.cpp
 * passa o arquivo inteiro à sessão nativa, como a página atual.
 */
class WhisperOfflineEngine internal constructor(
    private val modelId: String,
    private val route: PreviewBlockRoute,
    private val language: String,
    private val backend: WhisperOfflineBackend,
    private val maxChunkSamples: Int = DEFAULT_MAX_CHUNK_SAMPLES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : OfflineEngine {

    private val closed = AtomicBoolean(false)
    @Volatile
    var lastReport: WhisperOfflineReport? = null
        private set

    override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit): TranscriptionOutcome =
        transcribe(source, cancel, progress, {}, {})

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
    ): TranscriptionOutcome = transcribe(source, cancel, progress, onFirstText, {})

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome {
        if (closed.get()) return TranscriptionOutcome.failure("fechado", "motor de arquivo ja fechado")
        val started = clockMs()
        val info = try {
            WhisperPcm16Wav.info(source)
        } catch (t: Throwable) {
            return TranscriptionOutcome.failure("audio", t.message ?: t.javaClass.simpleName)
        }
        val accumulated = StringBuilder()
        var firstNotified = false
        var lastEmitted = ""
        var partialShrank = false
        fun emit(text: String, committed: Boolean = false) {
            val t = text.trim()
            if (t.isEmpty()) return
            if (!firstNotified) {
                firstNotified = true
                onFirstText()
            }
            if (t == lastEmitted) return
            // INT-2C §2.4 — o texto da tela só cresce: parcial estritamente
            // menor que não continua o anterior não retrocede a tela; o texto
            // comprometido (fim do bloco/nativo) substitui a hipótese parcial.
            if (lastEmitted.isNotEmpty() && !t.startsWith(lastEmitted)) {
                partialShrank = true
                if (!committed && t.length < lastEmitted.length) return
            }
            lastEmitted = t
            onPartialText(t)
        }
        val decisions = ArrayList<WhisperOfflineChunkDecision>()
        val capacityNotes = ArrayList<String>()
        val cutNotes = ArrayList<String>()
        val dedupeDescartes = ArrayList<WhisperOfflineDescarte>()
        var forcedCuts = 0
        var lastProgress = -1
        fun emitProgress(p: Int) {
            val v = p.coerceIn(0, 100)
            if (v > lastProgress) {
                lastProgress = v
                runCatching { progress(v) }
            }
        }
        fun publishReport(elapsed: Long) {
            val d = runCatching { backend.diagnostics() }.getOrNull()
            lastReport = WhisperOfflineReport(
                modelId = modelId, routeId = route.id, language = language, params = backend.params,
                chunks = decisions.toList(), forcedCuts = forcedCuts,
                capacityNotes = capacityNotes.toList(), elapsedMs = elapsed,
                segments = d?.segments ?: emptyList(),
                gaps = d?.gaps ?: emptyList(),
                redone = d?.redone ?: emptyList(),
                partialShrank = partialShrank,
                cutNotes = cutNotes.toList(),
                dedupeDescartes = dedupeDescartes.toList(),
            )
        }
        emitProgress(0)

        // whisper.cpp aceita o WAV inteiro e preserva o texto da página atual.
        val native = try {
            backend.transcribeFile(source, info, cancel, { pct -> emitProgress(pct) }) { emit(it) }
        } catch (t: Throwable) {
            publishReport(clockMs() - started)
            return TranscriptionOutcome.failure(
                "transcricao", t.message ?: t.javaClass.simpleName,
            )
        }
        if (native != null) {
            if (!firstNotified && native.text.isNotBlank()) emit(native.text, committed = true)
            emitProgress(100)
            decisions += WhisperOfflineChunkDecision(1, backend.routeLabel)
            publishReport(clockMs() - started)
            return native
        }

        var start = 0L
        var chunks = 0
        var allNoSpeech = true
        val total = info.samples
        val partialNotes = ArrayList<String>()
        var hadPartial = false
        // INT-33 — o teto vale por região de cobertura: avança `coveredAbs`,
        // zera. O NÚMERO MÁXIMO continua 3 (fixado antes de medir).
        var retomadasRegiao = 0
        var regiaoCobertaAbs = -1L
        // Teto opcional para a próxima janela (o mesmo início, janela menor
        // terminando numa pausa). Só é usado quando não houve avanço.
        var limiteJanelaAbs: Long? = null
        var pendenciaLoop: WhisperOfflinePendenciaLoop? = null

        fun notaPendenciaLoop(p: WhisperOfflinePendenciaLoop): String {
            val ini = p.inicioAbs * 1000L / 16_000L
            val fim = p.fimAbs * 1000L / 16_000L
            return if (p.fimAbs > p.inicioAbs) {
                TranscriptReviewWarnings.whisperMissingRangeNote(
                    p.trecho, p.rota, p.motivo, ini, fim,
                )
            } else {
                "trecho ${p.trecho} parcial na rota ${p.rota} (${p.motivo})"
            }
        }

        try {
            while (start < total) {
                if (cancel()) return TranscriptionOutcome.cancelled()
                val readCount = minOf(maxChunkSamples.toLong(), total - start).toInt()
                val pcm = WhisperPcm16Wav.readSamples(source, info, start, readCount)
                var cut = readCount
                if (readCount.toLong() == maxChunkSamples.toLong() && start + readCount < total) {
                    if (readCount >= MIN_SPLIT_SAMPLES) {
                        val decisao = WhisperSilenceCut.decide(pcm)
                        if (decisao != null) {
                            cut = decisao.boundary.coerceIn(1, readCount)
                            cutNotes += "${chunks + 1}: ${decisao.note}"
                            if (decisao.kind != WhisperSilenceCut.Kind.PAUSA) forcedCuts++
                        } else {
                            forcedCuts++
                            cutNotes += "${chunks + 1}: sem pausa nem ponto silencioso; corte no limite"
                        }
                    } else {
                        forcedCuts++
                        cutNotes += "${chunks + 1}: bloco curto (${readCount / 16_000} s); corte no limite"
                    }
                }
                limiteJanelaAbs?.let { limite ->
                    limiteJanelaAbs = null
                    val rel = (limite - start).toInt()
                    if (rel in 1 until cut) cut = rel
                }
                val chunk = if (cut == readCount) pcm else pcm.copyOf(cut)
                chunks++
                val baseBefore = accumulated.toString()
                val result = backend.transcribeChunk(chunk, cancel, { partial ->
                    val combined = joinText(baseBefore, partial)
                    if (combined.isNotEmpty()) emit(combined)
                }) { pct ->
                    val at = start + (cut.toLong() * pct.coerceIn(0, 100) / 100L)
                    emitProgress((at * 100L / total.coerceAtLeast(1L)).toInt())
                }
                when (result) {
                    is WhisperOfflineChunk.Cancelled -> return TranscriptionOutcome.cancelled()
                    is WhisperOfflineChunk.Failure -> {
                        val base = accumulated.toString()
                        val message = buildString {
                            append(result.phase).append(": ").append(result.reason)
                            if (capacityNotes.isNotEmpty()) {
                                append("; ").append(capacityNotes.joinToString("; "))
                            }
                        }
                        return if (base.isNotBlank()) {
                            // INT-3A §3.5 — o parcial guarda a origem (phase) para
                            // o chamador oferecer refazer na CPU quando veio da NPU.
                            TranscriptionOutcome.partial(base).copy(phase = result.phase, message = message)
                        } else {
                            TranscriptionOutcome.failure(result.phase, message)
                        }
                    }
                    is WhisperOfflineChunk.Text -> {
                        val retomadaDeLoop = pendenciaLoop != null
                        val textoBruto = result.text
                        val covDeclarada = if (result.partial) {
                            (result.coveredSamples ?: cut).coerceIn(0, cut)
                        } else {
                            cut
                        }
                        // Só é "vazia" a janela que se apresentaria como coberta
                        // (parcial que declara o fim do bloco, ou resultado sem
                        // parcial). Um parcial que já informa cobertura menor
                        // continua no caminho da INT-33, com o motivo original.
                        val janelaVaziaSuspeita = retomadaDeLoop && textoBruto.isBlank() &&
                            covDeclarada >= cut && !WhisperSilenceCut.isOnlySilence(chunk, 0, cut)
                        result.replay?.let { motivo ->
                            capacityNotes += "trecho $chunks: $motivo"
                        }
                        decisions += WhisperOfflineChunkDecision(chunks, result.route, result.replay)
                        val winStart = start
                        val winEnd = start + cut
                        val covRel = when {
                            janelaVaziaSuspeita -> 0
                            else -> covDeclarada
                        }
                        // INT-34 — a reescuta só pode ser descontada do texto NOVO
                        // da janela que retoma uma repetição. Texto vazio de uma
                        // janela de retomada com fala não paga cobertura (abaixo).
                        val dedupe = if (retomadaDeLoop && textoBruto.isNotBlank()) {
                            WhisperRetomadaDedupe.aplicar(
                                textoAnterior = accumulated.toString(),
                                textoNovo = textoBruto,
                                temposFimMs = result.wordEndMs,
                                duracaoCobertaMs = covRel.toLong() * 1000L / 16_000L,
                            )
                        } else null
                        if (dedupe?.encontrou == true) {
                            dedupeDescartes += WhisperOfflineDescarte(chunks, dedupe.palavrasDescartadas)
                        }
                        val textoNovo = dedupe?.textoNovo ?: textoBruto.trim()
                        if (!result.noSpeech && textoNovo.isNotEmpty()) {
                            allNoSpeech = false
                            if (accumulated.isNotEmpty()) accumulated.append(' ')
                            accumulated.append(textoNovo)
                        }
                        val covAbs = winStart + covRel
                        // A cobertura desta janela primeiro paga o que já estava
                        // pendente de uma repetição anterior.
                        pendenciaLoop?.let { p ->
                            if (covAbs >= p.fimAbs) {
                                pendenciaLoop = null
                            } else if (covAbs > p.inicioAbs) {
                                p.inicioAbs = covAbs
                            }
                        }
                        var advance = cut
                        if (result.partial || janelaVaziaSuspeita) {
                            val motivo = result.partialReason?.takeIf { it.isNotBlank() }
                                ?: if (janelaVaziaSuspeita) "retomada sem texto" else "resultado parcial"
                            // Uma retomada vazia com fala é recuperável como a
                            // repetição cortada: a dívida continua e só o fluxo
                            // limitado de nova tentativa/aviso pode encerrá-la.
                            val recuperavel = result.loopAbortado || janelaVaziaSuspeita
                            if (!janelaVaziaSuspeita && covAbs > regiaoCobertaAbs) {
                                regiaoCobertaAbs = covAbs
                                retomadasRegiao = 0
                            }
                            // INT-33 — só a repetição cortada é recuperável. Os
                            // outros motivos têm o aviso da base preservado mesmo
                            // quando a retomada reexamina todo o áudio.
                            if (!recuperavel) {
                                hadPartial = true
                                if (covRel < cut) {
                                    val baseFim = WhisperSilenceCut.nextPauseEnd(chunk, covRel) ?: cut
                                    val fimRel = if (baseFim in (covRel + 1)..cut) baseFim else cut
                                    val iniMs = covAbs * 1000L / 16_000L
                                    val fimMs = (winStart + fimRel) * 1000L / 16_000L
                                    partialNotes += TranscriptReviewWarnings.whisperMissingRangeNote(
                                        chunks, result.route, motivo, iniMs, fimMs,
                                    )
                                } else {
                                    partialNotes += "trecho $chunks parcial na rota ${result.route} ($motivo)"
                                }
                            }
                            if (covRel < cut) {
                                // Cobertura verdadeira: retoma nesse ponto. Se o
                                // ponto cai numa pausa, vai ao fim dela (atrás só
                                // fica silêncio).
                                val resumeRel = WhisperSilenceCut.resumeAfterPause(chunk, covRel)
                                val resumeAbs = winStart + resumeRel
                                // O trecho saltado por estar inteiramente numa pausa
                                // não contém fala que precise ser reapresentada.
                                pendenciaLoop?.let { p ->
                                    if (resumeAbs > p.inicioAbs) {
                                        p.inicioAbs = minOf(resumeAbs, p.fimAbs)
                                    }
                                    if (p.inicioAbs >= p.fimAbs) pendenciaLoop = null
                                }
                                val restoSilencio = resumeRel >= cut ||
                                    WhisperSilenceCut.isOnlySilence(chunk, resumeRel, cut)
                                if (restoSilencio) {
                                    // INT-33 §4 — um resto só de silêncio não é
                                    // transcrito de novo. Para a repetição, não há
                                    // fala a recuperar; para outros motivos o aviso
                                    // da base já foi acrescentado acima.
                                    pendenciaLoop?.let { p ->
                                        if (winEnd >= p.fimAbs) {
                                            pendenciaLoop = null
                                        } else if (winEnd > p.inicioAbs) {
                                            p.inicioAbs = winEnd
                                        }
                                    }
                                    advance = cut
                                } else {
                                    // Sem avanço de início, a próxima tentativa TEM
                                    // de ser outra entrada: o mesmo início com uma
                                    // janela menor, terminando na primeira pausa
                                    // depois do início (antes do fim atual). Assim
                                    // a janela não volta a atravessar o trecho em
                                    // que o modelo acabou de repetir.
                                    var podeTentar = retomadasRegiao < MAX_TENTATIVAS_REGIAO
                                    var janelaMenor: Int? = null
                                    if (podeTentar && resumeRel == 0) {
                                        janelaMenor = WhisperSilenceCut.shorterPauseEnd(
                                            chunk, fromSample = 0, beforeSample = cut,
                                        )
                                        if (janelaMenor == null) podeTentar = false
                                    }
                                    if (podeTentar) {
                                        retomadasRegiao++
                                        if (resumeRel > 0) {
                                            advance = resumeRel
                                        } else {
                                            limiteJanelaAbs = winStart + janelaMenor!!
                                            advance = 0
                                        }
                                        if (recuperavel) {
                                            // Dívida recuperável: só a repetição
                                            // cortada pode deixar de ser parcial,
                                            // e só quando uma janela posterior
                                            // cobrir todo este intervalo.
                                            val existente = pendenciaLoop
                                            if (existente == null) {
                                                pendenciaLoop = WhisperOfflinePendenciaLoop(
                                                    inicioAbs = resumeAbs,
                                                    fimAbs = winEnd,
                                                    motivo = motivo,
                                                    rota = result.route,
                                                    trecho = chunks,
                                                )
                                            } else {
                                                existente.inicioAbs = minOf(existente.inicioAbs, resumeAbs)
                                                existente.fimAbs = maxOf(existente.fimAbs, winEnd)
                                            }
                                        }
                                    } else {
                                        // Esgotou as três retomadas (ou não há pausa
                                        // anterior para uma entrada diferente): sai
                                        // pela próxima pausa/fim do bloco e avisa o
                                        // intervalo REAL que ficou sem transcrição.
                                        val proxima = WhisperSilenceCut.nextPauseEnd(chunk, covRel) ?: cut
                                        val skipRel = if (proxima in (covRel + 1)..cut) proxima else cut
                                        val skipAbs = winStart + skipRel
                                        val iniMs = covAbs * 1000L / 16_000L
                                        val fimMs = skipAbs * 1000L / 16_000L
                                        partialNotes += if (skipRel > covRel) {
                                            TranscriptReviewWarnings.whisperMissingRangeNote(
                                                chunks, result.route, motivo, iniMs, fimMs,
                                            )
                                        } else {
                                            "trecho $chunks parcial na rota ${result.route} ($motivo)"
                                        }
                                        hadPartial = true
                                        pendenciaLoop?.let { p ->
                                            if (skipAbs >= p.fimAbs) {
                                                pendenciaLoop = null
                                            } else if (skipAbs > p.inicioAbs) {
                                                p.inicioAbs = skipAbs
                                            }
                                        }
                                        if (recuperavel && skipRel < cut &&
                                            !WhisperSilenceCut.isOnlySilence(chunk, skipRel, cut)
                                        ) {
                                            val existente = pendenciaLoop
                                            if (existente == null) {
                                                pendenciaLoop = WhisperOfflinePendenciaLoop(
                                                    inicioAbs = skipAbs,
                                                    fimAbs = winEnd,
                                                    motivo = motivo,
                                                    rota = result.route,
                                                    trecho = chunks,
                                                )
                                            } else {
                                                existente.inicioAbs = minOf(existente.inicioAbs, skipAbs)
                                                existente.fimAbs = maxOf(existente.fimAbs, winEnd)
                                            }
                                        }
                                        advance = skipRel
                                        retomadasRegiao = 0
                                        regiaoCobertaAbs = -1L
                                    }
                                }
                            } else {
                                // covered == cut: a janela inteira está coberta.
                                // Para a repetição não há áudio a reapresentar; para
                                // outro motivo o aviso da base já ficou registrado.
                                advance = cut
                            }
                        } else {
                            retomadasRegiao = 0
                            regiaoCobertaAbs = -1L
                            advance = cut
                        }
                        emit(accumulated.toString(), committed = true)
                        start += advance
                        emitProgress((start * 100L / total.coerceAtLeast(1L)).toInt())
                    }
                }
            }
        } catch (t: Throwable) {
            val base = accumulated.toString()
            val message = "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
            return if (base.isNotBlank()) {
                TranscriptionOutcome.partial(base).copy(message = message)
            } else {
                TranscriptionOutcome.failure("transcricao", message)
            }
        } finally {
            publishReport(clockMs() - started)
        }

        if (cancel()) return TranscriptionOutcome.cancelled()
        emitProgress(100)
        val finalText = accumulated.toString().trim()
        pendenciaLoop?.let { p ->
            if (p.fimAbs > p.inicioAbs) {
                hadPartial = true
                partialNotes += notaPendenciaLoop(p)
                pendenciaLoop = null
            }
        }
        if (hadPartial) {
            val msg = buildString {
                append(partialNotes.joinToString("; "))
                if (capacityNotes.isNotEmpty()) append("; ").append(capacityNotes.joinToString("; "))
            }
            return TranscriptionOutcome.partial(finalText).copy(message = msg)
        }
        val message = capacityNotes.joinToString("; ")
        return when {
            finalText.isNotEmpty() -> TranscriptionOutcome.success(finalText).copy(message = message)
            allNoSpeech -> TranscriptionOutcome.noSpeech()
            else -> TranscriptionOutcome.noSpeech()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { backend.close() }
        }
    }

    internal fun isClosed(): Boolean = closed.get()

    companion object {
        /** 20 min de PCM 16 kHz — mesmo teto que a rota ORT recusava (MAX_AMOSTRAS). */
        const val DEFAULT_MAX_CHUNK_SAMPLES: Int = 20 * 60 * 16_000
        /** Blocos menores que 30 s não são fatiados (produção usa 20 min). */
        private const val MIN_SPLIT_SAMPLES = 30 * 16_000
        /**
         * INT-32 — tentativas de retomada por região, fixadas ANTES de medir.
         * Cada parcial com cobertura verdadeira < fim do bloco gera uma nova
         * janela no ponto coberto; depois de 3 sem bloco limpo, a retomada
         * passa a ser a próxima pausa (ou o fim do bloco), com aviso do
         * intervalo real. Nunca é um laço: toda passagem avança o início.
         */
        internal const val MAX_TENTATIVAS_REGIAO: Int = 3

        private fun joinText(a: String, b: String): String =
            listOf(a.trim(), b.trim()).filter { it.isNotEmpty() }.joinToString(" ")

        /** Compat: limite do corte escolhido pelo motor (pausa ou mais silencioso). */
        internal fun lastSilenceBoundary(pcm: FloatArray): Int? =
            WhisperSilenceCut.decide(pcm)?.boundary?.takeIf { it in 1 until pcm.size }
    }
}

/**
 * INT-2C §2.6 — corte de bloco de 20 min por energia RELATIVA (sem limite
 * fixo de volume): procura a pausa mais silenciosa de pelo menos 300 ms nos
 * últimos 2 min do bloco; sem pausa, usa o ponto mais silencioso e registra.
 *
 * A pausa é um trecho de quadros quietos (>= 300 ms) separado por Otsu
 * (limiar entre o piso e a fala, calculado do próprio trecho). O corte é o fim
 * da pausa: o áudio não é descartado nem repetido.
 */
internal object WhisperSilenceCut {
    enum class Kind { PAUSA, MAIS_SILENCIOSO }
    data class Decision(val boundary: Int, val kind: Kind, val note: String)

    private const val FRAME = 320
    private const val MIN_PAUSE_FRAMES = 15 // 300 ms
    private const val SEARCH_FRAMES = 120 * 50 // últimos 2 min

    private fun frameDbs(pcm: FloatArray, fromFrame: Int, toFrame: Int): DoubleArray {
        val n = (toFrame - fromFrame).coerceAtLeast(0)
        val out = DoubleArray(n)
        for (j in 0 until n) {
            val off = (fromFrame + j) * FRAME
            var sum = 0.0
            for (i in 0 until FRAME) {
                val v = pcm[off + i].toDouble()
                sum += v * v
            }
            val rms = kotlin.math.sqrt(sum / FRAME)
            out[j] = if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms)
        }
        return out
    }

    /**
     * Limiar adaptativo de quadro quieto (sem volume fixo): o piso e a fala
     * vêm do próprio trecho — `min(p10+8 dB, p90-6 dB)`. Com pausas raras
     * (p10 ainda é fala) o segundo termo manda; com pausas frequentes (p10 é
     * o piso) o primeiro manda, como na regra ao vivo.
     */
    private fun limiar(dbs: DoubleArray): Double {
        if (dbs.isEmpty()) return -90.0
        val sorted = dbs.copyOf()
        java.util.Arrays.sort(sorted)
        val p10 = sorted[((sorted.size - 1) * 0.10).toInt()]
        val p90 = sorted[((sorted.size - 1) * 0.90).toInt()]
        return minOf(p10 + 8.0, p90 - 6.0)
    }

    private fun runs(quiet: BooleanArray, minLen: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        var start = -1
        for (i in quiet.indices) {
            if (quiet[i]) {
                if (start < 0) start = i
            } else if (start >= 0) {
                if (i - start >= minLen) out += intArrayOf(start, i)
                start = -1
            }
        }
        if (start >= 0 && quiet.size - start >= minLen) out += intArrayOf(start, quiet.size)
        return out
    }

    fun decide(pcm: FloatArray): Decision? {
        val endFrame = pcm.size / FRAME
        if (endFrame <= 0) return null
        val startFrame = maxOf(0, endFrame - SEARCH_FRAMES)
        val dbs = frameDbs(pcm, startFrame, endFrame)
        val thr = limiar(dbs)
        val quiet = BooleanArray(dbs.size) { dbs[it] <= thr }
        val pausas = runs(quiet, MIN_PAUSE_FRAMES)
        if (pausas.isNotEmpty()) {
            var best = pausas[0]
            var bestMean = Double.MAX_VALUE
            for (r in pausas) {
                var sum = 0.0
                for (i in r[0] until r[1]) sum += dbs[i]
                val mean = sum / (r[1] - r[0])
                if (mean < bestMean - 1e-9 || (kotlin.math.abs(mean - bestMean) <= 1e-9 && r[1] > best[1])) {
                    best = r; bestMean = mean
                }
            }
            val iniS = (startFrame + best[0]) * FRAME / 16_000.0
            val fimS = (startFrame + best[1]) * FRAME / 16_000.0
            val boundary = ((startFrame + best[1]) * FRAME).coerceIn(1, pcm.size)
            val note = String.format(
                java.util.Locale.ROOT,
                "pausa de %d ms em %.1f-%.1f s (dB medio %.1f, limiar %.1f)",
                (best[1] - best[0]) * 20, iniS, fimS, bestMean, thr,
            )
            return Decision(boundary, Kind.PAUSA, note)
        }
        var idx = 0
        for (i in 1 until dbs.size) if (dbs[i] <= dbs[idx]) idx = i
        val frameAbs = startFrame + idx
        var boundary = frameAbs * FRAME
        if (boundary <= 0 || boundary >= pcm.size) boundary = (frameAbs + 1) * FRAME
        boundary = boundary.coerceIn(1, pcm.size)
        val note = String.format(
            java.util.Locale.ROOT,
            "ponto mais silencioso em %.2f s (dB %.1f, limiar %.1f; sem pausa >=300 ms)",
            frameAbs * FRAME / 16_000.0, dbs[idx], thr,
        )
        return Decision(boundary, Kind.MAIS_SILENCIOSO, note)
    }

    /** Fim da próxima pausa (>=300 ms) depois de [fromSample], ou `null`. */
    fun nextPauseEnd(pcm: FloatArray, fromSample: Int): Int? {
        val endFrame = pcm.size / FRAME
        if (endFrame <= 0) return null
        // A retomada procura a pausa imediatamente depois do ponto em que a
        // transcrição parou — não só nos últimos 2 min do bloco.
        val startFrame = (fromSample / FRAME).coerceIn(0, endFrame - 1)
        val dbs = frameDbs(pcm, startFrame, endFrame)
        val thr = limiar(dbs)
        val quiet = BooleanArray(dbs.size) { dbs[it] <= thr }
        for (r in runs(quiet, MIN_PAUSE_FRAMES)) {
            val endSample = (startFrame + r[1]) * FRAME
            if (endSample > fromSample) return endSample.coerceAtMost(pcm.size)
        }
        return null
    }

    /**
     * INT-32 — ponto de retomada: se [fromSample] cai numa pausa (>=300 ms) —
     * inclusive exatamente no seu início — devolve o fim dessa pausa; senão
     * devolve o próprio ponto. Nunca pula fala: só o silêncio até o fim da
     * pausa fica atrás.
     */
    fun resumeAfterPause(pcm: FloatArray, fromSample: Int): Int {
        val endFrame = pcm.size / FRAME
        if (endFrame <= 0 || fromSample >= pcm.size) return fromSample.coerceAtMost(pcm.size)
        val startFrame = (fromSample / FRAME).coerceIn(0, endFrame - 1)
        val dbs = frameDbs(pcm, startFrame, endFrame)
        val thr = limiar(dbs)
        val quiet = BooleanArray(dbs.size) { dbs[it] <= thr }
        for (r in runs(quiet, MIN_PAUSE_FRAMES)) {
            if (r[0] == 0) {
                val endSample = (startFrame + r[1]) * FRAME
                return endSample.coerceAtMost(pcm.size)
            }
            // a primeira pausa daqui não começa no ponto: ele está em fala.
            return fromSample
        }
        return fromSample
    }

    /**
     * INT-33 — fim da primeira pausa (>=300 ms) que termina estritamente antes
     * de [beforeSample] e depois de [fromSample]. Serve para encurtar a janela
     * de uma nova tentativa sem trocar o início: o corte continua numa pausa,
     * nunca no meio de fala, e a janela deixa de atravessar o trecho em que a
     * repetição anterior terminou. `null` quando não existe pausa menor.
     */
    fun shorterPauseEnd(pcm: FloatArray, fromSample: Int, beforeSample: Int): Int? {
        val totalFrames = pcm.size / FRAME
        val endFrame = minOf(totalFrames, beforeSample / FRAME)
        val startFrame = (fromSample / FRAME).coerceIn(0, endFrame)
        if (endFrame - startFrame < MIN_PAUSE_FRAMES) return null
        val dbs = frameDbs(pcm, startFrame, endFrame)
        val thr = limiar(dbs)
        val quiet = BooleanArray(dbs.size) { dbs[it] <= thr }
        var achado: Int? = null
        for (r in runs(quiet, MIN_PAUSE_FRAMES)) {
            val fim = (startFrame + r[1]) * FRAME
            if (fim > fromSample && fim < beforeSample) {
                achado = fim
                break
            }
        }
        return achado
    }

    /**
     * INT-33 — true quando [fromSample,toSample) é apenas silêncio: digital
     * (pico abaixo de 1e-4, como em `WhisperOrtPcm`) ou todos os quadros
     * classificados como quietos pelo limiar adaptativo do bloco inteiro.
     * O limiar no bloco inteiro evita o falso "tem fala" de um resto
     * inteiramente silencioso isolado do restante do áudio.
     */
    fun isOnlySilence(pcm: FloatArray, fromSample: Int, toSample: Int): Boolean {
        val ini = fromSample.coerceIn(0, pcm.size)
        val fim = toSample.coerceIn(ini, pcm.size)
        if (fim <= ini) return true
        var pico = 0f
        for (i in ini until fim) {
            val v = kotlin.math.abs(pcm[i])
            if (v > pico) pico = v
        }
        if (pico < 1e-4f) return true
        val totalFrames = pcm.size / FRAME
        if (totalFrames <= 0) return false
        val dbs = frameDbs(pcm, 0, totalFrames)
        val thr = limiar(dbs)
        val primeiro = ini / FRAME
        val ultimo = minOf(fim / FRAME, totalFrames)
        for (f in primeiro until ultimo) {
            if (dbs[f] > thr) return false
        }
        // Cauda menor que um quadro: qualquer amostra relevante é conservadoramente fala.
        if (fim > ultimo * FRAME) {
            var picoCauda = 0f
            for (i in maxOf(ultimo * FRAME, ini) until fim) {
                val v = kotlin.math.abs(pcm[i])
                if (v > picoCauda) picoCauda = v
            }
            if (picoCauda >= 1e-4f) return false
        }
        return true
    }
}

/** Fábrica do motor de arquivos por modelo e rota explícita. */
object WhisperOfflineEngines {

    sealed class Open {
        data class Ready(val engine: WhisperOfflineEngine) : Open()
        data class Refused(val reason: String) : Open()
    }

    /**
     * Abre um motor para [modelId] na [route] explícita. A rota vem de
     * [WhisperLocalRoutes] (fatos do aparelho), o pacote ORT de `openVersion`
     * (nunca `active`) e a reserva fica com o chamador.
     */
    fun open(
        app: Context,
        modelId: String,
        route: PreviewBlockRoute,
        language: String = "pt",
        threads: Int = WhisperOrtRoute.threadsEfetivos(app),
        /** INT-2B §6.3 — cancelamento cooperativo da abertura (checkpoints). */
        cancelled: () -> Boolean = { false },
    ): Open {
        // INT-3A §4 — motor simulado apenas na variante de aceite (null na produção).
        AcceptanceSeams.offlineOpen(app, modelId, route, language, cancelled)?.let { return it }
        if (cancelled()) return Open.Refused("abertura cancelada")
        val model = WhisperLocalCatalog.modelFor(modelId)
            ?: return Open.Refused("modelo Whisper local desconhecido: $modelId")
        if (!WhisperLanguages.supported(language)) {
            return Open.Refused("idioma não suportado pelo Whisper: $language (use pt, en ou es)")
        }
        val facts = WhisperLocalRouteFacts.collect(app, model)
        if (cancelled()) return Open.Refused("abertura cancelada")
        val decision = WhisperLocalRoutes.decide(model, route, facts)
        if (decision.status != WhisperRouteStatus.PRONTA) {
            return Open.Refused("rota ${WhisperLocalRoutes.screenName(route)} de ${model.title}: ${decision.reason}")
        }
        return when (route) {
            PreviewBlockRoute.WHISPER_CPP -> openCpp(app, model, language, cancelled, threads)
            PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID ->
                openOrt(app, model, route, language, threads, cancelled)
        }
    }

    private fun openCpp(
        app: Context,
        model: WhisperLocalModel,
        language: String,
        cancelled: () -> Boolean,
        threads: Int = 0,
    ): Open {
        val ggml = WhisperLocalRouteFacts.ggmlFile(app, model)
            ?: return Open.Refused("ggml ausente/corrompido para ${model.title}")
        val opened = WhisperProductNative.open(ggml.absolutePath, cancelled) { msg ->
            android.util.Log.w("WhisperOfflineEngine", msg)
        }
        val generation = when (opened) {
            is WhisperProductNative.Open.Ready -> opened.generation
            is WhisperProductNative.Open.Refused ->
                return Open.Refused("abertura do ${model.title} em whisper.cpp: ${opened.reason}")
        }
        if (cancelled()) {
            WhisperProductNative.release(generation, 10_000L) { msg ->
                android.util.Log.w("WhisperOfflineEngine", msg)
            }
            return Open.Refused("abertura cancelada depois da carga do ggml")
        }
        return try {
            // INT-2C §2.5 — a porta de fala dos trechos suspeitos é a MESMA do
            // ao vivo (Silero via filterVad); ausência vira falha = trata como fala.
            val speechGate = runCatching {
                val silero = NativeDependencyManager.sileroModelFile(app)
                PreviewBlockFilterVadGate(
                    modelPath = { silero.takeIf { it.isFile && it.length() > 100_000L }?.absolutePath },
                    filterVad = { input, output, modelPath, mode, level ->
                        WhisperNative.filterVad(input, output, modelPath, mode, level)
                    },
                    tempDir = File(app.cacheDir, "whisper-offline-porta").also { it.mkdirs() },
                )
            }.getOrNull()
            Open.Ready(
                WhisperOfflineEngine(
                    modelId = model.offlineId,
                    route = PreviewBlockRoute.WHISPER_CPP,
                    language = language,
                    backend = CppOfflineBackend(
                        generation, language, app.cacheDir,
                        controller = WhisperProductNative.controller,
                        speechGate = speechGate,
                        threads = threads,
                    ),
                )
            )
        } catch (t: Throwable) {
            WhisperProductNative.release(generation, 10_000L) { msg ->
                android.util.Log.w("WhisperOfflineEngine", msg)
            }
            Open.Refused("falha ao abrir motor whisper.cpp: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun openOrt(
        app: Context,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        language: String,
        threads: Int,
        cancelled: () -> Boolean,
    ): Open {
        if (cancelled()) return Open.Refused("abertura cancelada")
        val ids = WhisperOrtModelCatalog.taskIdsPara(model.ortModel)
        val prompt = WhisperOrtPrompt.forLanguageWithTimestamps(language, ids.transcribe)
            ?: return Open.Refused(
                "Onnx RT aceita português, inglês ou espanhol; idioma recusado: $language"
            )
        val nativas = NativeDependencyManager.loadOrtRuntime(app)
        if (nativas.isFailure) {
            return Open.Refused("nativo ORT indisponível: ${nativas.exceptionOrNull()?.message}")
        }
        if (cancelled()) return Open.Refused("abertura cancelada")
        val root = File(app.filesDir, "ort-model")
        val opened = WhisperOrtPackageInstaller.openVersion(
            root,
            WhisperOrtModelCatalog.identity(model.ortModel),
            WhisperOrtModelCatalog.conjuntoPara(model.ortModel),
        )
        val pkg = when (opened) {
            is WhisperOrtPackageInstaller.Outcome.Ready -> opened.validated
            is WhisperOrtPackageInstaller.Outcome.Refused ->
                return Open.Refused("abertura da versão ${model.title}: ${opened.reason} — ${opened.detail}")
        }
        if (cancelled()) {
            runCatching { pkg.close() }
            return Open.Refused("abertura cancelada depois de abrir a versão")
        }
        try {
            WhisperOrtHtpRota.iniciar(app)
            val hardware = when (route) {
                PreviewBlockRoute.ORT_CPU -> WhisperSelectors.Hardware.CPU
                PreviewBlockRoute.ORT_NPU -> WhisperSelectors.Hardware.NPU
                PreviewBlockRoute.ORT_HYBRID -> WhisperSelectors.Hardware.HYBRID
                else -> return Open.Refused("rota não suportada pelo motor ORT: $route")
            }
            val rota = WhisperOrtRoute.rotaParaModelo(model.ortModel, hardware)
            val esperada = when (route) {
                PreviewBlockRoute.ORT_CPU -> WhisperOrtHtpAdmissao.ROTA_CPU
                PreviewBlockRoute.ORT_NPU -> WhisperOrtHtpAdmissao.ROTA_HTP
                PreviewBlockRoute.ORT_HYBRID -> WhisperOrtHtpAdmissao.ROTA_HTP_CPU
                else -> WhisperOrtHtpAdmissao.ROTA_CPU
            }
            if (rota != esperada) {
                runCatching { pkg.close() }
                return Open.Refused(
                    "rota ${WhisperLocalRoutes.screenName(route)} não admitida para ${model.title}: " +
                        "efetiva=$rota motivo=${WhisperOrtHtpRota.motivoRota()}"
                )
            }
            val identity = if (WhisperOrtHtpAdmissao.isHtp(rota)) {
                WhisperOrtHtpRota.identidadeNpu(model.ortModel).orEmpty()
            } else ""
            val snapshot = if (WhisperOrtHtpAdmissao.isHtp(rota)) {
                WhisperOrtHtpRota.snapshotDoModelo(model.ortModel)
            } else null
            val config = WhisperOrtGenerationConfig.parse(pkg.generationConfig.readText(Charsets.UTF_8))
            val vocab = JSONObject(pkg.vocab.readText(Charsets.UTF_8))
            val mapa = HashMap<String, Int>(vocab.length())
            for (key in vocab.keys()) mapa[key] = vocab.getInt(key)
            val tokenizer = WhisperOrtTokenizer.fromVocab(
                mapa, WhisperOrtModelCatalog.especiaisPara(model.ortModel),
            )
            val policy = WhisperOrtGenerationPolicy(
                prompt = prompt,
                config = config,
                timestampMode = true,
                transcribeTokenId = ids.transcribe,
                translateTokenId = ids.translate,
                noTimestampsTokenId = ids.noTimestamps,
            )
            val backend = OrtOfflineBackend(
                producer = WhisperOrtRoute.criarProdutorParaArquivo(tokenizer),
                pkg = pkg,
                policy = policy,
                threads = threads,
                rota = rota,
                identity = identity,
                snapshot = snapshot,
                params = mapOf(
                    "rota" to rota,
                    "threads" to threads,
                    "language" to language,
                    "timestamp_mode" to true,
                    "max_length" to config.maxLength,
                    "prompt_tokens" to prompt.size,
                ),
            )
            if (cancelled()) {
                runCatching { backend.close() }
                return Open.Refused("abertura cancelada depois de montar o motor ORT")
            }
            return Open.Ready(
                WhisperOfflineEngine(
                    modelId = model.offlineId,
                    route = route,
                    language = language,
                    backend = backend,
                )
            )
        } catch (t: Throwable) {
            runCatching { pkg.close() }
            return Open.Refused("falha ao abrir motor ORT: ${t.message ?: t.javaClass.simpleName}")
        }
    }
}

/** Backend ORT de arquivo: o produtor comum, com o pacote já aberto por versão. */
internal class OrtOfflineBackend(
    private val producer: WhisperOrtTranscriptionProducer,
    private val pkg: WhisperOrtPackageInstaller.Validated,
    private val policy: WhisperOrtGenerationPolicy,
    private val threads: Int,
    private val rota: String,
    private val identity: String,
    private val snapshot: WhisperNpuSnapshot.Verificado?,
    override val params: Map<String, Any?>,
    /** Injetável no teste JVM; produção usa o cache global da rota ORT. */
    private val closeCache: () -> Boolean = { WhisperOrtRoute.fecharSessoesOrt() },
) : WhisperOfflineBackend {

    private val jobId = "whisper-offline-${UUID.randomUUID()}"
    private val attempt = AtomicLong(0L)

    override val routeLabel: String = rota

    override fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk = transcribeChunk(pcm, cancel, onPartialText) {}

    override fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
        onProgress: (Int) -> Unit,
    ): WhisperOfflineChunk {
        val request = WhisperOrtTranscriptionProducer.Request(
            jobId = jobId,
            attempt = attempt.incrementAndGet(),
            pcm = pcm,
            policy = policy,
            threads = threads,
            isCancelled = cancel,
            onPartialText = onPartialText,
            onProgress = onProgress,
            rota = rota,
            identidadeNpu = identity,
            snapshotNpu = snapshot,
            aoVivo = false,
            permitirReplayCpuPorFalhaHtp = false,
            permitirReplayCpuPorReplanejado = false,
        )
        return when (val r = producer.transcribe(pkg, request)) {
            is WhisperOrtTranscriptionProducer.Outcome.Done -> {
                val t = r.transcript
                val temposFimMs = WhisperRetomadaDedupe.temposFimMs(t.text, t.windows)
                when (t.outcome) {
                    WhisperOrtOutcome.CANCELLED -> WhisperOfflineChunk.Cancelled()
                    WhisperOrtOutcome.ERROR -> WhisperOfflineChunk.Failure(
                        t.error ?: "transcriber devolveu ERROR sem detalhe",
                        phase = "transcricao",
                    )
                    WhisperOrtOutcome.PARTIAL -> {
                        // INT-32 — cobertura VERDADEIRA: o fim do último trecho
                        // fechado por tempo que o texto mantido sustenta. Antes era
                        // o fim da última janela (mesmo com o texto parado antes),
                        // e o motor pulava a fala perdida como se coberta fosse.
                        val cobertas = Math.round(
                            t.coveredSeconds * WhisperOrtFrontend.SAMPLE_RATE,
                        ).toInt().coerceIn(0, pcm.size)
                        val motivo = t.error ?: t.loopMotivo ?: when (t.stop) {
                            WhisperOrtStopReason.MAX_TOKENS -> "limite de tokens"
                            WhisperOrtStopReason.LOOP_ABORTED -> "loop repetido"
                            else -> "resultado parcial"
                        }
                        WhisperOfflineChunk.Text(
                            text = t.text,
                            route = r.rotaEfetiva,
                            replay = r.replay,
                            partial = true,
                            coveredSamples = cobertas,
                            partialReason = motivo,
                            loopAbortado = t.loopAbortado,
                            wordEndMs = temposFimMs,
                        )
                    }
                    WhisperOrtOutcome.NO_SPEECH, WhisperOrtOutcome.NO_AUDIO -> WhisperOfflineChunk.Text(
                        text = "",
                        route = r.rotaEfetiva,
                        replay = r.replay,
                        noSpeech = true,
                    )
                    WhisperOrtOutcome.SUCCESS -> WhisperOfflineChunk.Text(
                        text = t.text,
                        route = r.rotaEfetiva,
                        replay = r.replay,
                        wordEndMs = temposFimMs,
                    )
                }
            }
            is WhisperOrtTranscriptionProducer.Outcome.Cancelled -> WhisperOfflineChunk.Cancelled()
            is WhisperOrtTranscriptionProducer.Outcome.Failed -> WhisperOfflineChunk.Failure(
                reason = r.error,
                phase = if (r.origemHtp) "npu" else "transcricao",
                origemHtp = r.origemHtp,
            )
            is WhisperOrtTranscriptionProducer.Outcome.Busy -> WhisperOfflineChunk.Failure(
                "sessão ocupada: ${r.reason}", phase = "rota",
            )
            is WhisperOrtTranscriptionProducer.Outcome.Capacidade -> WhisperOfflineChunk.Failure(
                "limite de cache sem replay: ${r.motivo}", phase = "rota",
            )
            is WhisperOrtTranscriptionProducer.Outcome.Replanejado -> WhisperOfflineChunk.Failure(
                "pacote trocado durante o uso: ${r.motivo}", phase = "rota",
            )
        }
    }

    override fun close() {
        // INT-2B §2.8 — primeiro fecha as sessões (modelo sai da memória), depois
        // o registro de uso do pacote; a reserva é do chamador.
        var fechou = runCatching { closeCache() }.getOrDefault(false)
        if (!fechou) {
            // uso/compute ainda ativo: espera limitada, nunca libera o pacote antes
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!fechou && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                fechou = runCatching { closeCache() }.getOrDefault(false)
            }
            if (!fechou) {
                android.util.Log.w("WhisperOfflineEngine", "fecharSessoesOrt recusou (uso ativo); pacote nao fechado")
            }
        }
        if (fechou) runCatching { pkg.close() }
    }
}

/** Backend whisper.cpp de arquivo: a mesma sessão nativa do produto. */
internal class CppOfflineBackend(
    private val generation: Long,
    private val language: String,
    private val workDir: File,
    private val controller: WhisperSessionController,
    /** INT-6A §4.3 — threads do seletor (0 = não sobrepor a política nativa). */
    private val threads: Int = 0,
    /** Porta de fala (Silero) para os trechos suspeitos; null = falha tratada como fala. */
    private val speechGate: br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate? = null,
    /** Injetável nos testes JVM; produção cancela no nativo. */
    private val cancelNative: (Long) -> Unit = { WhisperProductNative.cancel(it) },
) : WhisperOfflineBackend {

    override val routeLabel: String = "cpp"

    override val params: Map<String, Any?> = mapOf(
        "rota" to "cpp",
        "backend" to "cpu",
        "flash_attention" to false,
        "beam_size" to 5,
        "best_of" to 5,
        "word_timestamps" to false,
        "vad_filter" to false,
        "language" to language,
        "threads" to threads,
    )

    @Volatile
    private var lastDiagnostics: WhisperOfflineDiagnostics? = null

    override fun diagnostics(): WhisperOfflineDiagnostics? = lastDiagnostics

    override fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk = WhisperOfflineChunk.Failure(
        "whisper.cpp de arquivo usa o WAV inteiro; laço de blocos não se aplica",
        phase = "transcricao",
    )

    /** Executa UMA transcrição nativa com o cancelamento cooperativo ligado. */
    private fun executar(
        wav: File,
        cancel: () -> Boolean,
        callback: WhisperNative.Callback,
        gen: Long = generation,
    ): Pair<String, String> {
        val running = AtomicBoolean(true)
        val watcher = Thread({
            while (running.get() && !cancel()) {
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (running.get() && cancel()) {
                cancelNative(generation)
            }
        }, "whisper-offline-cancel").apply {
            isDaemon = true
            start()
        }
        return try {
            // INT-6A §4.3 — o controller só aplica o pedido de threads quando
            // `threadsForJob` está armado; sem isto o whisper.cpp de arquivo
            // ignorava o valor aplicado no seletor.
            val threadsAnteriores = controller.threadsForJob
            if (threads > 0) controller.threadsForJob = { threads }
            try {
            controller.transcribeAndStatus(
                gen,
                wav.absolutePath,
                language,
                beamSize = 5,
                bestOf = 5,
                wordTimestamps = false,
                vadFilter = false,
                vadModelPath = "",
                callback = callback,
            )
            } finally {
                controller.threadsForJob = threadsAnteriores
            }
        } finally {
            running.set(false)
            watcher.interrupt()
            runCatching { watcher.join(500L) }
        }
    }

    override fun transcribeFile(
        file: File,
        info: WhisperPcm16Wav.Info,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome {
        if (cancel()) return TranscriptionOutcome.cancelled()
        lastDiagnostics = null
        val segments = ArrayList<WhisperCppGapRepair.Segment>()
        val accumulated = StringBuilder()
        fun callbackFor(dest: MutableList<WhisperCppGapRepair.Segment>): WhisperNative.Callback =
            object : WhisperNative.Callback {
                override fun onSegment(text: String, startMs: Long, endMs: Long) {
                    dest += WhisperCppGapRepair.Segment(text, startMs, endMs)
                    val t = text.trim()
                    if (t.isEmpty()) return
                    if (accumulated.isNotEmpty()) accumulated.append(' ')
                    accumulated.append(t)
                    if (cancel()) return
                    runCatching { onPartialText(accumulated.toString()) }
                }

                override fun onProgress(progresso: Int) {
                    if (!cancel()) runCatching { progress(progresso) }
                }

                override fun onNativeLog(line: String) {}
            }
        val tempFiles = ArrayList<File>()
        return try {
            val (raw, status) = executar(file, cancel, callbackFor(segments))
            if (cancel()) return TranscriptionOutcome.cancelled()
            val parsed = WhisperResultParser.parse(raw, status)
            if (parsed is WhisperTranscriptResult.Error) {
                lastDiagnostics = WhisperOfflineDiagnostics(segments = relatarSegmentos(segments))
                return TranscriptionOutcome.failure("transcricao", parsed.message)
            }
            if (parsed is WhisperTranscriptResult.Cancelled) return TranscriptionOutcome.cancelled()
            val durationMs = info.samples * 1000L / 16_000L
            val baseText = (parsed as? WhisperTranscriptResult.Success)
                ?.text?.let { WhisperCppAnnotations.strip(it) }.orEmpty()
            if (baseText.isBlank()) {
                // INT-3 §2.3 — arquivo inteiro sem texto NÃO vira "sem fala"
                // sem conferir: o Silero decide se havia fala. Com fala, tenta
                // uma vez mais na mesma rota; se continuar vazio, avisa.
                val gate = avaliarPorta(file, info, 0L, info.samples)
                val gateLabel = rotuloPorta(gate)
                if (gate is PreviewBlockGateOutcome.NoSpeech) {
                    lastDiagnostics = WhisperOfflineDiagnostics(segments = relatarSegmentos(segments))
                    return TranscriptionOutcome.noSpeech()
                }
                lastDiagnostics = WhisperOfflineDiagnostics(segments = relatarSegmentos(segments))
                val retrySegments = ArrayList<WhisperCppGapRepair.Segment>()
                val (raw2, status2) = executar(file, cancel, callbackFor(retrySegments))
                if (cancel()) return TranscriptionOutcome.cancelled()
                val parsed2 = WhisperResultParser.parse(raw2, status2)
                if (parsed2 is WhisperTranscriptResult.Error) {
                    return TranscriptionOutcome.failure("transcricao", parsed2.message)
                }
                if (parsed2 is WhisperTranscriptResult.Cancelled) return TranscriptionOutcome.cancelled()
                val text2 = (parsed2 as? WhisperTranscriptResult.Success)
                    ?.text?.let { WhisperCppAnnotations.strip(it) }.orEmpty()
                lastDiagnostics = WhisperOfflineDiagnostics(segments = relatarSegmentos(retrySegments))
                if (text2.isNotBlank()) {
                    return when (gate) {
                        is PreviewBlockGateOutcome.Failure -> TranscriptionOutcome.partial(text2).copy(
                            message = "porta de fala (Silero) falhou no arquivo 0-$durationMs ms: ${gate.reason}; " +
                                "texto refeito entrou sem confirmação",
                        )
                        else -> TranscriptionOutcome.success(text2)
                    }
                }
                val motivo = when (gate) {
                    is PreviewBlockGateOutcome.Failure ->
                        "porta de fala (Silero) falhou no arquivo 0-$durationMs ms: ${gate.reason}; " +
                            "havia fala não reconhecida (sem texto após nova tentativa)"
                    else -> "havia fala não reconhecida no arquivo 0-$durationMs ms " +
                        "(porta=${gateLabel}, sem texto após nova tentativa)"
                }
                return TranscriptionOutcome.partial("").copy(message = motivo)
            }
            val suspects = WhisperCppGapRepair.suspects(segments, durationMs)
            val replacements = arrayOfNulls<String>(suspects.size)
            val gaps = ArrayList<WhisperOfflineGap>()
            val redone = ArrayList<WhisperOfflineRedo>()
            val missing = ArrayList<WhisperCppGapRepair.Suspect>()
            val gateFailures = ArrayList<Triple<Long, Long, String>>()
            for ((i, sus) in suspects.withIndex()) {
                val ini = (sus.startMs * 16L).coerceIn(0L, info.samples)
                val fim = (sus.endMs * 16L).coerceIn(ini, info.samples)
                val count = (fim - ini).toInt()
                if (count <= 0) continue
                val slice = WhisperPcm16Wav.readSamples(file, info, ini, count)
                val slicePcm = WhisperPcm16Wav.floatsToPcm16(slice)
                val outcomePorta = avaliarPorta(slicePcm, ini, fim)
                val gateLabel = rotuloPorta(outcomePorta)
                if (outcomePorta is PreviewBlockGateOutcome.NoSpeech) {
                    gaps += WhisperOfflineGap(sus.startMs, sus.endMs, sus.kind, gateLabel, redone = false, stillEmpty = false)
                    continue
                }
                // INT-3 §2.5 — falha do Silero NÃO promove o texto refeito a
                // certo: o resultado sai parcial com o intervalo e o motivo.
                if (outcomePorta is PreviewBlockGateOutcome.Failure) {
                    gateFailures += Triple(sus.startMs, sus.endMs, outcomePorta.reason)
                }
                if (cancel()) return TranscriptionOutcome.cancelled()
                val tmp = File(workDir, "whisper-lacuna-$generation-${System.nanoTime()}.wav")
                tempFiles += tmp
                WhisperPcm16Wav.write(tmp, slicePcm)
                val cbRevisao = object : WhisperNative.Callback {
                    override fun onSegment(text: String, startMs: Long, endMs: Long) {}
                    override fun onProgress(progresso: Int) {}
                    override fun onNativeLog(line: String) {}
                }
                val (raw2, status2) = executar(tmp, cancel, cbRevisao)
                if (cancel()) return TranscriptionOutcome.cancelled()
                val parsed2 = WhisperResultParser.parse(raw2, status2)
                // INT-3 §2.4 — "[música]" e anotações parecidas não contam
                // como texto nem preenchem lacuna com fala.
                val novo = (parsed2 as? WhisperTranscriptResult.Success)
                    ?.text?.let { WhisperCppAnnotations.strip(it).trim() }.orEmpty()
                if (novo.isNotEmpty()) replacements[i] = novo
                val vazio = novo.isEmpty()
                if (vazio) missing += sus
                gaps += WhisperOfflineGap(sus.startMs, sus.endMs, sus.kind, gateLabel, redone = true, stillEmpty = vazio)
                redone += WhisperOfflineRedo(
                    sus.startMs, sus.endMs, gateLabel, novo.length, if (vazio) "vazio" else "texto",
                )
            }
            lastDiagnostics = WhisperOfflineDiagnostics(
                segments = relatarSegmentos(segments), gaps = gaps.toList(), redone = redone.toList(),
            )
            val finalText = WhisperCppGapRepair
                .splice(baseText, segments, suspects, replacements.toList()).trim()
            if (missing.isNotEmpty() || gateFailures.isNotEmpty()) {
                val motivos = ArrayList<String>()
                if (missing.isNotEmpty()) {
                    motivos += "lacuna(s) sem texto após nova tentativa: " +
                        missing.joinToString("; ") { "${it.startMs}-${it.endMs} ms" }
                }
                if (gateFailures.isNotEmpty()) {
                    motivos += "porta de fala (Silero) falhou: " +
                        gateFailures.joinToString("; ") { (a, b, reason) -> "$a-$b ms ($reason)" }
                }
                return TranscriptionOutcome.partial(finalText).copy(
                    message = motivos.joinToString("; "),
                )
            }
            return if (finalText.isBlank()) TranscriptionOutcome.noSpeech()
            else TranscriptionOutcome.success(finalText)
        } catch (t: Throwable) {
            TranscriptionOutcome.failure("transcricao", "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            for (f in tempFiles) runCatching { f.delete() }
        }
    }

    private fun avaliarPorta(file: File, info: WhisperPcm16Wav.Info, startSample: Long, endSampleExclusive: Long): PreviewBlockGateOutcome {
        val count = (endSampleExclusive - startSample).coerceAtLeast(0L)
        if (count <= 0L || count > Int.MAX_VALUE) return PreviewBlockGateOutcome.Failure("trecho de porta inválido")
        return try {
            val pcm = WhisperPcm16Wav.readPcm16(file, info, startSample, count.toInt())
            avaliarPorta(pcm, startSample, endSampleExclusive)
        } catch (t: Throwable) {
            PreviewBlockGateOutcome.Failure("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun avaliarPorta(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateOutcome {
        val gate = speechGate ?: return PreviewBlockGateOutcome.Failure("porta de fala ausente")
        return try {
            gate.evaluate(pcm16le, wsSample, weSample).outcome
        } catch (t: Throwable) {
            PreviewBlockGateOutcome.Failure("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun rotuloPorta(outcome: PreviewBlockGateOutcome): String = when (outcome) {
        PreviewBlockGateOutcome.Speech -> "Speech"
        PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
        is PreviewBlockGateOutcome.Failure -> "Failure"
    }

    private fun relatarSegmentos(segments: List<WhisperCppGapRepair.Segment>): List<WhisperOfflineSegment> =
        segments.mapIndexed { i, s ->
            WhisperOfflineSegment(i, s.startMs, s.endMs, s.text.trim().length)
        }

    override fun close() {
        WhisperProductNative.release(generation, 10_000L) { msg ->
            android.util.Log.w("WhisperOfflineEngine", msg)
        }
    }
}

/**
 * INT-3 §2.4 — anotações de som do `whisper.cpp` (`[música]`, `[risos]`,
 * `[aplausos]`, `(música)`, `♪`...) NÃO são texto transcrito.
 *
 * O modelo às vezes devolve essas marcas no lugar da fala. Elas não contam
 * como fala reconhecida, não preenchem lacuna e não entram no texto final. A
 * regra é conservadora: só remove token entre `[]`, `()`, `*` ou símbolo
 * musical cujo conteúdo seja de uma anotação conhecida; fala real entre
 * parênteses permanece.
 */
internal object WhisperCppAnnotations {
    private val TOKEN = Regex("""[\[\(*]\s*([^\[\]\(\)*]{1,80}?)\s*[\]\)*]""")
    private val NOTES = Regex("""[♪♫]+""")
    /** Palavras que, sozinhas, caracterizam um som: ao menos uma é obrigatória. */
    private val SOUND = setOf(
        "musica", "music", "cancao", "song", "cantando", "singing", "canto",
        "risos", "risada", "risadas", "laughter", "laugh", "laughs",
        "aplausos", "aplauso", "applause", "palmas", "clapping",
        "silencio", "silence",
        "inaudivel", "inaudible", "unintelligible", "ininteligivel",
        "ruido", "ruidos", "noise", "barulho", "som", "sons", "sound", "sounds",
        "tosse", "cough", "tossindo", "suspiro", "sigh", "gemido", "gemidos", "moan",
        "grito", "gritos", "scream", "choro", "crying", "vozes", "voices",
        "passaros", "birds", "vento", "wind", "batidas", "batendo", "knock", "knocking",
        "fundo", "background", "trilha", "bgm", "sfx", "efeito", "efeitos", "estatica", "static",
    )
    /** Conectivos/preposições aceitos entre palavras de som: nunca bastam sozinhos. */
    private val CONNECTORS = setOf(
        "ao", "de", "da", "do", "em", "no", "na", "com", "e", "a", "o", "as", "os",
        "um", "uma", "para", "por",
    )
    private val KNOWN = SOUND + CONNECTORS

    private fun normalizar(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()

    private fun tokenEhAnotacao(inner: String): Boolean {
        val palavras = normalizar(inner).split(Regex("""[^a-z0-9]+""")).filter { it.isNotEmpty() }
        if (palavras.isEmpty()) return false
        // Todas as palavras precisam ser conhecidas e ao menos uma tem de ser
        // de som: "(de novo)" é fala real e fica; "(música de fundo)" sai.
        return palavras.all { it in KNOWN } && palavras.any { it in SOUND }
    }

    /** Texto sem anotações de som; `""` quando só havia anotações. */
    fun strip(text: String): String {
        if (text.isBlank()) return ""
        var mudou = false
        var out = TOKEN.replace(text) { m ->
            if (tokenEhAnotacao(m.groupValues[1])) {
                mudou = true
                " "
            } else m.value
        }
        val semNotas = NOTES.replace(out) { mudou = true; " " }
        if (!mudou) return text
        out = semNotas
        return out.lines()
            .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /** `true` quando o texto é só anotação de som (não é fala reconhecida). */
    fun isOnly(text: String): Boolean = text.isNotBlank() && strip(text).isBlank()
}

/**
 * INT-2C §2.5 — detecção e encaixe dos trechos suspeitos do `whisper.cpp`
 * (sem texto no relatório; puro para calibrar e testar).
 *
 * Suspeito = lacuna de >= 3 s sem segmento (inclusive começo e fim do áudio)
 * ou segmento de >= 4 s com menos de 1 palavra por segundo de fala.
 * INT-3 §2.4 — anotações de som ([WhisperCppAnnotations]) não contam como
 * cobertura nem como palavra: a lacuna continua aberta.
 */
internal object WhisperCppGapRepair {
    data class Segment(val text: String, val startMs: Long, val endMs: Long)
    data class Suspect(val kind: String, val startMs: Long, val endMs: Long, val segmentIndex: Int)

    const val GAP_MS: Long = 3_000L
    const val LONG_SEGMENT_MS: Long = 4_000L
    const val MIN_WORDS_PER_SECOND: Double = 1.0

    fun suspects(
        segments: List<Segment>,
        audioMs: Long,
        gapMs: Long = GAP_MS,
        longSegmentMs: Long = LONG_SEGMENT_MS,
        minWordsPerSecond: Double = MIN_WORDS_PER_SECOND,
    ): List<Suspect> {
        val out = ArrayList<Suspect>()
        val limite = audioMs.coerceAtLeast(0L)
        var cursor = 0L
        var ultimoIndice = -1
        for ((i, s) in segments.withIndex()) {
            val texto = WhisperCppAnnotations.strip(s.text)
            if (texto.isBlank()) continue
            val ini = s.startMs.coerceIn(0L, limite)
            if (ini - cursor >= gapMs) out += Suspect("lacuna", cursor, ini, ultimoIndice)
            cursor = maxOf(cursor, s.endMs.coerceIn(0L, limite))
            ultimoIndice = i
        }
        if (limite - cursor >= gapMs) out += Suspect("lacuna", cursor, limite, ultimoIndice)
        for ((i, s) in segments.withIndex()) {
            val texto = WhisperCppAnnotations.strip(s.text)
            if (texto.isBlank()) continue
            val dur = s.endMs - s.startMs
            if (dur >= longSegmentMs) {
                val words = texto.trim().split(Regex("\\s+")).count { it.isNotBlank() }
                val wps = words.toDouble() / (dur / 1000.0)
                if (wps < minWordsPerSecond) out += Suspect("segmento_longo", s.startMs, s.endMs, i)
            }
        }
        return out.sortedBy { it.startMs }
    }

    fun splice(
        rawText: String,
        segments: List<Segment>,
        suspects: List<Suspect>,
        replacements: List<String?>,
    ): String {
        val cleanRaw = WhisperCppAnnotations.strip(rawText)
        if (suspects.isEmpty()) return cleanRaw
        val leading = StringBuilder()
        val after = HashMap<Int, StringBuilder>()
        val replace = HashMap<Int, String>()
        for ((i, sus) in suspects.withIndex()) {
            val rep = WhisperCppAnnotations.strip(replacements.getOrNull(i).orEmpty()).trim()
            if (rep.isEmpty()) continue
            if (sus.kind == "lacuna") {
                if (sus.segmentIndex < 0) {
                    if (leading.isNotEmpty()) leading.append(' ')
                    leading.append(rep)
                } else {
                    val b = after.getOrPut(sus.segmentIndex) { StringBuilder() }
                    if (b.isNotEmpty()) b.append(' ')
                    b.append(rep)
                }
            } else {
                replace[sus.segmentIndex] = rep
            }
        }
        if (leading.isEmpty() && after.isEmpty() && replace.isEmpty()) return cleanRaw
        val parts = ArrayList<String>()
        if (leading.isNotEmpty()) parts += leading.toString()
        for ((i, s) in segments.withIndex()) {
            val clean = WhisperCppAnnotations.strip(s.text)
            val use = replace[i]?.takeIf { it.isNotBlank() } ?: clean
            if (use.isNotEmpty()) parts += use
            after[i]?.let { if (it.isNotEmpty()) parts += it.toString() }
        }
        return parts.joinToString("\n").trim()
    }
}
