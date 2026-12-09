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
        val target = userChoiceOf(ctx, pkg) ?: bindingOf(ctx, pkg) ?: return

        // 已经开着这个读屏就不用切
        if (runCatching { SvcRepo.isEnabled(ctx, target) }.getOrDefault(false) &&
            runCatching { StuckServiceRepair.isBoundNow(ctx, target) }.getOrDefault(false)
        ) {
            lastPkg = pkg
            lastAt = now
            return
        }

        lastPkg = pkg
        lastAt = now
        switching = true

        Diag.log("appbind", "前台=" + pkg + " 目标读屏=" + target)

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
