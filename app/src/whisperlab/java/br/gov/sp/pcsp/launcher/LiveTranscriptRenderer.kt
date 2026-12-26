package br.gov.sp.pcsp.launcher

/**
 * R04/Frente A+B — renderização incremental do transcript ao vivo
 * (`COMMITTED` × `REVISABLE`) + coalescência na main thread.
 *
 * Seam PURO (sem `android.*`): junta `committed`/`reviewable` do
 * [LiveTextCommitter.displayParts] com a cauda transitória
 * (`SOURCE_ORT_PARTIAL`/`SOURCE_LIVE_PREVIEW`), calcula offsets exatos para
 * `SpannableStringBuilder`, decide o patch incremental (`NoOp`/`ReplaceSuffix`
 * /`FullReplace`) sem tocar o prefixo `COMMITTED`, decide auto-scroll e
 * coalesce rajadas transitórias com bypass imediato para eventos definitivos.
 * Nunca insere marcadores artificiais (`[...]`, `...`) no texto.
 */
object LiveTranscriptRenderer {

    /**
     * Transcript renderizado: texto completo + fronteiras exatas.
     *
     * `[0, committedEndOffset)` = `COMMITTED` (estilo normal da View).
     * `[revisableStartOffset, revisableEndOffset)` = `REVIEWABLE + TRANSIENT`
     * (translúcido + itálico na UI). `hasRevisable == false` = texto 100% sem
     * spans (terminal/cancel).
     */
    data class LiveRenderedTranscript(
        val fullText: String,
        val committedEndOffset: Int,
        val revisableStartOffset: Int,
        val revisableEndOffset: Int,
    ) {
        val hasRevisable: Boolean get() = revisableEndOffset > revisableStartOffset
    }

    /** Patch incremental a aplicar no `Editable` sem reescrever `COMMITTED`. */
    sealed class LiveEditPatch {
        /** Texto e fronteira idênticos — nada a fazer (evita spans/layout). */
        object NoOp : LiveEditPatch()

        /**
         * Substitui só o sufixo `[startOffset, atual.length)` por
         * [replacement]. Garante `[0, startOffset)` (`COMMITTED` antigo)
         * jamais tocado.
         */
        data class ReplaceSuffix(val startOffset: Int, val replacement: String) : LiveEditPatch()

        /** Substitui o texto inteiro (reset/limpeza ou reparo anterior). */
        data class FullReplace(val fullText: String) : LiveEditPatch()
    }

    /**
     * Junta `committed` + `reviewable` (base oficial) e anexa a cauda
     * transitória (sem duplicar a fronteira, via
     * [LiveTransientPartial.stripPrefixOverlap]).
     *
     * Offsets: `committedEndOffset = committed.length`;
     * `revisableStartOffset` = início do bloco revisável após eventual
     * separador; `revisableEndOffset = fullText.length`.
     */
    fun compose(committed: String, reviewable: String, transientTail: String?): LiveRenderedTranscript {
        val c = committed.trim()
        val r = reviewable.trim()
        val base = when {
            c.isEmpty() -> r
            r.isEmpty() -> c
            else -> "$c $r"
        }
        val tailRaw = transientTail?.trim().orEmpty()
        if (tailRaw.isEmpty()) {
            val full = base
            val committedEnd = c.length.coerceAtMost(full.length)
            // Sem cauda revisável: sem bloco revisável.
            // Com reviewable: bloco começa após o separador.
            if (r.isEmpty()) {
                return LiveRenderedTranscript(full, committedEnd, full.length, full.length)
            }
            val revisableStart = if (c.isEmpty()) 0 else c.length + 1
            return LiveRenderedTranscript(full, committedEnd, revisableStart.coerceAtMost(full.length), full.length)
        }
        val stripped = if (base.isEmpty()) tailRaw else LiveTransientPartial.stripPrefixOverlap(base, tailRaw)
        if (stripped.isEmpty()) {
            // Cauda totalmente duplicada: base oficial permanece, sem revisável extra.
            // Se já havia reviewable, o bloco revisável é o da base.
            val full = base
            val committedEnd = c.length.coerceAtMost(full.length)
            if (r.isEmpty()) {
                return LiveRenderedTranscript(full, committedEnd, full.length, full.length)
            }
            val revisableStart = if (c.isEmpty()) 0 else c.length + 1
            return LiveRenderedTranscript(full, committedEnd, revisableStart.coerceAtMost(full.length), full.length)
        }
        val full = if (base.isEmpty()) stripped else "$base $stripped"
        val committedEnd = c.length.coerceAtMost(full.length)
        val revisableStart = if (base.isEmpty()) {
            0
        } else if (r.isEmpty() && c.isNotEmpty()) {
            // Só transient: revisável começa após o separador do committed.
            c.length + 1
        } else {
            // Já havia reviewable: revisável começa onde começava na base.
            if (c.isEmpty()) 0 else c.length + 1
        }
        return LiveRenderedTranscript(
            full,
            committedEnd,
            revisableStart.coerceIn(0, full.length),
            full.length,
        )
    }

    /**
     * Decide o patch incremental sem tocar `[0, currentCommittedEnd)`.
     *
     * - `NoOp` quando texto e fronteira não mudam.
     * - `ReplaceSuffix` quando `next.committedEndOffset >= currentCommittedEnd`,
     *   `currentText.length >= currentCommittedEnd` e o prefixo
     *   `next.fullText[0, currentCommittedEnd)` == `currentText[0,
     *   currentCommittedEnd)`. `startOffset = currentCommittedEnd`.
     * - `FullReplace` nos demais casos (ou `forceFullReplace = true`).
     */
    fun computePatch(
        currentText: String,
        currentCommittedEnd: Int,
        next: LiveRenderedTranscript,
        forceFullReplace: Boolean = false,
    ): LiveEditPatch {
        if (!forceFullReplace &&
            currentText == next.fullText &&
            currentCommittedEnd == next.committedEndOffset
        ) {
            return LiveEditPatch.NoOp
        }
        if (!forceFullReplace &&
            next.committedEndOffset >= currentCommittedEnd &&
            currentCommittedEnd >= 0 &&
            currentText.length >= currentCommittedEnd &&
            next.fullText.length >= currentCommittedEnd &&
            next.fullText.substring(0, currentCommittedEnd) == currentText.substring(0, currentCommittedEnd)
        ) {
            val startOffset = currentCommittedEnd
            val replacement = next.fullText.substring(startOffset)
            // Prefixo idêntico mas nada mudou no sufixo (só a fronteira
            // andou sem mudar texto)? Evita trabalho de UI.
            if (currentText.length == next.fullText.length &&
                currentText.substring(startOffset) == replacement &&
                currentCommittedEnd == next.committedEndOffset
            ) {
                return LiveEditPatch.NoOp
            }
            return LiveEditPatch.ReplaceSuffix(startOffset, replacement)
        }
        return LiveEditPatch.FullReplace(next.fullText)
    }

    /**
     * ASW7D §3 — mudança **só de estilo** (mesmo texto e mesmo committedEnd,
     * mas fronteiras do trecho provisório diferentes) conta como atualização da
     * tela no modo "Streaming emulado". Fora desse modo o caminho antigo não
     * muda: quem chama passa `styleChanged=false` (default).
     */
    fun styleChangeOnly(previous: LiveRenderedTranscript?, next: LiveRenderedTranscript): Boolean {
        if (previous == null) return false
        if (previous.fullText != next.fullText) return false
        return previous.committedEndOffset != next.committedEndOffset ||
            previous.revisableStartOffset != next.revisableStartOffset ||
            previous.revisableEndOffset != next.revisableEndOffset
    }

    /**
     * Auto-scroll só quando o usuário já está no rodapé e não está tocando.
     *
     * `false` se `userTouching`; `true` se o conteúdo cabe na tela ou
     * `(scrollY + viewHeight) >= (contentHeight - tolerance)`.
     */
    fun shouldAutoScroll(
        scrollY: Int,
        viewHeight: Int,
        contentHeight: Int,
        tolerancePx: Int,
        userTouching: Boolean,
    ): Boolean {
        if (userTouching) return false
        if (contentHeight <= viewHeight) return true
        val tolerance = tolerancePx.coerceAtLeast(0)
        return (scrollY + viewHeight) >= (contentHeight - tolerance)
    }
}

/**
 * R04/Frente B — publicador COALESCIDO do transcript ao vivo (ações na main).
 *
 * Mesmo padrão do [MainTextCoalescer] (relógio e agendador injetáveis para
 * testes JVM): rajadas transitórias (`SOURCE_ORT_PARTIAL`,
 * `SOURCE_LIVE_PREVIEW`) dentro de 180 ms colapsam na publicação mais recente
 * (last-wins); eventos definitivos via [flushNow] cancelam o timer pendente e
 * publicam imediatamente (sem atrasar TTFT/commit/reparo/parada/cancel).
 * [reset]/[cancelPending] descartam o timer (fence de geração/teardown).
 *
 * As ações já rodam na main (o chamador usa `runOnUiThread`/`post`), então o
 * timer só reagenda a ação pendente — nenhuma View é tocada em worker.
 */
class LiveTranscriptCoalescer(
    private val minIntervalMs: Long = DEFAULT_TRANSIENT_INTERVAL_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val postDelayed: (delayMs: Long, action: Runnable) -> Unit = { _, _ -> },
) {
    companion object {
        /** Janela de coalescência transitória (faixa 150–200 ms da R04). */
        const val DEFAULT_TRANSIENT_INTERVAL_MS = 180L
    }

    private var pending: (() -> Unit)? = null
    private var pendingGen: Long = 0L
    private var currentGen: Long = 0L
    private var armed = false
    private var lastPublishAt: Long? = null

    /** Nº de publicações efetivas (imediatas + timer + flush). */
    var publishCount: Int = 0
        private set

    val hasPending: Boolean get() = pending != null

    /** Início de novo job: fixa a geração, descarta pendência e libera TTFT. */
    fun reset(gen: Long) {
        pending = null
        armed = false
        lastPublishAt = null
        currentGen = gen
    }

    /** Descarta a pendência sem publicar (stop/cancel/teardown). */
    fun cancelPending() {
        pending = null
        armed = false
    }

    /**
     * Pede publicação transitória coalescida (last-wins). A primeira publica
     * já; as seguintes dentro da janela colapsam no timer (só a última roda).
     * Geração divergente é descartada.
     */
    fun requestTransient(gen: Long, action: () -> Unit) {
        if (gen != currentGen) return
        pending = action
        pendingGen = gen
        if (armed) return
        val at = lastPublishAt
        val wait = if (at == null) 0L else (minIntervalMs - (now() - at)).coerceAtLeast(0L)
        if (wait <= 0L) {
            emitNow()
        } else {
            armed = true
            postDelayed(wait, timer)
        }
    }

    /**
     * Bypass definitivo: cancela qualquer transitória pendente e publica já
     * (commit/repair/terminal/cancel). Geração divergente é descartada.
     */
    fun flushNow(gen: Long, action: () -> Unit) {
        if (gen != currentGen) return
        pending = null
        armed = false
        lastPublishAt = now()
        publishCount++
        action()
    }

    private val timer = Runnable { onTimer() }

    private fun onTimer() {
        armed = false
        emitNow()
    }

    private fun emitNow() {
        val action = pending ?: return
        if (pendingGen != currentGen) {
            pending = null
            return
        }
        pending = null
        lastPublishAt = now()
        publishCount++
        action()
    }
}
