package br.gov.sp.pcsp.launcher

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * R100 §2.4 — ROTA HTP do PRODUTO: encoder EPContext W8A16 no QNN HTP com os
 * decoders INT8 do produto em CPU.
 *
 * É a rota provada na R97 sem sandbox, sem reflexão e sem job de laboratório:
 * a Activity, a rota de arquivo e o cache não sabem que ela existe — a fábrica
 * do cache pergunta, recebe `null`/recusa e segue em CPU.
 *
 * Contratos:
 * - `iniciar` é idempotente e chamado no corpo de `WhisperOrtRoute.executar`;
 * - a admissão é a [WhisperOrtHtpAdmissao] (SoC, pacote verificado, histórico);
 * - carregar ORT/QNN e abrir a sessão acontece UMA vez; qualquer falha desliga o
 *   HTP **no processo** e é contada para o desligamento entre processos;
 * - o log leva só rota, SoC, versão do pacote, tempos e motivo — nunca texto,
 *   áudio ou caminho de arquivo do usuário.
 */
object WhisperOrtHtpRota {

    private const val TAG = "WhisperOrtHtp"
    private const val PREFS = "whisper_ort_htp"
    private const val CHAVE_FALHAS = "falhas"
    private const val CHAVE_VERSAO = "versao"

    /** R130/T02 — contador de falhas por IDENTIDADE NPU (prefixo da chave). */
    private const val PREFIXO_FALHAS = "falhas:"
    private const val ENTRADA = "input_features"
    private const val HTP_MODE = "burst"

    /** Recusa tipada da fábrica: o produtor troca para CPU e registra o motivo. */
    open class Recusa(val motivo: String) : IllegalStateException("htp-recusa: $motivo")

    @Volatile private var app: Context? = null
    @Volatile private var iniciado = false

    /**
     * R130/T02 — DESLIGAMENTO por IDENTIDADE, não por processo.
     *
     * Antes havia um único booleano: uma falha de pacote do `tiny` desligava a
     * NPU do processo inteiro e tirava o `turbo` do ar. Agora cada identidade
     * (modelo|SoC|versão|SHA) tem o seu estado, e só uma falha de **runtime
     * compartilhado** (QAIRT, bibliotecas, carregamento) desliga tudo.
     */
    private val identidadesDesligadas = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile private var runtimeCompartilhadoQuebrado = false
    @Volatile private var motivoIndisponivel: String? = "nao_avaliado"
    @Volatile private var manifesto: WhisperOrtNpuPacote.Manifesto? = null
    @Volatile private var dirPacote: File? = null
    @Volatile private var ortCarregado = false
    @Volatile private var qnnCarregado = false
    @Volatile private var ultimoLoadMs = 0L

    /** `true` quando o pacote já foi conferido por SHA neste processo. */
    @Volatile private var pacoteVerificado = false

    /**
     * R133/T02 (B1) — SNAPSHOT congelado na admissão do pacote do turbo.
     *
     * Produzido por [WhisperNpuSnapshot.verificar] no caminho REAL (a partir de
     * [pacoteVerificadoEm]): manifesto, diretório, versão, SHA-256 inteiro de
     * cada item e geração por conteúdo. É este valor que a chave do cache carrega
     * e que a abertura consulta — nunca `dirAtivo`, que muda de versão por fora
     * do processo.
     */
    @Volatile private var snapshotTurbo: WhisperNpuSnapshot.Verificado? = null

    /**
     * R134/T02 (B1) — snapshots dos menores, por modelo (`tiny`/`base`/`small`).
     *
     * O singleton [snapshotTurbo] só cobre o turbo; a rota dos menores usava o
     * snapshot do turbo (modelo errado) ou nenhum. Cada modelo agora congela o
     * seu próprio diretório na admissão.
     */
    private val snapshotsMenores = java.util.concurrent.ConcurrentHashMap<String, WhisperNpuSnapshot.Verificado>()

    /** Snapshot da versão do turbo admitida neste processo (`null` sem pacote). */
    @VisibleForTesting
    internal fun snapshotDoPacote(): WhisperNpuSnapshot.Verificado? = snapshotTurbo

    /** Snapshot do modelo pedido (`turbo` → [snapshotDoPacote]). */
    @VisibleForTesting
    internal fun snapshotDoModelo(modelo: String?): WhisperNpuSnapshot.Verificado? =
        if (modelo == WhisperNpuModelos.TURBO.id) snapshotTurbo else snapshotsMenores[modelo]

    /** Duração da conferência rápida feita no início deste processo. */
    @Volatile private var conferenciaMs = 0L

    /** Detalhe da conferência rápida (motivo da recusa/reverificação). */
    @Volatile private var detalheConferencia: String? = null

    /** Identidades que já contaram falha neste processo. */
    private val contouFalhaNesteProcesso = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * Idempotente: chamado a cada pedido, guarda o contexto e faz a
     * **conferência rápida** do pacote da NPU. Não baixa nada (R101 §T03): o
     * download é ação explícita do usuário na tela.
     */
    fun iniciar(context: Context) {
        val anterior = app
        app = context.applicationContext
        if (!iniciado) {
            synchronized(this) {
                if (!iniciado) {
                    iniciado = true
                    val ctx = app ?: return
                    conferirPacote(ctx)
                }
            }
        }
        if (anterior == null) {
            android.util.Log.i(TAG, "rota HTP inicializada: " + descricaoSoC())
        }
    }

    /**
     * R105/T01 — CONFERÊNCIA RÁPIDA no início do processo, no padrão do QAIRT e
     * das dependências nativas: marcador da versão + existência + tamanho + data
     * de cada arquivo. Sem hash de 646 MiB, ela cabe antes do primeiro pedido e é
     * o que permite ADMITIR a HTP já na primeira transcrição do processo.
     *
     * Os três desfechos ([WhisperOrtNpuPacote.Conferencia]):
     * - conformidade: admitido na hora; marcador do formato anterior também é
     *   admitido e a verificação completa é agendada só para regravar a data;
     * - reverificação: a rota fica em CPU até a verificação completa (SHA) passar;
     * - recusa (tamanho/data divergentes): a rota fica em CPU — o pacote em disco
     *   não é o pacote conferido e não há o que reverificar.
     */
    private fun conferirPacote(ctx: Context) {
        val inicio = System.nanoTime()
        val soc = socModelo()
        val resultado = runCatching { WhisperOrtNpuPacote.conferenciaRapida(ctx, soc) }.getOrNull()
        conferenciaMs = (System.nanoTime() - inicio) / 1_000_000
        when (resultado) {
            is WhisperOrtNpuPacote.Conferencia.Ok -> {
                detalheConferencia = if (resultado.legado) "marcador_legado" else "ok"
                pacoteVerificado(resultado.manifesto)
                android.util.Log.i(
                    TAG,
                    "conferencia rapida ok legado=${resultado.legado} ms=$conferenciaMs " +
                        "versao=${resultado.manifesto.versao} arquivos=${resultado.manifesto.itens.size}",
                )
                if (resultado.legado) {
                    // Marcador do formato anterior: já foi admitido este processo
                    // e a verificação completa só grava a impressão de disco.
                    runCatching { WhisperOrtNpuPacote.verificarEmSegundoPlano(ctx, soc) }
                }
            }
            is WhisperOrtNpuPacote.Conferencia.Reverificar -> {
                detalheConferencia = "reverificar:" + resultado.motivo
                pacoteIndisponivel("verificacao:" + resultado.motivo)
                runCatching { WhisperOrtNpuPacote.verificarEmSegundoPlano(ctx, soc) }
                    .onFailure { android.util.Log.w(TAG, "verificacao do pacote falhou: ${it.message}") }
            }
            is WhisperOrtNpuPacote.Conferencia.Recusar -> {
                detalheConferencia = "recusa:" + resultado.motivo
                pacoteIndisponivel("conferencia:" + resultado.motivo)
                // R106/T02 — a recusa continua mandando ESTE pedido para a CPU,
                // mas a verificação completa por SHA é agendada sozinha (uma vez
                // por processo). Se o SHA conferir, o marcador é regravado com a
                // impressão de disco atual e a HTP volta no pedido seguinte, sem
                // ação do usuário e sem download.
                //
                // Exceção deliberada: pacote JÁ marcado como CORROMPIDO não é
                // reverificado sozinho — a verificação completa já rodou e falhou,
                // nada é apagado, e a saída é a ação explícita do usuário na
                // entrada fixa ("Verificar novamente" ou "Reinstalar"). Sem isso,
                // cada abertura da tela varreria 646 MiB e readmitiria sozinha.
                if (!resultado.motivo.startsWith("corrompido:")) {
                    runCatching { WhisperOrtNpuPacote.verificarEmSegundoPlano(ctx, soc) }
                        .onFailure { android.util.Log.w(TAG, "revalidacao do pacote falhou: ${it.message}") }
                }
            }
            null -> {
                detalheConferencia = "erro:conferencia"
                pacoteIndisponivel("verificacao:conferencia_falhou")
                runCatching { WhisperOrtNpuPacote.verificarEmSegundoPlano(ctx, soc) }
            }
        }
    }

    /** Tempo da conferência rápida deste processo (vai para o recibo da C14). */
    fun conferenciaMs(): Long = conferenciaMs

    /**
     * Chamado pelo [WhisperOrtNpuPacote] quando a verificação completa passou.
     *
     * R117 §T01 (correção da C6 da R116) — o diretório do pacote é o **da versão
     * do manifesto verificado**. Antes desta correção ele vinha de
     * `dirDaVersao(app)`, que sempre aponta para o v3: com o v2 ativo e o v3
     * ausente a sessão procurava o wrapper no lugar errado, recusava com
     * "wrapper ausente" e a transcrição caía para a CPU sem aceleração.
     */
    fun pacoteVerificado(manifesto: WhisperOrtNpuPacote.Manifesto) {
        // O turbo é o único pacote gerenciado por WhisperOrtNpuPacote; o SoC
        // vem do próprio manifesto verificado (SM8550/73 ou SM8850/81).
        val soc = WhisperOrtHtpAdmissao.normalizarSoc(manifesto.soc)
            .ifBlank { WhisperOrtHtpAdmissao.normalizarSoc(socModelo()) }
        pacoteVerificadoEm(app?.let { WhisperOrtNpuPacote.raiz(it, soc) }, manifesto)
        // R133/T02 (B1) — a verificação do caminho REAL (instalação/verificação
        // completa do pacote) congela o snapshot que a chave e a abertura usam.
        val resultado = capturarSnapshot()
        android.util.Log.i(
            TAG,
            "pacote verificado versao=${manifesto.versao} soc=${manifesto.soc} " +
                "arquivos=${manifesto.itens.size} dir=${dirPacote?.name ?: "-"} " +
                "snapshot=${if (snapshotTurbo != null) "ok" else "recusado"} " +
                "motivo=${motivoIndisponivel ?: "-"}",
        )
        if (resultado is WhisperNpuSnapshot.Resultado.Recusa) {
            android.util.Log.w(TAG, "snapshot recusado: ${resultado.tipo.name}:${resultado.motivo}")
        }
    }

    /**
     * R133/T02 (B1) — captura o snapshot do diretório do pacote admitido.
     *
     * Chama [WhisperNpuSnapshot.verificar] (manifesto + bytes + SHA inteiro +
     * geração por conteúdo) e guarda o resultado. [hash] é injetável para o teste
     * provar a captura e a recusa sem 1 GB de arquivos.
     */
    @VisibleForTesting
    internal fun capturarSnapshot(
        raiz: File? = app?.let { WhisperOrtNpuPacote.raiz(it, socModelo()) },
        modelo: String? = WhisperNpuModelos.TURBO.id,
        hash: (File) -> String = { WhisperNpuSnapshot.hashComMemo(it) },
    ): WhisperNpuSnapshot.Resultado? {
        val dir = dirPacote ?: manifesto?.let { raiz?.let { r -> WhisperOrtNpuPacote.dirDoManifesto(r, it) } }
        if (dir == null) {
            snapshotTurbo = null
            motivoIndisponivel = "snapshot: sem diretorio"
            return null
        }
        val resultado = WhisperNpuSnapshot.verificar(dir, modelo, socModelo(), hash)
        snapshotTurbo = (resultado as? WhisperNpuSnapshot.Resultado.Ok)?.verificado
        motivoIndisponivel = when (resultado) {
            is WhisperNpuSnapshot.Resultado.Recusa ->
                "snapshot:${resultado.tipo.name.lowercase()}:${resultado.motivo}"
            is WhisperNpuSnapshot.Resultado.Ok -> null
        }
        return resultado
    }

    /**
     * R134/T02 (B1) — captura o snapshot do diretório de um menor admitido.
     *
     * O turbo usa [capturarSnapshot]; os menores (`tiny`/`base`/`small`) usam
     * este seam com o diretório `Pronto` da admissão. Divergência posterior
     * (`snapshot.mudou()`) vira [RecusaIdentidade] na abertura.
     */
    @VisibleForTesting
    internal fun capturarSnapshotModelo(
        modelo: String,
        dir: File,
        hash: (File) -> String = { WhisperNpuSnapshot.hashComMemo(it) },
    ): WhisperNpuSnapshot.Resultado {
        val resultado = WhisperNpuSnapshot.verificar(dir, modelo, socModelo(), hash)
        if (resultado is WhisperNpuSnapshot.Resultado.Ok) {
            snapshotsMenores[modelo] = resultado.verificado
        } else {
            snapshotsMenores.remove(modelo)
        }
        return resultado
    }

    /**
     * Seam da anotação de pacote verificado, sem Android: recebe a RAIZ do pacote
     * e resolve o diretório pela versão do manifesto. O produto passa
     * `raiz(context)`; o teste JVM passa um diretório temporário e prova a C6
     * (v2 verificado com o v3 ausente), o v3 verificado e a troca no meio do
     * processo.
     */
    @VisibleForTesting
    internal fun pacoteVerificadoEm(raiz: File?, manifesto: WhisperOrtNpuPacote.Manifesto) {
        this.manifesto = manifesto
        this.dirPacote = raiz?.let { WhisperOrtNpuPacote.dirDoManifesto(it, manifesto) }
        // A anotação sozinha não é snapshot: o snapshot de uma versão anterior não
        // pode continuar valendo para a que acabou de ser anotada.
        snapshotTurbo = null
        pacoteVerificado = true
        motivoIndisponivel = null
    }

    /** Diretório do pacote em uso (v2 verificado quando o v3 não chegou). */
    @VisibleForTesting
    internal fun dirPacoteAtual(): File? = dirPacote

    /** Nome da chave persistida de falhas de uma identidade (`falhas:<identidade>`). */
    fun chaveDeFalhas(identidade: String): String = PREFIXO_FALHAS + identidade

    /** `true` quando a conferência deste processo terminou com pacote verificado. */
    @VisibleForTesting
    internal fun pacoteVerificadoNesteProcesso(): Boolean = pacoteVerificado

    /** Zera o estado do singleton entre casos de teste (JVM, mesmo processo). */
    @VisibleForTesting
    internal fun reiniciarEstadoParaTeste() {
        app = null
        iniciado = false
        identidadesDesligadas.clear()
        runtimeCompartilhadoQuebrado = false
        motivoIndisponivel = "nao_avaliado"
        manifesto = null
        dirPacote = null
        ortCarregado = false
        qnnCarregado = false
        ultimoLoadMs = 0L
        pacoteVerificado = false
        conferenciaMs = 0L
        detalheConferencia = null
        contouFalhaNesteProcesso.clear()
        snapshotTurbo = null
        snapshotsMenores.clear()
        WhisperNpuSnapshot.reiniciarMemoParaTeste()
    }

    /** Chamado quando o pacote não está disponível; a rota segue em CPU. */
    fun pacoteIndisponivel(motivo: String) {
        pacoteVerificado = false
        motivoIndisponivel = motivo
        android.util.Log.i(TAG, "pacote indisponivel: $motivo")
    }

    /**
     * R106/T02 — a verificação completa passou para um pacote que a conferência
     * rápida havia RECUSADO (data/tamanho/marcador). O marcador já foi regravado
     * com a impressão de disco atual; aqui o detalhe da conferência passa a
     * refletir a revalidação, para o recibo não carregar a recusa antiga, e a HTP
     * é admitida já no pedido seguinte do processo.
     */
    fun pacoteRevalidado(manifesto: WhisperOrtNpuPacote.Manifesto, detalhe: String) {
        detalheConferencia = detalhe
        pacoteVerificado(manifesto)
        android.util.Log.i(TAG, "pacote revalidado ($detalhe) versao=${manifesto.versao}")
    }

    fun versaoPacote(): String = manifesto?.versao ?: WhisperOrtNpuPacote.VERSAO

    /**
     * R131/T02.3 — SHA-256 do pacote NPU do turbo **que abriu**.
     *
     * O v2 e o v3 têm pinos diferentes (`ec25399a…` e `9a1b9e97…`). Até a R130 a
     * identidade usava `TURBO.zipSha256` (sempre v3) e a versão ativa: com o v2
     * verificado a chave saía `…|v2|9a1b9e9712cc`, emprestando o SHA do pacote
     * que não era o que rodava. Isso contaminava a chave de sessão e a memória
     * de falhas (v2 e v3 compartilhavam histórico).
     */
    fun shaDoPacoteAtivo(): String =
        WhisperOrtNpuPacote.sha256DoPacote(versaoPacote(), socModelo())

    /**
     * Identidade NPU do turbo (modelo|SoC|versão|SHA do pacote VERIFICADO).
     *
     * R133/T02 (N2) — chave ESTÁVEL: a forma é sempre a do SHA-256 **inteiro**
     * da versão admitida (pino daquela versão), não depende de o estado do pacote
     * estar `Pronto` nem do `dirAtivo`. Antes esta função devolvia a forma curta
     * de 12 dígitos e caía para `|v3|` quando o manifesto ainda não tinha sido
     * lido — o disjuntor oscilava entre a chave curta e a inteira e o histórico
     * contava em duas chaves diferentes.
     */
    fun identidadeTurbo(): String {
        val versao = manifesto?.versao ?: WhisperOrtNpuPacote.VERSAO
        identidadeTurboDaVersao(versao)?.let { return it }
        return IdentidadeNpu.de(WhisperNpuModelos.TURBO.id, versao, shaDoPacoteAtivo(), socModelo())?.chave
            ?: "${WhisperNpuModelos.TURBO.id}|turbo"
    }

    /**
     * R132/T02 — mesma identidade, com o SHA-256 **inteiro** do pacote.
     *
     * É esta que entra na chave de sessão, no lease e no contador: a forma curta
     * de [identidadeTurbo] continua existindo só para log e para a tela.
     */
    fun identidadeTurboCompleta(): String = runCatching {
        val ctx = app ?: return@runCatching identidadeTurbo()
        val pronto = WhisperOrtNpuPacote.estado(ctx, socModelo()) as? WhisperOrtNpuPacote.Estado.Pronto
            ?: return@runCatching identidadeTurbo()
        WhisperNpuSnapshot.identidadeTurbo(pronto.manifesto, socModelo())?.chave ?: identidadeTurbo()
    }.getOrElse { identidadeTurbo() }

    /**
     * Identidade NPU do modelo, do pacote **verificado** (`null` quando não há
     * pacote pronto ou falta componente — a rota então é CPU).
     */
    fun identidadeNpu(modelo: String?): String? {
        val ctx = app ?: return null
        val contrato = WhisperNpuModelos.contratoDe(modelo) ?: return null
        if (contrato.id == WhisperNpuModelos.TURBO.id) return identidadeTurboCompleta()
        val pronto = runCatching { WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = socModelo()) }
            .getOrNull() as? WhisperNpuFloatPacotes.Estado.Pronto ?: return null
        val artefato = contrato.artefatoPara(socModelo()) ?: return null
        // R132/T02 — SHA inteiro (chave interna); a forma curta é só apresentação.
        return WhisperNpuSnapshot.IdentidadeArtefato
            .de(contrato.id, pronto.versao, artefato.zipSha256, socModelo())?.chave
    }

    /** Alguma identidade está desligada neste processo (ou o runtime compartilhado). */
    fun desligadoNoProcesso(chave: String = identidadeTurbo()): Boolean =
        runtimeCompartilhadoQuebrado || chave in identidadesDesligadas

    /** Compatibilidade: o turbo é a identidade de referência. */
    fun desligadoNoProcesso(): Boolean = desligadoNoProcesso(identidadeTurbo())

    /** `true` quando o RUNTIME (QAIRT/ORT) falhou — falha compartilhada. */
    fun runtimeQuebrado(): Boolean = runtimeCompartilhadoQuebrado

    /**
     * Rota efetiva do pedido AGORA, pelo MODELO efetivo.
     *
     * Barata: não hasheia nada (a verificação pesada roda uma vez, em segundo
     * plano), não abre sessão e não baixa. Cada modelo consulta o pacote DELE e a
     * memória de falhas DA identidade dele.
     */
    fun rotaDoPedido(modelo: String? = null): String {
        val ctx = app ?: return WhisperOrtHtpAdmissao.ROTA_CPU
        val contrato = WhisperNpuModelos.contratoDe(modelo)
        if (contrato != null && contrato.id != WhisperNpuModelos.TURBO.id) {
            return rotaDoPedidoModelo(ctx, contrato)
        }
        val presente = runCatching {
            WhisperOrtNpuPacote.estado(ctx, socModelo()) is WhisperOrtNpuPacote.Estado.Pronto
        }.getOrDefault(false)
        val identidade = identidadeTurbo()
        val decisao = WhisperOrtHtpAdmissao.decidir(
            socModelo = socModelo(),
            fabricante = socFabricante(),
            qairtPresente = QairtDependencyManager.isInstalled(ctx),
            pacotePresente = presente,
            pacoteVerificado = pacoteVerificado,
            desligadoNoProcesso = desligadoNoProcesso(identidade),
            memoriaFalhas = memoriaDeFalhas(ctx, identidade),
            versaoPacote = identidade,
        )
        motivoIndisponivel = decisao.detalhe + " motivo=" + decisao.motivo.name +
            (detalheConferencia?.let { " conferencia=$it" } ?: "")
        return decisao.rota
    }

    /** Decisão de rota de um modelo com pacote por modelo (`tiny`/`base`/`small`). */
    private fun rotaDoPedidoModelo(ctx: Context, contrato: WhisperNpuModelos.Contrato): String {
        val estado = runCatching { WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = socModelo()) }
            .getOrElse { WhisperNpuFloatPacotes.Estado.Invalido("estado:${it.message}") }
        val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
        // R132/T02 — a ADMISSÃO usa o SHA inteiro. Antes esta função derivava a
        // chave com 12 dígitos, então a decisão de rota consultava um contador
        // diferente do que a abertura e o produtor gravavam.
        val identidade = pronto?.let {
            val artefato = contrato.artefatoPara(socModelo()) ?: return@let null
            WhisperNpuSnapshot.IdentidadeArtefato
                .de(contrato.id, it.versao, artefato.zipSha256, socModelo())?.chave
        }.orEmpty()
        // R134/T02 (B1) — congela o snapshot do menor admitido; sem ele a
        // abertura não tem de onde abrir (`abrirFloat`/`abrirSmall` recusam).
        if (pronto != null) {
            val snap = WhisperNpuSnapshot.verificar(pronto.dir, contrato.id, socModelo())
            if (snap is WhisperNpuSnapshot.Resultado.Ok) {
                snapshotsMenores[contrato.id] = snap.verificado
            } else {
                snapshotsMenores.remove(contrato.id)
            }
        } else {
            snapshotsMenores.remove(contrato.id)
        }
        val chave = identidade.ifEmpty { contrato.id }
        val decisao = WhisperOrtHtpAdmissao.decidir(
            socModelo = socModelo(),
            fabricante = socFabricante(),
            qairtPresente = QairtDependencyManager.isInstalled(ctx),
            pacotePresente = estado !is WhisperNpuFloatPacotes.Estado.Ausente,
            pacoteVerificado = pronto != null,
            desligadoNoProcesso = desligadoNoProcesso(chave),
            memoriaFalhas = memoriaDeFalhas(ctx, chave),
            versaoPacote = chave,
        )
        motivoIndisponivel = "modelo=${contrato.id} tipo=${contrato.tipo.rotulo} " +
            decisao.motivo.name + " " + decisao.detalhe
        return decisao.rota
    }

    /** Motivo estável da última avaliação (vai para log, não para a tela). */
    fun motivoRota(): String = motivoIndisponivel ?: "admitido"

    /**
     * Fábrica da rota HTP. Devolve o backend pronto (encoder HTP + decoders CPU
     * abertos) ou lança [Recusa] — nunca devolve um backend pela metade.
     */
    fun abrir(
        encoder: File,
        decoder: File,
        past: File,
        threads: Int,
        rota: String = WhisperOrtHtpAdmissao.ROTA_HTP,
        snapshot: WhisperNpuSnapshot.Verificado? = null,
    ): WhisperOrtBackend {
        val ctx = app ?: throw Recusa("sem contexto")
        val identidade = identidadeTurboCompleta()
        val decisao = try {
            val presente = WhisperOrtNpuPacote.estado(ctx, socModelo()) is WhisperOrtNpuPacote.Estado.Pronto
            WhisperOrtHtpAdmissao.decidir(
                socModelo = socModelo(),
                fabricante = socFabricante(),
                qairtPresente = QairtDependencyManager.isInstalled(ctx),
                pacotePresente = presente,
                pacoteVerificado = pacoteVerificado,
                desligadoNoProcesso = desligadoNoProcesso(identidade),
                memoriaFalhas = memoriaDeFalhas(ctx, identidade),
                versaoPacote = identidade,
            )
        } catch (falha: Throwable) {
            throw Recusa("admissao: ${falha.javaClass.simpleName}: ${falha.message}")
        }
        if (!decisao.usarHtp) throw Recusa(decisao.motivo.name + ":" + decisao.detalhe)

        val pacote = manifesto ?: runCatching {
            val estado = WhisperOrtNpuPacote.estado(ctx, socModelo())
            (estado as? WhisperOrtNpuPacote.Estado.Pronto)?.manifesto
        }.getOrNull() ?: throw Recusa("pacote sem manifesto")
        val archEsperada = WhisperOrtHtpAdmissao.socDe(socModelo())?.htpArch
        if (archEsperada == null || pacote.htpArch != archEsperada) {
            throw Recusa("arch do pacote ${pacote.htpArch} != SoC ${archEsperada ?: "?"}")
        }
        // INT-26: a rota híbrida (encoder HTP + decoders CPU) do turbo é SÓ do
        // SM8550; no SM8850 o turbo oferece exclusivamente HTP de ponta a ponta.
        if (rota == WhisperOrtHtpAdmissao.ROTA_HTP_CPU &&
            WhisperOrtHtpAdmissao.normalizarSoc(socModelo()) != WhisperOrtHtpAdmissao.SOC_SM8550
        ) {
            throw Recusa("rota htp-cpu nao oferecida no SoC ${WhisperOrtHtpAdmissao.normalizarSoc(socModelo())}")
        }

        // R134/T02 (B1) — sem snapshot não há abertura: cair para
        // `dirPacote`/`dirAtivo` escondia o `snapshot=recusado` (R133) e a rota
        // abria bytes que ninguém congelou. A conferência rápida
        // (`Conferencia.Ok`) captura o snapshot antes de admitir.
        val efetivo = snapshot ?: snapshotTurbo
            ?: throw Recusa("sem snapshot do pacote verificado")
        if (efetivo.mudou()) {
            throw RecusaIdentidade(
                "snapshot:geracao:${efetivo.dir.name}:${efetivo.geracao.assinatura.take(12)}",
            )
        }
        val dir = efetivo.dir
        val inicio = System.nanoTime()
        val qairt = QairtDependencyManager.packageDir(ctx)
        // R132/T02 — geração congelada do diretório que esta identidade nomeia;
        // conferida de novo imediatamente antes de abrir (a barreira de teste
        // roda entre a chave e a abertura). Com snapshot, a geração é a dele.
        val geracaoEsperada = efetivo.geracao

        // R115 §T02 — pacote v3 verificado: rota HTP de PONTA A PONTA (Q′).
        if (pacote.pontaAPonta && rota != WhisperOrtHtpAdmissao.ROTA_HTP_CPU) {
            val backend = try {
                carregarOrt(ctx)
                carregarQnnQairt(ctx, pacote.htpArch)
                val logitsContrato = pacote.contrato?.optJSONObject("logits")
                val escalaLogits = logitsContrato?.optDouble("escala", -1.0)
                    ?.takeIf { it.isFinite() && it > 0.0 } ?: WhisperOrtHtpContrato.ESCALA_LOGIT
                val offsetLogits = logitsContrato?.optInt("offset", WhisperOrtHtpContrato.OFFSET_LOGIT)
                    ?: WhisperOrtHtpContrato.OFFSET_LOGIT
                abrirPontaAPonta(
                    dir, qairt, pacote.htpArch, encoder, decoder, past, threads, geracaoEsperada,
                    escalaLogits, offsetLogits,
                )
            } catch (falha: RecusaIdentidade) {
                // R132/T02 — o diretório não é mais o verificado: recusa TIPADA,
                // sem contar falha do HTP (o produtor replaneja para a CPU).
                throw falha
            } catch (falha: Throwable) {
                registrarFalha("abertura v3: ${falha.javaClass.simpleName}: ${falha.message}", identidade, fase = faseDaFalha(falha))
                throw Recusa("abertura v3: ${falha.message ?: falha.javaClass.simpleName}")
            }
            ultimoLoadMs = (System.nanoTime() - inicio) / 1_000_000
            android.util.Log.i(
                TAG,
                "rota=htp-ponta-a-ponta soc=${WhisperOrtHtpAdmissao.normalizarSoc(socModelo())} " +
                    "pacote=${pacote.versao} arch=${pacote.htpArch} load_ms=$ultimoLoadMs snapshot=ok",
            )
            return backend
        }

        // Pacote v2 (só o encoder): rota antiga — encoder HTP + decoders CPU.
        val sessaoHtp = try {
            carregarOrt(ctx)
            // R101 §T02 — um único QAIRT no processo: as libs vêm daqui, e não
            // do pacote da NPU (que agora só tem contexto e wrapper).
            carregarQnnQairt(ctx, pacote.htpArch)
            abrirSessaoHtp(
                File(dir, WhisperOrtNpuPacote.WRAPPER),
                qairt,
                pacote.htpArch,
            )
        } catch (falha: RecusaIdentidade) {
            throw falha
        } catch (falha: Throwable) {
            registrarFalha("abertura: ${falha.javaClass.simpleName}: ${falha.message}", identidade, fase = faseDaFalha(falha))
            throw Recusa("abertura: ${falha.message ?: falha.javaClass.simpleName}")
        }
        val decoders = WhisperOrtSession(encoder, decoder, past, threads)
        try {
            decoders.openDecodersOnly(
                melBins = WhisperOrtFrontend.N_MELS,
                frames = 1500,
                dim = 1280,
            )
        } catch (falha: Throwable) {
            runCatching { decoders.close() }
            runCatching { sessaoHtp.close() }
            registrarFalha("decoders: ${falha.javaClass.simpleName}: ${falha.message}", identidade)
            throw Recusa("decoders: ${falha.message}")
        }
        ultimoLoadMs = (System.nanoTime() - inicio) / 1_000_000
        android.util.Log.i(
            TAG,
            "rota=$rota soc=${WhisperOrtHtpAdmissao.normalizarSoc(socModelo())} " +
                "pacote=${pacote.versao} arch=${pacote.htpArch} load_ms=$ultimoLoadMs " +
                "decoders_cpu_threads=$threads snapshot=ok",
        )
        return WhisperOrtHtpBackend(sessaoHtp, decoders, pacote.dtype, route = rota)
    }

    /**
     * R115 — limite ARTIFICIAL de passos HTP por janela, só para o teste da volta
     * forçada para a CPU (T04.5). `null` (produção) usa o contrato: 199 posições.
     * Não é alcançável pela UI nem por preferência; quem escreve é o
     * instrumentation, no mesmo processo.
     */
    @VisibleForTesting
    internal var limiteHtpParaTeste: Int? = null

    /**
     * R115 §T02.1 — abre as três sessões EPContext do pacote v3 e monta o
     * backend de ponta a ponta. Os decoders CPU do produto entram como provider
     * PREGUIÇOSO: só carregam na primeira volta para a CPU.
     */
    private fun abrirPontaAPonta(
        dir: File,
        dirQairt: File,
        htpArch: String,
        encoder: File,
        decoder: File,
        past: File,
        threads: Int,
        geracaoEsperada: WhisperNpuSnapshot.Geracao? = null,
        escalaLogits: Double = WhisperOrtHtpContrato.ESCALA_LOGIT,
        offsetLogits: Int = WhisperOrtHtpContrato.OFFSET_LOGIT,
    ): WhisperOrtBackend {
        // R132/T02 — a barreira de teste roda AQUI: entre a chave derivada e a
        // abertura dos grafos. A conferência abaixo recusa se o diretório mudou.
        dispararBarreiraDeTeste()
        if (!conferirGeracao(dir, geracaoEsperada)) {
            throw RecusaIdentidade(
                "identidade: diretorio do pacote mudou entre a admissao e a abertura: " +
                    "verificado=$geracaoEsperada agora=${WhisperNpuSnapshot.Geracao.de(dir)}",
            )
        }
        val env = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, TAG)
        val sessaoEncoder = abrirSessaoHtp(File(dir, WhisperOrtNpuPacote.WRAPPER), dirQairt, htpArch)
        val sessaoProjetor = try {
            WhisperOrtHtpSessoesOrt.abrir(
                env, File(dir, WhisperOrtNpuPacote.PROJETOR_WRAPPER), dirQairt, htpArch,
            )
        } catch (falha: Throwable) {
            runCatching { sessaoEncoder.close() }
            throw falha
        }
        val sessaoDecoder = try {
            WhisperOrtHtpSessoesOrt.abrir(
                env, File(dir, WhisperOrtNpuPacote.DECODER_WRAPPER), dirQairt, htpArch,
            )
        } catch (falha: Throwable) {
            runCatching { sessaoProjetor.close() }
            runCatching { sessaoEncoder.close() }
            throw falha
        }
        return WhisperOrtHtpLoopBackend(
            encoder = sessaoEncoder,
            projetor = WhisperOrtHtpSessoesOrt.projetor(env, sessaoProjetor),
            decoder = WhisperOrtHtpSessoesOrt.decoder(env, sessaoDecoder),
            limiteHtp = limiteHtpParaTeste ?: WhisperOrtHtpContrato.POSICOES_CACHE_SELF,
            escalaLogits = escalaLogits,
            offsetLogits = offsetLogits,
            decodersCpu = {
                WhisperOrtSession(encoder, decoder, past, threads).also { cpu ->
                    cpu.openDecodersOnly(
                        melBins = WhisperOrtFrontend.N_MELS,
                        frames = 1500,
                        dim = 1280,
                    )
                }
            },
        )
    }

    /**
     * Falha de rota, contada por IDENTIDADE NPU.
     *
     * [compartilhada] marca falha de RUNTIME (QAIRT/ORT/bibliotecas): só ela
     * desliga a NPU para todos os modelos. Falha de pacote ou de execução desliga
     * **apenas** a identidade que falhou — o `turbo` continua no ar quando o
     * `tiny` falha, que era o defeito verificado na R129.
     *
     * R105/T01 — a falha marca o pacote para verificação COMPLETA no próximo
     * processo (SHA de cada arquivo), e o fallback para CPU continua valendo.
     */
    fun registrarFalha(
        motivo: String,
        identidade: String = identidadeTurbo(),
        compartilhada: Boolean = false,
        fase: WhisperNpuFalha.Fase? = null,
    ) {
        val chave = identidade.ifBlank { identidadeTurbo() }
        // R133/T02 (B4) — o ESCOPO vem da FASE, nunca do texto do motivo. Falha de
        // carregar runtime vai para a chave própria (`falhas:runtime`) e NÃO
        // incrementa `falhas:<modelo>`: três processos com QAIRT quebrado
        // desligavam o modelo para sempre. Falha de grafo continua sendo do pacote
        // mesmo quando a mensagem cita um caminho do QAIRT.
        val faseEfetiva = fase ?: if (compartilhada) {
            WhisperNpuFalha.Fase.CARREGAR_RUNTIME
        } else {
            WhisperNpuFalha.Fase.ABRIR_GRAFO
        }
        val classificacao = WhisperNpuFalha.classificar(faseEfetiva, null, chave)
        val runtime = classificacao.escopo == WhisperNpuFalha.Escopo.RUNTIME_COMPARTILHADO
        if (runtime) runtimeCompartilhadoQuebrado = true else identidadesDesligadas.add(chave)
        motivoIndisponivel = "falha:" + motivo
        val ctx = app ?: return
        if (runtime) {
            runCatching { WhisperOrtNpuPacote.marcarParaReverificacao(WhisperOrtNpuPacote.raiz(ctx, socModelo())) }
        } else {
            val modelo = chave.substringBefore('|')
            runCatching { WhisperNpuFloatPacotes.esquecer(modelo) }
            if (modelo == WhisperNpuModelos.TURBO.id) {
                runCatching { WhisperOrtNpuPacote.marcarParaReverificacao(WhisperOrtNpuPacote.raiz(ctx, socModelo())) }
            }
        }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val chavePref = classificacao.chave
        val falhas = prefs.getInt(chavePref, 0)
        var novas = falhas
        // Uma contagem por processo e por CHAVE (runtime e modelo têm contadores
        // separados); fábrica e produtor não somam a MESMA falha duas vezes.
        if (contouFalhaNesteProcesso.add(chavePref)) {
            novas = falhas + 1
            prefs.edit().putInt(chavePref, novas).apply()
        }
        android.util.Log.w(
            TAG,
            "rota=htp DESLIGADA motivo=$motivo identidade=$chave falhas=$novas " +
                "chave=$chavePref escopo=${classificacao.escopo.name} fase=${faseEfetiva.name} " +
                "limite=${WhisperOrtHtpAdmissao.FALHAS_PARA_DESLIGAR}",
        )
    }

    /** Sucesso completo na rota HTP zera a sequência de falhas DA identidade. */
    fun registrarSucesso(identidade: String = identidadeTurbo()) {
        val chave = identidade.ifBlank { identidadeTurbo() }
        contouFalhaNesteProcesso.remove(chave)
        val ctx = app ?: return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val chavePref = PREFIXO_FALHAS + chave
        if (prefs.getInt(chavePref, 0) != 0) prefs.edit().putInt(chavePref, 0).apply()
    }

    /** Falhas acumuladas da identidade (o limite desliga só ela). */
    private fun memoriaDeFalhas(ctx: Context, identidade: String): WhisperOrtHtpAdmissao.MemoriaFalhas {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // R133/T02 (B3) — a 82 gravava o disjuntor em `falhas`/`versao`, SEM
        // identidade. Antes de migrar as chaves abreviadas, a chave SOLTA é
        // absorvida pela identidade do TURBO da MESMA versão (SHA do pino), de
        // forma idempotente: uma falha de v2 não desliga o v3 nem o `tiny`.
        migrarChaveSolta(prefs)
        val valores = HashMap<String, Int>()
        for ((chave, valor) in prefs.all) {
            if (!chave.startsWith(PREFIXO_FALHAS)) continue
            val contagem = (valor as? Int) ?: (valor as? Number)?.toInt() ?: continue
            valores[chave.removePrefix(PREFIXO_FALHAS)] = contagem
        }
        // R132/T02 — migra a contagem da MESMA identidade (chave abreviada de 12
        // dígitos), por `max`, sem somar e sem misturar versões/artefatos.
        val memoria = WhisperOrtHtpAdmissao.migrarMemoria(valores, identidade)
        if (memoria.falhas > 0 && migrarContadorParaTeste) {
            val chavePref = PREFIXO_FALHAS + identidade
            if (prefs.getInt(chavePref, 0) != memoria.falhas) {
                prefs.edit().putInt(chavePref, memoria.falhas).apply()
                android.util.Log.i(TAG, "memoria de falhas migrada identidade=$identidade falhas=${memoria.falhas}")
            }
        }
        return memoria
    }

    /**
     * R133/T02 (B3) — absorve `falhas`/`versao` (chave solta da 82) na identidade
     * do turbo da MESMA versão e apaga as chaves soltas.
     *
     * Idempotente por construção: depois da primeira execução a chave solta não
     * existe mais; se a chave de identidade já existir, ela é autoritativa e o
     * valor migrado nunca é somado.
     */
    private fun migrarChaveSolta(prefs: android.content.SharedPreferences) {
        val solta = WhisperOrtHtpAdmissao.ChaveSolta(
            falhas = prefs.getInt(CHAVE_FALHAS, 0),
            versao = prefs.getString(CHAVE_VERSAO, "").orEmpty(),
        )
        if (solta.falhas <= 0 || solta.versao.isBlank()) return
        val atual = HashMap<String, Int>()
        for ((chave, valor) in prefs.all) {
            if (!chave.startsWith(PREFIXO_FALHAS)) continue
            val contagem = (valor as? Int) ?: (valor as? Number)?.toInt() ?: continue
            atual[chave.removePrefix(PREFIXO_FALHAS)] = contagem
        }
        val memoria = WhisperOrtHtpAdmissao.migrarChaveSolta(
            solta = solta,
            identidadeDaVersao = { versao -> identidadeTurboDaVersao(versao) },
            valores = atual,
        ) ?: return
        if (!atual.containsKey(memoria.versao)) {
            prefs.edit().putInt(PREFIXO_FALHAS + memoria.versao, memoria.falhas).apply()
        }
        // Depois de absorvida, a chave solta sai: rodar de novo não muda nada.
        prefs.edit().remove(CHAVE_FALHAS).remove(CHAVE_VERSAO).apply()
        android.util.Log.i(
            TAG,
            "disjuntor da 82 migrado para identidade=${memoria.versao.take(40)} falhas=${memoria.falhas}",
        )
    }

    /** Identidade do TURBO de uma VERSÃO pelo SHA do pino daquela versão. */
    @VisibleForTesting
    internal fun identidadeTurboDaVersao(versao: String): String? =
        WhisperNpuSnapshot.IdentidadeArtefato.de(
            WhisperNpuModelos.TURBO.id,
            versao,
            WhisperOrtNpuPacote.sha256DoPacote(versao, socModelo()),
            socModelo(),
        )?.chave

    /** Desligável só no teste JVM que exercita a regra pura. */
    @VisibleForTesting
    internal var migrarContadorParaTeste: Boolean = true

    internal fun socModelo(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null

    private fun socFabricante(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null

    private fun descricaoSoC(): String =
        "soc=${WhisperOrtHtpAdmissao.normalizarSoc(socModelo())} fabricante=${socFabricante().orEmpty()}"

    private fun carregarOrt(ctx: Context) {
        if (ortCarregado) return
        synchronized(this) {
            if (ortCarregado) return
            NativeDependencyManager.loadOrtRuntime(ctx, onLog = { }).getOrThrow()
            ortCarregado = true
        }
    }

    /**
     * R101 §T02 — carrega o QNN pelo pacote QAIRT ÚNICO, com a mesma porta do
     * Granite.
     *
     * [QairtDependencyManager.loadQnnNatives] já faz o que a rota fazia à mão:
     * registra o diretório no classloader, carrega `cdsprpc` do vendor, aponta
     * `ADSP_LIBRARY_PATH` para o diretório do QAIRT e pula o que **já está
     * carregado** no processo. Assim Granite (NPU) e Whisper (NPU) no mesmo
     * processo compartilham uma instância do runtime e um único caminho de skels.
     */
    private fun carregarQnnQairt(ctx: Context, htpArch: String) {
        if (qnnCarregado) return
        synchronized(this) {
            if (qnnCarregado) return
            check(QairtDependencyManager.isInstalled(ctx)) { "QAIRT ausente" }
            QairtDependencyManager.loadQnnNatives(ctx, "htp", htpArch)
            qnnCarregado = true
        }
    }

    /**
     * Caminho do backend QNN dentro do pacote QAIRT.
     *
     * Função pequena de propósito: é a regra "a rota do Whisper aponta para o
     * QAIRT, nunca para o pacote da NPU" provada em JVM, sem Android.
     */
    internal fun backendHtp(dirQairt: File): File = File(File(dirQairt, "lib"), "libQnnHtp.so")

    // ------------------------------------------------------------ float (R129)

    /** Pacote float do modelo pronto neste processo? (`false` sem contexto). */
    internal fun temPacoteFloat(modelo: String?): Boolean {
        val ctx = app ?: return false
        return WhisperNpuFloatPacotes.estado(ctx, modelo, socModelo = socModelo()) is WhisperNpuFloatPacotes.Estado.Pronto
    }

    /** Consulta usada pelos ensaios da rota já inicializada, não pelo seletor. */
    @VisibleForTesting
    internal fun temPacoteFloatRapido(modelo: String?): Boolean {
        val ctx = app ?: return false
        return WhisperNpuFloatPacotes.prontoRapido(ctx, modelo, socModelo())
    }

    /**
     * Rota do pedido de um modelo com pacote por modelo (`tiny`/`base`/`small`).
     *
     * Usa a MESMA tabela de SoC/QAIRT/falhas da rota do turbo, mas com o estado
     * do pacote **do modelo** e a memória de falhas **da identidade** dele. Sem
     * pacote verificado devolve CPU — nunca HTP com artefato de outro modelo, e
     * nunca `NPU→CPU` (rota que estes modelos não oferecem).
     */
    internal fun rotaDoPedidoFloat(modelo: String?): String = rotaDoPedido(modelo)

    /**
     * Abre o backend float do modelo, ou lança [Recusa] com motivo estável.
     *
     * O pacote vem do layout por modelo (`whisper-npu-float/<modelo>/<versão>`),
     * e o runtime é o único do app (ORT + QAIRT). `decodersCpu = null`: a R129
     * não oferece `NPU→CPU` aos menores.
     */
    internal fun abrirFloat(
        modelo: String?,
        threads: Int,
        snapshot: WhisperNpuSnapshot.Verificado? = null,
    ): WhisperOrtBackend {
        val ctx = app ?: throw Recusa("sem contexto")
        val contrato = WhisperNpuFloatPacotes.contratoFloat(modelo)
            ?: throw Recusa("modelo sem contrato float: ${modelo.orEmpty()}")
        val soc = socModelo()
        val artefato = contrato.artefatoPara(soc)
            ?: throw Recusa("SoC ${WhisperOrtHtpAdmissao.normalizarSoc(soc).ifEmpty { "?" }} sem artefato float")
        // R134/T02 (B1) — a abertura usa o SNAPSHOT da admissão, nunca o
        // diretório ativo: divergência vira replanejamento, sem contar falha.
        val efetivo = snapshot ?: snapshotsMenores[contrato.id]
            ?: throw Recusa("sem snapshot do pacote verificado: ${contrato.id}")
        if (efetivo.mudou()) {
            throw RecusaIdentidade(
                "snapshot:geracao:${efetivo.dir.name}:${efetivo.geracao.assinatura.take(12)}",
            )
        }
        val pronto = WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = soc)
            as? WhisperNpuFloatPacotes.Estado.Pronto
            ?: throw Recusa("pacote float indisponivel: ${WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = soc)}")
            // R132/T02 — SHA inteiro também na ABERTURA por modelo: a chave do
            // lease, do cache e do contador é a mesma da admissão e do produtor.
            val identidade = WhisperNpuSnapshot.IdentidadeArtefato
                .de(contrato.id, pronto.versao, artefato.zipSha256, soc)?.chave
            ?: throw Recusa("identidade NPU incompleta: ${contrato.id}")
        if (desligadoNoProcesso(identidade)) throw Recusa("identidade desligada neste processo: $identidade")
        val arch = WhisperOrtHtpAdmissao.socDe(soc)?.htpArch
            ?: throw Recusa("SoC sem arch HTP")
        try {
            carregarOrt(ctx)
            carregarQnnQairt(ctx, arch)
        } catch (falha: Throwable) {
            registrarFalha(
                "runtime: ${falha.javaClass.simpleName}: ${falha.message}",
                identidade, compartilhada = true,
            )
            throw Recusa("runtime: ${falha.message ?: falha.javaClass.simpleName}")
        }
        val dir = efetivo.dir
        val wrapperEncoder = File(dir, requireNotNull(artefato.arquivo("encoder", "onnx")).nome)
        val wrapperDecoder = File(dir, requireNotNull(artefato.arquivo("decoder", "onnx")).nome)
        val backend = try {
            WhisperOrtHtpFloatBackend(
                pacote = pronto.pacote,
                wrapperEncoder = wrapperEncoder,
                wrapperDecoder = wrapperDecoder,
                dirQairt = QairtDependencyManager.packageDir(ctx),
                arco = arch,
                decodersCpu = null,
            )
        } catch (falha: Throwable) {
            registrarFalha(
                "abertura float: ${falha.javaClass.simpleName}: ${falha.message}", identidade,
            )
            throw Recusa("abertura float: ${falha.message ?: falha.javaClass.simpleName}")
        }
        android.util.Log.i(
            TAG,
            "rota=htp-float modelo=${contrato.id} versao=${pronto.versao} mel=${pronto.pacote.melBins} " +
                "identidade=$identidade threads=$threads snapshot=ok",
        )
        return backend
    }

    /**
     * Abre o backend **W8A16** do `small` (três grafos, 80 mel, cache
     * `UFIXED_POINT_8` com offset −128), ou lança [Recusa] com motivo estável.
     *
     * Os wrappers são os **derivados `-i16`** do pacote publicado: o ORT Java do
     * produto não tem `OnnxJavaType.UINT16` e o pacote do R2 é imutável nesta
     * rodada. O derivado é gerado uma vez por pacote e conferido por tamanho,
     * contagem de IO e SHA no marcador (ver [WhisperNpuDerivados]).
     */
    internal fun abrirSmall(
        modelo: String?,
        threads: Int,
        snapshot: WhisperNpuSnapshot.Verificado? = null,
    ): WhisperOrtBackend {
        val ctx = app ?: throw Recusa("sem contexto")
        val contrato = WhisperNpuModelos.contratoDe(modelo)
            ?: throw Recusa("modelo sem contrato: ${modelo.orEmpty()}")
        if (contrato.id == WhisperNpuModelos.TURBO.id) throw Recusa("abrirSmall nao atende o turbo")
        val soc = socModelo()
        val artefato = contrato.artefatoPara(soc)
            ?: throw Recusa("SoC ${WhisperOrtHtpAdmissao.normalizarSoc(soc).ifEmpty { "?" }} sem artefato W8A16")
        // R134/T02 (B1) — a abertura usa o SNAPSHOT da admissão, nunca o
        // diretório ativo: divergência vira replanejamento, sem contar falha.
        val efetivo = snapshot ?: snapshotsMenores[contrato.id]
            ?: throw Recusa("sem snapshot do pacote verificado: ${contrato.id}")
        if (efetivo.mudou()) {
            throw RecusaIdentidade(
                "snapshot:geracao:${efetivo.dir.name}:${efetivo.geracao.assinatura.take(12)}",
            )
        }
        val pronto = WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = soc)
            as? WhisperNpuFloatPacotes.Estado.Pronto
            ?: throw Recusa("pacote ${contrato.id} indisponivel: ${WhisperNpuFloatPacotes.estado(ctx, contrato.id, socModelo = soc)}")
        val quant = pronto.quant
            ?: throw Recusa("pacote de ${contrato.id} nao e W8A16")
            // R132/T02 — SHA inteiro também na ABERTURA por modelo: a chave do
            // lease, do cache e do contador é a mesma da admissão e do produtor.
            val identidade = WhisperNpuSnapshot.IdentidadeArtefato
                .de(contrato.id, pronto.versao, artefato.zipSha256, soc)?.chave
            ?: throw Recusa("identidade NPU incompleta: ${contrato.id}")
        if (desligadoNoProcesso(identidade)) throw Recusa("identidade desligada neste processo: $identidade")
        val arch = WhisperOrtHtpAdmissao.socDe(soc)?.htpArch
            ?: throw Recusa("SoC sem arch HTP")
        try {
            carregarOrt(ctx)
            carregarQnnQairt(ctx, arch)
        } catch (falha: Throwable) {
            registrarFalha(
                "runtime: ${falha.javaClass.simpleName}: ${falha.message}",
                identidade, compartilhada = true,
            )
            throw Recusa("runtime: ${falha.message ?: falha.javaClass.simpleName}")
        }
        // R133/T02 (B2) — derivado faltando ou inválido NÃO é regravado no
        // diretório ATIVO: o pacote ativo é imutável e regravar ali abriria a rota
        // com um derivado que ninguém verificou (e deixaria lixo no diretório
        // admitido). A recusa pede reinstalação/reverificação pelo staging, que é
        // o único lugar onde derivado novo pode nascer.
        val derivados = try {
            check(WhisperNpuDerivados.prontos(efetivo.dir, quant)) {
                "derivados i16 ausentes/invalidos em ${efetivo.dir.name}; " +
                    "reinstale o pacote (staging) - o pacote ativo nao e regravado"
            }
            WhisperNpuDerivados.mapa(efetivo.dir, quant)
        } catch (falha: Throwable) {
            registrarFalha("derivados i16: ${falha.message}", identidade)
            throw Recusa("derivados i16: ${falha.message ?: falha.javaClass.simpleName}")
        }
        val backend = try {
            val wrapperProjetor = if (artefato.cruzadasNoEncoder) {
                null
            } else {
                requireNotNull(derivados["projetor"])
            }
            WhisperOrtHtpSmallBackend(
                pacote = quant,
                wrapperEncoder = requireNotNull(derivados["encoder"]),
                wrapperProjetor = wrapperProjetor,
                wrapperDecoder = requireNotNull(derivados["decoder"]),
                dirQairt = QairtDependencyManager.packageDir(ctx),
                arco = arch,
                // R134/T04 — o gatilho de teste do replay automático vale para o
                // small como vale para o turbo (R115); `null` usa o contrato.
                limiteHtp = limiteHtpParaTeste,
            )
        } catch (falha: Throwable) {
            registrarFalha("abertura w8a16: ${falha.javaClass.simpleName}: ${falha.message}", identidade)
            throw Recusa("abertura w8a16: ${falha.message ?: falha.javaClass.simpleName}")
        }
        android.util.Log.i(
            TAG,
            "rota=htp-w8a16 modelo=${contrato.id} versao=${pronto.versao} mel=${quant.melBins} " +
                "variante=${artefato.variante} cruzadasNoEncoder=${artefato.cruzadasNoEncoder} " +
                "identidade=$identidade threads=$threads snapshot=ok",
        )
        return backend
    }

    /**
     * Despacho de abertura por MODELO: FP16 → float, W8A16 do `small` → small,
     * qualquer outro (turbo) → rota W8A16 do contrato dele.
     */
    internal fun abrirPorModelo(
        modelo: String?,
        encoder: File,
        decoder: File,
        past: File,
        threads: Int,
        rota: String,
        snapshot: WhisperNpuSnapshot.Verificado? = null,
    ): WhisperOrtBackend {
        val contrato = WhisperNpuModelos.contratoDe(modelo)
        return when {
            contrato == null -> abrir(encoder, decoder, past, threads, rota, snapshot)
            contrato.id == WhisperNpuModelos.TURBO.id -> abrir(encoder, decoder, past, threads, rota, snapshot)
            contrato.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16 -> abrirFloat(contrato.id, threads, snapshot)
            else -> abrirSmall(contrato.id, threads, snapshot)
        }
    }

    /**
     * R133/T02 (B4) — fase da falha, derivada do TIPO do `Throwable`.
     *
     * `LinkageError`/`UnsatisfiedLinkError`/`NoClassDefFoundError` são falhas de
     * CARREGAR o runtime compartilhado; qualquer outra coisa na abertura é do
     * pacote (grafo). Não se olha a mensagem: um caminho `…qairt…` no texto de um
     * erro de grafo já foi classificado como runtime e desligou o modelo errado.
     */
    private fun faseDaFalha(falha: Throwable): WhisperNpuFalha.Fase = when {
        falha is LinkageError || falha is UnsatisfiedLinkError || falha is NoClassDefFoundError ->
            WhisperNpuFalha.Fase.CARREGAR_RUNTIME
        else -> WhisperNpuFalha.Fase.ABRIR_GRAFO
    }

    /** Barreira opcional da célula de JVM (`null` em produção: custo zero). */
    @VisibleForTesting
    internal var barreiraAposAdmissaoParaTeste: (() -> Unit)? = null

    /** Arma a barreira: o `install` do turbo roda entre a chave e a abertura. */
    @VisibleForTesting
    internal fun armarBarreiraAposAdmissaoDeTeste(acao: (() -> Unit)?) {
        barreiraAposAdmissaoParaTeste = acao
    }

    /** Executa a barreira de teste, se armada. */
    @VisibleForTesting
    internal fun dispararBarreiraDeTeste() {
        barreiraAposAdmissaoParaTeste?.invoke()
    }

    /**
     * R132/T02 — a geração do diretório continua sendo a verificada?
     *
     * Entre a admissão (que derivou a chave do snapshot) e a abertura, outro
     * caminho pode publicar um pacote novo. A regra é "ou usa o pinado, ou
     * recusa": abrir v3 sob a chave verificada do v2 é proibido.
     */
    internal fun conferirGeracao(dir: File, geracao: WhisperNpuSnapshot.Geracao?): Boolean =
        WhisperNpuSnapshot.Geracao.conferir(dir, geracao)

    /**
     * R132/T02 — recusa TIPADA de identidade. NÃO é falha de HTP: o produtor
     * replaneja para a CPU e o contador da identidade não é tocado.
     */
    class RecusaIdentidade(motivo: String) : Recusa(motivo)

    /** Abre a sessão EPContext no QNN HTP estrito (sem fallback para CPU do EP). */
    private fun abrirSessaoHtp(
        wrapper: File,
        dirQairt: File,
        htpArch: String,
    ): WhisperOrtHtpSessao {
        check(wrapper.isFile) { "wrapper ausente" }
        val env = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, TAG)
        val opts = OrtSession.SessionOptions()
        opts.addQnn(
            linkedMapOf(
                "backend_path" to backendHtp(dirQairt).absolutePath,
                "htp_arch" to htpArch,
                "device_id" to "0",
                "offload_graph_io_quantization" to "0",
                "enable_htp_fp16_precision" to "0",
                "htp_performance_mode" to HTP_MODE,
            ),
        )
        opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
        opts.addConfigEntry("session.log_severity_level", "3")
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        val sessao = env.createSession(wrapper.absolutePath, opts)
        return object : WhisperOrtHtpSessao {
            override fun rodar(entrada: ByteArray): ByteArray {
                val info = sessao.inputInfo[ENTRADA]?.info as? TensorInfo
                    ?: throw IllegalStateException("metadata de entrada ausente")
                val tipo = when (info.onnxType) {
                    TensorInfo.OnnxTensorType.ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16 ->
                        OnnxJavaType.FLOAT16
                    TensorInfo.OnnxTensorType.ONNX_TENSOR_ELEMENT_DATA_TYPE_INT16,
                    TensorInfo.OnnxTensorType.ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT16,
                    -> OnnxJavaType.INT16
                    else -> throw IllegalStateException("dtype de entrada inesperado: ${info.onnxType}")
                }
                val buffer = ByteBuffer.allocateDirect(entrada.size).order(ByteOrder.LITTLE_ENDIAN)
                buffer.put(entrada)
                buffer.rewind()
                OnnxTensor.createTensor(env, buffer, info.shape, tipo).use { tensor ->
                    sessao.run(mapOf(ENTRADA to tensor)).use { resultado ->
                        val saida = resultado.get(0) as OnnxTensor
                        val bytes = saida.byteBuffer
                        val copia = ByteArray(bytes.remaining())
                        bytes.get(copia)
                        return copia
                    }
                }
            }

            override fun close() {
                runCatching { sessao.close() }
                runCatching { opts.close() }
            }
        }
    }
}
