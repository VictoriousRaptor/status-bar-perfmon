package com.burning.statusbarperfmon.xposed

import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.TextView
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Syncs PerfMonStatusView text color with HyperOS 3 DarkIconDispatcher
 * (including split-screen / partial dark areas), with clock color fallback.
 */
object DarkTintBridge {

    private const val TAG = "StatusBarPerfMon-Tint"

    class Handle(
        private val dispatcher: Any?,
        private val receiverProxy: Any?,
        private val clockColorSync: ClockColorSync?,
        private val perfView: PerfMonStatusView,
        private val onSyncIfNeeded: (() -> Unit)? = null,
    ) {
        fun syncIfNeeded() {
            onSyncIfNeeded?.invoke()
            clockColorSync?.resumeIfNeeded()
        }

        fun detach() {
            if (dispatcher != null && receiverProxy != null) {
                try {
                    ReflectUtils.invokeMethod(dispatcher, "removeDarkReceiver", receiverProxy)
                } catch (_: Throwable) {
                }
            }
            if (clockColorSync != null) {
                clockColorSync.stop()
                perfView.removeCallbacks(clockColorSync)
            }
        }
    }

    class ClockColorSync(
        private val statusBarView: View,
        private val perfView: PerfMonStatusView,
    ) : Runnable {
        private var idsResolved = false
        private var padClockId = 0
        private var clockId = 0
        private var cachedClockRef: WeakReference<TextView>? = null
        private var scheduled = false
        private var stopped = false

        override fun run() {
            scheduled = false
            if (stopped || !perfView.isAttachedToWindow) return
            if (!perfView.isAggregatedVisible) return
            val color = findClockTextColor()
            if (color != null) {
                perfView.applyTintColor(color)
            }
            scheduleNext()
        }

        fun resumeIfNeeded() {
            if (stopped || !perfView.isAttachedToWindow || !perfView.isAggregatedVisible) return
            if (!scheduled) {
                scheduled = true
                perfView.post(this)
            }
        }

        fun stop() {
            stopped = true
            scheduled = false
        }

        private fun scheduleNext() {
            if (stopped || scheduled) return
            scheduled = true
            perfView.postDelayed(this, 1000L)
        }

        private fun findClockTextColor(): Int? {
            val cached = cachedClockRef?.get()
            if (cached != null && cached.isAttachedToWindow) {
                return cached.currentTextColor
            }
            if (!idsResolved) {
                val pkg = statusBarView.context.packageName
                val res = statusBarView.resources
                padClockId = res.getIdentifier("pad_clock", "id", pkg)
                clockId = res.getIdentifier("clock", "id", pkg)
                idsResolved = true
            }
            val found = (if (padClockId != 0) statusBarView.findViewById<View>(padClockId) as? TextView else null)
                ?: (if (clockId != 0) statusBarView.findViewById<View>(clockId) as? TextView else null)
            if (found != null) {
                cachedClockRef = WeakReference(found)
                return found.currentTextColor
            }
            return null
        }
    }

    fun attach(
        module: XposedModule,
        statusBarView: View,
        perfView: PerfMonStatusView,
        classLoader: ClassLoader,
    ): Handle {
        val dispatcher = resolveDispatcher(statusBarView)
        val darkReceiverInterface = ReflectUtils.findClassOrNull(
            "com.android.systemui.plugins.DarkIconDispatcher\$DarkReceiver",
            classLoader,
        )

        if (dispatcher != null && darkReceiverInterface != null) {
            try {
                var lightColor = readIntOrDefault(dispatcher, "getLightModeIconColorSingleTone", Color.WHITE)
                var darkColor = readIntOrDefault(dispatcher, "getDarkModeIconColorSingleTone", Color.BLACK)
                var useTint = readBooleanOrDefault(dispatcher, "useTint", false)
                var lastAreas: Collection<*> = emptyList<Rect>()
                var lastIntensity = 0f
                var lastTint = lightColor
                var tintDirty = false
                var pendingColor = lightColor
                val tmpLoc = IntArray(2)
                val applyColorRunnable = Runnable { perfView.applyTintColor(pendingColor) }

                fun applyComputedColor(force: Boolean) {
                    if (!force && (perfView.visibility != View.VISIBLE || !perfView.isAttachedToWindow)) {
                        tintDirty = true
                        return
                    }
                    tintDirty = false
                    val inArea = isViewInAreas(lastAreas, perfView, tmpLoc)
                    val color = if (useTint) {
                        if (inArea) lastTint else lightColor
                    } else {
                        if (inArea) {
                            evaluateArgb(lastIntensity, lightColor, darkColor)
                        } else {
                            lightColor
                        }
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        perfView.applyTintColor(color)
                    } else {
                        pendingColor = color
                        perfView.removeCallbacks(applyColorRunnable)
                        perfView.post(applyColorRunnable)
                    }
                }

                val proxy = Proxy.newProxyInstance(
                    classLoader,
                    arrayOf(darkReceiverInterface),
                ) { proxyObj, method, args ->
                    when (method.name) {
                        "equals" -> proxyObj === args?.getOrNull(0)
                        "hashCode" -> System.identityHashCode(proxyObj)
                        "toString" -> "PerfMonDarkReceiver@${Integer.toHexString(System.identityHashCode(proxyObj))}"
                        "onDarkChanged" -> {
                            lastAreas = (args?.getOrNull(0) as? Collection<*>) ?: emptyList<Rect>()
                            lastIntensity = (args?.getOrNull(1) as? Float) ?: 0f
                            lastTint = (args?.getOrNull(2) as? Int) ?: lightColor
                            applyComputedColor(force = false)
                            null
                        }
                        "onLightDarkTintChanged" -> {
                            lightColor = (args?.getOrNull(0) as? Int) ?: lightColor
                            darkColor = (args?.getOrNull(1) as? Int) ?: darkColor
                            useTint = (args?.getOrNull(2) as? Boolean) ?: useTint
                            applyComputedColor(force = false)
                            null
                        }
                        "onDarkChangedWithContrast" -> null
                        else -> null
                    }
                }

                ReflectUtils.invokeMethod(dispatcher, "addDarkReceiver", proxy)
                return Handle(
                    dispatcher = dispatcher,
                    receiverProxy = proxy,
                    clockColorSync = null,
                    perfView = perfView,
                    onSyncIfNeeded = {
                        if (tintDirty && perfView.visibility == View.VISIBLE && perfView.isAttachedToWindow) {
                            applyComputedColor(force = true)
                        }
                    },
                )
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "failed to bind DarkReceiver proxy, falling back to clock tint", t)
            }
        }

        // Fallback: copy currentTextColor from pad_clock or clock periodically while visible
        val clockSync = ClockColorSync(statusBarView, perfView)
        clockSync.resumeIfNeeded()
        return Handle(null, null, clockSync, perfView)
    }

    internal fun evaluateArgb(fraction: Float, startColor: Int, endColor: Int): Int {
        val f = fraction.coerceIn(0f, 1f)
        val startA = (startColor ushr 24) and 0xFF
        val startR = (startColor ushr 16) and 0xFF
        val startG = (startColor ushr 8) and 0xFF
        val startB = startColor and 0xFF

        val endA = (endColor ushr 24) and 0xFF
        val endR = (endColor ushr 16) and 0xFF
        val endG = (endColor ushr 8) and 0xFF
        val endB = endColor and 0xFF

        val a = startA + ((endA - startA) * f).roundToInt()
        val r = startR + ((endR - startR) * f).roundToInt()
        val g = startG + ((endG - startG) * f).roundToInt()
        val b = startB + ((endB - startB) * f).roundToInt()
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun resolveDispatcher(statusBarView: View): Any? {
        return try {
            val dep = ReflectUtils.getFieldValue(statusBarView, "mDependence") ?: return null
            val token = ReflectUtils.getFieldValue(statusBarView, "mToken")
            val store = ReflectUtils.getFieldValue(dep, "darkIconDispatcher") ?: return null
            if (token != null) {
                ReflectUtils.invokeMethod(store, "forStatusBarToken", token)
            } else {
                store
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readIntOrDefault(target: Any, methodName: String, fallback: Int): Int {
        return try {
            (ReflectUtils.invokeMethod(target, methodName) as? Int) ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun readBooleanOrDefault(target: Any, methodName: String, fallback: Boolean): Boolean {
        return try {
            (ReflectUtils.invokeMethod(target, methodName) as? Boolean) ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun isViewInAreas(areas: Collection<*>, view: View, locOut: IntArray): Boolean {
        if (areas.isEmpty()) return true
        val width = view.width
        if (width <= 0) return true
        view.getLocationOnScreen(locOut)
        val viewLeft = locOut[0]
        val viewRight = viewLeft + width
        for (item in areas) {
            val rect = item as? Rect ?: continue
            if (rect.isEmpty) return true
            val overlap = max(0, min(viewRight, rect.right) - max(viewLeft, rect.left))
            if (overlap * 2 > width && rect.top <= 0) {
                return true
            }
        }
        return false
    }
}
