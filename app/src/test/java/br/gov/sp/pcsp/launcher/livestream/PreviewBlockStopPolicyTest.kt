package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.5 — regra pré-registrada do Parar: orçamento de 2,5 s de estimativa
 * (alvo T1 ≤ 3,0 s), corte no quadro de menor energia, partes que cabem e cauda
 * não decodificada marcada como parcial. Nenhuma parte pode ultrapassar o
 * orçamento; a partição cobre o bloco aberto inteiro.
 */
class PreviewBlockStopPolicyTest {

    private fun segmenterComBaixaEnergia(totalSamples: Int, lowFrame: Long): PreviewBlockSegmenter {
        val s = PreviewBlockSegmenter()
        val bytes = ByteArray(totalSamples * 2)
        for (i in 0 until totalSamples) {
            val v = if (i / 320 == lowFrame.toInt()) 0 else 8_000
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        s.feed(bytes)
        return s
    }

    private fun assertCover(plan: PreviewStopPlan) {
        assertTrue(plan.parts.isNotEmpty())
        assertEquals(plan.openWsSample, plan.parts.first().wsSample)
        assertEquals(plan.openWeSample, plan.parts.last().weSample)
        for (i in 1 until plan.parts.size) assertEquals(plan.parts[i - 1].weSample, plan.parts[i].wsSample)
        for (p in plan.parts) assertTrue(p.weSample > p.wsSample)
    }

    @Test
    fun semRiscoDecodificaBlocoInteiro() {
        val s = PreviewBlockSegmenter()
        val total = 5 * 16_000
        s.feed(ByteArray(total * 2))
        val plan = PreviewBlockStopPolicy.plan(
            openWsSample = 0, openWeSample = total.toLong(), inFlightRemainingMs = 0.0,
            minEnergyCut = { ws, we, max -> s.minEnergyCut(ws, we, max) },
        )
        assertFalse(plan.split)
        assertEquals(1, plan.parts.size)
        assertTrue(plan.parts[0].decode)
        assertTrue(plan.skippedParts.isEmpty())
        assertTrue(plan.totalEstimateMs <= PreviewBlockStopPolicy.STOP_BUDGET_MS + 0.001)
        assertCover(plan)
    }

    @Test
    fun piorCasoEmVooMaisUltimoPassaDe25sDivideNoPontoDeMenorEnergia() {
        // 20 s aberto + 1,55 s em voo estimado: 1,55 + est(20 s) > 2,5 s.
        val total = 20 * 16_000
        val lowFrame = 100L // 2,0 s: quadro de menor energia dentro do prefixo que cabe
        val s = segmenterComBaixaEnergia(total, lowFrame)
        val plan = PreviewBlockStopPolicy.plan(
            openWsSample = 0, openWeSample = total.toLong(), inFlightRemainingMs = 1_550.0,
            minEnergyCut = { ws, we, max -> s.minEnergyCut(ws, we, max) },
        )
        assertTrue(plan.split)
        assertTrue("há parte não decodificada marcada", plan.skippedParts.isNotEmpty())
        assertTrue(plan.decodeParts.isNotEmpty())
        assertEquals("corte no quadro de menor energia", lowFrame * 320L, plan.decodeParts.first().weSample)
        assertCover(plan)
        assertTrue(
            "estimativa total ${plan.totalEstimateMs} <= 2500",
            plan.totalEstimateMs <= PreviewBlockStopPolicy.STOP_BUDGET_MS + 0.001,
        )
        assertTrue("alvo T1 de 3 s", plan.totalEstimateMs <= PreviewBlockStopPolicy.T1_MAX_MS)
    }

    @Test
    fun orcamentoTetoDoCasoEmVooCobreOAbertoInteiro() {
        val total = 20 * 16_000
        val s = segmenterComBaixaEnergia(total, 0L)
        val plan = PreviewBlockStopPolicy.plan(
            openWsSample = 0, openWeSample = total.toLong(), inFlightRemainingMs = 1_676.0,
            minEnergyCut = { ws, we, max -> s.minEnergyCut(ws, we, max) },
        )
        assertCover(plan)
        assertTrue(plan.totalEstimateMs <= PreviewBlockStopPolicy.STOP_BUDGET_MS + 0.001)
    }

    @Test
    fun estimadorCobreOs36CustosMedidosDaASW6B5() {
        // (duração em amostras, custo medido em ms) dos 36 blocos `arquivo` C20-X0
        // da ASW6B5; a duração é derivada das geometrias pinadas (pad 0).
        val measured = listOf(
            79_680L to 670.0, 108_800L to 644.0, 117_760L to 609.0, 101_440L to 635.0,
            109_440L to 693.0, 115_200L to 691.0, 100_800L to 677.0, 113_920L to 672.0,
            103_360L to 664.0, 111_680L to 716.0, 114_560L to 661.0, 100_800L to 663.0,
            113_280L to 652.0, 111_360L to 612.0, 111_680L to 672.0, 112_000L to 647.0,
            93_760L to 643.0, 116_480L to 667.0, 140_480L to 758.0, 317_120L to 1548.0,
            114_560L to 705.0, 106_240L to 648.0, 165_120L to 743.0, 122_240L to 676.0,
            309_120L to 1073.0, 109_440L to 711.0, 32_000L to 519.0, 212_160L to 774.0,
            249_600L to 902.0, 176_640L to 798.0, 152_000L to 782.0, 91_520L to 609.0,
            115_200L to 666.0, 213_440L to 870.0, 176_640L to 794.0, 60_480L to 549.0,
        )
        assertEquals(36, measured.size)
        assertEquals(4_800_000L, measured.sumOf { it.first })
        for ((dur, cost) in measured) {
            val est = PreviewBlockCosts.estimateMs(dur)
            assertTrue("dur=$dur: est=$est >= medido=$cost", est >= cost - 1e-6)
        }
    }

    @Test
    fun estimadorEConservadorEMonotonicoAte20s() {
        var prev = 0.0
        var w = 0.5
        while (w <= 20.0) {
            val e = PreviewBlockCosts.estimateMs((w * 16_000).toLong())
            assertTrue("monotônico em ${w}s", e >= prev - 1e-6)
            prev = e
            w += 0.25
        }
        assertTrue(PreviewBlockCosts.estimateMs(20L * 16_000) >= 1_548.0)
    }
}
