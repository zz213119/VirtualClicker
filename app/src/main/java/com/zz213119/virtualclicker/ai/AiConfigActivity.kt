package com.zz213119.virtualclicker.ai

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.zz213119.virtualclicker.R
import com.zz213119.virtualclicker.ui.ConfirmTipDialog

/**
 * AI 配置页（独立页面）：
 * - 多条接口线路，每条线路有格式 / 地址 / 模型 / 多个密钥；
 * - 提问时按从上到下、每条线路内按密钥顺序依次尝试：先用第一个，报错自动换下一个；
 * - 其余通用设置（系统提示词、识图、无人值守、限制、压缩）。
 */
class AiConfigActivity : AppCompatActivity() {

    private class KeyRow(val view: View, val edit: EditText, val original: String)

    private class EpRow(
        val id: String,
        val view: View,
        val title: TextView,
        val name: EditText,
        val format: Spinner,
        val base: EditText,
        val model: EditText,
        val keys: MutableList<KeyRow>,
        val keyContainer: LinearLayout
    )

    private val rows = mutableListOf<EpRow>()
    private lateinit var container: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_config)
        container = findViewById(R.id.aiEndpointContainer)

        findViewById<Button>(R.id.aiCfgBack).setOnClickListener { requestExit() }
        findViewById<Button>(R.id.aiCfgCancel).setOnClickListener { requestExit() }
        // 系统返回键 / 返回手势：有没保存的修改时先问一下
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { requestExit() }
        })
        findViewById<Button>(R.id.aiCfgSave).setOnClickListener { save() }
        findViewById<Button>(R.id.aiAddEndpoint).setOnClickListener {
            val row = addEndpointView(
                AiConfig.Endpoint(
                    "ep" + System.currentTimeMillis(), "", AiConfig.FORMAT_OPENAI, "", "", mutableListOf()
                )
            )
            refreshTitles()
            row.name.requestFocus()
        }

        val eps = AiConfig.endpoints(this)
        if (eps.isEmpty()) {
            addEndpointView(AiConfig.Endpoint("default", "默认配置", AiConfig.FORMAT_OPENAI, "", "", mutableListOf()))
        } else {
            eps.forEach { addEndpointView(it) }
        }
        refreshTitles()

        // 工作模式：模式 1 = 原来的方式，模式 2 = 决策模型模式
        deciderChoice = AiConfig.deciderId(this)
        val dualBtn = findViewById<RadioButton>(R.id.aiAgentDual)
        val dualBox = findViewById<View>(R.id.aiDualBox)
        val isDual = AiConfig.agentMode(this) == AiConfig.AGENT_DUAL
        findViewById<CheckBox>(R.id.aiDualSafety).isChecked = AiConfig.safetyGuard(this)
        findViewById<CheckBox>(R.id.aiDualCheck).isChecked = AiConfig.execCheck(this)
        findViewById<RadioButton>(R.id.aiAgentClassic).isChecked = !isDual
        dualBtn.isChecked = isDual
        dualBox.visibility = if (isDual) View.VISIBLE else View.GONE
        if (isDual) refreshDecider()
        dualBtn.setOnCheckedChangeListener { _, on ->
            dualBox.visibility = if (on) View.VISIBLE else View.GONE
            if (on) refreshDecider()
        }

        findViewById<EditText>(R.id.aiSysPrompt).apply {
            setText(AiConfig.systemPrompt(this@AiConfigActivity))
            // 输入框嵌在整页滚动里：内容超过可见行数时，手指在框里滑动应该滚动框里的文字，而不是整页
            setOnTouchListener { v, ev ->
                if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                    v.parent.requestDisallowInterceptTouchEvent(ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL)
                }
                false
            }
        }
        findViewById<CheckBox>(R.id.aiShot).isChecked = AiConfig.sendScreenshot(this)
        findViewById<CheckBox>(R.id.aiNotify).isChecked = AiConfig.notifyDone(this)
        findViewById<CheckBox>(R.id.aiUnattended).isChecked = AiConfig.unattended(this)
        findViewById<EditText>(R.id.aiMaxActions).setText(AiConfig.maxActions(this).toString())
        findViewById<EditText>(R.id.aiMaxRounds).setText(AiConfig.maxRounds(this).toString())
        findViewById<EditText>(R.id.aiCtxWindow).setText(AiConfig.ctxWindow(this).toString())
        findViewById<EditText>(R.id.aiCompressPct).setText(AiConfig.compressPct(this).toString())
        baseline = snapshot()
    }

    // ---------------- 返回时检查有没有未保存的修改 ----------------
    private var baseline = ""

    /** 把页面上所有可改的内容拼成一个字符串，用来和刚打开时比较。 */
    private fun snapshot(): String {
        val sb = StringBuilder()
        rows.forEach { r ->
            sb.append(r.id).append('|').append(r.name.text).append('|').append(curFormat(r.format)).append('|')
                .append(r.base.text).append('|').append(r.model.text).append('|')
            r.keys.forEach { k -> sb.append(k.edit.text).append('~').append(k.original.hashCode()).append(',') }
            sb.append('\n')
        }
        sb.append(deciderChoice).append('|')
            .append(findViewById<RadioButton>(R.id.aiAgentDual).isChecked).append('|')
            .append(findViewById<CheckBox>(R.id.aiDualSafety).isChecked).append('|')
            .append(findViewById<CheckBox>(R.id.aiDualCheck).isChecked).append('|')
            .append(findViewById<EditText>(R.id.aiSysPrompt).text).append('|')
            .append(findViewById<CheckBox>(R.id.aiShot).isChecked).append('|')
            .append(findViewById<CheckBox>(R.id.aiNotify).isChecked).append('|')
            .append(findViewById<CheckBox>(R.id.aiUnattended).isChecked).append('|')
        for (id in intArrayOf(R.id.aiMaxActions, R.id.aiMaxRounds, R.id.aiCtxWindow, R.id.aiCompressPct)) {
            sb.append(findViewById<EditText>(id).text).append('|')
        }
        return sb.toString()
    }

    private fun requestExit() {
        if (snapshot() == baseline) { finish(); return }
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_unsaved, null)
        view.findViewById<TextView>(R.id.unsavedBody).text = ConfirmTipDialog.highlight(
            this, "你修改了配置，但还没有保存。直接返回的话，这些修改将会丢失。", "还没有保存", "将会丢失"
        )
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(view)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        view.findViewById<Button>(R.id.unsavedStay).setOnClickListener { dlg.dismiss() }
        view.findViewById<Button>(R.id.unsavedDiscard).setOnClickListener { dlg.dismiss(); finish() }
        view.findViewById<Button>(R.id.unsavedSave).setOnClickListener { dlg.dismiss(); save() }
        dlg.show()
        dlg.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private var deciderChoice = ""

    /** 决策模型下拉：第 0 项 = 不使用；其后是当前页面上的各条线路（含还没保存的）。 */
    private fun refreshDecider() {
        val sp = findViewById<Spinner>(R.id.aiDecider)
        val ids = listOf("") + rows.map { it.id }
        val names = listOf("不使用（只用本地规则）") +
            rows.mapIndexed { i, r -> r.name.text.toString().trim().ifBlank { "线路 ${i + 1}" } }
        sp.onItemSelectedListener = null
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        sp.setSelection(ids.indexOf(deciderChoice).coerceAtLeast(0))
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                deciderChoice = ids.getOrElse(pos) { "" }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun refreshTitles() {
        rows.forEachIndexed { i, r ->
            r.title.text = if (i == 0) "线路 1 · 最优先" else "线路 ${i + 1} · 备用"
        }
    }

    private fun curFormat(sp: Spinner) = if (sp.selectedItemPosition == 1) AiConfig.FORMAT_ANTHROPIC else AiConfig.FORMAT_OPENAI

    private fun addEndpointView(ep: AiConfig.Endpoint): EpRow {
        val v = LayoutInflater.from(this).inflate(R.layout.item_ai_endpoint, container, false)
        val title = v.findViewById<TextView>(R.id.epTitle)
        val name = v.findViewById<EditText>(R.id.epName)
        val format = v.findViewById<Spinner>(R.id.epFormat)
        val base = v.findViewById<EditText>(R.id.epBase)
        val actual = v.findViewById<TextView>(R.id.epActual)
        val model = v.findViewById<EditText>(R.id.epModel)
        val keyContainer = v.findViewById<LinearLayout>(R.id.epKeys)

        name.setText(ep.name)
        base.setText(ep.baseUrl)
        model.setText(ep.model)
        format.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("OpenAI 兼容（/chat/completions）", "Anthropic（/v1/messages）")
        )
        format.setSelection(if (ep.format == AiConfig.FORMAT_ANTHROPIC) 1 else 0)

        fun refreshActual() {
            val u = AiConfig.chatUrl(curFormat(format), base.text.toString())
            actual.text = if (u.isEmpty()) "实际请求地址：（未填写）" else "实际请求地址：$u"
        }
        base.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshActual() }
        })
        format.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { refreshActual() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        refreshActual()

        val row = EpRow(ep.id, v, title, name, format, base, model, mutableListOf(), keyContainer)

        // 密钥：至少一行；第一行右边是 ＋（添加更多密钥），后面的行右边是 －（删除这一行）
        val initial = if (ep.keys.isEmpty()) listOf("") else ep.keys
        initial.forEach { addKeyRow(row, it) }

        v.findViewById<Button>(R.id.epList).setOnClickListener {
            val k = row.keys.map { it.edit.text.toString().trim().ifEmpty { it.original } }.firstOrNull { it.isNotEmpty() } ?: ""
            AiConfigDialog.pickModel(this, curFormat(format), base.text.toString(), k) { chosen -> model.setText(chosen) }
        }
        v.findViewById<Button>(R.id.epUp).setOnClickListener { move(row, -1) }
        v.findViewById<Button>(R.id.epDown).setOnClickListener { move(row, +1) }
        v.findViewById<Button>(R.id.epDelete).setOnClickListener {
            ConfirmTipDialog.show(
                this, "删除这条线路",
                ConfirmTipDialog.highlight(this, "确定删除「${name.text.toString().ifBlank { "未命名" }}」吗？它的所有密钥都会一起删除，保存后生效。", "所有密钥都会一起删除"),
                "删除", "tip_ai_delete_endpoint_never", onConfirm = {
                    container.removeView(v)
                    rows.remove(row)
                    refreshTitles()
                }, readMs = 1000L
            )
        }

        container.addView(v)
        rows.add(row)
        return row
    }

    private fun addKeyRow(ep: EpRow, original: String) {
        val v = LayoutInflater.from(this).inflate(R.layout.item_ai_key, ep.keyContainer, false)
        val edit = v.findViewById<EditText>(R.id.keyEdit)
        val btn = v.findViewById<Button>(R.id.keyBtn)
        edit.hint = if (original.isNotBlank()) "已保存（留空则保持不变）" else "API 密钥"
        val kr = KeyRow(v, edit, original)
        val isFirst = ep.keys.isEmpty()
        if (isFirst) {
            btn.text = "＋"
            btn.setOnClickListener {
                addKeyRow(ep, "")
                ep.keys.last().edit.requestFocus()
            }
        } else {
            btn.text = "－"
            btn.setOnClickListener {
                ep.keyContainer.removeView(v)
                ep.keys.remove(kr)
            }
        }
        ep.keyContainer.addView(v)
        ep.keys.add(kr)
    }

    private fun move(row: EpRow, delta: Int) {
        val i = rows.indexOf(row)
        val j = i + delta
        if (i < 0 || j < 0 || j >= rows.size) return
        rows.removeAt(i)
        rows.add(j, row)
        container.removeView(row.view)
        container.addView(row.view, j)
        refreshTitles()
    }

    private fun save() {
        val list = mutableListOf<AiConfig.Endpoint>()
        rows.forEachIndexed { i, r ->
            val keys = mutableListOf<String>()
            for (k in r.keys) {
                val typed = k.edit.text.toString().trim()
                val v = typed.ifEmpty { k.original }
                if (v.isNotBlank()) keys.add(v)
            }
            list.add(
                AiConfig.Endpoint(
                    r.id, r.name.text.toString().trim().ifBlank { "线路 ${i + 1}" },
                    curFormat(r.format), r.base.text.toString().trim(), r.model.text.toString().trim(), keys
                )
            )
        }
        AiConfig.saveEndpoints(this, list)
        val dualOn = findViewById<RadioButton>(R.id.aiAgentDual).isChecked
        AiConfig.saveAgent(
            this, if (dualOn) AiConfig.AGENT_DUAL else AiConfig.AGENT_CLASSIC,
            if (list.any { it.id == deciderChoice }) deciderChoice else "",
            findViewById<CheckBox>(R.id.aiDualSafety).isChecked,
            findViewById<CheckBox>(R.id.aiDualCheck).isChecked
        )
        fun num(id: Int, def: Int) = findViewById<EditText>(id).text.toString().toIntOrNull() ?: def
        AiConfig.saveGeneral(
            this,
            findViewById<EditText>(R.id.aiSysPrompt).text.toString(),
            findViewById<CheckBox>(R.id.aiShot).isChecked,
            num(R.id.aiMaxActions, AiConfig.maxActions(this)),
            num(R.id.aiMaxRounds, AiConfig.maxRounds(this)),
            num(R.id.aiCtxWindow, AiConfig.ctxWindow(this)),
            num(R.id.aiCompressPct, AiConfig.compressPct(this)),
            findViewById<CheckBox>(R.id.aiNotify).isChecked,
            findViewById<CheckBox>(R.id.aiUnattended).isChecked
        )
        Toast.makeText(
            this,
            if (AiConfig.isReady(this)) "已保存（共 ${AiConfig.candidates(this).size} 个可用的接口 / 密钥）" else "已保存，但地址 / 密钥 / 模型还没填全",
            Toast.LENGTH_SHORT
        ).show()
        pendingOnSaved?.invoke()
        pendingOnSaved = null
        finish()
    }

    companion object {
        /** 保存后要回调的动作（调用方通过 AiConfigDialog.show 传入）。 */
        @JvmStatic
        var pendingOnSaved: (() -> Unit)? = null
    }
}
