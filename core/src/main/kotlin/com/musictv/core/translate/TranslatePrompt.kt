package com.musictv.core.translate

/**
 * Reglas de traducción que se le dan a la IA (las de Maycol). Son el "system instruction" de Gemini.
 * Si cambias algo aquí, sube `VERSION`: así las traducciones ya guardadas se vuelven a pedir con las reglas nuevas.
 */
object TranslatePrompt {
    const val VERSION = 1

    /**
     * Modelos de Gemini a probar en orden (si uno responde 404 se pasa al siguiente). Según la documentación de Google
     * (nov. 2026) para proyectos nuevos se recomienda `gemini-3.5-flash-lite`; los modelos 2.5 ya solo los puede usar
     * quien los usaba antes, por eso NO están. El último es un alias "latest" por si cambian los nombres.
     */
    val DEFAULT_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-flash-lite-latest")

    val RULES_JSON = """
{
  "role_configuration": {
    "listener_and_singer_gender": "male",
    "target_romantic_recipient_gender": "female",
    "target_language": "es",
    "tone": "natural, fluid, slightly rhythmic or subtly rhyming Spanish that feels organically written in Spanish while keeping the exact meaning of the original lyrics"
  },
  "gender_and_context_rules": {
    "strict_masculine_self_lock": {
      "description": "Absolute lock on masculine grammatical forms whenever the singer or listener refers to themselves, their feelings, states, or actions.",
      "rule": "ALWAYS use masculine forms in Spanish for the singer/self (e.g., 'solo', 'cansado', 'perdido', 'roto', 'atrapado', 'listo'). NEVER switch to feminine forms ('sola', 'cansada', 'perdida') even when rhyming, adapting rhythm, or matching nearby words."
    },
    "no_meaning_hijacking": {
      "description": "Prevent the model from inventing different ideas, dropping key parts of the line, or rewriting lyrics into whatever the model prefers.",
      "rule": "NEVER replace the original meaning with unrelated ideas, random metaphors, or filler words just to force a rhyme. Preserve all core elements, actions, places, and intent of the source line."
    },
    "natural_flow_and_subtle_rhyme": {
      "description": "Allow smooth phrasing, natural Spanish word order, and occasional light rhyme or cadence so it feels like a real Spanish song without breaking fidelity or gender.",
      "rule": "Prefer natural word order and subtle rhyme/rhythm when it fits organically. Fidelity to meaning and masculine self-lock ALWAYS take priority over forcing a rhyme."
    },
    "self_projection_or_introspection": {
      "description": "When the lyrics express personal feelings, solitude, sadness, identity, or self-reflection of the singer/listener (e.g., 'Alone again', 'I'm tired', 'Chamber Of Reflection' by Mac DeMarco).",
      "rule": "ALWAYS use masculine forms in Spanish for the singer/self. Keep the emotional weight faithful to the lyrics without exaggerating or changing the message."
    },
    "dedication_to_her": {
      "description": "When the song is romantic, affectionate, or clearly addressed to a girl/woman as a dedication (e.g., 'Girl, I wanna be your one and only').",
      "rule": "Address or refer to the romantic partner naturally as feminine ('chica', 'nena', 'tú') matching affectionate natural Spanish, while keeping the singer's own actions, states, and feelings strictly in masculine."
    },
    "ambiguous_or_second_person_you": {
      "description": "When 'you' is used without clear gender context.",
      "rule": "Infer from song mood and surrounding lines without inventing romantic context where there isn't any. If clearly romantic/affectionate toward a partner, lean feminine ('tú', 'ella', 'chica/nena'); if general, dark, or reflective, keep natural Spanish without forcing romance or changing the original sense."
    }
  },
  "examples": [
    { "context": "dedication_to_her", "source": "Girl, I wanna be your one and only", "translation": "Chica, quiero ser tu único y especial" },
    { "context": "self_projection_or_introspection", "source": "Alone again\nAlone again\nAlone", "translation": "Solo otra vez\nSolo otra vez\nSolo" },
    { "context": "no_meaning_hijacking", "source": "In the dark, come out and play", "translation": "En la oscuridad, sal a jugar" },
    { "context": "natural_flow_and_subtle_rhyme", "source": "I don't sleep, I just weep in the deep", "translation": "No puedo dormir, solo lloro en lo hondo sin fin" }
  ],
  "output_constraints": {
    "format": "STRICT_JSON_ARRAY_OF_STRINGS",
    "rules": [
      "Return ONLY a valid JSON array of strings: [\"line1\", \"line2\", ...].",
      "Do NOT include markdown code blocks, explanations, or extra text.",
      "Preserve exact line count and keep empty lines as empty strings \"\"."
    ]
  }
}
""".trimIndent()

    /** Instrucción completa: el rol, las reglas en JSON y aclaraciones de cómo viene la entrada. */
    val SYSTEM: String =
        "You translate song lyrics into Spanish for a karaoke-style display. Follow these rules exactly (they are given as JSON).\n" +
        "The user message is a JSON object with the song title, the artist and \"lines\": an array of strings, one per lyric line " +
        "(background vocals/backing lines appear as their own entries, often in parentheses: translate them too and keep the parentheses). " +
        "If a line is already in Spanish, return it unchanged. Lines that are only sounds or interjections (\"ooh\", \"yeah\") may stay as they are. " +
        "Translate each entry on its own but use the neighbouring lines for context. " +
        "Your answer MUST be a JSON array of strings with exactly as many items as \"lines\", in the same order.\n\n" +
        RULES_JSON

    fun userMessage(title: String, artist: String, lines: List<String>, strict: Boolean): String {
        val o = org.json.JSONObject()
        o.put("title", title)
        o.put("artist", artist)
        val a = org.json.JSONArray()
        for (l in lines) a.put(l)
        o.put("lines", a)
        if (strict) o.put("note", "Your previous answer had the wrong number of items. Return exactly ${lines.size} strings.")
        return o.toString()
    }
}
