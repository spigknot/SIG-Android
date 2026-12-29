package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * INT-27 §2.1 — a memória de falhas publicada usava a chave de QUATRO campos com
 * o SHA-256 inteiro (`modelo|SoC|vversao|sha64`). A INT-26 passou a gravar a
 * variante no quinto campo e só reconhecia a forma abreviada de 12 dígitos; ao
 * atualizar no SM8550, uma NPU já desligada voltava a ser tentada.
 *
 * Precedência: chave nova (5 campos) > chave de 4 campos com SHA inteiro
 * idêntico (inclusive quando ela vale zero) > chave abreviada de 12 dígitos.
 * Nunca soma contagens nem cruza modelo, SoC, versão, variante ou SHA.
 */
class WhisperOrtHtpAdmissaoMigracaoIntegralTest {

    private val s8550 = WhisperOrtHtpAdmissao.SOC_SM8550

    private fun shaDe(modelo: String, versao: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("$modelo|SM8550|v$versao".toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun atual(modelo: String, versao: String, sha: String): String =
        requireNotNull(WhisperNpuSnapshot.IdentidadeArtefato.de(modelo, versao, sha, s8550)).chave

    private fun legadoIntegral(modelo: String, versao: String, sha: String): String =
        "$modelo|SM8550|v$versao|$sha"

    private fun legadoAbreviado(modelo: String, versao: String, sha: String): String =
        "$modelo|SM8550|v$versao|${sha.take(12)}"

    @Test
    fun `chave de quatro campos com SHA inteiro migra nos quatro modelos no SM8550`() {
        val casos = listOf(
            "whisper-tiny" to "1",
            "whisper-base" to "1",
            "whisper-small" to "1",
            "whisper-large-v3-turbo" to "3",
        )
        for ((modelo, versao) in casos) {
            val sha = shaDe(modelo, versao)
            val nova = atual(modelo, versao, sha)
            val antiga = legadoIntegral(modelo, versao, sha)
            val memoria = WhisperOrtHtpAdmissao.migrarMemoria(mapOf(antiga to 3), nova)
            assertEquals("$modelo: contagem integral migra", 3, memoria.falhas)
            assertEquals("$modelo: memoria aponta a chave nova", nova, memoria.versao)
            assertEquals(
                "$modelo: disjuntor preservado",
                true,
                WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memoria, nova),
            )
        }
    }

    @Test
    fun `chave integral prevalece sobre a abreviada inclusive quando vale zero`() {
        val sha = shaDe("whisper-small", "1")
        val nova = atual("whisper-small", "1", sha)
        val integral = legadoIntegral("whisper-small", "1", sha)
        val abreviada = legadoAbreviado("whisper-small", "1", sha)

        val zerada = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(integral to 0, abreviada to 3),
            nova,
        )
        assertEquals("integral zerada vence a abreviada", 0, zerada.falhas)
        assertFalse(WhisperOrtHtpAdmissao.bloqueadoPorFalhas(zerada, nova))

        val dois = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(integral to 2, abreviada to 3),
            nova,
        )
        assertEquals("integral prevalece sem somar", 2, dois.falhas)
        assertFalse(WhisperOrtHtpAdmissao.bloqueadoPorFalhas(dois, nova))
    }

    @Test
    fun `chave nova prevalece sobre integral e abreviada`() {
        val sha = shaDe("whisper-base", "1")
        val nova = atual("whisper-base", "1", sha)
        val integral = legadoIntegral("whisper-base", "1", sha)
        val abreviada = legadoAbreviado("whisper-base", "1", sha)

        val memoria = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(nova to 1, integral to 3, abreviada to 2),
            nova,
        )
        assertEquals("a chave nova manda", 1, memoria.falhas)
        assertFalse(WhisperOrtHtpAdmissao.bloqueadoPorFalhas(memoria, nova))

        val zerada = WhisperOrtHtpAdmissao.migrarMemoria(
            mapOf(nova to 0, integral to 3, abreviada to 3),
            nova,
        )
        assertEquals("nova zerada nao ressuscita", 0, zerada.falhas)
    }

    @Test
    fun `nao mistura modelo SoC versao variante nem SHA`() {
        val sha = shaDe("whisper-small", "1")
        val nova = atual("whisper-small", "1", sha)
        val outroSha = shaDe("whisper-small", "2")
        val valores = mapOf(
            legadoIntegral("whisper-tiny", "1", sha) to 3,
            legadoIntegral("whisper-small", "2", sha) to 3,
            legadoIntegral("whisper-small", "1", outroSha) to 3,
            "whisper-small|SM8850|v1|$sha" to 3,
            "whisper-small|SM8550|v1|w8a16-small-2g|$sha" to 3,
            "whisper-small|SM8550|v1|outra-variante|$sha" to 3,
        )
        for ((chave, contagem) in valores) {
            val memoria = WhisperOrtHtpAdmissao.migrarMemoria(mapOf(chave to contagem), nova)
            assertEquals("nao cruza identidade: $chave", 0, memoria.falhas)
        }
    }

    @Test
    fun `turbo v2 e v3 mantem memorias separadas`() {
        val shav2 = shaDe("whisper-large-v3-turbo", "2")
        val shav3 = shaDe("whisper-large-v3-turbo", "3")
        val novav2 = atual("whisper-large-v3-turbo", "2", shav2)
        val novav3 = atual("whisper-large-v3-turbo", "3", shav3)
        val valores = mapOf(
            legadoIntegral("whisper-large-v3-turbo", "2", shav2) to 2,
            legadoAbreviado("whisper-large-v3-turbo", "3", shav3) to 3,
        )

        val v2 = WhisperOrtHtpAdmissao.migrarMemoria(valores, novav2)
        assertEquals("v2 migra sua chave integral", 2, v2.falhas)
        assertFalse(WhisperOrtHtpAdmissao.bloqueadoPorFalhas(v2, novav2))

        val v3 = WhisperOrtHtpAdmissao.migrarMemoria(valores, novav3)
        assertEquals("v3 migra apenas a abreviada propria", 3, v3.falhas)
        assertEquals(novav3, v3.versao)
        assertEquals(
            "v2 nao contamina v3",
            0,
            WhisperOrtHtpAdmissao.migrarMemoria(
                mapOf(legadoIntegral("whisper-large-v3-turbo", "2", shav2) to 3),
                novav3,
            ).falhas,
        )
    }
}
