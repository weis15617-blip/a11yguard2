package com.merin.a11yguard2

import android.content.Context

/**
 * 语音识别的统一启动入口。
 *
 * ══════════════════════════════════════════════════════════════════
 * 两套引擎
 * ══════════════════════════════════════════════════════════════════
 *
 * **星言**（引擎 = "star"）
 *   · 借用星言 ASR 服务（com.rj0329.asrservice.beta）
 *   · 星言内置 9 种引擎，用户可在它里面选：
 *       豆包离线（176MB）、豆包在线、Whisper、
 *       sherpa-onnx、sherpa-ncnn、飞飞引擎（在线）、腾讯云
 *   · 精度远超 Vosk 小模型
 *   · 需要用户装星言（APK 零增长）
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么封装一层
 * ══════════════════════════════════════════════════════════════════
 *
 * 三处启动点（GuardService / MainActivity / Triggers）都需要
 * 「按当前引擎启动」，封装后只需调 VoiceEngine.start(ctx)。
 */
object VoiceEngine {

    /** 引擎名。 */
    const val STAR = "star"
    const val KWS = "kws"

    /** 当前引擎。 */
    fun current(ctx: Context): String = AppSettings.voiceEngine(ctx)

    /** 星言是否可用（已安装 + 能拿到组件）。 */
    fun starAvailable(ctx: Context): Boolean = StarEngine.installed(ctx)

    /**
     * 当前引擎是否就绪（能启动）。
     *
     * 注意：KWS 分支会**主动尝试加载模型**，而不只是检查状态。
     * 因为 GuardService 在启动流程里调 ready() 判断是否启动，
     * 如果只检查「已加载」标志，模型还没加载时永远返回 false → 永不启动。
     */
    fun ready(ctx: Context): Boolean {
        val c = ctx.applicationContext
        return when (current(c)) {
            STAR -> starAvailable(c)
            KWS -> {
                // 先同步关键词配置到文件（确保不空），再加载
                runCatching { SherpaKws.ensureDefaultKeyword(c) }
                SherpaKws.load(c)
            }
            else -> false
        }
    }

    /**
     * 启动识别。
     *
     * @param onKeyword 识别到关键词后的回调。
     *                  Vosk 路径内部已直接执行，这里主要用于星言路径。
     */
    fun start(ctx: Context, onKeyword: ((String) -> Unit)? = null): Boolean {
        val c = ctx.applicationContext

        // 每次启动前确保关键词文件与配置一致（只写启用的词）
        runCatching { SherpaKws.ensureDefaultKeyword(c) }

        // ══ 先停掉另一个引擎 ══
        //
        // 踩过的坑：切到星言后 Vosk 还在跑，两个引擎同时抢麦克风。
        // 日志证据：
        //   11:18:26 [voice] 启动星言引擎
        //   11:18:26 [vosk]  识别: 小护解说   ← Vosk 才是实际生效的那个
        //
        // 所以启动前必须互斥。
        val target = current(c)
        runCatching {
            if (target != STAR && VoiceRecognizer.listening) {
                Diag.log("voice", "停掉星言")
                VoiceRecognizer.stop()
            }
            if (target != KWS && SherpaKws.listening) {
                Diag.log("voice", "停掉唤醒词检测")
                SherpaKws.stop()
            }
        }

        // 旧逻辑保留（已被上面的通用互斥覆盖，不再执行）
        runCatching {
            if (target == STAR) {
            } else {
                if (VoiceRecognizer.listening) {
                    Diag.log("voice", "停掉星言")
                    VoiceRecognizer.stop()
                }
            }
        }

        return when (target) {
            STAR -> {
                val comp = StarEngine.component(c) ?: run {
                    Diag.log("voice", "星言不可用，回退到唤醒词引擎")
                    AppSettings.setVoiceEngine(c, KWS)
                    return start(c, onKeyword)
                }
                Diag.log("voice", "启动星言引擎: ${comp.flattenToShortString()}")

                // ══ 关键：SpeechRecognizer 必须在主线程创建 ══
                //
                // 错误原文：
                //   SpeechRecognizer should be used only from
                //   the application's main thread
                //
                // VoiceEngine.start 通常在后台线程被调用
                // （GuardService / MainActivity 都是 Thread{}.start()），
                // 所以这里 post 到主线程。
                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                mainHandler.post {
                    runCatching {
                        // 确保系统默认识别器是星言
                        val cur = android.provider.Settings.Secure.getString(
                            c.contentResolver, "voice_recognition_service"
                        )
                        if (cur != comp.flattenToString()) {
                            android.provider.Settings.Secure.putString(
                                c.contentResolver,
                                "voice_recognition_service",
                                comp.flattenToString()
                            )
                            Diag.log("voice", "系统默认识别器已设为星言")
                        }
                        // 清空指定，用系统默认
                        VoiceRecognizer.setChosenEngine(c, "")
                        VoiceRecognizer.onText = { text ->
                            Diag.log("voice", "星言识别: $text")
                            StarMatch.handle(c, text, onKeyword)
                        }
                        VoiceRecognizer.onState = { st ->
                            Diag.log("voice", "星言状态: $st")
                        }
                        val ok = VoiceRecognizer.start(c)
                        Diag.log("voice", "星言启动结果: $ok")
                    }.onFailure {
                        Diag.log("voice", "星言启动异常: ${it.message}")
                    }
                }
                // 主线程异步启动，这里先返回 true（实际结果看日志）
                true
            }
            KWS -> {
                Diag.log("voice", "启动 sherpa-onnx KWS 引擎")
                SherpaKws.onDetected = { word ->
                    Diag.log("wakeword", "触发「$word」")

                    // ══ KWS 唤醒词直接对应动作 ══
                    //
                    // 和 Vosk/星言不同：KWS 检测到的唤醒词本身就是命令，
                    // 不需要再匹配「唤醒词+关键词」结构。
                    val w = word.trim()
                    val keywords = AppSettings.voiceKeywordsNormalized(c)
                        .map { it.second }
                        .filter { it.isNotBlank() }

                    // ① 唤醒词本身是关键词
                    val direct = keywords.firstOrNull { it == w }

                    // ② 固定映射（唤醒词 → 关键词）
                    val mapped = when (w) {
                        "来福" -> keywords.firstOrNull { it == "解说" }
                        "你好电脑" -> keywords.firstOrNull { it == "守护" }
                        "开始播放" -> keywords.firstOrNull { it == "点按" }
                        else -> null
                    }

                    // ③ 唤醒词 → 服务映射（可多个，用户在语音设置里勾选）
                    val mappedComps = AppSettings.wakeWordTargets(c, w)

                    val target = direct ?: mapped
                    when {
                        mappedComps.isNotEmpty() -> {
                            Diag.log("wakeword", "「$w」→ ${mappedComps.size} 个服务")
                            onKeyword?.invoke(w)
                            mappedComps.forEach { comp ->
                                Diag.log("wakeword", "  切换 $comp")
                                runCatching {
                                    Triggers.runAction(c, "toggle:$comp", "kws")
                                }.onFailure {
                                    Diag.log("wakeword", "  失败: ${it.message}")
                                }
                            }
                        }
                        target != null -> {
                            val how = if (direct != null) "直接命中" else "映射"
                            Diag.log("wakeword", "「$w」$how → 「$target」")
                            onKeyword?.invoke(target)
                            AssistantBridge.matchKeywordDirect(target) { kw, act ->
                                Diag.log("wakeword", "执行 $kw → $act")
                                Triggers.runAction(c, act, "kws")
                            }
                        }
                        else -> {
                            Diag.log(
                                "wakeword",
                                "「$w」唤醒成功但没配服务（去语音设置里配）"
                            )
                        }
                    }
                }

                SherpaKws.onState = { st ->
                    Diag.log("wakeword", "状态: $st")
                }
                SherpaKws.start(c)
            }
            else -> {
                Diag.log("voice", "未知引擎，回退到 KWS")
                AppSettings.setVoiceEngine(c, KWS)
                SherpaKws.start(c)
            }
        }
    }

    /** 当前是否有引擎在监听。 */
    fun isListening(): Boolean =
        SherpaKws.listening || VoiceRecognizer.listening

    /** 关键词变化后重建（各引擎分别处理）。 */
    fun reloadGrammar(ctx: Context) {
        runCatching {
            if (SherpaKws.listening) {
                // KWS 不需要 grammar，模型固定
                Diag.log("voice", "KWS 引擎无需重建 grammar")
            }
        }
    }

        /** 停止识别。 */
    fun stop() {
        runCatching { VoiceRecognizer.stop() }
        runCatching { SherpaKws.stop() }
    }
}

/**
 * 星言路径的匹配逻辑。
 *
 * 星言返回的是**完整识别文本**（不是像 Vosk 那样碎片），
 * 所以匹配方式和 Vosk 略有不同：
 *   · 文本里要找「唤醒词 + 关键词」
 *   · 允许关键词出现在句子的任意位置
 *   · 但唤醒词必须在关键词之前，且距离不超过 6 字
 */
object StarMatch {

    fun handle(ctx: Context, text: String, onKeyword: ((String) -> Unit)?) {
        val t = text.trim()
        if (t.isEmpty()) return

        val wake = AppSettings.voiceWakeWord(ctx).trim()
        val tNorm = t.replace(" ", "").lowercase()
        val wn = wake.replace(" ", "").lowercase()

        // 星言给的是完整句子，唤醒词可以在任意位置
        val at = tNorm.indexOf(wn)
        if (at < 0) {
            Diag.log("voice", "星言：没有唤醒词「$wake」，忽略")
            return
        }

        // 唤醒词之后的 8 个字符内找关键词
        val after = tNorm.substring(at + wn.length).take(8)
        if (after.isEmpty()) return

        val words = AppSettings.voiceKeywordsNormalized(ctx)
            .map { it.second }
            .filter { it.isNotBlank() }
            .distinct()

        val hit = words.firstOrNull { w ->
            val cw = w.replace(" ", "").lowercase()
            after.startsWith(cw) || after == cw
        } ?: run {
            Diag.log("voice", "星言：唤醒词后没匹配到关键词（$after）")
            return
        }

        Diag.log("voice", "★星言命中「$hit」")
        onKeyword?.invoke(hit)
        // 直接执行（不依赖回调）
        AssistantBridge.matchKeywordDirect(hit) { kw, action ->
            Diag.log("voice", "执行 $kw → $action")
            Triggers.runAction(ctx, action, "star")
        }
    }
}
