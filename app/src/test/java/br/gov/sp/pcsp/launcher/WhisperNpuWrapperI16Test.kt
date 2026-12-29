package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R130/T03 — reescrita UINT16 → INT16 do wrapper EPContext, em JVM.
 *
 * O teste monta um `ModelProto` ONNX mínimo (graph → input/output → type →
 * tensor_type → elem_type) e prova, sem ORT e sem o pacote de 339 MB:
 *
 * 1. só os `elem_type` de IO mudam (4 → 5), e o número de trocas é conhecido;
 * 2. tamanho, nomes e ordem dos tensores ficam iguais;
 * 3. um wrapper já INT16 é reconhecido como jogável (`jaJogavel`);
 * 4. campos fora do caminho de IO (ex.: atributo do nó) **não** são tocados,
 *    mesmo quando carregam o número 4.
 */
class WhisperNpuWrapperI16Test {

    // ------------------------------------------------------- protobuf mínimo

    private class Buf {
        val out = java.io.ByteArrayOutputStream()
        fun varint(valor: Long) {
            var v = valor
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) {
                    out.write(b)
                    return
                }
                out.write(b or 0x80)
            }
        }

        fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

        fun campoVarint(field: Int, valor: Long) {
            tag(field, 0)
            varint(valor)
        }

        fun campoBytes(field: Int, bytes: ByteArray) {
            tag(field, 2)
            varint(bytes.size.toLong())
            out.write(bytes)
        }

        fun rodar(bloco: Buf.() -> Unit) = bloco()

        fun bytes(): ByteArray = out.toByteArray()
    }

    /** `ValueInfoProto` com nome e `elem_type`. */
    private fun valueInfo(nome: String, elemType: Long): ByteArray {
        val tensor = Buf().apply { campoVarint(1, elemType) }.bytes()
        val tipo = Buf().apply { campoBytes(1, tensor) }.bytes()
        return Buf().apply {
            campoBytes(1, nome.toByteArray())
            campoBytes(2, tipo)
        }.bytes()
    }

    /** ModelProto com dois IO e um atributo `int` = 4 fora do caminho de IO. */
    private fun model(entrada: Long, saida: Long, atributo: Long = 4): ByteArray {
        val graph = Buf().apply {
            campoBytes(11, valueInfo("input_features", entrada))
            campoBytes(12, valueInfo("sig_hidden_after_layer_norm", saida))
            // NodeProto.op_type (4, string) e um atributo varint = 4 no campo 5.
            val atributoProto = Buf().apply { campoVarint(5, atributo) }.bytes()
            val node = Buf().apply {
                campoBytes(4, "EPContext".toByteArray())
                campoBytes(5, atributoProto)
            }.bytes()
            campoBytes(1, node)
        }.bytes()
        return Buf().apply {
            campoVarint(1, 8) // ir_version
            campoBytes(7, graph)
        }.bytes()
    }

    /** TensorProto de initializer: `data_type` (2) e `name` (8). */
    private fun inicializador(nome: String, dataType: Long): ByteArray = Buf().apply {
        campoVarint(2, dataType)
        campoBytes(8, nome.toByteArray())
    }.bytes()

    /** NodeProto com `input` (1) repetido e `op_type` (4). */
    private fun node(op: String, vararg entradas: String): ByteArray = Buf().apply {
        for (entrada in entradas) campoBytes(1, entrada.toByteArray())
        campoBytes(4, op.toByteArray())
    }.bytes()

    /**
     * Wrapper como o do Small: entrada quantizada UINT16, par DQ/Q com
     * `input_features_zp` initializer UINT16, `value_info` UINT16 e um
     * initializer UINT16 que NÃO é zero_point (deve ficar intocado).
     */
    private fun modelComDq(): ByteArray {
        val graph = Buf().apply {
            campoBytes(11, valueInfo("input_features", WhisperNpuWrapperI16.TIPO_UINT16.toLong()))
            campoBytes(13, valueInfo("input_features_q", WhisperNpuWrapperI16.TIPO_UINT16.toLong()))
            campoBytes(5, inicializador("input_features_zp", WhisperNpuWrapperI16.TIPO_UINT16.toLong()))
            campoBytes(5, inicializador("constante_nao_zp", WhisperNpuWrapperI16.TIPO_UINT16.toLong()))
            campoBytes(1, node("DequantizeLinear", "input_features", "input_features_scale", "input_features_zp"))
            campoBytes(1, node("QuantizeLinear", "input_features_dq", "input_features_scale", "input_features_zp"))
            campoBytes(1, node("EPContext", "input_features_q"))
        }.bytes()
        return Buf().apply {
            campoVarint(1, 8)
            campoBytes(7, graph)
        }.bytes()
    }

    @Test
    fun `troca so os elem_type de IO e preserva tamanho nomes e atributos`() {
        val original = model(WhisperNpuWrapperI16.TIPO_UINT16.toLong(), WhisperNpuWrapperI16.TIPO_UINT16.toLong())
        val conversao = WhisperNpuWrapperI16.converter(original)

        assertEquals("duas trocas (entrada e saida)", 2, conversao.trocas)
        assertFalse(conversao.jaJogavel)
        assertEquals("mesmo tamanho", original.size, conversao.bytes.size)

        val tipos = WhisperNpuWrapperI16.tiposIo(conversao.bytes)
        assertEquals(listOf("input_features", "sig_hidden_after_layer_norm"), tipos.map { it.nome })
        assertTrue(tipos.all { it.elemType == WhisperNpuWrapperI16.TIPO_INT16 })

        // O atributo com valor 4 fora do caminho de IO continua 4.
        assertEquals("somente os offsets de elem_type mudam", 2, diferencas(original, conversao.bytes))
        assertTrue(WhisperNpuWrapperI16.tiposIo(original).all { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 })
    }

    @Test
    fun `wrapper que ja e INT16 nao precisa de conversao`() {
        val original = model(WhisperNpuWrapperI16.TIPO_INT16.toLong(), WhisperNpuWrapperI16.TIPO_INT16.toLong())
        val conversao = WhisperNpuWrapperI16.converter(original)

        assertEquals(0, conversao.trocas)
        assertTrue(conversao.jaJogavel)
        assertEquals(0, diferencas(original, conversao.bytes))
    }

    @Test
    fun `troca tambem value_info e zero_point UINT16 e ignora initializer que nao e zero_point`() {
        val original = modelComDq()
        val conversao = WhisperNpuWrapperI16.converter(original)

        // entrada (graph.input) + value_info + zero_point do DQ/Q.
        assertEquals("tres elem_type viram INT16", 3, conversao.trocas)
        assertEquals("mesmo tamanho", original.size, conversao.bytes.size)
        assertEquals("somente os tres offsets de tipo mudam", 3, diferencas(original, conversao.bytes))
        assertTrue(WhisperNpuWrapperI16.tiposIo(conversao.bytes).all { it.elemType == WhisperNpuWrapperI16.TIPO_INT16 })
        assertTrue(WhisperNpuWrapperI16.tiposIo(original).all { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 })

        val segunda = WhisperNpuWrapperI16.converter(conversao.bytes)
        assertEquals(0, segunda.trocas)
        assertTrue(segunda.jaJogavel)
        assertTrue(conversao.bytes.contentEquals(segunda.bytes))
    }

    @Test
    fun `converter duas vezes e idempotente`() {
        val original = model(WhisperNpuWrapperI16.TIPO_UINT16.toLong(), WhisperNpuWrapperI16.TIPO_UINT16.toLong())
        val primeira = WhisperNpuWrapperI16.converter(original)
        val segunda = WhisperNpuWrapperI16.converter(primeira.bytes)

        assertEquals(0, segunda.trocas)
        assertTrue(segunda.jaJogavel)
        assertNotEquals(primeira.bytes.size, 0)
        assertTrue(primeira.bytes.contentEquals(segunda.bytes))
    }

    @Test
    fun `nome derivado nao repete a extensao`() {
        assertEquals(
            "sig_whisper_small_dec_w8a16-wrapper-i16.onnx",
            WhisperNpuWrapperI16.nomeDerivado("sig_whisper_small_dec_w8a16-wrapper.onnx"),
        )
    }

    @Test(expected = IllegalStateException::class)
    fun `bytes que nao sao protobuf falham com motivo`() {
        WhisperNpuWrapperI16.converter(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
    }

    private fun diferencas(a: ByteArray, b: ByteArray): Int {
        var n = 0
        for (i in a.indices) if (a[i] != b[i]) n += 1
        return n
    }
}
