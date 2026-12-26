package com.sara.assistant.ui.avatar

import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.live.AssistantState
import kotlin.math.sin

/**
 * Computes the 20 ARKit morph-target weights per frame, synced to PcmPlayer's audio clock
 * or active speaking pulse, plus expressive talk-time head/brow reactions.
 */
class BlendShapeController(
    private val pcmPlayer: PcmPlayer,
    private val visemeTimeline: VisemeTimeline
) {
    private val blinkController = BlinkController()
    private val emotionController = EmotionController()
    private val weights = FloatArray(20)

    @Volatile
    var fallbackSpeakingStartMs: Long = 0L

    fun computeWeights(nowNs: Long, state: AssistantState, emotion: EmotionTag): FloatArray {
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

        // Subtle talk-time brow micro-expression
        val tSec = nowNs / 1_000_000_000.0
        val talkBrowBoost = if (state == AssistantState.SPEAKING) {
            (0.08f + 0.08f * sin(tSec * 4.2).toFloat()).coerceAtLeast(0f)
        } else 0f

        weights[0] = (mouth.jawOpen * 1.15f + emo.jawBaseline).coerceIn(0f, 1f)
        weights[1] = mouth.mouthFunnel
        weights[2] = mouth.mouthPucker
        weights[3] = (mouth.mouthSmileLeft + emo.smileLeft).coerceIn(0f, 1f)
        weights[4] = (mouth.mouthSmileRight + emo.smileRight).coerceIn(0f, 1f)
        weights[5] = 0f
        weights[6] = 0f
        weights[7] = eye.blinkLeft
        weights[8] = eye.blinkRight
        weights[9] = eye.lookUp
        weights[10] = eye.lookUp
        weights[11] = eye.lookDown
        weights[12] = eye.lookDown
        weights[13] = eye.lookIn
        weights[14] = eye.lookIn
        weights[15] = eye.lookOut
        weights[16] = eye.lookOut
        weights[17] = (emo.browInnerUp + talkBrowBoost + if (state == AssistantState.LISTENING) 0.14f else 0f).coerceIn(0f, 1f)
        weights[18] = emo.browDownLeft
        weights[19] = emo.browDownRight
        return weights
    }

    /**
     * Expressive idle breathing + talk-time head nod/tilt reactions.
     */
    fun computeIdleHeadTransform(nowNs: Long, state: AssistantState, emotion: EmotionTag): Triple<Float, Float, Float> {
        val t = nowNs / 1_000_000_000.0
        val amp = when (state) {
            AssistantState.LISTENING -> 0.55f
            AssistantState.SPEAKING -> 1.85f
            AssistantState.THINKING -> 1.25f
            else -> 1.0f
        }
        val breathY = (sin(t * 1.5) * 0.004 * amp).toFloat()
        val emotionTilt = when (emotion) {
            EmotionTag.PLAYFUL_ANGRY -> -4.5f
            EmotionTag.THINKING -> 5.0f
            EmotionTag.CARING -> 3.5f
            else -> 0f
        }
        val yawDeg = (sin(t * 0.55) * 2.5 * amp + sin(t * 1.8) * (if (state == AssistantState.SPEAKING) 2.2 else 0.5)).toFloat() + emotionTilt
        val pitchDeg = (sin(t * 0.75) * 1.4 * amp + if (state == AssistantState.SPEAKING) sin(t * 3.6) * 2.4 else 0.0).toFloat()
        return Triple(breathY, yawDeg, pitchDeg)
    }
}
