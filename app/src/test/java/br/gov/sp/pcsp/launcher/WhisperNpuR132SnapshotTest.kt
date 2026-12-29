package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * R132/T02 — SNAPSHOT VERIFICADO, identidade com SHA inteiro e disjuntor por
 * artefato.
 *
 * Defeitos que estes casos prendem (revisão da R131 §2.3):
 *
 * 1. a chave guardava só 12 dígitos do SHA — `IdentidadeNpu` abreviada;
 * 2. admissão, abertura, lease e contador liam o disco em momentos distintos;
 * 3. o derivado `-i16` alterado de MESMO TAMANHO passava pelo `prontos` barato;
 * 4. o contador da identidade não migrava `falhas`/`versao` da 82 nem a chave
 *    abreviada da R130, e podia misturar versões;
 * 5. `registrarSucesso` zerava falhas em retorno que não é `SUCCESS` HTP.
 */
class WhisperNpuR132SnapshotTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(b).joinToString("") { "%02x".format(it) }

    private val contratoFloat: WhisperNpuModelos.Contrato
        get() = requireNotNull(WhisperNpuModelos.contratoDe(WhisperOrtModelCatalog.MODEL_TINY))

    /** Diretório do pacote float sintético, com manifesto e marcador. */
    private fun pacoteFloat(nome: String = "tiny"): File {
        val c = contratoFloat
        val dir = temp.newFolder(nome)
        val bytes = linkedMapOf(
            "encoder" to listOf(
                "encoder.bin" to ByteArray(2048) { (it + 3).toByte() },
                "encoder-wrapper-f16.onnx" to ByteArray(1024) { (it + 1).toByte() },
            ),
            "decoder" to listOf(
                "decoder.bin" to ByteArray(2048) { (it + 5).toByte() },
                "decoder-wrapper-f16.onnx" to ByteArray(1024) { (it + 7).toByte() },
            ),
        )
        bytes.values.flatten().forEach { (n, b) -> File(dir, n).writeBytes(b) }
        val manifesto = buildString {
            append("{\n \"schema\": \"").append("sig-whisper-npu-pacote/v2").append("\",\n")
            append(" \"tipo_pacote\": \"float\",\n")
            append(" \"modelo\": \"").append(c.id).append("\",\n")
            append(" \"versao\": \"").append(c.versao).append("\",\n")
            append(" \"mel_bins\": ").append(c.melBins).append(",\n")
            append(" \"cache_posicoes\": ").append(WhisperNpuModelos.POSICOES_CACHE).append(",\n")
            append(" \"cache_self_passado\": ").append(WhisperNpuModelos.POSICOES_PASSADO).append(",\n")
            append(" \"camadas\": {\"encoder\": 4, \"decoder\": 4, \"projecoes_cruzadas\": 8},\n")
            append(" \"d_model\": 384, \"heads\": 6, \"head_dim\": 64, \"vocab\": 51865,\n")
            append(" \"cruzadas_no_encoder\": true,\n")
            append(" \"grafos\": [\n")
            // O parser do pacote float exige os grafos e os tensores por NOME.
            fun t(nome: String, dtype: String, forma: String) =
                """{"nome":"$nome","dtype":"$dtype","forma":[$forma]}"""
            val caches = (0 until 4).joinToString(",") { i ->
                t("k_cache_self_${i}_in", "QNN_DATATYPE_FLOAT_16", "12,1,64,199") + "," +
                    t("v_cache_self_${i}_in", "QNN_DATATYPE_FLOAT_16", "12,1,199,64") + "," +
                    t("k_cache_self_${i}_out", "QNN_DATATYPE_FLOAT_16", "12,1,64,199") + "," +
                    t("v_cache_self_${i}_out", "QNN_DATATYPE_FLOAT_16", "12,1,199,64")
            }
            val cruzadas = (0 until 8).joinToString(",") { i ->
                val nome = if (i < 4) "k_cache_cross_$i" else "v_cache_cross_${i - 4}"
                t(nome, "QNN_DATATYPE_FLOAT_16", "12,1,64,1500")
            }
            append("  {\"nome\":\"enc\",\"papel\":\"encoder\",\"o\":2,\"vtcm_mb\":8,")
            append("\"entradas\":[").append(t("input_features", "QNN_DATATYPE_FLOAT_16", "1,80,3000")).append("],")
            append("\"saidas\":[").append(t("sig_hidden", "QNN_DATATYPE_FLOAT_16", "1,1500,384"))
            append(",").append(cruzadas).append("]},\n")
            append("  {\"nome\":\"dec\",\"papel\":\"decoder\",\"o\":3,\"vtcm_mb\":8,")
            append("\"entradas\":[")
            append(t("input_ids", "QNN_DATATYPE_INT_32", "1,1")).append(',')
            append(t("position_ids", "QNN_DATATYPE_INT_32", "1")).append(',')
            append(t("attention_mask", "QNN_DATATYPE_FLOAT_16", "1,1,1,200")).append(',')
            append(caches).append(',').append(cruzadas)
            append("],\"saidas\":[")
            append(caches).append(',')
            append(t("logits", "QNN_DATATYPE_FLOAT_16", "1,51865,1,1"))
            append("]}],\n")
            append(" \"arquivos\": [\n")
            var total = 0
            for (pares in bytes.values) total += pares.size
            var emitidos = 0
            for ((papel, pares) in bytes) {
                for ((n, b) in pares) {
                    emitidos += 1
                    append("  {\"nome\": \"").append(n).append("\", \"papel\": \"").append(papel).append('"')
                    append(", \"bytes\": ").append(b.size)
                    append(", \"sha256\": \"").append(sha(b)).append("\"}")
                    if (emitidos != total) append(',')
                    append('\n')
                }
            }
            append(" ]\n}\n")
        }
        File(dir, WhisperNpuInstalador.NOME_MANIFESTO).writeText(manifesto)
        File(dir, WhisperNpuInstalador.MARCADOR).writeText("verificado=${c.versao}\n")
        return dir
    }

    // ------------------------------------------------------- identidade inteira

    @Test
    fun `identidade interna usa SHA inteiro e a apresentacao encurta`() {
        val sha64 = "a".repeat(60) + "0123"
        val artefato = WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-tiny", "1", sha64.uppercase(), "sm8550-ab")
        requireNotNull(artefato)
        assertEquals("SHA inteiro na chave interna", sha64, artefato.chave.substringAfterLast('|'))
        assertEquals("SoC normalizado", "SM8550", artefato.soc)
        assertTrue("apresentacao encurta", artefato.apresentacao.endsWith("aaaaaaaaaaaa…"))
        assertEquals("apresentacao nao serve de chave", 64, artefato.chave.substringAfterLast('|').length)
    }

    @Test
    fun `identidade recusa SHA abreviado e componente ausente`() {
        assertNull("sha curto", WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-tiny", "1", "a".repeat(12), "SM8550"))
        assertNull("sem sha", WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-tiny", "1", "", "SM8550"))
        assertNull("modelo desconhecido", WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-medium", "1", "a".repeat(64), "SM8550"))
    }

    @Test
    fun `sha inteiro separa dois pacotes que o abreviado nao separaria`() {
        val comum = "4f9c2a1b7e8d" // primeiros 12 dígitos iguais
        val a = WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-tiny", "1", comum + "a".repeat(52), "SM8550")!!
        val b = WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-tiny", "1", comum + "b".repeat(52), "SM8550")!!
        assertNotEquals("chave interna difere", a.chave, b.chave)
        assertEquals("apresentacao coincide (por isso nao serve de chave)", a.apresentacao, b.apresentacao)
    }

    // ------------------------------------------------------------ snapshot

    @Test
    fun `snapshot congela geracao manifesto e SHA de cada item`() {
        val dir = pacoteFloat()
        val resultado = WhisperNpuSnapshot.verificar(dir, "whisper-tiny", "SM8550")
        val ok = resultado as? WhisperNpuSnapshot.Resultado.Ok
            ?: error("snapshot recusou um pacote valido: $resultado")
        assertEquals("quatro itens", 4, ok.verificado.shaItens.size)
        assertEquals("versao do manifesto", contratoFloat.versao, ok.verificado.identidade.versao)
        assertFalse("sem derivado aqui", ok.verificado.mudou())
    }

    @Test
    fun `item alterado e recusado com causa tipada`() {
        val dir = pacoteFloat()
        val arquivo = File(dir, "encoder-wrapper-f16.onnx")
        val original = arquivo.readBytes()
        // Mesmo tamanho, conteúdo diferente: a recusa tem de ser por SHA, não por bytes.
        arquivo.writeBytes(original.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x33).toByte() })
        val resultado = WhisperNpuSnapshot.verificar(dir, "whisper-tiny", "SM8550")
        val recusa = resultado as WhisperNpuSnapshot.Resultado.Recusa
        assertEquals(WhisperNpuSnapshot.Tipo.SHA, recusa.tipo)
    }

    @Test
    fun `marcador ausente nao vira pacote pronto na admissao`() {
        val dir = pacoteFloat()
        File(dir, WhisperNpuInstalador.MARCADOR).delete()
        val recusa = WhisperNpuFloatInstalador.recusaNoDestino(
            contratoFloat, dir, WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        assertEquals("marcador ausente", recusa)
    }

    @Test
    fun `diretorio que muda durante a leitura e recusado com tipo GERACAO`() {
        val dir = pacoteFloat()
        var primeira = true
        val hashInjetado: (File) -> String = { arquivo ->
            if (primeira) {
                primeira = false
                // Um terceiro cria um arquivo no meio da verificação.
                File(dir, "intruso.txt").writeText("x")
            }
            sha(arquivo.readBytes())
        }
        val resultado = WhisperNpuSnapshot.verificar(dir, "whisper-tiny", "SM8550", hashInjetado)
        val recusa = resultado as WhisperNpuSnapshot.Resultado.Recusa
        assertEquals(WhisperNpuSnapshot.Tipo.GERACAO, recusa.tipo)
    }

    @Test
    fun `conferirGeracao recusa depois que o diretorio mudou`() {
        val dir = pacoteFloat()
        val geracao = WhisperNpuSnapshot.Geracao.de(dir)
        assertTrue(WhisperNpuSnapshot.Geracao.conferir(dir, geracao))
        File(dir, "novo.bin").writeText("depois")
        assertFalse("geracao mudou", WhisperNpuSnapshot.Geracao.conferir(dir, geracao))
    }

    // ------------------------------------------------------------ disjuntor

    private val intr = "whisper-small|SM8550|v2|" + "e".repeat(64)

    @Test
    fun `migra a chave abreviada da R130 sem somar contagens`() {
        val memória = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf("whisper-small|SM8550|v2|eeeeeeeeeeee" to 2), intr,
        )
        assertEquals("migrada por max", 2, memória.falhas)
        assertEquals("a memoria volta na chave atual", intr, memória.versao)
        assertTrue(
            "2 falhas ainda nao desligam",
            !WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memória, intr),
        )
    }

    @Test
    fun `migra a memoria da 82 quando nao existe chave nova`() {
        // A "chave solta" da 82 (`modelo|SoC|versao`) não nomeia o artefato — só a
        // versão —, então o histórico elegível que a migração aceita é a chave
        // abreviada da MESMA identidade (12 dígitos do SHA inteiro). Chave sem SHA
        // é de outro esquema e NÃO é importada: migrar por versão sozinha
        // misturaria dois pacotes diferentes que compartilham `v2`.
        val migrada = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf("whisper-small|SM8550|v2|eeeeeeeeeeee" to 3), intr,
        )
        assertEquals("historico elegivel migra", 3, migrada.falhas)
        assertTrue(
            "3 falhas da mesma identidade desligam",
            WhisperOrtHtpAdmissao.bloqueadoPorFalhas(migrada, intr),
        )
        val solta = WhisperOrtHtpAdmissao.migrarMemoria(mapOf("whisper-small|SM8550|v2" to 3), intr)
        assertEquals("chave sem SHA nao e importada", 0, solta.falhas)
    }

    @Test
    fun `nao mistura versao nem modelo nem SHA de outro artefato`() {
        val valores = mapOf(
            "whisper-small|SM8550|v3|" + "e".repeat(64) to 3, // outra versão
            "whisper-tiny|SM8550|v2|eeeeeeeeeeee" to 3, // outro modelo
            "whisper-small|SM8550|v2|ffffffffffff" to 3, // outro SHA
        )
        val memória = WhisperOrtHtpAdmissao.migrarMemoria(valores, intr)
        assertEquals("nada de fora entra", 0, memória.falhas)
        assertFalse(WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memória, intr))
    }

    @Test
    fun `contador ja zerado nunca ressuscita por chave abreviada`() {
        val memória = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(intr to 0, "whisper-small|SM8550|v2|eeeeeeeeeeee" to 3), intr,
        )
        assertEquals("a chave atual manda: zero e zero", 0, memória.falhas)
    }

    @Test
    fun `a contagem nunca passa do limite na migracao`() {
        val memória = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(intr to 7), intr,
        )
        assertEquals("saturada no limite", WhisperOrtHtpAdmissao.FALHAS_PARA_DESLIGAR, memória.falhas)
    }

    // ------------------------------------------------- cancelamento em voo

    @Test
    fun `so SUCCESS HTP com texto zera falhas`() {
        val ok = transcript(WhisperOrtOutcome.SUCCESS, "texto")
        val pedido = pedidoRequest()
        assertTrue(WhisperOrtTranscriptionProducer.zerarFalhasPermitido(ok, pedido))
        assertFalse(
            "CANCELLED nao zera",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(transcript(WhisperOrtOutcome.CANCELLED, "par"), pedido),
        )
        assertFalse(
            "ERROR nao zera",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(transcript(WhisperOrtOutcome.ERROR, "texto"), pedido),
        )
        assertFalse(
            "SUCCESS sem texto nao zera",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(transcript(WhisperOrtOutcome.SUCCESS, " "), pedido),
        )
        assertFalse(
            "cancelamento em voo nao zera",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(ok, pedidoRequest(cancelar = { true })),
        )
    }

    @Test
    fun `falha de runtime compartilhado e reconhecida pela fase e pelo tipo`() {
        // R133/T02 (B4) — sem olhar a mensagem: o TIPO do erro e a FASE decidem.
        val identidade = "whisper-tiny|SM8550|v2|" + "b".repeat(64)
        val runtime = WhisperNpuFalha.classificar(
            WhisperNpuFalha.Fase.CARREGAR_RUNTIME,
            UnsatisfiedLinkError("dlopen failed: libQnnHtp.so"),
            identidade,
        )
        assertEquals(WhisperNpuFalha.Escopo.RUNTIME_COMPARTILHADO, runtime.escopo)
        val grafo = WhisperNpuFalha.classificar(
            WhisperNpuFalha.Fase.RODAR_GRAFO,
            IllegalStateException("htp: encoder: QNN_ERROR: falha no grafo do tiny"),
            identidade,
        )
        assertEquals(WhisperNpuFalha.Escopo.PACOTE, grafo.escopo)
        assertFalse(
            "falha do encoder de um pacote nao e runtime",
            grafo.escopo == WhisperNpuFalha.Escopo.RUNTIME_COMPARTILHADO,
        )
    }

    private fun transcript(outcome: WhisperOrtOutcome, texto: String) = WhisperOrtTranscript(
        text = texto,
        windows = emptyList(),
        outcome = outcome,
        stop = WhisperOrtStopReason.EOS,
        totalMillis = 1,
    )

    private fun pedidoRequest(cancelar: () -> Boolean = { false }) =
        WhisperOrtTranscriptionProducer.Request(
            jobId = "job-r132",
            attempt = 1,
            pcm = FloatArray(16_000),
            policy = WhisperOrtGenerationPolicy(),
            rota = WhisperOrtHtpAdmissao.ROTA_HTP,
            isCancelled = cancelar,
            identidadeNpu = intr,
        )
}
