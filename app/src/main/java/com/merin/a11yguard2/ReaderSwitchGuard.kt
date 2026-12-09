package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock

/**
 * 读屏切换的「安全网」与「语音确认」。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么做这个（2026-12-09）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户提出：「互斥切换解决了盲人在多个读屏间切换时不必担心两个读屏干扰，
 *            这个思路能不能再延伸出更实用的功能」
 *
 * 顺着这个思路往下推，切换读屏这个动作还有三个真实隐患，现有代码都没覆盖：
 *
 * ──────────────────────────────────────────────────────────────────
 * 隐患 ①：切换成功后「没有任何反馈」
 * ──────────────────────────────────────────────────────────────────
 *
 * 盲人按了手势切读屏，切成功了，但新读屏要 1-3 秒才起来。
 * 这期间：
 *   · 旧读屏已经关闭 → 没声音
 *   · 新读屏还没绑定 → 没声音
 *   · 用户不知道操作成功没有，容易重复按 → 又切回去了
 *
 * 解法：切换完成后用**独立 TTS**（不依赖读屏）播报一句
 * 「已切到 解说」。这是全盲用户唯一可靠的确认方式。
 *
 * ──────────────────────────────────────────────────────────────────
 * 隐患 ②：切换失败时「用户的读屏被关光了」
 * ──────────────────────────────────────────────────────────────────
 *
 * 现有 switchReader 已经做了「先开目标，开不起来就中止」，
 * 但还有一种情况它没覆盖：
 *   开目标成功了、关其他也成功了，但**新读屏绑定失败**
 *   （无障碍服务被系统标记 Crashed、或被 o-kill 打断）
 *   → 结果：所有读屏都关着，用户完全失声
 *
 * 解法：切换后确认目标真的 isBound，没绑定就**自动回滚**到原读屏。
 *
 * ──────────────────────────────────────────────────────────────────
 * 隐患 ③：切换通道本身坏了，用户不知道
 * ──────────────────────────────────────────────────────────────────
 *
 * 手势/摇一摇切换依赖 TapAgentService 或 GuardA11yService 在跑。
 * 如果守护服务被杀了，用户按手势没反应，会以为是手机卡了。
 *
 * 解法：切换动作前先检查通道，不通就播报「切换通道不可用」。
 */
object ReaderSwitchGuard {

    /** 切换结果的类型，决定播报什么。 */
    enum class Result {
        /** 成功切到目标，且确认已绑定 */
        OK,

        /** 目标开启成功，但绑定确认超时（可能还在起，也可能被系统拒） */
        OK_UNCONFIRMED,

        /** 目标开启失败，已保留原读屏 */
        ABORTED_KEPT_OLD,

        /** 目标开启失败，且原读屏已关（严重，已尝试回滚） */
        ABORTED_ROLLBACK,

        /** 切换通道不可用（守护服务没跑） */
        NO_CHANNEL,
    }

    /**
     * 切换前检查通道是否可用。
     *
     * 用户按手势 → 事件由辅助服务接收 → 调本类。
     * 如果服务本身没绑上，手势根本不会被收到，所以这里主要防的是
     * 「服务活着但不可用」的中间态。
     */
    fun channelOk(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            ?: return@runCatching false
        if (am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).isEmpty()
        ) return@runCatching false

        // 自己的服务在列表里就算通道可用
        am.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { info ->
            val cn = info.resolveInfo?.serviceInfo?.let {
                android.content.ComponentName(it.packageName, it.name)
            }
            cn?.packageName == ctx.packageName
        }
    }.getOrDefault(false)

    /**
     * 等待目标读屏绑定成功。
     *
     * @param comp    目标组件（normalize 后）
     * @param timeout 最多等多久（默认 3 秒，读屏冷启动通常 1-2 秒）
     * @return true = 确认绑定；false = 超时
     */
    fun waitBound(ctx: Context, comp: String, timeout: Long = 3000L): Boolean {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) {
            if (StuckServiceRepair.isBoundNow(ctx, comp)) return true
            SystemClock.sleep(150)
        }
        return StuckServiceRepair.isBoundNow(ctx, comp)
    }

    /**
     * 用**独立 TTS** 播报切换结果。
     *
     * 为什么不用读屏播报：
     *   切换过程中旧读屏已关、新读屏未起，这时候发无障碍事件是没用的。
     *   只有独立 TTS（系统 TTS 引擎）能保证用户听到。
     *
     * 为什么不用 Toast：
     *   盲人看不见。Toast 对他们是空的。
     *
     * 为什么不用震动：
     *   震动只能表达"有事情发生"，不能表达"切到了哪个"。
     *   多读屏场景下用户需要知道切到了什么。
     */
    fun announce(ctx: Context, text: String) {
        runCatching {
            // 用数组做可变捕获（Kotlin 闭包只能捕获 val）
            val holder = arrayOfNulls<android.speech.tts.TextToSpeech>(1)
            val tts = android.speech.tts.TextToSpeech(ctx) { status ->
                if (status != android.speech.tts.TextToSpeech.SUCCESS) {
                    Diag.log("switchguard", "TTS 初始化失败 status=" + status)
                    return@TextToSpeech
                }
                runCatching {
                    val t0 = holder[0] ?: return@runCatching
                    t0.language = java.util.Locale.CHINA
                    t0.setSpeechRate(1.0f)
                    t0.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "reader_switch")
                    // 播完就释放，避免长期占用 TTS 引擎
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        runCatching { t0.shutdown() }
                    }, 4000L)
                }.onFailure {
                    Diag.log("switchguard", "TTS speak 失败：" + it.javaClass.simpleName)
                }
            }
            holder[0] = tts
        }.onFailure {
            Diag.log("switchguard", "announce 失败：" + it.javaClass.simpleName)
        }
    }

    /**
     * 完整的安全切换流程。
     *
     * 与 Triggers.switchReader 的区别：
     *   switchReader 只负责「开目标 + 关其他」，
     *   本方法负责「检查通道 → 记住原读屏 → 切换 → 确认绑定 → 失败回滚 → 播报」。
     *
     * @param target 目标读屏组件
     * @param source 调用来源（日志用）
     */
    fun switchSafely(ctx: Context, target: String, source: String) {
        Thread {
            try {
                // ── ① 通道检查 ──
                if (!channelOk(ctx)) {
                    Diag.log("switchguard", "通道不可用 source=$source")
                    announce(ctx, "切换通道不可用，请检查无障碍守护")
                    return@Thread
                }

                // ── ② 记住当前读屏（用于失败回滚）──
                SvcRepo.invalidateAll()
                val companions = AppSettings.companionList(ctx)
                    .map { SvcRepo.normalize(it) }.toSet()
                val normTarget = SvcRepo.normalize(target)

                val oldReader = SvcRepo.all(ctx)
                    .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                    .map { SvcRepo.normalize(it.comp) }
                    .firstOrNull { it != normTarget && it !in companions }

                Diag.log("switchguard", "source=$source target=$normTarget old=$oldReader")

                // ── ③ 执行切换（复用原有互斥逻辑）──
                val openRes = ToggleRouter.toggle(ctx, target, true)
                if (!openRes.ok) {
                    Diag.log("switchguard", "目标开启失败，保留原读屏：" + openRes.logLine())
                    announce(ctx, "切换失败，保留当前读屏")
                    return@Thread
                }

                // ── ④ 关其他读屏 ──
                SvcRepo.invalidateAll()
                val others = SvcRepo.all(ctx)
                    .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                    .map { SvcRepo.normalize(it.comp) }
                    .filter { it != normTarget && it !in companions }
                others.forEach { ToggleRouter.toggle(ctx, it, false) }

                // ── ⑤ 确认目标真的绑定了 ──
                val bound = waitBound(ctx, target)
                val label = runCatching { SvcRepo.labelOf(ctx, target) }.getOrDefault(target)

                if (bound) {
                    Diag.log("switchguard", "切换成功且已绑定：$label")
                    announce(ctx, "已切到 $label")
                } else {
                    // 目标没绑上 —— 这是最危险的情况，用户完全失声
                    Diag.log("switchguard", "目标未绑定，尝试回滚到 $oldReader")

                    // 回滚：重新开原读屏
                    if (oldReader != null) {
                        val rb = ToggleRouter.toggle(ctx, oldReader, true)
                        Diag.log("switchguard", "回滚 " + oldReader + " -> " + rb.logLine())
                        if (rb.ok) {
                            waitBound(ctx, oldReader, 2000L)
                            val oldLabel = runCatching { SvcRepo.labelOf(ctx, oldReader) }
                                .getOrDefault(oldReader)
                            announce(ctx, "$label 启动失败，已回到 $oldLabel")
                            return@Thread
                        }
                    }
                    announce(ctx, "$label 启动失败，请检查无障碍设置")
                }
            } catch (t: Throwable) {
                Diag.log("switchguard", "切换异常：" + t.javaClass.simpleName)
                announce(ctx, "切换出错")
            }
        }.start()
    }
}
