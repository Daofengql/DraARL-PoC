package cn.silverdragon.draarl.poc.ui

/**
 * Resolution-adaptive layout metrics tailored from micro non-touch screens
 * (128x160 / 176x220) through 和对讲 D11 (240x320 / 320x240 QVGA) up to
 * full-size Android phones.
 */
data class DisplayProfile(
    val tier: Tier,
    val widthPx: Int,
    val heightPx: Int,
    val isLandscape: Boolean,
    val paddingPx: Int,
    val gapPx: Int,
    val statusTextPx: Float,
    val heroTitlePx: Float,
    val codeTextPx: Float,
    val bodyTextPx: Float,
    val buttonTextPx: Float,
    val pttHeightPx: Int,
    val actionBarHeightPx: Int,
    val meterHeightPx: Int
) {
    enum class Tier {
        /** minDim <= 200px (e.g. 128x160, 160x128, 176x220 non-touch PoC screens) */
        MICRO,

        /** 201..360px (和对讲 D11 240x320 / 320x240 QVGA, 240x240, 320x480) */
        COMPACT,

        /** > 360px (480x854, 720p, 1080p phones) */
        STANDARD
    }

    companion object {
        fun fromPixels(widthPx: Int, heightPx: Int, density: Float): DisplayProfile {
            val safeW = widthPx.coerceAtLeast(120)
            val safeH = heightPx.coerceAtLeast(120)
            val minDim = minOf(safeW, safeH)
            val isLandscape = safeW > safeH
            val tier = when {
                minDim <= 200 -> Tier.MICRO
                minDim <= 360 -> Tier.COMPACT
                else -> Tier.STANDARD
            }

            // Use pixel-proportional scaling (capped for large phones) so QVGA
            // displays with inconsistent ROM density settings never clip text.
            val ref = minDim.coerceIn(128, 720).toFloat()
            val padding = (ref * 0.032f).toInt().coerceIn(4, 24)
            val gap = (ref * 0.022f).toInt().coerceIn(3, 16)
            val statusPx = (ref * 0.058f).coerceIn(10f, 22f)
            val heroPx = (ref * 0.098f).coerceIn(14f, 40f)
            val codePx = (ref * 0.135f).coerceIn(18f, 54f)
            val bodyPx = (ref * 0.054f).coerceIn(9.5f, 20f)
            val btnPx = (ref * 0.068f).coerceIn(11f, 24f)

            val pttHeight = when {
                isLandscape -> (safeH * 0.28f).toInt().coerceIn(32, 130)
                tier == Tier.MICRO -> (safeH * 0.25f).toInt().coerceIn(30, 56)
                tier == Tier.COMPACT -> (safeH * 0.22f).toInt().coerceIn(48, 86)
                else -> (safeH * 0.16f).toInt().coerceIn(88, 160)
            }
            val actionHeight = when {
                tier == Tier.MICRO -> (safeH * 0.17f).toInt().coerceIn(22, 36)
                tier == Tier.COMPACT -> (safeH * 0.13f).toInt().coerceIn(30, 48)
                else -> (48f * density.coerceAtLeast(1f)).toInt().coerceIn(44, 120)
            }
            val meterHeight = (ref * 0.038f).toInt().coerceIn(6, 20)

            return DisplayProfile(
                tier = tier,
                widthPx = safeW,
                heightPx = safeH,
                isLandscape = isLandscape,
                paddingPx = padding,
                gapPx = gap,
                statusTextPx = statusPx,
                heroTitlePx = heroPx,
                codeTextPx = codePx,
                bodyTextPx = bodyPx,
                buttonTextPx = btnPx,
                pttHeightPx = pttHeight,
                actionBarHeightPx = actionHeight,
                meterHeightPx = meterHeight
            )
        }
    }
}
