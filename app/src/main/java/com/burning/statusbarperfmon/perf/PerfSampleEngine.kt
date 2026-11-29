package com.burning.statusbarperfmon.perf

import com.burning.statusbarperfmon.model.PerfMonConfig

/**
 * Coordinates 3-tier metric sampling (system_server Binder -> direct /proc -> ActivityManager RAM)
 * with 60s circuit-breaker backoff for unavailable paths and display-level deduplication.
 */
class PerfSampleEngine(
    private val queryBinder: (readCpu: Boolean, readRam: Boolean) -> BinderQueryResult,
    private val queryDirectProc: (readCpu: Boolean, readRam: Boolean) -> ProcStatSampler.DirectSampleResult,
    private val queryActivityManagerRam: () -> Pair<Long, Long>,
    private val backoffDurationMs: Long = DEFAULT_BACKOFF_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class BinderStatus {
        OK,
        PRIMED,
        FAILED,
    }

    data class BinderQueryResult(
        val status: BinderStatus,
        val snapshot: PerfSnapshot? = null,
    )

    private var binderBackoffUntilMs: Long = Long.MIN_VALUE
    private var consecutiveBinderPrimes: Int = 0
    private var directProcCpuBackoffUntilMs: Long = Long.MIN_VALUE
    private var directProcMemBackoffUntilMs: Long = Long.MIN_VALUE

    private var hasDispatched: Boolean = false
    private var lastDispatchedShowCpu: Boolean = false
    private var lastDispatchedShowRam: Boolean = false
    private var lastDispatchedRamFormat: PerfMonConfig.RamFormat = PerfMonConfig.RamFormat.PERCENT
    private var lastDispatchedCpuValue: String? = null
    private var lastDispatchedRamValue: String? = null

    fun collect(readCpu: Boolean, readRam: Boolean): PerfSnapshot {
        if (!readCpu && !readRam) {
            return PerfSnapshot(
                cpuPercent = -1,
                memTotalKb = 0L,
                memAvailKb = 0L,
                source = ProcStatSampler.SOURCE_RAM_ONLY,
            )
        }

        val now = clockMs()

        // 1. Primary path: system_server Binder bridge
        if (now >= binderBackoffUntilMs) {
            val binderResult = queryBinder(readCpu, readRam)
            when (binderResult.status) {
                BinderStatus.OK -> {
                    val snap = binderResult.snapshot
                    if (snap != null) {
                        binderBackoffUntilMs = Long.MIN_VALUE
                        consecutiveBinderPrimes = 0
                        return snap
                    }
                    binderBackoffUntilMs = now + backoffDurationMs
                }
                BinderStatus.PRIMED -> {
                    val snap = binderResult.snapshot
                    consecutiveBinderPrimes++
                    if (consecutiveBinderPrimes <= 1 && snap != null) {
                        return snap
                    }
                    binderBackoffUntilMs = now + backoffDurationMs
                }
                BinderStatus.FAILED -> {
                    consecutiveBinderPrimes = 0
                    binderBackoffUntilMs = now + backoffDurationMs
                }
            }
        }

        // 2. Fallback: direct /proc read (circuit-broken per file on SELinux / IO errors)
        val tryDirectCpu = readCpu && now >= directProcCpuBackoffUntilMs
        val tryDirectRam = readRam && now >= directProcMemBackoffUntilMs
        var directMemTotal = 0L
        var directMemAvail = 0L

        if (tryDirectCpu || tryDirectRam) {
            val directRes = queryDirectProc(tryDirectCpu, tryDirectRam)
            if (tryDirectCpu && directRes.cpuStatus == ProcStatSampler.CpuReadStatus.ERROR) {
                directProcCpuBackoffUntilMs = now + backoffDurationMs
            }
            if (tryDirectRam && !directRes.memReadable) {
                directProcMemBackoffUntilMs = now + backoffDurationMs
            }

            if (directRes.snapshot.memTotalKb > 0L) {
                directMemTotal = directRes.snapshot.memTotalKb
                directMemAvail = directRes.snapshot.memAvailKb
            }

            val cpuReadable = tryDirectCpu &&
                (directRes.cpuStatus == ProcStatSampler.CpuReadStatus.OK ||
                    directRes.cpuStatus == ProcStatSampler.CpuReadStatus.PRIMED)
            if (cpuReadable) {
                if (!readRam || directMemTotal > 0L) {
                    return directRes.snapshot
                }
                val amMem = queryActivityManagerRam()
                return PerfSnapshot(
                    cpuPercent = directRes.snapshot.cpuPercent,
                    memTotalKb = amMem.first,
                    memAvailKb = amMem.second,
                    source = ProcStatSampler.SOURCE_PROC,
                )
            }
        }

        // 3. Guaranteed RAM fallback via ActivityManager
        var memTotal = directMemTotal
        var memAvail = directMemAvail
        if (readRam && memTotal <= 0L) {
            val amMem = queryActivityManagerRam()
            memTotal = amMem.first
            memAvail = amMem.second
        }
        return PerfSnapshot(
            cpuPercent = -1,
            memTotalKb = memTotal,
            memAvailKb = memAvail,
            source = ProcStatSampler.SOURCE_RAM_ONLY,
        )
    }

    fun shouldDispatch(config: PerfMonConfig, snapshot: PerfSnapshot): Boolean {
        val cpuVal = if (config.showCpu) PerfFormatter.formatCpuValue(snapshot.cpuPercent) else null
        val ramVal = if (config.showRam) {
            PerfFormatter.formatRamValue(config, snapshot.memTotalKb, snapshot.memAvailKb)
        } else {
            null
        }
        if (hasDispatched &&
            lastDispatchedShowCpu == config.showCpu &&
            lastDispatchedShowRam == config.showRam &&
            lastDispatchedRamFormat == config.ramFormat &&
            lastDispatchedCpuValue == cpuVal &&
            lastDispatchedRamValue == ramVal
        ) {
            return false
        }
        hasDispatched = true
        lastDispatchedShowCpu = config.showCpu
        lastDispatchedShowRam = config.showRam
        lastDispatchedRamFormat = config.ramFormat
        lastDispatchedCpuValue = cpuVal
        lastDispatchedRamValue = ramVal
        return true
    }

    fun invalidateDispatchCache() {
        hasDispatched = false
    }

    companion object {
        const val DEFAULT_BACKOFF_MS = 60_000L
    }
}
