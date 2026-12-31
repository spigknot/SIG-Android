package br.gov.sp.pcsp.launcher

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * INT-35 — transporte HTTP puro do ao vivo do microfone vermelho pelo
 * servidor local (Granite/Nemotron), usado pela Activity e pelos testes de
 * servidor falso (MockWebServer).
 *
 * É o MESMO contrato de [RemoteSttActivity.sendLiveChunkToServerOnce]: o
 * [SttRequestSpec] vem de [SttRequestBuilders.localServerOccurrence] (Granite
 * `/transcribe` com campo `files`; Nemotron `/v1/audio/transcriptions` com
 * campo `file` e só os campos marcados), o corpo é multipart com o áudio
 * inteiro em WAV PCM16 16 kHz mono, e a resposta usa os mesmos parsers
 * ([SttResponseParsers.formatLocalServerTranscript] para Nemotron;
 * `parseResponseItems` para Granite). A falha HTTP vira exceção: o estado puro
 * [br.gov.sp.pcsp.launcher.livestream.LiveServerLiveSession] decide a nova
 * tentativa. Nada aqui conhece Android, Activity ou preferências.
 */
object LocalServerLiveUpload {

    private val AUDIO_WAV = "audio/wav".toMediaType()

    /** WAV PCM16 16 kHz mono com o PCM inteiro (header de 44 bytes + dados). */
    fun wav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray {
        val dataSize = pcm.size
        val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt(36 + dataSize)
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(1)
        out.putShort(1)
        out.putInt(sampleRate)
        out.putInt(sampleRate * 2)
        out.putShort(2)
        out.putShort(16)
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(dataSize)
        out.put(pcm)
        return out.array()
    }

    /** Multiplica os campos do spec e o arquivo WAV inteiro no multipart (arquivo por último). */
    fun buildRequest(spec: SttRequestSpec, wav: ByteArray, fileName: String): Request {
        val fileField = requireNotNull(spec.fileField) { "Contrato STT sem campo de arquivo." }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply {
                spec.multipartFields.forEach { field -> addFormDataPart(field.name, field.value) }
            }
            .addFormDataPart(fileField, fileName, wav.toRequestBody(AUDIO_WAV))
            .build()
        return Request.Builder()
            .url(spec.url)
            .apply { spec.headers.forEach { header(it.name, it.value) } }
            .post(body)
            .build()
    }

    /** Texto da resposta pelo mesmo parser de cada motor do servidor local. */
    fun parse(responseText: String, nemotron: Boolean, diarize: Boolean, timestamps: Boolean): String =
        if (nemotron) {
            SttResponseParsers.formatLocalServerTranscript(responseText, diarize, timestamps)
        } else {
            SttResponseParsers.parseResponseItems(responseText).joinToString("\n") { it.text.trim() }
        }

    /**
     * Um pedido ao servidor: 200 → texto (pode ser vazio); 500 → [LocalServerUnavailableException];
     * outro não-2xx → IllegalStateException("servidor respondeu N"); rede/timeout sobe como IOException.
     * [onCall] entrega o Call para quem precisa cancelá-lo.
     */
    fun perform(
        client: OkHttpClient,
        spec: SttRequestSpec,
        pcm: ByteArray,
        fileName: String,
        nemotron: Boolean,
        diarize: Boolean,
        timestamps: Boolean,
        onCall: (Call) -> Unit = {},
    ): String {
        val request = buildRequest(spec, wav(pcm), fileName)
        val call = client.newCall(request)
        onCall(call)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 500) throw LocalServerUnavailableException()
                throw IllegalStateException("servidor respondeu ${response.code}")
            }
            val bodyText = response.body?.string().orEmpty()
            return parse(bodyText, nemotron, diarize, timestamps)
        }
    }
}

/** O servidor local respondeu 500; qualquer falha do definitivo passa pelo retry do estado puro. */
class LocalServerUnavailableException : Exception("O servidor está indisponível")
