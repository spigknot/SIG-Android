package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-4A §3/§5 — provas de regressão da tela de modelos/rotas do Whisper e
 * da reserva de uso. São verificações estruturais dos pontos que os mutantes
 * do §5.3 atacam (trocar a rota escolhida ao instalar, apagar sem reservar,
 * instalar ORT trocando o `active` da página antiga).
 */
class Int4ATelaSourceTest {

    private fun source(name: String): String {
        val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        return File(root, "java/br/gov/sp/pcsp/launcher/$name").readText(Charsets.UTF_8)
    }

    @Test
    fun cartaoWhisperUsaTravaDeRuntimeEDetalhe() {
        val card = source("LocalAsrModelsActivity.kt")
        assertTrue(
            "cards() deve consultar LocalAsrCatalog.runtimeEnabled(packageName)",
            card.contains("LocalAsrCatalog.runtimeEnabled(packageName)"),
        )
        assertTrue("o cartão do Whisper abre o detalhe", card.contains("WhisperLocalModelActivity::class.java"))
        assertTrue("o botão do cartão Whisper é Rotas, não Threads", card.contains("threadsButton.text = \"Rotas\""))
        assertTrue(
            "estado do Whisper vem de WhisperLocalRouteFacts",
            card.contains("WhisperLocalRouteFacts.collect(this)") || card.contains("WhisperLocalRouteFacts"),
        )
    }

    @Test
    fun instalacaoOrtNaoTrocaActiveDaPaginaAntiga() {
        val glue = source("WhisperLocalAndroid.kt")
        assertTrue(
            "instalação ORT preserva o ponteiro active da página antiga",
            glue.contains("WhisperOrtPackageInstaller.installPreservandoAtivo("),
        )
        assertFalse(
            "não usa o install comum, que publica active",
            glue.contains("WhisperOrtPackageInstaller.install("),
        )
        val installer = source("WhisperOrtPackageInstaller.kt")
        assertTrue("installPreservandoAtivo existe no instalador", installer.contains("fun installPreservandoAtivo("))
        assertTrue("versões do modelo saem por versoesDoModelo", installer.contains("fun versoesDoModelo("))
    }

    @Test
    fun remocaoReservaAntesDeApagarEUsaRemoverVersao() {
        val tela = source("WhisperLocalModelActivity.kt")
        assertTrue(
            "a remoção reserva o uso antes de apagar: LocalAsrOperations.tryReserve",
            tela.contains("LocalAsrOperations.tryReserve()"),
        )
        assertTrue("o diálogo avisa os dois microfones", tela.contains("plan.warning"))
        assertTrue("lista o que sai, o que fica e o porquê", tela.contains("plan.keptReasons"))
        assertTrue("a remoção usa o executor", tela.contains("WhisperLocalAndroid.remove(app, plan)"))
        assertTrue("depois da remoção poda o lote", tela.contains("LocalAsrSettings.pruneBatch"))
        val glue = source("WhisperLocalAndroid.kt")
        assertTrue("ORT é removido por removerVersao", glue.contains("WhisperOrtPackageInstaller.removerVersao"))
        assertFalse(
            "nativos nunca entram como removíveis (sem apagar pasta de nativos)",
            glue.contains("native-dependencies") || glue.contains("NativeDependencyManager.delete"),
        )
    }

    @Test
    fun instalarNaoTrocaARotaEscolhida() {
        val tela = source("WhisperLocalModelActivity.kt")
        val before = tela.substringBefore("private fun startInstall")
        val after = tela.substringAfter("private fun startInstall").substringBefore("private fun confirmRemoval")
        assertTrue("Usar esta rota grava a escolha", before.contains("LocalAsrSettings.selectWhisperRoute(model, route.id)"))
        assertFalse(
            "a instalação nunca chama setWhisperRoute",
            after.contains("setWhisperRoute"),
        )
        assertTrue("a tela recusa instalação concorrente", tela.contains("already") || tela.contains("stateOf(packageKey) == \"INSTALLING\""))
    }

    @Test
    fun remocaoDoModeloTambemApagaPacoteCorrompido() {
        // Um pacote corrompido ocupa espaço: precisa aparecer no plano de
        // remoção (o plano de instalação é quem reaproveita o íntegro).
        val facts = WhisperRouteFacts(
            abi = "x86_64", sdkInt = 35, socModel = null, socManufacturer = null,
            packageStates = mapOf(
                "native" to WhisperPackageState.PRESENTE,
                "silero" to WhisperPackageState.PRESENTE,
                "ggml:tiny" to WhisperPackageState.CORROMPIDO,
            ),
        )
        val packageFacts = mapOf(
            "native" to WhisperPackageFact(WhisperPackageState.PRESENTE, 56L),
            "silero" to WhisperPackageFact(WhisperPackageState.PRESENTE, 0L),
            "ggml:tiny" to WhisperPackageFact(WhisperPackageState.CORROMPIDO, 70L),
        )
        val plan = WhisperRemovalPlanner.plan(
            WhisperLocalModel.TINY,
            br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.WHISPER_CPP,
            facts,
            packageFacts,
        )
        assertTrue("pacote corrompido tem de poder ser removido: ${plan.reason}", plan.allowed)
        assertEquals(listOf("ggml:tiny"), plan.removed.map { it.id })
        assertTrue("nativos e Silero continuam", plan.kept.map { it.id }.containsAll(listOf("native", "silero")))
        assertEquals(70L, plan.freedBytes)
    }

    @Test
    fun reservaDeUsoRecusaSemEsperaESoltaAoFechar() {
        val primeira = LocalAsrOperations.tryReserve()
        assertNotNull("primeira reserva deve ser obtida", primeira)
        try {
            assertNull("com transcrição em andamento, a reserva é recusada sem esperar", LocalAsrOperations.tryReserve())
        } finally {
            primeira?.close()
        }
        val segunda = LocalAsrOperations.tryReserve()
        assertNotNull("depois de fechar, volta a reservar", segunda)
        segunda?.close()
        val terceira = LocalAsrOperations.tryReserve()
        assertNotNull("nada fica preso", terceira)
        terceira?.close()
    }
}
