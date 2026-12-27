package com.ringly.app.relay

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.ringly.app.config.PaseoAccountOption
import com.ringly.app.config.PaseoModelOption
import com.ringly.app.config.PaseoProjectOption
import com.ringly.app.config.ThinkingOption
import org.json.JSONObject

/**
 * Hosts Paseo's official @getpaseo/client + Noise NK E2EE Relay bundle inside a service-owned
 * headless Chromium WebView so pocket/screen-off PTT runs with full Relay E2EE.
 */
class PaseoRelayBridge(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onRelayState(state: String, detail: String)
        fun onPttStarted(turnId: String, transcript: String, status: String, error: String)
        fun onPttCompleted(
            turnId: String,
            status: String,
            transcript: String,
            replyText: String,
            spokenText: String,
            detectedLanguage: String,
            audioBase64: String,
            mimeType: String,
            durationMs: Int,
            error: String?,
        )

        fun onHealthSynced(json: String)
        fun onPaseoModels(
            defaultProvider: String,
            models: List<PaseoModelOption>,
            accounts: List<PaseoAccountOption>,
            projects: List<PaseoProjectOption>,
            skillslyInstalled: Boolean,
            mcpslyInstalled: Boolean,
        )
        fun onSkillsImportedFromPaseo(payloadJson: String)
        fun onMcpsImportedFromPaseo(payloadJson: String)
        fun onRemoteSettingsSynced(settingsJson: String, source: String)
        fun onRingCommand(command: String)
        fun onBridgeLog(level: String, message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var webView: WebView? = null
    private var pageReady = false
    private var pendingTarget: String? = null
    private var pendingClientId: String = "ringly-android"
    private val handledTurns = HashSet<String>()
    @Volatile private var connectedFlag = false

    fun isConnected(): Boolean = connectedFlag

    @SuppressLint("SetJavaScriptEnabled")
    fun initialize() {
        mainHandler.post {
            if (webView != null) return@post
            val wv = WebView(context.applicationContext)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
            }
            wv.addJavascriptInterface(JsCallbackBridge(), "AndroidBridge")
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    Log.d(TAG, "JS[${msg.messageLevel()}]: ${msg.message()}")
                    return true
                }
            }
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    Log.i(TAG, "Headless Paseo Relay bridge ready")
                    pendingTarget?.let { target ->
                        pendingTarget = null
                        evalConnect(target, pendingClientId)
                    }
                }
            }
            wv.loadUrl("file:///android_asset/paseo-bridge.html")
            webView = wv
        }
    }

    fun connect(pairingUrlOrEndpoint: String, clientId: String = "ringly-android") {
        val target = pairingUrlOrEndpoint.trim()
        if (target.isEmpty()) return
        mainHandler.post {
            pendingClientId = clientId
            if (!pageReady || webView == null) {
                pendingTarget = target
                initialize()
            } else {
                evalConnect(target, clientId)
            }
        }
    }

    fun disconnect() {
        connectedFlag = false
        mainHandler.post {
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.disconnect();", null)
        }
    }

    fun refreshModels() {
        mainHandler.post {
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.listModels();", null)
        }
    }

    fun importSkillsFromPaseo() {
        mainHandler.post {
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.importSkillsFromPaseo();", null)
        }
    }

    fun importMcpsFromPaseo() {
        mainHandler.post {
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.importMcpsFromPaseo();", null)
        }
    }

    fun pullSettings() {
        mainHandler.post {
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.pullSettings();", null)
        }
    }

    fun pushSettings(patchJson: String, updatedAt: Long, force: Boolean = false) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (!pageReady) return@post
            wv.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.pushSettings(${JSONObject.quote(patchJson)}, $updatedAt, ${if (force) "true" else "false"});",
                null,
            )
        }
    }

    fun submitPtt(
        audioBase64: String,
        format: String = "pcm16",
        sampleRate: Int = 16000,
        source: String = "phone_mic",
        textOverride: String = "",
        skipTts: Boolean = true,
        modelOverride: String = "",
        thinkingOverride: String = "",
        language: String = "",
        accountOverride: String = "",
    ) {
        acquireTurnWakeLock()
        mainHandler.post {
            val wv = webView
            if (wv == null || !pageReady) {
                listener.onPttStarted("", "", "error", "Paseo Relay bridge not ready")
                return@post
            }
            val js = buildString {
                append("window.RinglyBridge.submitPtt(")
                append(JSONObject.quote(audioBase64)).append(",")
                append(JSONObject.quote(format)).append(",")
                append(sampleRate).append(",")
                append(JSONObject.quote(source)).append(",")
                append(JSONObject.quote(textOverride)).append(",")
                append(if (skipTts) "true" else "false").append(",")
                append(JSONObject.quote(modelOverride)).append(",")
                append(JSONObject.quote(thinkingOverride)).append(",")
                append(JSONObject.quote(language)).append(",")
                append(JSONObject.quote(accountOverride))
                append(");")
            }
            wv.evaluateJavascript(js, null)
        }
    }

    fun syncHealth(payloadJson: String) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (!pageReady) return@post
            wv.evaluateJavascript("window.RinglyBridge.syncHealth(${JSONObject.quote(payloadJson)});", null)
        }
    }

    fun release() {
        releaseTurnWakeLock()
        connectedFlag = false
        mainHandler.post {
            runCatching { webView?.destroy() }
            webView = null
            pageReady = false
        }
    }

    private fun evalConnect(target: String, clientId: String) {
        val js = "window.RinglyBridge.connect(${JSONObject.quote(target)}, ${JSONObject.quote(clientId)});"
        webView?.evaluateJavascript(js, null)
    }

    private fun acquireTurnWakeLock() {
        releaseTurnWakeLock()
        runCatching {
            val wl = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ringly:PttTurn")
            wl.setReferenceCounted(false)
            wl.acquire(90_000L)
            wakeLock = wl
        }
    }

    private fun releaseTurnWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private inner class JsCallbackBridge {
        @JavascriptInterface
        fun onConnectionState(state: String, detail: String) {
            connectedFlag = (state == "connected")
            listener.onRelayState(state, detail)
        }

        @JavascriptInterface
        fun onPttStarted(turnId: String, transcript: String, status: String, error: String) {
            if (status != "pending") releaseTurnWakeLock()
            listener.onPttStarted(turnId, transcript, status, error)
        }

        @JavascriptInterface
        fun onPttCompleted(payloadJson: String) {
            releaseTurnWakeLock()
            runCatching {
                val ev = JSONObject(payloadJson)
                val turn = ev.optJSONObject("turn") ?: JSONObject()
                val turnId = turn.optString("turnId", "")
                synchronized(handledTurns) {
                    if (turnId.isNotEmpty() && !handledTurns.add(turnId)) return
                    if (handledTurns.size > 60) handledTurns.clear()
                }
                val reply = turn.optString("replyText", "")
                val spoken = turn.optString("spokenText", reply).ifBlank { reply }
                val lang = ev.optString("detectedLanguage", "en").ifBlank { "en" }
                listener.onPttCompleted(
                    turnId = turnId,
                    status = turn.optString("status", "ok"),
                    transcript = turn.optString("transcript", ""),
                    replyText = reply,
                    spokenText = spoken,
                    detectedLanguage = lang,
                    audioBase64 = ev.optString("audioBase64", ""),
                    mimeType = ev.optString("mimeType", "audio/wav"),
                    durationMs = ev.optInt("durationMs", 0),
                    error = if (turn.isNull("error")) null else turn.optString("error", "").ifBlank { null },
                )
            }.onFailure { err ->
                Log.e(TAG, "Failed parsing ptt_completed JSON", err)
            }
        }

        @JavascriptInterface
        fun onHealthSynced(payloadJson: String) {
            listener.onHealthSynced(payloadJson)
        }

        @JavascriptInterface
        fun onPaseoModels(payloadJson: String) {
            runCatching {
                val root = JSONObject(payloadJson)
                val defaultProv = root.optString("defaultProvider", "auto")
                val arr = root.optJSONArray("models")
                val list = ArrayList<PaseoModelOption>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id", "")
                        if (id.isBlank()) continue
                        val tArr = o.optJSONArray("thinkingOptions")
                        val tOpts = ArrayList<ThinkingOption>()
                        if (tArr != null) {
                            for (j in 0 until tArr.length()) {
                                val to = tArr.optJSONObject(j) ?: continue
                                val tid = to.optString("id", "")
                                if (tid.isNotBlank()) {
                                    tOpts.add(ThinkingOption(tid, to.optString("label", tid)))
                                }
                            }
                        }
                        list.add(
                            PaseoModelOption(
                                id = id,
                                label = o.optString("label", id),
                                provider = o.optString("provider", ""),
                                thinkingOptions = tOpts,
                                defaultThinkingOptionId = o.optString("defaultThinkingOptionId", ""),
                            ),
                        )
                    }
                }
                val accArr = root.optJSONArray("accounts")
                val accounts = ArrayList<PaseoAccountOption>()
                if (accArr != null) {
                    for (i in 0 until accArr.length()) {
                        val ao = accArr.optJSONObject(i) ?: continue
                        val aid = ao.optString("id", "")
                        if (aid.isBlank()) continue
                        accounts.add(
                            PaseoAccountOption(
                                id = aid,
                                label = ao.optString("label", aid),
                                email = ao.optString("email", ""),
                                isDefaultAgy = ao.optBoolean("isDefaultAgy", false),
                                isDefaultWeb = ao.optBoolean("isDefaultWeb", false),
                            ),
                        )
                    }
                }
                val projArr = root.optJSONArray("projects")
                val projects = ArrayList<PaseoProjectOption>()
                if (projArr != null) {
                    for (i in 0 until projArr.length()) {
                        val po = projArr.optJSONObject(i) ?: continue
                        val pPath = po.optString("path", "").trim()
                        if (pPath.isBlank()) continue
                        projects.add(
                            PaseoProjectOption(
                                id = po.optString("id", pPath),
                                name = po.optString("name", pPath),
                                path = pPath,
                            ),
                        )
                    }
                }
                val skillslyInstalled = root.optBoolean("skillslyInstalled", false)
                val mcpslyInstalled = root.optBoolean("mcpslyInstalled", false)
                listener.onPaseoModels(defaultProv, list, accounts, projects, skillslyInstalled, mcpslyInstalled)
            }.onFailure { err ->
                Log.w(TAG, "Failed parsing Paseo models JSON: ${err.message}")
            }
        }

        @JavascriptInterface
        fun onSkillsImportedFromPaseo(payloadJson: String) {
            listener.onSkillsImportedFromPaseo(payloadJson)
        }

        @JavascriptInterface
        fun onMcpsImportedFromPaseo(payloadJson: String) {
            listener.onMcpsImportedFromPaseo(payloadJson)
        }

        @JavascriptInterface
        fun onRemoteSettingsSynced(payloadJson: String, source: String) {
            listener.onRemoteSettingsSynced(payloadJson, source)
        }

        @JavascriptInterface
        fun onRingCommand(command: String) {
            listener.onRingCommand(command)
        }

        @JavascriptInterface
        fun onLog(level: String, message: String) {
            Log.i(TAG, "[$level] $message")
            listener.onBridgeLog(level, message)
        }
    }

    companion object {
        private const val TAG = "PaseoRelayBridge"
    }
}
