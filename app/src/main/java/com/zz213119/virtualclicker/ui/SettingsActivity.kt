package com.zz213119.virtualclicker.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.topjohnwu.superuser.Shell
import com.zz213119.virtualclicker.BuildConfig
import com.zz213119.virtualclicker.R
import com.zz213119.virtualclicker.core.Prefs
import com.zz213119.virtualclicker.core.VirtualDisplayManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private lateinit var modeStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var logStatus: TextView

    private val baseDir: File
        get() = File("/storage/emulated/0/Android/data/$packageName/files")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        VirtualDisplayManager.init(this)

        modeStatus = findViewById(R.id.modeStatus)
        batteryStatus = findViewById(R.id.batteryStatus)
        logStatus = findViewById(R.id.logStatus)

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }

        // ---- 启动模式 ----
        val group = findViewById<RadioGroup>(R.id.modeGroup)
        group.check(if (Prefs.backendMode(this) == Prefs.MODE_ROOT) R.id.modeRoot else R.id.modeShizuku)
        group.setOnCheckedChangeListener { _, id ->
            val mode = if (id == R.id.modeRoot) Prefs.MODE_ROOT else Prefs.MODE_SHIZUKU
            if (mode != Prefs.backendMode(this)) {
                Prefs.setBackendMode(this, mode)
                lifecycleScope.launch(Dispatchers.IO) { VirtualDisplayManager.resetService() }
                Toast.makeText(this, "已切换，后台服务会按新模式重连", Toast.LENGTH_SHORT).show()
            }
            modeStatus.text = "状态：已切换，点“检测当前模式”确认"
        }
        findViewById<Button>(R.id.checkMode).setOnClickListener { checkMode() }

        // ---- 任务参数 ----
        findViewById<EditText>(R.id.hammerPeriod).setText(Prefs.hammerPeriodMs(this).toString())
        findViewById<EditText>(R.id.maxLoops).setText(Prefs.maxLoops(this).toString())
        findViewById<EditText>(R.id.staminaStop).setText(Prefs.staminaStop(this).toString())
        findViewById<EditText>(R.id.idleCloseMin).setText(Prefs.idleCloseMinutes(this).toString())
        findViewById<Button>(R.id.saveParams).setOnClickListener {
            val hammer = findViewById<EditText>(R.id.hammerPeriod).text.toString().toLongOrNull()
            val loops = findViewById<EditText>(R.id.maxLoops).text.toString().toIntOrNull()
            val stamina = findViewById<EditText>(R.id.staminaStop).text.toString().toIntOrNull()
            if (hammer == null || loops == null || stamina == null) {
                Toast.makeText(this, "请填写完整的数字", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Prefs.saveTaskParams(this, hammer, loops, stamina)
            val idle = findViewById<EditText>(R.id.idleCloseMin).text.toString().toIntOrNull() ?: 10
            Prefs.setIdleCloseMinutes(this, idle)
            VirtualDisplayManager.setIdleCloseMinutes(Prefs.idleCloseMinutes(this))
            findViewById<EditText>(R.id.idleCloseMin).setText(Prefs.idleCloseMinutes(this).toString())
            findViewById<EditText>(R.id.hammerPeriod).setText(Prefs.hammerPeriodMs(this).toString())
            findViewById<EditText>(R.id.maxLoops).setText(Prefs.maxLoops(this).toString())
            findViewById<EditText>(R.id.staminaStop).setText(Prefs.staminaStop(this).toString())
            Toast.makeText(this, "已保存，下次启动任务生效", Toast.LENGTH_SHORT).show()
        }

        // ---- 开关 ----
        bindConfirmSwitch(
            R.id.switchOneClick, "one_click_mode", Prefs.oneClickMode(this),
            neverKey = "tip_one_click_never",
            title = "开启一键开刷前请注意",
            body = ConfirmTipDialog.highlight(
                this,
                "一键开刷还在实验阶段，不能保证 100% 成功率。\n\n目前实测成功率只有 45%，推荐使用半自动。",
                "不能保证 100% 成功率", "只有 45%", "推荐使用半自动"
            ),
            confirmText = "仍要开启"
        )
        findViewById<SwitchCompat>(R.id.switchNativeGame).text = nativeGameLabel(Prefs.oneClickNative(this))
        findViewById<SwitchCompat>(R.id.switchAi).apply {
            isChecked = Prefs.aiEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { v, checked ->
                if (!checked) {
                    Prefs.setBool(this@SettingsActivity, "ai_enabled", false)
                } else if (!Prefs.aiEnabled(this@SettingsActivity)) {
                    // 开启前先说清楚数据会去哪里
                    android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("开启 AI 助手？")
                        .setMessage("开启后，你提问时，虚拟屏里识别出的文字（以及你选择附带的截图）会发送到你自己配置的 AI 服务商。\n只读取虚拟屏内的应用，不读手机本体屏幕，也不会点击或操作。\n默认不联网，关闭后不再发送任何内容。")
                        .setPositiveButton("开启") { _, _ ->
                            Prefs.setBool(this@SettingsActivity, "ai_enabled", true)
                            if (!com.zz213119.virtualclicker.ai.AiConfig.isReady(this@SettingsActivity)) {
                                com.zz213119.virtualclicker.ai.AiConfigDialog.show(this@SettingsActivity)
                            }
                        }
                        .setNegativeButton("取消") { _, _ -> v.post { (v as SwitchCompat).isChecked = false } }
                        .setOnCancelListener { v.post { (v as SwitchCompat).isChecked = false } }
                        .show()
                }
            }
        }
        findViewById<SwitchCompat>(R.id.switchAiControl).apply {
            isChecked = Prefs.aiControl(this@SettingsActivity)
            setOnCheckedChangeListener { v, checked ->
                if (!checked) {
                    Prefs.setBool(this@SettingsActivity, "ai_control", false)
                } else if (!Prefs.aiControl(this@SettingsActivity)) {
                    android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("允许 AI 操作虚拟屏？")
                        .setMessage("开启后，AI 可以在你的虚拟屏里点击、长按、滑动，并会自己决定每一步。\n只作用于虚拟屏，不会碰手机本体屏幕；对话框里每一步操作都会显示出来，可随时点“停止”。\nAI 可能误操作，请不要在虚拟屏里放着支付、转账等账号类应用时开启。")
                        .setPositiveButton("允许") { _, _ -> Prefs.setBool(this@SettingsActivity, "ai_control", true) }
                        .setNegativeButton("取消") { _, _ -> v.post { (v as SwitchCompat).isChecked = false } }
                        .setOnCancelListener { v.post { (v as SwitchCompat).isChecked = false } }
                        .show()
                }
            }
        }
        findViewById<android.widget.Button>(R.id.aiConfigSettingsButton).setOnClickListener {
            com.zz213119.virtualclicker.ai.AiConfigDialog.show(this)
        }
        bindConfirmSwitch(
            R.id.switchNativeGame, "one_click_native", Prefs.oneClickNative(this),
            neverKey = "tip_native_game_never",
            title = "切换游戏版本",
            body = ConfirmTipDialog.highlight(
                this,
                "你确定要切换成「异环」吗？\n\n「异环」的成功率会比「云异环」更低。",
                "「异环」的成功率会比「云异环」更低"
            ),
            confirmText = "确定切换"
        ) {
            findViewById<SwitchCompat>(R.id.switchNativeGame).text = nativeGameLabel(it)
        }
        bindSwitch(R.id.switchUseRoute, "use_inside_route", Prefs.useInsideRoute(this))
        findViewById<android.widget.Button>(R.id.clearRoute).setOnClickListener {
            com.zz213119.virtualclicker.core.RouteRecorder.clear(this)
            android.widget.Toast.makeText(this, "已清除录制的进店路线", android.widget.Toast.LENGTH_SHORT).show()
        }
        bindSwitch(R.id.switchAutoQuit, "auto_quit_game", Prefs.autoQuitGame(this))
        bindSwitch(R.id.switchNotify, "notify", Prefs.notifyEnabled(this))
        bindConfirmSwitch(
            R.id.switchCpuLock, "cpu_wakelock", Prefs.cpuWakeLock(this),
            neverKey = "tip_cpu_lock_off_never",
            title = "关闭 CPU 唤醒",
            body = ConfirmTipDialog.highlight(
                this,
                "关闭后，任务运行期间不再让 CPU 保持唤醒，手机息屏一段时间后系统可能让 CPU 休眠，任务会变慢甚至中断。\n\n建议保持开启，除非你很在意耗电。",
                "任务会变慢甚至中断", "建议保持开启"
            ),
            confirmText = "仍要关闭",
            readMs = 1000L,
            triggerOn = false
        )
        bindConfirmSwitch(
            R.id.switchKeepAwake, "keep_display_awake", Prefs.keepDisplayAwake(this),
            neverKey = "tip_keep_awake_off_never",
            title = "关闭保持虚拟屏亮屏",
            body = ConfirmTipDialog.highlight(
                this,
                "关闭后，手机息屏时虚拟屏可能跟着休眠，里面的应用（比如游戏）可能被系统暂停，任务会卡住。\n\n建议保持开启。",
                "可能被系统暂停", "任务会卡住", "建议保持开启"
            ),
            confirmText = "仍要关闭",
            readMs = 1000L,
            triggerOn = false
        ) {
            VirtualDisplayManager.setKeepDisplayAwake(it)
        }
        bindSwitch(R.id.switchMuteVirtual, "mute_virtual_apps", Prefs.muteVirtualApps(this)) {
            VirtualDisplayManager.setMuteVirtualApps(it)
        }
        bindSwitch(R.id.switchForceLight, "force_light_while_running", Prefs.forceLightWhileRunning(this)) {
            VirtualDisplayManager.setForceLightMode(it)
        }
        bindSwitch(R.id.switchAutoScreenOff, "auto_screen_off", Prefs.autoScreenOff(this))
        bindSwitch(R.id.switchManualBarAlwaysHidden, "manual_bar_always_hidden", Prefs.manualBarAlwaysHidden(this))
        bindSwitch(R.id.switchDebug, "show_debug_tools", Prefs.showDebugTools(this))
        bindSwitch(R.id.switchKeepLogs7d, "keep_logs_7d", Prefs.keepLogs7Days(this)) { on ->
            if (on) {
                lifecycleScope.launch {
                    val n = withContext(Dispatchers.IO) {
                        if (VirtualDisplayManager.ensureBound()) VirtualDisplayManager.pruneLogsRemote(7) else 0
                    }
                    logStatus.text = "已开启：只保留最近 7 天，刚清理了 $n 个旧文件"
                }
            }
        }

        findViewById<Button>(R.id.openNotifSettings).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }
        findViewById<Button>(R.id.openBattery).setOnClickListener {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "已在白名单中", Toast.LENGTH_SHORT).show()
            } else {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                }
            }
        }

        // ---- 日志与诊断 ----
        findViewById<Button>(R.id.shareLog).setOnClickListener { shareLatestLog() }
        findViewById<Button>(R.id.clearLogs).setOnClickListener {
            ConfirmTipDialog.show(
                this, "清理日志与截图",
                ConfirmTipDialog.highlight(
                    this,
                    "会删除所有日志和截图，删除后无法恢复。如果还要把日志发出去排查问题，请先点“分享最新日志”。",
                    "删除所有日志和截图", "无法恢复"
                ),
                "清理", "",
                onConfirm = { clearLogs() }
            )
        }
        findViewById<Button>(R.id.resetBackendBtn).setOnClickListener {
            logStatus.text = "正在重置后台服务…"
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { VirtualDisplayManager.resetService() }
                logStatus.text = "后台服务已重置"
            }
        }

        // ---- 关于 ----
        findViewById<TextView>(R.id.versionText).text = "VirtualClicker  ${BuildConfig.VERSION_NAME}"
        findViewById<TextView>(R.id.githubLink).setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/zz213119/VirtualClicker")))
            }.onFailure { Toast.makeText(this, "没有可打开链接的应用", Toast.LENGTH_SHORT).show() }
        }

        setupDonate()
    }

    /** 捐赠：默认折叠；展开时 Q 版人物从卡片后面跳出来（每次随机一个）。 */
    private fun setupDonate() {
        val body = findViewById<android.view.View>(R.id.donateBody)
        val arrow = findViewById<android.widget.ImageView>(R.id.donateArrow)
        val hint = findViewById<TextView>(R.id.donateHint)
        val chibi = findViewById<android.widget.ImageView>(R.id.donateChibi)
        val bubble = findViewById<TextView>(R.id.donateBubble)
        val qr = findViewById<android.widget.ImageView>(R.id.donateQr)
        val tabWx = findViewById<TextView>(R.id.donateTabWx)
        val tabAli = findViewById<TextView>(R.id.donateTabAli)
        val density = resources.displayMetrics.density

        fun pick(wechat: Boolean) {
            qr.setImageResource(if (wechat) R.drawable.donate_qr_wechat else R.drawable.donate_qr_alipay)
            tabWx.setBackgroundResource(if (wechat) R.drawable.bg_donate_tab_on else R.drawable.bg_donate_tab_off)
            tabAli.setBackgroundResource(if (wechat) R.drawable.bg_donate_tab_off else R.drawable.bg_donate_tab_on)
            tabWx.setTextColor(if (wechat) 0xFF2B2D3A.toInt() else 0xFFFFFFFF.toInt())
            tabAli.setTextColor(if (wechat) 0xFFFFFFFF.toInt() else 0xFF2B2D3A.toInt())
        }
        tabWx.setOnClickListener { pick(true) }
        tabAli.setOnClickListener { pick(false) }

        // 蓝色角色可以点一下：变成无语的样子，对话框也换成“哦鲸鲸…”，再点一下变回来
        var blue = false
        var tired = false
        chibi.setOnClickListener {
            if (!blue) return@setOnClickListener
            tired = !tired
            chibi.setImageResource(if (tired) R.drawable.donate_chibi2_tired else R.drawable.donate_chibi2)
            bubble.text = if (tired) "哦鲸鲸…" else "欸？要投喂吗～"
            // 无语图是从右边探头的，把被截断的右边缘贴到卡片边上
            chibi.translationX = if (tired) 34f * density else 0f
            chibi.animate().cancel()
            chibi.pivotX = chibi.width / 2f
            chibi.pivotY = chibi.height.toFloat()
            chibi.scaleY = 0.9f
            chibi.animate().scaleY(1f).setDuration(280)
                .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
        }

        var open = false
        findViewById<android.view.View>(R.id.donateHeader).setOnClickListener {
            open = !open
            arrow.animate().rotation(if (open) 90f else 0f).setDuration(180).start()
            hint.text = if (open) "自愿支持作者（点击收起）" else "自愿支持作者（点击展开）"
            if (!open) {
                body.visibility = android.view.View.GONE
                return@setOnClickListener
            }
            blue = kotlin.random.Random.nextBoolean()
            tired = false
            chibi.setImageResource(if (blue) R.drawable.donate_chibi2 else R.drawable.donate_chibi1)
            chibi.translationX = 0f
            chibi.scaleY = 1f
            bubble.text = "欸？要投喂吗～"
            pick(true)
            body.visibility = android.view.View.VISIBLE
            // 人物藏在横幅后面，先往下缩进去，再弹出来
            chibi.translationY = 80f * density
            bubble.alpha = 0f
            bubble.scaleX = 0.6f
            bubble.scaleY = 0.6f
            chibi.animate().translationY(0f).setDuration(460)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
            bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(300).setDuration(220).start()
            body.post { body.requestRectangleOnScreen(android.graphics.Rect(0, 0, body.width, body.height), false) }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBattery()
    }

    private fun nativeGameLabel(native: Boolean) =
        if (native) "游戏版本：异环（本地版，无登录/排队）—— 关闭则切回云异环" else "游戏版本：云异环（默认）—— 开启则切换为异环"

    /**
     * 切到 triggerOn 指定的状态时（默认是“打开”；默认开启的选项用“关闭”）先弹确认提示（强制阅读几秒），
     * 确认后才真正切换；取消则保持原状。另一个方向的切换不弹提示；勾选过“下次不再提醒”则直接切换。
     */
    private fun bindConfirmSwitch(
        id: Int, key: String, initial: Boolean,
        neverKey: String, title: String, body: CharSequence, confirmText: String,
        readMs: Long = 3000L,
        triggerOn: Boolean = true,
        onChange: ((Boolean) -> Unit)? = null
    ) {
        val sw = findViewById<SwitchCompat>(id)
        var guard = false
        fun setChecked(v: Boolean) { guard = true; sw.isChecked = v; guard = false }
        setChecked(initial)
        sw.setOnCheckedChangeListener { _, checked ->
            if (guard) return@setOnCheckedChangeListener
            if (checked == triggerOn && !ConfirmTipDialog.suppressed(this, neverKey)) {
                setChecked(!checked)
                ConfirmTipDialog.show(this, title, body, confirmText, neverKey, onConfirm = {
                    setChecked(checked)
                    Prefs.setBool(this, key, checked)
                    onChange?.invoke(checked)
                }, readMs = readMs)
            } else {
                Prefs.setBool(this, key, checked)
                onChange?.invoke(checked)
            }
        }
    }

    private fun bindSwitch(id: Int, key: String, initial: Boolean, onChange: ((Boolean) -> Unit)? = null) {
        findViewById<SwitchCompat>(id).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked ->
                Prefs.setBool(this@SettingsActivity, key, checked)
                onChange?.invoke(checked)
            }
        }
    }

    private fun refreshBattery() {
        val pm = getSystemService(PowerManager::class.java)
        batteryStatus.text =
            if (pm.isIgnoringBatteryOptimizations(packageName)) "电池优化：已在白名单（推荐）"
            else "电池优化：未加入白名单，息屏后可能被系统限制"
    }

    private fun checkMode() {
        modeStatus.text = "状态：检测中…"
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                if (Prefs.backendMode(this@SettingsActivity) == Prefs.MODE_ROOT) {
                    val ok = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
                    if (ok) "状态：Root 可用" else "状态：Root 不可用或被拒绝"
                } else {
                    val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                    val granted = running && runCatching {
                        Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
                    }.getOrDefault(false)
                    when {
                        !running -> "状态：Shizuku 未运行"
                        granted -> "状态：Shizuku 已运行 / 已授权"
                        else -> "状态：Shizuku 已运行 / 未授权"
                    }
                }
            }
            modeStatus.text = text
        }
    }

    private suspend fun exportLatestLog(): File? {
        val out = File(cacheDir, "share").apply { mkdirs() }
        // 1) 通过后台服务读取（应用自己没有日志目录的读写权限）
        if (VirtualDisplayManager.ensureBound()) {
            val name = VirtualDisplayManager.listLogs().lastOrNull()
            if (name != null) {
                val f = File(out, name)
                f.outputStream().use { os ->
                    var off = 0L
                    while (true) {
                        val chunk = VirtualDisplayManager.readLog(name, off, 256 * 1024) ?: break
                        if (chunk.isEmpty()) break
                        os.write(chunk)
                        off += chunk.size
                    }
                }
                if (f.length() > 0) return f
            }
        }
        // 2) 兜底：直接读文件
        val local = File(baseDir, "logs").listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
            ?: return null
        return runCatching { local.copyTo(File(out, local.name), overwrite = true) }.getOrNull()
    }

    private fun shareLatestLog() {
        logStatus.text = "正在读取日志…"
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { exportLatestLog() }.getOrNull() }
            if (file == null) {
                logStatus.text = "没有读到日志：请先在主页点“连接后端”（后台服务需要已连接）"
                return@launch
            }
            runCatching {
                val uri = FileProvider.getUriForFile(this@SettingsActivity, "$packageName.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, "分享日志 ${file.name}"))
                logStatus.text = "已读取 ${file.name}（${file.length() / 1024} KB）"
            }.onFailure { logStatus.text = "分享失败：${it.message}" }
        }
    }

    private fun clearLogs() {
        logStatus.text = "正在清理…"
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                if (VirtualDisplayManager.ensureBound()) VirtualDisplayManager.clearLogsRemote()
                else {
                    var c = 0
                    for (sub in listOf("logs", "shots")) {
                        File(baseDir, sub).listFiles()?.forEach { f -> if (f.isFile && f.delete()) c++ }
                    }
                    c
                }
            }
            logStatus.text = "已清理 $n 个文件"
        }
    }
}
