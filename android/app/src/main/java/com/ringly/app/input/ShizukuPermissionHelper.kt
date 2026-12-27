package com.ringly.app.input

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.ringly.app.BuildConfig
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuGrantState {
    ALREADY_GRANTED,
    READY,
    PERMISSION_REQUIRED,
    NOT_RUNNING,
    NOT_INSTALLED,
    UNSUPPORTED_VERSION,
}

/**
 * One-tap Shizuku helper that grants READ_LOGS to Ringly on-device without a computer.
 * Once granted, Android persists READ_LOGS across reboots and in-place updates automatically.
 */
object ShizukuPermissionHelper {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_WEBSITE = "https://shizuku.rikka.app/"
    const val ADB_GRANT_CMD = "adb shell pm grant com.ringly.app android.permission.READ_LOGS"
    const val REQUEST_CODE_SHIZUKU = 4107
    const val KEYCODE_ASSIST = 219
    const val KEYCODE_ENTER = 66

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun hasReadLogs(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    fun isShizukuInstalled(context: Context): Boolean =
        runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)

    fun launchShizukuApp(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun isShizukuReady(): Boolean {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) return false
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.getVersion() >= 11 &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun getState(context: Context): ShizukuGrantState {
        if (hasReadLogs(context)) return ShizukuGrantState.ALREADY_GRANTED
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return if (isShizukuInstalled(context)) {
                ShizukuGrantState.NOT_RUNNING
            } else {
                ShizukuGrantState.NOT_INSTALLED
            }
        }
        val versionOk = runCatching { !Shizuku.isPreV11() && Shizuku.getVersion() >= 11 }.getOrDefault(false)
        if (!versionOk) return ShizukuGrantState.UNSUPPORTED_VERSION
        val permGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (permGranted) ShizukuGrantState.READY else ShizukuGrantState.PERMISSION_REQUIRED
    }

    fun formatGrantError(rawResult: String): String {
        val lower = rawResult.lowercase()
        if (lower.contains("grant_runtime_permissions") || lower.contains("securityexception") || lower.contains("operation not allowed")) {
            return "Blocked by MIUI/HyperOS — enable Developer Options → USB debugging (Security settings), restart Shizuku, and retry."
        }
        return rawResult.removePrefix("ERR: ").ifBlank { "Shizuku grant failed" }
    }

    /**
     * Binds the ephemeral ShizukuGrantUserService, executes pm grant READ_LOGS, unbinds cleanly,
     * and invokes [onComplete] on the main thread with (granted, message).
     */
    fun grantReadLogsViaShizuku(
        context: Context,
        onComplete: (granted: Boolean, message: String) -> Unit,
    ) {
        val appCtx = context.applicationContext
        if (hasReadLogs(appCtx)) {
            mainHandler.post { onComplete(true, "READ_LOGS already granted") }
            return
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_grant")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val finished = AtomicBoolean(false)
        lateinit var connection: ServiceConnection

        fun finish(granted: Boolean, message: String) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post { onComplete(granted, message) }
        }

        val timeoutRunnable = Runnable {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            finish(false, "Timed out waiting for Shizuku service — check Shizuku is running")
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.pingBinder()) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    finish(false, "Shizuku service binder unavailable")
                    return
                }
                Thread({
                    val raw = try {
                        val svc = IShizukuGrantService.Stub.asInterface(binder)
                        svc.grantReadLogs() ?: "ERR: empty response"
                    } catch (err: Throwable) {
                        "ERR: ${err.message ?: err.javaClass.simpleName}"
                    } finally {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }

                    val nowGranted = hasReadLogs(appCtx)
                    if (nowGranted) {
                        finish(true, "READ_LOGS granted via Shizuku — 1x–4x tap capture active")
                    } else if (raw == "OK") {
                        finish(false, "pm grant exited 0 but permission did not stick — retry or use ADB")
                    } else {
                        finish(false, formatGrantError(raw))
                    }
                }, "Ringly-ShizukuGrant").start()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // Expected immediately after unbindUserService(..., true)
            }
        }

        mainHandler.postDelayed(timeoutRunnable, 10_000L)
        runCatching {
            Shizuku.bindUserService(args, connection)
        }.onFailure { err ->
            mainHandler.removeCallbacks(timeoutRunnable)
            finish(false, "Failed to bind Shizuku: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * Dispatches hardware KEYCODE_ASSIST (219) via Shizuku shell so PhoneWindowManager
     * routes directly to the system VoiceInteractionService (Gemini overlay).
     */
    fun sendAssistKeyEventViaShizuku(
        keyCode: Int = KEYCODE_ASSIST,
        onComplete: (ok: Boolean, message: String) -> Unit,
    ) {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            mainHandler.post { onComplete(false, "Shizuku not running") }
            return
        }
        val permGranted = runCatching {
            !Shizuku.isPreV11() && Shizuku.getVersion() >= 11 &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!permGranted) {
            mainHandler.post { onComplete(false, "Shizuku permission not granted") }
            return
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_grant")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val finished = AtomicBoolean(false)
        lateinit var connection: ServiceConnection

        fun finish(ok: Boolean, message: String) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post { onComplete(ok, message) }
        }

        val timeoutRunnable = Runnable {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            finish(false, "Shizuku keyevent timed out")
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.pingBinder()) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    finish(false, "Shizuku binder unavailable")
                    return
                }
                Thread({
                    val raw = try {
                        val svc = IShizukuGrantService.Stub.asInterface(binder)
                        svc.sendAssistKeyEvent(keyCode) ?: "ERR: empty response"
                    } catch (err: Throwable) {
                        "ERR: ${err.message ?: err.javaClass.simpleName}"
                    } finally {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }
                    if (raw == "OK") {
                        finish(true, "Sent keyevent $keyCode via Shizuku")
                    } else {
                        finish(false, raw)
                    }
                }, "Ringly-ShizukuAssist").start()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        mainHandler.postDelayed(timeoutRunnable, 6_000L)
        runCatching {
            Shizuku.bindUserService(args, connection)
        }.onFailure { err ->
            mainHandler.removeCallbacks(timeoutRunnable)
            finish(false, "Shizuku bind failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * Opens Gemini overlay via KEYCODE_ASSIST (219), types the transcribed text into the
     * already-focused textbar, and presses KEYCODE_ENTER (66) via Shizuku.
     */
    fun submitAssistTextViaShizuku(
        text: String,
        onComplete: (ok: Boolean, message: String) -> Unit,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            mainHandler.post { onComplete(false, "Empty transcript") }
            return
        }
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            mainHandler.post { onComplete(false, "Shizuku not running") }
            return
        }
        val permGranted = runCatching {
            !Shizuku.isPreV11() && Shizuku.getVersion() >= 11 &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!permGranted) {
            mainHandler.post { onComplete(false, "Shizuku permission not granted") }
            return
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_grant")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val finished = AtomicBoolean(false)
        lateinit var connection: ServiceConnection

        fun finish(ok: Boolean, message: String) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post { onComplete(ok, message) }
        }

        val timeoutRunnable = Runnable {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            finish(false, "Shizuku Assistant submit timed out")
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.pingBinder()) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    finish(false, "Shizuku binder unavailable")
                    return
                }
                Thread({
                    val raw = try {
                        val svc = IShizukuGrantService.Stub.asInterface(binder)
                        svc.submitAssistText(clean) ?: "ERR: empty response"
                    } catch (err: Throwable) {
                        "ERR: ${err.message ?: err.javaClass.simpleName}"
                    } finally {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }
                    if (raw == "OK") {
                        finish(true, "Sent to Assistant: \"$clean\"")
                    } else {
                        finish(false, raw)
                    }
                }, "Ringly-ShizukuAssistText").start()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        mainHandler.postDelayed(timeoutRunnable, 8_000L)
        runCatching {
            Shizuku.bindUserService(args, connection)
        }.onFailure { err ->
            mainHandler.removeCallbacks(timeoutRunnable)
            finish(false, "Shizuku bind failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * Taps an exact screen coordinate via Shizuku `input tap x y` (used on ring button release
     * in Assistant Audio mode to click Gemini's on-screen blue mic stop button).
     */
    fun tapScreenViaShizuku(
        x: Int,
        y: Int,
        onComplete: (ok: Boolean, message: String) -> Unit,
    ) {
        if (!isShizukuReady()) {
            mainHandler.post { onComplete(false, "Shizuku not ready") }
            return
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_grant")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val finished = AtomicBoolean(false)
        lateinit var connection: ServiceConnection

        fun finish(ok: Boolean, message: String) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post { onComplete(ok, message) }
        }

        val timeoutRunnable = Runnable {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            finish(false, "Shizuku tap timed out")
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.pingBinder()) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    finish(false, "Shizuku binder unavailable")
                    return
                }
                Thread({
                    val raw = try {
                        val svc = IShizukuGrantService.Stub.asInterface(binder)
                        svc.tapScreen(x, y) ?: "ERR: empty response"
                    } catch (err: Throwable) {
                        "ERR: ${err.message ?: err.javaClass.simpleName}"
                    } finally {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }
                    if (raw == "OK") finish(true, "Tapped Assistant Audio stop ($x,$y)") else finish(false, raw)
                }, "Ringly-ShizukuTap").start()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        mainHandler.postDelayed(timeoutRunnable, 5_000L)
        runCatching {
            Shizuku.bindUserService(args, connection)
        }.onFailure { err ->
            mainHandler.removeCallbacks(timeoutRunnable)
            finish(false, "Shizuku bind failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * Persistent Shizuku session for Option 11 ("Assistant"):
     * Immediately fires KEYCODE_ASSIST (219) on hold start, then streams live partial-text diffs
     * into Gemini's focused textbar as the user speaks, and presses KEYCODE_ENTER (66) on commit.
     */
    class LiveAssistSession {
        private val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuGrantUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_live_assist")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        private val lock = Object()
        private var service: IShizukuGrantService? = null
        private var bound = false
        private var closed = false
        private var openedAssist = false
        private var readyToTypeAtMs = 0L
        private var typedSoFar = ""
        private var desiredText = ""
        private var commitRequested = false
        private var commitCallback: ((Boolean, String) -> Unit)? = null

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val svc = if (binder != null && binder.pingBinder()) {
                    IShizukuGrantService.Stub.asInterface(binder)
                } else {
                    null
                }
                synchronized(lock) {
                    service = svc
                    lock.notifyAll()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) {
                    service = null
                    lock.notifyAll()
                }
            }
        }

        fun start(onOpenError: (String) -> Unit = {}): Boolean {
            if (!isShizukuReady()) {
                onOpenError("Shizuku not running or unauthorized")
                return false
            }
            bound = true
            runCatching {
                Shizuku.bindUserService(args, connection)
            }.onFailure { err ->
                bound = false
                onOpenError("Shizuku bind failed: ${err.message ?: err.javaClass.simpleName}")
                return false
            }

            Thread({ workerLoop() }, "Ringly-LiveAssistWorker").start()
            return true
        }

        fun updateLiveText(rawText: String) {
            val norm = ShizukuGrantUserService.normalizeForLiveTyping(rawText, preserveLeadingSpace = false)
            if (norm.isEmpty()) return
            synchronized(lock) {
                if (closed || commitRequested) return
                if (norm != desiredText) {
                    desiredText = norm
                    lock.notifyAll()
                }
            }
        }

        fun hasTypedAnything(): Boolean = synchronized(lock) { typedSoFar.isNotEmpty() || desiredText.isNotEmpty() }

        fun commitAndClose(finalRawText: String?, onDone: (Boolean, String) -> Unit) {
            val normFinal = finalRawText?.let {
                ShizukuGrantUserService.normalizeForLiveTyping(it, preserveLeadingSpace = false)
            }.orEmpty()
            synchronized(lock) {
                if (closed) {
                    mainHandler.post { onDone(false, "Session already closed") }
                    return
                }
                if (normFinal.isNotEmpty()) desiredText = normFinal
                commitRequested = true
                commitCallback = onDone
                lock.notifyAll()
            }
        }

        fun cancel() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
            unbindSafe()
        }

        private fun workerLoop() {
            // 1. Wait up to 4s for Shizuku binder connection.
            val bindDeadline = android.os.SystemClock.uptimeMillis() + 4_000L
            var svc: IShizukuGrantService?
            synchronized(lock) {
                while (service == null && !closed && android.os.SystemClock.uptimeMillis() < bindDeadline) {
                    lock.wait(100L)
                }
                svc = service
            }
            if (svc == null) {
                finishCommit(false, "Shizuku service unavailable")
                return
            }

            // 2. Immediately fire Option 11 (KEYCODE_ASSIST 219) so Gemini's focused textbar opens RIGHT NOW!
            val openRes = runCatching { svc!!.sendAssistKeyEvent(KEYCODE_ASSIST) }.getOrElse { "ERR: ${it.message}" }
            if (openRes != "OK") {
                finishCommit(false, "KEYCODE_ASSIST failed: $openRes")
                return
            }
            openedAssist = true
            readyToTypeAtMs = android.os.SystemClock.uptimeMillis() + 620L

            // 3. Stream live diffs until commitRequested or closed.
            while (true) {
                var target = ""
                var shouldCommit = false
                var isClosed = false
                var idleWait = false
                synchronized(lock) {
                    if (closed) {
                        isClosed = true
                    } else if (desiredText == typedSoFar && !commitRequested) {
                        lock.wait(250L)
                        idleWait = true
                    } else {
                        target = desiredText
                        shouldCommit = commitRequested
                    }
                }
                if (isClosed) {
                    unbindSafe()
                    return
                }
                if (idleWait) continue

                // Wait for Gemini textbar focus animation before typing the first characters.
                if (target != typedSoFar) {
                    val waitMs = readyToTypeAtMs - android.os.SystemClock.uptimeMillis()
                    if (waitMs > 0) Thread.sleep(waitMs.coerceAtMost(700L))
                    val (delCount, appendText) = ShizukuGrantUserService.computeLiveDiff(typedSoFar, target)
                    if (delCount > 0) {
                        runCatching { svc!!.sendDeleteKeys(delCount) }
                    }
                    if (appendText.isNotEmpty()) {
                        runCatching { svc!!.sendInputText(appendText) }
                    }
                    typedSoFar = target
                }

                if (shouldCommit) {
                    val finalTyped = typedSoFar
                    if (finalTyped.isNotEmpty()) {
                        Thread.sleep(180L)
                        val enterRes = runCatching { svc!!.sendAssistKeyEvent(KEYCODE_ENTER) }
                            .getOrElse { "ERR: ${it.message}" }
                        finishCommit(
                            enterRes == "OK",
                            if (enterRes == "OK") "Sent to Assistant: \"$finalTyped\"" else "Enter failed: $enterRes",
                        )
                    } else {
                        finishCommit(false, "No speech detected for Assistant")
                    }
                    return
                }
            }
        }

        private fun finishCommit(ok: Boolean, msg: String) {
            val cb: ((Boolean, String) -> Unit)?
            synchronized(lock) {
                closed = true
                cb = commitCallback
                commitCallback = null
            }
            unbindSafe()
            cb?.let { mainHandler.post { it(ok, msg) } }
        }

        private fun unbindSafe() {
            if (bound) {
                bound = false
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
    }

    fun startLiveAssistSession(onOpenError: (String) -> Unit = {}): LiveAssistSession? {
        val session = LiveAssistSession()
        return if (session.start(onOpenError)) session else null
    }
}
