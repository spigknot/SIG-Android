package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-5 §2 — correções pequenas da tabela do benchmark e da tela de modelos:
 * 1) uma sugestão só para o Whisper (vale para todas as rotas);
 * 2) "Ver último teste" na tela, sempre que há resultado salvo;
 * 3) no streaming do Whisper a 3ª coluna diz "Bloco de 20 s".
 */
class Int5CorrecoesTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private val resDir: File =
        listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private fun launcherFile(name: String) =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$name")

    // ------------------------------------------------------------- §2.1

    private fun whisperWinner() = LocalAsrRecommendation.Winner(
        routeId = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
        modelId = WhisperLocalModel.TINY.offlineId,
        backend = PreviewBlockRoute.WHISPER_CPP.id,
        threads = 4,
        label = WhisperLocalModel.TINY.offlineId,
    )

    @Test
    fun item1_tabelaDoBenchmarkTemUmaSoSugestaoParaWhisper() {
        val linhas = BenchmarkTableText.suggestionLines(
            winner = whisperWinner(),
            whisperThreads = 4,
            titleFor = { LocalAsrCatalog.titleFor(it) },
        )
        assertEquals("vencedor Whisper tem uma sugestão só: $linhas", 1, linhas.size)
        assertTrue(linhas.single().startsWith("Sugestão Whisper: 4 threads"))
        assertTrue(linhas.single().contains("todas as rotas do Whisper"))
        assertFalse("a linha genérica não pode aparecer junto", linhas.any { it.startsWith("Sugestão:") })

        // INT-6A §2.2 — sem valor seguro não há sugestão do Whisper; a tabela
        // não pode cair nas threads do vencedor.
        val semNumero = BenchmarkTableText.suggestionLines(whisperWinner(), null) { it }
        assertTrue("sem valor seguro não há sugestão: $semNumero", semNumero.isEmpty())
    }

    @Test
    fun item1_outrosModelosMantemASugestaoDeSempre() {
        val vencedor = LocalAsrRecommendation.Winner(
            routeId = LocalAsrCatalog.TAGARELA_ID,
            modelId = LocalAsrCatalog.TAGARELA_ID,
            backend = "cpu",
            threads = 2,
            label = LocalAsrCatalog.TAGARELA_ID,
        )
        val linhas = BenchmarkTableText.suggestionLines(vencedor, 4) { LocalAsrCatalog.titleFor(it) }
        assertEquals(2, linhas.size)
        assertTrue(linhas[0].startsWith("Sugestão: "))
        assertTrue(linhas[0].contains("2 threads"))
        assertTrue(linhas[1].startsWith("Sugestão Whisper: 4 threads"))
        assertEquals(
            listOf(BenchmarkTableText.NO_VALID_MEASUREMENT),
            BenchmarkTableText.suggestionLines(null, null) { it },
        )
    }

    @Test
    fun item1_tabelaUsaOSeamDeSugestao() {
        val activity = launcherFile("LocalAsrModelsActivity.kt").readText()
        assertTrue(activity.contains("BenchmarkTableText.suggestionLines("))
        val seam = launcherFile("BenchmarkTableText.kt").readText()
        assertFalse("seam puro não importa Android", seam.contains("import android."))
    }

    // ------------------------------------------------------------- §2.3

    @Test
    fun item3_colunaDoStreamingDoWhisperDizBlocoDe20s() {
        for (route in PreviewBlockRoute.entries) {
            val key = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, route)
            assertEquals(
                "rota $route do Whisper",
                "Bloco de 20 s",
                BenchmarkTableText.streamingThirdColumn(key),
            )
        }
        assertEquals(
            "os outros modelos não mudam",
            "1º token",
            BenchmarkTableText.streamingThirdColumn(LocalAsrCatalog.N560_ID),
        )
        assertEquals("offline do Whisper não muda", "1º token", BenchmarkTableText.FIRST_TOKEN_COLUMN)
    }

    @Test
    fun item3_tabelaAceitaARotuloEAColunaDizBlocoNoWhisper() {
        val table = launcherFile("AsrPerformanceTable.kt").readText()
        assertTrue(table.contains("fun sectionTitle(title: String, thirdColumn: String"))
        assertTrue(table.contains("line(\"Threads\", \"Velocidade\", thirdColumn, header = true)"))
        val activity = launcherFile("LocalAsrModelsActivity.kt").readText()
        assertTrue(activity.contains("BenchmarkTableText.streamingThirdColumn(routeId)"))
        assertTrue("a seção offline continua com o rótulo padrão", activity.contains("sectionTitle(sectionTitleFor(routeId, dateOrNull(routeId)))"))
    }

    // ------------------------------------------------------------- §2.2

    @Test
    fun item2_verUltimoTesteFicaNaTelaQuandoHaResultado() {
        val layout = File(resDir, "layout/activity_local_asr_models.xml").readText()
        assertTrue("o botão existe na tela", layout.contains("models_last_test"))
        assertTrue("com o texto certo", layout.contains("android:text=\"Ver último teste\""))
        assertTrue(
            "escondido por padrão; aparece quando há resultado",
            layout.contains("android:visibility=\"gone\""),
        )
        val activity = launcherFile("LocalAsrModelsActivity.kt").readText()
        assertTrue("atividade liga o clique ao último teste", activity.contains("showSavedBenchmark()"))
        assertTrue("visibilidade atualizada ao abrir/voltar", activity.contains("updateLastTestButton()"))
        assertTrue("há teste do resultado salvo por categoria", activity.contains("hasSavedBenchmark()"))
        assertFalse(
            "o botão não pode mais ficar só dentro do diálogo de seleção",
            activity.contains("text = \"Ver último teste\""),
        )
        assertTrue(
            "o diálogo de seleção continua sem o botão",
            !activity.contains("selectionDialog"),
        )
    }
}
