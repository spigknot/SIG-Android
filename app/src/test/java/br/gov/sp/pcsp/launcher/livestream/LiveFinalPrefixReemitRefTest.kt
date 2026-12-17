package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sig2.asw1.Contract as RefContract
import sig2.asw1.Mutant as RefMutant
import sig2.asw1.PassInput as RefPassInput
import sig2.asw1.Reason as RefReason
import sig2.asw1.SegmentTime as RefSegmentTime
import sig2.asw1.StreamState as RefStreamState
import sig2.asw1.Word as RefWord
import sig2.asw1.onPass as refOnPass

/**
 * ASW5C §2.1 — o **mesmo** contraexemplo sintético do N1-B rodado direto no
 * núcleo de referência (`sig2.asw1`, cópia verbatim do `core-fix2`), não no
 * porte. Se a referência falha, a causa está no contrato; se passa e o porte
 * falha, a causa está na integração. Depois da correção, os dois lados passam
 * (e o diferencial de núcleo confirma a paridade célula a célula).
 */
class LiveFinalPrefixReemitRefTest {

    private fun word(s: String, aMs: Long, bMs: Long): RefWord =
        RefWord(s, RefContract.norm(s), -1, aMs * 16, bMs * 16, false, bMs - aMs, 1, false)

    private fun seg(s: String, aMs: Long, bMs: Long): RefSegmentTime =
        RefSegmentTime(s, aMs.toDouble(), bMs.toDouble())

    private fun estadoN1b(): RefStreamState {
        val st = RefStreamState()
        val committed = listOf(
            word("de", 36000, 36200),
            word("festa", 36200, 36600),
            word("e", 36600, 36700),
            word("depois", 37260, 37800),
            word("paramos", 37800, 38600),
            word("para", 38600, 39000),
            word("tomar", 39000, 39500),
            word("um", 39500, 39700),
            word("cafe", 39700, 40200),
            word("no", 40200, 40400),
            word("posto", 40400, 41000),
            word("a", 45000, 45200),
            word("tarde", 45200, 45600),
            word("terminou", 45600, 46000),
            word("sem", 46000, 46200),
            word("pressa", 46200, 46400),
            word("tudo", 46400, 46500),
        )
        st.committed.addAll(committed.map { it.copy() })
        st.committedInWindow.addAll(committed.map { it.copy() })
        return st
    }

    private fun fechoN1b(mutant: RefMutant): Pair<RefStreamState, List<String>> {
        val st = estadoN1b()
        val words = listOf("depois", "paramos", "e", "certo", "por", "hoje")
        val absoluteTimes = listOf(
            39500L to 39900L,
            39900L to 40400L,
            46700L to 46800L,
            46800L to 47000L,
            47000L to 47100L,
            47100L to 47250L,
        )
        val wt = absoluteTimes.map { (a, b) -> seg("", (a - 37260), (b - 37260)) }
        val inp = RefPassInput(
            generation = 1,
            wsSample = 37260L * 16,
            weSample = 48000L * 16,
            words = words,
            segments = listOf(seg(words.joinToString(" "), 2240, 9990)),
            reason = RefReason.FINAL_STOP,
            declaredLevel = "SEGMENT",
            decodeEndSample = 48000L * 16,
            decodeHadPad = true,
            wordTimes = wt,
            mutant = mutant,
        )
        val r = refOnPass(st, inp)
        return st to r.delta
    }

    @Test
    fun referenciaNaoDuplicaReemissaoDoPrefixo() {
        val (st, delta) = fechoN1b(RefMutant.NONE)
        assertEquals(listOf("e", "certo", "por", "hoje"), delta)
        assertFalse(
            "reemissão do prefixo não pode ser anexada: ${st.committedText()}",
            st.committedText().contains("tudo depois paramos e"),
        )
        assertTrue(st.committedText().endsWith("tudo e certo por hoje"))
        assertEquals(2, st.finalPrefixReemitDropped)
    }

    @Test
    fun referenciaMutanteCorteSoPorTextoDeixaADuplicacaoPassar() {
        val (st, delta) = fechoN1b(RefMutant.FINAL_PREFIX_TEXT_ONLY)
        assertTrue(
            "mutante text-only anexa 'depois paramos' (duplicação)",
            st.committedText().contains("tudo depois paramos e"),
        )
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue(delta.containsAll(listOf("depois", "paramos")))
    }
}
