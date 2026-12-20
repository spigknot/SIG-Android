package br.gov.sp.pcsp.launcher

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * ASW7A §2.7 — áudio da sessão do modo "ao vivo como prévia".
 *
 * Grava um WAV PCM 16 kHz mono s16le **incremental** em
 * `cacheDir/whisper_sessoes/<sessao>/sessao-<sessao>.wav`. Nome e pasta são
 * próprios do modo: a varredura de órfãos do spool (`sig-live-pcm-*.bin`) não
 * casa com eles e nunca apaga este áudio. A retenção segue a política existente
 * do app (`AppCacheManager.clearAll` — botão "Limpar cache" — e
 * `AppCacheManager.cleanOlderThanOneDay` na inicialização).
 *
 * O cabeçalho WAV nasce com tamanhos provisórios e é corrigido no [close]
 * (término da sessão). Nada do conteúdo é escrito em log. Em erro de I/O a
 * escrita falha para o chamador decidir (não inventa sessão sem áudio).
 */
class WhisperSessionAudio private constructor(
    val directory: File,
    val file: File,
    private val raf: RandomAccessFile,
) : Closeable {

    private var closed = false
    private var pcmBytes: Long = 0L

    val path: String get() = file.absolutePath
    val bytesWritten: Long get() = pcmBytes

    /**
     * ASW7A2 §2.4 — lê PCM16LE de `[fromSample, toSample)` direto do WAV da
     * sessão (usado pela conclusão depois do terminal, quando o buffer/spool
     * do contrato já não é a fonte). Devolve `null` se o trecho ainda não foi
     * escrito (nunca inventa zeros). O cabeçalho provisório não afeta os dados
     * (começam em [HEADER_BYTES]).
     */
    @Synchronized
    fun readPcm16(fromSample: Long, toSample: Long): ByteArray? {
        require(fromSample >= 0L && toSample >= fromSample) { "faixa inválida: $fromSample..$toSample" }
        val samples = toSample - fromSample
        if (samples == 0L) return ByteArray(0)
        val offset = HEADER_BYTES + fromSample * 2L
        val length = samples * 2L
        if (offset + length > HEADER_BYTES + pcmBytes) return null
        return runCatching {
            val reader = file.inputStream()
            reader.use { input ->
                var skipped = 0L
                while (skipped < offset) {
                    val s = input.skip(offset - skipped)
                    if (s <= 0L) return@use null
                    skipped += s
                }
                val out = ByteArray(length.toInt())
                var read = 0
                while (read < out.size) {
                    val r = input.read(out, read, out.size - read)
                    if (r < 0) return@use null
                    read += r
                }
                out
            }
        }.getOrNull()
    }

    /** Consome PCM16LE (bytes ímpares ficam para o próximo pedaço). */
    @Synchronized
    fun writePcm16(bytes: ByteArray, length: Int = bytes.size) {
        if (closed) error("sessão de áudio já fechada: ${file.name}")
        require(length in 0..bytes.size) { "recorte inválido: $length" }
        if (length == 0) return
        // O WAV precisa de número par de bytes; o chamador (Activity) já
        // preserva o carry ímpar e entrega PCM par. Falhar é mais honesto que
        // gravar áudio desalinhado.
        require(length % 2 == 0) { "PCM transportado com byte ímpar sem carry" }
        raf.seek(HEADER_BYTES + pcmBytes)
        raf.write(bytes, 0, length)
        pcmBytes += length
    }

    /** Fecha o arquivo e corrige RIFF/data sizes (idempotente). */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            val dataSize = pcmBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val riffSize = (dataSize + 36).coerceAtMost(Int.MAX_VALUE - 8)
            raf.seek(0)
            raf.write("RIFF".toByteArray(Charsets.US_ASCII))
            raf.write(le32(riffSize))
            raf.write("WAVE".toByteArray(Charsets.US_ASCII))
            raf.write("fmt ".toByteArray(Charsets.US_ASCII))
            raf.write(le32(16))
            raf.write(le16(1))
            raf.write(le16(1))
            raf.write(le32(16_000))
            raf.write(le32(16_000 * 2))
            raf.write(le16(2))
            raf.write(le16(16))
            raf.write("data".toByteArray(Charsets.US_ASCII))
            raf.write(le32(dataSize))
            raf.seek(HEADER_BYTES + pcmBytes)
            raf.fd.sync()
        } finally {
            runCatching { raf.close() }
        }
    }

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
    )

    private fun le16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    companion object {
        const val ROOT_DIR_NAME: String = "whisper_sessoes"
        const val FILE_PREFIX: String = "sessao-"
        const val HEADER_BYTES: Int = 44

        /**
         * Abre uma sessão de áudio em `cacheDir/whisper_sessoes/<sessao>/`. O
         * `sessionId` deve ser único por job (geração + instante); caracteres
         * fora de `[A-Za-z0-9_-]` são substituídos por `_`.
         */
        fun open(cacheDir: File, sessionId: String): WhisperSessionAudio {
            val safe = sessionId.map { c ->
                if (c.isLetterOrDigit() || c == '_' || c == '-') c else '_'
            }.joinToString("").ifBlank { "sessao" }
            val dir = File(File(cacheDir, ROOT_DIR_NAME), safe)
            if (!dir.exists() && !dir.mkdirs()) error("não foi possível criar a pasta do áudio da sessão: ${dir.path}")
            val file = File(dir, "$FILE_PREFIX$safe.wav")
            val raf = RandomAccessFile(file, "rw")
            raf.setLength(0L)
            raf.write(ByteArray(HEADER_BYTES))
            raf.seek(HEADER_BYTES.toLong())
            return WhisperSessionAudio(dir, file, raf)
        }
    }
}
