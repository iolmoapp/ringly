package com.ringly.app.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ringly.app.daemon.LocalPaseoDaemonManager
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

/**
 * One configured Paseo host in Ringly. Users can add unlimited Paseo hosts (e.g. MacBook via
 * Paseo Relay, embedded on-phone Paseo daemon on 127.0.0.1:6767, home server, etc.).
 * Pairing URLs and passwords are persisted encrypted in Android Keystore (AES256-GCM).
 */
data class PaseoHostProfile(
    val id: String,
    val name: String,
    val pairingUrl: String = "",
    val password: String = "",
    val isLocalDaemon: Boolean = false,
    val userRenamed: Boolean = false,
    val discoveredHostname: String = "",
    val paseoModel: String = "auto",
    val paseoAccountId: String = "auto",
    val paseoProjectPath: String = "/",
    val paseoAutoArchiveMin: Int = 30,
    val paseoAutoArchiveAction: String = "archive", // "archive" or "delete"
    val paseoThinkingLevel: String = "auto",
    val paseoTtsMode: TtsEngineMode = TtsEngineMode.PHONE_NEURAL,
) {
    fun toMetaJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("isLocalDaemon", isLocalDaemon)
        .put("userRenamed", userRenamed)
        .put("discoveredHostname", discoveredHostname)
        .put("paseoModel", paseoModel)
        .put("paseoAccountId", paseoAccountId)
        .put("paseoProjectPath", paseoProjectPath)
        .put("paseoAutoArchiveMin", paseoAutoArchiveMin)
        .put("paseoAutoArchiveAction", if (paseoAutoArchiveAction == "delete") "delete" else "archive")
        .put("paseoThinkingLevel", paseoThinkingLevel)
        .put("paseoTtsMode", paseoTtsMode.id)

    companion object {
        fun fromMetaJson(o: JSONObject, pairingUrl: String, password: String): PaseoHostProfile? {
            val id = o.optString("id", "").trim()
            val name = o.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val isLocal = o.optBoolean("isLocalDaemon", id == RinglySettingsStore.LOCAL_HOST_ID)
            return PaseoHostProfile(
                id = id,
                name = name,
                pairingUrl = if (isLocal) LocalPaseoDaemonManager.LOOPBACK_WS_URL else pairingUrl,
                password = password,
                isLocalDaemon = isLocal,
                userRenamed = o.optBoolean("userRenamed", false),
                discoveredHostname = o.optString("discoveredHostname", "").trim(),
                paseoModel = o.optString("paseoModel", "auto").ifBlank { "auto" },
                paseoAccountId = o.optString("paseoAccountId", "auto").ifBlank { "auto" },
                paseoProjectPath = o.optString("paseoProjectPath", "/").ifBlank { "/" },
                paseoAutoArchiveMin = o.optInt("paseoAutoArchiveMin", 30).coerceIn(0, 10080),
                paseoAutoArchiveAction = if (o.optString("paseoAutoArchiveAction") == "delete") "delete" else "archive",
                paseoThinkingLevel = o.optString("paseoThinkingLevel", "auto").ifBlank { "auto" },
                paseoTtsMode = TtsEngineMode.fromId(o.optString("paseoTtsMode", TtsEngineMode.PHONE_NEURAL.id)),
            )
        }
    }
}

data class PlatformSettings(
    // Unlimited Paseo hosts connected simultaneously; activePaseoHostId chooses which receives Hold-to-Talk.
    val paseoHosts: List<PaseoHostProfile> = listOf(
        PaseoHostProfile(id = RinglySettingsStore.DEFAULT_REMOTE_HOST_ID, name = "Paseo Host"),
        PaseoHostProfile(
            id = RinglySettingsStore.LOCAL_HOST_ID,
            name = RinglySettingsStore.DEFAULT_LOCAL_HOST_NAME,
            pairingUrl = LocalPaseoDaemonManager.LOOPBACK_WS_URL,
            isLocalDaemon = true,
        ),
    ),
    val activePaseoHostId: String = RinglySettingsStore.DEFAULT_REMOTE_HOST_ID,

    // Embedded on-phone Paseo daemon settings
    val localDaemonEnabled: Boolean = true,
    val localDaemonRelayEnabled: Boolean = false,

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
    fun activeHost(): PaseoHostProfile =
        paseoHosts.firstOrNull { it.id == activePaseoHostId }
            ?: paseoHosts.firstOrNull()
            ?: PaseoHostProfile(id = RinglySettingsStore.DEFAULT_REMOTE_HOST_ID, name = "Paseo Host")

    fun hostById(hostId: String): PaseoHostProfile? =
        paseoHosts.firstOrNull { it.id == hostId }

    fun withHostUpdated(hostId: String, transform: (PaseoHostProfile) -> PaseoHostProfile): PlatformSettings {
        val updated = paseoHosts.map { if (it.id == hostId) transform(it) else it }
        return copy(paseoHosts = updated)
    }

    fun withActiveHostUpdated(transform: (PaseoHostProfile) -> PaseoHostProfile): PlatformSettings =
        withHostUpdated(activeHost().id, transform)

    fun nextHostAfter(currentId: String = activeHost().id): PaseoHostProfile {
        if (paseoHosts.isEmpty()) return activeHost()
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

    fun defaultPhoneHostName(): String {
        val deviceName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.trim()
        }.getOrNull().orEmpty()
        if (deviceName.isNotEmpty() && !deviceName.equals("unknown", ignoreCase = true)) {
            return deviceName.take(28)
        }
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isNotEmpty()) return model.take(28)
        return "This Phone"
    }

    fun getLocalDaemonPassword(): String {
        // Default is empty (no password required). Clear any legacy auto-generated v2.0.x password
        // unless the user explicitly saved a custom password in the On-Phone Paseo Daemon card.
        if (!plainPrefs.getBoolean(KEY_LOCAL_DAEMON_PASSWORD_CUSTOM, false)) {
            if (securePrefs.contains(KEY_LOCAL_DAEMON_PASSWORD) || securePrefs.contains(KEY_LOCAL_DAEMON_PASSWORD_HASH)) {
                securePrefs.edit()
                    .remove(KEY_LOCAL_DAEMON_PASSWORD)
                    .remove(KEY_LOCAL_DAEMON_PASSWORD_HASH)
                    .apply()
            }
            return ""
        }
        return securePrefs.getString(KEY_LOCAL_DAEMON_PASSWORD, "").orEmpty()
    }

    fun setLocalDaemonPassword(password: String) {
        val clean = password.trim()
        plainPrefs.edit().putBoolean(KEY_LOCAL_DAEMON_PASSWORD_CUSTOM, true).apply()
        val edit = securePrefs.edit().remove(KEY_LOCAL_DAEMON_PASSWORD_HASH)
        if (clean.isEmpty()) {
            edit.remove(KEY_LOCAL_DAEMON_PASSWORD)
        } else {
            edit.putString(KEY_LOCAL_DAEMON_PASSWORD, clean)
        }
        edit.apply()
    }

    fun getLocalDaemonPasswordHash(): String = securePrefs.getString(KEY_LOCAL_DAEMON_PASSWORD_HASH, "").orEmpty()

    fun saveLocalDaemonPasswordHash(hash: String) {
        if (hash.isBlank()) {
            securePrefs.edit().remove(KEY_LOCAL_DAEMON_PASSWORD_HASH).apply()
        } else {
            securePrefs.edit().putString(KEY_LOCAL_DAEMON_PASSWORD_HASH, hash).apply()
        }
    }

    fun load(): PlatformSettings {
        val unifiedVitalsInterval = if (plainPrefs.contains(KEY_VITALS_INTERVAL)) {
            plainPrefs.getInt(KEY_VITALS_INTERVAL, 60)
        } else {
            plainPrefs.getInt(KEY_HR_INTERVAL, 60)
        }

        val localPassword = getLocalDaemonPassword()
        var hosts = loadHostsInternal(localPassword)
        if (hosts.isEmpty()) {
            // Migrate legacy single-host Paseo settings into Host #1 + add built-in phone daemon ("Local") as Host #2.
            val legacyUrl = securePrefs.getString(KEY_PASEO_URL, "").orEmpty()
            val remote = PaseoHostProfile(
                id = DEFAULT_REMOTE_HOST_ID,
                name = "Paseo Host",
                pairingUrl = legacyUrl,
                password = "",
                isLocalDaemon = false,
                userRenamed = false,
                paseoModel = plainPrefs.getString(KEY_PASEO_MODEL, "auto").orEmpty().ifBlank { "auto" },
                paseoAccountId = plainPrefs.getString(KEY_PASEO_ACCOUNT, "auto").orEmpty().ifBlank { "auto" },
                paseoProjectPath = plainPrefs.getString(KEY_PASEO_PROJECT_PATH, "/").orEmpty().ifBlank { "/" },
                paseoAutoArchiveMin = plainPrefs.getInt(KEY_PASEO_AUTO_ARCHIVE_MIN, 30),
                paseoAutoArchiveAction = plainPrefs.getString(KEY_PASEO_AUTO_ARCHIVE_ACTION, "archive")
                    .orEmpty().let { if (it == "delete") "delete" else "archive" },
                paseoThinkingLevel = plainPrefs.getString(KEY_PASEO_THINKING, "auto").orEmpty().ifBlank { "auto" },
                paseoTtsMode = TtsEngineMode.fromId(plainPrefs.getString(KEY_PASEO_TTS_MODE, TtsEngineMode.PHONE_NEURAL.id)),
            )
            val local = PaseoHostProfile(
                id = LOCAL_HOST_ID,
                name = DEFAULT_LOCAL_HOST_NAME,
                pairingUrl = LocalPaseoDaemonManager.LOOPBACK_WS_URL,
                password = localPassword,
                isLocalDaemon = true,
                userRenamed = false,
                paseoTtsMode = TtsEngineMode.PHONE_NEURAL,
            )
            hosts = listOf(remote, local)
        } else {
            // Migrate auto-generated v2.0.0 local device names ("This Phone" / device model) to "Local" unless user renamed.
            val legacyDeviceName = defaultPhoneHostName()
            hosts = hosts.map { h ->
                if (h.isLocalDaemon && !h.userRenamed &&
                    (h.name == "This Phone" || h.name.equals(legacyDeviceName, ignoreCase = true) || h.name == Build.MODEL)
                ) {
                    h.copy(name = DEFAULT_LOCAL_HOST_NAME)
                } else {
                    h
                }
            }
            if (hosts.none { it.isLocalDaemon }) {
                hosts = hosts + PaseoHostProfile(
                    id = LOCAL_HOST_ID,
                    name = DEFAULT_LOCAL_HOST_NAME,
                    pairingUrl = LocalPaseoDaemonManager.LOOPBACK_WS_URL,
                    password = localPassword,
                    isLocalDaemon = true,
                    userRenamed = false,
                    paseoTtsMode = TtsEngineMode.PHONE_NEURAL,
                )
            }
        }

        val savedActiveId = plainPrefs.getString(KEY_ACTIVE_HOST_ID, "").orEmpty()
        val activeId = if (hosts.any { it.id == savedActiveId }) savedActiveId else hosts.first().id

        return PlatformSettings(
            paseoHosts = hosts,
            activePaseoHostId = activeId,
            localDaemonEnabled = plainPrefs.getBoolean(KEY_LOCAL_DAEMON_ENABLED, true),
            localDaemonRelayEnabled = plainPrefs.getBoolean(KEY_LOCAL_DAEMON_RELAY, false),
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
        val localPassword = getLocalDaemonPassword()
        val normalizedHosts = settings.paseoHosts.map { host ->
            if (host.isLocalDaemon) {
                host.copy(
                    pairingUrl = LocalPaseoDaemonManager.LOOPBACK_WS_URL,
                    password = localPassword,
                )
            } else {
                host
            }
        }
        val active = normalizedHosts.firstOrNull { it.id == settings.activePaseoHostId } ?: normalizedHosts.firstOrNull()

        // Store all host URLs & passwords encrypted in Android Keystore.
        val secEdit = securePrefs.edit()
        val metaArr = JSONArray()
        for (h in normalizedHosts) {
            metaArr.put(h.toMetaJson())
            if (!h.isLocalDaemon) {
                secEdit.putString(hostUrlKey(h.id), h.pairingUrl.trim())
                secEdit.putString(hostPwKey(h.id), h.password.trim())
            }
        }
        if (active != null && !active.isLocalDaemon) {
            secEdit.putString(KEY_PASEO_URL, active.pairingUrl.trim())
        }
        secEdit.apply()

        plainPrefs.edit()
            .putString(KEY_PASEO_HOSTS_META, metaArr.toString())
            .putString(KEY_ACTIVE_HOST_ID, active?.id ?: DEFAULT_REMOTE_HOST_ID)
            .putBoolean(KEY_LOCAL_DAEMON_ENABLED, settings.localDaemonEnabled)
            .putBoolean(KEY_LOCAL_DAEMON_RELAY, settings.localDaemonRelayEnabled)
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

    fun deleteHostSecrets(hostId: String) {
        if (hostId == LOCAL_HOST_ID) return
        securePrefs.edit()
            .remove(hostUrlKey(hostId))
            .remove(hostPwKey(hostId))
            .apply()
    }

    private fun loadHostsInternal(localPassword: String): List<PaseoHostProfile> {
        val raw = plainPrefs.getString(KEY_PASEO_HOSTS_META, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PaseoHostProfile>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            val isLocal = o.optBoolean("isLocalDaemon", id == LOCAL_HOST_ID)
            val url = if (isLocal) LocalPaseoDaemonManager.LOOPBACK_WS_URL else securePrefs.getString(hostUrlKey(id), "").orEmpty()
            val pw = if (isLocal) localPassword else securePrefs.getString(hostPwKey(id), "").orEmpty()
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
        const val LOCAL_HOST_ID = "local_phone"
        const val DEFAULT_LOCAL_HOST_NAME = "Local"

        fun newHostId(): String = "host_${UUID.randomUUID().toString().replace("-", "").take(10)}"

        private const val KEY_PASEO_HOSTS_META = "paseo_hosts_meta"
        private const val KEY_ACTIVE_HOST_ID = "active_paseo_host_id"
        private const val KEY_LOCAL_DAEMON_ENABLED = "local_daemon_enabled"
        private const val KEY_LOCAL_DAEMON_RELAY = "local_daemon_relay"
        private const val KEY_LOCAL_DAEMON_PASSWORD = "local_daemon_password"
        private const val KEY_LOCAL_DAEMON_PASSWORD_HASH = "local_daemon_password_hash"
        private const val KEY_LOCAL_DAEMON_PASSWORD_CUSTOM = "local_daemon_password_custom"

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

        val DEFAULT_THINKING_OPTIONS = listOf(
            ThinkingOption("auto", "Auto"),
            ThinkingOption("low", "Low"),
            ThinkingOption("medium", "Medium"),
            ThinkingOption("high", "High"),
            ThinkingOption("xhigh", "XHigh"),
        )

        val INTERVAL_OPTIONS_MIN = listOf(0, 15, 30, 60, 120, 240, 360)
        val AUTO_ARCHIVE_OPTIONS_MIN = listOf(0, 5, 15, 30, 60, 180, 720, 1440)
    }
}
