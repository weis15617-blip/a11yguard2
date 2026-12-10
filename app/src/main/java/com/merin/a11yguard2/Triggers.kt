package com.merin.a11yguard2

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

/** 手势 / 按键 的统一执行层：震动反馈 + 目标服务切换 + 锁屏动作解释。 */
object Triggers {

    /**
     * 开启读屏失败后，重试前等多久
     * （2026-12-09 稳定性体检抽出，**数值未动**）。
     *
     * 冷启动读屏进程要 1-2 秒；ToggleRouter 的 ok 依赖写完立即验证绑定，
     * 所以第一次「失败」经常是假失败——等 2 秒再试基本就过了。
     * 本文件里 `Thread.sleep` 只出现在这一处。
     */
    private const val OPEN_RETRY_DELAY_MS = 2_000L

    /**
     * 触觉反馈（默认按「音量键/通用」类别判断开关）。
     *
     * 三个提前返回：
     *   1. ms <= 0：调用方主动要求不震
     *   2. 全局总开关关闭
     *   3. 该功能的独立开关关闭
     */
    /**
     * 触觉反馈。**时长和幅度分别控制**。
     *
     * ── 为什么必须调幅度（踩过的坑）──
     *
     * 早期只传时长、幅度用 VibrationEffect.DEFAULT_AMPLITUDE，
     * 而 DEFAULT_AMPLITUDE 的语义是"用设备最大能力震这么久"。
     * 结果是把时长砍到 15ms 后，手感依然是一记**很硬的顿击** ——
     * 短促但没有变轻。用户的原话是"应该是那种轻如羽毛"。
     *
     * 真正的轻柔必须同时压低幅度：8/255 大约是"贴在手上能察觉"的量级。
     *
     * @param ms       震动时长（毫秒）
     * @param kind     功能类别（决定独立开关）
     * @param amplitude 幅度 0-255。0 = 不震，8 = 羽毛级，255 = 最强
     */
    fun vibrate(
        ctx: Context,
        ms: Int,
        kind: String = AppSettings.VIB_VOL,
        amplitude: Int = AppSettings.DEFAULT_AMPLITUDE
    ) {
        if (ms <= 0) return
        if (amplitude <= 0) return
        if (!AppSettings.vibOn(ctx, kind)) return
        runCatching {
            val v = ctx.getSystemService(Vibrator::class.java) ?: return
            if (!v.hasVibrator()) return

            if (Build.VERSION.SDK_INT >= 27) {
                // ── 优先用系统预定义效果 ──
                //
                // createPredefined 的效果在 HAL 层由厂商调优，直接驱动马达的
                // 瞬态响应，比应用层拼波形自然得多：
                //
                //   EFFECT_CLICK   干脆的"嗒"（默认，最接近"轻点一下"）
                //   EFFECT_TICK    更轻的"嘀"
                //   EFFECT_HEAVY_CLICK 重的"嗒"
                //
                // 之前试过 createOneShot（方波，听感"嗡"）和
                // createWaveform（带尾巴，仍有拖音），都不如这个干脆。
                val effect = when {
                    amplitude <= 12 -> VibrationEffect.EFFECT_TICK      // 极轻
                    amplitude <= 60 -> VibrationEffect.EFFECT_CLICK     // 轻/中
                    else -> VibrationEffect.EFFECT_HEAVY_CLICK          // 强
                }
                runCatching {
                    v.vibrate(VibrationEffect.createPredefined(effect))
                }.onFailure {
                    // 少数设备不支持预定义效果，退回单次短震
                    v.vibrate(
                        VibrationEffect.createOneShot(
                            ms.toLong().coerceAtLeast(10L),
                            amplitude.coerceIn(1, 255)
                        )
                    )
                }
            } else if (Build.VERSION.SDK_INT >= 26) {
                // API 26：没有 createPredefined，用短促单次震动
                v.vibrate(
                    VibrationEffect.createOneShot(
                        ms.toLong().coerceAtLeast(10L),
                        amplitude.coerceIn(1, 255)
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms.toLong())
            }
        }
    }

    /** 屏幕是否处于锁屏状态（含熄屏）。 */
    private fun isScreenLocked(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
    }.getOrDefault(false)

    /**
     * 把 source 映射到「锁屏开关」的类别，并返回是否允许锁屏执行。
     *
     * 映射规则：
     *   volup / voldown        → 音量键开关
     *   shake                  → 摇一摇开关
     *   backtap                → 背面敲击开关
     *   其它（lock/unlock 等） → 不拦截
     *
     * lock/unlock 动作必须放行：它们本身就是"锁屏时要做的事"，
     * 若被锁屏拦截就永远不生效了。
     */
    private fun allowWhenLocked(ctx: Context, source: String): Boolean {
        val kind = when {
            source.startsWith("vol") -> AppSettings.LOCK_VOL
            source == "shake" -> AppSettings.LOCK_SHAKE
            source == "backtap" -> AppSettings.LOCK_BACKTAP
            else -> return true
        }
        return AppSettings.allowWhenLocked(ctx, kind)
    }

    /**
     * **确保某个无障碍服务处于开启状态**：已开则立即返回，未开才去打开。
     *
     * 与 [toggleComp] 的区别：toggle 会"取反"，ensure 只会"补上"。
     * 锁屏/解锁这类周期性事件必须用 ensure —— 否则服务正常运行时
     * 每次亮屏熄屏都会把它关掉又打开，读屏反复中断。
     */
    fun ensureComp(ctx: Context, comp: String, source: String) {
        val target = SvcRepo.normalize(comp)
        if (target.isEmpty()) {
            Diag.log(source, "ensure skip: empty target")
            return
        }
        if (SvcRepo.isEnabled(ctx, target)) {
            // 已经在运行 —— 什么都不做（这是关键：不能关它）
            Diag.log(source, "ensure ok（已在运行，不做变更）: $target")
            return
        }
        Diag.log(source, "ensure 需要拉起: $target")
        Thread {
            // 2026-12-09：裸线程必须自己兜异常，否则一次意外就让进程消失
            try {
                val res = ToggleRouter.toggle(ctx, target, true)
                AppSettings.bumpToggleStat(ctx, res)
                Diag.log(source, "ensure ${res.logLine()}")
                // 同上：ensure 是锁屏/解锁这类周期性动作，不该额外震。
                // 用户正在听书时被震一下反而打断。
            } catch (t: Throwable) {
                Diag.log(source, "ensure 异常：" + t.javaClass.simpleName + " " + t.message)
            }
        }.start()
    }

    /**
     * **确保某个服务处于关闭状态**：已关则立即返回，开着才关。
     *
     * 与 [ensureComp] 对称，是「关闭X」的正确语义。
     *
     * 用切换语义（toggle）的问题是：界面把同一句话派发多次时，
     * 会执行两遍 → 关掉又打开，用户看到「关了立刻又开」。
     * ensure-disabled 执行多少次结果都是"关"。
     */
    fun ensureDisabled(ctx: Context, comp: String, source: String) {
        val target = SvcRepo.normalize(comp)
        if (target.isEmpty()) {
            Diag.log(source, "off skip: empty target")
            return
        }
        if (!SvcRepo.isEnabled(ctx, target)) {
            Diag.log(source, "off ok（已关闭，不做变更）: $target")
            return
        }
        Diag.log(source, "off 需要关闭: $target")
        Thread {
            try {
                val res = ToggleRouter.toggle(ctx, target, false)
                AppSettings.bumpToggleStat(ctx, res)
                Diag.log(source, "off ${res.logLine()}")
            } catch (t: Throwable) {
                Diag.log(source, "off 异常：" + t.javaClass.simpleName + " " + t.message)
            }
        }.start()
    }

    /** 按“取反当前状态”的方式切换一个无障碍服务；在线程里走 Router，失败也有日志。 */
    fun toggleComp(ctx: Context, comp: String, source: String) {
        if (comp.isEmpty()) {
            Diag.log(source, "skip: target empty")
            return
        }
        val want = !SvcRepo.isEnabled(ctx, comp)
        Thread {
            try {
                val res = ToggleRouter.toggle(ctx, comp, want)
                AppSettings.bumpToggleStat(ctx, res)
                Diag.log(source, "want=$want ${res.logLine()}")
                // 注意：这里**不震**。
                //
                // 手势层（BackTapWatcher / ShakeWatcher）已经在触发的瞬间震过了，
                // 这里再震一次会形成"咚咚"两声（间隔几十毫秒），听感晃晃悠悠。
                // 震动统一由手势层负责，执行层静默。
            } catch (t: Throwable) {
                Diag.log(source, "toggle 异常：" + t.javaClass.simpleName + " " + t.message)
            }
        }.start()
    }

    /**
     * 读屏软件互切：开这个、关那个。
     *
     * 为什么只有读屏互切：
     *   盲人用户同时只需要一个读屏在工作。两个一起开会互相抢焦点、
     *   重复播报，完全没法用。所以点「天坦」= 关解说、开天坦。
     *
     *   其他辅助功能（剪贴板、自动化工具）没有这个约束，可以并存，
     *   所以走普通开关逻辑，不能互切。
     *
     * 用户原话：
     *   「这种开这个关那个互换服务，只是在这个盲人使用的无障碍读屏软件中
     *     有这个效果，其他的辅助功能就不需要这个效果了，那样就是多此一举。」
     */
    fun switchReader(ctx: Context, target: String, source: String) {
        if (target.isEmpty()) return
        Thread {
          // 裸线程必须自己兜异常（2026-12-09 稳定性体检）：
          // 这里一旦抛出去，默认处理器直接杀进程 → 用户失声，
          // 且 Diag 一行都不会留。
          try {
            val normTarget = SvcRepo.normalize(target)
            // 附加服务不参与互斥 —— 它们必须和主读屏同时运行
            // 用户原话：「天坦和心智无障碍手机助手，它们的辅助服务和主服务
            //           都是可以同步运行的」
            val companions = AppSettings.companionList(ctx)
                .map { SvcRepo.normalize(it) }.toSet()

            // ══ 必须先清缓存 ══
            //
            // 实测 bug：4 秒内连续切换两次时，第二次读到的是上一次的旧快照，
            // 算出「需关闭 0 个」，导致两个同名读屏（如解说的主服务+辅助服务）
            // 同时留在开启状态。用户反馈：「现在是开启了两个解说服务，
            // 这个是不正常的」。
            SvcRepo.invalidateAll()

            // 这里原本用 SvcRepo.all(ctx) 算「需关闭几个」，
            // 但结果**只用于下面那一行日志**（真正关闭由 ReaderGate.enforce 负责）。
            // all() 一次要 90+ 次 IPC + 44 次图标解码，为了打一条日志不值得
            // （2026-12-09 稳定性体检）。enabledComps 只要 1 次 Secure 读取，
            // 算出来的「其他读屏个数」与 all() 口径一致。
            val otherReaders = SvcRepo.enabledComps(ctx)
                .filter { AssistantBridge.isScreenReaderComp(it) }
                .filter { it != normTarget && it !in companions }

            val targetLabel = SvcRepo.labelOf(ctx, target)
            Diag.log(source, "switchReader target=$normTarget 需关闭 ${otherReaders.size} 个其他读屏")

            // ① 先开目标。开不起来就中止 —— 不能把用户唯一的读屏关掉。
            val openRes = ToggleRouter.toggle(ctx, target, true)
            AppSettings.bumpToggleStat(ctx, openRes)
            Diag.log(source, "switchReader open ${openRes.logLine()}")
            if (!openRes.ok) {
                Diag.log(source, "switchReader abort：目标未开启，保留现有读屏")
                return@Thread
            }

            // ══════════════════════════════════════════════════════════
            // ② 先确认目标真的绑上了，再关其他读屏（2026-12-09）
            // ══════════════════════════════════════════════════════════
            //
            // 原实现是「toggle 返回 ok 就直接 enforce」。
            // 但 toggle 的 ok 只代表 settings 写进去了、or 服务被系统接受，
            // **不代表无障碍服务真的绑定成功**。目标被系统标记 Crashed、
            // 被省电策略拦下、组件损坏时，结果就是：
            //   settings 里只剩它，但它没连上 → 用户手上一个读屏都没有。
            //
            // 这与 Triggers.rotateReader 里已有的处理保持一致
            // （那里注释写明「绑上了才关别的」）。快捷键/长按菜单走的是本函数，
            // 是使用频率最高的一条路径，不能比轮询更脆。
            val bound = runCatching { ReaderSwitchGuard.waitBound(ctx, target, 5_000L) }
                .getOrDefault(false)
            if (!bound) {
                Diag.log(source, "switchReader 警告：$normTarget 未绑定，不关其他读屏")
                // 不调 enforce：用户原来的读屏自始至终没被碰过，
                // 最多只是「按了没反应」，不会「按了之后彻底没声音」。
                //
                // ══ 但必须把 target 自己关掉（2026-12-10 修）══
                //
                // 走到这里说明 target 的 toggle 返回了 ok（settings 已写入），
                // 只是没绑上。原实现直接 return，settings 里就留着它 ——
                // ColorOS 延迟绑定很常见，一旦它稍后被绑上，
                // 用户原来的读屏 + 这个 target 同时在跑，两路声音。
                runCatching { ToggleRouter.toggle(ctx, normTarget, false, bypassLock = true) }
                    .onSuccess { Diag.log(source, "switchReader 已关掉未绑定的 target=$normTarget") }
                ReaderSwitchGuard.announce(ctx, targetLabel + " 没有启动成功，已保留原来的读屏")
                return@Thread
            }

            // ③ 统一走 ReaderGate 关闭其他读屏（2026-12-09）
            //
            // 原来的循环走 ToggleRouter.toggle → LockLogic.denyClose，
            // 加锁读屏拒绝被关 → 快捷键切换后两个读屏并存。
            // 加锁语义是「防系统杀」，不能凌驾于「用户切换」。
            // ReaderGate 同时会关掉旧读屏的伴生服务（旧包族全清）。
            ReaderGate.enforce(ctx, normTarget, source)
            Diag.log(source, "switchReader done：$targetLabel 已开启（互斥由 ReaderGate 保证）")
          } catch (t: Throwable) {
            Diag.log(source, "switchReader 异常：" + t.javaClass.simpleName + " " + t.message)
          }
        }.start()
    }

    /**
     * 读屏轮询：切到列表里的下一个。
     *
     * 用户原话：
     *   「轮询不就是肯定是一个一个服务的切换吗？切换到下一个服务，
     *     切换到下一个服务，就这样的。」
     *
     * 逻辑：
     *   ① 找出列表里当前正开着的那个（作为"当前项"）
     *   ② 取它的下一个（到末尾回卷）
     *   ③ 关当前、开下一个（互斥）
     *
     * 如果一个都没开，就开列表第一个。
     */
    fun rotateReader(ctx: Context, source: String) {
        // ══ 轮询时排除占位空壳（2026-12-09）══
        //
        // 用户要求：「占位本身是空的，不可能加入轮询机制，
        //            让它脱离轮询，但不能把真 TalkBack 脱离」
        //
        // AppSettings.rotateList 读取时已经过滤，这里**再过滤一次**：
        //   · 防御性：万一有其他调用方传入了未过滤的列表
        //   · 轮询是用户高频操作，出错的代价比多一次 filter 高得多
        //
        // 真 TalkBack（com.google.android.marvin.talkback/...）不受影响：
        // 它的包名不是我们的，isPlaceholderComp 返回 false。
        val list = AppSettings.rotateList(ctx)
            .map { SvcRepo.normalize(it) }
            .filter { !AppSettings.isPlaceholderComp(ctx, it) }

        if (list.isEmpty()) {
            Diag.log(source, "rotate skip：轮询列表为空（或只剩占位）")
            // 用户按了手势却什么都没发生，必须告知
            ReaderSwitchGuard.announce(ctx, "轮询列表为空，请先在设置里勾选读屏")
            return
        }
        Thread {
            // 2026-12-09：裸线程自己兜异常。这个线程里要读系统设置、切读屏、
            // 播报，任何一步抛异常都会让整个进程消失，用户只看到「按了没反应」。
            try {
            // 强制读实时状态（缓存会导致轮询判定错乱）
            SvcRepo.invalidateAll()

            // 当前开着的是哪个
            //
            // 2026-12-09 稳定性体检：原来走 SvcRepo.all()（78 次 IPC + 44 次
            // 图标解码），只为了拿一个「已启用组件集合」——这个集合
            // SvcRepo.enabledComps() 一次 Settings.Secure 读取就能给，
            // 而且直接就是 normalize 过的，连 map 都省了。
            val enabledSet = SvcRepo.enabledComps(ctx)

            val current = list.firstOrNull { it in enabledSet }
                ?: AppSettings.rotateLast(ctx).takeIf { it.isNotEmpty() }?.let { SvcRepo.normalize(it) }

            // ══ 健康预检（2026-12-09 新增）══
            //
            // 轮询到「已启用但未绑定」的读屏时，切过去会没声音，
            // 用户会以为手机坏了。所以先检查，跳过坏的并播报原因。
            val (healthy, skipped) = ReaderHealth.nextHealthy(ctx, list, current)
            val next = healthy ?: list[0]
            val nextLabel = runCatching { SvcRepo.labelOf(ctx, next) }.getOrDefault(next)

            Diag.log(
                source,
                "rotate current=" + current + " next=" + next + " (" + nextLabel + ") 跳过" +
                    skipped.size + "个"
            )

            // 被跳过的读屏要告诉用户，否则用户会疑惑为什么跳过了某个
            if (skipped.isNotEmpty()) {
                val names = skipped.joinToString("、") { pair ->
                    val l = runCatching { SvcRepo.labelOf(ctx, pair.first) }
                        .getOrDefault(pair.first)
                    l + "（" + pair.second.label + "）"
                }
                Diag.log(source, "跳过：" + names)
                ReaderSwitchGuard.announce(ctx, "跳过 " + names)
            }

            // ══ 开启目标读屏（带重试）══
            //
            // 用户反馈：「所有读屏都关着时点轮询没反应」
            //
            // 原因：ToggleRouter 的 ok 依赖写入后立即验证绑定，
            // 而冷启动读屏进程要 1-2 秒，验证容易失败 → 静默 return。
            //
            // 现在：失败后等 2 秒重试一次。冷启动场景重试通常就成功了。
            var openRes = ToggleRouter.toggle(ctx, next, true)
            AppSettings.bumpToggleStat(ctx, openRes)

            if (!openRes.ok) {
                Diag.log(
                    source,
                    "rotate 第 1 次开启失败（" + openRes.logLine() + "），2 秒后重试"
                )
                runCatching { Thread.sleep(OPEN_RETRY_DELAY_MS) }
                SvcRepo.invalidateAll()

                // 重试前先确认：是不是其实已经开了？
                // （ToggleRouter 返回 false 但实际写入成功了，这种假失败很常见）
                val alreadyOn = runCatching {
                    SvcRepo.isEnabled(ctx, next)
                }.getOrDefault(false)

                if (alreadyOn) {
                    Diag.log(source, "rotate 复查发现其实已开启，继续")
                    openRes = openRes.copy(verify = true)
                } else {
                    openRes = ToggleRouter.toggle(ctx, next, true)
                    AppSettings.bumpToggleStat(ctx, openRes)
                    Diag.log(source, "rotate 第 2 次开启：" + openRes.logLine())
                }
            }

            if (!openRes.ok) {
                // 真开不起来：明确告知用户，不能静默
                Diag.log(source, "rotate abort：$next 两次开启失败，保留现状")
                ReaderSwitchGuard.announce(
                    ctx, nextLabel + " 开启失败，请检查无障碍设置"
                )
                return@Thread
            }

            // 开启成功后，给系统一点时间真正绑定，再往下走
            //
            // 为什么需要：紧接着要「关其他读屏」，如果目标还没绑上就关别的，
            // 中间会有短暂的空窗（所有读屏都关着），用户完全失声。
            //
            // ══ 只等一次，把两次等待合并（2026-12-09 稳定性体检）══
            //
            // 原来这里是「先 waitBound 2.5 秒，enforce，再 waitBound 3 秒」，
            // 两段串行，最坏 5.5 秒。而第二次 waitBound 判的绑定状态和第一次
            // 完全一样——中间只隔了一次 enforce（关掉别的读屏），
            // 关别人的动作本身不会让 next 变「已绑定」。
            //
            // 所以合成一次 5 秒等待：等到了就立刻往下走（通常 1-2 秒），
            // 等不到也把 5 秒用完再判定，总时长上限不变，但成功路径快了一半。
            val bound = ReaderSwitchGuard.waitBound(ctx, next, 5_000L)

            // ══ 绑上了才关别的（2026-12-09 稳定性体检）══
            //
            // 原逻辑无论 next 有没有绑上都先 enforce（关掉其它读屏），
            // 之后发现没绑上再回滚把旧读屏开回来。
            // 于是失败路径变成「关掉 → 等 3 秒 → 再开回来」，
            // 中间那段所有读屏都关着，用户完全失声，而且做了两倍的无用功。
            //
            // 现在没绑上就一个都不关，直接走下面的回滚分支：
            // 旧读屏自始至终没被碰过，用户最多只是「按了没反应」，
            // 不会出现「按了之后彻底没声音」。
            if (bound) {
                runCatching { ReaderGate.enforce(ctx, next, source) }
                AppSettings.setRotateLast(ctx, next)
                Diag.log(source, "rotate done -> " + nextLabel + " 已绑定")
                ReaderSwitchGuard.announce(ctx, "已切到 " + nextLabel)
            } else {
                // 目标没绑上：最危险情况，用户会完全失声
                Diag.log(source, "rotate 警告：" + next + " 未绑定")

                // ══ 回滚前先清掉 next（2026-12-10 修）══
                //
                // next 的 toggle 返回了 ok（settings 写进去了），只是没绑上。
                // 原实现直接 toggle(current, true) 就 return，
                // **没有把 next 关掉** —— 于是 settings 里同时有 current 和 next。
                // 一旦 next 稍后被系统绑上（ColorOS 延迟绑定很常见），
                // 两个读屏同时朗读，用户听到两路声音。
                runCatching { ToggleRouter.toggle(ctx, next, false, bypassLock = true) }
                    .onSuccess { Diag.log(source, "rotate 回滚：已关掉未绑定的 next=$next") }

                if (current != null && current != next) {
                    val rb = ToggleRouter.toggle(ctx, current, true)
                    Diag.log(source, "rotate 回滚 " + current + " ok=" + rb.ok)
                    if (rb.ok) {
                        ReaderSwitchGuard.waitBound(ctx, current, 2000L)
                        val curLabel = runCatching { SvcRepo.labelOf(ctx, current) }
                            .getOrDefault(current)
                        // 回滚后再收敛一次，确保没留下第二个
                        runCatching { ReaderGate.enforce(ctx, current, source + ":rollback") }
                        ReaderSwitchGuard.announce(
                            ctx, nextLabel + " 启动失败，已回到 " + curLabel
                        )
                        return@Thread
                    }
                }
                ReaderSwitchGuard.announce(
                    ctx, nextLabel + " 启动失败，请检查无障碍设置"
                )
            }
            } catch (t: Throwable) {
                Diag.log(
                    source,
                    "rotate 异常：" + t.javaClass.simpleName + " " + t.message
                )
            }
        }.start()
    }



    /**
     * lock_action / unlock_action / volup_target / voldown_target 的统一执行入口。
     *
     * 取值形态（历史遗留，两种必须都认）：
     * - "none"                什么也不做
     * - "master"              切换主开关（GuardA11yService）
     * - "toggle:<component>"  切换指定服务（锁屏/解锁动作走这个）
     * - "<component>"         裸组件名（音量键目标、背面敲击目标走这个）
     *
     * 这个兜底是必须的：音量键和背面敲击的设置页用 pickTarget() 直接写入
     * `it.comp`（见 MainActivity 的 pickTarget），不带 toggle: 前缀；而
     * lock/unlock 用 pickAction() 写入带前缀的值。早期 runAction 只认三种
     * 带语义的值，裸组件名会三条分支全不匹配、静默什么都不做 —— 表现为
     * 「音量键能检测到双击（diag 里有 double DOWN 记录），但目标服务没有任何
     * 反应」。所以这里把裸组件名当成 toggle:<component> 同样处理。
     */
    fun runAction(ctx: Context, action: String, source: String) {


        val a = action.trim()

        // ── 锁屏拦截 ──
        // source 是各手势传入的来源标识（volup/voldown/shake/backtap/...），
        // 据此判断该手势是否允许在锁屏时执行。
        if (isScreenLocked(ctx) && !allowWhenLocked(ctx, source)) {
            Diag.log(source, "锁屏中且该手势未允许锁屏执行 → 跳过")
            return
        }

        when {
            // 确保关闭：已关则不动，开着才关。幂等。
            a.startsWith(AppSettings.ACT_OFF_PREFIX) -> {
                val target = a.removePrefix(AppSettings.ACT_OFF_PREFIX).trim()
                if (target.contains('/')) {
                    ensureDisabled(ctx, target, source)
                } else {
                    Diag.log(source, "unknown off target: $target")
                }
            }


            a.isEmpty() || a == AppSettings.ACT_NONE -> Unit



            a == AppSettings.ACT_ROTATE -> rotateReader(ctx, source)
            a == AppSettings.ACT_MASTER -> {
                if (!SvcRepo.isEnabled(ctx, GuardA11yService.COMP)) {
                    toggleComp(ctx, GuardA11yService.COMP, source)
                }
            }

            // 「确保开启」：已开则不动，未开才拉起来。绝不关闭。
            a == AppSettings.ACT_ENSURE_MASTER ->
                ensureComp(ctx, GuardA11yService.COMP, source)

            a.startsWith(AppSettings.ACT_ENSURE_PREFIX) -> {
                val target = a.removePrefix(AppSettings.ACT_ENSURE_PREFIX)
                if (target == "master") {
                    ensureComp(ctx, GuardA11yService.COMP, source)
                } else if (target.contains('/')) {
                    ensureComp(ctx, target, source)
                } else {
                    Diag.log(source, "unknown ensure target: $target")
                }
            }

            a.startsWith(AppSettings.ACT_PREFIX) ->
                toggleComp(ctx, a.removePrefix(AppSettings.ACT_PREFIX), source)

            // 裸组件名（形如 pkg/pkg.Service）：按 toggle:<component> 处理
            a.contains('/') -> toggleComp(ctx, a, source)

            else -> Diag.log(source, "unknown action: $a")
        }
    }

    /** 屏幕关闭：执行「锁屏动作」配置。 */
    fun onScreenOff(ctx: Context) {
        runCatching {
            val a = AppSettings.lockAction(ctx)
            if (a.isNotEmpty()) runAction(ctx, a, "screen-off")
        }
    }

    /** 屏幕亮起：执行「解锁动作」配置。 */
    fun onScreenOn(ctx: Context) {
        runCatching {
            val a = AppSettings.unlockAction(ctx)
            if (a.isNotEmpty()) runAction(ctx, a, "screen-on")
        }
    }

}
