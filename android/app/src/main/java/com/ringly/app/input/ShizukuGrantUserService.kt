package com.ringly.app.input

import android.content.Context
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Ephemeral Shizuku UserService running in shell (uid 2000) context strictly scoped to:
 * - Granting android.permission.READ_LOGS to com.ringly.app
 * - Dispatching allowlisted Assistant keyevents (219 ASSIST, 66 ENTER, 67 DEL)
 * - Streaming sanitized ASCII text into Gemini's focused textbar
 * - Tapping Gemini's on-screen audio mic stop button on release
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
            if (code == 0) "OK" else "ERR($code): ${out.ifBlank { "pm grant failed" }}"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun sendAssistKeyEvent(keyCode: Int): String {
        if (keyCode != KEYCODE_ASSIST && keyCode != KEYCODE_ENTER) {
            return "ERR: disallowed keycode $keyCode"
        }
        return try {
            val code = runInput("keyevent", keyCode.toString())
            if (code == 0) "OK" else "ERR($code): input keyevent failed"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun submitAssistText(text: String?): String {
        val encoded = encodeForInputText(text.orEmpty(), preserveLeadingSpace = false)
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

    override fun sendInputText(text: String?): String {
        val encoded = encodeForInputText(text.orEmpty(), preserveLeadingSpace = true)
        if (encoded.isEmpty()) return "OK"
        return try {
            val code = runInput("text", encoded)
            if (code == 0) "OK" else "ERR($code): input text failed"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun sendDeleteKeys(count: Int): String {
        val clamped = count.coerceIn(0, 64)
        if (clamped == 0) return "OK"
        return try {
            val args = Array(clamped + 1) { idx -> if (idx == 0) "keyevent" else KEYCODE_DEL.toString() }
            val code = runInput(*args)
            if (code == 0) "OK" else "ERR($code): delete keys failed"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    override fun tapScreen(x: Int, y: Int): String {
        if (x !in 0..8000 || y !in 0..8000) return "ERR: out-of-range coordinates ($x,$y)"
        return try {
            val code = runInput("tap", x.toString(), y.toString())
            if (code == 0) "OK" else "ERR($code): input tap failed"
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
        // Hard-scoped to Ringly READ_LOGS + Assistant input primitives; zero arbitrary shell execution.
        private const val TARGET_PACKAGE = "com.ringly.app"
        private const val TARGET_PERMISSION = "android.permission.READ_LOGS"
        private const val KEYCODE_ASSIST = 219
        private const val KEYCODE_ENTER = 66
        private const val KEYCODE_DEL = 67
        private const val ASSIST_FOCUS_WAIT_MS = 650L
        private const val SUBMIT_WAIT_MS = 220L

        /**
         * Normalizes UTF-8 Italian/English text to plain printable ASCII with single spaces
         * (preserving Italian accents as standard apostrophe forms like e', perche', piu')
         * so live diffing knows the exact character count inside Gemini's EditText.
         */
        fun normalizeForLiveTyping(raw: String, preserveLeadingSpace: Boolean = false): String {
            val input = if (preserveLeadingSpace) raw else raw.trim()
            val sb = StringBuilder(input.length + 12)
            var prevSpace = !preserveLeadingSpace
            for (ch in input) {
                when (ch) {
                    ' ', '\t', '\n', '\r' -> {
                        if (!prevSpace) {
                            sb.append(' ')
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
            if (!preserveLeadingSpace) res = res.trimEnd()
            return res
        }

        /** Encodes normalized text for Android `input text`, mapping spaces to `%s`. */
        fun encodeForInputText(raw: String, preserveLeadingSpace: Boolean = false): String {
            val norm = normalizeForLiveTyping(raw, preserveLeadingSpace = preserveLeadingSpace)
            if (norm.isEmpty()) return ""
            return norm.replace(" ", "%s")
        }

        /** Computes minimal (deleteCount, appendText) to transform [previous] into [next] in an EditText. */
        fun computeLiveDiff(previous: String, next: String): Pair<Int, String> {
            val maxLen = minOf(previous.length, next.length)
            var common = 0
            while (common < maxLen && previous[common] == next[common]) common++
            val deleteCount = previous.length - common
            val appendText = next.substring(common)
            return deleteCount to appendText
        }
    }
}
