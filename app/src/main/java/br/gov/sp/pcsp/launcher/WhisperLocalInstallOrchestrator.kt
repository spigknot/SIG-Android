package br.gov.sp.pcsp.launcher

/**
 * INT-4A §3.3 — **orquestrador único** da instalação de uma rota/modelo do
 * Whisper local.
 *
 * Percorre o `WhisperInstallPlan` já deduplicado (o pacote compartilhado entra
 * uma vez; o que já está íntegro não vai para `filesToDownload`) e chama o
 * instalador do tipo de cada pacote — nativos/Silero, ggml, ORT do modelo,
 * QAIRT, NPU do Turbo e NPU FP16/W8A16 dos menores. Para o usuário é uma ação
 * só, com um progresso só; o mesmo orquestrador pode retomar do meio porque o
 * plano é sempre recalculado dos fatos (o que terminou fica íntegro).
 *
 * Regras:
 * - cancela entre pacotes e repassa o cancelamento a quem aceita; o que já
 *   terminou fica instalado;
 * - falha de um pacote para a fila e devolve o motivo; os anteriores ficam;
 * - no fim, [verify] é chamado **de novo**: a rota só é dada como pronta se os
 *   fatos recolhidos depois de instalar disserem PRONTA.
 *
 * Sem Android, sem I/O, sem relógio: instaladores entram por parâmetro.
 */
class WhisperInstallOrchestrator(
    private val installers: Map<WhisperPackageKind, PackageInstaller>,
) {
    enum class Status { DONE, CANCELLED, FAILED }

    data class Result(
        val status: Status,
        val message: String,
        /** Ids de pacotes concluídos nesta execução (na ordem). */
        val completed: List<String>,
        /** Pacote em que a execução parou (falha/cancelamento), ou `null`. */
        val stoppedAt: String? = null,
    )

    /** Resultado de instalar um pacote; cancelamento é distinto de falha. */
    sealed class StepOutcome {
        data object Ok : StepOutcome()
        data object Cancelled : StepOutcome()
        data class Failed(val reason: String) : StepOutcome()
    }

    interface PackageInstaller {
        /**
         * Instala [pkg] (o pacote ainda falta) e devolve o desfecho. [progress]
         * recebe (0..100, rótulo legível); [cancel] deve ser consultado nos
         * pontos seguros.
         */
        fun install(
            pkg: WhisperInstallPackage,
            cancel: () -> Boolean,
            progress: (Int, String) -> Unit,
        ): StepOutcome
    }

    fun run(
        plan: WhisperInstallPlan,
        cancel: () -> Boolean = { false },
        progress: (String, Int) -> Unit = { _, _ -> },
        verify: () -> String? = { null },
    ): Result {
        if (!plan.compatible) {
            return Result(
                Status.FAILED,
                "rota incompatível: ${plan.reason.ifBlank { "aparelho não atende" }}",
                emptyList(),
                stoppedAt = null,
            )
        }
        val completed = ArrayList<String>()
        val todo = plan.filesToDownload
        if (todo.isEmpty()) {
            val why = verify()
            return if (why == null) {
                Result(Status.DONE, "tudo já estava íntegro; rota pronta", emptyList())
            } else {
                Result(Status.FAILED, why, emptyList(), stoppedAt = null)
            }
        }
        val total = todo.size
        for ((index, pkg) in todo.withIndex()) {
            if (cancel()) {
                return cancelled(completed, pkg, index, total)
            }
            val installer = installers[pkg.kind]
                ?: return Result(
                    Status.FAILED,
                    "não há instalador para ${pkg.label} (${pkg.kind.id})",
                    completed,
                    stoppedAt = pkg.id,
                )
            val entryLabel = "Pacote ${index + 1} de $total: ${pkg.label}"
            progress(entryLabel, percentBase(index, total))
            val outcome = try {
                installer.install(pkg, cancel) { pct, label ->
                    val local = pct.coerceIn(0, 100)
                    progress(
                        "$entryLabel — $label".trim(),
                        percentBase(index, total) + (100 / total) * local / 100,
                    )
                }
            } catch (t: Throwable) {
                StepOutcome.Failed("${t.javaClass.simpleName}: ${t.message ?: "falha inesperada"}")
            }
            when (outcome) {
                StepOutcome.Ok -> {
                    completed += pkg.id
                    progress("$entryLabel — concluído", percentBase(index + 1, total))
                }
                StepOutcome.Cancelled -> {
                    return Result(
                        Status.CANCELLED,
                        "cancelado durante o pacote ${index + 1} de $total (${pkg.label}); " +
                            "os ${completed.size} pacote(s) já terminados ficaram instalados",
                        completed,
                        stoppedAt = pkg.id,
                    )
                }
                is StepOutcome.Failed -> {
                    val why = outcome.reason.trim().ifBlank { "falha desconhecida" }
                    progress("$entryLabel — falhou", percentBase(index, total))
                    return Result(
                        Status.FAILED,
                        "falha ao instalar ${pkg.label}: $why",
                        completed,
                        stoppedAt = pkg.id,
                    )
                }
            }
            if (cancel()) {
                val next = todo.getOrNull(index + 1)
                return if (next != null) cancelled(completed, next, index + 1, total)
                else Result(
                    Status.CANCELLED,
                    "cancelado depois do último pacote; o que terminou ficou instalado",
                    completed,
                    stoppedAt = null,
                )
            }
        }
        if (cancel()) {
            return Result(
                Status.CANCELLED,
                "cancelado depois do último pacote; o que terminou ficou instalado",
                completed,
                stoppedAt = null,
            )
        }
        val why = verify()
        if (why != null) {
            return Result(Status.FAILED, why, completed, stoppedAt = null)
        }
        return Result(
            Status.DONE,
            "${completed.size} pacote(s) instalado(s); rota pronta",
            completed,
        )
    }

    private fun cancelled(
        completed: List<String>,
        pkg: WhisperInstallPackage,
        index: Int,
        total: Int,
    ): Result = Result(
        Status.CANCELLED,
        "cancelado antes do pacote ${index + 1} de $total (${pkg.label}); " +
            "os ${completed.size} pacote(s) já terminados ficaram instalados",
        completed,
        stoppedAt = pkg.id,
    )

    private fun percentBase(done: Int, total: Int): Int = if (total <= 0) 0 else 100 * done / total
}
