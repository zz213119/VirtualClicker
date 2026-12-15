// IVirtualDisplayService.aidl
package com.zz213119.virtualclicker.service;

import android.view.Surface;

// Runs inside the Shizuku UserService process (shell UID).
// Phase 1 scope: create a headless virtual display and launch
// a target app's launcher activity into it.
interface IVirtualDisplayService {

    // Creates a virtual display and returns its displayId, or -1 on failure.
    // "Blind" variant: renders into an internal, unreachable sink — nothing
    // to look at, only useful for input-injection testing.
    int createVirtualDisplay(String name, int width, int height, int dpi);

    // Same as above, but renders into a Surface supplied by the caller (e.g.
    // a SurfaceView's Surface in MainActivity) so the app can show a live
    // preview of whatever is running on the virtual display.
    int createVirtualDisplayWithSurface(String name, int width, int height, int dpi, in Surface surface);

    // Changes the rendering surface without destroying the virtual display.
    // Passing null detaches the current Surface; a later call can reattach one.
    boolean setVirtualDisplaySurface(int displayId, in Surface surface);

    // Resolves packageName's own launcher activity and starts it on displayId.
    boolean launchApp(String packageName, int displayId);

    // Starts an explicit component on displayId (use when resolveLaunchActivity fails
    // or the caller already knows the activity, e.g. from a saved task).
    boolean launchAppExplicit(String packageName, String activityName, int displayId);

    // Releases a display created by this service.
    void releaseVirtualDisplay(int displayId);

    // Sends a single touchscreen tap to the target virtual display.
    boolean tap(int displayId, float x, float y);

    // Sends a long press by holding a touch point for durationMs.
    boolean longPress(int displayId, float x, float y, int durationMs);

    // Sends a touchscreen swipe to the target virtual display.
    boolean swipe(
        int displayId,
        float x1,
        float y1,
        float x2,
        float y2,
        int durationMs
    );

    // Injects a real-time MotionEvent stream into the target display.
    // Used by the interactive fullscreen preview so MOVE events are preserved.
    boolean injectMotionEvent(in android.view.MotionEvent event, int displayId);

    // Captures one frame of the display as a JPEG (scaled so width <= maxWidth,
    // maxWidth <= 0 means original size). Requires the display to have been
    // created with createVirtualDisplay (internal ImageReader sink). If a preview
    // Surface is attached it is swapped out for a moment. Returns null on failure.
    byte[] captureFrame(int displayId, int maxWidth);

    // Returns {width, height} of the virtual display in pixels, or null.
    int[] getDisplaySize(int displayId);

    // Releases every virtual display this service still owns (stale ones left by a
    // previous app process, etc.).
    void releaseAllVirtualDisplays();

    // Log/screenshot access through the backend process: the app itself cannot
    // read or write the log directory (it is created by the shell/root uid).
    void appendLogLine(String section, String body);
    String[] listLogs();
    byte[] readLog(String name, long offset, int maxLen);
    int clearLogs();
    // 删除超过 keepDays 天的日志和截图，返回删除的文件数
    int pruneLogs(int keepDays);
    // 诊断：记录这块虚拟屏上游戏的 Activity 状态、进程状态(是否被冻结)和相关系统事件，用来排查息屏后游戏卡死
    oneway void logGameDiag(int displayId, String tag);
    boolean saveShot(String name, in byte[] data);

    // Power hygiene: the app marks the service busy while a task/script runs and sends a
    // heartbeat; when idle (no task, no preview) the backend auto-closes its displays.
    void setBusy(boolean busy);
    void heartbeat();
    void setIdleCloseMinutes(int minutes);

    // Force-stops the app that was launched onto this virtual display (keeps the display).
    boolean stopLaunchedApp(int displayId);

    // "熄屏挂机": turn only the physical panel off (system stays awake via a wake lock),
    // or restore it. Returns true on success.
    boolean setScreenOffMode(boolean enabled);

    // Whether to hold a per-display screen wake lock for launched virtual displays.
    void setKeepDisplayAwake(boolean enabled);

    // 静音虚拟屏里启动的应用（AppOps PLAY_AUDIO=ignore）；关闭虚拟屏/应用时自动恢复。主屏其它应用的声音不受影响。
    void setMuteVirtualApps(boolean enabled);

    // 输入文字 / 按键（作用于指定虚拟屏里当前获得焦点的输入框）
    boolean inputText(int displayId, String text);          // 仅 ASCII 可打印字符（走 input text）
    // 不经过剪贴板，用 UiAutomation(无障碍接口，由 Shizuku/Root 进程临时连接，不注册无障碍服务) 把文字写进虚拟屏上获得焦点的输入框；失败返回 false，调用方再退回剪贴板粘贴
    boolean setTextByUiAutomation(int displayId, String text);
    boolean pressKey(int displayId, int keyCode);           // 单个按键，如 66=回车 4=返回 67=删除
    boolean pressCombo(int displayId, in int[] keyCodes);   // 组合键，如 Ctrl+V = [113, 50]

    // Called by Shizuku when the UserService is torn down.
    // 虚拟屏运行期间临时把系统深色模式改成“关”，全部虚拟屏释放后恢复原状态。
    // 原因：手动控制时焦点在主屏和虚拟屏之间切换，系统全局配置（含深色模式）跟着跳，微信等没声明处理该变化的应用会被系统重启（整屏黑一下）。
    void setForceLightMode(boolean enabled);

    void destroy();
}
