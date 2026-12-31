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
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * INT-32 — reprodução em JVM dos 12 cortes por repetição (`LOOP_ABORTED`)
 * gravados na INT-31, pelo caminho real do motor de arquivo:
 *
 * `WhisperOfflineEngine` (lê o WAV, corta em blocos, avança por parcial) ->
 * `OrtOfflineBackend` -> `WhisperOrtTranscriptionProducer` ->
 * `WhisperOrtTranscriber` (modo temporal) -> `WhisperOrtGenerator` ->
 * `WhisperOrtSegments`. Só a inferência é roteirizada: `WhisperOrtFakeBackend`
 * devolve os tokens EXATOS gravados na INT-31 (janela por janela); o detector de
 * repetição, o gerador, a segmentação e o laço de blocos são os de produção.
 *
 * O WAV é sintético: tem a duração real do arquivo e só a geometria de pausa
 * que importa (a pausa que fecha o bloco de 20 min do LONGA e, quando o ponto
 * de cobertura cai dentro de uma pausa real, a pausa até o seu fim). O áudio
 * em si é ignorado pela inferência roteirizada.
 *
 * Fixture: `int32/cortes-int32.json` + `int32/vocab-int32.json`, gerados a
 * partir de `evidencias/int31-emenda-30s-20261230/medicao` (tokens, offsets,
 * segmentos e tempos).
 */
class Int32RetomadaRepeticaoTest {
    @get:Rule val temp = TemporaryFolder()

    private fun recurso(nome: String): String =
        javaClass.classLoader!!.getResourceAsStream(nome)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("recurso ausente: $nome")

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val arquivosOrt = listOf(
        "encoder_model_int8.onnx" to WhisperOrtModelPackage.Role.ENCODER,
        "decoder_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER,
        "decoder_with_past_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER_WITH_PAST,
        "vocab.json" to WhisperOrtModelPackage.Role.TOKENIZER,
        "generation_config.json" to WhisperOrtModelPackage.Role.CONFIG,
    )

    private fun modelo(key: String): WhisperLocalModel = when (key) {
        "tiny" -> WhisperLocalModel.TINY
        "base" -> WhisperLocalModel.BASE
        "small" -> WhisperLocalModel.SMALL
        else -> WhisperLocalModel.V3TURBO
    }

    private fun tokenizerDoFixture(mapa: Map<String, Int>, especial: WhisperLocalModel) =
        WhisperOrtTokenizer.fromSubset(
            mapa,
            WhisperOrtModelCatalog.especiaisPara(especial.ortModel),
            WhisperOrtPrompt.END_OF_TEXT,
        )

    private fun politica(ml: WhisperLocalModel, maxLength: Int? = null): WhisperOrtGenerationPolicy {
        val ids = WhisperOrtModelCatalog.taskIdsPara(ml.ortModel)
        val prompt = WhisperOrtPrompt.forLanguageWithTimestamps("pt", ids.transcribe)!!
        // tiny/base/small têm o generation_config PRÓPRIO (50358 suprimido,
        // 50363 liberado); o frozenExport é o do turbo.
        val base = if (ml == WhisperLocalModel.V3TURBO) {
            WhisperOrtGenerationConfig.frozenExport()
        } else {
            WhisperOrtGenerationConfig.parse(recurso("ort/generation-config-small.json"))
        }
        val config = base.copy(
            maxLength = maxLength ?: base.maxLength,
            noTimestampsTokenId = ids.noTimestamps,
        )
        return WhisperOrtGenerationPolicy(
            prompt = prompt,
            transcribeTokenId = ids.transcribe,
            translateTokenId = ids.translate,
            noTimestampsTokenId = ids.noTimestamps,
            config = config,
            timestampMode = true,
        )
    }

    // ------------------------------------------------------------------ 12 cortes

    @Test(timeout = 2_400_000)
    fun `os 12 cortes gravados na INT-31 - cobertura verdadeira, retomada e texto recuperado`() {
        val doc = JSONObject(recurso("int32/cortes-int32.json"))
        val vocabJson = JSONObject(recurso("int32/vocab-int32.json")).getJSONObject("vocab")
        val mapa = HashMap<String, Int>()
        for (k in vocabJson.keys()) mapa[k] = vocabJson.getInt(k)
        val textoRec = doc.getJSONObject("texto_recuperacao")
        val casos = doc.getJSONArray("casos")
        val filtro = System.getenv("INT32_CASO")
        var rodados = 0
        for (i in 0 until casos.length()) {
            val caso = casos.getJSONObject(i)
            if (!filtro.isNullOrBlank() && !caso.getString("id").contains(filtro)) continue
            println("INT32 " + rodarCaso(caso, mapa, textoRec))
            rodados++
        }
        if (filtro.isNullOrBlank()) assertEquals("12 cortes gravados na INT-31", 12, rodados)
    }

    private fun rodarCaso(caso: JSONObject, mapa: Map<String, Int>, textoRec: JSONObject): String {
        val tag = caso.getString("id")
        val ml = modelo(caso.getString("modelo"))
        val policy = politica(ml)
        val tokenizer = tokenizerDoFixture(mapa, ml)
        val janelas = caso.getJSONArray("janelas")
        val scripts = ArrayList<List<Int>>()
        var janelaAbortada = -1
        for (i in 0 until janelas.length()) {
            val w = janelas.getJSONObject(i)
            val tokens = w.getJSONArray("tokens").let { a -> List(a.length()) { a.getInt(it) } }
            if (w.getString("stop") == "LOOP_ABORTED") {
                janelaAbortada = i
                scripts += gatilhoDeRepeticao(tokens, textoRec)
            } else {
                scripts += tokens + WhisperOrtPrompt.END_OF_TEXT
            }
        }
        assertTrue("[$tag] janela LOOP_ABORTED presente na fixture", janelaAbortada >= 0)

        // Depois da retomada, janelas sintéticas de 30 s ate o fim do audio.
        val amostras = caso.getLong("amostras").toInt()
        val retomaEsp = caso.getInt("resume_fix_amostras")
        val nRec = ((amostras - retomaEsp + 479_999) / 480_000)
        val modeloRec = templateDeRecuperacao(textoRec)
        repeat(nRec) { scripts += modeloRec }

        val aberto = abrirOrt(tag, tokenizer, policy, scripts)
        val fake = aberto.fake
        val ort = aberto.backend
        val pkg = aberto.pkg
        val cache = aberto.cache
        val chamadas = ArrayList<Int>()
        val resultados = ArrayList<WhisperOfflineChunk.Text>()
        val backend = object : WhisperOfflineBackend {
            override val routeLabel: String get() = ort.routeLabel
            override val params: Map<String, Any?> get() = ort.params
            override fun transcribeChunk(
                pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit,
            ): WhisperOfflineChunk {
                chamadas += pcm.size
                val r = ort.transcribeChunk(pcm, cancel, onPartialText)
                if (r is WhisperOfflineChunk.Text) resultados += r
                return r
            }
            override fun transcribeChunk(
                pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit, onProgress: (Int) -> Unit,
            ): WhisperOfflineChunk {
                chamadas += pcm.size
                val r = ort.transcribeChunk(pcm, cancel, onPartialText, onProgress)
                if (r is WhisperOfflineChunk.Text) resultados += r
                return r
            }
            override fun diagnostics(): WhisperOfflineDiagnostics? = ort.diagnostics()
            override fun close() { ort.close() }
        }
        val wav = wavSintetico(caso)
        val engine = WhisperOfflineEngine("int32-$tag", PreviewBlockRoute.ORT_CPU, "pt", backend)
        val out = try {
            engine.transcribe(wav, { false }, {})
        } finally {
            runCatching { engine.close() }
            runCatching { cache.closeAll() }
            runCatching { pkg.close() }
            wav.delete()
        }

        val fimAmostras = Math.round(caso.getDouble("fim_confiavel_s") * 16_000.0).toInt()
        val chamadasTxt = chamadas.joinToString(",")
        println(
            "INT32DBG [$tag] chamadas=$chamadasTxt resultados=${resultados.size} feitos=${fake.encodeCalls} " +
                "r0=${resultados.firstOrNull()?.let { "partial=${it.partial} covered=${it.coveredSamples} " +
                    "reason=${it.partialReason} texto=${it.text.take(40)}" }} " +
                "out=${out.status} partial=${out.partial} msg='${out.message}'",
        )
        assertEquals("[$tag] duas chamadas ao produtor (bloco 0 + retomada)", 2, chamadas.size)
        assertEquals("[$tag] bloco 0 intacto", caso.getInt("chunk0_amostras"), chamadas[0])
        assertEquals(
            "[$tag] retoma em $retomaEsp (amostras) — chamadas=$chamadasTxt",
            amostras - retomaEsp, chamadas[1],
        )
        assertTrue("[$tag] primeiro resultado e parcial", resultados.isNotEmpty() && resultados[0].partial)
        assertEquals(
            "[$tag] cobertura verdadeira = fim do último tempo fechado ($fimAmostras amostras)",
            fimAmostras, resultados[0].coveredSamples,
        )
        assertTrue(
            "[$tag] motivo do parcial e repetição: ${resultados[0].partialReason}",
            resultados[0].partialReason?.let { it.contains("loop") || it.contains("ngrama") } == true,
        )
        assertFalse("[$tag] recuperado NÃO é parcial: msg='${out.message}'", out.partial)
        assertEquals("[$tag] status", TranscriptionOutcome.Status.SUCCESS, out.status)
        assertFalse(
            "[$tag] aviso honesto só quando falta: msg='${out.message}'",
            out.message.contains("sem transcrição") || out.message.contains("parcial"),
        )
        val prefixo = resultados[0].text.trim().replace(Regex("\\s+"), " ")
        assertTrue(
            "[$tag] prefixo mantido no texto final: prefixo='$prefixo' final='${out.text.take(90)}'",
            out.text.trim().replace(Regex("\\s+"), " ").startsWith(prefixo),
        )
        assertTrue("[$tag] texto recuperado presente: '${out.text.takeLast(60)}'", out.text.trim().endsWith("sim"))
        assertEquals(
            "[$tag] janelas roteirizadas consumidas",
            janelas.length() + nRec, fake.encodeCalls,
        )
        return "$tag fim=${caso.getDouble("fim_confiavel_s")} retoma=${retomaEsp / 16000.0}s " +
            "chamadas=$chamadasTxt parcial=false aviso='' textos_janelas=${janelas.length()} rec=$nRec"
    }

    /** Bloco de tokens que dispara o detector no fim exato do prefixo mantido. */
    private fun gatilhoDeRepeticao(mantidos: List<Int>, textoRec: JSONObject): List<Int> {
        val texto = mantidos.filter { it < 50_257 }
        val candidatos = listOf(textoRec.getInt("sim"), textoRec.getInt("a"), textoRec.getInt("e"))
        for (x in candidatos) {
            for (y in candidatos) {
                val bloco = List(4) { listOf(x, y) }.flatten()
                val achado = WhisperOrtLiveLoop.detectar((texto + bloco).toIntArray())
                if (achado != null && achado.inicio == texto.size) return mantidos + bloco
            }
        }
        error("sem gatilho de repetição para prefixo de ${texto.size} tokens de texto")
    }

    /** Janela de 30 s que fecha dois segmentos e consome a janela (fim simples). */
    private fun templateDeRecuperacao(textoRec: JSONObject): List<Int> {
        val sim = textoRec.getInt("sim")
        val begin = WhisperOrtPrompt.NO_TIMESTAMPS + 1 // turbo: <|0.00|> = 50365
        return listOf(begin, sim, begin + 1_000, begin + 1_000, sim, begin + 1_400)
    }

    private data class OrtAberto(
        val fake: WhisperOrtFakeBackend,
        val backend: OrtOfflineBackend,
        val pkg: WhisperOrtPackageInstaller.Validated,
        val cache: WhisperOrtSessionCache,
        val tokenizer: WhisperOrtTokenizer,
    )

    private fun abrirOrt(
        tag: String,
        tokenizer: WhisperOrtTokenizer,
        policy: WhisperOrtGenerationPolicy,
        scripts: List<List<Int>>,
    ): OrtAberto {
        val root = temp.newFolder("ort-$tag")
        val staging = temp.newFolder("stg-$tag")
        for ((nome, _) in arquivosOrt) File(staging, nome).writeBytes("$tag:$nome".toByteArray())
        val entries = arquivosOrt.map { (nome, role) ->
            val bytes = "$tag:$nome".toByteArray()
            WhisperOrtModelCatalog.Entry(nome, bytes.size.toLong(), sha(bytes), role)
        }
        val id = WhisperOrtModelPackage.Identity("int32-$tag", "r", "int8", "CPU", 14)
        val inst = WhisperOrtPackageInstaller.install(staging, root, id, entries)
        assertTrue("instala ORT fake $tag: $inst", inst is WhisperOrtPackageInstaller.Outcome.Ready)
        val pkg = (WhisperOrtPackageInstaller.openVersion(root, id, entries)
            as WhisperOrtPackageInstaller.Outcome.Ready).validated
        val fake = WhisperOrtFakeBackend(
            scripts, vocabSize = tokenizer.vocabSize, baseline = -30f,
        )
        val cache = WhisperOrtSessionCache(
            open = { },
            abrirPorRota = { _, _, _, _, _ -> fake },
        )
        val producer = WhisperOrtTranscriptionProducer(cache = cache, tokenizer = tokenizer)
        val ort = OrtOfflineBackend(
            producer = producer,
            pkg = pkg,
            policy = policy,
            threads = 2,
            rota = WhisperOrtHtpAdmissao.ROTA_CPU,
            identity = "",
            snapshot = null,
            params = mapOf("rota" to WhisperOrtHtpAdmissao.ROTA_CPU),
            closeCache = { cache.closeAll() },
        )
        return OrtAberto(fake, ort, pkg, cache, tokenizer)
    }

    // ------------------------------------------------------------------ WAV sintetico

    private fun wavSintetico(caso: JSONObject): File {
        val file = File(temp.root, "int32-" + caso.getString("id") + ".wav")
        val amostras = caso.getLong("amostras").toInt()
        val fim = Math.round(caso.getDouble("fim_confiavel_s") * 16_000.0).toInt()
        val retoma = caso.getInt("resume_fix_amostras")
        // pausa real que cobre o ponto de cobertura -> ponto de retomada e o fim dela
        val z1 = if (retoma > fim) fim..(retoma - 1) else IntRange.EMPTY
        // pausa que corta o bloco de 20 min do LONGA em chunk0_s (0,5 s antes)
        val z2 = if (caso.getString("chunk0_corte") == "PAUSA") {
            val corte = caso.getInt("chunk0_amostras")
            (corte - 8_000)..(corte - 1)
        } else IntRange.EMPTY
        val h = ByteArray(44)
        fun ascii(off: Int, s: String) { for (i in s.indices) h[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte()
            h[off + 2] = (v ushr 16).toByte(); h[off + 3] = (v ushr 24).toByte()
        }
        fun i16(off: Int, v: Int) { h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte() }
        val dataBytes = amostras * 2
        ascii(0, "RIFF"); i32(4, 36 + dataBytes); ascii(8, "WAVE"); ascii(12, "fmt ")
        i32(16, 16); i16(20, 1); i16(22, 1); i32(24, 16_000); i32(28, 32_000)
        i16(32, 2); i16(34, 16); ascii(36, "data"); i32(40, dataBytes)
        val bloco = 16_000
        val bytes = ByteArray(bloco * 2)
        FileOutputStream(file).use { out ->
            out.write(h)
            var i = 0
            while (i < amostras) {
                val n = minOf(bloco, amostras - i)
                for (j in 0 until n) {
                    val k = i + j
                    val sil = k in z1 || k in z2
                    val v = if (sil) 0 else 3_276 // 0,1 em Int16 ~ -20 dB
                    bytes[2 * j] = (v and 0xFF).toByte()
                    bytes[2 * j + 1] = ((v shr 8) and 0xFF).toByte()
                }
                out.write(bytes, 0, n * 2)
                i += n
            }
        }
        return file
    }

    // ------------------------------------------------------------------ retomada limitada

    /**
     * INT-33 — repetição insistente na MESMA região (a cobertura não avança):
     * no primeiro ponto o início ainda avança até a cobertura; depois, sem
     * avanço, a janela encurta até uma pausa; esgotadas as entradas
     * diferentes, sai pela próxima pausa com o aviso do intervalo REAL. O
     * teste usa um backend que nunca devolve bloco limpo para provar que o
     * laço termina em tempo limitado.
     */
    @Test(timeout = 120_000)
    fun `repeticao insistente na mesma regiao termina com avisos reais`() {
        val wav = File(temp.root, "insistente.wav")
        val total = 60 * 16_000
        val h = ByteArray(44)
        fun ascii(off: Int, s: String) { for (i in s.indices) h[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte()
            h[off + 2] = (v ushr 16).toByte(); h[off + 3] = (v ushr 24).toByte()
        }
        fun i16(off: Int, v: Int) { h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte() }
        ascii(0, "RIFF"); i32(4, 36 + total * 2); ascii(8, "WAVE"); ascii(12, "fmt ")
        i32(16, 16); i16(20, 1); i16(22, 1); i32(24, 16_000); i32(28, 32_000)
        i16(32, 2); i16(34, 16); ascii(36, "data"); i32(40, total * 2)
        FileOutputStream(wav).use { out ->
            out.write(h)
            val bytes = ByteArray(32_000)
            for (s in 0 until 60) {
                val sil = s == 30
                for (j in 0 until 16_000) {
                    val v = if (sil) 0 else 3_276
                    bytes[2 * j] = (v and 0xFF).toByte()
                    bytes[2 * j + 1] = ((v shr 8) and 0xFF).toByte()
                }
                out.write(bytes)
            }
        }
        val chamadas = ArrayList<Int>()
        val fake = object : WhisperOfflineBackend {
            override val routeLabel = "fake"
            override val params: Map<String, Any?> = mapOf("rota" to "fake")
            override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit): WhisperOfflineChunk {
                chamadas += pcm.size
                return if (chamadas.size == 1) {
                    WhisperOfflineChunk.Text(
                        "", "fake", partial = true, coveredSamples = 5 * 16_000,
                        partialReason = "loop repetido", loopAbortado = true,
                    )
                } else {
                    WhisperOfflineChunk.Text(
                        "", "fake", partial = true, coveredSamples = 0,
                        partialReason = "loop repetido", loopAbortado = true,
                    )
                }
            }
            override fun close() {}
        }
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.ORT_CPU, "pt", fake)
        val out = engine.transcribe(wav, { false }, {})
        println("INT32DBG [insistente] chamadas=${chamadas.joinToString(",")} status=${out.status} partial=${out.partial} msg='${out.message}' texto='${out.text}'")
        assertEquals(
            "início avança até 5 s, encurta até 26 s e depois sai para a pausa em 31 s",
            listOf(960_000, 880_000, 416_000, 464_000), chamadas,
        )
        assertEquals("cada tentativa usa entrada diferente", 4, chamadas.toSet().size)
        assertTrue("parcial mantido: '${out.message}'", out.partial)
        assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
        assertEquals("", out.text)
        assertTrue(
            "primeiro intervalo real: '${out.message}'",
            out.message.contains("sem transcrição 5000-31000 ms"),
        )
        assertTrue(
            "segundo intervalo real: '${out.message}'",
            out.message.contains("sem transcrição 31000-60000 ms"),
        )
        assertTrue("motivo no aviso: '${out.message}'", out.message.contains("loop repetido"))
    }

    // ------------------------------------------------------------------ limite de tokens

    /**
     * A parada por LIMITE DE TOKENS usa a MESMA regra de cobertura: o parcial
     * não pode declarar coberto o fim da janela quando o último tempo fechado
     * do texto mantido ficou antes (aqui: 4,90 s numa janela de 5,00 s).
     */
    @Test(timeout = 120_000)
    fun `limite de tokens nao declara coberto o fim da janela`() {
        val ml = WhisperLocalModel.V3TURBO
        val policy = politica(ml, maxLength = 8) // prompt 3 -> orçamento 5 tokens
        val vocab = javaClass.classLoader!!.getResourceAsStream("int32/vocab-int32.json")!!
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }.getJSONObject("vocab")
        val mapa = HashMap<String, Int>()
        for (k in vocab.keys()) mapa[k] = vocab.getInt(k)
        val tokenizer = tokenizerDoFixture(mapa, ml)
        val begin = WhisperOrtPrompt.NO_TIMESTAMPS + 1 // 50365
        val ts2 = begin + 100     // 2,00 s
        val ts29 = begin + 145    // 2,90 s
        val scripts = listOf(
            // janela 0: [begin, a, ts2, ts2, a] -> 5 tokens (orçamento) -> MAX_TOKENS
            listOf(begin, 65, ts2, ts2, 65),
            // janela 1 (offset 2,00 s): fecha em 2,90 s com fim simples -> seek ao fim
            listOf(begin, 65, ts29),
        )
        val aberto = abrirOrt("tok", tokenizer, policy, scripts)
        try {
            val pcm = FloatArray(5 * 16_000) { 0.1f }
            val r = aberto.backend.transcribeChunk(pcm, { false }, {}) as WhisperOfflineChunk.Text
            println("INT32DBG [tok] partial=${r.partial} covered=${r.coveredSamples} reason=${r.partialReason} texto='${r.text}'")
            assertTrue("parcial", r.partial)
            assertTrue("motivo registrado: ${r.partialReason}", !r.partialReason.isNullOrBlank())
            assertEquals(
                "cobertura verdadeira 4,90 s (78400 amostras), não o fim da janela de 5 s",
                78_400, r.coveredSamples,
            )
        } finally {
            runCatching { aberto.cache.closeAll() }
            runCatching { aberto.pkg.close() }
        }
    }

    // ------------------------------------------------------------------ ao vivo nao muda

    /**
     * O AO VIVO mantém exatamente a regra antiga: a janela abortada publica o
     * segmento que `retrieve` devolveu (inclusive a cauda aberta) e retorna na
     * hora, sem retomada. O arquivo (!aoVivo) descarta a cauda aberta e deixa a
     * retomada para o motor.
     */
    @Test(timeout = 120_000)
    fun `ao vivo mantem a regra antiga da cauda aberta e nao retoma`() {
        val ml = WhisperLocalModel.TINY
        val vocab = javaClass.classLoader!!.getResourceAsStream("int32/vocab-int32.json")!!
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }.getJSONObject("vocab")
        val mapa = HashMap<String, Int>()
        for (k in vocab.keys()) mapa[k] = vocab.getInt(k)
        val tokenizer = tokenizerDoFixture(mapa, ml)
        val policy = politica(ml)
        val doc = JSONObject(recurso("int32/cortes-int32.json"))
        val caso = doc.getJSONArray("casos").let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.first { it.getString("id") == "pja110-tiny-N3" }
        }
        val janela = caso.getJSONArray("janelas").let { a -> a.getJSONObject(a.length() - 1) }
        val mantidos = janela.getJSONArray("tokens").let { a -> List(a.length()) { a.getInt(it) } }
        val script = gatilhoDeRepeticao(mantidos, doc.getJSONObject("texto_recuperacao"))
        val pcm = FloatArray(5 * 16_000) { 0.1f }

        val vivo = WhisperOrtFakeBackend(
            listOf(script), vocabSize = tokenizer.vocabSize, baseline = -30f,
        )
        val rv = WhisperOrtTranscriber(tokenizer, policy, aoVivo = true).transcribe(vivo, pcm)
        assertEquals("ao vivo para na primeira janela", 1, vivo.encodeCalls)
        assertEquals(WhisperOrtOutcome.PARTIAL, rv.outcome)
        assertEquals("cauda aberta preservada como antes", "e dois sete, zero", rv.text.trim())

        val arquivo = WhisperOrtFakeBackend(
            listOf(script), vocabSize = tokenizer.vocabSize, baseline = -30f,
        )
        val rf = WhisperOrtTranscriber(tokenizer, policy, aoVivo = false).transcribe(arquivo, pcm)
        assertEquals("arquivo também para na janela abortada (o motor retoma)", 1, arquivo.encodeCalls)
        assertEquals(WhisperOrtOutcome.PARTIAL, rf.outcome)
        assertEquals("arquivo não publica a cauda aberta", "", rf.text.trim())
        assertTrue("loop registrado", rf.loopAbortado)
    }
}
