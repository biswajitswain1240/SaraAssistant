package com.sara.assistant.ui.avatar

import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.live.AssistantState
import kotlin.math.sin

/**
 * Computes the 67 Oculus-Viseme + ARKit morph-target weights per frame, matching
 * assets/avatar/sara_female.glb and sara_male.glb:
 * 0..14: viseme_sil..viseme_U
 * 15: browDownLeft, 16: browDownRight, 17: browInnerUp
 * 23: eyeBlinkLeft, 24: eyeBlinkRight
 * 25..32: eyeLookDown/In/Out/Up Left/Right
 * 39: jawOpen, 46: mouthFunnel, 52: mouthPucker, 58: mouthSmileLeft, 59: mouthSmileRight
 */
class BlendShapeController(
    private val pcmPlayer: PcmPlayer,
    private val visemeTimeline: VisemeTimeline
) {
    private val blinkController = BlinkController()
    private val emotionController = EmotionController()
    private val weights = FloatArray(67)

    @Volatile
    var fallbackSpeakingStartMs: Long = 0L

    fun computeWeights(nowNs: Long, state: AssistantState, emotion: EmotionTag): FloatArray {
        weights.fill(0f)
        emotionController.setEmotion(emotion, nowNs)
        val emo = emotionController.update(nowNs)
        val eye = blinkController.update(nowNs, state)

        val mouth = when {
            state == AssistantState.SPEAKING && pcmPlayer.isPlaying -> {
                visemeTimeline.sampleAt(pcmPlayer.currentPlaybackPositionMs())
            }
            state == AssistantState.SPEAKING && fallbackSpeakingStartMs > 0L -> {
                val elapsed = System.currentTimeMillis() - fallbackSpeakingStartMs
                visemeTimeline.sampleAt(elapsed)
            }
            else -> {
                visemeTimeline.sampleAt(-1L)
            }
        }

        val tSec = nowNs / 1_000_000_000.0
        val talkBrowBoost = if (state == AssistantState.SPEAKING) {
            (0.08f + 0.08f * sin(tSec * 4.2).toFloat()).coerceAtLeast(0f)
        } else 0f

        // Brows
        weights[15] = emo.browDownLeft
        weights[16] = emo.browDownRight
        weights[17] = (emo.browInnerUp + talkBrowBoost + if (state == AssistantState.LISTENING) 0.14f else 0f).coerceIn(0f, 1f)

        // Eyes (blink & saccades)
        weights[23] = eye.blinkLeft
        weights[24] = eye.blinkRight
        weights[25] = eye.lookDown
        weights[26] = eye.lookDown
        weights[27] = eye.lookIn
        weights[28] = eye.lookIn
        weights[29] = eye.lookOut
        weights[30] = eye.lookOut
        weights[31] = eye.lookUp
        weights[32] = eye.lookUp

        // Mouth & Jaw
        weights[39] = (mouth.jawOpen * 0.85f + emo.jawBaseline).coerceIn(0f, 1f)
        weights[46] = mouth.mouthFunnel
        weights[52] = mouth.mouthPucker
        weights[58] = (mouth.mouthSmileLeft + emo.smileLeft).coerceIn(0f, 1f)
        weights[59] = (mouth.mouthSmileRight + emo.smileRight).coerceIn(0f, 1f)

        return weights
    }

    fun computeIdleHeadTransform(nowNs: Long, state: AssistantState, emotion: EmotionTag): Triple<Float, Float, Float> {
        val t = nowNs / 1_000_000_000.0
        val amp = when (state) {
            AssistantState.LISTENING -> 0.55f
            AssistantState.SPEAKING -> 1.65f
            AssistantState.THINKING -> 1.15f
            else -> 1.0f
        }
        val breathY = (sin(t * 1.5) * 0.003 * amp).toFloat()
        val emotionTilt = when (emotion) {
            EmotionTag.PLAYFUL_ANGRY -> -4.0f
            EmotionTag.THINKING -> 4.5f
            EmotionTag.CARING -> 3.0f
            else -> 0f
        }
        val yawDeg = (sin(t * 0.55) * 2.0 * amp + sin(t * 1.8) * (if (state == AssistantState.SPEAKING) 1.8 else 0.4)).toFloat() + emotionTilt
        val pitchDeg = (sin(t * 0.75) * 1.0 * amp + if (state == AssistantState.SPEAKING) sin(t * 3.6) * 1.8 else 0.0).toFloat()
        return Triple(breathY, yawDeg, pitchDeg)
    }
}
