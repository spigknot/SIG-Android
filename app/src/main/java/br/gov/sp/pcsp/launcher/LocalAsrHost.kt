package br.gov.sp.pcsp.launcher

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient

/** Promocao `.part` -> final e validade do arquivo baixado (R02-05).
 *
 * `promote` nunca apaga o destino antes: o rename no mesmo volume substitui
 * atomicamente; se falhar, copia para temporario no diretorio do destino e
 * renomeia de novo. Falha explicita (false) em vez de sucesso fingido.
 */
internal object LocalAsrPromote {

    fun promote(
        part: File,
        target: File,
        rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) }
    ): Boolean {
        if (!part.isFile) return false
        target.parentFile?.mkdirs()
        val partBytes = part.length()
        if (!target.exists()) {
            if (rename(part, target)) return true
            val tmp = File(target.parentFile ?: File("."), target.name + ".promote-tmp")
            return runCatching {
                part.copyTo(tmp, overwrite = true)
                if (rename(tmp, target)) {
                    part.delete()
                    true
                } else {
                    tmp.delete()
                    false
                }
            }.getOrDefault(false)
        }
        // Destino existe: rename direto substitui em POSIX/Android. No Windows
        // ele falha sem tocar em nada — ai entra backup verificado + rollback.
        if (rename(part, target) && target.length() == partBytes) return true
        val targetBytes = target.length()
        val backup = File(
            target.parentFile ?: File("."),
            target.name + ".bak-" + System.nanoTime().toString(36)
        )
        if (!rename(target, backup)) return false
        if (!backup.isFile || backup.length() != targetBytes) {
            // Backup nao conferido: devolve o destino como estava.
            if (target.exists()) target.delete()
            rename(backup, target)
            return false
        }
        if (rename(part, target) && target.length() == partBytes) {
            backup.delete()
            return true
        }
        // Rollback: remove o que foi promovido e restaura o backup verificado.
        if (target.exists()) target.delete()
        if (!rename(backup, target)) {
            runCatching { backup.copyTo(target, overwrite = true) }
            backup.delete()
        }
        return false
    }

    /**
     * Validade do arquivo final: tamanho exato E hash integral confere.
     * A meta e apenas pista de retomada — nunca e confiavel sozinha (um
     * arquivo corrompido de mesmo tamanho com a meta original integra seria
     * aceito se ela fosse a unica prova). Quem chama cacheia por geracao.
     */
    fun finalFileValid(
        target: File,
        @Suppress("UNUSED_PARAMETER") meta: File,
        expectedBytes: Long,
        expectedSha256: String,
        shaOf: (File) -> String
    ): Boolean {
        if (!target.isFile || target.length() != expectedBytes) return false
        return runCatching { shaOf(target) == expectedSha256 }.getOrDefault(false)
    }
}

/** Fiacao em escopo de aplicacao do ASR local (§4.5, §6).
 *
 * Um runtime/installer/operations por processo; downloads e instalacao sao
 * jobs do [LocalAsrOperations] (tela fecha e reabre sem perder o job).
 * Arquivos completos conferidos nunca voltam a rede; baixar nao instala.
 */
object LocalAsrHost {
    @Volatile private var runtimeInstance: LocalAsrRuntime? = null
    @Volatile private var installerInstance: LocalAsrInstaller? = null
    @Volatile private var manifestInstance: LocalAsrManifest.Manifest? = null
    @Volatile private var operationsInstance: LocalAsrOperations? = null
    @Volatile private var downloaderInstance: LocalAsrDownloader? = null

    private val downloadCancels = ConcurrentHashMap<String, AtomicBoolean>()

    // Trava por arquivo do manifesto: dois pacotes baixando ao mesmo tempo
    // serializam só o arquivo compartilhado (download+promoção juntos, com
    // rechecagem de validade ao entrar); arquivos/pacotes distintos seguem
    // em paralelo.
    private val downloadFileLocks = ConcurrentHashMap<String, Any>()
    private fun downloadFileLock(key: String): Any =
        downloadFileLocks.computeIfAbsent(key) { Any() }

    // Cache de validade por (caminho, sha esperado) -> (fingerprint, valido):
    // o hash integral de GB roda uma vez por geracao do arquivo (R02-05).
    private val finalValidCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    fun runtime(context: Context): LocalAsrRuntime =
        runtimeInstance ?: synchronized(this) {
            runtimeInstance ?: LocalAsrRuntime(LocalAsrRuntime.defaultRoot(context))
                .also { runtimeInstance = it }
        }

    fun installer(context: Context): LocalAsrInstaller =
        installerInstance ?: synchronized(this) {
            val rt = runtime(context)
            installerInstance ?: LocalAsrInstaller(
                rt.rootDir, rt,
                packageValidator = LocalAsrEngines.packageValidator(context.applicationContext, rt),
                abiOverride = LocalAsrEngines.abi()
            ).also { instance ->
                val catalog = manifest(context.applicationContext)
                instance.recover(catalog)
                val live = instance.store.allStates().filterValues {
                    it != LocalAsrPackageState.ABSENT && it != LocalAsrPackageState.INCOMPATIBLE
                }.keys
                instance.processDeferredGc(catalog, live)
                installerInstance = instance
            }
        }

    fun operations(): LocalAsrOperations =
        operationsInstance ?: synchronized(this) {
            operationsInstance ?: LocalAsrOperations().also { operationsInstance = it }
        }

    fun downloader(context: Context): LocalAsrDownloader =
        downloaderInstance ?: synchronized(this) {
            val manifest = manifest(context)
            downloaderInstance ?: LocalAsrDownloader(
                client = OkHttpClient(),
                publicBase = manifest.publicBase
            ).also { downloaderInstance = it }
        }

    /** Manifesto fixado no APK (asset catalog-v1), verificado por arquivo. */
    fun manifest(context: Context): LocalAsrManifest.Manifest =
        manifestInstance ?: synchronized(this) {
            manifestInstance ?: loadManifest(context).also { manifestInstance = it }
        }

    private fun loadManifest(context: Context): LocalAsrManifest.Manifest {
        val json = context.assets.open("local_asr/catalog-v1.json")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        return LocalAsrManifest.parse(json, expectedSha256 = null)
    }

    /** Pacotes instalaveis de cada modelo (CPU/NPU separados; legado aceita ambos). */
    fun packagesForModel(modelId: String): List<String> = when (modelId) {
        LocalAsrCatalog.QUALCOMM_CPU_ID -> listOf("qualcomm-cpu")
        LocalAsrCatalog.QUALCOMM_NPU_ID -> listOf("qualcomm-npu")
        LocalAsrCatalog.QUALCOMM_ID -> listOf("qualcomm-cpu", "qualcomm-npu")
        LocalAsrCatalog.TAGARELA_ID -> listOf("tagarela")
        LocalAsrCatalog.PARAKEET_PTBR_30S_ID -> listOf("parakeet-ptbr-30s")
        LocalAsrCatalog.N320_ID -> listOf("nemotron-320ms")
        LocalAsrCatalog.N560_ID -> listOf("nemotron-560ms")
        LocalAsrCatalog.N1120_ID -> listOf("nemotron-1120ms")
        else -> emptyList()
    }

    fun packageForRoute(routeId: String): String = when (routeId) {
        "local.qualcomm+cpu" -> "qualcomm-cpu"
        "local.qualcomm+npu" -> "qualcomm-npu"
        else -> packagesForModel(routeId).singleOrNull()
            ?: throw IllegalArgumentException("Rota ASR local desconhecida ou sem backend: $routeId")
    }

    /**
     * Estado rapido dos arquivos em downloads/ para telas de UI: usa o cache
     * em RAM ou valida tamanho exato + metadado `.meta.json` (gravado apenas
     * apos conferencia SHA-256 no download), sem reler gigabytes em disco.
     * Download e instalacao continuam usando [existingFiles] com SHA-256 completo.
     */
    fun existingFilesQuick(context: Context, manifest: LocalAsrManifest.Manifest): Map<String, LocalAsrDownloadPolicy.Existing> {
        val rt = runtime(context)
        return manifest.files.associate { file ->
            val downloaded = rt.downloadedFile(file.key)
            val meta = File(downloaded.path + ".meta.json")
            val fingerprint = downloaded.length() * 31L + downloaded.lastModified()
            val cacheKey = downloaded.absolutePath + "|" + file.sha256
            val cached = finalValidCache[cacheKey]?.takeIf { it.first == fingerprint }?.second
            val valid = cached ?: run {
                if (!downloaded.isFile || downloaded.length() != file.bytes) {
                    false
                } else if (meta.isFile) {
                    runCatching {
                        val json = org.json.JSONObject(meta.readText())
                        json.optString("sha256") == file.sha256 && json.optLong("bytes", -1L) == file.bytes
                    }.getOrDefault(false)
                } else {
                    true
                }
            }
            file.id to LocalAsrDownloadPolicy.Existing(
                bytesOnDisk = if (valid) downloaded.length() else File(downloaded.path + ".part").length(),
                valid = valid
            )
        }
    }

    /** Estado conhecido dos arquivos em downloads/ para o plano deduplicado. */
    fun existingFiles(context: Context, manifest: LocalAsrManifest.Manifest): Map<String, LocalAsrDownloadPolicy.Existing> {
        val rt = runtime(context)
        return manifest.files.associate { file ->
            val downloaded = rt.downloadedFile(file.key)
            val meta = File(downloaded.path + ".meta.json")
            val fingerprint = downloaded.length() * 31L + downloaded.lastModified()
            val cacheKey = downloaded.absolutePath + "|" + file.sha256
            val valid = finalValidCache[cacheKey]
                ?.takeIf { it.first == fingerprint }?.second
                ?: LocalAsrPromote.finalFileValid(
                    downloaded, meta, file.bytes, file.sha256
                ) { sha256File(it) }.also { computed ->
                    finalValidCache[cacheKey] = fingerprint to computed
                }
            file.id to LocalAsrDownloadPolicy.Existing(
                bytesOnDisk = if (valid) downloaded.length() else File(downloaded.path + ".part").length(),
                valid = valid
            )
        }
    }

    // Serializa instalação/exclusão (nunca o download: pacotes diferentes
    // baixam em paralelo, serializando só por arquivo — ver downloadFileLock).
    private val downloadWriter = Any()

    fun requiredBytes(context: Context, plan: LocalAsrDownloadPolicy.Plan): Long {
        val installer = installer(context)
        val catalog = manifest(context)
        val valid = mutableMapOf<String, Boolean>()
        return plan.requiredBytes { file ->
            val id = installer.blockIdForKey(file.key)
            id != null && valid.getOrPut(id) { installer.blockValid(id, catalog) }
        }
    }

    fun npuFacts(context: Context, installed: Boolean = false) = LocalAsrHardwarePolicy.Input(
        LocalAsrEngines.abi(), android.os.Build.VERSION.SDK_INT,
        if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL.orEmpty() else "",
        installed, installed, QairtDependencyManager.isInstalled(context),
        QairtDependencyManager.htpArchitecture(context) == "81"
    )

    /**
     * Baixa os pacotes sem serializar pacotes diferentes: a concorrência é
     * por arquivo ([downloadFileLock]) e o plano é recalculado por chamada,
     * então baixar CPU e NPU ao mesmo tempo não duplica o compartilhado.
     */
    fun downloadPackages(
        context: Context,
        packageIds: List<String>,
        onProgress: (Long, Long) -> Unit
    ): LocalAsrDownloader.Outcome = downloadReserved(context, packageIds, onProgress)

    private fun downloadReserved(
        context: Context,
        packageIds: List<String>,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): LocalAsrDownloader.Outcome {
        val manifest = manifest(context)
        val rt = runtime(context)
        val store = installer(context).store
        val key = packageIds.joinToString("+")
        // Planejamento + reserva de estado sob downloadWriter (sem I/O de
        // rede): o delete lê os pacotes vivos do store sob a mesma trava,
        // então apagar nunca corre contra um download ainda não reservado
        // (que apagaria o arquivo compartilhado em voo). A rede fica fora.
        val (plan, token) = synchronized(downloadWriter) {
            val plan = LocalAsrDownloadPolicy.plan(
                manifest, packageIds, LocalAsrEngines.abi(), existingFiles(context, manifest)
            )
            val hardware = if ("qualcomm-npu" in packageIds) {
                LocalAsrHardwarePolicy.npuDownload(npuFacts(context))
            } else null
            if (hardware?.eligible == false || rt.rootDir.usableSpace < requiredBytes(context, plan)) {
                return LocalAsrDownloader.Outcome(LocalAsrDownloader.Status.FAILED, 0L,
                    hardware?.reason?.takeIf { it.isNotBlank() } ?: "Espaço insuficiente para baixar e instalar")
            }
            // Token unico por chave em voo: cancelamento tardio nao troca o alvo.
            val newToken = AtomicBoolean(false)
            val token = downloadCancels.putIfAbsent(key, newToken) ?: newToken
            packageIds.forEach { store.save(it, LocalAsrPackageState.DOWNLOADING) }
            operations().setState(key, "DOWNLOADING")
            plan to token
        }
        var completedBytes = plan.validSkipped.sumOf { it.bytes }
        try {
            for (file in plan.filesToDownload) {
                // Um arquivo por vez entre downloads concorrentes: quem entra
                // depois recheca o alvo que o anterior promoveu e não volta
                // à rede pelo compartilhado.
                synchronized(downloadFileLock(file.key)) {
                    val target = rt.downloadedFile(file.key)
                    if (LocalAsrPromote.finalFileValid(
                            target, File(target.path + ".meta.json"),
                            file.bytes, file.sha256
                        ) { sha256File(it) }
                    ) {
                        completedBytes += file.bytes
                        onProgress(completedBytes, plan.totalBytes)
                        return@synchronized
                    }
                    val part = File(rt.downloadsDir, file.key + ".part")
                    val missing = file.bytes - part.length().coerceIn(0L, file.bytes)
                    if (missing > 0L && rt.rootDir.usableSpace < missing) {
                        val failure = LocalAsrDownloader.Outcome(
                            LocalAsrDownloader.Status.FAILED, part.length(),
                            "Espaço insuficiente para baixar e instalar"
                        )
                        packageIds.forEach {
                            store.save(it, LocalAsrPackageState.PARTIAL, failure.message)
                        }
                        operations().setState(key, "PARTIAL")
                        return failure
                    }
                    val base = completedBytes
                    val outcome = downloader(context).download(
                        file = file,
                        destPart = part,
                        cancel = { token.get() || operations().cancelled("download:$key") },
                        onProgress = { fileBytes, _ ->
                            val total = base + fileBytes
                            operations().publishProgress(key, file.key, fileBytes, file.bytes, total, plan.totalBytes)
                            onProgress(total, plan.totalBytes)
                        }
                    )
                    when (outcome.status) {
                        LocalAsrDownloader.Status.COMPLETE,
                        LocalAsrDownloader.Status.ALREADY_COMPLETE -> {
                            val partMeta = File(part.path + ".meta.json")
                            val promoted = LocalAsrPromote.promote(part, target) &&
                                if (partMeta.exists()) {
                                    LocalAsrPromote.promote(
                                        partMeta, File(target.path + ".meta.json")
                                    )
                                } else {
                                    true
                                }
                            if (!promoted) {
                                val failure = LocalAsrDownloader.Outcome(
                                    LocalAsrDownloader.Status.FAILED,
                                    part.length(),
                                    "rename do download falhou: ${file.key}"
                                )
                                packageIds.forEach {
                                    store.save(it, LocalAsrPackageState.PARTIAL, failure.message)
                                }
                                operations().setState(key, "PARTIAL")
                                return failure
                            }
                            completedBytes += file.bytes
                            onProgress(completedBytes, plan.totalBytes)
                        }
                        else -> {
                            packageIds.forEach { store.save(it, LocalAsrPackageState.PARTIAL, outcome.message) }
                            operations().setState(key, "PARTIAL")
                            return outcome
                        }
                    }
                }
            }
            packageIds.forEach { store.save(it, LocalAsrPackageState.DOWNLOADED_VERIFIED) }
            operations().setState(key, "DOWNLOADED_VERIFIED")
            return LocalAsrDownloader.Outcome(
                LocalAsrDownloader.Status.COMPLETE, plan.totalBytes
            )
        } finally {
            downloadCancels.remove(key, token)
        }
    }

    /** Cancela o download em voo da chave de pacotes, se houver. */
    fun cancelDownload(packageKey: String) {
        downloadCancels[packageKey]?.set(true)
        operations().cancel("download:$packageKey")
    }

    /** Instala pacotes ja baixados (promocao transacional com rollback). */
    fun installPackages(context: Context, packageIds: List<String>): LocalAsrInstaller.InstallResult {
        val key = packageIds.joinToString("+")
        operations().setState(key, "INSTALLING")
        val result = try {
            LocalAsrOperations.reserve().use {
                synchronized(downloadWriter) {
                    val catalog = manifest(context)
                    val plan = LocalAsrDownloadPolicy.plan(catalog, packageIds, LocalAsrEngines.abi(), existingFiles(context, catalog))
                    val npu = if ("qualcomm-npu" in packageIds) LocalAsrHardwarePolicy.npuInstall(npuFacts(context)) else null
                    when {
                        npu?.eligible == false -> LocalAsrInstaller.InstallResult(false, npu.reason)
                        runtime(context).rootDir.usableSpace < requiredBytes(context, plan) ->
                            LocalAsrInstaller.InstallResult(false, "Espaço insuficiente para preparar a instalação")
                        else -> installer(context).install(packageIds, catalog)
                    }
                }
            }
        } catch (error: Exception) {
            LocalAsrInstaller.InstallResult(false, error.message ?: "Falha de instalação")
        }
        operations().setState(key, if (result.success) "INSTALLED" else "INVALID_REPAIR")
        return result
    }

    /** Exclui pacote coletando so blocos sem referencia viva. */
    fun deletePackage(context: Context, packageId: String): LocalAsrInstaller.DeleteResult =
        LocalAsrOperations.reserve().use { synchronized(downloadWriter) { deleteReserved(context, packageId) } }

    private fun deleteReserved(context: Context, packageId: String): LocalAsrInstaller.DeleteResult {
        val manifest = manifest(context)
        val store = installer(context).store
        val live = store.allStates()
            .filter { (id, state) ->
                id != packageId && state != LocalAsrPackageState.ABSENT &&
                    state != LocalAsrPackageState.INCOMPATIBLE
            }
            .keys
        val result = installer(context).deletePackage(packageId, manifest, live)
        finalValidCache.clear()
        operations().setState(packageId, "ABSENT")
        return result
    }

    /** Amostra de benchmark: arquivo em cache verificado, ou null se ausente. */
    fun benchmarkAudioFile(context: Context): File? {
        val manifest = manifest(context)
        val bench = manifest.benchmark ?: return null
        val cached = runtime(context).benchmarkCacheFile()
        if (cached.isFile && cached.length() == bench.bytes && sha256File(cached) == bench.sha256) {
            return cached
        }
        return null
    }

    /** Baixa a amostra de benchmark para o cache (somente apos confirmacao). */
    fun downloadBenchmarkAudio(context: Context, cancel: () -> Boolean): File? {
        val manifest = manifest(context)
        val bench = manifest.benchmark ?: return null
        val fileEntry = manifest.fileById(bench.id) ?: return null
        val target = runtime(context).benchmarkCacheFile()
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part")
        val outcome = downloader(context).download(
            file = fileEntry, destPart = part, cancel = cancel, onProgress = { _, _ -> }
        )
        return if (outcome.status == LocalAsrDownloader.Status.COMPLETE ||
            outcome.status == LocalAsrDownloader.Status.ALREADY_COMPLETE
        ) {
            if (LocalAsrPromote.promote(part, target)) target else null
        } else {
            null
        }
    }

    /** Tabela persistida do benchmark (ultima rodada por modo, em benchmarkDir). */
    fun benchmarkStore(context: Context): LocalAsrBenchmarkStore =
        LocalAsrBenchmarkStore(runtime(context).benchmarkDir)

    /** Fabrica de produto para o benchmark no aparelho. */
    fun benchmarkFactory(context: Context, runtime: LocalAsrRuntime): LocalAsrBenchmark.Factory =
        object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine {
                LocalAsrEngines.refusalFor(modelId)?.let { error(it) }
                return when (modelId) {
                LocalAsrCatalog.QUALCOMM_CPU_ID, LocalAsrCatalog.QUALCOMM_NPU_ID ->
                    LocalAsrEngines.createQualcomm(
                        context, runtime,
                        backend.ifBlank { LocalAsrCatalog.backendFor(modelId) }, threads
                    )
                LocalAsrCatalog.QUALCOMM_ID ->
                    LocalAsrEngines.createQualcomm(context, runtime, backend.ifBlank { "cpu" }, threads)
                LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
                    LocalAsrEngines.createParakeetPtBr30s(context, runtime, threads)
                else -> LocalAsrEngines.createTagarela(runtime, threads)
                }
            }

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle {
                LocalAsrEngines.refusalFor(modelId)?.let { error(it) }
                val chunkMs = when (modelId) {
                    LocalAsrCatalog.N320_ID -> 320
                    LocalAsrCatalog.N560_ID -> 560
                    else -> 1120
                }
                var lastPreview = ""
                val engine = LocalAsrEngines.createNemotron(
                    runtime, modelId, chunkMs, threads
                ) { stable, tail ->
                    lastPreview = listOf(stable, tail).filter { it.isNotBlank() }
                        .joinToString(" ")
                }
                val started = try { engine.start() } catch (error: Throwable) {
                    engine.close()
                    throw error
                }
                if (started.status == TranscriptionOutcome.Status.FAILURE) {
                    engine.close()
                    error(started.message)
                }
                return object : LocalAsrBenchmark.StreamingHandle {
                    override fun accept(pcm: ShortArray) = engine.acceptSamples(pcm)
                    override fun preview(): String = lastPreview
                    override fun burstsMs(): List<Double> = engine.burstsMs()
                    override fun peakDelayMs(): Double = engine.peakDelayMs()
                    override fun finish(): TranscriptionOutcome = engine.finish()
                    override fun close() = engine.close()
                }
            }
        }

    private fun sha256File(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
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
}
