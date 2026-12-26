package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4B — `PARTIAL` é desfecho próprio de ponta a ponta: ACK ao Service, código
 * de retorno, ledger e export. Cada consumidor tem seu teste; o caminho antigo
 * (SUCCESS/NO_SPEECH/CANCELLED/ERROR) não muda.
 */
class TranscriptionPartialTerminalAsW4bTest {

    private fun jobAberto(ledger: TranscriptionJobLedger, gen: Long): Long {
        val jobId = ledger.beginJob("run-partial", 1, gen)
        ledger.beginAttempt(jobId, gen, "entrada-wav", "run-partial", 1)
        return jobId
    }

    // ---- consumidor 1: ACK do finalizador da gravação ----
    @Test
    fun gravacaoPublicaPartialComAckProprio() {
        val ledger = TranscriptionJobLedger()
        val jobId = jobAberto(ledger, 21L)
        val fin = GravacaoResultadoFinal(ledger, jobId, 21L)
        assertTrue(fin.publicar(JobTerminalState.PARTIAL, "ok"))
        assertEquals(JobTerminalState.PARTIAL, ledger.latest()!!.terminal)
        assertEquals("PARTIAL", fin.terminalDeAck())
        assertNotEquals("SUCCESS", fin.terminalDeAck())
        // A fronteira da gravação usa o MESMO mapeamento puro do finalizador.
        assertEquals("PARTIAL", GravacaoResultadoFinal.terminalDeAckDe(JobTerminalState.PARTIAL))
        assertEquals("SUCCESS", GravacaoResultadoFinal.terminalDeAckDe(JobTerminalState.SUCCESS))
        assertEquals("SUCCESS", GravacaoResultadoFinal.terminalDeAckDe(JobTerminalState.NO_SPEECH))
        assertEquals("CANCELLED", GravacaoResultadoFinal.terminalDeAckDe(JobTerminalState.CANCELLED))
        assertEquals("ERROR", GravacaoResultadoFinal.terminalDeAckDe(JobTerminalState.ERROR))
        assertEquals("ERROR", GravacaoResultadoFinal.terminalDeAckDe(null))
        // O caminho antigo continua mapeando NoSpeech para SUCCESS no ACK.
        val ledger2 = TranscriptionJobLedger()
        val job2 = jobAberto(ledger2, 22L)
        val fin2 = GravacaoResultadoFinal(ledger2, job2, 22L)
        assertTrue(fin2.publicar(JobTerminalState.NO_SPEECH, "no_speech"))
        assertEquals("SUCCESS", fin2.terminalDeAck())
    }

    @Test
    fun gravacaoPublicaPartialComSegmentoPreservaTexto() {
        val ledger = TranscriptionJobLedger()
        val jobId = ledger.beginJob("run-partial", 1, 23L)
        val key = ledger.beginAttempt(jobId, 23L, "entrada-wav", "run-partial", 1)
        assertNotNull(key)
        ledger.appendSegment(key!!, "texto confirmado")
        val fin = GravacaoResultadoFinal(ledger, jobId, 23L)
        assertTrue(fin.publicar(JobTerminalState.PARTIAL, "ok"))
        val r = ledger.latest()!!
        assertEquals(JobTerminalState.PARTIAL, r.terminal)
        assertEquals(TranscriptionJobResult.RC_PARTIAL, r.resultCode)
    }

    // ---- consumidor 2: Service (terminalKind) ----
    @Test
    fun serviceReconhecePartialComoAckDoWorker() {
        assertEquals(WhisperJobLifecycle.TerminalKind.WORKER_ACK, WhisperJobLifecycle.terminalKind("PARTIAL"))
        // O caminho antigo não muda.
        assertEquals(WhisperJobLifecycle.TerminalKind.WORKER_ACK, WhisperJobLifecycle.terminalKind("SUCCESS"))
        assertEquals(WhisperJobLifecycle.TerminalKind.WORKER_ACK, WhisperJobLifecycle.terminalKind("NO_SPEECH"))
        assertEquals(WhisperJobLifecycle.TerminalKind.OWNER_DECLARED, WhisperJobLifecycle.terminalKind("LIVE_TERMINAL"))
    }

    // ---- consumidor 3: código de retorno ----
    @Test
    fun partialTemCodigoDeRetornoProprioNuncaSucesso() {
        assertEquals(TranscriptionJobResult.RC_PARTIAL, TranscriptionJobResult.resultCodeOf(JobTerminalState.PARTIAL))
        assertNotEquals(TranscriptionJobResult.RC_SUCCESS, TranscriptionJobResult.resultCodeOf(JobTerminalState.PARTIAL))
        assertEquals(TranscriptionJobResult.RC_SUCCESS, TranscriptionJobResult.resultCodeOf(JobTerminalState.SUCCESS))
        assertEquals(TranscriptionJobResult.RC_NO_SPEECH, TranscriptionJobResult.resultCodeOf(JobTerminalState.NO_SPEECH))
        assertEquals(TranscriptionJobResult.RC_ERROR, TranscriptionJobResult.resultCodeOf(JobTerminalState.ERROR))
        assertEquals(TranscriptionJobResult.RC_CANCELLED, TranscriptionJobResult.resultCodeOf(JobTerminalState.CANCELLED))
    }

    // ---- consumidor 4: ledger/resultado e export ----
    @Test
    fun ledgerEExportDaoMotivoProprioAoPartial() {
        val ledger = TranscriptionJobLedger()
        val jobId = ledger.beginJob("run-partial", 1, 24L)
        val key = ledger.beginAttempt(jobId, 24L, "entrada-wav", "run-partial", 1)!!
        ledger.appendSegment(key, "a viatura segue")
        val r = ledger.publishJob(jobId, 24L, JobTerminalState.PARTIAL, "ok")!!
        assertEquals(JobTerminalState.PARTIAL, r.terminal)
        assertEquals(TranscriptionJobResult.RC_PARTIAL, r.resultCode)
        assertEquals(TextOrigin.PARTIAL, r.origin)
        assertFalse(r.werEligible)
        assertTrue(r.audit().isEmpty())
        val exp = ledger.export()
        assertEquals("a viatura segue", exp.text)
        assertTrue(exp.partial)
        assertFalse(exp.werEligible)
        assertEquals("parcial_terminal", exp.reason)
        val meta = exp.metaJson()
        assertEquals("PARTIAL", meta.getString("terminal"))
        assertEquals(TranscriptionJobResult.RC_PARTIAL, meta.getInt("rc"))
        assertFalse(meta.getBoolean("wer_eligivel"))
    }

    @Test
    fun partialSemTextoViraExportVazioExplicado() {
        val ledger = TranscriptionJobLedger()
        val jobId = ledger.beginJob("run-partial", 1, 25L)
        ledger.beginAttempt(jobId, 25L, "entrada-wav", "run-partial", 1)
        ledger.publishJob(jobId, 25L, JobTerminalState.PARTIAL, "ok")
        val exp = ledger.export()
        assertTrue(exp.empty)
        assertEquals("parcial_sem_texto", exp.reason)
        assertEquals(TranscriptionJobResult.RC_PARTIAL, exp.metaJson().getInt("rc"))
    }

    @Test
    fun finishAttemptPartialTambemTemCodigoProprio() {
        val ledger = TranscriptionJobLedger()
        val jobId = ledger.beginJob("run-partial", 1, 26L)
        val key = ledger.beginAttempt(jobId, 26L, "entrada-wav", "run-partial", 1)!!
        ledger.appendSegment(key, "texto do parcial")
        val r = ledger.finishAttempt(key, JobTerminalState.PARTIAL, "ok")!!
        assertEquals(JobTerminalState.PARTIAL, r.terminal)
        assertEquals(TranscriptionJobResult.RC_PARTIAL, r.resultCode)
        assertEquals("parcial_terminal", ledger.exportOf(r).reason)
    }

    // ---- consumidor 5: caminho antigo inalterado ----
    @Test
    fun caminhoAntigoMantemResultadoDeSucessoESemFala() {
        val ledger = TranscriptionJobLedger()
        val jobOk = ledger.beginJob("run-ok", 1, 27L)
        val keyOk = ledger.beginAttempt(jobOk, 27L, "entrada", "run-ok", 1)!!
        ledger.appendSegment(keyOk, "texto integral")
        val ok = ledger.finishAttempt(keyOk, JobTerminalState.SUCCESS, "ok")!!
        assertEquals(TranscriptionJobResult.RC_SUCCESS, ok.resultCode)
        assertEquals(TextOrigin.DECODE, ok.origin)
        assertTrue(ok.werEligible)
        assertTrue(ok.audit().isEmpty())
        assertEquals("completo", ledger.exportOf(ok).reason)

        val jobNs = ledger.beginJob("run-ns", 1, 28L)
        val keyNs = ledger.beginAttempt(jobNs, 28L, "entrada", "run-ns", 1)!!
        val ns = ledger.finishAttempt(keyNs, JobTerminalState.NO_SPEECH, "no_speech")!!
        assertEquals(TranscriptionJobResult.RC_NO_SPEECH, ns.resultCode)
        assertEquals(TextOrigin.NONE, ns.origin)
        assertEquals("sem_fala", ledger.exportOf(ns).reason)
    }
}
