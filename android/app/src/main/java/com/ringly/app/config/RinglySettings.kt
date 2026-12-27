package com.ringly.app.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class SpeakPolicy(val id: String, val label: String) {
    ALWAYS("always", "Always (Earbuds, Speaker fallback)"),
    EARBUDS_ONLY("earbuds", "Earbuds Only"),
    NEVER("never", "Never (Silent)");

    companion object {
        fun fromId(id: String?): SpeakPolicy = entries.firstOrNull { it.id == id } ?: EARBUDS_ONLY
    }
}

enum class TtsEngineMode(val id: String, val label: String) {
    PHONE_NEURAL("phone_neural", "Phone Neural TTS (IT / EN, fast)"),
    PASEO_SERVER("paseo_server", "Paseo Mac TTS (Kokoro)");

    companion object {
        fun fromId(id: String?): TtsEngineMode = entries.firstOrNull { it.id == id } ?: PHONE_NEURAL
    }
}

enum class VoicePlatformId(val id: String, val label: String, val subtitle: String) {
    PASEO("paseo", "Paseo Relay", "Mac agents + native tools via E2EE"),
    PHONE_ASSISTANT("phone_assistant", "Assistant", "Live Gemini voice overlay (Activity.showAssist)"),
    GEMINI_API("gemini_api", "Gemini API", "Direct multimodal API + Phone Neural TTS");

    companion object {
        val DEFAULT_ORDER = listOf(PASEO, PHONE_ASSISTANT, GEMINI_API)
        fun fromId(id: String?): VoicePlatformId? = when (id) {
            "assistant_audio" -> PHONE_ASSISTANT
            else -> entries.firstOrNull { it.id == id }
        }
        fun normalize(list: List<VoicePlatformId>): List<VoicePlatformId> {
            val out = ArrayList<VoicePlatformId>()
            list.forEach { if (it !in out) out.add(it) }
            DEFAULT_ORDER.forEach { if (it !in out) out.add(it) }
            return out
        }

        fun parseCsv(csv: String?): List<VoicePlatformId> {
            if (csv.isNullOrBlank()) return DEFAULT_ORDER
            return normalize(csv.split(",").mapNotNull { fromId(it.trim()) })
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
    PASEO_PTT("paseo_ptt", "Voice Assistant (Priority Order)"),
    GEMINI_VOICE("gemini_voice", "Direct Gemini API"),
    SYSTEM_ASSISTANT("system_assistant", "Assistant"),
    MEDIA_PLAY_PAUSE("media_play_pause", "Media Play / Pause"),
    MEDIA_NEXT("media_next", "Media Next Track"),
    MEDIA_PREV("media_prev", "Media Previous Track"),
    READ_STATUS("read_status", "Speak Ring Battery & Steps"),
    TASKER_ONLY("tasker_only", "Tasker Intent Only"),
    NONE("none", "Disabled");

    companion object {
        val TAP_ACTIONS: List<GestureAction> = listOf(
            MEDIA_PLAY_PAUSE,
            MEDIA_NEXT,
            MEDIA_PREV,
            READ_STATUS,
            TASKER_ONLY,
            NONE,
        )

        fun fromId(id: String?, fallback: GestureAction): GestureAction =
            entries.firstOrNull { it.id == id } ?: fallback

        fun sanitizeTapAction(action: GestureAction, fallback: GestureAction): GestureAction =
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

data class PlatformSettings(
    // 3 Voice Platforms: independent switches + priority order
    val paseoEnabled: Boolean = true,
    val phoneAssistantEnabled: Boolean = true,
    val geminiApiEnabled: Boolean = true,
    val platformPriority: List<VoicePlatformId> = VoicePlatformId.DEFAULT_ORDER,

    // Paseo config (pairingUrl encrypted locally only)
    val paseoPairingUrl: String = "",
    val paseoModel: String = "auto",
    val paseoAccountId: String = "auto",
    val paseoProjectPath: String = "/",
    val paseoAutoArchiveMin: Int = 30,
    val paseoAutoArchiveAction: String = "archive", // "archive" or "delete"
    val paseoThinkingLevel: String = "auto",
    val paseoTtsMode: TtsEngineMode = TtsEngineMode.PHONE_NEURAL,
    val voiceLanguage: String = "auto", // auto, it, en

    // Gemini API config (apiKey encrypted locally only)
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-4-neon",
    val geminiThinkingLevel: String = "auto",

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
    // Single unified vitals interval covers both Heart Rate & Blood Oxygen (mirrored to hr/spo2 for sync compat).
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
        VoicePlatformId.PHONE_ASSISTANT -> phoneAssistantEnabled
        VoicePlatformId.GEMINI_API -> geminiApiEnabled
    }
}

/**
 * Local encrypted preferences store (Android Keystore AES256-GCM).
 * Zero credentials are ever bundled in source code or sent to Paseo.
 */
class RinglySettingsStore(context: Context) {
    private val appContext = context.applicationContext

    private val securePrefs: SharedPreferences = createEncryptedPrefs()
    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyPairingUrl()
        migrateLegacyAssistantAudio()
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

    private fun migrateLegacyAssistantAudio() {
        if (!plainPrefs.contains("assistant_audio_enabled")) return
        // Promote v1.2.21-22 Assistant Audio state and rank into the unified Assistant slot once.
        val audioEnabled = plainPrefs.getBoolean("assistant_audio_enabled", false)
        val prevAsstEnabled = plainPrefs.getBoolean(KEY_PHONE_ASST_ENABLED, true)
        val oldCsv = plainPrefs.getString(KEY_PLATFORM_PRIORITY, null).orEmpty()
        val migratedPriority = if (oldCsv.contains("assistant_audio")) {
            val tokens = oldCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() && it != "phone_assistant" }
                .map { if (it == "assistant_audio") "phone_assistant" else it }
            VoicePlatformId.toCsv(tokens.mapNotNull { VoicePlatformId.fromId(it) })
        } else {
            null
        }
        plainPrefs.edit().apply {
            putBoolean(KEY_PHONE_ASST_ENABLED, audioEnabled || prevAsstEnabled)
            if (migratedPriority != null) putString(KEY_PLATFORM_PRIORITY, migratedPriority)
            remove("assistant_audio_enabled")
        }.apply()
    }

    fun load(): PlatformSettings {
        val savedGemModel = plainPrefs.getString(KEY_GEMINI_MODEL, "gemini-4-neon").orEmpty()
            .let {
                when {
                    it.isBlank() || it == "gemini-2.0-flash" || it == "gemini-2.5-pro" -> "gemini-4-neon"
                    it == "gemini-helium" -> "gemini-4-helium"
                    else -> it
                }
            }
        val unifiedVitalsInterval = if (plainPrefs.contains(KEY_VITALS_INTERVAL)) {
            plainPrefs.getInt(KEY_VITALS_INTERVAL, 60)
        } else {
            plainPrefs.getInt(KEY_HR_INTERVAL, 60)
        }
        return PlatformSettings(
            paseoEnabled = plainPrefs.getBoolean(KEY_PASEO_ENABLED, true),
            phoneAssistantEnabled = plainPrefs.getBoolean(KEY_PHONE_ASST_ENABLED, true),
            geminiApiEnabled = plainPrefs.getBoolean(KEY_GEMINI_API_ENABLED, true),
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
            geminiApiKey = securePrefs.getString(KEY_GEMINI_API_KEY, "").orEmpty(),
            geminiModel = savedGemModel,
            geminiThinkingLevel = plainPrefs.getString(KEY_GEMINI_THINKING, "auto").orEmpty().ifBlank { "auto" },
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
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey.trim())
            .apply()

        plainPrefs.edit()
            .putBoolean(KEY_PASEO_ENABLED, settings.paseoEnabled)
            .putBoolean(KEY_PHONE_ASST_ENABLED, settings.phoneAssistantEnabled)
            .putBoolean(KEY_GEMINI_API_ENABLED, settings.geminiApiEnabled)
            .putString(KEY_PLATFORM_PRIORITY, VoicePlatformId.toCsv(settings.platformPriority))
            .putString(KEY_PASEO_MODEL, settings.paseoModel.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_ACCOUNT, settings.paseoAccountId.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_PROJECT_PATH, settings.paseoProjectPath.trim().ifBlank { "/" })
            .putInt(KEY_PASEO_AUTO_ARCHIVE_MIN, settings.paseoAutoArchiveMin.coerceIn(0, 10080))
            .putString(KEY_PASEO_AUTO_ARCHIVE_ACTION, if (settings.paseoAutoArchiveAction == "delete") "delete" else "archive")
            .putString(KEY_PASEO_THINKING, settings.paseoThinkingLevel.trim().ifBlank { "auto" })
            .putString(KEY_PASEO_TTS_MODE, settings.paseoTtsMode.id)
            .putString(KEY_VOICE_LANG, settings.voiceLanguage)
            .putString(KEY_GEMINI_MODEL, settings.geminiModel.trim().ifBlank { "gemini-4-neon" })
            .putString(KEY_GEMINI_THINKING, settings.geminiThinkingLevel.trim().ifBlank { "auto" })
            .putString(KEY_MIC_INPUT_ORDER, MicSourceId.toCsv(settings.micInputOrder))
            .putString(KEY_OUTPUT_POLICY, settings.outputPolicy.id)
            .putString(KEY_PASEO_SPEAK, settings.outputPolicy.id)
            .putBoolean(KEY_HOLD_VOICE_ENABLED, settings.holdVoiceEnabled)
            .putString(KEY_GESTURE_HOLD_START, settings.holdStartAction.id)
            .putString(KEY_GESTURE_HOLD_END, settings.holdEndAction.id)
            .putString(KEY_GESTURE_TAP1, settings.tap1Action.id)
            .putString(KEY_GESTURE_TAP2, settings.tap2Action.id)
            .putString(KEY_GESTURE_TAP3, settings.tap3Action.id)
            .putString(KEY_GESTURE_TAP4, settings.tap4Action.id)
            .putBoolean(KEY_TAPS_ONLY_LOCKED, settings.tapsOnlyWhenLocked)
            .putBoolean(KEY_TASKER_ENABLED, settings.taskerBroadcastsEnabled)
            .putInt(KEY_VITALS_INTERVAL, settings.vitalsIntervalMin)
            .putInt(KEY_HR_INTERVAL, settings.vitalsIntervalMin)
            .putInt(KEY_SPO2_INTERVAL, settings.vitalsIntervalMin)
            .putInt(KEY_STEPS_INTERVAL, settings.stepsSyncIntervalMin)
            .putBoolean(KEY_AUTO_HC_DAILY, settings.autoHealthExportDaily)
            .putString(KEY_LAST_AUTO_HC_DATE, settings.lastAutoHealthExportDate)
            .putLong(KEY_SYNCED_UPDATED_AT, settings.syncedUpdatedAt)
            .apply()
    }

    fun getRingAddress(): String? = plainPrefs.getString(KEY_RING_ADDRESS, null)
    fun setRingAddress(address: String) {
        plainPrefs.edit().putString(KEY_RING_ADDRESS, address).apply()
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
        private const val SECURE_PREFS_NAME = "ringly_secure_creds"
        private const val PLAIN_PREFS_NAME = "ringly_prefs"

        private const val KEY_PASEO_URL = "paseo_pairing_url"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_PASEO_ENABLED = "paseo_enabled"
        private const val KEY_PHONE_ASST_ENABLED = "phone_assistant_enabled"
        private const val KEY_GEMINI_API_ENABLED = "gemini_api_enabled"
        private const val KEY_PLATFORM_PRIORITY = "platform_priority"
        private const val KEY_PASEO_MODEL = "paseo_model"
        private const val KEY_PASEO_ACCOUNT = "paseo_account_id"
        private const val KEY_PASEO_PROJECT_PATH = "paseo_project_path"
        private const val KEY_PASEO_AUTO_ARCHIVE_MIN = "paseo_auto_archive_min"
        private const val KEY_PASEO_AUTO_ARCHIVE_ACTION = "paseo_auto_archive_action"
        private const val KEY_PASEO_THINKING = "paseo_thinking_level"
        private const val KEY_PASEO_SPEAK = "paseo_speak_policy"
        private const val KEY_PASEO_TTS_MODE = "paseo_tts_mode"
        private const val KEY_VOICE_LANG = "voice_language"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_GEMINI_THINKING = "gemini_thinking_level"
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
        private const val KEY_TASKER_ENABLED = "tasker_broadcasts_enabled"
        private const val KEY_VITALS_INTERVAL = "vitals_interval_min"
        private const val KEY_HR_INTERVAL = "hr_interval_min"
        private const val KEY_SPO2_INTERVAL = "spo2_interval_min"
        private const val KEY_STEPS_INTERVAL = "steps_sync_interval_min"
        private const val KEY_AUTO_HC_DAILY = "auto_hc_daily"
        private const val KEY_LAST_AUTO_HC_DATE = "last_auto_hc_date"
        private const val KEY_LAST_VITALS_MEASURE_AT = "last_vitals_measure_at_ms"
        private const val KEY_SYNCED_UPDATED_AT = "synced_updated_at"
        private const val KEY_RING_ADDRESS = "ring_address"
        private const val KEY_AUTOSTART_CONFIGURED = "autostart_configured"

        val DEFAULT_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto"),
            ThinkingOption("low", "Low"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High"),
            ThinkingOption("xhigh", "Extra High"),
        )

        val GEMINI_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto"),
            ThinkingOption("minimal", "Off / Minimal"),
            ThinkingOption("low", "Low"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High"),
            ThinkingOption("xhigh", "Extra High"),
        )

        val DEFAULT_GEMINI_MODELS = listOf(
            "gemini-4-neon",
            "gemini-4-carbon",
            "gemini-4-hydrogen",
            "gemini-4-helium",
            "gemini-3.8-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-pro-preview",
            "gemini-3.1-flash-lite",
            "gemini-3-flash-preview",
            "gemini-flash-latest",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
        )

        val INTERVAL_OPTIONS_MIN = listOf(0, 15, 30, 60, 120, 240)
        val AUTO_ARCHIVE_OPTIONS_MIN = listOf(0, 5, 15, 30, 60, 120, 360, 720, 1440)
    }
}
