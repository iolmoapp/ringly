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
 * Shizuku helper for:
 * 1. One-tap READ_LOGS grant on-device (persists across reboots & in-place updates).
 * 2. Detecting and tapping Gemini's active circular mic stop button on ring-button release.
 */
object ShizukuPermissionHelper {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_WEBSITE = "https://shizuku.rikka.app/"
    const val ADB_GRANT_CMD = "adb shell pm grant com.ringly.app android.permission.READ_LOGS"
    const val REQUEST_CODE_SHIZUKU = 4107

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

            override fun onServiceDisconnected(name: ComponentName?) {}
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
     * Locates Gemini's active circular blue mic button via Shizuku raw screencap and taps its exact
     * center so listening stops and submits immediately without ever hitting the white Live icon.
     */
    fun tapGeminiMicViaShizuku(
        fallbackX: Int,
        fallbackY: Int,
        onComplete: (ok: Boolean, message: String) -> Unit,
    ) {
        if (!isShizukuReady()) {
            mainHandler.post { onComplete(false, "Shizuku not ready (Gemini VAD will submit on pause)") }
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
            finish(false, "Shizuku mic stop tap timed out")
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
                        svc.tapGeminiMicButton(fallbackX, fallbackY) ?: "ERR: empty response"
                    } catch (err: Throwable) {
                        "ERR: ${err.message ?: err.javaClass.simpleName}"
                    } finally {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        runCatching { Shizuku.unbindUserService(args, this, true) }
                    }
                    when {
                        raw.startsWith("OK") -> finish(true, raw)
                        raw == "NO_MIC" -> finish(false, "Gemini mic already stopped")
                        else -> finish(false, raw)
                    }
                }, "Ringly-ShizukuMicTap").start()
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
}
