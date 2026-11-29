package com.burning.statusbarperfmon.perf

import java.io.File
import kotlin.math.roundToInt

data class CpuTicks(
    val idle: Long,
    val total: Long,
)

data class MemInfo(
    val totalKb: Long,
    val availableKb: Long,
)

data class PerfSnapshot(
    val cpuPercent: Int,
    val memTotalKb: Long,
    val memAvailKb: Long,
    val source: String,
)

/**
 * Pure parser for /proc/stat and /proc/meminfo.
 */
object ProcStatParser {

    private val WHITESPACE = Regex("\\s+")

    fun parseCpuLine(line: String): CpuTicks? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("cpu")) return null
        val parts = trimmed.split(WHITESPACE)
        if (parts.size < 5 || parts[0] != "cpu") return null

        var total = 0L
        var idle = 0L
        for (index in 1 until parts.size) {
            val value = parts[index].toLongOrNull() ?: return null
            if (value < 0L) return null
            total += value
            // Field 4 (1-based index 4) is idle; field 5 (index 5) is iowait.
            if (index == 4 || index == 5) {
                idle += value
            }
        }
        return CpuTicks(idle = idle, total = total)
    }

    fun computeCpuPercent(prev: CpuTicks?, curr: CpuTicks): Int {
        if (prev == null) return -1
        val totalDelta = curr.total - prev.total
        if (totalDelta <= 0L) return -1
        val idleDelta = (curr.idle - prev.idle).coerceIn(0L, totalDelta)
        val busyDelta = (totalDelta - idleDelta).coerceAtLeast(0L)
        return ((busyDelta * 100.0) / totalDelta).roundToInt().coerceIn(0, 100)
    }

    fun parseMemInfo(content: String): MemInfo? {
        var totalKb = -1L
        var availableKb = -1L
        var freeKb = 0L
        var buffersKb = 0L
        var cachedKb = 0L

        content.lineSequence().forEach { line ->
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) return@forEach
            val key = line.substring(0, colonIdx).trim()
            val valuePart = line.substring(colonIdx + 1).trim()
            val valueStr = valuePart.split(WHITESPACE).firstOrNull() ?: return@forEach
            val valueKb = valueStr.toLongOrNull() ?: return@forEach
            when (key) {
                "MemTotal" -> totalKb = valueKb
                "MemAvailable" -> availableKb = valueKb
                "MemFree" -> freeKb = valueKb
                "Buffers" -> buffersKb = valueKb
                "Cached" -> cachedKb = valueKb
            }
        }

        if (totalKb <= 0L) return null
        val resolvedAvail = if (availableKb >= 0L) {
            availableKb
        } else {
            (freeKb + buffersKb + cachedKb).coerceAtLeast(0L)
        }
        return MemInfo(
            totalKb = totalKb,
            availableKb = resolvedAvail.coerceIn(0L, totalKb),
        )
    }
}

/**
 * Thread-safe /proc/stat & /proc/meminfo reader that tracks previous CPU tick deltas.
 */
class ProcStatSampler(
    private val statFilePath: String = "/proc/stat",
    private val memInfoFilePath: String = "/proc/meminfo",
) {
    private val lock = Any()
    private var lastCpuTicks: CpuTicks? = null

    fun readCpuOnly(): Int {
        val firstLine = File(statFilePath).bufferedReader().use { it.readLine() } ?: return -1
        val curr = ProcStatParser.parseCpuLine(firstLine) ?: return -1
        synchronized(lock) {
            val prev = lastCpuTicks
            lastCpuTicks = curr
            return ProcStatParser.computeCpuPercent(prev, curr)
        }
    }

    fun readSnapshotFromProc(source: String = SOURCE_PROC): PerfSnapshot {
        val cpuPercent = try {
            readCpuOnly()
        } catch (_: Throwable) {
            -1
        }
        val memInfo = try {
            ProcStatParser.parseMemInfo(File(memInfoFilePath).readText())
        } catch (_: Throwable) {
            null
        }
        return PerfSnapshot(
            cpuPercent = cpuPercent,
            memTotalKb = memInfo?.totalKb ?: 0L,
            memAvailKb = memInfo?.availableKb ?: 0L,
            source = source,
        )
    }

    companion object {
        const val SOURCE_PROC = "direct_proc_stat"
        const val SOURCE_BINDER = "system_server_binder"
        const val SOURCE_RAM_ONLY = "ram_only"
    }
}
