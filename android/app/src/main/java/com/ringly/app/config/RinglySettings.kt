package com.ringly.app.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SpeakPolicy(val id: String, val label: String) {
    EARBUDS_ONLY("earbuds", "Earbuds Only"),
    ALWAYS("always", "Always (Earbuds, Speaker fallback)"),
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

enum class MicSourceId(val id: String, val label: String, val detail: String) {
    RING("ring", "Smart Ring Mic", "SR116 onboard mic (auto-falls back if blocked)"),
    EARBUDS("earbuds", "Earbuds Mic", "Bluetooth / wired headset (only if mic detected)"),
    PHONE("phone", "Phone Mic", "Built-in phone microphone");

    companion object {
        val DEFAULT_ORDER: List<MicSourceId> = listOf(RING, EARBUDS, PHONE)

        fun fromId(id: String?): MicSourceId? = entries.firstOrNull { it.id == id }

        fun normalize(list: List<MicSourceId>): List<MicSourceId> {
            val out = ArrayList<MicSourceId>(3)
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
    SWITCH_PASEO_HOST("switch_paseo_host", "Switch Paseo Host"),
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

data class PermissionModeOption(
    val id: String,
    val label: String,
    val isFullAccess: Boolean = false,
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
    val modeOptions: List<PermissionModeOption> = emptyList(),
)

/**
 * One configured Paseo host in Ringly. Users can add unlimited Paseo hosts (e.g. MacBook via
 * Paseo Relay, on-phone Paseolly daemon at 127.0.0.1:6767, home server, etc.) and keep them
 * connected simultaneously. Pairing URLs and passwords live encrypted in Android Keystore.
 */
data class PaseoHostProfile(
    val id: String,
    val name: String,
    val pairingUrl: String = "",
    val password: String = "",
    val discoveredHostname: String = "",
    val paseoModel: String = "auto",
    val paseoAccountId: String = "auto",
    val paseoProjectPath: String = "/",
    val paseoAutoArchiveMin: Int = 30,
    val paseoAutoArchiveAction: String = "archive", // "archive" or "delete"
    val paseoThinkingLevel: String = "auto",
    val paseoPermissionMode: String = "full_access",
    val paseoTtsMode: TtsEngineMode = TtsEngineMode.PHONE_NEURAL,
) {
    fun isLoopbackEndpoint(): Boolean {
        val u = pairingUrl.trim().lowercase()
        return u.contains("127.0.0.1") || u.contains("://localhost") || u.startsWith("localhost:")
    }

    fun toMetaJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("discoveredHostname", discoveredHostname)
        .put("paseoModel", paseoModel)
        .put("paseoAccountId", paseoAccountId)
        .put("paseoProjectPath", paseoProjectPath)
        .put("paseoAutoArchiveMin", paseoAutoArchiveMin)
        .put("paseoAutoArchiveAction", if (paseoAutoArchiveAction == "delete") "delete" else "archive")
        .put("paseoThinkingLevel", paseoThinkingLevel)
        .put("paseoPermissionMode", paseoPermissionMode.ifBlank { "full_access" })
        .put("paseoTtsMode", paseoTtsMode.id)

    companion object {
        fun fromMetaJson(o: JSONObject, pairingUrl: String, password: String): PaseoHostProfile? {
            val id = o.optString("id", "").trim()
            val discovered = o.optString("discoveredHostname", "").trim()
            val rawName = o.optString("name", "").trim()
            val name = discovered.ifBlank { rawName }
            if (id.isEmpty() || name.isEmpty()) return null
            // Preserve legacy loopback URL if migrating an existing v2.0/v2.1 host entry to connect to Paseolly.
            val wasLegacyLocal = o.optBoolean("isLocalDaemon", false)
            val resolvedUrl = if (pairingUrl.isBlank() && wasLegacyLocal) "ws://127.0.0.1:6767/ws" else pairingUrl
            return PaseoHostProfile(
                id = id,
                name = name,
                pairingUrl = resolvedUrl,
                password = password,
                discoveredHostname = discovered,
                paseoModel = o.optString("paseoModel", "auto").ifBlank { "auto" },
                paseoAccountId = o.optString("paseoAccountId", "auto").ifBlank { "auto" },
                paseoProjectPath = o.optString("paseoProjectPath", "/").ifBlank { "/" },
                paseoAutoArchiveMin = o.optInt("paseoAutoArchiveMin", 30).coerceIn(0, 10080),
                paseoAutoArchiveAction = if (o.optString("paseoAutoArchiveAction") == "delete") "delete" else "archive",
                paseoThinkingLevel = o.optString("paseoThinkingLevel", "auto").ifBlank { "auto" },
                paseoPermissionMode = o.optString("paseoPermissionMode", "full_access").ifBlank { "full_access" },
                paseoTtsMode = TtsEngineMode.fromId(o.optString("paseoTtsMode", TtsEngineMode.PHONE_NEURAL.id)),
            )
        }
    }
}

data class PlatformSettings(
    // Unlimited Paseo hosts connected simultaneously (including 0 hosts); activePaseoHostId chooses which receives Hold-to-Talk.
    val paseoHosts: List<PaseoHostProfile> = emptyList(),
    val activePaseoHostId: String = "",

    // Global audio & language preferences
    val voiceLanguage: String = "auto",
    val micInputOrder: List<MicSourceId> = MicSourceId.DEFAULT_ORDER,
    val outputPolicy: SpeakPolicy = SpeakPolicy.EARBUDS_ONLY,

    // Ring gestures & Tasker (Hold Voice routes to active Paseo host; all gesture slots default to Tasker)
    val holdVoiceEnabled: Boolean = true,
    val holdStartAction: GestureAction = GestureAction.TASKER_ONLY,
    val holdEndAction: GestureAction = GestureAction.TASKER_ONLY,
    val tap1Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap2Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap3Action: GestureAction = GestureAction.TASKER_ONLY,
    val tap4Action: GestureAction = GestureAction.TASKER_ONLY,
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
    fun activeHostOrNull(): PaseoHostProfile? =
        paseoHosts.firstOrNull { it.id == activePaseoHostId } ?: paseoHosts.firstOrNull()

    fun hostById(hostId: String): PaseoHostProfile? =
        paseoHosts.firstOrNull { it.id == hostId }

    fun withHostUpdated(hostId: String, transform: (PaseoHostProfile) -> PaseoHostProfile): PlatformSettings {
        val updated = paseoHosts.map { if (it.id == hostId) transform(it) else it }
        return copy(paseoHosts = updated)
    }

    fun withActiveHostUpdated(transform: (PaseoHostProfile) -> PaseoHostProfile): PlatformSettings {
        val id = activeHostOrNull()?.id ?: return this
        return withHostUpdated(id, transform)
    }

    fun nextHostAfter(currentId: String = activeHostOrNull()?.id.orEmpty()): PaseoHostProfile? {
        if (paseoHosts.isEmpty()) return null
        val idx = paseoHosts.indexOfFirst { it.id == currentId }
        val nextIdx = if (idx < 0) 0 else (idx + 1) % paseoHosts.size
        return paseoHosts[nextIdx]
    }
}

/**
 * Local encrypted preferences store (Android Keystore AES256-GCM).
 * Zero credentials are ever bundled in source code or logged.
 */
class RinglySettingsStore(private val context: Context) {
    private val plainPrefs: SharedPreferences =
        context.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse { err ->
            Log.w(TAG, "EncryptedSharedPreferences fallback: ${err.message}")
            context.getSharedPreferences("${SECURE_PREFS_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    fun load(): PlatformSettings {
        val unifiedVitalsInterval = if (plainPrefs.contains(KEY_VITALS_INTERVAL)) {
            plainPrefs.getInt(KEY_VITALS_INTERVAL, 60)
        } else {
            plainPrefs.getInt(KEY_HR_INTERVAL, 60)
        }

        val hasSavedHostsMeta = plainPrefs.contains(KEY_PASEO_HOSTS_META)
        var hosts = loadHostsInternal()
        if (!hasSavedHostsMeta && hosts.isEmpty()) {
            val legacyUrl = securePrefs.getString(KEY_PASEO_URL, "").orEmpty().trim()
            if (legacyUrl.isNotEmpty()) {
                val primary = PaseoHostProfile(
                    id = DEFAULT_REMOTE_HOST_ID,
                    name = "Paseo Host",
                    pairingUrl = legacyUrl,
                    password = "",
                    paseoModel = plainPrefs.getString(KEY_PASEO_MODEL, "auto").orEmpty().ifBlank { "auto" },
                    paseoAccountId = plainPrefs.getString(KEY_PASEO_ACCOUNT, "auto").orEmpty().ifBlank { "auto" },
                    paseoProjectPath = plainPrefs.getString(KEY_PASEO_PROJECT_PATH, "/").orEmpty().ifBlank { "/" },
                    paseoAutoArchiveMin = plainPrefs.getInt(KEY_PASEO_AUTO_ARCHIVE_MIN, 30),
                    paseoAutoArchiveAction = plainPrefs.getString(KEY_PASEO_AUTO_ARCHIVE_ACTION, "archive")
                        .orEmpty().let { if (it == "delete") "delete" else "archive" },
                    paseoThinkingLevel = plainPrefs.getString(KEY_PASEO_THINKING, "auto").orEmpty().ifBlank { "auto" },
                    paseoTtsMode = TtsEngineMode.fromId(plainPrefs.getString(KEY_PASEO_TTS_MODE, TtsEngineMode.PHONE_NEURAL.id)),
                )
                hosts = listOf(primary)
            }
        }

        val savedActiveId = plainPrefs.getString(KEY_ACTIVE_HOST_ID, "").orEmpty()
        val activeId = when {
            hosts.any { it.id == savedActiveId } -> savedActiveId
            hosts.isNotEmpty() -> hosts.first().id
            else -> ""
        }

        return PlatformSettings(
            paseoHosts = hosts,
            activePaseoHostId = activeId,
            voiceLanguage = plainPrefs.getString(KEY_VOICE_LANG, "auto").orEmpty().ifBlank { "auto" },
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
        val hosts = settings.paseoHosts
        val active = hosts.firstOrNull { it.id == settings.activePaseoHostId } ?: hosts.firstOrNull()

        // Store all host URLs & passwords encrypted in Android Keystore.
        val secEdit = securePrefs.edit()
        val metaArr = JSONArray()
        for (h in hosts) {
            metaArr.put(h.toMetaJson())
            secEdit.putString(hostUrlKey(h.id), h.pairingUrl.trim())
            secEdit.putString(hostPwKey(h.id), h.password.trim())
        }
        secEdit.putString(KEY_PASEO_URL, active?.pairingUrl?.trim().orEmpty())
        secEdit.apply()

        plainPrefs.edit()
            .putString(KEY_PASEO_HOSTS_META, metaArr.toString())
            .putString(KEY_ACTIVE_HOST_ID, active?.id.orEmpty())
            .putString(KEY_VOICE_LANG, settings.voiceLanguage.trim().ifBlank { "auto" })
            .putString(KEY_MIC_INPUT_ORDER, MicSourceId.toCsv(settings.micInputOrder))
            .putString(KEY_OUTPUT_POLICY, settings.outputPolicy.id)
            .putBoolean(KEY_HOLD_VOICE_ENABLED, settings.holdVoiceEnabled)
            .putString(KEY_GESTURE_HOLD_START, settings.holdStartAction.id)
            .putString(KEY_GESTURE_HOLD_END, settings.holdEndAction.id)
            .putString(KEY_GESTURE_TAP1, settings.tap1Action.id)
            .putString(KEY_GESTURE_TAP2, settings.tap2Action.id)
            .putString(KEY_GESTURE_TAP3, settings.tap3Action.id)
            .putString(KEY_GESTURE_TAP4, settings.tap4Action.id)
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

    fun deleteHostSecrets(hostId: String) {
        securePrefs.edit()
            .remove(hostUrlKey(hostId))
            .remove(hostPwKey(hostId))
            .apply()
    }

    private fun loadHostsInternal(): List<PaseoHostProfile> {
        val raw = plainPrefs.getString(KEY_PASEO_HOSTS_META, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PaseoHostProfile>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            val url = securePrefs.getString(hostUrlKey(id), "").orEmpty()
            val pw = securePrefs.getString(hostPwKey(id), "").orEmpty()
            PaseoHostProfile.fromMetaJson(o, url, pw)?.let { out.add(it) }
        }
        return out
    }

    private fun hostUrlKey(hostId: String): String = "host_url_$hostId"
    private fun hostPwKey(hostId: String): String = "host_pw_$hostId"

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

        const val DEFAULT_REMOTE_HOST_ID = "primary_remote"

        fun newHostId(): String = "host_${UUID.randomUUID().toString().replace("-", "").take(10)}"

        private const val KEY_PASEO_HOSTS_META = "paseo_hosts_meta"
        private const val KEY_ACTIVE_HOST_ID = "active_paseo_host_id"

        // Legacy single-host keys kept for automatic one-time migration
        private const val KEY_PASEO_URL = "paseo_pairing_url"
        private const val KEY_PASEO_MODEL = "paseo_model"
        private const val KEY_PASEO_ACCOUNT = "paseo_account_id"
        private const val KEY_PASEO_PROJECT_PATH = "paseo_project_path"
        private const val KEY_PASEO_AUTO_ARCHIVE_MIN = "paseo_auto_archive_min"
        private const val KEY_PASEO_AUTO_ARCHIVE_ACTION = "paseo_auto_archive_action"
        private const val KEY_PASEO_THINKING = "paseo_thinking"
        private const val KEY_PASEO_SPEAK = "paseo_speak"
        private const val KEY_PASEO_TTS_MODE = "paseo_tts_mode"

        private const val KEY_VOICE_LANG = "voice_language"
        private const val KEY_MIC_INPUT_ORDER = "mic_input_order"
        private const val KEY_OUTPUT_POLICY = "output_policy"
        private const val KEY_HOLD_VOICE_ENABLED = "hold_voice_enabled"
        private const val KEY_GESTURE_HOLD_START = "gesture_hold_start"
        private const val KEY_GESTURE_HOLD_END = "gesture_hold_end"
        private const val KEY_GESTURE_TAP1 = "gesture_tap1"
        private const val KEY_GESTURE_TAP2 = "gesture_tap2"
        private const val KEY_GESTURE_TAP3 = "gesture_tap3"
        private const val KEY_GESTURE_TAP4 = "gesture_tap4"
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

        val DEFAULT_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto"),
            ThinkingOption("low", "Low"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High"),
            ThinkingOption("xhigh", "XHigh"),
        )

        val DEFAULT_PERMISSION_MODE_OPTIONS = listOf(
            PermissionModeOption("full_access", "Full access", isFullAccess = true),
        )

        val INTERVAL_OPTIONS_MIN = listOf(0, 15, 30, 60, 120, 240, 360)
        val AUTO_ARCHIVE_OPTIONS_MIN = listOf(0, 5, 15, 30, 60, 180, 720, 1440)
    }
}
