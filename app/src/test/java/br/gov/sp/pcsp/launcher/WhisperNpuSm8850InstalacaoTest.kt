package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-26 §4 — INSTALAÇÃO dos QUATRO ZIPs SM8850 **reais** pelo código do app,
 * em pasta temporária da JVM.
 *
 * Os ZIPs candidatos ficam em `E:\SIG-whisper-testes\INT26\pacotes` (fora do
 * repositório — não vão para o Git, nem para a evidência). Este teste roda onde
 * eles existem (PC da rodada; env `SIG_INT26_PACOTES` ou `-Dsig.int26.pacotes=`)
 * e é pulado no CI sem os pesos (`Assume`). O caminho é o mesmo da produção:
 * `WhisperNpuFloatInstalador.instalarEm` (tiny/base/small) e
 * `WhisperOrtNpuPacote.instalarEm` (turbo) — só trocam os diretórios e a origem
 * do ZIP (`zipLocal`), sem rede.
 */
class WhisperNpuSm8850InstalacaoTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun pastaPacotes(): File {
        val p = System.getenv("SIG_INT26_PACOTES")
            ?: System.getProperty("sig.int26.pacotes")
            ?: "E:\\SIG-whisper-testes\\INT26\\pacotes"
        return File(p)
    }

    /** INT-28 — o ZIP refeito do Small 2G fica na pasta da rodada (fora do Git). */
    private fun pastaPacotes28(): File {
        val p = System.getenv("SIG_INT28_PACOTES")
            ?: System.getProperty("sig.int28.pacotes")
            ?: "E:\\SIG-whisper-testes\\INT28\\pacotes"
        return File(p)
    }

    @Test
    fun `instala os quatro ZIPs reais SM8850 na pasta temporaria da JVM`() {
        val pasta = pastaPacotes()
        Assume.assumeTrue(
            "ZIPs candidatos ausentes em $pasta (teste real roda só onde eles existem; CI pula)",
            pasta.isDirectory,
        )
        val cache = temp.newFolder("cache")
        val noBackup = temp.newFolder("nobackup")
        val s8850 = WhisperOrtHtpAdmissao.SOC_SM8850

        // ---- tiny, base, small: instalador dos menores (FP16 / W8A16) --------
        val menores = listOf(
            Triple(WhisperNpuModelos.TINY, "sig-whisper-float-tiny-sm8850-v1.zip", "whisper-npu-float"),
            Triple(WhisperNpuModelos.BASE, "sig-whisper-float-base-sm8850-v1.zip", "whisper-npu-float"),
            Triple(WhisperNpuModelos.SMALL, "sig-whisper-w8a16-small-2g-sm8850-v1.zip", "whisper-npu-w8a16"),
        )
        for ((contrato, nomeZip, raizTipo) in menores) {
            val zip = if (contrato.id == WhisperNpuModelos.SMALL.id) {
                File(pastaPacotes28(), nomeZip)
            } else {
                File(pasta, nomeZip)
            }
            assertTrue("ZIP candidato presente: $zip", zip.isFile)
            val r = WhisperNpuFloatInstalador.instalarEm(
                cacheDir = cache,
                noBackupDir = noBackup,
                modelo = contrato.id,
                socModelo = s8850,
                zipLocal = zip,
            )
            assertTrue("instalacao ${contrato.id}: ${r.exceptionOrNull()}", r.isSuccess)
            val artefato = contrato.artefatoPara(s8850)!!
            val dir = File(noBackup, "$raizTipo/SM8850/${contrato.id}/${artefato.versao}")
            assertTrue("destino do ${contrato.id} existe: $dir", dir.isDirectory)
            val estado = WhisperNpuFloatPacotes.estadoEm(
                dir, contrato, { WhisperNpuFloatInstalador.sha256(it) }, s8850,
            )
            assertTrue("estado do ${contrato.id}: $estado", estado is WhisperNpuFloatPacotes.Estado.Pronto)
            estado as WhisperNpuFloatPacotes.Estado.Pronto
            for (a in artefato.arquivos) {
                assertTrue("arquivo do contrato ${a.nome} em $dir", File(dir, a.nome).isFile)
            }
            assertTrue("manifesto em $dir", File(dir, "manifest.json").isFile)
            // O MESMO diretório nunca é aceito como pacote de outro SoC.
            val outroSoc = WhisperNpuFloatPacotes.estadoEm(
                dir, contrato, { WhisperNpuFloatInstalador.sha256(it) }, WhisperOrtHtpAdmissao.SOC_SM8550,
            )
            assertTrue("${contrato.id} SM8850 recusado no SM8550: $outroSoc",
                outroSoc is WhisperNpuFloatPacotes.Estado.Invalido)
            if (contrato.tipo == WhisperNpuModelos.TipoPacote.W8A16) {
                // INT-28 — Small 2G com wrappers EPContext-only já em INT16: NÃO
                // há derivado `-i16` nem marcador `.i16.json`; o original é aberto.
                val quant = requireNotNull(estado.quant) { "small instalado sem PacoteQuant" }
                assertTrue("small 2G sem projetor", quant.cruzadasNoEncoder)
                assertEquals(24, quant.cruzadas.size)
                assertFalse(
                    "wrapper INT16 não gera derivado",
                    File(dir, WhisperNpuWrapperI16.nomeDerivado("encoder.onnx")).exists(),
                )
                assertFalse(File(dir, WhisperNpuWrapperI16.nomeDerivado("decoder.onnx")).exists())
                assertFalse(File(dir, WhisperNpuDerivados.MARCADOR).exists())
                assertFalse(WhisperNpuDerivados.necessarios(dir, quant))
                for (lic in listOf("LICENSE-APACHE-2.0.txt", "LICENSE-MIT.txt", "NOTICE.txt")) {
                    val f = File(dir, lic)
                    assertTrue("licença extraída $lic", f.isFile && f.length() > 0L)
                }
                assertTrue("marcador .installed", File(dir, ".installed").isFile)
            }
            // Os bytes do ZIP não ficam no cache depois do sucesso.
            assertTrue(cache.listFiles().orEmpty().none { it.name.endsWith(".zip") })
        }

        // ---- turbo: gerenciador próprio do v3 (ponta a ponta no SM8850) ----
        val zipTurbo = File(pasta, "sig-whisper-w8a16-sm8850-v3.zip")
        assertTrue("ZIP turbo presente", zipTurbo.isFile)
        val raizTurbo = File(noBackup, "whisper-npu/SM8850")
        val rTurbo = WhisperOrtNpuPacote.instalarEm(
            cacheDir = cache,
            raiz = raizTurbo,
            socModelo = s8850,
            zipLocal = zipTurbo,
            aoMarcarVerificado = { /* o teste não inicializa a rota global */ },
        )
        assertTrue("instalacao turbo: ${rTurbo.exceptionOrNull()}", rTurbo.isSuccess)
        val dirTurbo = File(raizTurbo, "3")
        val estadoTurbo = WhisperOrtNpuPacote.estadoEm(dirTurbo, s8850)
        assertTrue("turbo Pronto: $estadoTurbo", estadoTurbo is WhisperOrtNpuPacote.Estado.Pronto)
        estadoTurbo as WhisperOrtNpuPacote.Estado.Pronto
        assertEquals(s8850, estadoTurbo.manifesto.soc)
        assertEquals("81", estadoTurbo.manifesto.htpArch)
        assertTrue("turbo ponta a ponta (v3)", estadoTurbo.manifesto.pontaAPonta)
        assertEquals(6, estadoTurbo.manifesto.itens.size)
        // O mesmo pacote turbo NÃO é reconhecido pelo estado do SM8550.
        assertFalse(WhisperOrtNpuPacote.estadoEm(dirTurbo, WhisperOrtHtpAdmissao.SOC_SM8550)
            is WhisperOrtNpuPacote.Estado.Pronto)
        // Arquivos do pacote estão no destino esperado, sem sobras de staging.
        for (nome in WhisperOrtNpuPacote.ARQUIVOS) {
            assertTrue("turbo arquivo $nome", File(dirTurbo, nome).isFile)
        }
        assertTrue(raizTurbo.listFiles().orEmpty().none { it.name.startsWith(".staging") })
    }
}
