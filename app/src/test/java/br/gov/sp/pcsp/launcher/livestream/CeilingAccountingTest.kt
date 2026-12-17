package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5C §2.3 — **contabilidade do N1-A**: `ceiling_separated=10` contra
 * `forced_words=26`.
 *
 * O recibo somava `holdCeilingSeparatedWords + schedSeparatedWords` e deixava de
 * fora as palavras despejadas em `forced[]` pelo caminho genérico do teto
 * (`applyCeilingSeparation`, 16 s). No N1-A, as duas passadas forçadas são
 * janelas de 16 s: as 16 palavras restantes vinham desse caminho, sem contador.
 *
 * Este caso força `applyCeilingSeparation` numa passada de 16 s (nível SEGMENT)
 * e exige que `ceiling_separated` do recibo contabilize o despejo: o recibo tem
 * de reconciliar com `forced_words` (aqui 5 = 5 = 5).
 */
class CeilingAccountingTest {

    private fun seg(s: String, aMs: Long, bMs: Long): SegmentTime =
        SegmentTime(s, aMs.toDouble(), bMs.toDouble())

    @Test
    fun despejoDoTetoEntraNoCeilingSeparatedDoRecibo() {
        val st = StreamState()
        val words = listOf("um", "dois", "tres", "quatro", "cinco")
        val inp = PassInput(
            generation = 1,
            wsSample = 0L,
            weSample = 16_000L * 16,
            words = words,
            segments = listOf(seg("um dois", 0, 4_000), seg("tres quatro cinco", 4_000, 8_000)),
            reason = Reason.STREAMING,
            declaredLevel = "SEGMENT",
            decodeEndSample = 16_000L * 16,
        )
        val r = onPass(st, inp)
        assertTrue("o teto despeja as palavras elegíveis", r.forced)
        assertEquals(5, r.deltaForced.size)
        assertEquals(5, st.forced.size)
        // Contador novo: o despejo do teto genérico é separação do teto.
        assertEquals(5, st.ceilingDumpedWords)

        val receipt = LiveStopReceipt.of(
            st = st,
            clickToTerminalS = 0.0,
            finalPass = null,
            inflight = LiveInflightReceipt.absent(),
            coverageGaps = 0,
        )
        assertEquals(
            "ceiling_separated tem de reconciliar com as palavras forçadas pelo teto",
            st.forced.size,
            receipt.ceilingSeparated,
        )
        assertEquals(5, receipt.ceilingSeparated)
        assertEquals(5, receipt.forcedWords)
    }
}
