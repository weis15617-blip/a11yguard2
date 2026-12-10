package com.merin.a11yguard2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前台服务：事件驱动（监听 enabled_accessibility_services 变化 + 无障碍服务断开回调），
 * 不做空转轮询；只有在“期望开启”且实际被关闭时才尝试一次修复。
 */
class GuardService : Service() {
    /**
     * 崩溃循环已被拦截：本次进程不主动拉起任何保活。
     * 用户手动打开 App 时（MainActivity.onCreate）会清零。
     */
    private var crashLoopBlocked = false


    private var observer: ContentObserver? = null
    private var tickScheduled = false
    private val bootRepairRunning = AtomicBoolean(false)

    /** 本次补回的原因，写进 [keep] restore 日志与自愈台账。 */
    @Volatile
    private var healReason: String = "unknown"

    override fun onCreate() {
        super.onCreate()
        // 只记录异常（默认开）：必须先设置过滤开关，再 init，
        // 否则 init 之后、赋值之前产生的日志会绕过过滤写进去。
        Diag.onlyAnomalies = AppSettings.logOnlyAnomalies(this)
        Diag.init(this)
        createChannel()
        // 统计启动次数；如果是「上次没走 onDestroy 就没了」则额外算一次重启
        runCatching<Unit> {
            val sp = SvcRepo.prefs(this)

            // 覆盖安装后清零统计。
            //
            // 为什么要清：「启动 82」里的绝大部分是 adb install 造成的 ——
            // 每次覆盖安装都会重启进程、+1 启动。用户看到的数字应该是
            // 「这个版本启动了几次」，而不是"这个应用历史上装了多少版"。
            val installTime = runCatching {
                packageManager.getPackageInfo(packageName, 0).lastUpdateTime
            }.getOrDefault(0L)
            val seenInstall = sp.getLong("stat_install_time", 0L)
            if (installTime > 0 && installTime != seenInstall) {
                sp.edit()
                    .putLong("stat_install_time", installTime)
                    .putInt("stat_ok", 0)
                    .putInt("stat_fail", 0)
                    .putInt("stat_start", 0)
                    .putInt("stat_restart", 0)
                    .putInt("stat_revive", 0)
                    .apply()
                Diag.log("fgs", "检测到 APK 更新，统计已重置")
            }

            AppSettings.bumpStart(this)
            val wasClean = sp.getBoolean("clean_exit", false)
            // 开机自启、覆盖安装都会重启进程，但那不是「异常退出」。
            // 只有在同一次开机周期内、上次又没走 onDestroy，才说明是被系统杀掉的。
            val bootId = readBootId()
            val lastBootId = sp.getString("last_boot_id", null)
            val sameBoot = lastBootId != null && lastBootId == bootId
            // 覆盖安装（adb install / 应用商店更新）也会强杀进程、也不走 onDestroy，
            // 但那不是「被系统杀死」。用 APK 的安装时间区分：上次运行时间早于本次安装时间，
            // 说明上次是被安装打断的，不计入重启。
            val nowWall = System.currentTimeMillis()
            val lastRunWall = sp.getLong("last_run_wall", 0L)
            val killedByInstall = installTime > 0 && lastRunWall > 0 && lastRunWall < installTime
            if (!wasClean && sameBoot && !killedByInstall && sp.getInt("stat_start", 1) > 1) {
                AppSettings.bumpRestart(this)
                Diag.log("fgs", "检测到被系统杀死后重启（同一开机周期），重启数 +1")

                // ── 崩溃重启守卫（参照 GKD）──
                //
                // 没有守卫时，「崩溃 → 自动重启 → 又崩 → 又重启」
                // 会变成死循环，几分钟耗尽电量、机身发烫。
                //
                // 规则：1 分钟内崩 3 次就停止自动重启，等用户主动打开。
                val allowRestart = CrashRestartGuard.recordCrash(this)
                if (!allowRestart) {
                    crashLoopBlocked = true
                    Diag.log(
                        "crash",
                        "1 分钟内已崩 3 次 → 停止自动重启。" +
                            "请手动打开「无障碍守护」，或排查最近的改动。"
                    )
                }
            } else if (killedByInstall) {
                Diag.log("fgs", "上次是本版本安装打断的，不计重启")
            }
            sp.edit()
                .putBoolean("clean_exit", false)
                .putString("last_boot_id", bootId)
                .putLong("last_run_wall", nowWall)
                .apply()
        }
        goForeground()
        BackTapRuntime.acquire(this, BackTapRuntime.OWNER_FGS)
        // 守护进程常驻，预热 TTS 比 MainActivity 更可靠
        // （用户切读屏时 App 通常不在前台）
        runCatching { ReaderSwitchGuard.warmUp(this) }

        // 屏幕状态监听：锁屏时停止语音识别（省电）
        // 首次升级：写入默认隐藏列表（只一次）
        runCatching { AppSettings.ensureDefaultHidden(this) }

        runCatching { ScreenStateWatcher.start(this) }

    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        val boot = intent?.getBooleanExtra(Keepalive.EXTRA_BOOT, false) == true
        val check = intent?.getBooleanExtra(Keepalive.EXTRA_CHECK, false) == true
        Diag.log("fgs", "onStartCommand startId=$startId boot=$boot check=$check")
        observe()
        // TalkBack 占位与守护/加锁无关：开关打开时只做一次对齐，关闭时由打开 App 的 reconcile 清理残留
        if (TalkBackPlace.isOn(this)) {
            Thread {
                runCatching { TalkBackPlace.reconcile(this, "fgs") }
                    .onFailure { Diag.log("tbplace", "fgs reconcile 异常：" + it.javaClass.simpleName) }
            }.start()
        }
        // 崩溃循环被拦截时，跳过所有自动修复（等用户手动打开）
        if (crashLoopBlocked) {
            Diag.log("crash", "崩溃循环已拦截 → 本次跳过自动修复")
            return START_NOT_STICKY
        }

        when {
            boot -> {
                healReason = "boot"
                startBootRepair()
            }
            check -> {
                healReason = "selfcheck"
                selfCheck()
            }
            else -> {
                healReason = "app-start"
                startOnceIfNeeded()
                // 用户打开 App = 明确意图，除了补缺失还要查卡死。
                // 2026-12-09 稳定性体检：postDelayed 的回调跑在主线程，
                // 而 healIfStuck 会清空无障碍列表 + sleep(250) + 写回，
                // 主线程会被硬阻塞；改成到点后再丢后台线程。
                handler.postDelayed({
                    Thread {
                        runCatching { StuckServiceRepair.healIfStuck(this@GuardService) }
                            .onFailure { Diag.log("stuck", "app-start 探针异常：" + it.javaClass.simpleName) }
                    }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
                }, 2000L)
            }
        }
        scheduleTick()
        Keepalive.scheduleCheck(this)
        // 启动独立守护进程（幂等）
        DaemonService.start(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Diag.log("fgs", "onTaskRemoved → AlarmManager +5s")
        Keepalive.scheduleTaskRestart(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {

        // 停止屏幕状态监听
        runCatching { ScreenStateWatcher.stop() }
        handler.removeCallbacks(tick)
        // 未执行的卡死探针也要撤掉：它持有 this@GuardService，
        // service 已经停止还被主线程队列拖着，是泄漏也是误诊断来源。
        handler.removeCallbacks(stuckProbe)
        BackTapRuntime.release(this, BackTapRuntime.OWNER_FGS)
        observer?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        observer = null
        val n = SvcRepo.prefs(this).getInt("destroy_count", 0) + 1
        // 标记「干净退出」：下次 onCreate 看到这个标记就不再算一次异常重启
        SvcRepo.prefs(this).edit()
            .putInt("destroy_count", n)
            .putBoolean("clean_exit", true)
            .apply()
        Diag.log("fgs", "onDestroy 第 $n 次（START_STICKY + alarm 兜底）")
        super.onDestroy()
    }

    /** 15 分钟定时自检：flag / 两条核心服务 / 绑定状态，缺了就补；全部写 diag.log。 */
    private fun selfCheck() {
        Thread {
            // 2026-12-09：自检线程自己兜异常。它要读系统设置、补缺失服务、查卡死，
            // 任何一步抛异常都会让守护进程整个消失（守护是前台服务，死了就没人管读屏）。
            try {
            val flag = secureEnabledFlag()
            val has = SvcRepo.enabledComps(this)
            val needTap = AppSettings.tapDesiredOn(this)
            val boundGuard = GuardA11yService.instance != null
            val boundTap = !needTap || TapAgentService.instance != null
            val coreOk = has.containsAll(coreComps())
            Diag.log(
                "selfcheck",
                "flag=$flag coreOk=$coreOk boundGuard=$boundGuard boundTap=$boundTap list=${has.sorted()}"
            )
            val ok = repairMissingSync()
            // ── 补完缺失项后，再查卡死 ──
            // SelfHeal 只处理「settings 里没有」；卡死是「有但绑不上」。
            runCatching { StuckServiceRepair.healIfStuck(this) }
            AppSettings.markHeal(this, "selfcheck", if (ok) "成功" else "部分失败")
            Diag.log("selfcheck", "repair=$ok")
            } catch (t: Throwable) {
                Diag.log("selfcheck", "自检异常：" + t.javaClass.simpleName + " " + t.message)
            }
        }.start()
    }

    private fun goForeground() {
        val text = if (AppSettings.statsNotify(this)) {
            // 显示各项计数：成功/失败/启动/重启/拉活。
            // 这些都是「实际发生过的事」，不是推测值，所以能直接看出守护干没干活。
            AppSettings.statsLine(this)
        } else {
            "保活运行中（事件驱动）"
        }
        val builder = Notification.Builder(this, Keepalive.CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("无障碍守护")
            .setContentText(text)
            .setOngoing(true)
        // 点通知直接进 App 主页，方便查看诊断和设置
        runCatching {
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pi = android.app.PendingIntent.getActivity(
                this, 0, i,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(pi)
        }
        val n = builder.build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Keepalive.NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Keepalive.NOTIFY_ID, n)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(Keepalive.CHANNEL, "守护保活", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    /**
     * settings 变化后延迟 3 秒的「查卡死」任务。
     *
     * ══════════════════════════════════════════════════════════════════
     * 为什么要留一个固定引用（2026-12-09 稳定性体检）
     * ══════════════════════════════════════════════════════════════════
     *
     * 原来每次都 `handler.postDelayed({ ... }, 3000L)` 新建一个匿名 Runnable，
     * 无法取消。而 settings 变化的来源极密：我们自己每次 toggle 都会写
     * `enabled_accessibility_services`（ToggleRouter 一轮路由就是好几次写），
     * 于是「一次切换」能在 3 秒内堆出十几个待执行任务。
     *
     * 后果：
     *   · 3 秒后十几个 healIfStuck 挤在同一时刻执行，每个都要读
     *     Settings.Secure + getEnabledAccessibilityServiceList，
     *     而 healIfStuck 内部还会 `putString("")` → `sleep(250)` → 写回，
     *     十几个并发写同一条系统设置 → 触发 ColorOS 的无障碍弹窗风暴。
     *   · 每个任务都持有 GuardService 引用，service 停掉后仍排在主线程队列里。
     *
     * 改成：只保留最新一个，重复的事件把旧的取消掉。
     * 语义也更对 —— 我们关心的是「最后一次变化之后 3 秒」的状态。
     */
    private val stuckProbe = Runnable {
        // 2026-12-09 稳定性体检：这个 Runnable 跑在主线程 Handler 上，
        // 而 healIfStuck → forceRebind 会「清空无障碍列表 → sleep(250) → 写回」，
        // 期间所有读屏短暂掉线，而且这几步全是系统 IPC。
        // 直接在主线程跑就是一次 ≥250ms 的强制阻塞，还会连带冻住第 3 秒的界面刷新。
        // 改成丢后台线程，探针本身只负责排期。
        Thread {
            runCatching {
                if (StuckServiceRepair.healIfStuck(this@GuardService)) {
                    Diag.log("stuck", "settings-change 触发强制重绑")
                }
            }.onFailure { Diag.log("stuck", "探针异常：" + it.javaClass.simpleName) }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    private fun observe() {
        if (observer != null) return
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                Diag.log("fgs", "settings 变化 → 评估")
                healReason = "settings-change"
                // ── 事件驱动查卡死 ──
                //
                // settings 变化后系统会自己尝试绑定，给它 3 秒。
                // 3 秒后仍未绑定的，才判定为「被标记 Crashed 拒绝重绑」。
                // 这样不用等 30 分钟轮询，事件一到就能发现。
                //
                // 先移除上一个未执行的探针，只留最新一次（见 stuckProbe 注释）。
                handler.removeCallbacks(stuckProbe)
                handler.postDelayed(stuckProbe, STUCK_PROBE_DELAY_MS)
                assess()
            }

            // ⚠️ 必须同时重写双参数版本（2026-12-10 实测踩坑）：
            // ContentObserver 有两个 onChange 重载，框架派发时调的是
            // onChange(selfChange, uri)，其默认实现是空的、**不会**转发到单参数版。
            // 原来只重写了单参数版本，导致这里的 onChange 从未执行过 ——
            // 「settings 变化 → 3 秒后查卡死」这条事件通道一直是死的，
            // 只有开 App 或 daemon 轮询时才会走 assess。
            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                onChange(selfChange)
            }
        }
        observer = o
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                o
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            tickScheduled = false
            assess()
            scheduleTick()
        }
    }

    private fun startOnceIfNeeded() {
        handler.postDelayed({ assess() }, FIRST_ASSESS_DELAY_MS)
    }

    /**
     * 开机路径：不依赖用户打开 App，也不依赖主线程 Handler（ColorOS 后台冻结时 Handler 可能不跑）。
     * 在后台线程按 0s / 5s / 15s / 40s 共评估 4 次，直到“两条服务都在 enabled 列表 + accessibility_enabled=1 + 两个服务已绑定”。
     */
    private fun startBootRepair() {
        if (!bootRepairRunning.compareAndSet(false, true)) return
        Thread {
            // 2026-12-09：开机修复线程自己兜异常。它要 sleep 到 40 秒、
            // 反复写系统设置，异常逃出去就是开机后没人修读屏。
            try {
            val offsets = longArrayOf(0L, 5_000L, 15_000L, 40_000L)
            var elapsed = 0L
            for ((i, target) in offsets.withIndex()) {
                val wait = target - elapsed
                if (wait > 0) runCatching { Thread.sleep(wait) }
                elapsed = target
                // 开机早期通道（Shizuku / 无障碍）常常还没就绪。此时 repairMissingSync
                // 必然全部 route=none，既刷失败数又浪费唤醒。探测一次，没通道就只等不修。
                if (!hasUsableRoute()) {
                    Diag.log("bootrepair", "attempt=${i + 1} t=${target}ms skip: no-route yet")
                    continue
                }
                val ok = repairMissingSync()
                val flag = secureEnabledFlag()
                val needTap = AppSettings.tapDesiredOn(this)
                val boundGuard = GuardA11yService.instance != null
                val boundTap = !needTap || TapAgentService.instance != null
                Diag.log(
                    "bootrepair",
                    "attempt=${i + 1} t=${target}ms verify=$ok flag=$flag boundGuard=$boundGuard " +
                        "boundTap=$boundTap list=${SvcRepo.enabledComps(this).sorted()}"
                )
                if (ok && flag == 1 && boundGuard && boundTap) {
                    Diag.log("bootrepair", "success attempt=${i + 1} t=${target}ms")
                    bootRepairRunning.set(false)
                    return@Thread
                }
            }
            bootRepairRunning.set(false)
            Diag.log("bootrepair", "give up attempts=${offsets.size}")
            } catch (t: Throwable) {
                Diag.log("bootrepair", "异常：" + t.javaClass.simpleName + " " + t.message)
            } finally {
                bootRepairRunning.set(false)
            }
        }.start()
    }

    /**
     * 开机宽限期：进程启动后 90 秒内。
     *
     * 为什么需要：开机时 ColorOS 系统还没就绪，写 secure settings 会被拒，
     * ToggleRouter 返回 verify=false。bootrepair 会在 0/5/15/40 秒各试一次，
     * 四次全失败就记 4 次失败，用户看到「失败 9」以为守护坏了，其实只是开机。
     *
     * 90 秒后系统稳定，此时的失败才是真失败，正常计数。
     */
    private val processStartAt: Long = SystemClock.elapsedRealtime()

    private fun isBootGracePeriod(): Boolean =
        SystemClock.elapsedRealtime() - processStartAt < 90_000L

    /** 读系统开机 ID：同一次开机内不变，重启后会变 */
    private fun readBootId(): String = runCatching {
        java.io.File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrDefault("")

    private fun secureEnabledFlag(): Int = runCatching {
        Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
    }.getOrDefault(0)

    /** 成功判据只认这两条核心服务。 */
    private fun coreComps(): List<String> = buildList {
        add(GuardA11yService.COMP)
        if (AppSettings.tapDesiredOn(this@GuardService)) add(TapAgentService.COMP)
    }.map { SvcRepo.normalize(it) }

    private fun requiredComps(): List<String> = buildList {
        add(GuardA11yService.COMP)
        if (AppSettings.tapDesiredOn(this@GuardService)) add(TapAgentService.COMP)
        addAll(
            LegacyCodec.split(
                SvcRepo.prefs(this@GuardService).getString("locked_comps", "").orEmpty()
            )
        )
    }.map { SvcRepo.normalize(it) }.distinct()

    /** 同步补齐缺失项，并回读 Settings + 绑定状态判定是否达成。加锁项即使守护关闭也照样补回。 */
    private fun repairMissingSync(): Boolean {
        val locked = AppSettings.lockedComps(this)
        val missingLocked = locked.filter { needsRepair(it) }
        if (!SvcRepo.prefs(this).getBoolean("desired_on", false)) {
            if (missingLocked.isEmpty()) {
                Diag.log("bootrepair", "desired_on=false，跳过")
                return false
            }
            // 守护本身关了，但用户加锁的服务必须保持开启
            missingLocked.forEach { comp -> restoreOne(comp, locked = true) }
            return false
        }
        requiredComps().filter { needsRepair(it) }.forEach { comp ->
            restoreOne(comp, locked = locked.contains(SvcRepo.normalize(comp)))
        }
        val enabled = SvcRepo.enabledComps(this)
        // 成功判据：无障碍总开关开着 + 核心服务都在列表里 + 它们真的连上了。
        // 少了最后一项，进程被杀但列表还在时会误判成功，统计就虚高。
        val ok = secureEnabledFlag() == 1 &&
            enabled.containsAll(coreComps()) &&
            coreComps().all { isBound(it) }
        val n = SvcRepo.prefs(this).getInt("heal_fail", 0)
        if (ok) {
            if (n > 0) SvcRepo.prefs(this).edit().putInt("heal_fail", 0).apply()
        } else {
            val next = n + 1
            SvcRepo.prefs(this).edit().putInt("heal_fail", next).apply()
            Diag.log("heal", "连续失败 n=$next")
            // 连续 3 次失败：全量重评估一次（重写 flag + 逐项补），并清零计数，避免无限重启循环
            if (next >= 3) {
                runCatching {
                    Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
                requiredComps().forEach { comp ->
                    if (!SvcRepo.isEnabled(this, comp)) {
                        restoreOne(comp, locked = AppSettings.isLocked(this, comp))
                    }
                }
                SvcRepo.prefs(this).edit().putInt("heal_fail", 0).apply()
                Diag.log("heal", "全量重评估完成（第 $next 次失败触发，计数清零）")
            }
        }
        return ok
    }

    /**
     * 当前是否有任何可用的执行通道（secure 直写 / shizuku / tapAgent）。
     *
     * 与 ToggleRouter.toggle 内部的 order 判断同源，但只做探测、不写设置，
     * 成本很低。用于在开机早期把「通道还没起来」和「通道在但修不好」区分开：
     * 前者不该计失败，也不该反复重试刷屏。
     */
    private fun hasUsableRoute(): Boolean = runCatching {
        val order = RouteLogic.order(
            ToggleRouter.mode(this),
            ToggleRouter.shizukuStatus(this),
            ToggleRouter.tapAvailable(),
            ToggleRouter.secureAvailable(this)
        )
        order.isNotEmpty()
    }.getOrDefault(false)

    /** 补回单个服务；加锁项额外记 [lock] restore / restore-fail，并维护“⚠ 无法保持”名单。 */
    private fun restoreOne(comp: String, locked: Boolean): Boolean {
        // 前置确认：列表里已经有它、而且服务确实连上了，就不必再写一次设置。
        // 这一步专门处理启动竞态——GuardService 常比无障碍服务先起来，
        // 巡检时 instance 还没赋值，误判为"没绑定"就去修，修完服务自己也连上了，
        // 于是每次都记一次失败。开机时这种假失败能刷十几条。
        if (SvcRepo.isEnabled(this, comp) && isBound(comp)) {
            // 已启用且已绑定：什么都不用做，**不计数**。
            //
            // 早期这里 bumpStat(true)，导致"成功"变成"巡检次数" ——
            // 每 5 秒巡检一次、3 个服务，一小时就是 2000+。
            // 用户看到的「成功 361」其实只是巡检了 361 轮，服务压根没出过问题。
            //
            // 统计的意义是"我帮你修好了几次"，不是"我看了几眼"。
            Diag.log("keep", "skip already-bound target=${SvcRepo.normalize(comp)}")
            return true
        }
        // 开机早期常见：系统刚起来，Shizuku 还没拉起、无障碍通道尚未就绪，
        // 这时候任何修复都必然返回 route=none。原来照样调 toggle 并记一次失败，
        // 导致「手机重启后失败数暴涨」（实测 06:52 重启后 8 分钟内累积 67 次）。
        // 改成先探测通道，没有可用通道就安静跳过，把机会留给之后的自检。
        if (!hasUsableRoute()) {
            Diag.log("keep", "skip no-route target=${SvcRepo.normalize(comp)}")
            return false
        }
        // 连续失败要退避：同一个目标一直修不好时，1~2 秒就重试一次会形成风暴
        // （实测 30 分钟内把失败数从 89 刷到 447，同时让系统反复重绑、把服务标记成 crashed）。
        // 失败次数越多，下次尝试间隔越长，最多 5 分钟。
        val now = SystemClock.uptimeMillis()
        // 读屏唯一性（2026-12-09）：另一个读屏在跑时不拉这个回来。
        // 用户已切走它，守护复活它 = 制造双读屏冲突。
        if (AssistantBridge.isScreenReaderComp(comp) && !ReaderGate.soleGuardOk(this, comp)) {
            Diag.log("fgs", "跳过拉活 $comp：已有其他读屏在跑（读屏互斥）")
            return false
        }

        val failCount = consecutiveFails[comp] ?: 0
        if (failCount > 0) {
            val backoff = minOf(BACKOFF_BASE_MS shl (failCount - 1), BACKOFF_MAX_MS)
            val lastTry = lastTryAt[comp] ?: 0L
            if (now - lastTry < backoff) {
                Diag.log("keep", "skip backoff target=${SvcRepo.normalize(comp)} fail=$failCount wait=${backoff}ms")
                return false
            }
        }
        // ══ 修复前检查：settings 里已经有这个组件就不要重写 ══
        //
        // 踩过的坑：每次启动都无条件「修复」，而修复=写
        // enabled_accessibility_services=ColorOS 弹「检测到无障碍权限」。
        //
        // 实际上 settings 里有这个字符串就够了，系统会自己绑定。
        // 只有字符串真的不在（被彻底移除）时才需要写。
        val rawNow = runCatching {
            android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()

        if (SvcRepo.isInSettings(rawNow, comp)) {
            // ══ 加锁服务特殊处理（2026-12-09）══
            //
            // 用户反馈：「加了锁以后崩溃以后保护的时间有点长，拉活速度慢」
            //
            // 原来的逻辑：settings 里有这个字符串就跳过，等系统自己绑定。
            // 这对普通服务合理（系统确实会绑）。
            //
            // 但加锁服务被 ColorOS 关掉后，字符串**还在**，
            // 而系统已经把组件拉进 Crashed 黑名单，永远不会再绑。
            // 于是这里每次都「跳过」，加锁服务永久失效。
            //
            // 现在：加锁服务如果「字符串在但未绑定」超过宽限期，
            // 直接交给 StuckServiceRepair 做强制重绑（清空再写回，
            // 能同时清掉 Crashed 标记）。
            val isLocked = LockLogic.isLocked(comp, AppSettings.lockedComps(this))
            if (isLocked) {
                val boundNow = StuckServiceRepair.isBoundNow(this, comp)
                if (!boundNow) {
                    Diag.log(
                        "fgs",
                        "加锁服务 $comp 在 settings 里但未绑定 → 强制重绑"
                    )
                    val ok = runCatching {
                        StuckServiceRepair.forceRebind(this, "fgs_locked")
                    }.getOrDefault(false)
                    Diag.log("fgs", "加锁服务强制重绑结果=" + ok)
                    return ok
                }
            }
            Diag.log("fgs", "跳过修复 $comp（settings 里已存在，等服务自己绑定）")
            return false
        }

        // ══ 写入冷却 ══
        //
        // 为什么需要：ColorOS 的 FraudBehaviorDetectManager 会在我们写入后
        // 立即改动设置制造竞态（实测 11:19:15 判定已存在、21 秒后判定缺失）。
        // 冷却期内的重复写入除了弹框没有任何效果，必须挡掉。
        //
        // 加锁服务用短冷却：它被关掉后必须尽快恢复，
        // 10 分钟对「用户明确要求一直开着」的服务是不可接受的。
        val lastWrite = lastSettingsWriteAt[comp] ?: 0L
        val isLockedComp = LockLogic.isLocked(comp, AppSettings.lockedComps(this))
        val cooldownMs = if (isLockedComp) 20_000L else 10 * 60 * 1000L
        if (now - lastWrite < cooldownMs) {
            Diag.log(
                "fgs",
                "冷却中，跳过写 settings $comp（距上次 ${
                    (now - lastWrite) / 1000
                } 秒，冷却 ${cooldownMs / 1000} 秒，加锁=$isLockedComp）"
            )
            return false
        }

        lastTryAt[comp] = now
        lastSettingsWriteAt[comp] = now
        Diag.log("fgs", "修复 $comp（settings 里确实缺失，写入 settings）")

        // 修复前先记下"是否本来就不可用"。
        //
        // 拉活（revive）的语义应该是"服务被系统杀掉/关掉，我把它救回来了"。
        // 但早期实现里，只要 toggle 成功就 +1 拉活，结果：
        //   · 开机后系统还没就绪 → 修一次 → 算一次拉活
        //   · 覆盖安装 APK → 系统重绑 → 修一次 → 又算一次
        // 这些都不是"被杀死后救回"，实测累积到 68 次，用户完全看不懂。
        val wasUnavailable = !SvcRepo.isEnabled(this, comp) || !isBound(comp)

        val res = ToggleRouter.toggle(this, comp, true)
        // 开机竞态：系统刚起来时 toggle 常返回 verify=false，

        // 但这不是「守护失败」。90 秒内的失败只记日志，不计数。

        // 实测 12-05 06:51 开机后 4 轮 bootrepair 刷了 9 次假失败。

        if (!res.ok && isBootGracePeriod()) {

            Diag.log("fgs", "boot-grace skip stat: ${res.logLine()}")

        } else {

            AppSettings.bumpToggleStat(this, res)

        }
        if (res.ok) {
            // 只有"真的不可用 → 修好后可用"才算拉活
            if (wasUnavailable) AppSettings.bumpRevive(this)
            consecutiveFails.remove(comp)
        } else {
            consecutiveFails[comp] = (consecutiveFails[comp] ?: 0) + 1

            // ══ 失败后清残留（2026-12-10）══
            //
            // toggle 可能已经把这个组件写进 enabled_accessibility_services
            // 只是没绑定成功（ColorOS 延迟绑定 / 被标记 Crashed）。
            // 若不管它，等系统稍后真把它绑上，就会出现「两个读屏同时朗读」。
            //
            // 但这里**必须加守卫**，不能无条件关：
            // 守护服务的职责是「把该开的开起来」。如果它也开始盲目关服务，
            // 一旦判断出错就变成「守护把用户正在用的读屏关掉」，
            // 那比残留一个没绑上的服务严重得多。
            //
            // 守卫条件（两条同时满足才清，否则一律不动）：
            //   ① 这个组件确实在 settings 里（写进去了才有残留可言）
            //   ② 除它之外**已有别的读屏在跑**（关掉它不会让你失声）
            // 少任何一条都跳过 —— 宁可残留，也不能把唯一的读屏关掉。
            cleanupFailedResidue(comp)
        }
        Diag.log("fgs", "repair ${res.logLine()}")
        if (locked) {
            if (res.ok) {
                AppSettings.markLockBroken(this, comp, false)
                Diag.log("lock", "restore target=${SvcRepo.normalize(comp)}")
            } else {
                AppSettings.markLockBroken(this, comp, true)
                Diag.log("lock", "restore-fail target=${SvcRepo.normalize(comp)} reason=${res.reason}")
            }
        }
        Diag.log("keep", "restore reason=$healReason target=${SvcRepo.normalize(comp)} ok=${res.ok}")
        return res.ok
    }

    /**
     * 清理「toggle 写进了 settings 但没绑定成功」的残留组件。
     *
     * ══ 为什么需要（2026-12-10）══
     *
     * restoreOne 的失败分支原来只记 consecutiveFails，不碰 settings。
     * 而 toggle 失败时可能已经把组件写进 enabled_accessibility_services ——
     * 等 ColorOS 稍后真把它绑上，就变成两个读屏同时朗读。
     *
     * ══ 为什么必须加两道守卫 ══
     *
     * 守护服务的本职是「把该开的开起来」。如果它开始盲目关服务，
     * 一旦判断出错就变成「守护把用户正在用的读屏关掉」——
     * 那比残留一个没绑上的服务严重得多。
     *
     * 所以只在**同时**满足下面两条时才清：
     *   ① comp 确实在 settings 里（没写进去就无残留可言）
     *   ② 除它以外已有别的读屏在跑（关它绝不会让你失声）
     * 少任何一条都直接跳过。
     */
    private fun cleanupFailedResidue(comp: String) {
        runCatching {
            val norm = SvcRepo.normalize(comp)
            // 守卫①：只在「读屏」上做。非读屏服务（我们的守护/点按代理、
            // 用户加的辅助服务）本来就不参与互斥，一律不碰。
            if (!AssistantBridge.isScreenReaderComp(norm)) return
            // 守卫②：settings 里得真有它
            if (!SvcRepo.isEnabled(this, norm)) return
            // 守卫③：必须有别的读屏在跑，否则关完就没人朗读了
            val others = SvcRepo.enabledComps(this)
                .filter { AssistantBridge.isScreenReaderComp(it) }
                .filter { it != norm }
            if (others.isEmpty()) {
                Diag.log("keep", "残留清理跳过 target=$norm：除它之外没有其他读屏在跑")
                return
            }
            // 走 ReaderGate 的关闭通道（bypassLock + 整包族清理）。
            // 这里只关这一个包族，用 enforce 保留 others.first() 即可。
            Diag.log(
                "keep",
                "残留清理 target=$norm（另有 " + others.size + " 个读屏在跑：" +
                    others.joinToString(",") + "）"
            )
            ReaderGate.enforce(this, others.first(), "guard-residue")
        }.onFailure {
            Diag.log("keep", "残留清理异常：" + it.javaClass.simpleName)
        }
    }

    /** 只在本服务存活期间做定时；不写 AlarmManager，因此不会出现“自我续期”的闹钟。 */
    private fun scheduleTick() {
        if (tickScheduled) return
        val next = when {
            AppSettings.fastGuard(this) -> 5_000L
            AppSettings.repairIntervalMs(this) > 0 -> AppSettings.repairIntervalMs(this)
            else -> 0L
        }
        if (next <= 0) return
        tickScheduled = true
        handler.postDelayed(tick, next)
    }

    private fun assess() {
        val desired = SvcRepo.prefs(this).getBoolean("desired_on", false)
        val locked = AppSettings.lockedComps(this)
        val want = buildList {
            if (desired) {
                add(GuardA11yService.COMP)
                if (AppSettings.tapDesiredOn(this@GuardService)) add(TapAgentService.COMP)
            }
            // 加锁项：即使守护关闭也立即补回（用户明确要求“加锁=不许被关”）
            addAll(locked)
        }.map { SvcRepo.normalize(it) }.distinct()
            .filter { needsRepair(it) }
        if (want.isEmpty()) return
        // 同一个服务在短时间内不重复修：写 enabled_accessibility_services 会让系统重新
        // 绑定服务，绑定过程本身又会触发 unbind/connect 回调 → 再评估 → 再修，
        // 形成抖动。这里按服务做 2 秒节流，把这类自我触发的重入挡掉。
        val now = SystemClock.uptimeMillis()
        val todo = want.filter { comp ->
            val last = lastRepairAt[comp] ?: 0L
            if (now - last < REPAIR_THROTTLE_MS) {
                Diag.log("assess", "skip throttled target=${SvcRepo.normalize(comp)}")
                false
            } else {
                lastRepairAt[comp] = now
                true
            }
        }
        if (todo.isEmpty()) return
        Thread {
            // 2026-12-09：修复线程自己兜异常，并且 goForeground 必须在 finally 里跑。
            // 原来 restoreOne 抛异常时，线程直接死，goForeground 不执行 →
            // 通知栏计数永远停在旧值，用户看到「守护没反应」。
            try {
                todo.forEach { comp -> restoreOne(comp, locked = locked.contains(comp)) }
            } catch (t: Throwable) {
                Diag.log("assess", "修复线程异常：" + t.javaClass.simpleName + " " + t.message)
            } finally {
                handler.post { goForeground() }
            }
        }.start()
    }

    // ══ 状态表：必须是线程安全的（2026-12-09 稳定性体检）══
    //
    // 这四个表的读写发生在两个线程上：
    //   · 主线程：assess() 里 filter 阶段读 lastRepairAt 并回写
    //   · 修复线程：assess() 起的 Thread 里，restoreOne() 读 lastTryAt /
    //     consecutiveFails / lastSettingsWriteAt 并回写
    //   · 另加 ContentObserver 回调（主线程）也会走 assess()
    //
    // 原来只有 lastSettingsWriteAt 是 ConcurrentHashMap，另外三个是裸 HashMap。
    // 两个线程同时 put 一个 HashMap 会丢更新，极端情况还会死循环
    // （Java 8 之前的链表成环；Java 8+ 改成红黑树后是丢数据）。
    // 丢更新在这里的后果是「退避计数不涨」→ 一直用 10 秒基数重试，
    // 正好造成注释里记录过的那次「30 分钟失败数 89 → 447」的修复风暴。
    //
    // 统一换成 ConcurrentHashMap：读多写少，锁粒度小，代价可忽略。
    /** 每个目标上次真正执行修复的时刻，用于节流 */
    private val lastRepairAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 每个目标的连续失败次数，用于指数退避 */
    private val consecutiveFails = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastTryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 上次写入 settings 的时刻（用于冷却，防止 ColorOS 竞态下的重复写）。 */
    private val lastSettingsWriteAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private companion object {
        /** 同一目标两次修复的最小间隔 */
        const val REPAIR_THROTTLE_MS = 2_000L

        /** 退避基数：第 n 次连续失败等 BACKOFF_BASE shl (n-1) 毫秒 */
        const val BACKOFF_BASE_MS = 10_000L

        /** 退避上限 5 分钟 */
        const val BACKOFF_MAX_MS = 300_000L

        /**
         * settings 变化后，给系统多少时间自己把服务绑起来再判定「卡死」。
         *
         * 3 秒是 ColorOS 的实测下限：AccessibilityManagerService 收到
         * settings 变化 → 解析列表 → startService → 等 onServiceConnected，
         * 冷启动要 1-2 秒。短于此会把正常绑定中的服务误判成 Crashed，
         * 进而触发「清空列表再写回」——那个操作会让读屏短暂掉线。
         */
        const val STUCK_PROBE_DELAY_MS = 3_000L

        /**
         * 进程被拉起来后，等 AccessibilityManagerService 注册完监听再评估。
         *
         * 太早评估会读到「settings 里有、但还没绑」的中间态；虽然 needsRepair
         * 已经不再为这种情况写设置，但会白跑一次 IPC。
         */
        const val FIRST_ASSESS_DELAY_MS = 1_500L
    }

    /**
     * 这个服务是否需要补。
     *
     * 原来的判断只有「设置列表里没有它」。但服务进程被系统杀掉以后，
     * 名字还留在 enabled_accessibility_services 里，于是这里判定为正常、
     * 永远不会去拉活 —— 这正是「通知显示失败远多于成功」的原因之一。
     *
     * 现在两种都算需要补：
     *   1) 设置列表里没有
     *   2) 列表里有，但服务实例没连上（进程已死或绑定失败）
     *
     * 这里用不等候的快速判断：本方法在主线程巡检里被频繁调用，
     * 不能为了等绑定回调而阻塞。真正的「启动竞态」由 restoreOne 前的
     * 一次短等待处理（见 isBound 的宽限逻辑），避免开机时刷一串假失败。
     */
    /**
     * 是否需要修复这个服务。
     *
     * ══ 关键改动（v4.9.2）══
     *
     * 原来：设置里没有 → 需要修；有但没绑定 → 也需要修。
     *
     * 问题：ColorOS 上「有但没绑定」是**正常的中间态**（系统正在绑定）。
     * 这时候去重写 settings 会：
     *   ① 触发系统弹「检测到无障碍权限」
     *   ② 触发 FraudBehaviorDetectManager 干预，把设置改回中间态
     *   ③ 下一轮又判「需要修」→ 死循环，每 6 分钟弹一次
     *
     * 现在：**只有设置里真的没有**才需要修。
     * 设置里有、只是还没绑定 → 什么都不做，等系统自己绑完。
     */
    private fun needsRepair(comp: String): Boolean {
        return !SvcRepo.isEnabled(this, comp)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}