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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * TapMind's three strictly isolated AI Provider Roots (ZERO cross-mixing!):
 * 1. [FIREBASE_FREE] — Built-in Firebase AI Logic (0 API keys required; supports built-in Gemini Live WS & standard models).
 * 2. [GEMINI_LIVE_WEBSOCKET] — User's own Gemini API Key(s) (AIza / AQ.) supporting ALL models (Flash, Pro, 3.5, 4, AND Direct Bidi Live WebSocket for Live models).
 * 3. [GROQ_LIVE_PIPE] — User's own Groq API Key(s) (`gsk_...`) over persistent HTTP/2 Keep-Alive native tool-calling pipe (`api.groq.com`).
 */
enum class AiProviderMode(val displayName: String) {
    FIREBASE_FREE("Firebase Free 🔥"),
    GEMINI_LIVE_WEBSOCKET("My Gemini Key 🔑"),
    GROQ_LIVE_PIPE("My Groq Key ⚡")
}

data class ProviderProfileConfig(
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String = "",
    val cachedFetchedModels: List<String> = emptyList()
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
            selectedModel = selectedModel.trim(),
            cachedFetchedModels = cachedFetchedModels.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        )
    }
}

data class AiProviderConfig(
    val mode: AiProviderMode = AiProviderMode.FIREBASE_FREE,
    val firebaseProfile: ProviderProfileConfig = ProviderProfileConfig(),
    val geminiProfile: ProviderProfileConfig = ProviderProfileConfig(),
    val groqProfile: ProviderProfileConfig = ProviderProfileConfig(),
    val customBaseUrl: String = GROQ_BASE_URL
) {
    val universalApiKey: String
        get() = activeProfile().primaryApiKey()

    val selectedModel: String
        get() = activeProfile().selectedModel

    fun activeProfile(): ProviderProfileConfig = profileFor(mode)

    fun profileFor(targetMode: AiProviderMode): ProviderProfileConfig = when (targetMode) {
        AiProviderMode.FIREBASE_FREE -> firebaseProfile
        AiProviderMode.GEMINI_LIVE_WEBSOCKET -> geminiProfile
        AiProviderMode.GROQ_LIVE_PIPE -> groqProfile
    }

    fun withProfile(targetMode: AiProviderMode, profile: ProviderProfileConfig): AiProviderConfig = when (targetMode) {
        AiProviderMode.FIREBASE_FREE -> copy(firebaseProfile = profile)
        AiProviderMode.GEMINI_LIVE_WEBSOCKET -> copy(geminiProfile = profile)
        AiProviderMode.GROQ_LIVE_PIPE -> copy(groqProfile = profile)
    }

    fun shortBadgeLabel(): String {
        val detected = AiProviderConfigStore.detectProviderLabel(this)
        val model = activeProfile().selectedModel
        return if (model.isNotBlank()) {
            "$detected • ${model.substringAfterLast('/')}"
        } else {
            detected
        }
    }

    companion object {
        const val DEFAULT_CUSTOM_BASE_URL = "https://api.groq.com/openai/v1"
        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
        const val GEMINI_GL_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val GEMINI_VERTEX_EXPRESS_BASE_URL = "https://aiplatform.googleapis.com/v1/publishers/google"
    }
}

data class ResolvedProviderEndpoint(
    val mode: AiProviderMode = AiProviderMode.FIREBASE_FREE,
    val useFirebaseFreeTier: Boolean,
    val useGeminiDirectApiKey: Boolean = false,
    val useGeminiLiveWebSocket: Boolean = false,
    val useGroqLivePipe: Boolean = false,
    val providerLabel: String,
    val baseUrl: String,
    val apiKey: String,
    val apiKeys: List<String> = emptyList(),
    val selectedKeyIndex: Int = 0,
    val selectedModel: String
) {
    val primaryApiKey: String
        get() = apiKey
}

object AiProviderConfigStore {
    private const val PREFS_NAME = "tapmind_ai_provider_prefs"
    private const val KEY_PROFILES_JSON_V3 = "provider_profiles_v3_json"
    private const val KEY_MODE = "provider_mode"
    private const val KEY_LEGACY_API_KEY = "universal_api_key"
    private const val KEY_LEGACY_SELECTED_MODEL = "selected_model"
    private const val KEY_LAST_SEEDED_BUILD_GROQ = "last_seeded_build_groq"
    private const val KEY_LAST_SEEDED_BUILD_GEMINI = "last_seeded_build_gemini"

    private const val GROQ_KEY_PLACEHOLDER = "YOUR_GROQ_API_KEY"
    private const val GEMINI_KEY_PLACEHOLDER = "YOUR_GEMINI_API_KEY"

    @Volatile
    private var isInitialized = false

    private val _config = MutableStateFlow(createDefaultInitialConfig())
    val config: StateFlow<AiProviderConfig> = _config.asStateFlow()

    internal fun configuredBuildGroqApiKey(): String {
        val raw = runCatching { BuildConfig.GROQ_API_KEY }.getOrDefault("").trim()
        return if (raw.isBlank() || raw.equals(GROQ_KEY_PLACEHOLDER, ignoreCase = true)) {
            ""
        } else {
            raw
        }
    }

    internal fun configuredBuildGeminiApiKey(): String {
        val raw = runCatching { BuildConfig.GEMINI_API_KEY }.getOrDefault("").trim()
        return if (raw.isBlank() || raw.equals(GEMINI_KEY_PLACEHOLDER, ignoreCase = true)) {
            ""
        } else {
            raw
        }
    }

    internal fun createDefaultInitialConfig(): AiProviderConfig {
        val buildGemini = configuredBuildGeminiApiKey()
        val buildGroq = configuredBuildGroqApiKey()
        val initialMode = if (buildGemini.isNotBlank()) {
            AiProviderMode.GEMINI_LIVE_WEBSOCKET
        } else {
            AiProviderMode.FIREBASE_FREE
        }
        return AiProviderConfig(
            mode = initialMode,
            firebaseProfile = ProviderProfileConfig(),
            geminiProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGemini.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0
            ),
            groqProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(buildGroq.takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0
            ),
            customBaseUrl = AiProviderConfig.GROQ_BASE_URL
        )
    }

    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val buildGroqKey = configuredBuildGroqApiKey()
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
                // First migration from legacy v1/v2 prefs into independent Gemini + Groq roots
                val legacyMode = runCatching {
                    AiProviderMode.valueOf(
                        prefs.getString(KEY_MODE, AiProviderMode.GEMINI_LIVE_WEBSOCKET.name)
                            ?: AiProviderMode.GEMINI_LIVE_WEBSOCKET.name
                    )
                }.getOrDefault(AiProviderMode.GEMINI_LIVE_WEBSOCKET)
                val legacyKey = prefs.getString(KEY_LEGACY_API_KEY, "").orEmpty().trim()
                val legacyModel = prefs.getString(KEY_LEGACY_SELECTED_MODEL, "").orEmpty().trim()

                val initialGeminiKeys = buildList {
                    if (buildGeminiKey.isNotBlank()) add(buildGeminiKey)
                    if (legacyMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET && legacyKey.isNotBlank()) add(legacyKey)
                }.distinct()

                val initialGroqKeys = buildList {
                    if (buildGroqKey.isNotBlank()) add(buildGroqKey)
                    if (legacyKey.startsWith("gsk_") || (legacyMode == AiProviderMode.GROQ_LIVE_PIPE && legacyKey.isNotBlank())) {
                        add(legacyKey)
                    }
                }.distinct()

                AiProviderConfig(
                    mode = legacyMode,
                    geminiProfile = ProviderProfileConfig(
                        apiKeys = initialGeminiKeys,
                        selectedKeyIndex = 0,
                        selectedModel = if (legacyMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) legacyModel else ""
                    ),
                    groqProfile = ProviderProfileConfig(
                        apiKeys = initialGroqKeys,
                        selectedKeyIndex = 0,
                        selectedModel = if (legacyMode == AiProviderMode.GROQ_LIVE_PIPE) legacyModel else ""
                    ),
                    customBaseUrl = AiProviderConfig.GROQ_BASE_URL
                )
            }

            // Auto-seed BuildConfig keys (injected from .env) as default primary whenever profile is empty or key upgraded
            val lastSeededGemini = prefs.getString(KEY_LAST_SEEDED_BUILD_GEMINI, "").orEmpty()
            val lastSeededGroq = prefs.getString(KEY_LAST_SEEDED_BUILD_GROQ, "").orEmpty()

            if (buildGeminiKey.isNotBlank() &&
                (loadedConfig.geminiProfile.apiKeys.isEmpty() || buildGeminiKey != lastSeededGemini || parsed == null)
            ) {
                val isGeminiUpgrade = (lastSeededGemini.isNotBlank() && buildGeminiKey != lastSeededGemini) ||
                    (lastSeededGemini.isBlank() &&
                        buildGeminiKey.startsWith("AIza") &&
                        loadedConfig.geminiProfile.apiKeys.size == 1 &&
                        loadedConfig.geminiProfile.apiKeys.first().startsWith("AQ."))
                val updatedGeminiKeys = (
                    listOf(buildGeminiKey) +
                        loadedConfig.geminiProfile.apiKeys.filter {
                            it != buildGeminiKey &&
                                (!isGeminiUpgrade || (it != lastSeededGemini && !(lastSeededGemini.isBlank() && it.startsWith("AQ."))))
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    geminiProfile = loadedConfig.geminiProfile.copy(
                        apiKeys = updatedGeminiKeys,
                        selectedKeyIndex = 0,
                        cachedFetchedModels = if (isGeminiUpgrade) emptyList() else loadedConfig.geminiProfile.cachedFetchedModels
                    )
                )
            }
            if (buildGroqKey.isNotBlank() &&
                (loadedConfig.groqProfile.apiKeys.isEmpty() || buildGroqKey != lastSeededGroq || parsed == null)
            ) {
                val isGroqUpgrade = lastSeededGroq.isNotBlank() && buildGroqKey != lastSeededGroq
                val updatedGroqKeys = (
                    listOf(buildGroqKey) +
                        loadedConfig.groqProfile.apiKeys.filter {
                            it != buildGroqKey && (!isGroqUpgrade || it != lastSeededGroq)
                        }
                ).distinct()
                loadedConfig = loadedConfig.copy(
                    groqProfile = loadedConfig.groqProfile.copy(
                        apiKeys = updatedGroqKeys,
                        selectedKeyIndex = 0,
                        cachedFetchedModels = if (isGroqUpgrade) emptyList() else loadedConfig.groqProfile.cachedFetchedModels
                    )
                )
            }

            val sanitized = sanitizeConfig(loadedConfig)
            _config.value = sanitized
            prefs.edit()
                .putString(KEY_PROFILES_JSON_V3, serializeConfig(sanitized))
                .putString(KEY_MODE, sanitized.mode.name)
                .putString(KEY_LAST_SEEDED_BUILD_GEMINI, buildGeminiKey)
                .putString(KEY_LAST_SEEDED_BUILD_GROQ, buildGroqKey)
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

    /**
     * Updates only one provider root (Gemini or Groq) with freshly fetched models or rotated active key
     * WITHOUT altering the other provider's saved keys/model or current mode!
     */
    fun updateProfileCacheAndSave(
        context: Context,
        targetMode: AiProviderMode,
        fetchedModels: List<String>? = null,
        selectedKeyIndex: Int? = null
    ) {
        val currentCfg = _config.value
        val existingProfile = currentCfg.profileFor(targetMode)
        val updatedProfile = existingProfile.copy(
            cachedFetchedModels = fetchedModels ?: existingProfile.cachedFetchedModels,
            selectedKeyIndex = selectedKeyIndex ?: existingProfile.selectedKeyIndex
        )
        updateAndSave(context, currentCfg.withProfile(targetMode, updatedProfile))
    }

    fun current(): AiProviderConfig = _config.value

    internal fun sanitizeConfig(cfg: AiProviderConfig): AiProviderConfig {
        val cleanFirebaseBase = cfg.firebaseProfile.sanitizedForPersistence()
        val cleanFirebase = cleanFirebaseBase.copy(
            apiKeys = emptyList(),
            selectedKeyIndex = 0,
            selectedModel = cleanFirebaseBase.selectedModel.takeIf {
                it.isBlank() || GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it)
            }.orEmpty(),
            cachedFetchedModels = cleanFirebaseBase.cachedFetchedModels.filter {
                GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it)
            }
        )
        // User's OWN Gemini API key supports ALL usable Gemini models (Flash, Pro, 2.5, 3.5, 4, Live/Bidi) — NO free-tier cap!
        val cleanGeminiBase = cfg.geminiProfile.sanitizedForPersistence()
        val cleanGemini = cleanGeminiBase.copy(
            selectedModel = cleanGeminiBase.selectedModel.takeIf {
                it.isBlank() || GeminiDirectKeyLiveEngine.isUsableDirectKeyGeminiModel(it)
            }.orEmpty(),
            cachedFetchedModels = cleanGeminiBase.cachedFetchedModels.filter {
                GeminiDirectKeyLiveEngine.isUsableDirectKeyGeminiModel(it)
            }
        )
        val cleanGroqBase = cfg.groqProfile.sanitizedForPersistence()
        val cleanGroq = cleanGroqBase.copy(
            selectedModel = cleanGroqBase.selectedModel.takeIf {
                it != "qwen/qwen3.8-27b"
            }.orEmpty(),
            cachedFetchedModels = cleanGroqBase.cachedFetchedModels.filter {
                it != "qwen/qwen3.8-27b"
            }
        )
        return cfg.copy(
            firebaseProfile = cleanFirebase,
            geminiProfile = cleanGemini,
            groqProfile = cleanGroq,
            customBaseUrl = AiProviderConfig.GROQ_BASE_URL
        )
    }

    private val configJsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun serializeConfig(cfg: AiProviderConfig): String {
        fun profileToJson(p: ProviderProfileConfig): JsonObject {
            return buildJsonObject {
                put("apiKeys", buildJsonArray { p.apiKeys.forEach { add(JsonPrimitive(it)) } })
                put("selectedKeyIndex", p.selectedKeyIndex)
                put("selectedModel", p.selectedModel)
                put("cachedFetchedModels", buildJsonArray { p.cachedFetchedModels.forEach { add(JsonPrimitive(it)) } })
            }
        }
        return buildJsonObject {
            put("mode", cfg.mode.name)
            put("firebaseProfile", profileToJson(cfg.firebaseProfile))
            put("geminiProfile", profileToJson(cfg.geminiProfile))
            put("groqProfile", profileToJson(cfg.groqProfile))
        }.toString()
    }

    internal fun deserializeConfig(rawJson: String): AiProviderConfig? {
        return runCatching {
            val root = configJsonParser.parseToJsonElement(rawJson).jsonObject
            val modeName = root["mode"]?.jsonPrimitive?.contentOrNull ?: AiProviderMode.FIREBASE_FREE.name
            val parsedMode = runCatching {
                AiProviderMode.valueOf(modeName)
            }.getOrDefault(AiProviderMode.FIREBASE_FREE)

            fun jsonToProfile(obj: JsonObject?): ProviderProfileConfig {
                if (obj == null) return ProviderProfileConfig()
                val keys = (obj["apiKeys"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                    ?.distinct()
                    .orEmpty()
                val cachedModels = (obj["cachedFetchedModels"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                    ?.distinct()
                    .orEmpty()
                val selIdx = (obj["selectedKeyIndex"] as? JsonPrimitive)?.intOrNull ?: 0
                val clampedIdx = if (keys.isEmpty()) 0 else selIdx.coerceIn(0, keys.lastIndex)
                val selModel = obj["selectedModel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                return ProviderProfileConfig(
                    apiKeys = keys,
                    selectedKeyIndex = clampedIdx,
                    selectedModel = selModel,
                    cachedFetchedModels = cachedModels
                )
            }

            val firebaseProfile = jsonToProfile(root["firebaseProfile"] as? JsonObject)
            val geminiProfile = jsonToProfile(root["geminiProfile"] as? JsonObject)
            val groqProfile = jsonToProfile(root["groqProfile"] as? JsonObject)

            // Seamless migration from older v3 configs that had GEMINI_LIVE_WEBSOCKET with 0 keys (meaning Firebase Free)
            val hasFirebaseField = root.containsKey("firebaseProfile")
            val effectiveMode = if (!hasFirebaseField &&
                parsedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET &&
                geminiProfile.apiKeys.isEmpty()
            ) {
                AiProviderMode.FIREBASE_FREE
            } else {
                parsedMode
            }

            AiProviderConfig(
                mode = effectiveMode,
                firebaseProfile = if (!hasFirebaseField && effectiveMode == AiProviderMode.FIREBASE_FREE) {
                    firebaseProfile.copy(selectedModel = geminiProfile.selectedModel)
                } else {
                    firebaseProfile
                },
                geminiProfile = geminiProfile,
                groqProfile = groqProfile,
                customBaseUrl = AiProviderConfig.GROQ_BASE_URL
            )
        }.getOrNull()
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return AiProviderConfig.GROQ_BASE_URL
        return when {
            trimmed.endsWith("/chat/completions", ignoreCase = true) ->
                trimmed.removeSuffix("/chat/completions").trimEnd('/')
            trimmed.endsWith("/models", ignoreCase = true) ->
                trimmed.removeSuffix("/models").trimEnd('/')
            else -> trimmed
        }
    }

    fun detectProviderLabel(cfg: AiProviderConfig): String = resolveEndpoint(cfg).providerLabel

    fun resolveEndpoint(cfg: AiProviderConfig = _config.value): ResolvedProviderEndpoint {
        return when (cfg.mode) {
            AiProviderMode.FIREBASE_FREE -> {
                val profile = cfg.firebaseProfile.sanitizedForPersistence()
                val sel = profile.selectedModel
                // Smart WebSocket Rule: Auto Fastest (blank) OR any Live/Bidi model uses Firebase Live WS;
                // standard Firebase models (e.g. gemini-4-hydrogen, gemini-3.5-flash-lite) stay strictly on standard Firebase stream!
                val wantsWs = sel.isBlank() || GeminiDirectKeyLiveEngine.isBidiOnlyModel(sel)
                ResolvedProviderEndpoint(
                    mode = AiProviderMode.FIREBASE_FREE,
                    useFirebaseFreeTier = true,
                    useGeminiDirectApiKey = false,
                    useGeminiLiveWebSocket = wantsWs,
                    useGroqLivePipe = false,
                    providerLabel = if (wantsWs) "Firebase Live WS 🔥" else "Firebase Free 🔥",
                    baseUrl = "",
                    apiKey = "",
                    apiKeys = emptyList(),
                    selectedKeyIndex = 0,
                    selectedModel = sel
                )
            }
            AiProviderMode.GEMINI_LIVE_WEBSOCKET -> {
                val profile = cfg.geminiProfile.sanitizedForPersistence()
                val orderedKeys = profile.orderedKeysForFailover()
                val primaryKey = orderedKeys.firstOrNull().orEmpty()
                val baseUrl = when {
                    primaryKey.isBlank() -> AiProviderConfig.GEMINI_GL_BASE_URL
                    GeminiDirectKeyLiveEngine.isVertexExpressOnlyKey(primaryKey) -> AiProviderConfig.GEMINI_VERTEX_EXPRESS_BASE_URL
                    else -> AiProviderConfig.GEMINI_GL_BASE_URL
                }
                // Smart WebSocket Rule: ONLY connect via Direct Bidi WebSocket if user selected a Live/Bidi model!
                // Standard models (gemini-2.5-flash, gemini-2.5-pro, gemini-3.5-*, etc.) run directly on fast REST without forcing WS!
                val wantsWs = profile.selectedModel.isNotBlank() &&
                    GeminiDirectKeyLiveEngine.isBidiOnlyModel(profile.selectedModel)
                ResolvedProviderEndpoint(
                    mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    useFirebaseFreeTier = false,
                    useGeminiDirectApiKey = true,
                    useGeminiLiveWebSocket = wantsWs,
                    useGroqLivePipe = false,
                    providerLabel = if (wantsWs) "Gemini Key Live WS 🔑" else "Gemini API Key 🔑",
                    baseUrl = baseUrl,
                    apiKey = primaryKey,
                    apiKeys = profile.apiKeys,
                    selectedKeyIndex = profile.selectedKeyIndex,
                    selectedModel = profile.selectedModel
                )
            }
            AiProviderMode.GROQ_LIVE_PIPE -> {
                val profile = cfg.groqProfile.sanitizedForPersistence()
                val orderedKeys = profile.orderedKeysForFailover()
                ResolvedProviderEndpoint(
                    mode = AiProviderMode.GROQ_LIVE_PIPE,
                    useFirebaseFreeTier = false,
                    useGeminiDirectApiKey = false,
                    useGeminiLiveWebSocket = false,
                    useGroqLivePipe = true,
                    providerLabel = "Groq API Key ⚡",
                    baseUrl = AiProviderConfig.GROQ_BASE_URL,
                    apiKey = orderedKeys.firstOrNull().orEmpty(),
                    apiKeys = profile.apiKeys,
                    selectedKeyIndex = profile.selectedKeyIndex,
                    selectedModel = profile.selectedModel
                )
            }
        }
    }
}
