package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import sig2.asw1.Asw2Telem as RefTelem
import sig2.asw1.DecodeOut as RefDecodeOut
import sig2.asw1.FinalPadDecoder as RefFinalPadDecoder
import sig2.asw1.SegmentTime as RefSegmentTime
import sig2.asw1.asw3eReplay as refReplay
import sig2.asw1.exportRecord as refExportRecord
import sig2.asw1.finalize as refFinalize
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest

/**
 * ASW4B — **diferencial de ponta a ponta** (prova principal): o PCM das
 * fixtures entra pelo **caminho do app** (buffer → governador/agenda → ponte →
 * evidência de áudio → contrato → Parar/dreno → terminal) com decodificador
 * falso e relógio virtual, e é comparado com o harness de referência
 * (`sig2.asw1.asw3eReplay`, núcleo original) sob a **mesma agenda e o mesmo
 * relógio**.
 *
 * O decodificador falso responde pelas `cacheKey` dos recibos selados (as
 * mesmas da ASW4); o custo de decode é o relógio virtual do R1 (ou da agenda
 * ASW1) por tamanho de janela. Janela sem cache é registrada como lacuna de
 * fixture (os dois lados recebem o mesmo vazio), nunca como divergência.
 *
 * Entrada por variáveis de ambiente:
 * - `ASW4B_DIFF_BUNDLE` — diretório com `bundle-*.json` da ASW4;
 * - `ASW4B_DIFF_PCM` — diretório com os 8 `.pcm` das fixtures (SHA-256 pinados);
 * - `ASW4B_DIFF_OUT` (opcional) — diretório das saídas do diferencial.
 *
 * Sem as variáveis o teste é pulado por `Assumptions` (fora da prova de PC).
 */
class LiveStreamEndToEndDifferentialTest {

    private val pins = mapOf(
        "N1-A" to "80cc5267c2a70094b00333cf9a91c11ee0dcbbfd9a00dc62a0a504a953a9ebf4",
        "N1-B" to "e5981579323cfc3af8b2576bb3782b0e1c78e7ae1d3544e2811fc2406d553ef8",
        "C1" to "92f51b9149e29d821042a9cc56b5fe20870f86e93cf1d1199d27fb2e3c3d993d",
        "C2" to "6a3e1ec84c80726da6a5b3949fd4060aa300dbe122d1754bfcf2ba191250d1bf",
        "C4" to "a0540b1d2e8727086bf55ced059c14d291eccbf4bb13d5a61c5ec5fc1eb690e4",
        "C5" to "d8c33a2cb82592256512035510486e7f627307f43ca87063b38fff56f0fb8caf",
        "F-SILENCIO" to "9d1fc307f26a3a5db920424cb7bb53209b6d7ecd5ba690db1e83927255567315",
        "F-BAIXA-46" to "cb3615637b6baff74a6aadb1ac5f69c46f17c0d832291ab9b44b80419e6800d6",
    )

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val d = md.digest(file.readBytes())
        return d.joinToString("") { String.format("%02x", it) }
    }

    @Test
    fun pcmDasFixturesConferemPinos() {
        val pcmDir = System.getenv("ASW4B_DIFF_PCM")
        assumeTrue("PCM selado ausente (fora da prova de PC)", !pcmDir.isNullOrBlank())
        val dir = File(pcmDir!!)
        val lines = StringBuilder()
        for ((audio, pin) in pins) {
            val f = File(dir, "$audio.pcm")
            assertTrue("fixture ausente: ${f.absolutePath}", f.isFile)
            val got = sha256(f)
            lines.append("$audio\t${f.length()}\t$got\t${if (got == pin) "PIN-OK" else "PIN-DIVERGE($pin)"}\n")
            assertEquals("SHA-256 da fixture $audio", pin, got)
        }
        System.getenv("ASW4B_DIFF_OUT")?.takeIf { it.isNotBlank() }?.let { out ->
            File(out).mkdirs()
            File(out, "fixtures-pinos-sha256.txt").writeText(lines.toString(), Charsets.UTF_8)
        }
    }

    private fun pcmOf(dir: File, audio: String, cache: MutableMap<String, ShortArray>): ShortArray =
        cache.getOrPut(audio) {
            val bytes = Files.readAllBytes(File(dir, "$audio.pcm").toPath())
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val out = ShortArray(bytes.size / 2)
            for (i in out.indices) out[i] = bb.short
            out
        }

    private fun same(a: Any?, b: Any?): Boolean = when {
        a is Number && b is Number -> kotlin.math.abs(a.toDouble() - b.toDouble()) <= 1e-6
        else -> a?.toString() == b?.toString()
    }

    private fun sameNear(a: Double, b: Double, tol: Double = 2e-3): Boolean =
        kotlin.math.abs(a - b) <= tol

    private fun log2(sb: StringBuilder, line: String) {
        sb.append(line).append('\n')
    }

    private fun bytesOf(pcm: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) bb.putShort(s)
        return bb.array()
    }

    private class VirtualClock {
        var ms: Long = 0L
    }

    private data class Planned(
        val plan: LivePassPlan,
        val decode: LiveWindowDecode,
        val tdS: Double,
        val dueS: Double,
    )

    @Test
    fun diferencialDePontaAPonta() {
        val bundleDir = System.getenv("ASW4B_DIFF_BUNDLE")
        val pcmDir = System.getenv("ASW4B_DIFF_PCM")
        assumeTrue("bundle do diferencial ausente", !bundleDir.isNullOrBlank())
        assumeTrue("PCM selado ausente", !pcmDir.isNullOrBlank())
        val windows = HashMap<String, JSONObject>()
        val cellsById = LinkedHashMap<String, JSONObject>()
        val bundleFiles = File(bundleDir!!).listFiles { f ->
            f.isFile && f.name.startsWith("bundle-asw3") && f.name.endsWith(".json")
        }?.filter {
            it.name == "bundle-asw3e-matriz.json" || it.name == "bundle-asw3e-parar.json" ||
                it.name == "bundle-asw3f-both-parar.json" || it.name == "bundle-asw3f-both-valparar.json"
        }?.sortedBy { it.name } ?: emptyList()
        assumeTrue("nenhum bundle em $bundleDir", bundleFiles.isNotEmpty())
        for (bf in bundleFiles) {
            val j = JSONObject(bf.readText(Charsets.UTF_8))
            val win = j.optJSONObject("windows")
            if (win != null) for (k in win.keys()) windows[k] = win.getJSONObject(k)
            val cells = j.optJSONArray("cells") ?: continue
            for (ci in 0 until cells.length()) {
                val c = cells.getJSONObject(ci)
                val id = c.getString("id")
                if (!cellsById.containsKey(id)) cellsById[id] = c
            }
        }
        val extraWindowsPath = System.getenv("ASW4B_DIFF_EXTRA")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ASW4B_DIFF_EXTRA_WINDOWS")
        if (!extraWindowsPath.isNullOrBlank()) {
            val extra = File(extraWindowsPath)
            if (extra.isFile) {
                val ex = JSONObject(extra.readText(Charsets.UTF_8))
                val ew = ex.optJSONObject("windows")
                if (ew != null) for (k in ew.keys()) windows[k] = ew.getJSONObject(k)
                val ec = ex.optJSONArray("cells")
                if (ec != null) for (i in 0 until ec.length()) {
                    val c = ec.getJSONObject(i)
                    val id = c.getString("id")
                    if (!cellsById.containsKey(id)) cellsById[id] = c
                }
            }
        }
        // índice lógico (audio|model|level|wsMs|weMs) -> decodificação gravada
        val byKey = HashMap<String, JSONObject>()
        for (k in windows.keys) {
            val parts = k.removeSuffix(".json").split("__")
            if (parts.size < 9) continue
            val tail = parts.last().split("_")
            if (tail.size != 2) continue
            byKey["${parts[0]}|${parts[1]}|${parts[2]}|${tail[0]}|${tail[1]}"] = windows.getValue(k)
        }

        val divRefPort = mutableListOf<String>()
        val divTrace = mutableListOf<String>()
        val noTrail = mutableListOf<String>()
        val summary = StringBuilder()
        val agendas = StringBuilder()
        val pinLines = StringBuilder()
        var totalCells = 0
        var cellsOk = 0
        var totalPasses = 0
        var totalNoTrail = 0
        val pcmCache = mutableMapOf<String, ShortArray>()

        val cellFilter = System.getenv("ASW4B_DIFF_CELL")?.takeIf { it.isNotBlank() }
        val onlyNoStop = System.getenv("ASW5E_E2E_ONLY_NO_STOP") == "true"
        for (rawId in cellsById.keys.sorted()) {
            if (cellFilter != null && !rawId.contains(cellFilter)) continue
            val id = rawId
            val cell = cellsById.getValue(rawId)
            val audio = cell.getString("audio")
            val p = cell.getJSONObject("params")
            val model = p.optString("model", "")
            val level = p.optString("level", "SEGMENT")
            val profile = p.optString("profile", "FAST")
            val phaseMs = p.optLong("phaseMs", 0L)
            val stepOverrideS = p.optDouble("stepOverrideS", 0.0).let { if (it.isNaN()) 0.0 else it }
            val stopAtS = if (p.isNull("stopAtS")) null else p.getDouble("stopAtS")
            if (onlyNoStop && stopAtS != null) continue
            val clockMode = p.optString("clockMode", "ASW1")
            val thermalT1S = if (p.isNull("thermalT1S")) null else p.getDouble("thermalT1S")
            val thermalT2S = if (p.isNull("thermalT2S")) null else p.getDouble("thermalT2S")
            val pcm = pcmOf(File(pcmDir!!), audio, pcmCache)
            pinLines.append("$audio\t$id\t${pcm.size}\n")

            val agenda: LiveStreamAgenda
            val agendaLabel: String
            when {
                thermalT1S != null -> { agenda = LiveStreamAgenda.PROFILE; agendaLabel = "EQUILIBRADO" }
                kotlin.math.abs(stepOverrideS) < 1e-9 -> { agenda = LiveStreamAgenda.G0; agendaLabel = "G0" }
                kotlin.math.abs(stepOverrideS - 1.25) < 1e-9 -> { agenda = LiveStreamAgenda.G1; agendaLabel = "G1" }
                kotlin.math.abs(stepOverrideS - 1.75) < 1e-9 -> { agenda = LiveStreamAgenda.G2; agendaLabel = "G2" }
                kotlin.math.abs(stepOverrideS - 2.5) < 1e-9 -> { agenda = LiveStreamAgenda.G3; agendaLabel = "G3" }
                else -> continue
            }

            val missingRef = mutableListOf<String>()
            val missingApp = mutableListOf<String>()

            fun refLookup(ws: Long, we: Long, lvl: String): RefDecodeOut {
                val w = byKey["$audio|$model|$lvl|${ws / 16}|${we / 16}"]
                if (w == null) missingRef.add("${ws / 16}|${we / 16}|$lvl")
                return toRefDecode(w)
            }

            val refDec = object : RefFinalPadDecoder {
                override val telem = mutableListOf<RefTelem>()
                override fun decode(ws: Long, we: Long, declaredLevel: String): RefDecodeOut =
                    refLookup(ws, we, declaredLevel)
                override fun decodePrompt(ws: Long, we: Long, declaredLevel: String, prompt: String?): RefDecodeOut =
                    refLookup(ws, we, declaredLevel)
                override fun decodeFinalPadded(
                    ws: Long,
                    weLogical: Long,
                    declaredLevel: String,
                    prompt: String?,
                    padSamples: Long,
                    padDecode: (Long, Long, String, String?) -> RefDecodeOut,
                ): RefDecodeOut = refLookup(ws, weLogical + padSamples, declaredLevel)
                override fun close() {}
            }

            val padDecode: ((Long, Long, String, String?) -> RefDecodeOut)? = { ws, we, lvl, _ ->
                refDec.decodeFinalPadded(ws, we, lvl, null, 4800L) { _, _, _, _ ->
                    RefDecodeOut(emptyList(), emptyList(), emptyList())
                }
            }
            // Células ASW4/ASW3E não são rota HTP (são cpp-large/cpp-tiny com
            // relógio R1). O teto de 12 s da rota HTP é exercitado no teste
            // dedicado ASW5E; aqui o diferencial rodado é o de 16 s original.
            // A prova ASW5E pode rodar o mesmo diferencial com teto e sem as
            // células de Parar (o modelo de 250 ms do Parar é validado no
            // teste focal do LiveStreamSession).
            val routeCapMs: Long? = System.getenv("ASW5E_E2E_ROUTE_CAP_MS")
                ?.toLongOrNull()?.takeIf { it > 0L }
            val ref = refReplay(
                pcmSamples = pcm.size.toLong(),
                profile = profile,
                declaredLevel = level,
                decoder = refDec,
                pcm = pcm,
                phaseMs = phaseMs,
                stepOverrideS = stepOverrideS,
                arm = "B0",
                stopAtS = stopAtS,
                clockMode = clockMode,
                thermalT1S = thermalT1S,
                thermalT2S = thermalT2S,
                finalPadSamples = 4800L,
                finalPadDecode = padDecode,
                routeCapMs = routeCapMs,
            )
            val refTerminal = refFinalize(ref.st, pendingSpool = 0L)
            val refExp = refExportRecord(ref.st, refTerminal)
            val refBound = if (stopAtS != null) minOf(pcm.size.toLong(), (stopAtS * 16000).toLong()) else pcm.size.toLong()
            val refFinal = refFinalMap(ref.st, refExp, refTerminal, ref.ledger.gaps(0L, refBound).size, ref.ledger.repeatedSamples())

            // ---- lado APP: caminho de produção com relógio virtual e decoder falso ----
            val clock = VirtualClock()
            val cost4 = asw3eTdec(clockMode, profile, 4.0)
            val session = LiveStreamSession(
                generation = 1,
                profile = if (agenda == LiveStreamAgenda.PROFILE) LiveCadenceProfile.BALANCED else LiveCadenceProfile.FAST,
                route = LiveRouteCost((cost4 * 1000.0).toLong(), "relógio virtual do diferencial", routeCapMs),
                agenda = agenda,
                level = level,
                phaseMs = phaseMs,
                tailPadMs = 300L,
                initialTdecHatS = cost4,
            )
            val clockIf = LiveStreamClock { clock.ms }
            session.attach(clockIf) {
                if (agenda == LiveStreamAgenda.PROFILE && thermalT1S != null && clock.ms >= (thermalT1S * 1000.0).toLong()) {
                    LiveThermalReading(skinC = 47.0, thermalStatus = 0, source = "sensor")
                } else {
                    LiveThermalReading.unavailable()
                }
            }

            fun appLookup(wsSample: Long, weSample: Long, lvl: String): LiveWindowDecode {
                val w = byKey["$audio|$model|$lvl|${wsSample / 16}|${weSample / 16}"]
                if (w == null) missingApp.add("${wsSample / 16}|${weSample / 16}|$lvl")
                return toAppDecode(w)
            }

            // LiveWindowDecoder do app (decodificador falso por cacheKey).
            val appDecoder = LiveWindowDecoder { wsSample, weSample, lvl, padSamples ->
                appLookup(wsSample, weSample + padSamples, lvl)
            }

            val pcmBytes = bytesOf(pcm)
            val totalSamples = pcm.size.toLong()
            val durationS = pcm.size / 16000.0
            var fed = 0L
            fun feedTo(samples: Long) {
                val upto = minOf(totalSamples, maxOf(0L, samples))
                if (upto > fed) {
                    session.writePcm16(pcmBytes.copyOfRange((fed * 2).toInt(), (upto * 2).toInt()))
                    fed = upto
                }
            }

            var t = 0.0
            var pending: Planned? = null
            var stopIssued = false
            fun finishPending(pl: Planned) {
                pending = null
                clock.ms = (pl.dueS * 1000.0).toLong()
                session.onPassCompleted(pl.plan, pl.decode, pl.tdS)
            }

            var iteracoes = 0
            while ((t < durationS || (stopAtS != null && !session.isFinalApplied())) && iteracoes++ < 100000) {
                t += 0.25
                val tickMs = (t * 1000.0).toLong()
                // firePendings(t): conclusões devidas antes da decisão deste tique
                pending?.let { pl ->
                    if (pl.dueS <= t + 1e-9) finishPending(pl)
                }
                clock.ms = tickMs
                val captured = minOf(totalSamples, (t * 16000.0).toLong())
                feedTo(captured)
                if (stopAtS != null && !stopIssued && t >= stopAtS - 1e-9) {
                    session.requestStop(tickMs)
                    stopIssued = true
                }
                clock.ms = tickMs
                val plan = session.onTick()
                if (plan != null) {
                    val decode = appDecoder.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
                    // O harness de referência modela o custo do bloco de catch-up
                    // pelo catchWinMs (não pelo comprimento real do bloco): a
                    // mesma regra aqui é o que mantém a agenda idêntica.
                    val td = if (plan.catchUp) {
                        val catchWinMs = minOf(32000L, 12000L + session.committer.state.ceilingDeferEpisode * 2000L)
                        asw3eTdec(clockMode, profile, catchWinMs / 1000.0)
                    } else {
                        asw3eTdec(clockMode, profile, (plan.weSample - plan.wsSample) / 16000.0)
                    }
                    pending = Planned(plan, decode, tdS = td, dueS = t + td)
                    if (stopAtS != null && plan.reason == Reason.FINAL_STOP) {
                        // ASW5E §2.1 — final encadeada: fecha cada elo no relógio
                        // virtual e agenda o próximo até finalApplied.
                        pending?.let { finishPending(it) }
                        var guardFinal = 0
                        while (!session.isFinalApplied() && guardFinal++ < 200) {
                            val np = session.onTick() ?: break
                            val nd = appDecoder.decode(np.wsSample, np.weSample, np.level, np.padSamples)
                            val ntd = if (np.catchUp) {
                                val cw = minOf(32000L, 12000L + session.committer.state.ceilingDeferEpisode * 2000L)
                                asw3eTdec(clockMode, profile, cw / 1000.0)
                            } else {
                                asw3eTdec(clockMode, profile, (np.weSample - np.wsSample) / 16000.0)
                            }
                            clock.ms += (ntd * 1000.0).toLong()
                            session.onPassCompleted(np, nd, ntd)
                        }
                        break
                    }
                }
            }
            // firePendings(Double.MAX_VALUE)
            pending?.let { finishPending(it) }
            if (stopAtS == null) {
                feedTo(totalSamples)
                clock.ms = (t * 1000.0).toLong()
                session.beginEofDrain((t * 1000.0).toLong())
                var guard = 0
                while (guard++ < 1000) {
                    val dp = session.nextDrainPlan() ?: break
                    val decode = appDecoder.decode(dp.wsSample, dp.weSample, dp.level, dp.padSamples)
                    session.completeDrain(dp, decode)
                }
            }
            val appReceipt = session.finalize()
            val appTerminal = session.terminalOrNull()?.wire ?: "ERROR"
            val appState = session.committer.state
            val appExp = exportRecord(appState, appTerminal)
            val appFinal = appFinalMap(
                session, appTerminal, appExp,
                coverageGaps = appReceipt.coverageGap,
                repeatedSamples = session.buffer.repeatedSamples(),
            )

            // ---- comparação ----
            var ok = true
            val cellDivs = mutableListOf<String>()
            fun note(msg: String) {
                ok = false
                cellDivs.add(msg)
                divRefPort.add("$id: $msg")
            }
            if (ref.traces.size != session.traces.size) {
                note("passadas ref=${ref.traces.size} app=${session.traces.size}")
            }
            // compara o prefixo comum mesmo com contagens diferentes (menor contraexemplo)
            val common = minOf(ref.traces.size, session.traces.size)
            for (i in 0 until common) {
                val rt = ref.traces[i]
                val at = session.traces[i]
                val am = traceMap(at)
                val rm = refTraceMap(rt)
                for (k in DIFF_TRACE_KEYS) {
                    if (!same(rm[k], am[k])) note("pass=$i campo=$k ref=${rm[k]} app=${am[k]}")
                }
                if (!sameNear(rt.decodeStartS, at.scheduledMs / 1000.0)) {
                    note("pass=$i instante ref=${rt.decodeStartS} app=${at.scheduledMs / 1000.0}")
                }
                val ra = ref.after[i]
                if (ra.committed != am["afterCommitted"] || ra.forced != am["afterForced"] ||
                    ra.provisional != am["afterProvisional"] || ra.pendingDiv != at.pendingDiv
                ) {
                    note(
                        "pass=$i after ref=(${ra.committed}|${ra.forced}|${ra.provisional}|${ra.pendingDiv}) " +
                            "app=(${at.committedText}|${at.forcedText}|${at.provisionalText}|${at.pendingDiv})"
                    )
                }
            }
            for (k in ALL_FINAL_KEYS) {
                if (!same(refFinal[k], appFinal[k])) note("fim campo=$k ref=${refFinal[k]} app=${appFinal[k]}")
            }
            val missing = missingRef.isNotEmpty() || missingApp.isNotEmpty()
            if (missing) {
                val sameMissing = missingRef.toSet() == missingApp.toSet()
                totalNoTrail += 1
                noTrail.add("$id ref_missing=${missingRef.size} app_missing=${missingApp.size} iguais=$sameMissing app_sample=${missingApp.take(4)} ref_sample=${missingRef.take(4)}")
                if (!sameMissing) note("janelas ausentes divergentes ref=${missingRef.take(4)} app=${missingApp.take(4)}")
            }
            totalCells += 1
            totalPasses += ref.traces.size
            if (ok && !missing) cellsOk++
            if (ok) cellDivs.clear()
            summary.append(
                "$agendaLabel\t$id\tref_pass=${ref.traces.size}\tapp_pass=${session.traces.size}" +
                    "\tmissing_ref=${missingRef.size}\tmissing_app=${missingApp.size}\tok=$ok\n"
            )
            // agendas comparadas: sequência ws/we/motivo/instante
            agendas.append("== $agendaLabel | $id | stop=$stopAtS | phase=$phaseMs | clock=$clockMode\n")
            val n = minOf(ref.traces.size, session.traces.size)
            for (i in 0 until n) {
                val rt = ref.traces[i]
                val at = session.traces[i]
                agendas.append(
                    "  ${i}\tref=${rt.wsMs}-${rt.weMs}/${rt.reason}@${rt.decodeStartS}" +
                        "\tapp=${at.wsMs}-${at.weMs}/${at.reason}@${at.scheduledMs / 1000.0}\n"
                )
            }
        }
        if (divTrace.isNotEmpty()) summary.append("TRACE_DIV ${divTrace.size}\n")
        summary.append(
            "TOTAL: celulas=$totalCells ok=$cellsOk passadas=$totalPasses " +
                "divergencias=${divRefPort.size} sem_trilha=$totalNoTrail\n"
        )
        println(summary.toString())
        if (divRefPort.isNotEmpty()) println("CONTRAEXEMPLOS:\n" + divRefPort.take(25).joinToString("\n"))

        val outDir = System.getenv("ASW4B_DIFF_OUT")
        if (!outDir.isNullOrBlank()) {
            val dir = File(outDir)
            dir.mkdirs()
            File(dir, "diferencial-resumo.txt").writeText(summary.toString(), Charsets.UTF_8)
            File(dir, "diferencial-divergencias.txt").writeText(divRefPort.joinToString("\n"), Charsets.UTF_8)
            File(dir, "diferencial-sem-trilha.txt").writeText(noTrail.joinToString("\n"), Charsets.UTF_8)
            File(dir, "agendas-comparadas.txt").writeText(agendas.toString(), Charsets.UTF_8)
        }
        assertTrue(
            "diferencial de ponta a ponta com ${divRefPort.size} divergências:\n" +
                divRefPort.take(30).joinToString("\n"),
            divRefPort.isEmpty(),
        )
    }

    // ------------------------- conversões -------------------------

    private fun toRefDecode(w: JSONObject?): RefDecodeOut {
        if (w == null) return RefDecodeOut(emptyList(), emptyList(), emptyList())
        val words = w.getJSONArray("words")
        fun segs(name: String): List<RefSegmentTime> {
            val a = w.optJSONArray(name) ?: return emptyList()
            return List(a.length()) { i ->
                val s = a.getJSONObject(i)
                RefSegmentTime(s.getString("text"), s.getDouble("t0"), s.getDouble("t1"))
            }
        }
        return RefDecodeOut(
            words = List(words.length()) { words.getString(it) },
            segments = segs("segments"),
            wordTimes = segs("wordTimes"),
        )
    }

    private fun toAppDecode(w: JSONObject?): LiveWindowDecode {
        if (w == null) return LiveWindowDecode()
        val words = w.getJSONArray("words")
        fun segs(name: String): List<SegmentTime> {
            val a = w.optJSONArray(name) ?: return emptyList()
            return List(a.length()) { i ->
                val s = a.getJSONObject(i)
                SegmentTime(s.getString("text"), s.getDouble("t0"), s.getDouble("t1"))
            }
        }
        return LiveWindowDecode(
            words = List(words.length()) { words.getString(it) },
            segments = segs("segments"),
            wordTimes = segs("wordTimes"),
        )
    }

    private fun traceMap(t: LiveStreamTrace): Map<String, Any?> = linkedMapOf(
        "seq" to t.seq, "wsMs" to t.wsMs, "weMs" to t.weMs, "reason" to t.reason.name,
        "kCommit" to t.result.kCommit, "trimMs" to t.result.trim?.div(16L), "stall" to t.result.stall,
        "level" to t.result.level, "windowS" to (t.weSample - t.wsSample) / 16000.0,
        "committedCount" to t.committedCount, "provisionalCount" to t.provisionalCount,
        "deltaText" to t.result.delta.joinToString(" "), "ratio" to t.result.ratio,
        "cutAmb" to t.result.cutAmbiguous, "poolSize" to t.result.bridgePoolSize,
        "bridgeCut" to t.result.bridgeCut,
        "afterCommitted" to t.committedText, "afterForced" to t.forcedText,
        "afterProvisional" to t.provisionalText,
    )

    private fun refTraceMap(t: sig2.asw1.ReplayTrace): Map<String, Any?> = linkedMapOf(
        "seq" to t.seq, "wsMs" to t.wsMs, "weMs" to t.weMs, "reason" to t.reason,
        "kCommit" to t.kCommit, "trimMs" to t.trimMs, "stall" to t.stall,
        "level" to t.level, "windowS" to t.windowS,
        "committedCount" to t.committedCount, "provisionalCount" to t.provisionalCount,
        "deltaText" to t.deltaText, "ratio" to t.ratio,
        "cutAmb" to t.cutAmb, "poolSize" to t.poolSize, "bridgeCut" to t.bridgeCut,
    )

    private fun refFinalMap(
        st: sig2.asw1.StreamState,
        exp: sig2.asw1.ExportRecord,
        terminal: String,
        coverageGaps: Int,
        repeatedSamples: Long,
    ): Map<String, Any?> = linkedMapOf(
        "terminal" to terminal,
        "terminalCount" to st.terminalCount,
        "committedText" to exp.committedText,
        "forcedText" to exp.unconfirmedForcedText,
        "provisionalAtExport" to exp.provisionalText,
        "committedWords" to st.committed.size,
        "forcedWords" to st.forced.size,
        "unresolvedDropped" to st.unresolvedDropped,
        "lostSamples" to st.lostSamples,
        "loopGuardHeld" to st.loopGuardHeld,
        "presenceHeldWords" to st.presenceHeldWords,
        "holdCeilingSeparatedWords" to st.holdCeilingSeparatedWords,
        "ceilingDumpedWords" to st.ceilingDumpedWords,
        "finalPrefixReemitDropped" to st.finalPrefixReemitDropped,
        "schedSeparatedWords" to st.schedSeparatedWords,
        "forcedEvents" to st.forcedEvents,
        "discardedOverSilence" to st.discardedOverSilence,
        "integral" to exp.integral,
        "everForced" to st.everForced,
        "closureWithoutTimes" to st.closureWithoutTimes,
        "ambiguousBridge" to st.ambiguousBridge,
        "ceilingBlockedFinal" to st.ceilingBlocked,
        "loopSuspect" to st.loopSuspect,
        "nonSpeechFiltered" to st.nonSpeechFiltered,
        "revisedBySubstitution" to st.revisedBySubstitution,
        "segEdgeOvershoot" to st.segEdgeOvershoot,
        "unresolvedExit" to st.unresolvedExit,
        "unresolvedClosurePending" to st.unresolvedClosurePending,
        "unresolvedClosureTail" to st.unresolvedClosureTail,
        "unresolvedFinalizeCount" to st.unresolvedFinalizeCount,
        "dupSpanDropped" to st.dupSpanDropped,
        "discardedOverSilenceClosure" to st.discardedOverSilenceClosure,
        "discardedOverSilenceExit" to st.discardedOverSilenceExit,
        "discardedOverSilenceEmpty" to st.discardedOverSilenceEmpty,
        "loopGuardRewritten" to st.loopGuardRewritten,
        "loopHeldFromRepeat" to st.loopHeldFromRepeat,
        "unresolvedLoopHeld" to st.unresolvedLoopHeld,
        "presenceDeferred" to st.presenceDeferred,
        "dupCommitDropped" to st.dupCommitDropped,
        "schedDupSkipped" to st.schedDupSkipped,
        "schedSepIneligible" to st.schedSepIneligible,
        "healedCount" to st.healedCount,
        "discardedWithEvidence" to st.discardedWithEvidence,
        "criticalWatchesAtEnd" to st.criticalWatches.size,
        "stallFinal" to st.stall,
        "coverageGaps" to coverageGaps,
        "repeatedSamples" to repeatedSamples,
    )

    private fun appFinalMap(
        session: LiveStreamSession,
        terminal: String,
        exp: ExportRecord,
        coverageGaps: Int,
        repeatedSamples: Long,
    ): Map<String, Any?> {
        val st = session.committer.state
        return linkedMapOf(
            "terminal" to terminal,
            "terminalCount" to st.terminalCount,
            "committedText" to exp.committedText,
            "forcedText" to exp.unconfirmedForcedText,
            "provisionalAtExport" to exp.provisionalText,
            "committedWords" to st.committed.size,
            "forcedWords" to st.forced.size,
            "unresolvedDropped" to st.unresolvedDropped,
            "lostSamples" to st.lostSamples,
            "loopGuardHeld" to st.loopGuardHeld,
            "presenceHeldWords" to st.presenceHeldWords,
            "holdCeilingSeparatedWords" to st.holdCeilingSeparatedWords,
        "ceilingDumpedWords" to st.ceilingDumpedWords,
        "finalPrefixReemitDropped" to st.finalPrefixReemitDropped,
            "schedSeparatedWords" to st.schedSeparatedWords,
            "forcedEvents" to st.forcedEvents,
            "discardedOverSilence" to st.discardedOverSilence,
            "integral" to exp.integral,
            "everForced" to st.everForced,
            "closureWithoutTimes" to st.closureWithoutTimes,
            "ambiguousBridge" to st.ambiguousBridge,
            "ceilingBlockedFinal" to st.ceilingBlocked,
            "loopSuspect" to st.loopSuspect,
            "nonSpeechFiltered" to st.nonSpeechFiltered,
            "revisedBySubstitution" to st.revisedBySubstitution,
            "segEdgeOvershoot" to st.segEdgeOvershoot,
            "unresolvedExit" to st.unresolvedExit,
            "unresolvedClosurePending" to st.unresolvedClosurePending,
            "unresolvedClosureTail" to st.unresolvedClosureTail,
            "unresolvedFinalizeCount" to st.unresolvedFinalizeCount,
            "dupSpanDropped" to st.dupSpanDropped,
            "discardedOverSilenceClosure" to st.discardedOverSilenceClosure,
            "discardedOverSilenceExit" to st.discardedOverSilenceExit,
            "discardedOverSilenceEmpty" to st.discardedOverSilenceEmpty,
            "loopGuardRewritten" to st.loopGuardRewritten,
            "loopHeldFromRepeat" to st.loopHeldFromRepeat,
            "unresolvedLoopHeld" to st.unresolvedLoopHeld,
            "presenceDeferred" to st.presenceDeferred,
            "dupCommitDropped" to st.dupCommitDropped,
            "schedDupSkipped" to st.schedDupSkipped,
            "schedSepIneligible" to st.schedSepIneligible,
            "healedCount" to st.healedCount,
            "discardedWithEvidence" to st.discardedWithEvidence,
            "criticalWatchesAtEnd" to st.criticalWatches.size,
            "stallFinal" to st.stall,
            "coverageGaps" to coverageGaps,
            "repeatedSamples" to repeatedSamples,
        )
    }

    private val ALL_FINAL_KEYS = DIFF_FINAL_KEYS + listOf(
        "unresolvedExit", "unresolvedClosurePending", "unresolvedClosureTail",
        "unresolvedFinalizeCount",
    )
}
