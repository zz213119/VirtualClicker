package com.zz213119.virtualclicker.ui

import android.app.Dialog
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import com.zz213119.virtualclicker.core.VirtualDisplayManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

/**
 * Immersive, letterboxed preview used for manual control. The virtual display
 * keeps its native aspect ratio while the surrounding area stays black, like a
 * desktop game preview rather than a stretched phone-sized SurfaceView.
 */
class FullscreenPreviewDialog(
    private val activity: ComponentActivity,
    private val displayId: Int,
    private val displayWidth: Int,
    private val displayHeight: Int,
    private val onClosed: () -> Unit,
    private val onPointPicked: ((Float, Float) -> Unit)? = null,
    private val onPointMoved: ((Int, Float, Float) -> Unit)? = null,
    private val onSwipeRecorded: ((Float, Float, Float, Float, Long) -> Unit)? = null
) : Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownTime = 0L
    private var pointPickMode = onPointPicked != null
    private lateinit var coordinateHint: TextView
    private val coordinateMarkers = mutableListOf<CoordinateMarkerView>()
    private var nextMarkerNumber = 1
    private lateinit var previewContainer: AspectRatioFrameLayout

    private val touchSlop by lazy { ViewConfiguration.get(context).scaledTouchSlop }
    private var pickDownX = 0f
    private var pickDownY = 0f
    private var pickMoved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        // The preview window itself requests landscape when the Virtual Display
        // is landscape. This rotates only this fullscreen window; MainActivity
        // remains in its original portrait orientation after the window closes.
        window?.attributes = window?.attributes?.apply {
            screenOrientation = if (displayWidth >= displayHeight) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
        previewContainer = AspectRatioFrameLayout(
            context,
            displayWidth.toFloat() / displayHeight.toFloat()
        )
        val surface = SurfaceView(context)
        // Match the virtual display buffer exactly. Without this, some OEM
        // SurfaceView implementations keep the fullscreen window buffer size
        // and the VirtualDisplay output can be cropped or scaled incorrectly.
        surface.holder.setFixedSize(displayWidth, displayHeight)
        previewContainer.addView(surface, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(previewContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ))

        coordinateHint = TextView(context).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            text = if (pointPickMode) "取点模式：点击记录点击；拖动记录滑动" else "手动控制模式"
        }
        root.addView(
            coordinateHint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dp,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 12.dp }
        )

        val modeButton = TextView(context).apply {
            text = if (pointPickMode) "结束取点" else "取点坐标"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(16.dp, 0, 16.dp, 0)
            contentDescription = "切换取点坐标模式"
            setOnClickListener {
                if (onPointPicked != null && pointPickMode) {
                    // In script-editor coordinate-pick mode, finishing the
                    // picker returns directly to the editor. Reopening
                    // "取点坐标" starts a fresh pick for the next action.
                    dismiss()
                } else {
                    pointPickMode = !pointPickMode
                    text = if (pointPickMode) "结束取点" else "取点坐标"
                    coordinateHint.text = if (pointPickMode) {
                        "取点模式：点击记录点击；拖动记录滑动"
                    } else {
                        "手动控制模式：点击/滑动会发送到目标应用"
                    }
                }
            }
        }
        root.addView(
            modeButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dp,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = 12.dp
                leftMargin = 16.dp
            }
        )

        // 录制进店路线：从店门口开始自己走到出现“店长特供”，再点停止；一键开刷进店后会照着回放。
        val recordButton = TextView(context).apply {
            text = "录制路线"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(16.dp, 0, 16.dp, 0)
            contentDescription = "录制进店路线"
            setOnClickListener {
                val rr = com.zz213119.virtualclicker.core.RouteRecorder
                if (!rr.recording) {
                    rr.start()
                    text = "停止录制 ●"
                    setTextColor(Color.RED)
                    coordinateHint.text = "录制中：从店门口开始走到出现“店长特供”，然后点停止录制"
                } else {
                    val (n, ms) = rr.stopAndSave(context)
                    text = "录制路线"
                    setTextColor(Color.WHITE)
                    coordinateHint.text =
                        if (n > 0) "已保存进店路线：$n 个事件，%.1f 秒".format(ms / 1000.0) else "没有录到操作"
                }
            }
        }
        root.addView(
            recordButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dp,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = 64.dp
                leftMargin = 16.dp
            }
        )

        // 试跑：在这里把已录的路线放一遍，站在起点点一下就能看到回放会走到哪（和一键开刷进店后的回放是同一段代码）
        var replayJob: kotlinx.coroutines.Job? = null
        val replayButton = TextView(context).apply {
            text = "试跑路线"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(16.dp, 0, 16.dp, 0)
            contentDescription = "试跑已录的路线"
            setOnClickListener {
                val rr = com.zz213119.virtualclicker.core.RouteRecorder
                val job = replayJob
                if (job != null && job.isActive) {
                    job.cancel()
                    text = "试跑路线"
                    coordinateHint.text = "已停止试跑"
                    return@setOnClickListener
                }
                if (rr.recording) {
                    coordinateHint.text = "请先停止录制"
                    return@setOnClickListener
                }
                if (!rr.hasRoute(context)) {
                    coordinateHint.text = "还没有录制的路线，先点“录制路线”录一遍"
                    return@setOnClickListener
                }
                text = "停止试跑"
                coordinateHint.text = "试跑中…（和一键开刷进店后的回放一样，再点一次可停止）"
                replayJob = activity.lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { rr.replay(context, displayId, displayWidth, displayHeight) { } }.getOrDefault(false)
                    }
                    text = "试跑路线"
                    coordinateHint.text = if (ok) "试跑完成" else "试跑中断"
                }
            }
        }
        root.addView(
            replayButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dp,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = 116.dp
                leftMargin = 16.dp
            }
        )

        // 隐藏 / 显示左上角那三个按钮（挡住游戏画面时用）；记住上次的选择
        val barButtons = listOf(modeButton, recordButton, replayButton)
        val barToggle = TextView(context).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(14.dp, 0, 14.dp, 0)
        }
        root.addView(
            barToggle,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                36.dp,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = 168.dp
                leftMargin = 16.dp
            }
        )
        fun applyBar(hidden: Boolean) {
            barButtons.forEach { b -> b.visibility = if (hidden) View.GONE else View.VISIBLE }
            // 隐藏按钮的同时，顶部的“手动控制模式”提示条也一起隐藏
            coordinateHint.visibility = if (hidden) View.GONE else View.VISIBLE
            val rec = com.zz213119.virtualclicker.core.RouteRecorder.recording
            barToggle.text = if (hidden) (if (rec) "显示按钮 ● 录制中" else "显示按钮 ▼") else "隐藏按钮 ▲"
            barToggle.setTextColor(if (hidden && rec) Color.RED else Color.WHITE)
            barToggle.contentDescription = if (hidden) "显示左上角按钮" else "隐藏左上角按钮"
            barToggle.alpha = if (hidden) 0.6f else 1f
            // 收起时只剩这个小按钮，贴到最上面，尽量少挡画面
            (barToggle.layoutParams as FrameLayout.LayoutParams).topMargin = if (hidden) 12.dp else 168.dp
            barToggle.requestLayout()
        }
        barToggle.setOnClickListener {
            val hide = recordButton.visibility == View.VISIBLE
            com.zz213119.virtualclicker.core.Prefs.setManualBarHidden(context, hide)
            applyBar(hide)
        }
        applyBar(com.zz213119.virtualclicker.core.Prefs.manualBarHidden(context))
        // 设置里打开了“彻底隐藏”：三个按钮和这个小按钮都不显示
        if (com.zz213119.virtualclicker.core.Prefs.manualBarAlwaysHidden(context)) {
            barButtons.forEach { b -> b.visibility = View.GONE }
            barToggle.visibility = View.GONE
            coordinateHint.visibility = View.GONE
        }

        val close = TextView(context).apply {
            text = "✕"
            textSize = 34f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "关闭全屏预览"
            setOnClickListener { dismiss() }
        }
        root.addView(close, FrameLayout.LayoutParams(64.dp, 64.dp, Gravity.TOP or Gravity.END).apply {
            topMargin = 12.dp
            marginEnd = 16.dp
        })
        setContentView(root)
        previewContainer.post { repositionMarkers() }

        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                // Re-assert the exact virtual-display buffer size after SurfaceView
                // recreation. This prevents half-frame/cropped output on Android 16
                // OEM implementations.
                holder.setFixedSize(displayWidth, displayHeight)
                activity.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VirtualDisplayManager.setDisplaySurface(displayId, holder.surface)
                    }
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                activity.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VirtualDisplayManager.setDisplaySurface(displayId, null)
                    }
                }
            }
        })

        @Suppress("ClickableViewAccessibility")
        surface.setOnTouchListener { view, event ->
            val scaleX = displayWidth.toFloat() / view.width.coerceAtLeast(1)
            val scaleY = displayHeight.toFloat() / view.height.coerceAtLeast(1)

            if (pointPickMode) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pickDownX = (event.x * scaleX).coerceIn(0f, displayWidth - 1f)
                        pickDownY = (event.y * scaleY).coerceIn(0f, displayHeight - 1f)
                        pickMoved = false
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val x = event.x * scaleX
                        val y = event.y * scaleY
                        if (hypot(x - pickDownX, y - pickDownY) > touchSlop) {
                            pickMoved = true
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        val x = (event.x * scaleX).coerceIn(0f, displayWidth - 1f)
                        val y = (event.y * scaleY).coerceIn(0f, displayHeight - 1f)

                        if (pickMoved) {
                            val durationMs =
                                (event.eventTime - event.downTime).coerceAtLeast(1L)
                            coordinateHint.text =
                                "滑动：(" + pickDownX.toInt() + ", " + pickDownY.toInt() +
                                    ") → (" + x.toInt() + ", " + y.toInt() +
                                    ") · " + durationMs + "ms"
                            onSwipeRecorded?.invoke(
                                pickDownX,
                                pickDownY,
                                x,
                                y,
                                durationMs
                            )
                        } else {
                            coordinateHint.text =
                                "坐标：X=" + x.toInt() + "  Y=" + y.toInt() + " · 长按球球可移动"
                            addCoordinateMarker(x, y)
                            onPointPicked?.invoke(x, y)
                        }

                        pickMoved = false
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        pickMoved = false
                    }
                }
                return@setOnTouchListener true
            }

            // Forward the complete DOWN -> MOVE -> UP/CANCEL stream instead of
            // synthesizing one shell `input swipe` only after the finger lifts.
            // This makes dragging responsive and lets games receive real motion.
            val transformed = MotionEvent.obtain(event)
            transformed.transform(Matrix().apply { setScale(scaleX, scaleY) })
            com.zz213119.virtualclicker.core.RouteRecorder.record(transformed, displayWidth, displayHeight)
            VirtualDisplayManager.injectMotionEventAsync(transformed, displayId) {
                coordinateHint.post { coordinateHint.text = "输入注入失败，请查看日志" }
            }
            transformed.recycle()
            true
        }
    }

    private fun addCoordinateMarker(x: Float, y: Float) {
        val number = nextMarkerNumber++
        val marker = CoordinateMarkerView(
            context,
            number,
            onMoved = { px, py ->
                val parentWidth = previewContainer.width.coerceAtLeast(1)
                val parentHeight = previewContainer.height.coerceAtLeast(1)
                val coordinateX = (px / parentWidth * displayWidth).coerceIn(0f, displayWidth - 1f)
                val coordinateY = (py / parentHeight * displayHeight).coerceIn(0f, displayHeight - 1f)
                coordinateHint.text =
                    "已调整：X=" + coordinateX.toInt() + "  Y=" + coordinateY.toInt() + " · 长按拖动中"
                onPointMoved?.invoke(number - 1, coordinateX, coordinateY)
            },
            onTapped = { px, py ->
                // A tap on an existing marker is still a valid picker tap.
                // Create another marker at exactly the same position.
                val parentWidth = previewContainer.width.coerceAtLeast(1)
                val parentHeight = previewContainer.height.coerceAtLeast(1)
                val coordinateX = (px / parentWidth * displayWidth).coerceIn(0f, displayWidth - 1f)
                val coordinateY = (py / parentHeight * displayHeight).coerceIn(0f, displayHeight - 1f)
                addCoordinateMarker(coordinateX, coordinateY)
                onPointPicked?.invoke(coordinateX, coordinateY)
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

    private fun repositionMarkers() {
        coordinateMarkers.forEach { marker ->
            marker.setNormalizedPosition(marker.normalizedX, marker.normalizedY)
        }
    }
    override fun show() {
        if (::previewContainer.isInitialized) {
            coordinateMarkers.forEach { previewContainer.removeView(it) }
        }
        coordinateMarkers.clear()
        nextMarkerNumber = 1
        forceHostLandscapeIfNeeded()
        super.show()
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
        }
    }

    override fun dismiss() {
        if (com.zz213119.virtualclicker.core.RouteRecorder.recording) {
            com.zz213119.virtualclicker.core.RouteRecorder.stopAndSave(context)
        }
        super.dismiss()
        restoreHostOrientation()
        onClosed()
    }

    // Dialog 窗口自己请求的横屏在“竖屏锁定”开着时系统不一定听（需要用户手动关锁再转屏），
    // 所以虚拟屏是横屏时，直接让宿主 Activity 请求固定横屏（SENSOR_LANDSCAPE 不受竖屏锁定影响），关闭时再还原。
    private var hostOrientationBefore: Int? = null

    private fun forceHostLandscapeIfNeeded() {
        if (displayWidth < displayHeight || hostOrientationBefore != null) return
        val host = activity as? android.app.Activity ?: return
        // 宿主没有声明自己处理方向变化的话，转屏会重建它，这里就不动，只靠窗口自己的请求
        val handles = runCatching {
            val info = host.packageManager.getActivityInfo(host.componentName, 0)
            val need = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE
            (info.configChanges and need) == need
        }.getOrDefault(false)
        if (!handles) return
        hostOrientationBefore = host.requestedOrientation
        host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun restoreHostOrientation() {
        val before = hostOrientationBefore ?: return
        hostOrientationBefore = null
        (activity as? android.app.Activity)?.requestedOrientation = before
    }

    private class AspectRatioFrameLayout(
        context: android.content.Context,
        private val aspectRatio: Float
    ) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
            val availableHeight = MeasureSpec.getSize(heightMeasureSpec)
            var width = availableWidth
            var height = (width / aspectRatio).toInt()
            if (height > availableHeight) {
                height = availableHeight
                width = (height * aspectRatio).toInt()
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
            )
        }
    }

    private val Int.dp: Int
        get() = (this * context.resources.displayMetrics.density).toInt()
}
