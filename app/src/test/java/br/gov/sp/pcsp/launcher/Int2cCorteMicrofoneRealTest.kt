package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-2C §2.6/§3.4 — corte de bloco com as cinco gravações reais de microfone
 * da tabela 4 das conferências do revisor. Rodar SOB COMANDO, fora da suíte
 * padrão: `INT2C_CORTE_AUDIO="a.wav;b.wav;c.wav;d.wav;e.wav"`.
 */
class Int2cCorteMicrofoneRealTest {
    @get:Rule val temp = TemporaryFolder()

    private fun dbDoQuadro(samples: FloatArray, from: Int, count: Int): Double {
        var sum = 0.0
        for (i in from until from + count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        val rms = kotlin.math.sqrt(sum / count)
        return if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms)
    }

    @Test(timeout = 240_000)
    fun cortesDasCincoGravacoesReaisCaemEmPausa() {
        val env = System.getenv("INT2C_CORTE_AUDIO")
        assumeTrue("defina INT2C_CORTE_AUDIO com as cinco gravações", !env.isNullOrBlank())
        val arquivos = env.split(';').map { File(it.trim()) }.filter { it.path.isNotBlank() }
        assertEquals("cinco gravações", 5, arquivos.size)
        for (f in arquivos) {
            assertTrue("arquivo ausente: $f", f.isFile)
            val info = WhisperPcm16Wav.info(f)
            val pcm = WhisperPcm16Wav.readSamples(f, info, 0L, info.samples.toInt())
            val totalFrames = pcm.size / 320
            val dbs = DoubleArray(totalFrames) { dbDoQuadro(pcm, it * 320, 320) }
            val ordenado = dbs.copyOf().also { java.util.Arrays.sort(it) }
            val p90 = ordenado[((ordenado.size - 1) * 0.90).toInt()]
            val tamanhos = ArrayList<Int>()
            val backend = object : WhisperOfflineBackend {
                override val routeLabel = "fake"
                override val params: Map<String, Any?> = mapOf("rota" to "fake")
                override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit) =
                    WhisperOfflineChunk.Text("t", "fake")
                override fun transcribeChunk(
                    pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit, onProgress: (Int) -> Unit,
                ): WhisperOfflineChunk {
                    tamanhos += pcm.size
                    onProgress(100)
                    return WhisperOfflineChunk.Text("t", "fake")
                }
                override fun close() {}
            }
            val engine = WhisperOfflineEngine(
                "m", PreviewBlockRoute.ORT_CPU, "pt", backend,
                maxChunkSamples = 45 * 16_000,
            )
            val out = engine.transcribe(f, { false }, {})
            engine.close()
            val rep = engine.lastReport!!
            println("${f.name}: chunks=${tamanhos.size} forced=${rep.forcedCuts} notas=${rep.cutNotes}")
            assertEquals("${f.name}: transcreveu", TranscriptionOutcome.Status.SUCCESS, out.status)
            assertEquals("${f.name}: todo corte é pausa (sem forçado)", 0, rep.forcedCuts)
            assertEquals("${f.name}: um corte por bloco não final", tamanhos.size - 1, rep.cutNotes.size)
            assertTrue("${f.name}: notas de pausa: ${rep.cutNotes}", rep.cutNotes.all { it.contains("pausa de") })
            // Prova independente: os 300 ms anteriores a cada corte estão abaixo
            // do nível de fala do próprio áudio (p90 - 10 dB).
            var pos = 0
            for (i in 0 until tamanhos.size - 1) {
                pos += tamanhos[i]
                val quiet = dbDoQuadro(pcm, pos - 4_800, 4_800)
                assertTrue(
                    "${f.name}: bloco $i cortou em ${pos / 16_000.0}s com ${"%.1f".format(quiet)} dB (p90 ${"%.1f".format(p90)})",
                    quiet <= p90 - 10.0,
                )
            }
        }
    }
}
