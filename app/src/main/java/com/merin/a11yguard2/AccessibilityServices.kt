package com.merin.a11yguard2

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * 无障碍服务里几处「等界面稳定」的固定时长。
 *
 * 2026-12-09 稳定性体检：这些数字原来散在 7 个调用点上（400/250/600/400/
 * 500/350/320），单看「sleep(350)」根本判断不了它在等什么、能不能改。
 * 抽成名字后每行都能自解释，**数值一个都没动**。
 */
private object A11yTiming {
    /** 点完权限弹窗的确认按钮 → 等弹窗真正消失、焦点归还。 */
    const val DIALOG_DISMISS_MS = 400L

    /** 等权限弹窗出现的轮询粒度（dismissA11yConfirm 最多 10 轮）。 */
    const val DIALOG_POLL_MS = 250L

    /** 点中「设置」里的某个条目 → 等新页面渲染完成。 */
    const val SETTINGS_ITEM_SETTLE_MS = 600L

    /** 等设置条目出现的轮询粒度（总量由 10 轮 × 此值决定）。 */
    const val SETTINGS_ITEM_POLL_MS = 400L

    /** 事件线程里 dismissA11yConfirm 之后，等系统消化完再解除「正在处理」标志。 */
    const val DISMISS_SETTLE_MS = 500L

    /** 滚动一屏后等新内容渲染出来，再读节点。 */
    const val SCROLL_SETTLE_MS = 350L

    /** tapByText 第二轮回滚后重试前的等待（比常态略短，因为已有首轮铺垫）。 */
    const val SCROLL_RETRY_MS = 320L
}

object Keepalive {
    const val CHANNEL = "guard_keepalive"
    const val NOTIFY_ID = 1001
    const val ALARM_REQ = 2001
    const val CHECK_REQ = 2002
    const val TASK_REQ = 2003

    /** setAlarmClock 硬兜底的 PendingIntent 请求码（与自检分开，避免互相覆盖）。 */
    const val HARD_REQ = 2004
    const val EXTRA_BOOT = "boot_repair"
    const val EXTRA_CHECK = "self_check"
        /**
     * 自检间隔。
     *
     * 15 分钟 → 30 分钟：实测后台耗电 42 mAh/12 小时已经很省，
     * 但自检本身会唤醒进程、写 secure settings、可能触发弹窗。
     * 降到 30 分钟能减少一半这类操作。
     *
     * 代价：服务被系统杀掉后，最坏要 30 分钟才补回。
     * 但进程被杀死时系统会立即回调 onUnbind/onDestroy，那时也会补，
     * 所以实际恢复延迟取决于系统是否给回调。
     */
    /**
     * 自检间隔。
     *
     * ═══════════════════════════════════════════════════════════
     * 从 30 分钟改成 10 分钟（2026-12-07）
     * ═══════════════════════════════════════════════════════════
     *
     * 它现在只是「兜底」，不是主要手段。真正的事件驱动链是：
     *
     *   ① START_STICKY         进程被杀 → 系统自动重启服务
     *   ② onStartCommand       重启时立刻 assess + 卡死检测
     *   ③ ContentObserver      settings 一变 → 3 秒后查卡死
     *   ④ onTaskRemoved        划掉任务 → 5 秒后 AlarmManager 拉起
     *   ⑤ 本定时器              前面全失效时兜底
     *
     * 保留兜底的原因：进程被杀时进程内的一切都停了，
     * ①②③④ 全部依赖「进程还活着」或「系统愿意重启」。
     * ColorOS 的 nirvana 可能连 START_STICKY 都不给重启机会，
     * 此时只有 AlarmManager（由系统进程持有）能拉起来。
     *
     * 降到 10 分钟是为了缩短最坏延迟（原 30 分钟 × 用户碰巧发现）。
     * 耗电影响很小：每次自检只是读一次 Settings 字符串 + 比对，
     * 无网络、无传感器。
     */
    /**
     * 自检间隔。
     *
     * ══════════════════════════════════════════════════════════════
     * 从 10 分钟改成 90 秒（2026-12-07 实测后）
     * ══════════════════════════════════════════════════════════════
     *
     * 实测数据：
     *   22:23:39.789  daemon 被杀（o-kill）
     *   22:23:39.791  主进程被杀（同一毫秒）
     *   → ColorOS 是**整包杀**，双进程挡不住
     *   → 闹钟排的是 +10 分钟，用户要等 10 分钟才好
     *
     * 而用户实际感知是「突然啥都不能动了」，10 分钟不可接受。
     *
     * 90 秒的理由：
     *   · 够短，用户最多等一分半
     *   · 够长，不会因为频繁唤醒被系统判定为「恶意保活」而进一步限制
     *   · 自检本身很轻：读一次 Settings 字符串 + 比对，无网络无传感器
     *
     * 耗电影响：实测 30 分钟间隔时后台耗电 42mAh/12h，
     * 90 秒间隔约 8 倍唤醒，估算 80-120mAh/12h 仍在可接受范围
     * （一块 5000mAh 电池约 2-3%/12h）。
     */
    // 2026-12-09：90 秒 → 60 秒。这是最外层兜底（进程全灭时用），
    // 有零延迟监听 + 10 秒轮询在前，它很少真正被用到。
    const val CHECK_INTERVAL_MS = 60 * 1000L

    fun start(ctx: Context, boot: Boolean = false) {
        runCatching {
            val i = Intent(ctx, GuardService::class.java)
            if (boot) i.putExtra(EXTRA_BOOT, true)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private fun pending(ctx: Context, req: Int, extra: String, value: Boolean) =
        android.app.PendingIntent.getForegroundService(
            ctx, req, Intent(ctx, GuardService::class.java).putExtra(extra, value),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

    /** 15 分钟一次自检：用 AlarmManager（ColorOS 会冻结 Handler），每次触发后由服务再排下一次。 */
    /**
     * 排自检闹钟。
     *
     * ══════════════════════════════════════════════════════════════
     * 2026-12-07 架构修复：从「记忆式」改成「心跳式」
     * ══════════════════════════════════════════════════════════════
     *
     * 原来的逻辑自锁死：
     *   · 排闹钟时写 check_armed_at = 未来时刻
     *   · 闹钟响后 PendingIntent 被系统消耗（一次性）
     *   · 如果此时 startForegroundService 被拒（o-kill / FGS 限制），
     *     GuardService 起不来 → 没人续期
     *   · check_armed_at 仍是未来值 → 下次调用直接 return → 闹钟永久丢失
     *
     * 实测：11:45 被杀后 4.5 小时没有任何自动恢复。
     *
     * 现在：
     *   · check_armed_at 降级为「仅供参考的日志字段」，不再作为跳过依据
     *   · 每次调用都重新排（setExact/setAndAllowWhileIdle 对同一个
     *     PendingIntent 是覆盖语义，不会叠加）
     *   · 这样「被谁调用」都能自愈，不依赖上一次成功
     *
     * 代价：闹钟可能被重复排（覆盖同一 PendingIntent，无副作用）。
     */
    /**
     * 是否被允许排精确闹钟。
     *
     * Android 12(S, API 31) 起，setExact / setExactAndAllowWhileIdle / setAlarmClock
     * 都必须持有 SCHEDULE_EXACT_ALARM（或 USE_EXACT_ALARM），否则抛 SecurityException。
     * targetSdk ≥ 33 时该权限默认是「拒绝」，用户要在
     * 设置 → 应用 → 特殊权限 → 闹钟和提醒 里手动授予。
     *
     * 2026-12-09 稳定性体检：
     *   · 12 以下没有这个权限概念，永远允许 → 直接 true
     *   · 12 及以上查 canScheduleExactAlarms()，它只读不抛
     *
     * 调用方必须在拿到 false 时完全不碰精确闹钟接口 —— 不要「先试再 catch」，
     * 那样每次调用都会产出一条 SecurityException（实测 300 行日志里 52 行是它）。
     */
    private fun canScheduleExact(am: android.app.AlarmManager): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun scheduleCheck(ctx: Context) {
        runCatching {
            val prefs = SvcRepo.prefs(ctx)
            val now = SystemClock.elapsedRealtime()
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            val target = now + CHECK_INTERVAL_MS
            val pi = pending(ctx, CHECK_REQ, EXTRA_CHECK, true)

            // 精确闹钟需要 SCHEDULE_EXACT_ALARM；没有授权就退回 allowWhileIdle。
            //
            // 2026-12-09 稳定性体检：
            // 原写法是「先试着排、失败就当没有」，每次调用都抛一次 SecurityException。
            // 而本方法被 GuardService.onStartCommand 调用，daemon 每 10 秒一次的
            // startForegroundService 就会让它每 10 秒抛一轮；实测 diag.log 300 行里
            // 52 行是这条异常（占 17%），真正有用的线索全被冲掉了。
            // 现在先查授权，没有就完全不碰精确闹钟接口。
            val canExactAlarm = canScheduleExact(am)
            val exact = if (canExactAlarm) {
                runCatching {
                    am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pi)
                }.isSuccess
            } else {
                false
            }
            if (!exact) {
                am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pi)
            }

            // ══ setAlarmClock 硬兜底 ══
            //
            // setAlarmClock 是 Android 唯一「不会被 Doze/省电策略延迟」的闹钟，
            // 代价是状态栏显示闹钟图标（用户可见）。
            //
            // 用法要点（2026-12-07 修正）：
            //   setAlarmClock(AlarmClockInfo(triggerTime, showIntent), operation)
            //     · triggerTime  真正触发时刻
            //     · showIntent   用户点状态栏闹钟图标时打开的界面（可为 null）
            //     · operation    到点时执行的动作（这才是拉起服务的那个）
            //
            // 我第一次把 operation 传成了 showIntent，会导致「点图标时启动服务」，
            // 行为错乱。现在 showIntent 传 null（点击图标无动作，合理），
            // operation 才是 our 服务意图。
            // setAlarmClock 同样属于精确闹钟，无授权时也会抛 SecurityException。
            // 没有授权就整段跳过，别去碰它（原因见上面 canExactAlarm 的注释）。
            if (canExactAlarm) {
                val hardPi = pending(ctx, HARD_REQ, EXTRA_CHECK, true)
                runCatching {
                    @Suppress("DEPRECATION")
                    am.setAlarmClock(
                        android.app.AlarmManager.AlarmClockInfo(
                            System.currentTimeMillis() + CHECK_INTERVAL_MS * 4,
                            null      // showIntent：点图标不跳任何界面
                        ),
                        hardPi       // operation：到点拉起服务
                    )
                    Diag.log("alarm", "硬兜底闹钟已排：${CHECK_INTERVAL_MS * 4 / 60000}min后（不会被Doze延迟）")
                }.onFailure {
                    // 到这里仍是异常说明是别的原因（部分 ROM 即使有权限也拒绝），
                    // 保留一条，但不要每次调用都写。
                    Diag.log("alarm", "setAlarmClock 失败：${it.javaClass.simpleName}")
                }
            }

            // ══ 广播备用通道（架构双保险）══
            //
            // 主通道 getForegroundService 可能被 FGS 限制或 o-kill 拒绝，
            // 那样 GuardService 永远起不来，自检链就断了。
            //
            // 这里同时排一个广播 PendingIntent：
            //   静态注册的 receiver 比前台服务容易启动得多，
            //   即使 FGS 被拒，广播仍可能送达 → CheckReceiver 直接写回设置。
            //
            // 两个通道都指向「同一时刻」，谁先到谁负责，重复触发无害
            // （SelfHeal 是幂等的，只补缺失项）。
            runCatching {
                val rx = android.app.PendingIntent.getBroadcast(
                    ctx,
                    HARD_REQ + 1,
                    Intent(ctx, CheckReceiver::class.java)
                        .setAction("com.merin.a11yguard2.CHECK"),
                    android.app.PendingIntent.FLAG_IMMUTABLE or
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                am.setAndAllowWhileIdle(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, target, rx
                )
                Diag.log("alarm", "广播兜底通道已排")
            }.onFailure {
                Diag.log("alarm", "广播通道排失败：${it.javaClass.simpleName}")
            }

            val armedFor = prefs.getLong("check_armed_at", 0L)
            val wasLost = armedFor <= now
            prefs.edit().putLong("check_armed_at", target).apply()
            // 精确闹钟授权状态只在变化时记一条，避免占满日志。
            val grantedNow = canExactAlarm
            if (grantedNow != prefs.getBoolean("exact_alarm_granted", false)) {
                prefs.edit().putBoolean("exact_alarm_granted", grantedNow).apply()
                Diag.log(
                    "alarm",
                    if (grantedNow) "精确闹钟授权已获得 → 启用 exact + setAlarmClock 硬兜底"
                    else "精确闹钟未授权（SCHEDULE_EXACT_ALARM）→ 退回 allowWhileIdle 通道"
                )
            }
            if (!wasLost) {
                // 覆盖排期是每 10 秒一次的常规操作，没有信息量；只在补排时记。
                return@runCatching
            }
            Diag.log(
                "alarm",
                "自检已排：${CHECK_INTERVAL_MS / 60000}min后 exact=$exact（上一个闹钟已丢失，本次为补排）"
            )
        }
    }

    /** 任务被移除后 5 秒拉一次（onTaskRemoved）。 */
    fun scheduleTaskRestart(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            am.setAndAllowWhileIdle(
                android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 5_000L,
                pending(ctx, TASK_REQ, EXTRA_CHECK, true)
            )
            Diag.log("alarm", "task removed → restart in 5s")
        }
    }

    /**
     * 服务被销毁后请求补回。
     *
     * 关键：不能立刻修。
     *  1) 系统销毁无障碍服务后往往自己就会重建，抢在它之前写设置反而打断重建；
     *  2) guard 和 tapagent 常常同一时刻一起销毁，会连着触发 4 次 requestRepair，
     *     每次都走一遍 Shizuku（耗时数秒），互相叠加、越修越乱，还刷出一堆失败。
     * 所以这里合并请求：延迟一小段，期间新的请求只更新时间戳，最后只跑一次。
     */
    private val repairLock = Any()
    private var repairAt = 0L
    private var repairThread: Thread? = null

    fun requestRepair(ctx: Context, reason: String) {
        Diag.log("keepalive", "requestRepair reason=$reason")
        Keepalive.start(ctx)
        // 确保零延迟监听在跑（主进程活着时响应最快，不必跨进程）
        runCatching { A11yStateWatcher.start(ctx) }
        synchronized(repairLock) {
            val now = SystemClock.uptimeMillis()
            // 已经排上了：只记录，不重复执行
            if (repairThread != null && now < repairAt + REPAIR_DEBOUNCE_MS) {
                Diag.log("keepalive", "debounced reason=$reason")
                repairAt = now
                return
            }
            repairAt = now
            if (repairThread != null) return
            val t = Thread {
                try {
                    // 等系统自己的重建先尝试，避免和它抢
                    while (true) {
                        val left = repairAt + REPAIR_DEBOUNCE_MS - SystemClock.uptimeMillis()
                        if (left <= 0) break
                        Thread.sleep(minOf(left, 500L))
                    }
                    Diag.log("keepalive", "repair now after debounce")
                    SelfHeal.sync(ctx, "debounced")
                    // ── 再查卡死 ──
                    //
                    // SelfHeal 只处理「settings 里没有」的情况；
                    // 如果服务在 settings 里但被系统标记为 Crashed（拒绝重绑），
                    // 它判定「无需补回」，永久卡死。
                    // 实测：ColorOS 反复 o-kill 后出现，表现为「功能全废，必须手动点图标」。
                    runCatching {
                        if (StuckServiceRepair.healIfStuck(ctx)) {
                            Diag.log("stuck", "自检发现卡死，已强制重绑")
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    synchronized(repairLock) { repairThread = null }
                }
            }
            repairThread = t
            t.start()
        }
    }

    /**
     * 合并窗口：销毁后先等这么久，让系统自己的重建跑完。
     *
     * 2026-12-09：3 秒 → 1.5 秒。
     *
     * 用户反馈恢复慢。实测系统自己重建无障碍服务通常 0.5-1 秒就完成，
     * 3 秒的等待有一半是浪费。1.5 秒既给了系统机会，
     * 又不会让用户明显感到等待。
     *
     * 为什么不能更短：如果系统正在重建我们却抢先写 settings，
     * 会和它抢，导致双向失败 + ColorOS 弹窗。
     */
    private const val REPAIR_DEBOUNCE_MS = 1_500L

    /** 只在开机/异常退出时排一次，不自我续期。 */
    fun scheduleBootOnce(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            val pi = android.app.PendingIntent.getForegroundService(
                ctx, ALARM_REQ, Intent(ctx, GuardService::class.java).putExtra(EXTRA_BOOT, true),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.setAndAllowWhileIdle(
                android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 30_000L,
                pi
            )
            Diag.log("boot", "single setAndAllowWhileIdle +30s, no rearm")
        }
    }
}

class TapAgentService : AccessibilityService() {

    companion object {
        const val COMP = "com.merin.a11yguard2/com.merin.a11yguard2.TapAgentService"

        @Volatile
        var instance: TapAgentService? = null
            private set
    }

    private var shake: ShakeWatcher? = null
    private var screenReceiver: BroadcastReceiver? = null

    private var upCount = 0
    private var upFirst = 0L      // 手势序列第一下（窗口起点，按"总时长"语义）
    private var upLast = 0L
    private var upRapid = 0       // 快速连按次数（用于"调音量"判定，独立窗口）
    private var upRapidFirst = 0L
    private var downCount = 0
    private var downFirst = 0L
    private var downLast = 0L
    private var downRapid = 0
    private var downRapidFirst = 0L

    // ══════════════════════════════════════════════════════════════
    // 主动轮询（关键修复）
    //
    // 实测：小布助手不发无障碍事件，只能主动读屏。
    // 但也不能一直轮询（耗电 + 误触发），所以：
    //   · 用 WINDOW_STATE_CHANGED 检测前台变化
    //   · 前台是助手包 → 启动轮询
    //   · 前台不是 → 停止轮询
    // ══════════════════════════════════════════════════════════════

    // ══════════════════════════════════════════════════════════════
    // 主动轮询（在独立后台线程，绝不在主线程）
    //
    // ══ 踩过的大坑：ANR ══
    //
    // 最初我把轮询挂在主线程 Handler 上，间隔 700ms。
    // 结果连续产生 3 个 ANR（09:12 / 09:21 / 09:36），系统弹「停止运行」。
    //
    // 原因：无障碍节点访问是**跨进程 binder 调用**，
    //      getChild() 每一次都是 IPC。
    //      深度 16 × 多子节点 × 3 窗口 × 每 700ms = 巨量 IPC，
    //      全在主线程 → 主线程阻塞 → ANR。
    //
    // 修法：
    //   · 独立 HandlerThread（后台线程）
    //   · 间隔放宽到 1200ms
    //   · 深度降到 10
    //   · 单次超过 250ms 就跳过下一轮（保护）
    // ══════════════════════════════════════════════════════════════

    /** 轮询间隔。1200ms 是折中：够快能抓到文字，又不会 IPC 过密。 */
    private val POLL_INTERVAL_MS = 1200L

    /** 单次遍历的耗时上限，超过就跳过下一轮。 */
    private val POLL_TIME_LIMIT_MS = 250L

    /** 当前是否在轮询。 */
    @Volatile
    private var polling = false

    /**
     * 最后一次收到「助手包事件」的时间。
     *
     * 用途：判断要不要继续轮询。
     * 只要 8 秒内收到过助手事件就保持轮询，
     * 这样其他 App 的事件不会把轮询打断。
     */
    /** 可能弹无障碍权限确认框的系统包。 */
    private val A11Y_POPUP_PKGS = setOf(
        "com.oplus.safecenter", "com.oplus.security", "com.coloros.safecenter",
        "com.android.settings", "com.android.systemui", "android",
        "com.miui.securitycenter", "com.huawei.systemmanager",
        "com.vivo.permissionmanager", "com.samsung.android.lool",
        "com.hihonor.systemmanager"
    )

    /** 正在处理弹窗（防重入）。 */
    @Volatile
    private var dismissingPopup = false

        /** 上一个前台包名（用于应用屏蔽判断）。 */
    @Volatile
    private var lastAppPkg: String = ""

    /** 是否因应用屏蔽而暂停了识别。 */
    private var lastAssistantEventAt = 0L

    /** 助手事件的有效期：8 秒内没新事件就停轮询。 */
    private val ASSISTANT_EVENT_TTL_MS = 8000L

        /** 当前前台包名（用于判断要不要轮询）。 */
    @Volatile
    private var foregroundPkg = ""

    /** 后台线程（专用于轮询，不占用主线程）。 */
    // ══════════ 事件处理线程（ANR 修复的核心）══════════
    //
    // onAccessibilityEvent 在主线程，绝不能在那里遍历节点树
    // （每次 150+ 次 IPC，事件每秒几十个 → 主线程占满 → ANR）。
    // 所有真正的处理都丢到这个线程。

    private var eventThread: android.os.HandlerThread? = null
    private var eventHandler: android.os.Handler? = null

    /** 每个包上次处理事件的时间（去重用）。同一包 300ms 内只处理一次。 */
    private val lastEventProcAt = HashMap<String, Long>()

    /** 服务是否还活着（后台任务里检查，避免用已销毁的 service）。 */
    @Volatile
    private var isServiceAlive = false

        private var pollThread: android.os.HandlerThread? = null
    private var pollHandler: android.os.Handler? = null

    /** 上一次轮询耗时（用于自适应跳过）。 */
    private var lastPollCostMs = 0L

    /** 轮询任务。 */
    private val pollTask = object : Runnable {
        override fun run() {
            if (!polling) return
            val t0 = System.currentTimeMillis()
            try {
                // 上一轮太慢 → 跳过这轮，避免堆积
                if (lastPollCostMs > POLL_TIME_LIMIT_MS) {
                    Diag.log("assist", "轮询跳过（上轮 ${lastPollCostMs}ms 超限）")
                } else {
                    val enabled = AppSettings.assistantBridgeOn(this@TapAgentService)
                    if (enabled) {
                        val pkgs = AppSettings.assistantPkgs(this@TapAgentService)
                        val fp = foregroundPkg
                        // 排除自己：我们自己的界面写着"无障碍守护"，会命中"守护"
                            val isSelf = fp == packageName || fp.startsWith(packageName + ".")
                            val isAssistant = !isSelf &&
                                pkgs.any { fp == it || fp.startsWith(it + ".") }
                        if (isAssistant) {
                            val text = dumpAllText(fast = true)
                            if (text.isNotEmpty()) {
                                AssistantBridge.fireText(text, fp) { kw, action ->
                                    Diag.log("assist", "轮询命中「$kw」→ $action")
                                    Triggers.runAction(this@TapAgentService, action, "assist")
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Diag.log("assist", "轮询异常 ${t.javaClass.simpleName}")
            }
            lastPollCostMs = System.currentTimeMillis() - t0
            if (polling) {
                // 助手事件过期 → 自行停止（避免一直耗电）
                val age = System.currentTimeMillis() - lastAssistantEventAt
                if (lastAssistantEventAt > 0 && age > ASSISTANT_EVENT_TTL_MS) {
                    stopPolling()
                    return
                }
                pollHandler?.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    /** 轮询计数，用于限流诊断日志。 */
    private var pollCount = 0

    /**
     * 读所有窗口的文字（轮询和事件共用）。
     *
     * 带诊断：每 5 次记录一次「窗口数 / 字符数」，
     * 用于判断是拿不到窗口，还是拿到窗口但没文字。
     */
    private fun dumpAllText(fast: Boolean = false): String {
        val sb = StringBuilder()
        var winCount = 0
        var rootOk = 0
        var activeOk = false

        runCatching {
            val active = rootInActiveWindow
            if (active != null) {
                try {
                    activeOk = true
                    val s = AssistantBridge.collectText(active, maxDepth = if (fast) 10 else 14)
                    if (s.isNotEmpty()) sb.append(s).append(' ')
                } finally {
                    runCatching { active.recycle() }
                }
            }
        }
        runCatching {
            val ws = windows
            if (ws != null) {
                winCount = ws.size
                ws.forEach { w ->
                    // 窗口根节点同样是系统资源，用完 recycle
                    val r = runCatching { w.root }.getOrNull()
                    if (r != null) {
                        try {
                            rootOk++
                            val s = AssistantBridge.collectText(r, maxDepth = if (fast) 10 else 14)
                            if (s.isNotEmpty() && !sb.contains(s)) {
                                sb.append(s).append(' ')
                            }
                        } finally {
                            runCatching { r.recycle() }
                        }
                    }
                }
            }
        }

        val text = sb.toString().trim()

        // 每 10 次记一次，带上实际文字（截 200 字），方便排查读到了什么
        pollCount++
        if (pollCount % 10 == 0) {
            Diag.log(
                "assist",
                "轮询#$pollCount 字符=${text.length} 内容=[${text.take(200)}]"
            )
        }

        return text
    }

    /**
     * 开始轮询（幂等）。
     *
     * 在独立后台线程跑 —— 绝不能放主线程，否则无障碍节点的跨进程调用
     * 会把主线程堵死，产生 ANR（实测踩过 3 次）。
     */
    /**
     * 主动轮询 —— 已禁用。
     *
     * ══ 为什么禁用 ══
     *
     * 加入轮询后 ANR 从 09:16 持续到 11:28，每 5-10 分钟一次，
     * 两个无障碍服务都崩了（Crashed services）。
     *
     * 根因：无障碍节点树遍历是跨进程 binder 调用，
     * 读所有窗口一次 = 150+ 次 IPC，每 1.2 秒一次 = 每秒 125 次。
     * 而 AccessibilityService 的回调在同一线程串行处理，
     * IPC 排队 → 回调积压 → ANR。
     *
     * 即使在后台线程也无效：无障碍框架内部有全局锁，
     * 后台 IPC 会阻塞主线程的事件分发。
     *
     * 所以彻底关掉。回归纯事件驱动 —— 只处理真正到达的事件，
     * 不主动遍历树。
     */
    private fun startPolling() {
        // 空实现：轮询已禁用，保留调用点避免大改
        return
    }

    /** 被禁用的轮询实现（保留备查，不再调用）。 */
    @Suppress("unused")
    private fun startPollingLegacy() {
        if (polling) return
        polling = true

        // 懒创建后台线程
        if (pollThread == null) {
            pollThread = android.os.HandlerThread("a11y-poll").apply {
                priority = android.os.Process.THREAD_PRIORITY_BACKGROUND
                start()
            }
            pollHandler = android.os.Handler(pollThread!!.looper)
        }

        Diag.log("assist", "开始轮询（前台=$foregroundPkg，后台线程）")
        pollHandler?.removeCallbacks(pollTask)
        pollHandler?.postDelayed(pollTask, POLL_INTERVAL_MS)
    }

    /** 停止轮询。 */
    private fun stopPolling() {
        if (!polling) return
        polling = false
        pollHandler?.removeCallbacks(pollTask)
        Diag.log("assist", "停止轮询")
    }

    /** 彻底销毁线程（onDestroy 时调）。 */
    private fun destroyPollThread() {
        stopPolling()
        pollThread?.quitSafely()
        pollThread = null
        pollHandler = null
    }

        /** 诊断：每个包名上次记录事件的时间，用于限流。 */
    private val diagPkgAt = HashMap<String, Long>()

    override fun onServiceConnected() {
        // 启动事件处理线程
        isServiceAlive = true
        if (eventThread == null) {
            eventThread = android.os.HandlerThread("a11y-event").apply {
                priority = android.os.Process.THREAD_PRIORITY_BACKGROUND
                start()
            }
            eventHandler = android.os.Handler(eventThread!!.looper)
            Diag.log("assist", "事件线程启动")
        }

        super.onServiceConnected()
        Diag.init(this)
        instance = this
        // 状态指纹里有「点按代理在不在」这一项，连上就立刻通知界面，
        // 否则要等兜底轮询（用户原话「这些全的都是 3 秒」）。
        StateSignal.notifyChanged()
        Diag.log("tapagent", "connected")
        SvcRepo.prefs(this).edit()
            .putBoolean("tap_ever_on", true)
            .putBoolean("tap_desired_on", true)
            .apply()
        // 助手桥接需要 context 读配置
        AssistantBridge.appContext = applicationContext

        resetGestureCounters()
        BackTapRuntime.acquire(this, BackTapRuntime.OWNER_TAPAGENT)
        registerScreenReceiver()
        // 启动摇一摇监听。
        // 早期这里漏了这行 —— startShake() 只在 reloadShake() 里被调，
        // 而 reloadShake 只有用户去设置页改摇一摇参数时才触发。
        // 结果：开机后摇一摇完全不工作，除非手动开关一次。
        startShake()
    }

    /** 设置页改动摇一摇参数后调用。 */
    fun reloadShake() {
        shake?.stop()
        shake = null
        startShake()
    }

    private fun startShake() {
        shake?.stop()
        shake = null
        val w = ShakeWatcher(this) {
            Triggers.runAction(this, AppSettings.shakeTarget(this), "shake")
        }
        shake = w
        w.start()
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        // 熄屏后可能隔很久才亮屏，旧计数必须先清零，避免亮屏后一次按键就“凑成双击”
                        resetGestureCounters()
                        Triggers.runAction(this@TapAgentService, AppSettings.lockAction(this@TapAgentService), "lock")
                    }
                    Intent.ACTION_SCREEN_ON ->
                        Triggers.runAction(this@TapAgentService, AppSettings.unlockAction(this@TapAgentService), "unlock")
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(r, f)
            }
        }.onFailure { Diag.log("screen", "register failed: ${it.message}") }
        screenReceiver = r
    }

    /**
     * 音量键触发：只走 AccessibilityService.onKeyEvent（唯一零权限路径）。
     * 不使用 MediaSession（需要本应用持有媒体会话并争夺媒体按钮焦点，后台会被抢走），
     * 也不用 Shizuku/root 的 input keyevent 注入（属于静默提权）。
     * 始终 return false，不消费按键 —— 系统音量照常调节。
     *
     * 触发不是「第二下立即执行」，而是进入确认期后再执行：
     * 用户调音量时通常连按 3–5 下，若第二下就触发，几乎每次调音量都会误触发手势。
     * 现在按到第 3 下即判定为调音量并取消；只有恰好两下才在确认期后触发。
     */
    /**
     * 音量键判定。
     *
     * ══ 与「调音量」的冲突，靠三层机制隔离 ══
     *
     * 1. **上下键互斥**：同一序列里混按上/下 = 用户在调音量（想大声又嫌太大声），
     *    两个序列一起作废。真手势不会上下混按。
     *
     * 2. **连按上限**：按到第 4 下判为调音量，整串作废（见 KeyPressLogic.MAX_COMBO）。
     *
     * 3. **确认期**：第 2 下不立即执行，等 win 毫秒看有没有第 3 下。
     *    调音量的人通常会在确认期内继续按第 4 下 → 被第 2 条拦掉。
     *
     * 另外始终 `return false`，不消费按键 —— 系统音量照常调节，
     * 手势只是在"顺手"判断，绝不阻止用户改音量。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        // 总开关关闭时：不仅不响应，还要清掉可能残留的计数与待触发任务。
        // 否则「双击一下 → 立刻关开关」的情况下，已排队的确认任务仍会延迟执行。
        if (!AppSettings.volKeyOn(this)) {
            if (upCount != 0 || downCount != 0) resetGestureCounters()
            return false
        }
        val now = SystemClock.uptimeMillis()
        val win = AppSettings.volWindowMs(this)

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                // 只要「双击或三击」任一目标有效就响应。
                // 早期版本要求双击目标必须非空，导致「只配了三击」时完全不响应。
                val dbl = AppSettings.volUpTarget(this)
                val triple = AppSettings.volUpTripleTarget(this)
                if ((dbl.isEmpty() || sameComp(dbl)) && (triple.isEmpty() || sameComp(triple)))
                    return false
                // ↓ 互斥：下键序列还在进行中就说明在调音量
                if (downCount > 0 && now - downFirst < KeyPressLogic.VOLUME_WINDOW_MS) {
                    Diag.log("volkey", "上下混按 → 判为调音量，两个序列都作废")
                    resetGestureCounters()
                    return false
                }
                val r = KeyPressLogic.press(
                    upCount, upFirst, upLast, now, win, upRapid, upRapidFirst
                )
                upCount = r.count
                upFirst = r.firstTs
                upLast = r.lastTs
                upRapid = r.rapidCount
                upRapidFirst = r.rapidFirst
                if (r.cancelled) {
                    Diag.log("volkey", "UP 连按达 ${KeyPressLogic.MAX_COMBO} 次 → 判为调音量，取消")
                    cancelPending(Pending.UP)
                } else if (r.pendingFire) {
                    // 等待时间 = 窗口剩余量（保证整串总耗时不超过设定值）
                    scheduleConfirm(Pending.UP, dbl, triple, r.waitMs)
                }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val dbl = AppSettings.volDownTarget(this)
                val triple = AppSettings.volDownTripleTarget(this)
                if ((dbl.isEmpty() || sameComp(dbl)) && (triple.isEmpty() || sameComp(triple)))
                    return false
                // ↓ 互斥：上键序列还在进行中就说明在调音量
                if (upCount > 0 && now - upFirst < KeyPressLogic.VOLUME_WINDOW_MS) {
                    Diag.log("volkey", "上下混按 → 判为调音量，两个序列都作废")
                    resetGestureCounters()
                    return false
                }
                val r = KeyPressLogic.press(
                    downCount, downFirst, downLast, now, win, downRapid, downRapidFirst
                )
                downCount = r.count
                downFirst = r.firstTs
                downLast = r.lastTs
                downRapid = r.rapidCount
                downRapidFirst = r.rapidFirst
                if (r.cancelled) {
                    Diag.log("volkey", "DOWN 连按达 ${KeyPressLogic.MAX_COMBO} 次 → 判为调音量，取消")
                    cancelPending(Pending.DOWN)
                } else if (r.pendingFire) {
                    scheduleConfirm(Pending.DOWN, dbl, triple, r.waitMs)
                }
            }
        }
        return false
    }

    /**
     * 音量键开关状态变化时调用（设置页切换开关后）。
     * 关闭时清空计数与待触发任务，确保不会残留一次「幽灵触发」。
     */
    fun onVolKeySwitchChanged() {
        if (!AppSettings.volKeyOn(this)) {
            resetGestureCounters()
            Diag.log("volkey", "开关关闭 → 已清空计数与待触发")
        }
    }

    /** 待确认的触发起源。 */
    private enum class Pending { UP, DOWN }

    private val pendingRunnable = HashMap<Pending, Runnable>()

    /**
     * 安排一次「确认期后判定」。
     *
     * 到期时读取当时的 count：
     *   2 → 执行双击目标
     *   3 → 执行三击目标（若未配置三击目标则退回双击目标，避免「按三下没反应」）
     */
    private fun scheduleConfirm(
        which: Pending,
        dblTarget: String,
        tripleTarget: String,
        waitMs: Long
    ) {
        cancelPending(which)
        val r = Runnable {
            pendingRunnable.remove(which)
            val cur = if (which == Pending.UP) {
                KeyPressLogic.Result(upCount, upFirst, upLast, true, false, 0, upRapid, upRapidFirst)
            } else {
                KeyPressLogic.Result(downCount, downFirst, downLast, true, false, 0, downRapid, downRapidFirst)
            }
            val taps = KeyPressLogic.resolve(cur)
            if (which == Pending.UP) { upCount = 0; upRapid = 0; upRapidFirst = 0L }
            else { downCount = 0; downRapid = 0; downRapidFirst = 0L }
            if (taps == 0) return@Runnable

            // 选目标：三击优先用三击目标，回落到双击；双击则用双击目标，回落到三击
            val target = if (taps == 3) {
                if (tripleTarget.isNotEmpty() && !sameComp(tripleTarget)) tripleTarget
                else if (dblTarget.isNotEmpty() && !sameComp(dblTarget)) dblTarget
                else ""
            } else {
                if (dblTarget.isNotEmpty() && !sameComp(dblTarget)) dblTarget
                else if (tripleTarget.isNotEmpty() && !sameComp(tripleTarget)) tripleTarget
                else ""
            }
            if (target.isEmpty()) {
                Diag.log("volkey", "${taps}连 但没有可用目标")
                return@Runnable
            }
            val src = "vol" + (if (which == Pending.UP) "up" else "down")
            Diag.log("volkey", "${taps}连 ${if (which == Pending.UP) "UP" else "DOWN"} → $target")
            Triggers.runAction(this, target, src)
        }
        pendingRunnable[which] = r
        // 只等「窗口剩余时间」：这样整串手势的总耗时严格不超过用户设定的窗口值
        mainHandler.postDelayed(r, waitMs)
    }

    private fun cancelPending(which: Pending) {
        pendingRunnable.remove(which)?.let { mainHandler.removeCallbacks(it) }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 服务重连 / 熄屏 / 销毁时清零，确保复活不会带着旧计数误触发。 */
    /**
     * 在屏幕坐标处模拟一次点击（注入真实触摸事件）。
     *
     * ── 为什么需要它（用户实测结论）──
     *
     * "不能用普通点击，普通点击点击不了，因为带着无障碍图片软件的时候
     *  它点不了，搞个模拟点击就能点击过去。"
     *
     * 读屏类应用（TalkBack / 解说等）会拦截 AccessibilityNodeInfo.ACTION_CLICK
     * 到部分界面树，导致系统对话框的按钮点不动。
     * AccessibilityService.dispatchGesture 注入的是真实触摸事件，
     * 走的是输入系统，不经过无障碍节点动作那层，所以能穿透。
     *
     * @return 是否成功派发（不等于点击生效，生效由调用方回读校验）
     */
    fun tapByGesture(x: Float, y: Float): Boolean {
        return runCatching {
            val path = android.graphics.Path().apply { moveTo(x, y) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
                path, 0L, 60L
            )
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke)
                .build()

            var ok = false
            val latch = java.util.concurrent.CountDownLatch(1)
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: android.accessibilityservice.GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(g: android.accessibilityservice.GestureDescription?) {
                    ok = false
                    latch.countDown()
                }
            }, null)
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            ok
        }.getOrDefault(false)
    }

    /**
     * 自动点掉系统的「无障碍权限」确认弹窗。
     *
     * 弹窗样式：
     *   检测到「无障碍守护」获取无障碍权限
     *   [关闭无障碍]        ← 危险按钮
     *   [保持开启]          ← 要点这个
     *
     * ── 为什么要公开这个方法 ──
     *
     * 原来只有 TapAgentProvider（点按路由）会确认弹窗。
     * 但设备直写权限时走的是 ToggleRouter 直写路径，不经过 TapAgentProvider，
     * 于是每次改设置都弹出这个框要手动点（累计到 4 次）。
     *
     * 无障碍服务本身有 dispatchGesture 能力，是唯一能可靠点掉它的地方
     * （读屏会拦截 ACTION_CLICK，必须模拟真实触摸）。
     */
    fun dismissA11yConfirm() {
        val sysPkgs = listOf(
            "android", "com.android.systemui", "com.android.settings",
            "com.oplus.safecenter", "com.oplus.security", "com.coloros.safecenter",
            "com.miui.securitycenter", "com.huawei.systemmanager",
            "com.vivo.permissionmanager", "com.samsung.android.lool",
            "com.hihonor.systemmanager"
        )
        val okTexts = listOf(
            "保持开启", "保持启用", "保持打开", "保留", "继续",
            "允许", "确定", "同意", "开启",
            "Allow", "OK", "Keep on", "Enable", "Continue"
        )

        Diag.log("guard", "开始查找权限弹窗")

        // ══ 诊断：打印所有窗口的包名 ══
        //
        // 弹窗找不到时，需要知道 AccessibilityService.windows 里有什么。
        runCatching {
            val actRoot = rootInActiveWindow
            val actPkg = actRoot?.packageName?.toString().orEmpty()
            Diag.log("guard", "  rootInActiveWindow = ${actPkg.ifEmpty { "(null)" }}")
            runCatching { actRoot?.recycle() }

            val ws = windows
            Diag.log("guard", "  windows 数量 = ${ws?.size ?: 0}")
            ws?.forEachIndexed { i, w ->
                val r = runCatching { w.root }.getOrNull()
                val pkg = r?.packageName?.toString().orEmpty()
                val texts = ArrayList<String>()
                if (r != null) {
                    runCatching {
                        bfsNode(r) { n ->
                            val tx = n.text?.toString()?.trim().orEmpty()
                            if (tx.isNotEmpty() && texts.size < 6) texts.add(tx.take(12))
                            false
                        }
                    }
                    runCatching { r.recycle() }
                }
                Diag.log("guard", "  win[$i] pkg=$pkg texts=${texts.joinToString("|")}")
            }
        }.onFailure {
            Diag.log("guard", "  窗口诊断失败: ${it.message}")
        }

        repeat(12) {
            // ── 关键改动：遍历所有窗口，不只 rootInActiveWindow ──
            //
            // rootInActiveWindow 常常返回我们自己 App 的窗口，
            // 导致包名校验直接失败、永远点不到弹窗（实测踩过）。
            val allRoots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            runCatching { rootInActiveWindow }?.getOrNull()?.let { allRoots.add(it) }
            runCatching {
                windows?.forEach { w ->
                    runCatching { w.root }.getOrNull()?.let { allRoots.add(it) }
                }
            }

            for (root in allRoots) {
                val pkg = root.packageName?.toString().orEmpty()
                val isSystem = sysPkgs.any { pkg == it || pkg.startsWith(it + ".") }
                // 放宽：不强制系统包，因为 ColorOS 弹窗可能挂在安全中心等位置。
                // 但要有「保持开启」这类文案才点，避免误点普通界面。
                if (!isSystem) {
                    // 非系统包：只接受非常明确的弹窗文案组合
                    val hasKeep = bfsNode(root) { n ->
                        n.text?.toString()?.trim() == "保持开启"
                    } != null
                    if (!hasKeep) continue
                }

                val target = okTexts.firstNotNullOfOrNull { txt ->
                    bfsNode(root) { n ->
                        val s = n.text?.toString().orEmpty().trim()
                        s == txt && s.length <= 8
                    }
                } ?: continue

                if (clickNodeSmart(target)) {
                    Diag.log("guard", "✓ 自动确认权限弹窗 ok=${target.text} pkg=$pkg")
                    android.os.SystemClock.sleep(A11yTiming.DIALOG_DISMISS_MS)
                    return
                }
            }

            android.os.SystemClock.sleep(A11yTiming.DIALOG_POLL_MS)
        }
        Diag.log("guard", "未找到权限弹窗（多数情况本来就不弹）")
    }

    /**
     * 扫描当前屏幕上所有「有文字的节点」的 viewId。
     *
     * 用途：找出语音助手把识别结果放在哪个 viewId 里。
     * 知道 viewId 后就能用 findAccessibilityNodeInfosByViewId 精确定位，
     * 不再遍历整棵树（这是 VoiceTrigger 的做法，也是避免 ANR 的关键）。
     */
    fun dumpViewIds(): String {
        val sb = StringBuilder()
        val seen = LinkedHashSet<String>()

        fun walk(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            runCatching {
                val id = node.viewIdResourceName.orEmpty()
                val txt = node.text?.toString()?.trim().orEmpty()
                if (id.isNotEmpty() && txt.isNotEmpty()) {
                    val key = "$id|$txt"
                    if (seen.add(key)) {
                        sb.append(id.substringAfter(":id/")).append("  ->  ")
                            .append(txt.take(40)).append(System.lineSeparator())
                    }
                }
            }
            runCatching {
                for (i in 0 until node.childCount) {
                    val c = runCatching { node.getChild(i) }.getOrNull()
                    if (c != null) {
                        try {
                            walk(c, depth + 1)
                        } finally {
                            runCatching { c.recycle() }
                        }
                    }
                }
            }
        }

        runCatching { walk(rootInActiveWindow, 0) }
        runCatching {
            windows?.forEach { w ->
                val r = runCatching { w.root }.getOrNull()
                if (r != null) {
                    try {
                        walk(r, 0)
                    } finally {
                        runCatching { r.recycle() }
                    }
                }
            }
        }

        return sb.toString().trim().ifEmpty {
            "（没有找到带 viewId 的文字节点）\n\n" +
                "可能原因：\n" +
                "· 当前界面没有文字\n" +
                "· 该 App 的节点没有 viewId"
        }
    }

        /**
     * 导出当前屏幕上所有能读到的文字（供诊断页显示）。
     *
     * 这是判断「无障碍到底能读到什么」的唯一可靠方法：
     * 用户对着某个 App 说话，看这里有没有出现文字。
     */
    fun dumpScreenText(): String {
        val sb = StringBuilder()

        fun addRoot(tag: String, root: android.view.accessibility.AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = root.packageName?.toString().orEmpty()
            val txt = runCatching { AssistantBridge.collectText(root) }.getOrDefault("")
            if (txt.isNotBlank()) {
                sb.append("[$tag $pkg] ").append(txt.take(300)).append('\n')
            }
        }

        runCatching { addRoot("活动窗口", rootInActiveWindow) }
        runCatching {
            windows?.forEachIndexed { i, w ->
                runCatching { addRoot("窗口$i", w.root) }
            }
        }

        return sb.toString().trim().ifEmpty {
            "（读不到任何文字）\n\n" +
                "当前活动窗口可能是不可见的浮层，或者内容是图片/画布。"
        }
    }

        /**
     * 在系统设置页里找一个文字匹配的条目并点它。
     *
     * 用于自动化「开发者选项 → 无线调试 → 使用配对码配对设备」这条路径，
     * 因为这台 OPPO 设备没有可用 intent 直接跳到无线调试页。
     *
     * @param texts 候选文字（按优先级）
     * @param timeoutMs 最多等多久（页面加载需要时间）
     * @return 是否点到了
     */
    fun clickSettingEntry(texts: List<String>, timeoutMs: Long = 6000): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
            runCatching {
                windows?.forEach { w -> runCatching { w.root }.getOrNull()?.let { roots.add(it) } }
            }

            for (root in roots) {
                val pkg = root.packageName?.toString().orEmpty()
                // 只在系统设置里操作，别在别的 App 里乱点
                if (!pkg.contains("settings")) continue

                for (want in texts) {
                    val node = bfsNode(root) { n ->
                        val s = n.text?.toString().orEmpty().trim()
                        s == want || (s.startsWith(want) && s.length <= want.length + 12)
                    }
                    if (node != null && clickNodeSmart(node)) {
                        Diag.log("grant", "✓ 点击设置项「${node.text}」")
                        android.os.SystemClock.sleep(A11yTiming.SETTINGS_ITEM_SETTLE_MS)
                        return true
                    }
                }
            }
            android.os.SystemClock.sleep(A11yTiming.SETTINGS_ITEM_POLL_MS)
        }
        Diag.log("grant", "未找到设置项 ${texts.joinToString("/")}")
        return false
    }

                /** 广度优先找节点。 */
    private fun bfsNode(
        root: android.view.accessibility.AccessibilityNodeInfo,
        predicate: (android.view.accessibility.AccessibilityNodeInfo) -> Boolean
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 300) {
            val n = q.removeFirst()
            visited++
            if (predicate(n)) return n
            for (i in 0 until runCatching { n.childCount }.getOrDefault(0)) {
                runCatching { n.getChild(i) }.getOrNull()?.let { q.add(it) }
            }
        }
        return null
    }

    /** 三级点击：CLICK → 父节点 → 模拟手势。 */
    private fun clickNodeSmart(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        if (runCatching { node.performAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
            ) }.getOrDefault(false)
        ) return true

        var p = node.parent
        var d = 0
        while (p != null && d < 5) {
            val pp = p
            if (runCatching { pp.performAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                ) }.getOrDefault(false)
            ) return true
            p = pp.parent
            d++
        }

        val rect = android.graphics.Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (rect.width() > 0 && rect.height() > 0) {
            return tapByGesture(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return false
    }

    private fun resetGestureCounters() {
        upCount = 0
        upFirst = 0L
        upLast = 0L
        upRapid = 0
        upRapidFirst = 0L
        downCount = 0
        downFirst = 0L
        downLast = 0L
        downRapid = 0
        downRapidFirst = 0L
        cancelPending(Pending.UP)
        cancelPending(Pending.DOWN)
    }

    private fun sameComp(target: String): Boolean =
        SvcRepo.normalize(target) == SvcRepo.normalize(COMP)

    /**
     * 当前是否处于多窗口 / 小窗 / 分屏状态。
     *
     * 判据（任一成立即认为是多窗口）：
     *   ① windows 里有 ≥2 个属于不同应用且都可见的窗口
     *   ② 有窗口的边界明显小于屏幕（小窗特征）
     *
     * 为什么不用 Activity.isInMultiWindowMode：
     *   那是 Activity 的方法，我们只能拿到其他应用的无障碍事件，
     *   拿不到它们的 Activity 实例。AccessibilityService.windows 是
     *   唯一能跨应用判断的方式。
     */
    fun isInMultiWindow(): Boolean = runCatching {
        val ws = windows ?: return@runCatching false
        if (ws.size < 2) return@runCatching false

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        // 收集可见窗口的信息
        val visible = ws.mapNotNull { w ->
            if (!w.isActive) return@mapNotNull null
            val root = w.root ?: return@mapNotNull null
            val rect = android.graphics.Rect()
            root.getBoundsInScreen(rect)
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isEmpty() || rect.isEmpty) return@mapNotNull null
            Triple(pkg, rect, w)
        }

        if (visible.size < 2) return@runCatching false

        // ① 不同包名的可见窗口 ≥2 → 多窗口
        val distinctPkgs = visible.map { it.first }.distinct()
        if (distinctPkgs.size >= 2) {
            // 排除「输入法 + 应用」这种正常情况
            val imePkgs = visible.map { it.first }.filter { p ->
                p.contains("inputmethod") || p.contains("ime") ||
                    p.contains("input.oppo") || p.contains("doubaoime")
            }.toSet()
            val appPkgs = distinctPkgs.filter { it !in imePkgs }
            if (appPkgs.size >= 2) {
                Diag.log("appbind", "多窗口判定：可见应用窗口 " + appPkgs.joinToString(","))
                return@runCatching true
            }
        }

        // ② 有窗口明显小于屏幕（小窗）→ 也算
        val hasSmallWindow = visible.any { (_, r, _) ->
            val wRatio = r.width().toFloat() / screenW
            val hRatio = r.height().toFloat() / screenH
            // 宽或高任一项小于 85% 且不是输入法区域
            (wRatio < 0.85f || hRatio < 0.85f) &&
                r.height() > screenH * 0.15f   // 排除输入法条这种很矮的
        }
        if (hasSmallWindow) {
            Diag.log("appbind", "小窗判定：检测到非全屏窗口")
            return@runCatching true
        }

        false
    }.getOrDefault(false)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // ══════════════════════════════════════════════════════════════
        // 【关键】这个回调运行在主线程，绝不能在里面对节点树做任何操作
        //
        // 踩过的坑（ANR 的真正原因）：
        //   原来这里直接调 readAllWindows()，而它要遍历所有窗口的节点树：
        //       rootInActiveWindow + collectText（深度遍历）
        //       windows + 每窗口 root + collectText（深度遍历）
        //   每次 = 150+ 次跨进程 binder IPC。
        //   而事件极频繁（日志显示每秒几十个），
        //   主线程每秒要做几千次 IPC → 输入事件排不上队 →
        //   "Input dispatching timed out (Waited 5000ms)" → ANR。
        //
        //   实测 ANR 时间：09:16 / 09:21 / 09:29 / 09:36 / 09:42 /
        //                 10:17 / 10:26 / 11:27 / 11:28 / 13:33 / 13:35 / 13:53
        //
        // 现在：主线程只记录「哪个包、什么事件」，然后丢给后台线程。
        // ══════════════════════════════════════════════════════════════

        val evtPkg = event.packageName?.toString().orEmpty()
        if (evtPkg.isEmpty()) return

        val evtType = event.eventType
        val evtText = event.text?.joinToString("|")?.take(40).orEmpty()

        // ── 前台变化 → 决定要不要轮询 ──
        //
        // 注意：这段也**不在主线程做**。AppSettings.assistantPkgs() 命中缓存时
        // 是纯内存，但缓存过期（60 秒）时要走 AssistantBridge.discoverAssistantPkgs()
        // 扫全机包名（几十次 PackageManager IPC）。
        // 原来这里对**每一个事件**都调用（不只是窗口切换），
        // 一旦赶在扫包那一拍上，主线程就被拖住 → ANR。
        //
        // 现在统一交给事件线程（见 postForegroundChanged）。
        if (evtType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastAppPkg = evtPkg

            // ══ 按应用自动切换读屏 + 静默应用（2026-12-09 稳定性体检 P0-1）══
            //
            // 用户原话：「打开微信自动切到某个读屏，打开读书自动切到另一个」
            //
            // 这一段原来在**无障碍主线程**同步执行，注释里写着
            // 「读 SharedPreferences 判断有无绑定（纯内存，快）」——
            // 但实际不是：
            //   · AppSettings.assistantPkgs()  缓存过期时要扫包（PackageManager IPC）
            //   · AppReaderBinding.onForegroundApp() 要读绑定表、算桌面包名
            //     （resolveActivity = IPC），修复前还会调 SvcRepo.all()
            //     两次（78 次 IPC + 44 次图标解码）
            //   · SilenceApps.onForegroundApp() 读静默表
            // 主线程每秒几十个窗口事件 → 必然 "Input dispatching timed out" → ANR。
            //
            // 现在：主线程只做两件无需 IPC 的事 —— 记下包名、取多窗口标志
            // （isInMultiWindow 是框架本地 getter），其余全部 post 到事件线程。
            //
            // 顺序有保证：事件线程是单线程 FIFO，
            // 防抖依赖的 lastPkg/lastAt 仍然按事件到达顺序更新。
            val inMultiWindow = runCatching { isInMultiWindow() }.getOrDefault(false)

            // 记录前台包名（供 daemon 在进程被杀后判断是否该恢复读屏）
            // 用内存变量交给后台线程写，主线程不碰 prefs。
            postForegroundChanged(evtPkg, inMultiWindow)
        }

        // ── 弹窗自动确认（事件驱动，最可靠）──
        //
        // 踩过的坑：原来只在 toggle 成功后调一次 dismissA11yConfirm()，
        // 但 ColorOS 的弹窗是**异步延迟**出现的（写 secure settings 后
        // 1-3 秒才弹），那时确认逻辑已经跑完了 → 弹窗留在屏幕上。
        //
        // 而且 GuardService 的自检/补回也会写 secure settings → 也弹窗，
        // 那条路径完全没有确认逻辑。
        //
        // 现在：无障碍服务监听事件，一看到弹窗特征就点掉。
        // 这是最可靠的时机 —— 弹窗出现的瞬间我们就能收到事件。
        if (evtPkg in A11Y_POPUP_PKGS && !dismissingPopup) {
            // 先看事件里有没有弹窗文案
            val hasPopupText = event.text?.any { txt ->
                val s = txt?.toString().orEmpty()
                s.contains("检测到") || s.contains("获取无障碍权限") ||
                    s.contains("保持开启") || s.contains("关闭无障碍")
            } ?: false

            if (hasPopupText) {
                dismissingPopup = true
                Diag.log("guard", "检测到无障碍权限弹窗（事件），自动确认")
                // 放到事件线程处理，不阻塞主线程
                eventHandler?.post {
                    runCatching { dismissA11yConfirm() }
                    android.os.SystemClock.sleep(A11yTiming.DISMISS_SETTLE_MS)
                    dismissingPopup = false
                }
            }
        }

        // ── 诊断日志（限流，纯内存）──
        val now = System.currentTimeMillis()
        val last = diagPkgAt[evtPkg] ?: 0L
        if (now - last > 10_000L) {
            diagPkgAt[evtPkg] = now
            Diag.log(
                "assist",
                "事件 $evtPkg type=$evtType " +
                    "text=${if (evtText.isEmpty()) "(空)" else evtText.take(30)}"
            )
        }

        // ── 重活全部丢后台 ──
        //
        // 去重：同一包 300ms 内只处理一次。
        // 事件风暴时（每秒几十个）能减少 90%+ 的无用遍历。
        val lastProc = lastEventProcAt[evtPkg] ?: 0L
        if (now - lastProc < 300L) return
        lastEventProcAt[evtPkg] = now

        dispatchEvent(evtPkg)
    }

    /** 在后台线程处理一个事件（读窗口 → 匹配 → 执行）。 */
    private fun dispatchEvent(evtPkg: String) {
        val h = eventHandler ?: return
        h.post {
            runCatching { processEventOnBg(evtPkg) }
                .onFailure { Diag.log("assist", "后台处理异常: ${it.message}") }
        }
    }

    /**
     * 前台应用变化 → 丢后台线程做「按应用切换读屏」和「静默应用」。
     *
     * ══ 为什么必须异步（2026-12-09 稳定性体检 P0-1）══
     *
     * 这两个函数都不是"纯内存"：
     *   · AppReaderBinding.onForegroundApp → currentReader() 在修复前调
     *     SvcRepo.all()（installed + queried 两路 IPC + 44 次 loadIcon
     *     PNG 解码），而且一次事件里调两次。
     *   · AssistantBridge/SilenceApps 要读多份 SharedPreferences。
     *   · launcherPkg() 要 resolveActivity（IPC）。
     *
     * 而 onAccessibilityEvent 在无障碍主线程上，窗口事件每秒几十个。
     * 主线程被拖住 → 输入事件排队 → "Input dispatching timed out (Waited 5000ms)"。
     * 历史 ANR 记录见本文件 L1286-1295。
     *
     * 事件线程是单线程 FIFO，所以：
     *   · 顺序仍按事件到达顺序（防抖逻辑依赖顺序）
     *   · 前一个包的处理没跑完，后一个包会排队等 —— 行为与同步时一致
     *
     * 失败时只记日志，绝不让异常冒到主线程。
     */
    private fun postForegroundChanged(pkg: String, inMultiWindow: Boolean) {
        val h = eventHandler
        if (h == null) {
            // 事件线程还没起来（onServiceConnected 之前）→ 退化为主线程直调。
            // 这种窗口极窄（服务刚连上），且此时事件量很小。
            runCatching { handleForegroundChanged(pkg, inMultiWindow) }
                .onFailure { Diag.log("appbind", "前台处理异常(同步兜底): ${it.message}") }
            return
        }
        h.post {
            if (!isServiceAlive) return@post
            runCatching { handleForegroundChanged(pkg, inMultiWindow) }
                .onFailure { Diag.log("appbind", "前台处理异常: ${it.message}") }
        }
    }

    /**
     * 前台变化后的实际处理（**只在事件线程或服务未连接时的主线程兜底里跑**）。
     *
     * ══ 静默优先于切换（2026-12-09 稳定性体检 P0-3）══
     *
     * 原实现是两个都调：
     *   AppReaderBinding.onForegroundApp(pkg)   → 可能会切读屏
     *   SilenceApps.onForegroundApp(pkg)        → 可能会关全部读屏
     *
     * 用户原话：「选中的软件只要打开了，这个读屏软件全部关闭，
     *            因为有的银行什么它检测」
     *
     * 语义上静默优先。但两者并发跑会打架：
     *   · 切换线程正在 toggle(target, true)，静默线程同时 toggle(全部, false)
     *     → 目标刚开就被关，或者关完又被开
     *   · 静默保存的「待恢复列表」可能包含一个刚被切走的读屏
     *     → 离开时恢复出一个用户其实不想要的服务
     *
     * 现在显式互斥：静默列表里的应用**完全跳过切换**。
     */
    private fun handleForegroundChanged(pkg: String, inMultiWindow: Boolean) {
        // ① 助手包判定（供轮询开关用）
        val pkgs = AppSettings.assistantPkgs(this)
        if (pkgs.any { pkg == it || pkg.startsWith(it + ".") }) {
            foregroundPkg = pkg
            lastAssistantEventAt = System.currentTimeMillis()
        }

        // ② 记录前台包名（供 daemon 在进程被杀后判断是否该恢复读屏）
        runCatching {
            SvcRepo.prefs(this).edit().putString("last_foreground_pkg", pkg).apply()
        }

        // ③ 静默应用优先：命中就只走静默，绝不参加切换
        val silenced = runCatching { SilenceApps.isSilenceApp(this, pkg) }.getOrDefault(false)
        if (silenced) {
            runCatching { SilenceApps.onForegroundApp(this, pkg) }
                .onFailure { Diag.log("silence", "静默处理异常: ${it.message}") }
            // 静默期间把按应用切换的退出恢复计时器掐掉：
            // 否则 5 秒后恢复计时到期，会把刚关掉的读屏又开回来。
            runCatching { AppReaderBinding.cancelPendingRestore(this, "静默应用 " + pkg) }
            return
        }

        // ④ 按应用切换读屏
        runCatching { AppReaderBinding.onForegroundApp(this, pkg, inMultiWindow) }
            .onFailure { Diag.log("appbind", "切换到绑定读屏失败: ${it.message}") }

        // ⑤ 离开静默应用 → 恢复之前关掉的读屏
        runCatching { SilenceApps.onForegroundApp(this, pkg) }
            .onFailure { Diag.log("silence", "离开静默恢复异常: ${it.message}") }
    }

    /** 后台线程里执行的实际处理。 */
    private fun processEventOnBg(evtPkg: String) {
        // 线程中途可能被销毁
        if (!isServiceAlive) return

        AssistantBridge.appContext = applicationContext
        val enabled = AppSettings.assistantBridgeOn(this)
        if (!enabled) return
        val pkgs = AppSettings.assistantPkgs(this)

        // 只在助手包上读窗口（其他 App 的界面文字会误触，而且没必要读）
        val isAssistant = pkgs.any { evtPkg == it || evtPkg.startsWith(it + ".") }
        if (!isAssistant) return

        val text = readAllWindowsText()
        if (text.isEmpty()) return

        AssistantBridge.fireText(text, evtPkg) { kw, action ->
            Diag.log("assist", "命中「$kw」→ $action")
            Triggers.runAction(this, action, "assist")
        }
    }

    /** 读所有窗口的文字（后台线程专用）。 */
    fun readAllWindowsText(): String {
        val sb = StringBuilder()
        runCatching {
            val r = rootInActiveWindow
            if (r != null) {
                try {
                    val s = AssistantBridge.collectText(r, maxDepth = 10)
                    if (s.isNotEmpty()) sb.append(s).append(' ')
                } finally {
                    runCatching { r.recycle() }
                }
            }
        }
        runCatching {
            windows?.forEach { w ->
                val r = runCatching { w.root }.getOrNull()
                if (r != null) {
                    try {
                        val s = AssistantBridge.collectText(r, maxDepth = 10)
                        if (s.isNotEmpty() && !sb.contains(s)) sb.append(s).append(' ')
                    } finally {
                        runCatching { r.recycle() }
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    override fun onInterrupt() {
        resetGestureCounters()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Diag.log("tapagent", "unbind")
        release()
        Keepalive.requestRepair(this, "tapagent_unbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceAlive = false
        eventHandler?.removeCallbacksAndMessages(null)
        eventThread?.quitSafely()
        eventThread = null
        eventHandler = null

        release()
        Diag.log("tapagent", "onDestroy -> requestRepair")
        Keepalive.requestRepair(this, "tapagent_destroy")
        super.onDestroy()
    }

    private fun release() {
        destroyPollThread()
        instance = null
        // 断开也要立刻通知（否则界面还会显示「已连接」直到下一次轮询）
        StateSignal.notifyChanged()
        resetGestureCounters()
        BackTapRuntime.release(this, BackTapRuntime.OWNER_TAPAGENT)
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
    }
}

class GuardA11yService : AccessibilityService() {
    // ══════════════════════════════════════════════════════════════
    // 语音动作支持（由 VoiceActions 调用）
    // ══════════════════════════════════════════════════════════════

    /**
     * 找符合指定 focus 类型的节点（输入焦点 / 无障碍焦点）。
     */
    fun findFocusNode(focusType: Int): android.view.accessibility.AccessibilityNodeInfo? {
        val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
        runCatching {
            windows?.forEach { w ->
                runCatching { w.root }.getOrNull()?.let { roots.add(it) }
            }
        }

        for (root in roots) {
            val found = runCatching {
                bfsFind(root) { n -> n.isFocused && n.isEditable }
            }.getOrNull()
            if (found != null) return found

            val anyFocus = runCatching { root.findFocus(focusType) }.getOrNull()
            if (anyFocus != null) return anyFocus
        }
        return null
    }

    /** 找第一个可勾选节点（复选框/开关）。 */
    fun findFirstCheckable(): android.view.accessibility.AccessibilityNodeInfo? {
        val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
        runCatching {
            windows?.forEach { w ->
                runCatching { w.root }.getOrNull()?.let { roots.add(it) }
            }
        }
        for (root in roots) {
            val found = runCatching {
                bfsFind(root) { n -> n.isCheckable && n.isVisibleToUser }
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    /** 找第一个可编辑节点（输入框）。 */
    fun findFirstEditable(): android.view.accessibility.AccessibilityNodeInfo? {
        val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
        runCatching {
            windows?.forEach { w ->
                runCatching { w.root }.getOrNull()?.let { roots.add(it) }
            }
        }
        for (root in roots) {
            val found = runCatching {
                bfsFind(root) { n -> n.isEditable && n.isVisibleToUser }
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    /**
     * 滚动收集全屏文字 —— 抓长内容（小说、聊天记录）。
     *
     * 逐屏滚动收集，用 LinkedHashSet 去重，直到：
     *   · 滚动失败（到底了），或
     *   · 连续 2 屏没有新内容，或
     *   · 达到 maxChars / maxScreens 上限
     *
     * @param maxChars  最多收集多少字（防爆内存）
     * @param maxScreens 最多滚几屏
     */
    fun scrollCollectText(
        maxChars: Int = 20000,
        maxScreens: Int = 30,
    ): Pair<String, Int> {
        val seen = LinkedHashSet<String>()
        val sb = StringBuilder()
        var screens = 0
        var noNewCount = 0

        while (screens < maxScreens) {
            // 收集当前屏
            val page = runCatching { readScreenTextClean() }.getOrNull().orEmpty()
            if (page.isNotBlank()) {
                val before = sb.length
                // 按段落切分去重，避免重复拼接
                page.split(' ').forEach { piece ->
                    val p = piece.trim()
                    if (p.isNotEmpty() && seen.add(p)) {
                        sb.append(p).append(' ')
                    }
                }
                if (sb.length == before) noNewCount++ else noNewCount = 0
            }

            if (sb.length >= maxChars) {
                Diag.log("vaction", "滚动收集：达到字数上限 $maxChars")
                break
            }
            if (noNewCount >= 2) {
                Diag.log("vaction", "滚动收集：连续 2 屏无新内容，停止")
                break
            }

            // 向下滚
            val scrolled = scrollForward()
            screens++
            if (!scrolled) {
                Diag.log("vaction", "滚动收集：滚不动了，共 $screens 屏")
                break
            }
            android.os.SystemClock.sleep(A11yTiming.SCROLL_SETTLE_MS)
        }

        Diag.log("vaction", "滚动收集完成：$screens 屏，${sb.length} 字")
        return sb.toString().trim() to screens
    }

        /**
     * 智能取可复制文本 —— 像读屏软件那样"哪里都能复制"。
     *
     * ══════════════════════════════════════════════════════════════
     * 为什么需要
     * ══════════════════════════════════════════════════════════════
     *
     * ACTION_COPY 需要 App 配合，QQ/微信/抖音会返回 true 但不动剪贴板。
     * 读屏软件（TalkBack/TalkMan）不受这个限制，因为它们**自己收集
     * 节点树里的文字**再写剪贴板，根本不依赖 App。
     *
     * 这里复现同样的思路，按优先级找最该复制的东西。
     *
     * @param want 期望的取文模式
     *   "auto"    自动（优先选中文字 > 输入框 > 焦点 > 全屏）
     *   "focus"   只要焦点元素
     *   "screen"  整个屏幕
     * @return 取到的文本 + 来源说明
     */
    fun smartCopyText(want: String = "auto"): Pair<String, String> {
        // ── ① 输入框有内容（用户说"复制"最常见就是复制输入框）──
        if (want == "auto" || want == "focus") {
            val edit = findFocusNode(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditable()
            if (edit != null) {
                val txt = runCatching { nodeText(edit) }.getOrNull().orEmpty()
                if (txt.isNotBlank()) {
                    // 有选区就只复制选中部分
                    val s = runCatching { edit.textSelectionStart }.getOrDefault(-1)
                    val e = runCatching { edit.textSelectionEnd }.getOrDefault(-1)
                    if (s >= 0 && e > s && e <= txt.length) {
                        return txt.substring(s, e) to "选中部分"
                    }
                    return txt to "输入框"
                }
            }
        }

        // ── ② 焦点元素的文字（读屏标准行为）──
        if (want == "auto" || want == "focus") {
            val f = findFocusNode(
                android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY
            )
            if (f != null) {
                val txt = runCatching { nodeText(f) }.getOrNull().orEmpty()
                // 过滤掉太短的噪音（状态栏时间、菜单项等）
                if (txt.isNotBlank() && txt.length >= 2) return txt to "焦点元素"
            }
        }

        // ── ③ isSelected 的节点 ──
        if (want == "auto") {
            val sel = runCatching { selectedText() }.getOrNull().orEmpty()
            if (sel.isNotBlank()) return sel to "选中文字"
        }

        // ── ④ 整屏兜底（过滤掉状态栏/桌面图标等噪音）──
        if (want == "auto" || want == "screen") {
            val all = readScreenTextClean()
            if (all.isNotBlank()) return all to "整屏文本"
        }

        return "" to "没取到"
    }

    /**
     * 取节点自己的文字（不含子节点）。
     *
     * 有些输入框 text=null 但子节点有字（QQ 就是这样）。
     */
    private fun nodeText(n: android.view.accessibility.AccessibilityNodeInfo): String {
        val own = runCatching { n.text?.toString().orEmpty() }.getOrDefault("")
        if (own.isNotBlank()) return own

        // 退化：读子节点
        val sb = StringBuilder()
        runCatching {
            for (i in 0 until n.childCount) {
                n.getChild(i)?.text?.toString()?.let { if (it.isNotBlank()) sb.append(it) }
            }
        }
        return sb.toString()
    }

    /**
     * 取当前选中的文字。
     *
     * 输入框里有选区 → 取选中部分。
     * 普通文本节点 → 取它整段（读屏通常整段复制）。
     */
    private fun selectedText(): String {
        val edit = findFocusNode(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
        if (edit != null) {
            val s = runCatching { edit.textSelectionStart }.getOrDefault(-1)
            val e = runCatching { edit.textSelectionEnd }.getOrDefault(-1)
            if (s >= 0 && e > s) {
                val full = nodeText(edit)
                if (full.isNotEmpty() && e <= full.length) {
                    return full.substring(s, e)
                }
            }
        }

        // 找 isSelected 的节点
        val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
        for (root in roots) {
            val found = runCatching {
                bfsFind(root) { n -> n.isSelected && nodeHasText(n) }
            }.getOrNull()
            if (found != null) {
                val txt = nodeText(found)
                if (txt.isNotBlank()) return txt
            }
        }
        return ""
    }

    /** 节点是否有自己的文字（不递归）。 */
    private fun nodeHasText(n: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val own = runCatching { n.text?.toString().orEmpty() }.getOrDefault("")
        if (own.isNotBlank()) return true
        return runCatching {
            (0 until n.childCount).any {
                n.getChild(it)?.text?.toString()?.isNotBlank() == true
            }
        }.getOrDefault(false)
    }

        /**
     * 读当前焦点元素的文字。
     */
    fun readFocusedText(): String {
        val node = findFocusNode(
            android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY
        ) ?: findFocusNode(
            android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT
        ) ?: return ""

        val sb = StringBuilder()
        runCatching {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it) }
            node.contentDescription?.toString()?.takeIf {
                it.isNotBlank() && !sb.contains(it)
            }?.let { if (sb.isNotEmpty()) sb.append('，'); sb.append(it) }
        }
        return sb.toString()
    }

    /**
     * 读通知栏的文字。
     *
     * 通知在 com.android.systemui 的窗口里，遍历它的节点取标题和内容。
     */
    fun readNotificationsText(): String {
        val sb = StringBuilder()
        runCatching {
            windows?.forEach { w ->
                val pkg = w.root?.packageName?.toString().orEmpty()
                if (pkg == "com.android.systemui") {
                    runCatching {
                        val txt = AssistantBridge.collectText(w.root, maxDepth = 8)
                        if (txt.isNotEmpty()) sb.append(txt).append(' ')
                    }
                }
            }
        }
        return sb.toString().trim()
    }


    /**
     * 读整屏文字，但过滤掉 UI 噪音。
     *
     * 踩过的坑：整屏复制出 725 字，内容开头是
     *   "时钟 海飞助手 Gemini Sheve…"
     * 全是桌面图标名、状态栏时间、电量、网速。
     *
     * 过滤规则：
     *   · 纯数字/时间（19:06、71%、23KB/s）
     *   · 状态栏关键词（电池/信号/网速/VPN/闹钟/蓝牙/WiFi）
     *   · 导航栏关键词（返回/主页/最近任务）
     *   · 单个字符
     */
    fun readScreenTextClean(): String {
        val raw = runCatching { readAllWindowsText() }.getOrNull().orEmpty()
        if (raw.isBlank()) return ""

        val noise = setOf(
            "电池", "电量", "信号", "网速", "流量", "VPN", "闹钟", "蓝牙", "WIFI", "WiFi",
            "返回", "主页", "最近", "任务", "状态栏", "通知栏", "导航",
            "充电", "省电", "满格", "无服务", "飞行模式", "静音", "振动", "振铃",
        )

        return raw.split(' ')
            .map { it.trim() }
            .filter { w ->
                if (w.length <= 1) return@filter false
                // 纯数字 / 时间 / 百分比 / 速率
                if (w.matches(Regex("^[\\d:./%\\-]+$"))) return@filter false
                if (w.matches(Regex("^[\\d.]+\\s*(KB|MB|GB|kb|mb|gb)/s?$"))) return@filter false
                if (w.matches(Regex("^\\d{1,2}:\\d{2}$"))) return@filter false
                // 噪音关键词
                if (w in noise) return@filter false
                true
            }
            .joinToString(" ")
    }

    /**
     * 读取当前屏幕所有窗口的文字（拼接）。
     *
     * 注意：TapAgentService 里有一份同名实现，但那是另一个类，
     * 这里需要自己的（语音「念一下」走这个方法）。
     */
    fun readAllWindowsText(): String {
        val sb = StringBuilder()
        runCatching {
            val r = rootInActiveWindow
            if (r != null) {
                try {
                    val s = AssistantBridge.collectText(r, maxDepth = 10)
                    if (s.isNotEmpty()) sb.append(s).append(' ')
                } finally {
                    runCatching { r.recycle() }
                }
            }
        }
        runCatching {
            windows?.forEach { w ->
                val r = runCatching { w.root }.getOrNull()
                if (r != null) {
                    try {
                        val s = AssistantBridge.collectText(r, maxDepth = 10)
                        if (s.isNotEmpty() && !sb.contains(s)) sb.append(s).append(' ')
                    } finally {
                        runCatching { r.recycle() }
                    }
                }
            }
        }
        return sb.toString().trim()
    }


    /**
     * 向下滚动。
     *
     * 优先用 performAction(ACTION_SCROLL_FORWARD)，
     * 失败则用 dispatchGesture 模拟上滑手势。
     */
    fun scrollForward(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            runCatching {
                val list = root.findAccessibilityNodeInfosByViewId("")
                // 直接对 root 试滚动
                if (root.isScrollable) {
                    val ok = root.performAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    )
                    if (ok) {
                        Diag.log("vaction", "scrollForward via node")
                        return true
                    }
                }
                // 遍历找可滚动节点
                val scrollable = findScrollable(root)
                if (scrollable != null) {
                    val ok = scrollable.performAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    )
                    if (ok) {
                        Diag.log("vaction", "scrollForward via child")
                        return true
                    }
                }
            }
        }
        // 退化为手势：从下往上滑
        return swipeUp()
    }

    /** 向上滚动。 */
    fun scrollBackward(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            runCatching {
                if (root.isScrollable) {
                    val ok = root.performAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    )
                    if (ok) return true
                }
                val scrollable = findScrollable(root)
                if (scrollable != null) {
                    val ok = scrollable.performAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    )
                    if (ok) return true
                }
            }
        }
        return swipeDown()
    }

    /** 找第一个可滚动节点。 */
    private fun findScrollable(
        root: android.view.accessibility.AccessibilityNodeInfo,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard < 60) {
            guard++
            val n = queue.removeFirst()
            if (n.isScrollable) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /** 手势上滑（内容上移 = 看下面）。 */
    private fun swipeUp(): Boolean = runCatching {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y1 = dm.heightPixels * 0.75f
        val y2 = dm.heightPixels * 0.25f
        val path = android.graphics.Path().apply {
            moveTo(x, y1)
            lineTo(x, y2)
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            path, 0, 300
        )
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }.getOrDefault(false)

    /** 手势下滑。 */
    private fun swipeDown(): Boolean = runCatching {
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y1 = dm.heightPixels * 0.25f
        val y2 = dm.heightPixels * 0.75f
        val path = android.graphics.Path().apply {
            moveTo(x, y1)
            lineTo(x, y2)
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            path, 0, 300
        )
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }.getOrDefault(false)

    /**
     * 查找含指定文字的节点并点击。
     *
     * 读屏会拦截 ACTION_CLICK，所以优先 dispatchGesture 模拟真实触摸。
     */
    /**
     * 同义词表 —— 界面按钮叫法千奇百怪，光「发送」就有好几种。
     *
     * 踩过的坑：用户说「发出去吧」，但 tapByText("发送") 找不到，
     * 因为按钮可能叫「发送消息」「Send」，或者只有 icon 没文字。
     */
    private fun synonyms(word: String): List<String> {
        val base = listOf(word)
        val extra = when {
            word.contains("发送") || word.contains("发出") ->
                listOf("发送", "发送消息", "发出", "Send", "send", "提交", "完成", "✓")
            word.contains("确定") || word.contains("确认") ->
                listOf("确定", "确认", "好", "OK", "Ok", "ok", "同意")
            word.contains("取消") || word.contains("关闭") ->
                listOf("取消", "关闭", "Cancel", "cancel", "×", "✕")
            word.contains("重试") || word.contains("再试") ->
                listOf("重试", "再试", "重新加载", "刷新", "Retry", "retry")
            word.contains("返回") ->
                listOf("返回", "后退", "Back", "back")
            word == "是" -> listOf("是", "确定", "好", "Yes", "yes", "同意")
            word == "否" -> listOf("否", "取消", "不", "No", "no")
            else -> emptyList()
        }
        return (base + extra).distinct()
    }

    fun tapByText(text: String): Boolean {
        if (text.isBlank()) return false

        val cands = synonyms(text)
        Diag.log("vaction", "tapByText 候选: ${cands.joinToString("/")}")

        // ══ 两轮：当前屏 → 滚动一屏再找 ══
        for (round in 0..1) {
            if (round > 0) {
                val scrolled = runCatching { scrollForward() }.getOrDefault(false)
                if (!scrolled) {
                    Diag.log("vaction", "tapByText 滚不动，放弃滚动查找")
                    break
                }
                android.os.SystemClock.sleep(A11yTiming.SCROLL_RETRY_MS)
                Diag.log("vaction", "tapByText 滚动后重试")
            }

            val roots = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
            runCatching { rootInActiveWindow }?.getOrNull()?.let { roots.add(it) }
            runCatching {
                windows?.forEach { w ->
                    runCatching { w.root }.getOrNull()?.let { roots.add(it) }
                }
            }

            for (root in roots) {
                // 匹配 text 或 contentDescription
                val found = runCatching {
                    bfsFind(root) { n ->
                        val s = n.text?.toString()?.trim().orEmpty()
                        val d = n.contentDescription?.toString()?.trim().orEmpty()
                        cands.any { c ->
                            s == c || s.contains(c) || d == c || d.contains(c)
                        }
                    }
                }.getOrNull() ?: continue

                // ① 优先真实触摸（读屏会拦 ACTION_CLICK）
                val rect = android.graphics.Rect()
                runCatching { found.getBoundsInScreen(rect) }
                if (rect.width() > 0 && rect.height() > 0) {
                    val ok = runCatching {
                        val path = android.graphics.Path().apply {
                            moveTo(rect.exactCenterX(), rect.exactCenterY())
                        }
                        val stroke = android.accessibilityservice.GestureDescription
                            .StrokeDescription(path, 0, 60)
                        val g = android.accessibilityservice.GestureDescription.Builder()
                            .addStroke(stroke).build()
                        dispatchGesture(g, null, null)
                    }.getOrDefault(false)
                    if (ok) {
                        Diag.log("vaction", "tapByText 手势点击：$text")
                        return true
                    }
                }

                // ② 退化：ACTION_CLICK（向上找可点击祖先）
                val ok2 = runCatching {
                    var n: android.view.accessibility.AccessibilityNodeInfo? = found
                    var hops = 0
                    while (n != null && hops < 6) {
                        if (n.isClickable) {
                            return@runCatching n.performAction(
                                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                            )
                        }
                        n = n.parent
                        hops++
                    }
                    false
                }.getOrDefault(false)
                if (ok2) {
                    Diag.log("vaction", "tapByText ACTION_CLICK：$text")
                    return true
                }
            }
        }

        Diag.log("vaction", "tapByText 没找到：$text")
        return false
    }

    /** 广度优先查找节点。 */
    private fun bfsFind(
        root: android.view.accessibility.AccessibilityNodeInfo,
        pred: (android.view.accessibility.AccessibilityNodeInfo) -> Boolean,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard < 200) {
            guard++
            val n = queue.removeFirst()
            if (pred(n)) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }


    companion object {
        const val COMP = "com.merin.a11yguard2/com.merin.a11yguard2.GuardA11yService"

        @Volatile
        var instance: GuardA11yService? = null
            private set
    }

    override fun onServiceConnected() {
        // ══ 1x1 透明悬浮窗保活（参照 GKD）══
        //
        // 无障碍服务没有窗口，进程随时可能被 ColorOS 回收。
        // 挂一个 1x1 透明浮窗后进程获得「有可见窗口」属性，极难被杀。
        // 窗口 FLAG_NOT_TOUCHABLE，完全不影响触控。
        runCatching {
            if (KeepAliveOverlay.attach(this)) {
                Diag.log("keepalive", "保活生效：" + KeepAliveOverlay.typeLabel())
            }
        }

        super.onServiceConnected()
        Diag.init(this)
        instance = this
        Diag.log("guard", "connected")
        // 绑定成功 → 清掉卡死标记与解绑时刻
        runCatching {
            SvcRepo.prefs(this).edit()
                .remove("guard_unbound_at")
                .apply()
        }
        if (SvcRepo.prefs(this).getBoolean("desired_on", false)) Keepalive.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        Diag.log("guard", "unbind -> requestRepair")
        // 记录解绑时刻：卡死检测做宽限期用，避免刚解绑就急着重绑
        SvcRepo.prefs(this).edit()
            .putLong("guard_unbound_at", android.os.SystemClock.elapsedRealtime())
            .apply()
        Keepalive.requestRepair(this, "guard_unbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runCatching { KeepAliveOverlay.detach() }

        instance = null
        Diag.log("guard", "onDestroy -> requestRepair")
        Keepalive.requestRepair(this, "guard_destroy")
        super.onDestroy()
    }
}

/**
 * 唯一补回入口：按用户意图（desired_on / 加锁项）把缺失的服务写回 enabled_accessibility_services。
 * 打开 App、服务 unbind/onDestroy、15 分钟自检、开机都走这里。
 */
object SelfHeal {
    /** 返回补回成功的条数；只补缺失项，不动其它服务条目。 */
    /**
     * 消耗一次每日写入配额。
     *
     * ColorOS 每次写 enabled_accessibility_services 都弹窗，
     * 用户要求「每天最多弹一次」。
     *
     * 存两个值：
     *   heal_day     上次写入的日期（yyyyMMdd）
     *   heal_count   当天已写次数
     *
     * @return true=还能写（已扣减），false=今天用完了
     */
    private fun consumeDailyQuota(ctx: Context): Boolean {
        val sp = SvcRepo.prefs(ctx)
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date())

        val lastDay = sp.getString("heal_day", "").orEmpty()
        var count = if (lastDay == today) sp.getInt("heal_count", 0) else 0

        // 每天 1 次
        if (count >= 1) {
            Diag.log("assess", "今日已写 $count 次（上限 1），跳过")
            return false
        }

        count++
        sp.edit()
            .putString("heal_day", today)
            .putInt("heal_count", count)
            .apply()
        Diag.log("assess", "消耗配额 $count/1（$today）")
        return true
    }

        fun sync(ctx: Context, reason: String): Int {
        val prefs = SvcRepo.prefs(ctx)
        val locked = AppSettings.lockedComps(ctx)
        val desired = buildList {
            if (prefs.getBoolean("desired_on", false)) {
                add(GuardA11yService.COMP)
                if (AppSettings.tapDesiredOn(ctx)) add(TapAgentService.COMP)
            }
            // ── 语音桥接开着 → 必须有点按代理 ──
            //
            // 踩过的坑：用户反馈"语音完全没反应"，查日志发现点按代理
            // 被系统清掉了（卸载重装/系统更新后常见）。而桥接靠它读屏，
            // 没有它就收不到任何事件，表现是"开关看着开着但完全静默"。
            //
            // 所以只要桥接开着，就把点按代理也纳入补回范围。
            if (AppSettings.assistantBridgeOn(ctx)) {
                add(TapAgentService.COMP)
            }
            // 读屏唯一性（2026-12-09）：其他读屏在跑时不把加锁读屏拉回来，
            // 否则用户刚切走、守护几秒后又开回来 → 两个读屏并存。
            addAll(locked.filter { ReaderGate.soleGuardOk(ctx, it) })
        }.map { SvcRepo.normalize(it) }.distinct()

        // ══ 只按 settings 字符串判断，不看绑定状态 ══
        //
        // 踩过的坑：原来用 SvcRepo.isEnabled()，它包含「服务是否绑定」的判断。
        // App 刚启动时服务还没绑定 → 误判为「未启用」→ 反复写系统设置
        // → 反复弹「检测到无障碍权限」。
        //
        // 实际上 settings 里有这个字符串就够了，系统会自己绑定。
        val rawNow = runCatching {
            android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()

        val want = desired.filter { comp -> !rawNow.contains(comp) }

        if (want.isEmpty()) {
            Diag.log("assess", "reason=$reason 无需补回")
            return 0
        }

        // ══ 分级：哪些必须写，哪些可以等 ══
        //
        // 用户反馈："检测到无障碍权限这个还是太烦人了，
        // 弹出的次数太多了。每天应该弹一次就结束。"
        //
        // 每次写 enabled_accessibility_services 都会让 ColorOS 弹窗。
        //
        // 但不能一刀切不写 —— 服务真丢了必须补回，否则 App 就废了。
        //
        // 分级依据：settings 字符串里有没有这个组件
        //   urgent：字符串都没有 → 真丢了 → 必须写（不受配额限制）
        //   normal：字符串在，只是没绑定 → 等它自己绑 → 受配额限制
        val rawSetting = runCatching {
            android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()

        // ══ 加锁服务一律 urgent（不受配额限制）══
        //
        // 用户反馈：「加了锁以后崩溃以后保护的时间有点长，拉活速度慢」
        //
        // 原来的分级只按「settings 字符串里有没有」：
        //   没有 → urgent（真丢失，必须补）
        //   有但没绑 → normal（等它自己绑，受每日 1 次配额限制）
        //
        // 问题：加锁服务被 ColorOS 关掉时，settings 字符串**还在**
        // （系统只标记 Crashed 拒绝重绑，不清字符串），
        // 于是它被归进 normal，今天配额一旦用过就再也不修，
        // 加锁等于失效。
        //
        // 修正：加锁的组件无条件归 urgent。
        // 语义上：加锁 = 用户明确要求"必须一直开着"，
        // 这个承诺的优先级高于"少弹窗"的体验优化。
        val lockedSet = locked.map { SvcRepo.normalize(it) }.toSet()
        val urgent = want.filter { comp ->
            val n = SvcRepo.normalize(comp)
            !SvcRepo.isInSettings(rawSetting, comp) || n in lockedSet
        }
        val normal = want - urgent.toSet()

        if (urgent.any { SvcRepo.normalize(it) in lockedSet }) {
            Diag.log(
                "assess",
                "reason=" + reason + " 含加锁服务，归入 urgent（豁免配额）"
            )
        }

        Diag.log(
            "assess",
            "reason=$reason 待补 ${want.size} 个：真丢失 ${urgent.size}，未绑定 ${normal.size}"
        )

        // 真丢失的必须补（不受配额限制）
        val toWrite = ArrayList<String>()
        toWrite.addAll(urgent)

        // 未绑定的受配额限制
        if (normal.isNotEmpty()) {
            if (consumeDailyQuota(ctx)) {
                toWrite.addAll(normal)
            } else {
                Diag.log(
                    "assess",
                    "reason=$reason 今日配额已用完，跳过未绑定的 ${normal.size} 个"
                )
            }
        }

        if (toWrite.isEmpty()) {
            Diag.log("assess", "reason=$reason 无需写入（全部可等）")
            return 0
        }

        var ok = 0
        toWrite.forEach { comp ->
            val res = ToggleRouter.toggle(ctx, comp, true)
            if (res.ok) ok++
            Diag.log("keep", "restore reason=$reason target=$comp ok=${res.ok}")
            if (locked.contains(comp)) AppSettings.markLockBroken(ctx, comp, !res.ok)
        }
        AppSettings.markHeal(ctx, reason, "$ok/${toWrite.size}")
        Diag.log("assess", "reason=$reason restored=$ok/${toWrite.size}")
        return ok
    }
}