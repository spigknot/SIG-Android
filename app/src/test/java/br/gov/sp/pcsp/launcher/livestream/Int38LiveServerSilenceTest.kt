package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.jvm.functions.Function2

/**
 * INT-38 — o detector devolve tres vereditos (fala, sem fala, duvida) e a
 * checagem assincrona nao segura o envio seguinte nem o Cancelar.
 *
 * Escrito antes da correcao contra `3fa962694`: os resultados novos e o
 * contrato assincrono sao consultados por reflexao, para o RED ser falha de
 * execucao e nao de compilacao.
 */
class Int38LiveServerSilenceTest {

    private val sr = 16_000
    private val emptyReason = "o servidor não devolveu texto"

    private class Fake : LiveServerLiveSession.Listener {
        val uploads = ArrayList<LiveServerUpload>()
        var concluded = 0
        var changed = 0
        override fun onChanged(session: LiveServerLiveSession) { changed++ }
        override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) { uploads += upload }
        override fun onConcluded(session: LiveServerLiveSession) { concluded++ }
        fun finals(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.FINAL }
    }

    private inner class Runner(
        private val session: LiveServerLiveSession,
        private val fake: Fake,
        private val answer: (LiveServerUpload) -> LiveServerUploadResult,
    ) {
        private val answered = HashSet<Long>()

        fun pump() {
            var progress = true
            while (progress) {
                progress = false
                for (u in fake.finals()) {
                    if (answered.add(u.id)) {
                        session.onUploadResult(u.id, answer(u))
                        progress = true
                    }
                }
            }
        }

        fun feed(audio: ShortArray, chunkSamples: Int = 1_600) {
            val bytes = pcm16(audio)
            var off = 0
            while (off < bytes.size) {
                val n = minOf(chunkSamples * 2, bytes.size - off)
                session.feed(bytes, off, n)
                off += n
                pump()
            }
        }

        fun stop() {
            session.stop()
            pump()
        }
    }

    private fun result(name: String): LiveServerUploadResult =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult\$$name")
            .getField("INSTANCE").get(null) as LiveServerUploadResult

    private fun emptyNoSpeech(): LiveServerUploadResult = result("EmptyNoSpeech")
    private fun emptySpeech(): LiveServerUploadResult = result("EmptySpeech")
    private fun emptyDoubt(): LiveServerUploadResult = result("EmptyDoubt")

    private fun roomNoise(ms: Int, seed: Long = 7L, amplitude: Int = 700): ShortArray {
        val rnd = Random(seed)
        return ShortArray((sr.toLong() * ms / 1000).toInt()) {
            (rnd.nextInt(2 * amplitude + 1) - amplitude).toShort()
        }
    }

    private fun pcm16(shorts: ShortArray): ByteArray {
        val out = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun feedAll(session: LiveServerLiveSession, audio: ShortArray, chunkSamples: Int = 1_600) {
        val bytes = pcm16(audio)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkSamples * 2, bytes.size - off)
            session.feed(bytes, off, n)
            off += n
        }
    }

    // ---------------------------------------------- semantica dos vereditos

    @Test
    fun `duvida e depois sem fala conclui vazio sem aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { u ->
            if (u.attempt == 1) emptyDoubt() else emptyNoSpeech()
        }
        runner.feed(roomNoise(8_000, seed = 31L))
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals(1, fake.finals()[0].attempt)
        assertEquals(2, fake.finals()[1].attempt)
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(LiveServerBlockState.CONFIRMED, session.blocksInfo.single().state)
        assertEquals("", session.blocksInfo.single().finalText.orEmpty())
        assertTrue("sem aviso: ${session.gaps}", session.gaps.isEmpty())
        assertEquals("", session.displayText)
        assertEquals(0L, session.retainedPcmBytes)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `duvida e depois fala mantem o aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { u ->
            if (u.attempt == 1) emptyDoubt() else emptySpeech()
        }
        runner.feed(roomNoise(8_000, seed = 33L))
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(LiveServerBlockState.UNCONFIRMED, session.blocksInfo.single().state)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
        assertFalse(session.displayText.contains("falha no servidor"))
        assertEquals(0L, session.retainedPcmBytes)
    }

    @Test
    fun `duas duvidas seguidas mantem o aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyDoubt() }
        runner.feed(roomNoise(8_000, seed = 35L))
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals(LiveServerBlockState.UNCONFIRMED, session.blocksInfo.single().state)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
        assertFalse(session.displayText.contains("falha no servidor"))
    }

    @Test
    fun `fala e depois sem fala mantem o aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { u ->
            if (u.attempt == 1) emptySpeech() else emptyNoSpeech()
        }
        runner.feed(roomNoise(8_000, seed = 37L))
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals(LiveServerBlockState.UNCONFIRMED, session.blocksInfo.single().state)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
    }

    @Test
    fun `sem fala na primeira resposta vazia confirma na hora`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyNoSpeech() }
        runner.feed(roomNoise(8_000, seed = 39L))
        runner.stop()

        assertEquals(1, fake.finals().size)
        assertEquals(LiveServerBlockState.CONFIRMED, session.blocksInfo.single().state)
        assertTrue(session.gaps.isEmpty())
        assertEquals("", session.displayText)
        assertEquals(1, fake.concluded)
    }

    // ---------------------------------------- contrato assincrono do probe

    private fun probeObject(): Any =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerSpeechProbe")
            .getField("INSTANCE").get(null)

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

    private fun gateBlocking(entered: CountDownLatch, release: CountDownLatch, calls: AtomicInteger? = null) =
        PreviewBlockSpeechGate { _, _, _ ->
            calls?.incrementAndGet()
            entered.countDown()
            release.await(4, TimeUnit.SECONDS)
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 0.001)
        }

    private fun quickGate(outcome: PreviewBlockGateOutcome) =
        PreviewBlockSpeechGate { _, _, _ -> PreviewBlockGateEvaluation(outcome, 0.001) }

    @Test
    fun `prazo estourado sem fala vira duvida sem esperar o detector`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val got = LinkedBlockingQueue<Pair<String, Long>>()
        val t0 = System.nanoTime()
        val started = submit(
            Any(), gateBlocking(entered, release), ByteArray(32), 0L, 16L, 80L,
        ) { verdict, elapsed -> got.offer(verdict to elapsed) }
        assertTrue("a checagem precisa comecar", started)
        assertTrue("o detector entrou", entered.await(1, TimeUnit.SECONDS))
        val first = got.poll(1, TimeUnit.SECONDS)
        assertNotNull("o prazo precisa liberar o chamador", first)
        assertEquals("DOUBT", first!!.first)
        val wall = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("nao espera o detector lento (${wall} ms)", wall < 1_500L)
        assertTrue("tempo gasto registrado (${first.second} ms)", first.second >= 0L)
        release.countDown()
    }

    @Test
    fun `checagem lenta de um trecho nao bloqueia a checagem de outro`() {
        val enteredA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val gotA = LinkedBlockingQueue<String>()
        val gotB = LinkedBlockingQueue<String>()
        assertTrue(
            submit(Any(), gateBlocking(enteredA, releaseA), ByteArray(32), 0L, 16L, 200L) { v, _ ->
                gotA.offer(v)
            }
        )
        assertTrue(enteredA.await(1, TimeUnit.SECONDS))
        assertTrue(
            submit(Any(), quickGate(PreviewBlockGateOutcome.NoSpeech), ByteArray(32), 16L, 32L, 4_000L) { v, _ ->
                gotB.offer(v)
            }
        )
        val b = gotB.poll(500, TimeUnit.MILLISECONDS)
        assertEquals("o outro trecho nao espera o lento", "NO_SPEECH", b)
        val a = gotA.poll(1, TimeUnit.SECONDS)
        assertEquals("o lento estourou o prazo e virou duvida", "DOUBT", a)
        releaseA.countDown()
    }

    @Test
    fun `prazo estourado nao permite duas checagens simultaneas do mesmo trecho`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val key = Any()
        assertTrue(
            submit(key, gateBlocking(entered, release, calls), ByteArray(32), 0L, 16L, 70L) { _, _ -> }
        )
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        assertFalse(
            "mesmo trecho ainda rodando nao pode ganhar outra checagem",
            submit(key, gateBlocking(entered, release, calls), ByteArray(32), 0L, 16L, 70L) { _, _ -> },
        )
        assertEquals(1, calls.get())
        release.countDown()
        var acceptedAgain = false
        val result = LinkedBlockingQueue<String>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!acceptedAgain && System.nanoTime() < deadline) {
            acceptedAgain = submit(key, quickGate(PreviewBlockGateOutcome.NoSpeech), ByteArray(32), 0L, 16L, 4_000L) { v, _ ->
                result.offer(v)
            }
            if (!acceptedAgain) Thread.sleep(10)
        }
        assertTrue("depois de terminar de verdade, o mesmo trecho pode ser checado de novo", acceptedAgain)
        assertEquals("NO_SPEECH", result.poll(1, TimeUnit.SECONDS))
    }

    @Test
    fun `checagens demoradas nao acumulam threads`() {
        val release = CountDownLatch(1)
        val gate = PreviewBlockSpeechGate { _, _, _ ->
            release.await(3, TimeUnit.SECONDS)
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 0.001)
        }
        val keys = List(8) { Any() }
        var started = 0
        for (k in keys) {
            if (submit(k, gate, ByteArray(32), 0L, 16L, 60L) { _, _ -> }) started++
        }
        val vadThreads = Thread.getAllStackTraces().keys.count {
            it.name.startsWith("live-server-vad")
        }
        assertTrue("ao menos uma checagem comecou", started >= 1)
        assertTrue("pool limitado, sem uma thread por checagem (vi ${vadThreads} threads)", vadThreads <= 3)
        release.countDown()
    }

    @Test
    fun `cancelar durante a checagem retorna na hora e ignora o resultado atrasado`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 41L))
        session.stop()
        val pending = fake.finals().single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbackDone = CountDownLatch(1)
        assertTrue(
            submit(
                Any(),
                gateBlocking(entered, release),
                pending.pcm,
                pending.startMs * 16L,
                pending.endMs * 16L,
                4_000L,
            ) { verdict, _ ->
                val result = when (verdict) {
                    "SPEECH" -> emptySpeech()
                    "NO_SPEECH" -> emptyNoSpeech()
                    else -> emptyDoubt()
                }
                session.onUploadResult(pending.id, result)
                callbackDone.countDown()
            }
        )
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        session.cancel()
        val cancelMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Cancelar nao espera o detector (${cancelMs} ms)", cancelMs < 200L)
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        release.countDown()
        assertTrue(callbackDone.await(1, TimeUnit.SECONDS))
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertEquals("resultado atrasado nao muda o texto", LiveServerBlockState.CANCELLED, session.blocksInfo.single().state)
        assertEquals(1, fake.finals().size)
        assertEquals(0, fake.concluded)
        assertTrue(session.displayText.contains("(cancelado; sem transcrição 0-8000 ms)"))
    }
}
