package com.ringly.app.input

import android.content.Context
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Ephemeral Shizuku UserService running in shell (uid 2000) context strictly to grant
 * android.permission.READ_LOGS to com.ringly.app once (persists across reboots & in-place updates).
 */
@Keep
class ShizukuGrantUserService : IShizukuGrantService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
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
            if (code == 0) {
                "OK"
            } else {
                "ERR($code): ${out.ifBlank { "pm grant failed" }}"
            }
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun sendAssistKeyEvent(keyCode: Int): String {
        if (keyCode != KEYCODE_ASSIST && keyCode != KEYCODE_VOICE_ASSIST) {
            return "ERR: disallowed keycode $keyCode"
        }
        return try {
            val proc = ProcessBuilder(
                "input",
                "keyevent",
                keyCode.toString(),
            ).redirectErrorStream(true).start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            val code = proc.waitFor()
            if (code == 0) {
                "OK"
            } else {
                "ERR($code): ${out.ifBlank { "input keyevent failed" }}"
            }
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    companion object {
        // Hard-scoped to Ringly READ_LOGS + hardware assist keycodes so this UserService has zero arbitrary shell surface.
        private const val TARGET_PACKAGE = "com.ringly.app"
        private const val TARGET_PERMISSION = "android.permission.READ_LOGS"
        private const val KEYCODE_ASSIST = 219
        private const val KEYCODE_VOICE_ASSIST = 231
    }
}
