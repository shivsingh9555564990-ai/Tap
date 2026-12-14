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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class SosContact(
    val name: String,
    val phone: String
)

enum class SosSaveStatus {
    SAVED,
    ALREADY_SAVED,
    INVALID
}

data class SosSaveOutcome(
    val status: SosSaveStatus,
    val contacts: List<SosContact>,
    val targetContact: SosContact?
)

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
    private const val KEY_SOS_CONTACTS_JSON = "sos_contacts_json"
    private val jsonParser = Json { ignoreUnknownKeys = true }

    internal fun normalizePhoneKey(rawPhone: String): String {
        val digitsOnly = rawPhone.filter { it.isDigit() }
        return if (digitsOnly.length > 10) {
            digitsOnly.takeLast(10)
        } else if (digitsOnly.isNotEmpty()) {
            digitsOnly
        } else {
            rawPhone.trim().lowercase(Locale.ROOT)
        }
    }

    internal fun buildMultiRecipientSmsUriString(phones: List<String>): String {
        val clean = phones
            .map { raw -> raw.trim().filter { it.isDigit() || it == '+' } }
            .filter { it.isNotBlank() }
            .distinctBy { normalizePhoneKey(it) }
        return if (clean.isEmpty()) "smsto:" else "smsto:${clean.joinToString(";")}"
    }

    fun getSosContacts(context: Context): List<SosContact> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_SOS_CONTACTS_JSON, "").orEmpty().trim()
        val parsed = if (rawJson.isNotBlank()) {
            runCatching { jsonParser.decodeFromString<List<SosContact>>(rawJson) }
                .getOrDefault(emptyList())
                .filter { it.phone.isNotBlank() }
        } else {
            emptyList()
        }
        if (parsed.isNotEmpty()) return parsed

        // Migrate any legacy single guardian contact cleanly
        val legacyPhone = prefs.getString(KEY_GUARDIAN_PHONE, "").orEmpty().trim()
        val legacyName = prefs.getString(KEY_GUARDIAN_NAME, "").orEmpty().trim()
        if (legacyPhone.isNotBlank()) {
            val migrated = listOf(SosContact(name = legacyName.ifBlank { "Guardian" }, phone = legacyPhone))
            persistSosContactsLocked(prefs, migrated)
            return migrated
        }
        return emptyList()
    }

    private fun persistSosContactsLocked(prefs: android.content.SharedPreferences, contacts: List<SosContact>) {
        val first = contacts.firstOrNull()
        prefs.edit()
            .putString(KEY_SOS_CONTACTS_JSON, jsonParser.encodeToString(contacts))
            .putString(KEY_GUARDIAN_NAME, first?.name.orEmpty())
            .putString(KEY_GUARDIAN_PHONE, first?.phone.orEmpty())
            .apply()
    }

    internal fun saveSosContactInMemory(
        existing: List<SosContact>,
        name: String,
        phone: String
    ): SosSaveOutcome {
        val cleanPhone = phone.trim()
        val digitCount = cleanPhone.count { it.isDigit() }
        if (cleanPhone.isBlank() || digitCount < 3) {
            return SosSaveOutcome(SosSaveStatus.INVALID, existing, null)
        }
        val cleanName = name.trim().ifBlank { "Guardian" }
        val incomingKey = normalizePhoneKey(cleanPhone)
        val existingMatch = existing.firstOrNull { normalizePhoneKey(it.phone) == incomingKey }
        if (existingMatch != null) {
            return SosSaveOutcome(SosSaveStatus.ALREADY_SAVED, existing, existingMatch)
        }
        val newContact = SosContact(name = cleanName, phone = cleanPhone)
        return SosSaveOutcome(SosSaveStatus.SAVED, existing + newContact, newContact)
    }

    internal fun removeSosContactInMemory(
        existing: List<SosContact>,
        phone: String
    ): List<SosContact> {
        val targetKey = normalizePhoneKey(phone)
        return existing.filterNot { normalizePhoneKey(it.phone) == targetKey }
    }

    fun saveSosContact(context: Context, name: String, phone: String): SosSaveOutcome {
        val existing = getSosContacts(context)
        val outcome = saveSosContactInMemory(existing, name, phone)
        if (outcome.status == SosSaveStatus.SAVED) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            persistSosContactsLocked(prefs, outcome.contacts)
        }
        return outcome
    }

    fun removeSosContact(context: Context, phone: String): List<SosContact> {
        val updated = removeSosContactInMemory(getSosContacts(context), phone)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        persistSosContactsLocked(prefs, updated)
        return updated
    }

    fun getGuardianPhone(context: Context): String {
        return getSosContacts(context).firstOrNull()?.phone.orEmpty()
    }

    fun getGuardianName(context: Context): String {
        return getSosContacts(context).firstOrNull()?.name.orEmpty()
    }

    fun saveGuardianContact(context: Context, name: String, phone: String) {
        saveSosContact(context, name, phone)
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
        val hasAlarmWord = lower.contains("alarm") || lower.contains("अलार्म")
        val hasTimerWord = lower.contains("timer") || lower.contains("टाइमर") ||
            lower.contains("countdown") || lower.contains("pomodoro") ||
            hasAlarmWord ||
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
            hasAlarmWord -> "TapMind Alarm"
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
        val contacts = getSosContacts(context)
        val phones = contacts.map { it.phone.trim() }.filter { it.isNotBlank() }
        val namesLabel = contacts.joinToString(", ") { "${it.name} (${it.phone})" }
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

        if (phones.isEmpty()) {
            return SosDispatchResult(
                launchedSmsComposer = false,
                guardianPhone = "",
                locationLink = mapsLink,
                displaySummary = "⚠️ Emergency SOS: पहले Band Hub में कम से कम 1 SOS कॉन्टैक्ट नंबर सेव करें।\n$sosBody",
                spokenHindi = "इमरजेंसी एसओएस के लिए पहले बैंड हब में कम से कम एक कॉन्टैक्ट नंबर सेव करें।"
            )
        }

        val multiSmsUri = buildMultiRecipientSmsUriString(phones)
        val smsIntent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse(multiSmsUri)
            putExtra("sms_body", sosBody)
            putExtra(Intent.EXTRA_TEXT, sosBody)
            if (phones.size > 1) {
                putExtra("address", phones.joinToString(","))
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.applicationContext.startActivity(smsIntent)
            true
        }.getOrDefault(false)

        val spoken = if (launched) {
            if (contacts.size == 1) {
                "इमरजेंसी एसओएस तैयार है। ${contacts.first().name} के लिए लोकेशन के साथ मैसेज खोल दिया गया है।"
            } else {
                "इमरजेंसी एसओएस तैयार है। एक साथ ${contacts.size} लोगों के लिए लोकेशन के साथ मैसेज खोल दिया गया है।"
            }
        } else {
            "इमरजेंसी एसओएस लोकेशन तैयार है, लेकिन मैसेज ऐप नहीं खुल सका।"
        }
        return SosDispatchResult(
            launchedSmsComposer = launched,
            guardianPhone = phones.joinToString(", "),
            locationLink = mapsLink,
            displaySummary = "🚨 Emergency SOS (${contacts.size} contact${if (contacts.size > 1) "s" else ""}) → $namesLabel\n$sosBody",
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
