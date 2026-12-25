package br.gov.sp.pcsp.launcher

import okhttp3.OkHttpClient
import java.io.File
import java.security.MessageDigest

/**
 * INT-4 §4.3 — download de um arquivo **ggml** do `whisper.cpp` com
 * cancelamento, retomada e SHA-256 conferido antes de ativar.
 *
 * É a extração do download antigo da página do Whisper (que não conferia
 * SHA-256 nem permitia cancelar) para uma classe própria, apoiada no
 * [LocalAsrDownloader] já retomável do ASR local. O arquivo só aparece no nome
 * final (o que o `whisper.cpp` e a página antiga enxergam) depois de o `.part`
 * ter o tamanho exato e o SHA-256 esperado; um `.part` cancelado fica no lugar
 * e a próxima chamada continua de onde parou. Sem Android: recebe o diretório
 * e o cliente HTTP pelo chamador.
 */
class WhisperGgmlDownload(
    client: OkHttpClient,
    private val directory: File,
    baseUrl: String = BASE_URL,
) {
    private val downloader = LocalAsrDownloader(client, baseUrl)

    data class Outcome(
        val status: LocalAsrDownloader.Status,
        val file: File?,
        val bytes: Long,
        val message: String = "",
    ) {
        val ok: Boolean get() = status == LocalAsrDownloader.Status.COMPLETE ||
            status == LocalAsrDownloader.Status.ALREADY_COMPLETE
    }

    fun finalFile(model: WhisperLocalModel): File = File(directory, model.ggmlFileName)

    fun partFile(model: WhisperLocalModel): File = File(directory, model.ggmlFileName + ".part")

    fun entry(model: WhisperLocalModel): LocalAsrManifest.FileEntry = LocalAsrManifest.FileEntry(
        id = "ggml:${model.key}",
        key = model.ggmlFileName,
        role = "whisper-ggml",
        bytes = model.ggmlBytes,
        sha256 = model.ggmlSha256,
        abi = null,
        soc = null,
    )

    /** Baixa (ou retoma) e só então promove o `.part` para o nome final. */
    fun download(
        model: WhisperLocalModel,
        cancel: () -> Boolean = { false },
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Outcome = downloadVerified(
        entry = entry(model),
        finalFile = finalFile(model),
        cancel = cancel,
        onProgress = onProgress,
    )

    /**
     * Núcleo testável: baixa [entry] para `<final>.part`, confere tamanho e
     * SHA-256 e promove para [finalFile]. Se [finalFile] já existe e confere,
     * não vai à rede; se existe e não confere, é descartado e baixado de novo.
     */
    internal fun downloadVerified(
        entry: LocalAsrManifest.FileEntry,
        finalFile: File,
        cancel: () -> Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Outcome {
        finalFile.parentFile?.mkdirs()
        val part = File(finalFile.path + ".part")
        if (finalFile.isFile) {
            if (finalFile.length() == entry.bytes && sha256Hex(finalFile) == entry.sha256) {
                part.delete()
                return Outcome(LocalAsrDownloader.Status.ALREADY_COMPLETE, finalFile, entry.bytes)
            }
            finalFile.delete()
        }
        val result = downloader.download(entry, part, cancel, onProgress)
        if (result.status != LocalAsrDownloader.Status.COMPLETE &&
            result.status != LocalAsrDownloader.Status.ALREADY_COMPLETE
        ) {
            if (result.status == LocalAsrDownloader.Status.FAILED &&
                result.message.contains("SHA-256", ignoreCase = true)
            ) {
                // Arquivo corrompido não fica no .part: tentar de novo recomeça
                // do zero, sem arrastar o mesmo conteúdo inválido.
                part.delete()
            }
            return Outcome(result.status, null, result.bytesOnDisk, result.message)
        }
        // Defesa em profundidade: o downloader já confere, mas a promoção só
        // acontece com tamanho e SHA-256 corretos (rota nunca pronta sem estar).
        if (part.length() != entry.bytes) {
            part.delete()
            return Outcome(
                LocalAsrDownloader.Status.FAILED, null, 0L,
                "arquivo corrompido: tamanho ${part.length()} != ${entry.bytes}",
            )
        }
        val actual = sha256Hex(part)
        if (actual != entry.sha256) {
            part.delete()
            return Outcome(
                LocalAsrDownloader.Status.FAILED, null, 0L,
                "arquivo corrompido: SHA-256 diverge",
            )
        }
        if (finalFile.exists()) finalFile.delete()
        if (!part.renameTo(finalFile)) {
            return Outcome(
                LocalAsrDownloader.Status.FAILED, null, part.length(),
                "não consegui ativar o arquivo baixado",
            )
        }
        File(part.path + ".meta.json").delete()
        return Outcome(LocalAsrDownloader.Status.COMPLETE, finalFile, entry.bytes)
    }

    /** Confere o SHA-256 do arquivo final (leitura completa, sob demanda). */
    fun verify(model: WhisperLocalModel): Boolean = sha256Hex(finalFile(model)) == model.ggmlSha256

    companion object {
        /** Onde o `whisper.cpp` e a página antiga procuram os ggml (R2). */
        const val BASE_URL: String = "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/models/whisper"

        fun sha256Hex(file: File): String {
            if (!file.isFile) return ""
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * INT-4 §4.3 — motivos claros para as falhas de instalação (espaço, rede,
 * arquivo corrompido, cancelamento), sempre dizendo o que aconteceu e que
 * tentar de novo funciona. Seam puro para a tela e os testes.
 */
object WhisperInstallFailure {
    fun spaceReason(requiredBytes: Long, freeBytes: Long): String? {
        if (freeBytes >= requiredBytes) return null
        return "Espaço insuficiente: faltam ${DownloadSizeFormat.legivel(requiredBytes - freeBytes)} " +
            "(necessário ${DownloadSizeFormat.legivel(requiredBytes)}, livre ${DownloadSizeFormat.legivel(freeBytes)}). " +
            "Libere espaço e tente de novo."
    }

    fun downloadReason(message: String): String {
        val text = message.trim()
        return when {
            text.contains("SHA-256", ignoreCase = true) ||
                text.contains("corrompido", ignoreCase = true) ->
                "Arquivo corrompido ($text). Tente de novo; o download recomeça do zero."
            text.startsWith("rede", ignoreCase = true) ||
                text.contains("EOF", ignoreCase = true) ||
                text.contains("timeout", ignoreCase = true) ->
                "Falha de rede ($text). Tentar de novo continua do ponto em que parou."
            text.contains("espaço", ignoreCase = true) || text.contains("espaco", ignoreCase = true) ->
                "Espaço insuficiente ($text). Libere espaço e tente de novo."
            else -> "Falha no download: $text. Tente de novo."
        }
    }
}
