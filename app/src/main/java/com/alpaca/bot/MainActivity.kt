package com.alpaca.bot

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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

    private enum class ToastTone { MINT, CYAN, AMBER, CRIMSON }

    private data class PendingToast(
        val tone: ToastTone,
        val title: String,
        val subtitle: String
    )

    private data class PendingVictory(
        val seq: Long,
        val isFull: Boolean,
        val cleared: Int,
        val total: Int,
        val timeLabel: String,
        val profile: String,
        val wins: Int
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var toastHideRunnable: Runnable? = null
    private var victoryHideRunnable: Runnable? = null

    private lateinit var ambientBackdrop: AmbientBackdropView
    private lateinit var rootContainer: LinearLayout
    private lateinit var navBarContainer: LinearLayout
    private lateinit var navRailFrame: FrameLayout
    private lateinit var navActivePill: View

    // Header
    private lateinit var tvLiveHeaderState: TextView
    private lateinit var btnBattery: TextView

    // 4 Panels & Bottom Nav
    private lateinit var panelCockpit: NestedScrollView
    private lateinit var panelMap: LinearLayout
    private lateinit var panelSquad: NestedScrollView
    private lateinit var panelFeed: LinearLayout
    private lateinit var navCockpit: TextView
    private lateinit var navMap: TextView
    private lateinit var navSquad: TextView
    private lateinit var navFeed: TextView

    // Spatial 3D Flip Hero Stage
    private lateinit var heroFlipStage: FrameLayout
    private lateinit var heroFrontFace: LinearLayout
    private lateinit var heroBackFace: LinearLayout
    private lateinit var stepStage1: TextView
    private lateinit var stepStage2: TextView
    private lateinit var stepFinish: TextView
    private lateinit var hologramCore3D: HologramCore3DView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvStatMode: TextView
    private lateinit var cardStatWins: LinearLayout
    private lateinit var tvSessionWins: TextView
    private lateinit var cardStatFloat: LinearLayout
    private lateinit var tvStatFloat: TextView
    private lateinit var btnBackExpandArena: TextView
    private lateinit var btnBackFlipCore: TextView
    private lateinit var miniBoard3D: LiveBoard3DView

    // Thumb-Zone 3D Action Dock & Bento Cards
    private lateinit var btnStartStop: ShimmerIgnitionButton
    private lateinit var btnFloat: TextView
    private lateinit var btnQuickFlip: TextView
    private lateinit var cardModeSolo: LinearLayout
    private lateinit var cardModeTrio: LinearLayout
    private lateinit var tabSolo: TextView
    private lateinit var tabTrio: TextView
    private lateinit var cardQuickFeed: LinearLayout
    private lateinit var tvQuickLogPreview: TextView

    // Live 3D Arena Tab
    private lateinit var tvMapStagePill: TextView
    private lateinit var tvMapTimer: TextView
    private lateinit var tvMapLeftPill: TextView
    private lateinit var tvMapInsightBar: TextView
    private lateinit var tvMapInspectInfo: TextView
    private lateinit var btnMapIds: TextView
    private lateinit var btnMapStyle: TextView
    private lateinit var btnMap3D: TextView
    private lateinit var btnMapXRay: TextView
    private lateinit var btnMapDemo: TextView
    private lateinit var liveBoard3D: LiveBoard3DView
    private lateinit var tileStoryCard: LinearLayout
    private lateinit var tvStoryTitle: TextView
    private lateinit var tvStoryBadge: TextView
    private lateinit var btnStoryBack: TextView
    private lateinit var btnStoryClose: TextView
    private lateinit var tvStorySentence1: TextView
    private lateinit var tvStorySentence2: TextView
    private lateinit var llStoryBehindBlock: LinearLayout
    private lateinit var svStoryChips: HorizontalScrollView
    private lateinit var llStoryChips: LinearLayout
    private lateinit var llStoryNearestBlock: LinearLayout
    private lateinit var tvStoryNearestHeader: TextView
    private lateinit var svStoryNearest: HorizontalScrollView
    private lateinit var llStoryNearest: LinearLayout
    private lateinit var btnStorySpotlightAll: TextView
    private lateinit var btnStoryPeelFloor: TextView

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

    // Live Terminal Feed
    private lateinit var btnUdpString: TextView
    private lateinit var btnCopyLog: TextView
    private lateinit var btnClearLog: TextView
    private lateinit var svLog: NestedScrollView
    private lateinit var tvLog: TextView

    // Unified Animated Scenario Toast Pill
    private lateinit var scenarioToastContainer: LinearLayout
    private lateinit var tvToastIcon: TextView
    private lateinit var tvToastTitle: TextView
    private lateinit var tvToastSub: TextView

    // Full-Screen 3D Flip Victory Overlay
    private lateinit var victoryOverlayRoot: FrameLayout
    private lateinit var victoryParticles: VictoryCelebrationView
    private lateinit var victoryCard: LinearLayout
    private lateinit var tvVictoryBadge: TextView
    private lateinit var tvVictoryTitle: TextView
    private lateinit var tvVictoryBlocks: TextView
    private lateinit var tvVictoryTime: TextView
    private lateinit var tvVictoryStreak: TextView
    private lateinit var tvVictoryProfile: TextView
    private lateinit var btnVictoryContinue: TextView

    private var isTrioSelected: Boolean = false
    private var secretsMasked: Boolean = false
    private var isBindingUi: Boolean = false
    private var activeTabIndex: Int = 0
    private var isHeroFlippedToMap: Boolean = false
    private var isHeroFlipping: Boolean = false
    private var isActivityResumed: Boolean = false
    private val storyBackStack = ArrayList<Int>(16)
    private var activeStoryReport: TileStoryReport? = null

    private var lastStageForToast: String = "READY"
    private var lastPlanForToast: String = ""
    private var lastConnectedSeq: Long = 0L
    private var lastCelebratedSeq: Long = 0L
    private var pendingToast: PendingToast? = null
    private var pendingVictory: PendingVictory? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startWePlayCaptureService()
        } else {
            showScenarioToast(ToastTone.AMBER, "VPN Permission Needed", "Allow local VPN once to auto-capture WePlay")
        }
    }

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdgeBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        CrashGuard.consumeLastCrash(this)?.let { trace ->
            BotLogBus.log("Previous crash captured:\n$trace")
        }

        configureEdgeToEdgeBars()
        setContentView(R.layout.activity_main)

        ambientBackdrop = findViewById(R.id.ambientBackdrop)
        rootContainer = findViewById(R.id.rootContainer)
        navBarContainer = findViewById(R.id.navBarContainer)
        navRailFrame = findViewById(R.id.navRailFrame)
        navActivePill = findViewById(R.id.navActivePill)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())

            view.setPadding(
                sysBars.left,
                sysBars.top,
                sysBars.right,
                maxOf(sysBars.bottom, imeInsets.bottom)
            )
            navBarContainer.visibility = if (imeVisible) View.GONE else View.VISIBLE
            WindowInsetsCompat.CONSUMED
        }

        tvLiveHeaderState = findViewById(R.id.tvLiveHeaderState)
        btnBattery = findViewById(R.id.btnBattery)

        panelCockpit = findViewById(R.id.panelCockpit)
        panelMap = findViewById(R.id.panelMap)
        panelSquad = findViewById(R.id.panelSquad)
        panelFeed = findViewById(R.id.panelFeed)
        navCockpit = findViewById(R.id.navCockpit)
        navMap = findViewById(R.id.navMap)
        navSquad = findViewById(R.id.navSquad)
        navFeed = findViewById(R.id.navFeed)

        heroFlipStage = findViewById(R.id.heroFlipStage)
        heroFrontFace = findViewById(R.id.heroFrontFace)
        heroBackFace = findViewById(R.id.heroBackFace)
        stepStage1 = findViewById(R.id.stepStage1)
        stepStage2 = findViewById(R.id.stepStage2)
        stepFinish = findViewById(R.id.stepFinish)
        hologramCore3D = findViewById(R.id.hologramCore3D)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvStatMode = findViewById(R.id.tvStatMode)
        cardStatWins = findViewById(R.id.cardStatWins)
        tvSessionWins = findViewById(R.id.tvSessionWins)
        cardStatFloat = findViewById(R.id.cardStatFloat)
        tvStatFloat = findViewById(R.id.tvStatFloat)
        btnBackExpandArena = findViewById(R.id.btnBackExpandArena)
        btnBackFlipCore = findViewById(R.id.btnBackFlipCore)
        miniBoard3D = findViewById(R.id.miniBoard3D)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnFloat = findViewById(R.id.btnFloat)
        btnQuickFlip = findViewById(R.id.btnQuickFlip)
        cardModeSolo = findViewById(R.id.cardModeSolo)
        cardModeTrio = findViewById(R.id.cardModeTrio)
        tabSolo = findViewById(R.id.tabSolo)
        tabTrio = findViewById(R.id.tabTrio)
        cardQuickFeed = findViewById(R.id.cardQuickFeed)
        tvQuickLogPreview = findViewById(R.id.tvQuickLogPreview)

        tvMapStagePill = findViewById(R.id.tvMapStagePill)
        tvMapTimer = findViewById(R.id.tvMapTimer)
        tvMapLeftPill = findViewById(R.id.tvMapLeftPill)
        tvMapInsightBar = findViewById(R.id.tvMapInsightBar)
        tvMapInspectInfo = findViewById(R.id.tvMapInspectInfo)
        btnMapIds = findViewById(R.id.btnMapIds)
        btnMapStyle = findViewById(R.id.btnMapStyle)
        btnMap3D = findViewById(R.id.btnMap3D)
        btnMapXRay = findViewById(R.id.btnMapXRay)
        btnMapDemo = findViewById(R.id.btnMapDemo)
        liveBoard3D = findViewById(R.id.liveBoard3D)
        tileStoryCard = findViewById(R.id.tileStoryCard)
        tvStoryTitle = findViewById(R.id.tvStoryTitle)
        tvStoryBadge = findViewById(R.id.tvStoryBadge)
        btnStoryBack = findViewById(R.id.btnStoryBack)
        btnStoryClose = findViewById(R.id.btnStoryClose)
        tvStorySentence1 = findViewById(R.id.tvStorySentence1)
        tvStorySentence2 = findViewById(R.id.tvStorySentence2)
        llStoryBehindBlock = findViewById(R.id.llStoryBehindBlock)
        svStoryChips = findViewById(R.id.svStoryChips)
        llStoryChips = findViewById(R.id.llStoryChips)
        llStoryNearestBlock = findViewById(R.id.llStoryNearestBlock)
        tvStoryNearestHeader = findViewById(R.id.tvStoryNearestHeader)
        svStoryNearest = findViewById(R.id.svStoryNearest)
        llStoryNearest = findViewById(R.id.llStoryNearest)
        btnStorySpotlightAll = findViewById(R.id.btnStorySpotlightAll)
        btnStoryPeelFloor = findViewById(R.id.btnStoryPeelFloor)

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

        scenarioToastContainer = findViewById(R.id.scenarioToastContainer)
        tvToastIcon = findViewById(R.id.tvToastIcon)
        tvToastTitle = findViewById(R.id.tvToastTitle)
        tvToastSub = findViewById(R.id.tvToastSub)

        victoryOverlayRoot = findViewById(R.id.victoryOverlayRoot)
        victoryParticles = findViewById(R.id.victoryParticles)
        victoryCard = findViewById(R.id.victoryCard)
        tvVictoryBadge = findViewById(R.id.tvVictoryBadge)
        tvVictoryTitle = findViewById(R.id.tvVictoryTitle)
        tvVictoryBlocks = findViewById(R.id.tvVictoryBlocks)
        tvVictoryTime = findViewById(R.id.tvVictoryTime)
        tvVictoryStreak = findViewById(R.id.tvVictoryStreak)
        tvVictoryProfile = findViewById(R.id.tvVictoryProfile)
        btnVictoryContinue = findViewById(R.id.btnVictoryContinue)

        // High-resolution 3D perspective camera distance (clean flips on 1080x2400 screens!)
        val camDist = 14000f * resources.displayMetrics.density
        heroFlipStage.cameraDistance = camDist
        heroFrontFace.cameraDistance = camDist
        heroBackFace.cameraDistance = camDist
        victoryCard.cameraDistance = camDist
        cardModeSolo.cameraDistance = camDist
        cardModeTrio.cameraDistance = camDist
        miniBoard3D.isCompactStageMode = true

        attach3DTilt(heroFrontFace, maxDeg = 5.5f)
        attach3DTilt(cardModeSolo, maxDeg = 7.5f)
        attach3DTilt(cardModeTrio, maxDeg = 7.5f)
        attachSpringPress(btnStartStop, btnFloat, btnQuickFlip, btnAutoCapture, btnVictoryContinue, btnMapDemo, btnMap3D, btnMapXRay, btnMapStyle, btnMapIds)

        navRailFrame.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val innerW = v.width - v.paddingLeft - v.paddingRight
            if (innerW > 0) {
                val tabW = innerW / 4
                val lp = navActivePill.layoutParams
                if (lp.width != tabW) {
                    lp.width = tabW
                    navActivePill.layoutParams = lp
                    navActivePill.translationX = (activeTabIndex * tabW).toFloat()
                }
            }
        }

        loadConfigIntoUi()
        attachAutoSaveWatchers()
        requestNotifPermissionIfNeeded()
        refreshBatteryChip()
        switchTab(0, animate = false)

        navCockpit.setOnClickListener { switchTab(0) }
        navMap.setOnClickListener { switchTab(1) }
        navSquad.setOnClickListener { switchTab(2) }
        navFeed.setOnClickListener { switchTab(3) }
        cardQuickFeed.setOnClickListener { switchTab(3) }
        btnBackExpandArena.setOnClickListener { switchTab(1) }
        btnBackFlipCore.setOnClickListener { flipHeroStage() }
        btnQuickFlip.setOnClickListener { flipHeroStage() }

        cardStatWins.setOnClickListener {
            val p = BotLogBus.progress.value
            showVictoryOverlay(
                isFull = true,
                cleared = if (p.totalBlocks > 0) p.clearedBlocks else 234,
                total = if (p.totalBlocks > 0) p.totalBlocks else 234,
                timeLabel = p.elapsedLabel.ifEmpty { "45.2s / 45s" },
                profile = p.planProfile.ifEmpty { "C++17 4-Wave NEON" },
                wins = p.sessionWins.coerceAtLeast(1)
            )
        }

        val onSelectSolo = View.OnClickListener {
            applyModeSelection(false)
            autoSaveCurrentInputs()
            FloatingControlOverlay.refreshModePill(this)
            updateOneTimeSetupVisibility()
            showScenarioToast(ToastTone.CYAN, "Solo 1P Mode", "Classic v4.5.2 Core + 4-Wave NEON")
        }
        val onSelectTrio = View.OnClickListener {
            stopWePlayCaptureService()
            applyModeSelection(true)
            autoSaveCurrentInputs()
            FloatingControlOverlay.refreshModePill(this)
            updateOneTimeSetupVisibility()
            showScenarioToast(ToastTone.CYAN, "Trio 3P Mode", "Supporter borrowing + synced Hot Time active")
        }
        cardModeSolo.setOnClickListener(onSelectSolo)
        tabSolo.setOnClickListener(onSelectSolo)
        cardModeTrio.setOnClickListener(onSelectTrio)
        tabTrio.setOnClickListener(onSelectTrio)

        btnAutoCapture.setOnClickListener { requestOneTimeAutoCapture() }
        btnManualSetup.setOnClickListener {
            stopWePlayCaptureService()
            switchTab(2)
            etLeaderUid.requestFocus()
        }
        btnOpenWePlay.setOnClickListener { launchWePlayApp() }
        btnCancelCapture.setOnClickListener {
            stopWePlayCaptureService()
            showScenarioToast(ToastTone.AMBER, "Auto-Capture Cancelled", "Tap Auto-Capture anytime to retry")
        }

        btnMaskSecrets.setOnClickListener {
            secretsMasked = !secretsMasked
            applySecretMasking()
        }

        btnStartStop.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (BotLogBus.running.value) {
                BotEngineController.stop(this, preserveCompleted = false)
                showScenarioToast(ToastTone.CRIMSON, "Engine Aborted", "WebSocket closed cleanly")
            } else {
                val cfg = readValidatedConfigFromUi() ?: return@setOnClickListener
                stopWePlayCaptureService()
                LiveBoardBus.stopDemo()
                cfg.save(this)
                pendingVictory = null
                BotEngineController.start(this)
                showScenarioToast(ToastTone.CYAN, "Engine Engaged", "Connecting to WePlay & syncing clock...")
            }
        }

        btnFloat.setOnClickListener { toggleFloatingButton() }
        cardStatFloat.setOnClickListener { toggleFloatingButton() }
        btnBattery.setOnClickListener { openBatteryUnrestrictedSettings() }
        btnUdpString.setOnClickListener { onStoredUdpStringClicked() }
        btnCopyUdpString.setOnClickListener { onStoredUdpStringClicked() }
        btnCopyLog.setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Alpaca Pro Log", tvLog.text.toString()))
            showScenarioToast(ToastTone.MINT, "Terminal Feed Copied ✓", "Ready to paste")
        }
        btnClearLog.setOnClickListener {
            BotLogBus.clear()
            showScenarioToast(ToastTone.CYAN, "Feed Cleared", "Terminal reset for next match")
        }

        // 1:1 Live 3D Arena Controls (ZERO Pause!)
        liveBoard3D.onTileInspected = { info ->
            tvMapInspectInfo.text = info
            liveBoard3D.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        liveBoard3D.onInsightUpdated = { insight ->
            tvMapInsightBar.text = insight.headline
            val colRes = when (insight.traySafetyLevel) {
                2 -> R.color.accent_rose
                1 -> R.color.accent_amber
                else -> R.color.accent_cyan
            }
            tvMapInsightBar.setTextColor(ContextCompat.getColor(this, colRes))
        }
        liveBoard3D.onTileStoryChanged = { report ->
            renderInteractiveTileStory(report)
        }
        btnStoryClose.setOnClickListener {
            storyBackStack.clear()
            liveBoard3D.clearInspection(notify = true)
            liveBoard3D.invalidate()
        }
        btnStoryBack.setOnClickListener {
            if (storyBackStack.isNotEmpty()) {
                val prevIdx = storyBackStack.removeAt(storyBackStack.lastIndex)
                liveBoard3D.inspectBlockByIndex(prevIdx, autoPeelIfHidden = true, glideCamera = true)
            }
        }
        btnStorySpotlightAll.setOnClickListener {
            val rep = activeStoryReport ?: return@setOnClickListener
            storyBackStack.clear()
            liveBoard3D.spotlightType(rep.tileType)
        }
        btnStoryPeelFloor.setOnClickListener {
            val rep = activeStoryReport ?: return@setOnClickListener
            liveBoard3D.peelToLayer(rep.layer)
            btnMap3D.text = "Layers"
            btnMap3D.setBackgroundResource(R.drawable.bg_chip_amber)
            btnMap3D.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        }
        btnMapIds.setOnClickListener {
            val next = !liveBoard3D.showTypeIds
            liveBoard3D.showTypeIds = next
            miniBoard3D.showTypeIds = next
            if (next) {
                btnMapIds.text = "Nums ✓"
                btnMapIds.setBackgroundResource(R.drawable.bg_chip_emerald)
                btnMapIds.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                showScenarioToast(ToastTone.MINT, "Server Type IDs Shown", "Corner numbers match exact WePlay block_1..16 IDs")
            } else {
                btnMapIds.text = "Nums"
                btnMapIds.setBackgroundResource(R.drawable.bg_subcard)
                btnMapIds.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
        btnMapStyle.setOnClickListener {
            storyBackStack.clear()
            liveBoard3D.clearInspection(notify = true)
            liveBoard3D.resetZoom()
            liveBoard3D.viewMode = BoardViewMode.GAME_1TO1
            btnMap3D.text = "Normal"
            btnMap3D.setBackgroundResource(R.drawable.bg_chip_emerald)
            btnMap3D.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            tvMapInspectInfo.text = "White = Ready • Grey = Hidden • Tap any tile to X-Ray behind & find nearest match"
            showScenarioToast(ToastTone.CYAN, "Board View Reset", "Showing full clean 1:1 board")
        }
        btnMap3D.setOnClickListener {
            val nextMode = when (liveBoard3D.viewMode) {
                BoardViewMode.GAME_1TO1 -> BoardViewMode.DEPTH_3D
                BoardViewMode.DEPTH_3D -> BoardViewMode.LAYER_PEEL
                BoardViewMode.LAYER_PEEL -> BoardViewMode.GAME_1TO1
            }
            liveBoard3D.viewMode = nextMode
            miniBoard3D.viewMode = if (nextMode == BoardViewMode.LAYER_PEEL) BoardViewMode.GAME_1TO1 else nextMode
            when (nextMode) {
                BoardViewMode.GAME_1TO1 -> {
                    btnMap3D.text = "Normal"
                    btnMap3D.setBackgroundResource(R.drawable.bg_chip_emerald)
                    btnMap3D.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                    showScenarioToast(ToastTone.MINT, "1:1 Crazy Alpaca View", "Exact clean game layout — zero smearing, huge crisp tiles")
                }
                BoardViewMode.DEPTH_3D -> {
                    btnMap3D.text = "3D"
                    btnMap3D.setBackgroundResource(R.drawable.bg_chip_indigo)
                    btnMap3D.setTextColor(ContextCompat.getColor(this, R.color.accent_indigo))
                    showScenarioToast(ToastTone.CYAN, "Smart 3D Depth View", "Clamped 3D tower perspective — never overlaps")
                }
                BoardViewMode.LAYER_PEEL -> {
                    btnMap3D.text = "Layers"
                    btnMap3D.setBackgroundResource(R.drawable.bg_chip_amber)
                    btnMap3D.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                    showScenarioToast(ToastTone.AMBER, "Layer Peel View Active", "Slide the green bar at bottom to peel away top layers!")
                }
            }
        }
        btnMapXRay.setOnClickListener {
            val next = !liveBoard3D.isXRayEnabled
            liveBoard3D.isXRayEnabled = next
            miniBoard3D.isXRayEnabled = next
            if (next) {
                btnMapXRay.text = "X-Ray ✓"
                btnMapXRay.setBackgroundResource(R.drawable.bg_chip_amber)
                btnMapXRay.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                showScenarioToast(ToastTone.AMBER, "Full Board X-Ray ON", "Buried icons revealed • Tap any tile for 3-Layer Stack Peek")
            } else {
                btnMapXRay.text = "X-Ray"
                btnMapXRay.setBackgroundResource(R.drawable.bg_subcard)
                btnMapXRay.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
        btnMapDemo.setOnClickListener {
            if (BotLogBus.running.value) {
                showScenarioToast(ToastTone.AMBER, "Live Match Active", "3D Arena is synced live to your real match")
                return@setOnClickListener
            }
            if (LiveBoardBus.isDemoRunning()) {
                LiveBoardBus.stopDemo()
                btnMapDemo.text = if (LiveBoardBus.hasLastMatchReplay()) "▶ Replay" else "▶ Demo"
                showScenarioToast(ToastTone.CYAN, "Playback Stopped", "Tap anytime to watch again")
            } else if (LiveBoardBus.hasLastMatchReplay()) {
                btnMapDemo.text = "■ Stop"
                showScenarioToast(ToastTone.MINT, "Replaying Last Match 3D", "Watching your actual last Stage 2 board & moves")
                LiveBoardBus.startLastMatchReplay(fastSpeed = false) { isFull, clr, tot, tLbl, prof ->
                    mainHandler.post {
                        btnMapDemo.text = "▶ Replay"
                        if (!isFinishing && !isDestroyed) {
                            showScenarioToast(
                                if (isFull) ToastTone.MINT else ToastTone.AMBER,
                                "Last Match Replay Finished",
                                "$clr/$tot blocks${if (tLbl.isNotBlank()) " • $tLbl" else ""}"
                            )
                        }
                    }
                }
            } else {
                btnMapDemo.text = "■ Stop"
                showScenarioToast(ToastTone.CYAN, "3D Board + Trio Warehouse Demo", "Play 1 match to unlock real Last Match Replay!")
                LiveBoardBus.startDemoPreview {
                    mainHandler.post {
                        btnMapDemo.text = if (LiveBoardBus.hasLastMatchReplay()) "▶ Replay" else "▶ Demo"
                        if (!isFinishing && !isDestroyed) {
                            deliverOrQueueVictory(
                                PendingVictory(
                                    seq = System.currentTimeMillis(),
                                    isFull = true,
                                    cleared = 63,
                                    total = 63,
                                    timeLabel = "45.2s / 45s",
                                    profile = "3D Demo • Warehouse + Crown",
                                    wins = BotLogBus.progress.value.sessionWins.coerceAtLeast(1)
                                )
                            )
                        }
                    }
                }
            }
        }

        btnVictoryContinue.setOnClickListener { hideVictoryOverlay() }
        victoryOverlayRoot.setOnClickListener { hideVictoryOverlay() }

        observeEngineState()
    }

    
    /**
     * Renders the Interactive 2-Sentence Layman Tile Story Card cleanly below the 1:1 Board
     * (never overlaps tiles!), with tappable chips to drill into blocking or hidden tiles!
     */
    private fun renderInteractiveTileStory(report: TileStoryReport?) {
        activeStoryReport = report
        if (report == null) {
            storyBackStack.clear()
            if (tileStoryCard.visibility == View.VISIBLE) {
                tileStoryCard.animate()
                    .alpha(0f)
                    .translationY(16f * resources.displayMetrics.density)
                    .setDuration(150L)
                    .withEndAction { tileStoryCard.visibility = View.GONE }
                    .start()
            }
            return
        }

        tvStoryTitle.text = "${report.emojiTitle}  •  Layer ${report.layer + 1}"
        tvStoryBadge.text = report.statusBadge
        if (report.isOpen) {
            tvStoryBadge.setBackgroundResource(R.drawable.bg_chip_emerald)
            tvStoryBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        } else {
            tvStoryBadge.setBackgroundResource(R.drawable.bg_chip_crimson)
            tvStoryBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_rose))
        }
        btnStoryBack.visibility = if (storyBackStack.isNotEmpty()) View.VISIBLE else View.GONE

        tvStorySentence1.text = report.sentence1
        tvStorySentence2.text = report.sentence2
        btnStorySpotlightAll.text = "✦ All ${report.tileName}s (${report.remainingOfType} left)"
        btnStoryPeelFloor.text = "◎ Peel to Layer ${report.layer + 1}"

        llStoryChips.removeAllViews()
        val dp = resources.displayMetrics.density
        fun addChainChip(prefix: String, ref: StoryTileRef, bgRes: Int, colorRes: Int) {
            val tv = TextView(this).apply {
                text = "$prefix ${BoardTileRenderer.typeEmojiLabel(ref.tileType)}${if (ref.unlocksDirectly) " ✓" else ""}"
                textSize = 10f
                setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(bgRes)
                setPadding((9 * dp).toInt(), (4 * dp).toInt(), (9 * dp).toInt(), (4 * dp).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    storyBackStack.add(report.blockIdx)
                    if (storyBackStack.size > 12) storyBackStack.removeAt(0)
                    liveBoard3D.inspectBlockByIndex(ref.blockIdx, autoPeelIfHidden = true, glideCamera = true)
                }
            }
            llStoryChips.addView(tv)
        }

        for (r in report.blockingTiles.take(3)) addChainChip("🔒 On Top:", r, R.drawable.bg_chip_crimson, R.color.accent_rose)
        for (r in report.layer1Tiles.take(4)) addChainChip("1st Behind:", r, R.drawable.bg_chip_emerald, R.color.accent_cyan)
        for (r in report.layer2Tiles.take(3)) addChainChip("2nd Behind:", r, R.drawable.bg_chip_amber, R.color.accent_amber)
        for (r in report.layer3Tiles.take(2)) addChainChip("3rd Behind:", r, R.drawable.bg_subcard, R.color.text_secondary)

        llStoryBehindBlock.visibility = if (llStoryChips.childCount > 0) View.VISIBLE else View.GONE
        svStoryChips.scrollTo(0, 0)

        // Populate Interactive Nearest Matching Same-Type Tiles (Tap to smoothly glide right there!)
        llStoryNearest.removeAllViews()
        tvStoryNearestHeader.text = "📍 NEAREST ${report.tileName.uppercase()}S ON BOARD (TAP TO GO)"
        for ((mIdx, mRef) in report.nearestSameType.withIndex()) {
            val tagTxt = if (mRef.isOpen) {
                "📍 #${mIdx + 1} Ready ✓"
            } else {
                "📍 #${mIdx + 1} Under ${mRef.blockerCount} 🔒"
            }
            val bgRes = if (mRef.isOpen) R.drawable.bg_chip_indigo else R.drawable.bg_chip_amber
            val colRes = if (mRef.isOpen) R.color.accent_indigo else R.color.accent_amber
            val tv = TextView(this).apply {
                text = "$tagTxt (${BoardTileRenderer.TYPE_EMOJIS_TEXT[BoardTileRenderer.typeSlot(mRef.tileType)]})"
                textSize = 10f
                setTextColor(ContextCompat.getColor(this@MainActivity, colRes))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(bgRes)
                setPadding((9 * dp).toInt(), (4.5f * dp).toInt(), (9 * dp).toInt(), (4.5f * dp).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    storyBackStack.add(report.blockIdx)
                    if (storyBackStack.size > 12) storyBackStack.removeAt(0)
                    liveBoard3D.inspectBlockByIndex(mRef.blockIdx, autoPeelIfHidden = true, glideCamera = true)
                }
            }
            llStoryNearest.addView(tv)
        }
        llStoryNearestBlock.visibility = if (llStoryNearest.childCount > 0) View.VISIBLE else View.GONE
        svStoryNearest.scrollTo(0, 0)

        if (tileStoryCard.visibility != View.VISIBLE) {
            tileStoryCard.visibility = View.VISIBLE
            tileStoryCard.alpha = 0f
            tileStoryCard.translationY = 18f * dp
            tileStoryCard.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun flipHeroStage() {
        if (isHeroFlipping) return
        isHeroFlipping = true
        heroFlipStage.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

        val outView: View = if (isHeroFlippedToMap) heroBackFace else heroFrontFace
        val inView: View = if (isHeroFlippedToMap) heroFrontFace else heroBackFace
        val goingToMap = !isHeroFlippedToMap

        outView.animate()
            .rotationY(if (goingToMap) 90f else -90f)
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(190L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                outView.visibility = View.GONE
                outView.rotationY = 0f
                outView.scaleX = 1f
                outView.scaleY = 1f

                inView.visibility = View.VISIBLE
                inView.rotationY = if (goingToMap) -90f else 90f
                inView.scaleX = 0.92f
                inView.scaleY = 0.92f
                inView.animate()
                    .rotationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(OvershootInterpolator(1.05f))
                    .withEndAction {
                        isHeroFlippedToMap = goingToMap
                        isHeroFlipping = false
                        miniBoard3D.onVisibilityStateChanged()
                        btnQuickFlip.text = if (isHeroFlippedToMap) "↻ 3D Core" else "↻ 3D Map"
                        if (isHeroFlippedToMap) {
                            btnQuickFlip.setBackgroundResource(R.drawable.bg_orb_action_on)
                            btnQuickFlip.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                        } else {
                            btnQuickFlip.setBackgroundResource(R.drawable.bg_orb_action)
                            btnQuickFlip.setTextColor(ContextCompat.getColor(this, R.color.accent_indigo))
                        }
                    }
                    .start()
            }
            .start()
    }

    private fun attach3DTilt(target: View, maxDeg: Float) {
        target.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val w = v.width.coerceAtLeast(1).toFloat()
                    val h = v.height.coerceAtLeast(1).toFloat()
                    val nx = ((ev.x / w) - 0.5f).coerceIn(-0.5f, 0.5f) * 2f
                    val ny = ((ev.y / h) - 0.5f).coerceIn(-0.5f, 0.5f) * 2f
                    v.animate()
                        .rotationY(nx * maxDeg)
                        .rotationX(-ny * maxDeg)
                        .scaleX(0.985f)
                        .scaleY(0.985f)
                        .setDuration(75L)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .rotationY(0f)
                        .rotationX(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .start()
                }
            }
            false
        }
    }

    private fun attachSpringPress(vararg views: View) {
        for (v in views) {
            v.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(85L).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(200L)
                            .setInterpolator(OvershootInterpolator(1.8f))
                            .start()
                    }
                }
                false
            }
        }
    }

    /**
     * Foreground-aware Scenario Toast: if the user is currently in WePlay, queues the toast
     * so it animates live the instant they return to Alpaca Pro!
     */
    private fun showScenarioToast(
        tone: ToastTone,
        title: String,
        subtitle: String = "",
        queueIfBackground: Boolean = false,
        systemToastIfBg: Boolean = false
    ) {
        if (!isActivityResumed) {
            if (queueIfBackground) {
                pendingToast = PendingToast(tone, title, subtitle)
            }
            if (systemToastIfBg) {
                val msg = if (subtitle.isNotBlank()) "$title — $subtitle" else title
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
            return
        }

        toastHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val (bgRes, accentColor, iconStr) = when (tone) {
            ToastTone.MINT -> Triple(R.drawable.bg_toast_mint, ContextCompat.getColor(this, R.color.accent_cyan), "✓")
            ToastTone.CYAN -> Triple(R.drawable.bg_toast_cyan, ContextCompat.getColor(this, R.color.accent_indigo), "●")
            ToastTone.AMBER -> Triple(R.drawable.bg_toast_amber, ContextCompat.getColor(this, R.color.accent_amber), "▲")
            ToastTone.CRIMSON -> Triple(R.drawable.bg_toast_crimson, ContextCompat.getColor(this, R.color.accent_rose), "■")
        }
        scenarioToastContainer.setBackgroundResource(bgRes)
        tvToastIcon.text = iconStr
        tvToastIcon.setTextColor(accentColor)
        tvToastTitle.text = title
        if (subtitle.isNotBlank()) {
            tvToastSub.text = subtitle
            tvToastSub.visibility = View.VISIBLE
        } else {
            tvToastSub.visibility = View.GONE
        }

        scenarioToastContainer.animate().cancel()
        scenarioToastContainer.visibility = View.VISIBLE
        scenarioToastContainer.alpha = 0f
        scenarioToastContainer.translationY = -48f * resources.displayMetrics.density
        scenarioToastContainer.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()

        val hideRun = Runnable {
            scenarioToastContainer.animate()
                .alpha(0f)
                .translationY(-36f * resources.displayMetrics.density)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { scenarioToastContainer.visibility = View.GONE }
                .start()
        }
        toastHideRunnable = hideRun
        mainHandler.postDelayed(hideRun, 2800L)
    }

    private fun deliverOrQueueVictory(v: PendingVictory) {
        if (!isActivityResumed) {
            pendingVictory = v
            return
        }
        lastCelebratedSeq = v.seq
        pendingVictory = null
        showVictoryOverlay(v.isFull, v.cleared, v.total, v.timeLabel, v.profile, v.wins)
    }

    private fun showVictoryOverlay(
        isFull: Boolean,
        cleared: Int,
        total: Int,
        timeLabel: String,
        profile: String,
        wins: Int
    ) {
        victoryHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val accentRes = if (isFull) R.color.accent_cyan else R.color.accent_amber
        val accentCol = ContextCompat.getColor(this, accentRes)

        victoryCard.setBackgroundResource(if (isFull) R.drawable.bg_victory_card_full else R.drawable.bg_victory_card_partial)
        tvVictoryBadge.setBackgroundResource(if (isFull) R.drawable.bg_chip_emerald else R.drawable.bg_chip_amber)
        tvVictoryBadge.setTextColor(accentCol)
        tvVictoryBadge.text = if (isFull) "🏆  APEX VICTORY" else "⚡  STAGE 2 COMPLETE"
        tvVictoryTitle.text = if (isFull) "FULL PUZZLE CLEARED" else "PARTIAL CLEAR"
        val pct = if (total > 0) ((cleared * 100) / total).coerceIn(0, 100) else 100
        tvVictoryBlocks.text = if (total > 0) "$cleared / $total BLOCKS • $pct%" else "MATCH FINISHED • 100%"
        tvVictoryBlocks.setTextColor(accentCol)
        tvVictoryTime.text = timeLabel.ifEmpty { "45.2s / 45s" }
        tvVictoryStreak.text = if (wins == 1) "🔥 1 WIN" else "🔥 $wins WINS"
        tvVictoryStreak.setTextColor(accentCol)
        tvVictoryProfile.text = if (profile.isNotBlank()) "Solver: $profile" else "Solver: C++17 4-Wave NEON"

        victoryOverlayRoot.visibility = View.VISIBLE
        victoryOverlayRoot.alpha = 0f
        victoryCard.scaleX = 0.72f
        victoryCard.scaleY = 0.72f
        victoryCard.rotationY = -68f
        victoryCard.translationY = 30f * resources.displayMetrics.density

        victoryOverlayRoot.animate().alpha(1f).setDuration(220L).start()
        victoryCard.animate()
            .scaleX(1f)
            .scaleY(1f)
            .rotationY(0f)
            .translationY(0f)
            .setDuration(460L)
            .setInterpolator(OvershootInterpolator(1.22f))
            .start()

        victoryOverlayRoot.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        victoryParticles.post {
            if (victoryOverlayRoot.visibility == View.VISIBLE) {
                victoryParticles.triggerCelebration(isFull)
            }
        }

        val autoHide = Runnable { hideVictoryOverlay() }
        victoryHideRunnable = autoHide
        mainHandler.postDelayed(autoHide, 4900L)
    }

    private fun hideVictoryOverlay() {
        victoryHideRunnable?.let { mainHandler.removeCallbacks(it) }
        victoryHideRunnable = null
        if (victoryOverlayRoot.visibility != View.VISIBLE) return
        victoryParticles.stopCelebration()
        victoryOverlayRoot.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { victoryOverlayRoot.visibility = View.GONE }
            .start()
    }

    private fun switchTab(index: Int, animate: Boolean = true) {
        val dir = if (index >= activeTabIndex) 1f else -1f
        activeTabIndex = index
        val panels = listOf<View>(panelCockpit, panelMap, panelSquad, panelFeed)
        panels.forEachIndexed { idx, p ->
            if (idx == index) {
                p.visibility = View.VISIBLE
                if (animate) {
                    p.alpha = 0f
                    p.translationX = dir * 18f * resources.displayMetrics.density
                    p.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(200L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                } else {
                    p.alpha = 1f
                    p.translationX = 0f
                }
            } else {
                p.visibility = View.GONE
            }
        }

        // Smooth zero-pause animation handoff: hidden 3D views stop drawing immediately!
        liveBoard3D.onVisibilityStateChanged()
        miniBoard3D.onVisibilityStateChanged()

        val innerW = navRailFrame.width - navRailFrame.paddingLeft - navRailFrame.paddingRight
        if (innerW > 0) {
            val targetX = (index * (innerW / 4)).toFloat()
            if (animate) {
                navActivePill.animate()
                    .translationX(targetX)
                    .setDuration(230L)
                    .setInterpolator(OvershootInterpolator(1.05f))
                    .start()
            } else {
                navActivePill.translationX = targetX
            }
        }

        val activeColor = ContextCompat.getColor(this, R.color.accent_cyan)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(navCockpit, navMap, navSquad, navFeed)
        tabs.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == index) activeColor else idleColor)
            if (idx == index && animate) tv.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (index == 3) {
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
            showScenarioToast(ToastTone.AMBER, "UDP String Empty", "Captured once during Solo Auto-Capture")
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Alpaca Pro UDP String", stored))
        showScenarioToast(ToastTone.MINT, "UDP String Copied ✓", "Saved to clipboard")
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
        showScenarioToast(ToastTone.AMBER, "Open WePlay Manually", "Enter Crazy Alpaca once to finish capture")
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
            switchTab(2)
            etLeaderUid.requestFocus()
            showScenarioToast(ToastTone.CRIMSON, "Credentials Required", "Enter Leader UID & Secret in Vault or use Auto-Capture")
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
                        tvStatusDetail.text = "Solo UID ${st.uid} captured ✓ — Tap Engage Engine!"
                        // Instant feedback in WePlay (system toast) + guaranteed Mint banner replay on return!
                        showScenarioToast(
                            ToastTone.MINT,
                            "Solo Account Captured ✓",
                            "UID ${st.uid} + Secret saved — Tap Engage Engine!",
                            queueIfBackground = true,
                            systemToastIfBg = true
                        )
                        CaptureStateBus.reset()
                    }
                    is CaptureUiState.Error -> {
                        llCaptureListening.visibility = View.VISIBLE
                        tvCaptureStatus.text = st.message
                        tvCaptureStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_rose))
                        btnAutoCapture.text = "⚡ Retry Auto"
                        btnOpenWePlay.visibility = View.GONE
                        showScenarioToast(ToastTone.CRIMSON, "Capture Interrupted", st.message, queueIfBackground = true)
                    }
                }
            }
        }
        uiScope.launch {
            BotLogBus.connectedEvent.collectLatest { ev ->
                if (ev.seq > lastConnectedSeq && ev.modeName.isNotEmpty()) {
                    lastConnectedSeq = ev.seq
                    showScenarioToast(
                        ToastTone.MINT,
                        "Connected Successfully ✓",
                        "${ev.modeName} mode linked • Classic Core ready",
                        queueIfBackground = true
                    )
                }
            }
        }
        uiScope.launch {
            BotLogBus.running.collectLatest { isRunning ->
                btnStartStop.setEngineRunning(isRunning)
                if (isRunning) {
                    tvLiveHeaderState.text = "● Live • C++17 ${NativeSolver.recommendedThreads(0)}T • Classic Core"
                    tvLiveHeaderState.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                    btnMapDemo.text = "Live Sync"
                } else {
                    tvLiveHeaderState.text = "● Standby • 3D Kinetic • Classic Core"
                    tvLiveHeaderState.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    if (!LiveBoardBus.isDemoRunning()) btnMapDemo.text = if (LiveBoardBus.hasLastMatchReplay()) "▶ Replay" else "▶ Demo"
                }
                val p = BotLogBus.progress.value
                ambientBackdrop.setThemeMood(p.stageBadge, p.planStatus, isRunning)
                hologramCore3D.updateState(
                    stage = p.stageBadge,
                    cleared = p.clearedBlocks,
                    total = p.totalBlocks,
                    percent = p.percent,
                    headline = p.headline,
                    planStatus = p.planStatus,
                    plannedBlocks = p.plannedBlocks,
                    running = isRunning,
                    elapsedLabel = p.elapsedLabel
                )
            }
        }
        uiScope.launch {
            BotLogBus.progress.collectLatest { p ->
                val isRun = BotLogBus.running.value
                updateStepperUi(p.stageBadge)
                ambientBackdrop.setThemeMood(p.stageBadge, p.planStatus, isRun)
                hologramCore3D.updateState(
                    stage = p.stageBadge,
                    cleared = p.clearedBlocks,
                    total = p.totalBlocks,
                    percent = p.percent,
                    headline = p.headline,
                    planStatus = p.planStatus,
                    plannedBlocks = p.plannedBlocks,
                    running = isRun,
                    elapsedLabel = p.elapsedLabel
                )
                tvStatusDetail.text = p.detail
                tvSessionWins.text = "${p.sessionWins} Wins"

                if (p.totalBlocks > 0) {
                    val tPart = if (p.elapsedLabel.isNotEmpty()) " • ${p.elapsedLabel}" else ""
                    tvMapTimer.text = "${p.clearedBlocks}/${p.totalBlocks}$tPart"
                }

                if (p.planStatus != lastPlanForToast) {
                    lastPlanForToast = p.planStatus
                    if (p.planStatus == "FULL" && p.totalBlocks > 0) {
                        showScenarioToast(ToastTone.MINT, "FULL PUZZLE LOCKED ✓", "${p.plannedBlocks}/${p.totalBlocks} blocks • ${p.planProfile}", queueIfBackground = true)
                    } else if (p.planStatus == "PARTIAL" && p.totalBlocks > 0) {
                        showScenarioToast(ToastTone.AMBER, "Partial Route Planned", "${p.plannedBlocks}/${p.totalBlocks} blocks • ${p.planProfile}", queueIfBackground = true)
                    }
                }
                if (p.stageBadge != lastStageForToast) {
                    lastStageForToast = p.stageBadge
                    when (p.stageBadge) {
                        "STAGE 1" -> showScenarioToast(ToastTone.CYAN, "Stage 1 Started", "Fast burst clearing active")
                        "FINISHING" -> showScenarioToast(ToastTone.AMBER, "Holding Final Tile", "Waiting for exact 45.22s trigger")
                    }
                }

                if (p.isCompleted && p.stageBadge == "COMPLETE" && p.completionSeq > lastCelebratedSeq) {
                    deliverOrQueueVictory(
                        PendingVictory(
                            seq = p.completionSeq,
                            isFull = p.planStatus != "PARTIAL",
                            cleared = p.clearedBlocks,
                            total = p.totalBlocks,
                            timeLabel = p.elapsedLabel,
                            profile = p.planProfile,
                            wins = p.sessionWins
                        )
                    )
                }
            }
        }
        uiScope.launch {
            LiveBoardBus.snapshot.collectLatest { snap ->
                liveBoard3D.renderSnapshot(snap)
                miniBoard3D.renderSnapshot(snap)
                val pillTxt = when {
                    snap.isReplay -> "LAST REPLAY"
                    snap.isDemo -> "3D DEMO"
                    snap.totalCount == 0 -> "STANDBY"
                    snap.stageBadge == "STAGE 1" -> "STAGE 1"
                    snap.stageBadge == "STAGE 2" -> "STAGE 2 LIVE"
                    snap.stageBadge == "COMPLETE" -> "COMPLETE ✓"
                    else -> snap.stageBadge
                }
                if (!BotLogBus.running.value && !LiveBoardBus.isDemoRunning()) {
                    btnMapDemo.text = if (snap.hasRecordedMatch) "▶ Replay" else "▶ Demo"
                }
                tvMapStagePill.text = pillTxt
                val bg = when {
                    snap.stageBadge == "COMPLETE" -> R.drawable.bg_chip_emerald
                    snap.isDemo -> R.drawable.bg_chip_amber
                    snap.totalCount > 0 -> R.drawable.bg_chip_indigo
                    else -> R.drawable.bg_subcard
                }
                tvMapStagePill.setBackgroundResource(bg)
                val remLeft = (snap.totalCount - snap.clearedCount).coerceAtLeast(0)
                tvMapLeftPill.text = "$remLeft LEFT"
                if (snap.isDemo || snap.isReplay || BotLogBus.progress.value.totalBlocks == 0) {
                    tvMapTimer.text = "${snap.clearedCount}/${snap.totalCount}"
                }
            }
        }
        uiScope.launch {
            FloatingControlOverlay.visibleFlow.collectLatest { showing ->
                if (showing) {
                    btnFloat.text = "✕ Hide"
                    btnFloat.setBackgroundResource(R.drawable.bg_orb_action_on)
                    btnFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                    tvStatFloat.text = "Locked ✓"
                    tvStatFloat.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                } else {
                    btnFloat.text = "◎ Float"
                    btnFloat.setBackgroundResource(R.drawable.bg_orb_action)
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
                if (lastLine.contains("CMD_SYNC Reconciled")) {
                    showScenarioToast(ToastTone.AMBER, "Network Synced ✓", "Zero-SOS CMD_SYNC recovered seamlessly", queueIfBackground = true)
                }
                if (activeTabIndex == 3) {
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
                showScenarioToast(ToastTone.MINT, "Battery Unrestricted ✓", "Background protection is already active")
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun toggleFloatingButton() {
        autoSaveCurrentInputs()
        if (FloatingControlOverlay.isShowing) {
            FloatingControlOverlay.hide(this)
            showScenarioToast(ToastTone.CYAN, "Floating Widget Hidden", "Engine stays unaffected in notification bar")
            return
        }
        if (!FloatingControlOverlay.canDraw(this)) {
            showScenarioToast(ToastTone.AMBER, "Overlay Permission Needed", "Allow 'Display over other apps' for Alpaca Pro")
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        FloatingControlOverlay.show(this)
        showScenarioToast(ToastTone.MINT, "Floating Widget Locked ✓", "Drag anywhere over WePlay")
    }

    override fun onPause() {
        isActivityResumed = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        refreshBatteryChip()
        val cfg = BotConfig.load(this)
        if (!isTrioSelected && cfg.leaderUid > 0L && cfg.leaderSecret.isNotBlank() && !hasSoloCredentials()) {
            isBindingUi = true
            etLeaderUid.setText(cfg.leaderUid.toString())
            etLeaderSecret.setText(cfg.leaderSecret)
            tvSavedBadge.visibility = View.VISIBLE
            isBindingUi = false
        }
        BotEngineController.resumeIfNeeded(this)
        if (WidgetPrefs.isPinned(this) && !FloatingControlOverlay.isAttached() && FloatingControlOverlay.canDraw(this)) {
            FloatingControlOverlay.show(this)
        }
        refreshStoredUdpUi()
        updateOneTimeSetupVisibility()
        liveBoard3D.onVisibilityStateChanged()
        miniBoard3D.onVisibilityStateChanged()

        // Replay any Capture Success / Connected / Victory Celebration that occurred while user was in WePlay!
        val queuedToast = pendingToast
        if (queuedToast != null) {
            pendingToast = null
            mainHandler.postDelayed({
                if (isActivityResumed && !isFinishing && !isDestroyed) {
                    showScenarioToast(queuedToast.tone, queuedToast.title, queuedToast.subtitle)
                }
            }, 140L)
        }

        val queuedVic = pendingVictory
        if (queuedVic != null && queuedVic.seq > lastCelebratedSeq) {
            pendingVictory = null
            lastCelebratedSeq = queuedVic.seq
            mainHandler.postDelayed({
                if (isActivityResumed && !isFinishing && !isDestroyed) {
                    showVictoryOverlay(
                        isFull = queuedVic.isFull,
                        cleared = queuedVic.cleared,
                        total = queuedVic.total,
                        timeLabel = queuedVic.timeLabel,
                        profile = queuedVic.profile,
                        wins = queuedVic.wins
                    )
                }
            }, 180L)
        }
    }

    override fun onDestroy() {
        isActivityResumed = false
        toastHideRunnable?.let { mainHandler.removeCallbacks(it) }
        victoryHideRunnable?.let { mainHandler.removeCallbacks(it) }
        victoryParticles.stopCelebration()
        LiveBoardBus.stopDemo()
        uiScope.cancel()
        if (isFinishing && !BotLogBus.running.value && !FloatingControlOverlay.isShowing && !WidgetPrefs.isPinned(this)) {
            BotForegroundService.cancelAllNotifs(this)
        }
        super.onDestroy()
    }
}
