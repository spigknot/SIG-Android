package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel

/**
 * INT-1 (§2/§3.2) — catálogo de MODELOS do Whisper local como provedor.
 *
 * Um único item por modelo nas duas listas (branco/arquivos e microfone
 * vermelho): a rota (`whisper.cpp`/ORT CPU/ORT NPU/ORT HYBRID) NÃO entra no ID
 * nem multiplica o item; ela é escolhida no detalhe do modelo e gravada em
 * `LocalAsrSettings` (`stt.whisper.<modelo>.route`). Os títulos são iguais nas
 * duas listas, por decisão do revisor (§2).
 *
 * Este arquivo é puro (sem Android, sem I/O): os descritores entram no
 * `LocalAsrCatalog` somente quando a trava `LocalAsrCatalog.WHISPER_PRODUCT_ENABLED`
 * é ligada por parâmetro (só testes na INT-1).
 */
object WhisperLocalCatalog {

    /** Modelos na ordem fixa Tiny, Base, Small, Large V3 Turbo. */
    val models: List<WhisperLocalModel> = WhisperLocalModel.entries

    /** IDs dos 4 itens offline (microfone branco e arquivos). */
    val offlineIds: List<String> = models.map { it.offlineId }

    /** IDs dos 4 itens do microfone vermelho. */
    val streamIds: List<String> = models.map { it.streamId }

    /** Todos os 8 IDs, offline primeiro e depois vermelho, cada um na ordem dos modelos. */
    val allIds: List<String> = offlineIds + streamIds

    /** `true` para qualquer um dos 8 IDs conhecidos do Whisper local. */
    fun isWhisperId(id: String?): Boolean = modelFor(id) != null

    /** Modelo correspondente a um dos 8 IDs; `null` para qualquer outro ID. */
    fun modelFor(id: String?): WhisperLocalModel? =
        models.firstOrNull { it.offlineId == id || it.streamId == id }

    /** `true` quando o ID pertence ao microfone vermelho (sufixo `-stream`). */
    fun isStreamId(id: String?): Boolean = models.any { it.streamId == id }

    /** `true` quando o ID pertence ao branco/arquivos (sem sufixo `-stream`). */
    fun isOfflineId(id: String?): Boolean = models.any { it.offlineId == id }
}

/**
 * INT-4 §4.1 — **chave única por modelo** na tela de modelos locais: os dois
 * usos (offline/branco e streaming/vermelho) e as quatro rotas compartilham o
 * mesmo estado, progresso e trava de operação. O ID de catálogo (`...-stream`)
 * continua indicando o uso; a chave de pacote é sempre a do modelo.
 */
object WhisperModelKey {
    fun forModel(model: WhisperLocalModel): String = "whisper-${model.key}"

    fun forCatalogId(id: String?): String? =
        WhisperLocalModel.fromCatalogId(id)?.let(::forModel)

    /** Chave de operação/estado do cartão/pacote; IDs não-Whisper passam intactos. */
    fun packageId(catalogId: String): String = forCatalogId(catalogId) ?: catalogId
}

/**
 * ID estável de um modelo do Whisper local. Os valores são constantes de
 * compilação para serem usados por `LocalAsrCatalog` sem ciclo de inicialização.
 */
object WhisperLocalIds {
    const val TINY = "local.whisper-tiny"
    const val BASE = "local.whisper-base"
    const val SMALL = "local.whisper-small"
    const val V3TURBO = "local.whisper-v3turbo"
    const val TINY_STREAM = "local.whisper-tiny-stream"
    const val BASE_STREAM = "local.whisper-base-stream"
    const val SMALL_STREAM = "local.whisper-small-stream"
    const val V3TURBO_STREAM = "local.whisper-v3turbo-stream"
    const val STREAM_SUFFIX = "-stream"
}

/**
 * Modelo Whisper local: chave estável da preferência de rota (`tiny`, `base`,
 * `small`, `v3Turbo`), título de tela, modelo ORT correspondente, arquivo ggml
 * do `whisper.cpp` e o par de IDs do catálogo.
 *
 * `ggmlBytes` é o tamanho medido no R2 em 25/09/2026 (mesmo valor de
 * `officialModels()` da bancada); serve para a conferência rápida de presença
 * do arquivo, sem rehash.
 */
enum class WhisperLocalModel(
    /** Chave usada em `stt.whisper.<modelo>.route` (id de `PreviewBlockModel`). */
    val key: String,
    /** Título exibido nas duas listas de modelos. */
    val title: String,
    /** Modelo do export ORT correspondente (`WhisperOrtModelCatalog`). */
    val ortModel: String,
    /** Nome do arquivo ggml do modelo no diretório de modelos da bancada/produto. */
    val ggmlFileName: String,
    /** Tamanho exato esperado do arquivo ggml (bytes). */
    val ggmlBytes: Long,
    /** SHA-256 do arquivo publicado no R2 (conferido antes de ativar). */
    val ggmlSha256: String,
    /** Modelo equivalente na admissão/Streaming emulado. */
    val previewModel: PreviewBlockModel,
) {
    TINY(
        key = "tiny",
        title = "Local (Whisper Tiny)",
        ortModel = WhisperOrtModelCatalog.MODEL_TINY,
        ggmlFileName = "ggml-tiny.bin",
        ggmlBytes = 77_691_713L,
        ggmlSha256 = "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21",
        previewModel = PreviewBlockModel.TINY,
    ),
    BASE(
        key = "base",
        title = "Local (Whisper Base)",
        ortModel = WhisperOrtModelCatalog.MODEL_BASE,
        ggmlFileName = "ggml-base.bin",
        ggmlBytes = 147_951_465L,
        ggmlSha256 = "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
        previewModel = PreviewBlockModel.BASE,
    ),
    SMALL(
        key = "small",
        title = "Local (Whisper Small)",
        ortModel = WhisperOrtModelCatalog.MODEL_SMALL,
        ggmlFileName = "ggml-small.bin",
        ggmlBytes = 487_601_967L,
        ggmlSha256 = "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b",
        previewModel = PreviewBlockModel.SMALL,
    ),
    V3TURBO(
        key = "v3turbo",
        title = "Local (Whisper Large V3 Turbo)",
        ortModel = WhisperOrtModelCatalog.MODEL,
        ggmlFileName = "ggml-large-v3-turbo.bin",
        ggmlBytes = 1_624_555_275L,
        ggmlSha256 = "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69",
        previewModel = PreviewBlockModel.LARGE_V3_TURBO,
    ),
    ;

    /** ID no branco/arquivos (sem sufixo). */
    val offlineId: String
        get() = when (this) {
            TINY -> WhisperLocalIds.TINY
            BASE -> WhisperLocalIds.BASE
            SMALL -> WhisperLocalIds.SMALL
            V3TURBO -> WhisperLocalIds.V3TURBO
        }

    /** ID no microfone vermelho (mesmo modelo com sufixo `-stream`). */
    val streamId: String get() = offlineId + WhisperLocalIds.STREAM_SUFFIX

    /** Rótulo curto do modelo (usado na admissão de prévia). */
    val displayName: String get() = previewModel.label

    companion object {
        /** Modelo pelo ID do catálogo (offline ou vermelho); `null` se desconhecido. */
        fun fromCatalogId(id: String?): WhisperLocalModel? =
            entries.firstOrNull { it.offlineId == id || it.streamId == id }

        /** Modelo pela chave `tiny`/`base`/`small`/`v3Turbo`; `null` se desconhecida. */
        fun fromKey(key: String?): WhisperLocalModel? =
            entries.firstOrNull { it.key == key }
    }
}

/**
 * INT-9 §3 — aviso de precisão do Tiny: texto e regra de quem o mostra, os
 * mesmos nas duas telas (detalhe do modelo e Configurações). É só aviso: não
 * bloqueia, não troca modelo nem rota, não abre diálogo e não aparece nos
 * outros modelos (nem remotos).
 */
object WhisperTinyPrecisionWarning {
    const val TEXT: String = "Menor precisão: pode errar várias palavras. Para textos importantes, prefira um modelo maior."

    /** Só o Tiny, em qualquer rota (os dois IDs de catálogo, branco e vermelho). */
    fun appliesTo(model: WhisperLocalModel?): Boolean = model == WhisperLocalModel.TINY

    /** Mesma regra a partir do ID do catálogo; falso para qualquer outro modelo. */
    fun appliesToCatalogId(id: String?): Boolean = appliesTo(WhisperLocalCatalog.modelFor(id))
}
