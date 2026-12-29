package br.gov.sp.pcsp.launcher

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R131/T04 — PROVISÃO dos insumos do modelo no sandbox do LABORATÓRIO.
 *
 * Separada dos pares de propósito: a ordem proíbe gastar uma sessão de
 * transcrição quando falta insumo. Esta célula só instala e comprova estado, e
 * grava o recibo do que ficou pronto.
 *
 * Modelo vem do argumento de instrumentação (`-e modelo whisper-tiny|whisper-base|whisper-small`),
 * para que o MESMO APK sirva às três células sem rebuild.
 *
 * Nada aqui baixa de fonte extra: o ORT usa o resolvedor do app e a NPU usa o
 * instalador por modelo do produto.
 */
class WhisperNpuR131ProvisaoTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val modelo: String
        get() = InstrumentationRegistry.getArguments().getString("modelo")
            ?: error("argumento -e modelo ausente")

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
        File(ctx.filesDir, "r131-provisao.jsonl").appendText(linha)
    }

    @Test
    fun prepara_o_pacote_ort_e_o_pacote_npu_do_modelo() {
        val m = modelo
        val conjunto = WhisperOrtModelCatalog.conjuntoPara(m)
        val raizOrt = WhisperOrtPackageFlow.raiz(ctx)

        // 1. ORT: o pacote do PRÓPRIO modelo (nunca o turbo por omissão).
        val staging = File(ctx.filesDir, "r131-ort-${m.replace('-', '_')}")
        staging.deleteRecursively()
        val baixado = WhisperOrtModelDownload.baixarDoModelo(m, staging)
        val motivoOrt = (baixado as? WhisperOrtModelDownload.Resultado.Falhou)?.motivo
        recibo("ort-download", mapOf(
            "modelo" to m,
            "resultado" to if (motivoOrt == null) "OK" else "FALHOU",
            "motivo" to motivoOrt,
            "bytes_no_staging" to staging.walkTopDown().filter { it.isFile }.sumOf { it.length() },
        ))
        assertNotNull("download ORT do $m falhou: $motivoOrt", motivoOrt ?: Any())

        val instalado = WhisperOrtPackageInstaller.install(
            staging, raizOrt, WhisperOrtModelCatalog.identity(m), conjunto,
        )
        val validado = (instalado as? WhisperOrtPackageInstaller.Outcome.Ready)?.validated
        recibo("ort-install", mapOf(
            "modelo" to m,
            "resultado" to if (validado != null) "OK" else "RECUSADO",
            "detalhe" to instalado.toString(),
            "versao" to validado?.versionKey,
            "arquivos" to (validado?.files?.size ?: 0),
        ))
        assertNotNull("instalador ORT recusou o $m: $instalado", validado)
        staging.deleteRecursively()

        // Ativar a versão do modelo (o produto troca de modelo por `active`).
        whisperActivarOrt(raizOrt, m)

        // 2. NPU: instalador por modelo do PRODUTO (download real + SHA + staging
        //    + derivados i16 no small + promoção). É o mesmo caminho do BAIXAR.
        val antes = WhisperNpuFloatPacotes.estado(ctx, m, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550)
        val npu = WhisperNpuFloatInstalador.instalar(ctx, m)
        WhisperNpuFloatPacotes.esquecer(m)
        val depois = WhisperNpuFloatPacotes.estado(ctx, m, socModelo = WhisperOrtHtpAdmissao.SOC_SM8550)
        recibo("npu-install", mapOf(
            "modelo" to m,
            "antes" to antes.toString(),
            "resultado" to npu.fold({ "OK" }, { "FALHOU" }),
            "detalhe" to npu.fold({ "-" }, { "${it.javaClass.simpleName}: ${it.message}" }),
            "depois" to depois.toString(),
            "pronto" to (depois is WhisperNpuFloatPacotes.Estado.Pronto),
        ))
        assertTrue(
            "pacote NPU do $m nao ficou Pronto: $depois " +
                "(instalador: ${npu.exceptionOrNull()?.message})",
            depois is WhisperNpuFloatPacotes.Estado.Pronto,
        )

        // 3. Estado final, para a célula de pares conferir antes de gastar sessão.
        val ortFinal = WhisperOrtPackageFlow.estado(ctx, m)
        val nm = WhisperNpuModelos.contratoDe(m)
        recibo("estado-final", mapOf(
            "modelo" to m,
            "ort" to ortFinal.toString(),
            "npu" to depois.toString(),
            "mel" to nm?.melBins,
            "tipo" to nm?.tipo?.name,
            "rotas" to nm?.rotas?.joinToString(","),
        ))
        assertTrue("estado ORT do $m nao esta Pronto: $ortFinal", ortFinal is WhisperOrtPackageFlow.Estado.Pronto)
    }

    /** Publica `active` para a versão do modelo (o mesmo que a tela faz ao ativar). */
    private fun whisperActivarOrt(raiz: File, m: String) {
        val r = runCatching {
            WhisperOrtPackageInstaller.ativar(
                raiz, WhisperOrtModelCatalog.identity(m), WhisperOrtModelCatalog.conjuntoPara(m),
            )
        }
        recibo("ort-ativar", mapOf("modelo" to m, "resultado" to r.fold({ it.toString() }, { "ERRO: ${it.message}" })))
    }
}
