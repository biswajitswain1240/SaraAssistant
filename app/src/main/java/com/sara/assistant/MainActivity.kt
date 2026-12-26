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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.EmotionTag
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
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SaraPreferences
    private lateinit var pcmPlayer: PcmPlayer
    private lateinit var visemeTimeline: VisemeTimeline
    private lateinit var elevenLabsClient: ElevenLabsClient
    private lateinit var toolDispatcher: ToolDispatcher
    private lateinit var geminiClient: GeminiLiveClient
    private lateinit var blendShapeController: BlendShapeController

    private var androidTts: TextToSpeech? = null
    private var ttsReady = false
    private var onTtsDoneCallback: (() -> Unit)? = null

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
        blendShapeController = BlendShapeController(pcmPlayer, visemeTimeline)

        androidTts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                androidTts?.language = Locale("en", "IN")
                ttsReady = true
            }
        }
        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                blendShapeController.fallbackSpeakingStartMs = System.currentTimeMillis()
            }

            override fun onDone(utteranceId: String?) {
                blendShapeController.fallbackSpeakingStartMs = 0L
                onTtsDoneCallback?.invoke()
                onTtsDoneCallback = null
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                blendShapeController.fallbackSpeakingStartMs = 0L
                onTtsDoneCallback?.invoke()
                onTtsDoneCallback = null
            }
        })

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
            scope = lifecycleScope,
            onFallbackSpeak = { text, isFemale, onDone ->
                if (ttsReady) {
                    onTtsDoneCallback = onDone
                    androidTts?.setPitch(if (isFemale) 1.15f else 0.85f)
                    androidTts?.setSpeechRate(1.02f)
                    androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sara_utt_${System.currentTimeMillis()}")
                } else {
                    onDone()
                }
            }
        )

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
                    FuturisticAssistantScreen(
                        gender = gender,
                        assistantState = assistantState,
                        emotionTag = emotionTag,
                        lastTranscript = lastTranscript,
                        lastReply = lastReply,
                        isConnected = isConnected,
                        isListeningMic = isListeningMic,
                        hasGeminiKey = prefs.geminiApiKey.isNotBlank(),
                        blendShapeController = blendShapeController,
                        onToggleGender = {
                            val next = if (gender == SaraPreferences.GENDER_FEMALE) {
                                SaraPreferences.GENDER_MALE
                            } else {
                                SaraPreferences.GENDER_FEMALE
                            }
                            gender = next
                            prefs.gender = next
                        },
                        onMicClick = { toggleVoiceInput() },
                        onInterruptClick = {
                            geminiClient.bargeInInterrupt()
                            androidTts?.stop()
                            blendShapeController.fallbackSpeakingStartMs = 0L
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
            androidTts?.stop()
            blendShapeController.fallbackSpeakingStartMs = 0L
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
        androidTts?.shutdown()
        geminiClient.disconnect()
        pcmPlayer.release()
    }
}

@Composable
private fun FuturisticAssistantScreen(
    gender: String,
    assistantState: AssistantState,
    emotionTag: EmotionTag,
    lastTranscript: String,
    lastReply: String,
    isConnected: Boolean,
    isListeningMic: Boolean,
    hasGeminiKey: Boolean,
    blendShapeController: BlendShapeController,
    onToggleGender: () -> Unit,
    onMicClick: () -> Unit,
    onInterruptClick: () -> Unit,
    onSendText: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    var inputText by remember { mutableStateOf("") }

    val infiniteTransition = rememberInfiniteTransition(label = "hudPulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alpha"
    )
    val scanAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scan"
    )

    val isActive = assistantState == AssistantState.SPEAKING ||
        assistantState == AssistantState.THINKING ||
        isListeningMic

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Futuristic Top HUD Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isConnected) Color.White.copy(alpha = pulseAlpha)
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "SARA // OS",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            letterSpacing = 1.5.sp
                        )
                    }
                    Text(
                        "${PersonaManager.current().label.uppercase()} • ${assistantState.name} • ${emotionTag.name}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Instant Male / Female Avatar Switcher Pill
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                            .clickable { onToggleGender() }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (gender == SaraPreferences.GENDER_FEMALE) "♀ FEMALE" else "♂ MALE",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 3D Avatar Holographic HUD Viewport
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF070707))
            ) {
                AvatarView(
                    gender = gender,
                    assistantState = assistantState,
                    emotionTag = emotionTag,
                    blendShapeController = blendShapeController,
                    modifier = Modifier.fillMaxSize()
                )

                // Futuristic HUD Corner Brackets & Orbital Ring Overlay
                val hudColor = MaterialTheme.colorScheme.primary.copy(alpha = if (isActive) pulseAlpha else 0.40f)
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeW = 2.5.dp.toPx()
                    val corner = 26.dp.toPx()
                    val pad = 12.dp.toPx()
                    val w = size.width
                    val h = size.height

                    // Top-Left Bracket
                    drawLine(hudColor, Offset(pad, pad + corner), Offset(pad, pad), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(pad, pad), Offset(pad + corner, pad), strokeW, StrokeCap.Round)
                    // Top-Right Bracket
                    drawLine(hudColor, Offset(w - pad - corner, pad), Offset(w - pad, pad), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(w - pad, pad), Offset(w - pad, pad + corner), strokeW, StrokeCap.Round)
                    // Bottom-Left Bracket
                    drawLine(hudColor, Offset(pad, h - pad - corner), Offset(pad, h - pad), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(pad, h - pad), Offset(pad + corner, h - pad), strokeW, StrokeCap.Round)
                    // Bottom-Right Bracket
                    drawLine(hudColor, Offset(w - pad - corner, h - pad), Offset(w - pad, h - pad), strokeW, StrokeCap.Round)
                    drawLine(hudColor, Offset(w - pad, h - pad), Offset(w - pad, h - pad - corner), strokeW, StrokeCap.Round)

                    // Subtle orbital scanner arc when active
                    if (isActive) {
                        val arcSize = minOf(w, h) * 0.78f
                        drawArc(
                            color = hudColor.copy(alpha = 0.35f),
                            startAngle = scanAngle,
                            sweepAngle = 70f,
                            useCenter = false,
                            topLeft = Offset((w - arcSize) / 2f, (h - arcSize) / 2f),
                            size = androidx.compose.ui.geometry.Size(arcSize, arcSize),
                            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                }

                // Live Reaction / Emotion Telemetry Tag inside HUD
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 14.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xAA000000))
                        .border(1.dp, hudColor, RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = when {
                            isListeningMic -> "LISTENING..."
                            assistantState == AssistantState.SPEAKING -> "SPEAKING • ${emotionTag.name}"
                            assistantState == AssistantState.THINKING -> "PROCESSING..."
                            else -> "READY • ${emotionTag.name}"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color.White
                    )
                }

                if (!hasGeminiKey) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("SYSTEM KEY REQUIRED", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Open Settings to enter your Gemini API Key & ElevenLabs Key.",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = onOpenSettings) { Text("Open Settings") }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Futuristic Transcript & Reply Console
            if (lastTranscript.isNotBlank() || lastReply.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    if (lastTranscript.isNotBlank()) {
                        Text(
                            "YOU > $lastTranscript",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    if (lastReply.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            lastReply,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 3
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // Quick Futuristic Action Chips
            val quickPrompts = listOf("Gaana gao", "Puzzle pucho", "Game khelein", "Nakhre dikhao", "Kisne banaya?")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickPrompts.forEach { prompt ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                            .clickable { onSendText(prompt) }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(prompt, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Bottom Input & Mic HUD Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Command Sara...", fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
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
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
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
                        .border(
                            1.5.dp,
                            if (isListeningMic) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            CircleShape
                        )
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
