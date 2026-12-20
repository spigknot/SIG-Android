package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ASW6B3 §2.2 — VACINA do achado T01 (ASW6B2): o APK de laboratório (flavor
 * `whisperlab`) precisa declarar o `WhisperLabFixtureProvider` com a authority
 * `br.gov.sp.pcsp.whisperlab.fixtures` e `exported=false` no manifesto que vai
 * para o APK.
 *
 * Lê o manifesto FUNDIDO de `whisperlabDebug` (gerado antes de
 * `testWhisperlabDebugUnitTest`) e falha se o provider sumir ou se mudar
 * authority/exported. Também garante que o flavor é o único lugar: o manifesto
 * `main` (produção) não pode declarar essa authority.
 */
class WhisperLabFixtureManifestTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val authority = "br.gov.sp.pcsp.whisperlab.fixtures"
    private val providerClass = "br.gov.sp.pcsp.launcher.WhisperLabFixtureProvider"

    private fun firstExisting(candidates: List<String>): File? =
        candidates.map(::File).firstOrNull { it.isFile }

    private fun mergedManifest(): File =
        firstExisting(
            listOf(
                "build/intermediates/merged_manifest/whisperlabDebug/processWhisperlabDebugMainManifest/AndroidManifest.xml",
                "app/build/intermediates/merged_manifest/whisperlabDebug/processWhisperlabDebugMainManifest/AndroidManifest.xml",
                "build/intermediates/merged_manifests/whisperlabDebug/processWhisperlabDebugManifest/AndroidManifest.xml",
                "app/build/intermediates/merged_manifests/whisperlabDebug/processWhisperlabDebugManifest/AndroidManifest.xml",
                "build/intermediates/packaged_manifests/whisperlabDebug/processWhisperlabDebugManifestForPackage/AndroidManifest.xml",
                "app/build/intermediates/packaged_manifests/whisperlabDebug/processWhisperlabDebugManifestForPackage/AndroidManifest.xml",
            )
        ) ?: error(
            "manifesto fundido de whisperlabDebug não encontrado a partir de ${File(".").absolutePath}; " +
                "rode :app:testWhisperlabDebugUnitTest com -PwhisperLab=true"
        )

    private fun providers(file: File): List<Element> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("provider")
        val out = ArrayList<Element>()
        for (i in 0 until nodes.length) out.add(nodes.item(i) as Element)
        return out
    }

    private fun belongsToFixtureProvider(el: Element): Boolean {
        val authorities = el.getAttributeNS(androidNs, "authorities")
            .split(';').map { it.trim() }.filter { it.isNotEmpty() }
        return authority in authorities || el.getAttributeNS(androidNs, "name") == providerClass
    }

    @Test
    fun manifestoFundidoDoLabDeclaraProviderDeFixturesComExportedFalse() {
        val manifest = mergedManifest()
        val match = providers(manifest).firstOrNull(::belongsToFixtureProvider)
        assertNotNull(
            "manifesto fundido de whisperlabDebug não declara o provider de fixtures " +
                "($providerClass / $authority); arquivo: ${manifest.absolutePath}",
            match
        )

        val el = match!!
        val name = el.getAttributeNS(androidNs, "name")
        val authorities = el.getAttributeNS(androidNs, "authorities")
            .split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val exported = el.getAttributeNS(androidNs, "exported")
        val grantUri = el.getAttributeNS(androidNs, "grantUriPermissions")

        assertTrue(
            "provider de fixtures com nome inesperado: $name (esperado $providerClass)",
            name == providerClass
        )
        assertTrue(
            "authority de fixtures ausente no provider: '$authorities' (esperado $authority)",
            authority in authorities
        )
        assertFalse(
            "provider de fixtures precisa de exported=false no manifesto fundido",
            exported.equals("true", ignoreCase = true)
        )
        assertTrue(
            "provider de fixtures não pode ter exported ausente no manifesto fundido",
            exported.isNotEmpty()
        )
        assertTrue(
            "provider de fixtures não pode ter grantUriPermissions=true",
            !grantUri.equals("true", ignoreCase = true)
        )
    }

    @Test
    fun manifestoMainDeProducaoNaoDeclaraProviderDeFixtures() {
        val main = firstExisting(
            listOf(
                "src/main/AndroidManifest.xml",
                "app/src/main/AndroidManifest.xml",
            )
        ) ?: error("AndroidManifest.xml main não encontrado a partir de ${File(".").absolutePath}")
        val xml = main.readText(Charsets.UTF_8)
        assertFalse(
            "manifesto main não pode declarar a authority de fixtures (só o flavor de lab)",
            xml.contains(authority)
        )
        assertFalse(
            "manifesto main não pode declarar WhisperLabFixtureProvider (só o flavor de lab)",
            xml.contains("WhisperLabFixtureProvider")
        )
    }
}
