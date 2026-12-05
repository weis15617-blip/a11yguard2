package com.merin.a11yguard2

import android.content.Context
import android.content.SharedPreferences

/**
 * 手势 / 音量键 / 保活参数的统一读写入口。
 *
 * 键名与旧版 com.merin.a11ytool（7.3.0）完全一致：
 * volup_target / voldown_target / trigger_window_ms / gen_vib /
 * lock_action / unlock_action / repair_interval / fast_guard / stats_notify / only_user_apps
 * 默认值同样照旧版代码（KeyService$Companion.get*、MainActivity renderKeys）。
 */
object AppSettings {

    // ══════════════════ 语音控制 ══════════════════

    /**
     * 「助手界面触发」开关。
     *
     * 开启后，本服务会读取语音助手界面上的文字，匹配关键词后执行动作。
     * 这是国内环境下最实用的方案 —— 不需要识别器可用，只要你手机的
     * 语音助手能正常用。
     */
    fun assistantBridgeOn(ctx: Context): Boolean =
        p(ctx).getBoolean("assistant_bridge_on", true)

    fun setAssistantBridgeOn(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("assistant_bridge_on", on).apply()
    }

    /**
     * 监听的助手包名（换行分隔，用户可改）。空 = 用动态扫描结果。
     *
     * 动态扫描会查本机真正响应 ACTION_ASSIST / ACTION_VOICE_COMMAND 的应用，
     * 再补上已知包名表。这样不用猜厂商包名，换机型也能用。
     */
    fun assistantPkgsRaw(ctx: Context): String {
        val saved = p(ctx).getString("assistant_pkgs", "").orEmpty()
        if (saved.isNotEmpty()) return saved
        return runCatching {
            AssistantBridge.discoverAssistantPkgs(ctx).joinToString("\n")
        }.getOrElse {
            AssistantBridge.KNOWN_ASSISTANT_PKGS.joinToString("\n")
        }
    }

    // ══════════ 助手显示名（别名）══════════
    //
    // 用户要求「修改标签、修改名称」。
    // 存成 "包名=显示名" 的多行文本，简单可靠。

    /** 取所有别名映射。 */
    fun assistantAliases(ctx: Context): Map<String, String> {
        val raw = p(ctx).getString("assistant_aliases", "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        return raw.lines().mapNotNull { line ->
            val s = line.trim()
            if (!s.contains('=')) return@mapNotNull null
            val k = s.substringBefore('=').trim()
            val v = s.substringAfter('=').trim()
            if (k.isEmpty() || v.isEmpty()) null else k to v
        }.toMap()
    }

    /** 设置某个包的显示名（传空字符串 = 删除别名）。 */
    fun setAssistantAlias(ctx: Context, pkg: String, name: String) {
        val cur = assistantAliases(ctx).toMutableMap()
        if (name.isBlank()) cur.remove(pkg) else cur[pkg] = name.trim()
        val raw = cur.entries.joinToString("\n") { "${it.key}=${it.value}" }
        p(ctx).edit().putString("assistant_aliases", raw).commit()
    }

        fun setAssistantPkgsRaw(ctx: Context, raw: String) {
        p(ctx).edit().putString("assistant_pkgs", raw).commit()
    }

    fun assistantPkgs(ctx: Context): List<String> =
        assistantPkgsRaw(ctx).lines().map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * 指定的语音识别器组件（形如 `pkg/pkg.Class`）。空 = 用系统默认。
     *
     * 为什么允许手选：不同识别器差异极大 ——
     *   · Google TTS 的识别器需要联网，国内常报 onError 11
     *   · 厂商自带识别器多数离线可用
     *   · 有的识别器只支持特定语言
     * 不提供切换的话，默认那个不能用就等于功能废了。
     */
    fun voiceRecognizer(ctx: Context): String =
        p(ctx).getString("voice_recognizer", "").orEmpty()

    fun setVoiceRecognizer(ctx: Context, comp: String) {
        p(ctx).edit().putString("voice_recognizer", comp.trim()).apply()
    }


    /**
     * 语音关键词表。格式：「关键词|动作」每行一条。
     *
     * 动作格式与 Triggers.runAction 一致：
     *   com.pkg/com.pkg.Service    切换该服务
     *   ensure:com.pkg/...         确保开启
     *   master                     切换守护服务
     *
     * 存成单个字符串而不是 Set/Map，是为了**保持顺序**：
     * 匹配时长关键词优先，否则「解说」会抢在「开启解说」之前命中。
     */

    /**
     * 关键词格式版本。
     *
     * 1 = 旧的「开启/打开/关闭/关掉」（4 个动词）
     * 2 = 新的「启动/停止」（2 个动词）+ 服务名截 2 字
     */
    private const val KEYWORDS_VERSION = 7

    /**
     * 迁移旧格式关键词到新格式。
     *
     * 只在版本号不匹配时执行一次。
     *
     * 旧：开启解说Max / 打开解说Max / 关闭解说Max / 关掉解说Max
     * 新：启动解说 / 停止解说
     */
    private fun migrateKeywordsIfNeeded(ctx: Context) {
        val sp = p(ctx)
        val ver = sp.getInt("voice_keywords_version", 1)
        if (ver >= KEYWORDS_VERSION) return

        // ── 用户改过就别自动迁移 ──
        //
        // 踩过的坑：用户手动改了关键词，但版本号写入失败（apply 异步 +
        // 进程被杀），下次启动又触发迁移 → 用户的修改被清空重生成覆盖。
        //
        // 现在：只要用户主动保存过，就只升版本号，不动内容。
        val userEdited = sp.getBoolean("voice_keywords_user_edited", false)
        if (userEdited) {
            sp.edit().putInt("voice_keywords_version", KEYWORDS_VERSION).commit()
            Diag.log("voice", "用户已手动编辑过关键词 → 跳过自动迁移")
            return
        }

        val raw = sp.getString("voice_keywords", "").orEmpty()
        // 版本号用 commit 同步写，避免"迁移了但版本号没落盘"导致反复迁移
        sp.edit().putInt("voice_keywords_version", KEYWORDS_VERSION).commit()
        if (raw.isBlank()) return

        // ── v7 迁移：清空重生成，确保动作用 toggle ──
        //
        // 踩过的坑：v6 生成的存储里是
        //     解说|off:com.nirenr.talkman/...TalkManAccessibilityService
        // 动作固定 off（只关不开），所以「关闭后说解说无法开启」。
        //
        // 正确格式是裸组件名（toggle 语义）：
        //     解说|com.nirenr.talkman/...TalkManAccessibilityService
        //
        // 现在清空重生成，生成代码用的就是裸组件名。
        sp.edit().putString("voice_keywords", "").commit()

        val generated = generateKeywordsForInstalledServices(ctx)
        if (generated.isNotEmpty()) {
            sp.edit().putString("voice_keywords", generated).apply()
        }
        Diag.log(
            "voice",
            "关键词已重新生成 v7（toggle 语义）：${raw.lines().size} 行 → ${generated.lines().size} 行"
        )
    }

    fun voiceKeywordsRaw(ctx: Context): String {
        migrateKeywordsIfNeeded(ctx)
        val saved = p(ctx).getString("voice_keywords", "").orEmpty()
        if (saved.isNotEmpty()) return saved

        // 首次使用：为手机里每个无障碍服务自动生成关键词，并落盘。
        //
        // 不在这里直接返回生成结果，而是写入 SharedPreferences ——
        // 否则用户手动删掉不想要的条目后，下次读取又会重新生成。
        val generated = generateKeywordsForInstalledServices(ctx)
        if (generated.isNotEmpty()) {
            p(ctx).edit().putString("voice_keywords", generated).apply()
            Diag.log("voice", "已为 ${generated.lines().size / 2} 个服务自动生成关键词")
            return generated
        }
        return DEFAULT_VOICE_KEYWORDS
    }

    /**
     * 为手机里所有无障碍服务生成「开启X / 关闭X」关键词。
     *
     * 命名优先级：
     *   1. 用户起的别名（aliasOf）—— 短中文名最好喊
     *   2. 服务自带的 label —— 通常已经是中文（如"解说Max"）
     *   3. 包名最后一段 —— 英文名兜底，用户之后可自己改成中文
     *
     * 每个服务两条：
     *   开启X | ensure:<comp>     （只开不关，更安全）
     *   关闭X | <comp>            （切换语义，当前是开就会关）
     */
    private fun generateKeywordsForInstalledServices(ctx: Context): String {
        // ── 只给「已启用的服务」生成关键词 ──
        //
        // 踩过的坑：同一个包 com.nirenr.talkman 里有两个服务
        //   TalkManAccessibilityService（label "解说Max"，用户真正启用的）
        //   TalkBackService            （label "解说辅助服务"，不启用）
        // 两个都截成 2 字后都是「解说」，先遍历到的占住名字，
        // 结果用户说「解说」切到了那个没启用的服务 → 无效。
        //
        // 现在只处理已启用的服务：
        //   · 用户要控制的就是他启用的那些
        //   · 名字冲突自然消失
        //   · 想控制未启用的服务，先在系统设置里启用它
        val allRows: List<SvcRow> = runCatching { SvcRepo.all(ctx) }
            .getOrDefault(emptyList<SvcRow>())
            .filter { row -> row.comp.isNotEmpty() }
        // ── 生成范围 ──
        //
        // 三档：
        //   ① 已启用的服务（用户当前在用，最优先）
        //   ② 读屏软件（即使未启用也给关键词 —— 用户可能刚要启用它，
        //      实测天坦读屏就是这种情况：装着但没启用，列表里就消失了）
        //   ③ 其他未启用的服务不生成（避免几百条噪音）
        val enabledRows = allRows.filter { it.enabled }
        val readerRows = allRows.filter { row ->
            AssistantBridge.isScreenReader(row.pkg) && !row.enabled
        }
        val rows = (enabledRows + readerRows).ifEmpty { allRows }
        if (rows.isEmpty()) return ""

        val sb = StringBuilder()
        val used = mutableSetOf<String>()
        var skipped = 0

        rows.forEach { row ->
            val raw = aliasOf(ctx, row.comp, "").ifEmpty { row.label }
            if (raw.isEmpty()) {
                skipped++
                return@forEach
            }

            // 每个服务生成多种名字变体，覆盖用户的真实说法。
            //
            // 实测问题：服务名叫「解说Max」，只生成「开启解说Max」时，
            // 用户说「开启解说」完全匹配不到 —— 少了 "Max"。
            //
            // 变体策略：
            //   1. 清洗后的全名（解说Max）
            //   2. 去掉版本尾缀（解说）—— Max/Pro/Plus/HD/+/2 等
            //   3. 去掉常见修饰前缀（解说）—— "无障碍"、"系统"
            val full = cleanServiceName(raw)
            if (full.isEmpty()) {
                skipped++
                return@forEach
            }

            val variants = LinkedHashSet<String>()
            variants.add(full)
            stripVersionSuffix(full)?.let { variants.add(it) }
            stripCommonPrefix(full)?.let { variants.add(it) }

            val comp = SvcRepo.normalize(row.comp)

            variants.forEach { variant ->
                if (variant.isEmpty()) return@forEach
                // ── 名字去重策略（关键修复）──
                //
                // 实测问题：「解说」被绑到了
                //   com.nirenr.talkman/com.google.android.marvin.talkback.TalkBackService
                // 而真正要控制的是
                //   com.nirenr.talkman/com.nirenr.talkman.TalkManAccessibilityService
                //
                // 原来撞名时加 2/3 后缀，结果表里是「解说 / 解说2 / 解说3」，
                // 用户说「解说」永远对不上真正启用的那个服务。
                //
                // 现在：名字被占就跳过，不加后缀。
                //      配合「已启用服务优先排序」，正确的服务会先占住名字。
                val name = shortenServiceName(variant)
                if (name.isEmpty()) return@forEach
                if (used.contains(name)) {
                    return@forEach   // 名字已被占用（更重要的服务占的）→ 跳过
                }
                used.add(name)

                // ── 只生成一条，用 Toggle 语义 ──
                //
                // 用户实测反馈：说「开启解说」没反应、说「启动解说」也没反应，
                // 只有某些词碰巧能用。原因是关键词表里有 N 个变体，
                // 用户说的词不在表里就不匹配。
                //
                // 新方案：**只匹配服务名的 2 个字**，动作用 Toggle。
                //
                //   说「解说」        → 命中
                //   说「启动解说」    → 命中（包含"解说"）
                //   说「开启解说」    → 命中
                //   说「关闭解说」    → 命中
                //   说「巴拉巴拉解说」→ 命中
                //
                //   开着就关，关着就开 —— 不需要区分"启动"还是"停止"。
                //
                // 这样关键词表从 4 条/服务降到 1 条，且任何说法都有效。
                sb.append(name).append('|').append(comp).append('\n')
            }
        }

        if (skipped > 0) {
            Diag.log("voice", "跳过 $skipped 个无名称服务")
        }
        return sb.toString().trimEnd()
    }

    /**
     * 英文服务名的中文别名。
     *
     * 中文语音识别对英文单词很不友好：
     *   "TalkBack" → "淘宝"、"透可巴克"
     *   "SandFly"  → 基本识别不出来
     *
     * 给它一个简短的中文别名，识别率高得多。
     */
    private val EN_ALIAS = mapOf(
        "talkback" to "读屏",
        "talkman" to "解说",
        "sandfly" to "沙蝇",
        "backtalk" to "回话",
        "selecttospeak" to "随选",
        "gkd" to "搞快点",
        "voiceback" to "语音",
        "viewtalk" to "看图",
        "switchaccess" to "开关",
        "brailleime" to "盲文",
        "handwriting" to "手写"
    )

    /**
     * 把英文服务名映射成中文别名。
     *
     * 找不到映射时返回 null（保留原名）。
     */
    private fun chineseAliasFor(s: String): String? {
        if (s.isEmpty()) return null
        val lower = s.lowercase()
        // 精确或包含匹配
        EN_ALIAS.forEach { (k, v) ->
            if (lower.contains(k)) return v
        }
        return null
    }

        /**
     * 把服务名截短到「方便喊」的程度。
     *
     * 规则：
     *   · 纯中文名 → 截到 2 个字（"解说Max" 已经过清洗，这里是 "解说"）
     *   · 中英混合 → 保留中文部分，截 2 字
     *   · 纯英文名 → 保留原样（"TalkBack" 截成 "Ta" 没法喊）
     *
     * 为什么 2 字：用户实测「启动解说」比「启动解说Max」好识别。
     * 但截短会撞名，撞了由调用方加数字后缀。
     */
    private fun shortenServiceName(s: String): String {
        if (s.isEmpty()) return s

        // 英文名优先映射成中文别名（中文语音识别准确率高得多）
        chineseAliasFor(s)?.let { return it }

        // 先去掉「无障碍」前缀 —— 截前 2 字会把「无障碍守护」变成「无障」，
        // 喊出来不知所云。去掉前缀后是「守护」，反而通顺。
        var work = s.removePrefix("无障碍").trim()
        if (work.isEmpty()) work = s

        // 只统计中文字符
        val chinese = work.filter { it.code in 0x4E00..0x9FFF }
        if (chinese.isEmpty()) return s          // 纯英文/数字，原样返回

        return if (chinese.length <= 2) chinese else chinese.substring(0, 2)
    }

        /**
     * 去掉版本尾缀，得到更短的名字。
     *
     * 「解说Max」→「解说」，「TalkBack 2」→「TalkBack」
     * 用户口头上很少带版本号。
     */
    private fun stripVersionSuffix(s: String): String? {
        val suffixes = listOf(
            "Max", "MAX", "max", "Pro", "PRO", "pro",
            "Plus", "PLUS", "plus", "HD", "Ultra", "Lite",
            "+", "＋", " 2", " 3", "2", "3"
        )
        for (suf in suffixes) {
            if (s.endsWith(suf) && s.length > suf.length + 1) {
                val r = s.removeSuffix(suf).trim()
                if (r.isNotEmpty() && r != s) return r
            }
        }
        return null
    }

    /** 去掉常见修饰前缀（「无障碍守护」→「守护」）。 */
    private fun stripCommonPrefix(s: String): String? {
        val prefixes = listOf("无障碍", "系统")
        for (pre in prefixes) {
            if (s.startsWith(pre) && s.length > pre.length + 1) {
                val r = s.removePrefix(pre).trim()
                if (r.isNotEmpty() && r != s) return r
            }
        }
        return null
    }

    /**
     * 清洗服务名，让它能被人喊出来。
     *
     * 原始 label 常见形态：
     *   "GKD伴生服务（请勿手动开启）"      → "GKD伴生服务"
     *   "无障碍守护·点按代理"              → "点按代理"
     *   "解说辅助服务"                     → "解说辅助服务"
     *   "Car+车联"                        → "车联"
     *   "AI写作"                          → "AI写作"
     */
    private fun cleanServiceName(raw: String): String {
        var s = raw.trim()

        // 1. 去掉括号内容（全角 + 半角）
        s = s.replace(Regex("[（(][^）)]*[）)]"), "")

        // 2. 去掉常见的系统提示词
        listOf("伴生服务", "请勿手动开启", "请勿开启", "系统服务", "占位", "placeholder")
            .forEach { s = s.replace(it, "", ignoreCase = true) }

        // 3. "·" 之后是修饰，取主体
        if (s.contains('·')) {
            val parts = s.split('·').filter { it.isNotBlank() }
            // 取最后一个有中文的部分（"无障碍守护·点按代理" → "点按代理"）
            s = parts.lastOrNull { p -> p.any { it.code in 0x4E00..0x9FFF } } ?: parts.last()
        }

        // 4. 去掉特殊符号和空白
        s = s.replace(" ", "").replace("|", "")
        s = s.replace(Regex("""[+ /\[\]{}<>#@!$%^&*_=~`｜、，,。.]"""), "")

        // 5. 太长就截断（语音识别对小段落更准）
        if (s.length > 8) s = s.take(8)

        return s.trim()
    }

    /**
     * 唤醒词（魔法词）。
     *
     * 空字符串 = 不需要前缀，直接说口令就触发。
     * 非空 = 必须先说这个词，后面的口令才生效。
     *
     * 用途：
     *   · 避免日常对话里出现"启动"就误触发
     *   · 多人/多设备区分
     *   · 固定短词的语音识别准确率高，能帮带出后面的关键词
     */
    /**
     * 前置唤醒词。
     *
     * 强制启用 —— 用户要求"必须要加前置关键词，要不然很容易被误启动"。
     *
     * 默认「小护」，可以说「小护解说」才触发。
     * 用户可以在界面里改成别的词（如「小金」「大黄」），但不能关闭。
     */
    fun voiceWakeWord(ctx: Context): String {
        val v = p(ctx).getString("voice_wake_word", "").orEmpty().trim()
        return v.ifEmpty { DEFAULT_WAKE_WORD }
    }

    /** 唤醒词默认值。 */
    const val DEFAULT_WAKE_WORD = "小护"

    // ══════════ 口令单条启用/禁用 ══════════
    //
    // 存在单独的 key 里，不动原有的 "关键词|动作" 格式，
    // 这样旧配置完全兼容（旧配置没有这个 key = 全部启用）。

    /** 被用户关掉的口令集合（存关键词文本，不含动作部分）。 */
    fun disabledPhrases(ctx: Context): Set<String> =
        p(ctx).getStringSet("voice_keywords_disabled", emptySet())
            ?.toSet().orEmpty()

    /** 某条口令是否启用（默认启用）。 */
    fun isPhraseEnabled(ctx: Context, phrase: String): Boolean =
        phrase !in disabledPhrases(ctx)

    /** 设置某条口令的启用状态。 */
    fun setPhraseEnabled(ctx: Context, phrase: String, enabled: Boolean) {
        val cur = disabledPhrases(ctx).toMutableSet()
        if (enabled) cur.remove(phrase) else cur.add(phrase)
        p(ctx).edit().putStringSet("voice_keywords_disabled", cur).commit()
    }

    /** 全部启用。 */
    fun enableAllPhrases(ctx: Context) {
        p(ctx).edit().putStringSet("voice_keywords_disabled", emptySet()).apply()
    }

    // ══════════ 魔法词开关 ══════════

    /** 魔法词是否启用（默认关）。 */
    fun voiceWakeEnabled(ctx: Context): Boolean =
        // 强制启用：必须说"唤醒词+关键词"才触发，防止误启动。
        // 用户要求："关键词必须要加前置关键词，要不然很容易被误启动。"
        true

    fun setVoiceWakeEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("voice_wake_enabled", on).commit()
    }

        fun setVoiceWakeWord(ctx: Context, w: String) {
        p(ctx).edit().putString("voice_wake_word", w.trim()).commit()
    }

    fun setVoiceKeywordsRaw(ctx: Context, raw: String) {
        // ⚠️ 必须用 commit() 而不是 apply()
        //
        // apply() 异步写盘，进程被杀就丢。用户反馈"改完关键词启动语音助手
        // 就停止运行，再进去发现没保存"——就是写盘没完成进程就没了。
        //
        // commit() 同步写盘（几毫秒），保证保存立即生效。
        p(ctx).edit()
            .putString("voice_keywords", raw)
            .putBoolean("voice_keywords_user_edited", true)   // 标记用户改过
            .putLong("voice_keywords_saved_at", System.currentTimeMillis())
            .commit()
    }

    /**
     * 解析后的关键词缓存。
     *
     * 为什么必须缓存：192 条关键词，每次解析要做 192 次 trim/split，
     * 匹配时还要对每条做 replace+lowercase（约 400 次字符串操作）。
     * 而 onAccessibilityEvent 每秒被调几十次 —— 这是"语音不流畅"的原因之一。
     *
     * 缓存的是「(归一化关键词, 原始关键词, 动作)」三元组，
     * 归一化好的字符串直接用于 contains 判断。
     */
    @Volatile
    private var kwCache: List<Triple<String, String, String>>? = null

    @Volatile
    private var kwCacheSig: String? = null

    /** 取归一化好的关键词表（带缓存）。 */
    // ══════════ 唤醒词 → 服务 映射 ══════════
    //
    // 与 voice_keywords 的区别：
    //   voice_keywords = 语音命令（说「解说」→ 切换解说）
    //   voice_kw_map   = 唤醒词（说「小护」→ 切换解说）
    //
    // 关键词映射（语音模块已删除，此处保留数据结构供备份兼容）。
    //
    // 存储格式（每行一条）：
    //   小护|com.nirenr.talkman/com.nirenr.talkman.TalkManAccessibilityService

    /**
     * 一条关键词配置。
     *
     * @param word    关键词文字（可改）
     * @param comp    绑定的无障碍服务组件
     * @param enabled 是否启用（关闭后不参与识别，但配置保留）
     */
    data class KwItem(val word: String, val comp: String, val enabled: Boolean = true)

    /**
     * 读取关键词配置。
     *
     * 存储格式（每行）：
     *   word|comp|1    启用
     *   word|comp|0    关闭
     *   word|comp      旧格式，视为启用
     */
    fun wakeWordItems(ctx: Context): List<KwItem> {
        val raw = p(ctx).getString("voice_kw_map", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            val s = line.trim()
            if (s.isEmpty()) return@mapNotNull null
            val parts = s.split('|')
            if (parts.size < 2) return@mapNotNull null
            val w = parts[0].trim()
            val c = parts[1].trim()
            if (w.isEmpty() || c.isEmpty()) return@mapNotNull null
            val enabled = if (parts.size >= 3) parts[2].trim() != "0" else true
            KwItem(w, c, enabled)
        }
    }

    /** 保存关键词配置。 */
    fun setWakeWordItems(ctx: Context, items: List<KwItem>) {
        val raw = items
            .filter { it.word.isNotBlank() && it.comp.isNotBlank() }
            .joinToString("\n") {
                "${it.word.trim()}|${it.comp.trim()}|${if (it.enabled) "1" else "0"}"
            }
        p(ctx).edit().putString("voice_kw_map", raw).commit()
    }

    /** 兼容旧接口：只取启用的词 → 组件。 */
    fun wakeWordMap(ctx: Context): List<Pair<String, String>> =
        wakeWordItems(ctx).filter { it.enabled }.map { it.word to it.comp }

    /** 兼容旧接口：保存（全部视为启用）。 */
    fun setWakeWordMap(ctx: Context, items: List<Pair<String, String>>) {
        setWakeWordItems(ctx, items.map { KwItem(it.first, it.second, true) })
    }

    /** 按唤醒词查对应组件列表（一个词可对应多个服务）。 */
    fun wakeWordTargets(ctx: Context, word: String): List<String> {
        val w = word.trim()
        val raw = wakeWordMap(ctx).firstOrNull { it.first == w }?.second ?: return emptyList()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

        fun voiceKeywordsNormalized(ctx: Context): List<Triple<String, String, String>> {
        val raw = voiceKeywordsRaw(ctx)
        val c = kwCache
        if (c != null && kwCacheSig == raw) return c

        // 去重：同一个关键词只保留第一条
        //
        // 踩过的坑：重复点「✎ 改名」会追加重复条目
        //   毛毯|com.android.tback/...
        //   毛毯|com.android.tback/...   ← 完全一样
        // 虽然不影响匹配（第一条命中就返回），但列表里看着乱，
        // 而且用户删了一条另一条还在。
        val seen = HashSet<String>()
        val fresh = raw.lines().mapNotNull { line ->
            val s = line.trim()
            if (s.isEmpty() || !s.contains('|')) return@mapNotNull null
            val k = s.substringBefore('|').trim()
            val v = s.substringAfter('|').trim()
            if (k.isEmpty() || v.isEmpty()) return@mapNotNull null
            val norm = k.replace(" ", "").lowercase()
            if (!seen.add(norm)) return@mapNotNull null   // 重复，跳过
            Triple(norm, k, v)
        }
        kwCache = fresh
        kwCacheSig = raw
        return fresh
    }

    /** 用户改关键词后清缓存。 */
    fun invalidateKeywordCache() {
        kwCache = null
        kwCacheSig = null
    }

    /** 解析成 (关键词, 动作) 列表。格式错误的行会被忽略。 */
    fun voiceKeywords(ctx: Context): List<Pair<String, String>> =
        voiceKeywordsRaw(ctx)
            .lines()
            .mapNotNull { line ->
                val s = line.trim()
                if (s.isEmpty() || !s.contains('|')) return@mapNotNull null
                val k = s.substringBefore('|').trim()
                val v = s.substringAfter('|').trim()
                if (k.isEmpty() || v.isEmpty()) null else k to v
            }

    /**
     * 默认关键词。
     *
     * 只保留「启动 / 停止」两个动词。
     *
     * 原来配了 6 种说法（开启/打开/启动/关闭/关掉/停止），
     * 本意是覆盖口音差异，实测反而添乱：
     *   · 「开启解说」4 个字，语音识别容易漏字
     *   · 某些识别器把「关闭」和「关掉」归一成不同结果
     *   · 关键词表长了，用户想改也找不着
     *
     * 现在只有 4 行（启动/停止 × 解说/守护），用户一眼能改。
     */
    val DEFAULT_VOICE_KEYWORDS: String = listOf(
        "启动解说" to "ensure:com.nirenr.talkman/com.nirenr.talkman.TalkManAccessibilityService",
        "停止解说" to "com.nirenr.talkman/com.nirenr.talkman.TalkManAccessibilityService",
        "启动守护" to "ensure:master",
        "停止守护" to "master"
    ).joinToString("\n") { it.first + "|" + it.second }

    const val ACT_NONE = "none"
    /** 轮询切换到下一个读屏 */
    const val ACT_ROTATE = "act:rotate"
    const val ACT_MASTER = "master"

    /** 切换（取反）：开着就关、关着就开。 */
    const val ACT_PREFIX = "toggle:"

    /**
     * **确保开启**：已开则什么也不做；未开才打开。绝不关闭。
     *
     * ── 为什么需要这个动作 ──
     *
     * 锁屏/解锁这类"周期性触发"的场景，用「切换」是错的：
     * 服务正常运行时，锁屏一次就把它关掉，解锁一次又打开 ——
     * 用户会看到读屏反复中断。
     *
     * 正确的语义是**自愈**：屏幕状态变化时检查一次，
     *   服务在跑 → 不动（用户可能正在听书）
     *   服务崩了/被关了 → 拉起来
     *
     * 所以锁屏/解锁的推荐配置就是 `ensure:<component>`。
     */
    const val ACT_ENSURE_PREFIX = "ensure:"

    /** 「确保开启」守护服务本身（最常用的组合）。 */
    const val ACT_ENSURE_MASTER = "ensure:master"

    /**
     * **确保关闭**前缀：已关则什么也不做；开着才关。绝不开启。
     *
     * ── 为什么需要（踩过的坑）──
     *
     * 「关闭X」原本用裸组件名（切换语义：开→关，关→开）。
     * 但助手界面会把同一句话派发多次，导致 execute 跑两遍：
     *   第1次：开→关 ✓
     *   第2次：关→开 ✗（又开回来了）
     * 用户看到的是「关了又立刻开」，或者以为完全没反应。
     *
     * 改成 ensure-disabled 之后，执行 N 次结果都是"关"，**幂等**。
     */
    const val ACT_OFF_PREFIX = "off:"


    // ══════════ 语音识别方式（新架构）══════════
    //
    // 旧方案「读屏拦截语音助手」已移除（依赖助手显示文字，实测不可靠）。
    // 现在只有 Vosk 离线识别。

    // ══════════ 语音引擎选择 ══════════
    //
    // kws  = onnx-wakeword 唤醒词检测（1.4MB，推荐，默认）
    //        · 3 个唤醒词：来福 / 你好电脑 / 开始播放
    //        · 中文准确率 98-100%，误触 1.8-4.3 次/小时
    //        · 完全离线，不需要任何额外 App
    //
    // star = 星言 ASR 服务（可选，需装 com.rj0329.asrservice.beta）
    //        · 星言内置豆包离线/在线、Whisper、sherpa-onnx、
    //          飞飞引擎、腾讯云等 9 种引擎
    //        · 用户可在星言里自己切换引擎
    //
    // 历史：曾经用 Vosk（42MB 通用识别），因对生造词识别太差已彻底删除。

    fun voiceEngine(ctx: Context): String =
        p(ctx).getString("voice_engine_kind", "kws").orEmpty().ifEmpty { "kws" }

    fun setVoiceEngine(ctx: Context, engine: String) {
        p(ctx).edit().putString("voice_engine_kind", engine).commit()
    }

        /**
     * 持续聆听：开启后麦克风一直开着，随时说关键词。
     * 关闭：靠手势/悬浮按钮唤醒一次，说完自动关（省电）。
     *
     * 默认关闭 —— 持续听麦克风耗电明显，用户应自己选。
     */
    // ══════════ 按应用屏蔽识别 ══════════
    //
    // 用户想法："勾选微信，在微信里语音识别的麦克风就自动关闭。"
    //
    // 语义：列在这里的包 = 这些应用里**不识别**。
    //       不在列表里 = 允许识别（默认全部允许）。

    /** 读取屏蔽的应用包名集合。 */
    fun voiceBlockPkgs(ctx: Context): Set<String> {
        val raw = p(ctx).getString("voice_block_pkgs", "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** 保存屏蔽列表。 */
    fun setVoiceBlockPkgs(ctx: Context, pkgs: Collection<String>) {
        val raw = pkgs.map { it.trim() }.filter { it.isNotEmpty() }
            .distinct().joinToString("\n")
        p(ctx).edit().putString("voice_block_pkgs", raw).commit()
    }

    /** 当前应用是否被屏蔽。 */
    fun isVoiceBlocked(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val set = voiceBlockPkgs(ctx)
        return set.any { pkg == it || pkg.startsWith(it + ".") }
    }

        fun voiceAlwaysListen(ctx: Context): Boolean =
        // 默认开启：App 启动后自动开始语音识别。
        //
        // 为什么改默认值：
        //   原来默认 false，用户装完说"语音唤醒不行了"——
        //   实际是开关没开。改成 true 后开箱即用。
        //
        // 耗电已经优化过：
        //   · 锁屏自动停止（睡觉零耗电）
        //   · 静音喂全 0 数据（CPU 2-11%）
        //   · grammar 只 10 个词
        //
        // 觉得耗电可以在设置里关掉，改用手势唤醒。
        p(ctx).getBoolean("voice_always_listen", true)

    fun setVoiceAlwaysListen(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("voice_always_listen", on).commit()
    }

    /**
     * 语音唤醒手势（复用现有的手势系统）。
     * 空 = 未设置。
     */
    fun voiceGesture(ctx: Context): String =
        p(ctx).getString("voice_gesture", "").orEmpty()

    fun setVoiceGesture(ctx: Context, gesture: String) {
        p(ctx).edit().putString("voice_gesture", gesture.trim()).commit()
    }

        /** 是否启用「1x1 透明悬浮窗保活」（参照 GKD）。默认开启。 */
    fun keepAliveOverlayOn(ctx: Context): Boolean =
        p(ctx).getBoolean("keepalive_overlay_on", true)

    fun setKeepAliveOverlayOn(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("keepalive_overlay_on", on).commit()
    }

    fun p(ctx: Context): SharedPreferences = SvcRepo.prefs(ctx)

    // ---------- 加锁 ----------

    fun lockedComps(ctx: Context): List<String> =
        LegacyCodec.normalizeComps(p(ctx).getString("locked_comps", "")).map { SvcRepo.normalize(it) }

    fun isLocked(ctx: Context, comp: String): Boolean = LockLogic.isLocked(comp, lockedComps(ctx))

    /** 补回失败（服务已被系统彻底禁用）的加锁项，供概览显示“⚠ 无法保持”。 */
    fun lockBroken(ctx: Context): List<String> =
        LegacyCodec.normalizeComps(p(ctx).getString("lock_failed_comps", ""))

    fun markLockBroken(ctx: Context, comp: String, broken: Boolean) {
        val target = SvcRepo.normalize(comp)
        val list = lockBroken(ctx).map { SvcRepo.normalize(it) }.toMutableList()
        if (broken) {
            if (!list.contains(target)) list.add(target)
        } else {
            list.removeAll { it == target }
        }
        p(ctx).edit().putString("lock_failed_comps", LegacyCodec.join(list)).apply()
    }

    // ---------- 自愈台账 ----------

    fun markHeal(ctx: Context, reason: String, result: String) {
        val at = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA)
            .format(java.util.Date())
        p(ctx).edit()
            .putString("last_heal_at", at)
            .putString("last_heal_reason", reason)
            .putString("last_heal_result", result)
            .apply()
    }

    fun lastHealText(ctx: Context): String {
        val at = p(ctx).getString("last_heal_at", null) ?: return "无记录"
        val reason = p(ctx).getString("last_heal_reason", "-")
        val result = p(ctx).getString("last_heal_result", "-")
        return "$at · 原因 $reason · 补回 $result"
    }

    // ---------- 摇一摇 ----------
    //
    // 判定算法见 ShakeLogic（采用业界经典实现：变化率 + 连续计数）。

    /** 摇一摇总开关；默认关闭，避免新用户被动开启传感器。 */
    fun shakeOn(ctx: Context): Boolean = p(ctx).getBoolean("shake_on", false)

    /**
     * 摇一摇「计次过程中」是否给弱震动反馈。
     *
     * ── 为什么需要 ──
     *
     * 摇动次数可以设到 10 次，过程中用户完全不知道摇到第几下：
     *   · 给弱震动 → 每次计满一下就轻震一下，能数出来还差几次
     *   · 不给     → 完全静默，只有成功时震一次（有人喜欢这样，安静）
     *
     * 所以做成开关，默认**开启**（多数人需要知道进度）。
     * 强震动（触发成功）不受此开关影响，始终按「摇一摇震动」的时长执行。
     */
    fun shakeTickVibOn(ctx: Context): Boolean = p(ctx).getBoolean("shake_tick_vib", true)

    /**
     * 计次过程中的弱震动时长（毫秒）。默认 15ms（极轻）。
     *
     * 刻意做得很轻：如果和成功震动一样响，用户会分不清"累计中"和"已触发"。
     */
    fun shakeTickVibMs(ctx: Context): Int = p(ctx).getInt("shake_tick_vib_ms", 15)

    /** 摇一摇灵敏度档位 1-10（10 最灵敏）。 */
    fun shakeSensitivity(ctx: Context): Int =
        p(ctx).getInt("shake_sensitivity", ShakeLogic.DEFAULT_SENSITIVITY).coerceIn(1, 10)

    /** 摇动次数：摇几下触发（1-10）。 */
    fun shakeCount(ctx: Context): Int =
        p(ctx).getInt("shake_count_free", 3).coerceIn(1, 10)

    /** 摇一摇目标服务（裸组件名或 toggle: 前缀）。 */
    fun shakeTarget(ctx: Context): String = p(ctx).getString("shake_target", "").orEmpty()

    /**
     * 全局震动总开关。为 true 时所有震动都被跳过。
     *
     * 保留它是因为"开会 / 震动模块坏了"时需要一键全关；
     * 但日常细调用下面的 [vibOn] 按功能独立控制。
     */
    fun vibAllOff(ctx: Context): Boolean = p(ctx).getBoolean("vib_all_off", false)

    /**
     * 每个手势的震动**独立开关**。
     *
     * 三类震动分开控制，因为触发频率差异很大：
     *   · VOL   音量键 —— 手动触发，频率低
     *   · TAP   背面敲击 —— 包括"计入中间次数"的提示音，频率中等
     *   · SHAKE 摇一摇 —— 如果开着，甩动时会连续震，最吵
     *
     * 有人喜欢音量键有反馈但摇一摇安静，或反之；共用一个开关做不到。
     */
    const val VIB_VOL = "vol"
    const val VIB_TAP = "tap"
    const val VIB_SHAKE = "shake"

    /**
     * 每个手势的「锁屏时不执行」独立开关。
     *
     * ── 为什么每个手势要独立 ──
     *
     * 不同手势在锁屏时的使用意图完全不同：
     *
     *   · 音量键：锁屏时最常见的诉求是「调节音量」（听书、听歌），
     *     这时误触发手势会打断播放。所以很多人希望锁屏时禁用。
     *   · 背面敲击：锁屏时口袋摩擦/桌面震动容易误触，多数人也想禁用。
     *   · 摇一摇：锁屏时放着不动或走路都可能误触，最应禁用。
     *
     * 但也有人希望「锁屏时也能切换服务」（比如盲人在口袋里盲操作），
     * 所以不能一刀切 —— 必须逐个可配。
     *
     * 默认值：
     *   音量键 / 背面敲击 → **允许**（保持现有行为，不破坏已调好的设置）
     *   摇一摇 → **禁止**（锁屏时误触率最高）
     */
    const val LOCK_VOL = "vol"
    const val LOCK_TAP = "tap"
    const val LOCK_SHAKE = "shake"
    const val LOCK_BACKTAP = "backtap"

    /** 某手势在锁屏时是否允许执行（默认 true = 允许）。 */
    fun allowWhenLocked(ctx: Context, kind: String): Boolean {
        val def = kind != LOCK_SHAKE   // 摇一摇默认禁止
        return p(ctx).getBoolean("lock_allow_$kind", def)
    }

    fun setAllowWhenLocked(ctx: Context, kind: String, allow: Boolean) {
        p(ctx).edit().putBoolean("lock_allow_$kind", allow).apply()
    }

    /**
     * 默认震动幅度（0-255）。取 30 —— Android 幅度刻度里属于"轻触"。
     * 不是 255：那是"最大能力"，手感过硬。
     */
    const val DEFAULT_AMPLITUDE = 12

    /**
     * 某个功能的震动幅度（0-255）。
     *
     * 与时长**分开存**，因为用户可能想要"短而强"或"长而轻"，
     * 只绑一个维度表达不出来。
     */
    fun vibAmp(ctx: Context, kind: String): Int =
        p(ctx).getInt("vib_amp_$kind", DEFAULT_AMPLITUDE).coerceIn(0, 255)

    fun setVibAmp(ctx: Context, kind: String, amp: Int) {
        p(ctx).edit().putInt("vib_amp_$kind", amp.coerceIn(0, 255)).apply()
    }

    /**
     * 「触发成功时震动」总开关，默认开启。
     *
     * 独立于各手势档位：有人希望"过程完全静默、成功也不震"，
     * 只要把这一个开关关掉即可，不必逐个手势去调。
     *
     * 优先级：vibAllOff（全关）> 本开关（成功震动）> 手势档位。
     */
    fun vibOnSuccess(ctx: Context): Boolean = p(ctx).getBoolean("vib_on_success", true)

    /**
     * 过程（计数中）的震动幅度。
     *
     * ── 为什么必须与成功震动分开 ──
     *
     * 用户的原话："平时在摇的过程当中或者敲击的过程当中，震动都不要太强烈，
     * 都很弱，只有在触发成功的时候，这个震动可以强一点。"
     *
     * 早期两处共用同一个幅度，结果是每计一次数都"咚"一下很重，
     * 整个敲击/摇动过程都在被强震打断。
     *
     * 现在固定为 8（羽毛级）：只给"我收到了"的微弱提示，不打断手感。
     * 成功时才用用户设置的档位。
     */
    const val TICK_AMPLITUDE = 6

    /** 过程震动的默认时长（毫秒）。12ms 极短，配合小幅度才真正"轻"。 */
    const val TICK_MS = 10

    /** 某个功能的震动是否开启（默认全开）。总开关关闭时一律 false。 */
    fun vibOn(ctx: Context, kind: String): Boolean {
        if (vibAllOff(ctx)) return false
        return p(ctx).getBoolean("vib_$kind", true)
    }

    fun setVibOn(ctx: Context, kind: String, on: Boolean) {
        p(ctx).edit().putBoolean("vib_$kind", on).apply()
    }

    /** 每个功能的震动时长（毫秒），独立配置。0 = 不震。 */
    fun vibMs(ctx: Context, kind: String, fallback: Int = 14): Int =
        p(ctx).getInt("vib_ms_$kind", fallback)

    fun setVibMs(ctx: Context, kind: String, ms: Int) {
        p(ctx).edit().putInt("vib_ms_$kind", ms).apply()
    }

    /** 兼容旧调用点：摇一摇的震动时长。 */
    fun sensorVibMs(ctx: Context): Int = vibMs(ctx, VIB_SHAKE, 35)

    // ---------- 背面敲击 ----------

    /** 背面敲击总开关；新功能默认关闭，避免未了解功耗的用户被动开启传感器。 */
    fun backTapOn(ctx: Context): Boolean = p(ctx).getBoolean("backtap_on", false)

    /** 触发次数：2 或 3。 */
    fun backTapCount(ctx: Context): Int = p(ctx).getInt("backtap_count", 2).coerceIn(2, 10)

    // ══════════ 敲击节奏（两下之间最多隔多久）══════════
    //
    // 原来写死 500ms。但手快的人 150ms 就敲完，手慢的人要 600ms，
    // 统一 500ms 对手慢的人几乎不可用（第二下被判成"太远"而作废）。
    //
    // 提案来自用户：不要让他猜数字，而是让他真敲几次，
    // 量出他自己的间隔，然后推荐最近的档位。

    /** 可选档位（毫秒）。用户实测后推荐最接近的一个。 */
    val TAP_GAP_STEPS = intArrayOf(100, 150, 200, 250, 300, 350, 400, 450, 500, 600, 700)

    /** 当前敲击间隔上限（毫秒）。 */
    fun backTapGapMaxMs(ctx: Context): Int =
        p(ctx).getInt("backtap_gap_max_ms", 500).coerceIn(100, 800)

    fun setBackTapGapMaxMs(ctx: Context, ms: Int) {
        p(ctx).edit().putInt("backtap_gap_max_ms", ms.coerceIn(100, 800)).apply()
    }

    /**
     * 把实测间隔舍入到最近的档位。
     *
     * 用户说："敲击是 230，你就推荐 250" —— 取最近的，不是向下取。
     */
    fun nearestTapGapStep(rawMs: Int): Int {
        var best = TAP_GAP_STEPS.first()
        var bestDiff = Int.MAX_VALUE
        for (s in TAP_GAP_STEPS) {
            val d = kotlin.math.abs(s - rawMs)
            if (d < bestDiff) {
                bestDiff = d
                best = s
            }
        }
        return best
    }

    // ══════════ 唤醒词灵敏度 ══════════
    //
    // 用户反馈"误触率太高"。
    // 阈值越低越容易识别，也越容易误触。
    //
    //   0 = 严格（0.40）误触极少
    //   1 = 标准（0.25）默认
    //   2 = 宽松（0.12）好说但易误触
    const val SENS_STRICT = 0
    const val SENS_NORMAL = 1
    const val SENS_LOOSE = 2

    fun voiceSensitivity(ctx: Context): Int =
        p(ctx).getInt("voice_sensitivity", SENS_NORMAL).coerceIn(0, 2)

    fun setVoiceSensitivity(ctx: Context, level: Int) {
        p(ctx).edit().putInt("voice_sensitivity", level.coerceIn(0, 2)).apply()
    }

    /** 阈值：严格 0.40 / 标准 0.25 / 宽松 0.12 */
    fun kwsThreshold(ctx: Context): Float = when (voiceSensitivity(ctx)) {
        SENS_STRICT -> 0.40f
        SENS_LOOSE -> 0.12f
        else -> 0.25f
    }

    fun sensitivityLabel(ctx: Context): String = when (voiceSensitivity(ctx)) {
        SENS_STRICT -> "严格（不易误触）"
        SENS_LOOSE -> "宽松（好识别，可能误触）"
        else -> "标准"
    }

    // ══════════ 摇一摇冷却 ══════════

    val SHAKE_COOLDOWN_STEPS = intArrayOf(600, 800, 1000, 1200, 1500, 1800, 2000)

    fun shakeCooldownMs(ctx: Context): Int =
        p(ctx).getInt("shake_cooldown_ms", 1000).coerceIn(500, 2500)

    fun setShakeCooldownMs(ctx: Context, ms: Int) {
        p(ctx).edit().putInt("shake_cooldown_ms", ms.coerceIn(500, 2500)).apply()
    }

    fun nearestShakeCooldownStep(rawMs: Int): Int {
        var best = SHAKE_COOLDOWN_STEPS.first()
        var bestDiff = Int.MAX_VALUE
        for (s in SHAKE_COOLDOWN_STEPS) {
            val d = kotlin.math.abs(s - rawMs)
            if (d < bestDiff) {
                bestDiff = d
                best = s
            }
        }
        return best
    }

    /** 灵敏度档位 1..10（10 最灵敏），映射见 [BackTapLogic.paramsForSensitivity]。 */
    // ══════════ 手势校准 ══════════
    //
    // 不同人的敲击力度差异极大：轻敲 Z 峰值 0.006，重敲 0.02 以上。
    // 全局参数只能折中，校准让每个用户用自己的数据定阈值。
    //
    // 参考：Google TapNet 用 32 个人的数据训练来覆盖这种差异，
    // 但它的数据集从未公开。校准是轻量等效方案。

    /** 敲击校准结果。null 字段表示该值用全局默认。 */
    data class TapCalibration(
        /** 峰值门限（hpKey 绝对值）。 */
        val minPeak: Float,
        /** Z 轴主导性倍数。 */
        val zDominance: Float,
        /** 角速度上限（rad/s）。 */
        val gyroMax: Float,
        /** 校准时的样本数（<8 视为不可靠）。 */
        val samples: Int,
        /** 校准时间戳。 */
        val at: Long
    )

    private const val K_TAP_CALIB = "tap_calibration"

    /** 读取敲击校准结果。无校准返回 null。 */
    fun tapCalibration(ctx: Context): TapCalibration? {
        val raw = p(ctx).getString(K_TAP_CALIB, "").orEmpty()
        if (raw.isBlank()) return null
        return runCatching {
            val arr = raw.split('|')
            if (arr.size < 5) return null
            TapCalibration(
                minPeak = arr[0].toFloat(),
                zDominance = arr[1].toFloat(),
                gyroMax = arr[2].toFloat(),
                samples = arr[3].toInt(),
                at = arr[4].toLong()
            )
        }.getOrNull()
    }

    /** 保存敲击校准结果。 */
    fun setTapCalibration(ctx: Context, c: TapCalibration) {
        val s = listOf(
            c.minPeak.toString(), c.zDominance.toString(),
            c.gyroMax.toString(), c.samples.toString(), c.at.toString()
        ).joinToString("|")
        p(ctx).edit().putString(K_TAP_CALIB, s).apply()
    }

    /** 清除敲击校准（恢复默认）。 */
    fun clearTapCalibration(ctx: Context) {
        p(ctx).edit().remove(K_TAP_CALIB).apply()
    }

    /** 摇一摇校准结果。 */
    data class ShakeCalibration(
        /** 触发阈值（m/s²，线性加速度）。 */
        val threshold: Int,
        /** 样本数。 */
        val samples: Int,
        /** 校准时间戳。 */
        val at: Long
    )

    private const val K_SHAKE_CALIB = "shake_calibration"

    fun shakeCalibration(ctx: Context): ShakeCalibration? {
        val raw = p(ctx).getString(K_SHAKE_CALIB, "").orEmpty()
        if (raw.isBlank()) return null
        return runCatching {
            val arr = raw.split('|')
            if (arr.size < 3) return null
            ShakeCalibration(
                threshold = arr[0].toInt(),
                samples = arr[1].toInt(),
                at = arr[2].toLong()
            )
        }.getOrNull()
    }

    fun setShakeCalibration(ctx: Context, c: ShakeCalibration) {
        val s = listOf(c.threshold.toString(), c.samples.toString(), c.at.toString())
            .joinToString("|")
        p(ctx).edit().putString(K_SHAKE_CALIB, s).apply()
    }

    fun clearShakeCalibration(ctx: Context) {
        p(ctx).edit().remove(K_SHAKE_CALIB).apply()
    }

    fun backTapSensitivity(ctx: Context): Int =
        p(ctx).getInt("backtap_sensitivity", BackTapLogic.LEVEL_DEFAULT)
            .coerceIn(BackTapLogic.LEVEL_MIN, BackTapLogic.LEVEL_MAX)

    /** 敲击后要切换的无障碍服务组件；空 = 未设置。 */
    fun backTapTarget(ctx: Context): String = p(ctx).getString("backtap_target", "").orEmpty()

    /**
     * 按敲击次数取目标服务（2..10）。
     *
     * 兼容旧存储：
     *   n=2 → 读旧键 backtap_target
     *   n=3 → 读旧键 backtap_triple_target
     *   n>=4 → 读新键 backtap_target_<n>
     *
     * 用户原话：
     *   「两次绑定的服务是什么？三次绑定的服务什么？四次绑定的服务什么？
     *     类似于这样子，默认都是空白，自己绑定。」
     */
    fun backTapTargetFor(ctx: Context, n: Int): String {
        val k = n.coerceIn(2, 10)
        return when (k) {
            2 -> p(ctx).getString("backtap_target", "").orEmpty()
            3 -> p(ctx).getString("backtap_triple_target", "").orEmpty()
            else -> p(ctx).getString("backtap_target_$k", "").orEmpty()
        }
    }

    fun setBackTapTargetFor(ctx: Context, n: Int, comp: String) {
        val k = n.coerceIn(2, 10)
        val key = when (k) {
            2 -> "backtap_target"
            3 -> "backtap_triple_target"
            else -> "backtap_target_$k"
        }
        p(ctx).edit().putString(key, comp).apply()
        Diag.log("backtap", "target[$k] = $comp")
    }

    /**
     * 已绑定目标的最大敲击次数（2..10）。
     *
     * 为什么需要：v3.9.0 删掉了「敲击次数」这个全局设定后，
     * detector 仍需要一个 needTaps 来判断「敲满几下算完成」。
     *
     * 推导规则：扫 2..10 找最大已配次数。
     *   只绑了 2 次 → 2
     *   绑了 2/3/5   → 5
     *   全空白       → 2（兜底，触发时 handleTrigger 会报没配目标）
     *
     * 未敲满的情况由 BackTapLogic.flush() 超时结算处理：
     *   配了 5 次但只敲 3 下 → flush 结算成 3 击 → 用 3 次目标。
     */
    fun backTapMaxTaps(ctx: Context): Int {
        for (n in 10 downTo 2) {
            if (backTapTargetFor(ctx, n).isNotEmpty()) return n
        }
        return 2
    }

    /**
     * 三击背面的目标；空 = 不响应三击（只认双击）。
     *
     * 与 [backTapCount] 的关系：backTapCount 决定「需要敲几下」，
     * 而 tripleTarget 决定「敲 3 下时切到哪个服务」。
     * 当 tripleTarget 非空时，判定逻辑会自动变成「敲 2 下等一拍、再决定」，
     * 否则双击会被三击抢占（详见 BackTapLogic 的说明）。
     */
    fun backTapTripleTarget(ctx: Context): String =
        p(ctx).getString("backtap_triple_target", "").orEmpty()

    /** 是否启用了「双击/三击分开」模式。 */
    fun backTapDualMode(ctx: Context): Boolean = backTapTripleTarget(ctx).isNotEmpty()

    /** 熄屏是否继续检测；开启会持有 CPU 唤醒锁，待机耗电明显增加。 */
    fun backTapScreenOff(ctx: Context): Boolean = p(ctx).getBoolean("backtap_screen_off", false)

    // ---------- 音量键 ----------

    /** 音量键触发总开关（旧版没有，默认开启以保持原行为）。 */
    fun volKeyOn(ctx: Context): Boolean = p(ctx).getBoolean("volkey_on", true)

    fun volUpTarget(ctx: Context): String = p(ctx).getString("volup_target", "").orEmpty()

    fun volDownTarget(ctx: Context): String = p(ctx).getString("voldown_target", "").orEmpty()

    // ── 三击目标（2026-11-27 新增）──
    //
    // 上/下键各自支持「双击一个服务、三击另一个服务」。
    // 判定流程见 KeyPressLogic：第 2 下进入 250ms 确认期，
    // 期内按第 3 下 → 三击；否则 → 双击。

    /** 三击上键的目标；空 = 不响应三击（只认双击）。 */
    fun volUpTripleTarget(ctx: Context): String =
        p(ctx).getString("volup_triple_target", "").orEmpty()

    /** 三击下键的目标；空 = 不响应三击（只认双击）。 */
    fun volDownTripleTarget(ctx: Context): String =
        p(ctx).getString("voldown_triple_target", "").orEmpty()

    /** 双击窗口（毫秒），旧版默认 500，可选 200/300/400/500/600。 */
    fun volWindowMs(ctx: Context): Int = p(ctx).getInt("trigger_window_ms", 300)

    /** 通用震动时长（毫秒），旧版默认 200；档位 轻60 / 中110 / 标准200 / 强250。 */
    fun genVibMs(ctx: Context): Int = p(ctx).getInt("gen_vib", 14)

    // ---------- 锁屏 / 解锁 ----------

    fun lockAction(ctx: Context): String = p(ctx).getString("lock_action", ACT_ENSURE_MASTER).orEmpty()

    fun unlockAction(ctx: Context): String = p(ctx).getString("unlock_action", ACT_ENSURE_MASTER).orEmpty()

    // ---------- 保活 ----------

    /** 自动修复间隔（毫秒），0 = 关闭；旧版选项 关闭 / 30 分钟 / 1 小时。 */
    fun repairIntervalMs(ctx: Context): Long = p(ctx).getLong("repair_interval", 0L)

    /** 快速检测：5 秒一轮；关闭时保持事件驱动（不轮询）。 */
    fun fastGuard(ctx: Context): Boolean = p(ctx).getBoolean("fast_guard", false)

    fun statsNotify(ctx: Context): Boolean = p(ctx).getBoolean("stats_notify", true)

    /** 诊断日志只记录异常（默认开启）：平稳运行的流水账不再落盘，只有出问题才写 */
    fun logOnlyAnomalies(ctx: Context): Boolean = p(ctx).getBoolean("log_only_anomalies", true)

    fun onlyUserApps(ctx: Context): Boolean = p(ctx).getBoolean("only_user_apps", false)

    /** 「点按代理」是否曾被用户开启过：用于 force-stop / 服务被系统移除后的自动恢复，不强制给未用过的人开启。 */
    fun tapEverOn(ctx: Context): Boolean = p(ctx).getBoolean("tap_ever_on", false)

    /** 用户当前是否希望「点按代理」保持开启；手动关闭后守护服务不得立刻把它加回来。 */
    fun tapDesiredOn(ctx: Context): Boolean =
        p(ctx).getBoolean("tap_desired_on", tapEverOn(ctx))

    // ---------- 统计 ----------

    fun statOk(ctx: Context): Int = p(ctx).getInt("stat_ok", 0)

    fun statFail(ctx: Context): Int = p(ctx).getInt("stat_fail", 0)

    /** 守护服务启动次数（onCreate / 开机拉起都算） */
    fun statStart(ctx: Context): Int = p(ctx).getInt("stat_start", 0)

    /** 本进程重启次数（onCreate 时读到的上次存活标记不匹配 → 说明之前被杀过） */
    fun statRestart(ctx: Context): Int = p(ctx).getInt("stat_restart", 0)

    /** 成功把目标无障碍服务拉回来的次数（真正执行了补回动作） */
    fun statRevive(ctx: Context): Int = p(ctx).getInt("stat_revive", 0)

    /** 失败次数（补回没成功） */
    fun statFailCount(ctx: Context): Int = statFail(ctx)

    fun bumpStat(ctx: Context, ok: Boolean) {
        val sp = p(ctx)
        val k = if (ok) "stat_ok" else "stat_fail"
        sp.edit().putInt(k, sp.getInt(k, 0) + 1).apply()
    }

    /**
     * 按 ToggleResult 累加统计，把「配置错误」和「加锁拒绝」排除在失败之外。
     *
     * 为什么：stat_fail 应该只反映「守护动作真的没成功」。
     * 而下面两种是预期行为，算进失败会让用户以为守护不稳定：
     *   · reason="invalid" — 关键词绑了不存在的组件（是配置问题，不是运行失败）
     *   · reason="locked"  — 用户主动加锁禁止关闭（这是我们自己的策略生效）
     */
    fun bumpToggleStat(ctx: Context, res: ToggleResult) {
        // route 是稳定的标识（ToggleRouter 明确返回 invalid/locked/none）；
        // reason 是给人看的整句，不能用来判断。
        val skip = res.route == "invalid" || res.route == "locked"
        when {
            res.ok -> bumpStat(ctx, true)
            skip -> {
                // 预期内的「不执行」：配置写错 / 用户加锁。
                // 不计入失败，否则用户会以为守护不稳定。
            }
            else -> bumpStat(ctx, false)
        }
    }

    // ---------- 服务列表「其他辅助功能」折叠状态 ----------

    /** 「其他辅助功能」分组是否展开。默认折叠 —— 用户只关心读屏。 */
    fun othersExpanded(ctx: Context): Boolean =
        p(ctx).getBoolean("svc_others_expanded", false)

    fun setOthersExpanded(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("svc_others_expanded", v).apply()
    }

    // ---------- 服务隐藏 ----------

    /**
     * 已隐藏的服务组件列表。
     *
     * 用户原话：
     *   「有些服务啊是辅助服务，可以直接隐藏起来」
     *   「在隐藏里面再加一个隐藏这个折叠，打开隐藏也可以开启或者关闭一些服务」
     *
     * 用途：把用不到的辅助服务（如 GKD 伴生、AI 写作）从主列表移走，
     * 但保留在「已隐藏」折叠区里，展开后仍可开关。
     */
    
    /**
     * 默认隐藏的服务（首次安装/升级时写入一次）。
     *
     * 来源：用户在 v4.4.0 之前手动隐藏的 8 个非读屏服务。
     * 这些都是辅助/工具类，不是盲人日常用的读屏，默认收起来更清爽。
     *
     * 用户原话：
     *   「你就按照我刚才隐藏的那几个把它隐藏就最好」
     */
    private val DEFAULT_HIDDEN_SVCS: List<String> = listOf(
        "com.aaa.xzhd.xzreader.voiceback/com.prudence.reader.TouchBackService",
        "com.android.tback/com.google.android.marvin.talkback.TalkBackService",
        "com.aaa.xzhd.xzreader.voiceback/com.google.android.marvin.talkback.TalkBackService",
        "com.google.android.marvin.talkback/com.google.android.accessibility.accessibilitymenu.AccessibilityMenuService",
        "com.lmdbk.tool/com.lmdbk.tool.MyAccessibilityService",
        "com.google.android.accessibility.switchaccess/com.android.switchaccess.SwitchAccessService",
        "com.google.android.marvin.talkback/com.google.android.accessibility.selecttospeak.SelectToSpeakService",
        "com.nvgt.bridge/com.nvgt.bridge.NvgtBridgeService"
    )

    /** 首次运行时写入默认隐藏列表（只写一次，之后尊重用户修改）。 */
    fun ensureDefaultHidden(ctx: Context) {
        val sp = p(ctx)
        if (sp.getBoolean("hidden_svcs_seeded", false)) return
        sp.edit()
            .putString("hidden_svcs", DEFAULT_HIDDEN_SVCS.joinToString("\n"))
            .putBoolean("hidden_svcs_seeded", true)
            .apply()
        Diag.log("hidden", "首次写入默认隐藏 ${DEFAULT_HIDDEN_SVCS.size} 个服务")
    }

fun hiddenSvcList(ctx: Context): List<String> {
        val raw = p(ctx).getString("hidden_svcs", "") ?: ""
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun setHiddenSvcList(ctx: Context, list: List<String>) {
        p(ctx).edit()
            .putString("hidden_svcs", list.joinToString("\n"))
            .apply()
        Diag.log("hidden", "list=${list.size}：${list.joinToString(",")}")
    }

    fun isHiddenSvc(ctx: Context, comp: String): Boolean =
        hiddenSvcList(ctx).any { SvcRepo.normalize(it) == SvcRepo.normalize(comp) }

    fun toggleHiddenSvc(ctx: Context, comp: String) {
        val cur = hiddenSvcList(ctx).toMutableList()
        val norm = SvcRepo.normalize(comp)
        val exists = cur.any { SvcRepo.normalize(it) == norm }
        if (exists) cur.removeAll { SvcRepo.normalize(it) == norm }
        else cur.add(comp)
        setHiddenSvcList(ctx, cur)
    }

    /** 「已隐藏」分组是否展开。默认折叠。 */
    fun hiddenExpanded(ctx: Context): Boolean =
        p(ctx).getBoolean("svc_hidden_expanded", false)

    fun setHiddenExpanded(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("svc_hidden_expanded", v).apply()
    }

    // ---------- 读屏轮询 ----------

    /**
     * 轮询列表：用户勾选要参与轮换的读屏组件（按顺序）。
     *
     * 用户原话：
     *   「我觉得这个轮询服务啊，应该有一个列表，自己可以勾选哪些服务
     *     作为轮询服务，这样子还是挺合理的。」
     *
     * 存成多行文本，一行一个组件名（如 com.android.tback/...）。
     */
    fun rotateList(ctx: Context): List<String> {
        val raw = p(ctx).getString("rotate_readers", "") ?: ""
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun setRotateList(ctx: Context, list: List<String>) {
        p(ctx).edit()
            .putString("rotate_readers", list.joinToString("\n"))
            .apply()
        Diag.log("rotate", "list=${list.size} 个：${list.joinToString(",")}")
    }

    /** 轮询上次停在哪（用于算出「下一个」）。 */
    fun rotateLast(ctx: Context): String =
        p(ctx).getString("rotate_last", "") ?: ""

    fun setRotateLast(ctx: Context, comp: String) {
        p(ctx).edit().putString("rotate_last", comp).apply()
    }

    // ---------- 附加服务（companion services）----------

    /**
     * 附加服务列表：切换读屏时**不关闭**这些服务。
     *
     * 用户原话：
     *   「有很多的读屏软件呢，它是要开启附加服务才能朗读更多的功能。
     *     比如说天坦和心智无障碍手机助手，它们的辅助服务和主服务
     *     都是可以同步运行的，所以说你增加一个这个辅助服务的开关。」
     *
     * 背景：
     *   天坦读屏 + 天坦辅助服务 必须同时运行，辅助服务负责额外朗读。
     *   心智无障碍手机助手 + 心智低视力助手 同理。
     *   但 switchReader / rotateReader 会关掉「所有其他读屏」，
     *   把这些辅助服务也一起关掉，导致功能残缺。
     *
     * 行为：
     *   · 附加服务不参与互斥（不会被关）
     *   · 也不主动开启（由用户自己控制）
     */
    fun companionList(ctx: Context): List<String> {
        val raw = p(ctx).getString("companion_svcs", "") ?: ""
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun setCompanionList(ctx: Context, list: List<String>) {
        p(ctx).edit()
            .putString("companion_svcs", list.joinToString("\n"))
            .apply()
        Diag.log("companion", "list=${list.size}：${list.joinToString(",")}")
    }

    fun isCompanion(ctx: Context, comp: String): Boolean =
        companionList(ctx).any { SvcRepo.normalize(it) == SvcRepo.normalize(comp) }

    /** 累加某个统计项（内部用，键名集中在这里，避免各处手写字符串） */
    fun bump(ctx: Context, key: String) {
        val sp = p(ctx)
        sp.edit().putInt(key, sp.getInt(key, 0) + 1).apply()
    }

    fun bumpStart(ctx: Context) = bump(ctx, "stat_start")

    fun bumpRestart(ctx: Context) = bump(ctx, "stat_restart")

    fun bumpRevive(ctx: Context) = bump(ctx, "stat_revive")

    // ---------- 服务别名 ----------

    /**
     * 用户给无障碍服务起的别名。
     *
     * 为什么需要：很多服务名字是英文/拉丁字母（比如某个读屏的包名式标签），
     * 语音识别对英文单词的准确率远低于中文，说出来经常识别成别的东西。
     * 允许改成「一号」「二号」这种短中文名，语音匹配就稳得多。
     *
     * 存储格式：comp -> 别名，一行一条，用 \n 分隔，comp 与别名用 \u0001 分隔。
     * 用单条字符串存是因为 SharedPreferences 没有 map 类型，而条目数量很少。
     */
    // 分隔符必须用可见字符：\u0001 这类控制字符在 SharedPreferences 的 XML 里
    // 会被写成 &#1;，读回来就不是原来的字符了，解析必失败（实测踩过）。
    // 存储用 JSON：之前用 \u0001 和 \t 当分隔符，都被 SharedPreferences 的 XML
    // 转义成 &#1; / &#9;，读回来解析必失败（实测踩过两次）。JSON 里都是合法字符，最稳。
    private fun aliasJson(ctx: Context): org.json.JSONObject {
        val raw = p(ctx).getString("svc_aliases_json", "").orEmpty()
        if (raw.isBlank()) return org.json.JSONObject()
        return runCatching { org.json.JSONObject(raw) }.getOrDefault(org.json.JSONObject())
    }

    fun aliasMap(ctx: Context): MutableMap<String, String> {
        val m = LinkedHashMap<String, String>()
        val j = aliasJson(ctx)
        for (k in j.keys()) {
            val v = j.optString(k, "")
            if (v.isNotBlank()) m[k] = v
        }
        return m
    }

    /** 某个服务的显示名：有别名用别名，没有就用系统标签 */
    fun aliasOf(ctx: Context, comp: String, fallback: String): String {
        val a = aliasJson(ctx).optString(SvcRepo.normalize(comp), "")
        return if (a.isBlank()) fallback else a
    }

    fun setAlias(ctx: Context, comp: String, alias: String) {
        val key = SvcRepo.normalize(comp)
        val j = aliasJson(ctx)
        val tt = alias.trim()
        runCatching { if (tt.isEmpty()) j.remove(key) else j.put(key, tt) }
        p(ctx).edit().putString("svc_aliases_json", j.toString()).apply()
    }
    /** 通知栏要显示的一行摘要 */
    fun statsLine(ctx: Context): String {
        val ok = statOk(ctx)
        val fail = statFail(ctx)
        val start = statStart(ctx)
        val restart = statRestart(ctx)
        val revive = statRevive(ctx)
        return "成功 $ok · 失败 $fail · 启动 $start · 重启 $restart · 拉活 $revive"
    }

    // ---------- 更新检查 ----------
    //
    // 这是本应用唯一会联网的功能，且默认关闭（首次启动时若内置了默认源，
    // 会提示用户是否开启，而不是静默联网）。

    /**
     * 内置默认更新源（编译期常量）。
     *
     * ── 为什么要内置 ──
     *
     * 用户装完就能收到更新，不需要手动填地址。这是分发的正常预期：
     * 「装了你的应用，你发新版我该知道」。
     *
     * ── 二次修改者如何用 ──
     *
     * fork 本项目后，只需改这一行常量（或让构建脚本注入），
     * 之后的自动更新就会指向自己的仓库，无需改任何其它代码。
     * 同时用户在设置页仍可手动改成别的源，覆盖这里的默认值。
     *
     * 空字符串 = 不内置（用户必须自己填）。
     *
     * 格式：`owner/repo`（GitHub Release）或完整 https JSON 地址。
     *
     * ── 实现说明 ──
     *
     * 值来自 `BuildConfig`，由 `app/build.gradle.kts` 在编译期注入，
     * 因此二次开发可以完全不动这个 Kotlin 文件：
     *
     *   ./gradlew assembleRelease -PupdateSource=你的名字/a11yguard2
     *
     * 或设环境变量 `UPDATE_SOURCE`。
     */
    val DEFAULT_UPDATE_SOURCE: String
        get() = BuildConfig.DEFAULT_UPDATE_SOURCE

    /**
     * 生效的更新源：
     *   1. 用户手动设置过的优先（可覆盖内置默认）
     *   2. 否则用内置默认
     *   3. 都没有则为空（不联网）
     */
    fun updateSource(ctx: Context): String {
        val custom = p(ctx).getString("update_source", "").orEmpty().trim()
        if (custom.isNotEmpty()) return custom
        return DEFAULT_UPDATE_SOURCE.trim()
    }

    /** 用户是否手动改过更新源（用于界面显示「内置默认」还是「自定义」）。 */
    fun hasCustomUpdateSource(ctx: Context): Boolean =
        p(ctx).getString("update_source", "").orEmpty().trim().isNotEmpty()

    fun setUpdateSource(ctx: Context, src: String) {
        p(ctx).edit().putString("update_source", src.trim()).apply()
    }

    /** 恢复为内置默认源（清掉用户自定义值）。 */
    fun resetUpdateSource(ctx: Context) {
        p(ctx).edit().remove("update_source").apply()
    }

    /**
     * 总开关。
     *
     * 默认值：内置了默认源时默认 **开**（否则「装了却收不到更新」很反直觉），
     * 没内置时默认 **关**（用户没给地址，开着也没用）。
     */
    fun updateCheckOn(ctx: Context): Boolean =
        p(ctx).getBoolean("update_on", DEFAULT_UPDATE_SOURCE.isNotEmpty())

    fun setUpdateCheckOn(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("update_on", on).apply()
    }

    /** 上次检查的时间戳（毫秒），0 = 从未检查。 */
    fun lastUpdateCheckAt(ctx: Context): Long = p(ctx).getLong("update_last_at", 0L)

    fun setLastUpdateCheckAt(ctx: Context, at: Long) {
        p(ctx).edit().putLong("update_last_at", at).apply()
    }

    /** 被用户「跳过」的版本号（versionCode），避免同一版本反复弹窗。 */
    fun skippedUpdateCode(ctx: Context): Int = p(ctx).getInt("update_skip_code", 0)

    fun setSkippedUpdateCode(ctx: Context, code: Int) {
        p(ctx).edit().putInt("update_skip_code", code).apply()
    }
}
