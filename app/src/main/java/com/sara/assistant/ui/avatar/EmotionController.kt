package com.sara.assistant.ui.avatar

import com.sara.assistant.data.EmotionTag

data class EmotionBaseline(
    val smileLeft: Float = 0f,
    val smileRight: Float = 0f,
    val browInnerUp: Float = 0f,
    val browDownLeft: Float = 0f,
    val browDownRight: Float = 0f,
    val jawBaseline: Float = 0f
)

class EmotionController {
    private var current = EmotionBaseline()
    private var start = EmotionBaseline()
    private var target = EmotionBaseline()
    private var transitionStartNs = 0L
    private var activeTag = EmotionTag.NEUTRAL
    private val transitionDurationNs = 350_000_000L // ~350ms ease-in-out

    fun setEmotion(tag: EmotionTag, nowNs: Long) {
        if (tag == activeTag) return
        activeTag = tag
        start = current
        target = presetFor(tag)
        transitionStartNs = nowNs
    }

    fun update(nowNs: Long): EmotionBaseline {
        if (transitionStartNs == 0L) return current
        val rawT = ((nowNs - transitionStartNs).toFloat() / transitionDurationNs.toFloat()).coerceIn(0f, 1f)
        val t = rawT * rawT * (3f - 2f * rawT) // smoothstep ease-in-out
        current = EmotionBaseline(
            smileLeft = lerp(start.smileLeft, target.smileLeft, t),
            smileRight = lerp(start.smileRight, target.smileRight, t),
            browInnerUp = lerp(start.browInnerUp, target.browInnerUp, t),
            browDownLeft = lerp(start.browDownLeft, target.browDownLeft, t),
            browDownRight = lerp(start.browDownRight, target.browDownRight, t),
            jawBaseline = lerp(start.jawBaseline, target.jawBaseline, t)
        )
        return current
    }

    private fun presetFor(tag: EmotionTag): EmotionBaseline {
        return when (tag) {
            EmotionTag.NEUTRAL -> EmotionBaseline(smileLeft = 0.08f, smileRight = 0.08f)
            EmotionTag.HAPPY -> EmotionBaseline(smileLeft = 0.45f, smileRight = 0.45f, browInnerUp = 0.15f)
            EmotionTag.SURPRISED -> EmotionBaseline(browInnerUp = 0.65f, jawBaseline = 0.15f)
            EmotionTag.THINKING -> EmotionBaseline(browInnerUp = 0.25f, browDownRight = 0.18f)
            EmotionTag.CONCERNED -> EmotionBaseline(browInnerUp = 0.35f, browDownLeft = 0.25f, browDownRight = 0.25f)
            EmotionTag.ENCOURAGING -> EmotionBaseline(smileLeft = 0.35f, smileRight = 0.35f, browInnerUp = 0.25f)
            EmotionTag.LAUGHING -> EmotionBaseline(smileLeft = 0.75f, smileRight = 0.75f, jawBaseline = 0.12f, browInnerUp = 0.20f)
            EmotionTag.CARING -> EmotionBaseline(smileLeft = 0.30f, smileRight = 0.30f, browInnerUp = 0.22f)
            EmotionTag.PLAYFUL_ANGRY -> EmotionBaseline(browDownLeft = 0.55f, browDownRight = 0.55f, smileLeft = 0.10f)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
