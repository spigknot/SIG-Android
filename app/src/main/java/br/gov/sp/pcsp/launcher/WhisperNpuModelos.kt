package br.gov.sp.pcsp.launcher

import org.json.JSONObject

/**
 * R129/T03 — contrato unificado de admissão da NPU do Whisper por **modelo**.
 *
 * Até a R128 a rota NPU do produto era do turbo e só dele: `WhisperSelectors.choice`
 * recusava qualquer modelo que não fosse `whisper-large-v3-turbo`
 * (`UNSUPPORTED_MODEL`), `WhisperOrtNpuPacote` descrevia **um** pacote (W8A16 v2/v3)
 * e `WhisperOrtHtpRota` abria a sessão com o contrato de 128 mel do turbo. Os três
 * menores qualificados no laboratório (R127/R128) não tinham por onde entrar.
 *
 * Este arquivo é o seam PURO que passa a decidir a combinação
 * **modelo efetivo × SoC × pacote verificado × rota**, sem Android e sem I/O:
 *
 * - [Contrato] descreve, por modelo, o que o pacote tem de provar: mel, tipo
 *   (FP16 x W8A16), contrato de cache, rotas oferecidas, família/versão do pacote
 *   e os arquivos por **papel + extensão** (nunca pela ordem da lista);
 * - [admitir] devolve a rota e o motivo tipado, distinguindo pacote ausente,
 *   download pendente, pacote inválido, rota não oferecida e erro de execução;
 * - [lerManifesto] valida o manifesto do pacote sem depender da ordem, recusando
 *   duplicata, ausência, troca de modelo/SoC e hash divergente;
 * - [posicaoCache] fixa a semântica 198/199/200 do cache de 200 posições;
 * - [chaveSessao]/[chavePacote] dão a chave de sessão e de pacote por modelo,
 *   versão/hash e rota.
 *
 * **Rotas por modelo (decisão de produto da INT-26):** cada modelo resolve o
 * artefato pelo par modelo × SoC (tabela [WhisperOrtHtpAdmissao]). No SM8550
 * (HTP v73) tudo fica como estava: tiny/base/small/turbo oferecem CPU ou NPU e
 * o turbo aceita `NPU→CPU` (híbrido, pacote v2). No **SM8850 (HTP v81)** os
 * quatro modelos oferecem CPU ou NPU com pacote próprio do SoC; o **híbrido não
 * é oferecido** ao turbo no SM8850 (não foi testado). SoC desconhecido segue
 * em CPU.
 *
 * **Nada aqui baixa, instala ou abre sessão.** Quem faz isso é o chamador Android;
 * este objeto só decide e valida, para o teste JVM provar cada ramo.
 */
object WhisperNpuModelos {

    /** Rota de execução. Os ids são os mesmos já usados em log e cache. */
    enum class Rota(val id: String) {
        CPU("cpu"),
        NPU("htp"),
        NPU_CPU("htp-cpu"),
    }

    /** Tipo do pacote: o FP16 **não** é W8A16 e nunca é chamado assim. */
    enum class TipoPacote(val rotulo: String) {
        FLOAT_FP16("FP16"),
        W8A16("W8A16"),
    }

    /** Contrato de cache do decoder, por família de pacote. */
    enum class Cache(val rotulo: String) {
        /** Float: 200 posições, 199 de cache self (R128). */
        FLOAT_200_199("200/199 float"),

        /** W8A16: 200 posições com cache `UFIXED_POINT_8` (R127). */
        W8A16_UFIXED_POINT_8("200/199 UFIXED_POINT_8"),
    }

    /** Arquivo esperado do pacote, por papel e extensão. */
    data class Arquivo(val papel: String, val extensao: String, val nome: String)

    /**
     * Artefato de UM modelo para UM SoC: arquitetura HTP, família, versão, ZIP
     * (bytes e SHA-256) e arquivos próprios. A variante entra na identidade.
     */
    data class ArtefatoSoc(
        val soc: String,
        val htpArch: String,
        val familia: String,
        val nomeBase: String,
        val versao: String,
        val zipBytes: Long,
        val zipSha256: String,
        val arquivos: List<Arquivo>,
        val rotas: Set<Rota>,
        val cruzadasNoEncoder: Boolean,
        val arquivosAnteriores: List<Arquivo> = emptyList(),
        val versaoAnterior: String? = null,
    ) {
        val versaoInt: Int get() = versao.toIntOrNull() ?: 0

        /** Variante estável (entra na identidade do artefato). */
        val variante: String get() = nomeBase

        /** Arquivos exigidos para a versão do manifesto lido. */
        fun arquivosDe(versaoLida: String): List<Arquivo> =
            if (versaoAnterior != null && versaoLida == versaoAnterior) arquivosAnteriores else arquivos

        fun arquivo(papel: String, extensao: String): Arquivo? =
            arquivos.firstOrNull { it.papel == papel && it.extensao == extensao }
    }

    /**
     * Contrato de um modelo. [arquivos] descreve a versão corrente; [arquivosAnteriores]
     * existe só no turbo, cujo v2 (encoder + wrapper) continua aceito até o v3 verificar.
     */
    data class Contrato(
        val id: String,
        val melBins: Int,
        val tipo: TipoPacote,
        val cache: Cache,
        val rotas: Set<Rota>,
        val familia: String,
        /** Radical do nome do ZIP (`sig-whisper-<nomeBase>-sm8550-v<versao>.zip`). */
        val nomeBase: String,
        val versao: String,
        val zipBytes: Long,
        val zipSha256: String,
        val arquivos: List<Arquivo>,
        val arquivosAnteriores: List<Arquivo> = emptyList(),
        val versaoAnterior: String? = null,
        val cruzadasNoEncoder: Boolean,
        /** Contrato do MESMO modelo no SM8850 (HTP v81); `null` quando não há. */
        val sm8850: ArtefatoSoc? = null,
    ) {
        val versaoInt: Int get() = versao.toIntOrNull() ?: 0

        /** Artefato SM8550 (os campos históricos do contrato). */
        fun artefatoSm8550(): ArtefatoSoc = ArtefatoSoc(
            soc = WhisperOrtHtpAdmissao.SOC_SM8550,
            htpArch = "73",
            familia = familia,
            nomeBase = nomeBase,
            versao = versao,
            zipBytes = zipBytes,
            zipSha256 = zipSha256,
            arquivos = arquivos,
            rotas = rotas,
            cruzadasNoEncoder = cruzadasNoEncoder,
            arquivosAnteriores = arquivosAnteriores,
            versaoAnterior = versaoAnterior,
        )

        /** Artefato para o SoC já normalizado; `null` para SoC sem contrato próprio. */
        fun artefatoParaSoc(socModelo: String?): ArtefatoSoc? = when (
            WhisperOrtHtpAdmissao.normalizarSoc(socModelo)
        ) {
            WhisperOrtHtpAdmissao.SOC_SM8550 -> artefatoSm8550()
            WhisperOrtHtpAdmissao.SOC_SM8850 -> sm8850
            else -> null
        }

        /** Artefato do SoC se ele estiver habilitado na tabela; senão `null`. */
        fun artefatoPara(socModelo: String?): ArtefatoSoc? {
            val soc = WhisperOrtHtpAdmissao.socDe(socModelo) ?: return null
            if (!soc.habilitado) return null
            val artefato = artefatoParaSoc(soc.modelo) ?: return null
            return artefato.takeIf { it.htpArch == soc.htpArch }
        }

        /** Arquivos exigidos para a versão do manifesto lido (SM8550). */
        fun arquivosDe(versaoLida: String): List<Arquivo> =
            if (versaoAnterior != null && versaoLida == versaoAnterior) arquivosAnteriores else arquivos

        fun arquivo(papel: String, extensao: String): Arquivo? =
            arquivos.firstOrNull { it.papel == papel && it.extensao == extensao }
    }

    private fun par(papel: String, extensao: String, nome: String) = Arquivo(papel, extensao, nome)

    /** `whisper-tiny` — FP16, 80 mel, K/V cruzadas saem do encoder (R128). */
    val TINY = Contrato(
        id = "whisper-tiny",
        melBins = 80,
        tipo = TipoPacote.FLOAT_FP16,
        cache = Cache.FLOAT_200_199,
        rotas = setOf(Rota.CPU, Rota.NPU),
        familia = "npu-float-tiny",
        nomeBase = "float-tiny",
        versao = "1",
        zipBytes = 117_299_468L,
        zipSha256 = "ee97e57fc69fe5847ba343afaa31649d545dda8b45525914c521f50f68701f46",
        arquivos = listOf(
            par("encoder", "bin", "encoder.bin"),
            par("decoder", "bin", "decoder.bin"),
            par("encoder", "onnx", "encoder-wrapper-f16.onnx"),
            par("decoder", "onnx", "decoder-wrapper-f16.onnx"),
        ),
        cruzadasNoEncoder = true,
        sm8850 = ArtefatoSoc(
            soc = WhisperOrtHtpAdmissao.SOC_SM8850,
            htpArch = "81",
            familia = "npu-float-tiny",
            nomeBase = "float-tiny",
            versao = "1",
            zipBytes = 117_614_416L,
            zipSha256 = "f854edf6ce6acb540dab803a8bf95894881ee0df845a79d63f7631794589060a",
            arquivos = listOf(
                par("encoder", "bin", "encoder.bin"),
                par("encoder", "onnx", "encoder-wrapper-f16.onnx"),
                par("decoder", "bin", "decoder.bin"),
                par("decoder", "onnx", "decoder-wrapper-f16.onnx"),
            ),
            rotas = setOf(Rota.CPU, Rota.NPU),
            cruzadasNoEncoder = true,
        ),
    )

    /** `whisper-base` — FP16, 80 mel, K/V cruzadas saem do encoder (R128). */
    val BASE = Contrato(
        id = "whisper-base",
        melBins = 80,
        tipo = TipoPacote.FLOAT_FP16,
        cache = Cache.FLOAT_200_199,
        rotas = setOf(Rota.CPU, Rota.NPU),
        familia = "npu-float-base",
        nomeBase = "float-base",
        versao = "1",
        zipBytes = 201_610_565L,
        zipSha256 = "878f75b9f3591385ab674f0ca984f991981fe1f720ec589b4ec6cb09d182c852",
        arquivos = listOf(
            par("encoder", "bin", "encoder.bin"),
            par("decoder", "bin", "decoder.bin"),
            par("encoder", "onnx", "encoder-wrapper-f16.onnx"),
            par("decoder", "onnx", "decoder-wrapper-f16.onnx"),
        ),
        cruzadasNoEncoder = true,
        sm8850 = ArtefatoSoc(
            soc = WhisperOrtHtpAdmissao.SOC_SM8850,
            htpArch = "81",
            familia = "npu-float-base",
            nomeBase = "float-base",
            versao = "1",
            zipBytes = 202_113_927L,
            zipSha256 = "4a736e664afa02eab6723f2833b545ebbc8751f5f75db421ebaee8538e5d44ef",
            arquivos = listOf(
                par("encoder", "bin", "encoder.bin"),
                par("encoder", "onnx", "encoder-wrapper-f16.onnx"),
                par("decoder", "bin", "decoder.bin"),
                par("decoder", "onnx", "decoder-wrapper-f16.onnx"),
            ),
            rotas = setOf(Rota.CPU, Rota.NPU),
            cruzadasNoEncoder = true,
        ),
    )

    /** `whisper-small` — W8A16, 80 mel, projetor de K/V cruzadas (R127). */
    val SMALL = Contrato(
        id = "whisper-small",
        melBins = 80,
        tipo = TipoPacote.W8A16,
        cache = Cache.W8A16_UFIXED_POINT_8,
        rotas = setOf(Rota.CPU, Rota.NPU),
        familia = "npu-w8a16-small",
        nomeBase = "w8a16-small",
        versao = "1",
        zipBytes = 339_506_600L,
        zipSha256 = "2be4b143eccfd63cf21b119e843d113c26b0d64a06bf925234fa8eb9fceb4845",
        arquivos = listOf(
            par("encoder", "bin", "sig_whisper_small_enc_w8a16.bin"),
            par("encoder", "onnx", "sig_whisper_small_enc_w8a16-wrapper.onnx"),
            par("projetor", "bin", "sig_whisper_small_cross_kv_projector.bin"),
            par("projetor", "onnx", "sig_whisper_small_cross_kv_projector-wrapper.onnx"),
            par("decoder", "bin", "sig_whisper_small_dec_w8a16.bin"),
            par("decoder", "onnx", "sig_whisper_small_dec_w8a16-wrapper.onnx"),
        ),
        cruzadasNoEncoder = false,
        sm8850 = ArtefatoSoc(
            soc = WhisperOrtHtpAdmissao.SOC_SM8850,
            htpArch = "81",
            familia = "npu-w8a16-small-2g",
            nomeBase = "w8a16-small-2g",
            versao = "1",
            zipBytes = 359_190_743L,
            zipSha256 = "14b2e5ed80606f4601581f183ffa3397b70fa23a111fb6f53575ea0caa434509",
            arquivos = listOf(
                par("encoder", "bin", "encoder_qairt_context.bin"),
                par("encoder", "onnx", "encoder.onnx"),
                par("decoder", "bin", "decoder_qairt_context.bin"),
                par("decoder", "onnx", "decoder.onnx"),
                par("licenca_apache", "txt", "LICENSE-APACHE-2.0.txt"),
                par("licenca_mit", "txt", "LICENSE-MIT.txt"),
                par("atribuicoes", "txt", "NOTICE.txt"),
            ),
            rotas = setOf(Rota.CPU, Rota.NPU),
            cruzadasNoEncoder = true,
        ),
    )

    /**
     * `whisper-large-v3-turbo` — W8A16, 128 mel, v3 ponta a ponta e v2 híbrido.
     * Os valores são os já pinados em [WhisperOrtNpuPacote]; o teste garante que
     * as duas fontes não divergem.
     */
    val TURBO = Contrato(
        id = "whisper-large-v3-turbo",
        melBins = 128,
        tipo = TipoPacote.W8A16,
        cache = Cache.W8A16_UFIXED_POINT_8,
        rotas = setOf(Rota.CPU, Rota.NPU, Rota.NPU_CPU),
        familia = "npu-w8a16",
        nomeBase = "w8a16",
        versao = "3",
        zipBytes = 987_240_133L,
        zipSha256 = "9a1b9e9712cce61c82b37160bd9690e567cd83d7d6162224317c835448b75a16",
        arquivos = listOf(
            par("encoder", "bin", "sig_whisper_enc_w8a16.bin"),
            par("encoder", "onnx", "sig_whisper_enc_w8a16_i16io.onnx"),
            par("projetor", "bin", "sig_r112_cross_kv_projector.bin"),
            par("projetor", "onnx", "sig_r112_cross_kv_projector.onnx"),
            par("decoder", "bin", "decoder_o3.bin"),
            par("decoder", "onnx", "sig_whisper_dec_w8a16.onnx"),
        ),
        arquivosAnteriores = listOf(
            par("encoder", "bin", "sig_whisper_enc_w8a16.bin"),
            par("encoder", "onnx", "sig_whisper_enc_w8a16_i16io.onnx"),
        ),
        versaoAnterior = "2",
        cruzadasNoEncoder = false,
        sm8850 = ArtefatoSoc(
            soc = WhisperOrtHtpAdmissao.SOC_SM8850,
            htpArch = "81",
            familia = "npu-w8a16",
            nomeBase = "w8a16",
            versao = "3",
            zipBytes = 988_968_715L,
            zipSha256 = "03ead8389493faf783f17bc9f7ca44450feca821b8696aa34f00e677ed26710c",
            arquivos = listOf(
                par("encoder", "bin", "sig_whisper_enc_w8a16.bin"),
                par("encoder", "onnx", "sig_whisper_enc_w8a16_i16io.onnx"),
                par("projetor", "bin", "sig_r112_cross_kv_projector.bin"),
                par("projetor", "onnx", "sig_r112_cross_kv_projector.onnx"),
                par("decoder", "bin", "decoder_o3.bin"),
                par("decoder", "onnx", "sig_whisper_dec_w8a16.onnx"),
            ),
            rotas = setOf(Rota.CPU, Rota.NPU),
            cruzadasNoEncoder = false,
        ),
    )

    /** Todos os contratos, na ordem do menu. */
    val TODOS: List<Contrato> = listOf(TINY, BASE, SMALL, TURBO)

    /**
     * Modelos com **despacho executável** nesta build.
     *
     * R129 — `tiny` e `base` entraram com o backend float
     * (`WhisperOrtHtpFloatBackend`) e o `turbo` já era. **R130** — o `small`
     * entra com o backend próprio de três grafos (`WhisperOrtHtpSmallBackend`:
     * encoder → projetor → decoder, 80 mel, cache `UFIXED_POINT_8`), nunca pelo
     * backend de 128 mel do turbo nem pelo float. A admissão continua exigindo o
     * pacote DELE verificado — sem pacote, a rota é CPU.
     */
    val EXECUTAVEIS: Set<String> = setOf(TINY.id, BASE.id, SMALL.id, TURBO.id)

    fun contratoDe(modeloId: String?): Contrato? = TODOS.firstOrNull { it.id == modeloId }

    /** `true` quando o modelo tem rota NPU qualificada nesta versão do produto. */
    fun temNpu(modeloId: String?): Boolean = contratoDe(modeloId)?.rotas?.any { it != Rota.CPU } == true

    /** Rotas oferecidas ao modelo no SoC informado (artefato do próprio SoC). */
    fun rotasDoModelo(modeloId: String?, socModelo: String?): Set<Rota> {
        val contrato = contratoDe(modeloId) ?: return setOf(Rota.CPU)
        return contrato.artefatoPara(socModelo)?.rotas ?: setOf(Rota.CPU)
    }

    /** Estado do pacote do modelo, como o chamador Android o observa. */
    data class EstadoPacote(
        val presente: Boolean,
        val verificado: Boolean,
        val versao: String? = null,
        /** Motivo estável da recusa do pacote (ex.: `sha:encoder.bin`), quando houver. */
        val motivo: String? = null,
    ) {
        companion object {
            val AUSENTE = EstadoPacote(presente = false, verificado = false)
        }
    }

    /** Motivo tipado da decisão — vai para log/resumo, nunca como texto de usuário. */
    enum class Motivo {
        ADMITIDO,
        CPU_POR_ESCOLHA,
        FABRICANTE_DIFERENTE,
        SOC_DESCONHECIDO,
        SOC_DESLIGADO,
        MODELO_SEM_NPU,
        ROTA_NAO_OFERECIDA,

        /**
         * O modelo tem pacote e política, mas o **backend de execução** dele não
         * existe nesta build (os menores, até o despacho float entrar).
         */
        ROTA_NAO_LIGADA,
        QAIRT_AUSENTE,
        PACOTE_AUSENTE,
        PACOTE_DOWNLOAD_PENDENTE,
        PACOTE_NAO_VERIFICADO,
        PACOTE_INVALIDO,
        FALHAS_CONSECUTIVAS,
        ERRO_EXECUCAO,

        /**
         * R130/T02 — o cache self encheu (posição 199) e o modelo não oferece
         * `NPU→CPU`. Não é falha de rota: o pedido é refeito na CPU e o recibo
         * diz que o texto veio de um replay.
         */
        LIMITE_CACHE,

        /** R130/T02 — escolha de rota incompatível com o modelo (não é fallback). */
        ROTA_INCOMPATIVEL,

        /** R130/T02 — o pedido foi cancelado; não é erro nem falha de pacote. */
        CANCELADO,

        /** R130/T02 — falha de RUNTIME compartilhada (QAIRT/ORT/bibliotecas). */
        RUNTIME_COMPARTILHADO,
    }

    data class Admissao(val rota: Rota, val motivo: Motivo, val detalhe: String) {
        val usarNpu: Boolean get() = rota != Rota.CPU
    }

    /**
     * Decide a rota do pedido para [modeloId]. A ordem dos testes é a ordem do
     * diagnóstico: o primeiro impedimento é o motivo reportado.
     *
     * [hardwarePedido] é a escolha do usuário (ou o padrão da tela). Pedir
     * `NPU→CPU` para um modelo que não oferece a rota devolve
     * [Motivo.ROTA_NAO_OFERECIDA] — o chamador tem de pedir escolha válida, nunca
     * regravar a preferência sozinho.
     */
    fun admitir(
        modeloId: String?,
        socModelo: String?,
        fabricante: String?,
        qairtPresente: Boolean,
        estado: EstadoPacote,
        hardwarePedido: Rota,
        memoriaFalhas: WhisperOrtHtpAdmissao.MemoriaFalhas = WhisperOrtHtpAdmissao.MemoriaFalhas(),
        erroDeExecucao: String? = null,
        executaveis: Set<String> = EXECUTAVEIS,
    ): Admissao {
        val contrato = contratoDe(modeloId)
            ?: return Admissao(Rota.CPU, Motivo.MODELO_SEM_NPU, "modelo=${modeloId.orEmpty()}")
        val detalheSoc = "modelo=${contrato.id} soc=${WhisperOrtHtpAdmissao.normalizarSoc(socModelo).ifEmpty { "?" }}"
        if (hardwarePedido == Rota.CPU) return Admissao(Rota.CPU, Motivo.CPU_POR_ESCOLHA, detalheSoc)
        if (!WhisperOrtHtpAdmissao.fabricanteAdmitido(fabricante)) {
            return Admissao(Rota.CPU, Motivo.FABRICANTE_DIFERENTE, detalheSoc)
        }
        val soc = WhisperOrtHtpAdmissao.socDe(socModelo)
            ?: return Admissao(Rota.CPU, Motivo.SOC_DESCONHECIDO, detalheSoc)
        if (!soc.habilitado) return Admissao(Rota.CPU, Motivo.SOC_DESLIGADO, detalheSoc)
        // O contrato é resolvido pelo PAR modelo × SoC: arquivos, versão, tamanho,
        // SHA e rotas vêm do artefato do SoC — nunca de uma arquitetura fixa.
        val artefato = contrato.artefatoPara(socModelo)
            ?: return Admissao(Rota.CPU, Motivo.SOC_DESCONHECIDO, detalheSoc)
        if (hardwarePedido !in artefato.rotas) {
            return Admissao(Rota.CPU, Motivo.ROTA_NAO_OFERECIDA, "$detalheSoc rota=${hardwarePedido.id}")
        }
        if (erroDeExecucao != null) {
            return Admissao(Rota.CPU, Motivo.ERRO_EXECUCAO, "$detalheSoc erro=$erroDeExecucao")
        }
        if (WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memoriaFalhas, artefato.versao)) {
            return Admissao(
                Rota.CPU, Motivo.FALHAS_CONSECUTIVAS,
                "$detalheSoc falhas=${memoriaFalhas.falhas} versao=${memoriaFalhas.versao}",
            )
        }
        if (contrato.id !in executaveis) {
            return Admissao(Rota.CPU, Motivo.ROTA_NAO_LIGADA, "$detalheSoc backend=ausente")
        }
        if (!qairtPresente) return Admissao(Rota.CPU, Motivo.QAIRT_AUSENTE, detalheSoc)
        if (!estado.presente) return Admissao(Rota.CPU, Motivo.PACOTE_AUSENTE, detalheSoc)
        if (!estado.verificado) {
            val motivo = if (estado.motivo.isNullOrBlank()) Motivo.PACOTE_NAO_VERIFICADO else Motivo.PACOTE_INVALIDO
            return Admissao(Rota.CPU, motivo, "$detalheSoc motivo=${estado.motivo.orEmpty()}")
        }
        val versao = estado.versao
        if (versao != null && versao != artefato.versao && versao != artefato.versaoAnterior) {
            return Admissao(Rota.CPU, Motivo.PACOTE_INVALIDO, "$detalheSoc versao=$versao")
        }
        // v2 do turbo (SÓ SM8550) serve a rota híbrida; v3 serve as duas. O
        // artefato SM8850 não tem versão anterior: híbrido é escolha inválida.
        if (contrato.id == TURBO.id && versao != null && versao == artefato.versaoAnterior &&
            hardwarePedido == Rota.NPU
        ) {
            return Admissao(Rota.NPU_CPU, Motivo.ADMITIDO, "$detalheSoc versao=$versao rota=htp-cpu")
        }
        return Admissao(hardwarePedido, Motivo.ADMITIDO, "$detalheSoc versao=${versao ?: artefato.versao}")
    }

    /**
     * Escolha salva ainda válida para o modelo? `false` quando o usuário escolheu
     * `NPU→CPU` e o modelo efetivo não oferece a rota: a tela pede escolha válida
     * e **não** regrava a preferência sem consentimento.
     */
    fun escolhaValida(modeloId: String?, hardware: Rota): Boolean {
        return hardware in rotasDoModelo(modeloId, WhisperOrtHtpAdmissao.SOC_SM8550)
    }

    /**
     * Escolha válida para o par modelo × SoC (INT-26). No SM8850 o turbo não
     * oferece `NPU→CPU`; o resto mantém a matriz do SoC.
     */
    fun escolhaValida(modeloId: String?, hardware: Rota, socModelo: String?): Boolean =
        hardware in rotasDoModelo(modeloId, socModelo)

    // ---------------------------------------------------------------- manifesto

    /** Item do manifesto do pacote. */
    data class ItemManifesto(val nome: String, val papel: String, val bytes: Long, val sha256: String) {
        val extensao: String get() = nome.substringAfterLast('.', "").lowercase()
    }

    /** Manifesto validado do pacote de um modelo. */
    data class Manifesto(
        val modelo: String,
        val versao: String,
        val melBins: Int,
        val cachePosicoes: Int,
        val cacheSelfPassado: Int,
        val itens: List<ItemManifesto>,
        /** SoC do manifesto (vazio nos manifestos SM8550 já publicados). */
        val soc: String = "",
        /** Arquitetura HTP do manifesto (vazia nos manifestos SM8550 publicados). */
        val htpArch: String = "",
    ) {
        /** Item do papel e extensão pedidos — nunca "o primeiro do papel". */
        fun item(papel: String, extensao: String): ItemManifesto? =
            itens.firstOrNull { it.papel == papel && it.extensao == extensao.lowercase() }

        fun bytesDescompactados(): Long = itens.sumOf { it.bytes }
    }

    /** Recusa do manifesto com motivo estável (vai para log e para a CPU). */
    class RecusaManifesto(val motivo: String) : IllegalArgumentException(motivo)

    private const val SCHEMA_V1 = "sig-whisper-npu-pacote/v1"
    private const val SCHEMA_V2 = "sig-whisper-npu-pacote/v2"

    /**
     * Lê e valida o manifesto do pacote contra o [contrato] do modelo.
     *
     * Regras (todas recusam, nenhuma "conserta"):
     * - schema conhecido e coerente com o tipo do contrato (v2 = float, v1 = W8A16);
     * - `modelo` igual ao do contrato — pacote trocado entre modelos é recusa;
     * - `mel_bins` igual ao do contrato (80 nos menores, 128 no turbo);
     * - cache 200/199, como o contrato da rota;
     * - **um** arquivo por (papel, extensão) exigido: duplicata, ausência e papel
     *   desconhecido recusam; a ordem da lista não importa;
     * - bytes > 0 e SHA-256 de 64 dígitos hexadecimais.
     */
    fun lerManifesto(texto: String, contrato: Contrato): Manifesto =
        lerManifesto(texto, contrato, WhisperOrtHtpAdmissao.SOC_SM8550)

    /**
     * Lê e valida o manifesto do pacote contra o artefato do **SoC** informado.
     *
     * No SM8850 `soc` e `htp_arch` são OBRIGATÓRIOS e têm de bater com o
     * contrato (SM8850/81). No SM8550 os manifestos já publicados, sem esses
     * campos, continuam aceitos; se vierem, têm de ser SM8550/73. Um manifesto
     * SM8550/v73 nunca é aceito no SM8850 (e vice-versa).
     */
    fun lerManifesto(texto: String, contrato: Contrato, socModelo: String?): Manifesto {
        val artefato = contrato.artefatoPara(socModelo)
            ?: throw RecusaManifesto("soc_sem_artefato:${socModelo.orEmpty()}")
        val sm8550 = artefato.soc == WhisperOrtHtpAdmissao.SOC_SM8550
        val raiz = runCatching { JSONObject(texto) }.getOrElse { throw RecusaManifesto("json_invalido") }
        val schema = raiz.optString("schema")
        if (schema != SCHEMA_V1 && schema != SCHEMA_V2) throw RecusaManifesto("schema:$schema")
        val tipoFloat = schema == SCHEMA_V2
        if (tipoFloat != (contrato.tipo == TipoPacote.FLOAT_FP16)) {
            throw RecusaManifesto("tipo_pacote:$schema")
        }
        val modelo = raiz.optString("modelo")
        if (modelo != contrato.id) throw RecusaManifesto("modelo_trocado:$modelo")
        val mel = raiz.optInt("mel_bins", -1)
        if (mel != contrato.melBins) throw RecusaManifesto("mel_bins:$mel")
        val posicoes = raiz.optInt("cache_posicoes", -1)
        val passado = raiz.optInt("cache_self_passado", -1)
        if (posicoes != POSICOES_CACHE || passado != POSICOES_PASSADO) {
            throw RecusaManifesto("cache:$posicoes/$passado")
        }
        val socLido = raiz.optString("soc")
        val archLido = raiz.optString("htp_arch")
        if (sm8550) {
            if (socLido.isNotBlank() && !socLido.equals(artefato.soc, ignoreCase = true)) {
                throw RecusaManifesto("soc:$socLido")
            }
            if (archLido.isNotBlank() && archLido != artefato.htpArch) {
                throw RecusaManifesto("htp_arch:$archLido")
            }
        } else {
            if (!socLido.equals(artefato.soc, ignoreCase = true)) throw RecusaManifesto("soc:$socLido")
            if (archLido != artefato.htpArch) throw RecusaManifesto("htp_arch:$archLido")
        }
        val versao = raiz.optString("versao").ifBlank {
            if (sm8550) artefato.versao else throw RecusaManifesto("versao_ausente")
        }
        if (!sm8550 && versao != artefato.versao) throw RecusaManifesto("versao:$versao")
        val exigidos = artefato.arquivosDe(versao)
        val lista = raiz.optJSONArray("arquivos") ?: throw RecusaManifesto("sem_arquivos")
        val itens = ArrayList<ItemManifesto>(lista.length())
        for (i in 0 until lista.length()) {
            val o = lista.optJSONObject(i) ?: throw RecusaManifesto("arquivo_$i")
            val nome = o.optString("nome")
            val papel = o.optString("papel")
            val bytes = o.optLong("bytes", -1L)
            val sha = o.optString("sha256")
            if (nome.isBlank() || papel.isBlank()) throw RecusaManifesto("arquivo_$i")
            if (bytes <= 0L) throw RecusaManifesto("bytes:$nome")
            if (sha.length != 64 || sha.any { it !in "0123456789abcdefABCDEF" }) {
                throw RecusaManifesto("sha:$nome")
            }
            itens.add(ItemManifesto(nome, papel, bytes, sha.lowercase()))
        }
        val porChave = itens.groupBy { it.papel to it.extensao }
        for ((chave, grupo) in porChave) {
            if (grupo.size > 1) throw RecusaManifesto("duplicado:${chave.first}/${chave.second}")
        }
        for (esperado in exigidos) {
            val achado = porChave[esperado.papel to esperado.extensao]
                ?: throw RecusaManifesto("ausente:${esperado.papel}/${esperado.extensao}")
            if (achado.size != 1) throw RecusaManifesto("duplicado:${esperado.papel}/${esperado.extensao}")
        }
        val permitidas = exigidos.map { it.papel to it.extensao }.toSet()
        for (item in itens) {
            if ((item.papel to item.extensao) !in permitidas) {
                throw RecusaManifesto("papel_desconhecido:${item.papel}/${item.extensao}")
            }
        }
        return Manifesto(modelo, versao, mel, posicoes, passado, itens, artefato.soc, artefato.htpArch)
    }

    /**
     * Confere o conteúdo extraído contra o manifesto, sem tocar em disco: recebe
     * tamanhos e hashes já medidos. Devolve `null` quando está tudo certo ou o
     * motivo estável da recusa (mesmo formato de [WhisperOrtNpuPacote.conferirArquivos]).
     */
    fun conferirConteudo(
        manifesto: Manifesto,
        tamanhos: Map<String, Long>,
        hashes: Map<String, String>,
    ): String? {
        for (item in manifesto.itens) {
            val tamanho = tamanhos[item.nome] ?: return "ausente:${item.nome}"
            if (tamanho != item.bytes) return "tamanho:${item.nome}:$tamanho!=${item.bytes}"
        }
        for (item in manifesto.itens) {
            val hash = hashes[item.nome] ?: return "ausente:${item.nome}"
            if (!hash.equals(item.sha256, ignoreCase = true)) return "sha:${item.nome}"
        }
        return null
    }

    // -------------------------------------------------------------------- cache

    /** Posições do cache de self-attention do decoder (R127/R128). */
    const val POSICOES_CACHE = 200

    /** Posições de passado do cache self (o manifesto publica `cache_self_passado`). */
    const val POSICOES_PASSADO = 199

    /** Última posição cujo passo ainda cabe no cache de 199 posições de passado. */
    const val ULTIMA_POSICAO_VALIDA = POSICOES_PASSADO - 1

    /** Semântica da posição no cache — a mesma para as duas famílias de pacote. */
    enum class Posicao {
        /** 0..198: o passo cabe no cache e pode rodar na HTP. */
        VALIDA,

        /** 199: limite — o guarda refaz a janela no decoder da CPU, com aviso. */
        LIMITE,

        /** 200 em diante: fora do cache; a janela é nova e o cache não é reusado. */
        FORA_DO_CACHE,
    }

    fun posicaoCache(posicao: Int): Posicao = when {
        posicao < 0 -> Posicao.FORA_DO_CACHE
        posicao <= ULTIMA_POSICAO_VALIDA -> Posicao.VALIDA
        posicao == ULTIMA_POSICAO_VALIDA + 1 -> Posicao.LIMITE
        else -> Posicao.FORA_DO_CACHE
    }

    // ------------------------------------------------------------- chaves/plano

    /** Chave do pacote: modelo + versão (SM8550) ou modelo + SoC + versão + variante. */
    fun chavePacote(
        modeloId: String,
        versao: String,
        socModelo: String? = null,
        variante: String? = null,
    ): String {
        if (socModelo == null) return "$modeloId|v$versao"
        val base = "$modeloId|${WhisperOrtHtpAdmissao.normalizarSoc(socModelo)}|v$versao"
        return if (variante.isNullOrBlank()) base else "$base|$variante"
    }

    /** Raiz pública dos objetos (mesma do pacote QAIRT e dos W8A16 publicados). */
    const val BASE_R2 = "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/"

    /**
     * Chave do objeto do ZIP do modelo, no padrão já publicado:
     * `packages/<familia>/sm8550/<versao>/sig-whisper-<nomeBase>-sm8550-v<versao>.zip`.
     */
    fun chaveDoPacote(
        contrato: Contrato,
        versao: String = contrato.versao,
        socModelo: String?,
    ): String {
        val artefato = contrato.artefatoParaSoc(socModelo) ?: contrato.artefatoSm8550()
        val soc = artefato.soc.lowercase()
        return "packages/${artefato.familia}/$soc/$versao/sig-whisper-${artefato.nomeBase}-$soc-v$versao.zip"
    }

    /** URL pública do ZIP do modelo. */
    fun urlDoPacote(
        contrato: Contrato,
        versao: String = contrato.versao,
        socModelo: String?,
    ): String = BASE_R2 + chaveDoPacote(contrato, versao, socModelo)

    /**
     * Chave da sessão: modelo + versão + hash do ZIP + rota. Trocar qualquer um
     * dos quatro abre sessão nova — nunca reaproveita a sessão de outro modelo.
     */
    fun chaveSessao(modeloId: String, versao: String, zipSha256: String, rota: Rota): String =
        "$modeloId|v$versao|${zipSha256.take(12)}|${rota.id}"

    /** Item do plano de download. */
    data class ItemDownload(val nome: String, val bytes: Long, val url: String = "")

    /** Plano de download do modelo, com bytes reais do ZIP. */
    data class Plano(val itens: List<ItemDownload>) {
        val totalBytes: Long get() = itens.sumOf { it.bytes }

        /** Total em MB decimais (1 MB = 1.000.000 bytes), com vírgula decimal. */
        val totalMbDecimal: String get() = mbDecimal(totalBytes)
    }

    /** Formata bytes em MB decimais com uma casa e vírgula (pt-BR). */
    fun mbDecimal(bytes: Long): String {
        val decimos = (bytes * 10 + 500_000) / 1_000_000
        return "${decimos / 10},${decimos % 10} MB"
    }

    /**
     * Plano de download do modelo. O QAIRT só entra quando ainda não está
     * instalado; o pacote do modelo nunca repete as bibliotecas do runtime.
     */
    fun planoDeDownload(
        modeloId: String?,
        qairtInstalado: Boolean,
        bytesQairt: Long,
        nomeZipQairt: String = "sig-qairt-arm64-v8a-v1.zip",
        socModelo: String?,
    ): Plano {
        val contrato = contratoDe(modeloId) ?: return Plano(emptyList())
        val artefato = contrato.artefatoParaSoc(socModelo) ?: return Plano(emptyList())
        val itens = ArrayList<ItemDownload>(2)
        itens.add(
            ItemDownload(
                "sig-whisper-${artefato.nomeBase}-${artefato.soc.lowercase()}-v${artefato.versao}.zip",
                artefato.zipBytes,
                urlDoPacote(contrato, artefato.versao, socModelo),
            ),
        )
        if (!qairtInstalado) itens.add(ItemDownload(nomeZipQairt, bytesQairt))
        return Plano(itens)
    }
}
