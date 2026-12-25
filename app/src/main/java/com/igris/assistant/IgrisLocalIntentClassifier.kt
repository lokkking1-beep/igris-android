package com.igris.assistant

import java.util.Locale

object IgrisLocalIntentClassifier {

    fun classify(raw: String): String {
        val q = raw.lowercase(Locale.ROOT).trim()
        if (q.isEmpty()) return "CHAT"

        val scores = mutableMapOf(
            "REFLEX" to 0,
            "WEATHER" to 0,
            "RESEARCH" to 0,
            "CHESS" to 0,
            "UI_TASK" to 0
        )

        val rules = mapOf(
            "REFLEX" to listOf("battery", "torch", "flashlight", "volume", "awaaz", "mute", "wifi", "bluetooth", "time", "samay", "date", "open ", "kholo", "uber", "rapido"),
            "WEATHER" to listOf("weather", "mausam", "barish", "rain", "temperature", "garmi", "thand", "forecast"),
            "RESEARCH" to listOf("news", "wiki", "wikipedia", "search", "kya hai", "kaun hai", "who is", "what is", "history", "explain"),
            "CHESS" to listOf("chess", "checkmate", "opening", "e4", "d4", "knight", "bishop", "queen", "gambit", "chal"),
            "UI_TASK" to listOf("tap ", "click ", "scroll", "type ", "screen", "button", "press ")
        )

        for ((intent, kws) in rules) {
            for (kw in kws) {
                val matched = if (kw.any { it.code > 127 }) {
                    q.contains(kw)
                } else {
                    Regex("\\b" + Regex.escape(kw.trim()) + "\\b").containsMatchIn(q)
                }
                if (matched) scores[intent] = (scores[intent] ?: 0) + 1
            }
        }

        val best = scores.maxByOrNull { it.value } ?: return "CHAT"
        return if (best.value > 0) best.key else "CHAT"
    }
}
