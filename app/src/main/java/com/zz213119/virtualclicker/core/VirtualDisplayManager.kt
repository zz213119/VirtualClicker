package com.zz213119.virtualclicker.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.zz213119.virtualclicker.BuildConfig
import com.zz213119.virtualclicker.service.IVirtualDisplayService
import com.zz213119.virtualclicker.service.VirtualDisplayUserService
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import com.zz213119.virtualclicker.service.VcRootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * App-process singleton that owns the Shizuku UserService connection.
 * Everything here runs with the app's own UID; only calls that cross
 * into `service` run with shell UID inside the separate process.
 */
object VirtualDisplayManager {

    private const val TAG = "VirtualDisplayManager"

    @Volatile
    private var service: IVirtualDisplayService? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, VirtualDisplayUserService::class.java.name)
        )
            .daemon(true)           // Keep the Shizuku UserService alive for background scripts.
            .processNameSuffix("vd_service")
            .debuggable(BuildConfig.DEBUG)
            .version(39)   // 每次修改 AIDL / UserService 代码都要 +1，否则 Shizuku 会继续复用旧的守护进程
    }

    val isBound: Boolean get() = service != null

    @Volatile
    var oneClickDisplayId: Int = -1

    /**
     * 当前在用的虚拟屏（手动启动的也算）。界面 Activity 被系统重建（比如从通知点回应用）时，它自己的 currentDisplayId 会丢成 -1，
     * 预览就变成“待机”，之后 AI 再发消息拿到的屏号是 -1，点不了。这里在进程内记一份，界面重建后据此接管回来。
     */
    @Volatile var activeDisplayId: Int = -1
    @Volatile var activeWidth: Int = 0
    @Volatile var activeHeight: Int = 0
    @Volatile var activeDpi: Int = 0

    @Volatile
    private var appContext: Context? = null

    /** 当前这条连接是用哪种模式建的（重置时要按它来拆）。 */
    @Volatile
    private var boundMode: String = Prefs.MODE_SHIZUKU

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    private fun currentMode(): String =
        appContext?.let { Prefs.backendMode(it) } ?: Prefs.MODE_SHIZUKU

    private fun pushOptions() {
        val ctx = appContext ?: return
        runCatching { service?.setKeepDisplayAwake(Prefs.keepDisplayAwake(ctx)) }
        runCatching { service?.setIdleCloseMinutes(Prefs.idleCloseMinutes(ctx)) }
        runCatching { service?.setMuteVirtualApps(Prefs.muteVirtualApps(ctx)) }
        runCatching { service?.setForceLightMode(Prefs.forceLightWhileRunning(ctx)) }
    }

    fun appendLogRemote(section: String, body: String) {
        runCatching { service?.appendLogLine(section, body) }
    }

    fun listLogs(): List<String> =
        runCatching { service?.listLogs()?.toList() }.getOrNull() ?: emptyList()

    fun readLog(name: String, offset: Long, maxLen: Int): ByteArray? =
        runCatching { service?.readLog(name, offset, maxLen) }.getOrNull()

    fun logGameDiag(displayId: Int, tag: String) {
        runCatching { service?.logGameDiag(displayId, tag) }
    }

    fun pruneLogsRemote(keepDays: Int): Int =
        runCatching { service?.pruneLogs(keepDays) ?: 0 }.getOrDefault(0)

    fun clearLogsRemote(): Int =
        runCatching { service?.clearLogs() ?: 0 }.getOrDefault(0)

    fun saveShot(name: String, data: ByteArray): Boolean =
        runCatching { service?.saveShot(name, data) ?: false }.getOrDefault(false)

    fun stopLaunchedApp(displayId: Int): Boolean =
        runCatching { service?.stopLaunchedApp(displayId) ?: false }
            .onFailure { Log.e(TAG, "stopLaunchedApp failed", it) }
            .getOrDefault(false)

    fun setScreenOffMode(enabled: Boolean): Boolean =
        runCatching { service?.setScreenOffMode(enabled) ?: false }
            .onFailure { Log.e(TAG, "setScreenOffMode failed", it) }
            .getOrDefault(false)

    /** 谁让后台服务保持“忙”（防休眠、持唤醒锁）：脚本/任务用 "script"，AI 任务用 "ai"。任意一个在忙就保持忙。 */
    private val busyTags = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun setBusy(busy: Boolean) = setBusyTag("script", busy)

    fun setBusyTag(tag: String, busy: Boolean) {
        if (busy) busyTags.add(tag) else busyTags.remove(tag)
        runCatching { service?.setBusy(busyTags.isNotEmpty()) }
    }

    fun heartbeat() { runCatching { service?.heartbeat() } }

    fun setIdleCloseMinutes(minutes: Int) { runCatching { service?.setIdleCloseMinutes(minutes) } }

    fun setTextByUiAutomation(displayId: Int, text: String): Boolean =
        runCatching { service?.setTextByUiAutomation(displayId, text) ?: false }.getOrDefault(false)

    fun inputText(displayId: Int, text: String): Boolean =
        runCatching { service?.inputText(displayId, text) ?: false }.getOrDefault(false)

    fun pressKey(displayId: Int, keyCode: Int): Boolean =
        runCatching { service?.pressKey(displayId, keyCode) ?: false }.getOrDefault(false)

    fun pressCombo(displayId: Int, keyCodes: IntArray): Boolean =
        runCatching { service?.pressCombo(displayId, keyCodes) ?: false }.getOrDefault(false)

    fun setForceLightMode(enabled: Boolean) {
        runCatching { service?.setForceLightMode(enabled) }
    }

    fun setMuteVirtualApps(enabled: Boolean) {
        runCatching { service?.setMuteVirtualApps(enabled) }
    }

    fun setKeepDisplayAwake(enabled: Boolean) {
        runCatching { service?.setKeepDisplayAwake(enabled) }
    }

    @Volatile
    private var connection: ServiceConnection? = null

    /** 自上次重置后用这个后台进程创建过几块虚拟屏。 */
    @Volatile
    private var displaysSinceReset = 0

    /**
     * 彻底重启 Shizuku 后台服务进程（等价于你手动"重启一下"）。
     * 旧进程会释放它名下所有虚拟屏并退出，下次 ensureBound() 会拉起全新的进程。
     */
    suspend fun resetService() {
        val conn = connection
        val modeAtBind = boundMode
        service = null
        connection = null
        displaysSinceReset = 0
        if (conn != null) {
            if (modeAtBind == Prefs.MODE_ROOT) {
                withContext(Dispatchers.Main) {
                    runCatching { RootService.unbind(conn) }
                    appContext?.let { c ->
                        runCatching { RootService.stop(Intent(c, VcRootService::class.java)) }
                    }
                }
            } else {
                runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
                    .onFailure { Log.w(TAG, "unbindUserService(remove) failed", it) }
            }
        }
        kotlinx.coroutines.delay(1200)
    }

    /** 创建新虚拟屏之前调用：如果这个后台进程已经建过/销毁过虚拟屏，就先换一个全新的进程。 */
    suspend fun ensureFresh(): Boolean {
        if (displaysSinceReset > 0) resetService()
        return ensureBound()
    }

    /** Binds the UserService. Safe to call repeatedly; a live binding is reused. */
    suspend fun ensureBound(): Boolean {
        service?.let { return true }
        return if (currentMode() == Prefs.MODE_ROOT) bindRoot() else bindShizuku()
    }

    private suspend fun bindRoot(): Boolean {
        val ctx = appContext ?: return false
        val hasRoot = withContext(Dispatchers.IO) {
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }
        if (!hasRoot) {
            Log.e(TAG, "root not granted")
            return false
        }
        val intent = Intent(ctx, VcRootService::class.java)
        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                            connection = this
                            boundMode = Prefs.MODE_ROOT
                            service = IVirtualDisplayService.Stub.asInterface(binder)
                            pushOptions()
                            Log.i(TAG, "Root service connected")
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onServiceDisconnected(name: ComponentName) {
                            Log.w(TAG, "Root service disconnected")
                            service = null
                        }
                    }
                    RootService.bind(intent, conn)
                }
            } ?: false
        }
    }

    private suspend fun bindShizuku(): Boolean {
        if (!Shizuku.pingBinder()) {
            Log.e(TAG, "Shizuku not running / not authorized")
            return false
        }

        return suspendCoroutine { cont ->
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    connection = this
                    boundMode = Prefs.MODE_SHIZUKU
                    service = IVirtualDisplayService.Stub.asInterface(binder)
                    pushOptions()
                    Log.i(TAG, "UserService connected")
                    cont.resume(true)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    Log.w(TAG, "UserService disconnected")
                    service = null
                }
            }
            try {
                Shizuku.bindUserService(userServiceArgs, connection)
            } catch (e: Throwable) {
                Log.e(TAG, "bindUserService failed", e)
                cont.resume(false)
            }
        }
    }

    fun createDisplay(name: String, width: Int, height: Int, dpi: Int): Int =
        runCatching { service?.createVirtualDisplay(name, width, height, dpi) ?: -1 }
            .onFailure { Log.e(TAG, "createDisplay failed", it) }
            .getOrDefault(-1)
            .also { if (it >= 0) displaysSinceReset++ }

    /** 带实时预览版本：surface 通常来自 MainActivity 里 SurfaceView 的 SurfaceHolder。 */
    fun createDisplayWithSurface(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: android.view.Surface
    ): Int =
        runCatching {
            service?.createVirtualDisplayWithSurface(name, width, height, dpi, surface) ?: -1
        }
            .onFailure { Log.e(TAG, "createDisplayWithSurface failed", it) }
            .getOrDefault(-1)

    /**
     * Detach/reattach the rendering surface without destroying the virtual
     * display. Passing null intentionally leaves the display alive but with
     * no preview surface.
     */
    @Volatile private var lastPreviewSurface: android.view.Surface? = null

    fun setDisplaySurface(displayId: Int, surface: android.view.Surface?): Boolean {
        lastPreviewSurface = surface
        return runCatching {
            service?.setVirtualDisplaySurface(displayId, surface) ?: false
        }
            .onFailure { Log.e(TAG, "setDisplaySurface failed", it) }
            .getOrDefault(false)
    }

    /**
     * 界面卡死自救（由卡顿监视线程调用，不能在主线程跑）：前台时主线程卡在 nSyncAndDrawFrame（等渲染线程），
     * 日志里 8 秒的卡死是在“虚拟屏被从预览 Surface 摘到后台接收器”那一刻解开的。
     * 所以卡住时先把虚拟屏临时摘下来（接到后台接收器），界面恢复后再接回预览。
     */
    fun recoveryDetach(): Boolean {
        val id = activeDisplayId
        if (id < 0) return false
        return runCatching { service?.setVirtualDisplaySurface(id, null) ?: false }.getOrDefault(false)
    }

    fun recoveryReattach(): Boolean {
        val id = activeDisplayId
        val surf = lastPreviewSurface
        if (id < 0 || surf == null || !surf.isValid) return false
        return runCatching { service?.setVirtualDisplaySurface(id, surf) ?: false }.getOrDefault(false)
    }

    fun launch(packageName: String, displayId: Int): Boolean =
        runCatching { service?.launchApp(packageName, displayId) ?: false }
            .onFailure { Log.e(TAG, "launch failed", it) }
            .getOrDefault(false)

    fun release(displayId: Int) {
        runCatching { service?.releaseVirtualDisplay(displayId) }
            .onFailure { Log.e(TAG, "release failed", it) }
    }

    fun tap(displayId: Int, x: Float, y: Float): Boolean =
        runCatching { service?.tap(displayId, x, y) ?: false }
            .onFailure { Log.e(TAG, "tap failed", it) }
            .getOrDefault(false)

    fun longPress(displayId: Int, x: Float, y: Float, durationMs: Int): Boolean =
        runCatching { service?.longPress(displayId, x, y, durationMs) ?: false }
            .onFailure { Log.e(TAG, "longPress failed", it) }
            .getOrDefault(false)

    fun swipe(
        displayId: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Int
    ): Boolean =
        runCatching {
            service?.swipe(displayId, x1, y1, x2, y2, durationMs) ?: false
        }.onFailure { Log.e(TAG, "swipe failed", it) }
            .getOrDefault(false)

    fun captureFrame(displayId: Int, maxWidth: Int): ByteArray? =
        runCatching { service?.captureFrame(displayId, maxWidth) }
            .onFailure { Log.e(TAG, "captureFrame failed", it) }
            .getOrNull()

    fun releaseAll() {
        runCatching { service?.releaseAllVirtualDisplays() }
            .onFailure { Log.e(TAG, "releaseAll failed", it) }
    }

    /** 后台服务是否还认这块虚拟屏：true=还在，false=已经没了，null=后台没连上、不确定（不能据此判定“没了”）。 */
    fun displayExists(displayId: Int): Boolean? {
        val s = service ?: return null
        return runCatching { s.getDisplaySize(displayId) != null }.getOrNull()
    }

    fun displaySize(displayId: Int): IntArray? =
        runCatching { service?.getDisplaySize(displayId) }
            .onFailure { Log.e(TAG, "displaySize failed", it) }
            .getOrNull()

    /** 通过 MotionEvent 直接注入的快速点击（不走 `input` 子进程）；按下→抬起之间 holdMs 由调用方控制。 */
    fun touchEvent(displayId: Int, action: Int, downTime: Long, x: Float, y: Float): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
            id = 0
            toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
        })
        val px = x
        val py = y
        val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
            this.x = px; this.y = py; pressure = 1f; size = 1f
        })
        val ev = android.view.MotionEvent.obtain(
            downTime, now, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        return try {
            injectMotionEvent(ev, displayId)
        } finally {
            ev.recycle()
        }
    }

    /**
     * 多指注入（一个手指按着摇杆、另一个手指点跳跃键）。ids/xs/ys 是此刻按着的所有手指；
     * action 为 DOWN / MOVE / UP（单指），或 ACTION_POINTER_DOWN / ACTION_POINTER_UP（actionIndex = 变化的那根手指在数组里的下标）。
     * 只在应用侧构造 MotionEvent，后台服务原样注入，所以不用动 AIDL。
     */
    fun touchMulti(
        displayId: Int, action: Int, downTime: Long,
        ids: IntArray, xs: FloatArray, ys: FloatArray, actionIndex: Int = 0
    ): Boolean {
        val n = ids.size
        val now = android.os.SystemClock.uptimeMillis()
        val props = Array(n) { i ->
            android.view.MotionEvent.PointerProperties().apply {
                id = ids[i]
                toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(n) { i ->
            android.view.MotionEvent.PointerCoords().apply { x = xs[i]; y = ys[i]; pressure = 1f; size = 1f }
        }
        val act = if (action == android.view.MotionEvent.ACTION_POINTER_DOWN || action == android.view.MotionEvent.ACTION_POINTER_UP)
            action or (actionIndex shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT) else action
        val ev = android.view.MotionEvent.obtain(
            downTime, now, act, n, props, coords, 0, 0, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        return try {
            injectMotionEvent(ev, displayId)
        } finally {
            ev.recycle()
        }
    }

    fun injectMotionEvent(event: android.view.MotionEvent, displayId: Int): Boolean =
        runCatching {
            service?.injectMotionEvent(event, displayId) ?: false
        }.onFailure { Log.e(TAG, "injectMotionEvent failed", it) }
            .getOrDefault(false)

    // 界面线程的触摸事件不能在主线程上同步等后台服务（每个 MOVE 都是一次跨进程调用，服务一忙界面就卡）。
    // 这里用单线程队列按顺序注入：事件先复制一份，队列积压太多时丢弃多余的 MOVE（DOWN/UP/CANCEL 一律保留）。
    private val touchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "vc-touch-inject").apply { isDaemon = true }
    }
    private val touchPending = java.util.concurrent.atomic.AtomicInteger(0)

    /** 拷贝 [event] 后异步注入，调用方可以立刻回收自己的 event。失败(且不是 MOVE)时回调 [onFail]（在注入线程里）。 */
    fun injectMotionEventAsync(event: android.view.MotionEvent, displayId: Int, onFail: (() -> Unit)? = null) {
        val isMove = event.actionMasked == android.view.MotionEvent.ACTION_MOVE
        if (isMove && touchPending.get() > 6) return
        val copy = android.view.MotionEvent.obtain(event)
        touchPending.incrementAndGet()
        touchExecutor.execute {
            try {
                val ok = injectMotionEvent(copy, displayId)
                if (!ok && !isMove) onFail?.invoke()
            } finally {
                touchPending.decrementAndGet()
                copy.recycle()
            }
        }
    }
}
