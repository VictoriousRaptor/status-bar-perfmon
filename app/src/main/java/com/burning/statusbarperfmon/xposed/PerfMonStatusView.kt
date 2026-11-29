package com.burning.statusbarperfmon.xposed

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.perf.PerfFormatter
import com.burning.statusbarperfmon.perf.PerfSnapshot
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lightweight status bar view rendering CPU and RAM usage with fixed label/value column widths
 * so labels, digits, and unit/percent signs never shift horizontally as numbers change.
 */
class PerfMonStatusView(context: Context) : LinearLayout(context) {

    private val cpuSlot: LinearLayout
    private val cpuLabelView: TextView
    private val cpuValueView: TextView

    private val ramSlot: LinearLayout
    private val ramLabelView: TextView
    private val ramValueView: TextView

    private var currentTintColor: Int = Color.WHITE
    private var referenceTypeface: Typeface? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        cpuLabelView = createColumnTextView(Gravity.START or Gravity.CENTER_VERTICAL)
        cpuValueView = createColumnTextView(Gravity.END or Gravity.CENTER_VERTICAL)
        cpuSlot = createMetricRow(cpuLabelView, cpuValueView)

        ramLabelView = createColumnTextView(Gravity.START or Gravity.CENTER_VERTICAL)
        ramValueView = createColumnTextView(Gravity.END or Gravity.CENTER_VERTICAL)
        ramSlot = createMetricRow(ramLabelView, ramValueView)

        addView(cpuSlot, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(ramSlot, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private fun createMetricRow(labelView: TextView, valueView: TextView): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(
                valueView,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dpToPx(2f)
                },
            )
        }
    }

    private fun createColumnTextView(textGravity: Int): TextView = TextView(context).apply {
        maxLines = 1
        isSingleLine = true
        includeFontPadding = false
        isFallbackLineSpacing = false
        fontFeatureSettings = "tnum"
        textAlignment = TEXT_ALIGNMENT_GRAVITY
        gravity = textGravity
        setTextColor(currentTintColor)
    }

    fun setReferenceTypeface(typeface: Typeface?) {
        referenceTypeface = typeface
    }

    fun applyConfig(config: PerfMonConfig) {
        val visible = config.enabled && (config.showCpu || config.showRam)
        visibility = if (visible) View.VISIBLE else View.GONE

        val hPadPx = dpToPx(config.horizontalPaddingDp.toFloat())
        setPaddingRelative(hPadPx, 0, hPadPx, 0)

        val typeface = resolveTypeface(config)

        val allViews = listOf(cpuLabelView, cpuValueView, ramLabelView, ramValueView)
        for (tv in allViews) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, config.textSizeSp)
            tv.typeface = typeface
        }

        val twoLineActive = config.layoutMode == PerfMonConfig.LayoutMode.TWO_LINE &&
            config.showCpu &&
            config.showRam

        orientation = if (twoLineActive) VERTICAL else HORIZONTAL
        gravity = if (twoLineActive) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER_VERTICAL

        cpuSlot.visibility = if (config.showCpu) View.VISIBLE else View.GONE
        ramSlot.visibility = if (config.showRam) View.VISIBLE else View.GONE

        val cpuLabel = PerfFormatter.labelForCpu(config)
        val ramLabel = PerfFormatter.labelForRam(config)
        val cpuLabelW = measureTextWidth(cpuLabelView, cpuLabel)
        val ramLabelW = measureTextWidth(ramLabelView, ramLabel)

        val cpuTemplate = PerfFormatter.valueWidthTemplate(config, isCpu = true)
        val ramTemplate = PerfFormatter.valueWidthTemplate(config, isCpu = false)
        val cpuValW = max(measureTextWidth(cpuValueView, cpuTemplate), measureTextWidth(cpuValueView, "--%"))
        val ramValW = max(measureTextWidth(ramValueView, ramTemplate), measureTextWidth(ramValueView, "--%"))

        val gapPx = dpToPx(2f)
        setValueGap(cpuValueView, gapPx)
        setValueGap(ramValueView, gapPx)

        if (twoLineActive) {
            val sharedLabelW = max(cpuLabelW, ramLabelW)
            val sharedValW = max(cpuValW, ramValW)
            setFixedWidth(cpuLabelView, sharedLabelW)
            setFixedWidth(ramLabelView, sharedLabelW)
            setFixedWidth(cpuValueView, sharedValW)
            setFixedWidth(ramValueView, sharedValW)
        } else {
            setFixedWidth(cpuLabelView, cpuLabelW)
            setFixedWidth(cpuValueView, cpuValW)
            setFixedWidth(ramLabelView, ramLabelW)
            setFixedWidth(ramValueView, ramValW)
        }

        val ramSlotLp = ramSlot.layoutParams as LayoutParams
        ramSlotLp.topMargin = if (twoLineActive) dpToPx(config.lineSpacingDp) else 0
        ramSlotLp.marginStart = if (!twoLineActive && config.showCpu && config.showRam) dpToPx(6f) else 0
        ramSlot.layoutParams = ramSlotLp

        if (cpuLabelView.text?.toString() != cpuLabel) {
            cpuLabelView.text = cpuLabel
        }
        if (ramLabelView.text?.toString() != ramLabel) {
            ramLabelView.text = ramLabel
        }
        requestLayout()
    }

    private fun resolveTypeface(config: PerfMonConfig): Typeface {
        val style = if (config.boldText) Typeface.BOLD else Typeface.NORMAL
        return when (config.fontStyle) {
            PerfMonConfig.FontStyle.FOLLOW_SPEED -> {
                val ref = referenceTypeface
                if (ref != null) {
                    Typeface.create(ref, style)
                } else {
                    Typeface.create(if (config.boldText) "mipro-bold" else "mipro", style)
                }
            }
            PerfMonConfig.FontStyle.SYSTEM_DEFAULT -> Typeface.create("sans-serif-medium", style)
            PerfMonConfig.FontStyle.MISANS -> Typeface.create("MiSans", style)
            PerfMonConfig.FontStyle.MONOSPACE -> Typeface.create(Typeface.MONOSPACE, style)
        }
    }

    fun updateMetrics(
        config: PerfMonConfig,
        snapshot: PerfSnapshot,
        manageVisibility: Boolean = true,
    ) {
        if (!config.enabled || (!config.showCpu && !config.showRam)) {
            if (manageVisibility) {
                visibility = View.GONE
            }
            return
        }
        val parts = PerfFormatter.formatParts(config, snapshot)
        if (parts.cpu != null) {
            if (cpuSlot.visibility != View.VISIBLE) cpuSlot.visibility = View.VISIBLE
            if (cpuLabelView.text?.toString() != parts.cpu.label) {
                cpuLabelView.text = parts.cpu.label
            }
            if (cpuValueView.text?.toString() != parts.cpu.value) {
                cpuValueView.text = parts.cpu.value
            }
        } else if (cpuSlot.visibility != View.GONE) {
            cpuSlot.visibility = View.GONE
        }

        if (parts.ram != null) {
            if (ramSlot.visibility != View.VISIBLE) ramSlot.visibility = View.VISIBLE
            if (ramLabelView.text?.toString() != parts.ram.label) {
                ramLabelView.text = parts.ram.label
            }
            if (ramValueView.text?.toString() != parts.ram.value) {
                ramValueView.text = parts.ram.value
            }
        } else if (ramSlot.visibility != View.GONE) {
            ramSlot.visibility = View.GONE
        }

        if (manageVisibility && visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
    }

    fun applyTintColor(color: Int) {
        if (currentTintColor == color) return
        currentTintColor = color
        cpuLabelView.setTextColor(color)
        cpuValueView.setTextColor(color)
        ramLabelView.setTextColor(color)
        ramValueView.setTextColor(color)
    }

    private fun setValueGap(valueView: TextView, gapPx: Int) {
        val lp = valueView.layoutParams as LayoutParams
        if (lp.marginStart != gapPx) {
            lp.marginStart = gapPx
            valueView.layoutParams = lp
        }
    }

    private fun setFixedWidth(textView: TextView, widthPx: Int) {
        val lp = textView.layoutParams as LayoutParams
        if (lp.width != widthPx) {
            lp.width = widthPx
            textView.layoutParams = lp
        }
    }

    private fun measureTextWidth(textView: TextView, text: String): Int {
        return ceil(textView.paint.measureText(text)).toInt() + 2
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics,
        ).roundToInt()
    }
}
