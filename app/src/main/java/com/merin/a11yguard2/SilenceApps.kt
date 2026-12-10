package com.merin.a11yguard2

import android.content.Context
import android.os.SystemClock

/**
 * 静默应用 —— 打开指定应用时关闭所有读屏。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要（2026-12-09 用户提出）
 * ══════════════════════════════════════════════════════════════════
 *
 * 用户原话：
 *   「设置里面可以再加一个功能，就是选中的软件只要打开了，
 *     这个读屏软件全部关闭，因为有的银行什么它检测」
 *
 * 真实痛点：很多金融类 App（银行、证券、支付）会检测无障碍服务，
 * 检测到就限制功能甚至拒绝登录。盲人用户只能反复手动开关读屏，
 * 极其麻烦，而且登录时刻意关闭读屏意味着他们看不见界面。
 *
 * 所以功能必须做到：
 *   ① 打开静默应用 → 立刻关掉所有读屏
 *   ② 离开静默应用 → 恢复原来的读屏
 *   ③ 全程不需要用户手动操作
 *
 * ══════════════════════════════════════════════════════════════════
 * 安全设计（最重要）
 * ══════════════════════════════════════════════════════════════════
 *
 * 这个功能是「主动让用户失声」，风险比任何其他功能都高。所以：
 *
 *   ① **默认关闭**。必须用户明确开启并勾选应用才生效。
 *
 *   ② **进入前确认**（延迟 ENTER_CONFIRM_MS）。
 *      应用会短暂启动多个进程（闪屏、子进程），不能一看到包名就关。
 *      只有稳定在静默应用里才真的关。
 *
 *   ③ **离开立即恢复**（不等延迟）。
 *      失声状态必须尽快结束，宁可误恢复也不能让用户长时间没声音。
 *
 *   ④ **恢复失败时强制重试**。
 *      恢复不了就读屏全关，用户彻底没法用手机。所以恢复动作
 *      用多轮重试 + 记录状态，即使进程被杀下次启动也要能补回。
 *
 *   ⑤ **白名单优先**。
 *      如果同一应用既在「静默列表」又在「绑定读屏列表」，
 *      静默优先（用户更可能需要它静默）。
 */
object SilenceApps {

    private const val PREF = "silence_apps"
    private const val KEY_ENABLED = "silence_enabled"

    /** 进入静默应用后，稳定多久才真的关读屏。 */
    private const val ENTER_CONFIRM_MS = 1_500L

    /**
     * 恢复读屏失败后，下一轮重试前等多久
     * （2026-12-09 稳定性体检抽出，**数值未动**）。
     *
     * 恢复失败 = 用户失声，所以 doRestore 最多跑 3 轮；每轮之间留 1.2 秒
     * 让系统把上一轮的 settings 写完、把读屏进程拉起来，否则连轮重试全是假失败。
     */
    private const val RESTORE_RETRY_GAP_MS = 1_200L

    /**
     * 记录「进入静默应用前」的读屏列表（可能有多个，含伴生服务）。
     *
     * 存 SharedPreferences 而非内存：进程可能被 o-kill，
     * 如果忘掉了该恢复什么，用户就永久失声了。
     */
    private const val KEY_SAVED_READERS = "silence_saved_readers"
    private const val KEY_SILENCED_AT = "silence_at"

    /** 总开关。 */
    fun enabled(ctx: Context): Boolean =
        SvcRepo.prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        SvcRepo.prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
        Diag.log("silence", "总开关 " + on)
        // 关闭时如果当前处于静默状态，立刻恢复
        if (!on) restoreNow(ctx)
    }

    /** 静默应用列表。 */
    fun list(ctx: Context): Set<String> {
        val raw = SvcRepo.prefs(ctx).getString(PREF, "").orEmpty()
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun setList(ctx: Context, pkgs: Set<String>) {
        SvcRepo.prefs(ctx).edit()
            .putString(PREF, pkgs.joinToString("\n"))
            .apply()
        Diag.log("silence", "列表 " + pkgs.size + " 个：" + pkgs.joinToString(","))
    }

    fun isSilenceApp(ctx: Context, pkg: String): Boolean {
        if (!enabled(ctx)) return false
        val l = list(ctx)
        if (l.isEmpty()) return false
        return l.any { it == pkg }
    }

    /** 当前是否处于「已静默」状态（读屏被我们关掉了）。 */
    fun isSilenced(ctx: Context): Boolean =
        savedReaders(ctx).isNotEmpty()

    /**
     * 从待恢复列表里选出「恢复后应该保留的主读屏」。
     *
     * 2026-12-10 稳定性体检加。背景：doRestore 会把 saved 里所有读屏都开回来
     * （satisfied 判据要求全部恢复成功），而 saved 可能是历史脏数据，
     * 里面有两个不同包族的读屏。全开回来之后必须收敛到一个，
     * 否则用户会听到两路声音同时朗读。
     *
     * 选择优先级与 ReaderGate.sweep 保持一致：
     *   ① 加锁的（用户明确要求「不许被关」）
     *   ② 轮询上次停在那儿的（用户最近在用的）
     *   ③ saved 里的第一个（兜底）
     *
     * @return 要保留的组件；saved 为空时返回 null
     */
    private fun pickRestoreKeep(ctx: Context, saved: List<String>): String? {
        if (saved.isEmpty()) return null
        if (saved.size == 1) return saved.first()

        val locked = AppSettings.lockedComps(ctx).map { SvcRepo.normalize(it) }.toSet()
        val rotateLast = SvcRepo.normalize(AppSettings.rotateLast(ctx))

        val candidates = saved.map { SvcRepo.normalize(it) }
        val keep = candidates.firstOrNull { it in locked }
            ?: candidates.firstOrNull { it == rotateLast }
            ?: candidates.first()
        Diag.log(
            "silence",
            "恢复收敛选主读屏=$keep（锁定命中=${keep in locked}，" +
                "轮询命中=${keep == rotateLast}，saved=" + candidates.size + " 个）"
        )
        return keep
    }

    private fun savedReaders(ctx: Context): List<String> {
        val raw = SvcRepo.prefs(ctx).getString(KEY_SAVED_READERS, "").orEmpty()
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun saveReaders(ctx: Context, comps: List<String>) {
        SvcRepo.prefs(ctx).edit()
            .putString(KEY_SAVED_READERS, comps.joinToString("\n"))
            .putLong(KEY_SILENCED_AT, System.currentTimeMillis())
            .apply()
        Diag.log("silence", "保存待恢复读屏 " + comps.size + " 个")
    }

    private fun clearSaved(ctx: Context) {
        SvcRepo.prefs(ctx).edit()
            .remove(KEY_SAVED_READERS)
            .remove(KEY_SILENCED_AT)
            .apply()
    }

    // ══ 进入确认 ══
    @Volatile
    private var pendingSilenceAt = 0L

    /** 正在静默/恢复中。用 [busySince] 做超时兜底，避免线程卡死后永久失效。 */
    @Volatile
    private var busy = false

    /** [busy] 置为 true 的时刻（uptimeMillis）。 */
    @Volatile
    private var busySince = 0L

    /**
     * busy 超时。
     *
     * 为什么必须要有（2026-12-09 稳定性体检）：
     * doSilence / doRestore 里会调 ToggleRouter.toggle，它内部可能
     * 走 Shizuku 硬杀（8×150ms）＋ pollVerify(3000)，一次最长十几秒。
     * 万一线程因为系统卡住、Shizuku 无响应而长时间不返回，
     * busy 就永远停在 true → onForegroundApp 每次都在开头 return，
     * 用户进银行 App 读屏不关、离开后也永远不恢复（失声）。
     * 对照 AppReaderBinding.switching 已有 15 秒兜底，这里补齐。
     */
    private const val BUSY_TIMEOUT_MS = 20_000L

    /** busy 是否真的在处理中；超过 [BUSY_TIMEOUT_MS] 视为卡死并强制复位。 */
    private fun isBusy(): Boolean {
        if (!busy) return false
        val held = SystemClock.uptimeMillis() - busySince
        if (held > BUSY_TIMEOUT_MS) {
            Diag.log("silence", "上一个操作卡死 " + held + "ms，强制复位 busy")
            busy = false
            busySince = 0L
            return false
        }
        return true
    }

    /** 占位：置 busy 并记录起始时刻。 */
    private fun markBusy() {
        busySince = SystemClock.uptimeMillis()
        busy = true
    }

    /** 释放 busy。 */
    private fun clearBusy() {
        busy = false
        busySince = 0L
    }

    /**
     * 前台应用变化时调用。
     *
     * @param pkg 当前前台包名
     */
    fun onForegroundApp(ctx: Context, pkg: String) {
        if (!enabled(ctx)) return
        if (pkg.isEmpty()) return
        if (pkg == ctx.packageName) return
        if (isBusy()) {
            Diag.log("silence", "上一个操作还在进行，跳过 " + pkg)
            return
        }

        val shouldSilence = isSilenceApp(ctx, pkg)

        if (shouldSilence) {
            // 已经在静默状态 → 不用重复
            if (isSilenced(ctx)) {
                pendingSilenceAt = 0L
                return
            }
            // 延迟确认：应用启动时常有多个进程，稳定一下再关
            val now = SystemClock.uptimeMillis()
            if (pendingSilenceAt == 0L) {
                pendingSilenceAt = now + ENTER_CONFIRM_MS
                Diag.log("silence", "进入静默应用 " + pkg + "，等待确认")
                return
            }
            if (now < pendingSilenceAt) {
                Diag.log("silence", "确认中（还剩 " + (pendingSilenceAt - now) + "ms）")
                return
            }
            pendingSilenceAt = 0L
            doSilence(ctx, pkg)
        } else {
            // 不在静默应用 → 取消待静默
            pendingSilenceAt = 0L
            // 如果当前处于静默状态 → 立即恢复（不等延迟，失声要尽快结束）
            if (isSilenced(ctx)) {
                Diag.log("silence", "离开静默应用到 " + pkg + "，立即恢复读屏")
                doRestore(ctx, "leave")
            }
        }
    }

    /**
     * 关闭所有读屏。
     *
     * 关键：先保存当前列表，再关。
     */
    private fun doSilence(ctx: Context, pkg: String) {
        markBusy()
        Thread {
            try {
                // 用 enabledComps 而不是 all()（2026-12-09 稳定性体检）：
                // 这里只需要「哪些读屏 enabled」，all() 会顺带扫包 + 解码 44 个图标。
                val current = SvcRepo.enabledComps(ctx)
                    .filter { AssistantBridge.isScreenReaderComp(it) }

                if (current.isEmpty()) {
                    Diag.log("silence", "当前没有读屏在跑，无需关闭")
                    return@Thread
                }

                saveReaders(ctx, current)
                Diag.log(
                    "silence",
                    "进入 " + pkg + "，关闭 " + current.size + " 个读屏：" + current.joinToString(",")
                )

                current.forEach { comp ->
                    val r = ToggleRouter.toggle(ctx, comp, false)
                    Diag.log("silence", "关闭 " + comp + " -> " + r.logLine())
                }

                // 确认真的关掉了
                val left = SvcRepo.enabledComps(ctx)
                    .filter { AssistantBridge.isScreenReaderComp(it) }
                Diag.log("silence", "静默完成，剩余 " + left.size + " 个读屏")
            } catch (t: Throwable) {
                Diag.log("silence", "静默异常：" + t.javaClass.simpleName)
            } finally {
                clearBusy()
            }
        }.start()
    }

    /**
     * 恢复保存的读屏。
     *
     * @param reason leave = 用户离开静默应用；manual = 手动/开关关闭
     */
    private fun doRestore(ctx: Context, reason: String) {
        val savedRaw = savedReaders(ctx)
        if (savedRaw.isEmpty()) return

        // ══════════════════════════════════════════════════════════════
        // 先剔除「已经装不回来」的组件（2026-12-09 稳定性体检）
        // ══════════════════════════════════════════════════════════════
        //
        // 下面 satisfied 的判定是 saved.all { ... }：要求每一个都恢复成功。
        // 但只要 saved 里有一个组件被用户卸载了、或者应用更新后组件改名，
        // 它的 toggle 就会永远失败 → satisfied 永远 false →
        // 无限重试、记录永不清理，而且用户每次切前台都白跑三轮
        //（每轮含 toggle + sleep 1.2 秒，最长 4 秒多的空转）。
        //
        // 这种残留会让「静默应用」功能永久处于半坏状态：
        // 读屏能恢复的部分其实早就恢复好了，但记录一直挂着，
        // 下次进静默应用时 saveReaders 会把这份脏数据又存一遍。
        val saved = savedRaw.filter { comp ->
            val exists = runCatching { SvcRepo.compExists(ctx, comp) }.getOrDefault(true)
            if (!exists) Diag.log("silence", "恢复列表里的组件已不存在，剔除：" + comp)
            exists
        }
        if (saved.isEmpty()) {
            Diag.log("silence", "恢复列表全部失效，直接清理记录")
            clearSaved(ctx)
            return
        }
        if (saved.size != savedRaw.size) {
            // 顺手把清洗后的列表写回去，避免下次再走一遍
            runCatching { saveReaders(ctx, saved) }
        }

        markBusy()
        Thread {
            try {
                Diag.log("silence", "恢复读屏（reason=" + reason + "）：" + saved.joinToString(","))

                // 多轮重试：恢复失败 = 用户失声，必须确保成功
                var allOk = false
                for (attempt in 1..3) {
                    var okCount = 0
                    saved.forEach { comp ->
                        val r = ToggleRouter.toggle(ctx, comp, true)
                        if (r.ok) okCount++
                        Diag.log(
                            "silence",
                            "恢复 " + comp + " 第" + attempt + "轮 -> " + r.logLine()
                        )
                    }
                    // 同样用 enabledComps（只需 enabled 判定）。
                    //
                    // 2026-12-10 修：判据从「每一个都恢复成功」改成
                    // 「至少有一个恢复成功」。
                    //
                    // 原来用 saved.all：saved 里只要有一个组件永远开不起来
                    // （被系统标 Crashed、被省电策略拦下、组件名在升级后变了
                    // 但 compExists 还能查到），satisfied 就永远 false →
                    // 白跑 3 轮 × (toggle + 1.2 秒)，记录永不清理，
                    // 用户每次切前台都空转一次。
                    //
                    // 现在的语义更贴近用户要的：**别失声**。只要有一个读屏回来了，
                    // 用户就能听见；剩下的交给下面 pickRestoreKeep + enforce 收敛。
                    SvcRepo.invalidateAll()
                    val running = SvcRepo.enabledComps(ctx)
                        .filter { AssistantBridge.isScreenReaderComp(it) }
                    val restored = saved.filter { s -> running.any { it == s } }
                    val satisfied = restored.isNotEmpty()
                    // 记录还没回来的那些，便于排查（不算失败）
                    val stillMissing = saved.filter { it !in restored }
                    Diag.log(
                        "silence",
                        "第" + attempt + "轮后：目标 " + saved.size + " 个，已恢复 " +
                            restored.size + " 个，实际在跑 " + running.size + " 个，满足=" +
                            satisfied +
                            (if (stillMissing.isEmpty()) "" else "，未回来=" + stillMissing.joinToString(","))
                    )
                    if (satisfied) {
                        allOk = true
                        break
                    }
                    runCatching { Thread.sleep(RESTORE_RETRY_GAP_MS) }
                }

                if (allOk) {
                    // ══ 恢复后收敛（2026-12-10 修）══
                    //
                    // 关键：saved 里**可能有多个读屏**（历史脏数据 / 用户曾经
                    // 同时开过两个）。而这里的 satisfied 判据是
                    //     saved.all { s -> running.any { it == s } }
                    // 要求每一个都恢复成功 —— 于是两个不同包族的读屏都会被开回来。
                    //
                    // 接着原来调 ReaderGate.enforce(ctx, saved.first(), ...)，
                    // 而 enforce 的规则是「保留 keep 及其**同包族**，关掉不同包族的」。
                    // 两个不同包族时它确实会关掉第二个 —— 但如果第二个是**加锁**的，
                    // enforce 会 bypassLock 关掉它，用户加锁的读屏就没了；
                    // 换个角度，若 enforce 因某种原因失败（绑定竞态、ColorOS 拦下），
                    // 两个读屏就永久并存，用户听到两路声音。
                    //
                    // 现在的做法：先明确算出「主读屏应该保留谁」，再让它去收敛。
                    // 规则与 ReaderGate.sweep 一致：加锁的 > 轮询上次的 > 第一个。
                    val keep = pickRestoreKeep(ctx, saved)
                    if (keep != null) {
                        ReaderGate.enforce(ctx, keep, "silence-restore")
                        Diag.log("silence", "恢复后收敛到 $keep（saved=${saved.size} 个）")
                    }
                    clearSaved(ctx)
                    Diag.log("silence", "恢复成功，已清理记录")
                } else {
                    // 恢复不完全：保留记录，下次进入前台变化时还会再试
                    Diag.log("silence", "恢复不完全，保留记录等待重试")
                }
            } catch (t: Throwable) {
                Diag.log("silence", "恢复异常：" + t.javaClass.simpleName)
            } finally {
                clearBusy()
            }
        }.start()
    }

    /** 立即恢复（开关关闭、手动触发时用）。 */
    fun restoreNow(ctx: Context) {
        if (savedReaders(ctx).isEmpty()) return
        doRestore(ctx, "manual")
    }

    /**
     * 进程启动时检查：上次是否处于静默状态但没能恢复？
     *
     * 场景：在静默应用里 App 被杀 → 开机/重启后要能补回读屏。
     *
     * @param currentPkg 当前前台包名（如果还在静默应用里就不恢复）
     */
    fun healOnStart(ctx: Context, currentPkg: String) {
        if (!enabled(ctx)) return
        if (savedReaders(ctx).isEmpty()) return

        // 如果当前还在静默应用里，保持静默
        if (isSilenceApp(ctx, currentPkg)) {
            Diag.log("silence", "启动检查：仍在静默应用 " + currentPkg + "，保持静默")
            return
        }

        Diag.log("silence", "启动检查：上次静默未恢复，现在补回")
        doRestore(ctx, "startup")
    }

    /** 诊断文本。 */
    fun describe(ctx: Context): String {
        if (!enabled(ctx)) return "静默应用：已关闭"
        val l = list(ctx)
        return buildString {
            append("静默应用：已开启，共 ")
            append(l.size)
            append(" 个\n")
            if (isSilenced(ctx)) {
                append("当前处于静默状态（读屏已关闭），离开后自动恢复\n")
                append("待恢复：")
                append(savedReaders(ctx).map {
                    runCatching { SvcRepo.labelOf(ctx, it) }.getOrDefault(it)
                }.joinToString("、"))
            }
        }
    }
}
