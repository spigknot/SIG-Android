package br.gov.sp.pcsp.launcher

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Só publica sobre a mesma edição. Repetir a estrela não perde o original. */
internal class RefinementEdit(private val before: String, val recover: String = before) {
    fun accept(result: String, current: String, cancelled: Boolean, partial: Boolean = false): String? =
        result.trim().takeIf { !cancelled && !partial && current == before && it.isNotEmpty() }
}

/** A rota do branco é congelada no clique; nunca envie à rede por falha local.
 *
 * INT-1 §3.2 (falha fechada): QUALQUER `local.*`, inclusive um ID desconhecido
 * ou um Whisper ainda sem motor de produto, vai pelo caminho offline e é
 * recusado localmente — nunca vira REST/API.
 */
internal fun <T> refinementRoute(id: String, offline: (String) -> T, rest: (String) -> T, confirmedId: String? = null): T {
    // INT-3 §3.5 — qualquer `local.*` (inclusive Whisper e um ID local
    // desconhecido) vai pelo caminho offline e é recusado localmente; nunca
    // vira REST/API. A consulta ao catálogo substitui a lista fixa.
    if (SttRoutePolicy.isLocalId(id) || id in LocalAsrCatalog.offlineIds(LocalAsrCatalog.runtimeEnabled())) return offline(id)
    check(id.isNotBlank() && id == confirmedId) { "Envio não confirmado" }
    return rest(id)
}

/** Uma captura privada da Ocorrência. Falhas de cache não interrompem a transcrição ao vivo. */
internal class RedMicAudio(private val cache: File) : Closeable {
    companion object {
        /** Executar antes da primeira Activity, sem disputar com a captura do novo processo. */
        fun cleanOrphans(cache: File) {
            val pattern = Regex("ocorrencia-[0-9]+[.]wav")
            cache.listFiles { _, name -> pattern.matches(name) }?.forEach { if (it.isFile) it.delete() }
        }
    }

    private var file: File? = null
    private var writer: RandomAccessFile? = null
    private var sealed = false
    private var size = 0

    fun append(samples: ShortArray) {
        val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.asShortBuffer().put(samples)
        append(pcm.array(), pcm.capacity(), false)
    }

    @Synchronized fun append(bytes: ByteArray, count: Int, paused: Boolean) {
        if (sealed || paused || count == 0) return
        try {
            require(count % 2 == 0 && count <= Int.MAX_VALUE - 44 - size)
            val output = writer ?: run {
                val path = File.createTempFile("ocorrencia-", ".wav", cache)
                file = path
                RandomAccessFile(path, "rw").also { writer = it; it.seek(44) }
            }
            output.write(bytes, 0, count)
            size += count
        } catch (_: Exception) { close() }
    }

    @Synchronized fun finish(): File? {
        if (!sealed) {
            sealed = true
            val output = writer ?: return null
            try {
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                    .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
                    .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000)
                    .putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
                output.seek(0)
                output.write(header.array())
                output.close()
                writer = null
            } catch (_: Exception) { close() }
        }
        return file?.takeIf { it.isFile && it.length() == size + 44L }
    }

    private var reading = false
    private var closing = false

    fun <T> readRecording(block: (File) -> T): T {
        val path = synchronized(this) {
            check(!closing && !reading)
            checkNotNull(finish()).also { reading = true }
        }
        return try { block(path) } finally {
            synchronized(this) {
                reading = false
                if (closing) close()
            }
        }
    }

    @Synchronized override fun close() {
        closing = true
        if (reading) return
        sealed = true
        runCatching { writer?.close() }
        writer = null
        file?.delete()
        file = null
    }
}
