package com.sara.assistant.ui.avatar

import com.sara.assistant.live.AssistantState
import kotlin.random.Random

data class EyeState(
    val blinkLeft: Float = 0f,
    val blinkRight: Float = 0f,
    val lookUp: Float = 0f,
    val lookDown: Float = 0f,
    val lookIn: Float = 0f,
    val lookOut: Float = 0f
)

class BlinkController {
    private var nextBlinkAtNs = 0L
    private var blinkStartNs = 0L
    private var blinkDurationNs = 135_000_000L
    private var isBlinking = false
    private var pendingDoubleBlink = false

    private var nextSaccadeAtNs = 0L
    private var targetLookX = 0f
    private var targetLookY = 0f
    private var currentLookX = 0f
    private var currentLookY = 0f

    fun update(nowNs: Long, state: AssistantState): EyeState {
        if (nextBlinkAtNs == 0L) {
            scheduleNextBlink(nowNs, state)
            nextSaccadeAtNs = nowNs + Random.nextLong(2_500_000_000L, 4_500_000_000L)
        }

        // Blinking state machine
        var blinkWeight = 0f
        if (!isBlinking && nowNs >= nextBlinkAtNs) {
            isBlinking = true
            blinkStartNs = nowNs
            blinkDurationNs = Random.nextLong(120_000_000L, 151_000_000L)
        }

        if (isBlinking) {
            val elapsed = (nowNs - blinkStartNs).toFloat() / blinkDurationNs.toFloat()
            if (elapsed >= 1f) {
                isBlinking = false
                blinkWeight = 0f
                if (pendingDoubleBlink) {
                    pendingDoubleBlink = false
                    nextBlinkAtNs = nowNs + 200_000_000L // ~200ms later
                } else {
                    pendingDoubleBlink = Random.nextFloat() < 0.10f
                    scheduleNextBlink(nowNs, state)
                }
            } else {
                // Ease-in close (40%) -> hold (10%) -> ease-out open (50%)
                blinkWeight = when {
                    elapsed < 0.40f -> {
                        val t = elapsed / 0.40f
                        t * t
                    }
                    elapsed < 0.50f -> 1.0f
                    else -> {
                        val t = (elapsed - 0.50f) / 0.50f
                        1.0f - (1.0f - (1.0f - t) * (1.0f - t))
                    }
                }
            }
        }

        // Saccade-style eye glances
        if (nowNs >= nextSaccadeAtNs) {
            val range = when (state) {
                AssistantState.LISTENING -> 0.08f
                AssistantState.THINKING -> 0.45f
                else -> 0.22f
            }
            targetLookX = (Random.nextFloat() * 2f - 1f) * range
            targetLookY = (Random.nextFloat() * 2f - 1f) * range
            val interval = if (state == AssistantState.THINKING) {
                Random.nextLong(1_200_000_000L, 2_500_000_000L)
            } else {
                Random.nextLong(3_000_000_000L, 5_000_000_000L)
            }
            nextSaccadeAtNs = nowNs + interval
        }

        currentLookX += (targetLookX - currentLookX) * 0.12f
        currentLookY += (targetLookY - currentLookY) * 0.12f

        return EyeState(
            blinkLeft = blinkWeight,
            blinkRight = blinkWeight,
            lookUp = (-currentLookY).coerceAtLeast(0f),
            lookDown = currentLookY.coerceAtLeast(0f),
            lookIn = currentLookX.coerceAtLeast(0f),
            lookOut = (-currentLookX).coerceAtLeast(0f)
        )
    }

    private fun scheduleNextBlink(nowNs: Long, state: AssistantState) {
        val minSec = if (state == AssistantState.THINKING) 1.6 else 2.0
        val maxSec = if (state == AssistantState.THINKING) 3.4 else 6.0
        val delaySec = Random.nextDouble(minSec, maxSec)
        nextBlinkAtNs = nowNs + (delaySec * 1_000_000_000.0).toLong()
    }
}
