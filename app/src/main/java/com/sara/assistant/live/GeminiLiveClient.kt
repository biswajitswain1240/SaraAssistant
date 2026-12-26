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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
    private val scope: CoroutineScope
) {
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val gson = Gson()
    private var webSocket: WebSocket? = null
    private val textBuffer = StringBuilder()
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

    private var ttsJob: Job? = null

    fun setSingMode(enabled: Boolean) {
        singModeActive = enabled
    }

    fun connect() {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank()) return

        disconnect()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _isConnected.value = true
                sendSetupMessage(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                _isConnected.value = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _isConnected.value = false
                _state.value = AssistantState.STANDBY
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val setup = JsonObject().apply {
            add("setup", JsonObject().apply {
                addProperty("model", "models/gemini-2.0-flash-exp")
                add("generationConfig", JsonObject().apply {
                    // Use TEXT modality so ElevenLabs handles all spoken audio
                    add("responseModalities", JsonArray().apply { add("TEXT") })
                    addProperty("temperature", 0.85)
                })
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
                add("tools", toolDispatcher.buildToolDeclarations())
            })
        }
        ws.send(gson.toJson(setup))
    }

    fun sendUserText(userText: String) {
        if (userText.isBlank()) return
        if (!_isConnected.value) {
            connect()
        }
        bargeInInterrupt()
        _lastTranscript.value = userText
        _state.value = AssistantState.THINKING

        val msg = JsonObject().apply {
            add("clientContent", JsonObject().apply {
                add("turns", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        add("parts", JsonArray().apply {
                            add(JsonObject().apply { addProperty("text", userText) })
                        })
                    })
                })
                addProperty("turnComplete", true)
            })
        }
        webSocket?.send(gson.toJson(msg))
    }

    fun bargeInInterrupt() {
        pcmPlayer.interruptAndClear()
        visemeTimeline.clear()
        textBuffer.clear()
        ttsJob?.cancel()
    }

    private fun handleServerMessage(rawJson: String) {
        try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            val serverContent = root.getAsJsonObject("serverContent")
            if (serverContent != null) {
                if (serverContent.get("interrupted")?.asBoolean == true) {
                    bargeInInterrupt()
                    _state.value = AssistantState.LISTENING
                    return
                }

                val modelTurn = serverContent.getAsJsonObject("modelTurn")
                val parts = modelTurn?.getAsJsonArray("parts")
                parts?.forEach { elem ->
                    val part = elem.asJsonObject
                    val textChunk = part.get("text")?.asString
                    if (!textChunk.isNullOrEmpty()) {
                        processTextChunk(textChunk)
                    }
                }

                if (serverContent.get("turnComplete")?.asBoolean == true) {
                    flushRemainingBuffer()
                }
            }

            val toolCall = root.getAsJsonObject("toolCall")
            if (toolCall != null) {
                val calls = toolCall.getAsJsonArray("functionCalls")
                if (calls != null) {
                    scope.launch {
                        handleToolCalls(calls)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun processTextChunk(chunk: String) {
        textBuffer.append(chunk)
        // Extract [emotion:...] tag if present at start
        val rawStr = textBuffer.toString()
        val emotionRegex = Regex("^\\s*\\[emotion:([a-zA-Z_]+)\\]\\s*")
        val match = emotionRegex.find(rawStr)
        if (match != null) {
            _currentEmotion.value = EmotionTag.fromString(match.groupValues[1])
            textBuffer.delete(0, match.range.last + 1)
        }

        // Flush on clause boundary (., ,, ?, !) or ~12 words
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
            elevenLabsClient.speakSentence(
                apiKey = prefs.elevenLabsApiKey,
                voiceId = voiceId,
                sentence = clean,
                isFemale = prefs.gender == SaraPreferences.GENDER_FEMALE,
                expectedGen = expectedGen,
                applyAutoTune = singModeActive && prefs.autoTuneEnabled
            )
            if (!pcmPlayer.isPlaying) {
                _state.value = AssistantState.STANDBY
            }
        }
    }

    private suspend fun handleToolCalls(calls: JsonArray) {
        val responses = JsonArray()
        for (elem in calls) {
            val callObj = elem.asJsonObject
            val id = callObj.get("id")?.asString ?: ""
            val name = callObj.get("name")?.asString ?: ""
            val args = callObj.getAsJsonObject("args") ?: JsonObject()
            val resObj = toolDispatcher.dispatch(name, args)
            responses.add(JsonObject().apply {
                addProperty("id", id)
                addProperty("name", name)
                add("response", resObj)
            })
        }
        val payload = JsonObject().apply {
            add("toolResponse", JsonObject().apply {
                add("functionResponses", responses)
            })
        }
        webSocket?.send(gson.toJson(payload))
    }

    fun disconnect() {
        webSocket?.close(1000, "Client disconnect")
        webSocket = null
        _isConnected.value = false
    }

    suspend fun testConnection(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalArgumentException("API key is empty"))
        try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                .get()
                .build()
            okHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) Result.success("Gemini API connected")
                else Result.failure(Exception("HTTP ${resp.code}"))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
