package cn.silverdragon.draarl.poc.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.KeyEvent
import android.widget.Button
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import cn.silverdragon.draarl.poc.R
import cn.silverdragon.draarl.poc.config.DeviceConfig
import cn.silverdragon.draarl.poc.config.PocPrefs
import cn.silverdragon.draarl.poc.hardware.HardwarePttResolver
import cn.silverdragon.draarl.poc.hardware.PttKeyConfig
import cn.silverdragon.draarl.poc.service.DraarlRadioService

class SettingsActivity : Activity() {
    private lateinit var prefs: PocPrefs
    private lateinit var settingsScroll: ScrollView
    private lateinit var tvHeader: TextView
    private lateinit var btnLearnPtt: Button
    private lateinit var btnVolDown: Button
    private lateinit var tvVolume: TextView
    private lateinit var btnVolUp: Button
    private lateinit var cbToggleMode: CheckBox
    private lateinit var cbVolDownPtt: CheckBox
    private lateinit var cbSpeakerphone: CheckBox
    private lateinit var cbRogerBeep: CheckBox
    private lateinit var cbTts: CheckBox
    private lateinit var cbAutoBoot: CheckBox
    private lateinit var btnSave: Button
    private lateinit var btnReconnect: Button
    private lateinit var btnRebind: Button
    private lateinit var btnShowLogs: Button

    private var learnedKeyCode = -1
    private var playbackVolume = 80
    private var radioService: DraarlRadioService? = null
    private var serviceBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            radioService = (service as? DraarlRadioService.LocalBinder)?.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            radioService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = PocPrefs(this)
        bindViews()
        applyAdaptiveSizing()
        populate(prefs.load())
        setupActions()
        // Ensure settings screen always opens cleanly at the top on small displays.
        settingsScroll.post { settingsScroll.scrollTo(0, 0) }
        serviceBound = bindService(
            Intent(this, DraarlRadioService::class.java),
            connection,
            Context.BIND_AUTO_CREATE
        )
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveSizing()
    }

    private fun bindViews() {
        settingsScroll = findViewById(R.id.settingsScroll)
        tvHeader = findViewById(R.id.tvSettingsHeader)
        btnLearnPtt = findViewById(R.id.btnLearnPtt)
        btnVolDown = findViewById(R.id.btnVolDown)
        tvVolume = findViewById(R.id.tvVolume)
        btnVolUp = findViewById(R.id.btnVolUp)
        cbToggleMode = findViewById(R.id.cbToggleMode)
        cbVolDownPtt = findViewById(R.id.cbVolDownPtt)
        cbSpeakerphone = findViewById(R.id.cbSpeakerphone)
        cbRogerBeep = findViewById(R.id.cbRogerBeep)
        cbTts = findViewById(R.id.cbTts)
        cbAutoBoot = findViewById(R.id.cbAutoBoot)
        btnSave = findViewById(R.id.btnSave)
        btnReconnect = findViewById(R.id.btnReconnect)
        btnRebind = findViewById(R.id.btnRebind)
        btnShowLogs = findViewById(R.id.btnShowLogs)
    }

    private fun applyAdaptiveSizing() {
        val dm = resources.displayMetrics
        val p = DisplayProfile.fromPixels(dm.widthPixels, dm.heightPixels, dm.density)
        tvHeader.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.statusTextPx)
        tvVolume.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        for (c in listOf(cbToggleMode, cbVolDownPtt, cbSpeakerphone, cbRogerBeep, cbTts, cbAutoBoot)) {
            c.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        }
        for (b in listOf(btnLearnPtt, btnVolDown, btnVolUp, btnSave, btnReconnect, btnRebind, btnShowLogs)) {
            b.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        }
    }

    private fun populate(cfg: DeviceConfig) {
        learnedKeyCode = cfg.pttKeyCode
        playbackVolume = cfg.playbackVolume.coerceIn(0, 100)
        updateLearnButtonText()
        updateVolumeText()
        cbToggleMode.isChecked = cfg.pttToggleMode
        cbVolDownPtt.isChecked = cfg.volumeDownAsPtt
        cbSpeakerphone.isChecked = cfg.speakerphoneOn
        cbRogerBeep.isChecked = cfg.rogerBeepEnabled
        cbTts.isChecked = cfg.ttsEnabled
        cbAutoBoot.isChecked = cfg.autoStartOnBoot
    }

    private fun updateLearnButtonText() {
        val label = if (learnedKeyCode > 0) "KeyCode=$learnedKeyCode" else "未学习"
        btnLearnPtt.text = "PTT 按键学习（$label）"
    }

    private fun updateVolumeText() {
        tvVolume.text = "音量 $playbackVolume%"
    }

    private fun setupActions() {
        btnLearnPtt.setOnClickListener { openPttLearnDialog() }
        btnVolDown.setOnClickListener {
            playbackVolume = (playbackVolume - 10).coerceAtLeast(0)
            updateVolumeText()
        }
        btnVolUp.setOnClickListener {
            playbackVolume = (playbackVolume + 10).coerceAtMost(100)
            updateVolumeText()
        }
        btnSave.setOnClickListener { saveAndExit() }
        btnReconnect.setOnClickListener {
            radioService?.reconnectNow()
            Toast.makeText(this, "正在重新连接...", Toast.LENGTH_SHORT).show()
            finish()
        }
        btnRebind.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("重新绑定设备")
                .setMessage("清除当前凭据并重新申请绑定码？")
                .setPositiveButton("确定") { _, _ ->
                    radioService?.requestNewBinding() ?: prefs.clearBinding()
                    Toast.makeText(this, "已触发重新绑定", Toast.LENGTH_SHORT).show()
                    finish()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        btnShowLogs.setOnClickListener {
            val cfg = prefs.load()
            val dm = resources.displayMetrics
            val profile = DisplayProfile.fromPixels(dm.widthPixels, dm.heightPixels, dm.density)
            val logs = radioService?.currentState()?.recentLogs.orEmpty()
            val header = "身份: ${cfg.displayIdentity()}\nMAC: ${cfg.macAddress}\n服务器: ${PocPrefs.DEFAULT_API_URL}\n屏幕: ${dm.widthPixels}x${dm.heightPixels} (${profile.tier})\n---"
            val body = if (logs.isEmpty()) "暂无日志" else logs.joinToString("\n")
            val tv = TextView(this).apply {
                text = "$header\n$body"
                setTextColor(0xFFF0F6FC.toInt())
                setPadding(16, 16, 16, 16)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            val scroll = ScrollView(this).apply { addView(tv) }
            AlertDialog.Builder(this)
                .setTitle("设备信息与日志")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show()
        }
    }

    private fun openPttLearnDialog() {
        var capturedKey = -1
        var capturedBroadcast = ""
        val statusView = TextView(this).apply {
            text = "请按下侧边 PTT 键...\n（支持 KeyCode 与内置厂商广播）"
            setPadding(24, 24, 24, 24)
            setTextColor(0xFFF0F6FC.toInt())
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("PTT 按键学习")
            .setView(statusView)
            .setPositiveButton("保存") { _, _ ->
                if (capturedKey > 0) {
                    learnedKeyCode = capturedKey
                    updateLearnButtonText()
                    Toast.makeText(this, "已记录 KeyCode=$capturedKey", Toast.LENGTH_SHORT).show()
                } else if (capturedBroadcast.isNotBlank()) {
                    Toast.makeText(this, "检测到内置广播: $capturedBroadcast", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("清除") { _, _ ->
                learnedKeyCode = -1
                updateLearnButtonText()
            }
            .setNegativeButton("取消", null)
            .create()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                capturedBroadcast = action
                statusView.text = "捕获到广播:\n$action\n\n（内置已默认支持）"
            }
        }
        val filter = IntentFilter()
        for (action in HardwarePttResolver.allBroadcastActions(PttKeyConfig())) {
            filter.addAction(action)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                return@setOnKeyListener false
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                capturedKey = keyCode
                statusView.text = "捕获到按键:\nKeyCode = $keyCode\nScanCode = ${event.scanCode}\n\n请点「保存」应用"
            }
            true
        }
        dialog.setOnDismissListener {
            runCatching { unregisterReceiver(receiver) }
        }
        dialog.show()
    }

    private fun saveAndExit() {
        val current = prefs.load()
        val updated = current.copy(
            pttKeyCode = learnedKeyCode,
            playbackVolume = playbackVolume,
            pttToggleMode = cbToggleMode.isChecked,
            volumeDownAsPtt = cbVolDownPtt.isChecked,
            speakerphoneOn = cbSpeakerphone.isChecked,
            rogerBeepEnabled = cbRogerBeep.isChecked,
            ttsEnabled = cbTts.isChecked,
            autoStartOnBoot = cbAutoBoot.isChecked
        )
        prefs.saveSettings(updated)
        radioService?.reloadSettings(pushToServer = true)
        Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
        finish()
    }
}
