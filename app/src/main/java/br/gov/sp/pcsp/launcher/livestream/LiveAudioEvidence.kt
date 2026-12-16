package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4B — evidência de VAD/silêncio para um PCM que começa na amostra
 * [offsetSample] do fluxo: as fórmulas são as mesmas de [liveVadEvidence] /
 * [liveSilenceEvidenceAbs], mas as coordenadas voltam ABSOLUTAS (as que o
 * contrato compara com os spans das palavras). Sem isto a evidência de uma
 * janela que começa depois da amostra 0 teria coordenadas locais e não barraria
 * as palavras certas — divergência de integração encontrada na ASW4B.
 */
fun liveVadEvidenceWindow(pcmWindow: ShortArray, offsetSample: Long): List<Evidence> {
    if (pcmWindow.isEmpty()) return emptyList()
    return liveVadEvidence(pcmWindow, 0L, pcmWindow.size.toLong()).map {
        Evidence(it.kind, it.startSample + offsetSample, it.endSample + offsetSample)
    }
}

fun liveSilenceEvidenceAbsWindow(pcmWindow: ShortArray, offsetSample: Long): List<Evidence> {
    if (pcmWindow.isEmpty()) return emptyList()
    return liveSilenceEvidenceAbs(pcmWindow, 0L, pcmWindow.size.toLong()).map {
        Evidence(it.kind, it.startSample + offsetSample, it.endSample + offsetSample)
    }
}

/**
 * ASW4 — evidências de VAD de pausa e de silêncio absoluto **no app**.
 *
 * São as mesmas fórmulas/thorahis do harness da linha PC (`asw1rVadEvidence` e
 * `asw1zSilenceAbs`): quadros de 20 ms, dBFS = 20·log10(RMS/32768), pausa =
 * piso+3 dB (piso = percentil 10), corridas >= 240 ms; silêncio absoluto =
 * quadro <= -49 dBFS com a janela toda abaixo do portão de fala (-46 dBFS).
 *
 * Aqui ficam **fora** do núcleo: o contrato recebe `evidence`/`evidenceAbs`
 * como fato do chamador. O bridge da produção as calcula do PCM do chunk.
 */
fun liveVadEvidence(pcm: ShortArray, ws: Long, we: Long): List<Evidence> {
    val frame = 320L
    val dbs = mutableListOf<Double>()
    var pos = ws
    while (pos < we) {
        val end = minOf(pos + frame, we)
        var sum = 0.0
        var i = pos
        while (i < end) { val v = pcm[i.toInt()].toDouble(); sum += v * v; i++ }
        val rms = Math.sqrt(sum / maxOf(1L, end - pos).toDouble())
        dbs.add(if (rms <= 0.0) -90.0 else 20.0 * Math.log10(rms / 32768.0))
        pos = end
    }
    if (dbs.isEmpty()) return emptyList()
    val sorted = dbs.sorted()
    val floor = sorted[minOf(sorted.size - 1, (sorted.size * 0.10).toInt())]
    val thr = minOf(floor + 3.0, -42.0)
    val out = mutableListOf<Evidence>()
    var runStart = -1L
    var idx = 0
    var p2 = ws
    while (p2 < we) {
        val end = minOf(p2 + frame, we)
        val db = dbs[idx]
        val isSil = db <= thr && db <= -48.0
        if (isSil) { if (runStart < 0) runStart = p2 } else {
            if (runStart >= 0 && p2 - runStart >= 3840L) out.add(Evidence.silence(runStart, p2))
            runStart = -1
        }
        idx++; p2 = end
    }
    if (runStart >= 0 && we - runStart >= 3840L) out.add(Evidence.silence(runStart, we))
    return out
}

/**
 * Silêncio ABSOLUTO para a barreira de confirmação: só atua em janela sem fala
 * (qualquer quadro > -46 dBFS desliga a barreira na janela), corrida >= 240 ms.
 */
fun liveSilenceEvidenceAbs(pcm: ShortArray, ws: Long, we: Long): List<Evidence> {
    val frame = 320L
    val dbs = mutableListOf<Double>()
    var pos = ws
    while (pos < we) {
        val end = minOf(pos + frame, we)
        var sum = 0.0
        var i = pos
        while (i < end) { val v = pcm[i.toInt()].toDouble(); sum += v * v; i++ }
        val rms = Math.sqrt(sum / maxOf(1L, end - pos).toDouble())
        dbs.add(if (rms <= 0.0) -90.0 else 20.0 * Math.log10(rms / 32768.0))
        pos = end
    }
    if (dbs.isEmpty()) return emptyList()
    if (dbs.any { it > -46.0 }) return emptyList()
    val out = mutableListOf<Evidence>()
    val minRun = 240L * 16L
    var runStart = -1L
    var idx = 0
    var p2 = ws
    while (p2 < we) {
        val end = minOf(p2 + frame, we)
        val db = dbs[idx]
        if (db <= -49.0) {
            if (runStart < 0) runStart = p2
        } else {
            if (runStart >= 0 && p2 - runStart >= minRun) out.add(Evidence.silence(runStart, p2))
            runStart = -1L
        }
        idx++
        p2 = end
    }
    if (runStart >= 0 && we - runStart >= minRun) out.add(Evidence.silence(runStart, we))
    return out
}
