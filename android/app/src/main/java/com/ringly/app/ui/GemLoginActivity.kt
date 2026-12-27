package com.ringly.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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

        // Extend Saturn header cleanly behind status bar and apply exact system/IME insets below it.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.parseColor("#050C0B")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val addExtraAccount = intent.getBooleanExtra(EXTRA_ADD_ACCOUNT, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050C0B"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#081412"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val btnCancel = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            textSize = 13f
            maxLines = 1
            setTextColor(Color.parseColor("#ECFDF8"))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#102320"))
                setStroke(dp(1), Color.parseColor("#1F443D"))
            }
            minHeight = dp(38)
            minimumHeight = dp(38)
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { finish() }
        }

        tvStatus = TextView(this).apply {
            text = if (addExtraAccount) "Add Google Account" else "Sign in to Gemini"
            textSize = 14.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#ECFDF8"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
        }

        val btnCapture = Button(this).apply {
            text = "Save Session"
            isAllCaps = false
            textSize = 13f
            maxLines = 1
            setTextColor(Color.parseColor("#041612"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#22D37A"), Color.parseColor("#14B8A6")),
            ).apply {
                cornerRadius = dp(10).toFloat()
            }
            minHeight = dp(38)
            minimumHeight = dp(38)
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { tryCaptureCookies(manual = true) }
        }

        topBar.addView(btnCancel)
        topBar.addView(tvStatus)
        topBar.addView(btnCapture)
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#17332E"))
        }
        root.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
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
                        tvStatus.text = "Signed in — saving…"
                        tryCaptureCookies(manual = false, currentUrl = cur)
                    } else if (cur.contains("accounts.google.com")) {
                        tvStatus.text = "Sign in with Google"
                    }
                }
            }
        }

        root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            topBar.setPadding(
                dp(14) + sysBars.left,
                sysBars.top + dp(10),
                dp(14) + sysBars.right,
                dp(10),
            )
            root.setPadding(0, 0, 0, maxOf(sysBars.bottom, ime.bottom))
            insets
        }

        setContentView(root)
        ViewCompat.requestApplyInsets(root)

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
