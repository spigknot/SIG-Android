package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-1 §4.1 — a trava nasceu desligada em produção; a INT-4B §4 a ligou.
 * INT-5 §4: a migração das preferências antigas do Whisper passou a rodar na
 * abertura do app, **só** pelo `WhisperPrefsMigrationRunner` (uma vez, com
 * versão própria); nenhum outro arquivo chama a migração nem grava as chaves
 * novas do Whisper fora de `LocalAsrSettings`. A lista base não muda.
 */
class WhisperInt1TravaTest {

    private val src: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private val mainDir = File(src, "java/br/gov/sp/pcsp/launcher")

    private fun fontes(): List<File> =
        mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun producaoNaoLigaATravaEMigracaoFicaSoNoRunnerDaAbertura() {
        val catalog = File(mainDir, "LocalAsrCatalog.kt").readText()
        assertTrue(
            "constante única ligada na INT-4B §4",
            catalog.contains("const val WHISPER_PRODUCT_ENABLED: Boolean = true"),
        )
        val fontes = fontes()
        for (file in fontes) {
            val text = file.readText()
            val codigo = text.lines().filterNot {
                val t = it.trimStart()
                t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")
            }
            assertFalse(
                "${file.name} liga a trava por parâmetro em produção",
                codigo.any { it.contains("includeWhisper = true") || it.contains("whisperEnabled = true") },
            )
            if (file.name != "WhisperPrefsMigration.kt" && file.name != "WhisperPrefsMigrationRunner.kt") {
                assertFalse(
                    "${file.name} chama a migração pura fora do runner da abertura (INT-5 §4)",
                    codigo.any {
                        it.contains("WhisperPrefsMigrator.migrate(") ||
                            it.contains("WhisperPrefsMigrator.plan(")
                    },
                )
            }
            if (file.name != "LocalAsrSettings.kt") {
                assertFalse(
                    "${file.name} grava preferência nova do Whisper",
                    codigo.any { it.contains("setWhisperRoute(") || it.contains("setWhisperEmulated(") },
                )
            }
        }
        // Os únicos IDs novos em listas de produção são atrás de default false.
        val remote = File(mainDir, "RemoteSttActivity.kt").readText()
            .lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
        assertFalse(remote.any { it.contains("WHISPER_") })
    }

    @Test
    fun defaultDasListasEhBaseMaisWhisperComATravaLigada() {
        // OFFLINE_IDS/ONLINE_IDS continuam a matriz base (valores do commit
        // 3fec7676e); a lista padrão (trava ligada) soma os 8 IDs do Whisper.
        assertEquals(
            listOf(
                "local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela",
                "local.parakeet-ptbr-30s",
            ),
            LocalAsrCatalog.OFFLINE_IDS,
        )
        assertEquals(
            listOf("local.n320", "local.n560", "local.n1120"),
            LocalAsrCatalog.ONLINE_IDS,
        )
        assertEquals(
            LocalAsrCatalog.OFFLINE_IDS + LocalAsrCatalog.WHISPER_OFFLINE_IDS,
            LocalAsrCatalog.offlineIds(),
        )
        assertEquals(
            LocalAsrCatalog.ONLINE_IDS + LocalAsrCatalog.WHISPER_ONLINE_IDS,
            LocalAsrCatalog.onlineIds(),
        )
    }
}
