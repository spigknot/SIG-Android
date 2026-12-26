package br.gov.sp.pcsp.launcher

/**
 * INT-6A §2.2 — sugestão global de threads do Whisper, pura e reutilizada pela
 * tabela ao vivo e pela tabela salva ("Ver último teste"), e pelo "Aplicar".
 *
 * Contrato: a sugestão só pode sair de pontos válidos; um valor de threads que
 * falhou em qualquer rota medida (do Whisper) não pode ser sugerido; sem valor
 * seguro não há sugestão. A mesma função decide o número exibido e o aplicado.
 *
 * Sem Android, sem I/O e sem relógio.
 */
object WhisperThreadSuggestion {

    /** Threads medidos como falha em qualquer rota do Whisper (offline). */
    fun falhasOffline(points: List<LocalAsrRecommendation.OfflinePoint>): Set<Int> =
        points.filter { WhisperBenchmarkIds.isWhisperRoute(it.routeId) && !it.valid }
            .map { it.threads }.toSet()

    /** Threads medidos como falha em qualquer rota do Whisper (streaming). */
    fun falhasStreaming(points: List<LocalAsrRecommendation.StreamPoint>): Set<Int> =
        points.filter { WhisperBenchmarkIds.isWhisperRoute(it.routeId) && !it.valid }
            .map { it.threads }.toSet()

    /**
     * Sugestão global offline (maior velocidade média em pontos válidos).
     *
     * Só entram candidatos válidos, dentro da faixa de threads de
     * [LocalAsrSettings] e que nunca falharam em rota medida do Whisper.
     */
    fun offline(points: List<LocalAsrRecommendation.OfflinePoint>): Int? {
        val falhas = falhasOffline(points)
        val pontos = points.filter {
            WhisperBenchmarkIds.isWhisperRoute(it.routeId) && it.valid &&
                it.threads in LocalAsrSettings.MIN_THREADS..LocalAsrSettings.MAX_THREADS &&
                it.threads !in falhas &&
                it.computeSeconds > 0.0 && it.audioSeconds > 0.0
        }
        if (pontos.isEmpty()) return null
        val porThreads = pontos.groupBy { it.threads }.mapValues { (_, ps) ->
            ps.map { it.audioSeconds / it.computeSeconds }.average()
        }
        return porThreads.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
    }

    /**
     * Sugestão global streaming (menor soma de rajadas média em pontos válidos).
     *
     * Mesmas regras de segurança de [offline]: valor que falhou em qualquer
     * rota medida do Whisper não é sugerido.
     */
    fun streaming(points: List<LocalAsrRecommendation.StreamPoint>): Int? {
        val falhas = falhasStreaming(points)
        val pontos = points.filter {
            WhisperBenchmarkIds.isWhisperRoute(it.routeId) && it.valid &&
                it.threads in LocalAsrSettings.MIN_THREADS..LocalAsrSettings.MAX_THREADS &&
                it.threads !in falhas && it.burstsMs.isNotEmpty()
        }
        if (pontos.isEmpty()) return null
        val porThreads = pontos.groupBy { it.threads }.mapValues { (_, ps) ->
            ps.map { it.burstsMs.sum() }.average()
        }
        return porThreads.entries
            .sortedWith(compareBy<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
    }
}
