package br.gov.sp.pcsp.launcher

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Smoke REAL das seis rotas locais (§9.3), sem fakes de motor.
 *
 * Ordem direta: TAGARELA (Sherpa offline) → Nemotron 320/560/1120 (Sherpa
 * online) → Qualcomm CPU (ORT) → Qualcomm NPU (HTP). Ordem inversa: a
 * exatamente reversa, no mesmo processo, fechando um motor antes de abrir
 * o seguinte. Cada rota mede carga, compute, threads efetivas, amostras,
 * backend efetivo e hash do texto final, e prova o cancelamento.
 *
 * Pré-requisitos FALHAM (sem pular): pacotes instalados válidos por
 * `packageInstalled` (marcador + SHA integral), runtime Sherpa por ABI,
 * QAIRT/HTP v81 para a rota NPU e fixture `bench_10s.wav` com bytes+SHA do
 * manifesto (ver [LocalAsrSmokeFixture]).
 *
 * Provisionamento (roteiro do aceite):
 * 1. Build dos APKs isolados:
 *    `.\gradlew.bat -PlocalAsrAcceptance=true :app:assembleDebug :app:assembleDebugAndroidTest`
 * 2. Instalar só no CPH2747 confirmado (serial explícito, sem root):
 *    `adb -s <serial> install -r app-debug.apk` e o APK androidTest
 *    (applicationId `.asracceptance` conferido no manifesto mesclado).
 * 3. Instalar os modelos pela UI (Configurações → Modelos locais →
 *    Baixar + Instalar: qualcomm-cpu, qualcomm-npu, tagarela e os três
 *    Nemotron) ou via R2 publicado; a rota NPU exige o pacote QAIRT do
 *    produto já instalado no aparelho.
 * 4. Enviar a fixture:
 *    `adb -s <serial> push bench_10s.wav /sdcard/Android/data/<pkg>.asracceptance/files/asr-fixtures/bench_10s.wav`
 * 5. Rodar (timeout generoso de host, ex.: 1800 s):
 *    `adb -s <serial> shell am instrument -w -r -e class br.gov.sp.pcsp.launcher.LocalAsrRuntimeSmokeTest <testPkg>/androidx.test.runner.AndroidJUnitRunner`
 */
@RunWith(AndroidJUnit4::class)
class LocalAsrRuntimeSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    /** Provisionamento explícito apenas no APK isolado, com os validadores do produto. */
    @Test fun provisionAcceptance() {
        check(context.packageName == "br.gov.sp.pcsp.launcher.asracceptance")
        val args = InstrumentationRegistry.getArguments()
        val group = args.getString("provision") ?: error("Informe o grupo de aceite")
        val manifest = LocalAsrHost.manifest(context)
        LocalAsrSmokeFixture.requireFixture(context, manifest)
        val packages = when (group) {
            "sherpa" -> listOf("nemotron-560ms", "tagarela", "nemotron-320ms", "nemotron-1120ms")
            "qualcomm" -> listOf("qualcomm-cpu", "qualcomm-npu")
            "deps" -> {
                NativeDependencyManager.install(context) {}.getOrThrow()
                QairtDependencyManager.install(context) {}.getOrThrow()
                return
            }
            else -> error("Grupo desconhecido")
        }
        val source = File(checkNotNull(context.getExternalFilesDir(null)), "asr-fixtures")
        for (id in packages) {
            if (LocalAsrHost.installer(context).packageInstalled(id, manifest)) continue
            for (entry in LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(id), LocalAsrEngines.abi())) {
                val target = LocalAsrHost.runtime(context).downloadedFile(entry.key)
                if (!target.exists()) {
                    val input = File(source, entry.key)
                    check(input.isFile && input.length() == entry.bytes) { entry.key }
                    input.copyTo(target, bufferSize = 1024 * 1024)
                }
            }
            val result = LocalAsrHost.installPackages(context, listOf(id))
            if (!result.success && id.startsWith("qualcomm-")) {
                val rt = LocalAsrHost.runtime(context)
                val setup = LocalAsrHost.installer(context)
                val blocks = LocalAsrDownloadPolicy.resolvedFiles(manifest, listOf(id), LocalAsrEngines.abi())
                    .associate { requireNotNull(setup.blockIdForKey(it.key)) to rt.downloadedFile(it.key).parentFile!! }
                val engine = LocalAsrEngines.createQualcomm(context, rt, id.removePrefix("qualcomm-"), 2, graph = blocks)
                try {
                    val diagnostic = engine.transcribe(LocalAsrSmokeFixture.requireFixture(context, manifest), { false }) { }
                    error("$id: ${result.message}; diagnóstico: ${diagnostic.status}: ${diagnostic.message}")
                } finally { engine.close() }
            }
            check(result.success) { "$id: ${result.message}" }
            check(LocalAsrHost.installer(context).packageInstalled(id, manifest))
            Log.i(TAG, "Instalado: $id")
        }
    }

    private data class SmokeResult(
        val route: String,
        val backend: String,
        val threads: Int,
        val loadMs: Long,
        val computeMs: Long,
        val samples: Long,
        val finalSha256: String,
        val textChars: Int
    )

    @Test
    fun smoke_forwardOrder_allSixRoutes() {
        val results = runOrder(FORWARD_ORDER)
        assertEquals(FORWARD_ORDER, results.map { it.route })
    }

    @Test
    fun smoke_reverseOrder_allSixRoutes() {
        val results = runOrder(REVERSE_ORDER)
        assertEquals(REVERSE_ORDER, results.map { it.route })
    }

    private fun runOrder(order: List<String>): List<SmokeResult> {
        val manifest = LocalAsrHost.manifest(context)
        val runtime = LocalAsrHost.runtime(context)
        val installer = LocalAsrHost.installer(context)
        assertPrerequisites(manifest, runtime, installer)
        val fixture = LocalAsrSmokeFixture.requireFixture(context, manifest)
        val wav = LocalAsrPcm.readWav(fixture)
        assertEquals("fixture em 16 kHz", LocalAsrPcm.SAMPLE_RATE, wav.sampleRate)

        val results = mutableListOf<SmokeResult>()
        for (route in order) {
            val result = runRoute(route, fixture, wav.samples, manifest)
            results += result
            Log.i(TAG, result.toString())
        }
        return results
    }

    /** Pré-requisitos duros: qualquer ausência falha nomeando o que falta. */
    private fun assertPrerequisites(
        manifest: LocalAsrManifest.Manifest,
        runtime: LocalAsrRuntime,
        installer: LocalAsrInstaller
    ) {
        val missing = mutableListOf<String>()
        for (pkg in listOf(
            "qualcomm-cpu", "qualcomm-npu", "tagarela",
            "nemotron-320ms", "nemotron-560ms", "nemotron-1120ms"
        )) {
            if (!installer.packageInstalled(pkg, manifest)) missing += pkg
        }
        if (!LocalAsrEngines.ensureSherpaRuntime(runtime)) {
            missing += "sherpa-runtime-${LocalAsrEngines.abi()}"
        }
        if (!QairtDependencyManager.isInstalled(context)) {
            missing += "qairt (pacote global do produto)"
        }
        if (QairtDependencyManager.htpArchitecture(context) != "81") {
            missing += "qairt-htp-v81 (stub HTP v81)"
        }
        assertTrue(
            "Provisionamento incompleto para o smoke (instalar pela UI de modelos " +
                "e conferir o QAIRT): faltando=$missing",
            missing.isEmpty()
        )
    }

    private fun runRoute(
        route: String,
        fixture: File,
        samples: ShortArray,
        manifest: LocalAsrManifest.Manifest
    ): SmokeResult = when (route) {
        ROUTE_TAGARELA -> runOfflineRoute(
            route = route,
            backendLabel = "sherpa-offline-cpu",
            threads = LocalAsrSettings.tagarelaThreads(),
            create = {
                LocalAsrEngines.createTagarela(
                    LocalAsrHost.runtime(context),
                    LocalAsrSettings.tagarelaThreads()
                )
            },
            fixture = fixture,
            samples = samples.size.toLong()
        )
        ROUTE_QUALCOMM_CPU -> runQualcommRoute(
            route = route, backend = "cpu", fixture = fixture,
            samples = samples.size.toLong()
        )
        ROUTE_QUALCOMM_NPU -> runQualcommRoute(
            route = route, backend = "npu", fixture = fixture,
            samples = samples.size.toLong()
        )
        else -> runNemotronRoute(
            route = route,
            samples = samples,
            manifest = manifest
        )
    }

    private fun runOfflineRoute(
        route: String,
        backendLabel: String,
        threads: Int,
        create: () -> OfflineEngine,
        fixture: File,
        samples: Long
    ): SmokeResult {
        val loadStart = System.nanoTime()
        val engine = create()
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        try {
            val computeStart = System.nanoTime()
            val outcome = engine.transcribe(fixture, cancel = { false }, progress = { _ -> })
            val computeMs = (System.nanoTime() - computeStart) / 1_000_000
            assertEquals(
                "rota $route deve concluir com sucesso (${outcome.phase}: ${outcome.message})",
                TranscriptionOutcome.Status.SUCCESS,
                outcome.status
            )
            assertTrue("rota $route devolveu texto vazio", outcome.text.isNotBlank())
            assertCancelProbeOffline(route, create)
            return SmokeResult(
                route = route,
                backend = backendLabel,
                threads = threads,
                loadMs = loadMs,
                computeMs = computeMs,
                samples = samples,
                finalSha256 = sha256Text(outcome.text),
                textChars = outcome.text.length
            )
        } finally {
            engine.close()
        }
    }

    private fun assertCancelProbeOffline(route: String, create: () -> OfflineEngine) {
        val engine = create()
        try {
            val probe = File(context.cacheDir, "asr-smoke-fixture.wav")
            if (!probe.isFile) {
                // A fixture externa nao e acessivel aqui; o probe usa o mesmo WAV
                // ja validado: copia curta de silencio basta para o cancelamento.
                LocalAsrPcm.writeWav16Mono(probe, ShortArray(16000))
            }
            val outcome = engine.transcribe(probe, cancel = { true }, progress = { _ -> })
            assertEquals(
                "cancelamento da rota $route deve ser CANCELLED",
                TranscriptionOutcome.Status.CANCELLED,
                outcome.status
            )
        } finally {
            engine.close()
        }
    }

    private fun runQualcommRoute(
        route: String,
        backend: String,
        fixture: File,
        samples: Long
    ): SmokeResult {
        val threads = LocalAsrSettings.qualcommThreads()
        // A15: perfil ÚNICO por criação de motor (nome aleatório, jamais
        // reutilizado nem reutilizável entre tentativas; sem delete de um
        // caminho fixo cujo resultado podia ser ignorado). preparedAt é
        // capturado na criação, antes de qualquer escrita do perfil, e o
        // verificador exige mtime >= preparedAt.
        var profileFile: File? = null
        var profilePreparedAtMillis = 0L
        val createEngine = {
            val attemptProfile: File? = if (backend == "npu") {
                val dir = File(context.cacheDir, "asr-local-smoke").apply { mkdirs() }
                File(dir, "htp-profile-${UUID.randomUUID()}.json").also { created ->
                    profileFile = created
                    profilePreparedAtMillis = System.currentTimeMillis()
                }
            } else {
                null
            }
            LocalAsrEngines.createQualcomm(
                context,
                LocalAsrHost.runtime(context),
                backend,
                threads,
                htpProfileFile = attemptProfile
            )
        }
        val loadStart = System.nanoTime()
        val engine = createEngine()
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        try {
            assertEquals(
                "backend efetivo do encoder na rota $route",
                if (backend == "npu") "qnn-htp" else "cpu",
                engine.encoderBackendLabel()
            )
            val computeStart = System.nanoTime()
            val outcome = engine.transcribe(fixture, cancel = { false }, progress = { _ -> })
            val computeMs = (System.nanoTime() - computeStart) / 1_000_000
            assertEquals(
                "rota $route deve concluir com sucesso (${outcome.phase}: ${outcome.message})",
                TranscriptionOutcome.Status.SUCCESS,
                outcome.status
            )
            assertTrue("rota $route devolveu texto vazio", outcome.text.isNotBlank())
            if (backend == "npu") {
                assertHtpExecuted(
                    profileFile,
                    profilePreparedAtMillis,
                    encoderBackendLabel = engine.encoderBackendLabel(),
                    executionSucceeded = outcome.status == TranscriptionOutcome.Status.SUCCESS &&
                        outcome.text.isNotBlank()
                )
            }
            assertCancelProbeOffline(route, createEngine)
            return SmokeResult(
                route = route,
                backend = engine.encoderBackendLabel(),
                threads = threads,
                loadMs = loadMs,
                computeMs = computeMs,
                samples = samples,
                finalSha256 = sha256Text(outcome.text),
                textChars = outcome.text.length
            )
        } finally {
            engine.close()
        }
    }

    // ---------------------------------------------------------------- A15
    // Regressões fail-closed da prova HTP (A15). O perfil só conta se:
    // (1) for o perfil ÚNICO desta tentativa (nome aleatório por criação de
    // motor, mtime >= preparação — nunca um arquivo reutilizado/deletado-e-
    // talvez-criado); (2) a tentativa correlacionada for a do encoder
    // "qnn-htp" com execução bem-sucedida; (3) contiver o evento EXECUTE como
    // token EXATO (tokenização genérica, sem parse do esquema do perfil QNN:
    // nenhum spec do formato existe no repo, e inventar campos seria assumir
    // um esquema fictício). Limite deliberado: token fresco correlacionado é
    // evidência necessária, não suficiente isolada — não prova a identidade
    // do grafo do encoder nem a ausência de fallback de CPU em outros grafos.
    // A regra pura vive em HtpProfileVerifier (fim deste arquivo), sem I/O,
    // para poder ser exercitada também fora do aparelho se for extraída para
    // o source set principal. Estes casos rodam apenas no aparelho, como
    // todo este arquivo — nunca executados no host.

    private fun scratchProfile(name: String, content: String?): File {
        val dir = File(context.cacheDir, "asr-local-smoke-test").apply { mkdirs() }
        val file = File(dir, name)
        if (content == null) file.delete() else file.writeText(content)
        return file
    }

    @Test
    fun htpProfile_freshWithToken_passes() {
        val preparedAt = System.currentTimeMillis()
        val file = scratchProfile("fresh.txt", "EXECUTE")
        try {
            assertTrue(file.setLastModified(preparedAt + 5_000))
            assertHtpExecuted(file, preparedAt, "qnn-htp", true)
        } finally {
            file.delete()
        }
    }

    @Test
    fun htpProfile_staleFromPreviousAttempt_failsClosed() {
        val preparedAt = System.currentTimeMillis()
        val file = scratchProfile("stale.txt", "EXECUTE")
        try {
            assertTrue(file.setLastModified(preparedAt - 60_000))
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(file, preparedAt, "qnn-htp", true)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun htpProfile_tokenEmbeddedInLargerWord_failsClosed() {
        val preparedAt = System.currentTimeMillis()
        val file = scratchProfile("embedded.txt", "NOEXECUTE_XYZ EXECUTED")
        try {
            assertTrue(file.setLastModified(preparedAt + 5_000))
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(file, preparedAt, "qnn-htp", true)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun htpProfile_emptyOrWhitespaceOnly_failsClosed() {
        val preparedAt = System.currentTimeMillis()
        val empty = scratchProfile("empty.txt", "")
        val blank = scratchProfile("blank.txt", "  \n\t ")
        try {
            assertTrue(empty.setLastModified(preparedAt + 5_000))
            assertTrue(blank.setLastModified(preparedAt + 5_000))
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(empty, preparedAt, "qnn-htp", true)
            }
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(blank, preparedAt, "qnn-htp", true)
            }
        } finally {
            empty.delete()
            blank.delete()
        }
    }

    @Test
    fun htpProfile_missingOrNull_failsClosed() {
        val preparedAt = System.currentTimeMillis()
        val missing = scratchProfile("missing.txt", null)
        assertThrows(AssertionError::class.java) {
            assertHtpExecuted(missing, preparedAt, "qnn-htp", true)
        }
        assertThrows(AssertionError::class.java) {
            assertHtpExecuted(null, preparedAt, "qnn-htp", true)
        }
    }

    @Test
    fun htpProfile_wrongEncoderLabel_failsClosedEvenWithFreshToken() {
        val preparedAt = System.currentTimeMillis()
        val file = scratchProfile("wrong-label.txt", "EXECUTE")
        try {
            assertTrue(file.setLastModified(preparedAt + 5_000))
            // Perfil fresco com token, mas a tentativa correlacionada não é a
            // do encoder HTP: evidência de outra execução não prova esta rota.
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(file, preparedAt, "cpu", true)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun htpProfile_executionNotSucceeded_failsClosedEvenWithFreshToken() {
        val preparedAt = System.currentTimeMillis()
        val file = scratchProfile("not-succeeded.txt", "EXECUTE")
        try {
            assertTrue(file.setLastModified(preparedAt + 5_000))
            assertThrows(AssertionError::class.java) {
                assertHtpExecuted(file, preparedAt, "qnn-htp", false)
            }
        } finally {
            file.delete()
        }
    }

    /**
     * Prova do backend HTP (A15, fail-closed): delega a regra pura a
     * [HtpProfileVerifier] com o perfil único desta tentativa, o rótulo do
     * encoder e o sucesso da execução correlacionada. Qualquer divergência
     * (perfil ausente/vazio/anterior à tentativa, evento EXECUTE não exato,
     * encoder que não é qnn-htp, execução não bem-sucedida) FALHA o smoke —
     * nunca "pula" a prova. Limite: ver o comentário do bloco A15 acima.
     */
    private fun assertHtpExecuted(
        profileFile: File?,
        preparedAtMillis: Long,
        encoderBackendLabel: String,
        executionSucceeded: Boolean
    ) {
        val file = profileFile?.takeIf { it.isFile }
        val content = file?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
        val modifiedAt = file?.lastModified() ?: 0L
        val verdict = HtpProfileVerifier.verify(
            content = content,
            contentModifiedAtMillis = modifiedAt,
            preparedAtMillis = preparedAtMillis,
            encoderBackendLabel = encoderBackendLabel,
            executionSucceeded = executionSucceeded
        )
        assertTrue(
            "prova HTP nao estabelecida para esta tentativa " +
                "(perfil=${profileFile?.absolutePath}, encoder=$encoderBackendLabel): ${verdict.reason}",
            verdict.ok
        )
    }

    private fun runNemotronRoute(
        route: String,
        samples: ShortArray,
        manifest: LocalAsrManifest.Manifest
    ): SmokeResult {
        val modelId = when (route) {
            ROUTE_N320 -> LocalAsrCatalog.N320_ID
            ROUTE_N560 -> LocalAsrCatalog.N560_ID
            else -> LocalAsrCatalog.N1120_ID
        }
        val chunkMs = when (route) {
            ROUTE_N320 -> 320
            ROUTE_N560 -> 560
            else -> 1120
        }
        val threads = LocalAsrSettings.nemotronThreads(LocalAsrSettings.cores())
        var previews = 0
        val engine = LocalAsrEngines.createNemotron(
            LocalAsrHost.runtime(context),
            modelId,
            chunkMs,
            threads
        ) { _, _ -> previews++ }
        val loadStart = System.nanoTime()
        val started = engine.start()
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        try {
            assertEquals(
                "start da rota $route (${started.phase}: ${started.message})",
                TranscriptionOutcome.Status.SUCCESS,
                started.status
            )
            val computeStart = System.nanoTime()
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(samples.size, offset + 1600)
                engine.acceptSamples(samples.copyOfRange(offset, end))
                offset = end
            }
            val outcome = engine.finish()
            val computeMs = (System.nanoTime() - computeStart) / 1_000_000
            assertEquals(
                "rota $route deve concluir com sucesso (${outcome.phase}: ${outcome.message})",
                TranscriptionOutcome.Status.SUCCESS,
                outcome.status
            )
            assertTrue("rota $route devolveu texto vazio", outcome.text.isNotBlank())
            assertTrue("rota $route nao publicou nenhuma previa", previews > 0)
            assertCancelProbeStreaming(route, modelId, chunkMs, threads, samples)
            return SmokeResult(
                route = route,
                backend = "sherpa-online-cpu",
                threads = threads,
                loadMs = loadMs,
                computeMs = computeMs,
                samples = samples.size.toLong(),
                finalSha256 = sha256Text(outcome.text),
                textChars = outcome.text.length
            )
        } finally {
            engine.close()
        }
    }

    private fun assertCancelProbeStreaming(
        route: String,
        modelId: String,
        chunkMs: Int,
        threads: Int,
        samples: ShortArray
    ) {
        val engine = LocalAsrEngines.createNemotron(
            LocalAsrHost.runtime(context), modelId, chunkMs, threads
        )
        try {
            val started = engine.start()
            assertEquals(
                "start do probe de cancelamento $route",
                TranscriptionOutcome.Status.SUCCESS,
                started.status
            )
            engine.acceptSamples(samples.copyOf(minOf(samples.size, 1600)))
            engine.cancel()
            val outcome = engine.finish()
            assertEquals(
                "cancelamento da rota $route deve ser CANCELLED",
                TranscriptionOutcome.Status.CANCELLED,
                outcome.status
            )
        } finally {
            engine.close()
        }
    }

    private fun sha256Text(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "AsrSmoke"
        private const val ROUTE_TAGARELA = "tagarela"
        private const val ROUTE_N320 = "nemotron-320ms"
        private const val ROUTE_N560 = "nemotron-560ms"
        private const val ROUTE_N1120 = "nemotron-1120ms"
        private const val ROUTE_QUALCOMM_CPU = "qualcomm-cpu"
        private const val ROUTE_QUALCOMM_NPU = "qualcomm-npu"

        private val FORWARD_ORDER = listOf(
            ROUTE_TAGARELA, ROUTE_N320, ROUTE_N560, ROUTE_N1120,
            ROUTE_QUALCOMM_CPU, ROUTE_QUALCOMM_NPU
        )
        private val REVERSE_ORDER = FORWARD_ORDER.reversed()
    }
}

/**
 * Regra pura (sem I/O) da prova de execução HTP do smoke (A15).
 *
 * Recebe o conteúdo já lido do perfil da tentativa, seus tempos, o rótulo do
 * encoder e se a execução correlacionada foi bem-sucedida. Falha fechado em
 * qualquer divergência. O evento EXECUTE é exigido como token EXATO após
 * tokenização genérica por delimitadores não-palavra: assim nenhum campo ou
 * esquema do formato do perfil é assumido (nenhum spec dele existe no repo).
 *
 * Limites deliberados: (a) um token EXECUTE fresco prova que ALGO executou
 * nesta janela correlacionada, não que o grafo do encoder foi o executado
 * nem que não houve fallback de CPU em outros grafos — essa correlação fina
 * exigiria o esquema documentado do perfil, que não temos; (b) EXECUTE embutido
 * em palavra maior (EXECUTE_GRAPH, EXECUTED) NÃO conta: com o formato real
 * desconhecido, preferimos falhar fechado a aceitar substring.
 */
internal object HtpProfileVerifier {

    /** Veredito: [ok] falso sempre traz o [reason] da primeira divergência. */
    data class Verdict(val ok: Boolean, val reason: String = "")

    private val tokenDelimiter = Regex("[^A-Za-z0-9_]+")

    fun verify(
        content: String?,
        contentModifiedAtMillis: Long,
        preparedAtMillis: Long,
        encoderBackendLabel: String,
        executionSucceeded: Boolean
    ): Verdict {
        if (encoderBackendLabel != "qnn-htp") {
            return Verdict(false, "encoder nao e qnn-htp: '$encoderBackendLabel'")
        }
        if (!executionSucceeded) {
            return Verdict(false, "execucao correlacionada nao foi bem-sucedida")
        }
        if (content == null) {
            return Verdict(false, "perfil ausente ou ilegivel nesta tentativa")
        }
        if (content.isBlank()) {
            return Verdict(false, "perfil vazio nesta tentativa")
        }
        if (contentModifiedAtMillis < preparedAtMillis) {
            return Verdict(
                false,
                "perfil anterior a preparacao desta tentativa " +
                    "(mtime=$contentModifiedAtMillis < preparadoEm=$preparedAtMillis): evidencia stale"
            )
        }
        val hasExactExecute = content.split(tokenDelimiter).any { it == EXECUTE_TOKEN }
        if (!hasExactExecute) {
            return Verdict(false, "sem evento EXECUTE exato no perfil desta tentativa")
        }
        return Verdict(true)
    }

    private const val EXECUTE_TOKEN = "EXECUTE"
}
