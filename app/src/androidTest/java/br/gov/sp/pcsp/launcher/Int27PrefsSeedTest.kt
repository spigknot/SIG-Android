package br.gov.sp.pcsp.launcher

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * INT-27 §4 — implanta uma contagem no formato ANTIGO no app base (5a08b50)
 * antes da atualização que preserva os dados da variante de aceite. Classe
 * deliberadamente livre de APIs novas para rodar tanto no base quanto no novo.
 */
@RunWith(AndroidJUnit4::class)
class Int27PrefsSeedTest {
    @Test
    fun semearFalha() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        check(app.packageName.endsWith(".asracceptance"))
        val a = InstrumentationRegistry.getArguments()
        val prefs = a.getString("prefs") ?: "whisper_ort_htp"
        val key = a.getString("key") ?: error("key ausente")
        val value = a.getString("value")?.toIntOrNull() ?: error("value ausente")
        val shortKey = a.getString("short_key")
        val shortValue = a.getString("short_value")?.toIntOrNull()
        val ed = app.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().putInt(key, value)
        if (shortKey != null && shortValue != null) ed.putInt(shortKey, shortValue)
        check(ed.commit()) { "falha ao gravar prefs" }
        val p = app.getSharedPreferences(prefs, Context.MODE_PRIVATE)
        assertEquals(value, p.getInt(key, -999))
        if (shortKey != null && shortValue != null) assertEquals(shortValue, p.getInt(shortKey, -999))
    }
}
