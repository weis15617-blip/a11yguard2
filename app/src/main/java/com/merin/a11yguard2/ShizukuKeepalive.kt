package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock
import rikka.shizuku.Shizuku

/**
 * Shizuku 常驻保活 —— 用系统级身份把被杀的进程拉回来。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么 Shizuku 比 AlarmManager 更可靠（2026-12-07）
 * ══════════════════════════════════════════════════════════════════
 *
 * 实测本机状态：
 *
 *   shell  1949  libshizuku.so
 *   shell  1950  shizuku_server      ← 以 uid 2000(shell) 运行
 *
 * shizuku_server 跑在 **shell 用户**下，这是系统级身份，与
 * ColorOS 的 o-kill 杀手处于不同的"权限层"：
 *
 *   · o-kill 针对的是**应用进程**（uid >= 10000 的普通应用）
 *   · shizuku_server 是 uid 2000，不在 o-kill 的目标范围
 *   · 它可以用 `am start-foreground-service` 拉起任何应用，
 *     不受 Android 12+ 的 FGS 后台启动限制
 *
 * 所以：**只要 shizuku_server 活着，就能把我们拉回来。**
 *
 * ══════════════════════════════════════════════════════════════════
 * 做法
 * ══════════════════════════════════════════════════════════════════
 *
 * ① 在 daemon 进程里定期（每 60 秒）检查主进程是否存活
 * ② 如果死了，通过 Shizuku 执行 `am start-foreground-service`
 * ③ 同时用 Shizuku 直接写回 enabled_accessibility_services
 *    （比普通应用写更可靠，不会被 ColorOS 拦）
 *
 * ══════════════════════════════════════════════════════════════════
 * 前提与限制（必须如实说明）
 * ══════════════════════════════════════════════════════════════════
 *
 * · 需要用户在 Shizuku 里授权本应用
 * · Shizuku 本身需要每次重启后用 ADB 重新启动
 *   （除非用无线调试保持）
 * · 未授权时本类全部方法静默返回 false，不影响原有逻辑
 */
object ShizukuKeepalive {

    /** 上次尝试时间，避免高频调用 Shizuku（跨进程，成本不低）。 */
    @Volatile
    private var lastAttemptAt = 0L

    /** 两次尝试最小间隔。 */
    private const val MIN_INTERVAL_MS = 60_000L

    /**
     * Shizuku 当前是否就绪（已安装 + Binder 活着 + 已授权）。
     */
    /**
     * Shizuku 是否可用（Binder 活着 + 已授权，两套 API 都支持）。
     *
     * 委托给 ShizukuProvider.granted() —— 单一实现，避免两处判定不一致。
     *
     * 这一点很重要：之前 ShizukuKeepalive.ready() 和 ShizukuProvider.status()
     * 各写一套逻辑，改了一处另一处还是错的（设置页显示"无权限"但实际能用）。
     */
    fun ready(ctx: Context): Boolean {
        // 直接打 logcat（不走 Diag 文件），便于 adb 现场排查
        fun trace(msg: String) {
            android.util.Log.w("A11Y_SHIZUKU", msg)
        }

        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            trace("pingBinder=false → 服务端未运行，或 Manifest 缺 ShizukuProvider")
            return false
        }

        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        val ok = runCatching { ShizukuProvider().granted(ctx) }.getOrDefault(false)

        trace(
            "pingBinder=true preV11=$preV11 granted=$ok" +
                runCatching {
                    val legacy = ctx.checkSelfPermission(
                        "moe.shizuku.manager.permission.API_V23"
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    " legacyPerm=$legacy"
                }.getOrDefault("")
        )
        return ok
    }

    /**
     * 用 Shizuku 拉起主进程的前台服务。
     *
     * 命令用 `am start-foreground-service`，这是 shell 身份才有的能力 ——
     * 普通应用在后台调这个会被系统拒绝，shell 不会。
     */
    fun reviveMain(ctx: Context): Boolean {
        if (!ready(ctx)) return false

        val now = SystemClock.uptimeMillis()
        if (now - lastAttemptAt < MIN_INTERVAL_MS) return false
        lastAttemptAt = now

        val pkg = ctx.packageName
        val cmd = "am start-foreground-service -n $pkg/.GuardService " +
            "--ez ${Keepalive.EXTRA_CHECK} true"

        val ok = runCatching { ShizukuProvider.execShell(cmd) == 0 }.getOrDefault(false)
        Diag.log(
            "shizuku",
            "reviveMain ok=$ok cmd=$cmd"
        )
        return ok
    }

    /**
     * 用 Shizuku 写回无障碍服务列表。
     *
     * 为什么比普通应用写更可靠：
     *   · 普通应用写 settings 会被 ColorOS 弹窗 + 可能拒绝
     *   · shell 身份写直接生效，不弹窗
     */
    fun forceEnableServices(ctx: Context, comps: List<String>): Boolean {
        if (!ready(ctx)) return false
        if (comps.isEmpty()) return false

        val joined = comps.joinToString(":")

        // 用 Shizuku 执行 settings put。
        //
        // 关键：先清空再写回 —— 清空能让 AccessibilityManagerService
        // 把组件从"崩溃黑名单"(mCrashedServices) 里移除，
        // 否则即使设置里有这个服务，系统也不会重新绑定它。
        val cmd = "settings put secure enabled_accessibility_services '' ; " +
            "sleep 0.2 ; " +
            "settings put secure enabled_accessibility_services '$joined'"

        val ok = runCatching { ShizukuProvider.execShell(cmd) == 0 }.getOrDefault(false)
        Diag.log("shizuku", "forceEnableServices ok=$ok comps=${comps.size}个")
        return ok
    }

    /**
     * 完整保活：拉起服务 + 写回设置。
     *
     * 供 daemon 进程调用。
     */
    fun heal(ctx: Context): Boolean {
        if (!ready(ctx)) {
            Diag.log("shizuku", "未就绪，跳过 Shizuku 保活")
            return false
        }

        // 先写设置（这是恢复快捷键的真正关键）
        val comps = runCatching {
            val prefs = SvcRepo.prefs(ctx)
            buildList {
                if (prefs.getBoolean("desired_on", false)) {
                    add(GuardA11yService.COMP)
                    if (AppSettings.tapDesiredOn(ctx)) add(TapAgentService.COMP)
                }
                if (AppSettings.assistantBridgeOn(ctx)) add(TapAgentService.COMP)
                addAll(AppSettings.lockedComps(ctx))
            }.map { SvcRepo.normalize(it) }.distinct()
        }.getOrDefault(emptyList())

        val wrote = forceEnableServices(ctx, comps)

        // 再拉起服务
        val revived = reviveMain(ctx)

        Diag.log("shizuku", "heal 完成：wrote=$wrote revived=$revived")
        return wrote || revived
    }

    /** 诊断文本。 */
    fun describe(ctx: Context): String = when {
        !ready(ctx) -> "Shizuku 未授权或未运行"
        else -> "Shizuku 就绪（可用系统身份拉起被杀的进程）"
    }
}
