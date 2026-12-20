package com.zz213119.virtualclicker.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AI 助手的用户配置。服务商、地址、模型都由用户自己填；密钥用 Android Keystore 里的 AES-GCM 加密后才存盘
 * （自己实现，不引入 security-crypto，省得多带几 MB 的依赖）。
 */
object AiConfig {
    const val FORMAT_OPENAI = "openai"
    const val FORMAT_ANTHROPIC = "anthropic"
    const val MODE_FAST = "fast"
    const val MODE_NORMAL = "normal"
    const val MODE_ACCURATE = "accurate"
    /** 工作模式：classic = 原来的方式；dual = 决策模型模式（Freefall 风格：风险闸门 + 小模型判断 + 循环保护）。 */
    const val AGENT_CLASSIC = "classic"
    const val AGENT_DUAL = "dual"

    private const val KEY_ALIAS = "vc_ai_api_key"

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("vc_ai", Context.MODE_PRIVATE)

    /** 一条接口线路：格式、地址、模型和若干个密钥（按顺序使用，出错自动换下一个）。 */
    data class Endpoint(
        var id: String,
        var name: String,
        var format: String,
        var baseUrl: String,
        var model: String,
        var keys: MutableList<String>
    )

    /** 实际发请求用的一个“线路 + 密钥”组合。 */
    data class Candidate(
        val endpointName: String,
        val keyIndex: Int,
        val keyCount: Int,
        val format: String,
        val base: String,
        val model: String,
        val key: String
    ) {
        val label: String get() = if (keyCount > 1) "$endpointName #${keyIndex + 1}" else endpointName
    }

    /** 读取所有线路（密钥已解密，仅在内存里）。第一次读取时把旧版的单个配置迁移成“默认配置”。 */
    fun endpoints(c: Context): MutableList<Endpoint> {
        val s = sp(c)
        val raw = s.getString("endpoints_json", null)
        val out = mutableListOf<Endpoint>()
        if (raw == null) {
            val enc = s.getString("api_key_enc", "") ?: ""
            val base = s.getString("base_url", "") ?: ""
            val model = s.getString("model", "") ?: ""
            if (base.isNotBlank() || model.isNotBlank() || enc.isNotEmpty()) {
                val k = if (enc.isEmpty()) "" else runCatching { decrypt(enc) }.getOrDefault("")
                out.add(
                    Endpoint(
                        "default", "默认配置", s.getString("format", FORMAT_OPENAI) ?: FORMAT_OPENAI,
                        base, model, if (k.isBlank()) mutableListOf() else mutableListOf(k)
                    )
                )
                saveEndpoints(c, out)
            }
            return out
        }
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val keys = mutableListOf<String>()
                val ka = o.optJSONArray("keys")
                if (ka != null) for (j in 0 until ka.length()) {
                    val d = runCatching { decrypt(ka.getString(j)) }.getOrDefault("")
                    if (d.isNotBlank()) keys.add(d)
                }
                out.add(
                    Endpoint(
                        o.optString("id", "ep$i"), o.optString("name", "线路 ${i + 1}"),
                        o.optString("format", FORMAT_OPENAI), o.optString("base_url", ""), o.optString("model", ""), keys
                    )
                )
            }
        }
        return out
    }

    fun saveEndpoints(c: Context, list: List<Endpoint>) {
        val arr = org.json.JSONArray()
        for (e in list) {
            val ka = org.json.JSONArray()
            for (k in e.keys) if (k.isNotBlank()) ka.put(encrypt(k.trim()))
            arr.put(
                org.json.JSONObject()
                    .put("id", e.id).put("name", e.name).put("format", e.format)
                    .put("base_url", e.baseUrl.trim()).put("model", e.model.trim()).put("keys", ka)
            )
        }
        sp(c).edit().putString("endpoints_json", arr.toString()).remove("no_vision").apply()
    }

    /** 按顺序展开成“线路 × 密钥”的候选列表：先用第一个，报错自动换下一个。 */
    fun candidates(c: Context): List<Candidate> {
        val out = mutableListOf<Candidate>()
        for (e in endpoints(c)) {
            val keys = e.keys.filter { it.isNotBlank() }
            keys.forEachIndexed { i, k ->
                out.add(
                    Candidate(
                        e.name.ifBlank { "线路" }, i, keys.size, e.format,
                        e.baseUrl.trim().trimEnd('/'), e.model.trim(), k.trim()
                    )
                )
            }
        }
        return out
    }

    fun agentMode(c: Context): String =
        if (sp(c).getString("agent_mode", AGENT_CLASSIC) == AGENT_DUAL) AGENT_DUAL else AGENT_CLASSIC

    /** 决策模型使用哪条线路（Endpoint.id）；空 = 不用决策模型，只靠本地规则。 */
    fun deciderId(c: Context): String = sp(c).getString("decider_id", "") ?: ""

    /** 模式 2 的安全保护（防注入提示 + 点击前风险闸门 + 循环保护）开关，默认开。 */
    fun safetyGuard(c: Context): Boolean = sp(c).getBoolean("dual_safety", true)

    /** 模式 2 的执行检查（操作后检测画面有没有变化 + 回复结束前判断任务是否做完）开关，默认开。 */
    fun execCheck(c: Context): Boolean = sp(c).getBoolean("dual_check", true)

    fun saveAgent(c: Context, mode: String, deciderId: String, safety: Boolean, check: Boolean) {
        sp(c).edit().putString("agent_mode", mode).putString("decider_id", deciderId)
            .putBoolean("dual_safety", safety).putBoolean("dual_check", check).apply()
    }

    /** 决策模型的候选（该线路的每个密钥，按顺序）。没选或线路已删除则为空。 */
    fun deciderCandidates(c: Context): List<Candidate> {
        val id = deciderId(c)
        if (id.isEmpty()) return emptyList()
        val e = endpoints(c).firstOrNull { it.id == id } ?: return emptyList()
        val keys = e.keys.filter { it.isNotBlank() }
        return keys.mapIndexed { i, k ->
            Candidate(e.name.ifBlank { "线路" }, i, keys.size, e.format, e.baseUrl.trim().trimEnd('/'), e.model.trim(), k.trim())
        }
    }

    fun systemPrompt(c: Context): String = sp(c).getString("system_prompt", "") ?: ""
    fun sendScreenshot(c: Context): Boolean = sp(c).getBoolean("send_screenshot", false)
    /** 单次提问最多执行多少次操作（点击/长按/滑动/等待），防止 AI 失控一直点。 */
    fun maxActions(c: Context): Int = sp(c).getInt("max_actions", 40).coerceIn(0, 100_000)
    /** 单次提问最多连续调用几轮工具（每轮可包含多个操作）。 */
    fun maxRounds(c: Context): Int = sp(c).getInt("max_rounds", 15).coerceIn(0, 10_000)
    /** 模型的上下文窗口（token）。0 = 不自动压缩。 */
    fun ctxWindow(c: Context): Int = sp(c).getInt("ctx_window", 128_000).coerceIn(0, 10_000_000)
    /** 用到窗口的百分之多少时自动压缩（默认 75）。 */
    fun compressPct(c: Context): Int = sp(c).getInt("compress_pct", 75).coerceIn(10, 95)
    /** AI 任务结束/中断时是否发通知（默认开）。 */
    fun notifyDone(c: Context): Boolean = sp(c).getBoolean("notify_done", true)
    /** 无人值守模式：用户不在场，AI 不许中途提问，提问时自动替用户回复“自己决定并继续”。 */
    fun unattended(c: Context): Boolean = sp(c).getBoolean("unattended", false)

    private fun nvKey(base: String, model: String) = base.trim().trimEnd('/') + "|" + model.trim()
    /** 这个“地址+模型”之前被确认过不支持图片输入。 */
    fun noVision(c: Context, base: String, model: String): Boolean =
        sp(c).getStringSet("no_vision", emptySet())?.contains(nvKey(base, model)) == true
    fun markNoVision(c: Context, base: String, model: String) {
        val set = HashSet(sp(c).getStringSet("no_vision", emptySet()) ?: emptySet())
        set.add(nvKey(base, model))
        sp(c).edit().putStringSet("no_vision", set).apply()
    }

    /** 保存与线路无关的通用设置。 */
    fun saveGeneral(
        c: Context, systemPrompt: String, sendScreenshot: Boolean,
        maxActions: Int, maxRounds: Int, ctxWindow: Int, compressPct: Int,
        notifyDone: Boolean, unattended: Boolean
    ) {
        sp(c).edit()
            .remove("no_vision")   // 重新保存配置时清掉“不支持识图”的记录，下次带图时重新试探
            .putString("system_prompt", systemPrompt)
            .putBoolean("send_screenshot", sendScreenshot)
            .putInt("max_actions", maxActions.coerceIn(0, 100_000))
            .putInt("max_rounds", maxRounds.coerceIn(0, 10_000))
            .putInt("ctx_window", ctxWindow.coerceIn(0, 10_000_000))
            .putInt("compress_pct", compressPct.coerceIn(10, 95))
            .putBoolean("notify_done", notifyDone)
            .putBoolean("unattended", unattended)
            .apply()
    }

    private fun hasPath(u: String): Boolean = u.substringAfter("://", u).contains('/')

    /**
     * 实际请求地址：填基础地址会自动补全路径；末尾加 # 表示原样使用（不补全）。
     * OpenAI 兼容：…/v1 → …/v1/chat/completions；Anthropic：…→ …/v1/messages。
     */
    fun chatUrl(format: String, rawBase: String): String {
        val raw = rawBase.trim()
        if (raw.endsWith("#")) return raw.dropLast(1).trim()
        val b = raw.trimEnd('/')
        if (b.isEmpty()) return ""
        return if (format == FORMAT_ANTHROPIC) {
            when {
                b.endsWith("/messages") -> b
                b.endsWith("/v1") -> "$b/messages"
                else -> "$b/v1/messages"
            }
        } else {
            when {
                b.endsWith("/chat/completions") -> b
                hasPath(b) -> "$b/chat/completions"
                else -> "$b/v1/chat/completions"
            }
        }
    }

    /** 拉取可用模型列表的地址（在实际请求地址的基础上把末尾换成 /models）。 */
    fun modelsUrl(format: String, rawBase: String): String {
        val chat = chatUrl(format, rawBase)
        if (chat.isEmpty()) return ""
        val root = chat.replace(Regex("/(chat/completions|messages)$"), "")
        return if (root == chat) "$chat/models" else "$root/models"
    }

    /** 速度 / 准确度模式：快速 = 少读屏少等待；标准；高准确度 = 每步确认、放大读小字、答完自检（更慢更费）。 */
    fun mode(c: Context): String = sp(c).getString("mode", MODE_NORMAL) ?: MODE_NORMAL
    fun setMode(c: Context, m: String) { sp(c).edit().putString("mode", m).apply() }
    fun modeLabel(m: String) = when (m) { MODE_FAST -> "快速"; MODE_ACCURATE -> "高准确度"; else -> "标准" }
    fun nextMode(m: String) = when (m) { MODE_NORMAL -> MODE_FAST; MODE_FAST -> MODE_ACCURATE; else -> MODE_NORMAL }

    fun isReady(c: Context) = candidates(c).any { it.base.isNotBlank() && it.model.isNotBlank() }

    // ---- Keystore AES-GCM ----
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(s: String): String {
        val (ivB64, ctB64) = s.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
    }
}
