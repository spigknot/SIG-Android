package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import okhttp3.OkHttpClient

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

    /**
     * INT-35 — só a variante de aceite aceita replay do ao vivo pelo servidor
     * local (sem microfone). No APK de produção é sempre false: o ponto de
     * entrada `injectLiveServerReplay` da Activity lança e nada é exposto.
     */
    fun liveServerReplayAllowed(): Boolean = false

    /**
     * INT-4B §3 — ponto de aceite do cliente HTTP/WebSocket. No APK de
     * produção é INERTE: devolve o builder intacto, sem interceptador, sem
     * estado e sem servidor. Só a variante de aceite redireciona os provedores
     * remotos para o servidor local (`MockWebServer`).
     */
    fun httpClient(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder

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
