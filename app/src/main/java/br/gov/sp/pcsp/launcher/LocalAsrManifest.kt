package br.gov.sp.pcsp.launcher

import org.json.JSONObject

/** Manifesto remoto do ASR local (`manifest.json` do prefixo v1) verificado.
 *
 * Nada é confiado sem a âncora fixada no APK: o SHA-256 do manifesto e o
 * inventário embutido (`catalog-v1.json`) são conferidos antes de qualquer
 * download. Chaves hostis (raiz, `..`, backslash, query, drive) e duplicadas
 * são recusadas na leitura pura.
 */
class LocalAsrManifestException(message: String) : IllegalArgumentException(message)

object LocalAsrManifest {
    const val SCHEMA = "sig-android-asr-local/v1"

    /** Arquivo do inventário; `bytes` é sempre [Long] (encoder.data > 2 GiB). */
    data class FileEntry(
        val id: String,
        val key: String,
        val role: String,
        val bytes: Long,
        val sha256: String,
        val abi: String?,
        val soc: String?
    )

    /** Pacote instalável; `requires` pode citar dependência externa gerida
     *  à parte (ex.: `qairt-htp-v81`) ou runtime Sherpa por ABI. */
    data class PackageEntry(
        val id: String,
        val backend: String,
        val fileIds: List<String>,
        val requires: List<String>
    )

    data class BenchmarkEntry(val id: String, val key: String, val bytes: Long, val sha256: String)

    data class Manifest(
        val schema: String,
        val version: Int,
        val bucket: String,
        val prefix: String,
        val publicBase: String,
        val files: List<FileEntry>,
        val packages: List<PackageEntry>,
        val benchmark: BenchmarkEntry?,
        val attributions: List<String>
    ) {
        fun fileById(id: String): FileEntry? = files.firstOrNull { it.id == id }
        fun packageById(id: String): PackageEntry? = packages.firstOrNull { it.id == id }
    }

    /** Valida e converte o JSON; lança [LocalAsrManifestException] se adulterado. */
    fun parse(json: String, expectedSha256: String?): Manifest {
        if (expectedSha256 != null) {
            val actual = sha256Hex(json.toByteArray(Charsets.UTF_8))
            if (actual != expectedSha256.lowercase()) {
                throw LocalAsrManifestException("Manifesto remoto nao confere com a ancora do APK.")
            }
        }
        val root = try {
            JSONObject(json)
        } catch (error: Exception) {
            throw LocalAsrManifestException("Manifesto invalido: ${error.message}")
        }
        val schema = root.optString("schema")
        if (schema != SCHEMA) throw LocalAsrManifestException("Schema de manifesto desconhecido: $schema")
        val version = root.optInt("version", -1)
        if (version != 1) throw LocalAsrManifestException("Versao de manifesto nao suportada: $version")

        val filesArray = root.optJSONArray("files")
            ?: throw LocalAsrManifestException("Manifesto sem lista de arquivos.")
        val files = mutableListOf<FileEntry>()
        val seenKeys = mutableSetOf<String>()
        val seenIds = mutableSetOf<String>()
        for (index in 0 until filesArray.length()) {
            val item = filesArray.optJSONObject(index)
                ?: throw LocalAsrManifestException("Arquivo invalido no manifesto.")
            val key = item.optString("key")
            validateKey(key)
            if (!seenKeys.add(key)) throw LocalAsrManifestException("Chave duplicada no manifesto: $key")
            val id = item.optString("id").ifBlank { key }
            if (!seenIds.add(id)) throw LocalAsrManifestException("ID duplicado no manifesto: $id")
            val role = item.optString("role")
            if (role.isBlank()) throw LocalAsrManifestException("Papel faltante no manifesto: $key")
            val sha = item.optString("sha256")
            if (!sha.matches(Regex("[0-9a-f]{64}"))) {
                throw LocalAsrManifestException("SHA-256 invalido no manifesto: $key")
            }
            val bytes = item.optLong("bytes", -1L)
            if (bytes < 0L) throw LocalAsrManifestException("Tamanho invalido no manifesto: $key")
            files += FileEntry(
                id = id,
                key = key,
                role = role,
                bytes = bytes,
                sha256 = sha,
                abi = item.optString("abi").ifBlank { null },
                soc = item.optString("soc").ifBlank { null }
            )
        }

        val packagesArray = root.optJSONArray("packages")
            ?: throw LocalAsrManifestException("Manifesto sem lista de pacotes.")
        val fileIds = files.map { it.id }.toSet()
        val packages = mutableListOf<PackageEntry>()
        for (index in 0 until packagesArray.length()) {
            val item = packagesArray.optJSONObject(index)
                ?: throw LocalAsrManifestException("Pacote invalido no manifesto.")
            val pkgFiles = item.optJSONArray("fileIds")?.let { arr ->
                List(arr.length()) { arr.optString(it) }
            } ?: emptyList()
            for (fileId in pkgFiles) {
                if (fileId !in fileIds) {
                    throw LocalAsrManifestException("Pacote referencia arquivo ausente: $fileId")
                }
            }
            val requires = item.optJSONArray("requires")?.let { arr ->
                List(arr.length()) { arr.optString(it) }
            } ?: emptyList()
            packages += PackageEntry(
                id = item.optString("id"),
                backend = item.optString("backend"),
                fileIds = pkgFiles,
                requires = requires
            )
        }

        val benchmark = root.optJSONObject("benchmark")?.let { bench ->
            BenchmarkEntry(
                id = bench.optString("id"),
                key = bench.optString("key"),
                bytes = bench.optLong("bytes", -1L),
                sha256 = bench.optString("sha256")
            )
        }
        val attributions = root.optJSONArray("attributions")?.let { arr ->
            List(arr.length()) { index ->
                val item = arr.optJSONObject(index)
                item?.optString("id") ?: arr.optString(index)
            }
        } ?: emptyList()

        return Manifest(
            schema = schema,
            version = version,
            bucket = root.optString("bucket"),
            prefix = root.optString("prefix"),
            publicBase = root.optString("publicBase"),
            files = files,
            packages = packages,
            benchmark = benchmark,
            attributions = attributions
        )
    }

    /** Recusa raiz, `..`, backslash, drive, query e vazio. */
    fun validateKey(key: String) {
        if (key.isBlank()) throw LocalAsrManifestException("Chave vazia no manifesto.")
        if (key.startsWith("/") || key.contains('\\') || key.contains('?') ||
            key.contains('#') || key.split('/').any { it == ".." } ||
            (key.length > 1 && key[1] == ':' && key[0].isLetter())
        ) {
            throw LocalAsrManifestException("Chave hostil no manifesto: $key")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
