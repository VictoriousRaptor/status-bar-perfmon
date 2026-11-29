package com.burning.statusbarperfmon.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProcStatParserTest {

    @Test
    fun parseCpuLine_validLine_sumsIdleAndTotal() {
        val ticks = ProcStatParser.parseCpuLine("cpu  100 20 80 700 100 0 0 0 0 0")
        assertNotNull(ticks)
        assertEquals(800L, ticks!!.idle)
        assertEquals(1000L, ticks.total)
    }

    @Test
    fun parseCpuLine_invalidOrCoreSpecificLine_returnsNull() {
        assertNull(ProcStatParser.parseCpuLine("cpu0 10 20 30 40"))
        assertNull(ProcStatParser.parseCpuLine("intr 12345"))
        assertNull(ProcStatParser.parseCpuLine("cpu 10 abc 20 30"))
    }

    @Test
    fun computeCpuPercent_handlesFirstSampleNormalZeroAndFullLoad() {
        val t1 = CpuTicks(idle = 800L, total = 1000L)
        assertEquals(-1, ProcStatParser.computeCpuPercent(null, t1))

        val t2 = CpuTicks(idle = 875L, total = 1100L)
        // delta total=100, delta idle=75 -> busy=25%
        assertEquals(25, ProcStatParser.computeCpuPercent(t1, t2))

        val tZero = CpuTicks(idle = 875L, total = 1100L)
        assertEquals(-1, ProcStatParser.computeCpuPercent(t2, tZero))

        val tFull = CpuTicks(idle = 875L, total = 1200L)
        assertEquals(100, ProcStatParser.computeCpuPercent(tZero, tFull))

        val tIdle = CpuTicks(idle = 975L, total = 1300L)
        assertEquals(0, ProcStatParser.computeCpuPercent(tFull, tIdle))
    }

    @Test
    fun parseMemInfo_prefersMemAvailable() {
        val content = """
            MemTotal:        8000000 kB
            MemFree:          500000 kB
            MemAvailable:    3200000 kB
            Buffers:           50000 kB
            Cached:          2000000 kB
        """.trimIndent()
        val info = ProcStatParser.parseMemInfo(content)
        assertNotNull(info)
        assertEquals(8000000L, info!!.totalKb)
        assertEquals(3200000L, info.availableKb)
    }

    @Test
    fun parseMemInfo_fallsBackWithoutMemAvailable() {
        val content = """
            MemTotal:        8000000 kB
            MemFree:          500000 kB
            Buffers:           50000 kB
            Cached:          2000000 kB
        """.trimIndent()
        val info = ProcStatParser.parseMemInfo(content)
        assertNotNull(info)
        assertEquals(8000000L, info!!.totalKb)
        assertEquals(2550000L, info.availableKb)
    }
}
