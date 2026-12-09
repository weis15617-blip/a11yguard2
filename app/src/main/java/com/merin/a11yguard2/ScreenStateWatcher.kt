package com.merin.a11yguard2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager

/**
 * 屏幕状态监听。
 *
 * ══════════════════════════════════════════════════════════════════
 * 历史
 * ══════════════════════════════════════════════════════════════════
 *
 * v4.0.0 之前这里还负责「锁屏停语音识别、亮屏恢复」。
 * 语音助手模块已整体移除，那段逻辑一并删除。
 *
 * 现在只剩两个职责：
 *   · [isScreenOn]  —— 供手势判定「锁屏时是否响应」
 *   · [start] / [stop] —— 广播注册（保留，给未来锁屏动作留钩子）
 */
object ScreenStateWatcher {

    private var receiver: BroadcastReceiver? = null
    private var appCtx: Context? = null

    /** 开始监听屏幕状态。 */
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (receiver != null) return

        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        Diag.log("screen", "屏幕关闭")
                        Triggers.onScreenOff(c)
                    }

                    Intent.ACTION_SCREEN_ON -> {
                        Diag.log("screen", "屏幕亮起")
                        Triggers.onScreenOn(c)
                    }
                }
            }
        }

        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            // Android 13+ 动态注册非系统广播必须显式声明导出性，
            // 否则抛 SecurityException 被下面的 runCatching 吞掉 →
            // 亮屏/灭屏广播静默失效（锁屏动作全部失灵）。
            // 与本项目 AccessibilityServices / BackTapWatcher 的写法保持一致。
            if (Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                c.registerReceiver(r, filter)
            }
            receiver = r
            Diag.log("screen", "屏幕状态监听已启动")
        }.onFailure {
            Diag.log("screen", "注册失败: ${it.message}")
        }
    }

    /** 停止监听。 */
    fun stop() {
        val r = receiver ?: return
        runCatching { appCtx?.unregisterReceiver(r) }
        receiver = null
        Diag.log("screen", "屏幕状态监听已停止")
    }

    /** 当前屏幕是否亮着。 */
    fun isScreenOn(ctx: Context): Boolean {
        return runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isInteractive
        }.getOrDefault(true)
    }
}
