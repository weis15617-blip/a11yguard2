package com.merin.a11yguard2

import android.app.Application
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全局入口 —— 只为做一件事：**把未捕获异常留下来**。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么必须有这个类（2026-12-09 稳定性体检）
 * ══════════════════════════════════════════════════════════════════
 *
 * 全项目有 60 多处裸 `Thread { ... }`，其中大部分没有 try/catch。
 * 裸线程里抛出的任何异常都会被 ThreadGroup 直接交给默认处理器 →
 * 进程整个退出，**Diag 一行日志都不会写**（异常发生在 log 调用之前，
 * 或者根本没走到 log）。
 *
 * 对盲人用户的后果：
 *   · 读屏突然没声音，用户不知道为什么（没有任何提示）
 *   · 守护进程一起死掉，之后也没有人把它拉回来
 *   · 用户反馈「用着用着就没反应了」，而我们手上没有任何线索
 *     （release 包 run-as 不可用，现场取不到 files/diag.log）
 *
 * 所以这里装一个兜底处理器：
 *   1. 把异常写进独立的 crash.log（**不走 Diag 的锁**，见下面注释）
 *   2. 顺手把异常塞进 Diag（让诊断页能看到）
 *   3. **原样交还给系统默认处理器** —— 绝不吃掉异常。
 *
 * 第 3 点很重要：如果这里把异常吞掉，进程会带着损坏状态继续跑
 * （比如读屏服务已经 unbind、HandlerThread 已经 quit），
 * 表现成「App 活着但完全不管用」，比直接崩溃难排查得多。
 * 我们要的只是「死之前留下遗言」，不是「不死」。
 */
class A11yApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // 早于任何组件初始化 Diag，保证崩溃处理器一定能写盘。
        runCatching { Diag.init(this) }

        installCrashHandler()
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        // 只装一次：多进程各自有自己的 Application 实例，
        // 但同一个进程重复 onCreate 理论上不会发生，这里仍然防一手。
        if (previous is CrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(this, previous))
    }

    /**
     * 崩溃记录器。
     *
     * ══════════════════════════════════════════════════════════════════
     * 为什么不直接用 Diag.log
     * ══════════════════════════════════════════════════════════════════
     *
     * 崩溃的那个线程**可能正持有 Diag 的 lock**（`Diag.log` 里
     * `synchronized(lock)` 内部调用了外部代码的话就会这样），
     * 此时再从同一个线程重入 Diag 是安全的（synchronized 可重入），
     * 但如果是**另一个线程**持有 lock 并卡在磁盘 IO 上，
     * 崩溃处理器就会陪着一起卡死 —— 系统等 10 秒后强杀，
     * 遗言依然没写下来。
     *
     * 所以这里用最原始的方式：直接 appendText，自己的文件，
     * 不碰 Diag 的任何锁。写失败也无所谓（runCatching），不能因为
     * 「记录崩溃」这件事本身再崩一次。
     */
    private class CrashHandler(
        private val app: A11yApp,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {

        override fun uncaughtException(t: Thread, e: Throwable) {
            // ① 先写独立崩溃文件（不受 Diag 锁影响）
            runCatching { writeCrashFile(t, e) }

            // ② 再尽力塞进 Diag（诊断页/导出能看到）
            runCatching {
                Diag.log(
                    "crash",
                    "未捕获异常 thread=${t.name} ${e.javaClass.name}: ${e.message}"
                )
                // 栈只取前若干帧：diag.log 是环形缓冲，塞整个栈会把
                // 有价值的上下文挤掉；完整栈在 crash.log 里。
                e.stackTrace.take(12).forEach { f ->
                    Diag.log("crash", "  at $f")
                }
            }

            // ③ 交还给系统：让进程照常死掉，由 AMS 走正常的
            //    崩溃计数 / 重启策略（我们的 CrashRestartGuard 也依赖它）。
            // 先落成局部变量：Kotlin 不对类属性做智能转换，
            // 直接写 previous.uncaughtException 会编译不过。
            val prev = previous
            if (prev != null && prev !== this) {
                runCatching { prev.uncaughtException(t, e) }
            } else {
                runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
                runCatching { kotlin.system.exitProcess(10) }
            }
        }

        private fun writeCrashFile(t: Thread, e: Throwable) {
            val f = File(app.filesDir, "crash.log")

            // 超过 256KB 就从头清掉，只保最近的内容。
            // 崩溃文件本身不该成为新的内存/磁盘问题源。
            if (f.exists() && f.length() > 256 * 1024L) {
                runCatching { f.writeText("") }
            }

            val sb = StringBuilder()
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            sb.append("═══════════════════════════════════════\n")
            sb.append(fmt.format(Date())).append('\n')
            sb.append("process=").append(app.packageName)
                .append(" pid=").append(android.os.Process.myPid())
                .append(" uptime=").append(SystemClock.elapsedRealtime()).append("ms\n")
            sb.append("thread=").append(t.name)
                .append(" (id=").append(t.id).append(")\n")
            sb.append(e.javaClass.name).append(": ").append(e.message).append('\n')
            // 完整栈：现场排障全靠它，不做截断
            sb.append(android.util.Log.getStackTraceString(e)).append('\n')

            // 顺带记下当时还有没有读屏在跑 —— 判断「用户是不是因此失声」
            // 的第一个问题，没有这条得让用户自己回忆。
            runCatching {
                val comps = SvcRepo.enabledComps(app)
                sb.append("enabledComps=").append(comps.size).append(' ')
                    .append(comps.joinToString(",")).append('\n')
            }

            f.appendText(sb.toString())
        }
    }
}
