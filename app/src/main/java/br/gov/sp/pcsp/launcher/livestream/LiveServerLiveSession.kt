package br.gov.sp.pcsp.launcher.livestream

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * INT-35 — estado puro do ao vivo do microfone vermelho pelo servidor local
 * (Granite/Nemotron).
 *
 * A Activity só orquestra: lê o AudioRecord, entrega o PCM com [feed], executa
 * os uploads que [Listener.onUpload] pede e devolve cada resultado por
 * [onUploadResult]; o resto da regra vive aqui (sem Android, sem I/O, sem
 * relógio).
 *
 * - **Corte em pausa:** reusa [PreviewBlockSegmenter] com [LiveServerCut]:
 *   fecha depois de 20 s de trecho na primeira pausa de pelo menos 0,8 s; ao
 *   chegar a 30 s volta ao silêncio de pelo menos 0,3 s mais recente dos
 *   últimos 10 s, ou ao quadro de menor energia dos últimos 2 s; o áudio
 *   depois do corte abre o trecho seguinte (partição contígua por amostras).
 * - **Fim completo:** [stop] fecha o trecho aberto e o envia como definitivo;
 *   só chama [Listener.onConcluded] quando todos os definitivos pendentes
 *   resolveram (sucesso ou falha após a nova tentativa).
 * - **Falha:** cada definitivo tem até duas tentativas. Depois da segunda
 *   falha o trecho fica não confirmado: a última prévia recebida dele fica na
 *   posição dele, o próximo trecho segue e [gaps]/[displayText] avisam o
 *   intervalo real.
 * - **Ordem:** o texto é montado pela ordem dos trechos (índice do áudio). Um
 *   resultado fora de ordem não muda o texto; uma prévia atrasada nunca
 *   substitui texto definitivo.
 * - **Prévia (t=):** PCM do trecho aberto ao atingir múltiplos de
 *   [previewIntervalMs] até `30 s - t` (mesma fórmula de antes). Só a prévia
 *   mais recente pedida para o trecho pode atualizar a prévia dele.
 * - **Silêncio:** trecho provadamente silêncio digital (todas as amostras
 *   zero; ring de 36 s para o bloco de 30 s) vira confirmado vazio, sem
 *   pedido ao servidor.
 * - **INT-36:** o PCM do trecho é liberado assim que ele confirma ou esgota as
 *   tentativas, e a sessão inteira ao concluir ou cancelar. Resposta vazia num
 *   trecho com fala (não provadamente silencioso, ou com prévia com texto) tem
 *   mais uma tentativa; se continuar vazia vira `UNCONFIRMED`, mantém a prévia e
 *   avisa o intervalo. Cancelar (inclusive na conclusão) marca os pendentes e o
 *   trecho aberto como `CANCELLED` com o intervalo, mantendo texto confirmado e
 *   prévias. Dois definitivos seguidos que falham por falta de conexão ligam
 *   [connectionWarning] sem interromper a captura.
 * - **INT-37:** a Activity roda a porta Silero por bloco só depois de uma
 *   resposta vazia do definitivo. `NoSpeech` chega como
 *   [LiveServerUploadResult.EmptyNoSpeech]: sem prévia com texto e sem fala
 *   anterior no trecho, confirma vazio sem aviso. Com fala ou prévia com
 *   texto vale a regra da INT-36, e o aviso passa a dizer que o servidor não
 *   devolveu texto — "falha no servidor" fica só para erro real
 *   (HTTP/transporte).
 * - **INT-38:** o detector tem três vereditos. Só [LiveServerSpeechVerdict.SPEECH]
 *   marca o trecho; [LiveServerSpeechVerdict.DOUBT] continua contando tentativa
 *   sem marcar fala. Dúvida seguida de `NoSpeech` confirmam vazio sem aviso;
 *   duas dúvidas, dúvida→fala, fala→`NoSpeech` e fala→dúvida avisam que o
 *   servidor não devolveu texto.
 * - **INT-40:** definitivo com texto é confirmado e mostrado na hora; em
 *   paralelo a Activity roda o detector de fala. Só `NO_SPEECH` acrescenta, na
 *   linha seguinte, `(confira: o app não detectou fala entre MM:SS e MM:SS)`
 *   (ou `H:MM:SS` a partir de uma hora) — o texto do servidor fica inteiro e
 *   sem alteração. Fala, dúvida, erro, prazo esgotado e componentes ausentes
 *   não marcam. Parar espera os vereditos pendentes; Cancelar os descarta.
 */
class LiveServerLiveSession(
    previewIntervalMs: Long = 1_000L,
    private val listener: Listener,
) {
    interface Listener {
        fun onChanged(session: LiveServerLiveSession)
        fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload)
        fun onConcluded(session: LiveServerLiveSession)
    }

    var previewIntervalMs: Long = previewIntervalMs.coerceAtLeast(1L)
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    private val segmenter: PreviewBlockSegmenter = LiveServerCut.newSegmenter()
    private val blocks = ArrayList<Block>()
    private val pendingUploads = LinkedHashMap<Long, PendingUpload>()
    private val openPcm = ByteArrayOutputStream()
    private var nextUploadId = 1L
    private var openStartSample = 0L
    private var openBlock: Block? = null
    private var lastPreviewBucketMs = 0L
    private var _phase: LiveServerPhase = LiveServerPhase.ACTIVE
    private var concludedEmitted = false
    private var consecutiveConnectionFailures = 0
    /** INT-40 — índices de trechos confirmados com texto que ainda esperam o detector. */
    private val pendingTextSpeechChecks = HashSet<Int>()

    /**
     * INT-36 §2.6 — dois trechos definitivos seguidos falharam por falta de
     * conexão (cada um esgotou as tentativas). Uma confirmação ou uma falha que
     * não seja de conexão zera a sequência; o aviso já dado fica ligado até o
     * fim da sessão (os intervalos perdidos continuam sem texto).
     */
    @Volatile var connectionWarning: Boolean = false
        private set

    val phase: LiveServerPhase get() = _phase

    /** Amostras de áudio ativo recebidas até agora (a pausa do usuário não entra). */
    val totalSamples: Long get() = segmenter.samplesConsumed

    val pendingFinalCount: Int
        get() = pendingUploads.values.count { it.kind == LiveServerUploadKind.FINAL }

    /** INT-40 — vereditos do detector ainda pendentes para definitivos com texto. */
    val pendingSpeechCheckCount: Int
        get() = pendingTextSpeechChecks.size

    /** INT-40 — trechos confirmados com texto que receberam a marca de conferência. */
    val speechMarkedCount: Int
        get() = blocks.count { it.speechMarked }

    /** PCM ainda retido pela sessão (trechos fechados + trecho aberto). */
    val retainedPcmBytes: Long
        get() = blocks.sumOf { (it.pcm?.size ?: 0).toLong() } + openPcm.size()

    /** Maior valor de [retainedPcmBytes] observado durante a sessão (recibo). */
    var peakRetainedPcmBytes: Long = 0L
        private set

    /**
     * Intervalos de áudio sem transcrição: definitivo que falhou nas duas
     * tentativas (`falha no servidor`, só erro real), definitivo com fala e
     * resposta vazia (`o servidor não devolveu texto`) ou trecho cancelado
     * (`cancelado`).
     */
    val gaps: List<LiveServerGap>
        get() = blocks.mapNotNull { b ->
            when (b.state) {
                LiveServerBlockState.UNCONFIRMED -> gapOf(b, b.gapReason ?: FAILURE_REASON)
                LiveServerBlockState.CANCELLED -> gapOf(b, CANCELLED_REASON)
                else -> null
            }
        }

    private fun gapOf(b: Block, reason: String): LiveServerGap = LiveServerGap(
        startMs = b.startSample * 1000L / SAMPLE_RATE,
        endMs = (b.endSample ?: b.startSample) * 1000L / SAMPLE_RATE,
        reason = reason,
    )

    /**
     * Texto que a tela mostra e que vai para o arquivo: por trecho, na ordem
     * do áudio. Confirmado → texto definitivo (vazio não aparece); não
     * confirmado → última prévia + aviso do intervalo; pendente/aberto → a
     * última prévia recebida daquele trecho, se houver.
     */
    val displayText: String
        get() = buildString {
            for (b in blocks) {
                val rendered = render(b) ?: continue
                if (isNotEmpty()) append('\n')
                append(rendered)
            }
        }

    val blocksInfo: List<LiveServerBlockInfo>
        get() = blocks.map { b ->
            LiveServerBlockInfo(
                index = b.index,
                startMs = b.startSample * 1000L / SAMPLE_RATE,
                endMs = b.endSample?.let { it * 1000L / SAMPLE_RATE },
                startSample = b.startSample,
                endSample = b.endSample,
                state = b.state,
                attempts = b.attempts,
                finalText = b.finalText,
                previewText = b.previewText,
                close = b.close,
                silent = b.silent,
                speechVerdict = b.speechVerdict,
                speechElapsedMs = b.speechElapsedMs,
                speechMarked = b.speechMarked,
            )
        }

    /**
     * Consome PCM16LE mono 16 kHz de áudio ativo. A Activity já descarta o que
     * é lido enquanto o usuário pausa, então o relógio da sessão é o áudio
     * ativo. Depois de [stop] ou [cancel] o áudio é ignorado.
     */
    fun feed(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= pcm.size) { "recorte inválido" }
        require(length % 2 == 0) { "PCM16 precisa de bytes pares" }
        if (_phase != LiveServerPhase.ACTIVE || length == 0) return
        openPcm.write(pcm, offset, length)
        val windows = segmenter.feed(pcm, offset, length)
        var changed = false
        for (w in windows) {
            if (closeWindow(w)) changed = true
        }
        if (maybePreview()) changed = true
        if (retainedPcmBytes > peakRetainedPcmBytes) peakRetainedPcmBytes = retainedPcmBytes
        if (changed) listener.onChanged(this)
    }

    /** True enquanto o upload ainda é útil (a Activity pode pular os obsoletos). */
    fun isUploadWanted(id: Long): Boolean {
        val pending = pendingUploads[id] ?: return false
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return false
        val block = blocks.getOrNull(pending.blockIndex) ?: return false
        return when (pending.kind) {
            LiveServerUploadKind.PREVIEW ->
                _phase == LiveServerPhase.ACTIVE && block.state == LiveServerBlockState.OPEN &&
                    block === openBlock && block.lastPreviewRequestId == id
            LiveServerUploadKind.FINAL ->
                block.state == LiveServerBlockState.FINAL_PENDING && block.pendingFinalUploadId == id
        }
    }

    fun onUploadResult(id: Long, result: LiveServerUploadResult) {
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return
        val pending = pendingUploads.remove(id) ?: return
        val block = blocks.getOrNull(pending.blockIndex) ?: return
        var changed = false
        if (pending.kind == LiveServerUploadKind.PREVIEW) {
            // Só a prévia mais recente pedida para ESTE trecho vale; um texto
            // definitivo já confirmado nunca é tocado por prévia atrasada.
            if (block.lastPreviewRequestId != id) return
            if (result is LiveServerUploadResult.Success && block.state != LiveServerBlockState.CONFIRMED) {
                val clean = result.text.trim()
                if (clean.isNotEmpty()) {
                    block.previewText = clean
                    changed = true
                }
            }
            if (changed) listener.onChanged(this)
            return
        }
        if (block.state != LiveServerBlockState.FINAL_PENDING || block.pendingFinalUploadId != id) return
        when (result) {
            is LiveServerUploadResult.Success -> {
                val clean = result.text.trim()
                if (clean.isEmpty()) {
                    // Resposta 200 vazia sem veredito do detector: dúvida.
                    handleEmptyFinal(block, LiveServerSpeechVerdict.DOUBT)
                } else {
                    confirmFinal(block, clean)
                }
                changed = true
            }
            LiveServerUploadResult.EmptyNoSpeech -> {
                handleEmptyFinal(block, LiveServerSpeechVerdict.NO_SPEECH)
                changed = true
            }
            LiveServerUploadResult.EmptySpeech -> {
                handleEmptyFinal(block, LiveServerSpeechVerdict.SPEECH)
                changed = true
            }
            LiveServerUploadResult.EmptyDoubt -> {
                handleEmptyFinal(block, LiveServerSpeechVerdict.DOUBT)
                changed = true
            }
            LiveServerUploadResult.Failure, LiveServerUploadResult.ConnectionFailure -> {
                if (block.attempts < MAX_FINAL_ATTEMPTS) {
                    block.attempts += 1
                    emitFinal(block)
                } else {
                    block.state = LiveServerBlockState.UNCONFIRMED
                    block.gapReason = FAILURE_REASON
                    block.pcm = null
                    if (result === LiveServerUploadResult.ConnectionFailure) {
                        consecutiveConnectionFailures += 1
                        if (consecutiveConnectionFailures >= 2) connectionWarning = true
                    } else {
                        consecutiveConnectionFailures = 0
                    }
                }
                changed = true
            }
        }
        if (changed) listener.onChanged(this)
        if (_phase == LiveServerPhase.STOPPING && pendingFinalCount == 0 &&
            pendingTextSpeechChecks.isEmpty()
        ) conclude()
    }

    /**
     * INT-37/INT-38 — definitivo voltou vazio. Só confirma vazio sem aviso
     * quando o veredito é `NO_SPEECH`, não há prévia com texto e este trecho
     * nunca teve fala detectada. Só `SPEECH` marca o trecho; `DOUBT` não.
     * Nos demais casos: mais uma tentativa; persistindo vazia, fica
     * `UNCONFIRMED` com o aviso próprio de resposta sem texto (nunca "falha no
     * servidor"), mantendo a prévia.
     */
    private fun handleEmptyFinal(block: Block, verdict: LiveServerSpeechVerdict) {
        if (verdict == LiveServerSpeechVerdict.SPEECH) block.speechSuspected = true
        if (verdict == LiveServerSpeechVerdict.NO_SPEECH &&
            block.previewText.isNullOrBlank() && !block.speechSuspected
        ) {
            block.state = LiveServerBlockState.CONFIRMED
            block.finalText = ""
            block.previewText = null
            block.pcm = null
            consecutiveConnectionFailures = 0
            return
        }
        if (block.attempts < MAX_FINAL_ATTEMPTS) {
            block.attempts += 1
            emitFinal(block)
        } else {
            block.state = LiveServerBlockState.UNCONFIRMED
            block.gapReason = EMPTY_RESPONSE_REASON
            block.pcm = null
            consecutiveConnectionFailures = 0
        }
    }

    private fun confirmFinal(block: Block, clean: String) {
        block.state = LiveServerBlockState.CONFIRMED
        block.finalText = clean
        block.previewText = null
        block.pcm = null
        consecutiveConnectionFailures = 0
    }

    /**
     * INT-40 — o definitivo [uploadId] (ainda FINAL_PENDING) vai voltar com
     * texto e terá o detector de fala consultado em segundo plano pela
     * Activity. Registra a espera ANTES de o texto ser confirmado: assim
     * Parar não conclui entre mostrar o texto e receber o veredito. Cancelar
     * limpa os pendentes e ignora o resultado atrasado.
     */
    fun expectSpeechCheckForTextFinal(uploadId: Long): Boolean {
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return false
        val block = blocks.firstOrNull {
            it.state == LiveServerBlockState.FINAL_PENDING && it.pendingFinalUploadId == uploadId
        } ?: return false
        if (!pendingTextSpeechChecks.add(block.index)) return false
        block.speechCheckUploadId = uploadId
        block.speechCheckPending = true
        return true
    }

    /**
     * INT-40 — veredito do detector para um definitivo que veio com texto. Só
     * [LiveServerSpeechVerdict.NO_SPEECH] marca o trecho; `SPEECH` e `DOUBT`
     * (inclusive erro, prazo ou porta/nativos ausentes) mantêm o texto como
     * veio. O veredito e o tempo ficam no bloco para o recibo; quando o último
     * pendente resolve, o Parar conclui.
     */
    fun onTextSpeechCheckResult(
        uploadId: Long,
        verdict: LiveServerSpeechVerdict,
        elapsedMs: Long,
    ): Boolean {
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return false
        val block = blocks.firstOrNull {
            it.speechCheckPending && it.speechCheckUploadId == uploadId
        } ?: return false
        block.speechCheckPending = false
        block.speechVerdict = verdict
        block.speechElapsedMs = elapsedMs
        pendingTextSpeechChecks.remove(block.index)
        if (verdict == LiveServerSpeechVerdict.NO_SPEECH) block.speechMarked = true
        listener.onChanged(this)
        if (_phase == LiveServerPhase.STOPPING && pendingFinalCount == 0 &&
            pendingTextSpeechChecks.isEmpty()
        ) conclude()
        return true
    }

    /**
     * Parar definitivo: fecha o trecho aberto (o resto do áudio vira um
     * definitivo), mantém os pendentes e só conclui quando todos resolverem.
     * Idempotente: um toque duplo não gera outro envio.
     */
    fun stop() {
        if (_phase != LiveServerPhase.ACTIVE) return
        _phase = LiveServerPhase.STOPPING
        val windows = segmenter.finish(kind = PreviewBlockClose.STOP)
        for (w in windows) closeWindow(w)
        if (pendingFinalCount == 0 && pendingTextSpeechChecks.isEmpty()) conclude()
    }

    /**
     * Cancelar: para os envios na hora, não conclui com texto e ignora
     * resultados atrasados. O trecho aberto e os definitivos pendentes ficam
     * `CANCELLED` com o intervalo avisado; texto confirmado e prévias são
     * mantidos. O PCM inteiro é liberado.
     */
    fun cancel() {
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return
        _phase = LiveServerPhase.CANCELLED
        pendingUploads.clear()
        pendingTextSpeechChecks.clear()
        val open = openBlock
        if (open != null) {
            val end = openStartSample + openPcm.size() / 2
            if (end > open.startSample) {
                open.endSample = end
                open.state = LiveServerBlockState.CANCELLED
            } else if (open.state == LiveServerBlockState.OPEN) {
                blocks.remove(open)
            }
        }
        openBlock = null
        for (b in blocks) {
            if (b.state == LiveServerBlockState.FINAL_PENDING || b.state == LiveServerBlockState.OPEN) {
                b.state = LiveServerBlockState.CANCELLED
            }
            b.pcm = null
            b.pendingFinalUploadId = -1L
            b.speechCheckPending = false
        }
        openPcm.reset()
        listener.onChanged(this)
    }

    // ------------------------------------------------------------ interno

    private fun ensureOpenBlock(): Block {
        openBlock?.let { return it }
        val created = Block(index = blocks.size, startSample = openStartSample)
        blocks.add(created)
        openBlock = created
        return created
    }

    private fun closeWindow(w: PreviewBlockWindow): Boolean {
        val block = ensureOpenBlock()
        check(block.startSample == w.wsSample) {
            "janela [${w.wsSample}, ${w.weSample}) não casa com o trecho aberto ${block.startSample}"
        }
        val full = openPcm.toByteArray()
        val n = ((w.weSample - w.wsSample) * 2L).toInt()
        check(n in 0..full.size) { "janela maior que o PCM aberto" }
        block.endSample = w.weSample
        block.close = w.close
        block.pcm = full.copyOfRange(0, n)
        val rest = full.copyOfRange(n, full.size)
        openPcm.reset()
        openPcm.write(rest)
        openStartSample = w.weSample
        openBlock = null
        lastPreviewBucketMs = 0L
        if (segmenter.isProvablySilent(w.wsSample, w.weSample)) {
            // Silêncio digital comprovado não gera pedido nem texto.
            block.silent = true
            block.state = LiveServerBlockState.CONFIRMED
            block.finalText = ""
            block.pcm = null
            return true
        }
        block.attempts = 1
        emitFinal(block)
        return true
    }

    private fun emitFinal(block: Block) {
        val id = nextUploadId++
        block.state = LiveServerBlockState.FINAL_PENDING
        block.pendingFinalUploadId = id
        pendingUploads[id] = PendingUpload(block.index, LiveServerUploadKind.FINAL)
        val end = checkNotNull(block.endSample) { "trecho fechado sem fim" }
        listener.onUpload(
            this,
            LiveServerUpload(
                id = id,
                blockIndex = block.index,
                kind = LiveServerUploadKind.FINAL,
                pcm = block.pcm ?: ByteArray(0),
                attempt = block.attempts,
                startMs = block.startSample * 1000L / SAMPLE_RATE,
                endMs = end * 1000L / SAMPLE_RATE,
                close = block.close,
            )
        )
    }

    private fun maybePreview(): Boolean {
        if (_phase != LiveServerPhase.ACTIVE) return false
        val interval = previewIntervalMs
        val cap = LIVE_FINAL_CHUNK_MILLIS - interval
        if (cap < interval) return false
        val nowSample = segmenter.samplesConsumed
        val elapsedSamples = nowSample - openStartSample
        if (elapsedSamples <= 0) return false
        val elapsedMs = elapsedSamples * 1000L / SAMPLE_RATE
        val bucket = (minOf(elapsedMs, cap) / interval) * interval
        if (bucket <= lastPreviewBucketMs) return false
        if (elapsedMs < interval) return false
        // Prévia de trecho só com silêncio digital não é pedida.
        if (segmenter.isProvablySilent(openStartSample, nowSample)) return false
        val pcm = openPcm.toByteArray()
        if (pcm.isEmpty()) return false
        lastPreviewBucketMs = bucket
        val block = ensureOpenBlock()
        val id = nextUploadId++
        block.lastPreviewRequestId = id
        pendingUploads[id] = PendingUpload(block.index, LiveServerUploadKind.PREVIEW)
        val startMs = openStartSample * 1000L / SAMPLE_RATE
        listener.onUpload(
            this,
            LiveServerUpload(
                id = id,
                blockIndex = block.index,
                kind = LiveServerUploadKind.PREVIEW,
                pcm = pcm,
                attempt = 0,
                startMs = startMs,
                endMs = startMs + elapsedMs,
                close = null,
            )
        )
        return true
    }

    private fun conclude() {
        if (_phase != LiveServerPhase.STOPPING || concludedEmitted) return
        _phase = LiveServerPhase.CONCLUDED
        concludedEmitted = true
        releaseAllPcm()
        listener.onConcluded(this)
    }

    private fun releaseAllPcm() {
        for (b in blocks) b.pcm = null
        openPcm.reset()
        openBlock = null
    }

    private fun render(b: Block): String? = when (b.state) {
        LiveServerBlockState.CONFIRMED -> {
            val text = b.finalText?.trim()?.takeIf { it.isNotEmpty() }
            if (text != null && b.speechMarked) {
                val startMs = b.startSample * 1000L / SAMPLE_RATE
                val endMs = (b.endSample ?: b.startSample) * 1000L / SAMPLE_RATE
                "$text\n${liveServerSpeechMark(startMs, endMs)}"
            } else text
        }
        LiveServerBlockState.UNCONFIRMED -> renderGap(b, b.gapReason ?: FAILURE_REASON)
        LiveServerBlockState.CANCELLED -> renderGap(b, CANCELLED_REASON)
        else -> b.previewText?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun renderGap(b: Block, reason: String): String {
        val warning = "($reason; sem transcrição " +
            "${b.startSample * 1000L / SAMPLE_RATE}-${(b.endSample ?: b.startSample) * 1000L / SAMPLE_RATE} ms)"
        val preview = b.previewText?.trim().orEmpty()
        return if (preview.isEmpty()) warning else "$preview\n$warning"
    }

    private class Block(val index: Int, val startSample: Long) {
        var endSample: Long? = null
        var close: PreviewBlockClose? = null
        var state: LiveServerBlockState = LiveServerBlockState.OPEN
        var attempts: Int = 0
        var finalText: String? = null
        var previewText: String? = null
        var pcm: ByteArray? = null
        var lastPreviewRequestId: Long = -1L
        var pendingFinalUploadId: Long = -1L
        var silent: Boolean = false
        /** INT-37 — motivo do gap quando UNCONFIRMED (null = FAILURE_REASON). */
        var gapReason: String? = null
        /** INT-38 — este trecho já teve fala explícita; `NoSpeech` posterior não o zera. */
        var speechSuspected: Boolean = false
        /** INT-40 — definitivo com texto que espera/teve o veredito do detector. */
        var speechCheckUploadId: Long = -1L
        var speechCheckPending: Boolean = false
        var speechVerdict: LiveServerSpeechVerdict? = null
        var speechElapsedMs: Long? = null
        var speechMarked: Boolean = false
    }

    private class PendingUpload(val blockIndex: Int, val kind: LiveServerUploadKind)

    companion object {
        const val SAMPLE_RATE: Long = 16_000L
        const val MAX_FINAL_ATTEMPTS: Int = 2
        const val FAILURE_REASON: String = "falha no servidor"
        /** INT-37 — resposta vazia em trecho com fala (ou em dúvida do detector). */
        const val EMPTY_RESPONSE_REASON: String = "o servidor não devolveu texto"
        const val CANCELLED_REASON: String = "cancelado"
        /** Teto do trecho definitivo do ao vivo pelo servidor (30 s). */
        const val LIVE_FINAL_CHUNK_MILLIS: Long = 30_000L
    }
}

enum class LiveServerPhase { ACTIVE, STOPPING, CONCLUDED, CANCELLED }

enum class LiveServerUploadKind { FINAL, PREVIEW }

enum class LiveServerBlockState { OPEN, FINAL_PENDING, CONFIRMED, UNCONFIRMED, CANCELLED }

/** Pedido de transcrição de um trecho (definitivo) ou da prévia do trecho aberto. */
class LiveServerUpload(
    val id: Long,
    val blockIndex: Int,
    val kind: LiveServerUploadKind,
    /** PCM16LE mono 16 kHz, exatamente as amostras do trecho (prévia: do trecho aberto). */
    val pcm: ByteArray,
    /** 1 = primeira tentativa, 2 = nova tentativa; 0 em prévia. */
    val attempt: Int,
    val startMs: Long,
    val endMs: Long,
    val close: PreviewBlockClose? = null,
) {
    val samples: Int get() = pcm.size / 2
}

sealed class LiveServerUploadResult {
    data class Success(val text: String) : LiveServerUploadResult()
    /**
     * INT-37 — o servidor devolveu 200 sem texto e a porta Silero por bloco,
     * rodada pela Activity só depois dessa resposta, disse `NoSpeech`.
     */
    data object EmptyNoSpeech : LiveServerUploadResult()
    /** INT-38 — o detector encontrou fala explícita; marca o trecho (só este veredito marca). */
    data object EmptySpeech : LiveServerUploadResult()
    /** INT-38 — porta ausente, `Failure`, exceção ou prazo: não marca fala e mantém o aviso. */
    data object EmptyDoubt : LiveServerUploadResult()
    /** Falta de conexão com o servidor (rede/timeout): conta no aviso de dois trechos seguidos. */
    object ConnectionFailure : LiveServerUploadResult()
    /** Qualquer outra falha (HTTP, resposta inválida, etc.). */
    object Failure : LiveServerUploadResult()
}

/** Intervalo de áudio que ficou sem texto definitivo confirmado. */
data class LiveServerGap(val startMs: Long, val endMs: Long, val reason: String)

/** Fotografia de um trecho para recibo/conferência. */
data class LiveServerBlockInfo(
    val index: Int,
    val startMs: Long,
    val endMs: Long?,
    val startSample: Long,
    val endSample: Long?,
    val state: LiveServerBlockState,
    val attempts: Int,
    val finalText: String?,
    val previewText: String?,
    val close: PreviewBlockClose?,
    val silent: Boolean,
    /** INT-40 — veredito do detector de fala do definitivo com texto (null = não checou). */
    val speechVerdict: LiveServerSpeechVerdict? = null,
    /** INT-40 — tempo de parede da checagem do detector, em ms. */
    val speechElapsedMs: Long? = null,
    /** INT-40 — o texto deste trecho recebeu a marca de conferência. */
    val speechMarked: Boolean = false,
)

/**
 * INT-40 — relógio do aviso de conferência: `MM:SS` (segundos truncados do
 * áudio gravado) até uma hora e `H:MM:SS` a partir de uma hora.
 */
fun liveServerMarkClock(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val sec = totalSeconds % 60L
    return if (h >= 1L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
    } else {
        String.format(Locale.US, "%02d:%02d", m, sec)
    }
}

/**
 * INT-40 — linha que acompanha, na linha seguinte, o texto do servidor quando
 * o detector de fala disse `NO_SPEECH`. O texto transcrito não é incluído.
 */
fun liveServerSpeechMark(startMs: Long, endMs: Long): String =
    "(confira: o app não detectou fala entre ${liveServerMarkClock(startMs)} e ${liveServerMarkClock(endMs)})"

/** INT-35 — valores fixados do corte do ao vivo pelo servidor local. */
object LiveServerCut {
    const val CEILING_MS: Long = 30_000L
    const val PAUSE_FLOOR_MS: Long = 20_000L
    const val MIN_PAUSE_MS: Long = 800L
    /** > teto de 30 s: o ring precisa cobrir o bloco inteiro para provar silêncio. */
    const val LOOKBACK_MS: Long = 36_000L

    fun newSegmenter(): PreviewBlockSegmenter = PreviewBlockSegmenter(
        ceilingSamples = CEILING_MS * 16L,
        floorSamples = PAUSE_FLOOR_MS * 16L,
        rule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
        minPauseSamples = MIN_PAUSE_MS * 16L,
        lookbackMs = LOOKBACK_MS,
    )
}
