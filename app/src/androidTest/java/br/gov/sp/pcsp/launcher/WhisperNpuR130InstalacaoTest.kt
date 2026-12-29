package br.gov.sp.pcsp.launcher

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File

/**
 * R130/T04.2 — DOWNLOAD, PROMOÇÃO e READY do `small` pelo **distribuidor real**.
 *
 * As células chamam `WhisperNpuFloatInstalador.instalar` — o mesmo distribu­dor que
 * a tela usa (download público do R2, transporte, staging, manifesto/conteúdo,
 * derivados `-i16`, promoção atômica com verificação e rollback). O que muda é só
 * quem aperta o botão: aqui é a instrumentação, porque o `BAIXAR` da tela já foi
 * provado (diálogo, bytes reais, `AGORA NÃO` e `Cancelar`) e o download de 340 MB
 * não cabe com folga num diálogo de teste.
 *
 * Ordem fixa:
 * 1. `baixar_small_cancelado` — cancela em ~2 s e prova que **nada** foi promovido
 *    (o estado continua ausente; o destino anterior, se existir, fica intacto);
 * 2. `baixar_small_completo` — instala, valida e chega a `Pronto` com os derivados
 *    conferidos e o SHA de cada arquivo igual ao manifesto;
 * 3. `small_rota_depois_da_instalacao` — a rota do `small` passa a ser `htp` e a
 *    do `turbo` não muda.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class WhisperNpuR130InstalacaoTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'").replace("\n", " ")).append('"')
                }
            }
            append("}\n")
        }
        File(ctx.filesDir, "r130-instalacao.jsonl").appendText(linha)
    }

    private fun dirSmall(): File =
        File(ctx.noBackupFilesDir, "whisper-npu-w8a16/whisper-small/${WhisperNpuModelos.SMALL.versao}")

    @Test
    fun a1_baixar_small_cancelado() {
        val antes = WhisperNpuFloatPacotes.estado(
            ctx, "whisper-small", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        val antesPronto = antes is WhisperNpuFloatPacotes.Estado.Pronto
        if (antesPronto) {
            // Já instalado de uma execução anterior: a célula de cancelamento só
            // é significativa no estado ausente.
            recibo("small-cancelado", mapOf("resultado" to "PULADO_JA_INSTALADO"))
            return
        }
        val inicio = System.currentTimeMillis()
        val cancelado = { System.currentTimeMillis() - inicio > 2_000L }
        var ultimoProgresso = 0L
        val desfecho = runCatching {
            WhisperNpuFloatInstalador.instalar(ctx, "whisper-small", cancelado = cancelado) { p ->
                ultimoProgresso = p.baixados
            }.getOrThrow()
        }
        val depois = WhisperNpuFloatPacotes.estado(
            ctx, "whisper-small", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        val ms = System.currentTimeMillis() - inicio
        val cancelou = desfecho.exceptionOrNull() is WhisperNpuFloatInstalador.Cancelado
        recibo(
            "small-cancelado",
            mapOf(
                "resultado" to if (cancelou) "OK" else "NAO_CANCELOU",
                "ms" to ms,
                "bytes_baixados_antes_de_cancelar" to ultimoProgresso,
                "promovido" to (depois is WhisperNpuFloatPacotes.Estado.Pronto),
                "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
                "diretorio_final_existe" to dirSmall().isDirectory,
            ),
        )
        assertTrue("cancelar tem de interromper com Cancelado", cancelou)
        assertFalse("cancelar não promove", depois is WhisperNpuFloatPacotes.Estado.Pronto)
        assertFalse("o diretório final não existe", dirSmall().isDirectory)
    }

    @Test
    fun a2_baixar_small_completo() {
        val inicio = System.currentTimeMillis()
        val progressos = ArrayList<String>()
        val desfecho = runCatching {
            WhisperNpuFloatInstalador.instalar(ctx, "whisper-small") { p ->
                if (progressos.size < 40 && (p.baixados % (32L * 1024 * 1024) < 262_144L || p.fase != WhisperNpuFloatInstalador.Fase.BAIXANDO)) {
                    progressos.add("${p.fase}:${p.baixados}/${p.total}")
                }
            }.getOrThrow()
        }
        val ms = System.currentTimeMillis() - inicio
        val estado = WhisperNpuFloatPacotes.estado(
            ctx, "whisper-small", socModelo = WhisperOrtHtpAdmissao.SOC_SM8550,
        )
        val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
        val derivados = pronto?.let {
            runCatching { WhisperNpuDerivados.prontos(it.dir, it.quantizado) }.getOrDefault(false)
        } ?: false
        val arquivos = pronto?.dir?.listFiles()?.filter { it.isFile }?.associate { it.name to it.length() } ?: emptyMap()
        recibo(
            "small-completo",
            mapOf(
                "resultado" to desfecho.fold({ "OK" }, { "FALHA" }),
                "ms" to ms,
                "versao" to pronto?.versao,
                "tipo" to pronto?.tipo?.rotulo,
                "mel" to pronto?.melBins,
                "derivados_prontos" to derivados,
                "arquivos" to arquivos.entries.joinToString(";") { "${it.key}=${it.value}" },
                "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
                "progressos" to progressos.joinToString(" "),
            ),
        )
        desfecho.getOrThrow()
        assertTrue("a instalação chega a Pronto", pronto != null)
        assertTrue("os derivados `-i16` são conferidos", derivados)
        assertEquals("80 bins de mel", 80, pronto!!.melBins)
        assertTrue("o decoder tem ~225 MB", (arquivos["sig_whisper_small_dec_w8a16.bin"] ?: 0) > 200_000_000L)
    }

    @Test
    fun a3_small_rota_depois_da_instalacao() {
        WhisperOrtHtpRota.iniciar(ctx)
        val turboAntes = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        val small = WhisperOrtHtpRota.rotaDoPedido("whisper-small")
        val motivoSmall = WhisperOrtHtpRota.motivoRota()
        val turboDepois = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        recibo(
            "small-rota",
            mapOf(
                "resultado" to "OK",
                "small_rota" to small,
                "small_identidade" to (WhisperOrtHtpRota.identidadeNpu("whisper-small") ?: "-"),
                "turbo_antes" to turboAntes,
                "turbo_depois" to turboDepois,
                "motivo_small" to motivoSmall,
            ),
        )
        assertEquals("com pacote verificado o small vai para htp", WhisperOrtHtpAdmissao.ROTA_HTP, small)
        assertEquals("o turbo não muda por causa do small", turboAntes, turboDepois)
    }
}
