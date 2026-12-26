package com.sara.assistant.tts

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonParser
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
    ): Boolean {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank() || sentence.isBlank()) return false
        if (pcmPlayer.currentGeneration() != expectedGen) return false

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
            .addHeader("xi-api-key", cleanKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext false
                    val stream = response.body?.byteStream() ?: return@withContext false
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
                    true
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    suspend fun fetchVoices(apiKey: String): Result<List<ElevenLabsVoice>> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return@withContext Result.failure(IllegalArgumentException("API key is empty"))
        try {
            val req = Request.Builder()
                .url("https://api.elevenlabs.io/v1/voices")
                .addHeader("xi-api-key", cleanKey)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = extractErrorDetail(rawBody)
                    return@withContext Result.failure(Exception("HTTP ${resp.code}: $detail"))
                }
                val parsed = gson.fromJson(rawBody, VoicesResponse::class.java)
                val list = parsed.voices?.map {
                    ElevenLabsVoice(it.voiceId, it.name, it.category ?: "custom")
                } ?: emptyList()
                Result.success(list)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun testConnection(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return@withContext Result.failure(IllegalArgumentException("API key is empty"))

        // First try GET /v1/voices
        val voicesRes = fetchVoices(cleanKey)
        if (voicesRes.isSuccess) {
            val count = voicesRes.getOrNull()?.size ?: 0
            return@withContext Result.success("Connected ($count voices available)")
        }

        // Fallback: some scoped keys have TTS permission without voices_read; verify via /v1/user
        try {
            val userReq = Request.Builder()
                .url("https://api.elevenlabs.io/v1/user")
                .addHeader("xi-api-key", cleanKey)
                .get()
                .build()
            client.newCall(userReq).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    return@withContext Result.success("Connected (TTS key valid; enable 'voices_read' to list voices)")
                }
                val detail = extractErrorDetail(rawBody)
                return@withContext Result.failure(Exception("HTTP ${resp.code}: $detail"))
            }
        } catch (t: Throwable) {
            return@withContext Result.failure(t)
        }
    }

    private fun extractErrorDetail(rawBody: String): String {
        return try {
            val obj = JsonParser.parseString(rawBody).asJsonObject
            val detail = obj.get("detail")
            when {
                detail == null -> rawBody.take(120)
                detail.isJsonObject -> detail.asJsonObject.get("message")?.asString ?: rawBody.take(120)
                else -> detail.asString
            }
        } catch (_: Throwable) {
            if (rawBody.isBlank()) "Invalid or unauthorized API key" else rawBody.take(120)
        }
    }
}
