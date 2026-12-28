package br.gov.sp.pcsp.launcher

import java.text.Normalizer
import java.util.Locale

/**
 * INT-12 §3 — **a regra única do texto visível de resultado parcial do
 * Whisper**. Todos os caminhos que mostravam "Transcrição parcial" passam por
 * aqui; o detalhe técnico continua em `TranscriptionOutcome.message`, no
 * recibo e no log, e nunca vira frase de tela.
 *
 * A classificação só olha o detalhe técnico que o motor já devolve:
 * - faltou texto (descartadas, lacuna/cobertura, áudio perdido, cauda não
 *   confirmada) -> [FALTOU_TEXTO];
 * - só palavras não confirmadas, sem descarte (forçadas, teto separou, laço
 *   retido, presença sem token, texto refeito sem confirmação) ->
 *   [NAO_CONFIRMADAS];
 * - qualquer outro motivo ou detalhe vazio -> [DESCONHECIDO].
 *
 * A frase de "Refinar gravação" só é anexada quando a tela oferece o botão.
 * A marcação de parcial e o texto salvo ficam como estavam; a regra que decide
 * o que é parcial não mora aqui. Sem Android, sem estado global.
 */
object WhisperPartialText {

    /** Houve perda de texto (descarte, cobertura, áudio perdido ou cauda). */
    const val FALTOU_TEXTO: String =
        "Transcrição incompleta: faltam trechos do que foi falado."

    /** Só há palavras não confirmadas; nada foi descartado. */
    const val NAO_CONFIRMADAS: String =
        "Transcrição concluída, mas alguns trechos não foram confirmados. Confira o texto."

    /** Detalhe vazio ou não reconhecido. */
    const val DESCONHECIDO: String =
        "Transcrição incompleta. Confira o texto."

    /** Só entra quando o botão "Refinar gravação" é oferecido naquela tela. */
    const val REFINAR: String =
        "Toque em Refinar gravação para transcrever o áudio inteiro de novo."

    enum class Tipo { FALTOU_TEXTO, NAO_CONFIRMADAS, DESCONHECIDO }

    // Já normalizados (minúsculos e sem acento) para comparar com o detalhe técnico.
    private val INDICIOS_FALTOU = listOf(
        "descartad",
        "lacuna",
        "sem transcri",
        "sem texto",
        "audio perdid",
        "cauda",
        "cobertura",
        "perdeu",
        "perdid",
        "truncad",
        "seek nao avancou",
        "sem trecho",
    )

    private val INDICIOS_NAO_CONFIRMADAS = listOf(
        "forcad",
        "teto separou",
        "laco retido",
        "presenca sem token",
        "sem confirmacao",
        "nao confirmad",
        "nao confirmacao",
    )

    private val TERMOS_TECNICOS = listOf(
        "forcad",
        "descartad",
        "teto",
        "laco",
        "presenca sem token",
        "parcial:",
    )

    private val EXCECAO = Regex("""^(?:[A-Za-z_$][\w$]*\.)*[A-Z][\w$]*(?:Exception|Error):\s*""")

    /** Classifica o detalhe técnico segundo a regra única. */
    fun classificar(detalheTecnico: String): Tipo {
        val detalhe = normalizar(detalheTecnico)
        if (detalhe.isBlank()) return Tipo.DESCONHECIDO
        if (INDICIOS_FALTOU.any { detalhe.contains(it) }) return Tipo.FALTOU_TEXTO
        if (INDICIOS_NAO_CONFIRMADAS.any { detalhe.contains(it) }) return Tipo.NAO_CONFIRMADAS
        return Tipo.DESCONHECIDO
    }

    /** Texto visível de um resultado parcial, com a frase de refinamento opcional. */
    fun texto(tipo: Tipo, ofereceRefinar: Boolean = false): String {
        val frase = when (tipo) {
            Tipo.FALTOU_TEXTO -> FALTOU_TEXTO
            Tipo.NAO_CONFIRMADAS -> NAO_CONFIRMADAS
            Tipo.DESCONHECIDO -> DESCONHECIDO
        }
        return if (ofereceRefinar) "$frase $REFINAR" else frase
    }

    /** Atalho: classifica o detalhe técnico e devolve o texto visível. */
    fun resultado(detalheTecnico: String, ofereceRefinar: Boolean = false): String =
        texto(classificar(detalheTecnico), ofereceRefinar)

    /**
     * Texto visível de um [TranscriptionOutcome] parcial. Quando a falha do
     * motor deixou um `phase` e o detalhe não é um dos casos contáveis, a
     * causa pública continua aparecendo (sem os termos internos).
     */
    fun paraOutcome(outcome: TranscriptionOutcome, ofereceRefinar: Boolean = false): String {
        if (outcome.partial && outcome.phase.isNotBlank() &&
            classificar(outcome.message) == Tipo.DESCONHECIDO
        ) {
            return falhaDoMotor(outcome.phase, outcome.message, ofereceRefinar)
        }
        return resultado(outcome.message, ofereceRefinar)
    }

    /**
     * Falha do motor durante a fala: continua mostrando a causa, sem os termos
     * internos do recibo. A causa vazia/ilegível cai numa descrição pública.
     */
    fun falhaDoMotor(phase: String, mensagem: String, ofereceRefinar: Boolean = false): String {
        val causa = causaDaFalha(phase, mensagem)
        val frase = "Transcrição parcial: $causa"
        return if (ofereceRefinar) "$frase $REFINAR" else frase
    }

    /** Causa pública de uma falha do motor, sem termos internos do recibo. */
    fun causaDaFalha(phase: String, mensagem: String): String {
        var limpa = mensagem.replace(Regex("[\\r\\n]+"), " ").trim()
        val prefixo = phase.trim() + ":"
        if (phase.isNotBlank() && limpa.startsWith(prefixo, ignoreCase = true)) {
            limpa = limpa.substring(prefixo.length).trim()
        }
        limpa = limpa.replace(EXCECAO, "").trim()
        if (limpa.isNotBlank() && !temTermoInterno(limpa)) return limpa.take(240)
        return when (phase.trim().lowercase(Locale.ROOT)) {
            "npu" -> "falha na rota NPU"
            "load", "abertura", "abrir" -> "o modelo não pôde ser aberto"
            "" -> "falha desconhecida"
            else -> "falha na transcrição local"
        }
    }

    private fun temTermoInterno(texto: String): Boolean {
        val detalhe = normalizar(texto)
        return TERMOS_TECNICOS.any { detalhe.contains(it) }
    }

    private fun normalizar(texto: String): String =
        Normalizer.normalize(texto, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
}
