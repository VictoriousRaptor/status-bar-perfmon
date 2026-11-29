package com.burning.statusbarperfmon.perf

import com.burning.statusbarperfmon.model.PerfMonConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PerfFormatterTest {

    private val sampleSnapshot = PerfSnapshot(
        cpuPercent = 24,
        memTotalKb = 8L * 1024L * 1024L,
        memAvailKb = 3L * 1024L * 1024L,
        source = ProcStatSampler.SOURCE_BINDER,
    )

    @Test
    fun format_twoLinePercentFull() {
        val cfg = PerfMonConfig(
            layoutMode = PerfMonConfig.LayoutMode.TWO_LINE,
            ramFormat = PerfMonConfig.RamFormat.PERCENT,
            labelStyle = PerfMonConfig.LabelStyle.FULL,
        )
        val out = PerfFormatter.format(cfg, sampleSnapshot)
        assertEquals("CPU 24%", out.topLine)
        assertEquals("RAM 63%", out.bottomLine)
    }

    @Test
    fun format_oneLineUsedTotalShort() {
        val cfg = PerfMonConfig(
            layoutMode = PerfMonConfig.LayoutMode.ONE_LINE,
            ramFormat = PerfMonConfig.RamFormat.USED_TOTAL_GB,
            labelStyle = PerfMonConfig.LabelStyle.SHORT,
        )
        val out = PerfFormatter.format(cfg, sampleSnapshot)
        assertEquals("C 24% M 5.0/8.0G", out.topLine)
        assertNull(out.bottomLine)
    }

    @Test
    fun format_availableGbAndUnavailableCpu() {
        val cfg = PerfMonConfig(
            layoutMode = PerfMonConfig.LayoutMode.TWO_LINE,
            ramFormat = PerfMonConfig.RamFormat.AVAILABLE_GB,
            labelStyle = PerfMonConfig.LabelStyle.FULL,
        )
        val unavailableSnap = sampleSnapshot.copy(cpuPercent = -1)
        val out = PerfFormatter.format(cfg, unavailableSnap)
        assertEquals("CPU --%", out.topLine)
        assertEquals("RAM 3.0G", out.bottomLine)
    }

    @Test
    fun format_singleMetricToggleRendersSingleLine() {
        val cpuOnly = PerfMonConfig(showCpu = true, showRam = false, layoutMode = PerfMonConfig.LayoutMode.TWO_LINE)
        val outCpu = PerfFormatter.format(cpuOnly, sampleSnapshot)
        assertEquals("CPU 24%", outCpu.topLine)
        assertNull(outCpu.bottomLine)

        val ramOnly = PerfMonConfig(showCpu = false, showRam = true, layoutMode = PerfMonConfig.LayoutMode.TWO_LINE)
        val outRam = PerfFormatter.format(ramOnly, sampleSnapshot)
        assertEquals("RAM 63%", outRam.topLine)
        assertNull(outRam.bottomLine)
    }

    @Test
    fun formatParts_separatesLabelAndValueForFixedColumnAlignment() {
        val cfgFull = PerfMonConfig(
            labelStyle = PerfMonConfig.LabelStyle.FULL,
            ramFormat = PerfMonConfig.RamFormat.PERCENT,
        )
        val singleDigit = PerfFormatter.formatParts(cfgFull, sampleSnapshot.copy(cpuPercent = 7))
        assertNotNull(singleDigit.cpu)
        assertEquals("CPU", singleDigit.cpu!!.label)
        assertEquals("7%", singleDigit.cpu!!.value)
        assertEquals("RAM", singleDigit.ram!!.label)
        assertEquals("63%", singleDigit.ram!!.value)

        val hundred = PerfFormatter.formatParts(cfgFull, sampleSnapshot.copy(cpuPercent = 100))
        assertEquals("100%", hundred.cpu!!.value)

        val cfgShort = PerfMonConfig(
            labelStyle = PerfMonConfig.LabelStyle.SHORT,
            ramFormat = PerfMonConfig.RamFormat.USED_TOTAL_GB,
        )
        val shortParts = PerfFormatter.formatParts(cfgShort, sampleSnapshot.copy(cpuPercent = -1))
        assertEquals("C", shortParts.cpu!!.label)
        assertEquals("--%", shortParts.cpu!!.value)
        assertEquals("M", shortParts.ram!!.label)
        assertEquals("5.0/8.0G", shortParts.ram!!.value)
    }

    @Test
    fun valueWidthTemplate_matchesMaxFormattedWidthPerMode() {
        val percentCfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.PERCENT)
        assertEquals("100%", PerfFormatter.valueWidthTemplate(percentCfg, isCpu = true))
        assertEquals("100%", PerfFormatter.valueWidthTemplate(percentCfg, isCpu = false))

        val usedTotalCfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.USED_TOTAL_GB)
        assertEquals("00.0/00.0G", PerfFormatter.valueWidthTemplate(usedTotalCfg, isCpu = false))

        val availCfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.AVAILABLE_GB)
        assertEquals("00.0G", PerfFormatter.valueWidthTemplate(availCfg, isCpu = false))
    }

    @Test
    fun formatCpuValue_reusesPreallocatedPercentStrings() {
        for (pct in 0..100) {
            val first = PerfFormatter.formatCpuValue(pct)
            val second = PerfFormatter.formatCpuValue(pct)
            assertEquals("$pct%", first)
            assertSame(first, second)
        }
        assertEquals("--%", PerfFormatter.formatCpuValue(-1))
        assertEquals("--%", PerfFormatter.formatCpuValue(101))
    }

    @Test
    fun formatRamValue_gbFormattingEdgeCases() {
        val usedTotalCfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.USED_TOTAL_GB)
        val availCfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.AVAILABLE_GB)

        assertEquals("--%", PerfFormatter.formatRamValue(usedTotalCfg, 0L, 0L))
        assertEquals("--%", PerfFormatter.formatRamValue(availCfg, -1L, 0L))

        val total16G = 16L * 1024L * 1024L
        val availZero = 0L
        assertEquals("16.0/16.0G", PerfFormatter.formatRamValue(usedTotalCfg, total16G, availZero))
        assertEquals("0.0G", PerfFormatter.formatRamValue(availCfg, total16G, availZero))

        // 11.96 GiB -> rounds to 12.0G
        val kb1196 = (11.96 * 1024.0 * 1024.0).toLong()
        assertEquals("12.0G", PerfFormatter.formatRamValue(availCfg, total16G, kb1196))
    }
}
