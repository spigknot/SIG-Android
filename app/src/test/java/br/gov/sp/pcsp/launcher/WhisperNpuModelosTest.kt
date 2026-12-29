package br.gov.sp.pcsp.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R129/T03 — contrato unificado de admissão da NPU por modelo.
 *
 * Cobre a matriz de seleção (modelo × SoC × pacote × rota), a leitura do
 * manifesto sem depender da ordem, a recusa de duplicata/ausência/troca de
 * modelo/hash divergente, a semântica 198/199/200 do cache, a chave de sessão
 * por modelo/versão/hash/rota e o plano de download com bytes reais.
 */
class WhisperNpuModelosTest {

    private val sM8550 = "SM8550"
    private val fabricante = "QTI"

    private fun manifesto(
        modelo: String,
        schema: String = "sig-whisper-npu-pacote/v2",
        mel: Int = 80,
        posicoes: Int = 200,
        passado: Int = 199,
        arquivos: List<Triple<String, String, Long>>,
        versao: String? = null,
    ): String {
        val raiz = JSONObject()
        raiz.put("schema", schema)
        raiz.put("modelo", modelo)
        raiz.put("mel_bins", mel)
        raiz.put("cache_posicoes", posicoes)
        raiz.put("cache_self_passado", passado)
        raiz.put("tipo_pacote", if (schema.endsWith("/v2")) "float" else "w8a16")
        if (versao != null) raiz.put("versao", versao)
        val arr = JSONArray()
        for ((nome, papel, bytes) in arquivos) {
            arr.put(
                JSONObject()
                    .put("nome", nome)
                    .put("papel", papel)
                    .put("bytes", bytes)
                    .put("sha256", "a".repeat(64)),
            )
        }
        raiz.put("arquivos", arr)
        return raiz.toString()
    }

    private fun arquivosFloat() = listOf(
        Triple("encoder.bin", "encoder", 10L),
        Triple("decoder.bin", "decoder", 20L),
        Triple("encoder-wrapper-f16.onnx", "encoder", 30L),
        Triple("decoder-wrapper-f16.onnx", "decoder", 40L),
    )

    // ------------------------------------------------------------- registro

    @Test
    fun `contratos descrevem mel tipo e rotas por modelo`() {
        assertEquals(80, WhisperNpuModelos.TINY.melBins)
        assertEquals(80, WhisperNpuModelos.BASE.melBins)
        assertEquals(80, WhisperNpuModelos.SMALL.melBins)
        assertEquals(128, WhisperNpuModelos.TURBO.melBins)
        assertEquals(WhisperNpuModelos.TipoPacote.FLOAT_FP16, WhisperNpuModelos.TINY.tipo)
        assertEquals(WhisperNpuModelos.TipoPacote.FLOAT_FP16, WhisperNpuModelos.BASE.tipo)
        assertEquals(WhisperNpuModelos.TipoPacote.W8A16, WhisperNpuModelos.SMALL.tipo)
        assertTrue(WhisperNpuModelos.TINY.cruzadasNoEncoder)
        assertTrue(WhisperNpuModelos.BASE.cruzadasNoEncoder)
        assertFalse(WhisperNpuModelos.SMALL.cruzadasNoEncoder)
        // NPU→CPU é do turbo e só dele.
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU, WhisperNpuModelos.Rota.NPU), WhisperNpuModelos.TINY.rotas)
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU, WhisperNpuModelos.Rota.NPU), WhisperNpuModelos.SMALL.rotas)
        assertTrue(WhisperNpuModelos.TURBO.rotas.contains(WhisperNpuModelos.Rota.NPU_CPU))
    }

    @Test
    fun `turbo repete os pinos do pacote em producao`() {
        assertEquals(WhisperOrtNpuPacote.BYTES_ZIP, WhisperNpuModelos.TURBO.zipBytes)
        assertEquals(WhisperOrtNpuPacote.SHA256_ZIP, WhisperNpuModelos.TURBO.zipSha256)
        assertEquals(WhisperOrtNpuPacote.VERSAO, WhisperNpuModelos.TURBO.versao)
        assertEquals(WhisperOrtNpuPacote.VERSAO_ANTERIOR, WhisperNpuModelos.TURBO.versaoAnterior)
    }

    @Test
    fun `rotas do modelo por SoC`() {
        // INT-26 — o SM8850 é um SoC admitido com pacote próprio: os quatro
        // modelos oferecem CPU/NPU; o híbrido (NPU→CPU) continua SÓ no SM8550.
        assertEquals(
            setOf(WhisperNpuModelos.Rota.CPU, WhisperNpuModelos.Rota.NPU),
            WhisperNpuModelos.rotasDoModelo("whisper-tiny", "SM8850"),
        )
        assertEquals(
            setOf(WhisperNpuModelos.Rota.CPU, WhisperNpuModelos.Rota.NPU),
            WhisperNpuModelos.rotasDoModelo("whisper-large-v3-turbo", "SM8850"),
        )
        assertFalse(WhisperNpuModelos.rotasDoModelo("whisper-large-v3-turbo", "SM8850")
            .contains(WhisperNpuModelos.Rota.NPU_CPU))
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU), WhisperNpuModelos.rotasDoModelo("whisper-tiny", "SM7650"))
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU), WhisperNpuModelos.rotasDoModelo("modelo-que-nao-existe", sM8550))
        assertTrue(WhisperNpuModelos.rotasDoModelo("whisper-tiny", "SM8550").contains(WhisperNpuModelos.Rota.NPU))
    }

    // ------------------------------------------------------------- admissao

    private fun admitir(
        modelo: String?,
        pedido: WhisperNpuModelos.Rota = WhisperNpuModelos.Rota.NPU,
        soc: String? = sM8550,
        qairt: Boolean = true,
        estado: WhisperNpuModelos.EstadoPacote? = null,
        falhas: WhisperOrtHtpAdmissao.MemoriaFalhas = WhisperOrtHtpAdmissao.MemoriaFalhas(),
        erro: String? = null,
        executaveis: Set<String> = WhisperNpuModelos.EXECUTAVEIS,
    ) = WhisperNpuModelos.admitir(
        modeloId = modelo,
        socModelo = soc,
        fabricante = fabricante,
        qairtPresente = qairt,
        estado = estado ?: WhisperNpuModelos.EstadoPacote(
            presente = true,
            verificado = true,
            versao = WhisperNpuModelos.contratoDe(modelo)?.versao,
        ),
        hardwarePedido = pedido,
        memoriaFalhas = falhas,
        erroDeExecucao = erro,
        executaveis = executaveis,
    )

    @Test
    fun `matriz de admissao no SM8550`() {
        // R130/T03 — tiny/base (FP16) e small (W8A16) têm backend e pacote por
        // modelo: os três admitem NPU com o pacote DELES verificado.
        for (modelo in listOf("whisper-tiny", "whisper-base", "whisper-small")) {
            val d = admitir(modelo)
            assertTrue("$modelo devia admitir NPU", d.usarNpu)
            assertEquals(WhisperNpuModelos.Motivo.ADMITIDO, d.motivo)
            assertEquals(WhisperNpuModelos.Rota.NPU, d.rota)
        }
        assertEquals(WhisperNpuModelos.Motivo.ADMITIDO, admitir("whisper-large-v3-turbo").motivo)
    }

    @Test
    fun `com o backend do modelo a admissao passa a admitir a NPU`() {
        val todos = WhisperNpuModelos.TODOS.map { it.id }.toSet()
        for (modelo in listOf("whisper-tiny", "whisper-base", "whisper-small", "whisper-large-v3-turbo")) {
            val d = admitir(modelo, executaveis = todos)
            assertTrue("$modelo devia admitir NPU com backend", d.usarNpu)
            assertEquals(WhisperNpuModelos.Motivo.ADMITIDO, d.motivo)
            assertEquals(WhisperNpuModelos.Rota.NPU, d.rota)
        }
    }

    @Test
    fun `npu para cpu nao e oferecida aos menores`() {
        for (modelo in listOf("whisper-tiny", "whisper-base", "whisper-small")) {
            val d = admitir(modelo, pedido = WhisperNpuModelos.Rota.NPU_CPU)
            assertFalse(d.usarNpu)
            assertEquals(WhisperNpuModelos.Motivo.ROTA_NAO_OFERECIDA, d.motivo)
            assertFalse(WhisperNpuModelos.escolhaValida(modelo, WhisperNpuModelos.Rota.NPU_CPU))
        }
        assertTrue(WhisperNpuModelos.escolhaValida("whisper-large-v3-turbo", WhisperNpuModelos.Rota.NPU_CPU))
    }

    @Test
    fun `turbo no v2 verificado cai para a rota hibrida`() {
        val d = admitir(
            "whisper-large-v3-turbo",
            estado = WhisperNpuModelos.EstadoPacote(true, true, "2"),
        )
        assertTrue(d.usarNpu)
        assertEquals(WhisperNpuModelos.Rota.NPU_CPU, d.rota)
    }

    @Test
    fun `impedimentos sao distintos entre si`() {
        // R130/T03 — o small passou a executar: os impedimentos dele aparecem
        // como impedimentos reais, sem "rota não ligada" mascarando a causa.
        assertEquals(WhisperNpuModelos.Motivo.QAIRT_AUSENTE, admitir("whisper-small", qairt = false).motivo)
        assertEquals(
            WhisperNpuModelos.Motivo.PACOTE_AUSENTE,
            admitir("whisper-small", estado = WhisperNpuModelos.EstadoPacote.AUSENTE).motivo,
        )
        // tiny/base também executam: os demais impedimentos aparecem neles.
        assertEquals(WhisperNpuModelos.Motivo.MODELO_SEM_NPU, admitir(null).motivo)
        assertEquals(WhisperNpuModelos.Motivo.CPU_POR_ESCOLHA, admitir("whisper-tiny", pedido = WhisperNpuModelos.Rota.CPU).motivo)
        assertEquals(WhisperNpuModelos.Motivo.ADMITIDO, admitir("whisper-tiny", soc = "SM8850").motivo)
        assertEquals(
            WhisperNpuModelos.Motivo.ROTA_NAO_OFERECIDA,
            admitir("whisper-large-v3-turbo", pedido = WhisperNpuModelos.Rota.NPU_CPU, soc = "SM8850").motivo,
        )
        assertEquals(WhisperNpuModelos.Motivo.SOC_DESCONHECIDO, admitir("whisper-tiny", soc = "SM9999").motivo)
        assertEquals(WhisperNpuModelos.Motivo.QAIRT_AUSENTE, admitir("whisper-tiny", qairt = false).motivo)
        assertEquals(
            WhisperNpuModelos.Motivo.PACOTE_AUSENTE,
            admitir("whisper-tiny", estado = WhisperNpuModelos.EstadoPacote.AUSENTE).motivo,
        )
        assertEquals(
            WhisperNpuModelos.Motivo.PACOTE_NAO_VERIFICADO,
            admitir("whisper-tiny", estado = WhisperNpuModelos.EstadoPacote(true, false, "1")).motivo,
        )
        assertEquals(
            WhisperNpuModelos.Motivo.PACOTE_INVALIDO,
            admitir("whisper-tiny", estado = WhisperNpuModelos.EstadoPacote(true, false, "1", "sha:encoder.bin")).motivo,
        )
        assertEquals(
            WhisperNpuModelos.Motivo.PACOTE_INVALIDO,
            admitir("whisper-tiny", estado = WhisperNpuModelos.EstadoPacote(true, true, "9")).motivo,
        )
        assertEquals(
            WhisperNpuModelos.Motivo.FALHAS_CONSECUTIVAS,
            admitir("whisper-tiny", falhas = WhisperOrtHtpAdmissao.MemoriaFalhas(3, "1")).motivo,
        )
        assertEquals(WhisperNpuModelos.Motivo.ERRO_EXECUCAO, admitir("whisper-tiny", erro = "qnn:5000").motivo)
    }

    @Test
    fun `falha de um modelo nao desliga os outros`() {
        val falhas = WhisperOrtHtpAdmissao.MemoriaFalhas(3, "1")
        val tiny = admitir("whisper-tiny", falhas = falhas)
        val base = admitir(
            "whisper-base",
            falhas = WhisperOrtHtpAdmissao.MemoriaFalhas(),
            executaveis = setOf("whisper-base"),
        )
        assertEquals(WhisperNpuModelos.Motivo.FALHAS_CONSECUTIVAS, tiny.motivo)
        assertEquals(WhisperNpuModelos.Motivo.ADMITIDO, base.motivo)
    }

    // -------------------------------------------------------------- manifesto

    @Test
    fun `manifesto vale em qualquer ordem da lista`() {
        val normal = WhisperNpuModelos.lerManifesto(manifesto("whisper-tiny", arquivos = arquivosFloat()), WhisperNpuModelos.TINY)
        val invertido = WhisperNpuModelos.lerManifesto(
            manifesto(
                "whisper-tiny",
                arquivos = listOf(
                    Triple("encoder-wrapper-f16.onnx", "encoder", 30L),
                    Triple("decoder-wrapper-f16.onnx", "decoder", 40L),
                    Triple("encoder.bin", "encoder", 10L),
                    Triple("decoder.bin", "decoder", 20L),
                ),
            ),
            WhisperNpuModelos.TINY,
        )
        assertEquals("encoder.bin", normal.item("encoder", "bin")?.nome)
        assertEquals("encoder.bin", invertido.item("encoder", "bin")?.nome)
        assertEquals("decoder-wrapper-f16.onnx", invertido.item("decoder", "onnx")?.nome)
        assertEquals(normal.bytesDescompactados(), invertido.bytesDescompactados())
    }

    @Test
    fun `manifesto recusa duplicata ausencia e papel desconhecido`() {
        val duplicado = manifesto(
            "whisper-tiny",
            arquivos = arquivosFloat() + Triple("encoder-copia.bin", "encoder", 11L),
        )
        assertEquals("duplicado:encoder/bin", recusa { WhisperNpuModelos.lerManifesto(duplicado, WhisperNpuModelos.TINY) })

        val semWrapper = manifesto("whisper-tiny", arquivos = arquivosFloat().filter { !it.first.contains("decoder-wrapper") })
        assertEquals("ausente:decoder/onnx", recusa { WhisperNpuModelos.lerManifesto(semWrapper, WhisperNpuModelos.TINY) })

        val papelEstranho = manifesto(
            "whisper-tiny",
            arquivos = arquivosFloat() + Triple("extra.bin", "projetor", 50L),
        )
        assertEquals(
            "papel_desconhecido:projetor/bin",
            recusa { WhisperNpuModelos.lerManifesto(papelEstranho, WhisperNpuModelos.TINY) },
        )
    }

    @Test
    fun `manifesto recusa troca de modelo tipo de pacote e cache`() {
        val doTiny = manifesto("whisper-tiny", arquivos = arquivosFloat())
        assertEquals("modelo_trocado:whisper-tiny", recusa { WhisperNpuModelos.lerManifesto(doTiny, WhisperNpuModelos.BASE) })

        val turbo = manifesto("whisper-large-v3-turbo", mel = 128, arquivos = arquivosFloat())
        assertEquals("modelo_trocado:whisper-large-v3-turbo", recusa { WhisperNpuModelos.lerManifesto(turbo, WhisperNpuModelos.TINY) })

        val melTroca = manifesto("whisper-base", mel = 128, arquivos = arquivosFloat())
        assertEquals("mel_bins:128", recusa { WhisperNpuModelos.lerManifesto(melTroca, WhisperNpuModelos.BASE) })

        val w8a16 = manifesto("whisper-tiny", schema = "sig-whisper-npu-pacote/v1", arquivos = arquivosFloat())
        assertEquals("tipo_pacote:sig-whisper-npu-pacote/v1", recusa { WhisperNpuModelos.lerManifesto(w8a16, WhisperNpuModelos.TINY) })

        val cache199 = manifesto("whisper-tiny", passado = 198, arquivos = arquivosFloat())
        assertEquals("cache:200/198", recusa { WhisperNpuModelos.lerManifesto(cache199, WhisperNpuModelos.TINY) })

        val shaCurto = manifesto("whisper-tiny", arquivos = arquivosFloat()).replace("a".repeat(64), "abc")
        assertEquals("sha:encoder.bin", recusa { WhisperNpuModelos.lerManifesto(shaCurto, WhisperNpuModelos.TINY) })
    }

    @Test
    fun `manifesto v1 do small aceita projetor e recusa float`() {
        val arquivosSmall = listOf(
            Triple("sig_whisper_small_enc_w8a16.bin", "encoder", 10L),
            Triple("sig_whisper_small_enc_w8a16-wrapper.onnx", "encoder", 11L),
            Triple("sig_whisper_small_cross_kv_projector.bin", "projetor", 12L),
            Triple("sig_whisper_small_cross_kv_projector-wrapper.onnx", "projetor", 13L),
            Triple("sig_whisper_small_dec_w8a16.bin", "decoder", 14L),
            Triple("sig_whisper_small_dec_w8a16-wrapper.onnx", "decoder", 15L),
        )
        val v1 = manifesto("whisper-small", schema = "sig-whisper-npu-pacote/v1", arquivos = arquivosSmall)
        val lido = WhisperNpuModelos.lerManifesto(v1, WhisperNpuModelos.SMALL)
        assertEquals(6, lido.itens.size)
        assertNotNull(lido.item("projetor", "bin"))

        val v2 = manifesto("whisper-small", arquivos = arquivosSmall)
        assertEquals("tipo_pacote:sig-whisper-npu-pacote/v2", recusa { WhisperNpuModelos.lerManifesto(v2, WhisperNpuModelos.SMALL) })
    }

    // ----------------------------------------------------------- conteudo ZIP

    @Test
    fun `conferencia do conteudo recusa hash divergente e ausencia`() {
        val lido = WhisperNpuModelos.lerManifesto(manifesto("whisper-tiny", arquivos = arquivosFloat()), WhisperNpuModelos.TINY)
        val tamanhos = arquivosFloat().associate { it.first to it.third }
        val hashes = arquivosFloat().associate { it.first to "a".repeat(64) }
        assertNull(WhisperNpuModelos.conferirConteudo(lido, tamanhos, hashes))
        assertEquals(
            "sha:decoder.bin",
            WhisperNpuModelos.conferirConteudo(lido, tamanhos, hashes + ("decoder.bin" to "b".repeat(64))),
        )
        assertEquals(
            "tamanho:encoder.bin:9!=10",
            WhisperNpuModelos.conferirConteudo(lido, tamanhos + ("encoder.bin" to 9L), hashes),
        )
        assertEquals(
            "ausente:encoder-wrapper-f16.onnx",
            WhisperNpuModelos.conferirConteudo(lido, tamanhos - "encoder-wrapper-f16.onnx", hashes),
        )
    }

    // ------------------------------------------------------------------ cache

    @Test
    fun `limite do cache e 198 199 200`() {
        assertEquals(WhisperNpuModelos.Posicao.VALIDA, WhisperNpuModelos.posicaoCache(0))
        assertEquals(WhisperNpuModelos.Posicao.VALIDA, WhisperNpuModelos.posicaoCache(198))
        assertEquals(WhisperNpuModelos.Posicao.LIMITE, WhisperNpuModelos.posicaoCache(199))
        assertEquals(WhisperNpuModelos.Posicao.FORA_DO_CACHE, WhisperNpuModelos.posicaoCache(200))
        assertEquals(WhisperNpuModelos.Posicao.FORA_DO_CACHE, WhisperNpuModelos.posicaoCache(201))
        assertEquals(WhisperNpuModelos.Posicao.FORA_DO_CACHE, WhisperNpuModelos.posicaoCache(-1))
    }

    // --------------------------------------------------------- chaves e plano

    @Test
    fun `chave de sessao muda por modelo versao hash e rota`() {
        val base = WhisperNpuModelos.chaveSessao("whisper-tiny", "1", "a".repeat(64), WhisperNpuModelos.Rota.NPU)
        assertEquals(base, WhisperNpuModelos.chaveSessao("whisper-tiny", "1", "a".repeat(64), WhisperNpuModelos.Rota.NPU))
        assertNotEquals(base, WhisperNpuModelos.chaveSessao("whisper-base", "1", "a".repeat(64), WhisperNpuModelos.Rota.NPU))
        assertNotEquals(base, WhisperNpuModelos.chaveSessao("whisper-tiny", "2", "a".repeat(64), WhisperNpuModelos.Rota.NPU))
        assertNotEquals(base, WhisperNpuModelos.chaveSessao("whisper-tiny", "1", "b".repeat(64), WhisperNpuModelos.Rota.NPU))
        assertNotEquals(base, WhisperNpuModelos.chaveSessao("whisper-tiny", "1", "a".repeat(64), WhisperNpuModelos.Rota.CPU))
        assertNotEquals(WhisperNpuModelos.chavePacote("whisper-tiny", "1"), WhisperNpuModelos.chavePacote("whisper-base", "1"))
    }

    @Test
    fun `plano de download usa os bytes reais do zip`() {
        val tiny = WhisperNpuModelos.planoDeDownload(
            "whisper-tiny", qairtInstalado = true, bytesQairt = 54_000_000L,
            socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        assertEquals(1, tiny.itens.size)
        assertEquals(117_299_468L, tiny.totalBytes)
        assertEquals("117,3 MB", tiny.totalMbDecimal)
        assertEquals("sig-whisper-float-tiny-sm8550-v1.zip", tiny.itens[0].nome)
        assertEquals(
            "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/packages/npu-float-tiny/sm8550/1/sig-whisper-float-tiny-sm8550-v1.zip",
            tiny.itens[0].url,
        )

        val comQairt = WhisperNpuModelos.planoDeDownload(
            "whisper-base", qairtInstalado = false, bytesQairt = 54_000_000L,
            socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        assertEquals(2, comQairt.itens.size)
        assertEquals(201_610_565L + 54_000_000L, comQairt.totalBytes)
        assertTrue(comQairt.totalMbDecimal.endsWith(" MB"))

        val desconhecido = WhisperNpuModelos.planoDeDownload(
            "modelo-x", qairtInstalado = true, bytesQairt = 0L,
            socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        assertTrue(desconhecido.itens.isEmpty())
        assertEquals("0,0 MB", WhisperNpuModelos.mbDecimal(0L))
    }

    @Test
    fun `chaves publicadas dos quatro modelos batem com os objetos reais`() {
        assertEquals(
            "packages/npu-float-tiny/sm8550/1/sig-whisper-float-tiny-sm8550-v1.zip",
            WhisperNpuModelos.chaveDoPacote(
                WhisperNpuModelos.TINY, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
        assertEquals(
            "packages/npu-float-base/sm8550/1/sig-whisper-float-base-sm8550-v1.zip",
            WhisperNpuModelos.chaveDoPacote(
                WhisperNpuModelos.BASE, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
        assertEquals(
            "packages/npu-w8a16-small/sm8550/1/sig-whisper-w8a16-small-sm8550-v1.zip",
            WhisperNpuModelos.chaveDoPacote(
                WhisperNpuModelos.SMALL, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
        assertEquals(
            WhisperOrtNpuPacote.URL_PACOTE,
            WhisperNpuModelos.urlDoPacote(
                WhisperNpuModelos.TURBO, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
        assertEquals(
            "packages/npu-w8a16/sm8550/2/sig-whisper-w8a16-sm8550-v2.zip",
            WhisperNpuModelos.chaveDoPacote(
                WhisperNpuModelos.TURBO, "2", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
    }

    /** Devolve o motivo da recusa, para o teste não depender de stack trace. */
    private fun recusa(bloco: () -> Unit): String = try {
        bloco()
        "SEM_RECUSA"
    } catch (e: WhisperNpuModelos.RecusaManifesto) {
        e.motivo
    }
}
