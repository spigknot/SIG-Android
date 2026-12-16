package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4 — utilidade JSON do núcleo de referência.
 *
 * `asw2JsonEscape` vivia no harness da linha PC (arquivo `AsW1RReplayMain.kt`)
 * e é usada pela instrumentação de diagnóstico do contrato (`LoopDiag`). Foi
 * portada verbatim para que o núcleo compile no app sem depender do harness.
 */
internal fun asw2JsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}
