package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * ADENDO ASW7D-02 §2.3 — **texto do botão "?"** do "Streaming emulado",
 * em seam puro reutilizado pela bancada (tela Whisper do flavor lab) e, na
 * integração, pela tela de Configurações ao lado do seletor do microfone
 * vermelho.
 *
 * Os números afirmados vêm das constantes abaixo, com fonte declarada; o texto
 * só pode afirmar o que está medido. Se uma rodada futura mudar a regra de fala
 * ou pausa e o WER precisar ser medido de novo, os números continuam os medidos
 * até a medição no aparelho (pendência registrada no relatório, nunca número
 * novo afirmado antes da prova).
 */
object StreamingEmuladoHelp {

    const val TITLE: String = "Streaming emulado"
    const val CONTENT_DESCRIPTION: String = "Ajuda: Streaming emulado"

    /**
     * Fonte: ASW7B P2b — LONG-300S pelo modo prévia na bancada do PJA110,
     * 36/36 blocos, WER **7,6462 %** (arredondado a "cerca de 8 a cada 100
     * palavras" no texto de ajuda).
     */
    const val ASW7B_P2B_WER_PCT: Double = 7.6462

    /**
     * Fonte: ASW6B5 — streaming direto (checkbox desmarcada) na mesma LONG-300S,
     * WER **22,71 %**.
     */
    const val ASW6B5_WER_PCT: Double = 22.71

    /**
     * Fonte: ASW7C P3 frio — streaming direto no build 5144422b8, WER
     * **35,83 %** (S/D/I 33/202/4).
     */
    const val ASW7C_P3_WER_PCT: Double = 35.83

    /**
     * Fonte: ASW7B — T1/T2 do clique em Parar medidos de 845–1 628 ms
     * (P2b/P4), arredondado no texto para "até 3 s".
     */
    const val T1_MIN_MS: Int = 845
    const val T1_MAX_MS: Int = 1_628

    /**
     * INT-4A §2.3 — medições reais no PC da rota `whisper.cpp` (Base, 4 threads,
     * contexto completo, Silero real), variante D (prévia descartável só quando
     * ociosa, interrompida no nativo no fecho/Parar). Mantidas como histórico;
     * o texto usa os números válidos da INT-4B (abaixo).
     */
    const val INT4A_D_WER_N1A_PCT: Double = 19.66
    const val INT4A_D_WER_LONG_PCT: Double = 16.79
    const val INT4A_D_MEDIAN_GAP_LONG_MS: Long = 5_678
    const val INT4A_D_MAX_GAP_LONG_MS: Long = 21_666
    const val INT4A_D_FIRST_TEXT_N1A_MS: Long = 7_502
    const val INT4A_D_FIRST_TEXT_LONG_MS: Long = 6_932
    const val INT4A_D_T2_MIN_MS: Long = 7_173
    const val INT4A_D_T2_MAX_MS: Long = 8_296
    const val INT4A_D_LOST_MAX_WORDS: Long = 5

    /**
     * INT-4B §2 — números válidos da rota `whisper.cpp`/Base no PC: três N1-A
     * refeitas com a sonda VAD da INT-3A (porta_falhas=0) e as quatro LONG-300S
     * válidas da INT-4 (3) e da INT-4A (1), todas reavaliadas com o
     * `wer_eval.py` da INT-4. Critérios: WER ≤ 21%, nenhum trecho de 6+ palavras
     * perdido, T2 ≤ 10 s, nenhuma anotação de som no texto.
     */
    const val INT4B_D_N1A_RUNS: Int = 3
    const val INT4B_D_LONG_RUNS: Int = 4
    const val INT4B_D_WER_N1A_PCT: Double = 19.66
    const val INT4B_D_WER_LONG_PCT: Double = 15.89
    const val INT4B_D_MEDIAN_GAP_LONG_MIN_MS: Long = 5_020
    const val INT4B_D_MEDIAN_GAP_LONG_MAX_MS: Long = 6_736
    const val INT4B_D_MAX_GAP_LONG_MIN_MS: Long = 14_657
    const val INT4B_D_MAX_GAP_LONG_MAX_MS: Long = 23_190
    const val INT4B_D_FIRST_TEXT_LONG_MIN_MS: Long = 3_146
    const val INT4B_D_FIRST_TEXT_LONG_MAX_MS: Long = 6_932
    const val INT4B_D_T2_MIN_MS: Long = 6_111
    const val INT4B_D_T2_MAX_MS: Long = 9_601
    const val INT4B_D_LOST_MAX_WORDS: Long = 0

    /** Texto do "?" para a rota `whisper.cpp` medida na sessão inteira (Base). */
    const val CPP_BASE_TEXT: String =
        "Streaming emulado (whisper.cpp)\n\n" +
            "Nesta rota o texto aparece durante a fala como prévia, e cada trecho fechado é " +
            "transcrito de novo para valer; quando um trecho está sendo transcrito, a prévia do " +
            "trecho seguinte espera. Medido no aparelho de teste (PJA110) com o modelo Base: " +
            "numa fala de cerca de 54 s, o primeiro texto apareceu entre 16,0 e 16,9 s e o " +
            "maior intervalo sem mudança ficou entre 16,3 e 16,9 s.\n\n" +
            "Depois de tocar em Parar, o texto final ficou pronto entre 6,2 e 6,9 s " +
            "(5 execuções válidas).\n\n" +
            "Precisão medida no aparelho de teste: cerca de 20 erros a cada 100 palavras, sem " +
            "perder trechos de 6 ou mais palavras. O streaming direto, na mesma medição do " +
            "aparelho de referência, erra mais e pode perder palavras.\n\n" +
            "Sua escolha fica salva."

    /** Texto do "?" para `whisper.cpp` com custo só por bloco (Tiny). */
    const val CPP_BLOCK_ONLY_TEXT: String =
        "Streaming emulado (whisper.cpp)\n\n" +
            "Nesta rota o texto aparece durante a fala como prévia, e cada bloco fechado é " +
            "transcrito de novo para valer. Medido no aparelho de teste com o modelo Tiny: " +
            "o primeiro texto apareceu em cerca de 11 s e o maior intervalo sem mudança foi de " +
            "cerca de 11 s; depois de tocar em Parar, o texto final levou cerca de 3 s. " +
            "Precisão: cerca de 30 erros a cada 100 palavras.\n\n" +
            "Sua escolha fica salva."

    /** Texto base (rota disponível ou decisão não informada). */
    const val BASE_TEXT: String =
        "Streaming emulado\n\n" +
            "Marcado (padrão): o que você fala aparece na hora como prévia, em itálico. " +
            "A cada pausa, ou, no máximo, a cada 20 s de fala contínua, aquele trecho é transcrito de novo " +
            "com a qualidade de transcrição de arquivo, e o texto definitivo substitui a prévia.\n\n" +
            "Desmarcado: streaming direto. O texto aparece e vai sendo confirmado durante a fala, " +
            "sem a segunda transcrição.\n\n" +
            "Por que vem marcado: nos testes com fala de 5 minutos no aparelho de referência, " +
            "o streaming emulado errou cerca de 8 a cada 100 palavras, e o streaming direto entre 23 e 36. " +
            "O tempo depois de tocar em Parar varia com o modelo, a rota e o aparelho.\n\n" +
            "Sua escolha fica salva."

    /** INT-6A §2.1 — marca da fonte quando o custo foi medido no aparelho. */
    private const val DEVICE_TEST_MARKER: String = "teste no aparelho em"

    private val costFormat = DecimalFormat(
        "0.###",
        DecimalFormatSymbols(Locale.forLanguageTag("pt-BR")),
    )

    /**
     * INT-6A §2.1 — texto do "?" na rota `whisper.cpp` com custo do aparelho.
     * Cita a fonte datada e o valor; o texto do PC continua valendo quando o
     * custo medido no aparelho não está em uso.
     */
    private fun whisperCppDeviceText(admissao: PreviewBlockAdmission): String {
        val valor = admissao.cost20sMaxS
            ?.let { "${costFormat.format(it)} s" }
            ?: "custo não informado"
        return "Streaming emulado (whisper.cpp)\n\n" +
            "Nesta rota o texto aparece durante a fala como prévia, e cada bloco fechado é " +
            "transcrito de novo para valer. O custo de um bloco de 20 s foi medido no aparelho " +
            "de teste: $valor. O tempo depois de tocar em Parar varia com o modelo e a rota.\n\n" +
            "Sua escolha fica salva."
    }

    /**
     * Texto final do "?": base + sufixo quando a rota não comporta o modo.
     * O motivo é o da admissão (`indisponível: …`, sem fonte) para a mensagem
     * ficar legível; a fonte continua no texto de ajuda da tela.
     */
    fun text(admissao: PreviewBlockAdmission? = null): String {
        // INT-3A §2.3 — na rota whisper.cpp o "?" diz a verdade medida no PC;
        // INT-6A §2.1 — com custo do aparelho em uso, cita a fonte datada e o valor.
        if (admissao != null && admissao.route == PreviewBlockRoute.WHISPER_CPP && admissao.available) {
            if (admissao.source?.contains(DEVICE_TEST_MARKER) == true) {
                return whisperCppDeviceText(admissao)
            }
            return if (admissao.sessionMeasured) CPP_BASE_TEXT else CPP_BLOCK_ONLY_TEXT
        }
        if (admissao == null || admissao.available) return BASE_TEXT
        val motivo = admissao.reason.trim()
            .removePrefix("indisponível:").removePrefix("Indisponível:").trim()
        if (motivo.isEmpty()) return BASE_TEXT
        return BASE_TEXT + "\n\n" +
            "Indisponível neste modelo ou rota: $motivo. Será usado o streaming direto."
    }

    // ---- diálogo "Streaming direto" (INT-11 §4.2) --------------------------
    // Textos visíveis nunca levam a fonte interna (rodada, §, código de bloco,
    // "rota encerrada", nome de arquivo de teste): a fonte completa fica só no
    // motivo do recibo (`StreamingEmuladoDecision.motivo`/`receiptFields`).

    /** Rota medida e lenta demais para o Streaming emulado. */
    const val DIRECT_SLOW_TEXT: String =
        "Esta rota é lenta demais para o Streaming emulado. A gravação usará o streaming direto: o texto pode sair incompleto."

    /** Rota ainda sem custo medido: diz que não foi medida, nunca que é lenta. */
    const val DIRECT_UNMEASURED_TEXT: String =
        "Esta rota ainda não foi medida para o Streaming emulado. A gravação usará o streaming direto: o texto pode sair incompleto."

    /** Acréscimo obrigatório nas rotas `whisper.cpp`. */
    const val DIRECT_WHISPER_CPP_TEXT: String =
        "O texto pode aparecer só depois de tocar em Parar e demorar mais que a própria gravação."

    /** Início da sugestão de outra rota (o nome exibido vem depois). */
    const val DIRECT_SUGGESTION_PREFIX: String = "Para usar o Streaming emulado, escolha a rota "

    /**
     * Outra rota do mesmo modelo, pronta, que aceita o Streaming emulado.
     * Só devolve rota oferecida, pronta (`readyRoutes`) e aceita por [aceita];
     * nunca troca a rota sozinho. A ordem é a da matriz de rotas.
     */
    fun suggestedRoute(
        model: WhisperLocalModel,
        chosen: PreviewBlockRoute?,
        readyRoutes: Set<PreviewBlockRoute>,
        aceita: (PreviewBlockRoute) -> Boolean,
    ): PreviewBlockRoute? {
        if (chosen == null) return null
        return PreviewBlockRoute.entries.firstOrNull {
            it != chosen && it in readyRoutes && WhisperLocalRoutes.routeOffered(model, it) && aceita(it)
        }
    }

    /**
     * Aviso à tela antes de gravar quando o Streaming emulado foi pedido e a
     * rota não o admite (INT-3A §2.3 + INT-11 §4.2). `admissao` é a mesma que
     * decidiu o bloqueio; `route` é a rota escolhida; `sugestaoRota` é o nome
     * exibido de outra rota pronta que aceita o modo (ou `null`).
     * `null` = não há aviso (modo liberado ou não pedido).
     */
    fun directModeWarning(
        decision: StreamingEmuladoDecision,
        admissao: PreviewBlockAdmission? = null,
        route: PreviewBlockRoute? = null,
        sugestaoRota: String? = null,
    ): String? {
        if (!decision.bloqueadoPelaRota) return null
        val partes = mutableListOf<String>()
        partes += if (admissao == null || admissao.status == PreviewBlockAdmissionStatus.NAO_MEDIDO) {
            DIRECT_UNMEASURED_TEXT
        } else {
            DIRECT_SLOW_TEXT
        }
        if (route == PreviewBlockRoute.WHISPER_CPP) partes += DIRECT_WHISPER_CPP_TEXT
        if (!sugestaoRota.isNullOrBlank()) {
            partes += DIRECT_SUGGESTION_PREFIX + sugestaoRota.trim() + "."
        }
        return partes.joinToString(" ")
    }
}
