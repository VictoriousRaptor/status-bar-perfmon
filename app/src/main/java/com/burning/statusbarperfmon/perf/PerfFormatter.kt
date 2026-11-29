package com.burning.statusbarperfmon.perf

import com.burning.statusbarperfmon.model.PerfMonConfig
import java.util.Locale
import kotlin.math.roundToInt

data class FormattedMetrics(
    val topLine: String,
    val bottomLine: String?,
)

data class MetricParts(
    val label: String,
    val value: String,
)

data class FormattedParts(
    val cpu: MetricParts?,
    val ram: MetricParts?,
)

object PerfFormatter {

    private const val KB_PER_GIB = 1024.0 * 1024.0

    fun format(config: PerfMonConfig, snapshot: PerfSnapshot): FormattedMetrics {
        val parts = formatParts(config, snapshot)
        val cpuText = parts.cpu?.let { "${it.label} ${it.value}" }
        val ramText = parts.ram?.let { "${it.label} ${it.value}" }

        if (cpuText == null && ramText == null) {
            return FormattedMetrics(topLine = "", bottomLine = null)
        }

        return when (config.layoutMode) {
            PerfMonConfig.LayoutMode.TWO_LINE -> {
                if (cpuText != null && ramText != null) {
                    FormattedMetrics(topLine = cpuText, bottomLine = ramText)
                } else {
                    FormattedMetrics(topLine = cpuText ?: ramText.orEmpty(), bottomLine = null)
                }
            }
            PerfMonConfig.LayoutMode.ONE_LINE -> {
                val joined = listOfNotNull(cpuText, ramText).joinToString(" ")
                FormattedMetrics(topLine = joined, bottomLine = null)
            }
        }
    }

    fun formatParts(config: PerfMonConfig, snapshot: PerfSnapshot): FormattedParts {
        val cpu = if (config.showCpu) {
            MetricParts(
                label = labelForCpu(config),
                value = formatCpuValue(snapshot.cpuPercent),
            )
        } else {
            null
        }
        val ram = if (config.showRam) {
            MetricParts(
                label = labelForRam(config),
                value = formatRamValue(config, snapshot.memTotalKb, snapshot.memAvailKb),
            )
        } else {
            null
        }
        return FormattedParts(cpu = cpu, ram = ram)
    }

    fun labelForCpu(config: PerfMonConfig): String = when (config.labelStyle) {
        PerfMonConfig.LabelStyle.FULL -> "CPU"
        PerfMonConfig.LabelStyle.SHORT -> "C"
    }

    fun labelForRam(config: PerfMonConfig): String = when (config.labelStyle) {
        PerfMonConfig.LabelStyle.FULL -> "RAM"
        PerfMonConfig.LabelStyle.SHORT -> "M"
    }

    fun valueWidthTemplate(config: PerfMonConfig, isCpu: Boolean): String {
        if (isCpu) return "100%"
        return when (config.ramFormat) {
            PerfMonConfig.RamFormat.PERCENT -> "100%"
            PerfMonConfig.RamFormat.USED_TOTAL_GB -> "00.0/00.0G"
            PerfMonConfig.RamFormat.AVAILABLE_GB -> "00.0G"
        }
    }

    fun formatCpu(config: PerfMonConfig, cpuPercent: Int): String =
        "${labelForCpu(config)} ${formatCpuValue(cpuPercent)}"

    fun formatRam(config: PerfMonConfig, totalKb: Long, availKb: Long): String =
        "${labelForRam(config)} ${formatRamValue(config, totalKb, availKb)}"

    fun formatCpuValue(cpuPercent: Int): String =
        if (cpuPercent in 0..100) "${cpuPercent}%" else "--%"

    fun formatRamValue(config: PerfMonConfig, totalKb: Long, availKb: Long): String {
        if (totalKb <= 0L) {
            return "--%"
        }
        val clampedAvail = availKb.coerceIn(0L, totalKb)
        val usedKb = (totalKb - clampedAvail).coerceAtLeast(0L)
        return when (config.ramFormat) {
            PerfMonConfig.RamFormat.PERCENT -> {
                val percent = ((usedKb * 100.0) / totalKb).roundToInt().coerceIn(0, 100)
                "${percent}%"
            }
            PerfMonConfig.RamFormat.USED_TOTAL_GB -> {
                val usedGb = usedKb / KB_PER_GIB
                val totalGb = totalKb / KB_PER_GIB
                String.format(Locale.US, "%.1f/%.1fG", usedGb, totalGb)
            }
            PerfMonConfig.RamFormat.AVAILABLE_GB -> {
                val availGb = clampedAvail / KB_PER_GIB
                String.format(Locale.US, "%.1fG", availGb)
            }
        }
    }
}
