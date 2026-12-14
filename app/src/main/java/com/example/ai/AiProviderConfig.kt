package com.example.ai

import android.content.Context
import com.example.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * TapMind operates 100% exclusively on Direct Gemini API Key(s) (`AIza...` / `AQ....`)
 * running ONLY `gemini-4-live` over Bidirectional Live WebSocket (`BidiGenerateContent`).
 * No Firebase AI, no Groq, and no non-live REST chat models.
 */
enum class AiProviderMode(val displayName: String) {
    GEMINI_LIVE_WEBSOCKET("Gemini 4 Live ⚡")
}

data class ProviderProfileConfig(
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String = AiProviderConfig.LIVE_MODEL_ID,
    val cachedFetchedModels: List<String> = listOf(AiProviderConfig.LIVE_MODEL_ID)
) {
    fun primaryApiKey(): String = orderedKeysForFailover().firstOrNull().orEmpty()

    /**
     * Returns non-blank keys ordered with the user's selected primary key FIRST,
     * followed by all remaining backup keys in sequence for seamless automatic failover.
     */
    fun orderedKeysForFailover(): List<String> {
        val trimmed = apiKeys.map { it.trim() }
        if (trimmed.isEmpty()) return emptyList()
        val safeIdx = selectedKeyIndex.coerceIn(0, trimmed.lastIndex)
        val primary = trimmed[safeIdx].takeIf { it.isNotBlank() }
        val backups = trimmed.mapIndexedNotNull { idx, key ->
            if (idx != safeIdx && key.isNotBlank()) key else null
        }
        return buildList {
            if (primary != null) add(primary)
            addAll(backups)
        }.distinct()
    }

    /**
     * Same as [orderedKeysForFailover], but returns Pairs of `(originalSlotIndex, apiKey)`
     * on the cleaned key list so runtime key rotation updates `selectedKeyIndex` accurately.
     */
    fun orderedIndexedKeysForFailover(): List<Pair<Int, String>> {
        val clean = sanitizedForPersistence()
        if (clean.apiKeys.isEmpty()) return emptyList()
        val safeIdx = clean.selectedKeyIndex.coerceIn(0, clean.apiKeys.lastIndex)
        return buildList {
            add(safeIdx to clean.apiKeys[safeIdx])
            clean.apiKeys.forEachIndexed { idx, key ->
                if (idx != safeIdx) add(idx to key)
            }
        }
    }

    fun sanitizedForPersistence(): ProviderProfileConfig {
        val rawSelectedKey = apiKeys.getOrNull(selectedKeyIndex)?.trim().orEmpty()
        val nonBlankDistinct = apiKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val resolvedIdx = when {
            nonBlankDistinct.isEmpty() -> 0
            rawSelectedKey.isNotBlank() -> {
                val matched = nonBlankDistinct.indexOf(rawSelectedKey)
                if (matched >= 0) matched else selectedKeyIndex.coerceIn(0, nonBlankDistinct.lastIndex)
            }
            else -> selectedKeyIndex.coerceIn(0, nonBlankDistinct.lastIndex)
        }
        return copy(
            apiKeys = nonBlankDistinct,
            selectedKeyIndex = resolvedIdx,
            selectedModel = AiProviderConfig.LIVE_MODEL_ID,
            cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
        )
    }
}

data class AiProviderConfig(
    val mode: AiProviderMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
    val geminiProfile: ProviderProfileConfig = ProviderProfileConfig()
) {
    val universalApiKey: String
        get() = geminiProfile.primaryApiKey()

    val selectedModel: String
        get() = LIVE_MODEL_ID

    fun activeProfile(): ProviderProfileConfig = geminiProfile

    fun profileFor(@Suppress("UNUSED_PARAMETER") targetMode: AiProviderMode): ProviderProfileConfig = geminiProfile

    fun withProfile(@Suppress("UNUSED_PARAMETER") targetMode: AiProviderMode, profile: ProviderProfileConfig): AiProviderConfig =
        copy(mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET, geminiProfile = profile)

    fun shortBadgeLabel(): String = "Gemini 4 Live ⚡ WS"

    companion object {
        const val LIVE_MODEL_ID = "gemini-4-live"
        const val GEMINI_GL_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    }
}

data class ResolvedProviderEndpoint(
    val mode: AiProviderMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
    val useFirebaseFreeTier: Boolean = false,
    val useGeminiDirectApiKey: Boolean = true,
    val useGeminiLiveWebSocket: Boolean = true,
    val useGroqLivePipe: Boolean = false,
    val providerLabel: String = "Gemini 4 Live ⚡",
    val baseUrl: String = AiProviderConfig.GEMINI_GL_BASE_URL,
    val apiKey: String,
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String = AiProviderConfig.LIVE_MODEL_ID
) {
    val primaryApiKey: String
        get() = apiKey
}

object AiProviderConfigStore {
    private const val PREFS_NAME = "tapmind_ai_provider_prefs"
    private const val KEY_PROFILES_JSON_V3 = "provider_profiles_v3_json"
    private const val KEY_MODE = "provider_mode"
    private const val KEY_LEGACY_API_KEY = "universal_api_key"
    private const val KEY_LAST_SEEDED_BUILD_GEMINI = "last_seeded_build_gemini"
    private const val GEMINI_KEY_PLACEHOLDER = "YOUR_GEMINI_API_KEY"

    @Volatile
    private var isInitialized = false

    private val _config = MutableStateFlow(createDefaultInitialConfig())
    val config: StateFlow<AiProviderConfig> = _config.asStateFlow()

    fun configuredBuildGeminiApiKey(): String {
        val raw = runCatching { BuildConfig.GEMINI_API_KEY }.getOrDefault("").trim()
        return if (raw.isBlank() || raw.equals(GEMINI_KEY_PLACEHOLDER, ignoreCase = true)) {
            ""
        } else {
            raw
        }
    }

    internal fun createDefaultInitialConfig(): AiProviderConfig {
        val buildGemini = configuredBuildGeminiApiKey()
        return AiProviderConfig(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            geminiProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGemini.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = AiProviderConfig.LIVE_MODEL_ID,
                cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
            )
        )
    }

    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val buildGeminiKey = configuredBuildGeminiApiKey()

            val rawJson = prefs.getString(KEY_PROFILES_JSON_V3, "").orEmpty().trim()
            val parsed = if (rawJson.isNotBlank()) {
                deserializeConfig(rawJson)
            } else {
                null
            }

            var loadedConfig = if (parsed != null) {
                parsed
            } else {
                val legacyKey = prefs.getString(KEY_LEGACY_API_KEY, "").orEmpty().trim()
                    .takeIf { it.isNotBlank() && !it.startsWith("gsk_") }
                    .orEmpty()

                val initialGeminiKeys = buildList {
                    if (buildGeminiKey.isNotBlank()) add(buildGeminiKey)
                    if (legacyKey.isNotBlank()) add(legacyKey)
                }.distinct()

                AiProviderConfig(
                    mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    geminiProfile = ProviderProfileConfig(
                        apiKeys = initialGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = AiProviderConfig.LIVE_MODEL_ID,
                        cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
                    )
                )
            }

            // Auto-seed BuildConfig GEMINI_API_KEY (from .env / Secrets) whenever profile is empty or key upgraded
            val lastSeededGemini = prefs.getString(KEY_LAST_SEEDED_BUILD_GEMINI, "").orEmpty()
            if (buildGeminiKey.isNotBlank() &&
                (loadedConfig.geminiProfile.apiKeys.isEmpty() || buildGeminiKey != lastSeededGemini || parsed == null)
            ) {
                val isGeminiUpgrade = lastSeededGemini.isNotBlank() && buildGeminiKey != lastSeededGemini
                val updatedGeminiKeys = (
                    listOf(buildGeminiKey) +
                        loadedConfig.geminiProfile.apiKeys.filter {
                            it != buildGeminiKey && (!isGeminiUpgrade || it != lastSeededGemini)
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    geminiProfile = loadedConfig.geminiProfile.copy(
                        apiKeys = updatedGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = AiProviderConfig.LIVE_MODEL_ID,
                        cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
                    )
                )
            }

            val sanitized = sanitizeConfig(loadedConfig)
            _config.value = sanitized
            prefs.edit()
                .putString(KEY_PROFILES_JSON_V3, serializeConfig(sanitized))
                .putString(KEY_MODE, sanitized.mode.name)
                .putString(KEY_LAST_SEEDED_BUILD_GEMINI, buildGeminiKey)
                .apply()

            isInitialized = true
        }
    }

    fun updateAndSave(context: Context, newConfig: AiProviderConfig) {
        val sanitized = sanitizeConfig(newConfig)
        _config.value = sanitized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_PROFILES_JSON_V3, serializeConfig(sanitized))
            .putString(KEY_MODE, sanitized.mode.name)
            .apply()
    }

    fun updateProfileCacheAndSave(
        context: Context,
        targetMode: AiProviderMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
        fetchedModels: List<String>? = null,
        selectedKeyIndex: Int? = null
    ) {
        val currentCfg = _config.value
        val existingProfile = currentCfg.profileFor(targetMode)
        val updatedProfile = existingProfile.copy(
            cachedFetchedModels = fetchedModels ?: listOf(AiProviderConfig.LIVE_MODEL_ID),
            selectedKeyIndex = selectedKeyIndex ?: existingProfile.selectedKeyIndex,
            selectedModel = AiProviderConfig.LIVE_MODEL_ID
        )
        updateAndSave(context, currentCfg.withProfile(targetMode, updatedProfile))
    }

    /**
     * Restores the preloaded build GEMINI_API_KEY back into Slot #1 (Active Primary)
     * in case the user accidentally deleted or cleared it from the vault.
     */
    fun reloadPreloadedKey(context: Context): Result<AiProviderConfig> {
        val buildGeminiKey = configuredBuildGeminiApiKey()
        if (buildGeminiKey.isBlank()) {
            return Result.failure(
                IllegalStateException("Preloaded key unavailable — set GEMINI_API_KEY in AI Studio or GitHub Secrets.")
            )
        }
        val currentCfg = _config.value
        val existingOthers = currentCfg.geminiProfile.apiKeys
            .map { it.trim() }
            .filter { it.isNotBlank() && it != buildGeminiKey && !it.startsWith("gsk_") }
        val mergedKeys = listOf(buildGeminiKey) + existingOthers
        val updated = AiProviderConfig(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            geminiProfile = currentCfg.geminiProfile.copy(
                apiKeys = mergedKeys,
                selectedKeyIndex = 0,
                selectedModel = AiProviderConfig.LIVE_MODEL_ID,
                cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
            )
        )
        updateAndSave(context, updated)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SEEDED_BUILD_GEMINI, buildGeminiKey)
            .apply()
        return Result.success(_config.value)
    }

    fun current(): AiProviderConfig = _config.value

    internal fun sanitizeConfig(cfg: AiProviderConfig): AiProviderConfig {
        val cleanGemini = cfg.geminiProfile.sanitizedForPersistence().copy(
            selectedModel = AiProviderConfig.LIVE_MODEL_ID,
            cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
        )
        return AiProviderConfig(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            geminiProfile = cleanGemini
        )
    }

    private val configJsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun serializeConfig(cfg: AiProviderConfig): String {
        val p = cfg.geminiProfile
        val profileJson = buildJsonObject {
            put("apiKeys", buildJsonArray { p.apiKeys.forEach { add(JsonPrimitive(it)) } })
            put("selectedKeyIndex", p.selectedKeyIndex)
            put("selectedModel", AiProviderConfig.LIVE_MODEL_ID)
            put("cachedFetchedModels", buildJsonArray { add(JsonPrimitive(AiProviderConfig.LIVE_MODEL_ID)) })
        }
        return buildJsonObject {
            put("mode", AiProviderMode.GEMINI_LIVE_WEBSOCKET.name)
            put("geminiProfile", profileJson)
        }.toString()
    }

    internal fun deserializeConfig(rawJson: String): AiProviderConfig? {
        return runCatching {
            val root = configJsonParser.parseToJsonElement(rawJson).jsonObject
            val geminiObj = root["geminiProfile"] as? JsonObject
            val keys = (geminiObj?.get("apiKeys") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() && !s.startsWith("gsk_") } }
                ?.distinct()
                .orEmpty()
            val selIdx = (geminiObj?.get("selectedKeyIndex") as? JsonPrimitive)?.intOrNull ?: 0
            val clampedIdx = if (keys.isEmpty()) 0 else selIdx.coerceIn(0, keys.lastIndex)

            AiProviderConfig(
                mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                geminiProfile = ProviderProfileConfig(
                    apiKeys = keys,
                    selectedKeyIndex = clampedIdx,
                    selectedModel = AiProviderConfig.LIVE_MODEL_ID,
                    cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
                )
            )
        }.getOrNull()
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return if (trimmed.isBlank()) AiProviderConfig.GEMINI_GL_BASE_URL else trimmed
    }

    fun detectProviderLabel(cfg: AiProviderConfig): String = resolveEndpoint(cfg).providerLabel

    fun resolveEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        val profile = cfg.geminiProfile.sanitizedForPersistence()
        val orderedKeys = profile.orderedKeysForFailover()
        val primaryKey = orderedKeys.firstOrNull().orEmpty()
        return ResolvedProviderEndpoint(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            useFirebaseFreeTier = false,
            useGeminiDirectApiKey = true,
            useGeminiLiveWebSocket = true,
            useGroqLivePipe = false,
            providerLabel = "Gemini 4 Live ⚡",
            baseUrl = AiProviderConfig.GEMINI_GL_BASE_URL,
            apiKey = primaryKey,
            apiKeys = profile.apiKeys,
            selectedKeyIndex = profile.selectedKeyIndex,
            selectedModel = AiProviderConfig.LIVE_MODEL_ID
        )
    }
}
