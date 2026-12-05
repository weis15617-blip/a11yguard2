package com.merin.a11yguard2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * 桌面快捷方式的执行入口（BroadcastReceiver 版）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么不用 Activity
 * ══════════════════════════════════════════════════════════════════
 *
 * 原实现用 ShortcutActivity + Theme.Translucent。即使用透明主题，
 * 仍会走窗口创建/销毁流程 —— Android 12+ 还会先闪一下 splash screen。
 * 用户实测：「点击开启关闭的时候，屏幕黑屏闪屏比较明显」。
 *
 * BroadcastReceiver 完全不创建窗口，零动画、零闪烁。
 *
 * ══════════════════════════════════════════════════════════════════
 * 行为（与 App 内点服务卡片一致）
 * ══════════════════════════════════════════════════════════════════
 *
 *   当前开 A，点 A 图标 → 关 A
 *   当前开 A，点 B 图标 → 关 A 开 B（读屏互斥）
 *   无读屏运行，点 B 图标 → 开 B
 *   非读屏服务 → 独立开关
 */
class ShortcutReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TOGGLE = "com.merin.a11yguard2.SHORTCUT_TOGGLE"
        const val EXTRA_COMP = "comp"
        const val EXTRA_LABEL = "label"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val comp = intent.getStringExtra(EXTRA_COMP).orEmpty()
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().ifEmpty { "服务" }
        if (comp.isEmpty()) {
            Diag.log("shortcut", "空组件，忽略")
            return
        }

        val pkg = comp.substringBefore('/')
        val isReader = AssistantBridge.isScreenReaderComp(comp)
        val enabled = SvcRepo.isEnabled(context, comp)

        Diag.log("shortcut", "tap comp=$comp isReader=$isReader enabled=$enabled")

        // 震动先给立即可感知的反馈（盲人用户看不到 Toast）
        runCatching { Triggers.vibrate(context, AppSettings.genVibMs(context)) }

        if (isReader) {
            if (enabled) {
                // 已开 → 直接关
                Thread {
                    val r = ToggleRouter.toggle(context, comp, false)
                    AppSettings.bumpToggleStat(context, r)
                    Diag.log("shortcut", "close $comp ${r.logLine()}")
                }.start()
                toast(context, "$label 已关闭")
            } else {
                // 未开 → 互斥切换（关别的、开这个）
                Triggers.switchReader(context, comp, "shortcut")
                toast(context, "切换到 $label")
            }
        } else {
            Thread {
                val r = ToggleRouter.toggle(context, comp, !enabled)
                AppSettings.bumpToggleStat(context, r)
                Diag.log("shortcut", "toggle $comp want=${!enabled} ${r.logLine()}")
            }.start()
            toast(context, "$label " + if (!enabled) "已开启" else "已关闭")
        }
    }

    private fun toast(context: Context, s: String) {
        runCatching { Toast.makeText(context, s, Toast.LENGTH_SHORT).show() }
    }
}
