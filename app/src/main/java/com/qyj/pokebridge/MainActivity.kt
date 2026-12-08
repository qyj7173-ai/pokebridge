package com.qyj.pokebridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.qyj.pokebridge.data.ConfigStore
import com.qyj.pokebridge.data.DispatchMode
import com.qyj.pokebridge.data.HealthInfo
import com.qyj.pokebridge.data.PokeConfig
import com.qyj.pokebridge.data.PokeResponse
import com.qyj.pokebridge.data.PresetNode
import com.qyj.pokebridge.data.PreviewInfo
import com.qyj.pokebridge.data.ProjectItem
import com.qyj.pokebridge.databinding.ActivityMainBinding
import com.qyj.pokebridge.net.PokeClient
import com.qyj.pokebridge.ui.ChronoTriggerView
import com.qyj.pokebridge.ui.HapticEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configStore: ConfigStore
    private lateinit var hapticEngine: HapticEngine
    private lateinit var config: PokeConfig

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var healthJob: Job? = null
    private var previewJob: Job? = null
    private var pokeJob: Job? = null
    private var snapshotJob: Job? = null
    private var mailSyncJob: Job? = null
    private var resetTriggerJob: Job? = null

    private var currentProjects: List<ProjectItem> = emptyList()
    private val telemetryLines = ArrayDeque<String>()
    private var isDrawerExpanded: Boolean = false
    private var isTokenVisible: Boolean = false
    private var isSyncingInputs: Boolean = false
    private var isSyncingMailSwitch: Boolean = false
    private var isSyncingFileSwitch: Boolean = false
    private var isSyncingRequestedFiles: Boolean = false
    private var isSyncingQuickPrompt: Boolean = false
    private var pendingAutoPoke: Boolean = false

    private val isLandscapeLayout: Boolean
        get() = binding.btnLandCycleNode != null

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configStore = ConfigStore(this)
        hapticEngine = HapticEngine(this)
        config = configStore.load()
        currentProjects = configStore.loadCachedProjects().map { name ->
            ProjectItem(name = name, hasTask = false, fileAgeSec = -1L, sizeBytes = 0L)
        }

        if (savedInstanceState != null) {
            isDrawerExpanded = savedInstanceState.getBoolean(STATE_DRAWER_EXPANDED, false)
            savedInstanceState.getStringArrayList(STATE_TELEMETRY_LINES)?.let { saved ->
                telemetryLines.clear()
                telemetryLines.addAll(saved.takeLast(MAX_LOG_LINES))
            }
        } else {
            pendingAutoPoke = shouldAutoPoke(intent)
            consumeAutoPokeIntent(intent)
        }

        applyEdgeToEdgeInsets()
        bindInteractions()
        renderNodeControls()
        renderProjectSelector()
        renderDispatchModeUi()
        renderMailGateUi()
        syncCalibrationInputs()
        setDrawerVisible(isDrawerExpanded, animateHaptic = false)

        if (telemetryLines.isEmpty()) {
            appendLog("BOOT · ${PresetNode.fromId(config.nodeId).label} (${config.nodeAddress})")
        } else {
            renderTelemetryLog()
        }

        runHealthProbe(triggerPreviewOnSuccess = true)

        if (pendingAutoPoke) {
            pendingAutoPoke = false
            appendLog("SHORTCUT · 检测到快速唤醒指令，自动发射")
            binding.chronoTrigger.post { dispatchPoke(force = false) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldAutoPoke(intent)) {
            consumeAutoPokeIntent(intent)
            appendLog("SHORTCUT · 收到快速唤醒指令")
            dispatchPoke(force = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DRAWER_EXPANDED, isDrawerExpanded)
        outState.putStringArrayList(STATE_TELEMETRY_LINES, ArrayList(telemetryLines))
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val target: View = binding.rootContainer ?: binding.root
        val baseLeft = target.paddingLeft
        val baseTop = target.paddingTop
        val baseRight = target.paddingRight
        val baseBottom = target.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(target) { view, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseLeft + sysBars.left,
                baseTop + sysBars.top,
                baseRight + sysBars.right,
                baseBottom + sysBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(target)
    }

    private fun bindInteractions() {
        binding.tvStatusPill.setOnClickListener {
            hapticEngine.onKeyDown()
            runHealthProbe(triggerPreviewOnSuccess = true)
        }

        binding.btnCalibration?.setOnClickListener {
            setDrawerVisible(!isDrawerExpanded, animateHaptic = true)
        }

        binding.btnLandCycleNode?.setOnClickListener {
            cycleLandscapeNode()
        }

        binding.switchMailReport?.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingMailSwitch) return@setOnCheckedChangeListener
            onMailSwitchToggled(isChecked)
        }

        binding.tvLandMailPill?.setOnClickListener {
            onMailSwitchToggled(!config.mailEnabled)
        }

        binding.switchFileAttach?.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingFileSwitch) return@setOnCheckedChangeListener
            onFileAttachToggled(isChecked)
        }

        binding.tvLandFilePill?.setOnClickListener {
            onFileAttachToggled(!config.sendFileEnabled)
        }

        binding.btnModeWorkspace.setOnClickListener {
            selectWorkspaceMode()
        }

        binding.btnModeLightweight.setOnClickListener {
            selectLightweightMode()
        }

        binding.btnModeQuick.setOnClickListener {
            selectQuickMode()
        }

        binding.projectDropdownBar.setOnClickListener {
            if (config.dispatchMode == DispatchMode.WORKSPACE) {
                hapticEngine.onKeyDown()
                showProjectDropdownDialog()
            }
        }

        binding.etRequestedFiles?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingRequestedFiles) return
                config = config.copy(requestedFiles = s?.toString().orEmpty())
            }
        })

        binding.btnRefreshPreview?.setOnClickListener {
            hapticEngine.onKeyDown()
            refreshPreview()
        }

        binding.etQuickPrompt?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingQuickPrompt) return
                val text = s?.toString().orEmpty()
                config = config.copy(lastQuickPrompt = text)
                configStore.saveLastQuickPrompt(text)
            }
        })

        binding.btnClearQuickPrompt?.setOnClickListener {
            hapticEngine.onKeyDown()
            config = config.copy(lastQuickPrompt = "")
            configStore.saveLastQuickPrompt("")
            isSyncingQuickPrompt = true
            try {
                binding.etQuickPrompt?.setText("")
            } finally {
                isSyncingQuickPrompt = false
            }
            binding.etQuickPrompt?.requestFocus()
        }

        binding.etCustomRelPath?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingInputs) return
                updateResolvedPathPreview(s?.toString().orEmpty())
            }
        })

        binding.btnToggleToken?.setOnClickListener {
            hapticEngine.onKeyDown()
            toggleTokenVisibility()
        }

        binding.btnSaveConfig?.setOnClickListener {
            hapticEngine.onKeyDown()
            applyCalibrationConfig()
        }

        binding.btnReadSnapshot?.setOnClickListener {
            hapticEngine.onKeyDown()
            readSnapshot()
        }

        binding.btnCopyLog?.setOnClickListener {
            hapticEngine.onKeyDown()
            copyTelemetryLog()
        }

        binding.btnClearLog?.setOnClickListener {
            hapticEngine.onKeyDown()
            telemetryLines.clear()
            appendLog("LOG · 已清空回执记录")
        }

        binding.chronoTrigger.hapticEngine = hapticEngine
        binding.chronoTrigger.onTapDispatch = { dispatchPoke(force = false) }
        binding.chronoTrigger.onForceDispatch = { dispatchPoke(force = true) }
        binding.chronoTrigger.onSafetyBlockedHint = {
            appendLog("SAFE · 机械保险闭锁中，请沿表盘外圈顺时针旋拧上膛")
        }
    }

    // =========================
    // 1. 节点与项目胶囊
    // =========================

    private fun renderNodeControls() {
        val activePreset = PresetNode.fromId(config.nodeId)

        // 横屏紧凑轮换按钮
        binding.btnLandCycleNode?.text = activePreset.label

        // 竖屏节点胶囊条
        val container = binding.nodePillContainer ?: return
        container.removeAllViews()
        PresetNode.entries.forEachIndexed { index, preset ->
            val pill = buildPillView(
                text = preset.label,
                selected = preset == activePreset,
                compact = false,
                addStartMargin = index > 0
            )
            pill.setOnClickListener {
                selectNode(preset)
            }
            container.addView(pill)
        }
    }

    private fun selectNode(preset: PresetNode) {
        hapticEngine.onKeyDown()
        val nextAddress = when (preset) {
            PresetNode.CUSTOM -> config.customAddress.ifBlank { config.nodeAddress }
            else -> preset.defaultAddress
        }
        config = config.copy(
            nodeId = preset.id,
            nodeAddress = nextAddress
        )
        configStore.save(config)
        renderNodeControls()
        syncCalibrationInputs()

        if (preset == PresetNode.CUSTOM && config.customAddress.isBlank()) {
            setDrawerVisible(true, animateHaptic = false)
            binding.etNodeAddress?.requestFocus()
            appendLog("NODE · 请在校准抽屉填入自定义节点地址")
            return
        }

        appendLog("NODE · 切换至 ${preset.label} (${config.nodeAddress})")
        runHealthProbe(triggerPreviewOnSuccess = true)
    }

    private fun cycleLandscapeNode() {
        val candidates = PresetNode.entries.filter { preset ->
            preset != PresetNode.CUSTOM || config.customAddress.isNotBlank()
        }
        if (candidates.isEmpty()) return
        val currentIdx = candidates.indexOfFirst { it.id == config.nodeId }
        val nextPreset = candidates[(currentIdx + 1) % candidates.size]
        selectNode(nextPreset)
    }

    private fun workspaceProjectItems(): List<ProjectItem> = buildList {
        addAll(currentProjects.filterNot { it.name.equals("General", ignoreCase = true) })
        if (none { it.name.equals(config.selectedProject, ignoreCase = true) } &&
            config.selectedProject.isNotBlank() &&
            !config.selectedProject.equals("General", ignoreCase = true)
        ) {
            add(
                ProjectItem(
                    name = config.selectedProject,
                    hasTask = false,
                    fileAgeSec = -1L,
                    sizeBytes = 0L
                )
            )
        }
    }

    private fun renderProjectSelector() {
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val vermilion = ContextCompat.getColor(this, R.color.accent_vermilion)
        val emerald = ContextCompat.getColor(this, R.color.phosphor_emerald)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        val isWorkspace = config.dispatchMode == DispatchMode.WORKSPACE
        val isLightweight = config.dispatchMode == DispatchMode.LIGHTWEIGHT
        val isQuick = config.dispatchMode == DispatchMode.QUICK

        binding.btnModeWorkspace.apply {
            isSelected = isWorkspace
            setTextColor(if (isWorkspace) textPrimary else textSecondary)
        }
        binding.btnModeLightweight.apply {
            isSelected = isLightweight
            setTextColor(if (isLightweight) textPrimary else textSecondary)
        }
        binding.btnModeQuick.apply {
            isSelected = isQuick
            setTextColor(if (isQuick) vermilion else textSecondary)
        }

        if (isWorkspace) {
            val items = workspaceProjectItems()
            val activeName = config.selectedProject.takeIf {
                it.isNotBlank() && !it.equals("General", ignoreCase = true)
            } ?: items.firstOrNull()?.name ?: ConfigStore.DEFAULT_PROJECT
            val matched = items.firstOrNull { it.name.equals(activeName, ignoreCase = true) }
            val hasTask = matched?.hasTask == true

            binding.projectDropdownBar.isEnabled = true
            binding.projectDropdownBar.alpha = 1.0f
            binding.viewProjectDot.backgroundTintList = ColorStateList.valueOf(if (hasTask) emerald else muted)
            binding.tvProjectSelected.text = activeName
            binding.tvProjectSelected.setTextColor(textPrimary)
            binding.tvProjectTaskBadge?.text = matched?.latestTaskFile.orEmpty().ifBlank {
                if (hasTask) "READY" else ""
            }
            binding.tvProjectChevron.visibility = View.VISIBLE
        } else {
            binding.projectDropdownBar.isEnabled = false
            binding.projectDropdownBar.alpha = 0.52f
            binding.viewProjectDot.backgroundTintList = ColorStateList.valueOf(muted)
            binding.tvProjectSelected.text = if (isLandscapeLayout) "General (锁定)" else "General · 模式锁定"
            binding.tvProjectSelected.setTextColor(textSecondary)
            binding.tvProjectTaskBadge?.text = if (isQuick) "QUICK" else "LIGHTWEIGHT"
            binding.tvProjectChevron.visibility = View.GONE
        }
    }

    private fun showProjectDropdownDialog() {
        if (isFinishing || isDestroyed) return
        val items = workspaceProjectItems()
        if (items.isEmpty()) {
            Toast.makeText(this, "暂无可选项目，请先连接节点刷新", Toast.LENGTH_SHORT).show()
            return
        }

        val plateBg = ContextCompat.getColor(this, R.color.surface_plate)
        val borderColor = ContextCompat.getColor(this, R.color.border_etched)
        val activeRowBg = ContextCompat.getColor(this, R.color.surface_pill_active)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val textMuted = ContextCompat.getColor(this, R.color.text_muted)
        val vermilion = ContextCompat.getColor(this, R.color.accent_vermilion)
        val emerald = ContextCompat.getColor(this, R.color.phosphor_emerald)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(plateBg)
                setStroke(dp(1), borderColor)
            }
        }

        val header = TextView(this).apply {
            text = "SELECT TARGET PROJECT (${items.size})"
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.14f
            setTextColor(textMuted)
            setPadding(dp(6), dp(2), dp(6), dp(8))
        }
        root.addView(header)

        val maxScrollPx = minOf(dp(320), (resources.displayMetrics.heightPixels * 0.62f).toInt())
        val scrollView = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
        }
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(listLayout)

        lateinit var dialog: AlertDialog
        items.forEachIndexed { index, item ->
            val isSelectedItem = item.name.equals(config.selectedProject, ignoreCase = true)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(44)
                setPadding(dp(8), dp(8), dp(10), dp(8))
                isClickable = true
                isFocusable = true
                if (isSelectedItem) {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(8).toFloat()
                        setColor(activeRowBg)
                        setStroke(dp(1), borderColor)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index > 0) topMargin = dp(4)
                }
            }

            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(3), dp(20)).apply {
                    marginEnd = dp(8)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(vermilion)
                }
                visibility = if (isSelectedItem) View.VISIBLE else View.INVISIBLE
            }
            row.addView(bar)

            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                    marginEnd = dp(8)
                }
                setBackgroundResource(R.drawable.bg_mail_dot)
                backgroundTintList = ColorStateList.valueOf(if (item.hasTask) emerald else textMuted)
            }
            row.addView(dot)

            val nameTv = TextView(this).apply {
                text = item.name
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(textPrimary)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(nameTv)

            if (item.latestTaskFile.isNotBlank()) {
                val badgeTv = TextView(this).apply {
                    text = item.latestTaskFile
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTextColor(textSecondary)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = dp(128)
                    setPadding(dp(8), 0, 0, 0)
                }
                row.addView(badgeTv)
            }

            if (isSelectedItem) {
                val checkTv = TextView(this).apply {
                    text = "✓"
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(vermilion)
                    setPadding(dp(8), 0, 0, 0)
                }
                row.addView(checkTv)
            }

            row.setOnClickListener {
                dialog.dismiss()
                selectProject(item.name)
            }
            listLayout.addView(row)
        }

        val estimatedHeight = items.size * dp(48)
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (estimatedHeight > maxScrollPx) maxScrollPx else LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        dialog = AlertDialog.Builder(this)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun selectWorkspaceMode() {
        hapticEngine.onKeyDown()
        val items = workspaceProjectItems()
        val targetProj = config.selectedProject.takeIf {
            it.isNotBlank() && !it.equals("General", ignoreCase = true)
        } ?: items.firstOrNull()?.name ?: ConfigStore.DEFAULT_PROJECT
        config = config.copy(
            dispatchMode = DispatchMode.WORKSPACE,
            selectedProject = targetProj
        )
        configStore.save(config)
        renderProjectSelector()
        renderDispatchModeUi()
        updateResolvedPathPreview(config.customRelPath)
        appendLog("MODE · 工作区施工单 ($targetProj)")
        refreshPreview()
    }

    private fun selectLightweightMode() {
        hapticEngine.onKeyDown()
        config = config.copy(
            dispatchMode = DispatchMode.LIGHTWEIGHT,
            selectedProject = "General"
        )
        configStore.save(config)
        renderProjectSelector()
        renderDispatchModeUi()
        appendLog("MODE · 轻量杂项池 (General · 新建对话)")
        refreshPreview()
    }

    private fun selectQuickMode() {
        hapticEngine.onKeyDown()
        config = config.copy(dispatchMode = DispatchMode.QUICK)
        configStore.save(config)
        renderProjectSelector()
        renderDispatchModeUi()
        appendLog("MODE · 随手自由快发 (免云盘 · 新建对话)")
        binding.etQuickPrompt?.requestFocus()
    }

    private fun selectProject(projectName: String) {
        if (projectName.isBlank()) return
        hapticEngine.onKeyDown()
        config = config.copy(
            dispatchMode = DispatchMode.WORKSPACE,
            selectedProject = projectName
        )
        configStore.save(config)
        renderProjectSelector()
        renderDispatchModeUi()
        updateResolvedPathPreview(config.customRelPath)
        appendLog("PROJ · 目标切换为 $projectName")
        refreshPreview()
    }

    private fun renderDispatchModeUi() {
        val isQuick = config.dispatchMode == DispatchMode.QUICK
        binding.previewCard?.visibility = if (isQuick) View.GONE else View.VISIBLE
        binding.quickPromptCard?.visibility = if (isQuick) View.VISIBLE else View.GONE

        isSyncingQuickPrompt = true
        try {
            if (binding.etQuickPrompt?.text?.toString() != config.lastQuickPrompt) {
                binding.etQuickPrompt?.setText(config.lastQuickPrompt)
                binding.etQuickPrompt?.setSelection(config.lastQuickPrompt.length)
            }
        } finally {
            isSyncingQuickPrompt = false
        }

        if (isQuick) {
            binding.chronoTrigger.setTaskCompletedHint(false)
            if (isLandscapeLayout) {
                val draft = config.lastQuickPrompt.trim()
                binding.tvPreviewTitle.text = if (draft.isNotEmpty()) {
                    "随手 · ${draft.take(22)}"
                } else {
                    "请在主屏输入随手内容"
                }
                binding.tvPreviewTitle.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (draft.isNotEmpty()) R.color.text_primary else R.color.text_secondary
                    )
                )
                binding.tvPreviewMeta.text = "QUICK"
            }
        }
    }

    private fun buildPillView(
        text: String,
        selected: Boolean,
        compact: Boolean,
        addStartMargin: Boolean,
        quickStyle: Boolean = false
    ): TextView {
        val heightDp = if (compact) 30 else 32
        val padHDp = if (compact) 10 else 12
        val marginStartDp = if (addStartMargin) 8 else 0

        return TextView(this).apply {
            this.text = text
            isSelected = selected
            isClickable = true
            isFocusable = true
            gravity = Gravity.CENTER
            maxLines = 1
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 10.5f else 11.5f)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    when {
                        selected && quickStyle -> R.color.accent_vermilion
                        selected -> R.color.text_primary
                        else -> R.color.text_secondary
                    }
                )
            )
            setBackgroundResource(if (quickStyle) R.drawable.bg_pill_quick else R.drawable.bg_pill_selector)
            setPadding(dp(padHDp), 0, dp(padHDp), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(heightDp)
            ).apply {
                marginStart = dp(marginStartDp)
            }
        }
    }

    // =========================
    // 2. 健康探针与施工单预览
    // =========================

    private fun runHealthProbe(triggerPreviewOnSuccess: Boolean) {
        healthJob?.cancel()
        setStatusPill("◌ PROBING...", R.color.phosphor_amber)

        val snapshotConfig = config
        healthJob = uiScope.launch {
            val info = PokeClient.health(snapshotConfig)
            applyHealthInfo(info, triggerPreviewOnSuccess)
        }
    }

    private fun applyHealthInfo(info: HealthInfo, triggerPreviewOnSuccess: Boolean) {
        if (!info.online) {
            setStatusPill("○ OFFLINE", R.color.phosphor_crimson)
            binding.tvPreviewTitle.text = "节点离线"
            binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            binding.tvPreviewMeta.text = info.errorMessage.ifBlank { "无法连接至目标节点" }
            appendLog("PROBE FAIL · ${info.errorMessage}")
            return
        }

        val statusLabel = when {
            !info.bridgeExists -> "▲ NO BRIDGE · ${info.rttMs}ms"
            info.antigravityRunning -> "● ONLINE · ${info.rttMs}ms"
            else -> "◐ STANDBY · ${info.rttMs}ms"
        }
        val statusColor = when {
            !info.bridgeExists -> R.color.phosphor_amber
            info.antigravityRunning -> R.color.phosphor_emerald
            else -> R.color.phosphor_amber
        }
        setStatusPill(statusLabel, statusColor)

        if (info.projects.isNotEmpty()) {
            val filtered = info.projects.filterNot { it.name.equals("General", ignoreCase = true) }
            currentProjects = filtered
            configStore.saveCachedProjects(filtered.map { it.name })
            if (config.dispatchMode == DispatchMode.WORKSPACE &&
                filtered.isNotEmpty() &&
                filtered.none { it.name == config.selectedProject }
            ) {
                config = config.copy(selectedProject = filtered.first().name)
                configStore.save(config)
                updateResolvedPathPreview(config.customRelPath)
            }
            renderProjectSelector()
        }

        val host = info.hostname.ifBlank { config.nodeAddress }
        val agyState = if (info.antigravityRunning) "AGY:ON" else "AGY:IDLE"
        val armedSuffix = if (info.armedMailProjects.isNotEmpty()) {
            " · ARMED[${info.armedMailProjects.joinToString(",")}]"
        } else {
            ""
        }
        appendLog("PROBE OK · $host · ${info.rttMs}ms · $agyState · ${info.dispatchMode}$armedSuffix")

        if (triggerPreviewOnSuccess && config.dispatchMode != DispatchMode.QUICK) {
            refreshPreview()
        } else if (config.dispatchMode == DispatchMode.QUICK) {
            renderDispatchModeUi()
        }
    }

    private fun setStatusPill(text: String, colorRes: Int) {
        binding.tvStatusPill.text = text
        binding.tvStatusPill.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun refreshPreview() {
        if (config.dispatchMode == DispatchMode.QUICK) {
            renderDispatchModeUi()
            return
        }
        previewJob?.cancel()
        binding.tvPreviewTitle.text = "读取施工单..."
        binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        binding.tvPreviewMeta.text = if (isLandscapeLayout) "..." else "SHA -------- · -- KB · --"

        val snapshotConfig = config
        val targetProject = if (snapshotConfig.dispatchMode == DispatchMode.LIGHTWEIGHT) {
            "General"
        } else {
            snapshotConfig.selectedProject
        }
        previewJob = uiScope.launch {
            val info = PokeClient.preview(snapshotConfig, targetProject)
            applyPreviewInfo(info)
        }
    }

    private fun applyPreviewInfo(info: PreviewInfo) {
        if (!info.ok) {
            binding.chronoTrigger.setTaskCompletedHint(false)
            binding.tvPreviewTitle.text = "施工单不可用"
            binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvPreviewMeta.text = info.errorMessage.ifBlank { "等待云盘同步" }
            return
        }

        binding.chronoTrigger.setTaskCompletedHint(info.alreadyCompleted && !info.isGdocStub)
        val rawTitle = info.title.ifBlank { "未命名施工单" }
        val displayTitle = if (info.filename.isNotBlank()) "[${info.filename}] $rawTitle" else rawTitle
        when {
            info.isGdocStub -> {
                binding.tvPreviewTitle.text = "⚠ .gdoc 存根 · $displayTitle"
                binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.phosphor_amber))
            }
            info.alreadyCompleted -> {
                binding.tvPreviewTitle.text = "✓ 已完工 · $displayTitle"
                binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.phosphor_emerald))
            }
            else -> {
                binding.tvPreviewTitle.text = displayTitle
                binding.tvPreviewTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }

        val shaShort = info.sha256.take(8).ifBlank { "--------" }
        val sizeStr = formatSize(info.sizeBytes)
        val ageStr = formatAge(info.fileAgeSec)
        binding.tvPreviewMeta.text = if (isLandscapeLayout) {
            "$sizeStr · $ageStr"
        } else {
            "SHA $shaShort · $sizeStr · $ageStr"
        }
    }

    // =========================
    // 3. 仪器校准抽屉与快照读取
    // =========================

    private fun setDrawerVisible(visible: Boolean, animateHaptic: Boolean) {
        isDrawerExpanded = visible
        if (animateHaptic) {
            hapticEngine.onKeyDown()
        }
        val drawer = binding.calibrationDrawer ?: return
        drawer.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            syncCalibrationInputs()
        } else {
            hideKeyboard()
        }
    }

    private fun syncCalibrationInputs() {
        isSyncingInputs = true
        try {
            binding.etNodeAddress?.setText(config.nodeAddress)
            binding.etCustomRelPath?.setText(config.customRelPath)
            binding.etToken?.setText(config.token)
            updateResolvedPathPreview(config.customRelPath)
        } finally {
            isSyncingInputs = false
        }
    }

    private fun updateResolvedPathPreview(customInput: String) {
        val preview = binding.tvResolvedPreview ?: return
        val temp = config.copy(customRelPath = customInput)
        preview.text = "TARGET: ${temp.resolvedTaskRelPath()}"
    }

    private fun toggleTokenVisibility() {
        val et = binding.etToken ?: return
        val toggle = binding.btnToggleToken ?: return
        val cursor = et.selectionEnd.coerceAtLeast(0)
        isTokenVisible = !isTokenVisible
        et.inputType = if (isTokenVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        et.typeface = Typeface.MONOSPACE
        et.setSelection(cursor.coerceAtMost(et.text?.length ?: 0))
        toggle.text = if (isTokenVisible) "HIDE" else "SHOW"
    }

    private fun applyCalibrationConfig() {
        val addrInput = binding.etNodeAddress?.text?.toString()?.trim().orEmpty()
        val relPathInput = binding.etCustomRelPath?.text?.toString()?.trim().orEmpty()
        val tokenInput = binding.etToken?.text?.toString()?.trim().orEmpty()

        val finalAddr = addrInput.ifEmpty { config.nodeAddress }
        val finalToken = tokenInput.ifEmpty { ConfigStore.DEFAULT_TOKEN }

        val matchedPreset = PresetNode.entries.firstOrNull {
            it != PresetNode.CUSTOM && it.defaultAddress.equals(finalAddr, ignoreCase = true)
        }
        val nextNodeId = matchedPreset?.id ?: PresetNode.CUSTOM.id
        val nextCustomAddr = if (nextNodeId == PresetNode.CUSTOM.id) finalAddr else config.customAddress

        config = config.copy(
            nodeId = nextNodeId,
            nodeAddress = finalAddr,
            customAddress = nextCustomAddr,
            token = finalToken,
            customRelPath = relPathInput
        )
        configStore.save(config)

        renderNodeControls()
        updateResolvedPathPreview(config.customRelPath)
        setDrawerVisible(false, animateHaptic = false)
        appendLog("CONFIG · 已应用 ($finalAddr) 并重新探测")
        runHealthProbe(triggerPreviewOnSuccess = true)
    }

    private fun readSnapshot() {
        snapshotJob?.cancel()
        val snapshotConfig = config
        val targetProject = effectiveTargetProject(snapshotConfig)
        appendLog("SNAP · 读取 $targetProject 回传快照...")

        snapshotJob = uiScope.launch {
            val info = PokeClient.snapshot(snapshotConfig, targetProject)
            if (!info.ok) {
                hapticEngine.onError()
                appendLog("SNAP FAIL · ${info.errorMessage}")
                Toast.makeText(this@MainActivity, "快照读取失败: ${info.errorMessage}", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (!info.exists) {
                hapticEngine.onWarning()
                appendLog("SNAP · $targetProject 暂无回传快照")
                Toast.makeText(this@MainActivity, "$targetProject 暂无回传快照", Toast.LENGTH_SHORT).show()
                return@launch
            }

            hapticEngine.onSuccess()
            val meta = "${formatSize(info.sizeBytes)} · ${formatAge(info.fileAgeSec)}"
            appendLog("SNAP OK · $targetProject ($meta)")
            showSnapshotDialog(targetProject, meta, info.preview)
        }
    }

    private fun showSnapshotDialog(project: String, meta: String, content: String) {
        if (isFinishing || isDestroyed) return
        val bodyText = content.ifBlank { "(快照内容为空)" }

        val scrollView = ScrollView(this).apply {
            setPadding(dp(18), dp(12), dp(18), dp(8))
            isVerticalScrollBarEnabled = true
        }
        val tv = TextView(this).apply {
            text = bodyText
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        scrollView.addView(tv)

        AlertDialog.Builder(this)
            .setTitle("$project 快照 ($meta)")
            .setView(scrollView)
            .setPositiveButton("复制全文") { _, _ ->
                copyToClipboard("PokeBridge Snapshot", bodyText)
                Toast.makeText(this, "快照内容已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // =========================
    // 4. 机械触发器发射与回执
    // =========================

    private fun effectiveTargetProject(cfg: PokeConfig): String =
        if (cfg.dispatchMode == DispatchMode.WORKSPACE) cfg.selectedProject else "General"

    private fun dispatchPoke(force: Boolean) {
        if (pokeJob?.isActive == true) {
            appendLog("POKE · 正在传输中，忽略重复点击")
            return
        }

        if (config.dispatchMode == DispatchMode.QUICK) {
            val draft = (binding.etQuickPrompt?.text?.toString() ?: config.lastQuickPrompt).trim()
            if (draft.isEmpty()) {
                hapticEngine.onWarning()
                appendLog("QUICK · 请先输入随手任务内容")
                Toast.makeText(this, "请先输入随手任务内容", Toast.LENGTH_SHORT).show()
                binding.etQuickPrompt?.requestFocus()
                return
            }
            if (draft != config.lastQuickPrompt) {
                config = config.copy(lastQuickPrompt = draft)
                configStore.saveLastQuickPrompt(draft)
            }
        }

        resetTriggerJob?.cancel()
        val reqFilesDraft = (binding.etRequestedFiles?.text?.toString() ?: config.requestedFiles).trim()
        if (reqFilesDraft != config.requestedFiles) {
            config = config.copy(requestedFiles = reqFilesDraft)
        }
        val snapshotConfig = config
        val modeTag = if (force) "FORCE" else "POKE"
        val mailEnabled = snapshotConfig.mailEnabled || snapshotConfig.sendFileEnabled
        val fileEnabled = snapshotConfig.sendFileEnabled
        binding.chronoTrigger.setState(
            ChronoTriggerView.State.SENDING,
            subLabel = if (force) "FORCE..." else "LINK..."
        )
        val targetLabel = when (snapshotConfig.dispatchMode) {
            DispatchMode.QUICK -> "随手快发"
            DispatchMode.LIGHTWEIGHT -> "轻量·General"
            DispatchMode.WORKSPACE -> snapshotConfig.selectedProject
        }
        appendLog(
            "$modeTag · 发送至 $targetLabel (${snapshotConfig.nodeAddress}) · " +
                "MAIL=${if (mailEnabled) "ON" else "OFF"} · FILE=${if (fileEnabled) "ON" else "OFF"}"
        )

        pokeJob = uiScope.launch {
            val resp = PokeClient.poke(snapshotConfig, force = force)
            handlePokeResponse(resp, force, mailEnabled, fileEnabled, snapshotConfig)
        }
    }

    private fun handlePokeResponse(
        resp: PokeResponse,
        force: Boolean,
        mailEnabled: Boolean,
        fileEnabled: Boolean,
        sentConfig: PokeConfig
    ) {
        val gateTag = "MAIL=${if (mailEnabled) "ON" else "OFF"} · FILE=${if (fileEnabled) "ON" else "OFF"}"
        when {
            resp.ok && resp.status == "skipped_duplicate" -> {
                hapticEngine.onWarning()
                binding.chronoTrigger.setState(ChronoTriggerView.State.WARNING, subLabel = "DUP SKIP")
                appendLog("SKIP · ${resp.message} (长按可强制发射)")
            }

            resp.ok && resp.status == "clipboard_staged" -> {
                hapticEngine.onWarning()
                binding.chronoTrigger.setState(ChronoTriggerView.State.WARNING, subLabel = "STAGED")
                appendLog("STAGED · ${resp.message} · ${resp.elapsedMs}ms · $gateTag")
            }

            resp.ok -> {
                hapticEngine.onSuccess()
                binding.chronoTrigger.setState(
                    ChronoTriggerView.State.SUCCESS,
                    subLabel = "${resp.elapsedMs}ms"
                )
                val prefix = if (force) "FORCE OK" else "OK"
                when (sentConfig.dispatchMode) {
                    DispatchMode.QUICK -> {
                        hideKeyboard()
                        val snippet = sentConfig.lastQuickPrompt.trim().take(16)
                        appendLog("$prefix · QUICK SEND · \"$snippet\" · $gateTag")
                    }

                    DispatchMode.LIGHTWEIGHT -> {
                        appendLog("$prefix · LIGHTWEIGHT · ${resp.elapsedMs}ms · $gateTag")
                    }

                    DispatchMode.WORKSPACE -> {
                        val winLabel = resp.windowTitle.takeIf { it.isNotBlank() }?.let { "Focused \"$it\"" }
                            ?: if (resp.antigravityFocused) "Focused" else "BG"
                        appendLog("$prefix · $winLabel · ${resp.elapsedMs}ms · $gateTag")
                    }
                }
                if (sentConfig.sendFileEnabled) {
                    resetFileAttachAfterDispatch()
                }
            }

            else -> {
                hapticEngine.onError()
                val errSub = if (resp.httpCode > 0) "HTTP ${resp.httpCode}" else "OFFLINE"
                binding.chronoTrigger.setState(ChronoTriggerView.State.ERROR, subLabel = errSub)
                appendLog("FAIL · ${resp.message}")
            }
        }

        resetTriggerJob?.cancel()
        resetTriggerJob = uiScope.launch {
            delay(TRIGGER_RESET_DELAY_MS)
            if (pokeJob?.isActive != true) {
                binding.chronoTrigger.setState(ChronoTriggerView.State.IDLE)
            }
        }
    }

    // =========================
    // 5. 邮箱汇报门控与终端回执日志
    // =========================

    private fun onMailSwitchToggled(enabled: Boolean) {
        hapticEngine.onKeyDown()
        val autoClosedFile = !enabled && config.sendFileEnabled
        val nextFile = if (!enabled) false else config.sendFileEnabled
        config = config.copy(mailEnabled = enabled, sendFileEnabled = nextFile)
        configStore.save(config)
        renderMailGateUi()

        val proj = effectiveTargetProject(config)
        if (autoClosedFile) {
            appendLog("MAIL=OFF (已自动联动关闭发送文件)")
        } else {
            appendLog("MAIL · $proj 汇报开关已设为 ${if (enabled) "ON" else "OFF"}")
        }

        syncMailAndFileState(proj, enabled, nextFile)
    }

    private fun onFileAttachToggled(enabled: Boolean) {
        hapticEngine.onKeyDown()
        val autoOpenedMail = enabled && !config.mailEnabled
        val nextMail = if (enabled) true else config.mailEnabled
        config = config.copy(mailEnabled = nextMail, sendFileEnabled = enabled)
        configStore.save(config)
        renderMailGateUi()

        val proj = effectiveTargetProject(config)
        if (autoOpenedMail) {
            appendLog("FILE=ON (已自动联动开启邮件汇报)")
        } else {
            appendLog("FILE · $proj 文件双保险交付已设为 ${if (enabled) "ON" else "OFF"}")
        }

        syncMailAndFileState(proj, nextMail, enabled)
    }

    private fun syncMailAndFileState(project: String, mailEnabled: Boolean, sendFile: Boolean) {
        mailSyncJob?.cancel()
        val snapshotConfig = config
        mailSyncJob = uiScope.launch {
            val (ok, msg) = PokeClient.syncMailState(snapshotConfig, project, mailEnabled, sendFile)
            if (ok) {
                appendLog("GATE SYNC · $msg")
            }
        }
    }

    private fun resetFileAttachAfterDispatch() {
        config = config.copy(sendFileEnabled = false, requestedFiles = "")
        configStore.save(config)
        isSyncingRequestedFiles = true
        try {
            binding.etRequestedFiles?.setText("")
        } finally {
            isSyncingRequestedFiles = false
        }
        renderMailGateUi()
        appendLog("FILE · 单次交付派单完成，已自动复位为 OFF")
    }

    private fun renderMailGateUi() {
        val mailEnabled = config.mailEnabled
        val fileEnabled = config.sendFileEnabled
        val emerald = ContextCompat.getColor(this, R.color.phosphor_emerald)
        val cyan = ContextCompat.getColor(this, R.color.phosphor_cyan)
        val muted = ContextCompat.getColor(this, R.color.text_muted)
        val etched = ContextCompat.getColor(this, R.color.border_etched)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)

        binding.viewMailDot?.backgroundTintList = ColorStateList.valueOf(if (mailEnabled) emerald else muted)
        binding.tvMailReportSub?.apply {
            text = if (mailEnabled) "ON · 双池任务完成后发信" else "OFF · 仅执行不发信"
            setTextColor(if (mailEnabled) emerald else textSecondary)
        }
        binding.switchMailReport?.let { sw ->
            isSyncingMailSwitch = true
            try {
                if (sw.isChecked != mailEnabled) sw.isChecked = mailEnabled
                sw.thumbTintList = ColorStateList.valueOf(if (mailEnabled) emerald else textSecondary)
                sw.trackTintList = ColorStateList.valueOf(if (mailEnabled) 0x5500E676 else etched)
            } finally {
                isSyncingMailSwitch = false
            }
        }

        binding.tvLandMailPill?.apply {
            text = if (mailEnabled) "MAIL: ON" else "MAIL: OFF"
            isSelected = mailEnabled
            setTextColor(if (mailEnabled) emerald else textSecondary)
        }

        binding.viewFileDot?.backgroundTintList = ColorStateList.valueOf(if (fileEnabled) cyan else muted)
        binding.tvFileAttachSub?.apply {
            text = if (fileEnabled) "ON · 云盘归档 + 小文件直发邮箱" else "OFF · 仅汇报文字，不附带文件"
            setTextColor(if (fileEnabled) cyan else textSecondary)
        }
        binding.switchFileAttach?.let { sw ->
            isSyncingFileSwitch = true
            try {
                if (sw.isChecked != fileEnabled) sw.isChecked = fileEnabled
                sw.thumbTintList = ColorStateList.valueOf(if (fileEnabled) cyan else textSecondary)
                sw.trackTintList = ColorStateList.valueOf(if (fileEnabled) 0x5538BDF8 else etched)
            } finally {
                isSyncingFileSwitch = false
            }
        }

        binding.tvLandFilePill?.apply {
            text = if (fileEnabled) "FILE: ON" else "FILE: OFF"
            isSelected = fileEnabled
            setTextColor(if (fileEnabled) cyan else textSecondary)
        }

        binding.requestedFilesContainer?.visibility = if (fileEnabled) View.VISIBLE else View.GONE
        if (!fileEnabled && !binding.etRequestedFiles?.text.isNullOrEmpty()) {
            isSyncingRequestedFiles = true
            try {
                binding.etRequestedFiles?.setText("")
            } finally {
                isSyncingRequestedFiles = false
            }
            config = config.copy(requestedFiles = "")
        }
    }

    private fun appendLog(message: String) {
        val stamp = timeFormat.format(Date())
        telemetryLines.addLast("[$stamp] $message")
        while (telemetryLines.size > MAX_LOG_LINES) {
            telemetryLines.removeFirst()
        }
        renderTelemetryLog()
    }

    private fun renderTelemetryLog() {
        val display = if (isLandscapeLayout) {
            telemetryLines.takeLast(2).joinToString("\n")
        } else {
            telemetryLines.joinToString("\n")
        }
        binding.tvTelemetryLog.text = display
        binding.logScroll.post {
            binding.logScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun copyTelemetryLog() {
        val text = telemetryLines.joinToString("\n")
        if (text.isBlank()) {
            Toast.makeText(this, "暂无日志可复制", Toast.LENGTH_SHORT).show()
            return
        }
        copyToClipboard("PokeBridge Telemetry", text)
        Toast.makeText(this, "遥测日志已复制", Toast.LENGTH_SHORT).show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun shouldAutoPoke(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == ACTION_QUICK_POKE) return true
        val extras = intent.extras ?: return false
        if (extras.getBoolean(EXTRA_AUTO_POKE, false)) return true
        return extras.getString(EXTRA_AUTO_POKE)?.equals("true", ignoreCase = true) == true
    }

    private fun consumeAutoPokeIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_QUICK_POKE) {
            intent.action = null
        }
        intent.removeExtra(EXTRA_AUTO_POKE)
    }

    private fun hideKeyboard() {
        val view = currentFocus ?: binding.root
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        return if (kb < 1024.0) {
            String.format(Locale.US, "%.1f KB", kb)
        } else {
            String.format(Locale.US, "%.2f MB", kb / 1024.0)
        }
    }

    private fun formatAge(ageSec: Long): String {
        if (ageSec < 0L) return "--"
        return when {
            ageSec < 60L -> "${ageSec}s ago"
            ageSec < 3600L -> "${ageSec / 60L}m ago"
            ageSec < 86400L -> "${ageSec / 3600L}h ago"
            else -> "${ageSec / 86400L}d ago"
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    companion object {
        const val ACTION_QUICK_POKE = "com.qyj.pokebridge.ACTION_QUICK_POKE"
        const val EXTRA_AUTO_POKE = "auto_poke"

        private const val STATE_DRAWER_EXPANDED = "state_drawer_expanded"
        private const val STATE_TELEMETRY_LINES = "state_telemetry_lines"
        private const val MAX_LOG_LINES = 80
        private const val TRIGGER_RESET_DELAY_MS = 2600L
    }
}
