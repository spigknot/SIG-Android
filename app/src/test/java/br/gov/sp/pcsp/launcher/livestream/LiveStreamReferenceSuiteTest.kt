package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * ASW4 — suíte JVM portada da linha PC, executada como testes unitários do app.
 *
 * Um teste por caso (JUnit 4 `Parameterized`): a suíte de referência roda uma
 * única vez para produzir os casos e cada caso vira um teste com nome próprio.
 * Assim, um mutante que quebra uma regra falha **o caso correspondente**, e o
 * relatório do Gradle diz qual regra caiu — não um "340/340" opaco.
 *
 * Fontes portadas (cópia com `package` do app e sem `main`):
 * - `RefAsW1Suite.kt` — 340 casos ASW1 (ASW1ZB + F1–F4 da ASW3F, mutantes e
 *   propriedades);
 * - `RefAsW3FSuite.kt` — os cinco casos focais F1/F2/F2m/F3/F4;
 * - `RefSimulator.kt` — simulador determinístico usado pelos SIMs.
 */
@RunWith(Parameterized::class)
class LiveStreamReferenceSuiteTest(private val param: RefCaseParam) {

    @Test
    fun caso() {
        assertEquals(
            "CASO=${param.id} esperado=${param.caso.expected} observado=${param.caso.observed} motivo=${param.caso.note}",
            "PASS",
            param.caso.verdict,
        )
    }

    /** Caso da suíte + id prefixado pelo conjunto (ASW1/ASW3F). */
    data class RefCaseParam(val id: String, val caso: CaseResult) {
        override fun toString(): String = id
    }

    companion object {
        /** Fixture ASW0B do caso REPRO, empacotada em `src/test/resources` (SHA-256 pinado na suíte). */
        private fun reproPath(): String? {
            val url = LiveStreamReferenceSuiteTest::class.java.getResource("/asw0b/resultados-asw0b.json")
                ?: return null
            return File(url.toURI()).absolutePath
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun casos(): List<RefCaseParam> {
            val asw1 = runAllReferenceCases(reproPath()).map { RefCaseParam("ASW1:${it.id}", it) }
            val asw3f = runAllAsw3fChecks().map { RefCaseParam("ASW3F:${it.id}", it) }
            return asw1 + asw3f
        }
    }
}
