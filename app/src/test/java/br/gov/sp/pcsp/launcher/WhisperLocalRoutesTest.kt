package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §3.3/§4.4 — as 4 rotas × 4 modelos (16 pares) com pacote presente,
 * ausente, corrompido e aparelho incompatível, mais a escolha sem eleição e
 * sem troca silenciosa. Nenhum caso troca a rota gravada.
 */
class WhisperLocalRoutesTest {

    private fun facts(
        states: Map<String, WhisperPackageState> = emptyMap(),
        abi: String = "arm64-v8a",
        sdk: Int = 34,
        soc: String? = "SM8550",
        mfr: String? = "QTI",
    ) = WhisperRouteFacts(
        abi = abi, sdkInt = sdk, socModel = soc, socManufacturer = mfr, packageStates = states,
    )

    private fun allPresentFor(model: WhisperLocalModel, route: PreviewBlockRoute) =
        WhisperLocalRoutes.packagesFor(model, route)
            .associate { it.id to WhisperPackageState.PRESENTE }

    @Test
    fun dezesseisParesComPacotePresenteAusenteCorrompidoEIncompativel() {
        var offeredCount = 0
        for (model in WhisperLocalModel.entries) {
            for (route in WhisperLocalRoutes.routes) {
                val required = WhisperLocalRoutes.packagesFor(model, route)
                val offered = WhisperLocalRoutes.routeOffered(model, route)

                // Presente: PRONTA quando a rota é oferecida; HYBRID nos menores é
                // incompatível com o modelo (ainda com todos os pacotes presentes).
                // Presente: PRONTA quando a rota é oferecida; HYBRID nos menores é
                // incompatível com o modelo (ainda com todos os pacotes presentes).
                val present = WhisperLocalRoutes.decide(model, route, facts(allPresentFor(model, route)))
                if (offered) {
                    offeredCount++
                    assertEquals(model.name + "×" + route.name, WhisperRouteStatus.PRONTA, present.status)
                    assertEquals("pronta", present.reason)
                    assertTrue(present.missingPackages.isEmpty())
                    assertTrue(present.corruptPackages.isEmpty())
                } else {
                    assertEquals(WhisperRouteStatus.INCOMPATIVEL, present.status)
                    assertTrue(present.reason.contains("não existe para"))
                    // A rota que não existe para o modelo continua incompatível
                    // independente do estado dos pacotes (o motivo não muda).
                    val semPacotes = WhisperLocalRoutes.decide(model, route, facts())
                    assertEquals(WhisperRouteStatus.INCOMPATIVEL, semPacotes.status)
                    assertEquals(present.reason, semPacotes.reason)
                    continue
                }

                // Ausente: falta o primeiro pacote da rota.
                val first = required.first()
                val absentStates = allPresentFor(model, route) - first.id
                val absent = WhisperLocalRoutes.decide(model, route, facts(absentStates))
                assertEquals(model.name + "×" + route.name, WhisperRouteStatus.NAO_INSTALADA, absent.status)
                assertTrue(absent.reason.contains("não instalada"))
                assertTrue(absent.reason.contains(first.label))
                assertTrue(absent.missingPackages.contains(first.label))
                assertTrue(absent.corruptPackages.isEmpty())

                // Corrompido: o primeiro pacote está presente, mas corrompido.
                val corruptStates = allPresentFor(model, route) + (first.id to WhisperPackageState.CORROMPIDO)
                val corrupt = WhisperLocalRoutes.decide(model, route, facts(corruptStates))
                assertEquals(model.name + "×" + route.name, WhisperRouteStatus.NAO_INSTALADA, corrupt.status)
                assertTrue(corrupt.reason.contains("corrompido"))
                assertTrue(corrupt.corruptPackages.contains(first.label))

                // Aparelho incompatível: ABI fora dos nativos para cpp/ORT CPU;
                // fabricante não Qualcomm para NPU/HYBRID (se oferecida).
                if (offered) {
                    val incompat = if (route == PreviewBlockRoute.ORT_NPU || route == PreviewBlockRoute.ORT_HYBRID) {
                        WhisperLocalRoutes.decide(
                            model, route, facts(allPresentFor(model, route), mfr = "MediaTek"),
                        )
                    } else {
                        WhisperLocalRoutes.decide(
                            model, route, facts(allPresentFor(model, route), abi = "armeabi-v7a"),
                        )
                    }
                    assertEquals(WhisperRouteStatus.INCOMPATIVEL, incompat.status)
                    assertTrue(incompat.reason.startsWith("incompatível:"))
                    assertTrue(incompat.reason.contains("ABI") || incompat.reason.contains("Qualcomm"))
                }
            }
        }
        assertEquals("13 pares oferecidos (16 - 3 HYBRID sem suporte)", 13, offeredCount)
    }

    @Test
    fun paresCompartilhamPacotesERotasTemNomeDeTela() {
        assertEquals(
            setOf("CPU (whisper.cpp)", "CPU (Onnx RT)", "NPU (Onnx RT)", "NPU + CPU (Onnx RT)"),
            WhisperLocalRoutes.routes.map { WhisperLocalRoutes.screenName(it) }.toSet(),
        )
        val cpp = WhisperLocalRoutes.packagesFor(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        assertEquals(
            setOf(WhisperPackageKind.GGML, WhisperPackageKind.NATIVE, WhisperPackageKind.SILERO),
            cpp.map { it.kind }.toSet(),
        )
        assertTrue(cpp.none { it.kind == WhisperPackageKind.QAIRT || it.kind == WhisperPackageKind.ORT_MODEL })

        val cpu = WhisperLocalRoutes.packagesFor(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        assertEquals(
            setOf(WhisperPackageKind.ORT_MODEL, WhisperPackageKind.NATIVE, WhisperPackageKind.SILERO),
            cpu.map { it.kind }.toSet(),
        )
        val npu = WhisperLocalRoutes.packagesFor(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_NPU)
        assertEquals(
            setOf(
                WhisperPackageKind.ORT_MODEL, WhisperPackageKind.NPU_MODEL,
                WhisperPackageKind.QAIRT, WhisperPackageKind.NATIVE, WhisperPackageKind.SILERO,
            ),
            npu.map { it.kind }.toSet(),
        )
        // ORT, QAIRT e Silero são compartilhados; ggml é exclusivo do cpp.
        assertTrue(cpu.first { it.kind == WhisperPackageKind.ORT_MODEL }.shared)
        assertTrue(npu.first { it.kind == WhisperPackageKind.QAIRT }.shared)
        assertTrue(npu.first { it.kind == WhisperPackageKind.SILERO }.shared)
        assertFalse(cpp.first { it.kind == WhisperPackageKind.GGML }.shared)
        // O mesmo pacote ORT do Tiny serve CPU e NPU.
        val ortCpu = cpu.first { it.kind == WhisperPackageKind.ORT_MODEL }.id
        val ortNpu = npu.first { it.kind == WhisperPackageKind.ORT_MODEL }.id
        assertEquals(ortCpu, ortNpu)
        // HYBRID do Turbo reusa os pacotes do ORT NPU.
        assertEquals(
            WhisperLocalRoutes.packagesFor(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU),
            WhisperLocalRoutes.packagesFor(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_HYBRID),
        )
    }

    @Test
    fun decideTodosDevolveQuatroRotasNaOrdemDaMatriz() {
        val decisions = WhisperLocalRoutes.decideAll(WhisperLocalModel.TINY, facts())
        assertEquals(
            listOf(
                PreviewBlockRoute.WHISPER_CPP, PreviewBlockRoute.ORT_CPU,
                PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID,
            ),
            decisions.map { it.route },
        )
        // sem pacotes => NAO_INSTALADA (não "incompatível")
        assertTrue(decisions.take(3).all { it.status == WhisperRouteStatus.NAO_INSTALADA })
        assertEquals(WhisperRouteStatus.INCOMPATIVEL, decisions[3].status)
    }

    @Test
    fun escolhaSemEleicaoETrocaSilenciosa() {
        val turbo = WhisperLocalModel.V3TURBO

        // Só uma rota pronta: ela é usada e a tela mostra qual é. Com o pacote
        // ORT presente e sem pacote NPU/QAIRT, só a CPU (Onnx RT) fica pronta.
        val sóCpu = WhisperLocalRoutes.packagesFor(turbo, PreviewBlockRoute.ORT_CPU)
            .associate { it.id to WhisperPackageState.PRESENTE }
        val decisoesSoCpu = WhisperLocalRoutes.decideAll(turbo, facts(sóCpu))
        assertEquals(1, decisoesSoCpu.count { it.status == WhisperRouteStatus.PRONTA })
        val escolhaUnica = WhisperLocalRoutes.choose(turbo, decisoesSoCpu, storedRouteId = null)
        assertEquals(WhisperRouteChoiceStatus.USAR, escolhaUnica.status)
        assertEquals(PreviewBlockRoute.ORT_CPU, escolhaUnica.route)
        assertEquals("CPU (Onnx RT)", escolhaUnica.displayName)
        assertTrue(escolhaUnica.reason.contains("CPU (Onnx RT)"))

        // Mais de uma rota pronta e nenhuma escolhida: pede escolha, sem sugerir.
        val todas = WhisperLocalRoutes.packagesFor(turbo, PreviewBlockRoute.ORT_HYBRID)
            .associate { it.id to WhisperPackageState.PRESENTE }
        val decisoesTodas = WhisperLocalRoutes.decideAll(turbo, facts(todas))
        assertTrue(decisoesTodas.count { it.status == WhisperRouteStatus.PRONTA } > 1)
        val escolha = WhisperLocalRoutes.choose(turbo, decisoesTodas, storedRouteId = null)
        assertEquals(WhisperRouteChoiceStatus.PEDIR_ESCOLHA, escolha.status)
        assertNull(escolha.route)
        assertNull(escolha.displayName)
        assertTrue(escolha.reason.contains("mais de uma rota pronta"))

        // Rota gravada pronta: ela é usada.
        val gravada = WhisperLocalRoutes.choose(
            turbo, decisoesTodas, storedRouteId = PreviewBlockRoute.ORT_NPU.id,
        )
        assertEquals(WhisperRouteChoiceStatus.USAR, gravada.status)
        assertEquals(PreviewBlockRoute.ORT_NPU, gravada.route)

        // Rota gravada deixou de estar pronta (só a CPU tem pacote, gravada era
        // ORT NPU): fica indisponível, com o motivo, SEM trocar para a CPU.
        val quebrada = WhisperLocalRoutes.choose(
            turbo, decisoesSoCpu, storedRouteId = PreviewBlockRoute.ORT_NPU.id,
        )
        assertEquals(WhisperRouteChoiceStatus.INDISPONIVEL, quebrada.status)
        assertEquals(PreviewBlockRoute.ORT_NPU, quebrada.route)
        assertTrue(quebrada.reason.contains("rota gravada indisponível"))
        assertFalse(quebrada.reason.contains("CPU (Onnx RT)"))
        assertTrue(decisoesSoCpu.any { it.route == PreviewBlockRoute.ORT_CPU && it.status == WhisperRouteStatus.PRONTA })

        // Rota gravada desconhecida também não escolhe outra.
        val desconhecida = WhisperLocalRoutes.choose(turbo, decisoesTodas, storedRouteId = "rota-x")
        assertEquals(WhisperRouteChoiceStatus.INDISPONIVEL, desconhecida.status)
        assertNull(desconhecida.route)
        assertTrue(desconhecida.reason.contains("não reconhecida"))

        // Nenhuma rota pronta.
        val nenhuma = WhisperLocalRoutes.choose(turbo, WhisperLocalRoutes.decideAll(turbo, facts()), null)
        assertEquals(WhisperRouteChoiceStatus.INDISPONIVEL, nenhuma.status)
        assertEquals("falta instalar uma rota para ${turbo.title}", nenhuma.reason)
    }

    @Test
    fun incompativelPorSocDesconhecidoOuSdkAntigoEHybridoRecusadoNoSm8850() {
        val all = allPresentFor(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU)
        val sm8850 = WhisperLocalRoutes.decide(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU,
            facts(all, soc = "SM8850", mfr = "QTI"),
        )
        // INT-26 — SM8850 deixou de ser "desligado": o pacote próprio (v81)
        // torna a rota NPU pronta quando todos os pacotes estão presentes.
        assertEquals(WhisperRouteStatus.PRONTA, sm8850.status)
        // A rota híbrida NPU→CPU do turbo NÃO entra no SM8850.
        val hibrido = WhisperLocalRoutes.decide(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_HYBRID,
            facts(all, soc = "SM8850", mfr = "QTI"),
        )
        assertEquals(WhisperRouteStatus.INCOMPATIVEL, hibrido.status)
        assertTrue(hibrido.reason.contains("híbrida"))
        val desconhecido = WhisperLocalRoutes.decide(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU,
            facts(all, soc = "XYZ999", mfr = "QTI"),
        )
        assertTrue(desconhecido.reason.contains("não reconhecido"))
        val antigo = WhisperLocalRoutes.decide(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU,
            facts(all, sdk = 30),
        )
        assertTrue(antigo.reason.contains("Android 12"))
        // Compativel com SoC/marca boas: presente => PRONTA.
        val pronto = WhisperLocalRoutes.decide(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU, facts(all))
        assertEquals(WhisperRouteStatus.PRONTA, pronto.status)
        assertNotNull(pronto.reason)
    }
}
