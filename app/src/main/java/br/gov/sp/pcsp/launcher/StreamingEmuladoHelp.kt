package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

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
     * INT-3A §2 — medições reais no PC da rota `whisper.cpp` (Base, 4 threads,
     * contexto completo, Silero real), variante escolhida C (emulado sem
     * prévia): 3×N1-A + 3×LONG-300S. Só os números medidos entram no texto.
     */
    const val INT3A_CPP_WER_N1A_PCT: Double = 19.66
    const val INT3A_CPP_WER_LONG_PCT: Double = 15.89
    const val INT3A_CPP_SCREEN_GAP_MIN_MS: Long = 22_585
    const val INT3A_CPP_SCREEN_GAP_MAX_MS: Long = 23_919
    const val INT3A_CPP_FIRST_TEXT_N1A_MS: Long = 15_369
    const val INT3A_CPP_FIRST_TEXT_LONG_MS: Long = 28_761
    const val INT3A_CPP_T2_MIN_MS: Long = 5_969
    const val INT3A_CPP_T2_MAX_MS: Long = 7_633

    /** Texto do "?" para a rota `whisper.cpp` medida na sessão inteira (Base). */
    const val CPP_BASE_TEXT: String =
        "Streaming emulado (whisper.cpp)\n\n" +
            "Nesta rota o texto aparece em blocos: cada trecho fechado é transcrito uma vez, " +
            "sem prévia do trecho aberto. Medido no PC com o modelo Base: o texto muda a cada " +
            "23 a 24 s de fala (o primeiro trecho leva cerca de 15 s na fala curta e 29 s na " +
            "sessão de 5 min).\n\n" +
            "Depois de tocar em Parar, o texto final fica pronto em 6,0 a 7,6 s.\n\n" +
            "Precisão medida no PC: 16 a 20 erros a cada 100 palavras. O streaming direto, " +
            "na mesma medição do PC, erra mais e pode perder palavras. Os números do aparelho " +
            "são confirmados na INT-6.\n\n" +
            "Sua escolha fica salva."

    /** Texto do "?" para `whisper.cpp` com custo só por bloco (Tiny). */
    const val CPP_BLOCK_ONLY_TEXT: String =
        "Streaming emulado (whisper.cpp)\n\n" +
            "Nesta rota o texto aparece quando cada bloco fecha (sem prévia do trecho aberto). " +
            "O custo de um bloco de 20 s foi medido no PC; o intervalo entre os textos e o " +
            "tempo depois de tocar em Parar ainda não foram medidos neste modelo — a " +
            "confirmação fica para o aparelho (INT-6).\n\n" +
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
            "Nos dois modos, o texto fica pronto em até 3 s depois de tocar em Parar.\n\n" +
            "Sua escolha fica salva."

    /**
     * Texto final do "?": base + sufixo quando a rota não comporta o modo.
     * O motivo é o da admissão (`indisponível: …`, sem fonte) para a mensagem
     * ficar legível; a fonte continua no texto de ajuda da tela.
     */
    fun text(admissao: PreviewBlockAdmission? = null): String {
        // INT-3A §2.3 — na rota whisper.cpp o "?" diz a verdade medida no PC.
        if (admissao != null && admissao.route == PreviewBlockRoute.WHISPER_CPP && admissao.available) {
            return if (admissao.sessionMeasured) CPP_BASE_TEXT else CPP_BLOCK_ONLY_TEXT
        }
        if (admissao == null || admissao.available) return BASE_TEXT
        val motivo = admissao.reason.trim()
            .removePrefix("indisponível:").removePrefix("Indisponível:").trim()
        if (motivo.isEmpty()) return BASE_TEXT
        return BASE_TEXT + "\n\n" +
            "Indisponível neste modelo ou rota: $motivo. Será usado o streaming direto."
    }

    /**
     * INT-3A §2.3 — aviso à tela antes de gravar quando o Streaming emulado
     * foi pedido, mas a rota não o admite: o streaming direto roda e o texto
     * pode faltar. `null` = não há aviso (modo liberado ou não pedido).
     */
    fun directModeWarning(decision: StreamingEmuladoDecision): String? {
        if (!decision.bloqueadoPelaRota) return null
        val motivo = decision.motivo.trim()
        return "O Streaming emulado não está disponível nesta rota" +
            (if (motivo.isEmpty()) "" else " ($motivo)") +
            ".\n\nA gravação usará o streaming direto; nesse modo o texto pode ser parcial ou faltar."
    }
}
