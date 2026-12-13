package com.example.band

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.example.agent.TranslatorDirection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ParsedTimerCommand(
    val durationSeconds: Int,
    val label: String,
    val isCancelRequest: Boolean = false
)

sealed class LocalUtilityMatch {
    data class OfflineReply(val displayText: String, val spokenHindi: String) : LocalUtilityMatch()
    data class StartTimer(val durationSeconds: Int, val label: String) : LocalUtilityMatch()
    data object CancelTimer : LocalUtilityMatch()
    data class SwitchTranslator(val direction: TranslatorDirection) : LocalUtilityMatch()
    data object TriggerSos : LocalUtilityMatch()
    data object StartLectureRecording : LocalUtilityMatch()
    data object StopLectureRecording : LocalUtilityMatch()
}

data class SosDispatchResult(
    val launchedSmsComposer: Boolean,
    val guardianPhone: String,
    val locationLink: String?,
    val displaySummary: String,
    val spokenHindi: String
)

/**
 * Handles Offline Quick Utilities (Time, Date, Battery, Band Status), Study Timers,
 * Translator mode toggles, Lecture recording voice triggers, and Play-compliant Emergency SOS.
 */
object TapMindUtilityEngine {

    private const val PREFS_NAME = "tapmind_utility_prefs"
    private const val KEY_GUARDIAN_PHONE = "sos_guardian_phone"
    private const val KEY_GUARDIAN_NAME = "sos_guardian_name"

    fun getGuardianPhone(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GUARDIAN_PHONE, "")
            .orEmpty()
            .trim()
    }

    fun getGuardianName(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GUARDIAN_NAME, "")
            .orEmpty()
            .trim()
    }

    fun saveGuardianContact(context: Context, name: String, phone: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GUARDIAN_NAME, name.trim())
            .putString(KEY_GUARDIAN_PHONE, phone.trim())
            .apply()
    }

    fun isNetworkOnline(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Checks if a spoken/typed command is a direct Smart Band utility (Offline info, Timer, SOS,
     * Translator mode toggle, or Lecture recording trigger).
     */
    fun matchLocalUtilityCommand(context: Context, rawText: String): LocalUtilityMatch? {
        val lower = rawText.trim().lowercase(Locale.ROOT)
        if (lower.isBlank()) return null

        // 1. Emergency SOS
        if (lower.contains("emergency sos") ||
            lower == "sos" ||
            lower.contains("sos bhejo") ||
            lower.contains("help sos") ||
            lower.contains("इमरजेंसी एसओएस") ||
            lower.contains("आपातकालीन मदद")
        ) {
            return LocalUtilityMatch.TriggerSos
        }

        // 2. Lecture / Class Recorder voice commands
        if ((lower.contains("lecture") || lower.contains("class") || lower.contains("meeting") || lower.contains("notes") || lower.contains("नोट्स") || lower.contains("लेक्चर")) &&
            (lower.contains("stop") || lower.contains("band") || lower.contains("बंद") || lower.contains("रोक") || lower.contains("pdf banao") || lower.contains("पीडीएफ"))
        ) {
            if (lower.contains("stop") || lower.contains("band") || lower.contains("बंद") || lower.contains("रोक")) {
                return LocalUtilityMatch.StopLectureRecording
            }
        }
        if ((lower.contains("record") || lower.contains("रिकॉर्ड")) &&
            (lower.contains("lecture") || lower.contains("class") || lower.contains("meeting") || lower.contains("notes") || lower.contains("लेक्चर") || lower.contains("क्लास"))
        ) {
            return LocalUtilityMatch.StartLectureRecording
        }

        // 3. Translator mode toggle
        val translatorToggle = parseTranslatorToggleCommand(lower)
        if (translatorToggle != null) {
            return LocalUtilityMatch.SwitchTranslator(translatorToggle)
        }

        // 4. Study Timer / Reminder
        val timerCmd = parseTimerCommand(rawText)
        if (timerCmd != null) {
            return if (timerCmd.isCancelRequest) {
                LocalUtilityMatch.CancelTimer
            } else {
                LocalUtilityMatch.StartTimer(timerCmd.durationSeconds, timerCmd.label)
            }
        }

        // 5. Offline Quick Utilities (Time, Date, Battery, Band Status)
        val asksTime = lower.contains("kitna baja") || lower.contains("time kya") || lower.contains("what time") ||
            lower.contains("samay kya") || lower.contains("समय क्या") || lower.contains("कितना बजा") ||
            lower == "time" || lower == "टाइम"
        val asksDate = lower.contains("aaj ki tarikh") || lower.contains("tarikh kya") || lower.contains("today's date") ||
            lower.contains("what date") || lower.contains("date kya") || lower.contains("तारीख क्या") ||
            lower.contains("आज कौन सा दिन") || lower == "date"
        val asksBattery = lower.contains("battery") || lower.contains("बैटरी") || lower.contains("charge kitna")
        val asksBandStatus = (lower.contains("band") || lower.contains("बैंड") || lower.contains("bluetooth") || lower.contains("ब्लूटूथ")) &&
            (lower.contains("status") || lower.contains("connect") || lower.contains("कनेक्ट") || lower.contains("जुड़ा"))

        if (asksTime || asksDate || asksBattery || asksBandStatus) {
            return buildOfflineStatusReport(
                context = context,
                includeTime = asksTime,
                includeDate = asksDate,
                includeBattery = asksBattery,
                includeBand = asksBandStatus
            )
        }

        return null
    }

    fun buildOfflineStatusReport(
        context: Context,
        includeTime: Boolean = true,
        includeDate: Boolean = true,
        includeBattery: Boolean = true,
        includeBand: Boolean = true
    ): LocalUtilityMatch.OfflineReply {
        val now = Date()
        val timeFmt = SimpleDateFormat("hh:mm a", Locale.US).format(now)
        val dateFmt = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale("hi", "IN")).format(now)
        val (batteryPct, isCharging) = readBatteryInfo(context)
        val bandManager = TapMindBluetoothBandManager.getInstance(context)
        val bandStatusHindi = bandManager.getConnectionStatusHindi()

        val displayParts = mutableListOf<String>()
        val spokenParts = mutableListOf<String>()

        if (includeTime) {
            displayParts.add("⏰ समय: $timeFmt")
            spokenParts.add("अभी समय $timeFmt हो रहा है।")
        }
        if (includeDate) {
            displayParts.add("📅 तारीख: $dateFmt")
            spokenParts.add("आज $dateFmt है।")
        }
        if (includeBattery) {
            val chargeText = if (isCharging) "चार्जिंग पर है" else "बैटरी पर है"
            displayParts.add("🔋 फ़ोन बैटरी: $batteryPct% ($chargeText)")
            spokenParts.add("फ़ोन की बैटरी $batteryPct प्रतिशत है और अभी $chargeText।")
        }
        if (includeBand) {
            displayParts.add("🎧 बैंड: ${bandManager.refreshState().statusSummary}")
            spokenParts.add(bandStatusHindi)
        }

        return LocalUtilityMatch.OfflineReply(
            displayText = displayParts.joinToString("\n"),
            spokenHindi = spokenParts.joinToString(" ")
        )
    }

    fun readBatteryInfo(context: Context): Pair<Int, Boolean> {
        val intent = runCatching {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return pct to charging
    }

    /**
     * Parses translator toggle commands cleanly.
     */
    fun parseTranslatorToggleCommand(lowerText: String): TranslatorDirection? {
        val mentionsTranslator = lowerText.contains("translator") || lowerText.contains("translate mode") ||
            lowerText.contains("अनुवाद मोड") || lowerText.contains("ट्रांसलेटर")
        if (!mentionsTranslator) return null

        if (lowerText.contains("off") || lowerText.contains("stop") || lowerText.contains("band") || lowerText.contains("बंद")) {
            return TranslatorDirection.OFF
        }
        if ((lowerText.contains("english to hindi") || lowerText.contains("इंग्लिश से हिंदी") || lowerText.contains("अंग्रेजी से हिंदी"))) {
            return TranslatorDirection.EN_TO_HI
        }
        if ((lowerText.contains("hindi to english") || lowerText.contains("हिंदी से इंग्लिश") || lowerText.contains("हिंदी से अंग्रेजी"))) {
            return TranslatorDirection.HI_TO_EN
        }
        return TranslatorDirection.HI_TO_EN
    }

    /**
     * Parses natural Hindi/English voice study timer commands, e.g.:
     * "25 minute ka study timer lagao", "set a 10 second timer", "1 hour revision timer", "timer cancel karo".
     */
    fun parseTimerCommand(rawText: String): ParsedTimerCommand? {
        val lower = rawText.trim().lowercase(Locale.ROOT)
        val hasTimerWord = lower.contains("timer") || lower.contains("टाइमर") ||
            lower.contains("countdown") || lower.contains("pomodoro") ||
            (lower.contains("reminder") && Regex("\\d+").containsMatchIn(lower))
        if (!hasTimerWord) return null

        if (lower.contains("cancel") || lower.contains("stop") || lower.contains("band") || lower.contains("बंद") || lower.contains("हटाओ")) {
            return ParsedTimerCommand(durationSeconds = 0, label = "", isCancelRequest = true)
        }

        val regex = Regex("(\\d+)\\s*(sec|secs|second|seconds|सेकंड|min|mins|minute|minutes|मिनट|hr|hrs|hour|hours|ghanta|ghante|घंटा|घंटे)")
        val match = regex.find(lower) ?: return null
        val value = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: return null
        val unit = match.groupValues[2]

        val seconds = when {
            unit.startsWith("sec") || unit.contains("सेकंड") -> value
            unit.startsWith("hr") || unit.startsWith("hour") || unit.startsWith("ghant") || unit.contains("घंट") -> value * 3600
            else -> value * 60
        }.coerceIn(5, 6 * 3600)

        val label = when {
            lower.contains("study") || lower.contains("पढ़ाई") -> "Study Timer"
            lower.contains("revision") || lower.contains("रिवीजन") -> "Revision Timer"
            lower.contains("break") || lower.contains("ब्रेक") -> "Break Timer"
            lower.contains("pomodoro") -> "Pomodoro Focus"
            else -> "TapMind Timer"
        }
        return ParsedTimerCommand(durationSeconds = seconds, label = label)
    }

    /**
     * Play-policy compliant Emergency SOS:
     * Fetches real GPS/Network last known location (when location permission is granted),
     * constructs an SOS alert message with Google Maps link, and opens the SMS composer
     * (`ACTION_SENDTO` `smsto:`) without requiring restricted `SEND_SMS`.
     */
    @SuppressLint("MissingPermission")
    fun dispatchEmergencySos(context: Context): SosDispatchResult {
        val phone = getGuardianPhone(context)
        val guardianName = getGuardianName(context).ifBlank { "Guardian" }
        val location = getBestLastKnownLocation(context)
        val mapsLink = location?.let {
            "https://maps.google.com/?q=${it.latitude},${it.longitude}"
        }
        val (batteryPct, _) = readBatteryInfo(context)

        val sosBody = buildString {
            append("🚨 EMERGENCY SOS from TapMind Smart Band! I need help immediately.")
            if (mapsLink != null) {
                append("\n📍 Live Location: $mapsLink")
            } else {
                append("\n📍 Location unavailable (grant Location permission for GPS link).")
            }
            append("\n🔋 Phone Battery: $batteryPct%")
        }

        if (phone.isBlank()) {
            return SosDispatchResult(
                launchedSmsComposer = false,
                guardianPhone = "",
                locationLink = mapsLink,
                displaySummary = "⚠️ Emergency SOS: पहले Band Hub में Guardian का फ़ोन नंबर सेव करें।\n$sosBody",
                spokenHindi = "इमरजेंसी एसओएस के लिए पहले बैंड हब में अपने अभिभावक का फ़ोन नंबर सेव करें।"
            )
        }

        val smsIntent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:${Uri.encode(phone)}")
            putExtra("sms_body", sosBody)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.applicationContext.startActivity(smsIntent)
            true
        }.getOrDefault(false)

        val spoken = if (launched) {
            "इमरजेंसी एसओएस तैयार है। $guardianName के लिए लोकेशन के साथ मैसेज खोल दिया गया है।"
        } else {
            "इमरजेंसी एसओएस लोकेशन तैयार है, लेकिन मैसेज ऐप नहीं खुल सका।"
        }
        return SosDispatchResult(
            launchedSmsComposer = launched,
            guardianPhone = phone,
            locationLink = mapsLink,
            displaySummary = "🚨 Emergency SOS → $guardianName ($phone)\n$sosBody",
            spokenHindi = spoken
        )
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(context: Context): Location? {
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return null
        val providers = buildList {
            if (hasFine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }
}
