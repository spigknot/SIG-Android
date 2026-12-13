package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C01: nucleo TDT (blank, duracao zero, NaN) com stepper roteirizado. */
class ParakeetTdtTest {

    private class FakeStepper(
        private val script: ArrayDeque<Pair<Int, Int>>
    ) : ParakeetTdt.Stepper {
        var decCalls = 0
        override fun decoder(
            token: Int, h: FloatArray, c: FloatArray
        ): Triple<FloatArray, FloatArray, FloatArray> {
            decCalls++
            return Triple(FloatArray(ParakeetTdt.HIDDEN), h.copyOf(), c.copyOf())
        }

        override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray {
            val (token, dur) = script.removeFirst()
            val logits = FloatArray(ParakeetTdt.JOINT_OUT)
            logits[token] = 10f
            logits[ParakeetTdt.VOCAB_SIZE + dur] = 10f
            return logits
        }
    }

    private fun encFrames(n: Int) = FloatArray(n * ParakeetTdt.HIDDEN)

    @Test
    fun blankAdvancesByDuration_nonBlankEmits() {
        // blank(8192) dur=2 -> frame 2; token 100 dur=1 -> emite em 2, avanca p/ 3;
        // blank dur=1 -> frame 4 fim.
        val stepper = FakeStepper(ArrayDeque(listOf(8192 to 2, 100 to 1, 8192 to 1)))
        val outcome = ParakeetTdt(stepper).decode(encFrames(5), validFrames = 4) { false }
        assertFalse(outcome.failed)
        assertEquals(1, outcome.tokens.size)
        assertEquals(100, outcome.tokens[0].id)
        assertEquals(2, outcome.tokens[0].frame)
    }

    @Test
    fun tokenIsObservedImmediately_notAtWindowEndOrOnBlank() {
        val stepper = FakeStepper(ArrayDeque(listOf(8192 to 1, 100 to 1, 200 to 1)))
        val observed = mutableListOf<Pair<Int, Int>>()
        ParakeetTdt(stepper) { id -> observed += id to stepper.decCalls }.decode(encFrames(3), 3) { false }
        assertEquals(listOf(100 to 1, 200 to 2), observed)
    }

    @Test
    fun zeroDurationTenTimes_forcesAdvance() {
        val script = ArrayDeque<Pair<Int, Int>>()
        repeat(31) { script.addLast(200 to 0) }
        val outcome = ParakeetTdt(FakeStepper(script)).decode(encFrames(3), validFrames = 3) { false }
        assertTrue(outcome.forcedAdvances >= 1)
        assertFalse(outcome.failed)
    }

    @Test
    fun nanLogits_failCleanly() {
        val stepper = object : ParakeetTdt.Stepper {
            override fun decoder(
                token: Int, h: FloatArray, c: FloatArray
            ): Triple<FloatArray, FloatArray, FloatArray> =
                Triple(FloatArray(ParakeetTdt.HIDDEN), h, c)

            override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray =
                FloatArray(ParakeetTdt.JOINT_OUT) { Float.NaN }
        }
        val outcome = ParakeetTdt(stepper).decode(encFrames(2), validFrames = 2) { false }
        assertTrue(outcome.failed)
        assertTrue(outcome.tokens.isEmpty())
        assertTrue(outcome.error.contains("NaN", ignoreCase = true))
    }

    @Test
    fun cancelBetweenSteps_stopsWithoutPublishing() {
        val script = ArrayDeque(listOf(300 to 1, 301 to 1, 302 to 1, 303 to 1, 304 to 1))
        var checks = 0
        val outcome = ParakeetTdt(FakeStepper(script)).decode(encFrames(10), validFrames = 10) {
            checks++
            checks > 2
        }
        assertTrue(outcome.cancelled)
    }
}
