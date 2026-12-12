package br.gov.sp.pcsp.launcher

import android.content.Context
import java.io.File

/** Raizes privadas do ASR local e coleta adiada de libs mapeadas (§4.1/§4.4).
 *
 * Layout em `noBackupFilesDir/asr-local/v1/`: `downloads`, `staging`,
 * `installed`, `state`, `benchmark` (+ `backup` de transacoes). Pacotes
 * globais do produto (nativo/QAIRT) tem dono proprio e nunca sao tocados.
 */
class LocalAsrRuntime(
    val rootDir: File,
    private val mappedBlocks: MutableSet<String> = mutableSetOf()
) {
    val downloadsDir: File = File(rootDir, "downloads")
    val stagingDir: File = File(rootDir, "staging")
    val installedDir: File = File(rootDir, "installed")
    val backupDir: File = File(rootDir, "backup")
    val stateDir: File = File(rootDir, "state")
    val benchmarkDir: File = File(rootDir, "benchmark")

    init {
        listOf(downloadsDir, stagingDir, installedDir, backupDir, stateDir, benchmarkDir)
            .forEach { it.mkdirs() }
    }

    /** Bloco ja carregado neste processo (JNI mapeado): GC deve adiar. */
    fun markMapped(blockId: String) {
        synchronized(mappedBlocks) { mappedBlocks += blockId }
    }

    fun isMapped(blockId: String): Boolean = synchronized(mappedBlocks) { blockId in mappedBlocks }

    /**
     * Executa [action] somente se o bloco nao estiver mapeado, com checagem e
     * acao atomicas sob o mesmo monitor do mapeamento: um load concorrente
     * nao entra entre a decisao e a exclusao. Retorna null quando mapeado.
     */
    fun <T> runIfNotMapped(blockId: String, action: () -> T): T? =
        synchronized(mappedBlocks) {
            if (blockId in mappedBlocks) null else action()
        }

    /** Coleta adiada pendente (arquivo marcador em `state/`). */
    fun deferredBlocks(): Set<String> {
        stateDir.mkdirs()
        val result = mutableSetOf<String>()
        stateDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("deferred-") && file.name.endsWith(".json")) {
                result += file.name.removePrefix("deferred-").removeSuffix(".json")
            }
        }
        return result
    }

    fun deferGc(blockId: String) {
        stateDir.mkdirs()
        val target = File(stateDir, "deferred-$blockId.json")
        val tmp = File(stateDir, "deferred-$blockId.${System.nanoTime()}.tmp")
        tmp.writeText("{}")
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun clearDeferred(blockId: String) {
        File(stateDir, "deferred-$blockId.json").delete()
    }

    /** Arquivo completo baixado de [key] (ainda nao instalado). */
    fun downloadedFile(key: String): File = File(downloadsDir, key)

    /** Diretorio instalado final de um bloco compartilhado. */
    fun installedBlockDir(blockId: String): File = File(installedDir, blockId)

    /** Amostra de benchmark em cache (nunca baixa sem confirmacao do usuario). */
    fun benchmarkCacheFile(): File = File(benchmarkDir, "bench_10s.wav")

    companion object {
        /** Raiz padrao do produto a partir do contexto da aplicacao. */
        fun defaultRoot(context: Context): File =
            File(context.noBackupFilesDir, "asr-local/v1")
    }
}
