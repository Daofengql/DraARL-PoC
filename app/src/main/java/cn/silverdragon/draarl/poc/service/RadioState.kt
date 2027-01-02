package cn.silverdragon.draarl.poc.service

enum class RadioPhase {
    STOPPED,
    PRE_CHECK,
    BINDING,
    DISCOVERING,
    CONNECTING,
    ONLINE,
    ERROR
}

data class RadioUiState(
    val phase: RadioPhase = RadioPhase.STOPPED,
    val statusText: String = "未启动",
    val bindingCode: String = "",
    val bindingExpiresAtMs: Long = 0L,
    val callsign: String = "",
    val ssid: Int = 0,
    val username: String = "",
    val macAddress: String = "",
    val serverLabel: String = "",
    val rttMs: Int = -1,
    val isTransmitting: Boolean = false,
    val txElapsedSec: Int = 0,
    val rxSpeaker: String = "",
    val audioLevel: Float = 0f,
    val rxReadability: Int = 0,
    val rxStrength: Int = 0,
    val rxSnrDb: Int = -1,
    val lastRxSpeaker: String = "",
    val lastRxReadability: Int = 0,
    val lastRxStrength: Int = 0,
    val lastRxSnrDb: Int = -1,
    val muted: Boolean = false,
    val lastTextMessage: String = "",
    val errorMessage: String = "",
    val currentGroupId: Int = 0,
    val currentGroupName: String = "",
    val onlineMemberCount: Int = 0,
    val disableSelfSwitch: Boolean = false,
    val recentLogs: List<String> = emptyList()
) {
    fun displayChannel(): String = when {
        currentGroupId > 0 && currentGroupName.isNotBlank() -> "#$currentGroupId $currentGroupName"
        currentGroupId > 0 -> "#$currentGroupId"
        else -> "未分组"
    }
    fun displayIdentity(): String = when {
        callsign.isNotBlank() && ssid > 0 -> "$callsign-$ssid"
        username.isNotBlank() && ssid > 0 -> "$username-$ssid"
        else -> "未绑定"
    }

    fun formattedBindingCode(): String {
        val raw = bindingCode.trim()
        return if (raw.length == 6) raw.substring(0, 3) + " " + raw.substring(3) else raw
    }

    fun hasLiveRs(): Boolean = rxReadability in 1..5 && rxStrength in 1..9

    fun hasLastRs(): Boolean = lastRxReadability in 1..5 && lastRxStrength in 1..9

    fun liveRsCode(): String = if (hasLiveRs()) "$rxReadability$rxStrength" else "--"

    fun lastRsCode(): String = if (hasLastRs()) "$lastRxReadability$lastRxStrength" else ""
}
