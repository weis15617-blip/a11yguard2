package com.merin.a11yguard2

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon

/**
 * 动态快捷方式发布器。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么用动态快捷方式
 * ══════════════════════════════════════════════════════════════════
 *
 * ColorOS Android 16 实测封死了两条「自动添加桌面图标」的路：
 *   ① requestPinShortcut → 静默失败（ColorOS 12 起收紧）
 *   ② INSTALL_SHORTCUT 广播 → 系统已禁用
 *
 * 剩下的标准机制：**动态快捷方式 + 用户拖拽**。
 *
 *   应用调 setDynamicShortcuts() 注册
 *     → 用户长按 App 图标
 *     → 菜单里出现「解说Max」「天坦读屏」「轮询读屏」…
 *     → 拖到桌面 → 变成独立图标
 *
 * 这是 Android 7.1+ 的标准能力，所有 launcher 都支持，
 * 因为长按图标菜单是系统级 UI，厂商无法禁用。
 *
 * ══════════════════════════════════════════════════════════════════
 * 发布什么
 * ══════════════════════════════════════════════════════════════════
 *
 * 第一个固定是「轮询读屏」（最常用）。
 * 之后是用户已勾选到轮询列表的读屏。
 * 最多 4 个（ColorOS 长按菜单通常显示 4-5 个）。
 */
object ShortcutPublisher {

    /** 最多发布几个（ColorOS 长按菜单空间有限）。 */
    private const val MAX_SHORTCUTS = 4

    /**
     * 刷新动态快捷方式。
     *
     * 调用时机：
     *   · App 启动时
     *   · 轮询列表变化后
     *
     * 在后台线程调用（要遍历服务列表，主线程会卡）。
     */
    fun refresh(ctx: Context) {
        Thread {
            runCatching { doRefresh(ctx.applicationContext) }
                .onFailure { Diag.log("shortcut", "refresh 异常: " + it.message) }
                .onSuccess { Diag.log("shortcut", "refresh 完成") }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    private fun doRefresh(c: Context) {
        val sm = c.getSystemService(ShortcutManager::class.java)
        if (sm == null) {
            Diag.log("shortcut", "ShortcutManager 不可用")
            return
        }
        val max = runCatching { sm.maxShortcutCountPerActivity }.getOrDefault(4)
        Diag.log("shortcut", "doRefresh 开始 max=" + max)
        val limit = minOf(MAX_SHORTCUTS, max)
        if (limit <= 0) return

        val list = mutableListOf<ShortcutInfo>()
        val host = ComponentName(c, MainActivity::class.java)

        // ① 轮询读屏（固定第一个）
        val rotateList = AppSettings.rotateList(c)
        if (rotateList.isNotEmpty()) {
            val intent = Intent(c, ShortcutActivity::class.java).apply {
                putExtra(ShortcutActivity.EXTRA_ROTATE, true)
                // 动态快捷方式必须指定 action，否则启动器可能拒绝
                action = "com.merin.a11yguard2.action.ROTATE"
            }
            list.add(
                ShortcutInfo.Builder(c, "dyn_rotate")
                    .setShortLabel("轮询读屏")
                    .setLongLabel("轮询切换到下一个读屏")
                    .setIcon(Icon.createWithResource(c, R.drawable.ic_launcher))
                    .setIntent(intent)
                    .build()
            )
        }

        // ② 轮询列表里的读屏（最多到 limit）
        val enabled = SvcRepo.enabledComps(c)
        for (comp in rotateList) {
            if (list.size >= limit) break
            val norm = SvcRepo.normalize(comp)
            val label = SvcRepo.labelOf(c, comp)
            val intent = Intent(c, ShortcutActivity::class.java).apply {
                action = "com.merin.a11yguard2.action.TOGGLE"
                putExtra(ShortcutActivity.EXTRA_COMP, comp)
                putExtra(ShortcutActivity.EXTRA_LABEL, label)
            }
            list.add(
                ShortcutInfo.Builder(c, "dyn_" + comKey(norm))
                    .setShortLabel(label.take(8))
                    .setLongLabel(if (norm in enabled) "$label（当前开）" else label)
                    .setIcon(Icon.createWithResource(c, R.drawable.ic_launcher))
                    .setIntent(intent)
                    .build()
            )
        }

        // ③ 如果轮询列表为空，退而发布已开的读屏
        if (list.isEmpty()) {
            val readers = runCatching { SvcRepo.all(c, userOnly = false) }
                .getOrDefault(emptyList())
                .filter { it.label.isNotBlank() && AssistantBridge.isScreenReaderComp(it.comp) }
                .filter { SvcRepo.normalize(it.comp) in enabled }
                .take(limit)

            for (r in readers) {
                val intent = Intent(c, ShortcutActivity::class.java).apply {
                    action = "com.merin.a11yguard2.action.TOGGLE"
                    putExtra(ShortcutActivity.EXTRA_COMP, r.comp)
                    putExtra(ShortcutActivity.EXTRA_LABEL, r.label)
                }
                list.add(
                    ShortcutInfo.Builder(c, "dyn_" + comKey(SvcRepo.normalize(r.comp)))
                        .setShortLabel(r.label.take(8))
                        .setLongLabel(r.label)
                        .setIcon(Icon.createWithResource(c, R.drawable.ic_launcher))
                        .setIntent(intent)
                        .build()
                )
            }
        }

        Diag.log("shortcut", "准备提交 n=" + list.size + " limit=" + limit + " rotate=" + rotateList.size + " enabled=" + enabled.size)
        if (list.isEmpty()) {
            Diag.log("shortcut", "list 为空，跳过")
            return
        }
        val ok = runCatching { sm.setDynamicShortcuts(list) }
            .onFailure { Diag.log("shortcut", "setDynamic 异常: " + it.message) }
            .isSuccess
        Diag.log("shortcut", "setDynamicShortcuts n=" + list.size + " ok=" + ok)
    }

    /** 组件名转成合法的 shortcut id（只保留字母数字）。 */
    private fun comKey(comp: String): String =
        comp.replace(Regex("[^A-Za-z0-9]"), "_").take(40)
}
