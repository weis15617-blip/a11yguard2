package com.merin.a11yguard2

import kotlin.math.abs

/**
 * 摇一摇检测 —— Square Seismic 原版算法移植。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么用 Square Seismic
 * ══════════════════════════════════════════════════════════════════
 *
 * Square（美国支付公司）2010 年开源，是 Android 上被引用最多的摇一摇实现。
 * 核心洞察写在源码注释里：
 *
 *   "If more than 75% of the samples taken in the past 0.5s are
 *    accelerating, the device is a) shaking, or b) free falling 1.84m"
 *
 * 即：**摇动的本质是「持续加速」**，而不是"某几个瞬间值大"。
 *
 * ══════════════════════════════════════════════════════════════════
 * 之前的错误
 * ══════════════════════════════════════════════════════════════════
 *
 * 我先用了「三轴和的变化率 > 350」，后来又改成「> 1200」——
 * 都是自己拍的值。实测表现是「手机放着不动也会触发」。
 *
 * 根因：用**变化率**做判据。变化率对噪声极其敏感：传感器每隔几毫秒
 * 就会有微小抖动，除上极小的 Δt 后放大成很大的值。
 *
 * Square 用的是**总加速度模长的平方**——这是绝对量，不除时间，
 * 噪声不会被放大。
 *
 * ══════════════════════════════════════════════════════════════════
 * 原版参数（源码 ShakeDetector.java）
 * ══════════════════════════════════════════════════════════════════
 *
 *   SENSITIVITY_LIGHT  = 11   11 m/s²
 *   SENSITIVITY_MEDIUM = 13   13 m/s²
 *   SENSITIVITY_HARD   = 15   15 m/s²
 *
 *   静止时 |a| ≈ g ≈ 9.8 m/s²
 *   所以 11 只比静止高一点（轻微加速），15 要明显用力
 *
 *   窗口：0.5s（MAX_WINDOW_SIZE = 500000000 ns）
 *   最小窗口：0.25s（MIN_WINDOW_SIZE = MAX >> 1）
 *   最少样本：4（MIN_QUEUE_SIZE，兼容采样率低的设备）
 *   判据：acceleratingCount >= sampleCount*3/4
 *        （源码写法：acceleratingCount >= (sampleCount>>1) + (sampleCount>>2)）
 *
 * ══════════════════════════════════════════════════════════════════
 * 授权
 * ══════════════════════════════════════════════════════════════════
 *
 * Square Seismic 为 Apache License 2.0。本文件是 Kotlin 重写，
 * 保留原始算法结构与参数。
 */
object ShakeLogic {

    // ══════════ 原版灵敏度常量 ══════════

    /** 轻微摇动（11 m/s²）。 */
    const val SENSITIVITY_LIGHT = 11

    /** 中等摇动（13 m/s²，原版默认）。 */
    const val SENSITIVITY_MEDIUM = 13

    /** 用力摇动（15 m/s²）。 */
    const val SENSITIVITY_HARD = 15

    /** 默认阈值 = 中等。 */
    const val DEFAULT_THRESHOLD = SENSITIVITY_MEDIUM

    // ══════════ 输入模式（参考 Apple CoreMotion）══════════

    /**
     * 传感器输入模式。
     *
     * ── 为什么要区分 ──
     *
     * `TYPE_ACCELEROMETER` 的读数**包含重力**：静止时 |a| ≈ 9.8 m/s²。
     * 所以阈值必须大于 9.8，否则静止就被判成加速。
     *
     * `TYPE_LINEAR_ACCELERATION` 由系统融合陀螺仪与磁力计，
     * **已经扣除重力**：静止时读数为 0。iOS 的 CoreMotion
     * 走的就是这条路（CMDeviceMotion.userAcceleration）。
     *
     * 用 LINEAR 之后，「摇动强度」才是真正的物理量，
     * 倾斜、放平、翻转都不会产生虚假读数。
     */
    enum class Mode {
        /** TYPE_ACCELEROMETER：含重力，静止 ≈ 9.8。 */
        RAW,
        /** TYPE_LINEAR_ACCELERATION：已去重力，静止 ≈ 0。 */
        LINEAR
    }

    /**
     * 当前输入模式。由 ShakeWatcher 在启动时根据可用传感器设置。
     *
     * 默认 RAW 是为了向后兼容：老设备若没有线性加速度传感器，
     * 行为与之前完全一致。
     */
    @Volatile
    var mode: Mode = Mode.RAW

    // ══════════ 窗口（参考 Google TapNet）══════════

    /**
     * 窗口上限 250ms（纳秒）。
     *
     * 原版 Seismic 用 500ms，但那是给「摇一摇换歌」设计的 ——
     * 用户会刻意大幅度摇，500ms 能确认"真的在摇"。
     *
     * 我们的场景更容易误触（走路、地铁、拿放手机），
     * 窗口越长，累积误判的机会越多。
     *
     * Google TapNet（CHI 2021）用 150ms。我们取 250ms 作为折中：
     * 比原版短一半，又兼容多数 50Hz 以上采样率的设备。
     */
    const val MAX_WINDOW_NS = 250_000_000L

    /** 窗口下限 125ms（纳秒）。 */
    const val MIN_WINDOW_NS = MAX_WINDOW_NS / 2

    // ══════════ 陀螺仪否决 ══════════

    /**
     * 角速度否决阈值（弧度/秒）。
     *
     * ── 为什么需要 ──
     *
     * "转手机看屏幕"和"摇手机"都会产生线性加速度，但本质不同：
     *
     *   动作         线性加速度      角速度
     *   轻摇          3-8 m/s²       2-5 rad/s
     *   猛摇          15-30 m/s²     5-10 rad/s
     *   转手机看屏幕  2-8 m/s²       3-8 rad/s   ← 危险区
     *   放进口袋      5-15 m/s²      2-6 rad/s
     *
     * 单看线性加速度分不开「转」和「摇」。但转动有一个特征：
     * **角速度大而线性加速度相对小**。
     *
     * 判据：角速度 > 此值 **且** 线性加速度不到阈值 2 倍 → 判定为转动。
     *
     * 取 3.5 rad/s（约 200°/s）：正常摇动的角速度通常也在这个区间，
     * 所以只在"加速度不够强"时才否决，避免误杀真实摇动。
     */
    const val ROTATION_VETO_RAD_S = 3.5f

    /** 角速度否决的加速度倍数门槛：加速度超过阈值这么多倍就不否决。 */
    const val ROTATION_VETO_ACCEL_FACTOR = 2.0f

    /** 是否启用陀螺仪否决（可在设置里关掉排查问题）。 */
    @Volatile
    var rotationVetoEnabled: Boolean = true

    /** 最少样本数：设备采样率低时也要能判定。 */
    const val MIN_QUEUE_SIZE = 4

    /** 触发后冷却，避免一次摇动里反复触发。 */
    const val COOLDOWN_MS = 1000L

    // ══════════ 兼容旧接口的常量（值已按新算法校正）══════════

    /** 兼容旧命名。 */
    const val DEFAULT_FORCE_THRESHOLD = DEFAULT_THRESHOLD.toFloat()

    /** 兼容旧命名。 */
    const val FORCE_THRESHOLD = DEFAULT_FORCE_THRESHOLD

    /** 兼容旧命名：默认摇动次数。 */
    const val SHAKE_COUNT = 3

    /** 兼容旧命名：连续计数上限（新算法用比例判据，此值仅作 UI 参考）。 */
    const val RATIO_WINDOW_MS = 500L

    /** 兼容旧命名：热采样占比要求。 */
    const val HOT_RATIO = 0.75f

    /** 兼容旧命名。 */
    const val TIME_THRESHOLD = 10L

    /** 兼容旧命名。 */
    const val SHAKE_TIMEOUT = 500L

    /** 兼容旧命名。 */
    const val SHAKE_DURATION = 1000L

    /** 兼容旧命名。 */
    const val DEFAULT_SENSITIVITY = 5

    // ══════════ 灵敏度档位 ══════════

    /**
     * 档位 1-10 映射到加速度阈值。
     *
     * 原版只有三档（11/13/15）。这里扩展成 10 档，但**覆盖同样的物理范围**：
     *   1  → 16.0 m/s²（最难，要用力甩）
     *   5  → 13.0 m/s²（默认，等同原版 MEDIUM）
     *   10 → 9.5  m/s²（最灵敏，略高于重力）
     *
     * 注意：低于 9.8 会把"静止"判成加速，所以下限取 9.5。
     */
    fun thresholdForSensitivity(level: Int): Int {
        val l = level.coerceIn(1, 10)
        // 26.0 -> 14.0，共 12 的跨度，9 个间隔（每档 1.33）
        //
        // ── 为什么从 16/9.5 改成 26/14 ──
        //
        // 实测（Redmi 25060RK16C，灵敏度=1 即最不灵敏）：
        //   speed=19 / 43 / 19 三秒内连续触发三次
        //   用户并没有刻意摇手机，只是正常拿在手上。
        //
        // 原因是 Seismic 原版为「摇一摇换歌」设计，用户会刻意用力摇；
        // 而我们的场景是「摇一摇启动读屏」，日常动作就够触发：
        //   · 从桌上拿起：15-25 m/s²
        //   · 走路攥在手里：12-20 m/s²
        //   · 口袋取出：20-30 m/s²
        //
        // 阈值 16 挡不住这些。提高到 26 之后，档位 1 几乎只有刻意摇才触发。
        //
        // ── 线性加速度模式单独一套范围 ──
        //
        // LINEAR 模式下去掉了重力，静止时读数为 0，所以阈值可以低得多：
        //   档位 1  = 22 m/s²（很难，要用力甩）
        //   档位 5  = 15 m/s²（默认）
        //   档位 10 = 6  m/s²（灵敏，轻摇即可）
        //
        // 这套值是按「纯线性加速度」的物理含义定的：
        //   走路晃动 2-5、拿起放下 5-12、刻意摇 15-30
        val v = when (mode) {
            Mode.LINEAR -> 22.0f - (l - 1) * (16.0f / 9f)
            Mode.RAW -> 26.0f - (l - 1) * (12.0f / 9f)
        }
        return Math.round(v)
    }

    /** 当前档位对应的阈值（诊断显示用）。 */
    fun thresholdLabel(level: Int): String {
        val t = thresholdForSensitivity(level)
        val m = if (mode == Mode.LINEAR) "线性" else "含重力"
        return "${t}m/s²（$m）"
    }

    /** 兼容旧命名。 */
    fun forceForSensitivity(level: Int): Float = thresholdForSensitivity(level).toFloat()

    // ══════════ 采样队列（原版 SampleQueue）══════════

    /**
     * 滑动窗口 + 运行平均值。
     *
     * 原版用链表 + 对象池避免 GC。Kotlin 里用 ArrayDeque 更简洁，
     * 语义等价：入队时剔除过期样本，同时维护加速样本计数。
     */
    class SampleQueue {

        /** 每个样本：(时间戳纳秒, 是否处于加速)。 */
        private val samples = ArrayDeque<Pair<Long, Boolean>>()
        private var acceleratingCount = 0

        val size: Int get() = samples.size
        val hotCount: Int get() = acceleratingCount

        fun add(timestampNs: Long, accelerating: Boolean) {
            // 剔除窗口外的旧样本（保留至少 MIN_QUEUE_SIZE 个，兼容低采样率）
            purge(timestampNs - MAX_WINDOW_NS)

            samples.addLast(timestampNs to accelerating)
            if (accelerating) acceleratingCount++
        }

        private fun purge(cutoff: Long) {
            while (samples.size >= MIN_QUEUE_SIZE) {
                val oldest = samples.firstOrNull() ?: break
                if (cutoff - oldest.first <= 0) break
                samples.removeFirst()
                if (oldest.second) acceleratingCount--
            }
        }

        fun clear() {
            samples.clear()
            acceleratingCount = 0
        }

        /**
         * 是否正在摇动（原版 isShaking）。
         *
         * 三个条件同时满足：
         *   1. 队列非空
         *   2. 跨度 >= 0.25s（窗口太短说明刚启动，数据不足）
         *   3. 加速样本占比 >= 3/4
         */
        fun isShaking(): Boolean {
            if (samples.isEmpty()) return false
            val newest = samples.last()
            val oldest = samples.first()
            if (newest.first - oldest.first < MIN_WINDOW_NS) return false
            // 原版写法：(sampleCount >> 1) + (sampleCount >> 2) = 0.75 * n
            val need = (samples.size shr 1) + (samples.size shr 2)
            return acceleratingCount >= need
        }

        /** 当前热样本占比（诊断用）。 */
        fun hotRatio(): Float =
            if (samples.isEmpty()) 0f
            else acceleratingCount.toFloat() / samples.size
    }

    // ══════════ 判定结果 ══════════

    enum class Verdict {
        /** 采样间隔太短被跳过。 */
        SKIPPED,
        /** 未达阈值。 */
        TOO_SLOW,
        /** 正在累计（比例未到）。 */
        COUNTING,
        /** 冷却中。 */
        COOLDOWN,
        /** 触发。 */
        OK
    }

    data class State(
        /** 已连续摇动次数（用于"摇 N 次触发"）。 */
        val shakeCount: Int = 0,
        /** 上次触发时刻（毫秒）。 */
        val lastShakeMs: Long = 0L,
        /** 本次采样算出的模长平方。 */
        val lastMagSq: Float = 0f,
        /** 峰值模长平方（诊断）。 */
        val peakMagSq: Float = 0f,
        /** 上一次样本的热占比（诊断）。 */
        val hotRatio: Float = 0f,
        /** 窗口内样本数（诊断）。 */
        val windowSize: Int = 0
    )

    data class Step(
        val state: State,
        val triggered: Boolean,
        val verdict: Verdict?,
        /** 本次模长（m/s²），诊断显示用。 */
        val speed: Float,
        /** 当前累计次数。 */
        val count: Int,
        /** 峰值模长平方。 */
        val peakMagSq: Float = 0f,
        /** 热样本占比。 */
        val hotRatio: Float = 0f,
        /** 本次是否被陀螺仪否决（诊断）。 */
        val rotationVetoed: Boolean = false,
        /** 角速度（rad/s，诊断）。 */
        val gyroMag: Float = 0f
    )

    // ══════════ 检测器 ══════════

    class Detector {
        private val queue = SampleQueue()
        private var lastShakeMs = 0L
        private var shakeCount = 0
        private var peakMagSq = 0f

        /**
         * 当前这段连续摇动是否已计入过。
         *
         * 之前用 queue.clear() 表示"这段算完了"，但清空后要重新累积
         * 0.25s 的窗口才能再判定 —— 持续甩动时反复清空又填满，
         * 计数永远卡在 2/5、3/5 上不去（实测 speed 到 24 也不涨）。
         *
         * 改成标记位：一段连续摇动只计一次，摇动停止后窗口自然滑空，
         * 标记复位，下一段立刻能计入。
         */
        private var countedThisBurst = false

        /** 本段开始计数的时刻（毫秒），用于"一段最长锁定时间"兜底。 */
        private var burstStartedMs = 0L

        /**
         * 一段最长锁定时间（毫秒）。
         *
         * 持续摇动时人手会短暂降到低谷（加速度下降），那能自然分段。
         * 但如果因为没有低谷（或采样恰好平滑），计数会卡死 ——
         * 这个值是兜底：超过它就强制允许下一段。
         *
         * 取 400ms：正常人手摇动一个来回约 300-500ms。
         */
        private val BURST_MAX_LOCK_MS = 400L

        /**
         * 低谷判定：窗口内热占比低于此值视为"一段摇动结束"。
         */
        private val BURST_LOW_RATIO = 0.5f

        /**
         * 处理一个加速度采样。
         *
         * @param timestampNs SensorEvent.timestamp（纳秒）
         * @param ax,ay,az    SensorEvent.values（含重力，m/s²）
         * @param threshold   加速度阈值（m/s²）
         * @param needCount   需要连续摇动几次才触发
         * @param nowMs       当前墙钟（毫秒），用于冷却判断
         */
        /** 上一次采样是否被陀螺仪否决（诊断用）。 */
        var lastRotationVetoed = false
            private set

        /**
         * 处理一个加速度采样。
         *
         * @param axialMag   三轴加速度模长（m/s²）
         *                   RAW 模式含重力（静止 ≈ 9.8）
         *                   LINEAR 模式去重力（静止 ≈ 0）
         * @param gyroMag    三轴角速度模长（rad/s），0 表示无陀螺仪
         */
        fun step(
            timestampNs: Long,
            ax: Float,
            ay: Float,
            az: Float,
            threshold: Int = DEFAULT_THRESHOLD,
            needCount: Int = SHAKE_COUNT,
            nowMs: Long = System.currentTimeMillis(),
            gyroMag: Float = 0f
        ): Step {
            // ── 判据 ──
            //
            // RAW 模式用模长平方（含重力），LINEAR 模式同理但值域不同。
            // 阈值已由 thresholdForSensitivity 按模式分档给出。
            val magSq = ax * ax + ay * ay + az * az
            val thSq = (threshold * threshold).toFloat()

            // ── 陀螺仪否决（参考 TapNet 的 gating 思路）──
            //
            // "转动手机看屏幕"和"摇手机"都产生线性加速度，
            // 但转动是**角速度大、线性加速度相对小**。
            //
            // 判据：角速度超过阈值，且加速度不到阈值的 2 倍 → 判定为转动，不计入。
            // 加速度很强时不否决，避免误杀真实猛摇。
            val rotationVetoed = rotationVetoEnabled &&
                gyroMag > ROTATION_VETO_RAD_S &&
                magSq < thSq * ROTATION_VETO_ACCEL_FACTOR * ROTATION_VETO_ACCEL_FACTOR
            lastRotationVetoed = rotationVetoed

            val accelerating = magSq > thSq && !rotationVetoed

            queue.add(timestampNs, accelerating)
            if (magSq > peakMagSq) peakMagSq = magSq

            val hotRatio = queue.hotRatio()
            val count = queue.hotCount

            var verdict: Verdict
            var triggered = false

            if (queue.isShaking()) {
                // 摇动成立
                //
                // ── 一段的边界怎么判断 ──
                //
                // 早期只看 isShaking() 的边沿，导致持续摇动时只算一次：
                // 实测恒定强度下 1.6 秒只累加 1，永远到不了 needCount。
                //
                // 现在的判据是「摇动强度出现低谷」：
                //   人手摇动是来回摆，摆到两端时加速度会短暂下降，
                //   热占比跌破 BURST_LOW_RATIO 就是一段结束。
                //
                // 再加 BURST_MAX_LOCK_MS 兜底：万一没有低谷，
                // 超过这个时间也强制允许下一段，防止计数卡死。
                val lowDip = hotRatio < BURST_LOW_RATIO
                val lockedTooLong = burstStartedMs > 0 &&
                    nowMs - burstStartedMs >= BURST_MAX_LOCK_MS

                if (countedThisBurst && (lowDip || lockedTooLong)) {
                    // 上一段结束，允许这一段重新计数
                    countedThisBurst = false
                }

                if (countedThisBurst) {
                    verdict = Verdict.COUNTING
                } else if (lastShakeMs > 0 && nowMs - lastShakeMs < COOLDOWN_MS) {
                    // lastShakeMs == 0 表示从未触发过，此时不应冷却。
                    //
                    // 原来直接写 nowMs - lastShakeMs < COOLDOWN_MS，
                    // 在 nowMs 小于 1000 时（服务刚启动/测试从 0 开始）
                    // 会导致前 1 秒内的摇动被静默吞掉。
                    verdict = Verdict.COOLDOWN
                } else {
                    countedThisBurst = true
                    burstStartedMs = nowMs
                    shakeCount++
                    if (shakeCount >= needCount.coerceAtLeast(1)) {
                        lastShakeMs = nowMs
                        shakeCount = 0
                        triggered = true
                        verdict = Verdict.OK
                        peakMagSq = 0f
                        queue.clear()
                        countedThisBurst = false
                        burstStartedMs = 0L
                    } else {
                        verdict = Verdict.COUNTING
                    }
                }
            } else {
                // 摇动停止：窗口滑空后允许下一段重新计入
                if (queue.size == 0 || !accelerating) {
                    countedThisBurst = false
                    burstStartedMs = 0L
                }
                verdict = if (accelerating) Verdict.COUNTING else Verdict.TOO_SLOW
            }

            val st = State(
                shakeCount = shakeCount,
                lastShakeMs = lastShakeMs,
                lastMagSq = magSq,
                peakMagSq = peakMagSq,
                hotRatio = hotRatio,
                windowSize = queue.size
            )
            return Step(
                state = st,
                triggered = triggered,
                verdict = verdict,
                speed = kotlin.math.sqrt(magSq),
                count = shakeCount,
                peakMagSq = peakMagSq,
                hotRatio = hotRatio,
                rotationVetoed = rotationVetoed,
                gyroMag = gyroMag
            )
        }

        fun reset() {
            queue.clear()
            lastShakeMs = 0L
            shakeCount = 0
            peakMagSq = 0f
            countedThisBurst = false
            burstStartedMs = 0L
        }
    }
}
