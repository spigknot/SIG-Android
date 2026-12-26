package br.gov.sp.pcsp.launcher

/**
 * R133/T02 (B5) — decisão PURA do diálogo de instalação do pacote NPU.
 *
 * Defeito apontado pela revisão (B5): a partir de `PROMOVENDO` o diálogo
 * continuava cancelável. O toque tardio (a) era ignorado e gravava "cancelado",
 * ou (b) transformava `REVERTIDO_FALHOU` em "cancelado" e escondia o caminho do
 * backup — justamente o dado que o operador precisa para recuperar o pacote
 * anterior.
 *
 * A decisão não depende de Android: recebe a FASE do instalador, se houve toque
 * do usuário e o desfecho real, e devolve o que a tela pode oferecer/gravar.
 * Regra única: **depois do ponto de commit não existe cancelamento**; o desfecho
 * real sempre prevalece sobre a intenção do usuário.
 */
object WhisperNpuDialogoPromocao {

    /** Fases do `WhisperNpuFloatInstalador.Fase` + os desfechos observáveis. */
    enum class Fase {
        BAIXANDO,
        EXTRAINDO,
        VERIFICANDO,
        PROMOVENDO,
        PRONTO,
        CANCELADO,
        REVERTIDO,
        REVERTIDO_FALHOU,
        FALHOU,
    }

    /**
     * O que a tela pode fazer nesta fase.
     *
     * [gravaCancelado] é o que a mensagem final pode dizer: `true` só quando o
     * cancelamento aconteceu **antes** do ponto de commit. [preservaDesfechoReal]
     * e [mostraBackup] impedem que uma intenção tardia apague `REVERTIDO_FALHOU`.
     */
    data class Decisao(
        val cancelavel: Boolean,
        val ofereceCancelar: Boolean,
        val rotuloNegativo: String?,
        val gravaCancelado: Boolean,
        val preservaDesfechoReal: Boolean,
        val mostraBackup: Boolean,
        val mensagem: String,
    ) {
        /** `true` quando o toque do usuário ainda tem efeito. */
        val toqueAceito: Boolean get() = cancelavel && ofereceCancelar
    }

    /** Fases a partir das quais a instalação é irreversível pelo usuário. */
    private val DEPOIS_DO_COMMIT = setOf(Fase.PROMOVENDO, Fase.PRONTO)

    /**
     * Decide o diálogo.
     *
     * [toqueDoUsuario] indica se houve toque em Cancelar; [desfecho] é o
     * resultado real já conhecido (quando houver). O desfecho vence a intenção.
     */
    fun decidir(fase: Fase, toqueDoUsuario: Boolean, desfecho: Fase? = null): Decisao {
        val efetiva = desfecho ?: fase
        // Desfecho real conhecido: nunca é reescrito por toque tardio.
        return when (efetiva) {
            Fase.REVERTIDO_FALHOU -> Decisao(
                cancelavel = false,
                ofereceCancelar = false,
                rotuloNegativo = "Fechar",
                gravaCancelado = false,
                preservaDesfechoReal = true,
                mostraBackup = true,
                mensagem = "Falhou depois de ativar e o anterior NAO voltou; o backup continua " +
                    "recuperavel no caminho informado. Nao e mais possivel cancelar.",
            )
            Fase.REVERTIDO -> Decisao(
                cancelavel = false,
                ofereceCancelar = false,
                rotuloNegativo = "Fechar",
                gravaCancelado = false,
                preservaDesfechoReal = true,
                mostraBackup = false,
                mensagem = "Falhou depois de ativar; o pacote anterior foi restaurado e verificado. " +
                    "Nao e mais possivel cancelar.",
            )
            Fase.CANCELADO -> Decisao(
                cancelavel = false,
                ofereceCancelar = false,
                rotuloNegativo = "Fechar",
                gravaCancelado = true,
                preservaDesfechoReal = true,
                mostraBackup = false,
                mensagem = "Cancelado antes do ponto de commit; nada foi promovido.",
            )
            Fase.PRONTO -> Decisao(
                cancelavel = false,
                ofereceCancelar = false,
                rotuloNegativo = "Fechar",
                gravaCancelado = false,
                preservaDesfechoReal = true,
                mostraBackup = false,
                mensagem = "Pacote ativo e verificado.",
            )
            Fase.FALHOU -> Decisao(
                cancelavel = false,
                ofereceCancelar = false,
                rotuloNegativo = "Fechar",
                gravaCancelado = false,
                preservaDesfechoReal = true,
                mostraBackup = false,
                mensagem = "Falha ao instalar o pacote.",
            )
            Fase.PROMOVENDO -> {
                val tardio = toqueDoUsuario
                Decisao(
                    cancelavel = false,
                    ofereceCancelar = false,
                    rotuloNegativo = "Fechar",
                    gravaCancelado = false,
                    preservaDesfechoReal = true,
                    mostraBackup = false,
                    mensagem = if (tardio) {
                        "Instalacao ja passou do ponto de commit: nao e mais possivel cancelar. " +
                            "Aguarde a verificacao final."
                    } else {
                        "Ativando o pacote: a partir daqui nao e mais possivel cancelar."
                    },
                )
            }
            Fase.BAIXANDO, Fase.EXTRAINDO, Fase.VERIFICANDO -> Decisao(
                cancelavel = true,
                ofereceCancelar = true,
                rotuloNegativo = "Cancelar",
                // Antes do ponto de commit o toque realmente cancela.
                gravaCancelado = toqueDoUsuario,
                preservaDesfechoReal = true,
                mostraBackup = false,
                mensagem = if (toqueDoUsuario) "Cancelado." else "Instalando o pacote.",
            )
        }
    }

    /** `true` quando a fase está depois do ponto de commit (sem volta). */
    fun depoisDoCommit(fase: Fase): Boolean = fase in DEPOIS_DO_COMMIT

    /**
     * Traduz a fase do INSTALADOR para a fase do diálogo.
     *
     * As duas listas existem separadas de propósito: o instalador é quem sabe o
     * que aconteceu; o diálogo só decide o que a tela pode oferecer/gravar.
     */
    fun de(fase: WhisperNpuFloatInstalador.Fase): Fase = when (fase) {
        WhisperNpuFloatInstalador.Fase.BAIXANDO -> Fase.BAIXANDO
        WhisperNpuFloatInstalador.Fase.EXTRAINDO -> Fase.EXTRAINDO
        WhisperNpuFloatInstalador.Fase.VERIFICANDO -> Fase.VERIFICANDO
        WhisperNpuFloatInstalador.Fase.PROMOVENDO -> Fase.PROMOVENDO
        WhisperNpuFloatInstalador.Fase.PRONTO -> Fase.PRONTO
    }

    /** A mensagem final pode dizer "cancelado"? */
    fun podeDizerCancelado(fase: Fase, toqueDoUsuario: Boolean, desfecho: Fase? = null): Boolean =
        decidir(fase, toqueDoUsuario, desfecho).gravaCancelado
}
