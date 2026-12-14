package br.gov.sp.pcsp.launcher

/** Nucleo TDT do Parakeet (decoder LSTM + joint) sobre um [Stepper] injetavel.
 *
 * Porte do `tdtDecode` nao-fundido da bancada: blank avanca pela duracao
 * predita; token nao-blank alimenta o decoder; duracao zero repetida 10x no
 * mesmo frame forca avanco de 1 (guarda de progresso); empate de logit fica
 * com o menor id (argmax estrito). Logits nao-finitos falham limpo.
 *
 * As dimensoes sao parametricas para servir ao Parakeet Qualcomm
 * (`encoderDim == lstmHidden == 640`) e ao `decoder_joint` fundido do
 * onnx-asr (`encoderDim=1024`, `lstmHidden=640`), mantendo os defaults
 * historicos dos testes e do motor Qualcomm.
 */
class ParakeetTdt(
    private val stepper: Stepper,
    private val vocabSize: Int = VOCAB_SIZE,
    private val numDurations: Int = NUM_DURATIONS,
    private val lstmLayers: Int = LSTM_LAYERS,
    private val encoderDim: Int = HIDDEN,
    private val lstmHidden: Int = HIDDEN,
    private val decStart: Int = DEC_START,
    private val blankId: Int = BLANK,
    private val maxFrames: Int = ENC_FRAMES,
    private val onToken: ((Int) -> Unit)? = null
) {

    /** Tensorial real (ORT) ou roteiro de teste, abstrato neste nucleo. */
    interface Stepper {
        /** (decoder_out, h_out, c_out) para o token corrente. */
        fun decoder(token: Int, h: FloatArray, c: FloatArray): Triple<FloatArray, FloatArray, FloatArray>

        /** Logits do joint para o frame do encoder e a saida do decoder. */
        fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray

        /**
         * Variante com o indice do frame corrente, para steppers fundidos que
         * calculam o joint de todos os frames de uma vez (onnx-asr
         * `decoder_joint`). O default preserva os steppers de um frame.
         */
        fun joint(encFrame: FloatArray, decOut: FloatArray, frameIndex: Int): FloatArray =
            joint(encFrame, decOut)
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
        val jointOut = vocabSize + numDurations
        val encFrames = if (encoderDim == 0) 0 else encOut.size / encoderDim
        val nv = validFrames.coerceIn(0, encFrames)
        var h = FloatArray(lstmLayers * lstmHidden)
        var c = FloatArray(lstmLayers * lstmHidden)
        val (initialDecOut, initH, initC) = stepper.decoder(decStart, h, c)
        var decOut = initialDecOut
        h = initH
        c = initC

        val tokens = mutableListOf<Tok>()
        val cap = 10 * maxFrames * 4
        val encFrame = FloatArray(encoderDim)
        var t = 0
        var nonBlankNoFrame = 0
        var forced = 0
        while (t < nv && tokens.size < cap) {
            if (cancel()) return Outcome(tokens, forced, cancelled = true)
            encOut.copyInto(encFrame, 0, t * encoderDim, (t + 1) * encoderDim)
            val logits = stepper.joint(encFrame, decOut, t)
            if (logits.size < jointOut || logits.take(jointOut).any { it.isNaN() || it.isInfinite() }) {
                return Outcome(emptyList(), forced, failed = true, error = "logits NaN/infinitos no joint")
            }
            val predToken = argmax(logits, 0, vocabSize)
            val predDur = argmax(logits, vocabSize, jointOut) - vocabSize
            if (predToken == blankId) {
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
