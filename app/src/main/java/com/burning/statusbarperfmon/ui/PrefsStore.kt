package com.burning.statusbarperfmon.ui

import android.content.Context
import android.content.SharedPreferences
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.xposed.PerfBridgeProtocol
import io.github.libxposed.service.XposedService

/**
 * Persists PerfMonConfig to both local app SharedPreferences and libxposed RemotePreferences
 * so settings survive across reboots and sync seamlessly when XposedService is bound.
 */
object PrefsStore {

    @Volatile
    private var boundService: XposedService? = null

    @Volatile
    private var lastSavedConfig: PerfMonConfig? = null

    fun setXposedService(context: Context, service: XposedService?) {
        boundService = service
        lastSavedConfig = null
        if (service != null) {
            try {
                val remote = service.getRemotePreferences(PerfBridgeProtocol.PREFS_NAME)
                if (remote.all.isEmpty()) {
                    val local = PerfMonConfig.fromSharedPreferences(getLocalPrefs(context))
                    writeConfig(remote, local)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun getBoundService(): XposedService? = boundService

    fun load(context: Context): PerfMonConfig {
        val service = boundService
        if (service != null) {
            try {
                val remote = service.getRemotePreferences(PerfBridgeProtocol.PREFS_NAME)
                if (remote.all.isNotEmpty()) {
                    return PerfMonConfig.fromSharedPreferences(remote)
                }
            } catch (_: Throwable) {
            }
        }
        return PerfMonConfig.fromSharedPreferences(getLocalPrefs(context))
    }

    fun save(context: Context, config: PerfMonConfig) {
        val sanitized = config.sanitized()
        if (sanitized == lastSavedConfig) return
        lastSavedConfig = sanitized
        writeConfig(getLocalPrefs(context), sanitized)
        val service = boundService
        if (service != null) {
            try {
                writeConfig(service.getRemotePreferences(PerfBridgeProtocol.PREFS_NAME), sanitized)
            } catch (_: Throwable) {
            }
        }
    }

    private fun getLocalPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PerfBridgeProtocol.PREFS_NAME, Context.MODE_PRIVATE)

    private fun writeConfig(prefs: SharedPreferences, config: PerfMonConfig) {
        prefs.edit()
            .putBoolean(PerfMonConfig.KEY_ENABLED, config.enabled)
            .putBoolean(PerfMonConfig.KEY_SHOW_CPU, config.showCpu)
            .putBoolean(PerfMonConfig.KEY_SHOW_RAM, config.showRam)
            .putString(PerfMonConfig.KEY_POSITION, config.position.id)
            .putString(PerfMonConfig.KEY_NETWORK_SPEED_SIDE, config.networkSpeedSide.id)
            .putString(PerfMonConfig.KEY_LAYOUT_MODE, config.layoutMode.id)
            .putString(PerfMonConfig.KEY_RAM_FORMAT, config.ramFormat.id)
            .putString(PerfMonConfig.KEY_LABEL_STYLE, config.labelStyle.id)
            .putLong(PerfMonConfig.KEY_REFRESH_INTERVAL_MS, config.refreshIntervalMs)
            .putFloat(PerfMonConfig.KEY_TEXT_SIZE_SP, config.textSizeSp)
            .putFloat(PerfMonConfig.KEY_LINE_SPACING_DP, config.lineSpacingDp)
            .putString(PerfMonConfig.KEY_FONT_STYLE, config.fontStyle.id)
            .putBoolean(PerfMonConfig.KEY_BOLD_TEXT, config.boldText)
            .putInt(PerfMonConfig.KEY_HORIZONTAL_PADDING_DP, config.horizontalPaddingDp)
            .apply()
    }
}
