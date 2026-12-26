package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R131/T04.2 — PARES CPU × NPU de `tiny`/`base`/`small` pelo fluxo da Activity.
 *
 * Diferenças em relação à célula da R130 (que executou ZERO pares):
 *
 * 1. o despacho é [WhisperActivity.despacharOrtParaTeste] — o mesmo caminho da
 *    tela, sem seletor de arquivos —, e NÃO `transcribe(hardware fixo)`;
 * 2. o hardware de cada braço vem da preferência `ort_hardware`, como o usuário
 *    escolhe; o rótulo do resultado é o que prova a rota efetiva;
 * 3. o modelo vem do argumento `-e modelo`, e o pacote ORT/NPU do MESMO modelo
 *    precisa estar pronto (célula de provisão) — dependência faltando vira
 *    `BLOQUEADO` e falha explícita, nunca retorno verde.
 *
 * Pré-registro (escrito no recibo ANTES do primeiro clipe): braços, ordem,
 * corpus, e o portão de fumaça contra o comparador da auditoria R130.
 *
 * Texto transcrito não é publicado: o recibo guarda contagem de palavras,
 * distância de edição por palavra e o SHA-256 do texto.
 */
class WhisperNpuR131PareadoTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val modelo: String
        get() = InstrumentationRegistry.getArguments().getString("modelo")
            ?: error("argumento -e modelo ausente")

    /** Corpus pinado (R127/R130), na ordem em que a R130 os listou. */
    private val clipes = listOf(
        Triple("ptbr-conf_1631", 430_124L, "2672d0d62bc0f47ee7d767f9934d4f6fb388fc020bab0d8d802b35ce4822ea37"),
        Triple("ptbr-test_1782", 670_124L, "dbebd378e4e17c333ae5e2faa2f92f47f8f985a73488a4e107e79e45586bce6e"),
        Triple("ptbr-conf_1613", 460_844L, "b3173973f25312f3c86184f781d38a56c34bec1b9f273851e310c218130add71"),
    )

    /**
     * Comparador da auditoria independente R130 (`edicoes_laboratorio_por_clipe`),
     * soma dos três clipes por braço. `R` = CPU, `H` = NPU na tabela da auditoria.
     * O portão é: soma do braço ≤ soma do braço correspondente + 3 edições.
     */
    private data class LimiteR130(val cpu: Int, val npu: Int)

    private val limites = mapOf(
        WhisperOrtModelCatalog.MODEL_TINY to LimiteR130(cpu = 28, npu = 16),
        WhisperOrtModelCatalog.MODEL_BASE to LimiteR130(cpu = 13, npu = 9),
        WhisperOrtModelCatalog.MODEL_SMALL to LimiteR130(cpu = 5, npu = 4),
    )

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'").replace("\n", " ")).append('"')
                }
            }
            append("}\n")
        }
        File(ctx.filesDir, "r131-pareado-$modelo.jsonl").appendText(linha)
    }

    private fun sha(texto: String): String =
        MessageDigest.getInstance("SHA-256").digest(texto.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun sha256(arquivo: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        arquivo.inputStream().use { e ->
            val b = ByteArray(1 shl 16)
            while (true) {
                val n = e.read(b)
                if (n < 0) break
                d.update(b, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /** Normalização PINADA: NFC, minúsculas, categorias P/S viram espaço, split. */
    private fun palavras(texto: String): List<String> {
        val nfc = Normalizer.normalize(texto, Normalizer.Form.NFC).lowercase()
        val sb = StringBuilder(nfc.length)
        for (c in nfc) {
            val tipo = Character.getType(c).toInt()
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
            sb.append(if (pontuacaoOuSimbolo) ' ' else c)
        }
        return sb.toString().split(Regex("\\s+")).filter { it.isNotBlank() }
    }

    /** Levenshtein por PALAVRA (não por caractere). */
    private fun edicoes(a: List<String>, b: List<String>): Int {
        val n = a.size
        val m = b.size
        var anterior = IntArray(m + 1) { it }
        var atual = IntArray(m + 1)
        for (i in 1..n) {
            atual[0] = i
            for (j in 1..m) {
                val custo = if (a[i - 1] == b[j - 1]) 0 else 1
                atual[j] = minOf(anterior[j] + 1, atual[j - 1] + 1, anterior[j - 1] + custo)
            }
            val t = anterior; anterior = atual; atual = t
        }
        return anterior[m]
    }

    private fun referencia(): Map<String, String> {
        val arq = File(ctx.getExternalFilesDir(null), "r131-fixtures/referencias.json")
        assertTrue("referencias.json ausente no aparelho: ${arq.path}", arq.isFile)
        val obj = JSONObject(arq.readText())
        val mapa = HashMap<String, String>()
        for (chave in obj.keys()) mapa[chave] = obj.getString(chave)
        return mapa
    }

    private fun armar(hardware: WhisperSelectors.Hardware) {
        ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)
            .edit().putString("ort_hardware", hardware.name).commit()
    }

    @Test
    fun pares_cpu_x_npu_dos_tres_clipes() {
        val m = modelo
        val dirFixtures = File(ctx.getExternalFilesDir(null), "r131-fixtures")
        val refs = referencia()

        // --- PRÉ-REGISTRO, antes do primeiro clipe ---
        recibo("pre-registro", mapOf(
            "modelo" to m,
            "clipes" to clipes.joinToString(",") { it.first },
            "ordem" to "por clipe: CPU depois NPU; clipes na ordem acima",
            "braco_cpu" to "preferencia ort_hardware=CPU (rota do produto)",
            "braco_npu" to "preferencia ort_hardware=NPU (backend do modelo)",
            "despacho" to "despacharOrtParaTeste (fluxo da Activity, sem seletor de arquivos)",
            "portao_edicoes" to "soma do braco <= comparador R130 do braco + 3",
            "limite_r130_cpu" to limites[m]?.cpu,
            "limite_r130_npu" to limites[m]?.npu,
            "norma" to "NFC, lowercase, categorias Unicode P/S -> espaco, split; Levenshtein por palavra",
            "wavs" to clipes.joinToString(";") { "${it.first}:${it.second}:${it.third.take(12)}" },
        ))

        // --- insumos: WAV presente e íntegro, pacotes prontos ---
        for ((nome, bytes, hash) in clipes) {
            val wav = File(dirFixtures, "$nome.wav")
            assumeOk("WAV ausente: ${wav.path}", wav.isFile)
            assertEquals("bytes de $nome", bytes, wav.length())
            assertEquals("SHA-256 de $nome", hash, sha256(wav))
            assertTrue("referencia ausente para $nome", refs.containsKey(nome))
        }
        // O produto ativa a versão do modelo ao trocar de modelo (a tela oferece
        // "ativar" quando a versão existe em disco mas não é a ativa). Sem isso o
        // despacho encontraria a versão ATIVA de outro modelo e ofereceria
        // download em vez de transcrever. Ativar aqui é o passo que o usuário dá.
        val raizOrt = WhisperOrtPackageFlow.raiz(ctx)
        val ativacao = runCatching {
            WhisperOrtPackageInstaller.ativar(
                raizOrt, WhisperOrtModelCatalog.identity(m), WhisperOrtModelCatalog.conjuntoPara(m),
            )
        }
        val ortEstado = runCatching { WhisperOrtPackageFlow.estado(ctx, m) }
            .getOrElse { WhisperOrtPackageFlow.Estado.Invalido("estado: ${it.message}") }
        val npuEstado = runCatching { WhisperNpuFloatPacotes.estado(ctx, m) }
            .getOrElse { WhisperNpuFloatPacotes.Estado.Invalido("estado: ${it.message}") }
        recibo("insumos", mapOf(
            "modelo" to m,
            "ativar" to ativacao.fold({ it.toString() }, { "ERRO: ${it.message}" }),
            "ort" to ortEstado.toString(),
            "npu" to npuEstado.toString(),
        ))
        if (ortEstado !is WhisperOrtPackageFlow.Estado.Pronto) {
            throw AssertionError("BLOQUEADO: pacote ORT do $m nao esta pronto — $ortEstado")
        }
        if (npuEstado !is WhisperNpuFloatPacotes.Estado.Pronto) {
            throw AssertionError("BLOQUEADO: pacote NPU do $m nao esta pronto — $npuEstado")
        }

        val rotuloNpuEsperado = when (WhisperNpuModelos.contratoDe(m)?.tipo) {
            WhisperNpuModelos.TipoPacote.FLOAT_FP16 -> "NPU FP16"
            WhisperNpuModelos.TipoPacote.W8A16 -> "NPU W8A16"
            else -> error("tipo de pacote desconhecido para $m")
        }

        var somaCpu = 0
        var somaNpu = 0
        // Rótulos coletados e conferidos DEPOIS de todos os clipes: uma rota que
        // cai para CPU não pode abortar a coleta e esconder os demais braços.
        val rotulos = ArrayList<Triple<String, String?, String?>>()

        // As MESMAS entradas que a tela usa para decidir o hardware efetivo.
        val admitted = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            WhisperOrtHtpAdmissao.socDe(android.os.Build.SOC_MODEL)?.habilitado == true &&
            WhisperOrtHtpAdmissao.fabricanteAdmitido(android.os.Build.SOC_MANUFACTURER)
        val verified = runCatching {
            if (!QairtDependencyManager.isInstalled(ctx)) {
                0
            } else {
                val c = WhisperOrtNpuPacote.conferenciaRapida(ctx)
                if (c is WhisperOrtNpuPacote.Conferencia.Ok) (if (c.manifesto.pontaAPonta) 3 else 2) else 0
            }
        }.getOrDefault(0)
        val floatPronto = runCatching { WhisperOrtHtpRota.temPacoteFloatRapido(m) }.getOrDefault(false)

        // Activity aberta durante TODA a célula: sem ela o ColorOS congela o
        // processo de instrumentação em segundo plano (lição R110/R115).
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            var activity: WhisperActivity? = null
            cenario.onActivity { activity = it }
            val alvo = activity ?: throw AssertionError("BLOQUEADO: sem Activity")

            for ((nome, _, _) in clipes) {
                val wav = File(dirFixtures, "$nome.wav")
                val referencia = palavras(refs.getValue(nome))

                val cpu = transcrever(cenario, alvo, wav, m, WhisperSelectors.Hardware.CPU)
                val npu = transcrever(cenario, alvo, wav, m, WhisperSelectors.Hardware.NPU)

                val cpuDone = cpu as? WhisperOrtRoute.Result.Done
                val npuDone = npu as? WhisperOrtRoute.Result.Done
                val paiCpu = cpuDone?.let { palavras(it.text) } ?: emptyList()
                val paiNpu = npuDone?.let { palavras(it.text) } ?: emptyList()
                val eCpu = if (cpuDone != null) edicoes(referencia, paiCpu) else -1
                val eNpu = if (npuDone != null) edicoes(referencia, paiNpu) else -1
                if (eCpu >= 0) somaCpu += eCpu
                if (eNpu >= 0) somaNpu += eNpu

                recibo("par-$nome", mapOf(
                    "modelo" to m,
                    "clipe" to nome,
                    "cpu_outcome" to cpuDone?.outcome,
                    "cpu_label" to cpuDone?.hardwareLabel,
                    "cpu_modelLabel" to cpuDone?.modelLabel,
                    "cpu_palavras" to paiCpu.size,
                    "cpu_edicoes" to eCpu,
                    "cpu_ms" to cpuDone?.millis,
                    "cpu_texto_sha" to (cpuDone?.let { sha(it.text) } ?: "-"),
                    "npu_outcome" to npuDone?.outcome,
                    "npu_label" to npuDone?.hardwareLabel,
                    "npu_modelLabel" to npuDone?.modelLabel,
                    "npu_palavras" to paiNpu.size,
                    "npu_edicoes" to eNpu,
                    "npu_ms" to npuDone?.millis,
                    "npu_texto_sha" to (npuDone?.let { sha(it.text) } ?: "-"),
                    "cpu_erro" to (cpu as? WhisperOrtRoute.Result.Failed)?.reason,
                    "npu_erro" to (npu as? WhisperOrtRoute.Result.Failed)?.reason,
                    "referencia_palavras" to referencia.size,
                    "motivo_rota" to runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull(),
                    "admitido_soc" to runCatching { WhisperOrtHtpAdmissao.socDe(android.os.Build.SOC_MODEL)?.modelo }.getOrNull(),
                ))

                assertNotNull("CPU de $nome nao terminou: $cpu", cpuDone)
                assertEquals("CPU de $nome precisa SUCCESS", "SUCCESS", cpuDone!!.outcome)
                assertTrue("CPU de $nome sem texto", paiCpu.isNotEmpty())
                assertNotNull("NPU de $nome nao terminou: $npu", npuDone)
                assertEquals("NPU de $nome precisa SUCCESS", "SUCCESS", npuDone!!.outcome)
                assertTrue("NPU de $nome sem texto", paiNpu.isNotEmpty())
                assertEquals("modelo efetivo do NPU de $nome", m, npuDone.modelLabel)
                assertEquals("modelo efetivo do CPU de $nome", m, cpuDone.modelLabel)
                rotulos.add(Triple(nome, cpuDone.hardwareLabel, npuDone.hardwareLabel))
            }

            // Diagnóstico da decisão de hardware, com as MESMAS entradas da tela.
            recibo("diagnostico-rota", mapOf(
                "modelo" to m,
                "motivo_rota" to runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull(),
                "pacote_float_rapido" to runCatching { WhisperOrtHtpRota.temPacoteFloatRapido(m) }.getOrNull(),
                "efetivo_com_npu" to runCatching {
                    WhisperSelectors.effectiveParaModelo(
                        WhisperSelectors.Hardware.NPU, admitted, m, verified, floatPronto,
                    ).name
                }.getOrNull(),
                "tipo_pacote" to WhisperNpuModelos.contratoDe(m)?.tipo?.name,
                "soc" to runCatching { android.os.Build.SOC_MODEL }.getOrNull(),
            ))
        }

        val limite = limites[m] ?: error("sem comparador R130 para $m")
        recibo("portao-fumaca", mapOf(
            "modelo" to m,
            "soma_cpu" to somaCpu,
            "soma_npu" to somaNpu,
            "limite_r130_cpu" to limite.cpu,
            "limite_r130_npu" to limite.npu,
            "teto_cpu" to limite.cpu + 3,
            "teto_npu" to limite.npu + 3,
            "cpu_ok" to (somaCpu <= limite.cpu + 3),
            "npu_ok" to (somaNpu <= limite.npu + 3),
        ))
        assertTrue(
            "portao de fumaca do CPU do $m: $somaCpu edicoes > teto ${limite.cpu + 3}",
            somaCpu <= limite.cpu + 3,
        )
        assertTrue(
            "portao de fumaca do NPU do $m: $somaNpu edicoes > teto ${limite.npu + 3}",
            somaNpu <= limite.npu + 3,
        )

        // Rota efetiva: o braço NPU tem de ter rodado no backend do modelo. Se
        // caiu para CPU, a coleta acima FICA (é evidência), e a falha diz qual
        // braço e qual rótulo apareceu.
        val desvios = rotulos.filter { it.third != rotuloNpuEsperado }
        val rotulosCpu = rotulos.map { it.second }.distinct()
        recibo("rotulos", mapOf(
            "modelo" to m,
            "esperado_npu" to rotuloNpuEsperado,
            "cpu" to rotulosCpu.joinToString(","),
            "desvios" to desvios.joinToString(";") { "${it.first}: ${it.third}" },
        ))
        assertEquals(
            "braços CPU com rótulo inesperado em $m",
            listOf("CPU"),
            rotulosCpu,
        )
        assertTrue(
            "braço NPU de $m NAO rodou em $rotuloNpuEsperado: " +
                desvios.joinToString("; ") { "${it.first} -> ${it.third}" } +
                " (motivo_rota=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrNull()})",
            desvios.isEmpty(),
        )
    }

    private fun assumeOk(mensagem: String, condicao: Boolean) {
        if (!condicao) throw AssertionError("BLOQUEADO: $mensagem")
    }

    /** Um braço: arma a preferência e despacha pelo fluxo da Activity. */
    private fun transcrever(
        cenario: ActivityScenario<WhisperActivity>,
        activity: WhisperActivity,
        wav: File,
        modelo: String,
        hardware: WhisperSelectors.Hardware,
    ): WhisperOrtRoute.Result {
        armar(hardware)
        // Nenhum job em voo: o despacho recusa com "Aguarde" se o anterior não fechou.
        val limiteMs = System.currentTimeMillis() + 120_000
        while (activity.jobOrtDaTelaParaTeste() != null && System.currentTimeMillis() < limiteMs) {
            Thread.sleep(200)
        }
        var resultado: WhisperOrtRoute.Result? = null
        val trancado = CountDownLatch(1)
        cenario.onActivity {
            val job = it.despacharOrtParaTeste(
                Uri.fromFile(wav),
                modeloPedido = modelo,
                modeloEfetivoConsentido = modelo,
                aoTerminar = { r -> resultado = r; trancado.countDown() },
            )
            if (job == null && resultado == null) trancado.countDown()
        }
        trancado.await(30, TimeUnit.MINUTES)
        return resultado ?: WhisperOrtRoute.Result.Failed(
            "despacho sem job (recusado na porta ou dependencia ausente)",
        )
    }
}
