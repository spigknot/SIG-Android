package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.PreviewSpeechRuleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * ASW7D §2 — replay no PC das fixtures seladas (fora do Git) com a regra
 * escolhida ([PreviewSpeechRuleSettings.SELECTED]) e as probabilidades Silero
 * produzidas pelo mesmo caminho nativo (`whisper_vad_detect_speech_no_reset`):
 * WAV do microfone, F-SILENCIO, F-BAIXA-46, N1-A/N1-B, LONG-300S limpa e com
 * ruído. Sem `ASW7D_REPLAY_DIR` o teste é pulado no gate.
 */
class Asw7dSpeechGateReplayTest {

    private val dir: File? = System.getenv("ASW7D_REPLAY_DIR")?.trim()?.takeIf { it.isNotEmpty() }
        ?.let(::File)?.takeIf { it.isDirectory }

    private fun pcm(name: String): ByteArray = File(dir, name).readBytes()

    private fun wavPcm(name: String): ByteArray {
        val all = File(dir, name).readBytes()
        require(all.size > 44) { "wav inválido: $name" }
        return all.copyOfRange(44, all.size)
    }

    private fun probabilities(name: String): FloatArray {
        val bytes = File(dir, name).readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val n = buf.long.toInt()
        val out = FloatArray(n) { buf.float }
        return out
    }

    private fun segmenter(probs: FloatArray): PreviewBlockSegmenter =
        PreviewBlockSegmenter(
            minPauseSamples = PreviewBlockSegmenter.MIN_PAUSE_MS_ASW7D * 16L,
            rule = PreviewSpeechRuleSettings.SELECTED,
            sileroProb = { window ->
                if (window < 0L || window >= probs.size) Float.NaN else probs[window.toInt()]
            },
        )

    private fun run(probs: FloatArray, bytes: ByteArray): List<PreviewBlockWindow> {
        val s = segmenter(probs)
        return s.feed(bytes) + s.finish()
    }

    private fun frameDb(bytes: ByteArray): DoubleArray {
        val samples = bytes.size / 2
        val frames = samples / 320
        val out = DoubleArray(frames)
        for (f in 0 until frames) {
            var sum = 0.0
            for (i in 0 until 320) {
                val idx = (f * 320 + i) * 2
                val v = ((bytes[idx].toInt() and 0xFF) or (bytes[idx + 1].toInt() shl 8)).toShort().toDouble()
                sum += v * v
            }
            val rms = sqrt(sum / 320.0)
            out[f] = if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms / 32768.0)
        }
        return out
    }

    @Test
    fun microfoneSilenciosPausasEGateDeInicio() {
        assumeTrue("ASW7D_REPLAY_DIR ausente", dir != null)
        val bytes = wavPcm("microfone.wav")
        val blocks = run(probabilities("microfone.prob"), bytes)
        val total = (bytes.size / 2).toLong()
        assertEquals("partição contígua cobre todo o áudio", total, blocks.sumOf { it.samples })
        assertEquals(0L, blocks.first().wsSample)
        assertEquals(total, blocks.last().weSample)
        for (i in 1 until blocks.size) assertEquals(blocks[i - 1].weSample, blocks[i].wsSample)

        // Gate de início: o ruído/manuseio 0–~36 s é um bloco NO_SPEECH (GATE).
        val first = blocks.first()
        assertEquals(PreviewBlockClose.GATE, first.close)
        assertFalse("ruído inicial não é fala", first.hasSpeech)
        assertTrue("gate termina perto do início da fala (36,5 s)", first.weSample in 35 * 16_000L..37 * 16_000L)
        assertTrue(
            "nenhum bloco com fala antes do fim do gate",
            blocks.none { it.hasSpeech && it.wsSample < first.weSample },
        )

        // Pausas de 4,0 / 5,66 / 6,52 s fecham bloco por PAUSE.
        val targets = listOf(121_100L, 131_900L, 143_200L) // ms, pelo relatório ASW7C
        for (t in targets) {
            val alvo = t * 16L
            val achou = blocks.any { it.hasSpeech && it.close == PreviewBlockClose.PAUSE && kotlin.math.abs(it.weSample - alvo) <= 300L * 16L }
            assertTrue("pausa de ${t} ms fecha bloco por PAUSE", achou)
        }

        // Silêncio final: nenhum bloco com fala depois de 143,5 s.
        assertTrue(
            "nada decodifica no silêncio final",
            blocks.none { it.hasSpeech && it.wsSample >= 143_500L * 16L },
        )
        assertFalse("último bloco é NO_SPEECH", blocks.last().hasSpeech)
    }

    @Test
    fun fSilencioTemZeroDecodes() {
        assumeTrue("ASW7D_REPLAY_DIR ausente", dir != null)
        val blocks = run(probabilities("F-SILENCIO.prob"), pcm("F-SILENCIO.pcm"))
        assertTrue("nenhum bloco com fala", blocks.none { it.hasSpeech })
        val track = PreviewBlockFinalTrack()
        for (b in blocks) track.addClosed(b)
        assertEquals(0, track.pendingCount())
        assertEquals(0, track.unresolvedCount())
        assertEquals(JobTerminalState.NO_SPEECH, track.terminal((pcm("F-SILENCIO.pcm").size / 2).toLong()))
        assertEquals("", track.exportText((pcm("F-SILENCIO.pcm").size / 2).toLong()))
    }

    @Test
    fun fBaixa46MantemBlocosComFalaDecodificados() {
        assumeTrue("ASW7D_REPLAY_DIR ausente", dir != null)
        val blocks = run(probabilities("F-BAIXA-46.prob"), pcm("F-BAIXA-46.pcm"))
        assertTrue("há bloco com fala", blocks.any { it.hasSpeech })
        val track = PreviewBlockFinalTrack()
        for (b in blocks) track.addClosed(b)
        assertTrue("os blocos com fala continuam na fila de decode", track.pendingCount() > 0)
    }

    @Test
    fun longLimpaMudaGeometriaDeFormaDeclarada() {
        assumeTrue("ASW7D_REPLAY_DIR ausente", dir != null)
        val bytes = pcm("LONG-300S.pcm")
        val blocks = run(probabilities("LONG-300S.prob"), bytes)
        assertEquals((bytes.size / 2).toLong(), blocks.sumOf { it.samples })
        assertTrue("mais de 20 blocos (geometria mudou em relação às 36 do banco)", blocks.size != 36 && blocks.size >= 20)
        assertTrue("teto de 20 s respeitado", blocks.all { it.samples <= 20_000L * 16L })
        assertTrue("há fala", blocks.any { it.hasSpeech })
        println("ASW7D_LONG_REPLAY blocos=${blocks.size} decodes=${blocks.count { it.hasSpeech }}")
    }

    @Test
    fun longComRuidoSemTetoEmSilencioNemFalaEmSilencio() {
        assumeTrue("ASW7D_REPLAY_DIR ausente", dir != null)
        val limpo = pcm("LONG-300S.pcm")
        val dB = frameDb(limpo)
        val silencios = ArrayList<LongRange>()
        var start = -1
        for (i in dB.indices) {
            val quiet = dB[i] <= -48.0
            if (quiet && start < 0) start = i
            if ((!quiet || i == dB.lastIndex) && start >= 0) {
                val end = if (!quiet) i else i + 1
                if (end - start >= 20) silencios.add(start.toLong() * 320 until end.toLong() * 320)
                start = -1
            }
        }
        assertTrue("referência de silêncio derivada", silencios.size >= 20)
        val blocks = run(probabilities("LONG-300S-RUIDO.prob"), pcm("LONG-300S-RUIDO.pcm"))
        for (b in blocks) {
            val dentroDeSilencio = silencios.any { it.first <= b.wsSample && b.weSample <= it.last + 1 }
            if (b.close == PreviewBlockClose.CEILING && b.hasSpeech) {
                assertFalse("bloco por teto dentro de silêncio de referência: ${b.wsSample}-${b.weSample}", dentroDeSilencio)
            }
            if (dentroDeSilencio) assertFalse("fala alucinada em silêncio de referência", b.hasSpeech)
        }
        println("ASW7D_LONG_RUIDO_REPLAY blocos=${blocks.size} decodes=${blocks.count { it.hasSpeech }}")
    }
}
