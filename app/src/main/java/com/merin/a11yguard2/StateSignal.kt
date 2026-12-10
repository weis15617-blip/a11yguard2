package com.merin.a11yguard2

/**
 * 进程内「状态可能变了」信号总线。
 *
 * ══ 为什么需要它（2026-12-09 稳定性体检）══
 *
 * MainActivity 原来靠一条 3 秒轮询（stateWatcher）发现所有状态变化。
 * 用户原话「这些全的都是 3 秒」—— 说的就是它：改完状态要等最多 3 秒界面才变。
 *
 * 其中一部分变化源在别的进程/系统里（写 ENABLED_ACCESSIBILITY_SERVICES），
 * 只能靠 ContentObserver 收（已在 MainActivity 里加）。
 * 但另一部分变化就发生在本进程内，明明可以立刻知道，却还在等轮询：
 *
 *   - TapAgentService 连接 / 断开（AccessibilityServices.kt 的 instance 赋值）
 *   - BackTapRuntime 开始 / 停止监听（BackTapRuntime.syncState 里的 running 赋值）
 *
 * 这些点在改完状态后调一下 [notifyChanged]，界面就能立刻刷，不用等轮询。
 *
 * ══ 设计约束 ══
 *
 * 1. 只支持一个监听者。界面只有一个，多监听者要维护生命周期，得不偿失。
 * 2. 回调可能在任意线程触发（服务连接回调不保证是主线程），
 *    监听方必须自己切回主线程再碰 View。
 * 3. 全程 runCatching：这是「通知」不是「业务」，通知失败绝不能把
 *    无障碍服务的连接流程带崩。
 */
object StateSignal {

    /** 当前监听者。Activity 在 onResume 里挂、onPause 里摘。 */
    @Volatile
    private var listener: (() -> Unit)? = null

    /** 挂监听。重复挂同一个会直接覆盖（只支持一个）。 */
    fun setListener(l: (() -> Unit)?) {
        listener = l
    }

    /** 摘监听。传 null 即可；这里不用参数是为了让调用点读起来明确。 */
    fun clearListener() {
        listener = null
    }

    /**
     * 报告「状态可能变了」。
     *
     * 不带参数、不做去重：监听方自己比对状态指纹，
     * 没变就不会重画（见 MainActivity.applyStateSignature）。
     */
    fun notifyChanged() {
        val l = listener ?: return
        runCatching { l.invoke() }
    }
}
