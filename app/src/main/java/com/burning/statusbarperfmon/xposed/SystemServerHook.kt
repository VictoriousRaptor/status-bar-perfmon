package com.burning.statusbarperfmon.xposed

import android.os.Binder
import android.os.Parcel
import android.os.Process
import android.util.Log
import com.burning.statusbarperfmon.perf.ProcStatSampler
import io.github.libxposed.api.XposedModule

/**
 * Hooks StatusBarManagerService.onTransact inside system_server via libxposed API 102
 * so SystemUI can query /proc/stat and /proc/meminfo on demand without SELinux denials.
 */
object SystemServerHook {

    private const val TAG = "StatusBarPerfMon-SysSrv"
    private const val PER_USER_RANGE = 100000

    private val sampler = ProcStatSampler()

    @Volatile
    private var initialized = false

    fun init(module: XposedModule, classLoader: ClassLoader) {
        if (initialized) return
        initialized = true

        val candidates = listOf(
            "com.android.server.statusbar.StatusBarManagerService",
            "com.android.server.am.ActivityManagerService",
        )

        for (className in candidates) {
            val targetClass = ReflectUtils.findClassOrNull(className, classLoader) ?: continue
            val onTransactMethod = ReflectUtils.findMethodOrNull(
                targetClass,
                "onTransact",
                Int::class.javaPrimitiveType!!,
                Parcel::class.java,
                Parcel::class.java,
                Int::class.javaPrimitiveType!!,
            ) ?: continue

            module.hook(onTransactMethod).intercept { chain ->
                val code = chain.getArg(0) as? Int
                if (code != PerfBridgeProtocol.TRANSACTION_GET_PERF) {
                    return@intercept chain.proceed()
                }

                val callingAppId = Binder.getCallingUid() % PER_USER_RANGE
                if (callingAppId != Process.SYSTEM_UID && callingAppId != Process.ROOT_UID) {
                    return@intercept chain.proceed()
                }

                val data = chain.getArg(1) as? Parcel ?: return@intercept chain.proceed()
                val reply = chain.getArg(2) as? Parcel

                try {
                    data.enforceInterface(PerfBridgeProtocol.INTERFACE_DESCRIPTOR)
                } catch (_: Throwable) {
                    return@intercept chain.proceed()
                }

                try {
                    val snapshot = sampler.readSnapshotFromProc(ProcStatSampler.SOURCE_BINDER)
                    reply?.apply {
                        writeNoException()
                        writeInt(snapshot.cpuPercent)
                        writeLong(snapshot.memTotalKb)
                        writeLong(snapshot.memAvailKb)
                    }
                    true
                } catch (t: Throwable) {
                    module.log(Log.ERROR, TAG, "failed to handle perf transaction", t)
                    reply?.apply {
                        writeNoException()
                        writeInt(-1)
                        writeLong(0L)
                        writeLong(0L)
                    }
                    true
                }
            }

            module.log(Log.INFO, TAG, "hooked ${onTransactMethod.declaringClass.name}.onTransact via $className")
            return
        }

        module.log(Log.ERROR, TAG, "failed to find StatusBarManagerService or ActivityManagerService")
    }
}
