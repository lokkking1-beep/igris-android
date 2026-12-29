package com.igris.assistant

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Shared male Android TTS voice selector for WakeOrbActivity, MainActivity, and IgrisCallAnnouncer.
 * Prefers installed/offline known male Google/Android voices across en-IN / hi-IN / en-GB / en-US,
 * strictly excluding female voices whenever any male candidate exists.
 */
object IgrisTtsHelper {
    const val DEEP_MALE_PITCH = 0.82f
    const val NATURAL_RATE = 0.98f

    private val SUPPORTED_LOCALES = listOf(
        "en-in", "hi-in", "en-gb", "en-us"
    )

    private val KNOWN_MALE_IDS = listOf(
        "en-in-x-ene",
        "en-in-x-end",
        "en-in-x-enc",
        "hi-in-x-hid",
        "hi-in-x-hie",
        "hi-in-x-hif",
        "en-gb-x-gbd",
        "en-gb-x-gbb",
        "en-us-x-tpd",
        "en-us-x-iom",
        "en-us-x-iol"
    )

    private val KNOWN_FEMALE_IDS = listOf(
        "enc-female",
        "en-in-x-ena",
        "en-in-x-ahp",
        "en-in-x-cxx",
        "hi-in-x-hia",
        "hi-in-x-cfn",
        "en-gb-x-gba",
        "en-gb-x-gbc"
    )

    private val WORD_ENA_RE = Regex("(?<![a-z])ena(?![a-z])", RegexOption.IGNORE_CASE)

    data class VoiceSpec(
        val name: String,
        val lang: String,
        val country: String,
        val features: Set<String>,
        val isNetworkRequired: Boolean,
        val quality: Int
    )

    fun isFemaleVoice(name: String, features: Set<String> = emptySet()): Boolean {
        val n = name.lowercase(Locale.ROOT)
        val f = features.joinToString(" ").lowercase(Locale.ROOT)
        if (n.contains("#female") || n.contains("female") || f.contains("female")) return true
        if (KNOWN_FEMALE_IDS.any { n.contains(it) }) return true
        if (WORD_ENA_RE.containsMatchIn(n)) return true
        return false
    }

    fun isMaleVoice(name: String, features: Set<String> = emptySet()): Boolean {
        if (isFemaleVoice(name, features)) return false
        val n = name.lowercase(Locale.ROOT)
        val f = features.joinToString(" ").lowercase(Locale.ROOT)
        if (n.contains("#male") || Regex("(?<![a-z])male(?![a-z])").containsMatchIn(n) ||
            Regex("(?<![a-z])male(?![a-z])").containsMatchIn(f)
        ) {
            return true
        }
        return KNOWN_MALE_IDS.any { n.contains(it) }
    }

    fun pickBestMaleCandidate(
        voices: List<VoiceSpec>,
        preferredLocale: Locale = Locale("en", "IN")
    ): VoiceSpec? {
        val prefTag = "${preferredLocale.language.lowercase(Locale.ROOT)}-${preferredLocale.country.lowercase(Locale.ROOT)}"
        val prefLang = preferredLocale.language.lowercase(Locale.ROOT)

        val installed = voices.filter { v ->
            !v.features.any { it.equals("notInstalled", ignoreCase = true) }
        }
        if (installed.isEmpty()) return null

        val inSupported = installed.filter { v ->
            val tag = "${v.lang.lowercase(Locale.ROOT)}-${v.country.lowercase(Locale.ROOT)}"
            tag in SUPPORTED_LOCALES || v.lang.lowercase(Locale.ROOT) in setOf("en", "hi")
        }
        val pool0 = if (inSupported.isNotEmpty()) inSupported else installed

        // Strictly prefer explicit male voices first; if none, exclude female voices before final fallback.
        val explicitMales = pool0.filter { isMaleVoice(it.name, it.features) }
        val nonFemales = pool0.filter { !isFemaleVoice(it.name, it.features) }
        val pool = when {
            explicitMales.isNotEmpty() -> explicitMales
            nonFemales.isNotEmpty() -> nonFemales
            else -> pool0
        }

        return pool.sortedByDescending { v ->
            var score = v.quality
            val n = v.name.lowercase(Locale.ROOT)
            val tag = "${v.lang.lowercase(Locale.ROOT)}-${v.country.lowercase(Locale.ROOT)}"
            if (isMaleVoice(v.name, v.features)) score += 3000
            if (isFemaleVoice(v.name, v.features)) score -= 5000
            // Locale preference: caller's exact locale > en-IN > hi-IN > en-GB > en-US
            score += when (tag) {
                prefTag -> 600
                "en-in" -> 500
                "hi-in" -> 420
                "en-gb" -> 340
                "en-us" -> 260
                else -> if (v.lang.lowercase(Locale.ROOT) == prefLang) 200 else 0
            }
            if (!v.isNetworkRequired) score += 350
            if (n.contains("neural") || n.contains("wavenet") || n.contains("natural")) score += 260
            if (n.contains("legacy")) score -= 250
            score
        }.firstOrNull()
    }

    fun selectBestMaleVoice(
        tts: TextToSpeech,
        preferredLocale: Locale = Locale("en", "IN")
    ): Voice? {
        return try {
            val all = tts.voices?.toList().orEmpty()
            if (all.isEmpty()) {
                tts.language = preferredLocale
                return null
            }
            val specs = all.map { v ->
                VoiceSpec(
                    name = v.name.orEmpty(),
                    lang = v.locale?.language.orEmpty(),
                    country = v.locale?.country.orEmpty(),
                    features = v.features?.toSet().orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    quality = v.quality
                )
            }
            val bestSpec = pickBestMaleCandidate(specs, preferredLocale) ?: run {
                tts.language = preferredLocale
                return null
            }
            val picked = all.firstOrNull { it.name == bestSpec.name }
            if (picked != null) {
                tts.voice = picked
                picked
            } else {
                tts.language = preferredLocale
                null
            }
        } catch (_: Exception) {
            try { tts.language = preferredLocale } catch (_: Exception) {}
            null
        }
    }

    fun applyDeepMaleProfile(
        tts: TextToSpeech,
        preferredLocale: Locale = Locale("en", "IN"),
        pitch: Float = DEEP_MALE_PITCH,
        rate: Float = NATURAL_RATE
    ): Voice? {
        val picked = selectBestMaleVoice(tts, preferredLocale)
        try {
            tts.setPitch(pitch.coerceIn(0.75f, 1.02f))
            tts.setSpeechRate(rate.coerceIn(0.84f, 1.06f))
        } catch (_: Exception) {}
        return picked
    }
}
