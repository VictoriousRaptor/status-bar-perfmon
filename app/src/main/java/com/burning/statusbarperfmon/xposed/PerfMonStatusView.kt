package com.burning.statusbarperfmon.xposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.perf.PerfFormatter
import com.burning.statusbarperfmon.perf.PerfSnapshot
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single-view Canvas renderer for status bar CPU and RAM metrics.
 * Precomputes fixed label/value column widths so numbers never shift horizontally and metric
 * updates only trigger invalidate() without bubbling requestLayout() up the status bar tree.
 */
class PerfMonStatusView(context: Context) : View(context) {

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        fontFeatureSettings = "tnum"
        color = Color.WHITE
    }
    private val fontMetricsInt = Paint.FontMetricsInt()

    private var currentTintColor: Int = Color.WHITE
    private var referenceTypeface: Typeface? = null

    private var lastAppliedConfig: PerfMonConfig? = null
    private var lastAppliedRefTypeface: Typeface? = null
    private var lastDensity: Float = -1f
    private var lastFontScale: Float = -1f
    private var lastHPaddingPx: Int = -1
    private var lastDesiredWidth: Int = -1
    private var lastDesiredHeight: Int = -1

    private var showCpu: Boolean = false
    private var showRam: Boolean = false
    private var twoLineActive: Boolean = false

    private var cpuLabelW: Int = 0
    private var cpuValW: Int = 0
    private var ramLabelW: Int = 0
    private var ramValW: Int = 0
    private var valueGapPx: Int = 0
    private var itemGapPx: Int = 0
    private var lineSpacingPx: Int = 0
    private var lineHeight: Int = 0
    private var baselineOffset: Float = 0f
    private var contentWidth: Int = 0
    private var contentHeight: Int = 0

    private var cpuLabelText: String? = null
    private var cpuValueText: String? = null
    private var ramLabelText: String? = null
    private var ramValueText: String? = null

    var isAggregatedVisible: Boolean = false
        private set

    var onAggregatedVisibilityChanged: ((Boolean) -> Unit)? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun setReferenceTypeface(typeface: Typeface?) {
        referenceTypeface = typeface
    }

    fun applyConfig(config: PerfMonConfig) {
        val visible = config.enabled && (config.showCpu || config.showRam)
        val targetVis = if (visible) VISIBLE else GONE
        if (visibility != targetVis) {
            visibility = targetVis
        }

        val dm = resources.displayMetrics
        val configFontScale = resources.configuration.fontScale
        if (config == lastAppliedConfig &&
            referenceTypeface === lastAppliedRefTypeface &&
            dm.density == lastDensity &&
            configFontScale == lastFontScale
        ) {
            return
        }

        lastAppliedConfig = config
        lastAppliedRefTypeface = referenceTypeface
        lastDensity = dm.density
        lastFontScale = configFontScale

        val hPadPx = dpToPx(config.horizontalPaddingDp.toFloat())
        val paddingChanged = hPadPx != lastHPaddingPx
        if (paddingChanged) {
            lastHPaddingPx = hPadPx
            setPaddingRelative(hPadPx, 0, hPadPx, 0)
        }

        textPaint.density = dm.density
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            config.textSizeSp,
            dm,
        )
        textPaint.typeface = resolveTypeface(config)
        textPaint.getFontMetricsInt(fontMetricsInt)
        lineHeight = max(1, fontMetricsInt.descent - fontMetricsInt.ascent)
        baselineOffset = -fontMetricsInt.ascent.toFloat()

        showCpu = config.showCpu
        showRam = config.showRam
        twoLineActive = config.layoutMode == PerfMonConfig.LayoutMode.TWO_LINE && showCpu && showRam

        valueGapPx = dpToPx(2f)
        itemGapPx = dpToPx(6f)
        lineSpacingPx = dpToPx(config.lineSpacingDp)

        val cpuLabel = PerfFormatter.labelForCpu(config)
        val ramLabel = PerfFormatter.labelForRam(config)
        val measuredCpuLabelW = measureTextWidth(cpuLabel)
        val measuredRamLabelW = measureTextWidth(ramLabel)

        val cpuTemplate = PerfFormatter.valueWidthTemplate(config, isCpu = true)
        val ramTemplate = PerfFormatter.valueWidthTemplate(config, isCpu = false)
        val measuredCpuValW = max(measureTextWidth(cpuTemplate), measureTextWidth("--%"))
        val measuredRamValW = max(measureTextWidth(ramTemplate), measureTextWidth("--%"))

        if (twoLineActive) {
            val sharedLabelW = max(measuredCpuLabelW, measuredRamLabelW)
            val sharedValW = max(measuredCpuValW, measuredRamValW)
            cpuLabelW = sharedLabelW
            ramLabelW = sharedLabelW
            cpuValW = sharedValW
            ramValW = sharedValW
            contentWidth = sharedLabelW + valueGapPx + sharedValW
            contentHeight = max(lineHeight, lineHeight * 2 + lineSpacingPx)
        } else {
            cpuLabelW = measuredCpuLabelW
            cpuValW = measuredCpuValW
            ramLabelW = measuredRamLabelW
            ramValW = measuredRamValW

            var totalW = 0
            if (showCpu) {
                totalW += cpuLabelW + valueGapPx + cpuValW
            }
            if (showCpu && showRam) {
                totalW += itemGapPx
            }
            if (showRam) {
                totalW += ramLabelW + valueGapPx + ramValW
            }
            contentWidth = totalW
            contentHeight = if (showCpu || showRam) lineHeight else 0
        }

        cpuLabelText = if (showCpu) cpuLabel else null
        ramLabelText = if (showRam) ramLabel else null
        if (!showCpu) cpuValueText = null
        if (!showRam) ramValueText = null

        val desiredW = hPadPx * 2 + contentWidth
        val desiredH = contentHeight
        if (paddingChanged || desiredW != lastDesiredWidth || desiredH != lastDesiredHeight) {
            lastDesiredWidth = desiredW
            lastDesiredHeight = desiredH
            requestLayout()
        }
        invalidate()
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
            if (manageVisibility && visibility != GONE) {
                visibility = GONE
            }
            return
        }

        var changed = false

        if (config.showCpu) {
            val nextLabel = PerfFormatter.labelForCpu(config)
            val nextVal = PerfFormatter.formatCpuValue(snapshot.cpuPercent)
            if (cpuLabelText != nextLabel) {
                cpuLabelText = nextLabel
                changed = true
            }
            if (cpuValueText != nextVal) {
                cpuValueText = nextVal
                changed = true
            }
        } else if (cpuLabelText != null || cpuValueText != null) {
            cpuLabelText = null
            cpuValueText = null
            changed = true
        }

        if (config.showRam) {
            val nextLabel = PerfFormatter.labelForRam(config)
            val nextVal = PerfFormatter.formatRamValue(config, snapshot.memTotalKb, snapshot.memAvailKb)
            if (ramLabelText != nextLabel) {
                ramLabelText = nextLabel
                changed = true
            }
            if (ramValueText != nextVal) {
                ramValueText = nextVal
                changed = true
            }
        } else if (ramLabelText != null || ramValueText != null) {
            ramLabelText = null
            ramValueText = null
            changed = true
        }

        if (manageVisibility && visibility != VISIBLE) {
            visibility = VISIBLE
        }

        if (changed) {
            invalidate()
        }
    }

    fun applyTintColor(color: Int) {
        if (currentTintColor == color) return
        currentTintColor = color
        textPaint.color = color
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateAggregatedVisibility(isVisible && isAttachedToWindow)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAggregatedVisibility(visibility == VISIBLE && isShown)
    }

    override fun onDetachedFromWindow() {
        updateAggregatedVisibility(false)
        super.onDetachedFromWindow()
    }

    private fun updateAggregatedVisibility(visible: Boolean) {
        if (isAggregatedVisible == visible) return
        isAggregatedVisible = visible
        onAggregatedVisibilityChanged?.invoke(visible)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = paddingLeft + contentWidth + paddingRight
        val desiredH = paddingTop + contentHeight + paddingBottom
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (!showCpu && !showRam) return
        val availH = height - paddingTop - paddingBottom
        val topY = paddingTop + (availH - contentHeight) * 0.5f
        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL

        if (twoLineActive) {
            val line1Y = topY + baselineOffset
            val line2Y = topY + lineHeight + lineSpacingPx + baselineOffset
            if (!isRtl) {
                val startX = paddingLeft.toFloat()
                drawSlotLtr(canvas, cpuLabelText, cpuValueText, startX, cpuLabelW, cpuValW, line1Y)
                drawSlotLtr(canvas, ramLabelText, ramValueText, startX, ramLabelW, ramValW, line2Y)
            } else {
                val endX = (width - paddingRight).toFloat()
                drawSlotRtl(canvas, cpuLabelText, cpuValueText, endX, cpuLabelW, cpuValW, line1Y)
                drawSlotRtl(canvas, ramLabelText, ramValueText, endX, ramLabelW, ramValW, line2Y)
            }
            return
        }

        val lineY = topY + baselineOffset
        if (!isRtl) {
            var cursorX = paddingLeft.toFloat()
            if (showCpu) {
                drawSlotLtr(canvas, cpuLabelText, cpuValueText, cursorX, cpuLabelW, cpuValW, lineY)
                cursorX += cpuLabelW + valueGapPx + cpuValW + itemGapPx
            }
            if (showRam) {
                drawSlotLtr(canvas, ramLabelText, ramValueText, cursorX, ramLabelW, ramValW, lineY)
            }
        } else {
            var cursorX = (width - paddingRight).toFloat()
            if (showCpu) {
                drawSlotRtl(canvas, cpuLabelText, cpuValueText, cursorX, cpuLabelW, cpuValW, lineY)
                cursorX -= cpuLabelW + valueGapPx + cpuValW + itemGapPx
            }
            if (showRam) {
                drawSlotRtl(canvas, ramLabelText, ramValueText, cursorX, ramLabelW, ramValW, lineY)
            }
        }
    }

    private fun drawSlotLtr(
        canvas: Canvas,
        label: String?,
        value: String?,
        slotLeftX: Float,
        labelWidth: Int,
        valWidth: Int,
        baselineY: Float,
    ) {
        if (label != null) {
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(label, slotLeftX, baselineY, textPaint)
        }
        if (value != null) {
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(value, slotLeftX + labelWidth + valueGapPx + valWidth, baselineY, textPaint)
        }
    }

    private fun drawSlotRtl(
        canvas: Canvas,
        label: String?,
        value: String?,
        slotRightX: Float,
        labelWidth: Int,
        valWidth: Int,
        baselineY: Float,
    ) {
        if (label != null) {
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, slotRightX, baselineY, textPaint)
        }
        if (value != null) {
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(value, slotRightX - labelWidth - valueGapPx - valWidth, baselineY, textPaint)
        }
    }

    private fun measureTextWidth(text: String): Int {
        return ceil(textPaint.measureText(text)).toInt() + 2
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics,
        ).roundToInt()
    }
}
