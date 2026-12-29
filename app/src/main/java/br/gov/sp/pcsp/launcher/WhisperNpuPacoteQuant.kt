package br.gov.sp.pcsp.launcher

import org.json.JSONObject

/**
 * R130/T03 — manifesto do pacote NPU **quantizado** (`sig-whisper-npu-pacote/v1`)
 * no PRODUTO, com os **três grafos** do `small`.
 *
 * O leitor do laboratório da R127 (`PacoteR127`) foi escrito para um backend de
 * bancada e não separa o que é contrato de produto do que é conveniência de
 * célula. Este é o porte mínimo com as regras de admissão **pinadas** na R127:
 *
 * - três grafos: `encoder`, `projetor` (K/V cruzadas) e `decoder`;
 * - 80 bins de mel e [POSICOES_AUDIO] quadros (o encoder **não** é o de 128 bins
 *   do turbo, e o backend do turbo não é reutilizado aqui);
 * - cache self e K/V cruzadas em `UFIXED_POINT_8` com offset publicado **−128**
 *   (unsigned 0..255 — a faixa que a R127 mediu);
 * - máscara `UFIXED_POINT_16` de [WhisperNpuModelos.POSICOES_CACHE] com offset
 *   **−65535** (faixa cheia do unsigned 16, como o export publica);
 * - **passagem direta** onde o encoding de saída é igual ao de entrada
 *   (encoder→projetor e projetor→decoder e cache `_out`→`_in`): com encoding
 *   diferente o backend requantiza, nunca copia bytes crus.
 *
 * **INT-26 — variante de DOIS grafos (SM8850, `cruzadasNoEncoder=true`):** o
 * `small` v81 do AI Hub não tem projetor; o encoder devolve as 24 K/V cruzadas
 * (`k/v_cache_cross_i`) direto ao decoder. O contrato do SoC decide a variante:
 * no SM8550 o caminho de três grafos fica exatamente como estava; no SM8850 só
 * o de dois grafos é aceito, e um projetor sobrando é recusado.
 *
 * Nada aqui abre sessão, baixa ou instala: é leitura e recusa com motivo.
 */
class PacoteQuant(
    val modelo: String,
    val melBins: Int,
    val cachePosicoes: Int,
    val cacheSelfPassado: Int,
    val camadasEnc: Int,
    val camadasDec: Int,
    val projecoesCruzadas: Int,
    val dModel: Int,
    val heads: Int,
    val headDim: Int,
    val vocab: Int,
    val grafos: List<NpuGrafo>,
    val arquivos: List<NpuArquivo>,
    /** Versão declarada no manifesto (entra no marcador dos derivados). */
    val versao: String = "",
    /** `true` na variante de dois grafos: o encoder entrega as K/V cruzadas. */
    val cruzadasNoEncoder: Boolean = false,
) {
    val encoder: NpuGrafo get() = grafo("encoder")
    val projetor: NpuGrafo? get() = grafos.firstOrNull { it.papel == "projetor" }
    val decoder: NpuGrafo get() = grafo("decoder")

    fun grafo(papel: String): NpuGrafo =
        grafos.firstOrNull { it.papel == papel }
            ?: error("manifesto sem o grafo '$papel'")

    /** Arquivo do papel pedido, pelo nome que o próprio manifesto declara. */
    fun arquivoDe(papel: String): NpuArquivo =
        arquivos.firstOrNull { it.papel == papel && it.nome.endsWith(".bin") }
            ?: error("manifesto sem arquivo do papel '$papel'")

    /**
     * Wrapper EPContext do papel. No SM8550 os wrappers publicados terminam em
     * `-wrapper.onnx`; no SM8850 (Small do AI Hub) chamam-se `encoder.onnx` e
     * `decoder.onnx`. A regra é a extensão + o papel do manifesto; o contexto
     * (`*.bin`) é lido por [arquivoDe], sem ambiguidade de ordem.
     */
    fun wrapperDe(papel: String): NpuArquivo =
        arquivos.firstOrNull { it.papel == papel && it.nome.endsWith(".onnx") }
            ?: error("manifesto sem wrapper do papel '$papel'")

    val entradaMascara: NpuTensor get() = decoder.entrada("attention_mask")
        ?: error("decoder sem attention_mask")

    val saidaLogits: NpuTensor get() = decoder.saida("logits")
        ?: error("decoder sem saída logits")

    /** (saída `_out`, entrada `_in`) do cache self, na ordem do manifesto. */
    val cachesSelf: List<Pair<NpuTensor, NpuTensor>>
        get() = decoder.saidas
            .filter {
                (it.nome.startsWith("k_cache_self_") || it.nome.startsWith("v_cache_self_")) &&
                    it.nome.endsWith("_out")
            }
            .mapNotNull { saida ->
                decoder.entrada(saida.nome.removeSuffix("_out") + "_in")?.let { saida to it }
            }

    /**
     * (saída de quem produz, entrada do decoder) de cada K/V cruzada: o
     * projetor no caminho de três grafos; o encoder na variante de dois.
     */
    val cruzadas: List<Pair<NpuTensor, NpuTensor>>
        get() = if (cruzadasNoEncoder) {
            decoder.entradas
                .filter { it.nome.startsWith("k_cache_cross_") || it.nome.startsWith("v_cache_cross_") }
                .mapNotNull { e -> encoder.saida(e.nome)?.let { it to e } }
        } else {
            projetor?.saidas.orEmpty().mapNotNull { s -> decoder.entrada(s.nome)?.let { s to it } }
        }

    /** Pares de cache que exigem requantizar (encoding da saída ≠ da entrada). */
    val cachesComRequantizacao: List<String>
        get() = cachesSelf.filter { (s, e) -> !WhisperNpuQuant.mesmoEncoding(s, e) }
            .map { it.second.nome }

    /** K/V cruzadas que exigem requantizar. */
    val cruzadasComRequantizacao: List<String>
        get() = cruzadas.filter { (s, e) -> !WhisperNpuQuant.mesmoEncoding(s, e) }
            .map { it.second.nome }

    /** `true` quando os bytes do encoder podem ir direto ao projetor. */
    val encoderProjetorDireto: Boolean
        get() = projetor?.let { WhisperNpuQuant.mesmoEncoding(encoder.saidas[0], it.entradas[0]) } ?: false

    val resumo: String
        get() = "modelo=$modelo tipo=W8A16 mel=$melBins camadasEnc=$camadasEnc " +
            "camadasDec=$camadasDec dModel=$dModel heads=$heads headDim=$headDim vocab=$vocab " +
            "cache=$cachePosicoes/$cacheSelfPassado grafos=${grafos.map { it.papel }} " +
            "cruzadas=${cruzadas.size} cachesSelf=${cachesSelf.size} " +
            "reqCache=${cachesComRequantizacao.size} " +
            "reqCruzadas=${cruzadasComRequantizacao.size} " +
            "encProjDireto=$encoderProjetorDireto " +
            "mask=${entradaMascara.dtype} logits=${saidaLogits.dtype}"

    companion object {
        const val SCHEMA = "sig-whisper-npu-pacote/v1"

        /** Janela de áudio do produto: 30 s a 16 kHz viram 3000 quadros de mel. */
        const val POSICOES_AUDIO = 3000

        /** Offset publicado do cache/K-V cruzadas do `small` (R127: UFIXED_POINT_8, −128). */
        const val OFFSET_CACHE_8 = -128

        /** Offset publicado da máscara no export (UFIXED_POINT_16 de faixa cheia). */
        const val OFFSET_MASCARA_16 = -65535

        /**
         * Lê e valida contra o [contrato] do modelo. Lança
         * [WhisperNpuModelos.RecusaManifesto] com motivo estável — o mesmo canal
         * de recusa da política, para a tela e o log não terem dois vocabulários.
         */
        fun ler(json: String, contrato: WhisperNpuModelos.Contrato): PacoteQuant =
            ler(json, contrato, WhisperOrtHtpAdmissao.SOC_SM8550)

        /**
         * Lê e valida contra o artefato do **SoC**: a variante (2G no SM8850,
         * 3G no SM8550) vem do contrato do SoC. O manifesto precisa declarar a
         * mesma variante em `cruzadas_no_encoder`.
         */
        fun ler(
            json: String,
            contrato: WhisperNpuModelos.Contrato,
            socModelo: String?,
        ): PacoteQuant {
            val artefato = contrato.artefatoParaSoc(socModelo)
                ?: throw WhisperNpuModelos.RecusaManifesto("soc_sem_artefato:${socModelo.orEmpty()}")
            val raiz = runCatching { JSONObject(json) }
                .getOrElse { throw WhisperNpuModelos.RecusaManifesto("json_invalido") }
            val schema = raiz.optString("schema")
            if (schema != SCHEMA) throw WhisperNpuModelos.RecusaManifesto("schema:$schema")
            val modelo = raiz.optString("modelo")
            if (modelo != contrato.id) throw WhisperNpuModelos.RecusaManifesto("modelo_trocado:$modelo")
            val duasFontes = raiz.optBoolean("cruzadas_no_encoder", false)
            if (duasFontes != artefato.cruzadasNoEncoder) {
                throw WhisperNpuModelos.RecusaManifesto("variante:$duasFontes!=${artefato.cruzadasNoEncoder}")
            }
            val melBins = raiz.optInt("mel_bins", -1)
            if (melBins != contrato.melBins) throw WhisperNpuModelos.RecusaManifesto("mel_bins:$melBins")
            val cachePosicoes = raiz.optInt("cache_posicoes", -1)
            val cachePassado = raiz.optInt("cache_self_passado", -1)
            if (cachePosicoes != WhisperNpuModelos.POSICOES_CACHE ||
                cachePassado != WhisperNpuModelos.POSICOES_PASSADO
            ) {
                throw WhisperNpuModelos.RecusaManifesto("cache:$cachePosicoes/$cachePassado")
            }
            val camadas = raiz.optJSONObject("camadas")
                ?: throw WhisperNpuModelos.RecusaManifesto("sem_camadas")
            val dModel = raiz.optInt("d_model", -1)
            val heads = raiz.optInt("heads", -1)
            val headDim = if (raiz.has("head_dim")) raiz.optInt("head_dim", -1) else dModel / heads
            val vocab = raiz.optInt("vocab", -1)
            val grafos = raiz.optJSONArray("grafos")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val g = arr.optJSONObject(i)
                        ?: throw WhisperNpuModelos.RecusaManifesto("grafo_$i")
                    NpuGrafo(
                        nome = g.optString("nome"),
                        papel = g.optString("papel"),
                        otimizacao = g.optInt("o", -1),
                        vtcmMb = g.optInt("vtcm_mb", -1),
                        entradas = tensores(g.optJSONArray("entradas")),
                        saidas = tensores(g.optJSONArray("saidas")),
                    )
                }
            } ?: throw WhisperNpuModelos.RecusaManifesto("sem_grafos")
            val arquivos = raiz.optJSONArray("arquivos")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val a = arr.optJSONObject(i)
                        ?: throw WhisperNpuModelos.RecusaManifesto("arquivo_$i")
                    NpuArquivo(
                        nome = a.optString("nome"),
                        papel = a.optString("papel"),
                        bytes = a.optLong("bytes", -1L),
                        sha256 = a.optString("sha256").lowercase(),
                    )
                }
            } ?: throw WhisperNpuModelos.RecusaManifesto("sem_arquivos")
            val pacote = PacoteQuant(
                modelo = modelo,
                melBins = melBins,
                cachePosicoes = cachePosicoes,
                cacheSelfPassado = cachePassado,
                camadasEnc = camadas.optInt("encoder", -1),
                camadasDec = camadas.optInt("decoder", -1),
                projecoesCruzadas = camadas.optInt("projecoes_cruzadas", -1),
                dModel = dModel,
                heads = heads,
                headDim = headDim,
                vocab = vocab,
                grafos = grafos,
                arquivos = arquivos,
                versao = raiz.optString("versao"),
                cruzadasNoEncoder = duasFontes,
            )
            pacote.validar()
            return pacote
        }

        private fun tensores(arr: org.json.JSONArray?): List<NpuTensor> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).map { i ->
                val t = arr.optJSONObject(i)
                    ?: throw WhisperNpuModelos.RecusaManifesto("tensor_$i")
                val forma = t.optJSONArray("forma")?.let { f ->
                    LongArray(f.length()) { k -> f.getLong(k) }
                } ?: throw WhisperNpuModelos.RecusaManifesto("forma:${t.optString("nome")}")
                NpuTensor(
                    nome = t.optString("nome"),
                    dtype = t.optString("dtype"),
                    forma = forma,
                    escala = if (t.isNull("escala")) null else t.optDouble("escala"),
                    offset = if (t.isNull("offset")) null else t.optInt("offset"),
                )
            }
        }
    }

    /**
     * Coerências internas — cada `require` é uma linha que já falhou (ou seria
     * erro silencioso) numa rodada real. Motivo estável, nunca "conserto".
     */
    fun validar() {
        fun recusa(motivo: String): Nothing = throw WhisperNpuModelos.RecusaManifesto(motivo)
        if (melBins !in 8..256) recusa("mel_bins_implausivel:$melBins")
        if (vocab !in 100..1_000_000) recusa("vocab_implausivel:$vocab")
        if (camadasEnc !in 1..64) recusa("camadas_encoder:$camadasEnc")
        if (camadasDec !in 1..64) recusa("camadas_decoder:$camadasDec")
        if (heads <= 0 || headDim <= 0) recusa("heads:$heads/$headDim")
        if (dModel != heads * headDim) recusa("d_model:$dModel!=$heads*$headDim")
        if (projecoesCruzadas != 2 * camadasDec) recusa("projecoes:$projecoesCruzadas")
        if (cachePosicoes < cacheSelfPassado + 1) recusa("cache_sem_folga")
        val papeis = grafos.map { it.papel }
        // SM8850 2G: projetor é INDESEJADO — a recusa própria vem antes da
        // checagem genérica de quantidade de grafos.
        if (cruzadasNoEncoder && "projetor" in papeis) recusa("projetor_indevido")
        val exigidos = if (cruzadasNoEncoder) listOf("encoder", "decoder") else listOf("encoder", "projetor", "decoder")
        for (exigido in exigidos) {
            if (exigido !in papeis) recusa("sem_grafo:$exigido")
        }
        if (papeis.size != exigidos.size || papeis.toSet().size != exigidos.size) recusa("grafos_duplicados:$papeis")
        if (cruzadasNoEncoder && projetor != null) recusa("projetor_indevido")

        val entradasDec = decoder.entradas.map { it.nome }.toSet()
        if ("input_ids" !in entradasDec) recusa("sem_input_ids")
        if ("position_ids" !in entradasDec) recusa("sem_position_ids")
        for (nome in listOf("input_ids", "position_ids")) {
            val t = decoder.entrada(nome)!!
            if (t.dtype != "QNN_DATATYPE_INT_32") recusa("$nome:${t.dtype}")
        }

        // Máscara: UFIXED_POINT_16 de faixa cheia, tamanho do cache.
        if (entradaMascara.dtype != "QNN_DATATYPE_UFIXED_POINT_16") {
            recusa("mascara_dtype:${entradaMascara.dtype}")
        }
        if (entradaMascara.offset != OFFSET_MASCARA_16) {
            recusa("mascara_offset:${entradaMascara.offset}")
        }
        if (!entradaMascara.quantizado) recusa("mascara_sem_encoding")
        if (entradaMascara.forma.last() != cachePosicoes.toLong()) {
            recusa("mascara:${entradaMascara.forma.last()}!=cache")
        }

        // Logits: quantizados e com o vocabulário do modelo.
        if (!saidaLogits.quantizado) recusa("logits_sem_encoding")
        if (saidaLogits.elementos != vocab.toLong()) {
            recusa("logits:${saidaLogits.elementos}!=$vocab")
        }

        // Cache self: 8 bits unsigned, offset −128, par com a mesma forma.
        val caches = cachesSelf
        if (caches.size != 2 * camadasDec) recusa("caches_self:${caches.size}")
        for ((saida, entrada) in caches) {
            if (saida.dtype != "QNN_DATATYPE_UFIXED_POINT_8") recusa("cache_dtype:${saida.dtype}")
            if (entrada.dtype != "QNN_DATATYPE_UFIXED_POINT_8") recusa("cache_dtype:${entrada.dtype}")
            if (saida.offset != OFFSET_CACHE_8 || entrada.offset != OFFSET_CACHE_8) {
                recusa("cache_offset:${saida.offset}/${entrada.offset}")
            }
            if (!saida.quantizado || !entrada.quantizado) recusa("cache_sem_encoding")
            if (!saida.forma.contentEquals(entrada.forma)) recusa("cache_forma:${entrada.nome}")
            if (!entrada.forma.contains(cacheSelfPassado.toLong())) {
                recusa("cache_sem_${cacheSelfPassado}:${entrada.nome}")
            }
        }

        // K/V cruzadas: produtor (projetor ou encoder) → decoder, 8 bits
        // unsigned, offset −128. A variante de 2G tira as 24 cruzadas do encoder.
        val cruzadas = cruzadas
        if (cruzadasNoEncoder) {
            if (encoder.saidas.size != projecoesCruzadas) recusa("encoder_saidas:${encoder.saidas.size}")
        } else {
            val proj = projetor ?: recusa("sem_grafo:projetor")
            if (proj.saidas.size != projecoesCruzadas) recusa("projetor_saidas:${proj.saidas.size}")
        }
        if (cruzadas.size != projecoesCruzadas) recusa("cruzadas:${cruzadas.size}")
        for ((saida, entrada) in cruzadas) {
            if (saida.dtype != "QNN_DATATYPE_UFIXED_POINT_8") recusa("cruzada_dtype:${saida.nome}")
            if (entrada.dtype != "QNN_DATATYPE_UFIXED_POINT_8") recusa("cruzada_dtype:${entrada.nome}")
            if (saida.offset != OFFSET_CACHE_8 || entrada.offset != OFFSET_CACHE_8) {
                recusa("cruzada_offset:${saida.nome}")
            }
            if (!saida.quantizado || !entrada.quantizado) recusa("cruzada_sem_encoding")
            if (!saida.forma.contentEquals(entrada.forma)) recusa("cruzada_forma:${entrada.nome}")
        }

        // Encoder: uma entrada [mel × 3000]; 3G devolve um hidden, 2G devolve as
        // 24 K/V cruzadas (todas consumidas pelo decoder).
        if (encoder.entradas.size != 1) recusa("encoder_entradas:${encoder.entradas.size}")
        if (!cruzadasNoEncoder && encoder.saidas.size != 1) recusa("encoder_saidas:${encoder.saidas.size}")
        val features = encoder.entradas[0]
        if (!features.quantizado) recusa("encoder_sem_encoding")
        if (features.elementos != melBins.toLong() * POSICOES_AUDIO) {
            recusa("encoder:${features.elementos}!=mel*$POSICOES_AUDIO")
        }
        if (!cruzadasNoEncoder) {
            if (!encoder.saidas[0].quantizado) recusa("encoder_saida_sem_encoding")
            val proj = projetor ?: recusa("sem_grafo:projetor")
            if (proj.entradas.size != 1) recusa("projetor_entradas:${proj.entradas.size}")
            if (!proj.entradas[0].quantizado) recusa("projetor_sem_encoding")
        } else {
            if (encoder.saidas.any { !it.quantizado }) recusa("encoder_saida_sem_encoding")
            val usadas = cruzadas.map { it.first.nome }.toSet()
            if (usadas.size != encoder.saidas.size) {
                recusa("encoder_saidas_nao_usadas:${encoder.saidas.size - usadas.size}")
            }
        }

        // Os arquivos que o backend abre existem no manifesto.
        if (arquivoDe("encoder").bytes <= 1024) recusa("arquivo_encoder_vazio")
        if (arquivoDe("decoder").bytes <= 1024) recusa("arquivo_decoder_vazio")
        wrapperDe("encoder")
        wrapperDe("decoder")
        if (!cruzadasNoEncoder) {
            if (arquivoDe("projetor").bytes <= 1024) recusa("arquivo_projetor_vazio")
            wrapperDe("projetor")
        }
    }
}
