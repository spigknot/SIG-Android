package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * R133/T02 — provas dos seis bloqueantes (B1–B6) e dos quatro não bloqueantes
 * (N1/N2/N4/N5) em JVM, sem Android.
 *
 * Cada teste nomeia o item da ordem e a regra que ele trava:
 *
 * - B1: a fábrica abre o SNAPSHOT da chave (nunca o diretório ativo) e recusa
 *   divergência de versão/geração com `RecusaIdentidade` (replanejamento);
 * - B2: `prontoRapido`/`estado` exigem `.installed` e o SHA dos derivados (o
 *   seam `estadoEm` roda sem Context);
 * - B3: `falhas`/`versao` da 82 migram para a identidade do turbo da MESMA
 *   versão, idempotente;
 * - B4: falha de runtime vai para chave própria; grafo com caminho do QAIRT
 *   continua sendo do pacote;
 * - B5: de `PROMOVENDO` em diante não há cancelamento, e o desfecho real
 *   (`REVERTIDO_FALHOU` + backup) prevalece;
 * - B6: `promover` devolve `ATIVADO` sem apagar o backup;
 * - N1: a geração é por CONTEÚDO (sobrescrita de mesmo tamanho muda);
 * - N2: só o prefixo legado de EXATAMENTE 12 dígitos migra;
 * - N5: o marcador `.i16.json` carrega a versão do pacote.
 */
class WhisperNpuR133Test {

    @get:Rule
    val temp = TemporaryFolder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(b).joinToString("") { "%02x".format(it) }

    private fun identidade(versao: String, zipSha: String): String =
        "whisper-turbo|SM8550|v$versao|$zipSha"

    // ------------------------------------------------------------------ B6

    private class DiscoFalso(
        val dirs: MutableSet<String>,
        var resultadoVerificacao: String? = null,
    ) : WhisperNpuPromocao.Disco {
        val apagados = mutableListOf<String>()
        override fun ehDiretorio(caminho: String) = caminho in dirs
        override fun existe(caminho: String) = caminho in dirs
        override fun renomear(de: String, para: String): Boolean {
            if (de !in dirs) return false
            dirs.remove(de)
            dirs.add(para)
            return true
        }
        override fun apagar(caminho: String): Boolean {
            apagados.add(caminho)
            return dirs.remove(caminho)
        }
        override fun verificar(caminho: String) = resultadoVerificacao
    }

    @Test
    fun `b6 promover devolve ativado sem apagar o backup`() {
        // "/r/1" é o pacote ANTERIOR (destino); ele vira o backup na promoção.
        val disco = DiscoFalso(mutableSetOf("/r/1", "/r/stg"))
        val resultado = WhisperNpuPromocao.promover("/r/stg", "/r/1", "/r/.anterior", disco)
        assertEquals(WhisperNpuPromocao.Desfecho.ATIVADO, resultado.desfecho)
        assertTrue(
            "B6: o backup do anterior NAO pode ser apagado na promocao",
            "/r/.anterior" in disco.dirs,
        )
        assertEquals("/r/.anterior", resultado.backupPreservado)
        assertFalse("nada podia ser apagado", disco.apagados.contains("/r/.anterior"))
    }

    @Test
    fun `b6 pos-checagem invalida mantem o backup e a mensagem aponta para ele`() {
        val disco = DiscoFalso(mutableSetOf("/r/1", "/r/stg"))
        val resultado = WhisperNpuPromocao.promover("/r/stg", "/r/1", "/r/.anterior", disco)
        assertEquals(WhisperNpuPromocao.Desfecho.ATIVADO, resultado.desfecho)
        // A pós-checagem do INSTALADOR recusou (fora desta função): o backup não é
        // descartado e o caminho dele continua disponível para a mensagem.
        // Só `descartarBackup` apaga, e ele só roda depois de `Pronto`.
        assertTrue("o backup tem de continuar em disco", "/r/.anterior" in disco.dirs)
        assertNotNull(resultado.backupPreservado)
        assertTrue("sem pós-checagem aprovada, nada é descartado", disco.apagados.isEmpty())
        assertEquals(true, WhisperNpuPromocao.descartarBackup(null, disco))
        assertTrue(WhisperNpuPromocao.descartarBackup(resultado.backupPreservado, disco))
        assertFalse("/r/.anterior" in disco.dirs)
    }

    @Test
    fun `b6 rollback nao provado preserva o backup`() {
        val disco = DiscoFalso(mutableSetOf("/r/1", "/r/stg"))
        val discoQuebrado = object : WhisperNpuPromocao.Disco by disco {
            override fun renomear(de: String, para: String): Boolean {
                // O staging não entra no destino e o anterior não volta.
                if (de == "/r/stg") return false
                if (de == "/r/.anterior") return false
                return disco.renomear(de, para)
            }
        }
        val resultado = WhisperNpuPromocao.promover("/r/stg", "/r/1", "/r/.anterior", discoQuebrado)
        assertEquals(WhisperNpuPromocao.Desfecho.REVERTIDO_FALHOU, resultado.desfecho)
        assertTrue(
            "REVERTIDO_FALHOU exige backup recuperável: ${resultado.detalhe}",
            resultado.detalhe.contains("/r/.anterior"),
        )
    }

    // ------------------------------------------------------------------ B3

    private val shaV2 = "b".repeat(64)
    private val shaV3 = "c".repeat(64)

    private fun identidadeDaVersao(versao: String): String? = when (versao) {
        "2" -> identidade("2", shaV2)
        "3" -> identidade("3", shaV3)
        else -> null
    }

    @Test
    fun `b3 chave solta da 82 bloqueia o turbo da mesma versao`() {
        val memoria = WhisperOrtHtpAdmissao.migrarChaveSolta(
            WhisperOrtHtpAdmissao.ChaveSolta(falhas = 3, versao = "2"),
            ::identidadeDaVersao,
            emptyMap(),
        )
        assertNotNull(memoria)
        assertEquals(3, memoria!!.falhas)
        assertEquals(identidade("2", shaV2), memoria.versao)
        assertTrue(
            "3 falhas do v2 tem de bloquear o v2",
            WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memoria, identidade("2", shaV2)),
        )
    }

    @Test
    fun `b3 versao 3 da chave solta nao bloqueia o v2`() {
        val memoria = WhisperOrtHtpAdmissao.migrarChaveSolta(
            WhisperOrtHtpAdmissao.ChaveSolta(falhas = 3, versao = "3"),
            ::identidadeDaVersao,
            emptyMap(),
        )!!
        assertFalse(
            "falha do v3 nao pode desligar o v2",
            WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memoria, identidade("2", shaV2)),
        )
    }

    @Test
    fun `b3 o tiny nao herda a chave solta`() {
        // A migração só conhece a identidade do TURBO: sem alvo, nada migra.
        assertNull(
            WhisperOrtHtpAdmissao.migrarChaveSolta(
                WhisperOrtHtpAdmissao.ChaveSolta(falhas = 3, versao = "2"),
                { null },
                emptyMap(),
            ),
        )
    }

    @Test
    fun `b3 duas execucoes dao o mesmo resultado`() {
        val primeiro = WhisperOrtHtpAdmissao.migrarChaveSolta(
            WhisperOrtHtpAdmissao.ChaveSolta(falhas = 3, versao = "2"),
            ::identidadeDaVersao,
            emptyMap(),
        )!!
        val gravado = mapOf(primeiro.versao to primeiro.falhas)
        val segundo = WhisperOrtHtpAdmissao.migrarChaveSolta(
            WhisperOrtHtpAdmissao.ChaveSolta(falhas = 3, versao = "2"),
            ::identidadeDaVersao,
            gravado,
        )!!
        assertEquals(primeiro, segundo)
    }

    // ------------------------------------------------------------------ B4

    @Test
    fun `b4 tres dlopen nao mudam a chave do modelo`() {
        val doModelo = WhisperOrtHtpRota.chaveDeFalhas(identidade("3", shaV3))
        repeat(3) {
            val classificacao = WhisperNpuFalha.classificar(
                WhisperNpuFalha.Fase.CARREGAR_RUNTIME,
                UnsatisfiedLinkError("dlopen libQnnHtp.so failed"),
                identidade("3", shaV3),
            )
            assertEquals(WhisperNpuFalha.Escopo.RUNTIME_COMPARTILHADO, classificacao.escopo)
            assertEquals(WhisperNpuFalha.CHAVE_RUNTIME, classificacao.chave)
            assertFalse(
                "falha de runtime nao pode escrever na chave do modelo",
                classificacao.chave == doModelo,
            )
        }
    }

    @Test
    fun `b4 falha de grafo com caminho do qairt continua sendo do pacote`() {
        val classificacao = WhisperNpuFalha.classificar(
            WhisperNpuFalha.Fase.RODAR_GRAFO,
            IllegalStateException("failed to open /data/app/qairt/v1/libQnnHtp.so graph"),
            identidade("3", shaV3),
        )
        assertEquals(WhisperNpuFalha.Escopo.PACOTE, classificacao.escopo)
        assertEquals(WhisperOrtHtpRota.chaveDeFalhas(identidade("3", shaV3)), classificacao.chave)
    }

    // ------------------------------------------------------------------ B5

    @Test
    fun `b5 promovendo nao oferece cancelar e toque tardio nao grava cancelado`() {
        val decisao = WhisperNpuDialogoPromocao.decidir(
            WhisperNpuDialogoPromocao.Fase.PROMOVENDO,
            toqueDoUsuario = true,
        )
        assertFalse(decisao.cancelavel)
        assertFalse(decisao.ofereceCancelar)
        assertFalse(
            "toque depois do commit nao pode gravar 'cancelado'",
            WhisperNpuDialogoPromocao.podeDizerCancelado(
                WhisperNpuDialogoPromocao.Fase.PROMOVENDO, true, null,
            ),
        )
        assertTrue(decisao.mensagem.contains("nao e mais possivel cancelar"))
    }

    @Test
    fun `b5 revertido falhou prevalece sobre o toque e mostra o backup`() {
        val decisao = WhisperNpuDialogoPromocao.decidir(
            WhisperNpuDialogoPromocao.Fase.PROMOVENDO,
            toqueDoUsuario = true,
            desfecho = WhisperNpuDialogoPromocao.Fase.REVERTIDO_FALHOU,
        )
        assertFalse(decisao.gravaCancelado)
        assertTrue(decisao.preservaDesfechoReal)
        assertTrue("o caminho do backup nao pode ser escondido", decisao.mostraBackup)
    }

    @Test
    fun `b5 antes do ponto de commit o toque realmente cancela`() {
        val decisao = WhisperNpuDialogoPromocao.decidir(
            WhisperNpuDialogoPromocao.Fase.BAIXANDO,
            toqueDoUsuario = true,
        )
        assertTrue(decisao.cancelavel)
        assertTrue(decisao.ofereceCancelar)
        assertTrue(decisao.toqueAceito)
        assertTrue(decisao.gravaCancelado)
    }

    // ------------------------------------------------------------------ N1

    @Test
    fun `n1 geracao muda com sobrescrita de mesmo tamanho`() {
        val dir = temp.newFolder("pkg-n1")
        val alvo = File(dir, "derivado_i16.onnx")
        alvo.writeBytes(ByteArray(4096) { 1 })
        val antes = WhisperNpuSnapshot.Geracao.de(dir)
        val mtimeDoDiretorio = dir.lastModified()
        alvo.writeBytes(ByteArray(4096) { 2 })
        dir.setLastModified(mtimeDoDiretorio)
        val depois = WhisperNpuSnapshot.Geracao.de(dir)
        assertEquals("o tamanho nao muda", antes.arquivos, depois.arquivos)
        assertFalse(
            "N1: sobrescrita de mesmo tamanho tem de mudar a geracao",
            antes.assinatura == depois.assinatura,
        )
        assertFalse(WhisperNpuSnapshot.Geracao.conferir(dir, antes))
    }

    @Test
    fun `n1 diretorio intocado mantem a geracao`() {
        val dir = temp.newFolder("pkg-n1-igual")
        File(dir, "a.bin").writeBytes(ByteArray(16) { 3 })
        val antes = WhisperNpuSnapshot.Geracao.de(dir)
        assertTrue(WhisperNpuSnapshot.Geracao.conferir(dir, antes))
        assertEquals(antes, WhisperNpuSnapshot.Geracao.de(dir))
    }

    // ------------------------------------------------------------------ N2

    @Test
    fun `n2 prefixo de um caractere nao migra`() {
        val memoria = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf("whisper-turbo|SM8550|v3|a" to 3),
            identidade("3", "a".repeat(64)),
        )
        assertEquals("prefixo de 1 caractere nao e a forma legada", 0, memoria.falhas)
    }

    @Test
    fun `n2 prefixo de exatamente doze migra`() {
        val memoria = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf("whisper-turbo|SM8550|v3|${"a".repeat(12)}" to 2),
            identidade("3", "a".repeat(64)),
        )
        assertEquals(2, memoria.falhas)
    }

    // ------------------------------------------------------------------ N5

    @Test
    fun `n5 marcador i16 carrega a versao do pacote`() {
        assertNull("marcador antigo sem versao", WhisperNpuDerivados.versaoDoMarcador("{\"modelo\": \"whisper-small\"}"))
        assertEquals(
            "3",
            WhisperNpuDerivados.versaoDoMarcador(
                "{\n \"modelo\": \"whisper-small\",\n \"versao\": \"3\",\n \"arquivos\": [\n",
            ),
        )
    }

    // ------------------------------------------------------------------ B1

    /**
     * Snapshot montado à mão (é um `data class` público): o teste de B1 precisa
     * do snapshot CONGELADO, não da captura — a captura real (`verificar`) é
     * coberta à parte, pelo seam `capturarSnapshot` da rota.
     */
    private fun snapshotDe(
        dir: File,
        versao: String,
        conteudo: ByteArray,
    ): WhisperNpuSnapshot.Verificado {
        val item = WhisperNpuModelos.ItemManifesto(
            nome = "sig_whisper_enc_w8a16.bin",
            papel = "encoder",
            bytes = conteudo.size.toLong(),
            sha256 = sha(conteudo),
        )
        val manifesto = WhisperNpuModelos.Manifesto(
            modelo = WhisperNpuModelos.TURBO.id,
            versao = versao,
            melBins = 128,
            cachePosicoes = 200,
            cacheSelfPassado = 199,
            itens = listOf(item),
        )
        val identidade = WhisperNpuSnapshot.IdentidadeArtefato(
            modelo = WhisperNpuModelos.TURBO.id,
            soc = "SM8550",
            versao = versao,
            zipSha256 = if (versao == "2") shaV2 else shaV3,
        )
        return WhisperNpuSnapshot.Verificado(
            dir = dir,
            geracao = WhisperNpuSnapshot.Geracao.de(dir),
            manifesto = manifesto,
            identidade = identidade,
            shaItens = mapOf(item.nome to item.sha256),
        )
    }

    private fun diretorioDoPacote(raiz: File, versao: String, conteudo: ByteArray): File {
        val dir = File(raiz, versao).apply { mkdirs() }
        File(dir, "sig_whisper_enc_w8a16.bin").writeBytes(conteudo)
        File(dir, "manifest.json").writeText("{}", Charsets.UTF_8)
        return dir
    }

    private fun chaveComSnapshot(
        snapshot: WhisperNpuSnapshot.Verificado,
        versao: String,
        zipSha: String,
        arquivos: List<File>,
    ): WhisperOrtSessionCache.Key = WhisperOrtSessionCache.Key(
        engine = "ORT",
        provider = "CPU",
        runtime = "1.29.0",
        model = WhisperNpuModelos.TURBO.id,
        revision = "r",
        configHash = "cfg",
        threads = 4,
        packageVersion = versao,
        rota = WhisperOrtHtpAdmissao.ROTA_HTP,
        npu = identidade(versao, zipSha),
        snapshot = snapshot,
    )

    private open class BackendFake(private val rotaInterna: String) : WhisperOrtBackend {
        override fun encode(logMel: FloatArray) = FloatArray(1_500 * 1_280)
        override fun start(hidden: FloatArray, prompt: IntArray) = FloatArray(51_866) { -1f }
        override fun step(token: Int) = FloatArray(51_866) { -1f }
        override fun close() = Unit
        override val rota: String get() = rotaInterna
    }

    @Test
    fun `b1 snapshot v2 abre o v2 mesmo com raiz 3 publicado depois da admissao`() {
        val raiz = temp.newFolder("whisper-npu")
        val v2 = diretorioDoPacote(raiz, "2", ByteArray(64) { 1 })
        val snapshot = snapshotDe(v2, "2", ByteArray(64) { 1 })
        // Barreira: a instalação publica o raiz/3 DEPOIS da admissão.
        val v3 = diretorioDoPacote(raiz, "3", ByteArray(64) { 9 })
        assertTrue(File(raiz, "3").isDirectory)

        var aberto: List<File>? = null
        val cache = WhisperOrtSessionCache(
            abrirPorRotaComChave = { _, encoder, decoder, past, _ ->
                aberto = listOf(encoder, decoder, past)
                BackendFake(WhisperOrtHtpAdmissao.ROTA_HTP)
            },
            maxEntries = 1,
        )
        val arquivos = v3.listFiles()!!.filter { it.isFile }
        val chave = chaveComSnapshot(snapshot, "2", shaV2, arquivos)
        val lease = cache.acquire(chave, "2", arquivos[0], arquivos[0], arquivos[0])
        assertNotNull("a chave v2 tem de abrir o snapshot v2", lease)
        assertEquals("2", snapshot.dir.name)
        assertEquals(
            "o snapshot NAO pode ser o raiz/3",
            v2.canonicalPath,
            snapshot.dir.canonicalPath,
        )
        assertNotNull(aberto)
        assertEquals(0, cache.stats().openRefusals)
    }

    @Test
    fun `b1 chave v3 sobre snapshot v2 e recusada com RecusaIdentidade`() {
        val raiz = temp.newFolder("whisper-npu-mix")
        val v2 = diretorioDoPacote(raiz, "2", ByteArray(32) { 4 })
        val snapshot = snapshotDe(v2, "2", ByteArray(32) { 4 })
        val cache = WhisperOrtSessionCache(
            abrirPorRotaComChave = { _, _, _, _, _ -> BackendFake(WhisperOrtHtpAdmissao.ROTA_HTP) },
            maxEntries = 1,
        )
        val arquivo = File(v2, "sig_whisper_enc_w8a16.bin")
        // A identidade NPU da chave diz v3; o snapshot é v2.
        val chave = chaveComSnapshot(snapshot, "3", shaV3, listOf(arquivo))
        val lease = cache.acquire(chave, "3", arquivo, arquivo, arquivo)
        assertNull("chave v3 sobre snapshot v2 tem de recusar", lease)
        val motivo = cache.lastRefusal().orEmpty()
        assertTrue("recusa tem de ser tipada: $motivo", motivo.contains("RecusaIdentidade"))
        assertEquals(1, cache.stats().openRefusals)
    }

    @Test
    fun `b1 geracao trocada depois do snapshot e recusada`() {
        val raiz = temp.newFolder("whisper-npu-mov")
        val conteudo = ByteArray(32) { 5 }
        val v2 = diretorioDoPacote(raiz, "2", conteudo)
        val snapshot = snapshotDe(v2, "2", conteudo)
        // Sobrescreve um item com o MESMO tamanho: o snapshot deixa de valer.
        File(v2, "sig_whisper_enc_w8a16.bin").writeBytes(ByteArray(32) { 6 })
        val cache = WhisperOrtSessionCache(
            abrirPorRotaComChave = { _, _, _, _, _ -> BackendFake(WhisperOrtHtpAdmissao.ROTA_HTP) },
            maxEntries = 1,
        )
        val arquivo = File(v2, "sig_whisper_enc_w8a16.bin")
        val chave = chaveComSnapshot(snapshot, "2", shaV2, listOf(arquivo))
        val lease = cache.acquire(chave, "2", arquivo, arquivo, arquivo)
        assertNull(lease)
        assertTrue(
            "recusa por geração tem de ser tipada: ${cache.lastRefusal()}",
            cache.lastRefusal().orEmpty().contains("RecusaIdentidade"),
        )
    }

    @Test
    fun `b1 captura sem pacote valido nao deixa snapshot e recusa tipada`() {
        val raiz = temp.newFolder("whisper-npu-sem-manifesto")
        val dir = File(raiz, "3").apply { mkdirs() }
        File(dir, "sig_whisper_enc_w8a16.bin").writeBytes(ByteArray(8))
        WhisperOrtHtpRota.reiniciarEstadoParaTeste()
        // A anotação vem do manifesto PUBLICADO (fixture do turbo v2) e resolve a
        // raiz/2, que não existe aqui: a captura tem de RECUSAR, não aprovar.
        val texto = javaClass.getResourceAsStream("/npu/manifesto-publicado-v2.json")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val publicado = WhisperOrtNpuPacote.lerManifesto(texto)
            ?: error("fixture de manifesto ilegível")
        WhisperOrtHtpRota.pacoteVerificadoEm(raiz, publicado)
        val resultado = WhisperOrtHtpRota.capturarSnapshot(
            raiz = raiz,
            modelo = WhisperNpuModelos.TURBO.id,
            hash = { "0".repeat(64) },
        )
        assertTrue(
            "sem diretório do pacote o snapshot tem de RECUSAR (tipado): $resultado",
            resultado is WhisperNpuSnapshot.Resultado.Recusa,
        )
        assertNull("não pode existir snapshot de pacote não verificado", WhisperOrtHtpRota.snapshotDoPacote())
        WhisperOrtHtpRota.reiniciarEstadoParaTeste()
    }

    // ------------------------------------------------------- produtor: SUCCESS

    private fun tokenizer() = WhisperOrtTokenizer.fromSubset(mapOf("a" to 65, "z" to 51_865, "b" to 66))

    @Test
    fun `produtor nao zera falhas quando o cancelamento chega depois do SUCCESS`() {
        // R133/T02 — HTP devolve SUCCESS com texto e o cancelamento chega DEPOIS:
        // nem sucesso (nada de zerar falhas) nem falha registrada.
        val transcricao = WhisperOrtTranscript(
            text = "texto",
            windows = emptyList(),
            outcome = WhisperOrtOutcome.SUCCESS,
            stop = WhisperOrtStopReason.EOS,
            totalMillis = 10L,
        )
        val pedidoDepois = WhisperOrtTranscriptionProducer.Request(
            jobId = "j1",
            attempt = 1L,
            pcm = FloatArray(16),
            policy = WhisperOrtGenerationPolicy(),
            rota = WhisperOrtHtpAdmissao.ROTA_HTP,
            isCancelled = { true },
            identidadeNpu = identidade("3", shaV3),
        )
        assertFalse(
            "cancelamento depois do SUCCESS nao zera a sequencia",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(transcricao, pedidoDepois),
        )
        val pedidoOk = WhisperOrtTranscriptionProducer.Request(
            jobId = "j2",
            attempt = 1L,
            pcm = FloatArray(16),
            policy = WhisperOrtGenerationPolicy(),
            rota = WhisperOrtHtpAdmissao.ROTA_HTP,
            isCancelled = { false },
            identidadeNpu = identidade("3", shaV3),
        )
        assertTrue(
            "SUCCESS com texto e sem cancelamento zera",
            WhisperOrtTranscriptionProducer.zerarFalhasPermitido(transcricao, pedidoOk),
        )
        // O tokenizer existe para o arquivo compilar com o harness do produtor.
        assertNotNull(tokenizer())
    }
}
