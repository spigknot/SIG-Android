package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-4B §3 — vacina do ponto de aceite dos remotos: em produção o cliente
 * HTTP/WebSocket é INERTE (devolve o builder intacto, sem interceptador e sem
 * estado); só o arquivo da variante de aceite redireciona os provedores para
 * o servidor simulado do `androidTest`. O teste também guarda o uso de
 * `MockWebServer` apenas no `androidTest`.
 */
class Int4BRemotosPolicyTest {
    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun fonte(rel: String) = File(root(), rel).readText()

    private fun fonteSrc(rel: String) = File(root().parentFile, rel).readText()

    private fun gradle(): File {
        val candidates = listOf(File("build.gradle"), File("app/build.gradle"))
        return candidates.first { it.isFile }
    }

    @Test
    fun pontoDeAceiteProdutorioEhInerteESemInterceptador() {
        val prod = fonte("loader-default/br/gov/sp/pcsp/launcher/AcceptanceSeams.kt")
        assertTrue(
            "produção devolve o builder intacto",
            prod.contains("fun httpClient(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder"),
        )
        assertFalse("produção não pode adicionar interceptador", prod.contains("addInterceptor"))
        assertFalse("produção não pode ler remote_base", prod.contains("remote_base"))
    }

    @Test
    fun varianteDeAceiteRedirecionaSoComChaveDeCenario() {
        val aceite = fonte("loader-acceptance/br/gov/sp/pcsp/launcher/AcceptanceSeams.kt")
        assertTrue("aceite lê a chave remote_base", aceite.contains("remote_base"))
        assertTrue("aceite adiciona o interceptador", aceite.contains("addInterceptor"))
        assertTrue(
            "aceite inclui os hosts dos provedores e o servidor próprio",
            listOf("api.x.ai", "api.deepgram.com", "generativelanguage.googleapis.com", "servidor")
                .all { aceite.contains(it) },
        )
        assertTrue(
            "sem remote_base o aceite devolve o builder sem interceptador",
            aceite.contains("if (base.isEmpty()) return builder"),
        )
    }

    @Test
    fun remoteSttUsaOPontoDeAceiteEMockWebServerSoNoAndroidTest() {
        val remote = fonte("java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")
        assertTrue(
            "o client do fluxo remoto passa pelo ponto de aceite",
            remote.contains("AcceptanceSeams.httpClient("),
        )
        val build = gradle().readText()
        assertTrue(
            "MockWebServer fica no androidTest",
            Regex("""androidTestImplementation\("com\.squareup\.okhttp3:mockwebserver:4\.10\.0"\)""")
                .containsMatchIn(build),
        )
        assertTrue("não declara MockWebServer como implementation", !build.contains("implementation(\"com.squareup.okhttp3:mockwebserver"))
    }

    @Test
    fun aceiteUsaChavesFicticiasEQuatroProvedores() {
        val teste = fonteSrc("androidTest/java/br/gov/sp/pcsp/launcher/Int4bRemotosAceiteTest.kt")
        for (marca in listOf(
            "\"xai-\" + \"a\".repeat(80)",
            "\"a\".repeat(40)",
            "\"AIza\" + \"a\".repeat(35)",
            "GROK", "DEEPGRAM", "GEMINI", "SERVIDOR", "MockWebServer",
        )) {
            assertTrue("teste de remotos precisa conter $marca", teste.contains(marca))
        }
    }
}
