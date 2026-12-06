package com.alpaca.bot

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.util.Rational
import android.widget.ProgressBar
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.NestedScrollView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var rootContainer: LinearLayout
    private lateinit var navBarContainer: LinearLayout

    // Header
    private lateinit var tvLiveHeaderState: TextView
    private lateinit var btnPip: TextView
    private lateinit var btnBattery: TextView

    // Live Picture-in-Picture HUD
    private lateinit var pipOverlayView: LinearLayout
    private lateinit var tvPipStage: TextView
    private lateinit var tvPipPlan: TextView
    private lateinit var tvPipPercent: TextView
    private lateinit var tvPipHeadline: TextView
    private lateinit var pbPipProgress: ProgressBar
    private lateinit var tvPipSub: TextView

    // 3 Panels & Bottom Nav
    private lateinit var panelCockpit: NestedScrollView
    private lateinit var panelSquad: NestedScrollView
    private lateinit var panelFeed: LinearLayout
    private lateinit var navCockpit: TextView
    private lateinit var navSquad: TextView
    private lateinit var navFeed: TextView

    // Control Deck HUD
    private lateinit var stepStage1: TextView
    private lateinit var stepStage2: TextView
    private lateinit var stepFinish: TextView
    private lateinit var orbitalHud: OrbitalHudView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvStatMode: TextView
    private lateinit var tvSessionWins: TextView
    private lateinit var cardStatFloat: LinearLayout
    private lateinit var tvStatFloat: TextView
    private lateinit var cardModeSolo: LinearLayout
    private lateinit var cardModeTrio: LinearLayout
    private lateinit var tabSolo: TextView
    private lateinit var tabTrio: TextView
    private lateinit var btnStartStop: TextView
    private lateinit var btnFloat: TextView
    private lateinit var cardQuickFeed: LinearLayout
    private lateinit var tvQuickLogPreview: TextView

    // One-Time Solo Setup Card
    private lateinit var cardFirstTimeSetup: LinearLayout
    private lateinit var btnAutoCapture: TextView
    private lateinit var btnManualSetup: TextView
    private lateinit var llCaptureListening: LinearLayout
    private lateinit var tvCaptureStatus: TextView
    private lateinit var btnOpenWePlay: TextView
    private lateinit var btnCancelCapture: TextView

    // Vault & Stored UDP
    private lateinit var tvSavedBadge: TextView
    private lateinit var btnMaskSecrets: TextView
    private lateinit var etLeaderUid: EditText
    private lateinit var etLeaderSecret: EditText
    private lateinit var btnCopyUdpString: TextView
    private lateinit var tvCapturedUdpString: TextView
    private lateinit var tvTrioStatusChip: TextView
    private lateinit var etSup1Uid: EditText
    private lateinit var etSup1Secret: EditText
    private lateinit var etSup2Uid: EditText
    private lateinit var etSup2Secret: EditText

    // Live Terminal Logs
    private lateinit var btnUdpString: TextView
    private lateinit var btnCopyLog: TextView
    private lateinit var btnClearLog: TextView
    private lateinit var svLog: NestedScrollView
    private lateinit var tvLog: TextView

    private var isTrioSelected: Boolean = false
    private var secretsMasked: Boolean = false
    private var isBindingUi: Boolean = false
    private var activeTabIndex: Int = 0

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startWePlayCaptureService()
        } else {
            Toast.makeText(this, "VPN permission is needed for one-time WePlay auto-setup", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Full Android 8 -> Android 15/16 Edge-to-Edge Safe Inset Handling (zero clipping or nav-bar overlap!)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        navBarContainer = findViewById(R.id.navBarContainer)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())

            if (isInPictureInPictureMode) {
                view.setPadding(0, 0, 0, 0)
            } else {
                view.setPadding(
                    sysBars.left,
                    sysBars.top,
                    sysBars.right,
                    maxOf(sysBars.bottom, imeInsets.bottom)
                )
                // Hide bottom navigation bar ONLY while software keyboard is open so scrolling/typing never clips!
                navBarContainer.visibility = if (imeVisible) View.GONE else View.VISIBLE
            }
            WindowInsetsCompat.CONSUMED
        }

        tvLiveHeaderState = findViewById(R.id.tvLiveHeaderState)
        btnPip = findViewById(R.id.btnPip)
        btnBattery = findViewById(R.id.btnBattery)

        pipOverlayView = findViewById(R.id.pipOverlayView)
        tvPipStage = findViewById(R.id.tvPipStage)
        tvPipPlan = findViewById(R.id.tvPipPlan)
        tvPipPercent = findViewById(R.id.tvPipPercent)
        tvPipHeadline = findViewById(R.id.tvPipHeadline)
        pbPipProgress = findViewById(R.id.pbPipProgress)
        tvPipSub = findViewById(R.id.tvPipSub)

        panelCockpit = findViewById(R.id.panelCockpit)
        panelSquad = findViewById(R.id.panelSquad)
        panelFeed = findViewById(R.id.panelFeed)
        navCockpit = findViewById(R.id.navCockpit)
        navSquad = findViewById(R.id.navSquad)
        navFeed = findViewById(R.id.navFeed)

        stepStage1 = findViewById(R.id.stepStage1)
        stepStage2 = findViewById(R.id.stepStage2)
        stepFinish = findViewById(R.id.stepFinish)
        orbitalHud = findViewById(R.id.orbitalHud)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvStatMode = findViewById(R.id.tvStatMode)
        tvSessionWins = findViewById(R.id.tvSessionWins)
        cardStatFloat = findViewById(R.id.cardStatFloat)
        tvStatFloat = findViewById(R.id.tvStatFloat)
        cardModeSolo = findViewById(R.id.cardModeSolo)
        cardModeTrio = findViewById(R.id.cardModeTrio)
        tabSolo = findViewById(R.id.tabSolo)
        tabTrio = findViewById(R.id.tabTrio)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnFloat = findViewById(R.id.btnFloat)
        cardQuickFeed = findViewById(R.id.cardQuickFeed)
        tvQuickLogPreview = findViewById(R.id.tvQuickLogPreview)

        cardFirstTimeSetup = findViewById(R.id.cardFirstTimeSetup)
        btnAutoCapture = findViewById(R.id.btnAutoCapture)
        btnManualSetup = findViewById(R.id.btnManualSetup)
        llCaptureListening = findViewById(R.id.llCaptureListening)
        tvCaptureStatus = findViewById(R.id.tvCaptureStatus)
        btnOpenWePlay = findViewById(R.id.btnOpenWePlay)
        btnCancelCapture = findViewById(R.id.btnCancelCapture)

        tvSavedBadge = findViewById(R.id.tvSavedBadge)
        btnMaskSecrets = findViewById(R.id.btnMaskSecrets)
        etLeaderUid = findViewById(R.id.etLeaderUid)
        etLeaderSecret = findViewById(R.id.etLeaderSecret)
        btnCopyUdpString = findViewById(R.id.btnCopyUdpString)
        tvCapturedUdpString = findViewById(R.id.tvCapturedUdpString)
        tvTrioStatusChip = findViewById(R.id.tvTrioStatusChip)
        etSup1Uid = findViewById(R.id.etSup1Uid)
        etSup1Secret = findViewById(R.id.etSup1Secret)
        etSup2Uid = findViewById(R.id.etSup2Uid)
        etSup2Secret = findViewById(R.id.etSup2Secret)

        btnUdpString = findViewById(R.id.btnUdpString)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnClearLog = findViewById(R.id.btnClearLog)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        loadConfigIntoUi()
        attachAutoSaveWatchers()
        requestNotifPermissionIfNeeded()
        refreshBatteryChip()
        switchTab(0)

        navCockpit.setOnClickListener { switchTab(0) }
        navSquad.setOnClickListener { switchTab(1) }
        navFeed.setOnClickListener { switchTab(2) }
        cardQuickFeed.setOnClickListener { switchTab(2) }

        val onSelectSolo = View.OnClickListener {
            applyModeSelection(false)
            autoSaveCurrentInputs()
            FloatingControlOverlay.refreshModePill(this)
            updateOneTimeSetupVisibility()
        }
        val onSelectTrio = View.OnClickListener {
            stopWePlayCaptureService()
            applyModeSelection(true)
            autoSaveCurrentInputs()
            FloatingControlOverlay.refreshModePill(this)
            updateOneTimeSetupVisibility()
        }
        cardModeSolo.setOnClickListener(onSelectSolo)
        tabSolo.setOnClickListener(onSelectSolo)
        cardModeTrio.setOnClickListener(onSelectTrio)
        tabTrio.setOnClickListener(onSelectTrio)

        btnAutoCapture.setOnClickListener { requestOneTimeAutoCapture() }
        btnManualSetup.setOnClickListener {
            stopWePlayCaptureService()
            switchTab(1)
            etLeaderUid.requestFocus()
        }
        btnOpenWePlay.setOnClickListener { launchWePlayApp() }
        btnCancelCapture.setOnClickListener { stopWePlayCaptureService() }

        btnMaskSecrets.setOnClickListener {
            secretsMasked = !secretsMasked
            applySecretMasking()
        }

        btnStartStop.setOnClickListener {
            if (BotLogBus.running.value) {
                BotEngineController.stop(this, preserveCompleted = false)
            } else {
                val cfg = readValidatedConfigFromUi() ?: return@setOnClickListener
                stopWePlayCaptureService()
                cfg.save(this)
                BotEngineController.start(this)
            }
        }

        btnFloat.setOnClickListener { toggleFloatingButton() }
        cardStatFloat.setOnClickListener { toggleFloatingButton() }
        btnPip.setOnClickListener { enterPipNow() }
        btnBattery.setOnClickListener { openBatteryUnrestrictedSettings() }
        btnUdpString.setOnClickListener { onStoredUdpStringClicked() }
        btnCopyUdpString.setOnClickListener { onStoredUdpStringClicked() }
        btnCopyLog.setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Alpaca Pro Log", tvLog.text.toString()))
            Toast.makeText(this, "Terminal log copied ✓", Toast.LENGTH_SHORT).show()
        }
        btnClearLog.setOnClickListener { BotLogBus.clear() }

        observeEngineState()
    }

    private fun switchTab(index: Int) {
        activeTabIndex = index
        panelCockpit.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelSquad.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelFeed.visibility = if (index == 2) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.accent_cyan)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(navCockpit, navSquad, navFeed)
        tabs.forEachIndexed { idx, tv ->
            if (idx == index) {
                tv.setBackgroundResource(R.drawable.bg_nav_item_active)
                tv.setTextColor(activeColor)
            } else {
                tv.background = null
                tv.setTextColor(idleColor)
            }
        }
        if (index == 2) {
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun hasSoloCredentials(): Boolean {
        val uid = etLeaderUid.text.toString().trim().toLongOrNull() ?: 0L
        val sec = etLeaderSecret.text.toString().trim()
        return uid > 0L && sec.isNotEmpty()
    }

    private fun updateOneTimeSetupVisibility() {
        val showSetup = !isTrioSelected && !hasSoloCredentials()
        cardFirstTimeSetup.visibility = if (showSetup) View.VISIBLE else View.GONE
    }

    private fun requestOneTimeAutoCapture() {
        if (isTrioSelected || hasSoloCredentials()) return
        if (CaptureStateBus.state.value is CaptureUiState.Listening) {
            launchWePlayApp()
            return
        }
        val prepIntent = VpnService.prepare(this)
        if (prepIntent != null) {
            vpnPermissionLauncher.launch(prepIntent)
        } else {
            startWePlayCaptureService()
        }
    }

    private fun startWePlayCaptureService() {
        val intent = Intent(this, WePlayCaptureVpnService::class.java).apply {
            action = WePlayCaptureVpnService.ACTION_START_CAPTURE
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun refreshStoredUdpUi(overrideValue: String? = null) {
        val stored = (overrideValue ?: WidgetPrefs.loadUdpFullString(this)).trim()
        tvCapturedUdpString.text = stored
        if (stored.isNotEmpty()) {
            btnUdpString.text = "UDP ✓"
            btnUdpString.setBackgroundResource(R.drawable.bg_chip_emerald)
            btnUdpString.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            btnCopyUdpString.visibility = View.VISIBLE
        } else {
            btnUdpString.text = "UDP: Empty"
            btnUdpString.setBackgroundResource(R.drawable.bg_subcard)
            btnUdpString.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            btnCopyUdpString.visibility = View.GONE
        }
    }

    private fun onStoredUdpStringClicked() {
        val stored = WidgetPrefs.loadUdpFullString(this).trim()
        if (stored.isEmpty()) {
            Toast.makeText(this, "UDP string is empty — captured once during Solo Auto-Capture", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Alpaca Pro UDP String", stored))
        Toast.makeText(this, "Captured UDP string copied ✓", Toast.LENGTH_SHORT).show()
    }

    private fun stopWePlayCaptureService() {
        if (CaptureStateBus.state.value !is CaptureUiState.Listening) return
        val intent = Intent(this, WePlayCaptureVpnService::class.java).apply {
            action = WePlayCaptureVpnService.ACTION_STOP_CAPTURE
        }
        try {
            startService(intent)
        } catch (_: Exception) {
            CaptureStateBus.reset()
        }
    }

    private fun launchWePlayApp() {
        val pkg = WePlayCaptureVpnService.findInstalledWePlayPackage(this)
        if (pkg != null) {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                startActivity(launch)
                return
            }
        }
        Toast.makeText(this, "Open WePlay manually and enter Crazy Alpaca once", Toast.LENGTH_LONG).show()
    }

    private fun attachAutoSaveWatchers() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isBindingUi) {
                    autoSaveCurrentInputs()
                    updateOneTimeSetupVisibility()
                }
            }
        }
        etLeaderUid.addTextChangedListener(watcher)
        etLeaderSecret.addTextChangedListener(watcher)
        etSup1Uid.addTextChangedListener(watcher)
        etSup1Secret.addTextChangedListener(watcher)
        etSup2Uid.addTextChangedListener(watcher)
        etSup2Secret.addTextChangedListener(watcher)
    }

    private fun autoSaveCurrentInputs() {
        val leaderUid = etLeaderUid.text.toString().trim().toLongOrNull() ?: 0L
        val leaderSecret = etLeaderSecret.text.toString().trim()
        val sup1Uid = etSup1Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup1Secret = etSup1Secret.text.toString().trim()
        val sup2Uid = etSup2Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup2Secret = etSup2Secret.text.toString().trim()

        val prev = BotConfig.load(this)
        prev.copy(
            isTrioMode = isTrioSelected,
            leaderUid = leaderUid,
            leaderSecret = leaderSecret,
            sup1Uid = sup1Uid,
            sup1Secret = sup1Secret,
            sup2Uid = sup2Uid,
            sup2Secret = sup2Secret
        ).save(this)

        tvSavedBadge.visibility = if (leaderUid > 0L && leaderSecret.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun applyModeSelection(trio: Boolean) {
        isTrioSelected = trio
        val mint = ContextCompat.getColor(this, R.color.accent_cyan)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        if (trio) {
            cardModeTrio.setBackgroundResource(R.drawable.bg_bento_active)
            tabTrio.setTextColor(mint)
            cardModeSolo.setBackgroundResource(R.drawable.bg_bento_idle)
            tabSolo.setTextColor(muted)
            tvStatMode.text = "Trio 3P"
            tvTrioStatusChip.text = "Trio 3P Active"
            tvTrioStatusChip.setBackgroundResource(R.drawable.bg_chip_emerald)
            tvTrioStatusChip.setTextColor(mint)
        } else {
            cardModeSolo.setBackgroundResource(R.drawable.bg_bento_active)
            tabSolo.setTextColor(mint)
            cardModeTrio.setBackgroundResource(R.drawable.bg_bento_idle)
            tabTrio.setTextColor(muted)
            tvStatMode.text = "Solo 1P"
            tvTrioStatusChip.text = "Solo Active"
            tvTrioStatusChip.setBackgroundResource(R.drawable.bg_subcard)
            tvTrioStatusChip.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }
    }

    private fun applySecretMasking() {
        val method = if (secretsMasked) {
            PasswordTransformationMethod.getInstance()
        } else {
            HideReturnsTransformationMethod.getInstance()
        }
        etLeaderSecret.transformationMethod = method
        etSup1Secret.transformationMethod = method
        etSup2Secret.transformationMethod = method
        btnMaskSecrets.text = if (secretsMasked) "Show Secret" else "Hide Secret"
    }

    private fun loadConfigIntoUi() {
        isBindingUi = true
        val cfg = BotConfig.load(this)
        applyModeSelection(cfg.isTrioMode)

        if (cfg.leaderUid > 0L) etLeaderUid.setText(cfg.leaderUid.toString())
        etLeaderSecret.setText(cfg.leaderSecret)
        if (cfg.sup1Uid > 0L) etSup1Uid.setText(cfg.sup1Uid.toString())
        etSup1Secret.setText(cfg.sup1Secret)
        if (cfg.sup2Uid > 0L) etSup2Uid.setText(cfg.sup2Uid.toString())
        etSup2Secret.setText(cfg.sup2Secret)

        val hasLeader = cfg.leaderUid > 0L && cfg.leaderSecret.isNotBlank()
        tvSavedBadge.visibility = if (hasLeader) View.VISIBLE else View.GONE
        applySecretMasking()
        isBindingUi = false
        refreshStoredUdpUi()
        CaptureStateBus.setUdpFullString(WidgetPrefs.loadUdpFullString(this))
        updateOneTimeSetupVisibility()
    }

    private fun readValidatedConfigFromUi(): BotConfig? {
        val leaderUid = etLeaderUid.text.toString().trim().toLongOrNull()
        val leaderSecret = etLeaderSecret.text.toString().trim()
        if (leaderUid == null || leaderUid <= 0L || leaderSecret.isEmpty()) {
            switchTab(1)
            etLeaderUid.requestFocus()
            Toast.makeText(this, "Use Auto-Capture on Control or enter Leader UID & Secret in Vault", Toast.LENGTH_SHORT).show()
            return null
        }

        val sup1Uid = etSup1Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup1Secret = etSup1Secret.text.toString().trim()
        val sup2Uid = etSup2Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup2Secret = etSup2Secret.text.toString().trim()

        val prev = BotConfig.load(this)
        return prev.copy(
            isTrioMode = isTrioSelected,
            leaderUid = leaderUid,
            leaderSecret = leaderSecret,
            sup1Uid = sup1Uid,
            sup1Secret = sup1Secret,
            sup2Uid = sup2Uid,
            sup2Secret = sup2Secret
        )
    }

    private fun updateStepperUi(stageBadge: String) {
        val activeColor = ContextCompat.getColor(this, R.color.accent_indigo)
        val doneColor = ContextCompat.getColor(this, R.color.accent_cyan)
        val idleColor = ContextCompat.getColor(this, R.color.text_muted)

        fun setStep(tv: TextView, state: Int) {
            when (state) {
                2 -> {
                    tv.setBackgroundResource(R.drawable.bg_step_done)
                    tv.setTextColor(doneColor)
                }
                1 -> {
                    tv.setBackgroundResource(R.drawable.bg_step_active)
                    tv.setTextColor(activeColor)
                }
                else -> {
                    tv.setBackgroundResource(R.drawable.bg_step_idle)
                    tv.setTextColor(idleColor)
                }
            }
        }

        when (stageBadge) {
            "STAGE 1" -> { setStep(stepStage1, 1); setStep(stepStage2, 0); setStep(stepFinish, 0) }
            "STAGE 2" -> { setStep(stepStage1, 2); setStep(stepStage2, 1); setStep(stepFinish, 0) }
            "FINISHING" -> { setStep(stepStage1, 2); setStep(stepStage2, 2); setStep(stepFinish, 1) }
            "COMPLETE" -> { setStep(stepStage1, 2); setStep(stepStage2, 2); setStep(stepFinish, 2) }
            else -> { setStep(stepStage1, 0); setStep(stepStage2, 0); setStep(stepFinish, 0) }
        }
    }

    private fun observeEngineState() {
        uiScope.launch {
            CaptureStateBus.state.collectLatest { st ->
                when (st) {
                    is CaptureUiState.Idle -> {
                        llCaptureListening.visibility = View.GONE
                        btnAutoCapture.text = "⚡ Auto-Capture"
                    }
                    is CaptureUiState.Listening -> {
                        llCaptureListening.visibility = View.VISIBLE
                        tvCaptureStatus.text = st.message
                        tvCaptureStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                        btnAutoCapture.text = "Listening..."
                        btnOpenWePlay.visibility = View.VISIBLE
                    }
                    is CaptureUiState.Success -> {
                        isBindingUi = true
                        etLeaderUid.setText(st.uid.toString())
                        etLeaderSecret.setText(st.secret)
                        tvSavedBadge.visibility = View.VISIBLE
                        isBindingUi = false
                        llCaptureListening.visibility = View.GONE
                        updateOneTimeSetupVisibility()
                        tvStatusDetail.text = "Solo UID ${st.uid} saved automatically — tap Launch Engine!"
                        Toast.makeText(this@MainActivity, "Solo Account Set ✓ — Ready to Play!", Toast.LENGTH_LONG).show()
                        CaptureStateBus.reset()
                    }
                    is CaptureUiState.Error -> {
                        llCaptureListening.visibility = View.VISIBLE
                        tvCaptureStatus.text = st.message
                        tvCaptureStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_rose))
                        btnAutoCapture.text = "⚡ Retry Auto"
                        btnOpenWePlay.visibility = View.GONE
                    }
                }
            }
        }
        uiScope.launch {
            BotLogBus.running.collectLatest { isRunning ->
                if (isRunning) {
                    btnStartStop.text = "■  ABORT ENGINE"
                    btnStartStop.setBackgroundResource(R.drawable.bg_btn_stop)
                    btnStartStop.setTextColor(Color.WHITE)
                    tvLiveHeaderState.text = "● Live • C++17 ${NativeSolver.recommendedThreads(0)}T 4-Wave"
                    tvLiveHeaderState.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                } else {
                    btnStartStop.text = "▶  LAUNCH ENGINE"
                    btnStartStop.setBackgroundResource(R.drawable.bg_btn_start)
                    btnStartStop.setTextColor(Color.parseColor("#04100C"))
                    tvLiveHeaderState.text = "● Standby • C++17 4-Wave"
                    tvLiveHeaderState.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                }
                val p = BotLogBus.progress.value
                orbitalHud.updateState(
                    stage = p.stageBadge,
                    cleared = p.clearedBlocks,
                    total = p.totalBlocks,
                    percent = p.percent,
                    headline = p.headline,
                    planStatus = p.planStatus,
                    plannedBlocks = p.plannedBlocks,
                    running = isRunning
                )
                updatePipHud(p, isRunning)
                refreshPipParams(isRunning)
            }
        }
        uiScope.launch {
            BotLogBus.progress.collectLatest { p ->
                val isRun = BotLogBus.running.value
                updateStepperUi(p.stageBadge)
                orbitalHud.updateState(
                    stage = p.stageBadge,
                    cleared = p.clearedBlocks,
                    total = p.totalBlocks,
                    percent = p.percent,
                    headline = p.headline,
                    planStatus = p.planStatus,
                    plannedBlocks = p.plannedBlocks,
                    running = isRun
                )
                updatePipHud(p, isRun)
                tvStatusDetail.text = p.detail
                tvSessionWins.text = "${p.sessionWins} Wins"
            }
        }
        uiScope.launch {
            FloatingControlOverlay.visibleFlow.collectLatest { showing ->
                if (showing) {
                    btnFloat.text = "✕ Hide"
                    btnFloat.setBackgroundResource(R.drawable.bg_btn_float_on)
                    btnFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                    tvStatFloat.text = "Locked ✓"
                    tvStatFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                } else {
                    btnFloat.text = "◎ Widget"
                    btnFloat.setBackgroundResource(R.drawable.bg_btn_float)
                    btnFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    tvStatFloat.text = "Off"
                    tvStatFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_indigo))
                }
            }
        }
        uiScope.launch {
            CaptureStateBus.udpFullString.collectLatest { udpVal ->
                refreshStoredUdpUi(udpVal.ifEmpty { WidgetPrefs.loadUdpFullString(this@MainActivity) })
            }
        }
        uiScope.launch {
            BotLogBus.logs.collectLatest { text ->
                tvLog.text = text
                val lastLine = text.lineSequence().lastOrNull { it.isNotBlank() } ?: text
                tvQuickLogPreview.text = lastLine
                if (activeTabIndex == 2) {
                    svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun refreshBatteryChip() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                btnBattery.text = "Battery OK ✓"
                btnBattery.setBackgroundResource(R.drawable.bg_chip_emerald)
                btnBattery.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            } else {
                btnBattery.text = "Fix Battery"
                btnBattery.setBackgroundResource(R.drawable.bg_chip_amber)
                btnBattery.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
        } catch (_: Exception) {}
    }

    private fun openBatteryUnrestrictedSettings() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "Battery is already Unrestricted!", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun toggleFloatingButton() {
        autoSaveCurrentInputs()
        if (FloatingControlOverlay.isShowing) {
            FloatingControlOverlay.hide(this)
            return
        }
        if (!FloatingControlOverlay.canDraw(this)) {
            Toast.makeText(this, "Allow 'Display over other apps' for Alpaca Pro", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        FloatingControlOverlay.show(this)
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Tip: Tap 'Fix Battery' once so your phone never kills the widget", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {}
    }

    private fun supportsPip(): Boolean {
        return packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private fun buildPipParams(isRunning: Boolean): PictureInPictureParams {
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val actionIntent = Intent(this, BotForegroundService::class.java).apply {
            action = if (isRunning) BotForegroundService.ACTION_STOP else BotForegroundService.ACTION_START
        }
        val pi = if (isRunning) {
            PendingIntent.getService(this, 61, actionIntent, piFlags)
        } else {
            PendingIntent.getForegroundService(this, 62, actionIntent, piFlags)
        }
        val title = if (isRunning) "Stop" else "Start"
        val icon = Icon.createWithResource(this, R.drawable.ic_bot_notif)
        val remoteAction = RemoteAction(icon, title, "$title Alpaca Pro", pi)

        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(remoteAction))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(isRunning)
        }
        return builder.build()
    }

    private fun refreshPipParams(isRunning: Boolean) {
        if (!supportsPip()) return
        try {
            setPictureInPictureParams(buildPipParams(isRunning))
        } catch (_: Exception) {}
    }

    private fun enterPipNow() {
        if (!supportsPip()) {
            Toast.makeText(this, "Picture-in-Picture is not supported on this device", Toast.LENGTH_SHORT).show()
            return
        }
        autoSaveCurrentInputs()
        try {
            enterPictureInPictureMode(buildPipParams(BotLogBus.running.value))
        } catch (_: Exception) {
            Toast.makeText(this, "Enable Picture-in-Picture for Alpaca Pro in App info", Toast.LENGTH_LONG).show()
        }
    }

    private fun updatePipHud(p: MatchProgress, isRunning: Boolean) {
        tvPipStage.text = when (p.stageBadge) {
            "STAGE 1" -> "STAGE 1"
            "STAGE 2" -> "STAGE 2"
            "FINISHING" -> "HOLD 45s"
            "COMPLETE" -> "DONE ✓"
            "WAITING" -> "LIVE"
            else -> if (isRunning) "LIVE" else "READY"
        }
        if (p.planStatus.isNotEmpty() && p.totalBlocks > 0) {
            tvPipPlan.visibility = View.VISIBLE
            val isFull = p.planStatus == "FULL"
            tvPipPlan.text = if (isFull) "FULL ✓" else "PARTIAL"
            tvPipPlan.setBackgroundResource(if (isFull) R.drawable.bg_chip_emerald else R.drawable.bg_chip_amber)
            tvPipPlan.setTextColor(
                ContextCompat.getColor(this, if (isFull) R.color.accent_cyan else R.color.accent_amber)
            )
        } else {
            tvPipPlan.visibility = View.GONE
        }
        tvPipPercent.text = "${p.percent}%"
        tvPipHeadline.text = if (p.totalBlocks > 0) {
            "${p.clearedBlocks} / ${p.totalBlocks}"
        } else {
            p.headline
        }
        pbPipProgress.progress = p.percent
        tvPipSub.text = if (isRunning) p.detail else "Tap PiP to Start"
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && BotLogBus.running.value && supportsPip()) {
            try {
                enterPictureInPictureMode(buildPipParams(true))
            } catch (_: Exception) {}
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            rootContainer.visibility = View.GONE
            pipOverlayView.visibility = View.VISIBLE
            updatePipHud(BotLogBus.progress.value, BotLogBus.running.value)
        } else {
            pipOverlayView.visibility = View.GONE
            rootContainer.visibility = View.VISIBLE
            ViewCompat.requestApplyInsets(rootContainer)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryChip()
        val cfg = BotConfig.load(this)
        if (!isTrioSelected && cfg.leaderUid > 0L && cfg.leaderSecret.isNotBlank() && !hasSoloCredentials()) {
            isBindingUi = true
            etLeaderUid.setText(cfg.leaderUid.toString())
            etLeaderSecret.setText(cfg.leaderSecret)
            tvSavedBadge.visibility = View.VISIBLE
            isBindingUi = false
        }
        // CRITICAL FIX: Always check & trigger exact checkpoint / engine auto-resume in foreground on reopen!
        BotEngineController.resumeIfNeeded(this)
        if (WidgetPrefs.isPinned(this) && !FloatingControlOverlay.isAttached() && FloatingControlOverlay.canDraw(this)) {
            FloatingControlOverlay.show(this)
        }
        refreshPipParams(BotLogBus.running.value)
        refreshStoredUdpUi()
        updateOneTimeSetupVisibility()
    }

    override fun onDestroy() {
        uiScope.cancel()
        if (isFinishing && !BotLogBus.running.value && !FloatingControlOverlay.isShowing && !WidgetPrefs.isPinned(this)) {
            BotForegroundService.cancelAllNotifs(this)
        }
        super.onDestroy()
    }
}
