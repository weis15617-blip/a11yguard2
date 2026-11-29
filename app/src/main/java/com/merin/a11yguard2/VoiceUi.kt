package com.merin.a11yguard2

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 语音相关界面。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么单独一个文件
 * ══════════════════════════════════════════════════════════════════
 *
 * 这些界面原来是塞在 MainActivity 里的（3200+ 行）。
 * 每次改都要在巨长的文件里做字符串替换，结果花括号嵌套被搞乱、
 * 编译报莫名其妙的 "Unresolved reference dp"，最后整文件报废。
 *
 * 现在独立成文件：
 *   · 界面逻辑与 Activity 生命周期分离
 *   · 改动范围可控，出错只影响本文件
 *   · 每个界面一个方法，写完立刻能编译验证
 *
 * ══════════════════════════════════════════════════════════════════
 * 界面清单
 * ══════════════════════════════════════════════════════════════════
 *
 *  showKeywords      语音关键词编辑（左折叠 + 右删除 + 复选框 + 加词）
 *  showAssistants    选择要监听的助手（勾选列表，显示应用名）
 *  showWakeWord      唤醒词（魔法词）
 *  showSearch        搜索本机应用，加入监听
 */
object VoiceUi {

    // ── 配色（与主界面一致）──
    private const val C_BG = "#0E1215"
    private const val C_CARD = "#161C21"
    private const val C_CARD2 = "#1C2329"
    private const val C_TEXT = "#E3E8EA"
    private const val C_SUB = "#9BAAAF"
    private const val C_GREEN = "#4CAF7D"
    private const val C_ORANGE = "#E8845C"

    private fun dp(c: Context, v: Int): Int =
        (v * c.resources.displayMetrics.density).toInt()

    // ══════════════════════════════════════════════════════════════
    // 语音关键词编辑
    // ══════════════════════════════════════════════════════════════

    /** 一条关键词。 */
    private data class Kw(val phrase: String, val comp: String, val start: Boolean)

    /**
     * 语音关键词编辑界面。
     *
     * 布局（按用户要求）：
     *
     *     ▸ 解说Max（2）                     ×
     *     ▾ 天坛读屏（3）                    ×
     *         ☑ 启动天坛  ▸启动
     *         ☑ 停止天坛  ▸停止
     *         ☐ 北京天坛  ▸启动
     *         + 加关键词
     */
    fun showKeywords(activity: android.app.Activity) {
        val c = activity

        // ══ 关键：SvcRepo.all() 必须异步 ══
        //
        // 它内部有 44 次 loadIcon()（读 PNG + 解码）+ 90 次 IPC，
        // 全程占主线程 → 打开对话框就 ANR（用户反馈"一改关键词就停止运行"）。
        //
        // 改成：先显示进度条，后台加载，完成后构建界面。
        val progress = android.app.ProgressDialog(c).apply {
            setMessage("正在读取无障碍服务…")
            setCancelable(false)
            show()
        }

        Thread {
            val svcRows = runCatching {
                // 预热图标缓存（这一步最慢，放后台）
                SvcRepo.all(c)
            }.getOrDefault(emptyList())

            c.runOnUiThread {
                runCatching { progress.dismiss() }
                buildKeywordsDialog(c, svcRows)
            }
        }.start()
    }

    /**
     * 构建关键词对话框（在服务列表已就绪后调用）。
     */
    private fun buildKeywordsDialog(
        c: android.content.Context,
        svcRows: List<SvcRow>
    ) {
        val svcByComp = svcRows.associateBy { SvcRepo.normalize(it.comp) }

        fun parseAction(action: String): Pair<String, Boolean>? = when {
            action == "master" -> "master" to false
            action == "ensure:master" -> "master" to true
            action.startsWith("ensure:") -> action.removePrefix("ensure:") to true
            action.startsWith("off:") -> action.removePrefix("off:") to false
            action.contains('/') -> action to false
            else -> null
        }

        // 读现有配置
        val items = ArrayList<Kw>()
        AppSettings.voiceKeywords(c).forEach { (phrase, action) ->
            parseAction(action)?.let { items.add(Kw(phrase, it.first, it.second)) }
        }
        // 没配置过 → 给已启用的服务生成默认两条
        if (items.isEmpty()) {
            svcRows.filter { it.enabled }.forEach { row ->
                val comp = SvcRepo.normalize(row.comp)
                val short = row.label.take(2)
                items.add(Kw("启动$short", comp, true))
                items.add(Kw("停止$short", comp, false))
            }
        }

        // 限制同时展开的组数：44 个服务全展开会创建 200+ 个 View，
        // 主线程卡顿。只允许同时展开 3 个。
        val expanded = object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                if (size >= 3) {
                    // 超限时移除最早的一个
                    val first = firstOrNull()
                    if (first != null) remove(first)
                }
                return super.add(element)
            }
        }
        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6))
        }

        // 用户自定义的别名（在「选择要监听的语音助手」里改的）
        fun aliasesNow(): Map<String, String> =
            runCatching { AppSettings.assistantAliases(c) }.getOrDefault(emptyMap())

        fun displayName(comp: String): String = when {
            comp == "master" -> "守护服务"
            else -> {
                // ① 优先用用户改过的别名
                //    直接用 comp 的包名（comp 形如 "pkg/cls"），
                //    不依赖 svcByComp —— 缓存/时序问题会导致查不到
                val pkg = comp.substringBefore('/')
                val alias = runCatching { AppSettings.assistantAliases(c)[pkg] }.getOrNull()
                if (!alias.isNullOrBlank()) {
                    alias
                } else {
                    // ② 系统应用名
                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                        // ③ 服务类名
                        ?: comp.substringAfterLast('/')
                }
            }
        }

        // rebuild 需要能自引用，用 lateinit var
        lateinit var rebuild: () -> Unit

        rebuild = {
            container.removeAllViews()

            container.addView(TextView(c).apply {
                text = "点服务名展开收起。勾选要用的关键词，× 删除该服务的全部关键词。"
                textSize = 12f
                setTextColor(Color.parseColor(C_SUB))
                setPadding(0, dp(c, 4), 0, dp(c, 10))
            })

            // 按服务聚合
            val grouped = LinkedHashMap<String, MutableList<Kw>>()
            items.forEach { grouped.getOrPut(it.comp) { ArrayList() }.add(it) }

            // 显示范围：有词的 + 本机已启用的 + 守护
            val shown = LinkedHashSet<String>()
            shown.addAll(grouped.keys)
            svcRows.filter { it.enabled }.forEach { shown.add(SvcRepo.normalize(it.comp)) }
            shown.add("master")

            shown.forEach { comp ->
                val list = grouped[comp] ?: ArrayList()
                val isOpen = comp in expanded

                // ── 标题行 ──
                val head = LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val title = TextView(c).apply {
                    text = "${if (isOpen) "▾" else "▸"} ${displayName(comp)}（${list.size}）"
                    textSize = 15f
                    setTextColor(Color.parseColor(C_TEXT))
                    setPadding(dp(c, 4), dp(c, 11), dp(c, 8), dp(c, 11))
                    isClickable = true
                    isFocusable = true
                    contentDescription =
                        "${displayName(comp)}，${list.size} 个关键词。点按${if (isOpen) "收起" else "展开"}"
                    setOnClickListener {
                        if (isOpen) expanded.remove(comp) else expanded.add(comp)
                        rebuild()
                    }
                    // 长按 → 改这个服务的显示名
                    setOnLongClickListener {
                        val pkg = svcByComp[comp]?.pkg ?: comp.substringBefore('/')
                        val curAlias = aliasesNow()[pkg].orEmpty()
                        val eb = EditText(c).apply {
                            setText(curAlias.ifEmpty { displayName(comp) })
                            hint = "想叫什么就写什么，比如「毛毯」"
                            textSize = 16f
                            setSingleLine(true)
                        }
                        AlertDialog.Builder(c)
                            .setTitle("改服务名")
                            .setMessage(
                                "只改这里显示的名字，不影响实际服务。\n" +
                                    "留空 = 恢复系统应用名。\n\n" +
                                    "和「选择要监听的语音助手」里的名字是同一个。"
                            )
                            .setView(eb)
                            .setPositiveButton("保存") { _, _ ->
                                val name = eb.text.toString().trim()
                                AppSettings.setAssistantAlias(c, pkg, name)
                                AssistantBridge.invalidatePkgCache()
                                // 立即更新标题：直接用输入的名字，不经过 displayName
                                // （displayName 可能因缓存读到旧值）
                                val shown = if (name.isBlank()) {
                                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                                        ?: comp.substringAfterLast('/')
                                } else {
                                    name
                                }
                                val arrow = if (isOpen) "\u25BE" else "\u25B8"
                                text = "$arrow $shown（${list.size}）"
                                contentDescription = "$shown，${list.size} 个关键词"
                                toast(c, "已改名为「$shown」")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                        true
                    }
                }
                head.addView(title, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))

                // ── 改名按钮（✎）──
                // 长按有时不灵，给一个明确的按钮
                val renameBtn = TextView(c).apply {
                    text = "\u270E"
                    textSize = 17f
                    setTextColor(Color.parseColor(C_GREEN))
                    setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "改${displayName(comp)}的名字"
                    setOnClickListener {
                        val pkg = comp.substringBefore('/')
                        val eb = EditText(c).apply {
                            setText(AppSettings.assistantAliases(c)[pkg] ?: displayName(comp))
                            hint = "想叫什么就写什么，比如「毛毯」"
                            textSize = 16f
                            setSingleLine(true)
                        }
                        AlertDialog.Builder(c)
                            .setTitle("改服务名")
                            .setMessage(
                                "只改这里显示的名字，不影响实际服务。\n" +
                                    "留空 = 恢复系统应用名。"
                            )
                            .setView(eb)
                            .setPositiveButton("保存") { _, _ ->
                                val name = eb.text.toString().trim()
                                AppSettings.setAssistantAlias(c, pkg, name)
                                AssistantBridge.invalidatePkgCache()
                                val shown = if (name.isBlank()) {
                                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                                        ?: comp.substringAfterLast('/')
                                } else name
                                val arrow = if (isOpen) "\u25BE" else "\u25B8"
                                title.text = "$arrow $shown（${list.size}）"
                                title.contentDescription = "$shown，${list.size} 个关键词"
                                toast(c, "已改名为「$shown」")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
                head.addView(renameBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))

                val del = TextView(c).apply {
                    text = "×"
                    textSize = 19f
                    setTextColor(Color.parseColor(C_ORANGE))
                    setPadding(dp(c, 14), dp(c, 8), dp(c, 10), dp(c, 8))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "删除${displayName(comp)}的全部关键词"
                    setOnClickListener {
                        if (list.isEmpty()) {
                            toast(c, "${displayName(comp)} 还没有关键词")
                        } else {
                            AlertDialog.Builder(c)
                                .setTitle("删除 ${displayName(comp)}？")
                                .setMessage("会删掉它的 ${list.size} 个关键词。")
                                .setPositiveButton("删除") { _, _ ->
                                    items.removeAll(list.toMutableList())
                                    rebuild()
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                }
                head.addView(del)
                container.addView(head)

                // 分隔线只在展开时加（折叠时省一个 View，18 组省 18 个）
                if (!isOpen) return@forEach

                container.addView(View(c).apply {
                    setBackgroundColor(Color.parseColor(C_CARD2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)
                    )
                })

                // ── 展开：关键词行 ──
                list.forEach { kw ->
                    var phraseTv: TextView? = null

                    val row = LinearLayout(c).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(c, 22), dp(c, 2), 0, dp(c, 2))
                    }

                    val cb = CheckBox(c).apply {
                        isChecked = AppSettings.isPhraseEnabled(c, kw.phrase)
                        contentDescription = "启用关键词「${kw.phrase}」"
                        setOnCheckedChangeListener { _, checked ->
                            AppSettings.setPhraseEnabled(c, kw.phrase, checked)
                            AppSettings.invalidateKeywordCache()
                            phraseTv?.alpha = if (checked) 1f else 0.4f
                        }
                    }

                    val tv = TextView(c).apply {
                        text = "${kw.phrase}   ${if (kw.start) "启动" else "停止"}"
                        textSize = 14f
                        setTextColor(Color.parseColor(if (kw.start) C_GREEN else C_ORANGE))
                        alpha = if (cb.isChecked) 1f else 0.4f
                        setPadding(dp(c, 4), dp(c, 10), dp(c, 8), dp(c, 10))
                        isClickable = true
                        isFocusable = true
                        contentDescription = "关键词「${kw.phrase}」。点按修改。"
                        setOnClickListener {
                            val eb = EditText(c).apply {
                                setText(kw.phrase)
                                hint = "随便写，比如「大黄启动解说」"
                                textSize = 16f
                                setSingleLine(true)
                            }
                            AlertDialog.Builder(c)
                                .setTitle("改关键词")
                                .setView(eb)
                                .setPositiveButton("确定") { _, _ ->
                                    val v = eb.text.toString().trim()
                                    if (v.isNotEmpty()) {
                                        val idx = items.indexOf(kw)
                                        if (idx >= 0) {
                                            items[idx] = kw.copy(phrase = v)
                                            // ⚠️ 不调 rebuild()！
                                            // 只更新这一个 TextView，避免重建整棵树
                                            // （44 服务 × 5 View = 220+ View，重建会 ANR）
                                            text = "$v   ${if (kw.start) "启动" else "停止"}"
                                            AppSettings.setPhraseEnabled(c, kw.phrase, cb.isChecked)
                                        }
                                    }
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                    phraseTv = tv

                    row.addView(cb)
                    row.addView(tv, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ))
                    container.addView(row)
                }

                // ── 加关键词 ──
                container.addView(TextView(c).apply {
                    text = "   + 加关键词"
                    textSize = 14f
                    setTextColor(Color.parseColor(C_GREEN))
                    setPadding(dp(c, 22), dp(c, 9), 0, dp(c, 13))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "给${displayName(comp)}加关键词"
                    setOnClickListener {
                        addKeywordDialog(c, displayName(comp)) { phrase, start ->
                            items.add(Kw(phrase, comp, start))
                            expanded.add(comp)
                            rebuild()
                        }
                    }
                })
            }
        }

        rebuild()

        val scroll = ScrollView(c).apply {
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 470)
            )
        }

        AlertDialog.Builder(c)
            .setTitle("语音关键词")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                // 保存时**没有任何 UI 重建**，只是写存储
                val raw = items.joinToString("\n") { kw ->
                    when {
                        kw.comp == "master" && kw.start -> "${kw.phrase}|ensure:master"
                        kw.comp == "master" -> "${kw.phrase}|master"
                        // ⚠️ 用裸组件名 = toggle（开着就关，关着就开）
                        else -> "${kw.phrase}|${kw.comp}"
                    }
                }
                AppSettings.setVoiceKeywordsRaw(c, raw)
                AppSettings.invalidateKeywordCache()
                toast(c, "已保存 ${items.size} 个关键词")
            }
            .setNegativeButton("恢复默认") { _, _ ->
                AppSettings.setVoiceKeywordsRaw(c, "")
                AppSettings.enableAllPhrases(c)
                AppSettings.invalidateKeywordCache()
                toast(c, "已恢复默认")
            }
            .show()
    }

    /** 给某个服务加一条关键词。 */
    private fun addKeywordDialog(
        c: Context,
        svcName: String,
        onAdd: (phrase: String, start: Boolean) -> Unit
    ) {
        val eb = EditText(c).apply {
            hint = "想说什么都行，比如「大黄启动解说」"
            textSize = 16f
            setSingleLine(true)
        }
        AlertDialog.Builder(c)
            .setTitle("给「$svcName」加关键词")
            .setMessage("说完这个词就执行。")
            .setView(eb)
            .setPositiveButton("下一步") { _, _ ->
                val phrase = eb.text.toString().trim()
                if (phrase.isEmpty()) return@setPositiveButton
                AlertDialog.Builder(c)
                    .setTitle("「$phrase」要做什么")
                    .setItems(arrayOf("启动 $svcName", "停止 $svcName")) { _, which ->
                        onAdd(phrase, which == 0)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════
    // 选择要监听的助手
    // ══════════════════════════════════════════════════════════════

    /**
     * 选择要监听的语音助手 —— 勾选列表，显示应用名和图标。
     */
    fun showAssistants(activity: android.app.Activity) {
        val c = activity
        val candidates = runCatching {
            AssistantBridge.listAssistantCandidates(c)
        }.getOrDefault(emptyList())

        if (candidates.isEmpty()) {
            AlertDialog.Builder(c)
                .setTitle("没找到语音助手")
                .setMessage(
                    "本机没扫到可用的语音助手或输入法。\n\n" +
                        "你可以先装一个（小布、小爱、讯飞语记），" +
                        "或者用输入法自带的语音输入。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val current = AppSettings.assistantPkgs(c).toSet()
        val checks = ArrayList<CheckBox>()
        val ll = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 18), dp(c, 10), dp(c, 18), dp(c, 10))
        }

        candidates.forEach { e ->
            lateinit var cb: CheckBox
            cb = CheckBox(c).apply {
                text = e.label
                textSize = 15f
                setTextColor(Color.parseColor(C_TEXT))
                isChecked = current.contains(e.pkg)
                setPadding(0, dp(c, 10), 0, dp(c, 10))
                contentDescription = "${e.label}，${if (isChecked) "已选中" else "未选中"}"
                // 长按 → 改名字 / 看包名
                setOnLongClickListener {
                    AlertDialog.Builder(c)
                        .setTitle(e.label)
                        .setItems(arrayOf("修改显示名称", "查看包名")) { _, which ->
                            when (which) {
                                0 -> {
                                    val eb = EditText(c).apply {
                                        setText(AppSettings.assistantAliases(c)[e.pkg] ?: e.label)
                                        hint = "想叫什么就写什么，比如「天坦」"
                                        textSize = 16f
                                        setSingleLine(true)
                                    }
                                    AlertDialog.Builder(c)
                                        .setTitle("修改显示名称")
                                        .setMessage(
                                            "只改这个列表里显示的名字，不影响包名。\n" +
                                                "留空 = 恢复应用原名。"
                                        )
                                        .setView(eb)
                                        .setPositiveButton("保存") { _, _ ->
                                            val name = eb.text.toString().trim()
                                            AppSettings.setAssistantAlias(c, e.pkg, name)
                                            AssistantBridge.invalidatePkgCache()
                                            // 立即更新界面显示（之前只提示，界面不变 → 用户以为没生效）
                                            val shown = name.ifEmpty {
                                                runCatching {
                                                    val pm = c.packageManager
                                                    pm.getApplicationLabel(
                                                        pm.getApplicationInfo(e.pkg, 0)
                                                    ).toString()
                                                }.getOrDefault(e.pkg)
                                            }
                                            cb.text = shown
                                            cb.contentDescription =
                                                "$shown，${if (cb.isChecked) "已选中" else "未选中"}"
                                            toast(c, "已改名为「$shown」")
                                        }
                                        .setNegativeButton("取消", null)
                                        .show()
                                }
                                1 -> toast(c, e.pkg)
                            }
                        }
                        .show()
                    true
                }
            }
            e.icon?.let { d ->
                val s = dp(c, 24)
                d.setBounds(0, 0, s, s)
                cb.setCompoundDrawables(d, null, null, null)
                cb.compoundDrawablePadding = dp(c, 12)
            }
            checks.add(cb)
            ll.addView(cb)
        }

        val scroll = ScrollView(c).apply {
            addView(ll)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 420)
            )
        }

        AlertDialog.Builder(c)
            .setTitle("选择要监听的语音助手")
            .setMessage("勾上的才会读屏匹配。长按可改名字。找不到某个 App？用「更多」→ 搜索。")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val picked = candidates.filterIndexed { i, _ -> checks[i].isChecked }
                    .map { it.pkg }
                if (picked.isEmpty()) {
                    AppSettings.setAssistantPkgsRaw(c, "")
                    AssistantBridge.invalidatePkgCache()
                    toast(c, "一个都没勾，使用自动发现")
                } else {
                    AppSettings.setAssistantPkgsRaw(c, picked.joinToString("\n"))
                    AssistantBridge.invalidatePkgCache()
                    toast(c, "已选 ${picked.size} 个")
                }
            }
            .setNeutralButton("更多") { _, _ ->
                AlertDialog.Builder(c)
                    .setTitle("更多操作")
                    .setItems(arrayOf("搜索本机应用", "全部选中", "全部取消")) { _, which ->
                        when (which) {
                            0 -> showSearch(c)
                            1 -> checks.forEach { it.isChecked = true }
                            2 -> checks.forEach { it.isChecked = false }
                        }
                    }
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 搜索本机应用加入监听。 */
    fun showSearch(activity: android.app.Activity) {
        val c = activity
        val eb = EditText(c).apply {
            hint = "输入应用名或包名的一部分"
            textSize = 15f
            setSingleLine(true)
        }
        AlertDialog.Builder(c)
            .setTitle("搜索语音助手")
            .setMessage("从本机所有应用里找，找到后点一下加入监听。")
            .setView(eb)
            .setPositiveButton("搜索") { _, _ ->
                val q = eb.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                val found = runCatching {
                    AssistantBridge.searchAssistants(c, q)
                }.getOrDefault(emptyList())
                if (found.isEmpty()) {
                    toast(c, "没找到包含「$q」的应用")
                    return@setPositiveButton
                }
                val names = found.map { "${it.label}\n${it.pkg}" }.toTypedArray()
                AlertDialog.Builder(c)
                    .setTitle("找到 ${found.size} 个")
                    .setItems(names) { _, which ->
                        val e = found[which]
                        val cur = AppSettings.assistantPkgs(c)
                            .map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        if (!cur.contains(e.pkg)) {
                            cur.add(e.pkg)
                            AppSettings.setAssistantPkgsRaw(c, cur.joinToString("\n"))
                            AssistantBridge.invalidatePkgCache()
                            toast(c, "已加入：${e.label}")
                        } else {
                            toast(c, "${e.label} 已在列表里")
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════
    // 唤醒词
    // ══════════════════════════════════════════════════════════════

    /** 唤醒词当前的显示文字。 */
    fun wakeLabel(c: Context): String {
        val on = AppSettings.voiceWakeEnabled(c)
        val w = AppSettings.voiceWakeWord(c)
        return when {
            !on -> "关闭（直接说关键词）"
            w.isEmpty() -> "开启中，还没填词"
            else -> "「$w」"
        }
    }

    /** 唤醒词设置界面。 */
    fun showWakeWord(activity: android.app.Activity) {
        val c = activity
        val on = AppSettings.voiceWakeEnabled(c)

        val eb = EditText(c).apply {
            setText(AppSettings.voiceWakeWord(c))
            hint = "比如：小护、12345（留空表示不用）"
            textSize = 16f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }

        AlertDialog.Builder(c)
            .setTitle("唤醒词")
            .setMessage(
                "设了之后必须先说这个词，后面的关键词才生效。\n\n" +
                    "举例：设成「12345」\n" +
                    "  ✓ 「12345启动解说」→ 触发\n" +
                    "  ✗ 「启动解说」    → 不触发\n\n" +
                    "好处：\n" +
                    "· 日常对话里出现「启动」不会误触发\n" +
                    "· 固定短词识别率高，能帮带出后面的词\n\n" +
                    "留空 = 不需要唤醒词。"
            )
            .setView(eb)
            .setPositiveButton(if (on) "保存" else "保存并启用") { _, _ ->
                val w = eb.text.toString().trim()
                if (w.isEmpty()) {
                    AppSettings.setVoiceWakeEnabled(c, false)
                    toast(c, "没填词，唤醒词已关闭")
                } else {
                    AppSettings.setVoiceWakeWord(c, w)
                    AppSettings.setVoiceWakeEnabled(c, true)
                    toast(c, "唤醒词已启用：「$w」")
                }
                AppSettings.invalidateKeywordCache()
            }
            .setNeutralButton(if (on) "关闭唤醒词" else "保持关闭") { _, _ ->
                AppSettings.setVoiceWakeEnabled(c, false)
                AppSettings.invalidateKeywordCache()
                toast(c, "唤醒词已关闭")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════
    // 语音识别（SpeechRecognizer 方案，参照 TalkBack）
    // ══════════════════════════════════════════════════════════════

    /**
     * 语音识别控制面板。
     *
     * 不走"读语音助手界面"那条路，直接用 Android 官方 SpeechRecognizer。
     * 这是 TalkBack 的做法（VoiceCommandActor），系统级稳定。
     */
    fun showVoiceControl(activity: android.app.Activity) {
        val c = activity

        // 权限检查
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                c, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            androidx.core.app.ActivityCompat.requestPermissions(
                c,
                arrayOf(android.Manifest.permission.RECORD_AUDIO),
                0x9A20
            )
            toast(c, "请允许录音权限后重试")
            return
        }

        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(c)) {
            AlertDialog.Builder(c)
                .setTitle("没有语音识别引擎")
                .setMessage(
                    "系统里没有可用的语音识别服务。\n\n" +
                        "请在「设置 → 系统 → 语言和输入法 → 语音输入」里" +
                        "选一个语音服务。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        // ══ 识别器状态 ══
        val engines = runCatching { VoiceRecognizer.listEngines(c) }.getOrDefault(emptyList())
        val chosen = VoiceRecognizer.chosenEngine(c)

        fun engineLabel(): String {
            if (chosen.isEmpty()) {
                return "默认（${engines.firstOrNull()?.label ?: "系统"}）"
            }
            return engines.firstOrNull { it.component == chosen }?.label
                ?: chosen.substringAfter('/')
        }

        val statusTv = TextView(c).apply {
            text = if (VoiceRecognizer.listening) "状态：正在听…" else "状态：未启动"
            textSize = 15f
            setTextColor(Color.parseColor(if (VoiceRecognizer.listening) C_GREEN else C_SUB))
            setPadding(dp(c, 4), dp(c, 12), dp(c, 4), dp(c, 8))
        }

        val lastTv = TextView(c).apply {
            text = "说一个关键词试试，比如「解说」"
            textSize = 14f
            setTextColor(Color.parseColor(C_TEXT))
            setPadding(dp(c, 4), dp(c, 4), dp(c, 4), dp(c, 12))
        }

        val ll = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 18), dp(c, 8), dp(c, 18), dp(c, 8))
        }
        ll.addView(TextView(c).apply {
            text = "用 Android 官方语音识别，不依赖小布或其他语音助手。" +
                "启动后直接说关键词即可。"
            textSize = 13f
            setTextColor(Color.parseColor(C_SUB))
            setPadding(0, dp(c, 4), 0, dp(c, 8))
        })
        // 识别器选择行
        val engineRow = TextView(c).apply {
            text = "识别器：${engineLabel()}"
            textSize = 15f
            setTextColor(Color.parseColor(C_GREEN))
            setBackgroundColor(Color.parseColor(C_CARD2))
            setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14))
            isClickable = true
            isFocusable = true
            contentDescription = "选择语音识别器。当前：${engineLabel()}。点按切换。"
            setOnClickListener {
                if (engines.isEmpty()) {
                    toast(c, "没找到可用的识别器")
                    return@setOnClickListener
                }
                val names = ArrayList<String>()
                names.add("系统默认（不指定）")
                engines.forEach { names.add(it.label) }
                AlertDialog.Builder(c)
                    .setTitle("选择语音识别器")
                    .setMessage(
                        "如果默认的报「错误 11」，说明它的服务器在国内不可达，" +
                            "换一个试试。\n\n" +
                            "本机找到 ${engines.size} 个识别服务。"
                    )
                    .setItems(names.toTypedArray()) { _, which ->
                        if (which == 0) {
                            VoiceRecognizer.setChosenEngine(c, "")
                            toast(c, "已用系统默认")
                        } else {
                            val e = engines[which - 1]
                            VoiceRecognizer.setChosenEngine(c, e.component)
                            toast(c, "已切换到 ${e.label}")
                        }
                        // 切换后需要重新创建识别器
                        VoiceRecognizer.stop()
                        text = "识别器：${engineLabel()}"
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        ll.addView(engineRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(c, 8) })

        ll.addView(statusTv)
        ll.addView(lastTv)

        AlertDialog.Builder(c)
            .setTitle("语音识别")
            .setView(ll)
            .setPositiveButton(if (VoiceRecognizer.listening) "停止" else "开始听") { _, _ ->
                if (VoiceRecognizer.listening) {
                    VoiceRecognizer.stop()
                    toast(c, "已停止")
                } else {
                    VoiceRecognizer.onState = { st ->
                        c.runOnUiThread {
                            statusTv.text = "状态：$st"
                        }
                    }
                    VoiceRecognizer.onText = { text ->
                        c.runOnUiThread { lastTv.text = "听到：$text" }
                        AssistantBridge.matchRecognizedText(text) { kw, action ->
                            Diag.log("voice", "执行 $kw → $action")
                            Triggers.runAction(c, action, "voice")
                        }
                    }
                    val ok = VoiceRecognizer.start(c)
                    toast(c, if (ok) "开始听，说关键词试试" else "启动失败")
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

        // ══════════════════════════════════════════════════════════════
    // 语音诊断
    // ══════════════════════════════════════════════════════════════

    /**
     * 语音诊断页。
     *
     * 显示最近 30 次捕获：来源、文字、是否命中、原因。
     * 用户测很多关键词时，一眼能看出哪个不行、为什么不行。
     */
    fun showDiagnostics(activity: android.app.Activity) {
        val c = activity
        val traces = AssistantBridge.recentTraces()

        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8))
        }

        if (traces.isEmpty()) {
            container.addView(TextView(c).apply {
                text = "还没有捕获记录。\n\n" +
                    "用法：\n" +
                    "1. 打开语音助手（或用输入法的语音输入）\n" +
                    "2. 说一个关键词，比如「启动解说」\n" +
                    "3. 回这里看结果\n\n" +
                    "会显示：助手显示的文字、是否命中、没命中的原因。"
                textSize = 14f
                setTextColor(Color.parseColor(C_SUB))
                setPadding(0, dp(c, 12), 0, dp(c, 12))
            })
        } else {
            val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            traces.forEach { tr ->
                val card = LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(c, 8), 0, dp(c, 10))
                }

                val ok = tr.matched.isNotEmpty()

                card.addView(TextView(c).apply {
                    text = "${fmt.format(java.util.Date(tr.time))}   ${tr.pkg.substringAfterLast('.')}"
                    textSize = 12f
                    setTextColor(Color.parseColor(C_SUB))
                })

                card.addView(TextView(c).apply {
                    text = "文字：${if (tr.text.isEmpty()) "(空)" else tr.text}"
                    textSize = 14f
                    setTextColor(Color.parseColor(C_TEXT))
                    setPadding(0, dp(c, 3), 0, dp(c, 3))
                })

                card.addView(TextView(c).apply {
                    text = if (ok) {
                        "✓ 命中「${tr.matched}」→ 已执行"
                    } else {
                        "✗ ${tr.reason}"
                    }
                    textSize = 13f
                    setTextColor(Color.parseColor(if (ok) C_GREEN else C_ORANGE))
                })

                // 分隔线
                card.addView(View(c).apply {
                    setBackgroundColor(Color.parseColor(C_CARD2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)
                    )
                })

                container.addView(card)
            }
        }

        val scroll = ScrollView(c).apply {
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 480)
            )
        }

        AlertDialog.Builder(c)
            .setTitle("语音诊断（最近 ${traces.size} 次）")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("节点ID") { _, _ ->
                val svc = TapAgentService.instance
                if (svc == null) {
                    AlertDialog.Builder(c)
                        .setTitle("点按代理未运行")
                        .setMessage("请先开启「点按代理」无障碍服务")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@setNeutralButton
                }
                val ids = runCatching { svc.dumpViewIds() }.getOrDefault("(出错)")
                AlertDialog.Builder(c)
                    .setTitle("当前界面的节点 ID")
                    .setMessage(ids)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            .setNeutralButton("读屏测试") { _, _ ->
                // 让用户看「现在屏幕上能读到什么」—— 这是判断桥接能否工作的关键
                val svc = TapAgentService.instance
                if (svc == null) {
                    AlertDialog.Builder(c)
                        .setTitle("点按代理未运行")
                        .setMessage("读屏靠「点按代理」无障碍服务。\\n请先到设置里打开它。")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@setNeutralButton
                }
                val dump = runCatching { svc.dumpScreenText() }.getOrDefault("（出错）")
                AlertDialog.Builder(c)
                    .setTitle("现在能读到的文字")
                    .setMessage(dump)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            .show()
    }

        // ══════════════════════════════════════════════════════════════

    private fun toast(c: Context, msg: String) {
        android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}
