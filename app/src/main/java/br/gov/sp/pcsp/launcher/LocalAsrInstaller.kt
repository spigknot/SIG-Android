package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import org.json.JSONObject

/** Instalacao transacional dos blocos do ASR local (§4.4).
 *
 * Cada bloco compartilhado vive em `installed/<blockId>/` com marcador
 * `.asr-valid` (hashes + geracao). Promocao: staging completo de todos os
 * blocos (grafo preparado), validacao integral unica com o motor real nesse
 * staging, rename com backup no mesmo volume, marcador atomico por ultimo.
 * Falha desfaz os blocos novos e restaura os anteriores. Diretorio
 * compartilhado so sai quando nenhum pacote vivo o referencia; runtime
 * mapeado adia a coleta para o proximo processo e bloqueia a troca do JNI.
 */
class LocalAsrInstaller(
    private val rootDir: File,
    private val runtime: LocalAsrRuntime,
    private val mover: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
    private val validator: (blockId: String, stagingDir: File) -> Boolean = { _, _ -> true },
    private val packageValidator: ((String, Map<String, File>) -> Boolean)? = null,
    private val abiOverride: String? = null
) {
    /** Resultado de uma instalacao. */
    data class InstallResult(val success: Boolean, val message: String = "")

    /** Resultado de uma exclusao com GC de blocos. */
    data class DeleteResult(
        val bytesRemoved: Long,
        val deferredBlocks: Set<String>,
        val keptBlocks: Set<String>
    )

    val store: LocalAsrInstallStore = LocalAsrInstallStore(File(rootDir, "state"))

    private val blockLocks = Collections.synchronizedMap(HashMap<String, Any>())
    /** Monitor único: install/delete/recover/GC nunca se entrelaçam. */
    private val operationLock = Any()
    private val validCache = Collections.synchronizedMap(HashMap<String, Pair<Long, Boolean>>())

    init {
        // Sem recover automatico: a recuperacao exige o manifesto para a
        // verificacao integral (ver recover). Quem monta o instalador chama
        // recover(manifest) uma vez na subida do processo.
    }

    /**
     * Bloco de instalacao de uma chave do manifesto; `null` fora de pacotes.
     * Publico para o Host derivar o diretorio de staging na pre-checagem.
     */
    public fun blockIdForKey(key: String): String? = when {
        key.startsWith("qualcomm/common/") -> "qualcomm-common"
        key.startsWith("qualcomm/cpu/") -> "qualcomm-cpu"
        key.startsWith("qualcomm/npu/") -> "qualcomm-npu"
        key.startsWith("tagarela/") -> "tagarela"
        key.startsWith("parakeet-ptbr-30s/") -> "parakeet-ptbr-30s"
        key.startsWith("nemotron/common/") -> "nemotron-common"
        key.startsWith("nemotron/320ms/") -> "nemotron-320ms"
        key.startsWith("nemotron/560ms/") -> "nemotron-560ms"
        key.startsWith("nemotron/1120ms/") -> "nemotron-1120ms"
        key.startsWith("runtime/sherpa-onnx/2.0.4/arm64-v8a/") -> "sherpa-runtime-arm64-v8a"
        key.startsWith("runtime/sherpa-onnx/2.0.4/x86_64/") -> "sherpa-runtime-x86_64"
        else -> null
    }

    private fun lockFor(blockId: String): Any =
        synchronized(blockLocks) { blockLocks.getOrPut(blockId) { Any() } }

    /** Invalida todas as entradas do cache de validade do bloco (por prefixo). */
    private fun invalidateBlockCache(blockId: String) {
        synchronized(validCache) {
            validCache.keys
                .filter { it.startsWith("$blockId|") }
                .toList()
                .forEach { validCache.remove(it) }
        }
    }

    private fun filesOfBlock(manifest: LocalAsrManifest.Manifest, blockId: String) =
        manifest.files.filter { blockIdForKey(it.key) == blockId }

    private fun markerFile(blockDir: File) = File(blockDir, ".asr-valid")

    private fun dirFingerprint(blockDir: File): Long {
        val marker = markerFile(blockDir)
        var value = if (marker.exists()) marker.lastModified() else 0L
        blockDir.walkTopDown().forEach { file ->
            if (file.isFile) value = value * 31 + file.length() * 17 + file.lastModified()
        }
        return value
    }

    /** Validade integral do bloco: marcador presente e SHA/tamanho de cada arquivo. */
    fun blockValid(blockId: String, manifest: LocalAsrManifest.Manifest): Boolean {
        val blockDir = runtime.installedBlockDir(blockId)
        if (!blockDir.exists() || !markerFile(blockDir).exists()) return false
        val files = filesOfBlock(manifest, blockId)
        // A chave inclui os hashes esperados: outro manifesto nunca herda o cache.
        val expectedKey = files.joinToString(",") { it.key + "=" + it.sha256 }
        val cacheId = "$blockId|$expectedKey"
        val fingerprint = dirFingerprint(blockDir)
        synchronized(validCache) {
            validCache[cacheId]?.let { (cachedFingerprint, valid) ->
                if (cachedFingerprint == fingerprint) return valid
            }
        }
        val valid = files.isNotEmpty() && files.all { file ->
            val local = File(blockDir, relativeName(file.key, blockId))
            local.exists() && local.length() == file.bytes && sha256File(local) == file.sha256
        }
        synchronized(validCache) { validCache[cacheId] = fingerprint to valid }
        return valid
    }

    private fun relativeName(key: String, blockId: String): String {
        val prefix = when (blockId) {
            "qualcomm-common" -> "qualcomm/common/"
            "qualcomm-cpu" -> "qualcomm/cpu/"
            "qualcomm-npu" -> "qualcomm/npu/sm8850-htp-v81/"
            "tagarela" -> "tagarela/int8/"
            "parakeet-ptbr-30s" -> "parakeet-ptbr-30s/int8/"
            "nemotron-common" -> "nemotron/common/"
            "nemotron-320ms" -> "nemotron/320ms/"
            "nemotron-560ms" -> "nemotron/560ms/"
            "nemotron-1120ms" -> "nemotron/1120ms/"
            "sherpa-runtime-arm64-v8a" -> "runtime/sherpa-onnx/2.0.4/arm64-v8a/"
            "sherpa-runtime-x86_64" -> "runtime/sherpa-onnx/2.0.4/x86_64/"
            else -> return key.substringAfterLast('/')
        }
        return key.removePrefix(prefix)
    }

    /** ABI do aparelho para resolver o runtime Sherpa do pacote. */
    fun deviceAbi(): String = abiOverride ?: detectAbi()

    /**
     * Verificacao rapida para telas de UI: confere marcador `.asr-valid`
     * publicado na instalacao (mesmos key/sha256/bytes do manifesto) e a
     * presenca + tamanho exato de cada arquivo no disco, sem reler GB para
     * recalcular SHA-256 a cada abertura de tela.
     */
    fun blockValidQuick(blockId: String, manifest: LocalAsrManifest.Manifest): Boolean {
        val blockDir = runtime.installedBlockDir(blockId)
        val marker = markerFile(blockDir)
        if (!blockDir.exists() || !marker.isFile) return false
        val files = filesOfBlock(manifest, blockId)
        if (files.isEmpty()) return false
        val expectedKey = files.joinToString(",") { it.key + "=" + it.sha256 }
        val cacheId = "$blockId|$expectedKey"
        val fingerprint = dirFingerprint(blockDir)
        synchronized(validCache) {
            validCache[cacheId]?.let { (cachedFingerprint, valid) ->
                if (cachedFingerprint == fingerprint) return valid
            }
        }
        val markerMatches = runCatching {
            val json = JSONObject(marker.readText())
            if (json.optString("blockId") != blockId) return@runCatching false
            val entries = json.optJSONArray("files") ?: return@runCatching false
            if (entries.length() != files.size) return@runCatching false
            val recorded = HashMap<String, Pair<String, Long>>(entries.length())
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: return@runCatching false
                recorded[obj.optString("key")] = obj.optString("sha256") to obj.optLong("bytes", -1L)
            }
            files.all { file ->
                val pair = recorded[file.key]
                pair != null && pair.first == file.sha256 && pair.second == file.bytes
            }
        }.getOrDefault(false)
        if (!markerMatches) return false
        return files.all { file ->
            val local = File(blockDir, relativeName(file.key, blockId))
            local.isFile && local.length() == file.bytes
        }
    }

    /** Todos os blocos resolvidos do pacote estao instalados (checagem rapida de UI)? */
    fun packageInstalledQuick(packageId: String, manifest: LocalAsrManifest.Manifest): Boolean {
        val files = LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(packageId), deviceAbi())
        val blocks = files.mapNotNull { blockIdForKey(it.key) }.distinct()
        return blocks.isNotEmpty() && blocks.all { blockValidQuick(it, manifest) }
    }

    /** Todos os blocos resolvidos do pacote estao instalados e validos? */
    fun packageInstalled(packageId: String, manifest: LocalAsrManifest.Manifest): Boolean {
        val files = LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(packageId), deviceAbi())
        val blocks = files.mapNotNull { blockIdForKey(it.key) }.distinct()
        return blocks.isNotEmpty() && blocks.all { blockValid(it, manifest) }
    }

    /**
     * Instala os blocos dos pacotes a partir dos arquivos completos em
     * `downloads/`. Valida hashes, roda [validator] em staging e promove
     * por rename com rollback verificado.
     */
    fun install(
        packageIds: List<String>,
        manifest: LocalAsrManifest.Manifest
    ): InstallResult = synchronized(operationLock) {
        installLocked(packageIds, manifest)
    }

    private fun installLocked(packageIds: List<String>, manifest: LocalAsrManifest.Manifest): InstallResult {
        val resolved = LocalAsrDownloadPolicy.resolvedFiles(manifest, packageIds, deviceAbi())
        // Runtime Sherpa primeiro: o validador dos blocos de modelo pre-carrega
        // o JNI a partir do staging irmao antes de abrir o reconhecedor.
        val blocks = resolved.mapNotNull { blockIdForKey(it.key) }.distinct()
            .sortedBy { blockId -> if (blockId.startsWith("sherpa-runtime-")) 0 else 1 }
        if (blocks.isEmpty()) return InstallResult(false, "nenhum pacote instalavel")
        packageIds.forEach { store.save(it, LocalAsrPackageState.INSTALLING) }

        // Fase 1: staging COMPLETO de todos os blocos pendentes (hash apenas).
        // O grafo fica preparado (irmãos em staging) antes de qualquer smoke:
        // validar bloco a bloco durante a cópia não enxerga o conjunto inteiro.
        val stagedBlocks = mutableListOf<String>()
        for (blockId in blocks) {
            if (blockValid(blockId, manifest)) continue
            if (blockId.startsWith("sherpa-runtime-") && runtime.isMapped(blockId)) {
                // JNI ja mapeado neste processo: trocar os bytes por baixo do
                // loader e recusado ate reiniciar (nunca promover por cima).
                stagedBlocks.forEach { File(runtime.stagingDir, it).deleteRecursively() }
                packageIds.forEach {
                    store.save(
                        it, LocalAsrPackageState.INVALID_REPAIR,
                        "runtime Sherpa em uso neste processo: $blockId"
                    )
                }
                return InstallResult(
                    false,
                    "runtime Sherpa ja carregado neste processo; reinicie o app para trocar: $blockId"
                )
            }
            val staged = try {
                synchronized(lockFor(blockId)) {
                    // Rechecagem sob a trava: outro instalador pode ter promovido
                    // o bloco enquanto este esperava — nunca apagar o staging alheio.
                    if (blockValid(blockId, manifest)) {
                        return@synchronized false
                    }
                    val stagingDir = File(runtime.stagingDir, blockId)
                    stagingDir.deleteRecursively()
                    stagingDir.mkdirs()
                    for (file in filesOfBlock(manifest, blockId)) {
                        val downloaded = runtime.downloadedFile(file.key)
                        if (!downloaded.exists() || downloaded.length() != file.bytes ||
                            sha256File(downloaded) != file.sha256
                        ) {
                            stagingDir.deleteRecursively()
                            stagedBlocks.forEach { File(runtime.stagingDir, it).deleteRecursively() }
                            packageIds.forEach {
                                store.save(it, LocalAsrPackageState.PARTIAL, "download incompleto: ${file.key}")
                            }
                            return InstallResult(false, "download incompleto para ${file.key}")
                        }
                        val target = File(stagingDir, relativeName(file.key, blockId))
                        target.parentFile?.mkdirs()
                        downloaded.copyTo(target, overwrite = true)
                    }
                    true
                }
            } catch (error: Exception) {
                // Falha de leitura/escrita ao preparar o staging nao pode virar
                // sucesso nem deixar a transacao presa: limpa o que foi montado
                // e fecha os pacotes como invalidos para reparo.
                File(runtime.stagingDir, blockId).deleteRecursively()
                stagedBlocks.forEach { File(runtime.stagingDir, it).deleteRecursively() }
                val message = "falha ao preparar staging de $blockId: " +
                    (error.message ?: error.javaClass.simpleName)
                packageIds.forEach {
                    store.save(it, LocalAsrPackageState.INVALID_REPAIR, message)
                }
                return InstallResult(false, message)
            }
            if (staged) stagedBlocks += blockId
        }

        // Fase 1.5: validacao integral, com o grafo inteiro em staging.
        // Com packageValidator, UMA chamada por pacote (mapa de IDs resolvidos
        // da ABI: staging nos pendentes, installed nos validos) substitui o
        // validator por bloco; sem ele, vale o validator por bloco abaixo.
        val validatedBlocks = mutableListOf<String>()
        val packageValidatorLocal = packageValidator
        if (packageValidatorLocal != null) {
            for (packageId in packageIds) {
                val resolvedForPackage = LocalAsrDownloadPolicy.resolvedFiles(
                    manifest, listOf(packageId), deviceAbi()
                )
                val filesById = resolvedForPackage.associate { file ->
                    val blockId = blockIdForKey(file.key)
                    val baseDir = if (blockId != null && blockValid(blockId, manifest)) {
                        runtime.installedBlockDir(blockId)
                    } else {
                        File(runtime.stagingDir, blockId ?: file.key)
                    }
                    val relative = if (blockId != null) {
                        relativeName(file.key, blockId)
                    } else {
                        file.key.substringAfterLast('/')
                    }
                    file.id to File(baseDir, relative)
                }
                val accepted = runCatching {
                    packageValidatorLocal.invoke(packageId, filesById)
                }.getOrDefault(false)
                if (!accepted) {
                    stagedBlocks.forEach { File(runtime.stagingDir, it).deleteRecursively() }
                    packageIds.forEach {
                        store.save(it, LocalAsrPackageState.INVALID_REPAIR, "validacao do pacote falhou: $packageId")
                    }
                    return InstallResult(false, "validacao do pacote falhou: $packageId")
                }
            }
            validatedBlocks += stagedBlocks
        } else {
            for (blockId in stagedBlocks) {
                synchronized(lockFor(blockId)) {
                    if (blockValid(blockId, manifest)) return@synchronized
                    val stagingDir = File(runtime.stagingDir, blockId)
                    if (!runCatching { validator(blockId, stagingDir) }.getOrDefault(false)) {
                        stagedBlocks.forEach { File(runtime.stagingDir, it).deleteRecursively() }
                        packageIds.forEach {
                            store.save(it, LocalAsrPackageState.INVALID_REPAIR, "validacao do motor falhou: $blockId")
                        }
                        return InstallResult(false, "validacao do motor falhou: $blockId")
                    }
                    validatedBlocks += blockId
                }
            }
        }

        // Fase 2: promocao com backup e rollback.
        val txId = "tx" + System.currentTimeMillis().toString(36)
        val backups = mutableListOf<Pair<String, File>>()
        val newlyInstalled = mutableListOf<String>()
        for (blockId in validatedBlocks) {
            val failure = synchronized(lockFor(blockId)) {
                try {
                    // Outro instalador pode ter promovido o bloco entre as fases.
                    if (blockValid(blockId, manifest)) return@synchronized null as String?
                    val stagingDir = File(runtime.stagingDir, blockId)
                    val installedDir = runtime.installedBlockDir(blockId)
                    val backupDir = File(runtime.backupDir, "$blockId.$txId")
                    var hadPrevious = false
                    if (installedDir.exists()) {
                        if (!mover(installedDir, backupDir)) return@synchronized "rename do anterior falhou: $blockId"
                        hadPrevious = true
                        backups += blockId to backupDir
                    }
                    if (!mover(stagingDir, installedDir)) {
                        val restored = if (hadPrevious) mover(backupDir, installedDir) else true
                        // So descarta o backup se a restauracao realmente voltou;
                        // falhou, o backup fica em disco para o recover() seguinte.
                        if (restored) dropBackup(backups, blockId)
                        return@synchronized "rename de promocao falhou: $blockId"
                    }
                    newlyInstalled += blockId
                    try {
                        writeMarker(blockId, manifest, installedDir)
                    } catch (error: Exception) {
                        return@synchronized "escrita do marcador falhou: $blockId: " +
                            (error.message ?: error.javaClass.simpleName)
                    }
                    invalidateBlockCache(blockId)
                    null as String?
                } catch (error: Exception) {
                    "falha ao promover $blockId: " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
            if (failure != null) {
                val rollbackFailure = try {
                    rollback(newlyInstalled, backups)
                    null
                } catch (error: Exception) {
                    error.message ?: error.javaClass.simpleName
                }
                val pending = backups.filter { it.second.exists() }.map { it.first }
                val leftovers = stagedBlocks.filterNot { deleteDirectoryConfirmed(File(runtime.stagingDir, it)) }
                val message = buildString {
                    append(failure)
                    if (rollbackFailure != null) append("; rollback falhou: $rollbackFailure")
                    if (pending.isNotEmpty()) append("; rollback pendente: $pending")
                    if (leftovers.isNotEmpty()) append("; staging pendente: $leftovers")
                }
                packageIds.forEach {
                    store.save(it, LocalAsrPackageState.INVALID_REPAIR, message)
                }
                return InstallResult(false, message)
            }
        }
        backups.forEach { (_, backupDir) -> backupDir.deleteRecursively() }
        packageIds.forEach { store.save(it, LocalAsrPackageState.INSTALLED) }
        return InstallResult(true)
    }

    private fun dropBackup(backups: MutableList<Pair<String, File>>, blockId: String) {
        backups.removeAll { it.first == blockId }
    }

    private fun rollback(
        newlyInstalled: List<String>,
        backups: List<Pair<String, File>>
    ) {
        val backupByBlock = backups.toMap()
        for (blockId in newlyInstalled) {
            val installedDir = runtime.installedBlockDir(blockId)
            val backupDir = backupByBlock[blockId]
            if (backupDir != null && backupDir.exists()) {
                installedDir.deleteRecursively()
                // Se o restore falhar, o backup permanece em disco e o
                // recover() da proxima subida o restaura/verifica.
                mover(backupDir, installedDir)
            } else {
                installedDir.deleteRecursively()
            }
            invalidateBlockCache(blockId)
        }
        // Backup de bloco cuja promocao nem comecou permanece e recover() decide.
    }

    private fun writeMarker(blockId: String, manifest: LocalAsrManifest.Manifest, blockDir: File) {
        val payload = JSONObject()
            .put("blockId", blockId)
            .put("generation", System.currentTimeMillis())
            .put("files", org.json.JSONArray().apply {
                filesOfBlock(manifest, blockId).forEach { file ->
                    put(JSONObject().put("key", file.key).put("sha256", file.sha256).put("bytes", file.bytes))
                }
            })
            .toString()
        val tmp = File(blockDir, ".asr-valid.${System.nanoTime()}.tmp")
        tmp.writeText(payload)
        // Nunca substituir por cópia parcial nem apagar um diretório inesperado.
        if (!tmp.renameTo(markerFile(blockDir))) {
            throw IOException("falha na publicação atômica do marcador: $blockId")
        }
        if (!markerFile(blockDir).isFile) {
            throw IOException("marcador nao publicado para $blockId")
        }
    }

    private fun affectedPackages(
        manifest: LocalAsrManifest.Manifest,
        blockIds: Set<String>
    ): List<String> = manifest.packages.map { it.id }.filter { packageId ->
        LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(packageId), deviceAbi())
            .any { file -> blockIdForKey(file.key) in blockIds }
    }

    /** Apaga o diretorio somente contando sucesso se ele realmente sumir. */
    private fun deleteDirectoryConfirmed(dir: File): Boolean {
        if (!dir.exists()) return true
        dir.deleteRecursively()
        return !dir.exists()
    }

    private fun downloadArtifacts(key: String): List<File> {
        val downloaded = runtime.downloadedFile(key)
        return listOf("", ".meta.json", ".part", ".part.meta.json").map { suffix ->
            File(downloaded.path + suffix)
        }
    }

    /**
     * Remove os artefatos de download de uma chave e so retorna os bytes
     * quando cada artefato existente realmente desapareceu. Falha de
     * remocao e erro observavel (IOException), nunca sucesso parcial.
     */
    private fun deleteDownloadArtifactsConfirmed(key: String): Long {
        var removed = 0L
        for (artifact in downloadArtifacts(key)) {
            if (!artifact.exists()) continue
            val bytes = if (artifact.isFile) artifact.length() else 0L
            if (!artifact.delete() || artifact.exists()) {
                throw IOException("falha ao excluir download: ${artifact.path}")
            }
            removed += bytes
        }
        return removed
    }

    /**
     * Recupera transacoes interrompidas. Chamado UMA vez na subida do processo
     * pelo dono do instalador, com o manifesto em maos:
     * `installer.recover(manifest)` (o Host faz isso ao montar o instalador).
     *
     * Com manifesto: marca os pacotes afetados como INSTALLING durante o
     * restore, verifica integralmente cada bloco restaurado (marcador +
     * tamanho + SHA-256) e fecha cada pacote afetado como INSTALLED apenas
     * se `packageInstalled` confirmar; backup corrompido e descartado
     * (nunca publicado como instalacao valida) e o pacote fica
     * INVALID_REPAIR. Sem manifesto, restaura como antes, sem verificar.
     *
     * Uma instalacao limpa interrompida pode nao deixar backup: pacotes que
     * restarem em INSTALLING sao reconciliados pela validade integral dos
     * blocos ja instalados, com limpeza confirmada do staging; o que nao
     * validar fecha como INVALID_REPAIR (downloads preservados para reparo).
     */
    fun recover(manifest: LocalAsrManifest.Manifest? = null) {
        synchronized(operationLock) { recoverLocked(manifest) }
    }

    private fun recoverLocked(manifest: LocalAsrManifest.Manifest? = null) {
        val touchedBlocks = mutableSetOf<String>()
        if (runtime.backupDir.exists()) {
            runtime.backupDir.listFiles()?.forEach { backup ->
            if (!backup.isDirectory) return@forEach
            val blockId = backup.name.substringBeforeLast('.', backup.name)
            synchronized(lockFor(blockId)) {
                val installedDir = runtime.installedBlockDir(blockId)
                val installedWithMarker =
                    installedDir.exists() && markerFile(installedDir).exists()
                if (installedWithMarker &&
                    (manifest == null || blockValid(blockId, manifest))
                ) {
                    backup.deleteRecursively()
                    invalidateBlockCache(blockId)
                    return@synchronized
                }
                touchedBlocks += blockId
                if (manifest != null) {
                    affectedPackages(manifest, setOf(blockId)).forEach { packageId ->
                        store.save(
                            packageId, LocalAsrPackageState.INSTALLING,
                            "recover: $blockId"
                        )
                    }
                }
                if (installedDir.exists()) installedDir.deleteRecursively()
                val moved = mover(backup, installedDir)
                invalidateBlockCache(blockId)
                if (!moved) return@synchronized
                if (manifest != null && !blockValid(blockId, manifest)) {
                    // Verificacao integral falhou: desfaz o restore e descarta
                    // o backup (bytes invalidos nunca viram instalacao valida).
                    installedDir.deleteRecursively()
                    backup.deleteRecursively()
                    invalidateBlockCache(blockId)
                }
            }
        }
            if (manifest != null && touchedBlocks.isNotEmpty()) {
                affectedPackages(manifest, touchedBlocks).forEach { packageId ->
                    val ok = packageInstalled(packageId, manifest)
                    store.save(
                        packageId,
                        if (ok) LocalAsrPackageState.INSTALLED else LocalAsrPackageState.INVALID_REPAIR,
                        "recover"
                    )
                }
            }
        }
        if (manifest != null) {
            reconcileInstallingPackages(manifest)
        }
    }

    /**
     * Fecha pacotes que ficaram em INSTALLING sem backup correspondente
     * (queda durante staging ou apos a promocao, antes do estado terminal).
     * Limpa o staging dos blocos resolvidos e so entao persiste o terminal
     * derivado da validade integral: INSTALLED se o pacote esta valido,
     * INVALID_REPAIR caso contrario. Se o staging nao puder ser limpo, o
     * estado permanece INSTALLING para a proxima subida tentar de novo.
     */
    private fun reconcileInstallingPackages(manifest: LocalAsrManifest.Manifest) {
        val installingIds = store.allStates()
            .filterValues { it == LocalAsrPackageState.INSTALLING }
            .keys
        for (packageId in installingIds) {
            val blocks = LocalAsrDownloadPolicy.resolvedFiles(
                manifest, listOf(packageId), deviceAbi()
            ).mapNotNull { blockIdForKey(it.key) }.distinct()
            var stagingClean = true
            for (blockId in blocks) {
                synchronized(lockFor(blockId)) {
                    if (!deleteDirectoryConfirmed(File(runtime.stagingDir, blockId))) {
                        stagingClean = false
                    }
                    invalidateBlockCache(blockId)
                }
            }
            if (!stagingClean) continue
            val installed = packageInstalled(packageId, manifest)
            store.save(
                packageId,
                if (installed) {
                    LocalAsrPackageState.INSTALLED
                } else {
                    LocalAsrPackageState.INVALID_REPAIR
                },
                if (installed) {
                    "recover: promocao concluida antes da queda"
                } else {
                    "recover: instalacao interrompida sem backup"
                }
            )
        }
    }

    /** Resultado da coleta diferida executada neste processo. */
    data class DeferredGcResult(
        val deletedBlocks: Set<String>,
        val keptBlocks: Set<String>,
        val stillDeferredBlocks: Set<String>
    )

    /**
     * Executa a coleta diferida pendente (marcadores de blocos mapeados em
     * processos anteriores). Sob a trava de cada bloco: mapeado neste
     * processo mantem o marcador; referenciado por pacote vivo mantem os
     * arquivos e limpa o marcador; sem referencia, apaga e limpa o marcador.
     * Chamado pelo dono na subida, apos `recover(manifest)`.
     */
    fun processDeferredGc(
        manifest: LocalAsrManifest.Manifest,
        livePackageIds: Set<String>
    ): DeferredGcResult = synchronized(operationLock) {
        processDeferredGcLocked(manifest, livePackageIds)
    }

    private fun processDeferredGcLocked(
        manifest: LocalAsrManifest.Manifest,
        livePackageIds: Set<String>
    ): DeferredGcResult {
        val liveBlocks = livePackageIds.flatMap { live ->
            LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(live), deviceAbi())
                .mapNotNull { blockIdForKey(it.key) }
        }.toSet()
        val deleted = mutableSetOf<String>()
        val kept = mutableSetOf<String>()
        val stillDeferred = mutableSetOf<String>()
        for (blockId in runtime.deferredBlocks().sorted()) {
            synchronized(lockFor(blockId)) {
                val outcome = runtime.runIfNotMapped(blockId) {
                    if (blockId in liveBlocks) {
                        runtime.clearDeferred(blockId)
                        "kept"
                    } else {
                        val installedRemoved = deleteDirectoryConfirmed(
                            runtime.installedBlockDir(blockId)
                        )
                        val stagingRemoved = deleteDirectoryConfirmed(
                            File(runtime.stagingDir, blockId)
                        )
                        if (!installedRemoved || !stagingRemoved) {
                            "stillDeferred"
                        } else {
                            try {
                                filesOfBlock(manifest, blockId).forEach { file ->
                                    deleteDownloadArtifactsConfirmed(file.key)
                                }
                                runtime.clearDeferred(blockId)
                                invalidateBlockCache(blockId)
                                "deleted"
                            } catch (error: Exception) {
                                "stillDeferred"
                            }
                        }
                    }
                }
                when (outcome) {
                    null, "stillDeferred" -> stillDeferred += blockId
                    "kept" -> kept += blockId
                    else -> deleted += blockId
                }
            }
        }
        return DeferredGcResult(deleted, kept, stillDeferred)
    }

    /**
     * Exclui o pacote e coleta blocos que nenhum pacote vivo referencia.
     * Bloco mapeado neste processo e adiado (marcador), nunca apagado agora.
     */
    fun deletePackage(
        packageId: String,
        manifest: LocalAsrManifest.Manifest,
        livePackageIds: Set<String>
    ): DeleteResult = synchronized(operationLock) {
        deletePackageLocked(packageId, manifest, livePackageIds)
    }

    private fun deletePackageLocked(
        packageId: String,
        manifest: LocalAsrManifest.Manifest,
        livePackageIds: Set<String>
    ): DeleteResult {
        store.save(packageId, LocalAsrPackageState.DELETING)
        val ownFiles = LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(packageId), deviceAbi())
        val ownBlocks = ownFiles.mapNotNull { blockIdForKey(it.key) }.distinct()
        val liveFiles = livePackageIds.flatMap { live ->
            LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(live), deviceAbi())
        }
        val liveKeys = liveFiles.map { it.key }.toSet()
        val liveBlocks = liveFiles.mapNotNull { blockIdForKey(it.key) }.toSet()
        var removed = 0L
        val deferred = mutableSetOf<String>()
        val kept = mutableSetOf<String>()
        for (blockId in ownBlocks) {
            if (blockId in liveBlocks) {
                kept += blockId
                continue
            }
            synchronized(lockFor(blockId)) {
                // Checagem + exclusao atomicas sob o monitor do mapeamento:
                // um load concorrente nao entra entre a decisao e o delete.
                // So conta bytes removidos quando o diretorio realmente some;
                // falha de remocao propaga como IOException, sem limpar o
                // registro do pacote (sem alegar sucesso).
                val removedHere = runtime.runIfNotMapped(blockId) {
                    var bytes = 0L
                    val dir = runtime.installedBlockDir(blockId)
                    if (dir.exists()) {
                        bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        if (!deleteDirectoryConfirmed(dir)) {
                            throw IOException("falha ao excluir bloco instalado: $blockId")
                        }
                    }
                    invalidateBlockCache(blockId)
                    val stagingDir = File(runtime.stagingDir, blockId)
                    if (!deleteDirectoryConfirmed(stagingDir)) {
                        throw IOException("falha ao excluir staging: $blockId")
                    }
                    bytes
                }
                if (removedHere == null) {
                    runtime.deferGc(blockId)
                    deferred += blockId
                } else {
                    removed += removedHere
                }
            }
        }
        // Downloads exclusivos tambem saem (final, .part e metadados);
        // os compartilhados com pacotes vivos ficam. Bloco mapeado adia
        // apenas o instalado: o download nao esta mapeado e sai agora.
        for (file in ownFiles) {
            if (file.key in liveKeys) continue
            removed += deleteDownloadArtifactsConfirmed(file.key)
        }
        store.clear(packageId)
        return DeleteResult(removed, deferred, kept)
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8 * 1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Mapeia `os.arch` para a ABI Android dos runtimes publicados. */
        fun detectAbi(arch: String? = runCatching { System.getProperty("os.arch") }.getOrNull()): String {
            val normalized = arch?.lowercase().orEmpty()
            return if (normalized.contains("x86_64") || normalized.contains("amd64")) {
                "x86_64"
            } else {
                "arm64-v8a"
            }
        }
    }
}
