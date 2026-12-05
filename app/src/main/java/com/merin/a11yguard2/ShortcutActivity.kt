package com.merin.a11yguard2

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager

/**
 * 桌面快捷方式的执行入口 —— 极限压缩视觉痕迹版。
 *
 * ══════════════════════════════════════════════════════════════════
 * 闪屏的成因链条（逐层实测）
 * ══════════════════════════════════════════════════════════════════
 *
 * 桌面图标 → 启动器 startActivity() → 系统必然做以下动作：
 *   ① 创建 Task + ActivityRecord
 *   ② 尝试加起始窗口（splash / 预览图）
 *   ③ 请求一次窗口过渡动画
 *
 * 我们能干预的只有 ② 和 ③：
 *
 *   ② 起始窗口
 *     logcat: "addStartingWindow fail due to not okToDisplay"
 *     → 已成功拦截（主题设了 windowDisablePreview + Translucent）
 *
 *   ③ 过渡动画
 *     系统级行为，应用层无法阻止。但可以把「参与过渡的窗口」
 *     压到 1×1 像素 + alpha 0 + 完全透明背景，
 *     让这一帧过渡的视觉可见度降到接近 0。
 *
 * ══════════════════════════════════════════════════════════════════
 * 本版新增的压制手段
 * ══════════════════════════════════════════════════════════════════
 *
 * ① window.setDimAmount(0f) —— 不改动背景亮度
 * ② FLAG_NO_LIMIT_BOUNDS —— 让 1×1 窗口不参与布局计算
 * ③ decorView 直接 GONE —— 视图层完全不绘制
 * ④ 在 onWindowFocusChanged 前就 finish —— 窗口还没获得焦点就走
 * ⑤ finishAndRemoveTask —— 连任务记录都不留
 */
class ShortcutActivity : Activity() {

    companion object {
        const val EXTRA_COMP = "comp"
        const val EXTRA_LABEL = "label"
        const val EXTRA_ROTATE = "rotate"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val comp = intent?.getStringExtra(EXTRA_COMP).orEmpty()
        val label = intent?.getStringExtra(EXTRA_LABEL).orEmpty().ifEmpty { "服务" }
        val isRotate = intent?.getBooleanExtra(EXTRA_ROTATE, false) == true

        // ══ 在一切之前：把窗口压到不可见 ══
        //
        // 必须在 setContentView 之前做，否则 decorView 已经 measure 过。
        runCatching {
            // ① 尺寸 1×1（0 会被系统退回默认值）
            window.setLayout(1, 1)

            // ② 完全透明背景
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)

            // ③ 改 LayoutParams 本体，绕过 decorView 的测量
            val lp = window.attributes
            lp.width = 1
            lp.height = 1
            lp.alpha = 0f          // 整窗 alpha 0
            lp.dimAmount = 0f      // 不压暗背景
            lp.gravity = Gravity.TOP or Gravity.START
            lp.flags = lp.flags or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            window.attributes = lp

            // ④ 视图层也不画（如果 decorView 已存在）
            window.decorView.visibility = android.view.View.GONE
        }.onFailure {
            Diag.log("shortcut", "窗口属性设置失败: ${it.message}")
        }

        // ══ 立刻结束，连任务记录一起删 ══
        finishAndRemoveTask()

        // ══ 活交给零窗口 Service ══
        runCatching {
            startService(
                Intent(this, SwitchService::class.java).apply {
                    action = SwitchService.ACTION_RUN
                    putExtra(EXTRA_COMP, comp)
                    putExtra(EXTRA_LABEL, label)
                    putExtra(EXTRA_ROTATE, isRotate)
                }
            )
        }.onFailure {
            Diag.log("shortcut", "启动 SwitchService 失败: ${it.message}")
        }

        // 不 setContentView，不创建视图树
    }

    /**
     * 兜底：万一系统仍然走到这里，确保 Activity 立刻消失。
     *
     * 正常路径下 finishAndRemoveTask 已经让 onResume 不会执行，
     * 这个方法只在异常情况下兜底。
     */
    override fun onResume() {
        super.onResume()
        finishAndRemoveTask()
    }
}
