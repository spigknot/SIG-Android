package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.jvm.functions.Function2

/**
 * INT-37/INT-38 — semantica do probe da porta Silero por bloco depois de uma
 * resposta vazia do servidor.
 *
 * INT-38: o detector tem tres vereditos (fala, sem fala, duvida) e o probe
 * passou a ser assincrono. Os testes consultam o contrato novo por reflexao
 * para continuarem compilando na base `3fa962694` (RED de execucao).
 */
class Int37LiveServerSpeechProbeTest {

    private fun probeObject(): Any =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerSpeechProbe")
            .getField("INSTANCE").get(null)

    private fun verdictName(outcome: PreviewBlockGateOutcome?): String {
        val probe = probeObject()
        val method = probe.javaClass.getMethod("verdictOf", PreviewBlockGateOutcome::class.java)
        return try {
            method.invoke(probe, outcome).toString()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun submit(
        key: Any,
        gate: PreviewBlockSpeechGate?,
        pcm: ByteArray,
        ws: Long,
        we: Long,
        timeoutMs: Long,
        onResult: (String, Long) -> Unit,
    ): Boolean {
        val probe = probeObject()
        val method = probe.javaClass.getMethod(
            "submit",
            Any::class.java,
            PreviewBlockSpeechGate::class.java,
            ByteArray::class.java,
            java.lang.Long.TYPE,
            java.lang.Long.TYPE,
            java.lang.Long.TYPE,
            Function2::class.java,
        )
        val callback = object : Function2<Any?, Any?, Unit> {
            override fun invoke(p1: Any?, p2: Any?) {
                onResult(p1.toString(), (p2 as? Number)?.toLong() ?: -1L)
            }
        }
        return try {
            method.invoke(probe, key, gate, pcm, ws, we, timeoutMs, callback) as Boolean
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun gate(outcome: PreviewBlockGateOutcome) = PreviewBlockSpeechGate { _, _, _ ->
        PreviewBlockGateEvaluation(outcome, 0.0)
    }

    private fun pcm(samples: Int): ByteArray = ByteArray(samples * 2) { i -> (i % 251).toByte() }

    private fun awaitVerdict(
        gate: PreviewBlockSpeechGate?,
        timeoutMs: Long = 1_500L,
    ): String {
        val got = LinkedBlockingQueue<String>()
        val started = submit(Any(), gate, pcm(16), 0L, 16L, timeoutMs) { v, _ -> got.offer(v) }
        assertTrue("a checagem precisa comecar", started)
        return got.poll(1, TimeUnit.SECONDS) ?: error("sem resultado do probe")
    }

    @Test
    fun `tres vereditos sao separados e apenas NoSpeech e sem fala`() {
        assertEquals("NO_SPEECH", verdictName(PreviewBlockGateOutcome.NoSpeech))
        assertEquals("SPEECH", verdictName(PreviewBlockGateOutcome.Speech))
        assertEquals("DOUBT", verdictName(PreviewBlockGateOutcome.Failure("qualquer")))
        assertEquals("DOUBT", verdictName(null))
    }

    @Test
    fun `a porta recebe o PCM e os limites e devolve NO_SPEECH`() {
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
        val got = LinkedBlockingQueue<String>()
        assertTrue(submit(Any(), g, pcm, 480_000L, 960_000L, 1_500L) { v, _ -> got.offer(v) })
        assertEquals("NO_SPEECH", got.poll(1, TimeUnit.SECONDS))
        assertArrayEquals(pcm, gotPcm)
        assertEquals(480_000L, gotWs)
        assertEquals(960_000L, gotWe)
    }

    @Test
    fun `Speech Failure porta ausente e excecao sao separados`() {
        assertEquals("SPEECH", awaitVerdict(gate(PreviewBlockGateOutcome.Speech)))
        assertEquals("DOUBT", awaitVerdict(gate(PreviewBlockGateOutcome.Failure("qualquer"))))
        assertEquals("DOUBT", awaitVerdict(null))
        val boom = PreviewBlockSpeechGate { _, _, _ -> throw UnsatisfiedLinkError("filterVad ausente") }
        assertEquals("DOUBT", awaitVerdict(boom))
    }

    @Test
    fun `detector lento nao segura alem do prazo e conta como duvida`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = PreviewBlockSpeechGate { _, _, _ ->
            entered.countDown()
            release.await(4, TimeUnit.SECONDS)
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 5.0)
        }
        val got = LinkedBlockingQueue<Pair<String, Long>>()
        val t0 = System.nanoTime()
        assertTrue(submit(Any(), slow, pcm(16), 0L, 16L, 60L) { v, ms -> got.offer(v to ms) })
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        val result = got.poll(1, TimeUnit.SECONDS)
        assertNotNull("prazo estourado precisa devolver resultado", result)
        assertEquals("prazo estourado nunca diz sem fala", "DOUBT", result!!.first)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("nao espera o detector lento (${elapsedMs} ms)", elapsedMs < 1_500L)
        assertTrue("tempo gasto registrado", result.second >= 0L)
        release.countDown()
    }

    @Test
    fun `modelo Silero ausente na porta real vira Failure e duvida`() {
        val dir: File = Files.createTempDirectory("int38-vad").toFile()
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
            assertTrue("nem chama o filterVad sem modelo", !chamouFilter)
            assertEquals("e o probe trata como dúvida", "DOUBT", awaitVerdict(gate))
        } finally {
            dir.deleteRecursively()
        }
    }
}
