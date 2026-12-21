package br.gov.sp.pcsp.launcher.livestream

import java.io.Closeable

/**
 * ASW7D §2 — fonte de probabilidades do Silero VAD v6.2.0 **por janela de 512
 * amostras (32 ms)**, no mesmo caminho nativo do `whisper.cpp` que o app já
 * empacota (`whisper_vad_detect_speech_no_reset` + `whisper_vad_probs`).
 *
 * O seam é injetável: o segmentador só pede a probabilidade da janela
 * [probability] (o índice é a janela terminada antes do fim do quadro de
 * 20 ms); no PC os testes usam probabilidades seladas/injetadas e no aparelho
 * o adaptador [br.gov.sp.pcsp.launcher.WhisperSileroVadStream] chama o JNI.
 *
 * O estado LSTM é preservado entre janelas (não reinicia a cada chamada);
 * [reset] limpa o estado para uma nova sessão.
 */
interface PreviewSileroVad : Closeable {

    /** Consome PCM16LE mono 16 kHz (pode ter byte ímpar; o adaptador guarda o carry). */
    fun accept(pcm16le: ByteArray, offset: Int, length: Int)

    /** Probabilidade (0..1) da janela `windowIndex`; `NaN` se ainda não calculada. */
    fun probability(windowIndex: Long): Float

    /** Nova sessão: zera as janelas e o estado do modelo. */
    fun reset()
}
