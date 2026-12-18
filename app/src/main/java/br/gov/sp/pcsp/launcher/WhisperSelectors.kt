package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost

/** Preferências e disponibilidade dos seletores de motor e hardware do Whisper. */
internal object WhisperSelectors {
    enum class Hardware(val label: String, val route: String) {
        CPU("CPU", "cpu"),
        HYBRID("NPU→CPU", "htp-cpu"),
        NPU("NPU", "htp");

        companion object {
            fun fromPreference(value: String?) = entries.firstOrNull { it.name == value }
        }
    }

    enum class Choice(val reason: String? = null) {
        READY,
        DOWNLOAD,
        UNSUPPORTED_SOC("não disponível neste aparelho"),

        /**
         * R129 — o motivo deixou de ser "só no large-v3-turbo": os três menores
         * têm contrato e pacote publicados (`WhisperNpuModelos`), mas o backend
         * de execução deles ainda não está ligado nesta build. A tela passa a
         * dizer a verdade em vez de sugerir que a NPU é exclusiva do turbo.
         */
        UNSUPPORTED_MODEL("aceleração NPU ainda não ligada neste modelo"),

        /** R129 — `NPU→CPU` não existe nos menores: a escolha válida é CPU ou NPU. */
        ROTA_INVALIDA("só CPU ou NPU neste modelo"),
    }

    fun useOrt(cpp: Boolean?, legacyOrt: Boolean?): Boolean = cpp?.not() ?: legacyOrt ?: true

    fun flashAttention(useOrt: Boolean, saved: Boolean): Boolean = !useOrt && saved

    fun choice(
        hardware: Hardware,
        admitted: Boolean,
        turbo: Boolean,
        verifiedVersion: Int,
    ): Choice = when {
        hardware == Hardware.CPU -> Choice.READY
        !admitted -> Choice.UNSUPPORTED_SOC
        !turbo -> Choice.UNSUPPORTED_MODEL
        verifiedVersion >= if (hardware == Hardware.NPU) 3 else 2 -> Choice.READY
        else -> Choice.DOWNLOAD
    }

    /**
     * Hardware EFETIVO da tela.
     *
     * R123/T01 — sem escolha salva, o padrão é a melhor rota PRONTA, na ordem
     * `NPU` (v3) → `NPU→CPU` (v2 ou v3) → `CPU`. Antes o padrão era `NPU` e o
     * pacote v2 caía em `CPU`: a 81 usa o encoder na HTP com o v2, e a 82
     * tiraria a NPU de quem ainda está no v2, sem aviso (revisão R122 §3).
     *
     * Com escolha salva, a escolha vale se estiver pronta; senão, `CPU` — como
     * antes, para não surpreender quem escolheu.
     */
    fun effective(
        saved: Hardware?,
        admitted: Boolean,
        turbo: Boolean,
        verifiedVersion: Int,
    ): Hardware {
        if (saved != null) {
            return if (choice(saved, admitted, turbo, verifiedVersion) == Choice.READY) saved
            else Hardware.CPU
        }
        return PADRAO_SEM_ESCOLHA.firstOrNull {
            choice(it, admitted, turbo, verifiedVersion) == Choice.READY
        } ?: Hardware.CPU
    }

    /**
     * Hardware EFETIVO de um JOB, pelo modelo que o job vai rodar.
     *
     * R124/T02 — a tela decidia o hardware com o modelo do BOTÃO
     * (`selectedModel`) enquanto o job rodava o modelo EFETIVO
     * (`modeloEfetivoConsentido ?: modeloParaPedido(...)`). Com `tiny` no botão
     * e o turbo aceito pela oferta, a 81 rodava na NPU e a candidata caía na
     * CPU: regressão que bloqueava a 82 (revisão R123 §3).
     *
     * A regra é [effective] com o "turbo" vindo do modelo efetivo, e vale
     * tanto para o DESPACHO quanto para o rótulo e o menu, que precisam mostrar
     * a mesma decisão que o despacho usaria.
     */
    fun effectiveParaModelo(
        saved: Hardware?,
        admitted: Boolean,
        modeloEfetivo: String?,
        verifiedVersion: Int,
        floatPronto: Boolean = false,
        executaveis: Set<String> = WhisperNpuModelos.EXECUTAVEIS,
    ): Hardware {
        val contrato = WhisperNpuModelos.contratoDe(modeloEfetivo)
        if (contrato != null && contrato.id != MODELO_TURBO && contrato.id in executaveis) {
            // R129/T03e — menores da família float: CPU ou NPU, com o pacote
            // DELES verificado. Escolha híbrida salva é inválida aqui: CPU, sem
            // regravar a preferência.
            val podeNpu = admitted && floatPronto
            return when (saved) {
                null -> if (podeNpu) Hardware.NPU else Hardware.CPU
                Hardware.CPU -> Hardware.CPU
                Hardware.HYBRID -> Hardware.CPU
                Hardware.NPU -> if (podeNpu) Hardware.NPU else Hardware.CPU
            }
        }
        return effective(saved, admitted, modeloEfetivo == MODELO_TURBO, verifiedVersion)
    }

    /**
     * R129/T03e — escolha da tela para o **modelo efetivo**, não só para o turbo.
     *
     * O turbo mantém a regra dele ([choice]): `NPU` exige o v3 verificado,
     * `NPU→CPU` aceita o v2, e a oferta da R126 segue como estava. Os menores da
     * família float têm contrato e backend próprios (`WhisperNpuModelos` +
     * `WhisperOrtHtpFloatBackend`): oferecem **CPU ou NPU**; com o pacote do
     * modelo verificado a escolha fica `READY`, sem ele fica `DOWNLOAD`. Pedir
     * `NPU→CPU` para eles devolve [Choice.ROTA_INVALIDA] — a tela pede escolha
     * válida e não regrava a preferência sozinha.
     */
    fun choiceParaModelo(
        modeloEfetivo: String?,
        hardware: Hardware,
        admitted: Boolean,
        turboVerificado: Int,
        floatPronto: Boolean,
        executaveis: Set<String> = WhisperNpuModelos.EXECUTAVEIS,
    ): Choice {
        if (hardware == Hardware.CPU) return Choice.READY
        if (!admitted) return Choice.UNSUPPORTED_SOC
        if (modeloEfetivo == MODELO_TURBO) return choice(hardware, admitted, true, turboVerificado)
        val contrato = WhisperNpuModelos.contratoDe(modeloEfetivo) ?: return Choice.UNSUPPORTED_MODEL
        if (contrato.id !in executaveis) return Choice.UNSUPPORTED_MODEL
        if (rotaDe(hardware) !in contrato.rotas) return Choice.ROTA_INVALIDA
        return if (floatPronto) Choice.READY else Choice.DOWNLOAD
    }

    /** Hardware da tela → rota do contrato (o inverso do rótulo já publicado). */
    internal fun rotaDe(hardware: Hardware): WhisperNpuModelos.Rota = when (hardware) {
        Hardware.CPU -> WhisperNpuModelos.Rota.CPU
        Hardware.NPU -> WhisperNpuModelos.Rota.NPU
        Hardware.HYBRID -> WhisperNpuModelos.Rota.NPU_CPU
    }

    /**
     * Modelo efetivo que o DESPACHO usaria para [rotuloDoBotao], sem oferta
     * consentida.
     *
     * R124/T02 — é `modeloParaPedido(botão)` (`resolverDoPedido`) ou, quando
     * ele é nulo (pedido sem pacote ORT, que só roda pela oferta consentida do
     * turbo), o próprio [MODELO_TURBO].
     *
     * Existe porque o rótulo e o menu da tela têm de mostrar o hardware que o
     * despacho usaria, e o modelo EFETIVO não está no rótulo do botão.
     */
    fun modeloEfetivoDoBotao(
        rotuloDoBotao: String?,
        resolverDoPedido: (String?) -> String?,
    ): String? = resolverDoPedido(rotuloDoBotao) ?: MODELO_TURBO

    /** Ordem do padrão sem escolha salva: a melhor rota pronta primeiro. */
    private val PADRAO_SEM_ESCOLHA = listOf(Hardware.NPU, Hardware.HYBRID, Hardware.CPU)

    /** Chaves de preferência do produto (`whisper`) compartilhadas com a tela de perfis. */
    const val PREF_ORT_HARDWARE = "ort_hardware"
    const val PREF_SELECTED_MODEL = "selected_model"

    /** Converte o rótulo do botão/modelo do produto no id do catálogo ORT. */
    fun catalogModelForLabel(label: String?): String? {
        val v = label?.trim()?.lowercase() ?: return null
        return when {
            v.isEmpty() -> null
            v == "v3turbo" || v.contains("large-v3-turbo") || v.contains("largev3turbo") -> MODELO_TURBO
            v == "small" || v == "whisper-small" -> "whisper-small"
            v == "base" || v == "whisper-base" -> "whisper-base"
            v == "tiny" || v == "whisper-tiny" -> "whisper-tiny"
            else -> label?.trim()
        }
    }

    /**
     * ASW5E §2.5 — custo da rota para a TELA DE PERFIS a partir da seleção real
     * do produto: modelo selecionado (preferência `selected_model`), hardware
     * salvo (`ort_hardware`), admissão da NPU e pacote efetivo. O hardware
     * efetivo é o mesmo do despacho ([effectiveParaModelo]); nada aqui lê o
     * estado do laboratório.
     */
    fun cadenceRouteCost(
        modelLabel: String?,
        savedHardware: Hardware?,
        admitted: Boolean,
        turboVerificado: Int,
        floatPronto: Boolean,
        benchmarkMs: Long? = null,
        benchmarkSource: String? = null,
    ): LiveRouteCost {
        val catalogo = catalogModelForLabel(modelLabel)
        val hardware = effectiveParaModelo(
            saved = savedHardware,
            admitted = admitted,
            modeloEfetivo = catalogo,
            verifiedVersion = turboVerificado,
            floatPronto = floatPronto,
        )
        return LiveRouteReferenceCost.resolve(
            modelLabel = modelLabel,
            hardware = hardware.label,
            benchmarkMs = benchmarkMs,
            benchmarkSource = benchmarkSource,
        )
    }

    /**
     * Rótulo do turbo no catálogo ORT. O `WhisperSelectors` é puro (sem
     * Android), por isso repete a constante do catálogo, e o teste garante que
     * as duas não divergem.
     */
    const val MODELO_TURBO = "whisper-large-v3-turbo"
}
