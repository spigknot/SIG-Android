package br.gov.sp.pcsp.launcher

import org.junit.Assert.*
import org.junit.Test

/** Contratos focais da conversão MP4, sem Android nem execução nativa. */
class VideoConversionTest {
    private val rules = VideoConversion
    private val source = VideoConversion.Meta(720, 576, 2, "h264", 3, "aac", 10_000, 2_000_000,
        1_500_000, 96_000, 29.97, 16.0 / 15, 90)
    private val hd60 = VideoConversion.Meta(1920, 1080, 0, "h264", 1, "aac", 60_000, 60_000_000,
        8_000_000, 128_000, 60.0)

    @Test fun resolveCapsPrefersHardwareWithCpuFallbackAndUsesCpuWhenHardwareFails() {
        val both = rules.resolveCaps(
            availableEncoders = setOf("h264_mediacodec", "libx264", "hevc_mediacodec", "libx265", "aac"),
            hardwareH264Ready = true,
            hardwareHevcReady = true
        )
        assertEquals("h264_mediacodec", both.encoder(VideoConversion.Codec.H264))
        assertEquals("libx264", both.fallbackEncoder(VideoConversion.Codec.H264))
        assertEquals("hevc_mediacodec", both.encoder(VideoConversion.Codec.HEVC))
        assertEquals("libx265", both.fallbackEncoder(VideoConversion.Codec.HEVC))
        assertTrue(both.aac)

        val cpuRetry = both.withFallback(VideoConversion.Codec.H264)
        assertNotNull(cpuRetry)
        assertEquals("libx264", cpuRetry!!.encoder(VideoConversion.Codec.H264))
        assertNull(cpuRetry.fallbackEncoder(VideoConversion.Codec.H264))

        val hwFailed = rules.resolveCaps(
            availableEncoders = setOf("h264_mediacodec", "libx264", "hevc_mediacodec", "aac"),
            hardwareH264Ready = false,
            hardwareHevcReady = false
        )
        assertEquals("libx264", hwFailed.encoder(VideoConversion.Codec.H264))
        assertNull(hwFailed.fallbackEncoder(VideoConversion.Codec.H264))
        assertNull(hwFailed.encoder(VideoConversion.Codec.HEVC))
    }

    @Test fun presetsNeverSelectHevcAutomaticallyWhileAdvancedOffersHevc() {
        val fullCaps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        VideoConversion.Preset.values().forEach { p ->
            assertEquals(VideoConversion.Codec.H264, rules.preset(hd60, fullCaps, p).codec)
            assertEquals(VideoConversion.Codec.H264, rules.preset(hd60.copy(videoCodec = "hevc"), fullCaps, p).codec)
        }
        assertEquals(listOf(VideoConversion.Codec.H264, VideoConversion.Codec.HEVC), rules.codecs(hd60, fullCaps))

        // Mesmo sem encoder H.264, um vídeo H.264 não troca automaticamente para HEVC.
        val hevcOnly = VideoConversion.Caps(h264 = null, hevc = "hevc_mediacodec", aac = true)
        VideoConversion.Preset.values().forEach { p ->
            val cfg = rules.preset(hd60, hevcOnly, p)
            assertEquals(VideoConversion.Codec.H264, cfg.codec)
            assertTrue(rules.copiesVideo(hd60, cfg))
        }
        assertTrue(VideoConversion.Codec.HEVC in rules.codecs(hd60, hevcOnly))
    }

    @Test fun currentPresetPreservesResolutionFpsAndOriginalAacAudioWithNonAacFallback() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val current = rules.preset(hd60, caps, VideoConversion.Preset.CURRENT)
        assertEquals(VideoConversion.Codec.H264, current.codec)
        assertNull(current.shortEdge)
        assertNull(current.fps)
        assertNull(current.videoBps)
        assertEquals(VideoConversion.Audio.COPY, current.audio)
        assertTrue(rules.copiesVideo(hd60, current))

        // Áudio incompatível com MP4 (ex.: Opus) cai automaticamente para AAC 128 kbps.
        val opusSource = hd60.copy(audioCodec = "opus")
        val currentOpus = rules.preset(opusSource, caps, VideoConversion.Preset.CURRENT)
        assertEquals(VideoConversion.Audio.AAC128, currentOpus.audio)

        // Vídeo sem áudio mantém Sem áudio.
        val silent = hd60.copy(audioIndex = null, audioCodec = null, audioBps = null)
        assertEquals(VideoConversion.Audio.NONE, rules.preset(silent, caps, VideoConversion.Preset.CURRENT).audio)
    }

    @Test fun changingFpsResolutionOrCodecInAutomaticModeUpdatesBitrateAndSizeEstimate() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val base = rules.preset(hd60, caps, VideoConversion.Preset.CURRENT)
        val baseEstimate = rules.estimate(hd60, base)

        // Reduzir FPS com bitrate Automático deve reduzir imediatamente bitrate e tamanho estimado.
        val fps30 = base.copy(fps = 30)
        val fps24 = base.copy(fps = 24)
        val fps15 = base.copy(fps = 15)
        val e30 = rules.estimate(hd60, fps30)
        val e24 = rules.estimate(hd60, fps24)
        val e15 = rules.estimate(hd60, fps15)
        assertTrue(e30.videoBps!! < baseEstimate.videoBps!!)
        assertTrue(e24.videoBps!! < e30.videoBps!!)
        assertTrue(e15.videoBps!! < e24.videoBps!!)
        assertTrue(e30.bytes!! < baseEstimate.bytes!!)
        assertTrue(e24.bytes!! < e30.bytes!!)
        assertTrue(e15.bytes!! < e24.bytes!!)

        // Mesmo em vídeo já comprimido (720p/1.5 Mbps), reduzir FPS continua baixando a estimativa.
        val lowBase = rules.preset(source, caps, VideoConversion.Preset.CURRENT)
        val low24 = rules.estimate(source, lowBase.copy(fps = 24))
        val low15 = rules.estimate(source, lowBase.copy(fps = 15))
        assertTrue(low24.bytes!! < rules.estimate(source, lowBase).bytes!!)
        assertTrue(low15.bytes!! < low24.bytes!!)

        // Reduzir resolução e trocar para HEVC também reduzem bitrate e tamanho.
        val res720 = rules.estimate(hd60, base.copy(shortEdge = 720))
        val res480 = rules.estimate(hd60, base.copy(shortEdge = 480))
        assertTrue(res720.bytes!! < baseEstimate.bytes!!)
        assertTrue(res480.bytes!! < res720.bytes!!)

        val hevcSame = rules.estimate(hd60, base.copy(codec = VideoConversion.Codec.HEVC))
        assertTrue(hevcSame.videoBps!! < baseEstimate.videoBps!!)
        assertTrue(hevcSame.bytes!! < baseEstimate.bytes!!)
    }

    @Test fun shortcutsReduceSizeProgressivelyAndUseAutomaticBitrate() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val current = rules.preset(hd60, caps, VideoConversion.Preset.CURRENT)
        val balanced = rules.preset(hd60, caps, VideoConversion.Preset.BALANCED)
        val share = rules.preset(hd60, caps, VideoConversion.Preset.SHARE)
        val maximum = rules.preset(hd60, caps, VideoConversion.Preset.MAXIMUM)

        listOf(current, balanced, share, maximum).forEach { cfg ->
            assertNull("Bitrate padrão deve ser Automático", cfg.videoBps)
            assertEquals(VideoConversion.Codec.H264, cfg.codec)
        }
        assertEquals(720, balanced.shortEdge)
        assertEquals(30, balanced.fps)
        assertEquals(VideoConversion.Audio.COPY, balanced.audio)
        assertEquals(480, share.shortEdge)
        assertEquals(24, share.fps)
        assertEquals(VideoConversion.Audio.COPY, share.audio)
        assertEquals(240, maximum.shortEdge)
        assertEquals(15, maximum.fps)
        assertEquals(VideoConversion.Audio.AAC96, maximum.audio)

        val eCurrent = rules.estimate(hd60, current).bytes!!
        val eBalanced = rules.estimate(hd60, balanced).bytes!!
        val eShare = rules.estimate(hd60, share).bytes!!
        val eMaximum = rules.estimate(hd60, maximum).bytes!!
        assertTrue(eBalanced < eCurrent)
        assertTrue(eShare < eBalanced)
        assertTrue(eMaximum < eShare)
    }

    @Test fun argumentsMapSelectedStreamsAndSeparateCopyFromAutomaticAndManualTargets() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264", "libx265")
        val config = VideoConversion.Config(VideoConversion.Codec.H264, audio = VideoConversion.Audio.COPY)
        fun args(c: VideoConversion.Config, activeCaps: VideoConversion.Caps = caps) =
            rules.arguments(source, activeCaps, c, "input video.mkv", "output.mp4")

        val remux = args(config)
        assertTrue(remux.windowed(2).containsAll(listOf(listOf("-i", "input video.mkv"), listOf("-map", "0:2"),
            listOf("-map", "0:3"), listOf("-c:v", "copy"), listOf("-c:a", "copy"))))
        assertFalse("-vf" in remux)
        assertFalse("-preset" in remux)

        val encodeHw = args(config.copy(codec = VideoConversion.Codec.HEVC, shortEdge = 480, audio = VideoConversion.Audio.NONE))
        assertTrue(encodeHw.windowed(2).containsAll(listOf(listOf("-c:v", "hevc_mediacodec"),
            listOf("-vf", "scale=480:640,setsar=1"), listOf("-fps_mode", "passthrough"), listOf("-tag:v", "hvc1"))))
        assertFalse("-preset" in encodeHw)
        assertTrue("-an" in encodeHw)

        val cpuCaps = caps.withFallback(VideoConversion.Codec.H264)!!
        val reduceCpu = args(config.copy(fps = 24, audio = VideoConversion.Audio.AAC96), cpuCaps)
        assertTrue(reduceCpu.windowed(2).containsAll(listOf(listOf("-c:v", "libx264"), listOf("-preset", "medium"),
            listOf("-vf", "fps=24"), listOf("-b:a", "96000"))))
        assertThrows(IllegalArgumentException::class.java) { args(config.copy(fps = 30)) }
    }

    @Test fun unknownSourceBitrateStillProducesValidAutomaticBitrateAndCopyOnlyFallbackWorks() {
        val caps = VideoConversion.Caps("h264_mediacodec", null, true, "libx264")
        val unknownRate = source.copy(videoBps = null, totalBps = null, sizeBytes = null, durationMs = null)
        val share = rules.preset(unknownRate, caps, VideoConversion.Preset.SHARE)
        val autoRate = rules.effectiveVideoBps(unknownRate, share)
        assertNotNull(autoRate)
        assertTrue(autoRate!! >= 64_000L)
        val args = rules.arguments(unknownRate, caps, share, "in.mkv", "out.mp4")
        assertTrue(args.windowed(2).contains(listOf("-b:v", autoRate.toString())))
        assertNull(rules.estimate(unknownRate, share).bytes)

        val copyOnly = rules.preset(source, VideoConversion.Caps(), VideoConversion.Preset.MAXIMUM)
        assertTrue(rules.copiesVideo(source, copyOnly))
        assertEquals(listOf(VideoConversion.Audio.NONE), rules.audioOptions(source.copy(audioCodec = "opus"), VideoConversion.Caps()))
    }

    @Test fun optionsRespectRotatedAnamorphicFrameAndFractionalCadence() {
        val sizes = rules.resolutions(source)
        assertEquals(VideoConversion.Resolution(null, 576, 768), sizes.first())
        assertEquals(VideoConversion.Resolution(480, 480, 640), sizes[1])
        assertEquals(listOf(null, 25, 24, 15), rules.frameRates(source))
        assertEquals(listOf<Int?>(null), rules.frameRates(source.copy(fps = null)))
    }

    @Test fun hardwareEstimateCalibratesOnlyMediaCodecRecodesAndPreservesMonotonicity() {
        val hwCaps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val cpuCaps = VideoConversion.Caps("libx264", "libx265", true)

        // Remux (copy) não recebe fator de calibração de hardware.
        val current = rules.preset(hd60, hwCaps, VideoConversion.Preset.CURRENT)
        assertEquals(rules.estimate(hd60, current).bytes, rules.estimate(hd60, current, hwCaps).bytes)
        assertEquals(rules.estimate(hd60, current).bytes, rules.estimate(hd60, current, cpuCaps).bytes)

        // Recodificação em hardware aumenta apenas o tamanho estimado (não o bitrate alvo); CPU fica inalterado.
        val balanced = rules.preset(hd60, hwCaps, VideoConversion.Preset.BALANCED)
        val estBase = rules.estimate(hd60, balanced)
        val estCpu = rules.estimate(hd60, balanced, cpuCaps)
        val estHw = rules.estimate(hd60, balanced, hwCaps)
        assertEquals(estBase.bytes, estCpu.bytes)
        assertEquals(estBase.videoBps, estHw.videoBps)
        assertTrue(estHw.bytes!! > estBase.bytes!!)

        // Mesmo com calibração HW, reduções suaves de FPS (30 -> 24 -> 15) em 720p já comprimido continuam decrescentes.
        val compact720 = VideoConversion.Meta(1280, 720, 0, "h264", 1, "aac", 12_000, 1_960_210,
            1_201_000, 96_000, 30.0)
        val cBase = rules.preset(compact720, hwCaps, VideoConversion.Preset.CURRENT)
        val eCurr = rules.estimate(compact720, cBase, hwCaps).bytes!!
        val e24 = rules.estimate(compact720, cBase.copy(fps = 24), hwCaps).bytes!!
        val e15 = rules.estimate(compact720, cBase.copy(fps = 15), hwCaps).bytes!!
        assertTrue("24 FPS ($e24) deve ficar abaixo de Atual ($eCurr)", e24 < eCurr)
        assertTrue("15 FPS ($e15) deve ficar abaixo de 24 FPS ($e24)", e15 < e24)
    }

    @Test fun balancedPresetOn720p30KeepsResolutionAndFpsWhileReducingBitrate() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val v720 = VideoConversion.Meta(1280, 720, 0, "h264", 1, "aac", 10_000, 3_308_007,
            2_507_000, 128_000, 30.0)
        val balanced = rules.preset(v720, caps, VideoConversion.Preset.BALANCED)
        assertNull(balanced.shortEdge)
        assertNull(balanced.fps)
        assertEquals(VideoConversion.AutoProfile.BALANCED, balanced.autoProfile)
        assertFalse(rules.copiesVideo(v720, balanced))
        assertTrue(rules.effectiveVideoBps(v720, balanced)!! < v720.videoBps!!)
    }

    @Test fun executionArgumentsAndDisplayArgumentsKeepSingleSourceOfTruthBetweenPreviewAndRun() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val balanced = rules.preset(hd60, caps, VideoConversion.Preset.BALANCED)
        val previewArgs = rules.executionArguments(hd60, caps, balanced, "clip.webm", "clip_convertido.mp4", "saf")
        val realRunArgs = rules.executionArguments(hd60, caps, balanced, "saf:42", "/data/cache/sig-conversao-1.mp4", "saf")
        val shownRunArgs = rules.displayArguments(realRunArgs, "clip.webm")

        assertTrue(previewArgs.windowed(2).contains(listOf("-protocol_whitelist", "saf")))
        assertEquals(
            FfmpegMediaPolicies.formatCommand(previewArgs),
            FfmpegMediaPolicies.formatCommand(shownRunArgs)
        )

        // Mudar qualquer parâmetro (preset/resolução/FPS/bitrate/codec/áudio/velocidade) atualiza o comando.
        val shareArgs = rules.executionArguments(hd60, caps, rules.preset(hd60, caps, VideoConversion.Preset.SHARE), "clip.webm", "out.mp4", "saf")
        val hevcArgs = rules.executionArguments(hd60, caps, balanced.copy(codec = VideoConversion.Codec.HEVC), "clip.webm", "out.mp4", "saf")
        val noAudioArgs = rules.executionArguments(hd60, caps, balanced.copy(audio = VideoConversion.Audio.NONE), "clip.webm", "out.mp4", "saf")
        val manualRateArgs = rules.executionArguments(hd60, caps, balanced.copy(videoBps = 1_000_000L), "clip.webm", "out.mp4", "saf")
        val cpuCaps = caps.withFallback(VideoConversion.Codec.H264)!!
        val slowCpuArgs = rules.executionArguments(hd60, cpuCaps, balanced.copy(speed = VideoConversion.Speed.SLOW), "clip.webm", "out.mp4", "saf")

        assertNotEquals(FfmpegMediaPolicies.formatCommand(previewArgs), FfmpegMediaPolicies.formatCommand(shareArgs))
        assertNotEquals(FfmpegMediaPolicies.formatCommand(previewArgs), FfmpegMediaPolicies.formatCommand(hevcArgs))
        assertNotEquals(FfmpegMediaPolicies.formatCommand(previewArgs), FfmpegMediaPolicies.formatCommand(noAudioArgs))
        assertNotEquals(FfmpegMediaPolicies.formatCommand(previewArgs), FfmpegMediaPolicies.formatCommand(manualRateArgs))
        assertTrue(slowCpuArgs.windowed(2).contains(listOf("-preset", "slow")))
    }

    @Test fun formatStatisticsReportsRealProcessingAndSizeMetrics() {
        val reduced = rules.formatStatistics(
            elapsedMs = 8_000L,
            mediaDurationMs = 12_000L,
            originalSizeBytes = 12_000_000L,
            outputSizeBytes = 3_000_000L,
            ffmpegSpeed = 1.65,
            encoderUsed = "h264_mediacodec",
            usedCpuFallback = false
        )
        assertTrue(reduced.contains("Tempo de processamento: 00:00:08.000"))
        assertTrue(reduced.contains("Mídia processada: 00:00:12.000"))
        assertTrue(reduced.contains("Eficiência: 1.50x"))
        assertTrue(reduced.contains("Velocidade de processamento: 1.65x"))
        assertTrue(reduced.contains("Tamanho original: 12 MB"))
        assertTrue(reduced.contains("Tamanho convertido: 3 MB"))
        assertTrue(reduced.contains("Redução absoluta: 9 MB"))
        assertTrue(reduced.contains("Redução percentual: 75%"))
        assertTrue(reduced.contains("Encoder: h264_mediacodec"))

        val fallbackGrew = rules.formatStatistics(
            elapsedMs = 5_000L,
            mediaDurationMs = null,
            originalSizeBytes = 2_000_000L,
            outputSizeBytes = 2_500_000L,
            ffmpegSpeed = null,
            encoderUsed = "libx264",
            usedCpuFallback = true
        )
        assertFalse(fallbackGrew.contains("Velocidade de processamento:"))
        assertTrue(fallbackGrew.contains("Aumento absoluto: 500 kB"))
        assertTrue(fallbackGrew.contains("Aumento percentual: +25%"))
        assertTrue(fallbackGrew.contains("Encoder: libx264 (fallback automático para CPU)"))
    }

    @Test fun formatContainerNameTranslatesRawFfprobeLists() {
        assertEquals("MP4", rules.formatContainerName("mov,mp4,3gp,3g2,mj2", "video.mp4"))
        assertEquals("MOV", rules.formatContainerName("mov,mp4,3gp,3g2,mj2", "clip.mov"))
        assertEquals("3GP", rules.formatContainerName("mov,mp4,3gp,3g2,mj2", "old.3gp"))
        assertEquals("MP4", rules.formatContainerName("mov,mp4,3gp,3g2,mj2", ""))
        assertEquals("WebM", rules.formatContainerName("matroska,webm", "video.webm"))
        assertEquals("MKV", rules.formatContainerName("matroska,webm", "video.mkv"))
        assertEquals("AVI", rules.formatContainerName("avi", "clip.avi"))
        assertEquals("desconhecido", rules.formatContainerName("", ""))
    }

    @Test fun parseCustomInputsValidatesResolutionFpsAndBitrate() {
        val valid = rules.parseCustomInputs("1600", "900", "45", "3500")
        assertTrue(valid.isValid)
        assertEquals(1600, valid.customWidth)
        assertEquals(900, valid.customHeight)
        assertEquals(45, valid.fps)
        assertEquals(3_500_000L, valid.videoBps)

        val blank = rules.parseCustomInputs("", "", "", "")
        assertTrue(blank.isValid)
        assertNull(blank.customWidth)
        assertNull(blank.customHeight)
        assertNull(blank.fps)
        assertNull(blank.videoBps)

        val oddRes = rules.parseCustomInputs("1281", "720", "30", "1500")
        assertFalse(oddRes.isValid)
        assertNotNull(oddRes.widthError)
        assertNull(oddRes.heightError)

        val halfRes = rules.parseCustomInputs("1280", "", "", "")
        assertFalse(halfRes.isValid)
        assertNull(halfRes.widthError)
        assertNotNull(halfRes.heightError)

        val badFpsAndRate = rules.parseCustomInputs("1280", "720", "0", "999999")
        assertFalse(badFpsAndRate.isValid)
        assertNotNull(badFpsAndRate.fpsError)
        assertNotNull(badFpsAndRate.bitrateError)
    }

    @Test fun customConfigBuildsArgumentsWithArbitraryValidValues() {
        val caps = VideoConversion.Caps("h264_mediacodec", null, true, "libx264")
        val customCfg = VideoConversion.Config(
            codec = VideoConversion.Codec.H264,
            customWidth = 2560,
            customHeight = 1440,
            fps = 90,
            videoBps = 20_000_000L,
            audio = VideoConversion.Audio.COPY,
            customValues = true
        )
        assertFalse(rules.copiesVideo(hd60, customCfg))
        val args = rules.arguments(hd60, caps, customCfg, "in.mp4", "out.mp4")
        assertTrue(args.windowed(2).contains(listOf("-b:v", "20000000")))
        assertTrue(args.windowed(2).contains(listOf("-vf", "scale=2560:1440,setsar=1,fps=90")))
    }

    @Test fun parallelEligibilityAndTargetResolutionRespectCopyDurationAndWorkerCount() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264")
        val copyCfg = rules.preset(hd60, caps, VideoConversion.Preset.CURRENT)
        val recodeCfg = rules.preset(hd60, caps, VideoConversion.Preset.BALANCED)
        val enabled = VideoConversion.ParallelConfig(enabled = true, requestedSegments = null)

        assertFalse(rules.isParallelEligible(hd60, caps, copyCfg))
        assertFalse(rules.canUseParallel(hd60, caps, copyCfg, enabled, availableProcessors = 8))
        assertTrue(rules.isParallelEligible(hd60, caps, recodeCfg))
        assertTrue(rules.canUseParallel(hd60, caps, recodeCfg, enabled, availableProcessors = 8))
        assertFalse(rules.canUseParallel(hd60, caps, recodeCfg, VideoConversion.ParallelConfig(enabled = false), 8))
        assertFalse(rules.canUseParallel(hd60, caps, recodeCfg, VideoConversion.ParallelConfig(enabled = true, requestedSegments = 1), 8))
        assertTrue(rules.canUseParallel(hd60, caps, recodeCfg, VideoConversion.ParallelConfig(enabled = true, requestedSegments = 15), 2))
        assertFalse(rules.isParallelEligible(hd60.copy(durationMs = null), caps, recodeCfg))
        assertFalse(rules.isParallelEligible(hd60.copy(durationMs = 500L), caps, recodeCfg))
        assertFalse(rules.isParallelEligible(hd60, VideoConversion.Caps(), recodeCfg))

        assertEquals(7, rules.resolveTargetSegments(enabled, availableProcessors = 8))
        assertEquals(15, rules.resolveTargetSegments(VideoConversion.ParallelConfig(true, 15), availableProcessors = 8))
        assertEquals(1, rules.parallelWorkerThreads("h264_mediacodec", 8, 12))
        assertEquals(1, rules.parallelWorkerThreads("hevc_mediacodec", 8, 2))
        assertEquals(1, rules.parallelWorkerThreads("libx264", 8, 12))
        assertEquals(4, rules.parallelWorkerThreads("libx264", 8, 2))
    }

    @Test fun selectKeyframeSplitPointsBalancesSegmentsAndHandlesEdgeCases() {
        val keyframes = (0L..58_000L step 2_000L).toList()
        val points4 = rules.selectKeyframeSplitPoints(keyframes, durationMs = 60_000L, targetSegments = 4)
        assertEquals(3, points4.size)
        assertEquals(points4.sorted(), points4)
        assertEquals(listOf(14.0, 30.0, 44.0), points4)

        // Quando há menos keyframes utilizáveis que o alvo, aproveita todos os internos distintos e ordenados.
        val sparse = listOf(0L, 50L, 25_000L, 10_000L, 10_000L, 59_950L)
        assertEquals(listOf(10.0, 25.0), rules.selectKeyframeSplitPoints(sparse, durationMs = 60_000L, targetSegments = 12))

        // Sem keyframes internos (apenas t=0) ou alvo <= 1 -> lista vazia.
        assertEquals(emptyList<Double>(), rules.selectKeyframeSplitPoints(listOf(0L), durationMs = 60_000L, targetSegments = 4))
        assertEquals(emptyList<Double>(), rules.selectKeyframeSplitPoints(keyframes, durationMs = 60_000L, targetSegments = 1))
    }

    @Test fun parallelPipelineArgumentsSplitEncodeWithRotationAndConcatWithContinuousAudio() {
        val caps = VideoConversion.Caps("h264_mediacodec", "hevc_mediacodec", true, "libx264", "libx265")
        val rotatedSource = source.copy(rotation = 270) // -90 CCW -> 90 CW (transpose=1)
        val cfg = VideoConversion.Config(
            codec = VideoConversion.Codec.HEVC,
            shortEdge = 480,
            fps = null,
            videoBps = 1_200_000L,
            audio = VideoConversion.Audio.AAC128
        )

        val splitWithTimes = rules.parallelSplitArguments(
            meta = rotatedSource,
            input = "saf:42",
            outputPattern = "/cache/part_%05d.mkv",
            splitPointsSec = listOf(3.0, 6.5),
            targetSegments = 3,
            protocolWhitelist = "saf"
        )
        assertTrue(splitWithTimes.windowed(2).containsAll(listOf(
            listOf("-display_rotation:2", "0"),
            listOf("-protocol_whitelist", "saf"),
            listOf("-i", "saf:42"),
            listOf("-map", "0:2"),
            listOf("-c:v", "copy"),
            listOf("-f", "segment"),
            listOf("-segment_times", "3.000,6.500"),
            listOf("-segment_format", "matroska")
        )))
        assertTrue("-an" in splitWithTimes)
        assertTrue("-noautorotate" in splitWithTimes)

        val splitFallback = rules.parallelSplitArguments(
            meta = rotatedSource,
            input = "in.mkv",
            outputPattern = "out_%05d.mkv",
            splitPointsSec = emptyList(),
            targetSegments = 4
        )
        assertTrue(splitFallback.windowed(2).contains(listOf("-segment_time", "2.5")))

        val segArgs = rules.parallelSegmentArguments(
            meta = rotatedSource,
            caps = caps,
            config = cfg,
            input = "/cache/part_00000.mkv",
            output = "/cache/chunk_00000.mp4",
            workerThreads = 1
        )
        assertTrue(segArgs.windowed(2).containsAll(listOf(
            listOf("-threads", "1"),
            listOf("-filter_threads", "1"),
            listOf("-c:v", "hevc_mediacodec"),
            listOf("-b:v", "1200000"),
            listOf("-g", "60"),
            listOf("-vf", "transpose=1,scale=480:640,setsar=1"),
            listOf("-fps_mode", "passthrough"),
            listOf("-enc_time_base", "-1"),
            listOf("-tag:v", "hvc1"),
            listOf("-video_track_timescale", "90000"),
            listOf("-f", "mp4")
        )))
        assertTrue("-an" in segArgs)
        assertFalse("+faststart" in segArgs)

        // Etapa 3 com áudio contínuo da origem e paridade entre prévia e execução.
        val concatRun = rules.parallelConcatArguments(
            meta = rotatedSource,
            caps = caps,
            config = cfg,
            concatListPath = "/cache/convert_list.txt",
            audioSourceInput = "saf:99",
            output = "/cache/out.mp4",
            audioProtocolWhitelist = "saf"
        )
        val concatPreview = rules.parallelConcatArguments(
            meta = rotatedSource,
            caps = caps,
            config = cfg,
            concatListPath = "input.txt",
            audioSourceInput = "clip.mkv",
            output = "clip_convertido.mp4",
            audioProtocolWhitelist = "saf"
        )
        val concatDisplay = rules.displayArguments(concatRun, "clip.mkv", inputOrdinal = 1)
        assertEquals(
            FfmpegMediaPolicies.formatCommand(concatPreview),
            FfmpegMediaPolicies.formatCommand(concatDisplay)
        )
        assertTrue(concatRun.windowed(2).containsAll(listOf(
            listOf("-map", "0:v:0"),
            listOf("-map", "1:3"),
            listOf("-map_metadata", "1"),
            listOf("-c:v", "copy"),
            listOf("-tag:v", "hvc1"),
            listOf("-c:a", "aac"),
            listOf("-b:a", "128000"),
            listOf("-movflags", "+faststart")
        )))

        // Etapa 3 sem áudio não inclui segunda entrada.
        val concatNoAudio = rules.parallelConcatArguments(
            meta = rotatedSource,
            caps = caps,
            config = cfg.copy(audio = VideoConversion.Audio.NONE),
            concatListPath = "input.txt",
            audioSourceInput = null,
            output = "out.mp4"
        )
        assertEquals(1, concatNoAudio.count { it == "-i" })
        assertTrue("-an" in concatNoAudio)
    }

    @Test fun parseFfmpegProgressTimeAndParallelStatisticsFormatting() {
        assertEquals(83_456L, rules.parseFfmpegProgressTimeMs("frame=42\nout_time=00:01:23.456789\nprogress=continue"))
        assertEquals(5_100L, rules.parseFfmpegProgressTimeMs("out_time=00:00:05.1"))
        assertNull(rules.parseFfmpegProgressTimeMs("out_time=N/A"))
        assertNull(rules.parseFfmpegProgressTimeMs("out_time=-00:00:00.033000"))

        val parallelStats = rules.formatStatistics(
            elapsedMs = 4_000L,
            mediaDurationMs = 60_000L,
            originalSizeBytes = 60_000_000L,
            outputSizeBytes = 20_000_000L,
            ffmpegSpeed = null,
            encoderUsed = "h264_mediacodec",
            usedCpuFallback = false,
            parallelSegments = 14,
            parallelWorkers = 14,
            usedSequentialFallback = false
        )
        assertTrue(parallelStats.contains("Eficiência: 15.00x"))
        assertTrue(parallelStats.contains("Encoder: h264_mediacodec"))
        assertTrue(parallelStats.contains("Paralelo: 14 trechos (14 processos)"))

        val seqFallbackStats = rules.formatStatistics(
            elapsedMs = 10_000L,
            mediaDurationMs = 60_000L,
            originalSizeBytes = 60_000_000L,
            outputSizeBytes = 20_000_000L,
            encoderUsed = "libx264",
            usedCpuFallback = true,
            usedSequentialFallback = true
        )
        assertTrue(seqFallbackStats.contains("Encoder: libx264 (fallback sequencial + CPU)"))
        assertFalse(seqFallbackStats.contains("Paralelo:"))
    }
}
