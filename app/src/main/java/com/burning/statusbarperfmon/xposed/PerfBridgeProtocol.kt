package com.burning.statusbarperfmon.xposed

object PerfBridgeProtocol {
    const val MODULE_PACKAGE = "com.burning.statusbarperfmon"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val ANDROID_PACKAGE = "android"
    const val PREFS_NAME = "perfmon_prefs"

    // Custom Binder transaction code ('S''B''P''M') routed through StatusBarManagerService.onTransact
    const val TRANSACTION_GET_PERF = 0x5342504D
    const val INTERFACE_DESCRIPTOR = "com.burning.statusbarperfmon.IPerfService"
    const val FLAG_READ_CPU = 1 shl 0
    const val FLAG_READ_RAM = 1 shl 1
    const val FLAG_READ_ALL = FLAG_READ_CPU or FLAG_READ_RAM

    const val ACTION_CONFIG_CHANGED = "com.burning.statusbarperfmon.ACTION_CONFIG_CHANGED"
    const val ACTION_QUERY_STATUS = "com.burning.statusbarperfmon.ACTION_QUERY_STATUS"
    const val ACTION_STATUS_REPLY = "com.burning.statusbarperfmon.ACTION_STATUS_REPLY"
    const val ACTION_RESTART_SYSTEMUI = "com.burning.statusbarperfmon.ACTION_RESTART_SYSTEMUI"

    const val EXTRA_SYSTEMUI_HOOKED = "extra_systemui_hooked"
    const val EXTRA_CPU_SOURCE = "extra_cpu_source"
    const val EXTRA_CPU_PERCENT = "extra_cpu_percent"
    const val EXTRA_MEM_TOTAL_KB = "extra_mem_total_kb"
    const val EXTRA_MEM_AVAIL_KB = "extra_mem_avail_kb"
    const val EXTRA_POSITION_ANCHOR = "extra_position_anchor"
    const val EXTRA_ATTACHED_COUNT = "extra_attached_count"
    const val EXTRA_SUPPORTS_RESTART = "extra_supports_restart"
    const val EXTRA_CALLER_TOKEN = "extra_caller_token"
}
