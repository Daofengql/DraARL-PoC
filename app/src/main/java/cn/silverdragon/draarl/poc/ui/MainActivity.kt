package cn.silverdragon.draarl.poc.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import cn.silverdragon.draarl.poc.R
import cn.silverdragon.draarl.poc.config.PocPrefs
import cn.silverdragon.draarl.poc.hardware.HardwarePttResolver
import cn.silverdragon.draarl.poc.hardware.PttKeyConfig
import cn.silverdragon.draarl.poc.hardware.PttTrigger
import cn.silverdragon.draarl.poc.service.DraarlRadioService
import cn.silverdragon.draarl.poc.service.RadioPhase
import cn.silverdragon.draarl.poc.service.RadioUiState
import java.util.Locale

class MainActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: PocPrefs

    private lateinit var rootContainer: LinearLayout
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvRtt: TextView
    private lateinit var heroCard: FrameLayout
    private lateinit var panelRadio: LinearLayout
    private lateinit var tvIdentity: TextView
    private lateinit var tvChannel: TextView
    private lateinit var tvStateDetail: TextView
    private lateinit var levelMeter: LevelMeterView
    private lateinit var tvRsReport: TextView
    private lateinit var tvSubInfo: TextView
    private lateinit var panelBinding: LinearLayout
    private lateinit var qrBindView: QrCodeView
    private lateinit var panelBindText: LinearLayout
    private lateinit var tvBindHint: TextView
    private lateinit var tvBindCode: TextView
    private lateinit var tvBindMeta: TextView
    private lateinit var btnPtt: Button
    private lateinit var actionBar: LinearLayout
    private lateinit var btnChannels: Button
    private lateinit var btnMute: Button
    private lateinit var btnSettings: Button

    private var radioService: DraarlRadioService? = null
    private var serviceBound = false
    private var latestState = RadioUiState()
    private var lastCountdownRefresh = 0L
    private var currentTier = DisplayProfile.Tier.STANDARD
    private var currentLandscape = false

    private val stateListener: (RadioUiState) -> Unit = { state ->
        latestState = state
        renderState(state)
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            if (latestState.phase == RadioPhase.BINDING && latestState.bindingExpiresAtMs > 0L) {
                renderBindingCountdown(latestState)
            }
            uiHandler.postDelayed(this, 1_000L)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val local = (service as? DraarlRadioService.LocalBinder)?.getService() ?: return
            radioService = local
            local.addListener(stateListener)
            local.refreshForegroundPermission()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            radioService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        prefs = PocPrefs(this)
        bindViews()
        applyAdaptiveProfile()
        setupControls()
        requestNeededPermissions()
        startAndBindService()
    }

    override fun onStart() {
        super.onStart()
        uiHandler.post(countdownTick)
    }

    override fun onStop() {
        uiHandler.removeCallbacks(countdownTick)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        radioService?.reloadSettings()
    }

    override fun onDestroy() {
        radioService?.removeListener(stateListener)
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveProfile()
        renderState(latestState)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        radioService?.refreshForegroundPermission()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val cfg = radioService?.currentConfig() ?: prefs.load()
        val focusedId = currentFocus?.id ?: View.NO_ID
        val dpadIsPtt = focusedId == R.id.btnPtt || focusedId == View.NO_ID
        val keyCfg = PttKeyConfig(
            learnedKeyCode = cfg.pttKeyCode,
            customDownAction = cfg.pttDownAction,
            customUpAction = cfg.pttUpAction,
            volumeDownAsPtt = cfg.volumeDownAsPtt,
            allowDpadCenter = dpadIsPtt
        )
        val trigger = HardwarePttResolver.resolveKeyEvent(event.keyCode, event.action, event.repeatCount, keyCfg)
        if (trigger == PttTrigger.DOWN) {
            radioService?.onPttHardwareDown()
            return true
        }
        if (trigger == PttTrigger.UP) {
            radioService?.onPttHardwareUp()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        tvRtt = findViewById(R.id.tvRtt)
        heroCard = findViewById(R.id.heroCard)
        panelRadio = findViewById(R.id.panelRadio)
        tvIdentity = findViewById(R.id.tvIdentity)
        tvChannel = findViewById(R.id.tvChannel)
        tvStateDetail = findViewById(R.id.tvStateDetail)
        levelMeter = findViewById(R.id.levelMeter)
        tvRsReport = findViewById(R.id.tvRsReport)
        tvSubInfo = findViewById(R.id.tvSubInfo)
        panelBinding = findViewById(R.id.panelBinding)
        qrBindView = findViewById(R.id.qrBindView)
        panelBindText = findViewById(R.id.panelBindText)
        tvBindHint = findViewById(R.id.tvBindHint)
        tvBindCode = findViewById(R.id.tvBindCode)
        tvBindMeta = findViewById(R.id.tvBindMeta)
        btnPtt = findViewById(R.id.btnPtt)
        actionBar = findViewById(R.id.actionBar)
        btnChannels = findViewById(R.id.btnChannels)
        btnMute = findViewById(R.id.btnMute)
        btnSettings = findViewById(R.id.btnSettings)
    }

    private fun applyAdaptiveProfile() {
        val dm = resources.displayMetrics
        val p = DisplayProfile.fromPixels(dm.widthPixels, dm.heightPixels, dm.density)
        currentTier = p.tier
        currentLandscape = p.isLandscape

        rootContainer.setPadding(p.paddingPx, p.paddingPx, p.paddingPx, p.paddingPx)
        (heroCard.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = p.gapPx
            bottomMargin = p.gapPx
            heroCard.layoutParams = this
        }
        heroCard.setPadding(p.paddingPx, p.paddingPx, p.paddingPx, p.paddingPx)
        (btnPtt.layoutParams as LinearLayout.LayoutParams).apply {
            height = p.pttHeightPx
            btnPtt.layoutParams = this
        }
        (actionBar.layoutParams as LinearLayout.LayoutParams).apply {
            height = p.actionBarHeightPx
            topMargin = p.gapPx
            actionBar.layoutParams = this
        }
        (levelMeter.layoutParams as LinearLayout.LayoutParams).apply {
            height = p.meterHeightPx
            topMargin = p.gapPx
            bottomMargin = (p.gapPx * 0.6f).toInt().coerceAtLeast(2)
            levelMeter.layoutParams = this
        }
        (tvRsReport.layoutParams as LinearLayout.LayoutParams).apply {
            bottomMargin = (p.gapPx * 0.6f).toInt().coerceAtLeast(2)
            tvRsReport.layoutParams = this
        }
        val dotSize = (p.statusTextPx * 0.65f).toInt().coerceIn(6, 14)
        (statusDot.layoutParams as LinearLayout.LayoutParams).apply {
            width = dotSize
            height = dotSize
            marginEnd = p.gapPx
            statusDot.layoutParams = this
        }

        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.statusTextPx)
        tvRtt.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        tvIdentity.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.heroTitlePx)
        tvChannel.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        tvStateDetail.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.statusTextPx)
        tvRsReport.setTextSize(TypedValue.COMPLEX_UNIT_PX, (p.bodyTextPx * 1.02f).coerceAtLeast(10f))
        tvSubInfo.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        tvBindHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, (p.bodyTextPx * 0.92f).coerceAtLeast(10f))
        val sideBySide = p.isLandscape || p.tier == DisplayProfile.Tier.COMPACT
        tvBindCode.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (sideBySide) (p.statusTextPx * 1.32f).coerceIn(17f, 24f) else (p.codeTextPx * 0.85f).coerceAtLeast(18f))
        tvBindMeta.setTextSize(TypedValue.COMPLEX_UNIT_PX, (p.bodyTextPx * 0.85f).coerceAtLeast(9f))
        btnPtt.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.buttonTextPx)
        btnChannels.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        btnMute.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        btnSettings.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)

        // Adaptive QR + binding code layout:
        // - MICRO (<=160px): hide QR, show 6-digit code only
        // - COMPACT (240x320) & Landscape: QR left, hint/code/countdown right (zero clipping!)
        // - Large portrait phones: QR stacked above code
        val hideQr = p.tier == DisplayProfile.Tier.MICRO || minOf(dm.widthPixels, dm.heightPixels) <= 160
        if (hideQr) {
            qrBindView.visibility = View.GONE
            panelBinding.orientation = LinearLayout.VERTICAL
            (panelBindText.layoutParams as LinearLayout.LayoutParams).apply {
                width = LinearLayout.LayoutParams.MATCH_PARENT
                weight = 0f
                marginStart = 0
                panelBindText.layoutParams = this
            }
            tvBindHint.text = "平台输入绑定码"
            tvBindMeta.maxLines = 2
        } else {
            qrBindView.visibility = View.VISIBLE
            val qrSize = if (sideBySide) {
                (minOf(dm.widthPixels, dm.heightPixels) * 0.38f).toInt().coerceIn(84, 150)
            } else {
                (minOf(dm.widthPixels, dm.heightPixels) * 0.42f).toInt().coerceIn(120, 220)
            }
            panelBinding.orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            (qrBindView.layoutParams as LinearLayout.LayoutParams).apply {
                width = qrSize
                height = qrSize
                bottomMargin = if (sideBySide) 0 else p.gapPx
                marginEnd = if (sideBySide) p.gapPx else 0
                qrBindView.layoutParams = this
            }
            (panelBindText.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (sideBySide) 0 else LinearLayout.LayoutParams.MATCH_PARENT
                weight = if (sideBySide) 1f else 0f
                panelBindText.layoutParams = this
            }
            tvBindHint.text = if (sideBySide) "扫码或输入" else "扫码或输入绑定码"
            tvBindMeta.maxLines = if (sideBySide) 2 else 1
        }

        // Micro screens collapse sub-metadata line if landscape height is tiny.
        tvSubInfo.maxLines = if (p.tier == DisplayProfile.Tier.MICRO || p.isLandscape) 1 else 2
        btnPtt.requestFocus()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        btnPtt.setOnTouchListener { view, event ->
            val toggleMode = radioService?.currentConfig()?.pttToggleMode ?: prefs.load().pttToggleMode
            if (toggleMode) {
                if (event.action == MotionEvent.ACTION_UP) {
                    view.performClick()
                }
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    radioService?.startTransmit()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    radioService?.stopTransmit()
                    true
                }
                else -> false
            }
        }
        btnPtt.setOnClickListener {
            val toggleMode = radioService?.currentConfig()?.pttToggleMode ?: prefs.load().pttToggleMode
            if (toggleMode) {
                radioService?.onPttHardwareDown()
            }
        }
        btnChannels.setOnClickListener {
            startActivity(Intent(this, ChannelsActivity::class.java))
        }
        tvChannel.setOnClickListener {
            startActivity(Intent(this, ChannelsActivity::class.java))
        }
        btnMute.setOnClickListener {
            radioService?.toggleMute()
        }
        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun renderState(state: RadioUiState) {
        tvStatus.text = state.statusText
        tvRtt.text = if (state.rttMs >= 0 && state.phase == RadioPhase.ONLINE) "${state.rttMs}ms" else "--ms"

        val dotColor = when {
            state.isTransmitting -> 0xFFEF4444.toInt()
            state.rxSpeaker.isNotEmpty() -> 0xFF22C55E.toInt()
            state.phase == RadioPhase.ONLINE -> 0xFF22C55E.toInt()
            state.phase == RadioPhase.ERROR -> 0xFFEF4444.toInt()
            else -> 0xFFF59E0B.toInt()
        }
        statusDot.setBackgroundColor(dotColor)

        val showBinding = state.phase == RadioPhase.BINDING
        panelBinding.visibility = if (showBinding) View.VISIBLE else View.GONE
        panelRadio.visibility = if (showBinding) View.GONE else View.VISIBLE

        if (showBinding) {
            val rawCode = state.bindingCode.trim()
            tvBindCode.text = if (rawCode.isNotBlank()) state.formattedBindingCode() else "--- ---"
            qrBindView.setContent(if (rawCode.length == 6) "draarl://bind?code=$rawCode" else "")
            renderBindingCountdown(state)
        } else {
            qrBindView.setContent("")
            tvIdentity.text = state.displayIdentity()
            tvChannel.text = state.displayChannel()
            val compactRs = currentTier == DisplayProfile.Tier.MICRO || currentLandscape
            when {
                state.isTransmitting -> {
                    val mm = state.txElapsedSec / 60
                    val ss = state.txElapsedSec % 60
                    tvStateDetail.text = String.format(Locale.US, "发射中 %02d:%02d", mm, ss)
                    tvStateDetail.setTextColor(0xFFEF4444.toInt())
                    levelMeter.setLevel(state.audioLevel, 0xFFEF4444.toInt())
                    tvRsReport.visibility = View.GONE
                }
                state.rxSpeaker.isNotEmpty() -> {
                    tvStateDetail.text = "接收: ${state.rxSpeaker}"
                    tvStateDetail.setTextColor(0xFF22C55E.toInt())
                    val liveStrength = if (state.hasLiveRs()) {
                        state.rxStrength
                    } else {
                        (state.audioLevel * 9f).toInt().coerceIn(0, 9)
                    }
                    levelMeter.setSignalStrength(liveStrength, active = true)
                    tvRsReport.visibility = View.VISIBLE
                    if (state.hasLiveRs()) {
                        tvRsReport.text = if (compactRs) {
                            "RS ${state.liveRsCode()}"
                        } else {
                            "RS ${state.liveRsCode()} · SNR ${state.rxSnrDb}dB"
                        }
                        tvRsReport.setTextColor(
                            when {
                                state.rxReadability >= 4 -> 0xFF22C55E.toInt()
                                state.rxReadability == 3 -> 0xFFF59E0B.toInt()
                                else -> 0xFFEF4444.toInt()
                            }
                        )
                        tvRsReport.typeface = Typeface.DEFAULT_BOLD
                    } else {
                        tvRsReport.text = "RS --"
                        tvRsReport.setTextColor(0xFF8B949E.toInt())
                        tvRsReport.typeface = Typeface.DEFAULT
                    }
                }
                state.phase == RadioPhase.ONLINE -> {
                    tvStateDetail.text = if (state.muted) "静音监听" else "待机监听"
                    tvStateDetail.setTextColor(if (state.muted) 0xFFF59E0B.toInt() else 0xFF22C55E.toInt())
                    levelMeter.setSignalStrength(0, active = false)
                    if (state.hasLastRs()) {
                        tvRsReport.visibility = View.VISIBLE
                        tvRsReport.text = if (compactRs || state.lastRxSpeaker.isBlank()) {
                            "上次 RS ${state.lastRsCode()}"
                        } else {
                            "上次 ${state.lastRxSpeaker} · RS ${state.lastRsCode()}"
                        }
                        tvRsReport.setTextColor(0xFF8B949E.toInt())
                        tvRsReport.typeface = Typeface.DEFAULT
                    } else {
                        tvRsReport.visibility = View.GONE
                    }
                }
                else -> {
                    tvStateDetail.text = state.errorMessage.ifBlank { state.statusText }
                    tvStateDetail.setTextColor(0xFFF59E0B.toInt())
                    levelMeter.setSignalStrength(0, active = false)
                    tvRsReport.visibility = View.GONE
                }
            }
            tvSubInfo.text = when {
                state.lastTextMessage.isNotBlank() -> state.lastTextMessage
                state.serverLabel.isNotBlank() -> state.serverLabel
                else -> state.macAddress
            }
        }

        btnPtt.text = if (state.isTransmitting) getString(R.string.btn_ptt_tx) else getString(R.string.btn_ptt_idle)
        btnMute.text = if (state.muted) getString(R.string.btn_unmute) else getString(R.string.btn_mute)
    }

    private fun renderBindingCountdown(state: RadioUiState) {
        val remainSec = ((state.bindingExpiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        if (state.bindingCode.isNotBlank() && state.bindingExpiresAtMs > 0L) {
            val sideBySide = panelBinding.orientation == LinearLayout.HORIZONTAL
            tvBindMeta.text = if (sideBySide) "剩余 ${remainSec}s\n${state.macAddress}" else "剩余 ${remainSec}s · ${state.macAddress}"
        } else if (state.errorMessage.isNotBlank()) {
            tvBindMeta.text = state.errorMessage
        } else {
            tvBindMeta.text = state.macAddress
        }
        lastCountdownRefresh = remainSec
    }

    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val missing = ArrayList<String>(2)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1001)
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, DraarlRadioService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        serviceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }
}
