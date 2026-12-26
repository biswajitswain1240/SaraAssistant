package com.sara.assistant.data

enum class EmotionTag {
    NEUTRAL,
    HAPPY,
    SURPRISED,
    THINKING,
    CONCERNED,
    ENCOURAGING,
    LAUGHING,
    CARING,
    PLAYFUL_ANGRY;

    companion object {
        fun fromString(raw: String?): EmotionTag {
            return when (raw?.trim()?.lowercase()) {
                "happy" -> HAPPY
                "surprised" -> SURPRISED
                "thinking" -> THINKING
                "concerned" -> CONCERNED
                "encouraging" -> ENCOURAGING
                "laughing" -> LAUGHING
                "caring" -> CARING
                "playful_angry", "angry", "nakhre" -> PLAYFUL_ANGRY
                else -> NEUTRAL
            }
        }
    }
}

data class PersonaConfig(
    val id: String,
    val label: String,
    val glbOverrideOrNull: String?,
    val voiceIdOverrideOrNull: String?,
    val toneInstruction: String,
    val defaultExpression: EmotionTag
)

object PersonaManager {
    val DEFAULT = PersonaConfig(
        id = "default",
        label = "Sara",
        glbOverrideOrNull = null,
        voiceIdOverrideOrNull = null,
        toneInstruction = "Warm, quick, affectionate, playful girlfriend-like tone with cute nakhre and genuine care.",
        defaultExpression = EmotionTag.HAPPY
    )

    val FOCUSED = PersonaConfig(
        id = "focused",
        label = "Focused",
        glbOverrideOrNull = null,
        voiceIdOverrideOrNull = null,
        toneInstruction = "Stay calm, precise, fewer words, confirm each risky step clearly.",
        defaultExpression = EmotionTag.NEUTRAL
    )

    val PLAYFUL = PersonaConfig(
        id = "playful",
        label = "Playful",
        glbOverrideOrNull = null,
        voiceIdOverrideOrNull = null,
        toneInstruction = "Energetic, more exclamatory, light teasing and banter allowed (still one or two short sentences).",
        defaultExpression = EmotionTag.LAUGHING
    )

    val THINKER = PersonaConfig(
        id = "thinker",
        label = "Thinker",
        glbOverrideOrNull = null,
        voiceIdOverrideOrNull = null,
        toneInstruction = "Measured, slightly more explanatory but still short; a brief 'let me think' filler allowed before answering.",
        defaultExpression = EmotionTag.THINKING
    )

    private var activePersona: PersonaConfig = DEFAULT

    fun current(): PersonaConfig = activePersona

    fun switchTo(persona: PersonaConfig) {
        activePersona = persona
    }

    fun resetToDefault() {
        activePersona = DEFAULT
    }
}
