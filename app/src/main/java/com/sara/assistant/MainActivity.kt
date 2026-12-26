package com.sara.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.PersonaManager
import com.sara.assistant.data.SaraPreferences
import com.sara.assistant.live.AssistantState
import com.sara.assistant.live.GeminiLiveClient
import com.sara.assistant.service.SaraForegroundService
import com.sara.assistant.service.SaraOverlayService
import com.sara.assistant.tools.ToolDispatcher
import com.sara.assistant.tts.ElevenLabsClient
import com.sara.assistant.ui.avatar.AvatarView
import com.sara.assistant.ui.avatar.BlendShapeController
import com.sara.assistant.ui.settings.SettingsScreen
import com.sara.assistant.ui.theme.SaraTheme
import kotlinx.coroutines.CompletableDeferred

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SaraPreferences
    private lateinit var pcmPlayer: PcmPlayer
    private lateinit var visemeTimeline: VisemeTimeline
    private lateinit var elevenLabsClient: ElevenLabsClient
    private lateinit var toolDispatcher: ToolDispatcher
    private lateinit var geminiClient: GeminiLiveClient
    private lateinit var blendShapeController: BlendShapeController

    private var speechRecognizer: SpeechRecognizer? = null
    private var pendingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private var pendingConfirmMessage by mutableStateOf<String?>(null)
    private var isListeningMic by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true && prefs.wakeWordEnabled) {
            startAlwaysOnService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = SaraPreferences(this)
        pcmPlayer = PcmPlayer()
        visemeTimeline = VisemeTimeline()
        elevenLabsClient = ElevenLabsClient(pcmPlayer, visemeTimeline)

        toolDispatcher = ToolDispatcher(
            context = this,
            prefs = prefs,
            onRequestVoiceSwitch = { vid ->
                if (prefs.gender == SaraPreferences.GENDER_MALE) prefs.voiceIdMale = vid
                else prefs.voiceIdFemale = vid
            },
            onRequestSingMode = { enabled ->
                geminiClient.setSingMode(enabled)
            },
            onConfirmRiskyAction = { prompt ->
                val def = CompletableDeferred<Boolean>()
                pendingConfirmDeferred = def
                pendingConfirmMessage = prompt
                def.await()
            }
        )

        geminiClient = GeminiLiveClient(
            prefs = prefs,
            pcmPlayer = pcmPlayer,
            visemeTimeline = visemeTimeline,
            elevenLabsClient = elevenLabsClient,
            toolDispatcher = toolDispatcher,
            scope = lifecycleScope
        )

        blendShapeController = BlendShapeController(pcmPlayer, visemeTimeline)

        requestRequiredPermissions()
        if (prefs.geminiApiKey.isNotBlank()) {
            geminiClient.connect()
        }
        handleIntent(intent)

        setContent {
            var isDark by remember { mutableStateOf(prefs.isDarkTheme) }
            var gender by remember { mutableStateOf(prefs.gender) }
            var showSettings by remember { mutableStateOf(false) }

            val assistantState by geminiClient.state.collectAsState()
            val emotionTag by geminiClient.currentEmotion.collectAsState()
            val lastTranscript by geminiClient.lastTranscript.collectAsState()
            val lastReply by geminiClient.lastReply.collectAsState()
            val isConnected by geminiClient.isConnected.collectAsState()

            SaraTheme(darkTheme = isDark) {
                if (showSettings) {
                    SettingsScreen(
                        prefs = prefs,
                        geminiClient = geminiClient,
                        elevenLabsClient = elevenLabsClient,
                        onGenderChanged = { newG ->
                            gender = newG
                            geminiClient.connect()
                        },
                        onThemeChanged = { isDark = it },
                        onWakeWordChanged = { enabled ->
                            if (enabled) startAlwaysOnService()
                            else stopService(Intent(this, SaraForegroundService::class.java))
                        },
                        onBack = { showSettings = false }
                    )
                } else {
                    MainAssistantScreen(
                        gender = gender,
                        assistantState = assistantState,
                        emotionTag = emotionTag,
                        lastTranscript = lastTranscript,
                        lastReply = lastReply,
                        isConnected = isConnected,
                        isListeningMic = isListeningMic,
                        hasKeys = prefs.geminiApiKey.isNotBlank() && prefs.elevenLabsApiKey.isNotBlank(),
                        blendShapeController = blendShapeController,
                        onMicClick = { toggleVoiceInput() },
                        onInterruptClick = {
                            geminiClient.bargeInInterrupt()
                            toolDispatcher.cancelCurrentTask()
                        },
                        onSendText = { text ->
                            geminiClient.sendUserText(text)
                        },
                        onOpenSettings = { showSettings = true }
                    )
                }

                pendingConfirmMessage?.let { msg ->
                    AlertDialog(
                        onDismissRequest = {
                            pendingConfirmDeferred?.complete(false)
                            pendingConfirmMessage = null
                        },
                        title = { Text("Confirm Action") },
                        text = { Text(msg) },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingConfirmDeferred?.complete(true)
                                pendingConfirmMessage = null
                            }) { Text("Allow") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                pendingConfirmDeferred?.complete(false)
                                pendingConfirmMessage = null
                            }) { Text("Deny") }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val cmd = intent.getStringExtra(SaraForegroundService.EXTRA_COMMAND)
        if (!cmd.isNullOrBlank()) {
            geminiClient.sendUserText(cmd)
        } else if (intent.getBooleanExtra("activate_listening", false)) {
            startVoiceRecognition()
        }
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else if (prefs.wakeWordEnabled) {
            startAlwaysOnService()
        }
    }

    private fun startAlwaysOnService() {
        val svcIntent = Intent(this, SaraForegroundService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        if (Settings.canDrawOverlays(this)) {
            startService(Intent(this, SaraOverlayService::class.java))
        }
    }

    private fun toggleVoiceInput() {
        if (isListeningMic) {
            speechRecognizer?.stopListening()
            isListeningMic = false
            SaraForegroundService.isForegroundMicPaused = false
        } else {
            geminiClient.bargeInInterrupt()
            startVoiceRecognition()
        }
    }

    private fun startVoiceRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        SaraForegroundService.isForegroundMicPaused = true
        isListeningMic = true
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isListeningMic = false
                    SaraForegroundService.isForegroundMicPaused = false
                }
                override fun onError(error: Int) {
                    isListeningMic = false
                    SaraForegroundService.isForegroundMicPaused = false
                }
                override fun onResults(results: Bundle?) {
                    isListeningMic = false
                    SaraForegroundService.isForegroundMicPaused = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) {
                        geminiClient.sendUserText(text)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            startListening(intent)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        geminiClient.disconnect()
        pcmPlayer.release()
    }
}

@Composable
private fun MainAssistantScreen(
    gender: String,
    assistantState: AssistantState,
    emotionTag: com.sara.assistant.data.EmotionTag,
    lastTranscript: String,
    lastReply: String,
    isConnected: Boolean,
    isListeningMic: Boolean,
    hasKeys: Boolean,
    blendShapeController: BlendShapeController,
    onMicClick: () -> Unit,
    onInterruptClick: () -> Unit,
    onSendText: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    var inputText by remember { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "SARA",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${PersonaManager.current().label} • ${if (isConnected) assistantState.name else "OFFLINE"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                }
            }

            Spacer(Modifier.height(12.dp))

            // 3D Avatar Viewport (Natural skin/hair/eyes inside monochrome chrome)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(24.dp))
            ) {
                AvatarView(
                    gender = gender,
                    assistantState = assistantState,
                    emotionTag = emotionTag,
                    blendShapeController = blendShapeController,
                    modifier = Modifier.fillMaxSize()
                )

                if (!hasKeys) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Add Gemini & ElevenLabs API Keys", fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Open Settings to enter your keys and wake Sara.",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = onOpenSettings) { Text("Open Settings") }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Live Captions
            if (lastTranscript.isNotBlank()) {
                Text(
                    "You: $lastTranscript",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            }
            if (lastReply.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    lastReply,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 3
                )
            }

            Spacer(Modifier.height(12.dp))

            // Bottom Input & Mic Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Talk or type to Sara...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                )

                if (inputText.isNotBlank()) {
                    IconButton(
                        onClick = {
                            val msg = inputText.trim()
                            inputText = ""
                            onSendText(msg)
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    ) {
                        Icon(Icons.Default.Send, contentDescription = "Send", tint = MaterialTheme.colorScheme.onPrimary)
                    }
                }

                if (assistantState == AssistantState.SPEAKING) {
                    IconButton(
                        onClick = onInterruptClick,
                        modifier = Modifier
                            .size(48.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = "Stop")
                    }
                }

                IconButton(
                    onClick = onMicClick,
                    modifier = Modifier
                        .size(54.dp)
                        .background(
                            if (isListeningMic) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            CircleShape
                        )
                ) {
                    Icon(
                        Icons.Default.Mic,
                        contentDescription = "Speak",
                        tint = if (isListeningMic) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
