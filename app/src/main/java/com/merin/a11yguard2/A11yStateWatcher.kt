package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager

/**
 * 无障碍服务掉线的「零延迟」监听器。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要（2026-12-09 用户反馈「恢复速度慢」）
 * ══════════════════════════════════════════════════════════════════
 *
 * 现有四条恢复路径的最坏延迟：
 *
 *   ① onUnbind 回调         3 秒，但 o-kill(SIGKILL) 时**根本不触发**
 *   ② GuardService 巡检     默认关闭（repairInterval 默认 0，直接 return）
 *   ③ daemon 检查           每 30 秒 → 最坏 30 秒
 *   ④ 闹钟                  90 秒一次 → 最坏 90 秒
 *
 * 也就是说：服务被 o-kill 后，用户最坏要等 30-90 秒。
 * 对「加锁 = 必须一直开着」的语义来说完全不可接受。
 *
 * ──────────────────────────────────────────────────────────────────
 * 本类的解法
 * ──────────────────────────────────────────────────────────────────
 *
 * AccessibilityManager.addAccessibilityStateChangeListener() 会在
 * **无障碍服务集合发生变化时立即回调**（绑定/解绑/启用/禁用）。
 *
 * 这是系统级回调，不依赖我们自己的服务是否活着：
 *   · 服务被 o-kill → 系统解绑 → 立即回调 → 我们马上修
 *   · 不需要轮询，不需要等待
 *
 * 延迟从「30-90 秒」降到「**1-2 秒**」。
 *
 * ──────────────────────────────────────────────────────────────────
 * 谁会持有这个监听器
 * ──────────────────────────────────────────────────────────────────
 *
 * 关键问题：如果监听器由主进程持有，主进程被 o-kill 就一起没了。
 *
 * 所以监听器注册在 **daemon 进程**（:daemon）里：
 *   · daemon 是独立进程，比主进程难被杀
 *   · 它本来就在做 30 秒轮询，现在加上事件驱动，轮询只做兜底
 *   · 主进程被杀时 daemon 仍然活着，能立即收到状态变化并拉起主进程
 */
object A11yStateWatcher {

    private var listener: AccessibilityManager.AccessibilityStateChangeListener? = null
    private var appCtx: Context? = null

    /** 上次修复的时刻，防止短时间内反复触发。 */
    @Volatile
    private var lastRepairAt = 0L

    /**
     * 最小修复间隔。
     *
     * 为什么不是 0：无障碍状态变化会连着触发好几次
     * （系统先解绑再重绑，会有 2-3 次回调），
     * 每次都修会导致反复写 settings → ColorOS 连续弹窗。
     *
     * 1.2 秒足够让系统的连续回调合并成一次修复，
     * 又快到用户感知不到。
     */
    private const val MIN_REPAIR_GAP_MS = 1_200L

    /** 开始监听（幂等）。 */
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (listener != null) return

        runCatching {
            val am = c.getSystemService(AccessibilityManager::class.java) ?: return
            val l = AccessibilityManager.AccessibilityStateChangeListener { enabled ->
                Diag.log("a11ywatch", "无障碍状态变化 enabled=" + enabled)
                onStateChanged(c, enabled)
            }
            am.addAccessibilityStateChangeListener(l)
            listener = l
            Diag.log("a11ywatch", "已注册无障碍状态监听（零延迟恢复通道）")
        }.onFailure {
            Diag.log("a11ywatch", "注册失败：" + it.javaClass.simpleName)
        }
    }

    fun stop() {
        runCatching {
            val c = appCtx ?: return
            val l = listener ?: return
            c.getSystemService(AccessibilityManager::class.java)
                ?.removeAccessibilityStateChangeListener(l)
            listener = null
            Diag.log("a11ywatch", "已注销")
        }
    }

    /**
     * 状态变化时立即检查我们的服务。
     *
     * 注意：enabled=false 是「所有无障碍都关了」，这种情况我们也修不了
     * （用户主动关的），但 enabled=true 时可能只是某个服务掉线，要查。
     */
    private fun onStateChanged(ctx: Context, enabled: Boolean) {
        // 用户彻底关掉无障碍 → 尊重用户意图，不硬拉
        if (!enabled) return

        val now = SystemClock.uptimeMillis()
        if (now - lastRepairAt < MIN_REPAIR_GAP_MS) {
            Diag.log("a11ywatch", "触发过快，跳过（间隔 < " + MIN_REPAIR_GAP_MS + "ms）")
            return
        }
        lastRepairAt = now

        // 在后台线程修，不能阻塞系统回调
        Thread {
            try {
                // 先看我们的服务还在不在
                val missing = runCatching { checkMissing(ctx) }.getOrDefault(emptyList())
                if (missing.isEmpty()) {
                    Diag.log("a11ywatch", "我们的服务都还在，无需修复")
                    return@Thread
                }

                Diag.log(
                    "a11ywatch",
                    "检测到 " + missing.size + " 个服务掉线：" + missing.joinToString(",") +
                        " → 立即修复"
                )

                // 优先走 SelfHeal（它内部会区分 urgent / normal，加锁服务已在 urgent）
                val healed = runCatching { SelfHeal.sync(ctx, "a11y_state_change") }
                    .getOrDefault(0)
                Diag.log("a11ywatch", "SelfHeal 补回 " + healed + " 个")

                // 再查卡死（settings 里有但系统拒绝重绑）
                runCatching {
                    if (StuckServiceRepair.healIfStuck(ctx)) {
                        Diag.log("a11ywatch", "卡死已强制重绑")
                    }
                }

                // 最后拉起主进程的前台服务
                runCatching {
                    val i = android.content.Intent(ctx, GuardService::class.java)
                        .putExtra(Keepalive.EXTRA_CHECK, true)
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        ctx.startForegroundService(i)
                    } else {
                        ctx.startService(i)
                    }
                }
            } catch (t: Throwable) {
                Diag.log("a11ywatch", "修复异常：" + t.javaClass.simpleName)
            }
        }.start()
    }

    /**
     * 检查哪些「应该在」的服务现在不在。
     *
     * 只查加锁服务 + desired_on 打开时的两个核心服务，
     * 不查用户没要求常驻的东西。
     */
    private fun checkMissing(ctx: Context): List<String> {
        val desired = buildList {
            val prefs = SvcRepo.prefs(ctx)
            if (prefs.getBoolean("desired_on", false)) {
                add(GuardA11yService.COMP)
                if (AppSettings.tapDesiredOn(ctx)) add(TapAgentService.COMP)
            }
            if (AppSettings.assistantBridgeOn(ctx)) add(TapAgentService.COMP)
            // 读屏唯一性：其他读屏在跑时，掉线拉活不拉被切走的读屏
            addAll(AppSettings.lockedComps(ctx).filter { ReaderGate.soleGuardOk(ctx, it) })
        }.map { SvcRepo.normalize(it) }.distinct()

        val active = activeComps(ctx)
        return desired.filter { it !in active }
    }

    /** 当前真正绑定的组件集合。 */
    private fun activeComps(ctx: Context): Set<String> = runCatching {
        val am = ctx.getSystemService(AccessibilityManager::class.java)
            ?: return emptySet()
        @Suppress("DEPRECATION")
        val list = am.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        list.mapNotNull { info ->
            val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
            SvcRepo.normalize(si.packageName + "/" + si.name)
        }.toSet()
    }.getOrDefault(emptySet())
}
