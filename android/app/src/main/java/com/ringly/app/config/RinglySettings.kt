package com.ringly.app.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ringly.app.ai.GemWebClient
import org.json.JSONArray
import org.json.JSONObject

enum class SpeakPolicy(val id: String, val label: String) {
    ALWAYS("always", "Always (Earbuds, speaker fallback)"),
    EARBUDS_ONLY("earbuds", "Earbuds Only"),
    NEVER("never", "Never (Silent)");

    companion object {
        fun fromId(id: String?): SpeakPolicy = entries.firstOrNull { it.id == id } ?: EARBUDS_ONLY
    }
}

enum class TtsEngineMode(val id: String, val label: String) {
    PHONE_NEURAL("phone_neural", "Phone Neural TTS (IT / EN · Fast)"),
    PASEO_SERVER("paseo_server", "Paseo Server TTS (Kokoro)");

    companion object {
        fun fromId(id: String?): TtsEngineMode = entries.firstOrNull { it.id == id } ?: PHONE_NEURAL
    }
}

enum class VoicePlatformId(val id: String, val label: String, val subtitle: String) {
    PASEO("paseo", "Paseo Relay", "Mac agents + native tools via E2EE"),
    GEMINI_ASSISTANT("gemini_assistant", "Gemini Assistant", "Native Gem CLI protocol + Phone Neural STT & TTS");

    companion object {
        val DEFAULT_ORDER = listOf(PASEO, GEMINI_ASSISTANT)

        fun fromId(id: String?): VoicePlatformId? = when (id?.trim()) {
            "paseo" -> PASEO
            "gemini_assistant", "phone_assistant", "assistant_audio", "gemini_api", "gem" -> GEMINI_ASSISTANT
            else -> null
        }

        fun normalize(list: List<VoicePlatformId>): List<VoicePlatformId> {
            val out = ArrayList<VoicePlatformId>()
            list.forEach { if (it !in out) out.add(it) }
            DEFAULT_ORDER.forEach { if (it !in out) out.add(it) }
            return out
        }

        fun parseCsv(csv: String?): List<VoicePlatformId> {
            if (csv.isNullOrBlank()) return DEFAULT_ORDER
            return normalize(csv.split(",").mapNotNull { fromId(it) })
        }

        fun toCsv(list: List<VoicePlatformId>): String = normalize(list).joinToString(",") { it.id }
    }
}

enum class MicSourceId(val id: String, val label: String, val detail: String) {
    RING("ring", "Smart Ring Mic", "SR116 onboard mic (auto-falls back if blocked)"),
    EARBUDS("earbuds", "Earbuds Mic", "Bluetooth / wired headset (only if mic detected)"),
    PHONE("phone", "Phone Mic", "Built-in phone microphone");

    companion object {
        val DEFAULT_ORDER = listOf(RING, EARBUDS, PHONE)
        fun fromId(id: String?): MicSourceId? = entries.firstOrNull { it.id == id }
        fun normalize(list: List<MicSourceId>): List<MicSourceId> {
            val out = ArrayList<MicSourceId>()
            list.forEach { if (it !in out) out.add(it) }
            DEFAULT_ORDER.forEach { if (it !in out) out.add(it) }
            return out
        }

        fun parseCsv(csv: String?): List<MicSourceId> {
            if (csv.isNullOrBlank()) return DEFAULT_ORDER
            return normalize(csv.split(",").mapNotNull { fromId(it.trim()) })
        }

        fun toCsv(list: List<MicSourceId>): String = normalize(list).joinToString(",") { it.id }
    }
}

enum class GestureAction(val id: String, val label: String) {
    MEDIA_PLAY_PAUSE("media_play_pause", "Media Play / Pause"),
    MEDIA_NEXT("media_next", "Media Next Track"),
    MEDIA_PREV("media_prev", "Media Previous Track"),
    READ_STATUS("read_status", "Speak Ring Battery & Steps"),
    TASKER_ONLY("tasker_only", "Tasker Intent Only"),
    NONE("none", "Disabled");

    companion object {
        val TAP_ACTIONS: List<GestureAction> = entries.toList()

        fun fromId(id: String?, fallback: GestureAction): GestureAction =
            entries.firstOrNull { it.id == id } ?: fallback

        fun sanitizeTapAction(action: GestureAction, fallback: GestureAction = TASKER_ONLY): GestureAction =
            if (action in TAP_ACTIONS) action else fallback
    }
}

data class ThinkingOption(
    val id: String,
    val label: String,
)

data class PaseoAccountOption(
    val id: String,
    val label: String,
    val email: String = "",
    val isDefaultAgy: Boolean = false,
    val isDefaultWeb: Boolean = false,
)

data class PaseoProjectOption(
    val id: String,
    val name: String,
    val path: String,
)

data class PaseoModelOption(
    val id: String,
    val label: String,
    val provider: String,
    val thinkingOptions: List<ThinkingOption> = emptyList(),
    val defaultThinkingOptionId: String = "",
)

data class GemAccountOption(
    val id: String,
    val email: String,
    val authuser: String = "0",
    val isDefault: Boolean = false,
    val source: String = "local", // "antigravitly", "gem", or "local"
    val models: List<GemWebClient.GemModelInfo> = emptyList(),
) {
    fun toJson(): JSONObject {
        val mArr = JSONArray()
        models.forEach { mArr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("email", email)
            .put("authuser", authuser)
            .put("isDefault", isDefault)
            .put("source", source)
            .put("models", mArr)
    }

    companion object {
        fun fromJson(o: JSONObject): GemAccountOption? {
            val id = o.optString("id", "").trim()
            val email = o.optString("email", "").trim().lowercase()
            if (id.isEmpty() || email.isEmpty()) return null
            val mArr = o.optJSONArray("models")
            val mList = ArrayList<GemWebClient.GemModelInfo>()
            if (mArr != null) {
                for (i in 0 until mArr.length()) {
                    mArr.optJSONObject(i)?.let { GemWebClient.GemModelInfo.fromJson(it) }?.let { mList.add(it) }
                }
            }
            return GemAccountOption(
                id = id,
                email = email,
                authuser = o.optString("authuser", "0").trim().ifBlank { "0" },
                isDefault = o.optBoolean("isDefault", false),
                source = o.optString("source", "local").ifBlank { "local" },
                models = mList,
            )
        }
    }
}

data class GemSkillRecord(
    val id: String,
    val name: String,
    val description: String = "",
    val content: String = "",
    val enabled: Boolean = true,
    val source: String = "local", // "local" or "skillsly"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("description", description)
        .put("content", content)
        .put("enabled", enabled)
        .put("source", source)

    companion object {
        fun fromJson(o: JSONObject): GemSkillRecord? {
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) return null
            val id = o.optString("id", "").trim().ifEmpty {
                "skill:${name.lowercase().replace(Regex("[^a-z0-9._-]+"), "_")}"
            }
            return GemSkillRecord(
                id = id,
                name = name,
                description = o.optString("description", "").trim(),
                content = o.optString("content", "").trim(),
                enabled = o.optBoolean("enabled", true),
                source = o.optString("source", "local").ifBlank { "local" },
            )
        }
    }
}

data class GemMcpServerRecord(
    val id: String,
    val name: String,
    val transport: String = "http", // "http" or "sse"
    val url: String,
    val description: String = "",
    val enabled: Boolean = true,
    val requiresAuth: Boolean = false,
    val source: String = "local", // "local" or "mcpsly"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("transport", transport)
        .put("url", url)
        .put("description", description)
        .put("enabled", enabled)
        .put("requiresAuth", requiresAuth)
        .put("source", source)

    companion object {
        fun fromJson(o: JSONObject): GemMcpServerRecord? {
            val name = o.optString("name", "").trim()
            val url = o.optString("url", "").trim()
            if (name.isEmpty() || url.isEmpty()) return null
            val id = o.optString("id", "").trim().ifEmpty {
                "mcp:${name.lowercase().replace(Regex("[^a-z0-9._-]+"), "_")}"
            }
            val transport = if (o.optString("transport", "http").equals("sse", ignoreCase = true)) "sse" else "http"
            return GemMcpServerRecord(
                id = id,
                name = name,
                transport = transport,
                url = url,
                description = o.optString("description", "").trim(),
                enabled = o.optBoolean("enabled", true),
                requiresAuth = o.optBoolean("requiresAuth", false),
                source = o.optString("source", "local").ifBlank { "local" },
            )
        }
    }
}

data class PlatformSettings(
    // 2 Voice Platforms: independent switches + priority order
    val paseoEnabled: Boolean = true,
    val geminiAssistantEnabled: Boolean = true,
    val platformPriority: List<VoicePlatformId> = VoicePlatformId.DEFAULT_ORDER,

    // Paseo Relay config (pairingUrl encrypted locally only)
    val paseoPairingUrl: String = "",
    val paseoModel: String = "auto",
    val paseoAccountId: String = "auto",
    val paseoProjectPath: String = "/",
    val paseoAutoArchiveMin: Int = 30,
    val paseoAutoArchiveAction: String = "archive", // "archive" or "delete"
    val paseoThinkingLevel: String = "auto",
    val paseoTtsMode: TtsEngineMode = TtsEngineMode.PHONE_NEURAL,
    val voiceLanguage: String = "auto",

    // Gemini Assistant config (native Gem CLI BG3 WebChannel protocol; cookies stay encrypted locally)
    val gemAccountId: String = "auto",
    val gemModel: String = "auto",
    val gemThinkingLevel: String = "auto",
    val gemIdleResetMin: Int = 30,

    // Audio I/O routing
    val micInputOrder: List<MicSourceId> = MicSourceId.DEFAULT_ORDER,
    val outputPolicy: SpeakPolicy = SpeakPolicy.EARBUDS_ONLY,

    // Ring gestures & Tasker (Hold Voice always uses Platforms priority order; all gesture slots default to Tasker)
    val holdVoiceEnabled: Boolean = true,
    val holdStartAction: GestureAction = GestureAction.TASKER_ONLY,
    val holdEndAction: GestureAction = GestureAction.TASKER_ONLY,
    val tap1Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap2Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap3Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap4Action: GestureAction = GestureAction.TASKER_ONLY,
    val tapsOnlyWhenLocked: Boolean = false,
    val taskerBroadcastsEnabled: Boolean = true,

    // Periodic health monitoring intervals (minutes; 0 = manual only) + daily Health Connect export
    val vitalsIntervalMin: Int = 60,
    val hrIntervalMin: Int = vitalsIntervalMin,
    val spo2IntervalMin: Int = vitalsIntervalMin,
    val stepsSyncIntervalMin: Int = 30,
    val autoHealthExportDaily: Boolean = true,
    val lastAutoHealthExportDate: String = "",

    val syncedUpdatedAt: Long = 0L,
) {
    fun isPlatformEnabled(id: VoicePlatformId): Boolean = when (id) {
        VoicePlatformId.PASEO -> paseoEnabled
        VoicePlatformId.GEMINI_ASSISTANT -> geminiAssistantEnabled
    }
}

/**
 * Local encrypted preferences store (Android Keystore AES256-GCM).
 * Zero credentials are ever bundled in source code or logged.
 */
class RinglySettingsStore(context: Context) {
    private val appContext = context.applicationContext

    private val securePrefs: SharedPreferences = createEncryptedPrefs()
    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyPairingUrl()
        migrateLegacyToV13()
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        return runCatching {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse { err ->
            Log.w(TAG, "EncryptedSharedPreferences fallback: ${err.message}")
            appContext.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun migrateLegacyPairingUrl() {
        val existing = securePrefs.getString(KEY_PASEO_URL, "").orEmpty()
        if (existing.isBlank()) {
            val legacy = plainPrefs.getString("pairing_url", "").orEmpty()
            if (legacy.isNotBlank()) {
                securePrefs.edit().putString(KEY_PASEO_URL, legacy).apply()
                plainPrefs.edit().remove("pairing_url").apply()
            }
        }
    }

    private fun migrateLegacyToV13() {
        if (plainPrefs.getBoolean(KEY_MIGRATED_V13, false)) return
        val hasOldKeys = plainPrefs.contains("phone_assistant_enabled") ||
            plainPrefs.contains("assistant_audio_enabled") ||
            plainPrefs.contains("gemini_api_enabled")
        val edit = plainPrefs.edit().putBoolean(KEY_MIGRATED_V13, true)
        if (hasOldKeys && !plainPrefs.contains(KEY_GEM_ASSISTANT_ENABLED)) {
            val anyOldEnabled = plainPrefs.getBoolean("phone_assistant_enabled", true) ||
                plainPrefs.getBoolean("assistant_audio_enabled", false) ||
                plainPrefs.getBoolean("gemini_api_enabled", false)
            edit.putBoolean(KEY_GEM_ASSISTANT_ENABLED, anyOldEnabled)
        }
        val oldPrio = plainPrefs.getString(KEY_PLATFORM_PRIORITY, null)
        if (!oldPrio.isNullOrBlank()) {
            edit.putString(KEY_PLATFORM_PRIORITY, VoicePlatformId.toCsv(VoicePlatformId.parseCsv(oldPrio)))
        }
        edit.remove("phone_assistant_enabled")
            .remove("assistant_audio_enabled")
            .remove("gemini_api_enabled")
            .remove("gemini_model")
            .remove("gemini_thinking")
            .apply()
        securePrefs.edit().remove("gemini_api_key").apply()
    }

    fun load(): PlatformSettings {
        val unifiedVitalsInterval = if (plainPrefs.contains(KEY_VITALS_INTERVAL)) {
            plainPrefs.getInt(KEY_VITALS_INTERVAL, 60)
        } else {
            plainPrefs.getInt(KEY_HR_INTERVAL, 60)
        }
        return PlatformSettings(
            paseoEnabled = plainPrefs.getBoolean(KEY_PASEO_ENABLED, true),
            geminiAssistantEnabled = plainPrefs.getBoolean(KEY_GEM_ASSISTANT_ENABLED, true),
            platformPriority = VoicePlatformId.parseCsv(plainPrefs.getString(KEY_PLATFORM_PRIORITY, null)),
            paseoPairingUrl = securePrefs.getString(KEY_PASEO_URL, "").orEmpty(),
            paseoModel = plainPrefs.getString(KEY_PASEO_MODEL, "auto").orEmpty().ifBlank { "auto" },
            paseoAccountId = plainPrefs.getString(KEY_PASEO_ACCOUNT, "auto").orEmpty().ifBlank { "auto" },
            paseoProjectPath = plainPrefs.getString(KEY_PASEO_PROJECT_PATH, "/").orEmpty().ifBlank { "/" },
            paseoAutoArchiveMin = plainPrefs.getInt(KEY_PASEO_AUTO_ARCHIVE_MIN, 30),
            paseoAutoArchiveAction = plainPrefs.getString(KEY_PASEO_AUTO_ARCHIVE_ACTION, "archive")
                .orEmpty().let { if (it == "delete") "delete" else "archive" },
            paseoThinkingLevel = plainPrefs.getString(KEY_PASEO_THINKING, "auto").orEmpty().ifBlank { "auto" },
            paseoTtsMode = TtsEngineMode.fromId(plainPrefs.getString(KEY_PASEO_TTS_MODE, TtsEngineMode.PHONE_NEURAL.id)),
            voiceLanguage = plainPrefs.getString(KEY_VOICE_LANG, "auto").orEmpty().ifBlank { "auto" },
            gemAccountId = plainPrefs.getString(KEY_GEM_ACCOUNT_ID, "auto").orEmpty().ifBlank { "auto" },
            gemModel = plainPrefs.getString(KEY_GEM_MODEL, "auto").orEmpty().ifBlank { "auto" },
            gemThinkingLevel = plainPrefs.getString(KEY_GEM_THINKING, "auto").orEmpty().ifBlank { "auto" },
            gemIdleResetMin = plainPrefs.getInt(KEY_GEM_IDLE_RESET_MIN, 30),
            micInputOrder = MicSourceId.parseCsv(plainPrefs.getString(KEY_MIC_INPUT_ORDER, null)),
            outputPolicy = SpeakPolicy.fromId(
                plainPrefs.getString(KEY_OUTPUT_POLICY, plainPrefs.getString(KEY_PASEO_SPEAK, SpeakPolicy.EARBUDS_ONLY.id)),
            ),
            holdVoiceEnabled = plainPrefs.getBoolean(KEY_HOLD_VOICE_ENABLED, true),
            holdStartAction = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_HOLD_START, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            holdEndAction = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_HOLD_END, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            tap1Action = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_TAP1, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            tap2Action = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_TAP2, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            tap3Action = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_TAP3, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            tap4Action = GestureAction.sanitizeTapAction(
                GestureAction.fromId(plainPrefs.getString(KEY_GESTURE_TAP4, null), GestureAction.TASKER_ONLY),
                GestureAction.TASKER_ONLY,
            ),
            tapsOnlyWhenLocked = plainPrefs.getBoolean(KEY_TAPS_ONLY_LOCKED, false),
            taskerBroadcastsEnabled = plainPrefs.getBoolean(KEY_TASKER_ENABLED, true),
            vitalsIntervalMin = unifiedVitalsInterval,
            hrIntervalMin = unifiedVitalsInterval,
            spo2IntervalMin = unifiedVitalsInterval,
            stepsSyncIntervalMin = plainPrefs.getInt(KEY_STEPS_INTERVAL, 30),
            autoHealthExportDaily = plainPrefs.getBoolean(KEY_AUTO_HC_DAILY, true),
            lastAutoHealthExportDate = plainPrefs.getString(KEY_LAST_AUTO_HC_DATE, "").orEmpty(),
            syncedUpdatedAt = plainPrefs.getLong(KEY_SYNCED_UPDATED_AT, 0L),
        )
    }

    fun save(settings: PlatformSettings) {
        securePrefs.edit()
            .putString(KEY_PASEO_URL, settings.paseoPairingUrl.trim())
            .apply()

        plainPrefs.edit()
            .putBoolean(KEY_PASEO_ENABLED, settings.paseoEnabled)
            .putBoolean(KEY_GEM_ASSISTANT_ENABLED, settings.geminiAssistantEnabled)
            .putString(KEY_PLATFORM_PRIORITY, VoicePlatformId.toCsv(settings.platformPriority))
            .putString(KEY_PASEO_MODEL, settings.paseoModel.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_ACCOUNT, settings.paseoAccountId.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_PROJECT_PATH, settings.paseoProjectPath.trim().ifBlank { "/" })
            .putInt(KEY_PASEO_AUTO_ARCHIVE_MIN, settings.paseoAutoArchiveMin.coerceIn(0, 10080))
            .putString(KEY_PASEO_AUTO_ARCHIVE_ACTION, if (settings.paseoAutoArchiveAction == "delete") "delete" else "archive")
            .putString(KEY_PASEO_THINKING, settings.paseoThinkingLevel.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_TTS_MODE, settings.paseoTtsMode.id)
            .putString(KEY_VOICE_LANG, settings.voiceLanguage.trim().ifBlank { "auto" })
            .putString(KEY_GEM_ACCOUNT_ID, settings.gemAccountId.trim().ifBlank { "auto" })
            .putString(KEY_GEM_MODEL, settings.gemModel.trim().ifBlank { "auto" })
            .putString(KEY_GEM_THINKING, settings.gemThinkingLevel.trim().ifBlank { "auto" })
            .putInt(KEY_GEM_IDLE_RESET_MIN, settings.gemIdleResetMin.coerceIn(0, 10080))
            .putString(KEY_MIC_INPUT_ORDER, MicSourceId.toCsv(settings.micInputOrder))
            .putString(KEY_OUTPUT_POLICY, settings.outputPolicy.id)
            .putBoolean(KEY_HOLD_VOICE_ENABLED, settings.holdVoiceEnabled)
            .putString(KEY_GESTURE_HOLD_START, settings.holdStartAction.id)
            .putString(KEY_GESTURE_HOLD_END, settings.holdEndAction.id)
            .putString(KEY_GESTURE_TAP1, settings.tap1Action.id)
            .putString(KEY_GESTURE_TAP2, settings.tap2Action.id)
            .putString(KEY_GESTURE_TAP3, settings.tap3Action.id)
            .putString(KEY_GESTURE_TAP4, settings.tap4Action.id)
            .putBoolean(KEY_TAPS_ONLY_LOCKED, settings.tapsOnlyWhenLocked)
            .putBoolean(KEY_TASKER_ENABLED, settings.taskerBroadcastsEnabled)
            .putInt(KEY_VITALS_INTERVAL, settings.vitalsIntervalMin.coerceIn(0, 1440))
            .putInt(KEY_HR_INTERVAL, settings.vitalsIntervalMin.coerceIn(0, 1440))
            .putInt(KEY_SPO2_INTERVAL, settings.vitalsIntervalMin.coerceIn(0, 1440))
            .putInt(KEY_STEPS_INTERVAL, settings.stepsSyncIntervalMin.coerceIn(0, 1440))
            .putBoolean(KEY_AUTO_HC_DAILY, settings.autoHealthExportDaily)
            .putString(KEY_LAST_AUTO_HC_DATE, settings.lastAutoHealthExportDate)
            .putLong(KEY_SYNCED_UPDATED_AT, settings.syncedUpdatedAt)
            .apply()
    }

    // --- Encrypted Gemini Assistant Accounts & Session Cursor ---

    fun loadGemAccounts(): List<GemAccountOption> {
        val raw = plainPrefs.getString(KEY_GEM_ACCOUNTS_META, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<GemAccountOption>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { GemAccountOption.fromJson(it) }?.let { out.add(it) }
        }
        return out
    }

    fun saveGemAccountsMeta(accounts: List<GemAccountOption>) {
        val arr = JSONArray()
        accounts.forEach { arr.put(it.toJson()) }
        plainPrefs.edit().putString(KEY_GEM_ACCOUNTS_META, arr.toString()).apply()
    }

    fun mergeRemoteGemAccounts(
        incoming: List<GemAccountOption>,
        cookiesById: Map<String, String>,
        statesById: Map<String, GemWebClient.GemSessionState>,
    ): List<GemAccountOption> {
        // Preserve any locally pasted accounts not overwritten by remote emails, and update matching accounts.
        val byEmail = LinkedHashMap<String, GemAccountOption>()
        for (existing in loadGemAccounts()) {
            if (existing.source == "local") {
                byEmail[existing.email.lowercase()] = existing
            }
        }
        val secEdit = securePrefs.edit()
        for (acc in incoming) {
            val key = acc.email.lowercase()
            byEmail[key] = acc
            cookiesById[acc.id]?.takeIf { it.isNotBlank() }?.let { secEdit.putString(cookieKey(acc.id), it) }
            statesById[acc.id]?.let { secEdit.putString(stateKey(acc.id), it.toJson().toString()) }
        }
        secEdit.apply()
        val merged = byEmail.values.toList()
        saveGemAccountsMeta(merged)
        return merged
    }

    fun upsertLocalGemAccount(cookie: String, state: GemWebClient.GemSessionState): Pair<GemAccountOption, List<GemAccountOption>> {
        val cleanEmail = state.email.trim().lowercase()
        val id = "local:${cleanEmail.replace(Regex("[^a-z0-9._-]+"), "_")}"
        val existing = loadGemAccounts().toMutableList()
        val idx = existing.indexOfFirst { it.email.equals(cleanEmail, ignoreCase = true) }
        val finalId = if (idx >= 0) existing[idx].id else id
        val record = GemAccountOption(
            id = finalId,
            email = cleanEmail,
            authuser = state.authuser,
            isDefault = existing.isEmpty() || (idx >= 0 && existing[idx].isDefault),
            source = if (idx >= 0) existing[idx].source else "local",
            models = state.availableModels,
        )
        if (idx >= 0) existing[idx] = record else existing.add(record)
        securePrefs.edit()
            .putString(cookieKey(finalId), cookie.trim())
            .putString(stateKey(finalId), state.toJson().toString())
            .apply()
        saveGemAccountsMeta(existing)
        return record to existing
    }

    fun getGemCookie(accountId: String): String =
        securePrefs.getString(cookieKey(accountId), "").orEmpty()

    fun saveGemCookie(accountId: String, cookie: String) {
        if (cookie.isBlank()) return
        securePrefs.edit().putString(cookieKey(accountId), cookie.trim()).apply()
    }

    fun getGemSessionState(accountId: String): GemWebClient.GemSessionState? {
        val raw = securePrefs.getString(stateKey(accountId), null) ?: return null
        return runCatching { GemWebClient.GemSessionState.fromJson(JSONObject(raw)) }.getOrNull()
    }

    fun saveGemSessionState(accountId: String, state: GemWebClient.GemSessionState) {
        securePrefs.edit().putString(stateKey(accountId), state.toJson().toString()).apply()
        val list = loadGemAccounts().map { acc ->
            if (acc.id == accountId) acc.copy(
                email = state.email.ifBlank { acc.email },
                authuser = state.authuser,
                models = if (state.availableModels.isNotEmpty()) state.availableModels else acc.models,
            ) else acc
        }
        saveGemAccountsMeta(list)
    }

    fun removeGemAccount(accountId: String): List<GemAccountOption> {
        val next = loadGemAccounts().filterNot { it.id == accountId }
        val normalized = if (next.isNotEmpty() && next.none { it.isDefault }) {
            next.mapIndexed { idx, acc -> if (idx == 0) acc.copy(isDefault = true) else acc }
        } else {
            next
        }
        securePrefs.edit()
            .remove(cookieKey(accountId))
            .remove(stateKey(accountId))
            .apply()
        saveGemAccountsMeta(normalized)
        return normalized
    }

    // --- Local Gem Skills & Remote MCP Servers (auth tokens encrypted in Android Keystore) ---

    fun loadGemSkills(): List<GemSkillRecord> {
        val raw = plainPrefs.getString(KEY_GEM_SKILLS_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<GemSkillRecord>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { GemSkillRecord.fromJson(it) }?.let { out.add(it) }
        }
        return out
    }

    fun saveGemSkills(skills: List<GemSkillRecord>) {
        val arr = JSONArray()
        skills.forEach { arr.put(it.toJson()) }
        plainPrefs.edit().putString(KEY_GEM_SKILLS_JSON, arr.toString()).apply()
    }

    fun loadGemMcps(): List<GemMcpServerRecord> {
        val raw = plainPrefs.getString(KEY_GEM_MCPS_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<GemMcpServerRecord>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { GemMcpServerRecord.fromJson(it) }?.let { out.add(it) }
        }
        return out
    }

    fun saveGemMcps(servers: List<GemMcpServerRecord>) {
        val arr = JSONArray()
        servers.forEach { arr.put(it.toJson()) }
        plainPrefs.edit().putString(KEY_GEM_MCPS_JSON, arr.toString()).apply()
    }

    fun getGemMcpAuthHeader(serverId: String): String =
        securePrefs.getString("gem_mcp_auth_$serverId", "").orEmpty()

    fun saveGemMcpAuthHeader(serverId: String, authHeader: String) {
        val edit = securePrefs.edit()
        if (authHeader.isBlank()) edit.remove("gem_mcp_auth_$serverId")
        else edit.putString("gem_mcp_auth_$serverId", authHeader.trim())
        edit.apply()
    }

    fun getGemActiveConversationId(): String = plainPrefs.getString(KEY_GEM_ACTIVE_CONV_ID, "").orEmpty()
    fun getGemActiveAccountId(): String = plainPrefs.getString(KEY_GEM_ACTIVE_ACC_ID, "").orEmpty()
    fun getGemActiveSourcePath(): String = plainPrefs.getString(KEY_GEM_ACTIVE_SOURCE_PATH, "/app").orEmpty().ifBlank { "/app" }
    fun getGemLastFinishedAtMs(): Long = plainPrefs.getLong(KEY_GEM_LAST_TURN_AT, 0L)

    fun saveGemActiveSession(
        conversationId: String,
        accountId: String,
        lastFinishedAtMs: Long,
        sourcePath: String = "/app",
    ) {
        plainPrefs.edit()
            .putString(KEY_GEM_ACTIVE_CONV_ID, conversationId)
            .putString(KEY_GEM_ACTIVE_ACC_ID, accountId)
            .putString(KEY_GEM_ACTIVE_SOURCE_PATH, sourcePath.ifBlank { "/app" })
            .putLong(KEY_GEM_LAST_TURN_AT, lastFinishedAtMs)
            .apply()
    }

    fun clearGemActiveSession() {
        plainPrefs.edit()
            .remove(KEY_GEM_ACTIVE_CONV_ID)
            .remove(KEY_GEM_ACTIVE_ACC_ID)
            .remove(KEY_GEM_ACTIVE_SOURCE_PATH)
            .putLong(KEY_GEM_LAST_TURN_AT, 0L)
            .apply()
    }

    private fun cookieKey(accountId: String): String = "gem_cookie_$accountId"
    private fun stateKey(accountId: String): String = "gem_state_$accountId"

    // --- Ring & Keep-Alive Metadata ---

    fun getRingAddress(): String? = plainPrefs.getString(KEY_RING_ADDR, null)
    fun setRingAddress(address: String) {
        plainPrefs.edit().putString(KEY_RING_ADDR, address).apply()
    }

    fun getLastVitalsMeasureAtMs(): Long = plainPrefs.getLong(KEY_LAST_VITALS_MEASURE_AT, 0L)
    fun setLastVitalsMeasureAtMs(tsMs: Long) {
        plainPrefs.edit().putLong(KEY_LAST_VITALS_MEASURE_AT, tsMs).apply()
    }

    fun getAutostartConfigured(): Boolean = plainPrefs.getBoolean(KEY_AUTOSTART_CONFIGURED, false)
    fun setAutostartConfigured(configured: Boolean) {
        plainPrefs.edit().putBoolean(KEY_AUTOSTART_CONFIGURED, configured).apply()
    }

    companion object {
        private const val TAG = "RinglySettingsStore"
        private const val SECURE_PREFS_NAME = "ringly_secure_prefs"
        private const val PLAIN_PREFS_NAME = "ringly_prefs"

        private const val KEY_PASEO_URL = "paseo_pairing_url"
        private const val KEY_PASEO_ENABLED = "paseo_enabled"
        private const val KEY_GEM_ASSISTANT_ENABLED = "gemini_assistant_enabled"
        private const val KEY_PLATFORM_PRIORITY = "platform_priority"
        private const val KEY_PASEO_MODEL = "paseo_model"
        private const val KEY_PASEO_ACCOUNT = "paseo_account_id"
        private const val KEY_PASEO_PROJECT_PATH = "paseo_project_path"
        private const val KEY_PASEO_AUTO_ARCHIVE_MIN = "paseo_auto_archive_min"
        private const val KEY_PASEO_AUTO_ARCHIVE_ACTION = "paseo_auto_archive_action"
        private const val KEY_PASEO_THINKING = "paseo_thinking"
        private const val KEY_PASEO_SPEAK = "paseo_speak"
        private const val KEY_PASEO_TTS_MODE = "paseo_tts_mode"
        private const val KEY_VOICE_LANG = "voice_language"
        private const val KEY_GEM_ACCOUNT_ID = "gem_account_id"
        private const val KEY_GEM_MODEL = "gem_model"
        private const val KEY_GEM_THINKING = "gem_thinking"
        private const val KEY_GEM_IDLE_RESET_MIN = "gem_idle_reset_min"
        private const val KEY_GEM_ACCOUNTS_META = "gem_accounts_meta"
        private const val KEY_GEM_SKILLS_JSON = "gem_skills_json"
        private const val KEY_GEM_MCPS_JSON = "gem_mcps_json"
        private const val KEY_GEM_ACTIVE_CONV_ID = "gem_active_conv_id"
        private const val KEY_GEM_ACTIVE_ACC_ID = "gem_active_acc_id"
        private const val KEY_GEM_ACTIVE_SOURCE_PATH = "gem_active_source_path"
        private const val KEY_GEM_LAST_TURN_AT = "gem_last_turn_at"
        private const val KEY_MIC_INPUT_ORDER = "mic_input_order"
        private const val KEY_OUTPUT_POLICY = "output_policy"
        private const val KEY_HOLD_VOICE_ENABLED = "hold_voice_enabled"
        private const val KEY_GESTURE_HOLD_START = "gesture_hold_start"
        private const val KEY_GESTURE_HOLD_END = "gesture_hold_end"
        private const val KEY_GESTURE_TAP1 = "gesture_tap1"
        private const val KEY_GESTURE_TAP2 = "gesture_tap2"
        private const val KEY_GESTURE_TAP3 = "gesture_tap3"
        private const val KEY_GESTURE_TAP4 = "gesture_tap4"
        private const val KEY_TAPS_ONLY_LOCKED = "taps_only_when_locked"
        private const val KEY_TASKER_ENABLED = "tasker_enabled"
        private const val KEY_VITALS_INTERVAL = "vitals_interval_min"
        private const val KEY_HR_INTERVAL = "hr_interval_min"
        private const val KEY_SPO2_INTERVAL = "spo2_interval_min"
        private const val KEY_STEPS_INTERVAL = "steps_interval_min"
        private const val KEY_AUTO_HC_DAILY = "auto_hc_daily"
        private const val KEY_LAST_AUTO_HC_DATE = "last_auto_hc_date"
        private const val KEY_SYNCED_UPDATED_AT = "synced_updated_at"
        private const val KEY_RING_ADDR = "ring_address"
        private const val KEY_LAST_VITALS_MEASURE_AT = "last_vitals_measure_at"
        private const val KEY_AUTOSTART_CONFIGURED = "autostart_configured"
        private const val KEY_MIGRATED_V13 = "migrated_v13"

        val DEFAULT_GEM_MODELS = listOf(
            GemWebClient.GemModelInfo("auto", "Auto", "Automatic Gemini Web model", "MODE_CATEGORY_AUTO"),
            GemWebClient.GemModelInfo("fast", "Fast", "Fast everyday responses", "MODE_CATEGORY_FAST"),
            GemWebClient.GemModelInfo("thinking", "Thinking", "Reasoning & complex queries", "MODE_CATEGORY_THINKING"),
            GemWebClient.GemModelInfo("pro", "Pro", "Advanced Pro model", "MODE_CATEGORY_PRO"),
            GemWebClient.GemModelInfo("ultra", "Ultra", "Highest capability Ultra model", "MODE_CATEGORY_ULTRA"),
        )

        val DEFAULT_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto"),
            ThinkingOption("low", "Low"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High"),
            ThinkingOption("xhigh", "XHigh"),
        )

        val GEM_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto (Default)"),
            ThinkingOption("low", "Low (Standard)"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High (Extended)"),
            ThinkingOption("deep", "Deep Think"),
        )

        val INTERVAL_OPTIONS_MIN = listOf(0, 15, 30, 60, 120, 240, 360)
        val AUTO_ARCHIVE_OPTIONS_MIN = listOf(0, 5, 15, 30, 60, 180, 720, 1440)
    }
}
