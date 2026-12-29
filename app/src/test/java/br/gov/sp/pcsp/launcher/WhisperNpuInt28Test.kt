package br.gov.sp.pcsp.launcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-28 — contrato do Small 2G SM8850 refeito (ZIP com wrappers EPContext-only
 * INT16 + licenças/atribuições) e a regra que dispensa o derivado `-i16`
 * quando o wrapper já nasce jogável. O caminho do SM8550 (wrappers UINT16)
 * continua exigindo o derivado, coberto pelo [WhisperNpuPacoteQuantTest].
 */
class WhisperNpuInt28Test {

    @get:Rule
    val temp = TemporaryFolder()

    private fun manifestoNovo(): String =
        javaClass.classLoader!!.getResourceAsStream("int28/small-manifest.json")
            ?.use { String(it.readBytes(), Charsets.UTF_8) }
            ?: error("fixture int28/small-manifest.json ausente")

    private fun wrappers(dir: File, pacote: PacoteQuant, elemType: Int) {
        for (papel in listOf("encoder", "decoder")) {
            File(dir, pacote.wrapperDe(papel).nome).writeBytes(modeloOnnx(elemType))
        }
    }

    @Test
    fun `contrato SM8850 do small aponta o ZIP INT28 com licencas e atribuicoes`() {
        val artefato = requireNotNull(WhisperNpuModelos.SMALL.artefatoParaSinox())
        assertEquals(359_190_743L, artefato.zipBytes)
        assertEquals(
            "14b2e5ed80606f4601581f183ffa3397b70fa23a111fb6f53575ea0caa434509",
            artefato.zipSha256,
        )
        val nomes = artefato.arquivos.map { it.nome }
        assertTrue("licença Apache no contrato", "LICENSE-APACHE-2.0.txt" in nomes)
        assertTrue("licença MIT no contrato", "LICENSE-MIT.txt" in nomes)
        assertTrue("atribuições no contrato", "NOTICE.txt" in nomes)
        val m = JSONObject(manifestoNovo())
        assertEquals("i16", m.getString("dtype"))
        assertEquals("Apache-2.0", m.getString("licenca"))
        val porNome = artefato.arquivos.associateBy { it.nome }
        for (i in 0 until m.getJSONArray("arquivos").length()) {
            val a = m.getJSONArray("arquivos").getJSONObject(i)
            val esperado = porNome[a.getString("nome")] ?: error("arquivo fora do contrato: ${a.getString("nome")}")
            assertEquals(esperado.papel, a.getString("papel"))
            assertTrue("SHA declarado do ZIP", a.getString("sha256").matches(Regex("[0-9a-f]{64}")))
        }
    }

    @Test
    fun `wrapper ja em INT16 dispensa derivado e marcador`() {
        val dir = temp.newFolder("small-2g")
        val pacote = PacoteQuant.ler(manifestoNovo(), WhisperNpuModelos.SMALL, "SM8850")
        wrappers(dir, pacote, WhisperNpuWrapperI16.TIPO_INT16)

        assertFalse("wrapper INT16 não exige derivado", WhisperNpuDerivados.necessarios(dir, pacote))
        assertTrue("pronto sem marcador i16", WhisperNpuDerivados.prontos(dir, pacote))
        assertNull("verificação não pede marcador", WhisperNpuDerivados.verificar(dir, pacote))

        val mapa = WhisperNpuDerivados.mapa(dir, pacote)
        assertEquals(setOf("encoder", "decoder"), mapa.keys)
        assertEquals("encoder.onnx", mapa.getValue("encoder").name)
        assertEquals("decoder.onnx", mapa.getValue("decoder").name)

        val gerados = WhisperNpuDerivados.garantir(dir, pacote).getOrThrow()
        assertEquals("encoder.onnx", gerados.getValue("encoder").name)
        assertEquals("decoder.onnx", gerados.getValue("decoder").name)
        assertFalse(File(dir, "encoder-i16.onnx").exists())
        assertFalse(File(dir, "decoder-i16.onnx").exists())
        assertFalse(File(dir, WhisperNpuDerivados.MARCADOR).exists())
        assertTrue(WhisperNpuDerivados.prontos(dir, pacote))
    }

    @Test
    fun `basta um wrapper UINT16 para o derivado voltar a ser exigido`() {
        val dir = temp.newFolder("small-mix")
        val pacote = PacoteQuant.ler(manifestoNovo(), WhisperNpuModelos.SMALL, "SM8850")
        wrappers(dir, pacote, WhisperNpuWrapperI16.TIPO_INT16)
        File(dir, pacote.wrapperDe("decoder").nome)
            .writeBytes(modeloOnnx(WhisperNpuWrapperI16.TIPO_UINT16))

        assertTrue(WhisperNpuDerivados.necessarios(dir, pacote))
        assertFalse("sem marcador ainda não está pronto", WhisperNpuDerivados.prontos(dir, pacote))
        assertEquals("marcador i16 ausente", WhisperNpuDerivados.verificar(dir, pacote))
        val gerados = WhisperNpuDerivados.garantir(dir, pacote).getOrThrow()
        assertEquals("decoder-i16.onnx", gerados.getValue("decoder").name)
        assertEquals("encoder-i16.onnx", gerados.getValue("encoder").name)
        assertTrue(WhisperNpuDerivados.prontos(dir, pacote))
    }

    @Test
    fun `licencas do Whisper existem nos assets e dizem MIT Apache e RAIL`() {
        val raiz = listOf("src/main/assets", "app/src/main/assets", "../app/src/main/assets")
            .map { File(it) }.firstOrNull { it.isDirectory }
            ?: error("assets do app não encontrados a partir de ${File(".").absolutePath}")
        val apache = File(raiz, "licenses/whisper/LICENSE-APACHE-2.0.txt").readText()
        val mit = File(raiz, "licenses/whisper/LICENSE-MIT.txt").readText()
        val notice = File(raiz, "licenses/whisper/NOTICE.txt").readText()
        assertTrue("texto Apache 2.0", apache.contains("Apache License") && apache.contains("Version 2.0"))
        assertTrue("texto MIT/copyright OpenAI", mit.contains("MIT License") && mit.contains("OpenAI"))
        assertTrue("atribuição Qualcomm AI Hub", notice.contains("Whisper-Small-Quantized"))
        assertTrue("link RAIL", notice.contains("https://www.qualcomm.com/site/responsible-ai-license"))
    }

    /** Artefato SM8850 do Small (o mesmo caminho público usa `artefatoPara`). */
    private fun WhisperNpuModelos.Contrato.artefatoParaSinox(): WhisperNpuModelos.ArtefatoSoc? =
        artefatoParaSoc(WhisperOrtHtpAdmissao.SOC_SM8850)

    /** ModelProto mínimo com um IO de entrada e um de saída no `elemType` dado. */
    private fun modeloOnnx(elemType: Int): ByteArray {
        fun varint(v: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var x = v
            while (true) {
                val b = (x and 0x7F).toInt()
                x = x ushr 7
                if (x == 0L) {
                    out.write(b)
                    return out.toByteArray()
                }
                out.write(b or 0x80)
            }
        }

        fun tag(f: Int, w: Int) = varint(((f shl 3) or w).toLong())

        fun campoBytes(f: Int, b: ByteArray) = tag(f, 2) + varint(b.size.toLong()) + b

        fun campoVarint(f: Int, v: Long) = tag(f, 0) + varint(v)

        fun valueInfo(nome: String): ByteArray =
            campoBytes(1, nome.toByteArray()) + campoBytes(2, campoBytes(1, campoVarint(1, elemType.toLong())))

        val graph = campoBytes(11, valueInfo("in")) + campoBytes(12, valueInfo("out"))
        return campoVarint(1, 8) + campoBytes(7, graph)
    }

    /**
     * INT-28 — a tela de rotas do SM8850 tem de usar o estado REAL (SHA incluso),
     * não o atalho só-tamanho: com um byte trocado no encoder de mesmo tamanho, a
     * rota efetiva caía em CPU (`sha:...`) e a linha NPU continuava “Pronta”
     * (o teste de aceite `recusaShaSmallComTela` esperou 120 s). O SM8550 não
     * muda: continua no `prontoRapido`.
     */
    @Test
    fun `fatos de rota do SM8850 usam o estado real com SHA`() {
        val src = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val texto = File(src, "java/br/gov/sp/pcsp/launcher/WhisperLocalRouteFacts.kt").readText()
        assertTrue(texto.contains("normalizarSoc(socModelo) == WhisperOrtHtpAdmissao.SOC_SM8850"))
        assertTrue(texto.contains("WhisperNpuFloatPacotes.estado(context, model.ortModel, socModelo = socModelo)"))
        // o ramo do SM8550 segue usando o prontoRapido (a chamada continua no arquivo)
        assertTrue(texto.contains("WhisperNpuFloatPacotes.prontoRapido(context, model.ortModel, socModelo)"))
    }
}
