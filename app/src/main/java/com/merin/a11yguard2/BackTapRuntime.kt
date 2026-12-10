package com.merin.a11yguard2

import android.content.Context

/**
 * 背面敲击的进程级托管：同一个进程里可能同时存在「点按代理」无障碍服务和保活前台服务，
 * 两边都通过 acquire/release 引用计数共享同一个 [BackTapWatcher]，避免重复注册传感器导致一次敲击触发两次。
 *
 * owners：
 *  - "tapagent"  TapAgentService 连接期间
 *  - "fgs"       GuardService 存活期间
 *  - "app-test"  手势页测试区展开期间（即使两个服务都没开也能试手感）
 */
object BackTapRuntime {

    const val OWNER_TAPAGENT = "tapagent"
    const val OWNER_FGS = "fgs"
    const val OWNER_TEST = "app-test"

    private val lock = Any()
    private val owners = HashSet<String>()
    private var watcher: BackTapWatcher? = null
    private var ctxRef: Context? = null

    /** 手势页测试区回调；离开页面或 Activity 暂停时必须置空，避免持有已销毁的 View。 */
    @Volatile
    var testListener: ((BackTapLogic.TapEvent) -> Unit)? = null

    @Volatile
    var lastEvent: BackTapLogic.TapEvent? = null

    @Volatile
    var running: Boolean = false
        private set

    fun acquire(ctx: Context, owner: String) {
        var changed = false
        synchronized(lock) {
            ctxRef = ctx.applicationContext
            val added = owners.add(owner)
            ensureWatcher()
            if (added) changed = syncState()
        }
        if (changed) StateSignal.notifyChanged()
    }

    fun release(ctx: Context, owner: String) {
        var changed = false
        synchronized(lock) {
            ctxRef = ctx.applicationContext
            if (!owners.remove(owner)) return
            changed = syncState()
        }
        if (changed) StateSignal.notifyChanged()
    }

    /** 设置页改动（开关/次数/灵敏度/熄屏策略/震动）后调用，立即生效。 */
    // ══════════ 节奏测量（转发给 watcher）══════════

    /** 开始测量敲击节奏。 */
    fun startMeasure() {
        synchronized(lock) { watcher?.startMeasure() }
    }

    /** 当前已测量的敲击次数。 */
    fun measureCount(): Int = synchronized(lock) {
        watcher?.let { runCatching { it.detector.measureTapsCount() }.getOrDefault(0) } ?: 0
    }

    /** 结束测量，返回间隔列表（毫秒）。 */
    fun stopMeasure(): List<Long> = synchronized(lock) {
        watcher?.stopMeasure() ?: emptyList()
    }

    fun reload() {
        var changed = false
        synchronized(lock) {
            watcher?.reload()
            changed = syncState()
        }
        if (changed) StateSignal.notifyChanged()
    }

    fun statusText(ctx: Context): String = when {
        !AppSettings.backTapOn(ctx) -> "已关闭"
        running -> "监听中"
        else -> "未监听（保活服务与点按代理均未运行）"
    }

    private fun ensureWatcher() {
        if (watcher != null) return
        val c = ctxRef ?: return
        watcher = BackTapWatcher(
            c,
            onTrigger = { ev -> handleTrigger(ev) },
            onEvent = { ev ->
                lastEvent = ev
                testListener?.invoke(ev)
            }
        )
    }

    /**
     * 按当前配置与实际运行状态对齐传感器启停，返回「running 是否变了」。
     *
     * 2026-12-09 稳定性体检：返回值供调用方在**锁外**决定要不要
     * StateSignal.notifyChanged()。不能在锁内直接通知 —— 界面刷新
     * 可能反过来走 acquire/release，在这把锁上自锁。
     */
    private fun syncState(): Boolean {
        val c = ctxRef ?: return false
        val w = watcher ?: return false
        if (AppSettings.backTapOn(c) && owners.isNotEmpty()) {
            w.start()
        } else {
            w.stop()
        }
        val nowRunning = w.isRunning()
        if (nowRunning == running) return false
        running = nowRunning
        return true
    }

    private fun handleTrigger() {
        val c = ctxRef ?: return
        val target = AppSettings.backTapTarget(c)
        if (target.isEmpty()) {
            // 不再震动：震动职责已经完全交给 BackTapWatcher，
            // 这里再震会与它的震动叠加，听感是一次短震 + 一声长嗡（像两次）。
            Diag.log("backtap", "trigger but target empty（设置里未选择目标服务）")
            return
        }
        Diag.log("backtap", "trigger → ${SvcRepo.normalize(target)}")
        Triggers.runAction(c, target, "backtap")
    }

    /**
     * 处理一次触发事件：按 taps 选择双击或三击目标。
     *
     * 三击目标未配置时退回双击目标 —— 否则用户敲三下会完全没反应，
     * 那比「两下三下切同一个服务」更让人困惑。
     */
    private fun handleTrigger(ev: BackTapLogic.TapEvent) {
        val c = ctxRef ?: return

        // 按实际敲击次数取目标，支持回退：
        //   敲 5 次但只配了 3 次 → 用 3 次的目标（避免"没反应"）
        //   敲 5 次什么都没配 → 用 2 次的目标
        val taps = ev.taps.coerceIn(2, 10)
        var target = ""
        var usedTaps = taps
        for (n in taps downTo 2) {
            val tt = AppSettings.backTapTargetFor(c, n)
            if (tt.isNotEmpty()) {
                target = tt
                usedTaps = n
                break
            }
        }

        if (target.isEmpty()) {
            Diag.log("backtap", "trigger taps=$taps 但没有任何目标服务（设置里全是空白）")
            return
        }
        Diag.log("backtap", "trigger taps=$taps → 用${usedTaps}次目标 ${SvcRepo.normalize(target)}")
        Triggers.runAction(c, target, "backtap")
    }
}
