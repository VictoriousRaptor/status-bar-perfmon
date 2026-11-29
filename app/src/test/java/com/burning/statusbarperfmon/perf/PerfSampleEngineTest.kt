package com.burning.statusbarperfmon.perf

import com.burning.statusbarperfmon.model.PerfMonConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfSampleEngineTest {

    @Test
    fun collect_tripsCircuitBreakerForBinderAndDirectProcOnError_andRecoversAfterBackoff() {
        var nowMs = 1_000L
        var binderCalls = 0
        var directCalls = 0
        var amCalls = 0
        var binderAvailable = false

        val engine = PerfSampleEngine(
            queryBinder = { _, _ ->
                binderCalls++
                if (binderAvailable) {
                    PerfSampleEngine.BinderQueryResult(
                        PerfSampleEngine.BinderStatus.OK,
                        PerfSnapshot(30, 8_000_000L, 4_000_000L, ProcStatSampler.SOURCE_BINDER),
                    )
                } else {
                    PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED)
                }
            },
            queryDirectProc = { _, _ ->
                directCalls++
                ProcStatSampler.DirectSampleResult(
                    snapshot = PerfSnapshot(-1, 0L, 0L, ProcStatSampler.SOURCE_PROC),
                    cpuStatus = ProcStatSampler.CpuReadStatus.ERROR,
                    memReadable = false,
                )
            },
            queryActivityManagerRam = {
                amCalls++
                8_000_000L to 3_500_000L
            },
            backoffDurationMs = 60_000L,
            clockMs = { nowMs },
        )

        // First call: tries Binder (fails -> 60s backoff), tries direct /proc (error -> 60s backoff), uses AM
        val s1 = engine.collect(readCpu = true, readRam = true)
        assertEquals(1, binderCalls)
        assertEquals(1, directCalls)
        assertEquals(1, amCalls)
        assertEquals(ProcStatSampler.SOURCE_RAM_ONLY, s1.source)

        // Second call within 60s: goes straight to AM without touching Binder or /proc
        nowMs = 30_000L
        val s2 = engine.collect(readCpu = true, readRam = true)
        assertEquals(1, binderCalls)
        assertEquals(1, directCalls)
        assertEquals(2, amCalls)
        assertEquals(ProcStatSampler.SOURCE_RAM_ONLY, s2.source)

        // After 60s backoff expires: Binder recovers
        nowMs = 61_000L
        binderAvailable = true
        val s3 = engine.collect(readCpu = true, readRam = true)
        assertEquals(2, binderCalls)
        assertEquals(1, directCalls)
        assertEquals(2, amCalls)
        assertEquals(ProcStatSampler.SOURCE_BINDER, s3.source)
        assertEquals(30, s3.cpuPercent)
    }

    @Test
    fun collect_cpuOnlyPrimingDoesNotTripCircuitBreaker() {
        var binderCalls = 0
        val engine = PerfSampleEngine(
            queryBinder = { _, _ ->
                binderCalls++
                if (binderCalls == 1) {
                    PerfSampleEngine.BinderQueryResult(
                        PerfSampleEngine.BinderStatus.PRIMED,
                        PerfSnapshot(-1, 0L, 0L, ProcStatSampler.SOURCE_BINDER),
                    )
                } else {
                    PerfSampleEngine.BinderQueryResult(
                        PerfSampleEngine.BinderStatus.OK,
                        PerfSnapshot(18, 0L, 0L, ProcStatSampler.SOURCE_BINDER),
                    )
                }
            },
            queryDirectProc = { _, _ ->
                error("Should not fall back to direct proc on single prime")
            },
            queryActivityManagerRam = {
                error("Should not call AM on CPU-only mode")
            },
        )

        val first = engine.collect(readCpu = true, readRam = false)
        assertEquals(ProcStatSampler.SOURCE_BINDER, first.source)
        assertEquals(-1, first.cpuPercent)

        val second = engine.collect(readCpu = true, readRam = false)
        assertEquals(2, binderCalls)
        assertEquals(18, second.cpuPercent)
    }

    @Test
    fun shouldDispatch_deduplicatesIdenticalFormattedDisplayValues() {
        val engine = PerfSampleEngine(
            queryBinder = { _, _ -> PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED) },
            queryDirectProc = { _, _ ->
                ProcStatSampler.DirectSampleResult(
                    PerfSnapshot(-1, 0L, 0L, ProcStatSampler.SOURCE_PROC),
                    ProcStatSampler.CpuReadStatus.ERROR,
                    false,
                )
            },
            queryActivityManagerRam = { 0L to 0L },
        )

        val cfg = PerfMonConfig(ramFormat = PerfMonConfig.RamFormat.PERCENT)
        val snap1 = PerfSnapshot(24, 8_000_000L, 3_000_000L, ProcStatSampler.SOURCE_BINDER)
        assertTrue(engine.shouldDispatch(cfg, snap1))

        // Tiny RAM change that still rounds to 63% -> skipped
        val snapSameDisplay = PerfSnapshot(24, 8_000_000L, 2_990_000L, ProcStatSampler.SOURCE_BINDER)
        assertFalse(engine.shouldDispatch(cfg, snapSameDisplay))

        // CPU changes -> dispatched
        val snapCpuChanged = PerfSnapshot(25, 8_000_000L, 2_990_000L, ProcStatSampler.SOURCE_BINDER)
        assertTrue(engine.shouldDispatch(cfg, snapCpuChanged))

        // Config RAM format changes -> dispatched even with same snapshot
        val cfgGb = cfg.copy(ramFormat = PerfMonConfig.RamFormat.AVAILABLE_GB)
        assertTrue(engine.shouldDispatch(cfgGb, snapCpuChanged))
    }
}
