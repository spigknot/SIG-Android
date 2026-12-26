package br.gov.sp.pcsp.launcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * O1-R3 — RED/GREEN do seam [WhisperSaidaSessao] para `DEF-WCPP-015` (B1) e
 * para o recibo/identidade de saída (B4).
 *
 * B1 — janela entre o INÍCIO do job e a publicação da sessão dele: a sessão do
 * job anterior continua sendo a "atual" até a publicação, e as ações
 * (Copiar/Compartilhar/Exportar/Salvar) entregavam o texto ANTIGO enquanto a
 * tela já mostrava o job novo (medido no H7 `h7-r6`: Copiar às 09:43:06,9 com o
 * texto de A; sessão de B publicada às 09:43:07,4). O contrato é: ao iniciar
 * QUALQUER job a sessão anterior deixa de ser a saída das ações; até a
 * publicação delas, as quatro ações recusam com [WhisperSaidaSessao.MOTIVO_EM_ANDAMENTO];
 * depois da publicação entregam só o job atual; falha/cancelamento mantêm a
 * recusa com o motivo do terminal.
 *
 * B4 — `saida.json`: `job_id` no MESMO formato em arquivo e ao vivo (sempre
 * texto JSON, sem o prefixo `ort-route-`) e recibo/identidade só no lab.
 */
class WhisperSaidaSessaoO1R3Test {

    private fun sessaoA() = WhisperSaidaSessao.Sessao(
        jobId = "1",
        geracao = 1L,
        origem = WhisperSaidaSessao.Origem.VERMELHO,
        texto = "PEDRO ALFA TRES",
        pasta = "/saida/a",
        temArquivos = true,
    )

    private fun sessaoB() = WhisperSaidaSessao.Sessao(
        jobId = "2",
        geracao = 2L,
        origem = WhisperSaidaSessao.Origem.VERMELHO,
        texto = "DELTA CINCO SEIS",
        pasta = "/saida/b",
        temArquivos = true,
    )

    private fun abertoComA() = WhisperSaidaSessao.Estado().abrir(sessaoA())

    // ================================================================ B1

    @Test
    fun `b1 iniciar job recusa as quatro acoes com o motivo de andamento`() {
        val estado = abertoComA().iniciarJob()
        for (acao in WhisperSaidaSessao.Acao.entries) {
            assertEquals(
                "ação $acao tinha de recusar durante a janela do job",
                WhisperSaidaSessao.Decisao.Recusar(WhisperSaidaSessao.MOTIVO_EM_ANDAMENTO),
                estado.decidir(acao, "PEDRO ALFA TRES"),
            )
        }
    }

    @Test
    fun `b1 iniciar job nao deixa a sessao anterior voltar pela tela`() {
        val estado = abertoComA().iniciarJob()
        // A View ainda traz o texto de A (janela real do H7): não pode sair.
        assertEquals("", estado.textoDeSaida("PEDRO ALFA TRES"))
        assertFalse("sem sessão não há saída exportável", estado.temSaidaExportavel())
    }

    @Test
    fun `b1 publicacao do job atual libera somente o job atual`() {
        val estado = abertoComA().iniciarJob().abrir(sessaoB())
        assertEquals(
            WhisperSaidaSessao.Decisao.Permitir("DELTA CINCO SEIS"),
            estado.decidir(WhisperSaidaSessao.Acao.COPIAR, "PEDRO ALFA TRES"),
        )
        assertEquals(
            WhisperSaidaSessao.Decisao.Permitir("DELTA CINCO SEIS"),
            estado.decidir(WhisperSaidaSessao.Acao.COMPARTILHAR, "PEDRO ALFA TRES"),
        )
        assertEquals(
            WhisperSaidaSessao.Decisao.Permitir("DELTA CINCO SEIS"),
            estado.decidir(WhisperSaidaSessao.Acao.EXPORTAR, "PEDRO ALFA TRES"),
        )
        assertEquals(
            WhisperSaidaSessao.Decisao.Permitir("DELTA CINCO SEIS"),
            estado.decidir(WhisperSaidaSessao.Acao.SALVAR_PASTA, "PEDRO ALFA TRES"),
        )
        assertTrue(estado.temSaidaExportavel())
    }

    @Test
    fun `b1 falha do job atual mantem a recusa com o motivo do terminal`() {
        val motivoTerminal = "Erro no modelo: NPU indisponível para small"
        val estado = abertoComA().iniciarJob()
            .encerrarSemSessao(motivoTerminal, "falha")
        for (acao in WhisperSaidaSessao.Acao.entries) {
            val decisao = estado.decidir(acao, "PEDRO ALFA TRES")
            assertEquals(
                "ação $acao tinha de recusar com o motivo do terminal",
                WhisperSaidaSessao.Decisao.Recusar(motivoTerminal),
                decisao,
            )
        }
        assertFalse(estado.temSaidaExportavel())
    }

    @Test
    fun `b1 cancelamento do job atual mantem a recusa com o motivo do terminal`() {
        val estado = abertoComA().iniciarJob()
            .encerrarSemSessao(WhisperSaidaSessao.MOTIVO_CANCELADO, "cancelado")
        assertEquals(
            WhisperSaidaSessao.Decisao.Recusar(WhisperSaidaSessao.MOTIVO_CANCELADO),
            estado.decidir(WhisperSaidaSessao.Acao.COPIAR, "PEDRO ALFA TRES"),
        )
        assertEquals(
            WhisperSaidaSessao.Decisao.Recusar(WhisperSaidaSessao.MOTIVO_CANCELADO),
            estado.decidir(WhisperSaidaSessao.Acao.EXPORTAR, "PEDRO ALFA TRES"),
        )
    }

    @Test
    fun `b1 limpar depois de job novo nao ressuscita a sessao anterior`() {
        val estado = abertoComA().iniciarJob().limpar()
        assertEquals(
            WhisperSaidaSessao.Decisao.Recusar(WhisperSaidaSessao.MOTIVO_LIMPO),
            estado.decidir(WhisperSaidaSessao.Acao.COPIAR, "PEDRO ALFA TRES"),
        )
        assertEquals("", estado.textoDeSaida("PEDRO ALFA TRES"))
    }

    @Test
    fun `b1 iniciar job sem sessao anterior recusa com andamento e nao com vazio`() {
        val estado = WhisperSaidaSessao.Estado().iniciarJob()
        assertEquals(
            WhisperSaidaSessao.Decisao.Recusar(WhisperSaidaSessao.MOTIVO_EM_ANDAMENTO),
            estado.decidir(WhisperSaidaSessao.Acao.COPIAR, ""),
        )
    }

    @Test
    fun `b1 recusa com andamento ainda grava recibo sem payload`() {
        val estado = abertoComA().iniciarJob()
        val decisao = estado.decidir(WhisperSaidaSessao.Acao.COPIAR, "PEDRO ALFA TRES")
        val linha = WhisperSaidaSessao.recibo(WhisperSaidaSessao.Acao.COPIAR, decisao, 1_000L)
        val json = JSONObject(linha)
        assertFalse("recibo da recusa não pode dizer permitido", json.getBoolean("permitido"))
        assertEquals(0, json.getInt("chars"))
        assertEquals(
            WhisperSaidaSessao.MOTIVO_EM_ANDAMENTO,
            json.getString("motivo"),
        )
    }

    // ================================================================ B4

    @Test
    fun `b4 job id canonico remove prefixo de rota e preserva o inteiro`() {
        assertEquals("7", WhisperSaidaSessao.jobIdCanonico("7"))
        assertEquals("987654", WhisperSaidaSessao.jobIdCanonico("ort-route-987654"))
        assertEquals("987654", WhisperSaidaSessao.jobIdCanonico("ort-987654"))
        assertEquals("0", WhisperSaidaSessao.jobIdCanonico("  "))
    }

    @Test
    fun `b4 identidade do arquivo e do ao vivo tem o mesmo formato de job id`() {
        val arquivo = WhisperSaidaSessao.identidadeJson(
            "12", 4L, WhisperSaidaSessao.Origem.ARQUIVO, "texto do arquivo",
        )
        val vivo = WhisperSaidaSessao.identidadeJson(
            "12", 4L, WhisperSaidaSessao.Origem.VERMELHO, "texto do ao vivo",
        )
        val jsonArquivo = runCatching { JSONObject(arquivo) }
            .getOrElse { fail("saida.json da rota de arquivo inválido: $arquivo ($it)"); null }
        val jsonVivo = runCatching { JSONObject(vivo) }
            .getOrElse { fail("saida.json da rota ao vivo inválido: $vivo ($it)"); null }
        assertEquals("12", jsonArquivo!!.get("job_id"))
        assertEquals("12", jsonVivo!!.get("job_id"))
        assertEquals(4L, jsonArquivo.getLong("geracao"))
        assertEquals("arquivo", jsonArquivo.getString("origem"))
        assertEquals("vermelho", jsonVivo.getString("origem"))
        assertEquals(
            WhisperSaidaSessao.sha256("texto do arquivo"),
            jsonArquivo.getString("sha256_texto"),
        )
    }

    @Test
    fun `b4 identidade com job id de rota orante continua json valido`() {
        // Regressão do formato antigo: `"job_id":ort-route-123` não é JSON.
        val bruto = WhisperSaidaSessao.identidadeJson(
            WhisperSaidaSessao.jobIdCanonico("ort-route-123"), 9L,
            WhisperSaidaSessao.Origem.ARQUIVO, "texto",
        )
        val json = runCatching { JSONObject(bruto) }
            .getOrElse { fail("saida.json inválido: $bruto ($it)"); null }
        assertEquals("123", json!!.get("job_id"))
    }

    @Test
    fun `b4 recibo de acoes e identidade da sessao so no lab`() {
        assertFalse("produção não grava saida.jsonl", WhisperSaidaSessao.gravaReciboJsonl(lab = false))
        assertTrue("lab grava saida.jsonl", WhisperSaidaSessao.gravaReciboJsonl(lab = true))
        assertFalse("produção não grava saida.json", WhisperSaidaSessao.gravaSaidaJson(lab = false))
        assertTrue("lab grava saida.json", WhisperSaidaSessao.gravaSaidaJson(lab = true))
        // Sabor REAL deste source set (`src/test` = build de produção).
        assertFalse("build de produção: WhisperLabSeams.isLab() tem de ser false", WhisperLabSeams.isLab())
    }
}
