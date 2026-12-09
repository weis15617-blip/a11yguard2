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

    /** 上次处理的包名 + 时刻。 */
    @Volatile
    private var lastPkg = ""
    @Volatile
    private var lastAt = 0L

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
            SvcRepo.invalidateAll()
            SvcRepo.all(ctx)
                .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                .map { SvcRepo.normalize(it.comp) }
                .firstOrNull { StuckServiceRepair.isBoundNow(ctx, it) }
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
    fun onForegroundApp(ctx: Context, pkg: String) {
        if (!enabled(ctx)) return
        if (pkg.isEmpty()) return
        // 自己的包不处理（用户在设置页里操作时不该触发切换）
        if (pkg == ctx.packageName) return

        val now = SystemClock.uptimeMillis()
        // 同包名防抖
        if (pkg == lastPkg && now - lastAt < DEBOUNCE_MS) return
        // 并发防抖
        if (switching) {
            Diag.log("appbind", "上一个切换还在进行，跳过 " + pkg)
            return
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
            // 当前应用没有绑定（或用户手动选过）→ 检查要不要恢复
            if (!restoreOnExit(ctx)) {
                lastPkg = pkg
                lastAt = now
                return
            }
            val prevPkg = enterPkg(ctx)
            val prevReader = enterReader(ctx)

            // 没有「进入过绑定应用」的记录 → 无需恢复
            if (prevPkg.isEmpty() || prevReader.isEmpty()) {
                lastPkg = pkg
                lastAt = now
                return
            }

            // 已经恢复过了（记录还在但读屏就是它）→ 清掉记录即可
            val isRunning = runCatching {
                SvcRepo.isEnabled(ctx, prevReader) &&
                    StuckServiceRepair.isBoundNow(ctx, prevReader)
            }.getOrDefault(false)

            if (isRunning) {
                Diag.log("appbind", "退出到 " + pkg + "，原读屏已在跑，清理记录")
                clearEnterState(ctx)
                lastPkg = pkg
                lastAt = now
                return
            }

            lastPkg = pkg
            lastAt = now
            switching = true
            Diag.log(
                "appbind",
                "退出到未绑定应用 " + pkg + "，恢复进入前的读屏 " + prevReader +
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

                    // 关掉除原读屏外的其他读屏（回到单读屏状态）
                    SvcRepo.invalidateAll()
                    val companions = AppSettings.companionList(ctx)
                        .map { SvcRepo.normalize(it) }.toSet()
                    val normPrev = SvcRepo.normalize(prevReader)
                    SvcRepo.all(ctx)
                        .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                        .map { SvcRepo.normalize(it.comp) }
                        .filter { it != normPrev && it !in companions }
                        .forEach { other ->
                            val r = ToggleRouter.toggle(ctx, other, false)
                            Diag.log("appbind", "退出恢复时关闭 " + other + " ok=" + r.ok)
                        }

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

        // 已经开着这个读屏就不用切
        if (runCatching { SvcRepo.isEnabled(ctx, target) }.getOrDefault(false) &&
            runCatching { StuckServiceRepair.isBoundNow(ctx, target) }.getOrDefault(false)
        ) {
            // 记录进入状态（即使不用切，也要记住"进来之前是哪个"）
            if (enterPkg(ctx) != pkg) {
                val cur = currentReader(ctx)
                if (cur != null && SvcRepo.normalize(cur) != SvcRepo.normalize(target)) {
                    saveEnterState(ctx, pkg, cur)
                    Diag.log("appbind", "已在目标读屏，快照进入前状态 " + cur)
                }
            }
            lastPkg = pkg
            lastAt = now
            return
        }

        lastPkg = pkg
        lastAt = now
        switching = true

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

                // 关其他读屏（互斥）
                SvcRepo.invalidateAll()
                val companions = AppSettings.companionList(ctx)
                    .map { SvcRepo.normalize(it) }.toSet()
                val normTarget = SvcRepo.normalize(target)
                SvcRepo.all(ctx)
                    .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                    .map { SvcRepo.normalize(it.comp) }
                    .filter { it != normTarget && it !in companions }
                    .forEach { other ->
                        val r = ToggleRouter.toggle(ctx, other, false)
                        Diag.log("appbind", "关闭 " + other + " ok=" + r.ok)
                    }

                // 确认绑定
                val bound = ReaderSwitchGuard.waitBound(ctx, target, 2500L)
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
