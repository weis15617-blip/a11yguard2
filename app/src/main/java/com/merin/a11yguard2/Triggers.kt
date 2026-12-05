package com.merin.a11yguard2

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

/** 手势 / 按键 的统一执行层：震动反馈 + 目标服务切换 + 锁屏动作解释。 */
object Triggers {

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
            val res = ToggleRouter.toggle(ctx, target, true)
            AppSettings.bumpToggleStat(ctx, res)
            Diag.log(source, "ensure ${res.logLine()}")
            // 同上：ensure 是锁屏/解锁这类周期性动作，不该额外震。
            // 用户正在听书时被震一下反而打断。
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
            val res = ToggleRouter.toggle(ctx, target, false)
            AppSettings.bumpToggleStat(ctx, res)
            Diag.log(source, "off ${res.logLine()}")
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
            val res = ToggleRouter.toggle(ctx, comp, want)
            AppSettings.bumpToggleStat(ctx, res)
            Diag.log(source, "want=$want ${res.logLine()}")
            // 注意：这里**不震**。
            //
            // 手势层（BackTapWatcher / ShakeWatcher）已经在触发的瞬间震过了，
            // 这里再震一次会形成"咚咚"两声（间隔几十毫秒），听感晃晃悠悠。
            // 震动统一由手势层负责，执行层静默。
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

            val allReaders = SvcRepo.all(ctx)
                .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                .map { SvcRepo.normalize(it.comp) }
                .filter { it != normTarget && it !in companions }

            val targetLabel = SvcRepo.labelOf(ctx, target)
            Diag.log(source, "switchReader target=$normTarget 需关闭 ${allReaders.size} 个其他读屏")

            // ① 先开目标。开不起来就中止 —— 不能把用户唯一的读屏关掉。
            val openRes = ToggleRouter.toggle(ctx, target, true)
            AppSettings.bumpToggleStat(ctx, openRes)
            Diag.log(source, "switchReader open ${openRes.logLine()}")
            if (!openRes.ok) {
                Diag.log(source, "switchReader abort：目标未开启，保留现有读屏")
                return@Thread
            }

            // ② 再关其他读屏
            //
            // 重新读一次实时状态：open 成功后 SvcRepo 已被 ToggleRouter
            // invalidate，但为保险起见这里再显式刷一次，并按最新状态重算
            // 要关的列表 —— 避免「算的时候还没开、关的时候已经变了」。
            SvcRepo.invalidateAll()
            val readersNow = SvcRepo.all(ctx)
                .filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                .map { SvcRepo.normalize(it.comp) }
                .filter { it != normTarget && it !in companions }

            var closed = 0
            for (other in readersNow) {
                val r = ToggleRouter.toggle(ctx, other, false)
                AppSettings.bumpToggleStat(ctx, r)
                if (r.ok) closed++
                Diag.log(source, "switchReader close $other ${r.logLine()}")
            }
            if (readersNow.size != allReaders.size) {
                Diag.log(source, "switchReader 重算：初算 ${allReaders.size} 个，实际 ${readersNow.size} 个")
            }
            Diag.log(source, "switchReader done：$targetLabel 已开启，关闭 $closed 个")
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
        val list = AppSettings.rotateList(ctx).map { SvcRepo.normalize(it) }
        if (list.isEmpty()) {
            Diag.log(source, "rotate skip：轮询列表为空")
            return
        }
        Thread {
            // 强制读实时状态（缓存会导致轮询判定错乱）
            SvcRepo.invalidateAll()

            // 当前开着的是哪个
            val enabledSet = SvcRepo.all(ctx)
                .filter { it.enabled }
                .map { SvcRepo.normalize(it.comp) }
                .toSet()

            val current = list.firstOrNull { it in enabledSet }
                ?: AppSettings.rotateLast(ctx).takeIf { it.isNotEmpty() }?.let { SvcRepo.normalize(it) }

            val nextIdx = when {
                current == null -> 0
                else -> {
                    val i = list.indexOf(current)
                    if (i < 0) 0 else (i + 1) % list.size
                }
            }
            val next = list[nextIdx]
            val nextLabel = SvcRepo.labelOf(ctx, next)

            Diag.log(source, "rotate current=$current next=$next ($nextLabel) idx=$nextIdx/${list.size}")

            // 开下一个
            val openRes = ToggleRouter.toggle(ctx, next, true)
            AppSettings.bumpToggleStat(ctx, openRes)
            if (!openRes.ok) {
                // 开不起来就保留现状，别把用户唯一的读屏关了
                Diag.log(source, "rotate abort：$next 开启失败，保留现状")
                return@Thread
            }

            // 关列表里其他开着的
            for (other in list) {
                if (other == next) continue
                if (other !in enabledSet) continue
                val r = ToggleRouter.toggle(ctx, other, false)
                AppSettings.bumpToggleStat(ctx, r)
                Diag.log(source, "rotate close $other ok=${r.ok}")
            }

            // 也关掉列表外的读屏（保证同时只有一个读屏）
            // 但附加服务要保留 —— 它们必须和主读屏同时运行
            val companions = AppSettings.companionList(ctx)
                .map { SvcRepo.normalize(it) }.toSet()
            SvcRepo.invalidateAll()
            for (other in SvcRepo.all(ctx).filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }) {
                val norm = SvcRepo.normalize(other.comp)
                if (norm == next || norm in list || norm in companions) continue
                val r = ToggleRouter.toggle(ctx, norm, false)
                AppSettings.bumpToggleStat(ctx, r)
                Diag.log(source, "rotate close 列表外 $norm ok=${r.ok}")
            }

            AppSettings.setRotateLast(ctx, next)
            Diag.log(source, "rotate done -> $nextLabel")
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
