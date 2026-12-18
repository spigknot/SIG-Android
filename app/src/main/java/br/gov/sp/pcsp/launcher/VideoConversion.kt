package br.gov.sp.pcsp.launcher

import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Regras de conversão MP4; não sondam arquivos nem executam FFmpeg. */
object VideoConversion {
    /** Índices absolutos do primeiro vídeo real e primeiro áudio. Taxas em bit/s, SAR antes da rotação. */
    data class Meta(
        val width: Int, val height: Int, val videoIndex: Int, val videoCodec: String,
        val audioIndex: Int? = null, val audioCodec: String? = null, val durationMs: Long? = null,
        val sizeBytes: Long? = null, val videoBps: Long? = null, val audioBps: Long? = null,
        val fps: Double? = null, val sar: Double = 1.0, val rotation: Int = 0,
        val format: String = "", val totalBps: Long? = null
    )

    /** Dimensões de exibição após SAR e rotação. A aresta nula representa o raster original. */
    data class Resolution(val shortEdge: Int?, val width: Int, val height: Int)

    fun resolutions(meta: Meta): List<Resolution> {
        require(meta.width > 0 && meta.height > 0 && meta.rotation % 90 == 0) { "Geometria de vídeo não suportada." }
        val sar = meta.sar.takeIf { it.isFinite() && it > 0 } ?: 1.0
        val landscapeWidth = (meta.width * sar).roundToInt().coerceAtLeast(1)
        val swapped = meta.rotation % 180 != 0
        val width = if (swapped) meta.height else landscapeWidth
        val height = if (swapped) landscapeWidth else meta.height
        val short = minOf(width, height)
        return buildList {
            add(Resolution(null, width, height))
            for (edge in listOf(2160, 1440, 1080, 720, 480, 360, 240)) {
                if (edge >= short) continue
                fun scale(n: Int) = ((n.toDouble() * edge / short / 2).roundToInt() * 2).coerceAtLeast(2)
                val w = scale(width); val h = scale(height)
                // Não aumentar o raster codificado apenas para normalizar pixels anamórficos.
                if (w <= (if (swapped) meta.height else meta.width) && h <= (if (swapped) meta.width else meta.height)) {
                    add(Resolution(edge, w, h))
                }
            }
        }
    }

    enum class Codec(val stream: String) { H264("h264"), HEVC("hevc") }
    enum class Audio(val bps: Long?) { COPY(null), AAC96(96_000), AAC128(128_000), AAC192(192_000), NONE(0) }
    enum class Speed { FAST, BALANCED, SLOW }
    enum class Preset { CURRENT, SHARE, BALANCED, MAXIMUM }

    /** Fator aplicado sobre o teto de saída quando o bitrate está em Automático (`videoBps == null`). */
    enum class AutoProfile(val factor: Double) {
        ORIGINAL(1.0),
        BALANCED(0.65),
        COMPACT(0.45),
        MAXIMUM(0.28)
    }

    /** Encoders sondados no dispositivo (hardware prioritário + fallback CPU). Um codec sem encoder ainda pode ser remultiplexado. */
    data class Caps(
        val h264: String? = null,
        val hevc: String? = null,
        val aac: Boolean = false,
        val h264Fallback: String? = null,
        val hevcFallback: String? = null
    ) {
        fun encoder(codec: Codec): String? = when (codec) {
            Codec.H264 -> h264?.takeIf { it in H264_ENCODERS }
            Codec.HEVC -> hevc?.takeIf { it in HEVC_ENCODERS }
        }

        fun fallbackEncoder(codec: Codec): String? = when (codec) {
            Codec.H264 -> h264Fallback?.takeIf { it in H264_ENCODERS && it != encoder(codec) }
            Codec.HEVC -> hevcFallback?.takeIf { it in HEVC_ENCODERS && it != encoder(codec) }
        }

        /** Promove o encoder de fallback (CPU) a principal para uma nova tentativa após falha de hardware. */
        fun withFallback(codec: Codec): Caps? {
            val fallback = fallbackEncoder(codec) ?: return null
            return when (codec) {
                Codec.H264 -> copy(h264 = fallback, h264Fallback = null)
                Codec.HEVC -> copy(hevc = fallback, hevcFallback = null)
            }
        }

        companion object {
            private val H264_ENCODERS = setOf("h264_mediacodec", "libx264")
            private val HEVC_ENCODERS = setOf("hevc_mediacodec", "libx265")
        }
    }

    /** Resolve encoders priorizando aceleração por hardware (MediaCodec) com fallback automático para CPU (`libx*`). */
    fun resolveCaps(
        availableEncoders: Set<String>,
        hardwareH264Ready: Boolean,
        hardwareHevcReady: Boolean
    ): Caps {
        val hwH264 = "h264_mediacodec".takeIf { hardwareH264Ready && it in availableEncoders }
        val swH264 = "libx264".takeIf { it in availableEncoders }
        val hwHevc = "hevc_mediacodec".takeIf { hardwareHevcReady && it in availableEncoders }
        val swHevc = "libx265".takeIf { it in availableEncoders }
        return Caps(
            h264 = hwH264 ?: swH264,
            hevc = hwHevc ?: swHevc,
            aac = "aac" in availableEncoders,
            h264Fallback = if (hwH264 != null) swH264 else null,
            hevcFallback = if (hwHevc != null) swHevc else null
        )
    }

    /** null em aresta e FPS mantém o valor original; `videoBps == null` significa Automático (recalculado pela saída). */
    data class Config(
        val codec: Codec,
        val shortEdge: Int? = null,
        val fps: Int? = null,
        val videoBps: Long? = null,
        val audio: Audio = Audio.NONE,
        val speed: Speed = Speed.BALANCED,
        val autoProfile: AutoProfile = AutoProfile.ORIGINAL,
        val customWidth: Int? = null,
        val customHeight: Int? = null,
        val customValues: Boolean = false
    )

    const val MIN_CUSTOM_DIMENSION = 16
    const val MAX_CUSTOM_DIMENSION = 7680
    const val MIN_CUSTOM_FPS = 1
    const val MAX_CUSTOM_FPS = 240
    const val MIN_CUSTOM_VIDEO_KBPS = 1L
    const val MAX_CUSTOM_VIDEO_KBPS = 500_000L
    const val MIN_CUSTOM_VIDEO_BPS = MIN_CUSTOM_VIDEO_KBPS * 1000L
    const val MAX_CUSTOM_VIDEO_BPS = MAX_CUSTOM_VIDEO_KBPS * 1000L
    const val MIN_PARALLEL_DURATION_MS = 1_000L
    const val PARALLEL_VIDEO_TIMESCALE = 90_000

    private val PROGRESS_OUT_TIME_REGEX = Regex("out_time=([0-9]+:[0-9]{2}:[0-9]{2}(?:\\.[0-9]+)?)")

    /** Configuração do modo paralelo por keyframes (inspirado na ferramenta Girar vídeo). */
    data class ParallelConfig(
        val enabled: Boolean = false,
        val requestedSegments: Int? = null
    )

    fun defaultParallelSegments(availableProcessors: Int): Int =
        (availableProcessors - 1).coerceAtLeast(1)

    fun resolveTargetSegments(parallel: ParallelConfig, availableProcessors: Int): Int =
        (parallel.requestedSegments?.takeIf { it > 0 } ?: defaultParallelSegments(availableProcessors))
            .coerceAtLeast(1)

    /** Indica se a configuração atual envolve recodificação de vídeo elegível ao modo paralelo. */
    fun isParallelEligible(meta: Meta, caps: Caps, config: Config): Boolean =
        !copiesVideo(meta, config) &&
            caps.encoder(config.codec) != null &&
            (meta.durationMs ?: 0L) >= MIN_PARALLEL_DURATION_MS

    /** Indica se a conversão deve usar o pipeline paralelo com os parâmetros atuais. */
    fun canUseParallel(
        meta: Meta,
        caps: Caps,
        config: Config,
        parallel: ParallelConfig,
        availableProcessors: Int
    ): Boolean = parallel.enabled &&
        isParallelEligible(meta, caps, config) &&
        resolveTargetSegments(parallel, availableProcessors) >= 2

    /** Threads de decodificação/codificação por trecho no modo paralelo (evita contenção em 12–15 workers). */
    fun parallelWorkerThreads(encoder: String, availableProcessors: Int, workerCount: Int): Int {
        if (encoder.endsWith("_mediacodec")) return 1
        return (availableProcessors.coerceAtLeast(1) / workerCount.coerceAtLeast(1)).coerceIn(1, 4)
    }

    /** Seleciona até `targetSegments - 1` keyframes (em segundos) mais próximos da divisão uniforme. */
    fun selectKeyframeSplitPoints(
        keyframesMs: List<Long>,
        durationMs: Long,
        targetSegments: Int
    ): List<Double> {
        if (targetSegments <= 1 || durationMs <= 200L) return emptyList()
        val usable = keyframesMs
            .asSequence()
            .filter { it > 100L && it < durationMs - 100L }
            .distinct()
            .sorted()
            .toList()
        if (usable.isEmpty()) return emptyList()
        if (usable.size <= targetSegments - 1) {
            return usable.map { it / 1000.0 }
        }
        val segmentDurationMs = durationMs / targetSegments.toDouble()
        val used = HashSet<Long>(targetSegments)
        val selected = ArrayList<Long>(targetSegments - 1)
        for (i in 1 until targetSegments) {
            val targetMs = segmentDurationMs * i
            val best = usable
                .asSequence()
                .filter { it !in used }
                .minByOrNull { abs(it - targetMs) }
            if (best != null) {
                used += best
                selected += best
            }
        }
        return selected.sorted().map { it / 1000.0 }
    }

    /** Interpreta `out_time=HH:MM:SS.mmm` emitido por `-progress pipe:1`. */
    fun parseFfmpegProgressTimeMs(text: String): Long? {
        val match = PROGRESS_OUT_TIME_REGEX.findAll(text).lastOrNull() ?: return null
        val parts = match.groupValues[1].split(":")
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val secondsAndFraction = parts[2].split(".", limit = 2)
        val seconds = secondsAndFraction[0].toLongOrNull() ?: return null
        val millis = secondsAndFraction.getOrNull(1)
            ?.take(3)
            ?.padEnd(3, '0')
            ?.toLongOrNull()
            ?: 0L
        return (((hours * 60L + minutes) * 60L + seconds) * 1000L) + millis
    }

    /** Resultado da validação dos campos digitados na janela Custom. */
    data class CustomInputResult(
        val customWidth: Int?,
        val customHeight: Int?,
        val fps: Int?,
        val videoBps: Long?,
        val widthError: String? = null,
        val heightError: String? = null,
        val fpsError: String? = null,
        val bitrateError: String? = null
    ) {
        val isValid: Boolean
            get() = widthError == null && heightError == null && fpsError == null && bitrateError == null
    }

    /** Valida largura, altura, FPS e bitrate (kbps) informados livremente pelo usuário. */
    fun parseCustomInputs(
        widthText: String,
        heightText: String,
        fpsText: String,
        bitrateKbpsText: String
    ): CustomInputResult {
        val wTrim = widthText.trim()
        val hTrim = heightText.trim()
        val fpsTrim = fpsText.trim()
        val rateTrim = bitrateKbpsText.trim()

        var wOut: Int? = null
        var hOut: Int? = null
        var wErr: String? = null
        var hErr: String? = null
        if (wTrim.isNotEmpty() || hTrim.isNotEmpty()) {
            if (wTrim.isEmpty()) wErr = "Informe a largura."
            if (hTrim.isEmpty()) hErr = "Informe a altura."
            if (wTrim.isNotEmpty()) {
                val w = wTrim.toIntOrNull()
                when {
                    w == null || w !in MIN_CUSTOM_DIMENSION..MAX_CUSTOM_DIMENSION ->
                        wErr = "Informe um valor entre $MIN_CUSTOM_DIMENSION e $MAX_CUSTOM_DIMENSION."
                    w % 2 != 0 -> wErr = "Use um número par (ex.: ${w - 1} ou ${w + 1})."
                    else -> wOut = w
                }
            }
            if (hTrim.isNotEmpty()) {
                val h = hTrim.toIntOrNull()
                when {
                    h == null || h !in MIN_CUSTOM_DIMENSION..MAX_CUSTOM_DIMENSION ->
                        hErr = "Informe um valor entre $MIN_CUSTOM_DIMENSION e $MAX_CUSTOM_DIMENSION."
                    h % 2 != 0 -> hErr = "Use um número par (ex.: ${h - 1} ou ${h + 1})."
                    else -> hOut = h
                }
            }
        }

        var fpsOut: Int? = null
        var fpsErr: String? = null
        if (fpsTrim.isNotEmpty()) {
            val f = fpsTrim.toIntOrNull()
            if (f == null || f !in MIN_CUSTOM_FPS..MAX_CUSTOM_FPS) {
                fpsErr = "Informe um valor entre $MIN_CUSTOM_FPS e $MAX_CUSTOM_FPS."
            } else {
                fpsOut = f
            }
        }

        var bpsOut: Long? = null
        var rateErr: String? = null
        if (rateTrim.isNotEmpty()) {
            val k = rateTrim.toLongOrNull()
            if (k == null || k !in MIN_CUSTOM_VIDEO_KBPS..MAX_CUSTOM_VIDEO_KBPS) {
                rateErr = "Informe um valor entre $MIN_CUSTOM_VIDEO_KBPS e $MAX_CUSTOM_VIDEO_KBPS kbps."
            } else {
                bpsOut = k * 1000L
            }
        }

        return CustomInputResult(wOut, hOut, fpsOut, bpsOut, wErr, hErr, fpsErr, rateErr)
    }

    /** Traduz o `format_name` bruto do FFprobe (ex.: `mov,mp4,3gp,3g2,mj2`) para um rótulo amigável de contêiner. */
    fun formatContainerName(formatName: String, fileName: String = ""): String {
        val ext = fileName.substringAfterLast('.', "").trim().lowercase(Locale.ROOT)
        val tokens = formatName.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return if (ext.isNotEmpty()) ext.uppercase(Locale.ROOT) else "desconhecido"
        return when {
            "mp4" in tokens || "mov" in tokens -> when (ext) {
                "mov" -> "MOV"
                "m4v" -> "M4V"
                "3gp" -> "3GP"
                "3g2" -> "3G2"
                "mj2" -> "MJ2"
                "mp4" -> "MP4"
                else -> if ("mp4" in tokens) "MP4" else "MOV"
            }
            "matroska" in tokens || "webm" in tokens -> when (ext) {
                "webm" -> "WebM"
                "mkv", "mka", "mks" -> "MKV"
                else -> if ("webm" in tokens && "matroska" !in tokens) "WebM" else "MKV"
            }
            "avi" in tokens -> "AVI"
            "mpegts" in tokens -> "MPEG-TS"
            "flv" in tokens -> "FLV"
            "ogg" in tokens -> "OGG"
            "asf" in tokens -> if (ext == "wmv") "WMV" else "ASF"
            "mpeg" in tokens -> "MPEG"
            ext.isNotEmpty() && ext in tokens -> ext.uppercase(Locale.ROOT)
            else -> tokens.first().uppercase(Locale.ROOT)
        }
    }

    /** Resolução alvo efetiva, respeitando dimensões customizadas quando informadas. */
    fun targetResolution(meta: Meta, config: Config): Resolution =
        if (config.customWidth != null && config.customHeight != null) {
            Resolution(null, config.customWidth, config.customHeight)
        } else {
            resolutions(meta).first { it.shortEdge == config.shortEdge }
        }

    fun codecs(meta: Meta, caps: Caps): List<Codec> = Codec.values().filter {
        caps.encoder(it) != null || meta.videoCodec.equals(it.stream, true)
    }

    fun audioOptions(meta: Meta, caps: Caps): List<Audio> = Audio.values().filter {
        when (it) {
            Audio.NONE -> true
            Audio.COPY -> meta.audioIndex != null && meta.audioCodec.equals("aac", true)
            else -> meta.audioIndex != null && caps.aac
        }
    }

    /** Mantém H.264 como padrão absoluto; jamais escolhe encoder HEVC automaticamente. */
    fun defaultCodec(meta: Meta, caps: Caps): Codec = when {
        caps.encoder(Codec.H264) != null -> Codec.H264
        meta.videoCodec.equals(Codec.H264.stream, true) -> Codec.H264
        meta.videoCodec.equals(Codec.HEVC.stream, true) -> Codec.HEVC
        else -> throw IllegalArgumentException("Nenhum encoder H.264 compatível com MP4 disponível.")
    }

    /** Preserva o áudio original sem recodificar quando AAC; usa AAC 128 kbps apenas se incompatível com MP4. */
    fun defaultAudio(meta: Meta, caps: Caps): Audio {
        val options = audioOptions(meta, caps)
        return when {
            Audio.COPY in options -> Audio.COPY
            Audio.AAC128 in options -> Audio.AAC128
            else -> options.first()
        }
    }

    fun copiesVideo(meta: Meta, config: Config): Boolean = meta.videoCodec.equals(config.codec.stream, true) &&
        config.shortEdge == null && config.customWidth == null && config.customHeight == null &&
        config.fps == null && config.videoBps == null &&
        config.autoProfile == AutoProfile.ORIGINAL

    private fun assumedAudioBps(meta: Meta): Long = if (meta.audioIndex == null) 0 else
        meta.audioBps?.takeIf { it > 0 } ?: 128_000L

    /** Na falta da sondagem do stream, desconta 1% de mux e o áudio da taxa global medida/inferida. */
    fun referenceBps(meta: Meta): Long? {
        meta.videoBps?.takeIf { it > 0 }?.let { return it }
        val duration = meta.durationMs?.takeIf { it > 0 }
        val total = meta.totalBps?.takeIf { it > 0 }?.toDouble() ?: if (duration != null)
            meta.sizeBytes?.takeIf { it > 0 }?.let { it * 8000.0 / duration } else null
        return total?.let { (it / 1.01 - assumedAudioBps(meta)).roundToLong().takeIf { rate -> rate > 0 } }
    }

    /** Teto coerente com resolução, FPS e codec de saída — sempre reage a reduções de resolução, FPS ou troca para HEVC. */
    private fun outputCeiling(meta: Meta, config: Config): Double {
        val sizes = resolutions(meta)
        val original = sizes.first()
        val target = targetResolution(meta, config)
        val origFps = meta.fps?.takeIf { it.isFinite() && it > 0 } ?: 30.0
        val outFps = config.fps?.toDouble() ?: origFps
        val density = if (config.codec == Codec.HEVC) 0.09 else 0.13
        val geometryCeiling = (target.width.toDouble() * target.height * outFps * density).coerceIn(64_000.0, 500_000_000.0)
        val reference = referenceBps(meta)?.toDouble() ?: return geometryCeiling
        val pixelRatio = ((target.width.toDouble() * target.height) / (original.width.toDouble() * original.height)).coerceIn(0.01, 1.0)
        val fpsRatio = (outFps / origFps).coerceIn(0.05, 1.0)
        val codecRatio = if (config.codec == Codec.HEVC && !meta.videoCodec.equals(Codec.HEVC.stream, true)) 0.70 else 1.0
        val scaledFromSource = reference * pixelRatio.pow(0.85) * fpsRatio.pow(0.75) * codecRatio
        return minOf(geometryCeiling, scaledFromSource).coerceAtLeast(1.0)
    }

    /** Bitrate automático calculado para a combinação atual de resolução, FPS, codec e perfil. */
    fun autoVideoBps(meta: Meta, config: Config): Long {
        val ceiling = outputCeiling(meta, config)
        val reference = referenceBps(meta)
        val maxAllowed = minOf(ceiling.roundToLong().coerceAtLeast(1L), reference ?: Long.MAX_VALUE)
        val floor = minOf(64_000L, maxAllowed)
        val raw = (ceiling * config.autoProfile.factor).coerceIn(floor.toDouble(), maxAllowed.toDouble())
        return if (raw < 10_000.0) raw.roundToLong().coerceIn(1L, maxAllowed)
        else ((raw / 10_000.0).roundToLong().coerceAtLeast(1L) * 10_000L).coerceIn(floor, maxAllowed)
    }

    /** Bitrate efetivo de vídeo usado na estimativa e na execução (`null` apenas ao copiar vídeo de taxa desconhecida). */
    fun effectiveVideoBps(meta: Meta, config: Config): Long? =
        config.videoBps ?: if (copiesVideo(meta, config)) referenceBps(meta) else autoVideoBps(meta, config)

    /** Alvos manuais em ordem decrescente; o primeiro item (`null`) representa Automático. */
    fun bitrates(meta: Meta, config: Config): List<Long?> {
        val ceiling = outputCeiling(meta, config)
        val reference = referenceBps(meta)
        val maxAllowed = minOf(ceiling.roundToLong().coerceAtLeast(1L), reference ?: Long.MAX_VALUE)
        return listOf(null) + listOf(0.90, 0.65, 0.45, 0.28).map { factor ->
            if (ceiling < 10_000.0) (ceiling * factor).roundToLong().coerceIn(1L, maxAllowed)
            else ((ceiling * factor / 10_000.0).roundToLong().coerceAtLeast(1L) * 10_000L).coerceAtMost(maxAllowed)
        }.distinct()
    }

    fun preset(meta: Meta, caps: Caps, preset: Preset): Config {
        val codec = defaultCodec(meta, caps)
        val options = audioOptions(meta, caps)
        val baseAudio = defaultAudio(meta, caps)
        val audio = when (preset) {
            Preset.MAXIMUM -> {
                val canKeepCompactCopy = Audio.COPY in options && (meta.audioBps?.let { it <= 96_000L } == true)
                if (!canKeepCompactCopy && Audio.AAC96 in options) Audio.AAC96 else baseAudio
            }
            else -> baseAudio
        }
        val copyOnly = Config(codec, audio = baseAudio, autoProfile = AutoProfile.ORIGINAL)
        if (caps.encoder(codec) == null) return copyOnly
        if (preset == Preset.CURRENT) return copyOnly
        val short = when (preset) {
            Preset.MAXIMUM -> 240
            Preset.SHARE -> 480
            Preset.BALANCED -> 720
            Preset.CURRENT -> Int.MAX_VALUE
        }
        val maxFps = when (preset) {
            Preset.MAXIMUM -> 15
            Preset.SHARE -> 24
            Preset.BALANCED -> 30
            Preset.CURRENT -> Int.MAX_VALUE
        }
        val autoProfile = when (preset) {
            Preset.MAXIMUM -> AutoProfile.MAXIMUM
            Preset.SHARE -> AutoProfile.COMPACT
            Preset.BALANCED -> AutoProfile.BALANCED
            Preset.CURRENT -> AutoProfile.ORIGINAL
        }
        val edge = resolutions(meta).firstOrNull { minOf(it.width, it.height) <= short }?.shortEdge
        val fps = if ((meta.fps ?: 0.0) <= maxFps) null else frameRates(meta).filterNotNull().firstOrNull { it <= maxFps }
        return Config(
            codec = codec,
            shortEdge = edge,
            fps = fps,
            videoBps = null,
            audio = audio,
            autoProfile = autoProfile
        )
    }

    /**
     * Fator de calibração do bitrate de vídeo na estimativa de tamanho quando a recodificação usa
     * MediaCodec (`*_mediacodec`), cujo controle de taxa costuma exceder `-b:v` em ~15–25%.
     * Mantém a monotonicidade mesmo em reduções suaves (ex.: 30 → 24 FPS).
     */
    private const val HARDWARE_VIDEO_ESTIMATE_FACTOR = 1.15

    /** Valores aproximados; economia negativa indica crescimento, null indica dados insuficientes. */
    data class Estimate(val bytes: Long?, val savedBytes: Long?, val savedPercent: Double?, val videoBps: Long? = null)

    fun estimate(meta: Meta, config: Config, caps: Caps? = null): Estimate {
        val video = effectiveVideoBps(meta, config)
        val audio = config.audio.bps ?: assumedAudioBps(meta)
        val hardwareRecode = !copiesVideo(meta, config) &&
            caps?.encoder(config.codec)?.endsWith("_mediacodec") == true
        val videoForSize = video?.let {
            if (hardwareRecode) it.toDouble() * HARDWARE_VIDEO_ESTIMATE_FACTOR else it.toDouble()
        }
        val bytes = meta.durationMs?.takeIf { it > 0 && videoForSize != null }?.let {
            ((videoForSize!! + audio) * it / 8000.0 * 1.01).roundToLong()
        }
        val original = meta.sizeBytes?.takeIf { it > 0 }
        val saved = if (original != null && bytes != null) original - bytes else null
        return Estimate(bytes, saved, saved?.let { 100.0 * it / original!! }, video)
    }

    private fun validateAndResolveSize(meta: Meta, config: Config): Resolution {
        val hasCustomSize = config.customWidth != null || config.customHeight != null
        val size = if (hasCustomSize) {
            val cw = config.customWidth
            val ch = config.customHeight
            require(
                cw != null && ch != null &&
                    cw in MIN_CUSTOM_DIMENSION..MAX_CUSTOM_DIMENSION && cw % 2 == 0 &&
                    ch in MIN_CUSTOM_DIMENSION..MAX_CUSTOM_DIMENSION && ch % 2 == 0
            ) { "Resolução customizada inválida." }
            Resolution(null, cw, ch)
        } else {
            requireNotNull(resolutions(meta).find { it.shortEdge == config.shortEdge }) { "Resolução indisponível." }
        }
        if (config.customValues) {
            require(config.fps == null || config.fps in MIN_CUSTOM_FPS..MAX_CUSTOM_FPS) { "FPS inválido." }
            require(config.videoBps == null || config.videoBps in MIN_CUSTOM_VIDEO_BPS..MAX_CUSTOM_VIDEO_BPS) {
                "Bitrate de vídeo inválido."
            }
        } else {
            require(config.fps in frameRates(meta)) { "FPS acima da origem ou indisponível." }
            val reference = referenceBps(meta)
            require(config.videoBps == null || config.videoBps > 0 && (reference == null || config.videoBps <= reference)) {
                "O alvo de bitrate deve ser positivo e não superar o original."
            }
        }
        return size
    }

    /** Argumentos separados para executeWithArguments, sem shell. A saída deve ser um temporário novo. */
    fun arguments(meta: Meta, caps: Caps, config: Config, input: String, output: String): List<String> {
        require(input.isNotBlank() && output.isNotBlank() && input != output) { "A saída deve ser diferente da entrada." }
        require(meta.videoIndex >= 0 && (meta.audioIndex == null || meta.audioIndex >= 0 && meta.audioIndex != meta.videoIndex))
        require(config.audio in audioOptions(meta, caps)) { "Modo de áudio indisponível." }
        val hasCustomSize = config.customWidth != null || config.customHeight != null
        val size = validateAndResolveSize(meta, config)
        return buildList {
            addAll(listOf("-hide_banner", "-nostdin", "-n", "-i", input, "-map", "0:${meta.videoIndex}"))
            if (config.audio != Audio.NONE) addAll(listOf("-map", "0:${meta.audioIndex}"))
            if (copiesVideo(meta, config)) addAll(listOf("-c:v", "copy")) else {
                val encoder = requireNotNull(caps.encoder(config.codec)) { "Recodificação indisponível para este codec." }
                val rate = requireNotNull(effectiveVideoBps(meta, config)) { "Bitrate de vídeo indisponível." }
                addAll(listOf("-c:v", encoder, "-b:v", rate.toString(), "-pix_fmt", "yuv420p"))
                if (encoder.startsWith("libx")) {
                    val speed = when (config.speed) { Speed.FAST -> "fast"; Speed.BALANCED -> "medium"; Speed.SLOW -> "slow" }
                    addAll(listOf("-preset", speed))
                }
                // O FFmpeg aplica a matriz de rotação antes de -vf; não girar uma segunda vez.
                val filters = mutableListOf<String>()
                if (config.shortEdge != null || hasCustomSize) {
                    filters += "scale=${size.width}:${size.height}"
                    filters += "setsar=1"
                } else if (meta.width % 2 != 0 || meta.height % 2 != 0) {
                    filters += "scale=max(2\\,trunc(iw/2)*2):max(2\\,trunc(ih/2)*2)"
                }
                config.fps?.let { filters += "fps=$it" }
                if (filters.isNotEmpty()) addAll(listOf("-vf", filters.joinToString(",")))
                if (config.fps == null) addAll(listOf("-fps_mode", "passthrough", "-enc_time_base", "-1"))
            }
            if (config.codec == Codec.HEVC) addAll(listOf("-tag:v", "hvc1"))
            when (config.audio) {
                Audio.NONE -> add("-an")
                Audio.COPY -> addAll(listOf("-c:a", "copy"))
                else -> addAll(listOf("-c:a", "aac", "-b:a", config.audio.bps.toString()))
            }
            addAll(listOf("-map_chapters", "-1", "-movflags", "+faststart", "-f", "mp4", output))
        }
    }

    /**
     * Argumentos completos passados ao FFmpeg (única fonte de verdade para pré-visualização e execução).
     * Mantém exatamente os argumentos de [arguments] e insere `-protocol_whitelist` antes de `-i` quando informado.
     */
    fun executionArguments(
        meta: Meta,
        caps: Caps,
        config: Config,
        input: String,
        output: String,
        protocolWhitelist: String? = null
    ): List<String> {
        val args = arguments(meta, caps, config, input, output).toMutableList()
        val whitelist = protocolWhitelist?.trim().orEmpty()
        if (whitelist.isNotEmpty()) {
            val inputFlagIndex = args.indexOf("-i")
            if (inputFlagIndex >= 0) {
                args.addAll(inputFlagIndex, listOf("-protocol_whitelist", whitelist))
            }
        }
        return args
    }

    /**
     * Argumentos da etapa 1 do modo paralelo: corta apenas a faixa de vídeo selecionada nos keyframes
     * (ou por `-segment_time` quando a varredura de keyframes não está disponível) sem recodificar.
     */
    fun parallelSplitArguments(
        meta: Meta,
        input: String,
        outputPattern: String,
        splitPointsSec: List<Double>,
        targetSegments: Int,
        protocolWhitelist: String? = null
    ): List<String> {
        require(input.isNotBlank() && outputPattern.isNotBlank()) { "Entrada e padrão de saída são obrigatórios." }
        require(meta.videoIndex >= 0) { "Índice de vídeo inválido." }
        val durationSec = (meta.durationMs ?: 1_000L).coerceAtLeast(1_000L) / 1000.0
        val safeTargets = targetSegments.coerceAtLeast(1)
        return buildList {
            addAll(listOf("-hide_banner", "-nostdin", "-y")) 
            addAll(listOf("-noautorotate", "-display_rotation:${meta.videoIndex}", "0"))
            val whitelist = protocolWhitelist?.trim().orEmpty()
            if (whitelist.isNotEmpty()) addAll(listOf("-protocol_whitelist", whitelist))
            addAll(listOf("-i", input, "-map", "0:${meta.videoIndex}", "-an", "-sn", "-dn", "-c:v", "copy", "-f", "segment"))
            if (splitPointsSec.isNotEmpty()) {
                val times = splitPointsSec.sorted().joinToString(",") { String.format(Locale.US, "%.3f", it) }
                addAll(listOf("-segment_times", times))
            } else {
                val segmentTime = (durationSec / safeTargets.toDouble()).coerceAtLeast(1.0)
                addAll(listOf("-segment_time", String.format(Locale.US, "%.1f", segmentTime)))
            }
            addAll(
                listOf(
                    "-reset_timestamps", "1",
                    "-segment_format", "matroska",
                    "-avoid_negative_ts", "make_zero",
                    outputPattern
                )
            )
        }
    }

    /**
     * Argumentos da etapa 2 do modo paralelo: converte um trecho MKV de vídeo para MP4 intermediário
     * com timebase fixo (90 kHz) para junção sem engasgos. O áudio entra uma única vez na junção final.
     */
    fun parallelSegmentArguments(
        meta: Meta,
        caps: Caps,
        config: Config,
        input: String,
        output: String,
        workerThreads: Int = 1
    ): List<String> {
        require(input.isNotBlank() && output.isNotBlank() && input != output) { "A saída deve ser diferente da entrada." }
        require(!copiesVideo(meta, config)) { "Cópia direta de vídeo não usa conversão paralela." }
        val encoder = requireNotNull(caps.encoder(config.codec)) { "Recodificação indisponível para este codec." }
        val rate = requireNotNull(effectiveVideoBps(meta, config)) { "Bitrate de vídeo indisponível." }
        val hasCustomSize = config.customWidth != null || config.customHeight != null
        val size = validateAndResolveSize(meta, config)
        val safeThreads = workerThreads.coerceAtLeast(1)
        return buildList {
            addAll(
                listOf(
                    "-hide_banner", "-nostdin", "-y",
                    "-stats_period", "0.1",
                    "-progress", "pipe:1",
                    "-nostats",
                    "-threads", safeThreads.toString(),
                    "-filter_threads", "1",
                    "-noautorotate",
                    "-display_rotation:v:0", "0",
                    "-i", input,
                    "-map", "0:v:0",
                    "-an", "-sn", "-dn"
                )
            )
            addAll(listOf("-c:v", encoder, "-b:v", rate.toString(), "-pix_fmt", "yuv420p"))
            if (encoder.startsWith("libx")) {
                val speed = when (config.speed) { Speed.FAST -> "fast"; Speed.BALANCED -> "medium"; Speed.SLOW -> "slow" }
                addAll(listOf("-preset", speed))
            } else if (encoder.endsWith("_mediacodec")) {
                val targetFps = (config.fps?.toDouble() ?: meta.fps?.takeIf { it.isFinite() && it > 0.0 } ?: 30.0)
                    .roundToInt()
                    .coerceIn(1, 120)
                addAll(listOf("-g", (targetFps * 2).coerceAtLeast(targetFps).toString()))
            }
            val filters = mutableListOf<String>()
            // Os trechos MKV foram cortados sem autorotação; materializamos a rotação original antes de scale/fps.
            filters += FfmpegMediaPolicies.physicalRotationFilters(meta.rotation)
            if (config.shortEdge != null || hasCustomSize) {
                filters += "scale=${size.width}:${size.height}"
                filters += "setsar=1"
            } else if (meta.width % 2 != 0 || meta.height % 2 != 0) {
                filters += "scale=max(2\\,trunc(iw/2)*2):max(2\\,trunc(ih/2)*2)"
            }
            config.fps?.let { filters += "fps=$it" }
            if (filters.isNotEmpty()) addAll(listOf("-vf", filters.joinToString(",")))
            if (config.fps == null) addAll(listOf("-fps_mode", "passthrough", "-enc_time_base", "-1"))
            if (config.codec == Codec.HEVC) addAll(listOf("-tag:v", "hvc1"))
            addAll(
                listOf(
                    "-video_track_timescale", PARALLEL_VIDEO_TIMESCALE.toString(),
                    "-avoid_negative_ts", "make_zero",
                    "-map_chapters", "-1",
                    "-f", "mp4",
                    output
                )
            )
        }
    }

    /**
     * Argumentos da etapa 3 do modo paralelo: concatena os trechos de vídeo convertidos e, quando houver
     * áudio selecionado, muxa/recodifica a faixa de áudio contínua da origem em um único passe sem estalos.
     */
    fun parallelConcatArguments(
        meta: Meta,
        caps: Caps,
        config: Config,
        concatListPath: String,
        audioSourceInput: String?,
        output: String,
        audioProtocolWhitelist: String? = null
    ): List<String> {
        require(concatListPath.isNotBlank() && output.isNotBlank()) { "Lista de trechos e saída são obrigatórias." }
        require(config.audio in audioOptions(meta, caps)) { "Modo de áudio indisponível." }
        val includeAudio = config.audio != Audio.NONE
        if (includeAudio) {
            require(meta.audioIndex != null && !audioSourceInput.isNullOrBlank()) {
                "Fonte de áudio indisponível para a junção final."
            }
        }
        return buildList {
            addAll(
                listOf(
                    "-hide_banner", "-nostdin", "-y",
                    "-f", "concat",
                    "-safe", "0",
                    "-i", concatListPath
                )
            )
            if (includeAudio) {
                val whitelist = audioProtocolWhitelist?.trim().orEmpty()
                if (whitelist.isNotEmpty()) addAll(listOf("-protocol_whitelist", whitelist))
                addAll(listOf("-i", audioSourceInput!!))
            }
            addAll(listOf("-map", "0:v:0"))
            if (includeAudio) addAll(listOf("-map", "1:${meta.audioIndex}", "-map_metadata", "1"))
            addAll(listOf("-c:v", "copy"))
            if (config.codec == Codec.HEVC) addAll(listOf("-tag:v", "hvc1"))
            when (config.audio) {
                Audio.NONE -> add("-an")
                Audio.COPY -> addAll(listOf("-c:a", "copy"))
                else -> addAll(listOf("-c:a", "aac", "-b:a", config.audio.bps.toString()))
            }
            addAll(
                listOf(
                    "-video_track_timescale", PARALLEL_VIDEO_TIMESCALE.toString(),
                    "-avoid_negative_ts", "make_zero",
                    "-map_chapters", "-1",
                    "-movflags", "+faststart",
                    "-f", "mp4",
                    output
                )
            )
        }
    }

    /**
     * Prepara a lista de argumentos reais para exibição em [FfmpegCommandPresenter], preservando a extensão
     * do arquivo de origem no argumento de `-i` (`inputOrdinal` = 0 para a 1ª entrada, 1 para a 2ª, etc.)
     * sem alterar nenhuma flag ou opção do comando.
     */
    fun displayArguments(arguments: List<String>, sourceDisplayName: String, inputOrdinal: Int = 0): List<String> {
        val cleanName = sourceDisplayName.trim()
        if (cleanName.isEmpty() || inputOrdinal < 0) return arguments
        var seen = 0
        for (index in arguments.indices) {
            if (arguments[index] == "-i") {
                if (seen == inputOrdinal) {
                    if (index + 1 >= arguments.size) return arguments
                    return arguments.toMutableList().apply { set(index + 1, cleanName) }
                }
                seen++
            }
        }
        return arguments
    }

    fun formatDecimal(value: Double): String =
        String.format(Locale.forLanguageTag("pt-BR"), "%.2f", value).trimEnd('0').trimEnd(',')

    fun formatBytes(bytes: Long?): String = when {
        bytes == null -> "indisponível"
        bytes >= 1_000_000_000L -> "${formatDecimal(bytes / 1e9)} GB"
        bytes >= 1_000_000L -> "${formatDecimal(bytes / 1e6)} MB"
        else -> "${formatDecimal(bytes / 1000.0)} kB"
    }

    fun formatDurationMs(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1000L
        val milliseconds = safeMs % 1000L
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3600L
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, milliseconds)
    }

    /** Formata as estatísticas reais ao final da conversão, seguindo o padrão das demais ferramentas FFmpeg. */
    fun formatStatistics(
        elapsedMs: Long,
        mediaDurationMs: Long?,
        originalSizeBytes: Long?,
        outputSizeBytes: Long,
        ffmpegSpeed: Double? = null,
        encoderUsed: String? = null,
        usedCpuFallback: Boolean = false,
        parallelSegments: Int? = null,
        parallelWorkers: Int? = null,
        usedSequentialFallback: Boolean = false
    ): String {
        val safeElapsedMs = elapsedMs.coerceAtLeast(1L)
        val safeOutputBytes = outputSizeBytes.coerceAtLeast(0L)
        val lines = mutableListOf<String>()
        lines += "Tempo de processamento: ${formatDurationMs(safeElapsedMs)}"
        if (mediaDurationMs != null && mediaDurationMs > 0L) {
            lines += "Mídia processada: ${formatDurationMs(mediaDurationMs)}"
            val efficiency = (mediaDurationMs / 1000.0) / (safeElapsedMs / 1000.0).coerceAtLeast(0.001)
            lines += "Eficiência: ${String.format(Locale.US, "%.2fx", efficiency)}"
        }
        if (ffmpegSpeed != null && ffmpegSpeed.isFinite() && ffmpegSpeed > 0.0) {
            lines += "Velocidade de processamento: ${String.format(Locale.US, "%.2fx", ffmpegSpeed)}"
        }
        if (originalSizeBytes != null && originalSizeBytes > 0L) {
            lines += "Tamanho original: ${formatBytes(originalSizeBytes)}"
        }
        lines += "Tamanho convertido: ${formatBytes(safeOutputBytes)}"
        if (originalSizeBytes != null && originalSizeBytes > 0L) {
            val diff = originalSizeBytes - safeOutputBytes
            val percent = abs(diff * 100.0 / originalSizeBytes)
            if (diff >= 0L) {
                lines += "Redução absoluta: ${formatBytes(diff)}"
                lines += "Redução percentual: ${formatDecimal(percent)}%"
            } else {
                lines += "Aumento absoluto: ${formatBytes(abs(diff))}"
                lines += "Aumento percentual: +${formatDecimal(percent)}%"
            }
        }
        val enc = encoderUsed?.trim().orEmpty()
        if (enc.isNotEmpty()) {
            val encLabel = when {
                enc == "copy" -> "copy (sem recodificar)"
                usedSequentialFallback && usedCpuFallback -> "$enc (fallback sequencial + CPU)"
                usedSequentialFallback -> "$enc (fallback sequencial)"
                usedCpuFallback -> "$enc (fallback automático para CPU)"
                else -> enc
            }
            lines += "Encoder: $encLabel"
        }
        if (parallelSegments != null && parallelSegments > 0 && parallelWorkers != null && parallelWorkers > 0) {
            lines += "Paralelo: $parallelSegments trechos ($parallelWorkers processos)"
        }
        return lines.joinToString("\n")
    }

    /** null preserva os timestamps, inclusive quando a cadência não é conhecida. */
    fun frameRates(meta: Meta): List<Int?> = listOf(null) + listOf(120, 60, 50, 30, 25, 24, 15)
        .filter { it < (meta.fps?.takeIf(Double::isFinite) ?: 0.0) }
}
