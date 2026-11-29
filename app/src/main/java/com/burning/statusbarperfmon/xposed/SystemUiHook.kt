package com.burning.statusbarperfmon.xposed

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.widget.LinearLayout
import android.widget.TextView
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.perf.PerfSnapshot
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

/**
 * Hooks HyperOS 3 SystemUI:
 * - RIGHT_BESIDE_ICONS mounts natively inside NetworkSpeedView (MiuiStatusIconContainer slot)
 *   so alignment, Control Center animations/display, and Lockscreen/PIN hiding match system icons.
 * - FAR_RIGHT and LEFT_AFTER_CLOCK mount on MiuiPhoneStatusBarView with visibility synced to
 *   MiuiCollapsedStatusBarFragment.
 */
object SystemUiHook {

    private const val TAG = "StatusBarPerfMon-SysUI"
    private const val NETWORK_SPEED_VIEW_CLASS = "com.android.systemui.statusbar.views.NetworkSpeedView"
    private const val STATUS_BAR_VIEW_CLASS = "com.android.systemui.statusbar.phone.MiuiPhoneStatusBarView"
    private const val STATUS_BAR_DEP_CLASS = "com.android.systemui.statusbar.phone.MiuiPhoneStatusBarViewDep"
    private const val COLLAPSED_FRAGMENT_CLASS = "com.android.systemui.statusbar.phone.MiuiCollapsedStatusBarFragment"

    private class NetworkSpeedAttachment(
        val nsv: LinearLayout,
        val nativeContainer: View,
        val numberText: TextView,
        val perfView: PerfMonStatusView,
        val samplerListener: PerfSampler.Listener,
    )

    private class StatusBarAttachment(
        val statusBarView: View,
        val perfView: PerfMonStatusView,
        var tintHandle: DarkTintBridge.Handle? = null,
        var activeAnchor: String = "none",
        var hiddenBySystem: Boolean = false,
        val samplerListener: PerfSampler.Listener,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkSpeedAttachments = Collections.synchronizedMap(WeakHashMap<View, NetworkSpeedAttachment>())
    private val statusBarAttachments = Collections.synchronizedMap(WeakHashMap<View, StatusBarAttachment>())

    @Volatile
    private var currentConfig: PerfMonConfig = PerfMonConfig()

    @Volatile
    private var sampler: PerfSampler? = null

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var initialized = false

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    private val remotePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
        applyNewConfig(PerfMonConfig.fromSharedPreferences(prefs))
    }

    fun init(module: XposedModule, classLoader: ClassLoader) {
        if (initialized) return
        initialized = true

        loadRemotePrefs(module)
        hookNetworkSpeedView(module, classLoader)
        hookPhoneStatusBarView(module, classLoader)
        hookCollapsedStatusBarFragment(module, classLoader)
    }

    private fun hookNetworkSpeedView(module: XposedModule, classLoader: ClassLoader) {
        val nsvClass = ReflectUtils.findClassOrNull(NETWORK_SPEED_VIEW_CLASS, classLoader)
        if (nsvClass == null) {
            module.log(Log.ERROR, TAG, "$NETWORK_SPEED_VIEW_CLASS not found")
            return
        }

        ReflectUtils.findMethodOrNull(nsvClass, "onFinishInflate")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? LinearLayout ?: return@intercept result
                try {
                    if (!isEligibleNetworkSpeedView(nsv)) return@intercept result
                    ensureGlobals(nsv.context.applicationContext)
                    val att = getOrCreateNetworkSpeedAttachment(nsv) ?: return@intercept result
                    applyNetworkSpeedAttachment(att)
                    syncTintFromNetworkSpeed(att)
                } catch (t: Throwable) {
                    module.log(Log.ERROR, TAG, "NetworkSpeedView.onFinishInflate error", t)
                }
                result
            }
        } ?: module.log(Log.WARN, TAG, "NetworkSpeedView.onFinishInflate not found")

        ReflectUtils.findMethodOrNull(nsvClass, "isIconVisible")?.let { method ->
            module.hook(method).intercept { chain ->
                val nsv = chain.thisObject as? View
                if (nsv != null && networkSpeedAttachments.containsKey(nsv) && shouldShowInNetworkSpeed(nsv)) {
                    return@intercept true
                }
                chain.proceed()
            }
        }

        ReflectUtils.findMethodOrNull(nsvClass, "updateVisibility")?.let { method ->
            module.hook(method).intercept { chain ->
                val nsv = chain.thisObject as? View ?: return@intercept chain.proceed()
                val att = networkSpeedAttachments[nsv] ?: return@intercept chain.proceed()
                if (!shouldShowInNetworkSpeed(nsv)) {
                    att.perfView.visibility = View.GONE
                    val stateHidden = getVisibleState(nsv) == 2
                    att.nativeContainer.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
                    return@intercept chain.proceed()
                }
                applyActiveNetworkSpeedVisibility(att)
                null
            }
        }

        ReflectUtils.findMethodOrNull(
            nsvClass,
            "setVisibleState",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? View ?: return@intercept result
                val att = networkSpeedAttachments[nsv] ?: return@intercept result
                if (shouldShowInNetworkSpeed(nsv)) {
                    applyStateVisibilityToChildren(att)
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(nsvClass, "getNetworkSpeedWidth")?.let { method ->
            module.hook(method).intercept { chain ->
                val nsv = chain.thisObject as? View ?: return@intercept chain.proceed()
                val att = networkSpeedAttachments[nsv] ?: return@intercept chain.proceed()
                if (!shouldShowInNetworkSpeed(nsv)) {
                    return@intercept chain.proceed()
                }
                val padWidth = nsv.paddingStart + nsv.paddingEnd
                if (nsv.width > padWidth) {
                    return@intercept nsv.width
                }
                if (nsv.measuredWidth > padWidth) {
                    return@intercept nsv.measuredWidth
                }
                val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                att.perfView.measure(unspec, unspec)
                var total = att.perfView.measuredWidth + padWidth
                if (att.nativeContainer.visibility == View.VISIBLE) {
                    att.nativeContainer.measure(unspec, unspec)
                    total += att.nativeContainer.measuredWidth
                }
                total
            }
        }

        ReflectUtils.findMethodOrNull(
            nsvClass,
            "onDarkChanged",
            ArrayList::class.java,
            Float::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? View ?: return@intercept result
                val att = networkSpeedAttachments[nsv] ?: return@intercept result
                syncTintFromNetworkSpeed(att)
                result
            }
        }

        ReflectUtils.findMethodOrNull(
            nsvClass,
            "onLightDarkTintChanged",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? View ?: return@intercept result
                val att = networkSpeedAttachments[nsv] ?: return@intercept result
                syncTintFromNetworkSpeed(att)
                result
            }
        }

        ReflectUtils.findMethodOrNull(nsvClass, "updateResources\$4")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? View ?: return@intercept result
                val att = networkSpeedAttachments[nsv] ?: return@intercept result
                att.perfView.setReferenceTypeface(att.numberText.typeface)
                att.perfView.applyConfig(currentConfig)
                syncTintFromNetworkSpeed(att)
                result
            }
        }

        module.log(Log.INFO, TAG, "hooked $NETWORK_SPEED_VIEW_CLASS successfully (API 102)")
    }

    private fun hookPhoneStatusBarView(module: XposedModule, classLoader: ClassLoader) {
        val statusBarClass = ReflectUtils.findClassOrNull(STATUS_BAR_VIEW_CLASS, classLoader)
        if (statusBarClass == null) {
            module.log(Log.ERROR, TAG, "$STATUS_BAR_VIEW_CLASS not found")
            return
        }

        ReflectUtils.findMethodOrNull(statusBarClass, "onFinishInflate")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                try {
                    ensureGlobals(statusBarView.context.applicationContext)
                    val attachment = getOrCreateStatusBarAttachment(statusBarView)
                    applyStatusBarPlacementAndStyle(attachment, triggerCutoutReset = false)
                } catch (t: Throwable) {
                    module.log(Log.ERROR, TAG, "onFinishInflate error", t)
                }
                result
            }
        } ?: module.log(Log.WARN, TAG, "onFinishInflate not found")

        val depClass = ReflectUtils.findClassOrNull(STATUS_BAR_DEP_CLASS, classLoader)
        if (depClass != null) {
            ReflectUtils.findMethodOrNull(statusBarClass, "setDependence", depClass)?.let { method ->
                module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val statusBarView = chain.thisObject as? View ?: return@intercept result
                    try {
                        val attachment = getOrCreateStatusBarAttachment(statusBarView)
                        rebindTint(module, attachment, classLoader)
                    } catch (t: Throwable) {
                        module.log(Log.ERROR, TAG, "setDependence error", t)
                    }
                    result
                }
            }
        }

        ReflectUtils.findMethodOrNull(statusBarClass, "onAttachedToWindow")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                try {
                    ensureGlobals(statusBarView.context.applicationContext)
                    val attachment = getOrCreateStatusBarAttachment(statusBarView)
                    applyStatusBarPlacementAndStyle(attachment, triggerCutoutReset = false)
                    rebindTint(module, attachment, classLoader)
                    sampler?.addListener(attachment.samplerListener)
                    updateSamplerState()
                } catch (t: Throwable) {
                    module.log(Log.ERROR, TAG, "onAttachedToWindow error", t)
                }
                result
            }
        } ?: module.log(Log.WARN, TAG, "onAttachedToWindow not found")

        ReflectUtils.findMethodOrNull(statusBarClass, "onDetachedFromWindow")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                val attachment = statusBarAttachments[statusBarView] ?: return@intercept result
                try {
                    attachment.tintHandle?.detach()
                    attachment.tintHandle = null
                    sampler?.removeListener(attachment.samplerListener)
                    updateSamplerState()
                } catch (t: Throwable) {
                    module.log(Log.ERROR, TAG, "onDetachedFromWindow error", t)
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(statusBarClass, "updateCutoutLocation")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                val config = currentConfig
                if (config.enabled &&
                    (config.showCpu || config.showRam) &&
                    config.position == PerfMonConfig.Position.FAR_RIGHT
                ) {
                    try {
                        applyFarRightWeight(statusBarView)
                    } catch (t: Throwable) {
                        module.log(Log.ERROR, TAG, "updateCutoutLocation weight adjust error", t)
                    }
                }
                result
            }
        }

        module.log(Log.INFO, TAG, "hooked $STATUS_BAR_VIEW_CLASS successfully (API 102)")
    }

    private fun hookCollapsedStatusBarFragment(module: XposedModule, classLoader: ClassLoader) {
        val fragClass = ReflectUtils.findClassOrNull(COLLAPSED_FRAGMENT_CLASS, classLoader) ?: return

        ReflectUtils.findMethodOrNull(
            fragClass,
            "animateHiddenState",
            Int::class.javaPrimitiveType!!,
            View::class.java,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val visibility = (chain.getArg(0) as? Int) ?: View.INVISIBLE
                val targetView = chain.getArg(1) as? View ?: return@intercept result
                val att = findStatusBarAttachmentForDescendant(targetView) ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.FAR_RIGHT &&
                    isSystemIconAreaOrParent(targetView)
                ) {
                    att.hiddenBySystem = visibility != View.VISIBLE
                    syncStatusBarAttachmentVisibility(att)
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(
            fragClass,
            "animateShow",
            View::class.java,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val targetView = chain.getArg(0) as? View ?: return@intercept result
                val att = findStatusBarAttachmentForDescendant(targetView) ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.FAR_RIGHT &&
                    isSystemIconAreaOrParent(targetView)
                ) {
                    att.hiddenBySystem = false
                    syncStatusBarAttachmentVisibility(att)
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(
            fragClass,
            "hideClock",
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBar = ReflectUtils.getFieldValue(chain.thisObject, "mStatusBar") as? View
                    ?: return@intercept result
                val att = statusBarAttachments[statusBar] ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.LEFT_AFTER_CLOCK) {
                    att.hiddenBySystem = true
                    syncStatusBarAttachmentVisibility(att)
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(
            fragClass,
            "showClock",
            Boolean::class.javaPrimitiveType!!,
        )?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBar = ReflectUtils.getFieldValue(chain.thisObject, "mStatusBar") as? View
                    ?: return@intercept result
                val att = statusBarAttachments[statusBar] ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.LEFT_AFTER_CLOCK) {
                    att.hiddenBySystem = false
                    syncStatusBarAttachmentVisibility(att)
                }
                result
            }
        }
    }

    private fun isSystemIconAreaOrParent(view: View): Boolean {
        val pkg = view.context.packageName
        val res = view.resources
        val sysAreaId = res.getIdentifier("system_icon_area", "id", pkg)
        val sysIconsId = res.getIdentifier("system_icons", "id", pkg)
        val contentsId = res.getIdentifier("status_bar_contents", "id", pkg)
        return (sysAreaId != 0 && view.id == sysAreaId) ||
            (sysIconsId != 0 && view.id == sysIconsId) ||
            (contentsId != 0 && view.id == contentsId)
    }

    private fun findStatusBarAttachmentForDescendant(view: View): StatusBarAttachment? {
        var current: View? = view
        while (current != null) {
            val att = statusBarAttachments[current]
            if (att != null) return att
            current = current.parent as? View
        }
        return null
    }

    private fun isEligibleNetworkSpeedView(view: View): Boolean {
        val expectedId = view.resources.getIdentifier(
            "fullscreen_network_speed_view",
            "id",
            view.context.packageName,
        )
        if (expectedId == 0 || view.id != expectedId) return false
        val nativeContainer = ReflectUtils.getFieldValue(view, "mContainer") as? View
        val numberText = ReflectUtils.getFieldValue(view, "mNetworkSpeedNumberText") as? TextView
        return nativeContainer != null && numberText != null
    }

    private fun getOrCreateNetworkSpeedAttachment(nsv: LinearLayout): NetworkSpeedAttachment? {
        synchronized(networkSpeedAttachments) {
            networkSpeedAttachments[nsv]?.let { return it }
            val nativeContainer = ReflectUtils.getFieldValue(nsv, "mContainer") as? View ?: return null
            val numberText = ReflectUtils.getFieldValue(nsv, "mNetworkSpeedNumberText") as? TextView
                ?: return null

            nsv.orientation = LinearLayout.HORIZONTAL
            nsv.gravity = Gravity.CENTER_VERTICAL
            nsv.clipChildren = false
            nsv.clipToPadding = false

            val perfView = PerfMonStatusView(nsv.context)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            nsv.addView(perfView, 0, lp)

            val attachment = NetworkSpeedAttachment(
                nsv = nsv,
                nativeContainer = nativeContainer,
                numberText = numberText,
                perfView = perfView,
                samplerListener = PerfSampler.Listener { snapshot ->
                    if (shouldShowInNetworkSpeed(nsv)) {
                        perfView.updateMetrics(currentConfig, snapshot, manageVisibility = false)
                    }
                },
            )
            networkSpeedAttachments[nsv] = attachment

            nsv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    ensureGlobals(nsv.context.applicationContext)
                    sampler?.addListener(attachment.samplerListener)
                    applyNetworkSpeedAttachment(attachment)
                    syncTintFromNetworkSpeed(attachment)
                    updateSamplerState()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    sampler?.removeListener(attachment.samplerListener)
                    updateSamplerState()
                }
            })

            if (nsv.isAttachedToWindow) {
                sampler?.addListener(attachment.samplerListener)
                updateSamplerState()
            }
            return attachment
        }
    }

    private fun shouldShowInNetworkSpeed(nsv: View): Boolean {
        val config = currentConfig
        return config.enabled &&
            (config.showCpu || config.showRam) &&
            config.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS &&
            !isBlocked(nsv)
    }

    private fun isBlocked(nsv: View): Boolean =
        (ReflectUtils.getFieldValue(nsv, "mBlocked") as? Boolean) == true

    private fun isVisibleByController(nsv: View): Boolean =
        (ReflectUtils.getFieldValue(nsv, "mVisibleByController") as? Boolean) == true

    private fun getVisibleState(nsv: View): Int =
        (ReflectUtils.getFieldValue(nsv, "mVisibleState") as? Int) ?: 0

    private fun applyNetworkSpeedAttachment(att: NetworkSpeedAttachment) {
        val config = currentConfig
        ensureNetworkSpeedOrder(att, config.networkSpeedSide)
        att.perfView.setReferenceTypeface(att.numberText.typeface)
        att.perfView.applyConfig(config)
        sampler?.getLastSnapshot()?.let { snap ->
            att.perfView.updateMetrics(config, snap, manageVisibility = false)
        }

        if (shouldShowInNetworkSpeed(att.nsv)) {
            applyActiveNetworkSpeedVisibility(att)
        } else {
            att.perfView.visibility = View.GONE
            val stateHidden = getVisibleState(att.nsv) == 2
            att.nativeContainer.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
            try {
                ReflectUtils.invokeMethod(att.nsv, "updateVisibility")
            } catch (_: Throwable) {
            }
        }
        att.nsv.requestLayout()
        (att.nsv.parent as? View)?.requestLayout()
    }

    private fun ensureNetworkSpeedOrder(
        att: NetworkSpeedAttachment,
        side: PerfMonConfig.NetworkSpeedSide,
    ) {
        val nsv = att.nsv
        val perfView = att.perfView
        val currentIdx = nsv.indexOfChild(perfView)
        val nativeIdx = nsv.indexOfChild(att.nativeContainer)
        if (nativeIdx < 0) return

        val needsReorder = when (side) {
            PerfMonConfig.NetworkSpeedSide.LEFT -> currentIdx < 0 || currentIdx > nativeIdx
            PerfMonConfig.NetworkSpeedSide.RIGHT -> currentIdx < 0 || currentIdx < nativeIdx
        }
        if (!needsReorder) return

        val existingLp = perfView.layoutParams ?: LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        if (currentIdx >= 0) {
            nsv.removeView(perfView)
        }
        val targetIdx = if (side == PerfMonConfig.NetworkSpeedSide.LEFT) 0 else nsv.childCount
        nsv.addView(perfView, targetIdx, existingLp)
    }

    private fun applyActiveNetworkSpeedVisibility(att: NetworkSpeedAttachment) {
        try {
            ReflectUtils.invokeMethod(att.nsv, "setRemove", false)
        } catch (_: Throwable) {
        }
        att.nsv.visibility = View.VISIBLE
        applyStateVisibilityToChildren(att)
        if (isVisibleByController(att.nsv)) {
            try {
                ReflectUtils.invokeMethod(att.nsv, "updateNetworkSpeed")
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyStateVisibilityToChildren(att: NetworkSpeedAttachment) {
        val stateHidden = getVisibleState(att.nsv) == 2
        att.perfView.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
        att.nativeContainer.visibility =
            if (isVisibleByController(att.nsv) && !stateHidden) View.VISIBLE else View.GONE
    }

    private fun syncTintFromNetworkSpeed(att: NetworkSpeedAttachment) {
        att.perfView.applyTintColor(att.numberText.currentTextColor)
    }

    private fun loadRemotePrefs(module: XposedModule) {
        try {
            val prefs = module.getRemotePreferences(PerfBridgeProtocol.PREFS_NAME)
            remotePrefs = prefs
            currentConfig = PerfMonConfig.fromSharedPreferences(prefs)
            prefs.registerOnSharedPreferenceChangeListener(remotePrefsListener)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "getRemotePreferences fallback to defaults", t)
        }
    }

    private fun ensureGlobals(appContext: Context) {
        if (sampler == null) {
            synchronized(this) {
                if (sampler == null) {
                    sampler = PerfSampler(appContext).apply {
                        updateInterval(currentConfig.refreshIntervalMs)
                        setActive(currentConfig.enabled)
                    }
                }
            }
        }
        if (!receiverRegistered) {
            synchronized(this) {
                if (!receiverRegistered) {
                    val filter = IntentFilter().apply {
                        addAction(PerfBridgeProtocol.ACTION_CONFIG_CHANGED)
                        addAction(PerfBridgeProtocol.ACTION_QUERY_STATUS)
                        addAction(PerfBridgeProtocol.ACTION_RESTART_SYSTEMUI)
                    }
                    appContext.registerReceiver(
                        object : BroadcastReceiver() {
                            override fun onReceive(context: Context?, intent: Intent?) {
                                when (intent?.action) {
                                    PerfBridgeProtocol.ACTION_CONFIG_CHANGED -> {
                                        val next = if (intent.extras != null) {
                                            PerfMonConfig.fromBundle(intent.extras)
                                        } else {
                                            remotePrefs?.let { PerfMonConfig.fromSharedPreferences(it) } ?: currentConfig
                                        }
                                        applyNewConfig(next)
                                    }
                                    PerfBridgeProtocol.ACTION_QUERY_STATUS -> {
                                        sendStatusReply(appContext)
                                    }
                                    PerfBridgeProtocol.ACTION_RESTART_SYSTEMUI -> {
                                        handleRestartSystemUi(intent)
                                    }
                                }
                            }
                        },
                        filter,
                        Context.RECEIVER_EXPORTED,
                    )
                    receiverRegistered = true
                }
            }
        }
    }

    private fun getOrCreateStatusBarAttachment(statusBarView: View): StatusBarAttachment {
        synchronized(statusBarAttachments) {
            statusBarAttachments[statusBarView]?.let { return it }
            val perfView = PerfMonStatusView(statusBarView.context)
            lateinit var attachment: StatusBarAttachment
            attachment = StatusBarAttachment(
                statusBarView = statusBarView,
                perfView = perfView,
                samplerListener = PerfSampler.Listener { snapshot ->
                    if (currentConfig.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS) {
                        perfView.updateMetrics(currentConfig, snapshot, manageVisibility = false)
                    }
                },
            )
            statusBarAttachments[statusBarView] = attachment
            return attachment
        }
    }

    private fun rebindTint(module: XposedModule, attachment: StatusBarAttachment, classLoader: ClassLoader) {
        attachment.tintHandle?.detach()
        attachment.tintHandle = DarkTintBridge.attach(
            module,
            attachment.statusBarView,
            attachment.perfView,
            classLoader,
        )
    }

    private fun applyNewConfig(nextConfig: PerfMonConfig) {
        currentConfig = nextConfig
        mainHandler.post {
            val activeSampler = sampler
            activeSampler?.updateInterval(nextConfig.refreshIntervalMs)
            updateSamplerState()
            val snapshot = activeSampler?.getLastSnapshot()

            synchronized(networkSpeedAttachments) {
                for (att in networkSpeedAttachments.values) {
                    applyNetworkSpeedAttachment(att)
                }
            }

            synchronized(statusBarAttachments) {
                for (attachment in statusBarAttachments.values) {
                    applyStatusBarPlacementAndStyle(attachment, triggerCutoutReset = true)
                    if (snapshot != null && nextConfig.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS) {
                        attachment.perfView.updateMetrics(nextConfig, snapshot, manageVisibility = false)
                    }
                }
            }
            activeSampler?.triggerImmediateSample()
        }
    }

    private fun updateSamplerState() {
        val hasAttachedStatusBar = synchronized(statusBarAttachments) {
            statusBarAttachments.values.any { it.statusBarView.isAttachedToWindow }
        }
        val hasAttachedNetSpeed = synchronized(networkSpeedAttachments) {
            networkSpeedAttachments.values.any { it.nsv.isAttachedToWindow }
        }
        val shouldRun = currentConfig.enabled &&
            (currentConfig.showCpu || currentConfig.showRam) &&
            (hasAttachedStatusBar || hasAttachedNetSpeed)
        sampler?.setActive(shouldRun)
    }

    private fun applyStatusBarPlacementAndStyle(attachment: StatusBarAttachment, triggerCutoutReset: Boolean) {
        val config = currentConfig
        val sbView = attachment.statusBarView
        val perfView = attachment.perfView
        val pkg = sbView.context.packageName
        val res = sbView.resources

        perfView.applyConfig(config)

        if (!config.enabled ||
            (!config.showCpu && !config.showRam) ||
            config.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS
        ) {
            perfView.visibility = View.GONE
            if (triggerCutoutReset && attachment.activeAnchor == "far_right") {
                restoreCutoutLayout(sbView)
            }
            attachment.activeAnchor = if (!config.enabled || (!config.showCpu && !config.showRam)) {
                "disabled"
            } else {
                "network_speed_slot"
            }
            return
        }

        val previousAnchor = attachment.activeAnchor

        when (config.position) {
            PerfMonConfig.Position.FAR_RIGHT -> {
                if (placeAtFarRight(sbView, perfView, res, pkg)) {
                    attachment.activeAnchor = "far_right"
                }
            }
            PerfMonConfig.Position.LEFT_AFTER_CLOCK -> {
                if (placeAfterClock(sbView, perfView, res, pkg)) {
                    attachment.activeAnchor = "left_after_clock"
                }
            }
            PerfMonConfig.Position.RIGHT_BESIDE_ICONS -> Unit
        }

        syncStatusBarAttachmentVisibility(attachment)

        if (triggerCutoutReset &&
            previousAnchor == "far_right" &&
            attachment.activeAnchor != "far_right"
        ) {
            restoreCutoutLayout(sbView)
        }
    }

    private fun syncStatusBarAttachmentVisibility(attachment: StatusBarAttachment) {
        val config = currentConfig
        val activeHere = config.enabled &&
            (config.showCpu || config.showRam) &&
            config.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS
        attachment.perfView.visibility = when {
            !activeHere -> View.GONE
            attachment.hiddenBySystem -> View.INVISIBLE
            else -> View.VISIBLE
        }
    }

    private fun placeAtFarRight(
        sbView: View,
        perfView: PerfMonStatusView,
        res: android.content.res.Resources,
        pkg: String,
    ): Boolean {
        val contentsId = res.getIdentifier("status_bar_contents", "id", pkg)
        val systemIconAreaId = res.getIdentifier("system_icon_area", "id", pkg)
        if (contentsId == 0 || systemIconAreaId == 0) return false
        val contents = sbView.findViewById<ViewGroup>(contentsId) ?: return false
        val systemIconArea = sbView.findViewById<View>(systemIconAreaId) ?: return false

        val iconIdx = contents.indexOfChild(systemIconArea)
        val insertIndex = if (iconIdx >= 0) iconIdx + 1 else -1

        val desiredLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        attachToParent(perfView, contents, insertIndex, desiredLp)
        applyFarRightWeight(sbView)
        return true
    }

    private fun applyFarRightWeight(sbView: View) {
        val pkg = sbView.context.packageName
        val systemIconAreaId = sbView.resources.getIdentifier("system_icon_area", "id", pkg)
        if (systemIconAreaId == 0) return
        val systemIconArea = sbView.findViewById<View>(systemIconAreaId) ?: return
        val lp = systemIconArea.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width != 0 || lp.weight != 1.0f) {
            lp.width = 0
            lp.weight = 1.0f
            systemIconArea.layoutParams = lp
        }
    }

    private fun restoreCutoutLayout(sbView: View) {
        try {
            ReflectUtils.invokeMethod(sbView, "updateCutoutLocation")
        } catch (_: Throwable) {
        }
    }

    private fun placeAfterClock(
        sbView: View,
        perfView: PerfMonStatusView,
        res: android.content.res.Resources,
        pkg: String,
    ): Boolean {
        val leftId = res.getIdentifier("phone_status_bar_left_container", "id", pkg)
        if (leftId == 0) return false
        val leftContainer = sbView.findViewById<ViewGroup>(leftId) ?: return false

        var anchorIndex = -1
        for (anchorName in listOf("pad_clock", "clock")) {
            val id = res.getIdentifier(anchorName, "id", pkg)
            if (id != 0) {
                val anchor = leftContainer.findViewById<View>(id)
                if (anchor != null && anchor !is ViewStub) {
                    val idx = leftContainer.indexOfChild(anchor)
                    if (idx >= 0) {
                        anchorIndex = idx + 1
                        break
                    }
                }
            }
        }

        val desiredLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        attachToParent(perfView, leftContainer, anchorIndex, desiredLp)
        return true
    }

    private fun attachToParent(
        child: View,
        targetParent: ViewGroup,
        desiredIndex: Int,
        layoutParams: ViewGroup.LayoutParams,
    ) {
        val currentParent = child.parent as? ViewGroup
        if (currentParent === targetParent) {
            val currentIdx = targetParent.indexOfChild(child)
            val expectedIdx = if (desiredIndex < 0) targetParent.childCount - 1 else desiredIndex
            if (currentIdx == expectedIdx) {
                child.layoutParams = layoutParams
                return
            }
            targetParent.removeView(child)
        } else {
            currentParent?.removeView(child)
        }

        val clampedIndex = if (desiredIndex < 0) {
            targetParent.childCount
        } else {
            desiredIndex.coerceIn(0, targetParent.childCount)
        }
        targetParent.addView(child, clampedIndex, layoutParams)
    }

    private fun sendStatusReply(appContext: Context) {
        val snapshot: PerfSnapshot? = sampler?.getLastSnapshot()
        val attachedStatusBars = synchronized(statusBarAttachments) {
            statusBarAttachments.values.filter { it.statusBarView.isAttachedToWindow }
        }
        val attachedNetSpeeds = synchronized(networkSpeedAttachments) {
            networkSpeedAttachments.values.filter { it.nsv.isAttachedToWindow }
        }

        val (anchor, count) = if (currentConfig.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS &&
            attachedNetSpeeds.isNotEmpty()
        ) {
            "network_speed_slot" to attachedNetSpeeds.size
        } else {
            (attachedStatusBars.firstOrNull()?.activeAnchor ?: "not_attached") to attachedStatusBars.size
        }

        val reply = Intent(PerfBridgeProtocol.ACTION_STATUS_REPLY).apply {
            setPackage(PerfBridgeProtocol.MODULE_PACKAGE)
            putExtra(PerfBridgeProtocol.EXTRA_SYSTEMUI_HOOKED, true)
            putExtra(PerfBridgeProtocol.EXTRA_SUPPORTS_RESTART, true)
            putExtra(PerfBridgeProtocol.EXTRA_ATTACHED_COUNT, count)
            putExtra(PerfBridgeProtocol.EXTRA_POSITION_ANCHOR, anchor)
            if (snapshot != null) {
                putExtra(PerfBridgeProtocol.EXTRA_CPU_SOURCE, snapshot.source)
                putExtra(PerfBridgeProtocol.EXTRA_CPU_PERCENT, snapshot.cpuPercent)
                putExtra(PerfBridgeProtocol.EXTRA_MEM_TOTAL_KB, snapshot.memTotalKb)
                putExtra(PerfBridgeProtocol.EXTRA_MEM_AVAIL_KB, snapshot.memAvailKb)
            }
        }
        try {
            appContext.sendBroadcast(reply)
        } catch (_: Throwable) {
        }
    }

    private fun handleRestartSystemUi(intent: Intent) {
        val token = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN)
        }
        if (token?.creatorPackage != PerfBridgeProtocol.MODULE_PACKAGE) {
            return
        }
        mainHandler.postDelayed({ Process.killProcess(Process.myPid()) }, 120L)
    }
}
