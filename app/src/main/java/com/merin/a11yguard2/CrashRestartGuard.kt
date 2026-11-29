package com.merin.a11yguard2

import android.content.Context
import java.io.File

/**
 * 崩溃重启守卫 —— 参照 GKD（gkd-kit/gkd）的 CrashRestartGuard。
 *
 * 记录崩溃时间戳，**1 分钟内崩 3 次就停止自动重启**，
 * 避免「崩溃 → 重启 → 又崩 → 又重启」的死循环耗尽电量。
 *
 * GKD 原始实现只有 10 行，非常简洁：
 *
 *     class CrashRestartGuard(private val file: File) {
 *         @Synchronized
 *         fun recordCrash(now: Long): Boolean {
 *             val recent = if (file.exists()) file.readLines().map { it.toLong() } else emptyList()
 *             val crashes = recent.filter { now - it in 0 until 60_000L } + now
 *             file.writeText(crashes.takeLast(3).joinToString("\n"))
 *             return crashes.size < 3
 *         }
 *     }
 */
object CrashRestartGuard {

    private const val WINDOW_MS = 60_000L
    private const val MAX_CRASHES = 3

    private fun file(ctx: Context): File = File(ctx.filesDir, "crash_restart.txt")

    /**
     * 记录一次崩溃。
     *
     * @return true = 允许自动重启；false = 一分钟内崩太多次，停止重启
     */
    @Synchronized
    fun recordCrash(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        return runCatching {
            val f = file(ctx)
            val recent = if (f.exists()) {
                f.readLines().mapNotNull { it.trim().toLongOrNull() }
            } else {
                emptyList()
            }
            val crashes = recent.filter { now - it in 0 until WINDOW_MS } + now
            f.writeText(crashes.takeLast(MAX_CRASHES).joinToString("\n"))
            val allow = crashes.size < MAX_CRASHES
            Diag.log(
                "crash",
                "崩溃计数：窗口内 ${crashes.size} 次，" +
                    if (allow) "允许重启" else "停止重启（已达 $MAX_CRASHES 次）"
            )
            allow
        }.getOrDefault(true)
    }

    /** 窗口内崩溃次数。 */
    fun recentCount(ctx: Context, now: Long = System.currentTimeMillis()): Int {
        return runCatching {
            val f = file(ctx)
            if (!f.exists()) return 0
            f.readLines().mapNotNull { it.trim().toLongOrNull() }
                .count { now - it in 0 until WINDOW_MS }
        }.getOrDefault(0)
    }

    /** 用户手动打开 App 时清零。 */
    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
