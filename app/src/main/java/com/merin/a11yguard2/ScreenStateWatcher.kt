package com.merin.a11yguard2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

/**
 * 屏幕状态监听 —— 锁屏时停止 Vosk 持续识别。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要
 * ══════════════════════════════════════════════════════════════════
 *
 * 持续聆听（Vosk）会一直占用麦克风 + 跑解码。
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
 * 动态注册（不占 Manifest，跟随 App 生命周期）：
 *
 *     ACTION_SCREEN_OFF → VoskRecognizer.stop()
 *     ACTION_SCREEN_ON  → 恢复（如果持续聆听开着）
 *
 * 注意：不监听 ACTION_USER_PRESENT（解锁），因为有些场景
 * 屏幕亮了但还没解锁，那时也不需要识别（比如看锁屏通知）。
 */
object ScreenStateWatcher {

    private var receiver: BroadcastReceiver? = null
    private var appCtx: Context? = null

    /** 是否因为锁屏而停止了 Vosk（用于判断恢复时要不要重启）。 */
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
                        if (VoskRecognizer.listening) {
                            stoppedByLock = true
                            runCatching { VoskRecognizer.stop() }
                            Diag.log("screen", "Vosk 已停止（锁屏省电）")
                        }
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        Diag.log("screen", "屏幕亮起")
                        // 只有「因锁屏而停」且用户开启了持续聆听时才恢复
                        if (stoppedByLock) {
                            stoppedByLock = false
                            if (AppSettings.voiceAlwaysListen(c) &&
                                VoskRecognizer.modelReady(c)
                            ) {
                                Diag.log("screen", "恢复持续聆听")
                                Thread {
                                    runCatching {
                                        if (VoskRecognizer.loadModel(c)) {
                                            VoskRecognizer.start(c)
                                            Diag.log("screen", "Vosk 已恢复")
                                        }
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
