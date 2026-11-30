package com.merin.a11yguard2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

/**
 * 屏幕状态监听 —— 锁屏时停止语音识别。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要
 * ══════════════════════════════════════════════════════════════════
 *
 * 持续聆听会一直占用麦克风。
 * 但人睡觉时（屏幕关闭 8 小时）完全用不上语音控制。
 *
 * 锁屏时停掉能省：
 *   · CPU：约 8h × 3% ≈ 14 分钟 CPU 时间
 *   · 电量：约 100-200 mAh
 *
 * ══════════════════════════════════════════════════════════════════
 * 实现
 * ══════════════════════════════════════════════════════════════════
 *
 *      ACTION_SCREEN_OFF → VoiceEngine.stop()
 *      ACTION_SCREEN_ON  → VoiceEngine.start()（如果持续聆听开着）
 */
object ScreenStateWatcher {

    private var receiver: BroadcastReceiver? = null
    private var appCtx: Context? = null

    /** 是否因锁屏而停止了识别（用于判断恢复时要不要重启）。 */
    @Volatile
    private var stoppedByLock = false

    /** 开始监听屏幕状态。 */
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (receiver != null) return

        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        Diag.log("screen", "屏幕关闭 → 停止语音识别")
                        if (VoiceEngine.isListening()) {
                            stoppedByLock = true
                            runCatching { VoiceEngine.stop() }
                            Diag.log("screen", "识别已停止（锁屏省电）")
                        }
                    }

                    Intent.ACTION_SCREEN_ON -> {
                        Diag.log("screen", "屏幕亮起")
                        if (stoppedByLock) {
                            stoppedByLock = false
                            if (AppSettings.voiceAlwaysListen(c)) {
                                Diag.log("screen", "恢复持续聆听")
                                Thread {
                                    runCatching {
                                        val ok = VoiceEngine.start(c)
                                        Diag.log("screen", "识别已恢复: $ok")
                                    }
                                }.start()
                            }
                        }
                    }
                }
            }
        }

        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            c.registerReceiver(r, filter)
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
