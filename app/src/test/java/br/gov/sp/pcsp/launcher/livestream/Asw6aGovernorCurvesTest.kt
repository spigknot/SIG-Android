package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW6A §5.2 — governador com as **curvas reais de headroom** das ASW5D, ASW5G,
 * ASW5H e ASW5I. Calibração de um único aparelho (PJA110), um dia; trocar limiares
 * exige nova medição.
 *
 * As curvas são amostras reais (não valores inventados): ASW5D usa
 * `thermal_sample.headroom/status`; ASW5G/H/I usam
 * `live_stream_pass_receipt.headroom/thermal_status`. Para caber no teste, cada
 * curva mantém todas as travessias de 0,80/0,85/0,92, o pico e uma amostragem
 * uniforme; os tempos são relativos ao primeiro ponto.
 */
class Asw6aGovernorCurvesTest {

    private val rotaR1 = LiveRouteCost(900L, "R1")

    private data class Ponto(val t: Double, val headroom: Double, val status: Int)

    private fun pontos(bruta: String): List<Ponto> = bruta.trim().split(",").map { s ->
        val c = s.split("|")
        Ponto(c[0].toDouble(), c[1].toDouble(), c[2].toInt())
    }

    private fun leitura(p: Ponto) = LiveThermalReading(
        skinC = null, thermalStatus = p.status, source = "headroom", headroom = p.headroom,
    )

    // ASW5D — thermal_sample (curva relativa; t em s)
    private val dRapido = "0.00|0.6343|0,36.23|0.6438|0,43.26|0.6722|0,50.31|0.7027|0,57.36|0.7289|0,64.40|0.7483|0,71.43|0.7682|0,78.46|0.7879|0,83.49|0.7992|0,84.49|0.8035|0,85.50|0.8054|0,92.55|0.8330|0,94.58|0.8474|0,95.58|0.8544|0,96.58|0.8607|0,99.59|0.8764|0,106.62|0.8930|0,113.66|0.9029|0,124.81|0.9101|0,131.87|0.9171|0,133.87|0.9193|0,134.89|0.9200|0,135.89|0.9212|0,137.91|0.9229|0,138.91|0.9247|3,139.92|0.9254|3,145.98|0.9361|3,153.05|0.9681|3,155.07|0.9768|3"
    private val dEquilibrado = "0.00|0.6157|0,37.18|0.6287|0,45.23|0.6722|0,53.26|0.7166|0,61.29|0.7498|0,69.33|0.7792|0,74.35|0.7967|0,75.36|0.8018|0,76.37|0.8087|0,77.37|0.8123|0,85.42|0.8368|0,88.44|0.8500|0,89.44|0.8531|0,90.45|0.8542|0,95.48|0.8573|0,103.55|0.8616|0,111.59|0.8702|0,119.65|0.8868|0,127.71|0.9036|0,135.77|0.9166|0,136.78|0.9193|0,137.79|0.9226|0,138.80|0.9259|0,143.83|0.9464|0,153.90|0.9517|0,159.94|0.9543|0,160.95|0.9552|3,161.95|0.9560|3,170.09|0.9676|3,178.15|0.9826|3,185.20|0.9918|3"
    private val dLongo = "0.00|0.5526|0,45.26|0.5793|0,60.37|0.6175|0,75.46|0.6503|0,90.55|0.6755|0,105.65|0.7045|0,120.74|0.7817|0,123.75|0.7973|0,124.76|0.8014|0,125.77|0.8052|0,135.83|0.8083|0,153.93|0.8132|0,170.04|0.7954|0,185.12|0.7977|0,200.23|0.7597|0,215.36|0.7769|0,230.45|0.7680|0,245.54|0.7977|0,261.64|0.7926|0,276.70|0.7975|0,291.79|0.8179|0,301.85|0.8457|0,306.91|0.8355|0,319.01|0.8075|0"
    // ASW5G — pass receipts
    private val gRapido = "0.00|0.6463|0,19.50|0.6469|0,22.10|0.6475|0,23.40|0.6491|0,24.70|0.6517|0,27.30|0.6619|0,31.20|0.6810|0,41.60|0.7244|0,50.50|0.7565|0,58.40|0.7792|0,61.80|0.7875|0,63.80|0.7922|0,67.70|0.8022|0,82.00|0.8308|0"
    private val gEquilibrado = "0.00|0.5907|0"
    private val gLongo = "0.00|0.5636|0,58.70|0.6727|0,127.50|0.7397|0,173.27|0.7860|0,175.27|0.7939|0,175.27|0.7977|0,175.27|0.8022|0,175.27|0.8085|0,175.27|0.8159|0,176.14|0.8258|0,208.42|0.8194|0,230.10|0.7939|0,237.58|0.8314|0,276.60|0.8720|0"
    // ASW5H — pass receipts
    private val hRapido = "0.00|0.6418|0,39.00|0.6647|0,48.10|0.7009|0,57.20|0.7312|0,66.00|0.7572|0,74.90|0.7864|0,78.80|0.7977|0,80.10|0.8005|0,81.40|0.8028|0,84.00|0.8098|0,93.10|0.8317|0,102.20|0.8478|0,103.50|0.8500|0,106.00|0.8589|0,108.50|0.8645|0,118.50|0.8794|0,136.00|0.8939|0,156.00|0.8733|0,173.50|0.8609|0,191.00|0.8573|0,207.50|0.8536|0,230.20|0.8511|0,246.54|0.8642|0,254.10|0.8627|0,262.70|0.8812|0,298.70|0.8777|0"
    private val hEquilibrado = "0.00|0.5986|0,36.00|0.6112|0,44.00|0.6581|0,52.40|0.7055|0,61.20|0.7363|0,70.50|0.7707|0,79.60|0.7967|0,81.60|0.8024|0,82.60|0.8050|0,88.70|0.8227|0,97.50|0.8437|0,100.70|0.8500|0,102.50|0.8522|0,104.30|0.8569|0,109.70|0.8682|0,122.30|0.8916|0,134.90|0.9099|0,147.20|0.8959|0,156.46|0.8902|0,170.46|0.8159|0,186.93|0.8497|0,210.59|0.8058|0,232.23|0.7926|0,252.01|0.8009|0,285.85|0.8098|0,298.50|0.8258|0"
    private val hLongo = "0.00|0.4564|0,37.30|0.5099|0,49.60|0.5393|0,60.80|0.5612|0,69.80|0.6177|0,71.80|0.6267|0,73.23|0.6551|0,103.05|0.6538|0,112.43|0.7269|0,138.64|0.7738|0,152.02|0.7215|0,178.64|0.7572|0,204.20|0.7561|0,216.70|0.7369|0,229.20|0.7324|0,233.30|0.7572|0,241.96|0.7316|0,260.36|0.7283|0,281.96|0.7316|0,288.61|0.7316|0"
    // ASW5I — pass receipts
    private val iRapido = "0.00|0.6399|0,37.70|0.6599|0,46.80|0.6977|0,55.90|0.7298|0,64.70|0.7517|0,73.62|0.7782|0,82.70|0.7982|0,84.00|0.8022|0,85.30|0.8043|0,91.80|0.8157|0,100.90|0.8355|0,104.80|0.8452|0,107.30|0.8542|0,109.80|0.8602|0,114.80|0.8704|0,132.30|0.8859|0,151.40|0.8742|0,165.91|0.8602|0,188.10|0.8560|0,210.60|0.8669|0,227.70|0.8900|0,242.91|0.8984|0,245.91|0.9108|0,252.01|0.9043|0,273.70|0.9002|0"
    private val iEquilibrado = "0.00|0.6407|0,37.10|0.6529|0,46.10|0.7055|0,56.00|0.7468|0,65.50|0.7823|0,70.50|0.7992|0,71.50|0.8028|0,72.60|0.8056|0,77.60|0.8201|0,87.10|0.8452|0,90.00|0.8511|0,91.80|0.8556|0,100.98|0.8786|0,116.60|0.9040|0,133.40|0.9065|0,146.70|0.9196|0,146.98|0.9254|0,147.98|0.9307|0,165.50|0.9347|0,181.70|0.9591|0,194.30|0.9871|0,196.10|0.9866|0,210.50|0.9747|0,224.90|0.9662|0,240.20|0.9583|0,256.40|0.9524|0,272.60|0.9501|0,287.00|0.9536|0,296.00|0.9550|0"
    private val iLongo = "0.00|0.4891|0,38.48|0.5192|0,52.52|0.5503|0,65.90|0.5739|0,79.60|0.6039|0,94.60|0.6263|0,109.60|0.6509|0,125.90|0.6581|0,140.90|0.6655|0,155.90|0.6784|0,168.68|0.6829|0,187.70|0.6912|0,204.90|0.6999|0,219.90|0.7124|0,234.20|0.7475|0,249.20|0.7548|0,259.17|0.7815|0,265.17|0.7935|0,271.17|0.7997|0,272.17|0.8054|0,273.17|0.8127|0,296.50|0.8310|0"

    private fun primeiraTroca(curva: String, perfil: LiveCadenceProfile, legado: Boolean): Pair<Ponto, LiveCadenceDecision>? =
        pontos(curva).firstOrNull { leitura(it).atLimit }?.let { p ->
            p to LiveStreamingGovernor.decide(perfil, rotaR1, leitura(p), legacyAtLimitRule = legado)
        }

    @Test
    fun rapidoVaiParaG2AntesDeG3NasCurvasReais() {
        for ((nome, curva) in listOf(
            "ASW5D" to dRapido, "ASW5G" to gRapido, "ASW5H" to hRapido, "ASW5I" to iRapido,
        )) {
            val pt = pontos(curva)
            val primeira = primeiraTroca(curva, LiveCadenceProfile.FAST, false)
            if (pt.none { leitura(it).atLimit }) {
                assertNull("$nome: sem atLimit, sem troca", primeira)
                continue
            }
            val (p, d) = primeira!!
            assertNotNull("$nome: troca em ${p.t}s", d)
            assertEquals("$nome: primeira troca em ${p.t}s é limite térmico", "thermal_limite", d.adjustedBy)
            assertTrue("$nome: o Rápido começa em G2 (1,75 s), não em G3: ${d.stepMs}", d.stepMs == LiveCadenceProfile.BALANCED.stepMs)
            // A regra antiga continua reproduzível e ia direto a G3 no mesmo ponto.
            val legado = primeiraTroca(curva, LiveCadenceProfile.FAST, true)!!.second
            assertEquals("$nome: regra antiga em G3", LiveCadenceProfile.LONG.stepMs, legado.stepMs)
            // Só sobe a G3 quando um sinal de piora aparece depois do primeiro atLimit.
            val piora = pt.firstOrNull {
                it.t > p.t && leitura(it).atLimit &&
                    (it.headroom >= LIVE_THERMAL_HEADROOM_LONG || it.status >= LIVE_THERMAL_STATUS_LONG)
            }
            if (piora == null) {
                assertTrue("$nome: sem piora, permanece em G2", d.stepMs == LiveCadenceProfile.BALANCED.stepMs)
            } else {
                val d2 = LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, rotaR1, leitura(piora))
                assertEquals("$nome: piora em ${piora.t}s escala para G3", LiveCadenceProfile.LONG.stepMs, d2.stepMs)
            }
        }
    }

    @Test
    fun equilibradoNaoEscalaELongoMantemG3() {
        for (curva in listOf(dEquilibrado, gEquilibrado, hEquilibrado, iEquilibrado)) {
            val troca = primeiraTroca(curva, LiveCadenceProfile.BALANCED, false)
            if (troca != null) {
                assertEquals(LiveCadenceProfile.BALANCED.stepMs, troca.second.stepMs)
                assertEquals("thermal_limite", troca.second.adjustedBy)
            }
        }
        // Longo já está em G3; a regra nova não acelera nem surpreende.
        for (curva in listOf(dLongo, gLongo, hLongo, iLongo)) {
            val troca = primeiraTroca(curva, LiveCadenceProfile.LONG, false)
            if (troca != null) assertEquals(LiveCadenceProfile.LONG.stepMs, troca.second.stepMs)
        }
    }

    @Test
    fun sinaisDePioraEscalonamRapidoParaLongo() {
        fun d(headroom: Double?, status: Int = 0, skin: Double? = null, legado: Boolean = false) =
            LiveStreamingGovernor.decide(
                LiveCadenceProfile.FAST, rotaR1,
                LiveThermalReading(skinC = skin, thermalStatus = status, source = "teste", headroom = headroom),
                legacyAtLimitRule = legado,
            )
        // headroom 0,86: atLimit, mas sem piora → G2.
        assertEquals(LiveCadenceProfile.BALANCED.stepMs, d(0.86).stepMs)
        // Regra legada: mesmo ponto ia a G3.
        assertEquals(LiveCadenceProfile.LONG.stepMs, d(0.86, legado = true).stepMs)
        // Os três sinais de piora, cada um isoladamente, escalam para G3.
        assertEquals(LiveCadenceProfile.LONG.stepMs, d(0.92).stepMs)
        assertEquals(LiveCadenceProfile.LONG.stepMs, d(0.86, status = 2).stepMs)
        assertEquals(LiveCadenceProfile.LONG.stepMs, d(0.86, skin = 45.5).stepMs)
        // Status 2 sozinho (sem atLimit) não troca: continua aviso, não proteção.
        val aviso = d(0.50, status = 2)
        assertTrue("status 2 sem atLimit é aviso", aviso.adjustedBy == "thermal_aviso")
        assertEquals(LiveCadenceProfile.FAST.stepMs, aviso.stepMs)
    }
}
