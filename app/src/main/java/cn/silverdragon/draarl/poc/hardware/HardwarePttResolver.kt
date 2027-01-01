package cn.silverdragon.draarl.poc.hardware

/**
 * Pure resolver for hardware PTT triggers (both Android KeyEvent keycodes and
 * vendor broadcast intents commonly used on 和对讲 D11 / MT6737M / PoC radios).
 */
data class PttKeyConfig(
    val learnedKeyCode: Int = -1,
    val customDownAction: String = "",
    val customUpAction: String = "",
    val volumeDownAsPtt: Boolean = false,
    val allowDpadCenter: Boolean = false
)

enum class PttTrigger {
    NONE,
    DOWN,
    UP
}

object HardwarePttResolver {
    const val KEYCODE_VOLUME_DOWN = 25
    const val KEYCODE_DPAD_CENTER = 23
    const val KEYCODE_ENTER = 66
    const val KEYCODE_NUMPAD_ENTER = 160
    const val KEYCODE_HEADSETHOOK = 79
    const val KEYCODE_F1 = 131
    const val KEYCODE_F11 = 141
    const val KEYCODE_F12 = 142

    val DEFAULT_PTT_KEYCODES: Set<Int> = setOf(
        KEYCODE_HEADSETHOOK,
        KEYCODE_F1,
        KEYCODE_F11,
        KEYCODE_F12,
        228, // Some MTK PTT mappings
        259,
        260,
        261,
        266, // KEYCODE_PTT on some AOSP forks
        285, // KEYCODE_BUTTON_PTT / vendor key
        301, // Common PoC side PTT
        418 // Common custom PTT
    )

    val BUILTIN_DOWN_ACTIONS: Set<String> = setOf(
        "android.intent.action.PTT.down",
        "com.android.ptt.pressed",
        "com.cmcc.ptt.down",
        "com.common.action.PTT_DOWN",
        "com.runbo.ptt.key.down",
        "com.poc.ptt.down",
        "com.zello.ptt.down",
        "android.intent.action.PTT_DOWN"
    )

    val BUILTIN_UP_ACTIONS: Set<String> = setOf(
        "android.intent.action.PTT.up",
        "com.android.ptt.released",
        "com.cmcc.ptt.up",
        "com.common.action.PTT_UP",
        "com.runbo.ptt.key.up",
        "com.poc.ptt.up",
        "com.zello.ptt.up",
        "android.intent.action.PTT_UP"
    )

    const val ACTION_PTT_BUTTON_STATE = "android.intent.action.PTT_BUTTON"

    fun allBroadcastActions(config: PttKeyConfig): Set<String> = buildSet {
        addAll(BUILTIN_DOWN_ACTIONS)
        addAll(BUILTIN_UP_ACTIONS)
        add(ACTION_PTT_BUTTON_STATE)
        if (config.customDownAction.isNotBlank()) add(config.customDownAction.trim())
        if (config.customUpAction.isNotBlank()) add(config.customUpAction.trim())
    }

    fun isPttKeyCode(keyCode: Int, config: PttKeyConfig): Boolean {
        if (keyCode <= 0) return false
        if (config.learnedKeyCode > 0 && keyCode == config.learnedKeyCode) return true
        if (config.volumeDownAsPtt && keyCode == KEYCODE_VOLUME_DOWN) return true
        if (config.allowDpadCenter && (keyCode == KEYCODE_DPAD_CENTER || keyCode == KEYCODE_ENTER || keyCode == KEYCODE_NUMPAD_ENTER)) {
            return true
        }
        return keyCode in DEFAULT_PTT_KEYCODES
    }

    /**
     * Resolves Android KeyEvent action (`0` = ACTION_DOWN, `1` = ACTION_UP).
     * Repeated ACTION_DOWN events (`repeatCount > 0`) are ignored.
     */
    fun resolveKeyEvent(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        config: PttKeyConfig
    ): PttTrigger {
        if (!isPttKeyCode(keyCode, config)) return PttTrigger.NONE
        return when (action) {
            0 -> if (repeatCount == 0) PttTrigger.DOWN else PttTrigger.NONE
            1 -> PttTrigger.UP
            else -> PttTrigger.NONE
        }
    }

    fun resolveBroadcast(
        action: String?,
        stateExtra: Boolean?,
        config: PttKeyConfig
    ): PttTrigger {
        val act = action?.trim().orEmpty()
        if (act.isEmpty()) return PttTrigger.NONE
        if (config.customDownAction.isNotBlank() && act == config.customDownAction.trim()) {
            return PttTrigger.DOWN
        }
        if (config.customUpAction.isNotBlank() && act == config.customUpAction.trim()) {
            return PttTrigger.UP
        }
        if (act in BUILTIN_DOWN_ACTIONS) return PttTrigger.DOWN
        if (act in BUILTIN_UP_ACTIONS) return PttTrigger.UP
        if (act == ACTION_PTT_BUTTON_STATE && stateExtra != null) {
            return if (stateExtra) PttTrigger.DOWN else PttTrigger.UP
        }
        return PttTrigger.NONE
    }
}
