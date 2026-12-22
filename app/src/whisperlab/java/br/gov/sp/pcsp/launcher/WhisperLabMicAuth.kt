package br.gov.sp.pcsp.launcher

import java.io.File
import java.security.MessageDigest

/**
 * ASW7E2 §3.4 — autorização de USO ÚNICO do microfone real no laboratório.
 *
 * O script do PC (só depois do "JÁ" de Gustavo) escreve
 * `files/art-lab/mic-authorization.txt` no sandbox com o `run` da sessão.
 * A Activity do lab consome e APAGA o arquivo no início do cenário; sem
 * arquivo (ou com conteúdo de outro run) o cenário termina com
 * `mic_sem_autorizacao` e nenhuma captura de áudio é iniciada.
 */
object WhisperLabMicAuth {
    const val FILE_NAME: String = "mic-authorization.txt"

    fun file(rootDir: File): File = File(rootDir, FILE_NAME)

    /**
     * Lê e apaga a autorização. Devolve `true` somente se o arquivo existia,
     * correspondia ao [runId] e foi removido com sucesso.
     */
    fun consume(rootDir: File, runId: String): Boolean {
        val f = file(rootDir)
        if (!f.isFile) return false
        val text = runCatching { f.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        val deleted = runCatching { f.delete() }.getOrDefault(false)
        return deleted && !f.exists() && text.isNotEmpty() && text == runId.trim()
    }
}

/**
 * ASW7E2 §3.4 — um mesmo `run` não pode começar duas vezes no laboratório.
 *
 * Depois de uma queda do processo o Android pode recriar a Activity com o
 * mesmo intent; o marcador persistente faz o cenário registrar
 * `lab_cenario_repetido` e parar em vez de repetir a gravação/sessão.
 */
object WhisperLabRunClaim {
    private fun marker(rootDir: File, runId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(runId.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(File(rootDir, "started-runs"), "$digest.run")
    }

    /** `true` na primeira vez para este `run`; `false` se já foi iniciado. */
    fun claim(rootDir: File, runId: String): Boolean {
        val dir = File(rootDir, "started-runs")
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val file = marker(rootDir, runId)
        return runCatching { file.createNewFile() }.getOrDefault(false)
    }
}
