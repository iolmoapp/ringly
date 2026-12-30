package com.ringly.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.bluetooth.le.ScanFilter
import java.util.regex.Pattern
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.PaseoHostProfile
import com.ringly.app.config.PermissionModeOption
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.config.ThinkingOption
import com.ringly.app.config.TtsEngineMode
import com.ringly.app.health.HealthConnectExporter
import com.ringly.app.input.ShizukuGrantState
import com.ringly.app.input.ShizukuPermissionHelper
import com.ringly.app.service.RinglyUiState
import com.ringly.app.service.RingForegroundService
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saturn Superwallpaper-themed 3-tab UI for Ringly:
 *   Tab 0 (Left):   Platforms (Language/Mic/Output, Embedded On-Phone Paseo Daemon, unlimited Paseo Hosts selector)
 *   Tab 1 (Middle): Orbit (default home — Saturn orb, Find Ring/Stop, clickable chronological health charts + Sleep)
 *   Tab 2 (Right):  Settings (Ring hardware Connected/Connect, Tap remapper w/ Switch Paseo Host, Tasker)
 * Strictly emerald -> jade teal -> sky blue palette (zero orange), green = connected / grey = disconnected,
 * tactile ripple + haptic + press-scale on every control, zero logs & zero recent conversations.
 */
class MainActivity : AppCompatActivity() {

    private var activeTab = 1 // Middle tab (Orbit) is default home
    private val tabContainers = ArrayList<View>()
    private val tabButtons = ArrayList<TextView>()

    // Header pills (strictly green = active/allowed, grey = inactive)
    private lateinit var tvRingPill: TextView
    private lateinit var tvRelayPill: TextView
    private lateinit var tvBudsPill: TextView
    private lateinit var tvLogsPill: TextView

    // Tab 0: Platforms
    private lateinit var tvVoiceLangVal: TextView
    private lateinit var micOrderContainer: LinearLayout
    private var lastMicOrderSig: String = ""
    private lateinit var tvPlatformsOutputVal: TextView
    private lateinit var btnSwitchHostQuick: TextView
    private lateinit var hostListContainer: LinearLayout
    private var lastHostListSig: String = ""

    // Active Paseo host card dynamic references + per-host live status badges
    private val hostSubtitles = HashMap<String, TextView>()
    private val hostConnBadges = HashMap<String, TextView>()
    private var tvPaseoStatus: TextView? = null
    private var etPaseoUrl: EditText? = null
    private var btnPaseoConnect: Button? = null
    private var tvPaseoModelVal: TextView? = null
    private var rowPaseoAccount: View? = null
    private var tvPaseoAccountVal: TextView? = null
    private var tvPaseoThinkingVal: TextView? = null
    private var tvPaseoPermissionVal: TextView? = null
    private var rowPaseoTts: View? = null
    private var tvPaseoTtsVal: TextView? = null
    private var tvPaseoProjectVal: TextView? = null
    private var tvPaseoAutoArchiveVal: TextView? = null
    private var rowPaseoIdleAction: View? = null
    private var tvPaseoIdleActionVal: TextView? = null

    // Tab 1: Orbit
    private lateinit var saturnRingView: SaturnRingView
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroSub: TextView
    private lateinit var btnFindRing: Button
    private lateinit var tvMetricVitals: TextView
    private lateinit var tvMetricVitalsSub: TextView
    private lateinit var tvMetricSteps: TextView
    private lateinit var tvMetricStepsSub: TextView
    private lateinit var tvMetricSleep: TextView
    private lateinit var tvMetricSleepSub: TextView
    private lateinit var swAutoHcDaily: Switch
    private lateinit var tvSyncBadge: TextView

    // Active health chart dialog live-measuring & live-data refresh hooks
    private var activeHealthDialogMetric: String? = null
    private var activeHealthMeasureBtn: Button? = null
    private var activeHealthStatusTv: TextView? = null
    private var activeHealthIntervalTv: TextView? = null
    private var activeHealthDialogRefresher: (() -> Unit)? = null
    private var lastDialogHealthRevision = -1L

    // Tab 2: Settings (SR116 Ring Hardware + Tap Remapper)
    private lateinit var tvRingDetail: TextView
    private lateinit var tvPhysicalTapStatus: TextView
    private lateinit var tapGrantRow: LinearLayout
    private lateinit var btnShizukuGrant: Button
    private lateinit var btnRingConnect: Button
    private lateinit var btnRingBattery: Button
    private lateinit var btnRingAutostart: Button
    private lateinit var btnRingBind: Button
    private var shizukuGrantInFlight = false
    private var pendingShizukuAutoGrant = false
    private lateinit var swHoldVoice: Switch
    private lateinit var tvRowHoldStartVal: TextView
    private lateinit var tvRowHoldEndVal: TextView
    private lateinit var tvRowTap1Val: TextView
    private lateinit var tvRowTap2Val: TextView
    private lateinit var tvRowTap3Val: TextView
    private lateinit var tvRowTap4Val: TextView
    private lateinit var swTasker: Switch
    private lateinit var btnFlashOverlayPerm: TextView

    private var syncingControls = false
    private var latestState = RinglyUiState()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
    private val dateTimeFmt = SimpleDateFormat("MMM d HH:mm", Locale.US)
    private val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val hourBucketFmt = SimpleDateFormat("MM/dd HH", Locale.US)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        startRingService()
    }

    private val companionDeviceLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startCompanionPresenceObservation()
            toast("Ring bound — OS companion keep-alive active")
        }
        RingForegroundService.instance?.resumeRingAfterCompanionBind()
        render(latestState)
    }

    private val healthConnectLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) {
        RingForegroundService.instance?.exportHealthConnect(manual = true)
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            RingForegroundService.instance?.ensureHidMonitorStarted(fromForegroundUi = isForeground)
            render(RingForegroundService.state.value)
            if (pendingShizukuAutoGrant && !shizukuGrantInFlight) {
                val st = ShizukuPermissionHelper.getState(this)
                if (st == ShizukuGrantState.READY || st == ShizukuGrantState.PERMISSION_REQUIRED) {
                    pendingShizukuAutoGrant = false
                    onGrantViaShizukuClicked()
                }
            }
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            RingForegroundService.instance?.ensureHidMonitorStarted(fromForegroundUi = false)
            latestState = RingForegroundService.state.value
            render(latestState)
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuPermissionHelper.REQUEST_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        runOnUiThread {
            shizukuGrantInFlight = false
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                RingForegroundService.instance?.ensureHidMonitorStarted(fromForegroundUi = true)
                latestState = RingForegroundService.state.value
                render(latestState)
                toast("Shizuku tap capture enabled (Short Video Controls blocked)")
            } else {
                render(latestState)
                toast("Shizuku permission denied")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildRootLayout())
        requestNeededPermissions()
        startRingService()

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        }

        lifecycleScope.launch {
            RingForegroundService.state.collect { st ->
                latestState = st
                render(st)
            }
        }
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        RingForegroundService.instance?.ensureHidMonitorStarted(fromForegroundUi = true)
        RingForegroundService.instance?.refreshSystemKeepAliveStatus()
        RingForegroundService.instance?.reconnectIfRingAvailableOnWake()
        startCompanionPresenceObservation()
        latestState = RingForegroundService.state.value
        render(latestState)
        activeHealthDialogRefresher?.invoke()
        if (pendingShizukuAutoGrant && !shizukuGrantInFlight) {
            val st = ShizukuPermissionHelper.getState(this)
            if (st == ShizukuGrantState.READY || st == ShizukuGrantState.PERMISSION_REQUIRED) {
                pendingShizukuAutoGrant = false
                onGrantViaShizukuClicked()
            }
        }
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (RingForegroundService.instance?.onForegroundRingKeyDown(event) == true) return true
        } else if (event.action == KeyEvent.ACTION_UP) {
            val dev = event.device
            if (dev != null && dev.isExternal && dev.name.orEmpty().contains("SR116", ignoreCase = true)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (RingForegroundService.instance?.onForegroundRingTouch(ev) == true) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun startRingService() {
        val intent = Intent(this, RingForegroundService::class.java)
        val store = RinglySettingsStore(this)
        val shouldStartFgs = RingForegroundService.state.value.ringConnected ||
            !store.getRingAddress().isNullOrBlank()
        if (shouldStartFgs) {
            intent.putExtra(RingForegroundService.EXTRA_STARTED_AS_FGS, true)
            runCatching {
                ContextCompat.startForegroundService(this, intent)
            }.onFailure {
                runCatching { startService(intent) }
            }
        } else {
            runCatching {
                startService(intent)
            }.onFailure {
                intent.putExtra(RingForegroundService.EXTRA_STARTED_AS_FGS, true)
                ContextCompat.startForegroundService(this, intent)
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    },
                )
            }
        } else {
            toast("Battery optimization already unrestricted")
        }
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                },
            )
        }
    }

    private fun openHyperOsAutostartSettings() {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
        )
        for (comp in candidates) {
            val opened = runCatching {
                startActivity(Intent().setComponent(comp))
                true
            }.getOrDefault(false)
            if (opened) {
                RingForegroundService.instance?.markAutostartConfigured(true)
                toast("Enable Background Autostart for Ringly")
                return
            }
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                },
            )
            RingForegroundService.instance?.markAutostartConfigured(true)
            toast("Open Battery -> No restrictions & Autostart -> ON")
        }
    }

    private fun isCompanionRingAssociated(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return runCatching {
            val cdm = getSystemService(CompanionDeviceManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.isNotEmpty()
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.isNotEmpty()
            }
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun startCompanionPresenceObservation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            val cdm = getSystemService(CompanionDeviceManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.forEach { assoc ->
                    val mac = assoc.deviceMacAddress?.toString()
                    if (!mac.isNullOrBlank()) {
                        runCatching { cdm.startObservingDevicePresence(mac) }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.forEach { mac ->
                    if (!mac.isNullOrBlank()) {
                        runCatching { cdm.startObservingDevicePresence(mac) }
                    }
                }
            }
        }
    }

    private fun requestCompanionRingAssociation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            toast("Companion binding requires Android 12+")
            return
        }
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null) {
            toast("CompanionDeviceManager unavailable")
            return
        }
        if (isCompanionRingAssociated()) {
            startCompanionPresenceObservation()
            RingForegroundService.instance?.refreshSystemKeepAliveStatus()
            toast("Ring already bound — OS keep-alive active")
            return
        }

        val savedAddr = latestState.ringAddress ?: RinglySettingsStore(this).getRingAddress()
        // Pause active GATT briefly so SR116 resumes BLE advertising; pair with both Classic/Bonded + BLE filters.
        val wasConnected = latestState.ringConnected
        if (wasConnected) {
            RingForegroundService.instance?.pauseRingForCompanionBind()
        }

        val classicFilterBuilder = BluetoothDeviceFilter.Builder()
        val bleFilterBuilder = BluetoothLeDeviceFilter.Builder()
        if (!savedAddr.isNullOrBlank()) {
            classicFilterBuilder.setAddress(savedAddr)
            bleFilterBuilder.setScanFilter(ScanFilter.Builder().setDeviceAddress(savedAddr).build())
        } else {
            val pat = Pattern.compile("SR116.*", Pattern.CASE_INSENSITIVE)
            classicFilterBuilder.setNamePattern(pat)
            bleFilterBuilder.setNamePattern(pat)
        }
        val request = AssociationRequest.Builder()
            .addDeviceFilter(classicFilterBuilder.build())
            .addDeviceFilter(bleFilterBuilder.build())
            .setSingleDevice(false)
            .build()

        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                runOnUiThread {
                    runCatching {
                        companionDeviceLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(intentSender).build())
                    }.onFailure {
                        RingForegroundService.instance?.resumeRingAfterCompanionBind()
                    }
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                onAssociationPending(chooserLauncher)
            }

            override fun onFailure(error: CharSequence?) {
                runOnUiThread {
                    RingForegroundService.instance?.resumeRingAfterCompanionBind()
                    toast("Bind Ring cancelled or timed out — ensure Location is ON and ring is advertising")
                }
            }
        }

        val delayMs = if (wasConnected) 500L else 0L
        window.decorView.postDelayed({
            runCatching {
                cdm.associate(request, callback, null)
            }.onFailure { err ->
                RingForegroundService.instance?.resumeRingAfterCompanionBind()
                toast("Bind Ring unavailable: ${err.message}")
            }
        }, delayMs)
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            fitsSystemWindows = true
        }

        // Top cosmic status bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(12), dp(10))
        }
        val brand = TextView(this).apply {
            text = "Ringly"
            textSize = 21f
            setTextColor(COLOR_TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvRingPill = makeStatusPill("Ring OFF")
        tvRelayPill = makeStatusPill("Paseo")
        tvBudsPill = makeStatusPill("Buds")
        tvLogsPill = makeStatusPill("Logs").apply {
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (latestState.physicalTapCaptureActive) {
                    toast("Shizuku tap capture active (Short Video Controls blocked)")
                } else {
                    onGrantViaShizukuClicked()
                }
            }
            attachPressScale(this)
        }

        header.addView(brand)
        header.addView(tvRingPill, wrapLp(left = 4))
        header.addView(tvRelayPill, wrapLp(left = 4))
        header.addView(tvBudsPill, wrapLp(left = 4))
        header.addView(tvLogsPill, wrapLp(left = 4))
        root.addView(header)

        // Content container: 0 = Platforms (left), 1 = Orbit (middle), 2 = Settings (right)
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val tabs = listOf(
            wrapScroll(buildPlatformsTab()),
            wrapScroll(buildOrbitTab()),
            wrapScroll(buildSettingsTab()),
        )
        tabs.forEachIndexed { idx, v ->
            v.visibility = if (idx == 1) View.VISIBLE else View.GONE
            tabContainers.add(v)
            contentFrame.addView(v)
        }
        root.addView(contentFrame)

        // Bottom 3-tab navigation dock: Platforms (left) | Orbit (middle) | Settings (right)
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COLOR_NAV_BG)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            gravity = Gravity.CENTER
            elevation = dp(8).toFloat()
        }
        val labels = listOf("Platforms", "Orbit", "Settings")
        labels.forEachIndexed { idx, label ->
            val tv = TextView(this).apply {
                text = label
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(11), dp(8), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), 0, dp(4), 0)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectTab(idx)
                }
            }
            attachPressScale(tv)
            tabButtons.add(tv)
            navBar.addView(tv)
        }
        root.addView(navBar)
        selectTab(1)
        return root
    }

    private fun selectTab(index: Int) {
        activeTab = index
        tabContainers.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { i, tv ->
            val selected = i == index
            tv.setTextColor(if (selected) COLOR_EMERALD else COLOR_MUTED)
            tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.background = makeRippleSurface(
                fillColor = if (selected) COLOR_TAB_ACTIVE else Color.TRANSPARENT,
                strokeColor = if (selected) COLOR_TEAL_BORDER else Color.TRANSPARENT,
                radiusDp = 12,
                rippleColor = COLOR_RIPPLE_CYAN,
            )
        }
    }

    // --- TAB 0 (LEFT): PLATFORMS (Audio Routing + On-Phone Paseo Daemon + Multi-Host Paseo Selector) ---

    private fun buildPlatformsTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(22))
        }

        val voiceCard = makeCard()
        voiceCard.addView(makeSectionLabel("LANGUAGE & INPUT & OUTPUT"))
        val (langRow, langVal) = makePickerRow("Spoken Language (IT / EN · synced)", "Auto (IT / EN)") {
            showVoiceLanguagePicker()
        }
        tvVoiceLangVal = langVal
        voiceCard.addView(langRow, marginLp(top = 6))

        voiceCard.addView(
            TextView(this).apply {
                text = "MICROPHONE PRIORITY (AUTO-FALLBACK)"
                textSize = 10.5f
                setTextColor(COLOR_MUTED)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.07f
                setPadding(dp(2), dp(12), dp(2), dp(4))
            },
        )
        micOrderContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        voiceCard.addView(micOrderContainer)
        rebuildMicOrderRows(MicSourceId.DEFAULT_ORDER, earbudsHasMic = false)

        val (outRow, outVal) = makePickerRow("Voice Output Routing", SpeakPolicy.EARBUDS_ONLY.label) {
            showOutputPolicyPicker()
        }
        tvPlatformsOutputVal = outVal
        voiceCard.addView(outRow, marginLp(top = 10))
        col.addView(voiceCard)

        // Paseo Hosts Header + Quick Switch + Add Host
        val hostsHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(14), dp(2), dp(2))
        }
        hostsHeaderRow.addView(
            TextView(this).apply {
                text = "PASEO HOSTS (SELECT ACTIVE)"
                textSize = 11f
                setTextColor(COLOR_CYAN)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        btnSwitchHostQuick = TextView(this).apply {
            text = "Switch Next"
            textSize = 11.5f
            setTextColor(COLOR_CYAN)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = makeRippleSurface(withAlpha(COLOR_CYAN, 0x1E), withAlpha(COLOR_CYAN, 0x66), 99, COLOR_RIPPLE_CYAN)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                RingForegroundService.instance?.switchToNextPaseoHost(announce = true)
            }
            attachPressScale(this)
        }
        val btnAddHost = TextView(this).apply {
            text = "+ Add Host"
            textSize = 11.5f
            setTextColor(COLOR_DARK_INK)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = makeRippleSurface(COLOR_EMERALD, COLOR_EMERALD, 99, COLOR_RIPPLE_LIGHT)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                showAddOrEditPaseoHostDialog(null)
            }
            attachPressScale(this)
        }
        hostsHeaderRow.addView(btnSwitchHostQuick, wrapLp(right = 6))
        hostsHeaderRow.addView(btnAddHost)
        col.addView(hostsHeaderRow)

        hostListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(hostListContainer)
        rebuildHostCards(latestState.settings.paseoHosts, latestState.settings.activeHostOrNull()?.id.orEmpty())

        return col
    }

    private fun rebuildHostCards(hosts: List<PaseoHostProfile>, activeId: String) {
        val sig = buildString {
            append(activeId).append('|')
            hosts.forEach { append(it.id).append(':').append(it.name).append(';') }
        }
        val expectedChildren = if (hosts.isEmpty()) 1 else hosts.size
        if (sig == lastHostListSig && hostListContainer.childCount == expectedChildren) return
        lastHostListSig = sig

        val prevEditingUrl = etPaseoUrl?.takeIf { it.hasFocus() }?.text?.toString()

        hostListContainer.removeAllViews()
        hostSubtitles.clear()
        hostConnBadges.clear()
        tvPaseoStatus = null
        etPaseoUrl = null
        btnPaseoConnect = null
        tvPaseoModelVal = null
        rowPaseoAccount = null
        tvPaseoAccountVal = null
        tvPaseoThinkingVal = null
        tvPaseoPermissionVal = null
        rowPaseoTts = null
        tvPaseoTtsVal = null
        tvPaseoProjectVal = null
        tvPaseoAutoArchiveVal = null
        rowPaseoIdleAction = null
        tvPaseoIdleActionVal = null

        if (hosts.isEmpty()) {
            val emptyCard = makeCard(topMarginDp = 10)
            emptyCard.addView(
                TextView(this).apply {
                    text = "No Paseo hosts configured"
                    textSize = 15.5f
                    setTextColor(COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            emptyCard.addView(
                TextView(this).apply {
                    text = "Add a Mac, server, or Paseolly (127.0.0.1:6767) to use ring Hold-to-Talk and 2-way sync."
                    textSize = 12f
                    setTextColor(COLOR_MUTED)
                    setPadding(0, dp(4), 0, dp(12))
                },
            )
            emptyCard.addView(
                makeGradientButton("+ Add Paseo Host", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
                    showAddOrEditPaseoHostDialog(null)
                },
            )
            hostListContainer.addView(emptyCard)
            return
        }

        hosts.forEach { host ->
            val isActive = host.id == activeId
            val card = makeCard(topMarginDp = 10).apply {
                if (isActive) {
                    background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 18)
                }
            }

            // Header row: Select/Active badge + Host Name & Subtitle + Live Conn Pill + Edit + Delete
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val selectPill = TextView(this).apply {
                text = if (isActive) "Active" else "Select"
                textSize = 11.5f
                setTextColor(if (isActive) COLOR_EMERALD else COLOR_TEXT)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = if (isActive) {
                    makeRoundedRect(withAlpha(COLOR_EMERALD, 0x24), COLOR_EMERALD, 99)
                } else {
                    makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 99, COLOR_RIPPLE_CYAN)
                }
                if (!isActive) {
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        RingForegroundService.instance?.selectPaseoHost(host.id, announce = false)
                    }
                    attachPressScale(this)
                }
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(6)
                }
                if (!isActive) {
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        RingForegroundService.instance?.selectPaseoHost(host.id, announce = false)
                    }
                }
            }
            titleCol.addView(
                TextView(this).apply {
                    text = host.name
                    textSize = 15.5f
                    setTextColor(if (isActive) COLOR_EMERALD else COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val subTv = TextView(this).apply {
                text = if (host.pairingUrl.isNotBlank()) {
                    "Paseo Relay / Direct"
                } else {
                    "Not paired yet"
                }
                textSize = 11.5f
                setTextColor(COLOR_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            hostSubtitles[host.id] = subTv
            titleCol.addView(subTv)

            val connBadge = TextView(this).apply {
                text = "Offline"
                textSize = 10.5f
                setTextColor(COLOR_GREY_OFF)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 99, COLOR_RIPPLE_CYAN)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    val curSt = latestState.stateForHost(host.id).relayState
                    if (curSt == "connected") {
                        RingForegroundService.instance?.disconnectPaseoHost(host.id)
                    } else {
                        RingForegroundService.instance?.connectPaseoHost(host.id)
                    }
                }
                attachPressScale(this)
            }
            hostConnBadges[host.id] = connBadge

            val btnEdit = makeSmallIconButton("Edit", enabled = true) {
                showAddOrEditPaseoHostDialog(host)
            }.apply { textSize = 12f }

            topRow.addView(selectPill)
            topRow.addView(titleCol)
            if (!isActive) {
                topRow.addView(connBadge, wrapLp(right = 4))
            }
            topRow.addView(btnEdit, wrapLp(right = 4))

            val btnDel = makeSmallIconButton("✕", enabled = true) {
                showSaturnConfirmDialog(
                    title = "Remove ${host.name}?",
                    message = "Deletes this Paseo host and its saved credentials from Ringly.",
                    positiveLabel = "Remove",
                    destructive = true,
                    onPositive = {
                        RingForegroundService.instance?.deletePaseoHost(host.id)
                        toast("Removed ${host.name}")
                    },
                )
            }
            topRow.addView(btnDel)
            card.addView(topRow)

            // Expanded controls for the currently selected active Paseo host
            if (isActive) {
                val statusTv = TextView(this).apply {
                    text = "Not paired yet — paste your Paseo pairing URL"
                    textSize = 12.5f
                    setTextColor(COLOR_GREY_OFF)
                    setPadding(0, dp(8), 0, dp(8))
                }
                tvPaseoStatus = statusTv
                card.addView(statusTv)

                val urlEt = makeEditText("Paste Paseo pairing URL or ws://127.0.0.1:6767/ws", password = true).apply {
                    setText(prevEditingUrl ?: host.pairingUrl)
                }
                etPaseoUrl = urlEt
                card.addView(urlEt)

                val btns = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = marginLp(top = 10)
                }
                btns.addView(
                    makeSecondaryButton("Paste") {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
                        if (clip.isNotEmpty()) {
                            etPaseoUrl?.setText(clip)
                            toast("Pasted pairing URL")
                        } else {
                            toast("Clipboard is empty")
                        }
                    },
                    weightLp(1f, right = 6),
                )
                val paseoBtn = makeGradientButton("Connect", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
                    if (latestState.relayState == "connected") {
                        toast("${host.name} is already connected")
                    } else {
                        val url = etPaseoUrl?.text?.toString()?.trim().orEmpty()
                        if (url.isEmpty()) {
                            toast("Paste a Paseo pairing URL first")
                        } else {
                            RingForegroundService.instance?.updateSettings(
                                latestState.settings.withActiveHostUpdated { it.copy(pairingUrl = url) },
                                reconnectRelay = true,
                                syncToPaseo = false,
                            )
                            toast("Saved securely — connecting to ${host.name}…")
                        }
                    }
                }
                btnPaseoConnect = paseoBtn
                btns.addView(paseoBtn, weightLp(1.25f, right = 6))
                btns.addView(
                    makeSecondaryButton("Disconnect") {
                        RingForegroundService.instance?.disconnectRelay()
                    },
                    weightLp(1f),
                )
                card.addView(btns)

                val (mRow, mVal) = makePickerRow("Paseo Agent Model", "Auto") { showPaseoModelPicker() }
                val (accRow, accVal) = makePickerRow("Paseo Account", "Auto") {
                    showPaseoAccountPicker()
                }
                accRow.visibility = View.GONE
                val (tRow, tVal) = makePickerRow("Paseo Thinking Level", "Auto") { showPaseoThinkingPicker() }
                val (permRow, permVal) = makePickerRow("Permission Level", "Full access") { showPaseoPermissionModePicker() }
                val (ttsRow, ttsVal) = makePickerRow("Voice Synthesis Engine", TtsEngineMode.PHONE_NEURAL.label) {
                    showTtsEnginePicker()
                }
                ttsRow.visibility = if (host.isLoopbackEndpoint()) View.GONE else View.VISIBLE
                val (projRow, projVal) = makePickerRow("Ringly Session Project", "/") {
                    showPaseoProjectPicker()
                }
                val (archRow, archVal) = makePickerRow("Idle Ringly Chat Timeout", formatAutoArchive(30)) {
                    showPaseoAutoArchivePicker()
                }
                val (idleActRow, idleActVal) = makePickerRow("When Idle Chat Expires", "Archive chat") {
                    showPaseoIdleActionPicker()
                }
                tvPaseoModelVal = mVal
                rowPaseoAccount = accRow
                tvPaseoAccountVal = accVal
                tvPaseoThinkingVal = tVal
                tvPaseoPermissionVal = permVal
                rowPaseoTts = ttsRow
                tvPaseoTtsVal = ttsVal
                tvPaseoProjectVal = projVal
                tvPaseoAutoArchiveVal = archVal
                rowPaseoIdleAction = idleActRow
                tvPaseoIdleActionVal = idleActVal

                card.addView(mRow, marginLp(top = 10))
                card.addView(accRow, marginLp(top = 8))
                card.addView(tRow, marginLp(top = 8))
                card.addView(permRow, marginLp(top = 8))
                card.addView(ttsRow, marginLp(top = 8))
                card.addView(projRow, marginLp(top = 8))
                card.addView(archRow, marginLp(top = 8))
                card.addView(idleActRow, marginLp(top = 8))
                card.addView(
                    makeSecondaryButton("Refresh Paseo Models") {
                        RingForegroundService.instance?.refreshPaseoModels()
                        toast("Refreshing models from ${host.name}…")
                    },
                    marginLp(top = 8),
                )
            }

            hostListContainer.addView(card)
        }
    }

    private fun showAddOrEditPaseoHostDialog(existing: PaseoHostProfile?) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val etUrl = makeEditText("Paseo pairing URL or 127.0.0.1:6767 (Paseolly)", password = false).apply {
            setText(existing?.pairingUrl.orEmpty())
        }
        val etPass = makeEditText("Direct host password (optional)", password = true).apply {
            setText(existing?.password.orEmpty())
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 20)
            addView(
                TextView(this@MainActivity).apply {
                    text = if (existing == null) "Add Paseo Host" else "Edit ${existing.name}"
                    textSize = 18f
                    setTextColor(COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(dp(2), 0, dp(2), dp(12))
                },
            )
            addView(etUrl)
            addView(etPass, marginLp(top = 8))
            addView(
                TextView(this@MainActivity).apply {
                    text = "Host name is pulled automatically from Paseo (change the host name in Paseo to rename it). Multiple hosts stay connected simultaneously — use 127.0.0.1:6767 for Paseolly on this phone."
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    setPadding(dp(2), dp(10), dp(2), dp(14))
                },
            )
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            makeSecondaryButton("Cancel") { dialog.dismiss() },
            weightLp(1f, right = 8),
        )
        btnRow.addView(
            makeGradientButton("Save", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
                val url = etUrl.text.toString().trim()
                if (existing == null && url.isEmpty()) {
                    toast("Paste a Paseo pairing URL or endpoint")
                    return@makeGradientButton
                }
                if (existing == null) {
                    RingForegroundService.instance?.addPaseoHost(
                        pairingUrl = url,
                        password = etPass.text.toString().trim(),
                        selectImmediately = true,
                    )
                    toast("Added Paseo Host — connecting…")
                } else {
                    RingForegroundService.instance?.updatePaseoHost(
                        hostId = existing.id,
                        pairingUrl = url,
                        password = etPass.text.toString().trim(),
                    )
                    toast("Updated ${existing.name}")
                }
                dialog.dismiss()
            },
            weightLp(1f),
        )
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    private fun copyTextToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    // --- TAB 1 (MIDDLE — DEFAULT): ORBIT ---

    private fun buildOrbitTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(22))
            clipChildren = false
            clipToPadding = false
        }

        // Saturn Hero Card
        val heroCard = makeCard().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        saturnRingView = SaturnRingView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(188))
        }
        tvHeroTitle = TextView(this).apply {
            text = "SR116 Smart Ring"
            textSize = 18f
            setTextColor(COLOR_TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        tvHeroSub = TextView(this).apply {
            text = "Searching for SR116-07A9…"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(12))
        }
        btnFindRing = makeSecondaryButton("Find Ring") {
            RingForegroundService.instance?.toggleFindRing()
        }

        heroCard.addView(saturnRingView)
        heroCard.addView(tvHeroTitle)
        heroCard.addView(tvHeroSub)
        heroCard.addView(btnFindRing, marginLp())
        col.addView(heroCard)

        // Unified Featured Vitals Tile (Heart Rate + Blood Oxygen fused) above symmetrical Steps | Sleep row
        val (vitalsCard, vitalsVal, vitalsSub) = makeVitalTile("VITALS · HEART RATE & OXYGEN", COLOR_CYAN) {
            showHealthDetailDialog("vitals")
        }
        tvMetricVitals = vitalsVal
        tvMetricVitalsSub = vitalsSub
        col.addView(vitalsCard, marginLp(top = 12))

        val rowBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        val (stepsCard, stepsVal, stepsSub) = makeVitalTile("STEPS TODAY", COLOR_EMERALD) {
            showHealthDetailDialog("steps")
        }
        tvMetricSteps = stepsVal
        tvMetricStepsSub = stepsSub
        val (sleepCard, sleepVal, sleepSub) = makeVitalTile("SLEEP TRACKER", COLOR_ICE_BLUE) {
            showHealthDetailDialog("sleep")
        }
        tvMetricSleep = sleepVal
        tvMetricSleepSub = sleepSub
        rowBottom.addView(stepsCard, weightLp(1f, right = 6, matchHeight = true))
        rowBottom.addView(sleepCard, weightLp(1f, left = 6, matchHeight = true))
        col.addView(rowBottom)

        // Health Connect Card (Automatic Daily Export + Manual Export)
        val hcCard = makeCard(topMarginDp = 12)
        hcCard.addView(makeSectionLabel("ANDROID HEALTH CONNECT"))
        val (hcAutoRow, hcSw) = makeSwitchRow("Auto-export health data daily") { checked ->
            if (!syncingControls) {
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(autoHealthExportDaily = checked),
                )
            }
        }
        swAutoHcDaily = hcSw
        tvSyncBadge = TextView(this).apply {
            text = "Syncs automatically to Ringly & daily to Health Connect"
            textSize = 12f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(2), 0, dp(10))
        }
        val btnHc = makeGradientButton("Export to Health Connect Now", COLOR_TEAL, COLOR_CYAN, COLOR_DARK_INK) {
            lifecycleScope.launch {
                val granted = HealthConnectExporter.hasAllPermissions(this@MainActivity)
                if (!granted) {
                    runCatching { healthConnectLauncher.launch(HealthConnectExporter.REQUIRED_PERMISSIONS) }
                        .onFailure { toast("Health Connect not available on this phone") }
                } else {
                    RingForegroundService.instance?.exportHealthConnect(manual = true)
                    toast("Exporting vitals to Health Connect…")
                }
            }
        }
        hcCard.addView(hcAutoRow)
        hcCard.addView(tvSyncBadge)
        hcCard.addView(btnHc)
        col.addView(hcCard)

        return col
    }

    // --- TAB 2 (RIGHT): SETTINGS (Ring + Mic/Output Priority + Tap Remapper — NO Voice Test Panel) ---

    private fun buildSettingsTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(22))
        }

        // Ring Hardware Card
        val hwCard = makeCard()
        hwCard.addView(makeSectionLabel("SR116 RING HARDWARE"))
        tvRingDetail = TextView(this).apply {
            text = "Device: Searching…"
            textSize = 13.5f
            setTextColor(COLOR_TEXT)
            setPadding(0, dp(4), 0, dp(4))
        }
        tvPhysicalTapStatus = TextView(this).apply {
            text = "Physical Tap Capture: Checking…"
            textSize = 12f
            setTextColor(COLOR_EMERALD)
            setPadding(0, 0, 0, dp(10))
        }
        hwCard.addView(tvRingDetail)
        hwCard.addView(tvPhysicalTapStatus)

        tapGrantRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
            visibility = View.GONE
        }
        btnShizukuGrant = makeGradientButton("Enable via Shizuku", COLOR_EMERALD, COLOR_CYAN, COLOR_DARK_INK) {
            onGrantViaShizukuClicked()
        }
        tapGrantRow.addView(btnShizukuGrant, weightLp(1f))
        hwCard.addView(tapGrantRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnRingConnect = makeGradientButton("Connect", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            if (latestState.ringConnected) {
                toast("SR116 is already connected")
            } else {
                RingForegroundService.instance?.connectRing()
                toast("Connecting to SR116…")
            }
        }
        btnRow.addView(btnRingConnect, weightLp(1f, right = 6))
        btnRow.addView(
            makeSecondaryButton("Disconnect") {
                RingForegroundService.instance?.disconnectRing()
                toast("Disconnected ring")
            },
            weightLp(1f),
        )
        hwCard.addView(btnRow)

        val bgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 8)
        }
        btnRingBind = makeGradientButton("Bind Ring", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            requestCompanionRingAssociation()
        }.apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 12.5f
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        btnRingAutostart = makeGradientButton("Autostart", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            openHyperOsAutostartSettings()
        }.apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 12.5f
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        btnRingBattery = makeGradientButton("Battery", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            requestIgnoreBatteryOptimizations()
        }.apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 12.5f
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
        bgRow.addView(btnRingBind, weightLp(1f, right = 6))
        bgRow.addView(btnRingAutostart, weightLp(1f, right = 6))
        bgRow.addView(btnRingBattery, weightLp(1f))
        hwCard.addView(bgRow)
        col.addView(hwCard)

        // Ring Button & Tap Remapper Card
        val tapCard = makeCard(topMarginDp = 12)
        tapCard.addView(makeSectionLabel("RING BUTTON & TAP REMAPPER (SYNCED)"))

        val holdVoiceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(8))
        }
        val holdVoiceTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        holdVoiceTextCol.addView(
            TextView(this).apply {
                text = "Hold Button Voice Assistant"
                textSize = 13.5f
                setTextColor(COLOR_TEXT)
            },
        )
        holdVoiceTextCol.addView(
            TextView(this).apply {
                text = "Routes voice to the active Paseo host"
                textSize = 11f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        swHoldVoice = makeStyledSwitch { checked ->
            if (!syncingControls) {
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(holdVoiceEnabled = checked),
                )
            }
        }
        holdVoiceRow.addView(holdVoiceTextCol)
        holdVoiceRow.addView(swHoldVoice)
        tapCard.addView(holdVoiceRow, marginLp(top = 2))

        val (rowHoldStart, holdStartVal) = makePickerRow("Hold Start", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("Hold Start", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(holdStartAction = act))
            }
        }
        val (rowHoldEnd, holdEndVal) = makePickerRow("Hold End", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("Hold End", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(holdEndAction = act))
            }
        }
        val (row1, v1) = makePickerRow("1x Single Tap", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("1x Single Tap", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(tap1Action = act))
            }
        }
        val (row2, v2) = makePickerRow("2x Double Tap", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("2x Double Tap", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(tap2Action = act))
            }
        }
        val (row3, v3) = makePickerRow("3x Triple Tap", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("3x Triple Tap", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(tap3Action = act))
            }
        }
        val (row4, v4) = makePickerRow("4x Quadruple Tap", GestureAction.TASKER_ONLY.label) {
            showGesturePicker("4x Quadruple Tap", GestureAction.TAP_ACTIONS) { act ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(tap4Action = act))
            }
        }
        tvRowHoldStartVal = holdStartVal
        tvRowHoldEndVal = holdEndVal
        tvRowTap1Val = v1
        tvRowTap2Val = v2
        tvRowTap3Val = v3
        tvRowTap4Val = v4

        tapCard.addView(rowHoldStart, marginLp(top = 4))
        tapCard.addView(rowHoldEnd, marginLp(top = 8))
        tapCard.addView(row1, marginLp(top = 8))
        tapCard.addView(row2, marginLp(top = 8))
        tapCard.addView(row3, marginLp(top = 8))
        tapCard.addView(row4, marginLp(top = 8))

        val overlayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(4))
        }
        val overlayTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        overlayTextCol.addView(
            TextView(this).apply {
                text = "Host Switch Flash Banner Overlay"
                textSize = 13f
                setTextColor(COLOR_TEXT)
            },
        )
        overlayTextCol.addView(
            TextView(this).apply {
                text = "Shows floating pill over any app on Switch Paseo Host (Toast fallback otherwise)"
                textSize = 11f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        btnFlashOverlayPerm = TextView(this).apply {
            text = "Grant"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this@MainActivity)) {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                        )
                    }
                } else {
                    toast("Overlay banner already active")
                }
            }
            attachPressScale(this)
        }
        overlayRow.addView(overlayTextCol)
        overlayRow.addView(btnFlashOverlayPerm)
        tapCard.addView(overlayRow, marginLp(top = 4))

        val (taskerRow, taskerSw) = makeSwitchRow("Broadcast Tasker intents (com.ringly.TAP_1..4)") { checked ->
            if (!syncingControls) {
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(taskerBroadcastsEnabled = checked),
                )
            }
        }
        swTasker = taskerSw
        tapCard.addView(taskerRow, marginLp(top = 4))

        val taskerGuide = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundedRect(COLOR_INPUT, COLOR_CARD_BORDER, 12)
            addView(
                TextView(this@MainActivity).apply {
                    text = "TASKER QUICK SETUP"
                    textSize = 10.5f
                    setTextColor(COLOR_CYAN)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    letterSpacing = 0.08f
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = "1. Open Tasker → Profiles → + → Event → System → Intent Received\n" +
                        "2. Set Action to com.ringly.TAP_1 (or TAP_2..4, HOLD_START, HOLD_END, HOST_SWITCHED)\n" +
                        "3. Go back and link any Task (optional vars: %tap_count, %host_name, %battery, %steps, %hr)"
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    setLineSpacing(dp(2).toFloat(), 1.15f)
                    setPadding(0, dp(4), 0, 0)
                },
            )
        }
        tapCard.addView(taskerGuide, marginLp(top = 6))

        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        for (n in 1..4) {
            testRow.addView(
                makeSecondaryButton("Test ${n}x") {
                    RingForegroundService.instance?.handleRingTap(n, source = "ui_test")
                    toast("Triggered ${n}x tap")
                },
                weightLp(1f, right = if (n < 4) 6 else 0),
            )
        }
        tapCard.addView(testRow)
        col.addView(tapCard)

        return col
    }

    private fun rebuildMicOrderRows(order: List<MicSourceId>, earbudsHasMic: Boolean) {
        val normalized = MicSourceId.normalize(order)
        val sig = normalized.joinToString(",") { it.id } + "|$earbudsHasMic"
        if (sig == lastMicOrderSig && micOrderContainer.childCount == normalized.size) return
        lastMicOrderSig = sig

        micOrderContainer.removeAllViews()
        normalized.forEachIndexed { idx, src ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 12)
            }
            val rank = TextView(this).apply {
                text = "#${idx + 1}"
                textSize = 11.5f
                setTextColor(COLOR_EMERALD)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(3), dp(7), dp(3))
                background = makeRoundedRect(withAlpha(COLOR_EMERALD, 0x22), withAlpha(COLOR_EMERALD, 0x66), 7)
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(6)
                }
            }
            val titleSuffix = if (src == MicSourceId.EARBUDS) {
                if (earbudsHasMic) " · Mic Ready" else " · No Mic Detected"
            } else {
                ""
            }
            infoCol.addView(
                TextView(this).apply {
                    text = src.label + titleSuffix
                    textSize = 13.5f
                    setTextColor(COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            infoCol.addView(
                TextView(this).apply {
                    text = src.detail
                    textSize = 11f
                    setTextColor(COLOR_MUTED)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val btnUp = makeSmallIconButton("↑", enabled = idx > 0) { moveMicOrder(idx, -1) }
            val btnDown = makeSmallIconButton("↓", enabled = idx < normalized.size - 1) { moveMicOrder(idx, 1) }

            row.addView(rank)
            row.addView(infoCol)
            row.addView(btnUp, wrapLp(right = 4))
            row.addView(btnDown)
            micOrderContainer.addView(row, marginLp(top = if (idx == 0) 0 else 8))
        }
    }

    private fun moveMicOrder(index: Int, delta: Int) {
        val cur = MicSourceId.normalize(latestState.settings.micInputOrder).toMutableList()
        val target = index + delta
        if (target !in cur.indices) return
        val item = cur.removeAt(index)
        cur.add(target, item)
        RingForegroundService.instance?.updateSettings(latestState.settings.copy(micInputOrder = cur))
    }

    // --- LoraFit-Style Chronological Graphical Health Detail Dialog ---

    private fun showHealthDetailDialog(metric: String) {
        val svc = RingForegroundService.instance ?: return
        val cfg = latestState.settings

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 22)
        }

        val titleText = when (metric) {
            "vitals" -> "Vitals"
            "steps" -> "Daily Steps"
            else -> "Sleep Tracker"
        }

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(
            TextView(this).apply {
                text = titleText
                textSize = 20f
                setTextColor(COLOR_TEXT)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        headRow.addView(
            makeSecondaryButton("Close") { dialog.dismiss() }.apply {
                minHeight = dp(36)
                minimumHeight = dp(36)
                setPadding(dp(14), dp(6), dp(14), dp(6))
            },
        )
        root.addView(headRow)

        val kpiHeader = TextView(this).apply {
            textSize = 11f
            setTextColor(COLOR_MUTED)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.06f
            setPadding(dp(2), dp(10), 0, 0)
            visibility = View.GONE
        }
        root.addView(kpiHeader)

        val kpiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }

        var vitalsChartMode = "hr" // "hr" or "spo2"
        val chartModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            layoutParams = marginLp(top = 10)
            visibility = if (metric == "vitals") View.VISIBLE else View.GONE
        }
        val pillHr = TextView(this).apply {
            text = "Heart Rate (bpm)"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        val pillOxy = TextView(this).apply {
            text = "Oxygen (SpO2 %)"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        chartModeRow.addView(pillHr, wrapLp(right = 8))
        chartModeRow.addView(pillOxy)

        fun styleChartModePills() {
            val hrSel = vitalsChartMode == "hr"
            pillHr.setTextColor(if (hrSel) COLOR_EMERALD else COLOR_MUTED)
            pillHr.background = makeRoundedRect(
                if (hrSel) withAlpha(COLOR_EMERALD, 0x22) else COLOR_SURFACE,
                if (hrSel) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                99,
            )
            pillOxy.setTextColor(if (!hrSel) COLOR_TEAL_BRIGHT else COLOR_MUTED)
            pillOxy.background = makeRoundedRect(
                if (!hrSel) withAlpha(COLOR_TEAL_BRIGHT, 0x22) else COLOR_SURFACE,
                if (!hrSel) COLOR_TEAL_BRIGHT else COLOR_SURFACE_BORDER,
                99,
            )
        }
        styleChartModePills()

        val chartView = HealthChartView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)).apply {
                topMargin = dp(10)
            }
            background = makeRoundedRect(COLOR_INPUT, COLOR_CARD_BORDER, 14)
        }

        val readingsHeader = makeSectionLabel("CHRONOLOGICAL MEASUREMENTS").apply {
            setPadding(0, dp(12), 0, dp(4))
        }
        val readingsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun populateHealthContent() {
            kpiRow.removeAllViews()
            readingsList.removeAllViews()
            when (metric) {
                "vitals" -> {
                    val combined = svc.getCombinedVitalsHistory()
                    val hrHistory = svc.getHeartRateHistory()
                    val spo2History = svc.getSpo2History()
                    val dayHr = com.ringly.app.health.HealthRepository.computeDayHrSummary(hrHistory, dayKeyFmt)
                    val daySpo2 = com.ringly.app.health.HealthRepository.computeDaySpo2Summary(spo2History, dayKeyFmt)
                    val latest = combined.lastOrNull()
                    val isHrMode = vitalsChartMode == "hr"
                    val activeDay = if (isHrMode) dayHr else daySpo2
                    val fallbackVal = if (isHrMode) {
                        latest?.hrAvg ?: hrHistory.lastOrNull()?.avg
                    } else {
                        latest?.spo2 ?: spo2History.lastOrNull()?.avg
                    }
                    if (activeDay != null || latest != null) {
                        val todayStr = dayKeyFmt.format(Date())
                        val dayLabel = if (activeDay?.dayKey == todayStr) "TODAY" else (activeDay?.dayKey ?: "LATEST")
                        val metricLabel = if (isHrMode) " · HEART RATE" else " · OXYGEN"
                        val latestNote = latest?.let {
                            val tag = if (it.manual) " · Manual" else " · Auto"
                            " · Latest ${formatLogTimestamp(it.timestampMs)}$tag"
                        } ?: ""
                        val countNote = activeDay?.let { if (it.count > 1) " (${it.count})" else "" } ?: ""
                        kpiHeader.text = "$dayLabel$metricLabel$countNote$latestNote"
                        kpiHeader.visibility = View.VISIBLE
                    } else {
                        kpiHeader.visibility = View.GONE
                    }

                    val fmtMetric = { v: Int? -> v?.let { if (isHrMode) "$it" else "$it%" } ?: "--" }
                    val fmtLatest = { v: Int? -> v?.let { if (isHrMode) "$it bpm" else "$it%" } ?: "--" }
                    kpiRow.addView(makeMiniKpi("MIN", fmtMetric(activeDay?.min ?: fallbackVal), COLOR_CYAN), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("AVG", fmtMetric(activeDay?.avg ?: fallbackVal), COLOR_EMERALD), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("MAX", fmtMetric(activeDay?.max ?: fallbackVal), COLOR_ICE_BLUE), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("LATEST", fmtLatest(activeDay?.latest ?: fallbackVal), COLOR_TEAL_BRIGHT), weightLp(1f))

                    val series = if (isHrMode) hrHistory else spo2History
                    val latestDayKey = activeDay?.dayKey
                    val chartSeries = if (latestDayKey != null) {
                        series.filter { dayKeyFmt.format(Date(it.timestampMs)) == latestDayKey }.ifEmpty { series }
                    } else {
                        series
                    }
                    val unit = if (isHrMode) "bpm" else "%"
                    val grouped = LinkedHashMap<String, MutableList<com.ringly.app.health.VitalSummaryRecord>>()
                    chartSeries.forEach { rec ->
                        val key = hourBucketFmt.format(Date(rec.timestampMs))
                        grouped.getOrPut(key) { ArrayList() }.add(rec)
                    }
                    val bars = grouped.entries.toList().takeLast(14).map { (k, recs) ->
                        HealthChartView.RangeBar(
                            label = k.takeLast(2) + "h",
                            min = recs.minOf { it.avg }.toDouble(),
                            max = recs.maxOf { it.avg }.toDouble(),
                            avg = recs.map { it.avg }.average(),
                        )
                    }
                    chartView.setRangeData(bars, unit, 0)

                    combined.reversed().take(24).forEach { rec ->
                        val sourceSuffix = if (rec.manual) " · Manual" else " · Auto"
                        val left = formatLogTimestamp(rec.timestampMs) + sourceSuffix
                        val hrPart = rec.hrAvg?.let { "$it bpm" } ?: "HR --"
                        val oxyPart = rec.spo2?.let { "O2 $it%" } ?: "O2 --"
                        readingsList.addView(makeReadingRow(left, "$hrPart · $oxyPart"))
                    }
                }

                "steps" -> {
                    kpiHeader.visibility = View.GONE
                    val days = svc.getStepsHistory().takeLast(10)
                    val today = days.lastOrNull()
                    kpiRow.addView(makeMiniKpi("STEPS", today?.steps?.toString() ?: "--", COLOR_EMERALD), weightLp(1f, right = 6))
                    kpiRow.addView(makeMiniKpi("KCAL", today?.let { "${it.calories}" } ?: "--", COLOR_CYAN), weightLp(1f, right = 6))
                    kpiRow.addView(makeMiniKpi("DIST", today?.let { "${it.distanceMeters} m" } ?: "--", COLOR_ICE_BLUE), weightLp(1f))

                    chartView.setColumnData(
                        days.map {
                            HealthChartView.ColumnBar(
                                label = it.date.takeLast(5),
                                value = it.steps.toDouble(),
                                displayValue = "${it.steps}",
                            )
                        },
                    )
                    days.reversed().forEach {
                        readingsList.addView(makeReadingRow(it.date, "${it.steps} steps · ${it.calories} kcal"))
                    }
                }

                else -> {
                    kpiHeader.visibility = View.GONE
                    val sleeps = svc.getSleepHistory().takeLast(10)
                    val latest = sleeps.lastOrNull()
                    kpiRow.addView(makeMiniKpi("DEEP", "${latest?.deepMinutes ?: 0}m", COLOR_TEAL), weightLp(1f, right = 4))
                    kpiRow.addView(makeMiniKpi("LIGHT", "${latest?.lightMinutes ?: 0}m", COLOR_EMERALD), weightLp(1f, right = 4))
                    kpiRow.addView(makeMiniKpi("REM", "${latest?.remMinutes ?: 0}m", COLOR_CYAN), weightLp(1f, right = 4))
                    kpiRow.addView(makeMiniKpi("AWAKE", "${latest?.awakeMinutes ?: 0}m", COLOR_GREY_OFF), weightLp(1f))

                    chartView.setSleepData(
                        sleeps.map {
                            HealthChartView.SleepBar(
                                label = it.date.takeLast(5),
                                deepMin = it.deepMinutes,
                                lightMin = it.lightMinutes,
                                remMin = it.remMinutes,
                                awakeMin = it.awakeMinutes,
                            )
                        },
                    )
                    sleeps.reversed().forEach {
                        val h = it.totalMinutes / 60
                        val m = it.totalMinutes % 60
                        readingsList.addView(makeReadingRow(it.date, "${h}h ${m}m (D ${it.deepMinutes}m · L ${it.lightMinutes}m · R ${it.remMinutes}m)"))
                    }
                }
            }
            readingsHeader.visibility = if (readingsList.childCount > 0) View.VISIBLE else View.GONE
        }

        pillHr.setOnClickListener {
            vitalsChartMode = "hr"
            styleChartModePills()
            populateHealthContent()
        }
        pillOxy.setOnClickListener {
            vitalsChartMode = "spo2"
            styleChartModePills()
            populateHealthContent()
        }

        populateHealthContent()

        root.addView(kpiRow)
        if (metric == "vitals") root.addView(chartModeRow)
        root.addView(chartView)

        // On-demand "Measure Now" (Vitals) or "Sync from Ring" (Steps / Sleep)
        val measureLabel = measureLabelFor(metric)
        val isMeasuringNow = isMetricMeasuring(latestState, metric)
        val measureBtn = makeGradientButton(
            if (isMeasuringNow) activeProgressLabelFor(metric) else measureLabel,
            COLOR_EMERALD,
            COLOR_CYAN,
            COLOR_DARK_INK,
        ) {
            val ok = when (metric) {
                "vitals" -> svc.startVitalsMeasurement(manual = true)
                else -> {
                    svc.syncAllHealthHistory()
                    true
                }
            }
            toast(
                when {
                    !ok -> "Ring not connected"
                    metric == "vitals" -> "Measuring..."
                    else -> "Syncing from ring..."
                },
            )
        }
        val measureStatusTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(COLOR_CYAN)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), 0)
            visibility = View.GONE
        }

        var intRow: LinearLayout? = null
        var intValRef: TextView? = null
        if (metric == "vitals") {
            val (row, intVal) = makePickerRow(
                "Auto-Measure Interval (synced)",
                formatVitalsIntervalWithNext(metric, cfg.vitalsIntervalMin, latestState.nextVitalsAutoAtMs),
            ) {
                showIntervalPicker(titleText) { mins ->
                    val cur = latestState.settings
                    val next = cur.copy(vitalsIntervalMin = mins, hrIntervalMin = mins, spo2IntervalMin = mins)
                    svc.updateSettings(next)
                    intValRef?.text = formatVitalsIntervalWithNext(metric, mins, latestState.nextVitalsAutoAtMs)
                }
            }
            intRow = row
            intValRef = intVal
        }

        activeHealthDialogMetric = metric
        activeHealthMeasureBtn = measureBtn
        activeHealthStatusTv = measureStatusTv
        activeHealthIntervalTv = intValRef
        activeHealthDialogRefresher = { populateHealthContent() }
        lastDialogHealthRevision = latestState.healthRevision
        updateMeasureButtonVisual(measureBtn, metric, isMeasuringNow)
        updateHealthStatusLine(measureStatusTv, latestState, metric)

        root.addView(measureBtn, marginLp(top = 12))
        root.addView(measureStatusTv)
        if (intRow != null) {
            root.addView(intRow, marginLp(top = 10))
        } else {
            root.addView(
                TextView(this).apply {
                    text = "Tracked continuously by SR116 · syncs automatically when connected"
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(8), dp(4), 0)
                },
            )
        }
        root.addView(readingsHeader)
        root.addView(readingsList)

        val scroll = ScrollView(this).apply {
            addView(root)
        }
        dialog.setContentView(scroll)
        dialog.setOnDismissListener {
            if (activeHealthDialogMetric == metric) {
                activeHealthDialogMetric = null
                activeHealthMeasureBtn = null
                activeHealthStatusTv = null
                activeHealthIntervalTv = null
                activeHealthDialogRefresher = null
                lastDialogHealthRevision = -1L
            }
        }
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    private fun makeMiniKpi(label: String, value: String, color: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(9), dp(8), dp(9))
        background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 12)
        addView(
            TextView(this@MainActivity).apply {
                text = label
                textSize = 10.5f
                setTextColor(COLOR_MUTED)
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        addView(
            TextView(this@MainActivity).apply {
                text = value
                textSize = 14.5f
                setTextColor(color)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
            },
        )
    }

    private fun formatLogTimestamp(tsMs: Long): String {
        val d = Date(tsMs)
        val today = dayKeyFmt.format(Date())
        return if (dayKeyFmt.format(d) == today) {
            "Today ${timeFmt.format(d)}"
        } else {
            dateTimeFmt.format(d)
        }
    }

    private fun makeReadingRow(leftText: String, rightText: String): LinearLayout = LinearLayout(this).apply {
        val stacked = rightText.length > 26
        orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(8), dp(11), dp(8))
        background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 10)
        layoutParams = marginLp(top = 6)
        addView(
            TextView(this@MainActivity).apply {
                text = leftText
                textSize = 11.5f
                setTextColor(COLOR_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = if (stacked) {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                } else {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
            },
        )
        addView(
            TextView(this@MainActivity).apply {
                text = rightText
                textSize = 12f
                setTextColor(COLOR_EMERALD)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (stacked) {
                    layoutParams = marginLp(top = 2)
                }
            },
        )
    }

    // --- State Renderer ---

    private fun render(st: RinglyUiState) {
        syncingControls = true
        try {
            // Top status pills: strictly green = connected, grey = not connected
            val ringText = when {
                st.ringConnected && st.battery != null -> "Ring ${st.battery}%"
                st.ringConnected -> "Ring ON"
                else -> "Ring OFF"
            }
            updatePill(tvRingPill, ringText, if (st.ringConnected) COLOR_EMERALD else COLOR_GREY_OFF)

            val activeHost = st.settings.activeHostOrNull()
            val relayActive = activeHost != null && st.relayState == "connected"
            val relayConnecting = activeHost != null && st.relayState == "connecting"
            val hostShort = activeHost?.name?.ifBlank { "Paseo" }?.take(10) ?: "No Host"
            updatePill(
                tvRelayPill,
                if (relayConnecting) "$hostShort…" else hostShort,
                if (relayActive) COLOR_EMERALD else COLOR_GREY_OFF,
            )
            updatePill(tvBudsPill, "Buds", if (st.earbudsConnected) COLOR_EMERALD else COLOR_GREY_OFF)
            updatePill(tvLogsPill, "Logs", if (st.physicalTapCaptureActive) COLOR_EMERALD else COLOR_GREY_OFF)

            // Tab 0: Platforms
            tvVoiceLangVal.text = when (st.settings.voiceLanguage) {
                "it" -> "Italiano"
                "en" -> "English"
                else -> "Auto (IT / EN)"
            }
            rebuildMicOrderRows(st.settings.micInputOrder, st.earbudsHasMic)
            tvPlatformsOutputVal.text = st.settings.outputPolicy.label

            btnSwitchHostQuick.visibility = if (st.settings.paseoHosts.size > 1) View.VISIBLE else View.GONE
            rebuildHostCards(st.settings.paseoHosts, activeHost?.id.orEmpty())

            // Update live per-host connection badges & subtitles (so every host shows live status simultaneously)
            st.settings.paseoHosts.forEach { host ->
                val hs = st.stateForHost(host.id)
                val conn = hs.relayState == "connected"
                val connecting = hs.relayState == "connecting"
                hostConnBadges[host.id]?.let { badge ->
                    badge.text = when {
                        conn -> "Connected"
                        connecting -> "Connecting…"
                        else -> "Connect"
                    }
                    val accent = when {
                        conn -> COLOR_EMERALD
                        connecting -> COLOR_CYAN
                        else -> COLOR_GREY_OFF
                    }
                    badge.setTextColor(accent)
                    badge.background = makeRippleSurface(
                        withAlpha(accent, 0x20),
                        withAlpha(accent, 0x77),
                        99,
                        COLOR_RIPPLE_CYAN,
                    )
                }
                hostSubtitles[host.id]?.let { sub ->
                    sub.text = when {
                        conn -> "Connected · ${hs.relayDetail.ifBlank { "Paseo" }}"
                        connecting -> "Connecting…"
                        host.pairingUrl.isNotBlank() -> "Offline · ${hs.relayDetail.ifBlank { "Tap Connect" }}"
                        else -> "Not paired yet"
                    }
                    sub.setTextColor(if (conn) COLOR_EMERALD else COLOR_MUTED)
                }
            }

            if (activeHost != null) {
                tvPaseoStatus?.apply {
                    text = when (st.relayState) {
                        "connected" -> "Connected to ${activeHost.name} · ${st.relayDetail} (2-way synced)"
                        "connecting" -> "Connecting to ${activeHost.name}…"
                        else -> if (activeHost.pairingUrl.isBlank()) {
                            "Not paired yet — paste Paseo pairing URL for ${activeHost.name}"
                        } else {
                            "Offline (${st.relayDetail.ifBlank { "reconnecting" }})"
                        }
                    }
                    setTextColor(if (relayActive) COLOR_EMERALD else COLOR_GREY_OFF)
                }
                btnPaseoConnect?.let { btn ->
                    btn.text = when {
                        relayActive -> "Connected"
                        relayConnecting -> "Connecting…"
                        else -> "Connect"
                    }
                    styleConnectButton(btn, connected = relayActive)
                }
                etPaseoUrl?.let { et ->
                    if (!et.hasFocus() && et.text.toString() != activeHost.pairingUrl) {
                        et.setText(activeHost.pairingUrl)
                    }
                }
                val modelLabel = st.paseoModels.firstOrNull { it.id == activeHost.paseoModel }?.label ?: activeHost.paseoModel
                tvPaseoModelVal?.text = modelLabel

                val effectiveProviderRoot = (if (activeHost.paseoModel == "auto") st.paseoDefaultProvider else activeHost.paseoModel)
                    .trim()
                    .substringBefore("/")
                    .lowercase()
                val showAccountPicker =
                    effectiveProviderRoot == "antigravity" ||
                        effectiveProviderRoot == "antigravitly" ||
                        effectiveProviderRoot == "gemini"
                rowPaseoAccount?.visibility = if (showAccountPicker) View.VISIBLE else View.GONE
                if (showAccountPicker) {
                    val defAcc = if (effectiveProviderRoot == "antigravity") {
                        st.paseoAccounts.firstOrNull { it.isDefaultAgy } ?: st.paseoAccounts.firstOrNull()
                    } else {
                        st.paseoAccounts.firstOrNull { it.isDefaultWeb } ?: st.paseoAccounts.firstOrNull()
                    }
                    val selAcc = st.paseoAccounts.firstOrNull { it.id == activeHost.paseoAccountId }
                    tvPaseoAccountVal?.text = when {
                        selAcc != null -> selAcc.email.ifBlank { selAcc.label }
                        defAcc != null -> "Auto (${defAcc.email.ifBlank { defAcc.label }})"
                        else -> "Auto"
                    }
                }

                val activeThinkingOpts = resolveThinkingOptions(st)
                tvPaseoThinkingVal?.text = activeThinkingOpts.firstOrNull { it.id == activeHost.paseoThinkingLevel }?.label
                    ?: activeHost.paseoThinkingLevel.replaceFirstChar { it.uppercase() }
                val activePermOpts = resolvePermissionModeOptions(st)
                val effectivePermId =
                    if (activePermOpts.any { it.id == activeHost.paseoPermissionMode }) activeHost.paseoPermissionMode
                    else "full_access"
                tvPaseoPermissionVal?.text =
                    activePermOpts.firstOrNull { it.id == effectivePermId }?.label ?: "Full access"
                rowPaseoTts?.visibility = if (activeHost.isLoopbackEndpoint()) View.GONE else View.VISIBLE
                tvPaseoTtsVal?.text = activeHost.paseoTtsMode.label
                val selProj = st.paseoProjects.firstOrNull { it.path == activeHost.paseoProjectPath }
                tvPaseoProjectVal?.text = when {
                    selProj == null -> activeHost.paseoProjectPath.ifBlank { "/" }
                    selProj.name == selProj.path -> selProj.path
                    else -> "${selProj.name} (${selProj.path})"
                }
                tvPaseoAutoArchiveVal?.text = formatAutoArchive(activeHost.paseoAutoArchiveMin)
                rowPaseoIdleAction?.visibility = if (activeHost.paseoAutoArchiveMin > 0) View.VISIBLE else View.GONE
                tvPaseoIdleActionVal?.text =
                    if (activeHost.paseoAutoArchiveAction == "delete") "Delete chat permanently" else "Archive chat"
            }

            // Tab 1: Orbit
            saturnRingView.connected = st.ringConnected
            saturnRingView.batteryPercent = st.battery ?: 0
            saturnRingView.listening = st.pttActive
            tvHeroTitle.text = st.ringName ?: "SR116 Smart Ring"
            tvHeroSub.text = buildString {
                append(if (st.findingRing) "Ring LED beeping — tap Stop when found" else st.ringStatusText)
                st.firmware?.let { append(" · ").append(it) }
            }

            if (st.findingRing) {
                btnFindRing.text = "Stop"
                btnFindRing.setTextColor(COLOR_DANGER)
                btnFindRing.background = makeRippleSurface(
                    withAlpha(COLOR_DANGER, 0x26),
                    COLOR_DANGER,
                    13,
                    withAlpha(COLOR_DANGER, 0x55),
                )
            } else {
                btnFindRing.text = "Find Ring"
                btnFindRing.setTextColor(COLOR_TEXT)
                btnFindRing.background = makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 13, COLOR_RIPPLE_CYAN)
            }

            val measuringVitals = st.measuringHr || st.measuringSpo2
            tvMetricVitals.text = if (measuringVitals) {
                "Measuring..."
            } else {
                val hrStr = st.latestHr?.let { "${it.bpm} bpm" } ?: "-- bpm"
                val oxyStr = st.latestSpo2?.let { "${it.percent}% O2" } ?: "--% O2"
                "$hrStr  ·  $oxyStr"
            }
            tvMetricVitals.setTextColor(if (measuringVitals) COLOR_CYAN else COLOR_TEXT)
            tvMetricVitals.textSize = if (measuringVitals) 19f else 22f
            tvMetricVitalsSub.text = if (measuringVitals) {
                st.vitalsMeasureStatus.ifBlank { "Optical sensor active…" }
            } else {
                val latestTs = maxOf(st.latestHr?.timestampMs ?: 0L, st.latestSpo2?.timestampMs ?: 0L)
                val dayHr = RingForegroundService.instance?.let {
                    com.ringly.app.health.HealthRepository.computeDayHrSummary(it.getHeartRateHistory(), dayKeyFmt)
                }
                val daySpo2 = RingForegroundService.instance?.let {
                    com.ringly.app.health.HealthRepository.computeDaySpo2Summary(it.getSpo2History(), dayKeyFmt)
                }
                if (latestTs > 0L && (dayHr != null || daySpo2 != null)) {
                    buildString {
                        append(formatLogTimestamp(latestTs))
                        if (dayHr != null) {
                            if (dayHr.min == dayHr.max) {
                                append(" · HR ${dayHr.avg} bpm")
                            } else {
                                append(" · HR ${dayHr.min}–${dayHr.max} (avg ${dayHr.avg})")
                            }
                        }
                        if (daySpo2 != null) {
                            if (daySpo2.min == daySpo2.max) {
                                append(" · O2 ${daySpo2.avg}%")
                            } else {
                                append(" · O2 ${daySpo2.min}–${daySpo2.max}%")
                            }
                        }
                    }
                } else {
                    "Auto: ${formatVitalsIntervalWithNext("vitals", st.settings.vitalsIntervalMin, st.nextVitalsAutoAtMs)}"
                }
            }

            tvMetricSteps.text = if (st.syncingSteps) "Syncing..." else (st.todaySteps?.steps?.toString() ?: "--")
            tvMetricSteps.setTextColor(if (st.syncingSteps) COLOR_CYAN else COLOR_TEXT)
            tvMetricSteps.textSize = if (st.syncingSteps) 19f else 24f
            tvMetricStepsSub.text = if (st.syncingSteps) {
                "Syncing from SR116…"
            } else {
                st.todaySteps?.let { "${it.calories} kcal · ${it.distanceMeters} m" } ?: "Tap for chart"
            }

            tvMetricSleep.text = if (st.syncingSleep) {
                "Syncing..."
            } else {
                st.latestSleep?.let { "${it.totalMinutes / 60}h ${it.totalMinutes % 60}m" } ?: "--"
            }
            tvMetricSleep.setTextColor(if (st.syncingSleep) COLOR_CYAN else COLOR_TEXT)
            tvMetricSleep.textSize = if (st.syncingSleep) 19f else 24f
            tvMetricSleepSub.text = if (st.syncingSleep) {
                "Syncing sleep…"
            } else {
                st.latestSleep?.let { "D ${it.deepMinutes}m · L ${it.lightMinutes}m · R ${it.remMinutes}m" }
                    ?: "Tap for chart"
            }

            val dlgMetric = activeHealthDialogMetric
            val dlgBtn = activeHealthMeasureBtn
            if (dlgMetric != null && dlgBtn != null) {
                updateMeasureButtonVisual(dlgBtn, dlgMetric, isMetricMeasuring(st, dlgMetric))
                activeHealthStatusTv?.let { updateHealthStatusLine(it, st, dlgMetric) }
                activeHealthIntervalTv?.text = formatVitalsIntervalWithNext(
                    dlgMetric,
                    if (dlgMetric == "vitals") st.settings.vitalsIntervalMin else st.settings.stepsSyncIntervalMin,
                    st.nextVitalsAutoAtMs,
                )
                if (st.healthRevision != lastDialogHealthRevision) {
                    lastDialogHealthRevision = st.healthRevision
                    activeHealthDialogRefresher?.invoke()
                }
            }

            swAutoHcDaily.isChecked = st.settings.autoHealthExportDaily
            tvSyncBadge.text = when {
                st.lastSyncText.isNotBlank() -> st.lastSyncText
                st.settings.lastAutoHealthExportDate.isNotBlank() ->
                    "Last daily export: ${st.settings.lastAutoHealthExportDate}"
                else -> "Exports daily automatically when Health Connect is authorized"
            }

            // Tab 2: Settings
            tvRingDetail.text = buildString {
                append(st.ringName ?: "SR116-07A9")
                st.ringAddress?.let { append(" ($it)") }
                append("\nStatus: ").append(st.ringStatusText)
                st.firmware?.let { append(" · ").append(it) }
            }
            if (st.physicalTapCaptureActive) {
                tvPhysicalTapStatus.text = "Physical 1x–4x Tap Capture: Active (Shizuku · Short Video blocked)"
                tvPhysicalTapStatus.setTextColor(COLOR_EMERALD)
                tapGrantRow.visibility = View.GONE
            } else {
                val shizukuState = ShizukuPermissionHelper.getState(this)
                tvPhysicalTapStatus.text = when (shizukuState) {
                    ShizukuGrantState.READY, ShizukuGrantState.PERMISSION_REQUIRED ->
                        "Physical Tap Capture: Ready — tap Enable via Shizuku"
                    ShizukuGrantState.NOT_RUNNING ->
                        "Physical Tap Capture: Start Shizuku to enable 1x–3x taps"
                    ShizukuGrantState.UNSUPPORTED_VERSION ->
                        "Physical Tap Capture: Update Shizuku (v11+) to enable"
                    else ->
                        "Physical Tap Capture: Install & start Shizuku to enable"
                }
                tvPhysicalTapStatus.setTextColor(
                    if (shizukuState == ShizukuGrantState.READY || shizukuState == ShizukuGrantState.PERMISSION_REQUIRED) {
                        COLOR_CYAN
                    } else {
                        COLOR_GREY_OFF
                    },
                )
                btnShizukuGrant.text = when {
                    shizukuGrantInFlight -> "Enabling…"
                    shizukuState == ShizukuGrantState.NOT_RUNNING -> "Open Shizuku"
                    shizukuState == ShizukuGrantState.NOT_INSTALLED -> "Get Shizuku"
                    shizukuState == ShizukuGrantState.UNSUPPORTED_VERSION -> "Update Shizuku"
                    else -> "Enable via Shizuku"
                }
                btnShizukuGrant.isEnabled = !shizukuGrantInFlight
                tapGrantRow.visibility = View.VISIBLE
            }

            btnRingConnect.text = if (st.ringConnected) "Connected" else "Connect"
            styleConnectButton(btnRingConnect, connected = st.ringConnected)

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val batteryOk = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(st.batteryUnrestricted)
            val autostartOk = st.autostartConfigured
            val companionOk = isCompanionRingAssociated()
            btnRingBattery.text = "Battery"
            styleConnectButton(btnRingBattery, connected = batteryOk)
            btnRingAutostart.text = "Autostart"
            styleConnectButton(btnRingAutostart, connected = autostartOk)
            btnRingBind.text = "Bind Ring"
            styleConnectButton(btnRingBind, connected = companionOk)

            swHoldVoice.isChecked = st.settings.holdVoiceEnabled
            tvRowHoldStartVal.text = st.settings.holdStartAction.label
            tvRowHoldEndVal.text = st.settings.holdEndAction.label
            tvRowTap1Val.text = st.settings.tap1Action.label
            tvRowTap2Val.text = st.settings.tap2Action.label
            tvRowTap3Val.text = st.settings.tap3Action.label
            tvRowTap4Val.text = st.settings.tap4Action.label
            swTasker.isChecked = st.settings.taskerBroadcastsEnabled
            val overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
            btnFlashOverlayPerm.text = if (overlayGranted) "Active" else "Grant"
            btnFlashOverlayPerm.setTextColor(if (overlayGranted) COLOR_EMERALD else COLOR_DARK_INK)
            btnFlashOverlayPerm.background = if (overlayGranted) {
                makeRoundedRect(withAlpha(COLOR_EMERALD, 0x22), COLOR_EMERALD, 99)
            } else {
                makeRippleSurface(COLOR_EMERALD, COLOR_EMERALD, 99, COLOR_RIPPLE_LIGHT)
            }
        } finally {
            syncingControls = false
        }
    }

    private fun styleConnectButton(btn: Button, connected: Boolean) {
        btn.background = if (connected) {
            makeRippleSurface(withAlpha(COLOR_EMERALD, 0x26), COLOR_EMERALD, 13, COLOR_RIPPLE_LIGHT)
        } else {
            val base = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(COLOR_EMERALD, COLOR_TEAL)).apply {
                cornerRadius = dp(13).toFloat()
            }
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(13).toFloat()
            }
            RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE_LIGHT), base, mask)
        }
        btn.setTextColor(if (connected) COLOR_EMERALD else COLOR_DARK_INK)
    }

    private fun measureLabelFor(metric: String): String = when (metric) {
        "vitals" -> "Measure Now"
        "steps" -> "Sync Steps from Ring"
        else -> "Sync Sleep from Ring"
    }

    private fun activeProgressLabelFor(metric: String): String =
        if (metric == "vitals") "Measuring..." else "Syncing..."

    private fun isMetricMeasuring(st: RinglyUiState, metric: String): Boolean = when (metric) {
        "vitals" -> st.measuringHr || st.measuringSpo2
        "steps" -> st.syncingSteps
        else -> st.syncingSleep
    }

    private fun formatVitalsIntervalWithNext(metric: String, mins: Int, nextAutoAtMs: Long): String {
        val base = formatInterval(mins)
        if (metric != "vitals" || mins <= 0 || nextAutoAtMs <= System.currentTimeMillis()) return base
        return "$base · Next ${timeFmt.format(Date(nextAutoAtMs))}"
    }

    private fun updateHealthStatusLine(tv: TextView, st: RinglyUiState, metric: String) {
        val msg = if (metric == "vitals") st.vitalsMeasureStatus else ""
        if (msg.isBlank()) {
            tv.visibility = View.GONE
        } else {
            tv.text = msg
            tv.setTextColor(
                when {
                    msg.startsWith("Saved") || msg.startsWith("HR ") || msg.startsWith("O2 ") -> COLOR_EMERALD
                    msg.startsWith("No ") || msg.startsWith("Ring not") -> COLOR_GREY_OFF
                    else -> COLOR_CYAN
                },
            )
            tv.visibility = View.VISIBLE
        }
    }

    private fun updateMeasureButtonVisual(btn: Button, metric: String, measuring: Boolean) {
        if (measuring) {
            btn.text = activeProgressLabelFor(metric)
            btn.setTextColor(COLOR_CYAN)
            btn.background = makeRippleSurface(withAlpha(COLOR_CYAN, 0x22), COLOR_CYAN, 13, COLOR_RIPPLE_CYAN)
        } else {
            btn.text = measureLabelFor(metric)
            val base = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(COLOR_EMERALD, COLOR_CYAN)).apply {
                cornerRadius = dp(13).toFloat()
            }
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(13).toFloat()
            }
            btn.background = RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE_LIGHT), base, mask)
            btn.setTextColor(COLOR_DARK_INK)
        }
    }

    private fun resolveThinkingOptions(st: RinglyUiState): List<ThinkingOption> {
        val activeModel = st.settings.activeHostOrNull()?.paseoModel ?: "auto"
        val model = st.paseoModels.firstOrNull { it.id == activeModel } ?: st.paseoModels.firstOrNull()
        val opts = model?.thinkingOptions.orEmpty()
        if (opts.isEmpty()) return RinglySettingsStore.DEFAULT_THINKING_OPTIONS
        return if (opts.any { it.id == "auto" }) opts else listOf(ThinkingOption("auto", "Auto")) + opts
    }

    private fun resolvePermissionModeOptions(st: RinglyUiState): List<PermissionModeOption> {
        val activeModel = st.settings.activeHostOrNull()?.paseoModel ?: "auto"
        val model = st.paseoModels.firstOrNull { it.id == activeModel } ?: st.paseoModels.firstOrNull()
        val effectiveRoot = (if (activeModel == "auto") st.paseoDefaultProvider else activeModel)
            .trim()
            .substringBefore("/")
            .lowercase()
        val opts = model?.modeOptions?.takeIf { it.isNotEmpty() }
            ?: st.paseoProviderModes[effectiveRoot].orEmpty()
        if (opts.isEmpty()) return RinglySettingsStore.DEFAULT_PERMISSION_MODE_OPTIONS
        return if (opts.any { it.id == "full_access" }) opts
        else RinglySettingsStore.DEFAULT_PERMISSION_MODE_OPTIONS + opts
    }

    private fun formatInterval(mins: Int): String = when {
        mins <= 0 -> "Manual only"
        mins < 60 -> "Every ${mins}m"
        mins % 60 == 0 -> "Every ${mins / 60}h"
        else -> "Every ${mins}m"
    }

    // --- Pickers ---

    private fun showVoiceLanguagePicker() {
        val labels = listOf("Auto (Italian & English)", "Italiano (forced)", "English (forced)")
        val ids = listOf("auto", "it", "en")
        val sel = ids.indexOf(latestState.settings.voiceLanguage)
        showSaturnListDialog("Voice Language", labels, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(latestState.settings.copy(voiceLanguage = ids[which]))
        }
    }

    private fun showOutputPolicyPicker() {
        val items = listOf(SpeakPolicy.EARBUDS_ONLY, SpeakPolicy.ALWAYS, SpeakPolicy.NEVER)
        val sel = items.indexOf(latestState.settings.outputPolicy)
        showSaturnListDialog("Voice Output Routing", items.map { it.label }, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(latestState.settings.copy(outputPolicy = items[which]))
        }
    }

    private fun showPaseoModelPicker() {
        val models = latestState.paseoModels
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val providers = listOf("all") + models.map { it.provider }.filter { it.isNotBlank() && it != "auto" }.distinct()
        showSearchableModelDialog(
            title = "${activeHost.name} Model (${models.size})",
            items = models.map { Triple(it.id, it.label, it.provider) },
            selectedId = activeHost.paseoModel,
            providers = providers,
        ) { chosenId ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoModel = chosenId) },
            )
        }
    }

    private fun showSearchableModelDialog(
        title: String,
        items: List<Triple<String, String, String>>,
        selectedId: String,
        providers: List<String>,
        onPick: (String) -> Unit,
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 20)
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            TextView(this).apply {
                text = title
                textSize = 16.5f
                setTextColor(COLOR_TEXT)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        head.addView(
            makeSecondaryButton("Close") { dialog.dismiss() }.apply {
                minHeight = dp(34)
                minimumHeight = dp(34)
                setPadding(dp(12), dp(5), dp(12), dp(5))
            },
        )
        root.addView(head)

        val searchEt = makeEditText("Search models…", password = false)
        root.addView(searchEt, marginLp(top = 10))

        var activeProvider = "all"
        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pillViews = HashMap<String, TextView>()

        fun refreshList() {
            val q = searchEt.text.toString().trim().lowercase()
            listContainer.removeAllViews()
            val filtered = items.filter { (id, label, prov) ->
                val provOk = activeProvider == "all" || id == "auto" || prov == activeProvider
                val qOk = q.isEmpty() ||
                    label.lowercase().contains(q) ||
                    id.lowercase().contains(q) ||
                    prov.lowercase().contains(q)
                provOk && qOk
            }
            if (filtered.isEmpty()) {
                listContainer.addView(
                    TextView(this).apply {
                        text = "No matching models"
                        textSize = 13f
                        setTextColor(COLOR_MUTED)
                        gravity = Gravity.CENTER
                        setPadding(0, dp(20), 0, dp(20))
                    },
                )
                return
            }
            filtered.forEach { (id, label, _) ->
                val active = id == selectedId
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(13), dp(11), dp(13), dp(11))
                    background = makeRippleSurface(
                        if (active) COLOR_TAB_ACTIVE else COLOR_SURFACE,
                        if (active) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                        12,
                        COLOR_RIPPLE_CYAN,
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPick(id)
                        dialog.dismiss()
                    }
                }
                row.addView(
                    TextView(this).apply {
                        text = label
                        textSize = 13.5f
                        setTextColor(if (active) COLOR_EMERALD else COLOR_TEXT)
                        typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                if (active) {
                    row.addView(
                        TextView(this).apply {
                            text = "✓"
                            textSize = 13.5f
                            setTextColor(COLOR_EMERALD)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(8), 0, 0, 0)
                        },
                    )
                }
                listContainer.addView(row, marginLp(top = 6))
            }
        }

        if (providers.size > 2) {
            val pillRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            providers.chunked(4).forEachIndexed { rIdx, chunk ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START
                }
                chunk.forEach { prov ->
                    val tv = TextView(this).apply {
                        text = if (prov == "all") "All" else prov
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(11), dp(6), dp(11), dp(6))
                        setOnClickListener {
                            activeProvider = prov
                            pillViews.forEach { (k, v) ->
                                val sel = k == activeProvider
                                v.setTextColor(if (sel) COLOR_EMERALD else COLOR_MUTED)
                                v.background = makeRoundedRect(
                                    if (sel) withAlpha(COLOR_EMERALD, 0x24) else COLOR_SURFACE,
                                    if (sel) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                                    99,
                                )
                            }
                            refreshList()
                        }
                    }
                    val sel = prov == activeProvider
                    tv.setTextColor(if (sel) COLOR_EMERALD else COLOR_MUTED)
                    tv.background = makeRoundedRect(
                        if (sel) withAlpha(COLOR_EMERALD, 0x24) else COLOR_SURFACE,
                        if (sel) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                        99,
                    )
                    pillViews[prov] = tv
                    row.addView(tv, wrapLp(right = 6))
                }
                pillRows.addView(row, marginLp(top = if (rIdx == 0) 10 else 6))
            }
            root.addView(pillRows)
        }

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.46f).toInt(),
            ).apply { topMargin = dp(8) }
        }
        root.addView(scroll)
        refreshList()

        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    private fun showPaseoAccountPicker() {
        val accounts = latestState.paseoAccounts
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val effectiveRoot = (if (activeHost.paseoModel == "auto") latestState.paseoDefaultProvider else activeHost.paseoModel)
            .trim()
            .substringBefore("/")
            .lowercase()
        val defAcc = if (effectiveRoot == "antigravity") {
            accounts.firstOrNull { it.isDefaultAgy } ?: accounts.firstOrNull()
        } else {
            accounts.firstOrNull { it.isDefaultWeb } ?: accounts.firstOrNull()
        }
        val labels = ArrayList<String>()
        val ids = ArrayList<String>()
        labels.add(if (defAcc != null) "Auto (${defAcc.email.ifBlank { defAcc.label }})" else "Auto")
        ids.add("auto")
        accounts.forEach { acc ->
            labels.add(acc.email.ifBlank { acc.label })
            ids.add(acc.id)
        }
        val sel = ids.indexOf(activeHost.paseoAccountId)
        showSaturnListDialog("Paseo Account", labels, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoAccountId = ids[which]) },
            )
        }
    }

    private fun formatAutoArchive(mins: Int): String = when {
        mins <= 0 -> "Never (Off)"
        mins < 60 -> "After ${mins} min idle"
        mins % 60 == 0 -> {
            val h = mins / 60
            "After $h ${if (h == 1) "hour" else "hours"} idle"
        }
        else -> "After ${mins} min idle"
    }

    private fun showPaseoProjectPicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val projs = latestState.paseoProjects.ifEmpty {
            listOf(com.ringly.app.config.PaseoProjectOption("root", "/", "/"))
        }
        val labels = projs.map { if (it.name == it.path) it.path else "${it.name} · ${it.path}" }
        val sel = projs.indexOfFirst { it.path == activeHost.paseoProjectPath }
        showSaturnListDialog("Ringly Session Project", labels, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoProjectPath = projs[which].path) },
            )
        }
    }

    private fun showPaseoAutoArchivePicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val opts = RinglySettingsStore.AUTO_ARCHIVE_OPTIONS_MIN
        val labels = opts.map { formatAutoArchive(it) }
        val sel = opts.indexOf(activeHost.paseoAutoArchiveMin)
        showSaturnListDialog("Idle Ringly Chat Timeout", labels, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoAutoArchiveMin = opts[which]) },
            )
        }
    }

    private fun showPaseoIdleActionPicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val labels = listOf("Archive chat", "Delete chat permanently")
        val ids = listOf("archive", "delete")
        val sel = ids.indexOf(activeHost.paseoAutoArchiveAction)
        showSaturnListDialog("When Idle Chat Expires", labels, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoAutoArchiveAction = ids[which]) },
            )
        }
    }

    private fun showPaseoThinkingPicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val opts = resolveThinkingOptions(latestState)
        val sel = opts.indexOfFirst { it.id == activeHost.paseoThinkingLevel }
        showSaturnListDialog("Paseo Thinking Level", opts.map { it.label }, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoThinkingLevel = opts[which].id) },
            )
        }
    }

    private fun showPaseoPermissionModePicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val opts = resolvePermissionModeOptions(latestState)
        val effectiveId =
            if (opts.any { it.id == activeHost.paseoPermissionMode }) activeHost.paseoPermissionMode
            else "full_access"
        val sel = opts.indexOfFirst { it.id == effectiveId }.coerceAtLeast(0)
        showSaturnListDialog("Permission Level", opts.map { it.label }, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoPermissionMode = opts[which].id) },
            )
        }
    }

    private fun showTtsEnginePicker() {
        val activeHost = latestState.settings.activeHostOrNull() ?: return
        val items = TtsEngineMode.entries
        val sel = items.indexOf(activeHost.paseoTtsMode)
        showSaturnListDialog("Voice Synthesis Engine", items.map { it.label }, selectedIndex = sel) { which ->
            RingForegroundService.instance?.updateSettings(
                latestState.settings.withActiveHostUpdated { it.copy(paseoTtsMode = items[which]) },
            )
        }
    }

    private fun showGesturePicker(
        title: String,
        items: List<GestureAction> = GestureAction.entries,
        onSelect: (GestureAction) -> Unit,
    ) {
        showSaturnListDialog(title, items.map { it.label }) { which -> onSelect(items[which]) }
    }

    private fun showIntervalPicker(statTitle: String, onSelect: (Int) -> Unit) {
        val mins = RinglySettingsStore.INTERVAL_OPTIONS_MIN
        val labels = mins.map { formatInterval(it) }
        showSaturnListDialog("$statTitle Auto-Measure", labels) { which -> onSelect(mins[which]) }
    }

    /** Saturn-themed list picker replacing framework AlertDialog (zero purple buttons/accents). */
    private fun showSaturnListDialog(
        title: String,
        labels: List<String>,
        selectedIndex: Int = -1,
        onSelect: (Int) -> Unit,
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 20)
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            TextView(this).apply {
                text = title
                textSize = 16.5f
                setTextColor(COLOR_TEXT)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        head.addView(
            makeSecondaryButton("Close") { dialog.dismiss() }.apply {
                minHeight = dp(34)
                minimumHeight = dp(34)
                setPadding(dp(12), dp(5), dp(12), dp(5))
            },
        )
        root.addView(head)

        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        labels.forEachIndexed { idx, label ->
            val active = idx == selectedIndex
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(13), dp(11), dp(13), dp(11))
                background = makeRippleSurface(
                    if (active) COLOR_TAB_ACTIVE else COLOR_SURFACE,
                    if (active) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                    12,
                    COLOR_RIPPLE_CYAN,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onSelect(idx)
                    dialog.dismiss()
                }
            }
            row.addView(
                TextView(this).apply {
                    text = label
                    textSize = 13.5f
                    setTextColor(if (active) COLOR_EMERALD else COLOR_TEXT)
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            if (active) {
                row.addView(
                    TextView(this).apply {
                        text = "✓"
                        textSize = 13.5f
                        setTextColor(COLOR_EMERALD)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(8), 0, 0, 0)
                    },
                )
            }
            listCol.addView(row, marginLp(top = 6))
        }

        val scroll = ScrollView(this).apply {
            addView(listCol)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    /** Saturn-themed confirmation/action dialog replacing framework AlertDialog (zero purple). */
    private fun showSaturnConfirmDialog(
        title: String,
        message: String,
        positiveLabel: String,
        destructive: Boolean = false,
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null,
        negativeLabel: String = "Cancel",
        onPositive: () -> Unit,
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedRect(COLOR_CARD, COLOR_TEAL_BORDER, 20)
            addView(
                TextView(this@MainActivity).apply {
                    text = title
                    textSize = 18f
                    setTextColor(COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = message
                    textSize = 13f
                    setTextColor(COLOR_MUTED)
                    setPadding(0, dp(8), 0, dp(16))
                },
            )
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            makeSecondaryButton(negativeLabel) { dialog.dismiss() },
            weightLp(1f, right = 8),
        )
        if (!neutralLabel.isNullOrBlank() && onNeutral != null) {
            btnRow.addView(
                makeSecondaryButton(neutralLabel) {
                    dialog.dismiss()
                    onNeutral()
                },
                weightLp(1f, right = 8),
            )
        }
        val positiveBtn = if (destructive) {
            Button(this).apply {
                text = positiveLabel
                isAllCaps = false
                maxLines = 1
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(COLOR_DANGER)
                background = makeRippleSurface(
                    withAlpha(COLOR_DANGER, 0x26),
                    COLOR_DANGER,
                    13,
                    withAlpha(COLOR_DANGER, 0x55),
                )
                setPadding(dp(10), dp(11), dp(10), dp(11))
                minHeight = dp(44)
                minimumHeight = dp(44)
                stateListAnimator = null
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    dialog.dismiss()
                    onPositive()
                }
                attachPressScale(this)
            }
        } else {
            makeGradientButton(positiveLabel, COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
                dialog.dismiss()
                onPositive()
            }
        }
        btnRow.addView(positiveBtn, weightLp(1f))
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    // --- UI Component Builders ---

    private fun wrapScroll(content: View): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        overScrollMode = View.OVER_SCROLL_ALWAYS
        addView(content)
    }

    private fun makeCard(topMarginDp: Int = 0): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = makeRoundedRect(COLOR_CARD, COLOR_CARD_BORDER, 18)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topMarginDp) }
    }

    private fun makeVitalTile(
        label: String,
        accentColor: Int,
        onClick: () -> Unit,
    ): Triple<LinearLayout, TextView, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRippleSurface(COLOR_CARD, COLOR_CARD_BORDER, 16, withAlpha(accentColor, 0x44))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        attachPressScale(box)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(accentColor)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.08f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        head.addView(
            TextView(this).apply {
                text = "›"
                textSize = 16f
                setTextColor(accentColor)
            },
        )

        val tvVal = TextView(this).apply {
            text = "--"
            textSize = 24f
            setTextColor(COLOR_TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(2))
            maxLines = 1
        }
        val tvSub = TextView(this).apply {
            text = "Tap for chart"
            textSize = 11.5f
            setTextColor(COLOR_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        box.addView(head)
        box.addView(tvVal)
        box.addView(tvSub)
        return Triple(box, tvVal, tvSub)
    }

    private fun makeSectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(COLOR_CYAN)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.1f
        setPadding(0, 0, 0, dp(4))
    }

    private fun makePickerRow(label: String, initialValue: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 13, COLOR_RIPPLE_CYAN)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(
            TextView(this).apply {
                text = label
                textSize = 11.5f
                setTextColor(COLOR_MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val tvValue = TextView(this).apply {
            text = initialValue
            textSize = 14f
            setTextColor(COLOR_EMERALD)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), dp(8), 0)
        }
        textCol.addView(tvValue)
        row.addView(textCol)
        row.addView(
            TextView(this).apply {
                text = "›"
                textSize = 20f
                setTextColor(COLOR_CYAN)
                setPadding(dp(4), 0, 0, 0)
            },
        )
        attachPressScale(row)
        return row to tvValue
    }

    private fun makeStyledSwitch(onChange: (Boolean) -> Unit): Switch = Switch(this).apply {
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(COLOR_EMERALD, COLOR_GREY_OFF),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(COLOR_TEAL_DARK, COLOR_SURFACE_BORDER),
        )
        setOnCheckedChangeListener { v, checked ->
            if (!syncingControls) v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onChange(checked)
        }
    }

    private fun makeSwitchRow(label: String, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(COLOR_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val sw = makeStyledSwitch(onChange)
        row.addView(tv)
        row.addView(sw)
        return row to sw
    }

    private fun makeSmallIconButton(symbol: String, enabled: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = symbol
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(if (enabled) COLOR_TEXT else COLOR_GREY_OFF)
        alpha = if (enabled) 1f else 0.35f
        isEnabled = enabled
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 9, COLOR_RIPPLE_CYAN)
        if (enabled) {
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
            attachPressScale(this)
        }
    }

    private fun makeEditText(hintText: String, password: Boolean): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(COLOR_MUTED)
        setTextColor(COLOR_TEXT)
        textSize = 13.5f
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = makeRoundedRect(COLOR_INPUT, COLOR_SURFACE_BORDER, 12)
        isSingleLine = true
        inputType = if (password) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT
        }
    }

    private fun makeGradientButton(
        label: String,
        startColor: Int,
        endColor: Int,
        textColor: Int,
        onClick: () -> Unit,
    ): Button {
        val base = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(startColor, endColor)).apply {
            cornerRadius = dp(13).toFloat()
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(13).toFloat()
        }
        return Button(this).apply {
            text = label
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textColor)
            background = RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE_LIGHT), base, mask)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            minHeight = dp(44)
            minimumHeight = dp(44)
            stateListAnimator = null
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
            attachPressScale(this)
        }
    }

    private fun makeSecondaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(COLOR_TEXT)
        background = makeRippleSurface(COLOR_SURFACE, COLOR_SURFACE_BORDER, 13, COLOR_RIPPLE_CYAN)
        setPadding(dp(10), dp(11), dp(10), dp(11))
        minHeight = dp(44)
        minimumHeight = dp(44)
        stateListAnimator = null
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onClick()
        }
        attachPressScale(this)
    }

    private fun makeStatusPill(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 10.5f
        maxLines = 1
        setTextColor(COLOR_GREY_OFF)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 99)
    }

    private fun updatePill(pill: TextView, text: String, accentColor: Int) {
        pill.text = text
        pill.setTextColor(accentColor)
        pill.background = makeRoundedRect(
            fillColor = withAlpha(accentColor, 0x22),
            strokeColor = withAlpha(accentColor, 0x77),
            radiusDp = 99,
        )
    }

    private fun makeRoundedRect(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) setStroke(dp(1), strokeColor)
        }

    private fun makeRippleSurface(fillColor: Int, strokeColor: Int, radiusDp: Int, rippleColor: Int): Drawable {
        val content = makeRoundedRect(fillColor, strokeColor, radiusDp)
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(radiusDp).toFloat()
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.965f).scaleY(0.965f).alpha(0.86f).setDuration(65).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start()
                }
            }
            false
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    private fun weightLp(
        weight: Float,
        left: Int = 0,
        right: Int = 0,
        matchHeight: Boolean = false,
    ): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            0,
            if (matchHeight) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
            weight,
        ).apply { setMargins(dp(left), 0, dp(right), 0) }

    private fun wrapLp(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(left), dp(top), dp(right), dp(bottom))
        }

    private fun marginLp(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(left), dp(top), dp(right), dp(bottom))
        }

    private fun onGrantViaShizukuClicked() {
        when (ShizukuPermissionHelper.getState(this)) {
            ShizukuGrantState.ALREADY_GRANTED, ShizukuGrantState.READY -> {
                RingForegroundService.instance?.ensureHidMonitorStarted(fromForegroundUi = true)
                latestState = RingForegroundService.state.value
                render(latestState)
                toast("Shizuku tap capture enabled (Short Video Controls blocked)")
            }
            ShizukuGrantState.PERMISSION_REQUIRED -> {
                shizukuGrantInFlight = true
                render(latestState)
                runCatching {
                    Shizuku.requestPermission(ShizukuPermissionHelper.REQUEST_CODE_SHIZUKU)
                }.onFailure { err ->
                    shizukuGrantInFlight = false
                    render(latestState)
                    toast("Shizuku request failed: ${err.message}")
                }
            }
            ShizukuGrantState.NOT_RUNNING -> {
                pendingShizukuAutoGrant = true
                if (ShizukuPermissionHelper.launchShizukuApp(this)) {
                    toast("Start Shizuku, then return — Ringly will connect automatically")
                } else {
                    pendingShizukuAutoGrant = false
                    showShizukuSetupDialog()
                }
            }
            ShizukuGrantState.NOT_INSTALLED -> showShizukuSetupDialog()
            ShizukuGrantState.UNSUPPORTED_VERSION -> {
                toast("Update Shizuku to v11+ to enable tap remapping")
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuPermissionHelper.SHIZUKU_WEBSITE)))
                }
            }
        }
    }

    private fun showShizukuSetupDialog() {
        showSaturnConfirmDialog(
            title = "Enable 1x–4x Tap Capture",
            message = "Tap remapping & Short Video suppression run through Shizuku (no root, no AccessibilityService).\n\n" +
                "Install & start Shizuku via Wireless Debugging, then return to Ringly.",
            positiveLabel = "Get Shizuku",
            negativeLabel = "Close",
            onPositive = {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuPermissionHelper.SHIZUKU_WEBSITE)))
                }
            },
        )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        @Volatile var isForeground = false

        // Saturn Superwallpaper Emerald -> Jade Teal -> Glacial Sky Blue Palette (zero orange/amber)
        private val COLOR_BG = Color.parseColor("#050C0B")
        private val COLOR_NAV_BG = Color.parseColor("#081412")
        private val COLOR_CARD = Color.parseColor("#0B1715")
        private val COLOR_CARD_BORDER = Color.parseColor("#17332E")
        private val COLOR_SURFACE = Color.parseColor("#102320")
        private val COLOR_SURFACE_BORDER = Color.parseColor("#1F443D")
        private val COLOR_INPUT = Color.parseColor("#071210")
        private val COLOR_TAB_ACTIVE = Color.parseColor("#122D28")
        private val COLOR_TEAL_BORDER = Color.parseColor("#1F6B5E")
        private val COLOR_TEAL_DARK = Color.parseColor("#134E4A")
        private val COLOR_EMERALD = Color.parseColor("#22D37A")
        private val COLOR_TEAL = Color.parseColor("#14B8A6")
        private val COLOR_TEAL_BRIGHT = Color.parseColor("#2DD4BF")
        private val COLOR_CYAN = Color.parseColor("#38BDF8")
        private val COLOR_ICE_BLUE = Color.parseColor("#7DD3FC")
        private val COLOR_TEXT = Color.parseColor("#ECFDF8")
        private val COLOR_MUTED = Color.parseColor("#7FA9A0")
        private val COLOR_GREY_OFF = Color.parseColor("#7D8A90")
        private val COLOR_DANGER = Color.parseColor("#F87171")
        private val COLOR_DARK_INK = Color.parseColor("#041612")
        private val COLOR_RIPPLE_CYAN = Color.parseColor("#4438BDF8")
        private val COLOR_RIPPLE_LIGHT = Color.parseColor("#55FFFFFF")
    }
}
