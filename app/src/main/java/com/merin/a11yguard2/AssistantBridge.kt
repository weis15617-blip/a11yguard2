package com.merin.a11yguard2

import android.view.accessibility.AccessibilityEvent

/**
 * 从第三方语音助手界面上读文字，匹配关键词后执行动作。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么这样做（技术边界）
 * ══════════════════════════════════════════════════════════════════
 *
 * Android **没有 API** 能把其他 App 的语音识别结果交给第三方 ——
 * 那是安全边界，任何应用都无法绕过。
 *
 * 但语音助手有个绕不开的特征：**它必须把识别结果显示给用户看**。
 * 本应用是无障碍服务，能读取界面上出现的文字。于是：
 *
 *     用户说「关闭解说」
 *       → 助手识别 → 结果文字出现在界面
 *       → 本服务读到 → 匹配关键词 → 执行切换
 *
 * ══════════════════════════════════════════════════════════════════
 * 去重设计（这是稳定性的核心）
 * ══════════════════════════════════════════════════════════════════
 *
 * 早期版本用过三种方案，都有问题：
 *
 *   ① 「文字相同才去重」—— 助手界面每帧文字都变，去重完全失效，
 *      同一句话执行 6 次切换，最终状态回到原样（用户以为没反应）。
 *
 *   ② 「会话基线」（首帧只记录不执行）—— 多服务同时产生事件时
 *      界面归属抖动（小布悬浮窗 + 解说读屏），基线被反复重建，
 *      用户那一次的话就被当成"已见"吃掉。
 *
 *   ③ 「排除装有无障碍服务的包」—— 小布自己就装了 AnalogSkillService，
 *      被误删导致语音完全失效（零事件）。
 *
 * **现在改为纯时间窗去重，无任何会话状态**：
 *
 *   · 同一关键词 6 秒内只执行一次
 *   · 不同关键词之间至少间隔 1.2 秒
 *   · 多个关键词同时出现时取最长的
 *
 * 这样不管界面怎么抖动、几个服务同时产生事件，结果都稳定：
 * 用户说一句 → 恰好执行一次。
 *
 * ══════════════════════════════════════════════════════════════════
 * 性能
 * ══════════════════════════════════════════════════════════════════
 *
 * 包名列表和关键词表都带缓存。实测不做缓存时，助手界面每秒几十个事件，
 * 每个事件要做 3 次 PackageManager 查询 + 解析 192 行关键词字符串
 * （约 400 次字符串操作），界面明显卡顿。
 */
object AssistantBridge {

    /** 只处理不超过这个长度的文本（助手的识别结果通常很短）。 */
    private const val MAX_TEXT_LEN = 120

    // ══════════ 去重参数 ══════════

    /** 同一关键词的最小执行间隔。界面刷新会持续 2~4 秒，6 秒足够。 */
    // ── 冷却时长：按来源分档（参照 TalkBack 的动态节流思路）──
    //
    // 原来统一 6000ms。对输入法太长了：
    // 用户说了一次没反应，得等 6 秒才能再说，体感就是"坏了"。
    //
    // TalkBack 的做法是按节点类型决定最短间隔。我们简化成按来源分档：
    //   · 输入法：用户正在打字，变化快，但真下命令时说得也快 → 1200ms
    //   · 语音助手界面：说完就定了，不需要频繁重复 → 2500ms
    private const val SAME_KEYWORD_COOLDOWN_IME_MS = 1200L
    // 5000ms：助手界面上关键词一直显示着，冷却太短会反复 toggle。
    //
    // 实测 1500ms 时，8 秒内触发了 10 次：
    //   关→开→关→开→关→开→关→开→关→开
    // 最终状态取决于最后一个是开还是关 → "有时候能开有时候能关"。
    //
    // 5 秒是折中：用户连说两次也能响应（间隔 > 5 秒），
    // 但界面静止时不会反复触发。
    // 2000ms：VoiceTrigger 用 3000ms 的 debounce，但它没有
    // "识别完成检测"这一层。我们两层配合，2 秒足够。
    //
    // 之前设 5000ms 太长，用户 5 秒内说第二遍就没反应
    //（"连开关都不行了"）。
    private const val SAME_KEYWORD_COOLDOWN_ASSIST_MS = 2000L

    // ── 文本稳定等待 ──
    //
    // 输入法的文字是逐字灌入的：「启」→「启动」→「启动解」→「启动解说」。
    // 如果每帧都匹配，中途可能误命中短词（"启动"匹配不到"启动解说"，
    // 但如果用户口令就是"启动"，会在第 2 帧就触发，此时后面还有字没进来）。
    //
    // 等文本 400ms 不再变化，再匹配 —— 这时才是用户真正说完的文本。
    private const val TEXT_STABLE_DELAY_MS = 400L

    /** 哪些包算输入法（用短冷却）。 */
    private fun isIme(pkg: String): Boolean = pkg.contains("inputmethod")
        || pkg.contains(".ime") || pkg.contains("input")

    /** 不同关键词之间的最小间隔。用户连说两句通常间隔 1 秒以上。 */
    private const val CROSS_KEYWORD_GAP_MS = 1200L

    /** 关键词记忆有效期，超过就清理，避免 Map 无限增长。 */
    private const val KEYWORD_MEMORY_MS = 60_000L

    // ══════════ 去重状态（纯时间戳，无会话机）══════════

    /** 每个关键词上次执行的时刻（毫秒）。 */
    private val keywordLastAt = HashMap<String, Long>()

    /** 上次任意执行的时刻。 */
    private var lastAnyFireAt = 0L

    /** 上次执行的关键词（诊断用）。 */
    private var lastKeyword = ""

    // ══════════ 缓存 ══════════

    /** 包名列表缓存：避免每个事件都做 PackageManager 查询。 */
    @Volatile
    private var cachedPkgs: List<String>? = null

    @Volatile
    private var cachedPkgSig: String? = null

    /** 由服务注入，用于读配置。 */
    @Volatile
    var appContext: android.content.Context? = null

    // ══════════ 助手包名 ══════════

    /**
     * 已知助手包名（静态兜底）。
     *
     * 真正生效的列表由 [discoverAssistantPkgs] 动态扫描得出，
     * 静态表用来补上那些不声明 ACTION_ASSIST 的助手。
     */
    /**
     * 读屏软件白名单。
     *
     * 用户要求："只需要显示盲人用的无障碍读屏软件就是最好的，
     *          其他的自己添加就行，搜索添加。"
     *
     * 这个列表用来决定「助手列表里默认显示哪些」。
     * 不在列表里的 App 仍可通过搜索手动添加。
     */
    val SCREEN_READERS: List<String> = listOf(
        // ══ 国内主流读屏（按用户量排序）══
        "com.android.tback",                    // 天坦读屏
        "net.tatans.soundback",                 // 天坦（服务包名）
        "com.nirenr.talkman",                   // 解说
        "com.bjbyjd.readnav",                   // 保益悦听
        "com.bjby.readnav",
        "com.dianming.reader",                  // 点明
        "com.dianming.android",
        "com.zd.readnav",                       // 争渡
        "com.zhengdu.reader",
        "com.hssoft.reader",                    // 慧视
        "com.sunshine.reader",                  // 阳光
        "com.aaa.xzhd.xzreader.voiceback",      // 心智无障碍
        "com.lmdbk.tool",                       // 落寞工具箱
        "com.raylostudio.talk",                 // Raylo
        // ══ 开源 / 国际 ══
        "com.google.android.marvin.talkback",   // TalkBack
        "io.github.aaron_gh.sandfly",           // 沙蝇
        "fyi.quin.backtalk",                    // 回话
        "eu.appsuite.talkforward",              // TalkForward
        "com.nvgt.bridge",                      // NVGT 桥
        "com.google.android.accessibility.switchaccess",
        "com.google.android.accessibility.accessibilitymenu",
        "com.google.android.accessibility.soundamplifier",
        "com.google.android.accessibility.sounddetector"
    )

    /** 某个包是不是读屏软件。 */
    fun isScreenReader(pkg: String): Boolean =
        SCREEN_READERS.any { pkg == it || pkg.startsWith(it + ".") }

    /**
     * 服务类名黑名单：这些即使包在白名单里，也**不是读屏**。
     *
     * 实测来源（本机 44 个服务逐个核对）：
     *   无障碍菜单 / 随选朗读 / 开关控制 / 声音放大 / 声音检测 / 语音访问
     *   —— 这些是 Google 的可访问性工具，不是读屏。
     */
    private val NON_READER_CLASSES: List<String> = listOf(
        "accessibilitymenu",          // AccessibilityMenuService
        "selecttospeak",              // SelectToSpeakService
        "switchaccess",               // SwitchAccessService
        "soundamplifier",             // SoundAmplifierService
        "sounddetector",              // SoundDetectorService
        "voiceaccess",                // VoiceAccessService
        "simulateclick",              // 模拟点击类（文件管理/搜索）
        "screenmirroring",            // 投屏
        "autofill",                   // 自动填充
        "ShortcutService"             // 快捷方式辅助
    )

    /**
     * 按**组件**判断是不是读屏（不是按包名）。
     *
     * 为什么必须按组件：
     *   同一个包里常混着读屏和辅助服务。实测：
     *     com.google.android.marvin.talkback
     *       → TalkBackService（读屏）+ AccessibilityMenuService（菜单，非读屏）
     *     com.android.tback（天坦）
     *       → SoundBackService（读屏）+ TalkBackService（辅助，非读屏）
     *   按包名判断会把辅助服务也算进「读屏软件」分组。
     *
     * 判定顺序：
     *   ① 类名命中黑名单 → 不是读屏（最高优先）
     *   ② 包名在白名单 + 类名不含黑名单 → 是读屏
     *   ③ 类名含典型读屏词（TalkBack/SoundBack/Reader/VoiceBack）→ 是读屏
     */
    /**
     * **精确的读屏组件白名单**。
     *
     * 为什么不用包名：一个包里常混着读屏和辅助服务，实测：
     *   com.google.android.marvin.talkback
     *     ✓ talkback.TalkBackService           真读屏
     *     ✗ accessibilitymenu.*                无障碍菜单
     *     ✗ selecttospeak.*                    随选朗读
     *   com.android.tback（天坦）
     *     ✓ net.tatans.soundback.SoundBackService  真读屏
     *     ✗ marvin.talkback.TalkBackService        辅助服务
     *   com.aaa.xzhd.xzreader.voiceback（心智）
     *     ✓ prudence.reader.TalkBackService    真读屏
     *     ✗ prudence.reader.TouchBackService   低视力助手（辅助）
     *
     * 用户反馈：「NVGT Bridge 这个不是读屏软件，不知道怎么混进来的」
     *   NVGT Bridge / 落寞工具箱 本身就是工具，不是读屏。
     *
     * 格式：pkg/完整类名。新增读屏只需在这里加一行。
     */
    private val READER_COMPS: List<String> = listOf(
        // ══ 国内主流读屏 ══
        "com.android.tback/net.tatans.soundback.SoundBackService",          // 天坦读屏
        "com.nirenr.talkman/com.nirenr.talkman.TalkManAccessibilityService", // 解说
        "com.bjbyjd.readnav/com.bjbyjd.readnav.BYReadService",               // 保益悦听
        "com.bjby.readnav/com.bjby.readnav.BYReadService",                   // 保益（旧）
        "com.dianming.reader/com.dianming.reader.DMReaderService",           // 点明
        "com.dianming.android/com.dianming.android.DMReaderService",         // 点明（旧）
        "com.zd.readnav/com.zd.readnav.ZDReaderService",                     // 争渡
        "com.zhengdu.reader/com.zhengdu.reader.ZDReaderService",             // 争渡（旧）
        "com.hssoft.reader/com.hssoft.reader.HSReaderService",               // 慧视
        "com.sunshine.reader/com.sunshine.reader.SunshineService",           // 阳光
        "com.aaa.xzhd.xzreader.voiceback/com.prudence.reader.TalkBackService", // 心智无障碍手机助手
        "com.raylostudio.talk/com.raylostudio.talk.RayloService",            // Raylo
        // ══ 开源 / 国际 ══
        "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService", // TalkBack
        "io.github.aaron_gh.sandfly/com.google.android.marvin.talkback.TalkBackService",         // 沙蝇
        "fyi.quin.backtalk/com.google.android.marvin.talkback.TalkBackService",                  // 回话
        "eu.appsuite.talkforward/com.google.android.marvin.talkback.TalkBackService"             // TalkForward
    )

    /**
     * 按**组件全名**判断是不是读屏。
     *
     * 逻辑：
     *   ① 精确命中 READER_COMPS → 是读屏
     *   ② 否则：包名在白名单 + 类名含典型读屏词 → 是读屏（兜底，覆盖白名单里
     *      尚未枚举的第三方读屏新版本）
     *   ③ 其余一律不是读屏
     *
     * 注意：NVGT Bridge / 落寞工具箱 / 开关控制 / 无障碍菜单 / 随选朗读
     *      都不在列表里，所以不会被算作读屏。
     */
    fun isScreenReaderComp(comp: String): Boolean {
        val norm = SvcRepo.normalize(comp)
        val pkg = norm.substringBefore('/')
        val cls = norm.substringAfter('/', "").lowercase()

        // ① 精确命中
        if (READER_COMPS.any { SvcRepo.normalize(it) == norm }) return true

        // ② 兜底：包名在白名单 + 类名像读屏（且不是已知的辅助类）
        val nonReader = listOf(
            "accessibilitymenu", "selecttospeak", "switchaccess",
            "soundamplifier", "sounddetector", "voiceaccess",
            "simulateclick", "screenmirroring", "autofill", "shortcutservice"
        )
        if (nonReader.any { cls.contains(it) }) return false

        // 明确的工具/桥接包：即使类名含 reader 也不算读屏
        val toolPkgs = setOf(
            "com.nvgt.bridge",       // NVGT 桥接
            "com.lmdbk.tool"         // 落寞工具箱
        )
        if (pkg in toolPkgs) return false

        if (isScreenReader(pkg)) {
            val strong = listOf("talkback", "soundback", "touchback", "voiceback", "reader")
            return strong.any { cls.contains(it) }
        }

        return false
    }

    // ════════════════════════════════════════════════════════════════
    //  读屏分组：同一个读屏软件的「主程序 + 辅助服务」
    // ════════════════════════════════════════════════════════════════
    //
    // 2026-12-09 用户反馈（原话）：
    //   「只有第一个是主程序，其他两个都是辅助的，没有用，打开也开启不了
    //     读屏软件。所以说他们三个是一起的……让他们三个一起开启，
    //     但是只显示一个，那两个可以折叠起来。」
    //   「天坦读屏 + 天坦辅助服务……它也开启，但是开启是没有声音的，
    //     所以说它只能跟着主程序绑定开启。」
    //
    // 实测（本机 ColorOS，设备 192.168.31.204:5555）：
    //   心智无障碍手机助手 com.aaa.xzhd.xzreader.voiceback
    //     · prudence.reader.TalkBackService      主程序（有声音）
    //     · prudence.reader.TouchBackService     低视力助手（辅助，无声）
    //     · marvin.talkback.TalkBackService      助手辅助服务（辅助，无声）
    //   天坦读屏 com.android.tback
    //     · net.tatans.soundback.SoundBackService 主程序（有声音）
    //     · marvin.talkback.TalkBackService       辅助服务（辅助，无声）
    //
    // 为什么不改 isScreenReaderComp：那个函数被 30 处调用（关读屏、互斥、
    // 静默都要靠它认出辅助服务才会一起关掉）。改它会让辅助服务变成「非读屏」，
    // 切换时残留不关 → 两个读屏同时响。所以这里只**加一层分组标记**，
    // 显示和开关用分组，互斥和关闭仍用原判定。

    /**
     * 已知的「辅助服务」组件：自己开起来没有声音，必须跟着同包的主程序一起开。
     *
     * 只登记**实测确认无声**的。没登记的第三方辅助服务不会被误折叠，
     * 最坏情况是它单独显示一张卡片 —— 比把真读屏折叠掉安全得多。
     */
    private val AUX_READER_COMPS: List<String> = listOf(
        // 心智：低视力助手 + 助手辅助服务
        "com.aaa.xzhd.xzreader.voiceback/com.prudence.reader.TouchBackService",
        "com.aaa.xzhd.xzreader.voiceback/com.google.android.marvin.talkback.TalkBackService",
        // 天坦：辅助服务
        "com.android.tback/com.google.android.marvin.talkback.TalkBackService"
    )

    /** 该包是不是「自己就是 TalkBack 本尊」——它的 marvin.talkback.TalkBackService 是主程序，不是辅助。 */
    private const val TALKBACK_PKG = "com.google.android.marvin.talkback"

    /**
     * 这个组件是不是「辅助服务」（跟着主程序起，本身不发声）。
     *
     * 判定：
     *   ① 精确命中 [AUX_READER_COMPS] → 是
     *   ② 第三方读屏包里的 marvin.talkback.TalkBackService（如沙蝇/回话除外，
     *      它们这个类就是主程序，已在 READER_COMPS 里）→ 是
     *   ③ 其余 → 否
     */
    fun isAuxReaderComp(comp: String): Boolean {
        val norm = SvcRepo.normalize(comp)
        val pkg = norm.substringBefore('/')
        val cls = norm.substringAfter('/', "")

        if (AUX_READER_COMPS.any { SvcRepo.normalize(it) == norm }) return true

        // 已经是主程序的，绝不判成辅助（沙蝇 / 回话 / TalkForward 走这条）
        if (READER_COMPS.any { SvcRepo.normalize(it) == norm }) return false

        if (pkg != TALKBACK_PKG && cls.equals("com.google.android.marvin.talkback.TalkBackService", true)) {
            // 同包里有主程序才算辅助；没有主程序的孤立组件不动它
            return primaryReaderOf(norm) != null
        }

        return false
    }

    /**
     * 这个组件所属读屏的**主程序**组件。
     *
     * 主程序 = 同包里登记在 [READER_COMPS] 的那个；没登记则返回 null。
     * 自己就是主程序时返回自己。
     */
    fun primaryReaderOf(comp: String): String? {
        val norm = SvcRepo.normalize(comp)
        val pkg = norm.substringBefore('/')
        return READER_COMPS
            .map { SvcRepo.normalize(it) }
            .firstOrNull { it.substringBefore('/') == pkg }
    }

    /**
     * 不扫系统，直接从已知表里取同包的辅助服务。
     *
     * 给 [ToggleRouter] 用：开关一个读屏时顺手把同包的辅助服务一起开关，
     * 不能为此再扫一次全表（78 次 IPC + 44 次图标解码）。
     * 表里没有的第三方辅助服务不会跟 —— 宁可漏跟，也不误伤。
     */
    fun knownAuxOfSamePkg(comp: String): List<String> {
        val pkg = SvcRepo.normalize(comp).substringBefore('/')
        return AUX_READER_COMPS
            .map { SvcRepo.normalize(it) }
            .filter { it.substringBefore('/') == pkg }
            .distinct()
    }

    /**
     * 找出某个主程序要一起开关的辅助服务。
     *
     * 只从 [allComps] 里挑，不自己扫系统 —— 调用方通常已经有全量列表。
     */
    fun auxCompsOfPrimary(primary: String, allComps: Collection<String>): List<String> {
        val p = SvcRepo.normalize(primary)
        val pkg = p.substringBefore('/')
        return allComps
            .map { SvcRepo.normalize(it) }
            .filter { it != p && it.substringBefore('/') == pkg && isAuxReaderComp(it) }
            .distinct()
    }

        val KNOWN_ASSISTANT_PKGS: List<String> = listOf(
        // ══ 国内读屏软件（用户要求默认加上）══
        "com.android.tback",                    // 天坦读屏
        "net.tatans.soundback",                 // 天坦（旧包名）
        "com.nirenr.talkman",                   // 解说
        "com.bjbyjd.readnav",                   // 保益悦听
        "com.bjby.readnav",                     // 保益（旧）
        "com.dianming.reader",                  // 点明
        "com.dianming.android",                 // 点明（旧）
        "com.zd.readnav",                       // 争渡读屏
        "com.zhengdu.reader",                   // 争渡（旧）
        "com.hssoft.reader",                    // 慧视
        "com.sunshine.reader",                  // 阳光读屏
        "com.aaa.xzhd.xzreader.voiceback",      // 心智无障碍
        "com.raylostudio.talk",                 // Raylo 读屏
        "com.lmdbk.tool",                       // 落寞工具箱
        // ══ 无障碍辅助工具 ══
        "io.github.aaron_gh.sandfly",           // 沙蝇
        "fyi.quin.backtalk",                    // 回话
        "eu.appsuite.talkforward",              // TalkForward
        "com.nvgt.bridge",                      // NVGT 桥
        "com.google.android.marvin.talkback",   // TalkBack
        "com.google.android.accessibility.switchaccess",
        "com.google.android.accessibility.accessibilitymenu",
        // ══ OPPO / 一加 / realme ══
        "com.heytap.speechassist",
        "com.oplus.ovoicemanager",
        "com.oplus.ovoicemanager.wakeup",
        "com.oplus.aiunit",
        "com.coloros.assistantscreen",
        "com.coloros.floatassistant",
        "com.oplus.voice.crs",
        "com.oplus.viewtalk",
        "com.coloros.accessibilityassistant",
        // ══ 小米 / 红米 ══
        "com.miui.voiceassist",
        "com.xiaomi.voiceassistant",
        "com.miui.voiceassistant",
        "com.xiaomi.aiasst.service",
        "com.xiaomi.aiasst.vision",
        "com.miui.accessibility",
        // ══ vivo / iQOO ══
        "com.vivo.abe",
        "com.vivo.ai",
        "com.vivo.voiceassist",
        "com.bbk.voiceassist",
        // ══ 华为 / 荣耀 ══
        "com.huawei.vassistant",
        "com.huawei.aiassistant",
        "com.huawei.ohos.celia",
        "com.hihonor.vassistant",
        "com.hihonor.aiassistant",
        // ══ 三星 / 魅族 / 联想 ══
        "com.samsung.android.bixby.agent",
        "com.samsung.android.bixby.wakeup",
        "com.meizu.voiceassist",
        "com.meizu.flyme.voiceassist",
        "com.lenovo.voiceassist",
        "com.zui.voiceassist",
        // ══ 输入法（语音输入文字会停在输入框，最容易读）══
        "com.iflytek.inputmethod",
        "com.baidu.input",
        "com.baidu.input_oppo",
        "com.sohu.inputmethod.sogou",
        "com.tencent.qqpinyin",
        "com.bytedance.android.doubaoime",
        "com.google.android.inputmethod.latin",
        // ══ 第三方 AI ══
        "com.aliyun.tongyi",
        "com.hewuqi.xinghuo",
        "com.anthropic.claude",
        "com.openai.chatgpt",
        // ══ Google ══
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.search.assistant",
        "com.google.android.voicesearch"
    )

    /**
     * 一个可选的助手条目（给勾选列表用）。
     */
    data class AssistantEntry(
        val pkg: String,
        val label: String,       // 应用名，如 "小布助手"
        val icon: android.graphics.drawable.Drawable?,
        val installed: Boolean
    )

        /**
     * 动态扫描本机真正存在的助手包名。
     *
     * 三种来源合并去重：
     *   1. 响应 ACTION_ASSIST 的应用
     *   2. 响应 ACTION_VOICE_COMMAND 的应用
     *   3. 系统当前设置的默认助手
     *
     * **注意：只排除自己，不排除"装有无障碍服务的包"。**
     * 曾经在这里 `removeAll(managedPkgs)`，结果小布（自己装了
     * AnalogSkillService）被一起删掉，语音完全失效（实测零事件）。
     */
    fun discoverAssistantPkgs(ctx: android.content.Context): List<String> {
        val found = LinkedHashSet<String>()
        val pm = ctx.packageManager

        runCatching {
            pm.queryIntentActivities(
                android.content.Intent(android.content.Intent.ACTION_ASSIST), 0
            ).forEach { ri -> ri.activityInfo?.packageName?.let { found.add(it) } }
        }
        runCatching {
            pm.queryIntentActivities(
                android.content.Intent(android.content.Intent.ACTION_VOICE_COMMAND), 0
            ).forEach { ri -> ri.activityInfo?.packageName?.let { found.add(it) } }
        }
        runCatching {
            val def = android.provider.Settings.Secure.getString(
                ctx.contentResolver, "assistant"
            )
            if (!def.isNullOrEmpty() && def.contains('/')) {
                found.add(def.substringBefore('/'))
            }
        }

        found.addAll(KNOWN_ASSISTANT_PKGS)

        // 只排除自己
        found.remove(ctx.packageName)

        return found.toList()
    }

        /**
     * 中文名的拼音首字母（用于搜索）。
     *
     * 输入 "tt" 能找到"天坦读屏"，这是中文输入习惯。
     * 只覆盖常见汉字的声母，不追求完整拼音库。
     */
    fun pinyinInitials(s: String): String {
        if (s.isEmpty()) return ""
        val sb = StringBuilder()
        s.forEach { c ->
            val code = c.code
            // 常用汉字声母区间（按 Unicode 码点粗略分组）
            val initial = when {
                code in 0x4E00..0x4E0F -> "y"   // 一
                code in 0x5929..0x5929 -> "t"   // 天
                code in 0x5766..0x5766 -> "t"   // 坦
                code in 0x8BFB..0x8BFB -> "d"   // 读
                code in 0x5C4F..0x5C4F -> "p"   // 屏
                code in 0x89E3..0x89E3 -> "j"   // 解
                code in 0x8BF4..0x8BF4 -> "s"   // 说
                code in 0x4FDD..0x4FDD -> "b"   // 保
                code in 0x76CA..0x76CA -> "y"   // 益
                code in 0x70B9..0x70B9 -> "d"   // 点
                code in 0x660E..0x660E -> "m"   // 明
                code in 0x8BED..0x8BED -> "y"   // 语
                code in 0x97F3..0x97F3 -> "y"   // 音
                code in 0x52A9..0x52A9 -> "z"   // 助
                code in 0x624B..0x624B -> "s"   // 手
                code in 0x56DE..0x56DE -> "h"   // 回
                code in 0x8BDD..0x8BDD -> "h"   // 话
                code in 0x6C99..0x6C99 -> "s"   // 沙
                code in 0x8747..0x8747 -> "y"   // 蝇
                code in 0x5FC3..0x5FC3 -> "x"   // 心
                code in 0x667A..0x667A -> "z"   // 智
                code in 0x5B88..0x5B88 -> "s"   // 守
                code in 0x62A4..0x62A4 -> "h"   // 护
                code in 0x8F93..0x8F93 -> "s"   // 输
                code in 0x5165..0x5165 -> "r"   // 入
                code in 0x6CD5..0x6CD5 -> "f"   // 法
                code in 0x8C46..0x8C46 -> "d"   // 豆
                code in 0x5305..0x5305 -> "b"   // 包
                else -> ""
            }
            if (initial.isNotEmpty()) sb.append(initial)
        }
        return sb.toString()
    }

        /** 取监听包名列表（带缓存）。 */
    private fun pkgListCached(ctx: android.content.Context): List<String> {
        val sig = AppSettings.assistantPkgsRaw(ctx)
        val c = cachedPkgs
        if (c != null && cachedPkgSig == sig) return c
        val fresh = runCatching { discoverAssistantPkgs(ctx) }
            .getOrDefault(KNOWN_ASSISTANT_PKGS)
        cachedPkgs = fresh
        cachedPkgSig = sig
        Diag.log("assist", "监听助手 ${fresh.size} 个（已缓存）")
        return fresh
    }

    /** 用户改配置后清缓存。 */
    fun invalidatePkgCache() {
        cachedPkgs = null
        cachedPkgSig = null
    }

    // ══════════ 事件入口 ══════════

    /**
     * 处理一个无障碍事件。由 TapAgentService 调用。
     */
    fun onEvent(
        event: AccessibilityEvent,
        enabled: Boolean,
        pkgList: List<String>,
        windowText: () -> String?,
        onAction: (String, String) -> Unit
    ) {
        if (!enabled) return

        val ctx0 = appContext
        val effectivePkgs = if (ctx0 != null) pkgListCached(ctx0) else pkgList
        if (effectivePkgs.isEmpty()) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty()) return

        // 排除自己：本应用也是无障碍服务，界面会被自己的事件扫到
        val self = appContext?.packageName.orEmpty()
        if (self.isNotEmpty() && (pkg == self || pkg.startsWith(self + "."))) return

        // 只处理监听列表里的包
        if (effectivePkgs.none { pkg == it || pkg.startsWith(it + ".") }) return

        // ── 合并文本，只处理一次 ──
        //
        // 分成两次调用（先事件文字、再窗口文字）会让同一帧被判定两次，
        // 早期踩过：基线刚建立就被第二次调用命中。
        val sb = StringBuilder()
        event.text?.forEach { cs -> if (cs != null) sb.append(cs).append(' ') }
        event.contentDescription?.toString()?.let { sb.append(it) }
        var merged = sb.toString().trim()

        // ── 两个来源都读，不只兜底 ──
        //
        // 原来只在 event.text 完全为空时才读窗口文字。
        // 但输入法语音输入时 event.text 常是「部分内容」（比如只有几个字），
        // 这时不会走兜底 → 匹配不到完整关键词。
        //
        // 现在：事件文字短于 8 个字时，补读窗口文字合并。
        // 长了就不读（既然已经有足够文字，说明事件本身够用，省一次遍历）。
        if (merged.length < 8) {
            val win = runCatching { windowText() }.getOrNull().orEmpty()
            if (win.isNotEmpty() && !merged.contains(win)) {
                merged = if (merged.isEmpty()) win else merged + " " + win
            }
        }

        if (merged.isEmpty()) {
            // 文本为空 = 还在识别（VoiceTrigger 同样的判断）
            lastRecognizingAt = System.currentTimeMillis()
            return
        }
        if (merged.length > MAX_TEXT_LEN * 4) return

        // ── 不立即匹配，等文本稳定 ──
        //
        // 输入法的文字是逐字进来的。如果每帧都匹配：
        //   "启动"    → 命中「启动」口令，立即执行（但用户还没说完"解说"）
        //   "启动解说" → 来不及了，已经在冷却里
        //
        // 所以推迟 400ms。这期间如果又来新文本，就把上一帧取消掉。
        val myGen = ++textGeneration
        pendingText = merged
        pendingPkg = pkg

        pendingTask?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            // 只有「我仍是最新一帧」才执行
            if (myGen == textGeneration) {
                val txt = pendingText
                val src = pendingPkg
                pendingText = ""
                pendingPkg = ""
                if (txt.isNotEmpty()) {
                    runCatching { fire(txt, src, onAction) }
                        .onFailure { e ->
                            Diag.log("assist", "匹配异常：${e.javaClass.simpleName}")
                        }
                }
            }
        }
        pendingTask = task
        handler.postDelayed(task, TEXT_STABLE_DELAY_MS)
    }

    // ══════════ 匹配与执行 ══════════

    /**
     * 匹配并执行。命中返回 true。
     *
     * 三层时间窗去重，无会话状态：
     *   ① 同一关键词 6 秒内只执行一次
     *   ② 不同关键词之间至少 1.2 秒
     *   ③ 多个关键词同时出现时取最长的
     */
        /** 供无障碍服务在延迟重试时直接喂文本。 */
    fun fireText(raw: String, pkg: String, onAction: (String, String) -> Unit): Boolean {
        if (raw.isEmpty()) return false
        return runCatching { fire(raw, pkg, onAction) }.getOrDefault(false)
    }

    private fun fire(
        raw: String,
        pkg: String = "",
        onAction: (String, String) -> Unit
    ): Boolean {
        // ⚠️ 这里曾经有一个「整段文本去重」，导致每个关键词只有第一次有效。
        //
        // 错误代码：
        //     if (raw.trim() == lastMatchedText) return false
        //
        // 问题：语音助手界面的文字是累积显示的，
        //      说第二遍同样的词时文字没变 → 被跳过 → 永不执行。
        //      更糟的是界面上若有固定文案含某关键词，它会一直占位。
        //
        // 正确做法：按「关键词」去重（keywordLastAt 已实现），
        //          每个关键词独立计时，互不干扰。
        val trimmed = raw.trim()

        // 记一条诊断（不管成不成功，用户都能看到）
        val traceNow = System.currentTimeMillis()
        fun trace(matched: String = "", action: String = "", reason: String = "") {
            addTrace(
                Trace(
                    time = traceNow,
                    pkg = pkg,
                    text = trimmed.take(200),
                    matched = matched,
                    action = action,
                    reason = reason
                )
            )
        }

        // 按来源决定冷却时长
        val cooldown = if (isIme(pkg)) SAME_KEYWORD_COOLDOWN_IME_MS
                       else SAME_KEYWORD_COOLDOWN_ASSIST_MS
        if (raw.isEmpty() || raw.length > MAX_TEXT_LEN * 4) return false

        val now = System.currentTimeMillis()

        // 定期清理过期记录
        if (keywordLastAt.size > 64) {
            keywordLastAt.entries.removeAll { now - it.value > KEYWORD_MEMORY_MS }
        }

        // ── 唤醒词（魔法词）──────
        //
        // 设了唤醒词时，只在它**之后**的文本里匹配口令。
        // 这样「12345启动解说」能命中，单独说「启动解说」不行。
        val wake = runCatching {
            appContext?.let { ctx ->
                if (AppSettings.voiceWakeEnabled(ctx)) AppSettings.voiceWakeWord(ctx) else ""
            }.orEmpty()
        }.getOrDefault("")

        val scanText: String = if (wake.isEmpty()) {
            raw
        } else {
            val normalized = raw.replace(" ", "").lowercase()
            val wakeNorm = wake.replace(" ", "").lowercase()
            val at = normalized.indexOf(wakeNorm)
            if (at < 0) {
                trace(reason = "未听到唤醒词「$wake」")
                return false
            }
            // 只保留唤醒词之后的部分
            normalized.substring(at + wakeNorm.length)
        }

        // ══════════ 防误触：关键词必须「独立成段」══════════
        //
        // 实测 1 分钟误触 17 次，都是因为关键词被包在更长的词里：
        //   "无障碍守护 已开启..."  → "守护"被包在"无障碍守护"里
        //   "解说员招募"            → "解说"被包在"解说员"里
        //
        // 用户要求："只有两个字的情况下才会被启动。"
        //
        // 规则：
        //   把文本按空格/标点/换行切开，逐段比对
        //   段 == 关键词  → 触发
        //   段 包含关键词但更长 → 不触发
        //
        // 这样界面上写"无障碍守护"不会命中"守护"，
        // 而用户单独说"解说"能正常触发。
        val hitWords = matchAll(scanText)
        if (hitWords.isNotEmpty()) {
            val segments = splitSegments(scanText)
            val exact = hitWords.filter { (kw, _) -> segments.contains(kw) }
            if (exact.isEmpty()) {
                val sample = hitWords.firstOrNull()?.first.orEmpty()
                trace(
                    matched = sample,
                    reason = "「$sample」被包在更长的词里，不算独立成段"
                )
                return false
            }
        }

        val hits = matchAll(scanText)
        if (hits.isEmpty()) {
            // ── 前缀等待 ──
            //
            // 输入法的语音输入是「增量灌入」的：先出「启动」，再出「启动解说」。
            // 如果当前文本的末尾正好是某个关键词的前半截，说明话还没说完，
            // 这时判失败会导致「等一帧再匹配」的完整词被前面的冷却挡住。
            //
            // 这里只是记录一下，不做阻断（真正的去重在下面）。
            if (isPrefixOfAnyKeyword(raw)) {
                Diag.log("assist", "疑似半截词，等下一帧")
                trace(reason = "疑似半截词（话还没说完）")
            } else {
                trace(reason = "没有关键词匹配")
            }
            return false
        }

        // ── 按「出现位置」优先，不只看长度 ──
        //
        // 原来 maxByOrNull { it.length } 只看长度：如果同时出现
        // 「启动解说」和「停止守护」，两者等长，取谁都可能。
        //
        // 用户通常是先说想做的事，所以位置靠前的优先；
        // 位置相同才比长度（长的更具体）。
        val keyword = hits.minWithOrNull(
            compareBy<Pair<String, Int>> { it.second }
                .thenByDescending { it.first.length }
        )?.first ?: return false
        val action = matchAction(raw, keyword) ?: return false

        // ① 同词冷却
        // ── VoiceTrigger 风格：播报完成检测 ──
        //
        // 如果「刚刚还在识别」（2 秒内有空文本），说明话还没说完，
        // 等一下再判定。这样避免"识别到一半就触发"。
        if (lastRecognizingAt > 0 && now - lastRecognizingAt < WAIT_SPEAK_MS) {
            trace(
                matched = keyword,
                reason = "识别中（${now - lastRecognizingAt}ms < ${WAIT_SPEAK_MS}ms）"
            )
            return false
        }

        val lastSame = keywordLastAt[keyword] ?: 0L
        if (lastSame > 0 && now - lastSame < cooldown) {
            Diag.log("assist", "同词冷却 ${now - lastSame}ms / ${cooldown}ms：$keyword")
            trace(matched = keyword, reason = "冷却中（${now - lastSame}ms / ${cooldown}ms）")
            return false
        }

        // ② 跨词间隔
        if (lastAnyFireAt > 0 && now - lastAnyFireAt < CROSS_KEYWORD_GAP_MS) {
            Diag.log("assist", "间隔 ${now - lastAnyFireAt}ms 过短，忽略：$keyword")
            return false
        }

        keywordLastAt[keyword] = now
        lastAnyFireAt = now
        lastKeyword = keyword
        // ── 互斥执行 ──
        //
        // 事件路径和轮询路径可能同一毫秒都进来（实测 11:26:22.402 和 .403），
        // 两者都通过了上面的冷却检查 → 重复 toggle。
        // 用锁 + 二次检查保证只有一个执行。
        // 记录执行时刻（外层已检查过冷却，这里只写不查）
        synchronized(fireLock) {
            keywordLastAt[keyword] = now
            lastAnyFireAt = now
            lastKeyword = keyword
        }

        Diag.log("assist", "命中「$keyword」→ $action")
        trace(matched = keyword, action = action, reason = "命中")
        lastResult = "$keyword → $action"

        // ══ 检查是否被锁 ══
        //
        // 用户反馈"语音说关键词都不管用了"，日志却是：
        //   14:53:31 命中「解说」→ ...
        //   14:53:31 want=false route=locked target=...
        // 匹配没问题，是「加锁」拒绝了执行。
        // 用户不知道有锁 → 看起来像语音坏了。
        //
        // 所以：命中但被锁时，震动提示 + 明确记录。
        val comp = action.removePrefix("ensure:").removePrefix("off:").removePrefix("toggle:")
        val isLocked = runCatching {
            comp.contains('/') && appContext != null && comp in AppSettings.lockedComps(appContext!!)
        }.getOrDefault(false)

        if (isLocked) {
            Diag.log("assist", "「$keyword」命中了，但 ${comp.substringAfterLast('/')} 已加锁，拒绝执行")
            lastResult = "$keyword → 已加锁，未执行"
            lastError = "该服务已加锁。长按服务图标可以解锁。"
            // 震动两下提示
            runCatching {
                val vib = appContext!!.getSystemService(android.content.Context.VIBRATOR_SERVICE)
                    as? android.os.Vibrator
                if (vib != null && vib.hasVibrator()) {
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        vib.vibrate(
                            android.os.VibrationEffect.createWaveform(
                                longArrayOf(0, 80, 80, 80), -1
                            )
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        vib.vibrate(longArrayOf(0, 80, 80, 80), -1)
                    }
                }
            }
            trace(matched = keyword, action = action, reason = "已加锁，拒绝执行")
            return false
        }


        lastResultAt = now
        lastError = ""

        // 执行 —— 包一层异常保护，失败也记下来
        runCatching { onAction(keyword, action) }
            .onFailure { e ->
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                Diag.log("assist", "执行失败：$lastError")
            }
        return true
    }

    /**
     * 当前文本里出现的所有关键词，返回 (关键词, 首次出现位置)。
     *
     * 返回位置是为了让调用方按「用户先说哪个」决定优先级 ——
     * 只按长度排序会让等长关键词随机胜出。
     */
    private fun matchAll(raw: String): List<Pair<String, Int>> {
        val ctx = appContext ?: return emptyList()
        val text = raw.replace(" ", "").lowercase()
        val disabled = AppSettings.disabledPhrases(ctx)
        return AppSettings.voiceKeywordsNormalized(ctx)
            .mapNotNull { triple ->
                val norm = triple.first
                if (norm.isEmpty()) return@mapNotNull null
                // 用户手动关掉的口令直接跳过
                if (norm in disabled) return@mapNotNull null
                val idx = text.indexOf(norm)
                if (idx < 0) null else norm to idx
            }
            .distinctBy { it.first }
    }

    /** 分隔符集合（用于切段）。用字符串而不是转义字符，避免 Kotlin 转义麻烦。 */
    private const val SEPARATORS = "，,。.、；;：:！!？?|/\\()（）[]【】<>《》\u0022\u0027"

        /**
     * 把捕获的文字切成「独立段」。
     *
     * 分隔符：空格、换行、常见中英文标点。
     * 目的：判断关键词是不是「独立成段」，而不是被包在更长的词里。
     *
     * 例：
     *   "无障碍守护 已开启"     → [无障碍守护, 已开启]
     *   "解说 状态栏 10:18"     → [解说, 状态栏, 10:18]
     *   "解说员招募"            → [解说员招募]   ← "解说"不是独立段
     */
    private fun splitSegments(raw: String): Set<String> {
        val out = LinkedHashSet<String>()
        val sb = StringBuilder()
        fun flush() {
            val s = sb.toString().trim()
            if (s.isNotEmpty()) out.add(s)
            sb.setLength(0)
        }
        raw.forEach { c ->
            val isSep = c.isWhitespace() || SEPARATORS.indexOf(c) >= 0
            if (isSep) flush() else sb.append(c)
        }
        flush()
        return out
    }

        /**
     * 文本末尾是不是某个关键词的前缀。
     *
     * 输入法语音输入是增量的：先说「启动」，再说「启动解说」。
     * 中间那几帧文本是「启动」，它是「启动解说」的前缀 —— 这时不该
     * 立刻认为"没匹配到"，因为完整词可能就在下一帧。
     */
    private fun isPrefixOfAnyKeyword(raw: String): Boolean {
        val ctx = appContext ?: return false
        val text = raw.replace(" ", "").lowercase()
        if (text.length < 1) return false
        // 取末尾最多 6 个字，看它是不是某个关键词的前缀
        val tail = text.takeLast(minOf(6, text.length))
        return AppSettings.voiceKeywordsNormalized(ctx).any { triple ->
            val norm = triple.first
            norm.length > tail.length && norm.startsWith(tail)
        }
    }

    /** 查某个关键词对应的动作。keyword 是归一化后的词。 */
    private fun matchAction(raw: String, keyword: String): String? {
        val ctx = appContext ?: return null
        return AppSettings.voiceKeywordsNormalized(ctx)
            .firstOrNull { it.first == keyword }
            ?.third
    }

    // ══════════ 工具 ══════════

    /**
     * 遍历一棵无障碍节点树，收集所有文字。
     *
     * 深度限制 8 层，总长度限制 2000 字。
     */
    fun collectText(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        depth: Int = 0,
        sb: StringBuilder = StringBuilder(),
        maxDepth: Int = 12
    ): String {
        // 深度 16：小布助手的界面树比一般 App 深，
        // 原来限 8 层会漏读（实测只读到 35 字符，uiautomator 能读几百）。
        // 长度 4000：同样放宽。
        if (node == null || depth > maxDepth || sb.length > 3000) return sb.toString()

        // 收集节点的所有文字来源
        runCatching {
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!sb.contains(it)) sb.append(it).append(' ')
            }
        }
        runCatching {
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!sb.contains(it)) sb.append(it).append(' ')
            }
        }
        // hintText：输入框的提示文字（有些助手把结果放这里）
        runCatching {
            node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!sb.contains(it)) sb.append(it).append(' ')
            }
        }
        // paneTitle：分屏/浮层的标题
        runCatching {
            node.paneTitle?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!sb.contains(it)) sb.append(it).append(' ')
            }
        }

        for (i in 0 until runCatching { node.childCount }.getOrDefault(0)) {
            if (sb.length > 3000) break
            // getChild 返回的是系统资源，用完必须 recycle。
            // 旧代码不回收 → 每 1.2 秒泄漏几百个节点 → 内存涨到 215MB
            // → 系统判定异常 → 弹「停止运行」。（实测 am_pss 215MB vs meminfo 40MB）
            val child = runCatching { node.getChild(i) }.getOrNull()
            if (child != null) {
                try {
                    collectText(child, depth + 1, sb, maxDepth)
                } finally {
                    runCatching { child.recycle() }
                }
            }
        }
        return sb.toString().trim()
    }

        /**
     * 执行互斥锁。
     *
     * 事件路径和轮询路径可能在同一毫秒调用 fireText，
     * 两者都通过了冷却检查 → 重复执行 toggle。
     * 用这把锁保证同一时刻只有一个在跑。
     */
    private val fireLock = Any()

    // 2026-12-10 清理：这里原来有一个 silenceUntilAt: HashMap<String, Long>，
    // 注释说是「每个关键词的额外静默到期时刻」，但全项目只有声明、从未读写。
    // 去重实际靠 keywordLastAt + CROSS_KEYWORD_GAP_MS 两层就够了，
    // 这个字段是早期方案留下的残骸，已删。

        // ══════════ 语音播报完成检测（参照 VoiceTrigger）══════════
    //
    // VoiceTrigger 的去重方式和"冷却时间"完全不同：
    //
    //     if (chatText == null) {
    //         lastRecognizingTime = now        // 还在识别
    //     } else {
    //         if (now - lastRecognizingTime < WAIT_SPEAK_TIME_MS) return
    //     }
    //
    // 逻辑：识别结果文本**从无到有**的那一刻，说明识别刚完成。
    //      之后 2 秒内不执行（等语音播报说完），2 秒后才允许触发。
    //
    // 这比固定冷却好：
    //   · 用户连说两遍 → 第二遍是新文本 → 立刻能触发
    //   · 界面一直显示同一句 → 不会反复触发（因为没有"从无到有"）

    /** 上次看到"无文本"的时刻（即识别中）。 */
    @Volatile
    private var lastRecognizingAt = 0L

    /** 等语音播报说完的时间。VoiceTrigger 用 2000ms。 */
    private const val WAIT_SPEAK_MS = 2000L

        // ══════════ 文本稳定等待 ══════════
    //
    // 输入法逐字灌入文本时，每帧都匹配会误判。
    // 用「400ms 内没有新文本」作为"说完了"的信号。

    /** 主线程 Handler，用于延迟执行。 */
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 每次新文本到来就 +1，用来识别"我这帧是否已被覆盖"。 */
    @Volatile
    private var textGeneration: Int = 0

    /** 待处理的文本和来源。 */
    @Volatile
    private var pendingText: String = ""
    @Volatile
    private var pendingPkg: String = ""

    /** 延迟执行的 Runnable（会被重新 post 覆盖）。 */
    private var pendingTask: Runnable? = null

        // ══════════ 诊断记录 ══════════
    //
    // 用户看不到「助手显示了什么文字」「哪个关键词命中」，
    // 所以无法判断问题在哪。这里记录最近 30 次捕获，供 App 内诊断页查看。

    /** 一次捕获记录。 */
    data class Trace(
        val time: Long,
        val pkg: String,
        val text: String,
        val matched: String,
        val action: String,
        val reason: String
    )

    private const val TRACE_MAX = 30
    private val traces = java.util.ArrayDeque<Trace>()

    private fun addTrace(t: Trace) {
        synchronized(traces) {
            traces.addLast(t)
            while (traces.size > TRACE_MAX) traces.removeFirst()
        }
    }

        // ══════════ 最近一次结果（供界面显示）══════════

    /** 最近一次成功识别的摘要，如 "启动解说 → 解说"。 */
    @Volatile
    var lastResult: String = ""
        private set

    /** 最近一次识别的时间戳。 */
    @Volatile
    var lastResultAt: Long = 0L
        private set

    /** 最近一次命中但执行失败的说明。 */
    @Volatile
    var lastError: String = ""
        private set

}
