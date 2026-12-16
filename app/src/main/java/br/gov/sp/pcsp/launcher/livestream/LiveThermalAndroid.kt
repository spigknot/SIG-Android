package br.gov.sp.pcsp.launcher.livestream

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * ASW4 — leitura térmica do aparelho para o governador (ESPEC §3.2/§4.4).
 *
 * Fontes, na ordem, sem permissão nova e sem root:
 * 1. `PowerManager.currentThermalStatus` (API 29+): 0..6 do Android;
 * 2. `PowerManager.getThermalHeadroom(0)` (API 30+): 1,0 = limiar de throttling;
 * 3. indisponível: `source = NONE` — o governador cai no status e **avisa** no
 *    recibo (nunca silencioso).
 *
 * Temperatura de pele em °C não é exposta por API pública sem sensor extra;
 * quando não há leitura, `skinC` fica `null` e o headroom é o fato declarado.
 */
object LiveThermalAndroid {

    private const val TAG = "SigThermal"

    /** Lê o estado térmico atual; nunca lança. */
    fun read(context: Context): LiveThermalReading {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return LiveThermalReading.unavailable()
            val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pm.currentThermalStatus else 0
            val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    pm.getThermalHeadroom(0).toDouble().takeIf { it.isFinite() }
                } catch (t: Throwable) {
                    Log.w(TAG, "getThermalHeadroom indisponível: ${t.message}")
                    null
                }
            } else null
            when {
                headroom != null -> LiveThermalReading(
                    thermalStatus = status,
                    source = "headroom",
                    headroom = headroom,
                )
                status > 0 -> LiveThermalReading(thermalStatus = status, source = "status")
                else -> LiveThermalReading(thermalStatus = status, source = "status")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "leitura térmica indisponível: ${t.message}")
            LiveThermalReading.unavailable()
        }
    }
}
