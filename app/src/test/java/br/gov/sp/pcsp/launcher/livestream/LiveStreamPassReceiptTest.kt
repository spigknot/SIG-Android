package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.7 — **recibo por passada com texto e segmentos**.
 *
 * Defeito da ASW5 §1.7: o recibo não guardava o texto nem os segmentos de cada
 * passada. Sem eles não dava para medir primeira prévia correta, avanço e churn,
 * nem **repetir no PC** a sessão do aparelho.
 *
 * Aqui o `LiveStreamTrace` — que já era a fonte do diferencial — passa a carregar
 * texto bruto do motor, palavras, segmentos com tempo, janela, custo do decode,
 * cadência e leitura térmica, com serialização pronta para o arquivo do sandbox
 * (`live_stream_pass_receipt`).
 */
class LiveStreamPassReceiptTest {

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

    @Test
    fun traceGuardaTextoSegmentosJanelaCustoECadencia() {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
        )
        s.attach(relogio) {
            LiveThermalReading(skinC = 41.2, thermalStatus = 0, source = "sensor", headroom = 0.72)
        }
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 1250L
        val plano = s.onTick()!!
        val decode = LiveWindowDecode(
            words = listOf("bom", "dia", "a", "todos"),
            segments = listOf(
                SegmentTime("bom dia", 0.0, 900.0),
                SegmentTime("a todos", 900.0, 1500.0),
            ),
            wordTimes = emptyList(),
        )
        relogio.ms = 2000L
        s.onPassCompleted(plano, decode)

        val t = s.traces.single()
        assertEquals(4, t.words.size)
        assertEquals(2, t.segments.size)
        assertEquals("bom dia", t.segments[0].text)
        assertEquals(900.0, t.segments[0].t1Ms, 1e-9)
        assertEquals(plano.passIndex, t.passIndex)
        assertEquals(plano.wsSample / 16L, t.wsMs)
        assertEquals(plano.weSample / 16L, t.weMs)
        assertTrue("custo do decode medido", t.decodeS > 0.0)
        assertNotNull("cadência da passada", t.cadence)
        assertEquals("BALANCED", t.cadence!!.profile)
        assertEquals(41.2, t.skinC!!, 1e-9)
        assertEquals(0.72, t.headroom!!, 1e-9)

        val json = t.toJson()
        assertEquals(20000L / 16L, json.getLong("we_ms"))
        assertEquals(0L, json.getLong("ws_ms"))
        assertEquals(2, json.getJSONArray("segments").length())
        assertEquals("bom dia", json.getJSONArray("segments").getJSONObject(0).getString("text"))
        assertEquals(900.0, json.getJSONArray("segments").getJSONObject(0).getDouble("t1_ms"), 1e-9)
        assertEquals(4, json.getJSONArray("words_raw").length())
        val cru = listOf(
            json.getString("committed_text"),
            json.getString("forced_text"),
            json.getString("provisional_text"),
            (0 until json.getJSONArray("words_raw").length())
                .joinToString(" ") { json.getJSONArray("words_raw").getString(it) },
        ).joinToString(" ")
        assertTrue("palavras do motor no recibo por passada", cru.contains("bom"))
        assertEquals("STREAMING", json.getString("reason"))
        assertEquals(0.72, json.getDouble("headroom"), 1e-9)
        assertTrue(json.getJSONObject("cadence").getString("profile") == "BALANCED")
    }

    @Test
    fun passadaFinalRegistraFinalStopEPadNoReciboPorPassada() {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.G1,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
        )
        s.attach(relogio)
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 1250L
        val plano = s.onTick()!!
        assertTrue(s.onPassCompleted(plano, LiveWindowDecode())!!.applied)
        relogio.ms = 1500L
        s.requestStop(1500L)
        val final = s.onTick()!!
        relogio.ms = 1800L
        assertTrue(s.onPassCompleted(final, LiveWindowDecode(listOf("fim")))!!.applied)

        val t = s.traces.last()
        assertEquals(Reason.FINAL_STOP, t.reason)
        assertEquals(4800L, t.padSamples)
        val json = t.toJson()
        assertEquals("FINAL_STOP", json.getString("reason"))
        assertEquals(4800L, json.getLong("pad_samples"))
        assertEquals(true, json.getBoolean("decode_had_pad"))
        // Duas passadas, duas linhas de recibo (índices distintos).
        assertEquals(2, s.traces.map { it.passIndex }.distinct().size)
    }
}
