package br.gov.sp.pcsp.launcher

/**
 * R06b/R06c — `audio_ctx` PROPORCIONAL À JANELA nas PRÉVIAS do `Whisper.cpp`
 * ao vivo.
 *
 * Por que existe: até a R05 o live do `Whisper.cpp` mandava `audio_ctx = 0`
 * (default do modelo = 1.500 posições, ou seja, 30 s de encoder) para janelas
 * de 2–11 s. O encoder pagava o custo de 30 s por janela: RTF 1,0–1,7× e fila
 * crescendo (`hw=4–7`) — a reprovação do `Whisper.cpp × CPU base` em live.
 *
 * O nativo já sabe derivar o contexto das AMOSTRAS da janela
 * (`app/src/main/cpp/sig_audio_ctx.h`, `sig_audio_ctx_de_janela`) e o transporte
 * com identidade existe desde a R25 (`AttemptRequest.winMode`/`winSamples` →
 * `sig_attempt_request.h` → `transcribeOwnedReq`). O que faltava era o PRODUTO
 * pedir isso no caminho ao vivo: aqui está a decisão, PURA e testável em JVM.
 *
 * ## Onde o produto aplica `WinMode.WINDOW` (R06c + INT-3 §2.1)
 *
 * O produto pede janela **apenas nas PRÉVIAS DESCARTÁVEIS** do `Whisper.cpp`
 * (`WhisperActivity.transcribeLivePreviewCpp`, 2–8 s). É o ÚNICO sítio com
 * `audioCtxWindowSamples = amostrasParaPedido(...)`.
 *
 * Por quê: a R06b mediu o ganho (decode por janela 7.753 → 2.347 ms, 3,3×;
 * RTF p50 0,81 → 0,24), mas o contexto reduzido degenera em **loops de
 * repetição** em 2–4 de 11 janelas definitivas (WER@N2 34 % → 130 %). Na prévia
 * — que nunca entra no `LiveTextCommitter` — isso é custo aceitável: o recorte é
 * jogado fora. No TEXTO FINAL é inaceitável.
 *
 * Por isso o chunk DEFINITIVO (`transcribeLiveChunk`), o passe de reparo
 * (`transcribeLiveRepairPcm`), o stream direto do produto
 * ([WhisperCppLiveDecoder.decodeWindow], INT-3 §2.1), o bloco final e o caminho
 * de ARQUIVO continuam no default seguro (`audio_ctx = 0`, 1.500 posições). A
 * ausência de `WinMode.WINDOW` nesses caminhos é travada por teste
 * (`RevisorInt2cContraprovaTest.a_janelaDoTextoFinalUsaContextoCompleto`).
 *
 * Contrato (uma fonte só, espelhando o nativo):
 * - [amostrasDaJanela]: amostras = bytes de PCM16 mono / 2 (o WAV gravado é
 *   16 kHz s16le, então `samples.size()` no nativo é exatamente isto).
 * - [pedido]: só LIGA o modo janela quando o pedido base NÃO tem escolha
 *   explícita (contexto literal ou janela já pedida). Pedido do lab vence.
 * - [ctxDeJanela]: espelho de `sig_audio_ctx_de_janela` — `ceil(n/320)` +
 *   margem de 12,5 %, e RECUSA (0) quando não cobre o modelo. O nativo continua
 *   sendo a autoridade: ele valida de novo, aplica e registra
 *   `lab_audio_ctx_janela=`/`lab_audio_ctx_recusado`.
 * - [semJanela]: o pedido reduzido ao que NÃO é otimização. Serve para a lib
 *   antiga (sem `transcribeOwnedReq`): a janela é PERFORMANCE, não correção,
 *   então a falta dela não pode derrubar a transcrição — já um contexto literal
 *   experimental continua sendo recusado de forma tipada.
 */
object LiveAudioCtxWindow {

    /** Amostras por posição de encoder (16 kHz, hop 160, stride 2 na 1ª conv). */
    const val AMOSTRAS_POR_POSICAO: Int = 320

    /** Bytes por amostra do PCM16 mono que vai para o WAV da janela. */
    const val BYTES_POR_AMOSTRA: Int = 2

    /** Amostras PCM16 contidas em [pcmBytes]; 0 para tamanho inválido/negativo. */
    fun amostrasDaJanela(pcmBytes: Int): Long {
        if (pcmBytes <= 0) return 0L
        return (pcmBytes / BYTES_POR_AMOSTRA).toLong()
    }

    /**
     * Amostras que vão no pedido de janela, respeitando o BRAÇO DE CONTROLE do
     * lab ([WhisperLabSeams.audioCtxWindowOff]).
     *
     * Em produção [janelaLigada] é SEMPRE `true` (o seam devolve `false`), então
     * o audio_ctx acompanha a janela **do sítio que chamar** — no produto, só a
     * PRÉVIA descartável (`transcribeLivePreviewCpp`). O chunk definitivo nem
     * chama esta função: ele fica no default seguro (R06c, zero loops de
     * repetição no texto final). No lab, `false` reproduz o comportamento
     * medido na R05 (`audio_ctx = 0`, 30 s fixos) no MESMO binário — é o que
     * permite comparar antes × depois sem trocar de build.
     */
    fun amostrasParaPedido(pcmBytes: Int, janelaLigada: Boolean): Long =
        if (janelaLigada) amostrasDaJanela(pcmBytes) else 0L

    /**
     * Liga o modo JANELA em [base] quando ele ainda não decidiu contexto.
     *
     * Devolve [base] inalterado (mesma instância) quando:
     * - [base] é null (sem dono ⇒ sem transporte), ou
     * - [amostras] <= 0 (sem janela medida: prévia vazia, caminho de arquivo), ou
     * - o pedido já é explícito (`ctxMode = LITERAL` ou `winMode = WINDOW`).
     */
    fun pedido(base: AttemptRequest?, amostras: Long): AttemptRequest? {
        if (base == null) return null
        if (amostras <= 0L) return base
        if (base.ctxMode == AttemptRequest.CtxMode.LITERAL) return base
        if (base.winMode == AttemptRequest.WinMode.WINDOW) return base
        return base.copy(
            winMode = AttemptRequest.WinMode.WINDOW,
            winSamples = amostras
        )
    }

    /** Posições de encoder que [amostras] ocupam (`ceil`), como no nativo. */
    fun posicoes(amostras: Long): Long {
        if (amostras <= 0L) return 0L
        return (amostras + AMOSTRAS_POR_POSICAO - 1) / AMOSTRAS_POR_POSICAO
    }

    /**
     * Espelho EXATO de `sig_audio_ctx_de_janela` (`sig_audio_ctx.h`).
     * 0 = sem pedido: ou a janela é inválida, ou não cabe no modelo (RECUSA —
     * executar contexto menor do que a janela perderia o meio do áudio).
     */
    fun ctxDeJanela(amostras: Long, ctxDoModelo: Int): Int {
        if (amostras <= 0L || ctxDoModelo <= 0) return 0
        val pos = posicoes(amostras)
        val margem = (pos + 7L) / 8L          // 12,5 % arredondado para cima
        val ctx = pos + margem
        if (ctx > ctxDoModelo.toLong()) return 0
        if (ctx < 1L) return 0
        return ctx.toInt()
    }

    /**
     * Remove a JANELA (otimização) do pedido, preservando todo o resto.
     *
     * É o pedido que a lib antiga consegue atender: sem `transcribeOwnedReq`
     * não há como transportar `win=window`, e a resposta honesta é o
     * `audio_ctx` default (`0`) — nunca falhar a transcrição por perder um
     * ganho de performance.
     */
    fun semJanela(pedido: AttemptRequest): AttemptRequest {
        if (pedido.winMode == AttemptRequest.WinMode.DEFAULT && pedido.winSamples == 0L) return pedido
        return pedido.copy(
            winMode = AttemptRequest.WinMode.DEFAULT,
            winSamples = 0L
        )
    }

    /** true = o pedido SÓ difere dos defaults de produção pela janela. */
    fun somenteJanela(pedido: AttemptRequest): Boolean =
        pedido.winMode == AttemptRequest.WinMode.WINDOW && semJanela(pedido).isProdDefault()
}
