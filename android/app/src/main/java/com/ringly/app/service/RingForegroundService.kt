package com.ringly.app.service

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.ringly.app.audio.AudioController
import com.ringly.app.audio.OnDeviceSpeechTranscriber
import com.ringly.app.ble.Sr116BleManager
import com.ringly.app.ble.Sr116Protocol
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.PaseoAccountOption
import com.ringly.app.config.PaseoHostProfile
import com.ringly.app.config.PaseoModelOption
import com.ringly.app.config.PaseoProjectOption
import com.ringly.app.config.PermissionModeOption
import com.ringly.app.config.PlatformSettings
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.config.TtsEngineMode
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

data class HostRuntimeState(
    val relayState: String = "disconnected",
    val relayDetail: String = "",
    val serverHostname: String = "",
    val serverId: String = "",
    val defaultProvider: String = "",
    val models: List<PaseoModelOption> = listOf(
        PaseoModelOption(
            "auto",
            "Auto (Paseo default)",
            "auto",
            RinglySettingsStore.DEFAULT_THINKING_OPTIONS,
            modeOptions = RinglySettingsStore.DEFAULT_PERMISSION_MODE_OPTIONS,
        ),
    ),
    val providerModes: Map<String, List<PermissionModeOption>> = emptyMap(),
    val accounts: List<PaseoAccountOption> = emptyList(),
    val projects: List<PaseoProjectOption> = listOf(PaseoProjectOption("root", "/", "/")),
    val hasServerStt: Boolean = true,
    val hasServerTts: Boolean = true,
)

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
    val batteryUnrestricted: Boolean = false,
    val autostartConfigured: Boolean = false,
    val companionBound: Boolean = false,
    val earbudsConnected: Boolean = false,
    val earbudsHasMic: Boolean = false,
    val hostStates: Map<String, HostRuntimeState> = emptyMap(),
    val relayState: String = "disconnected",
    val relayDetail: String = "",
    val paseoDefaultProvider: String = "",
    val paseoModels: List<PaseoModelOption> = listOf(
        PaseoModelOption(
            "auto",
            "Auto (Paseo default)",
            "auto",
            RinglySettingsStore.DEFAULT_THINKING_OPTIONS,
            modeOptions = RinglySettingsStore.DEFAULT_PERMISSION_MODE_OPTIONS,
        ),
    ),
    val paseoProviderModes: Map<String, List<PermissionModeOption>> = emptyMap(),
    val paseoAccounts: List<PaseoAccountOption> = emptyList(),
    val paseoProjects: List<PaseoProjectOption> = listOf(PaseoProjectOption("root", "/", "/")),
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
) {
    fun stateForHost(hostId: String): HostRuntimeState = hostStates[hostId] ?: HostRuntimeState()

    fun withProjectedActiveHost(): RinglyUiState {
        val activeHost = settings.activeHostOrNull()
        val hs = if (activeHost != null) stateForHost(activeHost.id) else HostRuntimeState(relayDetail = "No host configured")
        return copy(
            relayState = hs.relayState,
            relayDetail = hs.relayDetail,
            paseoDefaultProvider = hs.defaultProvider,
            paseoModels = hs.models,
            paseoProviderModes = hs.providerModes,
            paseoAccounts = hs.accounts,
            paseoProjects = hs.projects,
        )
    }
}

/**
 * Persistent pocket/screen-off foreground service owning SR116 BLE GATT, prioritized 3-mic capture
 * (Ring -> Earbuds [mic verified] -> Phone), 2-platform priority routing (Paseo Relay & native
 * Gem CLI Gemini Assistant), indefinite Find Ring loop, per-stat periodic vitals + daily Health
 * Connect export, physical 1x-4x SR116 tap capture, and phone-authoritative bidirectional Paseo sync.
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
    private lateinit var inputManager: InputManager

    enum class PostSessionVitalAction { IGNORE_TRAILING_ECHO, BACKFILL_SESSION, UNSOLICITED }

    private enum class VitalsPhase { IDLE, SPO2, HR, SPO2_RETRY }
    private data class HistorySyncStep(val expectedCmd: Int, val emptyCmd: Int, val packet: ByteArray, val label: String)

    private var vitalsWakeLock: PowerManager.WakeLock? = null
    private var ringHidInputDeviceId: Int = -1
    private var lastHidToggleAtMs: Long = 0L
    private var activeFlashView: View? = null
    private val dismissFlashRunnable = Runnable { dismissActiveFlash() }

    @Volatile private var pttSessionActive = false
    private var pttActiveMicSource: MicSourceId = MicSourceId.PHONE
    private var pttRingMicFailedToFallback = false
    private var pttStartedAtMs = 0L
    private var ringMicStage = 0
    private var ringAudioRejectedForConn = false
    private var loggedFirstRingOpus = false
    private var lastUnexpectedAudioLogAtMs = 0L
    private var lastCapturedPcmForSttFallback: ByteArray? = null
    private var lastCapturedSourceForSttFallback: String = "phone_mic"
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
    @Volatile private var hrPassRxPacketCount = 0
    @Volatile private var spo2RxPacketCount = 0
    @Volatile private var spo2PassRxPacketCount = 0
    @Volatile private var hrEndCount = 0
    @Volatile private var spo2EndCount = 0
    @Volatile private var hrOpenSentAtMs = 0L
    @Volatile private var spo2OpenSentAtMs = 0L
    @Volatile private var spo2PhaseStartedAtMs = 0L
    @Volatile private var hrPhaseStartedAtMs = 0L
    @Volatile private var hrEmptyRetryUsed = false
    @Volatile private var spo2EmptyRetryUsed = false
    @Volatile private var postHrSpo2RetryUsed = false
    @Volatile private var manualRingDisconnect = false
    @Volatile private var connectingGraceActive = false
    @Volatile private var autoMissRetryCount = 0
    @Volatile private var pendingManualVitalsRequestedAtMs = 0L
    @Volatile private var lastFinishedVitalsSessionTs = 0L
    @Volatile private var lastFinishedVitalsAtMs = 0L
    @Volatile private var lastFinishedVitalsHasHr = false
    @Volatile private var lastFinishedVitalsHasSpo2 = false
    @Volatile private var lastFinishedVitalsManual = false
    @Volatile private var pendingUnsolicitedTsMs = 0L
    @Volatile private var pendingUnsolicitedReceivedAtMs = 0L
    @Volatile private var pendingUnsolicitedHr: Int? = null
    @Volatile private var pendingUnsolicitedSpo2: Int? = null
    private val historySyncQueue = ArrayDeque<HistorySyncStep>()
    private var activeHistorySyncStep: HistorySyncStep? = null
    @Volatile private var deferHistorySyncAfterVitals = false
    private val hrOtherCmds = ArrayList<String>()
    private val hrSessionSamples = ArrayList<Int>()
    private val spo2SessionSamples = ArrayList<Int>()
    private var isForegroundActive = false

    private fun shouldKeepForegroundAlive(): Boolean = currentState().ringConnected

    private val offlineDismissRunnable = Runnable {
        connectingGraceActive = false
        if (!shouldKeepForegroundAlive()) {
            stopForegroundNotification()
        }
    }

    // LoraFit-style watchdog: if the user swipes away the persistent notification on HyperOS/Android 14+
    // while the ring is connected or the local Paseo daemon is active, re-post it automatically.
    private val notificationWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!shouldKeepForegroundAlive()) return
            if (!isPersistentNotificationShowing()) {
                appendLog("NOTIF", "Persistent notification dismissed while active — restoring")
                startForegroundCompat(requireMicType = pttSessionActive, forceNotify = true)
            }
            mainHandler.postDelayed(this, NOTIFICATION_WATCHDOG_MS)
        }
    }

    private val hidPermissionWatchRunnable = object : Runnable {
        override fun run() {
            val alive = hidMonitor.checkShizukuLiveness()
            if (!alive) {
                hidMonitor.tryAttachShizukuIfReady()
            }
            val nowActive = hidMonitor.isActive()
            val prev = currentState().physicalTapCaptureActive
            if (nowActive != prev) {
                updateState { copy(physicalTapCaptureActive = nowActive) }
                scheduleHealthSync()
            }
            mainHandler.postDelayed(this, if (nowActive) 15_000L else 6_000L)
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
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                reconnectIfRingAvailableOnWake()
            }
        }
    }

    private val notificationDismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_NOTIFICATION_DISMISSED) return
            if (currentState().ringConnected || connectingGraceActive) {
                appendLog("NOTIF", "Persistent notification swiped — re-posting in-service")
                startForegroundCompat(forceNotify = true)
            }
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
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
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    if (isMatchingRingBroadcast(intent)) {
                        // Verify after 300ms whether GATT actually dropped or user disconnected in BT Settings while screen ON;
                        // prevents standby HID sleep events from falsely killing an active BLE GATT session.
                        mainHandler.postDelayed({
                            val gattAlive = ble.isGattReallyConnected()
                            val hidPresent = scanExistingRingInputDeviceId() != -1
                            val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(false)
                            if (!gattAlive) {
                                appendLog("BLE", "OS Bluetooth ACL & GATT disconnected for SR116")
                                ble.onOsRingDisconnected("Disconnected", userInitiatedDisconnect = screenOn && !hidPresent)
                            } else if (screenOn && !hidPresent && ringHidInputDeviceId != -1) {
                                appendLog("BLE", "OS Bluetooth Settings disconnected SR116 HID while screen ON — disconnecting GATT")
                                ble.onOsRingDisconnected("Disconnected", userInitiatedDisconnect = true)
                            } else {
                                appendLog("BLE", "Ignored standby ACL event while BLE GATT remains STATE_CONNECTED")
                            }
                        }, 300L)
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    if (isMatchingRingBroadcast(intent) && !ble.isConnected() && !manualRingDisconnect) {
                        val dev = extractBluetoothDevice(intent)
                        appendLog("BLE", "OS Bluetooth ACL connected for SR116 — reconnecting GATT")
                        mainHandler.postDelayed({ connectRing(dev?.address) }, 450L)
                    }
                }
            }
        }
    }

    private val ringInputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            val dev = runCatching { InputDevice.getDevice(deviceId) }.getOrNull() ?: return
            if (isRingInputDeviceName(dev.name)) {
                ringHidInputDeviceId = deviceId
                if (!ble.isConnected() && !manualRingDisconnect) {
                    appendLog("BLE", "SR116 HID input appeared (id=$deviceId) — connecting GATT")
                    mainHandler.postDelayed({ connectRing() }, 400L)
                }
            }
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            if (deviceId != ringHidInputDeviceId) return
            ringHidInputDeviceId = -1
            val sinceHidToggle = System.currentTimeMillis() - lastHidToggleAtMs
            val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(false)
            val gattAlive = ble.isGattReallyConnected()
            if (!shouldDropGattOnInputRemoval(screenOn, gattAlive, sinceHidToggle)) {
                appendLog("BLE", "Ignored SR116 HID removal in standby (screenOn=$screenOn, gattAlive=$gattAlive)")
                return
            }
            if (ble.isConnected()) {
                appendLog("BLE", "SR116 HID input removed while screen ON — dropping GATT immediately")
                ble.onOsRingDisconnected("Disconnected", userInitiatedDisconnect = screenOn)
            }
        }

        override fun onInputDeviceChanged(deviceId: Int) {}
    }

    @Suppress("DEPRECATION")
    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }

    private fun isRingInputDeviceName(name: String?): Boolean {
        val n = name?.uppercase().orEmpty()
        return n.contains("SR116") || n.startsWith("R-")
    }

    private fun isMatchingRingBroadcast(intent: Intent): Boolean {
        val dev = extractBluetoothDevice(intent) ?: return false
        val savedAddr = store.getRingAddress() ?: ble.getDeviceAddress()
        val name = runCatching { dev.name }.getOrNull()
        return (!savedAddr.isNullOrBlank() && savedAddr.equals(dev.address, ignoreCase = true)) ||
            isRingInputDeviceName(name)
    }

    private fun scanExistingRingInputDeviceId(): Int {
        return runCatching {
            inputManager.inputDeviceIds.firstOrNull { id ->
                val dev = InputDevice.getDevice(id)
                dev != null && dev.isExternal && isRingInputDeviceName(dev.name)
            } ?: -1
        }.getOrDefault(-1)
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

    // Safety cap: if a BLE button-release packet is ever dropped, auto-finish PTT instead of locking out future holds.
    private val pttMaxDurationRunnable = Runnable {
        if (pttSessionActive) {
            appendLog("PTT", "Max hold duration (${PTT_MAX_HOLD_MS / 1000L}s) reached — auto-stopping")
            stopPushToTalk(fromRing = false)
        }
    }

    private val syncDebounceRunnable = Runnable {
        if (healthSyncDirty) {
            healthSyncDirty = false
            pushHealthToRingly()
        }
    }

    private fun isHrPhaseActive(): Boolean = vitalsPhase == VitalsPhase.HR
    private fun isSpo2PhaseActive(): Boolean = vitalsPhase == VitalsPhase.SPO2 || vitalsPhase == VitalsPhase.SPO2_RETRY

    private val spo2OpenCommandRunnable = Runnable {
        if (isSpo2PhaseActive() && ble.isConnected()) {
            spo2AckReceived = false
            spo2PassRxPacketCount = 0
            spo2OpenSentAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(true))
            mainHandler.removeCallbacks(spo2AckRetryRunnable)
            mainHandler.postDelayed(spo2AckRetryRunnable, 3_500L)
            // Arm overall phase cap once per SpO2 phase so re-triggers inside the 30s window don't stretch infinitely.
            if (spo2PhaseStartedAtMs == 0L) {
                spo2PhaseStartedAtMs = spo2OpenSentAtMs
                mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)
                val capMs = if (vitalsPhase == VitalsPhase.SPO2_RETRY) SPO2_RETRY_CAP_MS else SPO2_PHASE_CAP_MS
                mainHandler.postDelayed(spo2PhaseTimeoutRunnable, capMs)
            }
        }
    }

    // Retry CMD_SPO2_CONTROL ONLY when even the ~240ms 0x0017 ACK was missing.
    private val spo2AckRetryRunnable = Runnable {
        if (isSpo2PhaseActive() && !spo2AckReceived && spo2PassRxPacketCount == 0 && ble.isConnected()) {
            appendLog("VITALS", "No 0x0017 SpO2 ACK after 3.5s — retrying cmdOpenCloseSpo2(true)")
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(true))
        }
    }

    private val spo2PhaseAdvanceRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2) {
            finishSpo2PhaseAndStartHr(reason = "settled")
        } else if (vitalsPhase == VitalsPhase.SPO2_RETRY) {
            finalizeVitalsMeasurement(reason = "spo2_retry_settled")
        }
    }

    private val spo2PhaseTimeoutRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.SPO2) {
            finishSpo2PhaseAndStartHr(reason = "timeout")
        } else if (vitalsPhase == VitalsPhase.SPO2_RETRY) {
            finalizeVitalsMeasurement(reason = "spo2_retry_timeout")
        }
    }

    // Temporarily enables 0x001E PPG subsystem for manual-only HR measurements or Pass 1 empty HR retries.
    private val hrAutoEnableRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR && ble.isConnected()) {
            val mins = currentState().settings.vitalsIntervalMin
            val interval = if (mins > 0) mins.coerceIn(15, 240) else 30
            ble.enqueueCommand(Sr116Protocol.cmdSetAutoHeartRate(enabled = true, intervalMinutes = interval))
            mainHandler.removeCallbacks(hrStartDelayedRunnable)
            mainHandler.postDelayed(hrStartDelayedRunnable, 2_500L)
        }
    }

    // Send standalone 0x0007 (zero adjacent 0x001E flash write needed when already enabled on connect).
    private val hrStartDelayedRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR && ble.isConnected()) {
            hrAckReceived = false
            hrPassRxPacketCount = 0
            hrOpenSentAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdOpenHeartRate())
            mainHandler.removeCallbacks(hrAckRetryRunnable)
            mainHandler.postDelayed(hrAckRetryRunnable, 3_500L)
            // Arm overall HR phase cap once so early-end re-opens stay bounded while measuring >= 30s continuously.
            if (hrPhaseStartedAtMs == 0L) {
                hrPhaseStartedAtMs = hrOpenSentAtMs
                mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)
                mainHandler.postDelayed(hrPhaseTimeoutRunnable, HR_PHASE_CAP_MS)
            }
        }
    }

    // Retry CMD_HR_START ONLY when even the ~240ms 0x0007 ACK was missing; never interrupt an active PPG lock.
    private val hrAckRetryRunnable = Runnable {
        if (isHrPhaseActive() && !hrAckReceived && hrPassRxPacketCount == 0 && ble.isConnected()) {
            appendLog("VITALS", "No 0x0007 HR ACK after 3.5s — retrying cmdOpenHeartRate")
            ble.enqueueCommand(Sr116Protocol.cmdOpenHeartRate())
        }
    }

    private val hrPhaseFinalizeRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR) {
            handleHrPassCompleted(reason = "window", ringEnded = false)
        }
    }

    private val hrPhaseTimeoutRunnable = Runnable {
        if (vitalsPhase == VitalsPhase.HR) {
            handleHrPassCompleted(reason = "timeout", ringEnded = false)
        }
    }

    private val flashBackfillRunnable = Runnable {
        if (ble.isConnected() && vitalsPhase == VitalsPhase.IDLE) {
            appendLog("VITALS", "Polling 0x0024 flash bucket after 5m boundary for HR/SpO2 backfill")
            enqueueSerializedHealthHistoryOnly()
        }
    }

    private val historySyncStepTimeoutRunnable = Runnable {
        val timedOut = activeHistorySyncStep
        if (timedOut != null) {
            appendLog("HEALTH", "History step ${timedOut.label} timed out — advancing queue")
            activeHistorySyncStep = null
            pumpHistorySyncQueue()
        }
    }

    private val unsolicitedVitalsCompleteRunnable = Runnable {
        val ts = pendingUnsolicitedTsMs
        val hrVal = pendingUnsolicitedHr
        val spo2Val = pendingUnsolicitedSpo2
        clearPendingUnsolicitedVitals()
        if (ts <= 0L || !ble.isConnected() || vitalsPhase != VitalsPhase.IDLE || pttSessionActive) return@Runnable
        if (hrVal != null && spo2Val != null) return@Runnable
        if (currentState().settings.vitalsIntervalMin <= 0) return@Runnable
        if (hrVal != null && spo2Val == null) {
            appendLog("VITALS", "Onboard HR $hrVal bpm arrived without SpO2 — running targeted SpO2 completion pass")
            startSingleMissingVitalPass(targetTsMs = ts, existingHr = hrVal, existingSpo2 = null)
        } else if (spo2Val != null && hrVal == null) {
            appendLog("VITALS", "Onboard SpO2 $spo2Val% arrived without HR — running targeted HR completion pass")
            startSingleMissingVitalPass(targetTsMs = ts, existingHr = null, existingSpo2 = spo2Val)
        }
    }

    private val restoreOnboardAutoVitalsRunnable = Runnable {
        if (ble.isConnected() && vitalsPhase == VitalsPhase.IDLE) {
            syncRingOnboardAutoVitals()
        }
    }

    private val postConnectInitRunnable = Runnable {
        if (ble.isConnected()) {
            // Keep physical tap HID (0x3B) always enabled (evgrab blocks Short Video swipes),
            // keep Camera Shake (0x46) off, and sync 0x001E strictly to the user's configured interval.
            lastHidToggleAtMs = System.currentTimeMillis()
            ble.enqueueCommand(Sr116Protocol.cmdSetShortVideoControl(true), silent = true)
            ble.enqueueCommand(Sr116Protocol.cmdSetCameraControl(false))
            ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
            syncRingOnboardAutoVitals()
        }
    }

    private val postConnectManualVitalsRunnable = Runnable {
        if (!ble.isConnected() || vitalsPhase != VitalsPhase.IDLE || pttSessionActive) return@Runnable
        val reqAt = pendingManualVitalsRequestedAtMs
        pendingManualVitalsRequestedAtMs = 0L
        if (shouldStartPendingManualVitalsOnConnect(reqAt, System.currentTimeMillis())) {
            startVitalsMeasurement(manual = true)
        }
    }

    private val postConnectSyncRunnable = Runnable {
        if (!ble.isConnected()) return@Runnable
        syncAllHealthHistory()
        if (pendingManualVitalsRequestedAtMs > 0L) {
            mainHandler.removeCallbacks(postConnectManualVitalsRunnable)
            mainHandler.postDelayed(postConnectManualVitalsRunnable, 3_500L)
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
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager
        ringHidInputDeviceId = scanExistingRingInputDeviceId()
        runCatching { inputManager.registerInputDeviceListener(ringInputDeviceListener, mainHandler) }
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
            onCaptureStateChanged = { active, mode ->
                val prev = currentState().physicalTapCaptureActive
                updateState { copy(physicalTapCaptureActive = active) }
                appendLog("HID", "Tap capture state -> active=$active mode=$mode")
                if (active != prev) scheduleHealthSync()
            },
        )
        val hidStarted = hidMonitor.start()

        val loaded = store.load()
        updateState {
            copy(
                settings = loaded,
                physicalTapCaptureActive = hidStarted,
                batteryUnrestricted = queryBatteryUnrestricted(),
                autostartConfigured = store.getAutostartConfigured(),
                companionBound = queryCompanionBound(),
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
            val filter = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            }
            val volFilter = IntentFilter(VOLUME_CHANGED_ACTION)
            val lockFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            val notifDismissFilter = IntentFilter(ACTION_NOTIFICATION_DISMISSED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btStateReceiver, filter, RECEIVER_EXPORTED)
                registerReceiver(volumeChangedReceiver, volFilter, RECEIVER_EXPORTED)
                registerReceiver(screenLockReceiver, lockFilter, RECEIVER_EXPORTED)
                registerReceiver(notificationDismissReceiver, notifDismissFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(btStateReceiver, filter)
                registerReceiver(volumeChangedReceiver, volFilter)
                registerReceiver(screenLockReceiver, lockFilter)
                registerReceiver(notificationDismissReceiver, notifDismissFilter)
            }
        }

        ensureNotificationChannels()
        val savedAddr = store.getRingAddress()
        if (!savedAddr.isNullOrBlank()) {
            connectingGraceActive = true
            startForegroundCompat(forceNotify = true)
            mainHandler.removeCallbacks(offlineDismissRunnable)
            mainHandler.postDelayed(offlineDismissRunnable, 8_000L)
        }

        connectAllConfiguredHosts()
        ble.connectBestRing(savedAddr)
        reschedulePeriodicMonitors()
        mainHandler.postDelayed(hourlyAutoExportRunnable, 45_000L)
        mainHandler.postDelayed(hidPermissionWatchRunnable, 5_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        if (shouldKeepForegroundAlive()) {
            connectingGraceActive = false
            mainHandler.removeCallbacks(offlineDismissRunnable)
            startForegroundCompat(
                requireMicType = pttSessionActive,
                forceNotify = intent?.action == ACTION_RESTORE_NOTIFICATION,
            )
        } else if (startedAsFgs) {
            // Required by startForegroundService() contract; disappears after 8s if ring does not connect.
            connectingGraceActive = true
            startForegroundCompat(
                requireMicType = pttSessionActive,
                forceNotify = intent?.action == ACTION_RESTORE_NOTIFICATION,
            )
            mainHandler.removeCallbacks(offlineDismissRunnable)
            mainHandler.postDelayed(offlineDismissRunnable, 8_000L)
        } else {
            connectingGraceActive = false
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
                    val cur = currentState().settings
                    updateSettings(
                        cur.withActiveHostUpdated { it.copy(pairingUrl = url) },
                        reconnectRelay = true,
                        syncToPaseo = false,
                    )
                }
            }
            ACTION_SET_PASEO_CONFIG -> {
                val cur = currentState().settings
                val next = cur.copy(
                    outputPolicy = intent.getStringExtra(EXTRA_SPEAK_POLICY)?.let { SpeakPolicy.fromId(it) } ?: cur.outputPolicy,
                    voiceLanguage = intent.getStringExtra(EXTRA_LANGUAGE) ?: cur.voiceLanguage,
                ).withActiveHostUpdated { h ->
                    h.copy(
                        paseoModel = intent.getStringExtra(EXTRA_MODEL) ?: h.paseoModel,
                        paseoThinkingLevel = intent.getStringExtra(EXTRA_THINKING) ?: h.paseoThinkingLevel,
                        paseoPermissionMode = intent.getStringExtra(EXTRA_PERMISSION_MODE) ?: h.paseoPermissionMode,
                        paseoTtsMode = intent.getStringExtra(EXTRA_TTS_MODE)?.let { TtsEngineMode.fromId(it) } ?: h.paseoTtsMode,
                    )
                }
                updateSettings(next)
            }
            ACTION_SWITCH_HOST -> switchToNextPaseoHost(announce = true)
            ACTION_SET_GESTURE -> {
                val slot = intent.getStringExtra(EXTRA_SLOT).orEmpty()
                val actionId = intent.getStringExtra(EXTRA_GESTURE_ACTION).orEmpty()
                val cur = currentState().settings
                val next = when (slot) {
                    "hold_start" -> cur.copy(holdStartAction = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.holdStartAction), cur.holdStartAction))
                    "hold_end" -> cur.copy(holdEndAction = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.holdEndAction), cur.holdEndAction))
                    "tap1" -> cur.copy(tap1Action = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.tap1Action), cur.tap1Action))
                    "tap2" -> cur.copy(tap2Action = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.tap2Action), cur.tap2Action))
                    "tap3" -> cur.copy(tap3Action = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.tap3Action), cur.tap3Action))
                    "tap4" -> cur.copy(tap4Action = GestureAction.sanitizeTapAction(GestureAction.fromId(actionId, cur.tap4Action), cur.tap4Action))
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
                if (prompt.isNotEmpty()) submitTextPtt(prompt)
            }
            ACTION_TEST_AUDIO_PTT -> {
                val audioPath = intent.getStringExtra(EXTRA_AUDIO_PATH)?.trim().orEmpty()
                val source = intent.getStringExtra(EXTRA_SOURCE)?.trim().orEmpty().ifBlank { "ring_mic" }
                if (audioPath.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        val file = java.io.File(audioPath)
                        if (!file.exists()) {
                            appendLog("ERR", "TEST_AUDIO_PTT file not found: $audioPath")
                            return@launch
                        }
                        val pcm = runCatching { file.readBytes() }.getOrElse { err ->
                            appendLog("ERR", "TEST_AUDIO_PTT read failed: ${err.message}")
                            return@launch
                        }
                        mainHandler.post {
                            dispatchCapturedPcm(pcm, source, (pcm.size / 32L).coerceAtLeast(100L))
                        }
                    }
                }
            }
            ACTION_SIMULATE_TAP -> {
                val count = intent.getIntExtra(EXTRA_TAP_COUNT, 1).coerceIn(1, 4)
                handleRingTap(count, source = "adb_test")
            }
            ACTION_SYNC_HEALTH -> syncAllHealthHistory()
            ACTION_MEASURE_VITALS, ACTION_MEASURE_HR, ACTION_MEASURE_SPO2 -> startVitalsMeasurement(manual = true)
            ACTION_AUTO_MEASURE_VITALS -> {
                if (currentState().settings.vitalsIntervalMin <= 0) {
                    rescheduleAutoVitalsMeasure()
                    return START_STICKY
                }
                if (vitalsPhase != VitalsPhase.IDLE) return START_STICKY
                if (ble.isConnected()) {
                    triggerScheduledAutoVitals()
                } else if (!manualRingDisconnect) {
                    connectRing(intent.getStringExtra(EXTRA_ADDRESS))
                    mainHandler.postDelayed({
                        if (vitalsPhase == VitalsPhase.IDLE && currentState().settings.vitalsIntervalMin > 0) {
                            triggerScheduledAutoVitals()
                        }
                    }, 5_000L)
                } else {
                    rescheduleAutoVitalsMeasure(anchorMs = System.currentTimeMillis())
                }
            }
            ACTION_RESTORE_NOTIFICATION -> {
                if (shouldKeepForegroundAlive()) {
                    startForegroundCompat(forceNotify = true)
                    mainHandler.removeCallbacks(notificationWatchdogRunnable)
                    mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
                } else if (!manualRingDisconnect) {
                    connectRing(intent.getStringExtra(EXTRA_ADDRESS))
                }
            }
            ACTION_ENSURE_SERVICE -> {
                if (shouldKeepForegroundAlive()) {
                    startForegroundCompat(forceNotify = true)
                    mainHandler.removeCallbacks(notificationWatchdogRunnable)
                    mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
                } else if (!manualRingDisconnect) {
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
        val shouldKeep = shouldKeepForegroundAlive() || (!manualRingDisconnect && !store.getRingAddress().isNullOrBlank())
        if (!shouldKeep) return
        if (shouldKeepForegroundAlive()) {
            startForegroundCompat(forceNotify = true)
        }
        runCatching {
            sendBroadcast(Intent(this, RingReconnectReceiver::class.java).setAction(ACTION_ENSURE_SERVICE))
        }
        scheduleServiceRecoveryAlarm(1_200L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val shouldRecover = shouldKeepForegroundAlive() || (!manualRingDisconnect && !store.getRingAddress().isNullOrBlank())
        instance = null
        dismissActiveFlash()
        stopFindRing()
        releaseVitalsWakeLock()
        runCatching { inputManager.unregisterInputDeviceListener(ringInputDeviceListener) }
        runCatching { unregisterReceiver(btStateReceiver) }
        runCatching { unregisterReceiver(volumeChangedReceiver) }
        runCatching { unregisterReceiver(screenLockReceiver) }
        runCatching { unregisterReceiver(notificationDismissReceiver) }
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        hidMonitor.stop()
        ble.disconnect(permanent = true)
        audio.release()
        relay.release()
        if (shouldRecover) {
            scheduleServiceRecoveryAlarm(1_800L)
        }
        super.onDestroy()
    }

    // --- Health history getters for graphical detail views ---

    fun getCombinedVitalsHistory(): List<CombinedVitalRecord> = health.coalescedCombinedVitals()
    fun getHeartRateHistory(): List<VitalSummaryRecord> = health.coalescedHeartRates()
    fun getSpo2History(): List<VitalSummaryRecord> = health.coalescedSpo2s()
    fun getStepsHistory(): List<StepDayRecord> = health.sortedSteps()
    fun getSleepHistory(): List<SleepDayRecord> = health.sortedSleeps()

    // --- Public control API ---

    fun ensureHidMonitorStarted(fromForegroundUi: Boolean = false): Boolean {
        val prev = currentState().physicalTapCaptureActive
        val alive = hidMonitor.checkShizukuLiveness()
        if (!alive) {
            hidMonitor.tryAttachShizukuIfReady()
        }
        val active = hidMonitor.isActive()
        if (fromForegroundUi) {
            hidMonitor.onAppForegrounded()
        }
        val finalActive = hidMonitor.isActive()
        updateState { copy(physicalTapCaptureActive = finalActive) }
        if (finalActive != prev) scheduleHealthSync()
        return finalActive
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

    fun updateSettings(
        next: PlatformSettings,
        reconnectRelay: Boolean = false,
        syncToPaseo: Boolean = true,
        reconnectHostIds: Set<String>? = null,
    ) {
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

        val prevById = prev.paseoHosts.associateBy { it.id }
        val nextIds = stamped.paseoHosts.map { it.id }.toSet()
        val removedIds = prevById.keys - nextIds
        val endpointChangedIds = HashSet<String>()
        for (h in stamped.paseoHosts) {
            val old = prevById[h.id]
            if (old == null || old.pairingUrl != h.pairingUrl || old.password != h.password) {
                endpointChangedIds.add(h.id)
            }
        }
        if (reconnectRelay) {
            stamped.activeHostOrNull()?.id?.let { endpointChangedIds.add(it) }
        }
        reconnectHostIds?.let { endpointChangedIds.addAll(it) }

        for (rid in removedIds) {
            relay.disconnect(rid)
        }

        updateState {
            val cleanedStates = hostStates.toMutableMap()
            removedIds.forEach { cleanedStates.remove(it) }
            copy(
                settings = stamped,
                hostStates = cleanedStates,
                lastGestureText = formatGestureSummary(stamped),
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
            ).withProjectedActiveHost()
        }

        if (syncToPaseo) {
            pushSettingsToAllConnectedHosts(stamped, excludeHostIds = endpointChangedIds, force = false)
        }

        for (hid in endpointChangedIds) {
            stamped.hostById(hid)?.let { connectHost(it) }
        }

        if (stamped.vitalsIntervalMin != prev.vitalsIntervalMin) {
            if (ble.isConnected()) syncRingOnboardAutoVitals()
            rescheduleAutoVitalsMeasure()
        }
        if (stamped.stepsSyncIntervalMin != prev.stepsSyncIntervalMin) {
            reschedulePeriodicMonitors()
        }

        refreshNotification()
    }

    private fun pushSettingsToPaseo(cfg: PlatformSettings, hostId: String, force: Boolean) {
        val host = cfg.hostById(hostId) ?: return
        if (!relay.isConnected(hostId)) return
        val patch = JSONObject().apply {
            put("paseoEnabled", true)
            put("paseoModel", host.paseoModel)
            put("paseoAccountId", host.paseoAccountId)
            put("paseoProjectPath", host.paseoProjectPath)
            put("paseoAutoArchiveMin", host.paseoAutoArchiveMin)
            put("paseoAutoArchiveAction", host.paseoAutoArchiveAction)
            put("paseoThinkingLevel", host.paseoThinkingLevel)
            put("paseoPermissionMode", host.paseoPermissionMode.ifBlank { "full_access" })
            put("paseoSpeakPolicy", cfg.outputPolicy.id)
            put("paseoTtsMode", host.paseoTtsMode.id)
            put("voiceLanguage", cfg.voiceLanguage)
            put("micInputOrder", JSONArray(cfg.micInputOrder.map { it.id }))
            put("outputPolicy", cfg.outputPolicy.id)
            put("holdVoiceEnabled", cfg.holdVoiceEnabled)
            put("holdStartAction", cfg.holdStartAction.id)
            put("holdEndAction", cfg.holdEndAction.id)
            put("tap1Action", cfg.tap1Action.id)
            put("tap2Action", cfg.tap2Action.id)
            put("tap3Action", cfg.tap3Action.id)
            put("tap4Action", cfg.tap4Action.id)
            put("taskerBroadcastsEnabled", cfg.taskerBroadcastsEnabled)
            put("vitalsIntervalMin", cfg.vitalsIntervalMin)
            put("hrIntervalMin", cfg.vitalsIntervalMin)
            put("spo2IntervalMin", cfg.vitalsIntervalMin)
            put("stepsSyncIntervalMin", cfg.stepsSyncIntervalMin)
            put("autoHealthExportDaily", cfg.autoHealthExportDaily)
        }
        val ts = if (cfg.syncedUpdatedAt > 0L) cfg.syncedUpdatedAt else System.currentTimeMillis()
        relay.pushSettings(hostId, patch.toString(), ts, force = force)
    }

    private fun pushSettingsToAllConnectedHosts(
        cfg: PlatformSettings,
        excludeHostIds: Set<String> = emptySet(),
        force: Boolean = false,
    ) {
        for (hid in relay.connectedHostIds()) {
            if (hid in excludeHostIds) continue
            pushSettingsToPaseo(cfg, hid, force = force)
        }
    }

    private fun updateHostRuntimeState(hostId: String, transform: HostRuntimeState.() -> HostRuntimeState) {
        updateState {
            val nextMap = hostStates.toMutableMap()
            val cur = nextMap[hostId] ?: HostRuntimeState()
            nextMap[hostId] = cur.transform()
            copy(hostStates = nextMap).withProjectedActiveHost()
        }
    }

    private fun connectAllConfiguredHosts() {
        val hosts = currentState().settings.paseoHosts
        for (host in hosts) {
            connectHost(host)
        }
    }

    private fun connectHost(host: PaseoHostProfile) {
        val url = host.pairingUrl.trim()
        if (url.isBlank()) {
            relay.disconnect(host.id)
            updateHostRuntimeState(host.id) {
                copy(relayState = "disconnected", relayDetail = "Paste pairing URL")
            }
        } else {
            relay.connect(
                hostId = host.id,
                pairingUrlOrEndpoint = url,
                clientId = "ringly-android-${host.id}",
                password = host.password.trim(),
            )
        }
    }

    fun connectPaseoHost(hostId: String) {
        val host = currentState().settings.hostById(hostId) ?: return
        connectHost(host)
    }

    fun disconnectPaseoHost(hostId: String) {
        relay.disconnect(hostId)
    }

    fun disconnectRelay() {
        currentState().settings.activeHostOrNull()?.let { disconnectPaseoHost(it.id) }
    }

    fun reconnectRelay() {
        currentState().settings.activeHostOrNull()?.let { connectPaseoHost(it.id) }
    }

    fun refreshPaseoModels(hostId: String? = currentState().settings.activeHostOrNull()?.id) {
        if (!hostId.isNullOrBlank()) relay.refreshModels(hostId)
    }

    // --- Multi-Host Paseo Management ---

    /**
     * Selects the active Paseo host for Hold-to-Talk WITHOUT disconnecting any other host.
     * Multiple Paseo hosts stay connected simultaneously so switching is instant.
     */
    fun selectPaseoHost(hostId: String, announce: Boolean = false) {
        val cur = currentState().settings
        val target = cur.paseoHosts.firstOrNull { it.id == hostId } ?: return
        val next = cur.copy(activePaseoHostId = target.id)
        val needConnect = !relay.isConnected(target.id) &&
            currentState().stateForHost(target.id).relayState != "connecting" &&
            target.pairingUrl.isNotBlank()
        updateSettings(
            next = next,
            reconnectRelay = false,
            syncToPaseo = false,
            reconnectHostIds = if (needConnect) setOf(target.id) else emptySet(),
        )
        scheduleHealthSync()
        if (announce) announceHostSwitch(target)
    }

    fun switchToNextPaseoHost(announce: Boolean = true): PaseoHostProfile? {
        val cur = currentState().settings
        val nextHost = cur.nextHostAfter(cur.activeHostOrNull()?.id.orEmpty()) ?: run {
            if (announce) showHostSwitchFlash("No Paseo host configured")
            return null
        }
        selectPaseoHost(nextHost.id, announce = announce)
        return nextHost
    }

    fun addPaseoHost(pairingUrl: String, password: String, selectImmediately: Boolean = true) {
        val newHost = PaseoHostProfile(
            id = RinglySettingsStore.newHostId(),
            name = "Paseo Host",
            pairingUrl = pairingUrl.trim(),
            password = password.trim(),
        )
        val cur = currentState().settings
        val next = cur.copy(
            paseoHosts = cur.paseoHosts + newHost,
            activePaseoHostId = if (selectImmediately || cur.paseoHosts.isEmpty()) newHost.id else cur.activePaseoHostId,
        )
        updateSettings(
            next = next,
            reconnectRelay = false,
            syncToPaseo = false,
            reconnectHostIds = setOf(newHost.id),
        )
    }

    fun updatePaseoHost(hostId: String, pairingUrl: String, password: String) {
        val cur = currentState().settings
        var endpointChanged = false
        val updated = cur.paseoHosts.map { h ->
            if (h.id != hostId) {
                h
            } else {
                val cleanUrl = pairingUrl.trim()
                val cleanPw = password.trim()
                val urlChanged = cleanUrl != h.pairingUrl
                if (urlChanged || cleanPw != h.password) endpointChanged = true
                h.copy(
                    name = if (urlChanged) "Paseo Host" else h.discoveredHostname.ifBlank { h.name.ifBlank { "Paseo Host" } },
                    discoveredHostname = if (urlChanged) "" else h.discoveredHostname,
                    pairingUrl = cleanUrl,
                    password = cleanPw,
                )
            }
        }
        updateSettings(
            next = cur.copy(paseoHosts = updated),
            reconnectRelay = false,
            syncToPaseo = false,
            reconnectHostIds = if (endpointChanged) setOf(hostId) else emptySet(),
        )
        scheduleHealthSync()
    }

    fun deletePaseoHost(hostId: String): Boolean {
        val cur = currentState().settings
        if (cur.paseoHosts.none { it.id == hostId }) return false
        relay.disconnect(hostId)
        store.deleteHostSecrets(hostId)
        val remaining = cur.paseoHosts.filterNot { it.id == hostId }
        val nextActive = if (cur.activePaseoHostId == hostId) remaining.firstOrNull()?.id.orEmpty() else cur.activePaseoHostId
        updateSettings(
            next = cur.copy(paseoHosts = remaining, activePaseoHostId = nextActive),
            reconnectRelay = false,
            syncToPaseo = false,
            reconnectHostIds = emptySet(),
        )
        scheduleHealthSync()
        return true
    }

    private fun announceHostSwitch(host: PaseoHostProfile) {
        val cfg = currentState().settings
        val lang = if (cfg.voiceLanguage == "it") "it" else "en"
        val spoken = if (lang == "it") "Passato a ${host.name}" else "Switched to ${host.name}"
        val visualText = "Paseo Host: ${host.name}"

        appendLog("HOST", "Switched active Paseo host -> ${host.name}")
        updateState { copy(lastGestureText = "Host: ${host.name}") }
        showHostSwitchFlash(visualText)

        if (audio.shouldSpeak(cfg.outputPolicy)) {
            audio.speakText(spoken, lang)
        }
        if (cfg.taskerBroadcastsEnabled) {
            emitTaskerBroadcast(
                ACTION_TASKER_HOST_SWITCHED,
                mapOf(
                    "host_id" to host.id,
                    "host_name" to host.name,
                ),
            )
        }
    }

    /** Tasker-Flash-style visual announcement (floating Saturn pill when overlay permission granted, Toast fallback). */
    private fun showHostSwitchFlash(message: String) {
        mainHandler.post {
            val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
            if (canOverlay) {
                val shown = runCatching {
                    dismissActiveFlash()
                    val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val d = resources.displayMetrics.density
                    val tv = TextView(this).apply {
                        text = message
                        textSize = 14.5f
                        setTextColor(Color.parseColor("#ECFDF8"))
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setPadding((18 * d).toInt(), (11 * d).toInt(), (18 * d).toInt(), (11 * d).toInt())
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#EE0B1F1C"))
                            cornerRadius = 99f * d
                            setStroke((1.5f * d).toInt(), Color.parseColor("#22D37A"))
                        }
                        elevation = 10f * d
                    }
                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_TOAST
                    }
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        y = (92 * d).toInt()
                    }
                    wm.addView(tv, lp)
                    activeFlashView = tv
                    mainHandler.removeCallbacks(dismissFlashRunnable)
                    mainHandler.postDelayed(dismissFlashRunnable, 2_200L)
                    true
                }.getOrDefault(false)
                if (shown) return@post
            }
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dismissActiveFlash() {
        mainHandler.removeCallbacks(dismissFlashRunnable)
        val v = activeFlashView ?: return
        activeFlashView = null
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(v)
        }
    }

    fun connectRing(address: String? = null) {
        manualRingDisconnect = false
        ble.connectBestRing(address ?: store.getRingAddress())
    }

    /** Reconnects GATT immediately on screen unlock / app resume if OS Bluetooth still sees the ring. */
    fun reconnectIfRingAvailableOnWake() {
        if (manualRingDisconnect || ble.isConnected()) return
        val savedAddr = store.getRingAddress() ?: return
        val hidPresent = scanExistingRingInputDeviceId() != -1
        val osGattPresent = ble.isDeviceGattConnected(savedAddr)
        if (hidPresent || osGattPresent) {
            appendLog("BLE", "Wake recovery: SR116 present at OS layer (hid=$hidPresent, gatt=$osGattPresent) — reconnecting GATT")
            connectRing(savedAddr)
        }
    }

    fun pauseRingForCompanionBind() {
        ble.pauseForCompanionBind()
    }

    fun resumeRingAfterCompanionBind() {
        manualRingDisconnect = false
        refreshSystemKeepAliveStatus()
        ble.connectBestRing(store.getRingAddress())
    }

    fun markAutostartConfigured(configured: Boolean = true) {
        store.setAutostartConfigured(configured)
        refreshSystemKeepAliveStatus()
    }

    fun refreshSystemKeepAliveStatus() {
        val bat = queryBatteryUnrestricted()
        val auto = store.getAutostartConfigured()
        val bound = queryCompanionBound()
        val prev = currentState()
        updateState {
            copy(
                batteryUnrestricted = bat,
                autostartConfigured = auto,
                companionBound = bound,
            )
        }
        if (prev.batteryUnrestricted != bat ||
            prev.autostartConfigured != auto ||
            prev.companionBound != bound
        ) {
            scheduleHealthSync()
        }
    }

    private fun queryBatteryUnrestricted(): Boolean =
        runCatching { powerManager.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)

    private fun queryCompanionBound(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return runCatching {
            val cdm = getSystemService(CompanionDeviceManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.isNotEmpty()
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.isNotEmpty()
            }
        }.getOrDefault(false)
    }

    fun disconnectRing() {
        manualRingDisconnect = true
        pendingManualVitalsRequestedAtMs = 0L
        connectingGraceActive = false
        mainHandler.removeCallbacks(offlineDismissRunnable)
        stopFindRing()
        ble.disconnect(permanent = true)
        stopForegroundNotification()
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
     * Syncs SR116's onboard 0x001E PPG scheduler strictly to the user's configured interval:
     * disabled in manual-only mode (0) so the ring never self-triggers vitals, and enabled at the
     * configured cadence when periodic auto-measuring is programmed.
     */
    private fun syncRingOnboardAutoVitals() {
        if (!ble.isConnected()) return
        val (enabled, interval) = resolveRingOnboardAutoConfig(currentState().settings.vitalsIntervalMin)
        ble.enqueueCommand(Sr116Protocol.cmdSetAutoHeartRate(enabled = enabled, intervalMinutes = interval))
        appendLog("VITALS", "Configured SR116 onboard 0x001E (enabled=$enabled, interval=${interval}m)")
    }

    private fun acquireVitalsWakeLock() {
        runCatching {
            val wl = vitalsWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ringly:vitals_measure",
            ).apply { setReferenceCounted(false) }.also { vitalsWakeLock = it }
            // Keep CPU & BLE GATT timers awake across full 30s SpO2 + 30s HR continuous sweeps even with screen off.
            wl.acquire(160_000L)
        }
    }

    private fun releaseVitalsWakeLock() {
        runCatching {
            val wl = vitalsWakeLock
            if (wl != null && wl.isHeld) wl.release()
        }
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
            autoMissRetryCount = 0
            updateState { copy(nextVitalsAutoAtMs = 0L) }
            scheduleHealthSync()
            return
        }

        val now = System.currentTimeMillis()
        val effectiveAnchor = anchorMs
            ?: maxOf(store.getLastVitalsMeasureAtMs(), health.latestVitalTimestampMs())
        val nextAt = computeNextAutoVitalsAtMs(now, mins, effectiveAnchor)
        val delayMs = (nextAt - now).coerceAtLeast(15_000L)

        mainHandler.postDelayed(autoVitalsRunnable, delayMs)
        scheduleExactOrInexactAlarm(nextAt, pi)
        updateState { copy(nextVitalsAutoAtMs = nextAt) }
        appendLog("VITALS", "Next auto-measure scheduled in ${delayMs / 60_000L}m (${SimpleDateFormat("HH:mm", Locale.US).format(Date(nextAt))})")
        scheduleHealthSync()
    }

    private fun triggerScheduledAutoVitals() {
        val mins = currentState().settings.vitalsIntervalMin
        if (mins <= 0) return
        // If a measurement is already running right now, never overwrite nextVitalsAutoAtMs with a +5m retry.
        if (vitalsPhase != VitalsPhase.IDLE) return
        if (pttSessionActive) {
            val retryAt = System.currentTimeMillis() + 5 * 60_000L
            mainHandler.removeCallbacks(autoVitalsRunnable)
            mainHandler.postDelayed(autoVitalsRunnable, 5 * 60_000L)
            scheduleExactOrInexactAlarm(retryAt, autoVitalsAlarmPendingIntent())
            updateState { copy(nextVitalsAutoAtMs = retryAt) }
            return
        }
        if (!ble.isConnected()) {
            // Do not queue an ambush measurement for next app open; ring onboard 0x001E logs offline flash data.
            val now = System.currentTimeMillis()
            store.setLastVitalsMeasureAtMs(now)
            rescheduleAutoVitalsMeasure(anchorMs = now)
            appendLog("VITALS", "Auto vitals skipped while ring offline — rescheduled next interval")
            return
        }
        startVitalsMeasurement(manual = false)
    }

    fun startHeartRateMeasurement(): Boolean = startVitalsMeasurement(manual = true)
    fun startSpo2Measurement(): Boolean = startVitalsMeasurement(manual = true)

    private fun clearVitalsTimers() {
        mainHandler.removeCallbacks(spo2OpenCommandRunnable)
        mainHandler.removeCallbacks(spo2AckRetryRunnable)
        mainHandler.removeCallbacks(spo2PhaseAdvanceRunnable)
        mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrStartDelayedRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseFinalizeRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)
    }

    fun startVitalsMeasurement(manual: Boolean = true): Boolean {
        if (!ble.isConnected()) {
            if (manual && !manualRingDisconnect) {
                pendingManualVitalsRequestedAtMs = System.currentTimeMillis()
                connectRing()
                updateState { copy(vitalsMeasureStatus = "Connecting ring over Bluetooth to measure…") }
                appendLog("VITALS", "Queued manual vitals measurement until BLE connects")
                return true
            }
            pendingManualVitalsRequestedAtMs = 0L
            if (manual) {
                updateState { copy(vitalsMeasureStatus = "Ring disconnected — tap Connect to measure") }
            }
            return false
        }
        if (vitalsPhase != VitalsPhase.IDLE) return true
        pendingManualVitalsRequestedAtMs = 0L
        mainHandler.removeCallbacks(restoreOnboardAutoVitalsRunnable)
        vitalsPhase = VitalsPhase.SPO2
        vitalsSessionManual = manual
        vitalsSessionRecordTs = 0L
        hrAckReceived = false
        spo2AckReceived = false
        hrFirstValidMs = 0L
        spo2FirstValidMs = 0L
        hrRxPacketCount = 0
        hrPassRxPacketCount = 0
        spo2RxPacketCount = 0
        spo2PassRxPacketCount = 0
        hrEndCount = 0
        spo2EndCount = 0
        hrOpenSentAtMs = 0L
        spo2OpenSentAtMs = 0L
        spo2PhaseStartedAtMs = 0L
        hrPhaseStartedAtMs = 0L
        hrEmptyRetryUsed = false
        spo2EmptyRetryUsed = false
        postHrSpo2RetryUsed = false
        synchronized(hrOtherCmds) { hrOtherCmds.clear() }
        synchronized(hrSessionSamples) { hrSessionSamples.clear() }
        synchronized(spo2SessionSamples) { spo2SessionSamples.clear() }

        // Cancel any pending auto-measure alarm immediately so a delayed AlarmManager delivery cannot fire mid-run
        // and overwrite Next HH:MM with +5m; preview next auto run as 1 full interval from now.
        mainHandler.removeCallbacks(autoVitalsRunnable)
        runCatching { alarmManager.cancel(autoVitalsAlarmPendingIntent()) }
        val intervalMin = currentState().settings.vitalsIntervalMin
        val previewNextAt = if (intervalMin > 0) System.currentTimeMillis() + intervalMin * 60_000L else 0L

        acquireVitalsWakeLock()
        ble.requestHighPriority()
        updateState {
            copy(
                measuringHr = true,
                measuringSpo2 = true,
                vitalsMeasureStatus = "Measuring Blood Oxygen (Heart Rate next)…",
                nextVitalsAutoAtMs = previewNextAt,
            )
        }
        refreshNotification()
        pushHealthToRingly()

        clearVitalsTimers()
        clearPendingUnsolicitedVitals()
        cancelHistorySyncQueue()
        mainHandler.removeCallbacks(flashBackfillRunnable)
        // Phase 1: SpO2 FIRST (single clean LoraFit pass: 0x0017 -> 0x0018/0x0019), then Phase 2: HR (0x0007 -> 0x000B/0x0011).
        mainHandler.postDelayed(spo2OpenCommandRunnable, 350L)
        appendLog("VITALS", "Started unified measurement (manual=$manual, LoraFit clean SpO2 -> HR)")
        return true
    }

    /**
     * Completes a partial onboard ring measurement (e.g. ring pushed HR without SpO2 at :29 / :44)
     * by running only the missing sensor phase onto the existing timestamp without duplicating the row.
     */
    private fun startSingleMissingVitalPass(targetTsMs: Long, existingHr: Int?, existingSpo2: Int?) {
        if (!ble.isConnected() || vitalsPhase != VitalsPhase.IDLE) return
        mainHandler.removeCallbacks(restoreOnboardAutoVitalsRunnable)
        cancelHistorySyncQueue()
        vitalsSessionManual = false
        vitalsSessionRecordTs = targetTsMs
        hrAckReceived = false
        spo2AckReceived = false
        hrFirstValidMs = 0L
        spo2FirstValidMs = 0L
        hrRxPacketCount = 0
        hrPassRxPacketCount = 0
        spo2RxPacketCount = 0
        spo2PassRxPacketCount = 0
        hrEndCount = 0
        spo2EndCount = 0
        hrOpenSentAtMs = 0L
        spo2OpenSentAtMs = 0L
        spo2PhaseStartedAtMs = 0L
        hrPhaseStartedAtMs = 0L
        hrEmptyRetryUsed = false
        spo2EmptyRetryUsed = false
        postHrSpo2RetryUsed = true
        synchronized(hrOtherCmds) { hrOtherCmds.clear() }
        synchronized(hrSessionSamples) {
            hrSessionSamples.clear()
            if (existingHr != null) hrSessionSamples.add(existingHr)
        }
        synchronized(spo2SessionSamples) {
            spo2SessionSamples.clear()
            if (existingSpo2 != null) spo2SessionSamples.add(existingSpo2)
        }
        mainHandler.removeCallbacks(autoVitalsRunnable)
        runCatching { alarmManager.cancel(autoVitalsAlarmPendingIntent()) }
        val intervalMin = currentState().settings.vitalsIntervalMin
        val previewNextAt = if (intervalMin > 0) System.currentTimeMillis() + intervalMin * 60_000L else 0L
        acquireVitalsWakeLock()
        ble.requestHighPriority()
        clearVitalsTimers()
        mainHandler.removeCallbacks(flashBackfillRunnable)
        if (existingSpo2 == null) {
            vitalsPhase = VitalsPhase.SPO2_RETRY
            updateState {
                copy(
                    measuringHr = false,
                    measuringSpo2 = true,
                    vitalsMeasureStatus = "HR ${existingHr ?: "--"} bpm · Completing Blood Oxygen…",
                    nextVitalsAutoAtMs = previewNextAt,
                )
            }
            mainHandler.postDelayed(spo2OpenCommandRunnable, 1_500L)
        } else {
            vitalsPhase = VitalsPhase.HR
            updateState {
                copy(
                    measuringHr = true,
                    measuringSpo2 = false,
                    vitalsMeasureStatus = "O2 $existingSpo2% · Completing Heart Rate…",
                    nextVitalsAutoAtMs = previewNextAt,
                )
            }
            mainHandler.postDelayed(hrStartDelayedRunnable, 1_500L)
        }
        refreshNotification()
        pushHealthToRingly()
    }

    private fun clearPendingUnsolicitedVitals() {
        mainHandler.removeCallbacks(unsolicitedVitalsCompleteRunnable)
        pendingUnsolicitedTsMs = 0L
        pendingUnsolicitedReceivedAtMs = 0L
        pendingUnsolicitedHr = null
        pendingUnsolicitedSpo2 = null
    }

    private fun finishSpo2PhaseAndStartHr(reason: String) {
        if (vitalsPhase != VitalsPhase.SPO2) return
        mainHandler.removeCallbacks(spo2OpenCommandRunnable)
        mainHandler.removeCallbacks(spo2AckRetryRunnable)
        mainHandler.removeCallbacks(spo2PhaseAdvanceRunnable)
        mainHandler.removeCallbacks(spo2PhaseTimeoutRunnable)
        if (ble.isConnected()) {
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(false))
        }

        val spo2Snap = synchronized(spo2SessionSamples) { spo2SessionSamples.toList() }
        val settledSpo2 = HealthRepository.computeSettledSpo2(spo2Snap)
        val spNote = if (settledSpo2 != null) {
            "O2 $settledSpo2% locked · Starting Heart Rate…"
        } else {
            "Starting Heart Rate…"
        }
        appendLog("VITALS", "Phase 1 SpO2 ended ($reason, ack=$spo2AckReceived, rx=$spo2RxPacketCount, valid=${spo2Snap.size}, settled=$settledSpo2) -> Phase 2 HR")

        vitalsPhase = VitalsPhase.HR
        hrOpenSentAtMs = 0L
        hrPhaseStartedAtMs = 0L
        updateState {
            copy(
                vitalsMeasureStatus = spNote,
                latestSpo2 = health.latestSpo2(),
                healthRevision = System.currentTimeMillis(),
            )
        }
        refreshNotification()
        pushHealthToRingly()

        if (!ble.isConnected()) {
            finalizeVitalsMeasurement(reason = "disconnected")
            return
        }
        // Let Bluetrum red/IR SpO2 LEDs & AFE fully power down (~2s cooldown) before starting green HR PPG.
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrStartDelayedRunnable)
        if (currentState().settings.vitalsIntervalMin > 0) {
            mainHandler.postDelayed(hrStartDelayedRunnable, SENSOR_SWITCH_COOLDOWN_MS)
        } else {
            mainHandler.postDelayed(hrAutoEnableRunnable, 1_500L)
        }
    }

    private fun handleHrPassCompleted(reason: String, ringEnded: Boolean) {
        if (vitalsPhase != VitalsPhase.HR) return
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrStartDelayedRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseFinalizeRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)

        val rawSnap = synchronized(hrSessionSamples) { hrSessionSamples.toList() }
        val settledHr = HealthRepository.computeSettledHr(rawSnap)

        if (settledHr == null) {
            if (!hrEmptyRetryUsed && ble.isConnected()) {
                hrEmptyRetryUsed = true
                hrFirstValidMs = 0L
                hrOpenSentAtMs = 0L
                hrPhaseStartedAtMs = 0L
                appendLog("VITALS", "HR phase ended empty ($reason, ack=$hrAckReceived, rx=$hrRxPacketCount) — retrying 0x001E + 0x0007 once")
                if (!ringEnded) ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
                val settledSpo2 = HealthRepository.computeSettledSpo2(synchronized(spo2SessionSamples) { spo2SessionSamples.toList() })
                val prefix = if (settledSpo2 != null) "O2 $settledSpo2% · " else ""
                updateState { copy(vitalsMeasureStatus = "${prefix}Re-locking Heart Rate…") }
                refreshNotification()
                mainHandler.postDelayed(hrAutoEnableRunnable, 1_800L)
                return
            }
            finishHrPhase(reason = "${reason}_empty")
            return
        }

        // Single clean LoraFit pass complete — never re-open 0x0007 or artificially stretch for spread.
        finishHrPhase(reason = reason)
    }

    private fun finishHrPhase(reason: String) {
        if (vitalsPhase != VitalsPhase.HR) return
        mainHandler.removeCallbacks(hrAutoEnableRunnable)
        mainHandler.removeCallbacks(hrStartDelayedRunnable)
        mainHandler.removeCallbacks(hrAckRetryRunnable)
        mainHandler.removeCallbacks(hrPhaseFinalizeRunnable)
        mainHandler.removeCallbacks(hrPhaseTimeoutRunnable)

        val settledSpo2 = HealthRepository.computeSettledSpo2(synchronized(spo2SessionSamples) { spo2SessionSamples.toList() })
        val settledHr = HealthRepository.computeSettledHr(synchronized(hrSessionSamples) { hrSessionSamples.toList() })
        // Only run Phase 3 SpO2 retry when HR locked (proving ring is seated on finger); skip extra wait if both missed.
        if (settledSpo2 == null && settledHr != null && !postHrSpo2RetryUsed && ble.isConnected()) {
            postHrSpo2RetryUsed = true
            spo2FirstValidMs = 0L
            spo2OpenSentAtMs = 0L
            spo2PhaseStartedAtMs = 0L
            vitalsPhase = VitalsPhase.SPO2_RETRY
            ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
            val hrNote = "HR $settledHr bpm · Re-locking Blood Oxygen…"
            appendLog("VITALS", "Phase 2 HR ended ($reason, settled=$settledHr) with empty SpO2 -> Phase 3 SPO2_RETRY")
            updateState {
                copy(
                    vitalsMeasureStatus = hrNote,
                    latestHr = health.latestHeartRate(),
                    healthRevision = System.currentTimeMillis(),
                )
            }
            refreshNotification()
            pushHealthToRingly()
            mainHandler.removeCallbacks(spo2OpenCommandRunnable)
            mainHandler.postDelayed(spo2OpenCommandRunnable, SENSOR_SWITCH_COOLDOWN_MS)
            return
        }

        finalizeVitalsMeasurement(reason = reason)
    }

    private fun finalizeVitalsMeasurement(reason: String) {
        clearVitalsTimers()
        releaseVitalsWakeLock()

        if (ble.isConnected()) {
            ble.enqueueCommand(Sr116Protocol.cmdCloseHeartRate())
            ble.enqueueCommand(Sr116Protocol.cmdOpenCloseSpo2(false))
            if (currentState().settings.vitalsIntervalMin <= 0) {
                // Delay 0x001E(false) by 400ms so Bluetrum flash write never collides with optical LED shutdown.
                mainHandler.removeCallbacks(restoreOnboardAutoVitalsRunnable)
                mainHandler.postDelayed(restoreOnboardAutoVitalsRunnable, 400L)
            }
        }

        val hrRawCollected = synchronized(hrSessionSamples) {
            val copy = hrSessionSamples.toList()
            hrSessionSamples.clear()
            copy
        }
        val spo2RawCollected = synchronized(spo2SessionSamples) {
            val copy = spo2SessionSamples.toList()
            spo2SessionSamples.clear()
            copy
        }
        val extraCmds = synchronized(hrOtherCmds) { hrOtherCmds.distinct().take(4).joinToString(",") }

        val hrSettled = HealthRepository.computeSettledHr(hrRawCollected)
        val spo2Settled = HealthRepository.computeSettledSpo2(spo2RawCollected)

        val now = System.currentTimeMillis()
        val wasManual = vitalsSessionManual
        val capturedAny = hrSettled != null || spo2Settled != null
        val hrDiag = buildString {
            append(if (hrAckReceived) "ack" else "no-ack")
            append("/rx=").append(hrRxPacketCount)
            if (hrEndCount > 0) append("/end=").append(hrEndCount)
            if (extraCmds.isNotEmpty()) append("/u=").append(extraCmds)
        }
        val spo2Diag = buildString {
            append(if (spo2AckReceived) "ack" else "no-ack")
            append("/rx=").append(spo2RxPacketCount)
            if (spo2EndCount > 0) append("/end=").append(spo2EndCount)
        }

        val statusMsg = if (capturedAny) {
            // Preserve the session's initial timestamp key so live updates and final save never create duplicate Paseo rows.
            val finalRecordTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
            vitalsSessionRecordTs = health.upsertSessionVitals(
                previousTsMs = vitalsSessionRecordTs,
                newTsMs = finalRecordTs,
                hrAvg = hrSettled,
                hrMin = hrSettled,
                hrMax = hrSettled,
                spo2Avg = spo2Settled,
                spo2Min = spo2Settled,
                spo2Max = spo2Settled,
                manual = wasManual,
            )
            lastFinishedVitalsSessionTs = vitalsSessionRecordTs
            lastFinishedVitalsAtMs = now
            lastFinishedVitalsHasHr = hrSettled != null
            lastFinishedVitalsHasSpo2 = spo2Settled != null
            lastFinishedVitalsManual = wasManual
            // Anchor next automatic measurement to this exact completion timestamp!
            store.setLastVitalsMeasureAtMs(now)
            appendLog(
                "VITALS",
                "Saved ($reason, manual=$wasManual): HR=$hrSettled bpm (n=${hrRawCollected.size}, $hrDiag), SpO2=$spo2Settled% (n=${spo2RawCollected.size}, $spo2Diag)",
            )
            if ((hrSettled == null || spo2Settled == null) && ble.isConnected()) {
                mainHandler.postDelayed({
                    if (ble.isConnected() && vitalsPhase == VitalsPhase.IDLE) enqueueSerializedHealthHistoryOnly()
                }, 2_000L)
                // Also schedule one quiet poll right after the current 5-minute flash bucket closes (:x4:59 / :x9:59)
                // so SR116's onboard flash HR/SpO2 reading backfills cleanly into this session.
                val next5MinBoundaryMs = ((now / 300_000L) + 1L) * 300_000L + 4_000L
                val backfillDelayMs = (next5MinBoundaryMs - now).coerceIn(10_000L, 310_000L)
                mainHandler.removeCallbacks(flashBackfillRunnable)
                mainHandler.postDelayed(flashBackfillRunnable, backfillDelayMs)
            }
            when {
                hrSettled != null && spo2Settled != null -> "Saved · HR $hrSettled bpm · O2 $spo2Settled%"
                hrSettled != null -> "Saved · HR $hrSettled bpm (SpO2 no lock: $spo2Diag)"
                else -> "Saved · O2 $spo2Settled% (HR no lock: $hrDiag · syncing flash…)"
            }
        } else {
            lastFinishedVitalsSessionTs = 0L
            lastFinishedVitalsAtMs = now
            lastFinishedVitalsHasHr = false
            lastFinishedVitalsHasSpo2 = false
            appendLog(
                "VITALS",
                "Ended with 0 valid readings ($reason, HR=$hrDiag, SpO2=$spo2Diag)",
            )
            if (ble.isConnected()) {
                mainHandler.postDelayed({
                    if (ble.isConnected() && vitalsPhase == VitalsPhase.IDLE) enqueueSerializedHealthHistoryOnly()
                }, 2_000L)
            }
            "No lock (HR $hrDiag · O2 $spo2Diag) — tighten ring & retry"
        }

        vitalsPhase = VitalsPhase.IDLE
        vitalsSessionRecordTs = 0L
        hrOpenSentAtMs = 0L
        spo2OpenSentAtMs = 0L
        if (deferHistorySyncAfterVitals && ble.isConnected()) {
            deferHistorySyncAfterVitals = false
            mainHandler.postDelayed({ syncAllHealthHistory() }, 2_500L)
        }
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
            autoMissRetryCount = 0
            rescheduleAutoVitalsMeasure(anchorMs = now)
        } else if (!wasManual && autoMissRetryCount < 1 && currentState().settings.vitalsIntervalMin > 0) {
            // Auto run missed optical lock (e.g. hand moving) — persist attempt anchor & schedule one quiet retry in 10m.
            store.setLastVitalsMeasureAtMs(now)
            autoMissRetryCount += 1
            val retryAt = now + 10 * 60_000L
            mainHandler.removeCallbacks(autoVitalsRunnable)
            mainHandler.postDelayed(autoVitalsRunnable, 10 * 60_000L)
            scheduleExactOrInexactAlarm(retryAt, autoVitalsAlarmPendingIntent())
            updateState { copy(nextVitalsAutoAtMs = retryAt) }
            appendLog("VITALS", "Auto run missed lock — scheduled single retry in 10m")
        } else {
            store.setLastVitalsMeasureAtMs(now)
            autoMissRetryCount = 0
            rescheduleAutoVitalsMeasure(anchorMs = now)
        }
        refreshNotification()
        if (wasManual && !MainActivity.isForeground) {
            postVitalsResultNotification(statusMsg)
        }
        pushHealthToRingly()
    }

    private fun cancelHistorySyncQueue() {
        mainHandler.removeCallbacks(historySyncStepTimeoutRunnable)
        historySyncQueue.clear()
        activeHistorySyncStep = null
    }

    private fun enqueueSerializedHealthHistoryOnly() {
        if (!ble.isConnected() || vitalsPhase != VitalsPhase.IDLE) return
        if (activeHistorySyncStep != null) return
        historySyncQueue.addLast(
            HistorySyncStep(Sr116Protocol.CMD_HEALTH_HISTORY, Sr116Protocol.CMD_HEALTH_EMPTY, Sr116Protocol.cmdGetHealthHistory(0), "health(0)"),
        )
        pumpHistorySyncQueue()
    }

    private fun pumpHistorySyncQueue() {
        mainHandler.removeCallbacks(historySyncStepTimeoutRunnable)
        if (!ble.isConnected() || vitalsPhase != VitalsPhase.IDLE) {
            cancelHistorySyncQueue()
            return
        }
        if (activeHistorySyncStep != null) return
        val next = historySyncQueue.removeFirstOrNull() ?: return
        activeHistorySyncStep = next
        ble.enqueueCommand(next.packet)
        mainHandler.postDelayed(historySyncStepTimeoutRunnable, HISTORY_STEP_TIMEOUT_MS)
    }

    private fun onHistorySyncPacketProgress(cmd: Int, finished: Boolean) {
        val active = activeHistorySyncStep ?: return
        if (cmd != active.expectedCmd && cmd != active.emptyCmd) return
        mainHandler.removeCallbacks(historySyncStepTimeoutRunnable)
        if (finished || cmd == active.emptyCmd) {
            activeHistorySyncStep = null
            mainHandler.postDelayed({ pumpHistorySyncQueue() }, 180L)
        } else {
            // Reset per-packet watchdog while multi-packet history stream is actively arriving.
            mainHandler.postDelayed(historySyncStepTimeoutRunnable, HISTORY_STEP_TIMEOUT_MS)
        }
    }

    fun syncAllHealthHistory() {
        if (ble.isConnected()) {
            if (vitalsPhase != VitalsPhase.IDLE) {
                deferHistorySyncAfterVitals = true
                return
            }
            updateState { copy(syncingSteps = true, syncingSleep = true) }
            mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
            mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
            mainHandler.postDelayed(stepsSyncTimeoutRunnable, 15_000L)
            mainHandler.postDelayed(sleepSyncTimeoutRunnable, 18_000L)
            ble.enqueueCommand(Sr116Protocol.cmdGetBattery())
            ble.enqueueCommand(Sr116Protocol.cmdGetCurrentSteps())
            // Serialize multi-packet history transfers one-by-one so SR116 never aborts packets 2..N mid-stream.
            cancelHistorySyncQueue()
            historySyncQueue.addLast(
                HistorySyncStep(Sr116Protocol.CMD_HEALTH_HISTORY, Sr116Protocol.CMD_HEALTH_EMPTY, Sr116Protocol.cmdGetHealthHistory(0), "health(0)"),
            )
            historySyncQueue.addLast(
                HistorySyncStep(Sr116Protocol.CMD_STEP_HISTORY, Sr116Protocol.CMD_STEP_EMPTY, Sr116Protocol.cmdGetStepHistory(0), "steps(0)"),
            )
            historySyncQueue.addLast(
                HistorySyncStep(Sr116Protocol.CMD_SLEEP_HISTORY, Sr116Protocol.CMD_SLEEP_EMPTY, Sr116Protocol.cmdGetSleepHistory(0), "sleep(0)"),
            )
            historySyncQueue.addLast(
                HistorySyncStep(Sr116Protocol.CMD_HEALTH_HISTORY, Sr116Protocol.CMD_HEALTH_EMPTY, Sr116Protocol.cmdGetHealthHistory(1), "health(1)"),
            )
            historySyncQueue.addLast(
                HistorySyncStep(Sr116Protocol.CMD_SLEEP_HISTORY, Sr116Protocol.CMD_SLEEP_EMPTY, Sr116Protocol.cmdGetSleepHistory(1), "sleep(1)"),
            )
            mainHandler.postDelayed({ pumpHistorySyncQueue() }, 350L)
            appendLog("HEALTH", "Requested serialized vitals, steps, and sleep history from SR116")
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

    // --- Ring Tap Gesture Router (1x, 2x, 3x, 4x) ---

    fun handleRingTap(tapCount: Int, source: String = "ring_hid") {
        val count = tapCount.coerceIn(1, 4)
        val cfg = currentState().settings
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
            GestureAction.SWITCH_PASEO_HOST -> {
                switchToNextPaseoHost(announce = true)
            }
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
            GestureAction.READ_STATUS -> speakQuickRingStatus()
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

    // --- Microphone Priority Selection & Push-To-Talk Voice Engine ---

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
        if (shouldKeepForegroundAlive()) {
            startForegroundCompat(requireMicType = true)
        }
        audio.beginPhoneMicCapture(preferEarbudsMic = (nextMic == MicSourceId.EARBUDS))
        appendLog("MIC", "$reason -> ${nextMic.label}")
        updateState { copy(pttStatusText = "Listening (${nextMic.label})…") }
    }

    private fun cancelActivePttSession(reason: String) {
        if (!pttSessionActive) return
        pttSessionActive = false
        ringMicStage = 0
        pttRingMicFailedToFallback = false
        mainHandler.removeCallbacks(ringMicFallbackRunnable)
        mainHandler.removeCallbacks(pttMaxDurationRunnable)
        runCatching { audio.finishRingMicCapture() }
        runCatching { audio.finishPhoneMicCapture() }
        appendLog("PTT", "Cancelled active session ($reason)")
        updateState { copy(pttActive = false, pttStatusText = "Ready — hold ring button to speak") }
        if (shouldKeepForegroundAlive()) {
            startForegroundCompat(requireMicType = false)
        }
    }

    fun startPushToTalk(fromRing: Boolean) {
        val cfg = currentState().settings
        if (fromRing) {
            val startAct = cfg.holdStartAction
            appendLog("HOLD", "Hold Start -> ${startAct.label} (holdVoice=${cfg.holdVoiceEnabled})")
            if (cfg.taskerBroadcastsEnabled || startAct == GestureAction.TASKER_ONLY) {
                val extras = mapOf(
                    "gesture" to "hold_start",
                    "action" to startAct.id,
                    "from_ring" to "true",
                    "ring_name" to (currentState().ringName ?: "SR116"),
                    "battery" to (currentState().battery?.toString() ?: "-1"),
                    "steps" to (currentState().todaySteps?.steps?.toString() ?: "0"),
                    "hr" to (currentState().latestHr?.bpm?.toString() ?: "0"),
                    "connected" to currentState().ringConnected.toString(),
                )
                emitTaskerBroadcast(ACTION_TASKER_HOLD_START, extras)
                emitTaskerBroadcast(ACTION_TASKER_GESTURE, extras)
            }
            if (startAct != GestureAction.TASKER_ONLY && startAct != GestureAction.NONE) {
                executeTapAction(startAct, 0)
            }
            if (!cfg.holdVoiceEnabled) {
                updateState { copy(lastGestureText = "Last: Hold Start -> ${startAct.label}") }
                return
            }
        }

        if (pttSessionActive) return
        val activeHost = cfg.activeHostOrNull()
        if (activeHost == null) {
            audio.playToneError()
            updateState { copy(pttStatusText = "No Paseo host configured — add a host in Ringly") }
            return
        }
        if (!relay.isConnected(activeHost.id)) {
            connectHost(activeHost)
            audio.playToneError()
            updateState { copy(pttStatusText = "${activeHost.name} is offline — reconnecting…") }
            return
        }

        pttSessionActive = true
        pttRingMicFailedToFallback = false
        loggedFirstRingOpus = false
        ringMicStage = 0
        pttStartedAtMs = System.currentTimeMillis()
        mainHandler.removeCallbacks(pttMaxDurationRunnable)
        mainHandler.postDelayed(pttMaxDurationRunnable, PTT_MAX_HOLD_MS)
        // Promote FGS to MICROPHONE before opening AudioRecord so Android 14+ never zeroes background mic frames.
        if (shouldKeepForegroundAlive()) {
            startForegroundCompat(requireMicType = true)
        }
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
            updateState { copy(pttActive = true, pttStatusText = "Listening (Smart Ring Mic -> ${activeHost.name})…") }
            appendLog("PTT", "Start (ring -> ${activeHost.name}, fromRing=$fromRing)")
            mainHandler.removeCallbacks(ringMicFallbackRunnable)
            mainHandler.postDelayed(ringMicFallbackRunnable, 750L)
        } else {
            audio.beginPhoneMicCapture(preferEarbudsMic = (chosenMic == MicSourceId.EARBUDS))
            updateState { copy(pttActive = true, pttStatusText = "Listening (${chosenMic.label} -> ${activeHost.name})…") }
            appendLog("PTT", "Start (${chosenMic.id} -> ${activeHost.name}, fromRing=$fromRing)")
        }

        if (cfg.taskerBroadcastsEnabled) {
            if (!fromRing) emitTaskerBroadcast(ACTION_TASKER_HOLD_START, mapOf("from_ring" to "false"))
            emitTaskerBroadcast(ACTION_TASKER_PTT, mapOf("event" to "ptt_down", "from_ring" to fromRing.toString()))
        }
        refreshNotification()
    }

    fun stopPushToTalk(fromRing: Boolean) {
        val cfg = currentState().settings
        if (fromRing) {
            val endAct = cfg.holdEndAction
            appendLog("HOLD", "Hold End -> ${endAct.label} (pttActive=$pttSessionActive)")
            if (cfg.taskerBroadcastsEnabled || endAct == GestureAction.TASKER_ONLY) {
                val extras = mapOf(
                    "gesture" to "hold_end",
                    "action" to endAct.id,
                    "from_ring" to "true",
                    "ring_name" to (currentState().ringName ?: "SR116"),
                    "battery" to (currentState().battery?.toString() ?: "-1"),
                    "steps" to (currentState().todaySteps?.steps?.toString() ?: "0"),
                    "hr" to (currentState().latestHr?.bpm?.toString() ?: "0"),
                    "connected" to currentState().ringConnected.toString(),
                )
                emitTaskerBroadcast(ACTION_TASKER_HOLD_END, extras)
                emitTaskerBroadcast(ACTION_TASKER_GESTURE, extras)
            }
            if (endAct != GestureAction.TASKER_ONLY && endAct != GestureAction.NONE) {
                executeTapAction(endAct, 0)
            }
        }

        if (!pttSessionActive) {
            if (fromRing && !cfg.holdVoiceEnabled) {
                updateState { copy(lastGestureText = "Last: Hold End -> ${cfg.holdEndAction.label}") }
            }
            return
        }
        pttSessionActive = false
        ringMicStage = 0
        mainHandler.removeCallbacks(ringMicFallbackRunnable)
        mainHandler.removeCallbacks(pttMaxDurationRunnable)
        audio.playToneStop()

        if (cfg.taskerBroadcastsEnabled) {
            if (!fromRing) emitTaskerBroadcast(ACTION_TASKER_HOLD_END, mapOf("from_ring" to "false"))
            emitTaskerBroadcast(ACTION_TASKER_PTT, mapOf("event" to "ptt_up", "from_ring" to fromRing.toString()))
        }

        val holdDurationMs = System.currentTimeMillis() - pttStartedAtMs
        if (pttActiveMicSource == MicSourceId.RING && !pttRingMicFailedToFallback) {
            ble.sendImmediate(Sr116Protocol.cmdControlAudioMode(Sr116Protocol.AUDIO_STOP))
            mainHandler.postDelayed({
                val ringPcm = audio.finishRingMicCapture()
                if (shouldKeepForegroundAlive() && !pttSessionActive) startForegroundCompat(requireMicType = false)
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
        if (shouldKeepForegroundAlive()) {
            startForegroundCompat(requireMicType = false)
        }
        updateState { copy(pttActive = false) }
        dispatchCapturedPcm(pcmBytes, "phone_mic", holdDurationMs)
    }

    fun submitTextPtt(prompt: String) {
        lastCapturedPcmForSttFallback = null
        sendToPaseo(pcmBytes = null, textPrompt = prompt, sourceLabel = "phone_mic")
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
        val activeHost = cfg.activeHostOrNull()
        if (activeHost == null) {
            updateState { copy(pttActive = false, pttStatusText = "No Paseo host configured") }
            audio.playToneError()
            refreshNotification()
            return
        }
        lastCapturedPcmForSttFallback = pcmBytes
        lastCapturedSourceForSttFallback = sourceLabel

        val hostState = currentState().stateForHost(activeHost.id)
        if (activeHost.isLoopbackEndpoint() || !hostState.hasServerStt) {
            // Hosts without server ONNX STT (e.g. Paseolly on Android) transcribe locally with Android Neural STT.
            transcribeLocallyAndSendToPaseo(pcmBytes, sourceLabel)
        } else {
            sendToPaseo(pcmBytes = pcmBytes, textPrompt = "", sourceLabel = sourceLabel)
        }
        refreshNotification()
    }

    private fun transcribeLocallyAndSendToPaseo(pcmBytes: ByteArray, sourceLabel: String) {
        val cfg = currentState().settings
        val activeHost = cfg.activeHostOrNull() ?: return
        updateState { copy(pttActive = false, pttStatusText = "Transcribing speech for ${activeHost.name}…") }
        scope.launch {
            val stt = OnDeviceSpeechTranscriber.transcribePcm16(
                context = this@RingForegroundService,
                pcm16 = pcmBytes,
                languageHint = cfg.voiceLanguage,
            )
            lastCapturedPcmForSttFallback = null
            if (!stt.ok || stt.transcript.isBlank()) {
                audio.playToneError()
                val msg = stt.error ?: "Didn't catch speech"
                appendLog("STT", "On-device STT failed: $msg")
                updateState { copy(pttStatusText = msg) }
                refreshNotification()
                return@launch
            }
            appendLog("STT", "On-device STT -> \"${stt.transcript}\"")
            sendToPaseo(pcmBytes = null, textPrompt = stt.transcript, sourceLabel = sourceLabel)
        }
    }

    private fun sendToPaseo(pcmBytes: ByteArray?, textPrompt: String, sourceLabel: String) {
        val cfg = currentState().settings
        val activeHost = cfg.activeHostOrNull()
        if (activeHost == null) {
            updateState { copy(pttActive = false, pttStatusText = "No Paseo host configured") }
            return
        }
        val hostState = currentState().stateForHost(activeHost.id)
        val speakWanted = audio.shouldSpeak(cfg.outputPolicy)
        val skipServerTts = !speakWanted ||
            activeHost.isLoopbackEndpoint() ||
            !hostState.hasServerTts ||
            activeHost.paseoTtsMode == TtsEngineMode.PHONE_NEURAL
        val langParam = if (cfg.voiceLanguage == "auto") "" else cfg.voiceLanguage
        val b64 = if (pcmBytes != null) Base64.encodeToString(pcmBytes, Base64.NO_WRAP) else ""

        updateState { copy(pttActive = false, pttStatusText = "Asking ${activeHost.name}…") }
        relay.submitPtt(
            hostId = activeHost.id,
            audioBase64 = b64,
            format = "pcm16",
            sampleRate = 16000,
            source = sourceLabel,
            textOverride = textPrompt,
            skipTts = skipServerTts,
            modelOverride = activeHost.paseoModel,
            thinkingOverride = activeHost.paseoThinkingLevel,
            language = langParam,
            accountOverride = activeHost.paseoAccountId,
            modeOverride = activeHost.paseoPermissionMode.ifBlank { "full_access" },
        )
    }

    private fun deliverSpokenReply(
        platformLabel: String,
        replyText: String,
        language: String,
        policy: SpeakPolicy,
        serverAudioBase64: String,
        serverMimeType: String,
        openUrl: String = "",
    ) {
        val buds = audio.isEarbudsOrHeadsetConnected()
        val speakNow = audio.shouldSpeak(policy)
        updateState { copy(earbudsConnected = buds, earbudsHasMic = audio.hasEarbudsWithMic()) }

        postReplyNotification("$platformLabel · ${language.uppercase()}", replyText, openUrl = openUrl)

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

    // --- Sr116BleManager.Listener ---

    override fun onConnectionChanged(connected: Boolean, deviceName: String?, address: String?, detail: String) {
        if (connected && !address.isNullOrBlank()) store.setRingAddress(address)
        if (connected && !deviceName.isNullOrBlank()) hidMonitor.setExpectedRingName(deviceName)
        val wasMeasuringOnDisconnect = !connected && vitalsPhase != VitalsPhase.IDLE
        var resumeNote = ""
        if (!connected) {
            cancelActivePttSession("ble_disconnected")
            stopFindRing()
            releaseVitalsWakeLock()
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            mainHandler.removeCallbacks(postConnectInitRunnable)
            mainHandler.removeCallbacks(postConnectSyncRunnable)
            mainHandler.removeCallbacks(postConnectManualVitalsRunnable)
            mainHandler.removeCallbacks(restoreOnboardAutoVitalsRunnable)
            clearVitalsTimers()
            clearPendingUnsolicitedVitals()
            cancelHistorySyncQueue()
            deferHistorySyncAfterVitals = false
            mainHandler.removeCallbacks(flashBackfillRunnable)
            mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
            mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
            if (wasMeasuringOnDisconnect) {
                val hadSamples = synchronized(hrSessionSamples) { hrSessionSamples.isNotEmpty() } ||
                    synchronized(spo2SessionSamples) { spo2SessionSamples.isNotEmpty() }
                resumeNote = if (hadSamples) {
                    "Saved partial vitals before disconnect"
                } else {
                    "Ring disconnected — measurement cancelled"
                }
            }
            vitalsPhase = VitalsPhase.IDLE
            synchronized(hrSessionSamples) { hrSessionSamples.clear() }
            synchronized(spo2SessionSamples) { spo2SessionSamples.clear() }
            vitalsSessionRecordTs = 0L
            hrOpenSentAtMs = 0L
            spo2OpenSentAtMs = 0L
        }
        val hidActive = ensureHidMonitorStarted()
        val wasConnected = currentState().ringConnected
        if (connected) {
            ringHidInputDeviceId = scanExistingRingInputDeviceId()
        }
        updateState {
            copy(
                ringConnected = connected,
                ringName = deviceName ?: ringName,
                ringAddress = address ?: ringAddress,
                ringStatusText = detail,
                battery = if (connected) battery else null,
                charging = if (connected) charging else false,
                physicalTapCaptureActive = hidActive,
                batteryUnrestricted = queryBatteryUnrestricted(),
                autostartConfigured = store.getAutostartConfigured(),
                companionBound = queryCompanionBound(),
                earbudsConnected = audio.isEarbudsOrHeadsetConnected(),
                earbudsHasMic = audio.hasEarbudsWithMic(),
                measuringHr = if (connected) measuringHr else false,
                measuringSpo2 = if (connected) measuringSpo2 else false,
                vitalsMeasureStatus = if (wasMeasuringOnDisconnect) resumeNote else vitalsMeasureStatus,
                syncingSteps = if (connected) syncingSteps else false,
                syncingSleep = if (connected) syncingSleep else false,
            )
        }
        appendLog("BLE", detail)
        mainHandler.removeCallbacks(offlineDismissRunnable)
        if (connected) {
            connectingGraceActive = false
            startForegroundCompat(forceNotify = true)
            mainHandler.removeCallbacks(notificationWatchdogRunnable)
            mainHandler.postDelayed(notificationWatchdogRunnable, NOTIFICATION_WATCHDOG_MS)
        } else {
            // Remove persistent notification immediately whenever the ring disconnects!
            // Keep brief 8s grace ONLY during cold-start Connecting... before any connection succeeded.
            val isColdConnecting = !wasConnected &&
                (detail.startsWith("Connecting", ignoreCase = true) ||
                    detail.startsWith("Discovering", ignoreCase = true) ||
                    detail.startsWith("Scanning", ignoreCase = true))
            if (isColdConnecting && connectingGraceActive) {
                mainHandler.postDelayed(offlineDismissRunnable, 8_000L)
            } else if (shouldKeepForegroundAlive()) {
                connectingGraceActive = false
                refreshNotification()
            } else {
                connectingGraceActive = false
                stopForegroundNotification()
            }
        }
        if (wasConnected != connected) {
            scheduleHealthSync()
        }
        if (connected) {
            ringAudioRejectedForConn = false
            mainHandler.removeCallbacks(postConnectInitRunnable)
            mainHandler.removeCallbacks(postConnectSyncRunnable)
            mainHandler.removeCallbacks(postConnectManualVitalsRunnable)
            mainHandler.removeCallbacks(restoreOnboardAutoVitalsRunnable)
            mainHandler.postDelayed(postConnectInitRunnable, 800L)
            mainHandler.postDelayed(postConnectSyncRunnable, 1_200L)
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
                mainHandler.post {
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
            }
            is Sr116Protocol.Packet.AudioData -> {
                if (pttSessionActive && packet.opusFrames.isNotEmpty()) {
                    if (!loggedFirstRingOpus) {
                        loggedFirstRingOpus = true
                        appendLog("AUD", "Ring Opus stream active (${packet.opusFrames.size} frames/pkt)")
                    }
                    audio.appendRingOpusFrames(packet.opusFrames)
                } else if (!pttSessionActive && packet.opusFrames.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (now - lastUnexpectedAudioLogAtMs >= 5_000L) {
                        lastUnexpectedAudioLogAtMs = now
                        appendLog("AUD", "Unsolicited ring audio cmd=0x%02X frames=%d while idle".format(packet.command, packet.opusFrames.size))
                    }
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
                        copy(vitalsMeasureStatus = "${prefix}Measuring Heart Rate (~15s)…")
                    }
                    refreshNotification()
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
                    handleHrPassCompleted(reason = "ring_end", ringEnded = true)
                } else {
                    appendLog("HR", "Ring sent 0x0011 HR finished")
                }
            }
            is Sr116Protocol.Packet.HeartRate -> {
                if (isHrPhaseActive()) {
                    hrAckReceived = true
                    hrRxPacketCount += 1
                    hrPassRxPacketCount += 1
                    mainHandler.removeCallbacks(hrAckRetryRunnable)
                }
                if (packet.bpm !in 30..240) {
                    appendLog("HR", "Warm-up HR packet ignored (bpm=${packet.bpm}, rx=$hrRxPacketCount)")
                    if (isHrPhaseActive()) {
                        updateState {
                            copy(vitalsMeasureStatus = "Heart Rate sensor locking pulse… ($hrRxPacketCount)")
                        }
                        refreshNotification()
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (isHrPhaseActive()) {
                    val rawSnapshot = synchronized(hrSessionSamples) {
                        hrSessionSamples.add(packet.bpm)
                        hrSessionSamples.toList()
                    }
                    val settledHr = HealthRepository.computeSettledHr(rawSnapshot) ?: packet.bpm
                    val settledSpo2 = HealthRepository.computeSettledSpo2(synchronized(spo2SessionSamples) { spo2SessionSamples.toList() })
                    if (hrFirstValidMs == 0L) {
                        hrFirstValidMs = now
                        // Settle live PPG for 12s after first valid BPM (or finish immediately when ring sends 0x0011).
                        mainHandler.removeCallbacks(hrPhaseFinalizeRunnable)
                        mainHandler.postDelayed(hrPhaseFinalizeRunnable, HR_SETTLE_MS)
                    }
                    val sessionTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
                    vitalsSessionRecordTs = health.upsertSessionVitals(
                        previousTsMs = vitalsSessionRecordTs,
                        newTsMs = sessionTs,
                        hrAvg = settledHr,
                        hrMin = settledHr,
                        hrMax = settledHr,
                        spo2Avg = settledSpo2,
                        spo2Min = settledSpo2,
                        spo2Max = settledSpo2,
                        manual = vitalsSessionManual,
                    )
                    val suffix = if (settledSpo2 != null) " · O2 $settledSpo2%" else ""
                    updateState {
                        copy(
                            latestHr = health.latestHeartRate(),
                            latestSpo2 = health.latestSpo2(),
                            vitalsMeasureStatus = "HR $settledHr bpm$suffix (settling…)",
                            healthRevision = now,
                        )
                    }
                    refreshNotification()
                    scheduleHealthSync()
                    appendLog("HR", "Live sample ${packet.bpm} bpm (n=${rawSnapshot.size}, settled=$settledHr)")
                } else {
                    handleUnsolicitedHeartRate(now, packet.timestampMs, packet.bpm)
                }
            }
            is Sr116Protocol.Packet.Spo2Ack -> {
                if (packet.opened != false && isSpo2PhaseActive()) {
                    spo2AckReceived = true
                    mainHandler.removeCallbacks(spo2AckRetryRunnable)
                    appendLog("VITALS", "Ring ACKed 0x0017 SpO2 start (${vitalsPhase.name}) — awaiting optical lock")
                    val statusText = if (vitalsPhase == VitalsPhase.SPO2_RETRY) {
                        "Re-locking Blood Oxygen…"
                    } else {
                        "Measuring Blood Oxygen (Heart Rate next)…"
                    }
                    updateState { copy(vitalsMeasureStatus = statusText) }
                    refreshNotification()
                }
            }
            is Sr116Protocol.Packet.Spo2 -> {
                if (isSpo2PhaseActive()) {
                    spo2AckReceived = true
                    spo2RxPacketCount += 1
                    spo2PassRxPacketCount += 1
                    mainHandler.removeCallbacks(spo2AckRetryRunnable)
                }
                if (packet.percent !in 50..100) {
                    appendLog("SPO2", "Warm-up SpO2 packet ignored (percent=${packet.percent}, rx=$spo2RxPacketCount)")
                    if (isSpo2PhaseActive()) {
                        updateState {
                            copy(vitalsMeasureStatus = "Blood Oxygen sensor locking… ($spo2RxPacketCount)")
                        }
                        refreshNotification()
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (isSpo2PhaseActive()) {
                    val snapshot = synchronized(spo2SessionSamples) {
                        spo2SessionSamples.add(packet.percent)
                        spo2SessionSamples.toList()
                    }
                    val settledSpo2 = HealthRepository.computeSettledSpo2(snapshot) ?: packet.percent
                    val settledHr = HealthRepository.computeSettledHr(synchronized(hrSessionSamples) { hrSessionSamples.toList() })
                    if (spo2FirstValidMs == 0L) {
                        spo2FirstValidMs = now
                        // Match LoraFit: lock cleanly within ~4s after valid SpO2 arrives (or immediately on 0x0019).
                        mainHandler.removeCallbacks(spo2PhaseAdvanceRunnable)
                        mainHandler.postDelayed(spo2PhaseAdvanceRunnable, SPO2_SETTLE_MS)
                    }
                    val sessionTs = if (vitalsSessionRecordTs > 0L) vitalsSessionRecordTs else now
                    vitalsSessionRecordTs = health.upsertSessionVitals(
                        previousTsMs = vitalsSessionRecordTs,
                        newTsMs = sessionTs,
                        hrAvg = settledHr,
                        hrMin = settledHr,
                        hrMax = settledHr,
                        spo2Avg = settledSpo2,
                        spo2Min = settledSpo2,
                        spo2Max = settledSpo2,
                        manual = vitalsSessionManual,
                    )
                    val statusMsg = if (vitalsPhase == VitalsPhase.SPO2_RETRY && settledHr != null) {
                        "HR $settledHr bpm · O2 $settledSpo2%"
                    } else {
                        "O2 $settledSpo2% locked · Heart Rate next…"
                    }
                    updateState {
                        copy(
                            latestHr = health.latestHeartRate(),
                            latestSpo2 = health.latestSpo2(),
                            vitalsMeasureStatus = statusMsg,
                            healthRevision = now,
                        )
                    }
                    refreshNotification()
                    scheduleHealthSync()
                    appendLog("SPO2", "Live sample ${packet.percent}% (n=${snapshot.size}, settled=$settledSpo2, phase=${vitalsPhase.name})")
                } else {
                    handleUnsolicitedSpo2(now, packet.timestampMs, packet.percent)
                }
            }
            is Sr116Protocol.Packet.Spo2Finished -> {
                if (isSpo2PhaseActive()) {
                    val elapsedSinceOpen = if (spo2OpenSentAtMs > 0L) System.currentTimeMillis() - spo2OpenSentAtMs else -1L
                    if (elapsedSinceOpen < 2_500L) {
                        appendLog("VITALS", "Ignored early/stale 0x0019 SpO2 end (${elapsedSinceOpen}ms since 0x0017)")
                        return
                    }
                    spo2EndCount += 1
                    val hasValidSpo2 = synchronized(spo2SessionSamples) { spo2SessionSamples.isNotEmpty() }
                    // Match LoraFit: advance immediately on 0x0019 once a valid SpO2 reading arrived; retry at most once if empty.
                    if (!hasValidSpo2 && !spo2EmptyRetryUsed && vitalsPhase == VitalsPhase.SPO2 && ble.isConnected()) {
                        spo2EmptyRetryUsed = true
                        spo2OpenSentAtMs = 0L
                        appendLog("VITALS", "SpO2 0x0019 arrived with 0 samples — retrying 0x0017 once")
                        mainHandler.removeCallbacks(spo2OpenCommandRunnable)
                        mainHandler.postDelayed(spo2OpenCommandRunnable, 500L)
                        return
                    }
                    if (vitalsPhase == VitalsPhase.SPO2) {
                        finishSpo2PhaseAndStartHr(reason = "ring_end")
                    } else {
                        finalizeVitalsMeasurement(reason = "spo2_retry_ring_end")
                    }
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
                if (packet.currentPacket >= packet.totalPackets) {
                    mainHandler.removeCallbacks(stepsSyncTimeoutRunnable)
                    updateState { copy(syncingSteps = false) }
                }
                onHistorySyncPacketProgress(Sr116Protocol.CMD_STEP_HISTORY, packet.currentPacket >= packet.totalPackets)
            }
            is Sr116Protocol.Packet.SleepHistory -> {
                packet.entries.forEach { health.addSleepPoint(it.timestampMs, it.stage) }
                updateState { copy(latestSleep = health.latestSleep(), healthRevision = System.currentTimeMillis()) }
                val done = packet.currentPacket >= packet.totalPackets
                if (done) {
                    mainHandler.removeCallbacks(sleepSyncTimeoutRunnable)
                    updateState { copy(syncingSleep = false) }
                    appendLog("SLEEP", "Synced sleep records (${packet.totalPackets} pkts)")
                    scheduleHealthSync()
                }
                onHistorySyncPacketProgress(Sr116Protocol.CMD_SLEEP_HISTORY, done)
            }
            is Sr116Protocol.Packet.HealthHistory -> {
                val intervalMin = currentState().settings.vitalsIntervalMin
                // Only import standalone ring :59 flash buckets across a TRUE offline gap (>= interval + 5m)
                // so the ring's internal :59 clock NEVER creates a duplicate Auto row 5m before Ringly's scheduled run!
                val allowStandaloneFlash = intervalMin > 0
                val minAutoGapMs = if (intervalMin > 0) {
                    (intervalMin + 5) * 60_000L
                } else {
                    Long.MAX_VALUE
                }
                var backfilled = false
                packet.entries.sortedBy { it.timestampMs }.forEach {
                    if (health.ingestFlashHealthEntry(
                            timestampMs = it.timestampMs,
                            heartRate = it.heartRate,
                            spo2 = it.spo2,
                            minAutoGapMs = minAutoGapMs,
                            allowStandaloneFlash = allowStandaloneFlash,
                        )
                    ) {
                        backfilled = true
                    }
                }
                val latestHrNow = health.latestHeartRate()
                val latestSpo2Now = health.latestSpo2()
                updateState {
                    val upgradedStatus = if (backfilled && (vitalsMeasureStatus.contains("HR no lock") || vitalsMeasureStatus.contains("SpO2 no lock"))) {
                        val hrStr = latestHrNow?.let { "HR ${it.bpm} bpm" } ?: "HR --"
                        val oxStr = latestSpo2Now?.let { "O2 ${it.percent}%" } ?: "O2 --"
                        "Saved · $hrStr · $oxStr"
                    } else {
                        vitalsMeasureStatus
                    }
                    copy(
                        latestHr = latestHrNow,
                        latestSpo2 = latestSpo2Now,
                        vitalsMeasureStatus = upgradedStatus,
                        healthRevision = System.currentTimeMillis(),
                    )
                }
                val done = packet.currentPacket >= packet.totalPackets
                if (done) {
                    appendLog("HEALTH", "Synced periodic vitals (${packet.totalPackets} pkts, backfilled=$backfilled)")
                    refreshNotification()
                    scheduleHealthSync()
                    maybeRunDailyHealthConnectExport()
                }
                onHistorySyncPacketProgress(Sr116Protocol.CMD_HEALTH_HISTORY, done)
            }
            is Sr116Protocol.Packet.ShortVideoControl -> {
                if (!packet.enabled && ble.isConnected()) {
                    lastHidToggleAtMs = System.currentTimeMillis()
                    ble.enqueueCommand(Sr116Protocol.cmdSetShortVideoControl(true), silent = true)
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
                onHistorySyncPacketProgress(packet.command, finished = true)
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

    private fun handleUnsolicitedHeartRate(now: Long, packetTsMs: Long, bpm: Int) {
        val action = classifyPostSessionVital(
            nowMs = now,
            lastFinishedAtMs = lastFinishedVitalsAtMs,
            lastSessionTsMs = lastFinishedVitalsSessionTs,
            alreadyHasMetric = lastFinishedVitalsHasHr,
        )
        when (action) {
            PostSessionVitalAction.IGNORE_TRAILING_ECHO -> {
                appendLog("HR", "Ignored trailing post-session HR echo ($bpm bpm)")
                return
            }
            PostSessionVitalAction.BACKFILL_SESSION -> {
                health.addHeartRate(lastFinishedVitalsSessionTs, bpm, manual = lastFinishedVitalsManual)
                lastFinishedVitalsHasHr = true
                val latestSpo2 = health.latestSpo2()
                updateState {
                    copy(
                        latestHr = health.latestHeartRate(),
                        vitalsMeasureStatus = "Saved · HR $bpm bpm · O2 ${latestSpo2?.percent ?: "--"}%",
                        healthRevision = now,
                    )
                }
                appendLog("HR", "Merged late HR $bpm bpm into finished session")
                refreshNotification()
                scheduleHealthSync()
                return
            }
            PostSessionVitalAction.UNSOLICITED -> Unit
        }

        val accurateTs = if (packetTsMs > 0L && abs(now - packetTsMs) <= 3 * 60_000L) packetTsMs else now
        val pairToExisting = pendingUnsolicitedTsMs > 0L &&
            (now - pendingUnsolicitedReceivedAtMs) <= UNSOLICITED_PAIR_WINDOW_MS &&
            pendingUnsolicitedHr == null &&
            pendingUnsolicitedSpo2 != null
        val targetTs = if (pairToExisting) pendingUnsolicitedTsMs else accurateTs
        health.addHeartRate(targetTs, bpm)
        if (pairToExisting) {
            pendingUnsolicitedHr = bpm
            clearPendingUnsolicitedVitals()
            store.setLastVitalsMeasureAtMs(now)
            rescheduleAutoVitalsMeasure(anchorMs = now)
        } else {
            pendingUnsolicitedTsMs = targetTs
            pendingUnsolicitedReceivedAtMs = now
            pendingUnsolicitedHr = bpm
            pendingUnsolicitedSpo2 = null
            mainHandler.removeCallbacks(unsolicitedVitalsCompleteRunnable)
            mainHandler.postDelayed(unsolicitedVitalsCompleteRunnable, UNSOLICITED_COMPANION_WAIT_MS)
        }
        updateState { copy(latestHr = health.latestHeartRate(), healthRevision = now) }
        appendLog("HR", "$bpm bpm (onboard, paired=$pairToExisting)")
        refreshNotification()
        scheduleHealthSync()
    }

    private fun handleUnsolicitedSpo2(now: Long, packetTsMs: Long, percent: Int) {
        val action = classifyPostSessionVital(
            nowMs = now,
            lastFinishedAtMs = lastFinishedVitalsAtMs,
            lastSessionTsMs = lastFinishedVitalsSessionTs,
            alreadyHasMetric = lastFinishedVitalsHasSpo2,
        )
        when (action) {
            PostSessionVitalAction.IGNORE_TRAILING_ECHO -> {
                appendLog("SPO2", "Ignored trailing post-session SpO2 echo ($percent%)")
                return
            }
            PostSessionVitalAction.BACKFILL_SESSION -> {
                health.addSpo2(lastFinishedVitalsSessionTs, percent, manual = lastFinishedVitalsManual)
                lastFinishedVitalsHasSpo2 = true
                val latestHr = health.latestHeartRate()
                updateState {
                    copy(
                        latestSpo2 = health.latestSpo2(),
                        vitalsMeasureStatus = "Saved · HR ${latestHr?.bpm ?: "--"} bpm · O2 $percent%",
                        healthRevision = now,
                    )
                }
                appendLog("SPO2", "Merged late SpO2 $percent% into finished session")
                refreshNotification()
                scheduleHealthSync()
                return
            }
            PostSessionVitalAction.UNSOLICITED -> Unit
        }

        val accurateTs = if (packetTsMs > 0L && abs(now - packetTsMs) <= 3 * 60_000L) packetTsMs else now
        val pairToExisting = pendingUnsolicitedTsMs > 0L &&
            (now - pendingUnsolicitedReceivedAtMs) <= UNSOLICITED_PAIR_WINDOW_MS &&
            pendingUnsolicitedSpo2 == null &&
            pendingUnsolicitedHr != null
        val targetTs = if (pairToExisting) pendingUnsolicitedTsMs else accurateTs
        health.addSpo2(targetTs, percent)
        if (pairToExisting) {
            pendingUnsolicitedSpo2 = percent
            clearPendingUnsolicitedVitals()
            store.setLastVitalsMeasureAtMs(now)
            rescheduleAutoVitalsMeasure(anchorMs = now)
        } else {
            pendingUnsolicitedTsMs = targetTs
            pendingUnsolicitedReceivedAtMs = now
            pendingUnsolicitedHr = null
            pendingUnsolicitedSpo2 = percent
            mainHandler.removeCallbacks(unsolicitedVitalsCompleteRunnable)
            mainHandler.postDelayed(unsolicitedVitalsCompleteRunnable, UNSOLICITED_COMPANION_WAIT_MS)
        }
        updateState { copy(latestSpo2 = health.latestSpo2(), healthRevision = now) }
        appendLog("SPO2", "$percent% (onboard, paired=$pairToExisting)")
        refreshNotification()
        scheduleHealthSync()
    }

    // --- PaseoRelayBridge.Listener (Simultaneous Multi-Host) ---

    override fun onRelayState(
        hostId: String,
        state: String,
        detail: String,
        serverHostname: String,
        serverId: String,
    ) {
        updateHostRuntimeState(hostId) {
            copy(
                relayState = state,
                relayDetail = detail,
                serverHostname = serverHostname.ifBlank { this.serverHostname },
                serverId = serverId.ifBlank { this.serverId },
            )
        }
        if (state == "connected") {
            val cleanHost = serverHostname.trim()
            if (cleanHost.isNotEmpty()) {
                val cur = currentState().settings
                val existing = cur.hostById(hostId)
                if (existing != null && (existing.name != cleanHost || existing.discoveredHostname != cleanHost)) {
                    val updated = cur.withHostUpdated(hostId) { h ->
                        h.copy(
                            name = cleanHost,
                            discoveredHostname = cleanHost,
                        )
                    }
                    store.save(updated)
                    updateState {
                        copy(
                            settings = updated,
                            lastGestureText = formatGestureSummary(updated),
                        ).withProjectedActiveHost()
                    }
                    appendLog("HOST", "Synced Paseo host name $hostId -> $cleanHost")
                }
            }
            // Ringly is ALWAYS the authoritative source of truth at the moment of connecting.
            pushSettingsToPaseo(currentState().settings, hostId, force = true)
            pushHealthToRingly(targetHostId = hostId)
        }
        refreshNotification()
    }

    override fun onPaseoModels(
        hostId: String,
        defaultProvider: String,
        models: List<PaseoModelOption>,
        providerModes: Map<String, List<PermissionModeOption>>,
        accounts: List<PaseoAccountOption>,
        projects: List<PaseoProjectOption>,
        hasServerStt: Boolean,
        hasServerTts: Boolean,
    ) {
        updateHostRuntimeState(hostId) {
            copy(
                defaultProvider = defaultProvider.ifBlank { this.defaultProvider },
                models = if (models.isNotEmpty()) models else this.models,
                providerModes = if (providerModes.isNotEmpty()) providerModes else this.providerModes,
                accounts = if (accounts.isNotEmpty()) accounts else this.accounts,
                projects = if (projects.isNotEmpty()) projects else this.projects,
                hasServerStt = hasServerStt,
                hasServerTts = hasServerTts,
            )
        }
        appendLog(
            "RELAY",
            "[$hostId] Loaded ${models.size} Paseo models, ${accounts.size} accounts, ${projects.size} projects (serverStt=$hasServerStt, serverTts=$hasServerTts)",
        )
    }

    override fun onPttStarted(hostId: String, turnId: String, transcript: String, status: String, error: String) {
        val hostName = currentState().settings.hostById(hostId)?.name
            ?: currentState().settings.activeHostOrNull()?.name
            ?: "Paseo"
        when (status) {
            "pending" -> {
                lastCapturedPcmForSttFallback = null
                updateState { copy(pttStatusText = "Heard: \"$transcript\" — asking $hostName…") }
                appendLog("STT", "[$hostName] \"$transcript\"")
            }
            "empty_speech" -> {
                lastCapturedPcmForSttFallback = null
                audio.playToneError()
                updateState { copy(pttStatusText = "Didn't catch speech — try holding longer") }
            }
            else -> {
                val pcmFallback = lastCapturedPcmForSttFallback
                val sttUnavailable = error.contains("speech", ignoreCase = true) ||
                    error.contains("stt", ignoreCase = true) ||
                    error.contains("transcrib", ignoreCase = true) ||
                    error.contains("sherpa", ignoreCase = true) ||
                    error.contains("onnx", ignoreCase = true) ||
                    error.contains("model", ignoreCase = true) ||
                    error.contains("module", ignoreCase = true) ||
                    error.contains("openai", ignoreCase = true) ||
                    error.contains("unavailable", ignoreCase = true) ||
                    error.contains("missing", ignoreCase = true)
                if (pcmFallback != null && sttUnavailable) {
                    updateHostRuntimeState(hostId) { copy(hasServerStt = false) }
                    appendLog("STT", "$hostName has no server STT ($error) — falling back to on-device Neural STT")
                    transcribeLocallyAndSendToPaseo(pcmFallback, lastCapturedSourceForSttFallback)
                } else {
                    lastCapturedPcmForSttFallback = null
                    audio.playToneError()
                    updateState { copy(pttStatusText = "$hostName error: $error") }
                    appendLog("ERR", "[$hostName] PTT start failed: $error")
                }
            }
        }
    }

    override fun onPttCompleted(
        hostId: String,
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
        val cfg = currentState().settings
        val targetHost = cfg.hostById(hostId) ?: cfg.activeHostOrNull()
        val targetName = targetHost?.name ?: "Paseo"
        lastCapturedPcmForSttFallback = null

        updateState {
            copy(
                pttStatusText = when (status) {
                    "ok" -> "Reply ready"
                    "empty_speech" -> "Empty speech"
                    else -> "Error: ${error ?: status}"
                },
            )
        }
        appendLog("REPLY", "[$targetName] " + if (status == "ok") "[$detectedLanguage] ${replyText.take(120)}" else "$status: $error")

        if (status == "ok") {
            val lang = if (cfg.voiceLanguage == "it" || cfg.voiceLanguage == "en") cfg.voiceLanguage else detectedLanguage
            deliverSpokenReply(
                platformLabel = targetName,
                replyText = spokenText.ifBlank { replyText },
                language = lang,
                policy = cfg.outputPolicy,
                serverAudioBase64 = if (targetHost != null && !targetHost.isLoopbackEndpoint() && targetHost.paseoTtsMode == TtsEngineMode.PASEO_SERVER) audioBase64 else "",
                serverMimeType = mimeType,
            )
        } else {
            audio.playToneError()
        }
        refreshNotification()
    }

    override fun onHealthSynced(hostId: String, json: String) {
        appendLog("SYNC", "[$hostId] ${json.take(100)}")
    }

    override fun onRemoteSettingsSynced(hostId: String, settingsJson: String, source: String) {
        if (source == "android") return
        mainHandler.post {
            runCatching {
                val o = JSONObject(settingsJson)
                val remoteTs = o.optLong("updatedAt", 0L)
                val cur = currentState().settings

                val parsedMic = o.optJSONArray("micInputOrder")?.let { arr ->
                    (0 until arr.length()).mapNotNull { MicSourceId.fromId(arr.optString(it)) }
                }?.takeIf { it.isNotEmpty() }?.let { MicSourceId.normalize(it) } ?: cur.micInputOrder

                val outPol = SpeakPolicy.fromId(
                    o.optString("outputPolicy", o.optString("paseoSpeakPolicy", cur.outputPolicy.id)),
                )

                val next = cur.withHostUpdated(hostId) { h ->
                    h.copy(
                        paseoModel = o.optString("paseoModel", h.paseoModel).ifBlank { h.paseoModel },
                        paseoAccountId = o.optString("paseoAccountId", h.paseoAccountId).ifBlank { "auto" },
                        paseoProjectPath = o.optString("paseoProjectPath", h.paseoProjectPath).ifBlank { "/" },
                        paseoAutoArchiveMin = o.optInt("paseoAutoArchiveMin", h.paseoAutoArchiveMin),
                        paseoAutoArchiveAction = o.optString("paseoAutoArchiveAction", h.paseoAutoArchiveAction)
                            .let { if (it == "delete") "delete" else "archive" },
                        paseoThinkingLevel = o.optString("paseoThinkingLevel", h.paseoThinkingLevel).ifBlank { "auto" },
                        paseoPermissionMode = o.optString("paseoPermissionMode", h.paseoPermissionMode).ifBlank { "full_access" },
                        paseoTtsMode = TtsEngineMode.fromId(o.optString("paseoTtsMode", h.paseoTtsMode.id)),
                    )
                }.copy(
                    voiceLanguage = o.optString("voiceLanguage", cur.voiceLanguage).ifBlank { "auto" },
                    micInputOrder = parsedMic,
                    outputPolicy = outPol,
                    holdVoiceEnabled = o.optBoolean("holdVoiceEnabled", cur.holdVoiceEnabled),
                    holdStartAction = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("holdStartAction", cur.holdStartAction.id), cur.holdStartAction),
                        cur.holdStartAction,
                    ),
                    holdEndAction = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("holdEndAction", cur.holdEndAction.id), cur.holdEndAction),
                        cur.holdEndAction,
                    ),
                    tap1Action = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("tap1Action", cur.tap1Action.id), cur.tap1Action),
                        cur.tap1Action,
                    ),
                    tap2Action = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("tap2Action", cur.tap2Action.id), cur.tap2Action),
                        cur.tap2Action,
                    ),
                    tap3Action = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("tap3Action", cur.tap3Action.id), cur.tap3Action),
                        cur.tap3Action,
                    ),
                    tap4Action = GestureAction.sanitizeTapAction(
                        GestureAction.fromId(o.optString("tap4Action", cur.tap4Action.id), cur.tap4Action),
                        cur.tap4Action,
                    ),
                    taskerBroadcastsEnabled = o.optBoolean("taskerBroadcastsEnabled", cur.taskerBroadcastsEnabled),
                    vitalsIntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    hrIntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    spo2IntervalMin = o.optInt("vitalsIntervalMin", o.optInt("hrIntervalMin", cur.vitalsIntervalMin)),
                    stepsSyncIntervalMin = o.optInt("stepsSyncIntervalMin", cur.stepsSyncIntervalMin),
                    autoHealthExportDaily = o.optBoolean("autoHealthExportDaily", cur.autoHealthExportDaily),
                    syncedUpdatedAt = maxOf(remoteTs, cur.syncedUpdatedAt),
                )
                updateSettings(next, reconnectRelay = false, syncToPaseo = false, reconnectHostIds = emptySet())
                // Propagate shared ring/audio setting changes to all other connected Paseo hosts.
                pushSettingsToAllConnectedHosts(next, excludeHostIds = setOf(hostId), force = false)
                appendLog("SYNC", "[$hostId] Applied live 2-way settings from Paseo ($source)")
            }.onFailure { err ->
                Log.w(TAG, "Failed applying remote settings ($hostId): ${err.message}")
            }
        }
    }

    override fun onRingCommand(hostId: String, command: String) {
        appendLog("CMD", "[$hostId] Remote Paseo command: $command")
        mainHandler.post {
            when (command) {
                "sync_health" -> syncAllHealthHistory()
                "find_ring" -> startFindRing()
                "stop_find_ring" -> stopFindRing()
                "measure_vitals", "measure_hr", "measure_spo2" -> startVitalsMeasurement(manual = true)
                "reconnect_ring" -> connectRing()
                "disconnect_ring" -> disconnectRing()
                "export_health_connect" -> exportHealthConnect(manual = true)
                "switch_paseo_host" -> switchToNextPaseoHost(announce = true)
            }
        }
    }

    override fun onBridgeLog(hostId: String, level: String, message: String) {
        appendLog("RELAY:$hostId", message)
    }

    // --- Internals ---

    private fun scheduleHealthSync() {
        healthSyncDirty = true
        mainHandler.removeCallbacks(syncDebounceRunnable)
        mainHandler.postDelayed(syncDebounceRunnable, 350L)
    }

    private fun pushHealthToRingly(targetHostId: String? = null) {
        val st = currentState()
        val targetIds = if (targetHostId != null) {
            if (relay.isConnected(targetHostId)) listOf(targetHostId) else emptyList()
        } else {
            relay.connectedHostIds()
        }
        if (targetIds.isEmpty()) return
        val topMic = if (st.settings.micInputOrder.firstOrNull() == MicSourceId.RING) "ring_mic" else "phone_mic"
        val activeHost = st.settings.activeHostOrNull()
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
            batteryUnrestricted = st.batteryUnrestricted,
            autostartConfigured = st.autostartConfigured,
            companionBound = st.companionBound,
            activeHostName = activeHost?.name.orEmpty(),
            hostCount = st.settings.paseoHosts.size,
            measuringHr = st.measuringHr,
            measuringSpo2 = st.measuringSpo2,
            vitalsStatusText = st.vitalsMeasureStatus,
            nextVitalsAutoAt = st.nextVitalsAutoAtMs,
            syncingSteps = st.syncingSteps,
            syncingSleep = st.syncingSleep,
        )
        for (hid in targetIds) {
            relay.syncHealth(hid, payload)
        }
    }

    private fun emitTaskerBroadcast(action: String, extras: Map<String, String>) {
        val i = Intent(action)
        extras.forEach { (k, v) -> i.putExtra(k, v) }
        sendBroadcast(i)
    }

    private fun formatGestureSummary(cfg: PlatformSettings): String =
        "Host: ${cfg.activeHostOrNull()?.name ?: "None"} · 1x: ${shortAction(cfg.tap1Action)} · 2x: ${shortAction(cfg.tap2Action)}"

    private fun shortAction(a: GestureAction): String = when (a) {
        GestureAction.SWITCH_PASEO_HOST -> "Switch Host"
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

    private fun postReplyNotification(title: String, body: String, openUrl: String = "") {
        val targetIntent = if (openUrl.startsWith("https://")) {
            Intent(Intent.ACTION_VIEW, Uri.parse(openUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(this, MainActivity::class.java)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            targetIntent,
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

    private fun postVitalsResultNotification(summary: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ringly · Vitals Ready")
            .setContentText(summary)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(VITALS_RESULT_NOTIFICATION_ID, notif) }
    }

    private fun buildNotification(): Notification {
        val st = currentState()
        val activeHost = st.settings.activeHostOrNull()
        val ringPart = if (st.ringConnected) {
            "${st.ringName ?: "SR116"} ${st.battery?.let { "$it%" } ?: ""}".trim()
        } else {
            "Connecting…"
        }
        val relayPart = when {
            activeHost == null -> "No host"
            st.relayState == "connected" -> "${activeHost.name} online"
            else -> "${activeHost.name} offline"
        }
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
        val restoreIntent = PendingIntent.getBroadcast(
            this,
            4103,
            Intent(ACTION_NOTIFICATION_DISMISSED).setPackage(packageName),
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
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .setDeleteIntent(restoreIntent)
            .build()
    }

    private fun isPersistentNotificationShowing(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return runCatching { nm.activeNotifications.any { it.id == NOTIFICATION_ID } }.getOrDefault(false)
    }

    private fun scheduleExactOrInexactAlarm(triggerAtMs: Long, pi: PendingIntent) {
        runCatching {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }.onFailure {
            runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) }
        }
    }

    private fun scheduleServiceRecoveryAlarm(delayMs: Long) {
        val pi = PendingIntent.getBroadcast(
            this,
            4105,
            Intent(this, RingReconnectReceiver::class.java).setAction(ACTION_ENSURE_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        scheduleExactOrInexactAlarm(System.currentTimeMillis() + delayMs, pi)
    }

    private fun startForegroundCompat(requireMicType: Boolean = false, forceNotify: Boolean = false) {
        val notif = buildNotification()
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                // Only request MICROPHONE FGS type during active PTT; CONNECTED_DEVICE stays valid in background on Android 14/15.
                val fgsType = if (requireMicType) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                try {
                    startForeground(NOTIFICATION_ID, notif, fgsType)
                } catch (sec: SecurityException) {
                    if (requireMicType) Log.w(TAG, "Mic FGS restricted in background: ${sec.message}")
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                }
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            if (forceNotify) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                runCatching { nm.notify(NOTIFICATION_ID, notif) }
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
        if (!shouldKeepForegroundAlive()) {
            if (connectingGraceActive && isForegroundActive) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                runCatching { nm.notify(NOTIFICATION_ID, buildNotification()) }
            } else if (isForegroundActive) {
                stopForegroundNotification()
            }
            return
        }
        if (!isForegroundActive) {
            startForegroundCompat(requireMicType = pttSessionActive)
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
        private const val VITALS_RESULT_NOTIFICATION_ID = 4106
        private const val NOTIFICATION_WATCHDOG_MS = 3_000L
        private const val PTT_MAX_HOLD_MS = 60_000L
        private const val SPO2_SETTLE_MS = 4_000L
        private const val SPO2_PHASE_CAP_MS = 50_000L
        private const val SPO2_RETRY_CAP_MS = 40_000L
        private const val HR_SETTLE_MS = 12_000L
        private const val HR_PHASE_CAP_MS = 32_000L
        private const val SENSOR_SWITCH_COOLDOWN_MS = 2_000L
        private const val POST_SESSION_TRAILING_WINDOW_MS = 30_000L
        private const val UNSOLICITED_PAIR_WINDOW_MS = 15_000L
        private const val UNSOLICITED_COMPANION_WAIT_MS = 10_000L
        private const val HISTORY_STEP_TIMEOUT_MS = 3_500L
        private const val PENDING_MANUAL_VITALS_TTL_MS = 30_000L
        private const val ACTION_NOTIFICATION_DISMISSED = "com.ringly.action.NOTIFICATION_DISMISSED"

        const val ACTION_CONFIGURE_RELAY = "com.ringly.action.CONFIGURE_RELAY"
        const val ACTION_SET_PASEO_CONFIG = "com.ringly.action.SET_PASEO_CONFIG"
        const val ACTION_SWITCH_HOST = "com.ringly.action.SWITCH_HOST"
        const val ACTION_SET_GESTURE = "com.ringly.action.SET_GESTURE"
        const val ACTION_CONNECT_RING = "com.ringly.action.CONNECT_RING"
        const val ACTION_DISCONNECT_RING = "com.ringly.action.DISCONNECT_RING"
        const val ACTION_PTT_DOWN = "com.ringly.action.PTT_DOWN"
        const val ACTION_PTT_UP = "com.ringly.action.PTT_UP"
        const val ACTION_TEST_TEXT_PTT = "com.ringly.action.TEST_TEXT_PTT"
        const val ACTION_TEST_AUDIO_PTT = "com.ringly.action.TEST_AUDIO_PTT"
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
        const val EXTRA_AUDIO_PATH = "audio_path"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_MODEL = "model"
        const val EXTRA_THINKING = "thinking"
        const val EXTRA_PERMISSION_MODE = "permission_mode"
        const val EXTRA_SPEAK_POLICY = "speak_policy"
        const val EXTRA_TTS_MODE = "tts_mode"
        const val EXTRA_LANGUAGE = "language"
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_GESTURE_ACTION = "gesture_action"
        const val EXTRA_TAP_COUNT = "tap_count"
        const val EXTRA_STARTED_AS_FGS = "started_as_fgs"

        /** Only drop GATT on HID InputDevice removal when screen is ON (user BT Settings disconnect) or GATT actually dropped. */
        fun shouldDropGattOnInputRemoval(
            screenInteractive: Boolean,
            gattReallyConnected: Boolean,
            msSinceHidToggle: Long,
        ): Boolean {
            if (msSinceHidToggle < 2_000L) return false
            return !gattReallyConnected || screenInteractive
        }

        /** Configures SR116 0x001E onboard PPG strictly from user cadence (disabled in manual-only mode). */
        fun resolveRingOnboardAutoConfig(vitalsIntervalMin: Int): Pair<Boolean, Int> =
            if (vitalsIntervalMin <= 0) false to 30 else true to vitalsIntervalMin.coerceIn(15, 240)

        fun resolveRingOnboardAutoIntervalMin(vitalsIntervalMin: Int): Int =
            if (vitalsIntervalMin <= 0) 0 else vitalsIntervalMin.coerceIn(15, 240)

        /**
         * Computes the next scheduled auto-vitals epoch ms without firing immediately on app open when
         * a previous anchor is already stale/expired. Returns 0L when auto-measuring is disabled.
         */
        fun computeNextAutoVitalsAtMs(nowMs: Long, intervalMin: Int, anchorMs: Long): Long {
            if (intervalMin <= 0) return 0L
            val intervalMs = intervalMin * 60_000L
            val rawNext = if (anchorMs > 0L) anchorMs + intervalMs else nowMs + intervalMs
            return if (rawNext <= nowMs + 15_000L) nowMs + intervalMs else rawNext
        }

        /** Only a fresh explicit user-triggered manual request may auto-start once BLE finishes connecting. */
        fun shouldStartPendingManualVitalsOnConnect(requestedAtMs: Long, nowMs: Long): Boolean =
            requestedAtMs > 0L && nowMs >= requestedAtMs && (nowMs - requestedAtMs) <= PENDING_MANUAL_VITALS_TTL_MS

        /** Classifies an idle-state vital packet arriving shortly after a finished live session. */
        fun classifyPostSessionVital(
            nowMs: Long,
            lastFinishedAtMs: Long,
            lastSessionTsMs: Long,
            alreadyHasMetric: Boolean,
        ): PostSessionVitalAction {
            if (lastFinishedAtMs <= 0L || nowMs < lastFinishedAtMs || (nowMs - lastFinishedAtMs) > POST_SESSION_TRAILING_WINDOW_MS) {
                return PostSessionVitalAction.UNSOLICITED
            }
            return if (!alreadyHasMetric && lastSessionTsMs > 0L) {
                PostSessionVitalAction.BACKFILL_SESSION
            } else {
                PostSessionVitalAction.IGNORE_TRAILING_ECHO
            }
        }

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
        const val ACTION_TASKER_VOICE_INPUT = "com.ringly.VOICE_INPUT"
        const val ACTION_TASKER_HOST_SWITCHED = "com.ringly.HOST_SWITCHED"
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
