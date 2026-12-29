package br.gov.sp.pcsp.launcher

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-26 §4 — o DETECTOR DO APP (o mesmo de [WhisperOrtLiveLoop.detectar] e de
 * `WhisperOrtGeneration.generate` no caminho ao vivo) alimentado com os ids
 * GRAVADOS na INT-25:
 *
 * - `LONGA:23`, `LONGA:25`, `LONGA:26` — turbo v81 no CPH2747 (SM8850),
 *   `w_turbo_longa.receipt.json` (processo 13208, 49 blocos);
 * - `T5:1` — turbo v73 publicado no PJA110 (SM8550),
 *   `p_turbo_full.receipt.json`.
 *
 * O fixture `whisper/int26_repeticao.json` guarda os 200 ids de cada bloco
 * (4 forçados + 196 gerados) e o SHA-256 do recibo de origem. O laço abaixo é o
 * MESMO de `WhisperOrtGeneration.generate` (linhas 198–234): só tokens de TEXTO
 * (`id < 50257`) entram no `tokensTexto`; ele chama `WhisperOrtLiveLoop.detectar`
 * a cada token; quando acha, preserva `tokens[0..inicioEmTokens)` e descarta o
 * resto, inclusive o token candidato.
 *
 * Nada no detector foi alterado nesta rodada.
 */
class WhisperNpuRepeticaoInt26Test {

    private data class Aborto(
        val textoAteAchar: Int,
        val posicaoNoStream: Int,
        val inicioNoTexto: Int,
        val nGrama: Int,
        val repeticoes: Int,
        val inicioEmTokens: Int,
        val mantidos: List<Int>,
        val descartados: Int,
        val achado: WhisperOrtLiveLoop.Achado,
    )

    private fun fixture(): JSONObject {
        val texto = requireNotNull(javaClass.classLoader?.getResourceAsStream("whisper/int26_repeticao.json")) {
            "fixture whisper/int26_repeticao.json ausente"
        }.use { String(it.readBytes(), Charsets.UTF_8) }
        return JSONObject(texto)
    }

    /** Replica `WhisperOrtGeneration.generate` (liveLoop.detectarLoop = true). */
    private fun simular(ids: IntArray): Aborto? {
        val tokens = ArrayList<Int>()       // tokens já aceitos (inclui não-texto)
        val tokensTexto = ArrayList<Int>()  // só texto, como no generation
        val posicoesTexto = ArrayList<Int>()
        for (i in 4 until ids.size) {       // 4 primeiros: prefixo forçado
            val next = ids[i]
            val ehTexto = next < WhisperOrtPrompt.END_OF_TEXT
            val candidato = if (ehTexto) {
                IntArray(tokensTexto.size + 1) { k ->
                    if (k < tokensTexto.size) tokensTexto[k] else next
                }
            } else {
                tokensTexto.toIntArray()
            }
            val achado = WhisperOrtLiveLoop.detectar(candidato)
            if (achado != null) {
                val inicioEmTokens = if (achado.inicio < posicoesTexto.size) {
                    posicoesTexto[achado.inicio]
                } else {
                    tokens.size
                }
                return Aborto(
                    textoAteAchar = candidato.size,
                    posicaoNoStream = i - 4,
                    inicioNoTexto = achado.inicio,
                    nGrama = achado.nGrama,
                    repeticoes = achado.repeticoes,
                    inicioEmTokens = inicioEmTokens,
                    mantidos = tokens.subList(0, inicioEmTokens).toList(),
                    descartados = (tokens.size + 1) - inicioEmTokens,
                    achado = achado,
                )
            }
            tokens.add(next)
            if (ehTexto) {
                tokensTexto.add(next)
                posicoesTexto.add(tokens.size - 1)
            }
        }
        return null
    }

    private fun ids(b: JSONObject): IntArray {
        val arr = b.getJSONArray("ids")
        return IntArray(arr.length()) { arr.getInt(it) }
    }

    @Test
    fun `os quatro casos gravados na INT25 sao pegos pelo detector do app`() {
        val j = fixture()
        val blocos = j.getJSONArray("blocos")
        assertEquals("4 blocos gravados", 4, blocos.length())
        val porChave = HashMap<String, JSONObject>()
        for (i in 0 until blocos.length()) {
            val b = blocos.getJSONObject(i)
            porChave[b.getString("bloco")] = b
        }
        for (chave in listOf("LONGA:23", "LONGA:25", "LONGA:26", "T5:1")) {
            assertTrue("$chave presente no fixture", porChave.containsKey(chave))
            assertEquals("$chave: recibo de origem registra 'limite' (200 tokens)", "limite",
                porChave.getValue(chave).optString("parada"))
        }

        // Valores esperados medidos nesta rodada com o detector do app:
        // bloco → (texto até achar, pos no stream, início no texto, n-grama,
        //          repetições, início em tokens, mantidos, descartados, motivo)
        data class Esperado(
            val textoAteAchar: Int, val posStream: Int, val inicio: Int, val n: Int,
            val rep: Int, val inicioTokens: Int, val mantidos: Int, val descartados: Int,
            val motivo: String,
        )
        val esperados = mapOf(
            // `.` (2411) 2-grama repetido 4x desde o 1º token de texto: nada fica.
            "LONGA:23" to Esperado(8, 7, 0, 2, 4, 0, 0, 8, "ngrama_2x4"),
            // 1 token de texto preservado ("O"); (631 1136 277) 3-grama ×4.
            "LONGA:25" to Esperado(13, 12, 1, 3, 4, 1, 1, 12, "ngrama_3x4"),
            // 14 tokens de texto preservados; (368 26972 2504 340) 4-grama ×4.
            "LONGA:26" to Esperado(30, 29, 14, 4, 4, 14, 14, 16, "ngrama_4x4"),
            // O MESMO loop do v73 publicado em T5:1 (harness INT-25).
            "T5:1" to Esperado(13, 12, 1, 3, 4, 1, 1, 12, "ngrama_3x4"),
        )

        for (chave in esperados.keys) {
            val e = esperados.getValue(chave)
            val b = porChave.getValue(chave)
            val ids = ids(b)
            assertEquals("$chave: 200 ids gravados", 200, ids.size)
            assertEquals("$chave: prefixo forçado", 4, b.getInt("n_ids") - 196)
            val a = simular(ids)
            assertNotNull("$chave: o detector do app PRECISA pegar este caso", a)
            a!!
            assertEquals("$chave textoAteAchar", e.textoAteAchar, a.textoAteAchar)
            assertEquals("$chave posicaoNoStream", e.posStream, a.posicaoNoStream)
            assertEquals("$chave inicioNoTexto", e.inicio, a.inicioNoTexto)
            assertEquals("$chave nGrama", e.n, a.nGrama)
            assertEquals("$chave repeticoes", e.rep, a.repeticoes)
            assertEquals("$chave inicioEmTokens", e.inicioTokens, a.inicioEmTokens)
            assertEquals("$chave mantidos", e.mantidos, a.mantidos.size)
            assertEquals("$chave descartados", e.descartados, a.descartados)
            // O que fica é EXATAMENTE o prefixo de tokens antes da repetição.
            assertEquals(
                "$chave mantidos = ids[4..4+inicioEmTokens)",
                ids.copyOfRange(4, 4 + e.inicioTokens).toList(),
                a.mantidos,
            )
            // O motivo é o que `WhisperOrtGeneration` grava em loopAbort e o que
            // o produtor/recibo expõem (loopMotivo = ngrama_NxM).
            val abort = WhisperOrtLoopAbort(
                descartados = a.descartados,
                prefixoMantido = a.achado.inicio,
                nGrama = a.nGrama,
                repeticoes = a.repeticoes,
            )
            assertEquals("$chave motivo", e.motivo, abort.motivo)
            // O prefixo preservado, por si só, não contém ciclo (o detector
            // devolve null antes do bloco repetido) — nada é falso-positivo.
            val textoMantido = TextoAte(a.mantidos).texto()
            if (textoMantido.isNotEmpty()) assertNull("$chave prefixo sem loop", WhisperOrtLiveLoop.detectar(textoMantido))
            // O bloco repetido aparece 4 vezes exatamente na janela candidata.
            val texto = TextoAte(ids.copyOfRange(4, 4 + a.posicaoNoStream + 1).toList()).texto()
            assertTrue("$chave n-grama repetido no fluxo de texto", texto.size >= e.rep * e.n + e.inicio)
        }
    }

    /** Tokens de texto do stream (id < 50257), a mesma regra do generation. */
    private class TextoAte(private val ids: List<Int>) {
        fun texto(): IntArray = ids.filter { it < WhisperOrtPrompt.END_OF_TEXT }.toIntArray()
    }
}
