package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 A03 (politica de controles da Ocorrencia, §7). */
class SttControlPolicyTest {

    @Test
    fun micButtons_mapToChannels() {
        assertEquals(
            SttControlPolicy.MicChannel.WHITE_REST,
            SttControlPolicy.channelForMic(isWhiteButton = true)
        )
        assertEquals(
            SttControlPolicy.MicChannel.RED_STREAM,
            SttControlPolicy.channelForMic(isWhiteButton = false)
        )
    }

    @Test
    fun optionsPanel_defaultsWhite_andFollowsActiveChannelWhileRunning() {
        assertEquals(
            SttControlPolicy.MicChannel.WHITE_REST,
            SttControlPolicy.optionsChannel(selected = null, active = null)
        )
        assertEquals(
            SttControlPolicy.MicChannel.RED_STREAM,
            SttControlPolicy.optionsChannel(
                selected = SttControlPolicy.MicChannel.WHITE_REST,
                active = SttControlPolicy.MicChannel.RED_STREAM
            )
        )
    }

    @Test
    fun localRoutes_hideRemoteOnlyOptions_withoutLosingRemoteKinds() {
        val local = SttControlPolicy.visibleOptions(isLocal = true)
        assertFalse(SttControlPolicy.ProviderOption.DIARIZE in local)
        assertFalse(SttControlPolicy.ProviderOption.LANGUAGE in local)
        val remote = SttControlPolicy.visibleOptions(isLocal = false)
        assertTrue(SttControlPolicy.ProviderOption.DIARIZE in remote)
        assertTrue(SttControlPolicy.ProviderOption.LANGUAGE in remote)
        assertTrue(SttControlPolicy.ProviderOption.KEYWORDS in remote)
    }

    @Test
    fun networkRequirement_localNeverRemoteAlways() {
        assertFalse(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.DEVICE_OFFLINE))
        assertFalse(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.DEVICE_STREAM))
        assertTrue(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.SERVER))
        assertTrue(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.API))
    }
}
