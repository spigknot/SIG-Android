package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-9 §3 — o aviso de precisão do Tiny aparece no detalhe do Tiny e em
 * Configurações junto do seletor onde o Tiny foi escolhido, em qualquer rota;
 * só nele, e é só aviso (não bloqueia, não troca modelo/rota, não abre diálogo).
 */
class Int9AvisoTinyTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun fonte(nome: String): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$nome").readText(Charsets.UTF_8)

    private fun layout(nome: String): String =
        File(mainSrc, "res/layout/$nome").readText(Charsets.UTF_8)

    private fun trecho(texto: String, ini: String, fim: String, aPartirDe: Int = 0): String {
        val i = texto.indexOf(ini, aPartirDe)
        assertTrue("trecho inicial não encontrado: $ini", i >= 0)
        val j = texto.indexOf(fim, i + ini.length)
        assertTrue("trecho final não encontrado: $fim", j > i)
        return texto.substring(i, j)
    }

    private val avisoTiny =
        "Menor precisão: pode errar várias palavras. Para textos importantes, prefira um modelo maior."

    @Test
    fun avisoDoTinyTemTextoExatoEmConstantePura() {
        val catalogo = fonte("WhisperLocalCatalog.kt")
        assertTrue(
            "o texto exato do aviso tem de morar no seam puro WhisperTinyPrecisionWarning",
            catalogo.contains("object WhisperTinyPrecisionWarning") && catalogo.contains(avisoTiny),
        )
    }

    @Test
    fun detalheUsaOSeamNovoDeAvisoVermelho() {
        val tela = fonte("WhisperLocalModelActivity.kt")
        assertTrue(
            "a tela de detalhe tem de usar o aviso vermelho do seam novo (INT-11)",
            tela.contains("R.id.whisper_detail_precision_warning") &&
                tela.contains("WhisperModelWarnings.detailHeader("),
        )
        val xml = layout("activity_whisper_local_model.xml")
        assertTrue(
            "o layout do detalhe tem o TextView do aviso",
            xml.contains("@+id/whisper_detail_precision_warning"),
        )
        assertTrue("o layout do detalhe rola quando o aviso cresce", xml.contains("<ScrollView"))
        val bloco = trecho(xml, "@+id/whisper_detail_precision_warning", "/>")
        assertTrue("largura acompanha a tela", bloco.contains("android:layout_width=\"match_parent\""))
        assertTrue("altura cresce com o texto", bloco.contains("android:layout_height=\"wrap_content\""))
        assertFalse("o aviso não pode cortar o texto", bloco.contains("maxLines") || bloco.contains("ellipsize"))
    }

    @Test
    fun configuracoesTemOAvisoJuntoDosDoisSeletores() {
        val tela = fonte("ModelSettingsActivity.kt")
        assertTrue(
            "Configurações tem de usar o aviso do seam nos dois seletores",
            tela.contains("R.id.stt_rest_tiny_precision") &&
                tela.contains("R.id.stt_stream_tiny_precision") &&
                tela.contains("WhisperTinyPrecisionWarning.TEXT") &&
                tela.contains("WhisperTinyPrecisionWarning.appliesTo("),
        )
        val xml = layout("activity_model_settings.xml")
        assertTrue(
            "o layout de Configurações tem o aviso dos dois seletores",
            xml.contains("@+id/stt_rest_tiny_precision") && xml.contains("@+id/stt_stream_tiny_precision"),
        )
        for (id in listOf("@+id/stt_rest_tiny_precision", "@+id/stt_stream_tiny_precision")) {
            val bloco = trecho(xml, id, "/>")
            assertTrue("$id: largura acompanha a tela", bloco.contains("android:layout_width=\"match_parent\""))
            assertTrue("$id: altura cresce com o texto", bloco.contains("android:layout_height=\"wrap_content\""))
            assertFalse("$id: não corta o texto", bloco.contains("maxLines") || bloco.contains("ellipsize"))
        }
    }

    @Test
    fun avisoDoTinyEDecisaoDeVisibilidadeSemBloqueioNemDialogo() {
        val tela = fonte("ModelSettingsActivity.kt")
        val bloco = trecho(
            tela,
            "private fun applyTinyPrecisionWarning(",
            "private fun applyWhisperDisplay(",
        )
        assertTrue("usa a regra pura", bloco.contains("WhisperTinyPrecisionWarning.appliesTo(model)"))
        assertTrue("texto do seam", bloco.contains("WhisperTinyPrecisionWarning.TEXT"))
        assertTrue("só alterna a visibilidade", bloco.contains("warning.visibility"))
        for (proibido in listOf(
            "AlertDialog", "LocalAsrSettings", "selectWhisperRoute", "setRestId", "setStreamId",
            "isEnabled", "setSelection", "setOnClickListener", "Toast", "finish()", "startActivity",
        )) {
            assertFalse("aviso não pode conter '$proibido':\n$bloco", bloco.contains(proibido))
        }
        val detalhe = fonte("WhisperLocalModelActivity.kt")
        val blocoDetalhe = trecho(
            detalhe,
            "private fun applyModelWarning(",
            "override fun onStart()",
        )
        assertTrue(
            "o aviso do detalhe usa a regra pura do seam novo",
            blocoDetalhe.contains("WhisperModelWarnings.detailHeader("),
        )
        for (proibido in listOf(
            "AlertDialog", "LocalAsrSettings", "selectWhisperRoute", "isEnabled", "Toast", "startActivity",
        )) {
            assertFalse(
                "aviso do detalhe não pode conter '$proibido':\n$blocoDetalhe",
                blocoDetalhe.contains(proibido),
            )
        }
    }

    @Test
    fun avisoSoDoTinyEmQualquerIdDeCatalogo() {
        assertEquals(avisoTiny, WhisperTinyPrecisionWarning.TEXT)
        for (modelo in WhisperLocalModel.entries) {
            val esperado = modelo == WhisperLocalModel.TINY
            assertEquals("modelo $modelo", esperado, WhisperTinyPrecisionWarning.appliesTo(modelo))
            assertEquals(
                "id offline $modelo",
                esperado,
                WhisperTinyPrecisionWarning.appliesToCatalogId(modelo.offlineId),
            )
            assertEquals(
                "id stream $modelo",
                esperado,
                WhisperTinyPrecisionWarning.appliesToCatalogId(modelo.streamId),
            )
        }
        assertFalse(WhisperTinyPrecisionWarning.appliesTo(null))
        assertFalse(WhisperTinyPrecisionWarning.appliesToCatalogId(null))
        assertFalse(WhisperTinyPrecisionWarning.appliesToCatalogId("Deepgram Nova 3"))
        assertFalse(WhisperTinyPrecisionWarning.appliesToCatalogId("local.qualcomm-cpu"))
        assertTrue(WhisperTinyPrecisionWarning.appliesToCatalogId(WhisperLocalIds.TINY))
        assertTrue(WhisperTinyPrecisionWarning.appliesToCatalogId(WhisperLocalIds.TINY_STREAM))
    }

    @Test
    fun avisoNoSeletorVemAntesDaEscolhaDeRotaEIndependeDela() {
        val tela = fonte("ModelSettingsActivity.kt")
        val bloco = trecho(tela, "private fun applyWhisperDisplay(", "private fun updateEmulatedOption(")
        val iAviso = bloco.indexOf("applyTinyPrecisionWarning(precisionWarning, model)")
        val iRota = bloco.indexOf("WhisperSelectorPolicy.choice(")
        assertTrue("applyWhisperDisplay chama o aviso", iAviso >= 0)
        assertTrue("a escolha de rota vem depois do aviso", iRota > iAviso)
        val janela = bloco.substring(0, iRota)
        assertTrue("a rota não decide o aviso", !janela.contains("RouteChoice"))
        val detalhe = fonte("WhisperLocalModelActivity.kt")
        assertTrue(
            "o detalhe aplica o aviso ao abrir, sem consultar rota",
            detalhe.contains("applyModelWarning(found)"),
        )
    }
}
