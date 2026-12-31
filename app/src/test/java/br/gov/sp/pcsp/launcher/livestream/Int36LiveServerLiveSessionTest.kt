package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin

/**
 * INT-36 — testes escritos ANTES da correção, contra o commit
 * `4597e8ee4b4b02135bb20c602afd6e1d557d477c` (INT-35).
 *
 * Eles compilam no commit da INT-35 de propósito: o que ainda não existe lá
 * (`ConnectionFailure`, `connectionWarning`, `blocksInfo.state == CANCELLED`)
 * é consultado por reflexão/nome, para o RED ser uma execução vermelha de
 * verdade e não um erro de compilação. Também por isso a memória retida é
 * medida pelos campos reais do objeto (`blocks[].pcm` + `openPcm`), que
 * existem tanto antes quanto depois da correção.
 *
 * Cobrem os itens 1 (PCM retido), 2 (resposta vazia), 3 (Cancelar na
 * conclusão), 6 (dois definitivos seguidos sem conexão) e o toque duplo em
 * Parar. Os itens 4 (erro do microfone) e 5 (dreno do AudioRecord) tocam a
 * Activity e ficam em `Int36LiveServerContractTest` + prova no aparelho.
 */
class Int36LiveServerLiveSessionTest {

    private val sr = 16_000

    private class Fake : LiveServerLiveSession.Listener {
        val uploads = ArrayList<LiveServerUpload>()
        var concluded = 0
        var changed = 0
        override fun onChanged(session: LiveServerLiveSession) { changed++ }
        override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) { uploads += upload }
        override fun onConcluded(session: LiveServerLiveSession) { concluded++ }
        fun finals(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.FINAL }
        fun previews(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.PREVIEW }
    }

    // ------------------------------------------------------------- sinais

    /** Mesma "fala" sintética da INT-35: 150 ms de tom (6000) + 50 ms de tom baixo (800). */
    private fun speech(ms: Int): ShortArray {
        require(ms % 200 == 0) { "fala sintética em ciclos de 200 ms: $ms" }
        val out = ShortArray(sr * ms / 1000)
        val cycle = sr * 200 / 1000
        val tone = sr * 150 / 1000
        for (i in out.indices) {
            val pos = i % cycle
            val amp = if (pos < tone) 6000.0 else 800.0
            out[i] = (amp * sin(2.0 * PI * 440.0 * i / sr)).toInt().toShort()
        }
        return out
    }

    private fun zeros(ms: Int): ShortArray = ShortArray(sr * ms / 1000)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }

    private fun pcm16(shorts: ShortArray): ByteArray {
        val out = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun feedAll(session: LiveServerLiveSession, audio: ShortArray, chunkSamples: Int = 1_600) {
        val bytes = pcm16(audio)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkSamples * 2, bytes.size - off)
            session.feed(bytes, off, n)
            off += n
        }
    }

    // ------------------------------------------------ observação (reflexão)

    /** Soma do PCM que a sessão ainda segura: blocks[].pcm + openPcm.size(). */
    private fun retainedPcmBytes(session: LiveServerLiveSession): Long {
        val blocksField = LiveServerLiveSession::class.java.getDeclaredField("blocks")
        blocksField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val blocks = blocksField.get(session) as List<Any?>
        var total = 0L
        for (b in blocks) {
            if (b == null) continue
            val pf = b.javaClass.getDeclaredField("pcm")
            pf.isAccessible = true
            total += (pf.get(b) as ByteArray?)?.size?.toLong() ?: 0L
        }
        val of = LiveServerLiveSession::class.java.getDeclaredField("openPcm")
        of.isAccessible = true
        total += (of.get(session) as ByteArrayOutputStream).size().toLong()
        return total
    }

    /** `LiveServerUploadResult.ConnectionFailure`, que não existe em 4597e8ee4. */
    private fun connectionFailure(): LiveServerUploadResult =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult\$ConnectionFailure")
            .getField("INSTANCE").get(null) as LiveServerUploadResult

    /** `LiveServerLiveSession.connectionWarning`, que não existe em 4597e8ee4. */
    private fun connectionWarning(session: LiveServerLiveSession): Boolean =
        session.javaClass.getMethod("getConnectionWarning").invoke(session) as Boolean

    private fun blockStates(session: LiveServerLiveSession): List<String> =
        session.blocksInfo.map { it.state.name }

    // ------------------------------------------------ item 1: PCM retido

    @Test
    fun `pcm e liberado ao confirmar e ao esgotar as tentativas`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(30_000))
        val firstFinal = fake.finals().single()
        assertTrue(
            "o trecho fechado ainda segura o PCM enquanto o servidor não responde",
            retainedPcmBytes(session) >= firstFinal.pcm.size.toLong(),
        )
        session.onUploadResult(firstFinal.id, LiveServerUploadResult.Success("primeiro"))
        val openBytes = session.totalSamples - (firstFinal.startMs * 16L) - firstFinal.samples
        assertEquals(
            "depois de confirmar só pode sobrar o trecho aberto (${openBytes / 16} amostras)",
            openBytes * 2L, retainedPcmBytes(session),
        )

        session.stop()
        val tail = fake.finals().last()
        session.onUploadResult(tail.id, LiveServerUploadResult.Failure)
        val retry = fake.finals().last()
        assertEquals("uma nova tentativa", 2, retry.attempt)
        assertTrue("a nova tentativa ainda precisa do PCM", retainedPcmBytes(session) >= retry.pcm.size.toLong())
        session.onUploadResult(retry.id, LiveServerUploadResult.Failure)
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("ao esgotar as tentativas o PCM é liberado", 0L, retainedPcmBytes(session))
        assertEquals("primeiro", session.blocksInfo[0].finalText)
        assertEquals("UNCONFIRMED", session.blocksInfo[1].state.name)
    }

    @Test
    fun `cancelar depois de parar libera todo o pcm`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(40_000))
        session.stop()
        assertTrue("havia PCM pendente antes de cancelar", retainedPcmBytes(session) > 0L)
        session.cancel()
        assertEquals("cancelar libera a sessão inteira", 0L, retainedPcmBytes(session))
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
    }

    @Test
    fun `tres horas simuladas nao fazem a memoria retida crescer`() {
        val session = LiveServerLiveSession(1_000L, object : LiveServerLiveSession.Listener {
            // Servidor fictício responde na hora, como um servidor saudável: cada
            // definitivo confirma e cada prévia devolve texto.
            override fun onChanged(session: LiveServerLiveSession) {}
            override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) {
                session.onUploadResult(
                    upload.id,
                    LiveServerUploadResult.Success(
                        if (upload.kind == LiveServerUploadKind.FINAL) "trecho confirmado" else "prévia",
                    ),
                )
            }
            override fun onConcluded(session: LiveServerLiveSession) {}
        })
        val chunk = pcm16(speech(10_000))
        val tenSeconds = 10
        val totalChunks = 3 * 3600 / tenSeconds
        val ceiling = 1_200_000L // 30 s de PCM = 960.000 B; o trecho aberto + folga
        var maxRetained = 0L
        var blocksAtEnd = 0
        for (i in 0 until totalChunks) {
            session.feed(chunk)
            val retained = retainedPcmBytes(session)
            if (retained > maxRetained) maxRetained = retained
            if (retained > ceiling) {
                throw AssertionError(
                    "memória retida crescendo: $retained B após ${(i + 1) * tenSeconds} s simulados (blocos=${session.blocksInfo.size})",
                )
            }
        }
        blocksAtEnd = session.blocksInfo.size
        assertTrue("3 h simuladas produziram muitos trechos (foram $blocksAtEnd)", blocksAtEnd >= 350)
        assertTrue(
            "até aqui cada trecho fechado foi confirmado e só o último segue aberto",
            session.blocksInfo.all { it.state.name == "CONFIRMED" || it.state.name == "OPEN" } &&
                session.blocksInfo.last().state.name == "OPEN" &&
                session.blocksInfo.dropLast(1).all { it.state.name == "CONFIRMED" },
        )
        session.stop()
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("ao concluir, zero PCM retido", 0L, retainedPcmBytes(session))
        assertTrue("pico retido ficou limitado: $maxRetained B", maxRetained <= ceiling)
    }

    // -------------------------------------- item 2: resposta vazia

    @Test
    fun `resposta vazia com fala tenta mais uma vez e mantem a previa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(21_000))
        val preview = fake.previews().last { it.blockIndex == 0 }
        session.onUploadResult(preview.id, LiveServerUploadResult.Success("PRÉVIA DO TRECHO"))
        assertEquals("PRÉVIA DO TRECHO", session.displayText)
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, LiveServerUploadResult.Success("   "))
        val finals = fake.finals()
        assertEquals("resposta vazia em trecho com fala precisa de nova tentativa", 2, finals.size)
        assertEquals(2, finals[1].attempt)
        assertEquals(first.blockIndex, finals[1].blockIndex)
        assertEquals(
            "enquanto tenta de novo a prévia continua na tela",
            "PRÉVIA DO TRECHO", session.displayText,
        )
        assertEquals(LiveServerPhase.STOPPING, session.phase)

        session.onUploadResult(finals[1].id, LiveServerUploadResult.Success(""))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("só duas tentativas", 2, fake.finals().size)
        val gap = session.gaps.single()
        assertEquals(0L, gap.startMs)
        assertEquals(21_000L, gap.endMs)
        // INT-37 — resposta vazia não é falha do servidor: a frase diz que ele
        // não devolveu texto (o erro real continua "falha no servidor").
        assertEquals("o servidor não devolveu texto", gap.reason)
        val text = session.displayText
        assertTrue("prévia mantida: '$text'", text.contains("PRÉVIA DO TRECHO"))
        assertTrue("intervalo avisado: '$text'", text.contains("(o servidor não devolveu texto; sem transcrição 0-21000 ms)"))
        assertEquals("UNCONFIRMED", session.blocksInfo.single().state.name)
        assertEquals(0L, retainedPcmBytes(session))
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `resposta vazia sem previa tambem tenta de novo e avisa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, speech(10_000))
        assertTrue("t=30 não manda prévia", fake.previews().isEmpty())
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, LiveServerUploadResult.Success(""))
        val retry = fake.finals()[1]
        assertEquals(2, retry.attempt)
        assertEquals("", session.displayText)
        session.onUploadResult(retry.id, LiveServerUploadResult.Success(""))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(
            "(o servidor não devolveu texto; sem transcrição 0-10000 ms)", session.displayText,
        )
        assertEquals(listOf(LiveServerGap(0L, 10_000L, "o servidor não devolveu texto")), session.gaps)
    }

    @Test
    fun `resposta vazia nao atrapalha trecho sem fala`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, concat(zeros(2_000), speech(8_000)))
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, LiveServerUploadResult.Success("TEXTO"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("TEXTO", session.displayText)
        assertTrue("nenhum aviso", session.gaps.isEmpty())

        // Silêncio digital puro continua sem pedido, sem texto e sem aviso.
        val fake2 = Fake()
        val silent = LiveServerLiveSession(1_000L, fake2)
        feedAll(silent, zeros(8_000))
        silent.stop()
        assertTrue("silêncio puro não gera pedido", fake2.finals().isEmpty())
        assertEquals("", silent.displayText)
        assertTrue(silent.gaps.isEmpty())
        assertEquals(LiveServerPhase.CONCLUDED, silent.phase)
    }

    // -------------------------------- item 3: Cancelar na conclusão

    @Test
    fun `cancelar na conclusao com um pendente marca o intervalo e mantem a previa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(10_000))
        val preview = fake.previews().last { it.blockIndex == 0 }
        session.onUploadResult(preview.id, LiveServerUploadResult.Success("PRÉVIA"))
        session.stop()
        val pending = fake.finals().single()
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        assertTrue("pendente é desejado antes de cancelar", session.isUploadWanted(pending.id))

        session.cancel()
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertFalse("cancelado não envia mais", session.isUploadWanted(pending.id))
        val block = session.blocksInfo.single()
        assertEquals("CANCELLED", block.state.name)
        assertEquals(0L, block.startMs)
        assertEquals(10_000L, block.endMs)
        assertEquals("PRÉVIA", block.previewText)
        assertEquals(
            "PRÉVIA\n(cancelado; sem transcrição 0-10000 ms)", session.displayText,
        )
        assertEquals(listOf(LiveServerGap(0L, 10_000L, "cancelado")), session.gaps)
        assertEquals("cancelar libera o PCM", 0L, retainedPcmBytes(session))
        // Resultado atrasado não muda o texto nem dispara nova tentativa.
        session.onUploadResult(pending.id, LiveServerUploadResult.Success("NÃO PODE"))
        assertEquals(1, fake.finals().size)
        assertEquals(0, fake.concluded)
        assertEquals("PRÉVIA\n(cancelado; sem transcrição 0-10000 ms)", session.displayText)
    }

    @Test
    fun `cancelar na conclusao com tres pendentes marca os tres intervalos`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake) // t=30: sem prévias
        feedAll(session, speech(65_000))
        assertTrue(fake.previews().isEmpty())
        session.stop()
        val pending = fake.finals()
        assertEquals("três trechos definitivos pendentes", 3, pending.size)
        session.cancel()
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertTrue(pending.none { session.isUploadWanted(it.id) })
        val blocks = session.blocksInfo
        assertEquals(3, blocks.size)
        assertTrue(blocks.all { it.state.name == "CANCELLED" })
        assertEquals("três intervalos em aberto", 3, session.gaps.size)
        assertTrue(session.gaps.all { it.reason == "cancelado" })
        for (b in blocks) {
            assertTrue(
                "aviso com o intervalo ${b.startMs}-${b.endMs} no texto: ${session.displayText}",
                session.displayText.contains("(cancelado; sem transcrição ${b.startMs}-${b.endMs} ms)"),
            )
        }
        // Intervalos contíguos e fechando no fim do áudio.
        for (i in 1 until blocks.size) assertEquals(blocks[i - 1].endSample, blocks[i].startSample)
        assertEquals(65_000L, blocks.last().endMs)
        assertEquals(0L, session.blocksInfo.sumOf { (it.finalText?.length ?: 0).toLong() })
        assertTrue("nenhum texto final", session.displayText.lines().all { it.startsWith("(") })
    }

    @Test
    fun `cancelar na conclusao mantem texto confirmado e previa dos pendentes`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(30_000))
        val firstFinal = fake.finals().single()
        session.onUploadResult(firstFinal.id, LiveServerUploadResult.Success("BLOCO ZERO"))
        assertEquals("BLOCO ZERO", session.displayText)
        feedAll(session, speech(10_000))
        val openPreview = fake.previews().last { it.blockIndex == 1 }
        session.onUploadResult(openPreview.id, LiveServerUploadResult.Success("PRÉVIA UM"))
        session.stop()
        val pending = fake.finals().last()
        assertEquals(1, pending.blockIndex)
        session.cancel()
        val blocks = session.blocksInfo
        assertEquals(2, blocks.size)
        assertEquals("CONFIRMED", blocks[0].state.name)
        assertEquals("BLOCO ZERO", blocks[0].finalText)
        assertEquals("CANCELLED", blocks[1].state.name)
        assertEquals("PRÉVIA UM", blocks[1].previewText)
        val expected = "BLOCO ZERO\nPRÉVIA UM\n(cancelado; sem transcrição ${blocks[1].startMs}-${blocks[1].endMs} ms)"
        assertEquals(expected, session.displayText)
        assertEquals(1, session.gaps.size)
        assertEquals("cancelado", session.gaps.single().reason)
        assertEquals(blocks[1].startMs, session.gaps.single().startMs)
        assertEquals(blocks[1].endMs, session.gaps.single().endMs)
    }

    @Test
    fun `cancelar nao apaga intervalo que ja havia falhado`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(30_000))
        val firstFinal = fake.finals().single()
        session.onUploadResult(firstFinal.id, LiveServerUploadResult.Failure)
        session.onUploadResult(fake.finals().last().id, LiveServerUploadResult.Failure)
        assertEquals("UNCONFIRMED", session.blocksInfo[0].state.name)
        feedAll(session, speech(10_000))
        session.stop()
        session.cancel()
        val blocks = session.blocksInfo
        assertEquals("UNCONFIRMED", blocks[0].state.name)
        assertEquals("CANCELLED", blocks[1].state.name)
        assertEquals(listOf("falha no servidor", "cancelado"), session.gaps.map { it.reason })
        assertTrue(session.displayText.contains("(falha no servidor; sem transcrição ${blocks[0].startMs}-${blocks[0].endMs} ms)"))
        assertTrue(session.displayText.contains("(cancelado; sem transcrição ${blocks[1].startMs}-${blocks[1].endMs} ms)"))
    }

    // ---------------------------------------- item 6: sem conexão

    private fun speechBlocks(fake: Fake): List<LiveServerUpload> = fake.finals()

    @Test
    fun `dois definitivos seguidos sem conexao avisam sem parar a captura`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, speech(65_000))
        val closed = fake.finals()
        assertEquals("dois trechos fechados e um aberto", 2, closed.size)
        // Trecho 0: duas falhas de conexão.
        session.onUploadResult(closed[0].id, connectionFailure())
        assertEquals("ainda não é o segundo trecho", false, connectionWarning(session))
        session.onUploadResult(fake.finals().last().id, connectionFailure())
        assertEquals(LiveServerPhase.ACTIVE, session.phase)
        assertFalse("um trecho só não avisa", connectionWarning(session))
        assertEquals("UNCONFIRMED", session.blocksInfo[0].state.name)
        // Trecho 1: duas falhas de conexão.
        session.onUploadResult(closed[1].id, connectionFailure())
        session.onUploadResult(fake.finals().last().id, connectionFailure())
        assertEquals(LiveServerPhase.ACTIVE, session.phase)
        assertTrue("dois trechos definitivos seguidos sem conexão precisam avisar", connectionWarning(session))
        assertTrue("a captura não para", session.isUploadWanted(closed[1].id).not())
        assertEquals("dois intervalos sem transcrição", 2, session.gaps.size)
        assertTrue(session.gaps.all { it.reason == "falha no servidor" })

        val before = session.totalSamples
        feedAll(session, speech(5_000))
        assertEquals("o trecho aberto continua aceitando áudio", before + 5_000L * 16L, session.totalSamples)
        assertEquals(LiveServerPhase.ACTIVE, session.phase)
        assertEquals(70_000L * 16L, session.totalSamples)
        assertEquals("o aviso não vira conclusão", 0, fake.concluded)
    }

    @Test
    fun `um sucesso ou uma falha que nao e de conexao quebra a sequencia`() {
        // Caso A: falha de conexão, depois sucesso, depois falha de conexão: não avisa.
        val fakeA = Fake()
        val a = LiveServerLiveSession(30_000L, fakeA)
        feedAll(a, speech(65_000))
        val closedA = fakeA.finals()
        a.onUploadResult(closedA[0].id, connectionFailure())
        a.onUploadResult(fakeA.finals().last().id, connectionFailure())
        a.onUploadResult(closedA[1].id, LiveServerUploadResult.Success("recuperou"))
        assertEquals("sucesso no meio zera a sequência", false, connectionWarning(a))
        a.stop()
        val tailA = fakeA.finals().last()
        a.onUploadResult(tailA.id, connectionFailure())
        a.onUploadResult(fakeA.finals().last().id, connectionFailure())
        assertEquals("depois do sucesso, uma única falha de conexão não avisa", false, connectionWarning(a))

        // Caso B: duas falhas seguidas, mas que não são de conexão: não avisa.
        val fakeB = Fake()
        val b = LiveServerLiveSession(30_000L, fakeB)
        feedAll(b, speech(65_000))
        val closedB = fakeB.finals()
        b.onUploadResult(closedB[0].id, LiveServerUploadResult.Failure)
        b.onUploadResult(fakeB.finals().last().id, LiveServerUploadResult.Failure)
        b.onUploadResult(closedB[1].id, LiveServerUploadResult.Failure)
        b.onUploadResult(fakeB.finals().last().id, LiveServerUploadResult.Failure)
        assertEquals(LiveServerPhase.ACTIVE, b.phase)
        assertFalse("HTTP 500 não é falta de conexão", connectionWarning(b))
        assertEquals(2, b.gaps.size)
    }

    // -------------------------------------------- toque duplo em Parar

    @Test
    fun `toque duplo em parar e idempotente`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(10_000))
        val before = fake.finals().size
        session.stop()
        val afterFirst = fake.finals().size
        session.stop()
        assertEquals("só um definitivo novo", before + 1, afterFirst)
        assertEquals(afterFirst, fake.finals().size)
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        val pending = fake.finals().last()
        session.onUploadResult(pending.id, LiveServerUploadResult.Success("fim"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
        session.stop()
        assertEquals(1, fake.concluded)
        assertEquals(afterFirst, fake.finals().size)
    }
}
