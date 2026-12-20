package com.zz213119.virtualclicker.core

import android.content.Context

/** 设置页的所有选项，都存在 SharedPreferences 里。 */
object Prefs {
    const val MODE_SHIZUKU = "shizuku"
    const val MODE_ROOT = "root"

    private fun sp(c: Context) =
        c.applicationContext.getSharedPreferences("vc_prefs", Context.MODE_PRIVATE)

    fun backendMode(c: Context): String =
        sp(c).getString("backend_mode", MODE_SHIZUKU) ?: MODE_SHIZUKU

    fun setBackendMode(c: Context, mode: String) =
        sp(c).edit().putString("backend_mode", mode).apply()

    // ---- 任务参数 ----
    fun hammerPeriodMs(c: Context): Long = sp(c).getLong("hammer_period_ms", 800L).coerceIn(200L, 5000L)
    fun maxLoops(c: Context): Int = sp(c).getInt("max_loops", 60).coerceIn(1, 1000)
    fun staminaStop(c: Context): Int = sp(c).getInt("stamina_stop", 0).coerceIn(0, 9999)
    fun saveTaskParams(c: Context, hammerMs: Long, loops: Int, stamina: Int) =
        sp(c).edit()
            .putLong("hammer_period_ms", hammerMs.coerceIn(200L, 5000L))
            .putInt("max_loops", loops.coerceIn(1, 1000))
            .putInt("stamina_stop", stamina.coerceIn(0, 9999))
            .apply()

    // ---- 开关 ----
    fun notifyEnabled(c: Context) = sp(c).getBoolean("notify", true)
    fun cpuWakeLock(c: Context) = sp(c).getBoolean("cpu_wakelock", true)
    fun keepDisplayAwake(c: Context) = sp(c).getBoolean("keep_display_awake", true)
    /** 虚拟屏启动应用时静音该应用（只影响虚拟屏里的应用，主屏其它应用声音正常）。默认关闭。 */
    fun muteVirtualApps(c: Context) = sp(c).getBoolean("mute_virtual_apps", false)
    /** 虚拟屏运行期间临时关闭系统深色模式（结束后自动恢复），避免微信等应用在点击后被系统重启、整屏黑一下。默认开启。 */
    fun forceLightWhileRunning(c: Context) = sp(c).getBoolean("force_light_while_running", true)
    fun idleCloseMinutes(c: Context): Int = sp(c).getInt("idle_close_min", 10).coerceIn(0, 720)
    fun setIdleCloseMinutes(c: Context, m: Int) = sp(c).edit().putInt("idle_close_min", m.coerceIn(0, 720)).apply()
    fun oneClickMode(c: Context) = sp(c).getBoolean("one_click_mode", false)
    /** 一键开刷用哪个游戏：false = 云异环（默认），true = 本地「异环」（没有登录/排队，但仍要加载） */
    fun oneClickNative(c: Context) = sp(c).getBoolean("one_click_native", false)
    fun oneClickPackage(c: Context): String =
        if (oneClickNative(c)) "com.hottagames.yh.laohu" else "com.pwrd.cloud.yh.laohu"
    fun autoQuitGame(c: Context) = sp(c).getBoolean("auto_quit_game", false)
    fun autoScreenOff(c: Context) = sp(c).getBoolean("auto_screen_off", false)
    /** AI 助手（实验）：默认关闭。开启后主页虚拟屏下方出现对话框，只读取虚拟屏内的应用。 */
    fun aiEnabled(c: Context) = sp(c).getBoolean("ai_enabled", false)
    /** 允许 AI 操作虚拟屏（点击/长按/滑动）：单独的开关，默认关闭；关闭时 AI 只能读取画面文字。 */
    fun aiControl(c: Context) = sp(c).getBoolean("ai_control", false)

    /** 手动控制全屏里，左上角的“取点坐标 / 录制路线 / 试跑路线”三个按钮是否被隐藏（记住上次的选择）。 */
    /** 设置里的总开关：打开后手动控制里左上角三个按钮和“隐藏按钮”小按钮都彻底不显示，默认关闭。 */
    fun manualBarAlwaysHidden(c: Context) = sp(c).getBoolean("manual_bar_always_hidden", false)

    fun manualBarHidden(c: Context) = sp(c).getBoolean("manual_bar_hidden", false)

    fun setManualBarHidden(c: Context, hidden: Boolean) {
        sp(c).edit().putBoolean("manual_bar_hidden", hidden).apply()
    }
    /** 只保留最近 7 天的日志和截图（自动删除更早的）。默认关闭。 */
    /** 一键开刷进店后，如果录制过进店路线就原样回放（默认关，默认走固定路线）。 */
    fun useInsideRoute(c: Context) = sp(c).getBoolean("use_inside_route", false)
    fun keepLogs7Days(c: Context) = sp(c).getBoolean("keep_logs_7d", false)
    fun showDebugTools(c: Context) = sp(c).getBoolean("show_debug_tools", false)

    fun getBool(c: Context, key: String, def: Boolean = false): Boolean = sp(c).getBoolean(key, def)

    fun setBool(c: Context, key: String, value: Boolean) =
        sp(c).edit().putBoolean(key, value).apply()
}
