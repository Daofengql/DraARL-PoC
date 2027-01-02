package cn.silverdragon.draarl.poc.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import cn.silverdragon.draarl.poc.R
import cn.silverdragon.draarl.poc.audio.OpusAudioEngine
import cn.silverdragon.draarl.poc.audio.ToneHelper
import cn.silverdragon.draarl.poc.audio.VoiceAnnouncer
import cn.silverdragon.draarl.poc.config.DeviceConfig
import cn.silverdragon.draarl.poc.config.PocPrefs
import cn.silverdragon.draarl.poc.hardware.HardwarePttResolver
import cn.silverdragon.draarl.poc.hardware.PttKeyConfig
import cn.silverdragon.draarl.poc.hardware.PttTrigger
import cn.silverdragon.draarl.poc.net.AccessPointResult
import cn.silverdragon.draarl.poc.net.ConfirmBindResult
import cn.silverdragon.draarl.poc.net.DeviceSelfGroup
import cn.silverdragon.draarl.poc.net.DeviceSelfGroupsPage
import cn.silverdragon.draarl.poc.net.DeviceSelfMember
import cn.silverdragon.draarl.poc.net.DraarlDeviceApi
import cn.silverdragon.draarl.poc.net.PreCheckResult
import cn.silverdragon.draarl.poc.net.RequestCodeResult
import cn.silverdragon.draarl.poc.net.SelfApiResult
import cn.silverdragon.draarl.poc.protocol.ConfigPacket
import cn.silverdragon.draarl.poc.protocol.DraarlPacket
import cn.silverdragon.draarl.poc.protocol.DraarlProtocol
import cn.silverdragon.draarl.poc.protocol.NetRadioTlvConfig
import cn.silverdragon.draarl.poc.ui.MainActivity
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DraarlRadioService : Service() {
    inner class LocalBinder : Binder() {
        fun getService(): DraarlRadioService = this@DraarlRadioService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(RadioUiState) -> Unit>()
    private val logLock = Any()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val txExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "draarl-poc-udp-tx").apply { isDaemon = true }
    }
    private val apiExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "draarl-poc-self-api").apply { isDaemon = true }
    }
    private val selfTokenLock = Any()
    private val workerGen = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var prefs: PocPrefs
    private lateinit var audioEngine: OpusAudioEngine
    private lateinit var toneHelper: ToneHelper
    private lateinit var announcer: VoiceAnnouncer
    private var wakeLock: PowerManager.WakeLock? = null
    private var pttReceiverRegistered = false

    @Volatile private var config: DeviceConfig = DeviceConfig()
    @Volatile private var uiState: RadioUiState = RadioUiState()
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var remoteAddress: InetAddress? = null
    @Volatile private var remotePort: Int = PocPrefs.DEFAULT_UDP_PORT
    @Volatile private var lastHeartbeatSentMs: Long = 0L
    @Volatile private var lastReplyAtMs: Long = 0L
    @Volatile private var txStartedAtMs: Long = 0L
    @Volatile private var rxClearToken: Runnable? = null
    @Volatile private var txTickRunnable: Runnable? = null
    @Volatile private var lastAnnouncedPhase: RadioPhase = RadioPhase.STOPPED
    @Volatile private var workerThread: Thread? = null
    @Volatile private var rxThread: Thread? = null
    @Volatile private var selfToken: String = ""
    @Volatile private var selfTokenExpiresAtMs: Long = 0L
    @Volatile private var selfApiUnsupported: Boolean = false
    @Volatile private var cachedChannelsPage: cn.silverdragon.draarl.poc.net.DeviceSelfGroupsPage? = null

    private val pttBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val stateExtra = when {
                intent.hasExtra("state") -> intent.getBooleanExtra("state", false)
                intent.hasExtra("pressed") -> intent.getBooleanExtra("pressed", false)
                else -> null
            }
            val trigger = HardwarePttResolver.resolveBroadcast(action, stateExtra, pttKeyConfig())
            when (trigger) {
                PttTrigger.DOWN -> onPttHardwareDown()
                PttTrigger.UP -> onPttHardwareUp()
                PttTrigger.NONE -> Unit
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PocPrefs(this)
        config = prefs.load()
        cachedChannelsPage = if (config.hasBinding) prefs.loadCachedChannels() else null
        toneHelper = ToneHelper()
        announcer = VoiceAnnouncer(this)
        audioEngine = OpusAudioEngine(
            context = this,
            onLevel = { level -> updateState { it.copy(audioLevel = level) } },
            onRxRs = { report ->
                updateState { state ->
                    if (!state.isTransmitting && state.rxSpeaker.isNotEmpty()) {
                        state.copy(
                            rxReadability = report.readability,
                            rxStrength = report.strength,
                            rxSnrDb = report.snrDb
                        )
                    } else {
                        state
                    }
                }
            }
        )
        audioEngine.setSpeakerphoneOn(config.speakerphoneOn)
        audioEngine.setVolumePercent(config.playbackVolume)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "draarl:poc").apply {
            setReferenceCounted(false)
        }
        createNotificationChannel()
        val cachedPage = cachedChannelsPage
        val cachedCurrent = cachedPage?.items?.firstOrNull { it.id == cachedPage.currentGroupId }
        updateState {
            it.copy(
                macAddress = config.macAddress,
                callsign = config.callsign,
                username = config.username,
                ssid = config.ssid,
                currentGroupId = cachedPage?.currentGroupId ?: it.currentGroupId,
                currentGroupName = cachedCurrent?.name ?: it.currentGroupName,
                onlineMemberCount = cachedCurrent?.onlineCount ?: it.onlineMemberCount,
                disableSelfSwitch = cachedPage?.disableSelfSwitch ?: it.disableSelfSwitch
            )
        }
        registerPttReceiver()
        promoteForegroundIfAllowed()
        appendLog("服务已创建 MAC=${config.macAddress}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRadioSession()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_SETTINGS -> {
                reloadSettings()
            }
            else -> {
                promoteForegroundIfAllowed()
                if (running.compareAndSet(false, true)) {
                    startWorkerLoop()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopRadioSession()
        unregisterPttReceiver()
        audioEngine.release()
        toneHelper.release()
        announcer.release()
        txExecutor.shutdownNow()
        apiExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    fun addListener(listener: (RadioUiState) -> Unit) {
        listeners.add(listener)
        mainHandler.post { listener(uiState) }
    }

    fun removeListener(listener: (RadioUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun currentState(): RadioUiState = uiState

    fun currentConfig(): DeviceConfig = config

    fun refreshForegroundPermission() {
        promoteForegroundIfAllowed()
    }

    fun reloadSettings(pushToServer: Boolean = false) {
        config = prefs.load()
        audioEngine.setSpeakerphoneOn(config.speakerphoneOn)
        audioEngine.setVolumePercent(config.playbackVolume)
        reregisterPttReceiver()
        appendLog("配置已刷新")
        if (pushToServer && uiState.phase == RadioPhase.ONLINE) {
            reportLocalConfigToServer()
        }
    }

    fun reportLocalConfigToServer() {
        if (uiState.phase != RadioPhase.ONLINE || !config.hasBinding) return
        val cfg = config
        val payload = DraarlProtocol.encodeConfigSet(currentNetRadioTlvConfig(cfg))
        val pkt = DraarlProtocol.configPacket(
            data = payload,
            username = cfg.username,
            ssid = cfg.ssid,
            dmrId = cfg.dmrId,
            callsign = cfg.callsign
        )
        sendUdpBytes(pkt)
        appendLog("已上报本地配置")
    }

    private fun currentNetRadioTlvConfig(cfg: DeviceConfig): NetRadioTlvConfig = NetRadioTlvConfig(
        dacVolume = cfg.playbackVolume,
        pttToggleMode = cfg.pttToggleMode,
        volDownAsPtt = cfg.volumeDownAsPtt,
        speakerphone = cfg.speakerphoneOn,
        rogerBeep = cfg.rogerBeepEnabled,
        ttsEnabled = cfg.ttsEnabled,
        totSeconds = cfg.totSeconds
    )

    fun getCachedChannels(): DeviceSelfGroupsPage? = cachedChannelsPage

    fun loadChannels(onResult: (Result<DeviceSelfGroupsPage>) -> Unit) {
        runWithSelfToken(
            call = { token -> DraarlDeviceApi.fetchSelfGroups(config.apiBaseUrl, token) },
            onSuccess = { page ->
                cachedChannelsPage = page
                prefs.saveCachedChannels(page)
                val currentGroup = page.items.firstOrNull { it.id == page.currentGroupId }
                updateState {
                    it.copy(
                        currentGroupId = page.currentGroupId,
                        currentGroupName = currentGroup?.name ?: it.currentGroupName,
                        onlineMemberCount = currentGroup?.onlineCount ?: it.onlineMemberCount,
                        disableSelfSwitch = page.disableSelfSwitch
                    )
                }
                mainHandler.post { onResult(Result.success(page)) }
            },
            onFailure = { msg ->
                mainHandler.post { onResult(Result.failure(IllegalStateException(msg))) }
            }
        )
    }

    fun switchChannel(groupId: Int, groupName: String, onResult: (Result<String>) -> Unit) {
        runWithSelfToken(
            call = { token -> DraarlDeviceApi.switchSelfGroup(config.apiBaseUrl, token, groupId) },
            onSuccess = { (newId, serverName) ->
                val label = serverName.ifBlank { groupName }
                cachedChannelsPage?.let { prev ->
                    val updatedItems = prev.items.map { item -> item.copy(isCurrent = item.id == newId) }
                    val updatedPage = prev.copy(currentGroupId = newId, items = updatedItems)
                    cachedChannelsPage = updatedPage
                    prefs.saveCachedChannels(updatedPage)
                }
                audioEngine.resetRxRs()
                updateState {
                    it.copy(
                        currentGroupId = newId,
                        currentGroupName = label,
                        rxSpeaker = "",
                        audioLevel = 0f,
                        rxReadability = 0,
                        rxStrength = 0,
                        rxSnrDb = -1,
                        lastRxSpeaker = "",
                        lastRxReadability = 0,
                        lastRxStrength = 0,
                        lastRxSnrDb = -1
                    )
                }
                appendLog("已切换到频道 #$newId $label")
                if (label.isNotBlank()) speakIfEnabled("已切换到 $label")
                mainHandler.post { onResult(Result.success(label)) }
            },
            onFailure = { msg ->
                mainHandler.post { onResult(Result.failure(IllegalStateException(msg))) }
            }
        )
    }

    fun loadChannelMembers(onResult: (Result<List<DeviceSelfMember>>) -> Unit) {
        runWithSelfToken(
            call = { token -> DraarlDeviceApi.fetchSelfGroupMembers(config.apiBaseUrl, token) },
            onSuccess = { members ->
                updateState { it.copy(onlineMemberCount = members.size) }
                mainHandler.post { onResult(Result.success(members)) }
            },
            onFailure = { msg ->
                mainHandler.post { onResult(Result.failure(IllegalStateException(msg))) }
            }
        )
    }

    private fun refreshSelfStatusAsync() {
        if (selfApiUnsupported || !config.hasBinding) return
        runWithSelfToken(
            call = { token -> DraarlDeviceApi.fetchSelfStatus(config.apiBaseUrl, token) },
            onSuccess = { status ->
                updateState {
                    it.copy(
                        currentGroupId = status.groupId,
                        currentGroupName = status.groupName,
                        disableSelfSwitch = status.disableSelfSwitch
                    )
                }
            },
            onFailure = { /* Silently ignore transient status poll failures. */ }
        )
    }

    private fun <T> runWithSelfToken(
        call: (String) -> SelfApiResult<T>,
        onSuccess: (T) -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (apiExecutor.isShutdown) return
        apiExecutor.execute {
            if (!config.hasBinding) {
                onFailure("设备尚未绑定")
                return@execute
            }
            var token = obtainSelfToken(forceRefresh = false)
            if (token == null) {
                onFailure(if (selfApiUnsupported) "当前服务端暂不支持频道管理" else "获取设备凭证失败")
                return@execute
            }
            when (val first = call(token)) {
                is SelfApiResult.Ok -> onSuccess(first.value)
                SelfApiResult.Unsupported -> {
                    selfApiUnsupported = true
                    onFailure("当前服务端暂不支持频道管理")
                }
                SelfApiResult.Unauthorized -> {
                    token = obtainSelfToken(forceRefresh = true)
                    if (token == null) {
                        onFailure("设备凭证刷新失败")
                        return@execute
                    }
                    when (val retry = call(token)) {
                        is SelfApiResult.Ok -> onSuccess(retry.value)
                        SelfApiResult.Unsupported -> {
                            selfApiUnsupported = true
                            onFailure("当前服务端暂不支持频道管理")
                        }
                        SelfApiResult.Unauthorized -> onFailure("设备凭证已失效")
                        is SelfApiResult.Error -> onFailure(retry.message)
                    }
                }
                is SelfApiResult.Error -> onFailure(first.message)
            }
        }
    }

    private fun obtainSelfToken(forceRefresh: Boolean): String? = synchronized(selfTokenLock) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && selfToken.isNotBlank() && now < selfTokenExpiresAtMs - 60_000L) {
            return selfToken
        }
        val cfg = config
        when (val res = DraarlDeviceApi.fetchSelfToken(cfg.apiBaseUrl, cfg.username, cfg.devicePassword, cfg.ssid, cfg.macAddress)) {
            is SelfApiResult.Ok -> {
                selfApiUnsupported = false
                selfToken = res.value.accessToken
                selfTokenExpiresAtMs = now + res.value.expiresInSec * 1000L
                updateState {
                    if (it.currentGroupId == 0 && res.value.groupId > 0) {
                        it.copy(currentGroupId = res.value.groupId)
                    } else {
                        it
                    }
                }
                selfToken
            }
            SelfApiResult.Unsupported -> {
                selfApiUnsupported = true
                null
            }
            else -> null
        }
    }

    fun reconnectNow() {
        stopTransmit()
        closeSocket()
        audioEngine.resetRxRs()
        updateState {
            it.copy(
                rxSpeaker = "",
                audioLevel = 0f,
                rxReadability = 0,
                rxStrength = 0,
                rxSnrDb = -1,
                lastRxSpeaker = "",
                lastRxReadability = 0,
                lastRxStrength = 0,
                lastRxSnrDb = -1
            )
        }
        appendLog("手动重连")
        restartWorkerLoop()
    }

    fun requestNewBinding() {
        stopTransmit()
        closeSocket()
        audioEngine.resetRxRs()
        prefs.clearBinding()
        cachedChannelsPage = null
        config = prefs.load()
        selfToken = ""
        selfTokenExpiresAtMs = 0L
        selfApiUnsupported = false
        updateState {
            it.copy(
                callsign = "",
                username = "",
                ssid = 0,
                bindingCode = "",
                bindingExpiresAtMs = 0L,
                serverLabel = "",
                rttMs = -1,
                rxSpeaker = "",
                audioLevel = 0f,
                rxReadability = 0,
                rxStrength = 0,
                rxSnrDb = -1,
                lastRxSpeaker = "",
                lastRxReadability = 0,
                lastRxStrength = 0,
                lastRxSnrDb = -1,
                currentGroupId = 0,
                currentGroupName = "",
                onlineMemberCount = 0,
                disableSelfSwitch = false,
                errorMessage = ""
            )
        }
        appendLog("已清除绑定凭据，重新申请动态码")
        restartWorkerLoop()
    }

    fun toggleMute(): Boolean {
        val next = !uiState.muted
        audioEngine.setMuted(next)
        updateState { it.copy(muted = next) }
        appendLog(if (next) "已静音" else "已取消静音")
        return next
    }

    fun onPttHardwareDown() {
        if (config.pttToggleMode) {
            if (uiState.isTransmitting) stopTransmit() else startTransmit()
        } else {
            startTransmit()
        }
    }

    fun onPttHardwareUp() {
        if (!config.pttToggleMode) {
            stopTransmit()
        }
    }

    fun startTransmit() {
        if (uiState.isTransmitting) return
        if (uiState.phase != RadioPhase.ONLINE) {
            appendLog("未在线，无法发射")
            toneHelper.playAlert()
            return
        }
        if (!hasRecordAudioPermission()) {
            updateState { it.copy(errorMessage = "缺少录音权限") }
            appendLog("缺少 RECORD_AUDIO 权限")
            toneHelper.playAlert()
            return
        }
        val socket = udpSocket
        val addr = remoteAddress
        if (socket == null || addr == null || !config.hasBinding) {
            toneHelper.playAlert()
            return
        }
        if (uiState.rxSpeaker.isNotEmpty()) {
            rxClearToken?.let { mainHandler.removeCallbacks(it) }
            rxClearToken = null
            finalizeCurrentRxTurn(clearRxSpeaker = false)
        }
        val ok = audioEngine.startCapture(
            onPacket = { merged -> sendVoicePacket(merged) },
            onError = { err ->
                mainHandler.post {
                    appendLog("录音异常: $err")
                    stopTransmit()
                }
            }
        )
        if (!ok) {
            toneHelper.playAlert()
            return
        }
        txStartedAtMs = SystemClock.elapsedRealtime()
        if (config.rogerBeepEnabled) toneHelper.playPttDown()
        updateState {
            it.copy(
                isTransmitting = true,
                txElapsedSec = 0,
                rxSpeaker = "",
                rxReadability = 0,
                rxStrength = 0,
                rxSnrDb = -1,
                statusText = "发射中",
                errorMessage = ""
            )
        }
        scheduleTxTimer()
        updateNotification("发射中 · ${config.displayIdentity()}")
    }

    fun stopTransmit() {
        if (!uiState.isTransmitting) return
        audioEngine.stopCapture()
        cancelTxTimer()
        if (config.rogerBeepEnabled) toneHelper.playPttUp()
        updateState {
            it.copy(
                isTransmitting = false,
                txElapsedSec = 0,
                audioLevel = 0f,
                statusText = if (it.phase == RadioPhase.ONLINE) "待机监听" else it.statusText
            )
        }
        if (uiState.phase == RadioPhase.ONLINE) {
            updateNotification("在线监听 · ${config.displayIdentity()}")
        }
    }

    private fun pttKeyConfig(): PttKeyConfig = PttKeyConfig(
        learnedKeyCode = config.pttKeyCode,
        customDownAction = config.pttDownAction,
        customUpAction = config.pttUpAction,
        volumeDownAsPtt = config.volumeDownAsPtt
    )

    private fun sendVoicePacket(mergedOpus: ByteArray) {
        val cfg = config
        val pkt = runCatching {
            DraarlProtocol.voice(
                mergedOpusFrames = mergedOpus,
                username = cfg.username,
                ssid = cfg.ssid,
                dmrId = cfg.dmrId,
                callsign = cfg.callsign
            )
        }.getOrNull() ?: return
        sendUdpBytes(pkt)
    }

    private fun sendHeartbeat(includePassword: Boolean) {
        val cfg = config
        val pkt = DraarlProtocol.heartbeat(
            username = cfg.username,
            devicePassword = if (includePassword) cfg.devicePassword else "",
            ssid = cfg.ssid,
            mac = cfg.macAddress,
            dmrId = cfg.dmrId,
            callsign = cfg.callsign
        )
        lastHeartbeatSentMs = SystemClock.elapsedRealtime()
        sendUdpBytes(pkt)
    }

    private fun sendUdpBytes(bytes: ByteArray) {
        val socket = udpSocket ?: return
        val addr = remoteAddress ?: return
        val port = remotePort
        if (txExecutor.isShutdown) return
        txExecutor.execute {
            runCatching {
                socket.send(DatagramPacket(bytes, bytes.size, addr, port))
            }
        }
    }

    private fun restartWorkerLoop() {
        running.set(true)
        startWorkerLoop()
    }

    private fun startWorkerLoop() {
        val gen = workerGen.incrementAndGet()
        workerThread?.interrupt()
        acquireWakeLock()
        workerThread = Thread({ runSessionLoop(gen) }, "draarl-poc-session").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopRadioSession() {
        running.set(false)
        workerGen.incrementAndGet()
        stopTransmit()
        workerThread?.interrupt()
        workerThread = null
        closeSocket()
        updateState { it.copy(phase = RadioPhase.STOPPED, statusText = "已停止", isTransmitting = false, rxSpeaker = "") }
        releaseWakeLock()
    }

    private fun runSessionLoop(gen: Int) {
        while (running.get() && workerGen.get() == gen && !Thread.currentThread().isInterrupted) {
            config = prefs.load()
            if (!config.hasBinding) {
                if (!performBindingFlow(gen)) {
                    sleepQuietly(2_000L)
                }
                continue
            }

            setPhase(RadioPhase.PRE_CHECK, "正在核验设备...")
            when (val check = DraarlDeviceApi.preCheck(config.apiBaseUrl, config.macAddress, config.username, config.devicePassword)) {
                is PreCheckResult.Authenticated -> {
                    if (check.callsign.isNotBlank() && check.callsign != config.callsign) {
                        prefs.updateCallsign(check.callsign)
                        config = prefs.load()
                    }
                    updateState {
                        it.copy(
                            callsign = config.callsign,
                            username = config.username,
                            ssid = config.ssid,
                            errorMessage = ""
                        )
                    }
                    appendLog("预检通过: ${config.displayIdentity()}")
                }
                is PreCheckResult.NeedBind -> {
                    appendLog("服务端要求重新绑定: ${check.message}")
                    prefs.clearBinding()
                    cachedChannelsPage = null
                    config = prefs.load()
                    continue
                }
                is PreCheckResult.Retry -> {
                    setPhase(RadioPhase.PRE_CHECK, "等待重连 (${check.reason})", error = check.reason)
                    sleepQuietly(check.retryAfterSec.coerceIn(2, 30) * 1000L)
                    continue
                }
            }

            if (!isGenActive(gen)) return

            val endpoint = resolveEndpoint(gen) ?: run {
                sleepQuietly(4_000L)
                continue
            }
            if (!isGenActive(gen)) return

            runUdpSession(gen, endpoint.first, endpoint.second, endpoint.third)
            if (isGenActive(gen)) {
                sleepQuietly(2_000L)
            }
        }
    }

    private fun performBindingFlow(gen: Int): Boolean {
        setPhase(RadioPhase.BINDING, "正在申请动态绑定码...")
        var codeExpiresAt = 0L
        var nextRequestAt = 0L
        var nextPollAt = 0L
        var accepted = false

        while (isGenActive(gen)) {
            val now = SystemClock.elapsedRealtime()
            if (!accepted && now >= codeExpiresAt && now >= nextRequestAt) {
                when (val req = DraarlDeviceApi.requestCode(config.apiBaseUrl, config.macAddress)) {
                    is RequestCodeResult.Code -> {
                        val wallExpiry = System.currentTimeMillis() + req.expiresInSec * 1000L
                        codeExpiresAt = now + req.expiresInSec * 1000L
                        nextRequestAt = codeExpiresAt
                        nextPollAt = now + req.pollAfterSec * 1000L
                        updateState {
                            it.copy(
                                phase = RadioPhase.BINDING,
                                statusText = "请在平台输入动态码",
                                bindingCode = req.dynamicCode,
                                bindingExpiresAtMs = wallExpiry,
                                errorMessage = ""
                            )
                        }
                        appendLog("动态码已生成: ${req.dynamicCode} (${req.expiresInSec}s)")
                        speakIfEnabled("请绑定设备，动态码 ${req.dynamicCode.toCharArray().joinToString(" ")}")
                        updateNotification("待绑定动态码: ${req.dynamicCode}")
                    }
                    is RequestCodeResult.AlreadyBound -> {
                        accepted = true
                        nextPollAt = now + req.pollAfterSec * 1000L
                        updateState { it.copy(phase = RadioPhase.BINDING, statusText = "等待平台完成配置...", bindingCode = "") }
                    }
                    is RequestCodeResult.Retry -> {
                        nextRequestAt = now + req.retryAfterSec.coerceIn(3, 30) * 1000L
                        updateState { it.copy(phase = RadioPhase.BINDING, statusText = "申请动态码重试中", errorMessage = req.reason) }
                        sleepQuietly(1_000L)
                        continue
                    }
                }
            }

            if (SystemClock.elapsedRealtime() >= nextPollAt) {
                when (val confirm = DraarlDeviceApi.confirmBind(config.apiBaseUrl, config.macAddress)) {
                    is ConfirmBindResult.Ready -> {
                        prefs.saveBinding(confirm.username, confirm.devicePassword, confirm.ssid, confirm.dmrId)
                        config = prefs.load()
                        updateState {
                            it.copy(
                                username = confirm.username,
                                ssid = confirm.ssid,
                                bindingCode = "",
                                bindingExpiresAtMs = 0L,
                                errorMessage = ""
                            )
                        }
                        appendLog("绑定成功: ${confirm.username}-${confirm.ssid}")
                        speakIfEnabled("设备绑定成功")
                        return true
                    }
                    is ConfirmBindResult.Waiting -> {
                        accepted = confirm.bound
                        if (accepted) {
                            updateState { it.copy(statusText = "等待平台分配 SSID...", bindingCode = "") }
                        }
                        nextPollAt = SystemClock.elapsedRealtime() + confirm.pollAfterSec * 1000L
                    }
                    ConfirmBindResult.Expired -> {
                        accepted = false
                        codeExpiresAt = 0L
                        nextRequestAt = 0L
                        updateState { it.copy(bindingCode = "", bindingExpiresAtMs = 0L) }
                    }
                    is ConfirmBindResult.Retry -> {
                        nextPollAt = SystemClock.elapsedRealtime() + confirm.retryAfterSec.coerceIn(3, 30) * 1000L
                        updateState { it.copy(errorMessage = confirm.reason) }
                    }
                }
            }
            sleepQuietly(500L)
        }
        return false
    }

    private fun resolveEndpoint(gen: Int): Triple<String, Int, String>? {
        if (config.directUdpHost.isNotBlank()) {
            val label = "${config.directUdpHost}:${config.directUdpPort}"
            appendLog("使用直连 UDP: $label")
            return Triple(config.directUdpHost, config.directUdpPort, label)
        }
        setPhase(RadioPhase.DISCOVERING, "正在获取接入点...")
        return when (val res = DraarlDeviceApi.discoverAccessPoints(config.apiBaseUrl, config.username, config.devicePassword)) {
            is AccessPointResult.Found -> {
                if (!isGenActive(gen)) return null
                val best = res.items.first()
                appendLog("选定接入点: ${best.displayName} (${best.udpHost}:${best.udpPort})")
                Triple(best.udpHost, best.udpPort, "${best.displayName}")
            }
            is AccessPointResult.Retry -> {
                setPhase(RadioPhase.DISCOVERING, "接入点发现失败", error = res.reason)
                appendLog("接入点发现失败: ${res.reason}")
                null
            }
        }
    }

    private fun runUdpSession(gen: Int, host: String, port: Int, label: String) {
        setPhase(RadioPhase.CONNECTING, "正在连接 $label...")
        val addr = runCatching { InetAddress.getByName(host) }.getOrElse { err ->
            appendLog("DNS 解析失败($host): ${err.message}")
            setPhase(RadioPhase.ERROR, "域名解析失败", error = err.message.orEmpty())
            return
        }
        val socket = runCatching {
            DatagramSocket().apply { soTimeout = 1_500 }
        }.getOrElse { err ->
            appendLog("创建 UDP 套接字失败: ${err.message}")
            return
        }

        closeSocket()
        udpSocket = socket
        remoteAddress = addr
        remotePort = port
        lastReplyAtMs = 0L
        updateState { it.copy(serverLabel = label, rttMs = -1, errorMessage = "") }

        rxThread = Thread({ udpReceiveLoop(socket, gen) }, "draarl-poc-udp-rx").apply {
            isDaemon = true
            start()
        }

        sendHeartbeat(includePassword = true)
        var consecutiveTimeouts = 0

        while (isGenActive(gen) && !socket.isClosed) {
            sleepQuietly(1_000L)
            if (!isGenActive(gen) || socket.isClosed) break
            val now = SystemClock.elapsedRealtime()
            val sinceReply = if (lastReplyAtMs > 0L) now - lastReplyAtMs else Long.MAX_VALUE
            val sinceSend = now - lastHeartbeatSentMs

            if (sinceSend >= HEARTBEAT_INTERVAL_MS) {
                val needPassword = uiState.phase != RadioPhase.ONLINE || sinceReply > REAUTH_IDLE_MS
                sendHeartbeat(includePassword = needPassword)
            }
            if (lastReplyAtMs > 0L && sinceReply > HEARTBEAT_TIMEOUT_MS) {
                consecutiveTimeouts++
                appendLog("心跳超时 (${sinceReply}ms) #$consecutiveTimeouts")
                if (consecutiveTimeouts >= 2) {
                    stopTransmit()
                    setPhase(RadioPhase.CONNECTING, "连接中断，重连中...")
                    break
                }
                sendHeartbeat(includePassword = true)
            } else if (lastReplyAtMs == 0L && sinceSend >= HEARTBEAT_INITIAL_TIMEOUT_MS) {
                consecutiveTimeouts++
                if (consecutiveTimeouts >= 3) {
                    appendLog("首次上线超时，重新发现接入点")
                    break
                }
                sendHeartbeat(includePassword = true)
            } else if (sinceReply <= HEARTBEAT_TIMEOUT_MS) {
                consecutiveTimeouts = 0
            }
        }

        closeSocket()
    }

    private fun udpReceiveLoop(socket: DatagramSocket, gen: Int) {
        val buf = ByteArray(DraarlProtocol.MAX_PACKET_SIZE + 64)
        val packet = DatagramPacket(buf, buf.size)
        while (isGenActive(gen) && !socket.isClosed) {
            try {
                socket.receive(packet)
                val decoded = DraarlProtocol.decode(buf, packet.length) ?: continue
                handleIncomingPacket(decoded)
            } catch (_: SocketTimeoutException) {
                // Normal poll interval.
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleIncomingPacket(pkt: DraarlPacket) {
        val now = SystemClock.elapsedRealtime()
        when (pkt.type) {
            DraarlProtocol.TYPE_HEARTBEAT -> {
                val status = pkt.heartbeatStatus() ?: return
                if (status == DraarlProtocol.HEARTBEAT_OK) {
                    val rtt = (now - lastHeartbeatSentMs).coerceIn(0L, 9999L).toInt()
                    lastReplyAtMs = now
                    if (pkt.callsign.isNotBlank() && pkt.callsign != config.callsign) {
                        prefs.updateCallsign(pkt.callsign)
                        config = prefs.load()
                    }
                    val wasOnline = uiState.phase == RadioPhase.ONLINE
                    updateState {
                        it.copy(
                            phase = RadioPhase.ONLINE,
                            statusText = if (it.isTransmitting) "发射中" else if (it.rxSpeaker.isNotEmpty()) it.statusText else "待机监听",
                            callsign = config.callsign,
                            username = config.username,
                            ssid = config.ssid,
                            rttMs = rtt,
                            errorMessage = ""
                        )
                    }
                    if (!wasOnline) {
                        appendLog("已上线: ${config.displayIdentity()} (${rtt}ms)")
                        if (lastAnnouncedPhase != RadioPhase.ONLINE) {
                            lastAnnouncedPhase = RadioPhase.ONLINE
                            speakIfEnabled("对讲机已上线，${config.callsign}")
                        }
                        updateNotification("在线监听 · ${config.displayIdentity()}")
                        refreshSelfStatusAsync()
                    }
                } else {
                    val msg = DraarlProtocol.heartbeatStatusMessage(status)
                    appendLog("心跳被拒绝: $msg")
                    updateState { it.copy(errorMessage = msg, statusText = msg) }
                }
            }
            DraarlProtocol.TYPE_OPUS_16K -> {
                if (uiState.isTransmitting) return
                val speaker = buildString {
                    append(pkt.callsign.ifBlank { pkt.username.ifBlank { "未知" } })
                    if (pkt.ssid > 0) {
                        append('-')
                        append(pkt.ssid)
                    }
                }
                val prevSpeaker = uiState.rxSpeaker
                if (prevSpeaker.isEmpty()) {
                    audioEngine.resetRxRs()
                    updateState {
                        it.copy(
                            rxSpeaker = speaker,
                            rxReadability = 0,
                            rxStrength = 0,
                            rxSnrDb = -1,
                            statusText = "接收: $speaker"
                        )
                    }
                } else if (prevSpeaker != speaker) {
                    finalizeCurrentRxTurn(clearRxSpeaker = false)
                    updateState {
                        it.copy(
                            rxSpeaker = speaker,
                            rxReadability = 0,
                            rxStrength = 0,
                            rxSnrDb = -1,
                            statusText = "接收: $speaker"
                        )
                    }
                }
                audioEngine.recordRxPacketArrival(now)
                audioEngine.enqueuePlayback(pkt.data)
                scheduleRxClear()
            }
            DraarlProtocol.TYPE_TEXT -> {
                val text = pkt.data.toString(Charsets.UTF_8).trim()
                if (text.isNotEmpty()) {
                    val sender = pkt.callsign.ifBlank { pkt.username }
                    val line = if (sender.isNotBlank()) "$sender: $text" else text
                    updateState { it.copy(lastTextMessage = line) }
                    appendLog("消息 $line")
                    speakIfEnabled("收到消息，$text")
                }
            }
            DraarlProtocol.TYPE_CONFIG -> {
                when (val decoded = DraarlProtocol.decodeConfigPacket(pkt.data)) {
                    ConfigPacket.Query -> {
                        reportLocalConfigToServer()
                    }
                    is ConfigPacket.Set -> {
                        val upd = decoded.config
                        val cur = config
                        val next = cur.copy(
                            playbackVolume = upd.dacVolume ?: cur.playbackVolume,
                            pttToggleMode = upd.pttToggleMode ?: cur.pttToggleMode,
                            volumeDownAsPtt = upd.volDownAsPtt ?: cur.volumeDownAsPtt,
                            speakerphoneOn = upd.speakerphone ?: cur.speakerphoneOn,
                            rogerBeepEnabled = upd.rogerBeep ?: cur.rogerBeepEnabled,
                            ttsEnabled = upd.ttsEnabled ?: cur.ttsEnabled,
                            totSeconds = upd.totSeconds ?: cur.totSeconds
                        )
                        if (next != cur) {
                            prefs.saveSettings(next)
                            config = next
                            audioEngine.setVolumePercent(next.playbackVolume)
                            audioEngine.setSpeakerphoneOn(next.speakerphoneOn)
                            appendLog("已应用远程配置")
                        }
                    }
                    is ConfigPacket.TimeSync, null -> Unit
                }
            }
        }
    }

    private fun finalizeCurrentRxTurn(clearRxSpeaker: Boolean) {
        val speaker = uiState.rxSpeaker
        val finalReport = audioEngine.finalizeRxRs()
        if (speaker.isNotEmpty() && finalReport != null) {
            appendLog("接收 $speaker · RS ${finalReport.code} (SNR ${finalReport.snrDb}dB)")
        }
        updateState { state ->
            var next = state
            if (speaker.isNotEmpty() && finalReport != null) {
                next = next.copy(
                    lastRxSpeaker = speaker,
                    lastRxReadability = finalReport.readability,
                    lastRxStrength = finalReport.strength,
                    lastRxSnrDb = finalReport.snrDb
                )
            }
            if (clearRxSpeaker) {
                next = next.copy(
                    rxSpeaker = "",
                    audioLevel = 0f,
                    rxReadability = 0,
                    rxStrength = 0,
                    rxSnrDb = -1,
                    statusText = if (next.phase == RadioPhase.ONLINE) "待机监听" else next.statusText
                )
            }
            next
        }
    }

    private fun scheduleRxClear() {
        rxClearToken?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            if (!uiState.isTransmitting && uiState.rxSpeaker.isNotEmpty()) {
                finalizeCurrentRxTurn(clearRxSpeaker = true)
            }
        }
        rxClearToken = task
        mainHandler.postDelayed(task, 1_100L)
    }

    private fun scheduleTxTimer() {
        cancelTxTimer()
        val task = object : Runnable {
            override fun run() {
                if (!uiState.isTransmitting) return
                val elapsedSec = ((SystemClock.elapsedRealtime() - txStartedAtMs) / 1000L).toInt()
                if (elapsedSec >= config.totSeconds) {
                    appendLog("触发超时保护 TOT (${config.totSeconds}s)")
                    toneHelper.playAlert()
                    stopTransmit()
                    return
                }
                updateState { it.copy(txElapsedSec = elapsedSec) }
                mainHandler.postDelayed(this, 500L)
            }
        }
        txTickRunnable = task
        mainHandler.postDelayed(task, 500L)
    }

    private fun cancelTxTimer() {
        txTickRunnable?.let { mainHandler.removeCallbacks(it) }
        txTickRunnable = null
    }

    private fun setPhase(phase: RadioPhase, status: String, error: String = "") {
        if (phase != RadioPhase.ONLINE) {
            lastAnnouncedPhase = phase
        }
        updateState { it.copy(phase = phase, statusText = status, errorMessage = error) }
        updateNotification(status)
    }

    private fun updateState(transform: (RadioUiState) -> RadioUiState) {
        val next = transform(uiState)
        uiState = next
        mainHandler.post {
            for (listener in listeners) {
                listener(next)
            }
        }
    }

    private fun appendLog(message: String) {
        val entry = "${timeFormat.format(Date())} $message"
        val snapshot = synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_LINES) logBuffer.removeFirst()
            logBuffer.addLast(entry)
            logBuffer.toList()
        }
        updateState { it.copy(recentLogs = snapshot) }
    }

    private fun speakIfEnabled(text: String) {
        if (config.ttsEnabled) announcer.speak(text)
    }

    private fun closeSocket() {
        val sock = udpSocket
        udpSocket = null
        remoteAddress = null
        runCatching { sock?.close() }
        rxThread?.interrupt()
        rxThread = null
    }

    private fun isGenActive(gen: Int): Boolean =
        running.get() && workerGen.get() == gen && !Thread.currentThread().isInterrupted

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun registerPttReceiver() {
        if (pttReceiverRegistered) return
        val filter = IntentFilter()
        for (action in HardwarePttResolver.allBroadcastActions(pttKeyConfig())) {
            filter.addAction(action)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pttReceiverSafe(), filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(pttReceiverSafe(), filter)
        }
        pttReceiverRegistered = true
    }

    private fun pttReceiverSafe(): BroadcastReceiver = pttBroadcastReceiver

    private fun unregisterPttReceiver() {
        if (!pttReceiverRegistered) return
        runCatching { unregisterReceiver(pttBroadcastReceiver) }
        pttReceiverRegistered = false
    }

    private fun reregisterPttReceiver() {
        unregisterPttReceiver()
        registerPttReceiver()
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "DraARL PoC 对讲服务", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getActivity(this, 0, intent, piFlags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_radio_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun promoteForegroundIfAllowed() {
        val notif = buildNotification(uiState.statusText.ifBlank { "正在启动..." })
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (hasRecordAudioPermission()) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    companion object {
        const val ACTION_STOP = "cn.silverdragon.draarl.poc.STOP"
        const val ACTION_RELOAD_SETTINGS = "cn.silverdragon.draarl.poc.RELOAD_SETTINGS"

        private const val CHANNEL_ID = "draarl_poc_service"
        private const val NOTIF_ID = 1101
        private const val MAX_LOG_LINES = 60
        private const val HEARTBEAT_INTERVAL_MS = 3_000L
        private const val HEARTBEAT_INITIAL_TIMEOUT_MS = 5_000L
        private const val HEARTBEAT_TIMEOUT_MS = 10_000L
        private const val REAUTH_IDLE_MS = 8_000L
    }
}
