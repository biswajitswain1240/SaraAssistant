package com.sara.assistant.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sara.assistant.MainActivity
import com.sara.assistant.data.SaraPreferences
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Always-on foreground service using a steady AudioRecord VAD loop so the microphone
 * stays smoothly open without Android SpeechRecognizer on/off flickering.
 * SpeechRecognizer is only invoked briefly when actual speech energy is detected.
 */
class SaraForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "sara_always_on"
        const val NOTIF_ID = 1001
        const val ACTION_WAKE_TRIGGERED = "com.sara.assistant.WAKE_TRIGGERED"
        const val EXTRA_COMMAND = "wake_command"

        @Volatile
        var isForegroundMicPaused: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var prefs: SaraPreferences

    @Volatile
    private var isLoopRunning = false
    @Volatile
    private var isRecognizingUtterance = false
    private var vadThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = SaraPreferences(this)
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())
        if (prefs.wakeWordEnabled) {
            startVadLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (prefs.wakeWordEnabled && !isLoopRunning) {
            startVadLoop()
        } else if (!prefs.wakeWordEnabled && isLoopRunning) {
            stopVadLoop()
        }
        return START_STICKY
    }

    private fun startVadLoop() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        if (isLoopRunning) return
        isLoopRunning = true

        vadThread = thread(start = true, name = "SaraVadThread") {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    isLoopRunning = false
                    return@thread
                }
                recorder.startRecording()
                val buf = ShortArray(1600) // 100ms chunks
                var consecutiveLoudFrames = 0

                while (isLoopRunning) {
                    if (isForegroundMicPaused || isRecognizingUtterance) {
                        Thread.sleep(250)
                        continue
                    }
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = buf[i].toDouble()
                            sumSq += s * s
                        }
                        val rms = sqrt(sumSq / read)
                        if (rms > 1400.0) {
                            consecutiveLoudFrames++
                            if (consecutiveLoudFrames >= 2) {
                                consecutiveLoudFrames = 0
                                recorder.stop()
                                triggerSingleUtteranceCheck()
                                // Wait until SpeechRecognizer finishes
                                while (isRecognizingUtterance && isLoopRunning) {
                                    Thread.sleep(150)
                                }
                                if (isLoopRunning) {
                                    recorder.startRecording()
                                }
                            }
                        } else {
                            consecutiveLoudFrames = 0
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    recorder?.stop()
                    recorder?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun triggerSingleUtteranceCheck() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        isRecognizingUtterance = true
        mainHandler.post {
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
                        isRecognizingUtterance = false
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
                        isRecognizingUtterance = false
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                sr.startListening(intent)
            } catch (_: Throwable) {
                isRecognizingUtterance = false
            }
        }
    }

    private fun stopVadLoop() {
        isLoopRunning = false
        vadThread?.interrupt()
        vadThread = null
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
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
            .setContentTitle("Sara is ready")
            .setContentText("Say \"Sara\" anytime to talk")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopVadLoop()
        super.onDestroy()
    }
}
