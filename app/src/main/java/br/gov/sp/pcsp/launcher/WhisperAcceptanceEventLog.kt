package br.gov.sp.pcsp.launcher

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/**
 * INT-6C §3 — log de eventos da **variante de aceite** em JSONL ESTRITO.
 *
 * Cada linha é um objeto JSON independente:
 * `{"run":"<id>","seq":N,"t_ms":<monotônico>,"name":"...","index":N,"fields":{...}}`.
 *
 * O contrato histórico do controller passa `fields` como um FRAGMENTO de
 * propriedades (`"ws":1,"we":2`); alguns eventos, como `live_stream_pass_receipt`,
 * passam um OBJETO JSON já serializado. Aqui os dois viram um objeto `fields`
 * de verdade: o arquivo inteiro pode ser lido por `json.loads` linha a linha.
 *
 * - Nada de conteúdo do usuário é acrescentado; o logger só preserva os campos
 *   de telemetria que o controller já emitia (contagens, amostras, rotas).
 * - A escrita é BUFFERIZADA em memória (flush a cada 64 KiB e no [close]) para
 *   não fazer I/O síncrono pesado no caminho medido.
 * - Cada execução recebe um `run` e um arquivo próprios (`eventos-live-<run>.jsonl`),
 *   sem append entre execuções. Brutos antigos (`int6a-eventos-live.jsonl`) não
 *   são lidos, corrigidos nem apagados.
 * - Só é construído na variante `.asracceptance`; o APK normal continua com o
 *   callback no-op.
 */
class WhisperAcceptanceEventLog(
    val file: File,
    private val runId: String,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : Closeable {
    private val lock = Any()
    private val buffer = StringBuilder()
    private var seq = 0L
    private var closed = false
    private var invalidFields = 0
    private var lastError: String? = null

    /**
     * Anexa um evento. [fields] pode ser vazio, um fragmento sem chaves
     * (`"a":1,"b":2`) ou um objeto JSON completo (`{"a":1}`). Em caso de
     * fragmento malformado, grava um objeto de erro observável — nunca uma
     * linha inválida.
     */
    fun append(name: String, index: Int, fields: String) {
        synchronized(lock) {
            if (closed) return
            seq += 1
            val obj = JSONObject()
            try {
                obj.put("run", runId)
                obj.put("seq", seq)
                obj.put("t_ms", clockMs())
                obj.put("name", name)
                obj.put("index", index)
                obj.put("fields", parseFields(fields))
            } catch (t: Throwable) {
                // Falha de serialização é observável e ainda produz JSON válido.
                invalidFields += 1
                lastError = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(300)
                obj.put("run", runId)
                obj.put("seq", seq)
                obj.put("t_ms", clockMs())
                obj.put("name", name)
                obj.put("index", index)
                obj.put("fields", JSONObject().put("_erro_serializacao", true))
            }
            buffer.append(obj.toString()).append('\n')
            if (buffer.length >= FLUSH_BYTES) flushLocked()
        }
    }

    private fun parseFields(fields: String): JSONObject {
        val text = fields.trim()
        if (text.isEmpty()) return JSONObject()
        val obj = if (text.startsWith("{")) JSONObject(text) else JSONObject("{$text}")
        return obj
    }

    private fun flushLocked() {
        if (buffer.isEmpty()) return
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write(buffer.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }
        buffer.setLength(0)
    }

    /** `true` se todos os campos recebidos viraram objeto válido. */
    val semErroDeSerializacao: Boolean get() = synchronized(lock) { invalidFields == 0 }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            runCatching { flushLocked() }
            closed = true
        }
    }

    companion object {
        /** Teto do buffer em memória antes de um flush (bytes UTF-8 aproximados). */
        const val FLUSH_BYTES: Int = 64 * 1024
    }
}
