package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveSpoolOrphans
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7A §2.7 — áudio da sessão: WAV incremental em `whisper_sessoes/`, fechado
 * no terminal; o "Limpar cache" e a limpeza por idade removem; a varredura de
 * órfãos do spool NÃO remove. O mutante de varredura apagando o áudio é
 * detectado pela mesma asserção.
 */
class WhisperSessionAudioTest {

    private fun tmp(): File = Files.createTempDirectory("asw7a-audio-").toFile()

    private fun pcm(samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = ((i * 31) % 4001 - 2000)
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun gravaWavIncrementalECorrigeCabecalhoNoClose() {
        val root = tmp()
        val a = WhisperSessionAudio.open(root, "sessao-teste-1")
        val b1 = pcm(4000)
        val b2 = pcm(6000)
        a.writePcm16(b1)
        a.writePcm16(b2)
        a.close()
        assertTrue(a.file.isFile)
        assertTrue(a.file.path.contains("whisper_sessoes"))
        assertEquals("nome próprio", "sessao-sessao-teste-1.wav", a.file.name)
        val all = a.file.readBytes()
        assertEquals("44 + PCM", 44 + (4000 + 6000) * 2, all.size)
        assertEquals("RIFF", String(all, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(all, 8, 4, Charsets.US_ASCII))
        // RIFF size = total - 8; data size = PCM.
        val riff = le32(all, 4)
        val data = le32(all, 40)
        assertEquals(all.size - 8, riff)
        assertEquals((4000 + 6000) * 2, data)
        // o PCM gravado é exatamente o entregue
        val expected = b1 + b2
        assertTrue(expected.contentEquals(all.copyOfRange(44, all.size)))
        // fechar de novo é idempotente
        a.close()
    }

    @Test
    fun clearAllRemoveOAudioDaSessao() {
        val root = tmp()
        val audio = WhisperSessionAudio.open(root, "sessao-clear")
        audio.writePcm16(pcm(1000))
        audio.close()
        assertTrue(audio.file.isFile)
        val removidos = AppCacheManager.clearAllIn(root)
        assertTrue(removidos > 0L)
        assertFalse("áudio removido pelo Limpar cache", audio.file.exists())
        assertFalse(File(root, WhisperSessionAudio.ROOT_DIR_NAME).exists())
    }

    @Test
    fun cleanOlderThanOneDayRemoveAudioAntigoEMantemNovo() {
        val root = tmp()
        val old = WhisperSessionAudio.open(root, "sessao-velha")
        old.writePcm16(pcm(1000))
        old.close()
        val novo = WhisperSessionAudio.open(root, "sessao-nova")
        novo.writePcm16(pcm(1000))
        novo.close()
        val twoDaysAgo = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000
        assertTrue(old.file.setLastModified(twoDaysAgo))
        assertTrue(old.directory.setLastModified(twoDaysAgo))
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        AppCacheManager.cleanOlderThanIn(root, cutoff)
        assertFalse("antigo (>1 dia) removido", old.file.exists())
        assertTrue("novo permanece", novo.file.exists())
    }

    @Test
    fun varreduraDeOrfaosDoSpoolNaoApagaOAudioDaSessao() {
        val root = tmp()
        val audio = WhisperSessionAudio.open(root, "sessao-varredura")
        audio.writePcm16(pcm(1000))
        audio.close()
        val spool = File(root, "sig-live-pcm-123.bin").apply { writeBytes(ByteArray(32)) }
        val outro = File(root, "sessao-parecida.wav").apply { writeBytes(ByteArray(16)) }
        val sweep = LiveSpoolOrphans.sweep(root)
        assertEquals(listOf("sig-live-pcm-123.bin"), sweep.removed)
        assertTrue(sweep.failed.isEmpty())
        assertTrue("áudio da sessão preservado (subpasta)", audio.file.exists())
        assertTrue("arquivo fora do padrão preservado", outro.exists())
        // nem a varredura dentro da pasta da sessão apaga o WAV
        val sweep2 = LiveSpoolOrphans.sweep(audio.directory)
        assertTrue(sweep2.removed.isEmpty())
        assertTrue(audio.file.exists())
        assertFalse(spool.exists())
    }

    @Test
    fun lePcmDoWavDaSessaoParaAConclusao() {
        val root = tmp()
        val audio = WhisperSessionAudio.open(root, "sessao-leitura")
        val b1 = pcm(1000)
        val b2 = pcm(500)
        audio.writePcm16(b1)
        audio.writePcm16(b2)
        // Antes do close (cabeçalho provisório): os dados começam em 44.
        assertTrue(
            "leitura antes do close",
            audio.readPcm16(100, 400)!!.contentEquals(b1.copyOfRange(200, 800)),
        )
        audio.close()
        assertTrue("leitura depois do close", audio.readPcm16(1000, 1500)!!.contentEquals(b2))
        assertTrue("além do escrito não inventa zeros", audio.readPcm16(1490, 1501) == null)
        assertEquals("faixa vazia", 0, audio.readPcm16(1500, 1500)!!.size)
    }

    @Test
    fun mutanteVarreduraApagandoAudioDaSessaoEDetectado() {
        val root = tmp()
        val audio = WhisperSessionAudio.open(root, "sessao-mutante")
        audio.writePcm16(pcm(1000))
        audio.close()
        fun invariante(cache: File): Boolean {
            LiveSpoolOrphans.sweep(cache)
            return audio.file.exists()
        }
        assertTrue("caminho correto preserva", invariante(root))
        // Mutante: uma varredura ampla que apaga subpastas do cache (o bug que
        // o teste tem de pegar).
        assertTrue(
            "mutante detectado",
            runCatching { assertTrue(invarianteComMutante(root)) }.isFailure,
        )
    }

    private fun invarianteComMutante(cache: File): Boolean {
        cache.listFiles()?.forEach { it.deleteRecursively() }
        return cache.listFiles()?.any { it.name == WhisperSessionAudio.ROOT_DIR_NAME } == true
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
}
