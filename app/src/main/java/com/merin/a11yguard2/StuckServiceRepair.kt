package com.merin.a11yguard2

import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 服务卡死检测与强制重绑。
 *
 * ══════════════════════════════════════════════════════════════════
 * 解决什么问题
 * ══════════════════════════════════════════════════════════════════
 *
 * 实测场景（2026-12-06，ColorOS / Android 16，OnePlus PJE110）：
 *
 *   用户反馈：「无障碍守护各种功能都不能用了，敲击背面摇一摇都没反应，
 *              必须手动点图标才管用」
 *
 *   ADB 诊断结果：
 *     ApplicationExitInfo:
 *       reason=13 (OTHER KILLS BY SYSTEM)  o-kill(72)      ← OPPO OOM 杀手
 *       reason=13  Cached(nirvana)[(fg-service)]           ← 前台服务也被降级
 *       共 5 次，无一次 reason=1(CRASH)
 *
 *     dumpsys accessibility:
 *       Enabled services: {GuardA11yService}, {TapAgentService}, ...
 *       Crashed services: {GuardA11yService}, {TapAgentService}, ...  ← 全被标记
 *
 *     Bound services: （空）
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么现有的 SelfHeal 修不了
 * ══════════════════════════════════════════════════════════════════
 *
 * SelfHeal.sync() 的逻辑是：
 *
 *     val want = desired.filter { comp -> !rawNow.contains(comp) }
 *     if (want.isEmpty()) return 0      // ← 这里直接返回了
 *
 * 它只看「settings 字符串里有没有这个组件」。
 * 而卡死场景下**字符串还在**，只是系统把它标记为 Crashed 并拒绝重新绑定。
 * 所以 SelfHeal 判定「无需补回」，永久卡死。
 *
 * ══════════════════════════════════════════════════════════════════
 * 修复手段
 * ══════════════════════════════════════════════════════════════════
 *
 * 手工验证有效的方法：**先清空 settings，再写回**。
 *
 *     adb shell settings put secure enabled_accessibility_services ''
 *     adb shell settings put secure enabled_accessibility_services '<原值>'
 *
 * 清空会让 AccessibilityManagerService 把该组件从未绑定列表里移除，
 * 连同 Crashed 标记一起清掉；写回则触发全新绑定。
 *
 * 本类把这套流程自动化，并加三道保险：
 *
 *   ① **只在确认卡死时才动手**（避免 ColorOS 频繁弹「检测到无障碍权限」）
 *   ② **每日配额**（沿用 SelfHeal 的思路，防止反复弹窗骚扰）
 *   ③ **清空窗口极短**（清空到写回之间 < 300ms，避免读屏在中间丢服务）
 */
object StuckServiceRepair {

    /** 清空后到写回之间的等待时间。够系统感知变化，又不至于让读屏丢服务太久。 */
    private const val CLEAR_HOLD_MS = 250L

    /** 两次强制重绑的最小间隔，防止连续触发。 */
    private const val REBIND_COOLDOWN_MS = 10 * 60 * 1000L

    /**
     * 重绑后等系统把服务真正绑起来、再回读结果的时间
     * （2026-12-09 稳定性体检抽出，**数值未动**）。
     *
     * 2 秒不是随手写的：写回 settings 之后系统要重新解析无障碍列表、
     * 拉起读屏进程、等 AccessibilityService.onServiceConnected 回调，
     * 冷启动实测 1-2 秒。短了会把「刚绑上」误记成「没绑上」，
     * 于是日志里永远显示新增 0 个。
     */
    private const val REBIND_VERIFY_DELAY_MS = 2_000L

    /**
     * 加锁服务的重绑冷却（只防抖，不做节流）。
     *
     * 用户反馈：「加了锁以后崩溃以后保护的时间有点长，拉活速度慢」
     *
     * 加锁 = 用户明确要求「必须一直开着」。
     * 它被系统关掉后等 10 分钟（甚至等到明天配额刷新）是完全不可接受的。
     *
     * 20 秒只用于防止「连续触发导致反复写 settings」，
     * 足够让一次重绑完成并观察结果。
     */
    private const val REBIND_COOLDOWN_LOCKED_MS = 20_000L

    private const val PREF_LAST_REBIND = "stuck_rebind_at"
    private const val PREF_REBIND_DAY = "stuck_rebind_day"
    private const val PREF_REBIND_COUNT = "stuck_rebind_count"

    /** 卡死判定结果。 */
    data class Diagnosis(
        val stuck: Boolean,
        val reason: String,
        /** settings 字符串里存在的组件 */
        val inSettings: List<String>,
        /** 真正绑定到进程的组件 */
        val bound: List<String>,
        /** 卡住（在 settings 里但未绑定）的组件 */
        val stuckComps: List<String>,
    )

    // ══════════════════════════════════════════════════════════════
    // 判定
    // ══════════════════════════════════════════════════════════════

    /**
     * 检查某个无障碍服务是否卡死。
     *
     * 判定条件（必须同时满足）：
     *   ① settings 字符串里有这个组件（说明用户/我们启用过）
     *   ② 该服务当前没有绑定（instance == null 或 dumpsys 里没有）
     *   ③ 已过「启动宽限期」（刚启动时服务还没绑上是正常的）
     *
     * @param comp  组件全名，如 com.merin.a11yguard2/com.merin.a11yguard2.GuardA11yService
     * @param instanceAlive 该服务当前是否有活实例
     * @param graceMs 启动宽限期，这段时间内不判定为卡死
     */
    fun isStuck(
        ctx: Context,
        comp: String,
        instanceAlive: Boolean,
        // 2026-12-09：15 秒 → 8 秒。开机后无障碍绑定实测 3-6 秒完成，
    // 15 秒的宽限期让「刚启动就崩」的情况白等 10 秒。
    graceMs: Long = 8_000L,
    ): Boolean {
        if (instanceAlive) return false

        val raw = rawSetting(ctx)
        if (!SvcRepo.isInSettings(raw, comp)) return false   // 根本没启用，不算卡死

        // 启动宽限期：刚开机/刚重启 App 时服务还没绑上是正常的
        val sinceBoot = android.os.SystemClock.elapsedRealtime()
        if (sinceBoot < graceMs) return false

        // 再确认一次：真的没绑定
        return !isBoundNow(ctx, comp)
    }

    /**
     * 诊断全部目标服务的状态。
     *
     * 给「诊断页」和「自检」共用。
     */
    fun diagnose(ctx: Context): Diagnosis {
        val raw = rawSetting(ctx)
        val desired = desiredComps(ctx)
        val bound = boundComponents(ctx)

        val inSettings = desired.filter { SvcRepo.isInSettings(raw, it) }
        val boundList = desired.filter { bound.contains(SvcRepo.normalize(it)) }
        val stuck = inSettings - boundList.toSet()

        val lockedInStuck = hasLockedComp(ctx, stuck)
        val stuckNow = stuck.isNotEmpty() && canRebindNow(ctx, lockedInStuck)
        return Diagnosis(
            stuck = stuckNow,
            reason = when {
                inSettings.isEmpty() -> "全部未启用"
                stuck.isEmpty() -> "全部已绑定，正常"
                !canRebindNow(ctx, lockedInStuck) ->
                    if (lockedInStuck) "检测到 ${stuck.size} 个未绑定，重绑冷却中"
                    else "检测到 ${stuck.size} 个未绑定，但今日配额已用完"
                lockedInStuck -> "检测到 ${stuck.size} 个卡死（含加锁服务，立即修复）"
                else -> "检测到 ${stuck.size} 个卡死（在设置里但未绑定）"
            },
            inSettings = inSettings,
            bound = boundList,
            stuckComps = stuck.toList(),
        )
    }

    // ══════════════════════════════════════════════════════════════
    // 修复
    // ══════════════════════════════════════════════════════════════

    /**
     * 强制重绑：清空 settings 再写回。
     *
     * 这是手工验证有效的唯一手段。返回是否执行了重绑。
     *
     * @param force 跳过冷却与配额检查（用户在诊断页手动点「立即修复」时用）
     */
    fun forceRebind(ctx: Context, reason: String, force: Boolean = false): Boolean {
        val raw = rawSetting(ctx)
        if (raw.isBlank()) {
            Diag.log("stuck", "reason=$reason settings 为空，不需要重绑")
            return false
        }

        if (!force) {
            // 判断当前未绑定的组件里有没有加锁的
            val desired0 = desiredComps(ctx)
            val bound0 = boundComponents(ctx)
            val stuck0 = desired0.filter {
                SvcRepo.isInSettings(raw, it) && !bound0.contains(SvcRepo.normalize(it))
            }
            val lockedInStuck = hasLockedComp(ctx, stuck0)
            if (!canRebindNow(ctx, lockedInStuck)) {
                Diag.log(
                    "stuck",
                    "reason=$reason 冷却中或今日配额已用完，跳过（加锁=" + lockedInStuck + "）"
                )
                return false
            }
        }

        val before = boundComponents(ctx)
        Diag.log("stuck", "reason=$reason 开始强制重绑，重绑前已绑定 ${before.size} 个")

        // ── 写回同一份值，只是中间插一次清空 ──
        //
        // 不能直接 putString(raw) —— 值没变时系统可能忽略这次写入。
        // 必须先清空（触发一次状态变更），再写回。
        var ok = false
        ok = runCatching {
            Settings.Secure.putString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ""
            )
            true
        }.getOrDefault(false)

        if (!ok) {
            Diag.log("stuck", "reason=$reason 清空失败（可能没有 WRITE_SECURE_SETTINGS）")
            return false
        }

        // 极短等待：让系统感知清空，又不能太久（读屏会短暂丢服务）
        runCatching { Thread.sleep(CLEAR_HOLD_MS) }

        ok = runCatching {
            Settings.Secure.putString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                raw
            )
            true
        }.getOrDefault(false)

        if (!ok) {
            Diag.log("stuck", "reason=$reason 写回失败，服务可能全部丢失！紧急恢复中")
            // 紧急恢复：至少把主服务写回去
            runCatching {
                Settings.Secure.putString(
                    ctx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    desiredComps(ctx).joinToString(":")
                )
            }
            return false
        }

        markRebind(ctx)

        // 后台确认结果
        Thread {
            runCatching {
                Thread.sleep(REBIND_VERIFY_DELAY_MS)
                val after = boundComponents(ctx)
                val gained = after - before
                Diag.log(
                    "stuck",
                    "reason=$reason 重绑完成：绑定 ${before.size} -> ${after.size}，新增 ${gained.size}"
                )
            }
        }.start()

        return true
    }

    /**
     * 智能修复：只在「确实卡死」且「配额允许」时才动手。
     *
     * 这是自检流程应该调用的入口。
     */
    fun healIfStuck(ctx: Context): Boolean {
        val d = diagnose(ctx)
        if (!d.stuck) {
            Diag.log("stuck", "无需修复：${d.reason}")
            return false
        }
        Diag.log("stuck", "确认卡死：${d.stuckComps.size} 个，开始修复")
        return forceRebind(ctx, "auto_${d.stuckComps.size}stuck")
    }

    // ══════════════════════════════════════════════════════════════
    // 查询系统状态
    // ══════════════════════════════════════════════════════════════

    /** 当前 settings 原始值。 */
    fun rawSetting(ctx: Context): String = runCatching {
        Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
    }.getOrNull().orEmpty()

    /**
     * 当前真正绑定到进程的组件集合。
     *
     * 用 AccessibilityManager 的公开 API，不需要 root。
     * 返回归一化后的组件名。
     */
    fun boundComponents(ctx: Context): Set<String> {
        return runCatching {
            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? android.view.accessibility.AccessibilityManager ?: return emptySet()
            @Suppress("DEPRECATION")
            val list = am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            list.mapNotNull { info ->
                val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
                SvcRepo.normalize("${si.packageName}/${si.name}")
            }.toSet()
        }.getOrDefault(emptySet())
    }

    /** 某个组件当前是否真的绑定了。 */
    fun isBoundNow(ctx: Context, comp: String): Boolean =
        boundComponents(ctx).contains(SvcRepo.normalize(comp))

    /** 用户意图启用的组件列表（与 SelfHeal 保持一致）。 */
    private fun desiredComps(ctx: Context): List<String> {
        val prefs = SvcRepo.prefs(ctx)
        val locked = AppSettings.lockedComps(ctx)
        return buildList {
            if (prefs.getBoolean("desired_on", false)) {
                add(GuardA11yService.COMP)
                if (AppSettings.tapDesiredOn(ctx)) add(TapAgentService.COMP)
            }
            if (AppSettings.assistantBridgeOn(ctx)) {
                add(TapAgentService.COMP)
            }
            // 读屏唯一性：其他读屏在跑时，重绑范围不含被切走的读屏
            addAll(locked.filter { ReaderGate.soleGuardOk(ctx, it) })
        }.map { SvcRepo.normalize(it) }.distinct()
    }

    /**
     * 这组组件里是否包含加锁服务。
     *
     * 加锁服务在重绑时豁免冷却与配额 —— 见 canRebindNow 的说明。
     */
    private fun hasLockedComp(ctx: Context, comps: Collection<String>): Boolean {
        val locked = AppSettings.lockedComps(ctx)
            .map { SvcRepo.normalize(it) }.toSet()
        if (locked.isEmpty()) return false
        return comps.any { SvcRepo.normalize(it) in locked }
    }

    // ══════════════════════════════════════════════════════════════
    // 配额与冷却
    // ══════════════════════════════════════════════════════════════

    /**
     * 现在能否重绑。
     *
     * 两道限制：
     *   · 10 分钟冷却（防连续触发）
     *   · 每日 1 次配额（ColorOS 每次写都会弹「检测到无障碍权限」）
     *
     * 说明：卡死是「服务全废」的严重状态，比弹窗烦人得多，
     * 所以这里给 1 次/天的额度；SelfHeal 的补缺失走它自己的配额。
     */
    /**
     * 现在能否重绑。
     *
     * @param hasLocked 本次要修复的目标里是否包含加锁服务。
     *                  加锁服务用 20 秒短冷却且豁免每日配额 ——
     *                  因为「加锁」就是用户要求它必须一直开着，
     *                  被系统关掉后不该等 10 分钟或等到明天。
     */
    fun canRebindNow(ctx: Context, hasLocked: Boolean = false): Boolean {
        val prefs = SvcRepo.prefs(ctx)
        val now = System.currentTimeMillis()

        // 冷却：加锁服务只等 20 秒防抖，普通服务 10 分钟
        val cooldown = if (hasLocked) REBIND_COOLDOWN_LOCKED_MS else REBIND_COOLDOWN_MS
        val last = prefs.getLong(PREF_LAST_REBIND, 0L)
        if (last > 0 && now - last < cooldown) {
            val leftSec = (cooldown - (now - last)) / 1000
            Diag.log(
                "stuck",
                "重绑冷却中，还剩 ${leftSec}s（加锁=" + hasLocked + "）"
            )
            return false
        }

        // 加锁服务豁免每日配额
        if (hasLocked) {
            Diag.log("stuck", "加锁服务豁免每日重绑配额")
            return true
        }

        // 普通服务：每日 1 次
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date(now))
        val day = prefs.getString(PREF_REBIND_DAY, "").orEmpty()
        val count = if (day == today) prefs.getInt(PREF_REBIND_COUNT, 0) else 0
        return count < 1
    }

    private fun markRebind(ctx: Context) {
        val prefs = SvcRepo.prefs(ctx)
        val now = System.currentTimeMillis()
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date(now))
        val day = prefs.getString(PREF_REBIND_DAY, "").orEmpty()
        val count = if (day == today) prefs.getInt(PREF_REBIND_COUNT, 0) else 0
        prefs.edit()
            .putLong(PREF_LAST_REBIND, now)
            .putString(PREF_REBIND_DAY, today)
            .putInt(PREF_REBIND_COUNT, count + 1)
            .apply()
    }

    /** 用户手动点「立即修复」时重置限制。 */
    fun resetLimits(ctx: Context) {
        SvcRepo.prefs(ctx).edit()
            .remove(PREF_LAST_REBIND)
            .remove(PREF_REBIND_DAY)
            .remove(PREF_REBIND_COUNT)
            .apply()
        Diag.log("stuck", "配额与冷却已重置")
    }

    // ══════════════════════════════════════════════════════════════
    // 给诊断页用的文字
    // ══════════════════════════════════════════════════════════════

    /**
     * 事件链状态（给诊断页显示，让用户知道「它在靠什么活着」）。
     */
    fun eventChainText(): String = buildString {
        append("① START_STICKY 系统重启服务")
        append("\n② 服务重启 → 立即自检")
        append("\n③ settings 变化 → 3 秒后查卡死")
        append("\n④ 划掉任务 → 5 秒后闹钟拉起")
        append("\n⑤ 10 分钟兜底自检")
        append("\n\n前四条都是事件驱动，正常情况不需要等⑤。")
        append("只有进程被杀且系统拒绝重启时，才靠⑤兜底。")
    }

    /** 一句话诊断结论，读屏友好。 */
    fun describe(ctx: Context): String {
        val d = diagnose(ctx)
        return buildString {
            append(d.reason)
            if (d.inSettings.isNotEmpty()) {
                append("。设置里 ${d.inSettings.size} 个")
            }
            if (d.stuckComps.isNotEmpty()) {
                append("，其中未绑定 ${d.stuckComps.size} 个")
            }
            if (!canRebindNow(ctx)) {
                append("。今日自动修复额度已用完，可手动点「立即修复」")
            }
        }
    }
}
