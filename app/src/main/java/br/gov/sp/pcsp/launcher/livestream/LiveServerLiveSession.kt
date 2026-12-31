package br.gov.sp.pcsp.launcher.livestream

import java.io.ByteArrayOutputStream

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

    val phase: LiveServerPhase get() = _phase

    /** Amostras de áudio ativo recebidas até agora (a pausa do usuário não entra). */
    val totalSamples: Long get() = segmenter.samplesConsumed

    val pendingFinalCount: Int
        get() = pendingUploads.values.count { it.kind == LiveServerUploadKind.FINAL }

    /** Intervalos de áudio cujo definitivo falhou nas duas tentativas. */
    val gaps: List<LiveServerGap>
        get() = blocks.filter { it.state == LiveServerBlockState.UNCONFIRMED }.map { b ->
            LiveServerGap(
                startMs = b.startSample * 1000L / SAMPLE_RATE,
                endMs = (b.endSample ?: b.startSample) * 1000L / SAMPLE_RATE,
                reason = FAILURE_REASON,
            )
        }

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
                block.state = LiveServerBlockState.CONFIRMED
                block.finalText = result.text.trim()
                block.previewText = null
                changed = true
            }
            LiveServerUploadResult.Failure -> {
                if (block.attempts < MAX_FINAL_ATTEMPTS) {
                    block.attempts += 1
                    emitFinal(block)
                } else {
                    block.state = LiveServerBlockState.UNCONFIRMED
                }
                changed = true
            }
        }
        if (changed) listener.onChanged(this)
        if (_phase == LiveServerPhase.STOPPING && pendingFinalCount == 0) conclude()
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
        if (pendingFinalCount == 0) conclude()
    }

    /** Cancelar: não grava, não conclui com texto, não repete nada. */
    fun cancel() {
        if (_phase == LiveServerPhase.CANCELLED || _phase == LiveServerPhase.CONCLUDED) return
        _phase = LiveServerPhase.CANCELLED
        pendingUploads.clear()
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
        listener.onConcluded(this)
    }

    private fun render(b: Block): String? = when (b.state) {
        LiveServerBlockState.CONFIRMED -> b.finalText?.trim()?.takeIf { it.isNotEmpty() }
        LiveServerBlockState.UNCONFIRMED -> {
            val warning = "($FAILURE_REASON; sem transcrição " +
                "${b.startSample * 1000L / SAMPLE_RATE}-${(b.endSample ?: b.startSample) * 1000L / SAMPLE_RATE} ms)"
            val preview = b.previewText?.trim().orEmpty()
            if (preview.isEmpty()) warning else "$preview\n$warning"
        }
        else -> b.previewText?.trim()?.takeIf { it.isNotEmpty() }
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
    }

    private class PendingUpload(val blockIndex: Int, val kind: LiveServerUploadKind)

    companion object {
        const val SAMPLE_RATE: Long = 16_000L
        const val MAX_FINAL_ATTEMPTS: Int = 2
        const val FAILURE_REASON: String = "falha no servidor"
        /** Teto do trecho definitivo do ao vivo pelo servidor (30 s). */
        const val LIVE_FINAL_CHUNK_MILLIS: Long = 30_000L
    }
}

enum class LiveServerPhase { ACTIVE, STOPPING, CONCLUDED, CANCELLED }

enum class LiveServerUploadKind { FINAL, PREVIEW }

enum class LiveServerBlockState { OPEN, FINAL_PENDING, CONFIRMED, UNCONFIRMED }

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
)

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
