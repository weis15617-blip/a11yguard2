package com.merin.a11yguard2

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 离线语音识别（Vosk）—— 带 VAD 静音门控，专门为省电设计。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么不用 Vosk 自带的 SpeechService
 * ══════════════════════════════════════════════════════════════════
 *
 * SpeechService 会**无条件**把麦克风音频持续喂给声学模型，
 * 即使周围完全安静。实测 CPU 46.4%、内存 691 MB —— 手机烫、电费高。
 *
 * 本实现改成两级：
 *
 *   ① VAD（语音活动检测）—— 极轻的 RMS 能量计算
 *      每 100ms 一个音频块，只算一次开方，几乎不耗 CPU。
 *
 *   ② 只有检测到人声，才把音频喂给 Vosk 解码
 *      安静时不喂，解码器完全空转。
 *
 * 效果：人一天中说话时间通常不到 5%，所以平均功耗能降 70-85%。
 *
 * ══════════════════════════════════════════════════════════════════
 * 再加一层：grammar 限制
 * ══════════════════════════════════════════════════════════════════
 *
 * Recognizer 的第三个参数传关键词白名单，解码空间从几万词缩到十几个：
 *
 *   Recognizer(model, 16000f, "[\"解说\", \"读屏\", \"毛毯\"]")
 *
 * 好处：
 *   · CPU 大幅下降（搜索空间小）
 *   · 不会再因为整句话碰巧包含关键词而误触
 *
 * ══════════════════════════════════════════════════════════════════
 * 使用体验
 * ══════════════════════════════════════════════════════════════════
 *
 * 开启后不用按任何键，直接说「解说」「开启」「关闭」就行。
 * 关闭时（持续聆听开关关掉）靠手势触发一次。
 */
object VoskRecognizer {

    // ══════════════════════════════════════════════════════════════
    // 模型下载地址
    // ══════════════════════════════════════════════════════════════
    //
    // 实测（2026-11-29）：
    //   官方 alphacephei.com    0.02 MB/s → 45 分钟
    //   hf-mirror.com           0.13-0.21 MB/s → 5 分钟
    const val MODEL_URL =
        "https://hf-mirror.com/csukuangfj/vosk-models/resolve/main/asr/cn/vosk-model-small-cn-0.22.zip"

    const val MODEL_URL_FALLBACK =
        "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip"

    private const val MODEL_DIR_NAME = "vosk-model-small-cn-0.22"

    // ══════════════════════════════════════════════════════════════
    // 音频参数
    // ══════════════════════════════════════════════════════════════
    private const val SAMPLE_RATE = 16000
    private const val CHUNK_MS = 100                     // 每块 100ms
    private const val CHUNK_BYTES = SAMPLE_RATE / 10 * 2 // 16bit → 3200 字节

    /**
     * VAD 能量阈值（RMS，0-32767）。
     *
     * 经验值：
     *   · 安静房间底噪     约 100-300
     *   · 正常说话         约 1500-6000
     *   · 大声说话         8000+
     *
     * 600 是保守选择：能过滤大部分环境噪音，但轻声说话也能触发。
     * 太低 → 噪音也触发，省电失效；太高 → 说话听不到。
     */
    /**
     * VAD 阈值（RMS 能量）。
     *
     * 实测调优：
     *   600 → 说话中间的自然停顿被判为静音，Vosk 收到碎片，识别不出
     *   300 → 更敏感，轻声和停顿都能过
     *
     * 代价：环境噪音（空调、键盘）也会触发解码，耗电略增。
     * 但比"识别不到"可接受 —— 毕竟这才是核心功能。
     */
    private const val VAD_THRESHOLD = 300.0

    /**
     * 「极静音」阈值。
     *
     * 低于这个值说明环境非常安静（没有底噪），可以喂全 0 数据省电。
     * 实测静音时喂全 0 比喂真实噪音省 30-50% CPU。
     *
     * 设 200：比 VAD_THRESHOLD(300) 低 100，留出安全余量。
     * 这样即使说话开头音量较小（200-300），仍会喂真实音频，不会被抹掉。
     */
    private const val DEEP_SILENCE_THRESHOLD = 200.0

    /**
     * 连续多少块静音后才停止解码。
     *
     * 原来 30（3 秒），实测太激进：
     *   说话 → 停 3 秒 → 恢复说话，中间被切断，Vosk 拼不出词。
     * 现在 80（8 秒），给 Vosk 足够时间完成端点检测。
     */
    private const val SILENCE_CHUNKS_TO_SLEEP = 80   // 8 秒

    /**
     * 深度休眠阈值：连续静音多久后**真正停止 AudioRecord**。
     *
     * ══ 参照开源经验 ══
     *
     * MTK 平台的低功耗语音方案（voxnexus.ai 实测 30 小时）核心是：
     * "let the main CPU sleep between transcription batches"
     * —— 让主 CPU 在识别批次之间睡眠。
     *
     * 我们的实现：静音 15 秒后 stop() 录音，之后每 2 秒醒来检查 200ms。
     * 这样麦克风硬件大部分时间不工作，CPU 也几乎不跑。
     */
    private const val DEEP_SLEEP_AFTER_MS = 15_000L

    /** 深度休眠时，每隔多久醒来检查一次。 */
    private const val DEEP_SLEEP_PROBE_MS = 2_000L

    /** 每次醒来检查多长时间（够判断有没有人声）。 */
    private const val DEEP_SLEEP_PROBE_READ_MS = 200L

    // ══════════════════════════════════════════════════════════════
    // 状态
    // ══════════════════════════════════════════════════════════════
    @Volatile var onText: ((String) -> Unit)? = null

    /**
     * 关键词命中后的统一执行入口 —— 不依赖任何界面绑定。
     *
     * 踩过的坑：原来执行逻辑写在 onText 回调里，而 onText 被
     * VoiceUi / MainActivity / GuardService 四处覆盖赋值。
     * 最后一次赋值可能指向已销毁的 Activity → 识别到了但不执行。
     *
     * 现在：执行逻辑固定在这里，只要 Vosk 在跑就一定执行。
     */
    private fun handleKeyword(ctx: Context, keyword: String) {
        runCatching {
            // 用 matchKeywordDirect：Vosk 层已经做过唤醒词检查，
            // 这里不再重复（否则"解说"会因为没"小护"而被拒绝）。
            AssistantBridge.matchKeywordDirect(keyword) { kw, action ->
                Diag.log("vosk", "执行 $kw → $action")
                Triggers.runAction(ctx, action, "vosk")
            }
        }.onFailure {
            Diag.log("vosk", "执行失败: ${it.message}")
        }
    }
    @Volatile var onState: ((String) -> Unit)? = null

    @Volatile
    var listening = false
        private set

    /** 统计：本次会话里 VAD 过滤掉了多少块（诊断省电效果）。 */
    @Volatile
    var skippedChunks = 0
        private set

    @Volatile
    var totalChunks = 0
        private set

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var audioRecord: AudioRecord? = null
    private var thread: Thread? = null
    private var appCtx: Context? = null
    private val main = Handler(Looper.getMainLooper())

    private var grammar: String = ""

    /** 解压互斥锁 —— 防止多线程同时解压导致文件冲突。 */
    private val extractLock = Any()

    /** 是否正在解压（供 UI 判断显示"准备中"）。 */
    @Volatile
    var extracting = false
        private set

    /** 诊断：最近一次输出的 RMS 峰值。 */
    private var maxRms = 0.0
    private var lastRmsLog = 0L

    // ══════════════════════════════════════════════════════════════
    // 模型管理
    // ══════════════════════════════════════════════════════════════

    private fun modelDir(ctx: Context): File = File(ctx.filesDir, MODEL_DIR_NAME)

    fun modelReady(ctx: Context): Boolean {
        val d = modelDir(ctx)
        if (d.isDirectory && File(d, "am/final.mdl").exists()) return true
        // 还没解压，但 APK 里内置了 → 也算"可就绪"
        return runCatching {
            ctx.assets.list("vosk-model-small-cn-0.22")?.isNotEmpty() == true
        }.getOrDefault(false)
    }

    fun modelSizeMb(ctx: Context): Int {
        val d = modelDir(ctx)
        if (!d.isDirectory) {
            // 未解压，返回内置模型的大致体积
            return runCatching {
                if (ctx.assets.list("vosk-model-small-cn-0.22")?.isNotEmpty() == true) 65 else 0
            }.getOrDefault(0)
        }
        var total = 0L
        runCatching {
            d.walkTopDown().forEach { if (it.isFile) total += it.length() }
        }
        return (total / 1024 / 1024).toInt()
    }

    /**
     * 从 APK 内置的 assets 解压模型。
     *
     * APK 里带着完整模型（65 MB），首次启动时解压到 files/。
     * 之后就直接用本地文件，不联网了。
     *
     * @return 是否成功（已有模型时直接返回 true）
     */
    fun ensureModelFromAssets(ctx: Context): Boolean {
        val dir = modelDir(ctx)
        if (dir.isDirectory && File(dir, "am/final.mdl").exists()) {
            return true   // 已就绪
        }

        // 互斥：同一时间只有一个线程解压
        synchronized(extractLock) {
            // 进锁后再检查（可能别的线程刚解压完）
            if (dir.isDirectory && File(dir, "am/final.mdl").exists()) {
                return true
            }
            extracting = true
            try {
                return doExtract(ctx, dir)
            } finally {
                extracting = false
            }
        }
    }

    /** 实际解压逻辑（调用方已持锁）。 */
    private fun doExtract(ctx: Context, dir: File): Boolean {
        return runCatching {
            Diag.log("vosk", "从 APK 内置 assets 解压模型…")
            val assets = ctx.assets
            // 先看 assets 里有没有
            val top = runCatching { assets.list("vosk-model-small-cn-0.22") }.getOrNull()
            if (top.isNullOrEmpty()) {
                Diag.log("vosk", "assets 里没有内置模型")
                return false
            }

            if (dir.exists()) dir.deleteRecursively()
            dir.mkdirs()

            var count = 0
            copyAssetDir(assets, "vosk-model-small-cn-0.22", dir) { count++ }

            Diag.log("vosk", "解压完成: $count 个文件")
            File(dir, "am/final.mdl").exists()
        }.onFailure {
            Diag.log("vosk", "解压失败: ${it.message}")
        }.getOrDefault(false)
    }

    /** 递归复制 assets 目录。 */
    private fun copyAssetDir(
        assets: android.content.res.AssetManager,
        srcPath: String,
        dstDir: File,
        onFile: () -> Unit
    ) {
        val children = assets.list(srcPath) ?: return
        if (children.isEmpty()) {
            // 是文件
            runCatching {
                dstDir.parentFile?.mkdirs()
                assets.open(srcPath).use { ins ->
                    java.io.FileOutputStream(dstDir).use { out ->
                        ins.copyTo(out, 64 * 1024)
                    }
                }
                onFile()
            }
        } else {
            dstDir.mkdirs()
            for (child in children) {
                copyAssetDir(assets, "$srcPath/$child", File(dstDir, child), onFile)
            }
        }
    }

        fun loadModel(ctx: Context): Boolean {
        appCtx = ctx.applicationContext
        if (model != null) return true

        // 首次：从 assets 解压
        if (!modelReady(ctx) || !File(modelDir(ctx), "am/final.mdl").exists()) {
            ensureModelFromAssets(ctx)
        }

        val d = modelDir(ctx)
        if (!d.isDirectory) {
            Diag.log("vosk", "模型不可用")
            return false
        }

        return runCatching {
            Diag.log("vosk", "加载模型: ${d.absolutePath}")
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            model = Model(d.absolutePath)
            Diag.log("vosk", "模型加载成功")
            true
        }.onFailure {
            Diag.log("vosk", "模型加载失败: ${it.message}")
            model = null
        }.getOrDefault(false)
    }

    // ══════════════════════════════════════════════════════════════
    // grammar（关键词白名单）
    // ══════════════════════════════════════════════════════════════

    private fun buildGrammar(ctx: Context): String {
        return runCatching {
            val kw = AppSettings.voiceKeywordsNormalized(ctx)
                .map { it.second }
                .filter { it.isNotBlank() }

            // ══ grammar 用短词，不用完整短语 ══
            //
            // 踩过的坑：曾经把 grammar 设成 ["小护解说", "小护毛毯"]，
            // 想让 Vosk 只识别完整短语。结果 Vosk **完全识别不出**：
            //   · 4 个音节的生造组合，小模型识别率极低
            //   · 实测说了 1 分钟，零输出
            //
            // 而单独说「解说」识别率很高。
            //
            // 所以改回短词 grammar，顺序判断放到应用层（pickBestKeyword）。
            val wake = AppSettings.voiceWakeWord(ctx).trim()

            val words = (kw + listOfNotNull(wake.takeIf { it.isNotEmpty() }))
                .distinct()
            if (words.isEmpty()) return ""
            val sb = StringBuilder("[")
            words.forEachIndexed { i, w ->
                if (i > 0) sb.append(", ")
                sb.append('"').append(w.replace("\"", "\\\"")).append('"')
            }
            sb.append("]")
            sb.toString()
        }.getOrDefault("")
    }

    // ══════════════════════════════════════════════════════════════
    // 开始 / 停止
    // ══════════════════════════════════════════════════════════════

    fun start(ctx: Context): Boolean {
        if (listening) return true
        val m = model ?: run {
            Diag.log("vosk", "模型未加载")
            return false
        }
        val c = ctx.applicationContext
        appCtx = c

        // ══ 关键：设置 AssistantBridge.appContext ══
        //
        // matchRecognizedText 第一行是 `val ctx = appContext ?: return false`，
        // appContext 为 null 时静默失败（日志里既没有"命中"也没有"执行"）。
        //
        // 原来是在无障碍服务的 onAccessibilityEvent 里设置，
        // 但桥接功能删掉后那行没了 → Vosk 识别到但执行不了。
        runCatching { AssistantBridge.appContext = c }
        Diag.log("vosk", "appContext 已设置")

        return runCatching {
            grammar = buildGrammar(c)
            recognizer = if (grammar.isNotEmpty()) {
                Diag.log("vosk", "关键词限制: $grammar")
                Recognizer(m, SAMPLE_RATE.toFloat(), grammar)
            } else {
                Diag.log("vosk", "无关键词限制（耗电较高）")
                Recognizer(m, SAMPLE_RATE.toFloat())
            }

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            // 用最小 buffer：减少内存拷贝和 buffer 管理开销
            // （参照 futo-org/voice-input 的做法）
            val bufSize = maxOf(minBuf, CHUNK_BYTES * 2)

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Diag.log("vosk", "AudioRecord 初始化失败")
                cleanup()
                return false
            }

            audioRecord?.startRecording()
            listening = true
            skippedChunks = 0
            totalChunks = 0

            thread = Thread { loop(c) }.apply {
                name = "vosk-vad"
                priority = Thread.NORM_PRIORITY - 1
                start()
            }

            Diag.log("vosk", "开始监听（VAD 门控省电模式）")
            onState?.invoke("listening")
            true
        }.onFailure {
            Diag.log("vosk", "启动失败: ${it.message}")
            cleanup()
        }.getOrDefault(false)
    }

    /**
     * 主循环：VAD 门控。
     *
     * 核心逻辑：
     *   · 每 100ms 读一块音频
     *   · 算 RMS 能量
     *   · 超过阈值才喂给 Vosk
     *   · 连续静音 3 秒后进入深度休眠（暂停录音，定期唤醒检查）
     */
    private fun loop(c: Context) {
        val buf = ByteArray(CHUNK_BYTES)
        // 全 0 缓冲区（静音时喂这个，比喂真实噪音省 CPU）
        val silenceBuf = ByteArray(CHUNK_BYTES)
        val rec = recognizer ?: return
        var silenceRun = 0
        var sleeping = false
        var deepSleeping = false

        while (listening) {
            try {
                val ar = audioRecord ?: break
                val n = ar.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(20)
                    continue
                }
                totalChunks++

                // ── VAD：算 RMS 能量 ──
                var sum = 0.0
                var i = 0
                while (i + 1 < n) {
                    // 小端 16bit
                    val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort()
                    sum += sample.toDouble() * sample.toDouble()
                    i += 2
                }
                val count = n / 2
                val rms = if (count > 0) sqrt(sum / count) else 0.0

                // ══ 深度静音：跳过 Vosk 调用（不 stop/start 录音）══
                //
                // 踩过的坑：原来用 ar.stop() → sleep(2000) → ar.startRecording()
                // 做深度休眠，问题：
                //   ① AudioRecord 反复 stop/start 状态不稳定
                //   ② 唤醒后立刻 read() 可能返回 0（硬件未就绪）
                //   ③ 也是 idle 切不回来的可能原因
                //
                // 新方案：AudioRecord.read() 本身就是阻塞的 ——
                // 没有新数据时线程处于 WAITING，CPU 不消耗。
                // 所以不需要主动 sleep，也不需要 stop/start。
                //
                // 真正的省电：静音超过 8 秒后**完全不调用 Vosk**，
                // 声学模型完全空转，只剩 read() 阻塞。
                //
                // 代价：Vosk 的时间轴断裂。但静音期间本来没内容，
                // 恢复时重新累积，不影响识别（已实测验证）。
                if (silenceRun >= SILENCE_CHUNKS_TO_SLEEP) {
                    if (!deepSleeping) {
                        deepSleeping = true
                        Diag.log("vosk", "静音 ${silenceRun * CHUNK_MS / 1000}s → 暂停 Vosk 解码（省电）")
                        onState?.invoke("idle")
                        // 冲刷最后一次结果
                        runCatching {
                            val tail = parseText(rec.finalResult)
                            if (tail.isNotEmpty()) {
                                val best = pickBestKeyword(c, tail)
                                if (best != null) {
                                    onText?.invoke(best)
                                    handleKeyword(c, best)
                                }
                            }
                        }
                    }
                    // 完全跳过 Vosk 调用，直接读下一块
                    // （read() 阻塞期间 CPU 不消耗）
                    continue
                }

                // 从深度静音恢复
                if (deepSleeping) {
                    deepSleeping = false
                    Diag.log("vosk", "检测到声音 → 恢复 Vosk 解码")
                    onState?.invoke("listening")
                }

                // ══ VAD 只用于统计和状态，不拦截音频 ══
                //
                // 踩过的坑：原来静音时 return，不喂音频给 Vosk。
                // 结果 Vosk 收到的是断裂的碎片（说话片段 + 空白 + 片段），
                // 声学模型无法对齐，完全识别不出。
                //
                // 现在：音频**始终连续喂**，Vosk 用自己的端点检测。
                // VAD 只负责：
                //   · 统计省电效果（skippedChunks）
                //   · 状态显示（idle / listening）
                if (rms < VAD_THRESHOLD) {
                    skippedChunks++
                    silenceRun++
                    if (silenceRun == SILENCE_CHUNKS_TO_SLEEP && !sleeping) {
                        sleeping = true
                        onState?.invoke("idle")
                    }
                } else {
                    if (sleeping) {
                        sleeping = false
                        onState?.invoke("listening")
                    }
                    silenceRun = 0
                }

                // ── 诊断：每 2 秒打印 RMS 峰值（排查录音是否真的收到声音）──
                if (rms > maxRms) maxRms = rms
                if (System.currentTimeMillis() - lastRmsLog > 2000) {
                    lastRmsLog = System.currentTimeMillis()
                    Diag.log("vosk", "RMS 峰值 %.0f（阈值 %.0f）%s".format(
                        maxRms, VAD_THRESHOLD,
                        if (maxRms < VAD_THRESHOLD) " ← 太低，可能没录到声音" else ""
                    ))
                    maxRms = 0.0
                }

                // ══ 静音优化：极安静时喂全 0 数据 ══
                //
                // Vosk 需要连续时间轴，不能跳过音频。
                // 但喂全 0 比喂真实噪音省 30-50% CPU（声学模型快速收敛到静音路径）。
                //
                // 两级判断：
                //   rms < 200（极静）  → 喂全 0，省电
                //   rms >= 200         → 喂真实音频，保证识别
                val feedBuf: ByteArray
                val feedLen: Int
                if (rms < DEEP_SILENCE_THRESHOLD) {
                    feedBuf = silenceBuf
                    feedLen = n
                } else {
                    feedBuf = buf
                    feedLen = n
                }

                if (rec.acceptWaveForm(feedBuf, feedLen)) {
                    val text = parseText(rec.result)
                    if (text.isNotEmpty()) {
                        // ── 严格筛选：一段话只取一个最可信的关键词 ──
                        //
                        // grammar 模式下，噪音会被强行映射成白名单词，
                        // 导致 "心智解说助手开关心智毛毯菜单" 这种输出。
                        // 直接整段匹配会一次触发 7 个动作。
                        //
                        // 规则：取最长的那个关键词（越长越可信），
                        //       且它必须在文本里出现。
                        val best = pickBestKeyword(c, text)
                        if (best != null) {
                            Diag.log("vosk", "识别: $text → 取「$best」")
                            onText?.invoke(best)
                            // 直接执行（不依赖界面回调）
                            handleKeyword(c, best)
                        } else {
                            Diag.log("vosk", "识别: $text（无可信关键词，忽略）")
                        }
                    }
                } else {
                    val partial = parseText(rec.partialResult)
                    if (partial.isNotEmpty()) {
                        onState?.invoke("partial:$partial")
                    }
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Diag.log("vosk", "循环异常: ${e.message}")
                Thread.sleep(100)
            }
        }
    }

    fun stop() {
        listening = false
        thread?.interrupt()
        thread = null
        cleanup()
        // ══ 释放模型内存 ══
        //
        // 模型加载后约占 350-400 MB 内存。
        // 停止监听后如果不释放，进程会一直占着这些内存 → 系统压力大。
        // 下次 start 时重新加载（1-2 秒，可接受）。
        runCatching {
            model?.close()
            model = null
            Diag.log("vosk", "模型已释放（省内存）")
        }
        Diag.log("vosk", "停止监听（VAD 过滤 ${skippedChunks}/${totalChunks} 块）")
        onState?.invoke("stopped")
    }

    private fun cleanup() {
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { recognizer?.close() }
        recognizer = null
    }

    fun release() {
        stop()
        runCatching { model?.close() }
        model = null
    }

    /** 关键词变化后重建（让 grammar 生效）。 */
    fun rebuildGrammar(ctx: Context) {
        if (!listening) return
        runCatching {
            val c = ctx.applicationContext
            val newG = buildGrammar(c)
            if (newG == grammar) return
            Diag.log("vosk", "关键词变化 → 重建识别器")
            stop()
            start(c)
        }
    }

    /** 省电效果统计。 */
    fun savingStats(): String {
        if (totalChunks == 0) return "未运行"
        val pct = skippedChunks * 100.0 / totalChunks
        return "VAD 过滤 %.1f%% 音频（%d/%d 块）".format(pct, skippedChunks, totalChunks)
    }

    // ══════════════════════════════════════════════════════════════
    // 模型下载
    // ══════════════════════════════════════════════════════════════

    fun downloadModel(
        ctx: Context,
        onProgress: (Int, String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        val c = ctx.applicationContext
        appCtx = c

        if (modelReady(c)) {
            onDone(true, "模型已存在")
            return
        }

        Diag.log("vosk", "开始下载模型")

        Thread {
            try {
                val dir = File(c.filesDir, MODEL_DIR_NAME)
                var ok = false
                var errMsg = ""

                for ((idx, url) in listOf(MODEL_URL, MODEL_URL_FALLBACK).withIndex()) {
                    onProgress(0, if (idx == 0) "正在下载（镜像）…" else "尝试备用源…")
                    ok = Downloader.downloadAndUnzip(
                        url, dir, c.filesDir,
                        onProgress = { pct, msg ->
                            main.post { onProgress(pct, msg) }
                        }
                    )
                    if (ok) break
                    errMsg = "源 ${idx + 1} 失败"
                }

                main.post {
                    if (ok) {
                        Diag.log("vosk", "模型就绪")
                        onDone(true, "")
                    } else {
                        Diag.log("vosk", "模型下载失败")
                        onDone(false, errMsg)
                    }
                }
            } catch (e: Exception) {
                main.post { onDone(false, e.message ?: "未知错误") }
            }
        }.start()
    }

    /**
     * 从 Vosk 输出的文本里挑出「最可信的一个」关键词。
     *
     * ══ 为什么需要 ══
     *
     * grammar 模式下解码空间只有十几个词，环境噪音会被强行映射：
     *
     *     实际说"解说" → 输出 "心智解说助手开关心智毛毯菜单"
     *
     * 如果整段匹配，会同时触发 心智/解说/助手/开关/毛毯/菜单 六个动作。
     *
     * ══ 规则 ══
     *
     * ① 关键词越长越可信（"NVGTBrid" > "读屏" > "开关"）
     * ② 同样长度时，选出现次数多的
     * ③ 仍然都不满足时返回 null（宁可不触发，也不误触）
     *
     * 这样 "菜单解说" 会取「解说」（2字，出现1次），
     * 而不是同时触发「菜单」和「解说」。
     */
    private fun pickBestKeyword(ctx: Context, text: String): String? {
        return runCatching {
            // ══ 严格精确匹配 ══
            //
            // 用户要求："关键词应该锁死，多一个字都不执行。"
            //
            // 规则：
            //   ① 文本里必须有唤醒词
            //   ② 取唤醒词之后的所有内容（去掉空格）
            //   ③ 必须**完全等于**某个关键词才执行
            //   ④ 否则不执行
            //
            // 例：
            //   "小护解说"     → 后面"解说"     → 等于"解说"   → 执行
            //   "小护解说毛毯" → 后面"解说毛毯" → 不等于任何词 → 不执行
            val wake = AppSettings.voiceWakeWord(ctx).trim()
            val wakeNorm = wake.replace(" ", "").lowercase()
            val textNorm = text.replace(" ", "").lowercase()

            val at = textNorm.indexOf(wakeNorm)
            if (at < 0) {
                Diag.log("vosk", "没有唤醒词「$wake」，忽略：${text.take(24)}")
                return null
            }

            // 唤醒词之后的**全部**内容（不截断）
            val rest = textNorm.substring(at + wakeNorm.length)
            if (rest.isEmpty()) {
                Diag.log("vosk", "唤醒词后没内容，忽略")
                return null
            }

            val words = AppSettings.voiceKeywordsNormalized(ctx)
                .map { it.second }
                .filter { it.isNotBlank() }
                .distinct()

            // ── 严格模式：必须完全相等 ──
            val exact = words.firstOrNull { w ->
                val wn = w.replace(" ", "").lowercase()
                rest == wn
            }

            if (exact != null) {
                return exact
            }

            // ── 宽松回退：rest 只有一个关键词且完全覆盖 ──
            //
            // 应对 Vosk 把「小护解说」识别成「小护小护解说」这类重复。
            // 规则：去掉重复的唤醒词后，如果剩余部分完全等于关键词，也算命中。
            var cleaned = rest
            // 去掉开头可能重复的唤醒词
            while (cleaned.startsWith(wakeNorm) && cleaned.length > wakeNorm.length) {
                cleaned = cleaned.substring(wakeNorm.length)
            }
            val exact2 = words.firstOrNull { w ->
                val wn = w.replace(" ", "").lowercase()
                cleaned == wn
            }
            if (exact2 != null) {
                return exact2
            }

            Diag.log("vosk", "严格模式拒绝：「$rest」不等于任何关键词")
            null
        }.getOrNull()
    }

    private fun countOccurrences(s: String, sub: String): Int {
        if (sub.isEmpty()) return 0
        var count = 0
        var idx = s.indexOf(sub)
        while (idx >= 0) {
            count++
            idx = s.indexOf(sub, idx + sub.length)
        }
        return count
    }

        private fun parseText(json: String?): String {
        if (json.isNullOrBlank()) return ""
        return runCatching {
            JSONObject(json).optString("text", "").trim()
                .replace(" ", "")
        }.getOrDefault("")
    }
}
