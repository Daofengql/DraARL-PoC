package cn.silverdragon.draarl.poc.config

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import cn.silverdragon.draarl.poc.BuildConfig
import cn.silverdragon.draarl.poc.net.DeviceSelfGroup
import cn.silverdragon.draarl.poc.net.DeviceSelfGroupsPage
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class DeviceConfig(
    val apiBaseUrl: String = PocPrefs.DEFAULT_API_URL,
    val directUdpHost: String = "",
    val directUdpPort: Int = PocPrefs.DEFAULT_UDP_PORT,
    val macAddress: String = "",
    val username: String = "",
    val devicePassword: String = "",
    val callsign: String = "",
    val ssid: Int = 0,
    val dmrId: Int = 0,
    val pttKeyCode: Int = -1,
    val pttDownAction: String = "",
    val pttUpAction: String = "",
    val pttToggleMode: Boolean = false,
    val volumeDownAsPtt: Boolean = false,
    val speakerphoneOn: Boolean = true,
    val rogerBeepEnabled: Boolean = true,
    val ttsEnabled: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val totSeconds: Int = 60,
    val playbackVolume: Int = 80
) {
    val hasBinding: Boolean
        get() = username.isNotBlank() && devicePassword.isNotBlank() && ssid > 0

    fun displayIdentity(): String = when {
        callsign.isNotBlank() && ssid > 0 -> "$callsign-$ssid"
        username.isNotBlank() && ssid > 0 -> "$username-$ssid"
        else -> "未绑定"
    }
}

class PocPrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): DeviceConfig {
        val mac = ensureMacAddress()
        return DeviceConfig(
            apiBaseUrl = DEFAULT_API_URL,
            directUdpHost = "",
            directUdpPort = DEFAULT_UDP_PORT,
            macAddress = mac,
            username = prefs.getString(KEY_USERNAME, "")?.trim().orEmpty(),
            devicePassword = prefs.getString(KEY_DEVICE_PASSWORD, "")?.trim().orEmpty(),
            callsign = prefs.getString(KEY_CALLSIGN, "")?.trim().orEmpty(),
            ssid = prefs.getInt(KEY_SSID, 0),
            dmrId = prefs.getInt(KEY_DMR_ID, 0),
            pttKeyCode = prefs.getInt(KEY_PTT_KEYCODE, -1),
            pttDownAction = "",
            pttUpAction = "",
            pttToggleMode = prefs.getBoolean(KEY_PTT_TOGGLE_MODE, false),
            volumeDownAsPtt = prefs.getBoolean(KEY_VOL_DOWN_AS_PTT, false),
            speakerphoneOn = prefs.getBoolean(KEY_SPEAKERPHONE, true),
            rogerBeepEnabled = prefs.getBoolean(KEY_ROGER_BEEP, true),
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, true),
            autoStartOnBoot = prefs.getBoolean(KEY_AUTO_BOOT, false),
            totSeconds = prefs.getInt(KEY_TOT_SECONDS, 60).coerceIn(15, 180),
            playbackVolume = prefs.getInt(KEY_PLAYBACK_VOLUME, 80).coerceIn(0, 100)
        )
    }

    fun saveBinding(username: String, devicePassword: String, ssid: Int, dmrId: Int, callsign: String = "") {
        prefs.edit()
            .putString(KEY_USERNAME, username.trim())
            .putString(KEY_DEVICE_PASSWORD, devicePassword.trim())
            .putInt(KEY_SSID, ssid)
            .putInt(KEY_DMR_ID, dmrId)
            .putString(KEY_CALLSIGN, callsign.trim())
            .apply()
    }

    fun updateCallsign(callsign: String) {
        if (callsign.isNotBlank()) {
            prefs.edit().putString(KEY_CALLSIGN, callsign.trim()).apply()
        }
    }

    fun clearBinding() {
        prefs.edit()
            .remove(KEY_USERNAME)
            .remove(KEY_DEVICE_PASSWORD)
            .remove(KEY_CALLSIGN)
            .remove(KEY_SSID)
            .remove(KEY_DMR_ID)
            .remove(KEY_CACHED_CHANNELS)
            .apply()
    }

    fun saveCachedChannels(page: DeviceSelfGroupsPage) {
        val arr = JSONArray()
        for (item in page.items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("type", item.type)
                    .put("online_count", item.onlineCount)
                    .put("is_current", item.id == page.currentGroupId)
            )
        }
        val root = JSONObject()
            .put("current_group_id", page.currentGroupId)
            .put("disable_self_switch", page.disableSelfSwitch)
            .put("items", arr)
        prefs.edit().putString(KEY_CACHED_CHANNELS, root.toString()).apply()
    }

    fun loadCachedChannels(): DeviceSelfGroupsPage? {
        val raw = prefs.getString(KEY_CACHED_CHANNELS, null)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val root = JSONObject(raw)
            val currentGroupId = root.optInt("current_group_id", 0)
            val disableSelfSwitch = root.optBoolean("disable_self_switch", false)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val list = ArrayList<DeviceSelfGroup>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", 0)
                if (id <= 0) continue
                list.add(
                    DeviceSelfGroup(
                        id = id,
                        name = obj.optString("name", ""),
                        type = obj.optInt("type", 1),
                        onlineCount = obj.optInt("online_count", 0),
                        isCurrent = id == currentGroupId || obj.optBoolean("is_current", false)
                    )
                )
            }
            DeviceSelfGroupsPage(currentGroupId, disableSelfSwitch, list)
        }.getOrNull()
    }

    fun saveSettings(config: DeviceConfig) {
        prefs.edit()
            .putInt(KEY_PTT_KEYCODE, config.pttKeyCode)
            .putBoolean(KEY_PTT_TOGGLE_MODE, config.pttToggleMode)
            .putBoolean(KEY_VOL_DOWN_AS_PTT, config.volumeDownAsPtt)
            .putBoolean(KEY_SPEAKERPHONE, config.speakerphoneOn)
            .putBoolean(KEY_ROGER_BEEP, config.rogerBeepEnabled)
            .putBoolean(KEY_TTS_ENABLED, config.ttsEnabled)
            .putBoolean(KEY_AUTO_BOOT, config.autoStartOnBoot)
            .putInt(KEY_TOT_SECONDS, config.totSeconds.coerceIn(15, 180))
            .putInt(KEY_PLAYBACK_VOLUME, config.playbackVolume.coerceIn(0, 100))
            .apply()
    }

    fun savePttKeyCode(keyCode: Int) {
        prefs.edit().putInt(KEY_PTT_KEYCODE, keyCode).apply()
    }

    fun savePttActions(downAction: String, upAction: String) {
        prefs.edit()
            .putString(KEY_PTT_DOWN_ACTION, downAction.trim())
            .putString(KEY_PTT_UP_ACTION, upAction.trim())
            .apply()
    }

    @SuppressLint("HardwareIds")
    private fun ensureMacAddress(): String {
        val existing = prefs.getString(KEY_MAC_ADDRESS, null)?.trim()?.uppercase(Locale.US)
        if (existing != null && MAC_REGEX.matches(existing)) {
            return existing
        }
        val androidId = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
            ?.trim()
            .orEmpty()
        val raw = if (androidId.isNotEmpty()) {
            MessageDigest.getInstance("SHA-256")
                .digest("draarl-poc:$androidId".toByteArray(Charsets.UTF_8))
                .copyOf(6)
        } else {
            ByteArray(6).also { SecureRandom().nextBytes(it) }
        }
        // Locally administered unicast MAC (02:XX:XX:XX:XX:XX) always passes server regex.
        raw[0] = ((raw[0].toInt() and 0xfc) or 0x02).toByte()
        val formatted = raw.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xff) }
        prefs.edit().putString(KEY_MAC_ADDRESS, formatted).apply()
        return formatted
    }

    companion object {
        const val DEFAULT_API_URL = BuildConfig.DEFAULT_API_URL
        const val DEFAULT_UDP_PORT = 60050

        private const val PREFS_NAME = "draarl_poc_prefs"
        private const val KEY_MAC_ADDRESS = "mac_address"
        private const val KEY_USERNAME = "username"
        private const val KEY_DEVICE_PASSWORD = "device_password"
        private const val KEY_CALLSIGN = "callsign"
        private const val KEY_SSID = "ssid"
        private const val KEY_DMR_ID = "dmr_id"
        private const val KEY_PTT_KEYCODE = "ptt_keycode"
        private const val KEY_PTT_DOWN_ACTION = "ptt_down_action"
        private const val KEY_PTT_UP_ACTION = "ptt_up_action"
        private const val KEY_PTT_TOGGLE_MODE = "ptt_toggle_mode"
        private const val KEY_VOL_DOWN_AS_PTT = "vol_down_as_ptt"
        private const val KEY_SPEAKERPHONE = "speakerphone"
        private const val KEY_ROGER_BEEP = "roger_beep"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_AUTO_BOOT = "auto_boot"
        private const val KEY_TOT_SECONDS = "tot_seconds"
        private const val KEY_PLAYBACK_VOLUME = "playback_volume"
        private const val KEY_CACHED_CHANNELS = "cached_channels_json"

        private val MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    }
}
