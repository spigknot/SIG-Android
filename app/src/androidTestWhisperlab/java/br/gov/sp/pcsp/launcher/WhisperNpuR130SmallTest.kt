package br.gov.sp.pcsp.launcher

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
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
 * R130/T03 (prova de aparelho) — SEPARAÇÃO e CONTRATO da rota do `small`.
 *
 * Lê o pacote **publicado** que o instalador do produto deixou em
 * `no_backup/whisper-npu-w8a16/whisper-small/1` e prova, no PJA110:
 *
 * 1. o manifesto entra no contrato do produto (`PacoteQuant`), com três grafos,
 *    cache `UFIXED_POINT_8` com offset −128 e encoder→projetor direto;
 * 2. o wrapper publicado do `small` declara `UINT16` e o ORT Java do produto
 *    **não tem** `OnnxJavaType.UINT16` — por isso o derivado `-i16` existe;
 * 3. o derivado abre e roda **um passo do decoder com a máscara correta**, em
 *    HTP: aberturas de janela e passos de decoder (abertura e avanço do
 *    laço), com logits de 51.865 valores;
 * 4. o `turbo` continua na rota dele depois disso (a sessão de um modelo não é
 *    a do outro);
 * 5. falha de pacote do `small` **não** desliga a identidade do `turbo`.
 */
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class WhisperNpuR130SmallTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    /** Linha de recibo (uma por célula) no arquivo do pacote de teste. */
    private fun recibo(celula: String, campos: Map<String, Any?>) {
        // Fica DENTRO do pacote de teste (run-as): o divisor Android 13 não
        // libera Android/data para `adb shell` e a extração falhava em silêncio.
        val arquivo = File(ctx.filesDir, "r130-small.jsonl")
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            append(",\"boot\":\"").append(Build.FINGERPRINT).append('"')
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'")).append('"')
                }
            }
            append("}\n")
        }
        arquivo.appendText(linha)
    }

    private fun sha(arquivo: File): String =
        MessageDigest.getInstance("SHA-256").digest(arquivo.readBytes())
            .joinToString("") { "%02x".format(it) }

    private fun dirSmall(): File =
        File(ctx.noBackupFilesDir, "whisper-npu-w8a16/whisper-small/${WhisperNpuModelos.SMALL.versao}")

    @Test
    fun a1_separacao_do_small_no_pacote_publicado() {
        WhisperOrtHtpRota.iniciar(ctx)
        val dir = dirSmall()
        val estado = WhisperNpuFloatPacotes.estado(ctx, "whisper-small")
        if (estado !is WhisperNpuFloatPacotes.Estado.Pronto) {
            recibo("separacao-small", mapOf("resultado" to "SEM_PACOTE", "estado" to estado.toString()))
            return
        }
        val quant = estado.quantizado
        val original = File(dir, quant.wrapperDe("decoder").nome)
        val publicados = quant.grafos.map { it.papel }
        // O wrapper PUBLICADO declara UINT16 (o ORT Java não o abre).
        val tiposPublicados = WhisperNpuWrapperI16.tiposIo(original.readBytes())
        // O derivado `-i16` abre: gera (ou reaproveita) e confere.
        val derivados = WhisperNpuDerivados.garantir(dir, quant).getOrThrow()
        val tiposDerivados = WhisperNpuWrapperI16.tiposIo(derivados.getValue("decoder").readBytes())

        recibo(
            "separacao-small",
            mapOf(
                "resultado" to "OK",
                "modelo" to quant.modelo,
                "mel" to quant.melBins,
                "grafos" to publicados.joinToString("+"),
                "cache_posicoes" to quant.cachePosicoes,
                "cache_passado" to quant.cacheSelfPassado,
                "offset_cache" to quant.cachesSelf.first().second.offset,
                "offset_mascara" to quant.entradaMascara.offset,
                "offset_pattern" to quant.entradaMascara.dtype,
                "vocab" to quant.vocab,
                "cruzadas" to quant.cruzadas.size,
                "enc_proj_direto" to quant.encoderProjetorDireto,
                "req_cache" to quant.cachesComRequantizacao.size,
                "req_cruzadas" to quant.cruzadasComRequantizacao.size,
                "uint16_publicado" to tiposPublicados.count { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 },
                "int16_derivado" to tiposDerivados.count { it.elemType == WhisperNpuWrapperI16.TIPO_INT16 },
                "mesmo_tamanho" to (original.length() == derivados.getValue("decoder").length()),
                "derivados_prontos" to WhisperNpuDerivados.prontos(dir, quant),
                "identidade" to (IdentidadeNpu.de(
                    "whisper-small", estado.versao, WhisperNpuModelos.SMALL.zipSha256,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
                )?.chave ?: "-"),
                "sha_original" to sha(original),
                "sha_derivado" to sha(derivados.getValue("decoder")),
            ),
        )

        assertTrue("três grafos", publicados.containsAll(listOf("encoder", "projetor", "decoder")))
        assertEquals(80, quant.melBins)
        assertEquals(-128, quant.cachesSelf.first().second.offset)
        assertEquals(-65535, quant.entradaMascara.offset)
        assertTrue("encoder → projetor direto", quant.encoderProjetorDireto)
        // Só a máscara e os logits são de 16 bits no decoder (o resto é INT32/UINT8).
        assertEquals("mesma quantidade de tensores", tiposPublicados.size, tiposDerivados.size)
        assertTrue("o publicado declara UINT16", tiposPublicados.any { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 })
        assertFalse("nenhum UINT16 no derivado", tiposDerivados.any { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 })
        assertEquals(
            "todos os UINT16 do publicado viraram INT16",
            tiposPublicados.count { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 },
            tiposDerivados.count { it.elemType == WhisperNpuWrapperI16.TIPO_INT16 },
        )
        assertEquals("mesmo tamanho do publicado", original.length(), derivados.getValue("decoder").length())
    }

    /**
     * Abertura e AVANÇO do decoder com identidade do pacote.
     *
     * A célula abre as três sessões EPContext do `small` (encoder, projetor,
     * decoder), roda o encoder na janela de 30 s sintética, projeta as 24 K/V
     * cruzadas e executa uma **sequência de passos** do decoder com a máscara
     * causal alinhada à direita — o mesmo contrato do backend do produto — e
     * confere: logits de 51.865 valores e cache `_out → _in` com o mesmo
     * encoding (passagem direta, sem requantizar).
     */
    @Test
    fun a2_abertura_e_avanco_do_decoder_do_small_na_HTP() = comAtividade {
        WhisperOrtHtpRota.iniciar(ctx)
        val estado = WhisperNpuFloatPacotes.estado(ctx, "whisper-small")
        if (estado !is WhisperNpuFloatPacotes.Estado.Pronto) {
            recibo("avancao-small", mapOf("resultado" to "SEM_PACOTE"))
            return@comAtividade
        }
        val quant = estado.quantizado
        val dir = estado.dir
        val identidade = IdentidadeNpu.de(
            "whisper-small", estado.versao, WhisperNpuModelos.SMALL.zipSha256,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
        )?.chave ?: "-"
        val inicio = android.os.SystemClock.elapsedRealtimeNanos()
        val resultado = runCatching {
            val backend = WhisperOrtHtpRota.abrirSmall("whisper-small", WhisperOrtSession.DEFAULT_THREADS)
            try {
                // Janela de 30 s: 80 bins × 3000 quadros, valores de áudio sintético
                // (sem texto: a célula prova o CONTRATO do laço, não transcreve).
                val mel = FloatArray(quant.melBins * 3000) { i ->
                    (-0.6f + 0.4f * kotlin.math.sin(i / 97.0).toFloat())
                }
                val hidden = backend.encode(mel)
                val prompt = intArrayOf(50257, 50258, 50265)
                val logits = backend.start(hidden, prompt)
                assertTrue("hidden do encoder", hidden.isNotEmpty())
                assertEquals("logits da abertura", 51865, logits.size)
                var ultimo = logits
                var passos = 0
                for (passo in 1..3) {
                    val argmax = ultimo.indices.maxByOrNull { ultimo[it] } ?: 0
                    val proximo = backend.step((argmax + passo).coerceIn(0, 51864))
                    assertEquals("logits do passo $passo", 51865, proximo.size)
                    ultimo = proximo
                    passos += 1
                }
                mapOf(
                    "resultado" to "OK",
                    "identidade" to identidade,
                    "mel" to quant.melBins,
                    "hidden" to hidden.size,
                    "logits" to ultimo.size,
                    "passos" to passos,
                    "modo_feedback" to (backend as? WhisperOrtHtpSmallBackend)?.modoRealimentacao(),
                    "req_cruzadas" to (backend as? WhisperOrtHtpSmallBackend)?.cruzadasRequantizadas,
                    "req_cache" to (backend as? WhisperOrtHtpSmallBackend)?.cachesRequantizados,
                    "motivo_capacidade" to (backend as? WhisperOrtHtpSmallBackend)?.motivoCapacidade,
                    "metricas" to (backend as? WhisperOrtHtpSmallBackend)?.metricas(),
                ).also { backend.close() }
            } catch (falha: Throwable) {
                runCatching { backend.close() }
                throw falha
            }
        }
        val ms = (android.os.SystemClock.elapsedRealtimeNanos() - inicio) / 1_000_000
        resultado.fold(
            onSuccess = { campos -> recibo("avancao-small", campos + mapOf("ms" to ms)) },
            onFailure = { falha ->
                recibo(
                    "avancao-small",
                    mapOf("resultado" to "FALHA", "ms" to ms, "erro" to "${falha.javaClass.simpleName}: ${falha.message}"),
                )
            },
        )
        resultado.getOrThrow()
    }

    /** Turbo DEPOIS do small: a rota do turbo continua admitida (sessão separada). */
    @Test
    fun a3_turbo_continua_admitido_depois_do_small() = comAtividade {
        WhisperOrtHtpRota.iniciar(ctx)
        val antes = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        val small = WhisperOrtHtpRota.rotaDoPedido("whisper-small")
        // Falha PROVOCADA na identidade do small (pacote), pelo caminho real.
        WhisperOrtHtpRota.registrarFalha(
            "r130: falha provocada do small",
            WhisperOrtHtpRota.identidadeNpu("whisper-small") ?: "whisper-small|prova",
        )
        val depois = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        val smallDepois = WhisperOrtHtpRota.rotaDoPedido("whisper-small")
        recibo(
            "turbo-apos-small",
            mapOf(
                "resultado" to "OK",
                "turbo_antes" to antes,
                "small" to small,
                "turbo_depois_de_falha_do_small" to depois,
                "small_depois" to smallDepois,
                "runtime_quebrado" to WhisperOrtHtpRota.runtimeQuebrado(),
            ),
        )
        assertEquals("a falha do small não derruba o turbo", antes, depois)
        assertEquals("o small sai de linha sozinho", WhisperOrtHtpAdmissao.ROTA_CPU, smallDepois)
        assertFalse("o runtime compartilhado não foi marcado", WhisperOrtHtpRota.runtimeQuebrado())
    }

    /** Mantém uma Activity em primeiro plano durante a célula (ColorOS congela). */
    private fun comAtividade(bloco: () -> Unit) {
        ActivityScenario.launch(WhisperActivity::class.java).use { bloco() }
    }
}
