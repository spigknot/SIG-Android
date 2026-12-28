package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockCostMeasurement
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-11 §4 — avisos vermelhos dos modelos do Whisper, diálogo "Streaming
 * direto" e ajuda "?" sem código interno. A regra e os textos moram em seams
 * puros; a tela usa o seam sem bloquear botão, trocar rota ou apagar escolha.
 */
class Int11AvisosTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun fonte(nome: String): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$nome").readText(Charsets.UTF_8)

    private fun layout(nome: String): String =
        File(mainSrc, "res/layout/$nome").readText(Charsets.UTF_8)

    private fun trecho(texto: String, ini: String, fim: String, aPartirDe: Int = 0): String {
        val i = texto.indexOf(ini, aPartirDe)
        assertTrue("trecho inicial não encontrado: $ini", i >= 0)
        val j = texto.indexOf(fim, i + ini.length)
        assertTrue("trecho final não encontrado: $fim", j > i)
        return texto.substring(i, j)
    }

    /** Tokens que nunca podem aparecer num texto visível do usuário. */
    private val proibidos = listOf(
        "ASW", "§", "A-025", "A-020", "P8", "rota encerrada", "N1-A", "LONG-300S",
        "INT-", ".txt", "N1-A.wav", "LONG-300S.wav", "fonte:", "fonte ",
    )

    private fun semFonteInterna(nome: String, texto: String) {
        for (p in proibidos) {
            assertFalse("$nome não pode conter '$p': $texto", texto.contains(p))
        }
    }

    private fun factsComPacotes(model: WhisperLocalModel, route: PreviewBlockRoute) =
        WhisperLocalRoutes.packagesFor(model, route).associate { it.id to WhisperPackageState.PRESENTE }

    private fun facts(all: Map<String, WhisperPackageState>) =
        WhisperRouteFacts(abi = "arm64-v8a", sdkInt = 34, socModel = "SM8550", socManufacturer = "QTI", packageStates = all)

    private val custoAparelho = "teste no aparelho em 26 de dez. de 2026 09:34"

    private fun custoAparelho(model: WhisperLocalModel, route: PreviewBlockRoute, valor: Double = 3.619) =
        PreviewBlockCostMeasurement(
            model = model.previewModel,
            route = route,
            cost20sMaxS = valor,
            source = custoAparelho,
            sessionMeasured = false,
        )

    // ------------------------------------------------------------------ avisos

    @Test
    fun osQuatroModelosTemAvisoNoCartaoEDetalheInstaladosOuNao() {
        for (model in WhisperLocalModel.entries) {
            for (npu in listOf(true, false)) {
                val cartao = WhisperModelWarnings.card(model, npu)
                val detalhe = WhisperModelWarnings.detailHeader(model, npu)
                assertTrue("cartão de $model (npu=$npu) sem aviso", cartao.isNotBlank())
                assertEquals("o mesmo aviso no topo do detalhe de $model", cartao, detalhe)
                assertTrue("aviso curto de $model", cartao.length <= 260)
                semFonteInterna("cartão $model npu=$npu", cartao)
            }
        }
        // A regra não depende de estado de instalação: o cartão é do modelo.
        val cartaoSrc = fonte("LocalAsrModelsActivity.kt")
        val blocoInflate = trecho(cartaoSrc, "private fun inflateCard(card: LocalAsrModelCard): View", "private fun currentThreadsFor(")
        assertTrue("cartão do Whisper usa o seam dos avisos", blocoInflate.contains("WhisperModelWarnings.card("))
        assertTrue("só o cartão do Whisper mostra o aviso",
            blocoInflate.contains("if (card.backend == \"whisper\")"))
        assertTrue("quem não é do Whisper fica com o aviso escondido",
            blocoInflate.contains("whisperWarning.visibility = View.GONE"))
        val blocoApply = trecho(cartaoSrc, "private fun applyWhisperCards(", "private fun startWhisperContinuar(")
        val blocoAvisoApply = trecho(
            blocoApply,
            "root.findViewById<TextView>(R.id.item_whisper_warning)",
            "val installing =",
        )
        assertTrue("o aviso continua depois de instalar/recolher fatos",
            blocoAvisoApply.contains("WhisperModelWarnings.card(model, npuCompativel())"))
        assertTrue("o aviso é mostrado em todo estado, instalado ou não",
            blocoAvisoApply.contains("visibility = View.VISIBLE"))
        assertFalse("o aviso não pode sumir depois de instalar: $blocoAvisoApply",
            blocoAvisoApply.contains("View.GONE") || blocoAvisoApply.contains("isNotEmpty"))
        val xmlCartao = layout("item_local_asr_model.xml")
        val blocoAviso = trecho(xmlCartao, "@+id/item_whisper_warning", "/>")
        assertTrue("aviso do cartão é vermelho de erro", blocoAviso.contains("#FFFF6B6B"))
        assertTrue("largura acompanha a tela", blocoAviso.contains("android:layout_width=\"match_parent\""))
        assertTrue("altura cresce com o texto", blocoAviso.contains("android:layout_height=\"wrap_content\""))
        assertFalse("aviso do cartão não corta o texto", blocoAviso.contains("maxLines") || blocoAviso.contains("ellipsize"))
        assertTrue("aviso do cartão nasce escondido e só o Whisper o mostra", blocoAviso.contains("android:visibility=\"gone\""))

        val detalheSrc = fonte("WhisperLocalModelActivity.kt")
        val blocoDetalhe = trecho(detalheSrc, "private fun applyModelWarning(", "override fun onStart()")
        assertTrue("o detalhe usa o seam dos avisos", blocoDetalhe.contains("WhisperModelWarnings.detailHeader("))
        assertFalse("o detalhe não usa mais o aviso amarelo antigo do Tiny",
            blocoDetalhe.contains("WhisperTinyPrecisionWarning"))
        val xmlDetalhe = layout("activity_whisper_local_model.xml")
        val blocoCabecalho = trecho(xmlDetalhe, "@+id/whisper_detail_precision_warning", "/>")
        assertTrue("cabeçalho do detalhe é vermelho de erro", blocoCabecalho.contains("#FFFF6B6B"))
        assertTrue("cabeçalho do detalhe cresce com o texto",
            blocoCabecalho.contains("android:layout_height=\"wrap_content\""))
        assertFalse("cabeçalho do detalhe não corta o texto",
            blocoCabecalho.contains("maxLines") || blocoCabecalho.contains("ellipsize"))
        assertTrue("o detalhe é rolável", xmlDetalhe.contains("<ScrollView"))
        val rotasXml = layout("item_whisper_route.xml")
        val blocoRota = trecho(rotasXml, "@+id/route_warning", "/>")
        assertTrue("linha da rota é vermelha de erro", blocoRota.contains("#FFFF6B6B"))
        assertTrue("linha da rota cresce com o texto", blocoRota.contains("android:layout_height=\"wrap_content\""))
        assertFalse("linha da rota não corta o texto", blocoRota.contains("maxLines") || blocoRota.contains("ellipsize"))
        val blocoRender = trecho(detalheSrc, "row.findViewById<TextView>(R.id.route_reason).text = decision.reason", "val actions = row.findViewById<LinearLayout>(R.id.route_actions)")
        assertTrue("cada rota aplica a linha do seam",
            blocoRender.contains("WhisperModelWarnings.routeWarning(model, route, npuCompativel())"))
    }

    @Test
    fun semNpuCompativelNaoMandaPreferirANpuETrazAFraseCombinada() {
        for (model in WhisperLocalModel.entries) {
            val sem = WhisperModelWarnings.card(model, false)
            assertFalse("$model sem NPU não pode mandar preferir a NPU: $sem",
                sem.contains("prefira a NPU", ignoreCase = true))
            assertFalse("$model sem NPU não pode citar NPU como preferível", sem.contains("prefira a NPU"))
        }
        for (model in listOf(WhisperLocalModel.SMALL, WhisperLocalModel.V3TURBO)) {
            val sem = WhisperModelWarnings.card(model, false)
            assertTrue("$model sem NPU traz a frase combinada: $sem", sem.contains(WhisperModelWarnings.SEM_NPU))
            val com = WhisperModelWarnings.card(model, true)
            assertTrue("$model com NPU manda preferir a NPU: $com", com.contains("prefira a NPU"))
            assertFalse("$model com NPU não diz que não tem NPU", com.contains("não tem NPU compatível"))
            assertTrue("$model com e sem NPU têm textos diferentes", com != sem)
        }
        // Tiny e Base não dependem da NPU.
        assertEquals(WhisperModelWarnings.TINY, WhisperModelWarnings.card(WhisperLocalModel.TINY, true))
        assertEquals(WhisperModelWarnings.TINY, WhisperModelWarnings.card(WhisperLocalModel.TINY, false))
        assertEquals(WhisperModelWarnings.BASE, WhisperModelWarnings.card(WhisperLocalModel.BASE, true))
        assertEquals(WhisperModelWarnings.BASE, WhisperModelWarnings.card(WhisperLocalModel.BASE, false))
    }

    @Test
    fun avisosDeRotaSaoCurtosESoExistemOndeHaLimitacaoMedida() {
        for (model in WhisperLocalModel.entries) {
            for (route in PreviewBlockRoute.entries) {
                for (npu in listOf(true, false)) {
                    val aviso = WhisperModelWarnings.routeWarning(model, route, npu)
                    if (aviso == null) continue
                    assertTrue("aviso de rota não pode ser vazio", aviso.isNotBlank())
                    assertTrue("máximo duas frases curtas em $model×$route: $aviso",
                        Regex("[.!?](\\s|$)").findAll(aviso).count() <= 2)
                    assertTrue("aviso curto em $model×$route", aviso.length <= 240)
                    semFonteInterna("rota $model×$route npu=$npu", aviso)
                    if (!npu) {
                        assertFalse("sem NPU a rota não manda preferir a NPU: $model×$route: $aviso",
                            aviso.contains("prefira a NPU", ignoreCase = true))
                    }
                }
            }
        }
        // Rotas sem limitação relevante ficam sem linha.
        assertNull(
            "Tiny × whisper.cpp fica só com o aviso do modelo (INT-12 §2)",
            WhisperModelWarnings.routeWarning(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, true),
        )
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, false))
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_NPU, true))
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.BASE, PreviewBlockRoute.ORT_CPU, true))
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_NPU, true))
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU, true))
        assertNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_HYBRID, true))
        // Rota que não existe para o modelo não ganha aviso.
        for (model in listOf(WhisperLocalModel.TINY, WhisperLocalModel.BASE, WhisperLocalModel.SMALL)) {
            assertNull(WhisperModelWarnings.routeWarning(model, PreviewBlockRoute.ORT_HYBRID, true))
        }
        // Limitação importante tem linha e muda com a NPU onde o texto cita NPU.
        for (npu in listOf(true, false)) {
            val cpu = WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU, npu)!!
            assertFalse("o aviso não pode citar 275 palavras descartadas: $cpu", cpu.contains("275 palavras descartadas"))
            assertTrue("o aviso troca pelo número relativo (268 de 667): $cpu",
                cpu.contains("faltaram cerca de 4 em cada 10 palavras"))
        }
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP, true))
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU, true))
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.SMALL, PreviewBlockRoute.WHISPER_CPP, true))
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_CPU, true))
        assertNotNull(WhisperModelWarnings.routeWarning(WhisperLocalModel.V3TURBO, PreviewBlockRoute.WHISPER_CPP, true))
    }

    @Test
    fun textoDoTinyContinuaOMesmoDoAvisoDePrecisaoEmConfiguracoes() {
        val settings = fonte("ModelSettingsActivity.kt")
        assertTrue("Configurações continua com o aviso do Tiny",
            settings.contains("WhisperTinyPrecisionWarning.TEXT") &&
                settings.contains("WhisperTinyPrecisionWarning.appliesTo(model)"))
        assertTrue("o aviso antigo das Configurações continua como estava",
            WhisperTinyPrecisionWarning.TEXT.contains("prefira um modelo maior"))
        assertFalse("o cartão/detalhe usa o texto novo do §4.1, não o amarelo antigo",
            WhisperTinyPrecisionWarning.TEXT == WhisperModelWarnings.TINY)
        for (model in WhisperLocalModel.entries) {
            assertEquals("só o Tiny em Configurações", model == WhisperLocalModel.TINY,
                WhisperTinyPrecisionWarning.appliesTo(model))
        }
    }

    // ------------------------------------------------------- 13 pares e 16 pares

    @Test
    fun trezeParesOferecidosSeguemProntosNosDoisMicrofones() {
        var oferecidos = 0
        for (model in WhisperLocalModel.entries) {
            assertEquals("offline e vermelho do mesmo modelo", model, WhisperLocalCatalog.modelFor(model.offlineId))
            assertEquals("offline e vermelho do mesmo modelo", model, WhisperLocalCatalog.modelFor(model.streamId))
            for (route in PreviewBlockRoute.entries) {
                val facts = facts(factsComPacotes(model, route))
                val decisao = WhisperLocalRoutes.decide(model, route, facts)
                if (WhisperLocalRoutes.routeOffered(model, route)) {
                    oferecidos++
                    assertEquals("$model×$route oferecida e pronta", WhisperRouteStatus.PRONTA, decisao.status)
                }
            }
        }
        assertEquals("13 pares oferecidos (4 modelos × rotas existentes)", 13, oferecidos)
        // O aviso é só texto: não esconde rota, não desabilita botão nem recusa o ao vivo.
        val detalhe = fonte("WhisperLocalModelActivity.kt")
        val bloco = trecho(detalhe, "row.findViewById<TextView>(R.id.route_warning).apply", "row.findViewById<TextView>(R.id.route_size).apply")
        for (proibido in listOf("isEnabled", "setOnClickListener", "AlertDialog", "selectWhisperRoute")) {
            assertFalse("a linha de aviso não pode conter '$proibido': $bloco", bloco.contains(proibido))
        }
        val lista = fonte("LocalAsrModelsActivity.kt")
        val blocoAvisoCartao = trecho(lista, "whisperWarning.text = WhisperLocalCatalog.modelFor", "view.findViewById<Button>(R.id.item_download).visibility = View.GONE")
        for (proibido in listOf("isEnabled", "setOnClickListener", "AlertDialog", "selectWhisperRoute", "startActivity")) {
            assertFalse("o aviso do cartão não pode conter '$proibido': $blocoAvisoCartao", blocoAvisoCartao.contains(proibido))
        }
        val remote = fonte("RemoteSttActivity.kt")
        val blocoAviso = trecho(remote, "val warn = model?.let { m ->", "if (warn != null) {")
        assertFalse("nenhuma rota lenta pode ser recusada dentro do cálculo do aviso: $blocoAviso",
            blocoAviso.contains("return"))
        val blocoDialogo = trecho(remote, "if (warn != null) {", "if (liveFinalizing")
        assertTrue("o diálogo oferece Continuar e segue para a gravação",
            blocoDialogo.contains(".setPositiveButton(\"Continuar\")") &&
                blocoDialogo.contains("startLocalLiveMicTranscription(modelId, skipEmulatedWarning = true)"))
        assertTrue("o diálogo sempre oferece Continuar (o ao vivo não é recusado)",
            remote.contains("StreamingEmuladoHelp.directModeWarning(decision, admission, route, sugestaoRota)") &&
                remote.contains("startLocalLiveMicTranscription(modelId, skipEmulatedWarning = true)"))
    }

    private fun todasAdmissoes(): List<Pair<WhisperLocalModel, Pair<PreviewBlockRoute, br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission>>> {
        val out = mutableListOf<Pair<WhisperLocalModel, Pair<PreviewBlockRoute, br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission>>>()
        for (model in WhisperLocalModel.entries) {
            for (route in PreviewBlockRoute.entries) {
                val base = PreviewBlockRouteAdmission.decide(model.previewModel, route)
                out += model to (route to base)
                // Com custo medido no aparelho (fonte interna continua no recibo).
                val aparelho = PreviewBlockRouteAdmission.decideWithCost(
                    model.previewModel, route, 3.619, custoAparelho,
                )
                out += model to (route to aparelho)
                val aparelhoBarato = PreviewBlockRouteAdmission.decideWithCost(
                    model.previewModel, route, 0.9, custoAparelho,
                )
                out += model to (route to aparelhoBarato)
            }
        }
        return out
    }

    @Test
    fun varreduraDas16CombinacoesNaoTemFonteInternaEOReciboContinuaComEla() {
        for ((model, pair) in todasAdmissoes()) {
            val (route, admissao) = pair
            val decision = StreamingEmuladoDecision.decidir(null, model.previewModel.label, admissao)
            val ajuda = StreamingEmuladoHelp.text(admissao)
            val dialogo = StreamingEmuladoHelp.directModeWarning(decision, admissao, route, null)
            semFonteInterna("ajuda $model×$route", ajuda)
            if (admissao.source != null) {
                assertFalse("ajuda $model×$route não pode citar a fonte crua '${admissao.source}'", ajuda.contains(admissao.source!!))
            }
            if (decision.bloqueadoPelaRota) {
                assertNotNull("rota bloqueada $model×$route precisa de aviso", dialogo)
                semFonteInterna("diálogo $model×$route", dialogo!!)
                assertFalse("diálogo $model×$route não pode citar a fonte crua", dialogo.contains(custoAparelho))
            } else {
                assertNull("modo liberado $model×$route não pode mostrar aviso", dialogo)
            }
            val recibo = decision.receiptFields()
            assertTrue("recibo $model×$route guarda o motivo", recibo.contains("streaming_emulado_motivo"))
            if (admissao.source != null) {
                assertTrue("o recibo continua com a fonte completa ($model×$route): $recibo",
                    recibo.contains(admissao.source!!))
            }
            // Opção de Configurações: a ajuda visível também não leva a fonte;
            // o motivo interno (recibo) continua com ela.
            val state = StreamingEmuladoOption.state(
                selectedModelId = model.streamId,
                route = route,
                storedPreference = null,
                whisperEnabled = true,
                deviceCost = PreviewBlockCostMeasurement(
                    model = model.previewModel, route = route, cost20sMaxS = 3.619,
                    source = custoAparelho, sessionMeasured = false,
                ),
            )
            semFonteInterna("ajuda da opção $model×$route", state.ajuda)
            assertTrue("recibo da opção $model×$route continua com a fonte",
                state.decisao.receiptFields().contains(custoAparelho))
        }
        // Os avisos vermelhos também não podem trazer código interno.
        for (model in WhisperLocalModel.entries) {
            for (npu in listOf(true, false)) {
                semFonteInterna("aviso $model npu=$npu", WhisperModelWarnings.card(model, npu))
                for (route in PreviewBlockRoute.entries) {
                    WhisperModelWarnings.routeWarning(model, route, npu)?.let {
                        semFonteInterna("aviso rota $model×$route npu=$npu", it)
                    }
                }
            }
        }
    }

    @Test
    fun dialogoDizLentidaoOuNaoMedidaENuncaConfundeAsDuas() {
        var bloqueadas = 0
        for ((model, pair) in todasAdmissoes()) {
            val (route, admissao) = pair
            val decision = StreamingEmuladoDecision.decidir(null, model.previewModel.label, admissao)
            val dialogo = StreamingEmuladoHelp.directModeWarning(decision, admissao, route, null)
            if (!decision.bloqueadoPelaRota) continue
            bloqueadas++
            val d = dialogo!!
            if (admissao.status == PreviewBlockAdmissionStatus.NAO_MEDIDO) {
                assertTrue("rota sem medida diz que não foi medida ($model×$route): $d",
                    d.startsWith(StreamingEmuladoHelp.DIRECT_UNMEASURED_TEXT))
                assertFalse("rota sem medida não pode ser chamada de lenta ($model×$route): $d",
                    d.contains("lenta demais"))
            } else if (admissao.status == PreviewBlockAdmissionStatus.INDISPONIVEL) {
                assertTrue("rota medida e lenta usa a frase combinada ($model×$route): $d",
                    d.startsWith(StreamingEmuladoHelp.DIRECT_SLOW_TEXT))
            }
            if (route == PreviewBlockRoute.WHISPER_CPP) {
                assertTrue("rota whisper.cpp acrescenta a demora depois de Parar ($model): $d",
                    d.contains(StreamingEmuladoHelp.DIRECT_WHISPER_CPP_TEXT))
            } else {
                assertFalse("rota Onnx RT não leva a frase de whisper.cpp ($model×$route): $d",
                    d.contains(StreamingEmuladoHelp.DIRECT_WHISPER_CPP_TEXT))
            }
            assertFalse("diálogo não pode citar código de bloco: $d", d.contains("bloco de 20 s"))
        }
        assertTrue("a varredura precisa cobrir rotas bloqueadas", bloqueadas > 0)
        // Exemplos exatos do §4.2 do prompt.
        val smallCpu = PreviewBlockRouteAdmission.decide(PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_CPU)
        assertEquals(
            "Esta rota é lenta demais para o Streaming emulado. A gravação usará o streaming direto: o texto pode sair incompleto.",
            StreamingEmuladoHelp.directModeWarning(
                StreamingEmuladoDecision.decidir(null, "Small", smallCpu), smallCpu, PreviewBlockRoute.ORT_CPU,
            ),
        )
        val smallCpp = PreviewBlockRouteAdmission.decide(PreviewBlockModel.SMALL, PreviewBlockRoute.WHISPER_CPP)
        assertEquals(
            StreamingEmuladoHelp.DIRECT_UNMEASURED_TEXT + " " + StreamingEmuladoHelp.DIRECT_WHISPER_CPP_TEXT,
            StreamingEmuladoHelp.directModeWarning(
                StreamingEmuladoDecision.decidir(null, "Small", smallCpp), smallCpp, PreviewBlockRoute.WHISPER_CPP,
            ),
        )
        val turboCpp = PreviewBlockRouteAdmission.decide(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP)
        assertEquals(
            StreamingEmuladoHelp.DIRECT_SLOW_TEXT + " " + StreamingEmuladoHelp.DIRECT_WHISPER_CPP_TEXT,
            StreamingEmuladoHelp.directModeWarning(
                StreamingEmuladoDecision.decidir(null, "Large V3 Turbo", turboCpp), turboCpp,
                PreviewBlockRoute.WHISPER_CPP,
            ),
        )
    }

    @Test
    fun sugestaoDeRotaSoApareceQuandoOutraRotaEstaProntaEAceita() {
        // Sem outra rota pronta: nada de sugestão.
        assertNull(StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU, emptySet(),
        ) { true })
        // A única outra pronta não aceita o modo: nada de sugestão.
        assertNull(StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU,
            setOf(PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.WHISPER_CPP),
        ) { it == PreviewBlockRoute.ORT_NPU })
        // A rota que aceita não está pronta: nada de sugestão.
        assertNull(StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU,
            setOf(PreviewBlockRoute.ORT_CPU),
        ) { it == PreviewBlockRoute.ORT_NPU })
        // Rota que não existe para o modelo nunca é sugerida.
        assertNull(StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU,
            setOf(PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_HYBRID),
        ) { it == PreviewBlockRoute.ORT_HYBRID })
        // Sem rota escolhida não há "outra rota".
        assertNull(StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.SMALL, null, setOf(PreviewBlockRoute.ORT_NPU),
        ) { true })
        // Small × CPU com a NPU pronta e aceitando: sugere a NPU (nome da tela).
        val sugerida = StreamingEmuladoHelp.suggestedRoute(
            WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_CPU,
            setOf(PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.WHISPER_CPP),
        ) { it == PreviewBlockRoute.ORT_NPU }
        assertEquals(PreviewBlockRoute.ORT_NPU, sugerida)
        val admissao = PreviewBlockRouteAdmission.decide(PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_CPU)
        val decision = StreamingEmuladoDecision.decidir(null, "Small", admissao)
        val comSugestao = StreamingEmuladoHelp.directModeWarning(
            decision, admissao, PreviewBlockRoute.ORT_CPU, WhisperLocalRoutes.screenName(sugerida!!),
        )!!
        assertTrue("frase exata da sugestão: $comSugestao",
            comSugestao.endsWith("Para usar o Streaming emulado, escolha a rota NPU (Onnx RT)."))
        val semSugestao = StreamingEmuladoHelp.directModeWarning(
            decision, admissao, PreviewBlockRoute.ORT_CPU, null,
        )!!
        assertFalse("sem rota pronta não pode haver sugestão: $semSugestao",
            semSugestao.contains("escolha a rota"))
        assertFalse("sugestão só aparece quando há bloqueio",
            StreamingEmuladoHelp.directModeWarning(
                StreamingEmuladoDecision.decidir(null, "Small", PreviewBlockRouteAdmission.decide(
                    PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_NPU,
                )), PreviewBlockRouteAdmission.decide(PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_NPU),
                PreviewBlockRoute.ORT_NPU, "CPU (Onnx RT)",
            )?.contains("escolha a rota") == true)
        // A tela só sugere rotas declaradas PRONTAS nos fatos e aceitas pela
        // mesma admissão (inclusive custo do aparelho).
        val remote = fonte("RemoteSttActivity.kt")
        assertTrue(remote.contains("WhisperLocalRoutes.decideAll(m, facts)")
            && remote.contains("filter { it.status == WhisperRouteStatus.PRONTA }")
            && remote.contains("StreamingEmuladoHelp.suggestedRoute(m, route, prontas)"))
    }

    @Test
    fun ajudaRemoveuAPromessaDe3SegundosETrocaOsNumerosDoBasePelosDoAparelhoDeTeste() {
        assertFalse("BASE_TEXT não promete mais 3 s", StreamingEmuladoHelp.BASE_TEXT.contains("até 3 s"))
        assertFalse("BASE_TEXT não promete mais 3 s (variante)", StreamingEmuladoHelp.BASE_TEXT.contains("3 s depois"))
        assertTrue("BASE_TEXT explica que o tempo varia",
            StreamingEmuladoHelp.BASE_TEXT.contains("varia com o modelo, a rota e o aparelho"))
        semFonteInterna("BASE_TEXT", StreamingEmuladoHelp.BASE_TEXT)
        val base = StreamingEmuladoHelp.CPP_BASE_TEXT
        for (antigo in listOf("5,0 a 6,7", "6,1 a 9,6", "14,7 a 23,2", "3 a 7 s", "16 a 20")) {
            assertFalse("CPP_BASE_TEXT não guarda o número antigo '$antigo'", base.contains(antigo))
        }
        assertTrue("CPP_BASE_TEXT diz que é do aparelho de teste", base.contains("aparelho de teste"))
        assertTrue("CPP_BASE_TEXT traz o primeiro texto do PJA110", base.contains("16,0 e 16,9 s"))
        assertTrue("CPP_BASE_TEXT traz o T2 do PJA110", base.contains("6,2 e 6,9 s"))
        assertTrue("CPP_BASE_TEXT traz a precisão do PJA110", base.contains("cerca de 20 erros a cada 100 palavras"))
        semFonteInterna("CPP_BASE_TEXT", base)
        val admissaoBase = PreviewBlockRouteAdmission.decide(PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP)
        assertEquals(base, StreamingEmuladoHelp.text(admissaoBase))
        semFonteInterna("CPP_BLOCK_ONLY_TEXT", StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT)
        assertFalse("CPP_BLOCK_ONLY_TEXT perdeu o primeiro texto/maior intervalo errados (INT-12 §2)",
            StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT.contains("cerca de 11 s"))
        assertTrue("CPP_BLOCK_ONLY_TEXT mantém os 3 s depois de Parar",
            StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT.contains("cerca de 3 s"))
        assertTrue("CPP_BLOCK_ONLY_TEXT mantém os cerca de 30 erros a cada 100 palavras",
            StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT.contains("cerca de 30 erros a cada 100 palavras"))
        semFonteInterna("texto com custo do aparelho", StreamingEmuladoHelp.text(
            PreviewBlockRouteAdmission.decideWithCost(
                PreviewBlockModel.TINY, PreviewBlockRoute.WHISPER_CPP, 5.77, custoAparelho,
            ),
        ))
    }
}
