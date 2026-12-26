package com.sara.assistant.ui.avatar

import com.sara.assistant.audio.PcmPlayer
import com.sara.assistant.audio.VisemeTimeline
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.live.AssistantState
import kotlin.math.sin

/**
 * Computes the 20 ARKit morph-target weights per frame, synced to PcmPlayer's audio clock.
 * Indices match TARGET_NAMES in assets/avatar/sara_*.glb:
 * 0: jawOpen, 1: mouthFunnel, 2: mouthPucker, 3: mouthSmileLeft, 4: mouthSmileRight,
 * 5: mouthLeft, 6: mouthRight, 7: eyeBlinkLeft, 8: eyeBlinkRight,
 * 9: eyeLookUpLeft, 10: eyeLookUpRight, 11: eyeLookDownLeft, 12: eyeLookDownRight,
 * 13: eyeLookInLeft, 14: eyeLookInRight, 15: eyeLookOutLeft, 16: eyeLookOutRight,
 * 17: browInnerUp, 18: browDownLeft, 19: browDownRight
 */
class BlendShapeController(
    private val pcmPlayer: PcmPlayer,
    private val visemeTimeline: VisemeTimeline
) {
    private val blinkController = BlinkController()
    private val emotionController = EmotionController()
    private val weights = FloatArray(20)

    fun computeWeights(nowNs: Long, state: AssistantState, emotion: EmotionTag): FloatArray {
        emotionController.setEmotion(emotion, nowNs)
        val emo = emotionController.update(nowNs)
        val eye = blinkController.update(nowNs, state)

        val mouth = if (state == AssistantState.SPEAKING && pcmPlayer.isPlaying) {
            visemeTimeline.sampleAt(pcmPlayer.currentPlaybackPositionMs())
        } else {
            visemeTimeline.sampleAt(-1L)
        }

        weights[0] = (mouth.jawOpen + emo.jawBaseline).coerceIn(0f, 1f)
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
        weights[17] = (emo.browInnerUp + if (state == AssistantState.LISTENING) 0.12f else 0f).coerceIn(0f, 1f)
        weights[18] = emo.browDownLeft
        weights[19] = emo.browDownRight
        return weights
    }

    /**
     * Returns subtle idle breathing Y-offset and head yaw/pitch micro-drift in degrees.
     */
    fun computeIdleHeadTransform(nowNs: Long, state: AssistantState): Triple<Float, Float, Float> {
        val t = nowNs / 1_000_000_000.0
        val amp = when (state) {
            AssistantState.LISTENING -> 0.4f
            AssistantState.SPEAKING -> 1.2f
            else -> 1.0f
        }
        val breathY = (sin(t * 1.4) * 0.004 * amp).toFloat()
        val yawDeg = (sin(t * 0.45) * 2.2 * amp + sin(t * 1.1) * 0.6 * amp).toFloat()
        val pitchDeg = (sin(t * 0.65) * 1.2 * amp).toFloat()
        return Triple(breathY, yawDeg, pitchDeg)
    }
}
