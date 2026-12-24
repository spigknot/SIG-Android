package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * INT-2B §4 — porta nativa do produto: falha de carga, espera de liberação e
 * teto do release. Sem lib nativa (gateway fake).
 */
class WhisperProductNativeTest {
    @get:Rule val temp = TemporaryFolder()

    private open class FakeGateway(
        var loadOk: Boolean = true,
        var loadError: String = "",
    ) : WhisperSessionController.NativeGateway {
        val loads = AtomicInteger(0)
        val releases = AtomicInteger(0)
        @Volatile var releaseGate: CountDownLatch? = null
        @Volatile var releaseEntered = CountDownLatch(1)

        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean): Boolean =
            loadOk.also { loads.incrementAndGet() }

        override fun transcribe(
            wavPath: String, language: String, beamSize: Int, bestOf: Int,
            wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String,
            callback: WhisperNative.Callback,
        ): String = ""

        override fun cancelTranscription() {}
        override fun beginSession(): Long = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus(): String = "ok"
        override fun ownershipApiVersion(): Int = 2
        override fun beginSessionOwned(): Long = 1L
        override fun loadModelOwned(
            modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long,
        ): Boolean {
            loads.incrementAndGet()
            return loadOk
        }
        override fun releaseModelOwned(owner: Long): Boolean {
            releases.incrementAndGet()
            releaseEntered.countDown()
            releaseGate?.await(5, TimeUnit.SECONDS)
            return true
        }
        override fun lastError(): String = loadError
        override fun lastLoadLog(): String = ""
    }

    private fun controller(gateway: FakeGateway) = WhisperSessionController(
        gateway = gateway,
        nativePrewarm = {},
        logError = { _, _ -> },
    )

    @Test(timeout = 20_000)
    fun `abertura falha devolve motivo e enfileira o release`() {
        val gateway = FakeGateway(loadOk = false, loadError = "falha simulada de carga")
        val c = controller(gateway)
        WhisperProductNative.controller = c
        try {
            val model = temp.newFile("modelo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val opened = WhisperProductNative.open(model.absolutePath)
            assertTrue("esperava Refused, veio $opened", opened is WhisperProductNative.Open.Refused)
            assertTrue(
                (opened as WhisperProductNative.Open.Refused).reason.contains("falha simulada"),
            )
            assertTrue("release precisa ter sido pedido", gateway.releases.get() >= 1)
        } finally {
            WhisperProductNative.reset()
            c.shutdown()
        }
    }

    @Test(timeout = 20_000)
    fun `abertura cancelada nao carrega o modelo`() {
        val gateway = FakeGateway()
        val c = controller(gateway)
        WhisperProductNative.controller = c
        try {
            val model = temp.newFile("modelo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val opened = WhisperProductNative.open(model.absolutePath, cancel = { true })
            assertTrue("esperava Refused, veio $opened", opened is WhisperProductNative.Open.Refused)
            assertEquals("não pode chamar loadModel", 0, gateway.loads.get())
        } finally {
            WhisperProductNative.reset()
            c.shutdown()
        }
    }

    @Test(timeout = 20_000)
    fun `release so termina depois de o modelo sair da memoria`() {
        val gateway = FakeGateway()
        gateway.releaseGate = CountDownLatch(1)
        val c = controller(gateway)
        WhisperProductNative.controller = c
        try {
            val model = temp.newFile("modelo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val gen = c.beginSession()
            assertTrue(c.loadModel(gen, model.absolutePath, 0, false))
            val result = AtomicReference<Boolean?>()
            val t = Thread { result.set(WhisperProductNative.release(gen, 5_000L)) }
            t.start()
            assertTrue("release entrou no gateway", gateway.releaseEntered.await(5, TimeUnit.SECONDS))
            Thread.sleep(80)
            assertNull("releaseAndAwait não pode voltar antes do nativo soltar", result.get())
            gateway.releaseGate?.countDown()
            t.join(5_000)
            assertEquals(true, result.get())
        } finally {
            gateway.releaseGate?.countDown()
            WhisperProductNative.reset()
            c.shutdown()
        }
    }

    @Test(timeout = 20_000)
    fun `releaseAndAwait respeita o teto`() {
        val gateway = FakeGateway()
        gateway.releaseGate = CountDownLatch(1)
        val c = controller(gateway)
        try {
            val model = temp.newFile("modelo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val gen = c.beginSession()
            assertTrue(c.loadModel(gen, model.absolutePath, 0, false))
            val started = AtomicBoolean(false)
            val ok = c.releaseAndAwait(gen, 150L).also { started.set(true) }
            assertTrue(started.get())
            assertFalse("teto curto precisa devolver false", ok)
        } finally {
            gateway.releaseGate?.countDown()
            c.shutdown()
        }
    }
}
