package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ADENDOS ASW7D-01/02 — "Streaming emulado": texto do "?", matriz
 * preferência × rota, escolha lembrada (com recriação do objeto), layout do
 * "?" (contentDescription + diálogo) e mutante da persistência.
 */
class StreamingEmuladoTest {

    private val admissaoNpu = PreviewBlockRouteAdmission.decide(
        PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_NPU,
    )
    private val admissaoCpp = PreviewBlockRouteAdmission.decide(
        PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP,
    )
    private val admissaoNaoMedido = PreviewBlockRouteAdmission.decide(
        PreviewBlockModel.SMALL, PreviewBlockRoute.WHISPER_CPP,
    )

    @Test
    fun textoDoWhisperCppDizOsNumerosMedidosNoAparelhoDeTeste() {
        val baseCpp = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP,
        )
        assertTrue(baseCpp.available)
        val t = StreamingEmuladoHelp.text(baseCpp)
        assertEquals(StreamingEmuladoHelp.CPP_BASE_TEXT, t)
        assertTrue(t.contains("whisper.cpp"))
        assertTrue("usa prévia (variante D)", t.contains("como prévia"))
        assertTrue("diz que é o aparelho de teste", t.contains("aparelho de teste (PJA110)"))
        assertTrue("primeiro texto medido no PJA110 (16,0 a 16,9 s)", t.contains("16,0 e 16,9 s"))
        assertTrue("maior intervalo medido no PJA110 (16,3 a 16,9 s)", t.contains("16,3 e 16,9 s"))
        assertTrue("tempo depois do Parar medido no PJA110 (6,2 a 6,9 s)", t.contains("6,2 e 6,9 s"))
        assertTrue("erros medidos (cerca de 20 a cada 100)", t.contains("cerca de 20 erros a cada 100 palavras"))
        assertTrue("sem trecho perdido de 6+ palavras", t.contains("sem perder trechos de 6 ou mais palavras"))
        assertFalse("não usa mais os números antigos do PC", t.contains("5,0 a 6,7 s") || t.contains("14,7 a 23,2 s") || t.contains("6,1 a 9,6 s"))
        assertFalse("não afirma mais o texto da variante C", t.contains("sem prévia"))
        assertFalse(t.contains("até 3 s depois de tocar em Parar"))
        assertEquals(19.66, StreamingEmuladoHelp.INT4B_D_WER_N1A_PCT, 0.0)
        assertEquals(15.89, StreamingEmuladoHelp.INT4B_D_WER_LONG_PCT, 0.0)
        assertEquals(3, StreamingEmuladoHelp.INT4B_D_N1A_RUNS)
        assertEquals(4, StreamingEmuladoHelp.INT4B_D_LONG_RUNS)
        assertEquals(5_020L, StreamingEmuladoHelp.INT4B_D_MEDIAN_GAP_LONG_MIN_MS)
        assertEquals(6_736L, StreamingEmuladoHelp.INT4B_D_MEDIAN_GAP_LONG_MAX_MS)
        assertEquals(14_657L, StreamingEmuladoHelp.INT4B_D_MAX_GAP_LONG_MIN_MS)
        assertEquals(23_190L, StreamingEmuladoHelp.INT4B_D_MAX_GAP_LONG_MAX_MS)
        assertEquals(3_146L, StreamingEmuladoHelp.INT4B_D_FIRST_TEXT_LONG_MIN_MS)
        assertEquals(6_932L, StreamingEmuladoHelp.INT4B_D_FIRST_TEXT_LONG_MAX_MS)
        assertEquals(6_111L, StreamingEmuladoHelp.INT4B_D_T2_MIN_MS)
        assertEquals(9_601L, StreamingEmuladoHelp.INT4B_D_T2_MAX_MS)
        assertEquals(0L, StreamingEmuladoHelp.INT4B_D_LOST_MAX_WORDS)

        val tinyCpp = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.TINY, PreviewBlockRoute.WHISPER_CPP,
        )
        assertTrue(tinyCpp.available)
        assertFalse(tinyCpp.sessionMeasured)
        assertEquals(StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT, StreamingEmuladoHelp.text(tinyCpp))
        assertTrue(StreamingEmuladoHelp.text(tinyCpp).contains("Medido no aparelho de teste com o modelo Tiny"))
        assertFalse("o número errado do Tiny × whisper.cpp não pode voltar (INT-12 §2)",
            StreamingEmuladoHelp.text(tinyCpp).contains("cerca de 11 s"))
        assertTrue(StreamingEmuladoHelp.text(tinyCpp).contains("cerca de 3 s"))
        assertTrue(StreamingEmuladoHelp.text(tinyCpp).contains("cerca de 30 erros a cada 100 palavras"))
        assertFalse(StreamingEmuladoHelp.text(tinyCpp).contains("ainda não foram medidos"))

        // Aviso de streaming direto só quando o emulado foi pedido e a rota bloqueou.
        val pedidoBloqueado = StreamingEmuladoDecision.decidir(true, "small", admissaoNaoMedido)
        val warning = StreamingEmuladoHelp.directModeWarning(pedidoBloqueado)
        assertTrue(warning!!.contains("streaming direto"))
        assertTrue(warning.contains("ainda não foi medida"))
        assertTrue(warning.contains("texto pode sair incompleto"))
        assertFalse(warning.contains("pode ser parcial ou faltar"))
        assertEquals(null, StreamingEmuladoHelp.directModeWarning(
            StreamingEmuladoDecision.decidir(true, "Base", baseCpp),
        ))
        assertEquals(null, StreamingEmuladoHelp.directModeWarning(
            StreamingEmuladoDecision.decidir(false, "small", admissaoNaoMedido),
        ))
    }

    @Test
    fun texteDisponivelTemOsNumerosDasConstantesEOModo() {
        assertTrue(admissaoNpu.available)
        val t = StreamingEmuladoHelp.text(admissaoNpu)
        assertEquals(StreamingEmuladoHelp.BASE_TEXT, t)
        assertTrue(t.contains("Streaming emulado"))
        assertTrue(t.contains("Marcado (padrão)"))
        assertTrue(t.contains("Desmarcado: streaming direto"))
        assertTrue(t.contains("cerca de 8 a cada 100 palavras"))
        assertTrue(t.contains("entre 23 e 36"))
        assertTrue(t.contains("O tempo depois de tocar em Parar varia com o modelo, a rota e o aparelho."))
        assertFalse(t.contains("até 3 s depois de tocar em Parar"))
        assertTrue(t.contains("Sua escolha fica salva."))
        assertFalse(t.contains("Indisponível neste modelo ou rota"))
        // Números vêm das constantes medidas (ASW7B P2b 7,6462%; ASW6B5 22,71%;
        // ASW7C P3 35,83%; T1 845–1 628 ms) — sem número inventado.
        assertEquals(7.6462, StreamingEmuladoHelp.ASW7B_P2B_WER_PCT, 0.0)
        assertEquals(22.71, StreamingEmuladoHelp.ASW6B5_WER_PCT, 0.0)
        assertEquals(35.83, StreamingEmuladoHelp.ASW7C_P3_WER_PCT, 0.0)
        assertEquals(845, StreamingEmuladoHelp.T1_MIN_MS)
        assertEquals(1_628, StreamingEmuladoHelp.T1_MAX_MS)
        assertTrue("8 ≈ 7,6462 arredondado", Math.round(StreamingEmuladoHelp.ASW7B_P2B_WER_PCT) == 8L)
        assertTrue("23 ≈ 22,71 arredondado", Math.round(StreamingEmuladoHelp.ASW6B5_WER_PCT) == 23L)
        assertTrue("36 ≈ 35,83 arredondado", Math.round(StreamingEmuladoHelp.ASW7C_P3_WER_PCT) == 36L)
    }

    @Test
    fun textoIndisponivelAcrescentaOMotivoESeradowwwStreamingDireto() {
        assertFalse(admissaoCpp.available)
        val t = StreamingEmuladoHelp.text(admissaoCpp)
        assertEquals(
            StreamingEmuladoHelp.BASE_TEXT + "\n\n" +
                "Indisponível neste modelo ou rota: bloco de 20 s custa 68,31 s nesta rota. " +
                "Será usado o streaming direto.",
            t,
        )
        val semMedida = StreamingEmuladoHelp.text(admissaoNaoMedido)
        assertEquals(PreviewBlockAdmissionStatus.NAO_MEDIDO, admissaoNaoMedido.status)
        assertTrue(semMedida.contains("Indisponível neste modelo ou rota: custo não medido nesta rota."))
        assertTrue(semMedida.contains("Será usado o streaming direto."))
    }

    @Test
    fun matrizPreferenciaXRota() {
        // Sem preferência + rota disponível → modo ligado.
        val semPrefLigado = StreamingEmuladoDecision.decidir(null, "v3Turbo", admissaoNpu)
        assertTrue(semPrefLigado.preferencia)
        assertTrue(semPrefLigado.pedido)
        assertTrue(semPrefLigado.liberado)
        assertFalse(semPrefLigado.bloqueadoPelaRota)

        // Sem preferência + NAO_MEDIDO → pedido registrado, modo desligado.
        val semPrefNaoMedido = StreamingEmuladoDecision.decidir(null, "small", admissaoNaoMedido)
        assertTrue(semPrefNaoMedido.preferencia)
        assertTrue(semPrefNaoMedido.pedido)
        assertFalse(semPrefNaoMedido.liberado)
        assertTrue(semPrefNaoMedido.bloqueadoPelaRota)
        assertTrue(semPrefNaoMedido.motivo.contains("custo não medido nesta rota"))
        assertTrue(
            "recibo tem a marca de bloqueado pela rota e o motivo",
            semPrefNaoMedido.receiptFields().contains("\"streaming_emulado_bloqueado_pela_rota\":true") &&
                semPrefNaoMedido.receiptFields().contains("custo não medido nesta rota"),
        )

        // Preferência false gravada vence o default: modo desligado em rota boa.
        val desmarcado = StreamingEmuladoDecision.decidir(false, "v3Turbo", admissaoNpu)
        assertFalse(desmarcado.preferencia)
        assertFalse(desmarcado.pedido)
        assertFalse(desmarcado.liberado)
        assertFalse(desmarcado.bloqueadoPelaRota)

        // Preferência true + rota indisponível → pedido bloqueado, sem trocar rota.
        val rotaRuim = StreamingEmuladoDecision.decidir(true, "v3Turbo", admissaoCpp)
        assertTrue(rotaRuim.pedido)
        assertFalse(rotaRuim.liberado)
        assertTrue(rotaRuim.bloqueadoPelaRota)
        assertTrue(rotaRuim.motivo.contains("68,31 s"))
    }

    @Test
    fun escolhaLembradaSobreviveARecriacaoEProcessing() {
        val disco = LinkedHashMap<String, Boolean>()
        fun store() = StreamingEmuladoPreference.Store(
            hasStored = { disco.containsKey("k") },
            readStored = { disco["k"]!! },
            writeStored = { disco["k"] = it },
        )
        // Sem preferência → marcado.
        assertTrue(store().current())
        // Desmarcar grava false; novo objeto (Activity/processo recriado) lê false.
        store().userToggled(false)
        assertFalse("preferência gravada vence o default", store().current())
        // Marcar de novo grava true e sobrevive.
        store().userToggled(true)
        assertTrue(store().current())
    }

    @Test
    fun rotaDesabilitadaNaoApagaAEscolhaGravada() {
        val disco = mutableMapOf<String, Boolean>("k" to false)
        val store = StreamingEmuladoPreference.Store(
            hasStored = { disco.containsKey("k") },
            readStored = { disco["k"]!! },
            writeStored = { disco["k"] = it },
        )
        // Caminho da checkbox desabilitada por rota: a tela só lê, não chama
        // userToggled; a decisão deixa o modo desligado e mantém false gravado.
        val decisao = StreamingEmuladoDecision.decidir(store.current(), "v3Turbo", admissaoCpp)
        assertFalse(decisao.liberado)
        assertFalse("sem pedido (escolha false) não há bloqueio", decisao.bloqueadoPelaRota)
        assertFalse("a escolha continua false após rota indisponível", store.current())
        // Ao voltar para rota disponível, vale o que o usuário escolheu.
        val volta = StreamingEmuladoDecision.decidir(store.current(), "v3Turbo", admissaoNpu)
        assertFalse(volta.liberado)
        assertEquals(false, disco["k"])
    }

    @Test
    fun layoutTemOBotaoDeAjudaAcessivel() {
        // INT-5 §5 — página antiga do Whisper mudou para o source set do lab.
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val file = File(root, "res/layout/activity_whisper.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("TextView")
        var help: org.w3c.dom.Element? = null
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as org.w3c.dom.Element
            if (e.getAttribute("android:id") == "@+id/button_streaming_emulado_help") help = e
        }
        assertTrue("botão ? existe no layout", help != null)
        val h = help!!
        assertEquals("?", h.getAttribute("android:text"))
        assertEquals("#FF80DEEA", h.getAttribute("android:textColor"))
        assertEquals("15sp", h.getAttribute("android:textSize"))
        assertEquals("bold", h.getAttribute("android:textStyle"))
        assertEquals("28dp", h.getAttribute("android:layout_width"))
        assertEquals("28dp", h.getAttribute("android:layout_height"))
        assertEquals("Ajuda: Streaming emulado", h.getAttribute("android:contentDescription"))
        assertTrue(file.readText().contains("android:text=\"Streaming emulado\""))
        assertFalse(file.readText().contains("Ao vivo como prévia"))
    }

    @Test
    fun botaoAbreODialogoNoPadraoExistente() {
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val src = File(root, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        assertTrue(src.contains("R.id.button_streaming_emulado_help"))
        assertTrue(src.contains("streamingEmuladoHelpButton.setOnClickListener"))
        assertTrue(src.contains("private fun showStreamingEmuladoHelp()"))
        assertTrue(src.contains(".setTitle(StreamingEmuladoHelp.TITLE)"))
        assertTrue(src.contains(".setMessage(StreamingEmuladoHelp.text("))
        assertTrue(src.contains("previewBlocksAdmission(probeFilterVad = streamingEmuladoPref().current())"))
        assertTrue(src.contains(".setPositiveButton(\"OK\", null)"))
        assertTrue(src.contains("streamingEmuladoPrefs.userToggled(checked)"))
        // A escolha é lida pelo seam em criar/atualizar; a limpeza por rota não
        // chama userToggled.
        assertTrue(src.contains("checkboxLivePreviewBlocks.isChecked = streamingEmuladoPrefs.current()"))
        assertTrue(src.contains("val checked = streamingEmuladoPref().current()"))
    }

    @Test
    fun mutantePreferenciaNaoGravadaFalha() {
        // Mutante: armazenamento que ignora writes (preferência volta ao default
        // a cada sessão). O teste de escolha lembrada deve falhar com ele.
        val disco = mutableMapOf<String, Boolean>()
        fun mutante() = StreamingEmuladoPreference.Store(
            hasStored = { disco.containsKey("k") },
            readStored = { disco["k"]!! },
            writeStored = { /* mutante: não grava */ },
        )
        mutante().userToggled(false)
        assertTrue("mutante mantém o default (deve ser detectado)", mutante().current())
        assertTrue(
            "a asserção 'false após desmarcar' falharia com o mutante",
            runCatching { assertEquals(false, mutante().current()) }.isFailure,
        )
    }
}
