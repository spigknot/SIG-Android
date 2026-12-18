package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5H §2 — o governador do Equilibrado não trocou de cadência na ASW5G.
 *
 * Causa raiz medida pelo recibo: o laço chamava `thermal()` a cada poll de
 * ~50 ms (`onTick` decide antes de testar o disparo). Só a passada 0 gravou
 * headroom (0,5907); as 155 seguintes gravaram `headroom=null`/status 0 — o
 * `getThermalHeadroom` responde NaN sob chamadas repetidas, e a sonda do lab a
 * 1 Hz no MESMO aparelho sempre leu valor finito. Sem headroom ≥0,85 o
 * governador nunca trocou (0 reajustes em 98,95 s).
 *
 * Curvas REAIS de 1 Hz (`thermal_sample` do c3) das duas rodadas do
 * Equilibrado: ASW5D (que trocou) e ASW5G (que não trocou). O provedor falso
 * reproduz o comportamento observado: chamada com <1.000 ms desde a anterior
 * devolve headroom nulo; com o cache de produção (≥1.100 ms) lê finito.
 */
class LiveStreamSessionThermalRateTest {

    private class Relogio(var ms: Long = 0L) : LiveStreamClock {
        override fun nowMs(): Long = ms
    }

    private fun pcmBytes(samples: Int, amplitude: Int = 1000): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) amplitude else -amplitude
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private data class Amostra(val tS: Double, val headroom: Double, val status: Int)

    private fun curva(bruta: String): List<Amostra> = bruta.split(",").map { p ->
        val c = p.split("|")
        Amostra(c[0].toDouble(), c[1].toDouble(), c[2].toInt())
    }

    /** Curva real ASW5D Equilibrado (headroom ≥0,85 em ~88,4 s). */
    private val curvaAsW5D = "0.00|0.6157|0,1.01|0.6157|0,2.01|0.6157|0,3.02|0.6157|0,4.02|0.6157|0,5.03|0.6157|0,6.03|0.6157|0,7.03|0.6157|0,8.05|0.6157|0,9.05|0.6157|0,10.06|0.6157|0,11.06|0.6157|0,12.07|0.6157|0,13.07|0.6157|0,14.07|0.6157|0,15.08|0.6157|0,16.08|0.6157|0,17.08|0.6157|0,18.08|0.6157|0,19.09|0.6157|0,20.09|0.6157|0,21.09|0.6157|0,22.10|0.6157|0,23.10|0.6157|0,24.11|0.6157|0,25.11|0.6157|0,26.11|0.6157|0,27.12|0.6157|0,28.12|0.6157|0,29.13|0.6157|0,30.14|0.6153|0,31.14|0.6157|0,32.15|0.6159|0,33.16|0.6167|0,34.16|0.6187|0,35.16|0.6212|0,36.16|0.6248|0,37.18|0.6287|0,38.18|0.6329|0,39.20|0.6378|0,40.20|0.6428|0,41.20|0.6489|0,42.21|0.6545|0,43.21|0.6603|0,44.23|0.6662|0,45.23|0.6722|0,46.23|0.6786|0,47.24|0.6841|0,48.25|0.6900|0,49.25|0.6956|0,50.25|0.7013|0,51.26|0.7065|0,52.26|0.7116|0,53.26|0.7166|0,54.27|0.7213|0,55.27|0.7261|0,56.27|0.7306|0,57.28|0.7347|0,58.28|0.7385|0,59.29|0.7422|0,60.29|0.7458|0,61.30|0.7498|0,62.30|0.7536|0,63.30|0.7576|0,64.31|0.7609|0,65.32|0.7651|0,66.32|0.7689|0,67.33|0.7724|0,68.33|0.7757|0,69.33|0.7792|0,70.34|0.7830|0,71.34|0.7862|0,72.34|0.7899|0,73.35|0.7931|0,74.35|0.7967|0,75.36|0.8018|0,76.37|0.8087|0,77.37|0.8123|0,78.37|0.8134|0,79.38|0.8148|0,80.38|0.8164|0,81.39|0.8192|0,82.39|0.8221|0,83.40|0.8260|0,84.40|0.8308|0,85.42|0.8368|0,86.42|0.8418|0,87.43|0.8461|0,88.44|0.8500|0,89.44|0.8531|0,90.45|0.8542|0,91.45|0.8562|0,92.46|0.8562|0,93.47|0.8569|0,94.47|0.8569|0,95.48|0.8573|0,96.50|0.8582|0,97.51|0.8591|0,98.52|0.8598|0,99.53|0.8602|0,100.53|0.8600|0,101.53|0.8607|0,102.54|0.8614|0,103.55|0.8616|0,104.55|0.8625|0,105.56|0.8634|0,106.56|0.8649|0,107.57|0.8660|0,108.58|0.8669|0,109.58|0.8680|0,110.59|0.8687|0,111.59|0.8702|0,112.61|0.8720|0,113.62|0.8740|0,114.62|0.8762|0,115.63|0.8784|0,116.64|0.8805|0,117.64|0.8827|0,118.65|0.8847|0,119.65|0.8868|0,120.66|0.8895|0,121.66|0.8911|0,122.67|0.8932|0,123.67|0.8954|0,124.69|0.8973|0,125.70|0.8993|0,126.70|0.9016|0,127.71|0.9036|0,128.72|0.9056|0,129.72|0.9072|0,130.72|0.9092|0,131.73|0.9110|0,132.75|0.9126|0,133.75|0.9137|0,134.76|0.9155|0,135.77|0.9166|0,136.78|0.9193|0,137.79|0.9226|0,138.79|0.9259|0,139.80|0.9300|0,140.80|0.9342|0,141.81|0.9391|0,142.81|0.9430|0,143.83|0.9464|0,144.84|0.9487|0,145.85|0.9501|0,146.87|0.9512|0,147.87|0.9512|0,148.88|0.9512|0,149.88|0.9514|0,150.88|0.9512|0,151.89|0.9507|0,152.90|0.9512|0,153.90|0.9517|0,154.91|0.9514|0,155.91|0.9521|0,156.92|0.9529|0,157.92|0.9526|0,158.94|0.9533|0,159.94|0.9543|0,160.95|0.9552|3,161.95|0.9560|3,162.96|0.9571|3,163.97|0.9588|3,164.98|0.9600|3,165.98|0.9614|3,166.99|0.9636|3,167.99|0.9647|3,168.99|0.9662|3,170.09|0.9676|3,171.09|0.9693|3,172.10|0.9711|3,173.10|0.9730|3,174.12|0.9749|3,175.13|0.9768|3,176.13|0.9791|3,177.14|0.9810|3,178.15|0.9826|3,179.16|0.9840|3,180.17|0.9852|3,181.18|0.9864|3,182.19|0.9876|3,183.19|0.9888|3,184.20|0.9903|3,185.20|0.9918|3"

    /** Curva real ASW5G Equilibrado (headroom ≥0,85 em ~99,6 s). */
    private val curvaAsW5G = "0.00|0.5907|0,1.00|0.5907|0,2.01|0.5907|0,3.02|0.5907|0,4.02|0.5907|0,5.02|0.5907|0,6.03|0.5907|0,7.03|0.5907|0,8.04|0.5907|0,9.04|0.5907|0,10.05|0.5907|0,11.05|0.5907|0,12.06|0.5907|0,13.06|0.5907|0,14.07|0.5907|0,15.07|0.5907|0,16.08|0.5907|0,17.08|0.5907|0,18.08|0.5907|0,19.09|0.5907|0,20.10|0.5907|0,21.11|0.5907|0,22.11|0.5907|0,23.13|0.5907|0,24.13|0.5907|0,25.13|0.5907|0,26.14|0.5907|0,27.14|0.5907|0,28.16|0.5907|0,29.16|0.5907|0,30.18|0.5909|0,31.18|0.5907|0,32.19|0.5915|0,33.19|0.5925|0,34.20|0.5942|0,35.21|0.5963|0,36.22|0.5999|0,37.22|0.6041|0,38.24|0.6081|0,39.25|0.6134|0,40.25|0.6187|0,41.26|0.6242|0,42.27|0.6300|0,43.27|0.6361|0,44.28|0.6422|0,45.29|0.6477|0,46.29|0.6538|0,47.30|0.6599|0,48.31|0.6664|0,49.32|0.6716|0,50.33|0.6770|0,51.34|0.6825|0,52.35|0.6878|0,53.36|0.6924|0,54.36|0.6977|0,55.37|0.7025|0,56.37|0.7063|0,57.38|0.7110|0,58.39|0.7143|0,59.40|0.7188|0,60.40|0.7228|0,61.40|0.7265|0,62.41|0.7302|0,63.41|0.7336|0,64.42|0.7373|0,65.42|0.7412|0,66.43|0.7452|0,67.44|0.7489|0,68.44|0.7527|0,69.45|0.7570|0,70.45|0.7605|0,71.46|0.7643|0,72.46|0.7678|0,73.47|0.7709|0,74.47|0.7742|0,75.48|0.7773|0,76.48|0.7804|0,77.49|0.7834|0,78.50|0.7868|0,79.50|0.7903|0,80.50|0.7933|0,81.51|0.7965|0,82.51|0.7992|0,83.52|0.8028|0,84.53|0.8052|0,85.53|0.8075|0,86.54|0.8100|0,87.54|0.8125|0,88.55|0.8166|0,89.55|0.8207|0,90.56|0.8240|0,91.57|0.8267|0,92.57|0.8297|0,93.57|0.8330|0,94.58|0.8364|0,95.58|0.8392|0,96.59|0.8424|0,97.59|0.8461|0,98.61|0.8493|0,99.61|0.8531|0,100.62|0.8562|0,101.62|0.8598|0,102.62|0.8622|0,103.63|0.8651|0,104.64|0.8680|0,105.64|0.8709|0,106.64|0.8726|0,107.65|0.8755|0,108.65|0.8773|0,109.66|0.8794|0,110.67|0.8816|0,111.67|0.8836|0,112.67|0.8856|0,113.68|0.8870|0,114.68|0.8886|0,115.69|0.8902|0,116.69|0.8920|0,117.69|0.8932|0,118.70|0.8948|0,119.70|0.8966|0,120.71|0.8982|0,121.71|0.8993|0,122.72|0.9009|0,123.73|0.9018|0,124.73|0.9036|0,125.73|0.9045|0,126.74|0.9061|0,127.74|0.9074|0,128.75|0.9083|0,129.75|0.9097|0,130.76|0.9110|0,131.77|0.9126|0,132.78|0.9139|0,133.78|0.9153|0,134.79|0.9164|0,135.79|0.9182|0,136.80|0.9193|0,137.80|0.9203|0,138.81|0.9217|0,139.81|0.9233|0,140.83|0.9245|0,141.83|0.9266|0,142.85|0.9275|0,143.85|0.9294|0,144.86|0.9298|0,145.86|0.9312|0,146.86|0.9324|0,147.88|0.9338|0,148.88|0.9352|0,149.88|0.9370|0,150.89|0.9379|0,151.89|0.9388|0,152.90|0.9405|0,153.90|0.9421|0,154.90|0.9437|0,155.91|0.9448|0,156.92|0.9462|0,157.92|0.9473|0,158.93|0.9487|0,159.93|0.9505|0,160.93|0.9517|0,161.94|0.9529|0,162.94|0.9540|3,163.94|0.9550|3,164.95|0.9562|3,165.95|0.9581|3,166.96|0.9593|3,167.97|0.9602|3,168.97|0.9619|3,169.98|0.9636|3,170.99|0.9659|3,172.00|0.9676|3,173.01|0.9690|3,174.02|0.9707|3,175.03|0.9728|3,176.04|0.9744|3,177.04|0.9761|3,178.05|0.9777|3,179.06|0.9796|3,180.07|0.9796|3"

    private class Saida(val trocaMs: Long?, val ultimoPassoMs: Long, val chamadas: Int, val ajustes: Int)

    private fun linhaTroca(curva: List<Amostra>): Saida {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
            thermalReadIntervalMs = LIVE_THERMAL_READ_MIN_INTERVAL_MS,
        )
        var ultimaChamada = -1_000_000L
        var chamadas = 0
        fun naCurva(tS: Double): Amostra {
            var a = curva.first()
            for (x in curva) {
                if (x.tS <= tS) a = x else break
            }
            return a
        }
        s.attach(relogio) {
            val t = relogio.ms
            val dt = t - ultimaChamada
            ultimaChamada = t
            chamadas += 1
            if (dt in 0 until 1000L) LiveThermalReading(thermalStatus = 0, source = "status", headroom = null)
            else {
                val a = naCurva(t / 1000.0)
                LiveThermalReading(thermalStatus = a.status, source = "headroom", headroom = a.headroom)
            }
        }
        var t = 0L
        var trocaNoMs: Long? = null
        while (t < 150_000L) {
            t += 50L
            relogio.ms = t
            s.writePcm16(pcmBytes(800))
            val plano = s.onTick()
            if (plano != null) {
                val dec = LiveWindowDecode(
                    words = listOf("fala"),
                    segments = listOf(SegmentTime("fala", 0.0, 1000.0)),
                    wordTimes = emptyList(),
                )
                s.onPassCompleted(plano, dec, decodeSecondsOverride = 0.55)
                val ultimoTraco = s.traces.lastOrNull()
                if (trocaNoMs == null && ultimoTraco?.cadence?.adjustedBy == "thermal_limite") {
                    trocaNoMs = t
                }
            }
        }
        val ultimo = s.cadence.entries.lastOrNull { it.adjustedBy == "thermal_limite" }
        return Saida(trocaNoMs, ultimo?.stepMs ?: 0L, chamadas,
            s.cadence.entries.count { it.adjustedBy == "thermal_limite" })
    }

    @Test
    fun asW5dTrocaNoCruzamentoDe085ComCacheDeLeitura() {
        val o = linhaTroca(curva(curvaAsW5D))
        assertTrue("ASW5D curva ≥0,85 em ~88 s", o.trocaMs != null)
        assertTrue("troca em ${o.trocaMs} ms (esperado 85–110 s)", o.trocaMs!! in 85_000L..110_000L)
        assertEquals("vai para G2 = 1750 ms", 1750L, o.ultimoPassoMs)
        assertTrue("ajustes registrados", o.ajustes >= 1)
        assertTrue("leituras ≤ ~1/s com cache (foram ${o.chamadas})", o.chamadas <= 150)
    }

    @Test
    fun asW5gTrocaNoCruzamentoDe085ComCacheDeLeitura() {
        val o = linhaTroca(curva(curvaAsW5G))
        assertTrue("ASW5G curva ≥0,85 em ~99,6 s", o.trocaMs != null)
        assertTrue("troca em ${o.trocaMs} ms (esperado 95–120 s)", o.trocaMs!! in 95_000L..120_000L)
        assertEquals("vai para G2 = 1750 ms", 1750L, o.ultimoPassoMs)
        assertTrue("ajustes registrados", o.ajustes >= 1)
        assertTrue("leituras ≤ ~1/s com cache (foram ${o.chamadas})", o.chamadas <= 150)
    }

    /**
     * MUTANTE/RED — sem cache (`thermalReadIntervalMs = 0`), o poll de 50 ms
     * chama o provedor a cada tick; sob o comportamento observado (NaN em
     * chamadas repetidas) o headroom fica nulo depois da primeira leitura e o
     * governador NUNCA troca — o defeito da ASW5G reproduzido.
     */
    @Test
    fun mutanteSemCacheReproduzAZeroTrocaDaAsW5g() {
        val o = linhaTrocaSemCache(curva(curvaAsW5G))
        assertEquals("sem cache não há troca (defeito ASW5G)", null, o.trocaMs)
        assertTrue("e o provedor é chamado a cada poll (${o.chamadas})", o.chamadas > 1000)
    }

    private fun linhaTrocaSemCache(curva: List<Amostra>): Saida {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
            thermalReadIntervalMs = 0L,
        )
        var ultimaChamada = -1_000_000L
        var chamadas = 0
        fun naCurva(tS: Double): Amostra {
            var a = curva.first()
            for (x in curva) {
                if (x.tS <= tS) a = x else break
            }
            return a
        }
        s.attach(relogio) {
            val t = relogio.ms
            val dt = t - ultimaChamada
            ultimaChamada = t
            chamadas += 1
            if (dt in 0 until 1000L) LiveThermalReading(thermalStatus = 0, source = "status", headroom = null)
            else {
                val a = naCurva(t / 1000.0)
                LiveThermalReading(thermalStatus = a.status, source = "headroom", headroom = a.headroom)
            }
        }
        var t = 0L
        var trocaNoMs: Long? = null
        while (t < 150_000L) {
            t += 50L
            relogio.ms = t
            s.writePcm16(pcmBytes(800))
            val plano = s.onTick()
            if (plano != null) {
                val dec = LiveWindowDecode(
                    words = listOf("fala"),
                    segments = listOf(SegmentTime("fala", 0.0, 1000.0)),
                    wordTimes = emptyList(),
                )
                s.onPassCompleted(plano, dec, decodeSecondsOverride = 0.55)
                val ultimoTraco = s.traces.lastOrNull()
                if (trocaNoMs == null && ultimoTraco?.cadence?.adjustedBy == "thermal_limite") {
                    trocaNoMs = t
                }
            }
        }
        return Saida(trocaNoMs, 0L, chamadas, 0)
    }
}
