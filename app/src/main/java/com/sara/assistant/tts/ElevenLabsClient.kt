package com.sara.assistant.tts

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeMapper
import com.sara.assistant.audio.VisemeTimeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ElevenLabsVoice(
    val voiceId: String,
    val name: String,
    val category: String
)

private data class TtsRequest(
    val text: String,
    val model_id: String = "eleven_turbo_v2_5",
    val voice_settings: VoiceSettings
)

private data class VoiceSettings(
    val stability: Double,
    val similarity_boost: Double,
    val style: Double,
    val use_speaker_boost: Boolean = true
)

private data class StreamTimestampChunk(
    @SerializedName("audio_base64") val audioBase64: String?,
    val alignment: AlignmentData?
)

private data class AlignmentData(
    val characters: List<String>?,
    @SerializedName("character_start_times_seconds") val startTimes: List<Double>?,
    @SerializedName("character_end_times_seconds") val endTimes: List<Double>?
)

private data class VoicesResponse(
    val voices: List<VoiceItem>?
)

private data class VoiceItem(
    @SerializedName("voice_id") val voiceId: String,
    val name: String,
    val category: String?
)

class ElevenLabsClient(
    private val pcmPlayer: PcmPlayer,
    private val visemeTimeline: VisemeTimeline
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    suspend fun speakSentence(
        apiKey: String,
        voiceId: String,
        sentence: String,
        isFemale: Boolean,
        expectedGen: Int,
        applyAutoTune: Boolean = false
    ) {
        if (apiKey.isBlank() || sentence.isBlank()) return
        if (pcmPlayer.currentGeneration() != expectedGen) return

        // Female: warm/cute expressive tuning; Male: calmer tuning
        val settings = if (isFemale) {
            VoiceSettings(
                stability = 0.35,
                similarity_boost = 0.80,
                style = 0.60,
                use_speaker_boost = true
            )
        } else {
            VoiceSettings(
                stability = 0.50,
                similarity_boost = 0.80,
                style = 0.35,
                use_speaker_boost = true
            )
        }

        val bodyJson = gson.toJson(
            TtsRequest(
                text = sentence,
                model_id = "eleven_turbo_v2_5",
                voice_settings = settings
            )
        )

        val request = Request.Builder()
            .url("https://api.elevenlabs.io/v1/text-to-speech/$voiceId/stream/with-timestamps?output_format=pcm_24000")
            .addHeader("xi-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext
                val stream = response.body?.byteStream() ?: return@withContext
                val reader = BufferedReader(InputStreamReader(stream))
                val baseOffsetMs = pcmPlayer.writtenDurationMs()

                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (pcmPlayer.currentGeneration() != expectedGen) break
                    val raw = line?.trim().orEmpty()
                    if (raw.isEmpty()) continue
                    val chunk = try {
                        gson.fromJson(raw, StreamTimestampChunk::class.java)
                    } catch (_: Throwable) {
                        null
                    } ?: continue

                    val align = chunk.alignment
                    if (align?.characters != null && align.startTimes != null && align.endTimes != null) {
                        val frames = VisemeMapper.buildTimelineFromAlignment(
                            align.characters,
                            align.startTimes,
                            align.endTimes
                        )
                        visemeTimeline.appendFrames(frames, baseOffsetMs)
                    }

                    val audioB64 = chunk.audioBase64
                    if (!audioB64.isNullOrEmpty()) {
                        val pcmBytes = Base64.decode(audioB64, Base64.DEFAULT)
                        pcmPlayer.writePcm(pcmBytes, expectedGen, applyAutoTune)
                    }
                }
            }
        }
    }

    suspend fun fetchVoices(apiKey: String): Result<List<ElevenLabsVoice>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalArgumentException("API key is empty"))
        try {
            val req = Request.Builder()
                .url("https://api.elevenlabs.io/v1/voices")
                .addHeader("xi-api-key", apiKey)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                }
                val parsed = gson.fromJson(resp.body?.string().orEmpty(), VoicesResponse::class.java)
                val list = parsed.voices?.map {
                    ElevenLabsVoice(it.voiceId, it.name, it.category ?: "custom")
                } ?: emptyList()
                Result.success(list)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun testConnection(apiKey: String): Result<String> {
        return fetchVoices(apiKey).map { "Connected (${it.size} voices)" }
    }
}
