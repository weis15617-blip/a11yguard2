package com.merin.a11yguard2

import android.content.ComponentName
import android.content.Context

/**
 * 星言 ASR 引擎封装。
 *
 * ══════════════════════════════════════════════════════════════════
 * 星言是什么
 * ══════════════════════════════════════════════════════════════════
 *
 * 星言 Beta（com.rj0329.asrservice.beta）是一个专业的离线 ASR 服务，
 * 注册了标准的 android.speech.RecognitionService。
 *
 * 它内置 9 种引擎（用户可在星言自己的界面里切换）：
 *   · 豆包离线    176.8 MB，FLUTE 格式（字节自研）
 *   · 豆包在线
 *   · Whisper     离线
 *   · sherpa-onnx 离线
 *   · sherpa-ncnn 离线
 *   · 飞飞引擎    在线，速度快效果好
 *   · 腾讯云      在线
 *   · 大模型引擎  在线 / 离线
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么借用它而不是自己集成
 * ══════════════════════════════════════════════════════════════════
 *
 * 我们自己的 Vosk 小模型（42MB）对生造词（如「小护」）识别很差。
 * 而星言里跑的是豆包/sherpa，精度高一个档次。
 *
 * 自己集成 sherpa-onnx 需要：
 *   · libsherpa-onnx-jni.so   23 MB
 *   · libonnxruntime.so       12 MB
 *   · Paraformer 模型        230 MB
 *   ─────────────────────────────
 *   APK +265 MB
 *
 * 借用星言则 APK 零增长。代价：用户需安装星言（他手机上已有）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 使用方式
 * ══════════════════════════════════════════════════════════════════
 *
 * 通过 VoiceRecognizer 间接使用（它已经实现 SpeechRecognizer 全套逻辑）：
 *
 *     StarEngine.component()  → ComponentName，传给 VoiceRecognizer
 *
 * 星言自己会读系统设置 voice_recognition_service 决定用哪个引擎。
 */
object StarEngine {

    /** 星言的包名。 */
    const val PKG = "com.rj0329.asrservice.beta"

    /** 星言的识别服务类名。 */
    const val SERVICE = "com.rj0329.asrservice.OfflineRecognitionService"

    /**
     * 星言是否已安装。
     */
    fun installed(ctx: Context): Boolean {
        return runCatching {
            ctx.packageManager.getPackageInfo(PKG, 0)
            true
        }.getOrDefault(false)
    }

    /**
     * 星言的识别器组件。
     *
     * @return null 表示未安装
     */
    fun component(ctx: Context): ComponentName? {
        if (!installed(ctx)) return null
        return ComponentName(PKG, SERVICE)
    }

    /**
     * 星言版本名（诊断用）。
     */
    fun version(ctx: Context): String {
        return runCatching {
            ctx.packageManager.getPackageInfo(PKG, 0).versionName.orEmpty()
        }.getOrDefault("")
    }
}
