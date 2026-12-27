package com.ringly.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ringly.app.ai.GemWebClient
import com.ringly.app.service.RingForegroundService

/**
 * In-app Google sign-in screen for standalone Gemini Assistant on the phone.
 * Opens https://gemini.google.com/app (or Google AddSession for extra accounts),
 * captures session cookies directly from Android's CookieManager into Android Keystore
 * AES256-GCM, and never touches Paseo.
 */
class GemLoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private var captured = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val addExtraAccount = intent.getBooleanExtra(EXTRA_ADD_ACCOUNT, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050C0B"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#081412"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val btnCancel = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#87A6A0"))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        }

        tvStatus = TextView(this).apply {
            text = if (addExtraAccount) "Add Google Account" else "Sign in to Gemini"
            textSize = 14.5f
            setTextColor(Color.parseColor("#F0FAF7"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnCapture = Button(this).apply {
            text = "Save Session"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#04120F"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#22D37A"))
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { tryCaptureCookies(manual = true) }
        }

        topBar.addView(btnCancel)
        topBar.addView(tvStatus)
        topBar.addView(btnCapture)
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportMultipleWindows(false)
                // Standard mobile Chrome UA (without "; wv") so accounts.google.com accepts sign-in.
                userAgentString = MOBILE_CHROME_UA
            }
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val cur = url.orEmpty()
                    if (cur.startsWith("https://gemini.google.com/")) {
                        tvStatus.text = "Signed in — saving session…"
                        tryCaptureCookies(manual = false, currentUrl = cur)
                    } else if (cur.contains("accounts.google.com")) {
                        tvStatus.text = "Sign in with Google"
                    }
                }
            }
        }

        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        val startUrl = if (addExtraAccount) {
            "https://accounts.google.com/AddSession?continue=https%3A%2F%2Fgemini.google.com%2Fapp"
        } else {
            "https://gemini.google.com/app"
        }
        webView.loadUrl(startUrl)
    }

    private fun tryCaptureCookies(manual: Boolean, currentUrl: String = webView.url.orEmpty()) {
        if (captured) return
        val cm = CookieManager.getInstance()
        cm.flush()

        val merged = LinkedHashMap<String, String>()
        for (domain in listOf("https://google.com", "https://accounts.google.com", "https://gemini.google.com")) {
            val raw = cm.getCookie(domain).orEmpty()
            for ((k, v) in GemWebClient.parseCookieHeader(raw)) {
                merged[k] = v
            }
        }
        val cookieHeader = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (!GemWebClient.hasSigningCookies(cookieHeader)) {
            if (manual) {
                Toast.makeText(this, "Finish signing into Gemini first, then tap Save Session", Toast.LENGTH_SHORT).show()
            }
            return
        }

        captured = true
        val slot = GemWebClient.extractAuthuserFromRawInput(currentUrl) ?: "0"
        RingForegroundService.instance?.importLocalGemCookie(cookieHeader, slotOverride = slot)
        Toast.makeText(this, "Captured Google session — verifying Gemini account…", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        runCatching { webView.destroy() }
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_ADD_ACCOUNT = "add_account"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    }
}
