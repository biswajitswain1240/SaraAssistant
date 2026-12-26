package com.sara.assistant.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lightweight real-time Auto-Tune & Singing DSP processor for 24kHz PCM16 mono audio.
 * Quantizes detected vocal pitch to the nearest note in the C-major / A-minor scale,
 * applies subtle 5.5 Hz vibrato, and adds warm stereo-style chorus/echo for singing mode.
 */
object AutoTuneProcessor {

    private const val SAMPLE_RATE = 24000
    // C major scale semitone offsets within an octave (C, D, E, F, G, A, B)
    private val MAJOR_SCALE_SEMITONES = intArrayOf(0, 2, 4, 5, 7, 9, 11)

    fun processPcm16(inputBytes: ByteArray, vibratoDepth: Float = 0.012f): ByteArray {
        val sampleCount = inputBytes.size / 2
        if (sampleCount < 512) return inputBytes

        val samples = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = inputBytes[i * 2].toInt() and 0xFF
            val hi = inputBytes[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            samples[i] = s / 32768f
        }

        val frameSize = 512
        val hopSize = 256
        val output = FloatArray(sampleCount)
        val window = FloatArray(frameSize) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (frameSize - 1)))).toFloat()
        }

        var pos = 0
        var phaseTime = 0.0
        while (pos + frameSize <= sampleCount) {
            val pitchHz = estimatePitchHz(samples, pos, frameSize)
            val ratio = if (pitchHz in 80f..650f) {
                val targetHz = quantizeToScale(pitchHz)
                val vibrato = 1.0f + vibratoDepth * sin(2.0 * PI * 5.5 * phaseTime).toFloat()
                ((targetHz * vibrato) / pitchHz).coerceIn(0.85f, 1.18f)
            } else {
                1.0f
            }

            // Resample frame with Hann window overlap-add
            for (i in 0 until frameSize) {
                val srcIdx = i * ratio
                val idx0 = srcIdx.toInt().coerceIn(0, frameSize - 2)
                val frac = srcIdx - idx0
                val s0 = samples[pos + idx0]
                val s1 = samples[pos + idx0 + 1]
                val interp = s0 + (s1 - s0) * frac
                output[pos + i] += interp * window[i]
            }

            pos += hopSize
            phaseTime += hopSize.toDouble() / SAMPLE_RATE
        }

        // Subtle warm vocal echo (delay ~90ms, 18% mix)
        val delaySamples = (SAMPLE_RATE * 0.09).toInt()
        val finalOut = ByteArray(inputBytes.size)
        for (i in 0 until sampleCount) {
            var v = output[i]
            if (i >= delaySamples) {
                v += output[i - delaySamples] * 0.18f
            }
            val clamped = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
            finalOut[i * 2] = (clamped and 0xFF).toByte()
            finalOut[i * 2 + 1] = ((clamped shr 8) and 0xFF).toByte()
        }
        return finalOut
    }

    private fun estimatePitchHz(samples: FloatArray, offset: Int, len: Int): Float {
        val minLag = SAMPLE_RATE / 600 // ~40 samples
        val maxLag = SAMPLE_RATE / 85  // ~282 samples
        var bestLag = -1
        var bestCorr = 0f
        var energy = 0f
        for (i in 0 until len) {
            energy += samples[offset + i] * samples[offset + i]
        }
        if (energy < 0.005f) return 0f

        for (lag in minLag..minOf(maxLag, len / 2)) {
            var corr = 0f
            for (i in 0 until len - lag) {
                corr += samples[offset + i] * samples[offset + i + lag]
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
        }
        return if (bestLag > 0 && bestCorr > energy * 0.35f) {
            SAMPLE_RATE.toFloat() / bestLag.toFloat()
        } else {
            0f
        }
    }

    private fun quantizeToScale(hz: Float): Float {
        val midi = 69.0 + 12.0 * (ln(hz / 440.0) / ln(2.0))
        val rounded = midi.roundToInt()
        val octave = rounded / 12
        val noteInOctave = ((rounded % 12) + 12) % 12
        var closest = MAJOR_SCALE_SEMITONES[0]
        var minDist = 99
        for (s in MAJOR_SCALE_SEMITONES) {
            val d = kotlin.math.abs(noteInOctave - s)
            if (d < minDist) {
                minDist = d
                closest = s
            }
        }
        val targetMidi = octave * 12 + closest
        return (440.0 * 2.0.pow((targetMidi - 69.0) / 12.0)).toFloat()
    }
}
