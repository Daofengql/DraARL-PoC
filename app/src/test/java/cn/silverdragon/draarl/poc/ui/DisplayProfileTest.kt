package cn.silverdragon.draarl.poc.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayProfileTest {
    @Test
    fun microNonTouchScreenSelectsMicroTier() {
        val p = DisplayProfile.fromPixels(128, 160, 0.75f)
        assertEquals(DisplayProfile.Tier.MICRO, p.tier)
        assertFalse(p.isLandscape)
        assertTrue(p.pttHeightPx in 30..56)
        assertTrue(p.codeTextPx >= 18f)
    }

    @Test
    fun d11PortraitQvgaSelectsCompactTier() {
        val p = DisplayProfile.fromPixels(240, 320, 1.0f)
        assertEquals(DisplayProfile.Tier.COMPACT, p.tier)
        assertFalse(p.isLandscape)
        assertTrue(p.pttHeightPx in 48..86)
        assertTrue(p.actionBarHeightPx in 30..48)
        assertTrue(p.codeTextPx > p.heroTitlePx)
        assertTrue(p.heroTitlePx > p.statusTextPx)
    }

    @Test
    fun d11LandscapeQvgaAdaptsHeightCleanly() {
        val p = DisplayProfile.fromPixels(320, 240, 1.0f)
        assertEquals(DisplayProfile.Tier.COMPACT, p.tier)
        assertTrue(p.isLandscape)
        assertTrue(p.pttHeightPx < 240 / 2)
    }

    @Test
    fun standardPhoneSelectsStandardTierAndScalesUp() {
        val compact = DisplayProfile.fromPixels(240, 320, 1.0f)
        val phone = DisplayProfile.fromPixels(1080, 2400, 3.0f)
        assertEquals(DisplayProfile.Tier.STANDARD, phone.tier)
        assertTrue(phone.heroTitlePx > compact.heroTitlePx)
        assertTrue(phone.pttHeightPx > compact.pttHeightPx)
    }
}
