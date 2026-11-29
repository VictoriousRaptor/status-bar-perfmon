package com.burning.statusbarperfmon.ui

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.burning.statusbarperfmon.R
import com.burning.statusbarperfmon.model.PerfMonConfig
import com.burning.statusbarperfmon.perf.PerfFormatter
import com.burning.statusbarperfmon.perf.PerfSnapshot
import com.burning.statusbarperfmon.perf.ProcStatSampler
import com.burning.statusbarperfmon.xposed.PerfBridgeProtocol
import com.burning.statusbarperfmon.xposed.PerfMonStatusView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var contentColumn: LinearLayout
    private lateinit var tvDiagFramework: TextView
    private lateinit var tvDiagScope: TextView
    private lateinit var tvDiagSystemUi: TextView
    private lateinit var tvDiagMetrics: TextView
    private lateinit var btnRefreshStatus: MaterialButton
    private lateinit var btnRestartSystemUi: MaterialButton
    private lateinit var btnRequestScope: MaterialButton

    private lateinit var switchEnabled: MaterialSwitch
    private lateinit var switchCpu: MaterialSwitch
    private lateinit var switchRam: MaterialSwitch
    private lateinit var togglePosition: MaterialButtonToggleGroup
    private lateinit var layoutSpeedSide: LinearLayout
    private lateinit var toggleSpeedSide: MaterialButtonToggleGroup
    private lateinit var btnSpeedLeft: MaterialButton
    private lateinit var btnSpeedRight: MaterialButton
    private lateinit var toggleLayout: MaterialButtonToggleGroup
    private lateinit var toggleRamFormat: MaterialButtonToggleGroup
    private lateinit var toggleLabelStyle: MaterialButtonToggleGroup
    private lateinit var toggleInterval: MaterialButtonToggleGroup
    private lateinit var toggleFontStyle: MaterialButtonToggleGroup
    private lateinit var tvTextSizeValue: TextView
    private lateinit var sliderTextSize: Slider
    private lateinit var tvLineSpacingValue: TextView
    private lateinit var sliderLineSpacing: Slider
    private lateinit var switchBold: MaterialSwitch
    private lateinit var tvPaddingValue: TextView
    private lateinit var sliderPadding: Slider
    private lateinit var btnMatchSpeedStyle: MaterialButton
    private lateinit var btnResetDefaults: MaterialButton

    private lateinit var previewLeftDark: LinearLayout
    private lateinit var previewSpeedLeftDark: LinearLayout
    private lateinit var previewSpeedRightDark: LinearLayout
    private lateinit var previewFarRightDark: LinearLayout
    private lateinit var previewLeftLight: LinearLayout
    private lateinit var previewSpeedLeftLight: LinearLayout
    private lateinit var previewSpeedRightLight: LinearLayout
    private lateinit var previewFarRightLight: LinearLayout

    private lateinit var previewDarkView: PerfMonStatusView
    private lateinit var previewLightView: PerfMonStatusView

    private var currentConfig: PerfMonConfig = PerfMonConfig()
    private var lastSyncedConfig: PerfMonConfig? = null
    private var suppressUiEvents = false
    private var boundService: XposedService? = null

    private var sysUiResponded = false
    private var sysUiSupportsRestart = false
    private var sysUiAnchor = "unknown"
    private var sysUiAttachedCount = 0
    private val uiHandler = Handler(Looper.getMainLooper())
    private val pendingSliderSyncRunnable = Runnable { flushConfigSync() }
    private val callerToken: PendingIntent by lazy {
        PendingIntent.getBroadcast(
            applicationContext,
            0,
            Intent(),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
    private var latestSnapshot: PerfSnapshot = PerfSnapshot(
        cpuPercent = 24,
        memTotalKb = 8 * 1024L * 1024L,
        memAvailKb = 3500 * 1024L,
        source = "preview",
    )

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != PerfBridgeProtocol.ACTION_STATUS_REPLY) return
            if (isFinishing || isDestroyed) return
            sysUiResponded = intent.getBooleanExtra(PerfBridgeProtocol.EXTRA_SYSTEMUI_HOOKED, false)
            sysUiSupportsRestart = intent.getBooleanExtra(PerfBridgeProtocol.EXTRA_SUPPORTS_RESTART, false)
            sysUiAnchor = intent.getStringExtra(PerfBridgeProtocol.EXTRA_POSITION_ANCHOR) ?: "unknown"
            sysUiAttachedCount = intent.getIntExtra(PerfBridgeProtocol.EXTRA_ATTACHED_COUNT, 0)
            val cpu = intent.getIntExtra(PerfBridgeProtocol.EXTRA_CPU_PERCENT, -1)
            val totalKb = intent.getLongExtra(PerfBridgeProtocol.EXTRA_MEM_TOTAL_KB, 0L)
            val availKb = intent.getLongExtra(PerfBridgeProtocol.EXTRA_MEM_AVAIL_KB, 0L)
            val source = intent.getStringExtra(PerfBridgeProtocol.EXTRA_CPU_SOURCE) ?: ProcStatSampler.SOURCE_RAM_ONLY
            if (totalKb > 0L || cpu >= 0) {
                latestSnapshot = PerfSnapshot(cpu, totalKb, availKb, source)
                updatePreview()
            }
            renderDiagnostics()
        }
    }

    private class WeakServiceListener(
        activity: MainActivity,
    ) : XposedServiceHelper.OnServiceListener {
        private val activityRef = WeakReference(activity)

        override fun onServiceBind(service: XposedService) {
            val activity = activityRef.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            activity.runOnUiThread {
                val target = activityRef.get() ?: return@runOnUiThread
                if (target.isFinishing || target.isDestroyed) return@runOnUiThread
                target.onXposedServiceBound(service)
            }
        }

        override fun onServiceDied(service: XposedService) {
            val activity = activityRef.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            activity.runOnUiThread {
                val target = activityRef.get() ?: return@runOnUiThread
                if (target.isFinishing || target.isDestroyed) return@runOnUiThread
                target.onXposedServiceDied(service)
            }
        }
    }

    private val serviceListener: XposedServiceHelper.OnServiceListener by lazy {
        WeakServiceListener(this)
    }

    private fun onXposedServiceBound(service: XposedService) {
        boundService = service
        PrefsStore.setXposedService(applicationContext, service)
        currentConfig = PrefsStore.load(applicationContext)
        lastSyncedConfig = currentConfig
        bindConfigToViews(currentConfig)
        updatePreview()
        renderDiagnostics()
        pingSystemUi()
    }

    private fun onXposedServiceDied(service: XposedService) {
        if (boundService === service) {
            boundService = null
            PrefsStore.setXposedService(applicationContext, null)
            renderDiagnostics()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupResponsiveTabletWidth()
        setupEdgeToEdgeInsets()
        setupPreviewViews()

        currentConfig = PrefsStore.load(applicationContext)
        lastSyncedConfig = currentConfig
        bindConfigToViews(currentConfig)
        setupListeners()
        updatePreview()
        renderDiagnostics()

        XposedServiceHelper.registerListener(serviceListener)
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(
            statusReceiver,
            IntentFilter(PerfBridgeProtocol.ACTION_STATUS_REPLY),
            Context.RECEIVER_EXPORTED,
        )
        pingSystemUi()
    }

    override fun onStop() {
        super.onStop()
        uiHandler.removeCallbacks(pendingSliderSyncRunnable)
        flushConfigSync()
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
    }

    private fun bindViews() {
        contentColumn = findViewById(R.id.content_column)
        tvDiagFramework = findViewById(R.id.tv_diag_framework)
        tvDiagScope = findViewById(R.id.tv_diag_scope)
        tvDiagSystemUi = findViewById(R.id.tv_diag_systemui)
        tvDiagMetrics = findViewById(R.id.tv_diag_metrics)
        btnRefreshStatus = findViewById(R.id.btn_refresh_status)
        btnRestartSystemUi = findViewById(R.id.btn_restart_systemui)
        btnRequestScope = findViewById(R.id.btn_request_scope)

        switchEnabled = findViewById(R.id.switch_enabled)
        switchCpu = findViewById(R.id.switch_cpu)
        switchRam = findViewById(R.id.switch_ram)
        togglePosition = findViewById(R.id.toggle_position)
        layoutSpeedSide = findViewById(R.id.layout_speed_side)
        toggleSpeedSide = findViewById(R.id.toggle_speed_side)
        btnSpeedLeft = findViewById(R.id.btn_speed_left)
        btnSpeedRight = findViewById(R.id.btn_speed_right)
        toggleLayout = findViewById(R.id.toggle_layout)
        toggleRamFormat = findViewById(R.id.toggle_ram_format)
        toggleLabelStyle = findViewById(R.id.toggle_label_style)
        toggleInterval = findViewById(R.id.toggle_interval)
        toggleFontStyle = findViewById(R.id.toggle_font_style)
        tvTextSizeValue = findViewById(R.id.tv_text_size_value)
        sliderTextSize = findViewById(R.id.slider_text_size)
        tvLineSpacingValue = findViewById(R.id.tv_line_spacing_value)
        sliderLineSpacing = findViewById(R.id.slider_line_spacing)
        switchBold = findViewById(R.id.switch_bold)
        tvPaddingValue = findViewById(R.id.tv_padding_value)
        sliderPadding = findViewById(R.id.slider_padding)
        btnMatchSpeedStyle = findViewById(R.id.btn_match_speed_style)
        btnResetDefaults = findViewById(R.id.btn_reset_defaults)

        previewLeftDark = findViewById(R.id.preview_slot_left_dark)
        previewSpeedLeftDark = findViewById(R.id.preview_slot_speed_left_dark)
        previewSpeedRightDark = findViewById(R.id.preview_slot_speed_right_dark)
        previewFarRightDark = findViewById(R.id.preview_slot_far_right_dark)
        previewLeftLight = findViewById(R.id.preview_slot_left_light)
        previewSpeedLeftLight = findViewById(R.id.preview_slot_speed_left_light)
        previewSpeedRightLight = findViewById(R.id.preview_slot_speed_right_light)
        previewFarRightLight = findViewById(R.id.preview_slot_far_right_light)
    }

    private fun setupResponsiveTabletWidth() {
        val maxWidthPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            680f,
            resources.displayMetrics,
        ).roundToInt()
        val screenWidthPx = resources.displayMetrics.widthPixels
        val sidePadPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            32f,
            resources.displayMetrics,
        ).roundToInt()
        val targetWidth = min(maxWidthPx, (screenWidthPx - sidePadPx).coerceAtLeast(300))
        contentColumn.layoutParams = contentColumn.layoutParams.apply {
            width = targetWidth
        }
    }

    private fun setupEdgeToEdgeInsets() {
        val scroll = findViewById<ScrollView>(R.id.root_scroll)
        val baseLeft = scroll.paddingLeft
        val baseTop = scroll.paddingTop
        val baseRight = scroll.paddingRight
        val baseBottom = scroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
    }

    private fun setupPreviewViews() {
        previewDarkView = PerfMonStatusView(this).apply { applyTintColor(Color.WHITE) }
        previewLightView = PerfMonStatusView(this).apply { applyTintColor(Color.parseColor("#1A1C1E")) }
    }

    private fun bindConfigToViews(config: PerfMonConfig) {
        suppressUiEvents = true
        try {
            switchEnabled.isChecked = config.enabled
            switchCpu.isChecked = config.showCpu
            switchRam.isChecked = config.showRam

            togglePosition.check(
                when (config.position) {
                    PerfMonConfig.Position.RIGHT_BESIDE_ICONS -> R.id.btn_pos_beside
                    PerfMonConfig.Position.FAR_RIGHT -> R.id.btn_pos_far_right
                    PerfMonConfig.Position.LEFT_AFTER_CLOCK -> R.id.btn_pos_left
                },
            )
            toggleSpeedSide.check(
                when (config.networkSpeedSide) {
                    PerfMonConfig.NetworkSpeedSide.LEFT -> R.id.btn_speed_left
                    PerfMonConfig.NetworkSpeedSide.RIGHT -> R.id.btn_speed_right
                },
            )
            val besideActive = config.position == PerfMonConfig.Position.RIGHT_BESIDE_ICONS
            layoutSpeedSide.alpha = if (besideActive) 1.0f else 0.45f
            btnSpeedLeft.isEnabled = besideActive
            btnSpeedRight.isEnabled = besideActive

            toggleLayout.check(
                when (config.layoutMode) {
                    PerfMonConfig.LayoutMode.TWO_LINE -> R.id.btn_layout_two
                    PerfMonConfig.LayoutMode.ONE_LINE -> R.id.btn_layout_one
                },
            )
            toggleRamFormat.check(
                when (config.ramFormat) {
                    PerfMonConfig.RamFormat.PERCENT -> R.id.btn_ram_percent
                    PerfMonConfig.RamFormat.USED_TOTAL_GB -> R.id.btn_ram_used_total
                    PerfMonConfig.RamFormat.AVAILABLE_GB -> R.id.btn_ram_avail
                },
            )
            toggleLabelStyle.check(
                when (config.labelStyle) {
                    PerfMonConfig.LabelStyle.FULL -> R.id.btn_style_full
                    PerfMonConfig.LabelStyle.SHORT -> R.id.btn_style_short
                },
            )
            toggleInterval.check(
                when (config.refreshIntervalMs) {
                    500L -> R.id.btn_int_500
                    2000L -> R.id.btn_int_2000
                    3000L -> R.id.btn_int_3000
                    else -> R.id.btn_int_1000
                },
            )
            toggleFontStyle.check(
                when (config.fontStyle) {
                    PerfMonConfig.FontStyle.FOLLOW_SPEED -> R.id.btn_font_follow_speed
                    PerfMonConfig.FontStyle.SYSTEM_DEFAULT -> R.id.btn_font_system
                    PerfMonConfig.FontStyle.MISANS -> R.id.btn_font_misans
                    PerfMonConfig.FontStyle.MONOSPACE -> R.id.btn_font_mono
                },
            )

            sliderTextSize.value = config.textSizeSp.coerceIn(5.5f, 14.0f)
            tvTextSizeValue.text = String.format(Locale.US, "文字大小：%.1f sp", config.textSizeSp)

            val twoLine = config.layoutMode == PerfMonConfig.LayoutMode.TWO_LINE && config.showCpu && config.showRam
            sliderLineSpacing.value = config.lineSpacingDp.coerceIn(-3.0f, 4.0f)
            sliderLineSpacing.isEnabled = twoLine
            sliderLineSpacing.alpha = if (twoLine) 1.0f else 0.45f
            tvLineSpacingValue.alpha = if (twoLine) 1.0f else 0.45f
            tvLineSpacingValue.text = String.format(Locale.US, "双行行距：%+.1f dp", config.lineSpacingDp)

            switchBold.isChecked = config.boldText

            sliderPadding.value = config.horizontalPaddingDp.toFloat().coerceIn(0f, 16f)
            tvPaddingValue.text = "左右边距：${config.horizontalPaddingDp} dp"
        } finally {
            suppressUiEvents = false
        }
    }

    private fun setupListeners() {
        btnRefreshStatus.setOnClickListener {
            sysUiResponded = false
            sysUiSupportsRestart = false
            renderDiagnostics()
            pingSystemUi()
        }

        btnRestartSystemUi.setOnClickListener {
            confirmAndRestartSystemUi()
        }

        btnRequestScope.setOnClickListener {
            val service = boundService ?: return@setOnClickListener
            try {
                service.requestScope(
                    listOf(PerfBridgeProtocol.SYSTEMUI_PACKAGE, PerfBridgeProtocol.ANDROID_PACKAGE),
                    object : XposedService.OnScopeEventListener {
                        override fun onScopeRequestApproved(approved: MutableList<String>) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Toast.makeText(
                                    this@MainActivity,
                                    "已授权作用域：$approved，重启系统或 SystemUI 后生效",
                                    Toast.LENGTH_LONG,
                                ).show()
                                renderDiagnostics()
                            }
                        }

                        override fun onScopeRequestFailed(message: String) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Toast.makeText(
                                    this@MainActivity,
                                    "作用域申请未通过：$message",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    },
                )
            } catch (t: Throwable) {
                Toast.makeText(this, "申请失败：${t.message}", Toast.LENGTH_SHORT).show()
            }
        }

        switchEnabled.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) applyUiChange(currentConfig.copy(enabled = checked))
        }
        switchCpu.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) applyUiChange(currentConfig.copy(showCpu = checked))
        }
        switchRam.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) applyUiChange(currentConfig.copy(showRam = checked))
        }

        togglePosition.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val pos = when (checkedId) {
                R.id.btn_pos_far_right -> PerfMonConfig.Position.FAR_RIGHT
                R.id.btn_pos_left -> PerfMonConfig.Position.LEFT_AFTER_CLOCK
                else -> PerfMonConfig.Position.RIGHT_BESIDE_ICONS
            }
            applyUiChange(currentConfig.copy(position = pos))
        }

        toggleSpeedSide.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val side = if (checkedId == R.id.btn_speed_right) {
                PerfMonConfig.NetworkSpeedSide.RIGHT
            } else {
                PerfMonConfig.NetworkSpeedSide.LEFT
            }
            applyUiChange(currentConfig.copy(networkSpeedSide = side))
        }

        toggleLayout.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btn_layout_one) {
                PerfMonConfig.LayoutMode.ONE_LINE
            } else {
                PerfMonConfig.LayoutMode.TWO_LINE
            }
            val suggestedSize = when {
                mode == PerfMonConfig.LayoutMode.ONE_LINE && currentConfig.textSizeSp <= 9.5f ->
                    PerfMonConfig.DEFAULT_ONE_LINE_SP
                mode == PerfMonConfig.LayoutMode.TWO_LINE && currentConfig.textSizeSp >= 10.5f ->
                    PerfMonConfig.DEFAULT_TWO_LINE_SP
                else -> currentConfig.textSizeSp
            }
            applyUiChange(currentConfig.copy(layoutMode = mode, textSizeSp = suggestedSize))
        }

        toggleRamFormat.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val format = when (checkedId) {
                R.id.btn_ram_used_total -> PerfMonConfig.RamFormat.USED_TOTAL_GB
                R.id.btn_ram_avail -> PerfMonConfig.RamFormat.AVAILABLE_GB
                else -> PerfMonConfig.RamFormat.PERCENT
            }
            applyUiChange(currentConfig.copy(ramFormat = format))
        }

        toggleLabelStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val style = if (checkedId == R.id.btn_style_short) {
                PerfMonConfig.LabelStyle.SHORT
            } else {
                PerfMonConfig.LabelStyle.FULL
            }
            applyUiChange(currentConfig.copy(labelStyle = style))
        }

        toggleInterval.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val interval = when (checkedId) {
                R.id.btn_int_500 -> 500L
                R.id.btn_int_2000 -> 2000L
                R.id.btn_int_3000 -> 3000L
                else -> 1000L
            }
            applyUiChange(currentConfig.copy(refreshIntervalMs = interval))
        }

        toggleFontStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressUiEvents || !isChecked) return@addOnButtonCheckedListener
            val font = when (checkedId) {
                R.id.btn_font_system -> PerfMonConfig.FontStyle.SYSTEM_DEFAULT
                R.id.btn_font_misans -> PerfMonConfig.FontStyle.MISANS
                R.id.btn_font_mono -> PerfMonConfig.FontStyle.MONOSPACE
                else -> PerfMonConfig.FontStyle.FOLLOW_SPEED
            }
            applyUiChange(currentConfig.copy(fontStyle = font))
        }

        val sliderTouchListener = object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit

            override fun onStopTrackingTouch(slider: Slider) {
                if (suppressUiEvents) return
                uiHandler.removeCallbacks(pendingSliderSyncRunnable)
                flushConfigSync()
            }
        }

        sliderTextSize.addOnChangeListener { _, value, fromUser ->
            if (!suppressUiEvents && fromUser) {
                onSliderPreviewChanged(currentConfig.copy(textSizeSp = value)) {
                    tvTextSizeValue.text = String.format(Locale.US, "文字大小：%.1f sp", it.textSizeSp)
                }
            }
        }
        sliderTextSize.addOnSliderTouchListener(sliderTouchListener)

        sliderLineSpacing.addOnChangeListener { _, value, fromUser ->
            if (!suppressUiEvents && fromUser) {
                onSliderPreviewChanged(currentConfig.copy(lineSpacingDp = value)) {
                    tvLineSpacingValue.text = String.format(Locale.US, "双行行距：%+.1f dp", it.lineSpacingDp)
                }
            }
        }
        sliderLineSpacing.addOnSliderTouchListener(sliderTouchListener)

        switchBold.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) applyUiChange(currentConfig.copy(boldText = checked))
        }

        sliderPadding.addOnChangeListener { _, value, fromUser ->
            if (!suppressUiEvents && fromUser) {
                onSliderPreviewChanged(currentConfig.copy(horizontalPaddingDp = value.roundToInt())) {
                    tvPaddingValue.text = "左右边距：${it.horizontalPaddingDp} dp"
                }
            }
        }
        sliderPadding.addOnSliderTouchListener(sliderTouchListener)

        btnMatchSpeedStyle.setOnClickListener {
            applyUiChange(PerfMonConfig.matchNetworkSpeedPreset(currentConfig))
            Toast.makeText(this, "已应用原生网速同款样式（7.0sp / -1.0dp 行距）", Toast.LENGTH_SHORT).show()
        }

        btnResetDefaults.setOnClickListener {
            applyUiChange(PerfMonConfig())
        }
    }

    private fun onSliderPreviewChanged(
        next: PerfMonConfig,
        updateLabel: (PerfMonConfig) -> Unit,
    ) {
        val sanitized = next.sanitized()
        currentConfig = sanitized
        updateLabel(sanitized)
        updatePreview()
        uiHandler.removeCallbacks(pendingSliderSyncRunnable)
        uiHandler.postDelayed(pendingSliderSyncRunnable, SLIDER_DEBOUNCE_MS)
    }

    private fun flushConfigSync() {
        val config = currentConfig
        if (config == lastSyncedConfig) return
        lastSyncedConfig = config
        PrefsStore.save(applicationContext, config)
        broadcastConfig(config)
    }

    private fun applyUiChange(next: PerfMonConfig) {
        uiHandler.removeCallbacks(pendingSliderSyncRunnable)
        currentConfig = next.sanitized()
        bindConfigToViews(currentConfig)
        updatePreview()
        flushConfigSync()
    }

    private fun broadcastConfig(config: PerfMonConfig) {
        val intent = Intent(PerfBridgeProtocol.ACTION_CONFIG_CHANGED).apply {
            setPackage(PerfBridgeProtocol.SYSTEMUI_PACKAGE)
            putExtras(config.toBundle())
            putExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN, callerToken)
        }
        sendBroadcast(intent)
    }

    private fun pingSystemUi() {
        val intent = Intent(PerfBridgeProtocol.ACTION_QUERY_STATUS).apply {
            setPackage(PerfBridgeProtocol.SYSTEMUI_PACKAGE)
            putExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN, callerToken)
        }
        sendBroadcast(intent)
    }

    private fun confirmAndRestartSystemUi() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_restart_systemui_title)
            .setMessage(R.string.dialog_restart_systemui_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_confirm_restart) { _, _ ->
                executeRestartSystemUi()
            }
            .show()
    }

    private fun executeRestartSystemUi() {
        if (sysUiSupportsRestart) {
            val intent = Intent(PerfBridgeProtocol.ACTION_RESTART_SYSTEMUI).apply {
                setPackage(PerfBridgeProtocol.SYSTEMUI_PACKAGE)
                putExtra(PerfBridgeProtocol.EXTRA_CALLER_TOKEN, callerToken)
            }
            sendBroadcast(intent)
            uiHandler.postDelayed({ pingSystemUi() }, 1200L)
            return
        }

        Thread {
            val succeeded = try {
                val proc = ProcessBuilder(
                    "su",
                    "-c",
                    "pkill -x com.android.systemui || killall com.android.systemui",
                )
                    .redirectErrorStream(true)
                    .start()
                val finished = proc.waitFor(5, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                }
                finished && proc.exitValue() == 0
            } catch (_: Throwable) {
                false
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (succeeded) {
                    uiHandler.postDelayed({ pingSystemUi() }, 1500L)
                } else {
                    Toast.makeText(
                        this,
                        "无法重启系统界面：需要授予 Root 权限，或先重启设备加载新版模块",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    private fun updatePreview() {
        val (targetDark, targetLight) = when (currentConfig.position) {
            PerfMonConfig.Position.RIGHT_BESIDE_ICONS -> {
                if (currentConfig.networkSpeedSide == PerfMonConfig.NetworkSpeedSide.RIGHT) {
                    previewSpeedRightDark to previewSpeedRightLight
                } else {
                    previewSpeedLeftDark to previewSpeedLeftLight
                }
            }
            PerfMonConfig.Position.FAR_RIGHT -> previewFarRightDark to previewFarRightLight
            PerfMonConfig.Position.LEFT_AFTER_CLOCK -> previewLeftDark to previewLeftLight
        }
        moveView(previewDarkView, targetDark)
        moveView(previewLightView, targetLight)

        previewDarkView.applyConfig(currentConfig)
        previewLightView.applyConfig(currentConfig)
        previewDarkView.updateMetrics(currentConfig, latestSnapshot)
        previewLightView.updateMetrics(currentConfig, latestSnapshot)
    }

    private fun moveView(view: View, parent: ViewGroup) {
        val existingParent = view.parent as? ViewGroup
        if (existingParent === parent) return
        existingParent?.removeView(view)
        parent.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun renderDiagnostics() {
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val warnColor = ContextCompat.getColor(this, R.color.status_warn)
        val errColor = ContextCompat.getColor(this, R.color.status_err)

        val service = boundService
        if (service != null) {
            tvDiagFramework.text = "LSPosed 服务：已激活 (${service.frameworkName} ${service.frameworkVersion} / API ${service.apiVersion})"
            tvDiagFramework.setTextColor(okColor)

            val scopes = service.scope
            val hasSysUi = scopes.contains(PerfBridgeProtocol.SYSTEMUI_PACKAGE)
            val hasAndroid = scopes.contains(PerfBridgeProtocol.ANDROID_PACKAGE)
            tvDiagScope.text = "作用域：系统界面=${if (hasSysUi) "已勾选" else "未勾选"}，系统框架=${if (hasAndroid) "已勾选" else "未勾选"}"
            tvDiagScope.setTextColor(if (hasSysUi && hasAndroid) okColor else warnColor)
            btnRequestScope.visibility = if (hasSysUi && hasAndroid) View.GONE else View.VISIBLE
        } else {
            tvDiagFramework.text = "LSPosed 服务：未连接（请在 LSPosed 管理器中启用本模块并勾选系统界面与系统框架）"
            tvDiagFramework.setTextColor(errColor)
            tvDiagScope.text = "推荐作用域：${PerfBridgeProtocol.SYSTEMUI_PACKAGE} + ${PerfBridgeProtocol.ANDROID_PACKAGE}"
            tvDiagScope.setTextColor(warnColor)
            btnRequestScope.visibility = View.GONE
        }

        if (sysUiResponded) {
            val sourceLabel = when (latestSnapshot.source) {
                ProcStatSampler.SOURCE_BINDER -> "system_server Binder（完整 CPU+RAM）"
                ProcStatSampler.SOURCE_PROC -> "直读 /proc/stat（完整 CPU+RAM）"
                else -> "仅内存回退模式（请勾选“系统框架”并重启平板以启用 CPU 采集）"
            }
            tvDiagSystemUi.text = "SystemUI 注入：已挂载 (锚点=$sysUiAnchor, 实例=$sysUiAttachedCount)"
            tvDiagSystemUi.setTextColor(okColor)

            val formattedCpu = PerfFormatter.formatCpu(currentConfig, latestSnapshot.cpuPercent)
            val formattedRam = PerfFormatter.formatRam(currentConfig, latestSnapshot.memTotalKb, latestSnapshot.memAvailKb)
            tvDiagMetrics.text = "实时采样：$formattedCpu | $formattedRam | 来源=$sourceLabel"
            tvDiagMetrics.setTextColor(
                if (latestSnapshot.source == ProcStatSampler.SOURCE_RAM_ONLY) warnColor else okColor,
            )
        } else {
            tvDiagSystemUi.text = "SystemUI 注入：尚未收到状态栏响应（勾选作用域后重启平板即可生效）"
            tvDiagSystemUi.setTextColor(warnColor)
            tvDiagMetrics.text = "实时采样：等待 SystemUI 连接"
            tvDiagMetrics.setTextColor(warnColor)
        }
    }

    private companion object {
        const val SLIDER_DEBOUNCE_MS = 150L
    }
}
