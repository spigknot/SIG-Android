package br.gov.sp.pcsp.launcher

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Fixture exclusiva dos testes de aceite do ASR local (androidTest).
 *
 * Localiza a amostra `bench_10s.wav` provisionada para o aparelho e confere
 * bytes + SHA-256 contra o manifesto fixado no APK. Ausência ou hash
 * divergente FALHA o teste com o roteiro de provisionamento — nada é pulado.
 */
object LocalAsrSmokeFixture {
    const val FIXTURE_NAME = "bench_10s.wav"
    const val FIXTURE_DIR_NAME = "asr-fixtures"

    /** Caminhos procurados, em ordem: files externo, cache externo, cache do host. */
    fun candidates(context: Context): List<File> {
        val external = context.getExternalFilesDir(null)?.let { File(it, FIXTURE_DIR_NAME) }
        val cacheExternal = context.getExternalCacheDir()?.let { File(it, FIXTURE_DIR_NAME) }
        val internalCache = LocalAsrHost.benchmarkAudioFile(context)
        return listOfNotNull(
            external?.let { File(it, FIXTURE_NAME) },
            cacheExternal?.let { File(it, FIXTURE_NAME) },
            internalCache
        )
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Exige a fixture íntegra do manifesto; falha com o roteiro completo
     * quando ausente ou com hash divergente.
     */
    fun requireFixture(context: Context, manifest: LocalAsrManifest.Manifest): File {
        val bench = manifest.benchmark
            ?: throw AssertionError("Manifesto sem benchmark: catalogo v1 invalido para o smoke")
        val found = candidates(context).firstOrNull { it.isFile }
            ?: throw AssertionError(
                "Fixture ausente: $FIXTURE_NAME nao encontrado. Provisionar com:\n" +
                    "  adb push bench_10s.wav /sdcard/Android/data/${context.packageName}/files/$FIXTURE_DIR_NAME/$FIXTURE_NAME\n" +
                    "ou baixar a amostra pela tela de modelos (Qual modelo usar?)."
            )
        if (found.length() != bench.bytes) {
            throw AssertionError(
                "Fixture com bytes divergentes: esperado=${bench.bytes} real=${found.length()} " +
                    "arquivo=${found.absolutePath}"
            )
        }
        val actualSha = sha256(found)
        if (actualSha != bench.sha256) {
            throw AssertionError(
                "Fixture com SHA-256 divergente: esperado=${bench.sha256} real=$actualSha " +
                    "arquivo=${found.absolutePath}"
            )
        }
        // R03: a amostra baixada pelo app vive no cache interno (no_backup),
        // fora das raízes do FileProvider (share_paths.xml). Consumidores que
        // compartilham a fixture por URI (lote via ACTION_SEND) recebem uma
        // cópia hash-conferida no external-files/asr-fixtures — mesmos bytes
        // baixados pelo app, sem injeção de pesos nem bypass de download.
        val externalRoot = context.getExternalFilesDir(null)?.absolutePath ?: return found
        if (found.absolutePath.startsWith(externalRoot)) return found
        val externalDir = File(context.getExternalFilesDir(null), FIXTURE_DIR_NAME)
        externalDir.mkdirs()
        val copy = File(externalDir, FIXTURE_NAME)
        found.copyTo(copy, overwrite = true)
        val copySha = sha256(copy)
        if (copy.length() != bench.bytes || copySha != bench.sha256) {
            throw AssertionError("Cópia da fixture divergente: $copy")
        }
        return copy
    }
}
