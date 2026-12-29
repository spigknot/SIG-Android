package br.gov.sp.pcsp.launcher

/**
 * R100 §2.2 — ADMISSÃO da rota HTP do PRODUTO, em regra PURA.
 *
 * A tabela de SoC é a decisão de produto: **SM8550 (HTP v73)** e **SM8850
 * (HTP v81)** ligam a rota HTP com o pacote do próprio SoC; qualquer outro SoC
 * usa CPU. A leitura de
 * `Build.SOC_MANUFACTURER`/`Build.SOC_MODEL` acontece no chamador Android — aqui
 * só entram os valores, para o teste JVM poder provar cada ramo.
 *
 * Também mora aqui a política de **falhas consecutivas em processos distintos**:
 * três falhas seguidas desligam o HTP até a próxima versão do pacote. A memória
 * persistida é lida/gravada pelo chamador; a regra é esta função.
 */
object WhisperOrtHtpAdmissao {

    /** SoC SM8550 (OnePlus 11 / PJA110), HTP v73. */
    const val SOC_SM8550 = "SM8550"

    /** SoC SM8850 (OnePlus 15 / CPH2747), HTP v81 (INT-26). */
    const val SOC_SM8850 = "SM8850"

    const val FABRICANTE_QTI = "QTI"
    const val FABRICANTE_QUALCOMM = "Qualcomm"

    /** Falhas seguidas (uma por processo) que desligam o HTP até a próxima versão. */
    const val FALHAS_PARA_DESLIGAR = 3

    /** Uma arquitetura HTP por SoC admitido; `htpArch` vai para o QNN EP. */
    data class Soc(val modelo: String, val htpArch: String, val habilitado: Boolean)

    /**
     * Tabela de SoC desta versão. INT-26 liga o SM8850 (HTP v81) com os pacotes
     * próprios do SoC; o SM8550 (v73) continua exatamente como estava. A
     * arquitetura vem daqui — nunca de [QairtDependencyManager.htpArchitecture].
     */
    private val TABELA = listOf(
        Soc(SOC_SM8550, htpArch = "73", habilitado = true),
        Soc(SOC_SM8850, htpArch = "81", habilitado = true),
    )

    /** Motivo tipado — vai para log/resumo, nunca texto de usuário. */
    enum class Motivo {
        ADMITIDO,
        FABRICANTE_DIFERENTE,
        SOC_DESCONHECIDO,
        SOC_DESLIGADO,
        DESLIGADO_NO_PROCESSO,
        FALHAS_CONSECUTIVAS,

        /** R101 §T02 — o QAIRT (bibliotecas QNN) não está instalado. */
        QAIRT_AUSENTE,
        PACOTE_AUSENTE,
        PACOTE_NAO_VERIFICADO,
    }

    data class Decisao(val usarHtp: Boolean, val motivo: Motivo, val detalhe: String) {
        /** Rótulo da rota efetiva (`htp`/`cpu`), usado na chave do cache e no log. */
        val rota: String get() = if (usarHtp) ROTA_HTP else ROTA_CPU
    }

    const val ROTA_HTP = "htp"
    const val ROTA_HTP_CPU = "htp-cpu"

    fun isHtp(rota: String): Boolean = rota == ROTA_HTP || rota == ROTA_HTP_CPU
    const val ROTA_CPU = "cpu"

    /**
     * R115 §T02.3 — rota que o pacote VERIFICADO permite:
     * - **v3**: HTP de ponta a ponta (encoder + projetor + decoder na HTP);
     * - **só v2**: rota atual (encoder HTP + decoders CPU);
     * - **nenhum**: CPU.
     *
     * Regra pura, sem Android: a versão vem do manifesto verificado.
     */
    enum class RotaNpu { PONTA_A_PONTA, ENCODER_HTP, CPU }

    fun rotaDaVersao(versaoVerificada: String?): RotaNpu = when (versaoVerificada) {
        WhisperOrtNpuPacote.VERSAO -> RotaNpu.PONTA_A_PONTA
        WhisperOrtNpuPacote.VERSAO_ANTERIOR -> RotaNpu.ENCODER_HTP
        else -> RotaNpu.CPU
    }

    /** `SM8550-AB` e `sm8550` caem na mesma entrada; sufixo de variante é ignorado. */
    fun normalizarSoc(modelo: String?): String =
        modelo.orEmpty().trim().uppercase().substringBefore('-').trim()

    fun socDe(modelo: String?): Soc? = TABELA.firstOrNull { it.modelo == normalizarSoc(modelo) }

    fun fabricanteAdmitido(fabricante: String?): Boolean =
        fabricante.orEmpty().trim().equals(FABRICANTE_QTI, ignoreCase = true) ||
            fabricante.orEmpty().trim().equals(FABRICANTE_QUALCOMM, ignoreCase = true)

    /** Memória persistida das falhas: quantas e de qual versão do pacote. */
    data class MemoriaFalhas(val falhas: Int = 0, val versao: String = "")

    /**
     * R132/T02 — leitura/migração da memória de falhas da MESMA identidade.
     *
     * A R130 gravava a chave com 12 dígitos de SHA (`modelo|SoC|v3|abcdef123456`)
     * e a 82 pode ter `falhas`/`versao` na chave "solta" da versão. A chave nova
     * carrega o SHA **inteiro**. Ler só a chave nova ressuscitaria o disjuntor
     * já contado e deixaria um pacote desligado voltar ao ar sem verificação.
     *
     * Regras (conservadoras, por isso nunca somam):
     *
     * - a contagem mora na chave de identidade ATUAL (SHA inteiro). Se ela existe,
     *   é a única fonte: nada de outro prefixo entra;
     * - senão, a chave LEGADA de QUATRO campos com o SHA inteiro **idêntico**
     *   (o formato publicado antes da variante) prevalece sobre a abreviada,
     *   inclusive quando vale zero;
     * - senão, qualquer chave LEGADA do **mesmo** artefato — mesmo modelo, mesmo
     *   SoC, mesma versão, e o SHA dela é prefixo do SHA inteiro — é migrada por
     *   `max`, nunca somada: uma falha contada duas vezes desligaria a rota antes
     *   do limite;
     * - nunca se mistura versão (v2 com v3) nem modelo (tiny com turbo).
     *
     * [valores] é o mapa bruto de chave→contagem lido das preferências.
     */
    fun migrarMemoria(
        valores: Map<String, Int>,
        identidade: String,
        falhasParaDesligar: Int = FALHAS_PARA_DESLIGAR,
    ): MemoriaFalhas {
        // Identidade com variante (INT-26): modelo|soc|vversao|variante|sha64.
        // A forma histórica de 4 campos (sem variante) continua legível.
        val alvo = partesDaIdentidade(identidade) ?: return MemoriaFalhas(0, identidade)
        // A chave atual é AUTORITATIVA quando existe, inclusive quando vale zero:
        // um contador zerado por sucesso não pode "ressuscitar" de uma chave
        // abreviada antiga da mesma identidade.
        if (valores.containsKey(identidade)) {
            val contagem = valores.getValue(identidade).coerceAtMost(falhasParaDesligar)
            return MemoriaFalhas(contagem, identidade)
        }
        if (alvo.sha.length != 64) return MemoriaFalhas(0, identidade)
        var integral = -1
        var abreviada = 0
        for ((chave, contagem) in valores) {
            val p = partesDaIdentidade(chave) ?: continue
            if (p.modelo != alvo.modelo || p.soc != alvo.soc || p.versao != alvo.versao) continue
            // Variante diferente nunca migra (a v1 de 3 grafos não é a 2G); a
            // chave histórica sem variante da MESMA identidade pode migrar.
            if (p.variante.isNotEmpty() && p.variante != alvo.variante) continue
            // INT-27 §2.1 — o formato publicado usava quatro campos e o SHA-256
            // INTEIRO. A identidade é exatamente modelo|SoC|versão|sha64; ela
            // vence a abreviada (inclusive zerada), sem somar contagens.
            if (p.campos == 4 && p.sha.equals(alvo.sha, ignoreCase = true)) {
                if (contagem > integral) integral = contagem
                continue
            }
            // R133/T02 (N2) — a forma abreviada LEGADA tem EXATAMENTE 12 dígitos
            // (era `take(12)` na R130). Antes um prefixo de 1 caractere casava
            // (`sha.startsWith("a")`) e uma chave estranha migrava para a
            // identidade de qualquer pacote que começasse com aquela letra.
            if (p.sha.length != 12) continue
            if (!alvo.sha.startsWith(p.sha.lowercase())) continue
            if (contagem > abreviada) abreviada = contagem
        }
        val migrada = if (integral >= 0) integral else abreviada
        return MemoriaFalhas(migrada.coerceAtMost(falhasParaDesligar), identidade)
    }

    /** Partes de uma identidade de artefato (4 campos históricos ou 5 com variante). */
    private data class PartesIdentidade(
        val modelo: String,
        val soc: String,
        val versao: String,
        val variante: String,
        val sha: String,
        val campos: Int,
    )

    private fun partesDaIdentidade(identidade: String): PartesIdentidade? {
        val p = identidade.split('|')
        return when (p.size) {
            4 -> PartesIdentidade(p[0], p[1], p[2], "", p[3], 4)
            5 -> PartesIdentidade(p[0], p[1], p[2], p[3], p[4], 5)
            else -> null
        }
    }


    /**
     * `true` quando o histórico já desligou ESTA versão do pacote. Versão nova
     * (ou memória de outra versão) libera a rota de novo.
     */
    fun bloqueadoPorFalhas(memoria: MemoriaFalhas, versaoPacote: String): Boolean =
        versaoPacote.isNotBlank() &&
            memoria.versao == versaoPacote &&
            memoria.falhas >= FALHAS_PARA_DESLIGAR

    /**
     * R133/T02 (B3) — a chave "solta" que a 82 gravava em `whisper_ort_htp`.
     *
     * Até a R130 o disjuntor contava em `falhas` (inteiro) e `versao` (string),
     * **sem** identidade: o mesmo contador servia para qualquer modelo do
     * aparelho. Consequência medida na revisão da R132: as falhas que a 82 já
     * tinha acumulado não chegavam ao turbo da MESMA versão e o pacote voltava a
     * ser tentado como se nunca tivesse falhado.
     */
    data class ChaveSolta(val falhas: Int = 0, val versao: String = "")

    /**
     * R133/T02 (B3) — migra a chave solta para a identidade do TURBO da mesma
     * versão, de forma **idempotente**.
     *
     * [identidadeDaVersao] resolve a identidade pela **versão** (o SHA do pino
     * daquela versão), nunca pelo pacote que está ativo: migrar pela versão
     * corrente faria uma falha de v2 desligar o v3.
     *
     * Regras (as mesmas de [migrarMemoria], agora para a chave solta):
     *
     * - sem contagem ou sem versão, não há o que migrar (`null`);
     * - a identidade só vale se for completa (4 campos, SHA inteiro);
     * - se a chave de identidade **já existe** nas preferências, ela é
     *   autoritativa: a migração devolve o valor dela e não soma — duas
     *   execuções seguidas dão o mesmo resultado;
     * - o modelo é o TURBO por definição: os menores nunca herdam esta memória.
     */
    fun migrarChaveSolta(
        solta: ChaveSolta,
        identidadeDaVersao: (String) -> String?,
        valores: Map<String, Int>,
        falhasParaDesligar: Int = FALHAS_PARA_DESLIGAR,
    ): MemoriaFalhas? {
        val versao = solta.versao.trim()
        if (solta.falhas <= 0 || versao.isBlank()) return null
        val alvo = identidadeDaVersao(versao) ?: return null
        val partes = partesDaIdentidade(alvo)
        if (partes == null || partes.sha.length != 64) return null
        if (valores.containsKey(alvo)) {
            return MemoriaFalhas(valores.getValue(alvo).coerceAtMost(falhasParaDesligar), alvo)
        }
        return MemoriaFalhas(solta.falhas.coerceAtMost(falhasParaDesligar), alvo)
    }

    /**
     * Decide a rota do pedido. A ordem importa: o motivo reportado é o PRIMEIRO
     * que impede, para o diagnóstico não esconder a causa real atrás de outra.
     *
     * R101 §T02 — a rota exige **os dois** pacotes: o QAIRT (bibliotecas QNN,
     * único no processo, o mesmo do Granite) e o pacote NPU v2 (contexto +
     * wrapper). Sem qualquer um deles a rota é CPU.
     */
    fun decidir(
        socModelo: String?,
        fabricante: String?,
        qairtPresente: Boolean,
        pacotePresente: Boolean,
        pacoteVerificado: Boolean,
        desligadoNoProcesso: Boolean,
        memoriaFalhas: MemoriaFalhas,
        versaoPacote: String,
    ): Decisao {
        val soc = socDe(socModelo)
        val detalheSoc = "soc=${normalizarSoc(socModelo).ifEmpty { "?" }} fabricante=${fabricante.orEmpty()}"
        if (!fabricanteAdmitido(fabricante)) {
            return Decisao(false, Motivo.FABRICANTE_DIFERENTE, detalheSoc)
        }
        if (soc == null) return Decisao(false, Motivo.SOC_DESCONHECIDO, detalheSoc)
        if (!soc.habilitado) return Decisao(false, Motivo.SOC_DESLIGADO, detalheSoc)
        if (desligadoNoProcesso) {
            return Decisao(false, Motivo.DESLIGADO_NO_PROCESSO, detalheSoc)
        }
        if (bloqueadoPorFalhas(memoriaFalhas, versaoPacote)) {
            return Decisao(
                false, Motivo.FALHAS_CONSECUTIVAS,
                "${memoriaFalhas.falhas} falhas na versao $versaoPacote",
            )
        }
        if (!qairtPresente) return Decisao(false, Motivo.QAIRT_AUSENTE, detalheSoc)
        if (!pacotePresente) return Decisao(false, Motivo.PACOTE_AUSENTE, detalheSoc)
        if (!pacoteVerificado) return Decisao(false, Motivo.PACOTE_NAO_VERIFICADO, detalheSoc)
        return Decisao(true, Motivo.ADMITIDO, detalheSoc)
    }
}
