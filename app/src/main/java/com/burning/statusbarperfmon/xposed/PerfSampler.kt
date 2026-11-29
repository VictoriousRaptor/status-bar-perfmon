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
import com.burning.statusbarperfmon.perf.PerfSnapshot
import com.burning.statusbarperfmon.perf.ProcStatSampler
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Background sampler running inside SystemUI.
 * Uses system_server Binder bridge for /proc/stat + /proc/meminfo, falling back gracefully
 * to direct /proc read and ActivityManager.getMemoryInfo() when system_server scope is absent.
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

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val fallbackProcSampler = ProcStatSampler()

    @Volatile
    private var intervalMs: Long = 1000L

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var screenOn: Boolean = true

    @Volatile
    private var scheduled: Boolean = false

    @Volatile
    private var lastSnapshot: PerfSnapshot = PerfSnapshot(
        cpuPercent = -1,
        memTotalKb = 0L,
        memAvailKb = 0L,
        source = ProcStatSampler.SOURCE_RAM_ONLY,
    )

    @Volatile
    private var cachedBinder: IBinder? = null

    private val getServiceMethod: Method? by lazy {
        try {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getDeclaredMethod("getService", String::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    private val sampleRunnable = object : Runnable {
        override fun run() {
            scheduled = false
            if (!active || !screenOn) return

            val snapshot = collectSnapshot()
            lastSnapshot = snapshot
            mainHandler.post {
                for (listener in listeners) {
                    listener.onSnapshot(snapshot)
                }
            }

            if (active && screenOn) {
                scheduled = true
                workerHandler.postDelayed(this, intervalMs)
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
                                screenOn = false
                                stopPolling()
                            }
                            Intent.ACTION_SCREEN_ON -> {
                                screenOn = true
                                evaluatePollingState(immediate = true)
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
        mainHandler.post { listener.onSnapshot(snap) }
        evaluatePollingState(immediate = true)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            evaluatePollingState(immediate = false)
        }
    }

    fun setActive(isActive: Boolean) {
        if (active == isActive) return
        active = isActive
        evaluatePollingState(immediate = isActive)
    }

    fun updateInterval(newIntervalMs: Long) {
        val clamped = newIntervalMs.coerceIn(500L, 5000L)
        if (intervalMs == clamped) return
        intervalMs = clamped
        if (active && screenOn) {
            stopPolling()
            evaluatePollingState(immediate = true)
        }
    }

    fun getLastSnapshot(): PerfSnapshot = lastSnapshot

    fun triggerImmediateSample() {
        if (!active || !screenOn) return
        workerHandler.post {
            val snapshot = collectSnapshot()
            lastSnapshot = snapshot
            mainHandler.post {
                for (listener in listeners) {
                    listener.onSnapshot(snapshot)
                }
            }
        }
    }

    private fun evaluatePollingState(immediate: Boolean) {
        if (active && screenOn && listeners.isNotEmpty()) {
            if (!scheduled) {
                scheduled = true
                workerHandler.postDelayed(sampleRunnable, if (immediate) 0L else intervalMs)
            }
        } else {
            stopPolling()
        }
    }

    private fun stopPolling() {
        scheduled = false
        workerHandler.removeCallbacks(sampleRunnable)
    }

    private fun collectSnapshot(): PerfSnapshot {
        // 1. Primary path: query system_server StatusBarManagerService custom transaction
        queryViaBinder()?.let { binderSnap ->
            if (binderSnap.memTotalKb > 0L || binderSnap.cpuPercent >= 0) {
                return binderSnap
            }
        }

        // 2. Fallback: direct /proc read (in case SELinux policy permits on a given ROM)
        val directSnap = fallbackProcSampler.readSnapshotFromProc(ProcStatSampler.SOURCE_PROC)
        if (directSnap.cpuPercent >= 0) {
            return directSnap
        }

        // 3. Guaranteed RAM fallback via ActivityManager
        val amMem = readMemoryViaActivityManager()
        val memTotal = if (directSnap.memTotalKb > 0L) directSnap.memTotalKb else amMem.first
        val memAvail = if (directSnap.memAvailKb > 0L) directSnap.memAvailKb else amMem.second
        return PerfSnapshot(
            cpuPercent = -1,
            memTotalKb = memTotal,
            memAvailKb = memAvail,
            source = ProcStatSampler.SOURCE_RAM_ONLY,
        )
    }

    private fun queryViaBinder(): PerfSnapshot? {
        val binder = getStatusBarBinder() ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(PerfBridgeProtocol.INTERFACE_DESCRIPTOR)
            val handled = binder.transact(PerfBridgeProtocol.TRANSACTION_GET_PERF, data, reply, 0)
            if (!handled) {
                null
            } else {
                reply.readException()
                val cpu = reply.readInt()
                val memTotalKb = reply.readLong()
                val memAvailKb = reply.readLong()
                if (memTotalKb <= 0L && cpu < 0) {
                    null
                } else {
                    PerfSnapshot(
                        cpuPercent = cpu,
                        memTotalKb = memTotalKb,
                        memAvailKb = memAvailKb,
                        source = ProcStatSampler.SOURCE_BINDER,
                    )
                }
            }
        } catch (_: Throwable) {
            cachedBinder = null
            null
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
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return 0L to 0L
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            (info.totalMem / 1024L) to (info.availMem / 1024L)
        } catch (_: Throwable) {
            0L to 0L
        }
    }
}
