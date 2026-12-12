package br.gov.sp.pcsp.launcher

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/** Contrato estrutural do recurso real: o título multilinha não divide pixels com Voltar. */
class LocalAsrLayoutTest {
    @Test fun headerGrowsWithFontAndReservesBackButtonWidth() {
        val file = File("src/main/res/layout/activity_local_asr_models.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val labels = doc.getElementsByTagName("TextView")
        val title = (0 until labels.length).map { labels.item(it) as Element }
            .single { it.getAttribute("android:id") == "@+id/models_title" }
        val header = title.parentNode as Element
        assertEquals("wrap_content", header.getAttribute("android:layout_height"))
        assertEquals("horizontal", header.getAttribute("android:orientation"))
        assertEquals("1", title.getAttribute("android:layout_weight"))
    }
}
