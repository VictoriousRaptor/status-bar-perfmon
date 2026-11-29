package com.burning.statusbarperfmon.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class XposedEntry : XposedModule() {

    private companion object {
        const val TAG = "StatusBarPerfMon"
    }

    @Volatile
    private var isSystemServerProcess = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        isSystemServerProcess = param.isSystemServer
        log(Log.INFO, TAG, "loaded in process=${param.processName}, api=$apiVersion, framework=$frameworkName $frameworkVersion")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        try {
            SystemServerHook.init(this, param.classLoader)
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "failed in onSystemServerStarting", t)
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!param.isFirstPackage || isSystemServerProcess) return
        if (param.packageName == PerfBridgeProtocol.SYSTEMUI_PACKAGE) {
            try {
                SystemUiHook.init(this, param.classLoader)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "failed in onPackageReady(${param.packageName})", t)
            }
        }
    }
}
