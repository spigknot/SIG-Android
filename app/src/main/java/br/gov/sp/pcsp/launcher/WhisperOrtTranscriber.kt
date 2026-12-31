package br.gov.sp.pcsp.launcher

/**
 * Orquestração de uma transcrição ORT (ORT1-D07/E01/F06, adendo8 §5).
 *
 * Dois caminhos, escolhidos pela política:
 *
 * **Temporal** (`policy.timestampMode`): a janela não avança por hop fixo — o
 * avanço vem do `seek` do [WhisperOrtSegments.retrieve], porte do
 * `_retrieve_segment`. Só segmentos FECHADOS por par de timestamps são
 * publicados; a cauda cortada fica PENDENTE e a próxima janela recomeça na última
 * fronteira fechada. Não há deduplicação lexical em nenhum ponto.
 *
 * **Textual** (modo antigo, sem timestamps): hop fixo e junção por remoção da
 * maior repetição exata — mantido como caminho legado, com as mesmas garantias
 * de terminal.
 *
 * Avanço não progressivo (seek <= offset) tem limite de tentativas e termina em
 * PARCIAL/erro com diagnóstico: nunca laço infinito nem salto silencioso.
 */
class WhisperOrtTranscriber(
    private val tokenizer: WhisperOrtTokenizer,
    private val policy: WhisperOrtGenerationPolicy = WhisperOrtGenerationPolicy(),
    private val frontend: WhisperOrtFrontend = WhisperOrtFrontend(),
    private val hopSamples: Int = DEFAULT_HOP_SAMPLES,
    private val clock: () -> Long = { System.nanoTime() },
    /**
     * ASW5F §2.2 + INT-6A §2.3 — `true` no caminho ao vivo: liga o teto
     * dinâmico de tokens e o detector de repetição do decoder. No arquivo o
     * detector de repetição TAMBÉM vale; o teto dinâmico continua só no ao vivo.
     */
    private val aoVivo: Boolean = false,
) {

    private val generator = WhisperOrtGenerator(tokenizer, policy, clock)
    /**
     * INT-6A §2.3 — Tiny × Onnx RT CPU em 30 s repetia "bem" até o teto de
     * tokens porque o caminho de ARQUIVO não passava guard nenhum ao gerador.
     * O detector (ciclo de 2 a 6 tokens repetido 4 vezes) passa a valer aqui
     * também; o teto por duração segue exclusivo do ao vivo.
     */
    private val loopGuard: WhisperOrtLiveLoopGuard =
        if (aoVivo) WhisperOrtLiveLoopGuard()
        else WhisperOrtLiveLoopGuard(limitarTeto = false, detectarLoop = true)

    /**
     * Transcreve [pcm] (16 kHz mono float) usando [backend].
     *
     * [backend] NÃO é fechado aqui: o dono é o cache/produtor.
     *
     * R02/Frente B — [onPartialText] repassa a parcial intra-decode do
     * [WhisperOrtGenerator] (throttle ~200 ms, sem emissão sob
     * cancelamento). `null` = comportamento legado, sem custo extra.
     *
     * AVISO de chamada: [onPartialText] é o último parâmetro lambda — um
     * trailing lambda liga NELE, não em [isCancelled]. Nomear o cancelamento:
     * `transcribe(b, pcm, isCancelled = { ... })`.
     */
    fun transcribe(
        backend: WhisperOrtBackend,
        pcm: FloatArray,
        isCancelled: () -> Boolean = { false },
        onPartialText: ((String) -> Unit)? = null,
        /** INT-2C §2.8 — percentual (0..100) do áudio já processado. */
        onProgress: ((Int) -> Unit)? = null,
    ): WhisperOrtTranscript {
        val startedAt = clock()
        if (pcm.isEmpty()) {
            return WhisperOrtTranscript(
                text = "", windows = emptyList(), outcome = WhisperOrtOutcome.NO_AUDIO,
                stop = WhisperOrtStopReason.ERROR, totalMillis = 0, error = "PCM vazio: nada a transcrever",
            )
        }
        if (WhisperOrtPcm.isDigitalSilence(pcm)) {
            return WhisperOrtTranscript(
                text = "", windows = emptyList(), outcome = WhisperOrtOutcome.NO_SPEECH,
                stop = WhisperOrtStopReason.EOS, totalMillis = (clock() - startedAt) / 1_000_000,
            )
        }
        // Adendo 17 §1 — o frontend tem de falar a mesma "língua" do encoder:
        // 80 bins no small, 128 no turbo. Divergência aqui era o ORT_FAIL no
        // ConvInteger; recusar cedo dá diagnóstico em vez de exceção nativa.
        if (frontend.nMels != backend.melBinsDetectados) {
            return WhisperOrtTranscript(
                text = "", windows = emptyList(), outcome = WhisperOrtOutcome.ERROR,
                stop = WhisperOrtStopReason.ERROR, totalMillis = (clock() - startedAt) / 1_000_000,
                error = "frontend com ${frontend.nMels} bins mel, encoder espera ${backend.melBinsDetectados}",
            )
        }
        return if (policy.timestampMode) temporal(backend, pcm, isCancelled, startedAt, onPartialText, onProgress)
        else textual(backend, pcm, isCancelled, startedAt, onPartialText, onProgress)
    }

    private fun emitProgress(onProgress: ((Int) -> Unit)?, feito: Int, total: Int) {
        if (onProgress == null || total <= 0) return
        val pct = (feito.toLong() * 100L / total).toInt().coerceIn(0, 100)
        runCatching { onProgress(pct) }
    }

    /** Caminho temporal: avanço por seek de fronteira fechada. */
    private fun temporal(
        backend: WhisperOrtBackend,
        pcm: FloatArray,
        isCancelled: () -> Boolean,
        startedAt: Long,
        onPartialText: ((String) -> Unit)? = null,
        onProgress: ((Int) -> Unit)? = null,
    ): WhisperOrtTranscript {
        val results = ArrayList<WhisperOrtWindowResult>(2)
        var offset = 0
        var texto = ""
        var fim = 0.0
        var featuresMillis = 0L
        var semProgresso = 0
        // Cauda que ficou sem confirmação na janela anterior: precisa reaparecer
        // na seguinte. Antes era guardada e ignorada — "a fechado, b pendente,
        // continuação sem b" terminava SUCCESS só com "a".
        var pendente = ""
        // Origem temporal da cauda: a janela seguinte precisa COBRIR essa origem
        // (reexaminar o trecho) E conter o texto. Texto igual sem cobertura não
        // confirma nada — seria publicar perda como sucesso.
        var pendenteOrigem = 0.0
        var pendentePerdido = false
        val maxJanelas = WhisperOrtFrontend.MAX_WINDOWS
        while (offset < pcm.size) {
            if (results.size >= maxJanelas) {
                return assemble(pcm, results, WhisperOrtOutcome.PARTIAL, texto, startedAt, featuresMillis,
                    "limite de janelas atingido", coveredSeconds = fim)
            }
            if (isCancelled()) {
                return assemble(pcm, results, WhisperOrtOutcome.CANCELLED, texto, startedAt, featuresMillis, null,
                    coveredSeconds = fim)
            }
            val usable = minOf(WhisperOrtFrontend.N_SAMPLES, pcm.size - offset)
            val janela = WhisperOrtWindow(offset, usable, WhisperOrtFrontend.N_SAMPLES)
            val inicioFeatures = clock()
            val features = frontend.logMel(frontend.slice(pcm, janela))
            featuresMillis += (clock() - inicioFeatures) / 1_000_000
            // INT-2C §2.4 — o parcial da janela prepõe o texto já fechado para
            // o texto da tela só crescer (a janela seguinte não apaga a anterior).
            val cbJanela: ((String) -> Unit)? = onPartialText?.let { cb ->
                { prefixo ->
                    val base = texto.trim()
                    val p = prefixo.trim()
                    val junto = if (base.isEmpty()) p else if (p.isEmpty()) base else "$base $p"
                    runCatching { cb(junto) }
                }
            }
            val geracao = generator.generate(
                backend,
                features,
                isCancelled,
                cbJanela,
                liveLoop = loopGuard,
                duracaoJanelaMs = usable * 1000L / WhisperOrtFrontend.SAMPLE_RATE,
            )
            val generation = geracao
            emitProgress(onProgress, offset + usable, pcm.size)
            val retrieval = WhisperOrtSegments.retrieve(
                tokens = generation.tokens,
                noTimestampsTokenId = policy.config.noTimestampsTokenId,
                vocabSize = tokenizer.vocabSize,
                windowOffsetSeconds = offset.toDouble() / WhisperOrtFrontend.SAMPLE_RATE,
                windowDurationSeconds = usable.toDouble() / WhisperOrtFrontend.SAMPLE_RATE,
            ) { ids -> tokenizer.decode(ids) }
            // INT-32 — repetição cortada no ARQUIVO: só o que está fechado por
            // tempo sustenta texto e cobertura. A cauda aberta (que o detector
            // interrompeu no meio) não é publicada; a janela nova recomeça no
            // último tempo fechado (o motor usa `coveredSeconds`). O ao vivo
            // mantém exatamente a regra de antes.
            val abortada = !aoVivo && generation.stopReason == WhisperOrtStopReason.LOOP_ABORTED
            val segmentos = if (abortada) {
                WhisperOrtSegments.fechadosPorTempo(
                    tokens = generation.tokens,
                    noTimestampsTokenId = policy.config.noTimestampsTokenId,
                    vocabSize = tokenizer.vocabSize,
                    windowOffsetSeconds = offset.toDouble() / WhisperOrtFrontend.SAMPLE_RATE,
                    windowDurationSeconds = usable.toDouble() / WhisperOrtFrontend.SAMPLE_RATE,
                ) { ids -> tokenizer.decode(ids) }
            } else retrieval.segments
            val textoJanela = segmentos.joinToString(" ") { it.text }
            if (pendente.isNotBlank()) {
                // Tolerância de 0,30 s (15 passos de timestamp): o modelo quantiza
                // em 0,02 s e pode deslocar o início; a contraprova de repetição
                // legítima (a em 0..1 s e em 28..29 s) está a 27 s de distância.
                val cobreOrigem = segmentos.any { it.startSeconds <= pendenteOrigem + 0.30 }
                val contemTexto = textoJanela.contains(pendente.trim())
                if (!cobreOrigem || !contemTexto) {
                    // Sem cobertura, a janela seguinte nem reexaminou o trecho; sem o
                    // texto, ela não reconheceu a cauda. Nos dois casos, falar em
                    // SUCCESS seria publicar perda de fala como sucesso.
                    pendentePerdido = true
                }
            }
            pendente = retrieval.pendingText
            pendenteOrigem = retrieval.pendingFromSeconds
            val (novoTexto, novoFim) = WhisperOrtSegments.join(texto, fim, segmentos)
            texto = novoTexto
            fim = novoFim
            results += WhisperOrtWindowResult(
                janela, generation, retrieval = retrieval, publishedSegments = segmentos,
            )
            if (generation.stopReason == WhisperOrtStopReason.ERROR) {
                return assemble(pcm, results, WhisperOrtOutcome.ERROR, texto, startedAt, featuresMillis,
                    generation.error, coveredSeconds = fim)
            }
            if (generation.stopReason == WhisperOrtStopReason.CANCELLED) {
                return assemble(pcm, results, WhisperOrtOutcome.CANCELLED, texto, startedAt, featuresMillis, null,
                    coveredSeconds = fim)
            }
            // ASW5F §2.2 — loop do decoder abortado no teto de 4 repetições:
            // devolve o texto até o início da repetição, PARCIAL/truncado, e
            // encerra a janela sem chamar a CPU nem procurar outro seek.
            if (generation.stopReason == WhisperOrtStopReason.LOOP_ABORTED) {
                return assemble(
                    pcm, results, WhisperOrtOutcome.PARTIAL, texto, startedAt, featuresMillis, null,
                    coveredSeconds = fim,
                )
            }
            // Avanço: o seek é absoluto (segundos). Nunca para trás.
            val proximo = Math.round(retrieval.seekSeconds * WhisperOrtFrontend.SAMPLE_RATE).toInt()
            if (proximo <= offset) {
                // NUNCA pular hopSamples (26 s) para "destravar": isso descartava
                // fala silenciosamente e o SUCCESS seguinte escondia a perda.
                // Repetir o mesmo trecho não ajuda (mesma entrada, mesmo resultado),
                // então encerra PARTIAL com diagnóstico e texto preservado.
                return assemble(pcm, results, WhisperOrtOutcome.PARTIAL, texto, startedAt, featuresMillis,
                    "seek não avançou (${retrieval.seekSeconds}s em offset ${offset / WhisperOrtFrontend.SAMPLE_RATE}s)",
                    coveredSeconds = fim)
            } else {
                semProgresso = 0
                offset = proximo
            }
        }
        if (pendentePerdido || pendente.isNotBlank()) {
            val motivo = if (pendentePerdido) {
                "cauda pendente nao reconciliada na janela seguinte"
            } else {
                "cauda final sem confirmacao (texto preservado)"
            }
            return assemble(pcm, results, WhisperOrtOutcome.PARTIAL, texto, startedAt, featuresMillis, motivo,
                coveredSeconds = fim)
        }
        val parcial = results.any { it.generation.stopReason == WhisperOrtStopReason.MAX_TOKENS }
        val desfecho = when {
            results.isEmpty() -> WhisperOrtOutcome.NO_SPEECH
            parcial -> WhisperOrtOutcome.PARTIAL
            texto.isBlank() -> WhisperOrtOutcome.NO_SPEECH
            else -> WhisperOrtOutcome.SUCCESS
        }
        return assemble(pcm, results, desfecho, texto, startedAt, featuresMillis, null, coveredSeconds = fim)
    }

    /** Caminho legado: hop fixo + junção por repetição exata. */
    private fun textual(
        backend: WhisperOrtBackend,
        pcm: FloatArray,
        isCancelled: () -> Boolean,
        startedAt: Long,
        onPartialText: ((String) -> Unit)? = null,
        onProgress: ((Int) -> Unit)? = null,
    ): WhisperOrtTranscript {
        val plan = frontend.planWindows(pcm.size, hopSamples)
        val results = ArrayList<WhisperOrtWindowResult>(plan.size)
        var featuresMillis = 0L
        for (janela in plan) {
            if (isCancelled()) {
                val parcial = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
                return assemble(pcm, results, WhisperOrtOutcome.CANCELLED, parcial, startedAt, featuresMillis, null)
            }
            val inicioFeatures = clock()
            val features = frontend.logMel(frontend.slice(pcm, janela))
            featuresMillis += (clock() - inicioFeatures) / 1_000_000
            // INT-2C §2.4 — janelas em sequência: o parcial da atual prepõe o
            // texto já produzido das anteriores.
            val anteriores = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
            val cbJanela: ((String) -> Unit)? = onPartialText?.let { cb ->
                { prefixo ->
                    val junto = WhisperOrtTextMerge.merge(anteriores, prefixo)
                    runCatching { cb(junto) }
                }
            }
            val generation = generator.generate(
                backend,
                features,
                isCancelled,
                cbJanela,
                liveLoop = loopGuard,
                duracaoJanelaMs = janela.usableSamples.toLong() * 1000L / WhisperOrtFrontend.SAMPLE_RATE,
            )
            emitProgress(onProgress, janela.offsetSamples + janela.usableSamples, pcm.size)
            results += WhisperOrtWindowResult(janela, generation)
            if (generation.stopReason == WhisperOrtStopReason.LOOP_ABORTED) {
                val parcial = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
                return assemble(pcm, results, WhisperOrtOutcome.PARTIAL, parcial, startedAt, featuresMillis, null)
            }
            if (generation.stopReason == WhisperOrtStopReason.CANCELLED) {
                // Preserva o texto ja produzido: cancelar nao apaga fala.
                val parcial = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
                return assemble(pcm, results, WhisperOrtOutcome.CANCELLED, parcial, startedAt, featuresMillis, null)
            }
            if (generation.stopReason == WhisperOrtStopReason.ERROR) {
                val parcial = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
                return assemble(pcm, results, WhisperOrtOutcome.ERROR, parcial, startedAt, featuresMillis, generation.error)
            }
        }
        val texto = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
        val desfecho = when {
            results.isEmpty() -> WhisperOrtOutcome.NO_SPEECH
            results.any { it.generation.stopReason == WhisperOrtStopReason.MAX_TOKENS } -> WhisperOrtOutcome.PARTIAL
            texto.isBlank() -> WhisperOrtOutcome.NO_SPEECH
            else -> WhisperOrtOutcome.SUCCESS
        }
        return assemble(pcm, results, desfecho, texto, startedAt, featuresMillis, null)
    }

    private fun assemble(
        pcm: FloatArray,
        results: List<WhisperOrtWindowResult>,
        outcome: WhisperOrtOutcome,
        joinedText: String,
        startedAt: Long,
        featuresMillis: Long,
        error: String?,
        coveredSeconds: Double = 0.0,
    ): WhisperOrtTranscript {
        // Coerência: fala produzida e montagem vazia é falha de junção, não
        // "sem fala". Preserva o texto das janelas e marca ERROR.
        // ASW5H §1: com o loop do decoder ABORTADO, o prefixo mantido pode não
        // formar segmento (ex.: tokens [ts, ts, R] -> segmentos vazios, texto
        // bruto "R"). Isso NÃO é falha de junção: o resultado é vazio com
        // `loopAbortado`/`truncated=true` (PARCIAL), aplicado ao contrato como
        // decode vazio que não confirma nada nem consome cobertura; a janela
        // seguinte recobre o áudio.
        val loopAbort = results.firstNotNullOfOrNull { it.generation.loopAbort }
        var finalOutcome = outcome
        var finalError = error
        var finalText = joinedText
        if (finalText.isBlank() && loopAbort == null && results.any { it.generation.text.isNotBlank() }) {
            finalOutcome = WhisperOrtOutcome.ERROR
            finalError = "juncao devolveu texto vazio com fala produzida nas janelas"
            finalText = WhisperOrtTextMerge.mergeAll(results.map { it.generation.text })
        }
        return WhisperOrtTranscript(
            text = finalText,
            windows = results,
            outcome = finalOutcome,
            stop = results.lastOrNull()?.generation?.stopReason ?: WhisperOrtStopReason.ERROR,
            totalMillis = (clock() - startedAt) / 1_000_000,
            featuresMillis = featuresMillis,
            audioMillis = (pcm.size.toLong() * 1000) / WhisperOrtPcm.SAMPLE_RATE,
            plannedWindows = results.size,
            error = finalError,
            loopAbortado = loopAbort != null,
            loopMotivo = loopAbort?.motivo,
            loopTokensDescartados = results.sumOf { it.generation.loopAbort?.descartados ?: 0 },
            coveredSeconds = coveredSeconds,
        )
    }

    companion object {
        /** Passo default do caminho legado (26 s = 4 s de sobreposição). */
        const val DEFAULT_HOP_SAMPLES = 26 * 16_000

        /** Tentativas de avanço sem progresso antes de encerrar em PARCIAL. */
        const val MAX_SEM_PROGRESSO = 2
    }
}

/** Resultado de um job de transcrição ORT, com o que o relatório precisa. */
data class WhisperOrtTranscript(
    val text: String,
    val windows: List<WhisperOrtWindowResult>,
    val outcome: WhisperOrtOutcome,
    val stop: WhisperOrtStopReason,
    val totalMillis: Long,
    val featuresMillis: Long = 0,
    val audioMillis: Long = 0,
    val plannedWindows: Int = 0,
    val error: String? = null,
    /** ASW5F §2.2 — o detector de loop abortou ao menos uma janela. */
    val loopAbortado: Boolean = false,
    val loopMotivo: String? = null,
    val loopTokensDescartados: Int = 0,
    /**
     * INT-32 — fim, em segundos (dentro do PCM desta chamada), do último trecho
     * confirmado por tempo FECHADO. É a cobertura verdadeira: o motor de
     * arquivo recomeça a próxima janela nela, nunca no fim da janela.
     */
    val coveredSeconds: Double = 0.0,
) {
    /** RTF = tempo de parede / tempo de áudio. */
    val realTimeFactor: Double get() = if (audioMillis <= 0) 0.0 else totalMillis.toDouble() / audioMillis

    /**
     * ASW5H §1 — resultado vazio/parcial por loop abortado ou teto de tokens.
     * `LOOP_ABORTED` sem segmento mantém `truncated=true` mesmo com texto vazio.
     */
    val truncated: Boolean get() = loopAbortado || stop == WhisperOrtStopReason.MAX_TOKENS
}

/** Terminal de uma transcrição ORT. */
enum class WhisperOrtOutcome { SUCCESS, NO_SPEECH, PARTIAL, CANCELLED, ERROR, NO_AUDIO }

/**
 * Uma janela processada.
 *
 * [retrieval] guarda segmentos/seek/pendência do caminho temporal — é o trace que
 * permite reexecutar a montagem sem novo modelo (adendo8 §5.4).
 */
data class WhisperOrtWindowResult(
    val window: WhisperOrtWindow,
    val generation: WhisperOrtGeneration,
    val retrieval: WhisperOrtSegments.Retrieval? = null,
    /** INT-34 — segmentos que realmente entraram no texto desta janela. */
    val publishedSegments: List<WhisperOrtSegments.Segment> = emptyList(),
    val attempts: Int = 1,
    val firstFault: WhisperOrtFault? = null,
)
