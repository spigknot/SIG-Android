package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveDecodeTelemetry
import java.io.File

/**
 * Produtor COMUM de transcrição ORT (ORT1-M4, adendo6 §5).
 *
 * É a peça que faltava: até aqui o pacote validado, o cache com lease e o
 * transcriber existiam como peças soltas e o runner do laboratório fazia a
 * própria montagem. Este produtor é o único caminho:
 *
 * 1. recebe o pacote **já validado** ([WhisperOrtPackageInstaller.Validated]) e
 *    deriva a chave do cache dele (identidade + versão imutável + config +
 *    runtime + threads);
 * 2. `acquire` no [WhisperOrtSessionCache] — hit reutiliza as três sessões,
 *    miss abre e mede o custo;
 * 3. toma o **compute exclusivo** com `tryBeginCompute`: se outro job está
 *    computando na mesma sessão, devolve [Outcome.BUSY] em vez de rodar dois
 *    estados sobre o mesmo hidden/KV;
 * 4. transcreve com o `WhisperOrtTranscriber` (modo temporal ou textual conforme
 *    a política congelada no request);
 * 5. encerra o compute e libera o lease **no finally**, sem fechar a sessão (ela
 *    fica para o próximo job).
 *
 * Seam sem Android: depende só de `java.io` e das classes puras do motor.
 */
class WhisperOrtTranscriptionProducer(
    private val cache: WhisperOrtSessionCache,
    private val tokenizer: WhisperOrtTokenizer,
    private val runtimeVersion: String = DEFAULT_RUNTIME,
    private val clock: () -> Long = { System.nanoTime() },
    /** Chamado quando a rota HTP falhou: (motivo, identidade NPU do pedido). */
    private val aoFalharHtp: (String, String, WhisperNpuFalha.Fase) -> Unit = { _, _, _ -> },
    /** Chamado quando uma transcrição INTEIRA terminou na rota HTP. */
    private val aoSucessoHtp: (String) -> Unit = { },
) {

    /**
     * Pedido congelado na admissão.
     *
     * [jobId]/[attempt] viajam no resultado: um ACK não pode ser confundido com o
     * de outra tentativa.
     */
    data class Request(
        val jobId: String,
        val attempt: Long,
        val pcm: FloatArray,
        val policy: WhisperOrtGenerationPolicy,
        val threads: Int = WhisperOrtSession.DEFAULT_THREADS,
        val isCancelled: () -> Boolean = { false },
        /** R02/Frente B — parcial intra-decode do gerador (throttle ~200 ms).
         * `null` = sem streaming (arquivo e callers legados, sem custo extra). */
        val onPartialText: ((String) -> Unit)? = null,
        /** INT-2C §2.8 — progresso percentual (0..100) do áudio processado. */
        val onProgress: ((Int) -> Unit)? = null,
        /** Rota pedida na admissão (`htp`/`cpu`) — a fábrica do cache decide o backend. */
        val rota: String = WhisperOrtHtpAdmissao.ROTA_CPU,
        /**
         * R130/T02 — identidade do artefato **NPU** (modelo|SoC|versão|SHA).
         *
         * Separada da identidade do pacote ORT (tokenizer/vocab/config e arquivos
         * da CPU): a sessão em cache é do artefato NPU que rodou, e a memória de
         * falhas é por identidade — não por processo nem por versão solta.
         */
        val identidadeNpu: String = "",
        /**
         * R133/T02 (B1) — snapshot do pacote NPU congelado na admissão.
         *
         * Vai para a chave do cache e é o que a fábrica abre. Sem ele a abertura
         * cairia em `dirAtivo`, que muda de versão entre a admissão e a sessão.
         */
        val snapshotNpu: WhisperNpuSnapshot.Verificado? = null,
        /**
         * ASW5F §2 — `true` apenas no pedido do caminho AO VIVO: liga o teto
         * de tokens por duração e o detector de repetição no laço do decoder.
         * O modo arquivo mantém o default (`false`) sem mudança.
         */
        val aoVivo: Boolean = false,
        /**
         * INT-2B §2.7 — o produto não troca de rota em silêncio. `false`
         * devolve [Outcome.Failed] (origem HTP) em vez de refazer o pedido na
         * CPU; `true` preserva o comportamento da página antiga/bancada.
         */
        val permitirReplayCpuPorFalhaHtp: Boolean = true,
        /**
         * INT-2B §2.7 — pacote trocado durante o uso (`Replanejado`) é recusado
         * com motivo no produto; `true` preserva o replay antigo na CPU.
         */
        val permitirReplayCpuPorReplanejado: Boolean = true,
    )

    /** Desfecho do produtor. Nenhum valor implica sucesso por omissão. */
    sealed class Outcome {
        /** Transcrição concluída (parcial ou integral, conforme [transcript]). */
        data class Done(
            val transcript: WhisperOrtTranscript,
            val cacheHit: Boolean,
            val sessionOpenedMillis: Long,
            val jobId: String,
            val attempt: Long,
            /** Rota que REALMENTE produziu o texto (`htp`/`cpu`). */
            val rotaEfetiva: String = WhisperOrtHtpAdmissao.ROTA_CPU,
            /**
             * R130/T02 — quando o texto veio de um **replay na CPU** depois de
             * limite de cache, o motivo (`limite:<posicao>`). `null` no percurso
             * normal; o recibo usa isto para não chamar o replay de NPU.
             */
            val replay: String? = null,
            /** Identidade NPU do pedido (vazia na CPU pura). */
            val identidadeNpu: String = "",
            /** ASW5E §2.1 — contadores/tempos da janela (fila e inferência separadas). */
            val telemetria: LiveDecodeTelemetry? = null,
        ) : Outcome()

        /**
         * R130/T02 — o cache self encheu (posição 199) e o modelo não oferece
         * `NPU→CPU`. **Não** é falha de HTP: a transcrição é preservada pelo
         * replay na CPU, que tem recibo próprio.
         */
        data class Capacidade(
            val jobId: String,
            val attempt: Long,
            val motivo: String,
            val identidadeNpu: String = "",
        ) : Outcome()

        /** Sessão ocupada por outro compute: recusa-se a rodar em paralelo. */
        data class Busy(val jobId: String, val attempt: Long, val reason: String) : Outcome()

        /**
         * R132/T02 — a rota recusou **tipadamente** a identidade congelada (ex.:
         * a geração do diretório mudou entre a admissão e a abertura). Não é
         * falha de pacote nem de runtime: o pedido é replanejado para a CPU pela
         * mesma porta do replay de capacidade, e o contador da identidade não é
         * tocado.
         */
        data class Replanejado(
            val jobId: String,
            val attempt: Long,
            val motivo: String,
            val identidadeNpu: String = "",
        ) : Outcome()

        /**
         * Cancelamento conhecido antes/durante a carga.
         *
         * Distinto de [Failed]: cancelar não é defeito, e o consumidor precisa
         * dele para emitir terminal próprio sem marcar erro.
         */
        data class Cancelled(val jobId: String, val attempt: Long, val zeroOpen: Boolean) : Outcome()

        /** Falha de pacote/sessão antes de qualquer token. */
        data class Failed(
            val jobId: String,
            val attempt: Long,
            val error: String,
            /** `true` quando a causa é da ROTA HTP (então cabe a CPU). */
            val origemHtp: Boolean = false,
            /**
             * R133/T02 (B4) — FASE da falha, para o contador escolher a chave
             * certa: carregar o runtime vai para `falhas:runtime`; abrir/rodar o
             * grafo é do PACOTE. Derivada do TIPO do erro na origem, nunca do
             * texto da mensagem.
             */
            val fase: WhisperNpuFalha.Fase = WhisperNpuFalha.Fase.ABRIR_GRAFO,
        ) : Outcome()
    }

    /**
     * Executa a transcrição de um pedido.
     *
     * Rota HTP (R100 §2.4): qualquer falha da metade HTP — abrir, criar a sessão
     * ou rodar — devolve [Outcome.Failed] com `origemHtp`, e o pedido é
     * transcrito de novo **na CPU, do início**. Nunca lança por falha de motor:
     * o lease é sempre liberado e o compute sempre encerrado.
     */
    fun transcribe(pacote: WhisperOrtPackageInstaller.Validated, request: Request): Outcome {
        // Preflight: cancelamento já conhecido não abre sessão (nem paga load).
        if (request.isCancelled()) {
            return Outcome.Cancelled(request.jobId, request.attempt, zeroOpen = true)
        }
        if (!WhisperOrtHtpAdmissao.isHtp(request.rota)) {
            return executar(pacote, request, WhisperOrtHtpAdmissao.ROTA_CPU)
        }
        val primeira = executar(pacote, request, request.rota)
        // R130/T02 — limite de cache: o modelo não tem rota NPU→CPU, mas a
        // transcrição NÃO pode ser perdida nem truncada. O MESMO pedido é refeito
        // do zero na CPU (chave de CPU distinta), SEM desligar a NPU e SEM contar
        // falha HTP — é capacidade esperada do contrato, não defeito de pacote.
        if (primeira is Outcome.Capacidade) {
            if (request.isCancelled()) {
                return Outcome.Cancelled(request.jobId, request.attempt, zeroOpen = false)
            }
            val replay = executar(pacote, request, WhisperOrtHtpAdmissao.ROTA_CPU)
            return when (replay) {
                is Outcome.Done -> replay.copy(
                    rotaEfetiva = WhisperOrtHtpAdmissao.ROTA_CPU,
                    replay = primeira.motivo,
                    // O texto veio da CPU: identidade NPU vazia, como em qualquer
                    // execução de CPU — o recibo não apresenta replay como NPU.
                    identidadeNpu = "",
                )
                else -> replay
            }
        }
        // R132/T02 — recusa TIPADA da identidade congelada: o pedido é replanejado
        // para a CPU do início, sem contar falha e sem desligar a NPU. Nunca se
        // abre o artefato novo sob a chave verificada do antigo.
        if (primeira is Outcome.Replanejado) {
            // INT-2B §2.7 — produto recusa o pacote trocado com motivo; o
            // replay antigo na CPU fica só para página antiga/bancada.
            if (!request.permitirReplayCpuPorReplanejado) return primeira
            if (request.isCancelled()) {
                return Outcome.Cancelled(request.jobId, request.attempt, zeroOpen = false)
            }
            val replay = executar(pacote, request, WhisperOrtHtpAdmissao.ROTA_CPU)
            return when (replay) {
                is Outcome.Done -> replay.copy(
                    rotaEfetiva = WhisperOrtHtpAdmissao.ROTA_CPU,
                    replay = primeira.motivo,
                    identidadeNpu = "",
                )
                else -> replay
            }
        }
        if (primeira !is Outcome.Failed || !primeira.origemHtp) return primeira
        // Fallback do MESMO pedido por FALHA DE HTP: o lease HTP já saiu no
        // finally de `executar`; desliga a rota (contando a falha da IDENTIDADE
        // deste pedido) e reabre na CPU.
        aoFalharHtp(primeira.error, request.identidadeNpu, primeira.fase)
        // INT-2B §2.7 — no produto a falha da NPU NÃO vira CPU em silêncio.
        if (!request.permitirReplayCpuPorFalhaHtp) return primeira
        if (request.isCancelled()) {
            return Outcome.Cancelled(request.jobId, request.attempt, zeroOpen = false)
        }
        return executar(pacote, request, WhisperOrtHtpAdmissao.ROTA_CPU)
    }

    /** Uma passada completa do pedido em UMA rota. */
    private fun executar(
        pacote: WhisperOrtPackageInstaller.Validated,
        request: Request,
        rota: String,
    ): Outcome {
        val inicioFila = clock()
        val chave = WhisperOrtSessionCache.keyFor(
            identity = pacote.identity,
            packageVersion = pacote.versionKey,
            runtime = runtimeVersion,
            config = request.policy.config,
            threads = request.threads,
            rota = rota,
            npu = if (WhisperOrtHtpAdmissao.isHtp(rota)) request.identidadeNpu else "",
        )
        // Aquisição ATÔMICA vinculada ao pacote: a chave usa o runtime e a config
        // EFETIVOS deste pedido, e a causa da recusa viaja no retorno — sem ler
        // global fora da operação protegida (havia corrida entre `acquire` e a
        // leitura de `lastRefusal`).
        val lease = try {
            when (val aq = cache.adquirir(
                pacote,
                threads = request.threads,
                runtime = runtimeVersion,
                config = request.policy.config,
                rota = rota,
                npu = if (WhisperOrtHtpAdmissao.isHtp(rota)) request.identidadeNpu else "",
                // R133/T02 (B1) — a chave leva o snapshot congelado na admissão.
                snapshot = request.snapshotNpu,
            )) {
                is WhisperOrtSessionCache.Aquisicao.Ok -> aq.lease
                is WhisperOrtSessionCache.Aquisicao.Recusada ->
                    if (recusaDeIdentidade(aq.motivo)) {
                        // R132/T02 — identidade recusada: TIPADO, sem falha HTP. O
                        // chamador refaz o MESMO pedido na CPU (rota diferente) e o
                        // contador da identidade não é tocado.
                        return Outcome.Replanejado(
                            request.jobId,
                            request.attempt,
                            aq.motivo,
                            identidadeNpu = request.identidadeNpu,
                        )
                    } else {
                        return Outcome.Failed(
                            request.jobId,
                            request.attempt,
                            "abertura de sessão recusada: " + aq.motivo,
                            origemHtp = WhisperOrtHtpAdmissao.isHtp(rota),
                            // R133/T02 (B4) — escopo pelo TIPO (runtime x grafo).
                            fase = if (aq.runtime) WhisperNpuFalha.Fase.CARREGAR_RUNTIME
                            else WhisperNpuFalha.Fase.ABRIR_GRAFO,
                        )
                    }
            }
        } catch (failure: Throwable) {
            return Outcome.Failed(
                request.jobId,
                request.attempt,
                "acquire lançou: ${failure.javaClass.simpleName}: ${failure.message}",
                origemHtp = WhisperOrtHtpAdmissao.isHtp(rota),
                fase = faseDoThrowable(failure),
            )
        }
        // Fato da PRÓPRIA tentativa: não depende mais do contador global, que
        // misturava jobs concorrentes.
        val hit = lease.hit
        val openMillis = lease.openMillis
        try {
            if (!cache.tryBeginCompute(lease)) {
                return Outcome.Busy(request.jobId, request.attempt, "sessão já em compute (${lease.key.asString()})")
            }
            // TODO o trecho após a tomada de compute — construção do transcriber,
            // validação de prefixo/config, relógio e callbacks — fica sob o mesmo
            // finally. Antes a construção estava FORA e uma exceção ali deixava
            // computing=1/inUse=1 presos: o próximo pedido válido recebia Busy e
            // closeAll recusava.
            return try {
                // Adendo 17 §1 — frontend com a tabela do MODELO do pacote
                // (80 bins no small, 128 no turbo): com 128 fixo o encoder
                // do small falhava no ConvInteger (C: 128, kernel: 80).
                val transcriber = WhisperOrtTranscriber(
                    tokenizer,
                    request.policy,
                    WhisperOrtFrontend(WhisperOrtModelCatalog.filtrosMelOuDefault(pacote.identity.model)),
                    aoVivo = request.aoVivo,
                )
                val inicioInferencia = clock()
                val filaMs = maxOf(0L, (inicioInferencia - inicioFila) / 1_000_000L)
                val transcript = transcriber.transcribe(lease.backend, request.pcm, request.isCancelled, request.onPartialText, request.onProgress)
                val inferMs = maxOf(0L, (clock() - inicioInferencia) / 1_000_000L)
                val efetiva = lease.backend.rota
                if (WhisperOrtHtpAdmissao.isHtp(efetiva) && zerarFalhasPermitido(transcript, request)) {
                    aoSucessoHtp(request.identidadeNpu)
                }
                val baseTelemetria = lease.backend.telemetriaJanela
                    ?: LiveDecodeTelemetry()
                // ASW5F §2.2 — o aborto por loop e o truncamento vêm do laço
                // (gerador); os contadores de rota/CPU vêm do backend da janela.
                val telemetria = baseTelemetria.copy(
                    queueMs = filaMs,
                    inferMs = inferMs,
                    loopAbortado = transcript.loopAbortado,
                    loopMotivo = transcript.loopMotivo,
                    loopTokensDescartados = transcript.loopTokensDescartados,
                    truncado = transcript.truncated,
                )
                Outcome.Done(
                    transcript = transcript,
                    cacheHit = hit,
                    sessionOpenedMillis = openMillis,
                    jobId = request.jobId,
                    attempt = request.attempt,
                    rotaEfetiva = efetiva,
                    identidadeNpu = if (WhisperOrtHtpAdmissao.isHtp(efetiva)) request.identidadeNpu else "",
                    telemetria = telemetria,
                )
            } finally {
                cache.endCompute(lease)
            }
        } catch (capacidade: WhisperOrtCapacidadeExcedida) {
            // Capacidade esperada do contrato: NÃO desliga a NPU, NÃO conta falha.
            return Outcome.Capacidade(
                request.jobId,
                request.attempt,
                capacidade.motivo,
                identidadeNpu = request.identidadeNpu,
            )
        } catch (htp: WhisperOrtHtpFalha) {
            // Falha do encoder HTP: só é fallback se o backend era mesmo HTP.
            return Outcome.Failed(
                request.jobId,
                request.attempt,
                "htp: ${htp.message}",
                origemHtp = WhisperOrtHtpAdmissao.isHtp(lease.backend.rota),
                // R133/T02 (B4) — rodar o grafo é falha do PACOTE.
                fase = WhisperNpuFalha.Fase.RODAR_GRAFO,
            )
        } catch (failure: Throwable) {
            return Outcome.Failed(
                request.jobId,
                request.attempt,
                "${failure.javaClass.simpleName}: ${failure.message}",
                fase = faseDoThrowable(failure),
            )
        } finally {
            cache.release(lease)
        }
    }

    /** Retrato do cache para o relatório do job. */
    fun cacheStats(): WhisperOrtSessionCache.Stats = cache.stats()

    companion object {
        /**
         * R133/T02 (B4) — fase de uma falha a partir do TIPO do `Throwable`.
         *
         * Erro de carregamento de biblioteca (`LinkageError`,
         * `UnsatisfiedLinkError`, `NoClassDefFoundError`) é RUNTIME compartilhado;
         * o resto é do grafo. O texto da mensagem não participa: `…qairt…` num
         * erro de grafo continua sendo falha do PACOTE.
         */
        internal fun faseDoThrowable(falha: Throwable?): WhisperNpuFalha.Fase = when {
            falha is LinkageError || falha is UnsatisfiedLinkError || falha is NoClassDefFoundError ->
                WhisperNpuFalha.Fase.CARREGAR_RUNTIME
            else -> WhisperNpuFalha.Fase.ABRIR_GRAFO
        }

        /**
         * R132/T02 — só um `SUCCESS` HTP **completo** zera a sequência de falhas
         * da identidade.
         *
         * A R131 chamava `registrarSucesso` para qualquer retorno da rota HTP: um
         * `CANCELLED` no meio do decode (ou um retorno que parecia `SUCCESS` mas
         * foi interrompido) apagava o contador que o limite de três mantinha. Aqui
         * a decisão é explícita — cancelamento em voo, saída não-`SUCCESS`, texto
         * vazio ou pedido cancelado depois do decode **não** zeram nada. Eles
         * também não contam falha: limite e cancelamento não são sucesso nem
         * falha do HTP.
         */
        internal fun zerarFalhasPermitido(transcript: WhisperOrtTranscript, request: Request): Boolean {
            if (request.isCancelled()) return false
            if (transcript.outcome != WhisperOrtOutcome.SUCCESS) return false
            return transcript.text.isNotBlank()
        }

        /**
         * R132/T02 — a recusa da abertura é de IDENTIDADE (o diretório deixou de
         * ser o snapshot verificado), não de pacote?
         *
         * O cache devolve a recusa como TEXTO (`factory: RecusaIdentidade: …`); o
         * tipo da exceção não viaja. Reconhecer a marca aqui é o que separa
         * "replaneje para a CPU e não conte falha" de "falha do HTP, conte uma
         * vez" — e é justamente o que a R131 fazia de errado ao tratar as duas
         * iguais.
         */
        internal fun recusaDeIdentidade(motivo: String): Boolean =
            motivo.contains("RecusaIdentidade")
        /** Runtime default declarado no relatório quando o chamador não informa. */
        const val DEFAULT_RUNTIME = "onnxruntime-android-qnn:1.29.0"

        /**
         * Chave de pacote a partir de um diretório já validado.
         *
         * Existe para o chamador que só tem o caminho: abre pelo marcador e
         * devolve o handle validado, sem jamais montar hash por conta própria.
         */
        fun packageAt(
            root: File,
            identity: WhisperOrtModelPackage.Identity,
        ): WhisperOrtPackageInstaller.Outcome =
            WhisperOrtPackageInstaller.open(
                root, identity,
                WhisperOrtModelCatalog.conjuntoPara(identity.model),
            )
    }
}
