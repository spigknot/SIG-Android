package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-4A §2 — correções pedidas pela auditoria:
 * - §2.1 o indicador do Whisper vale só para a sessão dele: qualquer outra
 *   tarefa o limpa;
 * - §2.2 remoção só segura arquivo por rota instalada (nativos/Silero nunca
 *   saem; QAIRT só sai sem rota NPU instalada); nada a liberar ⇒ sem botão;
 * - §2.3 variante D ligada no whisper.cpp e o cancelamento atrasado da prévia
 *   não perde o bloco final (refeito uma vez).
 */
class Int4AParteCorrecoesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun launcherFile(name: String) =
        File(root(), "java/br/gov/sp/pcsp/launcher/$name").readText()

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        return if (j >= 0) rest.substring(0, j) else rest
    }

    // ------------------------------------------------------------ §2.1

    @Test
    fun indicadorSoValeParaSessaoDoWhisper() {
        val src = launcherFile("RemoteSttActivity.kt")
        val render = bodyOf(src, "private fun renderLiveProgress(", "private fun formatRequestElapsed(")
        assertTrue(
            "renderLiveProgress não pode mostrar o indicador do Whisper em qualquer tarefa; " +
                "precisa consultar o dono (WhisperIndicatorOwnership)",
            render.contains("WhisperIndicatorOwnership.visible("),
        )
        val otherTasks = listOf(
            "private fun startMicrophoneRecording(",
            "private fun runWhiteLocalTranscription(",
            "private fun startServerTranscription(",
            "private fun startBatchTranscription(",
            "private fun startLiveMicTranscription(",
            // INT-41: os três caminhos de IA ganharam o portão do aviso antes
            // de qualquer efeito; o trabalho antigo (que limpa o indicador)
            // mora no corpo *AfterReview, só alcançado sem aviso ou depois
            // de "Gerar assim mesmo". O corpo do portão não é tarefa.
            "private fun requestHistoryAfterReview(",
            "private fun requestStatementAfterReview(",
            "private fun detectPartsFromCurrentHistoryAfterReview(",
        )
        for (marker in otherTasks) {
            val body = bodyOf(src, marker, "\n    private fun ")
            assertTrue(
                "$marker precisa limpar o indicador do Whisper ao começar outra tarefa",
                body.contains("beginOtherTaskProgress()"),
            )
        }
    }

    @Test
    fun indicadorPerteceSoAoTrabalhoDoWhisper() {
        assertEquals(
            "outra tarefa limpa o indicador do Whisper",
            null,
            WhisperIndicatorOwnership.afterOtherTaskStarts(WhisperLiveIndicatorState.DONE),
        )
        assertEquals(
            "o render mantém o indicador quando o dono é o Whisper",
            WhisperLiveIndicatorState.DONE,
            WhisperIndicatorOwnership.visible(WhisperLiveIndicatorState.DONE, ownedByWhisper = true),
        )
        assertEquals(
            "o render não mostra indicador do Whisper quando o dono é outra tarefa",
            null,
            WhisperIndicatorOwnership.visible(WhisperLiveIndicatorState.DONE, ownedByWhisper = false),
        )
    }

    // ------------------------------------------------------------ §2.2

    private fun facts(
        abi: String = "arm64-v8a",
        sdkInt: Int = 36,
        model: String? = "SM8550",
        manufacturer: String? = "Qualcomm",
    ): WhisperRouteFacts = WhisperRouteFacts(
        abi = abi, sdkInt = sdkInt, socModel = model, socManufacturer = manufacturer,
    )

    private fun present(
        map: Map<String, Long>,
    ): Map<String, WhisperPackageFact> = map.mapValues { (_, bytes) ->
        WhisperPackageFact(WhisperPackageState.PRESENTE, bytes)
    }

    @Test
    fun remocaoSoContaRotaInstalada() {
        val packageFacts = present(
            mapOf(
                "native" to 100L,
                "silero" to 50L,
                "ort-model:whisper-tiny" to 40L,
            )
        )
        val plano = WhisperRemovalPlanner.plan(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.ORT_CPU,
            facts = facts(),
            packageFacts = packageFacts,
        )
        assertTrue("a rota CPU (Onnx RT) instalada pode ser removida", plano.allowed)
        assertEquals(
            "a NPU não está instalada: o pacote ORT do modelo precisa ser liberado",
            listOf("ort-model:whisper-tiny"),
            plano.removed.map { it.id },
        )
        assertTrue(
            "nativos e Silero nunca saem por aqui",
            plano.kept.map { it.id }.toSet().containsAll(setOf("native", "silero")),
        )
        assertTrue("o pacote ORT libera espaço", plano.freedBytes == 40L)
    }

    @Test
    fun nativosESileroNuncaSaemPorAqui() {
        val packageFacts = present(
            mapOf(
                "native" to 100L,
                "silero" to 50L,
                "ggml:tiny" to 70L,
            )
        )
        val plano = WhisperRemovalPlanner.plan(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.WHISPER_CPP,
            facts = facts(),
            packageFacts = packageFacts,
        )
        assertFalse(
            "nativos e Silero não podem ser removidos por esta tela",
            plano.removed.any { it.id == "native" || it.id == "silero" },
        )
        assertEquals(listOf("ggml:tiny"), plano.removed.map { it.id })
    }

    @Test
    fun remocaoQueNaoLiberaNadaNaoOfereceBotao() {
        // Rota instalada, mas nativos e Silero são compartilhados: nada sai.
        val packageFacts = present(mapOf("native" to 100L, "silero" to 50L))
        val plano = WhisperRemovalPlanner.plan(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.ORT_CPU,
            facts = facts(),
            packageFacts = packageFacts,
        )
        assertTrue("nada instalado pode ser apagado com segurança", plano.removed.isEmpty())
        assertFalse("sem liberar nada, a tela não pode oferecer o botão de remover", plano.allowed)
        assertTrue(
            "o motivo precisa dizer que nada será liberado: ${plano.reason}",
            plano.reason.contains("nada", ignoreCase = true),
        )
    }

    @Test
    fun qairtSoSaiSeNenhumaRotaNpuInstaladaPrecisar() {
        val packageFacts = present(
            mapOf(
                "native" to 100L,
                "silero" to 50L,
                "qairt" to 30L,
            )
        )
        val semNpu = WhisperRemovalPlanner.plan(
            model = WhisperLocalModel.TINY,
            route = null,
            facts = facts(),
            packageFacts = packageFacts,
        )
        assertTrue(
            "sem rota NPU instalada, o QAIRT do modelo pode sair",
            semNpu.removed.any { it.id == "qairt" },
        )
        val outroMotor = WhisperRemovalPlanner.plan(
            model = WhisperLocalModel.TINY,
            route = null,
            facts = facts(),
            packageFacts = packageFacts,
            externalReferences = setOf("qairt"),
        )
        assertTrue(
            "QAIRT usado por outro motor (ou pela página antiga) não sai",
            outroMotor.kept.any { it.id == "qairt" },
        )
        assertFalse(outroMotor.removed.any { it.id == "qairt" })
    }

    // ------------------------------------------------------------ §2.3

    @Test
    fun varianteDLigadaNoWhisperCpp() {
        val src = launcherFile("WhisperLiveSession.kt")
        assertTrue(
            "a sessão do produto precisa repassar blockPreviewOnlyWhenIdle da variante D",
            src.contains("blockPreviewOnlyWhenIdle = plan.blockPreviewOnlyWhenIdle"),
        )
        assertTrue(
            "a sessão do produto precisa repassar preemptPreviewOnBlockClose da variante D",
            src.contains("preemptPreviewOnBlockClose = plan.preemptPreviewOnBlockClose"),
        )
    }

    private class LatePreemptDecoder(
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1),
    ) : WhisperLiveDecoder {
        override val windowRoute = "cpp"
        override val blockRoute = "cpp/arquivo"
        override val conclusionRoute = "cpp/arquivo"

        @Volatile var blockCalls = 0
        @Volatile var lateCancel = false
        @Volatile var lateCancelText = "cancelado pelo pedido atrasado da prévia"

        override fun decodeWindow(
            pcm: ByteArray,
            wsSample: Long,
            weSample: Long,
            cancel: () -> Boolean,
        ): LiveChunkResult {
            entered.countDown()
            release.await(15, TimeUnit.SECONDS)
            return LiveChunkResult.Success("prévia do bloco")
        }

        override fun decodeBlock(
            pcm: ByteArray,
            blockIndex: Int,
            cancel: () -> Boolean,
        ): PreviewBlockDecode {
            blockCalls += 1
            if (cancel()) {
                return PreviewBlockDecode(PreviewBlockDecodeKind.CANCELLED, route = "cpp/arquivo")
            }
            if (lateCancel) {
                lateCancel = false
                return PreviewBlockDecode(
                    PreviewBlockDecodeKind.CANCELLED,
                    route = "cpp/arquivo",
                    error = lateCancelText,
                )
            }
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "bloco $blockIndex")
        }
    }

    private fun speechSamples(frames: Int, amp: Int = 6000, low: Int = 100): ShortArray {
        val out = ShortArray(frames * 320)
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) low else amp
            for (i in 0 until 320) out[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort()
        }
        return out
    }

    private fun silenceSamples(frames: Int): ShortArray = ShortArray(frames * 320)

    private fun feed(session: WhisperLiveSession, samples: ShortArray) {
        var off = 0
        while (off < samples.size) {
            val n = minOf(320, samples.size - off)
            session.offer(samples.copyOfRange(off, off + n))
            off += n
        }
    }

    private fun sessao(
        dec: LatePreemptDecoder,
        preempt: () -> Unit,
    ): Pair<WhisperLiveSession, CopyOnWriteArrayList<String>> {
        val clock = { System.nanoTime() / 1_000_000L }
        val blocos = CopyOnWriteArrayList<String>()
        val dir = temp.newFolder()
        val s = WhisperLiveSession(
            source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(0L, "NAO_MEDIDO"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null, workDir = dir, decoder = dec,
                    previewBlocksMode = true,
                    blockPreviewEnabled = true,
                    blockPreviewOnlyWhenIdle = true,
                    preemptPreviewOnBlockClose = true,
                    hooks = hooks,
                    preemptNative = preempt,
                    event = { _, _, _ -> },
                )
            },
        )
        s.setPreviewSink(object : PreviewSink {
            override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {}
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {
                blocos += text
            }
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {}
        })
        return s to blocos
    }

    @Test(timeout = 90_000)
    fun cancelamentoAtrasadoDaPreviaRefazOBlocoFinalUmaVez() {
        val dec = LatePreemptDecoder()
        val preemptCalls = AtomicInteger(0)
        val (s, blocos) = sessao(dec) {
            preemptCalls.incrementAndGet()
            // O nativo já terminou a prévia quando o pedido chega: o cancelamento
            // fica pendente e é aplicado à transcrição seguinte (bloco final).
            dec.lateCancel = true
        }
        try {
            s.start()
            feed(s, speechSamples(50))
            assertTrue("a prévia não entrou em voo", dec.entered.await(10, TimeUnit.SECONDS))
            // Fecha um bloco enquanto a prévia está em voo: o pedido de interromper
            // sai agora, mas a prévia conclui normalmente (o pedido chega atrasado).
            feed(s, speechSamples(100))
            feed(s, silenceSamples(50))
            val limPreempt = System.nanoTime() + 10_000_000_000L
            while (preemptCalls.get() == 0 && System.nanoTime() < limPreempt) Thread.sleep(10)
            assertTrue("o fecho do bloco não pediu para interromper a prévia", preemptCalls.get() >= 1)
            dec.release.countDown()
            val lim = System.nanoTime() + 15_000_000_000L
            while (blocos.isEmpty() && System.nanoTime() < lim) Thread.sleep(20)
            assertTrue(
                "o bloco final cancelado sem pedido do usuário precisa ser refeito uma vez: $blocos",
                blocos.contains("bloco 0"),
            )
            assertEquals("o bloco foi refeito exatamente uma vez", 2, dec.blockCalls)
        } finally {
            dec.release.countDown()
            s.close()
            s.awaitFinished(10_000L)
        }
    }
}
