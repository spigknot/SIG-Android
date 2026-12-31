package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-33 — contratos da retomada após repetição no laço de arquivo.
 *
 * Os testes usam o [WhisperOfflineEngine] real (leitura do WAV, corte de
 * bloco, decisão de retomada, contagem por região, aviso e fechamento). O
 * backend é um fake para que cada tentativa seja explicitamente roteirizada,
 * inclusive quando o defeito antigo repetia a mesma entrada até três vezes.
 */
class Int33RetomadaTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fake(
        private val responder: (Int, Int) -> WhisperOfflineChunk,
    ) : WhisperOfflineBackend {
        val sizes = ArrayList<Int>()
        val hashes = ArrayList<Int>()
        val calls: Int get() = sizes.size

        override val routeLabel = "fake"
        override val params: Map<String, Any?> = mapOf("rota" to "fake")

        override fun transcribeChunk(
            pcm: FloatArray,
            cancel: () -> Boolean,
            onPartialText: (String) -> Unit,
        ): WhisperOfflineChunk {
            val i = sizes.size
            sizes += pcm.size
            hashes += pcm.contentHashCode()
            return responder(i, pcm.size)
        }

        override fun close() {}
    }

    private fun texto(
        valor: String = "trecho",
        parcial: Boolean = false,
        cobertas: Int? = null,
        motivo: String? = null,
        loop: Boolean = false,
    ): WhisperOfflineChunk.Text = WhisperOfflineChunk.Text(
        text = valor,
        route = "fake",
        partial = parcial,
        coveredSamples = cobertas,
        partialReason = motivo,
        loopAbortado = loop,
    )

    /**
     * WAV sintético com fala de amplitude constante (~-20 dBFS) e silêncio
     * digital exato nas pausas indicadas em segundos `[inicio, fim)`.
     */
    private fun wav(
        nome: String,
        segundos: Int,
        pausas: List<Pair<Double, Double>> = emptyList(),
    ): File {
        val taxa = 16_000
        val amostras = segundos * taxa
        val pcm = FloatArray(amostras) { i ->
            val s = i.toDouble() / taxa
            if (pausas.any { s >= it.first && s < it.second }) 0f
            else if (((i / 7) and 1) == 0) 0.1f else -0.1f
        }
        val arquivo = File(temp.root, "$nome.wav")
        WhisperPcm16Wav.write(arquivo, WhisperPcm16Wav.floatsToPcm16(pcm))
        return arquivo
    }

    private fun motor(
        fake: Fake,
        maxChunkSamples: Int = WhisperOfflineEngine.DEFAULT_MAX_CHUNK_SAMPLES,
    ): WhisperOfflineEngine = WhisperOfflineEngine(
        modelId = "m",
        route = PreviewBlockRoute.ORT_CPU,
        language = "pt",
        backend = fake,
        maxChunkSamples = maxChunkSamples,
    )

    @Test(timeout = 60_000)
    fun `os outros motivos mantem o aviso mesmo quando a retomada fecha o audio`() {
        val motivos = listOf(
            "limite de tokens",
            "cauda pendente nao reconciliada na janela seguinte",
            "cauda final sem confirmacao (texto preservado)",
            "resultado parcial",
        )
        for ((k, motivo) in motivos.withIndex()) {
            val arquivo = wav("motivos-$k", 60)
            val fake = Fake { i, _ ->
                if (i == 0) {
                    texto("primeiro", parcial = true, cobertas = 10 * 16_000, motivo = motivo)
                } else {
                    texto("resto")
                }
            }
            val out = motor(fake).transcribe(arquivo, { false }, {})
            assertTrue("[$motivo] não pode virar sucesso pleno: ${out.message}", out.partial)
            assertTrue("[$motivo] aviso preservado: '${out.message}'", out.message.contains(motivo))
            assertTrue("[$motivo] motivo não repetição não usa sumiço silencioso", out.message.contains("parcial"))
            assertEquals("[$motivo] texto sem duplicar", "primeiro resto", out.text)
            assertEquals("[$motivo] só a retomada depois do parcial", 2, fake.calls)
            assertEquals("[$motivo] entrada diferente", 2, fake.hashes.toSet().size)
        }
    }

    @Test(timeout = 60_000)
    fun `limites de tokens anteriores a repeticao recuperada nao perdem o aviso`() {
        val arquivo = wav("tokens-antes-do-loop", 60)
        val fake = Fake { i, _ ->
            when (i) {
                0 -> texto("a", parcial = true, cobertas = 10 * 16_000, motivo = "limite de tokens")
                1 -> texto("b", parcial = true, cobertas = 5 * 16_000, motivo = "limite de tokens")
                2 -> texto("c", parcial = true, cobertas = 10 * 16_000, motivo = "loop repetido", loop = true)
                else -> texto("d")
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertTrue("o aviso do limite de tokens não some depois do loop", out.partial)
        assertEquals("as duas janelas truncadas por tokens deixam aviso", 2, Regex("limite de tokens").findAll(out.message).count())
        assertTrue("o motivo não repetição continua visível: '${out.message}'", out.message.contains("sem transcrição"))
        assertEquals("a b c d", out.text)
        assertEquals("uma retomada por região", 4, fake.calls)
        assertEquals("nenhuma tentativa reutiliza a entrada anterior", fake.calls, fake.hashes.toSet().size)
    }

    @Test(timeout = 60_000)
    fun `repeticao unica recuperada deixa de ser parcial`() {
        val arquivo = wav("unica", 60)
        val fake = Fake { i, _ ->
            if (i == 0) {
                texto("inicio", parcial = true, cobertas = 10 * 16_000, motivo = "loop repetido", loop = true)
            } else {
                texto("resto")
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertFalse("repetição totalmente reapresentada não é parcial: '${out.message}'", out.partial)
        assertEquals("", out.message)
        assertEquals("inicio resto", out.text)
        assertEquals(listOf(60, 50).map { it * 16_000 }, fake.sizes)
        assertEquals("entradas distintas", 2, fake.hashes.toSet().size)
    }

    @Test(timeout = 180_000)
    fun `quatro repeticoes distantes num bloco de vinte minutos se recuperam sem acumular`() {
        val arquivo = wav("quatro-distantes-20min", 1200)
        val fake = Fake { i, _ ->
            when (i) {
                0 -> texto("a", parcial = true, cobertas = 300 * 16_000, motivo = "loop repetido", loop = true)
                1 -> texto("b", parcial = true, cobertas = 300 * 16_000, motivo = "loop repetido", loop = true)
                2 -> texto("c", parcial = true, cobertas = 300 * 16_000, motivo = "loop repetido", loop = true)
                3 -> texto("d", parcial = true, cobertas = 150 * 16_000, motivo = "loop repetido", loop = true)
                else -> texto("e")
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertFalse("contador zera quando a cobertura avança: '${out.message}'", out.partial)
        assertEquals("", out.message)
        assertEquals("a b c d e", out.text)
        assertEquals(listOf(1200, 900, 600, 300, 150).map { it * 16_000 }, fake.sizes)
        assertEquals("todas as entradas são diferentes", 5, fake.hashes.toSet().size)
    }

    @Test(timeout = 60_000)
    fun `repeticao no inicio usa o mesmo inicio com janela menor terminando em pausa`() {
        val arquivo = wav("inicio", 10, listOf(6.0 to 6.5))
        val fake = Fake { i, tamanho ->
            when (i) {
                0 -> texto("", parcial = true, cobertas = 0, motivo = "loop repetido", loop = true)
                1 -> {
                    assertEquals("a tentativa sem avanço encurta até a pausa", 104_000, tamanho)
                    texto("a")
                }
                else -> texto("b")
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertFalse("recuperação integral", out.partial)
        assertEquals("a b", out.text)
        assertEquals(listOf(10.0, 6.5, 3.5).map { (it * 16_000).toInt() }, fake.sizes)
        assertEquals("nunca repete a mesma entrada", 3, fake.hashes.toSet().size)
    }

    @Test(timeout = 60_000)
    fun `repeticao insistente usa janela menor e termina com avisos reais`() {
        val arquivo = wav(
            "insistente", 20,
            listOf(4.0 to 4.5, 8.0 to 8.5, 14.0 to 14.5, 18.0 to 18.5),
        )
        val fake = Fake { i, _ ->
            if (i <= 3) {
                texto("", parcial = true, cobertas = 0, motivo = "loop repetido", loop = true)
            } else {
                texto("fim")
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertTrue("depois do teto o resultado continua parcial", out.partial)
        assertEquals("fim", out.text)
        assertEquals(
            // 20 s -> mesma início, janela até a PRIMEIRA pausa (4,5 s);
            // ao insistir, salta para 4,5 s; o resto termina em 8,5 s.
            listOf(20.0, 4.5, 15.5, 4.0, 11.5).map { (it * 16_000).toInt() },
            fake.sizes,
        )
        assertEquals("as quatro tentativas usam entradas diferentes", 5, fake.hashes.toSet().size)
        assertTrue("intervalos reais dos saltos: '${out.message}'",
            out.message.contains("sem transcrição 0-4500 ms") &&
                out.message.contains("sem transcrição 4500-8500 ms"))
        assertTrue("motivo repetição no aviso", out.message.contains("loop repetido"))
    }

    @Test(timeout = 60_000)
    fun `repeticao parcialmente reapresentada mantem o aviso do restante nao reexaminado`() {
        val arquivo = wav("parcial-loop", 10, listOf(6.0 to 6.5))
        val fake = Fake { i, _ ->
            when (i) {
                0 -> texto("", parcial = true, cobertas = 0, motivo = "loop repetido", loop = true)
                1 -> texto("a")
                else -> texto("b", parcial = true, cobertas = 0, motivo = "loop repetido", loop = true)
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertTrue("o restante não reapresentado mantém o parcial", out.partial)
        assertEquals("a b", out.text)
        assertEquals(listOf(10.0, 6.5, 3.5).map { (it * 16_000).toInt() }, fake.sizes)
        assertTrue("intervalo do restante: '${out.message}'", out.message.contains("sem transcrição 6500-10000 ms"))
    }

    @Test(timeout = 60_000)
    fun `resto que e so silencio nao e transcrito de novo`() {
        val arquivo = wav("resto-silencio", 10, listOf(5.0 to 10.0))
        val fake = Fake { _, _ ->
            texto("a", parcial = true, cobertas = 5 * 16_000, motivo = "loop repetido", loop = true)
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertFalse("silêncio não precisa de nova chamada e não é perda", out.partial)
        assertEquals("a", out.text)
        assertEquals("uma única chamada ao backend", 1, fake.calls)
    }

    @Test(timeout = 60_000)
    fun `cancelamento durante a retomada encerra sem outra tentativa`() {
        val arquivo = wav("cancel-retomada", 10, listOf(6.0 to 6.5))
        val cancelar = AtomicBoolean(false)
        val fake = Fake { i, _ ->
            if (i == 0) {
                texto("", parcial = true, cobertas = 0, motivo = "loop repetido", loop = true)
            } else {
                cancelar.set(true)
                WhisperOfflineChunk.Cancelled("cancelado durante a retomada")
            }
        }
        val out = motor(fake).transcribe(arquivo, { cancelar.get() }, {})
        assertEquals(TranscriptionOutcome.Status.CANCELLED, out.status)
        assertEquals("a retomada começou e foi cancelada", 2, fake.calls)
        assertEquals(listOf(10.0, 6.5).map { (it * 16_000).toInt() }, fake.sizes)
    }

    @Test(timeout = 180_000)
    fun `bloco de vinte minutos corta na pausa e a retomada segue ate o fim`() {
        val arquivo = wav("bloco-20min", 21 * 60, listOf(1199.0 to 1200.0))
        val fake = Fake { i, tamanho ->
            when (i) {
                0 -> {
                    assertEquals("bloco de vinte minutos", 20 * 60 * 16_000, tamanho)
                    texto("bloco", parcial = true, cobertas = 1190 * 16_000, motivo = "loop repetido", loop = true)
                }
                else -> {
                    assertEquals("retomada segue do ponto coberto ate o fim", 70 * 16_000, tamanho)
                    texto("final")
                }
            }
        }
        val out = motor(fake).transcribe(arquivo, { false }, {})
        assertFalse("bloco + retomada sem perda", out.partial)
        assertEquals("bloco final", out.text)
        assertEquals(2, fake.calls)
        assertNotEquals("a retomada não repete o bloco inteiro", fake.hashes[0], fake.hashes[1])
    }
}
