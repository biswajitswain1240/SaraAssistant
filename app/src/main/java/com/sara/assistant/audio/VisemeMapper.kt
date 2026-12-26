package com.sara.assistant.audio

enum class Viseme {
    SIL, PP, FF, TH, DD, KK, CH, SS, NN, RR, AA, E, I, O, U
}

data class VisemeFrame(
    val startMs: Long,
    val endMs: Long,
    val viseme: Viseme
)

data class MouthBlendWeights(
    val jawOpen: Float = 0f,
    val mouthFunnel: Float = 0f,
    val mouthPucker: Float = 0f,
    val mouthSmileLeft: Float = 0f,
    val mouthSmileRight: Float = 0f
)

class VisemeTimeline {
    private val frames = mutableListOf<VisemeFrame>()
    private val lock = Any()

    fun clear() {
        synchronized(lock) {
            frames.clear()
        }
    }

    fun appendFrames(newFrames: List<VisemeFrame>, offsetMs: Long = 0L) {
        synchronized(lock) {
            for (f in newFrames) {
                frames.add(VisemeFrame(f.startMs + offsetMs, f.endMs + offsetMs, f.viseme))
            }
        }
    }

    fun sampleAt(playbackMs: Long, blendMs: Long = 50L): MouthBlendWeights {
        val current: VisemeFrame?
        val next: VisemeFrame?
        synchronized(lock) {
            if (frames.isEmpty()) return MouthBlendWeights()
            val idx = frames.indexOfFirst { playbackMs in it.startMs..it.endMs }
            if (idx >= 0) {
                current = frames[idx]
                next = frames.getOrNull(idx + 1)
            } else {
                val last = frames.lastOrNull()
                if (last != null && playbackMs > last.endMs) {
                    return MouthBlendWeights()
                }
                current = frames.firstOrNull { it.startMs >= playbackMs }
                next = null
            }
        }
        if (current == null) return MouthBlendWeights()
        val wCurr = VisemeMapper.weightsFor(current.viseme)
        if (next != null && current.endMs - playbackMs in 0..blendMs) {
            val t = 1f - ((current.endMs - playbackMs).toFloat() / blendMs.toFloat()).coerceIn(0f, 1f)
            val smoothT = t * t * (3f - 2f * t) // ease-in-out
            val wNext = VisemeMapper.weightsFor(next.viseme)
            return MouthBlendWeights(
                jawOpen = lerp(wCurr.jawOpen, wNext.jawOpen, smoothT),
                mouthFunnel = lerp(wCurr.mouthFunnel, wNext.mouthFunnel, smoothT),
                mouthPucker = lerp(wCurr.mouthPucker, wNext.mouthPucker, smoothT),
                mouthSmileLeft = lerp(wCurr.mouthSmileLeft, wNext.mouthSmileLeft, smoothT),
                mouthSmileRight = lerp(wCurr.mouthSmileRight, wNext.mouthSmileRight, smoothT)
            )
        }
        return wCurr
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}

object VisemeMapper {

    fun mapCharToViseme(ch: Char): Viseme {
        return when (ch.lowercaseChar()) {
            ' ', '.', ',', '!', '?', '-', '\n' -> Viseme.SIL
            'p', 'b', 'm' -> Viseme.PP
            'f', 'v' -> Viseme.FF
            'd', 't' -> Viseme.DD
            'k', 'g', 'q', 'c' -> Viseme.KK
            'j' -> Viseme.CH
            's', 'z', 'x' -> Viseme.SS
            'n', 'l' -> Viseme.NN
            'r' -> Viseme.RR
            'a', 'h' -> Viseme.AA
            'e' -> Viseme.E
            'i', 'y' -> Viseme.I
            'o' -> Viseme.O
            'u', 'w' -> Viseme.U
            else -> Viseme.AA
        }
    }

    fun buildTimelineFromAlignment(
        characters: List<String>,
        startTimesSec: List<Double>,
        endTimesSec: List<Double>
    ): List<VisemeFrame> {
        val count = minOf(characters.size, startTimesSec.size, endTimesSec.size)
        val result = ArrayList<VisemeFrame>(count)
        for (i in 0 until count) {
            val ch = characters[i].firstOrNull() ?: ' '
            val startMs = (startTimesSec[i] * 1000.0).toLong()
            val endMs = (endTimesSec[i] * 1000.0).toLong().coerceAtLeast(startMs + 20L)
            result.add(VisemeFrame(startMs, endMs, mapCharToViseme(ch)))
        }
        return result
    }

    fun weightsFor(viseme: Viseme): MouthBlendWeights {
        return when (viseme) {
            Viseme.SIL -> MouthBlendWeights(0f, 0f, 0f, 0.05f, 0.05f)
            Viseme.PP -> MouthBlendWeights(0.02f, 0.0f, 0.25f, 0f, 0f)
            Viseme.FF -> MouthBlendWeights(0.12f, 0.15f, 0.10f, 0.05f, 0.05f)
            Viseme.TH -> MouthBlendWeights(0.22f, 0.05f, 0.05f, 0.10f, 0.10f)
            Viseme.DD -> MouthBlendWeights(0.28f, 0.0f, 0.0f, 0.12f, 0.12f)
            Viseme.KK -> MouthBlendWeights(0.35f, 0.10f, 0.0f, 0.08f, 0.08f)
            Viseme.CH -> MouthBlendWeights(0.25f, 0.45f, 0.15f, 0.15f, 0.15f)
            Viseme.SS -> MouthBlendWeights(0.15f, 0.10f, 0.0f, 0.28f, 0.28f)
            Viseme.NN -> MouthBlendWeights(0.24f, 0.0f, 0.0f, 0.10f, 0.10f)
            Viseme.RR -> MouthBlendWeights(0.30f, 0.35f, 0.30f, 0f, 0f)
            Viseme.AA -> MouthBlendWeights(0.75f, 0.10f, 0.0f, 0.15f, 0.15f)
            Viseme.E -> MouthBlendWeights(0.45f, 0.0f, 0.0f, 0.42f, 0.42f)
            Viseme.I -> MouthBlendWeights(0.25f, 0.0f, 0.0f, 0.55f, 0.55f)
            Viseme.O -> MouthBlendWeights(0.55f, 0.65f, 0.35f, 0f, 0f)
            Viseme.U -> MouthBlendWeights(0.30f, 0.45f, 0.75f, 0f, 0f)
        }
    }
}
