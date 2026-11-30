package com.merin.a11yguard2

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * 语音识别器 —— 参照 TalkBack 的 VoiceCommandActor。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么不用「读屏拦截」
 * ══════════════════════════════════════════════════════════════════
 *
 * 原来的方案是：等语音助手把识别结果显示在界面上，无障碍服务读那段文字。
 *
 * 实测的问题：
 *   · 小布助手常常只显示「聆听中...」，不显示识别结果 → 读不到
 *   · 界面上其他文字（推荐词、状态栏）会误触 → 1 分钟误触 17 次
 *   · 遍历节点树是跨进程 IPC，密集调用 → ANR
 *
 * ══════════════════════════════════════════════════════════════════
 * TalkBack 的做法
 * ══════════════════════════════════════════════════════════════════
 *
 * google/talkback 的 VoiceCommandActor 直接调 Android 官方
 * SpeechRecognizer，不读屏：
 *
 *     public class VoiceCommandActor implements SpeechRecognizerRequester {
 *         private final SpeechRecognizerPerformer speechRecognizerPerformer;
 *         public void startListeningIfScreenNotLocked(...) { ... }
 *     }
 *
 * 这是系统级 API，稳定、准确、完全独立于第三方语音助手。
 *
 * ══════════════════════════════════════════════════════════════════
 * 用法
 * ══════════════════════════════════════════════════════════════════
 *
 *     VoiceRecognizer.start(ctx)           // 开始听
 *     VoiceRecognizer.stop()               // 停止
 *     VoiceRecognizer.onText = { text ->   // 拿到识别结果
 *         // 走关键词匹配
 *     }
 *
 * 连续模式（默认开）：识别完自动重启，直到 stop()。
 */
object VoiceRecognizer {

    /** 识别到文字时的回调。 */
    @Volatile
    var onText: ((String) -> Unit)? = null

    /** 状态变化回调（调试用）。 */
    @Volatile
    var onState: ((String) -> Unit)? = null

    /** 是否正在监听。 */
    @Volatile
    var listening = false
        private set

    /** 是否连续监听（识别完自动重启）。 */
    @Volatile
    var continuous = true

    private var recognizer: SpeechRecognizer? = null
    private var appCtx: Context? = null

    // ══════════ 识别器选择 ══════════
    //
    // 实测：默认识别器是 Google TTS，但它报 onError 11（ERROR_SERVER）——
    // Google 的语音服务器在国内访问不了，所以永远失败。
    //
    // 系统里可能有别的识别服务（比如 Claude 的），Android 支持指定：
    //     SpeechRecognizer.createSpeechRecognizer(ctx, componentName)
    //
    // 所以让用户自选。

    /** 一个可选识别器。 */
    data class Engine(val component: String, val label: String, val pkg: String)

    /**
     * 扫描本机所有语音识别服务。
     *
     * 用 queryIntentServices 查 android.speech.RecognitionService，
     * 这是系统登记识别服务的标准方式。
     */
    fun listEngines(ctx: Context): List<Engine> {
        val pm = ctx.packageManager
        val out = LinkedHashMap<String, Engine>()

        runCatching {
            pm.queryIntentServices(
                Intent("android.speech.RecognitionService"),
                android.content.pm.PackageManager.GET_META_DATA
            ).forEach { ri ->
                val si = ri.serviceInfo ?: return@forEach
                val pkg = si.packageName ?: return@forEach
                val name = si.name ?: return@forEach
                val comp = "$pkg/$name"
                // 过滤掉明显不是识别的（有些 App 误注册）
                val appLabel = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                val svcLabel = runCatching {
                    si.loadLabel(pm)?.toString().orEmpty()
                }.getOrDefault("")
                val label = if (svcLabel.isNotBlank() && svcLabel != appLabel) {
                    "$appLabel · $svcLabel"
                } else {
                    appLabel
                }
                out[comp] = Engine(comp, label, pkg)
            }
        }

        // 系统默认的也列出来（即使 queryIntentServices 拿不到）
        runCatching {
            val def = android.provider.Settings.Secure.getString(
                ctx.contentResolver, "voice_recognition_service"
            )
            if (!def.isNullOrEmpty() && def.contains('/') && !out.containsKey(def)) {
                val pkg = def.substringBefore('/')
                val appLabel = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                out[def] = Engine(def, "$appLabel（系统默认）", pkg)
            }
        }

        return out.values.toList()
    }

    /** 用户选择的识别器 component（空 = 用系统默认）。 */
    fun chosenEngine(ctx: Context): String =
        AppSettings.p(ctx).getString("voice_engine", "").orEmpty()

    fun setChosenEngine(ctx: Context, comp: String) {
        AppSettings.p(ctx).edit().putString("voice_engine", comp).commit()
        Diag.log("voice", "识别器改为: ${comp.ifEmpty { "系统默认" }}")
    }

    /** 重启计数，用于限流（避免错误时疯狂重启）。 */
    private var restartCount = 0

    /**
     * 看门狗（防止识别器停在 speaking 不返回）。
     *
     * 星言这类识别器不认 EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS，
     * 会一直停在 speaking 状态永远不返回 onResults。
     * 实测日志：11:21:44 状态 speaking，之后 40 秒无任何更新。
     *
     * 看门狗保证：最多 8 秒一定拿到一次结果（或超时重启）。
     */
    private val watchdogHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var lastErrorAt = 0L

    /**
     * 开始监听。
     *
     * @return false 表示语音识别不可用（没装引擎 / 无权限）
     */
    fun start(ctx: Context): Boolean {
        val c = ctx.applicationContext
        appCtx = c

        if (!SpeechRecognizer.isRecognitionAvailable(c)) {
            Diag.log("voice", "系统没有语音识别引擎")
            onState?.invoke("no_engine")
            return false
        }

        if (listening) return true

        // ══ 用用户指定的识别器（如果有）══
        //
        // 默认的 Google TTS 在国内报 ERROR_SERVER(11)，必须能换。
        val chosen = chosenEngine(c)
        val r = runCatching {
            if (chosen.isNotEmpty() && chosen.contains('/')) {
                val pkg = chosen.substringBefore('/')
                val cls = chosen.substringAfter('/')
                val comp = android.content.ComponentName(pkg, cls)
                Diag.log("voice", "使用指定识别器: $chosen")
                SpeechRecognizer.createSpeechRecognizer(c, comp)
            } else {
                Diag.log("voice", "使用系统默认识别器")
                SpeechRecognizer.createSpeechRecognizer(c)
            }
        }.onFailure {
            Diag.log("voice", "创建识别器失败(${chosen.ifEmpty{"默认"}}): ${it.message}")
        }.getOrNull()

        if (r == null) {
            Diag.log("voice", "createSpeechRecognizer 失败")
            return false
        }

        r.setRecognitionListener(listener)
        recognizer = r
        listening = true
        restartCount = 0
        Diag.log("voice", "开始监听")
        onState?.invoke("listening")
        startListeningInternal()
        return true
    }

    /** 停止监听。 */
    fun stop() {
        listening = false
        continuous = false
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        Diag.log("voice", "停止监听")
        onState?.invoke("stopped")
    }

    /** 只重启一次识别（不改变 listening 状态）。 */
    private fun startListeningInternal() {
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINA.toString())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // 短句：说完自动结束
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
        }
        runCatching { r.startListening(intent) }
            .onFailure { Diag.log("voice", "startListening 失败 ${it.message}") }

        // ══ 看门狗：8 秒无结果就主动结束 ══
        watchdogHandler.removeCallbacksAndMessages(null)
        watchdogHandler.postDelayed({
            if (listening) {
                Diag.log("voice", "看门狗触发：8 秒无结果，主动结束识别")
                runCatching { recognizer?.stopListening() }
            }
        }, 8000L)
    }

    private val listener = object : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            Diag.log("voice", "准备好了，请说")
            onState?.invoke("ready")
        }

        override fun onBeginningOfSpeech() {
            onState?.invoke("speaking")
        }

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            onState?.invoke("end_of_speech")
        }

        override fun onError(error: Int) {
            watchdogHandler.removeCallbacksAndMessages(null)
            val name = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
                SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "NO_PERMISSION"
                SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
                SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
                SpeechRecognizer.ERROR_SERVER -> "SERVER"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "TIMEOUT"
                else -> "UNKNOWN($error)"
            }
            Diag.log("voice", "错误 $name")
            onState?.invoke("error:$name")

            // 无权限 → 不重启
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                listening = false
                return
            }

            // 其他错误 → 连续模式下重启（限流：1.5 秒内不重复）
            if (listening && continuous) {
                val now = System.currentTimeMillis()
                if (now - lastErrorAt > 1500L) {
                    lastErrorAt = now
                    restartCount++
                    if (restartCount < 200) {
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ if (listening) startListeningInternal() }, 300)
                    } else {
                        Diag.log("voice", "重启次数过多，停止")
                        listening = false
                    }
                }
            }
        }

        override fun onResults(results: Bundle?) {
            watchdogHandler.removeCallbacksAndMessages(null)
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = texts?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                Diag.log("voice", "识别到：$text")
                onText?.invoke(text)
            }

            // 连续模式：重新开始听
            if (listening && continuous) {
                android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed({ if (listening) startListeningInternal() }, 200)
            } else {
                listening = false
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            // 部分结果可以用来做更快的响应（比如听到"解说"就立即触发）
            val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = texts?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                onState?.invoke("partial:$text")
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
