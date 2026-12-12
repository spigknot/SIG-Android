package br.gov.sp.pcsp.launcher

/** Politica pura de hardware do Qualcomm Parakeet (§5.3).
 *
 * NPU somente em arm64-v8a, API >= 31, SoC SM8850 normalizado, contexto HTP
 * v81 exato e valido, runtime QAIRT e stub do contexto presentes. A politica
 * apenas classifica: trocar para NPU exige confirmacao explicita do usuario
 * e prova funcional na abertura da sessao.
 */
object LocalAsrHardwarePolicy {
    /** Fatos de hardware/artefatos no momento da admissao. */
    data class Input(
        val abi: String,
        val sdkInt: Int,
        val socModel: String,
        val hasHtpV81Context: Boolean,
        val htpContextValid: Boolean,
        val qairtRuntimePresent: Boolean,
        val htpStubPresent: Boolean
    )

    /** Elegibilidade com motivo legivel quando nao elegivel. */
    data class Eligibility(val eligible: Boolean, val reason: String = "")

    /** Normaliza `Build.SOC_MODEL` (caixa/espacos) para comparacao. */
    fun normalizedSoc(socModel: String): String =
        socModel.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")

    fun npuDownload(input: Input): Eligibility {
        if (input.abi != "arm64-v8a") {
            return Eligibility(false, "NPU disponivel somente em arm64-v8a")
        }
        if (input.sdkInt < 31) {
            return Eligibility(false, "NPU exige Android 12 (API 31) ou superior")
        }
        if (normalizedSoc(input.socModel) != "SM8850") {
            return Eligibility(false, "Contexto HTP v81 compativel somente com SM8850")
        }
        return Eligibility(true)
    }

    fun npuInstall(input: Input): Eligibility {
        val hardware = npuDownload(input)
        if (!hardware.eligible) return hardware
        return dependencies(input)
    }

    fun npuEligibility(input: Input): Eligibility {
        val hardware = npuDownload(input)
        if (!hardware.eligible) return hardware
        if (!input.hasHtpV81Context) {
            return Eligibility(false, "Pacote NPU (contexto HTP v81) nao instalado")
        }
        if (!input.htpContextValid) {
            return Eligibility(false, "Contexto HTP v81 invalido ou corrompido")
        }
        return dependencies(input)
    }

    private fun dependencies(input: Input): Eligibility {
        if (!input.qairtRuntimePresent) {
            return Eligibility(false, "Runtime QAIRT nao instalado")
        }
        if (!input.htpStubPresent) {
            return Eligibility(false, "Stub HTP v81 ausente no contexto")
        }
        return Eligibility(true)
    }

    /** Trocar o backend efetivo nunca e automatico, em nenhum dos sentidos. */
    fun requiresUserConfirmation(@Suppress("UNUSED_PARAMETER") input: Input): Boolean = true
}
