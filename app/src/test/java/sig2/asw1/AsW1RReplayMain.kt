/*
 * ASW4 - ORACULO DE REFERENCIA (so teste): copia VERBATIM da linha PC.
 * Origem: core-fix2\AsW1RReplayMain.kt
 * SHA-256: B7F76B95643FE5287E3392B60D2B095DEE81FBFFBD25A2CF788359A42B270851
 * Nenhuma regra alterada; serve para o teste diferencial rodar o nucleo de referencia.
 */
package sig2.asw1

/**
 * ASW1R (isolado, so PC) -- replay em janela deslizante com decodificador REAL
 * injetado no nucleo Kotlin/JVM REVISADO (acordo local). Diferencas vs ASW2:
 * cache de fixtures reais por (audio,motor/modelo,nivel,ws,we) em disco
 * (hit = saida congelada; miss = inferencia nova registrada), wordTimes do
 * motor repassados ao nucleo, VAD adaptativo com piso de ruido, e filtro de
 * segmentos SEM descarte por overshoot de t1 (o nucleo valida/clampa).
 *
 * Espelha o laco de simulate() (governador, janelas, catch-up, dreno,
 * publicacao so no fim do decode virtual) trocando:
 *  - a "verdade" sintetica pelo PCM real (16 kHz mono s16le) do --pcm;
 *  - o decoder sintetico por um decodificador real externo por janela:
 *      --decoder whisper-cli : binario whisper.cpp local (CPU) por janela;
 *      --decoder onnx-daemon : processo Python persistente (ONNX Runtime,
 *                              pacote tiny) servindo janelas sob demanda.
 *  - a evidencia de silencio vazia por detector deterministico de energia
 *    (janelas de 20 ms, RMS < -45 dBFS, corridas >= 240 ms) sobre o PCM real.
 *
 * Relogios: o agendador corre no relogio VIRTUAL dos perfis FAST/SLOW da
 * ASW1 (tdec = 0.35+0.05*janela / 0.9+0.30*janela; passo do Governor).
 * O tempo de parede do PC por chamada ao decodificador e telemetria de
 * host (wallMs), NUNCA apresentado como latencia de aparelho.
 *
 * Saida: JSON unico (--out) com textos committed/forced exportados pelo
 * nucleo, trilha por passe, telemetria e contadores do StreamState.
 */
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files

// ---------------- decodificadores reais ----------------

data class Asw2Telem(
    val seq: Int, val wsMs: Long, val weMs: Long, val wallMs: Long,
    val declaredLevel: String, val nWords: Int, val nSegs: Int,
    val wordFallback: Boolean, val rc: Int, val note: String,
    val fromCache: Boolean = false, val nWordTimes: Int = 0,
    // ASW1Y (so no harness de decode): braco, prompt exato, regra, parametros e chave de cache
    val arm: String = "", val prompt: String = "", val promptRule: String = "",
    val params: String = "", val cacheKey: String = "",
)

data class DecodeOut(
    val words: List<String>,
    val segments: List<SegmentTime>,
    val wordTimes: List<SegmentTime> = emptyList(),
)

interface Asw2Decoder {
    fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut
    // ASW1Y: decode com prompt textual opcional (B1). Implementacoes que nao
    // suportam prompt ignoram o parametro (ONNX fica NAO_MEDIDO para B1).
    fun decodePrompt(ws: Long, we: Long, declaredLevel: String, prompt: String?): DecodeOut =
        decode(ws, we, declaredLevel)
    val telem: MutableList<Asw2Telem>
    fun close()
}

fun asw1rCacheFileName(keyPrefix: String, ws: Long, we: Long): String =
    keyPrefix + "__" + (ws / 16) + "_" + (we / 16) + ".json"

fun asw1rTriplesJson(list: List<SegmentTime>): String =
    list.joinToString(",") { "{\"t0\":" + it.t0Ms.toLong() + ",\"t1\":" + it.t1Ms.toLong() + ",\"text\":\"" + asw2JsonEscape(it.text) + "\"}" }

fun asw1rWriteCache(f: File, keyPrefix: String, ws: Long, we: Long, origin: String, out: DecodeOut) {
    f.parentFile?.mkdirs()
    val txt = "{\"key\":\"" + asw2JsonEscape(keyPrefix) + "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (we / 16) +
        ",\"origin\":\"" + origin + "\",\"words\":[" +
        out.words.joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" } +
        "],\"segments\":[" + asw1rTriplesJson(out.segments) +
        "],\"wordTimes\":[" + asw1rTriplesJson(out.wordTimes) + "]}"
    f.writeText(txt, Charsets.UTF_8)
}

fun asw1rUnescape(s: String): String {
    val sb = StringBuilder(); var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '\\' && i + 1 < s.length) {
            when (s[i + 1]) {
                '"' -> { sb.append('"'); i += 2 }
                '\\' -> { sb.append('\\'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                'u' -> {
                    if (i + 5 < s.length) { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6 } else { sb.append(c); i++ }
                }
                else -> { sb.append(s[i + 1]); i += 2 }
            }
        } else { sb.append(c); i++ }
    }
    return sb.toString()
}

fun asw1rParseTriples(section: String): List<SegmentTime> {
    val re = Regex("""\{"t0"\s*:\s*(-?\d+)\s*,\s*"t1"\s*:\s*(-?\d+)\s*,\s*"text"\s*:\s*"((?:[^"\\]|\\.)*)"\}""")
    return re.findAll(section).map { SegmentTime(asw1rUnescape(it.groupValues[3]), it.groupValues[1].toDouble(), it.groupValues[2].toDouble()) }.toList()
}

fun asw1rReadCache(f: File): DecodeOut? {
    if (!f.exists()) return null
    return try {
        val txt = f.readText(Charsets.UTF_8)
        val wRe = Regex("""\"words\"\s*:\s*\[(.*?)]\s*,\s*\"segments\"""", RegexOption.DOT_MATCHES_ALL)
        val wm = wRe.find(txt) ?: return null
        val sRe = Regex("""\"((?:[^"\\]|\\.)*)\"""")
        val words = sRe.findAll(wm.groupValues[1]).map { asw1rUnescape(it.groupValues[1]) }.toList()
        val segIdx = txt.indexOf("\"segments\"")
        val wtIdx = txt.indexOf("\"wordTimes\"")
        val segs = if (segIdx >= 0) asw1rParseTriples(txt.substring(segIdx, if (wtIdx > segIdx) wtIdx else txt.length)) else emptyList()
        val wts = if (wtIdx >= 0) asw1rParseTriples(txt.substring(wtIdx)) else emptyList()
        DecodeOut(words, segs, wts)
    } catch (e: Exception) { null }
}

/** Cache de fixtures reais: hit devolve a saida congelada; miss roda o decoder
 *  real, grava a fixture e registra (origin=NEW-INFERENCE) no indice. */
class CacheDecoder(
    private val inner: Asw2Decoder,
    private val cacheDir: File,
    private val keyPrefix: String,
) : Asw2Decoder {
    override val telem: MutableList<Asw2Telem> get() = inner.telem
    override fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut {
        val f = File(cacheDir, asw1rCacheFileName(keyPrefix, ws, we))
        val hit = asw1rReadCache(f)
        if (hit != null) {
            inner.telem.add(Asw2Telem(inner.telem.size, ws / 16, we / 16, 0, declaredLevel, hit.words.size, hit.segments.size, false, 0, "CACHE", true, hit.wordTimes.size))
            return hit
        }
        val out = inner.decode(ws, we, declaredLevel)
        asw1rWriteCache(f, keyPrefix, ws, we, "NEW-INFERENCE", out)
        File(cacheDir, "cache-index.jsonl").appendText(
            "{\"key\":\"" + asw2JsonEscape(keyPrefix) + "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (we / 16) +
                ",\"origin\":\"NEW-INFERENCE\",\"nWords\":" + out.words.size + ",\"nSegs\":" + out.segments.size +
                ",\"nWordTimes\":" + out.wordTimes.size + "}\n", Charsets.UTF_8)
        return out
    }
    override fun close() { inner.close() }
}

fun asw2WriteWav(pcm: ShortArray, ws: Long, we: Long, out: File) {
    val n = (we - ws).toInt().coerceAtLeast(0)
    val data = ByteArray(n * 2)
    for (i in 0 until n) {
        val v = pcm[(ws + i).toInt()].toInt()
        data[2 * i] = (v and 0xFF).toByte()
        data[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
    }
    out.parentFile?.mkdirs()
    // WAV PCM16 mono 16kHz minimo (44B)
    val hdr = ByteArray(44)
    fun le32(b: ByteArray, off: Int, v: Int) { for (k in 0..3) b[off + k] = ((v shr (8 * k)) and 0xFF).toByte() }
    fun le16(b: ByteArray, off: Int, v: Int) { b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte() }
    fun tag(b: ByteArray, off: Int, s: String) { for (k in s.indices) b[off + k] = s[k].code.toByte() }
    tag(hdr, 0, "RIFF"); le32(hdr, 4, 36 + data.size); tag(hdr, 8, "WAVE"); tag(hdr, 12, "fmt ")
    le32(hdr, 16, 16); le16(hdr, 20, 1); le16(hdr, 22, 1); le32(hdr, 24, 16000); le32(hdr, 28, 32000)
    le16(hdr, 32, 2); le16(hdr, 34, 16); tag(hdr, 36, "data"); le32(hdr, 40, data.size)
    out.outputStream().use { it.write(hdr); it.write(data) }
}

fun asw2JsonEscape(s: String): String {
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

/** Extrai (from,to,text) dos segmentos do JSON full do whisper-cli (regex tolerante). */
fun asw2ParseCliJson(json: String): List<Triple<Long, Long, String>> {
    val out = mutableListOf<Triple<Long, Long, String>>()
    val segRe = Regex("\"offsets\"\\s*:\\s*\\{\\s*\"from\"\\s*:\\s*(-?\\d+)\\s*,\\s*\"to\"\\s*:\\s*(-?\\d+)\\s*\\}[^}]*?\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    for (m in segRe.findAll(json)) {
        val txt = m.groupValues[3].replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", " ").trim()
        out.add(Triple(m.groupValues[1].toLong(), m.groupValues[2].toLong(), txt))
    }
    return out
}

/** Tokens-por-palavra do JSON full (token_timestamps ligado pelo -ojf): junta fragmentos
 *  de token comecando nova palavra quando o fragmento abre com espaco. */
fun asw2ParseCliJsonWords(json: String): List<Triple<Long, Long, String>> {
    val toks = mutableListOf<Triple<Long, Long, String>>()
    // ASW1U SS2.1: objeto token do -ojf eh {"text":..,"timestamps":..,"offsets":{from,to},..}
    // (texto ANTES de offsets; o regex antigo offsets->text nunca casava tokens).
    // Fragmentos com t1==t0 sao subpalavras validas: ficam para a juncao.
    val pairRe = Regex("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"[\\s\\S]{0,200}?\"offsets\"\\s*:\\s*\\{\\s*\"from\"\\s*:\\s*(-?\\d+)\\s*,\\s*\"to\"\\s*:\\s*(-?\\d+)\\s*\\}")
    var idx = 0
    while (true) {
        val wTok = json.indexOf("\"tokens\"", idx)
        val wWrd = json.indexOf("\"words\"", idx)
        val w = when {
            wTok < 0 && wWrd < 0 -> -1
            wTok < 0 -> wWrd
            wWrd < 0 -> wTok
            else -> minOf(wTok, wWrd)
        }
        if (w < 0) break
        val arrStart = json.indexOf('[', w)
        if (arrStart < 0) break
        var depth = 0; var arrEnd = arrStart
        while (arrEnd < json.length) {
            when (json[arrEnd]) { '[' -> depth++; ']' -> { depth--; if (depth == 0) break } }
            arrEnd++
        }
        val block = json.substring(arrStart, minOf(arrEnd + 1, json.length))
        for (m in pairRe.findAll(block)) {
            val txt = m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", " ")
            val t0 = m.groupValues[2].toLong(); val t1 = m.groupValues[3].toLong()
            if (!txt.startsWith("[_") && txt.isNotBlank()) toks.add(Triple(t0, t1, txt))
        }
        idx = arrEnd + 1
    }
    val words = mutableListOf<Triple<Long, Long, String>>()
    var curText = StringBuilder(); var curT0 = 0L; var curT1 = 0L
    fun flush() { val t = curText.toString().trim(); if (t.isNotEmpty()) words.add(Triple(curT0, maxOf(curT1, curT0), t)); curText = StringBuilder() }
    for (tk in toks) {
        if (tk.third.startsWith(" ") && curText.isNotEmpty()) flush()
        if (curText.isEmpty()) curT0 = tk.first
        curT1 = tk.second
        curText.append(tk.third)
    }
    flush()
    return words
}

/** Parser do arquivo .wts (karaoke) do whisper-cli: linhas "[mm:ss.mmm --> mm:ss.mmm] palavra" ou "<mm:ss.mmm> palavra". */
fun asw2ParseWts(wts: String): List<Triple<Long, Long, String>> {
    val out = mutableListOf<Triple<Long, Long, String>>()
    fun tsMs(t: String): Long {
        val parts = t.trim().split(":")
        return try {
            when (parts.size) {
                3 -> parts[0].toLong() * 3600000 + parts[1].toLong() * 60000 + (parts[2].toDouble() * 1000).toLong()
                2 -> parts[0].toLong() * 60000 + (parts[1].toDouble() * 1000).toLong()
                else -> (parts[0].toDouble() * 1000).toLong()
            }
        } catch (e: Exception) { -1L }
    }
    val re = Regex("^\\s*\\[\\s*([0-9:.]+)\\s*-+>\\s*([0-9:.]+)\\s*\\]\\s*(.*)$")
    for (line in wts.lines()) {
        val m = re.find(line) ?: continue
        val t0 = tsMs(m.groupValues[1]); val t1 = tsMs(m.groupValues[2])
        val txt = m.groupValues[3].trim()
        if (t0 >= 0 && t1 > t0 && txt.isNotEmpty()) out.add(Triple(t0, t1, txt))
    }
    return out
}

class WhisperCliDecoder(
    private val pcm: ShortArray,
    private val cli: String,
    private val model: String,
    private val threads: Int,
    private val workDir: File,
    private val noFallback: Boolean = false,
) : Asw2Decoder {
    override val telem = mutableListOf<Asw2Telem>()
    private val winWav = File(workDir, "win.wav")
    private val pfx = File(workDir, "winout").absolutePath
    var armTag: String = "B0"
    var paramsTag: String = ""
    var promptRuleTag: String = ""

    override fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut =
        decodeInternal(ws, we, declaredLevel, null)

    // ASW1Y B1: prompt textual apenas para o cli; ONNX nao implementa (NAO_MEDIDO).
    override fun decodePrompt(ws: Long, we: Long, declaredLevel: String, prompt: String?): DecodeOut =
        decodeInternal(ws, we, declaredLevel, prompt)

    private fun decodeInternal(ws: Long, we: Long, declaredLevel: String, prompt: String?): DecodeOut {
        asw2WriteWav(pcm, ws, we, winWav)
        val cmd = mutableListOf(cli, "-m", model, "-f", winWav.absolutePath, "-l", "pt", "-t", threads.toString(), "-ojf", "-of", pfx, "-np")
        if (!prompt.isNullOrBlank()) { cmd.add("--prompt"); cmd.add(prompt) }
        if (noFallback) cmd.add("-nf")
        val t0 = System.nanoTime()
        var rc = -1
        try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val sink = StringBuilder()
            p.inputStream.bufferedReader().useLines { lines -> lines.forEach { sink.append(it).append("\n") } }
            rc = p.waitFor()
            if (rc != 0) File(workDir, "cli-erro.log").appendText(sink.toString().take(4000) + "\n---\n")
        } catch (e: Exception) {
            telem.add(Asw2Telem(telem.size, ws / 16, we / 16, (System.nanoTime() - t0) / 1000000, declaredLevel, 0, 0, false, -99, "excecao:" + e.message, arm = armTag, prompt = prompt ?: "", promptRule = promptRuleTag, params = paramsTag))
            return DecodeOut(emptyList(), emptyList(), emptyList())
        }
        val wallMs = (System.nanoTime() - t0) / 1000000
        val winMs = (we - ws) / 16.0
        var wordFallback = false
        var words: List<String> = emptyList()
        var segs: List<SegmentTime> = emptyList()
        var wt: List<SegmentTime> = emptyList()
        val jf = File("$pfx.json")
        if (rc == 0 && jf.exists()) {
            val parsed = asw2ParseCliJson(jf.readText())
            // ASW1R: NAO descartar segmento por t1 alem da janela (borda truncada
            // do whisper.cpp, ex. t1=30000); o nucleo valida/clampa e conta.
            val segList = parsed.map { SegmentTime(it.third, it.first.toDouble(), it.second.toDouble()) }
                .filter { it.t1Ms > it.t0Ms && it.t0Ms >= -1000.0 && it.t0Ms <= winMs + 1000.0 && it.text.isNotBlank() }
            if (declaredLevel == "NONE") {
                words = segList.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
                segs = emptyList()
            } else if (declaredLevel == "WORD") {
                val jw = asw2ParseCliJsonWords(jf.readText())
                val wf = File("$pfx.wts")
                val wparsed = if (jw.isNotEmpty()) jw else if (wf.exists()) asw2ParseWts(wf.readText()) else emptyList()
                if (wparsed.isNotEmpty()) {
                    val wsegs = wparsed.map { SegmentTime(it.third, it.first.toDouble(), it.second.toDouble()) }
                        .filter { it.t1Ms > it.t0Ms && it.t0Ms >= -1000.0 && it.t0Ms <= winMs + 1000.0 && it.text.isNotBlank() }
                    words = wsegs.map { it.text }
                    segs = wsegs
                    wt = wsegs
                } else {
                    wordFallback = true
                    words = segList.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
                    segs = segList
                }
            } else {
                words = segList.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
                segs = segList
                // SEGMENT com tokens do motor disponiveis: wordTimes p/ fronteira provada
                val jw = asw2ParseCliJsonWords(jf.readText())
                val wf2 = File("$pfx.wts")
                val wp = if (jw.isNotEmpty()) jw else if (wf2.exists()) asw2ParseWts(wf2.readText()) else emptyList()
                // ASW1U SS2.1: palavra degenerada (t1<=t0) fica na lista p/ alinhar a
                // contagem; o Contrato marca essa palavra como invalida por palavra.
                val cand = wp.map { SegmentTime(it.third, it.first.toDouble(), it.second.toDouble()) }
                    .filter { it.t0Ms >= -1000.0 && it.t0Ms <= winMs + 1000.0 && it.text.isNotBlank() }
                if (cand.size == words.size) wt = cand
            }
        }
        telem.add(Asw2Telem(telem.size, ws / 16, we / 16, wallMs, declaredLevel, words.size, segs.size, wordFallback, rc, "", false, wt.size, armTag, prompt ?: "", promptRuleTag, paramsTag, ""))
        return DecodeOut(words, segs, wt)
    }
    override fun close() {}
}

class OnnxDaemonDecoder(
    private val pcm: ShortArray,
    python: String,
    daemonScript: String,
    pacoteDir: String,
    private val workDir: File,
) : Asw2Decoder {
    override val telem = mutableListOf<Asw2Telem>()
    private val winWav = File(workDir, "win.wav")
    private val proc: Process
    private val writer: OutputStreamWriter
    private val reader: BufferedReader

    init {
        val pb = ProcessBuilder(python, daemonScript, pacoteDir)
        pb.redirectErrorStream(true)
        proc = pb.start()
        writer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
        reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        val ready = reader.readLine() ?: ""
        check(ready.startsWith("READY")) { "daemon ONNX nao pronto: $ready" }
    }

    override fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut {
        asw2WriteWav(pcm, ws, we, winWav)
        val t0 = System.nanoTime()
        writer.write("REQ\t${winWav.absolutePath}\t$declaredLevel\n"); writer.flush()
        val segs = mutableListOf<SegmentTime>()
        var motivo = ""
        var sawEnd = false
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line.startsWith("MOTIVO\t") -> motivo = line.removePrefix("MOTIVO\t")
                line.startsWith("SEG\t") -> {
                    val p = line.split("\t", limit = 4)
                    if (p.size == 4) segs.add(SegmentTime(p[3], p[1].toDouble(), p[2].toDouble()))
                }
                line.startsWith("END\t") -> { sawEnd = true; break }
                line.startsWith("ERR\t") -> motivo = "ERR:" + line.removePrefix("ERR\t")
            }
        }
        val wallMs = (System.nanoTime() - t0) / 1000000
        val winMs = (we - ws) / 16.0
        val cleanSegs = segs.filter { it.t1Ms > it.t0Ms && it.t0Ms >= -1000.0 && it.t0Ms <= winMs + 1000.0 && it.text.isNotBlank() }
        val words = cleanSegs.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
        val outSegs = if (declaredLevel == "NONE") emptyList() else cleanSegs
        telem.add(Asw2Telem(telem.size, ws / 16, we / 16, wallMs, declaredLevel, words.size, outSegs.size, false, if (sawEnd) 0 else -98, motivo))
        return DecodeOut(words, outSegs, emptyList())
    }
    override fun close() {
        try { writer.write("QUIT\n"); writer.flush(); writer.close() } catch (e: Exception) { }
        try { proc.destroy() } catch (e: Exception) { }
    }
}

// ---------------- VAD por energia (evidencia real) ----------------

/**
 * ASW1R SS3.5: VAD adaptativo deterministico por janela. Quadros de 20 ms;
 * piso = percentil 10 do dBFS da janela (zerado=-90); limiar =
 * min(piso+3 dB, -42 dBFS); silencio exige tambem dBFS <= -48 (teto absoluto:
 * fala baixa constante nao vira evidencia); corridas >= 240 ms viram
 * Evidence.silence absoluta. Faixa ambigua nao gera evidencia.
 */
fun asw1rVadEvidence(pcm: ShortArray, ws: Long, we: Long): List<Evidence> {
    val frame = 320L
    val dbs = mutableListOf<Double>()
    var pos = ws
    while (pos < we) {
        val end = minOf(pos + frame, we)
        var sum = 0.0
        var i = pos
        while (i < end) { val v = pcm[i.toInt()].toDouble(); sum += v * v; i++ }
        val rms = Math.sqrt(sum / maxOf(1L, end - pos).toDouble())
        dbs.add(if (rms <= 0.0) -90.0 else 20.0 * Math.log10(rms / 32768.0))
        pos = end
    }
    if (dbs.isEmpty()) return emptyList()
    val sorted = dbs.sorted()
    val floor = sorted[minOf(sorted.size - 1, (sorted.size * 0.10).toInt())]
    val thr = minOf(floor + 3.0, -42.0)
    val out = mutableListOf<Evidence>()
    var runStart = -1L
    var idx = 0
    var p2 = ws
    while (p2 < we) {
        val end = minOf(p2 + frame, we)
        val db = dbs[idx]
        val isSil = db <= thr && db <= -48.0
        if (isSil) { if (runStart < 0) runStart = p2 } else {
            if (runStart >= 0 && p2 - runStart >= 3840L) out.add(Evidence.silence(runStart, p2))
            runStart = -1
        }
        idx++; p2 = end
    }
    if (runStart >= 0 && we - runStart >= 3840L) out.add(Evidence.silence(runStart, we))
    return out
}

// ASW1Z SS3.2: evidencia de silencio ABSOLUTO para a barreira de confirmacao (nao altera o VAD
// de pausa asw1rVadEvidence). Quadros de 20 ms; dBFS = 20*log10(RMS/32768); silencio = quadro
// <= ceilDbfs (-49,0 dBFS, classe SILENCE declarada do Adapters); corrida minima 240 ms.
// REFINAMENTO (ablation): a barreira so atua em JANELA SEM FALA -- se algum quadro da janela
// passa de speechGateDbfs (-46,0 dBFS, piso da classe LOW_SPEECH do Adapters), nao ha evidencia
// (evita descartar palavra real cujo span INTERPOLADO cai numa pausa; medido em N1-A/C1/C4).
// F-SILENCIO: maximo de quadro -49,96 dBFS (0 quadros > -46); F-BAIXA-46: maximo -39,5 e todas
// as janelas de 1 s tem quadro > -46 (minimo do maximo -43,89) -> margem 6,0 dB.
fun asw1zSilenceAbs(pcm: ShortArray, ws: Long, we: Long, frame: Long = 320L, runMs: Long = 240L,
                    ceilDbfs: Double = -49.0, speechGateDbfs: Double = -46.0): List<Evidence> {
    val dbs = mutableListOf<Double>()
    var pos = ws
    while (pos < we) {
        val end = minOf(pos + frame, we)
        var sum = 0.0
        var i = pos
        while (i < end) { val v = pcm[i.toInt()].toDouble(); sum += v * v; i++ }
        val rms = Math.sqrt(sum / maxOf(1L, end - pos).toDouble())
        dbs.add(if (rms <= 0.0) -90.0 else 20.0 * Math.log10(rms / 32768.0))
        pos = end
    }
    if (dbs.isEmpty()) return emptyList()
    if (dbs.any { it > speechGateDbfs }) return emptyList()
    val out = mutableListOf<Evidence>()
    val minRun = runMs * 16L
    var runStart = -1L
    var idx = 0
    var p2 = ws
    while (p2 < we) {
        val end = minOf(p2 + frame, we)
        val db = dbs[idx]
        if (db <= ceilDbfs) {
            if (runStart < 0) runStart = p2
        } else {
            if (runStart >= 0 && p2 - runStart >= minRun) out.add(Evidence.silence(runStart, p2))
            runStart = -1L
        }
        idx++
        p2 = end
    }
    if (runStart >= 0 && we - runStart >= minRun) out.add(Evidence.silence(runStart, we))
    return out
}

fun wordSpanJson(ws: List<Word>): String =
    ws.joinToString(",") { "{\"s\":\"" + asw2JsonEscape(it.surface) + "\",\"a\":" + (it.approxStartSample / 16) + ",\"b\":" + (it.approxEndSample / 16) + ",\"tok\":" + (if (it.hasTokenTime) 1 else 0) + "}" }

// ---------------- replay (espelho de simulate com decoder real) ----------------

data class ReplayTrace(
    val seq: Int, val decodeStartS: Double, val decodeEndS: Double, val publishS: Double,
    val wsMs: Long, val weMs: Long, val reason: String, val kCommit: Int, val trimMs: Long?,
    val stall: Int, val level: String, val windowS: Double, val committedCount: Int, val provisionalCount: Int,
    val prevTailBefore: String = "", val wordsRaw: String = "", val deltaText: String = "",
    val deltaSpanWords: List<Word> = emptyList(), val prevTailSpanWords: List<Word> = emptyList(),
    val ratio: Double = 1.0, val cutAmb: Boolean = false, val poolSize: Int = -1, val bridgeCut: Int = -1,
)

fun asw2Replay(
    pcmSamples: Long, profile: String, declaredLevel: String, decoder: Asw2Decoder, pcm: ShortArray,
): Triple<List<ReplayTrace>, StreamState, CoverageLedger> {
    val st = StreamState()
    st.spoolCapBytes = Pcm.SPOOL_CAP_BYTES
    fun tdec(windowS: Double): Double = if (profile == "FAST") 0.35 + 0.05 * windowS else 0.9 + 0.30 * windowS
    var t = 0.0
    var workerFree = 0.0
    var tdecHat = tdec(4.0)
    var analysedEnd = 0L
    var schedWs = 0L
    var wallSeq = 0
    val traces = mutableListOf<ReplayTrace>()
    val ledger = CoverageLedger()
    data class Pend(val effS: Double, val startS: Double, val endS: Double, val inp: PassInput, val after: (PassResult) -> Unit)
    val pendings = mutableListOf<Pend>()
    fun firePendings(upToS: Double) {
        val due = pendings.filter { it.effS <= upToS + 1e-9 }.sortedBy { it.effS }
        if (due.isEmpty()) return
        pendings.removeAll(due)
        for (pd in due) {
            val prevB = st.prevTail.map { it.surface }.joinToString(" ")
            val prevSpans = st.prevTail.toList()
            val commBefore = st.committed.size
            val r = onPass(st, pd.inp)
            val dSpans = st.committed.subList(minOf(commBefore, st.committed.size), st.committed.size).toList()
            pd.after(r)
            traces.add(ReplayTrace(wallSeq++, pd.startS, pd.endS, pd.effS, pd.inp.wsSample / 16, pd.inp.weSample / 16, pd.inp.reason.name, r.kCommit, r.trim?.div(16), r.stall, r.level, (pd.inp.weSample - pd.inp.wsSample) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size, prevB, pd.inp.words.joinToString(" "), r.delta.joinToString(" "), dSpans, prevSpans, r.ratio, r.cutAmbiguous, r.bridgePoolSize, r.bridgeCut))
        }
    }
    var catchup = false
    var guard = 0
    while (t < pcmSamples / 16000.0 && guard < 100000) {
        guard++
        t += 0.25
        firePendings(t)
        val captured = minOf(pcmSamples, (t * 16000).toLong())
        val lagS = (captured - analysedEnd) / 16000.0
        if (lagS > 20) catchup = true
        if (catchup && lagS < 6) catchup = false
        val stepS = Governor.stepSeconds(tdecHat)
        if (t >= workerFree && captured - analysedEnd >= stepS * 16000 && captured > analysedEnd) {
            if (catchup) {
                val blkEnd = minOf(schedWs + 12000L * 16L, captured)
                val dout = decoder.decode(schedWs, blkEnd, declaredLevel); val words = dout.words; val segs = dout.segments
                val inp = PassInput(wsSample = schedWs, weSample = blkEnd, words = words, segments = segs, reason = Reason.STREAMING, declaredLevel = declaredLevel, decodeEndSample = blkEnd, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, schedWs, blkEnd))
                val td = tdec(12.0)
                val wsBefore = schedWs
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, blkEnd)
                    ledger.addAnalysed(inp.wsSample, blkEnd)
                    var desired = if (blkEnd < captured) blkEnd - 2000L * 16L else st.ws
                    if (r.trim != null) desired = maxOf(desired, r.trim)
                    var nw = desired
                    val firstUnc = if (declaredLevel == "NONE") null else earliestUnconfirmedStart(st)
                    if (firstUnc != null && desired > firstUnc) {
                        if (firstUnc > wsBefore) { nw = firstUnc; st.schedDeferredAdvances += 1 }
                        else {
                            separateUnconfirmedBefore(st, desired)
                            val nowFirst = earliestUnconfirmedStart(st)
                            nw = when {
                                nowFirst == null || nowFirst > desired -> desired
                                nowFirst > wsBefore -> { st.schedDeferredAdvances += 1; nowFirst }
                                else -> desired
                            }
                        }
                    }
                    schedWs = nw
                }
                pendings.add(Pend(t + td, t, t + td, inp, after))
                tdecHat = Governor.updateHat(tdecHat, td); workerFree = t + td
            } else {
                val we = if (captured - schedWs > 16000L * 16L) minOf(captured, schedWs + 16000L * 16L) else captured
                if (we <= analysedEnd) continue
                val dout = decoder.decode(schedWs, we, declaredLevel); val words = dout.words; val segs = dout.segments
                val inp = PassInput(wsSample = schedWs, weSample = we, words = words, segments = segs, reason = Reason.STREAMING, declaredLevel = declaredLevel, decodeEndSample = we, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, schedWs, we))
                val td = tdec((we - inp.wsSample) / 16000.0)
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, we)
                    ledger.addAnalysed(inp.wsSample, we)
                    schedWs = r.trim ?: st.ws
                }
                pendings.add(Pend(t + td, t, t + td, inp, after))
                tdecHat = Governor.updateHat(tdecHat, td); workerFree = t + td
            }
        }
    }
    firePendings(Double.MAX_VALUE)
    // dreno: blocos de 12 s, ultimo FINAL_STOP (como simulate)
    var drainWs = schedWs
    guard = 0
    var finalDone = false
    // ASW1R: o dreno SEMPRE fecha com um FINAL_STOP, mesmo se as pendentes
    // ja cobriram ate o EOF (antes: sem FINAL, finalize contava a cauda).
    while (!finalDone && guard < 1000) {
        if (drainWs >= pcmSamples) break
        guard++
        val blkEnd = minOf(drainWs + 12000L * 16L, pcmSamples)
        val last = blkEnd >= pcmSamples
        val dout = decoder.decode(drainWs, blkEnd, declaredLevel); val words = dout.words; val segs = dout.segments
        val inp = PassInput(wsSample = drainWs, weSample = blkEnd, words = words, segments = segs, reason = if (last) Reason.FINAL_STOP else Reason.STREAMING, declaredLevel = declaredLevel, decodeEndSample = blkEnd, decodeHadPad = last, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, drainWs, blkEnd))
        val prevB = st.prevTail.map { it.surface }.joinToString(" ")
        val prevSpans = st.prevTail.toList()
        val commBefore = st.committed.size
        val r = onPass(st, inp)
        val dSpans = st.committed.subList(minOf(commBefore, st.committed.size), st.committed.size).toList()
        traces.add(ReplayTrace(wallSeq++, t, t, t, drainWs / 16, blkEnd / 16, inp.reason.name, r.kCommit, r.trim?.div(16), r.stall, r.level, (blkEnd - drainWs) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size, prevB, inp.words.joinToString(" "), r.delta.joinToString(" "), dSpans, prevSpans, r.ratio, r.cutAmbiguous, r.bridgePoolSize, r.bridgeCut))
        ledger.addAnalysed(drainWs, blkEnd)
        analysedEnd = maxOf(analysedEnd, blkEnd)
        if (last) { finalDone = true; break }
        var nd = maxOf(blkEnd - 2000L * 16L, r.trim ?: 0L)
        val firstUncD = if (declaredLevel == "NONE") null else earliestUnconfirmedStart(st)
        drainWs = when {
            r.trim != null -> nd
            firstUncD != null && firstUncD > drainWs && firstUncD < nd -> { st.schedDeferredAdvances += 1; firstUncD }
            else -> { if (declaredLevel != "NONE") separateUnconfirmedBefore(st, nd); nd }
        }
    }
    return Triple(traces, st, ledger)
}

// ---------------- main ----------------

fun main(args: Array<String>) {
    val kv = mutableMapOf<String, String>()
    for (a in args) { val i = a.indexOf('='); if (i > 0) kv[a.substring(0, i)] = a.substring(i + 1) }
    fun req(k: String) = kv[k] ?: error("arg obrigatorio $k=v")
    val pcmPath = req("pcm"); val outPath = req("out"); val audioId = kv["audio"] ?: "?"
    val decoderKind = req("decoder"); val model = req("model"); val level = req("level"); val profile = kv["profile"] ?: "FAST"
    val workDir = File(kv["workdir"] ?: (File(outPath).parentFile.absolutePath + File.separator + "decwork"))
    workDir.mkdirs()
    val bytes = Files.readAllBytes(File(pcmPath).toPath())
    val n = bytes.size / 2
    val pcm = ShortArray(n)
    for (i in 0 until n) pcm[i] = ((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
    val modelId = kv["modelid"] ?: when (decoderKind) {
        "whisper-cli" -> if (model.contains("large", true)) "cpp-large" else "cpp-tiny"
        else -> "onnx-tiny"
    }
    val inner: Asw2Decoder = when (decoderKind) {
        "whisper-cli" -> WhisperCliDecoder(pcm, req("cli"), model, (kv["threads"] ?: "8").toInt(), workDir)
        "onnx-daemon" -> OnnxDaemonDecoder(pcm, kv["python"] ?: "python", req("daemon"), model, workDir)
        else -> error("decoder desconhecido: $decoderKind")
    }
    val cacheDir = File(kv["cache"] ?: (workDir.absolutePath + File.separator + "cache-fixtures"))
    val decoder: Asw2Decoder = CacheDecoder(inner, cacheDir, audioId + "__" + modelId + "__" + level)
    val tWall0 = System.nanoTime()
    val (traces, st, ledger) = asw2Replay(n.toLong(), profile, level, decoder, pcm)
    val terminal = finalize(st, pendingSpool = 0)
    val wallTotalMs = (System.nanoTime() - tWall0) / 1000000
    decoder.close()
    val exp = exportRecord(st, terminal)
    val gaps = ledger.gaps(0, n.toLong())
    val maxWindow = traces.maxOfOrNull { it.windowS } ?: 0.0
    val firstCeiling = traces.firstOrNull { it.windowS >= 16.0 && it.trimMs == null }
    val sb = StringBuilder()
    sb.append("{\n")
    fun f(k: String, v: String) { sb.append("\"").append(k).append("\": ").append(v).append(",\n") }
    fun fs(k: String, v: String) = f(k, "\"" + asw2JsonEscape(v) + "\"")
    fs("audio", audioId); fs("decoder", decoderKind); fs("model", model); fs("levelDeclared", level); fs("profileVirtual", profile)
    f("pcmSamples", n.toString()); f("durS", (n / 16000.0).toString())
    f("passes", traces.size.toString()); f("maxWindowS", maxWindow.toString())
    fs("terminal", terminal); f("terminalCount", st.terminalCount.toString())
    f("nonSpeechFiltered", st.nonSpeechFiltered.toString()); f("revisedBySubstitution", st.revisedBySubstitution.toString())
    f("bridgeEdgeReleased", st.bridgeEdgeReleased.toString())
    f("unresolvedExit", st.unresolvedExit.toString()); f("unresolvedClosurePending", st.unresolvedClosurePending.toString())
    f("unresolvedClosureTail", st.unresolvedClosureTail.toString()); f("unresolvedEmptyDrain", st.unresolvedEmptyDrain.toString())
    f("unresolvedFinalizeCount", st.unresolvedFinalizeCount.toString())
    f("segEdgeOvershoot", st.segEdgeOvershoot.toString())
    f("bridgeFallbackSpanRejected", st.bridgeFallbackSpanRejected.toString())
    f("bridgeVariantHeadDropped", st.bridgeVariantHeadDropped.toString())
    f("realignSpanRejected", st.realignSpanRejected.toString())
    f("positionalSpanRejected", st.positionalSpanRejected.toString())
    f("bandedTieSpanResolved", st.bandedTieSpanResolved.toString())
    f("holdCeilingSeparatedWords", st.holdCeilingSeparatedWords.toString())
    f("ceilingDumpedWords", st.ceilingDumpedWords.toString())
    f("finalPrefixReemitDropped", st.finalPrefixReemitDropped.toString())
    f("schedSeparatedWords", st.schedSeparatedWords.toString())
    f("schedDeferredAdvances", st.schedDeferredAdvances.toString())
    f("dupCommitDropped", st.dupCommitDropped.toString()); f("closureEdgeResolved", st.closureEdgeResolved.toString())
    f("schedDupSkipped", st.schedDupSkipped.toString()); f("schedSepIneligible", st.schedSepIneligible.toString())
    f("criticalWatchesAtEnd", st.criticalWatches.size.toString())
    sb.append("\"criticalSuspects\": [")
    sb.append(st.criticalSuspects.joinToString(",") { "{\"norm\":\"" + asw2JsonEscape(it.norm) + "\",\"surface\":\"" + asw2JsonEscape(it.surface) + "\",\"startMs\":" + (it.startSample / 16) + ",\"endMs\":" + (it.endSample / 16) + ",\"via\":\"" + it.via + "\"}" })
    sb.append("],\n")
    f("segRejectionCounts", "{" + st.segRejectionCounts.entries.joinToString(",") { "\"" + it.key + "\":" + it.value } + "}")
    fs("committedText", exp.committedText); fs("forcedText", exp.unconfirmedForcedText); fs("provisionalAtExport", exp.provisionalText)
    f("integral", exp.integral.toString()); f("forcedEvents", st.forcedEvents.toString())
    f("unresolvedDropped", st.unresolvedDropped.toString()); f("discardedWithEvidence", st.discardedWithEvidence.toString())
    f("healedCount", st.healedCount.toString()); f("lostSamples", st.lostSamples.toString())
    f("everForced", st.everForced.toString()); f("closureWithoutTimes", st.closureWithoutTimes.toString())
    f("ambiguousBridge", st.ambiguousBridge.toString()); f("ceilingBlockedFinal", st.ceilingBlocked.toString())
    f("loopSuspect", st.loopSuspect.toString()); f("bridgeSuspect", st.bridgeSuspect.toString())
    f("posteriorBlocked", st.posteriorBlocked.toString()); f("stallFinal", st.stall.toString())
    f("committedWords", st.committed.size.toString()); f("forcedWords", st.forced.size.toString())
    f("coverageGaps", gaps.size.toString()); f("repeatedSamples", ledger.repeatedSamples().toString())
    f("firstCeilingPassSeq", (firstCeiling?.seq ?: -1).toString())
    f("wallTotalMs", wallTotalMs.toString())
    fs("clockNote", "agendador em relogio virtual $profile (Tdec ASW1); wallMs = telemetria de host PC por janela")
    sb.append("\"committedSpanWords\": [").append(wordSpanJson(st.committed)).append("],\n")
    sb.append("\"forcedSpanWords\": [").append(wordSpanJson(st.forced)).append("],\n")
    sb.append("\"published\": [")
    sb.append(st.published.joinToString(", ") { "\"" + asw2JsonEscape(it) + "\"" })
    sb.append("],\n")
    sb.append("\"traces\": [\n")
    traces.forEachIndexed { idx, tr ->
        sb.append("{\"seq\":").append(tr.seq).append(",\"decodeStartS\":").append(tr.decodeStartS)
            .append(",\"decodeEndS\":").append(tr.decodeEndS).append(",\"publishS\":").append(tr.publishS)
            .append(",\"wsMs\":").append(tr.wsMs).append(",\"weMs\":").append(tr.weMs)
            .append(",\"reason\":\"").append(tr.reason).append("\"")
            .append(",\"kCommit\":").append(tr.kCommit)
            .append(",\"trimMs\":").append(tr.trimMs?.toString() ?: "null")
            .append(",\"stall\":").append(tr.stall).append(",\"level\":\"").append(tr.level).append("\"")
            .append(",\"windowS\":").append(tr.windowS)
            .append(",\"committedCount\":").append(tr.committedCount)
            .append(",\"provisionalCount\":").append(tr.provisionalCount)
            .append(",\"prevTailBefore\":\"").append(asw2JsonEscape(tr.prevTailBefore)).append("\"")
            .append(",\"wordsRaw\":\"").append(asw2JsonEscape(tr.wordsRaw)).append("\"")
            .append(",\"deltaText\":\"").append(asw2JsonEscape(tr.deltaText)).append("\"")
            .append(",\"deltaSpanWords\":[").append(wordSpanJson(tr.deltaSpanWords)).append("]")
            .append(",\"prevTailSpanWords\":[").append(wordSpanJson(tr.prevTailSpanWords)).append("]")
            .append(",\"ratio\":").append(tr.ratio)
            .append(",\"cutAmb\":").append(tr.cutAmb)
            .append(",\"poolSize\":").append(tr.poolSize)
            .append(",\"bridgeCut\":").append(tr.bridgeCut).append("}")
        if (idx < traces.size - 1) sb.append(",")
        sb.append("\n")
    }
    sb.append("],\n\"telemetria\": [\n")
    decoder.telem.forEachIndexed { idx, tm ->
        sb.append("{\"seq\":").append(tm.seq).append(",\"wsMs\":").append(tm.wsMs).append(",\"weMs\":").append(tm.weMs)
            .append(",\"wallMs\":").append(tm.wallMs).append(",\"level\":\"").append(tm.declaredLevel).append("\"")
            .append(",\"nWords\":").append(tm.nWords).append(",\"nSegs\":").append(tm.nSegs)
            .append(",\"wordFallback\":").append(tm.wordFallback).append(",\"rc\":").append(tm.rc)
            .append(",\"fromCache\":").append(tm.fromCache).append(",\"nWordTimes\":").append(tm.nWordTimes)
            .append(",\"note\":\"").append(asw2JsonEscape(tm.note)).append("\"}")
        if (idx < decoder.telem.size - 1) sb.append(",")
        sb.append("\n")
    }
    sb.append("]\n}\n")
    File(outPath).parentFile?.mkdirs()
    File(outPath).writeText(sb.toString(), Charsets.UTF_8)
    println("REPLAY audio=$audioId decoder=$decoderKind level=$level profile=$profile passes=${traces.size} terminal=$terminal committedWords=${st.committed.size} forcedWords=${st.forced.size} gaps=${gaps.size} wallMs=$wallTotalMs -> $outPath")
}
