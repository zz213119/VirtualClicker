package com.zz213119.virtualclicker.service

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.os.Build
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.Method

/**
 * Shizuku UserService target. Runs in its own process with shell UID
 * (or root UID once the Root backend lands), NOT the app's own UID —
 * that's what makes createVirtualDisplay / `am start --display` legal
 * without a rooted device.
 *
 * Requirements for Shizuku hosts:
 *  - public no-arg constructor (Shizuku instantiates via reflection)
 *  - must not touch the calling Activity's Context directly
 */
class VirtualDisplayUserService : IVirtualDisplayService.Stub() {

    // Binder callbacks may arrive concurrently. Use thread-safe maps so a
    // release racing with an input call cannot corrupt the service state.
    private val displays = ConcurrentHashMap<Int, VirtualDisplay>()
    private val sinks = ConcurrentHashMap<Int, ImageReader>()

    /** One target-app task belongs to one VirtualDisplay session. */
    private data class DisplaySession(
        val packageName: String,
        val taskId: Int
    )

    private val sessions = ConcurrentHashMap<Int, DisplaySession>()
    private val inputEngine = InputEngine()

    // Last non-null preview Surface attached per display, so captureFrame can
    // swap to the ImageReader sink and then restore the preview.
    private val attachedSurfaces = ConcurrentHashMap<Int, android.view.Surface>()
    private val launchedPackages = ConcurrentHashMap<Int, String>()
    private val launchedActivities = ConcurrentHashMap<Int, String>()
    private val backgroundSince = ConcurrentHashMap<Int, Long>()
    private val captureLock = Any()
    private val captureThread by lazy { HandlerThread("vc_capture").apply { start() } }

    private val displayManager: DisplayManager by lazy {
        createShellContext().getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    override fun createVirtualDisplay(name: String, width: Int, height: Int, dpi: Int): Int {
        // "盲" 版本：用一个自己持有、外部拿不到的 ImageReader 当渲染目标，
        // 画面直接被丢弃，只用于测试输入注入链路。
        val sink = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val displayId = createDisplayInternal(name, width, height, dpi, sink.surface)
        if (displayId >= 0) {
            sinks[displayId] = sink
        } else {
            sink.close()
        }
        return displayId
    }

    override fun createVirtualDisplayWithSurface(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: android.view.Surface
    ): Int {
        // 预览版本：直接把调用方（App 进程里的 SurfaceView）的 Surface 作为
        // 虚拟屏的渲染目标，画面就是实时预览，不需要跨进程搬运帧数据。
        return createDisplayInternal(name, width, height, dpi, surface)
    }

    override fun setVirtualDisplaySurface(
        displayId: Int,
        surface: android.view.Surface?
    ): Boolean {
        val vd = displays[displayId]
        if (vd == null) {
            Log.w(TAG, "setVirtualDisplaySurface rejected: displayId=${displayId} is not managed")
            appendLog(
                "SET SURFACE REJECTED",
                "displayId=${displayId}\nreason=display_not_managed"
            )
            return false
        }

        if (surface != null && !surface.isValid) {
            Log.w(TAG, "setVirtualDisplaySurface rejected: invalid surface displayId=${displayId}")
            appendLog(
                "SET SURFACE REJECTED",
                "displayId=${displayId}\nreason=invalid_surface"
            )
            return false
        }

        return runCatching {
            // When MainActivity is sent to the background, its SurfaceView may be
            // destroyed. Do not leave the VirtualDisplay with no output surface.
            // Keep the internal ImageReader sink attached so the target Activity
            // and display session remain alive. The preview Surface is attached
            // again automatically when the UI comes back.
            val targetSurface = surface ?: sinks[displayId]?.surface
            val action = when {
                surface != null -> "attach_preview"
                targetSurface != null -> "attach_background_sink"
                else -> "detach"
            }
            vd.setSurface(targetSurface)
            if (surface != null) attachedSurfaces[displayId] = surface
            else attachedSurfaces.remove(displayId)
            appendLog(
                "SET SURFACE",
                "displayId=" + displayId + "\naction=" + action
            )
            // 记录"进入后台"的时刻；久别回来（>20s）时自动做一次黑屏体检
            lastActivity = System.currentTimeMillis()
            if (surface == null) {
                backgroundSince.putIfAbsent(displayId, System.currentTimeMillis())
            } else {
                if (displays.isNotEmpty()) ensureKeepAlive()
                val since = backgroundSince.remove(displayId)
                if (since != null && System.currentTimeMillis() - since > 20_000) {
                    startResumeCheck(displayId, System.currentTimeMillis() - since)
                }
            }
            true
        }.onFailure {
            Log.e(TAG, "setVirtualDisplaySurface failed for displayId=" + displayId, it)
            appendLog(
                "SET SURFACE FAILED",
                "displayId=" + displayId + "\n" + it.stackTraceToString()
            )
        }.getOrDefault(false)
    }

    private fun createDisplayInternal(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: android.view.Surface
    ): Int {
        return try {
            val supportsTouch = 1 shl 6
            val destroyContentOnRemoval = 1 shl 8
            val trusted = 1 shl 10
            val ownDisplayGroup = 1 shl 11
            val alwaysUnlocked = 1 shl 12
            val touchFeedbackDisabled = 1 shl 13
            val ownFocus = 1 shl 14
            val deviceDisplayGroup = 1 shl 15
            val stealTopFocusDisabled = 1 shl 16

            var flags =
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    supportsTouch or
                    destroyContentOnRemoval or
                    trusted or
                    ownDisplayGroup or
                    alwaysUnlocked or
                    touchFeedbackDisabled

            if (Build.VERSION.SDK_INT >= 34) {
                flags = flags or ownFocus or deviceDisplayGroup or stealTopFocusDisabled
            }

            Log.i(TAG, "creating display with flags=0x" + flags.toString(16))
            appendLog(
                "CREATE DISPLAY",
                "uid=${Process.myUid()}\n" +
                    "pid=${Process.myPid()}\n" +
                    "package=${createShellContext().packageName}\n" +
                    "name=$name\nsize=${width}x${height}\ndpi=$dpi\n" +
                    "flags=0x${flags.toString(16)}"
            )

            if (!surface.isValid) {
                throw IllegalArgumentException("surface is invalid before createVirtualDisplay")
            }

            // 微信的支付 / 零钱 / 密码等页面会给窗口加 FLAG_SECURE（禁止截屏）。虚拟屏如果不是“安全显示”，
            // 系统会把这类窗口渲染成纯黑，表现就是“点一下就黑屏一下”（12-02 反馈；日志里内置屏幕有 FLAG_SECURE，
            // 而 vc_display_1 没有）。所以先带上 VIRTUAL_DISPLAY_FLAG_SECURE(1<<2) 创建；
            // 没有 CAPTURE_SECURE_VIDEO_OUTPUT 权限被拒绝时，自动退回不带它的原来方式。
            val secureFlag = 1 shl 2
            var secureOk = true
            val vd = try {
                displayManager.createVirtualDisplay(name, width, height, dpi, surface, flags or secureFlag)
            } catch (e: Throwable) {
                secureOk = false
                appendLog("CREATE DISPLAY SECURE DENIED", "${e.javaClass.simpleName}: ${e.message?.take(160)}")
                displayManager.createVirtualDisplay(name, width, height, dpi, surface, flags)
            }
            appendLog("CREATE DISPLAY SECURE", "secure=$secureOk")

            val displayId = vd.display.displayId
            displays[displayId] = vd
            lastActivity = System.currentTimeMillis()
            ensureWatchdog()
            if (keepAliveWanted()) ensureKeepAlive()
            Log.i(TAG, "created virtual display id=$displayId ${width}x$height@$dpi")
            appendLog(
                "CREATE DISPLAY SUCCESS",
                "displayId=${displayId}\n" +
                    "actual=${vd.display.width}x${vd.display.height}\n" +
                    "rotation=${vd.display.rotation}"
            )
            runCatching { applyForceLight() }
            displayId
        } catch (e: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", e)
            appendLog("CREATE DISPLAY FAILED", e.stackTraceToString())
            -1
        }
    }

    // ---- 静音虚拟屏里的应用 ----
    // Android 没法按“屏幕”静音，只能按应用静音：把应用的 AppOps PLAY_AUDIO 设为 ignore（应用照常运行，只是被静音），
    // 虚拟屏关闭 / 应用被停止 / 后台服务退出时恢复为 allow。已静音的包名写到文件里，后台进程异常退出后下次启动会补恢复。
    @Volatile private var muteVirtualApps = false
    private val mutedPkgs = ConcurrentHashMap.newKeySet<String>()
    private val muteFile = File("/data/local/tmp/vc_muted_pkgs")
    private val nightFile = File("/data/local/tmp/vc_night_restore")
    @Volatile private var forceLightMode = false
    private val nightLock = Any()
    private var nightChangedFrom: String? = null

    /** 读系统深色模式设置：yes / no / auto / custom_schedule / custom_bedtime；读不到返回 null。 */
    private fun readNightMode(): String? {
        val out = shellText("cmd", "uimode", "night").trim().lowercase()
        val m = Regex("(yes|no|auto|custom_schedule|custom_bedtime)").find(out.substringAfter(":", out))
        return m?.value
    }

    private fun applyForceLight() {
        if (!forceLightMode) return
        synchronized(nightLock) {
            if (nightChangedFrom != null) return
            val cur = readNightMode()
            if (cur == null || cur == "no") {
                appendLog("FORCE LIGHT", "skip cur=$cur")
                return
            }
            nightChangedFrom = cur
            runCatching { nightFile.writeText(cur) }
            val r = execTimeout(5000, "cmd", "uimode", "night", "no")
            appendLog("FORCE LIGHT", "night $cur -> no (exit=${r.first}) now=${readNightMode()}")
        }
    }

    private fun restoreNightMode() {
        synchronized(nightLock) {
            val from = nightChangedFrom ?: runCatching { nightFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (from == null) return
            val r = execTimeout(5000, "cmd", "uimode", "night", from)
            appendLog("FORCE LIGHT", "restore night -> $from (exit=${r.first}) now=${readNightMode()}")
            nightChangedFrom = null
            runCatching { nightFile.delete() }
        }
    }

    override fun setForceLightMode(enabled: Boolean) {
        forceLightMode = enabled
        appendLog("FORCE LIGHT SETTING", "enabled=$enabled displays=${displays.size}")
        if (enabled) { if (displays.isNotEmpty()) applyForceLight() } else restoreNightMode()
    }

    private val muteLock = Any()
    private val leftoverDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 上一个后台进程异常退出时没来得及恢复的静音：本进程里只补恢复一次，而且在第一次静音之前做，避免把刚静音的应用又恢复了。 */
    private fun ensureLeftoverRestored() {
        if (!leftoverDone.compareAndSet(false, true)) return
        synchronized(muteLock) { restoreLeftoverMutes() }
    }

    init {
        Thread {
            runCatching {
                Thread.sleep(1500)
                ensureLeftoverRestored()
                if (displays.isEmpty()) restoreNightMode()   // 上次异常退出时没来得及恢复深色模式
            }
        }.start()
    }

    private fun persistMuted() {
        runCatching { if (mutedPkgs.isEmpty()) muteFile.delete() else muteFile.writeText(mutedPkgs.joinToString("\n")) }
    }

    /** 读出该应用 PLAY_AUDIO 当前的模式文本，例如 "PLAY_AUDIO: ignore"；没有记录时是 "No operations." */
    private fun audioMode(pkg: String): String =
        shellText("cmd", "appops", "get", pkg, "PLAY_AUDIO").trim().replace("\n", " ").take(120)

    /**
     * 把 PLAY_AUDIO 恢复成“有声音”并检查结果。实测这台手机上设成 default 并不能恢复声音
     * （日志里静音前是 allow，恢复成 default 后用户反馈仍然没声音，之前靠手动改成 allow 才恢复），
     * 所以一律显式设成 allow，读回来不是 allow 就再设一次。返回最终状态文本，写进日志。
     */
    private fun resetAudioOp(pkg: String): String {
        var m = ""
        for (i in 1..3) {
            shellText("cmd", "appops", "set", pkg, "PLAY_AUDIO", "allow")
            m = audioMode(pkg)
            if (m.contains("allow", true)) break
            Thread.sleep(200)
        }
        return m
    }

    private fun muteApp(pkg: String) {
        if (!muteVirtualApps) return
        ensureLeftoverRestored()   // 必须先处理上次遗留，再静音（之前遗留恢复在静音之后 3 秒才跑，把刚静音的应用又恢复了）
        synchronized(muteLock) {
            val before = audioMode(pkg)
            val out = shellText("cmd", "appops", "set", pkg, "PLAY_AUDIO", "ignore").trim()
            mutedPkgs.add(pkg)
            persistMuted()
            appendLog("MUTE APP", "pkg=$pkg before=[$before] output=$out now=[${audioMode(pkg)}]")
        }
    }

    private fun restoreApp(pkg: String) {
        synchronized(muteLock) {
            if (!mutedPkgs.remove(pkg)) return
            val mode = resetAudioOp(pkg)
            persistMuted()
            appendLog("UNMUTE APP", "pkg=$pkg mode=[$mode]")
        }
    }

    private fun restoreAllMuted() {
        mutedPkgs.toList().forEach { restoreApp(it) }
    }

    private fun restoreLeftoverMutes() {
        val leftover = runCatching { muteFile.readText() }.getOrDefault("")
            .lines().map { it.trim() }.filter { it.isNotEmpty() && it !in mutedPkgs }   // 本进程正在静音的不动
        if (leftover.isEmpty()) return
        val modes = leftover.map { "$it=[${resetAudioOp(it)}]" }
        persistMuted()
        appendLog("UNMUTE LEFTOVER", modes.joinToString(" "))
    }

    override fun setMuteVirtualApps(enabled: Boolean) {
        muteVirtualApps = enabled
        appendLog("MUTE SETTING", "enabled=$enabled")
        if (enabled) launchedPackages.values.toList().forEach { muteApp(it) }
        else {
            // 关掉开关 = 一键恢复：本进程静音的 + 上次遗留的，全部恢复成 allow
            ensureLeftoverRestored()
            restoreAllMuted()
        }
    }

    // ---- 输入文字 / 按键 ----
    /**
     * 运行子进程并读取输出，带超时：超时就强制结束并记日志。
     * 之前是 readText()+waitFor() 没有超时，子进程一旦卡住(`input`/`dumpsys` 在手机很忙时会发生)，
     * 这个 binder 线程就永远占着；占满后服务不再响应，而界面线程还在同步等它，应用就整个卡死。
     */
    private fun execTimeout(timeoutMs: Long, vararg cmd: String): Pair<Int, String> {
        val pr = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val sb = StringBuilder()
        val reader = Thread {
            runCatching { pr.inputStream.bufferedReader().use { r -> val buf = CharArray(8192); while (true) { val n = r.read(buf); if (n < 0) break; synchronized(sb) { sb.append(buf, 0, n) } } } }
        }.apply { isDaemon = true; start() }
        val finished = pr.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            pr.destroyForcibly()
            appendLog("PROC TIMEOUT", "cmd=${cmd.joinToString(" ").take(100)} after ${timeoutMs}ms")
        }
        reader.join(1000)
        val out = synchronized(sb) { sb.toString() }
        return (if (finished) pr.exitValue() else -999) to out
    }

    private fun runInput(vararg cmd: String): Boolean = runCatching {
        val (code, out) = execTimeout(8000, *cmd)
        val bad = code != 0 || out.contains("Exception", ignoreCase = true) || out.contains("Unknown command", ignoreCase = true) || out.contains("Error:", ignoreCase = true)
        if (bad) appendLog("INPUT FAILED", "cmd=${cmd.joinToString(" ").take(120)} exit=$code out=${out.trim().take(200)}")
        !bad
    }.getOrDefault(false)

    override fun inputText(displayId: Int, text: String): Boolean {
        if (text.isEmpty()) return false
        // input text：空格要写成 %s；只支持 ASCII 可打印字符。分块发送，避免参数过长。
        val safe = text.filter { it.code in 32..126 }
        var ok = true
        safe.chunked(80).forEach { part ->
            ok = runInput("input", "-d", displayId.toString(), "text", part.replace("%", "%%").replace(" ", "%s")) && ok
        }
        appendLog("INPUT TEXT", "displayId=$displayId chars=${safe.length} ok=$ok")
        return ok
    }

    /**
     * 不经过剪贴板输入文字：本进程(Shizuku=shell / Root)临时建立一个 UiAutomation 连接（和 uiautomator 同一套接口，
     * 不会在系统里注册无障碍服务，用完立刻断开），在指定虚拟屏上找到获得输入焦点的输入框，用 ACTION_SET_TEXT 写入。
     * 在光标处插入（光标位置读不到就追加到末尾）。任何一步失败都返回 false，由调用方退回剪贴板粘贴。
     */
    override fun setTextByUiAutomation(displayId: Int, text: String): Boolean {
        if (text.isEmpty()) return false
        var ua: android.app.UiAutomation? = null
        var ht: HandlerThread? = null
        var detail = ""
        var ok = false
        try {
            ht = HandlerThread("vc-uia").also { it.start() }
            val conn = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
            val iface = Class.forName("android.app.IUiAutomationConnection")
            val ctor = android.app.UiAutomation::class.java.getDeclaredConstructor(android.os.Looper::class.java, iface)
            ctor.isAccessible = true
            ua = ctor.newInstance(ht.looper, conn) as android.app.UiAutomation
            // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1：不要因为这次连接把用户正在用的其它无障碍服务关掉
            val connectFlags = runCatching {
                val m = android.app.UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType)
                m.isAccessible = true; m.invoke(ua, 1)
            }
            if (connectFlags.isFailure) {
                val m = android.app.UiAutomation::class.java.getDeclaredMethod("connect")
                m.isAccessible = true; m.invoke(ua)
            }
            val info = ua.serviceInfo
            info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            ua.serviceInfo = info
            Thread.sleep(250)

            val wins = ua.windowsOnAllDisplays?.get(displayId).orEmpty()
            detail = "windows=${wins.size}"
            var target: android.view.accessibility.AccessibilityNodeInfo? = null
            fun dfs(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int): android.view.accessibility.AccessibilityNodeInfo? {
                if (n == null || depth > 40) return null
                if (n.isEditable && n.isFocused) return n
                for (i in 0 until n.childCount) dfs(n.getChild(i), depth + 1)?.let { return it }
                return null
            }
            for (w in wins) {
                val root = w.root ?: continue
                target = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: dfs(root, 0)
                if (target != null) break
            }
            if (target == null) {
                detail += " noFocusedEditable"
            } else {
                val cur = if (target.isShowingHintText) "" else (target.text?.toString() ?: "")
                var st = target.textSelectionStart
                var en = target.textSelectionEnd
                if (st < 0 || en < 0 || st > cur.length || en > cur.length) { st = cur.length; en = cur.length }
                if (st > en) { val t = st; st = en; en = t }
                val newText = cur.substring(0, st) + text + cur.substring(en)
                val args = android.os.Bundle().apply {
                    putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
                }
                ok = target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                detail += " class=${target.className} oldLen=${cur.length} newLen=${newText.length}"
                if (ok) {
                    val sel = android.os.Bundle().apply {
                        val pos = st + text.length
                        putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
                        putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
                    }
                    runCatching { target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, sel) }
                }
            }
        } catch (t: Throwable) {
            val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            detail += " error=${c.javaClass.simpleName}: ${c.message}".take(200)
        } finally {
            runCatching {
                val m = android.app.UiAutomation::class.java.getDeclaredMethod("disconnect")
                m.isAccessible = true; m.invoke(ua)
            }
            ht?.quitSafely()
        }
        appendLog("UI TEXT", "displayId=$displayId chars=${text.length} ok=$ok $detail")
        return ok
    }

    override fun pressKey(displayId: Int, keyCode: Int): Boolean {
        val ok = runInput("input", "-d", displayId.toString(), "keyevent", keyCode.toString())
        appendLog("PRESS KEY", "displayId=$displayId key=$keyCode ok=$ok")
        return ok
    }

    override fun pressCombo(displayId: Int, keyCodes: IntArray): Boolean {
        if (keyCodes.isEmpty()) return false
        val cmd = mutableListOf("input", "-d", displayId.toString(), "keycombination")
        keyCodes.forEach { cmd.add(it.toString()) }
        val ok = runInput(*cmd.toTypedArray())
        appendLog("PRESS COMBO", "displayId=$displayId keys=${keyCodes.joinToString("+")} ok=$ok")
        return ok
    }

    override fun launchApp(packageName: String, displayId: Int): Boolean {
        val activity = resolveLaunchActivity(packageName)
        if (activity == null) {
            Log.e(TAG, "no resolvable launcher activity for $packageName")
            return false
        }
        return launchAppExplicit(packageName, activity, displayId)
    }

    override fun launchAppExplicit(packageName: String, activityName: String, displayId: Int): Boolean =
        launchOnce(packageName, activityName, displayId, allowRetry = true)

    private fun waitProcessGone(pkg: String, timeoutMs: Long) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val out = runCatching {
                val p = ProcessBuilder("pidof", pkg).redirectErrorStream(true).start()
                val t = p.inputStream.bufferedReader().readText().trim()
                p.waitFor()
                t
            }.getOrDefault("")
            if (out.isEmpty()) return
            Thread.sleep(150)
        }
        appendLog("FORCE-STOP WAIT", "pkg=$pkg still alive after ${timeoutMs}ms")
    }

    private fun meanLuma(displayId: Int): Float? {
        val bytes = captureFrame(displayId, 160) ?: return null
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        var sum = 0L
        for (c in px) {
            sum += (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }
        return sum.toFloat() / px.size
    }

    private fun dumpActivityDiag(pkg: String, displayId: Int) {
        val out = runCatching {
            val p = ProcessBuilder("dumpsys", "activity", "activities").redirectErrorStream(true).start()
            val t = p.inputStream.bufferedReader().readText()
            p.waitFor()
            t
        }.getOrDefault("")
        val lines = out.lineSequence()
            .filter {
                it.contains(pkg) || it.contains("Display #") ||
                    it.contains("ResumedActivity") || it.contains("displayId=$displayId")
            }
            .take(60)
            .joinToString("\n") { it.trim().take(220) }
        appendLog("LAUNCH DIAG", "displayId=$displayId pkg=$pkg\n$lines")

        dumpDisplayState(displayId)
    }

    @Volatile
    private var lastStateDumpAt = 0L

    /** 显示器/电源/窗口层面的状态：判断虚拟屏是否被系统当成"熄屏/休眠"。 */
    private fun dumpDisplayState(displayId: Int) {
        fun dump(vararg cmd: String): String = runCatching {
            val pr = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val t = pr.inputStream.bufferedReader().readText()
            pr.waitFor()
            t
        }.getOrDefault("")
        fun pick(text: String, max: Int, pred: (String) -> Boolean) =
            text.lineSequence().filter(pred).take(max).joinToString("\n") { it.trim().take(260) }

        val disp = pick(dump("dumpsys", "display"), 12) {
            it.contains("vc_display_1") || it.contains("mDisplayId=$displayId") ||
                it.contains("mGroupId") || it.contains("DisplayGroup", ignoreCase = true)
        }
        val power = pick(dump("dumpsys", "power"), 20) {
            it.contains("Display Group", ignoreCase = true) || it.contains("wakefulness", ignoreCase = true)
        }
        val win = pick(dump("dumpsys", "window", "displays"), 20) {
            it.contains("Display: mDisplayId=$displayId") || it.contains("sleeping", ignoreCase = true) ||
                it.contains("mAwake", ignoreCase = true) || it.contains("mDisplayReady")
        }
        appendLog("LAUNCH DIAG STATE", "displayId=$displayId\n[display]\n$disp\n[power]\n$power\n[window]\n$win")
    }

    private val displayWakeLocks = ConcurrentHashMap<Int, android.os.PowerManager.WakeLock>()

    @Volatile private var busy = false
    @Volatile private var lastHeartbeat = 0L
    @Volatile private var lastActivity = System.currentTimeMillis()
    @Volatile private var idleCloseMs = 10 * 60_000L
    @Volatile private var watchdogRunning = false
    private var screenOffSince = 0L

    private fun previewAttached() = attachedSurfaces.values.any { it.isValid }
    private fun keepAliveWanted() = busy || previewAttached()

    override fun setBusy(busy: Boolean) {
        this.busy = busy
        lastActivity = System.currentTimeMillis()
        if (busy) {
            lastHeartbeat = lastActivity
            displays.keys.forEach { keepDisplayAwake(it) }
            if (displays.isNotEmpty()) ensureKeepAlive()
            ensureWatchdog()
        } else {
            displayWakeLocks.keys.toList().forEach { releaseDisplayWakeLock(it) }
            if (screenOffActive) runCatching { setScreenOffMode(false) }
        }
        appendLog("BUSY", "busy=$busy")
    }

    override fun heartbeat() {
        lastHeartbeat = System.currentTimeMillis()
    }

    override fun setIdleCloseMinutes(minutes: Int) {
        idleCloseMs = if (minutes <= 0) 0L else minutes * 60_000L
        appendLog("OPTION", "idleCloseMinutes=$minutes")
    }

    /** 守护线程：任务心跳丢失就收尾；空闲超时就自动关掉虚拟屏，避免整晚空转耗电。 */
    private fun ensureWatchdog() {
        if (watchdogRunning) return
        watchdogRunning = true
        Thread {
            appendLog("WATCHDOG", "started")
            while (displays.isNotEmpty() || busy) {
                try { Thread.sleep(20_000) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                if (busy && now - lastHeartbeat > 120_000) {
                    appendLog("WATCHDOG", "heartbeat lost -> busy=false")
                    setBusy(false)
                }
                if (screenOffActive) {
                    if (screenOffSince == 0L) screenOffSince = now
                    if (!busy && now - screenOffSince > 30 * 60_000L) {
                        appendLog("WATCHDOG", "screen-off mode without task for 30 min -> restore panel")
                        runCatching { setScreenOffMode(false) }
                    }
                } else screenOffSince = 0L
                if (!busy && idleCloseMs > 0 && displays.isNotEmpty() && !previewAttached() &&
                    now - lastActivity > idleCloseMs
                ) {
                    appendLog("IDLE AUTO CLOSE", "no task and no preview for ${(now - lastActivity) / 60000} min -> releasing all displays")
                    releaseAllVirtualDisplays()
                }
            }
            watchdogRunning = false
            appendLog("WATCHDOG", "stopped")
        }.apply { name = "vc-watchdog"; isDaemon = true }.start()
    }

    @Volatile
    private var keepAliveRunning = false

    /** 每 4 秒对所有虚拟屏的显示组"戳"一次用户活动，防止它们因超时睡着（同 MAA-Meow）。 */
    private fun ensureKeepAlive() {
        if (keepAliveRunning) return
        keepAliveRunning = true
        Thread {
            appendLog("USER ACTIVITY KEEPALIVE", "started")
            var firstOk = false
            var failLogged = 0
            var tick = 0
            val gids = HashMap<Int, Int>()
            while (displays.isNotEmpty() && keepAliveWanted()) {
                try { Thread.sleep(4000) } catch (_: InterruptedException) { break }
                tick++
                for (id in displays.keys.toList()) {
                    // 每约 60 秒记录一次这块屏所在显示组的电源状态（0=睡 1=醒 3=打盹），方便对照息屏时间线
                    if (tick % 15 == 0) {
                        val gid = gids.getOrPut(id) { groupIdOf(id) }
                        appendLog("GROUP WAKEFULNESS", "displayId=$id group=$gid wakefulness=${groupWakefulness(gid)}")
                    }
                    val ok = PowerHelper.pokeUserActivity(id)
                    if (ok && !firstOk) { firstOk = true; appendLog("USER ACTIVITY KEEPALIVE", "first poke ok displayId=$id") }
                    if (!ok && failLogged < 3) { failLogged++; appendLog("USER ACTIVITY KEEPALIVE", "poke FAILED displayId=$id") }
                }
            }
            keepAliveRunning = false
            appendLog("USER ACTIVITY KEEPALIVE", "stopped")
        }.apply { name = "vc-user-activity"; isDaemon = true }.start()
    }

    private fun logsDir() = File("/storage/emulated/0/Android/data/", "$APP_PACKAGE/files/logs")
    private fun shotsDir() = File("/storage/emulated/0/Android/data/", "$APP_PACKAGE/files/shots")

    override fun appendLogLine(section: String, body: String) = appendLog(section, body)

    override fun listLogs(): Array<String> =
        logsDir().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".log") }
            ?.map { it.name }?.sorted()?.toTypedArray()
            ?: emptyArray()

    override fun readLog(name: String, offset: Long, maxLen: Int): ByteArray {
        if (!Regex("virtualclicker-\\d{4}-\\d{2}-\\d{2}\\.log").matches(name)) return ByteArray(0)
        val f = File(logsDir(), name)
        if (!f.isFile) return ByteArray(0)
        return runCatching {
            java.io.RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                if (offset >= len) return@use ByteArray(0)
                raf.seek(offset)
                val n = minOf(maxLen.toLong(), len - offset, 512 * 1024L).toInt()
                ByteArray(n).also { raf.readFully(it) }
            }
        }.getOrDefault(ByteArray(0))
    }

    override fun clearLogs(): Int {
        var n = 0
        for (d in listOf(logsDir(), shotsDir())) {
            d.listFiles()?.forEach { if (it.isFile && it.delete()) n++ }
        }
        return n
    }

    @Volatile private var lastGameDiagAt = 0L

    /**
     * 诊断息屏 / 息屏显示后游戏卡死：事件发生后 1 / 6 / 12 秒各记一次——
     * 虚拟屏上游戏 Activity 的状态(RESUMED/PAUSED/STOPPED)、游戏进程的状态(有没有被冻结、进程优先级)，
     * 以及这段时间里系统对这个包的暂停/停止/冻结事件。15 秒内只记一次。
     */
    override fun logGameDiag(displayId: Int, tag: String) {
        val now = System.currentTimeMillis()
        if (now - lastGameDiagAt < 15_000) return
        lastGameDiagAt = now
        val since = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(now))
        Thread {
            runCatching {
                var waited = 0L
                for (d in longArrayOf(1000, 5000, 6000)) {
                    Thread.sleep(d)
                    waited += d
                    val acts = shellText("dumpsys", "activity", "activities").lines()
                    val start = acts.indexOfFirst { it.trim().startsWith("Display #$displayId ") }
                    val block = if (start >= 0) acts.drop(start + 1).takeWhile { !it.trim().startsWith("Display #") } else emptyList()
                    val actLines = block.filter {
                        it.contains("ActivityRecord{") || it.contains("ResumedActivity") || it.contains("state=")
                    }.take(12).map { it.trim().take(220) }
                    val pkg = Regex("A=\\d+:([\\w.]+)").find(block.joinToString("\n"))?.groupValues?.get(1)
                    var procLines = emptyList<String>()
                    var evLines = emptyList<String>()
                    if (pkg != null) {
                        val pl = shellText("dumpsys", "activity", "processes").lines()
                        val idx = pl.indexOfFirst { it.contains("ProcessRecord{") && it.contains(pkg) }
                        if (idx >= 0) {
                            procLines = pl.drop(idx).take(40).filter {
                                Regex("(?i)frozen|procState|curAdj|setAdj|cached|state=|pid=").containsMatchIn(it)
                            }.take(10).map { it.trim().take(200) }
                        }
                        evLines = shellText("logcat", "-d", "-v", "threadtime", "-b", "events", "-T", since).lines().filter {
                            it.contains(pkg) && Regex("am_freeze|am_unfreeze|am_proc_died|am_kill|wm_pause|wm_stop|wm_resume|wm_destroy|am_on_paused|am_on_stop").containsMatchIn(it)
                        }.take(20).map { it.trim().take(200) }
                    }
                    appendLog(
                        "GAME DIAG",
                        "tag=$tag displayId=$displayId +${waited}ms pkg=$pkg\nactivities:\n${actLines.joinToString("\n")}\nprocess:\n${procLines.joinToString("\n")}\nevents:\n${evLines.joinToString("\n")}"
                    )
                }
            }
        }.start()
    }

    override fun pruneLogs(keepDays: Int): Int {
        val cutoff = System.currentTimeMillis() - keepDays.coerceAtLeast(1) * 24L * 3600_000L
        var n = 0
        for (d in listOf(logsDir(), shotsDir())) {
            d.listFiles()?.forEach { if (it.isFile && it.lastModified() < cutoff && it.delete()) n++ }
        }
        if (n > 0) appendLog("LOG PRUNE", "deleted=$n keepDays=$keepDays")
        return n
    }

    override fun saveShot(name: String, data: ByteArray): Boolean {
        if (!Regex("[A-Za-z0-9_.-]+\\.jpg").matches(name)) return false
        return runCatching {
            val d = shotsDir()
            if (!d.exists()) d.mkdirs()
            File(d, name).writeBytes(data)
            true
        }.getOrDefault(false)
    }

    override fun stopLaunchedApp(displayId: Int): Boolean {
        val pkg = launchedPackages.remove(displayId)
        if (pkg == null) {
            appendLog("STOP APP", "no launched package on displayId=$displayId")
            return false
        }
        restoreApp(pkg)
        val out = shellText("am", "force-stop", pkg).trim()
        appendLog("STOP APP", "displayId=$displayId pkg=$pkg output=$out")
        return true
    }

    @Volatile
    private var screenOffActive = false
    private var screenOffWakeLock: android.os.PowerManager.WakeLock? = null

    override fun setScreenOffMode(enabled: Boolean): Boolean {
        return try {
            if (enabled) {
                if (screenOffWakeLock?.isHeld != true) {
                    val pm = createShellContext().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    @Suppress("DEPRECATION")
                    val wl = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "vc:screenoff")
                    wl.setReferenceCounted(false)
                    wl.acquire(12 * 60 * 60 * 1000L)
                    screenOffWakeLock = wl
                }
                val ok = PowerHelper.setPanelPower(false)
                screenOffActive = ok
                appendLog("SCREEN OFF MODE", "enabled panelOff=$ok wakeLockHeld=${screenOffWakeLock?.isHeld}")
                ok
            } else {
                val ok = PowerHelper.setPanelPower(true)
                runCatching { screenOffWakeLock?.takeIf { it.isHeld }?.release() }
                screenOffWakeLock = null
                screenOffActive = false
                appendLog("SCREEN OFF MODE", "disabled panelOn=$ok")
                ok
            }
        } catch (t: Throwable) {
            appendLog("SCREEN OFF MODE FAILED", t.stackTraceToString().take(500))
            false
        }
    }

    @Volatile
    private var keepAwakeEnabled = true

    override fun setKeepDisplayAwake(enabled: Boolean) {
        keepAwakeEnabled = enabled
        appendLog("OPTION", "keepDisplayAwake=$enabled")
    }

    /** 尝试给这块虚拟屏所在的显示组加一个"亮屏"唤醒锁（隐藏接口 newWakeLock(level,tag,displayId)）。 */
    private fun keepDisplayAwake(displayId: Int) {
        if (!keepAwakeEnabled || !busy) return
        if (displayWakeLocks[displayId]?.isHeld == true) return
        runCatching {
            val pm = createShellContext().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val m = android.os.PowerManager::class.java.getMethod(
                "newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType
            )
            val wl = m.invoke(pm, android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "vc:display$displayId", displayId)
                as android.os.PowerManager.WakeLock
            wl.setReferenceCounted(false)
            wl.acquire()
            displayWakeLocks[displayId] = wl
            appendLog("DISPLAY WAKELOCK", "displayId=$displayId acquired held=${wl.isHeld}")
        }.onFailure { appendLog("DISPLAY WAKELOCK FAILED", "displayId=$displayId ${it.stackTraceToString().take(600)}") }
    }

    private fun releaseDisplayWakeLock(displayId: Int) {
        runCatching { displayWakeLocks.remove(displayId)?.let { if (it.isHeld) it.release() } }
    }

    override fun releaseAllVirtualDisplays() {
        val ids = displays.keys.toList()
        appendLog("RELEASE ALL", "ids=$ids")
        ids.forEach { runCatching { releaseVirtualDisplay(it) } }
    }

    private fun shellText(vararg cmd: String): String = runCatching {
        execTimeout(15000, *cmd).second
    }.getOrDefault("")

    /** 这块虚拟屏所在的电源显示组 id（从 dumpsys display 里解析），失败返回 1。 */
    private fun groupIdOf(displayId: Int): Int {
        val m = Regex("displayId $displayId, displayGroupId (\\d+)").find(shellText("dumpsys", "display"))
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 1
    }

    /** 显示组的电源状态：0=ASLEEP 1=AWAKE 2=DREAMING 3=DOZING，读不到返回 -1。 */
    private fun groupWakefulness(groupId: Int): Int {
        val text = shellText("dumpsys", "power")
        val lines = text.lineSequence().toList()
        val idx = lines.indexOfFirst { it.contains("powerGroupId: $groupId") }
        if (idx < 0) return -1
        for (i in idx + 1..minOf(idx + 4, lines.size - 1)) {
            val m = Regex("current wakefulness: (\\d+)").find(lines[i])
            if (m != null) return m.groupValues[1].toInt()
        }
        return -1
    }

    /**
     * 用带 ACQUIRE_CAUSES_WAKEUP 的"指定显示器"亮屏唤醒锁，把这块屏所在的显示组从休眠里叫醒。
     * 只在用户回到前台时调用（此时主屏本来就亮着）。
     */
    private fun wakeGroupViaWakeLock(displayId: Int) {
        runCatching {
            val pm = createShellContext().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val m = android.os.PowerManager::class.java.getMethod(
                "newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType
            )
            @Suppress("DEPRECATION")
            val level = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
            val wl = m.invoke(pm, level, "vc:wakegroup$displayId", displayId) as android.os.PowerManager.WakeLock
            wl.setReferenceCounted(false)
            wl.acquire(8_000)
            appendLog("WAKE GROUP", "displayId=$displayId acquired(with CAUSES_WAKEUP) held=${wl.isHeld}")
        }.onFailure { appendLog("WAKE GROUP FAILED", "displayId=$displayId ${it.stackTraceToString().take(500)}") }
    }

    /**
     * 从后台/息屏回来后：先把虚拟屏所在的显示组叫醒，再检查是不是黑了，并逐级尝试恢复，每一步都写日志：
     *  0) 带 CAUSES_WAKEUP 的唤醒锁 + 唤醒键，叫醒显示组
     *  1) 1.5s 后取帧算亮度（null=没出帧，≈0=全黑）并记录显示组状态
     *  2) 不正常 → 重新挂 Surface，再查
     *  3) 仍不正常 → 用 reorder-to-front 把游戏界面拉回前台（不强杀），再查
     */
    private fun startResumeCheck(displayId: Int, awayMs: Long) {
        Thread {
            runCatching {
                val pkg = launchedPackages[displayId] ?: return@runCatching
                val act = launchedActivities[displayId] ?: ""
                val gid = groupIdOf(displayId)
                val before = groupWakefulness(gid)
                wakeGroupViaWakeLock(displayId)
                wakeDisplay(displayId)
                Thread.sleep(1500)
                if (!displays.containsKey(displayId)) return@runCatching
                var luma = meanLuma(displayId)
                appendLog(
                    "RESUME CHECK",
                    "displayId=$displayId awayMs=$awayMs group=$gid wakefulness before=$before after=${groupWakefulness(gid)} step=1 luma=$luma"
                )
                if (luma != null && luma >= 3f) return@runCatching

                dumpActivityDiag(pkg, displayId)
                runCatching {
                    val v = displays[displayId]
                    val sink = sinks[displayId]?.surface
                    val preview = attachedSurfaces[displayId]
                    // 不再先 setSurface(null)：那会让虚拟屏短暂 OFF，游戏被 pause/resume。直接换成目标 Surface 即可触发重绘。
                    v?.setSurface(preview ?: sink)
                }
                Thread.sleep(2500)
                if (!displays.containsKey(displayId)) return@runCatching
                luma = meanLuma(displayId)
                appendLog("RESUME CHECK", "displayId=$displayId step=2(reattach) wakefulness=${groupWakefulness(gid)} luma=$luma")
                if (luma != null && luma >= 3f) return@runCatching

                if (act.isNotEmpty()) {
                    val comp = if (act.contains("/")) act else "$pkg/$act"
                    val out = shellText("am", "start", "--display", displayId.toString(),
                        "--activity-reorder-to-front", "-n", comp).trim().take(300)
                    appendLog("RESUME REORDER", "component=$comp output=$out")
                    Thread.sleep(3000)
                    luma = meanLuma(displayId)
                    appendLog("RESUME CHECK", "displayId=$displayId step=3(reorder) wakefulness=${groupWakefulness(gid)} luma=$luma")
                }
                dumpDisplayState(displayId)
            }.onFailure { appendLog("RESUME CHECK FAILED", it.stackTraceToString().take(500)) }
        }.start()
    }

    private fun wakeDisplay(displayId: Int) {
        runCatching {
            val pr = ProcessBuilder("input", "-d", displayId.toString(), "keyevent", "KEYCODE_WAKEUP")
                .redirectErrorStream(true).start()
            val out = pr.inputStream.bufferedReader().readText().trim()
            val exit = pr.waitFor()
            appendLog("WAKE KEY", "displayId=$displayId exit=$exit output=$out")
        }
    }

    /** 启动后 5s/10s 各取一帧算平均亮度：判断是"真黑屏"还是预览问题；10s 仍全黑则强杀重开一次。 */
    private fun startLaunchWatch(pkg: String, activityName: String, displayId: Int, allowRetry: Boolean) {
        Thread {
            runCatching {
                for (i in 1..2) {
                    Thread.sleep(5000)
                    if (!displays.containsKey(displayId)) return@runCatching
                    val luma = meanLuma(displayId)
                    appendLog("LAUNCH WATCH", "displayId=$displayId check=$i luma=$luma")
                    if (i == 1) dumpActivityDiag(pkg, displayId)
                    if (luma != null && luma >= 3f) return@runCatching
                }
                if (!displays.containsKey(displayId)) return@runCatching
                appendLog("LAUNCH BLACK", "displayId=$displayId still black after 10s retry=$allowRetry")
                dumpActivityDiag(pkg, displayId)
                if (allowRetry && displays.containsKey(displayId)) {
                    launchOnce(pkg, activityName, displayId, allowRetry = false)
                }
            }.onFailure { appendLog("LAUNCH WATCH FAILED", it.stackTraceToString()) }
        }.start()
    }

    private fun launchOnce(packageName: String, activityName: String, displayId: Int, allowRetry: Boolean): Boolean {
        return try {
            // 每次真正启动前先强杀一次目标包：--activity-multiple-task 只会不断
            // 建新 task，不会清掉上一次绑定在旧虚拟屏（此时已经销毁）上的旧
            // Activity/task；反复开关几次虚拟屏后，旧任务会越堆越多，其中
            // 某个旧实例最终会抢到前台却渲染不到任何有效 Surface 上，表现为
            // “画面黑了但进程还在跑”。强杀保证每次都是全新冷启动。
            val stopCmd = arrayOf("am", "force-stop", packageName)
            val stopProc = ProcessBuilder(*stopCmd).redirectErrorStream(true).start()
            val stopOutput = stopProc.inputStream.bufferedReader().readText()
            stopProc.waitFor()
            Log.i(TAG, "force-stop $packageName before relaunch: $stopOutput")
            appendLog("FORCE-STOP", "pkg=$packageName output=${stopOutput.trim()}")
            // 等旧进程真正退出，避免新进程和正在退出的旧进程撞车
            waitProcessGone(packageName, 3000)
            Thread.sleep(500)
            muteApp(packageName)   // 设置里开了“静音虚拟屏内应用”时，启动前先静音，开机的声音也不会漏出来

            // resolveLaunchActivity() may already return a fully-qualified
            // component such as com.example.app/.MainActivity. Avoid
            // accidentally prefixing the package twice.
            val component = if (activityName.startsWith("$packageName/")) {
                activityName
            } else {
                "$packageName/$activityName"
            }

            val cmd = arrayOf(
                "am", "start",
                "--display", displayId.toString(),
                "--activity-multiple-task",
                "--activity-exclude-from-recents",
                "-W",
                "-n", component
            )
            val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()

            val commandText = cmd.joinToString(" ")
            Log.i(TAG, "resolved activity=$activityName component=$component")
            Log.i(TAG, "am start exit=$exit output=$output")
            appendLog(
                "AM START",
                "command=$commandText\nexit=$exit\noutput=$output"
            )

            // `am start` can exit 0 even on some failures (e.g. permission
            // denied warnings); treat an explicit Error: line as failure too.
            val ok = exit == 0 && !output.contains("Error:", ignoreCase = true)
            if (ok) launchedPackages[displayId] = packageName
            if (ok) {
                val resolved = Regex("Activity: (\\S+)").find(output)?.groupValues?.get(1)
                launchedActivities[displayId] = resolved ?: activityName
            }
            if (ok) {
                keepDisplayAwake(displayId)
                wakeDisplay(displayId)
                startLaunchWatch(packageName, activityName, displayId, allowRetry)
                // Task discovery is diagnostic/cleanup metadata, not part of the
                // launch critical path. Android 16/OEM task enumeration can lag
                // behind am start, so do it asynchronously instead of delaying
                // the Surface/render pipeline by up to ~2 seconds.
                Thread {
                    runCatching {
                        Thread.sleep(300)
                        if (!displays.containsKey(displayId)) return@runCatching

                        val taskId = findTaskForPackageOnDisplay(packageName, displayId)
                        if (taskId != null && displays.containsKey(displayId)) {
                            sessions[displayId] = DisplaySession(packageName, taskId)
                            appendLog(
                                "TASK SESSION CREATED",
                                "displayId=${displayId}\npackage=${packageName}\ntaskId=${taskId}"
                            )
                        } else {
                            Log.w(TAG, "could not resolve launched task for package=${packageName} displayId=${displayId}")
                            appendLog(
                                "TASK SESSION NOT_FOUND",
                                "displayId=${displayId}\npackage=${packageName}"
                            )
                        }
                    }.onFailure {
                        Log.e(TAG, "async task discovery failed for package=${packageName} displayId=${displayId}", it)
                        appendLog(
                            "TASK SESSION LOOKUP FAILED",
                            "displayId=${displayId}\npackage=${packageName}\n${it.stackTraceToString()}"
                        )
                    }
                }.start()
            }
            ok
        } catch (e: Throwable) {
            Log.e(TAG, "launchAppExplicit failed", e)
            appendLog("LAUNCH EXCEPTION", e.stackTraceToString())
            false
        }
    }

    override fun getDisplaySize(displayId: Int): IntArray? {
        val d = displays[displayId]?.display ?: return null
        return intArrayOf(d.width, d.height)
    }

    override fun captureFrame(displayId: Int, maxWidth: Int): ByteArray? {
        val vd = displays[displayId]
        val reader = sinks[displayId]
        if (vd == null || reader == null) {
            appendLog("CAPTURE FAILED", "displayId=$displayId\nreason=no_display_or_sink")
            return null
        }
        return synchronized(captureLock) { captureLocked(displayId, maxWidth, vd, reader) }
    }

    // 第二个后台接收器：后台取帧时在两个接收器之间来回切换来“踢”出新帧，而不是先 setSurface(null) 再接回去。
    // setSurface(null) 会让虚拟屏短暂变成 OFF 状态，系统会把屏上的游戏 Activity 先 pause(原因 sleep) 再 resume，
    // 每次取帧都这样折腾一次，游戏(Unity 一类)很容易被搞到卡死。（11-20 日志：息屏显示开始后 AI 读屏取帧的同一时刻出现
    // wm_pause_activity ...sleep 和 14ms 后的 wm_resume_activity。）
    private val sinks2 = ConcurrentHashMap<Int, ImageReader>()
    private val bgOnAlt = ConcurrentHashMap<Int, Boolean>()

    private fun captureLocked(
        displayId: Int,
        maxWidth: Int,
        vd: VirtualDisplay,
        reader: ImageReader
    ): ByteArray? {
        run {
            val preview = attachedSurfaces[displayId]?.takeIf { it.isValid }
            var switched = false
            val alt = sinks2.getOrPut(displayId) {
                ImageReader.newInstance(reader.width, reader.height, PixelFormat.RGBA_8888, 2)
            }
            // 本次从哪个接收器读：前台固定用主接收器；后台在主/备之间交替，保证每次都是“换了一个有效 Surface”。
            var cap: ImageReader = if (preview != null) reader else if (bgOnAlt[displayId] == true) reader else alt
            val capThread = Handler(captureThread.looper)
            try {
                var latch = CountDownLatch(1)
                fun armAndDrain(r: ImageReader) {
                    latch = CountDownLatch(1)
                    r.setOnImageAvailableListener({ latch.countDown() }, capThread)
                    // Drop stale buffers so we only ever return a fresh frame.
                    while (true) {
                        val old = r.acquireLatestImage() ?: break
                        old.close()
                    }
                }
                armAndDrain(cap)
                vd.setSurface(cap.surface)
                if (preview != null) switched = true else bgOnAlt[displayId] = (cap === alt)
                var image: android.media.Image? = null
                var blankRetries = 0
                for (attempt in 1..3) {
                    if (attempt > 1) {
                        // 上一帧是全黑的（切换 Surface 后的第一帧常见）：丢掉，换到另一个接收器再踢一次拿新帧
                        runCatching { cap.setOnImageAvailableListener(null, null) }
                        cap = if (cap === reader) alt else reader
                        armAndDrain(cap)
                        runCatching { vd.setSurface(cap.surface) }
                        if (preview == null) bgOnAlt[displayId] = (cap === alt)
                    }
                    var img: android.media.Image? = null
                    if (latch.await(1000, TimeUnit.MILLISECONDS)) img = cap.acquireLatestImage()
                    if (img == null) img = cap.acquireLatestImage()
                    if (img == null) break
                    if (!planeIsBlank(img) || attempt == 3) { image = img; break }
                    blankRetries++
                    img.close()
                }
                if (blankRetries > 0) {
                    blankLogCount++
                    if (blankLogCount <= 5 || blankLogCount % 50 == 0) {
                        appendLog("CAPTURE BLANK RETRY", "displayId=$displayId retries=$blankRetries gotImage=${image != null} total=$blankLogCount")
                    }
                }
                if (image == null) {
                    appendLog("CAPTURE FAILED", "displayId=$displayId\nreason=no_image_timeout switched=$switched")
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastStateDumpAt > 60_000) {
                        lastStateDumpAt = nowMs
                        Thread {
                            runCatching {
                                dumpDisplayState(displayId)
                                keepDisplayAwake(displayId)
                                wakeDisplay(displayId)
                            }
                        }.start()
                    }
                    return null
                }
                try {
                    return imageToJpeg(image, maxWidth)
                } finally {
                    image.close()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "captureFrame failed", t)
                appendLog("CAPTURE EXCEPTION", t.stackTraceToString())
                return null
            } finally {
                runCatching { reader.setOnImageAvailableListener(null, null) }
                runCatching { alt.setOnImageAvailableListener(null, null) }
                // 恢复到“此刻应该显示的”Surface，而不是取帧开始时保存的那个 preview：
                // 取帧期间界面可能已经把预览摘掉或换了新的（setVirtualDisplaySurface 不拿 captureLock），
                // 再写回旧的 preview 就是把虚拟屏接到一个已销毁的 Surface 上，回到前台后预览黑屏/停帧。
                val desired = attachedSurfaces[displayId]?.takeIf { it.isValid }
                if (desired != null) {
                    if (desired !== preview) appendLog("CAPTURE RESTORE", "displayId=$displayId retargeted to the current preview surface")
                    runCatching { vd.setSurface(desired) }
                        .onFailure { appendLog("CAPTURE RESTORE FAILED", it.stackTraceToString()) }
                }
            }
        }
        return null
    }

    @Volatile
    private var blankLogCount = 0

    /** 抽样判断一帧是不是全黑（平均亮度 < 2）。 */
    private fun planeIsBlank(image: android.media.Image): Boolean {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        var sum = 0L
        var n = 0
        var y = 0
        while (y < image.height) {
            var x = 0
            while (x < image.width) {
                val o = y * rowStride + x * pixelStride
                if (o + 2 < buf.limit()) {
                    sum += (buf.get(o).toInt() and 0xFF) + (buf.get(o + 1).toInt() and 0xFF) + (buf.get(o + 2).toInt() and 0xFF)
                    n += 3
                }
                x += 40
            }
            y += 40
        }
        return n == 0 || sum.toDouble() / n < 2.0
    }

    private fun imageToJpeg(image: android.media.Image, maxWidth: Int): ByteArray {
        val plane = image.planes[0]
        val w = image.width
        val h = image.height
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * w
        val full = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(plane.buffer)
        val cropped = if (full.width != w) Bitmap.createBitmap(full, 0, 0, w, h) else full
        val out = if (maxWidth in 1 until w) {
            Bitmap.createScaledBitmap(cropped, maxWidth, (h.toLong() * maxWidth / w).toInt(), true)
        } else cropped
        val baos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        return baos.toByteArray()
    }

    override fun releaseVirtualDisplay(displayId: Int) {
        cleanupDisplay(displayId, "explicit_release")
    }

    /**
     * VirtualDisplay owns a Surface connection into SurfaceFlinger. Detach
     * that surface first, then release the VirtualDisplay, then close any
     * internal ImageReader sink. Removing the map entry first also prevents
     * new input calls from racing with a release.
     */
    /** 轮询系统任务栈，直到指定显示器上没有任何任务，或超时。结果写日志。 */
    private fun waitDisplayTasksGone(displayId: Int, timeoutMs: Long) {
        val t0 = System.currentTimeMillis()
        var gone = false
        var polls = 0
        runCatching {
            while (System.currentTimeMillis() - t0 < timeoutMs) {
                polls++
                val text = shellText("dumpsys", "activity", "activities")
                val has = text.lineSequence().any { it.contains("Task{") && it.contains("displayId=$displayId ") }
                if (!has) { gone = true; break }
                Thread.sleep(400)
            }
        }
        appendLog("RELEASE WAIT TASK", "displayId=$displayId gone=$gone polls=$polls waited=${System.currentTimeMillis() - t0}ms")
    }

    private fun cleanupDisplay(displayId: Int, reason: String) {
        try {
            cleanupDisplayInner(displayId, reason)
        } finally {
            if (displays.isEmpty()) runCatching { restoreNightMode() }
        }
    }

    private fun cleanupDisplayInner(displayId: Int, reason: String) {
        attachedSurfaces.remove(displayId)
        releaseDisplayWakeLock(displayId)
        // 释放前先强杀这块屏上启动的应用：否则销毁虚拟屏时它的任务会被系统挪回主屏残留，
        // 反复开关后残留任务/进程越积越多。
        launchedPackages.remove(displayId)?.let { pkg ->
            restoreApp(pkg)
            runCatching {
                val pr = ProcessBuilder("am", "force-stop", pkg).redirectErrorStream(true).start()
                pr.inputStream.bufferedReader().readText()
                pr.waitFor()
                appendLog("RELEASE FORCE-STOP", "displayId=$displayId pkg=$pkg")
            }
            // 实验：强杀后这块屏上的任务要过 4 秒左右才会被系统移除，而且正好落在用户随后按“最近任务”键的转场里，
            // 日志里能看到任务被移除后不到 1 秒，系统就把主页又拉回前台（最近任务动画被打断）。
            // 所以先等任务真的消失（最多 6 秒）再释放虚拟屏，让这个移除发生在用户操作之前。
            waitDisplayTasksGone(displayId, 6000)
        }
        val session = sessions.remove(displayId)
        val vd = displays.remove(displayId)
        val sink = sinks.remove(displayId)
        val altSink = sinks2.remove(displayId)
        bgOnAlt.remove(displayId)

        if (session != null) {
            removeTask(session.taskId, session.packageName, displayId, reason)
        }

        if (vd == null && sink == null) {
            Log.i(TAG, "cleanupDisplay: displayId=${displayId} already clean reason=${reason}")
            appendLog(
                "RELEASE DISPLAY",
                "displayId=${displayId}\nreason=${reason}\nalready_clean=true"
            )
            return
        }

        appendLog(
            "RELEASE DISPLAY",
            "displayId=${displayId}\nreason=${reason}\n" +
                "hadVirtualDisplay=${vd != null}\nhadImageReader=${sink != null}"
        )

        if (vd != null) {
            runCatching {
                vd.setSurface(null)
            }.onFailure {
                Log.w(TAG, "setSurface(null) failed for displayId=${displayId}", it)
                appendLog("RELEASE SET_SURFACE_FAILED", "displayId=${displayId}\n${it.stackTraceToString()}")
            }

            runCatching {
                vd.release()
            }.onFailure {
                Log.e(TAG, "VirtualDisplay.release failed for displayId=${displayId}", it)
                appendLog("RELEASE FAILED", "displayId=${displayId}\n${it.stackTraceToString()}")
            }
        }

        // The ImageReader must stay alive until the VirtualDisplay is detached.
        if (altSink != null) {
            runCatching { altSink.close() }
        }
        if (sink != null) {
            runCatching { sink.close() }
                .onFailure {
                    Log.w(TAG, "ImageReader.close failed for displayId=${displayId}", it)
                }
        }

        verifyDisplayReleased(displayId)
        scheduleTaskDiag(displayId)
    }

    /**
     * 诊断：关闭虚拟屏后按返回键要按好几下才回得了桌面（每按一次 MainActivity 先进后台又被系统拉回前台）。
     * 上一版的任务栈显示主屏上没有残留任务，所以这版改成：释放后 1 秒记一次任务栈；
     * 释放后 12 秒从系统日志里捞出所有和本应用有关的“启动/移到前台/返回键”记录，看是谁把 MainActivity 又拉回来的。
     */
    private fun scheduleTaskDiag(displayId: Int) {
        val releasedAt = System.currentTimeMillis()
        Thread {
            runCatching {
                Thread.sleep(1000)
                val text = shellText("dumpsys", "activity", "activities")
                val picked = text.lineSequence().filter {
                    it.contains("topResumedActivity") || it.contains("ResumedActivity:") || it.contains("mFocusedApp") ||
                        it.contains("Display #") || (it.contains("Task{") && it.contains("displayId=$displayId"))
                }.take(20).joinToString("\n") { it.trim().take(220) }
                appendLog("POST-RELEASE TASKS", "displayId=$displayId +1000ms\n$picked")

                Thread.sleep(19000)
                // 从释放那一刻起的所有窗口管理事件（谁被暂停/恢复/移到前台，焦点怎么变），以及最近任务动画相关的系统日志
                val since = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(releasedAt))
                val ev = shellText("logcat", "-d", "-v", "threadtime", "-b", "events", "-T", since)
                    .lineSequence().filter { it.contains(" I wm_") || it.contains(" I am_") || it.contains("input_focus") }
                    .toList().take(160).joinToString("\n") { it.trim().take(200) }
                appendLog("POST-RELEASE EVENTS", "displayId=$displayId since=$since\n$ev")
                val sys = shellText("logcat", "-d", "-v", "threadtime", "-b", "system", "-T", since)
                    .lineSequence().filter {
                        it.contains("Recents", true) || it.contains("RecentsAnimation") || it.contains("cancelAnimation") ||
                            it.contains("moveTaskToFront") || it.contains("START u0") || it.contains("resumeFocusedTasksTopActivities")
                    }.toList().take(60).joinToString("\n") { it.trim().take(220) }
                appendLog("POST-RELEASE SYSTEM", "displayId=$displayId\n$sys")
            }
        }.start()
    }

    /**
     * VirtualDisplay release is asynchronous from the framework's point of
     * view. Poll briefly so the persistent log tells us whether the display
     * has actually disappeared from DisplayManager.
     */
    private fun verifyDisplayReleased(displayId: Int) {
        repeat(10) { attempt ->
            val stillPresent = runCatching {
                displayManager.getDisplay(displayId) != null
            }.getOrDefault(false)

            if (!stillPresent) {
                Log.i(TAG, "displayId=${displayId} fully released after ${attempt * 50}ms")
                appendLog(
                    "RELEASE DISPLAY SUCCESS",
                    "displayId=${displayId}\nwaitMs=${attempt * 50}"
                )
                return
            }

            if (attempt < 9) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }

        Log.w(TAG, "displayId=${displayId} still visible after release wait")
        appendLog(
            "RELEASE DISPLAY STILL_VISIBLE",
            "displayId=${displayId}\nwaitMs=500"
        )
    }

    /** Find the task belonging to this package on this exact display. */
    private fun findTaskForPackageOnDisplay(packageName: String, displayId: Int): Int? {
        repeat(20) { attempt ->
            val taskId = runCatching {
                val atmsClass = Class.forName("android.app.ActivityTaskManager")
                val getService = atmsClass.getDeclaredMethod("getService")
                val atms = getService.invoke(null) ?: return@runCatching null
                val getTasks = atms.javaClass.getMethod("getTasks", Int::class.javaPrimitiveType)
                val tasks = getTasks.invoke(atms, 100) as? List<*> ?: return@runCatching null
                tasks.firstNotNullOfOrNull { task ->
                    if (task == null) return@firstNotNullOfOrNull null
                    val taskDisplayId = readIntProperty(task, "displayId")
                        ?: return@firstNotNullOfOrNull null
                    if (taskDisplayId != displayId) return@firstNotNullOfOrNull null
                    val baseActivity = readObjectProperty(task, "baseActivity")
                        ?: readObjectProperty(task, "topActivity")
                    val taskPackage = if (baseActivity is android.content.ComponentName) {
                        baseActivity.packageName
                    } else null
                    if (taskPackage == packageName) readIntProperty(task, "taskId") else null
                }
            }.getOrNull()
            if (taskId != null && taskId >= 0) {
                Log.i(TAG, "resolved taskId=$taskId for package=$packageName displayId=$displayId")
                return taskId
            }
            if (attempt < 19) {
                try { Thread.sleep(100) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
            }
        }
        return null
    }

    /** Remove exactly the task owned by this display session. */
    private fun removeTask(taskId: Int, packageName: String, displayId: Int, reason: String): Boolean {
        if (taskId < 0) return false
        val removed = runCatching {
            val atmsClass = Class.forName("android.app.ActivityTaskManager")
            val getService = atmsClass.getDeclaredMethod("getService")
            val atms = getService.invoke(null) ?: return@runCatching false
            val removeTask = atms.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
            (removeTask.invoke(atms, taskId) as? Boolean) ?: false
        }.getOrElse {
            Log.e(TAG, "removeTask failed: taskId=$taskId", it)
            false
        }
        appendLog(
            "TASK SESSION RELEASE",
            "displayId=$displayId\npackage=$packageName\ntaskId=$taskId\nreason=$reason\nremoved=$removed"
        )
        return removed
    }

    private fun readIntProperty(target: Any, name: String): Int? {
        return runCatching {
            val field = target.javaClass.getField(name)
            field.getInt(target)
        }.getOrElse {
            runCatching {
                val field = target.javaClass.getDeclaredField(name)
                field.isAccessible = true
                field.getInt(target)
            }.getOrNull()
        }
    }

    private fun readObjectProperty(target: Any, name: String): Any? {
        return runCatching {
            val field = target.javaClass.getField(name)
            field.get(target)
        }.getOrElse {
            runCatching {
                val field = target.javaClass.getDeclaredField(name)
                field.isAccessible = true
                field.get(target)
            }.getOrNull()
        }
    }

    override fun tap(displayId: Int, x: Float, y: Float): Boolean {
        if (!isDisplayManaged(displayId)) {
            Log.w(TAG, "tap rejected: displayId=$displayId is not managed by this service")
            LogWriter.write(
                "INPUT REJECTED",
                "type=TAP\ndisplayId=$displayId\nreason=display_not_managed"
            )
            return false
        }
        return inputEngine.tap(displayId, x, y)
    }

    override fun longPress(displayId: Int, x: Float, y: Float, durationMs: Int): Boolean {
        if (!isDisplayManaged(displayId)) {
            Log.w(TAG, "longPress rejected: displayId=$displayId is not managed by this service")
            LogWriter.write(
                "INPUT REJECTED",
                "type=LONG_PRESS\ndisplayId=$displayId\nreason=display_not_managed"
            )
            return false
        }
        return inputEngine.longPress(displayId, x, y, durationMs)
    }

    override fun swipe(
        displayId: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Int
    ): Boolean {
        if (!isDisplayManaged(displayId)) {
            Log.w(TAG, "swipe rejected: displayId=$displayId is not managed by this service")
            LogWriter.write(
                "INPUT REJECTED",
                "type=SWIPE\ndisplayId=$displayId\nreason=display_not_managed"
            )
            return false
        }
        return inputEngine.swipe(displayId, x1, y1, x2, y2, durationMs)
    }


    // ---- 点击后黑屏诊断：每次抬手后 300ms / 1000ms 各记一次窗口与图层状态（限频、限总数，在独立线程里跑）----
    private val touchDiagCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastTouchDiagAt = 0L

    private fun scheduleTouchDiag(displayId: Int, x: Float, y: Float, devInfo: String) {
        val now = System.currentTimeMillis()
        if (now - lastTouchDiagAt < 1500 || touchDiagCount.get() >= 60) return
        lastTouchDiagAt = now
        val n = touchDiagCount.incrementAndGet()
        Thread({
            runCatching {
                touchConfigOnly(displayId, "#$n +0ms")
                Thread.sleep(300); touchDiag(displayId, "#$n tap=(${x.toInt()},${y.toInt()}) $devInfo +300ms")
                Thread.sleep(700); touchDiag(displayId, "#$n +1000ms")
            }
        }, "vc-touch-diag").apply { isDaemon = true; start() }
    }

    /** 目标应用在该虚拟屏上的 ActivityRecord 的各项配置（用来对比点击前后是哪一项变了）。 */
    private fun activityConfigLines(act: String, displayId: Int): String {
        val ls = act.lines()
        val idx = ls.indexOfFirst { it.contains("ActivityRecord{") && it.contains(" d$displayId}") && !it.contains("Task{") }
        if (idx < 0) return "(no ActivityRecord on d$displayId)"
        val out = StringBuilder(ls[idx].trim().take(160)).append('\n')
        for (k in idx + 1 until minOf(ls.size, idx + 120)) {
            val m = ls[k].trim()
            if (m.startsWith("* ActivityRecord{") || m.startsWith("* Hist #")) break
            if (m.contains("onfiguration") || m.contains("onfig=") || m.contains("mOrientation") || m.contains("mLastReported") || m.contains("requestedOrientation") ||
                m.contains("screenOrientation") || m.contains("rotation", true)) out.append(m.take(420)).append('\n')
        }
        return out.toString().take(2600)
    }

    private fun touchConfigOnly(displayId: Int, tag: String) {
        val act = execTimeout(3000, "dumpsys", "activity", "activities").second
        appendLog("TOUCH DIAG", "displayId=$displayId $tag [config-only]\n" + activityConfigLines(act, displayId))
    }

    private fun touchDiag(displayId: Int, tag: String) {
        val act = execTimeout(3000, "dumpsys", "activity", "activities").second
        val top = act.lineSequence().map { it.trim() }
            .filter { it.startsWith("topResumedActivity=") || it.startsWith("ResumedActivity:") || (it.contains("displayId=$displayId") && it.startsWith("* Task{")) }
            .take(6).joinToString("\n") { it.take(200) }
        // 当前虚拟屏上所有 Activity 记录的可见性
        val acts = act.lineSequence().map { it.trim() }
            .filter { it.contains(" d$displayId}") && (it.startsWith("* Hist") || it.startsWith("* ActivityRecord")) }
            .take(6).joinToString("\n") { it.take(200) }
        val pkg = act.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("topResumedActivity=") && it.contains(" d$displayId}") }
            ?.let { Regex("u0 ([\\w.]+)/").find(it)?.groupValues?.get(1) }
        val win = execTimeout(3000, "dumpsys", "window", "windows").second
        val winLines = if (pkg == null) "" else {
            val ls = win.lines()
            val out = StringBuilder()
            for ((i, l) in ls.withIndex()) {
                if (l.contains("Window{") && l.contains(pkg)) {
                    out.append(l.trim().take(180)).append('\n')
                    for (k in 1..40) {
                        val m = ls.getOrNull(i + k)?.trim() ?: break
                        if (m.startsWith("Window #") || (m.startsWith("Window{") && k > 1)) break
                        if (m.contains("mViewVisibility") || m.contains("mHasSurface") || m.contains("isReadyForDisplay") ||
                            m.contains("mAlpha") || m.contains("mDrawState") || m.contains("secure", true) || m.contains("mDisplayId") ||
                            m.contains("Frames:") || m.contains("mAttrs") || m.contains("isVisible")) out.append("  ").append(m.take(220)).append('\n')
                    }
                }
            }
            out.toString().take(2500)
        }
        val sf = execTimeout(3000, "dumpsys", "SurfaceFlinger", "--list").second
        val sfLines = sf.lineSequence().filter { pkg != null && it.contains(pkg) }.take(10).joinToString("\n") { it.trim().take(200) }
        val gfx = if (pkg == null) "" else execTimeout(3000, "dumpsys", "gfxinfo", pkg).second.lineSequence()
            .map { it.trim() }.filter { it.startsWith("Total frames") || it.startsWith("Janky") || it.startsWith("Number Missed") || it.startsWith("Number Slow") || it.startsWith("Number Frame") }
            .take(8).joinToString("\n")
        val ev = if (!tag.contains("+1000ms")) "" else {
            val raw = execTimeout(5000, "logcat", "-b", "main", "-b", "system", "-b", "events", "-d", "-t", "9000").second
            val keys = listOf("relaunch", "Relaunch", "configuration_changed", "wm_destroy_activity", "wm_create_activity",
                "wm_restart_activity", "wm_finish_activity", "wm_new_intent", "onConfigurationChanged", "recreate", "Config is",
                "Checking to restart", "changed=0x", "Relaunching", "Updating configuration", "Ensuring correct configuration")
            val all = raw.lines()
            val ri = all.indexOfLast { it.contains("Config is relaunching") }
            val ctx = if (ri < 0) "" else "[before relaunch]\n" + all.subList(maxOf(0, ri - 25), ri + 1).joinToString("\n") { it.trim().take(260) } + "\n"
            ctx + all.filter { l -> keys.any { l.contains(it) } && (l.contains("tencent") || l.contains("configuration_changed") || l.contains("relaunch", true) || l.contains("Checking to restart")) && !l.contains("Instrumentation") }
                .takeLast(12).joinToString("\n") { it.trim().take(320) }
        }
        val dispInfo = if (!tag.contains("+300ms")) "" else {
            val raw = execTimeout(3000, "dumpsys", "window", "displays").second
            val ls = raw.lines()
            val start = ls.indexOfFirst { it.contains("mDisplayId=$displayId") }
            if (start < 0) "" else {
                val out = StringBuilder()
                for (k in start until minOf(ls.size, start + 140)) {
                    val m = ls[k].trim()
                    if (k > start && m.startsWith("Display: mDisplayId=")) break
                    if (m.contains("otation", false) || m.contains("rientation") || m.contains("FixedRotation") ||
                        m.contains("mBaseDisplayInfo") || m.contains("cur=") || m.contains("mCurrentFocus") || m.contains("Config")) out.append(m.take(260)).append('\n')
                }
                out.toString().take(2200)
            }
        }
        val cfg = activityConfigLines(act, displayId)
        appendLog("TOUCH DIAG", "displayId=$displayId $tag top-pkg=$pkg\n[activity-config]\n$cfg\n[display]\n$dispInfo\n[events]\n$ev\n[gfx]\n$gfx\n[activity]\n$top\n$acts\n[windows]\n$winLines\n[layers]\n$sfLines")
    }

    /**
     * Inject the actual touch stream into the target display. This avoids
     * spawning the shell input process for every gesture and preserves MOVE
     * events for responsive swipes.
     */
    override fun injectMotionEvent(event: MotionEvent, displayId: Int): Boolean {
        if (!isDisplayManaged(displayId)) return false

        return runCatching {
            MotionEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            ).invoke(event, displayId)

            val inputManager = Class.forName("android.hardware.input.InputManager")
                .getMethod("getInstance")
                .invoke(null)

            val inject = inputManager.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )

            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC.
            val injected = (inject.invoke(inputManager, event, 0) as? Boolean) ?: true
            if (event.actionMasked == MotionEvent.ACTION_UP) scheduleTouchDiag(displayId, event.x, event.y, "dev=${event.deviceId} src=0x${Integer.toHexString(event.source)} flags=0x${Integer.toHexString(event.flags)} tool=${event.getToolType(0)}")
            injected
        }.onFailure {
            Log.e(TAG, "injectMotionEvent failed displayId=$displayId action=${event.action}", it)
            LogWriter.write(
                "MOTION EVENT INJECT FAILED",
                "displayId=$displayId\naction=${event.action}\n${it.stackTraceToString()}"
            )
        }.getOrDefault(false)
    }

    private fun isDisplayManaged(displayId: Int): Boolean {
        return displays.containsKey(displayId)
    }

    override fun destroy() {
        restoreAllMuted()
        runCatching { restoreNightMode() }
        if (screenOffActive) runCatching { setScreenOffMode(false) }
        val ids = (displays.keys + sinks.keys).toSet()
        ids.forEach { cleanupDisplay(it, "user_service_destroy") }
        displays.clear()
        sinks.clear()
        Log.i(TAG, "VirtualDisplayUserService destroyed")
        Process.killProcess(Process.myPid())
    }

    /**
     * Shell-context PackageManager lookups are sometimes restricted on OEM
     * ROMs (MIUI/OriginOS/etc filter cross-user visibility), so this shells
     * out to `cmd package resolve-activity` instead of calling PackageManager
     * directly. Revisit if this proves unreliable on the iQOO build.
     */
    /**
     * Use the Android shell package context so DisplayManager/system_server sees
     * the same package identity as the Shizuku shell process.
     */
    private fun createShellContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = runCatching {
            activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: activityThreadClass.getDeclaredMethod("systemMain").invoke(null)

        val base = activityThreadClass
            .getDeclaredMethod("getSystemContext")
            .invoke(thread) as Context

        return try {
            base.createPackageContext(
                "com.android.shell",
                Context.CONTEXT_IGNORE_SECURITY
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createPackageContext(com.android.shell) failed; using wrapper", t)
            ShellContextWrapper(base)
        }
    }

    private class ShellContextWrapper(base: Context) : android.content.ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"

        override fun getAttributionSource(): android.content.AttributionSource {
            return android.content.AttributionSource.Builder(Process.SHELL_UID)
                .setPackageName("com.android.shell")
                .build()
        }

        override fun getApplicationContext(): Context = this
    }
    private fun resolveLaunchActivity(packageName: String): String? {
        return try {
            val proc = ProcessBuilder(
                "cmd", "package", "resolve-activity", "--brief", packageName
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()

            appendLog(
                "RESOLVE ACTIVITY",
                "package=$packageName\nexit=$exit\noutput=$output"
            )

            output.lines()
                .map { it.trim() }
                .lastOrNull { it.startsWith("$packageName/") }
        } catch (e: Throwable) {
            Log.e(TAG, "resolveLaunchActivity failed for $packageName", e)
            null
        }
    }

    /**
     * Persistent diagnostic output for the app's Shizuku backend.
     *
     * Shell/UserService writes here so the user can retrieve the complete
     * command output without opening Logcat. Logcat is still emitted in
     * parallel for development.
     */
    private fun appendLog(section: String, body: String) {
        runCatching {
            val dir = File(
                "/storage/emulated/0/Android/data/",
                "$APP_PACKAGE/files/logs"
            )
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw IllegalStateException("cannot create log directory: " + dir.absolutePath)
            }

            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val file = File(dir, "virtualclicker-$date.log")
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

            file.appendText(
                "\n[$time] [$section]\n$body\n",
                Charsets.UTF_8
            )

            Log.i(TAG, "persistent log: " + file.absolutePath)
        }.onFailure {
            Log.e(TAG, "failed to write persistent log", it)
        }
    }
    private fun systemContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val systemMain: Method = activityThreadClass.getMethod("systemMain")
        val activityThread = systemMain.invoke(null)
        val getSystemContext: Method = activityThreadClass.getMethod("getSystemContext")
        return getSystemContext.invoke(activityThread) as Context
    }

    companion object {
        private const val TAG = "VDUserService"
        private const val APP_PACKAGE = "com.zz213119.virtualclicker"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1
    }
}
