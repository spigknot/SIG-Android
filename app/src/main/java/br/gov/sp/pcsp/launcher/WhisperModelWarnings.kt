package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-11 §4 — avisos vermelhos dos modelos do Whisper, a regra e os textos num
 * lugar só (lista de modelos offline, detalhe do modelo e linha de cada rota).
 *
 * - todo modelo do Whisper (Tiny, Base, Small, Large V3 Turbo) recebe um aviso
 *   curto no cartão e o mesmo aviso no topo do detalhe, antes de baixar e
 *   depois de instalado; quem não é do Whisper não recebe nada;
 * - em aparelho sem NPU compatível o texto não manda preferir a NPU e traz a
 *   frase [SEM_NPU]; com NPU compatível o texto certo é o de cada modelo;
 * - no detalhe, cada rota com limitação importante recebe a sua linha; rota
 *   sem limitação relevante fica sem linha (`null`), e a linha nunca passa de
 *   duas frases curtas.
 *
 * É só aviso: não muda estado, não desabilita controle, não abre diálogo, não
 * troca rota nem preferência e não mexe na admissão do Streaming emulado.
 */
object WhisperModelWarnings {

    /** Aparelho sem NPU compatível: nada de mandar preferir a NPU. */
    const val SEM_NPU: String =
        "Este aparelho não tem NPU compatível: ao vivo será lento e o texto pode sair incompleto."

    const val TINY: String =
        "Menor precisão: pode errar muitas palavras. Não use para textos importantes."

    const val BASE: String =
        "Precisão média: confira o texto. No whisper.cpp, o texto ao vivo demora a aparecer."

    const val SMALL_COM_NPU: String =
        "Ao vivo, prefira a NPU. Na CPU o texto pode sair incompleto; no whisper.cpp ele pode só aparecer depois de Parar e demorar mais que a gravação."

    const val SMALL_SEM_NPU: String =
        "Este aparelho não tem NPU compatível: ao vivo será lento e o texto pode sair incompleto. No whisper.cpp ele pode só aparecer depois de Parar e demorar mais que a gravação."

    const val TURBO_COM_NPU: String =
        "Download grande. Ao vivo, prefira a NPU. Na CPU é muito lento e o texto pode sair incompleto."

    const val TURBO_SEM_NPU: String =
        "Download grande. Este aparelho não tem NPU compatível: ao vivo será lento e o texto pode sair incompleto."

    // ---- linhas de rota (máximo duas frases curtas) --------------------------
    const val TINY_ROTA_WHISPER_CPP: String =
        "No whisper.cpp, o primeiro texto ao vivo leva cerca de 11 s para aparecer."

    const val BASE_ROTA_WHISPER_CPP: String =
        "No whisper.cpp, o primeiro texto ao vivo aparece por volta de 16 s. Depois de Parar, o texto final leva de 6 a 7 s."

    const val SMALL_ROTA_CPU: String =
        "Na CPU, o texto ao vivo pode sair incompleto: no teste de 5 min saiu parcial (275 palavras descartadas); ao vivo, prefira a NPU."

    const val SMALL_ROTA_CPU_SEM_NPU: String =
        SEM_NPU + " Na CPU, no teste de 5 min, o resultado saiu parcial (275 palavras descartadas)."

    const val SMALL_ROTA_WHISPER_CPP: String =
        "No whisper.cpp, o texto pode aparecer só depois de Parar e demorar mais que a gravação: no teste de 5 min levou cerca de 7 min e 35 s e saiu parcial; ao vivo, prefira a NPU."

    const val SMALL_ROTA_WHISPER_CPP_SEM_NPU: String =
        "No whisper.cpp, o texto pode aparecer só depois de Parar e demorar mais que a gravação: no teste de 5 min levou cerca de 7 min e 35 s e saiu parcial."

    const val TURBO_ROTA_CPU: String =
        "Na CPU é muito lento e o texto pode sair incompleto: no teste, o texto final levou 26 s depois de Parar. Ao vivo, prefira a NPU."

    const val TURBO_ROTA_CPU_SEM_NPU: String =
        SEM_NPU + " Na CPU, no teste, o texto final levou 26 s depois de Parar."

    const val TURBO_ROTA_WHISPER_CPP: String =
        "No whisper.cpp, o texto pode aparecer só depois de Parar e demorar mais que a gravação: no teste, foram mais de 5 min para uma fala de quase 1 min."

    const val TURBO_ROTA_WHISPER_CPP_SEM_NPU: String =
        "No whisper.cpp, o texto pode aparecer só depois de Parar e demorar mais que a gravação: no teste, foram mais de 5 min para uma fala de quase 1 min."

    /**
     * Aviso do cartão (lista de modelos offline/streaming) e do topo do
     * detalhe. `npuCompativel=false` escolhe a redação sem a recomendação de NPU.
     */
    fun card(model: WhisperLocalModel, npuCompativel: Boolean): String = when (model) {
        WhisperLocalModel.TINY -> TINY
        WhisperLocalModel.BASE -> BASE
        WhisperLocalModel.SMALL -> if (npuCompativel) SMALL_COM_NPU else SMALL_SEM_NPU
        WhisperLocalModel.V3TURBO -> if (npuCompativel) TURBO_COM_NPU else TURBO_SEM_NPU
    }

    /** O mesmo aviso do cartão, no topo do detalhe do modelo. */
    fun detailHeader(model: WhisperLocalModel, npuCompativel: Boolean): String =
        card(model, npuCompativel)

    /**
     * Linha vermelha da rota no detalhe; `null` quando a rota não tem limitação
     * relevante (ou não existe para o modelo).
     */
    fun routeWarning(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        npuCompativel: Boolean,
    ): String? = when (model) {
        WhisperLocalModel.TINY -> when (route) {
            PreviewBlockRoute.WHISPER_CPP -> TINY_ROTA_WHISPER_CPP
            PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU -> null
            PreviewBlockRoute.ORT_HYBRID -> null
        }
        WhisperLocalModel.BASE -> when (route) {
            PreviewBlockRoute.WHISPER_CPP -> BASE_ROTA_WHISPER_CPP
            PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU -> null
            PreviewBlockRoute.ORT_HYBRID -> null
        }
        WhisperLocalModel.SMALL -> when (route) {
            PreviewBlockRoute.ORT_CPU -> if (npuCompativel) SMALL_ROTA_CPU else SMALL_ROTA_CPU_SEM_NPU
            PreviewBlockRoute.WHISPER_CPP ->
                if (npuCompativel) SMALL_ROTA_WHISPER_CPP else SMALL_ROTA_WHISPER_CPP_SEM_NPU
            PreviewBlockRoute.ORT_NPU -> null
            PreviewBlockRoute.ORT_HYBRID -> null
        }
        WhisperLocalModel.V3TURBO -> when (route) {
            PreviewBlockRoute.ORT_CPU -> if (npuCompativel) TURBO_ROTA_CPU else TURBO_ROTA_CPU_SEM_NPU
            PreviewBlockRoute.WHISPER_CPP ->
                if (npuCompativel) TURBO_ROTA_WHISPER_CPP else TURBO_ROTA_WHISPER_CPP_SEM_NPU
            PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID -> null
        }
    }
}
