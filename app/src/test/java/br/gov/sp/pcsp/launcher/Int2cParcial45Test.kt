package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/**
 * INT-2C §2.3/§3.3 — em áudio de 45 min, um parcial na primeira parte, no meio
 * ou na última não encerra o arquivo: o resto é transcrito, nada duas vezes, e o
 * resultado final é parcial com o intervalo que faltou e o motivo.
 */
class Int2cParcial45Test {
    @get:Rule val temp = TemporaryFolder()

    private fun writeHeader(out: FileOutputStream, dataBytes: Int) {
        val h = ByteArray(44)
        fun ascii(off: Int, s: String) { for (i in s.indices) h[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte()
            h[off + 2] = (v ushr 16).toByte(); h[off + 3] = (v ushr 24).toByte()
        }
        fun i16(off: Int, v: Int) { h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte() }
        ascii(0, "RIFF"); i32(4, 36 + dataBytes); ascii(8, "WAVE"); ascii(12, "fmt ")
        i32(16, 16); i16(20, 1); i16(22, 1); i32(24, 16_000); i32(28, 32_000)
        i16(32, 2); i16(34, 16); ascii(36, "data"); i32(40, dataBytes)
        out.write(h)
    }

    private fun wav45(): File {
        val rate = 16_000
        val seconds = 45 * 60
        val total = seconds.toLong() * rate
        // Pausas de 0,5 s nos pontos de parada e no fim dos blocos de 20 min
        // (para o corte por silêncio cair exatamente no limite do bloco).
        val silencios = listOf(
            9_600_000L to 9_608_000L,     // 10:00.0-10:00.5
            19_192_000L to 19_200_000L,   // 19:59.5-20:00
            28_792_000L to 28_808_000L,   // 29:59.5-30:00.5
            38_392_000L to 38_400_000L,   // 39:59.5-40:00
            40_320_000L to 40_328_000L,   // 42:00.0-42:00.5
        )
        val file = File(temp.root, "longo-45min.wav")
        FileOutputStream(file).use { writeHeader(it, (total * 2).toInt()) }
        FileOutputStream(file, true).use { out ->
            val sec = ByteArray(rate * 2)
            for (s in 0 until seconds) {
                val base = s.toLong() * rate
                var o = 0
                for (i in 0 until rate) {
                    val pos = base + i
                    val sil = silencios.any { pos >= it.first && pos < it.second }
                    val v = if (sil) 0 else (((i / 2) % 1000) - 500)
                    sec[o++] = (v and 0xFF).toByte()
                    sec[o++] = ((v shr 8) and 0xFF).toByte()
                }
                out.write(sec)
            }
        }
        return file
    }

    @Test(timeout = 300_000)
    fun parcialEm45MinNaPrimeiraNoMeioENaUltima() {
        val wav = wav45()
        data class Caso(val nome: String, val parcialNo: Int, val cobertas: Int, val tamanhos: List<Int>, val msgIni: String, val msgFim: String, val esperado: String)
        val min = 16_000 * 60
        val casos = listOf(
            Caso("primeira", 1, 10 * min, listOf(20 * min, 20 * min, 15 * min - 8_000), "600000", "600500", "p1 p2 p3"),
            Caso("meio", 2, 10 * min, listOf(20 * min, 20 * min, 45 * min - (30 * min + 8_000)), "1800000", "1800500", "p1 p2 p3"),
            Caso("ultima", 3, 2 * min, listOf(20 * min, 20 * min, 5 * min, 45 * min - (42 * min + 8_000)), "2520000", "2520500", "p1 p2 p3 p4"),
        )
        for (caso in casos) {
            val sizes = ArrayList<Int>()
            var n = 0
            val backend = object : WhisperOfflineBackend {
                override val routeLabel = "fake"
                override val params: Map<String, Any?> = mapOf("rota" to "fake")
                override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit): WhisperOfflineChunk {
                    n++
                    sizes += pcm.size
                    onPartialText("p$n")
                    return if (n == caso.parcialNo) {
                        WhisperOfflineChunk.Text("p$n", "fake", partial = true, coveredSamples = caso.cobertas, partialReason = "limite de teste")
                    } else WhisperOfflineChunk.Text("p$n", "fake")
                }
                override fun close() {}
            }
            val engine = WhisperOfflineEngine("m", PreviewBlockRoute.ORT_CPU, "pt", backend)
            val out = engine.transcribe(wav, { false }, {})
            engine.close()
            println("${caso.nome}: status=${out.status} partial=${out.partial} msg='${out.message}' texto='${out.text}' sizes=$sizes")
            assertEquals("${caso.nome}: status", TranscriptionOutcome.Status.SUCCESS, out.status)
            assertTrue("${caso.nome}: resultado parcial", out.partial)
            assertEquals("${caso.nome}: texto completo", caso.esperado, out.text)
            assertTrue("${caso.nome}: motivo no message '${out.message}'",
                out.message.contains("limite de teste") && out.message.contains("parcial"))
            assertTrue("${caso.nome}: intervalo que faltou '${out.message}'",
                out.message.contains(caso.msgIni) && out.message.contains(caso.msgFim))
            assertEquals("${caso.nome}: blocos/retomada sem repetir", caso.tamanhos, sizes)
            val rep = engine.lastReport!!
            assertTrue("${caso.nome}: relatório registra os blocos", rep.chunks.size == caso.tamanhos.size)
        }
    }
}
