package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock

/**
 * 读屏冷启动 / 互斥关闭链路里的固定等待。
 *
 * 2026-12-09 稳定性体检：三个裸数字抽成名字。**数值一个都没动**。
 * 这三个值都跟「ColorOS 需要多久才真正释放进程」绑定，改小会误判成「没杀掉」。
 */
private object GateTiming {
    /** force-stop 之后探测进程是否死透的轮询粒度（最多 10 轮 = 1.5 秒）。 */
    const val KILL_POLL_MS = 150L

    /** 软杀（killBackgroundProcesses）之后留给系统回收的时间。 */
    const val SOFT_KILL_SETTLE_MS = 200L

    /** 关掉一个读屏后，等系统把 settings 落库、再看下一轮。 */
    const val CLOSE_SETTLE_MS = 600L
}

/**
 * 读屏唯一性闸门 —— 全局不变式：任何时刻最多一个读屏（主服务）在跑。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要（2026-12-09 用户反馈）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户原话：
 *   「不管在任何一种情况下启动、关闭轮询，都只能保留一个服务，
 *     特别是无障碍读屏软件，它们只能有一个启动」
 *
 * 实测三个叠加漏洞：
 *
 *   ① 互斥关闭被「加锁」拦截：ToggleRouter.toggle 里 LockLogic.denyClose
 *      会拒绝关闭加锁读屏 → 快捷键开天坦、关解说被拒 → 两个并存。
 *      加锁的本意是「防系统杀」，不该凌驾于「用户切换」之上。
 *
 *   ② 守护进程复活刚关掉的读屏：SelfHeal / GuardService / StuckServiceRepair
 *      / A11yStateWatcher 都会把「desired + locked」名单里的读屏拉回来。
 *      用户刚切走，守护几秒后又开回来 → 又是两个。
 *
 *   ③ 伴生服务不分归属：切走天坦后天坦的辅助服务还开着。
 *
 * 解法：一个统一执行点，所有路径都过它。
 *   · 切换路径（switchReader/rotate/App绑定/静默恢复）→ enforce()
 *   · 守护路径（拉活/重绑/补回）→ soleGuardOk() 先判定
 *   · daemon 周期巡检 → sweep() 收敛历史并存
 */
object ReaderGate {

    /**
     * 温进程检测 + 冷启动保证（2026-12-09 二次修正）。
     *
     * 用户反馈①：「切换服务后功能不稳定，必须重启解说才能恢复」。
     * 用户反馈②：「切回来后图片软件不好用，杀死的不够彻底，
     *            软化（软杀）以后没有完全的静止」。
     *
     * 根因（两条叠加）：
     *   ① 存活检测失效：原代码用 getRunningAppProcesses 判断进程
     *     在不在跑 —— targetSdk 24+ 的第三方应用只能看到【自己】
     *     的进程，读屏包永远查不到 → 恒判「没在跑」→ 从来不杀。
     *   ② 软杀不彻底：killBackgroundProcesses 只能杀 cached 态
     *     进程；刚解绑的读屏常还持有前台服务/手势拦截，杀不动，
     *     也没有任何验证。半死进程被原样重绑 = 温重绑。
     *
     * 解法：Shizuku 就绪 → am force-stop 硬杀 + ps 轮询确认
     * 【死透】（连 :xxx 子进程都不剩）；没就绪 → 软杀 + 盲等。
     * 之后 toggle 开启 = 冷启动 = 全新状态。
     *
     * @return 是否采取了杀的动作（调用方等待后再开）
     */
    /**
     * 该包的进程是否还活着（需要 Shizuku 的 shell 身份）。
     *
     * ══════════════════════════════════════════════════════════════════
     * 2026-12-09 关键 bug 修复
     * ══════════════════════════════════════════════════════════════════
     *
     * 原来的写法是 `ps -A | grep -q '^$pkg'`，永远匹配不到 ——
     * `ps -A` 每行以 uid 开头，包名在行尾：
     *
     *   u0_a389  15236  9882  ...  S com.nirenr.talkman
     *
     * 实测对比（设备 192.168.31.204）：
     *   ps -A | grep -q '^com.nirenr.talkman'              → NOMATCH
     *   ps -A -o NAME | grep -qE '^com.nirenr.talkman(:.*)?$' → MATCH
     *
     * 后果：alive 恒 false → killIfStale 在「快路径」判定
     * 「进程没在跑」直接 return，从来没杀过；hardKill 的轮询
     * 也恒判「已死透」，第一轮就返回。这就是用户说的
     * 「杀死的不够彻底，软杀以后没有完全静止」的真正原因。
     */
    private fun pkgAlive(pkg: String): Boolean = runCatching {
        ShizukuProvider.execShell(
            "ps -A -o NAME | grep -qE '^" + pkg + "(:.*)?\$'"
        ) == 0
    }.getOrDefault(false)

    fun killIfStale(ctx: Context, comp: String): Boolean {
        if (!AssistantBridge.isScreenReaderComp(comp)) return false
        // 已启用 → 不是温进程，别动
        if (runCatching { SvcRepo.isEnabled(ctx, comp) }.getOrDefault(false)) return false
        val pkg = SvcRepo.normalize(comp).substringBefore('/')
        if (pkg.isEmpty() || pkg == ctx.packageName) return false

        // 快路径：Shizuku 查到进程真没在跑 → 本来就是冷启动。
        // 查不到（未就绪）不能当成「没在跑」—— 那样又会漏杀，
        // 所以未就绪时直接进 hardKill 走软杀兜底。
        if (ShizukuKeepalive.ready(ctx) && !pkgAlive(pkg)) {
            Diag.log("gate", "killStale $pkg：进程已不在，本来就是冷启动")
            return false
        }

        val dead = hardKill(ctx, pkg)
        Diag.log("gate", "killStale $pkg：force-stop 硬杀，确认死透=$dead")
        return true
    }

    /**
     * 硬杀一个包并确认死透（2026-12-09）。
     *
     * 用户原话：「杀死的不够彻底……软化以后没有完全的静止」。
     * 两种杀法的区别：
     *   · 软杀（killBackgroundProcesses）：建议系统回收 cached
     *     进程；不是 cached 态就杀不动，且无验证。
     *   · 硬杀（am force-stop，shell 身份）：进程族全灭（含
     *     :xxx 子进程）、服务停、状态清零 —— 才是「完全静止」。
     *
     * 死透判定：ps 里再也 grep 不到该包任何进程名（主进程名=包名，
     * 子进程名=包名:xxx，前缀锚定全覆盖）。
     *
     * @return 是否确认死透（软杀路径无法验证，返回 true 但记日志）
     */
    private fun hardKill(ctx: Context, pkg: String): Boolean {
        if (ShizukuKeepalive.ready(ctx)) {
            runCatching { ShizukuProvider.execShell("am force-stop $pkg") }
            for (i in 1..10) {
                SystemClock.sleep(GateTiming.KILL_POLL_MS)
                // 查不到进程 = 死透。注意 pkgAlive 失败(false) 有歧义：
                // 可能是「真没进程」也可能是「execShell 挂了」，
                // 但 am force-stop 之后为 false，按死透处理是可接受的。
                if (!pkgAlive(pkg)) {
                    Diag.log("gate", "hardKill $pkg：第 " + i + " 次探测确认死透")
                    return true
                }
                // 450ms 还没死 → 补一刀
                if (i == 3) runCatching { ShizukuProvider.execShell("am force-stop $pkg") }
            }
            Diag.log("gate", "hardKill $pkg：1.5 秒仍未死透（ROM 拒绝 force-stop？）")
            return false
        }

        // ══ 无 Shizuku：软杀基本无效，如实返回 false ══
        //
        // 实测（ColorOS / Android 16，192.168.31.204）：
        //   读屏解绑后 oom_score_adj 已降到 915（cached 态），
        //   但 `am kill` 之后进程仍在 —— ROM 对读屏有额外保护。
        //   killBackgroundProcesses 是同一套机制，同样杀不动。
        //
        // 所以这里不再 sleep 假装等待、也不再 return true 骗调用方
        // 「已经清干净了」。如实返回 false，由上层决定要不要提示用户
        // 去授权 Shizuku。
        val am = runCatching {
            ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        }.getOrNull()
        runCatching { am?.killBackgroundProcesses(pkg) }
        SystemClock.sleep(GateTiming.SOFT_KILL_SETTLE_MS)
        Diag.log(
            "gate",
            "hardKill $pkg：无 Shizuku 授权（软杀在 ColorOS 上杀不动读屏），" +
                "本次未能冷启动 —— 去「设置 → Shizuku」授权后可彻底解决"
        )
        return false
    }

    /**
     * 强制收敛到「只保留 keep 一个读屏（及其同包伴生）」。
     *
     * - 关闭所有其他已启用的读屏主服务（绕过加锁）
     * - 关闭不属于 keep 包族的所有伴生服务
     * - 多轮验证（ColorOS 有写入竞态，一轮可能关不干净）
     * - 全程绝不关 keep 自己
     *
     * @param keep 要保留的读屏组件（normalize 前后均可）
     */
    fun enforce(ctx: Context, keep: String, source: String) {
        val keepNorm = SvcRepo.normalize(keep)
        val keepPkg = keepNorm.substringBefore('/')

        for (round in 1..3) {
            // ══ 用 enabledComps，不用 all()（2026-12-09 稳定性体检）══
            //
            // 原来每轮都 invalidateAll() + all()，等于每轮重新扫包
            // （78 次 IPC）+ 解码全部图标（44 次 PNG）。3 轮就是 3 遍。
            // 而这个循环只关心「哪些 enabled」——和 all() 里的 enabled
            // 完全同一个数据源（Settings.Secure），换过去语义不变。
            val enabledNow = SvcRepo.enabledComps(ctx)
            val companions = AppSettings.companionList(ctx).map { SvcRepo.normalize(it) }.toSet()

            // 要关的：所有启用的读屏主服务（≠keep 且不同包族）
            //        + 所有启用的伴生服务（包族 ≠ keep 的）
            val toClose = enabledNow.filter { n ->
                if (n == keepNorm) return@filter false
                val pkg = n.substringBefore('/')
                if (pkg == keepPkg) return@filter false   // keep 的伴生保留

                AssistantBridge.isScreenReaderComp(n) || n in companions
            }

            if (toClose.isEmpty()) {
                if (round == 1) {
                    Diag.log("gate", "enforce[$source] 无需关闭，唯一读屏=$keepPkg")
                }
                return
            }

            Diag.log(
                "gate",
                "enforce[$source] 第" + round + "轮 关闭 " + toClose.size +
                    " 个：" + toClose.joinToString(",")
            )
            toClose.forEach { comp ->
                // bypassLock=true：加锁挡不住互斥。
                // 加锁语义变为「防系统杀/防误关」，用户切换时让位。
                val r = ToggleRouter.toggle(ctx, comp, false, bypassLock = true)
                Diag.log("gate", "enforce close $comp -> " + r.logLine())

                // 残留清理由 ToggleRouter.toggle 的关闭成功分支统一做
                // （2026-12-09）：关闭入口有 6 个，只有 toggle 是唯一出口。
                // 这里不再重复 hardKill，避免同一进程被杀两次、
                // 每关一个读屏多等 1.5 秒轮询。
            }

            // 等系统落库再复查
            SystemClock.sleep(GateTiming.CLOSE_SETTLE_MS)
        }
    }

    /**
     * 守护路径（拉活/重绑/补回）能否复活这个读屏。
     *
     * 规则：只读 comp 不是读屏 → 永远可以（守护服务不归这个闸门管）。
     *       comp 是读屏 → 只有当「没有其他读屏在跑」时才允许拉它回来。
     *
     * 这就是不变式的另一半：切换负责「关旧的」，守护负责「别开第二个」。
     * 两边一起，才保证任何时刻最多一个。
     */
    fun soleGuardOk(ctx: Context, comp: String): Boolean {
        if (!AssistantBridge.isScreenReaderComp(comp)) return true
        val meNorm = SvcRepo.normalize(comp)
        val mePkg = meNorm.substringBefore('/')

        // ══ 用 enabledComps，不用 all()（2026-12-09 稳定性体检）══
        //
        // 这里只需要「哪些组件 enabled」，enabledComps 只读一条
        // Settings.Secure 字符串（1 次 IPC + split）。
        // 而 all() 要 78 次 IPC（installed + queried 两个来源）
        // + 44 次 loadIcon PNG 解码。
        //
        // 本函数被 GuardService.repairOne（每条失败重试）、
        // StuckServiceRepair.desiredComps（每次自检）、
        // AccessibilityServices 补回、A11yStateWatcher 状态变化回调调用，
        // 全是高频路径 —— 用 all() 等于每次都在解码几十个图标。
        val others = SvcRepo.enabledComps(ctx)
            .filter { AssistantBridge.isScreenReaderComp(it) }
            .filter { it != meNorm && it.substringBefore('/') != mePkg }
        return others.isEmpty()
    }

    /**
     * daemon 周期巡检：发现 ≥2 个不同包族的读屏并存 → 收敛。
     *
     * 保留优先级：加锁的 > 轮询上次的 > 第一个。
     * 这清理「任何原因」造成的并存（系统竞态、历史脏数据、其他 App 写入）。
     */
    fun sweep(ctx: Context, source: String) {
        // 同 soleGuardOk：只需要「哪些 enabled」，用 enabledComps 而不是 all()。
        // daemon 每 10 秒调一次，用 all() 等于每 10 秒解码 44 个图标。
        val readers = SvcRepo.enabledComps(ctx)
            .filter { AssistantBridge.isScreenReaderComp(it) }

        if (readers.size <= 1) return

        val distinctPkgs = readers.map { it.substringBefore('/') }.distinct()
        if (distinctPkgs.size <= 1) return   // 同一读屏的主+伴生，正常

        val locked = AppSettings.lockedComps(ctx).map { SvcRepo.normalize(it) }
        val rotateLast = SvcRepo.normalize(AppSettings.rotateLast(ctx))

        val keep = readers.firstOrNull { it in locked }
            ?: readers.firstOrNull { it == rotateLast }
            ?: readers.first()

        Diag.log(
            "gate",
            "sweep[$source] 发现 " + distinctPkgs.size + " 个读屏并存，收敛到 " + keep
        )
        enforce(ctx, keep, source)
    }
}
