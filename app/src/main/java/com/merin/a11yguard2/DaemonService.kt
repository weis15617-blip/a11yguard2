package com.merin.a11yguard2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock

/**
 * 独立守护进程（对标系统 mms_service 的架构）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么要多一个进程（2026-12-07 架构重构）
 * ══════════════════════════════════════════════════════════════════
 *
 * 实测数据对比（本机 ColorOS / Android 16）：
 *
 *   com.android.mms:mms_service   oom_score_adj 100   ← 独立守护进程
 *   com.android.mms（主进程）      oom_score_adj 925   ← 随时可杀
 *   com.oplus.camera              oom_score_adj 995   ← 随时可杀
 *   com.merin.a11yguard2（单进程） oom_score_adj 100   ← 只有这一个
 *
 * 短信/相机的稳定性来源不是「不被杀」——它们同样有 16 次
 * o-kill 记录 —— 而是**被杀后有人能把它拉回来**：
 *
 *   主进程（UI，随时可杀）
 *        ↕
 *   守护进程（:mms_service，几乎不会死）
 *        ↓ 收事件时
 *   拉起主进程
 *
 * 用户完全感觉不到中断。
 *
 * 而 a11yguard2 之前是**单进程**：
 *
 *   唯一进程 → 被 o-kill → 无障碍服务、闹钟回调、点按代理全部消失
 *            → 没有任何东西能拉回来 → 4.5 小时不恢复
 *
 * 本类就是那个「不会死的守护进程」。
 *
 * ══════════════════════════════════════════════════════════════════
 * 设计要点
 * ══════════════════════════════════════════════════════════════════
 *
 * ① **独立进程**（AndroidManifest 里 android:process=":daemon"）
 *    主进程被杀时本进程继续运行；反之亦然。
 *
 * ② **只做最轻的事**
 *    不加载 UI、不碰无障碍、不做 I/O 密集操作 —— 越轻越难被杀。
 *    它只负责：定期检查主进程状态 → 没了就拉起。
 *
 * ③ **自己也是前台服务**
 *    oom_adj 才会是 100 而不是 900+。
 *
 * ④ **心跳写文件**
 *    主进程定期写心跳文件，本进程读文件判断主进程是否还活着。
 *    比 bindService 更轻（不建立 IPC 连接）。
 */
class DaemonService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        Diag.log("daemon", "守护进程创建 pid=" + android.os.Process.myPid())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (!started) {
            started = true
            startWatching()
        }
        // 被杀后要求系统重启（守护进程本身也要 sticky）
        return START_STICKY
    }

    /**
     * 提升到前台服务。
     *
     * 通知做得很低调：低优先级、不响铃、不可清除（用户手动清会杀掉守护进程）。
     */
    private fun goForeground() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL, "守护进程", NotificationManager.IMPORTANCE_MIN
                    ).apply {
                        setShowBadge(false)
                        enableVibration(false)
                        setSound(null, null)
                    }
                )
            }
            // ══ 通知合并（避免两条重复）══
            //
            // 原来 GuardService 一条（id=1001）、DaemonService 一条（id=1002），
            // 用户会看到两个"无障碍守护运行中"。
            //
            // 现在两个服务用**同一个 notification id + 同一个 channel**，
            // 系统会视为同一条通知（后发的覆盖前者），用户只看到一条。
            //
            // 用 Keepalive.NOTIFY_ID（1001）而不是自己的 1002。
            // 这样无论哪个服务先起来，都是那一条通知。
            val n: Notification = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, Keepalive.CHANNEL)
                    .setContentTitle("无障碍守护运行中")
                    .setContentText("保障快捷键与语音快捷键随时可用")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setOngoing(true)
                    .setPriority(Notification.PRIORITY_MIN)
                    .setGroup(GROUP_KEY)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
                    .setContentTitle("无障碍守护运行中")
                    .setContentText("保障快捷键与语音快捷键随时可用")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setOngoing(true)
                    .setPriority(Notification.PRIORITY_MIN)
                    .setGroup(GROUP_KEY)
                    .build()
            }
            // 复用 GuardService 的通知 id —— 系统会覆盖而不是新增
            startForeground(Keepalive.NOTIFY_ID, n)
        }.onFailure {
            Diag.log("daemon", "前台化失败：" + it.javaClass.simpleName)
        }
    }

    /**
     * 心跳监视：主进程没了就拉起来。
     *
     * 用「主进程最后一次写心跳的时间」判断，不依赖任何 IPC。
     */
    private fun startWatching() {
        val task = object : Runnable {
            override fun run() {
                runCatching { checkMain() }
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
        handler.postDelayed(task, CHECK_INTERVAL_MS)

        // ══ 零延迟恢复通道（2026-12-09）══
        //
        // 用户反馈：「恢复速度慢，能不能缩到最短」
        //
        // 原来的 30 秒轮询是最坏情况下的延迟。现在加上事件驱动：
        // AccessibilityManager 的状态变化回调会在服务被解绑的**瞬间**触发，
        // 延迟从 30 秒降到 1-2 秒。
        //
        // 轮询保留作为兜底 —— 万一系统没发状态变化（罕见但可能），
        // 30 秒的轮询仍然能发现并修复。
        runCatching {
            A11yStateWatcher.start(this)
            Diag.log("daemon", "已启用零延迟恢复通道")
        }

        // ══ 静默应用自愈（2026-12-09）══
        //
        // 场景：用户进了银行 App，读屏被静默关闭，此时进程被 o-kill。
        // 重启后如果不知道"上次静默了什么"，用户就永久失声了。
        //
        // 所以启动时检查：如果存在未恢复的记录，且当前不在静默应用里，
        // 立即补回读屏。
        runCatching {
            val mainAlive = isMainProcessAlive()
            if (mainAlive) {
                // 主进程活着时由它自己处理，避免两个进程抢
                Diag.log("daemon", "主进程在跑，静默自愈交给主进程")
            } else {
                Diag.log("daemon", "主进程不在，检查静默状态")
                SilenceApps.healOnStart(this, currentFrontPkg())
            }
        }

        Diag.log("daemon", "开始监视主进程，间隔 ${CHECK_INTERVAL_MS / 1000}s")
    }

    private fun checkMain() {
        // ── ① 主进程还活着吗 ──
        val mainAlive = isMainProcessAlive()

        // ── ② 无障碍服务还在吗（这才是用户真正感知的）──
        //
        // ══ 关键修正（2026-12-07）══
        //
        // 不能读 GuardA11yService.instance —— 那是主进程的静态变量，
        // daemon 在独立进程（:daemon）里读到的永远是 null。
        //
        // 之前的后果：daemon 每 30 秒都判定为"异常"，反复调
        // SelfHeal.sync() 做无用功，还把每日写入配额耗光，
        // 真正需要修复时反而没配额可用。
        //
        // 正确做法：查系统 Settings 里的 enabled_accessibility_services
        // 字符串 —— 这是跨进程共享的真实状态。
        val a11yOk = runCatching {
            val raw = android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            raw.contains(packageName)
        }.getOrDefault(false)

        // ══ 读屏唯一性巡检（2026-12-09）══
        //
        // 用户要求：不管任何原因，读屏只能有一个在跑。
        // 这里收敛「任何来源」造成的并存（系统竞态/历史脏数据/其他 App 写入）。
        runCatching { ReaderGate.sweep(this, "daemon") }

        if (mainAlive && a11yOk) return   // 一切正常

        Diag.log(
            "daemon",
            "检测到异常：主进程=$mainAlive 无障碍服务=$a11yOk，开始修复"
        )

        // ── ③ 补回服务设置（这是恢复快捷键的关键）──
        //
        // 注意：本进程也要能用 SelfHeal。
        // 它依赖 SvcRepo.prefs 和 AppSettings，都是文件级操作，跨进程可用。
        runCatching {
            val n = SelfHeal.sync(this, "daemon")
            if (n > 0) Diag.log("daemon", "补回 $n 个服务")
        }

        // ── ④ 拉起主进程的前台服务 ──
        runCatching {
            val i = Intent(this, GuardService::class.java)
                .putExtra(Keepalive.EXTRA_CHECK, true)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            Diag.log("daemon", "已请求拉起 GuardService")
        }.onFailure {
            Diag.log("daemon", "拉起被拒：" + it.javaClass.simpleName)
        }

        // ── ⑤ Shizuku 通道（最强手段，有就用）──
        //
        // shizuku_server 以 uid 2000(shell) 运行，不在 o-kill 的目标范围。
        // 它能做的事普通应用做不到：
        //   · am start-foreground-service 不受 Android 12+ FGS 限制
        //   · settings put 不弹窗、不被 ColorOS 拒
        //
        // 所以我们自己的两条路（SelfHeal + GuardService）都可能失败，
        // 但 Shizuku 这条路通常能成功。
        //
        // 前提：用户授权过 Shizuku，且 shizuku_server 活着。
        // 未就绪时本调用静默返回 false，不影响上面逻辑。
        val shizukuOk = runCatching {
            if (ShizukuKeepalive.ready(this)) {
                Diag.log("daemon", "Shizuku 就绪，走系统身份修复")
                ShizukuKeepalive.heal(this)
            } else false
        }.getOrDefault(false)
        if (shizukuOk) Diag.log("daemon", "Shizuku 修复成功")

        // ── ⑥ 同时排一个闹钟做双重保险 ──
        runCatching { Keepalive.scheduleCheck(this) }
    }

    /**
     * 主进程是否存活。
     *
     * 用 /proc 扫描自己包名的进程 —— 不需要任何 IPC 或权限。
     */
    /**
     * 当前前台应用包名（尽力猜测）。
     *
     * 用 AccessibilityManager 拿不到前台，这里退而求其次：
     * 读最近一次记录的前台包名（由主进程写入）。
     * 如果读不到就返回空字符串 → healOnStart 会执行恢复。
     *
     * 为什么保守：宁可多恢复一次读屏，也不能因为判断不出前台而让用户失声。
     */
    private fun currentFrontPkg(): String =
        SvcRepo.prefs(this).getString("last_foreground_pkg", "").orEmpty()

    private fun isMainProcessAlive(): Boolean {
        return runCatching {
            val myPid = android.os.Process.myPid()
            java.io.File("/proc").listFiles()
                ?.asSequence()
                ?.filter { it.isDirectory && it.name.all { c -> c.isDigit() } }
                ?.any { dir ->
                    val pid = dir.name.toIntOrNull() ?: return@any false
                    if (pid == myPid) return@any false    // 跳过自己
                    val cmdline = runCatching {
                        java.io.File(dir, "cmdline").readText().trim { it <= ' ' }
                    }.getOrDefault("")
                    // 主进程的 cmdline 就是包名；本进程是 包名:daemon
                    cmdline == packageName
                } ?: false
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        Diag.log("daemon", "守护进程销毁")
        runCatching { A11yStateWatcher.stop() }
        // 守护进程自己被杀也要能重启：排一个 10 秒后的闹钟
        runCatching {
            val am = getSystemService(android.app.AlarmManager::class.java)
            val pi = android.app.PendingIntent.getForegroundService(
                this, DAEMON_REQ,
                Intent(this, DaemonService::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE or
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.setAndAllowWhileIdle(
                android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 10_000L,
                pi
            )
        }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "guard_daemon"

        /** 与 GuardService 共用的通知分组键（两个服务同组，用户只看到一个聚合通知）。 */
        private const val GROUP_KEY = "com.merin.a11yguard2.GUARD"
        const val NOTIFY_ID = 1002
        const val DAEMON_REQ = 2010

        /**
         * 轮询兜底间隔。
         *
         * 2026-12-09：30 秒 → 10 秒。
         *
         * 现在有 A11yStateWatcher 做事件驱动（1-2 秒响应），
         * 轮询只是「万一系统没发状态变化」的兜底，
         * 所以可以更密一些而不担心耗电 —— 只扫 /proc 目录 + 读一次
         * Settings 字符串，两三次文件读取而已。
         */
        private const val CHECK_INTERVAL_MS = 10_000L

        /** 启动守护进程（幂等）。 */
        fun start(ctx: Context) {
            runCatching {
                val i = Intent(ctx, DaemonService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
                else ctx.startService(i)
            }.onFailure {
                Diag.log("daemon", "启动失败：" + it.javaClass.simpleName)
            }
        }
    }
}
