package dev.silver.burble

import org.json.JSONArray
import org.json.JSONObject

/** A user-configurable AI post-processing prompt for dictated text. */
data class AiPrompt(
    val id: String,
    val name: String,
    val instruction: String,
    val pinned: Boolean = true,
)

object AiPrompts {
    fun defaults(): List<AiPrompt> = listOf(
        AiPrompt(
            id = "polish",
            name = "✨ Polish",
            instruction = "Fix grammar, spelling, and punctuation. Remove filler words (um, uh, like) while keeping the original language, tone, and meaning. Return only the improved text.",
            pinned = true,
        ),
        AiPrompt(
            id = "shorten",
            name = "✂️ Shorten",
            instruction = "Make this text concise and direct while preserving all key information and the original language. Return only the shortened text.",
            pinned = true,
        ),
        AiPrompt(
            id = "formal",
            name = "💼 Formal",
            instruction = "Rewrite this in a clear, polite, professional tone in the same language. Return only the rewritten text.",
            pinned = true,
        ),
        AiPrompt(
            id = "translate_en",
            name = "🇬🇧 EN",
            instruction = "Translate this text into natural, idiomatic English. Return only the translation.",
            pinned = true,
        ),
        AiPrompt(
            id = "translate_ru",
            name = "🇷🇺 RU",
            instruction = "Translate this text into natural Russian. Return only the translation.",
            pinned = true,
        ),
    )

    fun parse(raw: String): List<AiPrompt> {
        if (raw.isBlank()) return defaults()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val instruction = obj.optString("instruction").takeIf { it.isNotBlank() } ?: continue
                    add(AiPrompt(id, name, instruction, obj.optBoolean("pinned", true)))
                }
            }.ifEmpty { defaults() }
        }.getOrElse { defaults() }
    }

    fun format(prompts: List<AiPrompt>): String {
        val arr = JSONArray()
        prompts.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("instruction", p.instruction)
                put("pinned", p.pinned)
            })
        }
        return arr.toString()
    }
}
