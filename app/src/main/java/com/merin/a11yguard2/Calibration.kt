package com.merin.a11yguard2

/**
 * 手势校准：采集用户真实数据，自动适配阈值。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要校准
 * ══════════════════════════════════════════════════════════════════
 *
 * 不同人的敲击/摇动强度差异极大：
 *
 *   动作       轻的人          重的人
 *   敲击背面   Z峰值 0.006     Z峰值 0.025
 *   摇一摇     3 m/s²         18 m/s²
 *
 * 全局参数只能取折中值 —— 对手轻的人太钝（敲不中），
 * 对手重的人太灵敏（误触）。
 *
 * Google TapNet 的做法是训练 32 个人的数据覆盖这种差异
 * （CHI 2021, arXiv:2102.09087），但它的数据集 5 年未公开，
 * 没法直接用。**校准是轻量等效方案**：每个用户提供 10 个样本。
 *
 * ══════════════════════════════════════════════════════════════════
 * 算法
 * ══════════════════════════════════════════════════════════════════
 *
 * 采集：记录每次手势的关键信号特征
 * 统计：取中位数 P50（抗异常值，比平均值稳）
 * 定阈值：P50 × 余量系数，再 clamp 到安全区间
 *
 * 只调 3~4 个数值，不动算法结构。即使数据偏差，
 * 最坏情况是灵敏度不准，功能不会失效。
 */
object Calibration {

    /** 需要采集的样本数。10 个是统计上的最低可靠值。 */
    const val NEED_SAMPLES = 10

    /** 余量系数：阈值取实测中位数的这个比例，留出让轻敲也能命中的空间。 */
    const val HEADROOM = 0.6f

    // ══════════ 敲击校准 ══════════

    /**
     * 单次敲击的采样特征。
     */
    data class TapSample(
        /** hpKey 峰值绝对值（信号强度）。 */
        val peak: Float,
        /** Z 轴变化 / XY 变化（垂直主导性，越大越像敲击）。 */
        val zRatio: Float,
        /** 敲击瞬间角速度（rad/s）。 */
        val gyro: Float
    )

    /**
     * 敲击校准采集器。
     *
     * 用法：
     *   val c = TapCollector()
     *   c.add(sample)          // 每次敲击后调用
     *   if (c.ready) { val r = c.compute() ; AppSettings.setTapCalibration(...) }
     */
    class TapCollector {
        private val samples = ArrayList<TapSample>()

        val count: Int get() = samples.size
        val ready: Boolean get() = samples.size >= NEED_SAMPLES

        fun add(s: TapSample) {
            if (samples.size >= NEED_SAMPLES * 2) samples.removeAt(0)
            samples.add(s)
        }

        fun clear() = samples.clear()

        /**
         * 计算校准结果。
         *
         * @return null 表示样本不足
         */
        fun compute(): AppSettings.TapCalibration? {
            if (samples.size < NEED_SAMPLES) return null

            val peaks = samples.map { it.peak }.sorted()
            val ratios = samples.map { it.zRatio }.sorted()
            val gyros = samples.map { it.gyro }.sorted()

            val peakP50 = percentile(peaks, 0.5f)
            val ratioP50 = percentile(ratios, 0.5f)
            val gyroP50 = percentile(gyros, 0.5f)

            // 阈值 = 实测中位数 × 余量
            //
            // 用 0.6 而不是 0.8：留 40% 余量，让"比校准时轻一点"的敲击也能中。
            // 太紧（0.9）会导致用户稍微用力小一点就不响应。
            val minPeak = (peakP50 * HEADROOM).coerceIn(0.0015f, 0.03f)

            // Z 主导性：实测中位数略放宽（0.7 倍），因为校准时可能敲得很标准
            val zDom = (ratioP50 * 0.7f).coerceIn(0.8f, 4.0f)

            // 角速度上限：校准时手是稳定的，实际使用会动，所以放大 2.5 倍
            val gyroMax = (gyroP50 * 2.5f).coerceIn(1.5f, 12f)

            return AppSettings.TapCalibration(
                minPeak = minPeak,
                zDominance = zDom,
                gyroMax = gyroMax,
                samples = samples.size,
                at = System.currentTimeMillis()
            )
        }
    }

    // ══════════ 摇一摇校准 ══════════

    /**
     * 单次摇动的采样特征。
     */
    data class ShakeSample(
        /** 摇动过程中的峰值线性加速度（m/s²）。 */
        val peakSpeed: Float
    )

    class ShakeCollector {
        private val samples = ArrayList<ShakeSample>()

        val count: Int get() = samples.size
        val ready: Boolean get() = samples.size >= NEED_SAMPLES

        fun add(s: ShakeSample) {
            if (samples.size >= NEED_SAMPLES * 2) samples.removeAt(0)
            samples.add(s)
        }

        fun clear() = samples.clear()

        fun compute(): AppSettings.ShakeCalibration? {
            if (samples.size < NEED_SAMPLES) return null

            val speeds = samples.map { it.peakSpeed }.sorted()
            val p50 = percentile(speeds, 0.5f)

            // 阈值 = 实测中位数 × 0.55 ——
            // 摇一摇比敲击更容易"用力不足"，余量给得更大。
            val th = (p50 * 0.55f).coerceIn(3f, 30f)

            return AppSettings.ShakeCalibration(
                threshold = Math.round(th),
                samples = samples.size,
                at = System.currentTimeMillis()
            )
        }
    }

    // ══════════ 统计工具 ══════════

    /**
     * 取百分位数（输入已排序）。
     *
     * @param p 0..1，0.5 表示中位数
     */
    private fun percentile(sorted: List<Float>, p: Float): Float {
        if (sorted.isEmpty()) return 0f
        if (sorted.size == 1) return sorted[0]
        val idx = (sorted.size - 1) * p
        val lo = idx.toInt()
        val hi = (lo + 1).coerceAtMost(sorted.size - 1)
        val frac = idx - lo
        return sorted[lo] * (1 - frac) + sorted[hi] * frac
    }
}
