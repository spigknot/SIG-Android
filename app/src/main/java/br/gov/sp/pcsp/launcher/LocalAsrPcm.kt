package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PCM 16 kHz mono: conversoes exatas e WAV PCM16 LE (§5, §7).
 *
 * Normalizacao do streaming: `pcm / 32768f`. Leitura por faixa (`readRange`)
 * evita carregar audio longo inteiro na memoria.
 */
object LocalAsrPcm {
    const val SAMPLE_RATE = 16000

    fun normalizeShort(sample: Short): Float = sample / 32768f

    fun shortsToFloat(samples: ShortArray): FloatArray =
        FloatArray(samples.size) { normalizeShort(samples[it]) }

    fun floatsToShorts(samples: FloatArray): ShortArray =
        ShortArray(samples.size) { index ->
            val scaled = (samples[index] * 32768f).toInt()
            scaled.coerceIn(-32768, 32767).toShort()
        }

    /** Amostras lidas de um WAV PCM16. */
    data class WavData(val samples: ShortArray, val sampleRate: Int, val channels: Int) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is WavData) return false
            return sampleRate == other.sampleRate && channels == other.channels &&
                samples.contentEquals(other.samples)
        }

        override fun hashCode(): Int =
            31 * (31 * sampleRate + channels) + samples.contentHashCode()
    }

    private data class WavHeader(
        val sampleRate: Int,
        val channels: Int,
        val dataOffset: Long,
        val dataBytes: Long
    )

    private fun parseHeader(file: File, requireReady: Boolean = false): WavHeader {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(44)
            if (raf.length() < 44) throw IllegalArgumentException("WAV curto demais: ${file.path}")
            raf.readFully(header)
            val riffSize = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(4).toLong() and 0xffffffffL
            fun tag(offset: Int): String =
                String(header, offset, 4, Charsets.US_ASCII)
            if (tag(0) != "RIFF" || tag(8) != "WAVE") {
                throw IllegalArgumentException("nao e WAV: ${file.path}")
            }
            // fmt pode nao estar no offset fixo em WAVs estendidos: varrer chunks.
            if (requireReady) require(riffSize + 8 == raf.length())
            var offset = 12L
            var sampleRate = 0
            var channels = 0
            var dataOffset = -1L
            var dataBytes = 0L
            while (offset + 8 <= raf.length()) {
                raf.seek(offset)
                val chunkTag = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                val sizeBytes = ByteArray(4).also { raf.readFully(it) }
                val chunkSize = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int.toLong()
                val chunkData = offset + 8
                require(chunkSize >= 0 && chunkSize <= raf.length() - chunkData)
                when (chunkTag) {
                    "fmt " -> {
                        require(chunkSize >= 16)
                        val fmt = ByteArray(16)
                        raf.seek(chunkData)
                        raf.readFully(fmt)
                        val fmtBuffer = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        channels = fmtBuffer.getShort(2).toInt()
                        sampleRate = fmtBuffer.getInt(4)
                        if (requireReady) {
                            require(fmtBuffer.getShort(0).toInt() == 1 && channels == 1 && sampleRate == 16000)
                            require(fmtBuffer.getInt(8) == 32000 && fmtBuffer.getShort(12).toInt() == 2 &&
                                fmtBuffer.getShort(14).toInt() == 16)
                        }
                    }
                    "data" -> {
                        dataOffset = chunkData
                        dataBytes = chunkSize
                    }
                }
                if (chunkTag == "data" && sampleRate > 0) break
                offset = chunkData + chunkSize + (chunkSize % 2L)
            }
            if (sampleRate <= 0 || dataOffset < 0) {
                throw IllegalArgumentException("WAV invalido (fmt/data): ${file.path}")
            }
            return WavHeader(sampleRate, channels, dataOffset, dataBytes)
        }
    }

    /** Lê somente cabeçalhos e limites dos chunks, nunca o áudio inteiro. */
    fun readyForInference(file: File): Boolean = try {
        val bytes = parseHeader(file, requireReady = true).dataBytes
        bytes > 0 && bytes % 2L == 0L
    } catch (_: java.io.IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /** Total de amostras (por canal) do WAV. */
    fun sampleCount(file: File): Long {
        val header = parseHeader(file)
        val frameBytes = maxOf(1, header.channels) * 2L
        return header.dataBytes / frameBytes
    }

    /** Le o WAV inteiro (apenas para entradas curtas/testes). */
    fun readWav(file: File): WavData {
        val header = parseHeader(file)
        val channels = maxOf(1, header.channels)
        val totalSamples = (header.dataBytes / (channels * 2L)).toInt()
        val all = readRange(file, 0, totalSamples.toLong())
        val mono = if (channels == 1) {
            all
        } else {
            ShortArray(totalSamples) { i -> all[i * channels] }
        }
        return WavData(mono, header.sampleRate, channels)
    }

    /** Le `[start, end)` amostras normalizadas em float (canal esquerdo se multicanal). */
    fun readRangeFloat(file: File, start: Long, end: Long): FloatArray =
        shortsToFloat(readRange(file, start, end))

    /** Le `[start, end)` amostras PCM do canal 0, sem carregar o arquivo todo. */
    fun readRange(file: File, start: Long, end: Long): ShortArray {
        val header = parseHeader(file)
        val channels = maxOf(1, header.channels)
        val count = (end - start).coerceAtLeast(0L).toInt()
        val out = ShortArray(count)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(header.dataOffset + start * channels * 2L)
            val bytes = ByteArray(count * channels * 2)
            raf.readFully(bytes)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                out[i] = buffer.getShort(i * channels * 2)
            }
        }
        return out
    }

    /** RMS (float) da faixa — usado pela busca de corte silencioso do TAGARELA. */
    fun rmsOfRange(file: File, start: Long, end: Long): Double {
        val samples = readRange(file, start, end)
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (sample in samples) {
            val v = sample / 32768.0
            sum += v * v
        }
        return kotlin.math.sqrt(sum / samples.size)
    }

    /** Escreve WAV PCM16 LE 16 kHz mono canonico (44 bytes de cabecalho). */
    fun writeWav16Mono(file: File, samples: ShortArray) {
        file.parentFile?.mkdirs()
        val dataBytes = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(SAMPLE_RATE)
        header.putInt(SAMPLE_RATE * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes)
        file.outputStream().use { out ->
            out.write(header.array())
            val data = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { data.putShort(it) }
            out.write(data.array())
        }
    }

    /** Escreve WAV a partir de floats normalizados. */
    fun writeWav16MonoFloat(file: File, samples: FloatArray) {
        writeWav16Mono(file, floatsToShorts(samples))
    }
}
