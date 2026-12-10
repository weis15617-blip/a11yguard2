package com.merin.a11yguard2

import android.content.Context

object ToggleRouter {

    /**
     * 切换链路里的固定等待（2026-12-09 稳定性体检抽出，**数值一个都没动**）。
     *
     * 这两个值都由 ColorOS 的行为定死，不是随手写的：
     * 改小 = 新绑定落进还没死透的老进程（功能粘手），
     * 或弹窗还没画出来就去点（点空、弹窗自己消失反而把开关关回去）。
     */
    /** killIfStale 杀掉进程后，等系统回收完再开。 */
    private const val COLD_START_SETTLE_MS = 400L

    /** 写完无障碍设置后，等系统把「检测到…启动无障碍服务」弹窗画出来。 */
    private const val CONFIRM_DIALOG_DELAY_MS = 600L

    fun mode(ctx: Context): String =
        SvcRepo.prefs(ctx).getString("toggle_mode", RouteLogic.MODE_AUTO) ?: RouteLogic.MODE_AUTO

    /**
     * 一次性迁移：上一版设备上 toggle_mode 被设为 shizuku（Shizuku 未运行 → 点按钮必失败）。
     * 新版本首次启动统一改为「自动」，之后用户手动选择不再被覆盖。
     */
    fun ensureDefaultMode(ctx: Context) {
        val sp = SvcRepo.prefs(ctx)
        if (sp.getBoolean("mode_migrated_v2", false)) return
        val before = sp.getString("toggle_mode", RouteLogic.MODE_AUTO)
        sp.edit()
            .putString("toggle_mode", RouteLogic.MODE_AUTO)
            .putBoolean("mode_migrated_v2", true)
            .apply()
        Diag.log("setting", "toggle_mode migrate $before -> ${RouteLogic.MODE_AUTO}")
    }

    fun shizukuStatus(ctx: Context): String = ShizukuProvider().status(ctx)

    fun secureStatus(ctx: Context): String = SecureSettingsProvider().status(ctx)

    fun secureAvailable(ctx: Context): Boolean =
        secureStatus(ctx) == RouteLogic.SECURE_AVAILABLE

    /**
     * root 状态**缓存**。
     *
     * 为什么不每次现查：`su -c id -u` 在未 root 的设备上会走一遍失败路径，
     * 在已 root 设备上可能触发 root 管理器弹窗。每次刷新界面都探测是不可接受的。
     *
     * 策略：
     * - 用户显式选择 root 方式、或点「检测 root」按钮 → 强制现查并写缓存
     * - 其余情况用缓存（默认 unknown，即不参与 auto 路由）
     */
    @Volatile
    private var rootCache: String = RouteLogic.ROOT_UNKNOWN

    fun rootStatusCached(): String = rootCache

    fun probeRoot(ctx: Context): String {
        val s = RootProvider().status(ctx)
        rootCache = s
        Diag.log("root", "probe -> $s")
        return s
    }

    fun tapAvailable(): Boolean = TapAgentService.instance != null

    fun providerFor(route: String): ToggleProvider = when (route) {
        RouteLogic.ROUTE_SECURE -> SecureSettingsProvider()
        RouteLogic.ROUTE_ROOT -> RootProvider()
        RouteLogic.ROUTE_SHIZUKU -> ShizukuProvider()
        else -> TapAgentProvider()
    }

    fun describe(ctx: Context): String =
        RouteLogic.describe(
            mode(ctx), shizukuStatus(ctx), tapAvailable(), secureAvailable(ctx), rootCache
        )

    /**
     * 执行切换，并在之后自动确认系统权限弹窗。
     *
     * 直写/Shizuku/root 三条路由都会让系统弹出「检测到无障碍权限」确认框，
     * 而那个框只有无障碍服务能自动点掉（读屏会拦截 ACTION_CLICK）。
     * 所以这里统一在后台线程等一会儿再确认，不影响主流程耗时。
     */
    /**
     * @param bypassLock 读屏互斥专用：加锁挡不住「切走」。
     *   加锁语义 = 防系统杀/防误关；用户切换到别的读屏时，
     *   加锁读屏必须让位（否则两个读屏并存冲突）。
     *   只允许 ReaderGate.enforce 这一处传 true。
     */
    fun toggle(
        ctx: Context,
        comp: String,
        want: Boolean,
        bypassLock: Boolean = false,
        expandAux: Boolean = true
    ): ToggleResult {
        // 加锁 = 硬拒绝关闭：任何入口（UI / 自检 / 复活）都不能走到写 secure settings 这一步
        if (!bypassLock &&
            LockLogic.denyClose(comp, want, AppSettings.lockedComps(ctx))
        ) {
            val res = ToggleResult(
                "locked", comp, false, false, false,
                LockLogic.DENY_MSG
            )
            Diag.log("lock", "deny close target=${SvcRepo.normalize(comp)} via=router")
            return res
        }
        // ══ 冷启动保证（2026-12-09）══
        //
        // 用户反馈：切换读屏后功能不稳定（手势失效、粘手），
        // 必须手动重启那个读屏才恢复。
        //
        // 根因：进程活着但服务未启用时，重新启用 = 温重绑，
        // 坏状态的进程被原样绑回来。先杀进程再开 = 冷启动。
        if (want && ReaderGate.killIfStale(ctx, comp)) {
            // 杀进程是异步的，等系统回收完再开，
            // 否则新绑定可能又进了还没死透的老进程
            android.os.SystemClock.sleep(COLD_START_SETTLE_MS)
            SvcRepo.invalidateAll()
        }

        val order = RouteLogic.order(
            mode(ctx), shizukuStatus(ctx), tapAvailable(), secureAvailable(ctx), rootCache
        )
        if (order.isEmpty()) {
            val res = ToggleResult(
                "none", comp, false, false, false,
                "无可用执行方式：请先完成 adb 授权、授予 root、或开启无障碍权限"
            )
            Diag.log("route", res.logLine())
            return res
        }
        var last: ToggleResult? = null
        for (route in order) {
            val res = providerFor(route).toggle(ctx, comp, want)
            Diag.log("route", "try ${res.logLine()}")
            if (res.ok) {
                // 无障碍状态变了 → 让服务列表缓存失效（避免拍到旧数据）
                SvcRepo.invalidateAll()

                // ══ 关闭后清残留进程（2026-12-09）══
                //
                // 用户反馈：「切换服务切回来，图片软件就不太好用了，
                //   杀死的不够彻底，软杀以后没有完全静止」。
                //
                // 只解绑不杀 → 旧读屏进程还活着（温进程），里面的
                // 手势拦截/点击状态是坏的。下次再开会被系统绑回同一个
                // 进程 = 温重绑 = 状态没重置。
                //
                // 放在这里而不是各调用点：关闭读屏的入口有 6 个
                // （服务卡、快捷键、轮询、绑定切换、静默、enforce），
                // 逐个加必然漏。toggle 是所有路径的唯一出口。
                //
                // killIfStale 的前置条件是「服务未启用」，此刻刚好满足。
                if (!want && AssistantBridge.isScreenReaderComp(comp)) {
                    val killed = ReaderGate.killIfStale(ctx, comp)
                    Diag.log("route", "close 后清残留 $comp killed=$killed")
                }

                // ══ 辅助服务跟随（2026-12-09）══
                //
                // 用户反馈：心智无障碍手机助手 / 天坦读屏 都是
                // 「一个主程序 + 若干个辅助服务」，辅助服务单独开起来
                // 没有声音，必须跟着主程序一起开才有用。
                //
                // 之前只开主程序 → 低视力助手、天坦辅助服务一直是关的，
                // 用户在列表里看到它们「未开启」，手动开也开不出声音。
                //
                // 只在开关主程序时跟随；开关辅助服务本身不再往回展开
                // （expandAux=false），避免两个辅助服务互相递归。
                if (expandAux && res.ok && AssistantBridge.isScreenReaderComp(comp) &&
                    !AssistantBridge.isAuxReaderComp(comp)
                ) {
                    val aux = AssistantBridge.knownAuxOfSamePkg(comp)
                    for (a in aux) {
                        if (a == SvcRepo.normalize(comp)) continue
                        val r = runCatching {
                            toggle(ctx, a, want, bypassLock, expandAux = false)
                        }.getOrNull()
                        Diag.log(
                            "route",
                            "aux跟随 " + (if (want) "开" else "关") + " $a → " +
                                (r?.let { "ok=${it.ok} route=${it.route}" } ?: "异常")
                        )
                    }
                }

                confirmAfterToggle(ctx, want)
                return res
            }
            last = res
        }
        // ── 所有路由都失败：分析原因 ──
        //
        // 踩过的坑：「菜单」关键词指向
        //   com.google.android.marvin.talkback/...AccessibilityMenuService
        // 但该包里没有这个服务（真实实现在 com.android.systemui）。
        // 三条路由全部失败，用户只看到"失败 3"，完全不知道原因。
        //
        // 现在：失败时检查组件是否真实存在，给出明确提示。
        val exists = runCatching { SvcRepo.compExists(ctx, comp) }.getOrDefault(true)
        if (!exists) {
            Diag.log("route", "组件不存在: $comp —— 关键词表里这条是错的")
            return ToggleResult(
                "invalid", comp, false, false, false,
                "这个服务在本机不存在。可能是关键词表里写错了组件名，请删除后重新添加。"
            )
        }

        return last ?: ToggleResult("none", comp, false, false, false, "无可用执行方式")
    }

    /**
     * 切换成功后，自动点掉系统弹出的无障碍权限确认框。
     *
     * 这个弹窗在直写/Shizuku/root 三条路由上都会出现（系统认为
     * 有应用在改无障碍设置）。只有无障碍服务能可靠点掉它 ——
     * 读屏会拦截 ACTION_CLICK，必须用 dispatchGesture 注入真实触摸。
     *
     * 放到后台线程：确认要轮询最多 2.5 秒，不能拖慢调用方。
     */
    private fun confirmAfterToggle(ctx: Context, want: Boolean) {
        // 关闭时系统不弹（只在自己被开启/被接管时弹）
        if (!want) return
        Thread {
            // 等系统把弹窗显示出来
            android.os.SystemClock.sleep(CONFIRM_DIALOG_DELAY_MS)
            runCatching { TapAgentService.instance?.dismissA11yConfirm() }
                .onFailure { Diag.log("guard", "auto-confirm 失败: ${it.message}") }
        }.start()
    }
}
