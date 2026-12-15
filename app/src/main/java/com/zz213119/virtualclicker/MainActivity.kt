package com.zz213119.virtualclicker

import android.content.Intent
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import com.topjohnwu.superuser.Shell
import com.zz213119.virtualclicker.core.Prefs
import com.zz213119.virtualclicker.core.VirtualDisplayManager
import com.zz213119.virtualclicker.service.AutoClickService
import com.zz213119.virtualclicker.service.ScriptRunBus
import com.zz213119.virtualclicker.service.ScriptRunState
import com.zz213119.virtualclicker.ui.ScriptTrajectoryView
import com.zz213119.virtualclicker.shizuku.ShizukuController
import com.zz213119.virtualclicker.ui.AppPickerActivity
import com.zz213119.virtualclicker.ui.AspectRatioFrameLayout
import com.zz213119.virtualclicker.ui.FullscreenPreviewDialog
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    companion object {
        private const val STATE_DISPLAY_ID = "state_display_id"
        private const val STATE_SELECTED_PACKAGE = "state_selected_package"
        private const val STATE_SELECTED_LABEL = "state_selected_label"
        private const val STATE_DISPLAY_WIDTH = "state_display_width"
        private const val STATE_DISPLAY_HEIGHT = "state_display_height"
        private const val STATE_DISPLAY_DPI = "state_display_dpi"
        private const val STATE_DISPLAY_LANDSCAPE = "state_display_landscape"
        private const val STATE_FORCE_ORIENTATION = "state_force_orientation"
        private const val PREF_FORCE_ORIENTATION = "force_orientation"
        private const val STATE_RESOLUTION_POSITION = "state_resolution_position"
        // Let the target Activity create its window before switching the
        // VirtualDisplay output from the internal sink to the preview Surface.
        private const val SURFACE_ATTACH_DELAY_MS = 800L

        private const val PREFS_NAME = "virtualclicker_preferences"
        private const val PREF_SELECTED_PACKAGE = "selected_package"
        private const val PREF_WECHAT_DARK_TIP_OFF = "wechat_dark_tip_off"
        private const val PREF_SELECTED_LABEL = "selected_label"
    }

    private val preferences by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private val coordinateMarkers =
        mutableListOf<com.zz213119.virtualclicker.ui.CoordinateMarkerView>()

    private lateinit var controller: ShizukuController
    private lateinit var shizukuStatus: TextView
    private lateinit var backendStatus: TextView
    private lateinit var appList: TextView
    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private lateinit var virtualDisplayStatus: TextView
    private lateinit var inputTestStatus: TextView
    private lateinit var inputX: android.widget.EditText
    private lateinit var inputY: android.widget.EditText
    private lateinit var inputDuration: android.widget.EditText
    private lateinit var resolutionSpinner: Spinner
    private lateinit var autoClickInterval: android.widget.EditText
    private lateinit var autoClickCount: android.widget.EditText
    private lateinit var autoClickStatus: TextView
    private lateinit var pickCoordinateButton: Button
    private lateinit var pickCoordinateStatus: TextView
    private var pointPickMode = false
    private var currentDisplayId: Int = -1
        set(v) {
            field = v
            VirtualDisplayManager.activeDisplayId = v
            if (v >= 0) {
                VirtualDisplayManager.activeWidth = displayWidth
                VirtualDisplayManager.activeHeight = displayHeight
                VirtualDisplayManager.activeDpi = displayDpi
            }
        }
    private lateinit var previewSurfaceView: SurfaceView
    private var previewSurface: Surface? = null
    private lateinit var previewPlaceholder: TextView
    private lateinit var statusDot: View
    private lateinit var statusBadgeText: TextView
    private lateinit var manualControlHint: TextView
    private lateinit var previewContainer: AspectRatioFrameLayout
    private lateinit var resolutionInfo: TextView
    private lateinit var displayModeButton: Button
    private lateinit var fullscreenCloseButton: TextView
    private lateinit var scriptTrajectoryView: ScriptTrajectoryView
    private var manualControlEnabled = false

    private var nextCoordinateMarkerNumber = 1
    private var manualTouchActive = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownTime = 0L
    // Invalidates an in-flight create operation when the user closes/reconfigures
    // the display before the binder call has returned.
    private var displayOperationGeneration = 0L

    // 480p/720p/1080p 表示短边质量。实际宽高根据目标应用自动识别
    // 为横屏或竖屏，并同步调整 SurfaceView 缓冲区和预览容器比例。
    private var displayWidth = 1080
    private var displayHeight = 1920
    private var displayDpi = 320
    private var displayLandscape = false
    // 0 = 跟随目标应用自动识别；1 = 强制横屏；2 = 强制竖屏（虚拟屏的方向，持久保存）
    private var forceOrientation = 0
    private lateinit var displayModePortraitButton: Button
    private var detectedTargetLandscape: Boolean? = null

    private val binderListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refreshStatus()
    }

    private val scriptRunListener: (ScriptRunState) -> Unit = { state ->
        runOnUiThread {
            if (!::scriptTrajectoryView.isInitialized) return@runOnUiThread
            scriptTrajectoryView.setDisplaySize(displayWidth, displayHeight)
            scriptTrajectoryView.updateState(state)
            scriptTrajectoryView.visibility =
                if (state.running && state.displayId == currentDisplayId) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }
    }

    override fun onStart() {
        super.onStart()
        ScriptRunBus.register(scriptRunListener)
    }

    override fun onStop() {
        ScriptRunBus.unregister(scriptRunListener)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        savedInstanceState?.let { state ->
            currentDisplayId = state.getInt(STATE_DISPLAY_ID, -1)
            displayWidth = state.getInt(STATE_DISPLAY_WIDTH, displayWidth)
            displayHeight = state.getInt(STATE_DISPLAY_HEIGHT, displayHeight)
            displayDpi = state.getInt(STATE_DISPLAY_DPI, displayDpi)
            displayLandscape = state.getBoolean(STATE_DISPLAY_LANDSCAPE, displayLandscape)
            forceOrientation = state.getInt(STATE_FORCE_ORIENTATION, forceOrientation)
        }

        setContentView(R.layout.activity_main)
        setupBottomNav()

        shizukuStatus = findViewById(R.id.shizukuStatus)
        backendStatus = findViewById(R.id.backendStatus)
        appList = findViewById(R.id.appList)
        virtualDisplayStatus = findViewById(R.id.virtualDisplayStatus)
        inputTestStatus = findViewById(R.id.inputTestStatus)
        inputX = findViewById(R.id.inputX)
        inputY = findViewById(R.id.inputY)
        inputDuration = findViewById(R.id.inputDuration)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        autoClickInterval = findViewById(R.id.autoClickInterval)
        autoClickCount = findViewById(R.id.autoClickCount)
        autoClickStatus = findViewById(R.id.autoClickStatus)
        pickCoordinateButton = findViewById(R.id.pickCoordinate)
        pickCoordinateStatus = findViewById(R.id.pickCoordinateStatus)
        previewSurfaceView = findViewById(R.id.virtualDisplaySurface)
        previewPlaceholder = findViewById(R.id.previewPlaceholder)
        scriptTrajectoryView = findViewById(R.id.scriptTrajectoryView)
        scriptTrajectoryView.setDisplaySize(displayWidth, displayHeight)
        scriptTrajectoryView.visibility = View.GONE
        statusDot = findViewById(R.id.statusDot)
        statusBadgeText = findViewById(R.id.statusBadgeText)
        manualControlHint = findViewById(R.id.manualControlHint)
        previewContainer = findViewById(R.id.previewContainer)
        resolutionInfo = findViewById(R.id.resolutionInfo)
        displayModeButton = findViewById(R.id.displayModeButton)
        displayModePortraitButton = findViewById(R.id.displayModePortraitButton)
        if (savedInstanceState == null || !savedInstanceState.containsKey(STATE_FORCE_ORIENTATION)) {
            forceOrientation = preferences.getInt(PREF_FORCE_ORIENTATION, 0)
            if (forceOrientation == 1) displayLandscape = true else if (forceOrientation == 2) displayLandscape = false
        }
        fullscreenCloseButton = findViewById(R.id.fullscreenCloseButton)

        selectedPackageName =
            savedInstanceState?.getString(STATE_SELECTED_PACKAGE)
                ?: preferences.getString(PREF_SELECTED_PACKAGE, null)

        val restoredLabel =
            savedInstanceState?.getString(STATE_SELECTED_LABEL)
                ?: preferences.getString(PREF_SELECTED_LABEL, null)
        if (selectedPackageName != null) {
            appList.text = "已选择：" + (restoredLabel ?: selectedPackageName) + "\n" + selectedPackageName
        }
        fullscreenCloseButton.visibility = View.GONE
        displayModeButton.setOnClickListener { setForceOrientation(if (forceOrientation == 1) 0 else 1) }
        displayModePortraitButton.setOnClickListener { setForceOrientation(if (forceOrientation == 2) 0 else 2) }
        fullscreenCloseButton.setOnClickListener {
            manualControlEnabled = false
            manualTouchActive = false
            fullscreenCloseButton.visibility = View.GONE
            manualControlHint.text = "双击预览画面：进入本人手动控制；点左上角 ✕ 结束控制（不会关闭虚拟屏）"
            Toast.makeText(this, "已结束手动控制，虚拟屏仍保持运行", Toast.LENGTH_SHORT).show()
        }
        previewContainer.setAspectRatio(displayWidth, displayHeight)
        scriptTrajectoryView.setDisplaySize(displayWidth, displayHeight)
        applyPreviewBufferSize()
        previewSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                previewSurface = holder.surface

                // Reattach a newly-created UI Surface only once it is stable.
                // The initial launch path attaches it explicitly after the
                // target Activity has started, so we avoid a create-time race.
                val displayId = currentDisplayId
                if (displayId >= 0 && !isFinishing) {
                    lifecycleScope.launch {
                        kotlinx.coroutines.delay(SURFACE_ATTACH_DELAY_MS)
                        val surface = previewSurface
                        if (currentDisplayId == displayId &&
                            surface === holder.surface &&
                            surface?.isValid == true &&
                            !isFinishing
                        ) {
                            withContext(Dispatchers.IO) {
                                VirtualDisplayManager.setDisplaySurface(displayId, surface)
                            }
                        }
                    }
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                previewSurface = null

                // Detach the Surface instead of destroying the virtual display.
                // This prevents SurfaceFlinger from keeping a dead Surface attached
                // while allowing the target app/display to continue existing.
                val displayId = currentDisplayId
                if (displayId >= 0) {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            VirtualDisplayManager.setDisplaySurface(displayId, null)
                        }
                    }
                }
            }
        })

        val doubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                openFullscreenPreview()
                return true
            }
        })

        previewSurfaceView.setOnTouchListener { view, event ->
            if (pointPickMode) {
                handleCoordinatePick(view, event)
                return@setOnTouchListener true
            }

            doubleTapDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    manualTouchActive = manualControlEnabled
                    if (manualTouchActive) handleManualTouch(view, event)
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (manualTouchActive) handleManualTouch(view, event)
                    if (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        manualTouchActive = false
                    }
                }
            }
            true
        }

        setupResolutionSpinner()

        pickCoordinateButton.setOnClickListener {
            setPointPickMode(!pointPickMode)
        }

        findViewById<Button>(R.id.startAutoClick).setOnClickListener {
            startAutoClicker()
        }

        findViewById<Button>(R.id.stopAutoClick).setOnClickListener {
            stopAutoClicker()
        }

        controller = ShizukuController(packageName)
        VirtualDisplayManager.init(this)

        findViewById<View>(R.id.openSettings).setOnClickListener {
            startActivity(Intent(this, com.zz213119.virtualclicker.ui.SettingsActivity::class.java))
        }

        Shizuku.addBinderReceivedListener(binderListener)
        Shizuku.addBinderDeadListener(binderDeadListener)

        findViewById<Button>(R.id.shizukuPermission).setOnClickListener {
            if (Prefs.backendMode(this) == Prefs.MODE_ROOT) {
                shizukuStatus.text = "Root：检测中…"
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { runCatching { Shell.getShell().isRoot }.getOrDefault(false) }
                    shizukuStatus.text = if (ok) "Root：已授权" else "Root：不可用或被拒绝"
                }
                return@setOnClickListener
            }
            if (controller.isShizukuAvailable()) controller.requestPermission()
            else shizukuStatus.text = "Shizuku：未运行"
            refreshStatus()
        }

        findViewById<Button>(R.id.bindBackend).setOnClickListener {
            if (Prefs.backendMode(this) == Prefs.MODE_ROOT) {
                backendStatus.text = "后台后端：Root 连接中…"
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { VirtualDisplayManager.ensureBound() }
                    backendStatus.text = if (ok) "后台后端：Root 已连接" else "后台后端：Root 连接失败"
                }
                return@setOnClickListener
            }
            controller.bind { connected ->
                runOnUiThread {
                    if (connected) {
                        val info = runCatching { controller.service?.ping() }.getOrNull()
                        backendStatus.text = "后台后端：已连接\n$info"
                    } else {
                        backendStatus.text = "后台后端：连接失败"
                    }
                }
            }
        }

        findViewById<Button>(R.id.importScriptButton).setOnClickListener { showImportScriptDialog() }

        findViewById<Button>(R.id.listApps).setOnClickListener {
            appPickerLauncher.launch(Intent(this, AppPickerActivity::class.java))
        }

        findViewById<Button>(R.id.openScriptEditor).setOnClickListener {
            val intent = Intent(this, com.zz213119.virtualclicker.ui.ScriptEditorActivity::class.java)
                .putExtra(
                    com.zz213119.virtualclicker.ui.ScriptEditorActivity.EXTRA_DISPLAY_ID,
                    currentDisplayId
                )
                .putExtra("extra_editor_display_width", displayWidth)
                .putExtra("extra_editor_display_height", displayHeight)
            startActivity(intent)
        }

        findViewById<Button>(R.id.launchVirtualDisplay).setOnClickListener {
            launchSelectedAppOnVirtualDisplay()
        }

        findViewById<Button>(R.id.relaunchGame).setOnClickListener {
            val pkg = selectedPackageName
            val id = currentDisplayId
            if (pkg == null || id < 0) {
                Toast.makeText(this, "需要先有虚拟屏并选好应用", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            virtualDisplayStatus.text = "正在重启游戏（保留虚拟屏 #$id）…"
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { VirtualDisplayManager.launch(pkg, id) }
                virtualDisplayStatus.text = if (ok) "已在虚拟屏 #$id 重启 $pkg" else "重启失败，查看日志"
            }
        }

        findViewById<Button>(R.id.screenOffButton).setOnClickListener {
            startActivity(
                Intent(this, com.zz213119.virtualclicker.ui.AodActivity::class.java)
                    .putExtra("displayId", currentDisplayId)
            )
        }

        findViewById<Button>(R.id.resetBackend).setOnClickListener {
            if (currentDisplayId >= 0) releaseCurrentDisplay()
            virtualDisplayStatus.text = "正在重启虚拟屏后台服务…"
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { VirtualDisplayManager.resetService() }
                virtualDisplayStatus.text = "后台服务已重置，现在可以重新点“启动到虚拟屏”"
            }
        }

        findViewById<Button>(R.id.runYihuanShopTask).setOnClickListener {
            val svc = com.zz213119.virtualclicker.service.ScriptRunnerService
            val active = svc.activeTaskId
            if (active == svc.TASK_YIHUAN_SHOP || active == svc.TASK_ONE_CLICK) {
                startService(
                    Intent(this, com.zz213119.virtualclicker.service.ScriptRunnerService::class.java)
                        .setAction(svc.ACTION_STOP)
                )
                Toast.makeText(this, "已发送停止", Toast.LENGTH_SHORT).show()
                refreshYihuanCard()
                return@setOnClickListener
            }
            val experimental = Prefs.oneClickMode(this)
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch("android.permission.POST_NOTIFICATIONS")
            }
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(android.net.Uri.parse("package:$packageName"))
                    )
                }
                Toast.makeText(this, "请允许\"不受电池优化限制\"，息屏/后台才能持续运行；允许后再点一次按钮", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val effectiveDisplayId = if (currentDisplayId >= 0) currentDisplayId else VirtualDisplayManager.oneClickDisplayId
            if (!experimental && effectiveDisplayId < 0) {
                Toast.makeText(this, "请先启动虚拟屏，并让异环停在店内能看到\"店长特供\"的画面", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            com.zz213119.virtualclicker.service.LogWriter.write(
                "YIHUAN BUTTON",
                "clicked experimental=" + experimental + " displayId=" + effectiveDisplayId + " build=" + BuildConfig.VERSION_NAME
            )
            val taskIntent = Intent(this, com.zz213119.virtualclicker.service.ScriptRunnerService::class.java)
                .setAction(svc.ACTION_RUN_TASK)
                .putExtra(svc.EXTRA_DISPLAY_ID, if (experimental) -1 else effectiveDisplayId)
                .putExtra(svc.EXTRA_TASK_ID, if (experimental) svc.TASK_ONE_CLICK else svc.TASK_YIHUAN_SHOP)
            androidx.core.content.ContextCompat.startForegroundService(this, taskIntent)
            virtualDisplayStatus.text =
                if (experimental) "一键开刷（实验）已启动：进度见通知栏，虚拟屏创建后会显示在首页的预览里"
                else "异环任务已启动：结果见日志与 files/shots 截图"
            refreshYihuanCard()
        }

        findViewById<Button>(R.id.closeVirtualDisplay).setOnClickListener {
            releaseCurrentDisplay()
        }

        findViewById<Button>(R.id.testTap).setOnClickListener {
            sendTestTap()
        }

        findViewById<Button>(R.id.testLongPress).setOnClickListener {
            sendTestLongPress()
        }

        findViewById<Button>(R.id.releaseVirtualDisplay).setOnClickListener {
            releaseCurrentDisplay()
        }

        val restoredDisplayId = currentDisplayId
        val displayStillExists = restoredDisplayId >= 0 &&
            (getSystemService(DisplayManager::class.java)?.getDisplay(restoredDisplayId) != null)

        if (!displayStillExists && savedInstanceState != null) {
            currentDisplayId = -1
        }

        val savedResolutionPosition = savedInstanceState?.getInt(STATE_RESOLUTION_POSITION, -1) ?: -1
        if (savedResolutionPosition in resolutionPresets.indices) {
            resolutionSpinner.setSelection(savedResolutionPosition, false)
            applySelectedResolutionGeometry(resolutionPresets[savedResolutionPosition])
            applyPreviewBufferSize()
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            updateResolutionInfo()
        } else {
            updateResolutionInfo()
        }

        updateDisplayModeButton()
        refreshStatus()
        setPreviewRunning(currentDisplayId >= 0)

        if (currentDisplayId >= 0) {
            virtualDisplayStatus.text = "虚拟屏 #" + currentDisplayId + " 正在后台运行 · " +
                displayWidth + "×" + displayHeight
        }
        previewContainer.post {
            coordinateMarkers.forEach { marker ->
                marker.setNormalizedPosition(marker.normalizedX, marker.normalizedY)
            }
        }
    }

    private fun setPreviewRunning(running: Boolean) {
        previewPlaceholder.visibility = if (running) View.GONE else View.VISIBLE
        statusDot.setBackgroundResource(
            if (running) R.drawable.dot_running else R.drawable.dot_idle
        )
        statusBadgeText.text = if (running) "运行中" else "待机"
    }

    /**
     * Convert a touch point on the preview view into the current Virtual
     * Display coordinate system and fill the same X/Y fields used by the
     * auto clicker.
     */
    private fun handleCoordinatePick(view: View, event: MotionEvent) {
        if (event.action != MotionEvent.ACTION_UP) return

        val viewWidth = view.width.coerceAtLeast(1)
        val viewHeight = view.height.coerceAtLeast(1)

        val x = (event.x / viewWidth.toFloat() * displayWidth)
            .roundToInt()
            .coerceIn(0, displayWidth - 1)
        val y = (event.y / viewHeight.toFloat() * displayHeight)
            .roundToInt()
            .coerceIn(0, displayHeight - 1)

        inputX.setText(x.toString())
        inputY.setText(y.toString())
        addCoordinateMarker(x.toFloat(), y.toFloat())

        pickCoordinateStatus.text =
            "已获取坐标：X=$x  Y=$y · ${displayWidth}×${displayHeight} · 长按球球可移动"

        Toast.makeText(
            this,
            "已获取坐标：($x, $y)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun addCoordinateMarker(x: Float, y: Float) {
        val markerNumber = nextCoordinateMarkerNumber++
        val marker = com.zz213119.virtualclicker.ui.CoordinateMarkerView(
            this,
            markerNumber,
            onMoved = { markerPxX, markerPxY ->
                val parentWidth = previewContainer.width.coerceAtLeast(1)
                val parentHeight = previewContainer.height.coerceAtLeast(1)
                val coordinateX = (markerPxX / parentWidth * displayWidth)
                    .coerceIn(0f, (displayWidth - 1).toFloat())
                val coordinateY = (markerPxY / parentHeight * displayHeight)
                    .coerceIn(0f, (displayHeight - 1).toFloat())

                inputX.setText(coordinateX.roundToInt().toString())
                inputY.setText(coordinateY.roundToInt().toString())
                pickCoordinateStatus.text =
                    "已调整坐标：X=" + coordinateX.roundToInt() + "  Y=" + coordinateY.roundToInt() + " · 长按拖动中"
            },
            onTapped = { markerPxX, markerPxY ->
                // Tapping an existing marker adds another marker at the same
                // coordinate, so identical points are allowed.
                val parentWidth = previewContainer.width.coerceAtLeast(1)
                val parentHeight = previewContainer.height.coerceAtLeast(1)
                val coordinateX = (markerPxX / parentWidth * displayWidth)
                    .coerceIn(0f, (displayWidth - 1).toFloat())
                val coordinateY = (markerPxY / parentHeight * displayHeight)
                    .coerceIn(0f, (displayHeight - 1).toFloat())
                addCoordinateMarker(coordinateX, coordinateY)
                inputX.setText(coordinateX.roundToInt().toString())
                inputY.setText(coordinateY.roundToInt().toString())
            }
        )

        coordinateMarkers += marker
        previewContainer.addView(marker)

        marker.post {
            marker.setNormalizedPosition(
                x / displayWidth.coerceAtLeast(1),
                y / displayHeight.coerceAtLeast(1)
            )
        }
    }

    private fun clearCoordinateMarkers() {
        coordinateMarkers.forEach { previewContainer.removeView(it) }
        coordinateMarkers.clear()
        nextCoordinateMarkerNumber = 1
    }

    private data class ResolutionPreset(
        val label: String,
        val shortEdge: Int,
        val longEdge: Int,
        val dpi: Int
    )

    private val resolutionPresets = listOf(
        ResolutionPreset("480p", 480, 854, 160),
        ResolutionPreset("720p", 720, 1280, 240),
        ResolutionPreset("1080p", 1080, 1920, 320)
    )

    private fun setupResolutionSpinner() {
        val labels = resolutionPresets.map { it.label }
        resolutionSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item, labels
        ).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        resolutionSpinner.setSelection(2, false)
        resolutionSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    applyResolution(resolutionPresets[position])
                }
            }
        updateResolutionInfo()
    }

    private fun forceLabel(): String = when (forceOrientation) {
        1 -> "强制横屏"
        2 -> "强制竖屏"
        else -> "自动方向"
    }

    private fun setForceOrientation(mode: Int) {
        forceOrientation = mode
        preferences.edit().putInt(PREF_FORCE_ORIENTATION, mode).apply()

        when (mode) {
            1 -> displayLandscape = true
            2 -> displayLandscape = false
            // 取消强制：恢复成目标应用自己的方向（还没识别过就保持现状）
            else -> detectedTargetLandscape?.let { displayLandscape = it }
        }

        updateDisplayModeButton()
        val position = resolutionSpinner.selectedItemPosition.coerceIn(0, resolutionPresets.lastIndex)
        val preset = resolutionPresets[position]
        applySelectedResolutionGeometry(preset)

        if (currentDisplayId >= 0) {
            stopAutoClicker()
            val oldDisplayId = currentDisplayId
            currentDisplayId = -1
            setPreviewRunning(false)
            displayOperationGeneration++
            virtualDisplayStatus.text = "正在切换为${forceLabel()}，先释放当前虚拟屏…"
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { VirtualDisplayManager.release(oldDisplayId) }
                applyPreviewBufferSize()
                previewContainer.setAspectRatio(displayWidth, displayHeight)
                updateResolutionInfo()
                virtualDisplayStatus.text = "已切换为${forceLabel()}，请重新点“启动到虚拟屏”"
            }
        } else {
            applyPreviewBufferSize()
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            updateResolutionInfo()
            virtualDisplayStatus.text = "下次启动将使用${forceLabel()}"
        }
    }

    private fun updateDisplayModeButton() {
        if (!::displayModeButton.isInitialized || !::displayModePortraitButton.isInitialized) return
        displayModeButton.text = if (forceOrientation == 1) "强制横屏：开启" else "强制横屏：关闭"
        displayModePortraitButton.text = if (forceOrientation == 2) "强制竖屏：开启" else "强制竖屏：关闭"
    }

    private fun applySelectedResolutionGeometry(preset: ResolutionPreset) {
        displayWidth = if (displayLandscape) preset.longEdge else preset.shortEdge
        displayHeight = if (displayLandscape) preset.shortEdge else preset.longEdge
        displayDpi = preset.dpi
        if (::scriptTrajectoryView.isInitialized) {
            scriptTrajectoryView.setDisplaySize(displayWidth, displayHeight)
        }
    }

    private fun applyResolution(preset: ResolutionPreset) {
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        applySelectedResolutionGeometry(preset)
        val newWidth = displayWidth
        val newHeight = displayHeight

        if (oldWidth == newWidth && oldHeight == newHeight && displayDpi == preset.dpi) {
            applyPreviewBufferSize()
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            updateResolutionInfo()
            return
        }

        displayOperationGeneration++
        stopAutoClicker()
        val oldDisplayId = currentDisplayId
        currentDisplayId = -1
        setPreviewRunning(false)

        if (oldDisplayId >= 0) {
            val operation = displayOperationGeneration
            virtualDisplayStatus.text =
                "正在切换到 ${preset.label}${orientationLabel()}，先释放当前虚拟屏…"
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { VirtualDisplayManager.release(oldDisplayId) }
                if (operation != displayOperationGeneration) return@launch
                applyPreviewBufferSize()
                previewContainer.setAspectRatio(displayWidth, displayHeight)
                updateResolutionInfo()
                virtualDisplayStatus.text =
                    "已切换为 ${preset.label}${orientationLabel()}，请重新点“启动到虚拟屏”"
            }
        } else {
            applyPreviewBufferSize()
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            updateResolutionInfo()
            virtualDisplayStatus.text =
                "下次启动将使用 ${preset.label}${orientationLabel()}"
        }
    }

    private fun orientationLabel(): String = if (displayLandscape) " · 横屏" else " · 竖屏"

    private fun updateResolutionInfo() {
        if (!::resolutionSpinner.isInitialized || !::resolutionInfo.isInitialized) return
        val position = resolutionSpinner.selectedItemPosition.coerceIn(0, resolutionPresets.lastIndex)
        val preset = resolutionPresets[position]
        val ratioLabel = if (forceOrientation != 0) forceLabel() else "自动比例"
        resolutionInfo.text =
            "当前：${preset.label}（${displayWidth}×${displayHeight}）${orientationLabel()} · $ratioLabel"
        previewContainer.setAspectRatio(displayWidth, displayHeight)
    }

    private fun detectTargetLandscape(packageName: String): Boolean? {
        return runCatching {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
                ?: return@runCatching null
            val component = intent.component ?: return@runCatching null
            val info = packageManager.getActivityInfo(component, PackageManager.MATCH_DEFAULT_ONLY)
            when (info.screenOrientation) {
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> true
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> false
                else -> null
            }
        }.getOrNull()
    }

    private fun applyDetectedOrientation(packageName: String) {
        val landscape = detectTargetLandscape(packageName)
        detectedTargetLandscape = landscape
        if (landscape == null || forceOrientation != 0) {
            updateResolutionInfo()
            return
        }
        if (displayLandscape != landscape) {
            displayLandscape = landscape
            val position = resolutionSpinner.selectedItemPosition.coerceIn(0, resolutionPresets.lastIndex)
            applyResolution(resolutionPresets[position])
        } else {
            updateResolutionInfo()
        }
    }

    /** Updates the main-preview hint while coordinate-picking is active. */
    private fun setPointPickMode(enabled: Boolean) {
        pointPickMode = enabled

        if (enabled) {
            manualControlHint.text =
                "取点模式：点击预览画面获取坐标，不会点击目标应用；再次点“结束取点”退出"
            pickCoordinateButton.text = "结束取点"
            pickCoordinateStatus.text =
                "取点模式：已开启 · 当前虚拟屏 ${displayWidth}×${displayHeight}"
        } else {
            pickCoordinateButton.text = "取点坐标（点击预览获取 X/Y）"
            pickCoordinateStatus.text = "取点模式：未开启"
            manualControlHint.text =
                "双击预览画面：进入本人手动控制；点左上角 ✕ 结束控制（不会关闭虚拟屏）"
        }
    }

    private fun openFullscreenPreview() {
        val displayId = currentDisplayId
        if (displayId < 0) {
            Toast.makeText(this, "请先启动虚拟屏应用", Toast.LENGTH_SHORT).show()
            return
        }

        FullscreenPreviewDialog(
            activity = this,
            displayId = displayId,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            onClosed = {
                val surface = previewSurface
                if (currentDisplayId == displayId && surface?.isValid == true) {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            VirtualDisplayManager.setDisplaySurface(displayId, surface)
                        }
                    }
                }
            }
        ).show()
    }
    private fun handleManualTouch(view: View, event: MotionEvent) {
        val displayId = currentDisplayId
        if (displayId < 0) return

        val scaleX = displayWidth.toFloat() / view.width.coerceAtLeast(1)
        val scaleY = displayHeight.toFloat() / view.height.coerceAtLeast(1)

        // Forward the complete touch stream to the Virtual Display so MOVE
        // events are continuous. The old implementation waited for ACTION_UP
        // and converted the whole gesture into one shell command, which added
        // noticeable latency and could lose swipes.
        val transformed = MotionEvent.obtain(event)
        transformed.transform(android.graphics.Matrix().apply {
            setScale(scaleX, scaleY)
        })
        VirtualDisplayManager.injectMotionEventAsync(transformed, displayId) {
            runOnUiThread { inputTestStatus.text = "手动输入注入失败，请查看日志" }
        }
        transformed.recycle()
    }

    private fun startAutoClicker() {
        val displayId = currentDisplayId
        if (displayId < 0) {
            autoClickStatus.text = "连点器：请先启动虚拟屏"
            return
        }

        val x = inputX.text.toString().trim().toFloatOrNull()
        val y = inputY.text.toString().trim().toFloatOrNull()
        if (x == null || y == null || x < 0f || y < 0f) {
            autoClickStatus.text = "连点器：请输入有效的 X / Y"
            return
        }

        val interval = inputIntOrNull(autoClickInterval.text.toString())
        val count = inputIntOrNull(autoClickCount.text.toString())
        if (interval == null || interval < 50) {
            autoClickStatus.text = "连点器：间隔最小 50ms"
            return
        }
        if (count == null || count < 0) {
            autoClickStatus.text = "连点器：次数必须是 0 或正整数"
            return
        }
        if (x > displayWidth || y > displayHeight) {
            autoClickStatus.text =
                "连点器：坐标超出当前 ${displayWidth}×${displayHeight} 虚拟屏"
            return
        }

        val intent = Intent(this, AutoClickService::class.java)
            .setAction(AutoClickService.ACTION_START)
            .putExtra(AutoClickService.EXTRA_DISPLAY_ID, displayId)
            .putExtra(AutoClickService.EXTRA_X, x)
            .putExtra(AutoClickService.EXTRA_Y, y)
            .putExtra(AutoClickService.EXTRA_INTERVAL_MS, interval.toLong())
            .putExtra(AutoClickService.EXTRA_REPEAT_COUNT, count)

        try {
            androidx.core.content.ContextCompat.startForegroundService(this, intent)
            autoClickStatus.text = if (count == 0) {
                "连点器：运行中 · (${x}, ${y}) · ${interval}ms · 无限"
            } else {
                "连点器：运行中 · (${x}, ${y}) · ${interval}ms · ${count}次"
            }
        } catch (t: Throwable) {
            autoClickStatus.text = "连点器启动失败：${t.message ?: "未知错误"}"
        }
    }

    /**
     * Phase 1 验证链路：绑定 UserService → 建虚拟屏 → 把选中的 App 启动进去。
     * 每一步都单独回填状态文字，方便你截图/贴 Logcat 定位卡在哪一步。
     */
    private fun stopAutoClicker() {
        runCatching {
            stopService(
                Intent(this, AutoClickService::class.java)
                    .setAction(AutoClickService.ACTION_STOP)
            )
        }
        autoClickStatus.text = "连点器：已停止"
    }

    private fun inputIntOrNull(text: String): Int? =
        text.trim().toIntOrNull()

    /**
     * Phase 1 验证链路：绑定 UserService → 建虚拟屏 → 把选中的 App 启动进去。
     * 每一步都单独回填状态文字，方便你截图/贴 Logcat 定位卡在哪一步。
     */
    private fun launchSelectedAppOnVirtualDisplay() {
        val pkg = selectedPackageName
        if (pkg == null) {
            Toast.makeText(this, "请先点“查看可添加应用”选一个", Toast.LENGTH_SHORT).show()
            return
        }

        if (currentDisplayId >= 0) {
            Toast.makeText(this, "当前已有虚拟屏，请先关闭后再启动", Toast.LENGTH_SHORT).show()
            return
        }

        val operation = ++displayOperationGeneration

        lifecycleScope.launch {
            // Detect the target launch Activity before creating the display.
            // Landscape apps such as games therefore receive a landscape
            // Virtual Display and no longer get a giant portrait black area.
            val detectedLandscape = withContext(Dispatchers.Default) {
                detectTargetLandscape(pkg)
            }
            if (detectedLandscape != null) detectedTargetLandscape = detectedLandscape
            displayLandscape = when (forceOrientation) {
                1 -> true
                2 -> false
                else -> detectedLandscape ?: displayLandscape
            }
            val position = resolutionSpinner.selectedItemPosition
                .coerceIn(0, resolutionPresets.lastIndex)
            val preset = resolutionPresets[position]
            applySelectedResolutionGeometry(preset)
            applyPreviewBufferSize()
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            updateResolutionInfo()

            virtualDisplayStatus.text = "连接虚拟屏后端…"

            val bound = withContext(Dispatchers.IO) {
                VirtualDisplayManager.ensureBound().also { if (it) VirtualDisplayManager.releaseAll() }
            }
            if (!bound) {
                if (operation == displayOperationGeneration) {
                    virtualDisplayStatus.text = "连接失败（确认 Shizuku 已授权本应用）"
                }
                return@launch
            }

            if (operation != displayOperationGeneration) return@launch

            virtualDisplayStatus.text = "创建虚拟屏…"
            if (previewSurface?.isValid != true) {
                virtualDisplayStatus.text = "预览 Surface 尚未就绪，请稍后再试"
                return@launch
            }

            // First create a real display with an internal ImageReader sink.
            // Then launch the target Activity, and only after that switch the
            // output to our preview Surface. This isolates the launch/render
            // timing from the UI Surface lifecycle.
            val displayId = withContext(Dispatchers.IO) {
                VirtualDisplayManager.createDisplay(
                    "vc_display_1", displayWidth, displayHeight, displayDpi
                )
            }

            if (displayId < 0) {
                if (operation == displayOperationGeneration) {
                    virtualDisplayStatus.text = "创建虚拟屏失败，查看日志目录与 Logcat tag VDUserService"
                }
                return@launch
            }

            // The user may have pressed close/aspect-ratio while createVirtualDisplay
            // was blocked in Binder. Do not orphan the newly-created display.
            if (operation != displayOperationGeneration || isFinishing) {
                withContext(Dispatchers.IO) {
                    VirtualDisplayManager.release(displayId)
                }
                return@launch
            }

            currentDisplayId = displayId
            setPreviewRunning(true)
            virtualDisplayStatus.text = "虚拟屏 #$displayId 已创建，正在启动 $pkg…"

            val ok = withContext(Dispatchers.IO) {
                VirtualDisplayManager.launch(pkg, displayId)
            }

            if (operation != displayOperationGeneration || isFinishing) {
                if (currentDisplayId == displayId) currentDisplayId = -1
                setPreviewRunning(false)
                withContext(Dispatchers.IO) {
                    VirtualDisplayManager.release(displayId)
                }
                return@launch
            }

            if (ok) {
                virtualDisplayStatus.text = "应用已启动，等待渲染 Surface…"
                kotlinx.coroutines.delay(SURFACE_ATTACH_DELAY_MS)

                val surfaceAfterLaunch = previewSurface
                if (operation != displayOperationGeneration ||
                    isFinishing ||
                    currentDisplayId != displayId
                ) {
                    withContext(Dispatchers.IO) {
                        VirtualDisplayManager.release(displayId)
                    }
                    return@launch
                }

                if (surfaceAfterLaunch?.isValid != true) {
                    currentDisplayId = -1
                    setPreviewRunning(false)
                    withContext(Dispatchers.IO) {
                        VirtualDisplayManager.release(displayId)
                    }
                    virtualDisplayStatus.text = "应用已启动，但预览 Surface 无效，虚拟屏已释放"
                    return@launch
                }

                val attached = withContext(Dispatchers.IO) {
                    VirtualDisplayManager.setDisplaySurface(displayId, surfaceAfterLaunch)
                }
                if (!attached) {
                    currentDisplayId = -1
                    setPreviewRunning(false)
                    withContext(Dispatchers.IO) {
                        VirtualDisplayManager.release(displayId)
                    }
                    virtualDisplayStatus.text = "预览 Surface 绑定失败，虚拟屏已释放"
                    return@launch
                }
            } else {
                currentDisplayId = -1
                setPreviewRunning(false)
                withContext(Dispatchers.IO) {
                    VirtualDisplayManager.release(displayId)
                }
            }

            virtualDisplayStatus.text = if (ok) {
                "已在虚拟屏 #$displayId 启动 $pkg，切回桌面看看它是否还在后台跑"
            } else {
                "启动失败，虚拟屏已自动释放；详细输出已保存到 Android/data/com.zz213119.virtualclicker/files/logs/"
            }
        }
    }

    private fun readInputInt(editText: android.widget.EditText, defaultValue: Int): Int {
        return editText.text.toString().trim().toIntOrNull() ?: defaultValue
    }

    private fun sendTestTap() {
        val displayId = currentDisplayId
        if (displayId < 0) {
            inputTestStatus.text = "请先成功启动一个虚拟屏应用"
            return
        }

        val x = readInputInt(inputX, displayWidth / 2)
        val y = readInputInt(inputY, displayHeight / 2)

        lifecycleScope.launch {
            inputTestStatus.text = "正在发送点击：display=$displayId ($x,$y)…"
            val ok = withContext(Dispatchers.IO) {
                VirtualDisplayManager.tap(displayId, x.toFloat(), y.toFloat())
            }
            inputTestStatus.text = if (ok) {
                "点击发送成功：display=$displayId ($x,$y)"
            } else {
                "点击发送失败，查看日志目录"
            }
        }
    }

    private fun sendTestLongPress() {
        val displayId = currentDisplayId
        if (displayId < 0) {
            inputTestStatus.text = "请先成功启动一个虚拟屏应用"
            return
        }

        val x = readInputInt(inputX, 540)
        val y = readInputInt(inputY, 960)
        val duration = readInputInt(inputDuration, 1000).coerceIn(1, 30000)

        lifecycleScope.launch {
            inputTestStatus.text = "正在发送长按：display=$displayId ($x,$y) ${duration}ms…"
            val ok = withContext(Dispatchers.IO) {
                VirtualDisplayManager.longPress(displayId, x.toFloat(), y.toFloat(), duration)
            }
            inputTestStatus.text = if (ok) {
                "长按发送成功：display=$displayId ($x,$y) ${duration}ms"
            } else {
                "长按发送失败，查看日志目录"
            }
        }
    }

    private fun releaseCurrentDisplay() {
        // Invalidate any create/launch coroutine that is still in flight.
        displayOperationGeneration++

        val displayId = currentDisplayId
        if (displayId < 0) {
            inputTestStatus.text = "当前没有受 VirtualClicker 管理的虚拟屏"
            return
        }

        // Clear the UI-owned id immediately so a second close or another
        // surface callback cannot release the same display twice.
        currentDisplayId = -1
        setPreviewRunning(false)
        stopAutoClicker()
        clearCoordinateMarkers()

        val clickAt = android.os.SystemClock.uptimeMillis()
        lifecycleScope.launch {
            virtualDisplayStatus.text = "正在彻底释放虚拟屏 #$displayId…"
            val ioMs = withContext(Dispatchers.IO) {
                val t0 = android.os.SystemClock.uptimeMillis()
                VirtualDisplayManager.release(displayId)
                android.os.SystemClock.uptimeMillis() - t0
            }
            com.zz213119.virtualclicker.service.LogWriter.write("UI CLOSE", "displayId=$displayId release(IO)=${ioMs}ms total=${android.os.SystemClock.uptimeMillis() - clickAt}ms")
            virtualDisplayStatus.text = "已释放虚拟屏 #$displayId，系统显示资源正在完成清理"
            inputTestStatus.text = "虚拟屏已释放"
        }
    }
    // 用 GetContent(ACTION_GET_CONTENT)：系统选择器侧边栏会列出所有支持“选择文件”的应用（各种文件管理器、MT 管理器等），
    // 而 OpenDocument 只会列出系统自带的文档来源。
    private val importScriptLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val raw = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes().let { b -> if (b.size > 1_000_000) null else String(b, Charsets.UTF_8) } }
            }.getOrNull()
            val box = importInputRef
            if (box != null && raw != null) {
                box.setText(raw)
            } else {
                importScriptFromText(raw)
            }
        }
    }
    private var importInputRef: android.widget.EditText? = null

    private val appPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val label = result.data?.getStringExtra(AppPickerActivity.EXTRA_LABEL)
            val pkg = result.data?.getStringExtra(AppPickerActivity.EXTRA_PACKAGE_NAME)
            selectedPackageName = pkg
            appList.text = if (pkg != null) "已选择：$label\n$pkg" else ""

            if (pkg != null) {
                preferences.edit()
                    .putString(PREF_SELECTED_PACKAGE, pkg)
                    .putString(PREF_SELECTED_LABEL, label ?: pkg)
                    .apply()
            }

            if (pkg != null && currentDisplayId < 0) {
                applyDetectedOrientation(pkg)
            }
            if (pkg == "com.tencent.mm") showWeChatDarkModeTip()
        }
    }

    /**
     * 选择微信时提示：系统深色模式开着的话，手动控制时微信会在点击后被系统重启（整屏黑一下）。
     * 需要先关掉系统深色模式；提示强制阅读 3 秒，可勾选“下次不再提示”。系统当前不是深色时不弹。
     */
    private fun showWeChatDarkModeTip() {
        if (preferences.getBoolean(PREF_WECHAT_DARK_TIP_OFF, false)) return
        val systemDark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (!systemDark) return
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        box.addView(android.widget.TextView(this).apply {
            text = "检测到手机的系统深色模式是开着的。\n\n在虚拟屏里用微信时，手动点击会让系统重启微信页面，表现为每点一下整屏黑一下。" +
                "请先到系统设置里把「深色模式」关掉（微信自己的深色设置可以保留）。\n\n" +
                "也可以在“应用设置”里打开“虚拟屏运行期间临时关闭系统深色模式”，由本应用自动处理。"
            textSize = 15f
        })
        val never = android.widget.CheckBox(this).apply { text = "下次不再提示" }
        box.addView(never)
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("使用微信前请先关闭深色模式")
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("我知道了", null)
            .setNeutralButton("去显示设置", null)
            .create()
        dlg.show()
        val ok = dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
        val go = dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
        ok.isEnabled = false
        go.isEnabled = false
        fun finish(openSettings: Boolean) {
            if (never.isChecked) preferences.edit().putBoolean(PREF_WECHAT_DARK_TIP_OFF, true).apply()
            dlg.dismiss()
            if (openSettings) runCatching { startActivity(Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS)) }
        }
        ok.setOnClickListener { finish(false) }
        go.setOnClickListener { finish(true) }
        object : android.os.CountDownTimer(3000, 250) {
            override fun onTick(ms: Long) { ok.text = "我知道了（${(ms + 999) / 1000}）" }
            override fun onFinish() {
                ok.text = "我知道了"
                ok.isEnabled = true
                go.isEnabled = true
            }
        }.start()
    }

    /** 供后续 Phase 1 的 createDisplay+launch 调用链使用。 */
    var selectedPackageName: String? = null
        private set

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)

        // Physical rotation only relayouts the controller page. It must not
        // tear down the Shizuku UserService, Virtual Display, or target app.
        runCatching {
            previewContainer.setAspectRatio(displayWidth, displayHeight)
            applyPreviewBufferSize()
            updateResolutionInfo()
        }.onFailure {
            android.util.Log.w("MainActivity", "configuration relayout failed", it)
        }

        setPreviewRunning(currentDisplayId >= 0)
        previewContainer.post {
            coordinateMarkers.forEach { marker ->
                marker.setNormalizedPosition(marker.normalizedX, marker.normalizedY)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_DISPLAY_ID, currentDisplayId)
        outState.putString(STATE_SELECTED_PACKAGE, selectedPackageName)
        outState.putString(
            STATE_SELECTED_LABEL,
            if (::appList.isInitialized) {
                appList.text?.toString()?.substringBefore("\n")?.removePrefix("已选择：")
            } else {
                null
            }
        )
        outState.putInt(STATE_DISPLAY_WIDTH, displayWidth)
        outState.putInt(STATE_DISPLAY_HEIGHT, displayHeight)
        outState.putInt(STATE_DISPLAY_DPI, displayDpi)
        outState.putBoolean(STATE_DISPLAY_LANDSCAPE, displayLandscape)
        outState.putInt(STATE_FORCE_ORIENTATION, forceOrientation)
        outState.putInt(
            STATE_RESOLUTION_POSITION,
            if (::resolutionSpinner.isInitialized) resolutionSpinner.selectedItemPosition else 2
        )
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        val changingConfigurations = isChangingConfigurations

        if (!changingConfigurations) {
            // A real finish/teardown releases the virtual display. Rotation
            // does not: the backend and target app must keep running.
            displayOperationGeneration++
            val displayId = currentDisplayId
            currentDisplayId = -1
            stopAutoClicker()
            clearCoordinateMarkers()

            if (displayId >= 0) {
                runCatching {
                    VirtualDisplayManager.release(displayId)
                }.onFailure {
                    android.util.Log.e("MainActivity", "final virtual display release failed", it)
                }
            }
        }

        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        controller.unbind()
        super.onDestroy()
    }
    private var uiPollJob: kotlinx.coroutines.Job? = null

    // ---- AI 助手（实验，默认关闭）----
    private var aiWired = false

    private fun setupAiPanel() {
        val panel = findViewById<View>(R.id.aiPanel)
        val enabled = Prefs.aiEnabled(this)
        panel.visibility = if (enabled) View.VISIBLE else View.GONE
        val session = com.zz213119.virtualclicker.ai.AiHub.session(this)
        if (!enabled) {
            session.listener = null
            session.statusListener = null
            return
        }
        val log = findViewById<TextView>(R.id.aiLog)
        val status = findViewById<TextView>(R.id.aiStatus)
        val input = findViewById<android.widget.EditText>(R.id.aiInput)
        val send = findViewById<Button>(R.id.aiSendButton)
        val scroll = findViewById<android.widget.ScrollView>(R.id.aiScroll)
        val config = findViewById<Button>(R.id.aiConfigButton)
        val newChat = findViewById<Button>(R.id.aiClearButton)
        val history = findViewById<Button>(R.id.aiHistoryButton)
        val saveScript = findViewById<Button>(R.id.aiSaveScriptButton)
        val modeBtn = findViewById<Button>(R.id.aiModeButton)
        fun refreshMode() {
            modeBtn.text = "模式：" + com.zz213119.virtualclicker.ai.AiConfig.modeLabel(com.zz213119.virtualclicker.ai.AiConfig.mode(this))
        }
        // 不能用 fullScroll(FOCUS_DOWN)：它会去找并抢焦点，外层页面会跟着跳到别的控件（表现为页面自己往上/往下拉）
        fun toBottom() = scroll.post {
            val dy = (scroll.getChildAt(0)?.height ?: 0) - scroll.height
            if (dy > 0) scroll.scrollTo(0, dy)
        }
        fun refreshLog() {
            log.text = session.displayText()
            toBottom()
        }
        if (!aiWired) {
            aiWired = true
            styleButton(send, true)
            styleButton(config, false)
            styleButton(newChat, false)
            styleButton(history, false)
            styleButton(saveScript, false)
            styleButton(modeBtn, false)
            modeBtn.setOnClickListener {
                val cur = com.zz213119.virtualclicker.ai.AiConfig.mode(this)
                val nxt = com.zz213119.virtualclicker.ai.AiConfig.nextMode(cur)
                com.zz213119.virtualclicker.ai.AiConfig.setMode(this, nxt)
                refreshMode()
                Toast.makeText(this, when (nxt) {
                    com.zz213119.virtualclicker.ai.AiConfig.MODE_FAST -> "快速模式：少读屏、少等待，适合简单任务"
                    com.zz213119.virtualclicker.ai.AiConfig.MODE_ACCURATE -> "高准确度模式：每步确认、放大读小字、答完自检，更慢更费"
                    else -> "标准模式"
                }, Toast.LENGTH_SHORT).show()
            }
            config.setOnClickListener { com.zz213119.virtualclicker.ai.AiConfigDialog.show(this) }
            newChat.setOnClickListener {
                if (com.zz213119.virtualclicker.ai.AiHub.isRunning()) {
                    Toast.makeText(this, "AI 正在运行，请先点“停止”", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                session.newChat()
                status.text = ""
                refreshLog()
            }
            saveScript.setOnClickListener {
                if (!session.hasRecorded()) {
                    Toast.makeText(this, "还没有可保存的操作：需要先开启“允许 AI 操作虚拟屏”，并让 AI 操作过", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val dp = resources.displayMetrics.density
                val box = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
                }
                val nameEt = android.widget.EditText(this).apply {
                    hint = "脚本名称"
                    setText(session.currentTitle().ifBlank { "AI脚本" })
                    setSingleLine(true)
                }
                val waitEt = android.widget.EditText(this).apply {
                    hint = "相邻操作之间的间隔（毫秒），0 = 不加"
                    setText("1000")
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }
                box.addView(nameEt)
                box.addView(waitEt)
                android.app.AlertDialog.Builder(this)
                    .setTitle("把 AI 最近一次的操作存成脚本")
                    .setMessage("会在每两个操作之间自动加入等待。存好后可在脚本编辑器里改。")
                    .setView(box)
                    .setPositiveButton("保存") { _, _ ->
                        val n = nameEt.text.toString().trim()
                        val w = waitEt.text.toString().toLongOrNull() ?: 1000L
                        val exists = com.zz213119.virtualclicker.script.ScriptRepository.exists(this, n)
                        fun doSave(over: Boolean) {
                            val msg = session.saveScript(n, w, "last_task", over)
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                        if (exists) {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("已有同名脚本")
                                .setMessage("覆盖「$n」？")
                                .setPositiveButton("覆盖") { _, _ -> doSave(true) }
                                .setNegativeButton("取消", null)
                                .show()
                        } else doSave(false)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            history.setOnClickListener {
                val list = session.chats()
                if (list.isEmpty()) {
                    Toast.makeText(this, "还没有历史对话", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                val items = list.map {
                    fmt.format(java.util.Date(it.updated)) + "  " + it.title + (if (it.id == session.currentId()) "  ✓" else "")
                }.toTypedArray()
                val dlg = android.app.AlertDialog.Builder(this)
                    .setTitle("历史对话（点一下打开，长按删除）")
                    .setItems(items) { _, i ->
                        if (com.zz213119.virtualclicker.ai.AiHub.isRunning()) {
                            Toast.makeText(this, "AI 正在运行，请先点“停止”", Toast.LENGTH_SHORT).show()
                        } else {
                            session.open(list[i].id)
                            refreshLog()
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .create()
                dlg.setOnShowListener {
                    dlg.listView.setOnItemLongClickListener { _, _, pos, _ ->
                        android.app.AlertDialog.Builder(this)
                            .setTitle("删除这条对话？")
                            .setMessage(list[pos].title)
                            .setPositiveButton("删除") { _, _ ->
                                if (com.zz213119.virtualclicker.ai.AiHub.isRunning() && list[pos].id == session.currentId()) {
                                    Toast.makeText(this, "这条对话正在运行，请先点“停止”", Toast.LENGTH_SHORT).show()
                                } else {
                                    session.deleteChat(list[pos].id)
                                    dlg.dismiss()
                                    refreshLog()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                        true
                    }
                }
                dlg.show()
            }
            send.setOnClickListener {
                // 正在回答/操作时，这个按钮变成“停止”
                if (com.zz213119.virtualclicker.ai.AiHub.isRunning()) {
                    com.zz213119.virtualclicker.ai.AiHub.stop(this)
                    status.text = "正在停止…"
                    return@setOnClickListener
                }
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setOnClickListener
                if (!com.zz213119.virtualclicker.ai.AiConfig.isReady(this)) {
                    Toast.makeText(this, "请先点“配置”填写接口地址、密钥和模型", Toast.LENGTH_SHORT).show()
                    com.zz213119.virtualclicker.ai.AiConfigDialog.show(this)
                    return@setOnClickListener
                }
                val did = if (currentDisplayId >= 0) currentDisplayId else VirtualDisplayManager.oneClickDisplayId
                input.setText("")
                send.text = "停止"
                status.text = "思考中…"
                com.zz213119.virtualclicker.ai.AiHub.start(this, text, did)
            }
        }
        // 每次回到前台：重新显示当前对话，并挂上实时监听（任务在后台跑的时候也不会丢内容）
        refreshMode()
        refreshLog()
        send.text = if (com.zz213119.virtualclicker.ai.AiHub.isRunning()) "停止" else "发送"
        session.listener = { t ->
            runOnUiThread {
                log.append(t)
                toBottom()
            }
        }
        session.statusListener = { st ->
            runOnUiThread {
                status.text = st
                send.text = if (st.isEmpty()) "发送" else "停止"
            }
        }
    }


    private var currentTab = 0
    private var lastHomeStatusKey = ""
    private var indL = 0f
    private var indR = 0f
    private var indAnim: android.animation.AnimatorSet? = null
    private var previewRevealRunnable: Runnable? = null
    private val tabIds = listOf(R.id.navHome, R.id.navScripts, R.id.navSettings)
    private val pageIds = listOf(R.id.pageHome, R.id.pageScripts, R.id.pageSettings)

    /** 底部三个标签：首页 / 脚本 / 设置。所有控件仍在同一个 Activity 里，只切换显示哪一页。 */
    private fun setupBottomNav() {
        val root = findViewById<View>(R.id.mainRoot)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, b.top, 0, b.bottom)
            insets
        }
        tabIds.forEachIndexed { i, id -> findViewById<View>(id).setOnClickListener { selectTab(i) } }
        // 首页顶部的状态卡片：点一下直接去“设置”页的连接区
        findViewById<View>(R.id.homeStatusCard).setOnClickListener { selectTab(2) }
        // 液态玻璃指示块：布局完成后（或尺寸变化时）把它放到当前标签上，不带动画
        findViewById<View>(R.id.bottomNav).addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ ->
            if ((r - l) != (or2 - ol) || indR <= indL) moveIndicator(currentTab, animate = false)
        }
        selectTab(currentTab, animate = false)
    }

    private fun tabBounds(i: Int): Pair<Float, Float> {
        val v = findViewById<View>(tabIds[i])
        val inset = dp(6).toFloat()
        return (v.left + inset) to (v.right - inset)
    }

    private fun applyIndicator(l: Float, r: Float) {
        indL = l; indR = r
        val ind = findViewById<View>(R.id.navIndicator)
        ind.translationX = l
        val w = (r - l).toInt().coerceAtLeast(1)
        if (ind.layoutParams.width != w) {
            ind.layoutParams.width = w
            ind.requestLayout()
        }
    }

    /** 指示块在标签间“流”过去：先伸出去（前沿带一点回弹），后沿再追上来，像液体被拉伸又收拢。 */
    private fun moveIndicator(i: Int, animate: Boolean) {
        val (tl, tr) = tabBounds(i)
        if (tr <= tl) return
        indAnim?.cancel()
        if (!animate || indR <= indL) {
            applyIndicator(tl, tr)
            return
        }
        val fromL = indL
        val fromR = indR
        val right = tl > fromL
        var l = fromL
        var r = fromR
        val aL = android.animation.ValueAnimator.ofFloat(fromL, tl).apply {
            duration = if (right) 420 else 300
            startDelay = if (right) 50 else 0
            interpolator = if (right) android.view.animation.DecelerateInterpolator(1.8f) else android.view.animation.OvershootInterpolator(1.1f)
            addUpdateListener { l = it.animatedValue as Float; applyIndicator(l, r) }
        }
        val aR = android.animation.ValueAnimator.ofFloat(fromR, tr).apply {
            duration = if (right) 300 else 420
            startDelay = if (right) 0 else 50
            interpolator = if (right) android.view.animation.OvershootInterpolator(1.1f) else android.view.animation.DecelerateInterpolator(1.8f)
            addUpdateListener { r = it.animatedValue as Float; applyIndicator(l, r) }
        }
        indAnim = android.animation.AnimatorSet().apply {
            playTogether(aL, aR)
            start()
        }
    }

    private fun selectTab(i: Int, animate: Boolean = true) {
        val old = currentTab
        currentTab = i
        // 标签颜色
        listOf("Home", "Scripts", "Settings").forEachIndexed { idx, n ->
            fun rid(s: String) = resources.getIdentifier("nav$n$s", "id", packageName)
            val on = idx == i
            findViewById<android.widget.ImageView>(rid("Icon")).imageTintList = android.content.res.ColorStateList.valueOf(
                getColor(if (on) R.color.vc_primary else R.color.vc_text2)
            )
            findViewById<TextView>(rid("Label")).apply {
                setTextColor(getColor(if (on) R.color.vc_primary else R.color.vc_text2))
                setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
        }
        moveIndicator(i, animate && old != i)
        // 注意：这里要用 findViewById 而不是 previewContainer 属性——setupBottomNav 在 onCreate 里很早就会调用 selectTab，
        // 那时 previewContainer 还没初始化，直接用会在启动时闪退。
        val preview = findViewById<View>(R.id.previewContainer)
        // 虚拟屏预览(SurfaceView)不参与过渡动画：离开首页时立刻藏起来，回到首页时过一会儿再显示，
        // 避免它不透明地跟着页面滑动。
        previewRevealRunnable?.let { preview.removeCallbacks(it) }
        previewRevealRunnable = null
        if (animate && old != i && (old == 0 || i == 0)) {
            preview.visibility = View.INVISIBLE
            if (i == 0) {
                val r = Runnable { preview.visibility = View.VISIBLE; previewRevealRunnable = null }
                previewRevealRunnable = r
                preview.postDelayed(r, 150)
            }
        } else if (i == 0) {
            preview.visibility = View.VISIBLE
        }
        slidePagesTo(i, animate && old != i)
    }

    private var pagerPos = 0f                 // 当前“翻页位置”（0=首页，1=脚本，2=设置，中间值表示正在滑动）
    private var pagerAnim: android.animation.ValueAnimator? = null

    /**
     * 模仿参考应用的切换：三个页面像一排并排放着，一起横向滑动（没有淡入淡出），
     * 一次约 0.26 秒，先加速再减速地停下；隔着一个标签切换时会一路滑过中间的页面，而不是直接跳过去。
     * 方向是常规的翻页方向：点右边的标签，页面向左滑、新页面从右边滑入；点左边的标签则相反。
     * （11-29 逐帧量过参考录屏的页面位置：首页→工具时工具页从右往左移进来；关于→首页时页面向右移、中间的工具页从左到右经过。
     * 上一版我把方向看反了。）
     */
    private fun slidePagesTo(target: Int, animate: Boolean) {
        pagerAnim?.cancel()
        val container = findViewById<View>(pageIds[0]).parent as View
        val w = container.width.toFloat()
        fun apply(pos: Float) {
            pagerPos = pos
            pageIds.forEachIndexed { j, id ->
                val v = findViewById<View>(id)
                v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f
                v.translationX = (j - pos) * w
                v.visibility = if (kotlin.math.abs(pos - j) < 1f) View.VISIBLE else View.INVISIBLE
            }
        }
        fun finish() {
            pagerPos = target.toFloat()
            pageIds.forEachIndexed { j, id ->
                val v = findViewById<View>(id)
                v.translationX = 0f
                v.visibility = if (j == target) View.VISIBLE else View.GONE
            }
        }
        if (!animate || w <= 0f) {
            finish()
            return
        }
        // 动画开始前先把起点位置摆好（接着上一次没滑完的位置继续）
        apply(pagerPos)
        pagerAnim = android.animation.ValueAnimator.ofFloat(pagerPos, target.toFloat()).apply {
            duration = 260
            interpolator = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { apply(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) finish() }
            })
            start()
        }
    }

    /** 把连接状态同步到首页顶部的状态卡片（每秒调用一次，没变化就不动）。 */
    private fun syncHomeStatus() {
        val backend = backendStatus.text.toString()
        val shizuku = shizukuStatus.text.toString().lineSequence().firstOrNull().orEmpty()
        val connected = backend.contains("已连接")
        val connecting = backend.contains("连接中")
        val key = "$connected|$connecting|$shizuku"
        if (key == lastHomeStatusKey) return
        lastHomeStatusKey = key
        val title = when {
            connected -> "后台已连接"
            connecting -> "正在连接后台…"
            else -> "后台未连接"
        }
        findViewById<TextView>(R.id.homeStatusTitle).text = title
        findViewById<TextView>(R.id.homeStatusSub).text =
            if (connected) shizuku else "$shizuku · 点这里去“设置”连接"
        val ok = connected || connecting
        findViewById<android.widget.ImageView>(R.id.homeStatusIcon).setImageResource(if (ok) R.drawable.ic_check else R.drawable.ic_warning)
        val card = findViewById<View>(R.id.homeStatusCard)
        card.setBackgroundResource(if (ok) R.drawable.bg_card_primary else R.drawable.bg_card_error)
        val fg = getColor(if (ok) R.color.vc_on_primary_container else R.color.vc_on_error_container)
        findViewById<android.widget.ImageView>(R.id.homeStatusIcon).imageTintList = android.content.res.ColorStateList.valueOf(fg)
        findViewById<TextView>(R.id.homeStatusTitle).setTextColor(fg)
        findViewById<TextView>(R.id.homeStatusSub).setTextColor(fg)
    }


    /** 脚本页下半部分：已保存的脚本列表（来自脚本编辑器或 AI 的“存脚本”）。 */
    private fun refreshSavedScripts() {
        val container = findViewById<android.widget.LinearLayout>(R.id.savedScriptsContainer)
        container.removeAllViews()
        val names = com.zz213119.virtualclicker.script.ScriptRepository.listNames(this)
        if (names.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "还没有保存的脚本。可以点右上角“导入脚本”，或在首页的 AI 助手里让 AI“存脚本”，或用上面的脚本编辑器创建。"
                setTextColor(getColor(R.color.vc_text2))
                textSize = 13f
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }
        for (name in names) {
            val script = com.zz213119.virtualclicker.script.ScriptRepository.load(this, name) ?: continue
            val json = com.zz213119.virtualclicker.script.ScriptJson.encode(script)
            val item = layoutInflater.inflate(R.layout.item_saved_script, container, false)
            item.findViewById<TextView>(R.id.scriptName).text = script.name
            item.findViewById<TextView>(R.id.scriptMeta).text =
                "${script.actions.size} 个动作 · 重复 " + (if (script.repeatCount == 0) "无限" else "${script.repeatCount}") + " 次"
            val bytes = json.toByteArray().size
            item.findViewById<TextView>(R.id.scriptSize).text =
                if (bytes < 1024) "$bytes B" else String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
            item.findViewById<View>(R.id.scriptPlay).setOnClickListener { runSavedScript(script) }
            item.findViewById<View>(R.id.scriptEdit).setOnClickListener {
                com.zz213119.virtualclicker.script.ScriptRepository.rememberLast(this, script.name)
                startActivity(
                    Intent(this, com.zz213119.virtualclicker.ui.ScriptEditorActivity::class.java)
                        .putExtra(com.zz213119.virtualclicker.ui.ScriptEditorActivity.EXTRA_DISPLAY_ID, currentDisplayId)
                        .putExtra("extra_editor_display_width", displayWidth)
                        .putExtra("extra_editor_display_height", displayHeight)
                )
            }
            item.findViewById<View>(R.id.scriptShare).setOnClickListener {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, script.name)
                    .putExtra(Intent.EXTRA_TEXT, json)
                startActivity(Intent.createChooser(send, "分享脚本"))
            }
            item.findViewById<View>(R.id.scriptDelete).setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("删除脚本")
                    .setMessage("确定删除“${script.name}”吗？删除后无法恢复。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        com.zz213119.virtualclicker.script.ScriptRepository.delete(this, script.name)
                        refreshSavedScripts()
                    }
                    .show()
                    .also { it.window?.setBackgroundDrawableResource(R.drawable.bg_dialog) }
            }
            container.addView(item)
        }
    }


    /** “导入脚本”：弹出一个输入框，让用户手动粘贴 / 输入脚本内容；也可以点“选择文件”把文件内容填进框里。 */
    private fun showImportScriptDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_import_script, null)
        val input = view.findViewById<android.widget.EditText>(R.id.importInput)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        importInputRef = input
        dialog.setOnDismissListener { importInputRef = null }
        view.findViewById<View>(R.id.importPickFile).setOnClickListener {
            importScriptLauncher.launch("*/*")
        }
        view.findViewById<View>(R.id.importCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.importConfirm).setOnClickListener {
            val ok = importScriptFromText(input.text?.toString())
            if (ok) {
                dialog.dismiss()
            } else {
                input.error = "不是有效的脚本内容"
            }
        }
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    /** 返回 true 表示内容有效并已处理（导入，或弹出了同名处理框）；false 表示内容无效。 */
    private fun importScriptFromText(raw: String?): Boolean {
        val script = raw?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { com.zz213119.virtualclicker.script.ScriptJson.decode(it) }
        if (script == null) {
            return false
        }
        if (script.actions.isEmpty()) {
            Toast.makeText(this, "这个脚本里没有动作，已忽略", Toast.LENGTH_SHORT).show()
            return true
        }
        val repo = com.zz213119.virtualclicker.script.ScriptRepository
        if (!repo.exists(this, script.name)) {
            repo.saveOrUpdate(this, script)
            refreshSavedScripts()
            Toast.makeText(this, "已导入：${script.name}", Toast.LENGTH_SHORT).show()
            return true
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("已有同名脚本")
            .setMessage("“${script.name}”已经存在，要怎么处理？")
            .setNegativeButton("取消", null)
            .setNeutralButton("另存为副本") { _, _ ->
                var n = 2
                while (repo.exists(this, "${script.name} ($n)")) n++
                val copy = script.copy(name = "${script.name} ($n)")
                repo.saveOrUpdate(this, copy)
                refreshSavedScripts()
                Toast.makeText(this, "已导入：${copy.name}", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("覆盖") { _, _ ->
                repo.saveOrUpdate(this, script)
                refreshSavedScripts()
                Toast.makeText(this, "已覆盖：${script.name}", Toast.LENGTH_SHORT).show()
            }
            .show()
            .also { it.window?.setBackgroundDrawableResource(R.drawable.bg_dialog) }
        return true
    }

    private fun runSavedScript(script: com.zz213119.virtualclicker.script.ScriptDefinition) {
        if (currentDisplayId < 0) {
            Toast.makeText(this, "请先在首页启动虚拟屏", Toast.LENGTH_SHORT).show()
            return
        }
        if (script.actions.isEmpty()) {
            Toast.makeText(this, "这个脚本没有动作", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, com.zz213119.virtualclicker.service.ScriptRunnerService::class.java)
            .setAction(com.zz213119.virtualclicker.service.ScriptRunnerService.ACTION_RUN)
            .putExtra(com.zz213119.virtualclicker.service.ScriptRunnerService.EXTRA_DISPLAY_ID, currentDisplayId)
            .putExtra(
                com.zz213119.virtualclicker.service.ScriptRunnerService.EXTRA_SCRIPT_JSON,
                com.zz213119.virtualclicker.script.ScriptJson.encode(script)
            )
        runCatching { androidx.core.content.ContextCompat.startForegroundService(this, intent) }
            .onSuccess { Toast.makeText(this, "脚本已启动：${script.name}", Toast.LENGTH_SHORT).show() }
            .onFailure { Toast.makeText(this, "脚本启动失败：${it.message}", Toast.LENGTH_LONG).show() }
    }


    /**
     * 首页预览只是一张 240dp×426dp 的缩略图，却一直把 SurfaceView 的缓冲设成和虚拟屏一样大（例如 1920x1080）：
     * 每一帧都要让系统合成一次这么大的画面，加上游戏本身的渲染，GPU 压力很大。
     * 11-19 22:12 的日志里，主线程卡在 HardwareRenderer.nSyncAndDrawFrame（等渲染线程）长达约 20 秒、
     * 随后黑屏一下又恢复，像是 GPU/合成器被拖住。所以把预览缓冲缩到最长边不超过 960 像素（比例不变）。
     * 手动控制用的全屏预览是另一个 Surface，不受影响；触摸坐标按虚拟屏尺寸换算，也不受影响。
     */
    private fun applyPreviewBufferSize() {
        val maxSide = 960f
        val scale = minOf(1f, maxSide / maxOf(displayWidth, displayHeight).toFloat())
        val w = (displayWidth * scale).toInt().coerceAtLeast(2)
        val h = (displayHeight * scale).toInt().coerceAtLeast(2)
        previewSurfaceView.holder.setFixedSize(w, h)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()


    private var autoConnecting = false
    private var lastAutoConnectAt = 0L
    private var lastPruneAt = 0L

    /** 开启“只保留最近 7 天日志”后，每次回到应用时（最多每 6 小时一次）清理旧日志。 */
    private fun pruneLogsIfEnabled() {
        if (!Prefs.keepLogs7Days(this)) return
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < 6 * 3600_000L) return
        lastPruneAt = now
        lifecycleScope.launch(Dispatchers.IO) {
            if (VirtualDisplayManager.ensureBound()) VirtualDisplayManager.pruneLogsRemote(7)
        }
    }

    /** 进入应用 / 回到前台时自动检测并连接后台后端（和点“连接后端”一样），不用每次手动点。 */
    private fun autoConnectBackend() {
        if (autoConnecting) return
        if (backendStatus.text.toString().contains("已连接")) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAutoConnectAt < 4000) return
        lastAutoConnectAt = now
        if (Prefs.backendMode(this) == Prefs.MODE_ROOT) {
            autoConnecting = true
            backendStatus.text = "后台后端：Root 连接中…"
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { VirtualDisplayManager.ensureBound() }
                backendStatus.text = if (ok) "后台后端：Root 已连接" else "后台后端：Root 连接失败"
                refreshStatus()
                autoConnecting = false
            }
            return
        }
        if (!controller.isShizukuAvailable() || !runCatching { controller.hasPermission() }.getOrDefault(false)) return
        autoConnecting = true
        backendStatus.text = "后台后端：连接中…"
        controller.bind { connected ->
            runOnUiThread {
                backendStatus.text = if (connected) {
                    val info = runCatching { controller.service?.ping() }.getOrNull()
                    "后台后端：已连接\n$info"
                } else "后台后端：连接失败"
                autoConnecting = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSavedScripts()
        findViewById<android.view.View>(R.id.debugCard).visibility =
            if (Prefs.showDebugTools(this)) android.view.View.VISIBLE else android.view.View.GONE
        setupAiPanel()
        refreshStatus()
        autoConnectBackend()
        pruneLogsIfEnabled()
        refreshYihuanCard()
        syncHomeStatus()
        uiPollJob?.cancel()
        uiPollJob = lifecycleScope.launch {
            while (true) {
                refreshYihuanCard()
                adoptOneClickDisplay()
                syncHomeStatus()
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    override fun onPause() {
        uiPollJob?.cancel()
        uiPollJob = null
        // AI 对话框不在前台了：摘掉实时监听（任务在后台继续跑，回来时会重新显示完整对话）
        runCatching {
            val s = com.zz213119.virtualclicker.ai.AiHub.session(this)
            s.listener = null
            s.statusListener = null
        }
        super.onPause()
    }

    private fun styleButton(b: Button, filled: Boolean) {
        b.setBackgroundResource(if (filled) R.drawable.bg_btn_filled else R.drawable.bg_btn_tonal)
        b.setTextColor(getColor(if (filled) R.color.vc_on_primary else R.color.vc_on_tonal))
    }

    /** 异环卡片：普通 / 实验模式的标题说明，以及"开始 ↔ 关闭"按钮状态。 */
    private var lastYihuanCardKey = -1

    private fun refreshYihuanCard() {
        val svc = com.zz213119.virtualclicker.service.ScriptRunnerService
        val experimental = Prefs.oneClickMode(this)
        val active = svc.activeTaskId
        val running = active == svc.TASK_YIHUAN_SHOP || active == svc.TASK_ONE_CLICK
        // 每秒都会进来：状态没变就什么都不碰，避免每秒重设文字/样式触发整页重新布局（页面里还有个 SurfaceView）
        val key = (if (experimental) 2 else 0) + (if (running) 1 else 0)
        if (key == lastYihuanCardKey) return
        lastYihuanCardKey = key
        findViewById<TextView>(R.id.yihuanTitle).text =
            if (experimental) "异环 · 店长特供 1-1（实验）" else "异环 · 店长特供 1-1"
        findViewById<TextView>(R.id.yihuanHelp).text =
            if (experimental) "实验：全自动 —— 启动游戏 → 登录 → 进入游戏 → 都市大亨 → 店长特供 → 传送 → 走进 ORIGEN 咖啡店 → 自动刷 1-1；体力耗尽时发通知。点“关闭”可随时停止。关掉实验开关则回到半自动：需自己先把游戏停在店内。"
            else "循环：选 1-1 → 开始营业 → 点锤子 → 退出 → 领取；体力耗尽时发通知。请先在首页启动虚拟屏。点“关闭”可随时停止。"
        val btn = findViewById<Button>(R.id.runYihuanShopTask)
        if (running) {
            btn.text = "关闭"
            styleButton(btn, false)
        } else {
            btn.text = if (experimental) "一键开刷" else "开始自动刷"
            styleButton(btn, true)
        }
    }

    /** 让主页预览接管后台（一键开刷）创建的虚拟屏；虚拟屏被关闭/自动关闭后复位。 */
    private var displayMissingPolls = 0
    private var adopting = false

    /**
     * 每秒调用：(1) 保持“当前虚拟屏”状态正确；(2) 界面重建后把仍在运行的虚拟屏接管回来。
     *
     * 之前只要 DisplayManager.getDisplay(id) 返回 null 就立刻把 currentDisplayId 清成 -1：
     * 从通知回到应用时，应用的显示器缓存偶尔是过期的，会短暂返回 null，结果状态被误判成“待机”，
     * 之后 AI 再发消息拿到的屏号是 -1，就点不了了（11-25 的反馈）。
     * 现在改成：连续 3 次拿不到才去问后台服务；后台服务明确说“没有这块屏”才清除，后台没连上时不清除。
     */
    private fun adoptOneClickDisplay() {
        val dm = getSystemService(DisplayManager::class.java) ?: return
        if (currentDisplayId >= 0) {
            if (dm.getDisplay(currentDisplayId) != null) {
                displayMissingPolls = 0
            } else if (++displayMissingPolls >= 3 && !adopting) {
                adopting = true
                val id = currentDisplayId
                lifecycleScope.launch {
                    val exists = withContext(Dispatchers.IO) { VirtualDisplayManager.displayExists(id) }
                    if (exists == false && currentDisplayId == id) {
                        currentDisplayId = -1
                        setPreviewRunning(false)
                    }
                    displayMissingPolls = 0
                    adopting = false
                }
            }
            return
        }
        displayMissingPolls = 0
        val oc = VirtualDisplayManager.oneClickDisplayId
        val act = VirtualDisplayManager.activeDisplayId
        val id = if (oc >= 0) oc else act
        if (id < 0 || adopting) return
        val surface = previewSurface
        if (surface?.isValid != true) return
        adopting = true
        lifecycleScope.launch {
            val exists = withContext(Dispatchers.IO) { VirtualDisplayManager.displayExists(id) }
            when {
                exists == false -> {
                    if (id == oc) VirtualDisplayManager.oneClickDisplayId = -1
                    if (id == act) VirtualDisplayManager.activeDisplayId = -1
                }
                exists == true && currentDisplayId < 0 -> {
                    if (id == oc || VirtualDisplayManager.activeWidth <= 0) {
                        displayWidth = 1280
                        displayHeight = 720
                        displayDpi = 240
                    } else {
                        displayWidth = VirtualDisplayManager.activeWidth
                        displayHeight = VirtualDisplayManager.activeHeight
                        displayDpi = VirtualDisplayManager.activeDpi
                    }
                    applyPreviewBufferSize()
                    previewContainer.setAspectRatio(displayWidth, displayHeight)
                    updateResolutionInfo()
                    currentDisplayId = id
                    setPreviewRunning(true)
                    virtualDisplayStatus.text =
                        if (id == oc) "已接管一键开刷的虚拟屏 #$id（预览中）" else "已重新接管虚拟屏 #$id（预览中）"
                    withContext(Dispatchers.IO) { VirtualDisplayManager.setDisplaySurface(id, surface) }
                }
            }
            adopting = false
        }
    }

    private fun refreshStatus() {
        if (Prefs.backendMode(this) == Prefs.MODE_ROOT) {
            shizukuStatus.text =
                if (backendStatus.text.contains("已连接")) "Root：已授权" else "启动模式：Root（点“请求授权”检测）"
            return
        }
        val available = controller.isShizukuAvailable()
        val granted = runCatching { controller.hasPermission() }.getOrDefault(false)
        shizukuStatus.text = when {
            !available -> "Shizuku：未运行"
            granted -> "Shizuku：已运行 / 已授权"
            else -> "Shizuku：已运行 / 未授权"
        }
    }

}
