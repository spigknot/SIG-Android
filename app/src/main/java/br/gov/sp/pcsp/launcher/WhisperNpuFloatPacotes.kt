package br.gov.sp.pcsp.launcher

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * R130/T03 — pacote NPU **por modelo** instalado no produto (`tiny`, `base` e
 * `small`), lido do layout do instalador.
 *
 * Até a R129 este objeto só conhecia a família FP16 (`whisper-npu-float`). O
 * `small` é W8A16 e precisa do mesmo serviço — estado verificado por modelo,
 * antes de qualquer rota —, então o layout passa a ter uma raiz por tipo de
 * pacote (`whisper-npu-float` para FP16, `whisper-npu-w8a16` para W8A16), sem
 * tocar no pacote já instalado dos menores:
 *
 *     <no_backup>/whisper-npu-float/<modelo>/<versão>/
 *     <no_backup>/whisper-npu-w8a16/<modelo>/<versão>/
 *
 * O `turbo` **não** entra aqui: ele continua no gerenciador próprio
 * (`WhisperOrtNpuPacote`, layout `whisper-npu/<versão>`), com v2/v3 pinados.
 *
 * `estado` responde `Pronto` só com manifesto do contrato + bytes e SHA-256
 * conferidos. O SHA dos ~117/340 MB é pago **uma vez por processo**; a checagem
 * de bytes continua sempre. Nada aqui baixa, extrai ou apaga: só lê.
 */
object WhisperNpuFloatPacotes {

    private const val ROOT_FLOAT = "whisper-npu-float"
    private const val ROOT_QUANT = "whisper-npu-w8a16"

    /** Situação do pacote de um modelo. */
    sealed class Estado {
        /**
         * Manifesto e conteúdo conferidos: o backend do tipo pode abrir.
         *
         * [float] vale para a família FP16 e [quant] para o W8A16 do `small` —
         * nunca os dois, e nunca nenhum: `Pronto` sem descritor de pacote seria
         * uma rota aberta sem contrato.
         */
        data class Pronto(
            val dir: File,
            val versao: String,
            val float: PacoteFloat? = null,
            val quant: PacoteQuant? = null,
            /** R133/T02 (B2) — SHA-256 medido de cada derivado `-i16` (W8A16). */
            val shaDerivados: Map<String, String> = emptyMap(),
        ) : Estado() {
            /** Descritor FP16 (erro se o pacote for W8A16). */
            val pacote: PacoteFloat
                get() = requireNotNull(float) { "pacote quantizado nao tem PacoteFloat" }

            /** Descritor W8A16 (erro se o pacote for FP16). */
            val quantizado: PacoteQuant
                get() = requireNotNull(quant) { "pacote float nao tem PacoteQuant" }

            val melBins: Int get() = float?.melBins ?: quantizado.melBins

            val tipo: WhisperNpuModelos.TipoPacote
                get() = if (float != null) WhisperNpuModelos.TipoPacote.FLOAT_FP16
                else WhisperNpuModelos.TipoPacote.W8A16
        }

        /** Modelo sem pacote instalado. */
        data class Ausente(val motivo: String) : Estado()

        /** Pacote presente, mas não é o do contrato (manifesto/SHA/bytes). */
        data class Invalido(val motivo: String) : Estado()
    }

    /**
     * Raiz dos pacotes por TIPO (FP16 x W8A16) e **SoC**. O SM8550 mantém
     * exatamente as pastas já publicadas (`whisper-npu-float/...`,
     * `whisper-npu-w8a16/...`); o SM8850 ganha um nível `SM8850` para nunca
     * colidir com o pacote do outro SoC.
     */
    fun raizParaSoc(noBackupDir: File, tipo: WhisperNpuModelos.TipoPacote, socModelo: String?): File {
        val base = File(noBackupDir, if (tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16) ROOT_FLOAT else ROOT_QUANT)
        return if (WhisperOrtHtpAdmissao.normalizarSoc(socModelo) == WhisperOrtHtpAdmissao.SOC_SM8850) {
            File(base, WhisperOrtHtpAdmissao.SOC_SM8850)
        } else {
            base
        }
    }

    /** Raiz dos pacotes por TIPO e SoC para um `Context`. */
    fun raiz(
        context: Context,
        tipo: WhisperNpuModelos.TipoPacote,
        socModelo: String?,
    ): File = raizParaSoc(context.noBackupFilesDir, tipo, socModelo)

    /** Resultado do último [estado] por modelo, para não rehashar a cada job. */
    private val verificados = ConcurrentHashMap<String, Estado>()

    /**
     * INT-29 — estado para a TELA. É decidido só pelo resultado já verificado
     * neste processo ou pela conferência rápida; nunca dispara hash na thread
     * chamadora. A verificação completa é agendada em segundo plano em
     * [verificarEmSegundoPlano] e grava o resultado em [verificados].
     */
    internal enum class EstadoTela { PRESENTE, AUSENTE, CORROMPIDO }

    private val telaLock = Any()
    private val verificacoesTela = HashMap<String, Any>()
    private val telaExecutor = Executors.newSingleThreadExecutor { tarefa ->
        Thread(tarefa, "whisper-npu-tela-verificar").apply { isDaemon = true }
    }

    private fun chaveMemo(modelo: String, socModelo: String?): String =
        "$modelo|${WhisperOrtHtpAdmissao.normalizarSoc(socModelo)}"

    /** Limpa o memo do processo (teste/instrumentação). */
    @VisibleForTesting
    internal fun reiniciarParaTeste() {
        synchronized(telaLock) {
            verificados.clear()
            verificacoesTela.clear()
        }
    }

    /** Esquece a verificação de um modelo (depois de instalar/reinstalar). */
    internal fun esquecer(modelo: String) {
        synchronized(telaLock) {
            verificados.keys.removeIf { it == modelo || it.startsWith("$modelo|") }
            verificacoesTela.keys.removeIf { it == modelo || it.startsWith("$modelo|") }
        }
    }

    /** Resultado completo já verificado neste processo, se houver. Não hasheia. */
    fun estadoJaVerificado(context: Context, modelo: String?, socModelo: String?): Estado? {
        val contrato = contratoComPacote(modelo, socModelo) ?: return null
        val memo = chaveMemo(contrato.id, socModelo)
        return synchronized(telaLock) { verificados[memo] }
    }

    /**
     * INT-29 — decisão pura da tela. Resultado completo já conhecido manda
     * (inclusive `Invalido`, para um pacote reprovado continuar corrompido);
     * sem ele, vale a conferência rápida. Nunca recebe nem lê hash.
     */
    internal fun estadoTela(
        jaVerificado: Estado?,
        diretorioExiste: Boolean,
        rapido: Boolean,
    ): EstadoTela = when (jaVerificado) {
        is Estado.Pronto -> EstadoTela.PRESENTE
        is Estado.Ausente -> EstadoTela.AUSENTE
        is Estado.Invalido -> EstadoTela.CORROMPIDO
        null -> when {
            !diretorioExiste -> EstadoTela.AUSENTE
            rapido -> EstadoTela.PRESENTE
            else -> EstadoTela.CORROMPIDO
        }
    }

    /**
     * INT-29 — agenda UMA verificação completa por modelo/processo, sem nunca
     * bloquear quem chamou. O resultado (Pronto ou Invalido) fica em
     * [verificados] e passa a valer para a próxima leitura de tela; um
     * `Invalido` nunca é sobrescrito pela conferência rápida.
     */
    internal fun verificarEmSegundoPlano(
        context: Context,
        modelo: String?,
        socModelo: String?,
    ): Boolean {
        val contrato = contratoComPacote(modelo, socModelo) ?: return false
        val memo = chaveMemo(contrato.id, socModelo)
        val token = Any()
        synchronized(telaLock) {
            if (verificados.containsKey(memo) || verificacoesTela.containsKey(memo)) return false
            verificacoesTela[memo] = token
        }
        val ctx = context.applicationContext ?: context
        val agendou = runCatching {
            telaExecutor.execute {
                val estado = runCatching {
                    estadoEm(dirDoModelo(ctx, contrato.id, socModelo), contrato, socModelo = socModelo)
                }.getOrNull()
                synchronized(telaLock) {
                    if (verificacoesTela[memo] === token) {
                        if (estado != null) verificados[memo] = estado
                        verificacoesTela.remove(memo)
                    }
                }
            }
        }.isSuccess
        if (!agendou) {
            synchronized(telaLock) {
                if (verificacoesTela[memo] === token) verificacoesTela.remove(memo)
            }
        }
        return agendou
    }

    /**
     * Contrato float do modelo, ou `null` quando o modelo não é da família FP16
     * (o turbo e o small usam o pacote W8A16).
     */
    fun contratoFloat(modelo: String?): WhisperNpuModelos.Contrato? =
        WhisperNpuModelos.contratoDe(modelo)
            ?.takeIf { it.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16 }

    /**
     * Contrato de pacote **instalável por modelo** nesta build: `tiny`, `base` e
     * `small`. O `turbo` fica de fora de propósito — ele tem gerenciador próprio
     * e o pacote dele não é reempacotado nesta rodada.
     */
    fun contratoComPacote(
        modelo: String?,
        socModelo: String?,
    ): WhisperNpuModelos.Contrato? =
        WhisperNpuModelos.contratoDe(modelo)?.takeIf {
            it.id != WhisperNpuModelos.TURBO.id && it.artefatoParaSoc(socModelo) != null
        }

    /** Diretório do pacote do modelo para a versão corrente do contrato. */
    fun dirDoModelo(
        context: Context,
        modelo: String,
        socModelo: String?,
    ): File? {
        val contrato = contratoComPacote(modelo, socModelo) ?: return null
        val artefato = contrato.artefatoParaSoc(socModelo) ?: return null
        return File(
            WhisperNpuInstalador.dirDoPacote(
                raiz(context, contrato.tipo, socModelo).absolutePath,
                contrato.id,
                artefato.versao,
            ),
        )
    }

    /**
     * Estado do pacote do modelo. [hash] é injetável para o teste provar a
     * recusa por SHA sem arquivos grandes.
     */
    fun estado(
        context: Context,
        modelo: String?,
        hash: (File) -> String = { sha256(it) },
        socModelo: String?,
    ): Estado {
        val contrato = contratoComPacote(modelo, socModelo)
            ?: return Estado.Ausente("modelo sem pacote por modelo neste SoC: $modelo ($socModelo)")
        val memo = chaveMemo(contrato.id, socModelo)
        synchronized(telaLock) { verificados[memo]?.let { return it } }
        val estado = estadoEm(dirDoModelo(context, contrato.id, socModelo), contrato, hash, socModelo)
        return synchronized(telaLock) {
            verificados.putIfAbsent(memo, estado) ?: estado
        }
    }

    /**
     * R133/T02 (B2) — estado a partir do DIRETÓRIO, sem Android (seam de teste).
     *
     * Defeito apontado pela revisão: `estado` aceitava o diretório com manifesto,
     * bytes e SHA dos itens, mas **não** exigia o marcador `.installed` (quem
     * promoveu foi o staging?) nem o SHA dos derivados `-i16` do `small` (o HTP
     * abre o DERIVADO, não o original). Resultado: um derivado alterado com o
     * mesmo tamanho e um diretório sem marcador respondiam `Pronto`.
     *
     * Agora, para responder `Pronto`: manifesto do contrato e sua versão, bytes e
     * SHA-256 de cada item, marcador `.installed` com `verificado=<versão>` do
     * manifesto e — no W8A16 — marcador `.i16.json` e SHA-256 de cada derivado.
     */
    internal fun estadoEm(
        dir: File?,
        contrato: WhisperNpuModelos.Contrato,
        hash: (File) -> String = { sha256(it) },
        socModelo: String?,
    ): Estado {
        if (dir == null || !dir.isDirectory) return Estado.Ausente("sem diretorio em $dir")
        val textoManifesto = runCatching {
            File(dir, WhisperNpuInstalador.NOME_MANIFESTO).readText()
        }.getOrElse { return Estado.Invalido("manifesto: ${it.message}") }
        val manifesto = runCatching { WhisperNpuModelos.lerManifesto(textoManifesto, contrato, socModelo) }
            .getOrElse { return Estado.Invalido("manifesto: ${it.message}") }
        // R133/T02 (B2) — marcador de instalação promovida, com a versão do
        // manifesto: o diretório só é `Pronto` se veio do staging verificado.
        val marcador = File(dir, WhisperNpuInstalador.MARCADOR)
        if (!marcador.isFile) return Estado.Invalido("marcador ausente")
        val textoMarcador = runCatching { marcador.readText() }.getOrNull()
            ?: return Estado.Invalido("marcador ilegivel")
        if (!textoMarcador.contains("verificado=${manifesto.versao}")) {
            return Estado.Invalido("marcador de outra versao: ${textoMarcador.trim().take(60)}")
        }
        // Bytes primeiro (barato) e depois o SHA (caro), como no pacote do turbo.
        for (item in manifesto.itens) {
            val arquivo = File(dir, item.nome)
            if (!arquivo.isFile) return Estado.Invalido("ausente:${item.nome}")
            if (arquivo.length() != item.bytes) return Estado.Invalido("tamanho:${item.nome}")
        }
        val shaItens = HashMap<String, String>(manifesto.itens.size)
        for (item in manifesto.itens) {
            val medido = hash(File(dir, item.nome))
            if (!medido.equals(item.sha256, ignoreCase = true)) return Estado.Invalido("sha:${item.nome}")
            shaItens[item.nome] = medido
        }
        if (contrato.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16) {
            val pacote = runCatching { PacoteFloat.ler(textoManifesto) }
                .getOrElse { return Estado.Invalido("pacote: ${it.message}") }
            return Estado.Pronto(dir, manifesto.versao, float = pacote)
        }
        val quant = runCatching { PacoteQuant.ler(textoManifesto, contrato, socModelo) }
            .getOrElse { return Estado.Invalido("pacote: ${it.message}") }
        // R133/T02 (B2) — SHA de CADA derivado `-i16`: é o derivado que o HTP abre.
        WhisperNpuDerivados.verificar(dir, quant) { nome -> shaItens[nome] }?.let {
            return Estado.Invalido("derivado: $it")
        }
        val shaDerivados = WhisperNpuDerivados.mapa(dir, quant).mapValues { (_, arquivo) -> hash(arquivo) }
        return Estado.Pronto(dir, manifesto.versao, quant = quant, shaDerivados = shaDerivados)
    }

    /** `true` quando o pacote do modelo está pronto neste processo. */
    fun pronto(
        context: Context,
        modelo: String?,
        socModelo: String?,
    ): Boolean = estado(context, modelo, socModelo = socModelo) is Estado.Pronto

    /**
     * Conferência BARATA para a tela: manifesto do contrato, marcador
     * `.installed` coerente e existência/tamanho de cada arquivo — **sem** SHA.
     * É o que o menu/rótulo pode chamar na thread de UI; o hash completo continua
     * no [estado], pago na abertura.
     *
     * R133/T02 (B2) — `prontoRapido` nunca admite sem `.installed`: um diretório
     * extraído direto no destino (sem promoção por staging) não é pacote pronto.
     */
    fun prontoRapido(
        context: Context,
        modelo: String?,
        socModelo: String?,
    ): Boolean {
        val contrato = contratoComPacote(modelo, socModelo) ?: return false
        return prontoRapidoEm(dirDoModelo(context, contrato.id, socModelo), contrato, socModelo)
    }

    /** Seam sem Android do [prontoRapido] (mesmas regras). */
    internal fun prontoRapidoEm(
        dir: File?,
        contrato: WhisperNpuModelos.Contrato,
        socModelo: String?,
    ): Boolean {
        if (dir == null || !dir.isDirectory) return false
        val manifesto = runCatching {
            WhisperNpuModelos.lerManifesto(File(dir, WhisperNpuInstalador.NOME_MANIFESTO).readText(), contrato, socModelo)
        }.getOrNull() ?: return false
        val marcador = File(dir, WhisperNpuInstalador.MARCADOR)
        if (!marcador.isFile) return false
        val textoMarcador = runCatching { marcador.readText() }.getOrNull() ?: return false
        if (!textoMarcador.contains("verificado=${manifesto.versao}")) return false
        if (!manifesto.itens.all { item ->
                val arquivo = File(dir, item.nome)
                arquivo.isFile && arquivo.length() == item.bytes
            }
        ) {
            return false
        }
        if (contrato.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16) return true
        // No `small` a rota abre os derivados: sem os três (e sem `.i16.json`) não
        // há o que abrir — e não é a tela que deve regravá-los.
        val quant = runCatching {
            PacoteQuant.ler(File(dir, WhisperNpuInstalador.NOME_MANIFESTO).readText(), contrato, socModelo)
        }.getOrNull() ?: return false
        if (!WhisperNpuDerivados.prontos(dir, quant)) return false
        return WhisperNpuDerivados.mapa(dir, quant).values.all { it.isFile && it.length() > 0 }
    }

    /** Bytes já ocupados pelo pacote do modelo em disco (0 quando inexistente). */
    fun bytesEmDisco(
        context: Context,
        modelo: String?,
        socModelo: String?,
    ): Long {
        val dir = contratoComPacote(modelo, socModelo)?.let { dirDoModelo(context, it.id, socModelo) } ?: return 0L
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun sha256(arquivo: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        arquivo.inputStream().use { entrada ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = entrada.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
