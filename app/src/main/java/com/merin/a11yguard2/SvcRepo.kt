package com.merin.a11yguard2

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.LruCache
import android.view.accessibility.AccessibilityManager

data class SvcRow(
    val comp: String,
    val label: String,
    val pkg: String,
    val enabled: Boolean,
    val bound: Boolean,
    val icon: Drawable? = null
)

/** 只读枚举系统无障碍服务；bound 来自 AccessibilityManager，crashed 系统不对外开放（不可得）。 */
object SvcRepo {

    /** 按组件缓存原始应用图标，滚动/重建不重复解码。 */
    private val iconCache = LruCache<String, Drawable>(64)

    // ══════════ 结果缓存（根治 ANR 的关键）══════════
    //
    // SvcRepo.all() 每次要做 90+ 次 IPC + 44 次 PNG 解码（loadIcon），
    // 而 MainActivity 里调用了 7 处。
    // 实测导致主线程卡 5 秒 → ANR（am_anr: Waited 5000ms for FocusEvent）。
    //
    // 加缓存后，3 秒内的重复调用直接返回，只做一次扫描。
    // 无障碍状态变化时由 ToggleRouter 调 invalidateAll() 主动失效。

    @Volatile
    private var cachedAll: List<SvcRow>? = null
    @Volatile
    private var cachedAllAt: Long = 0L
    @Volatile
    private var cachedUserOnly: Boolean = false

    /** 缓存有效期。3 秒内复用，足够覆盖一次界面重建的全部调用。 */
    private const val CACHE_TTL_MS = 30000L

    /**
     * 判断某个无障碍服务组件在本机是否真实存在。
     *
     * 用途：关键词表里可能残留错误的组件名（比如把 TalkBack 清单里的
     * alias 当成真实组件）。切换失败时用它给出明确原因。
     *
     * 注意：用 all() 的缓存，不额外扫包。
     */
    fun compExists(ctx: Context, comp: String): Boolean {
        val norm = normalize(comp)
        return runCatching {
            all(ctx).any { normalize(it.comp) == norm }
        }.getOrDefault(true)
    }

        /** 主动让缓存失效（无障碍状态变化后调）。 */
    fun invalidateAll() {
        cachedAll = null
        cachedAllAt = 0L
    }

    fun clearIconCache() = iconCache.evictAll()

    private fun iconFor(ctx: Context, comp: String, pkg: String, fromResolve: Drawable?): Drawable? {
        iconCache.get(comp)?.let { return it }
        val d = fromResolve ?: runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull()
        if (d != null) {
            iconCache.put(comp, d)
            Diag.log("icon", "load comp=$comp pkg=$pkg type=${d.javaClass.simpleName}")
        } else {
            Diag.log("icon", "fail comp=$comp pkg=$pkg 无图标，用首字占位")
        }
        return d
    }

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("a11yguard2", Context.MODE_PRIVATE)

    fun normalize(comp: String): String {
        val t = comp.trim()
        if (t.isEmpty() || !t.contains('/')) return t
        val pkg = t.substringBefore('/')
        var cls = t.substringAfter('/')
        if (cls.startsWith('.')) cls = pkg + cls
        return "$pkg/$cls"
    }

    
    /**
     * 判断某个组件是否已经在 enabled_accessibility_services 里。
     *
     * ══ 为什么不能直接 contains ══
     *
     * settings 里可能存短格式，也可能存全格式：
     *   com.merin.a11yguard2/.TapAgentService                          （短）
     *   com.merin.a11yguard2/com.merin.a11yguard2.TapAgentService      （全）
     *
     * 而 normalize() 会把短格式转成全格式。如果直接
     *   rawSetting.contains(normalize(comp))
     * 就会因为「全格式字符串不在原始文本里」而误判为"缺失"。
     *
     * 实测后果（ColorOS）：
     *   每 6 分钟自检一次 → 每次都判定缺失 → 每次都写 settings
     *   → 系统每次都弹「检测到无障碍守护获取无障碍权限」
     *
     * 正确做法：把 settings 拆成组件列表，逐个 normalize 后再比对。
     */
    fun isInSettings(rawSetting: String, comp: String): Boolean {
        if (rawSetting.isBlank()) return false
        val target = normalize(comp)
        return rawSetting.split(':').any { normalize(it) == target }
    }

fun enabledComps(ctx: Context): Set<String> {
        val raw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        return raw.split(':').map { normalize(it) }.filter { it.isNotEmpty() }.toSet()
    }

    fun isEnabled(ctx: Context, comp: String): Boolean = enabledComps(ctx).contains(normalize(comp))

    fun all(ctx: Context, userOnly: Boolean = AppSettings.onlyUserApps(ctx)): List<SvcRow> {
        // ── 缓存命中直接返回 ──
        val now = System.currentTimeMillis()
        val hit = cachedAll
        if (hit != null && now - cachedAllAt < CACHE_TTL_MS && cachedUserOnly == userOnly) {
            return hit
        }

        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val installed = runCatching { am.getInstalledAccessibilityServiceList() }.getOrElse { emptyList() }
        val bound = runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { it.id }
                .map { normalize(it) }
                .toSet()
        }.getOrElse { emptySet() }
        val enabled = enabledComps(ctx)
        val pm = ctx.packageManager
        val seen = LinkedHashMap<String, SvcRow>()

        fun put(comp: String, label: String, pkg: String, resolveIcon: Drawable?) {
            val key = normalize(comp)
            if (key.isEmpty() || !key.contains('/')) return
            if (seen.containsKey(key)) return
            val fixed = label.ifBlank { appLabel(ctx, pkg) }
            seen[key] = SvcRow(
                key, fixed, pkg, enabled.contains(key), bound.contains(key),
                iconFor(ctx, key, pkg, resolveIcon)
            )
        }

        // 1) 首选数据源：AccessibilityManager（自带 resolveInfo，标签与服务元数据最准）
        installed.forEach { info ->
            val si = info.resolveInfo.serviceInfo
            val label = runCatching { info.resolveInfo.loadLabel(pm).toString() }
                .getOrElse { si.name }
            val icon = runCatching { info.resolveInfo.loadIcon(pm) }.getOrNull()
                ?: runCatching { si.loadIcon(pm) }.getOrNull()
            put(si.packageName + "/" + si.name, label, si.packageName, icon)
        }
        // 2) 兜底补充：PackageManager 按 action 查，补上 AccessibilityManager 偶发遗漏的组件
        val queried = runCatching {
            pm.queryIntentServices(
                Intent("android.accessibilityservice.AccessibilityService"),
                PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS
            )
        }.getOrElse { emptyList() }
        queried.forEach { ri ->
            val si = ri.serviceInfo ?: return@forEach
            if (si.permission != Manifest.permission.BIND_ACCESSIBILITY_SERVICE) return@forEach
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrElse { si.name }
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
                ?: runCatching { si.loadIcon(pm) }.getOrNull()
            put(si.packageName + "/" + si.name, label, si.packageName, icon)
        }

        Diag.log(
            "svcrepo",
            "installed=${installed.size} queried=${queried.size} merged=${seen.size} " +
                "comps=[${seen.keys.joinToString("|")}]"
        )

        val result = seen.values
            // 占位空壳只给第三方看，不在本 App 的服务列表/触发目标里出现，避免被加锁或置顶
            .filter { it.comp != normalize(TalkBackPlace.SHELL_COMP) }
            .filter { !userOnly || !isSystemApp(ctx, it.pkg) }
            .sortedWith(compareByDescending<SvcRow> { it.enabled }.thenBy { it.label })

        // 写缓存
        cachedAll = result
        cachedAllAt = System.currentTimeMillis()
        cachedUserOnly = userOnly

        return result
    }

    /** 服务自身 label 为空时退回应用名，再退回包名，避免“有服务但被当成无标签丢掉”。 */
    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ctx.packageManager.getApplicationLabel(ai).toString()
    }.getOrNull()?.ifBlank { pkg } ?: pkg

    /** FLAG_SYSTEM 与 FLAG_UPDATED_SYSTEM_APP 分开判断：更新过的系统应用按用户应用看待。 */
    fun isSystemApp(ctx: Context, pkg: String): Boolean = runCatching {
        val flags = ctx.packageManager.getApplicationInfo(pkg, 0).flags
        val system = flags and ApplicationInfo.FLAG_SYSTEM != 0
        val updatedSystem = flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
        system && !updatedSystem
    }.getOrDefault(false)

    fun labelOf(ctx: Context, comp: String): String =
        if (normalize(comp) == normalize(TalkBackPlace.SHELL_COMP)) {
            ctx.getString(R.string.tb_placeholder_label)
        } else {
            all(ctx).firstOrNull { normalize(it.comp) == normalize(comp) }?.label ?: comp
        }
}
