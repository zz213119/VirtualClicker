package com.zz213119.virtualclicker.ai

import android.app.AlertDialog
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * AI 配置入口：设置页和主页对话框里的“配置”都调用它。配置本身已经改成独立页面 [AiConfigActivity]，
 * 这里只负责打开页面，以及提供“拉取可用模型列表”的选择框。
 */
object AiConfigDialog {
    fun show(context: Context, onSaved: (() -> Unit)? = null) {
        AiConfigActivity.pendingOnSaved = onSaved
        val intent = Intent(context, AiConfigActivity::class.java)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 可用模型列表：从服务商拉取，可搜索、可刷新，点一项就选中。 */
    internal fun pickModel(context: Context, format: String, base: String, key: String, onPick: (String) -> Unit) {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val ui = Handler(Looper.getMainLooper())
        var all: List<String> = emptyList()

        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(px(20), px(12), px(12), 0)
        }
        val title = TextView(context).apply {
            text = "可用模型列表"
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refresh = Button(context).apply {
            text = "刷新"
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
        }
        head.addView(title)
        head.addView(refresh)

        val search = EditText(context).apply {
            hint = "搜索模型"
            setSingleLine(true)
            textSize = 14f
        }
        val count = TextView(context).apply {
            textSize = 12f
            setPadding(px(20), px(6), px(20), px(6))
        }
        val adapter = ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, ArrayList())
        val list = ListView(context).apply {
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(320))
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), 0, px(16), 0)
            addView(search)
            addView(list)
            addView(count)
        }
        fun applyFilter() {
            val q = search.text.toString().trim().lowercase()
            val shown = if (q.isEmpty()) all else all.filter { it.lowercase().contains(q) }
            adapter.clear()
            adapter.addAll(shown)
            adapter.notifyDataSetChanged()
            count.text = "已显示 ${shown.size} 个模型（共 ${all.size} 个）"
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { applyFilter() }
        })
        val dlg = AlertDialog.Builder(context)
            .setCustomTitle(head)
            .setView(body)
            .setNegativeButton("关闭", null)
            .create()
        list.setOnItemClickListener { _, _, pos, _ ->
            adapter.getItem(pos)?.let { onPick(it) }
            dlg.dismiss()
        }
        fun load() {
            count.text = "正在获取模型列表…"
            Thread {
                val r = runCatching { AiModels.fetch(format, base, key) }
                ui.post {
                    r.onSuccess { all = it; applyFilter(); if (it.isEmpty()) count.text = "服务商没有返回模型，可以手动填写" }
                        .onFailure { count.text = "获取失败：${it.message ?: it.javaClass.simpleName}（可以手动填写模型名）" }
                }
            }.start()
        }
        refresh.setOnClickListener { load() }
        dlg.show()
        load()
    }
}
