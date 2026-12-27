package com.ringly.app.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager

/**
 * Invisible 0-animation trampoline activity that summons the system digital assistant
 * (Gemini floating overlay) via the public Android SDK Activity.showAssist(Bundle) API,
 * allowing instant launches from background services, ring button presses, and lock screen.
 */
class AssistantTrampolineActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var attemptStarted = false
    private var assistSucceeded = false
    private var deadlineMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )
    }

    override fun onResume() {
        super.onResume()
        if (attemptStarted) return
        attemptStarted = true
        deadlineMs = SystemClock.uptimeMillis() + RETRY_TIMEOUT_MS
        handler.postDelayed({ tryShowAssist() }, INITIAL_DELAY_MS)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !assistSucceeded) {
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed({ tryShowAssist() }, 25L)
        }
    }

    private fun tryShowAssist() {
        if (isFinishing || isDestroyed || assistSucceeded) return
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_VOICE
        val bundle = when (mode) {
            MODE_NULL -> null
            MODE_POWER -> buildPowerLongPressBundle(packageName)
            else -> buildVoiceAssistBundle(packageName)
        }
        val ok = runCatching { showAssist(bundle) }.getOrElse { err ->
            Log.w(TAG, "showAssist($mode) threw ${err.javaClass.simpleName}: ${err.message}")
            false
        }
        if (ok) {
            assistSucceeded = true
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val delayMs = if (km?.isKeyguardLocked == true) FINISH_DELAY_LOCKED_MS else FINISH_DELAY_MS
            // Delay finish briefly so ActivityTaskManager completes VoiceInteraction handoff.
            handler.postDelayed({ finishSilently() }, delayMs)
        } else if (SystemClock.uptimeMillis() < deadlineMs) {
            handler.postDelayed({ tryShowAssist() }, RETRY_INTERVAL_MS)
        } else {
            runCatching {
                startActivity(Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            finishSilently()
        }
    }

    private fun finishSilently() {
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RinglyAssistTrampoline"
        const val EXTRA_MODE = "extra_mode"
        const val MODE_NULL = "null"
        const val MODE_VOICE = "voice"
        const val MODE_POWER = "power"

        private const val INITIAL_DELAY_MS = 60L
        private const val RETRY_INTERVAL_MS = 35L
        private const val RETRY_TIMEOUT_MS = 1200L
        private const val FINISH_DELAY_MS = 220L
        private const val FINISH_DELAY_LOCKED_MS = 800L

        fun buildVoiceAssistBundle(pkg: String): Bundle = Bundle().apply {
            putBoolean(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false)
            putBoolean("android.intent.extra.ASSIST_INPUT_HINT_KEYBOARD", false)
            putBoolean("android.intent.extra.ASSIST_INPUT_HINT_VOICE", true)
            putBoolean("com.google.android.apps.gsa.shared.util.extra.VOICE_SEARCH", true)
            putBoolean("com.google.android.apps.gsa.staticplugins.opa.EXTRA_OPEN_MIC", true)
            putBoolean("com.google.android.apps.gsa.opa.EXTRA_OPEN_MIC", true)
            putBoolean("hands_free", true)
            putBoolean("open_mic", true)
            putBoolean("is_voice_search", true)
            putInt("invocation_type", 1)
            putLong("invocation_time_ms", SystemClock.elapsedRealtime())
            putString("source", "voice_button")
            putString(Intent.EXTRA_ASSIST_PACKAGE, pkg)
        }

        fun buildPowerLongPressBundle(pkg: String): Bundle = Bundle().apply {
            putBoolean(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false)
            putInt("invocation_type", 6)
            putLong("invocation_time_ms", SystemClock.elapsedRealtime())
            putString(Intent.EXTRA_ASSIST_PACKAGE, pkg)
        }
    }
}
