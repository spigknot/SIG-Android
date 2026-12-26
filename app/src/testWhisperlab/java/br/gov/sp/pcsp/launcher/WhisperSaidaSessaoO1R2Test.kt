package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.WhisperSaidaSessao.Acao
import br.gov.sp.pcsp.launcher.WhisperSaidaSessao.Decisao
import br.gov.sp.pcsp.launcher.WhisperSaidaSessao.Estado
import br.gov.sp.pcsp.launcher.WhisperSaidaSessao.Origem
import br.gov.sp.pcsp.launcher.WhisperSaidaSessao.Sessao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O1-R2 — RED/GREEN das quatro fichas da rodada.
 *
 * Par de [WhisperSaidaSessaoCaracterizacaoTest]: lá o comportamento ANTERIOR é
 * travado (verde na extração); aqui o comportamento DESEJADO é exigido e
 * **falha por asserção** contra a extração (não por `Unresolved reference`).
 *
 * Fichas: `DEF-WCPP-007` (C1), `DEF-WCPP-002` (C2), `DEF-WCPP-008` (C3) e
 * `DEF-WCPP-009` (C4).
 */
class WhisperSaidaSessaoO1R2Test {

    private fun sessao(
        texto: String,
        jobId: String = "901",
        geracao: Long = 40,
        origem: Origem = Origem.ARQUIVO,
        pasta: String = "/sdcard/SIG/Whisper/2026-11-28 as 11h00",
        temArquivos: Boolean = true,
    ) = Sessao(
        jobId = jobId,
        geracao = geracao,
        origem = origem,
        texto = texto,
        pasta = pasta,
        temArquivos = temArquivos,
    )

    private fun permitido(d: Decisao): String {
        assertTrue("esperava Permitir, veio $d", d is Decisao.Permitir)
        return (d as Decisao.Permitir).texto
    }

    private fun recusa(d: Decisao): String {
        assertTrue("esperava Recusar, veio $d", d is Decisao.Recusar)
        return (d as Decisao.Recusar).motivo
    }

    // ------------------------------------------------------------------
    // C1 — DEF-WCPP-007: Limpar invalida a sessão de saída
    // ------------------------------------------------------------------

    @Test
    fun c1LimparInvalidaSessaoEExportarRecusaComMotivo() {
        val a = sessao("Relato A BRAVO-TRES", jobId = "901")
        val depois = Estado().abrir(a).limpar()

        assertNull("Limpar tem de invalidar a sessão de saída", depois.sessao)
        assertFalse("nada exportável depois de Limpar", depois.temSaidaExportavel())

        val motivoExport = recusa(depois.decidir(Acao.EXPORTAR, textoNaTela = ""))
        assertTrue("Exportar pós-Limpar precisa dar motivo (nunca silêncio)", motivoExport.isNotBlank())
        assertEquals(WhisperSaidaSessao.MOTIVO_LIMPO, motivoExport)

        val motivoSalvar = recusa(depois.decidir(Acao.SALVAR_PASTA, textoNaTela = ""))
        assertTrue(motivoSalvar.isNotBlank())
    }

    @Test
    fun c1LimparTambemBloqueiaCopiarECompartilharDoTextoAnterior() {
        val a = sessao("Relato A BRAVO-TRES")
        val depois = Estado().abrir(a).limpar()

        // Mesmo que a View ainda traga o texto antigo, nada de A pode sair.
        assertTrue(depois.decidir(Acao.COPIAR, textoNaTela = a.texto) is Decisao.Recusar)
        assertTrue(depois.decidir(Acao.COMPARTILHAR, textoNaTela = a.texto) is Decisao.Recusar)
    }

    @Test
    fun c1NovoJobDepoisDoLimparExportaSoOTextoNovo() {
        val a = sessao("Relato A BRAVO-TRES", jobId = "901")
        val b = sessao("Relato B DELTA-CINCO", jobId = "902", geracao = 41)
        val estado = Estado().abrir(a).limpar().abrir(b)

        assertEquals(b.texto, permitido(estado.decidir(Acao.EXPORTAR, "")))
        assertEquals(b.texto, permitido(estado.decidir(Acao.COPIAR, "texto qualquer na tela")))
        assertEquals(b.jobId, estado.sessao?.jobId)
    }

    @Test
    fun c1LimparSemSessaoContinuaRecusandoComMotivo() {
        val estado = Estado().limpar().limpar()
        assertTrue(recusa(estado.decidir(Acao.EXPORTAR, "")).isNotBlank())
        assertTrue(estado.decidir(Acao.COPIAR, "") is Decisao.Recusar)
    }

    // ------------------------------------------------------------------
    // C2 — DEF-WCPP-002: vínculo da sessão em todas as saídas
    // ------------------------------------------------------------------

    @Test
    fun c2CopiarEntregaOTextoDaSessaoENaoODaTela() {
        val b = sessao("Relato B DELTA-CINCO", jobId = "902")
        val estado = Estado().abrir(b)
        val telaVelha = "Relato A BRAVO-TRES"

        assertEquals(b.texto, permitido(estado.decidir(Acao.COPIAR, telaVelha)))
        assertEquals(b.texto, permitido(estado.decidir(Acao.COMPARTILHAR, telaVelha)))
        assertEquals(b.texto, estado.textoDeSaida(telaVelha))
    }

    @Test
    fun c2ExportarEntregaOTextoDaSessaoCorrente() {
        val a = sessao("Relato A BRAVO-TRES", jobId = "901")
        val b = sessao("Relato B DELTA-CINCO", jobId = "902", geracao = 41)
        val estado = Estado().abrir(a).abrir(b)
        assertEquals(b.texto, permitido(estado.decidir(Acao.EXPORTAR, a.texto)))
        assertEquals(WhisperSaidaSessao.sha256(b.texto), estado.sessao?.shaTexto)
    }

    @Test
    fun c2SessaoSemArquivoRecusaExportarComMotivoMasCopia() {
        val b = sessao("Relato B DELTA-CINCO", temArquivos = false)
        val estado = Estado().abrir(b)
        assertEquals(WhisperSaidaSessao.MOTIVO_SEM_ARQUIVO, recusa(estado.decidir(Acao.EXPORTAR, "")))
        assertEquals(b.texto, permitido(estado.decidir(Acao.COPIAR, "")))
    }

    @Test
    fun c2ClassificacaoPorHasteDistingueFrescor() {
        assertEquals("OK", WhisperSaidaSessao.classificar("DELTA-CINCO", "BRAVO-TRES", "… DELTA-CINCO …"))
        assertEquals("STALE", WhisperSaidaSessao.classificar("DELTA-CINCO", "BRAVO-TRES", "… BRAVO-TRES …"))
        assertEquals(
            "MISTURA",
            WhisperSaidaSessao.classificar("DELTA-CINCO", "BRAVO-TRES", "BRAVO-TRES e DELTA-CINCO"),
        )
        assertEquals("VAZIO", WhisperSaidaSessao.classificar("DELTA-CINCO", "BRAVO-TRES", "   "))
        assertEquals("SEM_MARCADOR", WhisperSaidaSessao.classificar("DELTA-CINCO", "BRAVO-TRES", "outro texto"))
    }

    @Test
    fun c2CoerenciaEntreFamiliasDeOraculo() {
        assertEquals("OK", WhisperSaidaSessao.coerencia("X", "X", "X", "X", "X"))
        assertEquals("ARQUIVO!=TELA", WhisperSaidaSessao.coerencia("X", "Y", "X", "X", "X"))
        assertEquals("CLIPBOARD!=TELA", WhisperSaidaSessao.coerencia("X", "X", "Y", "X", "X"))
        assertEquals("SHARE!=TELA", WhisperSaidaSessao.coerencia("X", "X", "X", "Y", "X"))
        assertEquals("EXPORT!=TELA", WhisperSaidaSessao.coerencia("X", "X", "X", "X", "Y"))
        // Família não medida não transforma o passo em OK nem acusa divergência.
        assertEquals("OK", WhisperSaidaSessao.coerencia("X", "X", null, null, null))
        assertEquals("VAZIO", WhisperSaidaSessao.coerencia("", null, null, null, null))
    }

    // ------------------------------------------------------------------
    // C3 — DEF-WCPP-008: recriação da Activity
    // ------------------------------------------------------------------

    @Test
    fun c3RecriacaoComSessaoRestauraSaidaCoerente() {
        val a = sessao("Relato A BRAVO-TRES", jobId = "901")
        val estado = Estado().recriar(a, textoPersistido = a.texto)

        assertNotNull("sessão persistida tem de voltar", estado.sessao)
        assertNull("sessão restaurada não é órfã", estado.motivo)
        assertEquals(a.texto, permitido(estado.decidir(Acao.EXPORTAR, a.texto)))
        assertEquals(a.jobId, estado.sessao?.jobId)
    }

    @Test
    fun c3RecriacaoSemSessaoMarcaOrfaoComMotivo() {
        val texto = "Relato A BRAVO-TRES"
        val estado = Estado().recriar(null, textoPersistido = texto)

        assertNull(estado.sessao)
        assertEquals(texto, estado.textoOrfao)
        assertEquals(WhisperSaidaSessao.MOTIVO_ORFAO, estado.motivo)
        // Texto continua copiável; arquivo não.
        assertEquals(texto, permitido(estado.decidir(Acao.COPIAR, "")))
        assertTrue(recusa(estado.decidir(Acao.EXPORTAR, texto)).isNotBlank())
        assertTrue(recusa(estado.decidir(Acao.SALVAR_PASTA, texto)).isNotBlank())
        assertFalse(estado.temSaidaExportavel())
    }

    @Test
    fun c3RecriacaoSemTextoNaoFicaMuda() {
        val estado = Estado().recriar(null, textoPersistido = "   ")
        assertEquals(WhisperSaidaSessao.MOTIVO_SEM_SESSAO, recusa(estado.decidir(Acao.EXPORTAR, "")))
        assertTrue(estado.decidir(Acao.COPIAR, "") is Decisao.Recusar)
    }

    // ------------------------------------------------------------------
    // C4 — DEF-WCPP-009: rotas ao vivo com sessão de arquivo
    // ------------------------------------------------------------------

    @Test
    fun c4VermelhoEBrancoPublicamSessaoDeArquivo() {
        for (origem in listOf(Origem.VERMELHO, Origem.BRANCO)) {
            val s = WhisperSaidaSessao.sessaoPara(
                origem = origem,
                jobId = "951",
                geracao = 50,
                texto = "Relato B DELTA-CINCO",
                pasta = "/sdcard/SIG/Whisper/2026-11-28 as 11h50",
                temArquivos = true,
            )
            assertNotNull("rota ${origem.rotulo} tem de publicar sessão de saída", s)
            assertEquals(origem, s!!.origem)
            val estado = Estado().abrir(s)
            assertEquals(s.texto, permitido(estado.decidir(Acao.EXPORTAR, "")))
        }
    }

    @Test
    fun c4RotaDeArquivoContinuaPublicando() {
        val s = WhisperSaidaSessao.sessaoPara(
            Origem.ARQUIVO, "961", 51, "Relato A BRAVO-TRES", "/sdcard/SIG/Whisper/x", true,
        )
        assertNotNull(s)
    }

    @Test
    fun c4SemTextoNaoPublicaSessaoVazia() {
        for (origem in Origem.values()) {
            assertNull(
                "rota sem texto não publica sessão (erro nomeado fica na Activity)",
                WhisperSaidaSessao.sessaoPara(origem, "970", 52, "  ", "/sdcard/SIG/Whisper/x", true),
            )
        }
    }

    @Test
    fun c4FronteiraNomeAcentuadoELongoNaoQuebraVinculo() {
        val pasta = "/sdcard/SIG/Whisper/2026-11-28 as 11h55 — Ação «Transcrição» " + "z".repeat(120)
        val s = WhisperSaidaSessao.sessaoPara(
            Origem.VERMELHO, "980", 53, "Relato com ação e acentuação — DELTA-CINCO", pasta, true,
        )
        assertNotNull(s)
        assertEquals(pasta, s!!.pasta)
        assertEquals(
            s.texto,
            permitido(Estado().abrir(s).decidir(Acao.EXPORTAR, "")),
        )
    }

    @Test
    fun c4ReciboRegistraPayloadSemEnviarNada() {
        val decisao = Decisao.Permitir("Relato B DELTA-CINCO")
        val linha = WhisperSaidaSessao.recibo(Acao.COMPARTILHAR, decisao, 1_000L)
        assertTrue(linha.contains("\"acao\":\"compartilhar\""))
        assertTrue(linha.contains("\"permitido\":true"))
        assertTrue(linha.contains(WhisperSaidaSessao.sha256("Relato B DELTA-CINCO")))
        val recusa = WhisperSaidaSessao.recibo(Acao.EXPORTAR, Decisao.Recusar(WhisperSaidaSessao.MOTIVO_LIMPO), 2L)
        assertTrue(recusa.contains("\"permitido\":false"))
        assertTrue(recusa.contains("Painel limpo"))
    }
}
