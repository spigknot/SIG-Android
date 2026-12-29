package br.gov.sp.pcsp.launcher

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * R130/T03 — backend NPU do `whisper-small` no PRODUTO (W8A16, 80 mel).
 *
 * O `small` **não** é o turbo e não pode ser encaminhado a ele: são 80 bins de
 * mel (o turbo tem 128), um **terceiro grafo** (K/V cruzadas saem de um projetor
 * e não do encoder), vocabulário de 51.865 e cache self `UFIXED_POINT_8` com
 * offset publicado −128 (o turbo usa 16 bits com o offset do contrato dele).
 * Também não é a família FP16 do `tiny`/`base`: o `WhisperOrtHtpFloatBackend`
 * lê tensores float e não tem projetor.
 *
 * Este backend é o porte do laço provado no laboratório da R127
 * (`WhisperNpuR127Backend`) para as regras do produto:
 *
 * 1. **encoder** → bytes int16 crus; se o encoding de saída do encoder for o mesmo
 *    da entrada do projetor os bytes vão **direto** (é o caso do `small`), senão
 *    o backend **requantiza** — copiar bytes crus entre encodings diferentes é
 *    numericamente errado (a R127 mediu no `tiny`/`base`);
 * 2. **projetor** devolve as 24 K/V cruzadas de 8 bits; a mesma regra de
 *    passagem direta/requantização vale contra as entradas do decoder;
 * 3. **decoder** recebe ids, posição, máscara alinhada à direita e o cache self;
 *    a realimentação `_out → _in` é direta quando o par tem o mesmo encoding (no
 *    `small` tem), com ping-pong de reserva se a API recusar, e o `Result`
 *    anterior só fecha **depois** do `run`;
 * 4. os logits são desquantizados pelo encoding do manifesto; quem escolhe o
 *    token continua sendo a geração do produto.
 *
 * **Limite de cache.** Os menores não oferecem `NPU→CPU`: no fim das 199
 * posições o backend lança [WhisperOrtCapacidadeExcedida] — uma falha de
 * CAPACIDADE, não de HTP. O produtor usa isso para refazer o pedido na CPU com
 * recibo próprio, sem desligar a NPU dos outros modelos (defeito da R129).
 *
 * **INT-26 — variante de dois grafos (SM8850):** `pacote.cruzadasNoEncoder`
 * quando o encoder W8A16 devolve as 24 K/V cruzadas (`k/v_cache_cross_i`) e o
 * decoder as consome direto; não há sessão de projetor. As escalas/offsets
 * continuam vindo dos tensores do manifesto (`WhisperNpuQuant`). A variante de
 * três grafos do SM8550 continua pelo caminho de sempre (encoder → projetor →
 * decoder).
 */
class WhisperOrtHtpSmallBackend(
    private val pacote: PacoteQuant,
    private val wrapperEncoder: File,
    private val wrapperProjetor: File?,
    private val wrapperDecoder: File,
    private val dirQairt: File,
    private val arco: String,
    /** Limite artificial de passos HTP por janela, só para o teste do replay
     * automático (mesmo seam do turbo, R115). `null` (produção) usa o contrato:
     * 199 posições. */
    private val limiteHtp: Int? = null,
    private val relogio: () -> Long = { System.nanoTime() },
) : WhisperOrtBackend {

    private class Entrada(
        val nome: String,
        val buffer: ByteBuffer,
        val forma: LongArray,
        val tipo: OnnxJavaType,
        val bytesPorElemento: Int,
    ) {
        val elementos: Int get() = forma.fold(1L) { a, d -> a * d }.toInt()
        val capacidade: Int get() = elementos * bytesPorElemento
    }

    override val rota: String get() = WhisperOrtHtpAdmissao.ROTA_HTP
    override val melBinsDetectados: Int get() = pacote.melBins

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment(
        ai.onnxruntime.OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, "WhisperNpuSmall",
    )

    @Volatile private var encoderAberta = false
    @Volatile private var projetorAberta = false
    @Volatile private var decoderAberta = false

    private val sessaoEncoder: OrtSession by lazy {
        WhisperOrtHtpSessoesOrt.abrir(env, wrapperEncoder, dirQairt, arco).also {
            nomeEntradaEncoder = it.inputNames.firstOrNull()
            encoderAberta = true
        }
    }
    private val sessaoProjetor: OrtSession by lazy {
        val arquivo = wrapperProjetor
            ?: throw WhisperOrtHtpFalha("small: variante de dois grafos nao tem projetor")
        WhisperOrtHtpSessoesOrt.abrir(env, arquivo, dirQairt, arco).also {
            nomeEntradaProjetor = it.inputNames.firstOrNull()
            projetorAberta = true
        }
    }
    private val sessaoDecoder: OrtSession by lazy {
        WhisperOrtHtpSessoesOrt.abrir(env, wrapperDecoder, dirQairt, arco).also {
            decoderAberta = true
            prepararDecoder(it)
        }
    }

    private var nomeEntradaEncoder: String? = null
    private var nomeEntradaProjetor: String? = null

    /** Buffer de cada entrada do decoder (caches inclusive), por nome. */
    private val entradas = LinkedHashMap<String, Entrada>()
    private val tensoresFixos = LinkedHashMap<String, OnnxTensor>()
    private val tensoresCaches = LinkedHashMap<String, OnnxTensor>()
    private val tensoresZero = LinkedHashMap<String, OnnxTensor>()

    /** (saída `_out`, entrada `_in`) do cache self, na ordem do grafo. */
    private val cachesSelf = ArrayList<Pair<String, String>>()
    private val cacheIgual = LinkedHashMap<String, Boolean>()
    private var tensoresPingB: LinkedHashMap<String, OnnxTensor>? = null
    private var buffersPingB: LinkedHashMap<String, ByteBuffer>? = null
    private var usarPingB = false

    private var codigoMascaraLivre = 0
    private var codigoMascaraVazio = 0
    private var valFeedbackCru = false
    private var modoFeedback = "direto"
    private var erroFeedback: String? = null

    private var resultadoAnterior: OrtSession.Result? = null
    private var codigos: ByteArray? = null
    /** Saídas do encoder por nome na variante de dois grafos (24 K/V cruzadas). */
    private val cruzadasDoEncoder = LinkedHashMap<String, ByteArray>()
    private var hiddenJanela: FloatArray? = null
    private var posicao = 0
    private val tokensGerados = ArrayList<Int>(256)

    var janelas: Int = 0
        private set
    var projecoes: Int = 0
        private set
    var tokensPrompt: Int = 0
        private set
    var passosHtp: Int = 0
        private set
    var encodes: Int = 0
        private set
    var cruzadasRequantizadas: Int = 0
        private set
    var cachesRequantizados: Int = 0
        private set
    var nsEncoder: Long = 0L
        private set
    var nsProjetor: Long = 0L
        private set
    var nsPassos: Long = 0L
        private set
    var nsCruzadas: Long = 0L
        private set
    var nsLogits: Long = 0L
        private set

    /** INT-28 — diagnóstico: dentro de [nsLogits], cópia do tensor × conversão. */
    var nsLogitsCopia: Long = 0L
        private set
    var nsLogitsDesq: Long = 0L
        private set

    /** Tempo de montagem dos feeds de realimentação (cópia/ping-pong). */
    var nsRealimentacao: Long = 0L
        private set

    /** Motivo da última interrupção por capacidade (`limite:<posicao>`). */
    var motivoCapacidade: String? = null
        private set

    fun metricas(): String = buildString {
        append("modelo=${pacote.modelo} janelas=$janelas projecoes=$projecoes ")
        append("tokensPrompt=$tokensPrompt passosHtp=$passosHtp ")
        append("modoFeedback=$modoFeedback cru=$valFeedbackCru ")
        append("reqCache=$cachesRequantizados reqCruzadas=$cruzadasRequantizadas ")
        append("nsEncoder=$nsEncoder nsProjetor=$nsProjetor nsCruzadas=$nsCruzadas ")
        append("nsPassos=$nsPassos nsLogits=$nsLogits")
    }

    fun modoRealimentacao(): String = modoFeedback

    fun erroRealimentacao(): String? = erroFeedback

    /**
     * INT-28 — diagnóstico: cópia das K/V cruzadas que o encoder devolveu na
     * última janela (24 tensores de 8 bits no Small 2G). Não altera o estado.
     */
    internal fun cruzadasParaDiagnostico(): Map<String, ByteArray> =
        cruzadasDoEncoder.mapValues { (_, valor) -> valor.copyOf() }

    fun codigosDaJanela(): ByteArray? = codigos

    override fun encode(logMel: FloatArray): FloatArray {
        val inicio = relogio()
        val sessao = sessaoEncoder
        val nome = nomeEntradaEncoder ?: error("encoder sem entrada")
        val meta = pacote.encoder.entradas[0]
        val bytes = WhisperNpuQuant.quantizarSePossivel(logMel, meta)
        val tipo = tipoDoTensor(meta, tipoOnnx(sessao, nome))
        val forma = formaDoTensor(sessao, nome)
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(bytes)
        buffer.rewind()
        val saidas: Map<String, ByteArray> = try {
            criarTensor(nome, buffer, forma, tipo).use { tensor ->
                sessao.run(mapOf(nome to tensor)).use { resultado ->
                    val mapa = LinkedHashMap<String, ByteArray>()
                    for (saida in resultado) mapa[saida.key] = bytesDe(saida.value as OnnxTensor)
                    mapa
                }
            }
        } catch (falha: Throwable) {
            throw WhisperOrtHtpFalha(
                "small: encoder: ${falha.javaClass.simpleName}: ${falha.message}", falha,
            )
        }
        encodes += 1
        nsEncoder += relogio() - inicio
        if (pacote.cruzadasNoEncoder) {
            // Variante de dois grafos (SM8850): o encoder É o projetor — devolve
            // as 24 K/V cruzadas por nome, que vão direto ao decoder.
            val esperadas = pacote.cruzadas.map { it.second.nome }.toSet()
            if (saidas.keys != esperadas) {
                throw WhisperOrtHtpFalha(
                    "small: encoder devolveu ${saidas.size} saidas, esperadas ${esperadas.size} K/V cruzadas",
                )
            }
            cruzadasDoEncoder.clear()
            cruzadasDoEncoder.putAll(saidas)
            codigos = null
            hiddenJanela = null
            return FloatArray(0)
        }
        val scriptHidden = pacote.encoder.saidas[0].nome
        val saida = saidas[scriptHidden]
            ?: throw WhisperOrtHtpFalha("small: encoder nao devolveu $scriptHidden")
        codigos = saida
        val hidden = try {
            WhisperNpuQuant.desquantizar(pacote.encoder.saidas[0], saida)
        } catch (falha: Throwable) {
            throw WhisperOrtHtpFalha("small: saida do encoder: ${falha.message}", falha)
        }
        hiddenJanela = hidden
        return hidden
    }

    override fun start(hidden: FloatArray, prompt: IntArray): FloatArray {
        janelas += 1
        tokensGerados.clear()
        prepararJanela()
        // Depois de `prepararJanela` o decoder já está preparado e o modo de
        // realimentação é conhecido (a R129 lia antes e ficava em "copia").
        modoFeedback = if (valFeedbackCru) "direto" else "copia"
        var logits = FloatArray(0)
        for (token in prompt) logits = rodarPasso(token, prompt = true)
        return logits
    }

    override fun step(token: Int): FloatArray {
        val teto = limiteHtp ?: pacote.cacheSelfPassado
        if (posicao >= teto) {
            motivoCapacidade = "limite:$posicao"
            throw WhisperOrtCapacidadeExcedida(
                "limite:$posicao: cache self do ${pacote.modelo} tem " +
                    "${pacote.cacheSelfPassado} posicoes e o modelo nao oferece NPU->CPU",
            )
        }
        tokensGerados.add(token)
        return rodarPasso(token, prompt = false)
    }

    /**
     * Abre a janela: K/V cruzadas (do projetor no SM8550; direto do encoder na
     * variante de dois grafos do SM8850), caches zerados e máscara.
     */
    private fun prepararJanela() {
        sessaoDecoder
        resultadoAnterior?.let { runCatching { it.close() } }
        resultadoAnterior = null
        usarPingB = false

        val cruzadas: Map<String, ByteArray>
        val origemDaCruzada: (String) -> NpuTensor
        if (pacote.cruzadasNoEncoder) {
            cruzadas = cruzadasDoEncoder
            origemDaCruzada = { nome ->
                pacote.encoder.saida(nome)
                    ?: throw WhisperOrtHtpFalha("small: encoder sem a cruzada $nome")
            }
        } else {
            val crus = codigos
            val saidaEnc = pacote.encoder.saidas[0]
            val proj = pacote.projetor
                ?: throw WhisperOrtHtpFalha("small: pacote de tres grafos sem projetor")
            val entradaProj = proj.entradas[0]
            val bytes = if (crus != null && WhisperNpuQuant.mesmoEncoding(saidaEnc, entradaProj)) {
                crus
            } else {
                // Encoding diferente: requantiza o hidden do encoder.
                val hidden = hiddenJanela
                    ?: throw WhisperOrtHtpFalha("small: projetor sem hidden do encoder")
                WhisperNpuQuant.quantizarSePossivel(hidden, entradaProj)
            }
            val inicio = relogio()
            val doProjetor = try {
                rodarProjetor(bytes)
            } catch (falha: Throwable) {
                throw WhisperOrtHtpFalha("small: projetor: ${falha.javaClass.simpleName}: ${falha.message}", falha)
            }
            projecoes += 1
            nsProjetor += relogio() - inicio
            cruzadas = doProjetor
            origemDaCruzada = { nome ->
                proj.saida(nome) ?: throw WhisperOrtHtpFalha("small: projetor sem $nome")
            }
        }
        if (cruzadas.size != pacote.projecoesCruzadas) {
            throw WhisperOrtHtpFalha(
                "small: ${if (pacote.cruzadasNoEncoder) "encoder" else "projetor"} " +
                    "devolveu ${cruzadas.size} tensores (esperado ${pacote.projecoesCruzadas})",
            )
        }
        val inicioCruzadas = relogio()
        for ((nome, valor) in cruzadas) {
            val entrada = entradas[nome]
                ?: throw WhisperOrtHtpFalha("small: decoder nao tem entrada $nome")
            val metaEntrada = pacote.decoder.entrada(nome)
                ?: throw WhisperOrtHtpFalha("small: manifesto sem $nome")
            val metaOrigem = origemDaCruzada(nome)
            if (WhisperNpuQuant.mesmoEncoding(metaOrigem, metaEntrada)) {
                if (valor.size != entrada.capacidade) {
                    throw WhisperOrtHtpFalha("small: $nome com ${valor.size} B != ${entrada.capacidade} B")
                }
                entrada.buffer.clear()
                entrada.buffer.put(valor)
                entrada.buffer.rewind()
            } else {
                requantizar(valor, metaOrigem, metaEntrada, entrada.buffer)
                cruzadasRequantizadas += 1
            }
        }
        zerarCachesDeEntrada()
        escreverMascara(entradas.getValue(pacote.entradaMascara.nome))
        nsCruzadas += relogio() - inicioCruzadas
        posicao = 0
    }

    private fun prepararDecoder(sessao: OrtSession) {
        entradas.clear()
        for (nome in sessao.inputNames) {
            val meta = pacote.decoder.entrada(nome)
                ?: throw WhisperOrtHtpFalha("small: decoder declara $nome, que o manifesto nao conhece")
            val tipo = tipoDoTensor(meta, tipoOnnx(sessao, nome))
            val forma = formaDoTensor(sessao, nome)
            entradas[nome] = alocar(nome, meta, tipo, forma)
        }
        if (!pacote.cruzadasNoEncoder) {
            // Toca o projetor ANTES de usar o nome da entrada dele (lição da R113).
            sessaoProjetor
        }
        cachesSelf.clear()
        for (saida in sessao.outputNames) {
            if (!saida.endsWith("_out")) continue
            val entrada = saida.removeSuffix("_out") + "_in"
            if (entrada in entradas) cachesSelf.add(saida to entrada)
        }
        if (cachesSelf.size != 2 * pacote.camadasDec) {
            throw WhisperOrtHtpFalha("small: caches self ${cachesSelf.size} != ${2 * pacote.camadasDec}")
        }
        cacheIgual.clear()
        for ((saida, entrada) in cachesSelf) {
            val a = pacote.decoder.saida(saida)
                ?: throw WhisperOrtHtpFalha("small: manifesto sem $saida")
            val b = pacote.decoder.entrada(entrada)
                ?: throw WhisperOrtHtpFalha("small: manifesto sem $entrada")
            cacheIgual[entrada] = WhisperNpuQuant.mesmoEncoding(a, b)
        }
        valFeedbackCru = cacheIgual.values.all { it }

        val mascara = entradas[pacote.entradaMascara.nome]
            ?: throw WhisperOrtHtpFalha("small: decoder sem buffer de mascara")
        val escala = pacote.entradaMascara.escala
            ?: throw WhisperOrtHtpFalha("small: mascara sem escala")
        val offset = pacote.entradaMascara.offset
            ?: throw WhisperOrtHtpFalha("small: mascara sem offset")
        codigoMascaraLivre = WhisperNpuQuant.codigo(0f, escala, offset, pacote.entradaMascara.dtype)
        codigoMascaraVazio = WhisperNpuQuant.codigo(-100f, escala, offset, pacote.entradaMascara.dtype)
        if (mascara.elementos != pacote.cachePosicoes) {
            throw WhisperOrtHtpFalha("small: mascara com ${mascara.elementos} != cache ${pacote.cachePosicoes}")
        }

        tensoresFixos.clear()
        for (e in entradas.values) {
            if (cachesSelf.any { it.second == e.nome }) continue
            tensoresFixos[e.nome] = criarTensor(e)
        }
        tensoresCaches.clear()
        for ((_, entrada) in cachesSelf) tensoresCaches[entrada] = criarTensor(entradas.getValue(entrada))
        tensoresZero.clear()
        for ((_, entrada) in cachesSelf) {
            val e = entradas.getValue(entrada)
            val buffer = ByteBuffer.allocateDirect(e.capacidade).order(ByteOrder.LITTLE_ENDIAN)
            tensoresZero[entrada] = criarTensor(
                Entrada(e.nome, buffer, e.forma, e.tipo, e.bytesPorElemento),
            )
        }
        if (!pacote.cruzadasNoEncoder) {
            val proj = sessaoProjetor
            if (proj.outputNames.size != pacote.projecoesCruzadas) {
                throw WhisperOrtHtpFalha("small: projetor com ${proj.outputNames.size} saidas")
            }
            for (saida in proj.outputNames) {
                if (saida !in entradas) {
                    throw WhisperOrtHtpFalha("small: projetor devolve $saida, que o decoder nao consome")
                }
            }
        }
    }

    private fun rodarProjetor(bytes: ByteArray): Map<String, ByteArray> {
        val nome = nomeEntradaProjetor ?: error("projetor sem entrada")
        val meta = (pacote.projetor ?: throw WhisperOrtHtpFalha("small: pacote sem projetor")).entradas[0]
        val tipo = tipoDoTensor(meta, tipoOnnx(sessaoProjetor, nome))
        val forma = formaDoTensor(sessaoProjetor, nome)
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(bytes)
        buffer.rewind()
        return criarTensor(nome, buffer, forma, tipo).use { tensor ->
            sessaoProjetor.run(mapOf(nome to tensor)).use { resultado ->
                val out = LinkedHashMap<String, ByteArray>()
                for (saida in resultado) out[saida.key] = bytesDe(saida.value as OnnxTensor)
                out
            }
        }
    }

    private fun rodarPasso(token: Int, prompt: Boolean): FloatArray {
        prepararIds(token)
        val inicioRealimentacao = relogio()
        var (feeds, origem) = montarEntradas()
        nsRealimentacao += relogio() - inicioRealimentacao

        val inicio = relogio()
        val resultado = try {
            sessaoDecoder.run(feeds)
        } catch (falha: Throwable) {
            if (modoFeedback != "direto") throw falha
            if (erroFeedback == null) erroFeedback = "${falha.javaClass.simpleName}: ${falha.message}"
            modoFeedback = "ping-pong"
            resultadoAnterior = origem
            if (origem == null) zerarCachesDeEntrada()
            val par = montarEntradas()
            feeds = par.first
            origem = par.second
            sessaoDecoder.run(feeds)
        }
        val runNs = relogio() - inicio
        if (prompt) {
            tokensPrompt += 1
        } else {
            passosHtp += 1
        }
        nsPassos += runNs
        resultadoAnterior = resultado
        origem?.let { runCatching { it.close() } }
        posicao += 1
        return lerLogits(resultado)
    }

    private fun prepararIds(token: Int) {
        val ids = entradas.getValue("input_ids").buffer
        ids.putInt(0, token)
        val pos = entradas.getValue("position_ids").buffer
        pos.putInt(0, posicao)
        marcarPosicao(posicao)
    }

    /** Zera os buffers de cache self de entrada (início de janela, ou reserva). */
    private fun zerarCachesDeEntrada() {
        for ((_, entrada) in cachesSelf) {
            val buffer = entradas.getValue(entrada).buffer
            buffer.clear()
            while (buffer.hasRemaining()) buffer.put(0)
            buffer.rewind()
        }
    }

    private fun escreverMascara(mascara: Entrada) {
        val buffer = mascara.buffer
        buffer.clear()
        val bytesPor = mascara.bytesPorElemento
        // Começa TODA mascarada e cada passo libera a posição corrente a partir
        // da direita — a regra da R113/R127 (inverter o sentido produziu a
        // "vírgula infinita" no primeiro teste da R127).
        for (i in 0 until mascara.elementos) {
            val indice = i * bytesPor
            when (bytesPor) {
                1 -> buffer.put(indice, codigoMascaraVazio.toByte())
                2 -> buffer.putShort(indice, codigoMascaraVazio.toShort())
                else -> buffer.putInt(indice, codigoMascaraVazio)
            }
        }
        buffer.rewind()
    }

    private fun marcarPosicao(posicao: Int) {
        val mascara = entradas.getValue(pacote.entradaMascara.nome)
        val indice = (pacote.cachePosicoes - 1 - posicao) * mascara.bytesPorElemento
        when (mascara.bytesPorElemento) {
            1 -> mascara.buffer.put(indice, codigoMascaraLivre.toByte())
            2 -> mascara.buffer.putShort(indice, codigoMascaraLivre.toShort())
            else -> mascara.buffer.putInt(indice, codigoMascaraLivre)
        }
    }

    private fun montarEntradas(): Pair<Map<String, OnnxTensor>, OrtSession.Result?> {
        val anterior = resultadoAnterior
        val feeds = HashMap<String, OnnxTensor>(tensoresFixos.size + cachesSelf.size)
        feeds.putAll(tensoresFixos)
        if (modoFeedback == "direto" && valFeedbackCru) {
            if (anterior == null) {
                feeds.putAll(tensoresZero)
            } else {
                for ((saida, entrada) in cachesSelf) feeds[entrada] = tensorDaSaida(anterior, saida)
            }
            return feeds to anterior
        }
        if (anterior != null) {
            for ((saida, entrada) in cachesSelf) {
                val bytes = bytesDe(tensorDaSaida(anterior, saida))
                val destino = entradas.getValue(entrada).buffer
                if (cacheIgual[entrada] == true) {
                    destino.clear()
                    destino.put(bytes)
                    destino.rewind()
                } else {
                    val metaSaida = pacote.decoder.saida(saida)
                        ?: throw WhisperOrtHtpFalha("small: manifesto sem $saida")
                    val metaEntrada = pacote.decoder.entrada(entrada)
                        ?: throw WhisperOrtHtpFalha("small: manifesto sem $entrada")
                    requantizar(bytes, metaSaida, metaEntrada, destino)
                    cachesRequantizados += 1
                }
            }
        }
        val (tensoresB, buffersB) = conjuntosPing()
        if (usarPingB) {
            for ((_, entrada) in cachesSelf) {
                val origem = entradas.getValue(entrada).buffer
                origem.rewind()
                val destino = buffersB.getValue(entrada)
                destino.clear()
                destino.put(origem.duplicate())
                destino.rewind()
            }
            feeds.putAll(tensoresB)
        } else {
            feeds.putAll(tensoresCaches)
        }
        usarPingB = !usarPingB
        return feeds to anterior
    }

    private fun conjuntosPing(): Pair<LinkedHashMap<String, OnnxTensor>, LinkedHashMap<String, ByteBuffer>> {
        tensoresPingB?.let { return it to requireNotNull(buffersPingB) }
        val tensores = LinkedHashMap<String, OnnxTensor>()
        val buffers = LinkedHashMap<String, ByteBuffer>()
        for ((_, entrada) in cachesSelf) {
            val e = entradas.getValue(entrada)
            val buffer = ByteBuffer.allocateDirect(e.capacidade).order(ByteOrder.LITTLE_ENDIAN)
            buffers[entrada] = buffer
            tensores[entrada] = criarTensor(Entrada(e.nome, buffer, e.forma, e.tipo, e.bytesPorElemento))
        }
        tensoresPingB = tensores
        buffersPingB = buffers
        return tensores to buffers
    }

    private fun requantizar(origem: ByteArray, de: NpuTensor, para: NpuTensor, destino: ByteBuffer) {
        val valores = WhisperNpuQuant.desquantizar(de, origem)
        val bytes = WhisperNpuQuant.quantizarSePossivel(valores, para)
        destino.clear()
        destino.put(bytes)
        destino.rewind()
    }

    private fun lerLogits(resultado: OrtSession.Result): FloatArray {
        val inicio = relogio()
        val tensor = resultado.get("logits").orElseThrow {
            WhisperOrtHtpFalha("small: decoder sem saida logits")
        } as OnnxTensor
        val bytes = bytesDe(tensor)
        val entreCopia = relogio()
        nsLogitsCopia += entreCopia - inicio
        val logits = WhisperNpuQuant.desquantizar(pacote.saidaLogits, bytes)
        nsLogitsDesq += relogio() - entreCopia
        nsLogits += relogio() - inicio
        if (logits.size != pacote.vocab) {
            throw WhisperOrtHtpFalha("small: logits com ${logits.size} valores (esperado ${pacote.vocab})")
        }
        return logits
    }

    private fun tensorDaSaida(resultado: OrtSession.Result, nome: String): OnnxTensor =
        resultado.get(nome).orElseThrow {
            WhisperOrtHtpFalha("small: passo anterior sem a saida $nome")
        } as OnnxTensor

    private fun bytesDe(tensor: OnnxTensor): ByteArray {
        val buffer = tensor.byteBuffer.duplicate()
        buffer.rewind()
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun alocar(nome: String, meta: NpuTensor, tipo: OnnxJavaType, forma: LongArray): Entrada {
        val elementos = forma.fold(1L) { a, d -> a * d }.toInt()
        val bytesPor = bytesPor(tipo)
        val esperado = meta.elementos.toInt() * meta.bytesPorElemento
        if (esperado != elementos * bytesPor) {
            throw WhisperOrtHtpFalha("small: $nome: manifesto $esperado B != wrapper ${elementos * bytesPor} B")
        }
        val buffer = ByteBuffer.allocateDirect(elementos * bytesPor).order(ByteOrder.LITTLE_ENDIAN)
        return Entrada(nome, buffer, forma, tipo, bytesPor)
    }

    private fun tipoDoTensor(meta: NpuTensor, tipoWrapper: OnnxJavaType): OnnxJavaType {
        val bytesManifesto = meta.bytesPorElemento
        val bytesWrapper = when (tipoWrapper) {
            OnnxJavaType.INT16, OnnxJavaType.FLOAT16 -> 2
            OnnxJavaType.INT32, OnnxJavaType.FLOAT -> 4
            else -> 1
        }
        if (bytesManifesto != bytesWrapper) {
            throw WhisperOrtHtpFalha("small: ${meta.nome} com $bytesManifesto B no manifesto e $bytesWrapper B no wrapper")
        }
        // O ORT Java NÃO tem OnnxJavaType.UINT16: um wrapper publicado que
        // declare UINT16 chega aqui como UNKNOWN. Recusar com motivo é o que
        // impede abrir o arquivo errado e falhar no meio do run.
        if (tipoWrapper == OnnxJavaType.UNKNOWN) {
            throw WhisperOrtHtpFalha("small: ${meta.nome} com tipo desconhecido no wrapper — use o derivado -i16")
        }
        return tipoWrapper
    }

    private fun tipoOnnx(sessao: OrtSession, nome: String): OnnxJavaType {
        val info = sessao.inputInfo[nome]?.info as? TensorInfo
            ?: throw WhisperOrtHtpFalha("small: sem TensorInfo de $nome")
        return info.type
    }

    private fun formaDoTensor(sessao: OrtSession, nome: String): LongArray {
        val info = sessao.inputInfo[nome]?.info as? TensorInfo
            ?: throw WhisperOrtHtpFalha("small: sem forma de $nome")
        return info.shape
    }

    private fun bytesPor(tipo: OnnxJavaType): Int = when (tipo) {
        OnnxJavaType.INT8, OnnxJavaType.UINT8, OnnxJavaType.BOOL -> 1
        OnnxJavaType.INT16, OnnxJavaType.FLOAT16 -> 2
        OnnxJavaType.INT32, OnnxJavaType.FLOAT -> 4
        OnnxJavaType.INT64, OnnxJavaType.DOUBLE -> 8
        else -> throw WhisperOrtHtpFalha("small: tipo sem tamanho: $tipo")
    }

    private fun criarTensor(e: Entrada): OnnxTensor = criarTensor(e.nome, e.buffer, e.forma, e.tipo)

    private fun criarTensor(
        nome: String,
        buffer: ByteBuffer,
        forma: LongArray,
        tipo: OnnxJavaType,
    ): OnnxTensor = when (tipo) {
        OnnxJavaType.UINT8, OnnxJavaType.INT8 ->
            OnnxTensor.createTensor(env, buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN), forma, tipo)
        OnnxJavaType.INT16 -> OnnxTensor.createTensor(env, buffer.asShortBuffer(), forma, tipo)
        OnnxJavaType.INT32 -> OnnxTensor.createTensor(env, buffer.asIntBuffer(), forma)
        OnnxJavaType.FLOAT -> OnnxTensor.createTensor(env, buffer.asFloatBuffer(), forma)
        else -> throw WhisperOrtHtpFalha("small: tipo nao suportado em $nome: $tipo")
    }

    override fun close() {
        runCatching { resultadoAnterior?.close() }
        resultadoAnterior = null
        if (decoderAberta) runCatching { sessaoDecoder.close() }
        if (projetorAberta) runCatching { sessaoProjetor.close() }
        if (encoderAberta) runCatching { sessaoEncoder.close() }
        runCatching { tensoresFixos.values.forEach { it.close() } }
        runCatching { tensoresCaches.values.forEach { it.close() } }
        runCatching { tensoresZero.values.forEach { it.close() } }
        runCatching { tensoresPingB?.values?.forEach { it.close() } }
    }
}
