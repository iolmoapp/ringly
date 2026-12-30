package com.ringly.app.input

import android.content.Context
import android.os.IBinder
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in shell (uid 2000, group 1004/input) context:
 *  1. Launches `libevgrab_bin.so` to exclusively grab SR116 `/dev/input/event*` nodes via
 *     Linux `EVIOCGRAB(1)` — capturing raw tap/swipe vectors & keys while preventing SR116
 *     Short Video Controls from scrolling, liking, or raising volume on screen.
 *  2. Falls back to uid-2000 `logcat` (`MIUIInput`/`MiuiInputKeyEventLog`) if the native grabber
 *     binary is unavailable on the device ABI.
 */
@Keep
class ShizukuGrantUserService : IShizukuGrantService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    private val streamRunning = AtomicBoolean(false)
    @Volatile private var streamThread: Thread? = null
    @Volatile private var activeProcess: Process? = null
    @Volatile private var activeCallback: IHidLogCallback? = null
    @Volatile private var activeBinder: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        stopHidLogStream()
    }

    override fun destroy() {
        stopHidLogStream()
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun grantReadLogs(): String {
        return try {
            val proc = ProcessBuilder(
                "pm",
                "grant",
                TARGET_PACKAGE,
                TARGET_PERMISSION,
            ).redirectErrorStream(true).start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            val code = proc.waitFor()
            if (code == 0) "OK" else "ERR($code): ${out.ifBlank { "pm grant failed" }}"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun startEvdevGrabStream(evgrabPath: String?, callback: IHidLogCallback?): Boolean {
        if (callback == null) return false
        val bin = evgrabPath?.takeIf { it.isNotBlank() }?.let { File(it) }
        if (bin == null || !bin.exists() || !bin.canExecute()) {
            return startHidLogStream(callback)
        }

        stopHidLogStream()
        val binder = callback.asBinder()
        activeCallback = callback
        activeBinder = binder
        runCatching { binder.linkToDeath(deathRecipient, 0) }
        streamRunning.set(true)

        val t = Thread({
            var consecutiveImmediateFailures = 0
            while (streamRunning.get()) {
                var proc: Process? = null
                var sawReady = false
                try {
                    proc = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
                    activeProcess = proc
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (streamRunning.get()) {
                            val line = reader.readLine() ?: break
                            if (line == "EVGRAB_READY") {
                                sawReady = true
                                consecutiveImmediateFailures = 0
                            }
                            if (!shouldForwardEvgrabLine(line)) continue
                            val cb = activeCallback ?: break
                            try {
                                cb.onHidLogLine(line)
                            } catch (_: Throwable) {
                                streamRunning.set(false)
                                break
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Handled below via fallback or clean retry.
                } finally {
                    runCatching { proc?.outputStream?.close() }
                    runCatching { proc?.destroy() }
                    if (activeProcess === proc) activeProcess = null
                }

                if (!streamRunning.get()) break
                if (!sawReady) {
                    consecutiveImmediateFailures += 1
                    if (consecutiveImmediateFailures >= 2) {
                        // Binary failed to start cleanly on this device; seamlessly fall back to uid-2000 logcat.
                        runCatching { activeCallback?.onHidLogLine("EVGRAB_FALLBACK") }
                        runLogcatLoopBody()
                        break
                    }
                }
                try {
                    Thread.sleep(1_200L)
                } catch (_: InterruptedException) {
                    if (!streamRunning.get()) break
                }
            }
        }, "Ringly-ShizukuEvGrab").apply { isDaemon = true }
        streamThread = t
        t.start()
        return true
    }

    override fun startHidLogStream(callback: IHidLogCallback?): Boolean {
        if (callback == null) return false
        stopHidLogStream()

        val binder = callback.asBinder()
        activeCallback = callback
        activeBinder = binder
        runCatching { binder.linkToDeath(deathRecipient, 0) }
        streamRunning.set(true)

        val t = Thread({ runLogcatLoopBody() }, "Ringly-ShizukuHidLog").apply { isDaemon = true }
        streamThread = t
        t.start()
        return true
    }

    private fun runLogcatLoopBody() {
        while (streamRunning.get()) {
            var proc: Process? = null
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
                activeProcess = proc

                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (streamRunning.get()) {
                        val line = reader.readLine() ?: break
                        if (!shouldForwardHidLogLine(line)) continue
                        val cb = activeCallback ?: break
                        try {
                            cb.onHidLogLine(line)
                        } catch (_: Throwable) {
                            streamRunning.set(false)
                            break
                        }
                    }
                }
            } catch (_: Throwable) {
                // Restart cleanly below if still active.
            } finally {
                runCatching { proc?.destroy() }
                if (activeProcess === proc) activeProcess = null
            }
            if (streamRunning.get()) {
                try {
                    Thread.sleep(1_500L)
                } catch (_: InterruptedException) {
                    if (!streamRunning.get()) break
                }
            }
        }
    }

    override fun stopHidLogStream() {
        streamRunning.set(false)
        val b = activeBinder
        activeBinder = null
        activeCallback = null
        if (b != null) {
            runCatching { b.unlinkToDeath(deathRecipient, 0) }
        }
        val proc = activeProcess
        activeProcess = null
        runCatching { proc?.outputStream?.close() }
        runCatching { proc?.destroy() }
        streamThread?.interrupt()
        streamThread = null
    }

    override fun isHidLogStreamRunning(): Boolean = streamRunning.get() && activeProcess != null

    companion object {
        private const val TARGET_PACKAGE = "com.ringly.app"
        private const val TARGET_PERMISSION = "android.permission.READ_LOGS"

        fun shouldForwardEvgrabLine(line: String): Boolean = line.startsWith("EVGRAB_")

        fun shouldForwardHidLogLine(line: String): Boolean {
            if (line.startsWith("---------")) return false
            if (line.contains("notifyMotion")) return line.contains("action=0x0") || line.contains("action=0x1")
            if (line.contains("notifyKey")) return line.contains("action=0x0")
            if (line.contains("MiuiInputKeyEventLog")) return line.contains("down:true")
            return false
        }
    }
}
