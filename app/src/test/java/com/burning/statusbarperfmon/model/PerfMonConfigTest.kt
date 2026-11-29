package com.burning.statusbarperfmon.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PerfMonConfigTest {

    @Test
    fun sanitized_clampsAndRoundsTextSizeAndLineSpacing() {
        val low = PerfMonConfig(textSizeSp = 3.0f, lineSpacingDp = -8.0f).sanitized()
        assertEquals(5.5f, low.textSizeSp, 0.001f)
        assertEquals(-3.0f, low.lineSpacingDp, 0.001f)

        val high = PerfMonConfig(textSizeSp = 20.0f, lineSpacingDp = 10.0f).sanitized()
        assertEquals(14.0f, high.textSizeSp, 0.001f)
        assertEquals(4.0f, high.lineSpacingDp, 0.001f)

        val mid = PerfMonConfig(textSizeSp = 7.23f, lineSpacingDp = -1.1f).sanitized()
        assertEquals(7.0f, mid.textSizeSp, 0.001f)
        assertEquals(-1.0f, mid.lineSpacingDp, 0.001f)
    }

    @Test
    fun matchNetworkSpeedPreset_preservesSelectionAndAppliesSpeedStyle() {
        val base = PerfMonConfig(
            position = PerfMonConfig.Position.RIGHT_BESIDE_ICONS,
            networkSpeedSide = PerfMonConfig.NetworkSpeedSide.RIGHT,
            ramFormat = PerfMonConfig.RamFormat.USED_TOTAL_GB,
            labelStyle = PerfMonConfig.LabelStyle.SHORT,
        )
        val preset = PerfMonConfig.matchNetworkSpeedPreset(base)
        assertEquals(PerfMonConfig.NetworkSpeedSide.RIGHT, preset.networkSpeedSide)
        assertEquals(PerfMonConfig.RamFormat.USED_TOTAL_GB, preset.ramFormat)
        assertEquals(PerfMonConfig.LabelStyle.SHORT, preset.labelStyle)
        assertEquals(PerfMonConfig.LayoutMode.TWO_LINE, preset.layoutMode)
        assertEquals(PerfMonConfig.FontStyle.FOLLOW_SPEED, preset.fontStyle)
        assertEquals(7.0f, preset.textSizeSp, 0.001f)
        assertEquals(-1.0f, preset.lineSpacingDp, 0.001f)
        assertEquals(true, preset.boldText)
        assertEquals(2, preset.horizontalPaddingDp)
    }

    @Test
    fun enums_parseKnownIdsAndFallbackSafely() {
        assertEquals(PerfMonConfig.NetworkSpeedSide.RIGHT, PerfMonConfig.NetworkSpeedSide.fromId("right"))
        assertEquals(PerfMonConfig.NetworkSpeedSide.LEFT, PerfMonConfig.NetworkSpeedSide.fromId("unknown"))

        assertEquals(PerfMonConfig.FontStyle.MISANS, PerfMonConfig.FontStyle.fromId("misans"))
        assertEquals(PerfMonConfig.FontStyle.MONOSPACE, PerfMonConfig.FontStyle.fromId("monospace"))
        assertEquals(PerfMonConfig.FontStyle.FOLLOW_SPEED, PerfMonConfig.FontStyle.fromId("invalid"))
    }
}
