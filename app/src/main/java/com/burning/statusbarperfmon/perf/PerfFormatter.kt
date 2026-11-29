package com.burning.statusbarperfmon.perf

import com.burning.statusbarperfmon.model.PerfMonConfig
import kotlin.math.roundToInt
import kotlin.math.roundToLong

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
    private val PERCENT_STRINGS: Array<String> = Array(101) { "$it%" }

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
        if (cpuPercent in 0..100) PERCENT_STRINGS[cpuPercent] else "--%"

    fun formatRamValue(config: PerfMonConfig, totalKb: Long, availKb: Long): String {
        if (totalKb <= 0L) {
            return "--%"
        }
        val clampedAvail = availKb.coerceIn(0L, totalKb)
        val usedKb = (totalKb - clampedAvail).coerceAtLeast(0L)
        return when (config.ramFormat) {
            PerfMonConfig.RamFormat.PERCENT -> {
                val percent = ((usedKb * 100.0) / totalKb).roundToInt().coerceIn(0, 100)
                PERCENT_STRINGS[percent]
            }
            PerfMonConfig.RamFormat.USED_TOTAL_GB -> {
                val usedTenths = formatTenthsGb(usedKb)
                val totalTenths = formatTenthsGb(totalKb)
                StringBuilder(12).apply {
                    appendTenths(this, usedTenths)
                    append('/')
                    appendTenths(this, totalTenths)
                    append('G')
                }.toString()
            }
            PerfMonConfig.RamFormat.AVAILABLE_GB -> {
                val availTenths = formatTenthsGb(clampedAvail)
                StringBuilder(8).apply {
                    appendTenths(this, availTenths)
                    append('G')
                }.toString()
            }
        }
    }

    private fun formatTenthsGb(kb: Long): Long =
        ((kb * 10.0) / KB_PER_GIB).roundToLong().coerceAtLeast(0L)

    private fun appendTenths(sb: StringBuilder, tenths: Long) {
        sb.append(tenths / 10L)
        sb.append('.')
        sb.append(tenths % 10L)
    }
}
