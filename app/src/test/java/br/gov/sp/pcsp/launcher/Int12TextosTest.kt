package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveInflightReceipt
import br.gov.sp.pcsp.launcher.livestream.LiveStopReceipt
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import br.gov.sp.pcsp.launcher.livestream.StreamState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-12 §2/§3/§4 — testes de contrato dos últimos textos do Whisper:
 * o número errado sai dos avisos, todo parcial visível passa a falar em
 * linguagem simples e a frase do botão "Refinar gravação" só aparece onde o
 * botão é oferecido. A marcação de parcial e o detalhe técnico não mudam.
 */
class Int12TextosTest {

    private val faltouTexto =
        "Transcrição incompleta: faltam trechos do que foi falado."
    private val naoConfirmadas =
        "Transcrição concluída, mas alguns trechos não foram confirmados. Confira o texto."
    private val desconhecido = "Transcrição incompleta. Confira o texto."
    private val fraseRefinar =
        "Toque em Refinar gravação para transcrever o áudio inteiro de novo."

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun fonte(nome: String): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$nome").readText(Charsets.UTF_8)

    private fun avisoParcial(mensagem: String): String {
        val outcome = TranscriptionOutcome.partial("texto ate aqui").copy(message = mensagem)
        val saved = WhisperRedLivePolicy.fromFinal(outcome, "texto ate aqui")
        assertNotNull("o parcial precisa continuar gerando aviso", saved)
        return saved!!.warning
    }

    @Test
    fun tirarNumeroErradoDevolveTinySemLinhaPropriaEMantemOBase() {
        assertNull(
            "Tiny × whisper.cpp fica só com o aviso do modelo",
            WhisperModelWarnings.routeWarning(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, true),
        )
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, false))
        assertEquals(WhisperModelWarnings.TINY, WhisperModelWarnings.card(WhisperLocalModel.TINY, true))

        val admissaoTiny = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.TINY, PreviewBlockRoute.WHISPER_CPP,
        )
        val ajudaTiny = StreamingEmuladoHelp.text(admissaoTiny)
        assertFalse("a ajuda do Tiny não pode mais dizer 11 s: $ajudaTiny", ajudaTiny.contains("11 s"))
        assertFalse(
            "CPP_BLOCK_ONLY_TEXT não pode mais trazer o primeiro texto/maior intervalo errados",
            StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT.contains("11 s"),
        )
        assertTrue("mantém os 3 s depois de Parar", ajudaTiny.contains("cerca de 3 s"))
        assertTrue("mantém os ~30 erros/100 palavras", ajudaTiny.contains("cerca de 30 erros a cada 100 palavras"))

        // Os números do Base são os da INT-6D e não mudam.
        val admissaoBase = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP,
        )
        val ajudaBase = StreamingEmuladoHelp.text(admissaoBase)
        assertTrue(ajudaBase.contains("16,0 e 16,9 s"))
        assertTrue(ajudaBase.contains("16,3 e 16,9 s"))
        assertTrue(ajudaBase.contains("6,2 e 6,9 s"))
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP, true))
        assertFalse("o aviso do Base não pode ter 11 s", WhisperModelWarnings.routeWarning(
            WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP, true,
        )!!.contains("11 s"))

        // Nenhum aviso visível do Whisper herda o número errado.
        for (model in WhisperLocalModel.entries) {
            for (npu in listOf(true, false)) {
                assertFalse(WhisperModelWarnings.card(model, npu).contains("11 s"))
                for (route in PreviewBlockRoute.entries) {
                    WhisperModelWarnings.routeWarning(model, route, npu)?.let {
                        assertFalse("$model×$route não pode dizer 11 s: $it", it.contains("11 s"))
                    }
                }
            }
        }
    }

    @Test
    fun faltouTextoMostraAFraseCertaEmCadaGatilho() {
        val casos = listOf(
            // A composição exata que apareceu na tela do Small × CPU (INT-11).
            "parcial: 116 palavra(s) forçada(s) sem confirmação, " +
                "275 palavra(s) descartada(s) sem confirmação, teto separou 116 palavra(s)",
            "parcial: 70 palavra(s) descartada(s) sem confirmação",
            "parcial: 6 palavra(s) forçada(s) sem confirmação, teto separou 6 palavra(s), " +
                "lacuna de cobertura (2)",
            "lacuna de cobertura (2)",
            "áudio perdido (4000 amostra(s))",
            "fala perdida entre 10 e 20 s",
            "cauda não confirmada no fechamento (3)",
            "lacuna 10000-40000 ms",
        )
        for (detalhe in casos) {
            assertEquals("detalhe: $detalhe", faltouTexto, avisoParcial(detalhe))
        }
    }

    @Test
    fun soNaoConfirmadasSemDescarteMostraAFraseCerta() {
        val casos = listOf(
            "parcial: 6 palavra(s) forçada(s) sem confirmação, teto separou 6 palavra(s)",
            "parcial: 3 palavra(s) forçada(s) sem confirmação",
            "laço retido (4)",
            "presença sem token (2)",
            "texto refeito entrou sem confirmação",
        )
        for (detalhe in casos) {
            assertEquals("detalhe: $detalhe", naoConfirmadas, avisoParcial(detalhe))
        }
    }

    @Test
    fun motivoDesconhecidoMostraAFraseCerta() {
        for (detalhe in listOf("", "resultado parcial sem detalhe do contrato", "motivo não reconhecido")) {
            assertEquals("detalhe: '$detalhe'", desconhecido, avisoParcial(detalhe))
        }
    }

    @Test
    fun nenhumaFraseVisivelDeParcialTemTermosInternos() {
        val termos = listOf(
            "forçada", "forçadas", "descartada", "descartadas", "teto", "laço",
            "presença sem token", "parcial: parcial",
        )
        val detalhes = listOf(
            "parcial: 116 palavra(s) forçada(s) sem confirmação, " +
                "275 palavra(s) descartada(s) sem confirmação, teto separou 116 palavra(s)",
            "parcial: 6 palavra(s) forçada(s) sem confirmação, teto separou 6 palavra(s)",
            "lacuna de cobertura (2)",
            "áudio perdido (4000 amostra(s))",
            "cauda não confirmada no fechamento (3)",
            "laço retido (4)",
            "presença sem token (2)",
            "",
        )
        for (detalhe in detalhes) {
            val aviso = avisoParcial(detalhe)
            for (termo in termos) {
                assertFalse(
                    "parcial visível não pode conter '$termo': $aviso",
                    aviso.contains(termo, ignoreCase = true),
                )
            }
            assertFalse("não pode repetir parcial: parcial", aviso.contains("parcial: parcial"))
        }
    }

    @Test
    fun reciboMantemOsContadoresTecnicos() {
        val base = LiveStopReceipt.of(
            StreamState(), clickToTerminalS = 0.0, finalPass = null,
            inflight = LiveInflightReceipt.absent(), coverageGaps = 2,
        )
        val rec = base.copy(
            terminal = JobTerminalState.PARTIAL,
            committedWords = 100,
            forcedWords = 116,
            unresolvedDropped = 275,
            loopHeld = 4,
            presenceHeld = 5,
            ceilingSeparated = 116,
            coverageGap = 2,
            lostSamples = 4000,
            closureTail = 3,
        )
        val tecnico = WhisperLiveDirectReason.parcial(rec)
        assertTrue(tecnico.contains("parcial:"))
        assertTrue(tecnico.contains("116 palavra(s) forçada(s) sem confirmação"))
        assertTrue(tecnico.contains("275 palavra(s) descartada(s) sem confirmação"))
        assertTrue(tecnico.contains("laço retido (4)"))
        assertTrue(tecnico.contains("presença sem token (5)"))
        assertTrue(tecnico.contains("teto separou 116 palavra(s)"))
        assertTrue(tecnico.contains("lacuna de cobertura (2)"))
        assertTrue(tecnico.contains("áudio perdido (4000 amostra(s))"))
        assertTrue(tecnico.contains("cauda não confirmada no fechamento (3)"))
        assertTrue("SUCCESS continua sem motivo técnico",
            WhisperLiveDirectReason.parcial(rec.copy(terminal = JobTerminalState.SUCCESS)).isBlank())
    }

    @Test
    fun avisoDaRotaSmallCpuTrocaOsNumerosSemMudarODeMaisRotas() {
        val comNpu = WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU, true)!!
        val semNpu = WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU, false)!!
        for (texto in listOf(comNpu, semNpu)) {
            assertFalse("o aviso não pode mais dizer 275 palavras descartadas: $texto",
                texto.contains("275 palavras descartadas"))
            assertTrue("o aviso troca pelo número relativo: $texto",
                texto.contains("faltaram cerca de 4 em cada 10 palavras"))
        }
        assertTrue(comNpu.contains("prefira a NPU"))
        assertFalse(semNpu.contains("prefira a NPU"))
        // Nada de 11 s nem de 275 descartadas em qualquer aviso de rota visível.
        for (model in WhisperLocalModel.entries) {
            for (route in PreviewBlockRoute.entries) {
                for (npu in listOf(true, false)) {
                    val aviso = WhisperModelWarnings.routeWarning(model, route, npu) ?: continue
                    assertFalse(aviso.contains("275 palavras descartadas"))
                    assertFalse(aviso.contains("11 s"))
                }
            }
        }
    }

    @Test
    fun umaUnicaRegraProduzOTextoVisivelDeParcialNoWhisper() {
        val raiz = File(mainSrc, "java/br/gov/sp/pcsp/launcher")
        val comPrefixo = raiz.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty()
            .filter { it.readText(Charsets.UTF_8).contains("\"Transcrição parcial") }
            .map { it.name }
        assertEquals(
            "o prefixo visível de parcial deve morar só no seam único (WhisperPartialText)",
            listOf("WhisperPartialText.kt"), comPrefixo.sorted(),
        )
        val seam = fonte("WhisperPartialText.kt")
        for (frase in listOf(faltouTexto, naoConfirmadas, desconhecido, fraseRefinar)) {
            assertTrue("o seam precisa conter a frase: $frase", seam.contains(frase))
        }
    }

    @Test
    fun fraseDoRefinarSoApareceQuandoOBotaoEOferecido() {
        val parcial = TranscriptionOutcome.partial("texto ate aqui")
            .copy(message = "275 palavra(s) descartada(s) sem confirmação")
        val semBotao = WhisperRedLivePolicy.fromFinal(parcial, "texto ate aqui")!!.warning
        assertEquals(faltouTexto, semBotao)
        assertFalse("não cita o botão onde ele não é oferecido: $semBotao", semBotao.contains("Refinar gravação"))
        val comBotao = WhisperRedLivePolicy.fromFinal(parcial, "texto ate aqui", ofereceRefinar = true)!!.warning
        assertEquals("$faltouTexto $fraseRefinar", comBotao)

        val semBotaoRetry = WhisperRedCpuRetry.decide("texto anterior", parcial)
        assertFalse("retry sem botão não cita Refinar gravação", semBotaoRetry.status.contains("Refinar gravação"))
        val comBotaoRetry = WhisperRedCpuRetry.decide("texto anterior", parcial, ofereceRefinar = true)
        assertTrue("retry com botão orienta Refinar gravação: ${comBotaoRetry.status}",
            comBotaoRetry.status.contains(fraseRefinar))
        assertTrue(comBotaoRetry.status.contains(faltouTexto))
        assertTrue(comBotaoRetry.status.contains("Texto anterior preservado."))

        val causaSemBotao = WhisperFailurePolicy.partialStatus("transcricao", "npu caiu no meio")
        assertFalse(causaSemBotao.contains("Refinar gravação"))
        val causaComBotao = WhisperFailurePolicy.partialStatus(
            "transcricao", "npu caiu no meio", ofereceRefinar = true,
        )
        assertTrue(causaComBotao.contains(fraseRefinar))
    }

    @Test
    fun falhaDoMotorMantemACausaSemTermosInternos() {
        assertEquals(
            "npu caiu no meio",
            "Transcrição parcial: npu caiu no meio",
            WhisperFailurePolicy.partialStatus("transcricao", "npu caiu no meio"),
        )
        val causaTecnica = WhisperFailurePolicy.partialStatus(
            "transcricao",
            "parcial: 6 palavra(s) forçada(s) sem confirmação, teto separou 6 palavra(s)",
        )
        for (termo in listOf("forçada", "teto", "parcial: parcial", "palavra(s)")) {
            assertFalse("a falha não pode vazar '$termo': $causaTecnica", causaTecnica.contains(termo))
        }
        assertEquals(
            "a falha ainda diz a causa em linguagem pública",
            "Transcrição parcial: falha na transcrição local",
            causaTecnica,
        )
        assertEquals(
            "Transcrição parcial: falha desconhecida",
            WhisperFailurePolicy.partialStatus("", ""),
        )
        val excecao = WhisperFailurePolicy.partialStatus(
            "transcricao", "java.lang.IllegalStateException: memoria acabou",
        )
        assertFalse("o nome da classe não vai para a tela: $excecao", excecao.contains("IllegalStateException"))
        assertTrue("mas a causa continua visível: $excecao", excecao.contains("memoria acabou"))
    }

    @Test
    fun parcialComPhaseDeFalhaDoMotorMostraACausaOuACategoriaCertas() {
        val falha = TranscriptionOutcome.partial("texto ate aqui")
            .copy(phase = "npu", message = "npu: npu caiu no meio")
        assertEquals(
            "Transcrição parcial: npu caiu no meio",
            WhisperPartialText.paraOutcome(falha),
        )
        val comBotao = WhisperPartialText.paraOutcome(falha, ofereceRefinar = true)
        assertEquals("Transcrição parcial: npu caiu no meio $fraseRefinar", comBotao)

        // Um detalhe contável (lacuna) continua sendo "faltou texto", mesmo
        // que o outcome traga um phase de rota.
        val lacuna = TranscriptionOutcome.partial("texto ate aqui")
            .copy(phase = "npu", message = "lacuna 1000-2000 ms")
        assertEquals(faltouTexto, WhisperPartialText.paraOutcome(lacuna))

        // O mesmo caminho de decisão do "Refazer na CPU" não vaza a lacuna.
        val retry = WhisperRedCpuRetry.decide("texto anterior", lacuna)
        assertFalse(retry.status.contains("lacuna 1000-2000 ms"))
        assertTrue(retry.status.contains(faltouTexto))
    }
}
