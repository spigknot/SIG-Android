package br.gov.sp.pcsp.launcher

import java.io.File

/**
 * R132/T02 — SNAPSHOT VERIFICADO de um diretório de pacote NPU.
 *
 * A R131 tinha quatro decisões lendo o disco em momentos distintos: admissão
 * (manifesto + bytes), abertura (manifesto relido), lease (chave) e contadores
 * (memória por identidade). Entre elas o diretório podia mudar — a revisão
 * apontou a troca v2→v3 entre a chave e a abertura, e o derivado `-i16` alterado
 * com o mesmo tamanho passava pelo `prontos` barato.
 *
 * Este objeto congela, UMA vez, tudo o que governa a rota:
 *
 * - a **geração** do diretório (nome + mtime + quantidade de arquivos), lida
 *   antes e depois do hash;
 * - o **manifesto** do contrato (versão, itens, bytes e SHA declarados);
 * - o **SHA-256 inteiro** de cada item do manifesto, relido do disco;
 * - o **SHA-256 inteiro** de cada derivado `-i16` do `small`.
 *
 * O SHA inteiro é o que entra na identidade interna; a forma curta existe só
 * para apresentação ([identidadeCurta]). A abertura confere a geração de novo
 * ([mudou]) e recusa se o diretório não for mais o que foi verificado.
 */
object WhisperNpuSnapshot {

    /**
     * Identidade do artefato, com o SHA-256 INTEIRO do ZIP do pacote.
     *
     * Separada de [IdentidadeNpu] (que mantém a chave curta para log) porque a
     * chave interna de sessão, o lease e o contador de falhas precisam distinguir
     * dois pacotes que só diferem além dos 12 primeiros dígitos.
     */
    data class IdentidadeArtefato(
        val modelo: String,
        val soc: String,
        val versao: String,
        val zipSha256: String,
        /**
         * Variante do artefato (ex.: `w8a16-small-2g` x `w8a16-small`). Vazia
         * nas identidades históricas de 4 campos; [de] sempre a preenche.
         */
        val variante: String = "",
    ) {
        /** Chave INTERNA (SHA inteiro, minúsculo). */
        val chave: String
            get() = if (variante.isBlank()) {
                "$modelo|$soc|v$versao|${zipSha256.lowercase()}"
            } else {
                "$modelo|$soc|v$versao|$variante|${zipSha256.lowercase()}"
            }

        /** Forma curta, só para log/tela. Nunca para comparar identidade. */
        val apresentacao: String
            get() = "$modelo|$soc|v$versao|${zipSha256.lowercase().take(12)}…"

        val completa: Boolean
            get() = modelo.isNotBlank() && soc.isNotBlank() && versao.isNotBlank() &&
                zipSha256.length == 64

        companion object {
            /** `null` quando falta qualquer componente ou o SHA não é inteiro. */
            fun de(modeloId: String?, versao: String?, zipSha: String?, socModelo: String?): IdentidadeArtefato? {
                val contrato = WhisperNpuModelos.contratoDe(modeloId) ?: return null
                val soc = WhisperOrtHtpAdmissao.normalizarSoc(socModelo)
                val variante = contrato.artefatoParaSoc(soc)?.variante.orEmpty()
                val artefato = IdentidadeArtefato(
                    modelo = contrato.id,
                    soc = soc,
                    versao = versao.orEmpty().ifBlank { contrato.versao },
                    zipSha256 = zipSha.orEmpty().lowercase(),
                    variante = variante,
                )
                return artefato.takeIf { it.completa }
            }
        }
    }

    /**
     * Geração observável do diretório — **por conteúdo**, não por mtime.
     *
     * R133/T02 (N1) — a geração era `(mtime, contagem)`. Um derivado `-i16`
     * sobrescrito com o MESMO tamanho passava: o mtime do diretório só muda
     * quando nasce/desaparece entrada, e a contagem não muda numa sobrescrita.
     * Agora a assinatura é derivada do conteúdo: para cada entrada, o nome, o
     * tamanho e um SHA-256 do **início e do fim** de cada arquivo (amostra
     * limitada, para não pagar 1 GB a cada abertura). A troca de um byte na
     * cabeça ou na cauda muda a assinatura; o teste cobre exatamente esse caso.
     *
     * [mtime] e [arquivos] continuam no registro como diagnóstico — não são mais
     * o critério de igualdade.
     */
    data class Geracao(
        val caminho: String,
        val assinatura: String,
        val mtime: Long = 0L,
        val arquivos: Int = -1,
    ) {
        companion object {
            /** Bytes lidos de cada ponta de cada arquivo (amostra barata). */
            const val AMOSTRA_BYTES = 64 * 1024

            fun de(dir: File): Geracao {
                val entradas = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                for (entrada in entradas) {
                    digest.update(entrada.name.toByteArray())
                    digest.update(0.toByte())
                    digest.update(entrada.length().toString().toByteArray())
                    digest.update(0.toByte())
                    if (entrada.isFile) digest.update(amostra(entrada).toByteArray())
                    digest.update(0.toByte())
                }
                return Geracao(
                    caminho = dir.canonicalPath,
                    assinatura = digest.digest().joinToString("") { "%02x".format(it) },
                    mtime = dir.lastModified(),
                    arquivos = entradas.size,
                )
            }

            /**
             * SHA-256 dos primeiros e dos últimos [AMOSTRA_BYTES] do arquivo.
             *
             * Arquivos menores que a amostra são lidos inteiros; a leitura é
             * limitada e não falha o snapshot: erro de I/O vira assinatura
             * explícita de erro, nunca "igual".
             */
            private fun amostra(arquivo: File): String {
                return runCatching {
                    val tamanho = arquivo.length()
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    java.io.RandomAccessFile(arquivo, "r").use { raf ->
                        val cabeca = ByteArray(minOf(tamanho, AMOSTRA_BYTES.toLong()).toInt())
                        raf.readFully(cabeca)
                        digest.update(cabeca)
                        if (tamanho > AMOSTRA_BYTES * 2L) {
                            raf.seek(tamanho - AMOSTRA_BYTES)
                            val cauda = ByteArray(AMOSTRA_BYTES)
                            raf.readFully(cauda)
                            digest.update(cauda)
                        }
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }.getOrElse { "erro:${it.javaClass.simpleName}" }
            }

            /** `true` quando o diretório ainda é a geração [esperada]. */
            fun conferir(dir: File, esperada: Geracao?): Boolean =
                esperada == null || de(dir) == esperada
        }
    }

    /** Tudo o que a rota pode confiar sobre um diretório. */
    data class Verificado(
        val dir: File,
        val geracao: Geracao,
        val manifesto: WhisperNpuModelos.Manifesto,
        val identidade: IdentidadeArtefato,
        /** nome do arquivo → SHA-256 inteiro (itens do manifesto). */
        val shaItens: Map<String, String>,
        /** papel → SHA-256 inteiro do derivado `-i16`. */
        val shaDerivados: Map<String, String> = emptyMap(),
        val pacoteFloat: PacoteFloat? = null,
        val pacoteQuant: PacoteQuant? = null,
        /**
         * R134/T02 (B1) — manifesto real do turbo ([WhisperOrtNpuPacote.Manifesto]).
         *
         * O `manifest.json` do turbo (v2/v3) NÃO tem o campo `modelo` exigido por
         * [WhisperNpuModelos.lerManifesto] — era ele que recusava o snapshot real
         * com `modelo_trocado:` no PJA110. Não-nulo só no caminho do turbo.
         */
        val turbo: WhisperOrtNpuPacote.Manifesto? = null,
        /** Variante (2G etc.) e arquitetura HTP congeladas junto com o snapshot. */
        val variante: String = "",
        val htpArch: String = "",
    ) {
        /** O diretório continua sendo o que foi verificado? */
        fun mudou(): Boolean = Geracao.de(dir) != geracao

        fun shaDoItem(nome: String): String? = shaItens[nome]
    }

    /** Resultado de [verificar]: verificado ou recusa tipada. */
    sealed class Resultado {
        data class Ok(val verificado: Verificado) : Resultado()

        /** [motivo] estável; [tipo] identifica a causa sem depender do texto. */
        data class Recusa(val tipo: Tipo, val motivo: String) : Resultado()
    }

    /** Causa da recusa, tipada para o chamador decidir (replanejar, recusar). */
    enum class Tipo {
        SEM_DIRETORIO,
        MANIFESTO,
        ARQUIVO_AUSENTE,
        TAMANHO,
        SHA,
        DERIVADO,
        GERACAO,
        SEM_CONTRATO,
    }

    /** Hash injetável (o teste prova a recusa por SHA sem arquivos grandes). */
    fun interface Hash {
        fun de(arquivo: File): String
    }

    /**
     * R133/T02 (B1) — hash com memo por processo.
     *
     * A captura do snapshot passou a ser o caminho REAL (admissão do turbo e dos
     * menores) e ela hasheia todos os itens do manifesto — 677 MB + 296 MB no
     * turbo. Sem memo, a captura somaria uma segunda passada à verificação que a
     * admissão já fez. A chave do memo é `caminho|tamanho|mtime`: conteúdo novo
     * com o mesmo tamanho e mtime é o caso que a geração por conteúdo pega, e o
     * memo não o esconde porque ele é só de leitura repetida do MESMO arquivo.
     */
    private val memoHash = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun hashComMemo(arquivo: File): String {
        val chave = "${arquivo.canonicalPath}|${arquivo.length()}|${arquivo.lastModified()}"
        return memoHash.getOrPut(chave) { WhisperNpuFloatPacotes.sha256(arquivo) }
    }

    @androidx.annotation.VisibleForTesting
    internal fun reiniciarMemoParaTeste() = memoHash.clear()

    /**
     * Congela e confere o diretório [dir] contra o contrato do [modelo].
     *
     * A geração é lida antes e depois dos hashes: se o diretório mudou durante a
     * leitura, o resultado é [Tipo.GERACAO] e nada é admitido — um pacote que se
     * move enquanto é hasheado não é um snapshot.
     */
    fun verificar(
        dir: File,
        modelo: String?,
        socModelo: String?,
        hash: (File) -> String = { hashComMemo(it) },
    ): Resultado {
        val contrato = WhisperNpuModelos.contratoDe(modelo)
            ?: return Resultado.Recusa(Tipo.SEM_CONTRATO, "modelo sem contrato: ${modelo.orEmpty()}")
        val artefato = contrato.artefatoPara(socModelo)
            ?: return Resultado.Recusa(
                Tipo.SEM_CONTRATO,
                "soc sem artefato para ${contrato.id}: ${socModelo.orEmpty()}",
            )
        if (!dir.isDirectory) return Resultado.Recusa(Tipo.SEM_DIRETORIO, "sem diretorio em $dir")
        val antes = Geracao.de(dir)
        val texto = File(dir, WhisperNpuInstalador.NOME_MANIFESTO)
        if (!texto.isFile) return Resultado.Recusa(Tipo.MANIFESTO, "manifesto ausente")
        // R134/T02 (B1) — o turbo real (v2/v3) usa o schema próprio
        // (`sig-whisper-npu-pacote/v1`, sem campo `modelo`). Tentar esse caminho
        // antes do contrato dos menores; o manifesto dos menores continua igual.
        if (contrato.id == WhisperNpuModelos.TURBO.id) {
            val turbo = WhisperOrtNpuPacote.lerManifesto(texto.readText(), socModelo)
            if (turbo != null) return verificarTurbo(dir, turbo, socModelo, antes, hash)
        }
        val manifesto = runCatching { WhisperNpuModelos.lerManifesto(texto.readText(), contrato, socModelo) }
            .getOrElse { Recusa -> return Resultado.Recusa(Tipo.MANIFESTO, "manifesto: ${Recusa.message}") }
        for (item in manifesto.itens) {
            val arquivo = File(dir, item.nome)
            if (!arquivo.isFile) return Resultado.Recusa(Tipo.ARQUIVO_AUSENTE, "ausente:${item.nome}")
            if (arquivo.length() != item.bytes) return Resultado.Recusa(Tipo.TAMANHO, "tamanho:${item.nome}")
        }
        val shaItens = LinkedHashMap<String, String>(manifesto.itens.size)
        for (item in manifesto.itens) {
            val medido = hash(File(dir, item.nome)).lowercase()
            if (medido != item.sha256.lowercase()) return Resultado.Recusa(Tipo.SHA, "sha:${item.nome}")
            shaItens[item.nome] = medido
        }
        val zipParaIdentidade = if (contrato.id == WhisperNpuModelos.TURBO.id) {
            // R134/T02 (B1) — o SHA da identidade é o do pino da VERSÃO do
            // manifesto (v2 `ec25399a…`, v3 `9a1b9e97…`); o contrato sozinho
            // sempre devolveria o SHA do v3 e contaminava a chave do v2.
            WhisperOrtNpuPacote.sha256DoPacote(manifesto.versao, socModelo)
        } else {
            artefato.zipSha256
        }
        val identidade = IdentidadeArtefato.de(contrato.id, manifesto.versao, zipParaIdentidade, socModelo)
            ?: return Resultado.Recusa(Tipo.SEM_CONTRATO, "identidade incompleta")
        var pacoteFloat: PacoteFloat? = null
        var pacoteQuant: PacoteQuant? = null
        var shaDerivados: Map<String, String> = emptyMap()
        if (contrato.tipo == WhisperNpuModelos.TipoPacote.FLOAT_FP16) {
            pacoteFloat = runCatching { PacoteFloat.ler(texto.readText()) }.getOrElse {
                return Resultado.Recusa(Tipo.MANIFESTO, "pacote float: ${it.message}")
            }
        } else {
            val quant = runCatching { PacoteQuant.ler(texto.readText(), contrato, socModelo) }.getOrElse {
                return Resultado.Recusa(Tipo.MANIFESTO, "pacote quantizado: ${it.message}")
            }
            pacoteQuant = quant
            WhisperNpuDerivados.verificar(dir, quant) { nome -> shaItens[nome] }
                ?.let { return Resultado.Recusa(Tipo.DERIVADO, it) }
            shaDerivados = WhisperNpuDerivados.mapa(dir, quant).mapValues { (_, arquivo) -> hash(arquivo).lowercase() }
        }
        val depois = Geracao.de(dir)
        if (depois != antes) {
            return Resultado.Recusa(Tipo.GERACAO, "diretorio mudou durante a verificacao: $antes -> $depois")
        }
        return Resultado.Ok(
            Verificado(
                dir = dir,
                geracao = antes,
                manifesto = manifesto,
                identidade = identidade,
                shaItens = shaItens,
                shaDerivados = shaDerivados,
                pacoteFloat = pacoteFloat,
                pacoteQuant = pacoteQuant,
                variante = artefato.variante,
                htpArch = artefato.htpArch,
            ),
        )
    }

    /**
     * R134/T02 (B1) — verifica o diretório do turbo contra o schema REAL do
     * pacote (`sig-whisper-npu-pacote/v1`, sem campo `modelo`).
     *
     * Congela `dir`, `versao`, `shaItens`, `identidade` (SHA inteiro do pino da
     * versão) e `geracao`. O [Verificado.manifesto] é sintetizado a partir do
     * contrato do turbo (papel/extensão por nome) para que a checagem de versão
     * do cache (`snapshot.manifesto.versao`) continue valendo; o manifesto real
     * viaja em [Verificado.turbo].
     */
    private fun verificarTurbo(
        dir: File,
        turbo: WhisperOrtNpuPacote.Manifesto,
        socModelo: String?,
        antes: Geracao,
        hash: (File) -> String,
    ): Resultado {
        val contrato = WhisperNpuModelos.TURBO
        val artefato = contrato.artefatoPara(socModelo)
            ?: return Resultado.Recusa(
                Tipo.SEM_CONTRATO,
                "soc sem artefato para ${contrato.id}: ${socModelo.orEmpty()}",
            )
        for (item in turbo.itens) {
            val arquivo = File(dir, item.nome)
            if (!arquivo.isFile) return Resultado.Recusa(Tipo.ARQUIVO_AUSENTE, "ausente:${item.nome}")
            if (arquivo.length() != item.bytes) return Resultado.Recusa(Tipo.TAMANHO, "tamanho:${item.nome}")
        }
        val shaItens = LinkedHashMap<String, String>(turbo.itens.size)
        for (item in turbo.itens) {
            val medido = hash(File(dir, item.nome)).lowercase()
            if (medido != item.sha256.lowercase()) return Resultado.Recusa(Tipo.SHA, "sha:${item.nome}")
            shaItens[item.nome] = medido
        }
        val identidade = identidadeTurbo(turbo, socModelo)
            ?: return Resultado.Recusa(Tipo.SEM_CONTRATO, "identidade incompleta")
        val exigidos = artefato.arquivosDe(turbo.versao)
        val porNome = exigidos.associateBy { it.nome }
        val itensModelo = turbo.itens.map { real ->
            val esperado = porNome[real.nome]
                ?: return Resultado.Recusa(Tipo.MANIFESTO, "papel_desconhecido:${real.nome}")
            WhisperNpuModelos.ItemManifesto(
                nome = real.nome,
                papel = esperado.papel,
                bytes = real.bytes,
                sha256 = real.sha256.lowercase(),
            )
        }
        val manifesto = WhisperNpuModelos.Manifesto(
            modelo = contrato.id,
            versao = turbo.versao,
            melBins = contrato.melBins,
            cachePosicoes = WhisperNpuModelos.POSICOES_CACHE,
            cacheSelfPassado = WhisperNpuModelos.POSICOES_PASSADO,
            itens = itensModelo,
            soc = turbo.soc,
            htpArch = turbo.htpArch,
        )
        val depois = Geracao.de(dir)
        if (depois != antes) {
            return Resultado.Recusa(Tipo.GERACAO, "diretorio mudou durante a verificacao: $antes -> $depois")
        }
        return Resultado.Ok(
            Verificado(
                dir = dir,
                geracao = antes,
                manifesto = manifesto,
                identidade = identidade,
                shaItens = shaItens,
                turbo = turbo,
                variante = artefato.variante,
                htpArch = artefato.htpArch,
            ),
        )
    }

    /**
     * Chave de sessão (qualquer backend de modelo) congelada no snapshot.
     *
     * Para o turbo o ZIP pinado vem do pacote próprio ([WhisperOrtNpuPacote]); para
     * os menores vem do contrato. Em ambos os casos é o SHA **inteiro** e a
     * identidade é recusada se ele não tiver 64 dígitos.
     */
    fun identidadeTurbo(manifesto: WhisperOrtNpuPacote.Manifesto, socModelo: String?): IdentidadeArtefato? =
        IdentidadeArtefato.de(
            WhisperNpuModelos.TURBO.id,
            manifesto.versao,
            WhisperOrtNpuPacote.sha256DoPacote(manifesto.versao, socModelo),
            socModelo,
        )
}
