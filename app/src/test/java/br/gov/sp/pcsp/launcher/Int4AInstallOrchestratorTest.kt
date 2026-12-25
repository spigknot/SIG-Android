package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-4A §5.1 — unitários do **orquestrador único** da instalação:
 * ordem, falha no meio, cancelamento, retomada e pacote já íntegro, além da
 * conferência final dos fatos ("rota só pronta se estiver").
 */
class Int4AInstallOrchestratorTest {

    private fun pkg(
        id: String,
        kind: WhisperPackageKind,
        state: WhisperPackageState = WhisperPackageState.AUSENTE,
        bytes: Long = 10L,
    ) = WhisperInstallPackage(id, kind, "Pacote $id", shared = false, state = state, bytes = bytes)

    private fun plan(
        packages: List<WhisperInstallPackage>,
        compatible: Boolean = true,
    ) = WhisperInstallPlan(
        model = WhisperLocalModel.TINY,
        route = PreviewBlockRoute.WHISPER_CPP,
        compatible = compatible,
        reason = if (compatible) "pronta" else "incompatível: teste",
        packages = packages,
    )

    private class Recorder : WhisperInstallOrchestrator.PackageInstaller {
        val calls = ArrayList<String>()
        var outcome: (WhisperInstallPackage) -> WhisperInstallOrchestrator.StepOutcome = {
            WhisperInstallOrchestrator.StepOutcome.Ok
        }
        var onInstall: (WhisperInstallPackage) -> Unit = {}

        override fun install(
            pkg: WhisperInstallPackage,
            cancel: () -> Boolean,
            progress: (Int, String) -> Unit,
        ): WhisperInstallOrchestrator.StepOutcome {
            calls += pkg.id
            onInstall(pkg)
            progress(50, "metade")
            return outcome(pkg)
        }
    }

    private fun orchestrator(recorder: Recorder) = WhisperInstallOrchestrator(
        WhisperPackageKind.entries.associateWith { recorder }
    )

    @Test
    fun percorreNaOrdemDoPlanoEPedeProgresso() {
        val r = Recorder()
        val labels = ArrayList<String>()
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE), pkg("b", WhisperPackageKind.GGML), pkg("c", WhisperPackageKind.QAIRT))),
            progress = { label, _ -> labels += label },
        )
        assertEquals(WhisperInstallOrchestrator.Status.DONE, result.status)
        assertEquals(listOf("a", "b", "c"), r.calls)
        assertEquals(listOf("a", "b", "c"), result.completed)
        assertTrue("progresso agregado aparece", labels.isNotEmpty())
        assertTrue("o rótulo diz o pacote", labels.any { it.contains("Pacote a") })
    }

    @Test
    fun falhaNoMeioParaAFilaEMantemOsAnteriores() {
        val r = Recorder()
        r.outcome = { p ->
            if (p.id == "b") WhisperInstallOrchestrator.StepOutcome.Failed("sem rede")
            else WhisperInstallOrchestrator.StepOutcome.Ok
        }
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE), pkg("b", WhisperPackageKind.GGML), pkg("c", WhisperPackageKind.QAIRT))),
        )
        assertEquals(WhisperInstallOrchestrator.Status.FAILED, result.status)
        assertEquals(listOf("a"), result.completed)
        assertEquals("b", result.stoppedAt)
        assertEquals("não tenta o terceiro", listOf("a", "b"), r.calls)
        assertTrue("motivo legível: ${result.message}", result.message.contains("sem rede"))
        assertTrue(result.message.contains("Pacote b"))
    }

    @Test
    fun cancelarEntrePacotesMantemOsConcluidosEPara() {
        val r = Recorder()
        var cancelled = false
        r.onInstall = { p -> if (p.id == "a") cancelled = true }
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE), pkg("b", WhisperPackageKind.GGML), pkg("c", WhisperPackageKind.QAIRT))),
            cancel = { cancelled },
        )
        assertEquals(WhisperInstallOrchestrator.Status.CANCELLED, result.status)
        assertEquals(listOf("a"), result.completed)
        assertEquals("b", result.stoppedAt)
        assertEquals(listOf("a"), r.calls)
    }

    @Test
    fun cancelarDuranteUmPacoteQueAceitaCancelamentoParaSemConcluir() {
        val r = Recorder()
        r.outcome = { p ->
            if (p.id == "b") WhisperInstallOrchestrator.StepOutcome.Cancelled
            else WhisperInstallOrchestrator.StepOutcome.Ok
        }
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE), pkg("b", WhisperPackageKind.GGML), pkg("c", WhisperPackageKind.QAIRT))),
        )
        assertEquals(WhisperInstallOrchestrator.Status.CANCELLED, result.status)
        assertEquals(listOf("a"), result.completed)
        assertEquals(listOf("a", "b"), r.calls)
    }

    @Test
    fun retomadaSoPedAOQueFalta() {
        val r = Recorder()
        val facts = WhisperRouteFacts(
            abi = "x86_64", sdkInt = 35, socModel = null, socManufacturer = null,
            packageStates = mapOf(
                "native" to WhisperPackageState.PRESENTE,
                "silero" to WhisperPackageState.PRESENTE,
                "ggml:tiny" to WhisperPackageState.AUSENTE,
            ),
        )
        val packageFacts = mapOf(
            "native" to WhisperPackageFact(WhisperPackageState.PRESENTE, 100L),
            "silero" to WhisperPackageFact(WhisperPackageState.PRESENTE, 0L),
            "ggml:tiny" to WhisperPackageFact(WhisperPackageState.AUSENTE, 70L),
        )
        val p = WhisperInstallPlanner.forRoute(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, facts, packageFacts)
        val result = orchestrator(r).run(plan = p)
        assertEquals(WhisperInstallOrchestrator.Status.DONE, result.status)
        assertEquals("baixa só o que falta", listOf("ggml:tiny"), r.calls)
        assertEquals(listOf("ggml:tiny"), result.completed)
    }

    @Test
    fun pacoteJaIntegroNaoChamaInstaladorEConfereOsFatos() {
        val r = Recorder()
        var verified = 0
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE, WhisperPackageState.PRESENTE))),
            verify = { verified += 1; null },
        )
        assertEquals(WhisperInstallOrchestrator.Status.DONE, result.status)
        assertTrue("nada a instalar", r.calls.isEmpty())
        assertEquals(1, verified)
        assertTrue(result.message.contains("já estava íntegro"))
    }

    @Test
    fun rotaNaoFicaProntaSeOsFatosDepoisDizemQueNao() {
        val r = Recorder()
        val result = orchestrator(r).run(
            plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE))),
            verify = { "a rota não ficou pronta depois de instalar: falta Silero" },
        )
        assertEquals(WhisperInstallOrchestrator.Status.FAILED, result.status)
        assertEquals(listOf("a"), result.completed)
        assertTrue(result.message.contains("não ficou pronta"))
    }

    @Test
    fun rotaIncompativelNaoBaixaNada() {
        val r = Recorder()
        val result = orchestrator(r).run(plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE)), compatible = false))
        assertEquals(WhisperInstallOrchestrator.Status.FAILED, result.status)
        assertTrue(r.calls.isEmpty())
        assertTrue(result.message.contains("incompatível"))
    }

    @Test
    fun excecaoDeUmInstaladorViraFalhaComMotivo() {
        val r = Recorder()
        r.outcome = { throw IllegalStateException("disco cheio") }
        val result = orchestrator(r).run(plan = plan(listOf(pkg("a", WhisperPackageKind.NATIVE))))
        assertEquals(WhisperInstallOrchestrator.Status.FAILED, result.status)
        assertTrue(result.message.contains("disco cheio"))
        assertFalse(result.completed.contains("a"))
    }
}
