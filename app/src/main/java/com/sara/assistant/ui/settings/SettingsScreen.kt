package com.sara.assistant.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.sara.assistant.data.SaraPreferences
import com.sara.assistant.live.GeminiLiveClient
import com.sara.assistant.service.SaraOverlayService
import com.sara.assistant.tts.ElevenLabsClient
import com.sara.assistant.tts.ElevenLabsVoice
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    prefs: SaraPreferences,
    geminiClient: GeminiLiveClient,
    elevenLabsClient: ElevenLabsClient,
    onGenderChanged: (String) -> Unit,
    onThemeChanged: (Boolean) -> Unit,
    onWakeWordChanged: (Boolean) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var geminiKey by remember { mutableStateOf(prefs.geminiApiKey) }
    var elevenKey by remember { mutableStateOf(prefs.elevenLabsApiKey) }
    var gender by remember { mutableStateOf(prefs.gender) }
    var isDark by remember { mutableStateOf(prefs.isDarkTheme) }
    var wakeEnabled by remember { mutableStateOf(prefs.wakeWordEnabled) }
    var autoTune by remember { mutableStateOf(prefs.autoTuneEnabled) }

    var editingProvider by remember { mutableStateOf<String?>(null) }
    var tempKeyInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var showVoicePicker by remember { mutableStateOf(false) }
    var voices by remember { mutableStateOf<List<ElevenLabsVoice>>(emptyList()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                statusMessage?.let { msg ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(msg, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // Row 1a: Gemini API Key
            item {
                SettingsKeyRow(
                    title = "Gemini API Key",
                    maskedValue = prefs.maskKey(geminiKey),
                    onEdit = {
                        tempKeyInput = geminiKey
                        editingProvider = "gemini"
                    },
                    onTest = {
                        scope.launch {
                            statusMessage = "Testing Gemini..."
                            val res = geminiClient.testConnection(geminiKey)
                            statusMessage = res.fold(
                                onSuccess = { it },
                                onFailure = { "Gemini error: ${it.message}" }
                            )
                        }
                    }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }

            // Row 1b: ElevenLabs API Key
            item {
                SettingsKeyRow(
                    title = "ElevenLabs API Key",
                    maskedValue = prefs.maskKey(elevenKey),
                    onEdit = {
                        tempKeyInput = elevenKey
                        editingProvider = "elevenlabs"
                    },
                    onTest = {
                        scope.launch {
                            statusMessage = "Testing ElevenLabs..."
                            val res = elevenLabsClient.testConnection(elevenKey)
                            statusMessage = res.fold(
                                onSuccess = { it },
                                onFailure = { "ElevenLabs error: ${it.message}" }
                            )
                        }
                    }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }

            // Row 2: Gender Toggle (Female / Male)
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Avatar & Voice Gender", fontWeight = FontWeight.Medium)
                        Text(
                            if (gender == SaraPreferences.GENDER_FEMALE) "Female (Default)" else "Male",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = gender == SaraPreferences.GENDER_MALE,
                        onCheckedChange = { isMale ->
                            val newGender = if (isMale) SaraPreferences.GENDER_MALE else SaraPreferences.GENDER_FEMALE
                            gender = newGender
                            prefs.gender = newGender
                            onGenderChanged(newGender)
                        }
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }

            // Row 3: ElevenLabs Voice Picker
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            scope.launch {
                                statusMessage = "Fetching ElevenLabs voices..."
                                elevenLabsClient.fetchVoices(elevenKey).fold(
                                    onSuccess = {
                                        voices = it
                                        showVoicePicker = true
                                        statusMessage = null
                                    },
                                    onFailure = {
                                        statusMessage = "Failed to load voices: ${it.message}"
                                    }
                                )
                            }
                        }
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("ElevenLabs Voice", fontWeight = FontWeight.Medium)
                        Text(
                            "Active ID: ${prefs.activeVoiceId}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("Change", color = MaterialTheme.colorScheme.primary)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }

            // Row 4: System Permissions (Default Assistant, Accessibility, Overlay, Wake Word)
            item {
                Text(
                    "System Control & Permissions",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Accessibility") }

                    OutlinedButton(
                        onClick = {
                            if (!Settings.canDrawOverlays(context)) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                )
                            } else {
                                context.startService(Intent(context, SaraOverlayService::class.java))
                                statusMessage = "Floating overlay started"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Overlay") }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Set as Default Digital Assistant") }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(top = 8.dp))
            }

            // Row 5: Wake Word, Auto-Tune Singing & Monochrome Theme
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Always-On Wake Word (\"Sara\")", fontWeight = FontWeight.Medium)
                        Text("Listen anytime in background", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = wakeEnabled, onCheckedChange = {
                        wakeEnabled = it
                        prefs.wakeWordEnabled = it
                        onWakeWordChanged(it)
                    })
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Auto-Tune Singing Mode", fontWeight = FontWeight.Medium)
                        Text("Pitch-quantized vocal singing", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = autoTune, onCheckedChange = {
                        autoTune = it
                        prefs.autoTuneEnabled = it
                    })
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Dark Monochrome Theme", fontWeight = FontWeight.Medium)
                    Switch(checked = isDark, onCheckedChange = {
                        isDark = it
                        prefs.isDarkTheme = it
                        onThemeChanged(it)
                    })
                }
            }
        }
    }

    // Key entry dialog
    editingProvider?.let { provider ->
        AlertDialog(
            onDismissRequest = { editingProvider = null },
            title = { Text(if (provider == "gemini") "Gemini API Key" else "ElevenLabs API Key") },
            text = {
                OutlinedTextField(
                    value = tempKeyInput,
                    onValueChange = { tempKeyInput = it },
                    label = { Text("Paste API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (provider == "gemini") {
                        geminiKey = tempKeyInput.trim()
                        prefs.geminiApiKey = geminiKey
                        geminiClient.connect()
                    } else {
                        elevenKey = tempKeyInput.trim()
                        prefs.elevenLabsApiKey = elevenKey
                    }
                    editingProvider = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editingProvider = null }) { Text("Cancel") }
            }
        )
    }

    // Voice picker dialog
    if (showVoicePicker) {
        AlertDialog(
            onDismissRequest = { showVoicePicker = false },
            title = { Text("Select ElevenLabs Voice") },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(voices) { v ->
                        ListItem(
                            headlineContent = { Text(v.name) },
                            supportingContent = { Text("${v.category} • ${v.voiceId}") },
                            modifier = Modifier.clickable {
                                if (gender == SaraPreferences.GENDER_MALE) {
                                    prefs.voiceIdMale = v.voiceId
                                } else {
                                    prefs.voiceIdFemale = v.voiceId
                                }
                                showVoicePicker = false
                                statusMessage = "Voice set to ${v.name}"
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showVoicePicker = false }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun SettingsKeyRow(
    title: String,
    maskedValue: String,
    onEdit: () -> Unit,
    onTest: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).clickable { onEdit() }) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(maskedValue, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = onEdit) { Text("Edit") }
            OutlinedButton(onClick = onTest) { Text("Test") }
        }
    }
}
