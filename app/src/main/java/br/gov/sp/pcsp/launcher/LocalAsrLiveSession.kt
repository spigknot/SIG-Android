package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch

/** Sessão local: o produtor só persiste PCM; o decodificador é dono exclusivo do motor.
 * A fila RAM é o prefixo do backlog; após transbordar, novas escritas seguem para
 * o disco até esgotar o backlog em disco. Stop/cancel compartilham um terminal.
 */
class LocalAsrLiveSession(
    private val engine: NemotronEngine,
    private val spoolDir: File,
    private val queueCapacity: Int = 16,
    private val startThread: Boolean = true,
    private val reservation: LocalAsrOperations.Lease? = null
) : LocalAsrLive {
    @Volatile private var sink: PreviewSink? = null
    private val lock = java.lang.Object()
    private val manualOwner = Any()
    private val queue = ArrayDeque<ShortArray>()
    private var spoolFile: File? = null
    private var spool: RandomAccessFile? = null
    private var readOffset = 0L
    private var writeOffset = 0L
    private var accepted = 0L
    private var paused = false
    private var producerClosed = false
    private var finishRequested = false
    private var cancelRequested = false
    private var failure: TranscriptionOutcome? = null
    private val terminal = CountDownLatch(1)
    @Volatile private var outcome: TranscriptionOutcome? = null

    init {
        if (startThread) Thread(::decodeLoop, "asr-live-decoder").start()
    }

    /** Retorna true apenas após a fila ou o spool aceitar todas as amostras. */
    override fun offer(pcm: ShortArray): Boolean = synchronized(lock) {
        if (paused || producerClosed || cancelRequested || failure != null || pcm.isEmpty()) {
            return@synchronized false
        }
        try {
            if (readOffset == writeOffset && queue.size < queueCapacity.coerceAtLeast(1)) {
                queue.addLast(pcm.copyOf())
            } else {
                val file = spool ?: run {
                    spoolDir.mkdirs()
                    val path = File.createTempFile("live-spool-", ".bin", spoolDir)
                    spoolFile = path
                    RandomAccessFile(path, "rw").also { spool = it }
                }
                val bytes = ByteBuffer.allocate(Math.addExact(4, Math.multiplyExact(2, pcm.size)))
                bytes.putInt(pcm.size)
                pcm.forEach { bytes.putShort(it) }
                file.seek(writeOffset)
                file.write(bytes.array())
                writeOffset += bytes.capacity()
            }
            accepted += pcm.size
            lock.notifyAll()
            true
        } catch (error: Exception) {
            failLocked("spool-write", error)
            false
        }
    }

    override fun setPaused(value: Boolean) = synchronized(lock) { paused = value }
    override fun setPreviewSink(sink: PreviewSink?) { this.sink = sink }
    override fun stop(): TranscriptionOutcome = stopAndFinish()
    override fun cancel(): TranscriptionOutcome = cancelAndDiscard()

    override fun close() {
        requestCancel()
        if (startThread) awaitOwner()
        synchronized(lock) {
            runCatching { spool?.close() }
            spoolFile?.delete()
        }
    }
    override fun producerClose() = synchronized(lock) {
        producerClosed = true
        lock.notifyAll()
    }

    override fun producerFailed(error: Exception) = synchronized(lock) {
        if (!cancelRequested && failure == null) failLocked("captura", error)
    }

    fun acceptedSamples(): Long = synchronized(lock) { accepted }
    fun pendingChunks(): Int = synchronized(lock) { queue.size }
    fun isFinished(): Boolean = outcome != null

    /** Avança manualmente o mesmo consumidor, somente em sessões sem worker. */
    fun pumpOnce(): Boolean = synchronized(manualOwner) {
        check(!startThread)
        val next = synchronized(lock) { nextLocked() } ?: return@synchronized false
        engine.acceptSamples(next)
        synchronized(lock) { propagateEngineFailureLocked() }
        true
    }

    fun stopAndFinish(): TranscriptionOutcome {
        synchronized(lock) {
            producerClosed = true
            finishRequested = true
            lock.notifyAll()
        }
        return awaitOwner()
    }

    /** Sinalização não bloqueante: nunca fecha uma sessão durante chamada JNI. */
    override fun requestCancel() = synchronized(lock) {
        producerClosed = true
        cancelRequested = true
        lock.notifyAll()
    }

    fun cancelAndDiscard(): TranscriptionOutcome {
        requestCancel()
        return awaitOwner()
    }

    private fun awaitOwner(): TranscriptionOutcome {
        if (!startThread) synchronized(manualOwner) { if (outcome == null) decodeLoop() }
        var interrupted = false
        try {
            while (true) {
                try {
                    terminal.await()
                    return checkNotNull(outcome)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun decodeLoop() {
        var result: TranscriptionOutcome? = null
        try {
            while (true) {
                val chunk = synchronized(lock) {
                    while (queue.isEmpty() && readOffset == writeOffset && !finishRequested &&
                        !cancelRequested && failure == null
                    ) lock.wait()
                    nextLocked()
                } ?: break
                engine.acceptSamples(chunk)
                synchronized(lock) { propagateEngineFailureLocked() }
            }
            result = synchronized(lock) { failure ?: if (cancelRequested) TranscriptionOutcome.cancelled() else null }
                ?: engine.finish()
        } catch (error: Throwable) {
            // INT-2A §2.6 — qualquer Error/Throwable (OutOfMemoryError inclusive)
            // vira terminal honesto; o finally libera motor, reserva e acorda quem
            // espera em stop()/cancel()/close().
            result = synchronized(lock) {
                if (cancelRequested) TranscriptionOutcome.cancelled()
                else TranscriptionOutcome.failure("stream", error.message ?: error.javaClass.simpleName)
            }
        } finally {
            val finalOutcome = synchronized(lock) {
                (if (cancelRequested) TranscriptionOutcome.cancelled() else result)
                    ?: TranscriptionOutcome.cancelled()
            }
            // INT-2 §2.2 — T1/T2 no MESMO thread; no Nemotron T1 é o terminal e
            // T1/T2 saem com o mesmo texto. O motor só fecha depois das atualizações.
            runCatching {
                val s = sink
                if (s != null) {
                    s.onConclusionPending(finalOutcome)
                    s.onConclusionFinished(finalOutcome, finalOutcome.text, 0L)
                }
            }
            runCatching { engine.close() }
            runCatching { reservation?.close() }
            runCatching {
                synchronized(lock) {
                    producerClosed = true
                    queue.clear()
                    runCatching { spool?.close() }
                    spoolFile?.delete()
                }
            }
            synchronized(lock) {
                outcome = finalOutcome
                terminal.countDown()
            }
        }
    }

    private fun propagateEngineFailureLocked() {
        val engineFailure = engine.terminalFailure() ?: return
        if (!cancelRequested && failure == null) {
            failure = engineFailure
            producerClosed = true
            lock.notifyAll()
        }
    }

    private fun failLocked(phase: String, error: Exception) {
        failure = TranscriptionOutcome.failure(phase, error.message ?: error.javaClass.simpleName)
        producerClosed = true
        lock.notifyAll()
    }

    private fun nextLocked(): ShortArray? {
        if (cancelRequested || failure != null || outcome != null) return null
        queue.pollFirst()?.let { return it }
        if (readOffset == writeOffset) return null
        return try {
            val file = spool ?: throw IOException("Spool indisponível")
            file.seek(readOffset)
            val size = file.readInt()
            if (size <= 0 || 2L * size + 4 > writeOffset - readOffset) {
                throw IOException("Spool truncado ou inválido")
            }
            val bytes = ByteArray(Math.multiplyExact(2, size))
            file.readFully(bytes)
            readOffset += 4L + bytes.size
            if (readOffset == writeOffset) {
                file.setLength(0L)
                readOffset = 0
                writeOffset = 0
            }
            val buffer = ByteBuffer.wrap(bytes)
            ShortArray(size) { buffer.short }
        } catch (error: Exception) {
            failLocked("spool-read", error)
            null
        }
    }
}
