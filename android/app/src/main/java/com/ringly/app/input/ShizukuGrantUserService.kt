package com.ringly.app.input

import android.content.Context
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Ephemeral Shizuku UserService running in shell (uid 2000) context strictly scoped to:
 * - Granting android.permission.READ_LOGS to com.ringly.app
 * - Locating Gemini's active blue-slate circular mic button in the bottom overlay bar
 *   and tapping its exact center on ring-button release (never tapping the white Live icon)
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

    override fun tapGeminiMicButton(fallbackX: Int, fallbackY: Int): String {
        return try {
            val raw = captureRawScreen()
            if (raw != null && raw.size >= 16) {
                val found = findGeminiMicCircle(raw)
                if (found != null) {
                    val (cx, cy) = found
                    val code = runTap(cx, cy)
                    return if (code == 0) "OK: tapped mic ($cx,$cy)" else "ERR($code): tap failed"
                }
                // Screen captured cleanly and no active blue mic circle is visible — avoid tapping Live or underlying app.
                return "NO_MIC"
            }
            if (fallbackX !in 0..8000 || fallbackY !in 0..8000) {
                return "ERR: screencap unavailable"
            }
            val code = runTap(fallbackX, fallbackY)
            if (code == 0) "OK: fallback tap ($fallbackX,$fallbackY)" else "ERR($code): fallback tap failed"
        } catch (err: Throwable) {
            "ERR: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun captureRawScreen(): ByteArray? {
        return try {
            val proc = ProcessBuilder("screencap").start()
            val baos = ByteArrayOutputStream(8 * 1024 * 1024)
            val buf = ByteArray(65536)
            proc.inputStream.use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                }
            }
            val code = proc.waitFor()
            if (code == 0 && baos.size() >= 16) baos.toByteArray() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun runTap(x: Int, y: Int): Int {
        val proc = ProcessBuilder("input", "tap", x.toString(), y.toString())
            .redirectErrorStream(true)
            .start()
        BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
        return proc.waitFor()
    }

    companion object {
        private const val TARGET_PACKAGE = "com.ringly.app"
        private const val TARGET_PERMISSION = "android.permission.READ_LOGS"

        private fun readUInt32LE(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        /**
         * Scans raw Android `screencap` bytes (auto-detecting 12-byte vs 16-byte header and RGBA/BGRA)
         * in the bottom Gemini overlay strip (y: 87%..96.5%, x: 50%..90%) for Gemini's exact
         * active blue-slate circular mic button (~RGB 67,82,115), distinguishing it cleanly from
         * the white Gemini Live icon and Ringly's dark emerald UI.
         */
        fun findGeminiMicCircle(raw: ByteArray): Pair<Int, Int>? {
            if (raw.size < 16) return null
            val w = readUInt32LE(raw, 0)
            val h = readUInt32LE(raw, 4)
            val fmt = readUInt32LE(raw, 8)
            if (w !in 200..6000 || h !in 200..8000) return null
            val bpp = when (fmt) {
                1, 2, 5 -> 4
                3 -> 3
                else -> return null
            }
            val pixelBytes = w.toLong() * h.toLong() * bpp.toLong()
            val headerBytes = when (raw.size.toLong() - pixelBytes) {
                16L -> 16
                12L -> 12
                else -> if (raw.size.toLong() >= pixelBytes + 16L) 16 else if (raw.size.toLong() >= pixelBytes + 12L) 12 else return null
            }
            val bgra = (fmt == 5)

            val yStart = (h * 0.87f).roundToInt().coerceIn(0, h - 1)
            val yEnd = (h * 0.965f).roundToInt().coerceIn(yStart + 1, h)
            val xStart = (w * 0.50f).roundToInt().coerceIn(0, w - 1)
            val xEnd = (w * 0.90f).roundToInt().coerceIn(xStart + 1, w)
            val step = if (w >= 900) 2 else 1

            var sumX = 0L
            var sumY = 0L
            var cnt = 0
            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0

            var y = yStart
            while (y < yEnd) {
                val rowOff = headerBytes + y * w * bpp
                var x = xStart
                while (x < xEnd) {
                    val off = rowOff + x * bpp
                    val c0 = raw[off].toInt() and 0xFF
                    val g = raw[off + 1].toInt() and 0xFF
                    val c2 = raw[off + 2].toInt() and 0xFF
                    val r = if (bgra) c2 else c0
                    val b = if (bgra) c0 else c2

                    // Gemini active listening mic circle signature: blue-slate #435273 (B-R ~ +48, B-G ~ +33).
                    if (b in 95..185 && r in 40..135 && g in 55..150 && (b - r) >= 24 && (b - g) >= 16) {
                        sumX += x
                        sumY += y
                        cnt++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                    x += step
                }
                y += step
            }

            // Require a real button-sized circle (scaled by sampling stride) and reject wide wallpapers.
            val minPixels = if (step == 2) 120 else 350
            if (cnt < minPixels) return null
            val boxW = maxX - minX
            val boxH = maxY - minY
            if (boxW <= 0 || boxH <= 0 || boxW > (w * 0.24f).roundToInt()) return null
            return (sumX / cnt).toInt() to (sumY / cnt).toInt()
        }
    }
}
