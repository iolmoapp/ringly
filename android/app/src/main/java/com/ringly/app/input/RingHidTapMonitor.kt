package com.ringly.app.input

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.hardware.input.InputManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import com.ringly.app.BuildConfig
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Captures physical SR116 BLE HID clicks (0x3B touch swipes & Consumer Control keys) via Shizuku
 * `shell` (uid 2000) without AccessibilityService (Play Protect clean):
 *  - Primary transport: native `libevgrab_bin.so` using Linux `EVIOCGRAB(1)` on SR116 `/dev/input/event*`
 *    devices — delivers exact swipe vectors & keys while suppressing built-in Short Video Controls
 *    (zero scrolling, likes, or volume-up creep even when unlocked).
 *  - Fallback inside Shizuku UserService: uid-2000 `logcat` (`MIUIInput`/`MiuiInputKeyEventLog`)
 *    if `libevgrab_bin.so` cannot run on the device ABI.
 *  - Strictly requires live Shizuku: when Shizuku stops or is not running, [isActive] returns false
 *    immediately so the UI `Logs` pill turns grey.
 */
class RingHidTapMonitor(
    private val context: Context,
    private val onTapSequence: (tapCount: Int, keyCode: Int, source: String) -> Unit,
    private val onRawRingKeyDown: (keyCode: Int) -> Unit = {},
    private val onCaptureStateChanged: (active: Boolean, mode: String) -> Unit = { _, _ -> },
) {
    data class ParsedHidEvent(
        val deviceId: Int,
        val keyCode: Int,
        val eventTimeMs: Long,
        val isMotion: Boolean = false,
        val isUp: Boolean = false,
        val downTimeMs: Long = 0L,
    )

    sealed class ParsedEvgrabEvent {
        data object Ready : ParsedEvgrabEvent()
        data object Fallback : ParsedEvgrabEvent()
        data class Attached(val devPath: String, val devName: String) : ParsedEvgrabEvent()
        data class Detached(val devPath: String) : ParsedEvgrabEvent()
        data class GrabFailed(val devPath: String, val errno: Int) : ParsedEvgrabEvent()
        data class Motion(
            val dx: Int,
            val dy: Int,
            val durationMs: Long,
            val moves: Int,
            val eventTimeMs: Long,
        ) : ParsedEvgrabEvent()
        data class Key(
            val linuxKeyCode: Int,
            val androidKeyCode: Int,
            val eventTimeMs: Long,
        ) : ParsedEvgrabEvent()
    }

    private val appCtx = context.applicationContext
    private val inputManager = appCtx.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val ringDeviceCache = ConcurrentHashMap<Int, Boolean>()

    @Volatile private var expectedRingName: String = "SR116"

    // Shizuku uid-2000 persistent grab/log relay state
    @Volatile private var shizukuBinding = false
    @Volatile private var shizukuStreamActive = false
    @Volatile private var evgrabActive = false
    @Volatile private var shizukuService: IShizukuGrantService? = null
    @Volatile private var shizukuListenersRegistered = false
    private var shizukuServiceArgs: Shizuku.UserServiceArgs? = null

    private var lastEventTimeMs = -1L
    private var lastEventWallMs = 0L
    private var lastUpTimeMs = -1L

    private var pendingTapCount = 0
    private var pendingClassifiedTap = 0
    private var pendingKeyCode = 0
    private var pendingSource = "ring_hid"

    // Foreground motion gesture tracking (backup if ring HID is ungrabbed while Ringly is open)
    private var fgMotionActive = false
    private var fgStartX = 0f
    private var fgStartY = 0f
    private var fgDownTimeMs = 0L
    private var fgMoveCount = 0

    private val flushTapRunnable = Runnable {
        val count = if (pendingTapCount >= 2) {
            pendingTapCount.coerceIn(1, 4)
        } else if (pendingClassifiedTap in 1..4) {
            pendingClassifiedTap
        } else {
            pendingTapCount.coerceIn(1, 4)
        }
        val kc = pendingKeyCode
        val src = pendingSource
        pendingTapCount = 0
        pendingClassifiedTap = 0
        pendingKeyCode = 0
        if (count > 0) {
            onTapSequence(count, kc, src)
        }
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            ringDeviceCache.remove(deviceId)
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            ringDeviceCache.remove(deviceId)
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            ringDeviceCache.remove(deviceId)
        }
    }

    private val shizukuLogCallback = object : IHidLogCallback.Stub() {
        override fun onHidLogLine(line: String?) {
            if (!running.get() || line.isNullOrEmpty()) return
            if (line.startsWith("EVGRAB_")) {
                processEvgrabLine(line)
            } else {
                processRawLogLine(line)
            }
        }
    }

    private val shizukuConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            shizukuBinding = false
            if (!running.get() || binder == null || !binder.pingBinder() || !ShizukuPermissionHelper.isShizukuReady()) {
                unbindShizukuLogService()
                notifyCaptureState(false, "shizuku_unavailable")
                return
            }
            val svc = IShizukuGrantService.Stub.asInterface(binder)
            shizukuService = svc
            val evgrabPath = resolveEvgrabBinaryPath()
            val started = runCatching {
                if (evgrabPath != null) {
                    svc.startEvdevGrabStream(evgrabPath, shizukuLogCallback)
                } else {
                    svc.startHidLogStream(shizukuLogCallback)
                }
            }.getOrElse {
                runCatching { svc.startHidLogStream(shizukuLogCallback) }.getOrDefault(false)
            }
            if (started) {
                shizukuStreamActive = true
                evgrabActive = evgrabPath != null
                val mode = if (evgrabActive) "shizuku_evgrab" else "shizuku_shell"
                Log.i(TAG, "Shizuku uid-2000 HID stream active ($mode)")
                notifyCaptureState(true, mode)
            } else {
                Log.w(TAG, "Shizuku startEvdevGrabStream/startHidLogStream returned false")
                unbindShizukuLogService()
                notifyCaptureState(false, "shizuku_start_failed")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val wasActive = shizukuStreamActive
            shizukuBinding = false
            shizukuStreamActive = false
            evgrabActive = false
            shizukuService = null
            if (wasActive) {
                Log.w(TAG, "Shizuku HID service disconnected")
                notifyCaptureState(false, "shizuku_disconnected")
            }
            if (running.get() && ShizukuPermissionHelper.isShizukuReady()) {
                mainHandler.postDelayed({ tryAttachShizukuIfReady() }, 2_500L)
            }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (ShizukuPermissionHelper.isShizukuReady()) {
            tryAttachShizukuIfReady()
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        val wasActive = shizukuStreamActive || shizukuBinding
        shizukuStreamActive = false
        evgrabActive = false
        shizukuBinding = false
        shizukuService = null
        if (wasActive) {
            Log.w(TAG, "Shizuku binder died — tap capture inactive")
        }
        notifyCaptureState(false, "shizuku_dead")
    }

    fun isShizukuStreamActive(): Boolean = shizukuStreamActive && ShizukuPermissionHelper.isShizukuReady()

    fun isEvgrabActive(): Boolean = isShizukuStreamActive() && evgrabActive

    fun isActive(): Boolean = running.get() && isShizukuStreamActive()

    /** Verifies live Shizuku binder + UserService health and flips state off immediately if Shizuku stopped. */
    fun checkShizukuLiveness(): Boolean {
        val ready = ShizukuPermissionHelper.isShizukuReady()
        val svcAlive = shizukuService?.asBinder()?.pingBinder() == true
        if (!ready || (shizukuStreamActive && !svcAlive)) {
            val wasActive = shizukuStreamActive || shizukuBinding
            shizukuStreamActive = false
            evgrabActive = false
            shizukuBinding = false
            shizukuService = null
            if (wasActive) {
                Log.w(TAG, "Shizuku liveness lost (ready=$ready, svcAlive=$svcAlive)")
                notifyCaptureState(false, "shizuku_stopped")
            }
            return false
        }
        return isActive()
    }

    fun setExpectedRingName(name: String?) {
        if (!name.isNullOrBlank()) {
            expectedRingName = name
            ringDeviceCache.clear()
        }
    }

    fun isRingInputDevice(deviceId: Int): Boolean {
        if (deviceId <= 0) return false
        if (ringDeviceCache[deviceId] == true) return true
        val dev = runCatching { inputManager.getInputDevice(deviceId) }.getOrNull() ?: return false
        val matched = isRingDeviceMatch(dev, expectedRingName)
        if (matched) ringDeviceCache[deviceId] = true
        return matched
    }

    fun start(): Boolean {
        registerShizukuLifecycleListeners()
        if (!ShizukuPermissionHelper.isShizukuReady()) {
            val wasActive = shizukuStreamActive
            shizukuStreamActive = false
            evgrabActive = false
            shizukuBinding = false
            shizukuService = null
            Log.i(TAG, "Shizuku not running or unauthorized; background HID monitor inactive")
            if (wasActive) notifyCaptureState(false, "shizuku_not_running")
            return false
        }
        val alreadyRunning = running.getAndSet(true)
        if (!alreadyRunning) {
            runCatching { inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler) }
            ringDeviceCache.clear()
        }
        tryAttachShizukuIfReady()
        return isActive()
    }

    fun tryAttachShizukuIfReady(): Boolean {
        if (isActive()) return true
        if (!ShizukuPermissionHelper.isShizukuReady()) {
            checkShizukuLiveness()
            return false
        }
        if (!running.get()) {
            running.set(true)
            runCatching { inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler) }
            ringDeviceCache.clear()
            registerShizukuLifecycleListeners()
        }
        if (shizukuBinding) return true
        shizukuBinding = true
        val args = Shizuku.UserServiceArgs(
            ComponentName(appCtx.packageName, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("hid_log")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
        shizukuServiceArgs = args
        return runCatching {
            Shizuku.bindUserService(args, shizukuConn)
            true
        }.getOrElse { err ->
            shizukuBinding = false
            Log.w(TAG, "Failed binding Shizuku HID service: ${err.message}")
            false
        }
    }

    fun stop() {
        running.set(false)
        mainHandler.removeCallbacks(flushTapRunnable)
        runCatching { inputManager.unregisterInputDeviceListener(inputDeviceListener) }
        unregisterShizukuLifecycleListeners()
        unbindShizukuLogService()
        ringDeviceCache.clear()
    }

    fun onAppForegrounded() {
        if (!checkShizukuLiveness()) {
            tryAttachShizukuIfReady()
        }
    }

    private fun resolveEvgrabBinaryPath(): String? {
        val libDir = appCtx.applicationInfo.nativeLibraryDir ?: return null
        val f = File(libDir, EVGRAB_LIB_NAME)
        return if (f.exists() && f.canExecute()) f.absolutePath else null
    }

    private fun registerShizukuLifecycleListeners() {
        if (shizukuListenersRegistered) return
        shizukuListenersRegistered = true
        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(shizukuBinderDeadListener) }
    }

    private fun unregisterShizukuLifecycleListeners() {
        if (!shizukuListenersRegistered) return
        shizukuListenersRegistered = false
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
    }

    private fun unbindShizukuLogService() {
        shizukuStreamActive = false
        evgrabActive = false
        shizukuBinding = false
        val svc = shizukuService
        shizukuService = null
        if (svc != null) {
            runCatching { svc.stopHidLogStream() }
        }
        val args = shizukuServiceArgs
        shizukuServiceArgs = null
        if (args != null) {
            runCatching { Shizuku.unbindUserService(args, shizukuConn, true) }
        }
    }

    private fun notifyCaptureState(active: Boolean, mode: String) {
        mainHandler.post { onCaptureStateChanged(active, mode) }
    }

    /** Captures full MotionEvent swipe vector in foreground if SR116 HID isn't grabbed. */
    fun handleForegroundMotion(event: android.view.MotionEvent): Boolean {
        if (!isRingInputDevice(event.deviceId)) return false
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                fgMotionActive = true
                fgStartX = event.x
                fgStartY = event.y
                fgDownTimeMs = event.eventTime
                fgMoveCount = 0
                handleKeyDown(event.deviceId, 0, event.eventTime, "ring_hid_motion_fg", isMotion = true)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (fgMotionActive) fgMoveCount += 1
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (fgMotionActive) {
                    fgMotionActive = false
                    val dx = event.x - fgStartX
                    val dy = event.y - fgStartY
                    val durMs = (event.eventTime - fgDownTimeMs).coerceAtLeast(0L)
                    val classified = classifyMotionGesture(dx, dy, durMs, fgMoveCount)
                    Log.i(
                        TAG,
                        "FG SR116 motion dx=%.0f dy=%.0f dur=%dms moves=%d -> tap=%d".format(
                            dx, dy, durMs, fgMoveCount, classified,
                        ),
                    )
                    applyMotionClassification(classified, event.eventTime)
                }
            }
        }
        return true
    }

    /** Called either from MainActivity or from the fallback logcat reader on DOWN. */
    fun handleKeyDown(
        deviceId: Int,
        keyCode: Int,
        eventTimeMs: Long,
        source: String,
        isMotion: Boolean = false,
    ) {
        if (!isRingInputDevice(deviceId)) return
        dispatchRingDown(keyCode, eventTimeMs, source, isMotion, notifyRawKey = !evgrabActive)
    }

    private fun dispatchRingDown(
        keyCode: Int,
        eventTimeMs: Long,
        source: String,
        isMotion: Boolean,
        notifyRawKey: Boolean,
    ): Boolean {
        val nowWall = System.currentTimeMillis()
        synchronized(this) {
            val eventDedupeMs = if (isMotion) 25L else 65L
            val wallDedupeMs = if (isMotion) 35L else 75L
            if (eventTimeMs > 0L && lastEventTimeMs > 0L && abs(eventTimeMs - lastEventTimeMs) <= eventDedupeMs) {
                return false
            }
            if (nowWall - lastEventWallMs < wallDedupeMs) {
                return false
            }
            lastEventTimeMs = eventTimeMs
            lastEventWallMs = nowWall
        }

        mainHandler.post {
            if (notifyRawKey) onRawRingKeyDown(keyCode)
            pendingTapCount += 1
            pendingKeyCode = keyCode
            pendingSource = source

            if (!isMotion && pendingTapCount == 1) {
                pendingClassifiedTap = classifyKeyCode(keyCode)
                Log.i(TAG, "SR116 key keyCode=$keyCode -> classified=$pendingClassifiedTap ($source)")
            }

            mainHandler.removeCallbacks(flushTapRunnable)
            if (pendingTapCount >= 4) {
                flushTapRunnable.run()
            } else if (!isMotion && pendingClassifiedTap >= 2) {
                mainHandler.postDelayed(flushTapRunnable, FAST_FLUSH_MS)
            } else {
                mainHandler.postDelayed(flushTapRunnable, MULTI_TAP_WINDOW_MS)
            }
        }
        return true
    }

    private fun processEvgrabLine(line: String) {
        when (val ev = parseEvgrabLine(line)) {
            is ParsedEvgrabEvent.Ready -> {
                evgrabActive = true
                Log.i(TAG, "evgrab daemon ready (EVIOCGRAB active for SR116 Short Video suppression)")
            }
            is ParsedEvgrabEvent.Fallback -> {
                evgrabActive = false
                Log.w(TAG, "evgrab fell back to uid-2000 logcat stream")
                notifyCaptureState(isActive(), "shizuku_shell")
            }
            is ParsedEvgrabEvent.Attached -> {
                Log.i(TAG, "evgrab exclusively grabbed ${ev.devPath} (${ev.devName}) — Short Video Controls blocked")
            }
            is ParsedEvgrabEvent.Detached -> {
                Log.i(TAG, "evgrab released ${ev.devPath}")
            }
            is ParsedEvgrabEvent.GrabFailed -> {
                Log.w(TAG, "evgrab EVIOCGRAB failed on ${ev.devPath} (errno=${ev.errno})")
            }
            is ParsedEvgrabEvent.Motion -> {
                val classified = classifyMotionGesture(
                    dx = ev.dx.toFloat(),
                    dy = ev.dy.toFloat(),
                    durationMs = ev.durationMs,
                    moveCount = ev.moves,
                )
                Log.i(
                    TAG,
                    "EVGRAB SR116 motion dx=${ev.dx} dy=${ev.dy} dur=${ev.durationMs}ms moves=${ev.moves} -> tap=$classified",
                )
                if (dispatchRingDown(0, ev.eventTimeMs, "ring_evgrab_motion", isMotion = true, notifyRawKey = false)) {
                    applyMotionClassification(classified, ev.eventTimeMs)
                }
            }
            is ParsedEvgrabEvent.Key -> {
                Log.i(TAG, "EVGRAB SR116 key linux=${ev.linuxKeyCode} android=${ev.androidKeyCode}")
                // Swallowed at kernel level via EVIOCGRAB so Android never bumps volume — no rollback needed!
                dispatchRingDown(ev.androidKeyCode, ev.eventTimeMs, "ring_evgrab_key", isMotion = false, notifyRawKey = false)
            }
            null -> {}
        }
    }

    /** Called when fallback uid-2000 MIUIInput logs ACTION_UP for an SR116 MotionEvent. */
    private fun handleBackgroundMotionUp(deviceId: Int, upTimeMs: Long, downTimeMs: Long) {
        if (!isRingInputDevice(deviceId)) return
        synchronized(this) {
            if (upTimeMs > 0L && abs(upTimeMs - lastUpTimeMs) <= 25L) return
            lastUpTimeMs = upTimeMs
        }
        val durMs = (upTimeMs - downTimeMs).coerceAtLeast(0L)
        val classified = classifyBackgroundMotionDuration(durMs)
        Log.i(TAG, "BG SR116 motion dur=${durMs}ms -> classified=$classified (pendingCount=$pendingTapCount)")
        applyMotionClassification(classified, upTimeMs)
    }

    private fun applyMotionClassification(classified: Int, @Suppress("UNUSED_PARAMETER") upTimeMs: Long) {
        if (classified !in 1..4) return
        mainHandler.post {
            if (pendingTapCount == 1 && classified >= pendingClassifiedTap) {
                pendingClassifiedTap = classified
                mainHandler.removeCallbacks(flushTapRunnable)
                mainHandler.postDelayed(flushTapRunnable, FAST_FLUSH_MS)
            }
        }
    }

    private fun processRawLogLine(line: String) {
        val ev = parseLogLine(line) ?: return
        if (ev.isMotion && ev.isUp) {
            handleBackgroundMotionUp(ev.deviceId, ev.eventTimeMs, ev.downTimeMs)
        } else {
            handleKeyDown(
                deviceId = ev.deviceId,
                keyCode = ev.keyCode,
                eventTimeMs = ev.eventTimeMs,
                source = if (ev.isMotion) "ring_hid_motion" else "ring_hid_key",
                isMotion = ev.isMotion,
            )
        }
    }

    companion object {
        private const val TAG = "RingHidTapMonitor"
        private const val EVGRAB_LIB_NAME = "libevgrab_bin.so"
        private const val MULTI_TAP_WINDOW_MS = 680L
        private const val FAST_FLUSH_MS = 160L
        private const val SR116_VENDOR_ID = 0x05AC
        private const val SR116_PRODUCT_ID = 0x0220

        private val EVGRAB_MOTION_REGEX = Regex(
            """^EVGRAB_MOTION\s+dx=(-?\d+)\s+dy=(-?\d+)\s+dur=(\d+)\s+moves=(\d+)\s+time=(\d+)""",
        )
        private val EVGRAB_KEY_REGEX = Regex(
            """^EVGRAB_KEY\s+code=(\d+)\s+time=(\d+)""",
        )
        private val EVGRAB_ATTACHED_REGEX = Regex(
            """^EVGRAB_ATTACHED\s+dev=(\S+)\s+name=(.*?)(?:\s+vid=|$)""",
        )
        private val EVGRAB_DETACHED_REGEX = Regex(
            """^EVGRAB_DETACHED\s+dev=(\S+)""",
        )
        private val EVGRAB_FAILED_REGEX = Regex(
            """^EVGRAB_GRAB_FAILED\s+dev=(\S+).*?errno=(\d+)""",
        )

        private val MIUI_KEY_LOG_REGEX = Regex(
            """keyCode:(\d+)\s+down:true\s+eventTime:(\d+).*?deviceId:(\d+).*?repeatCount:(\d+)""",
        )

        private val MIUI_NOTIFY_KEY_REGEX = Regex(
            """\[KeyEvent]\s+notifyKey\s*-\s*eventTime=(\d+),\s*deviceId=(\d+).*?action=0x0,.*?keyCode=0x([0-9a-fA-F]+)""",
        )

        private val MIUI_NOTIFY_MOTION_DOWN_REGEX = Regex(
            """\[MotionEvent]\s+notifyMotion\s*-\s*eventTime=(\d+),\s*deviceId=(\d+).*?action=0x0,""",
        )

        private val MIUI_NOTIFY_MOTION_UP_REGEX = Regex(
            """\[MotionEvent]\s+notifyMotion\s*-\s*eventTime=(\d+),\s*deviceId=(\d+).*?action=0x1,.*?downTime=(\d+)""",
        )

        fun mapLinuxKeyCode(linuxCode: Int): Int = when (linuxCode) {
            115 -> KeyEvent.KEYCODE_VOLUME_UP
            114 -> KeyEvent.KEYCODE_VOLUME_DOWN
            158 -> KeyEvent.KEYCODE_BACK
            163 -> KeyEvent.KEYCODE_MEDIA_NEXT
            164 -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            165 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            172 -> KeyEvent.KEYCODE_HOME
            28 -> KeyEvent.KEYCODE_ENTER
            else -> KeyEvent.KEYCODE_UNKNOWN
        }

        fun parseEvgrabLine(line: String): ParsedEvgrabEvent? {
            if (line == "EVGRAB_READY") return ParsedEvgrabEvent.Ready
            if (line == "EVGRAB_FALLBACK") return ParsedEvgrabEvent.Fallback
            EVGRAB_MOTION_REGEX.find(line)?.let { m ->
                val dx = m.groupValues[1].toIntOrNull() ?: return null
                val dy = m.groupValues[2].toIntOrNull() ?: return null
                val dur = m.groupValues[3].toLongOrNull() ?: return null
                val moves = m.groupValues[4].toIntOrNull() ?: return null
                val time = m.groupValues[5].toLongOrNull() ?: return null
                return ParsedEvgrabEvent.Motion(dx, dy, dur, moves, time)
            }
            EVGRAB_KEY_REGEX.find(line)?.let { m ->
                val linuxCode = m.groupValues[1].toIntOrNull() ?: return null
                val time = m.groupValues[2].toLongOrNull() ?: return null
                return ParsedEvgrabEvent.Key(linuxCode, mapLinuxKeyCode(linuxCode), time)
            }
            EVGRAB_ATTACHED_REGEX.find(line)?.let { m ->
                return ParsedEvgrabEvent.Attached(m.groupValues[1], m.groupValues[2].trim())
            }
            EVGRAB_DETACHED_REGEX.find(line)?.let { m ->
                return ParsedEvgrabEvent.Detached(m.groupValues[1])
            }
            EVGRAB_FAILED_REGEX.find(line)?.let { m ->
                return ParsedEvgrabEvent.GrabFailed(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: -1)
            }
            return null
        }

        /** True only for real system input log lines, never for `--------- beginning of main`. */
        fun isRealSystemInputLogLine(line: String): Boolean {
            if (line.startsWith("---------")) return false
            return line.contains("MIUIInput") || line.contains("MiuiInputKeyEventLog")
        }

        fun isRingDeviceMatch(device: InputDevice?, expectedName: String = "SR116"): Boolean {
            if (device == null || !device.isExternal) return false
            val name = device.name.orEmpty()
            if (name.contains("SR116", ignoreCase = true)) return true
            if (expectedName.isNotBlank() && name.contains(expectedName, ignoreCase = true)) return true
            return device.vendorId == SR116_VENDOR_ID && device.productId == SR116_PRODUCT_ID
        }

        /** Maps SR116 Consumer Control HID KeyEvents: 3x physical tap sends KEYCODE_VOLUME_UP (24). */
        fun classifyKeyCode(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 3
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> 2
            else -> 1
        }

        /** Classifies SR116 Short-Video swipe vector into 1x / 2x / 3x / 4x. */
        fun classifyMotionGesture(dx: Float, dy: Float, durationMs: Long, moveCount: Int): Int {
            val adx = abs(dx)
            val ady = abs(dy)
            if (ady >= 35f && ady >= adx) {
                return if (dy < 0f) {
                    if (durationMs >= 142L) 2 else 1
                } else {
                    2
                }
            }
            if (adx >= 35f && adx > ady) {
                return if (dx < 0f) 3 else 4
            }
            // Stationary tap (double-tap "like" in Short-Video firmware)
            return if (moveCount <= 1 && durationMs < 95L) 2 else classifyBackgroundMotionDuration(durationMs)
        }

        /** Classifies fallback MIUIInput motion duration when coordinates are unavailable (1x: 118-135ms, 2x: 148-169ms). */
        fun classifyBackgroundMotionDuration(durationMs: Long): Int = when {
            durationMs >= 142L -> 2
            else -> 1
        }

        private fun normalizeMs(rawTime: Long): Long =
            if (rawTime > 100_000_000_000L) rawTime / 1_000_000L else rawTime

        fun parseLogLine(line: String): ParsedHidEvent? {
            MIUI_KEY_LOG_REGEX.find(line)?.let { m ->
                val keyCode = m.groupValues[1].toIntOrNull() ?: return null
                val eventTimeMs = m.groupValues[2].toLongOrNull() ?: return null
                val deviceId = m.groupValues[3].toIntOrNull() ?: return null
                val repeat = m.groupValues[4].toIntOrNull() ?: 0
                if (repeat > 0) return null
                return ParsedHidEvent(deviceId = deviceId, keyCode = keyCode, eventTimeMs = eventTimeMs, isMotion = false)
            }
            MIUI_NOTIFY_KEY_REGEX.find(line)?.let { m ->
                val eventTimeMs = normalizeMs(m.groupValues[1].toLongOrNull() ?: return null)
                val deviceId = m.groupValues[2].toIntOrNull() ?: return null
                val keyCode = m.groupValues[3].toIntOrNull(16) ?: return null
                return ParsedHidEvent(deviceId = deviceId, keyCode = keyCode, eventTimeMs = eventTimeMs, isMotion = false)
            }
            MIUI_NOTIFY_MOTION_DOWN_REGEX.find(line)?.let { m ->
                val eventTimeMs = normalizeMs(m.groupValues[1].toLongOrNull() ?: return null)
                val deviceId = m.groupValues[2].toIntOrNull() ?: return null
                return ParsedHidEvent(deviceId = deviceId, keyCode = 0, eventTimeMs = eventTimeMs, isMotion = true, isUp = false)
            }
            MIUI_NOTIFY_MOTION_UP_REGEX.find(line)?.let { m ->
                val upTimeMs = normalizeMs(m.groupValues[1].toLongOrNull() ?: return null)
                val deviceId = m.groupValues[2].toIntOrNull() ?: return null
                val downTimeMs = normalizeMs(m.groupValues[3].toLongOrNull() ?: return null)
                return ParsedHidEvent(
                    deviceId = deviceId,
                    keyCode = 0,
                    eventTimeMs = upTimeMs,
                    isMotion = true,
                    isUp = true,
                    downTimeMs = downTimeMs,
                )
            }
            return null
        }
    }
}
