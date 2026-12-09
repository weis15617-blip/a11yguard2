package com.merin.a11yguard2

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * 应用列表扫描 —— 给「按应用绑定读屏」提供可选的应用清单。
 *
 * ══════════════════════════════════════════════════════════════════
 * 扫描策略（2026-12-09）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户要的是「扫描手机上的应用，右侧绑定读屏」。
 *
 * 但不能把 400 个系统应用全列出来 —— 盲人用户用手指逐个听太痛苦。
 * 所以分三类，默认只显示第三类：
 *
 *   ① USER    用户自己装的（有启动图标、非系统）—— 这是主要场景
 *   ② SYSTEM  系统自带但有启动图标（相机、短信、设置）—— 需要时可显示
 *   ③ HIDDEN  无启动图标 / 纯后台服务 —— 默认不显示（框架、Provider 等）
 *
 * 另外排除本应用自身（在设置页里绑定自己没意义）。
 */
object AppScanner {

    data class AppRow(
        val pkg: String,
        val label: String,
        val isSystem: Boolean,
        /** 是否绑定了读屏（用于列表上显示标记） */
        val boundComp: String?,
    )

    /**
     * 扫描可绑定的应用。
     *
     * @param includeSystem 是否包含系统应用（默认 false）
     */
    fun scan(ctx: Context, includeSystem: Boolean = false): List<AppRow> {
        val pm = ctx.packageManager
        val bindings = AppReaderBinding.bindings(ctx)

        val result = ArrayList<AppRow>()

        val flags = PackageManager.GET_META_DATA
        val packages = runCatching {
            pm.getInstalledApplications(flags)
        }.getOrDefault(emptyList())

        for (ai in packages) {
            // 排除自己
            if (ai.packageName == ctx.packageName) continue

            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem && !includeSystem) continue

            // 必须有启动图标（否则用户永远不会"打开"它，绑定没意义）
            val hasLauncher = runCatching {
                pm.getLaunchIntentForPackage(ai.packageName) != null
            }.getOrDefault(false)
            if (!hasLauncher) continue

            val label = runCatching {
                pm.getApplicationLabel(ai).toString()
            }.getOrDefault(ai.packageName)

            result.add(
                AppRow(
                    pkg = ai.packageName,
                    label = label,
                    isSystem = isSystem,
                    boundComp = bindings[ai.packageName],
                )
            )
        }

        // 排序：先按是否已绑定（已绑定在前），再按名称
        return result.sortedWith(
            compareByDescending<AppRow> { it.boundComp != null }
                .thenBy { it.label }
        )
    }

    /**
     * 已绑定读屏的应用（设置页摘要用）。
     */
    fun boundApps(ctx: Context): List<AppRow> {
        val all = scan(ctx, includeSystem = true)
        return all.filter { it.boundComp != null }
    }

    /**
     * 取某个包的应用名（绑定表里可能有过期记录）。
     */
    fun labelOf(ctx: Context, pkg: String): String = runCatching {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ctx.packageManager.getApplicationLabel(ai).toString()
    }.getOrDefault(pkg)

    /**
     * 这个包是否还装着（用于清理过期绑定）。
     */
    fun installed(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.getApplicationInfo(pkg, 0)
        true
    }.getOrDefault(false)
}
