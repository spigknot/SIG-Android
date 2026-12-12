package br.gov.sp.pcsp.launcher

import java.net.URI

/** Politica pura de download do ASR local (§4): plano sem dupla contagem,
 *  decisoes de retomada HTTP e permissao de redirecionamento.
 *
 * Sem Android, sem HTTP: o chamador executa o plano. Bytes sempre em [Long];
 * arquivos compartilhados contam uma unica vez; arquivo valido nunca volta
 * a rede; divergencias de faixa sao rejeitadas, nunca anexadas.
 */
object LocalAsrDownloadPolicy {

    /** Estado conhecido de um arquivo local antes de montar o plano. */
    data class Existing(val bytesOnDisk: Long, val valid: Boolean)

    /** Plano de download: o que falta, quanto falta e o total deduplicado. */
    data class Plan(
        val filesToDownload: List<LocalAsrManifest.FileEntry>,
        val totalBytes: Long,
        val remainingBytes: Long,
        val validSkipped: List<LocalAsrManifest.FileEntry>
    ) {
        // A cópia baixada permanece enquanto o staging é montado. O backup é
        // um rename no mesmo volume, portanto seus bytes já estão ocupados.
        fun requiredBytes(installed: (LocalAsrManifest.FileEntry) -> Boolean = { false }): Long {
            val staging = (filesToDownload + validSkipped).filterNot(installed).sumOf { it.bytes }
            return Math.addExact(Math.addExact(remainingBytes, staging), totalBytes / 10)
        }
    }

    /** Decisao diante da resposta a uma retomada. */
    enum class ResumeDecision { APPEND, RESTART_TRUNCATE, COMPLETE, REJECT, FAIL }

    /**
     * Resolve pacotes + `requires` (runtime Sherpa somente na ABI do aparelho;
     * demais `requires` externos nao entram no plano de arquivos) e deduplica
     * por ID de arquivo, preservando a ordem do manifesto.
     */
    fun resolvedFiles(
        manifest: LocalAsrManifest.Manifest,
        packageIds: List<String>,
        abi: String
    ): List<LocalAsrManifest.FileEntry> {
        val ordered = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        fun visit(packageId: String) {
            if (!visited.add(packageId)) return
            val pkg = manifest.packageById(packageId) ?: return
            ordered += pkg.fileIds
            for (req in pkg.requires) {
                if (req.startsWith("sherpa-runtime-")) {
                    if (req == "sherpa-runtime-$abi") visit(req)
                } else if (manifest.packageById(req) != null) {
                    visit(req)
                }
                // Dependencia externa (ex.: qairt-htp-v81) e gerida pelo seu
                // proprio manager; nao vira arquivo deste plano.
            }
        }
        packageIds.forEach(::visit)
        val byId = manifest.files.associateBy { it.id }
        return ordered.mapNotNull { byId[it] }
    }

    /** Monta o plano a partir do estado local conhecido. */
    fun plan(
        manifest: LocalAsrManifest.Manifest,
        packageIds: List<String>,
        abi: String,
        existing: Map<String, Existing>
    ): Plan {
        val resolved = resolvedFiles(manifest, packageIds, abi)
        var total = 0L
        var remaining = 0L
        val toDownload = mutableListOf<LocalAsrManifest.FileEntry>()
        val skipped = mutableListOf<LocalAsrManifest.FileEntry>()
        for (file in resolved) {
            total += file.bytes
            val known = existing[file.id]
            if (known != null && known.valid && known.bytesOnDisk == file.bytes) {
                skipped += file
            } else {
                toDownload += file
                val have = known?.bytesOnDisk?.takeIf { it in 1 until file.bytes } ?: 0L
                remaining += (file.bytes - have)
            }
        }
        return Plan(toDownload, total, remaining, skipped)
    }

    /**
     * Decide a retomada: 200 trunca; 206 so anexa com inicio/total/fim
     * coerentes; 416 completa somente com o tamanho exato (o SHA-256 integral
     * e conferido pelo chamador antes de promover).
     */
    fun decideResume(
        httpCode: Int,
        rangeStart: Long?,
        rangeEnd: Long?,
        rangeTotal: Long?,
        haveBytes: Long,
        expectedTotal: Long
    ): ResumeDecision = when (httpCode) {
        200 -> ResumeDecision.RESTART_TRUNCATE
        206 -> {
            if (rangeStart == haveBytes && rangeTotal == expectedTotal &&
                rangeEnd != null && rangeEnd >= rangeStart && rangeEnd < expectedTotal
            ) {
                // Fim pode ser o ultimo byte ou um trecho parcial coerente.
                if (rangeEnd == expectedTotal - 1L || rangeEnd >= haveBytes) {
                    ResumeDecision.APPEND
                } else {
                    ResumeDecision.REJECT
                }
            } else {
                ResumeDecision.REJECT
            }
        }
        416 -> if (haveBytes == expectedTotal) {
            ResumeDecision.COMPLETE
        } else {
            ResumeDecision.RESTART_TRUNCATE
        }
        else -> ResumeDecision.FAIL
    }

    /** Redirecionamento so para a propria base publica (HTTPS, host e prefixo). */
    fun redirectAllowed(url: String, expectedHost: String, expectedPathPrefix: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals(expectedHost, ignoreCase = true)) return false
        val path = uri.path ?: return false
        return path.startsWith(expectedPathPrefix)
    }

    /** Espaco livre precisa cobrir o restante mais a margem (staging/backup). */
    fun spaceOk(freeBytes: Long, remainingBytes: Long, marginBytes: Long): Boolean =
        remainingBytes >= 0 && marginBytes >= 0 && freeBytes >= remainingBytes && freeBytes - remainingBytes >= marginBytes
}
