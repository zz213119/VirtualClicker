package com.zz213119.virtualclicker.ui

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * 首页的外层 ScrollView：默认不再“自动滚到获得焦点的控件”。
 *
 * 原因：AI 在操作时会不断刷新下方 AI 助手里的文字 / 状态，每次布局变化，ScrollView 都会为了让有焦点的输入框
 * 保持可见而自己往下滚，用户想看上面的虚拟屏预览时会被一直往下拉。
 *
 * 只在用户刚点到输入框（弹出键盘）的一小段时间内，才允许它自动滚动把输入框带到可见位置。
 */
class HomeScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ScrollView(context, attrs) {

    /** 在这个时间点（uptimeMillis）之前允许自动滚动。 */
    @JvmField
    var allowAutoScrollUntil = 0L

    fun allowAutoScrollFor(ms: Long) {
        allowAutoScrollUntil = SystemClock.uptimeMillis() + ms
    }

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int =
        if (SystemClock.uptimeMillis() < allowAutoScrollUntil) super.computeScrollDeltaToGetChildRectOnScreen(rect) else 0
}
