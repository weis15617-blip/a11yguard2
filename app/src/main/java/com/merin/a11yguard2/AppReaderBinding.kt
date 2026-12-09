package com.merin.a11yguard2

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock

/**
 * 按应用自动切换读屏 —— 打开微信自动用 A 读屏，打开读书软件自动用 B。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要（2026-12-09 用户提出）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户原话：
 *   「扫描手机上的应用，右侧有一个绑定读屏软件。比如说打开微信，
 *     自动就切换到哪一个读屏软件，打开到读书，就自动切换到哪一个读屏软件」
 *
 * 这是盲人用户真实的工作流：
 *   · 微信/QQ  → 需要读消息列表、快速定位新消息，某读屏的列表导航更强
 *   · 读书 App → 需要连续朗读、朗读质量高，某读屏的长文朗读更好
 *   · 浏览器   → 需要读网页结构、图片描述，某读屏的 OCR 更强
 *
 * 现在用户只能手动切，切完再打开 App，很麻烦。
 *
 * ══════════════════════════════════════════════════════════════════
 * 实现要点
 * ══════════════════════════════════════════════════════════════════
 *
 * ① **检测前台应用**：靠 GuardA11yService 的 TYPE_WINDOW_STATE_CHANGED，
 *    从 event.packageName 拿到包名。不需要 QUERY_ALL_PACKAGES 之外的权限。
 *
 * ② **防抖**：窗口状态变化非常频繁（弹窗、切 Activity 都会触发），
 *    必须做两级防抖：
 *      · 同包名 N 秒内不重复切（切换本身要 1-3 秒）
 *      · 切换进行中不再触发新的切换
 *
 * ③ **不抢用户意图**：如果用户在某个 App 里手动切了读屏，
 *    记录「这个 App 用户手动选过 X」，下次进来优先按用户的选择，
 *    而不是按绑定表。用户手动操作永远优先于自动规则。
 *
 * ④ **失败静默**：自动切换失败不要播报，否则在用户正在用的 App 里
 *    突然冒出语音会很干扰。只在手动切换时播报。
 */
object AppReaderBinding {

    private const val PREF = "app_reader_bind"

    /** 同一包名的再次触发最小间隔（切换本身要 1-3 秒）。 */
    private const val DEBOUNCE_MS = 6000L

    /** 切换进行中的标志，避免并发切换。 */
    @Volatile
    private var switching = false

    // ══ switching 卡死兜底（2026-12-09）══
    //
    // 切换线程若在 ToggleRouter / ReaderGate / waitBound 里被卡住
    // （ColorOS 偶发 binder 阻塞），switching=true 永不复位，
    // 之后所有窗口事件都被"上一个切换还在进行"吃掉 —— 表现为
    // 「第一次进 QQ 切换正常，之后再也不切了」。
    //
    // 这里记下每次置 true 的时刻；入口处超过 15 秒强制复位。
    // 真在跑的切换 Thread 自己有 finally switching=false，
    // 强制复位最坏情况只是并发跑两个切换，ReaderGate 会收敛。
    @Volatile
    private var switchingSince = 0L
    private const val SWITCHING_TIMEOUT_MS = 15_000L

    /** 上次处理的包名 + 时刻。 */
    @Volatile
    private var lastPkg = ""
    @Volatile
    private var lastAt = 0L

    // ══════════════════════════════════════════════════════════════
    // 小窗 / 多窗口抖动检测（2026-12-09）
    // ══════════════════════════════════════════════════════════════
    //
    // 用户原话：「开启分享小窗模式，两个随便跳，跳得比较厉害」
    //
    // 小窗模式的特征：两个应用轮流抢前台，包名每次都不一样。
    // 原来的防抖只判断「同包名」，在这里完全失效 → 读屏每秒切一次。
    //
    // 检测方法：记录最近几次切到的包名，如果窗口期内出现了
    // ≥2 个不同的包反复出现，就判定为抖动。
    //
    // 判定为抖动后：静默 STABLE_WAIT_MS，等用户操作稳定下来再考虑切换。
    @Volatile
    private var recentPkgs: MutableList<Pair<String, Long>> = mutableListOf()

    /** 抖动检测窗口：这段时间内来回切就算抖动。 */
    private const val JITTER_WINDOW_MS = 5_000L

    /** 抖动判定阈值：窗口内不同包名的切换次数达到这个数就算抖。 */
    private const val JITTER_THRESHOLD = 4

    /** 桌面/launcher 包名（抖动统计时排除：切出去再回来是正常操作）。 */
    private fun launcherPkg(ctx: Context): String = runCatching {
        val intent = android.content.Intent(
            android.content.Intent.ACTION_MAIN
        ).addCategory(android.content.Intent.CATEGORY_HOME)
        val info = ctx.packageManager.resolveActivity(intent, 0)
        info?.activityInfo?.packageName ?: ""
    }.getOrDefault("")

    // ══ 桌面包名缓存（2026-12-09 稳定性体检 P1-3）══
    //
    // launcherPkg() 是 resolveActivity = PackageManager IPC。
    // 它原来在 onForegroundApp 的抖动统计里**每次窗口事件**都调一次，
    // 而那段还在 synchronized(this) 里 —— 几十个事件/秒，
    // 每次一个 IPC，还占着锁让切换线程排队。
    //
    // 桌面包名只在换桌面时变，缓存 60 秒。
    @Volatile
    private var homePkgCache = ""
    @Volatile
    private var homePkgCacheAt = 0L
    private const val HOME_PKG_TTL_MS = 60_000L

    private fun cachedLauncherPkg(ctx: Context): String {
        val now = SystemClock.uptimeMillis()
        val c = homePkgCache
        if (c.isNotEmpty() && now - homePkgCacheAt < HOME_PKG_TTL_MS) return c
        val v = runCatching { launcherPkg(ctx) }.getOrDefault("")
        if (v.isNotEmpty()) {
            homePkgCache = v
            homePkgCacheAt = now
        }
        return v
    }

    /** 抖动后的静默期：这段时间内完全不切换。 */
    private const val STABLE_WAIT_MS = 8_000L

    /** 上次判定抖动后的静默截止时刻。 */
    @Volatile
    private var quietUntil = 0L

    // ══════════════════════════════════════════════════════════════
    // 退出恢复的「延迟确认」（2026-12-09）
    // ══════════════════════════════════════════════════════════════
    //
    // 用户反馈：「我 QQ 绑定了天坦，但是切换到 QQ 的时候，
    //            天坦打开它又关闭了」
    //
    // 根因：QQ 内部会产生**不同包名**的窗口事件
    // （WebView、悬浮窗、子进程、分享面板…），
    // 每个事件都会让 bound == null → 触发「退出恢复」→ 切回解说 → 天坦被关。
    //
    // 修复：不在绑定应用时不立即恢复，而是记一个「待恢复」时刻。
    // 只有连续稳定在非绑定应用 EXIT_CONFIRM_MS 之后，才真的恢复。
    // 期间只要又回到任何绑定应用，就取消待恢复。
    //
    // 这个值不能太短（QQ 内部弹窗可能持续几秒），
    // 也不能太长（用户按 Home 后要等太久才切回）。
    @Volatile
    private var pendingRestoreAt = 0L

    // ══ 退出恢复等待（2026-12-09 用户要求可调）══
    //
    // 用户原话：「从 QQ 切换到桌面、从 QQ 切换到微信，
    //            这些读屏切换的时间，在设置里增加一个可以自己控制，
    //            默认设置五秒，到时候想调多少就调多少」
    //
    // 存「秒」（Int），SeekBar 一格一秒，避免小数。
    const val EXIT_CONFIRM_DEFAULT_S = 5
    const val EXIT_CONFIRM_MIN_S = 1
    const val EXIT_CONFIRM_MAX_S = 60

    /** 离开绑定应用后，等这么久还不在绑定应用里，才执行恢复（毫秒）。 */
    fun exitConfirmMs(ctx: Context): Long =
        SvcRepo.prefs(ctx).getInt("exit_confirm_s", EXIT_CONFIRM_DEFAULT_S)
            .coerceIn(EXIT_CONFIRM_MIN_S, EXIT_CONFIRM_MAX_S) * 1000L

    fun setExitConfirmMs(ctx: Context, seconds: Int) {
        SvcRepo.prefs(ctx).edit()
            .putInt("exit_confirm_s", seconds.coerceIn(EXIT_CONFIRM_MIN_S, EXIT_CONFIRM_MAX_S))
            .apply()
        Diag.log("appbind", "退出恢复等待 = $seconds 秒")
    }

    /** 最近一次窗口事件对应的非空包名（看门狗到点后用它复查当前场景）。 */
    @Volatile
    private var lastSeenPkg: String = ""

    /** 看门狗代数：取消或触发一次恢复就 +1，让在飞的看门狗醒来后自判失效。 */
    @Volatile
    private var restoreGen = 0

    /** 取消待恢复：清零时刻 + 让在飞的看门狗失效。 */
    @Synchronized
    private fun cancelRestoreTimer() {
        pendingRestoreAt = 0L
        restoreGen++
    }

    /**
     * 外部掐掉退出恢复计时（静默应用进入时调用）。
     *
     * 静默应用会把所有读屏关掉，此时若退出恢复计时器还在跑，
     * 几秒后到期会把刚关掉的读屏又开回来 —— 直接破坏静默。
     */
    fun cancelPendingRestore(ctx: Context, reason: String) {
        val had = pendingRestoreAt != 0L
        cancelRestoreTimer()
        if (had) Diag.log("appbind", "取消退出恢复（" + reason + "）")
    }

    /**
     * 点燃退出恢复的看门狗（2026-12-09 二修）。
     *
     * 原实现只在「下一个窗口事件到达」时检查是否到期 ——
     * 但用户停在一个界面不动时没有任何新事件，恢复被无限期搁置，
     * 表现为「退出去半天不还原」。
     * 现在到点后主动复查一次，事件流静止也能按时恢复。
     */
    @Synchronized
    private fun armRestoreTimer(ctx: Context, now: Long) {
        val wait = exitConfirmMs(ctx)   // 用户可调（默认 5 秒）
        pendingRestoreAt = now + wait
        restoreGen++
        val gen = restoreGen
        Thread {
            // 裸线程必须自己兜异常（2026-12-09 稳定性体检）。
            // 这里做的正是「把用户的读屏开回来」——一旦抛出去，
            // 默认处理器会直接杀掉整个进程，用户当场失声，
            // 而且 Diag 一行都不会留。失败也要留下遗言再退出。
            try {
                android.os.SystemClock.sleep(wait + 500L)
                if (gen != restoreGen) return@Thread   // 期间被取消/重置
                if (pendingRestoreAt == 0L) return@Thread
                if (switching) return@Thread           // 有切换在跑，交给下一个事件
                val pkgNow = lastSeenPkg
                if (pkgNow.isEmpty() || AssistantBridge.isScreenReader(pkgNow)) return@Thread
                // 用户已进入多窗口/小窗 → 不复活，交给事件流
                val mw = runCatching {
                    TapAgentService.instance?.isInMultiWindow()
                }.getOrDefault(false)
                if (mw == true) return@Thread
                // bypassDebounce=true：同包防抖会拦住「自己叫醒自己」的复查
                onForegroundApp(ctx, pkgNow, false, true)
            } catch (t: Throwable) {
                Diag.log("appbind", "退出恢复看门狗异常：" + t.javaClass.simpleName + " " + t.message)
            }
        }.start()
    }

    /** 是否属于同一个应用的附属窗口（同包名 or 有关联前缀）。 */
    private fun sameAppFamily(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // 前缀关系也算同族（如 com.tencent.mobileqq 与 com.tencent.mobileqq.xxx）
        val short = if (a.length < b.length) a else b
        val long = if (a.length < b.length) b else a
        return long.startsWith(short + ".") || long.startsWith(short + ":")
    }

    // ══ 小窗开关（用户可关掉小窗模式的自动切换）══
    //
    // 默认开启：小窗模式下如果两个应用都绑了不同读屏，理想情况下应该
    // 以「用户实际操作的那个」为准。但检测哪个是"焦点"很难，
    // 所以默认策略是：抖动时暂停切换，稳定后再切。
    //
    // 关掉它：小窗/多窗口时完全不切换，保持进入小窗前的读屏。
    private const val KEY_SWITCH_IN_WINDOW = "app_bind_switch_multiwin"

    fun switchInMultiWindow(ctx: Context): Boolean =
        SvcRepo.prefs(ctx).getBoolean(KEY_SWITCH_IN_WINDOW, true)

    fun setSwitchInMultiWindow(ctx: Context, on: Boolean) {
        SvcRepo.prefs(ctx).edit().putBoolean(KEY_SWITCH_IN_WINDOW, on).apply()
        Diag.log("appbind", "小窗切换开关 " + on)
    }

    /** 开关：总开关。 */
    fun enabled(ctx: Context): Boolean =
        SvcRepo.prefs(ctx).getBoolean("app_bind_enabled", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        SvcRepo.prefs(ctx).edit().putBoolean("app_bind_enabled", on).apply()
        Diag.log("appbind", "总开关 " + on)
    }

    // ══ 退出恢复开关 ══
    //
    // 默认开启。理由：不开的话，退出绑定应用后读屏还留在那个应用专用的
    // 读屏上，用户再进别的应用又切一次，容易出现「两个读屏同时跑」。
    //
    // 关掉它的话：进入绑定应用切一次，之后一直保持，直到下次进入别的
    // 绑定应用。适合「我就想在所有地方都用某个读屏」的场景。
    private const val KEY_RESTORE_ON_EXIT = "app_bind_restore_exit"

    fun restoreOnExit(ctx: Context): Boolean =
        SvcRepo.prefs(ctx).getBoolean(KEY_RESTORE_ON_EXIT, true)

    fun setRestoreOnExit(ctx: Context, on: Boolean) {
        SvcRepo.prefs(ctx).edit().putBoolean(KEY_RESTORE_ON_EXIT, on).apply()
        Diag.log("appbind", "退出恢复开关 " + on)
    }

    // ══ 进入前的读屏快照 ══
    //
    // 存在 prefs 而不是内存，因为主进程随时可能被 o-kill。
    // 存内存变量会导致「被杀一次就忘了该恢复什么」。
    private const val KEY_ENTER_READER = "app_bind_enter_reader"
    private const val KEY_ENTER_PKG = "app_bind_enter_pkg"

    private fun saveEnterState(ctx: Context, pkg: String, reader: String?) {
        SvcRepo.prefs(ctx).edit()
            .putString(KEY_ENTER_PKG, pkg)
            .putString(KEY_ENTER_READER, reader.orEmpty())
            .apply()
    }

    private fun enterPkg(ctx: Context): String =
        SvcRepo.prefs(ctx).getString(KEY_ENTER_PKG, "").orEmpty()

    private fun enterReader(ctx: Context): String =
        SvcRepo.prefs(ctx).getString(KEY_ENTER_READER, "").orEmpty()

    /** 供 UI 调用：清理退出恢复记录。 */
    fun clearEnterStatePublic(ctx: Context) {
        clearEnterState(ctx)
        Diag.log("appbind", "手动清理退出恢复记录")
    }

    private fun clearEnterState(ctx: Context) {
        SvcRepo.prefs(ctx).edit()
            .remove(KEY_ENTER_PKG)
            .remove(KEY_ENTER_READER)
            .apply()
    }

    /** 当前正在跑的那个读屏（用于进出快照）。 */
    private fun currentReader(ctx: Context): String? {
        return runCatching {
            // ══ 用 enabledComps，不用 all()（2026-12-09 稳定性体检）══
            //
            // 本函数在 onForegroundApp 里被调两次（幂等检查 + 切换前快照），
            // 而 onForegroundApp 由 onAccessibilityEvent 主线程同步调用。
            //
            // 原来走 all()：78 次 IPC（installed + queried 两个来源）
            // + 44 次 loadIcon PNG 解码，乘 2 次，全在无障碍主线程上。
            // 实测 ANR 就是这么来的。
            //
            // 现在只有 enabledComps（1 次 Secure settings 读取）
            // + isBoundNow（1 次 getEnabledAccessibilityServiceList）。
            val bound = StuckServiceRepair.boundComponents(ctx)
            SvcRepo.enabledComps(ctx)
                .filter { AssistantBridge.isScreenReaderComp(it) }
                .firstOrNull { it in bound }
        }.getOrNull()
    }

    /**
     * 绑定表：包名 → 读屏组件。
     *
     * 存成 "pkg1=comp1\npkg2=comp2" 的形式（不用 JSON，跨进程读写简单）。
     */
    fun bindings(ctx: Context): Map<String, String> {
        val raw = SvcRepo.prefs(ctx).getString(PREF, "").orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return raw.split("\n")
            .mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) null
                else line.substring(0, i).trim() to
                    SvcRepo.normalize(line.substring(i + 1).trim())
            }
            .toMap()
    }

    fun setBinding(ctx: Context, pkg: String, comp: String?) {
        val map = HashMap<String, String>(bindings(ctx))
        if (comp.isNullOrEmpty()) map.remove(pkg) else map[pkg] = SvcRepo.normalize(comp)
        val text = map.entries.joinToString("\n") { it.key + "=" + it.value }
        SvcRepo.prefs(ctx).edit().putString(PREF, text).apply()
        Diag.log("appbind", "绑定 " + pkg + " -> " + (comp ?: "无"))
    }

    /** 某个应用绑定了哪个读屏（可能为空）。 */
    fun bindingOf(ctx: Context, pkg: String): String? = bindings(ctx)[pkg]

    /**
     * 用户在某 App 里手动切读屏时调用，记住这个选择。
     *
     * 存储格式："pkg=comp"，与绑定表分开（用户手动 > 自动规则）。
     */
    fun rememberUserChoice(ctx: Context, pkg: String, comp: String) {
        val raw = SvcRepo.prefs(ctx).getString("app_user_choice", "").orEmpty()
        val map = HashMap<String, String>()
        raw.split("\n").forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) map[line.substring(0, i)] = line.substring(i + 1)
        }
        map[pkg] = SvcRepo.normalize(comp)
        SvcRepo.prefs(ctx).edit()
            .putString("app_user_choice", map.entries.joinToString("\n") { it.key + "=" + it.value })
            .apply()
    }

    private fun userChoiceOf(ctx: Context, pkg: String): String? {
        val raw = SvcRepo.prefs(ctx).getString("app_user_choice", "").orEmpty()
        return raw.split("\n")
            .firstOrNull { it.startsWith(pkg + "=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 前台应用变化时调用（由 GuardA11yService 的 onAccessibilityEvent 触发）。
     *
     * @param pkg 前台应用包名
     */
    fun onForegroundApp(ctx: Context, pkg: String, inMultiWindow: Boolean = false, bypassDebounce: Boolean = false) {
        if (!enabled(ctx)) return
        if (pkg.isEmpty()) return

        // ══ 多窗口/小窗判定（2026-12-09）══
        //
        // 用户反馈：「开启分享小窗模式，两个随便跳，跳得比较厉害」
        //
        // 提前知道在多窗口里，就不用等抖动发生才反应。
        //
        // 策略：
        //   · 用户关了小窗切换 → 直接不切
        //   · 开着 → 进静默期，等用户把窗口摆稳定
        if (inMultiWindow) {
            if (!switchInMultiWindow(ctx)) {
                Diag.log("appbind", "多窗口且用户关闭了小窗切换，跳过 " + pkg)
                return
            }
            val nowMw = SystemClock.uptimeMillis()
            if (nowMw >= quietUntil) {
                quietUntil = nowMw + STABLE_WAIT_MS
                Diag.log(
                    "appbind",
                    "多窗口环境，静默 " + (STABLE_WAIT_MS / 1000) + " 秒再考虑切换（当前 " + pkg + "）"
                )
            }
            return
        }
        // 自己的包不处理（用户在设置页里操作时不该触发切换）
        if (pkg == ctx.packageName) return

        val now = SystemClock.uptimeMillis()
        lastSeenPkg = pkg

        // ══ 小窗/多窗口抖动检测（2026-12-09）══
        //
        // 用户反馈：「开启分享小窗模式，两个随便跳，跳得比较厉害」
        //
        // 小窗模式下两个应用轮流抢前台，包名每次不同，
        // 原来的"同包名防抖"完全失效 → 读屏每秒切一次。
        //
        // 处理顺序：
        //   ① 用户关掉了小窗切换 → 抖动时直接不切
        //   ② 处于抖动静默期 → 不切
        //   ③ 检测到新抖动 → 进静默期
        synchronized(this) {
            // 清理窗口外的记录
            recentPkgs.removeAll { now - it.second > JITTER_WINDOW_MS }
            // 记录本次（同族包折叠成主包，QQ 的 :web/:plugin 不再各自计数）
            if (recentPkgs.lastOrNull()?.first != pkg) {
                val pkgKey = bindings(ctx).keys.filter { sameAppFamily(pkg, it) }
                    .firstOrNull() ?: pkg
                recentPkgs.add(pkgKey to now)
            }

            // 统计窗口内不同包名的切换次数
            val distinctCount = recentPkgs.map { it.first }.distinct().size
            val switchCount = recentPkgs.size

            // ══ 误判修复（2026-12-09 三修）══
            //
            // 用户反馈：绑定 QQ，第一次进 QQ 切换正常；
            // 退出再进就"钝了" —— 第二次进去不再切换。
            //
            // 根因就是这行：桌面也算"一个不同包名"。
            // [QQ, 桌面, QQ] 在 5 秒窗口里 = 2 个包 3 次切换
            // → 误判为小窗抖动 → 静默 8 秒，把重进吃掉。
            //
            // 修复三件套：
            //   ① 桌面/launcher 不计入抖动（切出去再回来是正常操作）
            //   ② 阈值 3 → 4（多一次容错，快进快出不再误触）
            //   ③ 判定后不再无条件静默 —— 检查当前包是否已绑定，
            //      绑定了就取消恢复计时器并放行（见下）
            // ══ 桌面包名：必须缓存（2026-12-09 稳定性体检 P1-3）══
            //
            // launcherPkg() 走 resolveActivity = PackageManager IPC。
            // 原来这里每次窗口事件都调一次，而且在 synchronized(this) 块里 ——
            // 几十个事件/秒 × 一次 IPC，还会把别的线程堵在锁上。
            // 桌面包名一辈子不会变（换桌面才变），缓存 60 秒足够。
            val homePkg = cachedLauncherPkg(ctx)
            val realSwitchCount = recentPkgs.count { it.first != homePkg }
            val isJitter = distinctCount >= 2 && realSwitchCount >= JITTER_THRESHOLD

            if (isJitter) {
                // 用户关掉了小窗切换 → 永不切
                if (!switchInMultiWindow(ctx)) {
                    Diag.log(
                        "appbind",
                        "小窗抖动中且用户关闭了切换，跳过 " + pkg +
                            "（窗口内 " + realSwitchCount + " 次、" + distinctCount + " 个包）"
                    )
                    lastPkg = pkg
                    lastAt = now
                    return
                }

                // 开了切换但还在静默期 → 等待
                if (now < quietUntil) {
                    // ══ 关键：当前包已绑定 → 不能光跳过 ══
                    //
                    // 之前的 bug：抖动静默里只 return，不碰恢复计时器。
                    // 用户快速「QQ→桌面→QQ」后回到 QQ，看门狗还在跑，
                    // 8 秒静默期间恢复到期，把刚切好的天坦又切走。
                    // 现在回到绑定应用必须取消恢复。
                    if (bindingOf(ctx, pkg) != null || userChoiceOf(ctx, pkg) != null) {
                        cancelRestoreTimer()
                        Diag.log("appbind", "抖动静默中回到绑定应用 " + pkg + "，取消恢复计时")
                    }
                    Diag.log(
                        "appbind",
                        "小窗抖动静默中（还剩 " + (quietUntil - now) / 1000 + "s），跳过 " + pkg
                    )
                    lastPkg = pkg
                    lastAt = now
                    return
                }

                // 首次判定抖动 → 进静默期，让用户先稳定下来
                quietUntil = now + STABLE_WAIT_MS
                Diag.log(
                    "appbind",
                    "检测到小窗抖动（窗口内 " + realSwitchCount + " 次切换、" +
                        distinctCount + " 个不同应用），静默 " + (STABLE_WAIT_MS / 1000) + " 秒"
                )
                lastPkg = pkg
                lastAt = now
                return
            }
        }

        // 同包名防抖（原有逻辑，保留；看门狗自查时绕过）
        if (!bypassDebounce && pkg == lastPkg && now - lastAt < DEBOUNCE_MS) return

        // 并发防抖（带卡死兜底）
        if (switching) {
            // 15 秒还没复位 = 上一个切换线程卡死了 → 强制复位放行
            if (now - switchingSince > SWITCHING_TIMEOUT_MS) {
                Diag.log(
                    "appbind",
                    "上一个切换已 " + (now - switchingSince) / 1000 +
                        " 秒未完成，判定卡死，强制放行 " + pkg
                )
                switching = false
            } else {
                Diag.log("appbind", "上一个切换还在进行，跳过 " + pkg)
                return
            }
        }

        // 优先级：用户手动选择 > 绑定表
        val bound = userChoiceOf(ctx, pkg) ?: bindingOf(ctx, pkg)

        // ══════════════════════════════════════════════════════════
        // 退出绑定应用 → 恢复原读屏（2026-12-09）
        // ══════════════════════════════════════════════════════════
        //
        // 用户原话：「如果不这样做，它很容易开启两个读屏软件，
        //            所以说这肯定是不允许的」
        //
        // 场景：
        //   桌面(解说) → 进 QQ(切天坦) → 退出 QQ
        //   → 天坦还开着，用户再进微信（没绑定）又手动切一个
        //   → 两个读屏同时跑
        //
        // 解法：退出到未绑定应用时，切回「进入绑定应用之前那个读屏」。
        //
        // 为什么是「切回」而不是「关掉」：
        //   盲人失声比读屏选错严重得多。绝不能出现「退出后一个读屏都没有」。
        if (bound == null) {
            // ══ 读屏自己的窗口不参与退出恢复（2026-12-09 二修）══
            //
            // 根因：读屏被切进来时，它自己的启动页/权限弹窗也是窗口事件
            // （包名如 com.android.tback），绑定表里没有它 → bound==null
            // → 被当成「已退出绑定应用」，恢复计时被点燃，确认到期后把
            // 刚打开的读屏又关掉 —— 这就是「切到 QQ 天坦打开又关闭」
            // 反复出现的第二个源头（第一个：QQ 子包名窗口，
            // 已由 EXIT_CONFIRM_MS + 同族判断挡住）。
            if (AssistantBridge.isScreenReader(pkg)) {
                Diag.log("appbind", pkg + " 是读屏自己的窗口，不触发退出恢复")
                lastPkg = pkg
                lastAt = now
                return
            }
            // ══ 退出恢复（带延迟确认）══
            //
            // 用户反馈：「我 QQ 绑定了天坦，但是切换到 QQ 的时候，
            //            天坦打开它又关闭了」
            //
            // 根因：QQ 内部会产生不同包名的窗口事件（WebView/悬浮窗/分享面板），
            // 每个都让 bound==null → 立即触发恢复 → 天坦被关。
            //
            // 修复：不立即恢复，先记「待恢复」时刻。
            // 只有连续 EXIT_CONFIRM_MS 都不在任何绑定应用里，才真的恢复。
            // 期间只要回到绑定应用（哪怕不同包名但同族），就取消待恢复。
            if (!restoreOnExit(ctx)) {
                cancelRestoreTimer()
                lastPkg = pkg
                lastAt = now
                return
            }
            val prevPkg = enterPkg(ctx)
            val prevReader = enterReader(ctx)

            // 没有「进入过绑定应用」的记录 → 无需恢复
            if (prevPkg.isEmpty() || prevReader.isEmpty()) {
                cancelRestoreTimer()
                lastPkg = pkg
                lastAt = now
                return
            }

            // ══ 判断这个包是不是「原来那个绑定应用的同族」══
            //
            // 场景：绑定的是 com.tencent.mobileqq，QQ 内部冒出
            // com.tencent.mobileqq:web / .plugin 之类 → 属于同族
            // → 用户还在 QQ 里，不该恢复
            if (sameAppFamily(pkg, prevPkg)) {
                  Diag.log("appbind", pkg + " 与 " + prevPkg + " 同族，视为仍在原应用内")
                cancelRestoreTimer()
                lastPkg = pkg
                lastAt = now
                return
            }

            // ══ 检查其他绑定应用是否覆盖了这个包 ══
            //
            // 有些应用会通过第三方包名启动（如微信读书 via 微信），
            // 如果新包自己也绑了读屏，那属于「进入另一个绑定应用」，
            // 上面 bound != null 分支已处理，不会走到这里。
            // 这里再做一次保险：若有任何绑定应用的同族包，也不恢复。
            val coveredByOther = bindings(ctx).keys.any { b ->
                SvcRepo.normalize(b) != "" && sameAppFamily(pkg, b)
            }
            if (coveredByOther) {
                Diag.log("appbind", pkg + " 属于其他绑定应用的同族，不恢复")
                cancelRestoreTimer()
                lastPkg = pkg
                lastAt = now
                return
            }

            // ══ 原读屏已经在跑 → 清记录即可 ══
            val isRunning = runCatching {
                SvcRepo.isEnabled(ctx, prevReader) &&
                    StuckServiceRepair.isBoundNow(ctx, prevReader)
            }.getOrDefault(false)

            if (isRunning) {
                Diag.log("appbind", "退出到 " + pkg + "，原读屏已在跑，清理记录")
                clearEnterState(ctx)
                cancelRestoreTimer()
                lastPkg = pkg
                lastAt = now
                return
            }

            // ══ 延迟确认 ══
            //
            // 第一次到达一个「非绑定、非同族」的应用 → 只记时刻，不动作。
            // 如果 EXIT_CONFIRM_MS 内又回到了绑定应用，上面的分支会清零。
            if (pendingRestoreAt == 0L) {
                armRestoreTimer(ctx, now)
                Diag.log(
                    "appbind",
                    "离开绑定应用到 " + pkg + "，等待 " + (exitConfirmMs(ctx) / 1000) +
                        " 秒确认后再恢复（看门狗已启动）"
                )
                lastPkg = pkg
                lastAt = now
                return
            }

            if (now < pendingRestoreAt) {
                Diag.log(
                    "appbind",
                    "恢复确认中（还剩 " + (pendingRestoreAt - now) / 1000 + "s），当前 " + pkg
                )
                lastPkg = pkg
                lastAt = now
                return
            }

            // ══ 缺陷4 修复：复查「恢复目标」是否被中途换掉 ══
            //
            // 用户反馈的完整场景：QQ 绑天坦，进 QQ 自动切天坦；退出 QQ
            // 回到桌面 → 理应 4 秒后恢复解说。但如果这 4 秒里用户
            // 刚好又打开另一个绑定应用（或手动切了读屏），
            // enterState 已被覆盖成新场景，此时再按旧快照恢复 = 二次误切。
            //
            // 这里在真正动手前再读一次 prefs，与进入分支使用的是同源数据，
            // 确认「要恢复的就是当初记下的」。不一致 → 放弃本次恢复。
            val prevPkgNow = enterPkg(ctx)
            val prevReaderNow = enterReader(ctx)
            if (prevPkgNow != prevPkg || prevReaderNow != prevReader) {
                Diag.log(
                    "appbind",
                    "快照已被覆盖（" + prevPkg + "→" + prevPkgNow +
                        "），放弃本次恢复，等新场景自己触发"
                )
                lastPkg = pkg
                lastAt = now
                return
            }

            // 确认通过 → 真的恢复
            cancelRestoreTimer()
            lastPkg = pkg
            lastAt = now
            switching = true
            switchingSince = now
            Diag.log(
                "appbind",
                "确认退出绑定应用（当前 " + pkg + "），恢复进入前的读屏 " + prevReader +
                    "（来自 " + prevPkg + "）"
            )

            Thread {
                try {
                    // 先开原读屏（不能先关，否则中间空窗 = 失声）
                    val open = ToggleRouter.toggle(ctx, prevReader, true)
                    Diag.log("appbind", "恢复开启 " + prevReader + " -> " + open.logLine())
                    if (!open.ok) {
                        // 开不起来就保留现状 —— 有读屏总比没有好
                        Diag.log("appbind", "恢复失败，保留当前读屏（避免失声）")
                        return@Thread
                    }

                    // 确认绑上了再关其他的
                    runCatching {
                        ReaderSwitchGuard.waitBound(ctx, prevReader, 2_500L)
                    }

                    // 统一走 ReaderGate：回到单读屏状态（2026-12-09）
                    ReaderGate.enforce(ctx, prevReader, "appbind-exit")

                    clearEnterState(ctx)
                    Diag.log("appbind", "退出恢复完成")
                } catch (th: Throwable) {
                    Diag.log("appbind", "恢复异常：" + th.javaClass.simpleName)
                } finally {
                    switching = false
                }
            }.start()
            return
        }

        // ── 下面是有绑定的情况 ──
        val target = bound

        // ══ 进入绑定应用 → 取消待恢复 ══
        cancelRestoreTimer()

        // ══════════════════════════════════════════════════════════
        // 幂等检查（2026-12-09 用户要求）
        // ══════════════════════════════════════════════════════════
        //
        // 用户原话：
        //   「绑定同样的，那不肯定就直接启动同样的吗？就不必切换了。
        //     有区别再切换，没区别那不就不切换了？
        //     比如说解说绑定了 10 个软件都一样，那就根本不需要切换」
        //
        // 原实现的问题：用 isEnabled + isBoundNow 两个条件判断，
        // 而 isBoundNow 需要无障碍管理器里真的有它。
        // 读屏正在启动时（已 enabled 但还没 bound）会误判为"需要切换"，
        // 于是做一次多余的 toggle(开) + toggle(关别人)，读屏被闪一下。
        //
        // 现在：直接比较「当前真正在跑的读屏」和「目标」。
        // 相同 → 什么都不做（连 settings 都不写）。
        val curReader = currentReader(ctx)
        if (curReader != null &&
            SvcRepo.normalize(curReader) == SvcRepo.normalize(target)
        ) {
            // 完全不用切换：目标读屏已经在跑
            // 但仍要记录「进入前状态」，供退出时恢复
            if (enterPkg(ctx) != pkg) {
                // 记下进入前的读屏 —— 但当前跑的就是 target，
                // 说明用户进这个应用之前用的也是它，或已经被别的逻辑切过了。
                // 这种情况下退出后应该恢复到什么？
                //
                // 保留已有记录（如果有的话），不要覆盖成 target，
                // 否则退出时会「恢复成 target」，等于没恢复。
                if (enterReader(ctx).isEmpty()) {
                    saveEnterState(ctx, pkg, target)
                    Diag.log("appbind", "已在目标读屏，记录 " + target + " 供退出参考")
                }
            }
            Diag.log(
                "appbind",
                "目标读屏已在跑，无需切换（" + pkg + " → " + target + "）"
            )
            lastPkg = pkg
            lastAt = now
            return
        }

        lastPkg = pkg
        lastAt = now
        switching = true
        switchingSince = now

        // 切换前快照「当前读屏」，供退出时恢复
        val before = currentReader(ctx)
        saveEnterState(ctx, pkg, before)
        Diag.log(
            "appbind",
            "前台=" + pkg + " 目标=" + target + " 切换前=" + before
        )

        Thread {
            try {
                // 用不带播报的静默切换：自动切换时不要打断用户
                //
                // 直接走 ToggleRouter，不用 ReaderSwitchGuard.switchSafely，
                // 因为后者会 TTS 播报，在用户正在使用的 App 里很干扰。
                val open = ToggleRouter.toggle(ctx, target, true)
                Diag.log("appbind", "开启 " + target + " -> " + open.logLine())
                if (!open.ok) return@Thread

                // ══════════════════════════════════════════════════════
                // 顺序修正：先确认新读屏绑上了，再关旧的（2026-12-09）
                // ══════════════════════════════════════════════════════
                //
                // 原顺序是 enforce() → waitBound()：
                //   enforce 先把除 target 以外的读屏全部关掉（含用户原来的读屏），
                //   然后才去确认 target 到底绑上没有。
                //
                // 问题在于 target 完全可能「开关是打开的，但绑不上」——
                // 无障碍服务被系统标记 Crashed、被省电策略拦下、或者组件本身
                // 已经损坏。这时用户手上一个可用读屏都没有，当场失声，
                // 而且没有任何提示（自动切换是静默的，不播报）。
                //
                // 这违反本项目最基本的一条硬约束：
                //   「任何时刻至少有一个读屏可用」。
                //
                // 改成：先等 target 绑定成功；失败就回滚到切换前的读屏，
                // 并且**不执行 enforce**，把现状原样保留。
                val bound = ReaderSwitchGuard.waitBound(ctx, target, 2_500L)
                if (!bound) {
                    Diag.log("appbind", "新读屏未绑定，放弃切换并保留原状：" + target)
                    // 回滚：切换前的读屏如果被开过又关掉，这里补开
                    if (before != null &&
                        SvcRepo.normalize(before) != SvcRepo.normalize(target)
                    ) {
                        val back = runCatching { ToggleRouter.toggle(ctx, before, true) }
                            .getOrNull()
                        Diag.log(
                            "appbind",
                            "回滚开启 " + before + " -> " +
                                (back?.logLine() ?: "异常")
                        )
                    }
                    return@Thread
                }

                // 统一走 ReaderGate（2026-12-09）：加锁挡不住互斥
                ReaderGate.enforce(ctx, target, "appbind")
                Diag.log("appbind", "切换完成 bound=" + bound)
            } catch (t: Throwable) {
                Diag.log("appbind", "切换异常：" + t.javaClass.simpleName)
            } finally {
                switching = false
            }
        }.start()
    }

    /**
     * 诊断文本（设置页展示）。
     */
    fun describe(ctx: Context): String {
        if (!enabled(ctx)) return "按应用切换读屏：已关闭"
        val map = bindings(ctx)
        if (map.isEmpty()) return "按应用切换读屏：已开启，但还没有绑定任何应用"
        return buildString {
            append("按应用切换读屏：已开启，绑定 ")
            append(map.size)
            append(" 个应用\n")
            map.entries.take(8).forEach { (pkg, comp) ->
                val appLabel = runCatching {
                    val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
                    ctx.packageManager.getApplicationLabel(ai).toString()
                }.getOrDefault(pkg)
                val readerLabel = runCatching { SvcRepo.labelOf(ctx, comp) }.getOrDefault(comp)
                append("  · ")
                append(appLabel)
                append(" → ")
                append(readerLabel)
                append("\n")
            }
            if (map.size > 8) append("  ……还有 " + (map.size - 8) + " 个\n")
        }
    }
}
