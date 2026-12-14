package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina do TDT fundido (onnx-asr): frame por indice, duracao e guarda de zero. */
class ParakeetFusedTdtTest {

    /** Roteiro (frame esperado, token, duracao) para cada chamada de joint. */
    private class FusedStepper(
        private val script: ArrayDeque<Triple<Int, Int, Int>>
    ) : ParakeetTdt.Stepper {
        val decoderCalls = mutableListOf<Int>()

        override fun decoder(
            token: Int,
            h: FloatArray,
            c: FloatArray
        ): Triple<FloatArray, FloatArray, FloatArray> {
            decoderCalls += token
            return Triple(FloatArray(0), h.copyOf(), c.copyOf())
        }

        override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray =
            error("o stepper fundido recebe o indice do frame")

        override fun joint(
            encFrame: FloatArray,
            decOut: FloatArray,
            frameIndex: Int
        ): FloatArray {
            val (expectedFrame, token, duration) = script.removeFirst()
            assertEquals("frame do joint", expectedFrame, frameIndex)
            val logits = FloatArray(ParakeetTdt.JOINT_OUT)
            logits[token] = 10f
            logits[ParakeetTdt.VOCAB_SIZE + duration] = 10f
            return logits
        }
    }

    private fun tdt(stepper: ParakeetTdt.Stepper) = ParakeetTdt(
        stepper = stepper,
        encoderDim = 1024,
        lstmHidden = 640,
        maxFrames = 8
    )

    private fun encFrames(n: Int) = FloatArray(n * 1024)

    @Test
    fun fused_blankAdvancesAndTokensUseFrameIndex() {
        val stepper = FusedStepper(
            ArrayDeque(
                listOf(
                    Triple(0, 8192, 2), // blank: frame 0 -> 2
                    Triple(2, 100, 1),  // token em 2 -> 3
                    Triple(3, 200, 0),  // duracao zero: fica em 3
                    Triple(3, 201, 1),  // token em 3 -> 4
                    Triple(4, 8192, 1)  // blank -> 5 (fim)
                )
            )
        )
        val outcome = tdt(stepper).decode(encFrames(8), validFrames = 5) { false }
        assertFalse(outcome.failed)
        assertEquals(0, outcome.forcedAdvances)
        assertEquals(listOf(100, 200, 201), outcome.tokens.map { it.id })
        assertEquals(listOf(2, 3, 3), outcome.tokens.map { it.frame })
        assertEquals(listOf(8192, 100, 200, 201), stepper.decoderCalls)
    }

    @Test
    fun fused_zeroDurationTenTimesForcesAdvance() {
        val script = ArrayDeque<Triple<Int, Int, Int>>()
        repeat(10) { script.addLast(Triple(0, 300 + it, 0)) }
        script.addLast(Triple(1, 8192, 1))
        val outcome = tdt(FusedStepper(script)).decode(encFrames(4), validFrames = 2) { false }
        assertFalse(outcome.failed)
        assertEquals(10, outcome.tokens.size)
        assertEquals(1, outcome.forcedAdvances)
        assertTrue(outcome.tokens.all { it.frame == 0 })
    }

    @Test
    fun fused_nanLogitsFailCleanly() {
        val stepper = object : ParakeetTdt.Stepper {
            override fun decoder(
                token: Int,
                h: FloatArray,
                c: FloatArray
            ): Triple<FloatArray, FloatArray, FloatArray> =
                Triple(FloatArray(0), h, c)

            override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray =
                FloatArray(ParakeetTdt.JOINT_OUT) { Float.NaN }
        }
        val outcome = tdt(stepper).decode(encFrames(2), validFrames = 2) { false }
        assertTrue(outcome.failed)
        assertTrue(outcome.tokens.isEmpty())
        assertTrue(outcome.error.contains("NaN", ignoreCase = true))
    }

    @Test
    fun fused_cancelBetweenFramesStops() {
        val script = ArrayDeque<Triple<Int, Int, Int>>()
        repeat(20) { script.addLast(Triple(it, 8192, 1)) }
        var checks = 0
        val outcome = tdt(FusedStepper(script)).decode(encFrames(20), validFrames = 20) {
            checks++
            checks > 3
        }
        assertTrue(outcome.cancelled)
    }
}