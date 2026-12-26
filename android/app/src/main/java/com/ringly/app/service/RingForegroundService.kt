package com.ringly.app.service

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.core.app.NotificationCompat
import com.ringly.app.ai.GeminiClient
import com.ringly.app.audio.AudioController
import com.ringly.app.ble.Sr116BleManager
import com.ringly.app.ble.Sr116Protocol
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.PaseoAccountOption
import com.ringly.app.config.PaseoModelOption
import com.ringly.app.config.PaseoProjectOption
import com.ringly.app.config.PlatformSettings
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.config.TtsEngineMode
import com.ringly.app.config.VoicePlatformId
import com.ringly.app.health.CombinedVitalRecord
import com.ringly.app.health.HealthConnectExporter
import com.ringly.app.health.HealthRepository
import com.ringly.app.health.HeartRatePoint
import com.ringly.app.health.SleepDayRecord
import com.ringly.app.health.Spo2Point
import com.ringly.app.health.StepDayRecord
import com.ringly.app.health.VitalSummaryRecord
import com.ringly.app.input.RingHidTapMonitor
import com.ringly.app.relay.PaseoRelayBridge
import com.ringly.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class RinglyUiState(
    val ringConnected: Boolean = false,
    val ringName: String? = null,
    val ringAddress: String? = null,
    val ringStatusText: String = "Disconnected",
    val battery: Int? = null,
    val charging: Boolean = false,
    val firmware: String? = null,
    val findingRing: Boolean = false,
    val offlineAudioCount: Int = 0,
    val physicalTapCaptureActive: Boolean = false,
    val earbudsConnected: Boolean = false,
    val earbudsHasMic: Boolean = false,
    val relayState: String = "disconnected",
    val relayDetail: String = "",
    val paseoDefaultProvider: String = "",
    val paseoModels: List<PaseoModelOption> = listOf(
        PaseoModelOption("auto", "Auto (Paseo default)", "auto", RinglySettingsStore.DEFAULT_THINKING_OPTIONS),
    ),
    val paseoAccounts: List<PaseoAccountOption> = emptyList(),
    val paseoProjects: List<PaseoProjectOption> = listOf(PaseoProjectOption("root", "/", "/")),
    val geminiModels: List<String> = RinglySettingsStore.DEFAULT_GEMINI_MODELS,
    val geminiTestStatus: String = "",
    val settings: PlatformSettings = PlatformSettings(),
    val pttActive: Boolean = false,
    val pttStatusText: String = "Ready — hold ring button to speak",
    val lastGestureText: String = "Hold: Voice · 1x: Play/Pause · 2x: Next",
    val latestHr: HeartRatePoint? = null,
    val latestSpo2: Spo2Point? = null,
    val todaySteps: StepDayRecord? = null,
    val latestSleep: SleepDayRecord? = null,
    val measuringHr: Boolean = false,
    val measuringSpo2: Boolean = false,
    val vitalsMeasureStatus: String = "",
    val nextVitalsAutoAtMs: Long = 0L,
    val syncingSteps: Boolean = false,
    val syncingSleep: Boolean = false,
    val healthRevision: Long = 0L,
    val lastSyncText: String = "",
)

/**
 * Persistent pocket/screen-off foreground service owning SR116 BLE GATT, prioritized 3-mic capture
 * (Ring -> Earbuds [mic verified] -> Phone), 3-platform priority routing (Paseo, Phone Assistant,
 * Gemini API), indefinite Find Ring loop, per-stat periodic vitals + daily Health Connect export,
 * physical 1x-4x SR116 tap capture, and phone-authoritative bidirectional Paseo sync.
 */
class RingForegroundService : Service(), Sr116BleManager.Listener, PaseoRelayBridge.Listener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private lateinit var store: RinglySettingsStore
    private lateinit var ble: Sr116BleManager
    private lateinit var audio: AudioController
    private lateinit var relay: PaseoRelayBridge
    private lateinit var health: HealthRepository
    private lateinit var hidMonitor: RingHidTapMonitor
    private lateinit var audioManager: AudioManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var powerManager: PowerManager
    private lateinit var alarmManager: AlarmManager

    private enum class VitalsPhase { IDLE, HR, SPO2, HR_RETRY }

    private var pttSessionActive = false
    private var pttForcePlatform: VoicePlatformId? = null
    private var pttActiveMicSource: MicSourceId = MicSourceId.PHONE
    private var pttRingMicFailedToFallback = false
    private var pttStartedAtMs = 0L
    private var ringMicStage = 0
    private var ringAudioRejectedForConn = false
    private var loggedFirstRingOpus = false
    private var lastCapturedPcmForFallback: ByteArray? = null
    private var healthSyncDirty = false
    private var lastRingVolUpWallMs = 0L
    private var lastVolUpStream = -1
    private var lastVolUpPrev = -1
    private var lastVolUpNew = -1
    private var lastVolUpEventWallMs = 0L
    private var ignoreVolumeRollbackUntilMs = 0L
    private var findingRingActive = false

    @Volatile private var vitalsPhase = VitalsPhase.IDLE
    @Volatile private var vitalsSessionManual = true
    @Volatile private var vitalsSessionRecordTs = 0L
    @Volatile private var hrAckReceived = false
    @Volatile private var spo2AckReceived = false
    @Volatile private var hrFirstValidMs = 0L
    @Volatile private var spo2FirstValidMs = 0L
    @Volatile private var hrRxPacketCount = 0
    @Volatile private var spo2RxPacketCount = 0
    @Volatile private var hrEndCount = 0
    @Volatile private var hrOpenSentAtMs = 0L
    @Volatile private var spo2OpenSentAtMs = 0L
    @Volatile private var hrEarlyRetryUsed = false
    @Volatile private var postSpo2HrRetryUsed = false
    private val hrOtherCmds = ArrayList<String>()
    private val hrSessionSamples = ArrayList<Int>()
    private val spo2SessionSamples = ArrayList<Int>()
    private var isForegroundActive = false

    private val offlineDismissRunnable = Runnable {
        if (!currentState().ringConnected) {
            stopForegroundNotification()
        }
    }

    // LoraFit-style watchdog: if the user swipes away the persistent notification on HyperOS/Android 14+
    // while the ring is still connected, re-post it automatically.
    private val notificationWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!currentState().ringConnected) return
            if (!isPersistentNotificationShowing()) {
                appendLog("NOTIF", "Persistent notification dismissed while ring connected — restoring")
                startForegroundCompat(forceNotify = true)
            }
            mainHandler.postDelayed(this, NOTIFICATION_WATCHDOG_MS)
        }
    }

    private val hidPermissionWatchRunnable = object : Runnable {
        override fun run() {
            if (!hidMonitor.isActive()) {
                val started = hidMonitor.start()
                if (started) {
                    updateState { copy(physicalTapCaptureActive = true) }
                    appendLog("HID", "READ_LOGS granted — background 1x–3x tap capture active")
                    return
                }
                mainHandler.postDelayed(this, 5_000L)
            }
        }
    }

    private val volumeChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VOLUME_CHANGED_ACTION) return
            val now = System.currentTimeMillis()
            if (now < ignoreVolumeRollbackUntilMs) return
            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            val prev = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
            val cur = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            if (stream < 0 || prev < 0 || cur != prev + 1) return
            lastVolUpStream = stream
            lastVolUpPrev = prev
            lastVolUpNew = cur
            lastVolUpEventWallMs = now
            // If SR116 3x tap KEYCODE_VOLUME_UP arrived within +/-500ms, silently roll back the +1 bump.
            if (now - lastRingVolUpWallMs <= 500L) {
                rollbackVolumeCreep(stream, prev)
            }
        }
    }

    private val screenLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF ||
                action == Intent.ACTION_SCREEN_ON ||
                action == Intent.ACTION_USER_PRESENT
            ) {
                syncShortVideoHidForLockState()
            }
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (btState) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    appendLog("BLE", "Bluetooth turned off — pausing GATT")
                    stopFindRing()
                    ble.disconnect(permanent = false)
                }
                BluetoothAdapter.STATE_ON -> {
                    appendLog("BLE", "Bluetooth back on — reconnecting SR116")
                    mainHandler.postDelayed({ connectRing() }, 1500L)
                }
            }
        }
    }

    private val findRingRunnable = object : Runnable {
        override fun run() {
            if (!findingRingActive || !ble.isConnected()) {
                stopFindRing()
                return
            }
            ble.enqueueCommand(Sr116Protocol.cmdVibrateLed(3), silent = true)
            mainHandler.postDelayed(this, 2200L)
        }
    }

    private val ringMicFallbackRunnable = Runnable {
        if (pttSessionActive && pttActiveMicSource == MicSourceId.RING && !pttRingMicFailedToFallback && audio.getRingFrameCount() == 0) {
            fallbackFromRingMic("Ring mic silent -> falling back to next mic")
        }
    }

    private val syncDebounceRunnable = Runnable {
        if (healthSyncDirty) {
            healthSyncDirty = false
            pushHealthToRingly()
        }
    }

    private fun isHrPhaseActive(): Boolean =
        vitalsPhase == VitalsPhase.HR || vitalsPhase == VitalsPhase.HR_RETRY

    private val hrAutoEnableRunnable = Runnable {
        if (isHrPhaseActive() && ble.isConnected()) {
            // LoraFit HeartRateBoxDynamicDayFragment.sendHrMonitoring(true) uses interval=5 after 0x0007.
            ble.enqueueCommand(Sr116Protocol.cmdSetAutoHeartRate(enabled = true, intervalMinutes = 5))
        }
    }

    private val hrOpenCommandRunnable = Runnable {
        if (isHrPhaseActive() && ble.isConnected()) {
            hrOpenSentAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdOpenHeartRate())
            mainHandler.removeCallbacks(hrAckRetryRunnable)
            mainHandler.postDelayed(hrAckRetryRunnable, 3_500L)
        }
    }

    // Retry CMD_HR_START ONLY when even the ~240ms 0x0007 ACK was missing; never interrupt an active ~13s PPG lock.
    private val hrAckRetryRunnable = Runnable {
        if (isHrPhaseActive() && !hrAckReceived && hrRxPacketCount == 0 && ble.isConnected()) {
            appendLog("VITALS", "No 0x0007 HR ACK after 3.5s — retrying cmdOpenHeartRate")
            ble.enqueueCommand(Sr116Protocol.cmdOpenHeartRate())
        }
    }

    private val hrPhaseAdvanceRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR) {
            finishHrPhaseAndStartSpo2(reason = "window")
        } else if (vitalsPhase == VitalsPhase.HR_RETRY) {
            finalizeVitalsMeasurement(reason = "hr_retry_window")
        }
    }

    private val hrPhaseTimeoutRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR) {
            finishHrPhaseAndStartSpo2(reason = "timeout")
        } else if (vitalsPhase == VitalsPhase.HR_RETRY) {
            finalizeVitalsMeasurement(reason = "hr_retry_timeout")
        }
    }

    private val spo2StartDelayedRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2 && ble.isConnected()) {
            spo2OpenSentAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(true))
            mainHandler.removeCallbacks(spo2AckRetryRunnable)
            mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)
            mainHandler.postDelayed(spo2AckRetryRunnable, 3_500L)
            mainHandler.postDelayed(spo2PhaseTimeoutRunnable, 45_000L)
        }
    }

    // Retry CMD_SPO2_CONTROL ONLY when even the ~240ms 0x0017 ACK was missing.
    private val spo2AckRetryRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2 && !spo2AckReceived && spo2RxPacketCount == 0 && ble.isConnected()) {
            appendLog("VITALS", "No 0x0017 SpO2 ACK after 3.5s — retrying cmdOpenCloseSpo2(true)")
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(true))
        }
    }

    private val spo2PhaseFinalizeRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2) {
            finishSpo2Phase(reason = "window")
        }
    }

    private val spo2PhaseTimeoutRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2) {
            finishSpo2Phase(reason = "timeout")
        }
    }

    private val stepsSyncTimeoutRunnable = Runnable {
        if (currentState().syncingSteps) {
            updateState { copy(syncingSteps = false) }
            pushHealthToRingly()
        }
    }

    private val sleepSyncTimeoutRunnable = Runnable {
        if (currentState().syncingSleep) {
            updateState { copy(syncingSleep = false) }
            pushHealthToRingly()
        }
    }

    private val autoVitalsRunnable = Runnable {
        triggerScheduledAutoVitals()
    }

    private val periodicStepsSleepRunnable = object : Runnable {
        override fun run() {
            val mins = currentState().settings.stepsSyncIntervalMin
            if (mins <= 0) return
            if (ble.isConnected() && !pttSessionActive) {
                syncAllHealthHistory()
            }
            maybeRunDailyHealthConnectExport()
            mainHandler.postDelayed(this, mins * 60_000L)
        }
    }

    private val hourlyAutoExportRunnable = object : Runnable {
        override fun run() {
            maybeRunDailyHealthConnectExport()
            mainHandler.postDelayed(this, 60 * 60_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = RinglySettingsStore(this)
        health = HealthRepository(this)
        audio = AudioController(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        ble = Sr116BleManager(this, this)
        relay = PaseoRelayBridge(this, this)
        relay.initialize()

        hidMonitor = RingHidTapMonitor(
            context = this,
            onTapSequence = { tapCount, _, source ->
                handleRingTap(tapCount, source = source)
            },
            onRawRingKeyDown = { keyCode ->
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    scheduleVolumeCreepCompensation()
                }
            },
        )
        val hidStarted = hidMonitor.start()

        val loaded = store.load()
        updateState {
            copy(
                settings = loaded,
                physicalTapCaptureActive = hidStarted,
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
                latestHr = health.latestHeartRate(),
                latestSpo2 = health.latestSpo2(),
                todaySteps = health.todaySteps(),
                latestSleep = health.latestSleep(),
                healthRevision = System.currentTimeMillis(),
                lastGestureText = formatGestureSummary(loaded),
            )
        }

        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            val volFilter = IntentFilter(VOLUME_CHANGED_ACTION)
            val lockFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btStateReceiver, filter, RECEIVER_NOT_EXPORTED)
                registerReceiver(volumeChangedReceiver, volFilter, RECEIVER_EXPORTED)
                registerReceiver(screenLockReceiver, lockFilter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(btStateReceiver, filter)
                registerReceiver(volumeChangedReceiver, volFilter)
                registerReceiver(screenLockReceiver, lockFilter)
            }
        }

        ensureNotificationChannels()
        // Keep persistent notification hidden until the SR116 ring is actually connected.

        if (loaded.paseoPairingUrl.isNotBlank() && loaded.paseoEnabled) {
            relay.connect(loaded.paseoPairingUrl)
        }
        if (loaded.geminiApiKey.isNotBlank()) {
            refreshGeminiModels()
        }
        ble.connectBestRing(store.getRingAddress())
        reschedulePeriodicMonitors()
        mainHandler.postDelayed(hourlyAutoExportRunnable, 45_000L)
        if (!hidStarted) {
            mainHandler.postDelayed(hidPermissionWatchRunnable, 5_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        if (startedAsFgs) {
            // Satisfy Android's 5s startForegroundService contract, then auto-dismiss if ring doesn't connect.
            startForegroundCompat()
            mainHandler.removeCallbacks(offlineDismissRunnable)
            if (!currentState().ringConnected) {
                mainHandler.postDelayed(offlineDismissRunnable, 12_000L)
            }
        } else if (currentState().ringConnected) {
            startForegroundCompat()
        } else {
            stopForegroundNotification()
        }

        val hidReady = ensureHidMonitorStarted()
        updateState {
            copy(
                physicalTapCaptureActive = hidReady,
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
            )
        }
        when (intent?.action) {
            ACTION_CONFIGURE_RELAY -> {
                val url = intent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    updateSettings(
                        currentState().settings.copy(paseoPairingUrl = url, paseoEnabled = true),
                        reconnectRelay = true,
                        syncToPaseo = false,
                    )
                }
            }
            ACTION_SET_PASEO_CONFIG -> {
                val cur = currentState().settings
                val next = cur.copy(
                    paseoModel = intent.getStringExtra(EXTRA_MODEL) ?: cur.paseoModel,
                    paseoThinkingLevel = intent.getStringExtra(EXTRA_THINKING) ?: cur.paseoThinkingLevel,
                    outputPolicy = intent.getStringExtra(EXTRA_SPEAK_POLICY)?.let { SpeakPolicy.fromId(it) } ?: cur.outputPolicy,
                    paseoTtsMode = intent.getStringExtra(EXTRA_TTS_MODE)?.let { TtsEngineMode.fromId(it) } ?: cur.paseoTtsMode,
                    voiceLanguage = intent.getStringExtra(EXTRA_LANGUAGE) ?: cur.voiceLanguage,
                )
                updateSettings(next)
            }
            ACTION_SET_GEMINI_CONFIG -> {
                val cur = currentState().settings
                val next = cur.copy(
                    geminiApiEnabled = if (intent.hasExtra(EXTRA_ENABLED)) intent.getBooleanExtra(EXTRA_ENABLED, cur.geminiApiEnabled) else cur.geminiApiEnabled,
                    geminiApiKey = intent.getStringExtra(EXTRA_API_KEY) ?: cur.geminiApiKey,
                    geminiModel = intent.getStringExtra(EXTRA_MODEL) ?: cur.geminiModel,
                    geminiThinkingLevel = intent.getStringExtra(EXTRA_THINKING) ?: cur.geminiThinkingLevel,
                )
                updateSettings(next)
            }
            ACTION_SET_GESTURE -> {
                val slot = intent.getStringExtra(EXTRA_SLOT).orEmpty()
                val actionId = intent.getStringExtra(EXTRA_GESTURE_ACTION).orEmpty()
                val cur = currentState().settings
                val next = when (slot) {
                    "hold" -> cur.copy(holdAction = GestureAction.fromId(actionId, cur.holdAction))
                    "tap1" -> cur.copy(tap1Action = GestureAction.fromId(actionId, cur.tap1Action))
                    "tap2" -> cur.copy(tap2Action = GestureAction.fromId(actionId, cur.tap2Action))
                    "tap3" -> cur.copy(tap3Action = GestureAction.fromId(actionId, cur.tap3Action))
                    "tap4" -> cur.copy(tap4Action = GestureAction.fromId(actionId, cur.tap4Action))
                    else -> cur
                }
                updateSettings(next)
            }
            ACTION_CONNECT_RING -> connectRing(intent.getStringExtra(EXTRA_ADDRESS))
            ACTION_DISCONNECT_RING -> disconnectRing()
            ACTION_PTT_DOWN -> startPushToTalk(fromRing = false)
            ACTION_PTT_UP -> stopPushToTalk(fromRing = false)
            ACTION_TEST_TEXT_PTT -> {
                val prompt = intent.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
                val target = intent.getStringExtra(EXTRA_PLATFORM) ?: "auto"
                if (prompt.isNotEmpty()) submitTextPtt(prompt, forcePlatform = target)
            }
            ACTION_SIMULATE_TAP -> {
                val count = intent.getIntExtra(EXTRA_TAP_COUNT, 1).coerceIn(1, 4)
                handleRingTap(count, source = "adb_test")
            }
            ACTION_SYNC_HEALTH -> syncAllHealthHistory()
            ACTION_MEASURE_VITALS, ACTION_MEASURE_HR, ACTION_MEASURE_SPO2 -> startVitalsMeasurement(manual = true)
            ACTION_AUTO_MEASURE_VITALS -> {
                if (ble.isConnected()) {
                    triggerScheduledAutoVitals()
                } else {
                    connectRing(intent.getStringExtra(EXTRA_ADDRESS))
                    mainHandler.postDelayed({ triggerScheduledAutoVitals() }, 5_000L)
                }
            }
            ACTION_RESTORE_NOTIFICATION -> {
                if (currentState().ringConnected) {
                    startForegroundCompat(forceNotify = true)
                } else {
                    connectRing()
                }
            }
            ACTION_ENSURE_SERVICE -> {
                if (currentState().ringConnected) {
                    startForegroundCompat(forceNotify = true)
                } else {
                    connectRing(intent.getStringExtra(EXTRA_ADDRESS))
                }
            }
            ACTION_FIND_RING -> toggleFindRing()
            ACTION_EXPORT_HEALTH_CONNECT -> exportHealthConnect(manual = true)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val hasRing = currentState().ringConnected || !store.getRingAddress().isNullOrBlank()
        if (!hasRing) return
        if (currentState().ringConnected) {
            startForegroundCompat(forceNotify = true)
        }
        // Schedule a 1.5s AlarmManager ping so even if HyperOS kills the process on Recents swipe,
        // RingForegroundService relaunches, reconnects GATT, and restores the persistent notification.
        scheduleServiceRecoveryAlarm(1_500L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        stopFindRing()
        runCatching { unregisterReceiver(btStateReceiver) }
        runCatching { unregisterReceiver(volumeChangedReceiver) }
        runCatching { unregisterReceiver(screenLockReceiver) }
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        hidMonitor.stop()
        ble.disconnect(permanent = true)
        audio.release()
        relay.release()
        super.onDestroy()
    }

    // --- Health history getters for graphical detail views ---

    fun getCombinedVitalsHistory(): List<CombinedVitalRecord> = health.coalescedCombinedVitals()
    fun getHeartRateHistory(): List<VitalSummaryRecord> = health.coalescedHeartRates()
    fun getSpo2History(): List<VitalSummaryRecord> = health.coalescedSpo2s()
    fun getStepsHistory(): List<StepDayRecord> = health.sortedSteps()
    fun getSleepHistory(): List<SleepDayRecord> = health.sortedSleeps()

    // --- Public control API ---

    fun ensureHidMonitorStarted(): Boolean {
        val prev = currentState().physicalTapCaptureActive
        val active = if (hidMonitor.isActive()) true else hidMonitor.start()
        updateState { copy(physicalTapCaptureActive = active) }
        if (active != prev) scheduleHealthSync()
        return active
    }

    fun onForegroundRingKeyDown(event: KeyEvent): Boolean {
        if (!hidMonitor.isRingInputDevice(event.deviceId)) return false
        if (event.repeatCount > 0) return true
        hidMonitor.handleKeyDown(event.deviceId, event.keyCode, event.eventTime, "ring_hid_fg", isMotion = false)
        return true
    }

    fun onForegroundRingTouch(event: MotionEvent): Boolean = hidMonitor.handleForegroundMotion(event)

    private fun scheduleVolumeCreepCompensation() {
        val now = System.currentTimeMillis()
        lastRingVolUpWallMs = now
        // Case 1: AudioService already incremented volume just before logcat reported KEYCODE_VOLUME_UP.
        if (lastVolUpStream >= 0 && lastVolUpPrev >= 0 && now - lastVolUpEventWallMs <= 500L) {
            rollbackVolumeCreep(lastVolUpStream, lastVolUpPrev)
            return
        }
        // Case 2: Fallback snapshot across common streams if VOLUME_CHANGED_ACTION arrives slightly later.
        val streams = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_RING,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.STREAM_ALARM,
        )
        val before = streams.map { s -> s to runCatching { audioManager.getStreamVolume(s) }.getOrDefault(-1) }
        mainHandler.postDelayed({
            if (System.currentTimeMillis() < ignoreVolumeRollbackUntilMs) return@postDelayed
            for ((stream, prevVal) in before) {
                if (prevVal < 0) continue
                val afterVal = runCatching { audioManager.getStreamVolume(stream) }.getOrDefault(-1)
                if (afterVal == prevVal + 1) {
                    rollbackVolumeCreep(stream, prevVal)
                    break
                }
            }
        }, 120L)
    }

    private fun rollbackVolumeCreep(stream: Int, targetVol: Int) {
        ignoreVolumeRollbackUntilMs = System.currentTimeMillis() + 350L
        lastVolUpStream = -1
        lastVolUpPrev = -1
        runCatching {
            val current = audioManager.getStreamVolume(stream)
            if (current > targetVol) {
                audioManager.setStreamVolume(stream, targetVol, 0)
                appendLog("HID", "Rolled back SR116 3x volume bump on stream $stream -> $targetVol")
            }
        }
    }

    fun updateSettings(next: PlatformSettings, reconnectRelay: Boolean = false, syncToPaseo: Boolean = true) {
        val prev = currentState().settings
        val unifiedInterval = when {
            next.vitalsIntervalMin != prev.vitalsIntervalMin -> next.vitalsIntervalMin
            next.hrIntervalMin != prev.hrIntervalMin -> next.hrIntervalMin
            next.spo2IntervalMin != prev.spo2IntervalMin -> next.spo2IntervalMin
            else -> next.vitalsIntervalMin
        }
        val normalized = next.copy(
            vitalsIntervalMin = unifiedInterval,
            hrIntervalMin = unifiedInterval,
            spo2IntervalMin = unifiedInterval,
        )
        val stamped = if (syncToPaseo) normalized.copy(syncedUpdatedAt = System.currentTimeMillis()) else normalized
        store.save(stamped)
        updateState {
            copy(
                settings = stamped,
                lastGestureText = formatGestureSummary(stamped),
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
            )
        }

        // Push live edits BEFORE toggling relay off so Ringly immediately receives every single change.
        if (syncToPaseo && relay.isConnected()) {
            pushSettingsToPaseo(stamped, force = false)
        }

        if (!stamped.paseoEnabled) {
            mainHandler.postDelayed({ relay.disconnect() }, 250L)
        } else if (reconnectRelay || stamped.paseoPairingUrl != prev.paseoPairingUrl || !prev.paseoEnabled) {
            if (stamped.paseoPairingUrl.isBlank()) relay.disconnect()
            else relay.connect(stamped.paseoPairingUrl)
        }

        if (stamped.geminiApiKey != prev.geminiApiKey && stamped.geminiApiKey.isNotBlank()) {
            refreshGeminiModels()
        }

        if (stamped.vitalsIntervalMin != prev.vitalsIntervalMin) {
            if (ble.isConnected()) disableRingFixedClockAutoHr()
            rescheduleAutoVitalsMeasure()
        }
        if (stamped.tapsOnlyWhenLocked != prev.tapsOnlyWhenLocked) {
            syncShortVideoHidForLockState()
        }
        if (stamped.stepsSyncIntervalMin != prev.stepsSyncIntervalMin) {
            reschedulePeriodicMonitors()
        }

        refreshNotification()
    }

    private fun pushSettingsToPaseo(cfg: PlatformSettings, force: Boolean) {
        val patch = JSONObject().apply {
            put("paseoEnabled", cfg.paseoEnabled)
            put("phoneAssistantEnabled", cfg.phoneAssistantEnabled)
            put("geminiApiEnabled", cfg.geminiApiEnabled)
            put("platformPriority", JSONArray(cfg.platformPriority.map { it.id }))
            put("paseoModel", cfg.paseoModel)
            put("paseoAccountId", cfg.paseoAccountId)
            put("paseoProjectPath", cfg.paseoProjectPath)
            put("paseoAutoArchiveMin", cfg.paseoAutoArchiveMin)
            put("paseoAutoArchiveAction", cfg.paseoAutoArchiveAction)
            put("paseoThinkingLevel", cfg.paseoThinkingLevel)
            put("paseoSpeakPolicy", cfg.outputPolicy.id)
            put("paseoTtsMode", cfg.paseoTtsMode.id)
            put("voiceLanguage", cfg.voiceLanguage)
            put("geminiModel", cfg.geminiModel)
            put("geminiThinkingLevel", cfg.geminiThinkingLevel)
            put("geminiSpeakPolicy", cfg.outputPolicy.id)
            put("micInputOrder", JSONArray(cfg.micInputOrder.map { it.id }))
            put("outputPolicy", cfg.outputPolicy.id)
            put("holdAction", cfg.holdAction.id)
            put("tap1Action", cfg.tap1Action.id)
            put("tap2Action", cfg.tap2Action.id)
            put("tap3Action", cfg.tap3Action.id)
            put("tap4Action", cfg.tap4Action.id)
            put("tapsOnlyWhenLocked", cfg.tapsOnlyWhenLocked)
            put("taskerBroadcastsEnabled", cfg.taskerBroadcastsEnabled)
            put("vitalsIntervalMin", cfg.vitalsIntervalMin)
            put("hrIntervalMin", cfg.vitalsIntervalMin)
            put("spo2IntervalMin", cfg.vitalsIntervalMin)
            put("stepsSyncIntervalMin", cfg.stepsSyncIntervalMin)
            put("autoHealthExportDaily", cfg.autoHealthExportDaily)
        }
        val ts = if (cfg.syncedUpdatedAt > 0L) cfg.syncedUpdatedAt else System.currentTimeMillis()
        relay.pushSettings(patch.toString(), ts, force = force)
    }

    fun disconnectRelay() = relay.disconnect()
    fun reconnectRelay() {
        val cfg = currentState().settings
        if (cfg.paseoEnabled && cfg.paseoPairingUrl.isNotBlank()) relay.connect(cfg.paseoPairingUrl)
    }

    fun refreshPaseoModels() = relay.refreshModels()

    fun refreshGeminiModels() {
        val key = currentState().settings.geminiApiKey
        if (key.isBlank()) return
        scope.launch {
            val fetched = GeminiClient.fetchAvailableModels(key)
            if (fetched.isNotEmpty()) {
                val merged = (fetched + RinglySettingsStore.DEFAULT_GEMINI_MODELS).distinct()
                updateState { copy(geminiModels = merged) }
                appendLog("GEM", "Loaded ${fetched.size} live Gemini API models")
            }
        }
    }

    fun testGeminiConnection() {
        val cfg = currentState().settings
        updateState { copy(geminiTestStatus = "Testing ${cfg.geminiModel} (${cfg.geminiThinkingLevel})…") }
        scope.launch {
            val (ok, msg) = GeminiClient.testConnection(cfg.geminiApiKey, cfg.geminiModel, cfg.geminiThinkingLevel)
            updateState { copy(geminiTestStatus = if (ok) "OK: $msg" else "Failed: $msg") }
            if (ok) refreshGeminiModels()
            appendLog("GEM", if (ok) "Test passed: $msg" else "Test failed: $msg")
        }
    }

    fun connectRing(address: String? = null) {
        ble.connectBestRing(address ?: store.getRingAddress())
    }

    fun disconnectRing() {
        stopFindRing()
        ble.disconnect(permanent = true)
    }

    // --- Find Ring (indefinite LED beep until Stop) ---

    fun toggleFindRing() {
        if (findingRingActive) stopFindRing() else startFindRing()
    }

    fun startFindRing() {
        if (!ble.isConnected()) {
            appendLog("WARN", "Ring not connected for Find Ring")
            return
        }
        if (findingRingActive) return
        findingRingActive = true
        updateState { copy(findingRing = true) }
        mainHandler.removeCallbacks(findRingRunnable)
        findRingRunnable.run()
        scheduleHealthSync()
        appendLog("RING", "Find Ring started (indefinite until Stop)")
    }

    fun stopFindRing() {
        if (!findingRingActive && !currentState().findingRing) return
        findingRingActive = false
        mainHandler.removeCallbacks(findRingRunnable)
        updateState { copy(findingRing = false) }
        scheduleHealthSync()
        appendLog("RING", "Find Ring stopped")
    }

    // --- Unified On-Demand & Anchored Periodic Vitals (Heart Rate + Blood Oxygen) ---

    /**
     * Disables the ring's internal fixed-clock (:59) auto-HR timer while Ringly manages the anchored
     * interval (so a manual measurement shifts the next auto measurement by the full interval).
     */
    private fun disableRingFixedClockAutoHr() {
        if (!ble.isConnected()) return
        ble.enqueueCommand(Sr116Protocol.cmdSetAutoHeartRate(enabled = false, intervalMinutes = 60))
    }

    private fun reschedulePeriodicMonitors() {
        mainHandler.removeCallbacks(periodicStepsSleepRunnable)
        val cfg = currentState().settings
        if (cfg.stepsSyncIntervalMin > 0) {
            mainHandler.postDelayed(periodicStepsSleepRunnable, cfg.stepsSyncIntervalMin * 60_000L)
        }
        rescheduleAutoVitalsMeasure()
    }

    private fun autoVitalsAlarmPendingIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        4104,
        Intent(this, RingReconnectReceiver::class.java).setAction(ACTION_AUTO_MEASURE_VITALS),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Schedules the next unified HR + SpO2 auto-measurement relative to the most recent measurement
     * (manual OR automatic). A manual measurement at 10:55 with a 1h interval moves the next auto run to 11:55.
     */
    private fun rescheduleAutoVitalsMeasure(anchorMs: Long? = null) {
        mainHandler.removeCallbacks(autoVitalsRunnable)
        val pi = autoVitalsAlarmPendingIntent()
        runCatching { alarmManager.cancel(pi) }

        val mins = currentState().settings.vitalsIntervalMin
        if (mins <= 0) {
            updateState { copy(nextVitalsAutoAtMs = 0L) }
            scheduleHealthSync()
            return
        }

        val now = System.currentTimeMillis()
        val intervalMs = mins * 60_000L
        val effectiveAnchor = anchorMs
            ?: maxOf(store.getLastVitalsMeasureAtMs(), health.latestVitalTimestampMs())
        val rawNext = if (effectiveAnchor > 0L) effectiveAnchor + intervalMs else now + intervalMs
        val nextAt = if (rawNext <= now + 15_000L) now + 60_000L else rawNext
        val delayMs = (nextAt - now).coerceAtLeast(15_000L)

        mainHandler.postDelayed(autoVitalsRunnable, delayMs)
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pi)
        }
        updateState { copy(nextVitalsAutoAtMs = nextAt) }
        appendLog("VITALS", "Next auto-measure scheduled in ${delayMs / 60_000L}m (${SimpleDateFormat("HH:mm", Locale.US).format(Date(nextAt))})")
        scheduleHealthSync()
    }

    private fun triggerScheduledAutoVitals() {
        val mins = currentState().settings.vitalsIntervalMin
        if (mins <= 0) return
        if (!ble.isConnected() || pttSessionActive || vitalsPhase != VitalsPhase.IDLE) {
            // Retry shortly if ring is busy with PTT or temporarily out of range.
            val retryAt = System.currentTimeMillis() + 5 * 60_000L
            mainHandler.removeCallbacks(autoVitalsRunnable)
            mainHandler.postDelayed(autoVitalsRunnable, 5 * 60_000L)
            runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, retryAt, autoVitalsAlarmPendingIntent()) }
            updateState { copy(nextVitalsAutoAtMs = retryAt) }
            return
        }
        startVitalsMeasurement(manual = false)
    }

    fun startHeartRateMeasurement(): Boolean = startVitalsMeasurement(manual = true)
    fun startSpo2Measurement(): Boolean = startVitalsMeasurement(manual = true)

    private fun clearVitalsTimers() {
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrOpenCommandRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseAdvanceRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)
        mainHandler.removeCallbacks(spo2StartDelayedRunnable)
        mainHandler.removeCallbacks(spo2AckRetryRunnable)
        mainHandler.removeCallbacks(spo2PhaseFinalizeRunnable)
        mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)
    }

    private fun launchHrSensorSequence(timeoutMs: Long, lorafitOrder: Boolean = false) {
        hrAckReceived = false
        hrOpenSentAtMs = 0L
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrOpenCommandRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseAdvanceRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)
        if (lorafitOrder) {
            // Exact HeartRateBoxDynamicDayFragment.sendHrMonitoring(true): 0x0007 then 0x001E(true, 5).
            hrOpenSentAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdOpenHeartRate())
            mainHandler.postDelayed(hrAutoEnableRunnable, 280L)
            mainHandler.postDelayed(hrAckRetryRunnable, 3_500L)
        } else {
            // Matches proven Dec 25 working sequence: enable 0x001E(true, 30) then 0x0007.
            ble.enqueueCommand(Sr116Protocol.cmdSetAutoHeartRate(enabled = true, intervalMinutes = 30))
            mainHandler.postDelayed(hrOpenCommandRunnable, 350L)
        }
        mainHandler.postDelayed(hrPhaseTimeoutRunnable, timeoutMs)
    }

    fun startVitalsMeasurement(manual: Boolean = true): Boolean {
        if (!ble.isConnected()) {
            updateState { copy(vitalsMeasureStatus = "Ring not connected — connect SR116 first") }
            return false
        }
        if (vitalsPhase != VitalsPhase.IDLE) return true
        vitalsPhase = VitalsPhase.HR
        vitalsSessionManual = manual
        vitalsSessionRecordTs = 0L
        hrAckReceived = false
        spo2AckReceived = false
        hrFirstValidMs = 0L
        spo2FirstValidMs = 0L
        hrRxPacketCount = 0
        spo2RxPacketCount = 0
        hrEndCount = 0
        hrOpenSentAtMs = 0L
        spo2OpenSentAtMs = 0L
        hrEarlyRetryUsed = false
        postSpo2HrRetryUsed = false
        synchronized(hrOtherCmds) { hrOtherCmds.clear() }
        synchronized(hrSessionSamples) { hrSessionSamples.clear() }
        synchronized(spo2SessionSamples) { spo2SessionSamples.clear() }

        updateState {
            copy(
                measuringHr = true,
                measuringSpo2 = true,
                vitalsMeasureStatus = "Starting optical sensor (Heart Rate + Oxygen)…",
            )
        }
        refreshNotification()
        pushHealthToRingly()

        clearVitalsTimers()
        launchHrSensorSequence(timeoutMs = 34_000L)
        appendLog("VITALS", "Started unified measurement (manual=$manual, Phase 1: HR via 0x1E+0x07)")
        return true
    }

    private fun finishHrPhaseAndStartSpo2(reason: String) {
        if (vitalsPhase != VitalsPhase.HR) return
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrOpenCommandRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseAdvanceRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)
        if (ble.isConnected()) {
            ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
            disableRingFixedClockAutoHr()
        }

        val hrSnap = synchronized(hrSessionSamples) { hrSessionSamples.toList() }
        val hrNote = if (hrSnap.isNotEmpty()) {
            val avg = hrSnap.average().roundToInt()
            "HR locked ($avg bpm) · Measuring Blood Oxygen…"
        } else {
            "Starting Blood Oxygen sensor…"
        }
        appendLog("VITALS", "Phase 1 HR ended ($reason, ack=$hrAckReceived, rx=$hrRxPacketCount, end=$hrEndCount, valid=${hrSnap.size}) -> Phase 2 SpO2")

        vitalsPhase = VitalsPhase.SPO2
        updateState {
            copy(
                vitalsMeasureStatus = hrNote,
                latestHr = health.latestHeartRate(),
                healthRevision = System.currentTimeMillis(),
            )
        }
        pushHealthToRingly()

        if (!ble.isConnected()) {
            finalizeVitalsMeasurement(reason = "disconnected")
            return
        }
        // Let the green HR LED fully shut down before firing red/IR SpO2 LED.
        mainHandler.removeCallbacks(spo2StartDelayedRunnable)
        mainHandler.postDelayed(spo2StartDelayedRunnable, 800L)
    }

    private fun finishSpo2Phase(reason: String) {
        if (vitalsPhase != VitalsPhase.SPO2) return
        mainHandler.removeCallbacks(spo2StartDelayedRunnable)
        mainHandler.removeCallbacks(spo2AckRetryRunnable)
        mainHandler.removeCallbacks(spo2PhaseFinalizeRunnable)
        mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)

        val hrHasSamples = synchronized(hrSessionSamples) { hrSessionSamples.isNotEmpty() }
        val spo2Snap = synchronized(spo2SessionSamples) { spo2SessionSamples.toList() }

        // If Phase 1 HR missed lock (e.g. hand moved right after tap) while SpO2 just locked cleanly,
        // run ONE post-SpO2 HR pass while the optical sensor is warm and finger is steady.
        if (!hrHasSamples && !postSpo2HrRetryUsed && ble.isConnected()) {
            postSpo2HrRetryUsed = true
            vitalsPhase = VitalsPhase.HR_RETRY
            val spNote = if (spo2Snap.isNotEmpty()) "O2 ${spo2Snap.average().roundToInt()}% locked · " else ""
            updateState {
                copy(
                    vitalsMeasureStatus = "${spNote}Retrying Heart Rate (keep finger still)…",
                    latestSpo2 = health.latestSpo2(),
                    healthRevision = System.currentTimeMillis(),
                )
            }
            pushHealthToRingly()
            appendLog("VITALS", "Phase 2 SpO2 ended ($reason, valid=${spo2Snap.size}) with 0 HR -> Phase 3 HR retry")
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(false))
            mainHandler.postDelayed({
                if (vitalsPhase == VitalsPhase.HR_RETRY && ble.isConnected()) {
                    launchHrSensorSequence(timeoutMs = 28_000L, lorafitOrder = true)
                }
            }, 800L)
            return
        }

        finalizeVitalsMeasurement(reason = reason)
    }

    private fun finalizeVitalsMeasurement(reason: String) {
        clearVitalsTimers()

        if (ble.isConnected()) {
            if (isHrPhaseActive()) {
                ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
                disableRingFixedClockAutoHr()
            }
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(false))
        }

        val hrCollected = synchronized(hrSessionSamples) {
            val copy = hrSessionSamples.toList()
            hrSessionSamples.clear()
            copy
        }
        val spo2Collected = synchronized(spo2SessionSamples) {
            val copy = spo2SessionSamples.toList()
            spo2SessionSamples.clear()
            copy
        }
        val extraCmds = synchronized(hrOtherCmds) { hrOtherCmds.distinct().take(4).joinToString(",") }

        val hrMin = hrCollected.minOrNull()
        val hrMax = hrCollected.maxOrNull()
        val hrAvg = if (hrCollected.isNotEmpty()) hrCollected.average().roundToInt() else null
        val spo2Min = spo2Collected.minOrNull()
        val spo2Max = spo2Collected.maxOrNull()
        val spo2Avg = if (spo2Collected.isNotEmpty()) spo2Collected.average().roundToInt() else null

        val now = System.currentTimeMillis()
        val capturedAny = hrAvg != null || spo2Avg != null
        val hrDiag = buildString {
            append(if (hrAckReceived) "ack" else "no-ack")
            append("/rx=").append(hrRxPacketCount)
            if (hrEndCount > 0) append("/end=").append(hrEndCount)
            if (extraCmds.isNotEmpty()) append("/u=").append(extraCmds)
        }

        val statusMsg = if (capturedAny) {
            // Preserve the session's initial timestamp key so live updates and final save never create duplicate Paseo rows.
            val finalRecordTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
            vitalsSessionRecordTs = health.upsertSessionVitals(
                previousTsMs = vitalsSessionRecordTs,
                newTsMs = finalRecordTs,
                hrAvg = hrAvg,
                hrMin = hrMin,
                hrMax = hrMax,
                spo2Avg = spo2Avg,
                spo2Min = spo2Min,
                spo2Max = spo2Max,
                manual = vitalsSessionManual,
            )
            // Anchor next automatic measurement to this exact completion timestamp!
            store.setLastVitalsMeasureAtMs(now)
            appendLog(
                "VITALS",
                "Saved ($reason, manual=$vitalsSessionManual): HR=$hrMin/$hrAvg/$hrMax bpm (${hrCollected.size}, $hrDiag), SpO2=$spo2Avg% (${spo2Collected.size})",
            )
            if (hrAvg == null && ble.isConnected()) {
                mainHandler.postDelayed({
                    if (ble.isConnected()) ble.enqueueCommand(Sr116Protocol.cmdGetHealthHistory(0))
                }, 1_500L)
            }
            when {
                hrAvg != null && spo2Avg != null -> "Saved · Min $hrMin · Avg $hrAvg · Max $hrMax bpm · O2 $spo2Avg%"
                hrAvg != null -> "Saved · Min $hrMin · Avg $hrAvg · Max $hrMax bpm (SpO2 no lock)"
                else -> "Saved · O2 $spo2Avg% (HR no lock: $hrDiag)"
            }
        } else {
            appendLog(
                "VITALS",
                "Ended with 0 valid readings ($reason, HR=$hrDiag, spo2Ack=$spo2AckReceived spo2Rx=$spo2RxPacketCount)",
            )
            if (ble.isConnected()) {
                mainHandler.postDelayed({
                    if (ble.isConnected()) ble.enqueueCommand(Sr116Protocol.cmdGetHealthHistory(0))
                }, 1_500L)
            }
            "No lock (HR $hrDiag · O2 ${if (spo2AckReceived) "ack" else "no-ack"}/$spo2RxPacketCount) — tighten ring & retry"
        }

        vitalsPhase = VitalsPhase.IDLE
        vitalsSessionRecordTs = 0L
        hrOpenSentAtMs = 0L
        spo2OpenSentAtMs = 0L
        updateState {
            copy(
                latestHr = health.latestHeartRate(),
                latestSpo2 = health.latestSpo2(),
                measuringHr = false,
                measuringSpo2 = false,
                vitalsMeasureStatus = statusMsg,
                healthRevision = now,
            )
        }
        if (capturedAny) {
            rescheduleAutoVitalsMeasure(anchorMs = now)
        } else if (!vitalsSessionManual) {
            // Auto run missed a lock — try again on next interval from now rather than tight-looping.
            rescheduleAutoVitalsMeasure(anchorMs = now)
        }
        refreshNotification()
        pushHealthToRingly()
    }

    fun syncAllHealthHistory() {
        if (ble.isConnected()) {
            updateState { copy(syncingSteps = true, syncingSleep = true) }
            mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
            mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
            mainHandler.postDelayed(stepsSyncTimeoutRunnable, 7_000L)
            mainHandler.postDelayed(sleepSyncTimeoutRunnable, 7_000L)
            ble.enqueueCommand(Sr116Protocol.cmdGetBattery())
            ble.enqueueCommand(Sr116Protocol.cmdGetCurrentSteps())
            ble.enqueueCommand(Sr116Protocol.cmdGetHealthHistory(0))
            ble.enqueueCommand(Sr116Protocol.cmdGetStepHistory(0))
            ble.enqueueCommand(Sr116Protocol.cmdGetSleepHistory(0))
            ble.enqueueCommand(Sr116Protocol.cmdGetHealthHistory(1))
            ble.enqueueCommand(Sr116Protocol.cmdGetSleepHistory(1))
            appendLog("HEALTH", "Requested vitals, steps, and sleep history from SR116")
        }
        pushHealthToRingly()
        maybeRunDailyHealthConnectExport()
    }

    fun exportHealthConnect(manual: Boolean = true) {
        scope.launch {
            val msg = HealthConnectExporter.exportRecent(this@RingForegroundService, health)
            val today = dayFmt.format(Date())
            if (msg.startsWith("Exported")) {
                val next = currentState().settings.copy(lastAutoHealthExportDate = today)
                store.save(next)
                updateState { copy(settings = next, lastSyncText = if (manual) msg else "Auto-exported daily · $today") }
            } else if (manual) {
                updateState { copy(lastSyncText = msg) }
            }
            appendLog("HC", msg)
        }
    }

    private fun maybeRunDailyHealthConnectExport() {
        val cfg = currentState().settings
        if (!cfg.autoHealthExportDaily) return
        val today = dayFmt.format(Date())
        if (cfg.lastAutoHealthExportDate == today) return
        scope.launch {
            if (HealthConnectExporter.hasAllPermissions(this@RingForegroundService)) {
                exportHealthConnect(manual = false)
            }
        }
    }

    // --- Lock-Screen-Only Tap Gating (Hold always stays enabled) ---

    private fun isDeviceLocked(): Boolean =
        runCatching { keyguardManager.isKeyguardLocked || !powerManager.isInteractive }.getOrDefault(false)

    private fun shouldEnableShortVideoHid(): Boolean {
        val cfg = currentState().settings
        return !cfg.tapsOnlyWhenLocked || isDeviceLocked()
    }

    private fun syncShortVideoHidForLockState() {
        if (!ble.isConnected()) return
        val want = shouldEnableShortVideoHid()
        ble.enqueueCommand(Sr116Protocol.cmdSetShortVideoControl(want), silent = true)
        appendLog("HID", "Lock-state HID 0x3B -> $want (tapsOnlyWhenLocked=${currentState().settings.tapsOnlyWhenLocked}, locked=${isDeviceLocked()})")
    }

    // --- Ring Tap Gesture Router (1x, 2x, 3x, 4x) ---

    fun handleRingTap(tapCount: Int, source: String = "ring_hid") {
        val count = tapCount.coerceIn(1, 4)
        val cfg = currentState().settings
        val isManualTest = source == "ui_test" || source == "adb_test"
        if (!isManualTest && cfg.tapsOnlyWhenLocked && !isDeviceLocked()) {
            appendLog("TAP", "Ignored ${count}x tap while unlocked (tapsOnlyWhenLocked=true)")
            return
        }
        val action = when (count) {
            1 -> cfg.tap1Action
            2 -> cfg.tap2Action
            3 -> cfg.tap3Action
            else -> cfg.tap4Action
        }
        appendLog("TAP", "${count}x tap ($source) -> ${action.label}")
        updateState {
            copy(
                lastGestureText = "Last: ${count}x tap -> ${action.label}",
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
            )
        }

        if (cfg.taskerBroadcastsEnabled) {
            val tapActionName = when (count) {
                1 -> ACTION_TASKER_TAP_1
                2 -> ACTION_TASKER_TAP_2
                3 -> ACTION_TASKER_TAP_3
                else -> ACTION_TASKER_TAP_4
            }
            val extras = mapOf(
                "gesture" to "tap_$count",
                "tap_count" to count.toString(),
                "action" to action.id,
                "ring_name" to (currentState().ringName ?: "SR116"),
                "battery" to (currentState().battery?.toString() ?: "-1"),
                "steps" to (currentState().todaySteps?.steps?.toString() ?: "0"),
                "hr" to (currentState().latestHr?.bpm?.toString() ?: "0"),
                "connected" to currentState().ringConnected.toString(),
            )
            emitTaskerBroadcast(tapActionName, extras)
            emitTaskerBroadcast(ACTION_TASKER_GESTURE, extras)
        }

        executeTapAction(action, count)
    }

    private fun executeTapAction(action: GestureAction, tapCount: Int) {
        when (action) {
            GestureAction.MEDIA_PLAY_PAUSE -> {
                audio.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                appendLog("MEDIA", "Dispatched KEYCODE_MEDIA_PLAY_PAUSE (${tapCount}x tap)")
            }
            GestureAction.MEDIA_NEXT -> {
                audio.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                appendLog("MEDIA", "Dispatched KEYCODE_MEDIA_NEXT (${tapCount}x tap)")
            }
            GestureAction.MEDIA_PREV -> {
                audio.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                appendLog("MEDIA", "Dispatched KEYCODE_MEDIA_PREVIOUS (${tapCount}x tap)")
            }
            GestureAction.SYSTEM_ASSISTANT -> {
                audio.playToneTap()
                launchSystemGeminiAssistant()
            }
            GestureAction.READ_STATUS -> speakQuickRingStatus()
            GestureAction.PASEO_PTT -> {
                if (pttSessionActive) stopPushToTalk(fromRing = true) else startPushToTalk(fromRing = true)
            }
            GestureAction.GEMINI_VOICE -> {
                if (pttSessionActive) stopPushToTalk(fromRing = true)
                else startPushToTalk(fromRing = true, forcePlatform = VoicePlatformId.GEMINI_API)
            }
            GestureAction.TASKER_ONLY, GestureAction.NONE -> {}
        }
    }

    private fun speakQuickRingStatus() {
        val st = currentState()
        val lang = if (st.settings.voiceLanguage == "it") "it" else "en"
        val bat = st.battery
        val steps = st.todaySteps?.steps
        val hr = st.latestHr?.bpm
        val msg = if (lang == "it") {
            buildString {
                append("Anello ")
                if (bat != null) append("al $bat percento") else append("connesso")
                if (steps != null) append(", $steps passi oggi")
                if (hr != null) append(", battito $hr")
                append(".")
            }
        } else {
            buildString {
                append("Ring ")
                if (bat != null) append("at $bat percent") else append("connected")
                if (steps != null) append(", $steps steps today")
                if (hr != null) append(", heart rate $hr")
                append(".")
            }
        }
        if (audio.shouldSpeak(st.settings.outputPolicy)) {
            audio.speakText(msg, lang)
        } else {
            postReplyNotification("Ringly Status", msg)
        }
    }

    fun launchSystemGeminiAssistant() {
        appendLog("ASST", "Launching Phone Gemini Assistant")
        val voiceIntent = Intent(Intent.ACTION_VOICE_COMMAND).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val assistIntent = Intent(Intent.ACTION_ASSIST).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(voiceIntent) }.onFailure {
            runCatching { startActivity(assistIntent) }.onFailure { err ->
                appendLog("ERR", "Could not launch system assistant: ${err.message}")
            }
        }
    }

    // --- Priority-Ordered Platform & Microphone Selection ---

    private fun resolveActivePlatform(
        cfg: PlatformSettings,
        forced: VoicePlatformId? = null,
        exclude: Set<VoicePlatformId> = emptySet(),
    ): VoicePlatformId? {
        if (forced != null && forced !in exclude) return forced
        for (plat in VoicePlatformId.normalize(cfg.platformPriority)) {
            if (plat in exclude || !cfg.isPlatformEnabled(plat)) continue
            when (plat) {
                VoicePlatformId.PASEO -> if (relay.isConnected()) return VoicePlatformId.PASEO
                VoicePlatformId.PHONE_ASSISTANT -> return VoicePlatformId.PHONE_ASSISTANT
                VoicePlatformId.GEMINI_API -> if (cfg.geminiApiKey.isNotBlank()) return VoicePlatformId.GEMINI_API
            }
        }
        return null
    }

    private fun pickMicSource(cfg: PlatformSettings, allowRingMic: Boolean): MicSourceId {
        for (src in MicSourceId.normalize(cfg.micInputOrder)) {
            when (src) {
                MicSourceId.RING -> if (allowRingMic && ble.isConnected() && !ringAudioRejectedForConn) return MicSourceId.RING
                MicSourceId.EARBUDS -> if (audio.hasEarbudsWithMic()) return MicSourceId.EARBUDS
                MicSourceId.PHONE -> return MicSourceId.PHONE
            }
        }
        return MicSourceId.PHONE
    }

    private fun fallbackFromRingMic(reason: String) {
        if (!pttSessionActive || pttRingMicFailedToFallback) return
        mainHandler.removeCallbacks(ringMicFallbackRunnable)
        pttRingMicFailedToFallback = true
        ringMicStage = 0
        val nextMic = pickMicSource(currentState().settings, allowRingMic = false)
        pttActiveMicSource = nextMic
        audio.beginPhoneMicCapture(preferEarbudsMic = (nextMic == MicSourceId.EARBUDS))
        appendLog("MIC", "$reason -> ${nextMic.label}")
        updateState { copy(pttStatusText = "Listening (${nextMic.label})…") }
    }

    // --- Push-To-Talk Voice Engine ---

    fun startPushToTalk(fromRing: Boolean, forcePlatform: VoicePlatformId? = null) {
        val cfg = currentState().settings
        if (fromRing) {
            when (cfg.holdAction) {
                GestureAction.NONE -> return
                GestureAction.TASKER_ONLY -> {
                    if (cfg.taskerBroadcastsEnabled) {
                        emitTaskerBroadcast(ACTION_TASKER_HOLD_START, mapOf("from_ring" to "true"))
                        emitTaskerBroadcast(ACTION_TASKER_GESTURE, mapOf("gesture" to "hold_start"))
                    }
                    return
                }
                GestureAction.SYSTEM_ASSISTANT -> {
                    audio.playToneTap()
                    launchSystemGeminiAssistant()
                    return
                }
                GestureAction.MEDIA_PLAY_PAUSE, GestureAction.MEDIA_NEXT, GestureAction.MEDIA_PREV, GestureAction.READ_STATUS -> {
                    executeTapAction(cfg.holdAction, 0)
                    return
                }
                else -> {}
            }
        }

        if (pttSessionActive) return
        val effectiveForced = forcePlatform ?: if (fromRing && cfg.holdAction == GestureAction.GEMINI_VOICE) {
            VoicePlatformId.GEMINI_API
        } else {
            null
        }
        val target = resolveActivePlatform(cfg, effectiveForced)
        if (target == null) {
            audio.playToneError()
            updateState { copy(pttStatusText = "No enabled voice platform available") }
            return
        }

        // If the highest-priority available platform is Phone Gemini Assistant, launch immediately!
        if (target == VoicePlatformId.PHONE_ASSISTANT) {
            audio.playToneTap()
            updateState { copy(pttActive = false, pttStatusText = "Launched Phone Gemini Assistant") }
            launchSystemGeminiAssistant()
            return
        }

        pttSessionActive = true
        pttForcePlatform = effectiveForced
        pttRingMicFailedToFallback = false
        loggedFirstRingOpus = false
        ringMicStage = 0
        pttStartedAtMs = System.currentTimeMillis()
        audio.stopPlayback()
        audio.playToneStart()

        val chosenMic = pickMicSource(cfg, allowRingMic = true)
        pttActiveMicSource = chosenMic

        if (chosenMic == MicSourceId.RING) {
            ringMicStage = 1
            audio.beginRingMicCapture()
            ble.sendImmediate(Sr116Protocol.cmdQueryAudioState())
            mainHandler.postDelayed({
                if (pttSessionActive && !pttRingMicFailedToFallback && ringMicStage == 1) {
                    ble.sendImmediate(Sr116Protocol.cmdControlAudioMode(Sr116Protocol.AUDIO_ONLINE_RECORDING))
                }
            }, 60L)
            updateState { copy(pttActive = true, pttStatusText = "Listening (Smart Ring Mic)…") }
            appendLog("PTT", "Start (ring -> ${target.label}, fromRing=$fromRing)")
            mainHandler.removeCallbacks(ringMicFallbackRunnable)
            mainHandler.postDelayed(ringMicFallbackRunnable, 750L)
        } else {
            audio.beginPhoneMicCapture(preferEarbudsMic = (chosenMic == MicSourceId.EARBUDS))
            updateState { copy(pttActive = true, pttStatusText = "Listening (${chosenMic.label} -> ${target.label})…") }
            appendLog("PTT", "Start (${chosenMic.id} -> ${target.id}, fromRing=$fromRing)")
        }

        if (cfg.taskerBroadcastsEnabled) {
            emitTaskerBroadcast(ACTION_TASKER_HOLD_START, mapOf("from_ring" to fromRing.toString()))
            emitTaskerBroadcast(ACTION_TASKER_PTT, mapOf("event" to "ptt_down", "from_ring" to fromRing.toString()))
        }
        if (currentState().ringConnected) {
            startForegroundCompat(requireMicType = true)
        }
        refreshNotification()
    }

    fun stopPushToTalk(fromRing: Boolean) {
        val cfg = currentState().settings
        if (fromRing && cfg.holdAction == GestureAction.TASKER_ONLY) {
            if (cfg.taskerBroadcastsEnabled) {
                emitTaskerBroadcast(ACTION_TASKER_HOLD_END, mapOf("from_ring" to "true"))
                emitTaskerBroadcast(ACTION_TASKER_GESTURE, mapOf("gesture" to "hold_end"))
            }
            return
        }
        if (!pttSessionActive) return
        pttSessionActive = false
        ringMicStage = 0
        mainHandler.removeCallbacks(ringMicFallbackRunnable)
        audio.playToneStop()

        if (cfg.taskerBroadcastsEnabled) {
            emitTaskerBroadcast(ACTION_TASKER_HOLD_END, mapOf("from_ring" to fromRing.toString()))
            emitTaskerBroadcast(ACTION_TASKER_PTT, mapOf("event" to "ptt_up", "from_ring" to fromRing.toString()))
        }

        val holdDurationMs = System.currentTimeMillis() - pttStartedAtMs
        if (pttActiveMicSource == MicSourceId.RING && !pttRingMicFailedToFallback) {
            ble.sendImmediate(Sr116Protocol.cmdControlAudioMode(Sr116Protocol.AUDIO_STOP))
            mainHandler.postDelayed({
                val ringPcm = audio.finishRingMicCapture()
                dispatchCapturedPcm(ringPcm, "ring_mic", holdDurationMs)
            }, 180L)
            updateState { copy(pttActive = false, pttStatusText = "Finishing ring audio…") }
            return
        }

        if (ble.isConnected() && !ringAudioRejectedForConn && pttRingMicFailedToFallback) {
            ble.sendImmediate(Sr116Protocol.cmdControlAudioMode(Sr116Protocol.AUDIO_STOP))
            audio.finishRingMicCapture()
        }
        val pcmBytes = audio.finishPhoneMicCapture()
        updateState { copy(pttActive = false) }
        dispatchCapturedPcm(pcmBytes, "phone_mic", holdDurationMs)
    }

    fun submitTextPtt(prompt: String, forcePlatform: String = "auto") {
        val cfg = currentState().settings
        lastCapturedPcmForFallback = null
        val forced = when (forcePlatform) {
            "paseo" -> VoicePlatformId.PASEO
            "gemini", "gemini_api" -> VoicePlatformId.GEMINI_API
            "phone_assistant" -> VoicePlatformId.PHONE_ASSISTANT
            else -> null
        }
        val target = resolveActivePlatform(cfg, forced)
        when (target) {
            VoicePlatformId.PASEO -> sendToPaseo(pcmBytes = null, textPrompt = prompt, sourceLabel = "phone_mic")
            VoicePlatformId.GEMINI_API -> runGeminiApi(pcm16 = null, textPrompt = prompt)
            VoicePlatformId.PHONE_ASSISTANT -> launchSystemGeminiAssistant()
            null -> {
                updateState { copy(pttStatusText = "No enabled voice platform available") }
                audio.playToneError()
            }
        }
    }

    private fun dispatchCapturedPcm(pcmBytes: ByteArray, sourceLabel: String, holdDurationMs: Long) {
        appendLog("PTT", "Captured ${pcmBytes.size}B PCM16 in ${holdDurationMs}ms ($sourceLabel)")
        if (pcmBytes.size < 3200) {
            updateState { copy(pttActive = false, pttStatusText = "Hold button longer while speaking") }
            audio.playToneError()
            refreshNotification()
            return
        }

        val cfg = currentState().settings
        lastCapturedPcmForFallback = pcmBytes
        val target = resolveActivePlatform(cfg, pttForcePlatform)
        when (target) {
            VoicePlatformId.PASEO -> sendToPaseo(pcmBytes = pcmBytes, textPrompt = "", sourceLabel = sourceLabel)
            VoicePlatformId.GEMINI_API -> runGeminiApi(pcm16 = pcmBytes, textPrompt = null)
            VoicePlatformId.PHONE_ASSISTANT -> {
                lastCapturedPcmForFallback = null
                launchSystemGeminiAssistant()
            }
            null -> {
                lastCapturedPcmForFallback = null
                audio.playToneError()
                updateState { copy(pttStatusText = "No enabled platform available") }
            }
        }
        refreshNotification()
    }

    private fun sendToPaseo(pcmBytes: ByteArray?, textPrompt: String, sourceLabel: String) {
        val cfg = currentState().settings
        val speakWanted = audio.shouldSpeak(cfg.outputPolicy)
        val skipServerTts = !speakWanted || cfg.paseoTtsMode == TtsEngineMode.PHONE_NEURAL
        val langParam = if (cfg.voiceLanguage == "auto") "" else cfg.voiceLanguage
        val b64 = if (pcmBytes != null) Base64.encodeToString(pcmBytes, Base64.NO_WRAP) else ""

        updateState { copy(pttActive = false, pttStatusText = "Asking Paseo…") }
        relay.submitPtt(
            audioBase64 = b64,
            format = "pcm16",
            sampleRate = 16000,
            source = sourceLabel,
            textOverride = textPrompt,
            skipTts = skipServerTts,
            modelOverride = cfg.paseoModel,
            thinkingOverride = cfg.paseoThinkingLevel,
            language = langParam,
            accountOverride = cfg.paseoAccountId,
        )
    }

    private fun runGeminiApi(pcm16: ByteArray?, textPrompt: String?) {
        val cfg = currentState().settings
        updateState {
            copy(
                pttActive = false,
                pttStatusText = "Asking ${cfg.geminiModel}…",
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
            )
        }
        appendLog("GEM", "Sending turn to ${cfg.geminiModel} (thinking=${cfg.geminiThinkingLevel})")

        val ringCtx = buildRingTelemetryContext()
        scope.launch {
            val res = GeminiClient.askWithAudio(
                apiKey = cfg.geminiApiKey,
                model = cfg.geminiModel,
                pcm16 = pcm16,
                textPrompt = textPrompt,
                ringContext = ringCtx,
                languageHint = cfg.voiceLanguage,
                thinkingLevel = cfg.geminiThinkingLevel,
            )
            lastCapturedPcmForFallback = null

            if (res.ok && res.replyText.isNotBlank()) {
                appendLog("GEM", "Reply (${res.language}): ${res.replyText.take(120)}")
                deliverSpokenReply(
                    platformLabel = "Gemini (${cfg.geminiModel})",
                    replyText = res.replyText,
                    language = res.language,
                    policy = cfg.outputPolicy,
                    serverAudioBase64 = "",
                    serverMimeType = "",
                )
            } else {
                audio.playToneError()
                val errMsg = res.error ?: "Gemini API failed"
                appendLog("ERR", errMsg)
                updateState { copy(pttStatusText = errMsg) }
            }
            refreshNotification()
        }
    }

    private fun deliverSpokenReply(
        platformLabel: String,
        replyText: String,
        language: String,
        policy: SpeakPolicy,
        serverAudioBase64: String,
        serverMimeType: String,
    ) {
        val buds = audio.isEarbudsOrHeadsetConnected()
        val speakNow = audio.shouldSpeak(policy)
        updateState { copy(earbudsConnected = buds, earbudsHasMic = audio.hasEarbudsWithMic()) }

        postReplyNotification("$platformLabel · ${language.uppercase()}", replyText)

        if (!speakNow) {
            val reason = if (policy == SpeakPolicy.EARBUDS_ONLY) "earbuds off — silent" else "muted"
            updateState { copy(pttStatusText = "Reply ready ($reason)") }
            appendLog("TTS", "Skipped speaking ($reason)")
            return
        }

        if (serverAudioBase64.isNotBlank()) {
            updateState { copy(pttStatusText = "Speaking reply ($platformLabel)…") }
            audio.playBase64Audio(serverAudioBase64, serverMimeType) {
                updateState { copy(pttStatusText = "Ready — hold ring button to speak") }
            }
        } else {
            updateState { copy(pttStatusText = "Speaking (${language.uppercase()})…") }
            audio.speakText(replyText, language) {
                updateState { copy(pttStatusText = "Ready — hold ring button to speak") }
            }
        }
    }

    private fun buildRingTelemetryContext(): String {
        val st = currentState()
        val parts = ArrayList<String>()
        st.battery?.let { parts.add("battery=${it}%") }
        st.todaySteps?.let { parts.add("steps=${it.steps}, kcal=${it.calories}") }
        st.latestHr?.let { parts.add("heartRate=${it.bpm}bpm") }
        st.latestSpo2?.let { parts.add("spo2=${it.percent}%") }
        return parts.joinToString(", ")
    }

    // --- Sr116BleManager.Listener ---

    override fun onConnectionChanged(connected: Boolean, deviceName: String?, address: String?, detail: String) {
        if (connected && !address.isNullOrBlank()) store.setRingAddress(address)
        if (connected && !deviceName.isNullOrBlank()) hidMonitor.setExpectedRingName(deviceName)
        if (!connected) {
            stopFindRing()
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            clearVitalsTimers()
            mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
            mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
            vitalsPhase = VitalsPhase.IDLE
            synchronized(hrSessionSamples) { hrSessionSamples.clear() }
            synchronized(spo2SessionSamples) { spo2SessionSamples.clear() }
            vitalsSessionRecordTs = 0L
            hrOpenSentAtMs = 0L
            spo2OpenSentAtMs = 0L
        }
        val hidActive = ensureHidMonitorStarted()
        updateState {
            copy(
                ringConnected = connected,
                ringName = deviceName ?: ringName,
                ringAddress = address ?: ringAddress,
                ringStatusText = detail,
                physicalTapCaptureActive = hidActive,
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
                measuringHr = if (connected) measuringHr else false,
                measuringSpo2 = if (connected) measuringSpo2 else false,
                syncingSteps = if (connected) syncingSteps else false,
                syncingSleep = if (connected) syncingSleep else false,
            )
        }
        appendLog("BLE", detail)
        mainHandler.removeCallbacks(offlineDismissRunnable)
        if (connected) {
            startForegroundCompat(forceNotify = true)
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
        } else {
            stopForegroundNotification()
        }
        if (connected) {
            ringAudioRejectedForConn = false
            mainHandler.postDelayed({
                if (ble.isConnected()) {
                    // Apply physical tap HID (0x3B) according to lock-screen mode, keep Camera Shake (0x46) off,
                    // and turn off the ring's fixed-clock (:59) auto-HR so Ringly's anchored timer controls cadence.
                    syncShortVideoHidForLockState()
                    ble.enqueueCommand(Sr116Protocol.cmdSetCameraControl(false))
                    disableRingFixedClockAutoHr()
                }
            }, 900L)
            mainHandler.postDelayed({ syncAllHealthHistory() }, 2500L)
        }
    }

    override fun onPacket(packet: Sr116Protocol.Packet) {
        when (packet) {
            is Sr116Protocol.Packet.Battery -> {
                updateState { copy(battery = packet.percent, charging = packet.charging) }
                refreshNotification()
                scheduleHealthSync()
            }
            is Sr116Protocol.Packet.DeviceInfo -> {
                val fw = "v${packet.firmwareVersion} (${packet.manufacturerCode}/${packet.productModel})"
                updateState { copy(firmware = fw) }
                appendLog("INFO", "Device $fw")
            }
            is Sr116Protocol.Packet.DeviceFeatures -> {
                appendLog("INFO", "Features: remoteRec=${packet.remoteRecording} storage=${packet.recordingStorage}")
            }
            is Sr116Protocol.Packet.ButtonEvent -> {
                appendLog("BTN", "raw=${packet.rawValue} pressed=${packet.pressed} gesture=${packet.gestureCode}")
                when (packet.pressed) {
                    true -> startPushToTalk(fromRing = true)
                    false -> stopPushToTalk(fromRing = true)
                    null -> {
                        val count = when (packet.gestureCode) {
                            2 -> 2
                            3 -> 3
                            4 -> 4
                            else -> 1
                        }
                        handleRingTap(count, source = "ring_gatt_0x28")
                    }
                }
            }
            is Sr116Protocol.Packet.AudioData -> {
                if (pttSessionActive && packet.opusFrames.isNotEmpty()) {
                    if (!loggedFirstRingOpus) {
                        loggedFirstRingOpus = true
                        appendLog("AUD", "Ring Opus stream active (${packet.opusFrames.size} frames/pkt)")
                    }
                    audio.appendRingOpusFrames(packet.opusFrames)
                }
            }
            is Sr116Protocol.Packet.AudioState -> {
                appendLog("AUD", "cmd=0x%02X state=%d ext=%d".format(packet.command, packet.state, packet.extOrAction))
                // 4x physical tap triggers SR116 onboard offline recording (0x2F state bit 4); always cancel & fire tap4.
                if (packet.command == Sr116Protocol.CMD_AUDIO_STATE && (packet.state and 16) != 0 && !pttSessionActive) {
                    ble.sendImmediate(Sr116Protocol.cmdStopOfflineRecording())
                    val tap4 = currentState().settings.tap4Action
                    if (tap4 != GestureAction.NONE) {
                        handleRingTap(4, source = "ring_offline_trigger")
                    }
                }
                if (pttSessionActive && pttActiveMicSource == MicSourceId.RING && !pttRingMicFailedToFallback &&
                    packet.command == Sr116Protocol.CMD_AUDIO_CONTROL && packet.state == 0
                ) {
                    if (ringMicStage == 1 && packet.extOrAction == Sr116Protocol.AUDIO_ONLINE_RECORDING) {
                        ringMicStage = 2
                        ble.sendImmediate(Sr116Protocol.cmdControlAudioMode(Sr116Protocol.AUDIO_AI_DIALOG))
                        appendLog("PTT", "Mode 1 rejected -> trying mode 2")
                    } else if (ringMicStage == 2 && packet.extOrAction == Sr116Protocol.AUDIO_AI_DIALOG) {
                        ringAudioRejectedForConn = true
                        fallbackFromRingMic("Ring firmware rejected live Opus audio")
                    }
                }
            }
            is Sr116Protocol.Packet.HeartRateAck -> {
                if (packet.opened && isHrPhaseActive()) {
                    hrAckReceived = true
                    mainHandler.removeCallbacks(hrAckRetryRunnable)
                    appendLog("VITALS", "Ring ACKed 0x0007 HR start — awaiting ~13s PPG lock")
                    val spSnap = synchronized(spo2SessionSamples) { spo2SessionSamples.toList() }
                    val prefix = if (spSnap.isNotEmpty()) "O2 ${spSnap.average().roundToInt()}% · " else ""
                    updateState {
                        copy(vitalsMeasureStatus = "${prefix}Measuring Heart Rate — keep finger still (~15s)…")
                    }
                }
            }
            is Sr116Protocol.Packet.HeartRateFinished -> {
                if (isHrPhaseActive()) {
                    val elapsedSinceOpen = if (hrOpenSentAtMs > 0L) System.currentTimeMillis() - hrOpenSentAtMs else -1L
                    if (elapsedSinceOpen < 2_500L) {
                        appendLog("VITALS", "Ignored early/stale 0x0011 HR end (${elapsedSinceOpen}ms since 0x0007)")
                        return
                    }
                    hrEndCount += 1
                    val hasSamples = synchronized(hrSessionSamples) { hrSessionSamples.isNotEmpty() }
                    if (hasSamples) {
                        if (vitalsPhase == VitalsPhase.HR) finishHrPhaseAndStartSpo2(reason = "ring_end")
                        else finalizeVitalsMeasurement(reason = "hr_retry_ring_end")
                    } else if (vitalsPhase == VitalsPhase.HR && !hrEarlyRetryUsed && ble.isConnected()) {
                        // Ring ended HR before pulse lock (e.g. hand moved after tap); retry once with LoraFit order.
                        hrEarlyRetryUsed = true
                        appendLog("VITALS", "Ring sent 0x0011 with 0 HR samples — retrying HR once")
                        updateState { copy(vitalsMeasureStatus = "Re-locking Heart Rate — keep finger still…") }
                        mainHandler.postDelayed({
                            if (vitalsPhase == VitalsPhase.HR && ble.isConnected()) {
                                launchHrSensorSequence(timeoutMs = 28_000L, lorafitOrder = true)
                            }
                        }, 500L)
                    } else if (vitalsPhase == VitalsPhase.HR) {
                        finishHrPhaseAndStartSpo2(reason = "ring_end_empty")
                    } else {
                        finalizeVitalsMeasurement(reason = "hr_retry_ring_end_empty")
                    }
                } else {
                    appendLog("HR", "Ring sent 0x0011 HR finished")
                }
            }
            is Sr116Protocol.Packet.HeartRate -> {
                if (isHrPhaseActive()) {
                    hrAckReceived = true
                    hrRxPacketCount += 1
                    mainHandler.removeCallbacks(hrAckRetryRunnable)
                }
                if (packet.bpm !in 30..240) {
                    appendLog("HR", "Warm-up HR packet ignored (bpm=${packet.bpm}, rx=$hrRxPacketCount)")
                    if (isHrPhaseActive()) {
                        updateState {
                            copy(vitalsMeasureStatus = "Heart Rate sensor locking pulse… ($hrRxPacketCount)")
                        }
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (isHrPhaseActive()) {
                    val snapshot = synchronized(hrSessionSamples) {
                        hrSessionSamples.add(packet.bpm)
                        hrSessionSamples.toList()
                    }
                    val spSnap = synchronized(spo2SessionSamples) { spo2SessionSamples.toList() }
                    if (hrFirstValidMs == 0L) {
                        hrFirstValidMs = now
                        mainHandler.removeCallbacks(hrPhaseAdvanceRunnable)
                        mainHandler.postDelayed(hrPhaseAdvanceRunnable, 8_000L)
                    }
                    val liveMin = snapshot.min()
                    val liveMax = snapshot.max()
                    val liveAvg = snapshot.average().roundToInt()
                    val spAvg = if (spSnap.isNotEmpty()) spSnap.average().roundToInt() else null
                    val spMin = spSnap.minOrNull()
                    val spMax = spSnap.maxOrNull()
                    val sessionTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
                    vitalsSessionRecordTs = health.upsertSessionVitals(
                        previousTsMs = vitalsSessionRecordTs,
                        newTsMs = sessionTs,
                        hrAvg = liveAvg,
                        hrMin = liveMin,
                        hrMax = liveMax,
                        spo2Avg = spAvg,
                        spo2Min = spMin,
                        spo2Max = spMax,
                        manual = vitalsSessionManual,
                    )
                    val suffix = if (spAvg != null) " · O2 $spAvg%" else " · Oxygen next…"
                    updateState {
                        copy(
                            latestHr = health.latestHeartRate(),
                            latestSpo2 = health.latestSpo2(),
                            vitalsMeasureStatus = "HR ${packet.bpm} bpm (Min $liveMin · Avg $liveAvg · Max $liveMax)$suffix",
                            healthRevision = now,
                        )
                    }
                    refreshNotification()
                    scheduleHealthSync()
                    appendLog("HR", "Live sample ${packet.bpm} bpm (n=${snapshot.size}, min=$liveMin avg=$liveAvg max=$liveMax)")
                    if (snapshot.size >= 8 && now - hrFirstValidMs >= 5_000L) {
                        if (vitalsPhase == VitalsPhase.HR) finishHrPhaseAndStartSpo2(reason = "samples")
                        else finalizeVitalsMeasurement(reason = "hr_retry_samples")
                    }
                } else {
                    val accurateTs = if (packet.timestampMs > 0L && abs(now - packet.timestampMs) <= 3 * 60_000L) {
                        packet.timestampMs
                    } else {
                        now
                    }
                    health.addHeartRate(accurateTs, packet.bpm)
                    updateState {
                        copy(
                            latestHr = health.latestHeartRate(),
                            healthRevision = now,
                        )
                    }
                    appendLog("HR", "${packet.bpm} bpm")
                    refreshNotification()
                    scheduleHealthSync()
                }
            }
            is Sr116Protocol.Packet.Spo2Ack -> {
                if (packet.opened != false && vitalsPhase == VitalsPhase.SPO2) {
                    spo2AckReceived = true
                    mainHandler.removeCallbacks(spo2AckRetryRunnable)
                    appendLog("VITALS", "Ring ACKed 0x0017 SpO2 start — awaiting optical lock")
                    val hrSnap = synchronized(hrSessionSamples) { hrSessionSamples.toList() }
                    val prefix = if (hrSnap.isNotEmpty()) "HR ${hrSnap.average().roundToInt()} bpm · " else ""
                    updateState {
                        copy(vitalsMeasureStatus = "${prefix}Measuring Blood Oxygen — keep finger still…")
                    }
                }
            }
            is Sr116Protocol.Packet.Spo2 -> {
                if (vitalsPhase == VitalsPhase.SPO2) {
                    spo2AckReceived = true
                    spo2RxPacketCount += 1
                    mainHandler.removeCallbacks(spo2AckRetryRunnable)
                }
                if (packet.percent !in 50..100) {
                    appendLog("SPO2", "Warm-up SpO2 packet ignored (percent=${packet.percent}, rx=$spo2RxPacketCount)")
                    if (vitalsPhase == VitalsPhase.SPO2) {
                        updateState {
                            copy(vitalsMeasureStatus = "Blood Oxygen sensor locking… ($spo2RxPacketCount)")
                        }
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (vitalsPhase == VitalsPhase.SPO2) {
                    val snapshot = synchronized(spo2SessionSamples) {
                        spo2SessionSamples.add(packet.percent)
                        spo2SessionSamples.toList()
                    }
                    val hrSnap = synchronized(hrSessionSamples) { hrSessionSamples.toList() }
                    if (spo2FirstValidMs == 0L) {
                        spo2FirstValidMs = now
                        mainHandler.removeCallbacks(spo2PhaseFinalizeRunnable)
                        mainHandler.postDelayed(spo2PhaseFinalizeRunnable, 6_000L)
                    }
                    val liveSpo2Min = snapshot.min()
                    val liveSpo2Max = snapshot.max()
                    val liveSpo2Avg = snapshot.average().roundToInt()
                    val hrAvg = if (hrSnap.isNotEmpty()) hrSnap.average().roundToInt() else null
                    val hrMin = hrSnap.minOrNull()
                    val hrMax = hrSnap.maxOrNull()
                    val sessionTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
                    vitalsSessionRecordTs = health.upsertSessionVitals(
                        previousTsMs = vitalsSessionRecordTs,
                        newTsMs = sessionTs,
                        hrAvg = hrAvg,
                        hrMin = hrMin,
                        hrMax = hrMax,
                        spo2Avg = liveSpo2Avg,
                        spo2Min = liveSpo2Min,
                        spo2Max = liveSpo2Max,
                        manual = vitalsSessionManual,
                    )
                    val hrPrefix = if (hrAvg != null) "HR $hrAvg bpm · " else ""
                    updateState {
                        copy(
                            latestHr = health.latestHeartRate(),
                            latestSpo2 = health.latestSpo2(),
                            vitalsMeasureStatus = "${hrPrefix}O2 ${packet.percent}% (${snapshot.size} samples)…",
                            healthRevision = now,
                        )
                    }
                    refreshNotification()
                    scheduleHealthSync()
                    appendLog("SPO2", "Live sample ${packet.percent}% (n=${snapshot.size}, avg=$liveSpo2Avg)")
                    if (snapshot.size >= 4 && now - spo2FirstValidMs >= 3_500L) {
                        finishSpo2Phase(reason = "samples")
                    }
                } else {
                    val accurateTs = if (packet.timestampMs > 0L && abs(now - packet.timestampMs) <= 3 * 60_000L) {
                        packet.timestampMs
                    } else {
                        now
                    }
                    health.addSpo2(accurateTs, packet.percent)
                    updateState {
                        copy(
                            latestSpo2 = health.latestSpo2(),
                            healthRevision = now,
                        )
                    }
                    appendLog("SPO2", "${packet.percent}%")
                    refreshNotification()
                    scheduleHealthSync()
                }
            }
            is Sr116Protocol.Packet.Spo2Finished -> {
                if (vitalsPhase == VitalsPhase.SPO2) {
                    val elapsedSinceOpen = if (spo2OpenSentAtMs > 0L) System.currentTimeMillis() - spo2OpenSentAtMs else -1L
                    if (elapsedSinceOpen < 2_500L) {
                        appendLog("VITALS", "Ignored early/stale 0x0019 SpO2 end (${elapsedSinceOpen}ms since 0x0017)")
                        return
                    }
                    finishSpo2Phase(reason = "ring_end")
                } else {
                    appendLog("SPO2", "Measurement finished")
                }
            }
            is Sr116Protocol.Packet.Temperature -> {
                // Skin temperature sensor on SR116 is fixed at 31.0 C and removed.
            }
            is Sr116Protocol.Packet.CurrentSteps -> {
                health.updateSteps(packet.timestampMs, packet.steps, packet.distanceMeters, packet.calories, authoritative = true)
                mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
                updateState {
                    copy(
                        todaySteps = health.todaySteps(),
                        syncingSteps = false,
                        healthRevision = System.currentTimeMillis(),
                    )
                }
                appendLog("STEP", "${packet.steps} steps, ${packet.calories} kcal")
                refreshNotification()
                scheduleHealthSync()
            }
            is Sr116Protocol.Packet.StepHistory -> {
                val maxEntry = packet.entries.maxByOrNull { it.steps }
                if (maxEntry != null && maxEntry.steps > 0 && maxEntry.timestampMs > 0L) {
                    health.updateSteps(maxEntry.timestampMs, maxEntry.steps, maxEntry.distanceMeters, maxEntry.calories, authoritative = false)
                    updateState { copy(todaySteps = health.todaySteps(), healthRevision = System.currentTimeMillis()) }
                    refreshNotification()
                    scheduleHealthSync()
                }
                if (packet.currentPacket == packet.totalPackets) {
                    mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
                    updateState { copy(syncingSteps = false) }
                }
            }
            is Sr116Protocol.Packet.SleepHistory -> {
                packet.entries.forEach { health.addSleepPoint(it.timestampMs, it.stage) }
                updateState { copy(latestSleep = health.latestSleep(), healthRevision = System.currentTimeMillis()) }
                if (packet.currentPacket == packet.totalPackets) {
                    mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
                    updateState { copy(syncingSleep = false) }
                    appendLog("SLEEP", "Synced sleep records")
                    scheduleHealthSync()
                }
            }
            is Sr116Protocol.Packet.HealthHistory -> {
                packet.entries.forEach {
                    if (it.heartRate > 0) health.addHeartRate(it.timestampMs, it.heartRate)
                    if (it.spo2 > 0) health.addSpo2(it.timestampMs, it.spo2)
                }
                updateState {
                    copy(
                        latestHr = health.latestHeartRate(),
                        latestSpo2 = health.latestSpo2(),
                        healthRevision = System.currentTimeMillis(),
                    )
                }
                if (packet.currentPacket == packet.totalPackets) {
                    appendLog("HEALTH", "Synced periodic vitals")
                    refreshNotification()
                    scheduleHealthSync()
                    maybeRunDailyHealthConnectExport()
                }
            }
            is Sr116Protocol.Packet.ShortVideoControl -> {
                val want = shouldEnableShortVideoHid()
                if (packet.enabled != want && ble.isConnected()) {
                    ble.enqueueCommand(Sr116Protocol.cmdSetShortVideoControl(want), silent = true)
                }
            }
            is Sr116Protocol.Packet.CameraControl -> {
                if (packet.enabled && ble.isConnected()) {
                    ble.enqueueCommand(Sr116Protocol.cmdSetCameraControl(false))
                }
            }
            is Sr116Protocol.Packet.OfflineFileCount -> {
                updateState { copy(offlineAudioCount = packet.count) }
            }
            is Sr116Protocol.Packet.HistoryEmpty -> {
                when (packet.command) {
                    Sr116Protocol.CMD_STEP_EMPTY -> {
                        mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
                        updateState { copy(syncingSteps = false) }
                    }
                    Sr116Protocol.CMD_SLEEP_EMPTY -> {
                        mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
                        updateState { copy(syncingSleep = false) }
                    }
                }
            }
            is Sr116Protocol.Packet.Unknown -> {
                if (isHrPhaseActive() && packet.command != Sr116Protocol.CMD_APP_HEARTBEAT && packet.command != Sr116Protocol.CMD_AUTO_HR_SETTING) {
                    synchronized(hrOtherCmds) { hrOtherCmds.add("0x%02X".format(packet.command)) }
                }
            }
        }
    }

    override fun onRawLog(direction: String, hex: String) {
        appendLog(direction, hex.take(64))
    }

    // --- PaseoRelayBridge.Listener ---

    override fun onRelayState(state: String, detail: String) {
        updateState { copy(relayState = state, relayDetail = detail) }
        refreshNotification()
        if (state == "connected") {
            // Ringly is ALWAYS the authoritative source of truth at the moment of connecting.
            pushSettingsToPaseo(currentState().settings, force = true)
            scheduleHealthSync()
        }
    }

    override fun onPaseoModels(
        defaultProvider: String,
        models: List<PaseoModelOption>,
        accounts: List<PaseoAccountOption>,
        projects: List<PaseoProjectOption>,
    ) {
        if (models.isEmpty() && accounts.isEmpty() && projects.isEmpty()) return
        updateState {
            copy(
                paseoDefaultProvider = defaultProvider.ifBlank { paseoDefaultProvider },
                paseoModels = if (models.isNotEmpty()) models else paseoModels,
                paseoAccounts = accounts,
                paseoProjects = if (projects.isNotEmpty()) projects else paseoProjects,
            )
        }
        appendLog(
            "RELAY",
            "Loaded ${models.size} Paseo models, ${accounts.size} accounts, ${projects.size} projects (default=$defaultProvider)",
        )
    }

    override fun onPttStarted(turnId: String, transcript: String, status: String, error: String) {
        when (status) {
            "pending" -> {
                updateState { copy(pttStatusText = "Heard: \"$transcript\" — asking Paseo…") }
                appendLog("STT", "\"$transcript\"")
            }
            "empty_speech" -> {
                lastCapturedPcmForFallback = null
                audio.playToneError()
                updateState { copy(pttStatusText = "Didn't catch speech — try holding longer") }
            }
            else -> {
                val cfg = currentState().settings
                val fallbackPcm = lastCapturedPcmForFallback
                val nextPlatform = resolveActivePlatform(cfg, exclude = setOf(VoicePlatformId.PASEO))
                if (nextPlatform == VoicePlatformId.GEMINI_API && fallbackPcm != null) {
                    appendLog("WARN", "Paseo error ($error) -> falling back to Gemini API")
                    runGeminiApi(pcm16 = fallbackPcm, textPrompt = null)
                } else if (nextPlatform == VoicePlatformId.PHONE_ASSISTANT) {
                    lastCapturedPcmForFallback = null
                    appendLog("WARN", "Paseo error ($error) -> falling back to Phone Gemini Assistant")
                    launchSystemGeminiAssistant()
                } else {
                    lastCapturedPcmForFallback = null
                    audio.playToneError()
                    updateState { copy(pttStatusText = "Paseo error: $error") }
                    appendLog("ERR", "PTT start failed: $error")
                }
            }
        }
    }

    override fun onPttCompleted(
        turnId: String,
        status: String,
        transcript: String,
        replyText: String,
        spokenText: String,
        detectedLanguage: String,
        audioBase64: String,
        mimeType: String,
        durationMs: Int,
        error: String?,
    ) {
        lastCapturedPcmForFallback = null
        val cfg = currentState().settings
        updateState {
            copy(
                pttStatusText = when (status) {
                    "ok" -> "Reply ready"
                    "empty_speech" -> "Empty speech"
                    else -> "Error: ${error ?: status}"
                },
            )
        }
        appendLog("REPLY", if (status == "ok") "[$detectedLanguage] ${replyText.take(120)}" else "$status: $error")

        if (status == "ok") {
            val lang = if (cfg.voiceLanguage == "it" || cfg.voiceLanguage == "en") cfg.voiceLanguage else detectedLanguage
            deliverSpokenReply(
                platformLabel = "Paseo",
                replyText = spokenText.ifBlank { replyText },
                language = lang,
                policy = cfg.outputPolicy,
                serverAudioBase64 = if (cfg.paseoTtsMode == TtsEngineMode.PASEO_SERVER) audioBase64 else "",
                serverMimeType = mimeType,
            )
        } else {
            audio.playToneError()
        }
        refreshNotification()
    }

    override fun onHealthSynced(json: String) {
        appendLog("SYNC", json.take(100))
    }

    override fun onRemoteSettingsSynced(settingsJson: String, source: String) {
        if (source == "android") return
        mainHandler.post {
            runCatching {
                val o = JSONObject(settingsJson)
                val remoteTs = o.optLong("updatedAt", 0L)
                val cur = currentState().settings

                val parsedPrio = o.optJSONArray("platformPriority")?.let { arr ->
                    (0 until arr.length()).mapNotNull { VoicePlatformId.fromId(arr.optString(it)) }
                }?.takeIf { it.isNotEmpty() }?.let { VoicePlatformId.normalize(it) } ?: cur.platformPriority

                val parsedMic = o.optJSONArray("micInputOrder")?.let { arr ->
                    (0 until arr.length()).mapNotNull { MicSourceId.fromId(arr.optString(it)) }
                }?.takeIf { it.isNotEmpty() }?.let { MicSourceId.normalize(it) } ?: cur.micInputOrder

                val outPol = SpeakPolicy.fromId(
                    o.optString("outputPolicy", o.optString("paseoSpeakPolicy", cur.outputPolicy.id)),
                )

                val rawGemModel = o.optString("geminiModel", cur.geminiModel).ifBlank { cur.geminiModel }
                val gemModel = if (rawGemModel == "gemini-helium") "gemini-4-helium" else rawGemModel

                val next = cur.copy(
                    paseoEnabled = o.optBoolean("paseoEnabled", cur.paseoEnabled),
                    phoneAssistantEnabled = o.optBoolean("phoneAssistantEnabled", cur.phoneAssistantEnabled),
                    geminiApiEnabled = o.optBoolean("geminiApiEnabled", cur.geminiApiEnabled),
                    platformPriority = parsedPrio,
                    paseoModel = o.optString("paseoModel", cur.paseoModel).ifBlank { cur.paseoModel },
                    paseoAccountId = o.optString("paseoAccountId", cur.paseoAccountId).ifBlank { "auto" },
                    paseoProjectPath = o.optString("paseoProjectPath", cur.paseoProjectPath).ifBlank { "/" },
                    paseoAutoArchiveMin = o.optInt("paseoAutoArchiveMin", cur.paseoAutoArchiveMin),
                    paseoAutoArchiveAction = o.optString("paseoAutoArchiveAction", cur.paseoAutoArchiveAction)
                        .let { if (it == "delete") "delete" else "archive" },
                    paseoThinkingLevel = o.optString("paseoThinkingLevel", cur.paseoThinkingLevel).ifBlank { "auto" },
                    paseoTtsMode = TtsEngineMode.fromId(o.optString("paseoTtsMode", cur.paseoTtsMode.id)),
                    voiceLanguage = o.optString("voiceLanguage", cur.voiceLanguage).ifBlank { "auto" },
                    geminiModel = gemModel,
                    geminiThinkingLevel = o.optString("geminiThinkingLevel", cur.geminiThinkingLevel).ifBlank { "auto" },
                    micInputOrder = parsedMic,
                    outputPolicy = outPol,
                    holdAction = GestureAction.fromId(o.optString("holdAction", cur.holdAction.id), cur.holdAction),
                    tap1Action = GestureAction.fromId(o.optString("tap1Action", cur.tap1Action.id), cur.tap1Action),
                    tap2Action = GestureAction.fromId(o.optString("tap2Action", cur.tap2Action.id), cur.tap2Action),
                    tap3Action = GestureAction.fromId(o.optString("tap3Action", cur.tap3Action.id), cur.tap3Action),
                    tap4Action = GestureAction.fromId(o.optString("tap4Action", cur.tap4Action.id), cur.tap4Action),
                    tapsOnlyWhenLocked = o.optBoolean("tapsOnlyWhenLocked", cur.tapsOnlyWhenLocked),
                    taskerBroadcastsEnabled = o.optBoolean("taskerBroadcastsEnabled", cur.taskerBroadcastsEnabled),
                    vitalsIntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    hrIntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    spo2IntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    stepsSyncIntervalMin = o.optInt("stepsSyncIntervalMin", cur.stepsSyncIntervalMin),
                    autoHealthExportDaily = o.optBoolean("autoHealthExportDaily", cur.autoHealthExportDaily),
                    syncedUpdatedAt = maxOf(remoteTs, cur.syncedUpdatedAt),
                )
                updateSettings(next, reconnectRelay = false, syncToPaseo = false)
                appendLog("SYNC", "Applied live 2-way settings from Paseo ($source)")
            }.onFailure { err ->
                Log.w(TAG, "Failed applying remote settings: ${err.message}")
            }
        }
    }

    override fun onRingCommand(command: String) {
        appendLog("CMD", "Remote Paseo command: $command")
        mainHandler.post {
            when (command) {
                "sync_health" -> syncAllHealthHistory()
                "find_ring" -> startFindRing()
                "stop_find_ring" -> stopFindRing()
                "measure_vitals", "measure_hr", "measure_spo2" -> startVitalsMeasurement(manual = true)
                "reconnect_ring" -> connectRing()
                "disconnect_ring" -> disconnectRing()
                "export_health_connect" -> exportHealthConnect(manual = true)
            }
        }
    }

    override fun onBridgeLog(level: String, message: String) {
        appendLog("RELAY", message)
    }

    // --- Internals ---

    private fun scheduleHealthSync() {
        healthSyncDirty = true
        mainHandler.removeCallbacks(syncDebounceRunnable)
        mainHandler.postDelayed(syncDebounceRunnable, 1500L)
    }

    private fun pushHealthToRingly() {
        val st = currentState()
        if (st.relayState != "connected") return
        val topMic = if (st.settings.micInputOrder.firstOrNull() == MicSourceId.RING) "ring_mic" else "phone_mic"
        val payload = health.buildRinglySyncJson(
            deviceName = st.ringName,
            address = st.ringAddress,
            battery = st.battery,
            charging = st.charging,
            firmware = st.firmware,
            micMode = topMic,
            connected = st.ringConnected,
            findingRing = st.findingRing,
            earbudsConnected = st.earbudsConnected,
            earbudsHasMic = st.earbudsHasMic,
            readLogsGranted = st.physicalTapCaptureActive,
            measuringHr = st.measuringHr,
            measuringSpo2 = st.measuringSpo2,
            vitalsStatusText = st.vitalsMeasureStatus,
            nextVitalsAutoAt = st.nextVitalsAutoAtMs,
            syncingSteps = st.syncingSteps,
            syncingSleep = st.syncingSleep,
        )
        relay.syncHealth(payload)
    }

    private fun emitTaskerBroadcast(action: String, extras: Map<String, String>) {
        val i = Intent(action)
        extras.forEach { (k, v) -> i.putExtra(k, v) }
        sendBroadcast(i)
    }

    private fun formatGestureSummary(cfg: PlatformSettings): String =
        "Hold: ${shortAction(cfg.holdAction)} · 1x: ${shortAction(cfg.tap1Action)} · 2x: ${shortAction(cfg.tap2Action)}"

    private fun shortAction(a: GestureAction): String = when (a) {
        GestureAction.PASEO_PTT -> "Voice"
        GestureAction.GEMINI_VOICE -> "Gemini API"
        GestureAction.SYSTEM_ASSISTANT -> "Assistant"
        GestureAction.MEDIA_PLAY_PAUSE -> "Play/Pause"
        GestureAction.MEDIA_NEXT -> "Next"
        GestureAction.MEDIA_PREV -> "Prev"
        GestureAction.READ_STATUS -> "Status"
        GestureAction.TASKER_ONLY -> "Tasker"
        GestureAction.NONE -> "Off"
    }

    private fun appendLog(tag: String, msg: String) {
        Log.i(TAG, "[$tag] $msg")
    }

    private fun currentState(): RinglyUiState = _state.value

    private fun updateState(transform: RinglyUiState.() -> RinglyUiState) {
        _state.value = _state.value.transform()
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ringly Background Service", NotificationManager.IMPORTANCE_LOW),
            )
        }
        if (nm.getNotificationChannel(REPLY_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(REPLY_CHANNEL_ID, "Ringly Voice Replies", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }

    private fun postReplyNotification(title: String, body: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(this, REPLY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(REPLY_NOTIFICATION_ID, notif) }
    }

    private fun buildNotification(): Notification {
        val st = currentState()
        val ringPart = if (st.ringConnected) {
            "${st.ringName ?: "SR116"} ${st.battery?.let { "$it%" } ?: ""}".trim()
        } else {
            "Connecting…"
        }
        val relayPart = if (st.relayState == "connected") "Paseo online" else "Fallback ready"
        val healthLine = formatNotificationHealthLine(
            hrBpm = st.latestHr?.bpm,
            steps = st.todaySteps?.steps,
            spo2Percent = st.latestSpo2?.percent,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val restoreIntent = PendingIntent.getService(
            this,
            4103,
            Intent(this, RingForegroundService::class.java).setAction(ACTION_RESTORE_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val bodyText = when {
            st.pttActive -> st.pttStatusText
            st.measuringHr || st.measuringSpo2 -> st.vitalsMeasureStatus.ifBlank { "Measuring Vitals…" }
            else -> healthLine
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ringly · $ringPart · $relayPart")
            .setContentText(bodyText)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .setDeleteIntent(restoreIntent)
            .build()
    }

    private fun isPersistentNotificationShowing(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return runCatching { nm.activeNotifications.any { it.id == NOTIFICATION_ID } }.getOrDefault(false)
    }

    private fun scheduleServiceRecoveryAlarm(delayMs: Long) {
        val pi = PendingIntent.getBroadcast(
            this,
            4105,
            Intent(this, RingReconnectReceiver::class.java).setAction(ACTION_ENSURE_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
        }
    }

    private fun startForegroundCompat(requireMicType: Boolean = false, forceNotify: Boolean = false) {
        val notif = buildNotification()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val started = runCatching {
            if (forceNotify) runCatching { nm.notify(NOTIFICATION_ID, notif) }
            if (Build.VERSION.SDK_INT >= 34) {
                val fullTypes =
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                try {
                    startForeground(NOTIFICATION_ID, notif, fullTypes)
                } catch (sec: SecurityException) {
                    // Android 14+ blocks background microphone FGS unless exempted; keep connectedDevice alive.
                    if (requireMicType) Log.w(TAG, "Mic FGS restricted in background: ${sec.message}")
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                }
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        }.getOrElse { err ->
            Log.w(TAG, "startForeground skipped: ${err.message}")
            false
        }
        if (started) isForegroundActive = true
    }

    private fun stopForegroundNotification() {
        if (isForegroundActive) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }

    private fun refreshNotification() {
        if (!currentState().ringConnected) {
            if (isForegroundActive) stopForegroundNotification()
            return
        }
        if (!isForegroundActive) {
            startForegroundCompat()
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification()) }
    }

    companion object {
        private const val TAG = "RingForegroundService"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val CHANNEL_ID = "ringly_service"
        private const val REPLY_CHANNEL_ID = "ringly_replies"
        private const val NOTIFICATION_ID = 4101
        private const val REPLY_NOTIFICATION_ID = 4102
        private const val NOTIFICATION_WATCHDOG_MS = 10_000L

        const val ACTION_CONFIGURE_RELAY = "com.ringly.action.CONFIGURE_RELAY"
        const val ACTION_SET_PASEO_CONFIG = "com.ringly.action.SET_PASEO_CONFIG"
        const val ACTION_SET_GEMINI_CONFIG = "com.ringly.action.SET_GEMINI_CONFIG"
        const val ACTION_SET_GESTURE = "com.ringly.action.SET_GESTURE"
        const val ACTION_CONNECT_RING = "com.ringly.action.CONNECT_RING"
        const val ACTION_DISCONNECT_RING = "com.ringly.action.DISCONNECT_RING"
        const val ACTION_PTT_DOWN = "com.ringly.action.PTT_DOWN"
        const val ACTION_PTT_UP = "com.ringly.action.PTT_UP"
        const val ACTION_TEST_TEXT_PTT = "com.ringly.action.TEST_TEXT_PTT"
        const val ACTION_SIMULATE_TAP = "com.ringly.action.SIMULATE_TAP"
        const val ACTION_SYNC_HEALTH = "com.ringly.action.SYNC_HEALTH"
        const val ACTION_MEASURE_VITALS = "com.ringly.action.MEASURE_VITALS"
        const val ACTION_MEASURE_HR = "com.ringly.action.MEASURE_HR"
        const val ACTION_MEASURE_SPO2 = "com.ringly.action.MEASURE_SPO2"
        const val ACTION_AUTO_MEASURE_VITALS = "com.ringly.action.AUTO_MEASURE_VITALS"
        const val ACTION_RESTORE_NOTIFICATION = "com.ringly.action.RESTORE_NOTIFICATION"
        const val ACTION_ENSURE_SERVICE = "com.ringly.action.ENSURE_SERVICE"
        const val ACTION_FIND_RING = "com.ringly.action.FIND_RING"
        const val ACTION_EXPORT_HEALTH_CONNECT = "com.ringly.action.EXPORT_HEALTH_CONNECT"

        const val EXTRA_URL = "url"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_MODEL = "model"
        const val EXTRA_THINKING = "thinking"
        const val EXTRA_SPEAK_POLICY = "speak_policy"
        const val EXTRA_TTS_MODE = "tts_mode"
        const val EXTRA_LANGUAGE = "language"
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_GESTURE_ACTION = "gesture_action"
        const val EXTRA_TAP_COUNT = "tap_count"
        const val EXTRA_STARTED_AS_FGS = "started_as_fgs"

        fun formatNotificationHealthLine(
            hrBpm: Int?,
            steps: Int?,
            spo2Percent: Int?,
        ): String {
            val hr = hrBpm?.let { "♥ $it bpm" } ?: "♥ -- bpm"
            val st = steps?.let { "${NumberFormat.getIntegerInstance(Locale.US).format(it)} steps" } ?: "-- steps"
            val ox = spo2Percent?.let { "SpO2 $it%" } ?: "SpO2 --%"
            return "$hr · $st · $ox"
        }

        // Tasker Event Intents
        const val ACTION_TASKER_GESTURE = "com.ringly.GESTURE"
        const val ACTION_TASKER_PTT = "com.ringly.PTT"
        const val ACTION_TASKER_TAP_1 = "com.ringly.TAP_1"
        const val ACTION_TASKER_TAP_2 = "com.ringly.TAP_2"
        const val ACTION_TASKER_TAP_3 = "com.ringly.TAP_3"
        const val ACTION_TASKER_TAP_4 = "com.ringly.TAP_4"
        const val ACTION_TASKER_HOLD_START = "com.ringly.HOLD_START"
        const val ACTION_TASKER_HOLD_END = "com.ringly.HOLD_END"

        private val _state = MutableStateFlow(RinglyUiState())
        val state: StateFlow<RinglyUiState> = _state

        @Volatile
        var instance: RingForegroundService? = null
            private set
    }
}
