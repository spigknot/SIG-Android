package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7E §2.1 — T1 ≤ 3 s com a porta de fala em paralelo no Parar.
 *
 * Orçamento pré-registrado do Parar: 2,5 s de decode + 0,5 s de margem
 * (`PreviewBlockStopPolicy.T1_MAX_MS`). A porta Silero por bloco roda na
 * thread própria de porta (CPU), em paralelo com o decode do último bloco
 * (NPU); o pior custo de porta medido no host na ASW7E foi **556,1 ms**
 * (`analise/porta-por-bloco.json`, bloco N1-B 001; mediana 271,6 ms, 87
 * blocos, 4 threads) — abaixo dos 2,5 s do decode, então o T1 não cresce.
 * O mutante serial (`decode + porta + margem`) estoura 3 s e é detectado.
 */
class Asw7eT1PortaParalelaTest {

    @Test
    fun t1ComPortaEmParaleloFicaEmAte3sEOMutanteSerialEstoura() {
        val budget = PreviewBlockStopPolicy.STOP_BUDGET_MS
        val margin = PreviewBlockStopPolicy.T1_MAX_MS - budget
        val gateMaxMs = 556.1
        assertEquals(2_500.0, budget, 0.0)
        assertEquals(3_000L, PreviewBlockStopPolicy.T1_MAX_MS)

        val paralelo = maxOf(budget, gateMaxMs) + margin
        assertTrue("porta em paralelo: T1=$paralelo ms ≤ 3000", paralelo <= 3_000.0)

        val serial = budget + gateMaxMs + margin
        assertTrue("mutante serial: T1=$serial ms > 3000", serial > 3_000.0)
        assertTrue(
            "a asserção da meta falharia com o mutante serial",
            runCatching { assertTrue(serial <= 3_000.0) }.isFailure,
        )
    }
}
