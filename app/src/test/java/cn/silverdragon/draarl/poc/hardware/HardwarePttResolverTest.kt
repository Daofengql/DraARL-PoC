package cn.silverdragon.draarl.poc.hardware

import org.junit.Assert.assertEquals
import org.junit.Test

class HardwarePttResolverTest {
    @Test
    fun learnedKeyCodeAndRepeatFilteringWork() {
        val cfg = PttKeyConfig(learnedKeyCode = 399)
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveKeyEvent(399, 0, 0, cfg))
        assertEquals(PttTrigger.NONE, HardwarePttResolver.resolveKeyEvent(399, 0, 1, cfg))
        assertEquals(PttTrigger.UP, HardwarePttResolver.resolveKeyEvent(399, 1, 0, cfg))
        assertEquals(PttTrigger.NONE, HardwarePttResolver.resolveKeyEvent(400, 0, 0, cfg))
    }

    @Test
    fun defaultPocKeyCodesAndOptionalVolumeDownWork() {
        val defaultCfg = PttKeyConfig()
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveKeyEvent(301, 0, 0, defaultCfg))
        assertEquals(PttTrigger.NONE, HardwarePttResolver.resolveKeyEvent(HardwarePttResolver.KEYCODE_VOLUME_DOWN, 0, 0, defaultCfg))

        val volCfg = PttKeyConfig(volumeDownAsPtt = true)
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveKeyEvent(HardwarePttResolver.KEYCODE_VOLUME_DOWN, 0, 0, volCfg))
        assertEquals(PttTrigger.UP, HardwarePttResolver.resolveKeyEvent(HardwarePttResolver.KEYCODE_VOLUME_DOWN, 1, 0, volCfg))
    }

    @Test
    fun dpadCenterOnlyTriggersWhenAllowed() {
        assertEquals(
            PttTrigger.NONE,
            HardwarePttResolver.resolveKeyEvent(HardwarePttResolver.KEYCODE_DPAD_CENTER, 0, 0, PttKeyConfig(allowDpadCenter = false))
        )
        assertEquals(
            PttTrigger.DOWN,
            HardwarePttResolver.resolveKeyEvent(HardwarePttResolver.KEYCODE_DPAD_CENTER, 0, 0, PttKeyConfig(allowDpadCenter = true))
        )
    }

    @Test
    fun vendorAndCustomBroadcastActionsResolveProperly() {
        val cfg = PttKeyConfig(customDownAction = "my.d11.ptt.press", customUpAction = "my.d11.ptt.release")
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveBroadcast("my.d11.ptt.press", null, cfg))
        assertEquals(PttTrigger.UP, HardwarePttResolver.resolveBroadcast("my.d11.ptt.release", null, cfg))
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveBroadcast("com.cmcc.ptt.down", null, cfg))
        assertEquals(PttTrigger.UP, HardwarePttResolver.resolveBroadcast("com.cmcc.ptt.up", null, cfg))
        assertEquals(PttTrigger.DOWN, HardwarePttResolver.resolveBroadcast(HardwarePttResolver.ACTION_PTT_BUTTON_STATE, true, cfg))
        assertEquals(PttTrigger.UP, HardwarePttResolver.resolveBroadcast(HardwarePttResolver.ACTION_PTT_BUTTON_STATE, false, cfg))
        assertEquals(PttTrigger.NONE, HardwarePttResolver.resolveBroadcast("unrelated.action", null, cfg))
    }
}
