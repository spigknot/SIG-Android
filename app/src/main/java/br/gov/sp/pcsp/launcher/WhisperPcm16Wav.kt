package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * INT-2B §3 — leitura/escrita STREAMING do WAV PCM16 mono 16 kHz que a tela
 * entrega ao motor de arquivos.
 *
 * O motor não converte nem aplica VAD: um WAV fora desse formato é recusado
 * com motivo. O arquivo é lido por partes (nunca `readBytes` do arquivo inteiro),
 * para que um áudio de 45 min não carregue 90 MB de bytes além da janela do
 * motor; o chamador decide o tamanho da janela.
 */
object WhisperPcm16Wav {

    data class Info(
        val dataOffset: Long,
        val dataBytes: Long,
        val sampleRate: Int,
        val channels: Int,
        val bits: Int,
    ) {
        val samples: Long get() = dataBytes / 2L
    }

    /** Cabeçalho + `data`; lança IllegalArgumentException com o motivo. */
    fun info(file: File): Info {
        if (!file.isFile) throw IllegalArgumentException("WAV ausente: ${file.absolutePath}")
        val tamanhoArquivo = file.length()
        if (tamanhoArquivo <= 44L) throw IllegalArgumentException("arquivo pequeno demais para WAV")
        RandomAccessFile(file, "r").use { raf ->
            val inicio = ByteArray(12)
            raf.readFully(inicio)
            if (String(inicio, 0, 4, Charsets.US_ASCII) != "RIFF") {
                throw IllegalArgumentException("nao e RIFF")
            }
            if (String(inicio, 8, 4, Charsets.US_ASCII) != "WAVE") {
                throw IllegalArgumentException("nao e WAVE")
            }
            var taxa = 0
            var canais = 0
            var bits = 0
            var dataOffset = -1L
            var dataBytes = -1L
            var pos = 12L
            while (pos + 8L <= tamanhoArquivo) {
                raf.seek(pos)
                val cab = ByteArray(8)
                raf.readFully(cab)
                val id = String(cab, 0, 4, Charsets.US_ASCII)
                val tamanho = leInt(cab, 4).toLong() and 0xffffffffL
                if (pos + 8L + tamanho > tamanhoArquivo) {
                    throw IllegalArgumentException("chunk $id alem do fim do arquivo")
                }
                if (id == "fmt ") {
                    if (tamanho < 16L) throw IllegalArgumentException("chunk fmt com $tamanho bytes (< 16)")
                    val fmt = ByteArray(minOf(tamanho, 40L).toInt())
                    raf.readFully(fmt)
                    val formato = leShort(fmt, 0)
                    canais = leShort(fmt, 2)
                    taxa = leInt(fmt, 4)
                    bits = leShort(fmt, 14)
                    if (formato != 1) {
                        throw IllegalArgumentException("formato WAV $formato: exige PCM inteiro")
                    }
                } else if (id == "data") {
                    dataOffset = pos + 8L
                    dataBytes = tamanho
                    break
                }
                pos += 8L + tamanho + (tamanho and 1L)
            }
            if (taxa != 16_000) throw IllegalArgumentException("taxa ${taxa} Hz: exige 16000")
            if (canais != 1) throw IllegalArgumentException("audio com $canais canais: exige mono")
            if (bits != 16) throw IllegalArgumentException("audio com $bits bits: exige PCM 16")
            if (dataOffset <= 0L || dataBytes <= 0L) {
                throw IllegalArgumentException("chunk data ausente ou vazio")
            }
            if (dataBytes % 2L != 0L) throw IllegalArgumentException("PCM com numero impar de bytes")
            if (dataOffset + dataBytes > tamanhoArquivo) {
                throw IllegalArgumentException("WAV truncado: data alem do fim do arquivo")
            }
            return Info(dataOffset, dataBytes, taxa, canais, bits)
        }
    }

    /**
     * Lê [count] amostras a partir de [startSample], em FloatArray (−1..1).
     * O chamador limita [count] (janela do motor); a leitura é em blocos.
     */
    fun readSamples(file: File, info: Info, startSample: Long, count: Int): FloatArray {
        require(startSample >= 0L && count >= 0) { "intervalo invalido" }
        require(startSample + count <= info.samples) {
            "intervalo [$startSample, ${startSample + count}) fora de ${info.samples} amostras"
        }
        val saida = FloatArray(count)
        if (count == 0) return saida
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset + startSample * 2L)
            val bloco = ByteArray(64 * 1024)
            var lido = 0
            var escritas = 0
            while (escritas < count) {
                val amostrasNesteBloco = minOf((count - escritas), bloco.size / 2)
                val bytes = amostrasNesteBloco * 2
                raf.readFully(bloco, 0, bytes)
                var i = 0
                while (i < amostrasNesteBloco) {
                    val lo = bloco[2 * i].toInt() and 0xff
                    val hi = bloco[2 * i + 1].toInt()
                    saida[escritas + i] = (lo or (hi shl 8)) / 32768f
                    i++
                }
                escritas += amostrasNesteBloco
                lido += bytes
            }
            check(lido == count * 2) { "leitura incompleta: $lido de ${count * 2} bytes" }
        }
        return saida
    }

    /** Bytes PCM16LE crus de [startSample, startSample+count), em blocos. */
    fun readPcm16(file: File, info: Info, startSample: Long, count: Int): ByteArray {
        require(startSample >= 0L && count >= 0) { "intervalo invalido" }
        require(startSample + count <= info.samples) {
            "intervalo [$startSample, ${startSample + count}) fora de ${info.samples} amostras"
        }
        val saida = ByteArray(count * 2)
        if (count == 0) return saida
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset + startSample * 2L)
            raf.readFully(saida, 0, saida.size)
        }
        return saida
    }

    /** WAV PCM16 mono 16 kHz de [pcm] (bytes s16le), para o decode nativo. */
    fun write(file: File, pcm: ByteArray) {
        require(pcm.isNotEmpty() && pcm.size % 2 == 0) { "PCM16 vazio/impar" }
        FileOutputStream(file).use { out ->
            val header = ByteArray(44)
            fun putAscii(off: Int, s: String) { for (i in s.indices) header[off + i] = s[i].code.toByte() }
            fun putInt(off: Int, v: Int) {
                header[off] = v.toByte()
                header[off + 1] = (v ushr 8).toByte()
                header[off + 2] = (v ushr 16).toByte()
                header[off + 3] = (v ushr 24).toByte()
            }
            fun putShort(off: Int, v: Int) {
                header[off] = v.toByte()
                header[off + 1] = (v ushr 8).toByte()
            }
            putAscii(0, "RIFF")
            putInt(4, 36 + pcm.size)
            putAscii(8, "WAVE")
            putAscii(12, "fmt ")
            putInt(16, 16)
            putShort(20, 1)
            putShort(22, 1)
            putInt(24, 16_000)
            putInt(28, 16_000 * 2)
            putShort(32, 2)
            putShort(34, 16)
            putAscii(36, "data")
            putInt(40, pcm.size)
            out.write(header)
            out.write(pcm)
        }
    }

    /** Converte bytes s16le em FloatArray (−1..1), mesma regra do ORT. */
    fun pcm16Mono(bytes: ByteArray): FloatArray {
        require(bytes.isNotEmpty() && bytes.size % 2 == 0) { "PCM16 vazio/impar" }
        return FloatArray(bytes.size / 2) { i ->
            val lo = bytes[2 * i].toInt() and 0xff
            val hi = bytes[2 * i + 1].toInt()
            (lo or (hi shl 8)) / 32768f
        }
    }

    /** FloatArray → bytes s16le (para o chunker/native). */
    fun floatsToPcm16(pcm: FloatArray): ByteArray {
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = (pcm[i] * 32768f).toInt().coerceIn(-32768, 32767)
            out[2 * i] = (v and 0xff).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)
}
