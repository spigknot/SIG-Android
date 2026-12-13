package br.gov.sp.pcsp.launcher

/** Nucleo TDT do Parakeet (decoder LSTM + joint) sobre um [Stepper] injetavel.
 *
 * Porte do `tdtDecode` nao-fundido da bancada: blank avanca pela duracao
 * predita; token nao-blank alimenta o decoder; duracao zero repetida 10x no
 * mesmo frame forca avanco de 1 (guarda de progresso); empate de logit fica
 * com o menor id (argmax estrito). Logits nao-finitos falham limpo.
 */
class ParakeetTdt(private val stepper: Stepper, private val onToken: ((Int) -> Unit)? = null) {

    /** Tensorial real (ORT) ou roteiro de teste, abstrato neste nucleo. */
    interface Stepper {
        /** (decoder_out, h_out, c_out) para o token corrente. */
        fun decoder(token: Int, h: FloatArray, c: FloatArray): Triple<FloatArray, FloatArray, FloatArray>

        /** Logits [8198] do joint para o frame do encoder e a saida do decoder. */
        fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray
    }

    /** Token nao-blank emitido (frame/duracao no TDT). */
    data class Tok(val id: Int, val frame: Int, val dur: Int)

    /** Desfecho do decode; `failed`/`cancelled` nunca viram texto. */
    data class Outcome(
        val tokens: List<Tok>,
        val forcedAdvances: Int,
        val failed: Boolean = false,
        val cancelled: Boolean = false,
        val error: String = ""
    )

    fun decode(encOut: FloatArray, validFrames: Int, cancel: () -> Boolean): Outcome {
        val encFrames = if (HIDDEN == 0) 0 else encOut.size / HIDDEN
        val nv = validFrames.coerceIn(0, encFrames)
        var h = FloatArray(LSTM_LAYERS * HIDDEN)
        var c = FloatArray(LSTM_LAYERS * HIDDEN)
        val (initialDecOut, initH, initC) = stepper.decoder(DEC_START, h, c)
        var decOut = initialDecOut
        h = initH
        c = initC

        val tokens = mutableListOf<Tok>()
        val cap = 10 * ENC_FRAMES * 4
        val encFrame = FloatArray(HIDDEN)
        var t = 0
        var nonBlankNoFrame = 0
        var forced = 0
        while (t < nv && tokens.size < cap) {
            if (cancel()) return Outcome(tokens, forced, cancelled = true)
            encOut.copyInto(encFrame, 0, t * HIDDEN, (t + 1) * HIDDEN)
            val logits = stepper.joint(encFrame, decOut)
            if (logits.size < JOINT_OUT || logits.take(JOINT_OUT).any { it.isNaN() || it.isInfinite() }) {
                return Outcome(emptyList(), forced, failed = true, error = "logits NaN/infinitos no joint")
            }
            val predToken = argmax(logits, 0, VOCAB_SIZE)
            val predDur = argmax(logits, VOCAB_SIZE, JOINT_OUT) - VOCAB_SIZE
            if (predToken == VOCAB_SIZE - 1) {
                t += if (predDur > 0) predDur else 1
                nonBlankNoFrame = 0
            } else {
                tokens += Tok(predToken, t, predDur)
                onToken?.invoke(predToken)
                val (nextDecOut, nextH, nextC) = stepper.decoder(predToken, h, c)
                decOut = nextDecOut
                h = nextH
                c = nextC
                if (predDur > 0) {
                    t += predDur
                    nonBlankNoFrame = 0
                } else {
                    nonBlankNoFrame++
                    if (nonBlankNoFrame >= 10) {
                        t += 1
                        nonBlankNoFrame = 0
                        forced++
                    }
                }
            }
        }
        return Outcome(tokens, forced)
    }

    companion object {
        const val VOCAB_SIZE = 8193
        const val NUM_DURATIONS = 5
        const val JOINT_OUT = VOCAB_SIZE + NUM_DURATIONS
        const val LSTM_LAYERS = 2
        const val HIDDEN = 640
        const val DEC_START = 8192
        const val BLANK = VOCAB_SIZE - 1
        const val ENC_FRAMES = 165

        /** Argmax estrito: empate fica com o primeiro (menor id). */
        fun argmax(values: FloatArray, from: Int, to: Int): Int {
            var best = from
            var bestValue = values[from]
            for (i in from + 1 until to) {
                if (values[i] > bestValue) {
                    bestValue = values[i]
                    best = i
                }
            }
            return best
        }
    }
}
