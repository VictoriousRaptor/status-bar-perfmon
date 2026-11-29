package com.burning.statusbarperfmon.xposed

import android.animation.ArgbEvaluator
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import android.view.View
import android.widget.TextView
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Proxy
import kotlin.math.max
import kotlin.math.min

/**
 * Syncs PerfMonStatusView text color with HyperOS 3 DarkIconDispatcher
 * (including split-screen / partial dark areas), with clock color fallback.
 */
object DarkTintBridge {

    private const val TAG = "StatusBarPerfMon-Tint"

    class Handle(
        private val dispatcher: Any?,
        private val receiverProxy: Any?,
        private val clockColorSync: Runnable?,
        private val perfView: PerfMonStatusView,
    ) {
        fun detach() {
            if (dispatcher != null && receiverProxy != null) {
                try {
                    ReflectUtils.invokeMethod(dispatcher, "removeDarkReceiver", receiverProxy)
                } catch (_: Throwable) {
                }
            }
            if (clockColorSync != null) {
                perfView.removeCallbacks(clockColorSync)
            }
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

                val evaluator = ArgbEvaluator()
                val tmpLoc = IntArray(2)

                fun recomputeColor() {
                    val inArea = isViewInAreas(lastAreas, perfView, tmpLoc)
                    val color = if (useTint) {
                        if (inArea) lastTint else lightColor
                    } else {
                        if (inArea) {
                            (evaluator.evaluate(lastIntensity, lightColor, darkColor) as? Int) ?: lastTint
                        } else {
                            lightColor
                        }
                    }
                    perfView.post { perfView.applyTintColor(color) }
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
                            recomputeColor()
                            null
                        }
                        "onLightDarkTintChanged" -> {
                            lightColor = (args?.getOrNull(0) as? Int) ?: lightColor
                            darkColor = (args?.getOrNull(1) as? Int) ?: darkColor
                            useTint = (args?.getOrNull(2) as? Boolean) ?: useTint
                            recomputeColor()
                            null
                        }
                        "onDarkChangedWithContrast" -> null
                        else -> null
                    }
                }

                ReflectUtils.invokeMethod(dispatcher, "addDarkReceiver", proxy)
                return Handle(dispatcher, proxy, null, perfView)
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "failed to bind DarkReceiver proxy, falling back to clock tint", t)
            }
        }

        // Fallback: copy currentTextColor from pad_clock or clock periodically
        val clockSync = object : Runnable {
            override fun run() {
                if (!perfView.isAttachedToWindow) return
                val color = findClockTextColor(statusBarView)
                if (color != null) {
                    perfView.applyTintColor(color)
                }
                perfView.postDelayed(this, 1000L)
            }
        }
        perfView.post(clockSync)
        return Handle(null, null, clockSync, perfView)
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

    private fun findClockTextColor(statusBarView: View): Int? {
        val pkg = statusBarView.context.packageName
        val res = statusBarView.resources
        for (idName in listOf("pad_clock", "clock")) {
            val id = res.getIdentifier(idName, "id", pkg)
            if (id != 0) {
                val tv = statusBarView.findViewById<View>(id) as? TextView
                if (tv != null) return tv.currentTextColor
            }
        }
        return null
    }
}
