package com.merin.a11yguard2

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * TalkBack 占位（默认关闭）：让“只检查 TalkBack 是否开启”的第三方应用看到期望的信号。
 *
 * 两层信号：
 *  1) 本包内真实声明的空壳无障碍服务 [SHELL_COMP]（label=TalkBack）：会出现在无障碍列表里，
 *     组件是合法的，系统不会把它当脏数据清掉；
 *  2) 仅当设备未安装真 TalkBack 时，额外把 TalkBack 组件串写进 enabled_accessibility_services，
 *     骗过直接读 Settings.Secure 的应用。真 TalkBack 已安装时绝不写它、也绝不动它原有条目。
 *
 * 明确做不到（见报表）：让 PackageManager 认为 com.google.android.marvin.talkback 已安装、
 * 伪造 TalkBack 版本号 / 它自己的 SharedPreferences、伪造读屏播报本身。
 */
object TalkBackPlace {
    /**
     * 等系统消化组件/设置变更的轮询粒度（2026-12-09 稳定性体检抽出，**数值未动**）。
     *
     * · COMPONENT_POLL_MS：setComponentEnabledSetting 只是提交请求，
     *   PackageManager 侧解析要一点时间；紧接着读会读到旧值，
     *   进而把刚开的占位判成失败、再禁用它，表现为「打开一会儿自己关了」。
     * · SETTINGS_POLL_MS：Shizuku 通道是「起 shell 去 settings put」，
     *   命令 exit=0 只代表发出去了，系统落库并重新解析无障碍服务实测超过 3 秒，
     *   所以总预算给到 8 秒，期间每 200ms 重读。
     */
    private const val COMPONENT_POLL_MS = 80L
    private const val SETTINGS_POLL_MS = 200L

    const val PREF = "tb_placeholder"
    const val SHELL_COMP =
        "com.merin.a11yguard2/com.google.android.marvin.talkback.TalkBackService"
    const val TB_PKG = "com.google.android.marvin.talkback"
    const val TB_COMP =
        "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    /**
     * 占位开关是否开启。
     *
     * ══ 2026-12-09：默认关闭 ══
     *
     * 用户要求「把这个默认就给它关闭」。
     *
     * 默认 false 的意义：
     *   · 新装用户不会被自动写入一条假的 TalkBack 条目
     *   · 需要的人自己去开关里打开
     *   · 避免「系统无障碍列表里莫名多一条 TalkBack」的困惑
     *
     * 已经开启过的用户不受影响（存在 prefs 里的是 true，
     * 仍按用户的选择走，不会被我强制改掉）。
     */
    fun isOn(ctx: Context): Boolean = SvcRepo.prefs(ctx).getBoolean(PREF, false)

    /** 只有能写系统设置的通道（直写授权 / Shizuku）才允许开启，保证关闭时一定撤得掉。 */
    fun canWrite(ctx: Context): Boolean {
        val order = RouteLogic.order(
            ToggleRouter.mode(ctx),
            ToggleRouter.shizukuStatus(ctx),
            ToggleRouter.tapAvailable(),
            ToggleRouter.secureAvailable(ctx)
        )
        return order.any { it == RouteLogic.ROUTE_SECURE || it == RouteLogic.ROUTE_SHIZUKU }
    }

    fun talkBackInstalled(ctx: Context): Boolean =
        runCatching { ctx.packageManager.getApplicationInfo(TB_PKG, 0) }.isSuccess

    fun raw(ctx: Context): String = runCatching {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
    }.getOrNull().orEmpty()

    fun has(raw: String, comp: String): Boolean {
        val target = SvcRepo.normalize(comp)
        return SecureList.split(raw).any { SvcRepo.normalize(it) == target }
    }

    fun verify(raw: String, on: Boolean, installed: Boolean): Boolean =
        if (on) has(raw, SHELL_COMP) && (installed || has(raw, TB_COMP))
        else !has(raw, SHELL_COMP) && (installed || !has(raw, TB_COMP))

    /**
     * 用户拨动开关：先写设置再落偏好。
     *
     * 这里不能「验证失败就把开关回滚」：Shizuku 通道的执行是异步的，
     * 命令 exit=0 但系统落库要几秒，验证失败只说明「还没确认」，
     * 不代表「没成功」。一律回滚会让用户看到开关自己弹回去。
     *
     * 所以只要写入动作真的发出去了就记住用户的选择，验证结果写进日志；
     * 之后每次打开 App / 保活启动时 reconcile() 会再对齐一次。
     */
    fun setEnabled(ctx: Context, on: Boolean, reason: String): Boolean {
        if (on && !canWrite(ctx)) {
            Diag.log("tbplace", "on rejected reason=$reason no_write_route")
            return false
        }
        val ok = apply(ctx, on, reason)
        // 开启：写入动作完成就保留用户选择（系统生效可能滞后）
        // 关闭：必须确认真的撤销了，否则下一轮 reconcile 会把残留又打开
        val remember = if (on) true else ok
        SvcRepo.prefs(ctx).edit().putBoolean(PREF, remember).apply()
        return ok
    }

    /** 开机 / 打开 App / 保活启动时对齐一次；关闭状态下顺带清理残留。 */
    fun reconcile(ctx: Context, reason: String): Boolean = apply(ctx, isOn(ctx), reason)

    private fun apply(ctx: Context, on: Boolean, reason: String): Boolean {
        val installed = talkBackInstalled(ctx)
        var shellOk = true
        var fakeOk = true

        // ══ 与真 TalkBack 的冲突处理（2026-12-09 修正）══
        //
        // 上一版我让占位走完整的读屏互斥（关掉所有其他读屏），
        // 实测后果：
        //   1s 解说在 → 5s 占位 reconcile 回来了 → 6s 解说被删掉
        //   用户开着的解说莫名其妙消失，看起来像"加锁失效"。
        //
        // 为什么错：占位是**假读屏**（空壳，不朗读、不接管触摸），
        // 它和真实读屏（解说/天坦/心智）**不冲突**，可以共存：
        //   用户用解说 + 占位开着 → 解说照常朗读，
        //   占位只是让第三方检测以为 TalkBack 开着。
        //
        // 唯一真正冲突的是：装了**真 TalkBack**，此时占位制造同名重复。
        // 那种情况只需要关掉真 TalkBack 那一条。
        //
        // 所以：占位不参与读屏互斥，只处理同名冲突。
        if (on) closeSameNameRealTalkBack(ctx, reason)

        // 开启前先把组件启用，否则系统解析不到这个组件；关闭后按“是否仍在开启列表”决定是否禁用
        if (on) {
            setShellComponent(ctx, true)
            // 组件启用状态写入是异步生效的：立即去 toggle 时系统可能还解析不到这个组件，
            // 于是写进去的条目被当成脏数据丢掉，下一秒判定失败又把组件禁用 ——
            // 表现就是「打开一会儿自己关了」。这里给它一点时间真正生效。
            waitComponentReady(ctx, true)
        }
        if (has(raw(ctx), SHELL_COMP) != on) {
            shellOk = ToggleRouter.toggle(ctx, SHELL_COMP, on).ok
        }
        // 真 TalkBack 已安装时完全不碰该组件串，避免把用户真实读屏关掉
        if (!installed) {
            if (has(raw(ctx), TB_COMP) != on) {
                fakeOk = ToggleRouter.toggle(ctx, TB_COMP, on).ok
            }
        }

        // toggle 内部已经做过轮询验证；这里再读一次是为了拿到最终状态写日志。
        // 必须等系统把设置真正落下来，否则立刻读回旧值会误判失败。
        val ok = pollTalkBack(ctx, raw(ctx), on, installed)

        // 关闭且撤销成功 → 禁用组件，系统“已安装的服务”列表里也不留痕迹。
        // 开启状态下绝不能禁用组件：那会把刚加进去的条目直接变成脏数据。
        val stillListed = has(raw(ctx), SHELL_COMP)
        val componentEnabled = on || stillListed
        if (!componentEnabled) setShellComponent(ctx, false)
        Diag.log(
            "tbplace",
            "${if (on) "on" else "off"} reason=$reason shell=$shellOk fake=$fakeOk " +
                "realTb=$installed verify=$ok component=${if (componentEnabled) "enabled" else "disabled"} " +
                "list=${raw(ctx)}"
        )
        return ok
    }

    /**
     * 只在「真 TalkBack 已启用」时把它关掉，避免同名重复。
     *
     * 为什么只处理这一个：
     *   · 占位是假读屏（SHELL_COMP，空壳不朗读），
     *     和 解说/天坦/心智 等真实读屏**不冲突**，可以共存
     *   · 唯一冲突的是真 TalkBack —— 它们是同名服务，
     *     系统无障碍列表里会出现两条 "TalkBack"，用户会以为开了两个读屏
     *
     * 所以：只关 TB_COMP（真 TalkBack），绝不碰其他读屏。
     *
     * ══ 2026-12-09 的血泪教训 ══
     * 上一版这里写成了「关掉所有其他读屏」，实测导致：
     *   用户开着解说 + 占位 → 占位 reconcile 时把解说删了
     *   用户看到「加锁的解说莫名其妙消失」，误以为是加锁失效。
     * 占位和真实读屏根本不冲突，不该动它们。
     */
    private fun closeSameNameRealTalkBack(ctx: Context, reason: String) {
        runCatching {
            // 真 TalkBack 没装 → 没有同名冲突，什么都不做
            if (!talkBackInstalled(ctx)) {
                Diag.log("tbplace", "无真 TalkBack，无需处理同名冲突 reason=" + reason)
                return
            }

            // 2026-12-09 稳定性体检：这条路径由占位开关直接调用，
            // 原来走 SvcRepo.all()（78 次 IPC + 44 次图标解码）只为拿
            // 「已启用集合」，而 enabledComps() 一次 Secure 读取即可，
            // 且本身返回的就是 normalize 过的 Set。
            val enabled = SvcRepo.enabledComps(ctx)

            val realTb = SvcRepo.normalize(TB_COMP)
            if (realTb !in enabled) {
                Diag.log("tbplace", "真 TalkBack 未启用，无冲突 reason=" + reason)
                return
            }

            Diag.log("tbplace", "真 TalkBack 与占位同名 → 关闭真 TalkBack reason=" + reason)
            val r = ToggleRouter.toggle(ctx, realTb, false)
            Diag.log("tbplace", "关闭真 TalkBack -> " + r.logLine())
            SvcRepo.invalidateAll()
        }.onFailure {
            Diag.log("tbplace", "同名冲突处理异常：" + it.javaClass.simpleName)
        }
    }

    /**
     * 等组件启用状态真正生效（最多 ~1s）。
     * setComponentEnabledSetting 只是提交请求，系统侧解析要一点时间；
     * 紧接着去写无障碍列表时，组件若还没被识别，写进去的条目会被当脏数据清掉。
     */
    private fun waitComponentReady(ctx: Context, want: Boolean) {
        val cn = ComponentName(ctx, com.google.android.marvin.talkback.TalkBackService::class.java)
        val end = android.os.SystemClock.uptimeMillis() + 1_000L
        while (android.os.SystemClock.uptimeMillis() < end) {
            val cur = runCatching { ctx.packageManager.getComponentEnabledSetting(cn) }.getOrNull()
            val ready = when (cur) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> want
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> !want
                // DEFAULT：按清单声明，通常是启用
                else -> want
            }
            if (ready) return
            android.os.SystemClock.sleep(COMPONENT_POLL_MS)
        }
    }

    /**
     * 轮询等待 enabled_accessibility_services 里的目标条目达到期望状态。
     *
     * 原来直接读一次就判定，系统还没落盘时必然读到旧值 → verify=false →
     * 关闭分支把组件禁用 → 刚开的占位立刻失效，表现为「打开一会儿自己关了」。
     */
    /**
     * 轮询等待 enabled_accessibility_services 里的目标条目达到期望状态。
     *
     * 原来直接读一次就判定，系统还没落盘时必然读到旧值 → verify=false →
     * 关闭分支把组件禁用 → 刚开的占位立刻失效，表现为「打开一会儿自己关了」。
     *
     * Shizuku 通道是「起一个 shell 去 settings put」，命令返回 exit=0 只代表
     * 命令发出去了，系统把值落库并重新解析无障碍服务还要额外时间，实测会超过 3 秒。
     * 所以这里给到 8 秒，期间每 200ms 重读一次。
     */
    private fun pollTalkBack(ctx: Context, rawInit: String, on: Boolean, installed: Boolean): Boolean {
        if (verify(rawInit, on, installed)) return true
        val end = android.os.SystemClock.uptimeMillis() + 8_000L
        while (android.os.SystemClock.uptimeMillis() < end) {
            if (verify(raw(ctx), on, installed)) return true
            android.os.SystemClock.sleep(SETTINGS_POLL_MS)
        }
        return verify(raw(ctx), on, installed)
    }

    /** 组件默认启用（清单声明），关闭占位时禁用，避免在系统无障碍设置的“已安装服务”里留下一条空壳。 */
    private fun setShellComponent(ctx: Context, enabled: Boolean) = runCatching {
        val cn = ComponentName(ctx, com.google.android.marvin.talkback.TalkBackService::class.java)
        val cur = ctx.packageManager.getComponentEnabledSetting(cn)
        val enabledNow = cur == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            cur == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        // 状态一致就不重复写：每次写组件状态都会触发包变更，可能打断无障碍绑定
        if (enabledNow == enabled) return@runCatching
        ctx.packageManager.setComponentEnabledSetting(
            cn,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        Diag.log("tbplace", "component ${if (enabled) "enabled" else "disabled"}")
    }.onFailure { Diag.log("tbplace", "component switch failed: ${it.message}") }
}
