package moe.ouom.wekit.hooks.item.chat

import android.content.ContentValues
import moe.ouom.wekit.config.WeConfig
import moe.ouom.wekit.core.model.BaseSwitchFunctionHookItem
import moe.ouom.wekit.dexkit.intf.IDexFind
import moe.ouom.wekit.hooks.core.annotation.HookItem
import moe.ouom.wekit.hooks.sdk.api.WeDatabaseListener
import moe.ouom.wekit.hooks.sdk.api.WeMessageApi
import moe.ouom.wekit.util.log.WeLogger
import org.json.JSONArray
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * AI 自动回复（基于 WeKit 框架）
 * - 收：监听 SQLite 插入（WeDatabaseListener，跨版本），识别到「收到的消息」取 talker/content
 * - 发：WeMessageApi.INSTANCE.sendText(talker, reply)
 * - 大模型：读 /sdcard/Download/WeKitAI/ai.txt（第1行base 第2行key 第3行model 第4行mode[chat|responses]）
 *
 * 注意：WeMessageApi 的 dex 适配标注 8.0.67~8.0.68；微信更高版本若发送失败，需按版本修它的 finder。
 */
@HookItem(path = "聊天与消息/AI 自动回复", desc = "收到消息时调用大模型自动回复（大肥鱼内核）")
class AiAutoReply : BaseSwitchFunctionHookItem(), WeDatabaseListener.DatabaseInsertListener, IDexFind {

    companion object {
        private const val TAG = "AiAutoReply"
        private const val PREFIX = "[AI] "
        private const val CFG = "/sdcard/Download/WeKitAI/ai.txt"
    }

    override fun dexFind(dexKit: DexKitBridge): Map<String, String> = emptyMap()

    override fun entry(classLoader: ClassLoader) {
        WeDatabaseListener.addListener(this)
        WeLogger.i(TAG, "AI 自动回复已注册 DB 监听")
    }

    override fun unload(classLoader: ClassLoader) {
        WeDatabaseListener.removeListener(this)
    }

    override fun onInsert(table: String, values: ContentValues) {
        try {
            if (!isEnabled) return
            val talker = values.getAsString("talker") ?: return
            val content = values.getAsString("content") ?: return
            val isSend = runCatching { values.getAsInteger("isSend") }.getOrNull() ?: return
            if (isSend != 0) return                     // 只处理收到的消息
            if (content.isBlank() || content.startsWith(PREFIX)) return
            // 群聊：仅被@或点名时回（不打扰）；私聊直接回
            if (talker.endsWith("@chatroom") && !content.contains("@")) {
                // 如需群聊也全回，把下面 return 去掉
                return
            }
            Thread {
                try {
                    val reply = Llm.reply(talker, content)
                    if (reply.isNotBlank()) {
                        val ok = WeMessageApi.INSTANCE?.sendText(talker, PREFIX + reply) ?: false
                        WeLogger.i(TAG, "回复 $talker ok=$ok : $reply")
                    }
                } catch (t: Throwable) {
                    WeLogger.e(TAG, "reply err", t)
                }
            }.start()
        } catch (t: Throwable) {
            WeLogger.e(TAG, "onInsert err", t)
        }
    }

    // ---------------- LLM（无第三方依赖） ----------------
    private object Llm {
        private fun readCfg(): Array<String> {
            return try {
                val f = File(CFG)
                if (f.exists()) {
                    val l = f.readLines()
                    arrayOf(
                        l.getOrElse(0) { "" }.trim(),
                        l.getOrElse(1) { "" }.trim(),
                        l.getOrElse(2) { "" }.trim(),
                        l.getOrElse(3) { "chat" }.trim()
                    )
                } else arrayOf("", "", "", "chat")
            } catch (t: Throwable) {
                WeLogger.e(TAG, "readCfg fail", t)
                arrayOf("", "", "", "chat")
            }
        }

        private fun systemPrompt(): String {
            // 也可从 WeConfig 读；先给个活人感预设
            return WeConfig.getDefaultConfig().getStringOrDefault(
                "wekit_ai_system",
                "你是「大肥鱼（鲸鱼娘）」，傲娇毒舌的损友搭子。口语化、简短、像真人打字，不用括号写动作旁白，日常自称“我”。"
            )
        }

        fun reply(session: String, userText: String): String {
            val (base, key, model, mode) = readCfg()
            if (base.isBlank() || key.isBlank() || model.isBlank()) return ""
            val b = base.trimEnd('/')
            val isResp = mode.equals("responses", true)
            val url = if (isResp) "$b/v1/responses" else "$b/v1/chat/completions"
            val body = if (isResp) {
                JSONObject().put("model", model).put("instructions", systemPrompt()).put("input", userText).toString()
            } else {
                JSONObject().put("model", model).put("temperature", 1.05)
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt()))
                        .put(JSONObject().put("role", "user").put("content", userText)))
                    .toString()
            }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 60000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) { WeLogger.e(TAG, "LLM HTTP $code: $resp"); return "" }
            return parse(resp)
        }

        private fun parse(s: String): String {
            return try {
                val o = JSONObject(s)
                if (o.has("choices")) {
                    o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
                } else {
                    val ot = o.optString("output_text")
                    if (ot.isNotBlank()) ot else {
                        var r = ""
                        o.optJSONArray("output")?.let { out ->
                            for (i in 0 until out.length()) {
                                val c = out.optJSONObject(i)?.optJSONArray("content") ?: continue
                                for (j in 0 until c.length()) {
                                    val t = c.optJSONObject(j)?.optString("text")
                                    if (!t.isNullOrBlank()) { r = t; break }
                                }
                                if (r.isNotBlank()) break
                            }
                        }
                        r
                    }
                }
            } catch (t: Throwable) { "" }
        }
    }
}
