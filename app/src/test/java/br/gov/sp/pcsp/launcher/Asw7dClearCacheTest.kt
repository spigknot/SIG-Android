package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7D §4.5 — o núcleo puro do "Limpar cache" (`AppCacheManager.clearAllIn`)
 * remove o WAV incremental de `whisper_sessoes/` criado pelo modo "Streaming
 * emulado" e a pasta da sessão; o cenário de lab usa o `clearAll` real.
 */
class Asw7dClearCacheTest {

    @Test
    fun clearAllRemoveWavDaSessaoEPasta() {
        val cache = Files.createTempDirectory("asw7d-cache-").toFile()
        val sessao = WhisperSessionAudio.open(cache, "asw7d-sessao")
        val pcm = ByteArray(16_000) { i -> if (i % 2 == 0) 1.toByte() else 0.toByte() }
        sessao.writePcm16(pcm)
        sessao.close()
        val wav = sessao.file
        val dir = sessao.directory
        assertTrue("WAV criado", wav.isFile && wav.length() > WhisperSessionAudio.HEADER_BYTES)
        assertTrue("pasta whisper_sessoes", File(cache, WhisperSessionAudio.ROOT_DIR_NAME).isDirectory)
        val removidos = AppCacheManager.clearAllIn(cache)
        assertTrue("bytes removidos", removidos >= wav.length())
        assertFalse("WAV removido", wav.exists())
        assertFalse("pasta da sessão removida", dir.exists())
        assertEquals(0L, AppCacheManager.clearAllIn(cache))
    }
}
