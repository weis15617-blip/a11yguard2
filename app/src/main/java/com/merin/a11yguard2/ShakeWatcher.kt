package com.merin.a11yguard2

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock

/**
 * 摇一摇监听。挂在无障碍服务（TapAgentService）上，不需要任何权限。
 *
 * 用**原始加速度计**（含重力）：经典算法靠三轴之和的**差分**判断变化率，
 * 重力是常量，在差分中自然抵消，不需要单独的线性加速度传感器。
 *
 * 采样率 SENSOR_DELAY_GAME（约 50Hz）：与经典实现一致。
 * UI 档（约 15Hz）会让 Δt 变成 66ms，变化率被平滑掉，灵敏度显著下降。
 */
class ShakeWatcher(private val ctx: Context, private val onTrigger: () -> Unit) : SensorEventListener {

    companion object {
        /** 设置页实时测试回调。 */
        @Volatile
        var testListener: ((Sample) -> Unit)? = null
    }

    /** 给设置页显示的采样快照。 */
    data class Sample(
        /** 本次算出的变化率 */
        val speed: Float,
        /** 阈值 */
        val threshold: Int,
        /** 当前累计次数 */
        val count: Int,
        /** 需要的次数 */
        val need: Int,
        /** 本次判定结果 */
        val verdict: ShakeLogic.Verdict?,
        /** 本轮峰值变化率 */
        val peakSpeed: Float,
        /** 是否触发 */
        val triggered: Boolean
    )

    private val sm: SensorManager? = ctx.getSystemService(SensorManager::class.java)
    private var sensor: Sensor? = null
    private var registered = false

    // ── 陀螺仪（用于否决"转动手机"）──
    private var gyroRegistered = false
    private var gyroSensor: android.hardware.Sensor? = null
    /** 最近一次角速度模长（rad/s）。0 表示无陀螺仪或未收到数据。 */
    @Volatile
    private var lastGyroMag = 0f
    /** 最近一次角速度的时间戳（纳秒），用于丢弃过期数据。 */
    @Volatile
    private var lastGyroAt = 0L

    // ── 日志降频状态 ──
    //
    // 实测问题：每采样打一行"计数 X/3 speed=N"，10Hz 就是每秒 10 行，
    // 300 行的环形缓冲 30 秒就满，用户反馈时看到的全是噪音。
    /** 上次记录过的计数，只有变化时才打日志。 */
    private var lastLoggedCount = -1
    /** 冷却是否已经记录过（避免冷却期间刷屏）。 */
    private var coolingLogged = false
    /** 最近一次记录摘要的时刻。 */
    private var lastSummaryAt = 0L
    /** 摘要周期内观察到的最大速度。 */
    private var peakSpeedInWindow = 0.0
    /** 摘要周期内触发次数。 */
    private var triggersInWindow = 0

    private var vibMs = 35

    /** 计次过程中的弱震动时长；0 = 不震。 */
    private var tickVibMs = 0

    /** 上次计数震动的时刻，用于限流。 */
    private var lastTickAt = 0L

    /** 上次计数震动时的 count（只在 count 变化时才震）。 */
    private var lastTickCount = -1

    /** Square Seismic 检测器（内部维护滑动窗口）。 */
    private var detector = ShakeLogic.Detector()

    /** 当前生效的变化率阈值（由灵敏度档位算出）。 */
    private var forceThreshold = ShakeLogic.DEFAULT_THRESHOLD

    /** 当前生效的摇动次数。 */
    private var needCount = ShakeLogic.SHAKE_COUNT

    fun reload() {
        vibMs = AppSettings.sensorVibMs(ctx)
        // 过程弱震动：开关关闭或总闸关闭时为 0（不震）
        tickVibMs = if (AppSettings.shakeTickVibOn(ctx)) AppSettings.shakeTickVibMs(ctx) else 0
        val level = AppSettings.shakeSensitivity(ctx)
        forceThreshold = ShakeLogic.thresholdForSensitivity(level)
        needCount = AppSettings.shakeCount(ctx)
        resetCounts()
        Diag.log("shake", "reload 灵敏度=$level 阈值=${forceThreshold}m/s² 次数=$needCount")
    }

    fun start() {
        Diag.log("shake", "start() called registered=$registered")
        if (registered) return
        reload()
        if (!AppSettings.shakeOn(ctx)) {
            Diag.log("shake", "skip start: shake_on=false")
            return
        }
        val target = AppSettings.shakeTarget(ctx)
        if (target.isEmpty() || target == AppSettings.ACT_NONE) {
            Diag.log("shake", "skip start: target empty")
            return
        }
        // ── 优先用线性加速度（参考 Apple CoreMotion）──
        //
        // TYPE_ACCELEROMETER      含重力，静止 ≈ 9.8 m/s²
        // TYPE_LINEAR_ACCELERATION 系统已融合陀螺仪去重力，静止 ≈ 0
        //
        // iOS 的 CMDeviceMotion.userAcceleration 走的就是后者。
        // 用它之后，"倾斜手机""放平"都不会产生虚假加速度。
        val linear = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val raw = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val s = linear ?: raw ?: run {
            Diag.log("shake", "skip start: no accelerometer")
            return
        }
        ShakeLogic.mode = if (linear != null) ShakeLogic.Mode.LINEAR else ShakeLogic.Mode.RAW
        sensor = s
        registered = runCatching {
            sm?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) ?: false
        }.getOrDefault(false)

        // ── 注册陀螺仪（用于否决"转动手机"）──
        val g = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        gyroSensor = g
        gyroRegistered = if (g != null) {
            runCatching {
                sm?.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME) ?: false
            }.getOrDefault(false)
        } else false
        lastGyroMag = 0f
        lastGyroAt = 0L

        Diag.log(
            "shake",
            "start registered=$registered sensor=${s.name}" +
                " mode=${ShakeLogic.mode}" +
                " gyro=${if (gyroRegistered) "有" else "无"}" +
                " 阈值=${forceThreshold}m/s² rate=GAME"
        )
    }

    fun stop() {
        // 无论标志如何都尝试注销，避免服务重连时累积多个监听器
        runCatching { sm?.unregisterListener(this) }
        registered = false
        gyroRegistered = false
        lastGyroMag = 0f
        lastGyroAt = 0L
        resetCounts()
        Diag.log("shake", "stop")
    }

    fun resetCounts() {
        detector.reset()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val e = event ?: return
        if (e.values.size < 3) return

        // ── 陀螺仪事件：只记录角速度，不参与摇动判定 ──
        //
        // 角速度用于否决"转动手机看屏幕"这类动作 —— 它们会产生
        // 线性加速度，但本质不是摇动（参考 Google TapNet 的 gating 思路）。
        if (e.sensor?.type == Sensor.TYPE_GYROSCOPE) {
            val gx = e.values[0]
            val gy = e.values[1]
            val gz = e.values[2]
            lastGyroMag = kotlin.math.sqrt(gx * gx + gy * gy + gz * gz)
            lastGyroAt = e.timestamp
            return
        }

        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]

        // 角速度超过 150ms 没更新就视为无效（陀螺仪可能已停），
        // 否则拿几秒前的旧值去否决当前采样会误判。
        val gyroMag = if (lastGyroAt > 0 && e.timestamp - lastGyroAt < 150_000_000L) {
            lastGyroMag
        } else {
            0f
        }

        val r = detector.step(
            timestampNs = e.timestamp,
            ax = x, ay = y, az = z,
            threshold = forceThreshold,
            needCount = needCount,
            nowMs = System.currentTimeMillis(),
            gyroMag = gyroMag
        )


        runCatching {
            testListener?.invoke(
                Sample(
                    speed = r.speed,
                    threshold = forceThreshold,
                    count = r.count,
                    need = needCount,
                    verdict = r.verdict,
                    peakSpeed = kotlin.math.sqrt(r.peakMagSq),
                    triggered = r.triggered
                )
            )
        }

        when {
            r.triggered -> {
                // 重置日志降频状态，下次摇动从头记录
                coolingLogged = false
                lastLoggedCount = -1
                Diag.log("shake", "triggered speed=%.0f peak=%.0f hot=%.0f%%".format(r.speed, kotlin.math.sqrt(r.peakMagSq), r.hotRatio * 100))
                // 成功震动受总开关控制（默认开）
                if (AppSettings.vibOnSuccess(ctx)) {
                    Triggers.vibrate(
                        ctx, vibMs, AppSettings.VIB_SHAKE,
                        AppSettings.vibAmp(ctx, AppSettings.VIB_SHAKE)
                    )
                }
                // 触发后重置计数追踪，下次摇动重新开始
                lastTickCount = -1
                lastTickAt = 0L
                onTrigger()
            }
            r.verdict == ShakeLogic.Verdict.COUNTING -> {
                // 计数只在**变化**时打日志，不是每采样都打。
                // 原来 10Hz 采样就是每秒 10 行，300 行缓冲 30 秒写满。
                if (r.count != lastLoggedCount) {
                    lastLoggedCount = r.count
                    Diag.log("shake", "计数 %d/%d speed=%.0f".format(r.count, needCount, r.speed))
                }
                // 过程弱震：让用户能数出"还差几次"。
                //
                // 限流有两个条件，缺一不可：
                //   1. count 必须变化（否则摇动中每个采样点都会震 → 变成连续嗡鸣）
                //   2. 距上次至少 180ms（避免快速连震听感糊成一片）
                val nowMs = SystemClock.elapsedRealtime()
                val countChanged = r.count != lastTickCount
                val cooled = nowMs - lastTickAt >= 180L
                if (tickVibMs > 0 && countChanged && cooled) {
                    lastTickCount = r.count
                    lastTickAt = nowMs
                    Triggers.vibrate(
                        ctx,
                        tickVibMs,
                        AppSettings.VIB_SHAKE,
                        AppSettings.TICK_AMPLITUDE
                    )
                }
            }
            r.verdict == ShakeLogic.Verdict.COOLDOWN ->
                // 冷却期间每采样都打会刷屏，只记录进入冷却的第一次
            if (!coolingLogged) {
                coolingLogged = true
                Diag.log("shake", "冷却中（上次触发 <${ShakeLogic.SHAKE_DURATION}ms）")
            }
            else -> Unit
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
