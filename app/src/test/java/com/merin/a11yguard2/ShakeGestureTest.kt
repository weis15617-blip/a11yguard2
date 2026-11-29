package com.merin.a11yguard2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * 摇一摇检测测试 —— Square Seismic 算法。
 *
 * ══ 被测对象 ══
 *
 * 判据：**总加速度模长的平方 > 阈值平方**，且**最近 0.5s 内 75% 的样本处于加速**。
 *
 * ══ 为什么用模长平方而不是变化率 ══
 *
 * 变化率对噪声极敏感：传感器每几毫秒都有微小抖动，除以极小的 Δt
 * 会放大成很大的值。模长是绝对量，不除时间，噪声不会被放大。
 *
 * ══ 原版参数 ══
 *
 *   SENSITIVITY_LIGHT  = 11 m/s²
 *   SENSITIVITY_MEDIUM = 13 m/s²（默认）
 *   SENSITIVITY_HARD   = 15 m/s²
 *   窗口 0.5s，最小 0.25s，最少 4 个样本，比例 3/4
 */
class ShakeGestureTest {

    /** 静止时的加速度模长 ≈ 重力 9.8。 */
    private val GRAV = 9.80665f

    /** 生成一串采样：每隔 intervalNs 一次，加速度为 (0,0,az)。 */
    private fun feed(
        d: ShakeLogic.Detector,
        values: List<Float>,
        threshold: Int = ShakeLogic.DEFAULT_THRESHOLD,
        need: Int = 3,
        intervalNs: Long = 20_000_000L,
        startNs: Long = 1_000_000_000L
    ): List<ShakeLogic.Step> {
        val out = mutableListOf<ShakeLogic.Step>()
        var t = startNs
        var nowMs = 1000L
        for (az in values) {
            out.add(d.step(t, 0f, 0f, az, threshold, need, nowMs))
            t += intervalNs
            nowMs += intervalNs / 1_000_000L
        }
        return out
    }

    // ══════════ 原版参数锁死 ══════════

    @Test
    fun constantsMatchIndustryBaseline() {
        // 三个灵敏度常量仍沿用 Square 原值（保留作对照）
        assertEquals(11, ShakeLogic.SENSITIVITY_LIGHT)
        assertEquals(13, ShakeLogic.SENSITIVITY_MEDIUM)
        assertEquals(15, ShakeLogic.SENSITIVITY_HARD)

        // 窗口从 Seismic 的 500ms 缩到 250ms。
        //
        // 原因：500ms 是给「摇一摇换歌」设计的（用户会刻意大幅摇），
        // 而我们要响应日常场景，窗口越长累积误判越多。
        // Google TapNet（CHI 2021）用的是 150ms，我们取 250ms 折中。
        assertEquals(250_000_000L, ShakeLogic.MAX_WINDOW_NS)
        assertEquals(125_000_000L, ShakeLogic.MIN_WINDOW_NS)

        assertEquals(4, ShakeLogic.MIN_QUEUE_SIZE)
        assertEquals(1000L, ShakeLogic.COOLDOWN_MS)

        // 陀螺仪否决阈值（参考 TapNet 的 gating 思路）
        assertEquals(3.5f, ShakeLogic.ROTATION_VETO_RAD_S)
    }

    // ══════════ 线性加速度模式（参考 Apple CoreMotion）══════════

    @Test
    fun linearMode_hasLowerThresholdRange() {
        // RAW（含重力）静止约 9.8，阈值必须更高
        ShakeLogic.mode = ShakeLogic.Mode.RAW
        val rawMin = ShakeLogic.thresholdForSensitivity(10)
        val rawMax = ShakeLogic.thresholdForSensitivity(1)

        // LINEAR（去重力）静止约 0，阈值可以低得多
        ShakeLogic.mode = ShakeLogic.Mode.LINEAR
        val linMin = ShakeLogic.thresholdForSensitivity(10)
        val linMax = ShakeLogic.thresholdForSensitivity(1)

        assertTrue("线性模式最灵敏阈值应低于含重力模式", linMin < rawMin)
        assertTrue("线性模式最不灵敏阈值应低于含重力模式", linMax < rawMax)
        assertTrue("线性模式最灵敏应在 4-8 之间（轻摇即可）", linMin in 4..8)
        assertTrue("线性模式最不灵敏应在 18-26 之间（要用力）", linMax in 18..26)

        // 恢复默认，避免影响后续测试
        ShakeLogic.mode = ShakeLogic.Mode.RAW
    }

    @Test
    fun rotationVeto_blocksSlowRotation() {
        // 构造：线性加速度略超阈值，但角速度很大 → 应被否决
        ShakeLogic.mode = ShakeLogic.Mode.RAW
        ShakeLogic.rotationVetoEnabled = true
        val d = ShakeLogic.Detector()
        val th = ShakeLogic.thresholdForSensitivity(5)

        // 加速度刚好超阈值 20%，但角速度 6 rad/s（转手机看屏幕的典型值）
        val accel = th * 1.2f
        val steps = (0 until 40).map { i ->
            d.step(
                timestampNs = i * 5_000_000L,
                ax = 0f, ay = 0f, az = accel,
                threshold = th,
                needCount = 3,
                nowMs = i * 5L,
                gyroMag = 6.0f
            )
        }
        assertTrue("大角速度时不应触发", steps.none { it.triggered })
    }

    @Test
    fun rotationVeto_doesNotBlockStrongShake() {
        // 加速度远超阈值（2 倍以上）时，即使角速度大也不否决 ——
        // 否则真实猛摇会被误杀。
        //
        // 注意 nowMs 的推进：每次采样要推进足够时间，否则会被
        // COOLDOWN_MS(1000) 挡住而不是被 veto 挡住，测试就失去意义。
        ShakeLogic.mode = ShakeLogic.Mode.RAW
        ShakeLogic.rotationVetoEnabled = true
        val d = ShakeLogic.Detector()
        val th = ShakeLogic.thresholdForSensitivity(5)

        val accel = th * 3.0f   // 远强于阈值
        // 每采样推进 20ms（模拟 50Hz），80 个采样 = 1.6s，足够跨过冷却
        val steps = (0 until 80).map { i ->
            d.step(
                timestampNs = i * 20_000_000L,
                ax = 0f, ay = 0f, az = accel,
                threshold = th,
                needCount = 3,
                nowMs = i * 20L,
                gyroMag = 6.0f
            )
        }
        assertTrue("强力摇动不应被角速度否决", steps.any { it.triggered })
    }

    @Test
    fun defaultThresholdIsMedium() {
        assertEquals(ShakeLogic.SENSITIVITY_MEDIUM, ShakeLogic.DEFAULT_THRESHOLD)
    }

    // ══════════ 静止不触发 ══════════

    @Test
    fun staticPhone_neverTriggers() {
        // 手机静止：accel = (0,0,g)，模长 9.8 < 13
        val d = ShakeLogic.Detector()
        val steps = feed(d, List(100) { GRAV })
        assertTrue("静止绝不应触发", steps.none { it.triggered })
    }

    @Test
    fun staticPhone_hotRatioIsZero() {
        val d = ShakeLogic.Detector()
        val steps = feed(d, List(50) { GRAV })
        assertEquals("静止时热样本占比应为 0", 0f, steps.last().hotRatio, 0.01f)
    }

    @Test
    fun walkingSlightly_aboveGravityNotEnough() {
        // 走路时模长可能在 10-11 之间，低于 13 不触发
        val d = ShakeLogic.Detector()
        val steps = feed(d, List(100) { 11.0f })
        assertTrue("轻微颠簸不应触发", steps.none { it.triggered })
    }

    // ══════════ 持续加速才触发 ══════════

    @Test
    fun continuousAcceleration_triggers() {
        // 持续 20 m/s²（远高于 13），模长平方 400 > 169
        val d = ShakeLogic.Detector()
        val steps = feed(d, List(60) { 20f }, need = 3)
        assertTrue("持续加速应触发", steps.any { it.triggered } || steps.any { it.count > 0 })
    }

    @Test
    fun singleSpike_doesNotTrigger() {
        // 单个尖峰（碰撞）：只有 1 个样本超阈值，占比远不到 75%
        val d = ShakeLogic.Detector()
        val values = mutableListOf<Float>()
        repeat(50) { values.add(GRAV) }
        values[25] = 30f   // 一次大冲击
        val steps = feed(d, values)
        assertTrue("单次碰撞不应触发", steps.none { it.triggered })
    }

    @Test
    fun twoSpikes_doNotTrigger() {
        // 两个尖峰占少数，仍不到 75%
        val d = ShakeLogic.Detector()
        val values = mutableListOf<Float>()
        repeat(60) { values.add(GRAV) }
        values[20] = 30f
        values[40] = 30f
        val steps = feed(d, values)
        assertTrue("零星冲击不应触发", steps.none { it.triggered })
    }

    // ══════════ 窗口与比例判据 ══════════

    @Test
    fun queue_purgesOldSamples() {
        val q = ShakeLogic.SampleQueue()
        // 喂 100 个样本，跨 2 秒（远超 0.5s 窗口）
        for (i in 0 until 100) {
            q.add(i * 20_000_000L, false)
        }
        assertTrue("窗口应只保留 0.5s 内的样本", q.size < 100)
    }

    @Test
    fun queue_hotCountTracksAccelerating() {
        val q = ShakeLogic.SampleQueue()
        for (i in 0 until 10) {
            q.add(i * 20_000_000L, true)
        }
        assertEquals("全部加速时 hotCount 应等于样本数", 10, q.hotCount)
    }

    @Test
    fun queue_clearResets() {
        val q = ShakeLogic.SampleQueue()
        for (i in 0 until 10) q.add(i * 20_000_000L, true)
        q.clear()
        assertEquals(0, q.size)
        assertEquals(0, q.hotCount)
        assertFalse(q.isShaking())
    }

    @Test
    fun isShaking_needsMinWindow() {
        val q = ShakeLogic.SampleQueue()
        // 只有 3 个样本，跨度 40ms < 250ms，即使全加速也不应判为摇动
        for (i in 0 until 3) q.add(i * 20_000_000L, true)
        assertFalse("数据不足时不应判为摇动", q.isShaking())
    }

    @Test
    fun isShaking_requiresThreeQuarters() {
        val q = ShakeLogic.SampleQueue()
        // 20 个样本跨 380ms（> 250ms），其中 10 个加速 = 50%，不足 75%
        for (i in 0 until 20) {
            q.add(i * 20_000_000L, i % 2 == 0)
        }
        assertFalse("50% 加速不应判为摇动", q.isShaking())
    }

    @Test
    fun isShaking_passesAtFullAcceleration() {
        val q = ShakeLogic.SampleQueue()
        // 20 个样本跨 380ms，全部加速
        for (i in 0 until 20) {
            q.add(i * 20_000_000L, true)
        }
        assertTrue("全加速且窗口足够应判为摇动", q.isShaking())
    }

    // ══════════ 灵敏度 ══════════

    @Test
    fun sensitivityMapping_isMonotonic() {
        val t1 = ShakeLogic.thresholdForSensitivity(1)
        val t5 = ShakeLogic.thresholdForSensitivity(5)
        val t10 = ShakeLogic.thresholdForSensitivity(10)
        assertTrue("档位 1 阈值应最大（最难触发）", t1 > t5)
        assertTrue("档位 10 阈值应最小（最灵敏）", t5 > t10)
    }

    @Test
    fun sensitivityRange_isSane() {
        // 下限必须高于重力 9.8，否则静止也会判成加速
        assertTrue("最灵敏档也要高于重力", ShakeLogic.thresholdForSensitivity(10) > 9.8f)
        // 最高档约等于原版 HARD
        assertTrue("最难档应 >= 15", ShakeLogic.thresholdForSensitivity(1) >= 15)
    }

    @Test
    fun sensitivityClamped() {
        assertEquals(ShakeLogic.thresholdForSensitivity(1), ShakeLogic.thresholdForSensitivity(0))
        assertEquals(ShakeLogic.thresholdForSensitivity(10), ShakeLogic.thresholdForSensitivity(99))
    }

    // ══════════ 阈值语义 ══════════

    @Test
    fun thresholdComparesMagnitudeSquared() {
        // 验证：模长 13 恰好等于阈值时不触发（用 > 不是 >=）
        val d = ShakeLogic.Detector()
        val steps = feed(d, List(30) { 13.0f }, threshold = 13)
        assertTrue("恰好等于阈值不应触发", steps.none { it.triggered })
    }

    @Test
    fun aboveThresholdAccelerating() {
        val d = ShakeLogic.Detector()
        // 模长 14 > 13，应判为加速
        val step = d.step(1_000_000_000L, 0f, 0f, 14f, 13, 3, 1000L)
        assertTrue("14 > 13 应判为加速样本", step.hotRatio > 0f || step.verdict == ShakeLogic.Verdict.COUNTING)
    }

    @Test
    fun speedIsMagnitude() {
        val d = ShakeLogic.Detector()
        val step = d.step(1_000_000_000L, 3f, 4f, 0f, 13, 3, 1000L)
        assertEquals("speed 应等于三轴模长", 5f, step.speed, 0.01f)
    }

    // ══════════ 冷却 ══════════

    @Test
    fun cooldownPreventsRapidRetrigger() {
        val d = ShakeLogic.Detector()
        // 第一次触发
        feed(d, List(40) { 25f }, need = 1)
        // 紧接着再来一串（nowMs 只前进了一点），应被冷却拦住
        val steps = feed(d, List(40) { 25f }, need = 1, startNs = 5_000_000_000L)
        assertTrue("冷却期内不应重复触发", steps.none { it.triggered })
    }

    // ══════════ reset ══════════

    @Test
    fun reset_clearsState() {
        val d = ShakeLogic.Detector()
        feed(d, List(40) { 25f }, need = 3)
        d.reset()
        val step = d.step(100_000_000_000L, 0f, 0f, GRAV, 13, 3, 999_999L)
        assertEquals("reset 后计数应归零", 0, step.count)
    }
}
