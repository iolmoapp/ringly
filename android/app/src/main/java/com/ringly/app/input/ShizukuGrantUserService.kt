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
        if (keyCode != KEYCODE_ASSIST) {
            return "ERR: disallowed keycode $keyCode"
        }
        return try {
            val proc = ProcessBuilder(
                "input",
                "keyevent",
                KEYCODE_ASSIST.toString(),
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

    override fun submitAssistText(text: String?): String {
        val encoded = encodeForInputText(text.orEmpty())
        if (encoded.isEmpty()) return "ERR: empty text"
        return try {
            val openCode = runInput("keyevent", KEYCODE_ASSIST.toString())
            if (openCode != 0) return "ERR($openCode): KEYCODE_ASSIST failed"
            Thread.sleep(ASSIST_FOCUS_WAIT_MS)

            val textCode = runInput("text", encoded)
            if (textCode != 0) return "ERR($textCode): input text failed"
            Thread.sleep(SUBMIT_WAIT_MS)

            val enterCode = runInput("keyevent", KEYCODE_ENTER.toString())
            if (enterCode == 0) "OK" else "ERR($enterCode): KEYCODE_ENTER failed"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun runInput(vararg args: String): Int {
        val cmd = ArrayList<String>(args.size + 1).apply {
            add("input")
            addAll(args)
        }
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
        return proc.waitFor()
    }

    companion object {
        // Hard-scoped to Ringly READ_LOGS + KEYCODE_ASSIST (219) text submission so this UserService has zero arbitrary shell surface.
        private const val TARGET_PACKAGE = "com.ringly.app"
        private const val TARGET_PERMISSION = "android.permission.READ_LOGS"
        private const val KEYCODE_ASSIST = 219
        private const val KEYCODE_ENTER = 66
        private const val ASSIST_FOCUS_WAIT_MS = 650L
        private const val SUBMIT_WAIT_MS = 220L

        /**
         * Encodes UTF-8 Italian/English text for Android `input text` (ASCII key-event safe,
         * preserving Italian accents as standard apostrophe forms like e', perche', piu',
         * replacing spaces with %s, and stripping non-ASCII/control characters).
         */
        fun encodeForInputText(raw: String): String {
            val sb = StringBuilder(raw.length + 16)
            var prevSpace = true
            for (ch in raw.trim()) {
                when (ch) {
                    ' ', '\t', '\n', '\r' -> {
                        if (!prevSpace) {
                            sb.append("%s")
                            prevSpace = true
                        }
                    }
                    'à' -> { sb.append("a'"); prevSpace = false }
                    'À' -> { sb.append("A'"); prevSpace = false }
                    'è', 'é' -> { sb.append("e'"); prevSpace = false }
                    'È', 'É' -> { sb.append("E'"); prevSpace = false }
                    'ì', 'í' -> { sb.append("i'"); prevSpace = false }
                    'Ì', 'Í' -> { sb.append("I'"); prevSpace = false }
                    'ò', 'ó' -> { sb.append("o'"); prevSpace = false }
                    'Ò', 'Ó' -> { sb.append("O'"); prevSpace = false }
                    'ù', 'ú' -> { sb.append("u'"); prevSpace = false }
                    'Ù', 'Ú' -> { sb.append("U'"); prevSpace = false }
                    '’', '‘' -> { sb.append('\''); prevSpace = false }
                    '“', '”' -> { sb.append('"'); prevSpace = false }
                    '–', '—' -> { sb.append('-'); prevSpace = false }
                    '%' -> { /* strip raw % so Android input text never misparses %s tokens */ }
                    else -> {
                        if (ch.code in 0x21..0x7E) {
                            sb.append(ch)
                            prevSpace = false
                        }
                    }
                }
            }
            var res = sb.toString()
            while (res.endsWith("%s")) res = res.dropLast(2)
            return res
        }
    }
}
