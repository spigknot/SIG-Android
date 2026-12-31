package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-34 — a junção do texto da retomada depois de uma repetição.
 *
 * Os testes usam o [WhisperOfflineEngine] real com um backend roteirizado.
 * A pausa em 5,0–5,5 s faz o ponto de cobertura de 5,0 s ser retomado depois
 * do fim dela (5,5 s), como no laço de produção; o restante do WAV é a janela
 * de retomada. Nenhuma regra de junção é reimplementada aqui.
 */
class Int34AjusteFinalTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fake(
        private val responder: (Int, Int) -> WhisperOfflineChunk,
    ) : WhisperOfflineBackend {
        val sizes = ArrayList<Int>()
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
            return responder(i, pcm.size)
        }

        override fun close() {}
    }

    private fun texto(
        valor: String,
        parcial: Boolean = false,
        cobertas: Int? = null,
        motivo: String? = null,
        loop: Boolean = false,
        semFala: Boolean = false,
        tempos: List<Long>? = null,
    ): WhisperOfflineChunk.Text = WhisperOfflineChunk.Text(
        text = valor,
        route = "fake",
        partial = parcial,
        coveredSamples = cobertas,
        partialReason = motivo,
        loopAbortado = loop,
        noSpeech = semFala,
        wordEndMs = tempos,
    )

    private fun recurso(nome: String): String =
        javaClass.classLoader!!.getResourceAsStream(nome)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("recurso ausente: $nome")

    /**
     * WAV sintético com fala de amplitude constante e silêncio digital exato
     * nas pausas indicadas em segundos `[inicio, fim)`.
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

    /**
     * WAV de 20 s com uma pausa em 5,0–5,5 s. O primeiro parcial (cobertura de
     * 5,0 s) retoma em 5,5 s, e a segunda chamada recebe todo o resto (14,5 s).
     */
    private fun wavRetomada(nome: String, segundos: Int = 20): File =
        wav(nome, segundos, listOf(5.0 to 5.5))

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

    private fun loopInicial(
        fakeText: String,
        motivo: String = "loop repetido",
        loop: Boolean = true,
    ): WhisperOfflineChunk.Text =
        texto(fakeText, parcial = true, cobertas = 5 * 16_000, motivo = motivo, loop = loop)

    @Test(timeout = 120_000)
    fun `EST-B gravado na INT-33 corta a reescuta sem perder numero oitenta e sete`() {
        val doc = JSONObject(recurso("int34/est-b-textos.json"))
        val anterior = doc.getString("anterior")
        val novo = doc.getString("novo")
        val esperado = doc.getString("esperado")
        assertTrue(anterior.endsWith("residente na rua projetada"))
        assertTrue(novo.startsWith("com um treinete cinco um treinete seis oito zero residente na rua projetada"))
        assertTrue(esperado.contains("residente na rua projetada número oitete e sete conjunto abitacional"))
        assertFalse(esperado.contains("com um treinete"))
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        val out = motor(fake).transcribe(wavRetomada("estb"), { false }, {})
        assertEquals("a reescrita gravada do EST-B some e o número seguinte continua", esperado, out.text)
        assertEquals("texto fechado seguido da retomada", 2, fake.calls)
        assertEquals("a janela de retomada começa em 5,5 s", 14 * 16_000 + 8_000, fake.sizes[1])
    }

    @Test(timeout = 120_000)
    fun `reescuta compara sem acento caixa pontuacao e remove ate o fim da ocorrencia`() {
        val anterior = "A decisão foi tomada em São Paulo."
        val novo = "TOMADA, EM SÃO PAULO! Seguindo com o relato."
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        val out = motor(fake).transcribe(wavRetomada("normalizado"), { false }, {})
        assertEquals(
            "A decisão foi tomada em São Paulo. Seguindo com o relato.",
            out.text,
        )
        assertFalse(out.partial)
        assertEquals("", out.message)
    }

    @Test(timeout = 120_000)
    fun `texto novo formado so pela reescuta nao duplica o texto fechado`() {
        val anterior = "esta frase ja foi escrita antes"
        val novo = "Esta frase já foi escrita antes."
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        // Janela de retomada de 6,5 s: a reescuta de 6 palavras termina,
        // pela estimativa proporcional sem tempos do motor, antes dos 8,0 s.
        val out = motor(fake).transcribe(wavRetomada("so-reescuta", 12), { false }, {})
        assertEquals(anterior, out.text)
        assertFalse(out.partial)
        assertEquals("", out.message)
        assertEquals(2, fake.calls)
    }

    @Test(timeout = 120_000)
    fun `tres palavras iguais nao sao cortadas`() {
        val anterior = "primeiro trecho tres palavras iguais"
        val novo = "tres palavras iguais seguidas do resto"
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        val out = motor(fake).transcribe(wavRetomada("tres-palavras"), { false }, {})
        assertEquals("$anterior $novo", out.text)
    }

    @Test(timeout = 120_000)
    fun `repeticao legitima dita duas vezes fora do ponto de retomada e preservada`() {
        val primeira = "o aviso precisa ser repetido agora"
        val segunda = "o aviso precisa ser repetido agora de novo"
        val fake = Fake { i, _ -> if (i == 0) texto(primeira) else texto(segunda) }
        val out = motor(fake, maxChunkSamples = 10 * 16_000)
            .transcribe(wav("legitima", 20), { false }, {})
        assertEquals("$primeira $segunda", out.text)
        assertEquals(2, fake.calls)
    }

    @Test(timeout = 120_000)
    fun `retomada depois de limite de tokens nao aplica a regra de reescuta`() {
        val anterior = "o ajuste termina com quatro palavras finais"
        val novo = "com quatro palavras finais continuando o relato"
        val fake = Fake { i, _ ->
            if (i == 0) loopInicial(anterior, motivo = "limite de tokens", loop = false)
            else texto(novo)
        }
        val out = motor(fake).transcribe(wavRetomada("limite-tokens"), { false }, {})
        assertEquals("$anterior $novo", out.text)
        assertTrue("o aviso da base continua: '${out.message}'", out.partial)
        assertTrue(out.message.contains("limite de tokens"))
    }

    @Test(timeout = 120_000)
    fun `frase igual longe do comeco em palavras nao e cortada`() {
        val anterior = "o relato termina com quatro palavras finais"
        val preenchimento = "um dois tres quatro cinco seis sete oito nove dez onze doze treze quatorze quinze dezesseis"
        val novo = "$preenchimento com quatro palavras finais e acabou"
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        val out = motor(fake).transcribe(wavRetomada("longe-palavras"), { false }, {})
        assertEquals("$anterior $novo", out.text)
    }

    @Test(timeout = 120_000)
    fun `frase igual longe do comeco em segundos nao e cortada`() {
        // Janela de retomada com 119,5 s e só 31 palavras: o fim da ocorrência
        // (4 palavras, ainda dentro dos 16 tokens) fica bem depois de 8 s.
        val anterior = "o ponto termina em cinco seis sete oito"
        val preenchimento = (('a'..'z')).joinToString(" ")
        val novo = "cinco seis sete oito $preenchimento fim"
        val fake = Fake { i, _ -> if (i == 0) loopInicial(anterior) else texto(novo) }
        val out = motor(fake).transcribe(wavRetomada("longe-segundos", 125), { false }, {})
        assertEquals("$anterior $novo", out.text)
        assertEquals(2, fake.calls)
    }

    @Test(timeout = 120_000)
    fun `janela de retomada vazia com fala mantem a pendencia e avisa o intervalo real`() {
        val anterior = "trecho inicial"
        val fake = Fake { i, _ ->
            if (i == 0) loopInicial(anterior)
            else texto("", semFala = true)
        }
        val out = motor(fake).transcribe(wavRetomada("vazia-fala"), { false }, {})
        assertTrue("não pode virar sucesso pleno: '${out.message}'", out.partial)
        assertEquals(anterior, out.text)
        assertTrue(
            "aviso com o intervalo real de 5,5 a 20 s: '${out.message}'",
            out.message.contains("sem transcrição 5500-20000 ms"),
        )
        assertEquals("não inventa uma janela além da vazia sem pausa", 2, fake.calls)
    }

    @Test(timeout = 120_000)
    fun `janela vazia com silencio nao vira perda nem gera aviso`() {
        val fake = Fake { i, _ ->
            if (i == 0) texto("inicio presente")
            else texto("", semFala = true)
        }
        // Segunda janela (10–20 s) inteiramente silenciosa.
        val out = motor(fake, maxChunkSamples = 10 * 16_000)
            .transcribe(wav("vazia-silencio", 20, listOf(10.0 to 20.0)), { false }, {})
        assertFalse("silêncio não é fala perdida: '${out.message}'", out.partial)
        assertEquals("inicio presente", out.text)
        assertEquals("", out.message)
        assertEquals(2, fake.calls)
    }

    @Test(timeout = 120_000)
    fun `tempos do motor abaixo de oito segundos cortam mesmo em janela longa`() {
        val anterior = "o ponto termina em cinco seis sete oito"
        val preenchimento = (('a'..'z')).joinToString(" ")
        val novo = "cinco seis sete oito $preenchimento fim"
        val palavras = Regex("[\\p{L}\\p{N}]+").findAll(novo).map { it.value }.toList()
        // O fim da quarta palavra é 800 ms; a proporção pela janela de 119,5 s
        // sozinha diria mais de 8 s e não cortaria.
        val tempos = palavras.indices.map { (it + 1) * 200L }
        val fake = Fake { i, _ ->
            if (i == 0) loopInicial(anterior)
            else texto(novo, tempos = tempos)
        }
        val out = motor(fake).transcribe(wavRetomada("tempos-curtos", 125), { false }, {})
        assertEquals("$anterior $preenchimento fim", out.text)
    }

    @Test(timeout = 120_000)
    fun `tempos do motor depois de oito segundos nao cortam mesmo em janela curta`() {
        val anterior = "o ponto termina em cinco seis sete oito"
        val novo = "cinco seis sete oito continuando o relato"
        val palavras = Regex("[\\p{L}\\p{N}]+").findAll(novo).map { it.value }.toList()
        val tempos = palavras.indices.map { i ->
            when {
                i < 3 -> (i + 1) * 1000L
                else -> 8_500L + (i - 3) * 100L
            }
        }
        val fake = Fake { i, _ ->
            if (i == 0) loopInicial(anterior)
            else texto(novo, tempos = tempos)
        }
        val out = motor(fake).transcribe(wavRetomada("tempos-longos"), { false }, {})
        assertEquals("$anterior $novo", out.text)
    }

    @Test(timeout = 120_000)
    fun `tempos de palavra do ORT sao estimados dentro dos segmentos fechados`() {
        val janela = WhisperOrtWindow(offsetSamples = 0, usableSamples = 16_000, paddedSamples = 16_000)
        val geracao = WhisperOrtGeneration(
            text = "alpha beta gamma delta",
            tokens = emptyList(),
            stopReason = WhisperOrtStopReason.EOS,
            steps = 0,
            firstTokenMillis = 0,
            totalMillis = 0,
        )
        val resultado = WhisperOrtWindowResult(
            window = janela,
            generation = geracao,
            publishedSegments = listOf(
                WhisperOrtSegments.Segment(1.0, 3.0, "alpha beta"),
                WhisperOrtSegments.Segment(3.0, 5.0, "gamma delta"),
            ),
        )
        assertEquals(
            listOf(2_111L, 3_000L, 4_000L, 5_000L),
            WhisperRetomadaDedupe.temposFimMs("alpha beta gamma delta", listOf(resultado)),
        )
    }
}
