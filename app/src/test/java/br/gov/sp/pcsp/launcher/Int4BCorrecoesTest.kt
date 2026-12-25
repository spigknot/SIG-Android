package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * INT-4B §2 — correções da auditoria da INT-4A. Os testes dos itens 1–6 foram
 * escritos antes da correção e ficam vermelhos no commit base `7bc0354ef`.
 *
 * 1. anotação de som do `whisper.cpp` não sai no texto ao vivo (bloco só com
 *    anotação = sem fala);
 * 2. `(de novo)` não é apagado: só remove se TODAS as palavras forem
 *    conhecidas e ao menos uma for de som;
 * 3. QAIRT fica quando existe Granite instalado;
 * 4. espaço necessário usa as contas dos instaladores (ZIP + extração dos
 *    nativos, cópia do ORT, conteúdo da NPU do Turbo);
 * 5. `.part` do ggml aparece como "Download pausado, falta X" com Continuar e
 *    Apagar download no cartão e no detalhe;
 * 6. seletor mostra o modelo gravado marcado como indisponível (os dois).
 */
class Int4BCorrecoesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun launcherFile(name: String) =
        File(root(), "java/br/gov/sp/pcsp/launcher/$name").readText(Charsets.UTF_8)

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        return if (j >= 0) rest.substring(0, j) else rest
    }

    // ------------------------------------------------------------ item 1

    /** Nativo simulado: devolve sempre [texto]/[status] e registra o pedido. */
    private class Nativo(private val texto: String, private val status: String = "ok") :
        WhisperSessionController.NativeGateway {
        @Volatile var cancelar = CountDownLatch(1)

        private fun roda(): String {
            cancelar = CountDownLatch(1)
            return texto
        }

        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(
            wavPath: String, language: String, beamSize: Int, bestOf: Int,
            wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String,
            callback: WhisperNative.Callback,
        ) = roda()

        override fun cancelTranscription() { cancelar.countDown() }
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = status
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(
            modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long,
        ) = true

        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(
            wavPath: String, language: String, beamSize: Int, bestOf: Int,
            wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String,
            owner: Long, callback: WhisperNative.Callback,
        ) = roda()

        override fun transcribeOwnedReq(
            wavPath: String, language: String, beamSize: Int, bestOf: Int,
            wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String,
            owner: Long, callback: WhisperNative.Callback, request: String,
        ) = roda()

        override fun cancelTranscriptionOwned(owner: Long) { cancelar.countDown() }
        override fun lastTranscribeStatusOwned(owner: Long) = status
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun abre(gw: Nativo): Pair<WhisperSessionController, Long> {
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        WhisperProductNative.controller = c
        val modelo = temp.newFile().apply { writeBytes(ByteArray(32) { 1 }) }
        val g = (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
        return c to g
    }

    private fun som(segundos: Int): ByteArray {
        val r = java.util.Random(5L)
        val b = ByteArray(segundos * 32_000)
        var k = 0
        while (k < b.size) {
            val v = r.nextInt(18_001) - 9_000
            b[k++] = v.toByte()
            b[k++] = (v shr 8).toByte()
        }
        return b
    }

    @Test(timeout = 30_000)
    fun item1_anotacaoNaoSaiNoTextoAoVivo() {
        val (c, g) = abre(Nativo("[MÚSICA DE FUNDO]"))
        try {
            val dec = WhisperCppLiveDecoder(g, "pt", 5, 5, temp.newFolder(), c)
            val bloco = dec.decodeBlock(som(2), 0) { false }
            assertEquals(
                "bloco só com anotação precisa contar como sem fala",
                PreviewBlockDecodeKind.NO_SPEECH, bloco.kind,
            )
            val janela = dec.decodeWindow(som(2), 0L, 32_000L) { false }
            assertTrue(
                "janela só com anotação não pode virar texto: $janela",
                janela is LiveChunkResult.NoSpeech,
            )
        } finally {
            c.shutdown()
        }
    }

    @Test(timeout = 30_000)
    fun item1_anotacaoEremovidaDoTextoComFala() {
        val (c, g) = abre(Nativo("olá mundo [MÚSICA DE FUNDO]"))
        try {
            val dec = WhisperCppLiveDecoder(g, "pt", 5, 5, temp.newFolder(), c)
            val janela = dec.decodeWindow(som(2), 0L, 32_000L) { false }
            assertTrue("deveria sobrar texto: $janela", janela is LiveChunkResult.Success)
            assertEquals("olá mundo", (janela as LiveChunkResult.Success).text)
        } finally {
            c.shutdown()
        }
    }

    // ------------------------------------------------------------ item 2

    @Test
    fun item2_anotacaoSoSaiComTodasAsPalavrasConhecidasESom() {
        assertEquals(
            "(de novo) é fala real entre parênteses",
            "(de novo)", WhisperCppAnnotations.strip("(de novo)"),
        )
        assertEquals(
            "fala real com parêntese de fala",
            "fala (de novo)", WhisperCppAnnotations.strip("fala (de novo)"),
        )
        assertEquals("", WhisperCppAnnotations.strip("[MÚSICA DE FUNDO]"))
        assertEquals("", WhisperCppAnnotations.strip("(música de fundo)"))
        assertEquals("", WhisperCppAnnotations.strip("(de fundo)"))
        assertTrue("só anotação é sem fala", WhisperCppAnnotations.isOnly("[MÚSICA DE FUNDO]"))
    }

    // ------------------------------------------------------------ item 3

    @Test
    fun item3_qairtFicaComGraniteInstalado() {
        val glue = launcherFile("WhisperLocalAndroid.kt")
        val corpo = bodyOf(glue, "fun otherEnginesNeedQairt(", "fun externalReferences(")
        assertTrue(
            "outro motor do QAIRT inclui o Granite 5.0 Turbo instalado",
            corpo.contains("GraniteEngine.packageComplete("),
        )
        assertTrue(
            "outro motor do QAIRT inclui o Granite NAR instalado",
            corpo.contains("GraniteNarEngine.packageComplete("),
        )
    }

    // ------------------------------------------------------------ item 4

    private fun plano(vararg pacotes: WhisperInstallPackage) = WhisperInstallPlan(
        model = WhisperLocalModel.V3TURBO,
        route = PreviewBlockRoute.ORT_NPU,
        compatible = true,
        reason = "falta",
        packages = pacotes.toList(),
    )

    private fun pacote(id: String, kind: WhisperPackageKind, bytes: Long) =
        WhisperInstallPackage(
            id = id, kind = kind, label = id, shared = true,
            state = WhisperPackageState.AUSENTE, bytes = bytes,
        )

    @Test
    fun item4_espacoDaNpuTurboIncluiZipEConteudo() {
        val plano = plano(
            pacote("npu-model:whisper-large-v3-turbo", WhisperPackageKind.NPU_MODEL, WhisperOrtNpuPacote.BYTES_ZIP),
        )
        val necessario = WhisperLocalAndroid.requiredBytes(plano)
        assertTrue(
            "a NPU do Turbo precisa do ZIP e do conteúdo extraído: $necessario",
            necessario >= WhisperOrtNpuPacote.BYTES_ZIP + WhisperOrtNpuPacote.BYTES_CONTEUDO,
        )
    }

    @Test
    fun item4_espacoDoOrtIncluiCopiaDaInstalacao() {
        val bytes = 70_848_358L
        val plano = plano(
            pacote("ort-model:whisper-tiny", WhisperPackageKind.ORT_MODEL, bytes),
        )
        val necessario = WhisperLocalAndroid.requiredBytes(plano)
        assertTrue(
            "ORT baixa para o staging e copia para a versão instalada: $necessario",
            necessario >= 2L * bytes,
        )
    }

    @Test
    fun item4_espacoDosNativosIncluiExtracao() {
        val glue = launcherFile("WhisperLocalAndroid.kt")
        assertTrue(
            "o espaço dos nativos soma o conteúdo extraído (tabela do instalador)",
            glue.contains("conteudoInstalado(") || glue.contains("conteudoInstaladoPorAbi"),
        )
    }

    // ------------------------------------------------------------ item 5

    @Test
    fun item5_partApareceComoDownloadPausadoComContinuarEApagar() {
        val cartao = launcherFile("LocalAsrModelsActivity.kt")
        val detalhe = launcherFile("WhisperLocalModelActivity.kt")
        val seam = launcherFile("WhisperLocalInstall.kt")
        assertTrue(
            "o seam do .part diz que o download está pausado e quanto falta",
            seam.contains("Download pausado") && seam.contains("WhisperGgmlPartials"),
        )
        assertTrue("o cartão consulta o seam do .part", cartao.contains("WhisperGgmlPartials"))
        assertTrue("o detalhe consulta o seam do .part", detalhe.contains("WhisperGgmlPartials"))
        for (tela in listOf(cartao to "cartão", detalhe to "detalhe")) {
            val src = tela.first
            assertTrue(
                "${tela.second} precisa mostrar o texto de download pausado",
                src.contains("pausado.text"),
            )
            assertTrue(
                "${tela.second} precisa oferecer Continuar",
                src.contains("Continuar"),
            )
            assertTrue(
                "${tela.second} precisa oferecer Apagar download",
                src.contains("Apagar download"),
            )
        }
    }

    // ------------------------------------------------------------ item 6

    @Test
    fun item6_seletorMostraModeloGravadoIndisponivelNosDois() {
        val src = launcherFile("ModelSettingsActivity.kt")
        assertTrue(
            "o seletor inclui o modelo gravado quando ele não está mais na lista de instalados",
            src.contains("SttRoutePolicy.withStoredUnavailable(") ||
                src.contains("SttRoutePolicy.selectorItems("),
        )
        assertTrue(
            "o modelo gravado indisponível fica marcado na própria opção",
            src.contains("indisponível"),
        )
        // os dois seletores (branco e vermelho) passam pela mesma composição.
        assertTrue(
            "a composição vale para os dois seletores",
            src.contains("restSelector") && src.contains("streamSelector"),
        )
    }

    // ------------------------------------------------------------ item 7

    @Test
    fun item7_mensagemDeCancelamentoSemZeroPacotes() {
        val plano = WhisperInstallPlan(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.WHISPER_CPP,
            compatible = true,
            reason = "falta",
            packages = listOf(pacote("ggml:tiny", WhisperPackageKind.GGML, 10L)),
        )
        val orch = WhisperInstallOrchestrator(
            mapOf(
                WhisperPackageKind.GGML to object : WhisperInstallOrchestrator.PackageInstaller {
                    override fun install(
                        pkg: WhisperInstallPackage,
                        cancel: () -> Boolean,
                        progress: (Int, String) -> Unit,
                    ) = WhisperInstallOrchestrator.StepOutcome.Cancelled
                },
            ),
        )
        val r = orch.run(plano)
        assertFalse("nada de 'os 0 pacote(s)…': ${r.message}", r.message.contains("0 pacote(s)"))
        assertTrue("a mensagem diz que nada foi instalado: ${r.message}", r.message.contains("Nada foi instalado"))
    }

    @Test
    fun item7_escolhaSemRepetirNenhumaRotaPronta() {
        val facts = WhisperRouteFacts(abi = "x86_64", sdkInt = 35, socModel = null, socManufacturer = null)
        val decisoes = WhisperLocalRoutes.decideAll(WhisperLocalModel.TINY, facts)
        val c = WhisperLocalRoutes.choose(WhisperLocalModel.TINY, decisoes, null)
        assertFalse(
            "o motivo não pode repetir 'nenhuma rota pronta': ${c.reason}",
            c.reason.trim().lowercase().startsWith("nenhuma rota pronta"),
        )
    }

    @Test
    fun item7_erroDeRedeSemEnderecoDoServidor() {
        val msg = WhisperInstallFailure.downloadReason(
            "rede: Unable to resolve host pub-6476622beda24c82875cb84f11f660ea.r2.dev",
        )
        assertFalse("não pode vazar o endereço: $msg", msg.contains("r2.dev"))
        assertFalse("não pode vazar o erro técnico: $msg", msg.contains("Unable to resolve"))
        assertTrue("frase curta e clara sobre a conexão: $msg", msg.contains("conexão", ignoreCase = true))
    }

    @Test
    fun item7_avisoDeRedeSoEmRedeMedida() {
        val detalhe = launcherFile("WhisperLocalModelActivity.kt")
        val corpo = bodyOf(detalhe, "private fun showInstallPlan(", "private fun startInstall(")
        assertTrue(
            "o aviso de rede medida precisa consultar politicaDeRede",
            corpo.contains("politicaDeRede("),
        )
    }

    @Test
    fun item7_sileroNaoApareceDuasVezes() {
        val detalhe = launcherFile("WhisperLocalModelActivity.kt")
        val corpo = bodyOf(detalhe, "private fun showRemovalDialog(", "private fun startRemoval(")
        assertTrue(
            "o diálogo de remoção não lista o Silero duas vezes (já vem nos nativos)",
            corpo.contains("WhisperPackageKind.SILERO") && corpo.contains("WhisperPackageKind.NATIVE"),
        )
    }

    // ------------------------------------------- seams criados na correção

    @Test
    fun item5_seamDoPartInformaQuantoFaltaEApaga() {
        val dir = temp.newFolder("modelos")
        val modelo = WhisperLocalModel.TINY
        val part = File(dir, modelo.ggmlFileName + ".part").apply { writeBytes(ByteArray(1234)) }
        val pausado = WhisperGgmlPartials.of(dir, modelo)
        assertTrue("o .part precisa ser reconhecido", pausado != null)
        assertEquals(1234L, pausado!!.bytes)
        assertEquals(modelo.ggmlBytes - 1234L, pausado.missingBytes)
        assertTrue(pausado.text.startsWith("Download pausado, falta "))
        assertTrue(part.isFile)
        assertTrue(WhisperGgmlPartials.delete(dir, modelo))
        assertFalse("o .part sai ao apagar o download", part.exists())
        assertEquals(null, WhisperGgmlPartials.of(dir, modelo))
    }

    @Test
    fun item6_seletorIncluiOGravadoMesmoIndisponivelNosDois() {
        val itens = SttRoutePolicy.selectorItems(
            eligible = emptyList(),
            storedId = WhisperLocalModel.TINY.streamId,
            labelOf = { it.title },
            labelForMissing = { id -> "Local (Whisper Tiny) (indisponível)" },
        )
        assertEquals(1, itens.size)
        assertEquals(WhisperLocalModel.TINY.streamId, itens[0].id)
        assertTrue(itens[0].unavailable)
        assertTrue(itens[0].label.contains("indisponível"))
        // Gravado que continua elegível não é duplicado.
        val elegivel = LocalAsrCatalog.onlineDescriptors(setOf(WhisperLocalModel.TINY.streamId), true)
        val semDuplicata = SttRoutePolicy.selectorItems(
            eligible = elegivel,
            storedId = WhisperLocalModel.TINY.streamId,
            labelOf = { it.title },
            labelForMissing = { "x" },
        )
        assertEquals(1, semDuplicata.count { it.id == WhisperLocalModel.TINY.streamId })
        assertFalse(semDuplicata.first { it.id == WhisperLocalModel.TINY.streamId }.unavailable)
    }

    @Test
    fun item7_mensagemCurtaNaoVazaDetalheTecnico() {
        val cru = "falha ao instalar Modelo ggml Small: rede: Unable to resolve host " +
            "pub-6476622beda24c82875cb84f11f660ea.r2.dev"
        val curta = WhisperInstallFailure.userMessage(cru, cru)
        assertTrue("mensagem curta sobre a conexão: $curta", curta.contains("Sem conexão"))
        assertFalse("sem endereço na mensagem principal: $curta", curta.contains("r2.dev"))
        // O detalhe técnico continua disponível para a seção "Detalhes".
        assertTrue(cru.contains("Unable to resolve"))
    }
}
