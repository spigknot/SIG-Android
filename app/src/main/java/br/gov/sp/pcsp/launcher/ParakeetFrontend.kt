package br.gov.sp.pcsp.launcher

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Frontend de features do Parakeet: porte fiel do `ParakeetFeatureExtractor`.
 *
 * Mel slaney (librosa), pre-emphasis 0.97, STFT Hann nao-periodica com
 * center pad 256, log-mel com guarda 2^-24 e normalizacao por janela sobre
 * os frames validos (variancia amostral, +1e-5). Tabelas trigonométricas
 * sao precomputadas na construcao; a matematica e a mesma da bancada.
 */
class ParakeetFrontend {
    val melFilters: Array<FloatArray> = computeMelFilters()

    private val cosTable: DoubleArray
    private val sinTable: DoubleArray
    private val window: DoubleArray = DoubleArray(N_FFT)

    init {
        cosTable = DoubleArray(N_BINS * N_FFT)
        sinTable = DoubleArray(N_BINS * N_FFT)
        for (k in 0 until N_BINS) {
            for (t in 0 until N_FFT) {
                val angle = 2.0 * PI * k * t / N_FFT
                cosTable[k * N_FFT + t] = cos(angle)
                sinTable[k * N_FFT + t] = sin(angle)
            }
        }
        val left = (N_FFT - WIN_LENGTH) / 2
        for (i in 0 until WIN_LENGTH) {
            window[left + i] = 0.5 - 0.5 * cos(2.0 * PI * i / (WIN_LENGTH - 1))
        }
    }

    /** Log-mel `[nFrames][128]` sem normalizar. */
    fun logMel(wav: FloatArray): Array<FloatArray> {
        val n = wav.size
        val nFrames = 1 + n / HOP
        val x = DoubleArray(n)
        if (n > 0) {
            x[0] = wav[0].toDouble()
            for (i in 1 until n) {
                x[i] = wav[i] - PREEMPHASIS * wav[i - 1]
            }
        }
        val pad = N_FFT / 2
        val feats = Array(nFrames) { FloatArray(FEATURE_SIZE) }
        val buf = DoubleArray(N_FFT)
        val pow = DoubleArray(N_BINS)
        for (f in 0 until nFrames) {
            val start = f * HOP - pad
            for (t in 0 until N_FFT) {
                val idx = start + t
                val value = if (idx >= 0 && idx < n) x[idx] else 0.0
                buf[t] = value * window[t]
            }
            for (k in 0 until N_BINS) {
                var re = 0.0
                var im = 0.0
                val base = k * N_FFT
                for (t in 0 until N_FFT) {
                    val sample = buf[t]
                    re += sample * cosTable[base + t]
                    im -= sample * sinTable[base + t]
                }
                pow[k] = re * re + im * im
            }
            for (m in 0 until FEATURE_SIZE) {
                var acc = 0.0
                val filters = melFilters[m]
                for (k in 0 until N_BINS) {
                    acc += filters[k] * pow[k]
                }
                feats[f][m] = ln(acc + LOG_ZERO_GUARD).toFloat()
            }
        }
        return feats
    }

    /** Resultado normalizado + mascara (1 valido) + comprimento valido. */
    data class Result(
        val features: Array<FloatArray>,
        val mask: IntArray,
        val featuresLength: Int
    )

    /** Normaliza sobre os frames validos e mascara o padding com zero. */
    fun call(wav: FloatArray): Result {
        val feats = logMel(wav)
        val nFrames = feats.size
        val featLen = wav.size / HOP
        val validFrames = min(featLen, nFrames)
        val mean = DoubleArray(FEATURE_SIZE)
        for (f in 0 until validFrames) {
            for (m in 0 until FEATURE_SIZE) mean[m] += feats[f][m]
        }
        if (featLen > 0) {
            for (m in 0 until FEATURE_SIZE) mean[m] /= featLen
        }
        val variance = DoubleArray(FEATURE_SIZE)
        for (f in 0 until validFrames) {
            for (m in 0 until FEATURE_SIZE) {
                val d = feats[f][m] - mean[m]
                variance[m] += d * d
            }
        }
        val std = DoubleArray(FEATURE_SIZE)
        for (m in 0 until FEATURE_SIZE) {
            variance[m] /= max(1, featLen - 1)
            std[m] = sqrt(variance[m])
        }
        val mask = IntArray(nFrames)
        for (f in 0 until nFrames) {
            val valid = f < featLen
            mask[f] = if (valid) 1 else 0
            if (valid) {
                for (m in 0 until FEATURE_SIZE) {
                    feats[f][m] = ((feats[f][m] - mean[m]) / (std[m] + EPSILON)).toFloat()
                }
            } else {
                feats[f].fill(0f)
            }
        }
        return Result(feats, mask, featLen)
    }

    companion object {
        const val EPSILON = 1e-5
        val LOG_ZERO_GUARD: Double = Math.pow(2.0, -24.0)
        const val FEATURE_SIZE = 128
        const val SAMPLE_RATE = 16000
        const val HOP = 160
        const val N_FFT = 512
        const val WIN_LENGTH = 400
        const val PREEMPHASIS = 0.97
        const val N_BINS = N_FFT / 2 + 1
        const val MAX_FRAMES = 1320

        private fun hzToMel(f: Double): Double {
            val fSp = 200.0 / 3.0
            val minLogHz = 1000.0
            val minLogMel = minLogHz / fSp
            val logStep = ln(6.4) / 27.0
            return if (f >= minLogHz) {
                minLogMel + ln(max(f, 1e-12) / minLogHz) / logStep
            } else {
                f / fSp
            }
        }

        private fun melToHz(mel: Double): Double {
            val fSp = 200.0 / 3.0
            val minLogHz = 1000.0
            val minLogMel = minLogHz / fSp
            val logStep = ln(6.4) / 27.0
            return if (mel >= minLogMel) {
                minLogHz * kotlin.math.exp(logStep * (mel - minLogMel))
            } else {
                fSp * mel
            }
        }

        /** Banco mel slaney `[128][257]` em float32, como no transformers. */
        fun computeMelFilters(): Array<FloatArray> {
            val fftFreqs = DoubleArray(N_BINS) { i -> i * (SAMPLE_RATE.toDouble() / N_FFT) }
            val melPoints = DoubleArray(FEATURE_SIZE + 2)
            val melMin = hzToMel(0.0)
            val melMax = hzToMel(SAMPLE_RATE / 2.0)
            for (i in melPoints.indices) {
                val mel = melMin + (melMax - melMin) * i / (melPoints.size - 1)
                melPoints[i] = melToHz(mel)
            }
            val fdiff = DoubleArray(melPoints.size - 1) { i -> melPoints[i + 1] - melPoints[i] }
            val weights = Array(FEATURE_SIZE) { FloatArray(N_BINS) }
            for (i in 0 until FEATURE_SIZE) {
                val enorm = 2.0 / (melPoints[i + 2] - melPoints[i])
                for (j in 0 until N_BINS) {
                    val lower = -(melPoints[i] - fftFreqs[j]) / fdiff[i]
                    val upper = (melPoints[i + 2] - fftFreqs[j]) / fdiff[i + 1]
                    weights[i][j] = (max(0.0, min(lower, upper)) * enorm).toFloat()
                }
            }
            return weights
        }

        /** Achata para `[1,1320,128]` (padding zerado alem dos frames). */
        fun flatten1320(features: Array<FloatArray>): FloatArray {
            val flat = FloatArray(MAX_FRAMES * FEATURE_SIZE)
            for (i in 0 until min(MAX_FRAMES, features.size)) {
                features[i].copyInto(flat, i * FEATURE_SIZE, 0, FEATURE_SIZE)
            }
            return flat
        }

        /** Mascara `[1320]` correspondente. */
        fun padMask1320(mask: IntArray): IntArray {
            val out = IntArray(MAX_FRAMES)
            mask.copyInto(out, 0, 0, min(mask.size, MAX_FRAMES))
            return out
        }

        /** Garante 1320 frames (trunca/padding) para a entrada do encoder. */
        fun padTo1320(features: Array<FloatArray>): Array<FloatArray> {
            val out = Array(MAX_FRAMES) { FloatArray(FEATURE_SIZE) }
            for (i in 0 until min(MAX_FRAMES, features.size)) {
                features[i].copyInto(out[i])
            }
            return out
        }
    }
}
