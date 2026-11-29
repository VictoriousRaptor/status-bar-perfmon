package com.burning.statusbarperfmon.xposed

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.os.Process
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.perf.PerfSampleEngine
import com.burning.statusbarperfmon.perf.PerfSnapshot
import com.burning.statusbarperfmon.perf.ProcStatSampler
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Background sampler running inside SystemUI.
 * Uses system_server Binder bridge for /proc/stat + /proc/meminfo, falling back gracefully
 * to direct /proc read and ActivityManager.getMemoryInfo() with 60s circuit-breaker backoff.
 */
class PerfSampler(private val appContext: Context) {

    fun interface Listener {
        fun onSnapshot(snapshot: PerfSnapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerThread = HandlerThread("PerfMonSampler", Process.THREAD_PRIORITY_BACKGROUND).apply {
        start()
    }
    private val workerHandler = Handler(workerThread.looper)

    private val stateLock = Any()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val fallbackProcSampler = ProcStatSampler()
    private val reusableMemoryInfo = ActivityManager.MemoryInfo()

    private val activityManager: ActivityManager? by lazy {
        try {
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        } catch (_: Throwable) {
            null
        }
    }

    private val getServiceMethod: Method? by lazy {
        try {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getDeclaredMethod("getService", String::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    @Volatile
    private var cachedBinder: IBinder? = null

    private var currentConfig: PerfMonConfig = PerfMonConfig.DEFAULT
    private var intervalMs: Long = PerfMonConfig.DEFAULT.refreshIntervalMs
    private var active: Boolean = false
    private var screenOn: Boolean = true
    private var scheduled: Boolean = false

    @Volatile
    private var lastSnapshot: PerfSnapshot = PerfSnapshot(
        cpuPercent = -1,
        memTotalKb = 0L,
        memAvailKb = 0L,
        source = ProcStatSampler.SOURCE_RAM_ONLY,
    )

    private val engine = PerfSampleEngine(
        queryBinder = ::queryViaBinder,
        queryDirectProc = { readCpu, readRam ->
            fallbackProcSampler.readDetailedFromProc(
                source = ProcStatSampler.SOURCE_PROC,
                readCpu = readCpu,
                readRam = readRam,
            )
        },
        queryActivityManagerRam = ::readMemoryViaActivityManager,
    )

    private val sampleRunnable = object : Runnable {
        override fun run() {
            val cfgSnapshot: PerfMonConfig
            synchronized(stateLock) {
                scheduled = false
                if (!active || !screenOn || listeners.isEmpty()) return
                cfgSnapshot = currentConfig
            }

            val snapshot = engine.collect(cfgSnapshot.showCpu, cfgSnapshot.showRam)
            lastSnapshot = snapshot

            val shouldNotify = synchronized(stateLock) {
                engine.shouldDispatch(cfgSnapshot, snapshot)
            }
            if (shouldNotify) {
                mainHandler.post {
                    for (listener in listeners) {
                        listener.onSnapshot(snapshot)
                    }
                }
            }

            synchronized(stateLock) {
                if (active && screenOn && listeners.isNotEmpty() && !scheduled) {
                    scheduled = true
                    workerHandler.postDelayed(this, intervalMs)
                }
            }
        }
    }

    init {
        screenOn = try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive ?: true
        } catch (_: Throwable) {
            true
        }

        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            appContext.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        when (intent?.action) {
                            Intent.ACTION_SCREEN_OFF -> {
                                synchronized(stateLock) {
                                    screenOn = false
                                    stopPollingLocked()
                                }
                            }
                            Intent.ACTION_SCREEN_ON -> {
                                synchronized(stateLock) {
                                    screenOn = true
                                    evaluatePollingStateLocked(immediate = true)
                                }
                            }
                        }
                    }
                },
                filter,
                Context.RECEIVER_EXPORTED,
            )
        } catch (_: Throwable) {
            // Non-fatal: assume screen remains on if registration fails
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        val snap = lastSnapshot
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onSnapshot(snap)
        } else {
            mainHandler.post { listener.onSnapshot(snap) }
        }
        synchronized(stateLock) {
            evaluatePollingStateLocked(immediate = true)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            synchronized(stateLock) {
                evaluatePollingStateLocked(immediate = false)
            }
        }
    }

    fun setActive(isActive: Boolean) {
        synchronized(stateLock) {
            if (active == isActive) return
            active = isActive
            evaluatePollingStateLocked(immediate = isActive)
        }
    }

    fun updateInterval(newIntervalMs: Long) {
        val clamped = newIntervalMs.coerceIn(500L, 5000L)
        synchronized(stateLock) {
            if (intervalMs == clamped) return
            intervalMs = clamped
            if (active && screenOn && listeners.isNotEmpty()) {
                stopPollingLocked()
                evaluatePollingStateLocked(immediate = true)
            }
        }
    }

    fun updateConfig(config: PerfMonConfig) {
        val clampedInterval = config.refreshIntervalMs.coerceIn(500L, 5000L)
        synchronized(stateLock) {
            val prev = currentConfig
            currentConfig = config
            val intervalChanged = intervalMs != clampedInterval
            intervalMs = clampedInterval
            if (prev.showCpu != config.showCpu ||
                prev.showRam != config.showRam ||
                prev.ramFormat != config.ramFormat
            ) {
                engine.invalidateDispatchCache()
            }
            if (intervalChanged && active && screenOn && listeners.isNotEmpty()) {
                stopPollingLocked()
                evaluatePollingStateLocked(immediate = true)
            }
        }
    }

    fun getLastSnapshot(): PerfSnapshot = lastSnapshot

    fun triggerImmediateSample() {
        synchronized(stateLock) {
            if (!active || !screenOn || listeners.isEmpty()) return
            workerHandler.removeCallbacks(sampleRunnable)
            scheduled = true
            workerHandler.post(sampleRunnable)
        }
    }

    private fun evaluatePollingStateLocked(immediate: Boolean) {
        if (active && screenOn && listeners.isNotEmpty()) {
            if (!scheduled) {
                scheduled = true
                workerHandler.postDelayed(sampleRunnable, if (immediate) 0L else intervalMs)
            }
        } else {
            stopPollingLocked()
        }
    }

    private fun stopPollingLocked() {
        scheduled = false
        workerHandler.removeCallbacks(sampleRunnable)
    }

    private fun queryViaBinder(readCpu: Boolean, readRam: Boolean): PerfSampleEngine.BinderQueryResult {
        val binder = getStatusBarBinder()
            ?: return PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(PerfBridgeProtocol.INTERFACE_DESCRIPTOR)
            val flags = (if (readCpu) PerfBridgeProtocol.FLAG_READ_CPU else 0) or
                (if (readRam) PerfBridgeProtocol.FLAG_READ_RAM else 0)
            data.writeInt(flags)

            val handled = binder.transact(PerfBridgeProtocol.TRANSACTION_GET_PERF, data, reply, 0)
            if (!handled) {
                PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED)
            } else {
                reply.readException()
                val cpu = reply.readInt()
                val memTotalKb = reply.readLong()
                val memAvailKb = reply.readLong()
                if ((readCpu && cpu >= 0) || (readRam && memTotalKb > 0L)) {
                    PerfSampleEngine.BinderQueryResult(
                        status = PerfSampleEngine.BinderStatus.OK,
                        snapshot = PerfSnapshot(
                            cpuPercent = cpu,
                            memTotalKb = memTotalKb,
                            memAvailKb = memAvailKb,
                            source = ProcStatSampler.SOURCE_BINDER,
                        ),
                    )
                } else if (readCpu && !readRam && cpu < 0) {
                    PerfSampleEngine.BinderQueryResult(
                        status = PerfSampleEngine.BinderStatus.PRIMED,
                        snapshot = PerfSnapshot(
                            cpuPercent = -1,
                            memTotalKb = 0L,
                            memAvailKb = 0L,
                            source = ProcStatSampler.SOURCE_BINDER,
                        ),
                    )
                } else {
                    PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED)
                }
            }
        } catch (_: Throwable) {
            cachedBinder = null
            PerfSampleEngine.BinderQueryResult(PerfSampleEngine.BinderStatus.FAILED)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun getStatusBarBinder(): IBinder? {
        val existing = cachedBinder
        if (existing != null && existing.isBinderAlive) {
            return existing
        }
        return try {
            val resolved = getServiceMethod?.invoke(null, "statusbar") as? IBinder
            cachedBinder = resolved
            resolved
        } catch (_: Throwable) {
            null
        }
    }

    private fun readMemoryViaActivityManager(): Pair<Long, Long> {
        val am = activityManager ?: return 0L to 0L
        return try {
            am.getMemoryInfo(reusableMemoryInfo)
            (reusableMemoryInfo.totalMem / 1024L) to (reusableMemoryInfo.availMem / 1024L)
        } catch (_: Throwable) {
            0L to 0L
        }
    }
}
