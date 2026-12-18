package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ASW5G §2.1 — limpeza do spool órfão do caminho ao vivo.
 *
 * Crash simulado: o `PcmSpoolFile` grava no cache e é abandonado sem `close()`;
 * a varredura da próxima inicialização remove só o padrão exclusivo do spool e
 * não toca em cache de outro tipo.
 */
class LiveSpoolOrphansTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun crashDeixaArquivoEProximaInicializacaoRemove() {
        val dir = temp.root
        // Crash simulado: o processo morreu e deixou o spool em disco (mesmo
        // prefixo/sufixo do `PcmSpoolFile`, sem handle aberto).
        val arquivo = File.createTempFile(LiveSpoolOrphans.PREFIX, LiveSpoolOrphans.SUFFIX, dir)
        arquivo.writeBytes(ByteArray(640))
        assertTrue(LiveSpoolOrphans.isSpoolName(arquivo.name))
        assertTrue("arquivo do spool deve existir após o crash simulado", arquivo.exists())

        // Próxima inicialização: a varredura apaga o órfão.
        val r = LiveSpoolOrphans.sweep(dir)
        assertEquals(listOf(arquivo.name), r.removed)
        assertTrue(r.failed.isEmpty())
        assertFalse("órfão removido", arquivo.exists())

        // Segunda inicialização: idempotente, nada a remover.
        val r2 = LiveSpoolOrphans.sweep(dir)
        assertEquals(emptyList<String>(), r2.removed)
        assertEquals(emptyList<String>(), r2.failed)
    }

    @Test
    fun cacheDeOutroTipoNaoEhTocado() {
        val dir = temp.root
        val spoolFile = File.createTempFile(LiveSpoolOrphans.PREFIX, LiveSpoolOrphans.SUFFIX, dir)
        spoolFile.writeBytes(ByteArray(640))
        val outros = listOf(
            File(dir, "ocorrencia-123456.wav"),
            File(dir, "modelo.ggml"),
            File(dir, "cache.bin"),
            File(dir, "sig-live-pcm-.bin"),
            File(dir, "sig-live-pcm-abc.bin"),
            File(dir, "sig-live-pcm-123.bin.tmp"),
            File(dir, "outro-sig-live-pcm-123.bin"),
        )
        for (f in outros) f.writeBytes(byteArrayOf(1, 2, 3))
        val subdir = File(dir, "sig-live-pcm-123.bin").apply { mkdirs() }
        val aninhado = File(subdir, "sig-live-pcm-456.bin").apply { writeBytes(byteArrayOf(4)) }

        val r = LiveSpoolOrphans.sweep(dir)
        assertEquals(listOf(spoolFile.name), r.removed)
        assertTrue(r.failed.isEmpty())
        assertFalse(spoolFile.exists())
        for (f in outros) assertTrue("não pode apagar ${f.name}", f.exists())
        assertTrue("diretório com nome de spool não é apagado", subdir.isDirectory)
        assertTrue("arquivo aninhado não pertence ao cache raiz", aninhado.isFile)
    }

    @Test
    fun fechoNormalNaoDeixaArquivoParaAVarredura() {
        val dir = temp.root
        val spool = PcmSpoolFile(capacityBytes = 100_000L, directory = dir)
        spool.append(0, ByteArray(640))
        File(dir, "sig-live-pcm-999.bin").writeBytes(byteArrayOf(1))
        val r = LiveSpoolOrphans.sweep(dir)
        assertEquals(1, r.removed.size)
        spool.close()
        assertEquals(emptyList<String>(), LiveSpoolOrphans.sweep(dir).removed)
    }

    @Test
    fun diretorioAusenteOuInexistenteNaoLanca() {
        assertEquals(emptyList<String>(), LiveSpoolOrphans.sweep(null).removed)
        val inexistente = File(temp.root, "nao-existe")
        assertEquals(emptyList<String>(), LiveSpoolOrphans.sweep(inexistente).removed)
    }
}
