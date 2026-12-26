package br.gov.sp.pcsp.launcher

import java.security.MessageDigest

/**
 * O1-R2 — IDENTIDADE DAS SAÍDAS do Whisper (regra, sem Android).
 *
 * Regra única da rodada: **toda saída** (texto da tela, arquivo salvo, Copiar,
 * Compartilhar, Exportar e o cartão/resumo) pertence a UMA sessão, identificada
 * por `jobId` + geração + SHA do texto de saída. Ação sobre sessão inexistente,
 * encerrada ou trocada nunca entrega texto antigo: ou entrega o texto da sessão
 * atual, ou é recusada COM MOTIVO (nunca em silêncio).
 *
 * A `WhisperActivity` só consulta este objeto: ela guarda o [Estado] e chama
 * [Estado.decidir] antes de cada ação. Nenhuma regra de vínculo mora na
 * Activity.
 *
 * Fichas cobertas: `DEF-WCPP-002` (vínculo em todas as saídas),
 * `DEF-WCPP-007` (Limpar invalida a sessão), `DEF-WCPP-008` (recriação da
 * Activity) e `DEF-WCPP-009` (rotas ao vivo com sessão de arquivo).
 *
 * ## Estado e extração (histórico)
 *
 * A primeira versão deste seam foi extraída **espelhando o comportamento
 * antigo** (Limpar só limpava a View; Copiar/Compartilhar liam a View; Exportar
 * devolvia o silêncio sem sessão; só a rota de arquivo criava sessão). Os testes
 * de caracterização `WhisperSaidaSessaoCaracterizacaoTest` travam esse
 * comportamento antigo e os testes `WhisperSaidaSessaoO1R2Test` são o RED/GREEN
 * dos comportamentos desejados.
 */
object WhisperSaidaSessao {

    /** Rota que produziu o texto. */
    enum class Origem(val rotulo: String) {
        ARQUIVO("arquivo"),
        BRANCO("branco"),
        VERMELHO("vermelho");

        /** A rota publica sessão de saída com arquivo próprio (`transcricoes.txt`)? */
        fun publicaSessaoDeArquivo(): Boolean = when (this) {
            // O1-R2/C4 (DEF-WCPP-009): branco e vermelho publicam a MESMA
            // sessão de saída da rota de arquivo.
            ARQUIVO, BRANCO, VERMELHO -> true
        }
    }

    /** Ações de saída que o usuário dispara. */
    enum class Acao(val etiqueta: String) {
        COPIAR("copiar"),
        COMPARTILHAR("compartilhar"),
        EXPORTAR("exportar"),
        SALVAR_PASTA("salvar_pasta");

        /** Depende do arquivo da sessão (e não só do texto). */
        fun exigeArquivo(): Boolean = this == EXPORTAR || this == SALVAR_PASTA
    }

    const val MOTIVO_SEM_SESSAO =
        "Nenhuma transcrição com sessão de saída. Transcreva antes de exportar."
    const val MOTIVO_LIMPO =
        "Painel limpo: o resultado anterior não está mais disponível. Transcreva novamente."

    /**
     * O1-R3/B1 (`DEF-WCPP-015`) — janela entre o INÍCIO do job e a publicação
     * da sessão dele. Nessa janela nenhuma ação entrega texto: nem o do job
     * anterior (ainda é a "sessão atual" até a publicação) nem a prévia da
     * tela. O motivo é explícito e vai para o status/Toast.
     */
    const val MOTIVO_EM_ANDAMENTO = "Transcrição em andamento — aguarde a conclusão."

    /** O1-R3/B1 — terminal de CANCELAMENTO sem sessão publicada. */
    const val MOTIVO_CANCELADO =
        "Transcrição cancelada: o resultado anterior não está mais disponível. Transcreva novamente."

    /** Marca interna de invalidação: job em andamento (`DEF-WCPP-015`). */
    const val INVALIDADO_POR_JOB = "job-em-andamento"
    const val MOTIVO_ORFAO =
        "Texto restaurado sem sessão de arquivo (Activity recriada): exportar e salvar estão indisponíveis."
    const val MOTIVO_VAZIO = "Nenhum texto para esta ação."
    const val MOTIVO_SEM_ARQUIVO = "A sessão atual não tem arquivo de saída. Transcreva novamente."

    /** Sessão de saída: identidade + texto + pasta dos artefatos. */
    data class Sessao(
        val jobId: String,
        val geracao: Long,
        val origem: Origem,
        val texto: String,
        val pasta: String,
        val temArquivos: Boolean,
        /** SHA-256 da ENTRADA transcrita (áudio), quando a rota o publica. */
        val shaEntrada: String = "",
    ) {
        val shaTexto: String get() = sha256(texto)

        /** Identificador curto usado nos recibos e no relatório. */
        val identificador: String
            get() = "job=$jobId;gen=$geracao;origem=${origem.rotulo};sha=${shaTexto.take(12)}" +
                (if (shaEntrada.isBlank()) "" else ";entrada=${shaEntrada.take(12)}")
    }

    /** Decisão de uma ação de saída. */
    sealed interface Decisao {
        data class Permitir(val texto: String) : Decisao
        data class Recusar(val motivo: String) : Decisao
    }

    /**
     * Estado das saídas desta Activity: a sessão corrente (ou a ausência dela,
     * com motivo) e o texto órfão restaurado sem sessão.
     */
    data class Estado(
        val sessao: Sessao? = null,
        val textoOrfao: String? = null,
        val motivo: String? = null,
        val invalidaPor: String? = null,
    ) {
        /** Publica a sessão do job que acabou de terminar (limpa órfão/motivo). */
        fun abrir(sessao: Sessao): Estado =
            Estado(sessao = sessao, textoOrfao = null, motivo = null, invalidaPor = null)

        /**
         * `DEF-WCPP-007` — Limpar invalida a sessão de saída: Exportar,
         * Compartilhar e Copiar passam a recusar com motivo até o próximo job.
         */
        fun limpar(): Estado =
            Estado(sessao = null, textoOrfao = null, motivo = MOTIVO_LIMPO, invalidaPor = "limpar")

        /**
         * O1-R3/B1 (`DEF-WCPP-015`) — o job COMEÇOU.
         *
         * A sessão anterior deixa de ser a sessão de saída das ações: até este
         * job publicar a dele, Copiar/Compartilhar/Exportar/Salvar recusam com
         * [MOTIVO_EM_ANDAMENTO]. A sessão anterior NÃO volta como atual (os
         * arquivos dela continuam intactos no disco) e a tela não é autoridade.
         */
        fun iniciarJob(): Estado =
            Estado(
                sessao = null,
                textoOrfao = null,
                motivo = MOTIVO_EM_ANDAMENTO,
                invalidaPor = INVALIDADO_POR_JOB,
            )

        /**
         * O1-R3/B1 — o job terminou SEM sessão publicada (falha, cancelamento
         * ou texto vazio). As ações continuam recusando, agora com o motivo do
         * terminal: nunca há ressurgimento da sessão anterior.
         */
        fun encerrarSemSessao(motivo: String, invalidaPor: String): Estado =
            Estado(
                sessao = null,
                textoOrfao = null,
                motivo = motivo.trim().ifBlank { MOTIVO_SEM_SESSAO },
                invalidaPor = invalidaPor.trim().ifBlank { "terminal" },
            )

        /** `DEF-WCPP-008` — texto restaurado sem sessão de arquivo. */
        fun marcarOrfao(texto: String): Estado =
            if (texto.isBlank()) {
                Estado(motivo = MOTIVO_SEM_SESSAO, invalidaPor = "recriacao")
            } else {
                Estado(
                    sessao = null,
                    textoOrfao = texto,
                    motivo = MOTIVO_ORFAO,
                    invalidaPor = "recriacao",
                )
            }

        /**
         * `DEF-WCPP-008` — reconstrução depois de `recreate()`.
         *
         * Com sessão persistida e arquivos íntegros, a sessão volta junto com o
         * texto (tela, arquivo e ações coerentes). Sem sessão recuperável, o
         * texto persistido entra marcado como órfão e as ações dependentes de
         * arquivo recusam com motivo.
         */
        fun recriar(sessaoPersistida: Sessao?, textoPersistido: String): Estado =
            if (sessaoPersistida != null) abrir(sessaoPersistida) else marcarOrfao(textoPersistido)

        /** Texto que as ações de texto (Copiar/Compartilhar) entregam. */
        fun textoDeSaida(textoNaTela: String): String {
            sessao?.texto?.takeIf { it.isNotBlank() }?.let { return it }
            textoOrfao?.takeIf { it.isNotBlank() }?.let { return it }
            // Depois de uma invalidação EXPLÍCITA (Limpar/recriação sem sessão),
            // a View não é autoridade: nada do job anterior pode sair por
            // Copiar/Compartilhar ainda que o widget ainda traga o texto.
            if (invalidaPor != null) return ""
            return textoNaTela
        }

        /** Decide a ação. Nunca devolve sucesso mudo sobre sessão inexistente. */
        fun decidir(acao: Acao, textoNaTela: String): Decisao {
            if (!acao.exigeArquivo()) {
                val texto = textoDeSaida(textoNaTela)
                return if (texto.isBlank()) {
                    Decisao.Recusar(motivo ?: MOTIVO_VAZIO)
                } else {
                    Decisao.Permitir(texto)
                }
            }
            val atual = sessao ?: return Decisao.Recusar(motivo ?: MOTIVO_SEM_SESSAO)
            if (!atual.temArquivos) return Decisao.Recusar(MOTIVO_SEM_ARQUIVO)
            return Decisao.Permitir(atual.texto)
        }

        /** Existe sessão de saída utilizável (arquivo + texto)? */
        fun temSaidaExportavel(): Boolean = sessao?.temArquivos == true
    }

    /**
     * `DEF-WCPP-009` — sessão de saída por rota: arquivo, branco e vermelho
     * publicam a MESMA classe de sessão. Devolve `null` só quando o texto está
     * vazio (nada a publicar).
     */
    fun sessaoPara(
        origem: Origem,
        jobId: String,
        geracao: Long,
        texto: String,
        pasta: String,
        temArquivos: Boolean,
        shaEntrada: String = "",
    ): Sessao? {
        if (texto.isBlank()) return null
        if (!origem.publicaSessaoDeArquivo()) return null
        return Sessao(
            jobId = jobId,
            geracao = geracao,
            origem = origem,
            texto = texto,
            pasta = pasta,
            temArquivos = temArquivos,
            shaEntrada = shaEntrada,
        )
    }

    /**
     * Linha JSONL que registra a ação de saída executada (recibo conferível do
     * payload de Copiar/Compartilhar sem enviar nada a ninguém).
     */
    fun recibo(acao: Acao, decisao: Decisao, quandoMs: Long): String {
        val texto = when (decisao) {
            is Decisao.Permitir -> decisao.texto
            is Decisao.Recusar -> ""
        }
        val motivo = (decisao as? Decisao.Recusar)?.motivo.orEmpty()
        return "{\"acao\":\"${acao.etiqueta}\",\"permitido\":${decisao is Decisao.Permitir}," +
            "\"motivo\":${jsonEscape(motivo)},\"chars\":${texto.length}," +
            "\"sha256\":\"${sha256(texto)}\",\"quando_ms\":$quandoMs}"
    }

    /** SHA-256 hexadecimal (minúsculas) do texto UTF-8. */
    fun sha256(texto: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(texto.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(((b.toInt() and 0xff) + 0x100).toString(16).substring(1))
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // O1-R3/B4 — identidade e recibos de saída (lab x produção)
    // ------------------------------------------------------------------

    /** Prefixos de rota que já circularam no `job_id` e não podem ir ao arquivo. */
    private val PREFIXOS_ROTA = listOf("ort-route-", "ort-")

    /**
     * O1-R3/B4 — identificador CANÔNICO do job para o `saida.json`.
     *
     * O campo era interpolado cru (`"job_id":$jobId`): a rota de arquivo
     * gravava um INTEIRO e a rota ORT gravava `ort-route-<n>`/UUID, produzindo
     * JSON inválido (`"job_id":ort-route-123`) e dois formatos para o mesmo
     * campo. Aqui o prefixo de rota é removido e o resultado é SEMPRE texto
     * JSON (a cotação é feita por [identidadeJson]).
     */
    fun jobIdCanonico(jobId: String): String {
        var v = jobId.trim()
        var mudou = true
        while (mudou) {
            mudou = false
            for (p in PREFIXOS_ROTA) {
                if (v.startsWith(p, ignoreCase = true)) {
                    v = v.substring(p.length).trim()
                    mudou = true
                }
            }
        }
        return v.ifEmpty { "0" }
    }

    /**
     * O1-R3/B4 — conteúdo do `saida.json` da sessão (identidade conferível).
     *
     * Um único formato para arquivo e ao vivo: `job_id` sempre STRING, ao lado
     * de geração, origem, SHA do texto e contagem de caracteres.
     */
    fun identidadeJson(jobId: String, geracao: Long, origem: Origem, texto: String): String =
        "{\"job_id\":${jsonEscape(jobIdCanonico(jobId))},\"geracao\":$geracao," +
            "\"origem\":\"${origem.rotulo}\"," +
            "\"sha256_texto\":\"${sha256(texto)}\",\"chars\":${texto.length}}"

    /**
     * O1-R3/B4 — o recibo de AÇÕES (`saida.jsonl`) é instrumento de bancada:
     * só o flavor de laboratório grava. No APK de produção, nenhuma linha.
     */
    fun gravaReciboJsonl(lab: Boolean): Boolean = lab

    /**
     * O1-R3/B4 — o `saida.json` (identidade da sessão) também é do lab: a
     * restauração da recriação (`DEF-WCPP-008`) depende do `Bundle` +
     * `transcricoes.txt`, nunca dele.
     */
    fun gravaSaidaJson(lab: Boolean): Boolean = lab

    // ------------------------------------------------------------------
    // Oráculo das células de aparelho (H1..H8)
    // ------------------------------------------------------------------

    /**
     * Classifica um texto de saída contra a fixture esperada do passo.
     *
     * `esperado` é o marcador do job atual (ex.: `DELTA-CINCO`), `proibido` o
     * marcador do job anterior (ex.: `BRAVO-TRES`). Igualdade A/A nunca é prova
     * de frescor: o passo precisa de marcadores distintos.
     */
    fun classificar(esperado: String, proibido: String, texto: String): String {
        val alvo = texto.trim()
        if (alvo.isEmpty()) return "VAZIO"
        val temEsperado = alvo.contains(esperado, ignoreCase = true)
        val temProibido = proibido.isNotBlank() && alvo.contains(proibido, ignoreCase = true)
        return when {
            temEsperado && temProibido -> "MISTURA"
            temEsperado -> "OK"
            temProibido -> "STALE"
            else -> "SEM_MARCADOR"
        }
    }

    /**
     * Veredito de coerência entre as famílias de oráculo de um mesmo passo.
     * Aceita `null` para famílias não medidas (nunca "OK" por omissão).
     */
    fun coerencia(tela: String?, arquivo: String?, copiar: String?, compartilhar: String?, exportar: String?): String {
        if (tela.isNullOrBlank()) return "VAZIO"
        val familias = listOf(arquivo, copiar, compartilhar, exportar)
        if (familias.any { it != null && it.trim() != tela.trim() }) {
            return when {
                arquivo != null && arquivo.trim() != tela.trim() -> "ARQUIVO!=TELA"
                copiar != null && copiar.trim() != tela.trim() -> "CLIPBOARD!=TELA"
                compartilhar != null && compartilhar.trim() != tela.trim() -> "SHARE!=TELA"
                else -> "EXPORT!=TELA"
            }
        }
        return "OK"
    }

    private fun jsonEscape(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}
