package br.gov.sp.pcsp.launcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Exercises the selection primitive called by the app's remote route admission. */
class SttExactRouteTest {
    @Test fun capturedDispatchNeverSubstitutesLegacyOrRemovedProvider() {
        var available = listOf("A", "B", "C", "D", "E").map { id ->
            TranscriptionModelStore.Config(id, "http://localhost/$id", JSONObject(), selected = id == "C")
        }
        var language = "pt"
        val calls = mutableListOf<String>()
        val routes = listOf("A", "B", "D", "E").map { id ->
            SttRunPlan.RemoteAction(available.single { it.name == id }, language, { available }) { _, _ -> true }
        }
        language = "es"
        val spy = { config: TranscriptionModelStore.Config, frozen: String -> calls.add("${config.name}:$frozen") }
        routes[0].dispatch(spy)
        routes[1].dispatch(spy)
        routes[1].dispatch(spy)
        routes[2].dispatch(spy)
        available = available.filterNot { it.name == "E" }
        assertEquals(true, runCatching { routes[3].dispatch(spy) }.isFailure)
        assertEquals("es", language)
        assertEquals(listOf("A:pt", "B:pt", "B:pt", "D:pt"), calls)
    }

    @Test fun reconnectRejectsChangedProviderOrModelAtSameAddress() {
        val admitted = TranscriptionModelStore.Config("B", "http://localhost/b", JSONObject().put("model", "m1"), isDeepgramApi = true)
        var current = admitted
        val action = SttRunPlan.RemoteAction(admitted, "pt", { listOf(current) }) { _, _ -> true }
        val sent = mutableListOf<String>()
        val transport = { route: TranscriptionModelStore.Config, _: String -> sent.add(route.modelName) }
        action.dispatch(transport)
        current = admitted.copy(isDeepgramApi = false, isAssemblyaiApi = true)
        runCatching { action.dispatch(transport) }
        current = admitted.copy(parameters = JSONObject().put("model", "m2"))
        runCatching { action.dispatch(transport) }
        assertEquals(listOf("m1"), sent)
    }

    @Test fun keyRevokedOrRotatedAfterAdmissionNeverReachesRequestBuilder() {
        val original = "fake-original"
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(original.toByteArray())
        val sent = mutableListOf<Boolean>()
        for (key in listOf(original, "", "fake-replaced")) {
            try {
                val actual = SttRunPlan.checkedKey(fingerprint, key)
                sent += actual == original
            } catch (_: IllegalStateException) { }
        }
        assertEquals(listOf(true), sent)
    }

    @Test fun resolvesOnlyRequestedProviderEvenWithLegacySelected() {
        val server = TranscriptionModelStore.Config("servidor", "http://localhost/a", JSONObject(), selected = true)
        val chosen = TranscriptionModelStore.Config("B", "http://localhost/b", JSONObject())
        val configs = listOf(server, chosen)
        assertEquals(chosen, TranscriptionModelStore.exactConfig("B", configs))
        assertNull(TranscriptionModelStore.exactConfig("removed", configs))
        assertNull(TranscriptionModelStore.exactConfig("local.n560", configs))
    }
}
