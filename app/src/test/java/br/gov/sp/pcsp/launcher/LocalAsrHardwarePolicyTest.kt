package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C01: elegibilidade NPU SM8850/HTP v81; nenhuma troca sem confirmacao. */
class LocalAsrHardwarePolicyTest {

    private fun input(
        abi: String = "arm64-v8a",
        sdk: Int = 35,
        soc: String = "SM8850",
        context81: Boolean = true,
        contextValid: Boolean = true,
        runtime: Boolean = true,
        stub: Boolean = true
    ) = LocalAsrHardwarePolicy.Input(abi, sdk, soc, context81, contextValid, runtime, stub)

    @Test
    fun sm8850CompleteRuntime_eligible() {
        assertTrue(LocalAsrHardwarePolicy.npuEligibility(input()).eligible)
    }

    @Test
    fun cpuOnly_missingContext_ineligibleWithReason() {
        val result = LocalAsrHardwarePolicy.npuEligibility(input(context81 = false))
        assertFalse(result.eligible)
        assertTrue(result.reason.isNotBlank())
    }

    @Test
    fun otherSoc_wrongAbi_lowSdk_ineligible() {
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(soc = "SM8550")).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(abi = "x86_64")).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(sdk = 30)).eligible)
    }

    @Test
    fun corruptedContext_orMissingStub_ineligible() {
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(contextValid = false)).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(stub = false)).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(input(runtime = false)).eligible)
    }

    @Test
    fun policy_neverAutoSwitches_requiresConfirmation() {
        // A politica so classifica; a troca exige toque explicito do usuario.
        assertTrue(LocalAsrHardwarePolicy.requiresUserConfirmation(input()))
        assertTrue(LocalAsrHardwarePolicy.requiresUserConfirmation(input(context81 = false)))
    }
}
