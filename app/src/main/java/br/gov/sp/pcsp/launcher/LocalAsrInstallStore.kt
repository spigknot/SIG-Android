package br.gov.sp.pcsp.launcher

import java.io.File
import org.json.JSONObject

/** Estados observaveis por pacote do ASR local (§4.2). Baixar nao instala. */
enum class LocalAsrPackageState {
    ABSENT, PARTIAL, DOWNLOADING, DOWNLOADED_VERIFIED, INSTALLING,
    INSTALLED, INVALID_REPAIR, DELETING, INCOMPATIBLE
}

/** Persistencia dos estados por pacote em arquivos JSON atomicos (§4.4). */
class LocalAsrInstallStore(private val stateDir: File) {

    init {
        stateDir.mkdirs()
    }

    private fun fileFor(packageId: String): File =
        File(stateDir, sanitize(packageId) + ".json")

    /** Estado atual; pacote sem registro e ABSENT. */
    fun stateOf(packageId: String): LocalAsrPackageState {
        val file = fileFor(packageId)
        if (!file.exists()) return LocalAsrPackageState.ABSENT
        return runCatching {
            LocalAsrPackageState.valueOf(
                JSONObject(file.readText()).optString("state", "ABSENT")
            )
        }.getOrDefault(LocalAsrPackageState.ABSENT)
    }

    /** Gravacao atomica (temporario + rename) do estado do pacote. */
    fun save(
        packageId: String,
        state: LocalAsrPackageState,
        detail: String = ""
    ) {
        stateDir.mkdirs()
        val payload = JSONObject()
            .put("packageId", packageId)
            .put("state", state.name)
            .put("detail", detail)
            .put("updatedAtMillis", System.currentTimeMillis())
            .toString()
        val target = fileFor(packageId)
        val tmp = File(stateDir, sanitize(packageId) + ".json.tmp")
        tmp.writeText(payload)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /** Todos os estados registrados, por ID de pacote. */
    fun allStates(): Map<String, LocalAsrPackageState> {
        if (!stateDir.exists()) return emptyMap()
        val result = sortedMapOf<String, LocalAsrPackageState>()
        stateDir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".json") && !file.name.endsWith(".tmp.json")) {
                runCatching {
                    val json = JSONObject(file.readText())
                    val id = json.optString("packageId")
                    if (id.isNotBlank()) {
                        result[id] = LocalAsrPackageState.valueOf(
                            json.optString("state", "ABSENT")
                        )
                    }
                }
            }
        }
        return result
    }

    /** Remove o registro do pacote (estado volta a ABSENT). */
    fun clear(packageId: String) {
        fileFor(packageId).delete()
    }

    private fun sanitize(value: String): String =
        value.map { if (it.isLetterOrDigit() || it == '-' || it == '_' || it == '.') it else '_' }
            .joinToString("")
}
