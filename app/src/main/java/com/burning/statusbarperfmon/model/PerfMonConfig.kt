package com.burning.statusbarperfmon.model

import android.content.SharedPreferences
import android.os.Bundle
import kotlin.math.roundToInt

/**
 * Immutable configuration for status bar performance monitoring.
 */
data class PerfMonConfig(
    val enabled: Boolean = true,
    val showCpu: Boolean = true,
    val showRam: Boolean = true,
    val position: Position = Position.RIGHT_BESIDE_ICONS,
    val networkSpeedSide: NetworkSpeedSide = NetworkSpeedSide.LEFT,
    val layoutMode: LayoutMode = LayoutMode.TWO_LINE,
    val ramFormat: RamFormat = RamFormat.PERCENT,
    val labelStyle: LabelStyle = LabelStyle.FULL,
    val refreshIntervalMs: Long = 1000L,
    val textSizeSp: Float = 8.5f,
    val lineSpacingDp: Float = -0.5f,
    val fontStyle: FontStyle = FontStyle.FOLLOW_SPEED,
    val boldText: Boolean = true,
    val horizontalPaddingDp: Int = 4,
) {
    enum class Position(val id: String) {
        RIGHT_BESIDE_ICONS("right_beside_icons"),
        FAR_RIGHT("far_right"),
        LEFT_AFTER_CLOCK("left_after_clock");

        companion object {
            fun fromId(id: String?): Position =
                entries.firstOrNull { it.id == id } ?: RIGHT_BESIDE_ICONS
        }
    }

    enum class NetworkSpeedSide(val id: String) {
        LEFT("left"),
        RIGHT("right");

        companion object {
            fun fromId(id: String?): NetworkSpeedSide =
                entries.firstOrNull { it.id == id } ?: LEFT
        }
    }

    enum class LayoutMode(val id: String) {
        TWO_LINE("two_line"),
        ONE_LINE("one_line");

        companion object {
            fun fromId(id: String?): LayoutMode =
                entries.firstOrNull { it.id == id } ?: TWO_LINE
        }
    }

    enum class RamFormat(val id: String) {
        PERCENT("percent"),
        USED_TOTAL_GB("used_total_gb"),
        AVAILABLE_GB("available_gb");

        companion object {
            fun fromId(id: String?): RamFormat =
                entries.firstOrNull { it.id == id } ?: PERCENT
        }
    }

    enum class LabelStyle(val id: String) {
        FULL("full"),
        SHORT("short");

        companion object {
            fun fromId(id: String?): LabelStyle =
                entries.firstOrNull { it.id == id } ?: FULL
        }
    }

    enum class FontStyle(val id: String) {
        FOLLOW_SPEED("follow_speed"),
        SYSTEM_DEFAULT("system_default"),
        MISANS("misans"),
        MONOSPACE("monospace");

        companion object {
            fun fromId(id: String?): FontStyle =
                entries.firstOrNull { it.id == id } ?: FOLLOW_SPEED
        }
    }

    fun sanitized(): PerfMonConfig {
        val clampedInterval = refreshIntervalMs.coerceIn(500L, 5000L)
        val roundedTextSize = ((textSizeSp.coerceIn(5.5f, 14.0f) * 2f).roundToInt()) / 2f
        val roundedSpacing = ((lineSpacingDp.coerceIn(-3.0f, 4.0f) * 2f).roundToInt()) / 2f
        val clampedPadding = horizontalPaddingDp.coerceIn(0, 16)
        return copy(
            refreshIntervalMs = clampedInterval,
            textSizeSp = roundedTextSize,
            lineSpacingDp = roundedSpacing,
            horizontalPaddingDp = clampedPadding,
        )
    }

    fun toBundle(): Bundle = Bundle().apply {
        putBoolean(KEY_ENABLED, enabled)
        putBoolean(KEY_SHOW_CPU, showCpu)
        putBoolean(KEY_SHOW_RAM, showRam)
        putString(KEY_POSITION, position.id)
        putString(KEY_NETWORK_SPEED_SIDE, networkSpeedSide.id)
        putString(KEY_LAYOUT_MODE, layoutMode.id)
        putString(KEY_RAM_FORMAT, ramFormat.id)
        putString(KEY_LABEL_STYLE, labelStyle.id)
        putLong(KEY_REFRESH_INTERVAL_MS, refreshIntervalMs)
        putFloat(KEY_TEXT_SIZE_SP, textSizeSp)
        putFloat(KEY_LINE_SPACING_DP, lineSpacingDp)
        putString(KEY_FONT_STYLE, fontStyle.id)
        putBoolean(KEY_BOLD_TEXT, boldText)
        putInt(KEY_HORIZONTAL_PADDING_DP, horizontalPaddingDp)
    }

    companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_SHOW_CPU = "show_cpu"
        const val KEY_SHOW_RAM = "show_ram"
        const val KEY_POSITION = "position"
        const val KEY_NETWORK_SPEED_SIDE = "network_speed_side"
        const val KEY_LAYOUT_MODE = "layout_mode"
        const val KEY_RAM_FORMAT = "ram_format"
        const val KEY_LABEL_STYLE = "label_style"
        const val KEY_REFRESH_INTERVAL_MS = "refresh_interval_ms"
        const val KEY_TEXT_SIZE_SP = "text_size_sp"
        const val KEY_LINE_SPACING_DP = "line_spacing_dp"
        const val KEY_FONT_STYLE = "font_style"
        const val KEY_BOLD_TEXT = "bold_text"
        const val KEY_HORIZONTAL_PADDING_DP = "horizontal_padding_dp"

        const val DEFAULT_TWO_LINE_SP = 8.5f
        const val DEFAULT_ONE_LINE_SP = 11.5f

        val DEFAULT = PerfMonConfig()

        fun matchNetworkSpeedPreset(base: PerfMonConfig): PerfMonConfig = base.copy(
            layoutMode = LayoutMode.TWO_LINE,
            fontStyle = FontStyle.FOLLOW_SPEED,
            textSizeSp = 7.0f,
            lineSpacingDp = -1.0f,
            boldText = true,
            horizontalPaddingDp = 2,
        ).sanitized()

        fun fromBundle(bundle: Bundle?): PerfMonConfig {
            if (bundle == null) return DEFAULT
            val defaults = DEFAULT
            return PerfMonConfig(
                enabled = bundle.getBoolean(KEY_ENABLED, defaults.enabled),
                showCpu = bundle.getBoolean(KEY_SHOW_CPU, defaults.showCpu),
                showRam = bundle.getBoolean(KEY_SHOW_RAM, defaults.showRam),
                position = Position.fromId(bundle.getString(KEY_POSITION)),
                networkSpeedSide = NetworkSpeedSide.fromId(bundle.getString(KEY_NETWORK_SPEED_SIDE)),
                layoutMode = LayoutMode.fromId(bundle.getString(KEY_LAYOUT_MODE)),
                ramFormat = RamFormat.fromId(bundle.getString(KEY_RAM_FORMAT)),
                labelStyle = LabelStyle.fromId(bundle.getString(KEY_LABEL_STYLE)),
                refreshIntervalMs = bundle.getLong(KEY_REFRESH_INTERVAL_MS, defaults.refreshIntervalMs),
                textSizeSp = bundle.getFloat(KEY_TEXT_SIZE_SP, defaults.textSizeSp),
                lineSpacingDp = bundle.getFloat(KEY_LINE_SPACING_DP, defaults.lineSpacingDp),
                fontStyle = FontStyle.fromId(bundle.getString(KEY_FONT_STYLE)),
                boldText = bundle.getBoolean(KEY_BOLD_TEXT, defaults.boldText),
                horizontalPaddingDp = bundle.getInt(KEY_HORIZONTAL_PADDING_DP, defaults.horizontalPaddingDp),
            ).sanitized()
        }

        fun fromSharedPreferences(prefs: SharedPreferences): PerfMonConfig {
            val defaults = DEFAULT
            return PerfMonConfig(
                enabled = prefs.getBoolean(KEY_ENABLED, defaults.enabled),
                showCpu = prefs.getBoolean(KEY_SHOW_CPU, defaults.showCpu),
                showRam = prefs.getBoolean(KEY_SHOW_RAM, defaults.showRam),
                position = Position.fromId(prefs.getString(KEY_POSITION, defaults.position.id)),
                networkSpeedSide = NetworkSpeedSide.fromId(
                    prefs.getString(KEY_NETWORK_SPEED_SIDE, defaults.networkSpeedSide.id),
                ),
                layoutMode = LayoutMode.fromId(prefs.getString(KEY_LAYOUT_MODE, defaults.layoutMode.id)),
                ramFormat = RamFormat.fromId(prefs.getString(KEY_RAM_FORMAT, defaults.ramFormat.id)),
                labelStyle = LabelStyle.fromId(prefs.getString(KEY_LABEL_STYLE, defaults.labelStyle.id)),
                refreshIntervalMs = prefs.getLong(KEY_REFRESH_INTERVAL_MS, defaults.refreshIntervalMs),
                textSizeSp = prefs.getFloat(KEY_TEXT_SIZE_SP, defaults.textSizeSp),
                lineSpacingDp = prefs.getFloat(KEY_LINE_SPACING_DP, defaults.lineSpacingDp),
                fontStyle = FontStyle.fromId(prefs.getString(KEY_FONT_STYLE, defaults.fontStyle.id)),
                boldText = prefs.getBoolean(KEY_BOLD_TEXT, defaults.boldText),
                horizontalPaddingDp = prefs.getInt(KEY_HORIZONTAL_PADDING_DP, defaults.horizontalPaddingDp),
            ).sanitized()
        }
    }
}
