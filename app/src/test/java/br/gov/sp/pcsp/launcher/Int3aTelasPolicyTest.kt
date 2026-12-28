package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-3A §3 — seam puro das correções das telas: "Refazer na CPU" preserva a
 * gravação e o texto anterior; lote refaz só células NPU do Whisper; título e
 * parcial da falha; trava em tempo de execução.
 */
class Int3aTelasPolicyTest {

    @Test
    fun refazerNaCpuSoTrocaOTextoQuandoONovoEstaCompleto() {
        val anterior = "texto anterior"
        val completo = WhisperRedCpuRetry.decide(anterior, TranscriptionOutcome.success("texto novo completo"))
        assertTrue(completo.replaceText)
        assertEquals("texto novo completo", completo.newText)
        assertEquals("Refeito na CPU.", completo.status)

        val parcial = WhisperRedCpuRetry.decide(
            anterior,
            TranscriptionOutcome.partial("texto novo ate aqui").copy(phase = "npu", message = "lacuna 1000-2000 ms"),
        )
        assertFalse("parcial não substitui o texto anterior", parcial.replaceText)
        assertEquals(null, parcial.newText)
        assertTrue(parcial.status.contains("parcial"))
        assertTrue("o texto visível usa a regra simples (INT-12 §3): '${parcial.status}'",
            parcial.status.contains("Transcrição incompleta: faltam trechos do que foi falado."))
        assertFalse("o detalhe técnico não vai para a tela: '${parcial.status}'",
            parcial.status.contains("lacuna 1000-2000 ms") || parcial.status.contains("descartada"))
        assertTrue(parcial.status.contains("Texto anterior preservado"))

        val falha = WhisperRedCpuRetry.decide(
            anterior, TranscriptionOutcome.failure("load", "modelo fora do ar"),
        )
        assertFalse(falha.replaceText)
        assertTrue(falha.status.contains("modelo fora do ar"))
        assertTrue(falha.status.contains("Texto anterior preservado"))

        val vazio = WhisperRedCpuRetry.decide(anterior, TranscriptionOutcome.success("   "))
        assertFalse("resultado vazio não apaga o texto", vazio.replaceText)

        val semFala = WhisperRedCpuRetry.decide(anterior, TranscriptionOutcome.noSpeech())
        assertFalse(semFala.replaceText)
        assertTrue(semFala.status.contains("Texto anterior preservado"))

        val cancelado = WhisperRedCpuRetry.decide(anterior, TranscriptionOutcome.cancelled())
        assertFalse(cancelado.replaceText)
        assertTrue(cancelado.status.contains("cancelado"))

        val semAnterior = WhisperRedCpuRetry.decide("", TranscriptionOutcome.failure("x", "falhou"))
        assertFalse(semAnterior.replaceText)
        assertTrue(semAnterior.status.contains("Nenhum texto anterior"))
    }

    @Test
    fun tituloDaFalhaCorrespondeAOrigemEParcialMantemOMarcador() {
        assertEquals("Falha na rota NPU", WhisperFailurePolicy.title("npu"))
        assertEquals("Whisper local indisponível", WhisperFailurePolicy.title("load"))
        assertEquals("Whisper local indisponível", WhisperFailurePolicy.title("abertura"))
        assertEquals("Falha na transcrição local", WhisperFailurePolicy.title("transcricao"))
        assertEquals("Falha na transcrição local", WhisperFailurePolicy.title("sessao"))
        assertEquals("Falha na transcrição local", WhisperFailurePolicy.title(""))
        assertTrue(
            WhisperFailurePolicy.partialStatus("npu", "npu caiu no meio")
                .startsWith("Transcrição parcial: npu caiu no meio"),
        )
        assertTrue(
            WhisperFailurePolicy.partialStatus("", "").startsWith("Transcrição parcial: falha desconhecida"),
        )
    }

    @Test
    fun runtimeEnabledLigaPelaConstanteOuPelaVarianteDeAceite() {
        assertTrue(LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)
        assertTrue(LocalAsrCatalog.runtimeEnabledFrom("br.gov.sp.pcsp.launcher", productEnabled = true))
        assertFalse(LocalAsrCatalog.runtimeEnabledFrom("br.gov.sp.pcsp.launcher", productEnabled = false))
        assertTrue(
            LocalAsrCatalog.runtimeEnabledFrom(
                "br.gov.sp.pcsp.launcher.asracceptance", productEnabled = false,
            ),
        )
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher"))
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher.asracceptance"))
        assertFalse(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher", override = false))
    }

    private fun models() = listOf(
        SttBatchPlan.BatchModel(
            routeId = LocalAsrCatalog.WHISPER_BASE_ID,
            modelId = LocalAsrCatalog.WHISPER_BASE_ID,
            title = "Whisper Base",
            isLocal = true,
        ),
        SttBatchPlan.BatchModel(
            routeId = "grok",
            modelId = "grok",
            title = "Grok",
            isLocal = false,
        ),
    )

    @Test
    fun retryDoLoteSelecionaSoCelulasWhisperComOrigemNpu() {
        val ms = models()
        val results = SttBatchPlan.BatchResults("r", listOf("a.wav", "b.wav"), ms)
        results.record(0, ms[0].modelId, SttBatchPlan.CellResult.Failure("npu caiu", phase = "npu"))
        results.record(1, ms[0].modelId, SttBatchPlan.CellResult.Success(
            "parcial", partial = true, note = "npu caiu no meio", phase = "npu",
        ))
        results.record(0, ms[1].modelId, SttBatchPlan.CellResult.Failure("remoto caiu", phase = "npu"))
        val cells = SttBatchPlan.SttBatchRetry.npuCells(results, ms)
        assertEquals(setOf(0, 1), cells[ms[0].modelId])
        assertFalse("modelo remoto não entra no retry local", cells.containsKey(ms[1].modelId))

        val outro = SttBatchPlan.BatchResults("r2", listOf("a.wav"), listOf(ms[0]))
        outro.record(0, ms[0].modelId, SttBatchPlan.CellResult.Failure("erro de arquivo"))
        assertTrue(SttBatchPlan.SttBatchRetry.npuCells(outro, ms).isEmpty())
    }

    @Test
    fun runSelectedRefazSoAsCelulasEscolhidasEMantemOsOutrosResultados() {
        val ms = models()
        val whisper = ms[0]
        val remoto = ms[1]
        val results = SttBatchPlan.BatchResults("r", listOf("a.wav", "b.wav", "c.wav"), ms)
        results.record(0, whisper.modelId, SttBatchPlan.CellResult.Failure("npu caiu", phase = "npu"))
        results.record(1, whisper.modelId, SttBatchPlan.CellResult.Success("ok antigo"))
        results.record(2, whisper.modelId, SttBatchPlan.CellResult.Failure("npu caiu 2", phase = "npu"))
        results.record(0, remoto.modelId, SttBatchPlan.CellResult.Success("remoto ok"))
        results.record(1, remoto.modelId, SttBatchPlan.CellResult.Success("remoto ok 2"))
        results.record(2, remoto.modelId, SttBatchPlan.CellResult.Success("remoto ok 3"))

        val chamadas = ArrayList<Int>()
        var abertos = 0
        val runner = SttBatchRunner(
            columnFactory = SttBatchRunner.ColumnFactory { model ->
                abertos += 1
                assertEquals("só o Whisper abre motor no retry", whisper.modelId, model.modelId)
                object : SttBatchRunner.ColumnSession {
                    override fun transcribe(inputIndex: Int, cancel: () -> Boolean): SttBatchPlan.CellResult {
                        chamadas += inputIndex
                        return SttBatchPlan.CellResult.Success("novo $inputIndex")
                    }
                    override fun close() {}
                }
            },
            serial = true,
        )
        val out = runner.runSelected(
            results = results,
            models = listOf(whisper),
            selected = mapOf(whisper.modelId to setOf(0, 2)),
            cancel = { false },
        )
        assertEquals("só as células que falharam", listOf(0, 2), chamadas)
        assertEquals("um motor aberto", 1, abertos)
        assertEquals(
            SttBatchPlan.CellResult.Success("novo 0"),
            out.cell(0, whisper.modelId),
        )
        assertEquals(
            "célula já boa permanece",
            SttBatchPlan.CellResult.Success("ok antigo"),
            out.cell(1, whisper.modelId),
        )
        assertEquals(
            SttBatchPlan.CellResult.Success("novo 2"),
            out.cell(2, whisper.modelId),
        )
        assertEquals(
            "remoto não é reenviado nem tocado",
            SttBatchPlan.CellResult.Success("remoto ok 2"),
            out.cell(1, remoto.modelId),
        )
        assertEquals(
            SttBatchPlan.CellResult.Success("remoto ok 3"),
            out.cell(2, remoto.modelId),
        )
    }
}
