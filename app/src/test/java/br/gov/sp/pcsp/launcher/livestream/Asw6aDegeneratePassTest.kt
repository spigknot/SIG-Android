package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW6A §5.3 — passada degenerada no teto vira espera (máximo 2 seguidas) sem
 * despejar em `forced` nem alterar `prevTail`. O default (NONE) não muda.
 * Mutantes: no-op ilimitado (deve ser detectado) e silêncio mascarado (a guarda
 * de evidência de fala precisa continuar valendo; F-SILENCIO segue NO_SPEECH).
 */
class Asw6aDegeneratePassTest {

    private fun word(s: String, a: Long, b: Long) = Word(s, s, 0, a, b)

    private fun stBase(): StreamState {
        val st = StreamState()
        st.prevTail = listOf(word("cauda", 64_000L, 80_000L))
        st.pendingDiv = listOf(word("pendente", 48_000L, 64_000L))
        st.forced.add(word("forcada", 32_000L, 48_000L))
        st.forcedInWindow.add(word("forcada", 32_000L, 48_000L))
        return st
    }

    private fun input(
        mutant: Mutant,
        loopAborted: Boolean = false,
        words: List<String> = listOf("oi"),
        segments: List<SegmentTime> = listOf(SegmentTime("oi", 0.0, 16_000.0)),
        evidence: List<Evidence> = emptyList(),
        evidenceAbs: List<Evidence>? = null,
        we: Long = 16_000L * 16L,
    ): PassInput = PassInput(
        generation = 1, wsSample = 0L, weSample = we,
        words = words, segments = segments, reason = Reason.STREAMING,
        evidence = evidence, evidenceAbs = evidenceAbs, declaredLevel = "SEGMENT",
        decodeEndSample = we, decodeHadPad = false, mutant = mutant,
        wordTimes = emptyList(), passIndex = 0, loopAborted = loopAborted,
    )

    private fun snapshot(st: StreamState) = Triple(
        st.forced.map { it.surface }, st.prevTail.map { it.surface }, st.pendingDiv.map { it.surface },
    )

    @Test
    fun duasDegeneradasSeguidasSaoEsperaENaoAlteramForcedNemPrevTail() {
        val st = stBase()
        val before = snapshot(st)
        val r1 = onPass(st, input(Mutant.ASW6A_DEGENERATE_HOLD))
        assertTrue("1ª degenerada vira espera", r1.degenerateHold && r1.deferred)
        assertEquals("não despeja em forced", before, snapshot(st))
        assertEquals(1, st.degenerateHeld)
        val r2 = onPass(st, input(Mutant.ASW6A_DEGENERATE_HOLD))
        assertTrue("2ª degenerada ainda é espera", r2.degenerateHold)
        assertEquals("segue sem tocar forced/prevTail", before, snapshot(st))
        assertEquals(2, st.degenerateHeld)
        val r3 = onPass(st, input(Mutant.ASW6A_DEGENERATE_HOLD))
        assertFalse("3ª degenerada volta ao caminho normal", r3.degenerateHold)
        assertEquals(1, st.degenerateNormalAfterLimit)
    }

    @Test
    fun loopAbortadoNoTetoTambemViraEspera() {
        val st = stBase()
        val before = snapshot(st)
        val r = onPass(st, input(Mutant.ASW6A_DEGENERATE_HOLD, loopAborted = true,
            words = listOf("a", "b", "c"), segments = listOf(SegmentTime("a b c", 0.0, 16_000.0))))
        assertTrue(r.degenerateHold)
        assertEquals(before, snapshot(st))
    }

    @Test
    fun defaultNaoTrataDegeneradaComoEspera() {
        val st = stBase()
        val r = onPass(st, input(Mutant.NONE))
        assertFalse("fora da variante o caminho é o de antes", r.degenerateHold)
        assertEquals(0, st.degenerateHeld)
    }

    @Test
    fun mutanteNoOpIlimitadoEhDetectado() {
        val st = stBase()
        repeat(5) {
            val r = onPass(st, input(Mutant.ASW6A_MUT_DEGENERATE_UNLIMITED))
            assertTrue("o mutante nunca retorna ao normal", r.degenerateHold)
        }
        assertTrue("o contador denuncia o mutante: ${st.degenerateHeld}", st.degenerateHeld >= 5)
        assertEquals(0, st.degenerateNormalAfterLimit)
    }

    @Test
    fun silencioRealNaoEhMascaradoESegueNoSpeech() {
        val silencio = listOf(Evidence.silence(0L, 16_000L * 16L))
        for (variant in listOf(Mutant.NONE, Mutant.ASW6A_DEGENERATE_HOLD)) {
            val st = StreamState()
            val r = onPass(st, input(variant, words = emptyList(), segments = emptyList(),
                evidence = silencio, evidenceAbs = silencio))
            assertFalse("passada vazia em silêncio não é degenerada", r.degenerateHold)
            assertEquals("F-SILENCIO continua NO_SPEECH", "NO_SPEECH", finalize(st, null, 0))
        }
    }

    @Test
    fun silencioComPalavraFantasmaNaoEhDegeneradoSemEvidenciaDeFala() {
        val silencio = listOf(Evidence.silence(0L, 16_000L * 16L))
        val st = StreamState()
        val r = onPass(st, input(Mutant.ASW6A_DEGENERATE_HOLD,
            words = listOf("oi"), segments = listOf(SegmentTime("oi", 0.0, 16_000.0)),
            evidence = silencio, evidenceAbs = silencio))
        assertFalse("sem evidência de fala, a guarda não classifica como degenerada", r.degenerateHold)
        assertEquals(0, st.degenerateHeld)
    }

    @Test
    fun mutanteSilencioMascaradoEhDetectado() {
        val silencio = listOf(Evidence.silence(0L, 16_000L * 16L))
        val st = StreamState()
        val r = onPass(st, input(Mutant.ASW6A_MUT_SILENCE_MASK,
            words = emptyList(), segments = emptyList(), evidence = silencio, evidenceAbs = silencio))
        assertTrue("o mutante mascara o silêncio real", r.degenerateHold)
    }
}
