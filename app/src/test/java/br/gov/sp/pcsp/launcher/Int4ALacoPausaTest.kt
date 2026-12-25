package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveDecodeFailure
import br.gov.sp.pcsp.launcher.livestream.LivePassOutcome
import br.gov.sp.pcsp.launcher.livestream.LivePassPlan
import br.gov.sp.pcsp.launcher.livestream.LivePcmWindowRead
import br.gov.sp.pcsp.launcher.livestream.LiveStreamTrace
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockEngine
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockPreviewEngine
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewPassDecode
import br.gov.sp.pcsp.launcher.livestream.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * INT-4A §2.3 — "a prévia pulada não pode deixar o laço girando sem pausa".
 *
 * Força o laço a receber passadas de prévia **puladas** (o chamador devolve
 * `PreviewPassDecode(skipped = true)` sem decodificar, como no fecho de bloco da
 * variante D). O laço precisa dormir no ócio entre as passadas, em vez de
 * girar em `continue` sem pausa.
 */
class Int4ALacoPausaTest {
    @get:Rule val temp = TemporaryFolder()

    private class SkipPreviewEngine(private val passes: Int) : PreviewBlockPreviewEngine {
        var completed = 0
        private var ticks = 0

        override fun isFinalized(): Boolean = completed >= passes
        override fun isStopRequested(): Boolean = false
        override fun isFinalApplied(): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun capturedSamples(): Long = 0L

        override fun onTick(): LivePassPlan = LivePassPlan(
            passIndex = ticks++,
            wsSample = 0L,
            weSample = 0L,
            reason = Reason.STREAMING,
            decodeEndSample = 0L,
            decodeHadPad = false,
            padSamples = 0L,
            level = "SEGMENT",
            scheduledMs = 0L,
        )

        override fun traces(): List<LiveStreamTrace> = emptyList()

        override fun onPassCompleted(
            plan: LivePassPlan,
            decode: LiveWindowDecode,
            preempted: Boolean,
            decodeStartedAtMs: Long?,
        ): LivePassOutcome? {
            completed += 1
            return LivePassOutcome(
                plan = plan,
                result = null,
                applied = false,
                previewAccepted = false,
                previewReason = "interrompida",
            )
        }

        override fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? = null
        override fun requestStop(atMs: Long) {}
        override fun noteSourceFailure() {}
        override fun cancel() {}
        override fun readWindowPcmDetailed(
            wsSample: Long,
            weSample: Long,
            padSamples: Long,
        ): LivePcmWindowRead = LivePcmWindowRead(
            bytes = ByteArray(0),
            requestedBytes = 0L,
            deliveredBytes = 0L,
            requestedSamples = 0L,
            deliveredSamples = 0L,
            padSamples = 0L,
            origin = "teste",
            alignment = "16k",
            audioCompleto = true,
            retainedFromSample = 0L,
            retainedToSample = 0L,
        )
    }

    private object NoBlocks : PreviewBlockEngine {
        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode =
            PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "teste")

        override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode =
            PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "teste")
    }

    @Test
    fun previaPuladaDormeNoOcioEmVezDeGirarSemPausa() {
        // O teste injeta o decodificador de prévia que responde "pulada" e
        // exercita só a cadência do laço.
        val session = PreviewBlockSession(temp.newFolder(), "pausa")
        val sleeps = ArrayList<Long>()
        val orchestrator = PreviewBlockOrchestrator(
            session = session,
            preview = SkipPreviewEngine(passes = 3),
            blockEngine = NoBlocks,
            previewDecoder = { _, _ ->
                PreviewPassDecode(
                    decode = LiveWindowDecode(),
                    preempted = true,
                    skipped = true,
                )
            },
            idleSleepMs = 50L,
            sleeper = { sleeps += it },
            previewEnabled = true,
            previewOnlyWhenIdle = false,
        )
        orchestrator.runLoop()
        assertTrue(
            "a prévia pulada precisa pausar o laço (dormiu ${sleeps.size} vezes)",
            sleeps.isNotEmpty(),
        )
        assertEquals("uma pausa por passada pulada", 3, sleeps.size)
        assertTrue("a pausa usa o mesmo ócio do laço", sleeps.all { it == 50L })
        session.close()
    }
}
