package com.sara.assistant.live

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.data.PersonaManager
import com.sara.assistant.data.SaraPreferences
import com.sara.assistant.tools.ToolDispatcher
import com.sara.assistant.tts.ElevenLabsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

enum class AssistantState {
    STANDBY,
    LISTENING,
    THINKING,
    SPEAKING
}

class GeminiLiveClient(
    private val prefs: SaraPreferences,
    private val pcmPlayer: PcmPlayer,
    private val visemeTimeline: VisemeTimeline,
    private val elevenLabsClient: ElevenLabsClient,
    private val toolDispatcher: ToolDispatcher,
    private val scope: CoroutineScope,
    private val onFallbackSpeak: (String, Boolean, () -> Unit) -> Unit = { _, _, onDone -> onDone() }
) {
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private val textBuffer = StringBuilder()
    private val conversationHistory = mutableListOf<JsonObject>()
    private var singModeActive = false

    private val _state = MutableStateFlow(AssistantState.STANDBY)
    val state: StateFlow<AssistantState> = _state

    private val _currentEmotion = MutableStateFlow(EmotionTag.NEUTRAL)
    val currentEmotion: StateFlow<EmotionTag> = _currentEmotion

    private val _lastTranscript = MutableStateFlow("")
    val lastTranscript: StateFlow<String> = _lastTranscript

    private val _lastReply = MutableStateFlow("")
    val lastReply: StateFlow<String> = _lastReply

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private var activeJob: Job? = null
    private var ttsJob: Job? = null

    fun setSingMode(enabled: Boolean) {
        singModeActive = enabled
    }

    fun connect() {
        _isConnected.value = prefs.geminiApiKey.isNotBlank()
    }

    fun disconnect() {
        activeJob?.cancel()
        bargeInInterrupt()
        _isConnected.value = false
    }

    fun sendUserText(userText: String) {
        val cleanInput = userText.trim()
        if (cleanInput.isEmpty()) return

        val apiKey = prefs.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            _isConnected.value = false
            _lastReply.value = "Please add your Gemini API Key in Settings first."
            return
        }

        _isConnected.value = true
        bargeInInterrupt()
        activeJob?.cancel()
        _lastTranscript.value = cleanInput
        _state.value = AssistantState.THINKING

        // Append user turn to history (keep last 20 turns)
        conversationHistory.add(JsonObject().apply {
            addProperty("role", "user")
            add("parts", JsonArray().apply {
                add(JsonObject().apply { addProperty("text", cleanInput) })
            })
        })
        while (conversationHistory.size > 20) {
            conversationHistory.removeAt(0)
        }

        activeJob = scope.launch {
            runTurnLoop(apiKey)
        }
    }

    private suspend fun runTurnLoop(apiKey: String) {
        var safetyLoops = 0
        while (safetyLoops < 8) {
            safetyLoops++
            val (fullReplyText, functionCalls) = streamGeminiOnce(apiKey)
            if (fullReplyText.isNotEmpty()) {
                conversationHistory.add(JsonObject().apply {
                    addProperty("role", "model")
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", fullReplyText) })
                    })
                })
            }

            if (functionCalls.isEmpty()) {
                flushRemainingBuffer()
                break
            }

            // Record model tool call in history & execute tools
            val modelParts = JsonArray()
            val fnResponseParts = JsonArray()
            for (call in functionCalls) {
                val name = call.get("name")?.asString ?: continue
                val args = call.getAsJsonObject("args") ?: JsonObject()
                modelParts.add(JsonObject().apply {
                    add("functionCall", JsonObject().apply {
                        addProperty("name", name)
                        add("args", args)
                    })
                })
                val toolRes = toolDispatcher.dispatch(name, args)
                fnResponseParts.add(JsonObject().apply {
                    add("functionResponse", JsonObject().apply {
                        addProperty("name", name)
                        add("response", toolRes)
                    })
                })
            }

            conversationHistory.add(JsonObject().apply {
                addProperty("role", "model")
                add("parts", modelParts)
            })
            conversationHistory.add(JsonObject().apply {
                addProperty("role", "user")
                add("parts", fnResponseParts)
            })
        }
    }

    private fun discoverFlashModel(apiKey: String): String? {
        return try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                .get()
                .build()
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                val models = root.getAsJsonArray("models") ?: return null
                val candidates = mutableListOf<String>()
                for (m in models) {
                    val obj = m.asJsonObject
                    val name = obj.get("name")?.asString?.removePrefix("models/") ?: continue
                    val methods = obj.getAsJsonArray("supportedGenerationMethods")?.map { it.asString }.orEmpty()
                    if ("generateContent" in methods && name.contains("flash", ignoreCase = true) && !name.contains("tts", ignoreCase = true)) {
                        candidates.add(name)
                    }
                }
                candidates.firstOrNull { it.startsWith("gemini-3") }
                    ?: candidates.firstOrNull { it.startsWith("gemini-2.5") }
                    ?: candidates.firstOrNull()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun streamGeminiOnce(apiKey: String): Pair<String, List<JsonObject>> = withContext(Dispatchers.IO) {
        val modelsToTry = mutableListOf("gemini-3.8-flash", "gemini-2.5-flash")
        val discovered = discoverFlashModel(apiKey)
        if (discovered != null && !modelsToTry.contains(discovered)) {
            modelsToTry.add(0, discovered)
        }
        val collectedText = StringBuilder()
        val collectedCalls = mutableListOf<JsonObject>()

        val payload = JsonObject().apply {
            add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty(
                            "text",
                            PromptBuilder.buildSystemInstruction(
                                assistantName = prefs.assistantName,
                                gender = prefs.gender,
                                persona = PersonaManager.current()
                            )
                        )
                    })
                })
            })
            val contentsArr = JsonArray()
            conversationHistory.forEach { contentsArr.add(it) }
            add("contents", contentsArr)
            add("tools", toolDispatcher.buildToolDeclarations())
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.85)
                addProperty("maxOutputTokens", 300)
            })
        }

        val body = gson.toJson(payload).toRequestBody("application/json".toMediaType())

        var lastError = ""
        for (model in modelsToTry) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse&key=$apiKey"
            val req = Request.Builder().url(url).post(body).build()
            try {
                okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty()
                        lastError = "HTTP ${resp.code}: ${extractErrorMessage(errBody)}"
                        if (resp.code == 404) {
                            return@use // try fallback model
                        }
                        _isConnected.value = resp.code != 401 && resp.code != 403
                        _lastReply.value = "Gemini error ($lastError)"
                        _state.value = AssistantState.STANDBY
                        return@withContext Pair("", emptyList())
                    }

                    _isConnected.value = true
                    val stream = resp.body?.byteStream() ?: return@withContext Pair("", emptyList())
                    val reader = BufferedReader(InputStreamReader(stream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val raw = line?.trim().orEmpty()
                        if (!raw.startsWith("data:")) continue
                        val jsonStr = raw.removePrefix("data:").trim()
                        if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                        val root = try {
                            JsonParser.parseString(jsonStr).asJsonObject
                        } catch (_: Throwable) {
                            null
                        } ?: continue

                        val candidates = root.getAsJsonArray("candidates") ?: continue
                        val content = candidates.firstOrNull()?.asJsonObject?.getAsJsonObject("content") ?: continue
                        val parts = content.getAsJsonArray("parts") ?: continue
                        for (p in parts) {
                            val partObj = p.asJsonObject
                            val txt = partObj.get("text")?.asString
                            if (!txt.isNullOrEmpty()) {
                                collectedText.append(txt)
                                processTextChunk(txt)
                            }
                            val fnCall = partObj.getAsJsonObject("functionCall")
                            if (fnCall != null) {
                                collectedCalls.add(fnCall)
                            }
                        }
                    }
                    return@withContext Pair(collectedText.toString(), collectedCalls)
                }
            } catch (t: Throwable) {
                lastError = t.message ?: "Network error"
            }
        }

        if (lastError.isNotEmpty()) {
            _lastReply.value = "Connection error: $lastError"
            _state.value = AssistantState.STANDBY
        }
        Pair(collectedText.toString(), collectedCalls)
    }

    private fun extractErrorMessage(raw: String): String {
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            obj.getAsJsonObject("error")?.get("message")?.asString ?: raw.take(120)
        } catch (_: Throwable) {
            raw.take(120)
        }
    }

    fun bargeInInterrupt() {
        pcmPlayer.interruptAndClear()
        visemeTimeline.clear()
        textBuffer.clear()
        ttsJob?.cancel()
    }

    private fun processTextChunk(chunk: String) {
        textBuffer.append(chunk)
        val rawStr = textBuffer.toString()
        val emotionRegex = Regex("^\\s*\\[emotion:([a-zA-Z_]+)\\]\\s*")
        val match = emotionRegex.find(rawStr)
        if (match != null) {
            _currentEmotion.value = EmotionTag.fromString(match.groupValues[1])
            textBuffer.delete(0, match.range.last + 1)
        }

        val buffered = textBuffer.toString()
        val wordCount = buffered.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size
        val hasBoundary = buffered.indexOfAny(charArrayOf('.', '?', '!', ',', '\n')) >= 0
        if (hasBoundary || wordCount >= 12) {
            val sentence = buffered.trim()
            textBuffer.clear()
            if (sentence.isNotEmpty()) {
                enqueueSentenceForTts(sentence)
            }
        }
    }

    private fun flushRemainingBuffer() {
        val rem = textBuffer.toString()
            .replace(Regex("\\[emotion:[a-zA-Z_]+\\]"), "")
            .trim()
        textBuffer.clear()
        if (rem.isNotEmpty()) {
            enqueueSentenceForTts(rem)
        } else if (!pcmPlayer.isPlaying) {
            _state.value = AssistantState.STANDBY
        }
    }

    private fun enqueueSentenceForTts(sentence: String) {
        val clean = sentence.replace(Regex("\\[emotion:[a-zA-Z_]+\\]"), "").trim()
        if (clean.isEmpty()) return
        _lastReply.value = clean
        _state.value = AssistantState.SPEAKING

        val expectedGen = pcmPlayer.currentGeneration()
        val prevJob = ttsJob
        ttsJob = scope.launch {
            prevJob?.join()
            if (pcmPlayer.currentGeneration() != expectedGen) return@launch
            val voiceId = PersonaManager.current().voiceIdOverrideOrNull ?: prefs.activeVoiceId
            val isFemale = prefs.gender == SaraPreferences.GENDER_FEMALE
            val ok = elevenLabsClient.speakSentence(
                apiKey = prefs.elevenLabsApiKey,
                voiceId = voiceId,
                sentence = clean,
                isFemale = isFemale,
                expectedGen = expectedGen,
                applyAutoTune = singModeActive && prefs.autoTuneEnabled
            )
            if (!ok && pcmPlayer.currentGeneration() == expectedGen) {
                // Build synthetic character viseme timeline so avatar lips still move naturally
                val chars = clean.map { it.toString() }
                val starts = clean.indices.map { it * 0.065 }
                val ends = clean.indices.map { (it + 1) * 0.065 }
                visemeTimeline.appendFrames(
                    com.sara.assistant.audio.VisemeMapper.buildTimelineFromAlignment(chars, starts, ends)
                )
                onFallbackSpeak(clean, isFemale) {
                    if (!pcmPlayer.isPlaying) {
                        _state.value = AssistantState.STANDBY
                    }
                }
            } else if (!pcmPlayer.isPlaying) {
                _state.value = AssistantState.STANDBY
            }
        }
    }

    suspend fun testConnection(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return@withContext Result.failure(IllegalArgumentException("API key is empty"))
        try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$cleanKey")
                .get()
                .build()
            okHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    _isConnected.value = true
                    Result.success("Gemini API connected")
                } else {
                    val detail = extractErrorMessage(resp.body?.string().orEmpty())
                    Result.failure(Exception("HTTP ${resp.code}: $detail"))
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
