package com.merin.a11yguard2

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * 语音控制快捷入口。
 *
 * ══════════════════════════════════════════════════════════════════
 * 作用
 * ══════════════════════════════════════════════════════════════════
 *
 * 注册了 android.intent.action.ASSIST，所以用户长按 Home 键
 * （或系统原来的语音助手手势）会直接打开这里。相当于给语音配置
 * 一个系统级快捷方式。
 *
 * ══════════════════════════════════════════════════════════════════
 * 实现
 * ══════════════════════════════════════════════════════════════════
 *
 * 不再自己实现语音识别（旧的 SpeechRecognizer 在国内不可用，
 * 报 ERROR_SERVER 11）。改成直接弹出 Vosk 的配置面板。
 *
 * 打开后立刻 finish()，不在最近任务里留痕迹。
 */
class VoiceActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            VoiceUi.showVoiceControl(this)
        }.onFailure {
            Diag.log("voice", "打开语音面板失败: ${it.message}")
        }
        // 不占后台，弹完就退
        finish()
    }
}
