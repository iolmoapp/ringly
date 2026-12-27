package com.ringly.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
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
import android.graphics.Color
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
import com.ringly.app.ai.GemWebClient
import com.ringly.app.config.GemMcpServerRecord
import com.ringly.app.config.GemSkillRecord
import com.ringly.app.config.GestureAction
import com.ringly.app.config.MicSourceId
import com.ringly.app.config.RinglySettingsStore
import com.ringly.app.config.SpeakPolicy
import com.ringly.app.config.ThinkingOption
import com.ringly.app.config.TtsEngineMode
import com.ringly.app.config.VoicePlatformId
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
 *   Tab 0 (Left):   Platforms (3 platforms enable/disable + priority order, Paseo & Gemini 3/4 thinking)
 *   Tab 1 (Middle): Orbit (default home — Saturn orb, Find Ring/Stop, clickable chronological health charts + Sleep)
 *   Tab 2 (Right):  Settings (Ring hardware Connected/Connect, Mic input priority, Output policy, Tap remapper)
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
    private lateinit var platformListContainer: LinearLayout
    private var lastPlatformOrderSig: String = ""

    // Dynamic platform card references (re-rendered in priority order)
    private var tvPaseoStatus: TextView? = null
    private var etPaseoUrl: EditText? = null
    private var btnPaseoConnect: Button? = null
    private var tvPaseoModelVal: TextView? = null
    private var rowPaseoAccount: View? = null
    private var tvPaseoAccountVal: TextView? = null
    private var tvPaseoThinkingVal: TextView? = null
    private var tvPaseoTtsVal: TextView? = null
    private var tvPaseoProjectVal: TextView? = null
    private var tvPaseoAutoArchiveVal: TextView? = null
    private var rowPaseoIdleAction: View? = null
    private var tvPaseoIdleActionVal: TextView? = null
    private var tvGemStatus: TextView? = null
    private var btnGemSignIn: Button? = null
    private var tvGemAccountVal: TextView? = null
    private var tvGemModelVal: TextView? = null
    private var tvGemThinkingVal: TextView? = null
    private var tvGemIdleResetVal: TextView? = null
    private var tvGemSkillsVal: TextView? = null
    private var tvGemMcpsVal: TextView? = null
    private var btnGemOpenChat: Button? = null
    private var activeSkillsDialogRefresher: (() -> Unit)? = null
    private var lastSkillsDialogSig: String = ""
    private var activeMcpsDialogRefresher: (() -> Unit)? = null
    private var lastMcpsDialogSig: String = ""
    private val platformSwitches = HashMap<VoicePlatformId, Switch>()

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
    private lateinit var swTapsOnlyWhenLocked: Switch
    private lateinit var swTasker: Switch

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
            render(latestState)
            if (pendingShizukuAutoGrant && !shizukuGrantInFlight && !ShizukuPermissionHelper.hasReadLogs(this)) {
                pendingShizukuAutoGrant = false
                onGrantViaShizukuClicked()
            }
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { render(latestState) }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuPermissionHelper.REQUEST_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        runOnUiThread {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                runShizukuReadLogsGrant()
            } else {
                shizukuGrantInFlight = false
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
        val hasPairedRing = RingForegroundService.state.value.ringConnected ||
            !RinglySettingsStore(this).getRingAddress().isNullOrBlank()
        if (hasPairedRing) {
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
                    toast("READ_LOGS allowed (1x–4x background taps active)")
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

    // --- TAB 0 (LEFT): PLATFORMS (3 Enable/Disable + Priority Order) ---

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

        val prioHeader = TextView(this).apply {
            text = "PLATFORM PRIORITY ORDER (FALLBACK TOP → BOTTOM)"
            textSize = 11f
            setTextColor(COLOR_CYAN)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(4), dp(14), dp(4), dp(2))
        }
        col.addView(prioHeader)

        platformListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(platformListContainer)
        rebuildPlatformCards(VoicePlatformId.DEFAULT_ORDER)

        return col
    }

    private fun rebuildPlatformCards(order: List<VoicePlatformId>) {
        val normalized = VoicePlatformId.normalize(order)
        val sig = normalized.joinToString(",") { it.id }
        if (sig == lastPlatformOrderSig && platformListContainer.childCount == normalized.size) return
        lastPlatformOrderSig = sig

        val savedUrl = etPaseoUrl?.text?.toString()

        platformListContainer.removeAllViews()
        platformSwitches.clear()
        tvPaseoStatus = null
        etPaseoUrl = null
        btnPaseoConnect = null
        tvPaseoModelVal = null
        rowPaseoAccount = null
        tvPaseoAccountVal = null
        tvPaseoThinkingVal = null
        tvPaseoTtsVal = null
        tvPaseoProjectVal = null
        tvPaseoAutoArchiveVal = null
        rowPaseoIdleAction = null
        tvPaseoIdleActionVal = null
        tvGemStatus = null
        btnGemSignIn = null
        tvGemAccountVal = null
        tvGemModelVal = null
        tvGemThinkingVal = null
        tvGemIdleResetVal = null
        tvGemSkillsVal = null
        tvGemMcpsVal = null
        btnGemOpenChat = null

        normalized.forEachIndexed { idx, plat ->
            val card = makeCard(topMarginDp = 10)

            // Header row: #Rank badge + Name/Subtitle + Up/Down reorder + Enable switch
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val rankBadge = TextView(this).apply {
                text = "#${idx + 1}"
                textSize = 12f
                setTextColor(COLOR_CYAN)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = makeRoundedRect(withAlpha(COLOR_CYAN, 0x24), withAlpha(COLOR_CYAN, 0x77), 8)
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(6)
                }
            }
            titleCol.addView(
                TextView(this).apply {
                    text = plat.label
                    textSize = 15.5f
                    setTextColor(COLOR_TEXT)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            titleCol.addView(
                TextView(this).apply {
                    text = plat.subtitle
                    textSize = 11.5f
                    setTextColor(COLOR_MUTED)
                    maxLines = 2
                },
            )
            val btnUp = makeSmallIconButton("↑", enabled = idx > 0) {
                movePlatformPriority(idx, -1)
            }
            val btnDown = makeSmallIconButton("↓", enabled = idx < normalized.size - 1) {
                movePlatformPriority(idx, 1)
            }
            val sw = makeStyledSwitch { checked ->
                if (!syncingControls) {
                    val cur = latestState.settings
                    val updated = when (plat) {
                        VoicePlatformId.PASEO -> cur.copy(paseoEnabled = checked)
                        VoicePlatformId.GEMINI_ASSISTANT -> cur.copy(geminiAssistantEnabled = checked)
                    }
                    RingForegroundService.instance?.updateSettings(updated)
                }
            }
            platformSwitches[plat] = sw

            topRow.addView(rankBadge)
            topRow.addView(titleCol)
            topRow.addView(btnUp, wrapLp(right = 4))
            topRow.addView(btnDown, wrapLp(right = 6))
            topRow.addView(sw)
            card.addView(topRow)

            when (plat) {
                VoicePlatformId.PASEO -> {
                    val statusTv = TextView(this).apply {
                        text = "Not paired yet — paste your Paseo pairing URL"
                        textSize = 12.5f
                        setTextColor(COLOR_GREY_OFF)
                        setPadding(0, dp(8), 0, dp(8))
                    }
                    val urlEt = makeEditText("Paste Paseo pairing URL (relay://…)", password = true).apply {
                        if (!savedUrl.isNullOrBlank()) setText(savedUrl)
                    }
                    tvPaseoStatus = statusTv
                    etPaseoUrl = urlEt
                    card.addView(statusTv)
                    card.addView(urlEt)

                    val btns = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(10)
                        }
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
                            toast("Paseo Relay is already connected")
                        } else {
                            val url = etPaseoUrl?.text?.toString()?.trim().orEmpty()
                            if (url.isEmpty()) {
                                toast("Paste a Paseo pairing URL first")
                            } else {
                                RingForegroundService.instance?.updateSettings(
                                    latestState.settings.copy(paseoPairingUrl = url, paseoEnabled = true),
                                    reconnectRelay = true,
                                    syncToPaseo = false,
                                )
                                toast("Saved securely — connecting…")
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
                    val (ttsRow, ttsVal) = makePickerRow("Voice Synthesis Engine", TtsEngineMode.PHONE_NEURAL.label) {
                        showTtsEnginePicker()
                    }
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
                    tvPaseoTtsVal = ttsVal
                    tvPaseoProjectVal = projVal
                    tvPaseoAutoArchiveVal = archVal
                    rowPaseoIdleAction = idleActRow
                    tvPaseoIdleActionVal = idleActVal

                    card.addView(mRow, marginLp(top = 10))
                    card.addView(accRow, marginLp(top = 8))
                    card.addView(tRow, marginLp(top = 8))
                    card.addView(ttsRow, marginLp(top = 8))
                    card.addView(projRow, marginLp(top = 8))
                    card.addView(archRow, marginLp(top = 8))
                    card.addView(idleActRow, marginLp(top = 8))
                    card.addView(
                        makeSecondaryButton("Refresh Paseo Models") {
                            RingForegroundService.instance?.refreshPaseoModels()
                            toast("Refreshing models from Paseo…")
                        },
                        marginLp(top = 8),
                    )
                }

                VoicePlatformId.GEMINI_ASSISTANT -> {
                    val statusTv = TextView(this).apply {
                        text = "Sign in with Google on phone — works offline without Paseo"
                        textSize = 12.5f
                        setTextColor(COLOR_GREY_OFF)
                        setPadding(0, dp(8), 0, dp(8))
                    }
                    tvGemStatus = statusTv
                    card.addView(statusTv)

                    val authBtns = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                    val signInBtn = makeGradientButton("Sign in Account", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
                        val intent = Intent(this, GemLoginActivity::class.java).putExtra(
                            GemLoginActivity.EXTRA_ADD_ACCOUNT,
                            latestState.gemAccounts.isNotEmpty(),
                        )
                        startActivity(intent)
                    }
                    btnGemSignIn = signInBtn
                    authBtns.addView(signInBtn, weightLp(1.15f, right = 6))
                    authBtns.addView(
                        makeSecondaryButton("Paste Cookie") {
                            showGemCookieImportDialog()
                        },
                        weightLp(1f),
                    )
                    card.addView(authBtns)

                    val (gaRow, gaVal) = makePickerRow("Gemini Account (phone-only)", "Auto") {
                        showGemAccountPicker()
                    }
                    val (gmRow, gmVal) = makePickerRow("Gemini Model", "Auto") {
                        showGemModelPicker()
                    }
                    val (gtRow, gtVal) = makePickerRow("Gemini Thinking Level", "Auto") {
                        showGemThinkingPicker()
                    }
                    val (giRow, giVal) = makePickerRow("Idle Chat Reset (deletes old chat)", "${formatAutoArchive(30)} (deletes chat)") {
                        showGemIdleResetPicker()
                    }
                    val (gsRow, gsVal) = makePickerRow("Skills (Markdown instructions)", "None · tap to add or import") {
                        showGemSkillsDialog()
                    }
                    val (gmcpRow, gmcpVal) = makePickerRow("MCP Servers (Remote HTTP / SSE)", "None · tap to add or import") {
                        showGemMcpsDialog()
                    }
                    tvGemAccountVal = gaVal
                    tvGemModelVal = gmVal
                    tvGemThinkingVal = gtVal
                    tvGemIdleResetVal = giVal
                    tvGemSkillsVal = gsVal
                    tvGemMcpsVal = gmcpVal

                    card.addView(gaRow, marginLp(top = 10))
                    card.addView(gmRow, marginLp(top = 8))
                    card.addView(gtRow, marginLp(top = 8))
                    card.addView(giRow, marginLp(top = 8))
                    card.addView(gsRow, marginLp(top = 8))
                    card.addView(gmcpRow, marginLp(top = 8))

                    val actionBtns = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(10)
                        }
                    }
                    actionBtns.addView(
                        makeSecondaryButton("Test Session") {
                            RingForegroundService.instance?.testGeminiAssistant()
                        },
                        weightLp(1f, right = 6),
                    )
                    actionBtns.addView(
                        makeSecondaryButton("New Chat") {
                            RingForegroundService.instance?.resetGeminiAssistantChat()
                            toast("Deleted old chat — next prompt starts fresh")
                        },
                        weightLp(1f, right = 6),
                    )
                    val openBtn = makeSecondaryButton("Open Chat") {
                        val convId = latestState.gemActiveConversationId
                        val url = GemWebClient.chatUrl(convId, latestState.gemActiveAuthuser)
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.onFailure {
                            toast("Could not open Gemini chat URL")
                        }
                    }
                    btnGemOpenChat = openBtn
                    actionBtns.addView(openBtn, weightLp(1f))
                    card.addView(actionBtns)

                    card.addView(
                        TextView(this).apply {
                            text = "Standalone on phone (zero Paseo touch). Uses Ringly Mic Priority + Phone Neural STT & TTS (IT / EN). Idle timer deletes the old session after Gemini's last reply."
                            textSize = 11.5f
                            setTextColor(COLOR_MUTED)
                            setPadding(dp(2), dp(8), dp(2), 0)
                        },
                    )
                }
            }

            platformListContainer.addView(card)
        }
    }

    private fun movePlatformPriority(index: Int, delta: Int) {
        val cur = VoicePlatformId.normalize(latestState.settings.platformPriority).toMutableList()
        val target = index + delta
        if (target !in cur.indices) return
        val item = cur.removeAt(index)
        cur.add(target, item)
        RingForegroundService.instance?.updateSettings(latestState.settings.copy(platformPriority = cur))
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
        btnShizukuGrant = makeGradientButton("Grant via Shizuku", COLOR_EMERALD, COLOR_CYAN, COLOR_DARK_INK) {
            onGrantViaShizukuClicked()
        }
        val btnCopyAdb = makeSecondaryButton("Copy ADB") {
            copyAdbGrantCommand()
        }
        tapGrantRow.addView(btnShizukuGrant, weightLp(1.45f, right = 6))
        tapGrantRow.addView(btnCopyAdb, weightLp(0.95f))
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
                text = "Always uses Platforms priority order"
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

        val lockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        val lockTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        lockTextCol.addView(
            TextView(this).apply {
                text = "Taps (1x–3x) only when screen is locked"
                textSize = 13f
                setTextColor(COLOR_TEXT)
            },
        )
        lockTextCol.addView(
            TextView(this).apply {
                text = "Turns ring HID off while unlocked — 4x tap & Hold always work"
                textSize = 11f
                setTextColor(COLOR_MUTED)
                setPadding(0, dp(2), 0, 0)
            },
        )
        swTapsOnlyWhenLocked = makeStyledSwitch { checked ->
            if (!syncingControls) {
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(tapsOnlyWhenLocked = checked),
                )
            }
        }
        lockRow.addView(lockTextCol)
        lockRow.addView(swTapsOnlyWhenLocked)
        tapCard.addView(lockRow, marginLp(top = 10))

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
                        "2. Set Action to com.ringly.TAP_1 (or TAP_2, TAP_3, TAP_4, HOLD_START, HOLD_END)\n" +
                        "3. Go back and link any Task (optional vars: %tap_count, %battery, %steps, %hr)"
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
                    val latest = combined.lastOrNull()
                    val latestHrVal = latest?.hrAvg ?: hrHistory.lastOrNull()?.avg
                    val latestOxyVal = latest?.spo2 ?: spo2History.lastOrNull()?.avg
                    if (dayHr != null || latest != null) {
                        val todayStr = dayKeyFmt.format(Date())
                        val dayLabel = if (dayHr?.dayKey == todayStr) "TODAY" else (dayHr?.dayKey ?: "LATEST")
                        val latestNote = latest?.let {
                            val tag = if (it.manual) " · Manual" else " · Auto"
                            " · Latest ${formatLogTimestamp(it.timestampMs)}$tag"
                        } ?: ""
                        val countNote = dayHr?.let { if (it.count > 1) " (${it.count})" else "" } ?: ""
                        kpiHeader.text = "$dayLabel$countNote$latestNote"
                        kpiHeader.visibility = View.VISIBLE
                    } else {
                        kpiHeader.visibility = View.GONE
                    }

                    kpiRow.addView(makeMiniKpi("MIN", dayHr?.min?.toString() ?: latestHrVal?.toString() ?: "--", COLOR_CYAN), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("AVG", dayHr?.avg?.toString() ?: latestHrVal?.toString() ?: "--", COLOR_EMERALD), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("MAX", dayHr?.max?.toString() ?: latestHrVal?.toString() ?: "--", COLOR_ICE_BLUE), weightLp(1f, right = 5))
                    kpiRow.addView(makeMiniKpi("OXY", latestOxyVal?.let { "$it%" } ?: "--", COLOR_TEAL_BRIGHT), weightLp(1f))

                    val series = if (vitalsChartMode == "hr") hrHistory else spo2History
                    val unit = if (vitalsChartMode == "hr") "bpm" else "%"
                    val grouped = LinkedHashMap<String, MutableList<com.ringly.app.health.VitalSummaryRecord>>()
                    series.forEach { rec ->
                        val key = hourBucketFmt.format(Date(rec.timestampMs))
                        grouped.getOrPut(key) { ArrayList() }.add(rec)
                    }
                    val bars = grouped.entries.toList().takeLast(14).map { (k, recs) ->
                        HealthChartView.RangeBar(
                            label = k.takeLast(2) + "h",
                            min = recs.minOf { it.min }.toDouble(),
                            max = recs.maxOf { it.max }.toDouble(),
                            avg = recs.map { it.avg }.average(),
                        )
                    }
                    chartView.setRangeData(bars, unit, 0)

                    combined.reversed().take(24).forEach { rec ->
                        val sourceSuffix = if (rec.manual) " · Manual" else " · Auto"
                        val left = formatLogTimestamp(rec.timestampMs) + sourceSuffix
                        val hrPart = if (rec.hrAvg != null) {
                            "Min ${rec.hrMin ?: rec.hrAvg} · Avg ${rec.hrAvg} · Max ${rec.hrMax ?: rec.hrAvg}"
                        } else {
                            "HR --"
                        }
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

        // Single unified "Measure Now" button (HR + Oxygen together) or Sync button
        val measureLabel = measureLabelFor(metric)
        val isMeasuringNow = isMetricMeasuring(latestState, metric)
        val measureBtn = makeGradientButton(
            if (isMeasuringNow) "Measuring..." else measureLabel,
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
            toast(if (ok) "Measuring..." else "Ring not connected")
        }
        val measureStatusTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(COLOR_CYAN)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), 0)
            visibility = View.GONE
        }

        val currentInterval = if (metric == "vitals") cfg.vitalsIntervalMin else cfg.stepsSyncIntervalMin
        var intValRef: TextView? = null
        val (intRow, intVal) = makePickerRow(
            "Auto-Measure Interval (synced)",
            formatVitalsIntervalWithNext(metric, currentInterval, latestState.nextVitalsAutoAtMs),
        ) {
            showIntervalPicker(titleText) { mins ->
                val cur = latestState.settings
                val next = if (metric == "vitals") {
                    cur.copy(vitalsIntervalMin = mins, hrIntervalMin = mins, spo2IntervalMin = mins)
                } else {
                    cur.copy(stepsSyncIntervalMin = mins)
                }
                svc.updateSettings(next)
                intValRef?.text = formatVitalsIntervalWithNext(metric, mins, latestState.nextVitalsAutoAtMs)
            }
        }
        intValRef = intVal

        activeHealthDialogMetric = metric
        activeHealthMeasureBtn = measureBtn
        activeHealthStatusTv = measureStatusTv
        activeHealthIntervalTv = intVal
        activeHealthDialogRefresher = { populateHealthContent() }
        lastDialogHealthRevision = latestState.healthRevision
        updateMeasureButtonVisual(measureBtn, metric, isMeasuringNow)
        updateHealthStatusLine(measureStatusTv, latestState, metric)

        root.addView(measureBtn, marginLp(top = 12))
        root.addView(measureStatusTv)
        root.addView(intRow, marginLp(top = 10))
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

            val relayActive = st.relayState == "connected"
            val relayConnecting = st.relayState == "connecting"
            updatePill(
                tvRelayPill,
                if (relayConnecting) "Paseo…" else "Paseo",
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
            rebuildPlatformCards(st.settings.platformPriority)

            platformSwitches[VoicePlatformId.PASEO]?.isChecked = st.settings.paseoEnabled
            platformSwitches[VoicePlatformId.GEMINI_ASSISTANT]?.isChecked = st.settings.geminiAssistantEnabled

            tvPaseoStatus?.apply {
                text = when (st.relayState) {
                    "connected" -> "Connected · ${st.relayDetail} (2-way synced)"
                    "connecting" -> "Connecting to Paseo Relay…"
                    else -> if (!st.settings.paseoEnabled) {
                        "Disabled"
                    } else if (st.settings.paseoPairingUrl.isBlank()) {
                        "Not paired yet — paste Paseo pairing URL"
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
                if (!et.hasFocus() && et.text.toString() != st.settings.paseoPairingUrl) {
                    et.setText(st.settings.paseoPairingUrl)
                }
            }
            val modelLabel = st.paseoModels.firstOrNull { it.id == st.settings.paseoModel }?.label ?: st.settings.paseoModel
            tvPaseoModelVal?.text = modelLabel

            val effectiveProviderRoot = (if (st.settings.paseoModel == "auto") st.paseoDefaultProvider else st.settings.paseoModel)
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
                val selAcc = st.paseoAccounts.firstOrNull { it.id == st.settings.paseoAccountId }
                tvPaseoAccountVal?.text = when {
                    selAcc != null -> selAcc.email.ifBlank { selAcc.label }
                    defAcc != null -> "Auto (${defAcc.email.ifBlank { defAcc.label }})"
                    else -> "Auto"
                }
            }

            val activeThinkingOpts = resolveThinkingOptions(st)
            tvPaseoThinkingVal?.text = activeThinkingOpts.firstOrNull { it.id == st.settings.paseoThinkingLevel }?.label
                ?: st.settings.paseoThinkingLevel.replaceFirstChar { it.uppercase() }
            tvPaseoTtsVal?.text = st.settings.paseoTtsMode.label
            val selProj = st.paseoProjects.firstOrNull { it.path == st.settings.paseoProjectPath }
            tvPaseoProjectVal?.text = when {
                selProj == null -> st.settings.paseoProjectPath.ifBlank { "/" }
                selProj.name == selProj.path -> selProj.path
                else -> "${selProj.name} (${selProj.path})"
            }
            tvPaseoAutoArchiveVal?.text = formatAutoArchive(st.settings.paseoAutoArchiveMin)
            rowPaseoIdleAction?.visibility = if (st.settings.paseoAutoArchiveMin > 0) View.VISIBLE else View.GONE
            tvPaseoIdleActionVal?.text =
                if (st.settings.paseoAutoArchiveAction == "delete") "Delete chat permanently" else "Archive chat"

            val gemAccounts = st.gemAccounts
            val hasGemAcc = gemAccounts.isNotEmpty()
            val defGemAcc = gemAccounts.firstOrNull { it.isDefault } ?: gemAccounts.firstOrNull()
            val selGemAcc = if (st.settings.gemAccountId == "auto") {
                defGemAcc
            } else {
                gemAccounts.firstOrNull {
                    it.id == st.settings.gemAccountId || it.email.equals(st.settings.gemAccountId, ignoreCase = true)
                } ?: defGemAcc
            }
            tvGemStatus?.apply {
                text = st.gemStatusText.ifBlank {
                    if (hasGemAcc) {
                        "Ready · ${gemAccounts.size} account(s) on phone (${selGemAcc?.email.orEmpty()})"
                    } else {
                        "Not signed in — tap Sign in Account or Paste Cookie"
                    }
                }
                setTextColor(if (hasGemAcc) COLOR_EMERALD else COLOR_GREY_OFF)
            }
            btnGemSignIn?.let { btn ->
                btn.text = if (hasGemAcc) "Add Account (${gemAccounts.size})" else "Sign in Account"
                styleConnectButton(btn, connected = hasGemAcc)
            }
            tvGemAccountVal?.text = when {
                st.settings.gemAccountId == "auto" && defGemAcc != null -> "Auto (${defGemAcc.email})"
                selGemAcc != null -> selGemAcc.email
                else -> "Auto (not signed in)"
            }
            val selGemModel = st.gemModels.firstOrNull {
                it.id.equals(st.settings.gemModel, ignoreCase = true) ||
                    it.title.equals(st.settings.gemModel, ignoreCase = true)
            }
            tvGemModelVal?.text = selGemModel?.title ?: st.settings.gemModel.replaceFirstChar { it.uppercase() }
            tvGemThinkingVal?.text = RinglySettingsStore.GEM_THINKING_OPTIONS
                .firstOrNull { it.id == st.settings.gemThinkingLevel }?.label
                ?: st.settings.gemThinkingLevel.replaceFirstChar { it.uppercase() }
            tvGemIdleResetVal?.text = if (st.settings.gemIdleResetMin <= 0) {
                "Never (keep same chat)"
            } else {
                "${formatAutoArchive(st.settings.gemIdleResetMin)} (deletes chat)"
            }
            val activeSkillsCount = st.gemSkills.count { it.enabled }
            tvGemSkillsVal?.text = if (st.gemSkills.isEmpty()) {
                "None · tap to add or import"
            } else {
                "$activeSkillsCount active · ${st.gemSkills.size} total"
            }
            val activeMcpsCount = st.gemMcps.count { it.enabled }
            tvGemMcpsVal?.text = if (st.gemMcps.isEmpty()) {
                "None · tap to add or import"
            } else {
                "$activeMcpsCount active · ${st.gemMcps.size} total"
            }
            btnGemOpenChat?.alpha = if (st.gemActiveConversationId.isNotBlank()) 1f else 0.55f
            activeSkillsDialogRefresher?.invoke()
            activeMcpsDialogRefresher?.invoke()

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
                if (latestTs > 0L && dayHr != null) {
                    "${formatLogTimestamp(latestTs)} · Min ${dayHr.min} · Avg ${dayHr.avg} · Max ${dayHr.max}"
                } else if (latestTs > 0L && st.latestHr != null) {
                    val hr = st.latestHr
                    "${formatLogTimestamp(latestTs)} · Min ${hr.minBpm} · Avg ${hr.bpm} · Max ${hr.maxBpm}"
                } else {
                    "Auto: ${formatVitalsIntervalWithNext("vitals", st.settings.vitalsIntervalMin, st.nextVitalsAutoAtMs)}"
                }
            }

            tvMetricSteps.text = if (st.syncingSteps) "Measuring..." else (st.todaySteps?.steps?.toString() ?: "--")
            tvMetricSteps.setTextColor(if (st.syncingSteps) COLOR_CYAN else COLOR_TEXT)
            tvMetricSteps.textSize = if (st.syncingSteps) 19f else 24f
            tvMetricStepsSub.text = if (st.syncingSteps) {
                "Syncing from SR116…"
            } else {
                st.todaySteps?.let { "${it.calories} kcal · ${it.distanceMeters} m" } ?: "Tap for chart"
            }

            tvMetricSleep.text = if (st.syncingSleep) {
                "Measuring..."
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
                tvPhysicalTapStatus.text = "Physical 1x–4x Tap Capture: Active (SR116 HID)"
                tvPhysicalTapStatus.setTextColor(COLOR_EMERALD)
                tapGrantRow.visibility = View.GONE
            } else {
                val shizukuState = ShizukuPermissionHelper.getState(this)
                tvPhysicalTapStatus.text = when (shizukuState) {
                    ShizukuGrantState.READY, ShizukuGrantState.PERMISSION_REQUIRED ->
                        "Physical Tap Capture: Ready — tap Grant via Shizuku once"
                    ShizukuGrantState.NOT_RUNNING ->
                        "Physical Tap Capture: Start Shizuku or run ADB once"
                    ShizukuGrantState.UNSUPPORTED_VERSION ->
                        "Physical Tap Capture: Update Shizuku (v11+) or run ADB once"
                    else ->
                        "Physical Tap Capture: Grant READ_LOGS once via Shizuku or ADB"
                }
                tvPhysicalTapStatus.setTextColor(
                    if (shizukuState == ShizukuGrantState.READY || shizukuState == ShizukuGrantState.PERMISSION_REQUIRED) {
                        COLOR_CYAN
                    } else {
                        COLOR_GREY_OFF
                    },
                )
                btnShizukuGrant.text = when {
                    shizukuGrantInFlight -> "Granting…"
                    shizukuState == ShizukuGrantState.NOT_RUNNING -> "Open Shizuku"
                    shizukuState == ShizukuGrantState.UNSUPPORTED_VERSION -> "Update Shizuku"
                    else -> "Grant via Shizuku"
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
            swTapsOnlyWhenLocked.isChecked = st.settings.tapsOnlyWhenLocked
            swTasker.isChecked = st.settings.taskerBroadcastsEnabled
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
        "steps" -> "Sync Steps Now"
        else -> "Sync Sleep Data Now"
    }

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
            btn.text = "Measuring..."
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
        val model = st.paseoModels.firstOrNull { it.id == st.settings.paseoModel } ?: st.paseoModels.firstOrNull()
        val opts = model?.thinkingOptions.orEmpty()
        if (opts.isEmpty()) return RinglySettingsStore.DEFAULT_THINKING_OPTIONS
        return if (opts.any { it.id == "auto" }) opts else listOf(ThinkingOption("auto", "Auto")) + opts
    }

    private fun formatInterval(mins: Int): String = when {
        mins <= 0 -> "Manual only"
        mins < 60 -> "Every ${mins}m"
        mins % 60 == 0 -> "Every ${mins / 60}h"
        else -> "Every ${mins}m"
    }

    // --- Pickers ---

    private fun showVoiceLanguagePicker() {
        val labels = arrayOf("Auto (Italian & English)", "Italiano (forced)", "English (forced)")
        val ids = arrayOf("auto", "it", "en")
        showDarkPicker("Voice Language") {
            setItems(labels) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(voiceLanguage = ids[which]))
            }
        }
    }

    private fun showOutputPolicyPicker() {
        val items = listOf(SpeakPolicy.EARBUDS_ONLY, SpeakPolicy.ALWAYS, SpeakPolicy.NEVER)
        showDarkPicker("Voice Output Routing") {
            setItems(items.map { it.label }.toTypedArray()) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(outputPolicy = items[which]))
            }
        }
    }

    private fun showPaseoModelPicker() {
        val models = latestState.paseoModels
        val providers = listOf("all") + models.map { it.provider }.filter { it.isNotBlank() && it != "auto" }.distinct()
        showSearchableModelDialog(
            title = "Paseo Agent Model (${models.size})",
            items = models.map { Triple(it.id, it.label, it.provider) },
            selectedId = latestState.settings.paseoModel,
            providers = providers,
        ) { chosenId ->
            RingForegroundService.instance?.updateSettings(latestState.settings.copy(paseoModel = chosenId))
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
        val effectiveRoot = (if (latestState.settings.paseoModel == "auto") latestState.paseoDefaultProvider else latestState.settings.paseoModel)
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
        showDarkPicker("Paseo Account") {
            setItems(labels.toTypedArray()) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(paseoAccountId = ids[which]))
            }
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
        val projs = latestState.paseoProjects.ifEmpty {
            listOf(com.ringly.app.config.PaseoProjectOption("root", "/", "/"))
        }
        val labels = projs.map { if (it.name == it.path) it.path else "${it.name} · ${it.path}" }.toTypedArray()
        showDarkPicker("Ringly Session Project") {
            setItems(labels) { _, which ->
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(paseoProjectPath = projs[which].path),
                )
            }
        }
    }

    private fun showPaseoAutoArchivePicker() {
        val opts = RinglySettingsStore.AUTO_ARCHIVE_OPTIONS_MIN
        val labels = opts.map { formatAutoArchive(it) }.toTypedArray()
        showDarkPicker("Idle Ringly Chat Timeout") {
            setItems(labels) { _, which ->
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(paseoAutoArchiveMin = opts[which]),
                )
            }
        }
    }

    private fun showPaseoIdleActionPicker() {
        val labels = arrayOf("Archive chat", "Delete chat permanently")
        val ids = arrayOf("archive", "delete")
        showDarkPicker("When Idle Chat Expires") {
            setItems(labels) { _, which ->
                RingForegroundService.instance?.updateSettings(
                    latestState.settings.copy(paseoAutoArchiveAction = ids[which]),
                )
            }
        }
    }

    private fun showPaseoThinkingPicker() {
        val opts = resolveThinkingOptions(latestState)
        showDarkPicker("Paseo Thinking Level") {
            setItems(opts.map { it.label }.toTypedArray()) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(paseoThinkingLevel = opts[which].id))
            }
        }
    }

    private fun showTtsEnginePicker() {
        val items = TtsEngineMode.entries
        showDarkPicker("Voice Synthesis Engine") {
            setItems(items.map { it.label }.toTypedArray()) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(paseoTtsMode = items[which]))
            }
        }
    }

    private fun showGemCookieImportDialog() {
        val input = makeEditText("Paste Cookie header or Copy as cURL from gemini.google.com", password = false).apply {
            minLines = 3
            maxLines = 6
            isSingleLine = false
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(4))
            addView(
                TextView(this@MainActivity).apply {
                    text = "Cookies are stored encrypted locally in Android Keystore (AES256-GCM) and auto-rotate."
                    textSize = 12f
                    setTextColor(COLOR_MUTED)
                    setPadding(0, 0, 0, dp(10))
                },
            )
            addView(input)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Import Gemini Cookie / cURL")
            .setView(box)
            .setNeutralButton("Paste Clipboard") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
                if (clip.isNotEmpty()) {
                    RingForegroundService.instance?.importLocalGemCookie(clip)
                    toast("Verifying pasted cookie…")
                } else {
                    toast("Clipboard is empty")
                }
            }
            .setPositiveButton("Save & Verify") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    RingForegroundService.instance?.importLocalGemCookie(raw)
                } else {
                    toast("Paste a Cookie header or cURL first")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGemAccountPicker() {
        val accounts = latestState.gemAccounts
        val def = accounts.firstOrNull { it.isDefault } ?: accounts.firstOrNull()
        val ids = ArrayList<String>().apply { add("auto") }
        val labels = ArrayList<String>().apply {
            add(if (def != null) "Auto (${def.email})" else "Auto (Default)")
        }
        accounts.forEach { acc ->
            ids.add(acc.id)
            labels.add(acc.email)
        }
        if (accounts.isNotEmpty()) {
            ids.add("__remove__")
            labels.add("Remove an account…")
        }
        showDarkPicker("Gemini Account") {
            setItems(labels.toTypedArray()) { _, which ->
                val picked = ids[which]
                if (picked == "__remove__") {
                    showRemoveGemAccountPicker()
                } else {
                    RingForegroundService.instance?.updateSettings(latestState.settings.copy(gemAccountId = picked))
                }
            }
        }
    }

    private fun showRemoveGemAccountPicker() {
        val accounts = latestState.gemAccounts
        if (accounts.isEmpty()) return
        val labels = accounts.map { it.email }.toTypedArray()
        showDarkPicker("Remove Gemini Account") {
            setItems(labels) { _, which ->
                val acc = accounts[which]
                RingForegroundService.instance?.removeGemAccount(acc.id)
                toast("Removed ${acc.email}")
            }
        }
    }

    private fun showGemSkillsDialog() {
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
                text = "Gemini Skills"
                textSize = 17f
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

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 10)
        }
        val btnAdd = makeGradientButton("+ Add Skill", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            showEditGemSkillDialog(null)
        }
        val btnImport = Button(this).apply {
            text = "Import from Paseo"
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            minHeight = dp(44)
            minimumHeight = dp(44)
            stateListAnimator = null
            setOnClickListener {
                if (latestState.relayState == "connected" && latestState.paseoSkillslyInstalled) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    val msg = RingForegroundService.instance?.importSkillsFromPaseo() ?: "Service unavailable"
                    toast(msg)
                }
            }
        }
        btnRow.addView(btnAdd, weightLp(1f, right = 6))
        btnRow.addView(btnImport, weightLp(1.15f))
        root.addView(btnRow)

        val tvImportHint = TextView(this).apply {
            textSize = 11.5f
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }
        root.addView(tvImportHint)

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun refreshSkillsDialog(force: Boolean = false) {
            val st = latestState
            val canImport = st.relayState == "connected" && st.paseoSkillslyInstalled
            val sig = buildString {
                append(canImport).append('|').append(st.relayState).append('|').append(st.paseoSkillslyInstalled).append('|')
                st.gemSkills.forEach { append(it.id).append(':').append(it.enabled).append(':').append(it.name).append(':').append(it.content.hashCode()).append(';') }
            }
            if (!force && sig == lastSkillsDialogSig) return
            lastSkillsDialogSig = sig

            btnImport.isEnabled = canImport
            btnImport.isClickable = canImport
            if (canImport) {
                btnImport.alpha = 1f
                btnImport.setTextColor(COLOR_EMERALD)
                btnImport.background = makeRippleSurface(withAlpha(COLOR_EMERALD, 0x22), COLOR_EMERALD, 13, COLOR_RIPPLE_CYAN)
                tvImportHint.text = "Paseo Skillsly detected — tap Import from Paseo to copy Markdown skills"
                tvImportHint.setTextColor(COLOR_EMERALD)
            } else {
                btnImport.alpha = 0.45f
                btnImport.setTextColor(COLOR_GREY_OFF)
                btnImport.background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 13)
                tvImportHint.text = if (st.relayState != "connected") {
                    "Import disabled: connect Paseo Relay (with Skillsly installed)"
                } else {
                    "Import disabled: install & enable Skillsly plugin in Paseo"
                }
                tvImportHint.setTextColor(COLOR_GREY_OFF)
            }

            listContainer.removeAllViews()
            if (st.gemSkills.isEmpty()) {
                listContainer.addView(
                    TextView(this).apply {
                        text = "No skills yet.\nAdd a Markdown skill locally or import from Paseo Skillsly."
                        textSize = 12.5f
                        setTextColor(COLOR_MUTED)
                        gravity = Gravity.CENTER
                        setPadding(dp(8), dp(22), dp(8), dp(22))
                    },
                )
                return
            }

            val prevSyncing = syncingControls
            syncingControls = true
            try {
                st.gemSkills.forEach { skill ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(10), dp(10))
                        background = makeRippleSurface(
                            COLOR_SURFACE,
                            if (skill.enabled) COLOR_TEAL_BORDER else COLOR_SURFACE_BORDER,
                            12,
                            COLOR_RIPPLE_CYAN,
                        )
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            showEditGemSkillDialog(skill)
                        }
                    }

                    val textCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    }
                    val titleRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    titleRow.addView(
                        TextView(this).apply {
                            text = skill.name
                            textSize = 13.5f
                            setTextColor(COLOR_TEXT)
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        },
                    )
                    titleRow.addView(
                        TextView(this).apply {
                            text = if (skill.source == "skillsly") "Skillsly" else "Local"
                            textSize = 10f
                            setTextColor(if (skill.source == "skillsly") COLOR_CYAN else COLOR_MUTED)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                            background = makeRoundedRect(
                                withAlpha(if (skill.source == "skillsly") COLOR_CYAN else COLOR_GREY_OFF, 0x22),
                                withAlpha(if (skill.source == "skillsly") COLOR_CYAN else COLOR_GREY_OFF, 0x66),
                                6,
                            )
                        },
                        wrapLp(left = 6),
                    )
                    textCol.addView(titleRow)
                    val snippet = skill.description.ifBlank { skill.content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty() }
                    if (snippet.isNotBlank()) {
                        textCol.addView(
                            TextView(this).apply {
                                text = snippet
                                textSize = 11.5f
                                setTextColor(COLOR_MUTED)
                                maxLines = 2
                                ellipsize = TextUtils.TruncateAt.END
                                setPadding(0, dp(3), 0, 0)
                            },
                        )
                    }

                    val sw = makeStyledSwitch { checked ->
                        if (!syncingControls) {
                            RingForegroundService.instance?.toggleGemSkill(skill.id, checked)
                        }
                    }.apply { isChecked = skill.enabled }

                    val delBtn = makeSmallIconButton("✕", enabled = true) {
                        RingForegroundService.instance?.deleteGemSkill(skill.id)
                        toast("Removed skill ${skill.name}")
                    }

                    row.addView(textCol)
                    row.addView(sw, wrapLp(right = 4))
                    row.addView(delBtn)
                    listContainer.addView(row, marginLp(top = 8))
                }
            } finally {
                syncingControls = prevSyncing
            }
        }

        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.44f).toInt(),
            ).apply { topMargin = dp(6) }
        }
        root.addView(scroll)

        lastSkillsDialogSig = ""
        activeSkillsDialogRefresher = { refreshSkillsDialog(force = false) }
        refreshSkillsDialog(force = true)

        dialog.setOnDismissListener {
            activeSkillsDialogRefresher = null
            lastSkillsDialogSig = ""
        }
        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    private fun showEditGemSkillDialog(existing: GemSkillRecord?) {
        val etName = makeEditText("Skill name (e.g. concise-italian)", password = false).apply {
            setText(existing?.name.orEmpty())
        }
        val etDesc = makeEditText("Short description (optional)", password = false).apply {
            setText(existing?.description.orEmpty())
        }
        val etContent = makeEditText("Markdown instructions injected into Gemini Assistant…", password = false).apply {
            isSingleLine = false
            minLines = 5
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            setText(existing?.content.orEmpty())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
            addView(etName)
            addView(etDesc, marginLp(top = 8))
            addView(etContent, marginLp(top = 8))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (existing == null) "Add Gemini Skill" else "Edit Skill")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text.toString().trim()
                val content = etContent.text.toString().trim()
                if (name.isEmpty() || content.isEmpty()) {
                    toast("Name and instructions are required")
                    return@setPositiveButton
                }
                val id = existing?.id ?: "skill:${name.lowercase().replace(Regex("[^a-z0-9._-]+"), "_")}_${System.currentTimeMillis() % 10000}"
                RingForegroundService.instance?.upsertGemSkill(
                    GemSkillRecord(
                        id = id,
                        name = name,
                        description = etDesc.text.toString().trim(),
                        content = content,
                        enabled = existing?.enabled ?: true,
                        source = existing?.source ?: "local",
                    ),
                )
                toast("Saved skill $name")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGemMcpsDialog() {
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
                text = "Gemini MCP Servers"
                textSize = 17f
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

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginLp(top = 10)
        }
        val btnAdd = makeGradientButton("+ Add MCP", COLOR_EMERALD, COLOR_TEAL, COLOR_DARK_INK) {
            showEditGemMcpDialog(null)
        }
        val btnImport = Button(this).apply {
            text = "Import from Paseo"
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            minHeight = dp(44)
            minimumHeight = dp(44)
            stateListAnimator = null
            setOnClickListener {
                if (latestState.relayState == "connected" && latestState.paseoMcpslyInstalled) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    val msg = RingForegroundService.instance?.importMcpsFromPaseo() ?: "Service unavailable"
                    toast(msg)
                }
            }
        }
        btnRow.addView(btnAdd, weightLp(1f, right = 6))
        btnRow.addView(btnImport, weightLp(1.15f))
        root.addView(btnRow)

        val tvImportHint = TextView(this).apply {
            textSize = 11.5f
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }
        root.addView(tvImportHint)

        val tvTestStatus = TextView(this).apply {
            textSize = 11.5f
            setTextColor(COLOR_CYAN)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeRoundedRect(COLOR_INPUT, COLOR_CARD_BORDER, 10)
            visibility = View.GONE
        }
        root.addView(tvTestStatus, marginLp(top = 6))

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun refreshMcpsDialog(force: Boolean = false) {
            val st = latestState
            val canImport = st.relayState == "connected" && st.paseoMcpslyInstalled
            val svc = RingForegroundService.instance
            val sig = buildString {
                append(canImport).append('|').append(st.relayState).append('|').append(st.paseoMcpslyInstalled)
                append('|').append(st.gemMcpTestStatus).append('|')
                st.gemMcps.forEach {
                    val hasAuth = svc?.getGemMcpAuthHeader(it.id).orEmpty().isNotBlank()
                    append(it.id).append(':').append(it.enabled).append(':').append(it.url).append(':').append(hasAuth).append(';')
                }
            }
            if (!force && sig == lastMcpsDialogSig) return
            lastMcpsDialogSig = sig

            btnImport.isEnabled = canImport
            btnImport.isClickable = canImport
            if (canImport) {
                btnImport.alpha = 1f
                btnImport.setTextColor(COLOR_EMERALD)
                btnImport.background = makeRippleSurface(withAlpha(COLOR_EMERALD, 0x22), COLOR_EMERALD, 13, COLOR_RIPPLE_CYAN)
                tvImportHint.text = "Paseo MCPsly detected — imports non-secret remote HTTP/SSE URLs only (add auth tokens locally on phone if required)"
                tvImportHint.setTextColor(COLOR_EMERALD)
            } else {
                btnImport.alpha = 0.45f
                btnImport.setTextColor(COLOR_GREY_OFF)
                btnImport.background = makeRoundedRect(COLOR_SURFACE, COLOR_SURFACE_BORDER, 13)
                tvImportHint.text = if (st.relayState != "connected") {
                    "Import disabled: connect Paseo Relay (with MCPsly installed)"
                } else {
                    "Import disabled: install & enable MCPsly plugin in Paseo"
                }
                tvImportHint.setTextColor(COLOR_GREY_OFF)
            }

            if (st.gemMcpTestStatus.isNotBlank()) {
                tvTestStatus.text = st.gemMcpTestStatus
                tvTestStatus.setTextColor(
                    if (st.gemMcpTestStatus.contains(": OK")) COLOR_EMERALD else COLOR_CYAN,
                )
                tvTestStatus.visibility = View.VISIBLE
            } else {
                tvTestStatus.visibility = View.GONE
            }

            listContainer.removeAllViews()
            if (st.gemMcps.isEmpty()) {
                listContainer.addView(
                    TextView(this).apply {
                        text = "No remote MCP servers yet.\nAdd an HTTP/SSE MCP endpoint locally or import from Paseo MCPsly."
                        textSize = 12.5f
                        setTextColor(COLOR_MUTED)
                        gravity = Gravity.CENTER
                        setPadding(dp(8), dp(22), dp(8), dp(22))
                    },
                )
                return
            }

            val prevSyncing = syncingControls
            syncingControls = true
            try {
                st.gemMcps.forEach { server ->
                    val hasAuth = svc?.getGemMcpAuthHeader(server.id).orEmpty().isNotBlank()
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(10), dp(10))
                        background = makeRippleSurface(
                            COLOR_SURFACE,
                            if (server.enabled) COLOR_TEAL_BORDER else COLOR_SURFACE_BORDER,
                            12,
                            COLOR_RIPPLE_CYAN,
                        )
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            showEditGemMcpDialog(server)
                        }
                    }

                    val topLine = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val infoCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    }
                    val badgeRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    badgeRow.addView(
                        TextView(this).apply {
                            text = server.name
                            textSize = 13.5f
                            setTextColor(COLOR_TEXT)
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                    )
                    badgeRow.addView(
                        TextView(this).apply {
                            text = server.transport.uppercase()
                            textSize = 9.5f
                            setTextColor(COLOR_CYAN)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(5), dp(2), dp(5), dp(2))
                            background = makeRoundedRect(withAlpha(COLOR_CYAN, 0x22), withAlpha(COLOR_CYAN, 0x66), 6)
                        },
                        wrapLp(left = 6),
                    )
                    if (hasAuth) {
                        badgeRow.addView(
                            TextView(this).apply {
                                text = "Auth OK"
                                textSize = 9.5f
                                setTextColor(COLOR_EMERALD)
                                typeface = Typeface.DEFAULT_BOLD
                                setPadding(dp(5), dp(2), dp(5), dp(2))
                                background = makeRoundedRect(withAlpha(COLOR_EMERALD, 0x22), withAlpha(COLOR_EMERALD, 0x66), 6)
                            },
                            wrapLp(left = 5),
                        )
                    } else if (server.requiresAuth) {
                        badgeRow.addView(
                            TextView(this).apply {
                                text = "Set Token"
                                textSize = 9.5f
                                setTextColor(COLOR_ICE_BLUE)
                                typeface = Typeface.DEFAULT_BOLD
                                setPadding(dp(5), dp(2), dp(5), dp(2))
                                background = makeRoundedRect(withAlpha(COLOR_ICE_BLUE, 0x22), withAlpha(COLOR_ICE_BLUE, 0x66), 6)
                            },
                            wrapLp(left = 5),
                        )
                    }
                    infoCol.addView(badgeRow)
                    infoCol.addView(
                        TextView(this).apply {
                            text = server.url
                            textSize = 11f
                            setTextColor(COLOR_MUTED)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, dp(3), 0, 0)
                        },
                    )

                    val sw = makeStyledSwitch { checked ->
                        if (!syncingControls) {
                            RingForegroundService.instance?.toggleGemMcp(server.id, checked)
                        }
                    }.apply { isChecked = server.enabled }

                    val testBtn = TextView(this).apply {
                        text = "Test"
                        textSize = 11.5f
                        setTextColor(COLOR_CYAN)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        background = makeRippleSurface(withAlpha(COLOR_CYAN, 0x1E), withAlpha(COLOR_CYAN, 0x66), 8, COLOR_RIPPLE_CYAN)
                        setOnClickListener {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            RingForegroundService.instance?.testGemMcp(server)
                        }
                    }

                    val delBtn = makeSmallIconButton("✕", enabled = true) {
                        RingForegroundService.instance?.deleteGemMcp(server.id)
                        toast("Removed MCP ${server.name}")
                    }

                    topLine.addView(infoCol)
                    topLine.addView(testBtn, wrapLp(right = 6))
                    topLine.addView(sw, wrapLp(right = 4))
                    topLine.addView(delBtn)
                    row.addView(topLine)
                    listContainer.addView(row, marginLp(top = 8))
                }
            } finally {
                syncingControls = prevSyncing
            }
        }

        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.42f).toInt(),
            ).apply { topMargin = dp(6) }
        }
        root.addView(scroll)

        lastMcpsDialogSig = ""
        activeMcpsDialogRefresher = { refreshMcpsDialog(force = false) }
        refreshMcpsDialog(force = true)

        dialog.setOnDismissListener {
            activeMcpsDialogRefresher = null
            lastMcpsDialogSig = ""
        }
        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
    }

    private fun showEditGemMcpDialog(existing: GemMcpServerRecord?) {
        var selectedTransport = existing?.transport?.takeIf { it == "sse" } ?: "http"
        val etName = makeEditText("Server name (e.g. cloudflare)", password = false).apply {
            setText(existing?.name.orEmpty())
        }
        val etUrl = makeEditText("Remote MCP URL (https://…)", password = false).apply {
            setText(existing?.url.orEmpty())
        }
        val etDesc = makeEditText("Description (optional)", password = false).apply {
            setText(existing?.description.orEmpty())
        }
        val existingAuth = existing?.let { RingForegroundService.instance?.getGemMcpAuthHeader(it.id).orEmpty() }.orEmpty()
        val etAuth = makeEditText("Auth token or Header: value (optional, encrypted)", password = true).apply {
            setText(existingAuth)
        }

        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pillHttp = TextView(this).apply {
            text = "Streamable HTTP"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val pillSse = TextView(this).apply {
            text = "SSE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        fun styleTransportPills() {
            val isHttp = selectedTransport == "http"
            pillHttp.setTextColor(if (isHttp) COLOR_EMERALD else COLOR_MUTED)
            pillHttp.background = makeRoundedRect(
                if (isHttp) withAlpha(COLOR_EMERALD, 0x22) else COLOR_SURFACE,
                if (isHttp) COLOR_EMERALD else COLOR_SURFACE_BORDER,
                99,
            )
            pillSse.setTextColor(if (!isHttp) COLOR_CYAN else COLOR_MUTED)
            pillSse.background = makeRoundedRect(
                if (!isHttp) withAlpha(COLOR_CYAN, 0x22) else COLOR_SURFACE,
                if (!isHttp) COLOR_CYAN else COLOR_SURFACE_BORDER,
                99,
            )
        }
        pillHttp.setOnClickListener {
            selectedTransport = "http"
            styleTransportPills()
        }
        pillSse.setOnClickListener {
            selectedTransport = "sse"
            styleTransportPills()
        }
        styleTransportPills()
        transportRow.addView(pillHttp, wrapLp(right = 8))
        transportRow.addView(pillSse)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
            addView(etName)
            addView(transportRow, marginLp(top = 8))
            addView(etUrl, marginLp(top = 8))
            addView(etDesc, marginLp(top = 8))
            addView(etAuth, marginLp(top = 8))
            addView(
                TextView(this@MainActivity).apply {
                    text = "Auth tokens stay encrypted locally on this phone in Android Keystore and are never sent to Paseo."
                    textSize = 11f
                    setTextColor(COLOR_MUTED)
                    setPadding(dp(2), dp(6), dp(2), 0)
                },
            )
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (existing == null) "Add Remote MCP Server" else "Edit MCP Server")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text.toString().trim()
                val url = etUrl.text.toString().trim()
                if (name.isEmpty() || (!url.startsWith("https://") && !url.startsWith("http://"))) {
                    toast("Enter a valid name and http(s):// MCP URL")
                    return@setPositiveButton
                }
                val authVal = etAuth.text.toString().trim()
                val id = existing?.id ?: "mcp:${name.lowercase().replace(Regex("[^a-z0-9._-]+"), "_")}_${System.currentTimeMillis() % 10000}"
                RingForegroundService.instance?.upsertGemMcp(
                    GemMcpServerRecord(
                        id = id,
                        name = name,
                        transport = selectedTransport,
                        url = url,
                        description = etDesc.text.toString().trim(),
                        enabled = existing?.enabled ?: true,
                        requiresAuth = existing?.requiresAuth ?: authVal.isNotEmpty(),
                        source = existing?.source ?: "local",
                    ),
                    authHeader = authVal,
                )
                toast("Saved MCP server $name")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGemModelPicker() {
        val items = latestState.gemModels
        showSearchableModelDialog(
            title = "Gemini Model (${items.size})",
            items = items.map { m ->
                val lbl = if (m.description.isNotBlank() && !m.description.equals(m.title, ignoreCase = true)) {
                    "${m.title} · ${m.description}"
                } else {
                    m.title
                }
                Triple(m.id, lbl, "gemini")
            },
            selectedId = latestState.settings.gemModel,
            providers = emptyList(),
        ) { chosen ->
            RingForegroundService.instance?.updateSettings(latestState.settings.copy(gemModel = chosen))
        }
    }

    private fun showGemThinkingPicker() {
        val opts = RinglySettingsStore.GEM_THINKING_OPTIONS
        showDarkPicker("Gemini Thinking Level") {
            setItems(opts.map { it.label }.toTypedArray()) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(gemThinkingLevel = opts[which].id))
            }
        }
    }

    private fun showGemIdleResetPicker() {
        val opts = RinglySettingsStore.AUTO_ARCHIVE_OPTIONS_MIN
        val labels = opts.map {
            if (it <= 0) "Never (keep same chat)" else "${formatAutoArchive(it)} (deletes old chat)"
        }.toTypedArray()
        showDarkPicker("Idle Chat Reset (after Gemini's last reply)") {
            setItems(labels) { _, which ->
                RingForegroundService.instance?.updateSettings(latestState.settings.copy(gemIdleResetMin = opts[which]))
            }
        }
    }

    private fun showGesturePicker(
        title: String,
        items: List<GestureAction> = GestureAction.entries,
        onSelect: (GestureAction) -> Unit,
    ) {
        showDarkPicker(title) {
            setItems(items.map { it.label }.toTypedArray()) { _, which -> onSelect(items[which]) }
        }
    }

    private fun showIntervalPicker(statTitle: String, onSelect: (Int) -> Unit) {
        val mins = RinglySettingsStore.INTERVAL_OPTIONS_MIN
        val labels = mins.map { formatInterval(it) }.toTypedArray()
        showDarkPicker("$statTitle Auto-Measure") {
            setItems(labels) { _, which -> onSelect(mins[which]) }
        }
    }

    private fun showDarkPicker(title: String, configure: AlertDialog.Builder.() -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .apply(configure)
            .show()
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
            ShizukuGrantState.ALREADY_GRANTED -> {
                RingForegroundService.instance?.ensureHidMonitorStarted()
                render(latestState)
                toast("READ_LOGS already granted")
            }
            ShizukuGrantState.READY -> runShizukuReadLogsGrant()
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
                    toast("Start Shizuku, then return — Ringly will grant automatically")
                } else {
                    pendingShizukuAutoGrant = false
                    showShizukuSetupDialog()
                }
            }
            ShizukuGrantState.NOT_INSTALLED -> showShizukuSetupDialog()
            ShizukuGrantState.UNSUPPORTED_VERSION -> {
                toast("Update Shizuku to v11+ to grant READ_LOGS")
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuPermissionHelper.SHIZUKU_WEBSITE)))
                }
            }
        }
    }

    private fun runShizukuReadLogsGrant() {
        shizukuGrantInFlight = true
        render(latestState)
        ShizukuPermissionHelper.grantReadLogsViaShizuku(this) { granted, message ->
            shizukuGrantInFlight = false
            RingForegroundService.instance?.ensureHidMonitorStarted()
            render(latestState)
            if (granted) {
                toast(message)
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Shizuku READ_LOGS Grant")
                    .setMessage(message)
                    .setPositiveButton("Copy ADB Command") { _, _ -> copyAdbGrantCommand() }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun showShizukuSetupDialog() {
        AlertDialog.Builder(this)
            .setTitle("Enable 1x–4x Tap Capture Once")
            .setMessage(
                "Grant READ_LOGS once — Android keeps it across reboots and app updates.\n\n" +
                    "• No PC: Install & start Shizuku (Wireless Debugging), then tap Grant via Shizuku.\n" +
                    "• With PC: Run the ADB command once over USB.",
            )
            .setPositiveButton("Get Shizuku") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuPermissionHelper.SHIZUKU_WEBSITE)))
                }
            }
            .setNeutralButton("Copy ADB") { _, _ -> copyAdbGrantCommand() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyAdbGrantCommand() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ringly READ_LOGS ADB", ShizukuPermissionHelper.ADB_GRANT_CMD))
        toast("Copied ADB grant command")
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
