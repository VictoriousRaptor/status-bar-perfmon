package com.burning.statusbarperfmon.perf

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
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
 * Pure zero-allocation parser for /proc/stat and /proc/meminfo.
 */
object ProcStatParser {

    fun parseCpuLine(line: String): CpuTicks? {
        val len = line.length
        var i = 0
        while (i < len && line[i] <= ' ') i++
        if (i + 3 >= len) return null
        if (line[i] != 'c' || line[i + 1] != 'p' || line[i + 2] != 'u') return null
        i += 3
        if (line[i] > ' ') return null

        var total = 0L
        var idle = 0L
        var fieldCount = 0

        while (i < len) {
            while (i < len && line[i] <= ' ') i++
            if (i >= len) break
            var value = 0L
            var hasDigit = false
            while (i < len) {
                val ch = line[i]
                if (ch <= ' ') break
                if (ch !in '0'..'9') return null
                value = value * 10L + (ch.code - '0'.code)
                hasDigit = true
                i++
            }
            if (!hasDigit) return null
            fieldCount++
            total += value
            // Field 4 (1-based index 4) is idle; field 5 (index 5) is iowait.
            if (fieldCount == 4 || fieldCount == 5) {
                idle += value
            }
        }
        return if (fieldCount >= 4) CpuTicks(idle = idle, total = total) else null
    }

    fun parseCpuBytes(buf: ByteArray, length: Int): CpuTicks? {
        val limit = length.coerceAtMost(buf.size)
        var lineEnd = 0
        while (lineEnd < limit && buf[lineEnd] != '\n'.code.toByte()) {
            lineEnd++
        }
        var i = 0
        while (i < lineEnd && (buf[i].toInt() and 0xFF) <= 32) i++
        if (i + 3 >= lineEnd) return null
        if (buf[i] != 'c'.code.toByte() ||
            buf[i + 1] != 'p'.code.toByte() ||
            buf[i + 2] != 'u'.code.toByte()
        ) {
            return null
        }
        i += 3
        if ((buf[i].toInt() and 0xFF) > 32) return null

        var total = 0L
        var idle = 0L
        var fieldCount = 0

        while (i < lineEnd) {
            while (i < lineEnd && (buf[i].toInt() and 0xFF) <= 32) i++
            if (i >= lineEnd) break
            var value = 0L
            var hasDigit = false
            while (i < lineEnd) {
                val b = buf[i].toInt() and 0xFF
                if (b <= 32) break
                if (b !in 48..57) return null
                value = value * 10L + (b - 48)
                hasDigit = true
                i++
            }
            if (!hasDigit) return null
            fieldCount++
            total += value
            // Field 4 (1-based index 4) is idle; field 5 (index 5) is iowait.
            if (fieldCount == 4 || fieldCount == 5) {
                idle += value
            }
        }
        return if (fieldCount >= 4) CpuTicks(idle = idle, total = total) else null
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

        val len = content.length
        var lineStart = 0
        while (lineStart < len) {
            var lineEnd = content.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = len

            var colonIdx = -1
            for (i in lineStart until lineEnd) {
                if (content[i] == ':') {
                    colonIdx = i
                    break
                }
            }
            if (colonIdx > lineStart) {
                var keyStart = lineStart
                var keyEnd = colonIdx
                while (keyStart < keyEnd && content[keyStart] <= ' ') keyStart++
                while (keyEnd > keyStart && content[keyEnd - 1] <= ' ') keyEnd--

                val keyKind = matchMemKey(content, keyStart, keyEnd)
                if (keyKind != MEM_KEY_OTHER) {
                    val valueKb = parseFirstLong(content, colonIdx + 1, lineEnd)
                    if (valueKb >= 0L) {
                        when (keyKind) {
                            MEM_KEY_TOTAL -> totalKb = valueKb
                            MEM_KEY_AVAILABLE -> availableKb = valueKb
                            MEM_KEY_FREE -> freeKb = valueKb
                            MEM_KEY_BUFFERS -> buffersKb = valueKb
                            MEM_KEY_CACHED -> cachedKb = valueKb
                        }
                        if (totalKb > 0L && availableKb >= 0L) {
                            break
                        }
                    }
                }
            }
            lineStart = lineEnd + 1
        }

        return finalizeMemInfo(totalKb, availableKb, freeKb, buffersKb, cachedKb)
    }

    fun parseMemInfoFromStream(input: InputStream, buf: ByteArray): MemInfo? {
        var totalKb = -1L
        var availableKb = -1L
        var freeKb = 0L
        var buffersKb = 0L
        var cachedKb = 0L

        var carry = 0
        while (true) {
            val read = input.read(buf, carry, buf.size - carry)
            if (read <= 0) break
            val totalLen = carry + read
            var lineStart = 0
            var i = 0
            while (i < totalLen) {
                if (buf[i] == '\n'.code.toByte()) {
                    val parsed = parseMemInfoLineBytes(buf, lineStart, i)
                    if (parsed != MEM_KEY_OTHER) {
                        val valueKb = parseFirstLongBytes(buf, findColon(buf, lineStart, i) + 1, i)
                        if (valueKb >= 0L) {
                            when (parsed) {
                                MEM_KEY_TOTAL -> totalKb = valueKb
                                MEM_KEY_AVAILABLE -> availableKb = valueKb
                                MEM_KEY_FREE -> freeKb = valueKb
                                MEM_KEY_BUFFERS -> buffersKb = valueKb
                                MEM_KEY_CACHED -> cachedKb = valueKb
                            }
                            if (totalKb > 0L && availableKb >= 0L) {
                                return finalizeMemInfo(totalKb, availableKb, freeKb, buffersKb, cachedKb)
                            }
                        }
                    }
                    lineStart = i + 1
                }
                i++
            }
            carry = totalLen - lineStart
            if (carry == buf.size) {
                // Unusually long line without newline: skip remainder of this oversized line
                carry = 0
            } else if (carry > 0 && lineStart > 0) {
                System.arraycopy(buf, lineStart, buf, 0, carry)
            }
        }

        if (carry > 0) {
            val parsed = parseMemInfoLineBytes(buf, 0, carry)
            if (parsed != MEM_KEY_OTHER) {
                val valueKb = parseFirstLongBytes(buf, findColon(buf, 0, carry) + 1, carry)
                if (valueKb >= 0L) {
                    when (parsed) {
                        MEM_KEY_TOTAL -> totalKb = valueKb
                        MEM_KEY_AVAILABLE -> availableKb = valueKb
                        MEM_KEY_FREE -> freeKb = valueKb
                        MEM_KEY_BUFFERS -> buffersKb = valueKb
                        MEM_KEY_CACHED -> cachedKb = valueKb
                    }
                }
            }
        }

        return finalizeMemInfo(totalKb, availableKb, freeKb, buffersKb, cachedKb)
    }

    private fun finalizeMemInfo(
        totalKb: Long,
        availableKb: Long,
        freeKb: Long,
        buffersKb: Long,
        cachedKb: Long,
    ): MemInfo? {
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

    private const val MEM_KEY_OTHER = 0
    private const val MEM_KEY_TOTAL = 1
    private const val MEM_KEY_AVAILABLE = 2
    private const val MEM_KEY_FREE = 3
    private const val MEM_KEY_BUFFERS = 4
    private const val MEM_KEY_CACHED = 5

    private fun matchMemKey(s: String, start: Int, end: Int): Int {
        return when (end - start) {
            6 -> if (matchesAscii(s, start, "Cached")) MEM_KEY_CACHED else MEM_KEY_OTHER
            7 -> when {
                matchesAscii(s, start, "MemFree") -> MEM_KEY_FREE
                matchesAscii(s, start, "Buffers") -> MEM_KEY_BUFFERS
                else -> MEM_KEY_OTHER
            }
            8 -> if (matchesAscii(s, start, "MemTotal")) MEM_KEY_TOTAL else MEM_KEY_OTHER
            12 -> if (matchesAscii(s, start, "MemAvailable")) MEM_KEY_AVAILABLE else MEM_KEY_OTHER
            else -> MEM_KEY_OTHER
        }
    }

    private fun matchesAscii(s: String, start: Int, expected: String): Boolean {
        for (i in expected.indices) {
            if (s[start + i] != expected[i]) return false
        }
        return true
    }

    private fun parseFirstLong(s: String, start: Int, end: Int): Long {
        var i = start
        while (i < end && s[i] <= ' ') i++
        if (i >= end) return -1L
        var value = 0L
        var hasDigit = false
        while (i < end) {
            val ch = s[i]
            if (ch <= ' ') break
            if (ch !in '0'..'9') return -1L
            value = value * 10L + (ch.code - '0'.code)
            hasDigit = true
            i++
        }
        return if (hasDigit) value else -1L
    }

    private fun findColon(buf: ByteArray, start: Int, end: Int): Int {
        for (i in start until end) {
            if (buf[i] == ':'.code.toByte()) return i
        }
        return -1
    }

    private fun parseMemInfoLineBytes(buf: ByteArray, start: Int, end: Int): Int {
        val colonIdx = findColon(buf, start, end)
        if (colonIdx <= start) return MEM_KEY_OTHER
        var keyStart = start
        var keyEnd = colonIdx
        while (keyStart < keyEnd && (buf[keyStart].toInt() and 0xFF) <= 32) keyStart++
        while (keyEnd > keyStart && (buf[keyEnd - 1].toInt() and 0xFF) <= 32) keyEnd--
        return when (keyEnd - keyStart) {
            6 -> if (matchesAsciiBytes(buf, keyStart, "Cached")) MEM_KEY_CACHED else MEM_KEY_OTHER
            7 -> when {
                matchesAsciiBytes(buf, keyStart, "MemFree") -> MEM_KEY_FREE
                matchesAsciiBytes(buf, keyStart, "Buffers") -> MEM_KEY_BUFFERS
                else -> MEM_KEY_OTHER
            }
            8 -> if (matchesAsciiBytes(buf, keyStart, "MemTotal")) MEM_KEY_TOTAL else MEM_KEY_OTHER
            12 -> if (matchesAsciiBytes(buf, keyStart, "MemAvailable")) MEM_KEY_AVAILABLE else MEM_KEY_OTHER
            else -> MEM_KEY_OTHER
        }
    }

    private fun matchesAsciiBytes(buf: ByteArray, start: Int, expected: String): Boolean {
        for (i in expected.indices) {
            if ((buf[start + i].toInt() and 0xFF) != expected[i].code) return false
        }
        return true
    }

    private fun parseFirstLongBytes(buf: ByteArray, start: Int, end: Int): Long {
        if (start <= 0 || start >= end) return -1L
        var i = start
        while (i < end && (buf[i].toInt() and 0xFF) <= 32) i++
        if (i >= end) return -1L
        var value = 0L
        var hasDigit = false
        while (i < end) {
            val b = buf[i].toInt() and 0xFF
            if (b <= 32) break
            if (b !in 48..57) return -1L
            value = value * 10L + (b - 48)
            hasDigit = true
            i++
        }
        return if (hasDigit) value else -1L
    }
}

/**
 * Thread-safe /proc/stat & /proc/meminfo reader that tracks previous CPU tick deltas,
 * reuses fixed small byte buffers, and throttles burst samples.
 */
class ProcStatSampler(
    private val statFilePath: String = "/proc/stat",
    private val memInfoFilePath: String = "/proc/meminfo",
    private val minSampleIntervalMs: Long = DEFAULT_MIN_SAMPLE_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class CpuReadStatus {
        OK,
        PRIMED,
        ERROR,
    }

    data class DirectSampleResult(
        val snapshot: PerfSnapshot,
        val cpuStatus: CpuReadStatus,
        val memReadable: Boolean,
    )

    private val lock = Any()
    private val statFile = File(statFilePath)
    private val memInfoFile = File(memInfoFilePath)
    private val cpuBuf = ByteArray(256)
    private val memBuf = ByteArray(1024)

    private var lastCpuTicks: CpuTicks? = null
    private var lastCpuPercent: Int = -1
    private var lastCpuSampleMs: Long = Long.MIN_VALUE

    private var lastMemInfo: MemInfo? = null
    private var lastMemSampleMs: Long = Long.MIN_VALUE

    fun readCpuOnly(): Int {
        synchronized(lock) {
            return readCpuLocked(clockMs()).first
        }
    }

    fun readSnapshotFromProc(
        source: String = SOURCE_PROC,
        readCpu: Boolean = true,
        readRam: Boolean = true,
    ): PerfSnapshot = readDetailedFromProc(source, readCpu, readRam).snapshot

    fun readDetailedFromProc(
        source: String = SOURCE_PROC,
        readCpu: Boolean = true,
        readRam: Boolean = true,
    ): DirectSampleResult {
        synchronized(lock) {
            val now = clockMs()
            val (cpuPercent, cpuStatus) = if (readCpu) {
                readCpuLocked(now)
            } else {
                -1 to CpuReadStatus.OK
            }

            val (memInfo, memReadable) = if (readRam) {
                readMemLocked(now)
            } else {
                null to true
            }

            val snapshot = PerfSnapshot(
                cpuPercent = cpuPercent,
                memTotalKb = memInfo?.totalKb ?: 0L,
                memAvailKb = memInfo?.availableKb ?: 0L,
                source = source,
            )
            return DirectSampleResult(
                snapshot = snapshot,
                cpuStatus = cpuStatus,
                memReadable = memReadable,
            )
        }
    }

    private fun readCpuLocked(now: Long): Pair<Int, CpuReadStatus> {
        if (minSampleIntervalMs > 0L &&
            lastCpuPercent >= 0 &&
            lastCpuSampleMs != Long.MIN_VALUE &&
            (now - lastCpuSampleMs) < minSampleIntervalMs
        ) {
            return lastCpuPercent to CpuReadStatus.OK
        }

        val curr = try {
            FileInputStream(statFile).use { fis ->
                val read = fis.read(cpuBuf, 0, cpuBuf.size)
                if (read <= 0) null else ProcStatParser.parseCpuBytes(cpuBuf, read)
            }
        } catch (_: Throwable) {
            null
        } ?: return -1 to CpuReadStatus.ERROR

        val prev = lastCpuTicks
        lastCpuTicks = curr
        val pct = ProcStatParser.computeCpuPercent(prev, curr)
        if (pct >= 0) {
            lastCpuPercent = pct
            lastCpuSampleMs = now
            return pct to CpuReadStatus.OK
        }
        if (lastCpuPercent >= 0 &&
            lastCpuSampleMs != Long.MIN_VALUE &&
            (now - lastCpuSampleMs) < ANTI_FLICKER_WINDOW_MS
        ) {
            return lastCpuPercent to CpuReadStatus.OK
        }
        return -1 to CpuReadStatus.PRIMED
    }

    private fun readMemLocked(now: Long): Pair<MemInfo?, Boolean> {
        val cached = lastMemInfo
        if (minSampleIntervalMs > 0L &&
            cached != null &&
            lastMemSampleMs != Long.MIN_VALUE &&
            (now - lastMemSampleMs) < minSampleIntervalMs
        ) {
            return cached to true
        }

        val info = try {
            FileInputStream(memInfoFile).use { fis ->
                ProcStatParser.parseMemInfoFromStream(fis, memBuf)
            }
        } catch (_: Throwable) {
            null
        }
        return if (info != null) {
            lastMemInfo = info
            lastMemSampleMs = now
            info to true
        } else {
            null to false
        }
    }

    companion object {
        const val SOURCE_PROC = "direct_proc_stat"
        const val SOURCE_BINDER = "system_server_binder"
        const val SOURCE_RAM_ONLY = "ram_only"
        const val DEFAULT_MIN_SAMPLE_INTERVAL_MS = 150L
        private const val ANTI_FLICKER_WINDOW_MS = 1000L
    }
}
