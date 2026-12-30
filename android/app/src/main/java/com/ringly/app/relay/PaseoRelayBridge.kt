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
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.ringly.app.config.PaseoAccountOption
import com.ringly.app.config.PaseoModelOption
import com.ringly.app.config.PaseoProjectOption
import com.ringly.app.config.PermissionModeOption
import com.ringly.app.config.ThinkingOption
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Hosts Paseo's official @getpaseo/client + Noise NK E2EE Relay bundle inside a single
 * service-owned headless Chromium WebView supporting SIMULTANEOUS multi-host connections.
 *
 * Served from a virtual `http://127.0.0.1:6767/__ringly_bridge__/` origin intercepted locally
 * from APK assets so Chromium sends `Origin: http://127.0.0.1:6767` (same-origin with the
 * embedded local Paseo daemon — avoiding HTTP 403 `Origin not allowed` — while also permitting
 * `wss://relay.paseo.sh` and direct LAN `ws://` hosts without mixed-content blocking).
 */
class PaseoRelayBridge(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onRelayState(
            hostId: String,
            state: String,
            detail: String,
            serverHostname: String,
            serverId: String,
        )

        fun onPttStarted(hostId: String, turnId: String, transcript: String, status: String, error: String)
        fun onPttCompleted(
            hostId: String,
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

        fun onHealthSynced(hostId: String, json: String)
        fun onPaseoModels(
            hostId: String,
            defaultProvider: String,
            models: List<PaseoModelOption>,
            providerModes: Map<String, List<PermissionModeOption>>,
            accounts: List<PaseoAccountOption>,
            projects: List<PaseoProjectOption>,
            hasServerStt: Boolean,
            hasServerTts: Boolean,
        )

        fun onRemoteSettingsSynced(hostId: String, settingsJson: String, source: String)
        fun onRingCommand(hostId: String, command: String)
        fun onBridgeLog(hostId: String, level: String, message: String)
    }

    private data class PendingConnect(
        val target: String,
        val clientId: String,
        val password: String,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var webView: WebView? = null
    private var pageReady = false
    private val pendingConnects = LinkedHashMap<String, PendingConnect>()
    private val handledTurns = HashSet<String>()
    private val connectedHosts = ConcurrentHashMap.newKeySet<String>()

    fun isConnected(hostId: String): Boolean = connectedHosts.contains(hostId)
    fun hasAnyConnected(): Boolean = connectedHosts.isNotEmpty()
    fun connectedHostIds(): List<String> = connectedHosts.toList()

    @SuppressLint("SetJavaScriptEnabled")
    fun initialize() {
        mainHandler.post {
            if (webView != null) return@post
            val wv = WebView(context.applicationContext)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
            }
            wv.addJavascriptInterface(JsCallbackBridge(), "AndroidBridge")
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    Log.d(TAG, "JS[${msg.messageLevel()}]: ${msg.message()}")
                    return true
                }
            }
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == 6767) {
                        return when (uri.path) {
                            BRIDGE_HTML_PATH -> runCatching {
                                WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    context.assets.open("paseo-bridge.html"),
                                )
                            }.getOrNull()
                            BRIDGE_JS_PATH -> runCatching {
                                WebResourceResponse(
                                    "application/javascript",
                                    "UTF-8",
                                    context.assets.open("paseo-bridge.js"),
                                )
                            }.getOrNull()
                            else -> null
                        }
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    Log.i(TAG, "Headless multi-host Paseo bridge ready ($url)")
                    val queued = pendingConnects.entries.toList()
                    pendingConnects.clear()
                    for ((hostId, req) in queued) {
                        evalConnect(hostId, req.target, req.clientId, req.password)
                    }
                }
            }
            wv.loadUrl(BRIDGE_VIRTUAL_URL)
            webView = wv
        }
    }

    fun connect(
        hostId: String,
        pairingUrlOrEndpoint: String,
        clientId: String = "ringly-android",
        password: String = "",
    ) {
        val target = pairingUrlOrEndpoint.trim()
        if (hostId.isBlank() || target.isEmpty()) return
        mainHandler.post {
            if (!pageReady || webView == null) {
                pendingConnects[hostId] = PendingConnect(target, clientId, password)
                initialize()
            } else {
                evalConnect(hostId, target, clientId, password)
            }
        }
    }

    fun disconnect(hostId: String) {
        connectedHosts.remove(hostId)
        mainHandler.post {
            pendingConnects.remove(hostId)
            webView?.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.disconnect(${JSONObject.quote(hostId)});",
                null,
            )
        }
    }

    fun disconnectAll() {
        connectedHosts.clear()
        mainHandler.post {
            pendingConnects.clear()
            webView?.evaluateJavascript("window.RinglyBridge && window.RinglyBridge.disconnectAll();", null)
        }
    }

    fun refreshModels(hostId: String) {
        mainHandler.post {
            webView?.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.listModels(${JSONObject.quote(hostId)});",
                null,
            )
        }
    }

    fun pullSettings(hostId: String) {
        mainHandler.post {
            webView?.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.pullSettings(${JSONObject.quote(hostId)});",
                null,
            )
        }
    }

    fun pushSettings(hostId: String, patchJson: String, updatedAt: Long, force: Boolean = false) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (!pageReady) return@post
            wv.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.pushSettings(${JSONObject.quote(hostId)}, ${JSONObject.quote(patchJson)}, $updatedAt, ${if (force) "true" else "false"});",
                null,
            )
        }
    }

    fun submitPtt(
        hostId: String,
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
        modeOverride: String = "",
    ) {
        acquireTurnWakeLock()
        mainHandler.post {
            val wv = webView
            if (wv == null || !pageReady) {
                listener.onPttStarted(hostId, "", "", "error", "Paseo bridge not ready")
                return@post
            }
            val js = buildString {
                append("window.RinglyBridge.submitPtt(")
                append(JSONObject.quote(hostId)).append(",")
                append(JSONObject.quote(audioBase64)).append(",")
                append(JSONObject.quote(format)).append(",")
                append(sampleRate).append(",")
                append(JSONObject.quote(source)).append(",")
                append(JSONObject.quote(textOverride)).append(",")
                append(if (skipTts) "true" else "false").append(",")
                append(JSONObject.quote(modelOverride)).append(",")
                append(JSONObject.quote(thinkingOverride)).append(",")
                append(JSONObject.quote(language)).append(",")
                append(JSONObject.quote(accountOverride)).append(",")
                append(JSONObject.quote(modeOverride))
                append(");")
            }
            wv.evaluateJavascript(js, null)
        }
    }

    fun syncHealth(hostId: String, payloadJson: String) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (!pageReady) return@post
            wv.evaluateJavascript(
                "window.RinglyBridge && window.RinglyBridge.syncHealth(${JSONObject.quote(hostId)}, ${JSONObject.quote(payloadJson)});",
                null,
            )
        }
    }

    fun release() {
        releaseTurnWakeLock()
        connectedHosts.clear()
        mainHandler.post {
            pendingConnects.clear()
            runCatching { webView?.destroy() }
            webView = null
            pageReady = false
        }
    }

    private fun evalConnect(hostId: String, target: String, clientId: String, password: String) {
        val js = "window.RinglyBridge.connect(${JSONObject.quote(hostId)}, ${JSONObject.quote(target)}, ${JSONObject.quote(clientId)}, ${JSONObject.quote(password)});"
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
        fun onConnectionState(
            hostId: String,
            state: String,
            detail: String,
            serverHostname: String,
            serverId: String,
        ) {
            if (state == "connected") {
                connectedHosts.add(hostId)
            } else {
                connectedHosts.remove(hostId)
            }
            listener.onRelayState(hostId, state, detail, serverHostname, serverId)
        }

        @JavascriptInterface
        fun onPttStarted(hostId: String, turnId: String, transcript: String, status: String, error: String) {
            if (status != "pending") releaseTurnWakeLock()
            listener.onPttStarted(hostId, turnId, transcript, status, error)
        }

        @JavascriptInterface
        fun onPttCompleted(hostId: String, payloadJson: String) {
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
                    hostId = hostId,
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
                Log.e(TAG, "Failed parsing ptt_completed JSON ($hostId)", err)
            }
        }

        @JavascriptInterface
        fun onHealthSynced(hostId: String, payloadJson: String) {
            listener.onHealthSynced(hostId, payloadJson)
        }

        @JavascriptInterface
        fun onPaseoModels(hostId: String, payloadJson: String) {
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
                        val mArr = o.optJSONArray("modeOptions")
                        val mOpts = ArrayList<PermissionModeOption>()
                        if (mArr != null) {
                            for (j in 0 until mArr.length()) {
                                val mo = mArr.optJSONObject(j) ?: continue
                                val mid = mo.optString("id", "")
                                if (mid.isNotBlank()) {
                                    mOpts.add(
                                        PermissionModeOption(
                                            id = mid,
                                            label = mo.optString("label", mid),
                                            isFullAccess = mo.optBoolean("isFullAccess", mid == "full_access"),
                                        ),
                                    )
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
                                modeOptions = mOpts,
                            ),
                        )
                    }
                }
                val pmMap = HashMap<String, List<PermissionModeOption>>()
                val pmObj = root.optJSONObject("providerModes")
                if (pmObj != null) {
                    val keys = pmObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val arrModes = pmObj.optJSONArray(k) ?: continue
                        val opts = ArrayList<PermissionModeOption>()
                        for (j in 0 until arrModes.length()) {
                            val mo = arrModes.optJSONObject(j) ?: continue
                            val mid = mo.optString("id", "")
                            if (mid.isNotBlank()) {
                                opts.add(
                                    PermissionModeOption(
                                        id = mid,
                                        label = mo.optString("label", mid),
                                        isFullAccess = mo.optBoolean("isFullAccess", mid == "full_access"),
                                    ),
                                )
                            }
                        }
                        if (opts.isNotEmpty()) pmMap[k.lowercase()] = opts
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
                val hasServerStt = if (root.has("hasServerStt")) root.optBoolean("hasServerStt", true) else true
                val hasServerTts = if (root.has("hasServerTts")) root.optBoolean("hasServerTts", true) else true
                listener.onPaseoModels(hostId, defaultProv, list, pmMap, accounts, projects, hasServerStt, hasServerTts)
            }.onFailure { err ->
                Log.w(TAG, "Failed parsing Paseo models JSON ($hostId): ${err.message}")
            }
        }

        @JavascriptInterface
        fun onRemoteSettingsSynced(hostId: String, payloadJson: String, source: String) {
            listener.onRemoteSettingsSynced(hostId, payloadJson, source)
        }

        @JavascriptInterface
        fun onRingCommand(hostId: String, command: String) {
            listener.onRingCommand(hostId, command)
        }

        @JavascriptInterface
        fun onLog(hostId: String, level: String, message: String) {
            Log.i(TAG, "[$hostId/$level] $message")
            listener.onBridgeLog(hostId, level, message)
        }
    }

    companion object {
        private const val TAG = "PaseoRelayBridge"
        const val BRIDGE_HTML_PATH = "/__ringly_bridge__/paseo-bridge.html"
        const val BRIDGE_JS_PATH = "/__ringly_bridge__/paseo-bridge.js"
        const val BRIDGE_VIRTUAL_URL = "http://127.0.0.1:6767$BRIDGE_HTML_PATH"
    }
}
