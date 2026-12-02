package com.alpaca.bot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var btnBattery: TextView
    private lateinit var tvStageBadge: TextView
    private lateinit var tvPercent: TextView
    private lateinit var tvBlockCounter: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var pbMatch: ProgressBar
    private lateinit var tvSessionWins: TextView

    private lateinit var btnStartStop: TextView
    private lateinit var btnFloat: TextView

    private lateinit var tabSolo: TextView
    private lateinit var tabTrio: TextView

    private lateinit var rowAccountsHeader: LinearLayout
    private lateinit var tvAccountToggle: TextView
    private lateinit var llAccountFields: LinearLayout
    private lateinit var etLeaderUid: EditText
    private lateinit var etLeaderSecret: EditText
    private lateinit var llSupporters: LinearLayout
    private lateinit var etSup1Uid: EditText
    private lateinit var etSup1Secret: EditText
    private lateinit var etSup2Uid: EditText
    private lateinit var etSup2Secret: EditText

    private lateinit var btnClearLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    private var isTrioSelected: Boolean = false
    private var accountsExpanded: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnBattery = findViewById(R.id.btnBattery)
        tvStageBadge = findViewById(R.id.tvStageBadge)
        tvPercent = findViewById(R.id.tvPercent)
        tvBlockCounter = findViewById(R.id.tvBlockCounter)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        pbMatch = findViewById(R.id.pbMatch)
        tvSessionWins = findViewById(R.id.tvSessionWins)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnFloat = findViewById(R.id.btnFloat)

        tabSolo = findViewById(R.id.tabSolo)
        tabTrio = findViewById(R.id.tabTrio)

        rowAccountsHeader = findViewById(R.id.rowAccountsHeader)
        tvAccountToggle = findViewById(R.id.tvAccountToggle)
        llAccountFields = findViewById(R.id.llAccountFields)
        etLeaderUid = findViewById(R.id.etLeaderUid)
        etLeaderSecret = findViewById(R.id.etLeaderSecret)
        llSupporters = findViewById(R.id.llSupporters)
        etSup1Uid = findViewById(R.id.etSup1Uid)
        etSup1Secret = findViewById(R.id.etSup1Secret)
        etSup2Uid = findViewById(R.id.etSup2Uid)
        etSup2Secret = findViewById(R.id.etSup2Secret)

        btnClearLog = findViewById(R.id.btnClearLog)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        loadConfigIntoUi()
        requestNotifPermissionIfNeeded()
        refreshBatteryChip()

        tabSolo.setOnClickListener { applyModeSelection(false) }
        tabTrio.setOnClickListener { applyModeSelection(true) }

        rowAccountsHeader.setOnClickListener {
            accountsExpanded = !accountsExpanded
            updateAccountsVisibility()
        }

        btnStartStop.setOnClickListener {
            if (BotLogBus.running.value) {
                stopServiceCommand()
            } else {
                val cfg = readConfigFromUi() ?: return@setOnClickListener
                cfg.save(this)
                accountsExpanded = false
                updateAccountsVisibility()
                startServiceCommand()
            }
        }

        btnFloat.setOnClickListener { toggleFloatingButton() }
        btnBattery.setOnClickListener { openBatteryUnrestrictedSettings() }
        btnClearLog.setOnClickListener { BotLogBus.clear() }

        observeEngineState()
    }

    private fun applyModeSelection(trio: Boolean) {
        isTrioSelected = trio
        if (trio) {
            tabTrio.setBackgroundResource(R.drawable.bg_segment_active)
            tabTrio.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            tabSolo.background = null
            tabSolo.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            llSupporters.visibility = View.VISIBLE
        } else {
            tabSolo.setBackgroundResource(R.drawable.bg_segment_active)
            tabSolo.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            tabTrio.background = null
            tabTrio.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            llSupporters.visibility = View.GONE
        }
    }

    private fun updateAccountsVisibility() {
        llAccountFields.visibility = if (accountsExpanded) View.VISIBLE else View.GONE
        tvAccountToggle.text = if (accountsExpanded) "Hide ▲" else "Edit ▼"
    }

    private fun loadConfigIntoUi() {
        val cfg = BotConfig.load(this)
        applyModeSelection(cfg.isTrioMode)

        if (cfg.leaderUid > 0L) etLeaderUid.setText(cfg.leaderUid.toString())
        etLeaderSecret.setText(cfg.leaderSecret)
        if (cfg.sup1Uid > 0L) etSup1Uid.setText(cfg.sup1Uid.toString())
        etSup1Secret.setText(cfg.sup1Secret)
        if (cfg.sup2Uid > 0L) etSup2Uid.setText(cfg.sup2Uid.toString())
        etSup2Secret.setText(cfg.sup2Secret)

        accountsExpanded = (cfg.leaderUid <= 0L || cfg.leaderSecret.isBlank())
        updateAccountsVisibility()
    }

    private fun readConfigFromUi(): BotConfig? {
        val leaderUid = etLeaderUid.text.toString().trim().toLongOrNull()
        val leaderSecret = etLeaderSecret.text.toString().trim()
        if (leaderUid == null || leaderUid <= 0L || leaderSecret.isEmpty()) {
            accountsExpanded = true
            updateAccountsVisibility()
            Toast.makeText(this, "Enter your Leader UID and Secret first", Toast.LENGTH_SHORT).show()
            return null
        }

        val sup1Uid = etSup1Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup1Secret = etSup1Secret.text.toString().trim()
        val sup2Uid = etSup2Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup2Secret = etSup2Secret.text.toString().trim()

        return BotConfig(
            isTrioMode = isTrioSelected,
            leaderUid = leaderUid,
            leaderSecret = leaderSecret,
            sup1Uid = sup1Uid,
            sup1Secret = sup1Secret,
            sup2Uid = sup2Uid,
            sup2Secret = sup2Secret
        )
    }

    private fun startServiceCommand() {
        val intent = Intent(this, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopServiceCommand() {
        val intent = Intent(this, BotForegroundService::class.java).apply {
            action = BotForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeEngineState() {
        uiScope.launch {
            BotLogBus.running.collectLatest { isRunning ->
                if (isRunning) {
                    btnStartStop.text = "STOP"
                    btnStartStop.setBackgroundResource(R.drawable.bg_btn_stop)
                } else {
                    btnStartStop.text = "START"
                    btnStartStop.setBackgroundResource(R.drawable.bg_btn_start)
                }
            }
        }
        uiScope.launch {
            BotLogBus.progress.collectLatest { p ->
                tvStageBadge.text = p.stageBadge
                tvPercent.text = "${p.percent}%"
                tvBlockCounter.text = if (p.totalBlocks > 0) {
                    "${p.clearedBlocks} / ${p.totalBlocks} Blocks"
                } else {
                    p.headline
                }
                tvStatusDetail.text = p.detail
                pbMatch.progress = p.percent
                tvSessionWins.text = "${p.sessionWins} Completed"

                val chipBg = when (p.stageBadge) {
                    "COMPLETE" -> R.drawable.bg_chip_emerald
                    "FINISHING" -> R.drawable.bg_chip_amber
                    else -> R.drawable.bg_chip_indigo
                }
                tvStageBadge.setBackgroundResource(chipBg)
            }
        }
        uiScope.launch {
            BotLogBus.logs.collectLatest { text ->
                tvLog.text = text
                svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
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
                btnBattery.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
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
        val cfg = readConfigFromUi()
        if (cfg != null) cfg.save(this)
        if (FloatingControlOverlay.isShowing) {
            FloatingControlOverlay.hide()
            btnFloat.text = "Floating: OFF"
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
        btnFloat.text = "Floating: ON"
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryChip()
        btnFloat.text = if (FloatingControlOverlay.isShowing) "Floating: ON" else "Floating: OFF"
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
