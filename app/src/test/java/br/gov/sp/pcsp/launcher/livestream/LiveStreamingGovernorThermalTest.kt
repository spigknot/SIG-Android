package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.5 — **governador térmico calibrado pelo `thermalHeadroom` medido**.
 *
 * O que o aparelho mostrou (ASW5, PJA110, 16/12/2026): o headroom cruzou 0,85
 * com 92–128 s de antecedência sobre o `thermalStatus 3` e **nunca chegou a
 * 1,0** (máximos 0,9560/0,9261/0,9421 nas três sessões). Com o limiar de troca
 * em 1,0 — a semântica do Android — a proteção de cadência nunca disparava:
 * as três sessões terminaram em `ERROR`/`PARTIAL` no estrangulamento.
 *
 * Curvas abaixo: **dados reais** do recibo de cadência (`cadence[].headroom` /
 * `cadence[].thermal_status`) das três sessões, no tempo de áudio da passada
 * (`we_ms`). Formato `t_s|headroom|thermal_status`.
 *
 * Calibração declarada: um aparelho (PJA110) e um dia. Trocar 0,85/0,80 exige
 * nova medição, não opinião.
 */
class LiveStreamingGovernorThermalTest {

    /** EQUILIBRADO (`c3-asw5-sessao-balanco`): máximo 0,956; ≥0,85 em 118,9 s. */
    private val curvaBalanco = listOf(
        "1.0|0.583|0", "32.9|0.6563|0", "36.9|0.6501|0", "42.9|0.7199|0", "54.9|0.7244|0",
        "60.3|0.7289|0", "60.9|0.8194|0", "62.9|0.8197|0", "64.9|0.8186|0", "65.0|0.8161|0",
        "69.0|0.8134|0", "70.2|0.7851|0", "71.0|0.8104|0", "73.0|0.8077|0", "80.4|0.8045|0",
        "82.4|0.8028|0", "84.4|0.8037|0", "86.4|0.8056|0", "86.4|0.8069|0", "86.4|0.8083|0",
        "86.4|0.8081|0", "96.9|0.8069|0", "100.2|0.7798|0", "100.2|0.7769|0", "100.2|0.7736|0",
        "108.9|0.7711|0", "111.8|0.7674|0", "118.9|0.8729|0", "130.1|0.9226|0", "140.1|0.9187|0",
        "149.9|0.9148|0", "153.4|0.9099|0", "159.5|0.8424|0", "171.5|0.8397|0", "175.0|0.8373|0",
        "177.0|0.8347|0", "239.3|0.9338|0", "249.5|0.956|0",
    ).joinToString(",")

    /** RÁPIDO (`c3-asw5-sessao-rapido`): máximo 0,9261; ≥0,85 em 99,4 s. */
    private val curvaRapido = listOf(
        "9.1|0.6332|0", "29.9|0.6339|0", "33.8|0.642|0", "35.1|0.6453|0", "41.6|0.6767|0",
        "49.4|0.7085|0", "52.0|0.7213|0", "59.3|0.7519|0", "61.7|0.7548|0", "74.7|0.795|0",
        "99.4|0.8925|0", "106.1|0.9128|0", "112.9|0.9137|0", "119.2|0.9196|0", "124.8|0.9261|0",
    ).joinToString(",")

    /** LONGO (`c3-asw5-sessao-longo`): máximo 0,9421; ≥0,85 em 143,7 s. */
    private val curvaLongo = listOf(
        "23.4|0.6337|0", "48.5|0.6772|0", "55.0|0.6934|0", "70.9|0.7261|0", "72.0|0.7308|0",
        "83.2|0.7525|0", "85.7|0.7567|0", "88.2|0.7591|0", "91.7|0.7659|0", "111.2|0.809|0",
        "143.7|0.8748|0", "157.4|0.8726|0", "164.2|0.8713|0", "168.3|0.8667|0", "170.2|0.8744|0",
        "172.2|0.8762|0", "187.7|0.8784|0", "187.8|0.8808|0", "196.6|0.8847|0", "197.4|0.8979|0",
        "211.4|0.9018|0", "211.4|0.9108|0", "213.4|0.9058|0", "214.8|0.9137|0", "224.7|0.9157|0",
        "234.6|0.8757|0", "244.6|0.8779|0", "253.5|0.8819|0", "254.6|0.9421|0", "264.3|0.9386|0",
        "274.2|0.9356|0", "276.8|0.9317|0", "279.3|0.9242|0",
    ).joinToString(",")

    private data class Amostra(val tS: Double, val headroom: Double, val status: Int)

    private fun curva(bruta: String): List<Amostra> = bruta.trim().split(",").map { p ->
        val c = p.split("|")
        Amostra(c[0].toDouble(), c[1].toDouble(), c[2].toInt())
    }

    private val rotaR1 = LiveRouteCost(900L, "R1")

    /** Primeira decisão com proteção (`thermal_limite`) e o passo efetivo. */
    private fun primeiraTroca(
        curva: List<Amostra>,
        perfil: LiveCadenceProfile,
        limiarOverride: Double? = null,
        legadoThermal: Boolean = false,
    ): Pair<Amostra, LiveCadenceDecision>? {
        for (a in curva) {
            val leitura = LiveThermalReading(
                skinC = null,
                thermalStatus = a.status,
                source = "headroom",
                headroom = a.headroom,
            )
            val limiteEfetivo = if (limiarOverride == null) leitura.atLimit
            else (leitura.skinC != null && leitura.skinC >= LIVE_SKIN_LIMIT_C) ||
                (leitura.headroom != null && leitura.headroom >= limiarOverride) ||
                leitura.thermalStatus >= LIVE_THERMAL_STATUS_SEVERE
            if (!limiteEfetivo) {
                // Mesmo fora da proteção, o aviso tem de vir antes.
                continue
            }
            return a to LiveStreamingGovernor.decide(
                perfil, rotaR1, leitura, adaptiveStepMs = 1_000L, legacyAtLimitRule = legadoThermal,
            )
        }
        return null
    }

    /**
     * VERMELHO (antes, limiar 1,0): nenhuma troca na curva inteira.
     * VERDE (0,85): o Equilibrado troca para G2 por volta do cruzamento medido.
     */
    @Test
    fun equilibradoTrocaParaG2NoCruzamentoDe085ENaoNoEstrangulamento() {
        val curva = curva(curvaBalanco)
        val mutante = primeiraTroca(curva, LiveCadenceProfile.BALANCED, limiarOverride = LIVE_THERMAL_HEADROOM_LIMIT)
        assertEquals("com o limiar 1,0 de antes NÃO há troca nenhuma (máx 0,956)", null, mutante)

        val (amostra, decisao) = primeiraTroca(curva, LiveCadenceProfile.BALANCED)!!
        assertEquals("thermal_limite", decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.BALANCED, decisao.effective)
        assertEquals("G2 = 1,75 s", LiveCadenceProfile.BALANCED.stepMs, decisao.stepMs)
        assertTrue("troca em ${amostra.tS} s (esperado ~118–128 s)", amostra.tS in 110.0..130.0)
        assertTrue("a troca é ANTES do pico de estrangulamento", amostra.tS < 240.0)
        assertEquals(0.8729, amostra.headroom, 1e-9)
        assertEquals("o aparelho nunca chegou a 1,0", 0.956, curva.maxOf { it.headroom }, 1e-9)
    }

    @Test
    fun rapidoELongoTambemTrocamNoCruzamentoDe085() {
        val (aRapido, dRapido) = primeiraTroca(curva(curvaRapido), LiveCadenceProfile.FAST)!!
        assertEquals("thermal_limite", dRapido.adjustedBy)
        assertTrue("Rápido troca em ${aRapido.tS} s", aRapido.tS in 90.0..110.0)
        assertEquals(
            "ASW6A §5.2: o Rápido vai primeiro para G2 (1,75 s)",
            LiveCadenceProfile.BALANCED.stepMs, dRapido.stepMs,
        )
        val (aRapidoLegado, dRapidoLegado) = primeiraTroca(
            curva(curvaRapido), LiveCadenceProfile.FAST, legadoThermal = true,
        )!!
        assertEquals("a regra antiga ia direto a G3", LiveCadenceProfile.LONG.stepMs, dRapidoLegado.stepMs)
        assertEquals(aRapido.tS, aRapidoLegado.tS, 1e-9)
        // A curva ASW5B do Rápido chega a 0,9261; aí o sinal de piora escala a G3.
        val piora = curva(curvaRapido).first { it.headroom >= LIVE_THERMAL_HEADROOM_LONG }
        assertEquals(
            "headroom >= 0,92 escala para G3",
            LiveCadenceProfile.LONG.stepMs,
            LiveStreamingGovernor.decide(
                LiveCadenceProfile.FAST, rotaR1,
                LiveThermalReading(headroom = piora.headroom, thermalStatus = piora.status, source = "headroom"),
            ).stepMs,
        )

        val (aLongo, dLongo) = primeiraTroca(curva(curvaLongo), LiveCadenceProfile.LONG)!!
        assertEquals("thermal_limite", dLongo.adjustedBy)
        assertTrue("Longo troca em ${aLongo.tS} s", aLongo.tS in 135.0..150.0)
        assertEquals(null, primeiraTroca(curva(curvaLongo), LiveCadenceProfile.LONG, limiarOverride = 1.0))
    }

    /** O aviso (0,80) chega ANTES da troca (0,85) — os dois valores são declarados. */
    @Test
    fun avisoEm080VemAntesDaTrocaEm085() {
        val curva = curva(curvaBalanco)
        val primeiroAviso = curva.first { it.headroom >= LIVE_THERMAL_HEADROOM_WARN }
        val troca = curva.first { it.headroom >= LIVE_THERMAL_HEADROOM_SWAP }
        assertEquals(60.9, primeiroAviso.tS, 1e-9)
        assertEquals(118.9, troca.tS, 1e-9)
        assertTrue("aviso antes da troca", primeiroAviso.tS < troca.tS)
        assertEquals(0.80, LIVE_THERMAL_HEADROOM_WARN, 1e-9)
        assertEquals(0.85, LIVE_THERMAL_HEADROOM_SWAP, 1e-9)
        val decisaoAviso = LiveStreamingGovernor.decide(
            LiveCadenceProfile.BALANCED,
            rotaR1,
            LiveThermalReading(headroom = 0.8194, source = "headroom"),
            adaptiveStepMs = 1_000L,
        )
        assertEquals("thermal_aviso", decisaoAviso.adjustedBy)
        assertEquals("o aviso NÃO troca a cadência", LiveCadenceProfile.BALANCED, decisaoAviso.effective)
        assertTrue("segue no autopaced G0 (não vira G2)", decisaoAviso.adaptive)
        assertEquals("passo adaptativo preservado", 1_000L, decisaoAviso.stepMs)
    }

    /** O status severo continua sendo a TRAVA FINAL, mesmo com headroom baixo. */
    @Test
    fun statusSeveroSegueSendoTravaFinalMesmoComHeadroomBaixo() {
        val leitura = LiveThermalReading(headroom = 0.50, thermalStatus = LIVE_THERMAL_STATUS_SEVERE, source = "status")
        assertTrue(leitura.atLimit)
        val d = LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, rotaR1, leitura)
        assertEquals("thermal_limite", d.adjustedBy)
        assertNotNull(d.reason)
        // Pele acima do limite também trava, independentemente do headroom.
        assertTrue(LiveThermalReading(skinC = LIVE_SKIN_LIMIT_C + 0.1, headroom = 0.10).atLimit)
        // E abaixo dos limiares nada acontece.
        val calmo = LiveThermalReading(headroom = 0.79, thermalStatus = 0, source = "headroom")
        assertTrue(!calmo.atLimit && !calmo.warn)
    }
}
