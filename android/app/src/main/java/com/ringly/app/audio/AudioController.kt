package com.ringly.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import com.ringly.app.ble.OpusFrameDecoder
import com.ringly.app.config.SpeakPolicy
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles dual-mic capture (SR116 Opus + earbuds/phone PCM16), AudioFocus-aware playback,
 * on-device Italian/English Neural TTS, earbuds detection, and global media transport keys.
 */
class AudioController(private val context: Context) {
    enum class MicMode { RING_MIC, PHONE_MIC }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val opusDecoder = OpusFrameDecoder()
    private val ringPcmBuffer = ByteArrayOutputStream()
    private val phonePcmBuffer = ByteArrayOutputStream()
    private val recordingPhone = AtomicBoolean(false)
    private var phoneRecordThread: Thread? = null
    private var ringFrameCount = 0
    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var pendingSpeech: Pair<String, String>? = null
    private var onTtsComplete: (() -> Unit)? = null
    @Volatile private var livePcmListener: ((ByteArray, Int) -> Unit)? = null

    fun setLivePcmListener(listener: ((ByteArray, Int) -> Unit)?) {
        livePcmListener = listener
    }

    /** Stops active playback and clears any stale Ringly BT SCO lock before handing off to Android's Assistant Audio. */
    fun prepareSystemMicPreference(preferEarbuds: Boolean) {
        stopPlayback()
        if (!preferEarbuds) {
            clearBluetoothScoMic()
        }
    }

    init {
        initTextToSpeech()
    }

    private fun initTextToSpeech(preferGoogle: Boolean = true) {
        runCatching {
            val listener = TextToSpeech.OnInitListener { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setAudioAttributes(speechAudioAttributes())
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            abandonAudioFocus()
                            onTtsComplete?.invoke()
                            onTtsComplete = null
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            abandonAudioFocus()
                            onTtsComplete?.invoke()
                            onTtsComplete = null
                        }
                    })
                    pendingSpeech?.let { (text, lang) ->
                        pendingSpeech = null
                        speakText(text, lang)
                    }
                } else if (preferGoogle) {
                    Log.w(TAG, "Google Neural TTS init failed ($status), falling back to default engine")
                    tts = null
                    initTextToSpeech(preferGoogle = false)
                } else {
                    Log.w(TAG, "TextToSpeech init failed: status=$status")
                }
            }
            val googleInstalled = preferGoogle && runCatching {
                context.packageManager.getPackageInfo(GOOGLE_TTS_PACKAGE, 0)
                true
            }.getOrDefault(false)
            tts = if (googleInstalled) {
                TextToSpeech(context.applicationContext, listener, GOOGLE_TTS_PACKAGE)
            } else {
                TextToSpeech(context.applicationContext, listener)
            }
        }.onFailure {
            Log.w(TAG, "TextToSpeech unavailable: ${it.message}")
        }
    }

    private fun speechAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    /** Checks output audio devices (earbuds/headsets) for voice reply routing. */
    fun isEarbudsOrHeadsetConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                (Build.VERSION.SDK_INT >= 31 &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
    }

    /** Verifies connected earbuds/headset actually expose an input microphone (excludes A2DP-only speakers). */
    fun hasEarbudsWithMic(): Boolean {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val hasInputMic = inputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                (Build.VERSION.SDK_INT >= 31 && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        if (hasInputMic) return true
        if (Build.VERSION.SDK_INT >= 31) {
            return audioManager.availableCommunicationDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        }
        return false
    }

    fun shouldSpeak(policy: SpeakPolicy): Boolean = when (policy) {
        SpeakPolicy.ALWAYS -> true
        SpeakPolicy.EARBUDS_ONLY -> isEarbudsOrHeadsetConnected()
        SpeakPolicy.NEVER -> false
    }

    fun dispatchMediaKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0))
    }

    fun playToneStart() = playTone(ToneGenerator.TONE_PROP_BEEP, 75)
    fun playToneStop() = playTone(ToneGenerator.TONE_PROP_ACK, 85)
    fun playToneError() = playTone(ToneGenerator.TONE_PROP_NACK, 160)
    fun playToneTap() = playTone(ToneGenerator.TONE_PROP_BEEP2, 55)

    private fun playTone(tone: Int, durationMs: Int) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 50)
            tg.startTone(tone, durationMs)
            Thread {
                Thread.sleep(durationMs + 60L)
                runCatching { tg.release() }
            }.start()
        } catch (_: Throwable) {
        }
    }

    // --- Ring onboard mic (40-byte Opus frames -> 16 kHz mono PCM16) ---

    @Synchronized
    fun beginRingMicCapture() {
        ringPcmBuffer.reset()
        ringFrameCount = 0
        runCatching { opusDecoder.start() }.onFailure { Log.e(TAG, "Opus start failed", it) }
    }

    @Synchronized
    fun appendRingOpusFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        ringFrameCount += frames.size
        val pcm = runCatching { opusDecoder.decodeFrames(frames) }.getOrNull()
        if (pcm != null && pcm.isNotEmpty()) {
            ringPcmBuffer.write(pcm)
            livePcmListener?.invoke(pcm, pcm.size)
        }
    }

    @Synchronized
    fun getRingFrameCount(): Int = ringFrameCount

    @Synchronized
    fun finishRingMicCapture(): ByteArray {
        val tail = runCatching { opusDecoder.flush() }.getOrNull()
        if (tail != null && tail.isNotEmpty()) {
            ringPcmBuffer.write(tail)
            livePcmListener?.invoke(tail, tail.size)
        }
        opusDecoder.release()
        val data = ringPcmBuffer.toByteArray()
        ringPcmBuffer.reset()
        return data
    }

    // --- Phone / Bluetooth Earbuds mic (16 kHz mono PCM16) ---

    @SuppressLint("MissingPermission")
    fun beginPhoneMicCapture(preferEarbudsMic: Boolean = true) {
        if (recordingPhone.getAndSet(true)) return
        phonePcmBuffer.reset()
        if (preferEarbudsMic) {
            enableBluetoothScoMicIfAvailable()
        } else {
            clearBluetoothScoMic()
        }

        val minBuf = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)

        val source = if (preferEarbudsMic) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val recorder = AudioRecord(
            source,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2,
        )

        if (!preferEarbudsMic) {
            val builtIn = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            if (builtIn != null) {
                runCatching { recorder.preferredDevice = builtIn }
            }
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            recordingPhone.set(false)
            clearBluetoothScoMic()
            recorder.release()
            return
        }

        recorder.startRecording()
        phoneRecordThread = Thread({
            val chunk = ByteArray(1600)
            try {
                while (recordingPhone.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        synchronized(phonePcmBuffer) {
                            phonePcmBuffer.write(chunk, 0, read)
                        }
                        livePcmListener?.invoke(chunk.copyOf(read), read)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Phone record loop ended: ${t.message}")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                clearBluetoothScoMic()
            }
        }, "RinglyAudioRecord").also { it.start() }
    }

    fun finishPhoneMicCapture(): ByteArray {
        recordingPhone.set(false)
        runCatching { phoneRecordThread?.join(600) }
        phoneRecordThread = null
        synchronized(phonePcmBuffer) {
            val data = phonePcmBuffer.toByteArray()
            phonePcmBuffer.reset()
            return data
        }
    }

    private fun enableBluetoothScoMicIfAvailable() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val btMic = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btMic != null) {
                    audioManager.setCommunicationDevice(btMic)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not route BT communication mic: ${t.message}")
        }
    }

    private fun clearBluetoothScoMic() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                audioManager.clearCommunicationDevice()
            }
        } catch (_: Throwable) {
        }
    }

    private fun requestSpeechFocus() {
        abandonAudioFocus()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes())
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    // --- Fast on-device Italian/English Neural TTS ---

    fun speakText(text: String, language: String = "en", onComplete: () -> Unit = {}) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onComplete()
            return
        }
        stopPlayback()
        val engine = tts
        if (engine == null || !ttsReady) {
            pendingSpeech = clean to language
            onTtsComplete = onComplete
            if (engine == null) initTextToSpeech()
            return
        }

        val locale = if (language.lowercase().startsWith("it")) Locale.ITALIAN else Locale.US
        val langResult = engine.setLanguage(locale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.w(TAG, "Locale $locale missing/unsupported (code=$langResult), falling back to default")
            engine.setLanguage(Locale.getDefault())
        } else {
            // Prefer the highest-quality local neural voice for IT/EN when Google Neural TTS exposes voices.
            runCatching {
                val bestVoice = engine.voices
                    ?.filter { !it.isNetworkConnectionRequired && it.locale?.language.equals(locale.language, ignoreCase = true) }
                    ?.maxByOrNull { it.quality }
                if (bestVoice != null) engine.voice = bestVoice
            }
        }
        engine.setSpeechRate(1.05f)
        requestSpeechFocus()
        onTtsComplete = onComplete
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        val uid = "ringly_${UUID.randomUUID()}"
        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uid)
    }

    // --- Server WAV/MP3 playback with AudioFocus ducking ---

    fun playBase64Audio(base64: String, mimeType: String, onComplete: () -> Unit = {}) {
        stopPlayback()
        if (base64.isBlank()) {
            onComplete()
            return
        }
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val ext = if (mimeType.contains("mpeg") || mimeType.contains("mp3")) "mp3" else "wav"
            val tmp = File(context.cacheDir, "ringly_reply_${System.currentTimeMillis()}.$ext")
            tmp.writeBytes(bytes)

            val attrs = speechAudioAttributes()
            requestSpeechFocus()

            val mp = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(tmp.absolutePath)
                setOnCompletionListener {
                    stopPlayback()
                    runCatching { tmp.delete() }
                    onComplete()
                }
                setOnErrorListener { _, _, _ ->
                    stopPlayback()
                    runCatching { tmp.delete() }
                    onComplete()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
        } catch (t: Throwable) {
            Log.e(TAG, "Playback failed", t)
            stopPlayback()
            onComplete()
        }
    }

    fun stopPlayback() {
        runCatching { tts?.stop() }
        onTtsComplete = null
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        abandonAudioFocus()
    }

    fun release() {
        finishPhoneMicCapture()
        opusDecoder.release()
        stopPlayback()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    companion object {
        private const val TAG = "AudioController"
        private const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
    }
}
