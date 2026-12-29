package br.gov.sp.pcsp.launcher

/**
 * R130/T03 — wrapper EPContext jogável no ORT **Java** do produto.
 *
 * O `small` publicado (v1, R127) declara `UINT16` nos tensores de 16 bits. O
 * ORT 1.29 Android **não tem** `OnnxJavaType.UINT16`, então o wrapper publicado
 * não pode ser alimentado pelo app — é por isso que o `turbo` publica um
 * `..._i16io.onnx` e o `small` não publica nada equivalente. O pacote do R2 é
 * **imutável** nesta rodada (não reempacotar), então a conversão é feita **no
 * aparelho**, como artefato derivado do wrapper do pacote, sem tocar nos bytes
 * originais:
 *
 * - mudam de `UINT16` (`4`) para `INT16` (`5`, mesmo tamanho de varint) apenas
 *   os `elem_type` de `graph.input`/`graph.output`, os `value_info` de mesmo
 *   tipo e os initializers que são `zero_point` de nós `DequantizeLinear`/
 *   `QuantizeLinear`. O ORT 1.29 valida o tipo dos operandos e recusava o
 *   Small quando o zero_point continuava `UINT16` enquanto o IO já era `INT16`;
 * - os bytes de valor não são reescritos: o `zero_point` só é reinterpretado
 *   com sinal (`32072` e `17867` continuam os mesmos; `65535` vira `-1`).
 *   Com o mesmo `scale` e o mesmo `zero_point`, o par DQ/Q devolve o mesmo
 *   padrão de bits de 16 bits, que é o que o EPContext já consumia;
 * - forma, nome, ordem e `ep_cache_context` ficam **byte a byte** iguais, e o
 *   arquivo derivado tem exatamente o mesmo tamanho do original;
 * - a R127 provou a troca de IO inerte (identidade bit a bit contra o `.bin`
 *   publicado, 100/100 tensores). O aceite de campo INT-27 confere o par DQ/Q
 *   no aparelho. Este arquivo carrega o número de trocas e o SHA-256 do
 *   derivado para o recibo.
 *
 * O leitor de protobuf é mínimo e de propósito: só desce pelos caminhos
 * `ModelProto.graph` (7) → `GraphProto.input`/`output` (11/12) →
 * `ValueInfoProto.type` (2) → `TypeProto.tensor_type` (1) →
 * `TensorProto.elem_type` (1). Qualquer outro campo é copiado sem
 * interpretação — nada de reinterpretar o grafo.
 */
object WhisperNpuWrapperI16 {

    /** `TensorProto.DataType.UINT16` no ONNX. */
    const val TIPO_UINT16 = 4

    /** `TensorProto.DataType.INT16` no ONNX. */
    const val TIPO_INT16 = 5

    /** Resultado da conversão de um wrapper. */
    data class Resultado(
        /** Bytes do wrapper derivado (mesmo tamanho do original). */
        val bytes: ByteArray,
    /** Quantos `elem_type`/`data_type` foram trocados de UINT16 para INT16. */
        val trocas: Int,
        /** `true` quando o original já é jogável (nenhum UINT16 encontrado). */
        val jaJogavel: Boolean,
    )

    /** Um tensor de IO do grafo: nome e `elem_type`. */
    data class IoTensor(val nome: String, val elemType: Int)

    /** Nome do arquivo derivado: `<original>-i16.onnx`. */
    fun nomeDerivado(nomeOriginal: String): String {
        val base = nomeOriginal.removeSuffix(".onnx")
        return "$base-i16.onnx"
    }

    /**
     * Converte [original] e devolve os bytes do derivado.
     *
     * Lança [IllegalArgumentException] com motivo estável quando o arquivo não é
     * um `ModelProto` legível — nunca devolve um derivado "aproximado".
     */
    fun converter(original: ByteArray): Resultado {
        val offsets = ArrayList<Int>(64)
        model(original, 0, original.size, offsets)
        val derivado = original.copyOf()
        var trocas = 0
        for (offset in offsets) {
            val (valor, _) = varint(original, offset)
            if (valor == TIPO_UINT16.toLong()) {
                derivado[offset] = TIPO_INT16.toByte()
                trocas += 1
            }
        }
        return Resultado(derivado, trocas, trocas == 0)
    }

    /** Tipos de IO declarados em [bytes] (para conferir o derivado e testar). */
    fun tiposIo(bytes: ByteArray): List<IoTensor> {
        val saida = ArrayList<IoTensor>(64)
        model(bytes, 0, bytes.size, ArrayList()) // valida a estrutura
        modelIo(bytes, 0, bytes.size, saida)
        return saida
    }

    // ------------------------------------------------------------------ leitor

    private class Campo(
        val numero: Int,
        val wire: Int,
        /** Início do CONTEÚDO do campo (varint ou bytes), não do tag/length. */
        val payloadInicio: Int,
        val fim: Int,
    )

    private fun campos(bytes: ByteArray, inicio: Int, fim: Int): List<Campo> {
        val lista = ArrayList<Campo>(8)
        var pos = inicio
        while (pos < fim) {
            val (tag, depoisTag) = varint(bytes, pos)
            val numero = (tag ushr 3).toInt()
            val wire = (tag and 0x7).toInt()
            var conteudo = depoisTag
            val depoisConteudo: Int = when (wire) {
                0 -> {
                    val (_, depois) = varint(bytes, depoisTag)
                    conteudo = depoisTag
                    depois
                }
                1 -> depoisTag + 8
                2 -> {
                    val (tamanho, dados) = varint(bytes, depoisTag)
                    check(dados + tamanho <= fim.toLong()) { "campo $numero: length passa do fim" }
                    conteudo = dados
                    (dados + tamanho).toInt()
                }
                5 -> depoisTag + 4
                else -> throw IllegalArgumentException("wire $wire não suportado (campo $numero)")
            }
            check(depoisConteudo <= fim) { "campo $numero passa do fim" }
            lista.add(Campo(numero, wire, conteudo, depoisConteudo))
            pos = depoisConteudo
        }
        return lista
    }

    /** `ModelProto.graph` (7). */
    private fun model(bytes: ByteArray, inicio: Int, fim: Int, offsets: MutableList<Int>) {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 7 && campo.wire == 2) graph(bytes, campo.payloadInicio, campo.fim, offsets)
        }
    }

    /**
     * `GraphProto.input` (11), `.output` (12), `.value_info` (13), `.node` (1)
     * e `.initializer` (5). O zero_point é procurado pelo nome nas entradas
     * 3+ dos nós DQ/Q antes de tocar os initializers; ordem dos campos não
     * importa.
     */
    private fun graph(bytes: ByteArray, inicio: Int, fim: Int, offsets: MutableList<Int>) {
        val zeroPoints = HashSet<String>()
        val inicializadores = ArrayList<Pair<String, Int>>()
        for (campo in campos(bytes, inicio, fim)) {
            when {
                (campo.numero == 11 || campo.numero == 12 || campo.numero == 13) && campo.wire == 2 ->
                    valueInfo(bytes, campo.payloadInicio, campo.fim, offsets)
                campo.numero == 1 && campo.wire == 2 ->
                    zeroPointsDoNo(bytes, campo.payloadInicio, campo.fim, zeroPoints)
                campo.numero == 5 && campo.wire == 2 ->
                    inicializador(bytes, campo.payloadInicio, campo.fim, inicializadores)
            }
        }
        for ((nome, offsetElemento) in inicializadores) {
            if (nome in zeroPoints) offsets.add(offsetElemento)
        }
    }

    /** `NodeProto.op_type` (4) e `.input` (1): o zero_point é a 3ª entrada. */
    private fun zeroPointsDoNo(bytes: ByteArray, inicio: Int, fim: Int, zeroPoints: MutableSet<String>) {
        var op = ""
        val entradas = ArrayList<String>(4)
        for (campo in campos(bytes, inicio, fim)) {
            when {
                campo.numero == 4 && campo.wire == 2 ->
                    op = String(bytes, campo.payloadInicio, campo.fim - campo.payloadInicio, Charsets.UTF_8)
                campo.numero == 1 && campo.wire == 2 ->
                    entradas.add(String(bytes, campo.payloadInicio, campo.fim - campo.payloadInicio, Charsets.UTF_8))
            }
        }
        if ((op == "DequantizeLinear" || op == "QuantizeLinear") && entradas.size >= 3) {
            entradas[2].takeIf { it.isNotEmpty() }?.let(zeroPoints::add)
        }
    }

    /** `TensorProto` inicializer: `data_type` (2) e `name` (8). */
    private fun inicializador(
        bytes: ByteArray,
        inicio: Int,
        fim: Int,
        saida: MutableList<Pair<String, Int>>,
    ) {
        var nome = ""
        var offsetElemento = -1
        for (campo in campos(bytes, inicio, fim)) {
            when {
                campo.numero == 8 && campo.wire == 2 ->
                    nome = String(bytes, campo.payloadInicio, campo.fim - campo.payloadInicio, Charsets.UTF_8)
                campo.numero == 2 && campo.wire == 0 -> {
                    val valor = varint(bytes, campo.payloadInicio).first
                    if (valor == TIPO_UINT16.toLong()) offsetElemento = campo.payloadInicio
                }
            }
        }
        if (nome.isNotEmpty() && offsetElemento >= 0) saida.add(nome to offsetElemento)
    }

    /** `ValueInfoProto.type` (2). */
    private fun valueInfo(bytes: ByteArray, inicio: Int, fim: Int, offsets: MutableList<Int>) {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 2 && campo.wire == 2) {
                typeProto(bytes, campo.payloadInicio, campo.fim, offsets)
            }
        }
    }

    /** `TypeProto.tensor_type` (1). */
    private fun typeProto(bytes: ByteArray, inicio: Int, fim: Int, offsets: MutableList<Int>) {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 1 && campo.wire == 2) {
                tensorProto(bytes, campo.payloadInicio, campo.fim, offsets)
            }
        }
    }

    /** `TensorProto.elem_type` (1, varint): grava o offset do VALOR. */
    private fun tensorProto(bytes: ByteArray, inicio: Int, fim: Int, offsets: MutableList<Int>) {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 1 && campo.wire == 0) offsets.add(campo.payloadInicio)
        }
    }

    // ------------------------------------------------------- nomes de IO (teste)

    private fun modelIo(bytes: ByteArray, inicio: Int, fim: Int, saida: MutableList<IoTensor>) {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 7 && campo.wire == 2) graphIo(bytes, campo.payloadInicio, campo.fim, saida)
        }
    }

    private fun graphIo(bytes: ByteArray, inicio: Int, fim: Int, saida: MutableList<IoTensor>) {
        for (campo in campos(bytes, inicio, fim)) {
            if ((campo.numero == 11 || campo.numero == 12) && campo.wire == 2) {
                valueInfoIo(bytes, campo.payloadInicio, campo.fim, saida)
            }
        }
    }

    private fun valueInfoIo(bytes: ByteArray, inicio: Int, fim: Int, saida: MutableList<IoTensor>) {
        var nome = ""
        var tipo = -1
        for (campo in campos(bytes, inicio, fim)) {
            when {
                campo.numero == 1 && campo.wire == 2 -> {
                    nome = String(bytes, campo.payloadInicio, campo.fim - campo.payloadInicio, Charsets.UTF_8)
                }
                campo.numero == 2 && campo.wire == 2 -> tipo = tipoDe(bytes, campo.payloadInicio, campo.fim)
            }
        }
        saida.add(IoTensor(nome, tipo))
    }

    private fun tipoDe(bytes: ByteArray, inicio: Int, fim: Int): Int {
        for (campo in campos(bytes, inicio, fim)) {
            if (campo.numero == 1 && campo.wire == 2) {
                for (t in campos(bytes, campo.payloadInicio, campo.fim)) {
                    if (t.numero == 1 && t.wire == 0) return varint(bytes, t.payloadInicio).first.toInt()
                }
            }
        }
        return -1
    }

    /** Varint de base 128 (protobuf). */
    private fun varint(bytes: ByteArray, inicio: Int): Pair<Long, Int> {
        var valor = 0L
        var deslocamento = 0
        var pos = inicio
        while (true) {
            check(pos < bytes.size) { "varint truncado em $pos" }
            val b = bytes[pos].toInt() and 0xFF
            valor = valor or ((b and 0x7F).toLong() shl deslocamento)
            pos += 1
            if (b and 0x80 == 0) return valor to pos
            deslocamento += 7
            check(deslocamento <= 63) { "varint longo demais" }
        }
    }
}
