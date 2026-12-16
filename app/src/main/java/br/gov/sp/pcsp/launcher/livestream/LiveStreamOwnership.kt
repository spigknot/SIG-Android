package br.gov.sp.pcsp.launcher.livestream

import java.util.concurrent.atomic.AtomicBoolean

/**
 * ASW4B — dono único do caminho ao vivo. A chave de laboratório escolhe **um**
 * dono: desligada, o pipeline antigo (`LiveTextCommitter` + coordenador);
 * ligada, a sessão do contrato ([LiveStreamSession]). As duas funções abaixo
 * são o contrato testável do branch da Activity — nunca há duas trilhas
 * decodificando em paralelo (a sombra da ASW4 foi removida).
 */
enum class LiveStreamEngineOwner {
    /** Pipeline antigo (chave desligada): byte a byte o caminho existente. */
    LEGACY_PIPELINE,

    /** Sessão do contrato (chave ligada): dona única da captura e do decode. */
    CONTRACT_SESSION,
}

object LiveStreamOwnership {
    fun owner(labEnabled: Boolean): LiveStreamEngineOwner =
        if (labEnabled) LiveStreamEngineOwner.CONTRACT_SESSION else LiveStreamEngineOwner.LEGACY_PIPELINE

    fun legacyPipelineAllowed(owner: LiveStreamEngineOwner): Boolean =
        owner == LiveStreamEngineOwner.LEGACY_PIPELINE

    fun contractSessionAllowed(owner: LiveStreamEngineOwner): Boolean =
        owner == LiveStreamEngineOwner.CONTRACT_SESSION
}

/**
 * Trava de exclusividade do decodificador da sessão nova. Em produção existe
 * uma instância por Activity; `claim` só devolve `true` se não houver outra
 * sessão decodificando. O teste prova a propriedade "nunca dois decodificadores".
 */
class LiveStreamSessionGate(private val initial: Boolean = false) {
    private val owned = AtomicBoolean(initial)
    val isOwned: Boolean get() = owned.get()

    /** Tenta virar dono; `false` = já há sessão decodificando. */
    fun claim(): Boolean = owned.compareAndSet(false, true)

    /** Libera o dono (idempotente). */
    fun release() = owned.set(false)
}
