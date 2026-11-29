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
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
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

    // Application-private View tag keys ((key >>> 24) >= 2 required by View.setTag)
    private const val TAG_NSV_ATTACHMENT = 0x53425001
    private const val TAG_STATUS_BAR_ATTACHMENT = 0x53425002

    private class NetworkSpeedAttachment(
        nsv: LinearLayout,
        val nativeContainer: View,
        val numberText: TextView,
        val perfView: PerfMonStatusView,
        val samplerListener: PerfSampler.Listener,
    ) {
        val nsvRef = WeakReference(nsv)
    }

    private class StatusBarAttachment(
        statusBarView: View,
        val perfView: PerfMonStatusView,
        var tintHandle: DarkTintBridge.Handle? = null,
        var activeAnchor: String = "none",
        var hiddenBySystem: Boolean = false,
        var cachedSystemIconArea: WeakReference<View>? = null,
        val samplerListener: PerfSampler.Listener,
    ) {
        val statusBarRef = WeakReference(statusBarView)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackedNetworkSpeedViews: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val trackedStatusBarViews: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    @Volatile
    private var currentConfig: PerfMonConfig = PerfMonConfig.DEFAULT

    @Volatile
    private var sampler: PerfSampler? = null

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var initialized = false

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    // Pre-resolved NetworkSpeedView reflection handles
    @Volatile
    private var nsvBlockedField: Field? = null

    @Volatile
    private var nsvVisibleByControllerField: Field? = null

    @Volatile
    private var nsvVisibleStateField: Field? = null

    @Volatile
    private var nsvContainerField: Field? = null

    @Volatile
    private var nsvNumberTextField: Field? = null

    @Volatile
    private var nsvSetRemoveMethod: Method? = null

    @Volatile
    private var nsvUpdateVisibilityMethod: Method? = null

    @Volatile
    private var nsvUpdateNetworkSpeedMethod: Method? = null

    // Pre-resolved PhoneStatusBarView / CollapsedStatusBarFragment reflection handles
    @Volatile
    private var sbUpdateCutoutLocationMethod: Method? = null

    @Volatile
    private var fragStatusBarField: Field? = null

    // Cached SystemUI resource IDs
    @Volatile
    private var resIdsInitialized = false

    @Volatile
    private var idFullscreenNetworkSpeedView = 0

    @Volatile
    private var idSystemIconArea = 0

    @Volatile
    private var idSystemIcons = 0

    @Volatile
    private var idStatusBarContents = 0

    @Volatile
    private var idLeftContainer = 0

    @Volatile
    private var idPadClock = 0

    @Volatile
    private var idClock = 0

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

    private fun ensureResIds(view: View) {
        if (resIdsInitialized) return
        val pkg = view.context.packageName
        val res = view.resources
        idFullscreenNetworkSpeedView = res.getIdentifier("fullscreen_network_speed_view", "id", pkg)
        idSystemIconArea = res.getIdentifier("system_icon_area", "id", pkg)
        idSystemIcons = res.getIdentifier("system_icons", "id", pkg)
        idStatusBarContents = res.getIdentifier("status_bar_contents", "id", pkg)
        idLeftContainer = res.getIdentifier("phone_status_bar_left_container", "id", pkg)
        idPadClock = res.getIdentifier("pad_clock", "id", pkg)
        idClock = res.getIdentifier("clock", "id", pkg)
        resIdsInitialized = true
    }

    private fun getNetworkSpeedAttachment(view: View): NetworkSpeedAttachment? =
        view.getTag(TAG_NSV_ATTACHMENT) as? NetworkSpeedAttachment

    private fun getStatusBarAttachment(view: View): StatusBarAttachment? =
        view.getTag(TAG_STATUS_BAR_ATTACHMENT) as? StatusBarAttachment

    private fun hookNetworkSpeedView(module: XposedModule, classLoader: ClassLoader) {
        val nsvClass = ReflectUtils.findClassOrNull(NETWORK_SPEED_VIEW_CLASS, classLoader)
        if (nsvClass == null) {
            module.log(Log.ERROR, TAG, "$NETWORK_SPEED_VIEW_CLASS not found")
            return
        }

        nsvBlockedField = ReflectUtils.findFieldOrNull(nsvClass, "mBlocked")
        nsvVisibleByControllerField = ReflectUtils.findFieldOrNull(nsvClass, "mVisibleByController")
        nsvVisibleStateField = ReflectUtils.findFieldOrNull(nsvClass, "mVisibleState")
        nsvContainerField = ReflectUtils.findFieldOrNull(nsvClass, "mContainer")
        nsvNumberTextField = ReflectUtils.findFieldOrNull(nsvClass, "mNetworkSpeedNumberText")

        nsvSetRemoveMethod = ReflectUtils.findMethodOrNull(
            nsvClass,
            "setRemove",
            Boolean::class.javaPrimitiveType!!,
        )
        nsvUpdateVisibilityMethod = ReflectUtils.findMethodOrNull(nsvClass, "updateVisibility")
        nsvUpdateNetworkSpeedMethod = ReflectUtils.findMethodOrNull(nsvClass, "updateNetworkSpeed")

        ReflectUtils.findMethodOrNull(nsvClass, "onFinishInflate")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? LinearLayout ?: return@intercept result
                try {
                    ensureResIds(nsv)
                    if (!isEligibleNetworkSpeedView(nsv)) return@intercept result
                    ensureGlobals(nsv.context.applicationContext)
                    val att = getOrCreateNetworkSpeedAttachment(nsv) ?: return@intercept result
                    applyNetworkSpeedAttachment(nsv, att)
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
                if (nsv != null && getNetworkSpeedAttachment(nsv) != null && shouldShowInNetworkSpeed(nsv)) {
                    return@intercept true
                }
                chain.proceed()
            }
        }

        nsvUpdateVisibilityMethod?.let { method ->
            module.hook(method).intercept { chain ->
                val nsv = chain.thisObject as? View ?: return@intercept chain.proceed()
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept chain.proceed()
                if (!shouldShowInNetworkSpeed(nsv)) {
                    att.perfView.visibility = View.GONE
                    val stateHidden = getVisibleState(nsv) == 2
                    att.nativeContainer.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
                    updateSamplerState()
                    return@intercept chain.proceed()
                }
                applyActiveNetworkSpeedVisibility(nsv, att)
                updateSamplerState()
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
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept result
                if (shouldShowInNetworkSpeed(nsv)) {
                    applyStateVisibilityToChildren(nsv, att)
                    updateSamplerState()
                }
                result
            }
        }

        ReflectUtils.findMethodOrNull(nsvClass, "getNetworkSpeedWidth")?.let { method ->
            module.hook(method).intercept { chain ->
                val nsv = chain.thisObject as? View ?: return@intercept chain.proceed()
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept chain.proceed()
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
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept result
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
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept result
                syncTintFromNetworkSpeed(att)
                result
            }
        }

        ReflectUtils.findMethodOrNull(nsvClass, "updateResources\$4")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val nsv = chain.thisObject as? View ?: return@intercept result
                val att = getNetworkSpeedAttachment(nsv) ?: return@intercept result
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

        sbUpdateCutoutLocationMethod = ReflectUtils.findMethodOrNull(statusBarClass, "updateCutoutLocation")

        ReflectUtils.findMethodOrNull(statusBarClass, "onFinishInflate")?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                try {
                    ensureResIds(statusBarView)
                    ensureGlobals(statusBarView.context.applicationContext)
                    val attachment = getOrCreateStatusBarAttachment(statusBarView)
                    applyStatusBarPlacementAndStyle(statusBarView, attachment, triggerCutoutReset = false)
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
                        rebindTint(module, statusBarView, attachment, classLoader)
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
                    ensureResIds(statusBarView)
                    ensureGlobals(statusBarView.context.applicationContext)
                    val attachment = getOrCreateStatusBarAttachment(statusBarView)
                    applyStatusBarPlacementAndStyle(statusBarView, attachment, triggerCutoutReset = false)
                    rebindTint(module, statusBarView, attachment, classLoader)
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
                val attachment = getStatusBarAttachment(statusBarView) ?: return@intercept result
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

        sbUpdateCutoutLocationMethod?.let { method ->
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val statusBarView = chain.thisObject as? View ?: return@intercept result
                val config = currentConfig
                if (config.enabled &&
                    (config.showCpu || config.showRam) &&
                    config.position == PerfMonConfig.Position.FAR_RIGHT
                ) {
                    try {
                        val attachment = getStatusBarAttachment(statusBarView)
                        applyFarRightWeight(statusBarView, attachment)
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
        fragStatusBarField = ReflectUtils.findFieldOrNull(fragClass, "mStatusBar")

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
                    updateSamplerState()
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
                    updateSamplerState()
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
                val statusBar = readStatusBarFromFragment(chain.thisObject) ?: return@intercept result
                val att = getStatusBarAttachment(statusBar) ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.LEFT_AFTER_CLOCK) {
                    att.hiddenBySystem = true
                    syncStatusBarAttachmentVisibility(att)
                    updateSamplerState()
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
                val statusBar = readStatusBarFromFragment(chain.thisObject) ?: return@intercept result
                val att = getStatusBarAttachment(statusBar) ?: return@intercept result
                if (currentConfig.position == PerfMonConfig.Position.LEFT_AFTER_CLOCK) {
                    att.hiddenBySystem = false
                    syncStatusBarAttachmentVisibility(att)
                    updateSamplerState()
                }
                result
            }
        }
    }

    private fun readStatusBarFromFragment(fragment: Any): View? {
        val field = fragStatusBarField
        if (field != null) {
            return try {
                field.get(fragment) as? View
            } catch (_: Throwable) {
                null
            }
        }
        return ReflectUtils.getFieldValue(fragment, "mStatusBar") as? View
    }

    private fun isSystemIconAreaOrParent(view: View): Boolean {
        ensureResIds(view)
        val viewId = view.id
        return (idSystemIconArea != 0 && viewId == idSystemIconArea) ||
            (idSystemIcons != 0 && viewId == idSystemIcons) ||
            (idStatusBarContents != 0 && viewId == idStatusBarContents)
    }

    private fun findStatusBarAttachmentForDescendant(view: View): StatusBarAttachment? {
        var current: View? = view
        while (current != null) {
            val att = getStatusBarAttachment(current)
            if (att != null) return att
            current = current.parent as? View
        }
        return null
    }

    private fun isEligibleNetworkSpeedView(view: View): Boolean {
        ensureResIds(view)
        if (idFullscreenNetworkSpeedView == 0 || view.id != idFullscreenNetworkSpeedView) return false
        val nativeContainer = readFieldObject(view, nsvContainerField, "mContainer") as? View
        val numberText = readFieldObject(view, nsvNumberTextField, "mNetworkSpeedNumberText") as? TextView
        return nativeContainer != null && numberText != null
    }

    private fun readFieldObject(target: Any, cachedField: Field?, fallbackName: String): Any? {
        if (cachedField != null) {
            return try {
                cachedField.get(target)
            } catch (_: Throwable) {
                null
            }
        }
        return ReflectUtils.getFieldValue(target, fallbackName)
    }

    private fun getOrCreateNetworkSpeedAttachment(nsv: LinearLayout): NetworkSpeedAttachment? {
        getNetworkSpeedAttachment(nsv)?.let { return it }
        synchronized(trackedNetworkSpeedViews) {
            getNetworkSpeedAttachment(nsv)?.let { return it }
            val nativeContainer = readFieldObject(nsv, nsvContainerField, "mContainer") as? View ?: return null
            val numberText = readFieldObject(nsv, nsvNumberTextField, "mNetworkSpeedNumberText") as? TextView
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

            val nsvWeak = WeakReference(nsv)
            val perfWeak = WeakReference(perfView)
            val attachment = NetworkSpeedAttachment(
                nsv = nsv,
                nativeContainer = nativeContainer,
                numberText = numberText,
                perfView = perfView,
                samplerListener = PerfSampler.Listener { snapshot ->
                    val targetNsv = nsvWeak.get() ?: return@Listener
                    val targetPerf = perfWeak.get() ?: return@Listener
                    if (shouldShowInNetworkSpeed(targetNsv)) {
                        targetPerf.updateMetrics(currentConfig, snapshot, manageVisibility = false)
                    }
                },
            )
            nsv.setTag(TAG_NSV_ATTACHMENT, attachment)
            trackedNetworkSpeedViews.add(nsv)

            perfView.onAggregatedVisibilityChanged = {
                updateSamplerState()
            }

            nsv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    ensureGlobals(v.context.applicationContext)
                    sampler?.addListener(attachment.samplerListener)
                    applyNetworkSpeedAttachment(nsv, attachment)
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
        ReflectUtils.getBooleanField(nsv, nsvBlockedField, "mBlocked")

    private fun isVisibleByController(nsv: View): Boolean =
        ReflectUtils.getBooleanField(nsv, nsvVisibleByControllerField, "mVisibleByController")

    private fun getVisibleState(nsv: View): Int =
        ReflectUtils.getIntField(nsv, nsvVisibleStateField, "mVisibleState", 0)

    private fun applyNetworkSpeedAttachment(nsv: LinearLayout, att: NetworkSpeedAttachment) {
        val config = currentConfig
        ensureNetworkSpeedOrder(nsv, att, config.networkSpeedSide)
        att.perfView.setReferenceTypeface(att.numberText.typeface)
        att.perfView.applyConfig(config)
        sampler?.getLastSnapshot()?.let { snap ->
            att.perfView.updateMetrics(config, snap, manageVisibility = false)
        }

        if (shouldShowInNetworkSpeed(nsv)) {
            applyActiveNetworkSpeedVisibility(nsv, att)
        } else {
            att.perfView.visibility = View.GONE
            val stateHidden = getVisibleState(nsv) == 2
            att.nativeContainer.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
            try {
                val method = nsvUpdateVisibilityMethod
                if (method != null) {
                    method.invoke(nsv)
                } else {
                    ReflectUtils.invokeMethod(nsv, "updateVisibility")
                }
            } catch (_: Throwable) {
            }
        }
        nsv.requestLayout()
        (nsv.parent as? View)?.requestLayout()
    }

    private fun ensureNetworkSpeedOrder(
        nsv: LinearLayout,
        att: NetworkSpeedAttachment,
        side: PerfMonConfig.NetworkSpeedSide,
    ) {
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

    private fun applyActiveNetworkSpeedVisibility(nsv: View, att: NetworkSpeedAttachment) {
        try {
            val setRemove = nsvSetRemoveMethod
            if (setRemove != null) {
                setRemove.invoke(nsv, false)
            } else {
                ReflectUtils.invokeMethod(nsv, "setRemove", false)
            }
        } catch (_: Throwable) {
        }
        nsv.visibility = View.VISIBLE
        applyStateVisibilityToChildren(nsv, att)
        if (isVisibleByController(nsv)) {
            try {
                val updateSpeed = nsvUpdateNetworkSpeedMethod
                if (updateSpeed != null) {
                    updateSpeed.invoke(nsv)
                } else {
                    ReflectUtils.invokeMethod(nsv, "updateNetworkSpeed")
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyStateVisibilityToChildren(nsv: View, att: NetworkSpeedAttachment) {
        val stateHidden = getVisibleState(nsv) == 2
        att.perfView.visibility = if (stateHidden) View.INVISIBLE else View.VISIBLE
        att.nativeContainer.visibility =
            if (isVisibleByController(nsv) && !stateHidden) View.VISIBLE else View.GONE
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
                        updateConfig(currentConfig)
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
                                if (!isTrustedModuleBroadcast(intent)) return
                                when (intent?.action) {
                                    PerfBridgeProtocol.ACTION_CONFIG_CHANGED -> {
                                        val next = if (intent.extras != null) {
                                            PerfMonConfig.fromBundle(intent.extras)
                                        } else {
                                            remotePrefs?.let { PerfMonConfig.fromSharedPreferences(it) }
                                                ?: currentConfig
                                        }
                                        applyNewConfig(next)
                                    }
                                    PerfBridgeProtocol.ACTION_QUERY_STATUS -> {
                                        sendStatusReply(appContext)
                                    }
                                    PerfBridgeProtocol.ACTION_RESTART_SYSTEMUI -> {
                                        handleRestartSystemUi()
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

    private fun isTrustedModuleBroadcast(intent: Intent?): Boolean {
        if (intent == null) return false
        val token = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN)
        }
        return token?.creatorPackage == PerfBridgeProtocol.MODULE_PACKAGE
    }

    private fun getOrCreateStatusBarAttachment(statusBarView: View): StatusBarAttachment {
        getStatusBarAttachment(statusBarView)?.let { return it }
        synchronized(trackedStatusBarViews) {
            getStatusBarAttachment(statusBarView)?.let { return it }
            val perfView = PerfMonStatusView(statusBarView.context)
            val perfWeak = WeakReference(perfView)
            lateinit var attachment: StatusBarAttachment
            attachment = StatusBarAttachment(
                statusBarView = statusBarView,
                perfView = perfView,
                samplerListener = PerfSampler.Listener { snapshot ->
                    val targetPerf = perfWeak.get() ?: return@Listener
                    if (currentConfig.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS) {
                        targetPerf.updateMetrics(currentConfig, snapshot, manageVisibility = false)
                    }
                },
            )
            val attWeak = WeakReference(attachment)
            perfView.onAggregatedVisibilityChanged = { visible ->
                updateSamplerState()
                if (visible) {
                    attWeak.get()?.tintHandle?.syncIfNeeded()
                }
            }
            statusBarView.setTag(TAG_STATUS_BAR_ATTACHMENT, attachment)
            trackedStatusBarViews.add(statusBarView)
            return attachment
        }
    }

    private fun rebindTint(
        module: XposedModule,
        statusBarView: View,
        attachment: StatusBarAttachment,
        classLoader: ClassLoader,
    ) {
        attachment.tintHandle?.detach()
        attachment.tintHandle = DarkTintBridge.attach(
            module,
            statusBarView,
            attachment.perfView,
            classLoader,
        )
    }

    private fun applyNewConfig(nextConfig: PerfMonConfig) {
        val sanitized = nextConfig.sanitized()
        val applyBlock = Runnable {
            val prev = currentConfig
            if (sanitized == prev) return@Runnable
            currentConfig = sanitized

            val activeSampler = sampler
            activeSampler?.updateConfig(sanitized)
            updateSamplerState()
            val snapshot = activeSampler?.getLastSnapshot()

            val affectsNetworkSpeed =
                prev.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS ||
                    sanitized.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS
            if (affectsNetworkSpeed) {
                val nsvList = synchronized(trackedNetworkSpeedViews) {
                    trackedNetworkSpeedViews.toList()
                }
                for (nsv in nsvList) {
                    val linear = nsv as? LinearLayout ?: continue
                    val att = getNetworkSpeedAttachment(linear) ?: continue
                    applyNetworkSpeedAttachment(linear, att)
                }
            }

            val affectsStatusBar =
                prev.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS ||
                    sanitized.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS
            if (affectsStatusBar) {
                val sbList = synchronized(trackedStatusBarViews) {
                    trackedStatusBarViews.toList()
                }
                for (sbView in sbList) {
                    val att = getStatusBarAttachment(sbView) ?: continue
                    applyStatusBarPlacementAndStyle(sbView, att, triggerCutoutReset = true)
                    if (snapshot != null && sanitized.position != PerfMonConfig.Position.RIGHT_BESIDE_ICONS) {
                        att.perfView.updateMetrics(sanitized, snapshot, manageVisibility = false)
                    }
                }
            }

            val samplingConfigChanged =
                prev.enabled != sanitized.enabled ||
                    prev.showCpu != sanitized.showCpu ||
                    prev.showRam != sanitized.showRam ||
                    prev.refreshIntervalMs != sanitized.refreshIntervalMs
            if (samplingConfigChanged && sanitized.enabled && (sanitized.showCpu || sanitized.showRam)) {
                activeSampler?.triggerImmediateSample()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyBlock.run()
        } else {
            mainHandler.post(applyBlock)
        }
    }

    private fun updateSamplerState() {
        val config = currentConfig
        if (!config.enabled || (!config.showCpu && !config.showRam)) {
            sampler?.setActive(false)
            return
        }

        val hasVisibleTarget = if (config.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS) {
            val nsvList = synchronized(trackedNetworkSpeedViews) { trackedNetworkSpeedViews.toList() }
            nsvList.any { nsv ->
                val att = getNetworkSpeedAttachment(nsv)
                att != null &&
                    nsv.isAttachedToWindow &&
                    !isBlocked(nsv) &&
                    att.perfView.isAggregatedVisible
            }
        } else {
            val sbList = synchronized(trackedStatusBarViews) { trackedStatusBarViews.toList() }
            sbList.any { sb ->
                val att = getStatusBarAttachment(sb)
                att != null &&
                    sb.isAttachedToWindow &&
                    !att.hiddenBySystem &&
                    att.perfView.isAggregatedVisible
            }
        }
        sampler?.setActive(hasVisibleTarget)
    }

    private fun applyStatusBarPlacementAndStyle(
        sbView: View,
        attachment: StatusBarAttachment,
        triggerCutoutReset: Boolean,
    ) {
        val config = currentConfig
        val perfView = attachment.perfView
        ensureResIds(sbView)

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
                if (placeAtFarRight(sbView, attachment, perfView)) {
                    attachment.activeAnchor = "far_right"
                }
            }
            PerfMonConfig.Position.LEFT_AFTER_CLOCK -> {
                if (placeAfterClock(sbView, perfView)) {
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
        attachment: StatusBarAttachment,
        perfView: PerfMonStatusView,
    ): Boolean {
        if (idStatusBarContents == 0 || idSystemIconArea == 0) return false
        val contents = sbView.findViewById<ViewGroup>(idStatusBarContents) ?: return false
        val systemIconArea = getOrFindSystemIconArea(sbView, attachment) ?: return false

        val iconIdx = contents.indexOfChild(systemIconArea)
        val insertIndex = if (iconIdx >= 0) iconIdx + 1 else -1

        val desiredLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        attachToParent(perfView, contents, insertIndex, desiredLp)
        applyFarRightWeight(sbView, attachment)
        return true
    }

    private fun getOrFindSystemIconArea(sbView: View, attachment: StatusBarAttachment?): View? {
        val cached = attachment?.cachedSystemIconArea?.get()
        if (cached != null && cached.isAttachedToWindow) {
            return cached
        }
        ensureResIds(sbView)
        if (idSystemIconArea == 0) return null
        val found = sbView.findViewById<View>(idSystemIconArea) ?: return null
        if (attachment != null) {
            attachment.cachedSystemIconArea = WeakReference(found)
        }
        return found
    }

    private fun applyFarRightWeight(sbView: View, attachment: StatusBarAttachment?) {
        val systemIconArea = getOrFindSystemIconArea(sbView, attachment) ?: return
        val lp = systemIconArea.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width != 0 || lp.weight != 1.0f) {
            lp.width = 0
            lp.weight = 1.0f
            systemIconArea.layoutParams = lp
        }
    }

    private fun restoreCutoutLayout(sbView: View) {
        try {
            val method = sbUpdateCutoutLocationMethod
            if (method != null) {
                method.invoke(sbView)
            } else {
                ReflectUtils.invokeMethod(sbView, "updateCutoutLocation")
            }
        } catch (_: Throwable) {
        }
    }

    private fun placeAfterClock(
        sbView: View,
        perfView: PerfMonStatusView,
    ): Boolean {
        if (idLeftContainer == 0) return false
        val leftContainer = sbView.findViewById<ViewGroup>(idLeftContainer) ?: return false

        var anchorIndex = -1
        for (id in intArrayOf(idPadClock, idClock)) {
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
        val attachedStatusBars = synchronized(trackedStatusBarViews) {
            trackedStatusBarViews.mapNotNull { sb ->
                if (!sb.isAttachedToWindow) null else getStatusBarAttachment(sb)
            }
        }
        val attachedNetSpeeds = synchronized(trackedNetworkSpeedViews) {
            trackedNetworkSpeedViews.filter { it.isAttachedToWindow }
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

    private fun handleRestartSystemUi() {
        mainHandler.postDelayed({ Process.killProcess(Process.myPid()) }, 120L)
    }
}
