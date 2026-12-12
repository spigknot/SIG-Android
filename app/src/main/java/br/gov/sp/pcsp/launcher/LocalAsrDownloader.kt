package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** Download HTTPS retomavel dos arquivos do ASR local (§4.3).
 *
 * `.part` + metadados (URL/SHA/tamanho/ETag forte) ao lado; retomada com
 * `Range`/`If-Range`; 206 so e anexado com faixa coerente; SHA-256 integral
 * confere antes de concluir; excesso nunca promove; cancelamento fecha a
 * chamada e preserva o progresso. No maximo [maxRetries] retentativas
 * transitorias com espera cancelavel.
 */
class LocalAsrDownloader(
    private val client: OkHttpClient,
    private val publicBase: String,
    private val sleeper: (Long) -> Unit = { millis -> Thread.sleep(millis) },
    private val maxRetries: Int = 2
) {
    enum class Status { COMPLETE, ALREADY_COMPLETE, CANCELLED, FAILED }

    data class Outcome(val status: Status, val bytesOnDisk: Long, val message: String = "")

    private data class Meta(val url: String, val sha256: String, val bytes: Long, val etag: String?)

    private class TransientDownloadException(cause: IOException) : IOException(cause)

    private val http: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val baseUri: URI = URI(publicBase.trimEnd('/') + "/")

    // Serializacao do writer por destino (R02-05): downloads do MESMO .part
    // nunca escrevem ao mesmo tempo — inclusive entre instancias (singleton
    // do Host ou chamadas diretas); destinos distintos seguem paralelos.
    private fun writerLockFor(destPart: File): Any {
        val key = runCatching { destPart.canonicalPath }.getOrDefault(destPart.absolutePath)
        return WRITER_STRIPES[(key.hashCode() and 63)]
    }

    /**
     * Baixa [file] para [destPart] (caminho `.part` do chamador), serializado
     * por destino. Arquivo completo com metadados verificados nao volta a rede.
     */
    fun download(
        file: LocalAsrManifest.FileEntry,
        destPart: File,
        cancel: () -> Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): Outcome = synchronized(writerLockFor(destPart)) {
        downloadInternal(file, destPart, cancel, onProgress)
    }

    private fun downloadInternal(
        file: LocalAsrManifest.FileEntry,
        destPart: File,
        cancel: () -> Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): Outcome {
        val url = publicBase.trimEnd('/') + "/" + file.key
        destPart.parentFile?.mkdirs()
        var meta = readMeta(destPart)
        if (meta != null && (meta.url != url || meta.sha256 != file.sha256 || meta.bytes != file.bytes)) {
            truncate(destPart)
            meta = null
        }
        if (meta != null && destPart.length() == file.bytes && sha256File(destPart) == file.sha256) {
            return Outcome(Status.ALREADY_COMPLETE, file.bytes)
        }
        if (destPart.length() > file.bytes) truncate(destPart)

        var attempt = 0
        var restartedAfter416 = false
        while (true) {
            if (cancel()) return Outcome(Status.CANCELLED, destPart.length())
            val outcome = try {
                attemptOnce(url, meta, file, destPart, cancel, onProgress, restartedAfter416)
            } catch (error: TransientDownloadException) {
                if (cancel()) return Outcome(Status.CANCELLED, destPart.length())
                if (attempt >= maxRetries) {
                    return Outcome(Status.FAILED, destPart.length(), "rede: ${error.cause?.message}")
                }
                attempt++
                if (!waitCancellable(150L * attempt, cancel)) {
                    return Outcome(Status.CANCELLED, destPart.length())
                }
                continue
            } catch (error: IOException) {
                if (cancel()) return Outcome(Status.CANCELLED, destPart.length())
                if (attempt >= maxRetries) {
                    return Outcome(Status.FAILED, destPart.length(), "rede: ${error.message}")
                }
                attempt++
                if (!waitCancellable(150L * attempt, cancel)) {
                    return Outcome(Status.CANCELLED, destPart.length())
                }
                continue
            }
            if (outcome.message == RETRY_MARKER) {
                if (outcome.bytesOnDisk == -2L) restartedAfter416 = true
                if (attempt >= maxRetries) {
                    return Outcome(Status.FAILED, destPart.length(), "retentativas esgotadas")
                }
                attempt++
                if (!waitCancellable(150L * attempt, cancel)) {
                    return Outcome(Status.CANCELLED, destPart.length())
                }
                continue
            }
            return outcome
        }
    }

    private fun attemptOnce(
        url: String,
        meta: Meta?,
        file: LocalAsrManifest.FileEntry,
        destPart: File,
        cancel: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        restartedAfter416: Boolean
    ): Outcome {
        val have = destPart.length()
        val callRef = AtomicReference<Call?>(null)
        // Cancelamento real (R02-05): um observador cancela a chamada OkHttp
        // assim que o token vira, mesmo com a leitura de rede bloqueada.
        val stopWatcher = AtomicBoolean(false)
        val watcher = Thread {
            while (!stopWatcher.get()) {
                if (cancel()) {
                    callRef.get()?.cancel()
                    break
                }
                try {
                    Thread.sleep(10)
                } catch (error: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "asr-download-cancel-watch"
            start()
        }
        fun stopWatcherNow() {
            stopWatcher.set(true)
            watcher.interrupt()
            runCatching { watcher.join(100) }
        }
        var requestUrl = url
        var response: Response? = null
        var redirects = 0
        try {
        while (true) {
            val builder = Request.Builder()
                .url(requestUrl)
                .header("Accept-Encoding", "identity")
                .get()
            if (have > 0L) {
                builder.header("Range", "bytes=$have-")
                meta?.etag?.let { builder.header("If-Range", it) }
            }
            val call = http.newCall(builder.build())
            callRef.set(call)
            val resp = call.execute()
            if (resp.code == 301 || resp.code == 302 || resp.code == 307 || resp.code == 308) {
                val location = resp.header("Location")
                resp.close()
                if (location == null) {
                    stopWatcherNow()
                    return Outcome(Status.FAILED, destPart.length(), "redirect sem Location")
                }
                if (redirects >= MAX_REDIRECTS ||
                    !LocalAsrDownloadPolicy.redirectAllowed(location, baseUri.host ?: "", baseUri.path)
                ) {
                    stopWatcherNow()
                    return Outcome(Status.FAILED, destPart.length(), "redirect recusado")
                }
                redirects++
                requestUrl = location
                continue
            }
            response = resp
            break
        }
        } catch (error: Exception) {
            stopWatcherNow()
            throw error
        }
        val resp = response ?: run {
            stopWatcherNow()
            return Outcome(Status.FAILED, destPart.length(), "sem resposta")
        }
        try {
        resp.use {
            val etag = it.header("ETag") ?: meta?.etag
            val range = parseContentRange(it.header("Content-Range"))
            val decision = LocalAsrDownloadPolicy.decideResume(
                httpCode = it.code,
                rangeStart = range?.first,
                rangeEnd = range?.second,
                rangeTotal = range?.third,
                haveBytes = have,
                expectedTotal = file.bytes
            )
            return when (decision) {
                LocalAsrDownloadPolicy.ResumeDecision.COMPLETE -> {
                    if (sha256File(destPart) == file.sha256) {
                        writeMeta(destPart, Meta(url, file.sha256, file.bytes, etag))
                        Outcome(Status.COMPLETE, file.bytes)
                    } else if (!restartedAfter416) {
                        truncate(destPart)
                        Outcome(Status.FAILED, -2L, RETRY_MARKER)
                    } else {
                        Outcome(Status.FAILED, destPart.length(), "416 sem integridade")
                    }
                }
                LocalAsrDownloadPolicy.ResumeDecision.REJECT ->
                    Outcome(Status.FAILED, destPart.length(), "Range divergente rejeitado")
                LocalAsrDownloadPolicy.ResumeDecision.FAIL -> {
                    if (it.code in 500..599) {
                        Outcome(Status.FAILED, -1L, RETRY_MARKER)
                    } else {
                        Outcome(Status.FAILED, destPart.length(), "HTTP ${it.code}")
                    }
                }
                LocalAsrDownloadPolicy.ResumeDecision.APPEND -> {
                    val body = it.body ?: return Outcome(Status.FAILED, destPart.length(), "resposta sem corpo")
                    streamBody(body, have, false, file, destPart, cancel, onProgress, callRef, url, etag)
                }
                LocalAsrDownloadPolicy.ResumeDecision.RESTART_TRUNCATE -> {
                    val body = it.body ?: return Outcome(Status.FAILED, destPart.length(), "resposta sem corpo")
                    streamBody(body, 0L, true, file, destPart, cancel, onProgress, callRef, url, etag)
                }
            }
        }
        } finally {
            stopWatcherNow()
        }
    }

    private fun streamBody(
        body: okhttp3.ResponseBody,
        appendAt: Long,
        truncateFirst: Boolean,
        file: LocalAsrManifest.FileEntry,
        destPart: File,
        cancel: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        callRef: AtomicReference<Call?>,
        url: String,
        etag: String?
    ): Outcome {
        if (truncateFirst) truncate(destPart)
        var written = appendAt
        try {
            RandomAccessFile(destPart, "rw").use { raf ->
                raf.seek(appendAt)
                body.source().use { source ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancel()) {
                            callRef.get()?.cancel()
                            return Outcome(Status.CANCELLED, written)
                        }
                        val read = source.read(buffer)
                        if (read == -1) break
                        if (written + read > file.bytes) {
                            raf.setLength(appendAt)
                            return Outcome(Status.FAILED, appendAt, "excesso de bytes")
                        }
                        raf.write(buffer, 0, read)
                        written += read
                        onProgress(written, file.bytes)
                    }
                }
            }
        } catch (error: IOException) {
            if (cancel()) return Outcome(Status.CANCELLED, written)
            throw TransientDownloadException(error)
        }
        if (written < file.bytes) throw TransientDownloadException(IOException("EOF curto"))
        return if (sha256File(destPart) == file.sha256) {
            writeMeta(destPart, Meta(url, file.sha256, file.bytes, etag))
            Outcome(Status.COMPLETE, written)
        } else {
            Outcome(Status.FAILED, written, "SHA-256 diverge")
        }
    }

    private fun waitCancellable(millis: Long, cancel: () -> Boolean): Boolean {
        var remaining = millis
        while (remaining > 0L) {
            if (cancel()) return false
            val slice = minOf(10L, remaining)
            sleeper(slice)
            remaining -= slice
        }
        return !cancel()
    }

    private fun parseContentRange(header: String?): Triple<Long, Long, Long>? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").find(header) ?: return null
        val totalText = match.groupValues[3]
        if (totalText == "*") return null
        return Triple(
            match.groupValues[1].toLongOrNull() ?: return null,
            match.groupValues[2].toLongOrNull() ?: return null,
            totalText.toLongOrNull() ?: return null
        )
    }

    private fun truncate(file: File) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(0L) }
    }

    private fun metaFile(destPart: File) = File(destPart.path + ".meta.json")

    private fun readMeta(destPart: File): Meta? {
        val meta = metaFile(destPart)
        if (!meta.exists()) return null
        return runCatching {
            val json = JSONObject(meta.readText())
            Meta(
                url = json.optString("url"),
                sha256 = json.optString("sha256"),
                bytes = json.optLong("bytes", -1L),
                etag = json.optString("etag").ifBlank { null }
            )
        }.getOrNull()
    }

    private fun writeMeta(destPart: File, meta: Meta) {
        val json = JSONObject()
            .put("url", meta.url)
            .put("sha256", meta.sha256)
            .put("bytes", meta.bytes)
        if (meta.etag != null) json.put("etag", meta.etag)
        // Atomica (R02-05): temporario no mesmo diretorio + rename; crash no
        // meio nunca deixa a meta truncada (leitura cairia para o caminho 416).
        val target = metaFile(destPart)
        val tmp = File(target.path + ".tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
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

    private companion object {
        const val MAX_REDIRECTS = 5
        const val RETRY_MARKER = "__retry__"
        val WRITER_STRIPES = Array(64) { Any() }
    }
}
