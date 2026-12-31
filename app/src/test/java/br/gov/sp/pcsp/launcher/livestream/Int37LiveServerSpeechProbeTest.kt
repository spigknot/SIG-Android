package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * INT-37 — semântica do probe que executa a porta Silero por bloco depois de
 * uma resposta vazia do servidor.
 *
 * Escrito antes da correção: `LiveServerSpeechProbe` é novo, então o teste o
 * chama por reflexão para compilar na base `731d3830e` e falhar em execução
 * (classe ausente), como manda o RED da rodada.
 *
 * Contrato: SÓ `NoSpeech` explícito devolve true. Porta ausente, `Failure`,
 * exceção, interrupção e estouro de prazo devolvem false (dúvida = conta como
 * fala; mantém a regra da INT-36, com o aviso de que o servidor não devolveu
 * texto). O probe não julga energia nem áudio: apenas a porta injetada.
 */
class Int37LiveServerSpeechProbeTest {

    private fun probe(
        gate: PreviewBlockSpeechGate?,
        pcm: ByteArray,
        wsSample: Long,
        weSample: Long,
        timeoutMs: Long,
    ): Boolean {
        val cls = Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerSpeechProbe")
        val inst = cls.getField("INSTANCE").get(null)
        val method = cls.getMethod(
            "saysNoSpeech",
            PreviewBlockSpeechGate::class.java,
            ByteArray::class.java,
            java.lang.Long.TYPE,
            java.lang.Long.TYPE,
            java.lang.Long.TYPE,
        )
        return try {
            method.invoke(inst, gate, pcm, wsSample, weSample, timeoutMs) as Boolean
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun gate(outcome: PreviewBlockGateOutcome) = PreviewBlockSpeechGate { _, _, _ ->
        PreviewBlockGateEvaluation(outcome, 0.0)
    }

    private fun pcm(samples: Int): ByteArray = ByteArray(samples * 2) { i -> (i % 251).toByte() }

    @Test
    fun `so NoSpeech explicito devolve true e a porta recebe o PCM e os limites`() {
        val pcm = pcm(160)
        var gotPcm: ByteArray? = null
        var gotWs = -1L
        var gotWe = -1L
        val g = PreviewBlockSpeechGate { bytes, ws, we ->
            gotPcm = bytes.copyOf()
            gotWs = ws
            gotWe = we
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 0.125)
        }
        assertTrue(probe(g, pcm, 480_000L, 960_000L, 1_500L))
        assertArrayEquals(pcm, gotPcm)
        assertEquals(480_000L, gotWs)
        assertEquals(960_000L, gotWe)
    }

    @Test
    fun `Speech e Failure sao duvida, nunca sem fala`() {
        assertFalse(probe(gate(PreviewBlockGateOutcome.Speech), pcm(16), 0L, 16L, 1_500L))
        assertFalse(probe(gate(PreviewBlockGateOutcome.Failure("qualquer")), pcm(16), 0L, 16L, 1_500L))
    }

    @Test
    fun `porta ausente e excecao sao duvida`() {
        assertFalse("sem detector: na dúvida avisa", probe(null, pcm(16), 0L, 16L, 1_500L))
        val boom = PreviewBlockSpeechGate { _, _, _ -> throw UnsatisfiedLinkError("filterVad ausente") }
        assertFalse(probe(boom, pcm(16), 0L, 16L, 1_500L))
    }

    @Test
    fun `detector lento nao segura alem do prazo e conta como duvida`() {
        val slow = PreviewBlockSpeechGate { _, _, _ ->
            Thread.sleep(5_000)
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 5.0)
        }
        val t0 = System.nanoTime()
        val result = probe(slow, pcm(16), 0L, 16L, 60L)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertFalse("prazo estourado nunca diz sem fala", result)
        assertTrue("não espera o detector lento (${elapsedMs} ms)", elapsedMs < 1_500L)
    }

    @Test
    fun `modelo Silero ausente na porta real vira Failure e duvida`() {
        val dir: File = Files.createTempDirectory("int37-vad").toFile()
        try {
            var chamouFilter = false
            val gate = PreviewBlockFilterVadGate(
                modelPath = { null },
                filterVad = { _, _, _, _, _ ->
                    chamouFilter = true
                    "OK|0|0|0|não deveria"
                },
                tempDir = dir,
            )
            val ev = gate.evaluate(pcm(16), 0L, 16L)
            assertTrue("modelo ausente é Failure: ${ev.outcome}", ev.outcome is PreviewBlockGateOutcome.Failure)
            assertTrue((ev.outcome as PreviewBlockGateOutcome.Failure).reason.contains("modelo Silero ausente"))
            assertFalse("nem chama o filterVad sem modelo", chamouFilter)
            assertFalse("e o probe trata como dúvida", probe(gate, pcm(16), 0L, 16L, 1_500L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
