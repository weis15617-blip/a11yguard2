package com.merin.a11yguard2

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 完整设置备份 / 恢复。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要
 * ══════════════════════════════════════════════════════════════════
 *
 * 原来的「旧数据兼容」只迁移 locked_comps + pinned_pkgs，
 * 而现在的设置远远不止这两项：
 *
 *   · 9 个语音关键词（+ 禁用列表）
 *   · 前置唤醒词
 *   · 持续聆听开关
 *   · 手势选择与各手势的目标服务
 *   · 保活 / 悬浮窗开关
 *   · 加锁 / 置顶
 *   · 更新源、执行方式
 *
 * 换手机、重装、或者配置乱了，都需要把这些一起带走。
 *
 * ══════════════════════════════════════════════════════════════════
 * 格式
 * ══════════════════════════════════════════════════════════════════
 *
 *   {
 *     "app": "a11yguard2",
 *     "version": 340,
 *     "exportedAt": "2026-11-30 08:30:00",
 *     "prefs": {
 *       "voice_keywords": "守护|com...\n点按|com...",
 *       "voice_wake_word": "小护",
 *       ...
 *     }
 *   }
 *
 * 用 JSON 而不是 SharedPreferences 的 XML，因为：
 *   · 人类可读，出问题能手改
 *   · 换版本时容易兼容
 *   · 不会被 XML 转义搞乱
 */
object BackupCodec {

    private const val PREFS_NAME = "a11yguard2"

    /**
     * 导出全部设置。
     *
     * @return JSON 字符串
     */
    fun export(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = JSONObject()
        obj.put("app", "a11yguard2")
        obj.put("version", 340)
        obj.put(
            "exportedAt",
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
                .format(java.util.Date())
        )

        val data = JSONObject()
        runCatching {
            prefs.all.forEach { (k, v) ->
                when (v) {
                    is String -> data.put(k, v)
                    is Boolean -> data.put(k, v)
                    is Int -> data.put(k, v)
                    is Long -> data.put(k, v)
                    is Float -> data.put(k, v.toDouble())
                    is Set<*> -> {
                        // SharedPreferences 的 StringSet → JSON 数组
                        val arr = org.json.JSONArray()
                        v.forEach { if (it is String) arr.put(it) }
                        data.put(k, arr)
                    }
                    else -> { /* 其他类型跳过 */ }
                }
            }
        }
        obj.put("prefs", data)
        return obj.toString(2)
    }

    /**
     * 导入设置。
     *
     * @return Pair(成功?, 说明文字)
     */
    fun import(ctx: Context, json: String): Pair<Boolean, String> {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return false to "内容为空"

        val obj = runCatching { JSONObject(trimmed) }.getOrElse {
            return false to "不是有效的 JSON"
        }

        // 校验来源
        val app = obj.optString("app", "")
        if (app != "a11yguard2") {
            return false to "不是本应用的备份"
        }

        val data = obj.optJSONObject("prefs")
            ?: return false to "备份里没有设置数据"

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ed = prefs.edit()
        var count = 0

        runCatching {
            data.keys().forEach { k ->
                val v = data.get(k)
                when (v) {
                    is String -> { ed.putString(k, v); count++ }
                    is Boolean -> { ed.putBoolean(k, v); count++ }
                    is Int -> { ed.putInt(k, v); count++ }
                    is Long -> { ed.putLong(k, v); count++ }
                    is Double -> { ed.putFloat(k, v.toFloat()); count++ }
                    is org.json.JSONArray -> {
                        // JSON 数组 → StringSet
                        val set = HashSet<String>()
                        for (i in 0 until v.length()) {
                            v.optString(i, "").let { if (it.isNotEmpty()) set.add(it) }
                        }
                        ed.putStringSet(k, set)
                        count++
                    }
                    else -> { /* 跳过 */ }
                }
            }
        }.onFailure {
            return false to "解析失败：${it.message}"
        }

        // 用 commit 确保写入（import 后用户可能马上杀进程）
        val ok = ed.commit()

        // 清缓存，让新配置立刻生效
        runCatching { AppSettings.invalidateKeywordCache() }
        runCatching { AssistantBridge.invalidatePkgCache() }

        val ver = obj.optInt("version", 0)
        val at = obj.optString("exportedAt", "未知")
        return if (ok) {
            true to "已恢复 $count 项设置（版本 $ver，导出于 $at）"
        } else {
            false to "写入失败"
        }
    }

    /** 备份的简短摘要（用于确认对话框）。 */
    fun summary(json: String): String {
        val obj = runCatching { JSONObject(json) }.getOrNull()
            ?: return "无法解析"
        val data = obj.optJSONObject("prefs") ?: return "没有设置数据"
        val ver = obj.optInt("version", 0)
        val at = obj.optString("exportedAt", "未知")
        val kw = data.optString("voice_keywords", "")
        val kwCount = if (kw.isEmpty()) 0 else kw.split("\n").count { it.contains("|") }
        val wake = data.optString("voice_wake_word", "(默认)")
        return buildString {
            appendLine("版本：$ver")
            appendLine("导出时间：$at")
            appendLine("设置项：${data.length()} 个")
            appendLine("关键词：$kwCount 个")
            append("唤醒词：$wake")
        }
    }
}
