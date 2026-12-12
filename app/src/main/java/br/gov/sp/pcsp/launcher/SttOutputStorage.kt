package br.gov.sp.pcsp.launcher

import java.io.File

/**
 * Storage policy shared by the local Whisper and remote STT tools.
 *
 * The public SIG directory is valid only when the app has the special
 * all-files access. Without it, scoped storage can report EPERM only when a
 * file is opened, even though the parent directories were created. The
 * app-specific directory remains writable in that case and can later be
 * exported through the Storage Access Framework.
 */
internal object SttOutputStorage {
    fun chooseRoot(
        publicRoot: File,
        appSpecificRoot: File,
        publicStorageAvailable: Boolean,
        packageName: String = "",
    ): File = if (publicStorageAvailable && !packageName.endsWith(".asracceptance")) publicRoot else appSpecificRoot

    /** Remove somente o log global aposentado, nas raízes históricas. Chamar fora da UI. */
    fun retireLegacyWhisperLog(publicStorage: File?, externalFiles: File?, internalFiles: File) {
        listOf(
            publicStorage to "SIG/Whisper/whisper_log.txt",
            externalFiles to "Whisper/whisper_log.txt",
            internalFiles to "Whisper/whisper_log.txt",
        ).forEach { (base, relativePath) ->
            if (base != null) runCatching {
                // Aceita aliases da raiz do Android, mas não segue redirecionamentos
                // abaixo dela nem remove uma pasta com o nome do arquivo aposentado.
                val candidate = File(base.canonicalFile, relativePath)
                if (candidate.isFile && candidate.canonicalFile == candidate) candidate.delete()
            }
        }
    }

    fun ensureDirectory(directory: File): Boolean {
        return runCatching {
            directory.isDirectory || (directory.mkdirs() && directory.isDirectory)
        }.getOrDefault(false)
    }
}
