package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contratos dos tempos de uma rodada de transcrição.
 *
 * O ponto destes testes é separar o que o relatório antigo misturava: a JANELA
 * de rede (que tem o upload dentro e por isso não é tempo de servidor), o
 * ENVIO medido no socket e o PROCESSAMENTO reportado pelo servidor — que pode
 * até ultrapassar a janela quando o servidor tem fila (medido em campo com
 * outro cliente dividindo a GPU). Se um destes quebrar, ou o relatório voltou
 * a somar coisas diferentes, ou a conta ganhou um caso novo que precisa de
 * decisão explícita.
 */
class TranscriptionRunTimingsTest {

    /** Números do teste de campo no emulador (16/09): 1 arquivo de 46:19. */
    private fun timings(
        totalMs: Long = 99_400,
        firstRequestMs: Long? = 10_600,
        preparationMs: Long = 10_400,
        preparedFiles: Int = 1,
        uploadMs: Long? = 32_500,
        serverWindowMs: Long = 88_800,
        serverProcessingMs: Long? = 130_600,
        serverProcessingFiles: Int = 1,
        serverAudioMs: Long? = 2_779_072
    ) = TranscriptionRunTimings(
        totalMs = totalMs,
        firstRequestMs = firstRequestMs,
        preparationMs = preparationMs,
        preparedFiles = preparedFiles,
        uploadMs = uploadMs,
        serverWindowMs = serverWindowMs,
        serverProcessingMs = serverProcessingMs,
        serverProcessingFiles = serverProcessingFiles,
        serverAudioMs = serverAudioMs
    )

    @Test
    fun envio_eMedido_naoDerivadoDaJanela() {
        // O servidor reportou 130,6s (com fila) numa janela de 88,8s: subtrair
        // daria "rede negativa". O envio medido continua sendo o do socket.
        val linhas = timings().reportLines(2779.072)
        assertTrue(linhas.any { it == "- envio pela rede (upload dos arquivos): 32.5s" })
        assertFalse(linhas.any { it.contains("0.0s") })
    }

    @Test
    fun semMedicaoDeEnvio_aLinhaNaoAparece() {
        val linhas = timings(uploadMs = null).reportLines(2779.072)
        assertFalse(linhas.any { it.contains("envio pela rede") })
    }

    @Test
    fun semTemposDoServidor_naoInventaEficienciaDeServidor() {
        val semServidor = timings(serverProcessingMs = null, serverProcessingFiles = 0, serverAudioMs = null)
        assertNull(semServidor.serverEfficiency(2779.072))
        val linhas = semServidor.reportLines(2779.072)
        assertTrue(linhas.any { it.contains("processamento no servidor: não informado") })
        // Portão do Windows: sem os tempos reais do servidor, nenhuma eficiência
        // dele sai — nem a da janela (a duração da janela continua no diagnóstico).
        assertFalse(linhas.any { it.startsWith("Eficiência do servidor") })
        assertFalse(linhas.any { it.startsWith("Eficiência da GPU") })
        assertTrue(linhas.any { it.contains("janela de envio + servidor") })
        assertTrue(linhas.any { it.startsWith("Eficiência geral:") })
    }

    @Test
    fun eficienciaGeral_usaOTotalDoCliqueAoFim() {
        assertEquals(27.96, timings().generalEfficiency(2779.072), 0.01)
    }

    @Test
    fun eficienciaNoServidor_usaOTempoReportadoPorEle() {
        assertEquals(21.27, timings().serverEfficiency(2779.072)!!, 0.01)
        assertEquals(31.29, timings().windowEfficiency(2779.072), 0.01)
    }

    @Test
    fun temposZerados_naoViramNaN() {
        val zerado = timings(
            totalMs = 0, serverWindowMs = 0, serverProcessingMs = 0,
            uploadMs = 0, preparationMs = 0, serverAudioMs = null
        )
        assertTrue(zerado.generalEfficiency(0.0).isFinite())
        assertTrue(zerado.windowEfficiency(0.0).isFinite())
        assertTrue(zerado.serverEfficiency(0.0)!!.isFinite())
    }

    @Test
    fun linhasDoRelatorio_mostramATotal_aPreparacao_oEnvio_aJanelaEOProcessamento() {
        val linhas = timings().reportLines(2779.072)
        //item 13: durações no formato do Windows (format_duration), não "99.4s".
        assertTrue(linhas.any { it == "Tempo total (clique -> fim): 1min 39s" })
        assertTrue(
            linhas.any {
                it.contains("preparação local") && it.contains("10.4s") &&
                    it.contains("1 arquivo") && it.contains("1º arquivo pronto em 10.6s")
            }
        )
        assertTrue(linhas.any { it.contains("janela de envio + servidor") && it.contains("1min 29s") })
        assertTrue(
            linhas.any {
                it.contains("processamento no servidor") && it.contains("2min 11s") && it.contains("1 arquivo")
            }
        )
        // Eficiências no formato do bloco final do Windows: uma casa + período.
        assertTrue(linhas.any { it == "Eficiência geral: 28.0x (1min 39s)" })
        assertTrue(linhas.any { it == "Eficiência do servidor: 31.3x (1min 29s)" })
        assertTrue(linhas.any { it == "Eficiência da GPU: 21.3x (2min 11s)" })
    }

    @Test
    fun casoDeTresArquivos_somaPreparacaoEProcessamento() {
        val tres = timings(
            totalMs = 276_600,
            firstRequestMs = 2_300,
            preparationMs = 20_400,
            preparedFiles = 3,
            uploadMs = 96_300,
            serverWindowMs = 274_300,
            serverProcessingMs = 178_800,
            serverProcessingFiles = 3,
            serverAudioMs = 8_337_210
        )
        val linhas = tres.reportLines(8337.2)
        assertTrue(linhas.any { it.contains("20.4s somando 3 arquivo(s)") })
        assertTrue(linhas.any { it.contains("envio pela rede (upload dos arquivos): 1min 36s") })
        assertTrue(linhas.any { it.contains("processamento no servidor") && it.contains("2min 59s") && it.contains("3 arquivo") })
        assertEquals(30.14, tres.generalEfficiency(8337.2), 0.01)
    }

    @Test
    fun acumulador_medeOEnvioDoPrimeiroEnvioAoUltimoByte() {
        val acumulador = MutableTranscriptionRunTimings()
        acumulador.recordRequestStarted(5_000)
        acumulador.recordRequestStarted(6_000)   // 2ª requisição em paralelo
        acumulador.recordUploadWritten(12_000)
        acumulador.recordUploadWritten(9_000)    // fora de ordem: vale o MAIOR
        val snap = acumulador.snapshot(totalMs = 20_000, firstRequestMs = 4_000, serverWindowMs = 15_000)
        assertEquals(7_000L, snap.uploadMs)
    }

    @Test
    fun acumulador_semMedicaoDeEnvio_naoInventa() {
        val acumulador = MutableTranscriptionRunTimings()
        acumulador.recordRequestStarted(5_000)
        val snap = acumulador.snapshot(totalMs = 20_000, firstRequestMs = 4_000, serverWindowMs = 15_000)
        assertNull(snap.uploadMs)
    }

    @Test
    fun acumulador_somaPreparacaoETemposDoServidorDeThreadsParalelas() {
        val acumulador = MutableTranscriptionRunTimings()
        val threads = (1..3).map {
            Thread {
                acumulador.recordPreparation(1_000)
                acumulador.recordServerTiming(SttResponseParsers.ServerTiming(59.61, 2779.07, 1))
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val snap = acumulador.snapshot(totalMs = 276_600, firstRequestMs = 2_300, serverWindowMs = 274_300)
        assertEquals(3_000L, snap.preparationMs)
        assertEquals(3, snap.preparedFiles)
        assertEquals(178_830L, snap.serverProcessingMs)
        assertEquals(3, snap.serverProcessingFiles)
        assertEquals(8_337_210L, snap.serverAudioMs)
    }

    @Test
    fun acumulador_semRegistros_naoInventaTempos() {
        val snap = MutableTranscriptionRunTimings().snapshot(totalMs = 10, firstRequestMs = null, serverWindowMs = 0)
        assertEquals(0L, snap.preparationMs)
        assertEquals(0, snap.preparedFiles)
        assertNull(snap.serverProcessingMs)
        assertNull(snap.serverAudioMs)
        assertNull(snap.uploadMs)
    }
}

/**
 * Item 13 — estatísticas do fim do trabalho iguais às do SIG Windows.
 * Vetores derivados da ESPECIFICAÇÃO do Windows (`log_formatting.py` e seus
 * testes `test_batch_totals.py`/`test_server_progress.py`), não da fórmula
 * deste arquivo: se voltar um formato "99.4s"/"%.2fx", estes testes quebram.
 */
class BatchStatsFormatTest {

    @Test
    fun duracao_segueFormatDurationDoWindows() {
        assertEquals("59.7s", BatchStatsFormat.duration(59.658))
        assertEquals("45.0s", BatchStatsFormat.duration(45.0))
        assertEquals("0.0s", BatchStatsFormat.duration(0.0))
        assertEquals("0.0s", BatchStatsFormat.duration(-3.0))
        assertEquals("1min 32s", BatchStatsFormat.duration(92.0))
        assertEquals("1min 0s", BatchStatsFormat.duration(60.2))
        assertEquals("1h 1min", BatchStatsFormat.duration(3661.0))
        assertEquals("1min 39s", BatchStatsFormat.durationMs(99_400))
    }

    @Test
    fun audioTotal_segueFormatAudioTotalDoWindows() {
        assertEquals("1h27m12s", BatchStatsFormat.audioTotal(5232.0))
        assertEquals("1h00m00s", BatchStatsFormat.audioTotal(3600.0))
        assertEquals("1m30s", BatchStatsFormat.audioTotal(90.0))
        assertEquals("45s", BatchStatsFormat.audioTotal(45.0))
        assertEquals("0s", BatchStatsFormat.audioTotal(0.0))
        assertEquals("59m59s", BatchStatsFormat.audioTotal(3599.0))
        // Trunca os decimais (int() no Windows), não arredonda.
        assertEquals("46m19s", BatchStatsFormat.audioTotal(2779.072))
    }

    @Test
    fun tamanhoTotal_segueFormatTotalSizeDoWindows() {
        assertEquals("325 MB", BatchStatsFormat.totalSize(340_787_200L))
        assertEquals("1.4 MB", BatchStatsFormat.totalSize(1_500_000L))
        assertEquals("4 KB", BatchStatsFormat.totalSize(4096L))
        assertEquals("512 B", BatchStatsFormat.totalSize(512L))
        assertEquals("0 B", BatchStatsFormat.totalSize(0L))
    }

    @Test
    fun linhaDeEficiencia_segueFormatEfficiencyLineDoWindows() {
        assertEquals(
            "Eficiência geral: 30.2x (1min 32s)",
            BatchStatsFormat.efficiencyLine("Eficiência geral", 30.24, 92.0)
        )
        assertEquals(
            "Eficiência do servidor: 46.2x (1min 0s)",
            BatchStatsFormat.efficiencyLine("Eficiência do servidor", 46.16, 60.2)
        )
        assertEquals(
            "Eficiência da GPU: 46.6x (59.7s)",
            BatchStatsFormat.efficiencyLine("Eficiência da GPU", 46.58, 59.658)
        )
        assertEquals(
            "Eficiência geral: 30.2x",
            BatchStatsFormat.efficiencyLine("Eficiência geral", 30.24)
        )
        assertEquals(
            "Eficiência da GPU: 0.0x",
            BatchStatsFormat.efficiencyLine("Eficiência da GPU", 0.0)
        )
    }

    @Test
    fun totais_mostramAntesEDepoisDoVad() {
        val linhas = BatchStatsFormat.totalsLines(
            fileCount = 2, audioSeconds = 600.0, sentBytes = 4096L, audioBeforeVadSeconds = 735.0
        )
        assertEquals(
            listOf(
                "==========",
                "Total de arquivos: 2",
                "Total áudio: 12m15s (VAD -> 10m00s)",
                "Tamanho total: 4 KB"
            ),
            linhas
        )
        // Sem redução real (antes <= depois), a seta não sai.
        val semReducao = BatchStatsFormat.totalsLines(
            fileCount = 1, audioSeconds = 600.0, sentBytes = 4096L, audioBeforeVadSeconds = 600.0
        )
        assertEquals("Total áudio: 10m00s", semReducao[2])
    }

    @Test
    fun blocoFinal_comAsTresEficiencias() {
        // Exemplo do docstring de `_report_batch_summary` no Windows.
        val bloco = BatchStatsFormat.summaryBlockLines(
            fileCount = 1,
            audioSeconds = 2779.072,
            sentBytes = 340_787_200L,
            elapsedMs = 92_000,
            serverWindowMs = 60_200,
            serverProcessingMs = 59_658
        )
        assertEquals(
            listOf(
                "==========",
                "Total de arquivos: 1",
                "Total áudio: 46m19s",
                "Tamanho total: 325 MB",
                "Eficiência geral: 30.2x (1min 32s)",
                "Eficiência do servidor: 46.2x (1min 0s)",
                "Eficiência da GPU: 46.6x (59.7s)",
                "=========="
            ),
            bloco
        )
    }

    @Test
    fun blocoFinal_semTemposDoServidor_soTemAEficienciaGeral() {
        val bloco = BatchStatsFormat.summaryBlockLines(
            fileCount = 2, audioSeconds = 3.0, sentBytes = 4096L, elapsedMs = 2000
        )
        assertEquals(
            listOf(
                "==========",
                "Total de arquivos: 2",
                "Total áudio: 3s",
                "Tamanho total: 4 KB",
                "Eficiência geral: 1.5x (2.0s)",
                "=========="
            ),
            bloco
        )
    }

    @Test
    fun vaziaDetectada_formataMantidoSobreTotal() {
        assertEquals("600.0s / 735.0s (82%)", BatchStatsFormat.vadSpeechText(600_000, 735_000))
        assertNull(BatchStatsFormat.vadSpeechText(600_000, 0))
    }
}
