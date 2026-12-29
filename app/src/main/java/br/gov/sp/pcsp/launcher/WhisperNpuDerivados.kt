package br.gov.sp.pcsp.launcher

import java.io.File
import java.security.MessageDigest

/**
 * R130/T03 — wrappers `-i16` DERIVADOS do pacote quantizado, no aparelho.
 *
 * O `small` publicado (R2, imutável nesta rodada) declara `UINT16` nos tensores
 * de 16 bits e o ORT Java do produto não tem esse tipo. Em vez de reempacotar (o
 * que mudaria o SHA do objeto publicado) ou de aceitar o wrapper errado, o app
 * grava ao lado do pacote — em `.i16/`, fora do manifesto conferido — um derivado
 * em que só `elem_type` muda (`UINT16` → `INT16`, mesmo padrão de bits). A R127
 * provou que a troca é inerte (identidade bit a bit em 100/100 tensores).
 *
 * Regras:
 * - o pacote original **nunca** é reescrito; o derivado é o único arquivo novo;
 * - o derivado é gerado em arquivo temporário e ativado por `rename`, para uma
 *   interrupção não deixar um `.onnx` pela metade;
 * - o marcador guarda o SHA-256 do original **e** do derivado: se o pacote for
 *   reinstalado, o marcador antigo não vale mais;
 * - `prontos` é a conferência barata usada pela rota antes de abrir HTP.
 */
object WhisperNpuDerivados {

    /**
     * R130/T04 — os derivados ficam NO MESMO diretório do pacote, ao lado do
     * `.bin`. O EPContext publicado guarda `ep_cache_context` como caminho
     * RELATIVO ao diretório do wrapper: num subdiretório `.i16/` o ORT procura o
     * `.bin` ali e recusa com `ORT_INVALID_GRAPH ValidateExternalDataPathFromDir`
     * (medido no aparelho). O laboratório da R127 também gravava ao lado.
     */
    const val MARCADOR = ".i16.json"

    const val SCHEMA = "sig-whisper-npu-i16/v1"

    /**
     * Papéis com wrapper EPContext no pacote quantizado. Vem dos GRAFOS do
     * manifesto: três no SM8550 (`encoder`, `projetor`, `decoder`) e dois no
     * SM8850 (`encoder`, `decoder`) — o Small de dois grafos não tem projetor.
     */
    private fun papeis(pacote: PacoteQuant): List<String> =
        pacote.grafos.map { it.papel }.distinct()

    /** Caminho do derivado de um wrapper (ao lado do `.bin` do pacote). */
    fun caminho(dirPacote: File, nomeWrapper: String): File =
        File(dirPacote, WhisperNpuWrapperI16.nomeDerivado(nomeWrapper))

    /**
     * INT-28 — o pacote PRECISA de derivado `-i16`? Só quando algum wrapper
     * ainda declara `UINT16` (o ORT Java não tem esse tipo). O Small 2G v81
     * (SM8850) passou a publicar wrappers EPContext-only já em INT16, como o
     * Turbo; o caminho de três grafos do SM8550 (wrappers UINT16) continua
     * exigindo o derivado. A decisão é pelo CONTEÚDO do wrapper, não por um
     * campo de manifesto: wrapper ilegível/malformado conserva o caminho
     * antigo (que recusa com motivo).
     */
    fun necessarios(dirPacote: File, pacote: PacoteQuant): Boolean {
        for (papel in papeis(pacote)) {
            val nome = runCatching { pacote.wrapperDe(papel).nome }.getOrNull() ?: return true
            val arquivo = File(dirPacote, nome)
            val bytes = runCatching { arquivo.readBytes() }.getOrNull() ?: return true
            val jaJogavel = runCatching { WhisperNpuWrapperI16.converter(bytes).jaJogavel }.getOrDefault(false)
            if (!jaJogavel) return true
        }
        return false
    }

    /** Mapa papel→arquivo original (pacote que já nasce jogável, sem derivado). */
    private fun originais(dirPacote: File, pacote: PacoteQuant): Map<String, File> = buildMap {
        for (papel in papeis(pacote)) {
            val nome = runCatching { pacote.wrapperDe(papel).nome }.getOrNull() ?: continue
            put(papel, File(dirPacote, nome))
        }
    }

    /**
     * R133/T02 (N5) — versão do pacote que o derivado pertence.
     *
     * Vem do contrato do modelo (o pacote quantizado não carrega a versão no
     * descritor). Sem contrato conhecido, a versão fica vazia e o marcador só é
     * aceito quando o chamador também não sabe a versão — a conferência é
     * simétrica, nunca "aceita por omissão".
     */
    internal fun versaoDoPacote(pacote: PacoteQuant): String =
        pacote.versao.ifBlank { WhisperNpuModelos.contratoDe(pacote.modelo)?.versao.orEmpty() }

    /**
     * R133/T02 (N5) — versão gravada no marcador `.i16.json` (`null` quando o
     * marcador é de formato antigo, sem o campo).
     */
    internal fun versaoDoMarcador(texto: String): String? =
        Regex("\"versao\"\\s*:\\s*\"([^\"]*)\"").find(texto)?.groupValues?.get(1)

    /**
     * Gera (ou reaproveita) os três derivados do pacote quantizado.
     *
     * Devolve o mapa papel→arquivo derivado. Qualquer inconsistência é falha,
     * nunca um derivado "quase certo": o backend abriria o wrapper errado no meio
     * da célula.
     */
    fun garantir(dirPacote: File, pacote: PacoteQuant): Result<Map<String, File>> = runCatching {
        val destino = dirPacote
        check(destino.isDirectory) { "sem diretorio do pacote: $destino" }
        // Layout anterior (subdiretório `.i16/`) não serve: o EPContext resolve o
        // `.bin` relativo ao wrapper. Limpo o resto antigo, sem tocar no pacote.
        File(dirPacote, ".i16").takeIf { it.isDirectory }?.deleteRecursively()
        // INT-28 — wrapper que já nasce jogável (INT16) não gera derivado nem
        // marcador: a rota abre o arquivo DO PACOTE.
        if (!necessarios(dirPacote, pacote)) return Result.success(originais(dirPacote, pacote))
        val mapa = LinkedHashMap<String, File>(papeis(pacote).size)
        val registros = ArrayList<Map<String, Any?>>(papeis(pacote).size)
        for (papel in papeis(pacote)) {
            val nomeOriginal = pacote.wrapperDe(papel).nome
            val original = File(dirPacote, nomeOriginal)
            check(original.isFile) { "wrapper ausente: $nomeOriginal" }
            val bytes = original.readBytes()
            val shaOriginal = sha256(bytes)
            val conversao = WhisperNpuWrapperI16.converter(bytes)
            val derivado = caminho(dirPacote, nomeOriginal)
            // Mesmo wrapper que já nasce jogável (INT16) tem derivado escrito
            // quando ALGUM outro papel do pacote ainda exige conversão: o
            // marcador/verificação por papel não conhece caso misto.
            val temporario = File(destino, "${derivado.name}.tmp-${System.nanoTime()}")
            temporario.writeBytes(conversao.bytes)
            check(temporario.renameTo(derivado)) { "rename do derivado falhou: ${derivado.name}" }
            // O derivado é conferido pelo próprio leitor: mesmo número de IO, mesmo
            // tamanho e nenhum UINT16 sobrando.
            val ioOriginal = WhisperNpuWrapperI16.tiposIo(bytes)
            val ioDerivado = WhisperNpuWrapperI16.tiposIo(derivado.readBytes())
            check(ioDerivado.size == ioOriginal.size) {
                "${derivado.name}: ${ioDerivado.size} IO != ${ioOriginal.size} do original"
            }
            check(ioDerivado.none { it.elemType == WhisperNpuWrapperI16.TIPO_UINT16 }) {
                "${derivado.name}: ainda declara UINT16"
            }
            check(derivado.length() == original.length()) {
                "${derivado.name}: ${derivado.length()} B != ${original.length()} B do original"
            }
            mapa[papel] = derivado
            registros.add(
                linkedMapOf(
                    "papel" to papel,
                    "origem" to nomeOriginal,
                    "origem_sha256" to shaOriginal,
                    "derivado" to derivado.name,
                    "derivado_sha256" to sha256(derivado.readBytes()),
                    "trocas" to conversao.trocas,
                ),
            )
        }
        val marcador = File(dirPacote, MARCADOR)
        marcador.writeText(
            buildString {
                append("{\n \"schema\": \"").append(SCHEMA).append("\",\n")
                append(" \"modelo\": \"").append(pacote.modelo).append("\",\n")
                // R133/T02 (N5) — a VERSÃO do pacote entra no marcador: um
                // derivado gerado para o v1 não pode ser aceito pelo v2 só porque
                // o nome do arquivo e o tamanho coincidem.
                append(" \"versao\": \"").append(versaoDoPacote(pacote)).append("\",\n")
                append(" \"arquivos\": [\n")
                registros.forEachIndexed { indice, registro ->
                    append("  {")
                    var primeiro = true
                    for ((chave, valor) in registro) {
                        if (!primeiro) append(", ")
                        primeiro = false
                        append('"').append(chave).append("\": ")
                        if (valor is Number) append(valor) else append('"').append(valor).append('"')
                    }
                    append("}")
                    if (indice != registros.lastIndex) append(',')
                    append('\n')
                }
                append(" ]\n}\n")
            },
        )
        mapa
    }

    /**
     * Registro do marcador por papel (`origem`/`derivado`/`origem_sha256`/
     * `derivado_sha256`). O leitor é tolerante ao formato porque o marcador é
     * escrito como JSON de uma linha por papel; pares de chave/valor são lidos
     * pela mesma regex usada na escrita e nada fora dele é aceito.
     */
    internal data class Registro(
        val papel: String,
        val origem: String,
        val origemSha: String,
        val derivado: String,
        val derivadoSha: String,
    )

    private val PAR_REGISTRO = Regex("\"([a-z_0-9]+)\"\\s*:\\s*\"([^\"]*)\"")

    /** Lê o marcador como lista de registros; `null` quando ilegível. */
    internal fun lerMarcador(texto: String): List<Registro>? {
        val registros = ArrayList<Registro>(4)
        for (linha in texto.lineSequence()) {
            if (!linha.trimStart().startsWith("{")) continue
            val campos = PAR_REGISTRO.findAll(linha).associate { it.groupValues[1] to it.groupValues[2] }
            val origem = campos["origem"] ?: continue
            registros.add(
                Registro(
                    papel = campos["papel"].orEmpty(),
                    origem = origem,
                    origemSha = campos["origem_sha256"].orEmpty(),
                    derivado = campos["derivado"].orEmpty(),
                    derivadoSha = campos["derivado_sha256"].orEmpty(),
                ),
            )
        }
        return registros.takeIf { it.isNotEmpty() }
    }

    /**
     * Conferência BARATA (sem reler o pacote): os três derivados existem, têm o
     * tamanho do wrapper de origem e o marcador é da versão corrente do pacote.
     */
    fun prontos(dirPacote: File, pacote: PacoteQuant): Boolean {
        // INT-28 — pacote que já declara INT16 não tem derivados a exigir.
        if (!necessarios(dirPacote, pacote)) return originais(dirPacote, pacote).values.all { it.isFile && it.length() > 0 }
        val marcador = File(dirPacote, MARCADOR)
        if (!marcador.isFile) return false
        val texto = runCatching { marcador.readText() }.getOrNull() ?: return false
        if (!texto.contains("\"modelo\": \"${pacote.modelo}\"")) return false
        for (papel in papeis(pacote)) {
            val nomeOriginal = runCatching { pacote.wrapperDe(papel).nome }.getOrNull() ?: return false
            val original = File(dirPacote, nomeOriginal)
            if (!original.isFile) return false
            val derivado = caminho(dirPacote, nomeOriginal)
            if (!derivado.isFile) return false
            if (derivado.length() != original.length()) return false
            if (!texto.contains("\"origem_sha256\": \"${sha256(original.readBytes())}\"")) return false
        }
        return true
    }

    /**
     * R132/T02 — conferência COMPLETA dos derivados: é o que a admissão de um
     * destino tem de exigir, porque o HTP abre o DERIVADO `-i16`, não o original.
     *
     * Antes bastava tamanho e SHA do **original**: um derivado alterado sem mudar
     * o tamanho (um byte trocado dentro de um blob de pesos) passava e a rota
     * abria o wrapper errado. Agora, para cada papel:
     *
     * 1. o marcador tem um registro do papel e ele nomeia o wrapper e o derivado
     *    que o pacote declara;
     * 2. o SHA-256 do **original** confere com o marcador e com o manifesto;
     * 3. o SHA-256 do **derivado** confere com o marcador — é este passo que
     *    recusa o derivado alterado de mesmo tamanho.
     *
     * Devolve `null` quando tudo confere; senão o motivo estável.
     */
    fun verificar(
        dirPacote: File,
        pacote: PacoteQuant,
        shaManifesto: (String) -> String? = { null },
    ): String? {
        // INT-28 — sem UINT16 no wrapper não há derivado: o original, já
        // conferido contra o manifesto pelo chamador, é o que a rota abre.
        if (!necessarios(dirPacote, pacote)) return null
        val marcador = File(dirPacote, MARCADOR)
        if (!marcador.isFile) return "marcador i16 ausente"
        val texto = runCatching { marcador.readText() }.getOrNull() ?: return "marcador i16 ilegivel"
        if (!texto.contains("\"modelo\": \"${pacote.modelo}\"")) return "marcador i16 de outro modelo"
        // R133/T02 (N5) — versão no marcador: derivado de outra versão não serve.
        val versaoEsperada = versaoDoPacote(pacote)
        if (!texto.contains("\"versao\": \"$versaoEsperada\"")) {
            return "marcador i16 de outra versao (esperado '$versaoEsperada')"
        }
        val registros = lerMarcador(texto)?.associateBy { it.papel } ?: return "marcador i16 sem registros"
        for (papel in papeis(pacote)) {
            val registro = registros[papel] ?: return "marcador i16 sem o papel $papel"
            val nomeOriginal = runCatching { pacote.wrapperDe(papel).nome }.getOrNull()
                ?: return "pacote sem wrapper do papel $papel"
            if (registro.origem != nomeOriginal) return "$papel: marcador do original ${registro.origem}"
            val esperadoDerivado = WhisperNpuWrapperI16.nomeDerivado(nomeOriginal)
            if (registro.derivado != esperadoDerivado) return "$papel: marcador do derivado ${registro.derivado}"
            val original = File(dirPacote, nomeOriginal)
            if (!original.isFile) return "$papel: original ausente ($nomeOriginal)"
            val shaOriginal = sha256(original.readBytes())
            if (!shaOriginal.equals(registro.origemSha, ignoreCase = true)) {
                return "$papel: SHA do original diverge do marcador"
            }
            shaManifesto(nomeOriginal)?.let { declarado ->
                if (!shaOriginal.equals(declarado, ignoreCase = true)) return "$papel: SHA do original diverge do manifesto"
            }
            val derivado = File(dirPacote, esperadoDerivado)
            if (!derivado.isFile) return "$papel: derivado ausente ($esperadoDerivado)"
            if (derivado.length() != original.length()) return "$papel: derivado com tamanho diferente do original"
            val shaDerivado = sha256(derivado.readBytes())
            if (!shaDerivado.equals(registro.derivadoSha, ignoreCase = true)) {
                return "$papel: SHA do derivado diverge do marcador"
            }
        }
        return null
    }

    /** Derivados do pacote, sem gerar nada (a rota usa depois de [prontos]). */
    fun mapa(dirPacote: File, pacote: PacoteQuant): Map<String, File> {
        if (!necessarios(dirPacote, pacote)) return originais(dirPacote, pacote)
        return derivados(dirPacote, pacote)
    }

    private fun derivados(dirPacote: File, pacote: PacoteQuant): Map<String, File> = buildMap {
        for (papel in papeis(pacote)) {
            val nome = runCatching { pacote.wrapperDe(papel).nome }.getOrNull() ?: continue
            put(papel, caminho(dirPacote, nome))
        }
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
