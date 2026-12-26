package com.ringly.app.input

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Captures physical SR116 BLE HID clicks (0x3B MotionEvent gestures & 0x46 KeyEvents)
 * globally without AccessibilityService (Play Protect clean), distinguishing 1x / 2x / 3x / 4x
 * via BOTH multi-tap burst counting (680ms window) AND SR116 firmware gesture classification
 * (swipe direction / duration / keyCode) so 2x, 3x, and 4x never collapse onto 1x.
 */
class RingHidTapMonitor(
    private val context: Context,
    private val onTapSequence: (tapCount: Int, keyCode: Int, source: String) -> Unit,
    private val onRawRingKeyDown: (keyCode: Int) -> Unit = {},
) {
    data class ParsedHidEvent(
        val deviceId: Int,
        val keyCode: Int,
        val eventTimeMs: Long,
        val isMotion: Boolean = false,
        val isUp: Boolean = false,
        val downTimeMs: Long = 0L,
    )

    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val ringDeviceCache = ConcurrentHashMap<Int, Boolean>()

    @Volatile private var workerThread: Thread? = null
    @Volatile private var logcatProcess: Process? = null
    @Volatile private var expectedRingName: String = "SR116"
    @Volatile private var hasApprovedStream: Boolean = false

    private var lastEventTimeMs = -1L
    private var lastEventWallMs = 0L
    private var lastUpTimeMs = -1L

    private var pendingTapCount = 0
    private var pendingClassifiedTap = 0
    private var pendingKeyCode = 0
    private var pendingSource = "ring_hid"

    // Foreground motion gesture tracking (captures full dx/dy/duration of SR116 0x3B swipes)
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

    fun hasReadLogsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    fun isActive(): Boolean = running.get() && hasReadLogsPermission()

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
        if (!hasReadLogsPermission()) {
            Log.i(TAG, "READ_LOGS not granted yet; background HID log monitor inactive")
            return false
        }
        if (running.getAndSet(true)) return true

        runCatching { inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler) }
        ringDeviceCache.clear()

        val t = Thread({ runLogcatLoop() }, "Ringly-HidMonitor").apply { isDaemon = true }
        workerThread = t
        t.start()
        return true
    }

    fun stop() {
        running.set(false)
        hasApprovedStream = false
        mainHandler.removeCallbacks(flushTapRunnable)
        runCatching { inputManager.unregisterInputDeviceListener(inputDeviceListener) }
        runCatching { logcatProcess?.destroy() }
        logcatProcess = null
        workerThread?.interrupt()
        workerThread = null
        ringDeviceCache.clear()
    }

    /** If logcat started in background and was denied/sleeping before UI opened, wake backoff once; never touch an active stream. */
    fun onAppForegrounded() {
        if (!running.get() || hasApprovedStream) return
        if (logcatProcess == null) {
            workerThread?.interrupt()
        }
    }

    /** Captures full MotionEvent swipe vector in foreground so 1x/2x/3x/4x classify cleanly. */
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

    /** Called either from MainActivity or from the background logcat reader on DOWN. */
    fun handleKeyDown(
        deviceId: Int,
        keyCode: Int,
        eventTimeMs: Long,
        source: String,
        isMotion: Boolean = false,
    ) {
        if (!isRingInputDevice(deviceId)) return
        val nowWall = System.currentTimeMillis()
        synchronized(this) {
            val eventDedupeMs = if (isMotion) 25L else 65L
            val wallDedupeMs = if (isMotion) 35L else 75L
            if (eventTimeMs > 0L && lastEventTimeMs > 0L && abs(eventTimeMs - lastEventTimeMs) <= eventDedupeMs) {
                return
            }
            if (nowWall - lastEventWallMs < wallDedupeMs) {
                return
            }
            lastEventTimeMs = eventTimeMs
            lastEventWallMs = nowWall
        }

        mainHandler.post {
            onRawRingKeyDown(keyCode)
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
                // Firmware-debounced HID key (e.g. 3x VOLUME_UP) flushes snappily.
                mainHandler.postDelayed(flushTapRunnable, FAST_FLUSH_MS)
            } else {
                mainHandler.postDelayed(flushTapRunnable, MULTI_TAP_WINDOW_MS)
            }
        }
    }

    /** Called when background MIUIInput logs ACTION_UP for an SR116 MotionEvent with exact duration. */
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

    private fun applyMotionClassification(classified: Int, upTimeMs: Long) {
        if (classified !in 1..4) return
        mainHandler.post {
            // Only override when a single firmware gesture arrived (if 2+ rapid taps arrived, burst count wins).
            if (pendingTapCount == 1 && classified >= pendingClassifiedTap) {
                pendingClassifiedTap = classified
                // SR116 firmware already debounces 1x/2x before emitting the swipe, so flush promptly after UP.
                mainHandler.removeCallbacks(flushTapRunnable)
                mainHandler.postDelayed(flushTapRunnable, FAST_FLUSH_MS)
            }
        }
    }

    private fun runLogcatLoop() {
        var rapidFailureCount = 0
        while (running.get()) {
            var proc: Process? = null
            val startedAt = System.currentTimeMillis()
            var linesRead = 0
            try {
                proc = ProcessBuilder(
                    "logcat",
                    "-T",
                    "1",
                    "-v",
                    "brief",
                    "-s",
                    "MiuiInputKeyEventLog:W",
                    "MIUIInput:I",
                ).redirectErrorStream(true).start()
                logcatProcess = proc

                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        linesRead += 1
                        hasApprovedStream = true
                        rapidFailureCount = 0
                        val ev = parseLogLine(line) ?: continue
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
                }
            } catch (err: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "HID monitor loop restarted: ${err.message}")
                }
            } finally {
                runCatching { proc?.destroy() }
                if (logcatProcess === proc) logcatProcess = null
            }

            if (running.get()) {
                val aliveMs = System.currentTimeMillis() - startedAt
                // Avoid re-triggering Android 13+ one-time log access dialog in a tight loop if logd rejected/closed quickly.
                val backoffMs = if (linesRead == 0 && aliveMs < 4_000L) {
                    rapidFailureCount = (rapidFailureCount + 1).coerceAtMost(4)
                    30_000L * rapidFailureCount
                } else {
                    rapidFailureCount = 0
                    2_500L
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                }
            }
        }
    }

    companion object {
        private const val TAG = "RingHidTapMonitor"
        private const val MULTI_TAP_WINDOW_MS = 680L
        private const val FAST_FLUSH_MS = 160L
        private const val SR116_VENDOR_ID = 0x05AC
        private const val SR116_PRODUCT_ID = 0x0220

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

        /** Classifies foreground SR116 Short-Video swipe vector into 1x / 2x / 3x / 4x. */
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

        /** Classifies background SR116 motion duration when coordinates are unavailable (1x: 118-135ms, 2x: 148-169ms). */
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
