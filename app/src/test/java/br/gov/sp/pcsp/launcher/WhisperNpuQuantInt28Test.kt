package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-28 — a otimização de `quantizar`/`desquantizar` (faixa/dtype hoisted)
 * tem de ser INERTE: mesma conta, mesmos bits. Este teste compara, por
 * codificação real do manifesto, contra a implementação elemento-a-elemento
 * original (`codigo`/`valor`), em todos os dtypes do Small 2G.
 */
class WhisperNpuQuantInt28Test {

    private val dtypes = listOf(
        "QNN_DATATYPE_UFIXED_POINT_16",
        "QNN_DATATYPE_UFIXED_POINT_8",
        "QNN_DATATYPE_SFIXED_POINT_8",
        "QNN_DATATYPE_SFIXED_POINT_16",
        "QNN_DATATYPE_INT_32",
    )

    @Test
    fun `desquantizar hoisted e identico ao valor elemento a elemento`() {
        val escala = 0.0012925398768857121
        val offset = -17867
        var semente = 0x12345678L
        for (dtype in dtypes) {
            val bytesPor = WhisperNpuQuant.bytesPorElemento(dtype)
            val n = 4096
            val bytes = ByteArray(n * bytesPor)
            for (i in bytes.indices) {
                semente = (semente * 6364136223846793005L + 1442695040888963407L)
                bytes[i] = (semente ushr 24).toByte()
            }
            val obtido = WhisperNpuQuant.desquantizar(bytes, escala, offset, dtype)
            val esperado = FloatArray(n) {
                WhisperNpuQuant.valor(WhisperNpuQuant.codigoEm(bytes, it, dtype), escala, offset)
            }
            assertEquals("tamanho $dtype", n, obtido.size)
            for (i in 0 until n) {
                assertEquals(
                    "$dtype idx=$i",
                    java.lang.Float.floatToRawIntBits(esperado[i]),
                    java.lang.Float.floatToRawIntBits(obtido[i]),
                )
            }
        }
    }

    @Test
    fun `quantizar hoisted e identico ao codigo elemento a elemento`() {
        val escala = 4.677007018472068e-05
        val offset = -32072
        var semente = 0x5eed5eedL
        val valores = FloatArray(4096) {
            semente = (semente * 6364136223846793005L + 1442695040888963407L)
            ((semente ushr 11).toDouble() / (1L shl 53).toDouble() * 4.0 - 1.0).toFloat()
        }
        for (dtype in dtypes) {
            val obtido = WhisperNpuQuant.quantizar(valores, escala, offset, dtype)
            val bytesPor = WhisperNpuQuant.bytesPorElemento(dtype)
            assertEquals("tamanho $dtype", valores.size * bytesPor, obtido.size)
            for (i in valores.indices) {
                val c = WhisperNpuQuant.codigo(valores[i], escala, offset, dtype)
                val got = WhisperNpuQuant.codigoEm(obtido, i, dtype)
                assertEquals("$dtype idx=$i", c, got)
            }
        }
    }

    @Test
    fun `desquantizar do logits pequeno de 51865 termina rapido no JVM`() {
        val bytes = ByteArray(51865 * 2) { (it * 31).toByte() }
        repeat(3) { WhisperNpuQuant.desquantizar(bytes, 0.00129, -17867, "QNN_DATATYPE_UFIXED_POINT_16") }
        val t0 = System.nanoTime()
        repeat(20) {
            assertEquals(51865, WhisperNpuQuant.desquantizar(
                bytes, 0.0012925398768857121, -17867, "QNN_DATATYPE_UFIXED_POINT_16",
            ).size)
        }
        val msPorChamada = (System.nanoTime() - t0) / 1_000_000.0 / 20.0
        assertTrue("desquantizar levou $msPorChamada ms por chamada", msPorChamada < 20.0)
    }
}
