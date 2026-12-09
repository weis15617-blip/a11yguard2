package com.merin.a11yguard2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 自检闹钟的兜底接收器。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要它（2026-12-07 架构修复）
 * ══════════════════════════════════════════════════════════════════
 *
 * 原来的链路只有一条：
 *
 *   AlarmManager
 *     → PendingIntent.getForegroundService
 *     → startForegroundService(GuardService)
 *
 * 这条链路上有两个系统可能拒绝的点：
 *
 *   ① Android 12+ 的 FGS 启动限制
 *      应用在后台时 startForegroundService 会抛
 *      ForegroundServiceStartNotAllowedException。
 *
 *   ② ColorOS 的 o-kill 杀手
 *      实测 2026-12-07 11:45 被杀后，4.5 小时没有恢复。
 *
 * 一旦 GuardService 起不来，就没有任何人去排下一次闹钟，
 * 而 check_armed_at 仍记着未来时刻 → 永久自锁死。
 *
 * ──────────────────────────────────────────────────────────────────
 * 补救：让闹钟也能走静态广播
 * ──────────────────────────────────────────────────────────────────
 *
 * 静态注册的 BroadcastReceiver 比前台服务容易启动得多：
 *   · 不受 FGS 限制
 *   · 系统会为它短暂拉起进程（几秒），足够做一次设置写入
 *   · 写完之后即使进程又被杀，至少已经把服务"补回"了
 *
 * 所以现在闹钟排两个 PendingIntent：
 *   主通道：getForegroundService → GuardService（正常路径）
 *   备通道：getBroadcast → 本接收器（主通道失败时的兜底）
 *
 * 本接收器做两件事：
 *   ① 直接调 SelfHeal.sync() 把服务写回 enabled_accessibility_services
 *   ② 尝试拉起 GuardService，并重新排闹钟（保持心跳）
 */
class CheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        Diag.init(context)

        val action = intent?.action ?: "unknown"
        Diag.log("checkrx", "收到 $action")

        // 立刻排下一次（不依赖 GuardService 是否起得来）
        //
        // 这是心跳的关键：即使本次修复失败，闹钟链也不能断。
        runCatching { Keepalive.scheduleCheck(context) }

        // 在后台线程做真正的修复（onReceive 只有 10 秒预算）
        val pending = goAsync()
        Thread {
            try {
                // ── ① 先补回服务设置 ──
                //
                // SelfHeal.sync 内部会：
                //   · 按 desired_on / 加锁项算出应启用的服务
                //   · 只补缺失项，不动别的
                //   · 有每日配额限制（ColorOS 每次写都弹窗）
                val restored = runCatching { SelfHeal.sync(context, "checkrx") }.getOrDefault(0)
                Diag.log("checkrx", "SelfHeal 补回 $restored 个")

                // ── ② 再拉起前台服务（让常驻保活恢复）──
                //
                // 这里允许失败：如果系统拒绝，至少 ① 已经把服务设置写回去了，
                // 无障碍服务会被系统重新绑定（这是真正恢复快捷键的途径）。
                runCatching {
                    val i = Intent(context, GuardService::class.java)
                        .putExtra(Keepalive.EXTRA_CHECK, true)
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        context.startForegroundService(i)
                    } else {
                        context.startService(i)
                    }
                    Diag.log("checkrx", "GuardService 拉起成功")
                }.onFailure {
                    Diag.log("checkrx", "GuardService 拉起被拒：" + it.javaClass.simpleName)
                }
            } catch (t: Throwable) {
                Diag.log("checkrx", "兜底自检异常：" + t.javaClass.simpleName)
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }
}
