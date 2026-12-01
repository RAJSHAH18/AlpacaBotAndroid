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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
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

    private lateinit var tvStatus: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rbSolo: RadioButton
    private lateinit var rbTrio: RadioButton
    private lateinit var etTargetSec: EditText
    private lateinit var etThreads: EditText
    private lateinit var etWsUrl: EditText
    private lateinit var cbFreshWs: CheckBox

    private lateinit var etLeaderUid: EditText
    private lateinit var etLeaderSecret: EditText
    private lateinit var llSupporters: LinearLayout
    private lateinit var etSup1Uid: EditText
    private lateinit var etSup1Secret: EditText
    private lateinit var etSup2Uid: EditText
    private lateinit var etSup2Secret: EditText

    private lateinit var btnStartStop: Button
    private lateinit var btnFloat: Button
    private lateinit var btnBattery: Button
    private lateinit var btnClearLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        rgMode = findViewById(R.id.rgMode)
        rbSolo = findViewById(R.id.rbSolo)
        rbTrio = findViewById(R.id.rbTrio)
        etTargetSec = findViewById(R.id.etTargetSec)
        etThreads = findViewById(R.id.etThreads)
        etWsUrl = findViewById(R.id.etWsUrl)
        cbFreshWs = findViewById(R.id.cbFreshWs)

        etLeaderUid = findViewById(R.id.etLeaderUid)
        etLeaderSecret = findViewById(R.id.etLeaderSecret)
        llSupporters = findViewById(R.id.llSupporters)
        etSup1Uid = findViewById(R.id.etSup1Uid)
        etSup1Secret = findViewById(R.id.etSup1Secret)
        etSup2Uid = findViewById(R.id.etSup2Uid)
        etSup2Secret = findViewById(R.id.etSup2Secret)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnFloat = findViewById(R.id.btnFloat)
        btnBattery = findViewById(R.id.btnBattery)
        btnClearLog = findViewById(R.id.btnClearLog)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        loadConfigIntoUi()
        requestNotifPermissionIfNeeded()

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            llSupporters.visibility = if (checkedId == R.id.rbTrio) View.VISIBLE else View.GONE
        }

        btnStartStop.setOnClickListener {
            if (BotLogBus.running.value) {
                stopServiceCommand()
            } else {
                val cfg = readConfigFromUi() ?: return@setOnClickListener
                cfg.save(this)
                startServiceCommand()
            }
        }

        btnFloat.setOnClickListener { toggleFloatingButton() }
        btnBattery.setOnClickListener { openBatteryUnrestrictedSettings() }
        btnClearLog.setOnClickListener { BotLogBus.clear() }

        observeEngineState()
    }

    private fun loadConfigIntoUi() {
        val cfg = BotConfig.load(this)
        if (cfg.isTrioMode) rbTrio.isChecked = true else rbSolo.isChecked = true
        llSupporters.visibility = if (cfg.isTrioMode) View.VISIBLE else View.GONE

        etTargetSec.setText(cfg.targetSec.toString())
        etThreads.setText(cfg.maxThreads.toString())
        etWsUrl.setText(cfg.wsUrl)
        cbFreshWs.isChecked = cfg.verifyEvent4FreshWs

        if (cfg.leaderUid > 0L) etLeaderUid.setText(cfg.leaderUid.toString())
        etLeaderSecret.setText(cfg.leaderSecret)
        if (cfg.sup1Uid > 0L) etSup1Uid.setText(cfg.sup1Uid.toString())
        etSup1Secret.setText(cfg.sup1Secret)
        if (cfg.sup2Uid > 0L) etSup2Uid.setText(cfg.sup2Uid.toString())
        etSup2Secret.setText(cfg.sup2Secret)
    }

    private fun readConfigFromUi(): BotConfig? {
        val leaderUid = etLeaderUid.text.toString().trim().toLongOrNull()
        val leaderSecret = etLeaderSecret.text.toString().trim()
        if (leaderUid == null || leaderUid <= 0L || leaderSecret.isEmpty()) {
            Toast.makeText(this, "Enter valid Leader UID and Secret", Toast.LENGTH_SHORT).show()
            return null
        }

        val targetSec = etTargetSec.text.toString().trim().toDoubleOrNull()
        if (targetSec == null || targetSec < 5.0 || targetSec > 600.0) {
            Toast.makeText(this, "Enter valid Target Seconds (e.g. 45.22)", Toast.LENGTH_SHORT).show()
            return null
        }

        val wsUrl = etWsUrl.text.toString().trim().ifEmpty { "ws://35.154.196.40:14501/ws" }
        val threads = etThreads.text.toString().trim().toIntOrNull() ?: 0
        val isTrio = rbTrio.isChecked
        val sup1Uid = etSup1Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup1Secret = etSup1Secret.text.toString().trim()
        val sup2Uid = etSup2Uid.text.toString().trim().toLongOrNull() ?: 0L
        val sup2Secret = etSup2Secret.text.toString().trim()

        return BotConfig(
            wsUrl = wsUrl,
            isTrioMode = isTrio,
            targetSec = targetSec,
            maxThreads = threads,
            verifyEvent4FreshWs = cbFreshWs.isChecked,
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
                    btnStartStop.text = "STOP ENGINE"
                    btnStartStop.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.accent_red)
                } else {
                    btnStartStop.text = "START ENGINE"
                    btnStartStop.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.accent_green)
                }
            }
        }
        uiScope.launch {
            BotLogBus.status.collectLatest { st ->
                tvStatus.text = "Status: $st"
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
            btnFloat.text = "FLOAT BTN"
            return
        }
        if (!FloatingControlOverlay.canDraw(this)) {
            Toast.makeText(this, "Enable 'Display over other apps' for Alpaca Bot", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        FloatingControlOverlay.show(this)
        btnFloat.text = "HIDE FLOAT"
    }

    override fun onResume() {
        super.onResume()
        btnFloat.text = if (FloatingControlOverlay.isShowing) "HIDE FLOAT" else "FLOAT BTN"
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
