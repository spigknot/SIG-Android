package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-6A §4.3 — o seletor de threads do Whisper valia só no ORT: os caminhos
 * whisper.cpp (arquivo e ao vivo) chamavam o controller sem `threadsForJob` e
 * o nativo aplicava a política dele, ignorando o valor aplicado pela tela.
 */
class Int6AThreadsTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun src(name: String): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$name").readText()

    @Test
    fun threadsDoSeletorChegamAoDecodeWhisperCpp() {
        val native = src("WhisperProductNative.kt")
        assertTrue("o decode ao vivo do cpp congela as threads do seletor no controller",
            native.contains("controller.threadsForJob = { threads }"))
        val live = src("WhisperLiveSession.kt")
        assertTrue("o decoder cpp do ao vivo recebe as threads do seletor",
            live.contains("threads = threads,"))
        val engine = src("WhisperOfflineEngine.kt")
        assertTrue("o arquivo cpp congela as threads do seletor no controller",
            engine.contains("controller.threadsForJob = { threads }"))
        assertTrue("open repassa threads para o caminho cpp",
            engine.contains("openCpp(app, model, language, cancelled, threads)"))
        assertTrue("o relatório do arquivo cpp declara as threads usadas",
            engine.contains("\"threads\" to threads"))
    }
}
