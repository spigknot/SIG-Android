package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest

/**
 * ASW6B §2.2 — instrumento de coleta dirigida (SÓ laboratório, source set
 * `whisperlab`).
 *
 * A coleta recebe um `manifest.json` (gerado e congelado por SHA-256 no PC) com
 * uma lista de chaves `(ws_sample, we_sample, pad_samples, caminho, bloco)`,
 * recorta o PCM pinado em **amostras exatas**, chama o decodificador injetado
 * (no aparelho: `WhisperOrtRoute.prepareLive` para `vivo`; o mesmo preparo com
 * `aoVivo=false` para `arquivo`) e grava um JSONL com um recibo por decode no
 * formato que o `Asw5kCounterfactualReplayTest` consome: `words_raw`,
 * `segments`, `decode_s`, `infer_ms`, `queue_ms`, `voltas_cpu`,
 * `tokens_gerados`, `loop_abortado`, `truncado`, térmica e `pcm_sha256`.
 *
 * Regras:
 * - o recorte é `[ws, we)` do PCM + `pad_samples` de silêncio digital (zeros);
 * - chaves são agrupadas em `bloco` (lotes); `beforeBlock` é chamado no início
 *   de cada lote pendente (o driver do aparelho usa para descanso/térmica);
 * - retomável: ids já gravados no JSONL são pulados e nunca regravados; um
 *   JSONL com id duplicado ou linha inválida no meio é recusado (uma última
 *   linha truncada por queda é descartada e o arquivo é saneado);
 * - `abortReason`/`beforeBlock` interrompem a coleta e gravam o registro
 *   `asw6b_coleta_interrompida`;
 * - o instrumento não lê nem escreve SharedPreferences.
 *
 * Este arquivo é puro Kotlin + org.json para rodar no JVM (`testWhisperlab`)
 * com decodificador falso.
 */

/** Uma chave da coleta: geometria + caminho de decode + lote. */
data class Asw6bKey(
    val id: String,
    val bloco: String,
    /** `vivo` (aoVivo=true) ou `arquivo` (aoVivo=false). */
    val caminho: String,
    val wsSample: Long,
    val weSample: Long,
    val padSamples: Long,
    val papel: String = "coleta",
    val origem: String = "",
) {
    /** Identidade da geometria (sem o caminho): `ws_we_pad`. */
    val geometria: String get() = "${wsSample}_${weSample}_${padSamples}"

    /** Identidade completa usada para detectar cópia não declarada. */
    val chaveGeometria: String get() = "$caminho:$geometria"

    val janelaSegundos: Double get() = (weSample - wsSample + padSamples) / 16_000.0

    val isSentinela: Boolean get() = papel.startsWith("sentinela")
}

/** Resultado de um decode (o adapter do aparelho preenche a telemetria). */
data class Asw6bDecode(
    val wordsRaw: List<String> = emptyList(),
    val segments: List<SegmentTime> = emptyList(),
    /** Tempo de parede do decode (s), medido pelo adapter. */
    val decodeS: Double = 0.0,
    val inferMs: Long? = null,
    val queueMs: Long? = null,
    val voltasCpu: Int = 0,
    val passosCpu: Int = 0,
    val passosHtp: Int = 0,
    val motivoVoltaCpu: String? = null,
    val tokensGerados: Int = 0,
    val loopAbortado: Boolean = false,
    val truncado: Boolean = false,
    val thermalStatus: Int = 0,
    val headroom: Double? = null,
    val skinC: Double? = null,
    val rota: String? = null,
    /** `SUCCESS`, `NO_SPEECH`, `FAILED` ou `CANCELLED`. */
    val terminal: String = "SUCCESS",
    val erro: String? = null,
    val motivo: String? = null,
)

/** Decodificador injetado: recebe a chave e o PCM16LE já recortado (+ pad). */
fun interface Asw6bDecoder {
    fun decode(key: Asw6bKey, pcm16: ByteArray): Asw6bDecode
}

/** Recorte exato do PCM16LE mono (16 kHz) e digest. */
object Asw6bPcm16 {
    const val RATE: Int = 16_000
    const val BYTES_PER_SAMPLE: Int = 2

    /**: [ws, we) do PCM + [padSamples] de silêncio digital (zeros) no fim. */
    fun slice(pcm: ByteArray, wsSample: Long, weSample: Long, padSamples: Long): ByteArray {
        require(pcm.size % BYTES_PER_SAMPLE == 0) { "PCM 16-bit com número ímpar de bytes: ${pcm.size}" }
        val total = pcm.size.toLong() / BYTES_PER_SAMPLE
        require(wsSample >= 0L) { "ws_sample negativo: $wsSample" }
        require(weSample > wsSample) { "janela vazia/invertida: [$wsSample, $weSample)" }
        require(weSample <= total) { "we_sample $weSample além do PCM ($total amostras)" }
        require(padSamples >= 0L) { "pad_samples negativo: $padSamples" }
        val audioBytes = (weSample - wsSample) * BYTES_PER_SAMPLE
        val padBytes = padSamples * BYTES_PER_SAMPLE
        require(audioBytes + padBytes <= Int.MAX_VALUE) { "janela grande demais para um array" }
        val out = ByteArray((audioBytes + padBytes).toInt())
        val from = (wsSample * BYTES_PER_SAMPLE).toInt()
        pcm.copyInto(out, 0, from, from + audioBytes.toInt())
        return out
    }

    fun sha256Hex(bytes: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").digest(bytes)
        return h.joinToString("") { "%02x".format(it) }
    }
}

/** Parse/validação do `manifest.json` da coleta. */
object Asw6bManifest {
    /**
     * Formato: `{"chaves":[{"id","bloco","caminho","ws_sample","we_sample",
     * "pad_samples","papel"?,"origem"?}]}`. Os blocos precisam ser contíguos
     * (cada `bloco` forma um lote na ordem do manifesto).
     */
    fun parse(text: String, pcmBytes: Int): List<Asw6bKey> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("chaves") ?: error("manifesto sem 'chaves'")
        val out = ArrayList<Asw6bKey>(arr.length())
        val ids = HashSet<String>()
        val geoms = HashSet<String>()
        val closedBlocks = HashSet<String>()
        var currentBlock: String? = null
        val total = pcmBytes.toLong() / Asw6bPcm16.BYTES_PER_SAMPLE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: error("chave $i não é objeto")
            val id = o.optString("id", "").trim()
            val bloco = o.optString("bloco", "").trim()
            val caminho = o.optString("caminho", "").trim().lowercase()
            val ws = o.optLong("ws_sample", -1L)
            val we = o.optLong("we_sample", -1L)
            val pad = o.optLong("pad_samples", -1L)
            val papel = o.optString("papel", "coleta")
            val origem = o.optString("origem", "")
            require(id.isNotEmpty()) { "chave $i sem id" }
            require(bloco.isNotEmpty()) { "chave $id sem bloco" }
            require(caminho == "vivo" || caminho == "arquivo") {
                "chave $id com caminho inválido: '$caminho' (use vivo|arquivo)"
            }
            require(ws >= 0L && we > ws && pad >= 0L) { "chave $id com geometria inválida: [$ws,$we) pad=$pad" }
            require(we <= total) { "chave $id: we_sample=$we além do PCM ($total amostras)" }
            require(ids.add(id)) { "id duplicado no manifesto: $id" }
            if (bloco != currentBlock) {
                currentBlock?.let { closedBlocks.add(it) }
                require(bloco !in closedBlocks) { "bloco '$bloco' não é contíguo no manifesto" }
                currentBlock = bloco
            }
            val key = Asw6bKey(id, bloco, caminho, ws, we, pad, papel, origem)
            // Cópia da mesma geometria/caminho só é permitida quando declarada
            // como sentinela (repetição intencional para não determinismo).
            if (!key.isSentinela) {
                require(geoms.add(key.chaveGeometria)) {
                    "geometria repetida sem papel sentinela: ${key.chaveGeometria} ($id)"
                }
            } else {
                geoms.add(key.chaveGeometria)
            }
            out.add(key)
        }
        require(out.isNotEmpty()) { "manifesto sem chaves" }
        return out
    }
}

/** Execução da coleta: lotes, retomada idempotente e JSONL por decode. */
class Asw6bCollection(
    private val pcmBytes: ByteArray,
    val pcmSha256: String,
    private val keys: List<Asw6bKey>,
    private val outFile: File,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(pcmBytes.isNotEmpty() && pcmBytes.size % 2 == 0) { "PCM inválido" }
        require(pcmSha256.length == 64) { "pcm_sha256 inválido" }
        require(keys.isNotEmpty()) { "coleta sem chaves" }
        val ids = HashSet<String>()
        val semSentinela = HashSet<String>()
        for (k in keys) {
            require(ids.add(k.id)) { "id duplicado: ${k.id}" }
            if (!k.isSentinela) require(semSentinela.add(k.chaveGeometria)) {
                "geometria repetida sem papel sentinela: ${k.chaveGeometria}"
            }
        }
    }

    data class Result(
        val decoded: Int,
        val skipped: Int,
        val blocksRun: Int,
        val abortedReason: String?,
        val remaining: Int,
    )

    private data class Existing(val done: Set<String>, val rewritten: Boolean, val validLines: List<String>)

    private fun readExisting(): Existing {
        if (!outFile.isFile) return Existing(emptySet(), false, emptyList())
        val raw = outFile.readText(Charsets.UTF_8)
        val lines = raw.split('\n')
        val valid = ArrayList<String>()
        val done = HashSet<String>()
        var droppedTail = false
        val lastNonBlank = lines.indexOfLast { it.isNotBlank() }
        for ((i, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val o = runCatching { JSONObject(line) }.getOrNull()
            if (o == null) {
                if (i == lastNonBlank) {
                    droppedTail = true
                    continue
                }
                error("JSONL corrompido na linha ${i + 1}: $line")
            }
            if (o.optString("event") == EVENT_RECEIPT) {
                val id = o.optString("id", "")
                require(id.isNotBlank()) { "recibo sem id na linha ${i + 1}" }
                check(done.add(id)) { "id duplicado no JSONL: $id" }
            }
            valid.add(line)
        }
        val needsRewrite = droppedTail || (valid.isNotEmpty() && !raw.endsWith("\n"))
        if (needsRewrite) rewrite(valid)
        return Existing(done, needsRewrite, valid)
    }

    private fun rewrite(lines: List<String>) {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, outFile.name + ".tmp")
        tmp.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n", Charsets.UTF_8)
        if (outFile.exists()) outFile.delete()
        if (!tmp.renameTo(outFile)) {
            tmp.copyTo(outFile, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Executa as chaves ainda não gravadas, em lotes na ordem do manifesto.
     * [beforeBlock] roda no início de cada lote pendente (ex.: descanso/térmica);
     * [abortReason] é consultado depois de cada decode (o recibo do decode é
     * gravado antes de interromper). Ambos devolvem motivo ou `null`.
     */
    fun run(
        decoder: Asw6bDecoder,
        beforeBlock: (bloco: String, keys: List<Asw6bKey>) -> String? = { _, _ -> null },
        afterBlock: (bloco: String) -> Unit = {},
        abortReason: (Asw6bKey, Asw6bDecode) -> String? = { _, _ -> null },
    ): Result {
        val existing = readExisting()
        val done = HashSet(existing.done)
        val blocks = LinkedHashMap<String, MutableList<Asw6bKey>>()
        for (k in keys) blocks.getOrPut(k.bloco) { mutableListOf() }.add(k)
        outFile.parentFile?.mkdirs()
        val writer = OutputStreamWriter(FileOutputStream(outFile, true), Charsets.UTF_8)
        var decoded = 0
        var skipped = 0
        var blocksRun = 0
        var aborted: String? = null
        try {
            for ((bloco, list) in blocks) {
                val pending = list.filter { it.id !in done }
                skipped += list.size - pending.size
                if (pending.isEmpty()) continue
                val gate = beforeBlock(bloco, pending)
                if (gate != null) {
                    writeLine(writer, JSONObject()
                        .put("event", EVENT_ABORT).put("motivo", gate).put("bloco", bloco)
                        .put("fase", "before_block").put("ts", nowMs()))
                    aborted = gate
                    break
                }
                blocksRun += 1
                for (k in pending) {
                    val slice = Asw6bPcm16.slice(pcmBytes, k.wsSample, k.weSample, k.padSamples)
                    val t0 = nowMs()
                    val dec = decoder.decode(k, slice)
                    val wallMs = maxOf(0L, nowMs() - t0)
                    val decodeS = if (dec.decodeS > 0.0) dec.decodeS else wallMs / 1000.0
                    val receipt = receiptJson(k, dec, slice, decodeS)
                    writeLine(writer, receipt)
                    done.add(k.id)
                    decoded += 1
                    val reason = abortReason(k, dec)
                    if (reason != null) {
                        writeLine(writer, JSONObject()
                            .put("event", EVENT_ABORT).put("motivo", reason)
                            .put("id", k.id).put("bloco", bloco).put("fase", "after_decode")
                            .put("ws_sample", k.wsSample).put("we_sample", k.weSample)
                            .put("pad_samples", k.padSamples).put("ts", nowMs()))
                        aborted = reason
                        break
                    }
                }
                if (aborted != null) break
                afterBlock(bloco)
            }
        } finally {
            writer.close()
        }
        return Result(decoded, skipped, blocksRun, aborted, keys.count { it.id !in done })
    }

    private fun receiptJson(k: Asw6bKey, dec: Asw6bDecode, slice: ByteArray, decodeS: Double): JSONObject {
        val o = JSONObject()
        o.put("event", EVENT_RECEIPT)
        o.put("gen", 1)
        o.put("ts", nowMs())
        o.put("id", k.id)
        o.put("bloco", k.bloco)
        o.put("caminho", k.caminho)
        o.put("papel", k.papel)
        if (k.origem.isNotBlank()) o.put("origem", k.origem)
        o.put("reason", "COLETA")
        o.put("level", "SEGMENT")
        o.put("ws_sample", k.wsSample)
        o.put("we_sample", k.weSample)
        o.put("pad_samples", k.padSamples)
        o.put("ws_ms", k.wsSample / 16L)
        o.put("we_ms", k.weSample / 16L)
        o.put("decode_s", decodeS)
        o.put("infer_ms", dec.inferMs ?: JSONObject.NULL)
        o.put("queue_ms", dec.queueMs ?: JSONObject.NULL)
        o.put("voltas_cpu", dec.voltasCpu)
        o.put("passos_cpu", dec.passosCpu)
        o.put("passos_htp", dec.passosHtp)
        o.put("motivo_volta_cpu", dec.motivoVoltaCpu ?: JSONObject.NULL)
        o.put("tokens_gerados", dec.tokensGerados)
        o.put("loop_abortado", dec.loopAbortado)
        o.put("truncado", dec.truncado)
        o.put("thermal_status", dec.thermalStatus)
        o.put("headroom", dec.headroom ?: JSONObject.NULL)
        o.put("skin_c", dec.skinC ?: JSONObject.NULL)
        o.put("rota", dec.rota ?: JSONObject.NULL)
        o.put("terminal", dec.terminal)
        if (dec.erro != null) o.put("erro", dec.erro)
        if (dec.motivo != null) o.put("motivo", dec.motivo)
        o.put("words_raw", JSONArray(dec.wordsRaw))
        val segs = JSONArray()
        for (s in dec.segments) {
            segs.put(JSONObject().put("text", s.text).put("t0_ms", s.t0Ms).put("t1_ms", s.t1Ms))
        }
        o.put("segments", segs)
        o.put("pcm_sha256", Asw6bPcm16.sha256Hex(slice))
        o.put("pcm_bytes", slice.size)
        return o
    }

    private fun writeLine(w: OutputStreamWriter, o: JSONObject) {
        w.write(o.toString())
        w.write("\n")
        w.flush()
    }

    companion object {
        const val EVENT_RECEIPT: String = "live_stream_pass_receipt"
        const val EVENT_ABORT: String = "asw6b_coleta_interrompida"
    }
}
