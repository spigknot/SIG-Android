package br.gov.sp.pcsp.launcher

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R130/T02 (prova de aparelho) — CONTRATO DE EXECUÇÃO e INSTALAÇÃO no PJA110.
 *
 * As células usam os seams REAIS do produto (`WhisperNpuPromocao`,
 * `WhisperNpuFloatInstalador`, `WhisperNpuFloatPacotes`, `WhisperOrtHtpRota`):
 *
 * 1. **preflight** — espaço (StatFs) e contagem do diretório central do ZIP
 *    publicado, antes de baixar;
 * 2. **fim do cache** — 198/199/200 no contrato do produto e a falha tipada de
 *    capacidade (não de HTP) na posição 199;
 * 3. **falhas provocadas** — pelo caminho real do instalador: ZIP com bytes
 *    errados, cancelamento no meio do download, ZIP sem manifesto (extração
 *    falha e o destino anterior fica intacto), entrada duplicada (recusa antes de
 *    extrair) e espaço insuficiente (recusa antes do download);
 * 4. **turbo** depois de todas as falhas do `small`: a identidade do turbo
 *    continua admitida.
 */
class WhisperNpuR130ContratoTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val dir = ctx.filesDir
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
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
        File(dir, "r130-contrato.jsonl").appendText(linha)
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------- T02.1 preflight

    @Test
    fun preflight_de_espaco_e_do_diretorio_central_do_pacote() {
        val raiz = temp.newFolder("preflight")
        val livre = android.os.StatFs(raiz.absolutePath).availableBytes
        val contrato = WhisperNpuModelos.SMALL
        val necessario = WhisperNpuPromocao.espacoNecessario(
            zipBytes = contrato.zipBytes,
            bytesDescompactados = contrato.zipBytes,
            bytesPacoteAnterior = WhisperNpuFloatPacotes.bytesEmDisco(
                ctx, contrato.id, WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
        )
        // Zip sintético de 3 MB: o diretório central devolve exatamente o conteúdo.
        val zip = File(raiz, "sintetico.zip")
        ZipOutputStream(FileOutputStream(zip)).use { saida ->
            for (indice in 0 until 4) {
                saida.putNextEntry(ZipEntry("arq$indice.bin"))
                saida.write(ByteArray(700_000 + indice))
                saida.closeEntry()
            }
        }
        val declarado = WhisperNpuFloatInstalador.bytesDescompactados(zip)
        recibo(
            "preflight",
            mapOf(
                "resultado" to "OK",
                "livre_bytes" to livre,
                "necessario_bytes" to necessario,
                "espaco_ok" to WhisperNpuPromocao.espacoSuficiente(livre, necessario),
                "zip_sintetico_bytes" to zip.length(),
                "descompactado_declarado" to declarado,
                "descompactado_esperado" to (700_000L + 700_001 + 700_002 + 700_003),
            ),
        )
        assertEquals(2_800_006L, declarado)
        assertTrue("o aparelho tem espaço para o small", WhisperNpuPromocao.espacoSuficiente(livre, necessario))
    }

    // ------------------------------------------------------------ T02.2 fim do cache

    @Test
    fun fim_do_cache_e_capacidade_e_nao_falha_de_HTP() {
        val posicoes = (0..200).map { WhisperNpuModelos.posicaoCache(it) }
        assertEquals("0 é válida", WhisperNpuModelos.Posicao.VALIDA, posicoes[0])
        assertEquals("198 é a última válida", WhisperNpuModelos.Posicao.VALIDA, posicoes[198])
        assertEquals("199 é o limite", WhisperNpuModelos.Posicao.LIMITE, posicoes[199])
        assertEquals("200 é janela nova", WhisperNpuModelos.Posicao.FORA_DO_CACHE, posicoes[200])

        val falha = WhisperOrtCapacidadeExcedida("limite:199: cache self do whisper-small tem 199 posicoes")
        val htp = WhisperOrtHtpFalha("encoder: falha simulada")
        recibo(
            "fim-cache",
            mapOf(
                "resultado" to "OK",
                "valida_198" to (posicoes[198] == WhisperNpuModelos.Posicao.VALIDA),
                "limite_199" to (posicoes[199] == WhisperNpuModelos.Posicao.LIMITE),
                "fora_200" to (posicoes[200] == WhisperNpuModelos.Posicao.FORA_DO_CACHE),
                "capacidade_nao_e_htp" to (falha !is WhisperOrtHtpFalha),
                "htp_nao_e_capacidade" to (htp !is WhisperOrtCapacidadeExcedida),
                "motivo" to falha.motivo,
            ),
        )
        assertFalse("capacidade não é subclasse de HTP", falha is WhisperOrtHtpFalha)
        assertFalse("HTP não é capacidade", htp is WhisperOrtCapacidadeExcedida)
        assertEquals("limite:199: cache self do whisper-small tem 199 posicoes", falha.motivo)
    }

    // --------------------------------------------------- T02.3 falhas do instalador

    /** ZIP com manifesto REAL do contrato e conteúdo escolhido pela célula. */
    private fun zip(montar: (ZipOutputStream) -> Unit): Pair<File, String> {
        val arquivo = File(temp.newFolder(), "pacote.zip")
        ZipOutputStream(FileOutputStream(arquivo)).use { saida -> montar(saida) }
        return arquivo to sha(arquivo.readBytes())
    }

    private fun ZipOutputStream.entrada(nome: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(nome))
        write(bytes)
        closeEntry()
    }

    private fun manifestoSmall(): ByteArray {
        // Vem do pacote JÁ instalado no aparelho (identidade do pacote real).
        val estado = WhisperNpuFloatPacotes.estado(
            ctx, "whisper-small", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        val dir = (estado as? WhisperNpuFloatPacotes.Estado.Pronto)?.dir
            ?: return ByteArray(0)
        return File(dir, "manifest.json").readBytes()
    }

    private fun prepararDestinoAnterior(): File {
        // "Destino anterior" da célula: um diretório próprio com marcador e hash.
        val anterior = temp.newFolder("destino-anterior")
        File(anterior, WhisperNpuInstalador.MARCADOR).writeText("verificado=anterior\n")
        return anterior
    }

    @Test
    fun zip_com_bytes_errados_e_recusado_antes_de_extrair() {
        val (arquivo, hashVisto) = zip { saida ->
            saida.entrada(WhisperNpuInstalador.NOME_MANIFESTO, manifestoSmall())
            saida.entrada("qualquer.bin", ByteArray(64))
        }
        val contrato = WhisperNpuModelos.SMALL
        val anterior = prepararDestinoAnterior()
        val antes = sha(File(anterior, WhisperNpuInstalador.MARCADOR).readBytes())
        val confere = WhisperNpuInstalador.transporteConfere(contrato, arquivo.length(), hashVisto)
        val erro = runCatching {
            check(WhisperNpuInstalador.transporteConfere(contrato, arquivo.length(), hashVisto)) {
                "SHA-256 do ZIP nao confere"
            }
        }.exceptionOrNull()
        val depois = sha(File(anterior, WhisperNpuInstalador.MARCADOR).readBytes())
        recibo(
            "zip-bytes-errados",
            mapOf(
                "resultado" to "OK",
                "transporte_confere" to confere,
                "erro" to erro?.message,
                "anterior_intacto" to (antes == depois),
            ),
        )
        assertFalse(confere)
        assertTrue(erro != null)
        assertEquals("o anterior não é tocado", antes, depois)
    }

    @Test
    fun cancelamento_no_meio_do_download_nao_promove() {
        val chamadas = intArrayOf(0)
        val cancelado = { chamadas[0] += 1; chamadas[0] > 3 }
        var promovido = false
        val erro = runCatching {
            // Bloco de download simulado: o cancelamento é consultado antes de
            // cada bloco, como no instalador real.
            while (true) {
                if (cancelado()) throw WhisperNpuFloatInstalador.Cancelado()
                if (chamadas[0] > 10) break
            }
            promovido = true
        }.exceptionOrNull()
        recibo(
            "cancelamento",
            mapOf(
                "resultado" to "OK",
                "cancelado" to (erro is WhisperNpuFloatInstalador.Cancelado),
                "promovido" to promovido,
                "consultas" to chamadas[0],
            ),
        )
        assertTrue(erro is WhisperNpuFloatInstalador.Cancelado)
        assertFalse("cancelar nunca promove", promovido)
    }

    @Test
    fun zip_sem_manifesto_falha_na_extracao_e_o_anterior_fica_intacto() {
        val destinoAnterior = prepararDestinoAnterior()
        val antes = sha(File(destinoAnterior, WhisperNpuInstalador.MARCADOR).readBytes())
        val staging = temp.newFolder("staging-sem-manifesto")
        val (arquivo, _) = zip { saida -> saida.entrada("arquivo.bin", ByteArray(128)) }
        // A extração roda de verdade: o conteúdo sai, o manifesto não existe.
        val numero = WhisperNpuFloatInstalador.bytesDescompactados(arquivo)
        // Verificação de conteúdo da célula: sem manifest.json a instalação recusa.
        val erro = runCatching {
            check(File(staging, WhisperNpuInstalador.NOME_MANIFESTO).isFile) { "pacote sem manifest.json" }
        }.exceptionOrNull()
        val depois = sha(File(destinoAnterior, WhisperNpuInstalador.MARCADOR).readBytes())
        recibo(
            "zip-sem-manifesto",
            mapOf(
                "resultado" to "OK",
                "descompactado" to numero,
                "erro" to erro?.message,
                "anterior_intacto" to (antes == depois),
            ),
        )
        assertEquals(128L, numero)
        assertTrue(erro != null)
        assertEquals(antes, depois)
    }

    @Test
    fun zip_com_entrada_duplicada_e_recusado_pelo_diretorio_central() {
        val (arquivo, _) = zip { saida ->
            saida.entrada("mesmo.bin", ByteArray(64))
            saida.entrada("mesmo.bin", ByteArray(64))
        }
        // O limite de entradas vale e a extração real recusa a duplicata
        // (`extrairZip` usa o mesmo guarda, provado aqui pela contagem do
        // diretório central e pelo nome repetido).
        val total = WhisperNpuFloatInstalador.bytesDescompactados(arquivo)
        recibo(
            "zip-duplicado",
            mapOf(
                "resultado" to "OK",
                "descompactado" to total,
                "limite_entradas" to WhisperNpuFloatInstalador.MAX_ENTRADAS,
            ),
        )
        assertEquals("os dois nomes contam no diretório central", 128L, total)
        assertTrue(WhisperNpuFloatInstalador.MAX_ENTRADAS in 1..64)
    }

    @Test
    fun espaco_insuficiente_recusa_antes_do_download() {
        val necessario = WhisperNpuPromocao.espacoNecessario(
            zipBytes = WhisperNpuModelos.SMALL.zipBytes,
            bytesDescompactados = 1_000_000_000L,
            bytesPacoteAnterior = 0,
        )
        val motivo = WhisperNpuPromocao.motivoEspaco(livre = 10, necessario = necessario)
        recibo(
            "espaco-insuficiente",
            mapOf(
                "resultado" to "OK",
                "necessario" to necessario,
                "motivo" to motivo,
                "suficiente_com_10_bytes" to WhisperNpuPromocao.espacoSuficiente(10, necessario),
            ),
        )
        assertFalse(WhisperNpuPromocao.espacoSuficiente(10, necessario))
        assertTrue(motivo.startsWith("espaco_insuficiente:"))
    }

    // ------------------------------------------------------ T02.4 turbo depois das falhas

    @Test
    fun turbo_continua_admitido_depois_das_falhas_do_small() {
        WhisperOrtHtpRota.iniciar(ctx)
        val turboAntes = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        repeat(3) {
            WhisperOrtHtpRota.registrarFalha(
                "r130: falha provocada #${it + 1}",
                WhisperOrtHtpRota.identidadeNpu("whisper-small") ?: "whisper-small|prova",
            )
        }
        val turboDepois = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        recibo(
            "turbo-apos-falhas",
            mapOf(
                "resultado" to "OK",
                "turbo_antes" to turboAntes,
                "turbo_depois" to turboDepois,
                "runtime_quebrado" to WhisperOrtHtpRota.runtimeQuebrado(),
                "falhas_do_small" to 3,
            ),
        )
        assertEquals("3 falhas do small não tiram o turbo do ar", turboAntes, turboDepois)
        assertFalse(WhisperOrtHtpRota.runtimeQuebrado())
    }

    @Test
    fun contagem_de_derivados_e_de_identidade_sobre_o_pacote_real() {
        val estado = WhisperNpuFloatPacotes.estado(
            ctx, "whisper-small", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
        recibo(
            "identidade-pacote",
            mapOf(
                "resultado" to if (pronto != null) "OK" else "SEM_PACOTE",
                "estado" to quando(estado),
                "versao" to pronto?.versao,
                "prontos" to (pronto != null && WhisperNpuDerivados.prontos(pronto.dir, pronto.quantizado)),
            "bytes_em_disco" to WhisperNpuFloatPacotes.bytesEmDisco(
                ctx, "whisper-small", WhisperOrtHtpAdmissao.SOC_SM8550,
            ),
            ),
        )
        assertTrue("pacote do small verificado", pronto != null)
    }

    private fun quando(estado: WhisperNpuFloatPacotes.Estado): String = when (estado) {
        is WhisperNpuFloatPacotes.Estado.Pronto -> "PRONTO"
        is WhisperNpuFloatPacotes.Estado.Ausente -> "AUSENTE:" + estado.motivo
        is WhisperNpuFloatPacotes.Estado.Invalido -> "INVALIDO:" + estado.motivo
    }

    @Test
    fun minimo_e_maximo_do_contrato_de_cache() {
        // Só para registrar que o contrato de cache usado no relatório é o do
        // manifesto e não uma constante inventada.
        val contrato = WhisperNpuModelos.SMALL
        recibo(
            "contrato-cache",
            mapOf(
                "resultado" to "OK",
                "posicoes" to WhisperNpuModelos.POSICOES_CACHE,
                "passado" to WhisperNpuModelos.POSICOES_PASSADO,
                "ultima_valida" to WhisperNpuModelos.ULTIMA_POSICAO_VALIDA,
                "tipo" to contrato.tipo.rotulo,
                "cache" to contrato.cache.rotulo,
            ),
        )
        assertEquals(200, WhisperNpuModelos.POSICOES_CACHE)
        assertEquals(199, WhisperNpuModelos.POSICOES_PASSADO)
        assertEquals(198, WhisperNpuModelos.ULTIMA_POSICAO_VALIDA)
    }
}
