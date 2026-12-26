package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R133/T04 — PARES CPU × NPU de `tiny`, `base` e `small` no aceite do PJA110.
 *
 * Cada método é UMA sessão `am instrument` = UMA célula [CelulaR133] para UM
 * modelo. Os nove pares da ordem são três pares por modelo, um modelo por
 * sessão (R132 §1.5: três sessões, 18 terminais).
 *
 * O critério é o da R131/T04.2: antes do primeiro clipe o corpus é PRÉ-REGISTRADO
 * no recibo (bytes e SHA-256 do WAV pinados + SHA-256 do PCM medido), cada par é
 * o MESMO pedido nos dois braços (CPU e NPU) despachado pelo fluxo da TELA
 * (`despacharOrtParaTeste`), e o portão RECUSA a sessão quando o clipe mudou.
 *
 * O recibo guarda SHA do WAV, SHA do PCM, SHA do texto normalizado e a contagem
 * de palavras — nunca o texto corrido.
 */
class WhisperNpuR133ParesTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val prefs by lazy { ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE) }

    private val dirFixtures get() = File(ctx.getExternalFilesDir(null), "r131-fixtures")

    /** Corpus PINADO da R131/R130, na MESMA ordem: nome, bytes e SHA-256 do WAV. */
    private data class Clipe(val nome: String, val bytes: Long, val wavSha256: String)

    private val clipes = listOf(
        Clipe("ptbr-conf_1631", 430_124L, "2672d0d62bc0f47ee7d767f9934d4f6fb388fc020bab0d8d802b35ce4822ea37"),
        Clipe("ptbr-test_1782", 670_124L, "dbebd378e4e17c333ae5e2faa2f92f47f8f985a73488a4e107e79e45586bce6e"),
        Clipe("ptbr-conf_1613", 460_844L, "b3173973f25312f3c86184f781d38a56c34bec1b9f273851e310c218130add71"),
    )

    /** Um braço despachado: o terminal do callback, o registro da admissão e o job. */
    private class Braco(
        val resultado: WhisperOrtRoute.Result?,
        val terminal: WhisperOrtAdmission.Terminal?,
        val jobId: String,
    ) {
        val done: WhisperOrtRoute.Result.Done? get() = resultado as? WhisperOrtRoute.Result.Done
    }

    // ------------------------------------------------------------------ tiny

    @Test
    fun t04ParesDoTiny() {
        val m = WhisperOrtModelCatalog.MODEL_TINY
        val c = CelulaR133("r133-pares")
        val preferenciaOriginal = prefs.getString("ort_hardware", null)
        try {
            // ---- PRÉ-REGISTRO: escrito ANTES do primeiro clipe ----
            val (apk, apkSha) = c.apkInstalado()
            c.anotar("pre-registro-$m", mapOf(
                "modelo" to m,
                "clipes" to clipes.joinToString(",") { it.nome },
                "ordem" to "por clipe: CPU depois NPU; clipes na ordem do corpus pinado",
                "braco_cpu" to "preferencia ort_hardware=CPU (rota do produto)",
                "braco_npu" to "preferencia ort_hardware=NPU (backend do modelo)",
                "despacho" to "despacharOrtParaTeste (fluxo da Activity, sem seletor de arquivos)",
                "portao_clipe" to "WAV: bytes e SHA-256 pinados; PCM: o do par CPU e o portao do NPU",
                "norma" to "NFC, lowercase, categorias Unicode P/S -> espaco, split",
                "preferencia_original" to (preferenciaOriginal ?: "(ausente)"),
                "apk" to apk,
                "apk_sha256" to apkSha,
                "wavs" to clipes.joinToString(";") { "${it.nome}:${it.bytes}:${it.wavSha256}" },
            ))

            insumos(c, m)

            // Rotas do MODELO pelas MESMAS entradas da tela (R132), calculadas
            // com os pacotes já prontos e ANTES do primeiro clipe: se o braço NPU
            // degradou para CPU, a sessão é RECUSADA aqui, não no fim.
            val rotas = rotasDoModelo(c, m)

            val rotulos = ArrayList<Triple<String, String?, String?>>()
            val pcmRegistrado = HashMap<String, String>()
            val palavrasCpu = ArrayList<Int>()
            val palavrasNpu = ArrayList<Int>()

            // Activity aberta durante TODA a célula: sem ela o ColorOS congela o
            // processo de instrumentação em segundo plano (lição R110/R115).
            ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
                val alvo = abrir(cenario)

                for ((indice, clipe) in clipes.withIndex()) {
                    val n = indice + 1
                    val wav = File(dirFixtures, "${clipe.nome}.wav")
                    // PORTÃO do clipe: o WAV tem de ser o pinado, senão a sessão
                    // RECUSA antes de gastar inferência.
                    if (!wav.isFile) throw AssertionError("BLOQUEADO: WAV ausente: ${wav.path}")
                    assertEquals("bytes de ${clipe.nome} (clipe mudou)", clipe.bytes, wav.length())
                    val shaWav = c.sha256(wav)
                    assertEquals("SHA-256 do WAV de ${clipe.nome} (clipe mudou)", clipe.wavSha256, shaWav)

                    var cpu: Braco? = null
                    val rCpu = c.job("$m-$n-cpu") {
                        cpu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.CPU)
                    }
                    val bCpu = cpu ?: throw AssertionError("$m/${clipe.nome}/CPU: braço sem despacho")
                    val doneCpu = doneConferido("$m/${clipe.nome}/CPU", bCpu, m, "CPU")
                    val pcmCpu = pcmDoTerminal("$m/${clipe.nome}/CPU", bCpu)
                    conferirRota("$m/${clipe.nome}/CPU", rCpu, rotas.rotaCpu)
                    pcmRegistrado[clipe.nome] = pcmCpu

                    var npu: Braco? = null
                    val rNpu = c.job("$m-$n-npu") {
                        npu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.NPU)
                    }
                    val bNpu = npu ?: throw AssertionError("$m/${clipe.nome}/NPU: braço sem despacho")
                    val doneNpu = doneConferido("$m/${clipe.nome}/NPU", bNpu, m, rotas.rotuloNpu)
                    val pcmNpu = pcmDoTerminal("$m/${clipe.nome}/NPU", bNpu)
                    conferirRota("$m/${clipe.nome}/NPU", rNpu, rotas.rotaNpu)
                    assertEquals(
                        "PCM do par ${clipe.nome} de $m: o NPU recebeu outra entrada (clipe mudou entre os braços)",
                        pcmRegistrado.getValue(clipe.nome),
                        pcmNpu,
                    )

                    val normCpu = palavras(doneCpu.text)
                    val normNpu = palavras(doneNpu.text)
                    palavrasCpu.add(normCpu.size)
                    palavrasNpu.add(normNpu.size)
                    c.anotar("par-$m-${clipe.nome}", mapOf(
                        "modelo" to m,
                        "clipe" to clipe.nome,
                        "wav_sha256" to shaWav,
                        "wav_bytes" to wav.length(),
                        "pcm_sha256" to pcmRegistrado.getValue(clipe.nome),
                        "pcm_sha256_cpu" to pcmCpu,
                        "pcm_sha256_npu" to pcmNpu,
                        "pref_cpu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.CPU.name}",
                        "pref_npu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.NPU.name}",
                        "cpu_hardware" to doneCpu.hardwareLabel,
                        "npu_hardware" to doneNpu.hardwareLabel,
                        "cpu_modelo" to doneCpu.modelLabel,
                        "npu_modelo" to doneNpu.modelLabel,
                        "cpu_palavras" to normCpu.size,
                        "npu_palavras" to normNpu.size,
                        "cpu_texto_normalizado_sha256" to c.sha256(normCpu.joinToString(" ").toByteArray()),
                        "npu_texto_normalizado_sha256" to c.sha256(normNpu.joinToString(" ").toByteArray()),
                        "cpu_texto_normalizado_bytes" to normCpu.joinToString(" ").toByteArray().size,
                        "cpu_ms" to doneCpu.millis,
                        "npu_ms" to doneNpu.millis,
                        "cpu_terminal_outcome" to bCpu.terminal?.outcome,
                        "npu_terminal_outcome" to bNpu.terminal?.outcome,
                        "cpu_rota_pedida" to rCpu.pedidas.joinToString("|"),
                        "cpu_rota_efetiva" to rCpu.efetivas.joinToString("|"),
                        "npu_rota_pedida" to rNpu.pedidas.joinToString("|"),
                        "npu_rota_efetiva" to rNpu.efetivas.joinToString("|"),
                        "npu_aberturas" to rNpu.aberturas.size,
                        "cpu_logcat_linhas" to rCpu.linhasLogcat,
                        "npu_logcat_linhas" to rNpu.linhasLogcat,
                    ))
                    rotulos.add(Triple(clipe.nome, doneCpu.hardwareLabel, doneNpu.hardwareLabel))
                }
            }

            // Rota efetiva: o braço NPU tem de ter rodado no backend do MODELO.
            // Coletado de todos os clipes e conferido no fim: uma rota que cai
            // para CPU NÃO pode abortar a coleta dos demais braços.
            val desvios = rotulos.filter { it.third != rotas.rotuloNpu }
            c.anotar("portao-rotulos-$m", mapOf(
                "modelo" to m,
                "esperado_npu" to rotas.rotuloNpu,
                "cpu" to rotulos.map { it.second }.distinct().joinToString(","),
                "npu" to rotulos.map { it.third }.distinct().joinToString(","),
                "desvios" to desvios.joinToString(";") { "${it.first}: ${it.third}" },
                "palavras_cpu" to palavrasCpu.joinToString(","),
                "palavras_npu" to palavrasNpu.joinToString(","),
            ))
            assertEquals("braços CPU com rótulo inesperado em $m", listOf("CPU"), rotulos.map { it.second }.distinct())
            assertTrue(
                "braço NPU de $m NAO rodou em ${rotas.rotuloNpu}: " +
                    desvios.joinToString("; ") { "${it.first} -> ${it.third}" } +
                    " (motivo_rota=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()})",
                desvios.isEmpty(),
            )
        } finally {
            restaurarPreferencia(c, m, preferenciaOriginal)
        }
    }

    // ------------------------------------------------------------------ base

    @Test
    fun t04ParesDoBase() {
        val m = WhisperOrtModelCatalog.MODEL_BASE
        val c = CelulaR133("r133-pares")
        val preferenciaOriginal = prefs.getString("ort_hardware", null)
        try {
            // ---- PRÉ-REGISTRO: escrito ANTES do primeiro clipe ----
            val (apk, apkSha) = c.apkInstalado()
            c.anotar("pre-registro-$m", mapOf(
                "modelo" to m,
                "clipes" to clipes.joinToString(",") { it.nome },
                "ordem" to "por clipe: CPU depois NPU; clipes na ordem do corpus pinado",
                "braco_cpu" to "preferencia ort_hardware=CPU (rota do produto)",
                "braco_npu" to "preferencia ort_hardware=NPU (backend do modelo)",
                "despacho" to "despacharOrtParaTeste (fluxo da Activity, sem seletor de arquivos)",
                "portao_clipe" to "WAV: bytes e SHA-256 pinados; PCM: o do par CPU e o portao do NPU",
                "norma" to "NFC, lowercase, categorias Unicode P/S -> espaco, split",
                "preferencia_original" to (preferenciaOriginal ?: "(ausente)"),
                "apk" to apk,
                "apk_sha256" to apkSha,
                "wavs" to clipes.joinToString(";") { "${it.nome}:${it.bytes}:${it.wavSha256}" },
            ))

            insumos(c, m)

            // Rotas do MODELO pelas MESMAS entradas da tela (R132), calculadas
            // com os pacotes já prontos e ANTES do primeiro clipe: se o braço NPU
            // degradou para CPU, a sessão é RECUSADA aqui, não no fim.
            val rotas = rotasDoModelo(c, m)

            val rotulos = ArrayList<Triple<String, String?, String?>>()
            val pcmRegistrado = HashMap<String, String>()
            val palavrasCpu = ArrayList<Int>()
            val palavrasNpu = ArrayList<Int>()

            ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
                val alvo = abrir(cenario)

                for ((indice, clipe) in clipes.withIndex()) {
                    val n = indice + 1
                    val wav = File(dirFixtures, "${clipe.nome}.wav")
                    if (!wav.isFile) throw AssertionError("BLOQUEADO: WAV ausente: ${wav.path}")
                    assertEquals("bytes de ${clipe.nome} (clipe mudou)", clipe.bytes, wav.length())
                    val shaWav = c.sha256(wav)
                    assertEquals("SHA-256 do WAV de ${clipe.nome} (clipe mudou)", clipe.wavSha256, shaWav)

                    var cpu: Braco? = null
                    val rCpu = c.job("$m-$n-cpu") {
                        cpu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.CPU)
                    }
                    val bCpu = cpu ?: throw AssertionError("$m/${clipe.nome}/CPU: braço sem despacho")
                    val doneCpu = doneConferido("$m/${clipe.nome}/CPU", bCpu, m, "CPU")
                    val pcmCpu = pcmDoTerminal("$m/${clipe.nome}/CPU", bCpu)
                    conferirRota("$m/${clipe.nome}/CPU", rCpu, rotas.rotaCpu)
                    pcmRegistrado[clipe.nome] = pcmCpu

                    var npu: Braco? = null
                    val rNpu = c.job("$m-$n-npu") {
                        npu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.NPU)
                    }
                    val bNpu = npu ?: throw AssertionError("$m/${clipe.nome}/NPU: braço sem despacho")
                    val doneNpu = doneConferido("$m/${clipe.nome}/NPU", bNpu, m, rotas.rotuloNpu)
                    val pcmNpu = pcmDoTerminal("$m/${clipe.nome}/NPU", bNpu)
                    conferirRota("$m/${clipe.nome}/NPU", rNpu, rotas.rotaNpu)
                    assertEquals(
                        "PCM do par ${clipe.nome} de $m: o NPU recebeu outra entrada (clipe mudou entre os braços)",
                        pcmRegistrado.getValue(clipe.nome),
                        pcmNpu,
                    )

                    val normCpu = palavras(doneCpu.text)
                    val normNpu = palavras(doneNpu.text)
                    palavrasCpu.add(normCpu.size)
                    palavrasNpu.add(normNpu.size)
                    c.anotar("par-$m-${clipe.nome}", mapOf(
                        "modelo" to m,
                        "clipe" to clipe.nome,
                        "wav_sha256" to shaWav,
                        "wav_bytes" to wav.length(),
                        "pcm_sha256" to pcmRegistrado.getValue(clipe.nome),
                        "pcm_sha256_cpu" to pcmCpu,
                        "pcm_sha256_npu" to pcmNpu,
                        "pref_cpu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.CPU.name}",
                        "pref_npu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.NPU.name}",
                        "cpu_hardware" to doneCpu.hardwareLabel,
                        "npu_hardware" to doneNpu.hardwareLabel,
                        "cpu_modelo" to doneCpu.modelLabel,
                        "npu_modelo" to doneNpu.modelLabel,
                        "cpu_palavras" to normCpu.size,
                        "npu_palavras" to normNpu.size,
                        "cpu_texto_normalizado_sha256" to c.sha256(normCpu.joinToString(" ").toByteArray()),
                        "npu_texto_normalizado_sha256" to c.sha256(normNpu.joinToString(" ").toByteArray()),
                        "cpu_texto_normalizado_bytes" to normCpu.joinToString(" ").toByteArray().size,
                        "cpu_ms" to doneCpu.millis,
                        "npu_ms" to doneNpu.millis,
                        "cpu_terminal_outcome" to bCpu.terminal?.outcome,
                        "npu_terminal_outcome" to bNpu.terminal?.outcome,
                        "cpu_rota_pedida" to rCpu.pedidas.joinToString("|"),
                        "cpu_rota_efetiva" to rCpu.efetivas.joinToString("|"),
                        "npu_rota_pedida" to rNpu.pedidas.joinToString("|"),
                        "npu_rota_efetiva" to rNpu.efetivas.joinToString("|"),
                        "npu_aberturas" to rNpu.aberturas.size,
                        "cpu_logcat_linhas" to rCpu.linhasLogcat,
                        "npu_logcat_linhas" to rNpu.linhasLogcat,
                    ))
                    rotulos.add(Triple(clipe.nome, doneCpu.hardwareLabel, doneNpu.hardwareLabel))
                }
            }

            val desvios = rotulos.filter { it.third != rotas.rotuloNpu }
            c.anotar("portao-rotulos-$m", mapOf(
                "modelo" to m,
                "esperado_npu" to rotas.rotuloNpu,
                "cpu" to rotulos.map { it.second }.distinct().joinToString(","),
                "npu" to rotulos.map { it.third }.distinct().joinToString(","),
                "desvios" to desvios.joinToString(";") { "${it.first}: ${it.third}" },
                "palavras_cpu" to palavrasCpu.joinToString(","),
                "palavras_npu" to palavrasNpu.joinToString(","),
            ))
            assertEquals("braços CPU com rótulo inesperado em $m", listOf("CPU"), rotulos.map { it.second }.distinct())
            assertTrue(
                "braço NPU de $m NAO rodou em ${rotas.rotuloNpu}: " +
                    desvios.joinToString("; ") { "${it.first} -> ${it.third}" } +
                    " (motivo_rota=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()})",
                desvios.isEmpty(),
            )
        } finally {
            restaurarPreferencia(c, m, preferenciaOriginal)
        }
    }

    // ----------------------------------------------------------------- small

    @Test
    fun t04ParesDoSmall() {
        val m = WhisperOrtModelCatalog.MODEL_SMALL
        val c = CelulaR133("r133-pares")
        val preferenciaOriginal = prefs.getString("ort_hardware", null)
        try {
            // ---- PRÉ-REGISTRO: escrito ANTES do primeiro clipe ----
            val (apk, apkSha) = c.apkInstalado()
            c.anotar("pre-registro-$m", mapOf(
                "modelo" to m,
                "clipes" to clipes.joinToString(",") { it.nome },
                "ordem" to "por clipe: CPU depois NPU; clipes na ordem do corpus pinado",
                "braco_cpu" to "preferencia ort_hardware=CPU (rota do produto)",
                "braco_npu" to "preferencia ort_hardware=NPU (backend do modelo)",
                "despacho" to "despacharOrtParaTeste (fluxo da Activity, sem seletor de arquivos)",
                "portao_clipe" to "WAV: bytes e SHA-256 pinados; PCM: o do par CPU e o portao do NPU",
                "norma" to "NFC, lowercase, categorias Unicode P/S -> espaco, split",
                "preferencia_original" to (preferenciaOriginal ?: "(ausente)"),
                "apk" to apk,
                "apk_sha256" to apkSha,
                "wavs" to clipes.joinToString(";") { "${it.nome}:${it.bytes}:${it.wavSha256}" },
            ))

            insumos(c, m)

            // Rotas do MODELO pelas MESMAS entradas da tela (R132), calculadas
            // com os pacotes já prontos e ANTES do primeiro clipe: se o braço NPU
            // degradou para CPU, a sessão é RECUSADA aqui, não no fim.
            val rotas = rotasDoModelo(c, m)

            val rotulos = ArrayList<Triple<String, String?, String?>>()
            val pcmRegistrado = HashMap<String, String>()
            val palavrasCpu = ArrayList<Int>()
            val palavrasNpu = ArrayList<Int>()

            ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
                val alvo = abrir(cenario)

                for ((indice, clipe) in clipes.withIndex()) {
                    val n = indice + 1
                    val wav = File(dirFixtures, "${clipe.nome}.wav")
                    if (!wav.isFile) throw AssertionError("BLOQUEADO: WAV ausente: ${wav.path}")
                    assertEquals("bytes de ${clipe.nome} (clipe mudou)", clipe.bytes, wav.length())
                    val shaWav = c.sha256(wav)
                    assertEquals("SHA-256 do WAV de ${clipe.nome} (clipe mudou)", clipe.wavSha256, shaWav)

                    var cpu: Braco? = null
                    val rCpu = c.job("$m-$n-cpu") {
                        cpu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.CPU)
                    }
                    val bCpu = cpu ?: throw AssertionError("$m/${clipe.nome}/CPU: braço sem despacho")
                    val doneCpu = doneConferido("$m/${clipe.nome}/CPU", bCpu, m, "CPU")
                    val pcmCpu = pcmDoTerminal("$m/${clipe.nome}/CPU", bCpu)
                    conferirRota("$m/${clipe.nome}/CPU", rCpu, rotas.rotaCpu)
                    pcmRegistrado[clipe.nome] = pcmCpu

                    var npu: Braco? = null
                    val rNpu = c.job("$m-$n-npu") {
                        npu = despachar(cenario, alvo, wav, m, WhisperSelectors.Hardware.NPU)
                    }
                    val bNpu = npu ?: throw AssertionError("$m/${clipe.nome}/NPU: braço sem despacho")
                    val doneNpu = doneConferido("$m/${clipe.nome}/NPU", bNpu, m, rotas.rotuloNpu)
                    val pcmNpu = pcmDoTerminal("$m/${clipe.nome}/NPU", bNpu)
                    conferirRota("$m/${clipe.nome}/NPU", rNpu, rotas.rotaNpu)
                    assertEquals(
                        "PCM do par ${clipe.nome} de $m: o NPU recebeu outra entrada (clipe mudou entre os braços)",
                        pcmRegistrado.getValue(clipe.nome),
                        pcmNpu,
                    )

                    val normCpu = palavras(doneCpu.text)
                    val normNpu = palavras(doneNpu.text)
                    palavrasCpu.add(normCpu.size)
                    palavrasNpu.add(normNpu.size)
                    c.anotar("par-$m-${clipe.nome}", mapOf(
                        "modelo" to m,
                        "clipe" to clipe.nome,
                        "wav_sha256" to shaWav,
                        "wav_bytes" to wav.length(),
                        "pcm_sha256" to pcmRegistrado.getValue(clipe.nome),
                        "pcm_sha256_cpu" to pcmCpu,
                        "pcm_sha256_npu" to pcmNpu,
                        "pref_cpu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.CPU.name}",
                        "pref_npu" to "whisper/ort_hardware=${WhisperSelectors.Hardware.NPU.name}",
                        "cpu_hardware" to doneCpu.hardwareLabel,
                        "npu_hardware" to doneNpu.hardwareLabel,
                        "cpu_modelo" to doneCpu.modelLabel,
                        "npu_modelo" to doneNpu.modelLabel,
                        "cpu_palavras" to normCpu.size,
                        "npu_palavras" to normNpu.size,
                        "cpu_texto_normalizado_sha256" to c.sha256(normCpu.joinToString(" ").toByteArray()),
                        "npu_texto_normalizado_sha256" to c.sha256(normNpu.joinToString(" ").toByteArray()),
                        "cpu_texto_normalizado_bytes" to normCpu.joinToString(" ").toByteArray().size,
                        "cpu_ms" to doneCpu.millis,
                        "npu_ms" to doneNpu.millis,
                        "cpu_terminal_outcome" to bCpu.terminal?.outcome,
                        "npu_terminal_outcome" to bNpu.terminal?.outcome,
                        "cpu_rota_pedida" to rCpu.pedidas.joinToString("|"),
                        "cpu_rota_efetiva" to rCpu.efetivas.joinToString("|"),
                        "npu_rota_pedida" to rNpu.pedidas.joinToString("|"),
                        "npu_rota_efetiva" to rNpu.efetivas.joinToString("|"),
                        "npu_aberturas" to rNpu.aberturas.size,
                        "cpu_logcat_linhas" to rCpu.linhasLogcat,
                        "npu_logcat_linhas" to rNpu.linhasLogcat,
                    ))
                    rotulos.add(Triple(clipe.nome, doneCpu.hardwareLabel, doneNpu.hardwareLabel))
                }
            }

            val desvios = rotulos.filter { it.third != rotas.rotuloNpu }
            c.anotar("portao-rotulos-$m", mapOf(
                "modelo" to m,
                "esperado_npu" to rotas.rotuloNpu,
                "cpu" to rotulos.map { it.second }.distinct().joinToString(","),
                "npu" to rotulos.map { it.third }.distinct().joinToString(","),
                "desvios" to desvios.joinToString(";") { "${it.first}: ${it.third}" },
                "palavras_cpu" to palavrasCpu.joinToString(","),
                "palavras_npu" to palavrasNpu.joinToString(","),
            ))
            assertEquals("braços CPU com rótulo inesperado em $m", listOf("CPU"), rotulos.map { it.second }.distinct())
            assertTrue(
                "braço NPU de $m NAO rodou em ${rotas.rotuloNpu}: " +
                    desvios.joinToString("; ") { "${it.first} -> ${it.third}" } +
                    " (motivo_rota=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()})",
                desvios.isEmpty(),
            )
        } finally {
            restaurarPreferencia(c, m, preferenciaOriginal)
        }
    }

    // ------------------------------------------------------------- apoio

    /** Rotas do MODELO, pelas MESMAS entradas que a tela usa (R132). */
    private data class Rotas(val rotaCpu: String, val rotaNpu: String, val rotuloNpu: String)

    private fun rotasDoModelo(c: CelulaR133, m: String): Rotas {
        // R113 §1 — `rotaParaModelo`/`rotaDoPedido` só respondem HTP depois de
        // `WhisperOrtHtpRota.iniciar(ctx)`; sem isso a rota degrada para `cpu`
        // com `motivo_rota=nao_avaliado` e o braço NPU nunca seria provado.
        WhisperOrtHtpRota.iniciar(c.ctx)
        val rotaCpu = WhisperOrtRoute.rotaParaModelo(m, WhisperSelectors.Hardware.CPU)
        val rotaNpu = WhisperOrtRoute.rotaParaModelo(m, WhisperSelectors.Hardware.NPU)
        val rotuloNpu = when (WhisperNpuModelos.contratoDe(m)?.tipo) {
            WhisperNpuModelos.TipoPacote.FLOAT_FP16 -> "NPU FP16"
            WhisperNpuModelos.TipoPacote.W8A16 -> "NPU W8A16"
            else -> "NPU"
        }
        c.anotar("rotas-$m", mapOf(
            "rota_cpu" to rotaCpu,
            "rota_npu" to rotaNpu,
            "rotulo_npu_esperado" to rotuloNpu,
            "motivo_rota" to runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull(),
        ))
        // Braço NPU degradado para CPU não prova NPU: RECUSA a sessão antes de
        // gastar um clipe (o recibo acima já registra o motivo).
        if (rotaNpu == rotaCpu) {
            throw AssertionError(
                "BLOQUEADO: rota NPU do $m degradou para $rotaNpu " +
                    "(motivo_rota=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()})",
            )
        }
        return Rotas(rotaCpu, rotaNpu, rotuloNpu)
    }

    /** Pacotes do MESMO modelo prontos (senão a sessão é BLOQUEADA, não verde). */
    private fun insumos(c: CelulaR133, m: String) {
        // O produto ativa a versão do modelo ao trocar de modelo; sem isso o
        // despacho encontraria a versão ATIVA de outro modelo.
        val ativacao = runCatching {
            WhisperOrtPackageInstaller.ativar(
                WhisperOrtPackageFlow.raiz(c.ctx),
                WhisperOrtModelCatalog.identity(m),
                WhisperOrtModelCatalog.conjuntoPara(m),
            )
        }
        val ort = runCatching { WhisperOrtPackageFlow.estado(c.ctx, m) }
            .getOrElse { WhisperOrtPackageFlow.Estado.Invalido("estado: ${it.message}") }
        val npu = runCatching { WhisperNpuFloatPacotes.estado(c.ctx, m) }
            .getOrElse { WhisperNpuFloatPacotes.Estado.Invalido("estado: ${it.message}") }
        c.anotar("insumos-$m", mapOf(
            "modelo" to m,
            "ativar" to ativacao.fold({ it.toString() }, { "ERRO: ${it.message}" }),
            "ort" to ort.toString(),
            "npu" to npu.toString(),
            "tipo_pacote" to WhisperNpuModelos.contratoDe(m)?.tipo?.name,
            "pacote_float_rapido" to runCatching { WhisperOrtHtpRota.temPacoteFloatRapido(m) }.getOrNull(),
        ))
        if (ort !is WhisperOrtPackageFlow.Estado.Pronto) {
            throw AssertionError("BLOQUEADO: pacote ORT do $m nao esta pronto — $ort")
        }
        if (npu !is WhisperNpuFloatPacotes.Estado.Pronto) {
            throw AssertionError("BLOQUEADO: pacote NPU do $m nao esta pronto — $npu")
        }
    }

    /** Abre a Activity, mantém a tela viva e devolve a instância para os despachos. */
    private fun abrir(cenario: ActivityScenario<WhisperActivity>): WhisperActivity {
        var activity: WhisperActivity? = null
        cenario.onActivity { atividade ->
            atividade.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity = atividade
        }
        return activity ?: throw AssertionError("BLOQUEADO: sem Activity")
    }

    /**
     * Preferência do braço: arquivo `whisper`, chave `ort_hardware` — o mesmo par
     * que a tela grava em `selectOrtHardware` (R131/R132 fazem igual).
     */
    private fun armar(hardware: WhisperSelectors.Hardware) {
        prefs.edit().putString("ort_hardware", hardware.name).commit()
    }

    /**
     * Um braço: grava a preferência, espera a tela ficar livre e despacha pelo
     * MÉTODO DA TELA (`despacharOrtParaTeste`), devolvendo o resultado final, o
     * terminal registrado na admissão e o job.
     */
    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        activity: WhisperActivity,
        wav: File,
        m: String,
        hardware: WhisperSelectors.Hardware,
    ): Braco {
        armar(hardware)
        // Nenhum job em voo: o despacho recusa com "Aguarde" se o anterior não fechou.
        val limiteMs = System.currentTimeMillis() + 120_000
        while (activity.jobOrtDaTelaParaTeste() != null && System.currentTimeMillis() < limiteMs) {
            Thread.sleep(200)
        }
        var resultado: WhisperOrtRoute.Result? = null
        var job: WhisperOrtAdmission.Job? = null
        val trancado = CountDownLatch(1)
        cenario.onActivity {
            job = it.despacharOrtParaTeste(
                Uri.fromFile(wav),
                modeloPedido = m,
                modeloEfetivoConsentido = m,
            ) { r ->
                resultado = r
                trancado.countDown()
            }
            if (job == null && resultado == null) trancado.countDown()
        }
        trancado.await(30, TimeUnit.MINUTES)
        return Braco(resultado, terminalDo(job), job?.jobId.orEmpty())
    }

    /** Terminal REGISTRADO do job (R132): é o que carrega o SHA do PCM medido. */
    private fun terminalDo(job: WhisperOrtAdmission.Job?): WhisperOrtAdmission.Terminal? {
        val alvo = job ?: return null
        var terminal = WhisperOrtRoute.terminalDe(alvo)
        val limite = System.currentTimeMillis() + 30_000
        while (terminal == null && System.currentTimeMillis() < limite) {
            Thread.sleep(200)
            terminal = WhisperOrtRoute.terminalDe(alvo)
        }
        return terminal
    }

    /** Rota PEDIDA e EFETIVA recortadas do logcat do PRÓPRIO job. */
    private fun conferirRota(rotulo: String, r: ResultadoJob, esperada: String) {
        assertTrue("$rotulo: logcat sem 'ort-rota pedida' (logcat_linhas=${r.linhasLogcat})", r.pedidas.isNotEmpty())
        // A ÚLTIMA linha de rota do recorte é a do job que acabou de fechar: mesmo
        // quando o marcador de INÍCIO já saiu do buffer, o fim da janela é este job.
        assertEquals(
            "$rotulo: rota PEDIDA (janela=${r.pedidas.joinToString("|")})",
            esperada,
            r.pedidas.last(),
        )
        assertTrue("$rotulo: logcat sem 'ort-rota efetiva' (logcat_linhas=${r.linhasLogcat})", r.efetivas.isNotEmpty())
        assertEquals(
            "$rotulo: rota EFETIVA (janela=${r.efetivas.joinToString("|")})",
            esperada,
            r.efetivas.last(),
        )
    }

    /** Terminal do braço conferido: SUCCESS, modelo efetivo e rótulo do hardware. */
    private fun doneConferido(
        rotulo: String,
        braco: Braco,
        m: String,
        rotuloHardware: String,
    ): WhisperOrtRoute.Result.Done {
        val done = braco.done ?: throw AssertionError(
            "$rotulo: nao terminou — " +
                (braco.resultado?.toString() ?: "despacho sem job (recusado na porta ou dependencia ausente)") +
                " (job=${braco.jobId})",
        )
        assertEquals("$rotulo: outcome", "SUCCESS", done.outcome)
        assertTrue("$rotulo: texto vazio", done.text.isNotBlank())
        assertEquals("$rotulo: modelo efetivo", m, done.modelLabel)
        assertEquals("$rotulo: rotulo de hardware", rotuloHardware, done.hardwareLabel)
        assertNotNull("$rotulo: terminal do job", braco.terminal)
        return done
    }

    /** SHA do PCM medido, do terminal do job (R132: `entrada e o PCM pinado`). */
    private fun pcmDoTerminal(rotulo: String, braco: Braco): String {
        val terminal = braco.terminal ?: throw AssertionError("$rotulo: terminal do job ausente (job=${braco.jobId})")
        val pcm = terminal.inputSha256
        assertTrue("$rotulo: terminal sem SHA do PCM medido: $pcm", Regex("^[0-9a-f]{64}$").matches(pcm))
        return pcm
    }

    /** Restaura a preferência de hardware e registra o estado no recibo. */
    private fun restaurarPreferencia(c: CelulaR133, m: String, original: String?) {
        val voltou = runCatching {
            if (original == null) {
                prefs.edit().remove("ort_hardware").commit()
            } else {
                prefs.edit().putString("ort_hardware", original).commit()
            }
        }.getOrDefault(false)
        runCatching {
            c.anotar("pref-restaurada-$m", mapOf(
                "preferencia_original" to (original ?: "(ausente)"),
                "restaurada" to voltou,
                "valor_atual" to (prefs.getString("ort_hardware", null) ?: "(ausente)"),
            ))
        }
    }

    /** Normalização PINADA da R131: NFC, minúsculas, categorias P/S viram espaço. */
    private fun palavras(texto: String): List<String> {
        val nfc = Normalizer.normalize(texto, Normalizer.Form.NFC).lowercase()
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            val tipo = Character.getType(ch).toInt()
            val pontuacaoOuSimbolo = when (tipo) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
                Character.MATH_SYMBOL.toInt(),
                Character.CURRENCY_SYMBOL.toInt(),
                Character.MODIFIER_SYMBOL.toInt(),
                Character.OTHER_SYMBOL.toInt() -> true
                else -> false
            }
            sb.append(if (pontuacaoOuSimbolo) ' ' else ch)
        }
        return sb.toString().split(Regex("\\s+")).filter { it.isNotBlank() }
    }
}
