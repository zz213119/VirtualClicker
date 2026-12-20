package com.zz213119.virtualclicker.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.CountDownTimer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.zz213119.virtualclicker.R
import com.zz213119.virtualclicker.core.Prefs

/**
 * 应用统一风格的确认提示：大圆角卡片、重点内容标红加粗、强制阅读几秒（默认 3 秒）后才能点按钮、可勾选“下次不再提醒”。
 */
object ConfirmTipDialog {

    /** 把 text 里出现在 [redParts] 的片段标成红色加粗。 */
    fun highlight(activity: Activity, text: String, vararg redParts: String): CharSequence {
        val sb = SpannableStringBuilder(text)
        val red = ContextCompat.getColor(activity, R.color.vc_danger)
        for (part in redParts) {
            var from = 0
            while (true) {
                val i = text.indexOf(part, from)
                if (i < 0) break
                sb.setSpan(ForegroundColorSpan(red), i, i + part.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), i, i + part.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                from = i + part.length
            }
        }
        return sb
    }

    /** 用户选过“下次不再提醒”则返回 true。 */
    fun suppressed(activity: Activity, neverKey: String) = Prefs.getBool(activity, neverKey, false)

    fun show(
        activity: Activity,
        title: String,
        body: CharSequence,
        confirmText: String,
        neverKey: String,
        onConfirm: () -> Unit,
        onCancel: () -> Unit = {},
        readMs: Long = 3000L
    ) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_confirm_tip, null)
        view.findViewById<TextView>(R.id.tipTitle).text = title
        view.findViewById<TextView>(R.id.tipBody).text = body
        val never = view.findViewById<CheckBox>(R.id.tipNever)
        val ok = view.findViewById<Button>(R.id.tipOk)
        val cancel = view.findViewById<Button>(R.id.tipCancel)
        // neverKey 为空 = 不提供“下次不再提醒”（删除类的操作每次都要确认）
        if (neverKey.isEmpty()) never.visibility = View.GONE

        val dlg = Dialog(activity)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(view)
        dlg.setCancelable(false)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        fun remember() {
            if (neverKey.isNotEmpty() && never.isChecked) Prefs.setBool(activity, neverKey, true)
        }
        ok.setOnClickListener { remember(); dlg.dismiss(); onConfirm() }
        cancel.setOnClickListener { dlg.dismiss(); onCancel() }

        ok.isEnabled = false
        cancel.isEnabled = false
        ok.text = confirmText
        dlg.show()
        dlg.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)

        // 强制阅读 readMs 毫秒（默认 3 秒）
        object : CountDownTimer(readMs, 250) {
            override fun onTick(ms: Long) { ok.text = "$confirmText（${(ms + 999) / 1000}）" }
            override fun onFinish() {
                ok.text = confirmText
                ok.isEnabled = true
                cancel.isEnabled = true
            }
        }.start()
    }
}
