package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock

/**
 * 读屏健康看板 —— 切换之前就知道哪个读屏能用。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要（2026-12-09）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户提出「互斥切换解决了多读屏干扰」，顺着这个思路继续推：
 *
 * 盲人配 3-5 个读屏是常见做法（不同场景用不同读屏 ：天坦读小说、
 * 解说读网页、心智读图片……）。但有个隐蔽的坑：
 *
 *   某个读屏**已经损坏了但列表里还显示"已启用"**
 *     · 被系统标记 Crashed（AccessibilityManagerService 的黑名单）
 *     · 被 o-kill 杀了但设置没清
 *     · APK 升级后组件名变了
 *   → 用户按手势轮询到这个读屏，切换"成功"，实际没声音
 *   → 用户以为手机坏了
 *
 * 现有代码只有 StuckServiceRepair 在**事后**修，没有**事前**告知。
 *
 * 本类的价值：轮询到坏读屏时，**跳过它并播报原因**，
 * 而不是让用户切过去发现没声音。
 *
 * ══════════════════════════════════════════════════════════════════
 * 三种健康状态
 * ══════════════════════════════════════════════════════════════════
 *
 *   HEALTHY   —— 已启用 且 已绑定，切过去立刻能用
 *   STALE     —— 已启用 但 未绑定（Crashed / 被杀），切过去可能没声
 *   DAMAGED   —— 包还在，但组件解析不到（APK 升级导致组件名变化）
 *   DISABLED  —— 用户没启用，正常状态
 */
object ReaderHealth {

    enum class State(val label: String) {
        HEALTHY("可用"),
        STALE("已启用但未绑定"),
        DAMAGED("组件失效"),
        DISABLED("未启用"),
    }

    /**
     * 查一个读屏组件的健康状态。
     *
     * @param comp normalize 后的组件名（pkg/class）
     */
    fun check(ctx: Context, comp: String): State = runCatching {
        val n = SvcRepo.normalize(comp)
        val enabled = SvcRepo.isEnabled(ctx, n)
        val bound = StuckServiceRepair.isBoundNow(ctx, n)

        when {
            // 未启用：不管绑没绑都是"未启用"
            !enabled -> State.DISABLED
            // 已启用且已绑定：健康
            bound -> State.HEALTHY
            // 已启用但没绑定：先看看组件还在不在
            !componentExists(ctx, n) -> State.DAMAGED
            else -> State.STALE
        }
    }.getOrDefault(State.DAMAGED)

    /** 组件是否还能被 PackageManager 解析到（APK 升级后可能变了）。 */
    private fun componentExists(ctx: Context, comp: String): Boolean = runCatching {
        val cn = android.content.ComponentName.unflattenFromString(
            SvcRepo.normalize(comp)
        ) ?: return@runCatching false
        ctx.packageManager.getServiceInfo(cn, 0) != null
    }.getOrDefault(false)

    /**
     * 轮询时挑下一个「健康」的读屏。
     *
     * 逻辑：
     *   ① 从当前位置往后找，跳过 STALE / DAMAGED
     *   ② 如果全都坏了，就按原顺序返回下一个（总得给用户一个）
     *   ③ 返回跳过的那几个，用于播报提示
     *
     * @return (下一个组件, 被跳过的组件列表)
     */
    fun nextHealthy(
        ctx: Context,
        list: List<String>,
        current: String?,
    ): Pair<String?, List<Pair<String, State>>> {
        if (list.isEmpty()) return null to emptyList()

        val startIdx = when {
            current == null -> 0
            else -> {
                val i = list.indexOf(current)
                if (i < 0) 0 else (i + 1) % list.size
            }
        }

        val skipped = ArrayList<Pair<String, State>>()
        // 最多绕一圈
        for (step in 0 until list.size) {
            val idx = (startIdx + step) % list.size
            val comp = list[idx]
            val st = check(ctx, comp)
            if (st == State.HEALTHY || st == State.DISABLED) {
                // DISABLED 也算可切（切过去会先启用它）
                return comp to skipped
            }
            skipped.add(comp to st)
        }

        // 全都坏了：还是按原顺序给一个，总比不给强
        val fallback = list[startIdx]
        Diag.log("readerhealth", "所有读屏都不健康，强制返回 " + fallback)
        return fallback to skipped
    }

    /**
     * 生成健康报告（给设置页展示）。
     */
    fun report(ctx: Context): String {
        val list = AppSettings.rotateList(ctx)
        if (list.isEmpty()) {
            return "轮询列表为空（在服务页长按读屏 → 加入轮询）"
        }
        SvcRepo.invalidateAll()
        return buildString {
            append("轮询列表健康状态：\n")
            list.forEach { comp ->
                val st = check(ctx, comp)
                val label = runCatching { SvcRepo.labelOf(ctx, comp) }.getOrDefault(comp)
                val mark = when (st) {
                    State.HEALTHY -> "✓"
                    State.STALE -> "⚠"
                    State.DAMAGED -> "✗"
                    State.DISABLED -> "○"
                }
                append("  $mark $label：${st.label}\n")
            }
        }
    }

    /** healIfStuck 之后等系统重新解析无障碍服务的时间（2026-12-09 抽出，**数值未动**）。 */
    private const val HEAL_SETTLE_MS = 1_500L

    /**
     * 修复一个不健康的读屏。
     *
     * STALE  -> 走 StuckServiceRepair（清空再写回，清掉 Crashed 标记）
     * DAMAGED -> 只能提示用户重装
     */
    fun repair(ctx: Context, comp: String): Boolean = runCatching {
        when (check(ctx, comp)) {
            State.HEALTHY -> true
            State.STALE -> {
                Diag.log("readerhealth", "修复 STALE：" + comp)
                StuckServiceRepair.healIfStuck(ctx)
                // 等一会儿再确认。
                //
                // 1500ms 不是随手定的：healIfStuck 内部是「清空 settings →
                // 按住 CLEAR_HOLD_MS → 写回」，系统重新解析无障碍服务本身
                // 就要一秒多，短了必然读到「仍未绑定」而误报修复失败。
                SystemClock.sleep(HEAL_SETTLE_MS)
                StuckServiceRepair.isBoundNow(ctx, comp)
            }
            State.DAMAGED -> {
                Diag.log("readerhealth", "DAMAGED 无法自修：" + comp)
                false
            }
            State.DISABLED -> {
                // 用户没启用，帮他启用
                ToggleRouter.toggle(ctx, comp, true).ok
            }
        }
    }.getOrDefault(false)
}
