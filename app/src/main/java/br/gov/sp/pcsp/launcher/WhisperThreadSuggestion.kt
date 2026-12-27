package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-6A §2.2 + INT-6D §3 — sugestão global de threads do Whisper, pura e
 * reutilizada pela tabela ao vivo e pela tabela salva ("Ver último teste"), e
 * pelo "Aplicar".
 *
 * INT-6D §3: só rotas de CPU votam — NPU e NPU+CPU (ORT híbrido) ficam fora
 * do cálculo. Um valor de threads só é comparável quando foi medido em TODAS
 * as rotas de CPU consideradas. Cada rota é normalizada pelo melhor ponto
 * DELA (offline: maior velocidade; streaming: menor custo) e a pontuação final
 * é a média dessas proporções — uma rota rápida não decide sozinha.
 *
 * Continua valendo: ponto que falhou em rota medida do Whisper não é sugerido;
 * sem valor seguro não há sugestão. A mesma função decide o número exibido e o
 * aplicado; nada é aplicado sem o toque.
 *
 * Sem Android, sem I/O e sem relógio.
 */
object WhisperThreadSuggestion {

    /** Backends que não votam na sugestão de threads: NPU e NPU+CPU. */
    private val NAO_VOTAM = setOf(
        PreviewBlockRoute.ORT_NPU.id,
        PreviewBlockRoute.ORT_HYBRID.id,
    )

    /** Rota de CPU do Whisper (whisper.cpp ou ORT CPU); NPU/híbrido ficam fora. */
    private fun rotaCpu(routeId: String): Boolean =
        WhisperBenchmarkIds.isWhisperRoute(routeId) &&
            routeId.substringAfterLast(':') !in NAO_VOTAM

    /** Threads medidos como falha em qualquer rota medida do Whisper (offline). */
    fun falhasOffline(points: List<LocalAsrRecommendation.OfflinePoint>): Set<Int> =
        points.filter { WhisperBenchmarkIds.isWhisperRoute(it.routeId) && !it.valid }
            .map { it.threads }.toSet()

    /** Threads medidos como falha em qualquer rota medida do Whisper (streaming). */
    fun falhasStreaming(points: List<LocalAsrRecommendation.StreamPoint>): Set<Int> =
        points.filter { WhisperBenchmarkIds.isWhisperRoute(it.routeId) && !it.valid }
            .map { it.threads }.toSet()

    /**
     * Valores de threads comparáveis: medidos em todas as rotas de CPU
     * consideradas, dentro da faixa e sem falha em rota medida do Whisper.
     */
    private fun candidatos(
        rotasCpu: List<Pair<String, Int>>,
        falhas: Set<Int>,
    ): List<Int> {
        if (rotasCpu.isEmpty()) return emptyList()
        val medidos = rotasCpu.groupBy({ it.first }, { it.second })
            .mapValues { (_, threads) -> threads.toSet() }
        val comuns = medidos.values.reduce { a, b -> a intersect b }
        return comuns.filter {
            it in LocalAsrSettings.MIN_THREADS..LocalAsrSettings.MAX_THREADS && it !in falhas
        }.sorted()
    }

    /**
     * Sugestão global offline: média, entre as rotas de CPU, da proporção de
     * cada valor de threads contra o melhor ponto da própria rota (maior é
     * melhor). Empate decide pelo menor número de threads.
     */
    fun offline(points: List<LocalAsrRecommendation.OfflinePoint>): Int? {
        val cpu = points.filter { rotaCpu(it.routeId) }
        if (cpu.isEmpty()) return null
        val candidatos = candidatos(cpu.map { it.routeId to it.threads }, falhasOffline(points))
        if (candidatos.isEmpty()) return null
        val rotas = cpu.map { it.routeId }.distinct()
        val uteis = cpu.filter {
            it.valid && it.threads in candidatos &&
                it.computeSeconds > 0.0 && it.computeSeconds.isFinite() &&
                it.audioSeconds > 0.0 && it.audioSeconds.isFinite()
        }
        val porRota = uteis.groupBy { it.routeId }
        if (porRota.keys != rotas.toSet()) return null
        val pontuacao = HashMap<Int, Double>()
        for (threads in candidatos) {
            var soma = 0.0
            for (rota in rotas) {
                val pontos = porRota.getValue(rota)
                val melhor = pontos.maxOf { it.audioSeconds / it.computeSeconds }
                val celula = pontos.filter { it.threads == threads }
                if (melhor <= 0.0 || celula.isEmpty()) return null
                val desempenho = celula.map { it.audioSeconds / it.computeSeconds }.average()
                soma += desempenho / melhor
            }
            pontuacao[threads] = soma / rotas.size
        }
        return pontuacao.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
    }

    /**
     * Sugestão global streaming: média, entre as rotas de CPU, da proporção
     * contra o melhor ponto da própria rota (menor custo é melhor). Empate
     * decide pelo menor número de threads.
     */
    fun streaming(points: List<LocalAsrRecommendation.StreamPoint>): Int? {
        val cpu = points.filter { rotaCpu(it.routeId) }
        if (cpu.isEmpty()) return null
        val candidatos = candidatos(cpu.map { it.routeId to it.threads }, falhasStreaming(points))
        if (candidatos.isEmpty()) return null
        val rotas = cpu.map { it.routeId }.distinct()
        val uteis = cpu.filter {
            it.valid && it.threads in candidatos && it.burstsMs.isNotEmpty() &&
                it.burstsMs.all { v -> v.isFinite() } && it.burstsMs.sum() > 0.0
        }
        val porRota = uteis.groupBy { it.routeId }
        if (porRota.keys != rotas.toSet()) return null
        val pontuacao = HashMap<Int, Double>()
        for (threads in candidatos) {
            var soma = 0.0
            for (rota in rotas) {
                val pontos = porRota.getValue(rota)
                val melhor = pontos.minOf { it.burstsMs.sum() }
                val celula = pontos.filter { it.threads == threads }
                if (melhor <= 0.0 || celula.isEmpty()) return null
                val custo = celula.map { it.burstsMs.sum() }.average()
                if (custo <= 0.0) return null
                soma += melhor / custo
            }
            pontuacao[threads] = soma / rotas.size
        }
        return pontuacao.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
    }
}
