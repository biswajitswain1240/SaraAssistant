package com.sara.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import com.sara.assistant.MainActivity
import com.sara.assistant.data.SaraPreferences

/**
 * Always-on foreground service that keeps Sara ready 24/7 and listens for the
 * wake word "Sara" to wake and forward commands to the live assistant.
 */
class SaraForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "sara_always_on"
        const val NOTIF_ID = 1001
        const val ACTION_WAKE_TRIGGERED = "com.sara.assistant.WAKE_TRIGGERED"
        const val EXTRA_COMMAND = "wake_command"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var prefs: SaraPreferences
    private var isListeningLoopActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = SaraPreferences(this)
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
        if (prefs.wakeWordEnabled) {
            startWakeWordLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (prefs.wakeWordEnabled && !isListeningLoopActive) {
            startWakeWordLoop()
        } else if (!prefs.wakeWordEnabled && isListeningLoopActive) {
            stopWakeWordLoop()
        }
        return START_STICKY
    }

    private fun startWakeWordLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        isListeningLoopActive = true
        mainHandler.post { initAndListen() }
    }

    private fun stopWakeWordLoop() {
        isListeningLoopActive = false
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
    }

    private fun initAndListen() {
        if (!isListeningLoopActive) return
        try {
            speechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (isListeningLoopActive) {
                        mainHandler.postDelayed({ initAndListen() }, 900)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = matches?.firstOrNull()?.trim().orEmpty()
                    val wakeWord = prefs.assistantName.lowercase()
                    if (heard.lowercase().contains(wakeWord) || heard.lowercase().contains("सारा")) {
                        val cmd = heard.replace(Regex("(?i)\\b${Regex.escape(wakeWord)}\\b"), "").trim()
                        val wakeIntent = Intent(this@SaraForegroundService, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            action = ACTION_WAKE_TRIGGERED
                            putExtra(EXTRA_COMMAND, cmd)
                        }
                        startActivity(wakeIntent)
                    }
                    if (isListeningLoopActive) {
                        mainHandler.postDelayed({ initAndListen() }, 400)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.startListening(intent)
        } catch (_: Throwable) {
            if (isListeningLoopActive) {
                mainHandler.postDelayed({ initAndListen() }, 2000)
            }
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sara Always-On Assistant",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Sara awake word listening active"
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sara is listening")
            .setContentText("Say \"Sara\" anytime to talk")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopWakeWordLoop()
        super.onDestroy()
    }
}
