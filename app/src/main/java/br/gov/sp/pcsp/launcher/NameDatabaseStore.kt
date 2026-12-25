package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.Normalizer
import java.util.Locale

/** Banco local de nomes usado pelo assistente (load/add/remove/normalize).
 *
 * So persistencia em arquivo do app; nenhuma chamada de rede nem UI.
 */

object NameDatabaseStore {

    @Volatile
    private var cachedNames: Set<String>? = null

    @Volatile
    private var cachedLastModified = -1L

    @Synchronized
    fun ensureDefault(context: Context) {
        ensureDefaultAt(namesFile()) { context.assets.open(ASSET_NAME) }
    }

    /**
     * INT-4 §2.8 — instalação nova pode abrir sem permissão de gravar em
     * `SIG/Nomes` (o diretório nem existe). A falta de escrita nunca derruba o
     * app: devolve `false` e o arquivo é criado na próxima chamada em que a
     * gravação for possível. Nenhum texto do banco é perdido por isso.
     */
    internal fun ensureDefaultAt(file: File, openDefault: () -> java.io.InputStream): Boolean {
        if (file.exists()) return true
        return try {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
            val bytes = openDefault().use { it.readBytes() }
            file.writeBytes(bytes)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun load(context: Context): Set<String> {
        ensureDefault(context)
        val file = namesFile()
        if (!file.isFile) return emptySet()
        val lastModified = file.lastModified()
        cachedNames?.takeIf { cachedLastModified == lastModified }?.let { return it }
        val lines = try {
            file.readLines(Charsets.UTF_8)
        } catch (_: Throwable) {
            return cachedNames ?: emptySet()
        }
        return lines
            .asSequence()
            .flatMap { matchingKeys(it).asSequence() }
            .filter(String::isNotBlank)
            .toSet()
            .also {
                cachedNames = it
                cachedLastModified = lastModified
            }
    }

    fun namesFile(): File {
        return File(
            File(File(Environment.getExternalStorageDirectory(), "SIG"), "Nomes"),
            "nomes.txt"
        )
    }

    @Synchronized
    fun addName(context: Context, value: String): Boolean {
        val name = value.trim().uppercase(Locale.ROOT)
        if (name.isBlank() || name.any { it == '\n' || it == '\r' || it == '\t' }) return false
        ensureDefault(context)
        val file = namesFile()
        if (!file.isFile) return false
        val current = try {
            file.readLines(Charsets.UTF_8)
        } catch (_: Throwable) {
            return false
        }
        if (current.any { normalize(it) == normalize(name) }) return false
        return try {
            file.appendText(if (file.length() > 0L) "\n$name" else name, Charsets.UTF_8)
            cachedNames = null
            cachedLastModified = -1L
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Mantido de propósito (decisão do dono, 11/09/2026): par do addName; a UI atual não expõe remoção. Não remover em limpezas. */
    @Synchronized
    fun removeName(context: Context, value: String): Boolean {
        val target = normalize(value)
        if (target.isBlank()) return false
        ensureDefault(context)
        val file = namesFile()
        if (!file.isFile) return false
        var removed = false
        val remaining = try {
            file.readLines(Charsets.UTF_8).filter { line ->
                val matches = normalize(line) == target
                if (matches) removed = true
                !matches
            }
        } catch (_: Throwable) {
            return false
        }
        if (removed) {
            try {
                file.writeText(remaining.joinToString("\n").trimEnd() + "\n", Charsets.UTF_8)
                cachedNames = null
                cachedLastModified = -1L
            } catch (_: Throwable) {
                return false
            }
        }
        return removed
    }

    fun normalize(value: String): String {
        return Normalizer.normalize(value.trim().uppercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
            .replace(Regex("""[^\p{L}'’-]"""), "")
    }

    fun matchingKeys(value: String): Set<String> {
        val normalized = normalize(value)
        if (normalized.isBlank()) return emptySet()
        return linkedSetOf(normalized, phoneticKey(normalized))
    }

    private fun phoneticKey(normalized: String): String {
        return normalized
            .replace("PH", "F")
            .replace("TH", "T")
            .replace("Y", "I")
            .replace("W", "V")
            .replace(Regex("""^H"""), "")
            .replace("QU", "C")
            .replace("K", "C")
            .replace("Q", "C")
            .replace(Regex("""C(?=[EI])"""), "S")
            .replace(Regex("""G(?=[EI])"""), "J")
            .replace("Z", "S")
            .replace(Regex("""([A-Z])\1+"""), "$1")
    }

    private val COMBINING_MARKS = Regex("""\p{M}+""")
    private const val ASSET_NAME = "default_nomes.txt"
}
