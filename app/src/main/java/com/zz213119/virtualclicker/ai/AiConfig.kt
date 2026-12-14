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

    private const val KEY_ALIAS = "vc_ai_api_key"

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("vc_ai", Context.MODE_PRIVATE)

    fun format(c: Context): String = sp(c).getString("format", FORMAT_OPENAI) ?: FORMAT_OPENAI
    fun baseUrl(c: Context): String = sp(c).getString("base_url", "") ?: ""
    fun model(c: Context): String = sp(c).getString("model", "") ?: ""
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

    fun save(
        c: Context, format: String, baseUrl: String, model: String,
        systemPrompt: String, sendScreenshot: Boolean,
        maxActions: Int = maxActions(c), maxRounds: Int = maxRounds(c),
        ctxWindow: Int = ctxWindow(c), compressPct: Int = compressPct(c), notifyDone: Boolean = notifyDone(c),
        unattended: Boolean = unattended(c)
    ) {
        sp(c).edit()
            .remove("no_vision")   // 重新保存配置时清掉“不支持识图”的记录，下次带图时重新试探
            .putString("format", format)
            .putString("base_url", baseUrl.trim())
            .putString("model", model.trim())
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

    fun hasApiKey(c: Context) = !sp(c).getString("api_key_enc", "").isNullOrEmpty()

    fun isReady(c: Context) =
        baseUrl(c).isNotBlank() && model(c).isNotBlank() && hasApiKey(c)

    fun setApiKey(c: Context, key: String) {
        val enc = if (key.isBlank()) "" else encrypt(key.trim())
        sp(c).edit().putString("api_key_enc", enc).apply()
    }

    fun apiKey(c: Context): String {
        val s = sp(c).getString("api_key_enc", "") ?: ""
        if (s.isEmpty()) return ""
        return runCatching { decrypt(s) }.getOrDefault("")
    }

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
