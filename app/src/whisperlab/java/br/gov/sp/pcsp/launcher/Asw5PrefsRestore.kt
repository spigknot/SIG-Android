package br.gov.sp.pcsp.launcher

/**
 * ASW5 — restauração COMPLETA das prefs tocadas pelo cenário de laboratório.
 *
 * ASW5H §3.1: o `asw5PrefsGuard` original fotografava/restaurava SÓ as quatro
 * chaves que o cenário ajustava (`live_stream_committer_enabled`,
 * `live_cadence_profile`, `whisper_engine_cpp`, `ort_hardware`). O
 * `WhisperActivity` real, no MESMO cenário, grava outras chaves legítimas
 * (ex.: `selected_model` em `refreshSelectors`). A restauração parcial deixava
 * essas escritas no arquivo e o hash não voltava ao original. Este seam puro
 * compara o snapshot COMPLETO das prefs com o estado corrente e planeja:
 * repor todo valor divergente/ausente e remover toda chave criada no cenário.
 *
 * Também decide quando a Activity real terminou de escrever: o cenário só
 * restaura depois de `activity_destroy` e `worker_finished` do MESMO `inst`.
 *
 * Sem Android: recebe mapas `prefs -> chave -> valor` (Boolean/Int/Long/Float/
 * String/Set<String>) e devolve o plano; o lab aplica no SharedPreferences.
 */
object Asw5PrefsRestore {

    /** Divergência semântica entre o snapshot original e o estado lido. */
    data class Mismatch(
        val prefs: String,
        val key: String,
        val expected: Any?,
        val actual: Any?,
    ) {
        fun render(): String = "$prefs.$key:${asw5PrefsValueText(expected)}->${asw5PrefsValueText(actual)}"
    }

    /** O que repor (`put`) e o que apagar (`remove`) por arquivo de prefs. */
    data class Plan(
        val put: Map<String, Map<String, Any?>>,
        val remove: Map<String, Set<String>>,
    ) {
        val isEmpty: Boolean
            get() = put.values.all { it.isEmpty() } && remove.values.all { it.isEmpty() }
    }

    /** Snapshot completo: prefs -> chave -> valor. */
    fun snapshot(prefs: Map<String, Map<String, Any?>>): Map<String, Map<String, Any?>> =
        prefs.mapValues { (_, values) -> values.toMap() }

    /**
     * Plano de restauração a partir do snapshot original e do estado corrente.
     *
     * Chave existente no snapshot e diferente (ou ausente) no corrente -> repor.
     * Chave que só existe no corrente -> remover (foi criada no cenário).
     */
    fun plan(
        before: Map<String, Map<String, Any?>>,
        current: Map<String, Map<String, Any?>>,
    ): Plan {
        val put = LinkedHashMap<String, Map<String, Any?>>()
        val remove = LinkedHashMap<String, Set<String>>()
        val names = (before.keys + current.keys).toSortedSet()
        for (name in names) {
            val b = before[name].orEmpty()
            val c = current[name].orEmpty()
            val toPut = LinkedHashMap<String, Any?>()
            for ((key, value) in b) {
                if (!c.containsKey(key) || !sameValue(value, c[key])) toPut[key] = value
            }
            if (toPut.isNotEmpty()) put[name] = toPut
            val toRemove = c.keys.filter { it !in b }.toSortedSet()
            if (toRemove.isNotEmpty()) remove[name] = toRemove
        }
        return Plan(put, remove)
    }

    /** Divergências semânticas entre o snapshot e o estado lido depois do commit. */
    fun mismatches(
        before: Map<String, Map<String, Any?>>,
        current: Map<String, Map<String, Any?>>,
    ): List<Mismatch> {
        val out = ArrayList<Mismatch>()
        val names = (before.keys + current.keys).toSortedSet()
        for (name in names) {
            val b = before[name].orEmpty()
            val c = current[name].orEmpty()
            for (key in (b.keys + c.keys).toSortedSet()) {
                val inB = b.containsKey(key)
                val inC = c.containsKey(key)
                if (!inB || !inC || !sameValue(b[key], c[key])) {
                    out.add(
                        Mismatch(
                            prefs = name,
                            key = key,
                            expected = if (inB) b[key] else null,
                            actual = if (inC) c[key] else null,
                        )
                    )
                }
            }
        }
        return out
    }

    /** Projeção pura de como o estado corrente fica depois de aplicar [plan]. */
    fun applyPlan(
        plan: Plan,
        current: Map<String, Map<String, Any?>>,
    ): Map<String, Map<String, Any?>> {
        val out = LinkedHashMap<String, MutableMap<String, Any?>>()
        for ((name, values) in current) out[name] = values.toMutableMap()
        for ((name, values) in plan.put) {
            val target = out.getOrPut(name) { LinkedHashMap<String, Any?>() }
            target.putAll(values)
        }
        for ((name, keys) in plan.remove) {
            val target = out[name] ?: continue
            for (key in keys) target.remove(key)
        }
        return out
    }

    /** `activity_destroy` DO `inst` já saiu no log da Activity real? */
    fun destroyed(c3Log: String, inst: Int): Boolean = hasEvent(c3Log, inst, "activity_destroy")

    /** `worker_finished` DO `inst` já saiu no log do job? */
    fun workerFinished(c3Log: String, inst: Int): Boolean = hasEvent(c3Log, inst, "worker_finished")

    /** Pode restaurar: a Activity real destruiu E o worker do job terminou. */
    fun settled(c3Log: String, inst: Int): Boolean =
        destroyed(c3Log, inst) && workerFinished(c3Log, inst)

    /** Igualdade de valores de SharedPreferences (Set/Number/String/Boolean). */
    fun sameValue(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is Set<*> && b is Set<*>) return a == b
        if (a is Number && b is Number) {
            return if (a is Float || a is Double || b is Float || b is Double) {
                a.toDouble() == b.toDouble()
            } else {
                a.toLong() == b.toLong()
            }
        }
        return a == b
    }

    private fun hasEvent(c3Log: String, inst: Int, event: String): Boolean {
        val eventNeedle = "\"event\":\"$event\""
        return c3Log.lineSequence().any { line ->
            line.contains(eventNeedle) && hasInst(line, inst)
        }
    }

    private fun hasInst(line: String, inst: Int): Boolean =
        line.contains("\"inst\":$inst,") || line.contains("\"inst\":$inst}")
}

private fun asw5PrefsValueText(value: Any?): String = when (value) {
    null -> "<ausente>"
    is Set<*> -> value.joinToString(prefix = "[", postfix = "]", separator = ",")
    else -> value.toString()
}
