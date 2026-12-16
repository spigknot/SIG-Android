package br.gov.sp.pcsp.launcher.livestream

import android.content.Context
import br.gov.sp.pcsp.launcher.SigApplication

/**
 * ASW4 — persistência do perfil de cadência (Android).
 *
 * Usa a MESMA preferência dos modelos locais (`model_api_settings`) e a mesma
 * chave tipada de [LiveCadenceSettings]; nenhuma tela inventa um segundo lugar.
 * Valor desconhecido cai no padrão de fábrica (`Equilibrado`, provisório).
 */
object LiveCadencePrefs {

    private fun prefs() = SigApplication.appInstance.getSharedPreferences(
        "model_api_settings",
        Context.MODE_PRIVATE,
    )

    fun read(): LiveCadenceProfile =
        LiveCadenceSettings.fromStored(prefs().getString(LiveCadenceSettings.PREF_PROFILE, null))

    fun write(profile: LiveCadenceProfile) {
        prefs().edit().putString(LiveCadenceSettings.PREF_PROFILE, LiveCadenceSettings.toStored(profile)).apply()
    }

    /** Próximo perfil da roda (Rápido → Equilibrado → Longo → Rápido). */
    fun next(current: LiveCadenceProfile): LiveCadenceProfile = when (current) {
        LiveCadenceProfile.FAST -> LiveCadenceProfile.BALANCED
        LiveCadenceProfile.BALANCED -> LiveCadenceProfile.LONG
        LiveCadenceProfile.LONG -> LiveCadenceProfile.FAST
    }
}
