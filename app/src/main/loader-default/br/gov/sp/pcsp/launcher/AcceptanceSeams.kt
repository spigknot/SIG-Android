package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-3A §4 — seam de aceite (arquivo de PRODUÇÃO).
 *
 * No APK de produção este objeto é INERTE de propósito: `install` não faz
 * nada, os três provedores devolvem `null` e não existe estado mutável nem
 * simulador de motor/rotas compilado no APK. A variante de aceite
 * (`-PlocalAsrAcceptance=true`) troca este arquivo pelo de
 * `src/main/loader-acceptance`, que contém o simulador — mesmo mecanismo de
 * troca por source set já usado pelo laboratório (`WhisperLabSeams`).
 */
object AcceptanceSeams {
    fun install(app: Context) {}

    fun routeFacts(app: Context, model: WhisperLocalModel?): WhisperRouteFacts? = null

    fun offlineOpen(
        app: Context,
        modelId: String,
        route: PreviewBlockRoute,
        language: String,
        cancelled: () -> Boolean,
    ): WhisperOfflineEngines.Open? = null

    fun liveOpen(
        app: Context,
        modelId: String,
        language: String,
        emulatedPreference: Boolean?,
        routeOverride: PreviewBlockRoute?,
        cancelled: () -> Boolean,
    ): WhisperLiveSessions.Open? = null
}
