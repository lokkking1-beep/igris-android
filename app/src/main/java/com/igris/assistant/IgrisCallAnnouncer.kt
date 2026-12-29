package com.igris.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Complete Hands-Free Call System for IGRIS:
 * 1) Silent Mode Announcer (USAGE_ALARM, natural 0.85f/0.98f, Contact -> 1s Truecaller -> Unknown last 4)
 * 2) Post-announcement 5s voice window (UtteranceProgressListener.onDone -> SpeechRecognizer, zero self-echo)
 *    PICK / IGNORE / MUTE_ONLY / BUSY_SMS with strict Spam & safety guards
 * 3) Auto-speakerphone on voice answer (OFFHOOK), Bluetooth/wired headset safe
 * 4) Live PC Call Mirror (fire-and-forget POST /phone_call)
 * 5) Smart Missed-Call Memory ("igris_missed_calls", max 20) + confirmation-safe voice callback
 * 6) Quiet Hours (default OFF, 23:00-07:00) + VIP Bypass (STARRED/nicknames/family) + Emergency Repeat Override (2x in 3m)
 */
object IgrisCallAnnouncer {
    const val PREFS_NAME = "igris_call_announcer_prefs"
    const val KEY_ENABLED = "enabled"
    const val KEY_INCLUDE_VIBRATE = "include_vibrate"
    const val KEY_VOICE_ACTIONS = "voice_actions"
    const val KEY_AUTO_SPEAKER = "auto_speaker"
    const val KEY_BUSY_SMS = "busy_sms"
    const val KEY_QUIET_HOURS = "quiet_hours"
    const val KEY_QUIET_START = "quiet_start_hour"
    const val KEY_QUIET_END = "quiet_end_hour"

    const val MISSED_PREFS = "igris_missed_calls"
    const val KEY_MISSED_LIST = "items_json"
    private const val MAX_MISSED_ITEMS = 20

    const val TRUECALLER_PKG = "com.truecaller"
    private const val BUSY_SMS_TEXT = "Abhi busy hoon, thodi der me call karta hoon."

    private const val TRUECALLER_WAIT_MS = 1000L
    private const val REPEAT_DELAY_MS = 5000L
    private const val VOICE_WINDOW_MS = 5000L
    private const val TRUECALLER_FRESH_MS = 15_000L
    private const val EMERGENCY_WINDOW_MS = 3L * 60L * 1000L
    private const val MAX_ANNOUNCEMENTS = 2
    private const val NATURAL_PITCH = IgrisTtsHelper.DEEP_MALE_PITCH
    private const val NATURAL_RATE = IgrisTtsHelper.NATURAL_RATE

    enum class CallVoiceAction { NONE, PICK, IGNORE, MUTE_ONLY, BUSY_SMS }

    data class TruecallerInfo(
        val name: String,
        val isSpam: Boolean,
        val spamLabel: String = ""
    )

    data class ContactMatch(
        val name: String,
        val isVip: Boolean
    )

    data class MissedCallEntry(
        val name: String,
        val number: String,
        val time: String,
        val reason: String // "missed" | "ignored" | "busy_sms"
    )

    private val GENERIC_LABELS = setOf(
        "incoming call", "incoming voice call", "incoming video call",
        "ringing", "truecaller", "missed call", "ongoing call",
        "call in progress", "calling", "dialing", "unknown",
        "unknown number", "private number", "caller id",
        "identifying", "searching", "video call", "voice call"
    )

    private val SPAM_KEYWORDS = listOf(
        "likely spam", "suspected spam", "spam risk", "robocall",
        "telemarketer", "fraud", "scam", "spam"
    )

    private val FAMILY_ALIASES = setOf(
        "papa", "pappa", "dad", "father", "baba", "abbu",
        "mummy", "mom", "maa", "mother", "aai", "ammi",
        "bhai", "brother", "bhaiya", "पापा", "पप्पा", "मम्मी", "माँ", "आई", "भाई", "भैया"
    )

    private val NOISE_SUFFIX_RE = Regex(
        """\s*(?:[·•|\-—]\s*)?(?:truecaller|incoming\s+(?:voice\s+|video\s+)?call|is\s+calling|ringing|missed\s+call)\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var sessionActive = false
    fun isCallSessionActive(): Boolean = sessionActive || IgrisCallReceiver.isRinging
    @Volatile private var sessionAnnounced = false
    @Volatile private var sessionAnswered = false
    @Volatile private var sessionVoiceAnswered = false
    @Volatile private var sessionLoggedReason: String? = null
    @Volatile private var sessionSilencedByQuiet = false
    @Volatile private var sessionNumber = ""
    @Volatile private var sessionDisplayName = "Unknown"
    @Volatile private var sessionIsSpam = false
    @Volatile private var sessionPhrase = ""
    @Volatile private var sessionMaxAnnounces = MAX_ANNOUNCEMENTS
    @Volatile private var announceCount = 0
    @Volatile private var mutedByVoice = false

    @Volatile private var latestTruecaller: TruecallerInfo? = null
    @Volatile private var latestTruecallerAt = 0L

    private val recentCallTimestamps = mutableMapOf<String, MutableList<Long>>()

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var pendingSpeech: String? = null
    @Volatile private var pendingUtteranceId: String? = null
    @Volatile private var pendingIsTest = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var waitRunnable: Runnable? = null
    private var repeatRunnable: Runnable? = null
    private var voiceTimeoutRunnable: Runnable? = null

    // ===== Pure Unit-Testable Helpers =====

    fun parseTruecallerNotification(title: String, text: String, subText: String = ""): TruecallerInfo? {
        val rawTitle = title.trim()
        val rawText = text.trim()
        val rawSub = subText.trim()
        val combinedLow = "$rawTitle $rawText $rawSub".lowercase(Locale.ROOT)

        val matchedSpamKeyword = SPAM_KEYWORDS.firstOrNull { combinedLow.contains(it) }
        val isSpam = matchedSpamKeyword != null

        fun cleanCandidate(s: String): String {
            var c = s.replace(NOISE_SUFFIX_RE, "").trim()
            c = c.replace(Regex("""^[·•|\-—:]+\s*|\s*[·•|\-—:]+$"""), "").trim()
            if (c.length < 2) return ""
            if (c.lowercase(Locale.ROOT) in GENERIC_LABELS) return ""
            if (Regex("""^(?:truecaller\s+)?(?:incoming|missed|ongoing)\s+call""", RegexOption.IGNORE_CASE).containsMatchIn(c)) return ""
            return c
        }

        val cTitle = cleanCandidate(rawTitle)
        val cText = cleanCandidate(rawText)
        val cSub = cleanCandidate(rawSub)

        if (isSpam) {
            val spamLabel = when {
                cText.isNotBlank() && SPAM_KEYWORDS.any { cText.lowercase(Locale.ROOT).contains(it) } -> cText
                cTitle.isNotBlank() && SPAM_KEYWORDS.any { cTitle.lowercase(Locale.ROOT).contains(it) } -> cTitle
                cSub.isNotBlank() && SPAM_KEYWORDS.any { cSub.lowercase(Locale.ROOT).contains(it) } -> cSub
                matchedSpamKeyword != null -> matchedSpamKeyword.replaceFirstChar { it.uppercaseChar() }
                else -> "Likely Spam"
            }
            val cleanName = listOf(cTitle, cText).firstOrNull { cand ->
                cand.isNotBlank() && SPAM_KEYWORDS.none { cand.lowercase(Locale.ROOT).contains(it) }
            }.orEmpty()
            return TruecallerInfo(name = cleanName, isSpam = true, spamLabel = spamLabel)
        }

        val picked = listOf(cTitle, cText, cSub).firstOrNull { it.isNotBlank() }.orEmpty()
        if (picked.isBlank()) return null
        return TruecallerInfo(name = picked, isSpam = false, spamLabel = "")
    }

    fun buildAnnouncementPhrase(
        contactName: String?,
        truecaller: TruecallerInfo?,
        phoneNumber: String?,
        isEmergencyRepeat: Boolean = false
    ): String {
        val label = when {
            !contactName.isNullOrBlank() -> contactName.trim()
            truecaller?.isSpam == true -> "spam"
            !truecaller?.name.isNullOrBlank() -> truecaller?.name?.trim().orEmpty()
            else -> {
                val digits = phoneNumber.orEmpty().filter { it.isDigit() }
                if (digits.length >= 4) "Last 4 digits ${digits.takeLast(4).toCharArray().joinToString(" ")}"
                else "unknown number"
            }
        }
        if (isEmergencyRepeat && truecaller?.isSpam != true) {
            return "Sir, urgent ho sakta hai — $label ka dubara call aa raha hai."
        }
        if (!contactName.isNullOrBlank()) {
            return "Sir, ${contactName.trim()} ka call aa raha hai."
        }
        if (truecaller != null) {
            if (truecaller.isSpam) {
                return "Sir, spam call aa raha hai — ignore bol sakte ho."
            }
            if (truecaller.name.isNotBlank()) {
                return "Sir, ${truecaller.name.trim()} ka call aa raha hai."
            }
        }
        val digits = phoneNumber.orEmpty().filter { it.isDigit() }
        if (digits.length >= 4) {
            val last4 = digits.takeLast(4).toCharArray().joinToString(" ")
            return "Sir, unknown number se call aa raha hai. Last 4 digits $last4."
        }
        return "Sir, unknown number se call aa raha hai."
    }

    fun parseCallVoiceAction(spoken: String, isSpam: Boolean): CallVoiceAction {
        val s = spoken.trim().lowercase(Locale.ROOT).replace(Regex("""[?!.,।]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (s.isBlank()) return CallVoiceAction.NONE

        // MUTE ONLY
        if (Regex("""\b(?:chup|silent|mute)\b""").containsMatchIn(s)) {
            return CallVoiceAction.MUTE_ONLY
        }
        // BUSY SMS (guarded later by toggle, !isSpam, valid number, SEND_SMS permission)
        if (Regex("""\b(?:busy|baad\s+me|bad\s+me|message\s+bhej\s+do|msg\s+bhej\s+do)\b""").containsMatchIn(s)) {
            return CallVoiceAction.BUSY_SMS
        }
        // IGNORE / REJECT
        if (Regex("""\b(?:ignore|reject|decline|cut|kaat|kat|nahi|no|band)\b""").containsMatchIn(s)) {
            return CallVoiceAction.IGNORE
        }
        // PICK (Spam Guard: ignore ambiguous "haan"/"yes"/"utha" on spam; require explicit "pick call" / "uthao call")
        if (isSpam) {
            return if (Regex("""\b(?:pick|answer|receive|uthao|utha)\s+call\b|\bcall\s+(?:pick|answer|receive|uthao|utha)\b""").containsMatchIn(s)) {
                CallVoiceAction.PICK
            } else {
                CallVoiceAction.NONE
            }
        }
        if (Regex("""\b(?:pick\s+up|pick|answer|receive|uthao|utha|haan|han|yes)\b""").containsMatchIn(s)) {
            return CallVoiceAction.PICK
        }
        return CallVoiceAction.NONE
    }

    fun shouldEnableSpeakerphone(
        speakerPrefEnabled: Boolean,
        hasBluetoothHeadset: Boolean,
        hasWiredHeadset: Boolean
    ): Boolean {
        return speakerPrefEnabled && !hasBluetoothHeadset && !hasWiredHeadset
    }

    fun isInQuietHours(hourNow: Int, startHour: Int, endHour: Int): Boolean {
        val h = ((hourNow % 24) + 24) % 24
        val st = ((startHour % 24) + 24) % 24
        val en = ((endHour % 24) + 24) % 24
        if (st == en) return false
        return if (st < en) h in st until en else (h >= st || h < en)
    }

    fun isVipContact(isStarred: Boolean, hasNicknameAlias: Boolean, name: String): Boolean {
        if (isStarred || hasNicknameAlias) return true
        val low = name.lowercase(Locale.ROOT)
        return FAMILY_ALIASES.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(low) || low.contains(it) }
    }

    fun canSendBusySms(busySmsEnabled: Boolean, isSpam: Boolean, phoneNumber: String?, hasSmsPerm: Boolean): Boolean {
        val digits = phoneNumber.orEmpty().filter { it.isDigit() }
        return busySmsEnabled && !isSpam && digits.length >= 6 && hasSmsPerm
    }

    fun normalizePhoneKey(number: String?): String {
        val d = number.orEmpty().filter { it.isDigit() }
        return if (d.length >= 10) d.takeLast(10) else d
    }

    fun recordAndCheckRepeatCaller(
        number: String?,
        nowMs: Long,
        history: MutableMap<String, MutableList<Long>>
    ): Boolean {
        val key = normalizePhoneKey(number)
        if (key.length < 4) return false
        val list = history.getOrPut(key) { mutableListOf() }
        list.removeAll { (nowMs - it) > EMERGENCY_WINDOW_MS }
        list.add(nowMs)
        return list.size >= 2
    }

    fun findLastCallbackTarget(entries: List<MissedCallEntry>): MissedCallEntry? {
        return entries.firstOrNull { entry ->
            val low = entry.name.lowercase(Locale.ROOT)
            val isSpam = SPAM_KEYWORDS.any { low.contains(it) }
            val digits = entry.number.filter { it.isDigit() }
            !isSpam && digits.length >= 6
        }
    }

    fun formatMissedCallsSummary(entries: List<MissedCallEntry>, limit: Int = 5): String {
        if (entries.isEmpty()) return "Koi missed ya ignored call saved nahi hai."
        val slice = entries.take(limit.coerceIn(1, 5))
        return slice.mapIndexed { idx, e ->
            val reasonLbl = when (e.reason) {
                "ignored" -> "ignored"
                "busy_sms" -> "busy SMS"
                else -> "missed"
            }
            val numPart = if (e.number.isNotBlank() && e.number != e.name) " (${e.number})" else ""
            "${idx + 1}. ${e.name}$numPart — $reasonLbl at ${e.time}"
        }.joinToString("\n")
    }

    // ===== Preferences =====

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)
    fun isIncludeVibrate(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_INCLUDE_VIBRATE, false)
    fun isVoiceActionsEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_VOICE_ACTIONS, true)
    fun isAutoSpeakerEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO_SPEAKER, true)
    fun isBusySmsEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BUSY_SMS, false)
    fun isQuietHoursEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_QUIET_HOURS, false)
    fun getQuietStartHour(ctx: Context): Int = prefs(ctx).getInt(KEY_QUIET_START, 23).coerceIn(0, 23)
    fun getQuietEndHour(ctx: Context): Int = prefs(ctx).getInt(KEY_QUIET_END, 7).coerceIn(0, 23)

    fun setPrefs(
        ctx: Context,
        enabled: Boolean,
        includeVibrate: Boolean,
        voiceActions: Boolean = true,
        autoSpeaker: Boolean = true,
        busySms: Boolean = false,
        quietHours: Boolean = false,
        quietStart: Int = 23,
        quietEnd: Int = 7
    ) {
        prefs(ctx).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putBoolean(KEY_INCLUDE_VIBRATE, includeVibrate)
            .putBoolean(KEY_VOICE_ACTIONS, voiceActions)
            .putBoolean(KEY_AUTO_SPEAKER, autoSpeaker)
            .putBoolean(KEY_BUSY_SMS, busySms)
            .putBoolean(KEY_QUIET_HOURS, quietHours)
            .putInt(KEY_QUIET_START, quietStart.coerceIn(0, 23))
            .putInt(KEY_QUIET_END, quietEnd.coerceIn(0, 23))
            .apply()
    }

    fun getPrefsJson(ctx: Context): String {
        val smsPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val ansPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        } else true
        return JSONObject()
            .put("enabled", isEnabled(ctx))
            .put("includeVibrate", isIncludeVibrate(ctx))
            .put("voiceActions", isVoiceActionsEnabled(ctx))
            .put("autoSpeaker", isAutoSpeakerEnabled(ctx))
            .put("busySms", isBusySmsEnabled(ctx))
            .put("quietHours", isQuietHoursEnabled(ctx))
            .put("quietStart", getQuietStartHour(ctx))
            .put("quietEnd", getQuietEndHour(ctx))
            .put("notifAccess", IgrisNotifListener.hasAccess(ctx))
            .put("hasSmsPerm", smsPerm)
            .put("hasAnswerPerm", ansPerm)
            .toString()
    }

    // ===== Missed Call Memory =====

    fun getMissedCalls(ctx: Context): List<MissedCallEntry> {
        return try {
            val raw = ctx.getSharedPreferences(MISSED_PREFS, Context.MODE_PRIVATE).getString(KEY_MISSED_LIST, "[]") ?: "[]"
            val arr = JSONArray(raw)
            val out = mutableListOf<MissedCallEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    MissedCallEntry(
                        name = o.optString("name", "Unknown"),
                        number = o.optString("number", ""),
                        time = o.optString("time", ""),
                        reason = o.optString("reason", "missed")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveMissedCall(ctx: Context, name: String, number: String, reason: String) {
        try {
            val ts = SimpleDateFormat("hh:mm a", Locale("en", "IN")).format(Date())
            val cur = getMissedCalls(ctx).toMutableList()
            cur.add(0, MissedCallEntry(name.ifBlank { "Unknown" }, number.trim(), ts, reason))
            val trimmed = cur.take(MAX_MISSED_ITEMS)
            val arr = JSONArray()
            for (e in trimmed) {
                arr.put(
                    JSONObject()
                        .put("name", e.name)
                        .put("number", e.number)
                        .put("time", e.time)
                        .put("reason", e.reason)
                )
            }
            ctx.getSharedPreferences(MISSED_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_MISSED_LIST, arr.toString()).apply()
        } catch (_: Exception) {}
    }

    fun clearMissedCalls(ctx: Context) {
        ctx.getSharedPreferences(MISSED_PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_MISSED_LIST).apply()
    }

    fun dialLastMissedCallback(ctx: Context): String {
        val target = findLastCallbackTarget(getMissedCalls(ctx))
            ?: return "Callback ke liye koi valid non-spam missed call nahi mila."
        return try {
            val di = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(target.number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(di)
            "${target.name} (${target.number}) ko dialer me khol diya — confirm karke call karo."
        } catch (e: Exception) {
            "Dialer open nahi hua: ${e.message ?: "err"}"
        }
    }

    // ===== Audio & Ringer Checks =====

    fun shouldAnnounceForRingerMode(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when (am.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> true
                AudioManager.RINGER_MODE_VIBRATE -> isIncludeVibrate(ctx)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isHeadsetConnected(am: AudioManager): Pair<Boolean, Boolean> {
        var hasBt = false
        var hasWired = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                for (dev in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    when (dev.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_HEARING_AID -> hasBt = true
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> hasWired = true
                    }
                }
            } catch (_: Exception) {}
        }
        @Suppress("DEPRECATION")
        if (!hasBt) hasBt = try { am.isBluetoothA2dpOn || am.isBluetoothScoOn } catch (_: Exception) { false }
        @Suppress("DEPRECATION")
        if (!hasWired) hasWired = try { am.isWiredHeadsetOn } catch (_: Exception) { false }
        return Pair(hasBt, hasWired)
    }

    private fun maybeEnableSpeakerOnOffhook(appCtx: Context) {
        if (!sessionVoiceAnswered || !isAutoSpeakerEnabled(appCtx)) return
        try {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val (hasBt, hasWired) = isHeadsetConnected(am)
            if (shouldEnableSpeakerphone(true, hasBt, hasWired)) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        } catch (_: Exception) {}
    }

    // ===== Truecaller Notification Buffer =====

    fun onTruecallerNotification(pkg: String?, title: String, text: String, subText: String = "") {
        if (pkg != TRUECALLER_PKG) return
        val info = parseTruecallerNotification(title, text, subText) ?: return
        synchronized(lock) {
            latestTruecaller = info
            latestTruecallerAt = System.currentTimeMillis()
        }
    }

    // ===== Call State Lifecycle =====

    fun onCallStateChanged(ctx: Context, state: String, incomingNumber: String?) {
        val appCtx = ctx.applicationContext
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                val num = incomingNumber?.trim().orEmpty()
                val nowMs = System.currentTimeMillis()
                val isEmergencyRepeat: Boolean
                synchronized(lock) {
                    if (sessionActive && (sessionAnnounced || waitRunnable != null || sessionSilencedByQuiet)) {
                        if (sessionNumber.isBlank() && num.isNotBlank()) sessionNumber = num
                        return
                    }
                    sessionActive = true
                    sessionAnnounced = false
                    sessionAnswered = false
                    sessionVoiceAnswered = false
                    sessionLoggedReason = null
                    sessionSilencedByQuiet = false
                    sessionNumber = num
                    sessionDisplayName = "Unknown"
                    sessionIsSpam = false
                    sessionPhrase = ""
                    sessionMaxAnnounces = MAX_ANNOUNCEMENTS
                    announceCount = 0
                    mutedByVoice = false
                    isEmergencyRepeat = recordAndCheckRepeatCaller(num, nowMs, recentCallTimestamps)
                }

                // Step A: Saved contact (+ igris_nicknames + VIP starred check)
                val contact = lookupSavedContact(appCtx, num)
                if (contact != null) {
                    resolveAndDispatch(appCtx, contact, null, num, isEmergencyRepeat)
                    return
                }

                // Step B: Buffered Truecaller or wait 1000ms for Truecaller notification
                val buffered = getFreshTruecaller()
                if (buffered != null) {
                    resolveAndDispatch(appCtx, null, buffered, num, isEmergencyRepeat)
                    return
                }

                val wr = Runnable {
                    val active: Boolean
                    val currentNum: String
                    val alreadyDone: Boolean
                    synchronized(lock) {
                        active = sessionActive
                        currentNum = sessionNumber
                        alreadyDone = sessionAnnounced || sessionSilencedByQuiet
                        waitRunnable = null
                    }
                    if (!active || alreadyDone) return@Runnable
                    val lateContact = if (currentNum.isNotBlank()) lookupSavedContact(appCtx, currentNum) else null
                    val tc = getFreshTruecaller()
                    resolveAndDispatch(appCtx, lateContact, tc, currentNum, isEmergencyRepeat)
                }
                synchronized(lock) {
                    waitRunnable?.let { mainHandler.removeCallbacks(it) }
                    waitRunnable = wr
                }
                mainHandler.postDelayed(wr, TRUECALLER_WAIT_MS)
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                val mirrorName: String
                val mirrorSpam: Boolean
                synchronized(lock) {
                    sessionAnswered = true
                    mirrorName = sessionDisplayName
                    mirrorSpam = sessionIsSpam
                }
                cancelTimersAndVoice()
                stopTtsOnly()
                maybeEnableSpeakerOnOffhook(appCtx)
                IgrisPcBridge.mirrorPhoneCallAsync(appCtx, mirrorName, mirrorSpam, "OFFHOOK")
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                val shouldLogMissed: Boolean
                val missName: String
                val missNum: String
                val missReason: String
                val mirrorSpam: Boolean
                synchronized(lock) {
                    shouldLogMissed = sessionActive && !sessionAnswered
                    missName = sessionDisplayName
                    missNum = sessionNumber
                    missReason = sessionLoggedReason ?: "missed"
                    mirrorSpam = sessionIsSpam
                }
                if (shouldLogMissed) {
                    saveMissedCall(appCtx, missName, missNum, missReason)
                }
                IgrisPcBridge.mirrorPhoneCallAsync(appCtx, missName, mirrorSpam, "IDLE")
                stopAll()
            }
        }
    }

    private fun resolveAndDispatch(
        appCtx: Context,
        contact: ContactMatch?,
        tc: TruecallerInfo?,
        num: String,
        isEmergencyRepeat: Boolean
    ) {
        val isSpam = contact == null && tc?.isSpam == true
        val displayName = when {
            contact != null -> contact.name
            isSpam -> "Spam Call"
            !tc?.name.isNullOrBlank() -> tc!!.name
            num.filter { it.isDigit() }.length >= 4 -> "Unknown (${num.filter { it.isDigit() }.takeLast(4)})"
            else -> "Unknown"
        }
        synchronized(lock) {
            sessionDisplayName = displayName
            sessionIsSpam = isSpam
            sessionMaxAnnounces = if (isSpam) 1 else MAX_ANNOUNCEMENTS
        }

        // Mirror live call state to PC orb (fire-and-forget, silent fail if offline)
        IgrisPcBridge.mirrorPhoneCallAsync(appCtx, displayName, isSpam, "RINGING")

        if (!isEnabled(appCtx) || !shouldAnnounceForRingerMode(appCtx)) return

        // Quiet Hours + VIP Bypass + Emergency Repeat Override
        if (isQuietHoursEnabled(appCtx)) {
            val hourNow = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val quiet = isInQuietHours(hourNow, getQuietStartHour(appCtx), getQuietEndHour(appCtx))
            val isVip = contact?.isVip == true
            if (quiet && !isVip && !isEmergencyRepeat) {
                synchronized(lock) { sessionSilencedByQuiet = true }
                return
            }
        }

        val phrase = buildAnnouncementPhrase(contact?.name, tc, num, isEmergencyRepeat && !isSpam)
        startSessionAnnouncement(appCtx, phrase)
    }

    fun testAnnounce(ctx: Context) {
        val appCtx = ctx.applicationContext
        val phrase = buildAnnouncementPhrase("Rahul", null, null)
        speakWithAlarmAudio(appCtx, phrase, isTest = true, openVoiceAfter = false)
    }

    private fun getFreshTruecaller(): TruecallerInfo? {
        synchronized(lock) {
            val info = latestTruecaller ?: return null
            return if ((System.currentTimeMillis() - latestTruecallerAt) <= TRUECALLER_FRESH_MS) info else null
        }
    }

    private fun startSessionAnnouncement(appCtx: Context, phrase: String) {
        synchronized(lock) {
            if (!sessionActive || sessionAnnounced) return
            sessionAnnounced = true
            sessionPhrase = phrase
            announceCount = 1
        }
        val listenAfter = isVoiceActionsEnabled(appCtx)
        speakWithAlarmAudio(appCtx, phrase, isTest = false, openVoiceAfter = listenAfter)
    }

    private fun scheduleRepeatIfNeeded(appCtx: Context) {
        val canRepeat: Boolean
        synchronized(lock) {
            canRepeat = sessionActive && !sessionAnswered && !mutedByVoice && IgrisCallReceiver.isRinging && announceCount < sessionMaxAnnounces
        }
        if (!canRepeat) return
        val rr = Runnable {
            val phraseToSpeak: String
            val doSpeak: Boolean
            synchronized(lock) {
                repeatRunnable = null
                doSpeak = sessionActive && !sessionAnswered && !mutedByVoice && IgrisCallReceiver.isRinging && announceCount < sessionMaxAnnounces
                if (doSpeak) announceCount++
                phraseToSpeak = sessionPhrase
            }
            if (doSpeak && phraseToSpeak.isNotBlank()) {
                speakWithAlarmAudio(appCtx, phraseToSpeak, isTest = false, openVoiceAfter = isVoiceActionsEnabled(appCtx))
            }
        }
        synchronized(lock) {
            repeatRunnable?.let { mainHandler.removeCallbacks(it) }
            repeatRunnable = rr
        }
        mainHandler.postDelayed(rr, REPEAT_DELAY_MS)
    }

    // ===== Post-Announcement Voice Window (Zero Self-Echo) =====

    private fun startPostAnnouncementVoiceWindow(appCtx: Context) {
        if (!isVoiceActionsEnabled(appCtx) || !sessionActive || sessionAnswered || !IgrisCallReceiver.isRinging) return
        val hasMic = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) return
        mainHandler.post {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(appCtx)) {
                    scheduleRepeatIfNeeded(appCtx)
                    return@post
                }
                destroyRecognizer()
                val sr = SpeechRecognizer.createSpeechRecognizer(appCtx)
                synchronized(lock) {
                    speechRecognizer = sr
                }
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        destroyRecognizer(sr)
                        scheduleRepeatIfNeeded(appCtx)
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        destroyRecognizer(sr)
                        handleVoiceMatches(appCtx, matches)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                sr.startListening(intent)
                val tr = Runnable {
                    destroyRecognizer(sr)
                    scheduleRepeatIfNeeded(appCtx)
                }
                synchronized(lock) {
                    voiceTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    voiceTimeoutRunnable = tr
                }
                mainHandler.postDelayed(tr, VOICE_WINDOW_MS)
            } catch (_: Exception) {
                destroyRecognizer()
                scheduleRepeatIfNeeded(appCtx)
            }
        }
    }

    private fun handleVoiceMatches(appCtx: Context, matches: List<String>) {
        if (!sessionActive || sessionAnswered || !IgrisCallReceiver.isRinging) return
        val isSpam = sessionIsSpam
        var action = CallVoiceAction.NONE
        for (m in matches) {
            val a = parseCallVoiceAction(m, isSpam)
            if (a != CallVoiceAction.NONE) {
                action = a
                break
            }
        }
        when (action) {
            CallVoiceAction.PICK -> {
                synchronized(lock) { sessionVoiceAnswered = true }
                acceptCall(appCtx)
            }
            CallVoiceAction.IGNORE -> {
                synchronized(lock) { sessionLoggedReason = "ignored" }
                rejectCall(appCtx)
            }
            CallVoiceAction.MUTE_ONLY -> {
                synchronized(lock) { mutedByVoice = true }
                cancelTimersAndVoice()
                stopTtsOnly()
            }
            CallVoiceAction.BUSY_SMS -> {
                val hasSmsPerm = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
                if (canSendBusySms(isBusySmsEnabled(appCtx), isSpam, sessionNumber, hasSmsPerm)) {
                    synchronized(lock) { sessionLoggedReason = "busy_sms" }
                    try {
                        val sm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            appCtx.getSystemService(SmsManager::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            SmsManager.getDefault()
                        }
                        sm?.sendTextMessage(sessionNumber, null, BUSY_SMS_TEXT, null, null)
                    } catch (_: Exception) {}
                    rejectCall(appCtx)
                } else {
                    scheduleRepeatIfNeeded(appCtx)
                }
            }
            CallVoiceAction.NONE -> {
                scheduleRepeatIfNeeded(appCtx)
            }
        }
    }

    private fun acceptCall(appCtx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val granted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        try {
            val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
        } catch (_: Exception) {}
    }

    private fun rejectCall(appCtx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val granted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        try {
            val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            tm.endCall()
        } catch (_: Exception) {}
    }

    private fun destroyRecognizer(expected: SpeechRecognizer? = null) {
        val cleanup = Runnable {
            val target: SpeechRecognizer? = synchronized(lock) {
                if (expected == null || speechRecognizer === expected) {
                    voiceTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    voiceTimeoutRunnable = null
                    val old = speechRecognizer
                    speechRecognizer = null
                    old
                } else {
                    null
                }
            }
            target?.let { sr ->
                try { sr.cancel() } catch (_: Exception) {}
                try { sr.destroy() } catch (_: Exception) {}
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run()
        } else {
            mainHandler.post(cleanup)
        }
    }

    private fun cancelTimersAndVoice() {
        synchronized(lock) {
            waitRunnable?.let { mainHandler.removeCallbacks(it) }
            repeatRunnable?.let { mainHandler.removeCallbacks(it) }
            voiceTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            waitRunnable = null
            repeatRunnable = null
            voiceTimeoutRunnable = null
        }
        destroyRecognizer()
    }

    private fun stopTtsOnly() {
        mainHandler.post {
            try { tts?.stop() } catch (_: Exception) {}
        }
    }

    private fun stopAll() {
        cancelTimersAndVoice()
        synchronized(lock) {
            sessionActive = false
            sessionAnnounced = false
            sessionAnswered = false
            sessionVoiceAnswered = false
            sessionLoggedReason = null
            sessionSilencedByQuiet = false
            sessionNumber = ""
            sessionDisplayName = "Unknown"
            sessionIsSpam = false
            sessionPhrase = ""
            announceCount = 0
            mutedByVoice = false
            pendingSpeech = null
            pendingUtteranceId = null
            pendingIsTest = false
            latestTruecaller = null
            latestTruecallerAt = 0L
        }
        stopTtsOnly()
    }

    // ===== Contact Lookup (+ VIP Starred & igris_nicknames Alias) =====

    private fun lookupSavedContact(ctx: Context, phoneNumber: String): ContactMatch? {
        if (phoneNumber.isBlank()) return null
        val hasPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return null
        var displayName: String? = null
        var starred = false
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            val proj = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.STARRED)
            ctx.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val dn = c.getString(0)?.trim()
                    if (!dn.isNullOrBlank()) displayName = dn
                    starred = c.getInt(1) == 1
                }
            }
        } catch (_: Exception) {}
        if (displayName.isNullOrBlank()) return null

        val rawName = displayName!!
        val matchedAlias = try {
            val nPrefs = ctx.getSharedPreferences("igris_nicknames", Context.MODE_PRIVATE)
            val dnLow = rawName.lowercase(Locale.ROOT)
            nPrefs.all.entries.firstOrNull { (_, v) ->
                val valStr = (v as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                valStr.isNotEmpty() && (dnLow == valStr || dnLow.contains(valStr))
            }?.key?.trim()
        } catch (_: Exception) { null }

        val finalName = if (!matchedAlias.isNullOrBlank()) {
            matchedAlias.replaceFirstChar { it.uppercaseChar() }
        } else {
            rawName
        }
        val vip = isVipContact(starred, !matchedAlias.isNullOrBlank(), finalName) || isVipContact(starred, false, rawName)
        return ContactMatch(name = finalName, isVip = vip)
    }

    // ===== Dedicated USAGE_ALARM TTS =====

    private fun speakWithAlarmAudio(appCtx: Context, text: String, isTest: Boolean, openVoiceAfter: Boolean) {
        val uid = (if (openVoiceAfter) "igris_call_listen_" else "igris_call_ann_") + System.currentTimeMillis()
        mainHandler.post {
            try {
                if (tts == null) {
                    pendingSpeech = text
                    pendingUtteranceId = uid
                    pendingIsTest = isTest
                    val ttsInit = TextToSpeech.OnInitListener { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            configureAlarmTts(appCtx)
                            ttsReady = true
                            val queued = pendingSpeech
                            val qUid = pendingUtteranceId ?: uid
                            val queuedTest = pendingIsTest
                            pendingSpeech = null
                            pendingUtteranceId = null
                            pendingIsTest = false
                            if (!queued.isNullOrBlank() && (queuedTest || sessionActive)) {
                                mainHandler.post {
                                    try {
                                        tts?.speak(queued, TextToSpeech.QUEUE_FLUSH, null, qUid)
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                    tts = try {
                        TextToSpeech(appCtx, ttsInit, "com.google.android.tts")
                    } catch (_: Exception) {
                        TextToSpeech(appCtx, ttsInit)
                    }
                    return@post
                }
                if (!ttsReady) {
                    pendingSpeech = text
                    pendingUtteranceId = uid
                    pendingIsTest = isTest
                    return@post
                }
                configureAlarmTts(appCtx)
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
            } catch (_: Exception) {}
        }
    }

    private fun configureAlarmTts(appCtx: Context) {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts?.setAudioAttributes(attrs)
            tts?.let { engine ->
                IgrisTtsHelper.applyDeepMaleProfile(engine, Locale("en", "IN"), NATURAL_PITCH, NATURAL_RATE)
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId?.startsWith("igris_call_listen_") == true) {
                        mainHandler.post { startPostAnnouncementVoiceWindow(appCtx) }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId?.startsWith("igris_call_listen_") == true) {
                        mainHandler.post { scheduleRepeatIfNeeded(appCtx) }
                    }
                }
            })
        } catch (_: Exception) {}
    }
}
