package com.merin.a11yguard2

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.widget.Toast

/**
 * 快捷方式的实际执行者 —— 零窗口组件。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么要单独拆一个 Service
 * ══════════════════════════════════════════════════════════════════
 *
 * 桌面图标必须是 Activity（启动器只 startActivity），
 * 但 Activity 会创建窗口 → 闪屏。
 *
 * 实测对比：
 *   · 纯 settings 切换读屏：Transition 0 次，起始窗口 0 次
 *   · ShortcutActivity 切换：validateStartingWindowTheme + finishTransition
 *
 * 所以让 Activity 只负责「被启动」这一件事，创建后立刻
 * finishAndRemoveTask()，真正的逻辑全在这个 Service 里跑。
 *
 * Service 不创建任何窗口，切换过程和系统原生行为一模一样 ——
 * 视觉上完全不闪。
 *
 * ══════════════════════════════════════════════════════════════════
 * 生命周期
 * ══════════════════════════════════════════════════════════════════
 *
 * started service，onStartCommand 里跑完立刻 stopSelf()。
 * 不需要 bind，不需要前台通知（执行时间 < 1 秒）。
 */
class SwitchService : Service() {

    companion object {
        const val ACTION_RUN = "com.merin.a11yguard2.action.SWITCH_RUN"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val comp = intent.getStringExtra(ShortcutActivity.EXTRA_COMP).orEmpty()
        val label = intent.getStringExtra(ShortcutActivity.EXTRA_LABEL).orEmpty()
            .ifEmpty { "服务" }
        val isRotate = intent.getBooleanExtra(ShortcutActivity.EXTRA_ROTATE, false)

        // 立刻震动（盲人感知，不需要看屏幕）
        runCatching { Triggers.vibrate(this, AppSettings.genVibMs(this)) }

        // 干活放到独立线程，不阻塞 onStartCommand
        Thread {
            runCatching {
                Diag.log("switch", "run rotate=$isRotate comp=$comp label=$label")
                if (isRotate) doRotate() else if (comp.isNotEmpty()) doToggle(comp)
            }.onFailure {
                Diag.log("switch", "执行失败: ${it.message}")
            }.also {
                stopSelf(startId)
            }
        }.start()

        return START_NOT_STICKY
    }

    /** 轮询切换到下一个读屏。 */
    private fun doRotate() {
        val list = AppSettings.rotateList(this)
        if (list.isEmpty()) {
            toastOnMain("请先在服务页勾选轮询的读屏")
            return
        }
        val enabled = SvcRepo.enabledComps(this)
        val cur = list.firstOrNull { SvcRepo.normalize(it) in enabled }
        val idx = if (cur == null) 0 else {
            val i = list.indexOfFirst { SvcRepo.normalize(it) == SvcRepo.normalize(cur!!) }
            if (i < 0) 0 else (i + 1) % list.size
        }
        val nextLabel = SvcRepo.labelOf(this, list[idx])
        toastOnMain("切换到 $nextLabel")
        Triggers.rotateReader(this, "shortcut")
        Diag.log("switch", "rotate -> $nextLabel")
    }

    /** 单个服务的开关（读屏走互斥，其他独立）。 */
    private fun doToggle(comp: String) {
        val isReader = AssistantBridge.isScreenReaderComp(comp)
        val enabled = SvcRepo.isEnabled(this, comp)
        Diag.log("switch", "toggle comp=$comp isReader=$isReader enabled=$enabled")

        if (isReader) {
            if (enabled) {
                toastOnMain("已关闭")
                val r = ToggleRouter.toggle(this, comp, false)
                AppSettings.bumpToggleStat(this, r)
                Diag.log("switch", "close ${r.logLine()}")
            } else {
                toastOnMain("切换到 " + SvcRepo.labelOf(this, comp))
                Triggers.switchReader(this, comp, "shortcut")
            }
        } else {
            toastOnMain(if (!enabled) "已开启" else "已关闭")
            val r = ToggleRouter.toggle(this, comp, !enabled)
            AppSettings.bumpToggleStat(this, r)
            Diag.log("switch", "toggle want=${!enabled} ${r.logLine()}")
        }
    }

    private fun toastOnMain(msg: String) {
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
