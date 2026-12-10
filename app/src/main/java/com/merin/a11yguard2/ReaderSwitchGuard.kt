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
            SystemClock.sleep(BIND_POLL_MS)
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
    // ══ 共享 TTS 引擎（2026-12-09 稳定性体检）══
    //
    // 原来每次播报都 new 一个 TextToSpeech，4 秒后 shutdown。两个代价：
    //   · 引擎冷启动 200–800ms，播报永远慢半拍；切换读屏后 1 秒才听到
    //     「已切到 解说」，用户以为没成功，容易重复按手势 → 又切回去。
    //   · 新建/销毁本身要跨进程绑定 TTS 服务，连按两次会互相打断，
    //     第二次的 speak 被第一次的 shutdown 掐掉 → 静默。
    //
    // 改成进程内单例：首次用到才创建，之后复用；空闲 30 秒后释放，
    // 不长期占用引擎（TTS 服务占用会拉高待机耗电，用户抱怨过续航）。
    @Volatile private var ttsEngine: android.speech.tts.TextToSpeech? = null
    @Volatile private var ttsReady = false
    private val ttsLock = Any()
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val ttsIdle = Runnable {
        synchronized(ttsLock) {
            runCatching { ttsEngine?.shutdown() }
            ttsEngine = null
            ttsReady = false
        }
    }

    private const val TTS_IDLE_MS = 30_000L

    /**
     * 绑定等待链路的固定等待（2026-12-09 稳定性体检抽出，**数值未动**）。
     *
     * · BIND_POLL_MS：问系统「这个读屏绑上了吗」的轮询粒度。
     *   150ms 是实测下限——再密只是空转 query，读屏冷启动本身要 1-2 秒。
     * · TTS_READY_STEP_MS：TTS 引擎异步初始化，就绪前每 50ms 复查一次，
     *   总共最多 20 次（TTS_READY_TRIES）= 1 秒，等不到就放弃播报并释放引擎。
     */
    private const val BIND_POLL_MS = 150L
    private const val TTS_READY_STEP_MS = 50L
    private const val TTS_READY_TRIES = 20

    private fun ensureTts(ctx: Context): android.speech.tts.TextToSpeech? = synchronized(ttsLock) {
        ttsEngine?.let { return it }
        val app = ctx.applicationContext ?: ctx
        lateinit var engine: android.speech.tts.TextToSpeech
        engine = android.speech.tts.TextToSpeech(app) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                ttsReady = true
            } else {
                Diag.log("switchguard", "TTS 初始化失败 status=" + status)
            }
        }
        ttsEngine = engine
        engine
    }

    /**
     * 预热 TTS 引擎（2026-12-10）。
     *
     * 引擎初始化是异步的，首次 announce 要等 200-800ms 才能出声，
     * 而用户按手势切读屏时最需要的就是即时反馈。
     *
     * 在 App 启动 / 守护服务起来时提前调一次，把这份延迟挪到
     * 用户还没操作的时候。不播报任何内容 —— 只创建引擎、等它就绪。
     *
     * 失败无所谓（设备没装 TTS 引擎时本来也播不出来），
     * 后续 announce 会再试一次。
     */
    fun warmUp(ctx: Context) {
        runCatching {
            val app = ctx.applicationContext ?: ctx
            mainHandler.post {
                runCatching {
                    val e = ensureTts(app)
                    if (e != null && ttsReady) {
                        // 就绪后把语言/语速设好，省掉首次 announce 里的两次 setter
                        runCatching {
                            e.language = java.util.Locale.CHINA
                            e.setSpeechRate(1.0f)
                        }
                        Diag.log("switchguard", "TTS 已预热")
                    }
                    // 预热完也要排空闲释放，别一直占着引擎
                    mainHandler.removeCallbacks(ttsIdle)
                    mainHandler.postDelayed(ttsIdle, TTS_IDLE_MS)
                }
            }
        }.onFailure {
            Diag.log("switchguard", "TTS 预热失败：" + it.javaClass.simpleName)
        }
    }

    fun announce(ctx: Context, text: String) {
        runCatching {
            mainHandler.removeCallbacks(ttsIdle)
            val engine = ensureTts(ctx) ?: return
            // 引擎可能还在初始化：每 50ms 复查一次，最多等 1 秒。
            // 等不到就放弃播报并释放引擎，让下次重新创建
            // （旧代码在这种情况下会直接静默返回，用户永远等不到反馈）。
            mainHandler.post(object : Runnable {
                private var tries = 0
                override fun run() {
                    if (!ttsReady) {
                        if (tries++ < TTS_READY_TRIES) {
                            mainHandler.postDelayed(this, TTS_READY_STEP_MS)
                        } else {
                            Diag.log("switchguard", "TTS 1 秒内未就绪，放弃播报：" + text)
                            mainHandler.post(ttsIdle)
                        }
                        return
                    }
                    runCatching {
                        engine.language = java.util.Locale.CHINA
                        engine.setSpeechRate(1.0f)
                        engine.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "reader_switch")
                    }.onFailure {
                        Diag.log("switchguard", "TTS speak 失败：" + it.javaClass.simpleName)
                    }
                    mainHandler.postDelayed(ttsIdle, TTS_IDLE_MS)
                }
            })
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

                // ── ④ 关其他读屏（2026-12-10 修：改走 ReaderGate）──
                //
                // 原实现是 others.forEach { ToggleRouter.toggle(it, false) }，
                // 有两个洞：
                //   ① 加锁的读屏会被 LockLogic.denyClose 拒绝关闭
                //      → 切换后两个读屏并存（加锁语义是「防系统杀」，
                //        不该凌驾于「用户主动切换」）
                //   ② 只关主服务，不关旧读屏同包的伴生服务
                //      → 旧包族残留，可能跟着一起朗读
                // ReaderGate.enforce 两个都处理（bypassLock=true + 整包族清理）。
                SvcRepo.invalidateAll()
                ReaderGate.enforce(ctx, normTarget, "switchSafely:$source")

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
