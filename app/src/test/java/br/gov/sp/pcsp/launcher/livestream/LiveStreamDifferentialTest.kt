package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * ASW4 — **teste diferencial** núcleo de referência × `LiveStreamCommitter`
 * portado, sobre as **mesmas trilhas de passadas gravadas** dos recibos selados.
 *
 * Os dois lados rodam o MESMO harness (cópia verbatim) com as MESMAS
 * decodificações gravadas e o MESMO PCM:
 * - referência: `app/src/test/java/sig2/asw1/` (núcleo `core-fix2` original);
 * - porte: `app/src/main/.../livestream/` (cópia portada).
 *
 * Exigência (ESPEC §3.2): retrato idêntico campo a campo — fim e passada a
 * passada. Qualquer divergência vira o menor contraexemplo. Além disso o
 * relatório registra onde a referência C1+C2+C3 difere do recibo selado antigo
 * (a reconciliação das rodadas anteriores).
 *
 * Sem `ASW4_DIFF_BUNDLE` o teste é pulado por `Assumptions` (declarado no
 * relatório); no gate de entrega roda com o bundle em
 * `E:\SIG-whisper-testes\ASW4-PORTE\diff\bundle`.
 */
class LiveStreamDifferentialTest {

    private fun pcmOf(dir: File, audio: String, cache: MutableMap<String, ShortArray>): ShortArray =
        cache.getOrPut(audio) {
            val bytes = Files.readAllBytes(File(dir, "$audio.pcm").toPath())
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val out = ShortArray(bytes.size / 2)
            for (i in out.indices) out[i] = bb.short
            out
        }

    private fun cellParams(p: JSONObject): DiffCell = DiffCell(
        profile = p.getString("profile"),
        level = p.getString("level"),
        arm = p.optString("arm", "B0"),
        phaseMs = p.optLong("phaseMs", 0L),
        stepOverrideS = p.optDouble("stepOverrideS", 0.0).let { if (it.isNaN()) 0.0 else it },
        stopAtS = if (p.isNull("stopAtS")) null else p.getDouble("stopAtS"),
        clockMode = p.optString("clockMode", "ASW1"),
        thermalT1S = if (p.isNull("thermalT1S")) null else p.getDouble("thermalT1S"),
        thermalT2S = if (p.isNull("thermalT2S")) null else p.getDouble("thermalT2S"),
        padSamples = p.optLong("padSamples", 0L),
    )

    private fun same(a: Any?, b: Any?): Boolean = when {
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        else -> a?.toString() == b?.toString()
    }

    @Test
    fun diferencialReferenciaPorteSobreTrilhasSeladas() {
        val bundleDir = System.getenv("ASW4_DIFF_BUNDLE")
        val pcmDir = System.getenv("ASW4_DIFF_PCM")
        assumeTrue("bundle do diferencial ausente (fora da prova de PC)", !bundleDir.isNullOrBlank())
        assumeTrue("PCM selado ausente", !pcmDir.isNullOrBlank())
        val files = File(bundleDir).listFiles { f -> f.isFile && f.name.startsWith("bundle-") && f.name.endsWith(".json") }
            ?.sortedBy { it.name } ?: emptyList()
        assumeTrue("nenhum bundle em $bundleDir", files.isNotEmpty())

        val pcmCache = mutableMapOf<String, ShortArray>()
        val divRefPort = mutableListOf<String>()
        val divGap = mutableListOf<String>()
        val divRefSealed = mutableListOf<String>()
        val summary = StringBuilder()
        var totalCells = 0
        var totalCellsOk = 0
        var totalPasses = 0

        for (bf in files) {
            val j = JSONObject(bf.readText(Charsets.UTF_8))
            val set = j.optString("set", bf.name)
            val winObj = j.getJSONObject("windows")
            // índice lógico (audio|model|level|wsMs|weMs) -> JSON da janela
            val byKey = HashMap<String, JSONObject>()
            for (k in winObj.keys()) {
                val parts = k.removeSuffix(".json").split("__")
                if (parts.size < 9) continue
                val tail = parts.last().split("_")
                if (tail.size != 2) continue
                byKey["${parts[0]}|${parts[1]}|${parts[2]}|${tail[0]}|${tail[1]}"] = winObj.getJSONObject(k)
            }
            val cells = j.getJSONArray("cells")
            var cellsOk = 0
            var refSealedDiffCells = 0
            for (ci in 0 until cells.length()) {
                val cell = cells.getJSONObject(ci)
                val id = cell.getString("id")
                val audio = cell.getString("audio")
                val p = cell.getJSONObject("params")
                val model = p.optString("model", "")
                val pcm = pcmOf(File(pcmDir), audio, pcmCache)
                val params = cellParams(p)
                val lookup: (Long, Long, String) -> JSONObject? = { wsMs, weMs, lvl ->
                    byKey["$audio|$model|$lvl|$wsMs|$weMs"]
                }
                val ref = runRefReplay(params, pcm, lookup)
                val port = runPortReplay(params, pcm, lookup)

                // (1) referência x porte — a exigência
                var ok = true
                if (ref.failures.isNotEmpty() || port.failures.isNotEmpty()) {
                    if (ref.failures == port.failures) {
                        // mesma janela ausente dos DOIS lados: lacuna de fixture, não de decisão
                        divGap.add("$set/$id janelas ausentes nos dois lados: ${ref.failures.take(3)}")
                        ok = false
                    } else {
                        divRefPort.add("$set/$id janela gravada ausente: ref=${ref.failures.take(3)} porte=${port.failures.take(3)}")
                        ok = false
                    }
                }
                if (ref.traces.size != port.traces.size) {
                    divRefPort.add("$set/$id passadas ref=${ref.traces.size} porte=${port.traces.size}")
                    ok = false
                } else {
                    for (ti in ref.traces.indices) {
                        for (k in DIFF_TRACE_KEYS) {
                            val a = ref.traces[ti][k]
                            val b = port.traces[ti][k]
                            if (!same(a, b)) {
                                divRefPort.add("$set/$id pass=$ti campo=$k ref=$a porte=$b")
                                ok = false
                            }
                        }
                    }
                }
                for (k in DIFF_FINAL_KEYS) {
                    val a = ref.final[k]
                    val b = port.final[k]
                    if (!same(a, b)) {
                        divRefPort.add("$set/$id fim campo=$k ref=$a porte=$b")
                        ok = false
                    }
                }
                if (ok) cellsOk++
                totalCells++
                totalPasses += ref.traces.size

                // (2) referência atual x recibo selado (informativo: reconciliação das rodadas)
                val eFin = cell.optJSONObject("expected")
                if (eFin != null) {
                    for (k in DIFF_FINAL_KEYS) {
                        if (!eFin.has(k) || eFin.isNull(k)) continue
                        if (!same(eFin.get(k), ref.final[k])) {
                            divRefSealed.add("$set/$id selado!=ref fim campo=$k selado=${eFin.get(k)} ref=${ref.final[k]}")
                            refSealedDiffCells++
                            break
                        }
                    }
                }
            }
            totalCellsOk += cellsOk
            summary.append("$set: referencia==porte em $cellsOk/${cells.length()} celulas; selado!=ref em $refSealedDiffCells celulas (reclassificacao C1/C2/C3 ou fixture)\n")
        }
        summary.append("TOTAL: celulas=$totalCellsOk/$totalCells passadas=$totalPasses divergencias_ref_porte=${divRefPort.size} celulas_sem_trilha=${divGap.size} celulas_selado_difere=${divRefSealed.size}\n")
        println(summary)
        if (divRefPort.isNotEmpty()) println("CONTRAEXEMPLOS:\n" + divRefPort.take(20).joinToString("\n"))

        val outDir = System.getenv("ASW4_DIFF_OUT")
        if (!outDir.isNullOrBlank()) {
            File(outDir).mkdirs()
            File(outDir, "diferencial-resumo.txt").writeText(summary.toString(), Charsets.UTF_8)
            File(outDir, "diferencial-ref-porte.txt").writeText(divRefPort.joinToString("\n"), Charsets.UTF_8)
            File(outDir, "diferencial-ref-selado.txt").writeText(divRefSealed.joinToString("\n"), Charsets.UTF_8)
            File(outDir, "diferencial-sem-trilha.txt").writeText(divGap.joinToString("\n"), Charsets.UTF_8)
        }
        assertTrue(
            "diferencial referencia x porte com ${divRefPort.size} divergencias:\n" + divRefPort.take(25).joinToString("\n"),
            divRefPort.isEmpty(),
        )
    }
}
