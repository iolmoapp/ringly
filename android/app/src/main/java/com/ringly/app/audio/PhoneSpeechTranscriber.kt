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
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transcribes 16 kHz mono PCM16 audio (from Smart Ring Mic, Earbuds, or Phone) in real time
 * or one-shot mode using Android 13+ SpeechRecognizer EXTRA_AUDIO_SOURCE (Google on-device
 * neural STT first, seamlessly falling back to standard SpeechRecognizer) in Italian or English.
 */
object PhoneSpeechTranscriber {
    private const val TAG = "PhoneSpeechSTT"
    private const val SAMPLE_RATE = 16_000
    private const val CHUNK_BYTES = 3_200 // 100 ms of 16 kHz mono PCM16
    private const val TRAILING_SILENCE_BYTES = 12_800 // 400 ms trailing silence for clean endpointing
    private const val TIMEOUT_MS = 10_000L
    private const val FINALIZE_TIMEOUT_MS = 4_500L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val EOF_MARKER = ByteArray(0)

    fun resolveLanguageTag(voiceLanguage: String): String = when (voiceLanguage.trim().lowercase(Locale.US)) {
        "it" -> "it-IT"
        "en" -> "en-US"
        else -> {
            val sys = Locale.getDefault().language.lowercase(Locale.US)
            if (sys == "it") "it-IT" else "en-US"
        }
    }

    /**
     * Live streaming STT session: accepts PCM16 chunks in real time as the user holds the ring button,
     * emits live partial transcripts to [onPartial], and emits the final transcript to [onFinal]
     * shortly after [finishAudio] closes the audio pipe.
     */
    class LiveStreamSession(
        context: Context,
        voiceLanguage: String,
        private val onPartial: (String) -> Unit,
        private val onFinal: (transcript: String?, error: String?) -> Unit,
    ) {
        private val appCtx = context.applicationContext
        private val langTag = resolveLanguageTag(voiceLanguage)
        private val done = AtomicBoolean(false)
        private val audioFinished = AtomicBoolean(false)
        private val replayBuffer = ByteArrayOutputStream()
        private var queue = LinkedBlockingQueue<ByteArray>()
        private var recognizer: SpeechRecognizer? = null
        private var readPfd: ParcelFileDescriptor? = null
        private var writePfd: ParcelFileDescriptor? = null
        @Volatile private var bestPartial = ""
        @Volatile private var switchedToFallback = false

        private val finalizeTimeoutRunnable = Runnable {
            if (done.compareAndSet(false, true)) {
                cleanupResources()
                val text = bestPartial.trim()
                if (text.isNotEmpty()) {
                    onFinal(text, null)
                } else {
                    onFinal(null, "Live speech recognition timed out")
                }
            }
        }

        init {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                mainHandler.post { finishFinal(null, "Requires Android 13+ for live piped STT") }
            } else {
                val canOnDevice = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)
                startRecognizer(useOnDevice = canOnDevice)
            }
        }

        fun feedPcm(bytes: ByteArray, length: Int) {
            if (done.get() || audioFinished.get() || length <= 0) return
            val copy = if (bytes.size == length) bytes.copyOf() else bytes.copyOfRange(0, length)
            synchronized(replayBuffer) {
                if (replayBuffer.size() < 640_000) { // Cap replay cache at 20s
                    replayBuffer.write(copy)
                }
            }
            queue.offer(copy)
        }

        fun finishAudio() {
            if (!audioFinished.compareAndSet(false, true)) return
            if (done.get()) return
            queue.offer(ByteArray(TRAILING_SILENCE_BYTES))
            queue.offer(EOF_MARKER)
            mainHandler.removeCallbacks(finalizeTimeoutRunnable)
            mainHandler.postDelayed(finalizeTimeoutRunnable, FINALIZE_TIMEOUT_MS)
        }

        fun cancel() {
            audioFinished.set(true)
            if (done.compareAndSet(false, true)) {
                queue.offer(EOF_MARKER)
                mainHandler.post { cleanupResources() }
            }
        }

        private fun startRecognizer(useOnDevice: Boolean) {
            mainHandler.post {
                if (done.get()) return@post
                cleanupResources()
                try {
                    val sr = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx)
                    } else {
                        SpeechRecognizer.createSpeechRecognizer(appCtx)
                    }
                    recognizer = sr

                    val pipe = ParcelFileDescriptor.createPipe()
                    readPfd = pipe[0]
                    writePfd = pipe[1]
                    val freshQueue = LinkedBlockingQueue<ByteArray>()
                    synchronized(replayBuffer) {
                        val cached = replayBuffer.toByteArray()
                        if (cached.isNotEmpty()) freshQueue.offer(cached)
                    }
                    if (audioFinished.get()) {
                        freshQueue.offer(ByteArray(TRAILING_SILENCE_BYTES))
                        freshQueue.offer(EOF_MARKER)
                    }
                    queue = freshQueue

                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        if (useOnDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                        }
                    }

                    sr.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}

                        override fun onPartialResults(partialResults: Bundle?) {
                            if (done.get()) return
                            val candidate = partialResults
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()
                                .orEmpty()
                            if (candidate.isNotEmpty() && candidate != bestPartial) {
                                bestPartial = candidate
                                onPartial(candidate)
                            }
                        }

                        override fun onResults(results: Bundle?) {
                            val text = results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()
                                .orEmpty()
                                .ifBlank { bestPartial }
                            if (text.isNotBlank()) {
                                bestPartial = text
                                finishFinal(text, null)
                            } else if (useOnDevice && !switchedToFallback) {
                                switchedToFallback = true
                                Log.w(TAG, "On-device live STT returned empty -> retrying standard SpeechRecognizer")
                                startRecognizer(useOnDevice = false)
                            } else {
                                finishFinal(null, "Empty speech")
                            }
                        }

                        override fun onError(error: Int) {
                            if (done.get()) return
                            if (useOnDevice && !switchedToFallback && bestPartial.isBlank()) {
                                switchedToFallback = true
                                Log.w(TAG, "On-device live STT error ($error) -> switching to standard SpeechRecognizer")
                                startRecognizer(useOnDevice = false)
                                return
                            }
                            if (bestPartial.isNotBlank()) {
                                finishFinal(bestPartial, null)
                            } else {
                                finishFinal(null, "STT error ($error)")
                            }
                        }
                    })

                    sr.startListening(intent)

                    val outPfd = writePfd
                    val activeQueue = freshQueue
                    Thread({
                        try {
                            ParcelFileDescriptor.AutoCloseOutputStream(outPfd).use { out ->
                                while (!done.get()) {
                                    val chunk = activeQueue.take()
                                    if (chunk === EOF_MARKER || chunk.isEmpty()) break
                                    out.write(chunk)
                                    out.flush()
                                }
                            }
                        } catch (err: Throwable) {
                            Log.w(TAG, "Live STT pipe closed: ${err.message}")
                        }
                    }, "Ringly-LiveSttPipe").start()
                } catch (err: Throwable) {
                    if (useOnDevice && !switchedToFallback) {
                        switchedToFallback = true
                        startRecognizer(useOnDevice = false)
                    } else {
                        finishFinal(null, "Live STT init failed: ${err.message ?: err.javaClass.simpleName}")
                    }
                }
            }
        }

        private fun finishFinal(text: String?, err: String?) {
            if (!done.compareAndSet(false, true)) return
            mainHandler.post {
                mainHandler.removeCallbacks(finalizeTimeoutRunnable)
                queue.offer(EOF_MARKER)
                cleanupResources()
                onFinal(text?.trim()?.takeIf { it.isNotEmpty() }, err)
            }
        }

        private fun cleanupResources() {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { readPfd?.close() }
            readPfd = null
            runCatching { writePfd?.close() }
            writePfd = null
        }
    }

    fun startLiveStream(
        context: Context,
        voiceLanguage: String,
        onPartial: (String) -> Unit,
        onFinal: (transcript: String?, error: String?) -> Unit,
    ): LiveStreamSession = LiveStreamSession(context, voiceLanguage, onPartial, onFinal)

    fun transcribePcm16(
        context: Context,
        pcm16: ByteArray,
        voiceLanguage: String,
        onResult: (transcript: String?, error: String?) -> Unit,
    ) {
        if (pcm16.size < 1600) {
            mainHandler.post { onResult(null, "Audio too short") }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            mainHandler.post { onResult(null, "Requires Android 13+ for piped PCM speech recognition") }
            return
        }

        val appCtx = context.applicationContext
        val langTag = resolveLanguageTag(voiceLanguage)
        val canOnDevice = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)

        if (canOnDevice) {
            runAttempt(appCtx, pcm16, langTag, useOnDevice = true) { text, err ->
                if (!text.isNullOrBlank()) {
                    onResult(text, null)
                } else {
                    Log.w(TAG, "On-device STT failed ($err) — retrying with default SpeechRecognizer")
                    runAttempt(appCtx, pcm16, langTag, useOnDevice = false, onResult = onResult)
                }
            }
        } else {
            runAttempt(appCtx, pcm16, langTag, useOnDevice = false, onResult = onResult)
        }
    }

    private fun runAttempt(
        appCtx: Context,
        pcm16: ByteArray,
        langTag: String,
        useOnDevice: Boolean,
        onResult: (transcript: String?, error: String?) -> Unit,
    ) {
        mainHandler.post {
            val done = AtomicBoolean(false)
            var recognizer: SpeechRecognizer? = null
            var readPfd: ParcelFileDescriptor? = null
            var writePfd: ParcelFileDescriptor? = null
            var bestPartial = ""

            val timeoutRunnable = Runnable {
                if (done.compareAndSet(false, true)) {
                    runCatching { recognizer?.cancel() }
                    runCatching { recognizer?.destroy() }
                    runCatching { readPfd?.close() }
                    runCatching { writePfd?.close() }
                    if (bestPartial.isNotBlank()) {
                        onResult(bestPartial, null)
                    } else {
                        onResult(null, "Speech recognition timed out")
                    }
                }
            }

            fun finish(text: String?, err: String?) {
                if (!done.compareAndSet(false, true)) return
                mainHandler.removeCallbacks(timeoutRunnable)
                runCatching { recognizer?.destroy() }
                runCatching { readPfd?.close() }
                runCatching { writePfd?.close() }
                onResult(text?.trim()?.takeIf { it.isNotEmpty() }, err)
            }

            try {
                recognizer = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(appCtx)
                }

                val pipe = ParcelFileDescriptor.createPipe()
                readPfd = pipe[0]
                writePfd = pipe[1]

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    if (useOnDevice) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readPfd)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                    }
                }

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        val candidate = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (candidate.isNotEmpty()) bestPartial = candidate
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                            .ifBlank { bestPartial }
                        if (text.isNotBlank()) {
                            finish(text, null)
                        } else {
                            finish(null, "Empty speech")
                        }
                    }

                    override fun onError(error: Int) {
                        if (bestPartial.isNotBlank()) {
                            finish(bestPartial, null)
                        } else {
                            finish(null, "STT error ($error)")
                        }
                    }
                })

                mainHandler.postDelayed(timeoutRunnable, TIMEOUT_MS)
                recognizer.startListening(intent)

                val outPfd = writePfd
                Thread({
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(outPfd).use { out ->
                            var offset = 0
                            while (offset < pcm16.size && !done.get()) {
                                val len = minOf(CHUNK_BYTES, pcm16.size - offset)
                                out.write(pcm16, offset, len)
                                out.flush()
                                offset += len
                                if (offset < pcm16.size) Thread.sleep(10L)
                            }
                            if (!done.get()) {
                                out.write(ByteArray(TRAILING_SILENCE_BYTES))
                                out.flush()
                            }
                        }
                    } catch (err: Throwable) {
                        Log.w(TAG, "Pipe write ended: ${err.message}")
                    }
                }, "Ringly-SttPipe").start()
            } catch (err: Throwable) {
                finish(null, "STT init failed: ${err.message ?: err.javaClass.simpleName}")
            }
        }
    }
}
