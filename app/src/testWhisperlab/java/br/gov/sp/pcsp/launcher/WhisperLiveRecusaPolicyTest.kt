package br.gov.sp.pcsp.launcher

import org.junit.Assert.*
import org.junit.Test

/**
 * O1-R1 B1 (DEF-ORT-008) — RED primeiro: o status final do ao vivo nunca pode
 * engolir o motivo da recusa de carga com "finalizada".
 */
class WhisperLiveRecusaPolicyTest {

    @Test
    fun erroDeCargaSemSnapshotMostraMotivoSemTruncarENuncaFinalizada() {
        val motivo = "Prepare o pacote Onnx RT de whisper-tiny pela transcrição de arquivo: IDENTIDADE: versao ativa e outra"
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.LOAD,
            outcome = LiveJobOutcome.ERROR,
            motivo = motivo,
            temSnapshot = false,
            linhaSnapshot = null,
        )
        assertTrue("deve conter o motivo integral", texto.contains(motivo))
        assertFalse("nunca finalizada sem model_ready", texto.contains("finalizada", ignoreCase = true))
    }

    @Test
    fun cancelamentoDuranteCargaContinuaCancelado() {
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.LOAD,
            outcome = LiveJobOutcome.CANCELLED,
            motivo = "cancel durante a carga: cancel/stop durante a carga",
            temSnapshot = false,
            linhaSnapshot = null,
        )
        assertTrue(texto.contains("cancel", ignoreCase = true))
        assertFalse(texto.contains("finalizada", ignoreCase = true))
    }

    @Test
    fun terminoComSnapshotUsaLinhaDoSnapshot() {
        val linha = "Ao vivo 12.0s — sucesso: trechos=3 falhas=0 semFala=1 cancelados=0 zeroDigitalIgnorados=0 | amostras ok=1 silencio=0 falha=0 canceladas=0 perdidas=0+0 | janela unico=0 contexto=0"
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.TEARDOWN,
            outcome = LiveJobOutcome.SUCCESS,
            motivo = "ok",
            temSnapshot = true,
            linhaSnapshot = linha,
        )
        assertEquals(linha, texto)
    }

    @Test
    fun terminoSemSnapshotAposSucessoMantemFinalizada() {
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.TEARDOWN,
            outcome = LiveJobOutcome.SUCCESS,
            motivo = "ok",
            temSnapshot = false,
            linhaSnapshot = null,
        )
        assertTrue(texto.contains("finalizada", ignoreCase = true))
    }

    @Test
    fun recusaNpuIncluiMotivoDaAdmissaoSemTruncar() {
        val motivo = "Onnx RT: hardware NPU indisponível para whisper-large-v3-turbo."
        val motivoNpu = "FALHAS_CONSECUTIVAS memoria=3 detalhe=qualquer"
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.LOAD,
            outcome = LiveJobOutcome.ERROR,
            motivo = motivo,
            temSnapshot = false,
            linhaSnapshot = null,
            motivoNpu = motivoNpu,
        )
        assertTrue(texto.contains(motivo))
        assertTrue(texto.contains("FALHAS_CONSECUTIVAS"))
        assertFalse(texto.contains("finalizada", ignoreCase = true))
    }

    @Test
    fun recusaNpuSemMotivoExtraNaoQuebra() {
        val motivo = "Onnx RT: hardware NPU indisponível para whisper-large-v3-turbo."
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.LOAD,
            outcome = LiveJobOutcome.ERROR,
            motivo = motivo,
            temSnapshot = false,
            linhaSnapshot = null,
            motivoNpu = null,
        )
        assertTrue(texto.contains(motivo))
    }

    @Test
    fun fronteiraRecusaAposModelReadyNaoUsaTextoDeCarga() {
        // Recusa depois do model_ready (fase CAPTURE) com snapshot: manda snapshot.
        val linha = "Ao vivo 5.0s — cancelado: trechos=1 falhas=0 semFala=0 cancelados=1 zeroDigitalIgnorados=0 | amostras ok=0 silencio=0 falha=0 canceladas=10 perdidas=0+0 | janela unico=0 contexto=0 (teardown: backlog descartado explicitamente)"
        val texto = WhisperLiveRecusaPolicy.textoFinal(
            fase = LiveJobPhase.CAPTURE,
            outcome = LiveJobOutcome.CANCELLED,
            motivo = "cancel durante a carga: tardio",
            temSnapshot = true,
            linhaSnapshot = linha,
        )
        assertEquals(linha, texto)
    }
}
