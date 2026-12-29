package br.gov.sp.pcsp.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-26 — CONTRATO POR SoC do Whisper NPU (SM8850/HTP v81 × SM8550/HTP v73).
 *
 * Cobre: os quatro modelos nos dois SoCs, SoC desconhecido, recusa de manifesto
 * de outro SoC / sem SoC / arch errada / variante errada, Small de dois grafos
 * (sem projetor, 24 cruzadas direto do encoder) x três grafos do SM8550,
 * híbrido recusado no SM8850, identidade distinta por SoC e variante, e os
 * planos de download/espaço com os bytes reais dos ZIPs candidatos.
 */
class WhisperNpuSm8850ContratoTest {

    private val s8550 = WhisperOrtHtpAdmissao.SOC_SM8550
    private val s8850 = WhisperOrtHtpAdmissao.SOC_SM8850
    private val modelos = listOf(
        WhisperNpuModelos.TINY,
        WhisperNpuModelos.BASE,
        WhisperNpuModelos.SMALL,
        WhisperNpuModelos.TURBO,
    )

    // ------------------------------------------------------------ artefatos

    @Test
    fun `os quatro modelos tem artefato proprio nos dois SoCs`() {
        for (c in modelos) {
            val a = requireNotNull(c.artefatoPara(s8550)) { "${c.id} sem SM8550" }
            val b = requireNotNull(c.artefatoPara(s8850)) { "${c.id} sem SM8850" }
            assertEquals("SM8550 arch 73", "73", a.htpArch)
            assertEquals("SM8850 arch 81", "81", b.htpArch)
            assertEquals(s8550, a.soc)
            assertEquals(s8850, b.soc)
            assertEquals("SHA do ZIP SM8550" + c.id, c.zipSha256, a.zipSha256)
            assertEquals("SHA do ZIP SM8850 " + c.id, c.sm8850!!.zipSha256, b.zipSha256)
            assertNotEquals("ZIP SM8850 difere do SM8550: " + c.id, a.zipSha256, b.zipSha256)
            assertTrue("tamanho SM8850 real: " + c.id, b.zipBytes > 0L)
            assertEquals("arquivos próprios do SoC: " + c.id, b.arquivos, b.arquivosDe(b.versao))
        }
        // Tamanhos e SHAs reais dos ZIPs montados em E:\SIG-whisper-testes\INT26\pacotes.
        assertEquals(117_614_416L, WhisperNpuModelos.TINY.artefatoPara(s8850)!!.zipBytes)
        assertEquals(202_113_927L, WhisperNpuModelos.BASE.artefatoPara(s8850)!!.zipBytes)
        assertEquals(359_190_743L, WhisperNpuModelos.SMALL.artefatoPara(s8850)!!.zipBytes)
        assertEquals(988_968_715L, WhisperNpuModelos.TURBO.artefatoPara(s8850)!!.zipBytes)
        assertEquals("w8a16-small-2g", WhisperNpuModelos.SMALL.artefatoPara(s8850)!!.variante)
        assertEquals("w8a16-small", WhisperNpuModelos.SMALL.artefatoPara(s8550)!!.variante)
        assertEquals(
            listOf(
                "encoder_qairt_context.bin", "encoder.onnx", "decoder_qairt_context.bin", "decoder.onnx",
                "LICENSE-APACHE-2.0.txt", "LICENSE-MIT.txt", "NOTICE.txt",
            ),
            WhisperNpuModelos.SMALL.artefatoPara(s8850)!!.arquivos.map { it.nome },
        )
        // Small SM8550 continua com os seis arquivos e o projetor.
        assertEquals(6, WhisperNpuModelos.SMALL.artefatoPara(s8550)!!.arquivos.size)
        assertTrue(WhisperNpuModelos.SMALL.artefatoPara(s8550)!!.arquivos.any { it.papel == "projetor" })
        assertFalse(WhisperNpuModelos.SMALL.artefatoPara(s8850)!!.arquivos.any { it.papel == "projetor" })
    }

    @Test
    fun `rotas por modelo e SoC e SoC desconhecido cai em CPU`() {
        for (c in modelos) {
            assertEquals(
                setOf(WhisperNpuModelos.Rota.CPU, WhisperNpuModelos.Rota.NPU),
                WhisperNpuModelos.rotasDoModelo(c.id, s8850),
            )
            assertTrue(WhisperNpuModelos.Rota.NPU in WhisperNpuModelos.rotasDoModelo(c.id, s8550))
        }
        // O turbo SM8550 mantém o híbrido; no SM8850 ele NÃO é oferecido.
        assertTrue(WhisperNpuModelos.Rota.NPU_CPU in WhisperNpuModelos.rotasDoModelo(WhisperNpuModelos.TURBO.id, s8550))
        assertFalse(WhisperNpuModelos.Rota.NPU_CPU in WhisperNpuModelos.rotasDoModelo(WhisperNpuModelos.TURBO.id, s8850))
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU), WhisperNpuModelos.rotasDoModelo("whisper-tiny", "SM7650"))
        assertEquals(setOf(WhisperNpuModelos.Rota.CPU), WhisperNpuModelos.rotasDoModelo("whisper-tiny", null))
        assertNull(WhisperNpuModelos.TINY.artefatoPara("XYZ999"))
        assertTrue(WhisperNpuModelos.TINY.artefatoPara(s8550) != WhisperNpuModelos.TINY.artefatoPara(s8850))
    }

    @Test
    fun `admissao admite os quatro no SM8850 e recusa o hibrido do turbo`() {
        for (c in modelos) {
            val pedido = WhisperNpuModelos.Rota.NPU
            val d = WhisperNpuModelos.admitir(
                modeloId = c.id, socModelo = s8850, fabricante = "QTI", hardwarePedido = pedido,
                estado = WhisperNpuModelos.EstadoPacote(
                    presente = true, verificado = true, versao = c.artefatoPara(s8850)!!.versao,
                ),
                qairtPresente = true,
            )
            assertEquals("${c.id} SM8850 admitido", WhisperNpuModelos.Motivo.ADMITIDO, d.motivo)
            assertEquals(pedido, d.rota)
        }
        val hibrido = WhisperNpuModelos.admitir(
            modeloId = WhisperNpuModelos.TURBO.id, socModelo = s8850, fabricante = "QTI",
            hardwarePedido = WhisperNpuModelos.Rota.NPU_CPU,
            estado = WhisperNpuModelos.EstadoPacote(
                presente = true, verificado = true,
                versao = WhisperNpuModelos.TURBO.artefatoPara(s8850)!!.versao,
            ),
            qairtPresente = true,
        )
        assertEquals(WhisperNpuModelos.Motivo.ROTA_NAO_OFERECIDA, hibrido.motivo)
        assertEquals(WhisperNpuModelos.Rota.CPU, hibrido.rota)
        assertFalse(WhisperNpuModelos.escolhaValida(WhisperNpuModelos.TURBO.id, WhisperNpuModelos.Rota.NPU_CPU, s8850))
        assertTrue(WhisperNpuModelos.escolhaValida(WhisperNpuModelos.TURBO.id, WhisperNpuModelos.Rota.NPU_CPU, s8550))
        // SoC desconhecido nunca admite.
        val outro = WhisperNpuModelos.admitir(
            modeloId = WhisperNpuModelos.TINY.id, socModelo = "SM7650", fabricante = "QTI",
            hardwarePedido = WhisperNpuModelos.Rota.NPU,
            estado = WhisperNpuModelos.EstadoPacote(presente = true, verificado = true),
            qairtPresente = true,
        )
        assertEquals(WhisperNpuModelos.Motivo.SOC_DESCONHECIDO, outro.motivo)
    }

    // ------------------------------------------------------------- manifesto

    private fun manifestoBase(c: WhisperNpuModelos.Contrato, soc: String, arch: String): JSONObject {
        val artefato = c.artefatoParaSoc(soc)!!
        val raiz = JSONObject()
            .put("schema", if (c.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16) "sig-whisper-npu-pacote/v2" else "sig-whisper-npu-pacote/v1")
            .put("modelo", c.id)
            .put("versao", artefato.versao)
            .put("mel_bins", c.melBins)
            .put("cache_posicoes", WhisperNpuModelos.POSICOES_CACHE)
            .put("cache_self_passado", WhisperNpuModelos.POSICOES_PASSADO)
            .put("soc", soc)
            .put("htp_arch", arch)
        val arr = JSONArray()
        for (a in artefato.arquivos) {
            arr.put(
                JSONObject().put("nome", a.nome).put("papel", a.papel)
                    .put("bytes", 100L).put("sha256", "a".repeat(64)),
            )
        }
        return raiz.put("arquivos", arr)
    }

    private fun recusa(bloco: () -> Unit): String = try {
        bloco(); "SEM_RECUSA"
    } catch (e: WhisperNpuModelos.RecusaManifesto) {
        e.motivo
    }

    @Test
    fun `manifesto SM8850 exige soc e arch e o SM8550 legado segue aceito`() {
        val c = WhisperNpuModelos.TINY
        // SM8850: com soc/arch certos e arquivos do artefato SM8850, aceita.
        val ok = WhisperNpuModelos.lerManifesto(manifestoBase(c, s8850, "81").toString(), c, s8850)
        assertEquals("81", ok.htpArch)
        assertEquals(s8850, ok.soc)
        // Sem soc / sem arch: recusa no SM8850.
        val semSoc = manifestoBase(c, s8850, "81").apply { remove("soc") }
        assertEquals("soc:", recusa { WhisperNpuModelos.lerManifesto(semSoc.toString(), c, s8850) })
        val semArch = manifestoBase(c, s8850, "81").apply { remove("htp_arch") }
        assertEquals("htp_arch:", recusa { WhisperNpuModelos.lerManifesto(semArch.toString(), c, s8850) })
        // SoC e arch errados.
        assertEquals("soc:SM8550", recusa {
            WhisperNpuModelos.lerManifesto(manifestoBase(c, s8850, "81").put("soc", s8550).toString(), c, s8850)
        })
        assertEquals("htp_arch:73", recusa {
            WhisperNpuModelos.lerManifesto(manifestoBase(c, s8850, "81").put("htp_arch", "73").toString(), c, s8850)
        })
        // Um manifesto SM8550 (v73) NUNCA é aceito no SM8850, mesmo se copiado para a pasta.
        val m8550 = manifestoBase(c, s8550, "73")
        assertEquals("soc:SM8550", recusa { WhisperNpuModelos.lerManifesto(m8550.toString(), c, s8850) })
        // SM8550 legado (sem soc/htp_arch) continua aceito SÓ no SM8550.
        val legado = manifestoBase(c, s8550, "73").apply { remove("soc"); remove("htp_arch") }
        val lido8550 = WhisperNpuModelos.lerManifesto(legado.toString(), c, s8550)
        assertEquals(c.versao, lido8550.versao)
        assertEquals("legado resolve o SoC pelo contrato", s8550, lido8550.soc)
        assertEquals("73", lido8550.htpArch)
        assertEquals("soc_sem_artefato:SM7650", recusa { WhisperNpuModelos.lerManifesto(legado.toString(), c, "SM7650") })
        // Versão SM8850 não pode ser trocada.
        assertEquals("versao:9", recusa {
            WhisperNpuModelos.lerManifesto(manifestoBase(c, s8850, "81").put("versao", "9").toString(), c, s8850)
        })
        // Arquivo do contrato do OUTRO SoC não serve (small 2G x 3G).
        val small = WhisperNpuModelos.SMALL
        val mSm8850 = manifestoBase(small, s8850, "81")
        val errado = manifestoBase(small, s8550, "73").put("soc", s8850).put("htp_arch", "81")
            .put("versao", mSm8850.getString("versao"))
        // INT-28: o manifesto do Small SM8850 passou a exigir as licenças; sem
        // elas a recusa seria "ausente:licenca_apache/txt" e não provaria o
        // papel do outro SoC. Copia as licenças para isolar o projetor indevido.
        val itensErrados = errado.getJSONArray("arquivos")
        val itensCertos = mSm8850.getJSONArray("arquivos")
        for (i in 0 until itensCertos.length()) {
            val item = itensCertos.getJSONObject(i)
            if (item.getString("nome").endsWith(".txt")) itensErrados.put(item)
        }
        assertEquals(
            "papel_desconhecido:projetor/bin",
            recusa { WhisperNpuModelos.lerManifesto(errado.toString(), small, s8850) },
        )
    }

    @Test
    fun `sha divergente do arquivo e recusado pela conferencia de conteudo`() {
        val c = WhisperNpuModelos.BASE
        val m = WhisperNpuModelos.lerManifesto(manifestoBase(c, s8850, "81").toString(), c, s8850)
        val tamanhos = m.itens.associate { it.nome to 100L }
        val hashes = m.itens.associate { it.nome to "a".repeat(64) }.toMutableMap()
        assertNull(WhisperNpuModelos.conferirConteudo(m, tamanhos, hashes))
        hashes[m.itens[0].nome] = "b".repeat(64)
        assertEquals("sha:${m.itens[0].nome}", WhisperNpuModelos.conferirConteudo(m, tamanhos, hashes))
        val tamanhosErrados = tamanhos.toMutableMap()
        tamanhosErrados[m.itens[0].nome] = 99L
        assertEquals("tamanho:${m.itens[0].nome}:99!=100", WhisperNpuModelos.conferirConteudo(m, tamanhosErrados, m.itens.associate { it.nome to "a".repeat(64) }))
    }

    @Test
    fun `turbo recusa manifesto de outro SoC ou com arch errada`() {
        val publicado = javaClass.classLoader?.getResourceAsStream("npu/manifesto-publicado-v3.json")
            ?.use { String(it.readBytes(), Charsets.UTF_8) }
            ?: error("fixture npu/manifesto-publicado-v3.json ausente")
        // O v3 publicado no SM8550 continua válido no SM8550.
        assertNotNull(WhisperOrtNpuPacote.lerManifesto(publicado, s8550))
        // Passado ao SM8850, o MESMO texto (soc=SM8550, htp_arch=73) tem de ser
        // recusado pelo contrato do SoC antes de qualquer abertura.
        assertNull(WhisperOrtNpuPacote.lerManifesto(publicado, s8850))
        // Arch trocada no SM8550 também é recusada.
        val archTrocada = JSONObject(publicado).put("htp_arch", "81").toString()
        assertNull(WhisperOrtNpuPacote.lerManifesto(archTrocada, s8550))
        // SoC trocado no SM8850 também.
        val socTrocado = JSONObject(publicado).put("soc", s8850).toString()
        assertNull(WhisperOrtNpuPacote.lerManifesto(socTrocado, s8850))
        // SoC desconhecido nunca lê o turbo.
        assertNull(WhisperOrtNpuPacote.lerManifesto(publicado, "SM7650"))
    }

    // ------------------------------------------------- small de dois grafos

    private fun t(nome: String, dtype: String, forma: String, escala: Double? = null, offset: Int? = null): String {
        val sb = StringBuilder("""{"nome":"$nome","dtype":"$dtype","forma":[$forma]""")
        if (escala == null) sb.append(""","escala":null,"offset":null""") else {
            sb.append(""","escala":$escala,"offset":$offset""")
        }
        return sb.append('}').toString()
    }

    private fun arquivosJson(contrato: WhisperNpuModelos.Contrato, soc: String): String {
        val artefato = contrato.artefatoParaSoc(soc)!!
        return artefato.arquivos.joinToString(",") { a ->
            """{"nome":"${a.nome}","papel":"${a.papel}","bytes":2048,"sha256":"${"a".repeat(64)}"}"""
        }
    }

    /** Manifesto W8A16 do Small com 2 grafos (SM8850, 24 cruzadas do encoder). */
    private fun manifestoSmall2g(
        comProjetor: Boolean = false,
        cruzadasNoEncoder: Boolean = true,
        removerGrafo: String? = null,
    ): String {
        val c = WhisperNpuModelos.SMALL
        val escCache = 0.06397456675767899
        val selfIn = (0 until 12).joinToString(",") { i ->
            t("k_cache_self_${i}_in", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,64,199", escCache, -128) + "," +
                t("v_cache_self_${i}_in", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,199,64", escCache, -128)
        }
        val selfOut = (0 until 12).joinToString(",") { i ->
            t("k_cache_self_${i}_out", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,64,199", escCache, -128) + "," +
                t("v_cache_self_${i}_out", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,199,64", escCache, -128)
        }
        val cruzadas = (0 until 12).joinToString(",") { i ->
            t("k_cache_cross_$i", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,64,1500", escCache, -128) + "," +
                t("v_cache_cross_$i", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,1500,64", escCache, -128)
        }
        val encSaidas = if (cruzadasNoEncoder) {
            cruzadas
        } else {
            t("sig_hidden_after_layer_norm", "QNN_DATATYPE_UFIXED_POINT_16", "1,1500,768", 0.0003499292361084372, -31745)
        }
        val enc = """{"nome":"enc","papel":"encoder","o":3,"vtcm_mb":8,"entradas":[""" +
            t("input_features", "QNN_DATATYPE_UFIXED_POINT_16", "1,80,3000", 4.677007018472068e-05, -32072) +
            """],"saidas":[""" + encSaidas + """]}"""
        val dec = """{"nome":"dec","papel":"decoder","o":3,"vtcm_mb":8,"entradas":[""" +
            t("input_ids", "QNN_DATATYPE_INT_32", "1,1") + "," +
            t("position_ids", "QNN_DATATYPE_INT_32", "1") + "," +
            selfIn + "," +
            t("attention_mask", "QNN_DATATYPE_UFIXED_POINT_16", "1,1,1,200", 0.0015259021893143654, -65535) + "," +
            cruzadas + """],"saidas":[""" + selfOut + "," +
            t("logits", "QNN_DATATYPE_UFIXED_POINT_16", "1,51865,1,1", 0.0012925398768857121, -17867) + """]}"""
        val proj = """{"nome":"proj","papel":"projetor","o":3,"vtcm_mb":8,"entradas":[""" +
            t("sig_hidden_after_layer_norm", "QNN_DATATYPE_UFIXED_POINT_16", "1,1500,768", 0.0003499292361084372, -31745) +
            """],"saidas":[""" + cruzadas + """]}"""
        val grafos = listOfNotNull(
            enc.takeIf { removerGrafo != "encoder" },
            dec.takeIf { removerGrafo != "decoder" },
            proj.takeIf { comProjetor && removerGrafo != "projetor" },
        )
        return """{"schema":"sig-whisper-npu-pacote/v1","modelo":"whisper-small","versao":"1","soc":"SM8850","htp_arch":"81",""" +
            """"mel_bins":80,"cache_posicoes":200,"cache_self_passado":199,""" +
            """"cruzadas_no_encoder":$cruzadasNoEncoder,""" +
            """"camadas":{"encoder":12,"decoder":12,"projecoes_cruzadas":24},""" +
            """"d_model":768,"heads":12,"head_dim":64,"vocab":51865,""" +
            """"grafos":[${grafos.joinToString(",")}],""" +
            """"arquivos":[${arquivosJson(c, s8850)}]}"""
    }

    @Test
    fun `small de dois grafos e aceito no SM8850 com 24 cruzadas do encoder`() {
        val c = WhisperNpuModelos.SMALL
        val pacote = PacoteQuant.ler(manifestoSmall2g(), c, s8850)
        assertTrue(pacote.cruzadasNoEncoder)
        assertEquals(24, pacote.cruzadas.size)
        assertTrue(pacote.projetor == null)
        assertEquals(24, pacote.encoder.saidas.size)
        // Escalas/offsets vêm do manifesto (contexto do AI Hub), não de constantes.
        val logits = pacote.saidaLogits
        assertEquals(0.0012925398768857121, checkNotNull(logits.escala), 0.0)
        assertEquals(-17867, logits.offset)
        assertEquals(4.677007018472068e-05, checkNotNull(pacote.encoder.entradas[0].escala), 0.0)
        // A MESMA classe no SM8550 continua exigindo três grafos.
        assertEquals("variante:true!=false", recusa { PacoteQuant.ler(manifestoSmall2g(), c, s8550) })
        // Projetor indevido no SM8850 é recusado mesmo com a variante certa.
        assertEquals("projetor_indevido", recusa {
            PacoteQuant.ler(manifestoSmall2g(comProjetor = true, cruzadasNoEncoder = true), c, s8850)
        })
        assertEquals("sem_grafo:decoder", recusa {
            PacoteQuant.ler(manifestoSmall2g(removerGrafo = "decoder"), c, s8850)
        })
        assertEquals("sem_grafo:encoder", recusa {
            PacoteQuant.ler(manifestoSmall2g(removerGrafo = "encoder"), c, s8850)
        })
        // Falta de uma K/V cruzada do encoder (grafo sem uma das 24 saídas): recusa.
        val semCruzada = manifestoSmall2g().replace(
            "," + t("v_cache_cross_11", "QNN_DATATYPE_UFIXED_POINT_8", "12,1,1500,64", 0.06397456675767899, -128),
            "",
        )
        val motivoSemCruzada = recusa { PacoteQuant.ler(semCruzada, c, s8850) }
        assertTrue(
            "cruzada faltando precisa recusar (obtido: $motivoSemCruzada)",
            motivoSemCruzada.startsWith("cruzadas:") || motivoSemCruzada.startsWith("encoder_saidas:"),
        )
    }

    // --------------------------------------------------- identidade e download

    @Test
    fun `identidade distingue SoC e variante e chave antiga nao contamina`() {
        val sha = "a".repeat(64)
        val a = WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-small", "1", sha, s8550)!!
        val b = WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-small", "1", sha, s8850)!!
        assertNotEquals(a.chave, b.chave)
        assertTrue("variante 2g na chave", b.chave.contains("|w8a16-small-2g|"))
        assertTrue("variante 3g (SM8550) na chave", a.chave.contains("|w8a16-small|"))
        assertEquals(sha, b.chave.substringAfterLast('|'))
        // Turbo SM8550 (w8a16) x SM8850 (w8a16): o SoC separa.
        assertNotEquals(
            WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-large-v3-turbo", "3", sha, s8550)!!.chave,
            WhisperNpuSnapshot.IdentidadeArtefato.de("whisper-large-v3-turbo", "3", sha, s8850)!!.chave,
        )
        // Falhas do SM8550 não bloqueiam o SM8850 (mesmo modelo, mesmo sha).
        val ident8550 = a.chave
        val ident8850 = b.chave
        val valores = mapOf(ident8550 to 3)
        assertEquals(0, WhisperOrtHtpAdmissao.migrarMemoria(valores, ident8850).falhas)
        assertEquals(3, WhisperOrtHtpAdmissao.migrarMemoria(valores, ident8550).falhas)
        // A forma legada de 4 campos da MESMA identidade (sha curto) migra.
        val legada = "whisper-small|$s8850|v1|${sha.take(12)}"
        val memoria = WhisperOrtHtpAdmissao.migrarMemoria(mapOf(legada to 2), ident8850)
        assertEquals(2, memoria.falhas)
        assertEquals(ident8850, memoria.versao)
    }

    @Test
    fun `plano de download e espaco usam o artefato do SoC`() {
        val pequeno = WhisperNpuModelos.planoDeDownload("whisper-small", true, 0L, socModelo = s8850)
        assertEquals(1, pequeno.itens.size)
        assertEquals("sig-whisper-w8a16-small-2g-sm8850-v1.zip", pequeno.itens[0].nome)
        assertEquals(359_190_743L, pequeno.itens[0].bytes)
        assertTrue(pequeno.itens[0].url.endsWith("/packages/npu-w8a16-small-2g/sm8850/1/sig-whisper-w8a16-small-2g-sm8850-v1.zip"))
        assertEquals(359_190_743L, pequeno.totalBytes)
        // O plano do SM8550 continua exatamente o de antes.
        val antigo = WhisperNpuModelos.planoDeDownload("whisper-small", true, 0L, socModelo = s8550)
        assertEquals("sig-whisper-w8a16-small-sm8550-v1.zip", antigo.itens[0].nome)
        assertEquals(WhisperNpuModelos.SMALL.zipBytes, antigo.itens[0].bytes)
        assertTrue(antigo.itens[0].url.endsWith("/packages/npu-w8a16-small/sm8550/1/sig-whisper-w8a16-small-sm8550-v1.zip"))
        // Sem QAIRT o plano acrescenta o ZIP do QAIRT; SoC desconhecido não tem plano.
        assertEquals(2, WhisperNpuModelos.planoDeDownload("whisper-tiny", false, 55_000_000L, socModelo = s8850).itens.size)
        assertTrue(WhisperNpuModelos.planoDeDownload("whisper-tiny", true, 0L, socModelo = "SM7650").itens.isEmpty())

        // Turbo: bytes/SHA/URL próprios no SM8850 e inalterados no SM8550.
        assertEquals(
            "sig-whisper-w8a16-sm8850-v3.zip",
            WhisperOrtNpuPacote.planoDeDownload(true, false, s8850).arquivos[0].nome,
        )
        assertEquals(988_968_715L, WhisperOrtNpuPacote.bytesParaBaixar(true, false, s8850))
        assertEquals(988_968_715L, WhisperOrtNpuPacote.planoDeDownload(true, false, s8850).arquivos[0].bytes)
        assertEquals(
            988_968_715L + 988_956_292L + 64L * 1024 * 1024,
            WhisperOrtNpuPacote.espacoNecessario(true, false, s8850),
        )
        assertEquals(WhisperOrtNpuPacote.SHA256_ZIP, WhisperOrtNpuPacote.sha256DoPacote("3", s8550))
        assertEquals(
            "03ead8389493faf783f17bc9f7ca44450feca821b8696aa34f00e677ed26710c",
            WhisperOrtNpuPacote.sha256DoPacote("3", s8850),
        )
        assertEquals(WhisperOrtNpuPacote.SHA256_ZIP_ANTERIOR, WhisperOrtNpuPacote.sha256DoPacote("2", s8550))
        assertTrue(WhisperOrtNpuPacote.especDoSoc("SM7650") == null)
        assertEquals("SM8850", WhisperOrtNpuPacote.especDoSoc(s8850)?.soc)
        assertEquals("SM8550", WhisperOrtNpuPacote.especDoSoc(s8550)?.soc)
    }
}
