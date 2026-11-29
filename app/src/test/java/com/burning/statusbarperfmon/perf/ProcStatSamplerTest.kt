package com.burning.statusbarperfmon.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProcStatSamplerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun readDetailedFromProc_parsesTempFilesAndEarlyExitsLongMeminfo() {
        val statFile = tempFolder.newFile("stat")
        val memFile = tempFolder.newFile("meminfo")

        statFile.writeText("cpu  100 20 80 700 100 0 0 0 0 0\nintr 999\n")

        val memLines = buildString {
            appendLine("MemTotal:        8000000 kB")
            appendLine("MemFree:          500000 kB")
            appendLine("MemAvailable:    3200000 kB")
            for (i in 1..65) {
                appendLine("ExtraMetric$i:    ${i * 100} kB")
            }
        }
        memFile.writeText(memLines)

        var nowMs = 1000L
        val sampler = ProcStatSampler(
            statFilePath = statFile.absolutePath,
            memInfoFilePath = memFile.absolutePath,
            minSampleIntervalMs = 150L,
            clockMs = { nowMs },
        )

        val first = sampler.readDetailedFromProc()
        assertEquals(ProcStatSampler.CpuReadStatus.PRIMED, first.cpuStatus)
        assertEquals(-1, first.snapshot.cpuPercent)
        assertTrue(first.memReadable)
        assertEquals(8000000L, first.snapshot.memTotalKb)
        assertEquals(3200000L, first.snapshot.memAvailKb)

        // Advance time & update ticks: delta total=100, idle=75 -> 25%
        nowMs = 1200L
        statFile.writeText("cpu  125 20 80 775 100 0 0 0 0 0\n")
        val second = sampler.readDetailedFromProc()
        assertEquals(ProcStatSampler.CpuReadStatus.OK, second.cpuStatus)
        assertEquals(25, second.snapshot.cpuPercent)
    }

    @Test
    fun parseMemInfoFromStream_handlesChunkBoundaryAndFallback() {
        val memFile = tempFolder.newFile("meminfo_fallback")
        val padding = buildString {
            for (i in 1..40) {
                appendLine("PaddingFieldLongName$i:     12345 kB")
            }
        }
        // Place MemTotal + fallback fields across >1024 bytes boundary without MemAvailable
        memFile.writeText(
            padding +
                "MemTotal:        8000000 kB\n" +
                "MemFree:          500000 kB\n" +
                "Buffers:           50000 kB\n" +
                "Cached:          2000000 kB\n",
        )

        val sampler = ProcStatSampler(
            statFilePath = File(tempFolder.root, "missing_stat").absolutePath,
            memInfoFilePath = memFile.absolutePath,
            minSampleIntervalMs = 0L,
        )
        val res = sampler.readDetailedFromProc(readCpu = false, readRam = true)
        assertTrue(res.memReadable)
        assertEquals(8000000L, res.snapshot.memTotalKb)
        assertEquals(2550000L, res.snapshot.memAvailKb)
    }

    @Test
    fun readDetailedFromProc_selectiveFlagsAndMinIntervalThrottle() {
        val statFile = tempFolder.newFile("stat_throttle")
        val memFile = tempFolder.newFile("meminfo_throttle")
        statFile.writeText("cpu  100 0 0 900 0\n")
        memFile.writeText("MemTotal: 4000000 kB\nMemAvailable: 2000000 kB\n")

        var nowMs = 1000L
        val sampler = ProcStatSampler(
            statFilePath = statFile.absolutePath,
            memInfoFilePath = memFile.absolutePath,
            minSampleIntervalMs = 150L,
            clockMs = { nowMs },
        )

        // Prime CPU
        sampler.readDetailedFromProc(readCpu = true, readRam = false)
        nowMs = 1200L
        statFile.writeText("cpu  150 0 0 950 0\n")
        val cpuOnly = sampler.readDetailedFromProc(readCpu = true, readRam = false)
        assertEquals(50, cpuOnly.snapshot.cpuPercent)
        assertEquals(0L, cpuOnly.snapshot.memTotalKb)

        // Burst within 150ms: returns cached 50% without reading changed file
        nowMs = 1250L
        statFile.writeText("cpu  250 0 0 950 0\n")
        val throttled = sampler.readDetailedFromProc(readCpu = true, readRam = false)
        assertEquals(50, throttled.snapshot.cpuPercent)

        // After >=150ms: reads updated file (delta total=100, idle=0 -> 100%)
        nowMs = 1360L
        val refreshed = sampler.readDetailedFromProc(readCpu = true, readRam = false)
        assertEquals(100, refreshed.snapshot.cpuPercent)

        // RAM only skips CPU
        val ramOnly = sampler.readDetailedFromProc(readCpu = false, readRam = true)
        assertEquals(-1, ramOnly.snapshot.cpuPercent)
        assertEquals(4000000L, ramOnly.snapshot.memTotalKb)
    }

    @Test
    fun readDetailedFromProc_missingFilesReportError() {
        val missingStat = File(tempFolder.root, "no_stat")
        val missingMem = File(tempFolder.root, "no_mem")
        val sampler = ProcStatSampler(
            statFilePath = missingStat.absolutePath,
            memInfoFilePath = missingMem.absolutePath,
            minSampleIntervalMs = 0L,
        )
        val res = sampler.readDetailedFromProc()
        assertEquals(ProcStatSampler.CpuReadStatus.ERROR, res.cpuStatus)
        assertFalse(res.memReadable)
        assertEquals(-1, res.snapshot.cpuPercent)
        assertEquals(0L, res.snapshot.memTotalKb)
    }
}
