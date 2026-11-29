package com.merin.a11yguard2

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 1x1 透明悬浮窗保活 —— 参照 GKD（gkd-kit/gkd，45589 stars）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 它会不会影响触控？—— 不会，有 5 层保护
 * ══════════════════════════════════════════════════════════════════
 *
 * ① **FLAG_NOT_TOUCHABLE**（最关键）
 *    窗口完全不接收触摸事件，点击直接穿透到下层应用。
 *
 * ② **FLAG_NOT_FOCUSABLE**
 *    不抢输入焦点，输入法/返回键/手势导航都正常。
 *
 * ③ **FLAG_NOT_TOUCH_MODAL**
 *    窗口区域外的触摸正常传递（在 ① 之上再加一层）。
 *
 * ④ **尺寸 1x1 像素**
 *    即使前面全部失效，最多只挡住屏幕左上角 1 个像素。
 *
 * ⑤ **alpha=0f + 全透明背景**
 *    视觉完全不可见，不遮挡任何内容。
 *
 * 另外 View 层面也设了 isClickable=false / isFocusable=false，
 * 并从无障碍树中排除（importantForAccessibility=NO），
 * 读屏软件不会念到它。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要它
 * ══════════════════════════════════════════════════════════════════
 *
 * Android 的进程优先级（oom_adj）主要由「有没有可见窗口」决定：
 *
 *     无窗口的后台进程     oom_adj 900-1000   随时被杀
 *     有前台服务           oom_adj 100        较难被杀
 *     有可见窗口（浮窗）   oom_adj 0-50       极难被杀
 *
 * 无障碍服务本体没有窗口，所以即使开了前台服务，
 * ColorOS 的内存管理仍可能杀掉进程（实测 oom_score_adj=100 时被杀）。
 *
 * 挂一个 1x1 全透明浮窗，进程立刻获得「有可见窗口」属性。
 * 这是 GKD 经过大规模验证的保活方案。
 *
 * ══════════════════════════════════════════════════════════════════
 * 窗口类型选择
 * ══════════════════════════════════════════════════════════════════
 *
 * 优先 **TYPE_ACCESSIBILITY_OVERLAY**：
 *   · 无障碍服务专用，**不需要悬浮窗权限**
 *   · 系统对它的定位就是「辅助功能覆盖层」，权限模型更严
 *   · GKD 也优先用这个
 *
 * 退而用 TYPE_APPLICATION_OVERLAY（需要 SYSTEM_ALERT_WINDOW 权限）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 隐私
 * ══════════════════════════════════════════════════════════════════
 *
 * 窗口 1x1 像素、完全透明、不可触摸、不可聚焦、
 * 不读取也不显示任何内容 —— 只是一个「让系统认为本应用有窗口」的占位符。
 */
object KeepAliveOverlay {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var usingAccessibilityType = false

    /** 是否已经挂上。 */
    @Volatile
    var attached = false
        private set

    /**
     * 挂上保活悬浮窗。
     *
     * @param ctx 优先传 AccessibilityService（可用免权限的 ACCESSIBILITY_OVERLAY）
     * @return 是否成功
     */
    fun attach(ctx: Context): Boolean {
        if (attached) return true

        if (!AppSettings.keepAliveOverlayOn(ctx)) {
            Diag.log("keepalive", "用户未开启悬浮窗保活")
            return false
        }

        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false

        // 1x1 完全透明、不接收任何交互的 View
        val v = View(ctx).apply {
            setBackgroundColor(0x00000000)
            isClickable = false          // View 层不处理点击
            isFocusable = false          // View 层不取焦点
            isEnabled = false            // 不参与交互
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription = null
        }

        val types = if (ctx is AccessibilityService) {
            listOf(
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            )
        } else {
            listOf(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }

        for (type in types) {
            val lp = WindowManager.LayoutParams(
                1, 1,
                type,
                // ══ 触控隔离的四个标志 ══
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0f
                // 不改变系统的布局计算（避免影响其他窗口）
                windowAnimations = 0
                setTitle("a11yguard-keepalive")
            }

            val ok = runCatching {
                wm.addView(v, lp)
                // 加完再设一次，防止某些 ROM 加载时重置
                v.isClickable = false
                v.isFocusable = false
            }.isSuccess

            if (ok) {
                windowManager = wm
                overlayView = v
                usingAccessibilityType =
                    (type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                attached = true
                Diag.log(
                    "keepalive",
                    "悬浮窗保活已挂上（" +
                        (if (usingAccessibilityType) "ACCESSIBILITY_OVERLAY 免权限" else "APPLICATION_OVERLAY") +
                        "，1x1 透明，不接收触摸）"
                )
                return true
            } else {
                Diag.log(
                    "keepalive",
                    "addView 失败 type=$type" +
                        if (type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                            "（需悬浮窗权限）" else ""
                )
            }
        }

        Diag.log("keepalive", "所有窗口类型都失败")
        return false
    }

    /** 摘掉保活悬浮窗。 */
    fun detach() {
        if (!attached) return
        runCatching {
            val v = overlayView
            val wm = windowManager
            if (v != null && wm != null) wm.removeView(v)
        }
        overlayView = null
        windowManager = null
        attached = false
        Diag.log("keepalive", "悬浮窗保活已摘除")
    }

    /** 当前用的窗口类型（诊断用）。 */
    fun typeLabel(): String = when {
        !attached -> "未挂载"
        usingAccessibilityType -> "无障碍浮窗（免权限，1x1 透明）"
        else -> "普通浮窗（1x1 透明）"
    }
}
