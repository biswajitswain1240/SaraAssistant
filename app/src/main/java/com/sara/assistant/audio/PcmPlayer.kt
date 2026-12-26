package com.sara.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency 24kHz PCM16 mono AudioTrack player with generation-counter barge-in
 * and exact playback-position clock for VisemeTimeline lip-sync.
 */
class PcmPlayer {

    companion object {
        const val SAMPLE_RATE = 24000
    }

    private var audioTrack: AudioTrack? = null
    private val generation = AtomicInteger(0)
    private val totalFramesWritten = AtomicLong(0L)
    private val lock = Any()

    @Volatile
    var isPlaying: Boolean = false
        private set

    fun currentGeneration(): Int = generation.get()

    fun currentPlaybackPositionMs(): Long {
        val track = audioTrack ?: return 0L
        return try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                (track.playbackHeadPosition.toLong() * 1000L) / SAMPLE_RATE
            } else {
                0L
            }
        } catch (_: Throwable) {
            0L
        }
    }

    fun writtenDurationMs(): Long {
        return (totalFramesWritten.get() * 1000L) / SAMPLE_RATE
    }

    fun interruptAndClear() {
        generation.incrementAndGet()
        isPlaying = false
        synchronized(lock) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
            } catch (_: Throwable) {
            }
            totalFramesWritten.set(0L)
        }
    }

    private fun ensureTrack(): AudioTrack {
        synchronized(lock) {
            val existing = audioTrack
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    existing.play()
                }
                return existing
            }
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, SAMPLE_RATE * 2 / 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
            return track
        }
    }

    suspend fun writePcm(pcmBytes: ByteArray, expectedGen: Int, applyAutoTune: Boolean = false) {
        if (pcmBytes.isEmpty() || generation.get() != expectedGen) return
        withContext(Dispatchers.IO) {
            if (generation.get() != expectedGen) return@withContext
            val processed = if (applyAutoTune) {
                AutoTuneProcessor.processPcm16(pcmBytes)
            } else {
                pcmBytes
            }
            val track = ensureTrack()
            isPlaying = true
            var offset = 0
            while (offset < processed.size && generation.get() == expectedGen) {
                val written = track.write(processed, offset, processed.size - offset)
                if (written <= 0) break
                offset += written
                totalFramesWritten.addAndGet((written / 2).toLong())
            }
        }
    }

    fun release() {
        interruptAndClear()
        synchronized(lock) {
            try {
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
        }
    }
}
