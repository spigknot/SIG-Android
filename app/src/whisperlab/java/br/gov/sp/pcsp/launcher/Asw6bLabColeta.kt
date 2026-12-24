package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.SystemClock
import br.gov.sp.pcsp.launcher.livestream.Asw6bCollection
import br.gov.sp.pcsp.launcher.livestream.Asw6bDecode
import br.gov.sp.pcsp.launcher.livestream.Asw6bDecoder
import br.gov.sp.pcsp.launcher.livestream.Asw6bKey
import br.gov.sp.pcsp.launcher.livestream.Asw6bManifest
import br.gov.sp.pcsp.launcher.livestream.Asw6bPcm16
import br.gov.sp.pcsp.launcher.livestream.LiveThermalAndroid
import br.gov.sp.pcsp.launcher.livestream.SegmentTime
import org.json.JSONObject
import java.io.File

/**
 * ASW6B §2.2 — adapter de bancada (SÓ lab) para o instrumento de coleta.
 *
 * O caminho `vivo` chama o MESMO [WhisperOrtRoute.prepareLive] do ao vivo
 * (`aoVivo=true`: teto de 7,5 tok/s + guarda de loop); o caminho `arquivo`
 * chama o mesmo preparo com `aoVivo=false` (o caminho de arquivo do produto).
 * O instrumento recebe um `manifest.json` de chaves e o PCM pinado, recorta em
 * amostras exatas (+ pad de zeros), decodifica em lotes com descanso e grava o
 * JSONL. Não lê nem grava SharedPreferences: threads, modelo, idioma e hardware
 * entram explícitos na seleção.
 */
object Asw6bLabColeta {

    const val TAG = "SigAsw6b"

    /** Configuração da rodada (extras opcionais do cenário de lab). */
    internal data class Opcoes(
        val restPollMs: Long = 15_000L,
        val restMaxMs: Long = 600_000L,
        val minRestMs: Long = 120_000L,
        val headroomTol: Double = 0.02,
        val skinMaxC: Double = 36.0,
        val threads: Int = WhisperOrtSession.DEFAULT_THREADS,
        // ASW7D §4.1 — seleção explícita por extra; os defaults repetem
        // Large V3 Turbo × ORT × NPU (comportamento byte a byte anterior).
        val model: String = WhisperOrtModelCatalog.MODEL,
        val route: String = ROUTE_ORT,
        val hardware: WhisperSelectors.Hardware = WhisperSelectors.Hardware.NPU,
    )

    const val ROUTE_ORT: String = "ort"

    /** Seleção resolvida de modelo/rota/hardware para a coleta. */
    internal data class Selecao(
        val model: String,
        val route: String,
        val hardware: WhisperSelectors.Hardware,
    )

    /**
     * ASW7D §4.1 — resolve os extras `model`, `route` e `hardware` da bancada.
     * Ausentes/vazios = default (Turbo × ORT × NPU). Modelo desconhecido, rota
     * fora de `ort` ou hardware inválido devolvem erro EXPLÍCITO — nunca troca
     * silenciosa de rota/modelo.
     */
    internal fun selecaoDeExtras(
        modelExtra: String?,
        routeExtra: String?,
        hardwareExtra: String?,
    ): Pair<Selecao?, String?> {
        val model = if (modelExtra.isNullOrBlank()) {
            WhisperOrtModelCatalog.MODEL
        } else {
            WhisperOrtModelCatalog.modeloParaPedido(modelExtra.trim())
                ?: return null to "modelo_invalido:$modelExtra"
        }
        val route = if (routeExtra.isNullOrBlank()) ROUTE_ORT else routeExtra.trim().lowercase()
        if (route != ROUTE_ORT) return null to "rota_nao_suportada_na_coleta:$route"
        val hardware = if (hardwareExtra.isNullOrBlank()) {
            WhisperSelectors.Hardware.NPU
        } else {
            WhisperSelectors.Hardware.fromPreference(hardwareExtra.trim().uppercase())
                ?: return null to "hardware_invalido:$hardwareExtra"
        }
        return Selecao(model, route, hardware) to null
    }

    internal data class Resultado(
        val ok: Boolean,
        val motivo: String?,
        val decoded: Int,
        val skipped: Int,
        val blocksRun: Int,
        val remaining: Int,
        val pcmSha256: String,
        val headroomInicial: Double?,
        val thermalFinal: Int,
        val skinFinal: Double?,
    )

    internal fun selecao(opts: Opcoes): WhisperOrtRoute.LiveSelection = WhisperOrtRoute.LiveSelection(
        model = opts.model,
        language = "pt",
        hardware = opts.hardware,
        threads = opts.threads,
    )

    /** Traduz `LiveChunkResult` → recibo do instrumento, com custo de parede e térmica. */
    internal class DeviceDecoder(private val context: Context, private val opts: Opcoes) : Asw6bDecoder {
        private var vivo: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null
        private var arquivo: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null
        private val rotaVivo = java.util.concurrent.atomic.AtomicReference<String?>(null)
        private val rotaArquivo = java.util.concurrent.atomic.AtomicReference<String?>(null)

        fun preparar(caminhos: Set<String>) {
            val sel = selecao(opts)
            // INT-2 — o pacote é aberto UMA vez pelo caminho da bancada (`open`)
            // e o mesmo handle alimenta os decodificadores vivo e arquivo.
            val pacote = when (val aberto = WhisperOrtPackageInstaller.open(
                java.io.File(context.filesDir, "ort-model"),
                WhisperOrtModelCatalog.identity(sel.model),
                WhisperOrtModelCatalog.conjuntoPara(sel.model),
            )) {
                is WhisperOrtPackageInstaller.Outcome.Ready -> aberto.validated
                is WhisperOrtPackageInstaller.Outcome.Refused ->
                    error("Prepare o pacote Onnx RT de ${sel.model}: ${aberto.detail}")
            }
            if ("vivo" in caminhos && vivo == null) {
                vivo = WhisperOrtRoute.prepareLiveDecoder(
                    context.applicationContext, sel, pacote,
                    onRotaEfetiva = { rotaVivo.set(it) }, aoVivo = true,
                )
            }
            if ("arquivo" in caminhos && arquivo == null) {
                arquivo = WhisperOrtRoute.prepareLiveDecoder(
                    context.applicationContext, sel, pacote,
                    onRotaEfetiva = { rotaArquivo.set(it) }, aoVivo = false,
                )
            }
        }

        override fun decode(key: Asw6bKey, pcm16: ByteArray): Asw6bDecode {
            val closure = when (key.caminho) {
                "vivo" -> vivo ?: error("decoder 'vivo' não preparado")
                "arquivo" -> arquivo ?: error("decoder 'arquivo' não preparado")
                else -> error("caminho inválido: ${key.caminho}")
            }
            val rotaRef = if (key.caminho == "vivo") rotaVivo else rotaArquivo
            rotaRef.set(null)
            val t0 = SystemClock.elapsedRealtime()
            val res = runCatching { closure(pcm16) { false } }
            val decodeS = (SystemClock.elapsedRealtime() - t0) / 1000.0
            val th = LiveThermalAndroid.read(context)
            val skin = readSkinC()
            val rota = rotaRef.get()
            val r = res.getOrNull()
            if (r == null) {
                val err = res.exceptionOrNull()
                return Asw6bDecode(
                    decodeS = decodeS, thermalStatus = th.thermalStatus, headroom = th.headroom,
                    skinC = skin, rota = rota, terminal = "FAILED",
                    erro = "${err?.javaClass?.simpleName}: ${err?.message}",
                )
            }
            return when (r) {
                is LiveChunkResult.Success -> {
                    val tel = r.telemetry
                    Asw6bDecode(
                        wordsRaw = r.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() },
                        segments = r.segments.map { SegmentTime(it.text, it.t0Ms.toDouble(), it.t1Ms.toDouble()) },
                        decodeS = decodeS,
                        inferMs = tel?.inferMs,
                        queueMs = tel?.queueMs,
                        voltasCpu = tel?.voltasCpu ?: 0,
                        passosCpu = tel?.passosCpu ?: 0,
                        passosHtp = tel?.passosHtp ?: 0,
                        motivoVoltaCpu = tel?.motivoVoltaCpu,
                        tokensGerados = tel?.tokensGerados ?: 0,
                        loopAbortado = tel?.loopAbortado ?: false,
                        truncado = tel?.truncado ?: false,
                        thermalStatus = th.thermalStatus,
                        headroom = th.headroom,
                        skinC = skin,
                        rota = rota,
                        terminal = "SUCCESS",
                    )
                }
                is LiveChunkResult.NoSpeech -> {
                    val tel = r.telemetry
                    Asw6bDecode(
                        decodeS = decodeS,
                        inferMs = tel?.inferMs, queueMs = tel?.queueMs,
                        voltasCpu = tel?.voltasCpu ?: 0, passosCpu = tel?.passosCpu ?: 0,
                        passosHtp = tel?.passosHtp ?: 0, motivoVoltaCpu = tel?.motivoVoltaCpu,
                        tokensGerados = tel?.tokensGerados ?: 0,
                        loopAbortado = tel?.loopAbortado ?: false, truncado = tel?.truncado ?: false,
                        thermalStatus = th.thermalStatus, headroom = th.headroom, skinC = skin,
                        rota = rota, terminal = "NO_SPEECH", motivo = r.reason,
                    )
                }
                is LiveChunkResult.Failed -> Asw6bDecode(
                    decodeS = decodeS, thermalStatus = th.thermalStatus, headroom = th.headroom,
                    skinC = skin, rota = rota, terminal = "FAILED", erro = r.reason,
                )
                is LiveChunkResult.Cancelled -> Asw6bDecode(
                    decodeS = decodeS, thermalStatus = th.thermalStatus, headroom = th.headroom,
                    skinC = skin, rota = rota, terminal = "CANCELLED", erro = r.reason,
                )
            }
        }
    }

    /** Pele: procura uma zona térmica de tipo skin/shell; `null` se o aparelho não expõe. */
    fun readSkinC(): Double? {
        val root = File("/sys/class/thermal")
        val zones = root.listFiles() ?: return null
        for (dir in zones.sortedBy { it.name }) {
            if (!dir.name.startsWith("thermal_zone")) continue
            val type = runCatching { File(dir, "type").readText().trim().lowercase() }.getOrNull() ?: continue
            if (!type.contains("skin") && !type.contains("shell")) continue
            val raw = runCatching { File(dir, "temp").readText().trim().toDouble() }.getOrNull() ?: continue
            return when {
                raw > 1000.0 -> raw / 1000.0
                raw > 100.0 -> raw / 10.0
                else -> raw
            }
        }
        return null
    }

    private fun esperarDescanso(
        context: Context,
        baseHeadroom: Double?,
        opts: Opcoes,
        log: (String, Map<String, Any?>) -> Unit,
    ): String? {
        val start = SystemClock.elapsedRealtime()
        var polls = 0
        while (true) {
            val th = LiveThermalAndroid.read(context)
            val skin = readSkinC()
            polls++
            val statusOk = th.thermalStatus == 0
            val skinOk = skin == null || skin <= opts.skinMaxC
            val headroomOk = baseHeadroom == null || th.headroom == null ||
                th.headroom <= baseHeadroom + opts.headroomTol
            if (statusOk && skinOk && headroomOk) {
                log(
                    "asw6b_rest_ok",
                    mapOf(
                        "polls" to polls, "wait_ms" to (SystemClock.elapsedRealtime() - start),
                        "thermal_status" to th.thermalStatus, "headroom" to th.headroom, "skin_c" to skin,
                    ),
                )
                return null
            }
            if (SystemClock.elapsedRealtime() - start >= opts.restMaxMs) {
                log(
                    "asw6b_rest_timeout",
                    mapOf(
                        "polls" to polls, "wait_ms" to (SystemClock.elapsedRealtime() - start),
                        "thermal_status" to th.thermalStatus, "headroom" to th.headroom,
                        "base_headroom" to baseHeadroom, "skin_c" to skin,
                    ),
                )
                return "descanso_timeout thermal=${th.thermalStatus} headroom=${th.headroom} base=${baseHeadroom} skin=${skin}"
            }
            if (polls % 4 == 1) {
                log(
                    "asw6b_rest_check",
                    mapOf(
                        "polls" to polls, "thermal_status" to th.thermalStatus,
                        "headroom" to th.headroom, "base_headroom" to baseHeadroom, "skin_c" to skin,
                    ),
                )
            }
            Thread.sleep(opts.restPollMs)
        }
    }

    /** SHA-256 hexadecimal de um ponteiro pequeno (recibo do active). */
    internal fun sha256Hex(bytes: ByteArray): String {
        val dig = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(dig.size * 2)
        for (b in dig) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /**
     * ASW7E4 §2.2 — lê o ponteiro `active` EXATO antes do P8 (null se ausente).
     * A restauração usa [restoreActivePointer] no fim, inclusive em erro.
     */
    internal fun snapshotActivePointer(root: File): ByteArray? {
        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        return if (active.isFile) active.readBytes() else null
    }

    /**
     * ASW7E4 §2.2 — devolve o ponteiro `active` byte a byte ao estado anterior
     * (ou o remove se não existia). Devolve `null` quando confere; senão o motivo.
     */
    internal fun restoreActivePointer(root: File, original: ByteArray?): String? {
        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        if (original == null) {
            if (active.exists() && !active.delete()) return "não foi possível remover o active criado"
            return if (active.exists()) "active ainda existe" else null
        }
        if (!WhisperOrtAtomicFileStore().write(active, original)) return "write atômico do active falhou"
        val back = runCatching { active.readBytes() }.getOrNull()
        return if (back != null && back.contentEquals(original)) null else "active restaurado difere byte a byte"
    }

    /**
     * ASW7E4 §2.2 — antes do P8, ativa o pacote JÁ INSTALADO do modelo pedido
     * (`ativar` não baixa nada). Refusa explicitamente quando o modelo não tem
     * versão íntegra: o chamador registra `NAO_MEDIDO` com o motivo.
     */
    internal fun ativarPacoteInstalado(
        root: File,
        model: String,
    ): WhisperOrtPackageInstaller.Outcome = WhisperOrtPackageInstaller.ativar(
        root,
        WhisperOrtModelCatalog.identity(model),
        WhisperOrtModelCatalog.conjuntoPara(model),
    )

    /**
     * Executa a coleta inteira: confere o SHA do PCM, prepara os decoders dos
     * caminhos presentes, roda os lotes com descanso e registra o resultado.
     */
    internal fun executar(
        context: Context,
        manifestFile: File,
        pcmFile: File,
        outFile: File,
        opts: Opcoes = Opcoes(),
        log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
    ): Resultado {
        if (!manifestFile.isFile) {
            return Resultado(false, "manifest_ausente:${manifestFile.path}", 0, 0, 0, 0, "", null, 0, null)
        }
        if (!pcmFile.isFile) {
            return Resultado(false, "pcm_ausente:${pcmFile.path}", 0, 0, 0, 0, "", null, 0, null)
        }
        val pcm = pcmFile.readBytes()
        if (pcm.isEmpty() || pcm.size % 2 != 0) {
            return Resultado(false, "pcm_invalido:${pcm.size}", 0, 0, 0, 0, "", null, 0, null)
        }
        val pcmSha = Asw6bPcm16.sha256Hex(pcm)
        val text = manifestFile.readText(Charsets.UTF_8)
        val mjson = runCatching { JSONObject(text) }.getOrNull()
            ?: return Resultado(false, "manifest_json_invalido", 0, 0, 0, 0, pcmSha, null, 0, null)
        val esperado = mjson.optString("pcm_sha256", "")
        if (esperado.isNotBlank() && esperado != pcmSha) {
            return Resultado(false, "pcm_sha_divergente:$pcmSha!=${esperado.take(64)}", 0, 0, 0, 0, pcmSha, null, 0, null)
        }
        val keys = try {
            Asw6bManifest.parse(text, pcm.size)
        } catch (t: Throwable) {
            return Resultado(false, "manifest_invalido:${t.message}", 0, 0, 0, 0, pcmSha, null, 0, null)
        }
        val base = LiveThermalAndroid.read(context)
        val baseSkin = readSkinC()
        log(
            "asw6b_base",
            mapOf(
                "chaves" to keys.size, "pcm_sha256" to pcmSha, "pcm_bytes" to pcm.size,
                "thermal_status" to base.thermalStatus, "headroom" to base.headroom, "skin_c" to baseSkin,
                "threads" to opts.threads, "min_rest_ms" to opts.minRestMs, "rest_max_ms" to opts.restMaxMs,
            ),
        )
        val decoder = DeviceDecoder(context, opts)
        // ASW7E4 §2.2 — P8 com pacote já instalado: ativa o modelo pedido e
        // devolve o ponteiro `active` byte a byte no fim, inclusive em erro.
        val root = File(context.filesDir, "ort-model")
        val originalActive = snapshotActivePointer(root)
        val originalSha = originalActive?.let { sha256Hex(it) }
        try {
            val ativacao = try {
                ativarPacoteInstalado(root, opts.model)
            } catch (t: Throwable) {
                WhisperOrtPackageInstaller.Outcome.Refused(
                    "EXCECAO",
                    "${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                )
            }
            val ativacaoLabel = when (ativacao) {
                is WhisperOrtPackageInstaller.Outcome.Ready -> "Ready"
                is WhisperOrtPackageInstaller.Outcome.Refused -> "Refused:${ativacao.reason}"
            }
            val ativacaoMotivo = (ativacao as? WhisperOrtPackageInstaller.Outcome.Refused)
                ?.let { "${it.reason}: ${it.detail}" }
            log(
                "asw6b_ativar",
                mapOf(
                    "model" to opts.model,
                    "outcome" to ativacaoLabel,
                    "motivo" to ativacaoMotivo,
                    "active_antes_sha256" to originalSha,
                    "active_antes_ausente" to (originalActive == null),
                    "active_depois_sha256" to snapshotActivePointer(root)?.let { sha256Hex(it) },
                ),
            )
            if (ativacao is WhisperOrtPackageInstaller.Outcome.Refused) {
                return Resultado(
                    false,
                    "NAO_MEDIDO: ativar(${opts.model}): ${ativacao.reason}: ${ativacao.detail}",
                    0, 0, 0, keys.size, pcmSha, base.headroom, base.thermalStatus, baseSkin,
                )
            }
            val t0 = SystemClock.elapsedRealtime()
            try {
                decoder.preparar(keys.map { it.caminho }.toSet())
            } catch (t: Throwable) {
                log("asw6b_prepare_falhou", mapOf("erro" to "${t.javaClass.simpleName}: ${t.message}"))
                return Resultado(
                    false,
                    "prepare_falhou:${t.message}",
                    0, 0, 0, keys.size, pcmSha, base.headroom, base.thermalStatus, baseSkin,
                )
            }
            log("asw6b_prepare_ok", mapOf("ms" to (SystemClock.elapsedRealtime() - t0)))
            var lastBlockEnd = 0L
            val col = Asw6bCollection(pcm, pcmSha, keys, outFile)
            val r = col.run(
                decoder = decoder,
                beforeBlock = { bloco, pendentes ->
                    log(
                        "asw6b_block_start",
                        mapOf(
                            "bloco" to bloco, "pendentes" to pendentes.size,
                            "caminho" to (pendentes.map { it.caminho }.distinct().joinToString(",")),
                        ),
                    )
                    if (lastBlockEnd > 0L) {
                        val falta = opts.minRestMs - (SystemClock.elapsedRealtime() - lastBlockEnd)
                        if (falta > 0L) Thread.sleep(falta)
                    }
                    esperarDescanso(context, base.headroom, opts, log)
                },
                afterBlock = { bloco ->
                    lastBlockEnd = SystemClock.elapsedRealtime()
                    log("asw6b_block_end", mapOf("bloco" to bloco, "ts" to lastBlockEnd))
                },
                abortReason = { k, d ->
                    when {
                        d.terminal == "FAILED" || d.terminal == "CANCELLED" ->
                            "terminal_inesperado:${d.terminal}:${d.erro ?: ""}"
                        d.voltasCpu > 0 || d.passosCpu > 0 || d.motivoVoltaCpu != null ->
                            "volta_cpu_inesperada:${d.motivoVoltaCpu ?: "voltas=${d.voltasCpu},passos_cpu=${d.passosCpu}"}"
                        d.thermalStatus >= 3 -> "thermal_status_3"
                        else -> null
                    }
                },
            )
            val thFim = LiveThermalAndroid.read(context)
            val skinFim = readSkinC()
            val ok = r.remaining == 0 && r.abortedReason == null
            log(
                "asw6b_coleta_done",
                mapOf(
                    "ok" to ok, "motivo" to r.abortedReason, "decoded" to r.decoded, "skipped" to r.skipped,
                    "blocks_run" to r.blocksRun, "remaining" to r.remaining,
                    "thermal_final" to thFim.thermalStatus, "headroom_final" to thFim.headroom, "skin_final" to skinFim,
                    "out" to outFile.absolutePath,
                ),
            )
            return Resultado(
                ok = ok, motivo = r.abortedReason, decoded = r.decoded, skipped = r.skipped,
                blocksRun = r.blocksRun, remaining = r.remaining, pcmSha256 = pcmSha,
                headroomInicial = base.headroom, thermalFinal = thFim.thermalStatus, skinFinal = skinFim,
            )
        } finally {
            val restoreError = restoreActivePointer(root, originalActive)
            val afterSha = runCatching { snapshotActivePointer(root)?.let { sha256Hex(it) } }.getOrNull()
            log(
                "asw6b_active_restore",
                mapOf(
                    "ok" to (restoreError == null),
                    "erro" to restoreError,
                    "active_antes_sha256" to originalSha,
                    "active_depois_sha256" to afterSha,
                    "ausente_antes" to (originalActive == null),
                    "ausente_depois" to (afterSha == null),
                ),
            )
        }
    }
}
