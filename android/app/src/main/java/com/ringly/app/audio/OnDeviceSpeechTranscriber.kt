package com.ringly.app.audio

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Transcribes already-recorded 16 kHz mono PCM16 audio (from Smart Ring Mic, Earbuds Mic,
 * or Phone Mic) using Android 13+ Neural SpeechRecognizer via EXTRA_AUDIO_SOURCE pipe.
 *
 * Buffering during hold and piping on release guarantees Gemini Assistant NEVER cuts off
 * early while the user pauses to think, and works identically for Smart Ring BLE audio.
 */
object OnDeviceSpeechTranscriber {
    private const val TAG = "RinglyNeuralSTT"
    private const val SAMPLE_RATE = 16000
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    data class Result(
        val ok: Boolean,
        val transcript: String,
        val error: String? = null,
    )

    fun transcribePcm16(
        context: Context,
        pcm16: ByteArray,
        languageHint: String = "auto",
    ): Result {
        if (pcm16.size < 1600) {
            return Result(false, "", "Audio too short — hold ring button longer")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return Result(false, "", "Phone Neural STT pipe requires Android 13+")
        }

        val normalized = normalizePcm16ForSpeech(pcm16)
        if (normalized == null) {
            return Result(false, "", "Didn't catch speech — try holding closer")
        }

        val localeTag = resolveLocaleTag(languageHint)
        val appCtx = context.applicationContext

        // 1. Prefer true on-device Neural STT first (zero latency, works offline).
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx)) {
            val onDevice = runPipeRecognition(appCtx, normalized, localeTag, preferOnDevice = true)
            if (onDevice.ok && onDevice.transcript.isNotBlank()) return onDevice
            Log.w(TAG, "On-device STT fallback (${onDevice.error}) -> trying Google Speech Services")
        }

        // 2. Fall back to Google Speech Services Neural STT (still feeds our normalized PCM pipe).
        val cloud = runPipeRecognition(appCtx, normalized, localeTag, preferOnDevice = false)
        if (cloud.ok || languageHint.lowercase().trim() != "auto") return cloud

        // If device locale pack is unavailable, retry once with en-US.
        if (localeTag != "en-US" && cloud.error?.contains("LANG_", ignoreCase = true) == true) {
            return runPipeRecognition(appCtx, normalized, "en-US", preferOnDevice = false)
        }
        return cloud
    }

    /**
     * Removes DC offset and auto-gains quiet Smart Ring PCM16 up to 40x toward 65% full-scale,
     * matching the desktop plugin's sherpa-onnx preprocessing so ring mic speech transcribes cleanly.
     */
    internal fun normalizePcm16ForSpeech(pcm16: ByteArray): ByteArray? {
        val sampleCount = pcm16.size / 2
        if (sampleCount == 0) return null
        var sum = 0L
        for (i in 0 until sampleCount) {
            val lo = pcm16[i * 2].toInt() and 0xFF
            val hi = pcm16[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            sum += s
        }
        val dc = (sum / sampleCount).toInt()

        var peak = 0
        for (i in 0 until sampleCount) {
            val lo = pcm16[i * 2].toInt() and 0xFF
            val hi = pcm16[i * 2 + 1].toInt()
            val centered = ((hi shl 8) or lo) - dc
            val a = kotlin.math.abs(centered)
            if (a > peak) peak = a
        }
        if (peak < 80) {
            runCatching { Log.i(TAG, "Audio below silence threshold (peak=$peak, samples=$sampleCount)") }
            return null
        }

        val targetPeak = 21_299f // ~65% of 32768
        val gain = if (peak < targetPeak) (targetPeak / peak.toFloat()).coerceAtMost(40f) else 1f
        runCatching { Log.i(TAG, "Normalized PCM16: samples=$sampleCount dc=$dc peak=$peak gain=${"%.2f".format(Locale.US, gain)}x") }

        if (dc == 0 && gain <= 1.01f) return pcm16

        val out = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val lo = pcm16[i * 2].toInt() and 0xFF
            val hi = pcm16[i * 2 + 1].toInt()
            val centered = ((hi shl 8) or lo) - dc
            val scaled = (centered * gain).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (scaled and 0xFF).toByte()
            out[i * 2 + 1] = ((scaled shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun resolveLocaleTag(languageHint: String): String = when (languageHint.lowercase().trim()) {
        "it" -> "it-IT"
        "en" -> "en-US"
        else -> {
            val def = Locale.getDefault()
            if (def.language.equals("it", ignoreCase = true)) "it-IT" else "en-US"
        }
    }

    private fun runPipeRecognition(
        context: Context,
        pcm16: ByteArray,
        localeTag: String,
        preferOnDevice: Boolean,
    ): Result {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse { err ->
            return Result(false, "", "STT audio pipe failed: ${err.message}")
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]

        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val resultRef = AtomicReference(Result(false, "", "Speech transcription timed out"))
        val partialRef = AtomicReference("")
        val recognizerRef = AtomicReference<SpeechRecognizer?>()

        fun complete(res: Result) {
            if (!finished.compareAndSet(false, true)) return
            resultRef.set(res)
            mainHandler.post {
                runCatching { recognizerRef.getAndSet(null)?.destroy() }
            }
            runCatching { readFd.close() }
            runCatching { writeFd.close() }
            latch.countDown()
        }

        // Stream leading silence + normalized PCM16 + 500ms trailing silence into the pipe and close EOF.
        val writerThread = Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                    // 160ms leading silence prevents clipping the opening phoneme while recognizer warms up.
                    out.write(ByteArray(5_120))
                    out.flush()
                    val chunk = 3200 // 100 ms of 16kHz 16-bit mono PCM
                    var off = 0
                    while (off < pcm16.size && !finished.get()) {
                        val len = (pcm16.size - off).coerceAtMost(chunk)
                        out.write(pcm16, off, len)
                        out.flush()
                        off += len
                        if (off < pcm16.size) Thread.sleep(20L)
                    }
                    // 500ms trailing silence so recognizer finalizes the last word before EOF.
                    val silence = ByteArray(16_000)
                    out.write(silence)
                    out.flush()
                }
            } catch (err: Throwable) {
                if (!finished.get()) Log.w(TAG, "STT pipe write ended: ${err.message}")
            }
        }, "RinglySttPipeWriter")

        mainHandler.post {
            try {
                val sr = if (preferOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
                recognizerRef.set(sr)

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        val partial = partialRef.get().trim()
                        if (partial.isNotEmpty() && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                            complete(Result(true, partial))
                        } else {
                            complete(Result(false, "", "STT error ${errorName(error)} ($error)"))
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = list?.firstOrNull()?.trim().orEmpty().ifEmpty { partialRef.get().trim() }
                        if (text.isNotEmpty()) {
                            complete(Result(true, text))
                        } else {
                            complete(Result(false, "", "No speech recognized"))
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (p.isNotEmpty()) partialRef.set(p)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    if (preferOnDevice) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                }

                sr.startListening(intent)
                writerThread.start()
            } catch (err: Throwable) {
                complete(Result(false, "", "STT init failed: ${err.message ?: err.javaClass.simpleName}"))
            }
        }

        val ok = latch.await(15, TimeUnit.SECONDS)
        if (!ok) {
            val partial = partialRef.get().trim()
            if (partial.isNotEmpty()) {
                complete(Result(true, partial))
            } else {
                complete(Result(false, "", "Phone Neural STT timed out"))
            }
        }
        return resultRef.get()
    }

    private fun errorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "NO_PERMISSION"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANG_UNSUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANG_UNAVAILABLE"
        else -> "CODE_$code"
    }
}
