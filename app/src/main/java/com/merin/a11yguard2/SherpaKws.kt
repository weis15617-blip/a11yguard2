package com.merin.a11yguard2

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import java.io.File

/**
 * 关键词检测（基于 sherpa-onnx KWS）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么用 sherpa-onnx 而不是 onnx-wakeword
 * ══════════════════════════════════════════════════════════════════
 *
 * onnx-wakeword 的问题：**每换一个唤醒词都要重新训练模型**（30 分钟/词），
 * 而且声学相近的词会互相误判（实测「毛毯」被识别成「豆包豆包」，置信度 0.99）。
 *
 * sherpa-onnx 的优势：
 *   · **关键词运行时指定** —— 改 keywords.txt 立即生效，不用训练
 *   · 想加几个词就加几个，体积不变
 *   · Zipformer2 transducer 架构，抗噪比 TCN 强
 *   · 官方中文模型（wenetspeech 语料训练）
 *
 * ══════════════════════════════════════════════════════════════════
 * 关键词格式（assets/kws/keywords.txt）
 * ══════════════════════════════════════════════════════════════════
 *
 *   拼音（空格分隔）@汉字
 *
 * 例：
 *   x iǎo h ù @小护
 *   l ai f u @来福
 *   n ǐ h ǎo d iàn n ǎo @你好电脑
 *
 * 拼音字母带声调（ǎ è ǐ ò ǖ 等），必须和 tokens.txt 里的 token 一致。
 *
 * ══════════════════════════════════════════════════════════════════
 * 模型（assets/kws/）
 * ══════════════════════════════════════════════════════════════════
 *
 *   encoder.int8.onnx    4.56 MB   int8 量化，epoch-99 充分收敛
 *   decoder.int8.onnx    0.17 MB
 *   joiner.int8.onnx     0.06 MB
 *   tokens.txt           131 个中文拼音 token
 *   keywords.txt         关键词（可随时改）
 *
 * 合计 4.79 MB（FP32 版需 12.5 MB，省 62%）
 *
 * 用的是**中文专用模型**（wenetspeech 语料，3.3M 参数），
 * 不是中英混合版——纯中文训练，识别更准，体积反而更小。
 */
object SherpaKws {

    private const val TAG = "kws"
    private const val SAMPLE_RATE = 16000
    private const val CHUNK_MS = 100

    /** assets 内的模型目录。 */
    private const val ASSET_DIR = "kws"

    /** 运行时解压到 files 的目录名。 */
    private const val WORK_DIR = "kws"

    @Volatile
    var listening = false
        private set

    /** 检测到关键词的回调。参数是汉字（如「小护」）。 */
    @Volatile
    var onDetected: ((String) -> Unit)? = null

    @Volatile
    var onState: ((String) -> Unit)? = null

    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var appCtx: Context? = null

    @Volatile
    var detectCount = 0
        private set

    @Volatile
    private var lastFireAt = 0L

    /** 同一关键词的冷却（2 秒）。 */
    private const val COOLDOWN_MS = 2000L

    /**
     * 准备模型（从 assets 解压到 files，首次需要几秒）。
     */
    fun ensureModel(ctx: Context): Boolean {
        val c = ctx.applicationContext
        appCtx = c
        val dir = File(c.filesDir, WORK_DIR)
        if (dir.isDirectory && File(dir, "encoder.int8.onnx").exists()) return true

        return runCatching {
            dir.mkdirs()
            val am = c.assets
            listOf(
                "encoder.int8.onnx",
                "decoder.onnx",
                "joiner.int8.onnx",
                "tokens.txt",
                "keywords.txt",
            ).forEach { name ->
                val target = File(dir, name)
                am.open("$ASSET_DIR/$name").use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
            }
            Diag.log(TAG, "模型解压完成: ${dir.absolutePath}")
            true
        }.getOrElse {
            Diag.log(TAG, "模型解压失败: ${it.message}")
            false
        }
    }

    /** 模型是否就绪。 */
    fun ready(ctx: Context): Boolean {
        val dir = File(ctx.applicationContext.filesDir, WORK_DIR)
        return dir.isDirectory && File(dir, "encoder.int8.onnx").exists() &&
            spotter != null
    }

    /**
     * 加载识别器。
     */
    /** 模型文件签名（大小+时间），变了要重建。 */
    private var modelSig: String = ""

    private fun computeSig(c: Context): String {
        val dir = java.io.File(c.filesDir, WORK_DIR)
        return runCatching {
            listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx",
                   "tokens.txt", "keywords.txt")
                .joinToString("|") { n ->
                    val f = java.io.File(dir, n)
                    "${f.name}:${f.length()}:${f.lastModified()}"
                }
        }.getOrDefault("")
    }

    fun load(ctx: Context): Boolean {
        val c0 = ctx.applicationContext
        val sig = computeSig(c0)

        if (spotter != null) {
            if (sig == modelSig) {
                Diag.log(TAG, "load: 实例有效，直接复用")
                return true
            }
            // 模型文件变了 → 重建
            Diag.log(TAG, "load: 模型文件已变化，重建实例")
            runCatching { stream?.release() }
            stream = null
            runCatching { spotter?.release() }
            spotter = null
        }
        Diag.log(TAG, "load: 开始加载")
        if (!ensureModel(ctx)) {
            Diag.log(TAG, "load: 模型解压失败")
            return false
        }
        Diag.log(TAG, "load: 模型文件就绪")

        val c = ctx.applicationContext
        val dir = File(c.filesDir, WORK_DIR)

        return runCatching {
            // 手工构造（不用 getKwsModelConfig，因为它写死了内部资源路径）
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(SAMPLE_RATE, 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        File(dir, "encoder.int8.onnx").absolutePath,
                        File(dir, "decoder.onnx").absolutePath,
                        File(dir, "joiner.int8.onnx").absolutePath,
                    ),
                    tokens = File(dir, "tokens.txt").absolutePath,
                    numThreads = 1,
                    modelType = "zipformer2",
                ),
                maxActivePaths = 8,
                // keywordsFile 保持实际路径（native 层要求非空）
                keywordsFile = File(dir, "keywords.txt").absolutePath,
                // 短词（2 个字）声学证据少，分数天然偏低。
                // score 提到 3.0 强力增强，threshold 降到 0.10 放宽命中。
                keywordsScore = 3.0f,
                keywordsThreshold = 0.10f,
                numTrailingBlanks = 1,
            )

            // ══ 关键：assetManager 必须传 null ══
            //
            // 错误原文：
            //   Please set assetManager to null when you load model
            //   files from the SD card
            //
            // 我们把模型解压到 files/ 用绝对路径，就不能再给 assetManager。
            // 两者只能选一个：
            //   · 模型在 assets → 传 assetManager + 相对路径
            //   · 模型在文件系统 → 传 null + 绝对路径
            // ══ 关键：createStream 必须传关键词 ══
            //
            // 官方示例（SherpaOnnxKws/MainActivity.kt）：
            //   keywords = keywords.replace("\n", "/")
            //   stream = kws.createStream(keywords)
            //
            // 踩过的坑：调用 createStream() 无参版本 → 没有任何关键词被加载，
            // isReady/decode 一直在跑但永远检测不到东西。
            //
            // 格式：多行关键词合并成一行，用 / 分隔
            val kwText = File(dir, "keywords.txt").readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("/")
            Diag.log(TAG, "关键词串（长度 ${kwText.length}）: $kwText")

            Diag.log(TAG, "load: 开始构造 KeywordSpotter…")
            val s = KeywordSpotter(assetManager = null, config = config)
            Diag.log(TAG, "load: KeywordSpotter 构造完成")
            spotter = s
            Diag.log(TAG, "load: 开始 createStream…")
            var newStream = runCatching { s.createStream(kwText) }.getOrNull()
            Diag.log(TAG, "load: createStream(kwText) ptr=${newStream?.ptr ?: -1L}")

            // 降级：传空串（用 config 里的 keywordsFile）
            if (newStream == null || newStream.ptr == 0L) {
                Diag.log(TAG, "load: 传词失败，降级为 keywordsFile")
                newStream = runCatching { s.createStream() }.getOrNull()
                Diag.log(TAG, "load: createStream() ptr=${newStream?.ptr ?: -1L}")
            }

            if (newStream == null || newStream.ptr == 0L) {
                Diag.log(TAG, "load: createStream 全部失败")
                return false
            }
            stream = newStream
            modelSig = sig
            Diag.log(TAG, "流已创建，关键词已加载")
            Diag.log(TAG, "识别器加载成功（sherpa-onnx KWS）")

            // 打印关键词列表
            runCatching {
                val kw = File(dir, "keywords.txt").readLines()
                    .mapNotNull { line ->
                        val i = line.indexOf('@')
                        if (i > 0) line.substring(i + 1).trim() else null
                    }
                Diag.log(TAG, "关键词: ${kw.joinToString(" / ")}")
            }
            true
        }.getOrElse {
            Diag.log(TAG, "加载失败: ${it.message}")
            false
        }
    }

    /**
     * 开始监听。
     */
    fun start(ctx: Context): Boolean {
        if (listening) return true
        val c = ctx.applicationContext
        if (!load(c)) return false

        return runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                Diag.log(TAG, "AudioRecord 初始化失败（minBuf=$minBuf）")
                return false
            }

            val chunkBytes = SAMPLE_RATE / 1000 * CHUNK_MS * 2
            val bufSize = maxOf(minBuf, chunkBytes * 8)

            val r = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                Diag.log(TAG, "AudioRecord 状态异常")
                runCatching { r.release() }
                return false
            }

            // 系统降噪
            runCatching {
                val sid = r.audioSessionId
                if (sid != 0 && android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    android.media.audiofx.NoiseSuppressor.create(sid)?.enabled = true
                    Diag.log(TAG, "噪声抑制已启用")
                }
                if (sid != 0 && android.media.audiofx.AutomaticGainControl.isAvailable()) {
                    android.media.audiofx.AutomaticGainControl.create(sid)?.enabled = true
                    Diag.log(TAG, "自动增益已启用")
                }
            }

            record = r
            r.startRecording()
            listening = true
            detectCount = 0

            thread = Thread({ loop() }, "sherpa-kws").apply {
                priority = Thread.NORM_PRIORITY
                start()
            }

            Diag.log(TAG, "开始监听（sherpa-onnx KWS）")
            onState?.invoke("listening")
            true
        }.getOrElse {
            Diag.log(TAG, "启动异常: ${it.message}")
            false
        }
    }

    /** 主循环。 */
    private fun loop() {
        val s = spotter ?: return
        val st = stream ?: return
        val r = record ?: return

        val chunkBytes = SAMPLE_RATE / 1000 * CHUNK_MS * 2
        val rawBuf = ByteArray(chunkBytes)
        val sampleBuf = FloatArray(chunkBytes / 2)

        var loopCount = 0
        var totalSamples = 0L
        var lastDiagAt = 0L

        try {
            while (listening) {
                val n = runCatching { r.read(rawBuf, 0, rawBuf.size) }.getOrDefault(0)
                if (n <= 0) {
                    Thread.sleep(50)
                    continue
                }
                loopCount++
                totalSamples += n / 2

                // 每 5 秒打一条诊断（确认循环活着 + 音频在流）
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastDiagAt >= 5000L) {
                    lastDiagAt = nowMs
                    val ms = totalSamples * 1000 / SAMPLE_RATE
                    Diag.log(TAG, "循环 $loopCount 次，累计 ${ms}ms 音频")
                }

                // 字节 → Float（范围 -1..1）
                val samples = n / 2
                for (k in 0 until samples) {
                    val v = ((rawBuf[k * 2 + 1].toInt() shl 8) or
                        (rawBuf[k * 2].toInt() and 0xFF)).toShort()
                    sampleBuf[k] = v / 32768.0f
                }

                // ══ 喂给解码器 ══
                //
                // 严重错误修正：acceptWaveform(float[], int)
                // 第二个参数是 **sampleRate**，不是样本数量！
                //
                // 原来传 samples（100 个样本），sherpa 以为采样率是 100 Hz，
                // 于是创建 100→16000 的重采样器，音频被完全破坏：
                //   Creating a resampler:
                //      in_sample_rate: 1600      ← 错
                //      output_sample_rate: 16000
                //
                // 正确：第二个参数固定传 SAMPLE_RATE（16000）。
                st.acceptWaveform(sampleBuf, SAMPLE_RATE)
                while (s.isReady(st)) {
                    s.decode(st)
                    val result = s.getResult(st)
                    if (result.keyword.isNotEmpty()) {
                        s.reset(st)
                        val now = System.currentTimeMillis()
                        if (now - lastFireAt >= COOLDOWN_MS) {
                            lastFireAt = now
                            detectCount++
                            val word = cleanKeyword(result.keyword)
                            Diag.log(
                                TAG,
                                "★检测到「$word」（原始: ${result.keyword}）",
                            )
                            onDetected?.invoke(word)
                            onState?.invoke("detected:$word")
                        }
                    } else {
                        break
                    }
                }
            }
        } catch (ie: InterruptedException) {
            Diag.log(TAG, "循环被中断")
        } catch (ex: Exception) {
            Diag.log(TAG, "循环异常: ${ex.message}")
        }
    }

    /**
     * 清理关键词（去掉 @ 后面的标记、空格）。
     *
     * sherpa 返回的可能是 "x iǎo h ù @小护" 或 "小护"，
     * 统一取 @ 后面的汉字。
     */
    private fun cleanKeyword(raw: String): String {
        val i = raw.indexOf('@')
        return if (i >= 0) raw.substring(i + 1).trim() else raw.trim()
    }

    // ══════════════════════════════════════════════════════════════
    // 关键词管理（运行时自定义）
    // ══════════════════════════════════════════════════════════════

    /**
     * 首次启动自动配一个可用关键词。
     *
     * 背景：不能把服务组件名硬编码进 assets（每台设备服务不同），
     * 但用户装完就该能用。
     *
     * 做法：如果还没有配关键词，就取第一个已开启的无障碍服务，
     * 用它的名字作为关键词。
     *
     * @return 是否做了初始化
     */
    fun ensureDefaultKeyword(ctx: Context): Boolean {
        val c = ctx.applicationContext

        // ══ 有配置：确保 keywords.txt 和配置一致 ══
        val items = AppSettings.wakeWordItems(c)
        if (items.isNotEmpty()) {
            val enabled = items.filter { it.enabled }.map { it.word }
            if (enabled.isNotEmpty()) {
                val current = runCatching {
                    java.io.File(java.io.File(c.filesDir, WORK_DIR), "keywords.txt")
                        .readLines()
                        .mapNotNull { line ->
                            val at = line.indexOf('@')
                            if (at > 0) line.substring(at + 1).trim() else null
                        }
                        .filter { it.isNotEmpty() }
                }.getOrDefault(emptyList())

                if (current != enabled) {
                    Diag.log(TAG, "同步关键词文件: $current -> $enabled")
                    // 直接写文件（不走 saveKeywords，避免 reload 递归）
                    val ok = runCatching {
                        val table = runCatching {
                            val json = c.assets.open("$ASSET_DIR/pinyin.json")
                                .bufferedReader().use { it.readText() }
                            val obj = org.json.JSONObject(json)
                            val map = HashMap<String, String>()
                            obj.keys().forEach { k -> map[k] = obj.getString(k) }
                            map
                        }.getOrDefault(emptyMap())

                        val lines = ArrayList<String>()
                        for (w in enabled) {
                            val sb = StringBuilder()
                            var bad = false
                            for (ch in w) {
                                val py = table[ch.toString()]
                                if (py == null) {
                                    bad = true
                                    break
                                }
                                sb.append(py).append(" ")
                            }
                            if (!bad) lines.add("${sb.toString().trim()} @$w")
                        }
                        if (lines.isEmpty()) {
                            Diag.log(TAG, "同步失败：没有能编码的词")
                            false
                        } else {
                            val dir = java.io.File(c.filesDir, WORK_DIR)
                            dir.mkdirs()
                            java.io.File(dir, "keywords.txt")
                                .writeText(lines.joinToString("\n") + "\n")
                            Diag.log(TAG, "同步完成（${lines.size} 个启用）")
                            true
                        }
                    }.getOrElse {
                        Diag.log(TAG, "同步异常: ${it.message}")
                        false
                    }
                    return ok
                }
            }
            return false
        }

        return runCatching {
            // 找已开启的无障碍服务，优先级：
            //   ① 第三方读屏（解说/天坦/TalkBack 等）
            //   ② 其他第三方服务
            //   ③ 自己的服务（最后）
            val all = SvcRepo.all(c).filter { it.enabled }
            val mine = c.packageName

            val first = all.firstOrNull { it.pkg != mine && isScreenReader(it.pkg) }
                ?: all.firstOrNull { it.pkg != mine }
                ?: all.firstOrNull()
                ?: return false

            // ══ 生成好念的关键词 ══
            //
            // 服务名通常像「解说辅助」「天坦读屏」「无障碍守护」，
            // 去掉噪音词后可能还是很长（「解说辅助」）。
            //
            // 规则：
            //   ① 优先取前 2-3 个字（「解说辅助」→「解说」）
            //   ② 如果前几个字是通用词（无障碍/辅助/读屏），换用后面的
            //   ③ 最长 4 个字，保证好念
            val raw = first.label
            val cleaned = raw
                .replace("无障碍", "")
                .replace("辅助", "")
                .replace("服务", "")
                .replace("读屏", "")
                .replace("（", "").replace("）", "")
                .replace("(", "").replace(")", "")
                .trim()

            val word = when {
                cleaned.length in 2..4 -> cleaned
                cleaned.length > 4 -> cleaned.take(2)
                cleaned.length == 1 -> cleaned + "啊"
                else -> raw.take(2)
            }

            // 写关键词文件
            Diag.log(TAG, "首次初始化：关键词「$word」→ ${first.comp}")

            // 直接构造一行（拼音等 saveKeywords 处理）
            // 但 saveKeywords 会重建识别器，这里先只写文件
            val table = runCatching {
                val json = c.assets.open("$ASSET_DIR/pinyin.json")
                    .bufferedReader().use { it.readText() }
                val obj = org.json.JSONObject(json)
                val map = HashMap<String, String>()
                obj.keys().forEach { k -> map[k] = obj.getString(k) }
                map
            }.getOrDefault(emptyMap())

            val sb = StringBuilder()
            val missing = ArrayList<String>()
            for (ch in word) {
                val py = table[ch.toString()]
                if (py == null) missing.add(ch.toString()) else sb.append(py).append(" ")
            }
            if (missing.isNotEmpty()) {
                Diag.log(TAG, "初始化跳过：这些字没拼音 ${missing.joinToString("")}")
                return false
            }

            // 确保目录存在
            val dir = java.io.File(c.filesDir, WORK_DIR)
            dir.mkdirs()
            java.io.File(dir, "keywords.txt")
                .writeText("${sb.toString().trim()} @$word\n")

            // 写映射
            AppSettings.setWakeWordMap(c, listOf(word to first.comp))

            Diag.log(TAG, "首次初始化完成：说「$word」即可切换 ${first.label}")
            true
        }.getOrElse {
            Diag.log(TAG, "初始化失败: ${it.message}")
            false
        }
    }

        /** 常见读屏服务的包名关键词。 */
    private fun isScreenReader(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("talkman") || p.contains("talkback") ||
            p.contains("tback") || p.contains("soundback") ||
            p.contains("selecttospeak") || p.contains("nvgt") ||
            p.contains("sandfly") || p.contains("talkforward") ||
            p.contains("lmdbk") || p.contains("screenreader")
    }

        /** 关键词文件路径。 */
    private fun keywordsFile(c: Context): java.io.File =
        java.io.File(c.applicationContext.filesDir, "$WORK_DIR/keywords.txt")

    /**
     * 读取当前关键词（汉字列表）。
     */
    fun readKeywords(ctx: Context): List<String> {
        return runCatching {
            keywordsFile(ctx).readLines()
                .mapNotNull { line ->
                    val at = line.indexOf('@')
                    if (at > 0) line.substring(at + 1).trim() else null
                }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    /**
     * 读取原始行（拼音 @汉字）。
     */
    fun readRawLines(ctx: Context): List<String> {
        return runCatching {
            keywordsFile(ctx).readLines().filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /**
     * 保存关键词（汉字列表）。
     *
     * 拼音从 pinyin.json 自动查表；查不到返回 null 并说明缺哪个字。
     *
     * @return null 表示成功，非 null 是错误信息
     */
    fun saveKeywords(ctx: Context, words: List<String>): String? {
        // ══ 先去重（同一关键词只保留第一个）══
        //
        // 踩过的坑：界面上加了两行「小护解说」→ 关键词串变成
        //   "@小护解说/@小护解说"
        // KWS 对这种重复词处理异常，整个识别器可能失效。
        val deduped = words.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (deduped.isEmpty()) return "没有有效关键词"

        // 只写启用的（words 已由调用方过滤）
        val c = ctx.applicationContext

        // 读拼音表
        val table = runCatching {
            val json = c.assets.open("$ASSET_DIR/pinyin.json")
                .bufferedReader().use { it.readText() }
            val obj = org.json.JSONObject(json)
            val map = HashMap<String, String>()
            obj.keys().forEach { k -> map[k] = obj.getString(k) }
            map
        }.getOrElse {
            return "拼音表读取失败：${it.message}"
        }

        val lines = ArrayList<String>()
        for (w in deduped) {
            val word = w.trim()
            if (word.isEmpty()) continue

            val sb = StringBuilder()
            val missing = ArrayList<String>()
            for (ch in word) {
                val py = table[ch.toString()]
                if (py == null) missing.add(ch.toString()) else sb.append(py).append(" ")
            }
            if (missing.isNotEmpty()) {
                return "这些字没有拼音数据：${missing.joinToString("")}\n" +
                    "请换用常用字，或手动编辑关键词文件。"
            }
            lines.add("${sb.toString().trim()} @$word")
        }

        if (lines.isEmpty()) return "至少要有一个关键词"

        return runCatching {
            keywordsFile(c).writeText(lines.joinToString("\n") + "\n")
            Diag.log(TAG, "已保存 ${lines.size} 个关键词")
            // 重建识别器
            reload(c)
            null
        }.getOrElse {
            "保存失败：${it.message}"
        }
    }

    /**
     * 重建识别器（关键词变了之后调用）。
     */
    fun reload(ctx: Context): Boolean {
        val c = ctx.applicationContext
        val wasListening = listening
        if (wasListening) stop()

        runCatching { stream?.release() }
        stream = null
        runCatching { spotter?.release() }
        spotter = null

        val ok = load(c)
        Diag.log(TAG, "重建识别器: $ok")
        if (ok && wasListening) start(c)
        return ok
    }

    /** 停止监听。 */
    fun stop() {
        listening = false
        thread?.interrupt()
        thread = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        Diag.log(TAG, "停止监听（检测 $detectCount 次）")
        onState?.invoke("stopped")
    }

    /** 释放。 */
    fun release() {
        stop()
        runCatching { stream?.release() }
        stream = null
        runCatching { spotter?.release() }
        spotter = null
        Diag.log(TAG, "识别器已释放")
    }
}
